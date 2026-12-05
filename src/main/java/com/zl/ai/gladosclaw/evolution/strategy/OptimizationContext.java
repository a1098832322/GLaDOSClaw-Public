package com.zl.ai.gladosclaw.evolution.strategy;

import com.zl.ai.gladosclaw.evolution.EvolutionConfig;
import com.zl.ai.gladosclaw.evolution.VariantManager;
import com.zl.ai.gladosclaw.providers.LLMProvider;
import com.zl.ai.gladosclaw.providers.LLMResponse;
import com.zl.ai.gladosclaw.providers.Message;
import lombok.RequiredArgsConstructor;
import lombok.Getter;
import lombok.Setter;

import java.util.List;
import java.util.Map;

@Getter
@Setter
/**
 * 优化上下文，封装策略执行所需的依赖。
 * <p>
 * 提供 LLM 调用能力、反馈数据、历史变体数据和配置参数。
 */
@RequiredArgsConstructor
public class OptimizationContext {

    private final LLMProvider provider;
    private final String model;
    private final EvolutionConfig config;
    private final VariantManager variantManager;

    /**
     * 近期会话日志（SelfRefine 策略使用）
     */
    private List<String> recentSessionLog;

    /**
     * 调用 LLM 进行聊天。
     *
     * @param messages   消息列表
     * @param options    LLM 调用选项
     * @return LLM 响应
     */
    public LLMResponse chat(List<Message> messages, Map<String, Object> options) {
        return provider.chat(messages, null, model, usageOptions(options, "OptimizationContext.chat"));
    }

    /**
     * 使用默认优化参数调用 LLM。
     *
     * @param userPrompt 用户提示
     * @return LLM 响应内容
     */
    public String chatWithOptimizationParams(String userPrompt) {
        List<Message> messages = List.of(Message.user(userPrompt));
        Map<String, Object> options = Map.of(
                "max_tokens", config.getOptimizationMaxTokens(),
                "temperature", config.getOptimizationTemperature());
        LLMResponse response = provider.chat(messages, null, model, usageOptions(options, "OptimizationContext.chatWithOptimizationParams"));
        return response.getContent();
    }

    /**
     * 使用低温度调用 LLM（用于应用阶段，保持改动可控）。
     *
     * @param userPrompt 用户提示
     * @return LLM 响应内容
     */
    public String chatWithLowTemperature(String userPrompt) {
        List<Message> messages = List.of(Message.user(userPrompt));
        Map<String, Object> options = Map.of(
                "max_tokens", config.getOptimizationMaxTokens(),
                "temperature", 0.2);
        LLMResponse response = provider.chat(messages, null, model, usageOptions(options, "OptimizationContext.chatWithLowTemperature"));
        return response.getContent();
    }

    private static Map<String, Object> usageOptions(Map<String, Object> options, String origin) {
        Map<String, Object> result = new java.util.HashMap<>();
        if (options != null) result.putAll(options);
        result.put("_usage_source", "evolution");
        result.put("_usage_origin", origin);
        return result;
    }

    // ==================== Getters / Setters ====================

    /**
     * 获取采纳阈值。
     */
    public double getAdoptionThreshold() {
        return config.getAdoptionThreshold();
    }
}
