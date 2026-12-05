package com.zl.ai.gladosclaw.providers;

import com.zl.ai.gladosclaw.testsupport.LogCapture;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Protocol;
import okhttp3.Response;
import okhttp3.ResponseBody;
import okio.BufferedSource;
import org.junit.jupiter.api.Test;

import java.io.EOFException;
import java.io.IOException;
import java.lang.reflect.Field;
import java.net.SocketTimeoutException;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/** 应用层拦截器直接返回响应，不发起公网或付费请求。 */
class HTTPProviderNoReplayAfterDoneTest {
    private HTTPProvider fixture(String payload, IOException trailingFailure, AtomicInteger attempts) throws Exception {
        HTTPProvider provider = new HTTPProvider("fake-local-key", "http://127.0.0.1:1", "local-no-replay",
                5, StreamRecoveryConfig.defaults());
        Field field = HTTPProvider.class.getDeclaredField("httpClient");
        field.setAccessible(true);
        OkHttpClient client = ((OkHttpClient) field.get(provider)).newBuilder().addInterceptor(chain -> {
            attempts.incrementAndGet();
            BufferedSource source = StreamResponseParserDoneTest.failingAfter(payload, trailingFailure,
                    new AtomicInteger());
            ResponseBody body = new ResponseBody() {
                @Override public MediaType contentType() { return MediaType.parse("text/event-stream"); }
                @Override public long contentLength() { return -1; }
                @Override public BufferedSource source() { return source; }
            };
            return new Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1)
                    .code(200).message("local").body(body).build();
        }).build();
        field.set(provider, client);
        return provider;
    }

    private void assertDoneDoesNotReplay(IOException trailingFailure) throws Exception {
        AtomicInteger attempts = new AtomicInteger();
        AtomicInteger chunks = new AtomicInteger();
        String payload = StreamResponseParserDoneTest.TEXT + StreamResponseParserDoneTest.TOOL + "data: [DONE]\n";
        try (HTTPProvider provider = fixture(payload, trailingFailure, attempts)) {
            LLMResponse result = provider.chatStream(List.of(Message.user("local")), null, "fake", Map.of(),
                    s -> chunks.incrementAndGet());
            assertEquals(1, attempts.get());
            assertEquals(1, chunks.get());
            assertEquals("ok", result.getContent());
            assertEquals(1, result.getToolCalls().size());
        }
    }

    @Test void doneThenTimeoutDoesNotReplay() throws Exception {
        assertDoneDoesNotReplay(new SocketTimeoutException("local timeout"));
    }

    @Test void doneThenEofDoesNotReplay() throws Exception {
        assertDoneDoesNotReplay(new EOFException("local EOF"));
    }

    @Test void partialTimeoutDoesNotReplayAndHasTimeoutCode() throws Exception {
        AtomicInteger attempts = new AtomicInteger();
        try (HTTPProvider provider = fixture(StreamResponseParserDoneTest.TEXT,
                new SocketTimeoutException("local timeout"), attempts)) {
            LLMException failure = assertThrows(LLMException.class,
                    () -> provider.chatStream(List.of(Message.user("local")), null, "fake", Map.of(), s -> { }));
            assertEquals(1, attempts.get());
            assertEquals("LLM_TIMEOUT", failure.getErrorCode());
            assertFalse(LLMFailureMessages.friendlyMessage(failure).contains("连接被重置"));
        }
    }

    @Test void partialEofKeepsStableCodeAndHasAccurateMessage() throws Exception {
        AtomicInteger attempts = new AtomicInteger();
        try (HTTPProvider provider = fixture(StreamResponseParserDoneTest.TEXT,
                new EOFException(), attempts)) {
            LLMException failure = assertThrows(LLMException.class,
                    () -> provider.chatStream(List.of(Message.user("local")), null, "fake", Map.of(), s -> { }));
            assertEquals(1, attempts.get());
            assertEquals("LLM_STREAM_INTERRUPTED", failure.getErrorCode());
            assertTrue(LLMFailureMessages.friendlyMessage(failure).contains("连接提前关闭"));
        }
    }
    @Test void cancellationDuringOutputKeepsCancelledCodeAndOrigin() throws Exception {
        AtomicInteger attempts = new AtomicInteger();
        try (LogCapture capture = LogCapture.attach("gladosclaw.provider");
             HTTPProvider provider = fixture(StreamResponseParserDoneTest.TEXT,
                     new IOException("cancelled locally"), attempts)) {
            LLMException failure = assertThrows(LLMException.class, () -> provider.chatStream(
                    List.of(Message.user("local")), null, "fake",
                    Map.of("execution_run_id", "local-cancel"), s -> assertTrue(provider.cancel("local-cancel"))));
            assertEquals("LLM_CANCELLED", failure.getErrorCode());
            assertEquals(1, attempts.get());
            assertTrue(capture.text().contains("execution_cancel"));
            assertTrue(capture.text().contains("physical_attempt_id"));
            assertFalse(capture.text().contains("fake-local-key"));
        }
    }

    @Test void repeatedLogicalIdHasDifferentPhysicalIds() throws Exception {
        AtomicInteger attempts = new AtomicInteger();
        try (LogCapture capture = LogCapture.attach("gladosclaw.provider");
             HTTPProvider provider = fixture(StreamResponseParserDoneTest.TEXT + "data: [DONE]\n",
                     new EOFException(), attempts)) {
            for (int i = 0; i < 2; i++) {
                provider.chatStream(List.of(Message.user("private-local-body")), null, "fake",
                        Map.of("request_id", "same-logical-id"), s -> { });
            }
            var requests = capture.events().stream().map(e -> e.getFormattedMessage())
                    .filter(s -> s.contains("LLM stream request {")).toList();
            assertEquals(2, requests.size());
            assertNotEquals(requests.get(0), requests.get(1));
            assertTrue(capture.text().contains("done_received"));
            assertTrue(capture.text().contains("bytes_since_header"));
            assertFalse(capture.text().contains("private-local-body"));
            assertFalse(capture.text().contains("fake-local-key"));
        }
    }

}
