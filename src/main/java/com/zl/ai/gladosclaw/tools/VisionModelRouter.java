package com.zl.ai.gladosclaw.tools;

import com.zl.ai.gladosclaw.providers.LLMProvider;

/**
 * 识图模型独立路由解析（VRT-04）。
 *
 * <p>识图模型是<b>独立的模型路由</b>：有自己的 Provider、自己的实际模型 ID、
 * 自己的生命周期，绝不借用主对话（或本轮 modelSelection）的 Provider——
 * 「GPT 端点 + DeepSeek 识图模型名」的错配正是串路由的直接后果。</p>
 *
 * <p>在这里放一个窄接口，而不是让 {@code tools} 直接依赖 {@code agent.ProviderManager}：
 * 生产实现是 ProviderManager（登记名 → ModelDefinition → 该模型自己的 Provider +
 * 实际模型 ID，带热重载失效的缓存），测试注入桩。解析失败时实现方抛
 * {@link IllegalStateException}，消息必须是服务端生成的人话说明（不含凭据），
 * 由调用方原样转给用户。</p>
 */
public interface VisionModelRouter {

    /**
     * 按识图模型登记名解析独立路由。
     *
     * @param visionModelName 识图模型的登记名（{@code agent.visionModel}，definitions 的 key）
     * @return 路由；实现方保证 provider 与 actualModelId 非空
     * @throws IllegalStateException 登记名未登记 / 定义不完整 / 提供商未配置 / 模型不能对话
     */
    VisionRoute resolve(String visionModelName);

    /** 一次识图路由解析结果：三者来自同一条模型定义，不得跨来源拼装。 */
    record VisionRoute(LLMProvider provider, String definitionName, String actualModelId) {
    }
}
