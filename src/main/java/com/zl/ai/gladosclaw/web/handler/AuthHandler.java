package com.zl.ai.gladosclaw.web.handler;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;
import com.zl.ai.gladosclaw.config.Config;
import com.zl.ai.gladosclaw.config.GatewayConfig;
import com.zl.ai.gladosclaw.config.TeamConfig;
import com.zl.ai.gladosclaw.logger.GladosClawLogger;
import com.zl.ai.gladosclaw.security.AuditLog;
import com.zl.ai.gladosclaw.web.PasswordHashing;
import com.zl.ai.gladosclaw.web.RecoveryCodes;
import com.zl.ai.gladosclaw.web.SecurityMiddleware;
import com.zl.ai.gladosclaw.web.WebUtils;
import com.zl.ai.gladosclaw.web.session.AuthSessionStore;
import lombok.RequiredArgsConstructor;

import java.io.IOException;
import java.util.Map;

/**
 * 处理认证相关 API（/api/auth/login、/api/auth/check、/api/auth/logout）。
 *
 * <p>登录成功签发随机高熵不透明会话。浏览器使用 HttpOnly Cookie + CSRF secret，
 * 服务端仅保存二者哈希；非浏览器客户端可显式请求 Bearer 模式。</p>
 *
 * <p>账号自身维护（桌面头像菜单）：
 * <ul>
 *   <li>{@code GET/PUT /api/auth/account} —— 读取/修改本人用户名与显示名</li>
 *   <li>{@code GET /api/auth/recovery} —— 恢复码能力与本人恢复码状态</li>
 *   <li>{@code POST /api/auth/password/recovery} —— 凭恢复码自助重置密码（免登录）</li>
 *   <li>{@code POST /api/auth/recovery-code} —— 生成/轮换本人恢复码（需当前密码）</li>
 * </ul>
 * 恢复码只返回一次，服务端仅存哈希；重置成功与改用户名都会撤销该账号全部会话。</p>
 */
@RequiredArgsConstructor
public class AuthHandler {

    private static final GladosClawLogger logger = GladosClawLogger.getLogger("web");

    /** 账号密码策略：与桌面初始化、Web 修改密码保持一致。 */
    private static final int PASSWORD_MIN_LENGTH = 8;
    private static final int PASSWORD_MAX_LENGTH = 256;
    private static final java.util.regex.Pattern USERNAME_PATTERN =
            java.util.regex.Pattern.compile("^[A-Za-z0-9._-]{1,64}$");

    /** 账号不存在时也走一次哈希校验，避免用响应时延判断用户名是否存在。 */
    private static final String DUMMY_RECOVERY_HASH = PasswordHashing.hash("glados-dummy-recovery-code");

    private final Config config;
    private final SecurityMiddleware security;
    private final AuthSessionStore sessionStore;

    /**
     * 构造 AuthHandler，注入全局配置、安全中间件与会话存储。
     */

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
            } else if ("/api/auth/password".equals(path) && WebUtils.HTTP_METHOD_POST.equals(method)) {
                handlePasswordChange(exchange, corsOrigin);
            } else if ("/api/auth/password/recovery".equals(path) && WebUtils.HTTP_METHOD_POST.equals(method)) {
                handlePasswordRecovery(exchange, corsOrigin);
            } else if ("/api/auth/account".equals(path) && WebUtils.HTTP_METHOD_GET.equals(method)) {
                handleAccountGet(exchange, corsOrigin);
            } else if ("/api/auth/account".equals(path) && WebUtils.HTTP_METHOD_PUT.equals(method)) {
                handleAccountUpdate(exchange, corsOrigin);
            } else if ("/api/auth/recovery".equals(path) && WebUtils.HTTP_METHOD_GET.equals(method)) {
                handleRecoveryCapabilities(exchange, corsOrigin);
            } else if ("/api/auth/recovery-code".equals(path) && WebUtils.HTTP_METHOD_POST.equals(method)) {
                handleRecoveryCodeRotate(exchange, corsOrigin);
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
        if (!config.isAuthEnabled()) {
            ObjectNode result = WebUtils.MAPPER.createObjectNode();
            result.put("authenticated", true);
            result.put("authEnabled", false);
            result.put("username", "owner");
            WebUtils.sendJson(exchange, 200, result, corsOrigin);
            return;
        }
        // checkAuth 失败时会自动发送 401 响应
        if (security.checkAuth(exchange)) {
            ObjectNode result = WebUtils.MAPPER.createObjectNode();
            result.put("authenticated", true);
            result.put("authEnabled", true);
            result.put("username", security.currentUsername(exchange));
            WebUtils.sendJson(exchange, 200, result, corsOrigin);
        }
    }

    /**
     * 处理登录请求：校验用户名/密码，成功则签发随机不透明会话。
     * 认证未启用时直接返回成功。
     */
    private void handleAuthLogin(HttpExchange exchange, String corsOrigin) throws IOException {
        GatewayConfig gatewayConfig = config.getGateway();
        if (!config.isAuthEnabled()) {
            ObjectNode result = WebUtils.MAPPER.createObjectNode();
            result.put("success", true);
            result.put("message", "Authentication not enabled");
            WebUtils.sendJson(exchange, 200, result, corsOrigin);
            return;
        }

        String ip = security.clientIp(exchange);

        // FR-TM-R01：受信代理身份优先于密码登录。
        // 仅当请求来自受信代理地址且携带身份头时才进入本分支；
        // 身份映射不到启用用户时 fail-closed（不回退按头信任）。
        var proxyIdentity = com.zl.ai.gladosclaw.web.TrustedProxyIdentity.resolve(config, exchange);
        if (proxyIdentity.isPresent()) {
            var resolved = proxyIdentity.get();
            if (!resolved.mapped()) {
                com.zl.ai.gladosclaw.security.AuditLog.denied(
                        "auth.proxy", resolved.username(), ip, "identity mapping failed");
                WebUtils.sendJson(exchange, 403,
                        WebUtils.errorJson("受信代理身份映射失败：身份不在启用用户列表中"), corsOrigin);
                return;
            }
            security.recordLoginSuccess(ip);
            issueSession(exchange, corsOrigin, resolved.username(), gatewayConfig);
            return;
        }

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

        if (verifyCredentials(username, password, gatewayConfig)) {
            security.recordLoginSuccess(ip);
            issueSession(exchange, corsOrigin, username, gatewayConfig);
        } else {
            security.recordLoginFailure(ip);
            // SEC-P3-01：不回显用户名，只记录可关联的指纹，避免日志泄露身份信息
            logger.warn("Login failed", Map.of(
                    "userRef", WebUtils.identityFingerprint(username),
                    "ip", ip,
                    "reason", "invalid_credentials"));
            WebUtils.sendJson(exchange, 401, WebUtils.errorJson("Invalid username or password"), corsOrigin);
        }
    }

    /** 签发登录会话（受信代理与密码登录共用；返回 role 与 token/cookie）。 */
    private void issueSession(HttpExchange exchange, String corsOrigin, String username,
                              GatewayConfig gatewayConfig) throws IOException {
        ObjectNode result = WebUtils.MAPPER.createObjectNode();
        result.put("success", true);
        if (config.getTeam().isEnabled()) {
            var user = config.getTeam().getUser(username);
            if (user != null) result.put("role", user.getRole());
        }
        if ("bearer".equalsIgnoreCase(exchange.getRequestHeaders().getFirst(WebUtils.HEADER_AUTH_MODE))) {
            // Explicit compatibility path for CLI/API clients. Browser clients never receive a JS-readable token.
            result.put("token", sessionStore.create(username));
        } else {
            AuthSessionStore.BrowserSession browserSession = sessionStore.createBrowserSession(username);
            setBrowserSessionCookies(exchange, browserSession, gatewayConfig);
        }
        com.zl.ai.gladosclaw.security.AuditLog.event("auth.login", username,
                exchange.getRemoteAddress() == null ? "" : exchange.getRemoteAddress().toString(), "success");
        WebUtils.sendJson(exchange, 200, result, corsOrigin);
    }

    private boolean verifyCredentials(String username, String password, GatewayConfig gatewayConfig) {
        boolean teamAuthEnabled = config.getTeam() != null
                && config.getTeam().isEnabled()
                && config.getTeam().getUsers() != null
                && !config.getTeam().getUsers().isEmpty();
        if (teamAuthEnabled) {
            var user = config.getTeam().getUser(username);
            if (user != null && user.isEnabled() && user.getPasswordHash() != null
                    && com.zl.ai.gladosclaw.web.PasswordHashing.verify(password, user.getPasswordHash())) {
                return true;
            }
            // 团队目录存在时，未配置 gateway 凭据不能因为空字符串相等而绕过团队登录。
            if (gatewayConfig == null || gatewayConfig.getUsername() == null
                    || gatewayConfig.getUsername().isBlank()
                    || !gatewayConfig.isAuthEnabled()) {
                return false;
            }
        }
        return gatewayConfig != null
                && java.util.Objects.equals(gatewayConfig.getUsername(), username)
                && gatewayConfig.verifyPassword(password);
    }

    /** Change the authenticated password account and revoke its sessions. */
    private void handlePasswordChange(HttpExchange exchange, String corsOrigin) throws IOException {
        if (!config.isAuthEnabled()) {
            WebUtils.sendJson(exchange, 400, WebUtils.errorJson("网关认证未启用"), corsOrigin);
            return;
        }
        if (!security.checkAuth(exchange)) return;
        String username = security.currentUsername(exchange);
        JsonNode json = WebUtils.MAPPER.readTree(WebUtils.readRequestBodyLimited(exchange));
        String current = json == null ? "" : json.path("currentPassword").asText("");
        String next = json == null ? "" : json.path("newPassword").asText("");
        if (next.length() < 8 || next.length() > 256) {
            WebUtils.sendJson(exchange, 400, WebUtils.errorJson("新密码长度必须为 8-256 位"), corsOrigin);
            return;
        }

        var teamUser = config.getTeam() == null || !config.getTeam().isEnabled()
                ? null : config.getTeam().getUser(username);
        boolean teamPassword = teamUser != null;
        if (teamPassword && !"password".equalsIgnoreCase(teamUser.getIdentitySource())) {
            WebUtils.sendJson(exchange, 400, WebUtils.errorJson("当前账号使用外部身份认证，无法在此修改密码"), corsOrigin);
            return;
        }
        boolean verified = teamPassword
                ? teamUser.getPasswordHash() != null
                    && com.zl.ai.gladosclaw.web.PasswordHashing.verify(current, teamUser.getPasswordHash())
                : config.getGateway().getUsername() != null
                    && config.getGateway().getUsername().equals(username)
                    && config.getGateway().verifyPassword(current);
        if (!verified) {
            WebUtils.sendJson(exchange, 400, WebUtils.errorJson("当前密码错误"), corsOrigin);
            return;
        }

        String previousHash = teamPassword ? teamUser.getPasswordHash() : null;
        String previousPassword = config.getGateway().getPassword();
        String previousPasswordHash = config.getGateway().getPasswordHash();
        try {
            if (teamPassword) teamUser.setPasswordHash(com.zl.ai.gladosclaw.web.PasswordHashing.hash(next));
            else {
                config.getGateway().setPassword("");
                config.getGateway().setPasswordHash(com.zl.ai.gladosclaw.web.PasswordHashing.hash(next));
            }
            WebUtils.saveConfigStrict(config, logger);
        } catch (Exception e) {
            if (teamPassword) teamUser.setPasswordHash(previousHash);
            else {
                config.getGateway().setPassword(previousPassword);
                config.getGateway().setPasswordHash(previousPasswordHash);
            }
            logger.error("Password change failed", Map.of("error", e.getMessage()));
            WebUtils.sendJson(exchange, 500, WebUtils.errorJson("密码保存失败，请重试"), corsOrigin);
            return;
        }
        sessionStore.revokeAllFor(username);
        clearBrowserSessionCookies(exchange);
        com.zl.ai.gladosclaw.security.AuditLog.event("auth.password.change", username, security.clientIp(exchange), "success");
        WebUtils.sendJson(exchange, 200, WebUtils.successJson("密码已修改，请使用新密码重新登录"), corsOrigin);
    }

    // ==================== 账号自身维护（桌面头像菜单） ====================

    /** 本地密码账号视图：团队用户优先，其次网关单账号；外部身份（OIDC/受信代理）返回 null。 */
    private LocalAccount localAccount(String username) {
        if (username == null || username.isBlank()) return null;
        TeamConfig team = config.getTeam();
        if (team != null && team.isEnabled() && team.getUser(username) != null) {
            return new LocalAccount(username, team.getUser(username), null);
        }
        GatewayConfig gateway = config.getGateway();
        if (gateway != null && username.equals(gateway.getUsername())) {
            return new LocalAccount(username, null, gateway);
        }
        return null;
    }

    /**
     * 账号资料视图。团队用户与网关单账号的字段位置不同，这里统一读写入口，
     * 避免每个接口各写一份 if (team) … else … 的分支。
     */
    private record LocalAccount(String username, TeamConfig.TeamUser teamUser, GatewayConfig gateway) {

        boolean team() { return teamUser != null; }

        boolean passwordIdentity() {
            return teamUser == null || teamUser.getIdentitySource() == null
                    || "password".equalsIgnoreCase(teamUser.getIdentitySource());
        }

        String identitySource() {
            return teamUser == null || teamUser.getIdentitySource() == null ? "password" : teamUser.getIdentitySource();
        }

        String displayName() {
            String value = teamUser == null ? gateway.getDisplayName() : teamUser.getDisplayName();
            return value == null || value.isBlank() ? username : value;
        }

        String role() { return teamUser == null || teamUser.getRole() == null ? "" : teamUser.getRole(); }

        String passwordHash() { return teamUser == null ? gateway.getPasswordHash() : teamUser.getPasswordHash(); }

        String recoveryHash() {
            return teamUser == null ? gateway.getPasswordRecoveryHash() : teamUser.getPasswordRecoveryHash();
        }

        Long recoveryCreatedAt() {
            return teamUser == null ? gateway.getPasswordRecoveryCreatedAt() : teamUser.getPasswordRecoveryCreatedAt();
        }

        void setRecovery(String hash, Long createdAt) {
            if (teamUser == null) {
                gateway.setPasswordRecoveryHash(hash);
                gateway.setPasswordRecoveryCreatedAt(createdAt);
            } else {
                teamUser.setPasswordRecoveryHash(hash);
                teamUser.setPasswordRecoveryCreatedAt(createdAt);
            }
        }

        void setPasswordHash(String hash) {
            if (teamUser == null) {
                // 与 handlePasswordChange 一致：写入哈希后清掉明文密码字段。
                gateway.setPassword("");
                gateway.setPasswordHash(hash);
            } else {
                teamUser.setPasswordHash(hash);
            }
        }

        boolean verifyPassword(String candidate) {
            if (candidate == null || candidate.isBlank()) return false;
            if (teamUser != null) {
                return teamUser.getPasswordHash() != null && PasswordHashing.verify(candidate, teamUser.getPasswordHash());
            }
            return gateway.verifyPassword(candidate);
        }
    }

    /** GET /api/auth/account：本人账号资料（菜单头部展示用）。 */
    private void handleAccountGet(HttpExchange exchange, String corsOrigin) throws IOException {
        if (!security.checkAuth(exchange)) return;
        String username = security.currentUsername(exchange);
        LocalAccount account = localAccount(username);
        ObjectNode result = WebUtils.MAPPER.createObjectNode();
        result.put("username", username == null ? "" : username);
        result.put("authEnabled", config.isAuthEnabled());
        result.put("localAccount", account != null);
        result.put("displayName", account == null ? (username == null ? "" : username) : account.displayName());
        result.put("identitySource", account == null ? "" : account.identitySource());
        result.put("passwordIdentity", account != null && account.passwordIdentity());
        result.put("role", account == null ? "" : account.role());
        boolean hasCode = account != null && account.recoveryHash() != null && !account.recoveryHash().isBlank();
        result.put("hasRecoveryCode", hasCode);
        if (hasCode && account.recoveryCreatedAt() != null) {
            result.put("recoveryCodeCreatedAt", account.recoveryCreatedAt());
        }
        WebUtils.sendJson(exchange, 200, result, corsOrigin);
    }

    /**
     * PUT /api/auth/account：修改本人用户名与显示名。
     *
     * <p>改用户名要求验证当前密码，成功后会撤销该账号全部会话（登录身份已变，
     * 旧会话继续有效会让审计与日志对不上）。显示名单独修改不需要密码。</p>
     */
    private void handleAccountUpdate(HttpExchange exchange, String corsOrigin) throws IOException {
        if (!config.isAuthEnabled()) {
            WebUtils.sendJson(exchange, 400, WebUtils.errorJson("当前未启用登录认证"), corsOrigin);
            return;
        }
        if (!security.checkAuth(exchange)) return;
        String username = security.currentUsername(exchange);
        LocalAccount account = localAccount(username);
        if (account == null) {
            WebUtils.sendJson(exchange, 400,
                    WebUtils.errorJson("当前账号由外部身份提供方管理，无法在这里修改"), corsOrigin);
            return;
        }
        JsonNode json = WebUtils.MAPPER.readTree(WebUtils.readRequestBodyLimited(exchange));
        if (json == null) json = WebUtils.MAPPER.createObjectNode();
        String requestedUsername = json.path("username").asText("").trim();
        String requestedDisplayName = json.hasNonNull("displayName") ? json.get("displayName").asText().trim() : null;
        String current = json.path("currentPassword").asText("");
        boolean renaming = !requestedUsername.isEmpty() && !requestedUsername.equals(username);

        if (!renaming && requestedDisplayName == null) {
            WebUtils.sendJson(exchange, 400, WebUtils.errorJson("没有需要保存的修改"), corsOrigin);
            return;
        }
        if (renaming && !USERNAME_PATTERN.matcher(requestedUsername).matches()) {
            WebUtils.sendJson(exchange, 400, WebUtils.errorJson("用户名必须为 1-64 位字母、数字或 . _ -"), corsOrigin);
            return;
        }
        if (renaming) {
            TeamConfig team = config.getTeam();
            if (team != null && team.getUser(requestedUsername) != null) {
                WebUtils.sendJson(exchange, 409, WebUtils.errorJson("用户名已被占用"), corsOrigin);
                return;
            }
            if (!account.verifyPassword(current)) {
                WebUtils.sendJson(exchange, 400, WebUtils.errorJson("当前密码错误"), corsOrigin);
                return;
            }
        }

        String previousDisplayName = account.team() ? account.teamUser().getDisplayName() : account.gateway().getDisplayName();
        String nextUsername = renaming ? requestedUsername : username;
        try {
            if (account.team()) {
                account.teamUser().setDisplayName(requestedDisplayName != null ? requestedDisplayName : previousDisplayName);
                if (renaming) {
                    TeamConfig team = config.getTeam();
                    team.getUsers().remove(username);
                    team.getUsers().put(nextUsername, account.teamUser());
                    // 大小写不敏感的文件系统上，仅大小写不同的用户名会共用日记目录，必须拒绝。
                    String collision = team.userIdentityCollision();
                    if (collision != null) {
                        team.getUsers().remove(nextUsername);
                        team.getUsers().put(username, account.teamUser());
                        account.teamUser().setDisplayName(previousDisplayName);
                        WebUtils.sendJson(exchange, 409, WebUtils.errorJson(collision), corsOrigin);
                        return;
                    }
                }
            } else {
                if (requestedDisplayName != null) account.gateway().setDisplayName(requestedDisplayName);
                if (renaming) account.gateway().setUsername(nextUsername);
            }
            WebUtils.saveConfigStrict(config, logger);
        } catch (Exception e) {
            // 保存失败必须把内存状态还原，避免出现「接口报错但用户名已变」的错位。
            if (account.team()) {
                account.teamUser().setDisplayName(previousDisplayName);
                if (renaming) {
                    TeamConfig team = config.getTeam();
                    team.getUsers().remove(nextUsername);
                    team.getUsers().put(username, account.teamUser());
                }
            } else {
                account.gateway().setDisplayName(previousDisplayName);
                if (renaming) account.gateway().setUsername(username);
            }
            logger.error("Account update failed", Map.of("error", e.getMessage()));
            WebUtils.sendJson(exchange, 500, WebUtils.errorJson("账号保存失败，请重试"), corsOrigin);
            return;
        }

        AuditLog.event("auth.account.update", nextUsername, security.clientIp(exchange),
                renaming ? "username:" + WebUtils.identityFingerprint(username) : "displayName");
        if (renaming) {
            sessionStore.revokeAllFor(username);
            clearBrowserSessionCookies(exchange);
        }
        ObjectNode result = WebUtils.MAPPER.createObjectNode();
        result.put("success", true);
        result.put("username", nextUsername);
        result.put("displayName", account.displayName());
        result.put("requiresLogin", renaming);
        WebUtils.sendJson(exchange, 200, result, corsOrigin);
    }

    /** GET /api/auth/recovery：恢复码能力；已登录时附带本人恢复码状态。 */
    private void handleRecoveryCapabilities(HttpExchange exchange, String corsOrigin) throws IOException {
        ObjectNode result = WebUtils.MAPPER.createObjectNode();
        result.put("available", config.isAuthEnabled());
        result.put("minPasswordLength", PASSWORD_MIN_LENGTH);
        result.put("maxPasswordLength", PASSWORD_MAX_LENGTH);
        if (!config.isAuthEnabled()) {
            WebUtils.sendJson(exchange, 200, result, corsOrigin);
            return;
        }
        String username = security.currentUsername(exchange);
        boolean signedIn = username != null && !username.isBlank();
        result.put("signedIn", signedIn);
        LocalAccount account = localAccount(username);
        if (account != null) {
            result.put("username", account.username());
            result.put("displayName", account.displayName());
            result.put("identitySource", account.identitySource());
            result.put("passwordIdentity", account.passwordIdentity());
            boolean hasCode = account.recoveryHash() != null && !account.recoveryHash().isBlank();
            result.put("hasRecoveryCode", hasCode);
            if (hasCode && account.recoveryCreatedAt() != null) {
                result.put("recoveryCodeCreatedAt", account.recoveryCreatedAt());
            }
        }
        WebUtils.sendJson(exchange, 200, result, corsOrigin);
    }

    /**
     * POST /api/auth/password/recovery：凭一次性恢复码重置密码（免登录）。
     *
     * <p>失败一律返回同一句提示，并按 IP 计入登录失败次数，防止枚举用户名与爆破恢复码。</p>
     */
    private void handlePasswordRecovery(HttpExchange exchange, String corsOrigin) throws IOException {
        if (!config.isAuthEnabled()) {
            WebUtils.sendJson(exchange, 400, WebUtils.errorJson("当前未启用密码登录"), corsOrigin);
            return;
        }
        String ip = security.clientIp(exchange);
        if (!security.checkLoginAllowed(ip)) {
            ObjectNode result = WebUtils.MAPPER.createObjectNode();
            result.put("error", "尝试次数过多，请稍后再试");
            result.put("lockoutRemainingMs", security.loginLockoutRemainingMs(ip));
            WebUtils.sendJson(exchange, 429, result, corsOrigin);
            return;
        }
        JsonNode json = WebUtils.MAPPER.readTree(WebUtils.readRequestBodyLimited(exchange));
        if (json == null) json = WebUtils.MAPPER.createObjectNode();
        String username = json.path("username").asText("").trim();
        String recoveryCode = json.path("recoveryCode").asText("");
        String next = json.path("newPassword").asText("");

        if (next.length() < PASSWORD_MIN_LENGTH || next.length() > PASSWORD_MAX_LENGTH) {
            WebUtils.sendJson(exchange, 400,
                    WebUtils.errorJson("新密码长度必须为 " + PASSWORD_MIN_LENGTH + "-" + PASSWORD_MAX_LENGTH + " 位"), corsOrigin);
            return;
        }

        LocalAccount account = localAccount(username);
        boolean usable = account != null && account.passwordIdentity();
        // 账号不存在或身份来源不支持本地密码时，仍然做一次哈希比较，保持响应耗时一致。
        boolean codeOk = RecoveryCodes.verify(recoveryCode, usable ? account.recoveryHash() : DUMMY_RECOVERY_HASH);
        if (!usable || !codeOk) {
            security.recordLoginFailure(ip);
            AuditLog.denied("auth.password.recovery", WebUtils.identityFingerprint(username), ip, "invalid_recovery_code");
            WebUtils.sendJson(exchange, 400, WebUtils.errorJson("用户名或恢复码不正确"), corsOrigin);
            return;
        }

        String previousPasswordHash = account.passwordHash();
        String previousPlainPassword = account.team() ? null : account.gateway().getPassword();
        String previousRecoveryHash = account.recoveryHash();
        Long previousRecoveryCreatedAt = account.recoveryCreatedAt();
        try {
            account.setPasswordHash(PasswordHashing.hash(next));
            account.setRecovery(null, null);
            WebUtils.saveConfigStrict(config, logger);
        } catch (Exception e) {
            if (account.team()) {
                account.teamUser().setPasswordHash(previousPasswordHash);
            } else {
                // setPassword 会清掉 passwordHash，所以先还原明文再补回哈希；
                // 旧配置可能只有明文密码，此时不要把 hash 写回 null 覆盖掉它。
                account.gateway().setPassword(previousPlainPassword == null ? "" : previousPlainPassword);
                if (previousPasswordHash != null) account.gateway().setPasswordHash(previousPasswordHash);
            }
            account.setRecovery(previousRecoveryHash, previousRecoveryCreatedAt);
            logger.error("Password recovery failed", Map.of("error", e.getMessage()));
            WebUtils.sendJson(exchange, 500, WebUtils.errorJson("密码重置失败，请重试"), corsOrigin);
            return;
        }

        sessionStore.revokeAllFor(username);
        clearBrowserSessionCookies(exchange);
        AuditLog.event("auth.password.recovery", username, ip, "success");
        WebUtils.sendJson(exchange, 200, WebUtils.successJson("密码已重置，请使用新密码登录"), corsOrigin);
    }

    /**
     * POST /api/auth/recovery-code：生成/轮换本人恢复码，明文只返回这一次。
     *
     * <p>必须重新验证当前密码：只拿到一个未锁屏的会话不足以把找回能力交到攻击者手里。</p>
     */
    private void handleRecoveryCodeRotate(HttpExchange exchange, String corsOrigin) throws IOException {
        if (!config.isAuthEnabled()) {
            WebUtils.sendJson(exchange, 400, WebUtils.errorJson("当前未启用登录认证"), corsOrigin);
            return;
        }
        if (!security.checkAuth(exchange)) return;
        String username = security.currentUsername(exchange);
        LocalAccount account = localAccount(username);
        if (account == null || !account.passwordIdentity()) {
            WebUtils.sendJson(exchange, 400,
                    WebUtils.errorJson("当前账号使用外部身份认证，不支持本地恢复码"), corsOrigin);
            return;
        }
        JsonNode json = WebUtils.MAPPER.readTree(WebUtils.readRequestBodyLimited(exchange));
        String current = json == null ? "" : json.path("currentPassword").asText("");
        if (!account.verifyPassword(current)) {
            WebUtils.sendJson(exchange, 400, WebUtils.errorJson("当前密码错误"), corsOrigin);
            return;
        }

        String code = RecoveryCodes.generate();
        long createdAt = System.currentTimeMillis();
        String previousRecoveryHash = account.recoveryHash();
        Long previousRecoveryCreatedAt = account.recoveryCreatedAt();
        try {
            account.setRecovery(RecoveryCodes.hash(code), createdAt);
            WebUtils.saveConfigStrict(config, logger);
        } catch (Exception e) {
            account.setRecovery(previousRecoveryHash, previousRecoveryCreatedAt);
            logger.error("Recovery code rotate failed", Map.of("error", e.getMessage()));
            WebUtils.sendJson(exchange, 500, WebUtils.errorJson("恢复码生成失败，请重试"), corsOrigin);
            return;
        }

        AuditLog.event("auth.recoveryCode.rotate", username, security.clientIp(exchange), "success");
        ObjectNode result = WebUtils.MAPPER.createObjectNode();
        result.put("success", true);
        result.put("recoveryCode", code);
        result.put("createdAt", createdAt);
        WebUtils.sendJson(exchange, 200, result, corsOrigin);
    }

    /**
     * 处理注销请求：撤销当前认证会话，并清理浏览器 Cookie。
     */
    private void handleAuthLogout(HttpExchange exchange, String corsOrigin) throws IOException {
        GatewayConfig gatewayConfig = config.getGateway();
        if (!config.isAuthEnabled()) {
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
