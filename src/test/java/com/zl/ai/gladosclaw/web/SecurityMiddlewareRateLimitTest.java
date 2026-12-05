package com.zl.ai.gladosclaw.web;

import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpExchange;
import com.zl.ai.gladosclaw.config.Config;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * {@link SecurityMiddleware#checkRateLimit} 的按 IP 每分钟限流（RPM）行为。
 *
 * <p>这是 PPO 端点的成本闸门之一：优化端点与聊天端点共用 {@code preCheck}，因此 RPM
 * 由本中间件统一强制，PPO 侧不重复实现。此处只验证 RPM 本身的 429 语义与「默认不限流」。</p>
 */
@DisplayName("SecurityMiddleware：RPM 限流 429")
class SecurityMiddlewareRateLimitTest {

    @Test
    @DisplayName("默认 rateLimitPerMinute=0：不限流，任何请求都放行")
    void disabledByDefault() throws Exception {
        Config config = new Config();
        assertEquals(0, config.getGateway().getRateLimitPerMinute(), "默认值必须保持 0（不限流）");

        SecurityMiddleware middleware = new SecurityMiddleware(config);
        for (int i = 0; i < 50; i++) {
            assertTrue(middleware.checkRateLimit(exchange("10.0.0.1")),
                    "未启用限流时第 " + (i + 1) + " 次请求也不应被拦");
        }
    }

    @Test
    @DisplayName("窗口内超出上限：第 N+1 次返回 429，且限流按 IP 独立")
    void exceedsLimit_returns429() throws Exception {
        Config config = new Config();
        config.getGateway().setRateLimitPerMinute(2);
        SecurityMiddleware middleware = new SecurityMiddleware(config);

        assertTrue(middleware.checkRateLimit(exchange("10.0.0.2")), "第 1 次应放行");
        assertTrue(middleware.checkRateLimit(exchange("10.0.0.2")), "第 2 次应放行");

        Captured over = new Captured("10.0.0.2");
        assertTrue(!middleware.checkRateLimit(over.exchange), "第 3 次应被拦");
        assertEquals(429, over.status(), "超限应返回 429");
        assertTrue(over.body().contains("Rate limit exceeded"), over.body());

        // 另一 IP 的窗口独立，不受影响。
        assertTrue(middleware.checkRateLimit(exchange("10.0.0.3")), "其他 IP 不应被连带限流");
    }

    // ==================== 夹具 ====================

    private static HttpExchange exchange(String ip) throws IOException {
        return new Captured(ip).exchange;
    }

    private static final class Captured {
        final HttpExchange exchange;
        final int[] status = {-1};

        Captured(String ip) {
            HttpExchange ex = mock(HttpExchange.class);
            when(ex.getRequestMethod()).thenReturn("POST");
            when(ex.getRequestURI()).thenReturn(URI.create("/api/prompt/optimize"));
            when(ex.getRequestHeaders()).thenReturn(new Headers());
            when(ex.getResponseHeaders()).thenReturn(new Headers());
            when(ex.getRequestBody()).thenReturn(new ByteArrayInputStream(new byte[0]));
            when(ex.getResponseBody()).thenReturn(new ByteArrayOutputStream());
            when(ex.getRemoteAddress()).thenReturn(new InetSocketAddress(ip, 43210));
            try {
                doAnswer(inv -> {
                    status[0] = inv.getArgument(0);
                    return null;
                }).when(ex).sendResponseHeaders(anyInt(), anyLong());
            } catch (IOException e) {
                throw new IllegalStateException(e);
            }
            this.exchange = ex;
        }

        int status() {
            return status[0];
        }

        String body() {
            return ((ByteArrayOutputStream) exchange.getResponseBody()).toString(StandardCharsets.UTF_8);
        }
    }
}
