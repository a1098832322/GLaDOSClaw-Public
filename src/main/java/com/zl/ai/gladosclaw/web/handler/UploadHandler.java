package com.zl.ai.gladosclaw.web.handler;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;
import com.zl.ai.gladosclaw.config.Config;
import com.zl.ai.gladosclaw.logger.GladosClawLogger;
import com.zl.ai.gladosclaw.web.SecurityMiddleware;
import com.zl.ai.gladosclaw.web.WebUtils;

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
 * 支持的格式：图片（jpg, png, gif, webp, svg）、文档（txt, json, docx, xlsx, pdf）
 * 请求格式（JSON）：
 * {
 *   "images": [
 *     {"data": "base64编码的文件数据", "name": "可选的文件名", "type": "MIME类型"}
 *   ]
 * }
 * 
 * 响应格式：
 * {
 *   "files": ["uploads/xxx.jpg", "uploads/yyy.pdf"]
 * }
 */
public class UploadHandler {

    private static final GladosClawLogger logger = GladosClawLogger.getLogger("web");
    
    /** 上传文件存储子目录名 */
    private static final String UPLOADS_DIR = "uploads";
    
    /** 允许的 MIME 类型前缀 */
    private static final String[] ALLOWED_MIME_PREFIXES = {
        "image/",
        "text/",
        "application/pdf",
        "application/json",
        "application/vnd.openxmlformats-officedocument"
    };
    
    /** 单个文件最大大小（10MB） */
    private static final int MAX_FILE_SIZE = 10 * 1024 * 1024;

    private final Config config;
    private final SecurityMiddleware security;

    /**
     * 构造 UploadHandler，注入全局配置与安全中间件。
     */
    public UploadHandler(Config config, SecurityMiddleware security) {
        this.config = config;
        this.security = security;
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
            WebUtils.sendJson(exchange, 500, WebUtils.errorJson(e.getMessage()), corsOrigin);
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
        String body = WebUtils.readRequestBody(exchange);
        JsonNode json = WebUtils.MAPPER.readTree(body);
        
        JsonNode imagesNode = json.path("images");
        if (!imagesNode.isArray() || imagesNode.isEmpty()) {
            WebUtils.sendJson(exchange, 400, WebUtils.errorJson("No images provided"), corsOrigin);
            return;
        }

        // 确保上传目录存在（使用 getWorkspacePath 展开 ~ 为用户主目录）
        String workspace = config.getWorkspacePath();
        Path uploadsPath = Paths.get(workspace, UPLOADS_DIR);
        Files.createDirectories(uploadsPath);

        ArrayNode filesArray = WebUtils.MAPPER.createArrayNode();
        
        for (JsonNode imageNode : imagesNode) {
            String data = imageNode.path("data").asText();
            String name = imageNode.path("name").asText("");
            
            if (data.isEmpty()) {
                continue;
            }
            
            try {
                String savedPath = saveFile(uploadsPath, data, name);
                filesArray.add(savedPath);
            } catch (Exception e) {
                logger.warn("Failed to save file", Map.of("error", e.getMessage()));
            }
        }

        ObjectNode response = WebUtils.MAPPER.createObjectNode();
        response.set("files", filesArray);
        WebUtils.sendJson(exchange, 200, response, corsOrigin);
    }

    /**
     * 保存 Base64 编码的文件到文件系统。
     * 
     * @param uploadsPath 上传目录路径
     * @param dataUri Base64 数据 URI（如 "data:image/jpeg;base64,..." 或 "data:application/pdf;base64,..."）
     * @param originalName 原始文件名（可选）
     * @return 保存后的相对路径（如 "uploads/xxx.jpg"）
     */
    private String saveFile(Path uploadsPath, String dataUri, String originalName) throws IOException {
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
        String mimeType = header.split(";")[0];
        if (!isAllowedMimeType(mimeType)) {
            throw new IllegalArgumentException("File type not allowed: " + mimeType);
        }

        // 解码 Base64
        byte[] fileBytes = Base64.getDecoder().decode(base64Data);
        
        // 检查文件大小
        if (fileBytes.length > MAX_FILE_SIZE) {
            throw new IllegalArgumentException("File too large (max 10MB)");
        }

        // 生成文件名
        String extension = getExtensionFromMime(mimeType, originalName);
        String fileName = generateFileName(originalName, extension);
        
        // 保存文件
        Path filePath = uploadsPath.resolve(fileName);
        Files.write(filePath, fileBytes);
        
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
     */
    private boolean isAllowedMimeType(String mimeType) {
        for (String prefix : ALLOWED_MIME_PREFIXES) {
            if (mimeType.startsWith(prefix)) {
                return true;
            }
        }
        return false;
    }

    /**
     * 根据 MIME 类型和原始文件名获取文件扩展名。
     */
    private String getExtensionFromMime(String mimeType, String originalName) {
        // 首先尝试从 MIME 类型获取
        String ext = switch (mimeType) {
            case "image/png" -> ".png";
            case "image/gif" -> ".gif";
            case "image/webp" -> ".webp";
            case "image/svg+xml" -> ".svg";
            case "image/jpeg", "image/jpg" -> ".jpg";
            case "text/plain" -> ".txt";
            case "application/json" -> ".json";
            case "application/pdf" -> ".pdf";
            case "application/vnd.openxmlformats-officedocument.wordprocessingml.document" -> ".docx";
            case "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet" -> ".xlsx";
            default -> null;
        };
        
        // 如果 MIME 类型无法确定扩展名，则从原始文件名中提取
        if (ext == null && originalName != null && !originalName.isEmpty()) {
            int dotIndex = originalName.lastIndexOf('.');
            if (dotIndex > 0 && dotIndex < originalName.length() - 1) {
                ext = originalName.substring(dotIndex).toLowerCase();
            }
        }
        
        // 默认使用 .bin
        return ext != null ? ext : ".bin";
    }

    /**
     * 生成唯一文件名。
     * 
     * @param originalName 原始文件名（可选）
     * @param extension 文件扩展名
     * @return 唯一文件名
     */
    private String generateFileName(String originalName, String extension) {
        long timestamp = System.currentTimeMillis();
        String random = Long.toHexString(System.nanoTime()).substring(0, 6);

        if (originalName != null && !originalName.isEmpty()) {
            // 保留原始文件名，只替换非法字符，长度限制放宽到 80 字符
            String baseName = originalName;
            // 如果已有扩展名则去掉（后面统一追加以避免重复）
            int dotIdx = baseName.lastIndexOf('.');
            if (dotIdx > 0) baseName = baseName.substring(0, dotIdx);
            baseName = baseName.replaceAll("[^a-zA-Z0-9_\\-\\u4e00-\\u9fa5]", "_");
            if (baseName.length() > 80) baseName = baseName.substring(0, 80);
            return baseName + "_" + timestamp + "_" + random + extension;
        }

        return "file_" + timestamp + "_" + random + extension;
    }
}
