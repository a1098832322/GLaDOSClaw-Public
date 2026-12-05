package com.zl.ai.gladosclaw.capability.marketplace;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.zl.ai.gladosclaw.capability.CapabilityPack;
import com.zl.ai.gladosclaw.capability.CapabilityPackLoader;
import com.zl.ai.gladosclaw.capability.PackValidator;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.FileSystemException;
import java.nio.file.FileVisitOption;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;

/** Safe installation and export for capability-pack ZIP archives. */
public final class CapabilityPackArchive {
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final Pattern SAFE_ID = Pattern.compile("[a-z0-9-]{2,32}");
    private static final int MAX_ENTRIES = 2_000;
    private static final long MAX_FILE_BYTES = 10L * 1024 * 1024;
    private static final long MAX_TOTAL_BYTES = 50L * 1024 * 1024;
    private static final int UNIX_FILE_TYPE_MASK = 0xf000;
    private static final int UNIX_SYMLINK = 0xa000;

    private final Path localRoot;
    private final PackValidator validator;

    public CapabilityPackArchive(Path localRoot) {
        this(localRoot, new PackValidator());
    }

    public CapabilityPackArchive(Path localRoot, PackValidator validator) {
        this.localRoot = requireAbsolute(localRoot, "本地包根目录");
        this.validator = validator == null ? new PackValidator() : validator;
    }

    /** Installs a validated pack as a local draft and never replaces an existing target. */
    public synchronized CapabilityPack.Loaded installDraft(Path archive) throws IOException {
        if (archive == null || !Files.isRegularFile(archive, LinkOption.NOFOLLOW_LINKS)) {
            throw new PackValidationException(List.of("安装包不存在或不是普通文件"));
        }
        Files.createDirectories(localRoot);
        ensureNoSymlink(localRoot, localRoot);
        List<String> builtinIds = new CapabilityPackLoader(localRoot).load(validator).builtinIds();
        Path staging = Files.createTempDirectory(localRoot, ".installing-");
        boolean published = false;
        try {
            String rootName = extract(archive, staging);
            Path packageRoot = staging.resolve(rootName).normalize();
            Path manifestPath = packageRoot.resolve("pack.json");
            JsonNode manifest = readManifest(manifestPath);
            String id = manifest.path("id").asText("");
            if (!SAFE_ID.matcher(id).matches() || id.startsWith("-") || id.endsWith("-")) {
                throw new PackValidationException(List.of("pack.json.id 必须是合法目录名：" + id));
            }
            if (builtinIds.contains(id)) {
                throw new PackValidationException(List.of("能力包 id 与内置包冲突：" + id));
            }
            Path target = localRoot.resolve(id).normalize();
            if (!target.startsWith(localRoot) || !target.getParent().equals(localRoot)) {
                throw new PackValidationException(List.of("能力包安装目标越界"));
            }
            if (Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
                throw new PackValidationException(List.of("目标能力包已存在，不覆盖：" + id));
            }
            if (manifest instanceof ObjectNode object) {
                object.put("status", "draft");
                MAPPER.writerWithDefaultPrettyPrinter().writeValue(manifestPath.toFile(), object);
            } else {
                throw new PackValidationException(List.of("pack.json 根节点必须是对象"));
            }
            PackValidator.Report report = validator.validate(packageRoot);
            if (!report.valid()) throw new PackValidationException(report.errors(), report);
            moveWithoutOverwrite(packageRoot, target);
            published = true;
            return new CapabilityPack.Loaded(report.manifest(), CapabilityPack.Source.LOCAL,
                    target, readIfPresent(target.resolve("PACK.md")), "", List.of());
        } finally {
            deleteTree(staging);
            if (!published) {
                // An extraction failure can never leave a hidden staging package behind.
                // The actual target is deliberately untouched on every failure.
            }
        }
    }

    /** Writes pack.json and package siblings at ZIP root; the caller owns the stream. */
    public void exportZip(String id, OutputStream output) throws IOException {
        if (id == null || output == null) throw new IllegalArgumentException("能力包 id 与输出流不能为空");
        CapabilityPack.Loaded pack = new CapabilityPackLoader(localRoot).find(id)
                .orElseThrow(() -> new IllegalArgumentException("能力包不存在：" + id));
        Path temporary = null;
        Path root = pack.root();
        try {
            if (root == null) {
                temporary = Files.createTempDirectory("glados-pack-export-");
                root = temporary.resolve("pack");
                pack.copyTo(root);
            }
            root = root.toAbsolutePath().normalize();
            ensureNoSymlink(root, root);
            try (ZipOutputStream zip = new ZipOutputStream(new NonClosingOutputStream(output))) {
                zipRoot(root, root, zip, new HashSet<>());
                zip.finish();
            }
        } finally {
            if (temporary != null) deleteTree(temporary);
        }
    }

    private String extract(Path archive, Path staging) throws IOException {
        Map<String, ZipEntry> central = new HashMap<>();
        Set<String> unixSymlinks = unixSymlinks(archive);
        try (ZipFile file = new ZipFile(archive.toFile())) {
            var entries = file.entries();
            int count = 0;
            while (entries.hasMoreElements()) {
                ZipEntry entry = entries.nextElement();
                if (++count > MAX_ENTRIES) throw invalid("ZIP 条目数量超过上限");
                String name = safeEntryName(entry.getName());
                String key = name.toLowerCase(Locale.ROOT);
                if (central.putIfAbsent(key, entry) != null) throw invalid("ZIP 存在重复路径：" + name);
                if (unixSymlinks.contains(key) || unixSymlinkMode(entry)) {
                    throw invalid("ZIP 不允许符号链接：" + name);
                }
            }
        }
        String wrapper = singleRoot(central.keySet());
        long total = 0;
        int count = 0;
        try (InputStream input = Files.newInputStream(archive);
             ZipInputStream zip = new ZipInputStream(input)) {
            ZipEntry entry;
            while ((entry = zip.getNextEntry()) != null) {
                if (++count > MAX_ENTRIES) throw invalid("ZIP 条目数量超过上限");
                String name = safeEntryName(entry.getName());
                if (!central.containsKey(name.toLowerCase(Locale.ROOT))) {
                    throw invalid("ZIP 流与中央目录不一致");
                }
                Path target = staging.resolve(name).normalize();
                if (!target.startsWith(staging)) throw invalid("ZIP 路径越界");
                if (entry.isDirectory() || name.endsWith("/")) {
                    Files.createDirectories(target);
                    ensureNoSymlink(staging, target);
                    continue;
                }
                Path parent = target.getParent();
                Files.createDirectories(parent);
                ensureNoSymlink(staging, parent);
                if (Files.exists(target, LinkOption.NOFOLLOW_LINKS)) throw invalid("ZIP 重复文件：" + name);
                long fileBytes = 0;
                try (OutputStream output = Files.newOutputStream(target, StandardOpenOption.CREATE_NEW)) {
                    byte[] buffer = new byte[8192];
                    int read;
                    while ((read = zip.read(buffer)) != -1) {
                        fileBytes += read;
                        total += read;
                        if (fileBytes > MAX_FILE_BYTES) throw invalid("ZIP 单文件超过大小上限");
                        if (total > MAX_TOTAL_BYTES) throw invalid("ZIP 解压总大小超过上限");
                        output.write(buffer, 0, read);
                    }
                }
            }
        }
        Path manifest = staging.resolve(wrapper.isEmpty() ? "pack.json" : wrapper + "/pack.json");
        if (!Files.isRegularFile(manifest, LinkOption.NOFOLLOW_LINKS)) {
            throw invalid("ZIP 必须有单一能力包根，且 pack.json 必须是普通文件");
        }
        for (String required : List.of("PACK.md", "blueprint.md", "evals/cases.jsonl")) {
            Path path = staging.resolve(wrapper.isEmpty() ? required : wrapper + "/" + required);
            if (Files.exists(path, LinkOption.NOFOLLOW_LINKS)
                    && !Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) {
                throw invalid("必需文件不能是目录：" + required);
            }
        }
        return wrapper.isEmpty() ? "." : wrapper;
    }

    private static String singleRoot(Set<String> names) throws PackValidationException {
        String wrapper = null;
        boolean rootManifest = false;
        Set<String> topLevels = new HashSet<>();
        for (String name : names) {
            if (name.isEmpty()) continue;
            if (name.equals("pack.json")) rootManifest = true;
            int slash = name.indexOf('/');
            String top = slash < 0 ? name : name.substring(0, slash);
            topLevels.add(top);
        }
        if (rootManifest) {
            for (String name : names) {
                if (name.endsWith("/pack.json")) throw invalid("ZIP 不能包含多个能力包根");
            }
            return "";
        }
        for (String name : names) {
            if (!name.endsWith("/pack.json")) continue;
            String candidate = name.substring(0, name.length() - "/pack.json".length());
            if (candidate.contains("/")) throw invalid("pack.json 只能位于 ZIP 根或一个包装目录");
            if (wrapper != null) throw invalid("ZIP 不能包含多个能力包根");
            wrapper = candidate;
        }
        if (wrapper == null) throw invalid("ZIP 缺少 pack.json");
        if (topLevels.size() != 1 || !topLevels.contains(wrapper)) {
            throw invalid("ZIP 必须只有一个能力包根目录");
        }
        return wrapper;
    }

    private static String safeEntryName(String raw) throws PackValidationException {
        if (raw == null || raw.isEmpty() || raw.indexOf('\0') >= 0 || raw.contains("\\")
                || raw.startsWith("/") || raw.matches("^[A-Za-z]:.*")) {
            throw invalid("ZIP 包含非法路径：" + raw);
        }
        String name = raw;
        while (name.endsWith("/")) name = name.substring(0, name.length() - 1);
        if (name.isEmpty()) throw invalid("ZIP 包含空路径");
        for (String part : name.split("/")) {
            if (part.isEmpty() || part.equals(".") || part.equals("..")) {
                throw invalid("ZIP 包含绝对或穿越路径：" + raw);
            }
        }
        return name;
    }

    /** Parses central-directory headers; local headers and ZipEntry extras do not carry Unix mode. */
    private static Set<String> unixSymlinks(Path archive) throws IOException {
        byte[] bytes;
        try (InputStream input = Files.newInputStream(archive)) {
            if (Files.size(archive) > MAX_TOTAL_BYTES * 2) throw invalid("ZIP 文件超过大小上限");
            bytes = input.readAllBytes();
        }
        Set<String> result = new HashSet<>();
        int central = -1;
        for (int i = Math.max(0, bytes.length - 65_557); i <= bytes.length - 22; i++) {
            if (littleEndian(bytes, i, 4) == 0x06054b50) {
                long start = Integer.toUnsignedLong(littleEndian(bytes, i + 16, 4));
                if (start <= bytes.length - 46) central = (int) start;
            }
        }
        if (central < 0) return result; // ZipFile below performs definitive structural parsing.
        int offset = central;
        while (offset + 46 <= bytes.length && littleEndian(bytes, offset, 4) == 0x02014b50) {
            int nameLength = littleEndian(bytes, offset + 28, 2);
            int extraLength = littleEndian(bytes, offset + 30, 2);
            int commentLength = littleEndian(bytes, offset + 32, 2);
            int creator = littleEndian(bytes, offset + 4, 2) >>> 8;
            int attributes = littleEndian(bytes, offset + 38, 4);
            if (offset + 46L + nameLength + extraLength + commentLength > bytes.length) {
                throw invalid("ZIP 中央目录损坏");
            }
            String name = new String(bytes, offset + 46, nameLength, java.nio.charset.StandardCharsets.UTF_8);
            int mode = attributes >>> 16;
            if (creator == 3 && (mode & UNIX_FILE_TYPE_MASK) == UNIX_SYMLINK) {
                result.add(name.toLowerCase(Locale.ROOT));
            }
            offset += 46 + nameLength + extraLength + commentLength;
        }
        return result;
    }

    private static boolean unixSymlinkMode(ZipEntry entry) {
        return false; // Central-directory Unix mode is parsed separately below.
    }

    private static int littleEndian(byte[] bytes, int offset, int length) {
        long result = 0;
        for (int i = 0; i < length; i++) result |= (long) (bytes[offset + i] & 0xff) << (8 * i);
        return (int) result;
    }

    private static JsonNode readManifest(Path path) throws IOException {
        if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) {
            throw new PackValidationException(List.of("pack.json 必须是普通文件"));
        }
        try {
            return MAPPER.readTree(Files.readString(path));
        } catch (IOException e) {
            throw new PackValidationException(List.of("pack.json 解析失败：" + e.getMessage()));
        }
    }

    private static void moveWithoutOverwrite(Path source, Path target) throws IOException {
        try {
            Files.move(source, target, StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException e) {
            Files.move(source, target);
        } catch (FileAlreadyExistsException e) {
            throw new PackValidationException(List.of("目标能力包已存在，不覆盖：" + target.getFileName()));
        }
    }

    private static void zipRoot(Path root, Path current, ZipOutputStream zip,
                                Set<String> names) throws IOException {
        List<Path> children;
        try (Stream<Path> stream = Files.list(current)) {
            children = stream.sorted(Comparator.comparing(Path::toString)).toList();
        }
        for (Path child : children) {
            if (Files.isSymbolicLink(child)) throw new IOException("导出拒绝符号链接：" + child);
            Path relative = root.relativize(child);
            String name = relative.toString().replace(child.getFileSystem().getSeparator(), "/");
            Path resolved = root.resolve(relative).normalize();
            if (!resolved.startsWith(root)) throw new IOException("导出路径越界");
            if (Files.isDirectory(child, LinkOption.NOFOLLOW_LINKS)) {
                zipRoot(root, child, zip, names);
            } else if (Files.isRegularFile(child, LinkOption.NOFOLLOW_LINKS)) {
                if (!names.add(name)) throw new IOException("导出路径重复：" + name);
                zip.putNextEntry(new ZipEntry(name));
                Files.copy(child, zip);
                zip.closeEntry();
            } else {
                throw new IOException("导出只支持普通文件与目录：" + child);
            }
        }
        if (current.equals(root) && !names.contains("pack.json")) {
            throw new IOException("导出包缺少 pack.json");
        }
    }

    private static void ensureNoSymlink(Path trustedRoot, Path target) throws IOException {
        Path root = trustedRoot.toAbsolutePath().normalize();
        Path current = root;
        if (Files.isSymbolicLink(current)) throw new IOException("路径包含符号链接：" + current);
        Path relative = root.relativize(target.toAbsolutePath().normalize());
        for (Path part : relative) {
            current = current.resolve(part);
            if (Files.isSymbolicLink(current)) throw new IOException("路径包含符号链接：" + current);
        }
    }

    private static Path requireAbsolute(Path value, String label) {
        if (value == null) throw new IllegalArgumentException(label + "不能为空");
        return value.toAbsolutePath().normalize();
    }

    private static String readIfPresent(Path path) throws IOException {
        return Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)
                ? Files.readString(path) : "";
    }

    private static PackValidationException invalid(String message) {
        return new PackValidationException(List.of(message));
    }

    private static final class NonClosingOutputStream extends OutputStream {
        private final OutputStream delegate;
        private NonClosingOutputStream(OutputStream delegate) { this.delegate = delegate; }
        @Override public void write(int value) throws IOException { delegate.write(value); }
        @Override public void write(byte[] bytes, int offset, int length) throws IOException {
            delegate.write(bytes, offset, length);
        }
        @Override public void flush() throws IOException { delegate.flush(); }
        @Override public void close() throws IOException { flush(); }
    }

    private static void deleteTree(Path root) throws IOException {
        if (root == null || !Files.exists(root, LinkOption.NOFOLLOW_LINKS)) return;
        List<Path> paths;
        try (Stream<Path> stream = Files.walk(root)) {
            paths = stream.sorted(Comparator.reverseOrder()).toList();
        }
        IOException failure = null;
        for (Path path : paths) {
            try {
                Files.deleteIfExists(path);
            } catch (IOException e) {
                if (failure == null) failure = e; else failure.addSuppressed(e);
            }
        }
        if (failure != null) throw failure;
    }
}
