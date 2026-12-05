package com.zl.ai.gladosclaw.tools;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * 把本地图片路径转换成对话里可直接显示的链接。
 *
 * <p>浏览器不会加载 Markdown 里的 {@code file:///}（安全策略），所以模型不能直接写这种
 * 链接——写了就是一张裂图。本工具负责给出真正能用的地址：</p>
 *
 * <ul>
 *   <li>目标位于可读范围内 → 返回 {@code /api/local-file?path=…}；</li>
 *   <li>目标在范围外 → 先拷贝到 {@code uploads/local-ref/}，再返回 {@code /api/files/uploads/…}；</li>
 *   <li>目标不存在或不是图片 → 报错，绝不返回一个必然失效的链接。</li>
 * </ul>
 *
 * <p>署名以外的行为都不依赖调用方猜测：路径判定与拷贝都收敛在这里，避免模型自己拼错。</p>
 */
public class LocalFileUrlTool implements Tool, WorkspaceAware, SecurityApprovalAware, ExecutionContextAware {

    /** 与 {@code LocalFileAccessPolicy} 保持一致：这条工具只处理图片。 */
    private static final Set<String> IMAGE_EXTENSIONS = Set.of("png", "jpg", "jpeg", "gif", "webp", "svg");

    /** 拷贝落点目录名（位于工作空间 uploads/ 下）。 */
    private static final String LOCAL_REF_DIR = "local-ref";

    /** 单张图片拷贝上限，与读取通道一致。 */
    private static final long MAX_COPY_BYTES = 20L * 1024 * 1024;

    private final ThreadLocal<String> executionWorkspace = new ThreadLocal<>();
    private final ThreadLocal<String> approvalSession = new ThreadLocal<>();
    private final ThreadLocal<com.zl.ai.gladosclaw.agent.AgentExecutionContext> context = new ThreadLocal<>();
    private final com.zl.ai.gladosclaw.security.SecurityGuard guard;
    private volatile com.zl.ai.gladosclaw.security.SecurityApprovalService approvalService;
    private final String defaultWorkspace;
    private final GeneratedImageOwnership ownership;

    public LocalFileUrlTool() { this(null, null, null); }
    public LocalFileUrlTool(com.zl.ai.gladosclaw.security.SecurityGuard guard, String defaultWorkspace, GeneratedImageOwnership ownership) {
        this.guard = guard;
        this.defaultWorkspace = defaultWorkspace;
        this.ownership = ownership;
    }

    @Override
    public String name() {
        return "local_file_url";
    }

    @Override
    public String description() {
        return "把本地图片路径转换为对话中可显示/可点击的链接。"
                + "当需要在回复里展示磁盘上的图片时必须调用本工具，不要直接写 file:/// 路径——"
                + "浏览器会拦截 file:///，那样只会显示成裂图。"
                + "路径在可读范围内返回 /api/local-file 链接；范围外会自动拷贝到工作空间 uploads/ 后返回 /api/files 链接。";
    }

    @Override
    public Map<String, Object> parameters() {
        Map<String, Object> params = new HashMap<>();
        params.put("type", "object");
        Map<String, Object> properties = new HashMap<>();
        Map<String, Object> pathParam = new HashMap<>();
        pathParam.put("type", "string");
        pathParam.put("description", "本地图片的绝对路径，例如 /Users/me/Downloads/shot.png");
        properties.put("path", pathParam);
        params.put("properties", properties);
        params.put("required", new String[]{"path"});
        return params;
    }

    @Override
    public String execute(Map<String, Object> args) throws ToolException {
        Object raw = args == null ? null : args.get("path");
        String input = raw == null ? null : String.valueOf(raw).trim();
        if (input == null || input.isEmpty()) {
            throw new IllegalArgumentException("path 参数是必需的");
        }
        Path source;
        try {
            source = Paths.get(com.zl.ai.gladosclaw.config.PathResolver.expandHome(input)).toAbsolutePath().normalize();
        } catch (RuntimeException e) {
            throw new IllegalArgumentException("路径不合法：" + input);
        }
        if (guard != null) {
            String error = com.zl.ai.gladosclaw.security.FileOperationApproval.check(
                    guard, approvalService, approvalSession.get(), context.get(), name(),
                    com.zl.ai.gladosclaw.security.OperationDescriptor.OperationKind.FILE_READ,
                    source.toString(), true, false, "Agent 请求读取图片：" + source,
                    "read " + source, executionWorkspace.get(), executionWorkspace.get());
            if (error != null) throw new SecurityException(error);
        }
        if (!Files.exists(source)) {
            throw new IllegalArgumentException("文件不存在：" + input);
        }
        if (!Files.isRegularFile(source)) {
            throw new IllegalArgumentException("目标不是普通文件：" + input);
        }
        try { source = source.toRealPath(); } catch (IOException e) { throw new ToolException("读取图片失败：" + e.getMessage(), e); }
        String ext = extensionOf(source.getFileName().toString());
        if (!IMAGE_EXTENSIONS.contains(ext)) {
            throw new IllegalArgumentException("只支持图片类型（" + String.join("/", IMAGE_EXTENSIONS.stream().sorted().toList()) + "）");
        }
        long size;
        try {
            size = Files.size(source);
        } catch (IOException e) {
            throw new ToolException("读取文件大小失败：" + e.getMessage(), e);
        }
        long limit = "svg".equals(ext) ? 2L * 1024 * 1024 : MAX_COPY_BYTES;
        if (size > limit) {
            throw new IllegalArgumentException("图片过大（" + size + " 字节），上限 " + limit + " 字节");
        }

        String workspace = executionWorkspace.get();
        Path workspaceRoot = workspace == null || workspace.isBlank() ? null : Paths.get(workspace).toAbsolutePath().normalize();
        try { if (workspaceRoot != null) workspaceRoot = workspaceRoot.toRealPath(); }
        catch (IOException e) { throw new ToolException("工作空间不可用", e); }
        Path storageRoot = defaultWorkspace == null || defaultWorkspace.isBlank() ? workspaceRoot : Paths.get(defaultWorkspace).toAbsolutePath().normalize();
        try { if (storageRoot != null) storageRoot = storageRoot.toRealPath(); }
        catch (IOException e) { throw new ToolException("默认工作空间不可用", e); }

        // uploads/ 下的文件本身就有 /api/files 通道，不必再走 local-file 或拷贝。
        if (storageRoot != null && source.startsWith(storageRoot.resolve("uploads"))) {
            return "svg".equals(ext) ? "/api/local-file?path=" + encodeUrl(source.toString()) : "/api/files/" + relativeUnderUploads(storageRoot, source);
        }

        // 落在允许根内（默认/会话工作空间或下载目录）时直接引用，避免无谓复制。
        if (workspaceRoot != null && source.startsWith(workspaceRoot) && !source.startsWith(workspaceRoot.resolve("uploads"))) {
            return "/api/local-file?path=" + encodeUrl(source.toString());
        }
        if (underDownloads(source) && (workspaceRoot == null || !source.startsWith(workspaceRoot.resolve("uploads")))) {
            return "/api/local-file?path=" + encodeUrl(source.toString());
        }

        if (workspaceRoot == null) {
            throw new IllegalStateException("当前没有可用的工作空间，无法为范围外图片生成可访问链接");
        }
        return copyIntoUploads(source, ext, storageRoot);
    }

    /** 拷贝到 uploads/local-ref/<内容哈希>.<ext>，返回 /api/files 链接。 */
    private String copyIntoUploads(Path source, String ext, Path workspaceRoot) throws ToolException {
        Path targetDir = workspaceRoot.resolve("uploads").resolve(LOCAL_REF_DIR);
        String hash;
        byte[] content;
        try {
            int limit = "svg".equals(ext) ? 2 * 1024 * 1024 : (int) MAX_COPY_BYTES;
            try (var in = Files.newInputStream(source)) { content = in.readNBytes(limit + 1); }
            if (content.length > limit) throw new IllegalArgumentException("图片过大");
            String actor = context.get() == null || context.get().actorId() == null ? "local:default" : context.get().actorId();
            hash = sha256((actor + ":" + sha256(content)).getBytes(java.nio.charset.StandardCharsets.UTF_8));
        } catch (IOException e) {
            throw new ToolException("读取图片失败：" + e.getMessage(), e);
        }
        Path target = targetDir.resolve(hash + "." + ext).normalize();
        // 目标必须仍在 uploads 内：哈希来自内容，理论上不会带路径分隔符，这里再确认一次。
        if (!target.startsWith(workspaceRoot.resolve("uploads"))) {
            throw new IllegalStateException("拷贝目标越出 uploads 目录");
        }
        try {
            Files.createDirectories(workspaceRoot.resolve("uploads"));
            if (!workspaceRoot.resolve("uploads").toRealPath().startsWith(workspaceRoot)) throw new IOException("上传目录越界");
            Files.createDirectories(targetDir);
            if (!targetDir.toRealPath().startsWith(workspaceRoot.resolve("uploads").toRealPath())) throw new IOException("目标目录越界");
            if (!Files.exists(target)) {
                Path tmp = Files.createTempFile(targetDir, "local-ref-", ".tmp");
                try { Files.write(tmp, content); Files.move(tmp, target, java.nio.file.StandardCopyOption.ATOMIC_MOVE); }
                finally { Files.deleteIfExists(tmp); }
            }
            if (!target.toRealPath().startsWith(targetDir.toRealPath())) throw new IOException("目标文件越界");
            if (ownership != null) ownership.record(relativeUnderUploads(workspaceRoot, target),
                    context.get() == null ? "local:default" : context.get().actorId(), source.getFileName().toString());
        } catch (IOException e) {
            throw new ToolException("拷贝图片到工作空间失败：" + e.getMessage(), e);
        }
        return "svg".equals(ext) ? "/api/local-file?path=" + encodeUrl(target.toString()) : "/api/files/" + relativeUnderUploads(workspaceRoot, target);
    }

    private static String relativeUnderUploads(Path workspaceRoot, Path file) {
        Path uploads = workspaceRoot.resolve("uploads").toAbsolutePath().normalize();
        Path relative = uploads.relativize(file.toAbsolutePath().normalize());
        StringBuilder sb = new StringBuilder("uploads");
        for (Path part : relative) {
            sb.append('/').append(encodeUrl(part.toString()));
        }
        return sb.toString();
    }

    private static boolean underDownloads(Path source) {
        try {
            Path downloads = Paths.get(System.getProperty("user.home"), "Downloads").toAbsolutePath().normalize();
            if (!Files.isDirectory(downloads)) return false;
            return source.startsWith(downloads.toRealPath());
        } catch (IOException | RuntimeException e) {
            return false;
        }
    }

    private static String extensionOf(String name) {
        int dot = name.lastIndexOf('.');
        if (dot < 0 || dot == name.length() - 1) return "";
        return name.substring(dot + 1).toLowerCase(Locale.ROOT);
    }

    private static String encodeUrl(String value) {
        return java.net.URLEncoder.encode(value, java.nio.charset.StandardCharsets.UTF_8).replace("+", "%20");
    }

    private static String sha256(byte[] content) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(content));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    @Override
    public void setExecutionWorkspace(String workspace) {
        if (workspace == null) executionWorkspace.remove();
        else executionWorkspace.set(workspace);
    }

    @Override
    public void clearExecutionWorkspace() {
        executionWorkspace.remove();
    }
    @Override public void setApprovalService(com.zl.ai.gladosclaw.security.SecurityApprovalService service) { approvalService = service; }
    @Override public void setApprovalSessionKey(String key) { if (key == null) approvalSession.remove(); else approvalSession.set(key); }
    @Override public void setApprovalExecutionContext(com.zl.ai.gladosclaw.agent.AgentExecutionContext value) { setExecutionContext(value); }
    @Override public void clearApprovalContext() { approvalSession.remove(); }
    @Override public void setExecutionContext(com.zl.ai.gladosclaw.agent.AgentExecutionContext value) { if (value == null) context.remove(); else context.set(value); }
    @Override public void clearExecutionContext() { context.remove(); }
}
