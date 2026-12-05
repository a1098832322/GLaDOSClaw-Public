package com.zl.ai.gladosclaw.harness.microkernel;

import com.zl.ai.gladosclaw.collaboration.ApprovalCallback;
import com.zl.ai.gladosclaw.logger.GladosClawLogger;
import com.zl.ai.gladosclaw.runtime.ExecutionStageBudget;
import com.zl.ai.gladosclaw.runtime.ApprovalBudget;
import lombok.RequiredArgsConstructor;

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
 * {@link #resolveApproval(String, boolean)} 继续或拒绝。</p>
 *
 * <p><b>v3（§15 Harness 行）：</b>这里不再维护一套独立的关键词风险策略。
 * 任务内容不是命令，无法可靠映射成统一的命令规则判定，因此本网关只保留
 * "任务显式声明需要审批"与"运维策略要求全部审批"两条确定性来源；
 * 真正的命令/文件授权统一由 {@link com.zl.ai.gladosclaw.security.ApprovalPolicyEngine}
 * 在工具层裁决，避免出现第二套绕过统一策略的审批路径。</p>
 */
public class ApprovalGateway {

    /** 审批策略 */
    public enum ApprovalPolicy { NONE, RISKY_ACTIONS, ALL }

    private static final GladosClawLogger logger = GladosClawLogger.getLogger("harness");

    private final ApprovalCallback callback;
    private final ApprovalPolicy policy;
    private final ExecutionStageBudget stageBudget;
    private final Map<String, PendingApproval> pending = new ConcurrentHashMap<>();

    public ApprovalGateway(ApprovalCallback callback, ApprovalPolicy policy) {
        this(callback, policy, null);
    }

    public ApprovalGateway(ApprovalCallback callback, ApprovalPolicy policy, ExecutionStageBudget stageBudget) {
        this.callback = callback;
        this.policy = policy != null ? policy : ApprovalPolicy.RISKY_ACTIONS;
        this.stageBudget = stageBudget;
    }

    /** 待审批项（供 Web/团队 UI 展示与解析） */
    @RequiredArgsConstructor
    public static class PendingApproval {
        public final String id;
        public final String description;
        public final String content;
        public final long createdAt = System.currentTimeMillis();
        final CompletableFuture<Boolean> future = new CompletableFuture<>();
        volatile boolean resolved;

    }

    /**
     * 是否需要审批。
     *
     * <p>只依据确定来源：任务显式声明，或策略要求全部审批。关键词猜测已下线，
     * 它既会漏判（换个说法就绕过）也会误判（"删除"出现在说明文字里），
     * 而且与统一策略重复（§3.2）。</p>
     */
    public boolean needsApproval(MicroTask task) {
        if (task == null) return false;
        if (policy == ApprovalPolicy.ALL) return true;
        if (policy == ApprovalPolicy.NONE) return false;
        return task.isRequireApproval();
    }

    /**
     * 请求审批。返回 true=批准执行。
     * 有回调→阻塞调用回调；无回调→注册待审批并等待（最多 10 分钟）。
     */
    public boolean requestApproval(MicroTask task, String content) {
        if (!needsApproval(task)) return true;
        long waitTimeoutMs = stageBudget == null
                ? TimeUnit.MINUTES.toMillis(10)
                : stageBudget.approvalWaitTimeoutMs(TimeUnit.MINUTES.toMillis(10));
        if (waitTimeoutMs <= 0) return false;
        long waitStarted = System.nanoTime();
        if (callback != null) {
            ApprovalCallback.ApprovalResult result = ApprovalBudget.request(callback,
                    new ApprovalCallback.ApprovalContext(task.getId(), task.getName(), content, null),
                    stageBudget, null);
            boolean approved = result != null && result.isApproved();
            logger.info("审批结果（回调）", Map.of("taskId", task.getId(), "approved", approved));
            return approved;
        }
        PendingApproval p = new PendingApproval(task.getId(), task.getName(), content);
        pending.put(p.id, p);
        logger.info("审批待定（无回调，等待人工）", Map.of("approvalId", p.id, "description", p.description));
        try {
            Boolean r = p.future.get(waitTimeoutMs, TimeUnit.MILLISECONDS);
            p.resolved = true;
            return Boolean.TRUE.equals(r)
                    && (stageBudget == null || stageBudget.approvalAllowed(elapsedMillis(waitStarted)));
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

    public void cancelPending() {
        pending.forEach((id, p) -> {
            if (pending.remove(id, p)) p.future.complete(false);
        });
    }

    public Collection<PendingApproval> getPending() { return pending.values(); }
    public Map<String, String> getApprovalResults() {
        Map<String, String> m = new ConcurrentHashMap<>();
        pending.forEach((k, v) -> m.put(k, v.resolved ? "approved" : "pending"));
        return m;
    }

    private static long elapsedMillis(long startedNanos) {
        return TimeUnit.NANOSECONDS.toMillis(Math.max(0L, System.nanoTime() - startedNanos));
    }
}
