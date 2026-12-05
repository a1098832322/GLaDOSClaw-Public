package com.zl.ai.gladosclaw.providers;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * 验证 {@link StreamEvent} TOKEN_USAGE 事件的 SSE JSON 数据契约。
 *
 * 契约要点：
 * - 保留旧字段 promptTokens / completionTokens / totalTokens / modelContextWindow；
 * - 新增 requestPromptTokens（明确表达"最近一次请求上下文输入 Token"）；
 * - 新增 contextSource（provider_actual / estimated / unknown），缺省降级为 unknown。
 */
class StreamEventTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    @Test
    void tokenUsageJsonCarriesRequestPromptTokensAndContextSource() throws Exception {
        StreamEvent event = StreamEvent.tokenUsage(
                59400, 250, 59650, 59400, 1_000_000, Message.TokenUsage.SOURCE_PROVIDER_ACTUAL);

        JsonNode node = MAPPER.readTree(event.toJson());

        assertEquals("TOKEN_USAGE", node.get("type").asText());
        assertEquals(59400, node.get("promptTokens").asInt());
        assertEquals(250, node.get("completionTokens").asInt());
        assertEquals(59650, node.get("totalTokens").asInt());
        assertEquals(59400, node.get("requestPromptTokens").asInt());
        assertEquals(1_000_000, node.get("modelContextWindow").asInt());
        assertEquals("provider_actual", node.get("contextSource").asText());
    }

    @Test
    void tokenUsageFallsBackRequestPromptTokensToPromptTokens() throws Exception {
        // requestPromptTokens 未显式传入时（历史数据或降级路径），应回退为 promptTokens
        StreamEvent event = StreamEvent.tokenUsage(
                1200, 80, 1280, 1200, 128_000, Message.TokenUsage.SOURCE_PROVIDER_ACTUAL);

        JsonNode node = MAPPER.readTree(event.toJson());

        assertEquals(1200, node.get("requestPromptTokens").asInt());
        assertEquals("provider_actual", node.get("contextSource").asText());
    }

    @Test
    void tokenUsageDefaultsContextSourceToUnknown() throws Exception {
        StreamEvent event = StreamEvent.tokenUsage(10, 5, 15, 10, 100_000, null);

        JsonNode node = MAPPER.readTree(event.toJson());

        assertEquals("unknown", node.get("contextSource").asText());
        assertEquals(10, node.get("requestPromptTokens").asInt());
    }

    @Test
    void subagentSseEnvelopeCarriesTheSameTerminalStateAndAttributionFields() throws Exception {
        StreamEvent event = StreamEvent.subagentEnd("task-1", "failed", false,
                "turn-root-1", "root-execution", "subagent:task-1", 7L);

        JsonNode node = MAPPER.readTree(event.toJson());

        assertEquals("SUBAGENT_END", node.get("type").asText());
        assertEquals("FAILED", node.get("state").asText());
        assertEquals("failed", node.get("phase").asText());
        assertEquals("turn-root-1", node.get("rootExecutionId").asText());
        assertEquals("root-execution", node.get("parentExecutionId").asText());
        assertEquals("subagent:task-1", node.get("sessionId").asText());
        assertEquals(7L, node.get("sequence").asLong());
    }
}
