package com.zl.ai.gladosclaw.web.handler;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;
import com.zl.ai.gladosclaw.collaboration.AgentMessage;
import com.zl.ai.gladosclaw.collaboration.CollaborationRecord;
import com.zl.ai.gladosclaw.config.Config;
import com.zl.ai.gladosclaw.logger.GladosClawLogger;
import com.zl.ai.gladosclaw.web.SecurityMiddleware;
import com.zl.ai.gladosclaw.web.WebUtils;

import java.io.File;
import java.io.IOException;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.*;
import java.util.stream.Collectors;

/**
 * 多Agent协同任务管理处理器
 * 提供协同任务的列表、详情和删除功能
 */
public class CollaborationHandler {

    private static final GladosClawLogger logger = GladosClawLogger.getLogger("web");

    private final Config config;
    private final SecurityMiddleware security;
    private final String collaborationDir;

    public CollaborationHandler(Config config, SecurityMiddleware security, String workspacePath) {
        this.config = config;
        this.security = security;
        this.collaborationDir = workspacePath != null
                ? Paths.get(workspacePath, "collaboration").toString() : null;
    }

    /**
     * 处理HTTP请求
     */
    public void handle(HttpExchange exchange) throws IOException {
        if (!security.preCheck(exchange)) return;
        
        String path = exchange.getRequestURI().getPath();
        String method = exchange.getRequestMethod();
        String corsOrigin = config.getGateway().getCorsOrigin();

        try {
            // GET /api/collaboration/list - 获取协同任务列表
            if ("/api/collaboration/list".equals(path) && WebUtils.HTTP_METHOD_GET.equals(method)) {
                handleListCollaborations(exchange, corsOrigin);
            
            // GET /api/collaboration/{id} - 获取协同任务详情
            } else if (path.startsWith("/api/collaboration/") && WebUtils.HTTP_METHOD_GET.equals(method)) {
                String collabId = URLDecoder.decode(
                        path.substring("/api/collaboration/".length()), StandardCharsets.UTF_8);
                handleGetCollaborationDetail(exchange, collabId, corsOrigin);
            
            // DELETE /api/collaboration/{id} - 删除协同任务
            } else if (path.startsWith("/api/collaboration/") && (WebUtils.HTTP_METHOD_DELETE.equals(method) || WebUtils.HTTP_METHOD_POST.equals(method))) {
                String collabId = URLDecoder.decode(
                        path.substring("/api/collaboration/".length()), StandardCharsets.UTF_8);
                handleDeleteCollaboration(exchange, collabId, corsOrigin);
            
            } else {
                WebUtils.sendJson(exchange, 404, WebUtils.errorJson("未找到"), corsOrigin);
            }
        } catch (Exception e) {
            logger.error("Collaboration API error", Map.of("error", e.getMessage()));
            WebUtils.sendJson(exchange, 500, WebUtils.errorJson(e.getMessage()), corsOrigin);
        }
    }

    /**
     * 获取协同任务列表
     */
    private void handleListCollaborations(HttpExchange exchange, String corsOrigin) throws IOException {
        if (collaborationDir == null) {
            WebUtils.sendJson(exchange, 200, createEmptyListResponse(), corsOrigin);
            return;
        }

        File dir = new File(collaborationDir);
        if (!dir.exists() || !dir.isDirectory()) {
            WebUtils.sendJson(exchange, 200, createEmptyListResponse(), corsOrigin);
            return;
        }

        List<Map<String, Object>> records = new ArrayList<>();
        
        // 递归查找所有JSON文件（支持子目录）
        List<File> jsonFiles = findJsonFilesRecursive(dir);
        
        for (File file : jsonFiles) {
            try {
                String content = Files.readString(file.toPath());
                JsonNode jsonNode = WebUtils.MAPPER.readTree(content);
                
                Map<String, Object> record = new HashMap<>();
                record.put("id", jsonNode.path("id").asText(""));
                record.put("goal", jsonNode.path("goal").asText(""));
                record.put("mode", jsonNode.path("mode").asText(""));
                record.put("status", jsonNode.path("status").asText("UNKNOWN"));
                record.put("createdAt", jsonNode.path("createdAt").asLong(0));
                
                records.add(record);
            } catch (Exception e) {
                logger.warn("Failed to read collaboration record", 
                           Map.of("file", file.getName(), "error", e.getMessage()));
            }
        }

        // 按创建时间降序排序
        records.sort((a, b) -> Long.compare(
                (Long) b.getOrDefault("createdAt", 0L),
                (Long) a.getOrDefault("createdAt", 0L)
        ));

        ObjectNode response = WebUtils.MAPPER.createObjectNode();
        ArrayNode recordsArray = WebUtils.MAPPER.createArrayNode();
        
        for (Map<String, Object> record : records) {
            ObjectNode node = WebUtils.MAPPER.createObjectNode();
            node.put("id", (String) record.get("id"));
            node.put("goal", (String) record.get("goal"));
            node.put("mode", (String) record.get("mode"));
            node.put("status", (String) record.get("status"));
            node.put("createdAt", (Long) record.get("createdAt"));
            recordsArray.add(node);
        }
        
        response.set("records", recordsArray);
        WebUtils.sendJson(exchange, 200, response, corsOrigin);
    }

    /**
     * 递归查找目录下所有JSON文件
     *
     * @param directory 根目录
     * @return JSON文件列表
     */
    private List<File> findJsonFilesRecursive(File directory) {
        List<File> jsonFiles = new ArrayList<>();
        
        if (!directory.exists() || !directory.isDirectory()) {
            return jsonFiles;
        }
        
        File[] files = directory.listFiles();
        if (files == null) {
            return jsonFiles;
        }
        
        for (File file : files) {
            if (file.isDirectory()) {
                // 递归处理子目录
                jsonFiles.addAll(findJsonFilesRecursive(file));
            } else if (file.getName().endsWith(".json")) {
                // 添加JSON文件
                jsonFiles.add(file);
            }
        }
        
        return jsonFiles;
    }

    /**
     * 获取协同任务详情
     */
    private void handleGetCollaborationDetail(HttpExchange exchange, String collabId, String corsOrigin) 
            throws IOException {
        if (collaborationDir == null) {
            WebUtils.sendJson(exchange, 404, WebUtils.errorJson("Collaboration directory not found"), corsOrigin);
            return;
        }

        // 查找匹配的文件
        File dir = new File(collaborationDir);
        File targetFile = null;
        
        if (dir.exists() && dir.isDirectory()) {
            File[] files = dir.listFiles((d, name) -> name.contains(collabId) && name.endsWith(".json"));
            if (files != null && files.length > 0) {
                targetFile = files[0];
            }
        }

        if (targetFile == null) {
            WebUtils.sendJson(exchange, 404, WebUtils.errorJson("Collaboration not found"), corsOrigin);
            return;
        }

        try {
            String content = Files.readString(targetFile.toPath());
            JsonNode jsonNode = WebUtils.MAPPER.readTree(content);
            
            ObjectNode detail = WebUtils.MAPPER.createObjectNode();
            detail.put("id", jsonNode.path("id").asText(""));
            detail.put("goal", jsonNode.path("goal").asText(""));
            detail.put("mode", jsonNode.path("mode").asText(""));
            detail.put("status", jsonNode.path("status").asText("UNKNOWN"));
            detail.put("result", jsonNode.path("result").asText(""));
            detail.put("createdAt", jsonNode.path("createdAt").asLong(0));
            
            // 添加消息历史
            if (jsonNode.has("messages") && jsonNode.get("messages").isArray()) {
                detail.set("messages", jsonNode.get("messages"));
            }
            
            // 添加统计信息
            if (jsonNode.has("metrics")) {
                detail.set("metrics", jsonNode.get("metrics"));
            }
            
            WebUtils.sendJson(exchange, 200, detail, corsOrigin);
        } catch (Exception e) {
            logger.error("Failed to read collaboration detail", 
                        Map.of("id", collabId, "error", e.getMessage()));
            WebUtils.sendJson(exchange, 500, WebUtils.errorJson("Failed to read collaboration detail"), corsOrigin);
        }
    }

    /**
     * 删除协同任务
     */
    private void handleDeleteCollaboration(HttpExchange exchange, String collabId, String corsOrigin) 
            throws IOException {
        if (collaborationDir == null) {
            WebUtils.sendJson(exchange, 404, WebUtils.errorJson("Collaboration directory not found"), corsOrigin);
            return;
        }

        // 查找匹配的文件
        File dir = new File(collaborationDir);
        File targetFile = null;
        
        if (dir.exists() && dir.isDirectory()) {
            File[] files = dir.listFiles((d, name) -> name.contains(collabId) && name.endsWith(".json"));
            if (files != null && files.length > 0) {
                targetFile = files[0];
            }
        }

        if (targetFile == null) {
            WebUtils.sendJson(exchange, 404, WebUtils.errorJson("Collaboration not found"), corsOrigin);
            return;
        }

        try {
            boolean deleted = targetFile.delete();
            if (deleted) {
                logger.info("Collaboration deleted", Map.of("id", collabId));
                WebUtils.sendJson(exchange, 200, WebUtils.successJson("协同任务已删除"), corsOrigin);
            } else {
                WebUtils.sendJson(exchange, 500, WebUtils.errorJson("Failed to delete collaboration"), corsOrigin);
            }
        } catch (Exception e) {
            logger.error("Failed to delete collaboration", 
                        Map.of("id", collabId, "error", e.getMessage()));
            WebUtils.sendJson(exchange, 500, WebUtils.errorJson("Failed to delete collaboration"), corsOrigin);
        }
    }

    /**
     * 创建空列表响应
     */
    private ObjectNode createEmptyListResponse() {
        ObjectNode response = WebUtils.MAPPER.createObjectNode();
        response.set("records", WebUtils.MAPPER.createArrayNode());
        return response;
    }
}
