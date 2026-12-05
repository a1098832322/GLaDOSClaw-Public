package com.zl.ai.gladosclaw.web.handler;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;
import com.zl.ai.gladosclaw.config.Config;
import com.zl.ai.gladosclaw.agent.ReasoningSelection;
import com.zl.ai.gladosclaw.agent.SecuritySelection;
import com.zl.ai.gladosclaw.logger.GladosClawLogger;
import com.zl.ai.gladosclaw.multiagent.AgentDefinition;
import com.zl.ai.gladosclaw.multiagent.AgentMessageQueue;
import com.zl.ai.gladosclaw.multiagent.MultiAgentService;
import com.zl.ai.gladosclaw.multiagent.TeamDefinition;
import com.zl.ai.gladosclaw.multiagent.TeamRegistry;
import com.zl.ai.gladosclaw.multiagent.TeamConcurrencyManager;
import com.zl.ai.gladosclaw.multiagent.EngineeringPlan;
import com.zl.ai.gladosclaw.multiagent.EngineeringPlanStore;
import com.zl.ai.gladosclaw.harness.ArchitectureType;
import com.zl.ai.gladosclaw.security.AuditLog;
import com.zl.ai.gladosclaw.security.OperatorAuthorization;
import com.zl.ai.gladosclaw.security.OperatorScopes;
import com.zl.ai.gladosclaw.security.SecurityApprovalService;
import com.zl.ai.gladosclaw.web.SecurityMiddleware;
import com.zl.ai.gladosclaw.web.AttachmentPolicy;
import com.zl.ai.gladosclaw.web.WebUtils;
import com.zl.ai.gladosclaw.tools.SubagentManager;
import lombok.Setter;

import java.io.IOException;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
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
    @Setter
    private volatile com.zl.ai.gladosclaw.harness.HarnessService harnessService;
    private final EngineeringPlanStore planStore;
    @Setter
    private volatile SubagentManager subagentManager;

    public TeamHandler(Config config, SecurityMiddleware security,
                      TeamRegistry teamRegistry, MultiAgentService multiAgentService) {
        this.config = config;
        this.security = security;
        this.teamRegistry = teamRegistry;
        this.multiAgentService = multiAgentService;
        this.planStore = new EngineeringPlanStore(teamRegistry.getTeamsDir());
    }

    public void handle(HttpExchange exchange) throws IOException {
        if (!security.preCheck(exchange)) return;

        String path = exchange.getRequestURI().getPath();
        String method = exchange.getRequestMethod();
        String corsOrigin = config.getGateway().getCorsOrigin();

        try {
            if (!authorizeTeamRequest(exchange, path, method, corsOrigin)) return;
            // GET /api/teams
            if (WebUtils.API_TEAMS.equals(path) && WebUtils.HTTP_METHOD_GET.equals(method)) {
                handleList(exchange, corsOrigin);

            // POST /api/teams
            } else if (WebUtils.API_TEAMS.equals(path) && WebUtils.HTTP_METHOD_POST.equals(method)) {
                handleCreate(exchange, corsOrigin);

            // GET /api/teams/{id}/run
            } else if (path.endsWith("/run") && WebUtils.HTTP_METHOD_GET.equals(method)) {
                String teamId = extractId(path.replace("/run", ""), WebUtils.API_TEAMS);
                handleTeamRunState(exchange, teamId, corsOrigin);

            // POST /api/teams/{id}/run/{pause|resume|cancel}
            } else if (path.contains("/run/") && WebUtils.HTTP_METHOD_POST.equals(method)) {
                String base = path.substring(0, path.indexOf("/run/"));
                String teamId = extractId(base, WebUtils.API_TEAMS);
                String action = path.substring(path.indexOf("/run/") + 5);
                handleTeamRunAction(exchange, teamId, action, corsOrigin);

            // Versioned engineering workflow. Plan mutations are separate from chat.
            } else if (path.endsWith("/plan") && (WebUtils.HTTP_METHOD_GET.equals(method)
                    || WebUtils.HTTP_METHOD_PUT.equals(method))) {
                String teamId = extractId(path.replace("/plan", ""), WebUtils.API_TEAMS);
                if (WebUtils.HTTP_METHOD_GET.equals(method)) handleGetPlan(exchange, teamId, corsOrigin);
                else handleSavePlan(exchange, teamId, corsOrigin);
            } else if (path.endsWith("/plan/validate") && WebUtils.HTTP_METHOD_POST.equals(method)) {
                String teamId = extractId(path.replace("/plan/validate", ""), WebUtils.API_TEAMS);
                handlePlanValidate(exchange, teamId, corsOrigin);
            } else if (path.endsWith("/plan/approve") && WebUtils.HTTP_METHOD_POST.equals(method)) {
                String teamId = extractId(path.replace("/plan/approve", ""), WebUtils.API_TEAMS);
                handlePlanApproval(exchange, teamId, corsOrigin);
            } else if (path.endsWith("/plan/stage") && WebUtils.HTTP_METHOD_POST.equals(method)) {
                String teamId = extractId(path.replace("/plan/stage", ""), WebUtils.API_TEAMS);
                handlePlanStage(exchange, teamId, corsOrigin);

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

            // POST /api/teams/{id}/subagents: the only team-owned temporary-agent entry point
            } else if (path.endsWith("/subagents") && WebUtils.HTTP_METHOD_POST.equals(method)) {
                String teamId = extractId(path.replace("/subagents", ""), WebUtils.API_TEAMS);
                handleTeamSubagent(exchange, teamId, corsOrigin);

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
                String agentId = extractMemberId(memberPath.substring(memberPath.indexOf("/member/") + 8));
                handleMemberChats(exchange, teamId, agentId, corsOrigin);

            // GET /api/teams/{id}/member/{agentId}/chat/{otherId}
            } else if (path.contains("/member/") && path.contains("/chat/") && WebUtils.HTTP_METHOD_GET.equals(method)) {
                String base3 = path.substring(0, path.indexOf("/member/"));
                String teamId3 = extractId(base3, WebUtils.API_TEAMS);
                String rest3 = path.substring(path.indexOf("/member/") + 8);
                String agentId3 = extractMemberId(rest3.substring(0, rest3.indexOf("/chat/")));
                String otherId = extractMemberId(rest3.substring(rest3.indexOf("/chat/") + 6));
                handleMemberChatDetail(exchange, teamId3, agentId3, otherId, corsOrigin);

            // POST /api/teams/{id}/member/{agentId}
            } else if (path.contains("/member/") && WebUtils.HTTP_METHOD_POST.equals(method)) {
                String basePath = path.substring(0, path.indexOf("/member/"));
                String teamId = extractId(basePath, WebUtils.API_TEAMS);
                String agentId = extractMemberId(path.substring(path.indexOf("/member/") + 8));
                handleAddMember(exchange, teamId, agentId, corsOrigin);

            // DELETE /api/teams/{id}/member/{agentId}
            } else if (path.contains("/member/") &&
                    (WebUtils.HTTP_METHOD_DELETE.equals(method) || "DELETE".equalsIgnoreCase(method))) {
                String basePath = path.substring(0, path.indexOf("/member/"));
                String teamId = extractId(basePath, WebUtils.API_TEAMS);
                String agentId = extractMemberId(path.substring(path.indexOf("/member/") + 8));
                handleRemoveMember(exchange, teamId, agentId, corsOrigin);

            } else {
                WebUtils.sendJson(exchange, 404, WebUtils.errorJson("未找到"), corsOrigin);
            }
        } catch (IllegalArgumentException e) {
            // 非法标识符（含路径遍历序列）：明确返回 400，而不是 500 内部错误
            WebUtils.sendJson(exchange, 400, WebUtils.errorJson(e.getMessage() != null ? e.getMessage() : "非法标识符"), corsOrigin);
        } catch (WebUtils.RequestBodyTooLargeException e) {
            WebUtils.sendPayloadTooLarge(exchange, corsOrigin);
        } catch (Exception e) {
            logger.error("Team API error", Map.of("error", e.getMessage()));
            WebUtils.sendJson(exchange, 500, WebUtils.internalErrorJson(), corsOrigin);
        }
    }

    private void handleList(HttpExchange exchange, String corsOrigin) throws IOException {
        List<TeamDefinition> teams = teamRegistry.listAll();
        ArrayNode arr = WebUtils.MAPPER.createArrayNode();
        String username = security.currentUsername(exchange);
        for (TeamDefinition team : teams) {
            if (canAccessTeam(team, username)) arr.add(teamToJson(team));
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
        // 限定读取请求体（P1-03），避免超大 Body 导致内存放大
        JsonNode body = WebUtils.MAPPER.readTree(WebUtils.readRequestBodyLimited(exchange));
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
        // 队长和成员 ID 必须可安全用于注册表/持久化路径。
        if (!WebUtils.isValidIdentifier(leaderId)
                || !multiAgentService.getAgentRegistry().exists(leaderId)) {
            WebUtils.sendJson(exchange, 400, WebUtils.errorJson("指定的队长不存在"), corsOrigin);
            return;
        }
        String username = security.currentUsername(exchange);
        if (!OperatorAuthorization.canUseAgent(config, username, leaderId)) {
            WebUtils.sendJson(exchange, 403, WebUtils.errorJson("无权使用指定的队长 Agent"), corsOrigin);
            return;
        }

        String id = "team-" + name.toLowerCase()
                .replaceAll("[^a-z0-9\\u4e00-\\u9fff]+", "-")
                .replaceAll("-+", "-")
                .replaceAll("^-|-$", "");
        if (teamRegistry.exists(id)) {
            id = id + "-" + java.util.UUID.randomUUID().toString().substring(0, 6);
        }

        final String harnessMode;
        final java.util.Map<String, Integer> concurrencyLimits;
        final java.util.Map<String, Integer> rpmLimits;
        final int microkernelWorkerPoolSize;
        final long microkernelBudgetTokens;
        try {
            harnessMode = parseHarnessMode(body.path("harnessMode").asText("FOLLOW_SYSTEM"));
            concurrencyLimits = parseConcurrencyLimits(body.get("modelConcurrencyLimits"));
            rpmLimits = parseConcurrencyLimits(body.get("modelRpmLimits"), "modelRpmLimits");
            microkernelWorkerPoolSize = parseNonNegativeInt(body.get("microkernelWorkerPoolSize"),
                    "microkernelWorkerPoolSize");
            microkernelBudgetTokens = parseNonNegativeLong(body.get("microkernelBudgetTokens"),
                    "microkernelBudgetTokens");
        } catch (IllegalArgumentException e) {
            WebUtils.sendJson(exchange, 400, WebUtils.errorJson(e.getMessage()), corsOrigin);
            return;
        }
        TeamDefinition team = TeamDefinition.builder(id, name)
                .description(body.path("description").asText(null))
                .leaderId(leaderId)
                .harnessMode(harnessMode)
                .build();
        team.setModelConcurrencyLimits(concurrencyLimits);
        team.setModelRpmLimits(rpmLimits);
        team.setMicrokernelWorkerPoolSize(microkernelWorkerPoolSize);
        team.setMicrokernelBudgetTokens(microkernelBudgetTokens);

        // 成员
        if (body.has("memberIds") && body.get("memberIds").isArray()) {
            for (JsonNode member : body.get("memberIds")) {
                String memberId = member.asText();
                if (!WebUtils.isValidIdentifier(memberId)
                        || !multiAgentService.getAgentRegistry().exists(memberId)) {
                    WebUtils.sendJson(exchange, 400, WebUtils.errorJson("成员 ID 非法或不存在"), corsOrigin);
                    return;
                }
                team.addMember(memberId);
            }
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

        JsonNode body = WebUtils.MAPPER.readTree(WebUtils.readRequestBodyLimited(exchange));
        if (body.has("name")) existing.setName(body.path("name").asText());
        if (body.has("description")) existing.setDescription(body.path("description").asText(null));
        if (body.has("harnessMode")) {
            try {
                existing.setHarnessMode(parseHarnessMode(body.path("harnessMode").asText()));
            } catch (IllegalArgumentException e) {
                WebUtils.sendJson(exchange, 400, WebUtils.errorJson(e.getMessage()), corsOrigin);
                return;
            }
        }
        if (body.has("modelConcurrencyLimits")) {
            try {
                existing.setModelConcurrencyLimits(parseConcurrencyLimits(body.get("modelConcurrencyLimits")));
            } catch (IllegalArgumentException e) {
                WebUtils.sendJson(exchange, 400, WebUtils.errorJson(e.getMessage()), corsOrigin);
                return;
            }
        }
        if (body.has("modelRpmLimits")) {
            try {
                existing.setModelRpmLimits(parseConcurrencyLimits(body.get("modelRpmLimits"), "modelRpmLimits"));
            } catch (IllegalArgumentException e) {
                WebUtils.sendJson(exchange, 400, WebUtils.errorJson(e.getMessage()), corsOrigin);
                return;
            }
        }
        if (body.has("microkernelWorkerPoolSize")) {
            try {
                existing.setMicrokernelWorkerPoolSize(parseNonNegativeInt(
                        body.get("microkernelWorkerPoolSize"), "microkernelWorkerPoolSize"));
            } catch (IllegalArgumentException e) {
                WebUtils.sendJson(exchange, 400, WebUtils.errorJson(e.getMessage()), corsOrigin);
                return;
            }
        }
        if (body.has("microkernelBudgetTokens")) {
            try {
                existing.setMicrokernelBudgetTokens(parseNonNegativeLong(
                        body.get("microkernelBudgetTokens"), "microkernelBudgetTokens"));
            } catch (IllegalArgumentException e) {
                WebUtils.sendJson(exchange, 400, WebUtils.errorJson(e.getMessage()), corsOrigin);
                return;
            }
        }
        if (body.has("leaderId")) {
            String leaderId = body.path("leaderId").asText(null);
            if (leaderId != null && (!WebUtils.isValidIdentifier(leaderId)
                    || !multiAgentService.getAgentRegistry().exists(leaderId))) {
                WebUtils.sendJson(exchange, 400, WebUtils.errorJson("队长 ID 非法或不存在"), corsOrigin);
                return;
            }
            existing.setLeaderId(leaderId);
        }
        if (body.has("memberIds") && body.get("memberIds").isArray()) {
            List<String> members = new ArrayList<>();
            for (JsonNode member : body.get("memberIds")) {
                String memberId = member.asText();
                if (!WebUtils.isValidIdentifier(memberId)
                        || !multiAgentService.getAgentRegistry().exists(memberId)) {
                    WebUtils.sendJson(exchange, 400, WebUtils.errorJson("成员 ID 非法或不存在"), corsOrigin);
                    return;
                }
                members.add(memberId);
            }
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
     * Enforce human-operator scope and Agent-range isolation at the HTTP boundary.
     * Team definitions are shared runtime objects, so checking only the task owner
     * would allow a user to read another team's board when both use the same manager.
     */
    private boolean authorizeTeamRequest(HttpExchange exchange, String path, String method,
                                         String corsOrigin) throws IOException {
        String username = security.currentUsername(exchange);
        String scope = WebUtils.HTTP_METHOD_GET.equals(method) ? OperatorScopes.READ : OperatorScopes.WRITE;
        if (!OperatorAuthorization.hasScope(config, username, scope)) {
            AuditLog.denied("team.api", username, path, "missing " + scope);
            WebUtils.sendJson(exchange, 403, WebUtils.errorJson("无权访问团队接口"), corsOrigin);
            return false;
        }
        String teamId = extractTeamIdForAuthorization(path);
        if (teamId == null) return true;
        TeamDefinition team = teamRegistry.get(teamId);
        if (team == null || !canAccessTeam(team, username)) {
            AuditLog.denied("team.api", username, teamId, "TEAM_NOT_VISIBLE");
            WebUtils.sendJson(exchange, 404, WebUtils.errorJson("团队不存在"), corsOrigin);
            return false;
        }
        return true;
    }

    /** Package-private for the cross-user/cross-team authorization contract tests. */
    static boolean canAccessTeam(TeamDefinition team, String username, Config config) {
        if (team == null || !OperatorAuthorization.hasScope(config, username, OperatorScopes.READ)) return false;
        List<String> allowedAgents = OperatorAuthorization.allowedAgents(config, username);
        if (allowedAgents.isEmpty()) return true;
        return team.getMemberIds() != null && team.getMemberIds().stream().anyMatch(allowedAgents::contains);
    }

    private boolean canAccessTeam(TeamDefinition team, String username) {
        return canAccessTeam(team, username, config);
    }

    private static String extractTeamIdForAuthorization(String path) {
        String prefix = WebUtils.API_TEAMS + "/";
        if (path == null || !path.startsWith(prefix)) return null;
        String rest = path.substring(prefix.length());
        int slash = rest.indexOf('/');
        String raw = slash < 0 ? rest : rest.substring(0, slash);
        if (raw.isBlank()) return null;
        return URLDecoder.decode(raw, StandardCharsets.UTF_8);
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
        if (teamRegistry.get(teamId) == null) {
            WebUtils.sendJson(exchange, 404, WebUtils.errorJson("团队不存在"), corsOrigin);
            return;
        }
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
            tn.put("planVersion", t.planVersion);
            tn.set("dependsOn", WebUtils.MAPPER.valueToTree(t.dependsOn));
            tn.set("expectedArtifacts", WebUtils.MAPPER.valueToTree(t.expectedArtifacts));
            tn.set("acceptanceCriteria", WebUtils.MAPPER.valueToTree(t.acceptanceCriteria));
            tn.set("evidence", WebUtils.MAPPER.valueToTree(t.evidence));
            arr.add(tn);
        }
        ObjectNode resp = WebUtils.MAPPER.createObjectNode();
        resp.set("tasks", arr);
        EngineeringPlan plan = planStore.load(teamId);
        // 没有创建计划时 Jackson 会返回 NullNode，不能强转成 ObjectNode。
        resp.set("plan", plan == null
                ? com.fasterxml.jackson.databind.node.NullNode.getInstance()
                : WebUtils.MAPPER.valueToTree(plan));
        if (subagentManager != null) {
            ObjectNode projection = subagentManager.teamProjection(teamId);
            resp.set("subagents", projection);
            ObjectNode byTask = (ObjectNode) projection.get("byTeamTask");
            for (JsonNode taskNode : arr) {
                String taskId = taskNode.path("id").asText();
                JsonNode related = byTask == null ? null : byTask.get(taskId);
                ((ObjectNode) taskNode).set("subagents", related == null
                        ? WebUtils.MAPPER.createArrayNode() : related);
            }
        }
        WebUtils.sendJson(exchange, 200, resp, corsOrigin);
    }

    private void handleTeamSubagent(HttpExchange exchange, String teamId, String corsOrigin) throws IOException {
        if (subagentManager == null) {
            WebUtils.sendJson(exchange, 503, WebUtils.errorJson("子代理调度器未配置"), corsOrigin);
            return;
        }
        TeamDefinition team = teamRegistry.get(teamId);
        if (team == null) {
            WebUtils.sendJson(exchange, 404, WebUtils.errorJson("团队不存在"), corsOrigin);
            return;
        }
        JsonNode body = WebUtils.MAPPER.readTree(WebUtils.readRequestBodyLimited(exchange));
        String task = body.path("task").asText(null);
        String teamTaskId = body.path("teamTaskId").asText(null);
        if (task == null || task.isBlank() || teamTaskId == null || !WebUtils.isValidIdentifier(teamTaskId)) {
            WebUtils.sendJson(exchange, 400, WebUtils.errorJson("task 和合法的 teamTaskId 均为必填项"), corsOrigin);
            return;
        }
        EngineeringPlan plan = planStore.load(teamId);
        if (plan == null || plan.task(teamTaskId) == null) {
            WebUtils.sendJson(exchange, 409, WebUtils.errorJson("任务不属于当前工程计划"), corsOrigin);
            return;
        }
        if (plan.stage != EngineeringPlan.Stage.EXECUTE
                || (plan.status != EngineeringPlan.Status.APPROVED
                && plan.status != EngineeringPlan.Status.RUNNING
                && plan.status != EngineeringPlan.Status.VERIFYING)) {
            WebUtils.sendJson(exchange, 409, WebUtils.errorJson("只有已批准且处于 Execute 阶段的计划允许派生子代理"), corsOrigin);
            return;
        }
        var run = multiAgentService.getTeamRunState(teamId);
        if (run != null && run.status != com.zl.ai.gladosclaw.multiagent.TeamRunCoordinator.Status.RUNNING) {
            WebUtils.sendJson(exchange, 409, WebUtils.errorJson("团队当前未处于运行状态，不能派生子代理"), corsOrigin);
            return;
        }
        String owner = security.currentUsername(exchange);
        String raw = subagentManager.spawnForTeam(task, body.path("label").asText(null),
                "web", teamId, owner, teamId, teamTaskId, plan.planId, plan.version,
                run == null ? 1 : run.generation,
                plan.task(teamTaskId).resources);
        WebUtils.sendJson(exchange, 202, WebUtils.MAPPER.readTree(raw), corsOrigin);
    }

    private void handleGetPlan(HttpExchange exchange, String teamId, String corsOrigin) throws IOException {
        if (teamRegistry.get(teamId) == null) { WebUtils.sendJson(exchange, 404, WebUtils.errorJson("团队不存在"), corsOrigin); return; }
        EngineeringPlan plan = planStore.load(teamId);
        if (plan == null) {
            WebUtils.sendJson(exchange, 200, WebUtils.MAPPER.createObjectNode().putNull("plan"), corsOrigin);
            return;
        }
        WebUtils.sendJson(exchange, 200, WebUtils.MAPPER.valueToTree(plan), corsOrigin);
    }

    private void handlePlanValidate(HttpExchange exchange, String teamId, String corsOrigin) throws IOException {
        EngineeringPlan plan = readPlan(exchange);
        List<String> errors = plan.validate();
        ObjectNode response = WebUtils.MAPPER.createObjectNode();
        response.put("valid", errors.isEmpty());
        response.set("errors", WebUtils.MAPPER.valueToTree(errors));
        WebUtils.sendJson(exchange, errors.isEmpty() ? 200 : 400, response, corsOrigin);
    }

    private void handleSavePlan(HttpExchange exchange, String teamId, String corsOrigin) throws IOException {
        if (teamRegistry.get(teamId) == null) { WebUtils.sendJson(exchange, 404, WebUtils.errorJson("团队不存在"), corsOrigin); return; }
        JsonNode body = WebUtils.MAPPER.readTree(WebUtils.readRequestBodyLimited(exchange));
        long expectedVersion = body.has("expectedVersion") ? body.path("expectedVersion").asLong(-1) : -1;
        EngineeringPlan incoming = WebUtils.MAPPER.treeToValue(body, EngineeringPlan.class);
        EngineeringPlan current = planStore.load(teamId);
        if (current != null && expectedVersion < 0) {
            sendPlanConflict(exchange, current, corsOrigin); return;
        }
        if (current != null && expectedVersion >= 0 && expectedVersion != current.version) {
            sendPlanConflict(exchange, current, corsOrigin); return;
        }
        if (current != null && incoming.version <= current.version) incoming.version = current.version + 1;
        if (incoming.planId == null || incoming.planId.isBlank()) incoming.planId = teamId + "-plan";
        incoming.updatedAt = System.currentTimeMillis();
        incoming.status = EngineeringPlan.Status.DRAFT;
        List<String> errors = incoming.validate();
        if (!errors.isEmpty()) { sendPlanValidationError(exchange, errors, corsOrigin); return; }
        planStore.save(teamId, incoming);
        syncPlanTasks(teamId, incoming);
        WebUtils.sendJson(exchange, 200, WebUtils.MAPPER.valueToTree(incoming), corsOrigin);
    }

    private void handlePlanApproval(HttpExchange exchange, String teamId, String corsOrigin) throws IOException {
        EngineeringPlan plan = planStore.load(teamId);
        if (plan == null) { WebUtils.sendJson(exchange, 404, WebUtils.errorJson("请先创建计划"), corsOrigin); return; }
        List<String> errors = plan.validate();
        if (!errors.isEmpty()) { sendPlanValidationError(exchange, errors, corsOrigin); return; }
        plan.status = EngineeringPlan.Status.APPROVED;
        plan.stage = EngineeringPlan.Stage.PLAN;
        plan.updatedAt = System.currentTimeMillis();
        plan.version++;
        planStore.save(teamId, plan);
        WebUtils.sendJson(exchange, 200, WebUtils.MAPPER.valueToTree(plan), corsOrigin);
    }

    private void handlePlanStage(HttpExchange exchange, String teamId, String corsOrigin) throws IOException {
        EngineeringPlan plan = planStore.load(teamId);
        if (plan == null) { WebUtils.sendJson(exchange, 404, WebUtils.errorJson("请先创建计划"), corsOrigin); return; }
        JsonNode body = WebUtils.MAPPER.readTree(WebUtils.readRequestBodyLimited(exchange));
        long expected = body.path("expectedVersion").asLong(-1);
        if (expected >= 0 && expected != plan.version) { sendPlanConflict(exchange, plan, corsOrigin); return; }
        EngineeringPlan.Stage next;
        try { next = EngineeringPlan.Stage.valueOf(body.path("stage").asText().trim().toUpperCase(java.util.Locale.ROOT)); }
        catch (IllegalArgumentException e) { WebUtils.sendJson(exchange, 400, WebUtils.errorJson("非法阶段"), corsOrigin); return; }
        if (next.ordinal() < plan.stage.ordinal() || next.ordinal() > plan.stage.ordinal() + 1) {
            WebUtils.sendJson(exchange, 409, WebUtils.errorJson("阶段必须按 Explore → Plan → Execute → Verify → Deliver 顺序推进"), corsOrigin); return;
        }
        if ((next == EngineeringPlan.Stage.EXECUTE || next == EngineeringPlan.Stage.VERIFY || next == EngineeringPlan.Stage.DELIVER)
                && plan.status != EngineeringPlan.Status.APPROVED && plan.status != EngineeringPlan.Status.RUNNING
                && plan.status != EngineeringPlan.Status.VERIFYING) {
            WebUtils.sendJson(exchange, 409, WebUtils.errorJson("计划尚未批准，不能进入执行阶段"), corsOrigin); return;
        }
        if (next == EngineeringPlan.Stage.DELIVER) {
            List<String> blockers = new ArrayList<>();
            com.zl.ai.gladosclaw.multiagent.TaskBoard board = multiAgentService.loadTaskBoard(teamId);
            for (EngineeringPlan.PlanTask planTask : plan.tasks == null ? List.<EngineeringPlan.PlanTask>of() : plan.tasks) {
                var task = (board.tasks == null ? List.<com.zl.ai.gladosclaw.multiagent.TaskBoard.Task>of() : board.tasks)
                        .stream().filter(item -> planTask.taskId.equals(item.id)).findFirst().orElse(null);
                if (task == null || task.status != com.zl.ai.gladosclaw.multiagent.TaskBoard.Status.DONE) {
                    blockers.add(planTask.taskId + " 未完成");
                } else if (task.evidence == null || task.evidence.isEmpty()) {
                    blockers.add(planTask.taskId + " 缺少验收证据");
                }
            }
            if (subagentManager != null) {
                JsonNode projection = subagentManager.teamProjection(teamId);
                if (projection.path("activeCount").asInt() > 0) blockers.add("仍有子代理执行中");
                if (projection.path("failedCount").asInt() > 0 || projection.path("blockedCount").asInt() > 0) {
                    blockers.add("存在失败或需核查的子代理");
                }
                for (JsonNode child : projection.path("tasks")) {
                    if (child.path("planVersion").asLong() != plan.version) {
                        blockers.add("存在旧计划版本的子代理结果");
                        break;
                    }
                }
            }
            if (!blockers.isEmpty()) {
                WebUtils.sendJson(exchange, 409, WebUtils.errorJson("Verify 门禁未通过: " + String.join("；", blockers)), corsOrigin);
                return;
            }
        }
        plan.stage = next;
        plan.status = next == EngineeringPlan.Stage.VERIFY ? EngineeringPlan.Status.VERIFYING
                : next == EngineeringPlan.Stage.DELIVER ? EngineeringPlan.Status.DELIVERED : EngineeringPlan.Status.RUNNING;
        plan.version++;
        plan.updatedAt = System.currentTimeMillis();
        planStore.save(teamId, plan);
        WebUtils.sendJson(exchange, 200, WebUtils.MAPPER.valueToTree(plan), corsOrigin);
    }

    private EngineeringPlan readPlan(HttpExchange exchange) throws IOException {
        return WebUtils.MAPPER.treeToValue(WebUtils.MAPPER.readTree(WebUtils.readRequestBodyLimited(exchange)), EngineeringPlan.class);
    }

    private void syncPlanTasks(String teamId, EngineeringPlan plan) {
        multiAgentService.mutateTaskBoard(teamId, board -> {
            for (EngineeringPlan.PlanTask source : plan.tasks) {
                com.zl.ai.gladosclaw.multiagent.TaskBoard.Task target = board.tasks.stream()
                        .filter(t -> source.taskId.equals(t.id)).findFirst().orElse(null);
                if (target == null) {
                    target = board.addTask(source.title, source.assignee, source.assignee, "plan");
                    target.id = source.taskId;
                }
                target.title = source.title;
                target.planVersion = plan.version;
                target.dependsOn = source.dependsOn == null ? new ArrayList<>() : new ArrayList<>(source.dependsOn);
                target.expectedArtifacts = source.expectedArtifacts == null ? new ArrayList<>() : new ArrayList<>(source.expectedArtifacts);
                target.acceptanceCriteria = source.acceptanceCriteria == null ? new ArrayList<>() : new ArrayList<>(source.acceptanceCriteria);
            }
            return null;
        });
    }

    private void sendPlanConflict(HttpExchange exchange, EngineeringPlan current, String corsOrigin) throws IOException {
        ObjectNode response = WebUtils.MAPPER.createObjectNode().put("error", "计划已被其他用户更新，请重新读取后合并");
        response.set("currentPlan", WebUtils.MAPPER.valueToTree(current));
        WebUtils.sendJson(exchange, 409, response, corsOrigin);
    }

    private void sendPlanValidationError(HttpExchange exchange, List<String> errors, String corsOrigin) throws IOException {
        ObjectNode response = WebUtils.MAPPER.createObjectNode().put("error", "计划校验失败");
        response.set("errors", WebUtils.MAPPER.valueToTree(errors));
        WebUtils.sendJson(exchange, 400, response, corsOrigin);
    }

    /**
     * 任务操作：取消 / 重新执行 / 立即开始
     */
    private void handleTeamRunState(HttpExchange exchange, String teamId, String corsOrigin)
            throws IOException {
        if (teamRegistry.get(teamId) == null) {
            WebUtils.sendJson(exchange, 404, WebUtils.errorJson("Team not found"), corsOrigin);
            return;
        }
        sendTeamRunResponse(exchange, teamId, multiAgentService.getTeamRunState(teamId), corsOrigin);
    }

    private void handleTeamRunAction(HttpExchange exchange, String teamId, String action,
                                     String corsOrigin) throws IOException {
        if (teamRegistry.get(teamId) == null) {
            WebUtils.sendJson(exchange, 404, WebUtils.errorJson("Team not found"), corsOrigin);
            return;
        }
        com.zl.ai.gladosclaw.multiagent.TeamRunCoordinator.Snapshot state;
        switch (action) {
            case "pause" -> state = multiAgentService.pauseTeam(teamId);
            case "resume" -> state = multiAgentService.resumeTeam(teamId);
            case "cancel" -> {
                if (subagentManager != null) subagentManager.cancelTeam(teamId);
                state = multiAgentService.cancelTeam(teamId);
            }
            default -> {
                WebUtils.sendJson(exchange, 400, WebUtils.errorJson("Unknown team run action"), corsOrigin);
                return;
            }
        }
        sendTeamRunResponse(exchange, teamId, state, corsOrigin);
    }

    private void sendTeamRunResponse(HttpExchange exchange, String teamId,
                                     com.zl.ai.gladosclaw.multiagent.TeamRunCoordinator.Snapshot state,
                                     String corsOrigin) throws IOException {
        ObjectNode response = WebUtils.MAPPER.createObjectNode();
        response.put("teamId", teamId);
        if (state == null) {
            response.put("status", "RUNNING");
            response.put("generation", 1L);
        } else {
            response.put("status", state.status.name());
            response.put("generation", state.generation);
            response.put("updatedAt", state.updatedAt);
        }
        response.put("queueCount", multiAgentService.getTeamQueueCount(teamId));
        response.set("runtime", WebUtils.MAPPER.valueToTree(multiAgentService.getTeamRuntimeSnapshot(teamId)));
        if (subagentManager != null) {
            response.set("subagents", subagentManager.teamProjection(teamId));
        }
        WebUtils.sendJson(exchange, 200, response, corsOrigin);
    }

    private void handleTaskAction(HttpExchange exchange, String teamId, String taskId,
                                   String corsOrigin) throws IOException {
        JsonNode body = WebUtils.MAPPER.readTree(WebUtils.readRequestBodyLimited(exchange));
        String action = body.path("action").asText();
        boolean ok = false;
        String msg = "";

        switch (action) {
            case "cancel" -> {
                if (subagentManager != null) subagentManager.cancelTeamTask(teamId, taskId);
                ok = multiAgentService.mutateTaskBoard(teamId, board -> board.markCancelled(taskId));
                msg = ok ? "任务已取消" : "取消失败";
            }
            case "done" -> {
                ok = multiAgentService.mutateTaskBoard(teamId, board -> {
                    var task = board.tasks.stream().filter(item -> taskId.equals(item.id)).findFirst().orElse(null);
                    if (task == null) return false;
                    if (task.planVersion > 0 && !board.hasVerificationEvidence(task)) {
                        task.status = com.zl.ai.gladosclaw.multiagent.TaskBoard.Status.VERIFYING;
                        task.lastActivityAt = System.currentTimeMillis();
                        board.addAudit(taskId, "TASK_VERIFYING", "operator requested verification evidence");
                        return true;
                    }
                    return board.markDone(taskId);
                });
                msg = ok ? "任务已进入验证阶段" : "标记失败";
            }
            case "verify" -> {
                Map<String, String> evidence = new java.util.LinkedHashMap<>();
                JsonNode evidenceNode = body.path("evidence");
                if (evidenceNode.isObject()) {
                    evidenceNode.fields().forEachRemaining(entry -> {
                        if (entry.getValue().isValueNode()) evidence.put(entry.getKey(), entry.getValue().asText());
                    });
                }
                ok = multiAgentService.mutateTaskBoard(teamId,
                        board -> board.recordVerification(taskId, evidence));
                msg = ok ? "验证证据已记录，任务已完成" : "验证失败：请提供命令、退出码、环境、commit 和摘要";
            }
            case "block" -> {
                ok = multiAgentService.mutateTaskBoard(teamId, board -> {
                    for (var t : board.tasks) {
                    if (t.id.equals(taskId) && t.status == com.zl.ai.gladosclaw.multiagent.TaskBoard.Status.IN_PROGRESS) {
                        t.status = com.zl.ai.gladosclaw.multiagent.TaskBoard.Status.BLOCKED;
                        t.lastActivityAt = System.currentTimeMillis();
                        t.blockedReason = "blocked by web operator";
                        board.addAudit(t.id, "TASK_BLOCKED", t.blockedReason);
                        return true;
                    }
                }
                    return false;
                });
                msg = ok ? "任务已标记为阻塞" : "只能阻塞进行中的任务";
            }
            case "redo" -> {
                // 重新激活：回复到 PENDING 状态
                ok = multiAgentService.mutateTaskBoard(teamId, board -> {
                    for (var t : board.tasks) {
                    if (t.id.equals(taskId) && (t.status == com.zl.ai.gladosclaw.multiagent.TaskBoard.Status.DONE
                            || t.status == com.zl.ai.gladosclaw.multiagent.TaskBoard.Status.CANCELLED)) {
                        t.status = com.zl.ai.gladosclaw.multiagent.TaskBoard.Status.PENDING;
                        t.lastActivityAt = System.currentTimeMillis();
                        t.blockedReason = null;
                        board.addAudit(t.id, "TASK_REQUEUED", "requeued by web operator");
                        return true;
                    }
                }
                    return false;
                });
                msg = ok ? "任务已重新激活" : "只能对已完成或已取消的任务执行重新执行";
            }
            case "start" -> {
                ok = multiAgentService.startTask(teamId, taskId)
                        == com.zl.ai.gladosclaw.multiagent.AgentMessageQueue.EnqueueResult.ACCEPTED;
                msg = ok ? "任务已启动并已通知负责人" : "任务未能投递，请检查状态和队列容量";
            }
            default -> {
                WebUtils.sendJson(exchange, 400, WebUtils.errorJson("未知操作: " + action), corsOrigin);
                return;
            }
        }
        if (ok) {
            var task = multiAgentService.loadTaskBoard(teamId).tasks.stream()
                    .filter(tt -> tt.id.equals(taskId)).findFirst().orElse(null);
            // "done" 操作时更新 agent 绩效
            if ("done".equals(action) || "redo".equals(action)) {
                multiAgentService.recordPerformanceEvent(teamId,
                        task == null ? null : task.assignedTo,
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

        JsonNode body = WebUtils.MAPPER.readTree(WebUtils.readRequestBodyLimited(exchange));
        String message = body.path("message").asText();
        String clientRequestId = body.path("clientRequestId").asText(null);
        if (clientRequestId != null && !clientRequestId.isBlank()
                && !clientRequestId.matches("[A-Za-z0-9_-]{8,100}")) {
            WebUtils.sendJson(exchange, 400, WebUtils.errorJson("clientRequestId格式非法"), corsOrigin);
            return;
        }
        ReasoningSelection reasoningSelection;
        try {
            reasoningSelection = ReasoningSelection.fromJson(body);
        } catch (IllegalArgumentException e) {
            WebUtils.sendJson(exchange, 400, WebUtils.errorJson(e.getMessage()), corsOrigin);
            return;
        }
        // 请求级安全选择：非法枚举/结构在派发前拒绝，避免静默回退环境默认。
        SecuritySelection securitySelection;
        try {
            securitySelection = SecuritySelection.fromJson(body);
        } catch (IllegalArgumentException e) {
            WebUtils.sendJson(exchange, 400, WebUtils.errorJson(e.getMessage()), corsOrigin);
            return;
        }
        // 权威发起人：认证身份，而非渠道标签 "web"。
        String actorId = security.currentUsername(exchange);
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
        try {
            images = validateAttachmentPaths(images);
        } catch (IOException e) {
            WebUtils.sendJson(exchange, 400, WebUtils.errorJson(e.getMessage()), corsOrigin);
            return;
        }
        if ((message == null || message.isBlank()) && (images == null || images.isEmpty())) {
            WebUtils.sendJson(exchange, 400, WebUtils.errorJson("消息内容或附件不能为空"), corsOrigin);
            return;
        }

        // 立即记录用户消息，让发言第一时间出现在群聊窗口中。
        // 此前消息要等任务分类（hs.select）/图片识别（describeImages）等同步慢操作
        // 完成才被写入历史，造成"发送不跟手、消息要等几秒才出现"。
        multiAgentService.recordUserMessage(teamId, message, images, clientRequestId);

        // 可选：任务入口自动选型路由（默认关闭）。命中则结果回写群聊，不再广播给团队。
        if (tryAutoRouteHarness(teamId, message, actorId, securitySelection)) {
            ObjectNode response = WebUtils.MAPPER.createObjectNode();
            response.put("success", true);
            response.put("message", "已由 Harness 路由处理");
            // TS-09：回显实际生效选择，便于前端确认请求级安全策略已受理。
            response.set("effectiveSelection", effectiveSelectionJson(securitySelection));
            WebUtils.sendJson(exchange, 200, response, corsOrigin);
            return;
        }

        // 用户消息已在上方预记录，广播时跳过重复记录
        multiAgentService.broadcastToTeam("web", teamId, message, images, true, reasoningSelection,
                actorId, securitySelection);
        ObjectNode response = WebUtils.MAPPER.createObjectNode();
        response.put("success", true);
        response.put("message", "广播已发送");
        // TS-09：回显实际生效选择，便于前端确认请求级安全策略已受理。
        response.set("effectiveSelection", effectiveSelectionJson(securitySelection));
        WebUtils.sendJson(exchange, 200, response, corsOrigin);
    }

    /** TS-09：解析请求级显式选择叠加环境基础策略后的实际生效审批模式/文件范围。 */
    private ObjectNode effectiveSelectionJson(SecuritySelection selection) {
        Map<String, String> base = multiAgentService.snapshotSecurityPolicy();
        ObjectNode node = WebUtils.MAPPER.createObjectNode();
        String mode = selection != null && selection.approvalMode() != null
                ? selection.approvalMode().name()
                : base.getOrDefault(SecurityApprovalService.META_APPROVAL_MODE, "AUTO");
        String access = selection != null && selection.fileAccess() != null
                ? selection.fileAccess().name()
                : base.getOrDefault(SecurityApprovalService.META_FILE_ACCESS, "WORKSPACE_ONLY");
        node.put("approvalMode", mode);
        node.put("fileAccess", access);
        return node;
    }

    /** 团队广播与普通聊天使用同一 uploads 附件边界，避免绕过聊天接口校验。 */
    private List<String> validateAttachmentPaths(List<String> attachments) throws IOException {
        if (attachments == null || attachments.isEmpty()) return null;
        Path uploadsRoot = Paths.get(config.getWorkspacePath(), "uploads").toAbsolutePath().normalize();
        Path realRoot = uploadsRoot.toRealPath();
        List<String> valid = new ArrayList<>();
        for (String value : attachments) {
            String path = value.trim();
            if (path.startsWith("data:") || path.startsWith("/") || path.startsWith("\\")
                    || path.contains("\\") || path.matches("^[a-zA-Z]:.*")
                    || path.contains("..") || !path.startsWith("uploads/")) {
                throw new IOException("附件必须位于 uploads/ 目录下");
            }
            if (!AttachmentPolicy.isAllowedExtension(path)) {
                throw new IOException("不支持的附件类型: " + AttachmentPolicy.extension(path));
            }
            Path candidate = Paths.get(config.getWorkspacePath(), path).toAbsolutePath().normalize();
            if (!candidate.startsWith(uploadsRoot) || !Files.exists(candidate)) {
                throw new IOException("附件文件不存在: " + path);
            }
            Path real = candidate.toRealPath();
            if (!real.startsWith(realRoot)) {
                throw new IOException("附件位于 uploads 目录之外，已拒绝");
            }
            valid.add(path);
        }
        return valid.isEmpty() ? null : valid;
    }

    /**
     * 任务入口自动选型路由：对用户任务经 Selector 分类，非多智能体架构且置信度达标时
     * 用对应 harness 直接执行并回写群聊；否则返回 false 走现有团队流程。
     *
     * <p>执行采用<b>异步提交</b>：broadcast HTTP 请求立即返回，harness 在后台线程执行，
     * 完成后由回调线程把结果写回群聊。这样用户输入框不会被长时间阻塞，体验保持流畅。
     */
    private boolean tryAutoRouteHarness(String teamId, String message, String actorId,
                                        SecuritySelection securitySelection) {
        var hs = this.harnessService;
        var settings = config.getAgent().getHarness();
        var teamConfig = teamRegistry.get(teamId);
        String teamMode = teamConfig != null ? teamConfig.getHarnessMode() : "FOLLOW_SYSTEM";
        boolean manualMode = !"FOLLOW_SYSTEM".equalsIgnoreCase(teamMode);
        if (hs == null || (!manualMode && (settings == null || !settings.isEnabled() || !settings.isAutoRouteEnabled()))) {
            return false;
        }
        try {
            var rec = manualMode
                    ? new com.zl.ai.gladosclaw.harness.select.ArchitectureRecommendation(
                            com.zl.ai.gladosclaw.harness.ArchitectureType.valueOf(teamMode.toUpperCase()),
                            1.0, "团队手动指定")
                    : hs.select(message);
            com.zl.ai.gladosclaw.harness.ArchitectureType type = manualMode
                    ? com.zl.ai.gladosclaw.harness.ArchitectureType.valueOf(teamMode.toUpperCase()) : rec.getType();
            if (!manualMode && settings.getDefaultArchitecture() != null && !settings.getDefaultArchitecture().isBlank()) {
                type = com.zl.ai.gladosclaw.harness.ArchitectureType.valueOf(
                        settings.getDefaultArchitecture().toUpperCase());
            }
            // 系统自动选中 MULTI_AGENT 时继续使用现有团队流程；手动指定时必须尊重团队配置。
            if ((!manualMode && type == com.zl.ai.gladosclaw.harness.ArchitectureType.MULTI_AGENT)
                    || (!manualMode && rec.getConfidence() < settings.getAutoRouteConfidenceThreshold())) {
                return false;
            }
            var ctx = new com.zl.ai.gladosclaw.harness.HarnessContext(message);
            ctx.getParameters().put("type", type.name());
            ctx.getParameters().put("teamId", teamId);
            ctx.getMetadata().put("teamId", teamId);
            if (actorId != null && !actorId.isBlank()) {
                ctx.getMetadata().put("actorId", actorId);
            }
            // 顶层受理：固化环境基础策略 + 执行根，再叠加请求级显式选择（TS-02，Harness 异步执行不回溯活配置）。
            ctx.getMetadata().putAll(multiAgentService.snapshotSecurityPolicy());
            ctx.getMetadata().putIfAbsent(SecurityApprovalService.META_ROOT_EXECUTION_ID,
                    "turn-" + java.util.UUID.randomUUID());
            if (securitySelection != null) {
                if (securitySelection.approvalMode() != null) {
                    ctx.getMetadata().put("securityApprovalMode", securitySelection.approvalMode().name());
                }
                if (securitySelection.fileAccess() != null) {
                    ctx.getMetadata().put("securityFileAccess", securitySelection.fileAccess().name());
                }
            }
            applyMicrokernelTeamSettings(ctx, type, teamConfig);

            // lambda 捕获需要 effectively final
            final com.zl.ai.gladosclaw.harness.ArchitectureType finalType = type;

            // 用户消息已由 handleBroadcast 在路由前预记录（含图片），此处不再重复记录。

            // 系统消息透明提示：协作模式自动切换，执行在后台进行（不影响交互）
            multiAgentService.recordSystemMessage(teamId,
                    "🔧 Agent 团队已自动切换为「" + finalType.name()
                            + "」模式，后台执行中，结果稍后由队长在群聊中汇报。");

            // 异步提交：请求立即返回，避免阻塞群聊输入
            final com.zl.ai.gladosclaw.harness.HarnessExecution exec = hs.submit(ctx);
            if (finalType == com.zl.ai.gladosclaw.harness.ArchitectureType.MULTI_AGENT) {
                logger.info("Team manual multi-agent harness submitted", Map.of("teamId", teamId));
                return true;
            }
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
        com.zl.ai.gladosclaw.multiagent.TeamRunCoordinator.Snapshot runState =
                multiAgentService.getTeamRunState(teamId);
        response.put("runStatus", runState == null ? "RUNNING" : runState.status.name());
        response.put("runGeneration", runState == null ? 1L : runState.generation);
        response.put("queueCount", multiAgentService.getTeamQueueCount(teamId));
        response.put("activeTaskCount", multiAgentService.loadTaskBoard(teamId).getPendingAndActive().size());
        response.set("runtime", WebUtils.MAPPER.valueToTree(multiAgentService.getTeamRuntimeSnapshot(teamId)));
        response.set("scoreRound", WebUtils.MAPPER.valueToTree(multiAgentService.getScoreRoundInfo(teamId)));

        ArrayNode membersArr = WebUtils.MAPPER.createArrayNode();
        for (AgentDefinition member : members) {
            ObjectNode mn = WebUtils.MAPPER.createObjectNode();
            mn.put("id", member.getId());
            mn.put("name", member.getName());
            mn.put("isLeader", team.isLeader(member.getId()));
            mn.put("status", member.getStatus() != null ? member.getStatus() : "idle");
            mn.put("statusVersion", member.getStatusVersion());
            mn.put("model", member.getModel() != null ? member.getModel() : "");
            mn.put("provider", member.getProvider() != null ? member.getProvider() : "");
            mn.put("configValid", member.isConfigValid());
            mn.put("teamScore", multiAgentService.loadAgentScores().getTeamScore(member.getId(), teamId));

            // 消息队列
            List<AgentMessageQueue.QueuedMessage> pending = multiAgentService.getPendingMessages(member.getId());
            mn.put("pendingCount", pending.size());
            // UX-06：与团队详情 /api/teams/{id} 的成员字段对齐——侧栏徽标读 queueSize，
            // 此处补发同值字段，避免两入口对同一队列深度字段名不一致导致徽标恒空。
            mn.put("queueSize", pending.size());
            mn.put("asOf", System.currentTimeMillis());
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
            hm.put("messageId", tm.messageId == null ? "" : tm.messageId);
            hm.put("version", tm.version);
            hm.put("agentId", tm.agentId);
            hm.put("agentName", tm.agentName);
            hm.put("content", tm.content);
            hm.put("timestamp", tm.timestamp);
            hm.put("direction", tm.direction);
            if (tm.clientRequestId != null && !tm.clientRequestId.isBlank()) {
                hm.put("clientRequestId", tm.clientRequestId);
            }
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
        node.put("harnessMode", team.getHarnessMode());
        node.set("modelConcurrencyLimits", WebUtils.MAPPER.valueToTree(team.getModelConcurrencyLimits()));
        node.set("modelRpmLimits", WebUtils.MAPPER.valueToTree(team.getModelRpmLimits()));
        node.put("microkernelWorkerPoolSize", team.getMicrokernelWorkerPoolSize());
        node.put("microkernelBudgetTokens", team.getMicrokernelBudgetTokens());
        node.put("memberCount", team.getMemberCount());
        node.put("createdAt", team.getCreatedAt());
        node.put("updatedAt", team.getUpdatedAt());
        EngineeringPlan plan = planStore.load(team.getId());
        if (plan != null) {
            ObjectNode planSummary = WebUtils.MAPPER.createObjectNode();
            planSummary.put("planId", plan.planId);
            planSummary.put("version", plan.version);
            planSummary.put("stage", plan.stage == null ? "EXPLORE" : plan.stage.name());
            planSummary.put("status", plan.status == null ? "DRAFT" : plan.status.name());
            planSummary.put("goal", plan.goal);
            planSummary.put("approvalPreset", plan.approvalPreset);
            planSummary.put("budgetTokens", plan.budgetTokens);
            node.set("engineeringPlan", planSummary);
        }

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
        node.set("runtime", WebUtils.MAPPER.valueToTree(multiAgentService.getTeamRuntimeSnapshot(team.getId())));
        // VT-05：评分回合状态随团队详情下发，供团队页「待结算/已结算」状态展示。
        node.set("scoreRound", WebUtils.MAPPER.valueToTree(multiAgentService.getScoreRoundInfo(team.getId())));

        // 附加上下文信息：成员详情（含状态和队列深度）
        ArrayNode membersDetail = WebUtils.MAPPER.createArrayNode();
        for (AgentDefinition member : members) {
            ObjectNode mn = WebUtils.MAPPER.createObjectNode();
            mn.put("id", member.getId());
            mn.put("name", member.getName());
            mn.put("isLeader", team.isLeader(member.getId()));
            mn.put("status", member.getStatus() != null ? member.getStatus() : "idle");
            mn.put("statusVersion", member.getStatusVersion());
            mn.put("model", member.getModel() != null ? member.getModel() : "");
            mn.put("provider", member.getProvider() != null ? member.getProvider() : "");
            mn.put("queueSize", multiAgentService.getPendingMessageCount(member.getId()));
            mn.put("asOf", System.currentTimeMillis());
            mn.put("teamScore", multiAgentService.loadAgentScores().getTeamScore(member.getId(), team.getId()));
            var reasoningModel = findModelDefinition(member.getModel());
            boolean supportsThinking = reasoningModel != null && !reasoningModel.getThinkingLevels().isEmpty();
            mn.put("supportsThinking", supportsThinking);
            mn.set("thinkingLevels", WebUtils.MAPPER.valueToTree(
                    supportsThinking ? reasoningModel.getThinkingLevels() : List.of()));
            mn.put("thinkingDefaultLevel", supportsThinking
                    ? reasoningModel.resolveThinkingLevel(reasoningModel.getThinkingDefaultLevel()) : "");
            mn.put("thinkingCanDisable", supportsThinking && reasoningModel.isThinkingDisableSupported());
            // 与 /api/models 一致：回显配置事实，未配置时留空表示"按协议默认"。
            mn.put("thinkingDisableValue",
                    reasoningModel != null && reasoningModel.getThinkingDisableValue() != null
                            ? reasoningModel.getThinkingDisableValue() : "");
            membersDetail.add(mn);
        }
        node.set("members", membersDetail);

        ArrayNode models = WebUtils.MAPPER.createArrayNode();
        java.util.LinkedHashSet<String> modelKeys = new java.util.LinkedHashSet<>();
        for (AgentDefinition member : members) {
            if (member.getProvider() != null && !member.getProvider().isBlank()
                    && member.getModel() != null && !member.getModel().isBlank()) {
                String key = TeamConcurrencyManager.key(member.getProvider(), member.getModel());
                if (modelKeys.add(key)) {
                    ObjectNode model = WebUtils.MAPPER.createObjectNode();
                    model.put("key", key);
                    model.put("provider", member.getProvider());
                    model.put("model", member.getModel());
                    java.util.Map<String, Object> effective = multiAgentService.getEffectiveModelLimits(
                            team.getId(), member.getProvider(), member.getModel());
                    model.put("limit", ((Number) effective.get("concurrency")).intValue());
                    model.put("rpm", ((Number) effective.get("rpm")).intValue());
                    model.put("limitSource", String.valueOf(effective.get("source")));
                    model.put("active", ((Number) effective.get("active")).intValue());
                    model.put("waiting", ((Number) effective.get("waiting")).intValue());
                    models.add(model);
                }
            }
        }
        node.set("models", models);

        return node;
    }

    private com.zl.ai.gladosclaw.config.ModelsConfig.ModelDefinition findModelDefinition(String requestedModel) {
        if (requestedModel == null || requestedModel.isBlank() || config.getModels() == null) return null;
        var definitions = config.getModels().getDefinitions();
        var definition = definitions.get(requestedModel);
        if (definition == null) definition = definitions.get(requestedModel.replace('-', '_'));
        if (definition == null) definition = definitions.get(requestedModel.replace('_', '-'));
        if (definition == null) {
            definition = definitions.values().stream()
                    .filter(candidate -> requestedModel.equals(candidate.getModel()))
                    .findFirst().orElse(null);
        }
        return definition;
    }

    private static String parseHarnessMode(String value) {
        String mode = value == null || value.isBlank() ? "FOLLOW_SYSTEM" : value.trim().toUpperCase();
        if (!"FOLLOW_SYSTEM".equals(mode)) {
            try { ArchitectureType.valueOf(mode); }
            catch (IllegalArgumentException e) { throw new IllegalArgumentException("无效的 Harness 协作模式: " + value); }
        }
        return mode;
    }

    private static java.util.Map<String, Integer> parseConcurrencyLimits(JsonNode node) {
        return parseConcurrencyLimits(node, "modelConcurrencyLimits");
    }

    private static java.util.Map<String, Integer> parseConcurrencyLimits(JsonNode node, String field) {
        java.util.Map<String, Integer> limits = new java.util.LinkedHashMap<>();
        if (node == null || node.isNull()) return limits;
        if (!node.isObject()) throw new IllegalArgumentException(field + " 必须是对象");
        node.fields().forEachRemaining(entry -> {
            String key = entry.getKey();
            int value = entry.getValue().asInt(-1);
            if (key.isBlank() || value < 0) throw new IllegalArgumentException(field + " 必须是大于等于 0 的整数");
            limits.put(key, value);
        });
        return limits;
    }

    private static int parseNonNegativeInt(JsonNode node, String field) {
        if (node == null || node.isNull()) return 0;
        if (!node.isIntegralNumber() || node.asLong() < 0 || node.asLong() > Integer.MAX_VALUE) {
            throw new IllegalArgumentException(field + " 必须是大于等于 0 的整数");
        }
        return node.asInt();
    }

    private static long parseNonNegativeLong(JsonNode node, String field) {
        if (node == null || node.isNull()) return 0;
        if (!node.isIntegralNumber() || node.asLong() < 0) {
            throw new IllegalArgumentException(field + " 必须是大于等于 0 的整数");
        }
        return node.asLong();
    }

    private static void applyMicrokernelTeamSettings(
            com.zl.ai.gladosclaw.harness.HarnessContext context,
            com.zl.ai.gladosclaw.harness.ArchitectureType type,
            TeamDefinition team) {
        // Worker pool and budget are Harness settings now. The legacy team fields
        // remain readable for config migration but must not override the global
        // Harness policy for one team run.
    }

    // ---- 评分 / 选举 ----

    private void handleUserRating(HttpExchange exchange, String teamId, String corsOrigin) throws IOException {
        JsonNode body = WebUtils.MAPPER.readTree(WebUtils.readRequestBodyLimited(exchange));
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

    /**
     * 从路径中提取标识符，并强制安全字符集校验（防路径遍历）。
     *
     * @param path   HTTP 路径
     * @param prefix 路由前缀（如 /api/teams）
     * @return 校验通过的标识符
     * @throws IllegalArgumentException 标识符含路径分隔符、点、冒号等非法字符时抛出（上层转为 400）
     */
    private String extractId(String path, String prefix) {
        if (path == null || prefix == null || path.length() <= prefix.length() + 1) {
            throw new IllegalArgumentException("无效的请求路径");
        }
        String id = URLDecoder.decode(path.substring(prefix.length() + 1), StandardCharsets.UTF_8);
        if (!WebUtils.isValidIdentifier(id)) {
            throw new IllegalArgumentException("非法标识符: " + id);
        }
        return id;
    }

    private String extractMemberId(String rawId) {
        String id = URLDecoder.decode(rawId, StandardCharsets.UTF_8);
        if (!WebUtils.isValidIdentifier(id)) {
            throw new IllegalArgumentException("非法智能体标识符: " + id);
        }
        return id;
    }

    private String getAgentName(String agentId) {
        if (agentId == null) return "未知";
        AgentDefinition def = multiAgentService.getAgentRegistry().get(agentId);
        return def != null ? def.getName() : agentId;
    }
}
