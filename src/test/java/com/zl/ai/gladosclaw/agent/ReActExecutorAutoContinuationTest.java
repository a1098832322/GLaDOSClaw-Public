package com.zl.ai.gladosclaw.agent;

import com.zl.ai.gladosclaw.providers.HTTPProvider;
import com.zl.ai.gladosclaw.providers.LLMProvider;
import com.zl.ai.gladosclaw.providers.LLMResponse;
import com.zl.ai.gladosclaw.providers.LLMStreamException;
import com.zl.ai.gladosclaw.providers.Message;
import com.zl.ai.gladosclaw.providers.StreamEvent;
import com.zl.ai.gladosclaw.providers.StreamProgressSnapshot;
import com.zl.ai.gladosclaw.session.SessionManager;
import com.zl.ai.gladosclaw.tools.ToolRegistry;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 纯文本自动续写（需求 §7.6 / §9.4 方案 B）。
 *
 * <p>验证续写输出先在服务端缓存、边界去重后才把增量一次性推给前端——前端永远看不到
 * 重复续写前缀（§11.5 STREAM-FAIL-02 的「续写回调前去重」）。</p>
 */
@DisplayName("自动续写回调前去重")
class ReActExecutorAutoContinuationTest {

    @TempDir
    Path workspace;

    /** 只记录内容 chunk 的客户端回调，忽略模型信息/思考/用量等结构化事件。 */
    private static final class RecordingCallback implements LLMProvider.EnhancedStreamCallback {
        final List<String> contents = new ArrayList<>();

        @Override
        public void onChunk(String content) {
            if (content != null && !content.isEmpty()) contents.add(content);
        }

        @Override
        public void onEvent(StreamEvent event) {
            if (event != null && event.getType() == StreamEvent.EventType.CONTENT) {
                String content = event.getContent();
                if (content != null && !content.isEmpty()) contents.add(content);
            }
        }
    }

    private ReActExecutor newExecutor(LLMProvider provider, SessionManager sessions) {
        return new ReActExecutor(provider, new ToolRegistry(), sessions,
                "test-model", "test-provider", 5, 16384);
    }

    private static LLMStreamException incompleteStream() {
        return new LLMStreamException(LLMStreamException.Kind.INCOMPLETE,
                "LLM stream incomplete: connection closed", null, null, null,
                new StreamProgressSnapshot(3, 0, 0, false, false,
                        StreamProgressSnapshot.ORIGIN_LOCAL_TRANSPORT, 0L),
                null);
    }

    /**
     * 装一个先输出 {@code partial} 再断流、续写时返回 {@code continuation} 的 HTTPProvider。
     */
    private HTTPProvider providerWithContinuation(String partial, String continuation) {
        HTTPProvider provider = mock(HTTPProvider.class);
        when(provider.textContinuationEnabled()).thenReturn(true);
        when(provider.continuationMaxAttempts()).thenReturn(1);
        AtomicInteger calls = new AtomicInteger();
        when(provider.chatStream(anyList(), anyList(), anyString(), anyMap(), any()))
                .thenAnswer(invocation -> {
                    LLMProvider.StreamCallback callback = invocation.getArgument(4);
                    if (calls.getAndIncrement() == 0) {
                        callback.onChunk(partial);
                        throw incompleteStream();
                    }
                    callback.onChunk(continuation);
                    return new LLMResponse(continuation);
                });
        return provider;
    }

    @Test
    @DisplayName("续写重复前缀时：先服务端去重，前端只收到去重后的增量")
    void dedupsBeforeCallback() throws Exception {
        String partial = "已经生成的前半段。";
        String tail = "接着写后半段。";
        HTTPProvider provider = providerWithContinuation(partial, partial + tail);

        SessionManager sessions = new SessionManager(workspace.toString());
        ReActExecutor executor = newExecutor(provider, sessions);
        RecordingCallback client = new RecordingCallback();

        String result = executor.executeStream(
                new ArrayList<>(List.of(Message.user("写一段话"))), "web:autocont",
                client, null);

        assertEquals(partial + tail, result, "最终结果要合并去重后的续写");
        assertEquals(List.of(partial, tail), client.contents,
                "前端只能看到已输出部分和去重后的增量，绝不能看到重复前缀");
    }

    @Test
    @DisplayName("续写不重复前缀时：完整续写内容原样一次性推给前端")
    void forwardsFullContinuationWhenNoOverlap() throws Exception {
        String partial = "前面说到网关绑定。";
        String continuation = "完全不同的新段落，从另一个角度继续说明。";
        HTTPProvider provider = providerWithContinuation(partial, continuation);

        SessionManager sessions = new SessionManager(workspace.toString());
        ReActExecutor executor = newExecutor(provider, sessions);
        RecordingCallback client = new RecordingCallback();

        String result = executor.executeStream(
                new ArrayList<>(List.of(Message.user("写一段话"))), "web:autocont2",
                client, null);

        assertEquals(partial + continuation, result);
        assertEquals(List.of(partial, continuation), client.contents,
                "没有可靠重叠时不去重，但续写仍只推一次");
    }
}
