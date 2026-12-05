package com.zl.ai.gladosclaw.security;

import com.zl.ai.gladosclaw.agent.AgentExecutionContext;
import com.zl.ai.gladosclaw.bus.OutboundMessage;
import com.zl.ai.gladosclaw.config.ChannelSecurityPolicy;
import lombok.Getter;
import lombok.Setter;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

/**
 * 一次性远程审批（FR-BOT-S06，阶段三）。
 *
 * <p>BOT 通道没有可靠的桌面授权窗口。当通道策略选择
 * {@link ChannelSecurityPolicy.ApprovalFallback#REMOTE_APPROVAL} 时，核心把"需要人工确认"
 * 转换成一张<b>一次性审批码</b>发到来源 BOT 会话，等待已配对 owner 在聊天里确认。</p>
 *
 * <p>不可绕过的约束（§6.3.2）：</p>
 * <ol>
 *   <li>只有已配对且属于 {@code ownerIds} / {@code allowFrom} 的身份可以审批——由
 *       {@link com.zl.ai.gladosclaw.channels.BotApprovalCommandInterceptor} 在通道入口校验；</li>
 *   <li>审批码是一次性随机值，落盘与日志只保存哈希；</li>
 *   <li>绑定 executionId / rootExecutionId / session / channel / chat / sender /
 *       操作指纹，任一项不匹配即拒绝（重放、转发、跨聊天、换人都无效）；</li>
 *   <li>默认有效期 5 分钟，过期自动拒绝；</li>
 *   <li>只批准该次、该操作，不产生会话级或未来同类授权；</li>
 *   <li>审批命令由通道入口拦截消费，<b>永不进入 Agent</b>，模型无法生成或自批准；</li>
 *   <li>高风险、凭据、破坏性、目标不明的外发永远硬拒绝，不进入本流程。</li>
 * </ol>
 */
public final class RemoteApprovalCoordinator {

    /** 一次性审批码的默认有效期：需求上限 5 分钟。 */
    public static final long DEFAULT_TTL_MILLIS = TimeUnit.MINUTES.toMillis(5);
    /** 同时挂起的远程审批上限，避免 BOT 堆积。 */
    public static final int MAX_PENDING = 32;
    private static final int CODE_LENGTH = 8;
    /** 去混淆字符集：不含 0/O/1/I/L，避免用户抄错码。 */
    private static final String ALPHABET = "ABCDEFGHJKMNPQRSTUVWXYZ23456789";

    private static final RemoteApprovalCoordinator INSTANCE = new RemoteApprovalCoordinator();

    public static RemoteApprovalCoordinator getInstance() { return INSTANCE; }

    /** 把审批提示发到来源 BOT 会话。未注入时无法提供远程审批，退回拒绝（保守默认）。 */
    @FunctionalInterface
    public interface Sender {
        void send(OutboundMessage message);
    }

    /** 一条挂起的远程审批。 */
    public static final class Pending {
        public final String codeHash;
        public final String channelId;
        public final String chatId;
        public final String senderId;
        public final String sessionKey;
        public final String executionId;
        public final String rootExecutionId;
        public final String operationFingerprint;
        public final String toolId;
        public final String reasonCode;
        public final long createdAt;
        public final long expiresAt;
        private final AtomicBoolean consumed = new AtomicBoolean(false);
        private final CompletableFuture<Boolean> decision = new CompletableFuture<>();

        Pending(String codeHash, String channelId, String chatId, String senderId, String sessionKey,
                String executionId, String rootExecutionId, String operationFingerprint,
                String toolId, String reasonCode, long createdAt, long expiresAt) {
            this.codeHash = codeHash;
            this.channelId = channelId;
            this.chatId = chatId;
            this.senderId = senderId;
            this.sessionKey = sessionKey;
            this.executionId = executionId;
            this.rootExecutionId = rootExecutionId;
            this.operationFingerprint = operationFingerprint;
            this.toolId = toolId;
            this.reasonCode = reasonCode;
            this.createdAt = createdAt;
            this.expiresAt = expiresAt;
        }

        public boolean isExpired(long now) { return now >= expiresAt; }
    }

    private final ConcurrentHashMap<String, Pending> pending = new ConcurrentHashMap<>();
    private final SecureRandom random = new SecureRandom();
    @Setter
    private volatile Sender sender;
    @Getter
    private volatile long ttlMillis = DEFAULT_TTL_MILLIS;

    RemoteApprovalCoordinator() { }

    public void setTtlMillis(long ttlMillis) {
        this.ttlMillis = ttlMillis <= 0 ? DEFAULT_TTL_MILLIS
                : Math.min(DEFAULT_TTL_MILLIS, ttlMillis);
    }

    public int pendingCount() {
        cleanupExpired();
        return pending.size();
    }

    /**
     * 发起一次远程审批并阻塞等待结果。
     *
     * @return 批准时返回 {@code null}（调用方视为放行）；拒绝、过期、超时或无法投递时
     *         返回稳定的用户可读错误消息
     */
    public String requestRemoteApproval(String sessionKey, AgentExecutionContext context,
                                        OperationDescriptor operation,
                                        ApprovalPolicyEngine.PolicyDecision policyDecision,
                                        ChannelSecurityPolicy channelPolicy,
                                        SecurityApprovalService approvals) {
        if (operation == null || channelPolicy == null) {
            return ChannelPolicyGate.denyMessage("REMOTE_APPROVAL_UNAVAILABLE");
        }
        // 双保险：即使调用方判断失误，高风险操作也不进入远程审批。
        if (!ChannelPolicyGate.isRemoteApprovable(operation, channelPolicy)) {
            ChannelPolicyGate.audit(sessionKey, operation, channelPolicy,
                    ChannelPolicyGate.Outcome.HARD_DENY, "REMOTE_APPROVAL_NOT_ALLOWED",
                    context == null ? "" : context.actorId(), "");
            return "该操作属于高风险或敏感范围，不允许通过 BOT 远程批准，请在电脑端完成授权。";
        }
        SourceRef source = SourceRef.from(context);
        if (source.channelId.isBlank() || source.chatId.isBlank() || source.senderId.isBlank()) {
            // 无法把审批码投递回来源会话时，绝不放行
            return ChannelPolicyGate.denyMessage("REMOTE_APPROVAL_NO_SOURCE");
        }
        Sender currentSender = this.sender;
        if (currentSender == null) {
            return ChannelPolicyGate.denyMessage("REMOTE_APPROVAL_NOT_CONFIGURED");
        }
        cleanupExpired();
        if (pending.size() >= MAX_PENDING) {
            return "当前远程审批待办已满，请稍后重试或在电脑端完成授权。";
        }

        long now = System.currentTimeMillis();
        long expiresAt = now + ttlMillis;
        String code = randomCode();
        Pending entry = new Pending(sha256(code), source.channelId, source.chatId, source.senderId,
                sessionKey == null ? "" : sessionKey,
                context == null ? "" : context.executionId(),
                context == null ? "" : context.rootExecutionId(),
                operation.fingerprint(), operation.toolId(),
                policyDecision == null ? "OPERATION" : policyDecision.reasonCode(),
                now, expiresAt);
        pending.put(entry.codeHash, entry);

        audit("requested", entry, "PENDING");
        try {
            currentSender.send(new OutboundMessage(source.channelId, source.chatId, prompt(code, operation, expiresAt)));
        } catch (RuntimeException e) {
            pending.remove(entry.codeHash);
            audit("delivery_failed", entry, "DENIED");
            return ChannelPolicyGate.denyMessage("REMOTE_APPROVAL_DELIVERY_FAILED");
        }

        boolean approved;
        String failureCode = "REMOTE_APPROVAL_DENIED";
        try {
            approved = entry.decision.get(ttlMillis, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            approved = false;
            failureCode = "REMOTE_APPROVAL_CANCELLED";
            audit("cancelled", entry, failureCode);
        } catch (Exception e) {
            approved = false;
            // 超时与显式拒绝必须可区分（§9.2 要求 REMOTE_APPROVAL_EXPIRED 独立可见）
            failureCode = "REMOTE_APPROVAL_EXPIRED";
            audit("expired", entry, failureCode);
        } finally {
            pending.remove(entry.codeHash);
        }
        if (!approved) {
            return ChannelPolicyGate.denyMessage(failureCode);
        }
        audit("approved", entry, "APPROVED");
        // 一次性：批准只覆盖该次该操作，不产生会话级授权
        if (approvals != null) {
            approvals.recordAutoAllowed(sessionKey, context, operation, policyDecision);
        }
        return null;
    }

    /**
     * 处理来自 BOT 会话的审批命令。
     *
     * <p>所有绑定字段都必须与发起时完全一致；任一项不匹配都拒绝并审计，
     * 且<b>不</b>消费该审批码（避免误拒后被第三方试探成功）。</p>
     *
     * @return 是否识别为审批命令并已处理（调用方据此决定是否继续走 Agent）
     */
    public boolean resolve(String rawCode, String channelId, String chatId, String senderId, boolean approve) {
        String code = rawCode == null ? "" : rawCode.trim().toUpperCase(Locale.ROOT);
        if (code.isEmpty()) return false;
        Pending entry = pending.get(sha256(code));
        if (entry == null) return false;

        long now = System.currentTimeMillis();
        if (entry.isExpired(now)) {
            pending.remove(entry.codeHash);
            audit("expired", entry, "REMOTE_APPROVAL_EXPIRED");
            return true;
        }
        if (!matches(entry.channelId, channelId) || !matches(entry.chatId, chatId)
                || !matches(entry.senderId, senderId)) {
            // 跨 channel / 跨 chat / 换人一律拒绝，且不消费审批码
            audit("binding_mismatch", entry, "DENIED");
            return true;
        }
        if (!entry.consumed.compareAndSet(false, true)) {
            audit("replay", entry, "DENIED");
            return true;
        }
        entry.decision.complete(approve);
        return true;
    }

    /** 是否有任何挂起的远程审批（供 Web 控制台与测试观察）。 */
    public Map<String, Object> status() {
        cleanupExpired();
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("pending", pending.size());
        view.put("ttlMillis", ttlMillis);
        view.put("maxPending", MAX_PENDING);
        return view;
    }

    /** 清空所有挂起审批（测试与紧急撤销用）。 */
    public void clear() {
        for (Pending entry : pending.values()) {
            entry.consumed.set(true);
            entry.decision.complete(false);
        }
        pending.clear();
    }

    private void cleanupExpired() {
        long now = System.currentTimeMillis();
        pending.entrySet().removeIf(item -> {
            Pending entry = item.getValue();
            if (!entry.isExpired(now)) return false;
            entry.decision.complete(false);
            audit("expired", entry, "REMOTE_APPROVAL_EXPIRED");
            return true;
        });
    }

    private static boolean matches(String expected, String actual) {
        if (expected == null || expected.isBlank()) return true;
        return expected.equals(actual);
    }

    private String randomCode() {
        StringBuilder code = new StringBuilder(CODE_LENGTH);
        for (int i = 0; i < CODE_LENGTH; i++) {
            code.append(ALPHABET.charAt(random.nextInt(ALPHABET.length())));
        }
        return code.toString();
    }

    private static String sha256(String value) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] hash = digest.digest(value.getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder(hash.length * 2);
            for (byte b : hash) hex.append(String.format("%02x", b));
            return hex.toString();
        } catch (Exception e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    /** 审批提示只包含操作摘要，不含完整命令、凭据路径或敏感参数。 */
    private static String prompt(String code, OperationDescriptor operation, long expiresAt) {
        long minutes = Math.max(1, (expiresAt - System.currentTimeMillis()) / 60_000);
        return "🔐 远程审批请求\n"
                + "操作：" + summarize(operation) + "\n"
                + "风险等级：" + operation.risk().name() + "\n"
                + "该操作需要人工确认，当前 BOT 通道未启用桌面审批窗口。\n\n"
                + "回复 /approve " + code + " 批准本次操作\n"
                + "回复 /deny " + code + " 拒绝\n"
                + "审批码 " + minutes + " 分钟内有效，仅对本次操作生效。";
    }

    private static String summarize(OperationDescriptor operation) {
        StringBuilder summary = new StringBuilder(operation.operationKind().name());
        if (operation.toolId() != null && !operation.toolId().isBlank()) {
            summary.append(" / ").append(operation.toolId());
        }
        if (!operation.canonicalPaths().isEmpty()) {
            summary.append(" / ").append(basename(operation.canonicalPaths().get(0)));
        }
        return summary.toString();
    }

    private static String basename(String path) {
        if (path == null) return "";
        String value = path.replace('\\', '/');
        int slash = value.lastIndexOf('/');
        return slash >= 0 ? value.substring(slash + 1) : value;
    }

    private static void audit(String action, Pending entry, String result) {
        Map<String, Object> extra = new LinkedHashMap<>();
        extra.put("channel", entry.channelId);
        extra.put("chatId", entry.chatId);
        extra.put("session", entry.sessionKey);
        extra.put("executionId", entry.executionId);
        extra.put("rootExecutionId", entry.rootExecutionId);
        extra.put("tool", entry.toolId);
        extra.put("operationFingerprint", entry.operationFingerprint);
        extra.put("reason_code", entry.reasonCode);
        // 只记录哈希，绝不记录审批码明文
        extra.put("codeHashPrefix", entry.codeHash.substring(0, 12));
        if ("approved".equals(action)) {
            AuditLog.event("bot.remoteApproval", entry.senderId, entry.toolId, result, extra);
        } else {
            AuditLog.denied("bot.remoteApproval", entry.senderId, entry.toolId, action, extra);
        }
    }

    /** 从执行上下文还原来源会话；这些字段由服务端绑定，模型无法覆盖。 */
    private record SourceRef(String channelId, String chatId, String senderId) {
        static SourceRef from(AgentExecutionContext context) {
            if (context == null) return new SourceRef("", "", "");
            String actor = context.actorId() == null ? "" : context.actorId();
            int separator = actor.indexOf(':');
            String channel = separator > 0 ? actor.substring(0, separator) : "";
            String sender = separator > 0 ? actor.substring(separator + 1) : actor;
            if ("local".equalsIgnoreCase(channel)) return new SourceRef("", "", "");
            String session = context.sessionId() == null ? "" : context.sessionId();
            // sessionId 形如 <channel>:<chatId>；取不到时退回 actor，宁可拒绝也不误投
            String chatId = "";
            int sessionSeparator = session.indexOf(':');
            if (sessionSeparator > 0) {
                chatId = session.substring(sessionSeparator + 1);
            }
            return new SourceRef(channel, chatId, sender);
        }
    }
}
