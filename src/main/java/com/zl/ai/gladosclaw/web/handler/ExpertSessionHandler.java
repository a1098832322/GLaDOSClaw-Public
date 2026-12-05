package com.zl.ai.gladosclaw.web.handler;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;
import com.zl.ai.gladosclaw.config.Config;
import com.zl.ai.gladosclaw.config.TeamConfig;
import com.zl.ai.gladosclaw.logger.GladosClawLogger;
import com.zl.ai.gladosclaw.multiagent.ExpertIdentityService;
import com.zl.ai.gladosclaw.security.AuditLog;
import com.zl.ai.gladosclaw.session.Session;
import com.zl.ai.gladosclaw.session.SessionManager;
import com.zl.ai.gladosclaw.session.SessionMetadata;
import com.zl.ai.gladosclaw.team.TeamSessionStore;
import com.zl.ai.gladosclaw.web.SecurityMiddleware;
import com.zl.ai.gladosclaw.web.WebUtils;

import java.io.IOException;
import java.util.Map;

/**
 * 专家会话入口 API（需求 §12.3、§6.5）。
 *
 * <p>POST /api/expert-sessions — 从专家团页面进入主对话：校验专家状态与用户权限后，
 * 恢复该专家最近的 Web 会话（resume=true，默认）或创建新会话，并完成专家身份绑定。
 * 失败时明确报错，调用方留在专家团页面。</p>
 *
 * <p><strong>会话资源授权（验收 P0）</strong>：本入口不能成为绕过
 * {@code /api/sessions}、{@code /api/chat} 授权的旁路。</p>
 * <ul>
 *   <li>团队模式（团队启用且已配置成员）下，创建会话时<b>立即</b>用经认证的 actor
 *       登记归属，消除"已创建但未归属"的窗口——否则任何人抢先发一条消息就会成为所有者；</li>
 *   <li>恢复查询只接受"当前用户可写"的会话；团队模式下还要求该会话<b>已有归属记录</b>，
 *       缺记录一律不恢复（fail closed），不能只凭同一个 expertId 认领任意用户会话；</li>
 *   <li>身份重绑定前再复核一次写权限，双保险；</li>
 *   <li>新建会话绑定失败时撤销归属登记并删除刚建的空会话，不留半成品。</li>
 * </ul>
 */
public class ExpertSessionHandler {

    private static final GladosClawLogger logger = GladosClawLogger.getLogger("web");

    private final Config config;
    private final SecurityMiddleware security;
    private final SessionManager sessionManager;
    private final ExpertIdentityService expertIdentityService;
    /** 会话归属登记；为空表示不启用团队资源授权（单用户/测试）。 */
    private final TeamSessionStore teamSessionStore;

    public ExpertSessionHandler(Config config, SecurityMiddleware security, SessionManager sessionManager,
                                ExpertIdentityService expertIdentityService) {
        this(config, security, sessionManager, expertIdentityService, null);
    }

    public ExpertSessionHandler(Config config, SecurityMiddleware security, SessionManager sessionManager,
                                ExpertIdentityService expertIdentityService, TeamSessionStore teamSessionStore) {
        this.config = config;
        this.security = security;
        this.sessionManager = sessionManager;
        this.expertIdentityService = expertIdentityService;
        this.teamSessionStore = teamSessionStore;
    }

    public void handle(HttpExchange exchange) throws IOException {
        if (!security.preCheck(exchange)) return;
        String corsOrigin = config.getGateway().getCorsOrigin();
        try {
            if (!"POST".equalsIgnoreCase(exchange.getRequestMethod())) {
                WebUtils.sendJson(exchange, 405, WebUtils.errorJson("不支持的请求方法"), corsOrigin);
                return;
            }
            handleCreateOrResume(exchange, corsOrigin);
        } catch (WebUtils.RequestBodyTooLargeException e) {
            WebUtils.sendPayloadTooLarge(exchange, corsOrigin);
        } catch (Exception e) {
            logger.error("Expert session API error", Map.of("error", String.valueOf(e.getMessage())));
            WebUtils.sendJson(exchange, 500, WebUtils.internalErrorJson(), corsOrigin);
        }
    }

    private void handleCreateOrResume(HttpExchange exchange, String corsOrigin) throws IOException {
        JsonNode body = WebUtils.MAPPER.readTree(WebUtils.readRequestBodyLimited(exchange));
        String expertId = body.path("expertId").asText("").trim();
        boolean resume = !body.has("resume") || body.path("resume").asBoolean(true);
        String source = body.path("source").asText("").trim();
        if (expertId.isBlank()) {
            WebUtils.sendJson(exchange, 400, WebUtils.errorJson("expertId 不能为空"), corsOrigin);
            return;
        }
        String username = security.currentUsername(exchange);
        boolean teamMode = teamAuthorizationActive();
        if (teamMode && (username == null || username.isBlank())) {
            // 团队模式下没有可用的认证身份就无法登记归属，也就无法安全地创建/恢复会话
            AuditLog.denied("expert.session.enter", username, expertId, "TEAM_IDENTITY_REQUIRED");
            WebUtils.sendJson(exchange, 403, WebUtils.errorJson("团队身份不可用"), corsOrigin);
            return;
        }

        // 权限与专家状态校验失败 → 留在专家团并显示原因（§6.5）
        ExpertIdentityService.Resolution resolution = expertIdentityService.resolve(expertId, username);
        if (resolution.unavailable()) {
            AuditLog.denied("expert.session.enter", username, expertId, resolution.detail());
            WebUtils.sendJson(exchange, 409, WebUtils.errorJson("无法与该专家对话：" + resolution.detail()), corsOrigin);
            return;
        }
        ExpertIdentityService.ExpertView expert = resolution.view();

        String sessionKey = resume ? findResumableExpertWebSession(expertId, username) : null;
        boolean created = sessionKey == null;
        if (created) {
            sessionKey = newSessionKey();
            // 创建即登记归属：先登记再绑定，避免"已创建但未归属"窗口被他人抢占
            if (teamMode) {
                teamSessionStore.ensure(sessionKey, username);
            }
        } else if (!canResume(sessionKey, username)) {
            // 恢复路径的二次复核（查询已经过滤过，这里防并发下的状态变化）
            AuditLog.denied("expert.session.resume", username, sessionKey, "SESSION_NOT_WRITABLE");
            WebUtils.sendJson(exchange, 403, WebUtils.errorJson("无权访问该会话"), corsOrigin);
            return;
        }

        // 服务端完成绑定：不信任前端传来的 prompt/工具/模型（§12.2）
        ExpertIdentityService.BindResult bind = expertIdentityService.bindExpert(
                sessionKey, expertId, username,
                source != null && !source.isBlank() ? source : SessionMetadata.CREATED_FROM_EXPERT_CARD);
        if (!bind.success()) {
            if (created) rollbackCreatedSession(sessionKey, teamMode);
            WebUtils.sendJson(exchange, 409, WebUtils.errorJson("无法绑定专家身份：" + bind.error()), corsOrigin);
            return;
        }
        if (created) {
            // 新会话立即落盘，前端刷新/切换会话列表时可见
            sessionManager.save(sessionManager.getOrCreate(sessionKey));
        }
        logger.info("Expert session entry", Map.of(
                "session", sessionKey, "expert", expertId, "created", String.valueOf(created)));

        ObjectNode response = WebUtils.MAPPER.createObjectNode();
        response.put("sessionKey", sessionKey);
        response.put("expertId", expert.expertId());
        response.put("expertName", expert.name());
        response.put("conversationGroup", bind.conversationGroup());
        response.put("identityBound", true);
        response.put("created", created);
        WebUtils.sendJson(exchange, 200, response, corsOrigin);
    }

    /**
     * 团队资源授权是否生效。
     *
     * <p>与 {@code TeamSessionStore} 内部的 {@code enabled(config)} 保持同一判据：
     * 团队关闭或未配置成员时不做会话归属约束（单用户部署不假装多用户隔离）。</p>
     */
    private boolean teamAuthorizationActive() {
        TeamConfig team = config.getTeam();
        return teamSessionStore != null && team != null && team.isEnabled()
                && team.getUsers() != null && !team.getUsers().isEmpty();
    }

    /**
     * 找该专家最近可恢复的 Web 会话（§13.2 恢复已有专家会话，不重复创建）。
     *
     * <p>团队模式下额外要求：会话已有归属记录且当前用户可写。缺归属记录的会话一律
     * 不恢复——不能只凭同一个 expertId 认领一个不知道属于谁的会话。</p>
     */
    private String findResumableExpertWebSession(String expertId, String username) {
        String latest = null;
        long latestUpdated = -1;
        for (String key : sessionManager.getSessionKeys()) {
            if (!key.startsWith("web:")) continue;
            if (!canResume(key, username)) continue;
            Session session = sessionManager.getOrCreate(key);
            SessionMetadata meta = session.getMetadata();
            if (meta == null || !expertId.equals(meta.getExpertId())) continue;
            long updated = session.getUpdated() != null ? session.getUpdated().toEpochMilli() : 0L;
            if (updated > latestUpdated) {
                latestUpdated = updated;
                latest = key;
            }
        }
        return latest;
    }

    /** 当前用户能否恢复该会话：团队模式下要求已有归属记录且可写。 */
    private boolean canResume(String sessionKey, String username) {
        if (!teamAuthorizationActive()) return true;
        if (teamSessionStore.get(sessionKey) == null) return false;
        return teamSessionStore.canWrite(sessionKey, username, config.getTeam());
    }

    /** 绑定失败时的补偿：撤销归属登记并删除刚建的空会话，不留半成品。 */
    private void rollbackCreatedSession(String sessionKey, boolean teamMode) {
        try {
            if (teamMode) teamSessionStore.remove(sessionKey);
            sessionManager.deleteSession(sessionKey);
        } catch (RuntimeException e) {
            logger.warn("Failed to roll back expert session after bind failure", Map.of(
                    "session", sessionKey,
                    "error", e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage()));
        }
    }

    private String newSessionKey() {
        String key;
        do {
            key = "web:" + System.currentTimeMillis();
        } while (sessionManager.getSessionKeys().contains(key));
        return key;
    }
}
