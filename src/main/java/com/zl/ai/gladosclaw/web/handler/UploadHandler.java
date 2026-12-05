package com.zl.ai.gladosclaw.web.handler;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;
import com.zl.ai.gladosclaw.config.Config;
import com.zl.ai.gladosclaw.logger.GladosClawLogger;
import com.zl.ai.gladosclaw.web.AttachmentPolicy;
import com.zl.ai.gladosclaw.web.MediaFilePolicy;
import com.zl.ai.gladosclaw.web.GeneratedMp4Validator;
import com.zl.ai.gladosclaw.web.SecurityMiddleware;
import com.zl.ai.gladosclaw.web.WebUtils;
import com.zl.ai.gladosclaw.web.session.AttachmentOwnershipStore;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Base64;
import java.util.Map;
import java.util.UUID;

/**
 * 处理文件上传 API（/api/upload）。
 * 
 * 支持上传图片和文档文件，存储到 workspace/uploads 目录下。
 * 支持的格式：图片（jpg, jpeg, png, gif, webp）、文档（txt, json, pdf, doc/docx,
 * xls/xlsx, ppt/pptx）。
 * 请求格式（JSON）：
 * {
 *   "images": [
 *     {"data": "base64编码的文件数据", "name": "可选的文件名", "type": "MIME类型"}
 *   ]
 * }
 * 
 * 响应格式（files 保持兼容，attachments 提供原始文件名与存储路径）：
 * {
 *   "files": ["uploads/xxx.jpg", "uploads/yyy.pdf"]
 *   "attachments": [{"path":"uploads/xxx.jpg", "name":"原始文件名.jpg", "type":"image/jpeg"}]
 * }
 */
public class UploadHandler {

    private static final GladosClawLogger logger = GladosClawLogger.getLogger("web");
    
    /** 上传文件存储子目录名 */
    private static final String UPLOADS_DIR = "uploads";

    /** 单个文件最大大小（10MB） */
    private static final int MAX_FILE_SIZE = 10 * 1024 * 1024;

    private final Config config;
    private final SecurityMiddleware security;
    private final AttachmentOwnershipStore ownership;

    /**
     * 构造 UploadHandler，注入全局配置与安全中间件。
     */
    public UploadHandler(Config config, SecurityMiddleware security) {
        this(config, security, new AttachmentOwnershipStore(config.getWorkspacePath()));
    }

    /**
     * 完整构造：注入共享的附件归属登记（N-02）。生产路径由 WebConsoleServer
     * 注入与 FilesHandler/ChatHandler 共用的同一实例。
     */
    public UploadHandler(Config config, SecurityMiddleware security, AttachmentOwnershipStore ownership) {
        this.config = config;
        this.security = security;
        this.ownership = ownership;
    }

    /**
     * 入口路由：预检通过后，处理文件上传请求。
     */
    public void handle(HttpExchange exchange) throws IOException {
        if (!security.preCheck(exchange)) return;
        
        String method = exchange.getRequestMethod();
        String corsOrigin = config.getGateway().getCorsOrigin();

        try {
            if (WebUtils.HTTP_METHOD_POST.equals(method)) {
                handleUpload(exchange);
            } else {
                WebUtils.sendNotFound(exchange, corsOrigin);
            }
        } catch (Exception e) {
            logger.error("Upload API error", Map.of("error", e.getMessage()));
            WebUtils.sendJson(exchange, 500, WebUtils.internalErrorJson(), corsOrigin);
        }
    }

    /**
     * 处理文件上传请求。
     * 
     * 请求体格式：{"images": [{"data": "data:image/jpeg;base64,...", "name": "photo.jpg", "type": "image/jpeg"}]}
     * 响应格式：{"files": ["uploads/xxx.jpg"]}
     */
    private void handleUpload(HttpExchange exchange) throws IOException {
        String corsOrigin = config.getGateway().getCorsOrigin();
        String body;
        try {
            // P1-WEB-02：请求体总量上限 100MB（Content-Length 预检 + 累计读取兜底）
            body = WebUtils.readRequestBody(exchange, WebUtils.MAX_UPLOAD_BODY_SIZE);
        } catch (WebUtils.RequestBodyTooLargeException e) {
            WebUtils.sendPayloadTooLarge(exchange, corsOrigin);
            return;
        }
        JsonNode json = WebUtils.MAPPER.readTree(body);

        JsonNode imagesNode = json.path("images");
        if (!imagesNode.isArray() || imagesNode.isEmpty()) {
            WebUtils.sendJson(exchange, 400, WebUtils.errorJson("No images provided"), corsOrigin);
            return;
        }
        // P1-WEB-02：文件数量上限
        if (imagesNode.size() > WebUtils.MAX_UPLOAD_FILES) {
            WebUtils.sendJson(exchange, 400,
                    WebUtils.errorJson("文件数量超过上限 (" + WebUtils.MAX_UPLOAD_FILES + " 个)"),
                    corsOrigin);
            return;
        }

        // 确保上传目录存在（使用 getWorkspacePath 展开 ~ 为用户主目录）
        String workspace = config.getWorkspacePath();
        Path uploadsPath = Paths.get(workspace, UPLOADS_DIR);
        Files.createDirectories(uploadsPath);

        ArrayNode filesArray = WebUtils.MAPPER.createArrayNode();
        ArrayNode attachmentsArray = WebUtils.MAPPER.createArrayNode();
        // N-02：以上传者身份登记附件归属
        String username = security.currentUsername(exchange);

        for (JsonNode imageNode : imagesNode) {
            String data = imageNode.path("data").asText();
            String name = imageNode.path("name").asText("");

            if (data.isEmpty()) {
                continue;
            }

            try {
                String savedPath = saveFile(uploadsPath, data, name, imageNode.path("type").asText(""));
                try {
                    ownership.record(savedPath, username, name);
                } catch (Exception recordError) {
                    if (MediaFilePolicy.isMediaExtension(savedPath)) {
                        Files.deleteIfExists(uploadsPath.resolve(Path.of(savedPath).getFileName()));
                        throw new IOException("Media ownership registration failed", recordError);
                    }
                    // 归属登记失败按 degraded 处理：文件已保存且响应用户可见，
                    // 但该文件回退为"历史文件"语义（放行已认证用户）。
                    logger.warn("Attachment ownership registration failed",
                            Map.of("path", savedPath, "error", String.valueOf(recordError.getMessage())));
                }
                filesArray.add(savedPath);
                ObjectNode attachment = attachmentsArray.addObject();
                attachment.put("path", savedPath);
                attachment.put("name", name.isBlank() ? savedPath.substring(savedPath.lastIndexOf('/') + 1) : name);
                attachment.put("type", imageNode.path("type").asText(mimeTypeFromDataUri(data)));
            } catch (Exception e) {
                logger.warn("Failed to save file", Map.of("error", e.getMessage()));
            }
        }

        ObjectNode response = WebUtils.MAPPER.createObjectNode();
        response.set("files", filesArray);
        response.set("attachments", attachmentsArray);
        WebUtils.sendJson(exchange, 200, response, corsOrigin);
    }

    private String mimeTypeFromDataUri(String dataUri) {
        int comma = dataUri == null ? -1 : dataUri.indexOf(',');
        if (dataUri == null || !dataUri.startsWith("data:") || comma <= 5) return "";
        return dataUri.substring(5, comma).split(";", 2)[0];
    }

    /**
     * 保存 Base64 编码的文件到文件系统。
     * 
     * @param uploadsPath 上传目录路径
     * @param dataUri Base64 数据 URI（如 "data:image/jpeg;base64,..." 或 "data:application/pdf;base64,..."）
     * @param originalName 原始文件名（可选）
     * @return 保存后的相对路径（如 "uploads/xxx.jpg"）
     */
    private String saveFile(Path uploadsPath, String dataUri, String originalName, String declaredType) throws IOException {
        // 解析 data URI
        if (!dataUri.startsWith("data:")) {
            throw new IllegalArgumentException("Invalid data URI format");
        }

        int commaIndex = dataUri.indexOf(',');
        if (commaIndex == -1) {
            throw new IllegalArgumentException("Invalid data URI format");
        }

        String header = dataUri.substring(5, commaIndex);  // "image/jpeg;base64"
        String base64Data = dataUri.substring(commaIndex + 1);

        // 解析 MIME 类型
        String mimeType = header.split(";", 2)[0].trim().toLowerCase();
        // 部分浏览器对旧 Office 格式或 PPTX 不提供 MIME 类型；此时使用原始扩展名
        // 推断，但仍必须命中统一白名单。
        boolean media = MediaFilePolicy.isMediaExtension(originalName);
        boolean genericMime = mimeType.isEmpty() || "application/octet-stream".equals(mimeType);
        if (genericMime && media) {
            mimeType = MediaFilePolicy.declaredFormat(originalName).mime();
        } else if ((mimeType.isEmpty() || "application/octet-stream".equals(mimeType))
                && AttachmentPolicy.isAllowedExtension(originalName)) {
            String inferred = AttachmentPolicy.extension(originalName);
            mimeType = mimeTypeForExtension(inferred);
        }
        if (!isAllowedMimeType(mimeType)) {
            throw new IllegalArgumentException("File type not allowed: " + mimeType);
        }

        // P1-WEB-02：解码前用 Base64 长度估算单文件大小，超限立即拒绝（避免无谓解码）
        long estimatedBytes = base64Data.length() * 3L / 4;
        if (estimatedBytes > MAX_FILE_SIZE) {
            throw new IllegalArgumentException("File too large (max 10MB)");
        }

        // 解码 Base64
        byte[] fileBytes = Base64.getDecoder().decode(base64Data);

        // 解码后再次校验实际大小
        if (fileBytes.length > MAX_FILE_SIZE) {
            throw new IllegalArgumentException("File too large (max 10MB)");
        }

        if (media) {
            MediaFilePolicy.Format actual = MediaFilePolicy.detect(originalName, fileBytes, fileBytes.length);
            if (actual == null || (!genericMime && !MediaFilePolicy.mimeMatches(originalName, mimeType, actual))
                    || (declaredType != null && !declaredType.isBlank()
                        && !"application/octet-stream".equalsIgnoreCase(declaredType)
                        && !MediaFilePolicy.mimeMatches(originalName, declaredType, actual))) {
                throw new IllegalArgumentException("Media type does not match file contents");
            }
        } else if (mimeType.startsWith("audio/") || mimeType.startsWith("video/")) {
            throw new IllegalArgumentException("Media filename extension is required");
        }

        // 生成文件名
        String extension = media ? "." + AttachmentPolicy.extension(originalName)
                : getExtensionFromMime(mimeType, originalName);
        String fileName = generateFileName(originalName, extension);
        
        // 保存文件
        Path filePath = uploadsPath.resolve(fileName);
        Files.write(filePath, fileBytes);
        if (media && (extension.equals(".mp4") || extension.equals(".m4v") || extension.equals(".m4a"))) {
            boolean valid;
            try (var channel = java.nio.channels.FileChannel.open(filePath, java.nio.file.StandardOpenOption.READ)) {
                valid = GeneratedMp4Validator.isValid(channel, !extension.equals(".m4a"));
            } catch (IOException e) {
                Files.deleteIfExists(filePath);
                throw e;
            }
            if (!valid) {
                Files.deleteIfExists(filePath);
                throw new IllegalArgumentException("Invalid media container or codec");
            }
        }

        // 验证文件是否实际存在
        if (Files.exists(filePath)) {
            logger.info("文件保存成功", Map.of(
                    "file_path", filePath.toString(),
                    "relative_path", UPLOADS_DIR + "/" + fileName,
                    "size", fileBytes.length,
                    "type", mimeType));
        } else {
            logger.error("文件保存失败，文件不存在", Map.of("file_path", filePath.toString()));
        }
        
        // 返回相对路径（用于前端显示和存储）
        return UPLOADS_DIR + "/" + fileName;
    }

    /**
     * 检查 MIME 类型是否在允许列表中。
     * SVG 被明确禁止（P1-WEB-04：同源存储型 XSS 风险）。
     */
    private boolean isAllowedMimeType(String mimeType) {
        return AttachmentPolicy.isAllowedMimeType(mimeType);
    }

    /**
     * 判断扩展名是否属于危险/可执行类型，禁止作为上传文件的扩展名。
     */
    private boolean isDangerousExtension(String ext) {
        return ext.equals(".svg") || ext.equals(".html") || ext.equals(".htm")
                || ext.equals(".js") || ext.equals(".css") || ext.equals(".xml")
                || ext.equals(".exe") || ext.equals(".bat") || ext.equals(".cmd")
                || ext.equals(".sh") || ext.equals(".ps1") || ext.equals(".jar");
    }

    /**
     * 根据 MIME 类型和原始文件名获取文件扩展名。
     */
    private String getExtensionFromMime(String mimeType, String originalName) {
        // 首先尝试从 MIME 类型获取
        String ext = AttachmentPolicy.extensionForMime(mimeType);

        // 如果 MIME 类型无法确定扩展名，则从原始文件名中提取（禁止 .svg/.html 等可执行扩展名）
        if (ext == null && originalName != null && !originalName.isEmpty()) {
            int dotIndex = originalName.lastIndexOf('.');
            if (dotIndex > 0 && dotIndex < originalName.length() - 1) {
                ext = originalName.substring(dotIndex).toLowerCase();
                if (isDangerousExtension(ext) || !AttachmentPolicy.isAllowedExtension(ext)) {
                    ext = ".bin";
                }
            }
        }

        // 默认使用 .bin
        return ext != null ? ext : ".bin";
    }

    private String mimeTypeForExtension(String extension) {
        return switch (extension) {
            case "jpg", "jpeg" -> "image/jpeg";
            case "png" -> "image/png";
            case "gif" -> "image/gif";
            case "webp" -> "image/webp";
            case "md", "markdown" -> "text/markdown";
            case "txt" -> "text/plain";
            case "json" -> "application/json";
            case "pdf" -> "application/pdf";
            case "doc" -> "application/msword";
            case "docx" -> "application/vnd.openxmlformats-officedocument.wordprocessingml.document";
            case "xls" -> "application/vnd.ms-excel";
            case "xlsx" -> "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet";
            case "ppt" -> "application/vnd.ms-powerpoint";
            case "pptx" -> "application/vnd.openxmlformats-officedocument.presentationml.presentation";
            default -> "";
        };
    }

    /**
     * 生成唯一文件名。
     * 
     * @param originalName 原始文件名（可选）
     * @param extension 文件扩展名
     * @return 唯一文件名
     */
    private String generateFileName(String originalName, String extension) {
        // 原始名称只回显给用户，不进入存储路径；UUID 提供不可枚举的资源名。
        return UUID.randomUUID().toString().replace("-", "") + extension;
    }
}
