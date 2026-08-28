package com.zl.ai.gladosclaw.web.handler;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;
import com.zl.ai.gladosclaw.config.Config;
import com.zl.ai.gladosclaw.config.GatewayConfig;
import com.zl.ai.gladosclaw.logger.GladosClawLogger;
import com.zl.ai.gladosclaw.web.SecurityMiddleware;
import com.zl.ai.gladosclaw.web.WebUtils;
import com.zl.ai.gladosclaw.web.session.AuthSessionStore;

import java.io.IOException;
import java.util.Map;

/**
 * 处理认证相关 API（/api/auth/login、/api/auth/check、/api/auth/logout）。
 *
 * <p>登录成功签发随机高熵不透明会话。浏览器使用 HttpOnly Cookie + CSRF secret，
 * 服务端仅保存二者哈希；非浏览器客户端可显式请求 Bearer 模式。</p>
 */
public class AuthHandler {

    private static final GladosClawLogger logger = GladosClawLogger.getLogger("web");

    private final Config config;
    private final SecurityMiddleware security;
    private final AuthSessionStore sessionStore;

    /**
     * 构造 AuthHandler，注入全局配置、安全中间件与会话存储。
     */
    public AuthHandler(Config config, SecurityMiddleware security, AuthSessionStore sessionStore) {
        this.config = config;
        this.security = security;
        this.sessionStore = sessionStore;
    }

    /**
     * 入口路由：处理 CORS 预检后，按请求路径分发。
     */
    public void handle(HttpExchange exchange) throws IOException {
        try {
            // Auth 端点只做 CORS 预检，不强制认证
            if (security.handleCorsPreFlight(exchange)) return;

            String path = exchange.getRequestURI().getPath();
            String method = exchange.getRequestMethod();
            String corsOrigin = config.getGateway().getCorsOrigin();

            if ("/api/auth/check".equals(path) && WebUtils.HTTP_METHOD_GET.equals(method)) {
                handleAuthCheck(exchange, corsOrigin);
            } else if ("/api/auth/login".equals(path) && WebUtils.HTTP_METHOD_POST.equals(method)) {
                handleAuthLogin(exchange, corsOrigin);
            } else if ("/api/auth/logout".equals(path) && WebUtils.HTTP_METHOD_DELETE.equals(method)) {
                handleAuthLogout(exchange, corsOrigin);
            } else {
                WebUtils.sendJson(exchange, 404, WebUtils.errorJson("Not Found"), corsOrigin);
            }
        } catch (Exception e) {
            logger.error("Auth handler error", Map.of("error", e.getMessage()));
            WebUtils.sendJson(exchange, 500, WebUtils.errorJson("Internal error"),
                    config.getGateway().getCorsOrigin());
        }
    }

    /**
     * 检查当前请求是否已通过认证。
     * 若认证未启用，直接返回 authenticated=true；否则委托 SecurityMiddleware 校验 Token。
     */
    private void handleAuthCheck(HttpExchange exchange, String corsOrigin) throws IOException {
        GatewayConfig gatewayConfig = config.getGateway();
        if (!gatewayConfig.isAuthEnabled()) {
            ObjectNode result = WebUtils.MAPPER.createObjectNode();
            result.put("authenticated", true);
            result.put("authEnabled", false);
            WebUtils.sendJson(exchange, 200, result, corsOrigin);
            return;
        }
        // checkAuth 失败时会自动发送 401 响应
        if (security.checkAuth(exchange)) {
            ObjectNode result = WebUtils.MAPPER.createObjectNode();
            result.put("authenticated", true);
            result.put("authEnabled", true);
            WebUtils.sendJson(exchange, 200, result, corsOrigin);
        }
    }

    /**
     * 处理登录请求：校验用户名/密码，成功则签发随机不透明会话。
     * 认证未启用时直接返回成功。
     */
    private void handleAuthLogin(HttpExchange exchange, String corsOrigin) throws IOException {
        GatewayConfig gatewayConfig = config.getGateway();
        if (!gatewayConfig.isAuthEnabled()) {
            ObjectNode result = WebUtils.MAPPER.createObjectNode();
            result.put("success", true);
            result.put("message", "Authentication not enabled");
            WebUtils.sendJson(exchange, 200, result, corsOrigin);
            return;
        }

        String ip = security.clientIp(exchange);

        // P1-AUTH-02：登录防爆破——失败次数过多时返回 429
        if (!security.checkLoginAllowed(ip)) {
            long remaining = security.loginLockoutRemainingMs(ip);
            ObjectNode result = WebUtils.MAPPER.createObjectNode();
            result.put("error", "登录尝试过于频繁，请稍后再试");
            result.put("lockoutRemainingMs", remaining);
            WebUtils.sendJson(exchange, 429, result, corsOrigin);
            return;
        }

        String body = WebUtils.readRequestBodyLimited(exchange);
        JsonNode json = WebUtils.MAPPER.readTree(body);
        String username = json.path("username").asText("");
        String password = json.path("password").asText("");

        if (gatewayConfig.getUsername().equals(username)
                && gatewayConfig.verifyPassword(password)) {
            security.recordLoginSuccess(ip);
            ObjectNode result = WebUtils.MAPPER.createObjectNode();
            result.put("success", true);
            if ("bearer".equalsIgnoreCase(exchange.getRequestHeaders().getFirst(WebUtils.HEADER_AUTH_MODE))) {
                // Explicit compatibility path for CLI/API clients. Browser clients never receive a JS-readable token.
                result.put("token", sessionStore.create(username));
            } else {
                AuthSessionStore.BrowserSession browserSession = sessionStore.createBrowserSession(username);
                setBrowserSessionCookies(exchange, browserSession, gatewayConfig);
            }
            WebUtils.sendJson(exchange, 200, result, corsOrigin);
        } else {
            security.recordLoginFailure(ip);
            logger.warn("Login failed", Map.of("username", username, "ip", ip));
            WebUtils.sendJson(exchange, 401, WebUtils.errorJson("Invalid username or password"), corsOrigin);
        }
    }

    /**
     * 处理注销请求：撤销当前认证会话，并清理浏览器 Cookie。
     */
    private void handleAuthLogout(HttpExchange exchange, String corsOrigin) throws IOException {
        GatewayConfig gatewayConfig = config.getGateway();
        if (!gatewayConfig.isAuthEnabled()) {
            WebUtils.sendJson(exchange, 200, WebUtils.successJson("Authentication not enabled"), corsOrigin);
            return;
        }

        if (!security.checkAuth(exchange)) {
            return;
        }
        sessionStore.revoke(security.currentSessionToken(exchange));
        clearBrowserSessionCookies(exchange);
        logger.info("User logged out", Map.of("ip", security.clientIp(exchange)));
        WebUtils.sendJson(exchange, 200, WebUtils.successJson("已退出登录"), corsOrigin);
    }

    private void setBrowserSessionCookies(HttpExchange exchange, AuthSessionStore.BrowserSession session,
                                          GatewayConfig gatewayConfig) {
        long maxAgeSeconds = Math.max(1L, gatewayConfig.getSessionTimeoutMinutes()) * 60L;
        String maxAge = "; Max-Age=" + Math.min(maxAgeSeconds, Integer.MAX_VALUE);
        exchange.getResponseHeaders().add(WebUtils.HEADER_SET_COOKIE,
                WebUtils.COOKIE_SESSION + "=" + session.token() + "; Path=/; HttpOnly; SameSite=Strict" + maxAge);
        exchange.getResponseHeaders().add(WebUtils.HEADER_SET_COOKIE,
                WebUtils.COOKIE_CSRF + "=" + session.csrfToken() + "; Path=/; SameSite=Strict" + maxAge);
    }

    private void clearBrowserSessionCookies(HttpExchange exchange) {
        exchange.getResponseHeaders().add(WebUtils.HEADER_SET_COOKIE,
                WebUtils.COOKIE_SESSION + "=; Path=/; HttpOnly; SameSite=Strict; Max-Age=0");
        exchange.getResponseHeaders().add(WebUtils.HEADER_SET_COOKIE,
                WebUtils.COOKIE_CSRF + "=; Path=/; SameSite=Strict; Max-Age=0");
    }
}
