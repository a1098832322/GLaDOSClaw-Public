package com.zl.ai.gladosclaw.harness.microkernel;

import com.zl.ai.gladosclaw.collaboration.ApprovalCallback;
import com.zl.ai.gladosclaw.logger.GladosClawLogger;

import java.util.Collection;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

/**
 * 微内核审批网关：高风险操作暂停等待人工确认，审批后继续。
 *
 * <p>有 {@link ApprovalCallback} 时阻塞调用；无回调时注册为待审批项，
 * Worker 线程在 {@link CompletableFuture} 上等待，由外部（如 Web 端点）通过
 * {@link #resolveApproval(String, boolean)} 继续或拒绝。
 */
public class ApprovalGateway {

    /** 审批策略 */
    public enum ApprovalPolicy { NONE, RISKY_ACTIONS, ALL }

    private static final GladosClawLogger logger = GladosClawLogger.getLogger("harness");

    private final ApprovalCallback callback;
    private final ApprovalPolicy policy;
    private final Map<String, PendingApproval> pending = new ConcurrentHashMap<>();

    /** 高风险动作关键词（默认策略 RISKY_ACTIONS 触发审批） */
    private static final String[] RISKY_KEYWORDS = {
            "删除", "drop", "delete", "rm ", "format", "覆盖", "覆写",
            "shutdown", "reboot", "sudo", "部署到生产", "生产环境", "支付", "转账"
    };

    public ApprovalGateway(ApprovalCallback callback, ApprovalPolicy policy) {
        this.callback = callback;
        this.policy = policy != null ? policy : ApprovalPolicy.RISKY_ACTIONS;
    }

    /** 待审批项（供 Web/团队 UI 展示与解析） */
    public static class PendingApproval {
        public final String id;
        public final String description;
        public final String content;
        public final long createdAt = System.currentTimeMillis();
        final CompletableFuture<Boolean> future = new CompletableFuture<>();
        volatile boolean resolved;

        public PendingApproval(String id, String description, String content) {
            this.id = id;
            this.description = description;
            this.content = content;
        }
    }

    /** 是否需要审批 */
    public boolean needsApproval(MicroTask task) {
        if (policy == ApprovalPolicy.ALL) return true;
        if (policy == ApprovalPolicy.NONE) return false;
        if (task.isRequireApproval()) return true;
        String text = (task.getPrompt() + " " + task.getName()).toLowerCase();
        for (String kw : RISKY_KEYWORDS) {
            if (text.contains(kw.toLowerCase())) return true;
        }
        return false;
    }

    /**
     * 请求审批。返回 true=批准执行。
     * 有回调→阻塞调用回调；无回调→注册待审批并等待（最多 10 分钟）。
     */
    public boolean requestApproval(MicroTask task, String content) {
        if (!needsApproval(task)) return true;
        if (callback != null) {
            ApprovalCallback.ApprovalResult result = callback.requestApproval(
                    new ApprovalCallback.ApprovalContext(task.getId(), task.getName(), content, null));
            boolean approved = result != null && result.isApproved();
            logger.info("审批结果（回调）", Map.of("taskId", task.getId(), "approved", approved));
            return approved;
        }
        PendingApproval p = new PendingApproval(task.getId(), task.getName(), content);
        pending.put(p.id, p);
        logger.info("审批待定（无回调，等待人工）", Map.of("approvalId", p.id, "description", p.description));
        try {
            Boolean r = p.future.get(10, TimeUnit.MINUTES);
            p.resolved = true;
            return Boolean.TRUE.equals(r);
        } catch (Exception e) {
            pending.remove(p.id);
            return false; // 超时或中断 → 保守拒绝
        }
    }

    /** 外部（Web 端点）解析待审批项 */
    public boolean resolveApproval(String approvalId, boolean approved) {
        PendingApproval p = pending.remove(approvalId);
        if (p != null) {
            p.future.complete(approved);
            logger.info("审批已解析", Map.of("approvalId", approvalId, "approved", approved));
            return true;
        }
        return false;
    }

    public Collection<PendingApproval> getPending() { return pending.values(); }
    public Map<String, String> getApprovalResults() {
        Map<String, String> m = new ConcurrentHashMap<>();
        pending.forEach((k, v) -> m.put(k, v.resolved ? "approved" : "pending"));
        return m;
    }
}
