package com.zl.ai.gladosclaw.web.handler;

import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpExchange;
import com.zl.ai.gladosclaw.agent.AgentRuntime;
import com.zl.ai.gladosclaw.channels.ChannelManager;
import com.zl.ai.gladosclaw.config.Config;
import com.zl.ai.gladosclaw.config.GatewayConfig;
import com.zl.ai.gladosclaw.providers.Message;
import com.zl.ai.gladosclaw.session.SessionManager;
import com.zl.ai.gladosclaw.web.SecurityMiddleware;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 会话历史必须能解释"本轮未使用所选档位"。
 *
 * <p>回归背景：思考结果虽然写进了 {@link Message}，但历史接口没有序列化，
 * 前端刷新路径永远拿不到值——实时流显示降级、刷新后解释消失。</p>
 *
 * <p>本用例断言的是接口出参，而不是消息对象上的字段：字段存在不等于用户看得到。</p>
 */
class SessionsHandlerReasoningHistoryTest {

    @Test
    void historyExposesGeneratedVideoAndStatus() throws Exception {
        SessionManager sm = new SessionManager(tempDir.resolve("sessions").toString());
        sm.getOrCreate("web:test");
        Message video = new Message("assistant", "");
        video.setMode("video");
        video.setVideos(java.util.List.of("uploads/generated-videos/result.mp4"));
        video.setVideoMetas(java.util.List.of(new Message.VideoMeta("wan", 0.5, 5, 24)));
        video.setVideoPrompt("a scene");
        video.setVideoStatus("succeeded");
        sm.addFullMessage("web:test", video);
        sm.save(sm.getOrCreate("web:test"));
        sm = new SessionManager(tempDir.resolve("sessions").toString());
        String body = historyBody(sm);
        assertTrue(body.contains("\"videos\":[\"uploads/generated-videos/result.mp4\"]"), body);
        assertTrue(body.contains("\"videoPrompt\":\"a scene\""), body);
        assertTrue(body.contains("\"videoStatus\":\"succeeded\""), body);
        assertTrue(body.contains("\"durationSeconds\":5"), body);
    }

    @TempDir
    Path tempDir;

    private HttpExchange mockExchange(String method, String path) {
        HttpExchange ex = mock(HttpExchange.class);
        when(ex.getRequestMethod()).thenReturn(method);
        when(ex.getRequestURI()).thenReturn(URI.create(path));
        when(ex.getRequestHeaders()).thenReturn(new Headers());
        when(ex.getResponseHeaders()).thenReturn(new Headers());
        when(ex.getRequestBody()).thenReturn(new ByteArrayInputStream(new byte[0]));
        when(ex.getResponseBody()).thenReturn(new ByteArrayOutputStream());
        return ex;
    }

    private SessionsHandler newHandler(SessionManager sm) throws java.io.IOException {
        SecurityMiddleware security = mock(SecurityMiddleware.class);
        when(security.preCheck(any())).thenReturn(true);
        Config config = mock(Config.class);
        GatewayConfig gateway = mock(GatewayConfig.class);
        when(gateway.getCorsOrigin()).thenReturn("*");
        when(config.getGateway()).thenReturn(gateway);
        return new SessionsHandler(config, sm, security, tempDir.toString(),
                mock(AgentRuntime.class), mock(ChannelManager.class));
    }

    private String historyBody(SessionManager sm) throws Exception {
        HttpExchange exchange = mockExchange("GET", "/api/sessions/web:test");
        newHandler(sm).handle(exchange);
        return ((ByteArrayOutputStream) exchange.getResponseBody()).toString(StandardCharsets.UTF_8);
    }

    /** 带降级快照的 assistant 消息：历史接口必须把 requested/effective 一并返回。 */
    @Test
    void historyExposesRequestedAndEffectiveLevels() throws Exception {
        SessionManager sm = new SessionManager(tempDir.resolve("sessions").toString());
        sm.getOrCreate("web:test");

        Message assistant = new Message("assistant", "回答");
        assistant.setReasoningOutcome(new Message.ReasoningSnapshot("high", "medium",
                "reasoning_effort", "degraded"), "本轮未使用所选档位：high → medium");
        sm.addFullMessage("web:test", assistant);

        String body = historyBody(sm);
        assertTrue(body.contains("\"requestedLevel\":\"high\""), "历史必须回传请求档位：" + body);
        assertTrue(body.contains("\"effectiveLevel\":\"medium\""), "历史必须回传实际档位：" + body);
        assertTrue(body.contains("\"status\":\"degraded\""), "历史必须回传处理状态：" + body);
        assertTrue(body.contains("\"protocol\":\"reasoning_effort\""), "历史必须回传协议：" + body);
        assertTrue(body.contains("本轮未使用所选档位"), "历史必须保留可读说明：" + body);
    }

    /** 旧会话没有结构化快照：只回状态与说明，不得用当前配置回填档位。 */
    @Test
    void historyWithoutSnapshotDoesNotFabricateLevels() throws Exception {
        SessionManager sm = new SessionManager(tempDir.resolve("sessions").toString());
        sm.getOrCreate("web:test");

        Message legacy = new Message("assistant", "回答");
        legacy.setReasoningStatus("cannot_disable");
        legacy.setReasoningDetail("当前模型不支持显式关闭思考，本轮沿用模型默认行为");
        sm.addFullMessage("web:test", legacy);

        String body = historyBody(sm);
        assertTrue(body.contains("\"reasoningStatus\":\"cannot_disable\""), body);
        assertTrue(body.contains("当前模型不支持显式关闭思考"), body);
        assertFalse(body.contains("\"reasoning\":{"), "无快照时不得伪造结构化档位：" + body);
    }

    /** 与思考无关的普通消息不应携带空快照字段，避免前端把"没有"误读成"关闭"。 */
    @Test
    void plainMessagesCarryNoReasoningFields() throws Exception {
        SessionManager sm = new SessionManager(tempDir.resolve("sessions").toString());
        sm.getOrCreate("web:test");
        sm.addFullMessage("web:test", Message.user("你好"));

        String body = historyBody(sm);
        assertFalse(body.contains("\"reasoning\""), body);
        assertFalse(body.contains("reasoningStatus"), body);
    }

    /**
     * 历史必须回传缓存用量与窗口来源。
     *
     * <p>回归背景：缓存命中的分子只存在 {@link Message.TokenUsage#getCachedTokens()} 里，
     * 历史接口漏掉它时，重启后每条历史消息的"缓存命中率"整段消失，只有本进程内的流式事件还留着。</p>
     */
    @Test
    void historyExposesCachedTokensAndWindowSource() throws Exception {
        SessionManager sm = new SessionManager(tempDir.resolve("sessions").toString());
        sm.getOrCreate("web:test");
        Message assistant = new Message("assistant", "回答");
        Message.TokenUsage usage = new Message.TokenUsage(120_000, 800, 120_800, 256_000);
        usage.setCachedTokens(75_000);
        usage.setContextWindowSource("configured");
        assistant.setTokenUsage(usage);
        sm.addFullMessage("web:test", assistant);

        String body = historyBody(sm);
        assertTrue(body.contains("\"cachedTokens\":75000"), "历史必须回传缓存用量：" + body);
        assertTrue(body.contains("\"modelContextWindow\":256000"), "历史必须回传窗口上限：" + body);
        assertTrue(body.contains("\"contextWindowSource\":\"configured\""), "历史必须回传窗口来源：" + body);
    }

    /**
     * 分段构成必须逐条回传，否则刷新/重启后构成条会消失，只剩"最后一轮看得到"的假象。
     */
    @Test
    void historyExposesContextSegments() throws Exception {
        SessionManager sm = new SessionManager(tempDir.resolve("sessions").toString());
        sm.getOrCreate("web:test");
        Message assistant = new Message("assistant", "回答");
        Message.TokenUsage usage = new Message.TokenUsage(24_000, 200, 24_200, 256_000);
        usage.setContextSegments(java.util.List.of(
                new Message.TokenUsage.ContextSegment("system", 400),
                new Message.TokenUsage.ContextSegment("messages", 23_600)));
        usage.setContextSegmentsSource("estimated_normalized");
        assistant.setTokenUsage(usage);
        sm.addFullMessage("web:test", assistant);

        String body = historyBody(sm);
        assertTrue(body.contains("\"contextSegments\":["), "历史必须回传构成：" + body);
        assertTrue(body.contains("{\"key\":\"system\",\"tokens\":400}"), body);
        assertTrue(body.contains("\"contextSegmentsSource\":\"estimated_normalized\""), body);
    }

    /** 旧会话没有构成：不得输出空数组，避免前端把它当成"有五段但都是 0"。 */
    @Test
    void historyWithoutSegmentsOmitsField() throws Exception {
        SessionManager sm = new SessionManager(tempDir.resolve("sessions").toString());
        sm.getOrCreate("web:test");
        Message assistant = new Message("assistant", "回答");
        assistant.setTokenUsage(new Message.TokenUsage(1_000, 20, 1_020, 256_000));
        sm.addFullMessage("web:test", assistant);

        String body = historyBody(sm);
        assertFalse(body.contains("contextSegments"), body);
    }
}
