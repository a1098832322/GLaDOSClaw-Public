package com.zl.ai.gladosclaw.providers.imagetask;

import com.zl.ai.gladosclaw.config.ImageExecutionConfig;
import com.zl.ai.gladosclaw.config.ModelsConfig;

/**
 * 执行前固化的不可变快照（需求 §8.1 第 2 步 / §10.7）。
 *
 * <p>轮询期间 Provider 配置可能被热更新；快照保证一次生图任务从头到尾使用
 * 提交时的模型定义、异步配置、api_base 与鉴权上下文，不会在轮询途中切换到
 * 另一个模型或另一把 Key。</p>
 */
public record ImageTaskSpec(
        String modelName,
        String modelId,
        ImageExecutionConfig execution,
        String apiBase,
        String apiKey,
        String correlationId) {

    public static ImageTaskSpec of(ModelsConfig.ModelDefinition definition,
                                   com.zl.ai.gladosclaw.config.ProvidersConfig.ProviderConfig provider,
                                   String correlationId) {
        return new ImageTaskSpec(
                definition.getModel(),
                definition.getModel(),
                definition.getImageExecution(),
                provider.getApiBase(),
                provider.getApiKey(),
                correlationId);
    }

    /** 视频模型快照：与 {@link #of} 同构，区别仅在读取 {@code video_execution}（需求 VGI-01 / D2）。 */
    public static ImageTaskSpec ofVideo(ModelsConfig.ModelDefinition definition,
                                        com.zl.ai.gladosclaw.config.ProvidersConfig.ProviderConfig provider,
                                        String correlationId) {
        return new ImageTaskSpec(
                definition.getModel(),
                definition.getModel(),
                definition.getVideoExecution(),
                provider.getApiBase(),
                provider.getApiKey(),
                correlationId);
    }
}
