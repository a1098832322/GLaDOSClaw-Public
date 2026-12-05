package com.zl.ai.gladosclaw.skills;

import com.zl.ai.gladosclaw.logger.GladosClawLogger;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipException;
import java.util.zip.ZipInputStream;

/**
 * 导入本地技能压缩包（.zip）到工作空间技能目录。
 *
 * <p>为什么需要单独的导入器：技能能否被识别只取决于"目录结构 + 目录名"，
 * 用户手工解压常出现三类问题——</p>
 * <ol>
 *   <li>多包一层（{@code repo-main/skill/SKILL.md}）或一个包内含多个技能，
 *       直接整体拷进 skills/ 后没有 {@code SKILL.md} 的直属子目录；</li>
 *   <li>目录名带空格、点号、版本号等字符，能出现在列表里，但
 *       {@code GET /api/skills/{name}} 与编辑/删除都因标识符校验失败；</li>
 *   <li>压缩包自带的 {@code __MACOSX}、{@code .DS_Store} 或大小写不规范的
 *       {@code skill.md}，在 Linux 后端上不被 {@link SkillsLoader} 识别。</li>
 * </ol>
 *
 * <p>本类只负责"把包安全地变成 {@code skills/<可访问名称>/SKILL.md}"：
 * 解压时做 Zip Slip、体积、条目数与层级校验；随后递归找出所有技能根目录
 * （含 {@code SKILL.md} 的目录，且不再向其内部下钻），逐个归一化名称并安装。</p>
 */
public final class SkillPackageImporter {

    private static final GladosClawLogger logger = GladosClawLogger.getLogger("skills");

    /** 解压后总体积上限，与市场安装器保持一致。 */
    private static final long MAX_EXTRACTED_BYTES = 200L * 1024 * 1024;

    /** 压缩包条目数上限，挡住"海量小文件"型压缩炸弹。 */
    private static final int MAX_ENTRIES = 5_000;

    /** 遍历识别技能时访问的目录数上限。 */
    private static final int MAX_DIRS_VISITED = 20_000;

    /** 技能目录相对包根的层级上限。 */
    private static final int MAX_DEPTH = 12;

    /** 单个包最多导入的技能数，避免误选整个仓库时写入过多目录。 */
    private static final int MAX_SKILLS = 20;

    /** 读取 frontmatter 的最大字节数。 */
    private static final long MAX_SKILL_FILE_BYTES = 256 * 1024;

    private static final String SKILL_FILE = "SKILL.md";
    private static final String ARCHIVE_JUNK_DIR = "__MACOSX";

    /** 与 {@code WebUtils.SAFE_ID_PATTERN} 一致：名称要能经 URL 访问（含中文）。 */
    private static final Pattern SAFE_NAME =
            Pattern.compile("^[A-Za-z0-9_\\-\\u4e00-\\u9fff]{1,128}$");

    /** 归一化时把连续非法字符折叠成一个连字符。 */
    private static final Pattern UNSAFE_RUN = Pattern.compile("[^A-Za-z0-9_\\-\\u4e00-\\u9fff]+");

    /** 同名技能的处理策略。 */
    public enum Policy {
        /** 自动追加 -2、-3 后缀（默认，不破坏已有技能）。 */
        RENAME,
        /** 覆盖已有同名技能（旧的先备份，失败回滚）。 */
        OVERWRITE,
        /** 跳过同名技能。 */
        SKIP;

        public static Policy parse(String value) {
            if (value == null || value.isBlank()) return RENAME;
            return switch (value.trim().toLowerCase(Locale.ROOT)) {
                case "overwrite", "replace" -> OVERWRITE;
                case "skip" -> SKIP;
                default -> RENAME;
            };
        }
    }

    /** 预检结果里的单个技能。 */
    public record Skill(String name, String source, String description, int files, boolean conflict, String note) { }

    /** 预检结果：识别到的技能 + 全局结构告警（当前按技能记录在 {@link Skill#note()}，此字段供后续扩展）。 */
    public record Preview(List<Skill> skills, List<String> warnings) { }

    /** 实际安装的一个技能；{@code replaced=true} 表示覆盖了已有同名技能。 */
    public record Installed(String name, String source, boolean replaced, int files) { }

    /** 安装结果：已安装、被跳过（策略 skip）与告警。 */
    public record Result(List<Installed> installed, List<String> skipped, List<String> warnings) { }

    /** 包内识别到的一个技能根目录。 */
    private record Root(Path dir, String source) { }

    /**
     * 预检：只解压到临时目录并识别结构，不写入技能目录。
     *
     * @param archive     压缩包字节
     * @param archiveName 原始文件名（包根直接是 SKILL.md 时用作兜底名称）
     * @param skillsRoot  工作空间技能目录
     */
    public Preview preview(byte[] archive, String archiveName, Path skillsRoot) throws IOException {
        Path temp = Files.createTempDirectory("glados-skill-preview-");
        try {
            extract(archive, temp);
            List<Root> roots = findRoots(temp);
            Map<String, Boolean> existing = existingNames(skillsRoot);
            List<Skill> skills = new ArrayList<>();
            Set<String> claimed = new HashSet<>();
            for (Root root : roots) {
                String name = resolveName(root, temp, archiveName);
                String note = "";
                if (claimed.contains(key(name))) {
                    String renamed = uniqueName(skillsRoot, name, claimed, existing);
                    note = "包内重名，导入时改名为 " + renamed;
                    name = renamed;
                }
                claimed.add(key(name));
                skills.add(new Skill(name, root.source(), describe(root.dir()),
                        countFiles(root.dir()), existing.containsKey(key(name)), note));
            }
            return new Preview(skills, List.of());
        } finally {
            deleteQuietly(temp);
        }
    }

    /**
     * 安装：解压、识别并逐个移动到 {@code skillsRoot}。
     *
     * @param archive     压缩包字节
     * @param archiveName 原始文件名
     * @param skillsRoot  工作空间技能目录（不存在时自动创建）
     * @param policy      同名技能处理策略
     */
    public Result install(byte[] archive, String archiveName, Path skillsRoot, Policy policy) throws IOException {
        Path root = skillsRoot.toAbsolutePath().normalize();
        Files.createDirectories(root);
        rejectSymlink(root);
        Path temp = Files.createTempDirectory("glados-skill-import-");
        try {
            extract(archive, temp);
            List<Root> roots = findRoots(temp);
            Map<String, Boolean> existing = existingNames(root);
            List<Installed> installed = new ArrayList<>();
            List<String> skipped = new ArrayList<>();
            List<String> warnings = new ArrayList<>();
            Set<String> claimed = new HashSet<>();
            for (Root skillRoot : roots) {
                String base = resolveName(skillRoot, temp, archiveName);
                String target = base;
                boolean conflict = existing.containsKey(key(target));
                if (claimed.contains(key(target))) {
                    // 包内重名：无论策略是什么都改名，否则 overwrite 会把本次刚导入的技能又覆盖掉。
                    target = uniqueName(root, base, claimed, existing);
                    warnings.add("包内重名「" + base + "」，导入为「" + target + "」");
                } else if (conflict && policy == Policy.SKIP) {
                    skipped.add(base);
                    continue;
                } else if (conflict && policy == Policy.RENAME) {
                    target = uniqueName(root, base, claimed, existing);
                    warnings.add("「" + base + "」已存在，导入为「" + target + "」");
                }
                Path destination = root.resolve(target).normalize();
                if (!root.equals(destination.getParent())) throw new IOException("技能名称非法: " + target);
                installDir(skillRoot.dir(), destination);
                claimed.add(key(target));
                existing.put(key(target), Boolean.TRUE);
                installed.add(new Installed(target, skillRoot.source(), conflict, countFiles(destination)));
                logger.info("技能包导入完成", Map.of("skill", target, "source", skillRoot.source()));
            }
            return new Result(installed, skipped, warnings);
        } finally {
            deleteQuietly(temp);
        }
    }

    // ==================== 解压与结构识别 ====================

    /** 安全解压：拒绝越界路径、超大体积、过多条目与过深层级。 */
    private static void extract(byte[] archive, Path target) throws IOException {
        // ZipInputStream 对"根本不是 zip"的输入只会安静地返回 0 个条目，
        // 先认一下本地文件头（PK\3\4 / 空包 PK\5\6），把选错文件的情况说清楚。
        if (archive.length < 4 || archive[0] != 'P' || archive[1] != 'K') {
            throw new IOException("不是有效的 ZIP 压缩包");
        }
        Path root = target.toAbsolutePath().normalize();
        long totalBytes = 0;
        int entries = 0;
        try (ZipInputStream zip = new ZipInputStream(new ByteArrayInputStream(archive))) {
            ZipEntry entry;
            while ((entry = zip.getNextEntry()) != null) {
                if (++entries > MAX_ENTRIES) throw new IOException("技能包文件数超过 " + MAX_ENTRIES + " 个");
                String name = entry.getName() == null ? "" : entry.getName().replace('\\', '/');
                if (name.isBlank() || name.indexOf('\0') >= 0) throw new IOException("技能包包含非法文件名");
                if (name.startsWith(ARCHIVE_JUNK_DIR + "/")) continue;
                Path output = root.resolve(name).normalize();
                if (!output.startsWith(root)) throw new IOException("技能包包含非法路径：" + entry.getName());
                if (root.relativize(output).getNameCount() > MAX_DEPTH + 2)
                    throw new IOException("技能包目录层级过深：" + entry.getName());
                if (entry.isDirectory()) {
                    Files.createDirectories(output);
                    continue;
                }
                Files.createDirectories(output.getParent());
                try (var file = Files.newOutputStream(output)) {
                    byte[] buffer = new byte[8192];
                    int count;
                    while ((count = zip.read(buffer)) != -1) {
                        totalBytes += count;
                        if (totalBytes > MAX_EXTRACTED_BYTES) throw new IOException("技能包解压后超过 200MB");
                        file.write(buffer, 0, count);
                    }
                }
            }
        } catch (ZipException e) {
            throw new IOException("不是有效的 ZIP 压缩包", e);
        } catch (IllegalArgumentException e) {
            throw new IOException("不是有效的 ZIP 压缩包", e);
        }
        if (entries == 0) throw new IOException("技能包是空文件");
    }

    /**
     * 递归找出所有技能根目录（含 SKILL.md 的目录），找到后不再向下钻。
     *
     * <p>这样既能处理"再多包一层"的仓库压缩包，也能把一个包内的多个技能分别安装；
     * 顶层直接是 SKILL.md 时，包根本身就是唯一的技能目录。</p>
     */
    private static List<Root> findRoots(Path extracted) throws IOException {
        List<Root> roots = new ArrayList<>();
        Deque<Path> queue = new ArrayDeque<>();
        queue.add(extracted);
        int visited = 0;
        boolean limitWarned = false;
        while (!queue.isEmpty()) {
            Path dir = queue.removeFirst();
            if (++visited > MAX_DIRS_VISITED) throw new IOException("技能包目录过多，无法识别结构");
            if (findSkillFile(dir) != null) {
                roots.add(new Root(dir, describeSource(extracted, dir)));
                if (roots.size() > MAX_SKILLS)
                    throw new IOException("一个技能包最多导入 " + MAX_SKILLS + " 个技能，请拆分后再导入");
                continue;
            }
            if (depth(extracted, dir) >= MAX_DEPTH) {
                limitWarned = true;
                continue;
            }
            List<Path> children = new ArrayList<>();
            try (DirectoryStream<Path> stream = Files.newDirectoryStream(dir)) {
                for (Path child : stream) {
                    String name = child.getFileName().toString();
                    if (!Files.isDirectory(child, LinkOption.NOFOLLOW_LINKS)) continue;
                    if (name.equals(ARCHIVE_JUNK_DIR) || name.startsWith(".")) continue;
                    children.add(child);
                }
            }
            // 文件系统枚举顺序不稳定；排序后同包多次导入的顺序与名称后缀才可复现。
            children.sort(Comparator.comparing(path -> path.getFileName().toString()));
            children.forEach(queue::addLast);
        }
        if (roots.isEmpty()) {
            throw new IOException("技能包里没有找到 SKILL.md。技能包应包含 <技能名>/SKILL.md，"
                    + (limitWarned ? "或目录层级过深未能识别。" : "请检查压缩包内容。"));
        }
        return roots;
    }

    /** 找到目录下大小写不敏感命的 SKILL.md；不存在返回 null。 */
    private static Path findSkillFile(Path dir) throws IOException {
        if (!Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS)) return null;
        try (DirectoryStream<Path> files = Files.newDirectoryStream(dir)) {
            for (Path file : files) {
                if (Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)
                        && SKILL_FILE.equalsIgnoreCase(file.getFileName().toString())) return file;
            }
        }
        return null;
    }

    private static String describeSource(Path extracted, Path dir) {
        Path relative = extracted.relativize(dir);
        return relative.getNameCount() == 0 ? "." : relative.toString().replace('\\', '/');
    }

    private static int depth(Path root, Path dir) {
        return root.relativize(dir).getNameCount();
    }

    // ==================== 名称与元数据 ====================

    /**
     * 解析技能名称：优先 SKILL.md 的 frontmatter {@code name}，其次目录名；
     * 包根直接是 SKILL.md 时退回压缩包文件名。结果一定满足标识符规则。
     */
    private static String resolveName(Root root, Path extracted, String archiveName) throws IOException {
        String fromFrontmatter = frontmatterValue(root.dir(), "name");
        String raw = !fromFrontmatter.isBlank() ? fromFrontmatter
                : root.dir().equals(extracted) ? stripArchiveSuffix(archiveName)
                : root.dir().getFileName().toString();
        String safe = safeName(raw);
        if (safe.isBlank()) safe = safeName(stripArchiveSuffix(archiveName));
        if (safe.isBlank()) safe = "skill";
        return safe;
    }

    /** 归一化成可经 URL 访问的目录名：非法字符折叠为连字符，保留中文。 */
    static String safeName(String raw) {
        if (raw == null) return "";
        String value = UNSAFE_RUN.matcher(raw.trim()).replaceAll("-");
        value = value.replaceAll("^[-_]+|[-_]+$", "");
        if (value.length() > 120) value = value.substring(0, 120).replaceAll("[-_]+$", "");
        return SAFE_NAME.matcher(value).matches() ? value : "";
    }

    private static String stripArchiveSuffix(String archiveName) {
        if (archiveName == null) return "";
        return archiveName.replaceAll("(?i)\\.(zip|tar\\.gz|tgz)$", "");
    }

    private static String describe(Path dir) throws IOException {
        String description = frontmatterValue(dir, "description");
        if (description.isBlank()) return "";
        String oneLine = description.replaceAll("\\s+", " ").trim();
        return oneLine.length() > 300 ? oneLine.substring(0, 300) + "…" : oneLine;
    }

    /**
     * 读取 SKILL.md frontmatter 的单个字段，支持单行值与 {@code |}/{@code >} 块。
     * 解析失败一律返回空串，由调用方走兜底名称。
     */
    private static String frontmatterValue(Path dir, String key) {
        Path file = null;
        try { file = findSkillFile(dir); } catch (IOException ignored) { return ""; }
        if (file == null) return "";
        String content;
        try (var input = Files.newInputStream(file)) {
            byte[] bytes = input.readNBytes((int) MAX_SKILL_FILE_BYTES);
            content = new String(bytes, StandardCharsets.UTF_8);
        } catch (IOException e) {
            return "";
        }
        if (!content.startsWith("---")) return "";
        String[] lines = content.split("\\R", -1);
        if (lines.length == 0 || !lines[0].trim().equals("---")) return "";
        String found = null;
        for (int i = 1; i < lines.length; i++) {
            String line = lines[i];
            if (line.trim().equals("---")) break;
            if (line.isBlank() || line.trim().startsWith("#")) continue;
            int colon = line.indexOf(':');
            if (colon <= 0) continue;
            String field = line.substring(0, colon).trim();
            if (!field.equalsIgnoreCase(key)) continue;
            String value = line.substring(colon + 1).trim();
            if (value.startsWith("|") || value.startsWith(">")) {
                StringBuilder block = new StringBuilder();
                for (int j = i + 1; j < lines.length; j++) {
                    String next = lines[j];
                    if (next.trim().equals("---")) break;
                    if (!next.isBlank() && !Character.isWhitespace(next.charAt(0))) break;
                    if (block.length() > 0) block.append(value.startsWith(">") ? " " : "\n");
                    block.append(next.trim());
                }
                found = block.toString().trim();
            } else {
                found = unquote(value);
            }
            break;
        }
        return found == null ? "" : found;
    }

    private static String unquote(String value) {
        if (value.length() >= 2) {
            char first = value.charAt(0);
            char last = value.charAt(value.length() - 1);
            if ((first == '"' && last == '"') || (first == '\'' && last == '\'')) {
                return value.substring(1, value.length() - 1);
            }
        }
        return value;
    }

    // ==================== 冲突与安装 ====================

    /** 现有技能目录名（小写归一），用于大小写不敏感冲突判断。 */
    private static Map<String, Boolean> existingNames(Path skillsRoot) throws IOException {
        Map<String, Boolean> names = new LinkedHashMap<>();
        if (!Files.isDirectory(skillsRoot, LinkOption.NOFOLLOW_LINKS)) return names;
        try (DirectoryStream<Path> dirs = Files.newDirectoryStream(skillsRoot)) {
            for (Path dir : dirs) {
                if (Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS)) names.put(key(dir.getFileName().toString()), Boolean.TRUE);
            }
        }
        return names;
    }

    /** 找一个未被占用（不考虑策略）的名称：name-2、name-3…… */
    private static String uniqueName(Path skillsRoot, String base, Set<String> claimed, Map<String, Boolean> existing) {
        for (int index = 2; index < 1000; index++) {
            String candidate = base + "-" + index;
            if (candidate.length() > 128) candidate = candidate.substring(candidate.length() - 128);
            String token = key(candidate);
            if (claimed.contains(token) || existing.containsKey(token)) continue;
            return candidate;
        }
        return base + "-" + System.currentTimeMillis();
    }

    private static String key(String name) {
        return name.toLowerCase(Locale.ROOT);
    }

    /**
     * 把技能源目录装为目标目录：先复制到目标同级的临时目录（同一文件系统），
     * 修正 SKILL.md 大小写，再原子替换；覆盖失败时回滚旧目录。
     */
    private static void installDir(Path source, Path target) throws IOException {
        Path parent = target.getParent();
        Path staging = Files.createTempDirectory(parent, ".skill-import-");
        try {
            Path prepared = staging.resolve("pkg");
            copyTree(source, prepared);
            normalizeSkillFile(prepared);
            Path backup = null;
            if (Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
                rejectSymlink(target);
                backup = staging.resolve("backup");
                Files.move(target, backup, StandardCopyOption.ATOMIC_MOVE);
            }
            try {
                Files.move(prepared, target, StandardCopyOption.ATOMIC_MOVE);
                if (backup != null) deleteRecursively(backup);
            } catch (IOException moveFailure) {
                if (backup != null && Files.exists(backup) && !Files.exists(target)) {
                    try { Files.move(backup, target, StandardCopyOption.ATOMIC_MOVE); }
                    catch (IOException rollbackFailure) { moveFailure.addSuppressed(rollbackFailure); }
                }
                throw moveFailure;
            }
        } finally {
            deleteQuietly(staging);
        }
    }

    /** 复制整棵目录树，跳过 .DS_Store / __MACOSX / .git 等噪声与任何符号链接。 */
    private static void copyTree(Path source, Path target) throws IOException {
        Files.createDirectories(target);
        try (DirectoryStream<Path> children = Files.newDirectoryStream(source)) {
            for (Path child : children) {
                String name = child.getFileName().toString();
                if (name.equals(".DS_Store") || name.equals(ARCHIVE_JUNK_DIR) || name.equals(".git")) continue;
                if (Files.isSymbolicLink(child)) throw new IOException("技能包包含符号链接：" + name);
                Path destination = target.resolve(name);
                if (Files.isDirectory(child, LinkOption.NOFOLLOW_LINKS)) copyTree(child, destination);
                else Files.copy(child, destination, StandardCopyOption.REPLACE_EXISTING);
            }
        }
    }

    /** 把 skill.md / Skill.md 修正为 SKILL.md，否则 Linux 后端识别不到。 */
    private static void normalizeSkillFile(Path dir) throws IOException {
        try (DirectoryStream<Path> files = Files.newDirectoryStream(dir)) {
            for (Path file : files) {
                String name = file.getFileName().toString();
                if (!SKILL_FILE.equalsIgnoreCase(name) || name.equals(SKILL_FILE)) continue;
                Files.move(file, dir.resolve(SKILL_FILE), StandardCopyOption.REPLACE_EXISTING);
                return;
            }
        }
    }

    private static int countFiles(Path dir) throws IOException {
        try (Stream<Path> walk = Files.walk(dir)) {
            return (int) walk.filter(path -> Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)).count();
        }
    }

    private static void rejectSymlink(Path path) throws IOException {
        if (Files.isSymbolicLink(path)) throw new IOException("技能目录不能是符号链接: " + path);
    }

    private static void deleteRecursively(Path path) throws IOException {
        if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) return;
        try (var walk = Files.walk(path)) {
            List<Path> paths = walk.sorted(Comparator.reverseOrder()).toList();
            for (Path item : paths) Files.deleteIfExists(item);
        }
    }

    private static void deleteQuietly(Path path) {
        try { deleteRecursively(path); }
        catch (IOException e) { logger.warn("清理技能包临时目录失败", Map.of("path", String.valueOf(path), "error", String.valueOf(e.getMessage()))); }
    }
}
