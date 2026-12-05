package com.zl.ai.gladosclaw.tools;

/**
 * 需要知道"用户本轮点名的生图模型"的工具实现此接口。
 *
 * <p>取值来自对话触发器的请求级选择（{@code modelSelection.imageModel}），
 * 由 {@code ToolInvocationService} 在每次工具调用前注入、调用后清理，
 * 与 {@link SessionAware} 同一套生命周期；为空表示自动选型。</p>
 */
public interface ImageModelAware {

    /**
     * 注入本轮用户点名的生图模型（模型管理中的登记名）；null/空串 = 自动选型。
     */
    void setPreferredImageModel(String modelName);

    /** 调用结束或 worker 线程复用前清空，避免跨会话串台。 */
    default void clearPreferredImageModel() {
    }
}
