package com.zl.ai.gladosclaw.web.handler;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;
import com.zl.ai.gladosclaw.config.Config;
import com.zl.ai.gladosclaw.logger.GladosClawLogger;
import com.zl.ai.gladosclaw.multiagent.AgentDefinition;
import com.zl.ai.gladosclaw.multiagent.AgentMessageQueue;
import com.zl.ai.gladosclaw.multiagent.MultiAgentService;
import com.zl.ai.gladosclaw.multiagent.TeamDefinition;
import com.zl.ai.gladosclaw.multiagent.TeamRegistry;
import com.zl.ai.gladosclaw.web.SecurityMiddleware;
import com.zl.ai.gladosclaw.web.WebUtils;

import java.io.IOException;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 团队管理 HTTP 处理器
 * <p>
 * 提供团队 CRUD 操作的 REST API，遵循现有 {@link CollaborationHandler} 模式。
 * </p>
 */
public class TeamHandler {

    private static final GladosClawLogger logger = GladosClawLogger.getLogger("web");

    private final Config config;
    private final SecurityMiddleware security;
    private final TeamRegistry teamRegistry;
    private final MultiAgentService multiAgentService;
    private volatile com.zl.ai.gladosclaw.harness.HarnessService harnessService;

    public TeamHandler(Config config, SecurityMiddleware security,
                      TeamRegistry teamRegistry, MultiAgentService multiAgentService) {
        this.config = config;
        this.security = security;
        this.teamRegistry = teamRegistry;
        this.multiAgentService = multiAgentService;
    }

    /** 注入 Harness 服务（可选：任务入口自动选型路由） */
    public void setHarnessService(com.zl.ai.gladosclaw.harness.HarnessService harnessService) {
        this.harnessService = harnessService;
    }

    public void handle(HttpExchange exchange) throws IOException {
        if (!security.preCheck(exchange)) return;

        String path = exchange.getRequestURI().getPath();
        String method = exchange.getRequestMethod();
        String corsOrigin = config.getGateway().getCorsOrigin();

        try {
            // GET /api/teams
            if (WebUtils.API_TEAMS.equals(path) && WebUtils.HTTP_METHOD_GET.equals(method)) {
                handleList(exchange, corsOrigin);

            // POST /api/teams
            } else if (WebUtils.API_TEAMS.equals(path) && WebUtils.HTTP_METHOD_POST.equals(method)) {
                handleCreate(exchange, corsOrigin);

            // GET /api/teams/{id}/chat
            } else if (path.endsWith("/chat") && WebUtils.HTTP_METHOD_GET.equals(method)) {
                String teamId = extractId(path.replace("/chat", ""), WebUtils.API_TEAMS);
                handleTeamChat(exchange, teamId, corsOrigin);

            // POST /api/teams/{id}/tasks/{taskId} (must check before generic GET)
            } else if (path.contains("/tasks/") && WebUtils.HTTP_METHOD_POST.equals(method)) {
                String base2 = path.substring(0, path.indexOf("/tasks/"));
                String teamId2 = extractId(base2, WebUtils.API_TEAMS);
                String taskId2 = path.substring(path.indexOf("/tasks/") + 7);
                handleTaskAction(exchange, teamId2, taskId2, corsOrigin);

            // GET /api/teams/{id}/tasks/since?ts=... (must be before /tasks)
            } else if (path.endsWith("/tasks/since") && WebUtils.HTTP_METHOD_GET.equals(method)) {
                String base = path.replace("/tasks/since", "");
                String teamId = extractId(base, WebUtils.API_TEAMS);
                handleTasksSince(exchange, teamId, corsOrigin);

            // POST /api/teams/{id}/ratings/user
            } else if (path.endsWith("/ratings/user") && WebUtils.HTTP_METHOD_POST.equals(method)) {
                String teamId = extractId(path.replace("/ratings/user", ""), WebUtils.API_TEAMS);
                handleUserRating(exchange, teamId, corsOrigin);

            // POST /api/teams/{id}/elect/confirm
            } else if (path.endsWith("/elect/confirm") && WebUtils.HTTP_METHOD_POST.equals(method)) {
                String teamId = extractId(path.replace("/elect/confirm", ""), WebUtils.API_TEAMS);
                handleElectConfirm(exchange, teamId, corsOrigin);

            // POST /api/teams/{id}/elect/reject
            } else if (path.endsWith("/elect/reject") && WebUtils.HTTP_METHOD_POST.equals(method)) {
                String teamId = extractId(path.replace("/elect/reject", ""), WebUtils.API_TEAMS);
                handleElectReject(exchange, teamId, corsOrigin);

            // GET /api/teams/{id}/elect/status
            } else if (path.endsWith("/elect/status") && WebUtils.HTTP_METHOD_GET.equals(method)) {
                String teamId = extractId(path.replace("/elect/status", ""), WebUtils.API_TEAMS);
                handleElectStatus(exchange, teamId, corsOrigin);

            // GET /api/teams/{id}/tasks (must be before generic GET /api/teams/{id})
            } else if (path.endsWith("/tasks") && WebUtils.HTTP_METHOD_GET.equals(method)) {
                String teamId = extractId(path.replace("/tasks", ""), WebUtils.API_TEAMS);
                handleGetTasks(exchange, teamId, corsOrigin);

            // GET /api/teams/{id}
            } else if (path.startsWith(WebUtils.API_TEAMS + "/") && WebUtils.HTTP_METHOD_GET.equals(method)
                    && !path.contains("/member") && !path.contains("/broadcast")
                    && !path.contains("/tasks") && !path.contains("/chats")) {
                String teamId = extractId(path, WebUtils.API_TEAMS);
                handleGet(exchange, teamId, corsOrigin);

            // PUT /api/teams/{id}
            } else if (path.startsWith(WebUtils.API_TEAMS + "/") && WebUtils.HTTP_METHOD_PUT.equals(method)
                    && !path.contains("/member") && !path.contains("/broadcast")) {
                String teamId = extractId(path, WebUtils.API_TEAMS);
                handleUpdate(exchange, teamId, corsOrigin);

            // DELETE /api/teams/{id}
            } else if (path.startsWith(WebUtils.API_TEAMS + "/") &&
                    (WebUtils.HTTP_METHOD_DELETE.equals(method) || "DELETE".equalsIgnoreCase(method))
                    && !path.contains("/member") && !path.contains("/broadcast")) {
                String teamId = extractId(path, WebUtils.API_TEAMS);
                handleDelete(exchange, teamId, corsOrigin);

            // POST /api/teams/{id}/broadcast
            } else if (path.endsWith("/broadcast") && WebUtils.HTTP_METHOD_POST.equals(method)) {
                String teamId = extractId(path.replace("/broadcast", ""), WebUtils.API_TEAMS);
                handleBroadcast(exchange, teamId, corsOrigin);

            // POST /api/teams/{id}/compress
            } else if (path.endsWith("/compress") && WebUtils.HTTP_METHOD_POST.equals(method)) {
                String teamId = extractId(path.replace("/compress", ""), WebUtils.API_TEAMS);
                handleCompressTeam(exchange, teamId, corsOrigin);

            // GET /api/teams/{id}/member/{agentId}/chats
            } else if (path.contains("/member/") && path.endsWith("/chats") && WebUtils.HTTP_METHOD_GET.equals(method)) {
                String memberPath = path.replace("/chats", "");
                String teamId = extractId(memberPath.substring(0, memberPath.indexOf("/member/")), WebUtils.API_TEAMS);
                String agentId = memberPath.substring(memberPath.indexOf("/member/") + 8);
                handleMemberChats(exchange, teamId, agentId, corsOrigin);

            // GET /api/teams/{id}/member/{agentId}/chat/{otherId}
            } else if (path.contains("/member/") && path.contains("/chat/") && WebUtils.HTTP_METHOD_GET.equals(method)) {
                String base3 = path.substring(0, path.indexOf("/member/"));
                String teamId3 = extractId(base3, WebUtils.API_TEAMS);
                String rest3 = path.substring(path.indexOf("/member/") + 8);
                String agentId3 = rest3.substring(0, rest3.indexOf("/chat/"));
                String otherId = rest3.substring(rest3.indexOf("/chat/") + 6);
                handleMemberChatDetail(exchange, teamId3, agentId3, otherId, corsOrigin);

            // POST /api/teams/{id}/member/{agentId}
            } else if (path.contains("/member/") && WebUtils.HTTP_METHOD_POST.equals(method)) {
                String basePath = path.substring(0, path.indexOf("/member/"));
                String teamId = extractId(basePath, WebUtils.API_TEAMS);
                String agentId = path.substring(path.indexOf("/member/") + 8);
                handleAddMember(exchange, teamId, agentId, corsOrigin);

            // DELETE /api/teams/{id}/member/{agentId}
            } else if (path.contains("/member/") &&
                    (WebUtils.HTTP_METHOD_DELETE.equals(method) || "DELETE".equalsIgnoreCase(method))) {
                String basePath = path.substring(0, path.indexOf("/member/"));
                String teamId = extractId(basePath, WebUtils.API_TEAMS);
                String agentId = path.substring(path.indexOf("/member/") + 8);
                handleRemoveMember(exchange, teamId, agentId, corsOrigin);

            } else {
                WebUtils.sendJson(exchange, 404, WebUtils.errorJson("未找到"), corsOrigin);
            }
        } catch (Exception e) {
            logger.error("Team API error", Map.of("error", e.getMessage()));
            WebUtils.sendJson(exchange, 500, WebUtils.errorJson(e.getMessage()), corsOrigin);
        }
    }

    private void handleList(HttpExchange exchange, String corsOrigin) throws IOException {
        List<TeamDefinition> teams = teamRegistry.listAll();
        ArrayNode arr = WebUtils.MAPPER.createArrayNode();
        for (TeamDefinition team : teams) {
            arr.add(teamToJson(team));
        }
        ObjectNode response = WebUtils.MAPPER.createObjectNode();
        response.set("teams", arr);
        WebUtils.sendJson(exchange, 200, response, corsOrigin);
    }

    private void handleGet(HttpExchange exchange, String teamId, String corsOrigin) throws IOException {
        TeamDefinition team = teamRegistry.get(teamId);
        if (team == null) {
            WebUtils.sendJson(exchange, 404, WebUtils.errorJson("团队不存在"), corsOrigin);
            return;
        }
        WebUtils.sendJson(exchange, 200, teamToJson(team), corsOrigin);
    }

    private void handleCreate(HttpExchange exchange, String corsOrigin) throws IOException {
        JsonNode body = WebUtils.MAPPER.readTree(exchange.getRequestBody());
        String name = body.path("name").asText();

        String leaderId = body.path("leaderId").asText(null);

        if (name == null || name.isBlank()) {
            WebUtils.sendJson(exchange, 400, WebUtils.errorJson("名称不能为空"), corsOrigin);
            return;
        }
        if (leaderId == null || leaderId.isBlank()) {
            WebUtils.sendJson(exchange, 400, WebUtils.errorJson("队长不能为空"), corsOrigin);
            return;
        }
        // 验证队长是否为有效的 agent
        if (!multiAgentService.getAgentRegistry().exists(leaderId)) {
            WebUtils.sendJson(exchange, 400, WebUtils.errorJson("指定的队长不存在"), corsOrigin);
            return;
        }

        String id = "team-" + name.toLowerCase()
                .replaceAll("[^a-z0-9\\u4e00-\\u9fff]+", "-")
                .replaceAll("-+", "-")
                .replaceAll("^-|-$", "");
        if (teamRegistry.exists(id)) {
            id = id + "-" + java.util.UUID.randomUUID().toString().substring(0, 6);
        }

        TeamDefinition team = TeamDefinition.builder(id, name)
                .description(body.path("description").asText(null))
                .leaderId(leaderId)
                .build();

        // 成员
        if (body.has("memberIds") && body.get("memberIds").isArray()) {
            body.get("memberIds").forEach(m -> team.addMember(m.asText()));
        }
        // 队长强制加入成员列表（前端可能选队长但漏勾成员）
        if (!team.hasMember(leaderId)) {
            team.addMember(leaderId);
        }

        teamRegistry.create(team);
        WebUtils.sendJson(exchange, 201, teamToJson(team), corsOrigin);
    }

    private void handleUpdate(HttpExchange exchange, String teamId, String corsOrigin) throws IOException {
        TeamDefinition existing = teamRegistry.get(teamId);
        if (existing == null) {
            WebUtils.sendJson(exchange, 404, WebUtils.errorJson("团队不存在"), corsOrigin);
            return;
        }

        // 保存旧状态用于变更检测
        List<String> oldMemberIds = existing.getMemberIds() != null
                ? new ArrayList<>(existing.getMemberIds()) : new ArrayList<>();
        String oldLeaderId = existing.getLeaderId();

        JsonNode body = WebUtils.MAPPER.readTree(exchange.getRequestBody());
        if (body.has("name")) existing.setName(body.path("name").asText());
        if (body.has("description")) existing.setDescription(body.path("description").asText(null));
        if (body.has("leaderId")) existing.setLeaderId(body.path("leaderId").asText(null));
        if (body.has("memberIds") && body.get("memberIds").isArray()) {
            List<String> members = new ArrayList<>();
            body.get("memberIds").forEach(m -> members.add(m.asText()));
            existing.setMemberIds(members);
        }
        // 队长强制加入成员列表
        String updLeaderId = existing.getLeaderId();
        if (updLeaderId != null && !updLeaderId.isBlank() && !existing.hasMember(updLeaderId)) {
            existing.addMember(updLeaderId);
        }

        teamRegistry.update(existing);

        // 检测成员变更，发送系统消息
        List<String> newMemberIds = existing.getMemberIds();
        String newLeaderId = existing.getLeaderId();

        // 新加入的成员
        for (String mid : newMemberIds) {
            if (!oldMemberIds.contains(mid)) {
                String name = getAgentName(mid);
                multiAgentService.recordSystemMessage(teamId, "🙋 " + name + " 加入群聊");
            }
        }
        // 退出的成员
        for (String mid : oldMemberIds) {
            if (!newMemberIds.contains(mid)) {
                String name = getAgentName(mid);
                multiAgentService.recordSystemMessage(teamId, "👋 " + name + " 退出群聊");
            }
        }
        // 队长变更
        if (newLeaderId != null && !newLeaderId.equals(oldLeaderId)) {
            String name = getAgentName(newLeaderId);
            multiAgentService.recordSystemMessage(teamId, "👑 " + name + " 已成为新的团队长");
        }

        WebUtils.sendJson(exchange, 200, teamToJson(existing), corsOrigin);
    }

    private void handleDelete(HttpExchange exchange, String teamId, String corsOrigin) throws IOException {
        if (!teamRegistry.exists(teamId)) {
            WebUtils.sendJson(exchange, 404, WebUtils.errorJson("团队不存在"), corsOrigin);
            return;
        }
        multiAgentService.clearTeamHistory(teamId);
        teamRegistry.delete(teamId);
        WebUtils.sendJson(exchange, 200, WebUtils.successJson("团队已删除"), corsOrigin);
    }

    /**
     * 手动触发团队所有成员的上下文压缩。
     */
    /**
     * 获取团队任务看板。
     */
    /**
     * 检查任务看板是否有变更（前端轮询用）。
     * 请求：GET /api/teams/{id}/tasks/since?ts=<timestamp>
     * 返回：{ changed: true/false, lastUpdate: timestamp }
     */
    private void handleTasksSince(HttpExchange exchange, String teamId, String corsOrigin) throws IOException {
        String query = exchange.getRequestURI().getQuery();
        long clientTs = 0;
        if (query != null) {
            for (String param : query.split("&")) {
                String[] kv = param.split("=", 2);
                if (kv.length == 2 && "ts".equals(kv[0])) {
                    try { clientTs = Long.parseLong(kv[1]); } catch (NumberFormatException ignored) { }
                }
            }
        }
        long serverTs = multiAgentService.getLastTaskUpdateTime(teamId);
        ObjectNode resp = WebUtils.MAPPER.createObjectNode();
        resp.put("changed", serverTs > clientTs);
        resp.put("lastUpdate", serverTs);
        WebUtils.sendJson(exchange, 200, resp, corsOrigin);
    }

    private void handleGetTasks(HttpExchange exchange, String teamId, String corsOrigin) throws IOException {
        com.zl.ai.gladosclaw.multiagent.TaskBoard tb = multiAgentService.loadTaskBoard(teamId);
        ArrayNode arr = WebUtils.MAPPER.createArrayNode();
        for (com.zl.ai.gladosclaw.multiagent.TaskBoard.Task t : tb.tasks) {
            ObjectNode tn = WebUtils.MAPPER.createObjectNode();
            tn.put("id", t.id);
            tn.put("title", t.title);
            tn.put("status", t.status.name());
            tn.put("assignedTo", t.assignedTo);
            tn.put("assignedName", t.assignedName);
            tn.put("waitingFor", t.waitingFor);
            tn.put("waitingName", t.waitingName);
            tn.put("createdBy", t.createdBy);
            tn.put("createdAt", t.createdAt);
            tn.put("lastActivityAt", t.lastActivityAt);
            arr.add(tn);
        }
        ObjectNode resp = WebUtils.MAPPER.createObjectNode();
        resp.set("tasks", arr);
        WebUtils.sendJson(exchange, 200, resp, corsOrigin);
    }

    /**
     * 任务操作：取消 / 重新执行 / 立即开始
     */
    private void handleTaskAction(HttpExchange exchange, String teamId, String taskId,
                                   String corsOrigin) throws IOException {
        JsonNode body = WebUtils.MAPPER.readTree(exchange.getRequestBody());
        String action = body.path("action").asText();
        var tb = multiAgentService.loadTaskBoard(teamId);
        boolean ok = false;
        String msg = "";

        switch (action) {
            case "cancel" -> {
                ok = tb.markCancelled(taskId);
                msg = ok ? "任务已取消" : "取消失败";
            }
            case "done" -> {
                ok = tb.markDone(taskId);
                msg = ok ? "任务已标记为完成" : "标记失败";
            }
            case "block" -> {
                for (var t : tb.tasks) {
                    if (t.id.equals(taskId) && t.status == com.zl.ai.gladosclaw.multiagent.TaskBoard.Status.IN_PROGRESS) {
                        t.status = com.zl.ai.gladosclaw.multiagent.TaskBoard.Status.BLOCKED;
                        t.lastActivityAt = System.currentTimeMillis();
                        ok = true;
                        break;
                    }
                }
                msg = ok ? "任务已标记为阻塞" : "只能阻塞进行中的任务";
            }
            case "redo" -> {
                // 重新激活：回复到 PENDING 状态
                for (var t : tb.tasks) {
                    if (t.id.equals(taskId) && (t.status == com.zl.ai.gladosclaw.multiagent.TaskBoard.Status.DONE
                            || t.status == com.zl.ai.gladosclaw.multiagent.TaskBoard.Status.CANCELLED)) {
                        t.status = com.zl.ai.gladosclaw.multiagent.TaskBoard.Status.PENDING;
                        t.lastActivityAt = System.currentTimeMillis();
                        ok = true;
                        break;
                    }
                }
                msg = ok ? "任务已重新激活" : "只能对已完成或已取消的任务执行重新执行";
            }
            case "start" -> {
                // 立即执行：发送消息给指定 agent（PENDING 或 BLOCKED 可启动）
                for (var t : tb.tasks) {
                    if (t.id.equals(taskId) && (t.status == com.zl.ai.gladosclaw.multiagent.TaskBoard.Status.PENDING
                            || t.status == com.zl.ai.gladosclaw.multiagent.TaskBoard.Status.BLOCKED)) {
                        t.status = com.zl.ai.gladosclaw.multiagent.TaskBoard.Status.IN_PROGRESS;
                        t.lastActivityAt = System.currentTimeMillis();
                        ok = true;
                        // 向目标 agent 发送消息（设置团队上下文，确保回复记录到正确团队）
                        if (t.assignedTo != null) {
                            multiAgentService.setThreadTeamId(teamId);
                            try {
                                multiAgentService.sendMessageToAgent("user", t.assignedTo,
                                        "[群聊 · 手动触发] 用户要求立即执行任务：" + t.title);
                            } finally {
                                multiAgentService.clearThreadTeamId();
                            }
                        }
                        break;
                    }
                }
                msg = ok ? "任务已启动，已通知 " + (tb.tasks.stream().filter(tt -> tt.id.equals(taskId)).findFirst().map(tt -> tt.assignedName).orElse("")) : "只能启动等待中的任务";
            }
            default -> {
                WebUtils.sendJson(exchange, 400, WebUtils.errorJson("未知操作: " + action), corsOrigin);
                return;
            }
        }
        if (ok) {
            multiAgentService.saveTaskBoard(teamId, tb);
            // "done" 操作时更新 agent 绩效
            if ("done".equals(action) || "redo".equals(action)) {
                multiAgentService.recordPerformanceEvent(teamId,
                        tb.tasks.stream().filter(tt -> tt.id.equals(taskId)).findFirst()
                                .map(tt -> tt.assignedTo).orElse(null),
                        "done".equals(action) ? "taskDone" : null);
            }
            // 手动操作改变任务状态后检查是否一轮全部完成（触发队长汇报门禁）
            multiAgentService.notifyTaskBoardChanged(teamId);
        }
        WebUtils.sendJson(exchange, ok ? 200 : 400,
                WebUtils.successJson(msg), corsOrigin);
    }

    private void handleCompressTeam(HttpExchange exchange, String teamId, String corsOrigin) throws IOException {
        TeamDefinition team = teamRegistry.get(teamId);
        if (team == null) {
            WebUtils.sendJson(exchange, 404, WebUtils.errorJson("团队不存在"), corsOrigin);
            return;
        }
        multiAgentService.compressTeamSessions(teamId);
        WebUtils.sendJson(exchange, 200, WebUtils.successJson("压缩任务已触发"), corsOrigin);
    }

    private void handleBroadcast(HttpExchange exchange, String teamId, String corsOrigin) throws IOException {
        if (!teamRegistry.exists(teamId)) {
            WebUtils.sendJson(exchange, 404, WebUtils.errorJson("团队不存在"), corsOrigin);
            return;
        }

        JsonNode body = WebUtils.MAPPER.readTree(exchange.getRequestBody());
        String message = body.path("message").asText();
        if (message == null || message.isBlank()) {
            WebUtils.sendJson(exchange, 400, WebUtils.errorJson("消息内容不能为空"), corsOrigin);
            return;
        }

        // 解析图片路径列表（相对路径，如 uploads/xxx.jpg）
        java.util.List<String> images = null;
        JsonNode imagesNode = body.path("images");
        if (imagesNode.isArray()) {
            images = new java.util.ArrayList<>();
            for (JsonNode img : imagesNode) {
                String p = img.asText();
                if (p != null && !p.isBlank()) images.add(p);
            }
        }

        // 可选：任务入口自动选型路由（默认关闭）。命中则结果回写群聊，不再广播给团队。
        if (tryAutoRouteHarness(teamId, message)) {
            ObjectNode response = WebUtils.MAPPER.createObjectNode();
            response.put("success", true);
            response.put("message", "已由 Harness 路由处理");
            WebUtils.sendJson(exchange, 200, response, corsOrigin);
            return;
        }

        if (images != null && !images.isEmpty()) {
            multiAgentService.broadcastToTeam("web", teamId, message, images);
        } else {
            multiAgentService.broadcastToTeam("web", teamId, message);
        }
        ObjectNode response = WebUtils.MAPPER.createObjectNode();
        response.put("success", true);
        response.put("message", "广播已发送");
        WebUtils.sendJson(exchange, 200, response, corsOrigin);
    }

    /**
     * 任务入口自动选型路由：对用户任务经 Selector 分类，非多智能体架构且置信度达标时
     * 用对应 harness 直接执行并回写群聊；否则返回 false 走现有团队流程。
     *
     * <p>执行采用<b>异步提交</b>：broadcast HTTP 请求立即返回，harness 在后台线程执行，
     * 完成后由回调线程把结果写回群聊。这样用户输入框不会被长时间阻塞，体验保持流畅。
     */
    private boolean tryAutoRouteHarness(String teamId, String message) {
        var hs = this.harnessService;
        var settings = config.getAgent().getHarness();
        if (hs == null || settings == null || !settings.isEnabled() || !settings.isAutoRouteEnabled()) {
            return false;
        }
        try {
            var rec = hs.select(message);
            com.zl.ai.gladosclaw.harness.ArchitectureType type = rec.getType();
            if (settings.getDefaultArchitecture() != null && !settings.getDefaultArchitecture().isBlank()) {
                type = com.zl.ai.gladosclaw.harness.ArchitectureType.valueOf(
                        settings.getDefaultArchitecture().toUpperCase());
            }
            // MULTI_AGENT 或置信度不足 → 走现有团队流程
            if (type == com.zl.ai.gladosclaw.harness.ArchitectureType.MULTI_AGENT
                    || rec.getConfidence() < settings.getAutoRouteConfidenceThreshold()) {
                return false;
            }
            var ctx = new com.zl.ai.gladosclaw.harness.HarnessContext(message);
            ctx.getParameters().put("type", type.name());

            // lambda 捕获需要 effectively final
            final com.zl.ai.gladosclaw.harness.ArchitectureType finalType = type;

            // 先记录用户消息，让发言立即出现在群聊中（此前 auto-route 分支不会显示用户消息）
            multiAgentService.recordUserMessage(teamId, message);

            // 系统消息透明提示：协作模式自动切换，执行在后台进行（不影响交互）
            multiAgentService.recordSystemMessage(teamId,
                    "🔧 Agent 团队已自动切换为「" + finalType.name()
                            + "」模式，后台执行中，结果稍后由队长在群聊中汇报。");

            // 异步提交：请求立即返回，避免阻塞群聊输入
            final com.zl.ai.gladosclaw.harness.HarnessExecution exec = hs.submit(ctx);
            Thread callback = new Thread(() -> {
                try {
                    // 最多等待 30 分钟；等待期间不占用任何 HTTP 请求线程
                    var result = exec.await(30 * 60 * 1000L);
                    if (result == null) {
                        multiAgentService.recordSystemMessage(teamId,
                                "⚠️ Harness(" + finalType.name() + ") 执行超时，未返回结果。");
                        return;
                    }
                    String outcome = result.getStatus() == com.zl.ai.gladosclaw.harness.HarnessStatus.COMPLETED
                            ? (result.getOutput() != null && !result.getOutput().isBlank() ? result.getOutput() : "(无输出)")
                            : "失败：" + (result.getError() != null ? result.getError() : "未知错误");

                    // 结果交给真实 Agent（队长）以正常气泡汇报，闲忙状态等与 MULTI_AGENT 保持一致
                    var team = teamRegistry.get(teamId);
                    String leaderId = team != null ? team.getLeaderId() : null;
                    if (leaderId != null && !leaderId.isBlank()) {
                        multiAgentService.setThreadTeamId(teamId);
                        try {
                            multiAgentService.sendMessageToAgent("system", leaderId,
                                    "[Harness 执行结果] 本轮任务已自动切换协作模式执行完成。请将以下执行结果作为你的群聊回复，向用户汇报（可直接引用内容）：\n\n" + outcome);
                        } finally {
                            multiAgentService.clearThreadTeamId();
                        }
                    } else {
                        // 无队长兜底：以系统消息展示结果
                        multiAgentService.recordSystemMessage(teamId,
                                "Harness(" + finalType.name() + ") 执行结果：\n" + outcome);
                    }
                    logger.info("Harness auto-route completed", Map.of(
                            "teamId", teamId, "type", finalType.name(), "status", result.getStatus().name()));
                } catch (Exception ex) {
                    logger.warn("Harness auto-route callback failed", Map.of(
                            "teamId", teamId, "type", finalType.name(), "error", ex.getMessage()));
                }
            }, "harness-auto-route-callback");
            callback.setDaemon(true);
            callback.start();

            logger.info("Harness auto-route submitted async", Map.of(
                    "teamId", teamId, "type", finalType.name(), "confidence", rec.getConfidence()));
            return true;
        } catch (Exception e) {
            logger.warn("Harness auto-route failed, falling back to team", Map.of(
                    "teamId", teamId, "error", e.getMessage()));
            return false;
        }
    }

    /**
     * 列出某成员的所有私聊对象。
     */
    private void handleMemberChats(HttpExchange exchange, String teamId, String agentId,
                                    String corsOrigin) throws IOException {
        List<String> partners = multiAgentService.getPrivateChatPartners(teamId, agentId);
        ArrayNode arr = WebUtils.MAPPER.createArrayNode();
        for (String partnerId : partners) {
            ObjectNode pn = WebUtils.MAPPER.createObjectNode();
            pn.put("agentId", partnerId);
            AgentDefinition def = multiAgentService.getAgentRegistry().get(partnerId);
            pn.put("agentName", def != null ? def.getName() : partnerId);
            arr.add(pn);
        }
        ObjectNode resp = WebUtils.MAPPER.createObjectNode();
        resp.set("partners", arr);
        WebUtils.sendJson(exchange, 200, resp, corsOrigin);
    }

    /**
     * 获取两个成员之间的私聊消息。
     */
    private void handleMemberChatDetail(HttpExchange exchange, String teamId,
                                         String agentId, String otherId,
                                         String corsOrigin) throws IOException {
        List<MultiAgentService.TeamMessage> msgs =
                multiAgentService.getPrivateMessages(teamId, agentId, otherId);
        ArrayNode arr = WebUtils.MAPPER.createArrayNode();
        for (MultiAgentService.TeamMessage tm : msgs) {
            ObjectNode mn = WebUtils.MAPPER.createObjectNode();
            mn.put("agentId", tm.agentId);
            mn.put("agentName", tm.agentName);
            mn.put("content", tm.content);
            mn.put("timestamp", tm.timestamp);
            arr.add(mn);
        }
        ObjectNode resp = WebUtils.MAPPER.createObjectNode();
        resp.set("messages", arr);
        WebUtils.sendJson(exchange, 200, resp, corsOrigin);
    }

    private void handleAddMember(HttpExchange exchange, String teamId, String agentId, String corsOrigin)
            throws IOException {
        TeamDefinition team = teamRegistry.get(teamId);
        if (team == null) {
            WebUtils.sendJson(exchange, 404, WebUtils.errorJson("团队不存在"), corsOrigin);
            return;
        }
        if (agentId == null || agentId.isBlank()) {
            WebUtils.sendJson(exchange, 400, WebUtils.errorJson("智能体 ID 不能为空"), corsOrigin);
            return;
        }

        team.addMember(agentId);
        teamRegistry.update(team);
        WebUtils.sendJson(exchange, 200, WebUtils.successJson("成员已添加"), corsOrigin);
    }

    private void handleRemoveMember(HttpExchange exchange, String teamId, String agentId, String corsOrigin)
            throws IOException {
        TeamDefinition team = teamRegistry.get(teamId);
        if (team == null) {
            WebUtils.sendJson(exchange, 404, WebUtils.errorJson("团队不存在"), corsOrigin);
            return;
        }

        // 踢出团队时中止该 agent 正在执行的任务
        multiAgentService.abortAgent(agentId);

        team.removeMember(agentId);
        teamRegistry.update(team);

        // 清理被移除成员在团队记忆中的画像，避免记忆残留
        multiAgentService.removeMemberFromTeamMemory(teamId, agentId);

        WebUtils.sendJson(exchange, 200, WebUtils.successJson("成员已移除"), corsOrigin);
    }

    /**
     * 获取团队成员的通信状态（消息队列和协作记录）。
     */
    private void handleTeamChat(HttpExchange exchange, String teamId, String corsOrigin) throws IOException {
        TeamDefinition team = teamRegistry.get(teamId);
        if (team == null) {
            WebUtils.sendJson(exchange, 404, WebUtils.errorJson("团队不存在"), corsOrigin);
            return;
        }

        List<AgentDefinition> members = teamRegistry.getMembers(teamId);
        ObjectNode response = WebUtils.MAPPER.createObjectNode();
        response.put("teamId", teamId);
        response.put("teamName", team.getName());

        ArrayNode membersArr = WebUtils.MAPPER.createArrayNode();
        for (AgentDefinition member : members) {
            ObjectNode mn = WebUtils.MAPPER.createObjectNode();
            mn.put("id", member.getId());
            mn.put("name", member.getName());
            mn.put("isLeader", team.isLeader(member.getId()));
            mn.put("status", member.getStatus() != null ? member.getStatus() : "idle");
            mn.put("model", member.getModel() != null ? member.getModel() : "");
            mn.put("provider", member.getProvider() != null ? member.getProvider() : "");
            mn.put("configValid", member.isConfigValid());
            mn.put("teamScore", multiAgentService.loadAgentScores().getTeamScore(member.getId(), teamId));

            // 消息队列
            List<AgentMessageQueue.QueuedMessage> pending = multiAgentService.getPendingMessages(member.getId());
            mn.put("pendingCount", pending.size());
            ArrayNode msgs = WebUtils.MAPPER.createArrayNode();
            for (AgentMessageQueue.QueuedMessage msg : pending) {
                ObjectNode msgNode = WebUtils.MAPPER.createObjectNode();
                msgNode.put("messageId", msg.getMessageId());
                msgNode.put("from", msg.getSenderAgentId() != null ? msg.getSenderAgentId() : "system");
                msgNode.put("content", msg.getContent());
                msgNode.put("timestamp", msg.getTimestamp());
                msgs.add(msgNode);
            }
            mn.set("pendingMessages", msgs);

            membersArr.add(mn);
        }
        response.set("members", membersArr);

        // 团队消息历史
        List<com.zl.ai.gladosclaw.multiagent.MultiAgentService.TeamMessage> history =
                multiAgentService.getTeamHistory(teamId);
        ArrayNode historyArr = WebUtils.MAPPER.createArrayNode();
        for (com.zl.ai.gladosclaw.multiagent.MultiAgentService.TeamMessage tm : history) {
            ObjectNode hm = WebUtils.MAPPER.createObjectNode();
            hm.put("agentId", tm.agentId);
            hm.put("agentName", tm.agentName);
            hm.put("content", tm.content);
            hm.put("timestamp", tm.timestamp);
            hm.put("direction", tm.direction);
            if (tm.images != null && !tm.images.isEmpty()) {
                hm.set("images", WebUtils.MAPPER.valueToTree(tm.images));
            }
            historyArr.add(hm);
        }
        response.set("history", historyArr);

        WebUtils.sendJson(exchange, 200, response, corsOrigin);
    }

    private ObjectNode teamToJson(TeamDefinition team) {
        ObjectNode node = WebUtils.MAPPER.createObjectNode();
        node.put("id", team.getId());
        node.put("name", team.getName());
        node.put("description", team.getDescription() != null ? team.getDescription() : "");
        node.put("leaderId", team.getLeaderId() != null ? team.getLeaderId() : "");
        node.put("memberCount", team.getMemberCount());
        node.put("createdAt", team.getCreatedAt());
        node.put("updatedAt", team.getUpdatedAt());

        ArrayNode membersArr = WebUtils.MAPPER.createArrayNode();
        if (team.getMemberIds() != null) {
            team.getMemberIds().forEach(membersArr::add);
        }
        node.set("memberIds", membersArr);

        // 计算待处理消息总数
        int totalPending = 0;
        List<AgentDefinition> members = teamRegistry.getMembers(team.getId());
        for (AgentDefinition member : members) {
            totalPending += multiAgentService.getPendingMessageCount(member.getId());
        }
        node.put("_pendingCount", totalPending);

        // 附加上下文信息：成员详情（含状态和队列深度）
        ArrayNode membersDetail = WebUtils.MAPPER.createArrayNode();
        for (AgentDefinition member : members) {
            ObjectNode mn = WebUtils.MAPPER.createObjectNode();
            mn.put("id", member.getId());
            mn.put("name", member.getName());
            mn.put("isLeader", team.isLeader(member.getId()));
            mn.put("status", member.getStatus() != null ? member.getStatus() : "idle");
            mn.put("queueSize", multiAgentService.getPendingMessageCount(member.getId()));
            mn.put("teamScore", multiAgentService.loadAgentScores().getTeamScore(member.getId(), team.getId()));
            membersDetail.add(mn);
        }
        node.set("members", membersDetail);

        return node;
    }

    // ---- 评分 / 选举 ----

    private void handleUserRating(HttpExchange exchange, String teamId, String corsOrigin) throws IOException {
        JsonNode body = WebUtils.MAPPER.readTree(exchange.getRequestBody());
        double teamScore = body.path("teamScore").asDouble(0);
        double captainScore = body.path("captainScore").asDouble(0);
        String feedback = body.path("feedback").asText("");
        multiAgentService.submitUserRating(teamId, teamScore, captainScore, feedback);
        WebUtils.sendJson(exchange, 200, WebUtils.successJson("评分已提交"), corsOrigin);
    }

    private void handleElectConfirm(HttpExchange exchange, String teamId, String corsOrigin) throws IOException {
        multiAgentService.confirmElection(teamId);
        WebUtils.sendJson(exchange, 200, WebUtils.successJson("队长已更换"), corsOrigin);
    }

    private void handleElectReject(HttpExchange exchange, String teamId, String corsOrigin) throws IOException {
        multiAgentService.rejectElection(teamId);
        WebUtils.sendJson(exchange, 200, WebUtils.successJson("已否决更换"), corsOrigin);
    }

    private void handleElectStatus(HttpExchange exchange, String teamId, String corsOrigin) throws IOException {
        ObjectNode resp = WebUtils.MAPPER.createObjectNode();
        resp.put("inProgress", multiAgentService.isElectionInProgress(teamId));
        if (multiAgentService.isElectionInProgress(teamId)) {
            var results = multiAgentService.getElectionResults(teamId);
            ObjectNode rn = WebUtils.MAPPER.createObjectNode();
            for (var e : results.entrySet()) rn.put(e.getKey(), e.getValue());
            resp.set("results", rn);
        }
        WebUtils.sendJson(exchange, 200, resp, corsOrigin);
    }

    private String extractId(String path, String prefix) {
        String id = path.substring(prefix.length() + 1);
        return URLDecoder.decode(id, StandardCharsets.UTF_8);
    }

    private String getAgentName(String agentId) {
        if (agentId == null) return "未知";
        AgentDefinition def = multiAgentService.getAgentRegistry().get(agentId);
        return def != null ? def.getName() : agentId;
    }
}
