package com.zl.ai.gladosclaw.web.handler;

import com.sun.net.httpserver.HttpServer;
import com.zl.ai.gladosclaw.config.Config;
import com.zl.ai.gladosclaw.config.ModelsConfig;
import com.zl.ai.gladosclaw.config.ProvidersConfig;
import com.zl.ai.gladosclaw.providers.LLMException;
import com.zl.ai.gladosclaw.tools.TokenUsageStore;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link PromptOptimizeService} 的输入门禁、往返与用量记账（PPO + §7.5 成本闸门）。
 *
 * <p>上游用本地 {@code HttpServer} 桩验证真实 HTTP 路径（与 {@code ModelProbeServiceTest} 同款），
 * 不 mock Provider；{@code user.home} 由自动注册的 IsolatedHomeExtension 隔离，用量库另指向
 * {@link TempDir}。</p>
 */
@DisplayName("PromptOptimizeService：单次无状态优化")
class PromptOptimizeServiceTest {

    @TempDir
    Path tempDir;

    private HttpServer server;
    /** 命中上游（/chat/completions）的请求次数：用于断言"不该打上游就一次都别打"。 */
    private final AtomicInteger upstreamCalls = new AtomicInteger();

    @AfterEach
    void stopServer() {
        if (server != null) server.stop(0);
    }

    // ==================== 输入门禁：不合法就别打上游，省 token ====================

    @Test
    @DisplayName("空输入：直接拒绝，不调用上游")
    void blankInput_rejectedWithoutUpstream() throws Exception {
        startServer(okBody("优化后"));
        PromptOptimizeService service = new PromptOptimizeService(config());

        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> service.optimize("   "));

        assertTrue(e.getMessage().contains("请先输入"), e.getMessage());
        assertEquals(0, upstreamCalls.get(), "空输入不应调用上游");
    }

    @Test
    @DisplayName("超长输入：拒绝且不调用上游；恰好等于上限则放行")
    void oversizedInput_rejectedWithoutUpstream() throws Exception {
        startServer(okBody("优化后"));
        PromptOptimizeService service = new PromptOptimizeService(config());

        String tooLong = "x".repeat(PromptOptimizeService.MAX_INPUT_CHARS + 1);
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> service.optimize(tooLong));
        assertTrue(e.getMessage().contains("输入过长"), e.getMessage());
        assertEquals(0, upstreamCalls.get(), "超长输入不应调用上游");

        // 边界：恰好等于上限要放行（否则会误伤正常用例）
        String atLimit = "x".repeat(PromptOptimizeService.MAX_INPUT_CHARS);
        assertEquals("优化后", service.optimize(atLimit));
        assertEquals(1, upstreamCalls.get(), "上限内的输入应正常打到上游");
    }

    // ==================== 往返 ====================

    @Test
    @DisplayName("成功优化：返回改写文案，并把 token 用量记入共享存储")
    void success_returnsTextAndRecordsUsage() throws Exception {
        startServer(okBodyWithUsage("优化后的文案", 11, 22));
        TokenUsageStore store = new TokenUsageStore(tempDir.toString());
        PromptOptimizeService service = new PromptOptimizeService(config(), store);

        String result = service.optimize("帮我写个登录接口");

        assertEquals("优化后的文案", result);
        String today = LocalDate.now().toString();
        TokenUsageStore.TokenStats stats = store.query(today, today);
        assertEquals(1, stats.totalCalls, "一次优化应记一次用量");
        assertEquals(11, stats.totalPromptTokens);
        assertEquals(22, stats.totalCompletionTokens);
    }

    @Test
    @DisplayName("上游返回空文案：抛 LLMException(LLM_EMPTY_RESPONSE)，不返回空白")
    void emptyResponse_throwsLlmException() throws Exception {
        startServer(okBody("   "));
        PromptOptimizeService service = new PromptOptimizeService(config());

        LLMException e = assertThrows(LLMException.class, () -> service.optimize("写成空的"));

        assertEquals("LLM_EMPTY_RESPONSE", e.getErrorCode());
    }

    // ==================== 可用性 ====================

    @Test
    @DisplayName("无可用模型：availability 不可用，optimize 抛 IllegalStateException")
    void noUsableModel_reportsUnavailable() {
        PromptOptimizeService service = new PromptOptimizeService(new Config());

        PromptOptimizeService.Availability availability = service.availability();
        assertFalse(availability.available(), "未配置模型时优化能力应不可用");
        assertThrows(IllegalStateException.class, () -> service.optimize("随便写点什么"));
    }

    // ==================== 夹具 ====================

    /** 指向本地桩服务器的可用模型配置；主模型显式设为它是为了让解析结果确定。 */
    private Config config() {
        Config config = new Config();
        ProvidersConfig.ProviderConfig provider = new ProvidersConfig.ProviderConfig();
        provider.setApiKey("test-key");
        provider.setApiBase("http://127.0.0.1:" + server.getAddress().getPort());
        config.getProviders().addProvider("opt", provider);
        config.getModels().getDefinitions().put("opt-model",
                new ModelsConfig.ModelDefinition("opt", "actual-model", 4096));
        config.getAgent().setModel("opt-model");
        return config;
    }

    private static String okBody(String content) {
        return "{\"choices\":[{\"message\":{\"role\":\"assistant\",\"content\":\""
                + content + "\"},\"finish_reason\":\"stop\"}]}";
    }

    private static String okBodyWithUsage(String content, int promptTokens, int completionTokens) {
        return "{\"choices\":[{\"message\":{\"role\":\"assistant\",\"content\":\""
                + content + "\"},\"finish_reason\":\"stop\"}],"
                + "\"usage\":{\"prompt_tokens\":" + promptTokens
                + ",\"completion_tokens\":" + completionTokens
                + ",\"total_tokens\":" + (promptTokens + completionTokens) + "}}";
    }

    private void startServer(String responseBody) throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/chat/completions", exchange -> {
            upstreamCalls.incrementAndGet();
            exchange.getRequestBody().readAllBytes();
            byte[] bytes = responseBody.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        server.start();
    }
}
