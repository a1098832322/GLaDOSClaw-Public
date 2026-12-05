package com.zl.ai.gladosclaw.tools;

import com.zl.ai.gladosclaw.agent.AgentExecutionContext;
import com.zl.ai.gladosclaw.security.OperationDescriptor;
import com.zl.ai.gladosclaw.security.SecurityApprovalService;
import com.zl.ai.gladosclaw.security.SecurityGuard;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.PathMatcher;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

/**
 * N-15：结构化受限源码检索。
 *
 * <p>服务端直接实现「root + 相对路径 + glob + 文本/正则 + 行范围 + 游标 +
 * 文件数/字节/耗时限制」，让只读检索在一次明确范围授权后不必逐次弹卡，
 * 也不必退回任意 shell 兜底。</p>
 *
 * <p><strong>边界（与需求口径一致）</strong>：</p>
 * <ul>
 *   <li>只读：不写、不删、不执行、不联网；目录/路径仍走与 read_file 相同的
 *       授权与目录边界（隔离工作区硬边界、越界转人工）。</li>
 *   <li>敏感凭据文件（.env/.pem/.key/id_rsa 等）与二进制文件一律不返回内容，
 *       只报告跳过计数与原因。</li>
 *   <li>单文件字节上限、总返回字节上限、文件数上限、耗时上限都显式限制；
 *       截断时返回 {@code nextCursor}，调用方凭游标续读，不静默丢结果。</li>
 *   <li>正则复杂度受控：模式长度上限、编译失败直接报错、不做嵌套量词回溯放大。</li>
 * </ul>
 */
public class SearchCodeTool implements Tool, SecurityApprovalAware, WorkspaceAware {

    private static final com.zl.ai.gladosclaw.logger.GladosClawLogger logger =
            com.zl.ai.gladosclaw.logger.GladosClawLogger.getLogger("tools.search_code");

    /** 单次返回的最大字节数（结果文本），超过即截断并给游标。 */
    static final int DEFAULT_MAX_BYTES = 32 * 1024;
    /** 单次扫描的最大文件数。 */
    static final int DEFAULT_MAX_FILES = 200;
    /** 单个文件的最大读取字节数；更大的文件跳过并计入 skipped。 */
    static final long MAX_FILE_BYTES = 2L * 1024 * 1024;
    /** 单次调用的墙钟预算。 */
    static final long DEFAULT_BUDGET_MS = 5_000L;
    /** 正则/关键词长度上限，避免超长模式拖垮编译与匹配。 */
    static final int MAX_PATTERN_LENGTH = 256;
    /** 命中行的最大展示长度。 */
    private static final int MAX_LINE_CHARS = 400;

    /** 敏感文件：内容一律不返回（只读检索也不外泄凭据）。 */
    private static final List<String> SENSITIVE_NAMES = List.of(
            ".env", ".env.local", ".npmrc", ".netrc", "id_rsa", "id_ed25519", "credentials", ".pgpass");
    private static final List<String> SENSITIVE_EXTENSIONS = List.of(
            "pem", "key", "p12", "pfx", "jks", "keystore", "der");

    /** 明显二进制/体积无意义的扩展名，直接跳过扫描。 */
    private static final List<String> BINARY_EXTENSIONS = List.of(
            "png", "jpg", "jpeg", "gif", "webp", "ico", "bmp", "pdf", "zip", "gz", "tar", "jar",
            "class", "so", "dylib", "dll", "exe", "bin", "woff", "woff2", "ttf", "mp3", "mp4", "mov");

    private final SecurityGuard securityGuard;
    private volatile SecurityApprovalService approvalService;
    private final ThreadLocal<String> approvalSessionKey = new ThreadLocal<>();
    private final ThreadLocal<AgentExecutionContext> approvalExecutionContext = new ThreadLocal<>();
    private final ThreadLocal<String> executionWorkspace = new ThreadLocal<>();

    public SearchCodeTool() {
        this.securityGuard = null;
    }

    public SearchCodeTool(SecurityGuard securityGuard) {
        this.securityGuard = securityGuard;
    }

    @Override
    public String name() {
        return "search_code";
    }

    @Override
    public String description() {
        return "在工作区内按 glob 过滤文件并用关键词/正则检索内容，支持行范围与游标续读；"
                + "只读，不写文件、不执行命令、不联网。";
    }

    @Override
    public Map<String, Object> parameters() {
        Map<String, Object> params = new HashMap<>();
        params.put("type", "object");

        Map<String, Object> properties = new HashMap<>();
        properties.put("path", param("string", "检索根目录（相对工作区；默认工作区根）"));
        properties.put("glob", param("string", "文件名 glob 过滤，如 *.java 或 **/*.md"));
        properties.put("query", param("string", "要检索的文本（默认子串匹配）"));
        properties.put("regex", param("boolean", "query 是否按正则解释（默认 false）"));
        properties.put("ignoreCase", param("boolean", "是否忽略大小写（默认 true）"));
        properties.put("recursive", param("boolean", "是否递归子目录（默认 true）"));
        properties.put("lineStart", param("integer", "只返回行号 >= 该值的命中（从 1 开始）"));
        properties.put("lineEnd", param("integer", "只返回行号 <= 该值的命中"));
        properties.put("cursor", param("string", "续读游标：上一次返回的 nextCursor"));
        properties.put("maxFiles", param("integer", "本次扫描文件数上限（默认 200，上限 2000）"));
        properties.put("maxBytes", param("integer", "本次返回字节上限（默认 32768，上限 262144）"));

        params.put("properties", properties);
        params.put("required", new String[]{"query"});
        return params;
    }

    private static Map<String, Object> param(String type, String description) {
        Map<String, Object> value = new HashMap<>();
        value.put("type", type);
        value.put("description", description);
        return value;
    }

    @Override
    public String execute(Map<String, Object> args) throws ToolException {
        String query = stringArg(args, "query");
        if (query == null || query.isBlank()) {
            throw new IllegalArgumentException("query 参数是必需的");
        }
        if (query.length() > MAX_PATTERN_LENGTH) {
            throw new IllegalArgumentException("query 过长（上限 " + MAX_PATTERN_LENGTH + " 字符）");
        }

        String rootArg = stringArg(args, "path");
        String resolvedRoot = resolvePath(rootArg == null || rootArg.isBlank() ? "." : rootArg);

        // 与 read_file/list_dir 同一授权与目录边界：越界路径仍转人工或拒绝。
        if (securityGuard != null) {
            String policyError = com.zl.ai.gladosclaw.security.FileOperationApproval.check(
                    securityGuard, approvalService, approvalSessionKey.get(),
                    approvalExecutionContext.get(), name(), OperationDescriptor.OperationKind.DIRECTORY_LIST,
                    resolvedRoot, true, false,
                    "Agent 请求在工作区内检索内容：" + resolvedRoot, "search " + resolvedRoot,
                    executionWorkspace.get(), executionWorkspace.get());
            if (policyError != null) throw new SecurityException(policyError);
        }

        Path root = Paths.get(resolvedRoot);
        if (!Files.exists(root)) {
            return "检索根目录不存在: " + resolvedRoot;
        }
        if (!Files.isDirectory(root)) {
            return "检索根不是目录: " + resolvedRoot;
        }

        Pattern pattern;
        try {
            pattern = compilePattern(query, boolArg(args, "regex", false), boolArg(args, "ignoreCase", true));
        } catch (PatternSyntaxException e) {
            throw new IllegalArgumentException("正则表达式非法: " + e.getDescription());
        }
        PathMatcher matcher = compileGlob(stringArg(args, "glob"));
        boolean recursive = boolArg(args, "recursive", true);
        int lineStart = intArg(args, "lineStart", 0);
        int lineEnd = intArg(args, "lineEnd", Integer.MAX_VALUE);
        int maxFiles = clamp(intArg(args, "maxFiles", DEFAULT_MAX_FILES), 1, 2_000);
        int maxBytes = clamp(intArg(args, "maxBytes", DEFAULT_MAX_BYTES), 1, 262_144);
        Cursor cursor = Cursor.decode(stringArg(args, "cursor"));

        long deadline = System.nanoTime() + DEFAULT_BUDGET_MS * 1_000_000L;
        List<Path> files;
        try {
            files = discover(root, matcher, recursive);
        } catch (IOException e) {
            throw new ToolException("检索目录失败: " + e.getMessage(), e);
        }

        int skippedSensitive = 0;
        int skippedBinary = 0;
        int skippedLarge = 0;
        int filesScanned = 0;
        int matchCount = 0;
        int emittedBytes = 0;
        boolean truncated = false;
        String nextCursor = null;
        StringBuilder out = new StringBuilder();

        for (Path file : files) {
            if (isCancelled()) {
                out.append("\n[检索已取消]");
                truncated = true;
                break;
            }
            if (System.nanoTime() > deadline) {
                out.append("\n[已达单次检索时间上限，结果可能不完整]");
                truncated = true;
                nextCursor = new Cursor(root.relativize(file).toString(), 0).encode();
                break;
            }
            if (filesScanned >= maxFiles) {
                truncated = true;
                nextCursor = new Cursor(root.relativize(file).toString(), 0).encode();
                break;
            }
            if (cursor != null && root.relativize(file).toString().compareTo(cursor.file()) < 0) {
                continue; // 游标之前的文件已返回过
            }
            String name = file.getFileName().toString().toLowerCase(Locale.ROOT);
            if (isSensitive(name)) { skippedSensitive++; continue; }
            if (isBinary(name)) { skippedBinary++; continue; }
            long size;
            try {
                size = Files.size(file);
            } catch (IOException e) {
                continue;
            }
            if (size > MAX_FILE_BYTES) { skippedLarge++; continue; }

            List<String> lines;
            try {
                lines = Files.readAllLines(file, StandardCharsets.UTF_8);
            } catch (IOException e) {
                // 解码失败（二进制或非 UTF-8）：按跳过处理，不返回乱码内容。
                skippedBinary++;
                continue;
            }
            filesScanned++;
            String relative = root.relativize(file).toString();
            int startAt = cursor != null && relative.equals(cursor.file())
                    ? Math.max(0, cursor.line() - 1) : 0;
            List<String> hits = new ArrayList<>();
            for (int i = startAt; i < lines.size(); i++) {
                int lineNo = i + 1;
                if (lineNo < lineStart || lineNo > lineEnd) continue;
                if (!pattern.matcher(lines.get(i)).find()) continue;
                String text = lines.get(i).trim();
                if (text.length() > MAX_LINE_CHARS) text = text.substring(0, MAX_LINE_CHARS) + "…";
                hits.add("  " + lineNo + ": " + text);
                matchCount++;
            }
            if (hits.isEmpty()) continue;

            String block = relative + " (" + hits.size() + " 命中)\n" + String.join("\n", hits) + "\n";
            if (emittedBytes + block.length() > maxBytes) {
                // 截断：尽可能多地返回本文件的命中行（至少一条，否则游标无法前进），
                // 并把游标指向该文件内第一条未返回的命中行，调用方凭游标续读。
                int emittedHits = 0;
                StringBuilder partial = new StringBuilder(relative + " (" + hits.size() + " 命中)\n");
                for (String hit : hits) {
                    if (emittedBytes + partial.length() + hit.length() + 1 > maxBytes && emittedHits > 0) break;
                    partial.append(hit).append("\n");
                    emittedHits++;
                }
                if (emittedHits > 0) {
                    out.append(partial);
                    emittedBytes += partial.length();
                }
                truncated = true;
                // 游标存 1-based 行号；下一次以 line()-1 作为 0-based 起始索引续读。
                nextCursor = new Cursor(relative, startAt + emittedHits + 1).encode();
                break;
            }
            out.append(block);
            emittedBytes += block.length();
        }

        StringBuilder summary = new StringBuilder();
        summary.append("检索完成：").append(matchCount).append(" 处命中，扫描 ")
                .append(filesScanned).append(" 个文件");
        if (truncated) summary.append("（结果已截断）");
        summary.append("\n");
        if (skippedSensitive > 0) summary.append("跳过敏感文件 ").append(skippedSensitive).append(" 个；");
        if (skippedBinary > 0) summary.append("跳过二进制/非文本 ").append(skippedBinary).append(" 个；");
        if (skippedLarge > 0) summary.append("跳过超大文件 ").append(skippedLarge).append(" 个；");
        if (skippedSensitive + skippedBinary + skippedLarge > 0) summary.append("\n");
        if (nextCursor != null) summary.append("nextCursor: ").append(nextCursor).append("\n");

        return summary.append(out).toString();
    }

    private static Pattern compilePattern(String query, boolean regex, boolean ignoreCase) {
        int flags = ignoreCase ? Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE : 0;
        // 非正则模式按字面量编译，避免把用户输入当元字符（也避免正则回溯）。
        return regex ? Pattern.compile(query, flags) : Pattern.compile(Pattern.quote(query), flags);
    }

    private PathMatcher compileGlob(String glob) {
        if (glob == null || glob.isBlank()) return null;
        try {
            return FileSystems.getDefault().getPathMatcher("glob:" + glob.trim());
        } catch (RuntimeException e) {
            logger.warn("Invalid glob for search_code, ignoring", Map.of("glob", glob));
            return null;
        }
    }

    private List<Path> discover(Path root, PathMatcher matcher, boolean recursive) throws IOException {
        List<Path> files = new ArrayList<>();
        if (recursive) {
            try (var stream = Files.walk(root)) {
                stream.filter(Files::isRegularFile)
                        .filter(path -> matcher == null || matcher.matches(path.getFileName())
                                || matcher.matches(root.relativize(path)))
                        .forEach(files::add);
            }
        } else {
            try (var stream = Files.list(root)) {
                stream.filter(Files::isRegularFile)
                        .filter(path -> matcher == null || matcher.matches(path.getFileName()))
                        .forEach(files::add);
            }
        }
        // 确定性顺序（相对路径升序）：游标续读才有稳定语义。
        files.sort(Comparator.comparing(path -> root.relativize(path).toString()));
        return files;
    }

    private static boolean isSensitive(String lowerName) {
        if (SENSITIVE_NAMES.contains(lowerName)) return true;
        for (String extension : SENSITIVE_EXTENSIONS) {
            if (lowerName.endsWith("." + extension)) return true;
        }
        return false;
    }

    private static boolean isBinary(String lowerName) {
        int dot = lowerName.lastIndexOf('.');
        if (dot < 0 || dot == lowerName.length() - 1) return false;
        return BINARY_EXTENSIONS.contains(lowerName.substring(dot + 1));
    }

    private boolean isCancelled() {
        AgentExecutionContext context = approvalExecutionContext.get();
        return context != null && context.cancellationToken() != null
                && context.cancellationToken().isCancelled();
    }

    private String resolvePath(String path) {
        Path candidate = Paths.get(path);
        if (candidate.isAbsolute()) return path;
        String base = executionWorkspace.get();
        if (base != null && !base.isBlank()) return Paths.get(base, path).normalize().toString();
        if (securityGuard == null || securityGuard.getWorkspace() == null) return path;
        return Paths.get(securityGuard.getWorkspace(), path).normalize().toString();
    }

    private static String stringArg(Map<String, Object> args, String key) {
        Object value = args.get(key);
        return value == null ? null : String.valueOf(value);
    }

    private static boolean boolArg(Map<String, Object> args, String key, boolean fallback) {
        Object value = args.get(key);
        if (value instanceof Boolean bool) return bool;
        if (value instanceof String text) return Boolean.parseBoolean(text.trim());
        return fallback;
    }

    private static int intArg(Map<String, Object> args, String key, int fallback) {
        Object value = args.get(key);
        if (value instanceof Number number) return number.intValue();
        if (value instanceof String text) {
            try {
                return Integer.parseInt(text.trim());
            } catch (NumberFormatException ignored) {
                return fallback;
            }
        }
        return fallback;
    }

    private static int clamp(int value, int min, int max) {
        return Math.max(min, Math.min(max, value));
    }

    /** 续读游标：文件相对路径 + 该文件内的起始行号（1-based）。 */
    record Cursor(String file, int line) {
        String encode() {
            return java.util.Base64.getUrlEncoder().withoutPadding()
                    .encodeToString((file + "\u001f" + line).getBytes(StandardCharsets.UTF_8));
        }

        static Cursor decode(String raw) {
            if (raw == null || raw.isBlank()) return null;
            try {
                String text = new String(java.util.Base64.getUrlDecoder().decode(raw.trim()), StandardCharsets.UTF_8);
                int separator = text.lastIndexOf('\u001f');
                if (separator <= 0) return null;
                return new Cursor(text.substring(0, separator),
                        Integer.parseInt(text.substring(separator + 1)));
            } catch (RuntimeException ignored) {
                // 游标非法：按从头检索处理，不报错阻断。
                return null;
            }
        }
    }

    @Override public void setApprovalService(SecurityApprovalService service) { this.approvalService = service; }
    @Override public void setApprovalSessionKey(String sessionKey) { approvalSessionKey.set(sessionKey); }
    @Override public void setApprovalExecutionContext(AgentExecutionContext context) {
        if (context == null) approvalExecutionContext.remove(); else approvalExecutionContext.set(context);
    }
    @Override public void clearApprovalContext() { approvalSessionKey.remove(); approvalExecutionContext.remove(); }
    @Override public void setExecutionWorkspace(String workspace) {
        if (workspace == null) executionWorkspace.remove(); else executionWorkspace.set(workspace);
    }
    @Override public void clearExecutionWorkspace() { executionWorkspace.remove(); }
}
