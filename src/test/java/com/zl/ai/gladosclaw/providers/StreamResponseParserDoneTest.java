package com.zl.ai.gladosclaw.providers;

import okio.Buffer;
import okio.BufferedSource;
import okio.Okio;
import okio.Source;
import okio.Timeout;
import org.junit.jupiter.api.Test;

import java.io.EOFException;
import java.io.IOException;
import java.net.SocketTimeoutException;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/** 业务完成信号和传输收尾分离，不为诊断继续读流。 */
class StreamResponseParserDoneTest {
    static final String TEXT = "data: {\"choices\":[{\"delta\":{\"content\":\"ok\"}}]}\n\n";
    static final String TOOL = "data: {\"choices\":[{\"delta\":{\"tool_calls\":[{\"index\":0,"
            + "\"id\":\"c1\",\"type\":\"function\",\"function\":{\"name\":\"read_file\","
            + "\"arguments\":\"{}\"}}]}}]}\n\n";

    static BufferedSource failingAfter(String payload, IOException failure, AtomicInteger reads) {
        Buffer remaining = new Buffer().writeUtf8(payload);
        return Okio.buffer(new Source() {
            @Override public long read(Buffer sink, long count) throws IOException {
                reads.incrementAndGet();
                if (remaining.size() > 0) return remaining.read(sink, count);
                throw failure;
            }
            @Override public Timeout timeout() { return Timeout.NONE; }
            @Override public void close() { }
        });
    }

    @Test void doneWithBlankDoesNotReadAgain() throws IOException {
        AtomicInteger reads = new AtomicInteger();
        try (BufferedSource source = failingAfter(TEXT + "data: [DONE]\n\n",
                new EOFException(), reads)) {
            assertEquals("ok", new StreamResponseParser().parseStreamResponse(source, s -> { }).getContent());
            assertEquals(1, reads.get());
        }
    }

    @Test void doneSplitBeforeFinalBlankDoesNotWaitForIt() throws IOException {
        AtomicInteger reads = new AtomicInteger();
        try (BufferedSource source = failingAfter(TEXT + "data: [DONE]\n",
                new EOFException(), reads)) {
            assertEquals("ok", new StreamResponseParser().parseStreamResponse(source, s -> { }).getContent());
            assertEquals(1, reads.get());
        }
    }

    @Test void doneThenTimeoutIsStillSuccessful() throws IOException {
        AtomicInteger reads = new AtomicInteger();
        try (BufferedSource source = failingAfter(TEXT + "data: [DONE]\n",
                new SocketTimeoutException(), reads)) {
            assertEquals("ok", new StreamResponseParser().parseStreamResponse(source, s -> { }).getContent());
            assertEquals(1, reads.get());
        }
    }

    @Test void doneWithToolsDoesNotLoseResultOnTrailingFailure() throws IOException {
        try (BufferedSource source = failingAfter(TEXT + TOOL + "data: [DONE]\n",
                new SocketTimeoutException(), new AtomicInteger())) {
            LLMResponse result = new StreamResponseParser().parseStreamResponse(source, s -> { });
            assertEquals("ok", result.getContent());
            assertEquals(1, result.getToolCalls().size());
            assertEquals("read_file", result.getToolCalls().get(0).getName());
        }
    }

    @Test void missingDoneIsIncompleteAndKeepsProgress() {
        Buffer source = new Buffer().writeUtf8(TEXT + TOOL);
        LLMStreamException failure = assertThrows(LLMStreamException.class,
                () -> new StreamResponseParser().parseStreamResponse(source, s -> { }));
        assertEquals(LLMStreamException.Kind.INCOMPLETE, failure.kind());
        assertTrue(failure.progress().toolCallStarted());
        assertTrue(failure.progress().textEmitted());
        assertFalse(failure.progress().doneReceived());
        assertEquals((TEXT + TOOL).getBytes(java.nio.charset.StandardCharsets.UTF_8).length,
                failure.progress().bytesSinceHeader());
        assertTrue(failure.progress().lastUpstreamReadAt() > 0);
        assertFalse(failure.progress().withFailureOrigin("test").safeToReplay());
    }

    @Test void timeoutBeforeDoneKeepsProgressAndTimeoutClassification() throws IOException {
        try (BufferedSource source = failingAfter(TEXT + TOOL,
                new SocketTimeoutException(), new AtomicInteger())) {
            LLMStreamException failure = assertThrows(LLMStreamException.class,
                    () -> new StreamResponseParser().parseStreamResponse(source, s -> { }));
            assertTrue(failure.progress().toolCallStarted());
            assertTrue(failure.progress().textEmitted());
            assertFalse(failure.progress().safeToReplay());
            assertEquals(StreamFailure.Kind.TIMEOUT,
                    StreamFailureClassifier.fromStreamException(failure, 1, "local").kind());
        }
    }
}
