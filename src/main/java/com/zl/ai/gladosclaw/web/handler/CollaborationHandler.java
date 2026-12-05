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
import com.zl.ai.gladosclaw.security.AuditLog;
import com.zl.ai.gladosclaw.security.OperatorAuthorization;
import com.zl.ai.gladosclaw.multiagent.MultiAgentService;
import com.zl.ai.gladosclaw.multiagent.AgentMessageQueue;

import java.io.File;
import java.io.IOException;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.*;
import java.util.stream.Collectors;
import java.util.UUID;
import java.security.MessageDigest;

/**
 * 多Agent协同任务管理处理器
 * 提供协同任务的列表、详情和删除功能
 */
public class CollaborationHandler {

    private static final GladosClawLogger logger = GladosClawLogger.getLogger("web");

    private final Config config;
    private final SecurityMiddleware security;
    private final String collaborationDir;
    private volatile MultiAgentService multiAgentService;

    public CollaborationHandler(Config config, SecurityMiddleware security, String workspacePath) {
        this.config = config;
        this.security = security;
        this.collaborationDir = workspacePath != null
                ? Paths.get(workspacePath, "collaboration").toString() : null;
    }

    public void setMultiAgentService(MultiAgentService multiAgentService) {
        this.multiAgentService = multiAgentService;
        if (multiAgentService != null) {
            multiAgentService.setCollaborationTaskUpdateListener(this::onCollaborationTaskUpdate);
        }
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
            // POST /api/collaboration - 创建草稿；startAfterCreate 只进入审批状态
            if ("/api/collaboration".equals(path) && WebUtils.HTTP_METHOD_POST.equals(method)) {
                handleCreateCollaboration(exchange, corsOrigin);

            // GET /api/collaboration/list - 获取协同任务列表
            } else if ("/api/collaboration/list".equals(path) && WebUtils.HTTP_METHOD_GET.equals(method)) {
                handleListCollaborations(exchange, corsOrigin);
            
            // GET /api/collaboration/{id} - 获取协同任务详情
            } else if (path.startsWith("/api/collaboration/") && WebUtils.HTTP_METHOD_GET.equals(method)) {
                String collabId = URLDecoder.decode(
                        path.substring("/api/collaboration/".length()), StandardCharsets.UTF_8);
                handleGetCollaborationDetail(exchange, collabId, corsOrigin);
            
            // DELETE /api/collaboration/{id} - 删除协同任务
            } else if (path.startsWith("/api/collaboration/") && WebUtils.HTTP_METHOD_DELETE.equals(method)) {
                String collabId = URLDecoder.decode(
                        path.substring("/api/collaboration/".length()), StandardCharsets.UTF_8);
                handleDeleteCollaboration(exchange, collabId, corsOrigin);

            // POST /api/collaboration/{id}/{approve|reject|start}
            } else if (path.startsWith("/api/collaboration/") && WebUtils.HTTP_METHOD_POST.equals(method)) {
                String rest = path.substring("/api/collaboration/".length());
                int slash = rest.lastIndexOf('/');
                if (slash <= 0) {
                    WebUtils.sendJson(exchange, 400, WebUtils.errorJson("Invalid collaboration action"), corsOrigin);
                    return;
                }
                handleWorkflowAction(exchange, URLDecoder.decode(rest.substring(0, slash), StandardCharsets.UTF_8),
                        rest.substring(slash + 1), corsOrigin);
            
            } else {
                WebUtils.sendJson(exchange, 404, WebUtils.errorJson("未找到"), corsOrigin);
            }
        } catch (Exception e) {
            logger.error("Collaboration API error", Map.of("error", e.getMessage()));
            WebUtils.sendJson(exchange, 500, WebUtils.internalErrorJson(), corsOrigin);
        }
    }

    private synchronized void handleCreateCollaboration(HttpExchange exchange, String corsOrigin) throws IOException {
        if (collaborationDir == null) {
            WebUtils.sendJson(exchange, 503, WebUtils.errorJson("Collaboration directory not configured"), corsOrigin);
            return;
        }
        JsonNode body = WebUtils.MAPPER.readTree(WebUtils.readRequestBodyLimited(exchange));
        if (body == null || !body.isObject()) {
            WebUtils.sendJson(exchange, 400, WebUtils.errorJson("请求体必须是 JSON 对象"), corsOrigin);
            return;
        }
        String title = boundedText(body, "title", 120);
        String goal = boundedText(body, "goal", 10000);
        String mode = body.path("mode").asText("DISCUSS").trim().toUpperCase(Locale.ROOT);
        if (title.isBlank() || goal.isBlank()) {
            WebUtils.sendJson(exchange, 400, WebUtils.errorJson("title 和 goal 均为必填项"), corsOrigin);
            return;
        }
        if (!Set.of("DISCUSS", "TASKS", "WORKFLOW").contains(mode)) {
            WebUtils.sendJson(exchange, 400, WebUtils.errorJson("mode 必须是 DISCUSS、TASKS 或 WORKFLOW"), corsOrigin);
            return;
        }
        JsonNode participants = body.get("participants");
        if (participants == null || !participants.isArray() || participants.size() == 0 || participants.size() > 32) {
            WebUtils.sendJson(exchange, 400, WebUtils.errorJson("participants 必须包含 1 到 32 个 Agent ID"), corsOrigin);
            return;
        }
        for (JsonNode participant : participants) {
            if (!participant.isTextual() || participant.asText().isBlank()
                    || !WebUtils.isValidIdentifier(participant.asText())) {
                WebUtils.sendJson(exchange, 400, WebUtils.errorJson("participants 包含非法 Agent ID"), corsOrigin);
                return;
            }
        }
        String actor = security.currentUsername(exchange);
        String idempotencyKey = boundedText(body, "idempotencyKey", 160);
        String requestFingerprint = requestFingerprint(body, title, goal, mode);
        if (!idempotencyKey.isBlank()) {
            JsonNode existing = findIdempotentRecord(idempotencyKey, actor);
            if (existing != null) {
                if (!requestFingerprint.equals(existing.path("requestFingerprint").asText(""))) {
                    auditDenied(exchange, "create", idempotencyKey, "IDEMPOTENCY_PAYLOAD_CONFLICT");
                    WebUtils.sendJson(exchange, 409, WebUtils.errorJson("幂等键已用于其他请求"), corsOrigin);
                    return;
                }
                WebUtils.sendJson(exchange, 201, existing, corsOrigin);
                return;
            }
        }

        String teamId = boundedText(body, "teamId", 120);
        if (teamId.isBlank() || !WebUtils.isValidIdentifier(teamId)) {
            auditDenied(exchange, "create", teamId, "TEAM_REQUIRED");
            WebUtils.sendJson(exchange, 400, WebUtils.errorJson("teamId 为必填项且必须是合法标识符"), corsOrigin);
            return;
        }
        {
            JsonNode team = readTeam(teamId);
            if (team == null) {
                auditDenied(exchange, "create", teamId, "TEAM_NOT_FOUND");
                WebUtils.sendJson(exchange, 404, WebUtils.errorJson("团队不存在"), corsOrigin);
                return;
            }
            Set<String> members = new HashSet<>();
            team.path("memberIds").forEach(member -> { if (member.isTextual()) members.add(member.asText()); });
            for (JsonNode participant : participants) {
                if (!members.contains(participant.asText())
                        || !OperatorAuthorization.canUseAgent(config, actor, participant.asText())) {
                    auditDenied(exchange, "create", teamId, "PARTICIPANT_NOT_AUTHORIZED");
                    WebUtils.sendJson(exchange, 403, WebUtils.errorJson("参与 Agent 不属于当前团队或无权使用"), corsOrigin);
                    return;
                }
            }
        }

        long now = System.currentTimeMillis();
        String id = "collab-" + UUID.randomUUID();
        ObjectNode record = WebUtils.MAPPER.createObjectNode();
        record.put("id", id);
        record.put("title", title);
        record.put("goal", goal);
        record.put("mode", mode);
        record.put("status", body.path("startAfterCreate").asBoolean(false) ? "PLAN_PENDING" : "DRAFT");
        record.put("createdAt", now);
        record.put("ownerActor", actor == null ? "" : actor);
        record.put("teamId", teamId);
        record.put("startAfterCreate", body.path("startAfterCreate").asBoolean(false));
        if (!idempotencyKey.isBlank()) record.put("idempotencyKey", idempotencyKey);
        record.set("participants", participants.deepCopy());
        record.set("messages", WebUtils.MAPPER.createArrayNode());
        record.put("result", "");
        record.set("metrics", WebUtils.MAPPER.createObjectNode().put("draft", true));
        record.put("requestFingerprint", requestFingerprint);
        Path directory = Paths.get(collaborationDir).toAbsolutePath().normalize();
        Files.createDirectories(directory);
        Path file = directory.resolve(id + ".json").normalize();
        if (!file.startsWith(directory)) throw new IOException("invalid collaboration path");
        Files.writeString(file, WebUtils.MAPPER.writerWithDefaultPrettyPrinter().writeValueAsString(record));
        WebUtils.sendJson(exchange, 201, record, corsOrigin);
    }

    private JsonNode findIdempotentRecord(String key, String actor) {
        for (File file : collaborationDir == null ? List.<File>of() : findJsonFilesRecursive(new File(collaborationDir))) {
            try {
                JsonNode node = WebUtils.MAPPER.readTree(Files.readString(file.toPath()));
                if (key.equals(node.path("idempotencyKey").asText())
                        && Objects.equals(actor, node.path("ownerActor").asText())) return node;
            } catch (Exception ignored) { }
        }
        return null;
    }

    private String requestFingerprint(JsonNode body, String title, String goal, String mode) {
        StringBuilder value = new StringBuilder(title).append('\n').append(goal).append('\n').append(mode)
                .append('\n').append(boundedText(body, "teamId", 120))
                .append('\n').append(body.path("startAfterCreate").asBoolean(false));
        JsonNode p = body.get("participants");
        if (p != null && p.isArray()) p.forEach(item -> value.append('\n').append(item.asText("")));
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(value.toString().getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder();
            for (byte b : digest) hex.append(String.format("%02x", b));
            return hex.toString();
        } catch (Exception e) {
            throw new IllegalStateException("cannot fingerprint request", e);
        }
    }

    private JsonNode readTeam(String teamId) {
        try {
            Path file = Paths.get(collaborationDir).getParent().resolve("teams").resolve(teamId + ".json").normalize();
            Path teams = file.getParent().toAbsolutePath().normalize();
            if (!file.startsWith(teams) || !Files.isRegularFile(file)) return null;
            return WebUtils.MAPPER.readTree(Files.readString(file));
        } catch (Exception ignored) {
            return null;
        }
    }

    private synchronized void handleWorkflowAction(HttpExchange exchange, String collabId, String action, String corsOrigin)
            throws IOException {
        JsonNode record = readOwnedRecord(collabId, security.currentUsername(exchange));
        if (record == null) {
            auditDenied(exchange, action, collabId, "NOT_FOUND_OR_FORBIDDEN");
            WebUtils.sendJson(exchange, 404, WebUtils.errorJson("Collaboration not found"), corsOrigin);
            return;
        }
        if (!OperatorAuthorization.hasScope(config, security.currentUsername(exchange), "operator.approvals")) {
            auditDenied(exchange, action, collabId, "SCOPE_REQUIRED");
            WebUtils.sendJson(exchange, 403, WebUtils.errorJson("无权执行协作审批操作"), corsOrigin);
            return;
        }
        String current = record.path("status").asText("");
        String next;
        switch (action) {
            case "approve" -> {
                if (!"PLAN_PENDING".equals(current)) { WebUtils.sendJson(exchange, 409, WebUtils.errorJson("任务不在待审批状态"), corsOrigin); return; }
                next = "APPROVED";
            }
            case "reject" -> {
                if (!"PLAN_PENDING".equals(current)) { WebUtils.sendJson(exchange, 409, WebUtils.errorJson("任务不在待审批状态"), corsOrigin); return; }
                next = "REJECTED";
            }
            case "start" -> {
                if (!"APPROVED".equals(current)) { WebUtils.sendJson(exchange, 409, WebUtils.errorJson("任务必须先审批通过"), corsOrigin); return; }
                if (multiAgentService == null) {
                    WebUtils.sendJson(exchange, 503, WebUtils.errorJson("协作执行服务尚未初始化"), corsOrigin);
                    return;
                }
                List<String> participants = new ArrayList<>();
                record.path("participants").forEach(item -> { if (item.isTextual()) participants.add(item.asText()); });
                MultiAgentService.CollaborationDispatch dispatch = multiAgentService.startCollaborationTask(
                        record.path("teamId").asText(""), record.path("title").asText(""),
                        record.path("goal").asText(""), participants, collabId);
                if (dispatch.taskId() == null || (dispatch.result() != AgentMessageQueue.EnqueueResult.ACCEPTED
                        && dispatch.result() != AgentMessageQueue.EnqueueResult.DUPLICATE)) {
                    updatedDispatchFailure(record, dispatch.result());
                    Path failureFile = findRecordFile(collabId);
                    if (failureFile != null) {
                        Files.writeString(failureFile, WebUtils.MAPPER.writerWithDefaultPrettyPrinter()
                                .writeValueAsString(record));
                    }
                    WebUtils.sendJson(exchange, 409, WebUtils.errorJson("协作任务未能进入团队消息队列: " + dispatch.result()), corsOrigin);
                    return;
                }
                ((ObjectNode) record).put("teamTaskId", dispatch.taskId());
                ((ObjectNode) record).put("dispatchResult", dispatch.result().name());
                next = "QUEUED";
            }
            default -> { WebUtils.sendJson(exchange, 400, WebUtils.errorJson("未知协作任务操作"), corsOrigin); return; }
        }
        Path file = findRecordFile(collabId);
        ObjectNode updated = (ObjectNode) record;
        updated.put("status", next);
        updated.put("updatedAt", System.currentTimeMillis());
        updated.put("lastAction", action);
        updated.put("lastActionBy", security.currentUsername(exchange));
        Files.writeString(file, WebUtils.MAPPER.writerWithDefaultPrettyPrinter().writeValueAsString(updated));
        syncRecordFromTask(updated);
        AuditLog.event("collaboration." + action, security.currentUsername(exchange), collabId, "ALLOW");
        WebUtils.sendJson(exchange, 200, updated, corsOrigin);
    }

    private void updatedDispatchFailure(JsonNode record, AgentMessageQueue.EnqueueResult result) {
        if (record instanceof ObjectNode object) {
            object.put("dispatchResult", result == null ? "UNKNOWN" : result.name());
            object.put("status", "FAILED");
            object.put("failureCode", "COLLABORATION_DISPATCH_REJECTED");
            object.put("updatedAt", System.currentTimeMillis());
        }
    }

    private JsonNode readOwnedRecord(String id, String actor) {
        Path file = findRecordFile(id);
        if (file == null) return null;
        try {
            JsonNode node = WebUtils.MAPPER.readTree(Files.readString(file));
            return actor != null && actor.equals(node.path("ownerActor").asText()) ? node : null;
        } catch (Exception ignored) { return null; }
    }

    private Path findRecordFile(String id) {
        if (collaborationDir == null || id == null || !WebUtils.isValidIdentifier(id)) return null;
        Path directory = Paths.get(collaborationDir).toAbsolutePath().normalize();
        Path exact = directory.resolve(id + ".json").normalize();
        return exact.startsWith(directory) && Files.isRegularFile(exact) ? exact : null;
    }

    private void auditDenied(HttpExchange exchange, String action, String target, String reason) {
        AuditLog.denied("collaboration." + action, security.currentUsername(exchange), target, reason,
                requestId(exchange));
    }

    private static String requestId(HttpExchange exchange) {
        String value = exchange.getRequestHeaders().getFirst("X-Request-Id");
        if (value == null || value.isBlank()) return "unassigned";
        return value.substring(0, Math.min(128, value.length()));
    }

    private static String boundedText(JsonNode body, String name, int maxLength) {
        String value = body.path(name).asText("").trim();
        return value.length() > maxLength ? value.substring(0, maxLength) : value;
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
        String actor = security.currentUsername(exchange);
        
        // 递归查找所有JSON文件（支持子目录）
        List<File> jsonFiles = findJsonFilesRecursive(dir);
        
        for (File file : jsonFiles) {
            try {
                String content = Files.readString(file.toPath());
                JsonNode jsonNode = WebUtils.MAPPER.readTree(content);
                if (!actor.equals(jsonNode.path("ownerActor").asText(""))) continue;
                syncRecordFromTask(jsonNode);
                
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

        Path recordPath = findRecordFile(collabId);
        File targetFile = recordPath == null ? null : recordPath.toFile();

        if (targetFile == null) {
            WebUtils.sendJson(exchange, 404, WebUtils.errorJson("Collaboration not found"), corsOrigin);
            return;
        }

        try {
            String content = Files.readString(targetFile.toPath());
            JsonNode jsonNode = WebUtils.MAPPER.readTree(content);
            if (!security.currentUsername(exchange).equals(jsonNode.path("ownerActor").asText(""))) {
                auditDenied(exchange, "read", collabId, "NOT_FOUND_OR_FORBIDDEN");
                WebUtils.sendJson(exchange, 404, WebUtils.errorJson("Collaboration not found"), corsOrigin);
                return;
            }
            syncRecordFromTask(jsonNode);
            
            ObjectNode detail = WebUtils.MAPPER.createObjectNode();
            detail.put("id", jsonNode.path("id").asText(""));
            detail.put("title", jsonNode.path("title").asText(""));
            detail.put("goal", jsonNode.path("goal").asText(""));
            detail.put("mode", jsonNode.path("mode").asText(""));
            detail.put("status", jsonNode.path("status").asText("UNKNOWN"));
            detail.put("teamId", jsonNode.path("teamId").asText(""));
            if (jsonNode.has("participants")) detail.set("participants", jsonNode.get("participants"));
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

    /** Mirrors a task-board transition into the persisted collaboration record. */
    private synchronized void onCollaborationTaskUpdate(MultiAgentService.CollaborationTaskUpdate update) {
        if (update == null || collaborationDir == null) return;
        Path file = findRecordFile(update.collaborationId());
        if (file == null) return;
        try {
            JsonNode loaded = WebUtils.MAPPER.readTree(Files.readString(file));
            if (!(loaded instanceof ObjectNode record)) return;
            applyTaskUpdate(record, update.taskId(), update.status(), update.evidence(), update.updatedAt());
            Files.writeString(file, WebUtils.MAPPER.writerWithDefaultPrettyPrinter().writeValueAsString(record));
        } catch (Exception e) {
            logger.warn("Failed to persist collaboration task update", Map.of(
                    "collaborationId", update.collaborationId(), "error", String.valueOf(e.getMessage())));
        }
    }

    /** Pulls the current task-board state before list/detail responses, covering missed callbacks after restart. */
    private void syncRecordFromTask(JsonNode record) throws IOException {
        if (multiAgentService == null || !(record instanceof ObjectNode object)) return;
        String teamId = object.path("teamId").asText("");
        String taskId = object.path("teamTaskId").asText("");
        if (teamId.isBlank() || taskId.isBlank()) return;
        Map<String, Object> snapshot = multiAgentService.getTaskSnapshot(teamId, taskId);
        if (snapshot == null) return;
        @SuppressWarnings("unchecked")
        Map<String, String> evidence = (Map<String, String>) snapshot.getOrDefault("evidence", Map.of());
        applyTaskUpdate(object, taskId, String.valueOf(snapshot.get("status")), evidence,
                ((Number) snapshot.getOrDefault("updatedAt", 0L)).longValue());
        Path file = findRecordFile(object.path("id").asText(""));
        if (file != null) {
            Files.writeString(file, WebUtils.MAPPER.writerWithDefaultPrettyPrinter().writeValueAsString(object));
        }
    }

    private static void applyTaskUpdate(ObjectNode record, String taskId, String taskStatus,
                                        Map<String, String> evidence, long updatedAt) {
        record.put("teamTaskId", taskId);
        record.put("executionStatus", taskStatus == null ? "UNKNOWN" : taskStatus);
        record.put("status", collaborationStatus(taskStatus));
        record.put("updatedAt", updatedAt > 0 ? updatedAt : System.currentTimeMillis());
        if (evidence != null) {
            String summary = evidence.get("verificationSummary");
            if (summary != null && !summary.isBlank()) record.put("result", summary);
        }
        ObjectNode metrics = record.has("metrics") && record.get("metrics") instanceof ObjectNode existing
                ? existing : WebUtils.MAPPER.createObjectNode();
        metrics.put("taskStatus", taskStatus == null ? "UNKNOWN" : taskStatus);
        metrics.put("taskUpdatedAt", updatedAt);
        record.set("metrics", metrics);
    }

    private static String collaborationStatus(String taskStatus) {
        if (taskStatus == null) return "UNKNOWN";
        return switch (taskStatus) {
            case "PENDING", "READY", "IN_PROGRESS" -> "RUNNING";
            case "VERIFYING" -> "VERIFYING";
            case "DONE" -> "DONE";
            case "CANCELLED" -> "CANCELLED";
            case "BLOCKED" -> "BLOCKED";
            default -> taskStatus;
        };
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

        Path recordPath = findRecordFile(collabId);
        File targetFile = recordPath == null ? null : recordPath.toFile();

        if (targetFile == null) {
            WebUtils.sendJson(exchange, 404, WebUtils.errorJson("Collaboration not found"), corsOrigin);
            return;
        }

        try {
            JsonNode record = WebUtils.MAPPER.readTree(Files.readString(targetFile.toPath()));
            if (!security.currentUsername(exchange).equals(record.path("ownerActor").asText(""))) {
                auditDenied(exchange, "delete", collabId, "NOT_FOUND_OR_FORBIDDEN");
                WebUtils.sendJson(exchange, 404, WebUtils.errorJson("Collaboration not found"), corsOrigin);
                return;
            }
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
