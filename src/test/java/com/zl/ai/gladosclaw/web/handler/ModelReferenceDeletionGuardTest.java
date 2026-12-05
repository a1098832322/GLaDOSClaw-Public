package com.zl.ai.gladosclaw.web.handler;

import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpExchange;
import com.zl.ai.gladosclaw.config.Config;
import com.zl.ai.gladosclaw.config.ModelsConfig;
import com.zl.ai.gladosclaw.web.SecurityMiddleware;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * V-01 扩展：删除 Provider / 模型的 HTTP 契约。
 *
 * <p>断言两件事：被引用的目标返回 400，且拒绝时配置零副作用（Provider、模型定义
 * 都还在）。引用清单同时覆盖专用模型和 Desktop 自动路由。</p>
 */
class ModelReferenceDeletionGuardTest {

    @TempDir
    Path tempHome;

    /** WebUtils.saveConfig 写的是 user.home/.glados/config.json，必须重定向到临时目录。 */
    private String originalUserHome;

    private SecurityMiddleware security;
    private Config config;

    @BeforeEach
    void setUp() throws Exception {
        originalUserHome = System.getProperty("user.home");
        System.setProperty("user.home", tempHome.toString());
        security = mock(SecurityMiddleware.class);
        when(security.preCheck(any())).thenReturn(true);
        config = Config.defaultConfig();
        // 主对话默认模型指向 openai 之外，避免干扰本测试的引用集合。
        config.getAgent().setModel("");
        // 全新安装不再预置 Provider：这里自带一个「保留用」的提供商，让删除用例
        // 命中的是引用保护，而不是「不能删除最后一个提供商」。
        config.getProviders().addProvider("keep", new com.zl.ai.gladosclaw.config.ProvidersConfig.ProviderConfig(
                com.zl.ai.gladosclaw.config.ProvidersConfig.getDefaultApiBase("deepseek")));
    }

    @AfterEach
    void tearDown() {
        if (originalUserHome != null) System.setProperty("user.home", originalUserHome);
    }

    private void registerModel(String provider, String modelName) {
        // 全新安装不预置 Provider：测试用 openai 前先登记。
        if (config.getProviders().getByName(provider) == null) {
            config.getProviders().addProvider(provider,
                    new com.zl.ai.gladosclaw.config.ProvidersConfig.ProviderConfig(
                            com.zl.ai.gladosclaw.config.ProvidersConfig.getDefaultApiBase(provider)));
        }
        ModelsConfig.ModelDefinition definition = new ModelsConfig.ModelDefinition();
        definition.setProvider(provider);
        definition.setModel("upstream-" + modelName);
        config.getModels().getDefinitions().put(modelName, definition);
    }

    private HttpExchange mockExchange(String method, String path) {
        HttpExchange exchange = mock(HttpExchange.class);
        when(exchange.getRequestMethod()).thenReturn(method);
        when(exchange.getRequestURI()).thenReturn(URI.create(path));
        when(exchange.getRequestBody()).thenReturn(new ByteArrayInputStream(new byte[0]));
        when(exchange.getRequestHeaders()).thenReturn(new Headers());
        when(exchange.getResponseHeaders()).thenReturn(new Headers());
        when(exchange.getResponseBody()).thenReturn(new ByteArrayOutputStream());
        return exchange;
    }

    private String deleteProvider(String name) throws Exception {
        ProvidersHandler handler = new ProvidersHandler(config, security, null);
        HttpExchange exchange = mockExchange("DELETE", "/api/providers/" + name);
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        when(exchange.getResponseBody()).thenReturn(body);
        handler.handle(exchange);
        verify(exchange).sendResponseHeaders(400, body.size());
        return body.toString(StandardCharsets.UTF_8);
    }

    private String deleteModel(String name) throws Exception {
        ModelsHandler handler = new ModelsHandler(config, security,
                new ProvidersHandler(config, security, null), null);
        HttpExchange exchange = mockExchange("DELETE", "/api/models/" + name);
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        when(exchange.getResponseBody()).thenReturn(body);
        handler.handle(exchange);
        verify(exchange).sendResponseHeaders(400, body.size());
        return body.toString(StandardCharsets.UTF_8);
    }

    private String deleteModelConfirmed(String name) throws Exception {
        ModelsHandler handler = new ModelsHandler(config, security,
                new ProvidersHandler(config, security, null), null);
        HttpExchange exchange = mockExchange("DELETE", "/api/models/" + name + "?confirm=true");
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        when(exchange.getResponseBody()).thenReturn(body);
        handler.handle(exchange);
        verify(exchange).sendResponseHeaders(200, body.size());
        return body.toString(StandardCharsets.UTF_8);
    }

    @Test
    void providerDeletionIsRejectedWhileAuditAiUsesOneOfItsModels() throws Exception {
        registerModel("openai", "audit-model");
        config.getAgent().getSecurity().getAuditAi().setEnabled(true);
        config.getAgent().getSecurity().getAuditAi().setModel("audit-model");

        String body = deleteProvider("openai");

        assertTrue(body.contains("security.auditAi.model"), body);
        assertTrue(body.contains("associatedModels"), body);
        assertNotNull(config.getProviders().getByName("openai"), "拒绝时不能删掉 Provider");
        assertNotNull(config.getModels().getDefinitions().get("audit-model"), "拒绝时不能删掉模型");
    }

    @Test
    void providerDeletionIsRejectedWhileDreamingUsesOneOfItsModels() throws Exception {
        registerModel("openai", "dream-model");
        config.getDreaming().setModel("dream-model");

        String body = deleteProvider("openai");

        assertTrue(body.contains("dreaming.model"), body);
        assertNotNull(config.getProviders().getByName("openai"));
        assertNotNull(config.getModels().getDefinitions().get("dream-model"));
    }

    @Test
    void providerDeletionIsRejectedWhileLane2UsesOneOfItsModels() throws Exception {
        registerModel("openai", "lane2-model");
        config.getDreaming().getLane2().setModel("lane2-model");

        String body = deleteProvider("openai");

        assertTrue(body.contains("dreaming.lane2.model"), body);
        assertNotNull(config.getProviders().getByName("openai"));
    }

    @Test
    void modelDeletionIsRejectedWhileAuditAiUsesIt() throws Exception {
        registerModel("openai", "audit-model");
        config.getAgent().getSecurity().getAuditAi().setEnabled(true);
        config.getAgent().getSecurity().getAuditAi().setModel("audit-model");

        String body = deleteModel("audit-model");

        assertTrue(body.contains("security.auditAi.model"), body);
        assertTrue(body.contains("associatedModels"), body);
        assertNotNull(config.getModels().getDefinitions().get("audit-model"),
                "拒绝时模型定义必须原样保留");
    }

    @Test
    void modelDeletionIsRejectedWhileDreamingUsesIt() throws Exception {
        registerModel("openai", "dream-model");
        config.getDreaming().setModel("dream-model");

        String body = deleteModel("dream-model");

        assertTrue(body.contains("dreaming.model"), body);
        assertNotNull(config.getModels().getDefinitions().get("dream-model"));
    }

    @Test
    void confirmedDeletionCleansReferencesAndReplacesMainModel() throws Exception {
        registerModel("openai", "main-model");
        registerModel("openai", "fallback-model");
        config.getAgent().setModel("main-model");
        config.getAgent().setSubagentModel("main-model");
        config.getAgent().setVisionModel("main-model");
        config.getAgent().getDesktopModelRouting().setFallbackModels(
                java.util.List.of("main-model", "fallback-model"));

        String body = deleteModelConfirmed("main-model");

        assertTrue(body.contains("fallback-model"), body);
        assertNull(config.getModels().getDefinitions().get("main-model"));
        assertEquals("fallback-model", config.getAgent().getModel());
        assertEquals("", config.getAgent().getSubagentModel());
        assertEquals("", config.getAgent().getVisionModel());
        assertFalse(config.getAgent().getDesktopModelRouting().getFallbackModels().contains("main-model"));
    }

    @Test
    void modelDeletionStillRejectsTheActiveMainModel() throws Exception {
        registerModel("openai", "main-model");
        config.getAgent().setModel("main-model");

        String body = deleteModel("main-model");

        assertTrue(body.contains("agent.model"), body);
        assertNotNull(config.getModels().getDefinitions().get("main-model"));
    }

    @Test
    void clearingTheReferenceReleasesTheModelForDeletion() throws Exception {
        registerModel("openai", "audit-model");
        config.getAgent().getSecurity().getAuditAi().setEnabled(false);
        config.getAgent().getSecurity().getAuditAi().setModel("audit-model");

        assertFalse(deleteModel("audit-model").isEmpty(), "仍被引用时必须先拒绝");

        // 用户按错误信息清空字段后，同一个删除请求应当放行。
        config.getAgent().getSecurity().getAuditAi().setModel("");
        ModelsHandler handler = new ModelsHandler(config, security,
                new ProvidersHandler(config, security, null), null);
        HttpExchange exchange = mockExchange("DELETE", "/api/models/audit-model");
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        when(exchange.getResponseBody()).thenReturn(body);
        handler.handle(exchange);

        verify(exchange).sendResponseHeaders(200, body.size());
        assertNull(config.getModels().getDefinitions().get("audit-model"),
                "解除引用后模型应被真正删除");
    }

    @Test
    void unreferencedModelStillDeletes() throws Exception {
        registerModel("openai", "spare-model");

        ModelsHandler handler = new ModelsHandler(config, security,
                new ProvidersHandler(config, security, null), null);
        HttpExchange exchange = mockExchange("DELETE", "/api/models/spare-model");
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        when(exchange.getResponseBody()).thenReturn(body);
        handler.handle(exchange);

        verify(exchange).sendResponseHeaders(200, body.size());
        assertNull(config.getModels().getDefinitions().get("spare-model"));
        assertEquals(0, config.getDreaming().getLane2().getModel().length());
    }
}
