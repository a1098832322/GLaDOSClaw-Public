package com.zl.ai.gladosclaw.config;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import lombok.Getter;
import lombok.Setter;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Optional human-team identity and role configuration. Disabled by default. */
@JsonIgnoreProperties(ignoreUnknown = true)
public class TeamConfig {
    @Getter
    @Setter
    private boolean enabled;
    @Getter
    @Setter
    private String defaultRole = "guest";
    @Getter
    private Map<String, TeamUser> users = new LinkedHashMap<>();
    @Getter
    private Map<String, TeamRole> roles = defaultRoles();
    /** Git 协作署名（FR-TM-R07）：默认关闭，关闭时保持现有 Git 行为。 */
    private CoAuthor coAuthor = new CoAuthor();
    /** FR-TM-R03：个人 Provider 账号认证失败时是否回退到全局账号（默认开启）。 */
    @Getter
    @Setter
    private boolean providerAccountFallback = true;

    public void setUsers(Map<String, TeamUser> users) { this.users = users == null ? new LinkedHashMap<>() : users; }

    public void setRoles(Map<String, TeamRole> roles) { this.roles = roles == null ? defaultRoles() : roles; }

    public CoAuthor getCoAuthor() {
        if (coAuthor == null) coAuthor = new CoAuthor();
        return coAuthor;
    }
    public void setCoAuthor(CoAuthor coAuthor) { this.coAuthor = coAuthor == null ? new CoAuthor() : coAuthor; }

    /** FR-TM-R07 配置：开关 + 邮箱域（用于从用户名推导署名邮箱，未知则跳过）。 */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class CoAuthor {
        @Getter
        @Setter
        private boolean enabled;
        @Getter
        private String emailDomain = "";

        public void setEmailDomain(String emailDomain) {
            this.emailDomain = emailDomain == null ? "" : emailDomain.trim();
        }
    }

    public TeamUser getUser(String username) {
        return username == null || users == null ? null : users.get(username);
    }

    /**
     * 用户名在存储层面是否会发生碰撞（需求 §13.6 / 验收 §1 P0）。
     *
     * <p>日记隔离目录与 DREAMS.md 分区标记由 {@code ActorScopes.normalize} 生成。该标识
     * <b>保留大小写</b>，因此正常用户名各自独立；碰撞只发生在大小写不敏感的文件系统
     * （macOS 默认 / Windows）上仅大小写不同的两个用户名之间——它们会落到同一个目录。
     * 这里把它们找出来，让配置校验拒绝启动，而不是让两个账号静默共用日记。</p>
     *
     * @return 冲突描述；没有冲突时返回 null
     */
    public String userIdentityCollision() {
        if (users == null || users.isEmpty()) return null;
        var collision = com.zl.ai.gladosclaw.util.ActorScopes.findEquivalents(users.keySet());
        if (collision.isEmpty()) return null;
        var pair = collision.get();
        return "团队用户名在日记隔离目录下会碰撞：" + pair.get(0) + " 与 " + pair.get(1)
                + "（大小写不敏感的文件系统上会落到同一目录）。请改名或删除其中之一后重启。";
    }

    public TeamRole roleFor(String username) {
        TeamUser user = getUser(username);
        String roleName = user == null || user.getRole() == null || user.getRole().isBlank()
                ? defaultRole : user.getRole();
        return roles == null ? null : roles.get(roleName);
    }

    private static Map<String, TeamRole> defaultRoles() {
        Map<String, TeamRole> defaults = new LinkedHashMap<>();
        defaults.put("guest", TeamRole.of("view", List.of("operator.read", "operator.write"), "required"));
        defaults.put("maintainer", TeamRole.of("write",
                List.of("operator.read", "operator.write", "operator.approvals"), "inherit"));
        defaults.put("owner", TeamRole.of("write",
                List.of("operator.read", "operator.write", "operator.approvals", "operator.audit", "operator.channels", "operator.admin"), "inherit"));
        return defaults;
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class TeamUser {
        @Getter
        @Setter
        private String displayName;
        @Getter
        @Setter
        private String avatar;
        @Getter
        @Setter
        private String role = "guest";
        @Getter
        @Setter
        private String identitySource = "password";
        @Getter
        @Setter
        private String passwordHash;

        /** 一次性恢复码哈希（只存哈希）；身份来源不是 password 的用户不参与本地密码找回。 */
        @Getter
        @Setter
        private String passwordRecoveryHash;

        /** 恢复码生成时间（epoch 毫秒），仅用于界面展示与审计。 */
        @Getter
        @Setter
        private Long passwordRecoveryCreatedAt;

        @Getter
        @Setter
        private String providerAccountId;
        @Getter
        @Setter
        private boolean enabled = true;
        /** 个人 UI/模型偏好（FR-TM-R01）：与认证字段分离，仅本人/授权 owner 可改。 */
        @Getter
        private Map<String, Object> preferences = new LinkedHashMap<>();

        public void setPreferences(Map<String, Object> preferences) {
            this.preferences = preferences == null ? new LinkedHashMap<>() : preferences;
        }
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class TeamRole {
        @Getter
        @Setter
        private String sessionsOthers = "view";
        @Getter
        private List<String> agents = new ArrayList<>();
        @Getter
        private List<String> scopes = new ArrayList<>();
        @Getter
        @Setter
        private String sandbox = "inherit";

        public static TeamRole of(String sessionsOthers, List<String> scopes, String sandbox) {
            TeamRole role = new TeamRole();
            role.sessionsOthers = sessionsOthers;
            role.scopes = new ArrayList<>(scopes);
            role.sandbox = sandbox;
            return role;
        }

        public void setAgents(List<String> agents) { this.agents = agents == null ? new ArrayList<>() : agents; }

        public void setScopes(List<String> scopes) { this.scopes = scopes == null ? new ArrayList<>() : scopes; }

    }
}
