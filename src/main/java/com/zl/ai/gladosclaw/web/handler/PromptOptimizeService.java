package com.zl.ai.gladosclaw.web.handler;

import com.zl.ai.gladosclaw.config.Config;
import com.zl.ai.gladosclaw.config.ModelsConfig;
import com.zl.ai.gladosclaw.config.ProvidersConfig;
import com.zl.ai.gladosclaw.config.ReasoningProtocol;
import com.zl.ai.gladosclaw.providers.HTTPProvider;
import com.zl.ai.gladosclaw.providers.LLMException;
import com.zl.ai.gladosclaw.providers.LLMResponse;
import com.zl.ai.gladosclaw.providers.Message;
import com.zl.ai.gladosclaw.providers.StreamRecoveryConfig;
import com.zl.ai.gladosclaw.tools.TokenUsageStore;

import java.util.List;
import java.util.Map;


/**
 * 一次性、无状态的用户 Prompt 优化服务（PPO-01~PPO-09）。
 *
 * <p>与 {@code evolution/PromptOptimizer}（系统提示词自进化）严格区分：这里只对「用户
 * 输入的一段 Prompt」做单次改写，返回优化文案供前端对比确认，绝不写会话历史、绝不改
 * 系统提示词、绝不落到长期记忆。</p>
 *
 * <p>模型解析优先取环境激活的主对话模型（若具备对话能力且 Provider 可用），否则回退到
 * 第一个具备对话能力且 Provider 可用的模型；两者皆无时返回「不可用」，前端据此隐藏优化
 * 入口（PPO-09），不报错、不阻塞正常发送。</p>
 */
public final class PromptOptimizeService {

    private static final int CONNECT_TIMEOUT_SECONDS = 10;
    private static final int READ_TIMEOUT_SECONDS = 60;
    private static final int MAX_OUTPUT_TOKENS = 2048;
    /**
     * 「AI 推荐」需要输出一段完整 JSON，且容易落在思考模型上。思考 token 计入
     * max_tokens，2048 常被推理全部吃掉，表现为 content 为空（LLM_EMPTY_RESPONSE）。
     * 这里单独放宽预算，并在调用前尽量关闭思考。
     */
    static final int RECOMMEND_MAX_OUTPUT_TOKENS = 4096;

    /** 单次优化的输入上限（字符）。防止把整篇文档塞进来烧 token、撑爆上游上下文。 */
    public static final int MAX_INPUT_CHARS = 4000;

    private static final String OPTIMIZER_SYSTEM_PROMPT =
            "你是一个提示词优化助手。请把用户给出的原始输入改写为更清晰、具体、结构化的提示词。"
            + "要求：保留原意与用户明确提出的全部要求，不添加用户未要求的新需求；"
            + "只输出改写后的文案本身，不要任何解释、标题、前言或 Markdown 围栏。";

    private final Config config;
    private final TokenUsageStore tokenUsageStore;

    public PromptOptimizeService(Config config) {
        this(config, null);
    }

    /**
     * 生产接线用构造器：注入共享的 Token 用量存储，使 PPO 的消耗与聊天链路记入同一 JSONL。
     *
     * @param tokenUsageStore 用量记账目标；可为 null（不记账）。生产由
     *                        {@code AgentRuntime.getTokenUsageStore()} 注入，避免多实例写同一文件
     */
    public PromptOptimizeService(Config config, TokenUsageStore tokenUsageStore) {
        this.config = config;
        this.tokenUsageStore = tokenUsageStore;
    }

    /** 优化能力是否可用（PPO-09）。 */
    public Availability availability() {
        Resolution resolution = resolve();
        return resolution == null
                ? new Availability(false, null)
                : new Availability(true, resolution.modelName());
    }

    /**
     * 对一段用户输入做单次无状态优化。
     *
     * @throws IllegalArgumentException 输入为空或超过 {@value #MAX_INPUT_CHARS} 字符
     * @throws IllegalStateException    未配置可用于优化的模型（调用方应先查 availability）
     * @throws LLMException             上游调用失败（网络 / 超时 / 模型不可用 / 内容被拒）
     */
    public String optimize(String text) {
        if (text == null || text.isBlank()) {
            throw new IllegalArgumentException("请先输入需要优化的内容");
        }
        // 输入上限校验放在 resolve() 之前：即使当前没有可用模型，也要先把明显超限的输入挡掉。
        if (text.length() > MAX_INPUT_CHARS) {
            throw new IllegalArgumentException("输入过长（" + text.length() + " 字符），请精简到 "
                    + MAX_INPUT_CHARS + " 字符以内再优化");
        }
        return complete(OPTIMIZER_SYSTEM_PROMPT, text);
    }

    String complete(String systemPrompt, String text) {
        return complete(systemPrompt, text, MAX_OUTPUT_TOKENS, false);
    }

    /**
     * 一次性补全。{@code preferNonThinking} 为 true 时尽量关闭思考：
     * 这类结构化抽取任务不需要推理，开着思考既慢又容易把输出预算耗光。
     */
    String complete(String systemPrompt, String text, int maxOutputTokens, boolean preferNonThinking) {
        Resolution resolution = resolve();
        if (resolution == null) {
            throw new IllegalStateException("未配置可用于优化的模型");
        }
        Map<String, Object> options = new java.util.HashMap<>();
        options.put("max_tokens", maxOutputTokens);
        options.put("stream", false);
        options.put("_usage_source", "prompt_optimize");
        options.put("_usage_origin", "PromptOptimizeService.complete");
        boolean allowTemperature = true;
        if (preferNonThinking) {
            allowTemperature = applyThinkingOff(options, resolution.definition());
        }
        // 思考模型的 reasoning_effort 非 none 时，部分厂商会直接拒绝 temperature 参数。
        if (allowTemperature) options.put("temperature", 0.3);
        try (HTTPProvider provider = new HTTPProvider(
                resolution.providerConfig().getApiKey(), resolution.apiBase(), resolution.providerName(),
                CONNECT_TIMEOUT_SECONDS, READ_TIMEOUT_SECONDS, 0, StreamRecoveryConfig.disabled(), resolution.definition())) {
            provider.setTokenUsageStore(tokenUsageStore);
            LLMResponse response = provider.chat(
                    List.of(Message.system(systemPrompt), Message.user(text)),
                    null,
                    resolution.actualModel(),
                    options);
            String content = response == null ? null : response.getContent();
            if (content == null || content.isBlank()) {
                throw new LLMException("优化模型未返回任何文案", "LLM_EMPTY_RESPONSE");
            }
            return content.trim();
        }
    }

    /**
     * 尽量把该模型路由的思考关掉，返回是否还能安全使用 temperature。
     *
     * <p>三种协议的表达能力不同：{@code enable_thinking} 可直接发 false；
     * {@code thinking_object} 用模型配置的关闭值；{@code reasoning_effort} 没有
     * "关闭"语义务必退到 none/最低档，此时 temperature 是否可用取决于最终档位。</p>
     */
    private static boolean applyThinkingOff(Map<String, Object> options,
                                            ModelsConfig.ModelDefinition definition) {
        if (definition == null || definition.getThinkingProtocol() == ReasoningProtocol.NONE) return true;
        switch (definition.getThinkingProtocol()) {
            case ENABLE_THINKING -> {
                options.put("enable_thinking", false);
                return true;
            }
            case THINKING_OBJECT -> {
                String disable = definition.resolveThinkingDisableValue();
                if (disable != null && !disable.isBlank()) {
                    options.put("thinking", Map.of("type", disable));
                }
                return true;
            }
            case REASONING_EFFORT -> {
                List<String> levels = definition.getThinkingLevels();
                String lowest = levels.stream()
                        .filter(level -> "none".equals(level) || "minimal".equals(level))
                        .findFirst()
                        .orElse(levels.isEmpty() ? "" : levels.get(0));
                if (lowest.isBlank()) return true;
                options.put("reasoning_effort", lowest);
                // 只有 effort=none 时 OpenAI 系才接受 temperature / top_p。
                return "none".equals(lowest);
            }
            default -> {
                return true;
            }
        }
    }

    /** 解析可用于优化的模型；无可用模型时返回 null。 */
    private Resolution resolve() {
        ModelsConfig models = config.getModels();
        Resolution active = usableResolution(models, config.getAgent().getModel());
        if (active != null) return active;
        for (Map.Entry<String, ModelsConfig.ModelDefinition> entry : models.getDefinitions().entrySet()) {
            Resolution candidate = usableResolution(models, entry.getKey());
            if (candidate != null) return candidate;
        }
        return null;
    }

    private Resolution usableResolution(ModelsConfig models, String modelName) {
        if (modelName == null || modelName.isBlank()) return null;
        ModelsConfig.ModelDefinition definition = models.getDefinitions().get(modelName);
        if (definition == null || !definition.isChatCapable()) return null;
        String providerName = trim(definition.getProvider());
        String actualModel = trim(definition.getModel());
        if (providerName.isBlank() || actualModel.isBlank()) return null;
        ProvidersConfig.ProviderConfig providerConfig = config.getProviders().getByName(providerName);
        if (providerConfig == null || !(providerConfig.isValid() || providerConfig.isValidForLocal())) {
            return null;
        }
        String apiBase = providerConfig.getApiBaseOrDefault(ProvidersConfig.getDefaultApiBase(providerName));
        if (apiBase == null || apiBase.isBlank()) return null;
        return new Resolution(modelName, providerName, actualModel, providerConfig, apiBase, definition);
    }

    private static String trim(String value) {
        return value == null ? "" : value.trim();
    }

    public record Availability(boolean available, String model) {}

    private record Resolution(String modelName, String providerName, String actualModel,
                              ProvidersConfig.ProviderConfig providerConfig, String apiBase, ModelsConfig.ModelDefinition definition) {}
}
