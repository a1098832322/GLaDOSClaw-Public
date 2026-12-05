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
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 历史接口必须把"工具回传的图片"和"用户发的消息"区分开。
 *
 * <p>回归背景：OpenAI 兼容协议要求图片挂在 user 消息上，ReActExecutor 因此把
 * view_image / generate_image 的图片写成 role=user 并持久化。历史接口原样返回时，
 * 桌面端把每条 user 都建成用户气泡，用户会看到"我发了这张图"——而实时流里并没有。</p>
 *
 * <p>修复只发生在历史出参上：这里断言 origin/toolName/mediaAction 三个标记，
 * 不触碰存储格式，也不影响实时请求。</p>
 */
class SessionsHandlerToolMediaHistoryTest {

    @TempDir
    Path tempDir;

    @Test
    void marksLoadedToolImagesAsToolMedia() throws Exception {
        SessionManager sm = new SessionManager(tempDir.resolve("sessions").toString());
        sm.getOrCreate("web:test");
        sm.addFullMessage("web:test", Message.user(
                "（view_image 加载的图片：preview.png）",
                List.of("/tmp/glados-preview/preview.png")));

        String body = historyBody(sm);
        assertTrue(body.contains("\"origin\":\"tool_media\""), body);
        assertTrue(body.contains("\"toolName\":\"view_image\""), body);
        assertTrue(body.contains("\"mediaAction\":\"load\""), body);
    }

    @Test
    void marksGeneratedToolImagesWithGenerateAction() throws Exception {
        SessionManager sm = new SessionManager(tempDir.resolve("sessions").toString());
        sm.getOrCreate("web:test");
        sm.addFullMessage("web:test", Message.user(
                "（generate_image 生成的图片：a.png、b.png）",
                List.of("uploads/generated-images/a.png", "uploads/generated-images/b.png")));

        String body = historyBody(sm);
        assertTrue(body.contains("\"origin\":\"tool_media\""), body);
        assertTrue(body.contains("\"toolName\":\"generate_image\""), body);
        assertTrue(body.contains("\"mediaAction\":\"generate\""), body);
    }

    /** 真实用户消息（带图或纯文字）不得被误标成工具产物。 */
    @Test
    void leavesUserAuthoredMessagesUntouched() throws Exception {
        SessionManager sm = new SessionManager(tempDir.resolve("sessions").toString());
        sm.getOrCreate("web:test");
        sm.addFullMessage("web:test", Message.user(
                "帮我看看这张图",
                List.of("uploads/user-shot.png")));
        // 纯文字碰巧写了同样的文案（没有图片）也不得标记：标记只服务于图片归属。
        sm.addFullMessage("web:test", Message.user("（view_image 加载的图片：preview.png）"));

        String body = historyBody(sm);
        assertFalse(body.contains("tool_media"), "真实用户消息不得带工具来源标记：" + body);
        assertFalse(body.contains("mediaAction"), body);
    }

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

    private String historyBody(SessionManager sm) throws Exception {
        SecurityMiddleware security = mock(SecurityMiddleware.class);
        when(security.preCheck(any())).thenReturn(true);
        Config config = mock(Config.class);
        GatewayConfig gateway = mock(GatewayConfig.class);
        when(gateway.getCorsOrigin()).thenReturn("*");
        when(config.getGateway()).thenReturn(gateway);
        HttpExchange exchange = mockExchange("GET", "/api/sessions/web:test");
        new SessionsHandler(config, sm, security, tempDir.toString(),
                mock(AgentRuntime.class), mock(ChannelManager.class)).handle(exchange);
        return ((ByteArrayOutputStream) exchange.getResponseBody()).toString(StandardCharsets.UTF_8);
    }
}
