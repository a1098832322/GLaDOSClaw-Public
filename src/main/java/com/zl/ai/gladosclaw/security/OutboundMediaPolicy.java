package com.zl.ai.gladosclaw.security;

import com.zl.ai.gladosclaw.bus.OutboundAttachment;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * 出站媒体的统一安全边界（FR-BOT-M02）。
 *
 * <p>「通道负责传输，安全策略负责授权」——媒体发送能力不等于允许任意文件读取。
 * 本类在<b>核心侧</b>执行一次完整校验，插件适配层必须再校验一次；插件声明的
 * 平台限制只能让结果更严格，不能让核心上限失效。</p>
 *
 * <p>校验维度：来源可信（受控工作空间内、防符号链接逃逸、非敏感目录）、
 * 形态与 MIME 白名单（默认可执行文件不外发）、单附件大小、单条数量、
 * 单轮总量、文件名 basename 化与长度上限。</p>
 *
 * <p>本类只做判定，不发送、不落盘、不改写调用方数据。</p>
 */
public final class OutboundMediaPolicy {

    /** 单个图片上限。超限先拒绝，绝不自动外传更大原文件。 */
    public static final long MAX_IMAGE_BYTES = 10L * 1024 * 1024;
    /** 单个普通文件上限。 */
    public static final long MAX_FILE_BYTES = 20L * 1024 * 1024;
    /** 单条消息附件数上限，防止一次工具调用产生大量外发。 */
    public static final int MAX_ATTACHMENTS = 10;
    /** 单轮总附件大小上限。 */
    public static final long MAX_TURN_BYTES = 30L * 1024 * 1024;
    /** 展示文件名长度上限（去除路径后只保留 basename）。 */
    public static final int MAX_FILENAME_LENGTH = 128;

    /** 媒体外发范围（由通道安全策略给出，默认仅图片）。 */
    public enum MediaScope {
        /** 禁止任何媒体外发。 */
        DENY,
        /** 仅允许图片。 */
        IMAGES_ONLY,
        /** 允许图片与普通文件。 */
        IMAGES_AND_FILES
    }

    /** 拒绝原因码；面向用户与审计稳定不变。 */
    public enum Rejection {
        /** 附件既无内联内容也无受控路径引用。 */
        MISSING_CONTENT,
        /** 当前策略不允许该形态（如策略仅允许图片却提交了文件）。 */
        SCOPE_DENIED,
        /** 超过单附件大小上限。 */
        TOO_LARGE,
        /** MIME 不在白名单内。 */
        MIME_NOT_ALLOWED,
        /** 命中可执行文件后缀或可执行 MIME，默认禁止外发。 */
        EXECUTABLE_NOT_ALLOWED,
        /** 路径不在受控工作空间内，或经符号链接逃逸出工作空间。 */
        PATH_OUTSIDE_WORKSPACE,
        /** 命中敏感目录（凭据、密钥、系统状态）。 */
        SENSITIVE_PATH,
        /** 引用的文件不存在、不可读或不是普通文件。 */
        FILE_UNREADABLE,
        /** 超过单条消息附件数上限。 */
        TOO_MANY_ATTACHMENTS,
        /** 超过单轮总附件大小上限。 */
        TURN_SIZE_EXCEEDED
    }

    /** 一条被拒绝的附件及其稳定原因。 */
    public record Rejected(String fileName, Rejection reason, String detail) {
        public Rejected {
            fileName = fileName == null || fileName.isBlank() ? "attachment" : fileName;
            detail = detail == null ? "" : detail;
        }
    }

    /**
     * 校验结果。{@code accepted} 为可发送的规范化附件（文件名已 basename 化并截断），
     * {@code rejected} 为必须向用户明确说明的拒绝项——调用方<b>不得</b>静默丢弃。
     */
    public record Decision(List<OutboundAttachment> accepted, List<Rejected> rejected) {
        public Decision {
            accepted = accepted == null ? List.of() : List.copyOf(accepted);
            rejected = rejected == null ? List.of() : List.copyOf(rejected);
        }

        public boolean hasRejected() { return !rejected.isEmpty(); }

        public boolean isEmpty() { return accepted.isEmpty(); }
    }

    private OutboundMediaPolicy() { }

    /**
     * 按当前通道策略校验一批附件。
     *
     * @param attachments 待发送附件（模型/工具产出，未经验证）
     * @param scope       通道安全策略给出的媒体外发范围
     * @param workspace   受控工作空间根目录；为空时只接受内联 data URL
     */
    public static Decision evaluate(List<OutboundAttachment> attachments, MediaScope scope, Path workspace) {
        MediaScope effectiveScope = scope == null ? MediaScope.IMAGES_ONLY : scope;
        if (attachments == null || attachments.isEmpty()) return new Decision(List.of(), List.of());
        if (effectiveScope == MediaScope.DENY) {
            List<Rejected> rejected = new ArrayList<>();
            for (OutboundAttachment attachment : attachments) {
                if (attachment == null) continue;
                rejected.add(new Rejected(attachment.displayName(), Rejection.SCOPE_DENIED,
                        "当前通道策略未允许媒体外发"));
            }
            return new Decision(List.of(), rejected);
        }

        List<OutboundAttachment> accepted = new ArrayList<>();
        List<Rejected> rejected = new ArrayList<>();
        long turnBytes = 0L;

        for (OutboundAttachment attachment : attachments) {
            if (attachment == null) continue;
            // 数量上限：超出的附件整体拒绝，不做"取前 N 个"的静默截断。
            if (accepted.size() + rejected.size() >= MAX_ATTACHMENTS) {
                rejected.add(new Rejected(attachment.displayName(), Rejection.TOO_MANY_ATTACHMENTS,
                        "单条消息附件数上限为 " + MAX_ATTACHMENTS));
                continue;
            }
            OutboundAttachment normalized = normalize(attachment, effectiveScope, workspace, rejected);
            if (normalized == null) continue;
            long size = normalized.getSizeBytes();
            if (turnBytes + size > MAX_TURN_BYTES) {
                rejected.add(new Rejected(normalized.displayName(), Rejection.TURN_SIZE_EXCEEDED,
                        "单轮附件总大小上限为 " + (MAX_TURN_BYTES / 1024 / 1024) + " MB"));
                continue;
            }
            turnBytes += size;
            accepted.add(normalized);
        }
        return new Decision(accepted, rejected);
    }

    /** 单附件校验；通过时返回规范化副本，否则把原因写入 {@code rejected} 并返回 {@code null}。 */
    private static OutboundAttachment normalize(OutboundAttachment attachment, MediaScope scope,
                                                Path workspace, List<Rejected> rejected) {
        String name = sanitizeFileName(attachment.getFileName(), attachment.getKind());
        String mime = attachment.getMimeType();

        if (attachment.getKind() == OutboundAttachment.Kind.FILE && scope == MediaScope.IMAGES_ONLY) {
            rejected.add(new Rejected(name, Rejection.SCOPE_DENIED, "当前通道策略只允许发送图片"));
            return null;
        }
        if ((attachment.getKind() == OutboundAttachment.Kind.AUDIO
                || attachment.getKind() == OutboundAttachment.Kind.VIDEO)
                && scope != MediaScope.IMAGES_AND_FILES) {
            rejected.add(new Rejected(name, Rejection.SCOPE_DENIED, "当前通道策略未允许音视频外发"));
            return null;
        }
        if (isExecutable(name, mime)) {
            rejected.add(new Rejected(name, Rejection.EXECUTABLE_NOT_ALLOWED,
                    "可执行文件默认不允许外发"));
            return null;
        }
        if (!mime.isBlank() && !isAllowedMime(mime)) {
            rejected.add(new Rejected(name, Rejection.MIME_NOT_ALLOWED, "不支持的媒体类型：" + mime));
            return null;
        }

        long limit = attachment.getKind() == OutboundAttachment.Kind.IMAGE
                ? MAX_IMAGE_BYTES : MAX_FILE_BYTES;
        long size = attachment.getSizeBytes();

        if (attachment.hasWorkspacePath()) {
            Path resolved = resolveContainedFile(attachment.getWorkspacePath(), workspace);
            if (resolved == null) {
                rejected.add(new Rejected(name, Rejection.PATH_OUTSIDE_WORKSPACE,
                        "附件必须来自受控工作空间内的文件"));
                return null;
            }
            if (touchesSensitivePath(resolved)) {
                rejected.add(new Rejected(name, Rejection.SENSITIVE_PATH,
                        "该文件位于敏感目录，不允许外发"));
                return null;
            }
            if (size <= 0) {
                try {
                    size = Files.size(resolved);
                } catch (IOException e) {
                    rejected.add(new Rejected(name, Rejection.FILE_UNREADABLE, "无法读取附件大小"));
                    return null;
                }
            }
            if (size > limit) {
                rejected.add(new Rejected(name, Rejection.TOO_LARGE,
                        "超过单附件上限 " + (limit / 1024 / 1024) + " MB"));
                return null;
            }
            // 同时提供内联数据时一并保留：不同通道取用方式不同（QQ 只接受 data URL，
            // 本地通道可直接读文件），此处不得替通道做选择而丢掉其中一种（FR-13.3）。
            String inlineData = null;
            if (attachment.hasInlineData()) {
                String candidate = attachment.getDataUrl();
                if (candidate.regionMatches(true, 0, "data:", 0, 5)) {
                    String inlineMime = dataUrlMimeType(candidate);
                    long inlineSize = size > 0 ? size : estimateDataUrlBytes(candidate);
                    boolean mimeAllowed = inlineMime.isBlank() || isAllowedMime(inlineMime);
                    if (mimeAllowed && inlineSize <= limit) inlineData = candidate;
                }
            }
            return OutboundAttachment.builder()
                    .kind(attachment.getKind()).fileName(name)
                    .mimeType(mime.isBlank() ? guessMimeType(name) : mime)
                    .sizeBytes(size).workspacePath(resolved.toString())
                    .dataUrl(inlineData)
                    .caption(attachment.getCaption()).sha256(attachment.getSha256())
                    .build();
        }

        if (attachment.hasInlineData()) {
            String dataUrl = attachment.getDataUrl();
            if (!dataUrl.regionMatches(true, 0, "data:", 0, 5)) {
                rejected.add(new Rejected(name, Rejection.MISSING_CONTENT, "内联内容不是合法的 data URL"));
                return null;
            }
            String inlineMime = dataUrlMimeType(dataUrl);
            if (!inlineMime.isBlank() && !isAllowedMime(inlineMime)) {
                rejected.add(new Rejected(name, Rejection.MIME_NOT_ALLOWED,
                        "不支持的媒体类型：" + inlineMime));
                return null;
            }
            if (size <= 0) size = estimateDataUrlBytes(dataUrl);
            if (size > limit) {
                rejected.add(new Rejected(name, Rejection.TOO_LARGE,
                        "超过单附件上限 " + (limit / 1024 / 1024) + " MB"));
                return null;
            }
            return OutboundAttachment.builder()
                    .kind(attachment.getKind()).fileName(name)
                    .mimeType(mime.isBlank() ? inlineMime : mime)
                    .sizeBytes(size).dataUrl(dataUrl)
                    .caption(attachment.getCaption()).sha256(attachment.getSha256())
                    .build();
        }

        rejected.add(new Rejected(name, Rejection.MISSING_CONTENT,
                "附件既没有受控文件引用也没有内联内容"));
        return null;
    }

    // ==================== 路径与文件名 ====================

    /**
     * 去除路径只保留 basename，剥离控制字符与路径分隔符，并截断到长度上限。
     * 展示给用户的文件名永远不携带服务器绝对路径。
     */
    public static String sanitizeFileName(String rawName, OutboundAttachment.Kind kind) {
        String value = rawName == null ? "" : rawName.trim();
        if (value.isEmpty()) return (kind == null ? "file" : kind.wireValue()) + "-attachment";
        // 统一分隔符后取最后一段，Windows 与 POSIX 路径都能处理
        value = value.replace('\\', '/');
        int slash = value.lastIndexOf('/');
        if (slash >= 0) value = value.substring(slash + 1);
        value = value.replaceAll("[\\p{Cntrl}]", "").replace("..", "_").trim();
        if (value.isEmpty() || ".".equals(value)) value = "attachment";
        if (value.length() > MAX_FILENAME_LENGTH) {
            String extension = "";
            int dot = value.lastIndexOf('.');
            if (dot > 0 && value.length() - dot <= 16) extension = value.substring(dot);
            int keep = Math.max(1, MAX_FILENAME_LENGTH - extension.length());
            value = value.substring(0, keep) + extension;
        }
        return value;
    }

    /**
     * 解析受控工作空间内的文件：先做词法包含性判断，再用真实路径复核，
     * 从而挡住 {@code ../} 与符号链接逃逸（与 {@code AgentRuntime.isUnderUploads} 同口径）。
     *
     * @return 规范化绝对路径；越界、不存在或不是普通文件时返回 {@code null}
     */
    public static Path resolveContainedFile(String rawPath, Path workspace) {
        if (rawPath == null || rawPath.isBlank() || workspace == null) return null;
        try {
            Path candidate = Paths.get(rawPath);
            if (!candidate.isAbsolute()) return null;
            Path root = workspace.toAbsolutePath().normalize();
            Path normalized = candidate.toAbsolutePath().normalize();
            if (!normalized.startsWith(root)) return null;
            Path realRoot = Files.exists(root) ? root.toRealPath() : root;
            if (!Files.exists(normalized, LinkOption.NOFOLLOW_LINKS)) return null;
            Path real = normalized.toRealPath();
            if (!real.startsWith(realRoot)) return null;
            return Files.isRegularFile(real) ? real : null;
        } catch (IOException | InvalidPathException | SecurityException e) {
            return null;
        }
    }

    /** 命中敏感目录标记（凭据、密钥、系统状态）——复用审批引擎的同一份清单。 */
    public static boolean touchesSensitivePath(Path path) {
        if (path == null) return false;
        String value = path.toString().replace('\\', '/').toLowerCase(Locale.ROOT);
        for (String marker : ApprovalPolicyEngine.SENSITIVE_PATH_MARKERS) {
            if (value.contains(marker)) return true;
        }
        return false;
    }

    // ==================== MIME ====================

    /** 允许外发的 MIME 白名单；{@code image/*} 与常见文档/压缩包。 */
    private static final Set<String> ALLOWED_MIME = Set.of(
            "image/png", "image/jpeg", "image/jpg", "image/gif", "image/webp", "image/bmp",
            "application/pdf", "text/plain", "text/csv", "text/markdown", "application/json",
            "application/zip", "application/x-zip-compressed", "application/gzip",
            "application/msword", "application/vnd.ms-excel", "application/vnd.ms-powerpoint",
            "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
            "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
            "application/vnd.openxmlformats-officedocument.presentationml.presentation");

    /** 可执行/脚本类后缀：即使 MIME 伪装成 octet-stream 也一律拒绝。 */
    private static final Set<String> EXECUTABLE_EXTENSIONS = Set.of(
            "exe", "bat", "cmd", "com", "scr", "pif", "msi", "msp", "cpl", "hta", "lnk", "reg",
            "dll", "so", "dylib", "sys", "drv", "elf", "bin", "jar", "class", "war",
            "sh", "bash", "zsh", "ksh", "csh", "ps1", "psm1", "vbs", "vbe", "js", "jse",
            "wsf", "wsh", "py", "pyc", "pl", "rb", "php", "app", "deb", "rpm", "apk", "dmg", "iso");

    /** 可执行/脚本/可携带脚本的 MIME，一律拒绝。 */
    private static final Set<String> EXECUTABLE_MIME = Set.of(
            "application/x-msdownload", "application/x-msdos-program", "application/x-executable",
            "application/x-sh", "application/x-shellscript", "application/x-httpd-php",
            "application/java-archive", "application/x-java-applet",
            "application/vnd.microsoft.portable-executable",
            "text/html", "application/xhtml+xml", "image/svg+xml", "application/javascript",
            "text/javascript", "application/x-msi", "application/x-apple-diskimage");

    /** 未知 MIME 时按扩展名推断；推断不出返回空串（不阻断，交由大小与路径判定）。 */
    public static String guessMimeType(String fileName) {
        String name = fileName == null ? "" : fileName.toLowerCase(Locale.ROOT);
        int dot = name.lastIndexOf('.');
        if (dot < 0 || dot == name.length() - 1) return "";
        return switch (name.substring(dot + 1)) {
            case "png" -> "image/png";
            case "jpg", "jpeg" -> "image/jpeg";
            case "gif" -> "image/gif";
            case "webp" -> "image/webp";
            case "bmp" -> "image/bmp";
            case "pdf" -> "application/pdf";
            case "txt" -> "text/plain";
            case "csv" -> "text/csv";
            case "md" -> "text/markdown";
            case "json" -> "application/json";
            case "zip" -> "application/zip";
            case "gz", "tgz" -> "application/gzip";
            default -> "";
        };
    }

    /** MIME 是否在白名单内（大小写不敏感，忽略 {@code ;charset=} 参数）。 */
    public static boolean isAllowedMime(String mimeType) {
        if (mimeType == null || mimeType.isBlank()) return false;
        return ALLOWED_MIME.contains(baseMime(mimeType));
    }

    /** 是否为可执行/脚本类附件（按后缀与 MIME 双重判定）。 */
    public static boolean isExecutable(String fileName, String mimeType) {
        if (mimeType != null && EXECUTABLE_MIME.contains(baseMime(mimeType))) return true;
        String name = fileName == null ? "" : fileName.toLowerCase(Locale.ROOT).trim();
        int dot = name.lastIndexOf('.');
        return dot >= 0 && dot < name.length() - 1 && EXECUTABLE_EXTENSIONS.contains(name.substring(dot + 1));
    }

    private static String baseMime(String mimeType) {
        String value = mimeType.trim().toLowerCase(Locale.ROOT);
        int semicolon = value.indexOf(';');
        return semicolon < 0 ? value : value.substring(0, semicolon).trim();
    }

    /** 从 {@code data:<mime>;base64,...} 中取出 MIME；非 data URL 返回空串。 */
    public static String dataUrlMimeType(String dataUrl) {
        if (dataUrl == null || !dataUrl.regionMatches(true, 0, "data:", 0, 5)) return "";
        int comma = dataUrl.indexOf(',');
        if (comma < 0) return "";
        String header = dataUrl.substring(5, comma);
        int semicolon = header.indexOf(';');
        return (semicolon < 0 ? header : header.substring(0, semicolon)).trim().toLowerCase(Locale.ROOT);
    }

    /** 估算 data URL 的原始字节数：base64 按 3/4 折算，其余按字符数。 */
    public static long estimateDataUrlBytes(String dataUrl) {
        if (dataUrl == null) return 0L;
        int comma = dataUrl.indexOf(',');
        if (comma < 0) return 0L;
        String header = dataUrl.substring(5, comma).toLowerCase(Locale.ROOT);
        long payload = dataUrl.length() - comma - 1L;
        if (payload <= 0) return 0L;
        return header.contains("base64") ? (payload / 4L) * 3L : payload;
    }
}
