package com.zl.ai.gladosclaw.web.handler;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;
import com.zl.ai.gladosclaw.config.Config;
import com.zl.ai.gladosclaw.logger.GladosClawLogger;
import com.zl.ai.gladosclaw.multiagent.AgentDefinition;
import com.zl.ai.gladosclaw.multiagent.AgentMessageQueue;
import com.zl.ai.gladosclaw.multiagent.AgentRegistry;
import com.zl.ai.gladosclaw.multiagent.MultiAgentService;
import com.zl.ai.gladosclaw.web.SecurityMiddleware;
import com.zl.ai.gladosclaw.web.WebUtils;
import lombok.RequiredArgsConstructor;

import java.io.IOException;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 智能体管理 HTTP 处理器
 * <p>
 * 提供 CRUD 操作的 REST API，遵循现有 {@link CollaborationHandler} 模式。
 * </p>
 */
@RequiredArgsConstructor
public class AgentHandler {

    private static final GladosClawLogger logger = GladosClawLogger.getLogger("web");

    private final Config config;
    private final SecurityMiddleware security;
    private final AgentRegistry agentRegistry;
    private final MultiAgentService multiAgentService;

    public void handle(HttpExchange exchange) throws IOException {
        if (!security.preCheck(exchange)) return;

        String path = exchange.getRequestURI().getPath();
        String method = exchange.getRequestMethod();
        String corsOrigin = config.getGateway().getCorsOrigin();
        // FR-TM-R02：角色 agents 范围运行时强制（空 = 不受限；非空 = 只允许列表内 Agent）
        String username = security.currentUsername(exchange);
        java.util.List<String> agentScope =
                com.zl.ai.gladosclaw.security.OperatorAuthorization.allowedAgents(config, username);
        boolean agentScoped = !agentScope.isEmpty();

        try {
            // GET /api/agents
            if (WebUtils.API_AGENTS.equals(path) && WebUtils.HTTP_METHOD_GET.equals(method)) {
                handleList(exchange, corsOrigin, agentScope);

            // POST /api/agents
            } else if (WebUtils.API_AGENTS.equals(path) && WebUtils.HTTP_METHOD_POST.equals(method)) {
                if (denyAgentManagement(exchange, corsOrigin, username, agentScoped)) return;
                handleCreate(exchange, corsOrigin);

            // GET /api/agents/{id}
            } else if (path.startsWith(WebUtils.API_AGENTS + "/") && WebUtils.HTTP_METHOD_GET.equals(method)
                    && !path.contains("/queue") && !path.contains("/message")
                    && !path.contains("/scores") && !path.contains("/conversation")
                    && !path.contains("/online") && !path.contains("/offline")
                    && !path.contains("/abort")) {
                String agentId = extractId(path, WebUtils.API_AGENTS);
                if (denyAgentAccess(exchange, corsOrigin, username, agentId, agentScope)) return;
                handleGet(exchange, agentId, corsOrigin);

            // PUT /api/agents/{id}
            } else if (path.startsWith(WebUtils.API_AGENTS + "/") && WebUtils.HTTP_METHOD_PUT.equals(method)
                    && !path.contains("/queue") && !path.contains("/message")
                    && !path.contains("/scores") && !path.contains("/conversation")
                    && !path.contains("/online") && !path.contains("/offline")
                    && !path.contains("/abort")) {
                if (denyAgentManagement(exchange, corsOrigin, username, agentScoped)) return;
                String agentId = extractId(path, WebUtils.API_AGENTS);
                handleUpdate(exchange, agentId, corsOrigin);

            // DELETE /api/agents/{id}
            } else if (path.startsWith(WebUtils.API_AGENTS + "/") &&
                    (WebUtils.HTTP_METHOD_DELETE.equals(method) || "DELETE".equalsIgnoreCase(method))
                    && !path.contains("/scores") && !path.contains("/conversation")
                    && !path.contains("/online") && !path.contains("/offline")
                    && !path.contains("/abort")) {
                if (denyAgentManagement(exchange, corsOrigin, username, agentScoped)) return;
                String agentId = extractId(path, WebUtils.API_AGENTS);
                handleDelete(exchange, agentId, corsOrigin);

            // POST /api/agents/{id}/message
            } else if (path.endsWith("/message") && WebUtils.HTTP_METHOD_POST.equals(method)) {
                String agentId = extractId(path.replace("/message", ""), WebUtils.API_AGENTS);
                if (denyAgentAccess(exchange, corsOrigin, username, agentId, agentScope)) return;
                handleMessage(exchange, agentId, corsOrigin);

            // PUT /api/agents/{id}/online
            } else if (path.endsWith("/online") && WebUtils.HTTP_METHOD_PUT.equals(method)) {
                String agentId = extractId(path.replace("/online", ""), WebUtils.API_AGENTS);
                if (denyAgentAccess(exchange, corsOrigin, username, agentId, agentScope)) return;
                handleSetOnline(exchange, agentId, corsOrigin);

            // PUT /api/agents/{id}/offline
            } else if (path.endsWith("/offline") && WebUtils.HTTP_METHOD_PUT.equals(method)) {
                String agentId = extractId(path.replace("/offline", ""), WebUtils.API_AGENTS);
                if (denyAgentAccess(exchange, corsOrigin, username, agentId, agentScope)) return;
                handleSetOffline(exchange, agentId, corsOrigin);

            // POST /api/agents/{id}/abort
            } else if (path.endsWith("/abort") && WebUtils.HTTP_METHOD_POST.equals(method)) {
                String agentId = extractId(path.replace("/abort", ""), WebUtils.API_AGENTS);
                if (denyAgentAccess(exchange, corsOrigin, username, agentId, agentScope)) return;
                handleAbort(exchange, agentId, corsOrigin);

            // GET /api/agents/{id}/scores (must be before /conversation)
            } else if (path.endsWith("/scores") && WebUtils.HTTP_METHOD_GET.equals(method)) {
                String agentId = extractId(path.replace("/scores", ""), WebUtils.API_AGENTS);
                if (denyAgentAccess(exchange, corsOrigin, username, agentId, agentScope)) return;
                handleGetScores(exchange, agentId, corsOrigin);

            // GET /api/agents/{id}/conversation
            } else if (path.endsWith("/conversation") && WebUtils.HTTP_METHOD_GET.equals(method)) {
                String agentId = extractId(path.replace("/conversation", ""), WebUtils.API_AGENTS);
                if (denyAgentAccess(exchange, corsOrigin, username, agentId, agentScope)) return;
                handleGetConversation(exchange, agentId, corsOrigin);

            // GET /api/agents/{id}/queue
            } else if (path.endsWith("/queue") && WebUtils.HTTP_METHOD_GET.equals(method)) {
                String agentId = extractId(path.replace("/queue", ""), WebUtils.API_AGENTS);
                if (denyAgentAccess(exchange, corsOrigin, username, agentId, agentScope)) return;
                handleGetQueue(exchange, agentId, corsOrigin);

            } else {
                WebUtils.sendJson(exchange, 404, WebUtils.errorJson("未找到"), corsOrigin);
            }
        } catch (IllegalArgumentException e) {
            // 非法标识符（含路径遍历序列）：明确返回 400，而不是 500 内部错误
            WebUtils.sendJson(exchange, 400, WebUtils.errorJson(e.getMessage() != null ? e.getMessage() : "非法标识符"), corsOrigin);
        } catch (WebUtils.RequestBodyTooLargeException e) {
            WebUtils.sendPayloadTooLarge(exchange, corsOrigin);
        } catch (Exception e) {
            logger.error("Agent API error", Map.of("error", e.getMessage()));
            WebUtils.sendJson(exchange, 500, WebUtils.internalErrorJson(), corsOrigin);
        }
    }

    private void handleList(HttpExchange exchange, String corsOrigin, java.util.List<String> agentScope)
            throws IOException {
        List<AgentDefinition> agents = agentRegistry.listAll();
        ArrayNode arr = WebUtils.MAPPER.createArrayNode();
        for (AgentDefinition agent : agents) {
            // FR-TM-R02：范围外的 Agent 不出现在列表中（服务端过滤，不依赖 UI 隐藏）
            if (agentScoped(agentScope, agent.getId())) continue;
            ObjectNode node = agentToJson(agent);
            node.put("queueSize", multiAgentService.getPendingMessageCount(agent.getId()));
            arr.add(node);
        }
        ObjectNode response = WebUtils.MAPPER.createObjectNode();
        response.set("agents", arr);
        WebUtils.sendJson(exchange, 200, response, corsOrigin);
    }

    /** 空范围 = 不受限；否则仅允许列表内 Agent。 */
    private static boolean agentScoped(java.util.List<String> agentScope, String agentId) {
        return !agentScope.isEmpty() && (agentId == null || !agentScope.contains(agentId));
    }

    /** FR-TM-R02：范围外 Agent 的查看/调用一律 403，并写审计事件。 */
    private boolean denyAgentAccess(HttpExchange exchange, String corsOrigin, String username,
                                    String agentId, java.util.List<String> agentScope) throws IOException {
        if (!agentScoped(agentScope, agentId)) return false;
        com.zl.ai.gladosclaw.security.AuditLog.denied("agent.access", username,
                String.valueOf(agentId), "outside role agents scope");
        WebUtils.sendJson(exchange, 403, WebUtils.errorJson("无权访问该智能体（角色 agents 范围限制）"), corsOrigin);
        return true;
    }

    /** FR-TM-R02：Agent 管理操作（创建/更新/删除）仅对未限定范围的用户开放。 */
    private boolean denyAgentManagement(HttpExchange exchange, String corsOrigin, String username,
                                        boolean agentScoped) throws IOException {
        if (!agentScoped) return false;
        com.zl.ai.gladosclaw.security.AuditLog.denied("agent.manage", username,
                exchange.getRequestURI().getPath(), "role agents scope is restricted");
        WebUtils.sendJson(exchange, 403, WebUtils.errorJson("受限 Agent 范围的用户不能管理智能体定义"), corsOrigin);
        return true;
    }

    private void handleGet(HttpExchange exchange, String agentId, String corsOrigin) throws IOException {
        AgentDefinition agent = agentRegistry.get(agentId);
        if (agent == null) {
            WebUtils.sendJson(exchange, 404, WebUtils.errorJson("智能体不存在"), corsOrigin);
            return;
        }
        ObjectNode node = agentToJson(agent);
        node.put("queueSize", multiAgentService.getPendingMessageCount(agentId));
        WebUtils.sendJson(exchange, 200, node, corsOrigin);
    }

    private void handleCreate(HttpExchange exchange, String corsOrigin) throws IOException {
        // 限定读取请求体（P1-03），避免超大 Body 导致内存放大
        JsonNode body = WebUtils.MAPPER.readTree(WebUtils.readRequestBodyLimited(exchange));
        String name = body.path("name").asText();
        String systemPrompt = body.path("systemPrompt").asText();

        if (name == null || name.isBlank()) {
            WebUtils.sendJson(exchange, 400, WebUtils.errorJson("名称不能为空"), corsOrigin);
            return;
        }

        // 名称格式校验：只允许中英文和数字，不能包含空格或特殊字符
        if (!isValidAgentName(name)) {
            WebUtils.sendJson(exchange, 400,
                    WebUtils.errorJson("名称只能包含中英文和数字，不能包含空格或特殊字符"), corsOrigin);
            return;
        }

        // 生成 ID
        String id = "agent-" + name.toLowerCase()
                .replaceAll("[^a-z0-9\\u4e00-\\u9fff]+", "-")
                .replaceAll("-+", "-")
                .replaceAll("^-|-$", "");
        if (agentRegistry.exists(id)) {
            id = id + "-" + java.util.UUID.randomUUID().toString().substring(0, 6);
        }

        AgentDefinition agent = AgentDefinition.builder(id, name,
                systemPrompt != null ? systemPrompt : "你是一个 AI 助手。")
                .description(body.path("description").asText(null))
                .model(body.path("model").asText(null))
                .provider(body.path("provider").asText(null))
                .status("idle")
                .build();

        // 工具白名单
        if (body.has("allowedTools") && body.get("allowedTools").isArray()) {
            List<String> tools = new ArrayList<>();
            body.get("allowedTools").forEach(t -> tools.add(t.asText()));
            agent.setAllowedTools(tools);
        }
        applyDefaultCapabilityPacks(agent, body);
        applyTags(agent, body);

        agentRegistry.create(agent);
        ObjectNode response = agentToJson(agent);
        WebUtils.sendJson(exchange, 201, response, corsOrigin);
    }

    private void handleUpdate(HttpExchange exchange, String agentId, String corsOrigin) throws IOException {
        AgentDefinition existing = agentRegistry.get(agentId);
        if (existing == null) {
            WebUtils.sendJson(exchange, 404, WebUtils.errorJson("智能体不存在"), corsOrigin);
            return;
        }

        JsonNode body = WebUtils.MAPPER.readTree(WebUtils.readRequestBodyLimited(exchange));
        if (body.has("name")) {
            String newName = body.path("name").asText();
            if (newName == null || newName.isBlank()) {
                WebUtils.sendJson(exchange, 400, WebUtils.errorJson("名称不能为空"), corsOrigin);
                return;
            }
            if (!isValidAgentName(newName)) {
                WebUtils.sendJson(exchange, 400,
                        WebUtils.errorJson("名称只能包含中英文和数字，不能包含空格或特殊字符"), corsOrigin);
                return;
            }
            existing.setName(newName);
        }
        if (body.has("description")) existing.setDescription(body.path("description").asText(null));
        if (body.has("systemPrompt")) existing.setSystemPrompt(body.path("systemPrompt").asText());
        if (body.has("model")) existing.setModel(body.path("model").asText(null));
        if (body.has("provider")) existing.setProvider(body.path("provider").asText(null));
        if (body.has("status")) existing.setStatus(body.path("status").asText());
        if (body.has("allowedTools") && body.get("allowedTools").isArray()) {
            List<String> tools = new ArrayList<>();
            body.get("allowedTools").forEach(t -> tools.add(t.asText()));
            existing.setAllowedTools(tools);
        }
        applyDefaultCapabilityPacks(existing, body);
        applyTags(existing, body);

        agentRegistry.update(existing);
        // 清除缓存的 RoleAgent，使其下次以新配置（模型等）重建
        if (multiAgentService != null) {
            boolean cleared = multiAgentService.invalidateRoleAgent(agentId);
            logger.info("Agent updated, RoleAgent cache invalidated",
                    Map.of("agentId", agentId, "model", existing.getModel(), "cleared", cleared));
        }
        WebUtils.sendJson(exchange, 200, agentToJson(existing), corsOrigin);
    }

    private void handleDelete(HttpExchange exchange, String agentId, String corsOrigin) throws IOException {
        if (!agentRegistry.exists(agentId)) {
            WebUtils.sendJson(exchange, 404, WebUtils.errorJson("智能体不存在"), corsOrigin);
            return;
        }
        if (multiAgentService != null) {
            multiAgentService.deleteAgent(agentId);
        } else {
            agentRegistry.delete(agentId);
        }
        WebUtils.sendJson(exchange, 200, WebUtils.successJson("智能体已删除"), corsOrigin);
    }

    private void handleMessage(HttpExchange exchange, String agentId, String corsOrigin) throws IOException {
        if (!agentRegistry.exists(agentId)) {
            WebUtils.sendJson(exchange, 404, WebUtils.errorJson("智能体不存在"), corsOrigin);
            return;
        }

        JsonNode body = WebUtils.MAPPER.readTree(WebUtils.readRequestBodyLimited(exchange));
        String message = body.path("message").asText();
        if (message == null || message.isBlank()) {
            WebUtils.sendJson(exchange, 400, WebUtils.errorJson("消息内容不能为空"), corsOrigin);
            return;
        }

        multiAgentService.sendMessageToAgent("web", agentId, message);
        ObjectNode response = WebUtils.MAPPER.createObjectNode();
        response.put("success", true);
        response.put("message", "消息已发送");
        WebUtils.sendJson(exchange, 200, response, corsOrigin);
    }

    private void handleSetOnline(HttpExchange exchange, String agentId, String corsOrigin) throws IOException {
        if (!agentRegistry.exists(agentId)) {
            WebUtils.sendJson(exchange, 404, WebUtils.errorJson("智能体不存在"), corsOrigin);
            return;
        }
        multiAgentService.setAgentOnline(agentId);
        WebUtils.sendJson(exchange, 200, WebUtils.successJson("已上线"), corsOrigin);
    }

    private void handleSetOffline(HttpExchange exchange, String agentId, String corsOrigin) throws IOException {
        if (!agentRegistry.exists(agentId)) {
            WebUtils.sendJson(exchange, 404, WebUtils.errorJson("智能体不存在"), corsOrigin);
            return;
        }
        multiAgentService.setAgentOffline(agentId);
        WebUtils.sendJson(exchange, 200, WebUtils.successJson("已离线"), corsOrigin);
    }

    private void handleGetScores(HttpExchange exchange, String agentId, String corsOrigin) throws IOException {
        var scores = multiAgentService.loadAgentScores();
        var record = scores.getOrCreate(agentId);
        ObjectNode resp = WebUtils.MAPPER.createObjectNode();
        resp.put("agentId", agentId);
        resp.put("averageScore", record.averageScore);
        resp.put("teamCount", record.teamCount);
        ObjectNode teamScores = WebUtils.MAPPER.createObjectNode();
        for (var e : record.teamScores.entrySet()) {
            teamScores.put(e.getKey(), e.getValue());
        }
        resp.set("teamScores", teamScores);

        // 查询当前所属团队的队内得分
        var teams = multiAgentService.getTeamRegistry().getTeamsForAgent(agentId);
        if (!teams.isEmpty()) {
            String currentTeam = teams.get(0).getId();
            resp.put("currentTeamScore", scores.getTeamScore(agentId, currentTeam));
            resp.put("currentTeamId", currentTeam);
        }

        WebUtils.sendJson(exchange, 200, resp, corsOrigin);
    }

    private void handleAbort(HttpExchange exchange, String agentId, String corsOrigin) throws IOException {
        boolean ok = multiAgentService.abortAgent(agentId);
        WebUtils.sendJson(exchange, 200,
                WebUtils.successJson(ok ? "已中止" : "该 agent 未在活跃状态"), corsOrigin);
    }

    private void handleGetQueue(HttpExchange exchange, String agentId, String corsOrigin) throws IOException {
        if (!agentRegistry.exists(agentId)) {
            WebUtils.sendJson(exchange, 404, WebUtils.errorJson("智能体不存在"), corsOrigin);
            return;
        }

        List<AgentMessageQueue.QueuedMessage> pending = multiAgentService.getPendingMessages(agentId);
        ArrayNode arr = WebUtils.MAPPER.createArrayNode();
        for (AgentMessageQueue.QueuedMessage msg : pending) {
            ObjectNode node = WebUtils.MAPPER.createObjectNode();
            node.put("messageId", msg.getMessageId());
            node.put("senderAgentId", msg.getSenderAgentId() != null ? msg.getSenderAgentId() : "system");
            node.put("content", msg.getContent());
            node.put("timestamp", msg.getTimestamp());
            arr.add(node);
        }
        ObjectNode response = WebUtils.MAPPER.createObjectNode();
        response.set("messages", arr);
        response.put("queueSize", pending.size());
        WebUtils.sendJson(exchange, 200, response, corsOrigin);
    }

    private void applyDefaultCapabilityPacks(com.zl.ai.gladosclaw.multiagent.AgentDefinition agent, JsonNode body) {
        if (!body.path("defaultCapabilityPacks").isArray()) return;
        List<String> ids = new ArrayList<>();
        body.path("defaultCapabilityPacks").forEach(node -> {
            String id = node.asText("");
            if (!id.matches("[a-z0-9-]{2,32}")) throw new IllegalArgumentException("能力包 id 非法");
            ids.add(id);
        });
        if (ids.stream().distinct().count() != ids.size() || ids.size() > 3) {
            throw new IllegalArgumentException("专家默认能力包最多 3 个且不重复");
        }
        agent.setDefaultCapabilityPacks(ids);
    }

    /**
     * 读取请求体中的标签数组并写入 {@code metadata.tags}。
     * 归一化（去空白/去重/数量与长度上限）由 {@link AgentDefinition#setTags} 负责。
     */
    private void applyTags(AgentDefinition agent, JsonNode body) {
        if (body == null || !body.has("tags") || !body.get("tags").isArray()) return;
        List<String> tags = new ArrayList<>();
        body.get("tags").forEach(node -> tags.add(node.asText("")));
        agent.setTags(tags);
    }

    private static List<String> tagsOf(AgentDefinition agent) {
        return agent.getTags();
    }

    private ObjectNode agentToJson(AgentDefinition agent) {
        ObjectNode node = WebUtils.MAPPER.createObjectNode();
        node.put("id", agent.getId());
        node.put("name", agent.getName());
        node.put("description", agent.getDescription() != null ? agent.getDescription() : "");
        node.put("provider", agent.getProvider() != null ? agent.getProvider() : "");
        node.put("model", agent.getModel() != null ? agent.getModel() : "");
        node.put("systemPrompt", agent.getSystemPrompt() != null ? agent.getSystemPrompt() : "");
        node.put("workspacePath", agent.getWorkspacePath() != null ? agent.getWorkspacePath() : "");
        node.put("status", agent.getStatus() != null ? agent.getStatus() : "idle");
        node.put("createdAt", agent.getCreatedAt());
        node.put("updatedAt", agent.getUpdatedAt());

        // 专家身份能力声明：主对话角色选择器依据这两个字段决定可选状态
        boolean promptConfigured = agent.getSystemPrompt() != null && !agent.getSystemPrompt().isBlank();
        node.put("promptConfigured", promptConfigured);
        node.put("availableForIdentityChat", promptConfigured && !"offline".equals(agent.getStatus()));
        // 配置版本：专家 Prompt 变更后用于区分历史消息与新消息使用的配置边界
        node.put("configVersion", String.valueOf(agent.getUpdatedAt()));

        // 标签（§6.4 高级）：存于 metadata.tags，供选择器搜索与卡片展示
        ArrayNode tagsArr = WebUtils.MAPPER.createArrayNode();
        for (String tag : tagsOf(agent)) {
            tagsArr.add(tag);
        }
        node.set("tags", tagsArr);

        node.put("averageScore", multiAgentService.loadAgentScores().getAverageScore(agent.getId()));

        ArrayNode toolsArr = WebUtils.MAPPER.createArrayNode();
        if (agent.getAllowedTools() != null) {
            agent.getAllowedTools().forEach(toolsArr::add);
        }
        node.set("allowedTools", toolsArr);
        return node;
    }

    /**
     * 获取智能体的对话历史（发送的消息 + 收到的回复 + 团队交流记录）。
     */
    private void handleGetConversation(HttpExchange exchange, String agentId, String corsOrigin) throws IOException {
        if (!agentRegistry.exists(agentId)) {
            WebUtils.sendJson(exchange, 404, WebUtils.errorJson("智能体不存在"), corsOrigin);
            return;
        }

        AgentDefinition agent = agentRegistry.get(agentId);
        ObjectNode response = WebUtils.MAPPER.createObjectNode();
        response.put("agentId", agentId);
        response.put("agentName", agent.getName());

        // 待处理消息
        List<AgentMessageQueue.QueuedMessage> pending = multiAgentService.getPendingMessages(agentId);
        response.put("pendingCount", pending.size());
        ArrayNode pendingArr = WebUtils.MAPPER.createArrayNode();
        for (AgentMessageQueue.QueuedMessage msg : pending) {
            ObjectNode mn = WebUtils.MAPPER.createObjectNode();
            mn.put("messageId", msg.getMessageId());
            mn.put("from", msg.getSenderAgentId() != null ? msg.getSenderAgentId() : "system");
            mn.put("content", msg.getContent());
            mn.put("timestamp", msg.getTimestamp());
            pendingArr.add(mn);
        }
        response.set("pending", pendingArr);

        // 团队交流历史
        java.util.List<com.zl.ai.gladosclaw.multiagent.MultiAgentService.TeamMessage> history =
                multiAgentService.getAgentHistory(agentId);
        ArrayNode historyArr = WebUtils.MAPPER.createArrayNode();
        for (com.zl.ai.gladosclaw.multiagent.MultiAgentService.TeamMessage tm : history) {
            ObjectNode hm = WebUtils.MAPPER.createObjectNode();
            hm.put("agentId", tm.agentId);
            hm.put("agentName", tm.agentName);
            hm.put("content", tm.content);
            hm.put("timestamp", tm.timestamp);
            hm.put("direction", tm.direction);
            historyArr.add(hm);
        }
        response.set("history", historyArr);

        WebUtils.sendJson(exchange, 200, response, corsOrigin);
    }

    /**
     * 从路径中提取标识符，并强制安全字符集校验（防路径遍历）。
     *
     * @param path   HTTP 路径
     * @param prefix 路由前缀（如 /api/agents）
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

    /**
     * 校验智能体名称：只允许中英文和数字，不能包含空格或特殊字符。
     * 与前端失焦校验规则保持一致。
     */
    private boolean isValidAgentName(String name) {
        return name != null && name.matches("[\\u4e00-\\u9fa5A-Za-z0-9]+");
    }
}
