package com.zl.ai.gladosclaw.config;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.zl.ai.gladosclaw.security.OutboundMediaPolicy;
import lombok.Getter;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * 插件 BOT 通道专用安全策略（FR-BOT-S01）。
 *
 * <p>只影响来自<b>已启用并已通过身份校验</b>的该通道请求，不改变 Web、CLI、桌面和其他
 * 通道的全局审批行为。存储位置为 {@code channels.<channelId>.settings.security}，
 * 与 {@link AgentSecurityConfig} 相互独立。</p>
 *
 * <p>本类不新建第二套安全引擎：解析结果最终仍交给
 * {@code ApprovalPolicyEngine} 判定，并继续受系统硬闸门、身份校验、命令规则、
 * 敏感路径与工作空间边界约束。</p>
 *
 * <p>旧配置没有 {@code security} 字段时按 {@link Mode#INHERIT} 读取，行为与扩展前一致。</p>
 */
public class ChannelSecurityPolicy {

    /** 策略模式（§6.2）。 */
    public enum Mode {
        /** 继承全局：BOT 请求沿用全局审批模式，兼容现状。 */
        INHERIT,
        /** 远程安全（推荐默认）：低风险自动放行，需要人工确认时按回退策略处理，不弹桌面窗口。 */
        REMOTE_SAFE,
        /** 远程自定义：高级用户显式配置工具、文件范围、命令白名单与网络目标。 */
        REMOTE_CUSTOM,
        /** 继承全局但无桌面等待：其他规则按全局执行，一旦需要桌面审批则转拒绝。 */
        INHERIT_NO_UI_WAIT
    }

    /** 审批无 UI 回退（§6.3）。 */
    public enum ApprovalFallback {
        /** 需要人工确认时立即拒绝，不创建长期挂起的桌面审批卡。 */
        DENY,
        /** 继续按现有全局机制处理（可能等待桌面弹窗）。 */
        INHERIT,
        /** 发送一次性审批码，等待远程确认（阶段三）。 */
        REMOTE_APPROVAL
    }

    /** 进程执行策略。 */
    public enum ProcessPolicy {
        /** 禁止任何进程执行。 */
        DENY,
        /** 仅允许命令白名单内的可执行文件。 */
        ALLOWLIST,
        /** 按全局策略处理。 */
        INHERIT
    }

    /** 网络访问策略。 */
    public enum NetworkPolicy {
        /** 禁止任何外部网络请求。 */
        DENY,
        /** 仅允许目标白名单内的地址。 */
        ALLOWLIST,
        /** 按全局策略处理。 */
        INHERIT
    }

    /** 远程模式下默认拒绝的控制面与权限管理工具（§6.1）。 */
    public static final Set<String> DEFAULT_DENIED_TOOLS =
            Set.of("gateway", "cron", "sessions_spawn", "sessions_send");

    public static final int MIN_EXECUTION_SECONDS = 30;
    public static final int MAX_EXECUTION_SECONDS = 1800;
    public static final int DEFAULT_EXECUTION_SECONDS = 300;
    public static final int MAX_PENDING_APPROVALS = 100;
    private static final int MAX_LIST_ENTRIES = 128;

    @Getter
    private Mode mode = Mode.INHERIT;
    private ApprovalFallback approvalFallback = ApprovalFallback.DENY;
    private AgentSecurityConfig.FileAccessScope fileAccess = AgentSecurityConfig.FileAccessScope.WORKSPACE_ONLY;
    private ProcessPolicy processPolicy = ProcessPolicy.ALLOWLIST;
    private NetworkPolicy networkPolicy = NetworkPolicy.INHERIT;
    private Set<String> allowedTools = Set.of();
    private Set<String> deniedTools = new LinkedHashSet<>(DEFAULT_DENIED_TOOLS);
    private List<String> allowedExecutables = List.of();
    private List<String> networkAllowlist = List.of();
    private OutboundMediaPolicy.MediaScope mediaOutbound = OutboundMediaPolicy.MediaScope.IMAGES_ONLY;
    private int maxExecutionSeconds = DEFAULT_EXECUTION_SECONDS;
    private int maxPendingApprovals;

    public ChannelSecurityPolicy() { }

    // ==================== 访问器 ====================

    public void setMode(Mode mode) { this.mode = mode == null ? Mode.INHERIT : mode; }

    public ApprovalFallback getApprovalFallback() {
        return approvalFallback == null ? ApprovalFallback.DENY : approvalFallback;
    }

    public void setApprovalFallback(ApprovalFallback approvalFallback) {
        this.approvalFallback = approvalFallback == null ? ApprovalFallback.DENY : approvalFallback;
    }

    public AgentSecurityConfig.FileAccessScope getFileAccess() {
        return fileAccess == null ? AgentSecurityConfig.FileAccessScope.WORKSPACE_ONLY : fileAccess;
    }

    public void setFileAccess(AgentSecurityConfig.FileAccessScope fileAccess) {
        this.fileAccess = fileAccess == null
                ? AgentSecurityConfig.FileAccessScope.WORKSPACE_ONLY : fileAccess;
    }

    public ProcessPolicy getProcessPolicy() {
        return processPolicy == null ? ProcessPolicy.ALLOWLIST : processPolicy;
    }

    public void setProcessPolicy(ProcessPolicy processPolicy) {
        this.processPolicy = processPolicy == null ? ProcessPolicy.ALLOWLIST : processPolicy;
    }

    public NetworkPolicy getNetworkPolicy() {
        return networkPolicy == null ? NetworkPolicy.INHERIT : networkPolicy;
    }

    public void setNetworkPolicy(NetworkPolicy networkPolicy) {
        this.networkPolicy = networkPolicy == null ? NetworkPolicy.INHERIT : networkPolicy;
    }

    public Set<String> getAllowedTools() { return allowedTools == null ? Set.of() : Set.copyOf(allowedTools); }
    public void setAllowedTools(Set<String> allowedTools) { this.allowedTools = copyTools(allowedTools); }

    public Set<String> getDeniedTools() {
        return deniedTools == null ? Set.of() : Set.copyOf(deniedTools);
    }

    public void setDeniedTools(Set<String> deniedTools) { this.deniedTools = copyTools(deniedTools); }

    public List<String> getAllowedExecutables() {
        return allowedExecutables == null ? List.of() : List.copyOf(allowedExecutables);
    }

    public void setAllowedExecutables(List<String> allowedExecutables) {
        this.allowedExecutables = copyEntries(allowedExecutables);
    }

    public List<String> getNetworkAllowlist() {
        return networkAllowlist == null ? List.of() : List.copyOf(networkAllowlist);
    }

    public void setNetworkAllowlist(List<String> networkAllowlist) {
        this.networkAllowlist = copyEntries(networkAllowlist);
    }

    public OutboundMediaPolicy.MediaScope getMediaOutbound() {
        return mediaOutbound == null ? OutboundMediaPolicy.MediaScope.IMAGES_ONLY : mediaOutbound;
    }

    public void setMediaOutbound(OutboundMediaPolicy.MediaScope mediaOutbound) {
        this.mediaOutbound = mediaOutbound == null
                ? OutboundMediaPolicy.MediaScope.IMAGES_ONLY : mediaOutbound;
    }

    public int getMaxExecutionSeconds() {
        return Math.max(MIN_EXECUTION_SECONDS, Math.min(MAX_EXECUTION_SECONDS, maxExecutionSeconds));
    }

    public void setMaxExecutionSeconds(int maxExecutionSeconds) {
        this.maxExecutionSeconds = maxExecutionSeconds <= 0 ? DEFAULT_EXECUTION_SECONDS : maxExecutionSeconds;
    }

    public int getMaxPendingApprovals() {
        return Math.max(0, Math.min(MAX_PENDING_APPROVALS, maxPendingApprovals));
    }

    public void setMaxPendingApprovals(int maxPendingApprovals) {
        this.maxPendingApprovals = Math.max(0, maxPendingApprovals);
    }

    /** 是否覆盖了全局策略（非 {@link Mode#INHERIT}）。 */
    @JsonIgnore
    public boolean isOverriding() { return getMode() != Mode.INHERIT; }

    /** 是否禁止等待桌面审批窗口。 */
    @JsonIgnore
    public boolean deniesDesktopWait() {
        return getMode() == Mode.INHERIT_NO_UI_WAIT
                || (isOverriding() && getApprovalFallback() != ApprovalFallback.INHERIT);
    }

    // ==================== 解析与序列化 ====================

    /**
     * 从通道 settings 解析策略。缺失或非 map 时返回默认的 {@link Mode#INHERIT} 策略，
     * 保证旧配置（无 {@code security} 字段）按兼容模式读取。
     */
    public static ChannelSecurityPolicy fromSettings(Map<String, Object> settings) {
        if (settings == null) return new ChannelSecurityPolicy();
        Object security = settings.get("security");
        if (!(security instanceof Map<?, ?> map)) return new ChannelSecurityPolicy();
        return fromMap(toKeyedMap(map));
    }

    /** 从 {@code security} 节点解析；未知枚举值退化为安全默认值而非抛错。 */
    public static ChannelSecurityPolicy fromMap(Map<String, Object> map) {
        ChannelSecurityPolicy policy = new ChannelSecurityPolicy();
        if (map == null || map.isEmpty()) return policy;
        policy.setMode(enumValue(Mode.class, map.get("mode"), Mode.INHERIT));
        policy.setApprovalFallback(enumValue(ApprovalFallback.class, map.get("approvalFallback"),
                ApprovalFallback.DENY));
        policy.setFileAccess(enumValue(AgentSecurityConfig.FileAccessScope.class, map.get("fileAccess"),
                AgentSecurityConfig.FileAccessScope.WORKSPACE_ONLY));
        policy.setProcessPolicy(enumValue(ProcessPolicy.class, map.get("processPolicy"), ProcessPolicy.ALLOWLIST));
        policy.setNetworkPolicy(enumValue(NetworkPolicy.class, map.get("networkPolicy"), NetworkPolicy.INHERIT));
        policy.setMediaOutbound(enumValue(OutboundMediaPolicy.MediaScope.class, map.get("mediaOutbound"),
                OutboundMediaPolicy.MediaScope.IMAGES_ONLY));
        policy.setAllowedTools(stringSet(map.get("allowedTools")));
        if (map.containsKey("deniedTools")) {
            policy.setDeniedTools(stringSet(map.get("deniedTools")));
        }
        policy.setAllowedExecutables(stringList(map.get("allowedExecutables")));
        policy.setNetworkAllowlist(stringList(map.get("networkAllowlist")));
        policy.setMaxExecutionSeconds(intValue(map.get("maxExecutionSeconds"), DEFAULT_EXECUTION_SECONDS));
        policy.setMaxPendingApprovals(intValue(map.get("maxPendingApprovals"), 0));
        return policy;
    }

    /** 序列化为 {@code settings.security} 节点（写入配置前调用 {@link #validate()}）。 */
    public Map<String, Object> toMap() {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("mode", getMode().name());
        map.put("approvalFallback", getApprovalFallback().name());
        map.put("fileAccess", getFileAccess().name());
        map.put("processPolicy", getProcessPolicy().name());
        map.put("networkPolicy", getNetworkPolicy().name());
        map.put("allowedTools", List.copyOf(getAllowedTools()));
        map.put("deniedTools", List.copyOf(getDeniedTools()));
        map.put("allowedExecutables", getAllowedExecutables());
        map.put("networkAllowlist", getNetworkAllowlist());
        map.put("mediaOutbound", getMediaOutbound().name());
        map.put("maxExecutionSeconds", getMaxExecutionSeconds());
        map.put("maxPendingApprovals", getMaxPendingApprovals());
        return map;
    }

    // ==================== 校验（§8.3） ====================

    /**
     * 服务端强制校验。任一条不满足即抛 {@link IllegalArgumentException}，
     * 调用方必须<b>保持旧配置不变</b>，绝不产生半更新状态。
     */
    public void validate() {
        Mode currentMode = getMode();
        if (currentMode == Mode.REMOTE_SAFE) {
            // §8.3-2：远程安全模式不得配置为任意工具全放行。
            for (String required : DEFAULT_DENIED_TOOLS) {
                if (!getDeniedTools().contains(required)) {
                    throw new IllegalArgumentException(
                            "远程安全模式必须拒绝控制面工具：" + required + "（不允许配置为全放行）");
                }
            }
            if (getFileAccess() == AgentSecurityConfig.FileAccessScope.HOST_ACCESSIBLE) {
                throw new IllegalArgumentException(
                        "远程安全模式的文件范围必须为仅工作空间，不能放开到宿主可访问");
            }
        }
        // §8.3-3：DENY 回退下不允许堆积待审批卡。
        if (getApprovalFallback() == ApprovalFallback.DENY && getMaxPendingApprovals() != 0) {
            throw new IllegalArgumentException("审批回退为「立即拒绝」时，待审批上限必须为 0");
        }
        // §8.3-4：命令白名单必须通过命令结构校验。
        for (String entry : getAllowedExecutables()) {
            validateExecutableRule(entry);
        }
        // §8.3-7：数量、大小、超时处于有限范围（访问器已收敛，这里复核入口值）。
        if (maxExecutionSeconds > MAX_EXECUTION_SECONDS || maxExecutionSeconds < MIN_EXECUTION_SECONDS) {
            throw new IllegalArgumentException("单次执行超时必须在 "
                    + MIN_EXECUTION_SECONDS + "-" + MAX_EXECUTION_SECONDS + " 秒之间");
        }
        if (maxPendingApprovals > MAX_PENDING_APPROVALS) {
            throw new IllegalArgumentException("待审批上限不能超过 " + MAX_PENDING_APPROVALS);
        }
        if (getAllowedTools().size() > MAX_LIST_ENTRIES || getDeniedTools().size() > MAX_LIST_ENTRIES
                || getAllowedExecutables().size() > MAX_LIST_ENTRIES
                || getNetworkAllowlist().size() > MAX_LIST_ENTRIES) {
            throw new IllegalArgumentException("策略列表条目不能超过 " + MAX_LIST_ENTRIES + " 条");
        }
        // 同一工具不能既允许又拒绝：拒绝优先，但显式冲突要报错而不是静默取一边。
        for (String tool : getAllowedTools()) {
            if (getDeniedTools().contains(tool)) {
                throw new IllegalArgumentException("工具不能同时出现在允许与拒绝列表：" + tool);
            }
        }
    }

    /**
     * 命令白名单条目校验：只接受「可执行文件名 [参数结构]」，
     * 拒绝 shell 元字符与解释器逃逸写法（不用任意字符串黑名单兜底）。
     */
    static void validateExecutableRule(String entry) {
        if (entry == null || entry.isBlank()) {
            throw new IllegalArgumentException("命令白名单条目不能为空");
        }
        String value = entry.trim();
        if (value.length() > 256) {
            throw new IllegalArgumentException("命令白名单条目过长：" + value);
        }
        for (char forbidden : new char[]{';', '|', '&', '$', '`', '>', '<', '\n', '\r', '(', ')'}) {
            if (value.indexOf(forbidden) >= 0) {
                throw new IllegalArgumentException("命令白名单不允许 shell 元字符（" + forbidden + "）：" + value);
            }
        }
        String executable = value.split("\\s+")[0];
        if (!executable.matches("[A-Za-z0-9._/\\\\:-]+")) {
            throw new IllegalArgumentException("命令白名单的可执行文件名非法：" + executable);
        }
    }

    /**
     * 命令是否在白名单内。
     *
     * <p>按<b>可执行文件与参数结构</b>匹配，不做任意字符串子串匹配：</p>
     * <ul>
     *   <li>白名单条目只有程序名（如 {@code mvn}）时，按命令的首个 token 精确匹配；</li>
     *   <li>条目带参数（如 {@code git status}）时，要求命令是它的 token 前缀，
     *       因此 {@code git status --short} 通过而 {@code git push} 不通过。</li>
     * </ul>
     *
     * @param command 完整命令行（与 {@code OperationDescriptor.argv} 同口径）
     */
    public boolean allowsExecutable(String command) {
        if (command == null || command.isBlank()) return false;
        String normalized = command.trim().replaceAll("\\s+", " ");
        String executable = normalized.split(" ")[0];
        for (String entry : getAllowedExecutables()) {
            String rule = entry.trim().replaceAll("\\s+", " ");
            if (rule.isEmpty()) continue;
            if (rule.indexOf(' ') < 0) {
                if (rule.equalsIgnoreCase(executable)) return true;
                continue;
            }
            String lowerRule = rule.toLowerCase(Locale.ROOT);
            String lowerCommand = normalized.toLowerCase(Locale.ROOT);
            if (lowerCommand.equals(lowerRule) || lowerCommand.startsWith(lowerRule + " ")) return true;
        }
        return false;
    }

    /** 某个网络目标是否在白名单内（按主机名/前缀匹配）。 */
    public boolean allowsNetworkTarget(String target) {
        if (target == null || target.isBlank()) return false;
        String value = target.trim().toLowerCase(Locale.ROOT);
        for (String entry : getNetworkAllowlist()) {
            String allowed = entry.trim().toLowerCase(Locale.ROOT);
            if (!allowed.isEmpty() && value.startsWith(allowed)) return true;
        }
        return false;
    }

    /** 远程安全模式的推荐默认值（用于 UI 预填与测试）。 */
    public static ChannelSecurityPolicy remoteSafeDefault() {
        ChannelSecurityPolicy policy = new ChannelSecurityPolicy();
        policy.setMode(Mode.REMOTE_SAFE);
        policy.setApprovalFallback(ApprovalFallback.DENY);
        policy.setFileAccess(AgentSecurityConfig.FileAccessScope.WORKSPACE_ONLY);
        policy.setProcessPolicy(ProcessPolicy.ALLOWLIST);
        policy.setNetworkPolicy(NetworkPolicy.DENY);
        policy.setMediaOutbound(OutboundMediaPolicy.MediaScope.IMAGES_ONLY);
        policy.setMaxPendingApprovals(0);
        return policy;
    }

    // ==================== 内部工具 ====================

    @SuppressWarnings("unchecked")
    private static Map<String, Object> toKeyedMap(Map<?, ?> raw) {
        Map<String, Object> map = new LinkedHashMap<>();
        raw.forEach((key, value) -> map.put(String.valueOf(key), value));
        return map;
    }

    private static <E extends Enum<E>> E enumValue(Class<E> type, Object raw, E fallback) {
        if (raw == null) return fallback;
        String text = String.valueOf(raw).trim().toUpperCase(Locale.ROOT);
        if (text.isEmpty()) return fallback;
        for (E candidate : type.getEnumConstants()) {
            if (candidate.name().equals(text)) return candidate;
        }
        return fallback;
    }

    private static Set<String> copyTools(Set<String> values) {
        if (values == null) return Set.of();
        Set<String> result = new LinkedHashSet<>();
        for (String value : values) {
            if (value == null || value.isBlank()) continue;
            result.add(value.trim());
            if (result.size() >= MAX_LIST_ENTRIES) break;
        }
        return result;
    }

    private static Set<String> stringSet(Object raw) {
        if (!(raw instanceof List<?> list)) return Set.of();
        Set<String> result = new LinkedHashSet<>();
        for (Object item : list) {
            if (item == null || String.valueOf(item).isBlank()) continue;
            result.add(String.valueOf(item).trim());
            if (result.size() >= MAX_LIST_ENTRIES) break;
        }
        return result;
    }

    private static List<String> stringList(Object raw) {
        if (!(raw instanceof List<?> list)) return List.of();
        return copyEntries(list.stream().filter(java.util.Objects::nonNull).map(String::valueOf).toList());
    }

    private static List<String> copyEntries(List<String> values) {
        if (values == null) return List.of();
        List<String> result = new ArrayList<>();
        for (String value : values) {
            if (value == null || value.isBlank()) continue;
            result.add(value.trim());
            if (result.size() >= MAX_LIST_ENTRIES) break;
        }
        return List.copyOf(result);
    }

    private static int intValue(Object raw, int fallback) {
        if (raw instanceof Number number) return number.intValue();
        try {
            return raw == null ? fallback : Integer.parseInt(String.valueOf(raw).trim());
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    @Override
    public String toString() {
        return "ChannelSecurityPolicy{mode=" + getMode()
                + ", fallback=" + getApprovalFallback()
                + ", fileAccess=" + getFileAccess()
                + ", process=" + getProcessPolicy()
                + ", network=" + getNetworkPolicy()
                + ", media=" + getMediaOutbound()
                + ", deniedTools=" + getDeniedTools().size() + '}';
    }
}
