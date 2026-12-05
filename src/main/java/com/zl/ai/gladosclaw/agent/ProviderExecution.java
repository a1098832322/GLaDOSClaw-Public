package com.zl.ai.gladosclaw.agent;

import java.util.concurrent.atomic.AtomicBoolean;
import com.zl.ai.gladosclaw.security.SecurityApprovalService;
import com.zl.ai.gladosclaw.runtime.CancellationToken;

/** A top-level turn bound to one immutable provider generation. */
final class ProviderExecution implements AutoCloseable {
    private final ProviderComponents components;
    private final ReActExecutor executor;
    private final SecurityApprovalService approvals;
    private final String rootExecutionId;
    private final CancellationToken cancellationToken;
    /** DR-11：维护执行结束时注销其 rootExecutionId 绑定（普通请求为 null）。 */
    private final com.zl.ai.gladosclaw.security.MaintenanceRegistry maintenanceRegistry;
    /** 请求模型覆盖时创建的临时压缩组件；默认模型沿用 Provider 代组件。 */
    private final AutoCloseable turnCompaction;
    private final AtomicBoolean closed = new AtomicBoolean();

    ProviderExecution(ProviderComponents components, ReActExecutor executor,
                      SecurityApprovalService approvals, String rootExecutionId,
                      CancellationToken cancellationToken) {
        this(components, executor, approvals, rootExecutionId, cancellationToken, null, null);
    }

    ProviderExecution(ProviderComponents components, ReActExecutor executor,
                      SecurityApprovalService approvals, String rootExecutionId,
                      CancellationToken cancellationToken,
                      com.zl.ai.gladosclaw.security.MaintenanceRegistry maintenanceRegistry) {
        this(components, executor, approvals, rootExecutionId, cancellationToken, maintenanceRegistry, null);
    }

    ProviderExecution(ProviderComponents components, ReActExecutor executor,
                      SecurityApprovalService approvals, String rootExecutionId,
                      CancellationToken cancellationToken,
                      com.zl.ai.gladosclaw.security.MaintenanceRegistry maintenanceRegistry,
                      AutoCloseable turnCompaction) {
        this.components = components;
        this.executor = executor;
        this.approvals = approvals;
        this.rootExecutionId = rootExecutionId;
        this.cancellationToken = cancellationToken;
        this.maintenanceRegistry = maintenanceRegistry;
        this.turnCompaction = turnCompaction;
    }

    ReActExecutor executor() {
        return executor;
    }

    ProviderComponents components() {
        return components;
    }

    /** 本轮的主执行根 ID，供轮次归属与任务筛选使用。 */
    String rootExecutionId() {
        return rootExecutionId;
    }

    /** 本轮取消令牌，用于区分“用户取消”和“执行失败”两种终态。 */
    CancellationToken cancellationToken() {
        return cancellationToken;
    }

    @Override
    public void close() {
        if (closed.compareAndSet(false, true)) {
            if (cancellationToken != null) cancellationToken.cancel();
            if (approvals != null) approvals.revokeExecutionTree(rootExecutionId);
            if (maintenanceRegistry != null) maintenanceRegistry.unregisterRoot(rootExecutionId);
            if (turnCompaction != null) {
                try {
                    turnCompaction.close();
                } catch (Exception ignored) {
                    // 临时压缩线程池关闭失败不应遮蔽本轮执行结果。
                }
            }
            components.releaseExecution();
        }
    }
}
