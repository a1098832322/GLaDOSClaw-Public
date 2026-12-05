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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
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
        var providerUsage = new LLMResponse.UsageInfo(59400, 250, 59650);
        providerUsage.setCachedTokens(58000);
        response.setUsage(providerUsage);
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
        assertEquals(58000, usage.<Integer>getMeta("cachedTokens"));
        assertTrue(usage.toJson().contains("\"cachedTokens\":58000"));
    }

    @Test
    void omitsMissingCacheInsteadOfReportingZero() {
        var event = StreamEvent.tokenUsage(100, 10, 110, 100, 1000, "provider_actual");
        assertFalse(event.toJson().contains("cachedTokens"));
    }

    /**
     * 分段构成必须随事件下发，并且五段之和严格等于 promptTokens：
     * 前端的构成条与头部百分比都依赖这个等式。
     */
    @Test
    void sendsContextSegmentsNormalizedToProviderPromptTokens() throws Exception {
        LLMProvider provider = mock(LLMProvider.class);
        LLMResponse response = new LLMResponse("hello");
        response.setUsage(new LLMResponse.UsageInfo(24000, 200, 24200));
        when(provider.chatStream(anyList(), anyList(), anyString(), anyMap(), any())).thenReturn(response);

        ReActExecutor executor = newExecutor(provider);
        executor.setContextComposition(new ContextComposition()
                .add(ContextComposition.SYSTEM, 400)
                .add(ContextComposition.TOOLS, 1200)
                .add(ContextComposition.MESSAGES, 6000)
                .add(ContextComposition.MCP, 40)
                .add(ContextComposition.SKILLS, 360));
        executor.executeStream(List.of(Message.user("hi")), "web:test", capturingCallback(), null);

        StreamEvent usage = events.stream()
                .filter(e -> e.getType() == StreamEvent.EventType.TOKEN_USAGE)
                .findFirst().orElseThrow();
        Object raw = usage.getMeta("contextSegments");
        assertTrue(raw instanceof List<?>, "事件必须携带 contextSegments");
        List<?> segments = (List<?>) raw;
        assertEquals(5, segments.size());
        int sum = segments.stream()
                .mapToInt((item) -> ((Message.TokenUsage.ContextSegment) item).getTokens())
                .sum();
        assertEquals(24000, sum);
        assertEquals(ContextComposition.SOURCE_NORMALIZED, usage.getMeta("contextSegmentsSource"));
        assertTrue(usage.toJson().contains("\"contextSegments\""));
        // 持久化路径读的是同一份快照，不能只给事件不给消息。
        assertEquals(5, executor.getLastContextSegments().size());
    }

    /**
     * 请求发出前必须先推一份构成预估：Provider 的 usage 要等响应回来才有，
     * 流式过程中（尤其首个请求）没有这份快照，面板就只能显示"等待用量"。
     * 预估必须早于实测事件，且总量等于五段之和（否则面板头的百分比与明细对不上）。
     */
    @Test
    void emitsEstimatedContextBeforeRequestSoStreamingPanelHasData() throws Exception {
        LLMProvider provider = mock(LLMProvider.class);
        LLMResponse response = new LLMResponse("hello");
        response.setUsage(new LLMResponse.UsageInfo(24000, 200, 24200));
        when(provider.chatStream(anyList(), anyList(), anyString(), anyMap(), any())).thenReturn(response);

        ReActExecutor executor = newExecutor(provider);
        executor.setModelContextWindow(256000);
        executor.setContextComposition(new ContextComposition()
                .add(ContextComposition.SYSTEM, 400)
                .add(ContextComposition.TOOLS, 1200)
                .add(ContextComposition.MESSAGES, 6000)
                .add(ContextComposition.MCP, 40)
                .add(ContextComposition.SKILLS, 360));
        executor.executeStream(List.of(Message.user("hi")), "web:test", capturingCallback(), null);

        int estimateIndex = -1;
        int usageIndex = -1;
        for (int i = 0; i < events.size(); i++) {
            if (estimateIndex < 0 && events.get(i).getType() == StreamEvent.EventType.CONTEXT_ESTIMATE) estimateIndex = i;
            if (usageIndex < 0 && events.get(i).getType() == StreamEvent.EventType.TOKEN_USAGE) usageIndex = i;
        }
        assertTrue(estimateIndex >= 0, "请求发出前必须推送构成预估");
        assertTrue(usageIndex > estimateIndex, "实测用量必须晚于预估，前端才能整体覆盖");

        StreamEvent estimate = events.get(estimateIndex);
        assertEquals(Message.TokenUsage.SOURCE_ESTIMATED, estimate.getMeta("contextSource"));
        assertEquals(256000, estimate.<Integer>getMeta("modelContextWindow"));
        Object raw = estimate.getMeta("contextSegments");
        assertTrue(raw instanceof List<?>, "预估也必须带五段构成");
        List<?> segments = (List<?>) raw;
        assertEquals(5, segments.size());
        int sum = segments.stream()
                .mapToInt((item) -> ((Message.TokenUsage.ContextSegment) item).getTokens())
                .sum();
        assertEquals(sum, estimate.<Integer>getMeta("requestPromptTokens"));
        assertEquals("estimated", estimate.getMeta("contextSegmentsSource"));
        assertTrue(estimate.toJson().contains("\"type\":\"CONTEXT_ESTIMATE\""));
        // 预估不能顶替实测快照：持久化路径读的必须是归一化后的那一份。
        assertEquals(ContextComposition.SOURCE_NORMALIZED, executor.getLastContextSegmentsSource());
    }

    /** 没有注入构成时不要凭空造一份：面板应继续显示"没有构成明细"。 */
    @Test
    void skipsContextEstimateWhenNoCompositionInjected() throws Exception {
        LLMProvider provider = mock(LLMProvider.class);
        when(provider.chatStream(anyList(), anyList(), anyString(), anyMap(), any()))
                .thenReturn(new LLMResponse("hello"));

        ReActExecutor executor = newExecutor(provider);
        executor.executeStream(List.of(Message.user("hi")), "web:test", capturingCallback(), null);

        assertEquals(0, events.stream()
                .filter(e -> e.getType() == StreamEvent.EventType.CONTEXT_ESTIMATE)
                .count());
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
