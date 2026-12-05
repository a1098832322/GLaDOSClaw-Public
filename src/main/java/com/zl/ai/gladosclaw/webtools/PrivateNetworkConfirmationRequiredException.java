package com.zl.ai.gladosclaw.webtools;

/**
 * 目标地址需要内网强确认时抛出（对应 REST 409）。
 *
 * <p>调用方拿到 {@link #getAssessment()} 后展示确认框，用户选择「仅本次允许」或
 * 「始终允许此地址」，再以 {@code options.privateConfirmation=ONCE|ALWAYS} 重试。</p>
 */
public class PrivateNetworkConfirmationRequiredException extends WebToolException {

    /** REST 层应返回 409。 */
    public static final int HTTP_STATUS = 409;

    private final PrivateNetworkPolicy.Assessment assessment;
    private final String descriptorId;
    private final String justification;

    public PrivateNetworkConfirmationRequiredException(String message,
                                                       String descriptorId,
                                                       PrivateNetworkPolicy.Assessment assessment) {
        this(message, descriptorId, assessment, "");
    }

    /**
     * @param justification 可直接展示给用户的确认说明（需求 §10.4.5）：具体地址与
     *                      地址类型、当前主对话模型的外发提示、AI 来源警示。Agent
     *                      工具路径把它原样作为审批卡的「为什么」，避免工具层为了
     *                      拼这段文案再去拿配置。
     */
    public PrivateNetworkConfirmationRequiredException(String message,
                                                       String descriptorId,
                                                       PrivateNetworkPolicy.Assessment assessment,
                                                       String justification) {
        super(message, HTTP_STATUS);
        this.descriptorId = descriptorId;
        this.assessment = assessment;
        this.justification = justification == null ? "" : justification;
    }

    public PrivateNetworkPolicy.Assessment getAssessment() {
        return assessment;
    }

    public String getDescriptorId() {
        return descriptorId;
    }

    /** 确认说明；未提供时为空串，调用方需自行兜底。 */
    public String getJustification() {
        return justification;
    }
}
