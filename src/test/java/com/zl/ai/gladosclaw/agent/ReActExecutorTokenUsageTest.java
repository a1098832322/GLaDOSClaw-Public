package com.zl.ai.gladosclaw.agent;

import com.zl.ai.gladosclaw.providers.LLMProvider;
import com.zl.ai.gladosclaw.providers.LLMResponse;
import com.zl.ai.gladosclaw.providers.Message;
import com.zl.ai.gladosclaw.providers.StreamEvent;
import com.zl.ai.gladosclaw.session.SessionManager;
import com.zl.ai.gladosclaw.tools.ToolRegistry;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 验证 {@link ReActExecutor} 发送 TOKEN_USAGE 事件的口径。
 *
 * 规则：
 * - Provider 返回 usage 时，事件携带 requestPromptTokens（= 单次请求输入 Token）与
 *   contextSource = provider_actual，禁止把累计值当单请求上下文；
 * - Provider 未返回 usage 时，不发送伪造精确数字的 TOKEN_USAGE 事件。
 */
class ReActExecutorTokenUsageTest {

    private final List<StreamEvent> events = new ArrayList<>();

    private LLMProvider.EnhancedStreamCallback capturingCallback() {
        return new LLMProvider.EnhancedStreamCallback() {
            @Override
            public void onChunk(String content) {
                // 内容忽略，仅捕获结构化事件
            }

            @Override
            public void onEvent(StreamEvent event) {
                events.add(event);
            }
        };
    }

    private ReActExecutor newExecutor(LLMProvider provider) {
        return new ReActExecutor(provider, new ToolRegistry(), mock(SessionManager.class),
                "test-model", "test-provider", 5, 16384);
    }

    @Test
    void sendsProviderActualTokenUsageWithRequestPromptTokensWhenUsagePresent() throws Exception {
        LLMProvider provider = mock(LLMProvider.class);
        LLMResponse response = new LLMResponse("hello");
        response.setUsage(new LLMResponse.UsageInfo(59400, 250, 59650));
        when(provider.chatStream(anyList(), anyList(), anyString(), anyMap(), any())).thenReturn(response);

        ReActExecutor executor = newExecutor(provider);
        executor.setModelContextWindow(1_000_000);
        executor.executeStream(List.of(Message.user("hi")), "web:test", capturingCallback(), null);

        List<StreamEvent> usageEvents = events.stream()
                .filter(e -> e.getType() == StreamEvent.EventType.TOKEN_USAGE)
                .toList();
        assertEquals(1, usageEvents.size());
        StreamEvent usage = usageEvents.get(0);
        assertEquals(59400, usage.<Integer>getMeta("promptTokens"));
        assertEquals(250, usage.<Integer>getMeta("completionTokens"));
        assertEquals(59650, usage.<Integer>getMeta("totalTokens"));
        // 明确表达"最近一次请求上下文输入 Token"，等于单次调用 promptTokens
        assertEquals(59400, usage.<Integer>getMeta("requestPromptTokens"));
        assertEquals(1_000_000, usage.<Integer>getMeta("modelContextWindow"));
        assertEquals(Message.TokenUsage.SOURCE_PROVIDER_ACTUAL, usage.getMeta("contextSource"));
    }

    @Test
    void doesNotSendTokenUsageWhenProviderOmitsUsage() throws Exception {
        LLMProvider provider = mock(LLMProvider.class);
        when(provider.chatStream(anyList(), anyList(), anyString(), anyMap(), any()))
                .thenReturn(new LLMResponse("hello"));

        ReActExecutor executor = newExecutor(provider);
        executor.executeStream(List.of(Message.user("hi")), "web:test", capturingCallback(), null);

        // 不得发送伪造的精确 Token 数字（如 0 / Window (0%)）
        long usageEventCount = events.stream()
                .filter(e -> e.getType() == StreamEvent.EventType.TOKEN_USAGE)
                .count();
        assertEquals(0, usageEventCount);
    }
}
