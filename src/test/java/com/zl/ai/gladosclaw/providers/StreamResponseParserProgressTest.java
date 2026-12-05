package com.zl.ai.gladosclaw.providers;

import okio.Buffer;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 流式解析的进度快照（需求 §5.3 / §10.2 / §13.2）。
 *
 * <p>恢复决策必须知道"已经向用户输出了什么"，而这些计数此前完全不存在：
 * 文本、thinking、工具调用各自独立累计，失败时随异常一起抛出。快照只含计数，
 * 天然不含正文（需求 §12.2）。</p>
 *
 * <p>本测试直接用 {@link Buffer} 喂 SSE 字节，不起服务器——快照属于解析器内部行为。</p>
 */
@DisplayName("流式解析进度快照")
class StreamResponseParserProgressTest {

    private final StreamResponseParser parser = new StreamResponseParser();

    private static Buffer sse(String... payloads) {
        Buffer buffer = new Buffer();
        for (String payload : payloads) {
            buffer.writeUtf8(payload);
        }
        return buffer;
    }

    private static String data(String json) {
        return "data: " + json + "\n\n";
    }

    /** 喂一段必然失败的流，取出异常携带的进度快照。 */
    private LLMStreamException parseExpectingFailure(Buffer source) {
        return assertThrows(LLMStreamException.class,
                () -> parser.parseStreamResponse(source, chunk -> { }));
    }

    // ==================== 文本累计 ====================

    @Test
    @DisplayName("文本 delta 累计 emittedTextLength（无 [DONE] 时快照仍准确）")
    void textDeltasAccumulateEmittedTextLength() {
        Buffer source = sse(
                data("{\"choices\":[{\"delta\":{\"content\":\"hello\"}}]}"),
                data("{\"choices\":[{\"delta\":{\"content\":\" world\"}}]}"),
                data("{\"choices\":[{\"delta\":{\"content\":\"!\"}}]}"));

        LLMStreamException failure = parseExpectingFailure(source);

        assertEquals(LLMStreamException.Kind.INCOMPLETE, failure.kind());
        StreamProgressSnapshot progress = failure.progress();
        assertEquals(12L, progress.emittedTextLength(), "hello(5) + \" world\"(6) + !(1)");
        assertEquals(3, progress.chunkCount());
        assertTrue(progress.textEmitted());
        assertFalse(progress.thinkingEmitted());
        assertFalse(progress.toolCallStarted());
        assertFalse(progress.safeToReplay(), "已经输出过文本就不允许重放");
        assertTrue(progress.lastActivityEpochMs() > 0L, "应记录最后活动时间");
    }

    @Test
    @DisplayName("空 content 不计数（不产生虚假的\"已输出\"）")
    void emptyContentDoesNotCountAsOutput() {
        Buffer source = sse(
                data("{\"choices\":[{\"delta\":{\"content\":\"\"}}]}"),
                data("{\"choices\":[{\"delta\":{\"role\":\"assistant\"}}]}"));

        LLMStreamException failure = parseExpectingFailure(source);

        assertEquals(0L, failure.progress().emittedTextLength());
        assertFalse(failure.progress().textEmitted());
        assertTrue(failure.progress().safeToReplay(), "没有输出过内容，允许安全重放");
    }

    // ==================== thinking 累计 ====================

    @Test
    @DisplayName("thinking delta 累计 emittedThinkingLength，且与文本计数互相独立")
    void thinkingDeltasAccumulateEmittedThinkingLength() {
        Buffer source = sse(
                data("{\"choices\":[{\"delta\":{\"reasoning_content\":\"思考中\"}}]}"),
                data("{\"choices\":[{\"delta\":{\"reasoning_content\":\"...继续\"}}]}"));

        LLMStreamException failure = parseExpectingFailure(source);

        StreamProgressSnapshot progress = failure.progress();
        assertEquals(8L, progress.emittedThinkingLength(), "\"思考中\"(3) + \"...继续\"(5)");
        assertEquals(0L, progress.emittedTextLength(), "thinking 不计入文本长度");
        assertTrue(progress.thinkingEmitted());
        assertTrue(progress.outputEmitted(), "thinking 视为已输出");
        assertTrue(progress.thinkingEmittedOnly());
        assertTrue(progress.safeToReplay(), "仅思考输出允许安全重连");
    }

    @Test
    @DisplayName("三种 reasoning 字段名都进入 thinking 计数")
    void allReasoningFieldNamesAreTracked() {
        Buffer source = sse(
                data("{\"choices\":[{\"delta\":{\"reasoning\":\"aa\"}}]}"),
                data("{\"choices\":[{\"delta\":{\"reasoning_summary\":\"bbb\"}}]}"),
                data("{\"choices\":[{\"delta\":{\"reasoning_content\":\"cccc\"}}]}"));

        LLMStreamException failure = parseExpectingFailure(source);

        assertEquals(9L, failure.progress().emittedThinkingLength(), "2 + 3 + 4");
    }

    // ==================== 工具调用 ====================

    @Test
    @DisplayName("tool_calls delta 置 toolCallStarted（即使没有文本输出也不可重放）")
    void toolCallDeltaMarksToolCallStarted() {
        Buffer source = sse(
                data("{\"choices\":[{\"delta\":{\"tool_calls\":[{\"index\":0,\"id\":\"call_1\","
                        + "\"type\":\"function\",\"function\":{\"name\":\"get_weather\","
                        + "\"arguments\":\"{\\\"city\\\"\"}}]}}]}"));

        LLMStreamException failure = parseExpectingFailure(source);

        StreamProgressSnapshot progress = failure.progress();
        assertTrue(progress.toolCallStarted(), "出现工具调用信号即视为已开始");
        assertFalse(progress.safeToReplay(), "工具调用副作用不确定，禁止重放");
        assertEquals(0L, progress.emittedTextLength());
    }

    // ==================== 错误 chunk 的计数准确性 ====================

    @Test
    @DisplayName("第 N 个 chunk 报错时快照的 chunkCount 必须是 N（不是 0）")
    void errorChunkKeepsAccurateChunkCount() {
        Buffer source = sse(
                data("{\"choices\":[{\"delta\":{\"content\":\"a\"}}]}"),
                data("{\"choices\":[{\"delta\":{\"content\":\"b\"}}]}"),
                data("{\"error\":{\"code\":\"invalid_request_error\",\"message\":\"boom\"}}"));

        LLMStreamException failure = parseExpectingFailure(source);

        assertEquals(LLMStreamException.Kind.UPSTREAM_ERROR, failure.kind());
        assertEquals(3, failure.progress().chunkCount(), "报错的 chunk 本身也要计入");
        assertEquals(2L, failure.progress().emittedTextLength(), "报错前的文本已输出");
        assertEquals(StreamProgressSnapshot.ORIGIN_PROVIDER_PAYLOAD, failure.progress().failureOrigin());
        assertEquals("invalid_request_error", failure.providerCode(), "Provider 错误码必须解析出来");
    }

    @Test
    @DisplayName("Provider 错误码从 error.code / error.type 解析")
    void providerCodeAndTypeAreParsed() {
        Buffer source = sse(
                data("{\"error\":{\"code\":\"upstream_http2_stream_error\","
                        + "\"type\":\"upstream_error\",\"message\":\"reset\"}}"));

        LLMStreamException failure = parseExpectingFailure(source);

        assertEquals("upstream_http2_stream_error", failure.providerCode());
        assertEquals("upstream_error", failure.providerType());
    }

    @Test
    @DisplayName("SSE event: error 同样归为 UPSTREAM_ERROR 并带 provider_payload 来源")
    void sseErrorEventCarriesOrigin() {
        Buffer source = sse("event: error\n" + data("{\"message\":\"rate limited\"}"));

        LLMStreamException failure = parseExpectingFailure(source);

        assertEquals(LLMStreamException.Kind.UPSTREAM_ERROR, failure.kind());
        assertEquals(StreamProgressSnapshot.ORIGIN_PROVIDER_PAYLOAD, failure.progress().failureOrigin());
        assertEquals(1, failure.progress().chunkCount());
    }

    // ==================== 流提前结束 ====================

    @Test
    @DisplayName("无 [DONE] → INCOMPLETE，来源为 local_transport（是网络/上游提前收尾，不是解析失败）")
    void missingDoneIsIncompleteWithLocalTransportOrigin() {
        Buffer source = sse(
                data("{\"choices\":[{\"delta\":{\"content\":\"partial answer\"}}]}"));

        LLMStreamException failure = parseExpectingFailure(source);

        assertEquals(LLMStreamException.Kind.INCOMPLETE, failure.kind());
        assertEquals(StreamProgressSnapshot.ORIGIN_LOCAL_TRANSPORT, failure.progress().failureOrigin());
        assertEquals(14L, failure.progress().emittedTextLength());
    }

    @Test
    @DisplayName("完全没有数据的空流 → INCOMPLETE，chunkCount=0 且允许安全重放")
    void emptyStreamIsIncompleteButSafeToReplay() {
        Buffer source = sse("");

        LLMStreamException failure = parseExpectingFailure(source);

        assertEquals(LLMStreamException.Kind.INCOMPLETE, failure.kind());
        assertEquals(0, failure.progress().chunkCount());
        assertTrue(failure.progress().safeToReplay(), "一个字都没输出，重发是安全的");
    }

    @Test
    @DisplayName("收到 [DONE] 后正常结束，不抛异常")
    void doneTerminatesSuccessfully() throws IOException {
        Buffer source = sse(
                data("{\"choices\":[{\"delta\":{\"content\":\"done\"}}]}"),
                "data: [DONE]\n\n");

        LLMResponse response = parser.parseStreamResponse(source, chunk -> { });

        assertEquals("done", response.getContent());
    }

    // ==================== Responses API 语义失败 ====================

    @Test
    @DisplayName("response.failed / response.incomplete 事件 → INCOMPLETE，来源为 provider_payload")
    void responseFailedEventIsIncomplete() {
        Buffer source = sse("event: response.failed\n"
                + data("{\"type\":\"response.failed\",\"response\":{\"status\":\"failed\"}}"));

        LLMStreamException failure = parseExpectingFailure(source);

        assertEquals(LLMStreamException.Kind.INCOMPLETE, failure.kind());
        assertEquals(StreamProgressSnapshot.ORIGIN_PROVIDER_PAYLOAD, failure.progress().failureOrigin());
    }

    @Test
    @DisplayName("response.incomplete 事件（type 字段形式）→ INCOMPLETE")
    void responseIncompleteEventViaTypeField() {
        Buffer source = sse(data("{\"type\":\"response.incomplete\"}"));

        LLMStreamException failure = parseExpectingFailure(source);

        assertEquals(LLMStreamException.Kind.INCOMPLETE, failure.kind());
        assertEquals(StreamProgressSnapshot.ORIGIN_PROVIDER_PAYLOAD, failure.progress().failureOrigin());
    }

    // ==================== 解析失败 ====================

    @Test
    @DisplayName("非法 JSON chunk → CHUNK_PARSE，来源为 local_parse（本地解析问题）")
    void malformedChunkIsLocalParse() {
        Buffer source = sse("data: this-is-not-json\n\n");

        LLMStreamException failure = parseExpectingFailure(source);

        assertEquals(LLMStreamException.Kind.CHUNK_PARSE, failure.kind());
        assertEquals(StreamProgressSnapshot.ORIGIN_LOCAL_PARSE, failure.progress().failureOrigin());
    }

    // ==================== 不泄露正文 ====================

    @Test
    @DisplayName("异常消息不含已输出的正文（快照只带计数）")
    void failureMessageDoesNotContainEmittedContent() {
        String secretContent = "SECRET-PROMPT-BODY-abcdefghijklmnop";
        Buffer source = sse(
                data("{\"choices\":[{\"delta\":{\"content\":\"" + secretContent + "\"}}]}"));

        LLMStreamException failure = parseExpectingFailure(source);

        String message = failure.getMessage() == null ? "" : failure.getMessage();
        assertFalse(message.contains(secretContent),
                "异常消息不得回灌用户/模型正文：" + message);
        assertFalse(message.contains("SECRET-PROMPT-BODY"),
                "异常消息不得回灌用户/模型正文：" + message);
        // 快照本身也不携带正文，只有长度
        assertFalse(failure.progress().toString().contains(secretContent));
        assertEquals(secretContent.length(), failure.progress().emittedTextLength());
    }

    @Test
    @DisplayName("回调收到的文本与快照计数一致（计数不能凭空多算）")
    void callbackContentMatchesTrackedLength() {
        List<String> chunks = new ArrayList<>();
        Buffer source = sse(
                data("{\"choices\":[{\"delta\":{\"content\":\"abc\"}}]}"),
                data("{\"choices\":[{\"delta\":{\"content\":\"de\"}}]}"));

        LLMStreamException failure = assertThrows(LLMStreamException.class,
                () -> parser.parseStreamResponse(source, chunks::add));

        assertEquals(List.of("abc", "de"), chunks);
        assertEquals(5L, failure.progress().emittedTextLength());
        assertEquals(String.join("", chunks).length(), failure.progress().emittedTextLength());
    }
}
