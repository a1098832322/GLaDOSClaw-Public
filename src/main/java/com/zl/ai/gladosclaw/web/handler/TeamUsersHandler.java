package com.zl.ai.gladosclaw.web.handler;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;
import com.zl.ai.gladosclaw.config.Config;
import com.zl.ai.gladosclaw.config.TeamConfig;
import com.zl.ai.gladosclaw.logger.GladosClawLogger;
import com.zl.ai.gladosclaw.security.AuditLog;
import com.zl.ai.gladosclaw.security.OperatorAuthorization;
import com.zl.ai.gladosclaw.security.OperatorScopes;
import com.zl.ai.gladosclaw.web.SecurityMiddleware;
import com.zl.ai.gladosclaw.web.WebUtils;
import lombok.RequiredArgsConstructor;

import java.io.IOException;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 人类团队用户/角色/Profile REST API（FR-TM-R02 / FR-TM-R01）。
 *
 * <ul>
 *   <li>GET  /api/team/config       —— 人类团队配置（脱敏），operator.read</li>
 *   <li>PUT  /api/team/config       —— 更新全局配置与角色，operator.write</li>
 *   <li>GET  /api/team/users        —— 列表（脱敏，无 passwordHash），operator.read</li>
 *   <li>POST /api/team/users        —— 创建用户，operator.write</li>
 *   <li>PUT/DELETE /api/team/users/{id} —— 编辑/删除用户，operator.write</li>
 *   <li>PUT  /api/team/users/{id}/role —— 修改角色，operator.write + 最后 owner 保护</li>
 *   <li>GET  /api/team/roles        —— 角色定义，operator.read</li>
 *   <li>GET  /api/team/profile      —— 当前用户 Profile（含偏好），认证即可</li>
 *   <li>PUT  /api/team/profile      —— 仅本人可更新 Profile（displayName/avatar/preferences）</li>
 * </ul>
 *
 * <p>不要复用 /api/teams：那是 Agent 团队概念，这里是人类团队。</p>
 */
@RequiredArgsConstructor
public class TeamUsersHandler {
    private static final GladosClawLogger logger = GladosClawLogger.getLogger("web");
    private static final String OWNER_ROLE = "owner";

    private final Config config;
    private final SecurityMiddleware security;

    public void handle(HttpExchange exchange) throws IOException {
        if (!security.preCheck(exchange)) return;
        String path = exchange.getRequestURI().getPath();
        String method = exchange.getRequestMethod();
        String cors = config.getGateway().getCorsOrigin();
        String username = security.currentUsername(exchange);
        try {
            if ("/api/team/config".equals(path) && "GET".equals(method)) {
                if (!requireScope(exchange, cors, username, OperatorScopes.READ)) return;
                sendConfig(exchange, cors);
            } else if ("/api/team/config".equals(path) && "PUT".equals(method)) {
                if (!requireScope(exchange, cors, username, OperatorScopes.WRITE)) return;
                updateConfig(exchange, cors, username);
            } else if ("/api/team/roles".equals(path) && "GET".equals(method)) {
                if (!requireScope(exchange, cors, username, OperatorScopes.READ)) return;
                sendRoles(exchange, cors);
            } else if ("/api/team/users".equals(path) && "GET".equals(method)) {
                if (!requireScope(exchange, cors, username, OperatorScopes.READ)) return;
                sendUsers(exchange, cors);
            } else if ("/api/team/users".equals(path) && "POST".equals(method)) {
                if (!requireScope(exchange, cors, username, OperatorScopes.WRITE)) return;
                createUser(exchange, cors, username);
            } else if (path.startsWith("/api/team/users/") && path.endsWith("/role") && "PUT".equals(method)) {
                if (!requireScope(exchange, cors, username, OperatorScopes.WRITE)) return;
                setRole(exchange, path, cors, username);
            } else if (path.startsWith("/api/team/users/") && "PUT".equals(method)) {
                if (!requireScope(exchange, cors, username, OperatorScopes.WRITE)) return;
                updateUser(exchange, path, cors, username);
            } else if (path.startsWith("/api/team/users/") && "DELETE".equals(method)) {
                if (!requireScope(exchange, cors, username, OperatorScopes.WRITE)) return;
                deleteUser(exchange, path, cors, username);
            } else if ("/api/team/profile".equals(path) && "GET".equals(method)) {
                sendProfile(exchange, cors, username);
            } else if ("/api/team/profile".equals(path) && "PUT".equals(method)) {
                updateProfile(exchange, cors, username);
            } else if ("/api/team/accounts".equals(path) && "GET".equals(method)) {
                sendAccounts(exchange, cors, username);
            } else if ("/api/team/accounts".equals(path) && "PUT".equals(method)) {
                saveAccount(exchange, cors, username);
            } else if (path.startsWith("/api/team/accounts/") && "DELETE".equals(method)) {
                deleteAccount(exchange, path, cors, username);
            } else {
                WebUtils.sendNotFound(exchange, cors);
            }
        } catch (IllegalArgumentException e) {
            WebUtils.sendJson(exchange, 400, WebUtils.errorJson(e.getMessage()), cors);
        } catch (Exception e) {
            logger.error("Team users API error", Map.of("error", String.valueOf(e.getMessage())));
            WebUtils.sendJson(exchange, 500, WebUtils.internalErrorJson(), cors);
        }
    }

    private boolean requireScope(HttpExchange exchange, String cors, String username, String scope)
            throws IOException {
        if (OperatorAuthorization.hasScope(config, username, scope)) return true;
        AuditLog.denied("team.api", username, exchange.getRequestURI().getPath(), "missing " + scope);
        WebUtils.sendJson(exchange, 403, WebUtils.errorJson("缺少 " + scope + " 权限"), cors);
        return false;
    }

    private void sendRoles(HttpExchange exchange, String cors) throws IOException {
        WebUtils.sendJson(exchange, 200, rolesNode(config.getTeam()), cors);
    }

    private void sendUsers(HttpExchange exchange, String cors) throws IOException {
        WebUtils.sendJson(exchange, 200, usersResult(config.getTeam()), cors);
    }

    private ObjectNode usersResult(TeamConfig team) {
        ArrayNode items = WebUtils.MAPPER.createArrayNode();
        if (team != null && team.getUsers() != null) {
            team.getUsers().forEach((name, user) -> {
                ObjectNode node = items.addObject();
                node.put("username", name);
                node.put("displayName", user.getDisplayName() == null ? "" : user.getDisplayName());
                node.put("avatar", user.getAvatar() == null ? "" : user.getAvatar());
                node.put("role", user.getRole());
                node.put("identitySource", user.getIdentitySource() == null ? "" : user.getIdentitySource());
                node.put("enabled", user.isEnabled());
                // providerAccountId 仅暴露是否绑定，不暴露值（FR-TM-R03 脱敏语义）
                node.put("providerAccountBound", user.getProviderAccountId() != null
                        && !user.getProviderAccountId().isBlank());
            });
        }
        ObjectNode result = WebUtils.MAPPER.createObjectNode();
        result.set("users", items);
        return result;
    }

    private ObjectNode rolesNode(TeamConfig team) {
        ObjectNode result = WebUtils.MAPPER.createObjectNode();
        if (team != null && team.getRoles() != null) {
            team.getRoles().forEach((name, role) -> {
                ObjectNode roleNode = result.putObject(name);
                roleNode.put("sessionsOthers", role.getSessionsOthers());
                roleNode.set("scopes", WebUtils.MAPPER.valueToTree(role.getScopes()));
                roleNode.set("agents", WebUtils.MAPPER.valueToTree(role.getAgents()));
                roleNode.put("sandbox", role.getSandbox());
            });
        }
        return result;
    }

    private void sendConfig(HttpExchange exchange, String cors) throws IOException {
        TeamConfig team = config.getTeam();
        ObjectNode result = WebUtils.MAPPER.createObjectNode();
        result.put("enabled", team.isEnabled());
        result.put("defaultRole", team.getDefaultRole());
        result.put("providerAccountFallback", team.isProviderAccountFallback());
        ObjectNode coAuthor = result.putObject("coAuthor");
        coAuthor.put("enabled", team.getCoAuthor().isEnabled());
        coAuthor.put("emailDomain", team.getCoAuthor().getEmailDomain());
        result.set("roles", rolesNode(team));
        result.set("users", usersResult(team).get("users"));
        WebUtils.sendJson(exchange, 200, result, cors);
    }

    private void updateConfig(HttpExchange exchange, String cors, String operator) throws IOException {
        JsonNode json = WebUtils.MAPPER.readTree(WebUtils.readRequestBodyLimited(exchange));
        if (json == null || !json.isObject()) throw new IllegalArgumentException("配置必须是 JSON 对象");
        TeamConfig team = config.getTeam();
        boolean oldEnabled = team.isEnabled();
        boolean oldFallback = team.isProviderAccountFallback();
        String oldDefaultRole = team.getDefaultRole();
        TeamConfig.CoAuthor coAuthor = team.getCoAuthor();
        boolean oldCoAuthorEnabled = coAuthor.isEnabled();
        String oldEmailDomain = coAuthor.getEmailDomain();
        Map<String, TeamConfig.TeamRole> oldRoles = team.getRoles();
        try {
            if (json.has("enabled")) {
                requireBoolean(json, "enabled");
                team.setEnabled(json.get("enabled").asBoolean());
            }
            if (json.has("providerAccountFallback")) {
                requireBoolean(json, "providerAccountFallback");
                team.setProviderAccountFallback(json.get("providerAccountFallback").asBoolean());
            }
            if (json.has("defaultRole")) team.setDefaultRole(requiredText(json, "defaultRole"));
            if (json.has("coAuthor")) {
                JsonNode coAuthorNode = json.get("coAuthor");
                if (!coAuthorNode.isObject()) throw new IllegalArgumentException("coAuthor 必须是对象");
                if (coAuthorNode.has("enabled")) {
                    requireBoolean(coAuthorNode, "enabled");
                    team.getCoAuthor().setEnabled(coAuthorNode.get("enabled").asBoolean());
                }
                if (coAuthorNode.has("emailDomain")) team.getCoAuthor().setEmailDomain(limitedText(coAuthorNode, "emailDomain", 160));
            }
            if (json.has("roles")) applyRoles(team, json.get("roles"));
            if (!team.getRoles().containsKey(team.getDefaultRole())) {
                throw new IllegalArgumentException("默认角色不存在: " + team.getDefaultRole());
            }
            team.getUsers().forEach((name, user) -> {
                if (!team.getRoles().containsKey(user.getRole())) {
                    throw new IllegalArgumentException("用户 " + name + " 的角色不存在: " + user.getRole());
                }
            });
        } catch (RuntimeException error) {
            team.setEnabled(oldEnabled);
            team.setProviderAccountFallback(oldFallback);
            team.setDefaultRole(oldDefaultRole);
            team.setRoles(oldRoles);
            team.getCoAuthor().setEnabled(oldCoAuthorEnabled);
            team.getCoAuthor().setEmailDomain(oldEmailDomain);
            throw error;
        }
        WebUtils.saveConfig(config, logger);
        AuditLog.event("team.config.update", operator, "team", "updated");
        sendConfig(exchange, cors);
    }

    private void applyRoles(TeamConfig team, JsonNode rolesNode) {
        if (!rolesNode.isObject() || rolesNode.size() == 0) throw new IllegalArgumentException("至少需要一个角色");
        Map<String, TeamConfig.TeamRole> roles = new LinkedHashMap<>();
        rolesNode.fields().forEachRemaining(entry -> {
            String name = entry.getKey();
            JsonNode node = entry.getValue();
            if (!name.matches("[A-Za-z0-9._-]{1,32}") || !node.isObject()) {
                throw new IllegalArgumentException("角色名称或角色配置无效: " + name);
            }
            TeamConfig.TeamRole role = new TeamConfig.TeamRole();
            String sessions = node.path("sessionsOthers").asText("view");
            String sandbox = node.path("sandbox").asText("inherit");
            if (!List.of("none", "view", "write").contains(sessions)) throw new IllegalArgumentException("sessionsOthers 无效: " + name);
            if (!List.of("inherit", "required", "disabled").contains(sandbox)) throw new IllegalArgumentException("sandbox 无效: " + name);
            role.setSessionsOthers(sessions);
            role.setSandbox(sandbox);
            role.setScopes(stringList(node, "scopes"));
            role.setAgents(stringList(node, "agents"));
            roles.put(name, role);
        });
        team.setRoles(roles);
    }

    private List<String> stringList(JsonNode object, String field) {
        JsonNode value = object.get(field);
        if (value == null || value.isNull()) return new ArrayList<>();
        if (!value.isArray()) throw new IllegalArgumentException(field + " 必须是字符串数组");
        List<String> result = new ArrayList<>();
        value.forEach(item -> {
            if (!item.isTextual() || item.asText().isBlank() || item.asText().length() > 120) {
                throw new IllegalArgumentException(field + " 必须是非空字符串数组");
            }
            result.add(item.asText().trim());
        });
        return result;
    }

    private void createUser(HttpExchange exchange, String cors, String operator) throws IOException {
        JsonNode json = WebUtils.MAPPER.readTree(WebUtils.readRequestBodyLimited(exchange));
        if (json == null || !json.isObject()) throw new IllegalArgumentException("用户必须是 JSON 对象");
        String username = requiredText(json, "username");
        validateUsername(username);
        TeamConfig team = config.getTeam();
        if (team.getUsers().containsKey(username)) {
            WebUtils.sendJson(exchange, 409, WebUtils.errorJson("用户已存在: " + username), cors);
            return;
        }
        // 需求 §13.6 / 验收 §1 P0：日记隔离目录按标识（保留大小写）生成，
        // 大小写折叠后相同的两个用户名会共用同一份私有数据，必须在创建时拒绝。
        for (String existing : team.getUsers().keySet()) {
            if (java.util.Objects.equals(
                    com.zl.ai.gladosclaw.util.ActorScopes.comparisonKey(existing),
                    com.zl.ai.gladosclaw.util.ActorScopes.comparisonKey(username))) {
                WebUtils.sendJson(exchange, 409, WebUtils.errorJson(
                        "用户名与已有账号仅在大小写上不同，会共用同一份日记数据: " + existing), cors);
                return;
            }
        }
        String password = requiredText(json, "password");
        validatePassword(password);
        TeamConfig.TeamUser user = userFromJson(team, json);
        user.setPasswordHash(com.zl.ai.gladosclaw.web.PasswordHashing.hash(password));
        team.getUsers().put(username, user);
        WebUtils.saveConfig(config, logger);
        AuditLog.event("team.user.create", operator, username, "created");
        WebUtils.sendJson(exchange, 201, sanitizedUser(username, user), cors);
    }

    private void updateUser(HttpExchange exchange, String path, String cors, String operator) throws IOException {
        String username = userId(path);
        TeamConfig team = config.getTeam();
        TeamConfig.TeamUser user = team.getUser(username);
        if (user == null) { WebUtils.sendJson(exchange, 404, WebUtils.errorJson("用户不存在: " + username), cors); return; }
        JsonNode json = WebUtils.MAPPER.readTree(WebUtils.readRequestBodyLimited(exchange));
        if (json == null || !json.isObject()) throw new IllegalArgumentException("用户必须是 JSON 对象");
        applyUserFields(team, user, json, username);
        WebUtils.saveConfig(config, logger);
        AuditLog.event("team.user.update", operator, username, "updated");
        WebUtils.sendJson(exchange, 200, sanitizedUser(username, user), cors);
    }

    private void deleteUser(HttpExchange exchange, String path, String cors, String operator) throws IOException {
        String username = userId(path);
        TeamConfig team = config.getTeam();
        TeamConfig.TeamUser user = team.getUser(username);
        if (user == null) { WebUtils.sendJson(exchange, 404, WebUtils.errorJson("用户不存在: " + username), cors); return; }
        if (isLastOwner(team, username)) throw new IllegalArgumentException("不能删除最后一个启用 owner");
        team.getUsers().remove(username);
        WebUtils.saveConfig(config, logger);
        AuditLog.event("team.user.delete", operator, username, "deleted");
        WebUtils.sendJson(exchange, 200, WebUtils.successJson("用户已删除"), cors);
    }

    private TeamConfig.TeamUser userFromJson(TeamConfig team, JsonNode json) {
        TeamConfig.TeamUser user = new TeamConfig.TeamUser();
        user.setDisplayName(json.has("displayName") ? limitedText(json, "displayName", 120) : requiredText(json, "username"));
        if (json.has("avatar")) user.setAvatar(limitedText(json, "avatar", 500));
        String role = json.has("role") ? requiredText(json, "role") : team.getDefaultRole();
        if (!team.getRoles().containsKey(role)) throw new IllegalArgumentException("未知角色: " + role);
        user.setRole(role);
        if (json.has("identitySource")) user.setIdentitySource(identitySource(json));
        if (json.has("enabled")) requireBoolean(json, "enabled");
        user.setEnabled(!json.has("enabled") || json.get("enabled").asBoolean());
        return user;
    }

    private void applyUserFields(TeamConfig team, TeamConfig.TeamUser user, JsonNode json, String username) {
        if (json.has("displayName")) user.setDisplayName(limitedText(json, "displayName", 120));
        if (json.has("avatar")) user.setAvatar(limitedText(json, "avatar", 500));
        if (json.has("role")) {
            String role = requiredText(json, "role");
            if (!team.getRoles().containsKey(role)) throw new IllegalArgumentException("未知角色: " + role);
            if (isLastOwner(team, username) && !OWNER_ROLE.equals(role)) throw new IllegalArgumentException("不能降级最后一个启用 owner");
            user.setRole(role);
        }
        if (json.has("enabled")) {
            requireBoolean(json, "enabled");
            boolean enabled = json.get("enabled").asBoolean();
            if (!enabled && isLastOwner(team, username)) throw new IllegalArgumentException("不能禁用最后一个启用 owner");
            user.setEnabled(enabled);
        }
        if (json.has("identitySource")) user.setIdentitySource(identitySource(json));
        if (json.has("password") && !json.get("password").asText().isBlank()) {
            String password = requiredText(json, "password");
            validatePassword(password);
            user.setPasswordHash(com.zl.ai.gladosclaw.web.PasswordHashing.hash(password));
        }
    }

    private ObjectNode sanitizedUser(String username, TeamConfig.TeamUser user) {
        ObjectNode node = WebUtils.MAPPER.createObjectNode();
        node.put("username", username);
        node.put("displayName", user.getDisplayName() == null ? "" : user.getDisplayName());
        node.put("avatar", user.getAvatar() == null ? "" : user.getAvatar());
        node.put("role", user.getRole());
        node.put("identitySource", user.getIdentitySource() == null ? "" : user.getIdentitySource());
        node.put("enabled", user.isEnabled());
        node.put("providerAccountBound", user.getProviderAccountId() != null && !user.getProviderAccountId().isBlank());
        return node;
    }

    private String userId(String path) {
        return URLDecoder.decode(path.substring("/api/team/users/".length()), StandardCharsets.UTF_8);
    }

    private static String requiredText(JsonNode json, String field) {
        String value = json.path(field).asText(null);
        if (value == null || value.isBlank()) throw new IllegalArgumentException(field + " 必填");
        return value.trim();
    }

    private static String limitedText(JsonNode json, String field, int max) {
        String value = json.path(field).asText("").trim();
        if (value.length() > max) throw new IllegalArgumentException(field + " 过长");
        return value;
    }

    private static void requireBoolean(JsonNode json, String field) {
        if (!json.has(field) || !json.get(field).isBoolean()) throw new IllegalArgumentException(field + " 必须是布尔值");
    }

    private static void validateUsername(String username) {
        if (!username.matches("[A-Za-z0-9._-]{1,64}")) throw new IllegalArgumentException("用户名必须为 1-64 位字母数字/._-");
    }

    private static void validatePassword(String password) {
        if (password.length() < 8 || password.length() > 256) throw new IllegalArgumentException("密码长度必须为 8-256 位");
    }

    private static String identitySource(JsonNode json) {
        String source = requiredText(json, "identitySource");
        if (!List.of("password", "trusted-proxy", "oidc").contains(source)) throw new IllegalArgumentException("身份来源无效");
        return source;
    }

    private void setRole(HttpExchange exchange, String path, String cors, String operator)
            throws IOException {
        String target = java.net.URLDecoder.decode(
                path.substring("/api/team/users/".length(), path.length() - "/role".length()),
                java.nio.charset.StandardCharsets.UTF_8);
        JsonNode json = WebUtils.MAPPER.readTree(WebUtils.readRequestBodyLimited(exchange));
        String role = json == null ? null : json.path("role").asText(null);
        if (role == null || role.isBlank()) {
            WebUtils.sendJson(exchange, 400, WebUtils.errorJson("role is required"), cors);
            return;
        }
        TeamConfig team = config.getTeam();
        TeamConfig.TeamUser user = team == null ? null : team.getUser(target);
        if (user == null) {
            WebUtils.sendJson(exchange, 404, WebUtils.errorJson("用户不存在: " + target), cors);
            return;
        }
        if (team.getRoles() != null && !team.getRoles().containsKey(role)) {
            WebUtils.sendJson(exchange, 400, WebUtils.errorJson("未知角色: " + role), cors);
            return;
        }
        // 最后 owner 保护：不得把最后一个启用 owner 降级/禁用
        if (isLastOwner(team, target) && !OWNER_ROLE.equals(role)) {
            WebUtils.sendJson(exchange, 400,
                    WebUtils.errorJson("不能降级/禁用最后一个 owner，请先提升其他用户为 owner"), cors);
            return;
        }
        String oldRole = user.getRole();
        user.setRole(role);
        WebUtils.saveConfig(config, logger);
        AuditLog.event("team.setRole", operator, target, oldRole + "->" + role);
        ObjectNode result = WebUtils.MAPPER.createObjectNode();
        result.put("username", target);
        result.put("role", role);
        WebUtils.sendJson(exchange, 200, result, cors);
    }

    private void sendProfile(HttpExchange exchange, String cors, String username) throws IOException {
        TeamConfig.TeamUser user = config.getTeam() == null ? null : config.getTeam().getUser(username);
        ObjectNode profile = WebUtils.MAPPER.createObjectNode();
        profile.put("username", username == null ? "" : username);
        if (user != null) {
            profile.put("displayName", user.getDisplayName() == null ? "" : user.getDisplayName());
            profile.put("avatar", user.getAvatar() == null ? "" : user.getAvatar());
            profile.put("role", user.getRole());
            profile.put("identitySource", user.getIdentitySource() == null ? "" : user.getIdentitySource());
            profile.set("preferences", WebUtils.MAPPER.valueToTree(user.getPreferences()));
            // Agent 范围（FR-TM-R02）：空列表 = 允许全部（保守语义由服务端消费方定义）
            profile.set("allowedAgents", WebUtils.MAPPER.valueToTree(
                    config.getTeam().roleFor(username) == null ? List.of()
                            : config.getTeam().roleFor(username).getAgents()));
        }
        WebUtils.sendJson(exchange, 200, profile, cors);
    }

    private void updateProfile(HttpExchange exchange, String cors, String username) throws IOException {
        if (username == null || username.isBlank()) {
            WebUtils.sendJson(exchange, 403, WebUtils.errorJson("无用户身份，禁止修改 Profile"), cors);
            return;
        }
        TeamConfig team = config.getTeam();
        TeamConfig.TeamUser user = team == null ? null : team.getUser(username);
        if (user == null) {
            WebUtils.sendJson(exchange, 404, WebUtils.errorJson("用户不存在: " + username), cors);
            return;
        }
        JsonNode json = WebUtils.MAPPER.readTree(WebUtils.readRequestBodyLimited(exchange));
        // 仅本人可更新，且只能改 Profile 字段；认证字段（passwordHash/role/enabled）不可经此端点修改
        if (json.hasNonNull("displayName")) user.setDisplayName(json.get("displayName").asText());
        if (json.hasNonNull("avatar")) user.setAvatar(json.get("avatar").asText());
        if (json.has("preferences") && json.get("preferences").isObject()) {
            Map<String, Object> prefs = WebUtils.MAPPER.convertValue(json.get("preferences"), Map.class);
            user.setPreferences(prefs);
        }
        WebUtils.saveConfig(config, logger);
        AuditLog.event("team.profile.update", username, username, "updated");
        WebUtils.sendJson(exchange, 200, WebUtils.successJson("Profile 已更新"), cors);
    }

    // ==================== FR-TM-R03：每人 Provider 账号 ====================

    /** 账号存储（懒创建；密钥材料绝不回传）。 */
    private com.zl.ai.gladosclaw.team.ProviderAccountStore accountStore() {
        return new com.zl.ai.gladosclaw.team.ProviderAccountStore(config.getWorkspacePath());
    }

    /** GET /api/team/accounts：本人账号列表（脱敏）。 */
    private void sendAccounts(HttpExchange exchange, String cors, String username) throws IOException {
        if (username == null || username.isBlank()) {
            WebUtils.sendJson(exchange, 403, WebUtils.errorJson("无用户身份"), cors);
            return;
        }
        ArrayNode items = WebUtils.MAPPER.createArrayNode();
        for (var account : accountStore().list(username)) {
            ObjectNode node = items.addObject();
            node.put("accountId", account.accountId);
            node.put("provider", account.provider);
            node.put("modelPreference", account.modelPreference == null ? "" : account.modelPreference);
            node.put("enabled", account.enabled);
            node.put("keySource", account.keySource == null ? "encrypted" : account.keySource);
        }
        ObjectNode result = WebUtils.MAPPER.createObjectNode();
        result.set("accounts", items);
        WebUtils.sendJson(exchange, 200, result, cors);
    }

    /** PUT /api/team/accounts：本人保存/更新账号绑定（密钥经请求体传入，绝不落日志）。 */
    private void saveAccount(HttpExchange exchange, String cors, String username) throws IOException {
        if (username == null || username.isBlank()) {
            WebUtils.sendJson(exchange, 403, WebUtils.errorJson("无用户身份"), cors);
            return;
        }
        JsonNode json = WebUtils.MAPPER.readTree(WebUtils.readRequestBodyLimited(exchange));
        String accountId = json == null ? null : json.path("accountId").asText(null);
        String provider = json == null ? null : json.path("provider").asText(null);
        if (accountId == null || accountId.isBlank() || provider == null || provider.isBlank()) {
            WebUtils.sendJson(exchange, 400, WebUtils.errorJson("provider 与 accountId 必填"), cors);
            return;
        }
        try {
            var sanitized = accountStore().save(
                    username,
                    provider,
                    accountId,
                    json.path("modelPreference").asText(""),
                    json.path("apiKey").asText(""),
                    json.path("enabled").asBoolean(true));
            AuditLog.event("team.account.save", username, provider + "/" + accountId, "saved");
            ObjectNode node = WebUtils.MAPPER.createObjectNode();
            node.put("accountId", sanitized.accountId);
            node.put("provider", sanitized.provider);
            node.put("enabled", sanitized.enabled);
            node.put("keySource", sanitized.keySource);
            WebUtils.sendJson(exchange, 200, node, cors);
        } catch (IllegalArgumentException e) {
            WebUtils.sendJson(exchange, 400, WebUtils.errorJson(e.getMessage()), cors);
        }
    }

    /** DELETE /api/team/accounts/{id}：仅本人可删。 */
    private void deleteAccount(HttpExchange exchange, String path, String cors, String username)
            throws IOException {
        if (username == null || username.isBlank()) {
            WebUtils.sendJson(exchange, 403, WebUtils.errorJson("无用户身份"), cors);
            return;
        }
        String accountId = java.net.URLDecoder.decode(
                path.substring("/api/team/accounts/".length()), java.nio.charset.StandardCharsets.UTF_8);
        boolean removed = accountStore().delete(username, accountId);
        if (!removed) {
            WebUtils.sendJson(exchange, 404, WebUtils.errorJson("账号不存在或不属于当前用户"), cors);
            return;
        }
        AuditLog.event("team.account.delete", username, accountId, "deleted");
        WebUtils.sendJson(exchange, 200, WebUtils.successJson("账号绑定已删除"), cors);
    }

    /** 最后 owner 保护（FR-TM-R02）。 */
    static boolean isLastOwner(TeamConfig team, String target) {
        if (team == null || team.getUsers() == null) return false;
        TeamConfig.TeamUser targetUser = team.getUser(target);
        if (targetUser == null || !OWNER_ROLE.equals(targetUser.getRole()) || !targetUser.isEnabled()) {
            return false;
        }
        long otherOwners = team.getUsers().entrySet().stream()
                .filter(entry -> !target.equals(entry.getKey()))
                .filter(entry -> entry.getValue().isEnabled())
                .filter(entry -> OWNER_ROLE.equals(entry.getValue().getRole()))
                .count();
        return otherOwners == 0;
    }
}
