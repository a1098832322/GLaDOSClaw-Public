package com.zl.ai.gladosclaw.web;

import com.zl.ai.gladosclaw.config.Config;
import com.zl.ai.gladosclaw.session.Session;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * {@code /api/local-file} 的读取范围策略。
 *
 * <p>Markdown 里的 {@code file:///} 媒体引用由前端改写成该路由。浏览器按安全策略不会
 * 加载 {@code file:}，所以必须由服务端把字节取回来；但服务端不能因此变成任意文件读取入口，
 * 因此这里把可读范围限定为三类根：</p>
 *
 * <ol>
 *   <li><b>默认工作空间</b>：{@code config.getWorkspacePath()}；</li>
 *   <li><b>会话工作空间</b>：会话显式选择的自定义目录；</li>
 *   <li><b>用户下载目录</b>：模型常引用用户刚导出的截图与文档。</li>
 * </ol>
 *
 * <p>三者之外一律拒绝。范围判定基于 {@code toRealPath()} 解析后的真实路径，
 * 因此符号链接不能借此穿出允许范围。</p>
 */
public final class LocalFileAccessPolicy {

    /** 允许读的图片扩展名；音视频类型由 MediaFilePolicy 管理。 */
    private static final Set<String> IMAGE_EXTENSIONS = Set.of("png", "jpg", "jpeg", "gif", "webp", "svg");

    /** 单张图片读取上限：20 MB。超出通常不是截图，而是误引用的大文件。 */
    public static final long MAX_BYTES = 20L * 1024 * 1024;

    /** SVG 上限更严：它是文本格式，超大 SVG 既无预览价值也可能拖慢渲染。 */
    public static final long MAX_SVG_BYTES = 2L * 1024 * 1024;

    private LocalFileAccessPolicy() {}

    /**
     * 校验候选路径并返回其真实路径。
     *
     * @return 解析后的真实路径；调用方可直接读取
     * @throws SecurityException        路径不在允许范围内
     * @throws IllegalArgumentException 参数非法（空、不存在、非文件）
     * @throws IOException              真实路径解析失败
     */
    public static Path resolveReadable(Config config, Session session, String rawPath) throws IOException {
        if (rawPath == null || rawPath.isBlank()) {
            throw new IllegalArgumentException("path 不能为空");
        }
        Path candidate = Paths.get(com.zl.ai.gladosclaw.config.PathResolver.expandHome(rawPath)).toAbsolutePath().normalize();
        if (!Files.exists(candidate)) {
            throw new IllegalArgumentException("文件不存在");
        }
        // 先解析真实路径再判定范围：符号链接指向允许根之外时，这里会得到真实位置并被拒绝。
        Path real = candidate.toRealPath();
        if (!Files.isRegularFile(real)) {
            throw new IllegalArgumentException("目标不是普通文件");
        }
        String ext = extensionOf(real.getFileName().toString());
        if (!IMAGE_EXTENSIONS.contains(ext) && !MediaFilePolicy.isMediaExtension(ext)) {
            throw new IllegalArgumentException("只支持图片、视频和音频类型");
        }
        if (!withinAllowedRoots(config, session, real)) {
            throw new SecurityException("该路径不在可读取范围内");
        }
        return real;
    }

    /** 目标真实路径是否落在任一允许根内。 */
    public static boolean withinAllowedRoots(Config config, Session session, Path real) {
        for (Path root : allowedRoots(config, session)) {
            if (real.startsWith(root)) return true;
        }
        return false;
    }

    /**
     * 当前生效的允许根（真实路径）。
     *
     * <p>根目录不存在时跳过而不是报错：用户可能没有下载目录。</p>
     */
    public static List<Path> allowedRoots(Config config, Session session) {
        List<Path> roots = allowedWorkspaceRoots(config, session);
        addRealRoot(roots, Paths.get(System.getProperty("user.home"), "Downloads").toString());
        return roots;
    }

    public static List<Path> allowedWorkspaceRoots(Config config, Session session) {
        List<Path> roots = new ArrayList<>();
        addRealRoot(roots, config == null ? null : config.getWorkspacePath());
        if (session != null) {
            String selected = session.getMetadata() == null ? null : session.getMetadata().getWorkspacePath();
            addRealRoot(roots, selected);
        }
        return roots;
    }

    private static void addRealRoot(List<Path> roots, String raw) {
        if (raw == null || raw.isBlank()) return;
        try {
            Path path = Paths.get(com.zl.ai.gladosclaw.config.PathResolver.expandHome(raw)).toAbsolutePath().normalize();
            if (!Files.isDirectory(path)) return;
            Path real = path.toRealPath();
            if (!roots.contains(real)) roots.add(real);
        } catch (IOException | RuntimeException ignored) {
            // 单个根不可用不影响其余根；范围判定退化为更严格而不是更宽松。
        }
    }

    /** 扩展名（小写，不含点）。 */
    public static String extensionOf(String name) {
        if (name == null) return "";
        int dot = name.lastIndexOf('.');
        if (dot < 0 || dot == name.length() - 1) return "";
        return name.substring(dot + 1).toLowerCase(Locale.ROOT);
    }

    /** 该扩展名的 Content-Type。 */
    public static String contentTypeOf(String ext) {
        MediaFilePolicy.Format media = MediaFilePolicy.declaredFormat(ext);
        if (media != null) return media.mime();
        return switch (ext) {
            case "png" -> "image/png";
            case "jpg", "jpeg" -> "image/jpeg";
            case "gif" -> "image/gif";
            case "webp" -> "image/webp";
            case "svg" -> "image/svg+xml";
            default -> "application/octet-stream";
        };
    }

    /** 单文件大小上限：SVG 单独收紧。 */
    public static long maxBytesOf(String ext) {
        return "svg".equals(ext) ? MAX_SVG_BYTES : MediaFilePolicy.isMediaExtension(ext) ? 100L * 1024 * 1024 : MAX_BYTES;
    }
}
