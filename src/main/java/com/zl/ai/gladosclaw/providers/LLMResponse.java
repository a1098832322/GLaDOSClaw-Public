package com.zl.ai.gladosclaw.providers;

import lombok.Getter;
import lombok.Setter;

import java.util.List;

@Getter
@Setter
/**
 * LLM response
 */
public class LLMResponse {

    private LLMProtocol protocol;
    private String responseId;
    private String status;
    private String incompleteReason;
    private String content;
    private List<ToolCall> toolCalls;
    private String finishReason;
    private UsageInfo usage;
    /**
     * Provider 侧对思考参数的处理结果；{@code null} 表示按原样发送。
     *
     * <p>当前只使用 {@code degraded}：请求里的思考参数被网关拒绝或按缓存剔除后
     * 重试成功。调用方据此如实回报"本轮未使用所选档位"，不得把无参数成功
     * 标成"指定档位成功"。</p>
     */
    private String reasoningStatus;

    /** degraded 的可读原因（如 unsupported_parameter），用于诊断与提示。 */
    private String reasoningDetail;

    public LLMResponse() {
    }

    public LLMResponse(String content) {
        this.content = content;
        this.finishReason = "stop";
    }

    // Getters and Setters

    /**
     * 检查 if the response contains tool calls
     */
    public boolean hasToolCalls() {
        return toolCalls != null && !toolCalls.isEmpty();
    }

    @Getter
    @Setter
    /**
     * Usage information
     */
    public static class UsageInfo {
        private int promptTokens;
        private int completionTokens;
        private int totalTokens;
        private Boolean promptTokensReported;
        private Boolean completionTokensReported;
        private Integer cachedTokens;
        private CacheUsage cacheUsage;

        public UsageInfo() {
        }

        public UsageInfo(int promptTokens, int completionTokens, int totalTokens) {
            this.promptTokens = promptTokens;
            this.completionTokens = completionTokens;
            this.totalTokens = totalTokens;
        }

    }
}
