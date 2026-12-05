package com.zl.ai.gladosclaw.providers;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 请求体里思考参数的字面形态。
 *
 * <p>回归背景：{@code addOptions} 此前只在 {@code enable_thinking == TRUE} 时写入字段，
 * 显式关闭（false）会被静默吞掉——用户以为已关闭，实际仍走模型默认。</p>
 */
class LLMRequestBuilderTest {

    private final LLMRequestBuilder builder = new LLMRequestBuilder(new com.fasterxml.jackson.databind.ObjectMapper());

    private String build(Map<String, Object> options) throws Exception {
        return builder.toJson(builder.buildRequestBody(
                List.of(new Message("user", "hi")), null, "test-model", options));
    }

    @Test
    void enableThinkingFalseIsWrittenToTheRequestBody() throws Exception {
        String json = build(Map.of("enable_thinking", Boolean.FALSE));

        assertTrue(json.contains("\"enable_thinking\":false"), "实际请求体: " + json);
    }

    @Test
    void enableThinkingTrueIsWrittenToTheRequestBody() throws Exception {
        String json = build(Map.of("enable_thinking", Boolean.TRUE));

        assertTrue(json.contains("\"enable_thinking\":true"), "实际请求体: " + json);
    }

    @Test
    void thinkingObjectDisabledIsWrittenToTheRequestBody() throws Exception {
        String json = build(Map.of("thinking", Map.of("type", "disabled")));

        assertTrue(json.contains("\"thinking\""), "实际请求体: " + json);
        assertTrue(json.contains("\"type\":\"disabled\""), "实际请求体: " + json);
    }

    @Test
    void reasoningEffortNoneIsWrittenToTheRequestBody() throws Exception {
        String json = build(Map.of("reasoning_effort", "none"));

        assertTrue(json.contains("\"reasoning_effort\":\"none\""), "实际请求体: " + json);
    }

    @Test
    void absentThinkingOptionsDoNotAddAnyReasoningField() throws Exception {
        String json = build(Map.of("max_tokens", 128));

        assertFalse(json.contains("enable_thinking"));
        assertFalse(json.contains("reasoning_effort"));
        assertFalse(json.contains("\"thinking\""));
    }
}
