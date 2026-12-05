package com.zl.ai.gladosclaw.web.handler;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;
import com.zl.ai.gladosclaw.agent.AgentRuntime;
import com.zl.ai.gladosclaw.agent.TurnRegistry;
import com.zl.ai.gladosclaw.config.Config;
import com.zl.ai.gladosclaw.team.TeamSessionStore;
import com.zl.ai.gladosclaw.web.SecurityMiddleware;
import com.zl.ai.gladosclaw.web.WebUtils;
import lombok.RequiredArgsConstructor;

import java.io.IOException;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;

/**
 * 会话当前执行轮次查询接口（{@code GET /api/turns/current}）。
 *
 * <p>主对话状态栏只展示当前轮次的计划、子代理和后台任务，因此前端需要服务端给出
 * 稳定的 {@code turnId} / {@code rootExecutionId}，而不是按任务创建时间或页面顺序推断。
 * 页面刷新后也通过该接口恢复当前轮次。</p>
 *
 * <p>契约要点：</p>
 * <ul>
 *   <li>会话没有轮次时返回 {@code hasTurn=false} 的空轮次（HTTP 200），不是错误；</li>
 *   <li>轮次终态一旦产生即固定，不会因为再次查询而回到运行中；</li>
 *   <li>会话不存在或调用方无权查看时返回显式错误码，前端据此保留已知状态并提示重试。</li>
 * </ul>
 */
@RequiredArgsConstructor
public class TurnHandler {

    private final Config config;
    private final AgentRuntime agentRuntime;
    private final SecurityMiddleware security;
    private final TeamSessionStore teamSessionStore;

    public void handle(HttpExchange exchange) throws IOException {
        if (!security.preCheck(exchange)) return;
        String cors = config.getGateway().getCorsOrigin();
        String path = exchange.getRequestURI().getPath();
        if (!WebUtils.HTTP_METHOD_GET.equals(exchange.getRequestMethod())) {
            WebUtils.sendJson(exchange, 405, WebUtils.errorJson("Method not allowed"), cors);
            return;
        }
        if (!(WebUtils.API_TURNS + "/current").equals(path)) {
            WebUtils.sendNotFound(exchange, cors);
            return;
        }
        String sessionId = queryParam(exchange, "sessionId");
        if (sessionId == null || sessionId.isBlank()) {
            WebUtils.sendJson(exchange, 400, WebUtils.errorJson("sessionId 不能为空"), cors);
            return;
        }
        if (!authorizeSession(exchange, sessionId, cors)) return;

        exchange.getResponseHeaders().set(WebUtils.HEADER_CACHE_CONTROL, "no-store, no-cache, must-revalidate");
        ObjectNode result = WebUtils.MAPPER.createObjectNode();
        result.put("schemaVersion", "1");
        result.put("sessionId", sessionId);
        TurnRegistry.TurnSnapshot turn = agentRuntime == null || agentRuntime.getTurnRegistry() == null
                ? null : agentRuntime.getTurnRegistry().current(sessionId);
        if (turn == null) {
            // 无轮次是正常状态：前端据此显示“无任务”，不得提示加载失败。
            result.put("hasTurn", false);
            result.put("state", "NONE");
            WebUtils.sendJson(exchange, 200, result, cors);
            return;
        }
        result.put("hasTurn", true);
        result.put("turnId", turn.turnId());
        result.put("rootExecutionId", turn.rootExecutionId());
        result.put("state", turn.state());
        result.put("running", TurnRegistry.STATE_RUNNING.equals(turn.state()));
        result.put("terminal", turn.terminal());
        result.put("startedAt", turn.startedAt());
        result.put("updatedAt", turn.updatedAt());
        result.put("endedAt", turn.endedAt());
        WebUtils.sendJson(exchange, 200, result, cors);
    }

    /** 与聊天接口保持同一会话授权语义：团队模式下不可查看的会话不能暴露轮次归属。 */
    private boolean authorizeSession(HttpExchange exchange, String sessionId, String cors) throws IOException {
        if (teamSessionStore == null || !config.getTeam().isEnabled()) return true;
        String user = security.currentUsername(exchange);
        if (user == null || user.isBlank()) {
            WebUtils.sendJson(exchange, 403, WebUtils.errorJson("团队身份不可用"), cors);
            return false;
        }
        if (!teamSessionStore.canView(sessionId, user, config.getTeam())) {
            WebUtils.sendJson(exchange, 403, WebUtils.errorJson("无权访问该会话"), cors);
            return false;
        }
        return true;
    }

    private static String queryParam(HttpExchange exchange, String name) {
        String query = exchange.getRequestURI().getRawQuery();
        if (query == null || query.isBlank()) return null;
        for (String pair : query.split("&")) {
            int idx = pair.indexOf('=');
            if (idx > 0 && name.equals(URLDecoder.decode(pair.substring(0, idx), StandardCharsets.UTF_8))) {
                return URLDecoder.decode(pair.substring(idx + 1), StandardCharsets.UTF_8);
            }
        }
        return null;
    }
}
