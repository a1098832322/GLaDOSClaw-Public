package com.zl.ai.gladosclaw.web;

import java.util.Locale;
import java.util.Set;

/**
 * Web 附件的统一白名单。
 *
 * <p>上传、聊天附件校验和 Provider MIME 推断必须使用同一份规则，避免
 * “上传允许、发送时却按图片拒绝”这类链路不一致。</p>
 */
public final class AttachmentPolicy {

    private static final Set<String> IMAGE_EXTENSIONS = Set.of(
            "jpg", "jpeg", "png", "gif", "webp");
    private static final Set<String> DOCUMENT_EXTENSIONS = Set.of(
            "txt", "md", "markdown", "json", "pdf", "doc", "docx", "xls", "xlsx", "ppt", "pptx");
    private static final Set<String> ALLOWED_EXTENSIONS = Set.of(
            "jpg", "jpeg", "png", "gif", "webp",
            "txt", "md", "markdown", "json", "pdf", "doc", "docx", "xls", "xlsx", "ppt", "pptx");

    private AttachmentPolicy() {
    }

    public static boolean isImageExtension(String extensionOrPath) {
        return IMAGE_EXTENSIONS.contains(extension(extensionOrPath));
    }

    public static boolean isDocumentExtension(String extensionOrPath) {
        return DOCUMENT_EXTENSIONS.contains(extension(extensionOrPath));
    }

    public static boolean isAllowedExtension(String extensionOrPath) {
        return ALLOWED_EXTENSIONS.contains(extension(extensionOrPath))
                || MediaFilePolicy.isMediaExtension(extensionOrPath);
    }

    /** 校验 data URI 中声明的 MIME 类型。SVG 不在白名单内，避免同源存储型 XSS。 */
    public static boolean isAllowedMimeType(String mimeType) {
        if (mimeType == null || mimeType.isBlank()) {
            return false;
        }
        String normalized = mimeType.trim().toLowerCase(Locale.ROOT);
        return switch (normalized) {
            case "image/jpeg", "image/jpg", "image/png", "image/gif", "image/webp",
                    "video/mp4", "video/x-m4v", "video/webm", "video/quicktime", "video/x-msvideo",
                    "video/x-matroska", "video/mpeg", "video/3gpp", "audio/mpeg", "audio/mp4",
                    "audio/x-m4a", "audio/aac", "audio/wav", "audio/x-wav", "audio/ogg",
                    "audio/opus", "audio/flac", "audio/webm",
                    "text/plain", "text/markdown", "text/x-markdown", "application/json", "application/pdf",
                    "application/msword", "application/vnd.ms-excel",
                    "application/vnd.ms-powerpoint",
                    "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
                    "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
                    "application/vnd.openxmlformats-officedocument.presentationml.presentation" -> true;
            default -> false;
        };
    }

    /** 将 MIME 类型映射为规范扩展名；未知类型返回 null。 */
    public static String extensionForMime(String mimeType) {
        if (mimeType == null) return null;
        return switch (mimeType.trim().toLowerCase(Locale.ROOT)) {
            case "image/jpeg", "image/jpg" -> ".jpg";
            case "image/png" -> ".png";
            case "image/gif" -> ".gif";
            case "image/webp" -> ".webp";
            case "text/markdown", "text/x-markdown" -> ".md";
            case "text/plain" -> ".txt";
            case "application/json" -> ".json";
            case "application/pdf" -> ".pdf";
            case "application/msword" -> ".doc";
            case "application/vnd.ms-excel" -> ".xls";
            case "application/vnd.ms-powerpoint" -> ".ppt";
            case "application/vnd.openxmlformats-officedocument.wordprocessingml.document" -> ".docx";
            case "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet" -> ".xlsx";
            case "application/vnd.openxmlformats-officedocument.presentationml.presentation" -> ".pptx";
            default -> null;
        };
    }

    /** 从文件名或路径取得不带点的小写扩展名。 */
    public static String extension(String pathOrExtension) {
        if (pathOrExtension == null || pathOrExtension.isBlank()) return "";
        String value = pathOrExtension.toLowerCase(Locale.ROOT);
        int slash = Math.max(value.lastIndexOf('/'), value.lastIndexOf('\\'));
        int dot = value.lastIndexOf('.');
        if (dot < 0) {
            return slash < 0 ? value : "";
        }
        if (dot < slash || dot == value.length() - 1) {
            return value.startsWith(".") && value.indexOf('.', 1) < 0
                    ? value.substring(1) : "";
        }
        return value.substring(dot + 1);
    }
}
