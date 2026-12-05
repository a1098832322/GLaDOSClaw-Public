package com.zl.ai.gladosclaw.config;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.zl.ai.gladosclaw.security.SandboxMode;
import lombok.Getter;
import lombok.Setter;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

/**
 * Unified security policy for agent file/process capabilities.
 *
 * <p>v3（当前）收敛为四组设置：授权审批模式（{@link ApprovalMode}）、文件与工作空间访问
 * （{@link FileAccessScope}）、命令审批规则（{@link CommandRule}）、安全审计 AI
 * （{@link AuditAiConfig}）。目录范围只决定可访问哪些目录，不再联动审批严格程度。</p>
 *
 * <p>v2 及更早字段（sandboxMode/sandboxBackend/applicationFallback/networkPolicy/
 * requireApprovalForDangerFullAccess/requireApprovalForSensitiveOperations/
 * allowWorkspaceOutsideAccess/approvalPreset/applicationGuard）仅用于迁移解析与向后兼容，
 * 不再参与新策略运行判定（见 {@link #migrateLegacyToV3()}）。</p>
 */
public class AgentSecurityConfig {
    public static final int CURRENT_APPROVAL_POLICY_VERSION = 4;

    /**
     * 授权审批模式：手动 / 自动 / 全自动（§4.1，三档）。
     *
     * <p>SMART 已并入 AUTO（E1，决策见安全模型需求）。历史配置或 API 中的
     * {@code SMART} 值由 {@link #migrateLegacyApprovalMode(String)} 映射为
     * {@code AUTO}，运行时不再存在 SMART 枚举值。</p>
     */
    public enum ApprovalMode {
        MANUAL, AUTO, FULL_AUTO;

        /**
         * 迁移旧档位字符串（含已删除的 {@code SMART}）为三档之一。
         * {@code SMART} → {@code AUTO}；未知值 → {@code AUTO}（安全默认，可被
         * lowerAutomation 收紧）。返回 null 表示输入为空。
         */
        public static ApprovalMode migrateLegacy(String raw) {
            if (raw == null || raw.isBlank()) return null;
            return switch (raw.trim().toUpperCase(Locale.ROOT)) {
                case "MANUAL" -> MANUAL;
                case "FULL_AUTO" -> FULL_AUTO;
                case "SMART", "AUTO" -> AUTO;
                default -> AUTO;
            };
        }

        /**
         * 反序列化入口：旧 config.json 里的 {@code "SMART"} 必须映射为 {@code AUTO}
         * 而不是抛异常。否则整份配置解析失败会回落 {@code Config.defaultConfig()}，
         * 用户已配置的 Provider/密钥会被静默丢弃。迁移标记由
         * {@link AgentSecurityConfig#isApprovalModeMigratedFromSmart()} 单独暴露。
         */
        @com.fasterxml.jackson.annotation.JsonCreator
        public static ApprovalMode fromWire(String raw) {
            ApprovalMode migrated = migrateLegacy(raw);
            return migrated == null ? AUTO : migrated;
        }

        /** 是否为已删除的旧「智能」档。 */
        public static boolean isLegacySmart(String raw) {
            return raw != null && "SMART".equalsIgnoreCase(raw.trim());
        }
    }

    /** 文件与工作空间访问范围：只决定 where，读写是否授权由模式决定（§6.1）。 */
    public enum FileAccessScope { WORKSPACE_ONLY, HOST_ACCESSIBLE }

    // ---- 以下为 v2 及更早的旧枚举，仅保留解析兼容，不参与新策略运行判定 ----
    public enum SandboxBackend { AUTO, SYSTEM, APPLICATION }
    public enum ApplicationFallback { BLOCK_EXEC, APPLICATION_INTERCEPT }
    public enum NetworkPolicy { SSRF_GUARDED, DISABLED, ALLOW }
    /** 旧审批预设；v3 由 {@link ApprovalMode} 替代，禁止机械映射（§14.1）。 */
    public enum ApprovalPreset { DEFAULT_APPROVAL, AUTO_EDIT, RESTRICTED_FULL_AUTO }
    public enum ApprovalMigrationState { ACTIVE_V2, ACTIVE_V3, MIGRATION_REQUIRED, DEFERRED_LEGACY }

    /** 命令审批规则的匹配类型（§7.2）：程序名/命令结构匹配（默认）或可选正则兼容。 */
    public enum RuleMatchType { EXECUTABLE, REGEX }

    /** 命令审批规则。命中任意启用规则即触发一次审批，多条命中合并说明（§7.1/7.2）。 */
    public record CommandRule(
            String id,
            String name,
            boolean enabled,
            RuleMatchType matchType,
            String pattern,
            String description,
            int revision) {
        public CommandRule {
            id = id == null || id.isBlank() ? newRuleId(name) : id.trim();
            name = name == null || name.isBlank() ? id : name.trim();
            pattern = pattern == null ? "" : pattern.trim();
            matchType = matchType == null ? RuleMatchType.EXECUTABLE : matchType;
            description = description == null ? "" : description.trim();
            revision = Math.max(0, revision);
        }

        private static String newRuleId(String name) {
            String base = name == null ? "rule" : name.trim().toLowerCase(Locale.ROOT)
                    .replaceAll("[^a-z0-9]+", "-").replaceAll("(^-|-$)", "");
            String suffix = UUID.randomUUID().toString().substring(0, 8);
            return "rule-" + (base.isEmpty() ? "custom" : base) + "-" + suffix;
        }

        public CommandRule withRevision(int next) {
            return new CommandRule(id, name, enabled, matchType, pattern, description, next);
        }

        public static CommandRule executable(String id, String name, boolean enabled,
                                             String pattern, String description) {
            return new CommandRule(id, name, enabled, RuleMatchType.EXECUTABLE, pattern, description, 1);
        }
    }

    /** 安全审计 AI 配置（§8.1）：默认关闭；开启时必须选择已配置、可用的模型路由。 */
    public static class AuditAiConfig {
        @Getter
        @Setter
        private boolean enabled;
        private String model = "";

        public String getModel() { return model == null ? "" : model; }
        public void setModel(String model) { this.model = model == null ? "" : model.trim(); }

        public boolean isUsable() { return enabled && !getModel().isBlank(); }

        public AuditAiConfig copy() {
            AuditAiConfig copy = new AuditAiConfig();
            copy.enabled = enabled;
            copy.model = model;
            return copy;
        }
    }

    // =====================================================================
    // v3 新字段（唯一参与运行判定的安全配置）
    // =====================================================================

    @Getter
    private ApprovalMode approvalMode = ApprovalMode.AUTO;
    /**
     * E1 迁移标记：旧配置的 {@code SMART}（已删除）被迁移为 {@code AUTO} 时置位。
     * 迁移是**放宽**方向，前端据此显示一次性提示「自动（曾智能）」并提供一键切回
     * MANUAL 入口（完成定义第 13/30 项）。用户显式选择档位后清除。
     */
    private boolean approvalModeMigratedFromSmart;
    @Getter
    private FileAccessScope fileAccess = FileAccessScope.WORKSPACE_ONLY;
    /** Cron 任务权限上限；管理员可收紧，默认保持 FULL_AUTO 兼容旧行为。 */
    @Getter
    @Setter
    private ApprovalMode cronPermissionCeiling = ApprovalMode.FULL_AUTO;
    private List<CommandRule> commandRules = defaultCommandRules();
    private AuditAiConfig auditAi = new AuditAiConfig();
    /**
     * N-16：同一 root 执行树的待审批卡上限（达到即暂停该 root 的新派发）。
     * 有界到 [1,100]；默认 3 沿用既有产品口径。
     */
    private int maxPendingApprovalsPerRoot = 3;

    /**
     * E4：macOS/Linux 读隔离逃生开关。默认 {@code false}（读隔离开启，敏感路径被遮蔽）；
     * 置 {@code true} 后沙箱回退到"仅限制写入、读取完全放开"，UI 必须明确警示。
     */
    @Getter
    @Setter
    private boolean sandboxAllowReadAll;

    // =====================================================================
    // 旧字段（迁移解析与向后兼容；不参与新策略运行判定）
    // =====================================================================

    /** Legacy field retained for config compatibility; workspace access is read/write by default. */
    @Getter
    private SandboxMode sandboxMode = SandboxMode.WORKSPACE_WRITE;
    @Getter
    private SandboxBackend sandboxBackend = SandboxBackend.AUTO;
    @Getter
    private ApplicationFallback applicationFallback = ApplicationFallback.BLOCK_EXEC;
    @Getter
    private NetworkPolicy networkPolicy = NetworkPolicy.SSRF_GUARDED;
    @Getter
    @Setter
    private boolean requireApprovalForDangerFullAccess = true;
    @Getter
    @Setter
    private boolean requireApprovalForSensitiveOperations = true;
    @Getter
    @Setter
    private boolean allowWorkspaceOutsideAccess;
    @Getter
    private ApprovalPreset approvalPreset = ApprovalPreset.DEFAULT_APPROVAL;
    @Getter
    private int approvalPolicyVersion = CURRENT_APPROVAL_POLICY_VERSION;
    @JsonIgnore
    private boolean approvalMigrationRequired;
    @JsonIgnore
    private ApprovalMigrationState approvalMigrationState = ApprovalMigrationState.ACTIVE_V3;
    private ApplicationGuard applicationGuard = new ApplicationGuard();

    // =====================================================================
    // v3 访问器
    // =====================================================================

    public void setApprovalMode(ApprovalMode mode) {
        this.approvalMode = mode == null ? ApprovalMode.AUTO : mode;
    }

    /** E1：是否为从旧「智能」档迁移来的自动模式（前端展示「自动（曾智能）」）。 */
    public boolean isApprovalModeMigratedFromSmart() {
        return approvalModeMigratedFromSmart;
    }

    public void setApprovalModeMigratedFromSmart(boolean migrated) {
        this.approvalModeMigratedFromSmart = migrated;
    }

    /** 标记本次加载的旧配置曾使用已删除的 SMART 档。 */
    @JsonIgnore
    public void markApprovalModeMigratedFromSmart() {
        this.approvalModeMigratedFromSmart = true;
    }

    /** 用户显式选择档位（或一键切回 MANUAL）后，迁移提示不再出现。 */
    @JsonIgnore
    public void clearApprovalModeMigrationNotice() {
        this.approvalModeMigratedFromSmart = false;
    }

    /** N-16：同一 root 待审批卡上限；越界输入收敛到 [1,100]。 */
    public int getMaxPendingApprovalsPerRoot() {
        return Math.max(1, Math.min(100, maxPendingApprovalsPerRoot));
    }

    public void setMaxPendingApprovalsPerRoot(int value) {
        this.maxPendingApprovalsPerRoot = Math.max(1, Math.min(100, value));
    }

    public void setFileAccess(FileAccessScope scope) {
        this.fileAccess = scope == null ? FileAccessScope.WORKSPACE_ONLY : scope;
    }

    public List<CommandRule> getCommandRules() {
        return commandRules == null || commandRules.isEmpty()
                ? defaultCommandRules() : List.copyOf(commandRules);
    }

    public void setCommandRules(List<CommandRule> rules) {
        this.commandRules = rules == null ? new ArrayList<>() : new ArrayList<>(rules);
    }

    public AuditAiConfig getAuditAi() {
        if (auditAi == null) auditAi = new AuditAiConfig();
        return auditAi;
    }

    public void setAuditAi(AuditAiConfig auditAi) {
        this.auditAi = auditAi == null ? new AuditAiConfig() : auditAi;
    }

    /** 是否命中启用命令规则中的任意一条（供决策链复用，不在此判定模式）。 */
    @JsonIgnore
    public boolean hasEnabledCommandRules() {
        return getCommandRules().stream().anyMatch(rule -> rule.enabled() && !rule.pattern().isBlank());
    }

    // =====================================================================
    // 旧访问器（仅保留给迁移与旧代码编译；新代码应使用 v3 字段）
    // =====================================================================

    public void setSandboxMode(SandboxMode sandboxMode) {
        // READ_ONLY was the old name for the restricted mode. Restricted mode now
        // means read/write inside workspace, so normalize it for compatibility.
        this.sandboxMode = sandboxMode == SandboxMode.READ_ONLY
                ? SandboxMode.WORKSPACE_WRITE
                : (sandboxMode == null ? SandboxMode.WORKSPACE_WRITE : sandboxMode);
    }

    public void setSandboxBackend(SandboxBackend sandboxBackend) {
        this.sandboxBackend = sandboxBackend == null ? SandboxBackend.AUTO : sandboxBackend;
    }

    public void setApplicationFallback(ApplicationFallback applicationFallback) {
        this.applicationFallback = applicationFallback == null ? ApplicationFallback.BLOCK_EXEC : applicationFallback;
    }

    public void setNetworkPolicy(NetworkPolicy networkPolicy) {
        this.networkPolicy = networkPolicy == null ? NetworkPolicy.SSRF_GUARDED : networkPolicy;
    }

    public void setApprovalPreset(ApprovalPreset value) {
        this.approvalPreset = value == null ? ApprovalPreset.DEFAULT_APPROVAL : value;
    }

    public void setApprovalPolicyVersion(int value) {
        this.approvalPolicyVersion = value <= 0 ? 1 : value;
        this.approvalMigrationRequired = this.approvalPolicyVersion < CURRENT_APPROVAL_POLICY_VERSION;
    }

    @JsonIgnore
    public boolean isApprovalMigrationRequired() { return approvalMigrationRequired; }

    @JsonIgnore
    public ApprovalMigrationState getApprovalMigrationState() { return approvalMigrationState; }

    @JsonIgnore
    public boolean isV3Active() {
        return !approvalMigrationRequired && approvalPolicyVersion >= CURRENT_APPROVAL_POLICY_VERSION;
    }

    /** 标记旧配置需要显式迁移；新模式在确认前保持未激活（§14.1）。 */
    @JsonIgnore
    public void markApprovalMigrationRequired(boolean required) {
        this.approvalMigrationRequired = required;
        if (required) {
            approvalPolicyVersion = 1;
            approvalMigrationState = ApprovalMigrationState.MIGRATION_REQUIRED;
        }
    }

    /**
     * 用户在迁移期明确推迟选择新策略。仅迁移期可用；用户一旦选择新策略
     * （{@link #markApprovalPolicyMigrated()}）该旧闸门不再生效（§14.1）。
     */
    @JsonIgnore
    public void deferApprovalMigration() {
        approvalMigrationRequired = true;
        approvalMigrationState = ApprovalMigrationState.DEFERRED_LEGACY;
        approvalPolicyVersion = 1;
    }

    /** 明确采用新策略 schema：以新默认值激活（不迁移旧配置，旧字段不再参与判定）。 */
    public void markApprovalPolicyMigrated() {
        approvalPolicyVersion = CURRENT_APPROVAL_POLICY_VERSION;
        approvalMigrationRequired = false;
        approvalMigrationState = ApprovalMigrationState.ACTIVE_V3;
    }

    /** Invalidates grants after a security-affecting hot update. */
    public void bumpApprovalPolicyVersion() {
        approvalPolicyVersion = Math.max(CURRENT_APPROVAL_POLICY_VERSION, approvalPolicyVersion) + 1;
        approvalMigrationRequired = false;
        approvalMigrationState = ApprovalMigrationState.ACTIVE_V3;
    }

    @JsonIgnore
    public SandboxMode getEffectiveSandboxMode() {
        return fileAccess == FileAccessScope.HOST_ACCESSIBLE
                ? SandboxMode.DANGER_FULL_ACCESS : SandboxMode.WORKSPACE_WRITE;
    }

    public ApplicationGuard getApplicationGuard() {
        if (applicationGuard == null) applicationGuard = new ApplicationGuard();
        return applicationGuard;
    }

    public void setApplicationGuard(ApplicationGuard applicationGuard) {
        this.applicationGuard = applicationGuard == null ? new ApplicationGuard() : applicationGuard;
    }

    @JsonIgnore
    public boolean isRestricted() { return fileAccess == FileAccessScope.WORKSPACE_ONLY; }

    public static class ApplicationGuard {
        @Getter
        @Setter
        private boolean commandBlacklistEnabled = true;
        private List<String> commandBlacklist = new ArrayList<>();

        public List<String> getCommandBlacklist() {
            return commandBlacklist == null ? new ArrayList<>() : commandBlacklist;
        }

        public void setCommandBlacklist(List<String> commandBlacklist) {
            this.commandBlacklist = commandBlacklist == null ? new ArrayList<>() : new ArrayList<>(commandBlacklist);
        }
    }

    /** 可见、可编辑的初始命令规则（§7.4）；用户可以禁用或删除，删除后不得用隐藏同类规则补回。 */
    public static List<CommandRule> defaultCommandRules() {
        return List.of(
                CommandRule.executable("rule-system-elevation", "系统提权需审批", true, "sudo",
                        "系统权限变更前审查（sudo 及其变体）"),
                CommandRule.executable("rule-identity-switch", "切换身份需审批", true, "su",
                        "切换到其他用户前审查"),
                CommandRule.executable("rule-recursive-delete", "批量递归删除需审批", true, "rm -rf",
                        "批量递归删除前审查，防止误删"),
                CommandRule.executable("rule-recursive-delete-2", "递归删除需审批", true, "rm -r",
                        "递归删除前审查"),
                CommandRule.executable("rule-disk-format", "磁盘格式化需审批", true, "mkfs",
                        "磁盘格式化操作前审查"),
                CommandRule.executable("rule-disk-layout", "磁盘分区需审批", true, "fdisk",
                        "磁盘分区操作前审查"),
                CommandRule.executable("rule-disk-copy", "磁盘写操作需审批", true, "dd",
                        "磁盘级复制/写入（dd 系列）前审查"),
                CommandRule.executable("rule-shutdown", "关闭服务需审批", true, "shutdown",
                        "系统或服务关闭前审查"),
                CommandRule.executable("rule-reboot", "重启需审批", true, "reboot",
                        "重启系统前审查"),
                CommandRule.executable("rule-poweroff", "断电需审批", true, "poweroff",
                        "系统断电前审查"),
                CommandRule.executable("rule-upload-curl", "向外上传需审批", true, "curl -F",
                        "通过 curl 上传数据到外部前审查"),
                CommandRule.executable("rule-upload-curl-t", "向外上传需审批", true, "curl -T",
                        "通过 curl 上传文件到外部前审查"),
                CommandRule.executable("rule-upload-scp", "向外上传需审批", true, "scp",
                        "通过 scp 向外传输文件前审查"));
    }
}
