package com.zl.ai.gladosclaw.web;

import com.sun.net.httpserver.HttpExchange;
import com.zl.ai.gladosclaw.config.Config;
import com.zl.ai.gladosclaw.config.GatewayConfig;
import com.zl.ai.gladosclaw.logger.GladosClawLogger;
import com.zl.ai.gladosclaw.web.session.AuthSessionStore;

import java.io.IOException;
import java.net.InetAddress;
import java.util.Deque;
import java.util.LinkedList;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 安全中间件，提供 CORS 预检、认证（HttpOnly Cookie 或 Bearer 会话 Token）与限流能力。
 *
 * <p>认证：浏览器使用 HttpOnly Cookie，并在修改请求上验证服务端保存的 CSRF secret；
 * {@code Authorization: Bearer &lt;opaque-token&gt;} 保留给显式选择 Bearer 模式的非浏览器客户端。
 * 所有会话凭证均由 {@link AuthSessionStore} 以哈希形式保存。</p>
 *
 * <p>限流（P1-AUTH-02 整改）：保留全局计数器；新增按客户端 IP 的滑动窗口限流与
 * 登录失败指数防爆破（每 IP 15 分钟内最多 5 次失败）。</p>
 */
public class SecurityMiddleware {

    private static final GladosClawLogger logger = GladosClawLogger.getLogger("web");

    /** 登录防爆破：失败次数窗口（毫秒） */
    private static final long LOGIN_WINDOW_MS = 15 * 60_000;
    /** 登录防爆破：窗口内最大失败次数 */
    private static final int LOGIN_MAX_FAILURES = 5;

    /** per-IP 滑动窗口条目上限，超出做摊销清理 */
    private static final int MAX_IP_ENTRIES = 10000;

    private final Config config;
    private final AuthSessionStore sessionStore;

    // ---- per-IP 滑动窗口限流（P1-AUTH-02） ----
    private final ConcurrentHashMap<String, Deque<Long>> perIpWindows = new ConcurrentHashMap<>();

    // ---- 登录防爆破（P1-AUTH-02） ----
    private final ConcurrentHashMap<String, Deque<Long>> loginFailures = new ConcurrentHashMap<>();

    /**
     * 兼容构造：不注入会话存储（此时 Bearer 会话不可用，仅 Basic 回退）。
     */
    public SecurityMiddleware(Config config) {
        this(config, new AuthSessionStore(
                toMillis(config.getGateway().getSessionTimeoutMinutes(), 720),
                toMillis(config.getGateway().getSessionIdleTimeoutMinutes(), 60)));
    }

    /**
     * 完整构造：注入会话存储。
     */
    public SecurityMiddleware(Config config, AuthSessionStore sessionStore) {
        this.config = config;
        this.sessionStore = sessionStore;
    }

    private static long toMillis(int minutes, int fallback) {
        if (minutes <= 0) {
            minutes = fallback;
        }
        return minutes * 60_000L;
    }

    /**
     * 统一前置检查：CORS 预检 → 认证 → 速率限制。
     *
     * @return true 表示所有检查通过，false 表示已拦截（已发送响应）
     */
    public boolean preCheck(HttpExchange exchange) throws IOException {
        if (handleCorsPreFlight(exchange)) return false;
        if (!checkAuth(exchange)) return false;
        if (!checkRateLimit(exchange)) return false;
        return true;
    }

    /**
     * 处理 CORS 预检请求（OPTIONS）。
     *
     * @return true 表示是 OPTIONS 请求且已处理
     */
    public boolean handleCorsPreFlight(HttpExchange exchange) throws IOException {
        if (WebUtils.HTTP_METHOD_OPTIONS.equals(exchange.getRequestMethod())) {
            String corsOrigin = config.getGateway().getCorsOrigin();
            exchange.getResponseHeaders().set(WebUtils.HEADER_CORS, corsOrigin);
            exchange.getResponseHeaders().set(WebUtils.HEADER_CORS_HEADERS, WebUtils.HEADER_CORS_HEADERS_VALUE);
            exchange.getResponseHeaders().set(WebUtils.HEADER_CORS_METHODS, WebUtils.HEADER_CORS_METHODS_VALUE);
            exchange.sendResponseHeaders(204, -1);
            return true;
        }
        return false;
    }

    /**
     * 检查认证。
     *
     * @return true 表示认证通过（或未启用认证），false 表示认证失败（已发送 401 响应）
     */
    public boolean checkAuth(HttpExchange exchange) throws IOException {
        GatewayConfig gatewayConfig = config.getGateway();
        if (!config.isAuthEnabled()) {
            return true;
        }

        String authHeader = exchange.getRequestHeaders().getFirst(WebUtils.HEADER_AUTHORIZATION);
        if (authHeader != null && authHeader.startsWith("Bearer ")) {
            // Bearer mode is intended for non-browser API clients and is not CSRF-vulnerable.
            String token = authHeader.substring("Bearer ".length()).trim();
            Optional<String> user = sessionStore.validate(token);
            if (user.isPresent()) {
                return true;
            }
            logger.warn("Session authentication failed", Map.of("ip", clientIp(exchange)));
            sendAuthChallenge(exchange);
            return false;
        }

        if (authHeader != null) {
            sendAuthChallenge(exchange);
            return false;
        }

        String sessionToken = WebUtils.cookieValue(exchange, WebUtils.COOKIE_SESSION);
        if (sessionToken == null) {
            sendAuthChallenge(exchange);
            return false;
        }
        if (requiresCsrfProtection(exchange)
                && !sessionStore.validateCsrfToken(sessionToken,
                exchange.getRequestHeaders().getFirst(WebUtils.HEADER_CSRF_TOKEN))) {
            sendCsrfForbidden(exchange);
            return false;
        }
        if (sessionStore.validate(sessionToken).isPresent()) {
            return true;
        }
        logger.warn("Cookie session authentication failed", Map.of("ip", clientIp(exchange)));
        sendAuthChallenge(exchange);
        return false;
    }

    /** Returns the raw session credential for logout after authentication succeeds. */
    public String currentSessionToken(HttpExchange exchange) {
        String authHeader = exchange.getRequestHeaders().getFirst(WebUtils.HEADER_AUTHORIZATION);
        if (authHeader != null && authHeader.startsWith("Bearer ")) {
            return authHeader.substring("Bearer ".length()).trim();
        }
        return WebUtils.cookieValue(exchange, WebUtils.COOKIE_SESSION);
    }

    /** Returns the authenticated identity used by the optional team layer. */
    public String currentUsername(HttpExchange exchange) {
        if (!config.isAuthEnabled()) return "owner";
        return sessionStore.validate(currentSessionToken(exchange)).orElse("");
    }

    private boolean requiresCsrfProtection(HttpExchange exchange) {
        String method = exchange.getRequestMethod();
        return WebUtils.HTTP_METHOD_POST.equals(method)
                || WebUtils.HTTP_METHOD_PUT.equals(method)
                || WebUtils.HTTP_METHOD_DELETE.equals(method)
                || "PATCH".equals(method);
    }

    /**
     * 发送 401 认证失败响应（不带 WWW-Authenticate 头，避免触发浏览器原生弹窗）。
     */
    public void sendAuthChallenge(HttpExchange exchange) throws IOException {
        WebUtils.sendJson(exchange, 401, WebUtils.errorJson("Authentication required"),
                config.getGateway().getCorsOrigin());
    }

    private void sendCsrfForbidden(HttpExchange exchange) throws IOException {
        WebUtils.sendJson(exchange, 403, WebUtils.errorJson("CSRF validation failed"),
                config.getGateway().getCorsOrigin());
    }

    /**
     * 检查请求速率限制。
     * 全局计数器（保留原语义）+ 按客户端 IP 滑动窗口（P1-AUTH-02）。
     *
     * @return true 表示未超限，false 表示已超限（已发送 429 响应）
     */
    public boolean checkRateLimit(HttpExchange exchange) throws IOException {
        GatewayConfig gatewayConfig = config.getGateway();
        if (!gatewayConfig.isRateLimitEnabled()) {
            return true;
        }

        int limit = gatewayConfig.getRateLimitPerMinute();

        long now = System.currentTimeMillis();
        // 仅按客户端 IP 限流，避免一个客户端拖垮其他客户端。
        String ip = clientIp(exchange);
        if (ip != null) {
            if (checkPerIpLimit(ip, limit, now)) {
                logger.warn("Rate limit exceeded (per-ip)", Map.of("ip", ip, "limit", limit));
                WebUtils.sendJson(exchange, 429, WebUtils.errorJson("Rate limit exceeded. Try again later."),
                        config.getGateway().getCorsOrigin());
                return false;
            }
        }

        return true;
    }

    /**
     * 按 IP 滑动窗口限流：清除 60 秒前的旧时间戳，若窗口内计数达到上限则拒绝。
     *
     * @return true 表示超限
     */
    private boolean checkPerIpLimit(String ip, int limit, long now) {
        Deque<Long> window = perIpWindows.computeIfAbsent(ip, k -> new LinkedList<>());
        synchronized (window) {
            while (!window.isEmpty() && now - window.peekFirst() >= 60_000) {
                window.pollFirst();
            }
            if (window.size() >= limit) {
                return true;
            }
            window.addLast(now);
        }
        amortizedCleanupIps();
        return false;
    }

    /** per-IP 表摊销清理：超过阈值时移除空/过期条目 */
    private void amortizedCleanupIps() {
        if (perIpWindows.size() <= MAX_IP_ENTRIES) {
            return;
        }
        long now = System.currentTimeMillis();
        perIpWindows.entrySet().removeIf(e -> {
            Deque<Long> d = e.getValue();
            synchronized (d) {
                while (!d.isEmpty() && now - d.peekFirst() >= 60_000) {
                    d.pollFirst();
                }
                return d.isEmpty();
            }
        });
    }

    // ==================== 登录防爆破 ====================

    /**
     * 检查该 IP 是否允许尝试登录（P1-AUTH-02）。
     *
     * @return true 表示允许继续，false 表示已触发防爆破（调用方应返回 429）
     */
    public boolean checkLoginAllowed(String ip) {
        if (ip == null) {
            return true;
        }
        long now = System.currentTimeMillis();
        Deque<Long> failures = loginFailures.get(ip);
        if (failures == null) {
            return true;
        }
        synchronized (failures) {
            while (!failures.isEmpty() && now - failures.peekFirst() > LOGIN_WINDOW_MS) {
                failures.pollFirst();
            }
            return failures.size() < LOGIN_MAX_FAILURES;
        }
    }

    /** 记录登录成功：清除该 IP 的失败计数 */
    public void recordLoginSuccess(String ip) {
        if (ip != null) {
            loginFailures.remove(ip);
        }
    }

    /** 记录登录失败：追加时间戳（滑动窗口内达到上限后触发防爆破） */
    public void recordLoginFailure(String ip) {
        if (ip == null) {
            return;
        }
        long now = System.currentTimeMillis();
        Deque<Long> failures = loginFailures.computeIfAbsent(ip, k -> new LinkedList<>());
        synchronized (failures) {
            while (!failures.isEmpty() && now - failures.peekFirst() > LOGIN_WINDOW_MS) {
                failures.pollFirst();
            }
            failures.addLast(now);
        }
        // 表容量摊销清理
        if (loginFailures.size() > MAX_IP_ENTRIES) {
            loginFailures.clear();
        }
    }

    /** 登录失败剩余锁定时间（毫秒），供前端展示；未锁定返回 0 */
    public long loginLockoutRemainingMs(String ip) {
        if (ip == null) {
            return 0;
        }
        Deque<Long> failures = loginFailures.get(ip);
        if (failures == null) {
            return 0;
        }
        long now = System.currentTimeMillis();
        synchronized (failures) {
            while (!failures.isEmpty() && now - failures.peekFirst() > LOGIN_WINDOW_MS) {
                failures.pollFirst();
            }
            if (failures.size() < LOGIN_MAX_FAILURES) {
                return 0;
            }
            long oldest = failures.peekFirst();
            return LOGIN_WINDOW_MS - (now - oldest);
        }
    }

    /**
     * 提取客户端 IP；无法获取时返回 null（此时 per-IP 限流自动降级为全局限流）。
     */
    public String clientIp(HttpExchange exchange) {
        try {
            InetAddress addr = exchange.getRemoteAddress() != null
                    ? exchange.getRemoteAddress().getAddress() : null;
            if (addr == null) {
                return null;
            }
            String ip = addr.getHostAddress();
            // IPv6 回环统一为 127.0.0.1 便于本地测试限流
            if ("0:0:0:0:0:0:0:1".equals(ip) || "::1".equals(ip)) {
                return "127.0.0.1";
            }
            return ip;
        } catch (Exception e) {
            return null;
        }
    }
}
