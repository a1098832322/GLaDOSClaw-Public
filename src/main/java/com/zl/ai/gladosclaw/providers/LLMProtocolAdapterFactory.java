package com.zl.ai.gladosclaw.providers;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.zl.ai.gladosclaw.config.ModelsConfig;

public final class LLMProtocolAdapterFactory {
    private LLMProtocolAdapterFactory() { }
    public static LLMProtocolAdapter create(ObjectMapper mapper, ModelsConfig.ModelDefinition model) {
        if (model != null && model.isResponsesStateful() && model.getChatProtocol() != LLMProtocol.RESPONSES) {
            throw new IllegalArgumentException("responses_stateful 仅适用于 Responses 模型");
        }
        if (model != null && model.getChatProtocol() == LLMProtocol.RESPONSES) {
            if (!model.isChatCapable()) throw new IllegalArgumentException("Responses 不能用于仅图片/视频模型");
            return new ResponsesAdapter(mapper, model.isSupportsThinking(), model.isResponsesStateful());
        }
        return create(model == null ? LLMProtocol.CHAT_COMPLETIONS : model.getChatProtocol(), mapper,
                model != null && model.isSupportsThinking());
    }
    public static LLMProtocolAdapter create(LLMProtocol protocol, ObjectMapper mapper, boolean reasoning) {
        return switch (protocol == null ? LLMProtocol.CHAT_COMPLETIONS : protocol) {
            case CHAT_COMPLETIONS -> new ChatCompletionsAdapter(mapper);
            case RESPONSES -> new ResponsesAdapter(mapper, reasoning);
        };
    }
}
