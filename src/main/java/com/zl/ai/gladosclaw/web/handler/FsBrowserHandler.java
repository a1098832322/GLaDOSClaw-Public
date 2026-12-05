package com.zl.ai.gladosclaw.web.handler;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;
import com.zl.ai.gladosclaw.config.Config;
import com.zl.ai.gladosclaw.config.PathResolver;
import com.zl.ai.gladosclaw.logger.GladosClawLogger;
import com.zl.ai.gladosclaw.web.SecurityMiddleware;
import com.zl.ai.gladosclaw.web.WebUtils;

import java.io.File;
import java.io.IOException;
import java.nio.file.AccessDeniedException;
import java.nio.file.DirectoryIteratorException;
import java.nio.file.DirectoryStream;
import java.nio.file.FileSystemException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * 应用内目录选择器后端（{@code /api/fs}）。
 *
 * <p>背景：Windows 上系统文件夹对话框（WinForms {@code FolderBrowserDialog}）会在 UI 线程同步
 * 枚举整棵目录树，OneDrive / 网络盘 / 巨型目录下能卡住数分钟。应用内选择器只按需列一层，
 * 目录再多也不会拖住界面（需求：Windows 工作空间选择器卡死，2026-11-13）。</p>
 *
 * <p>边界：</p>
 * <ul>
 *   <li>只列<b>一层</b>目录，从不递归；单次最多 {@value #MAX_ENTRIES} 个文件夹、最多扫描
 *       {@value #MAX_SCANNED} 个条目，超出即置 {@code truncated}；</li>
 *   <li>可浏览范围限定在「用户主目录 + 当前工作空间 + 系统挂载点/盘符」，超出返回
 *       {@code PATH_OUT_OF_SCOPE}；符号链接解析后仍越界的一律不列出（防逃逸）；</li>
 *   <li>隐藏文件、系统目录（{@code $RECYCLE.BIN}、{@code System Volume Information} 等）不列出；</li>
 *   <li>写操作只有 {@code mkdir}，且只能建目标目录下的<b>单层</b>子目录。</li>
 * </ul>
 */
public class FsBrowserHandler {

    public static final String API_FS = "/api/fs";
    public static final String API_FS_LIST = "/api/fs/list";
    public static final String API_FS_STAT = "/api/fs/stat";
    public static final String API_FS_MKDIR = "/api/fs/mkdir";

    /** 单次最多返回的文件夹数（需求 §4.2.1：上限 1000 条，超出截断并标记）。 */
    static final int MAX_ENTRIES = 1000;
    /** 单次最多检查的目录条目数：避免在几十万文件的目录上把请求拖成分钟级。 */
    static final int MAX_SCANNED = 20_000;
    /** stat 统计顶层条目数的上限（仅用于大目录预警）。 */
    static final int MAX_STAT_ENTRIES = 50_001;
    private static final int MAX_NAME_LENGTH = 100;

    /** Windows 上即便属性没有隐藏位也不该出现在选择器里的目录。 */
    private static final Set<String> SYSTEM_NAMES = Set.of(
            "$recycle.bin", "system volume information", "recovery", "config.msi",
            "documents and settings", "perflogs", "msocache");

    private static final GladosClawLogger logger = GladosClawLogger.getLogger("web");

    private final Config config;
    private final SecurityMiddleware security;

    public FsBrowserHandler(Config config, SecurityMiddleware security) {
        this.config = config;
        this.security = security;
    }

    /** 可浏览根：主目录、工作空间、系统挂载点（Windows 盘符 / macOS 卷 / Linux 挂载目录）。 */
    private record Root(String name, Path path) { }

    private record Entry(String name, long lastModified) { }

    /** 路径解析失败（已带 HTTP 状态与错误码），直接映射成响应。 */
    private static class ScopeException extends Exception {
        final int status;
        final String code;

        ScopeException(int status, String code, String message) {
            super(message);
            this.status = status;
            this.code = code;
        }
    }

    public void handle(HttpExchange exchange) throws IOException {
        if (!security.preCheck(exchange)) return;
        String path = exchange.getRequestURI().getPath();
        String method = exchange.getRequestMethod();
        String corsOrigin = config.getGateway().getCorsOrigin();
        try {
            if (API_FS_LIST.equals(path) && WebUtils.HTTP_METHOD_GET.equals(method)) {
                handleList(exchange, corsOrigin);
            } else if (API_FS_STAT.equals(path) && WebUtils.HTTP_METHOD_GET.equals(method)) {
                handleStat(exchange, corsOrigin);
            } else if (API_FS_MKDIR.equals(path) && WebUtils.HTTP_METHOD_POST.equals(method)) {
                handleMkdir(exchange, corsOrigin);
            } else {
                WebUtils.sendNotFound(exchange, corsOrigin);
            }
        } catch (ScopeException e) {
            sendError(exchange, e.status, e.code, e.getMessage(), corsOrigin);
        } catch (Exception e) {
            logger.error("FS browse API error", Map.of("error", String.valueOf(e.getMessage())));
            WebUtils.sendJson(exchange, 500, WebUtils.internalErrorJson(), corsOrigin);
        }
    }

    // ------------------------------------------------------------------ 路由

    /**
     * 列出指定目录的直接子文件夹（不递归）。
     *
     * <p>响应：{@code {ok, path, entries:[{name,type,size,lastModified}], truncated, scanned, roots}}。
     * 只返回文件夹——选择器只允许选目录，列文件既无意义又会让目录页体积翻倍。</p>
     */
    private void handleList(HttpExchange exchange, String corsOrigin) throws IOException, ScopeException {
        String raw = getQueryParam(exchange, "path");
        List<Root> roots = allowedRoots();
        Path dir = resolveDir(raw, roots);

        List<Entry> found = new ArrayList<>();
        boolean truncated = false;
        int scanned = 0;
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(dir)) {
            for (Path candidate : stream) {
                if (++scanned > MAX_SCANNED) {
                    truncated = true;
                    break;
                }
                if (!isBrowsableDirectory(candidate, roots)) continue;
                if (found.size() >= MAX_ENTRIES) {
                    truncated = true;
                    break;
                }
                found.add(new Entry(candidate.getFileName().toString(), lastModified(candidate)));
            }
        } catch (AccessDeniedException e) {
            throw new ScopeException(403, "PATH_NOT_ACCESSIBLE", "无权访问该目录");
        } catch (FileSystemException e) {
            throw new ScopeException(404, "PATH_NOT_ACCESSIBLE", "目录不存在或无权访问");
        } catch (DirectoryIteratorException | IOException e) {
            throw new ScopeException(404, "PATH_NOT_ACCESSIBLE", "目录读取失败");
        }

        found.sort(Comparator.comparing(Entry::name, String.CASE_INSENSITIVE_ORDER));

        ObjectNode result = WebUtils.MAPPER.createObjectNode();
        result.put("ok", true);
        result.put("path", dir.toString());
        ArrayNode entries = WebUtils.MAPPER.createArrayNode();
        for (Entry entry : found) {
            ObjectNode node = WebUtils.MAPPER.createObjectNode();
            node.put("name", entry.name());
            node.put("type", "directory");
            node.put("size", 0);
            node.put("lastModified", entry.lastModified());
            entries.add(node);
        }
        result.set("entries", entries);
        result.put("truncated", truncated);
        result.put("scanned", scanned);
        result.set("roots", rootsJson(roots));
        WebUtils.sendJson(exchange, 200, result, corsOrigin);
    }

    /**
     * 路径探针：存在性 / 是否目录 / 可写 / 顶层条目数。
     *
     * <p>手动输入路径的校验与大目录预警都走这里；只有 {@code count=1} 时才统计条目数，
     * 因为在大目录上数一遍本身就要时间。</p>
     */
    private void handleStat(HttpExchange exchange, String corsOrigin) throws IOException, ScopeException {
        String raw = getQueryParam(exchange, "path");
        if (raw == null || raw.isBlank()) {
            throw new ScopeException(400, "PATH_NOT_ACCESSIBLE", "缺少路径参数");
        }
        List<Root> roots = allowedRoots();
        Path requested = parsePath(raw);
        if (!Files.exists(requested, LinkOption.NOFOLLOW_LINKS)) {
            throw new ScopeException(404, "PATH_NOT_ACCESSIBLE", "目录不存在或无权访问");
        }
        Path real;
        try {
            real = requested.toRealPath();
        } catch (IOException e) {
            throw new ScopeException(404, "PATH_NOT_ACCESSIBLE", "目录不存在或无权访问");
        }
        if (!withinRoots(real, roots)) {
            throw new ScopeException(403, "PATH_OUT_OF_SCOPE", "路径超出可浏览范围");
        }
        if (!Files.isDirectory(real)) {
            throw new ScopeException(400, "PATH_NOT_DIRECTORY", "该路径不是目录");
        }

        ObjectNode result = WebUtils.MAPPER.createObjectNode();
        result.put("ok", true);
        result.put("path", real.toString());
        result.put("exists", true);
        result.put("isDirectory", true);
        result.put("readable", Files.isReadable(real));
        result.put("writable", Files.isWritable(real));
        if ("1".equals(getQueryParam(exchange, "count"))) {
            int[] counted = countTopLevel(real);
            result.put("entryCount", counted[0]);
            result.put("entryCountTruncated", counted[1] == 1);
        }
        WebUtils.sendJson(exchange, 200, result, corsOrigin);
    }

    /** 在指定目录下创建单层子目录。 */
    private void handleMkdir(HttpExchange exchange, String corsOrigin) throws IOException, ScopeException {
        JsonNode body;
        try {
            body = WebUtils.MAPPER.readTree(WebUtils.readRequestBodyLimited(exchange));
        } catch (Exception invalid) {
            throw new ScopeException(400, "MKDIR_FAILED", "请求格式不正确");
        }
        String parentRaw = body.path("path").asText("");
        String name = body.path("name").asText("").trim();
        String invalid = validateName(name);
        if (invalid != null) throw new ScopeException(400, "MKDIR_FAILED", invalid);

        List<Root> roots = allowedRoots();
        Path parent = resolveDir(parentRaw, roots);
        Path target = parent.resolve(name);
        if (Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
            throw new ScopeException(409, "MKDIR_FAILED", "同名文件夹已存在");
        }
        try {
            Files.createDirectory(target);
        } catch (IOException e) {
            throw new ScopeException(400, "MKDIR_FAILED", "创建文件夹失败：" + safeMessage(e));
        }
        ObjectNode result = WebUtils.MAPPER.createObjectNode();
        result.put("ok", true);
        result.put("created", target.toString());
        WebUtils.sendJson(exchange, 200, result, corsOrigin);
    }

    // ------------------------------------------------------------------ 路径与范围

    /**
     * 解析用户路径并要求它是可浏览范围内的目录。
     *
     * <p>先按真实路径判定归属，符号链接不能把请求带出允许根；随后才判定「是不是目录」，
     * 这样给一个文件路径时得到的是 {@code PATH_NOT_DIRECTORY} 而不是含糊的「不存在」。</p>
     */
    private Path resolveDir(String raw, List<Root> roots) throws ScopeException {
        if (raw == null || raw.isBlank()) {
            throw new ScopeException(400, "PATH_NOT_ACCESSIBLE", "缺少路径参数");
        }
        Path requested = parsePath(raw);
        if (!Files.exists(requested)) {
            throw new ScopeException(404, "PATH_NOT_ACCESSIBLE", "目录不存在或无权访问");
        }
        Path real;
        try {
            real = requested.toRealPath();
        } catch (IOException | RuntimeException e) {
            throw new ScopeException(404, "PATH_NOT_ACCESSIBLE", "目录不存在或无权访问");
        }
        if (!withinRoots(real, roots)) {
            throw new ScopeException(403, "PATH_OUT_OF_SCOPE", "路径超出可浏览范围");
        }
        if (!Files.isDirectory(real)) {
            throw new ScopeException(400, "PATH_NOT_DIRECTORY", "该路径不是目录");
        }
        return real;
    }

    private static Path parsePath(String raw) throws ScopeException {
        try {
            String expanded = PathResolver.expandHome(raw.trim());
            return Paths.get(expanded).toAbsolutePath().normalize();
        } catch (RuntimeException e) {
            throw new ScopeException(400, "PATH_NOT_ACCESSIBLE", "路径格式不正确");
        }
    }

    /**
     * 可浏览根。
     *
     * <p>选择工作空间本质上是「在磁盘上挑一个目录」，所以范围不能只有当前工作空间
     * （否则永远选不到新目录），但也不能是整个文件系统（接口会被当成通用目录枚举器）。
     * 折中：主目录 + 当前工作空间 + 系统挂载点。Windows 上盘符是挂载点，等价于
     * 「所有本地磁盘」；POSIX 上只有卷/挂载目录，{@code /etc} 之类仍被挡在外面。</p>
     */
    private List<Root> allowedRoots() {
        Map<Path, String> roots = new LinkedHashMap<>();
        addRoot(roots, "主目录", System.getProperty("user.home"));
        addRoot(roots, "工作空间", config.getWorkspacePath());
        if (isWindows()) {
            File[] volumes = File.listRoots();
            if (volumes != null) {
                for (File volume : volumes) {
                    String label = volume.getPath();
                    addRoot(roots, label.endsWith("\\") ? label.substring(0, label.length() - 1) : label, label);
                }
            }
        } else {
            addRoot(roots, "卷", "/Volumes");
            addRoot(roots, "挂载点", "/media");
            addRoot(roots, "挂载点", "/mnt");
        }
        List<Root> list = new ArrayList<>();
        roots.forEach((path, name) -> list.add(new Root(name, path)));
        return list;
    }

    private static void addRoot(Map<Path, String> roots, String name, String raw) {
        if (raw == null || raw.isBlank()) return;
        try {
            Path path = Paths.get(PathResolver.expandHome(raw)).toAbsolutePath().normalize();
            if (!Files.isDirectory(path)) return;
            Path real = path.toRealPath();
            roots.putIfAbsent(real, name);
        } catch (IOException | RuntimeException ignored) {
            // 单个根不可用不影响其余根；范围退化为更严格而不是更宽松。
        }
    }

    private static boolean withinRoots(Path candidate, List<Root> roots) {
        for (Root root : roots) {
            if (candidate.startsWith(root.path())) return true;
        }
        return false;
    }

    /**
     * 条目是否该出现在选择器里：必须是目录、不是隐藏项、不是系统目录，
     * 且符号链接解析后仍不越界。
     */
    private static boolean isBrowsableDirectory(Path candidate, List<Root> roots) {
        String name = candidate.getFileName() == null ? "" : candidate.getFileName().toString();
        if (name.isEmpty()) return false;
        if (SYSTEM_NAMES.contains(name.toLowerCase(Locale.ROOT))) return false;
        try {
            if (Files.isHidden(candidate)) return false;
            if (!Files.isDirectory(candidate)) return false;
            if (Files.isSymbolicLink(candidate)) {
                // 链接本身可能指向允许范围之外：解析后仍要落在允许根内才列出。
                return withinRoots(candidate.toRealPath(), roots);
            }
            return true;
        } catch (IOException | RuntimeException e) {
            // 单个条目不可读（权限、被占用、路径过长）时跳过，不让整页失败。
            return false;
        }
    }

    private static long lastModified(Path path) {
        try {
            return Files.getLastModifiedTime(path).toMillis();
        } catch (IOException e) {
            return 0L;
        }
    }

    /** @return {@code [count, truncated]} */
    private static int[] countTopLevel(Path dir) {
        int count = 0;
        int truncated = 0;
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(dir)) {
            for (Path ignored : stream) {
                count += 1;
                if (count >= MAX_STAT_ENTRIES) {
                    truncated = 1;
                    break;
                }
            }
        } catch (IOException e) {
            return new int[] { 0, 0 };
        }
        return new int[] { count, truncated };
    }

    private static String validateName(String name) {
        if (name.isEmpty()) return "文件夹名称不能为空";
        if (name.length() > MAX_NAME_LENGTH) return "文件夹名称过长（最多 " + MAX_NAME_LENGTH + " 个字符）";
        if (".".equals(name) || "..".equals(name)) return "文件夹名称不能是 . 或 ..";
        for (int i = 0; i < name.length(); i++) {
            char c = name.charAt(i);
            if (c < 0x20) return "文件夹名称包含非法字符";
            if ("/\\:*?\"<>|".indexOf(c) >= 0) return "文件夹名称不能包含 / \\ : * ? \" < > |";
        }
        return null;
    }

    private static boolean isWindows() {
        return System.getProperty("os.name", "").toLowerCase(Locale.ROOT).startsWith("windows");
    }

    private static String safeMessage(Exception e) {
        String message = e.getMessage();
        if (message == null || message.isBlank()) return "未知错误";
        return message.length() > 200 ? message.substring(0, 200) : message;
    }

    private static ArrayNode rootsJson(List<Root> roots) {
        ArrayNode array = WebUtils.MAPPER.createArrayNode();
        for (Root root : roots) {
            ObjectNode node = WebUtils.MAPPER.createObjectNode();
            node.put("name", root.name());
            node.put("path", root.path().toString());
            array.add(node);
        }
        return array;
    }

    private static void sendError(HttpExchange exchange, int status, String code, String message,
                                  String corsOrigin) throws IOException {
        ObjectNode node = WebUtils.MAPPER.createObjectNode();
        node.put("ok", false);
        node.put("code", code);
        node.put("error", message);
        WebUtils.sendJson(exchange, status, node, corsOrigin);
    }

    private static String getQueryParam(HttpExchange exchange, String name) {
        return WebUtils.queryParam(exchange, name);
    }
}
