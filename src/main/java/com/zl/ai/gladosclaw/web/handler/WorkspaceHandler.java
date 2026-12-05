package com.zl.ai.gladosclaw.web.handler;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;
import com.zl.ai.gladosclaw.config.Config;
import com.zl.ai.gladosclaw.logger.GladosClawLogger;
import com.zl.ai.gladosclaw.config.PathResolver;
import com.zl.ai.gladosclaw.util.FileWriteCoordinator;
import com.zl.ai.gladosclaw.web.SecurityMiddleware;
import com.zl.ai.gladosclaw.web.WebUtils;
import com.zl.ai.gladosclaw.session.SessionManager;

import java.io.IOException;
import java.io.OutputStream;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 处理工作空间文件 API（/api/workspace）。
 *
 * <p>写入路径（UX-03 / SAFE-04）统一遵循三条约束：</p>
 * <ol>
 *   <li>路径由真实路径（{@code toRealPath}）解析后判定归属，符号链接不能穿出工作空间；</li>
 *   <li>同一目标路径的版本比较与写入在同一把锁内完成，避免并发写互相覆盖；</li>
 *   <li>写入先落同目录临时文件再原子替换，失败时原文不变、临时文件被清理。</li>
 * </ol>
 */
public class WorkspaceHandler {

    private static final GladosClawLogger logger = GladosClawLogger.getLogger("web");

    /**
     * 梦境日记文件名。它与后台梦境整理共用同一个文件，保存冲突需要给出
     * 比"已被其他会话修改"更具体的原因（需求 §10.4）。
     */
    private static final String DREAM_DIARY_FILE = "DREAMS.md";
    private static final int SUMMARY_MAX_FILES = 10_000;
    private static final int SUMMARY_MAX_DIRECTORIES = 2_000;
    private static final int SUMMARY_MAX_DEPTH = 12;
    private static final int SUMMARY_RECENT_LIMIT = 8;
    private static final Set<String> SUMMARY_SKIP_DIRECTORIES = Set.of(".git", "node_modules", "uploads");

    private record WorkspaceSummaryFile(String path, long size, long lastModified) {}

    private final Config config;
    private final SecurityMiddleware security;
    /** 团队会话归属：仅在启用隔离时用于过滤 DREAMS.md 中的他人日记分区。 */
    private final com.zl.ai.gladosclaw.team.TeamSessionStore teamSessionStore;
    private final SessionManager sessionManager;

    public WorkspaceHandler(Config config, SecurityMiddleware security) {
        this(config, security, null, null);
    }

    public WorkspaceHandler(Config config, SecurityMiddleware security,
                            com.zl.ai.gladosclaw.team.TeamSessionStore teamSessionStore) {
        this(config, security, teamSessionStore, null);
    }

    public WorkspaceHandler(Config config, SecurityMiddleware security,
                            com.zl.ai.gladosclaw.team.TeamSessionStore teamSessionStore,
                            SessionManager sessionManager) {
        this.config = config;
        this.security = security;
        this.teamSessionStore = teamSessionStore;
        this.sessionManager = sessionManager;
    }

    /**
     * 当前请求的 DREAMS.md 视图用户。
     *
     * <p>只有启用用户隔离时才按 actor 过滤日记分区：单用户部署（未启用团队）里
     * {@code currentUsername} 返回的 "owner" 会让旧的共享日记分区凭空消失，所以这里
     * 必须先确认策略真的要求隔离。</p>
     */
    private String diaryViewActor(HttpExchange exchange) {
        return com.zl.ai.gladosclaw.web.TeamDiaryAccessPolicy
                .of(config, teamSessionStore).enforcesIsolation()
                ? security.currentUsername(exchange) : null;
    }

    private boolean isolationEnforced() {
        return com.zl.ai.gladosclaw.web.TeamDiaryAccessPolicy
                .of(config, teamSessionStore).enforcesIsolation();
    }

    /**
     * 目标路径是否就是工作空间根目录下的 DREAMS.md（验收 §1 P0）。
     *
     * <p>判定基于<b>已规范化、已解析真实路径</b>的 {@link Path}，而不是请求里的原始
     * 字符串：这样绝对路径、相对路径、URL 编码、符号链接、以及 {@code dreams.md}
     * 大小写变体都会落到同一个判定上。此前的通用 {@code /api/workspace/content}
     * 路由只比字符串（甚至什么都不比），成为绕过用户隔离读取他人日记分区的旁路。</p>
     */
    private static boolean isSharedDreamDiary(Path target, String workspace) {
        if (target == null) return false;
        Path parent = target.getParent();
        Path fileName = target.getFileName();
        if (parent == null || fileName == null) return false;
        if (!fileName.toString().equalsIgnoreCase(DREAM_DIARY_FILE)) return false;
        return parent.equals(workspaceRootOrNull(workspace));
    }

    /**
     * 目标是否是 DREAMS.md 的派生文件（认领前的备份 {@code DREAMS.md.bak-<ts>}、
     * 原子写入的临时文件 {@code DREAMS.md.tmp}）。
     *
     * <p>这类文件装的是<b>整份未过滤</b>的 DREAMS.md，包含每个用户的日记分区。
     * 它们此前完全不在隔离判定范围内（判定只认文件名恰为 {@code DREAMS.md}），
     * 于是任何团队成员都能用 {@code GET /api/workspace/content?path=DREAMS.md.bak-…}
     * 读到所有人的日记原文——而认领流程本身每次都会生成这样一个备份。</p>
     */
    private static boolean isDreamDiaryArtifact(Path target, String workspace) {
        if (target == null) return false;
        Path parent = target.getParent();
        Path fileName = target.getFileName();
        if (parent == null || fileName == null) return false;
        String name = fileName.toString();
        if (name.length() <= DREAM_DIARY_FILE.length()) return false;
        if (!name.regionMatches(true, 0, DREAM_DIARY_FILE, 0, DREAM_DIARY_FILE.length())) return false;
        String suffix = name.substring(DREAM_DIARY_FILE.length());
        if (!suffix.startsWith(".bak-") && !suffix.equals(".tmp")) return false;
        return parent.equals(workspaceRootOrNull(workspace));
    }

    /**
     * 隔离模式下拒绝通过 API 触碰日记派生文件：它们没有面向用户的使用场景，
     * 却携带全量日记内容。拒绝而不是返回过滤视图——备份不是"某人的日记视图"。
     */
    private boolean refuseDreamDiaryArtifact(HttpExchange exchange, Path target,
                                             String workspace, String corsOrigin) throws IOException {
        if (!isolationEnforced() || !isDreamDiaryArtifact(target, workspace)) return false;
        WebUtils.sendJson(exchange, 403, WebUtils.errorJson(
                "团队模式下不能通过 API 访问 DREAMS.md 的备份/临时文件："
                        + "它们包含所有用户的日记分区。"), corsOrigin);
        return true;
    }

    /** 工作空间根的真实路径；不存在时退回规范化绝对路径，供归属比较使用。 */
    private static Path workspaceRootOrNull(String workspace) {        Path root = Paths.get(expandTilde(workspace)).toAbsolutePath().normalize();
        try {
            return Files.exists(root) ? root.toRealPath() : root;
        } catch (IOException e) {
            return root;
        }
    }

    /** 定位 DREAMS.md 的真实路径（用于删除/重命名等会整体影响共享文件的操作）。 */
    private static String dreamDiaryRealPath(String workspace) {
        Path root = workspaceRootOrNull(workspace);
        for (String name : new String[] { "DREAMS.md", "dreams.md" }) {
            Path candidate = root.resolve(name);
            if (Files.exists(candidate)) {
                try {
                    return candidate.toRealPath().toString();
                } catch (IOException ignored) {
                    return candidate.toString();
                }
            }
        }
        return root.resolve(DREAM_DIARY_FILE).toString();
    }

    /**
     * 路径被拒绝或工作空间不可用。带明确的 HTTP 状态，避免落入
     * {@link #handle} 的兜底 500 而丢掉原因。
     */
    private static final class WorkspacePathException extends IOException {
        private final int status;

        WorkspacePathException(int status, String message) {
            super(message);
            this.status = status;
        }
    }

    private String resolveWorkspace(HttpExchange exchange) throws IOException {
        String sessionKey = getQueryParam(exchange, "sessionKey");
        if (sessionKey == null || sessionKey.isBlank() || sessionManager == null) {
            return config.getWorkspacePath();
        }
        if (!sessionManager.getSessionKeys().contains(sessionKey)) {
            throw new WorkspacePathException(404, "会话不存在");
        }
        if (config.getTeam().isEnabled() && teamSessionStore != null
                && !teamSessionStore.canView(sessionKey, security.currentUsername(exchange), config.getTeam())) {
            throw new WorkspacePathException(403, "无权访问该会话工作空间");
        }
        return com.zl.ai.gladosclaw.web.ConversationWorkspaceResolver.resolve(
                config, sessionManager.getOrCreate(sessionKey));
    }

    /** 取会话对象（供本地文件通道判定允许根）；无会话时返回 null。 */
    private com.zl.ai.gladosclaw.session.Session resolveSession(HttpExchange exchange) throws IOException {
        String sessionKey = getQueryParam(exchange, "sessionKey");
        if (sessionKey == null || sessionKey.isBlank()) return null;
        if (sessionManager == null || !sessionManager.getSessionKeys().contains(sessionKey)) {
            throw new WorkspacePathException(404, "会话不存在");
        }
        if (config.getTeam().isEnabled() && teamSessionStore != null
                && !teamSessionStore.canView(sessionKey, security.currentUsername(exchange), config.getTeam())) {
            throw new WorkspacePathException(403, "无权访问该会话工作空间");
        }
        return sessionManager.getOrCreate(sessionKey);
    }

    /**
     * 受控本地媒体读取（{@code GET /api/local-file?path=…}）。
     *
     * <p>只回允许的媒体字节：范围由 {@link com.zl.ai.gladosclaw.web.LocalFileAccessPolicy} 限定，
     * SVG 额外附加 CSP 响应头禁止其内部脚本与外部请求——SVG 是唯一可执行脚本的图片类型，
     * 而这条路由是可以被直接打开的 URL，不能只依赖 {@code <img>} 不执行脚本这一前提。</p>
     */
    private void handleLocalFile(HttpExchange exchange, String corsOrigin) throws IOException {
        String rawPath = getQueryParam(exchange, "path");
        Path real;
        com.zl.ai.gladosclaw.session.Session session;
        try {
            session = resolveSession(exchange);
            real = com.zl.ai.gladosclaw.web.LocalFileAccessPolicy.resolveReadable(
                    config, session, rawPath);
        } catch (WorkspacePathException e) {
            WebUtils.sendJson(exchange, e.status, WebUtils.errorJson(e.getMessage()), corsOrigin);
            return;
        } catch (IllegalArgumentException e) {
            WebUtils.sendJson(exchange, 400, WebUtils.errorJson(e.getMessage()), corsOrigin);
            return;
        } catch (SecurityException e) {
            WebUtils.sendJson(exchange, 403, WebUtils.errorJson(e.getMessage()), corsOrigin);
            return;
        }

        // uploads 的读取必须经过附件归属校验，不能用本地预览接口绕过。
        for (Path root : com.zl.ai.gladosclaw.web.LocalFileAccessPolicy.allowedWorkspaceRoots(config, session)) {
            Path uploads = root.resolve("uploads");
            if (Files.exists(uploads)) uploads = uploads.toRealPath();
            if (real.startsWith(uploads)) {
                Path defaultRoot = workspaceRootOrNull(config.getWorkspacePath());
                if (root.equals(defaultRoot) && "svg".equals(com.zl.ai.gladosclaw.web.LocalFileAccessPolicy.extensionOf(real.getFileName().toString()))) {
                    String relative = "uploads/" + uploads.relativize(real).toString().replace('\\', '/');
                    if (com.zl.ai.gladosclaw.web.session.AttachmentOwnershipStore.shared(config.getWorkspacePath())
                            .canRead(config, security.currentUsername(exchange), relative)) break;
                }
                WebUtils.sendJson(exchange, 403, WebUtils.errorJson("附件请使用 /api/files/ 访问"), corsOrigin);
                return;
            }
        }

        String fileName = real.getFileName().toString();
        String ext = com.zl.ai.gladosclaw.web.LocalFileAccessPolicy.extensionOf(fileName);
        long size = Files.size(real);
        long limit = com.zl.ai.gladosclaw.web.LocalFileAccessPolicy.maxBytesOf(ext);
        if (size > limit) {
            WebUtils.sendJson(exchange, 413, WebUtils.errorJson("文件过大"), corsOrigin);
            return;
        }

        byte[] bytes;
        try (var in = Files.newInputStream(real)) {
            bytes = in.readNBytes((int) limit + 1);
        }
        if (bytes.length > limit) {
            WebUtils.sendJson(exchange, 413, WebUtils.errorJson("文件过大"), corsOrigin);
            return;
        }
        String contentType = com.zl.ai.gladosclaw.web.LocalFileAccessPolicy.contentTypeOf(ext);
        if (com.zl.ai.gladosclaw.web.MediaFilePolicy.isMediaExtension(ext)) {
            var detected = com.zl.ai.gladosclaw.web.MediaFilePolicy.detect(ext, bytes, bytes.length);
            if (detected == null) {
                WebUtils.sendJson(exchange, 415, WebUtils.errorJson("媒体格式无效或与扩展名不匹配"), corsOrigin);
                return;
            }
            contentType = detected.mime();
        }
        exchange.getResponseHeaders().set(WebUtils.HEADER_CONTENT_TYPE, contentType);
        exchange.getResponseHeaders().set(WebUtils.HEADER_CORS, corsOrigin);
        // 与工作空间预览保持同一口径：私有缓存，避免共享缓存把 A 的文件回给 B。
        exchange.getResponseHeaders().set(WebUtils.HEADER_CACHE_CONTROL, "private, max-age=300");
        exchange.getResponseHeaders().set(WebUtils.HEADER_CONTENT_DISPOSITION, "inline");
        WebUtils.applySecurityHeaders(exchange);
        if ("svg".equals(ext)) {
            // 直接打开 SVG 时也要禁止脚本与外部资源，否则等于开放一个脚本执行点。
            exchange.getResponseHeaders().set("Content-Security-Policy",
                    "default-src 'none'; style-src 'unsafe-inline'; img-src data:; sandbox");
        }
        exchange.sendResponseHeaders(200, bytes.length);
        try (OutputStream os = exchange.getResponseBody()) {
            os.write(bytes);
        }
    }

    public void handle(HttpExchange exchange) throws IOException {
        if (!security.preCheck(exchange)) return;
        String path = exchange.getRequestURI().getPath();
        String method = exchange.getRequestMethod();
        String corsOrigin = config.getGateway().getCorsOrigin();
        try {
            // 本地图片通道先于 resolveWorkspace：它按自己的允许根判定范围，
            // 不依赖会话工作空间解析成功与否（无 sessionKey 时回落到默认根）。
            if (WebUtils.API_LOCAL_FILE.equals(path) && WebUtils.HTTP_METHOD_GET.equals(method)) {
                handleLocalFile(exchange, corsOrigin);
                return;
            }
            String workspace = resolveWorkspace(exchange);
            if (WebUtils.API_WORKSPACE_SUMMARY.equals(path) && WebUtils.HTTP_METHOD_GET.equals(method)) {
                handleWorkspaceSummary(exchange, workspace, corsOrigin);
            } else if (WebUtils.API_WORKSPACE_FILES.equals(path) && WebUtils.HTTP_METHOD_GET.equals(method)) {
                String queryPath = getQueryParam(exchange, "path");
                if (queryPath != null && !queryPath.isBlank()) {
                    handleListDir(exchange, queryPath, workspace, corsOrigin);
                } else {
                    handleListWorkspaceFiles(exchange, workspace, corsOrigin);
                }
            } else if (path.equals(WebUtils.API_WORKSPACE + "/open") && WebUtils.HTTP_METHOD_POST.equals(method)) {
                handleOpenDir(exchange, workspace, corsOrigin);
            } else if (path.startsWith(WebUtils.API_WORKSPACE_FILES + WebUtils.PATH_SEPARATOR)
                    && WebUtils.HTTP_METHOD_GET.equals(method)) {
                handleGetWorkspaceFile(exchange, path, workspace, corsOrigin);
            } else if (path.startsWith(WebUtils.API_WORKSPACE_FILES + WebUtils.PATH_SEPARATOR)
                    && WebUtils.HTTP_METHOD_PUT.equals(method)) {
                handleSaveWorkspaceFile(exchange, path, workspace, corsOrigin);
            } else if (WebUtils.API_WORKSPACE_CONTENT.equals(path) && WebUtils.HTTP_METHOD_GET.equals(method)) {
                // GET /api/workspace/content?path=... 读取文件内容
                handleReadContent(exchange, workspace, corsOrigin);
            } else if (WebUtils.API_WORKSPACE_RAW.equals(path) && WebUtils.HTTP_METHOD_GET.equals(method)) {
                // GET /api/workspace/raw?path=... 只读预览图片/PDF 的原始字节
                handleReadRaw(exchange, workspace, corsOrigin);
            } else if (WebUtils.API_WORKSPACE_CONTENT.equals(path) && WebUtils.HTTP_METHOD_PUT.equals(method)) {
                // PUT /api/workspace/content {path, content} 写入文件
                handleWriteContent(exchange, workspace, corsOrigin);
            } else if (WebUtils.API_WORKSPACE_MKDIR.equals(path) && WebUtils.HTTP_METHOD_POST.equals(method)) {
                handleMkdir(exchange, workspace, corsOrigin);
            } else if (WebUtils.API_WORKSPACE_DELETE.equals(path) && WebUtils.HTTP_METHOD_DELETE.equals(method)) {
                handleDelete(exchange, workspace, corsOrigin);
            } else if (WebUtils.API_WORKSPACE_RENAME.equals(path) && WebUtils.HTTP_METHOD_PUT.equals(method)) {
                handleRename(exchange, workspace, corsOrigin);
            } else {
                WebUtils.sendNotFound(exchange, corsOrigin);
            }
        } catch (WorkspacePathException e) {
            WebUtils.sendJson(exchange, e.status, WebUtils.errorJson(e.getMessage()), corsOrigin);
        } catch (Exception e) {
            logger.error("Workspace API error", Map.of("error", e.getMessage()));
            WebUtils.sendJson(exchange, 500, WebUtils.internalErrorJson(), corsOrigin);
        }
    }

    /**
     * 展开路径中的 ~ 为用户目录，并规范化为系统原生路径分隔符。
     */
    private static String expandTilde(String path) {
        // 规范化为系统原生路径格式（Windows: \  Linux/Mac: /）
        return Paths.get(PathResolver.expandHome(path)).toAbsolutePath().normalize().toString();
    }

    /**
     * 返回当前会话工作空间的轻量统计和最近修改文件。
     *
     * <p>扫描沿用工作空间页的边界：跳过 .git、node_modules、uploads，限制目录深度和
     * 文件数量，避免在大型项目中阻塞 Agent 活动面板。超过边界时返回 truncated=true，
     * 前端不得把统计解释为完整精确值。</p>
     */
    private void handleWorkspaceSummary(HttpExchange exchange, String workspace,
                                        String corsOrigin) throws IOException {
        ObjectNode result = WebUtils.MAPPER.createObjectNode();
        Path root;
        try {
            root = Paths.get(workspace).toAbsolutePath().normalize();
        } catch (RuntimeException e) {
            WebUtils.sendJson(exchange, 400, WebUtils.errorJson("工作空间路径无效"), corsOrigin);
            return;
        }
        result.put("workspacePath", root.toString());
        result.put("scannedAt", System.currentTimeMillis());
        if (!Files.exists(root) || !Files.isDirectory(root)) {
            result.put("exists", false);
            result.put("fileCount", 0);
            result.put("directoryCount", 0);
            result.put("totalBytes", 0);
            result.put("truncated", false);
            result.set("recentFiles", WebUtils.MAPPER.createArrayNode());
            WebUtils.sendJson(exchange, 200, result, corsOrigin);
            return;
        }

        final int[] fileCount = {0};
        final int[] directoryCount = {0};
        final long[] totalBytes = {0L};
        final boolean[] truncated = {false};
        List<WorkspaceSummaryFile> recent = new ArrayList<>();
        try {
            Files.walkFileTree(root, Set.of(), SUMMARY_MAX_DEPTH, new SimpleFileVisitor<>() {
                @Override
                public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) {
                    if (!dir.equals(root) && SUMMARY_SKIP_DIRECTORIES.contains(dir.getFileName().toString())) {
                        return FileVisitResult.SKIP_SUBTREE;
                    }
                    if (directoryCount[0] >= SUMMARY_MAX_DIRECTORIES) {
                        truncated[0] = true;
                        return FileVisitResult.SKIP_SUBTREE;
                    }
                    directoryCount[0]++;
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                    if (!attrs.isRegularFile()) return FileVisitResult.CONTINUE;
                    if (isolationEnforced() && isDreamDiaryArtifact(file, root.toString())) return FileVisitResult.CONTINUE;
                    if (fileCount[0] >= SUMMARY_MAX_FILES) {
                        truncated[0] = true;
                        return FileVisitResult.CONTINUE;
                    }
                    long size = attrs.size();
                    fileCount[0]++;
                    totalBytes[0] += size;
                    recent.add(new WorkspaceSummaryFile(
                            root.relativize(file).toString().replace('\\', '/'),
                            size,
                            attrs.lastModifiedTime().toMillis()));
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFileFailed(Path file, IOException exc) {
                    truncated[0] = true;
                    return FileVisitResult.CONTINUE;
                }
            });
        } catch (IOException e) {
            truncated[0] = true;
        }

        recent.sort(Comparator.comparingLong(WorkspaceSummaryFile::lastModified).reversed()
                .thenComparing(WorkspaceSummaryFile::path));
        ArrayNode recentJson = WebUtils.MAPPER.createArrayNode();
        recent.stream().limit(SUMMARY_RECENT_LIMIT).forEach(file -> {
            ObjectNode item = recentJson.addObject();
            item.put("path", file.path());
            item.put("size", file.size());
            item.put("lastModified", file.lastModified());
        });
        result.put("exists", true);
        result.put("fileCount", fileCount[0]);
        result.put("directoryCount", Math.max(0, directoryCount[0] - 1));
        result.put("totalBytes", totalBytes[0]);
        result.put("truncated", truncated[0]);
        result.set("recentFiles", recentJson);
        WebUtils.sendJson(exchange, 200, result, corsOrigin);
    }

    // -------------------------------------------------------------------------
    // 目录列表
    // -------------------------------------------------------------------------

    /**
     * 列出指定目录下的所有文件和子目录。
     */
    private void handleListDir(HttpExchange exchange, String rawPath, String workspace, String corsOrigin) throws IOException {
        // P1-WEB-01：目录列表必须限定在工作空间内，防止枚举外部目录
        String target;
        try {
            target = resolveWithinWorkspace(rawPath, workspace);
        } catch (WorkspacePathException e) {
            WebUtils.sendJson(exchange, e.status, WebUtils.errorJson(e.getMessage()), corsOrigin);
            return;
        } catch (IOException e) {
            WebUtils.sendJson(exchange, 403, WebUtils.errorJson("路径超出工作空间范围"), corsOrigin);
            return;
        }
        Path dir = Paths.get(target);
        ObjectNode result = WebUtils.MAPPER.createObjectNode();
        result.put("path", target);

        if (!Files.exists(dir)) {
            result.put("exists", false);
            result.set("files", WebUtils.MAPPER.createArrayNode());
            WebUtils.sendJson(exchange, 200, result, corsOrigin);
            return;
        }

        if (!Files.isDirectory(dir)) {
            result.put("exists", true);
            result.put("isDirectory", false);
            result.set("files", WebUtils.MAPPER.createArrayNode());
            WebUtils.sendJson(exchange, 200, result, corsOrigin);
            return;
        }

        result.put("exists", true);
        result.put("isDirectory", true);
        ArrayNode files = WebUtils.MAPPER.createArrayNode();
        try (var stream = Files.list(dir)) {
            stream.sorted((a, b) -> {
                // 目录排在前面，然后按名称排序
                boolean aDir = Files.isDirectory(a);
                boolean bDir = Files.isDirectory(b);
                if (aDir != bDir) return aDir ? -1 : 1;
                return a.getFileName().toString().compareToIgnoreCase(b.getFileName().toString());
            }).forEach(f -> {
                // 隔离模式下不在列表里暴露日记派生文件：它们的名字本身会提示
                // "这里有一份含所有人日记的备份"，即使内容访问已被拒绝。
                if (isolationEnforced() && isDreamDiaryArtifact(f, workspace)) return;
                ObjectNode fn = WebUtils.MAPPER.createObjectNode();
                fn.put("name", f.getFileName().toString());
                boolean isDir = Files.isDirectory(f);
                fn.put("type", isDir ? "directory" : "file");
                try {
                    fn.put("size", isDir ? 0 : Files.size(f));
                    fn.put("lastModified", Files.getLastModifiedTime(f).toMillis());
                } catch (IOException e) {
                    fn.put("size", 0);
                    fn.put("lastModified", 0);
                }
                files.add(fn);
            });
        }
        result.set("files", files);
        WebUtils.sendJson(exchange, 200, result, corsOrigin);
    }

    // -------------------------------------------------------------------------
    // 在资源管理器中打开
    // -------------------------------------------------------------------------

    /**
     * 在系统资源管理器中打开指定目录。
     */
    private void handleOpenDir(HttpExchange exchange, String workspace, String corsOrigin) throws IOException {
        String body = WebUtils.readRequestBodyLimited(exchange);
        JsonNode json = WebUtils.MAPPER.readTree(body);
        String rawPath = json.path("path").asText();
        if (rawPath == null || rawPath.isBlank()) {
            WebUtils.sendJson(exchange, 400, WebUtils.errorJson("path 不能为空"), corsOrigin);
            return;
        }

        // P1-WEB-01：打开目录必须限定在工作空间内，防止创建/打开任意外部目录
        String target;
        try {
            target = resolveWithinWorkspace(rawPath, workspace);
        } catch (WorkspacePathException e) {
            WebUtils.sendJson(exchange, e.status, WebUtils.errorJson(e.getMessage()), corsOrigin);
            return;
        } catch (IOException e) {
            WebUtils.sendJson(exchange, 403, WebUtils.errorJson("路径超出工作空间范围"), corsOrigin);
            return;
        }
        Path dir = Paths.get(target);
        if (!Files.exists(dir)) {
            Files.createDirectories(dir);
        }

        try {
            String os = System.getProperty("os.name").toLowerCase();
            if (os.contains("win")) {
                new ProcessBuilder("explorer.exe", target).start();
            } else if (os.contains("mac")) {
                new ProcessBuilder("open", target).start();
            } else {
                new ProcessBuilder("xdg-open", target).start();
            }
            WebUtils.sendJson(exchange, 200, WebUtils.successJson("已打开"), corsOrigin);
        } catch (IOException e) {
            logger.warn("Failed to open directory", Map.of("path", target, "error", e.getMessage()));
            WebUtils.sendJson(exchange, 500, WebUtils.internalErrorJson(), corsOrigin);
        }
    }

    // -------------------------------------------------------------------------
    // 原有方法
    // -------------------------------------------------------------------------

    /**
     * 返回工作空间中预定义的文件列表以及 memory 文件（如果存在）。
     */
    private void handleListWorkspaceFiles(HttpExchange exchange, String workspace,
                                          String corsOrigin) throws IOException {
        ArrayNode files = WebUtils.MAPPER.createArrayNode();
        for (String fileName : WebUtils.WORKSPACE_FILES) {
            Path filePath = Paths.get(workspace, fileName);
            if (Files.exists(filePath)) {
                files.add(createFileInfo(fileName, filePath));
            }
        }
        addMemoryFile(files, workspace);
        WebUtils.sendJson(exchange, 200, files, corsOrigin);
    }

    private ObjectNode createFileInfo(String fileName, Path filePath) {
        ObjectNode file = WebUtils.MAPPER.createObjectNode();
        file.put("name", fileName);
        file.put("exists", true);
        try {
            file.put("size", Files.size(filePath));
            file.put("lastModified", Files.getLastModifiedTime(filePath).toMillis());
        } catch (IOException e) {
            file.put("size", 0);
            file.put("lastModified", 0);
        }
        return file;
    }

    private void addMemoryFile(ArrayNode files, String workspace) {
        Path memoryFile = Paths.get(workspace, WebUtils.MEMORY_SUBDIR, WebUtils.MEMORY_FILE);
        if (Files.exists(memoryFile)) {
            String memoryFileName = WebUtils.MEMORY_SUBDIR + WebUtils.PATH_SEPARATOR + WebUtils.MEMORY_FILE;
            files.add(createFileInfo(memoryFileName, memoryFile));
        }
    }

    private void handleGetWorkspaceFile(HttpExchange exchange, String path, String workspace,
                                        String corsOrigin) throws IOException {
        String fileName = URLDecoder.decode(
                path.substring(WebUtils.API_WORKSPACE_FILES.length() + 1), StandardCharsets.UTF_8);
        final Path filePath;
        try {
            filePath = Paths.get(resolveWithinWorkspace(fileName, workspace));
        } catch (WorkspacePathException e) {
            WebUtils.sendJson(exchange, e.status, WebUtils.errorJson(e.getMessage()), corsOrigin);
            return;
        } catch (IOException e) {
            WebUtils.sendJson(exchange, 403, WebUtils.errorJson("路径超出工作空间范围"), corsOrigin);
            return;
        }
        if (Files.exists(filePath)) {
            // P1-03：读取前先做大小检查，防止超大文件一次性读入内存
            if (Files.size(filePath) > WebUtils.MAX_WORKSPACE_FILE_READ_SIZE) {
                WebUtils.sendJson(exchange, 413, WebUtils.errorJson("文件过大，超过读取上限"), corsOrigin);
                return;
            }
            String content = Files.readString(filePath);
            // 需求 §13.6：DREAMS.md 是共享文件，但其他用户的日记分区不能经由
            // 工作空间编辑器被读到——读取与版本都以"当前用户可见视图"为准。
            String visible = isSharedDreamDiary(filePath, workspace)
                    ? visibleDreamDiary(workspace, diaryViewActor(exchange))
                    : content;
            ObjectNode result = WebUtils.MAPPER.createObjectNode();
            result.put("name", fileName);
            result.put("content", visible);
            // UX-03：把读取到的版本回给前端，保存时作为 baseVersion 发回做冲突检测
            result.put("version", contentVersion(visible));
            WebUtils.sendJson(exchange, 200, result, corsOrigin);
        } else {
            WebUtils.sendJson(exchange, 404, WebUtils.errorJson("File not found"), corsOrigin);
        }
    }

    private void handleSaveWorkspaceFile(HttpExchange exchange, String path, String workspace,
                                         String corsOrigin) throws IOException {
        String fileName = URLDecoder.decode(
                path.substring(WebUtils.API_WORKSPACE_FILES.length() + 1), StandardCharsets.UTF_8);
        String body = WebUtils.readRequestBodyLimited(exchange);
        JsonNode json = WebUtils.MAPPER.readTree(body);
        String content = json.path("content").asText();
        String baseVersion = json.path("baseVersion").asText(null);
        Path filePath = resolveForWrite(fileName, workspace);
        if (isSharedDreamDiary(filePath, workspace)) {
            // 隔离模式下用户读到的是过滤视图：先按过滤视图校验版本，再把磁盘上其他
            // 用户的分区合并回提交内容，最后原子写入（需求 §13.6 / §10.4）。
            // 目录判定用的是解析后的真实路径，大小写/相对/绝对/编码变体都落到这里。
            respondDreamDiarySave(exchange, workspace, filePath, content, baseVersion,
                    fileName, corsOrigin);
            return;
        }
        String conflict = writeWithVersionCheck(filePath, content, baseVersion);
        if (conflict != null) {
            ObjectNode payload = WebUtils.errorJson(conflictMessage(fileName));
            payload.put("currentVersion", conflict);
            payload.put("conflict", true);
            payload.put("fileName", fileName);
            WebUtils.sendJson(exchange, 409, payload, corsOrigin);
            return;
        }
        ObjectNode result = WebUtils.successJson("文件已保存");
        result.put("version", contentVersion(content));
        WebUtils.sendJson(exchange, 200, result, corsOrigin);
    }

    private static boolean isDreamDiary(String fileName) {
        return fileName != null && fileName.equalsIgnoreCase(DREAM_DIARY_FILE);
    }

    private static com.zl.ai.gladosclaw.memory.DreamDiaryStore dreamDiaryStore(String workspace) {
        return new com.zl.ai.gladosclaw.memory.DreamDiaryStore(workspace);
    }

    /**
     * 读 DREAMS.md 时返回给用户的"可见视图"（需求 §13.6 / 验收 §1 P0）。
     *
     * <p>专用 {@code /files/} 与通用 {@code /content} 两条读路由都经这里，保证同一用户
     * 在两条路由上看到的内容与版本一致：否则工作空间编辑器会拿到两个不同的
     * baseVersion，保存时凭空冲突。</p>
     */
    private static String visibleDreamDiary(String workspace, String actor) {
        return new com.zl.ai.gladosclaw.memory.DreamDiaryStore(workspace)
                .readFor(actor);
    }

    /**
     * 写入 DREAMS.md 的最新版本（专用与通用两条写路由共用）。
     *
     * <p>版本校验、他人分区合并与写入在同一把锁内完成：写入前先对发布内容做一次权威
     * 规范化，让"能不能写"与"写了什么"使用同一个来源。</p>
     *
     * @return null 表示写入成功；非 null 为当前用户可见视图的版本（调用方回 409）
     */
    private static String writeDreamDiaryVersioned(String workspace, Path target, String content,
                                                   String baseVersion, String actor) throws IOException {
        // 需求 §10.4：与后台梦境整理共用同一把按路径锁——锁对象必须来自工作空间根下的
        // 真实文件路径，否则后台写入与编辑器保存各拿一把锁，冲突检测形同虚设。
        Path lockTarget = Paths.get(dreamDiaryRealPath(workspace));
        var store = dreamDiaryStore(workspace);
        synchronized (FileWriteCoordinator.lockFor(lockTarget)) {
            String visible = store.readFor(actor);
            if (baseVersion != null && !baseVersion.isBlank()
                    && !contentVersion(visible).equals(baseVersion)) {
                return contentVersion(visible);
            }
            writeAtomically(lockTarget, mergeForRelease(store, content, actor));
            return null;
        }
    }

    /**
     * 发布前规范化 DREAMS.md 内容：隔离模式下插回他人分区并剔除"磁盘上已不存在的
     * 本用户分区"，非隔离模式（actor 为 null）原样返回。
     */
    private static String mergeForRelease(com.zl.ai.gladosclaw.memory.DreamDiaryStore store,
                                          String content, String actor) {
        return store.mergeForeignSections(content, actor);
    }

    /**
     * DREAMS.md 的保存响应（两条写路由共用，验收 §1 P0）。
     *
     * <p>版本视图、他人分区合并与冲突提示必须完全一致，否则同一份文件在两条路由上
     * 会有两套"能不能写"的判断口径。</p>
     */
    private void respondDreamDiarySave(HttpExchange exchange, String workspace, Path filePath,
                                       String content, String baseVersion, String fileName,
                                       String corsOrigin) throws IOException {
        String actor = diaryViewActor(exchange);
        String conflict = writeDreamDiaryVersioned(workspace, filePath, content, baseVersion, actor);
        if (conflict != null) {
            ObjectNode payload = WebUtils.errorJson(conflictMessage(DREAM_DIARY_FILE));
            payload.put("currentVersion", conflict);
            payload.put("conflict", true);
            payload.put("fileName", fileName);
            WebUtils.sendJson(exchange, 409, payload, corsOrigin);
            return;
        }
        ObjectNode result = WebUtils.successJson("文件已保存");
        result.put("version", contentVersion(visibleDreamDiary(workspace, actor)));
        WebUtils.sendJson(exchange, 200, result, corsOrigin);
    }

    /**
     * 冲突提示语。
     *
     * <p>{@code DREAMS.md} 会同时被后台梦境整理写入，笼统的"已被其他会话修改"会让
     * 用户误以为是别的窗口在改。这里点明真实原因，并给出"重新读取后再保存"的动作
     * （需求 §10.4）。</p>
     */
    static String conflictMessage(String fileName) {
        if (fileName != null && fileName.equalsIgnoreCase(DREAM_DIARY_FILE)) {
            return "DREAMS.md 已被梦境整理更新，请重新读取最新内容后再保存。";
        }
        return "文件已被其他会话修改，本地内容未保存";
    }

    // -------------------------------------------------------------------------
    // 文件浏览 / 编辑（浏览器资源管理器）端点
    // -------------------------------------------------------------------------

    /** 校验路径必须位于工作空间内，返回规范化后的绝对路径。 */
    private String resolveWithinWorkspace(String rawPath, String workspace) throws IOException {
        Path root = resolveWorkspaceRoot(workspace);
        Path requested = resolveRequested(rawPath, root);
        Path target;
        if (Files.exists(requested)) {
            target = requested.toRealPath();
        } else {
            Path ancestor = requested;
            Deque<Path> suffix = new ArrayDeque<>();
            while (ancestor != null && !Files.exists(ancestor)) {
                suffix.push(ancestor.getFileName());
                ancestor = ancestor.getParent();
            }
            if (ancestor == null) throw new IOException("路径不存在且无法解析: " + rawPath);
            target = ancestor.toRealPath();
            while (!suffix.isEmpty()) target = target.resolve(suffix.pop());
            target = target.normalize();
        }
        if (!target.startsWith(root)) {
            throw new WorkspacePathException(403, "路径超出工作空间范围: " + rawPath);
        }
        return target.toString();
    }

    /**
     * 把请求里的路径解析成绝对路径。
     *
     * <p>相对路径按工作空间根解析，而不是按进程工作目录：{@code ?path=NOTE.md} 的
     * 自然含义是“工作空间里的 NOTE.md”。此前按 CWD 解析会让所有相对路径都落到
     * 工作空间之外，被归属检查拒绝后冒泡成 500，用户看到的是“服务器内部错误”。</p>
     */
    private static Path resolveRequested(String rawPath, Path root) {
        Path parsed = Paths.get(PathResolver.expandHome(rawPath));
        return parsed.isAbsolute()
                ? parsed.toAbsolutePath().normalize()
                : root.resolve(parsed).normalize();
    }

    /**
     * 解析工作空间根目录的真实路径。
     *
     * <p>根目录不存在时返回可解释的 503，而不是让 {@code toRealPath()} 抛
     * {@code NoSuchFileException} 冒泡成兜底 500——那样用户看到的是“服务器内部错误”，
     * 无法区分“配置的工作空间不存在”和真正的服务故障。</p>
     */
    private Path resolveWorkspaceRoot(String workspace) throws IOException {
        Path root = Paths.get(expandTilde(workspace)).toAbsolutePath().normalize();
        if (!Files.exists(root)) {
            throw new WorkspacePathException(503, "工作空间目录不存在：" + root);
        }
        return root.toRealPath();
    }

    /**
     * 解析写入目标路径，并保证它真实落在工作空间内。
     *
     * <p>与读取路径的 {@link #resolveWithinWorkspace} 不同，这里必须处理“文件还不存在”
     * 的新建场景：先解析父目录的真实路径，再拼上文件名。父目录解析走 {@code toRealPath}，
     * 因此工作空间内一个指向外部的符号链接目录会被识破并拒绝。</p>
     *
     * <p>若目标已存在且是符号链接，再用 {@code toRealPath} 判一次归属，防止
     * “工作空间内的链接文件指向外部真实文件”这一条路径被写入穿透。</p>
     */
    private Path resolveForWrite(String relativeName, String workspace) throws IOException {
        if (relativeName == null || relativeName.isBlank()) {
            throw new WorkspacePathException(400, "文件名不能为空");
        }
        Path root = resolveWorkspaceRoot(workspace);
        Path requested = root.resolve(relativeName).normalize();
        if (!requested.startsWith(root)) {
            throw new WorkspacePathException(403, "路径超出工作空间范围");
        }

        Path parent = requested.getParent();
        if (parent == null) {
            throw new WorkspacePathException(400, "文件名不能为空");
        }
        if (!Files.exists(parent)) {
            Files.createDirectories(parent);
        }
        Path realParent = parent.toRealPath();
        if (!realParent.startsWith(root)) {
            throw new WorkspacePathException(403, "路径超出工作空间范围");
        }
        Path target = realParent.resolve(requested.getFileName());

        if (Files.exists(target, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
            Path realTarget = target.toRealPath();
            if (!realTarget.startsWith(root)) {
                throw new WorkspacePathException(403, "路径超出工作空间范围");
            }
            return realTarget;
        }
        return target;
    }

    /**
     * 按规范化绝对路径选取写锁，保证同一目标的版本比较与写入互斥。
     *
     * <p>锁来自 {@link FileWriteCoordinator} 而不是本类的私有数组：后台梦境整理
     * 也会写 {@code DREAMS.md}，两条链路必须落在同一把锁上，否则用户保存会静默
     * 覆盖刚生成的日记（需求 §10.4）。</p>
     */
    private Object writeLockFor(Path target) {
        return FileWriteCoordinator.lockFor(target);
    }

    /**
     * 内容版本标识：内容 SHA-256 的十六进制。
     *
     * <p>用内容哈希而不是修改时间：mtime 精度在部分文件系统上只到秒，
     * 同一秒内的两次写入无法区分，冲突检测会静默失效。</p>
     */
    static String contentVersion(String content) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] hash = digest.digest(content.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(hash);
        } catch (NoSuchAlgorithmException e) {
            // SHA-256 是 JDK 强制实现的算法，走到这里说明运行环境已被破坏。
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    /** 读取已存在文件的当前版本；文件不存在时返回 null（表示新建）。 */
    private static String currentVersion(Path target) throws IOException {
        if (!Files.exists(target)) return null;
        if (Files.size(target) > WebUtils.MAX_WORKSPACE_FILE_READ_SIZE) return null;
        return contentVersion(Files.readString(target, StandardCharsets.UTF_8));
    }

    /**
     * 原子写入：同目录临时文件 → 原子替换。
     *
     * <p>写入失败（磁盘不足、权限、中断）时目标文件保持原样，临时文件在
     * {@code finally} 中被清理，不会留下半截文件冒充成功。</p>
     */
    private static void writeAtomically(Path target, String content) throws IOException {
        Path parent = target.getParent();
        Path temp = Files.createTempFile(parent, ".glados-write-", ".tmp");
        try {
            Files.writeString(temp, content, StandardCharsets.UTF_8);
            try {
                Files.move(temp, target, StandardCopyOption.ATOMIC_MOVE,
                        StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException e) {
                // 少数文件系统不支持原子替换；退化为普通替换，仍保证内容完整。
                Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            Files.deleteIfExists(temp);
        }
    }

    /**
     * 带版本校验的写入，版本比较与写入在同一把锁内完成。
     *
     * @param baseVersion 客户端读取到的版本；null/空表示不做冲突检测（兼容旧调用方）
     * @return null 表示写入成功；非 null 为当前版本，调用方应返回 409
     */
    private String writeWithVersionCheck(Path target, String content, String baseVersion) throws IOException {
        synchronized (writeLockFor(target)) {
            if (baseVersion != null && !baseVersion.isBlank()) {
                String existing = currentVersion(target);
                if (existing != null && !existing.equals(baseVersion)) {
                    return existing;
                }
            }
            writeAtomically(target, content);
            return null;
        }
    }

    /** GET /api/workspace/content?path=... 读取文件内容（自动识别二进制） */
    private void handleReadContent(HttpExchange exchange, String workspace, String corsOrigin) throws IOException {
        String rawPath = getQueryParam(exchange, "path");
        if (rawPath == null || rawPath.isBlank()) {
            WebUtils.sendJson(exchange, 400, WebUtils.errorJson("path 不能为空"), corsOrigin);
            return;
        }
        String target = resolveWithinWorkspace(rawPath, workspace);
        Path filePath = Paths.get(target);
        // 日记派生文件（备份/临时）装的是整份未过滤内容，隔离模式下直接拒绝读取
        if (refuseDreamDiaryArtifact(exchange, filePath, workspace, corsOrigin)) return;
        if (!Files.exists(filePath) || Files.isDirectory(filePath)) {
            WebUtils.sendJson(exchange, 404, WebUtils.errorJson("文件不存在"), corsOrigin);
            return;
        }
        // P1-03：读取前先做大小检查，防止超大文件一次性读入内存
        if (Files.size(filePath) > WebUtils.MAX_WORKSPACE_FILE_READ_SIZE) {
            WebUtils.sendJson(exchange, 413, WebUtils.errorJson("文件过大，超过读取上限"), corsOrigin);
            return;
        }
        byte[] bytes = Files.readAllBytes(filePath);
        boolean isText = !containsNullByte(bytes);
        // 验收 §1 P0：通用 content 路由与专用 /files/ 路由必须应用同一套 DREAMS.md 隔离。
        // 否则普通用户可以直接读到原始文件，绕过 readFor 读到其他用户的日记分区。
        if (isText && isSharedDreamDiary(filePath, workspace)) {
            bytes = visibleDreamDiary(workspace, diaryViewActor(exchange))
                    .getBytes(StandardCharsets.UTF_8);
        }
        ObjectNode result = WebUtils.MAPPER.createObjectNode();
        result.put("name", filePath.getFileName().toString());
        result.put("path", target);
        result.put("isText", isText);
        result.put("size", bytes.length);
        if (isText) {
            String content = new String(bytes, StandardCharsets.UTF_8);
            result.put("content", content);
            // UX-03：文本文件回版本号，保存时做冲突检测；二进制没有可比较的文本版本。
            // DREAMS.md 回的是"当前用户可见视图"的版本，与保存时的校验口径一致。
            result.put("version", contentVersion(content));
        }
        WebUtils.sendJson(exchange, 200, result, corsOrigin);
    }

    private static boolean containsNullByte(byte[] bytes) {
        for (byte b : bytes) {
            if (b == 0) return true;
        }
        return false;
    }

    // -------------------------------------------------------------------------
    // 只读预览（图片 / PDF）
    // -------------------------------------------------------------------------

    /**
     * 允许内联预览的图片扩展名。
     *
     * <p>刻意不含 {@code svg}：SVG 是可执行的 XML，直接在同源下内联展示等于开一个
     * 存储型 XSS 的口子。{@code FilesHandler} 早已按同一政策把 SVG 挡在附件内联之外，
     * 这里沿用它的结论，不另立标准。</p>
     */
    private static final Set<String> PREVIEW_IMAGE_EXTENSIONS = Set.of(
            "jpg", "jpeg", "png", "gif", "webp", "ico", "bmp");

    /**
     * GET /api/workspace/raw?path=... 读取图片/PDF 的原始字节，供前端内联预览。
     *
     * <p>与 {@code /api/workspace/content} 的分工：那条路由回 JSON，且二进制的内容
     * 字段完全不落盘下发（{@code isText} 为假时不带 content），所以图片/PDF 在前端
     * 根本拿不到字节，只能显示"二进制文件无法预览"。这条路由补上预览需要的字节。</p>
     *
     * <p>四道闸门，缺一不可：</p>
     * <ol>
     *   <li>扩展名白名单：只有图片与 PDF，其余一律 415，请求什么路径都改不了类型；</li>
     *   <li><b>显式拒绝 {@code uploads/}</b>：它在工作空间根之下，却另有一套按用户归属的
     *       读取校验（N-02，由 {@code /api/files/...} 承担）。不挡的话，任何团队成员都能
     *       按路径读走他人上传的图片，把附件归属模型整个绕过去；</li>
     *   <li>拒绝 DREAMS.md 及其派生备份/临时文件——隔离不依赖"白名单里正好没有 md"；</li>
     *   <li>{@link WebUtils#applySecurityHeaders} 带 nosniff，防止伪装成图片的
     *       HTML/脚本被浏览器嗅探成可执行内容。</li>
     * </ol>
     */
    private void handleReadRaw(HttpExchange exchange, String workspace, String corsOrigin) throws IOException {
        String rawPath = getQueryParam(exchange, "path");
        if (rawPath == null || rawPath.isBlank()) {
            WebUtils.sendJson(exchange, 400, WebUtils.errorJson("path 不能为空"), corsOrigin);
            return;
        }
        Path filePath = Paths.get(resolveWithinWorkspace(rawPath, workspace));

        if (isUnderUploads(filePath, workspace)) {
            WebUtils.sendJson(exchange, 403, WebUtils.errorJson(
                    "附件不走这条路由：它们有独立的归属校验，请使用 /api/files/。"), corsOrigin);
            return;
        }
        // 派生文件装的是整份未过滤日记，没有面向用户的预览场景。
        if (refuseDreamDiaryArtifact(exchange, filePath, workspace, corsOrigin)) return;
        if (isolationEnforced() && isSharedDreamDiary(filePath, workspace)) {
            WebUtils.sendJson(exchange, 403, WebUtils.errorJson("DREAMS.md 不支持原始字节预览。"), corsOrigin);
            return;
        }
        if (!Files.exists(filePath) || !Files.isRegularFile(filePath)) {
            WebUtils.sendJson(exchange, 404, WebUtils.errorJson("文件不存在"), corsOrigin);
            return;
        }

        String ext = extensionOf(filePath.getFileName().toString());
        boolean pdf = "pdf".equals(ext);
        if (!pdf && !PREVIEW_IMAGE_EXTENSIONS.contains(ext)) {
            WebUtils.sendJson(exchange, 415, WebUtils.errorJson(
                    "该类型不支持预览：仅支持图片与 PDF。"), corsOrigin);
            return;
        }
        if (Files.size(filePath) > WebUtils.MAX_WORKSPACE_FILE_READ_SIZE) {
            WebUtils.sendJson(exchange, 413, WebUtils.errorJson("文件过大，超过预览上限"), corsOrigin);
            return;
        }

        byte[] bytes = Files.readAllBytes(filePath);
        exchange.getResponseHeaders().set(WebUtils.HEADER_CONTENT_TYPE,
                pdf ? WebUtils.CONTENT_TYPE_PDF : imageContentType(ext));
        exchange.getResponseHeaders().set(WebUtils.HEADER_CORS, corsOrigin);
        // PDF 沿用 FilesHandler 的文档口径不缓存；图片允许浏览器私有缓存（不可 public，
        // 否则共享缓存会把一个用户的工作空间文件回给另一个用户）。
        exchange.getResponseHeaders().set(WebUtils.HEADER_CACHE_CONTROL,
                pdf ? "private, no-store" : "private, max-age=3600");
        // 预览必须内联：浏览器要把它渲染进 <img>/<iframe>，不是当下载处理。
        exchange.getResponseHeaders().set(WebUtils.HEADER_CONTENT_DISPOSITION, "inline");
        WebUtils.applySecurityHeaders(exchange);
        exchange.sendResponseHeaders(200, bytes.length);
        try (OutputStream os = exchange.getResponseBody()) {
            os.write(bytes);
        }
    }

    /**
     * 目标是否位于工作空间根下的 {@code uploads/} 附件目录内。
     *
     * <p>两侧都取真实路径后比较：{@code resolveWithinWorkspace} 已经把符号链接解析掉，
     * 所以指向 uploads 的链接也逃不掉。</p>
     */
    private static boolean isUnderUploads(Path target, String workspace) {
        Path uploads = workspaceRootOrNull(workspace).resolve("uploads").normalize();
        return target.normalize().startsWith(uploads);
    }

    private static String extensionOf(String fileName) {
        int dot = fileName.lastIndexOf('.');
        return (dot < 0 || dot == fileName.length() - 1)
                ? "" : fileName.substring(dot + 1).toLowerCase();
    }

    /** 白名单内的图片扩展名到 MIME 类型（SVG 不在白名单，因此无需在此处理）。 */
    private static String imageContentType(String ext) {
        switch (ext) {
            case "jpg":
            case "jpeg":
                return "image/jpeg";
            case "png":
                return "image/png";
            case "gif":
                return "image/gif";
            case "webp":
                return "image/webp";
            case "bmp":
                return "image/bmp";
            case "ico":
                return "image/x-icon";
            default:
                return WebUtils.CONTENT_TYPE_OCTET;
        }
    }

    /** PUT /api/workspace/content {path, content, baseVersion?} 写入文件（不存在则创建） */
    private void handleWriteContent(HttpExchange exchange, String workspace, String corsOrigin) throws IOException {
        String body = WebUtils.readRequestBodyLimited(exchange);
        JsonNode json = WebUtils.MAPPER.readTree(body);
        String rawPath = json.path("path").asText();
        String content = json.path("content").asText();
        String baseVersion = json.path("baseVersion").asText(null);
        if (rawPath == null || rawPath.isBlank()) {
            WebUtils.sendJson(exchange, 400, WebUtils.errorJson("path 不能为空"), corsOrigin);
            return;
        }
        Path filePath = resolveForWrite(rawPath, workspace);
        // 日记派生文件（备份/临时）不得经 API 写入或覆盖
        if (refuseDreamDiaryArtifact(exchange, filePath, workspace, corsOrigin)) return;
        // 验收 §1 P0：通用 content 写入与专用 /files/ 写入必须走同一套 DREAMS.md
        // 版本视图校验与他人分区合并，否则可以通过这条路由整体覆盖文件、
        // 删掉其他用户的日记分区。
        if (isSharedDreamDiary(filePath, workspace)) {
            respondDreamDiarySave(exchange, workspace, filePath, content, baseVersion,
                    rawPath, corsOrigin);
            return;
        }
        String conflict = writeWithVersionCheck(filePath, content, baseVersion);
        if (conflict != null) {
            ObjectNode payload = WebUtils.errorJson(conflictMessage(rawPath));
            payload.put("currentVersion", conflict);
            payload.put("conflict", true);
            payload.put("fileName", rawPath);
            WebUtils.sendJson(exchange, 409, payload, corsOrigin);
            return;
        }
        ObjectNode result = WebUtils.successJson("文件已保存");
        result.put("version", contentVersion(content));
        WebUtils.sendJson(exchange, 200, result, corsOrigin);
    }

    /** POST /api/workspace/mkdir {path} 新建目录 */
    private void handleMkdir(HttpExchange exchange, String workspace, String corsOrigin) throws IOException {
        String body = WebUtils.readRequestBodyLimited(exchange);
        JsonNode json = WebUtils.MAPPER.readTree(body);
        String rawPath = json.path("path").asText();
        if (rawPath == null || rawPath.isBlank()) {
            WebUtils.sendJson(exchange, 400, WebUtils.errorJson("path 不能为空"), corsOrigin);
            return;
        }
        String target = resolveWithinWorkspace(rawPath, workspace);
        Files.createDirectories(Paths.get(target));
        WebUtils.sendJson(exchange, 200, WebUtils.successJson("目录已创建"), corsOrigin);
    }

    /** DELETE /api/workspace/delete {path} 删除文件或目录（递归） */
    private void handleDelete(HttpExchange exchange, String workspace, String corsOrigin) throws IOException {
        String body = WebUtils.readRequestBodyLimited(exchange);
        JsonNode json = WebUtils.MAPPER.readTree(body);
        String rawPath = json.path("path").asText();
        if (rawPath == null || rawPath.isBlank()) {
            WebUtils.sendJson(exchange, 400, WebUtils.errorJson("path 不能为空"), corsOrigin);
            return;
        }
        String target = resolveWithinWorkspace(rawPath, workspace);
        Path p = Paths.get(target);
        if (!Files.exists(p)) {
            WebUtils.sendJson(exchange, 404, WebUtils.errorJson("目标不存在"), corsOrigin);
            return;
        }
        // 验收 §1 P0：删除是不可合并的整体操作——在隔离模式下删掉共享 DREAMS.md
        // 会连带删除其他用户的日记分区，因此直接拒绝，而不是先删再"恢复"。
        // 同样拒绝日记派生文件，以及"整个工作空间根"这种会连带删掉 DREAMS.md 的目标：
        // 根的判定必须单独做，因为它不是 DREAMS.md 本身（文件名是目录名），
        // 此前 `{"path":"."}` 会递归删掉整个工作空间、把所有人的日记一起带走。
        if (isolationEnforced() && (isSharedDreamDiary(p, workspace)
                || isDreamDiaryArtifact(p, workspace)
                || p.equals(workspaceRootOrNull(workspace)))) {
            WebUtils.sendJson(exchange, 403, WebUtils.errorJson(
                    "团队模式下不能删除 DREAMS.md 或整个工作空间：文件中的日记分区按用户隔离，"
                            + "删除会影响其他用户。如需清理本人内容，请在编辑器中删除后保存。"), corsOrigin);
            return;
        }
        if (Files.isDirectory(p)) {
            try (var stream = Files.walk(p)) {
                stream.sorted(java.util.Comparator.reverseOrder()).forEach(f -> {
                    try { Files.delete(f); } catch (IOException ignored) { }
                });
            }
        } else {
            Files.delete(p);
        }
        WebUtils.sendJson(exchange, 200, WebUtils.successJson("已删除"), corsOrigin);
    }

    /** PUT /api/workspace/rename {path, newName} 重命名 */
    private void handleRename(HttpExchange exchange, String workspace, String corsOrigin) throws IOException {
        String body = WebUtils.readRequestBodyLimited(exchange);
        JsonNode json = WebUtils.MAPPER.readTree(body);
        String rawPath = json.path("path").asText();
        String newName = json.path("newName").asText();
        if (rawPath == null || rawPath.isBlank() || newName == null || newName.isBlank()) {
            WebUtils.sendJson(exchange, 400, WebUtils.errorJson("path 和 newName 不能为空"), corsOrigin);
            return;
        }
        if (newName.contains("/") || newName.contains("\\")) {
            WebUtils.sendJson(exchange, 400, WebUtils.errorJson("新名称不能包含路径分隔符"), corsOrigin);
            return;
        }
        String target = resolveWithinWorkspace(rawPath, workspace);
        Path p = Paths.get(target);
        if (!Files.exists(p)) {
            WebUtils.sendJson(exchange, 404, WebUtils.errorJson("目标不存在"), corsOrigin);
            return;
        }
        // 验收 §1 P0：重命名同样可以整体替换共享文件内容（例如把空文件改成 DREAMS.md），
        // 隔离模式下拒绝把其他用户的日记文件挪走或覆盖。同样覆盖日记派生文件，
        // 以及"整个工作空间根"（挪走根等于连带挪走 DREAMS.md）。
        boolean movingDreamDiary = isSharedDreamDiary(p, workspace)
                || isDreamDiaryArtifact(p, workspace)
                || p.equals(workspaceRootOrNull(workspace));
        boolean landingOnDreamDiary = isSharedDreamDiary(
                workspaceRootOrNull(workspace).resolve(newName), workspace)
                || isDreamDiaryArtifact(
                        workspaceRootOrNull(workspace).resolve(newName), workspace);
        if (isolationEnforced() && (movingDreamDiary || landingOnDreamDiary)) {
            WebUtils.sendJson(exchange, 403, WebUtils.errorJson(
                    "团队模式下不能重命名 DREAMS.md（或其备份）或整个工作空间："
                            + "文件中的日记分区按用户隔离。"), corsOrigin);
            return;
        }
        Files.move(p, p.resolveSibling(newName));
        WebUtils.sendJson(exchange, 200, WebUtils.successJson("已重命名"), corsOrigin);
    }

    // -------------------------------------------------------------------------
    // 工具方法
    // -------------------------------------------------------------------------

    private static String getQueryParam(HttpExchange exchange, String name) {
        String query = exchange.getRequestURI().getRawQuery();
        if (query == null || query.isBlank()) return null;
        for (String pair : query.split("&")) {
            int idx = pair.indexOf("=");
            if (idx > 0 && name.equals(URLDecoder.decode(pair.substring(0, idx), StandardCharsets.UTF_8))) {
                return URLDecoder.decode(pair.substring(idx + 1), StandardCharsets.UTF_8);
            }
        }
        return null;
    }
}
