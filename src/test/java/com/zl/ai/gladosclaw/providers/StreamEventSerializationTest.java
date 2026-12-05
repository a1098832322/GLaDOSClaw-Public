package com.zl.ai.gladosclaw.providers;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 实时 SSE 事件序列化契约测试（ARC-03）。
 *
 * <p>这些断言盯的是"实时与历史字段一致"这件事：修复前 {@code StreamEvent.toJson()}
 * 丢掉了 {@code semanticPhase} / {@code providerName} / {@code actualModel} /
 * {@code attemptId} / {@code identityConfidence}，前端只有刷新（走历史接口）才能
 * 拿到这些值，于是"实际模型"行与"指引已加载"状态在实时路径上是死代码。</p>
 *
 * <p>断言直接打在 {@code toJson()} 的 JSON 上，不经过任何中间投影——投影一旦
 * 再丢字段，这里立刻失败。</p>
 *
 * <h2>运行方式</h2>
 * <pre>mvn test -Dtest=StreamEventSerializationTest</pre>
 */
@DisplayName("实时 SSE 事件字段契约测试")
class StreamEventSerializationTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static JsonNode json(StreamEvent event) throws Exception {
        return MAPPER.readTree(event.toJson());
    }

    @Test
    @DisplayName("模型路由事件输出切换模型与失败原因")
    void modelRouteCarriesFailoverState() throws Exception {
        JsonNode node = json(StreamEvent.modelRoute("switching", 1, 3,
                "gpt-main", "deepseek-chat", "LLM_TIMEOUT"));
        assertEquals("MODEL_ROUTE", node.get("type").asText());
        assertEquals("switching", node.get("status").asText());
        assertEquals("deepseek-chat", node.get("toModel").asText());
        assertEquals("LLM_TIMEOUT", node.get("reason").asText());
        assertEquals("REPLAY", node.get("recoveryMode").asText());
        assertFalse(node.get("lossy").asBoolean());
    }

    @Test
    @DisplayName("模型路由事件标记有损接续与工具重试可能")
    void modelRouteCarriesLossyContinuationState() throws Exception {
        JsonNode node = json(StreamEvent.modelRoute("switching", 1, 3,
                "gpt-main", "deepseek-chat", "LLM_STREAM_INTERRUPTED",
                "CONTINUE_TEXT_WITH_TOOL_REPLAY", true, true));
        assertEquals("CONTINUE_TEXT_WITH_TOOL_REPLAY", node.get("recoveryMode").asText());
        assertTrue(node.get("lossy").asBoolean());
        assertTrue(node.get("toolReplayPossible").asBoolean());
    }

    // ------------------------------------------------------------------
    // 工具事件信封
    // ------------------------------------------------------------------

    @Test
    @DisplayName("TOOL_START 输出 eventId/timestamp/schemaVersion")
    void toolStartCarriesEnvelope() throws Exception {
        JsonNode node = json(StreamEvent.toolStart("read_file", Map.of("path", "/tmp/a"), "act-1"));

        assertEquals("TOOL_START", node.get("type").asText());
        assertEquals("read_file", node.get("tool").asText());
        assertEquals("act-1", node.get("activityId").asText());
        assertEquals("1", node.get("schemaVersion").asText());
        assertFalse(node.get("eventId").asText().isBlank(), "缺 eventId 时前端无法把实时与历史事件对上");
        assertTrue(node.get("timestamp").asLong() > 0, "缺 timestamp 时只能按到达顺序排序");
    }

    @Test
    @DisplayName("TOOL_END 输出 semanticPhase，实时技能行才能显示“指引已加载”")
    void toolEndCarriesSemanticPhase() throws Exception {
        JsonNode node = json(StreamEvent.toolEnd("skills", "ok", true, "act-1", "guidance_loaded"));

        assertEquals("TOOL_END", node.get("type").asText());
        assertTrue(node.get("success").asBoolean());
        assertEquals("guidance_loaded", node.get("semanticPhase").asText(),
                "semanticPhase 必须进入实时输出，否则前端只能在刷新后才显示正确状态");
        assertEquals("1", node.get("schemaVersion").asText());
        assertFalse(node.get("eventId").asText().isBlank());
        assertTrue(node.get("timestamp").asLong() > 0);
    }

    @Test
    @DisplayName("TOOL_START 也带 semanticPhase（失败态在 start 侧就已确定）")
    void toolStartCarriesSemanticPhase() throws Exception {
        JsonNode node = json(StreamEvent.toolStart("skills", Map.of("action", "invoke"), "act-2", "guidance_loaded"));

        assertEquals("guidance_loaded", node.get("semanticPhase").asText());
    }

    @Test
    @DisplayName("未声明 semanticPhase 的工具事件不输出该键（不伪造空状态）")
    void toolEventWithoutSemanticPhaseOmitsKey() throws Exception {
        JsonNode node = json(StreamEvent.toolStart("read_file", Map.of()));

        assertFalse(node.has("semanticPhase"), "空 semanticPhase 不该以空字符串出现在实时事件里");
        assertTrue(node.has("eventId"));
    }

    @Test
    @DisplayName("同一工具事件重复序列化 eventId 稳定（幂等，不因 toJson 重新生成）")
    void envelopeIsStableAcrossSerializations() throws Exception {
        StreamEvent event = StreamEvent.toolStart("read_file", Map.of());

        String first = json(event).get("eventId").asText();
        String second = json(event).get("eventId").asText();

        assertEquals(first, second);
    }

    // ------------------------------------------------------------------
    // 子代理事件：模型归属与重试标识
    // ------------------------------------------------------------------

    @Test
    @DisplayName("SUBAGENT_START 输出 providerName/actualModel/attemptId/retryOf")
    void subagentStartCarriesModelAttribution() throws Exception {
        JsonNode node = json(StreamEvent.subagentStart("task-1", "调研", "研究员",
                "root-1", "parent-1", "subagent:task-1", 3L,
                "anthropic", "claude-sonnet-5", 2, "task-1:attempt-1"));

        assertEquals("anthropic", node.get("providerName").asText());
        assertEquals("claude-sonnet-5", node.get("actualModel").asText());
        assertEquals("task-1:attempt-2", node.get("attemptId").asText(),
                "attemptId 必须与历史投影同构（taskId:attempt-n）");
        assertEquals("task-1:attempt-1", node.get("retryOf").asText());
        assertEquals("task-1", node.get("taskId").asText());
        assertEquals("subagent-settled", node.get("sourceKind").asText());
        assertEquals("notice", node.get("sourceForm").asText());
    }

    @Test
    @DisplayName("SUBAGENT_CONTENT 与 SUBAGENT_END 同样携带模型归属字段")
    void subagentContentAndEndCarryModelAttribution() throws Exception {
        JsonNode content = json(StreamEvent.subagentContent("task-2", "chunk",
                "root-1", "parent-1", "subagent:task-2", 4L, "openai", "gpt-5", 1, null));
        JsonNode end = json(StreamEvent.subagentEnd("task-2", "done", true,
                "root-1", "parent-1", "subagent:task-2", 5L, "openai", "gpt-5", 1, null));

        for (JsonNode node : new JsonNode[]{content, end}) {
            assertEquals("openai", node.get("providerName").asText());
            assertEquals("gpt-5", node.get("actualModel").asText());
            assertEquals("task-2:attempt-1", node.get("attemptId").asText());
        }
        assertEquals("agent-message", content.get("sourceKind").asText());
        assertEquals("relay", content.get("sourceForm").asText());
        assertEquals("subagent-settled", end.get("sourceKind").asText());
        assertEquals("notice", end.get("sourceForm").asText());
        assertEquals("SUCCEEDED", end.get("state").asText());
    }

    @Test
    @DisplayName("attemptId 在缺 taskId 时不输出（不生成半截标识）")
    void attemptIdRequiresTaskId() {
        // subagentMetadata 总会写入 taskId（空串），因此这里断言空串时不生成 attemptId
        StreamEvent event = StreamEvent.subagentStart("", "task", "label",
                "root-1", null, "subagent:x", 1L, "openai", "gpt-5", 1, null);

        assertFalse(event.getMetadata().containsKey("attemptId"));
    }

    @Test
    @DisplayName("attempt 为 0 或负数时归一为 1（不产生 attempt-0）")
    void attemptIsNormalizedToAtLeastOne() {
        StreamEvent event = StreamEvent.subagentStart("task-3", "task", "label",
                "root-1", null, "subagent:x", 1L, "openai", "gpt-5", 0, null);

        assertEquals("task-3:attempt-1", event.getMeta("attemptId"));
    }

    // ------------------------------------------------------------------
    // 模型信息：身份置信度与底层披露
    // ------------------------------------------------------------------

    @Test
    @DisplayName("MODEL_INFO 输出 identityConfidence/underlyingDisclosure/generationAttemptId")
    void modelInfoCarriesIdentityFields() throws Exception {
        JsonNode node = json(StreamEvent.modelInfo("anthropic", "Anthropic", "claude-sonnet-5",
                "claude-sonnet-5-20260101", "Sonnet 5", "execution_context", "requested_match",
                "declared", "disclosed", "gen-7"));

        assertEquals("MODEL_INFO", node.get("type").asText());
        assertEquals("declared", node.get("identityConfidence").asText());
        assertEquals("disclosed", node.get("underlyingDisclosure").asText());
        assertEquals("gen-7", node.get("generationAttemptId").asText());
    }

    @Test
    @DisplayName("MODEL_INFO 五参重载的默认身份字段进入实时输出（而不是被静默丢弃）")
    void modelInfoDefaultsAreSerialized() throws Exception {
        JsonNode node = json(StreamEvent.modelInfo("openai", "OpenAI", "gpt-5", "GPT-5", "execution_context"));

        assertEquals("unknown", node.get("identityConfidence").asText());
        assertEquals("not_disclosed", node.get("underlyingDisclosure").asText());
        assertEquals("", node.get("generationAttemptId").asText());
    }

    // ------------------------------------------------------------------
    // 反向保护：信封不得污染其它事件类型
    // ------------------------------------------------------------------

    @Test
    @DisplayName("CONTENT 事件不带工具信封（信封只属于工具事件）")
    void contentEventHasNoToolEnvelope() throws Exception {
        JsonNode node = json(StreamEvent.content("hello"));

        assertEquals("hello", node.get("content").asText());
        assertFalse(node.has("eventId"));
        assertFalse(node.has("schemaVersion"));
    }

    @Test
    @DisplayName("子代理信封不覆盖模型字段为空串：缺省时输出空串而非省略")
    void subagentEnvelopeKeepsEmptyModelFieldsExplicit() throws Exception {
        JsonNode node = json(StreamEvent.subagentStart("task-4", "task", "label"));

        assertTrue(node.has("providerName"));
        assertEquals("", node.get("providerName").asText());
        assertEquals("", node.get("actualModel").asText());
    }

    // ------------------------------------------------------------------
    // PreTurn 同步压缩事件
    // ------------------------------------------------------------------

    @Test
    @DisplayName("COMPACTION STARTED 携带 tokens/窗口/阈值，且不写入外部渠道正文")
    void compactionStartedSerializesBudgetAndStaysSilentExternally() throws Exception {
        StreamEvent event = StreamEvent.compaction("STARTED", "正在压缩上下文…",
                Map.of("tokens", 82_000, "contextWindow", 128_000, "threshold", 76_800));
        JsonNode node = json(event);

        assertEquals("COMPACTION", node.get("type").asText());
        assertEquals("STARTED", node.get("phase").asText());
        assertEquals(82_000, node.get("tokens").asInt());
        assertEquals(128_000, node.get("contextWindow").asInt());
        assertEquals(76_800, node.get("threshold").asInt());
        assertEquals("", event.format());
    }

    @Test
    @DisplayName("COMPACTION COMPLETED 携带前后 token、保留条数与耗时")
    void compactionCompletedSerializesOutcome() throws Exception {
        StreamEvent event = StreamEvent.compaction("COMPLETED", "上下文已压缩",
                Map.of("beforeTokens", 82_000, "afterTokens", 14_000,
                        "afterMessages", 40, "durationMs", 18_400L, "reason", "APPLIED"));
        JsonNode node = json(event);

        assertEquals("COMPLETED", node.get("phase").asText());
        assertEquals(82_000, node.get("beforeTokens").asInt());
        assertEquals(14_000, node.get("afterTokens").asInt());
        assertEquals(40, node.get("afterMessages").asInt());
        assertEquals(40, node.get("keptMessages").asInt());
        assertEquals(18_400L, node.get("durationMs").asLong());
        assertEquals("APPLIED", node.get("reason").asText());
        assertEquals("", event.format());
    }
}
