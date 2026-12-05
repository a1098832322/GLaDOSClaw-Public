package com.zl.ai.gladosclaw.tools;

import com.zl.ai.gladosclaw.agent.AgentExecutionContext;
import com.zl.ai.gladosclaw.security.SecurityApprovalService;

/**
 * 工具内部二次闸门所需的审批上下文（会话级审批通道 + 执行身份）。
 *
 * <p>与 {@link SecurityApprovalAware} 的区别是刻意的：实现本接口<b>不会</b>让
 * {@code ToolInvocationService} 跳过工具级能力闸门——调用前仍会照常做一次
 * {@code OperationApproval} 判定（例如手动模式下网络访问照样先要一次授权）。
 * 本接口只额外交付审批通道，让工具在<b>执行过程中</b>发现"必须由人确认"的目标
 * （如 {@code web_fetch} 命中内网地址）时能打开一张真实审批卡，而不是把确认需求
 * 降级成一句工具错误文本。</p>
 *
 * <p>实现方必须自行保证线程安全：并发工具调用会在线程池里执行，会话键与执行
 * 上下文因此按线程绑定，而审批服务本身是进程级的。</p>
 */
public interface InternalApprovalAware {

    /**
     * 绑定本次调用的审批上下文。{@code service} 可能为 {@code null}
     * （未接线审批服务），此时工具必须 fail closed。
     */
    void setInternalApprovalContext(SecurityApprovalService service, String sessionKey,
                                    AgentExecutionContext context);

    /** 调用结束清理线程绑定，避免残留到该工具的下一次调用。 */
    void clearInternalApprovalContext();
}
