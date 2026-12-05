package com.zl.ai.gladosclaw.tools;

/**
 * 需要知道"自己正在为哪个会话服务"的工具实现此接口。
 *
 * <p>{@code ToolInvocationService} 在调用工具前注入当前会话标识，并在调用结束后清理，
 * 与 {@link SecurityApprovalAware}、{@link ToolContextAware} 同一套生命周期。
 * 典型用途：把询问、审批这类需要路由回人类的结果投递到正确的会话。</p>
 */
public interface SessionAware {

    /**
     * 注入当前工具调用所属的会话标识。
     *
     * @param sessionKey 形如 {@code web:<id>}、{@code agent:<id>} 的会话键
     */
    void setSessionKey(String sessionKey);

    /** 调用结束或 worker 线程复用前清空，避免会话串台。 */
    default void clearSessionKey() {
    }
}
