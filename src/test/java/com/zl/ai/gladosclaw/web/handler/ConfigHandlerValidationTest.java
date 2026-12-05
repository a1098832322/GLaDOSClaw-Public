package com.zl.ai.gladosclaw.web.handler;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpExchange;
import com.zl.ai.gladosclaw.config.Config;
import com.zl.ai.gladosclaw.config.ConfigLoader;
import com.zl.ai.gladosclaw.config.AgentSecurityConfig;
import com.zl.ai.gladosclaw.skills.MarketplaceConfigManager;
import com.zl.ai.gladosclaw.web.SecurityMiddleware;
import com.zl.ai.gladosclaw.web.WebUtils;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ConfigHandlerValidationTest {

    @TempDir
    Path tempDir;

    private SecurityMiddleware security;

    @BeforeEach
    void setUp() throws Exception {
        security = mock(SecurityMiddleware.class);
        when(security.preCheck(any())).thenReturn(true);
    }

    @Test
    void rejectsInvalidValuesBeforeMutatingAgentConfig() throws Exception {
        Config config = Config.defaultConfig();
        int originalMaxTokens = config.getAgent().getMaxTokens();
        SecurityMiddleware security = mock(SecurityMiddleware.class);
        when(security.preCheck(any())).thenReturn(true);
        ConfigHandler handler = new ConfigHandler(config, security, mock(ProvidersHandler.class), null,
                mock(MarketplaceConfigManager.class));
        ByteArrayOutputStream responseBody = new ByteArrayOutputStream();
        HttpExchange exchange = mockExchange("PUT", "/api/config/agent", "{\"maxTokens\":0}", responseBody);

        handler.handle(exchange);

        assertEquals(originalMaxTokens, config.getAgent().getMaxTokens());
        verify(exchange).sendResponseHeaders(400, responseBody.size());
        assertTrue(responseBody.toString(StandardCharsets.UTF_8)
                .contains("maxTokens"));
    }

    @Test
    void rejectsTooManyDesktopRoutingFallbacksBeforeMutatingConfig() throws Exception {
        Config config = Config.defaultConfig();
        var original = config.getAgent().getDesktopModelRouting().getFallbackModels();
        String models = java.util.stream.IntStream.range(0, 21)
                .mapToObj(i -> "\"model-" + i + "\"")
                .collect(java.util.stream.Collectors.joining(","));
        ByteArrayOutputStream responseBody = new ByteArrayOutputStream();
        ConfigHandler handler = handler(config);
        HttpExchange exchange = mockExchange("PUT", "/api/config/model",
                "{\"desktopModelRouting\":{\"fallbackModels\":[" + models + "]}}", responseBody);

        handler.handle(exchange);

        assertEquals(original, config.getAgent().getDesktopModelRouting().getFallbackModels());
        verify(exchange).sendResponseHeaders(400, responseBody.size());
        assertTrue(responseBody.toString(StandardCharsets.UTF_8).contains("最多支持 20 个模型"));
    }

    @Test
    void validatesNumericTypesAndRuntimePaths() throws Exception {
        ObjectNode invalidTemperature = WebUtils.MAPPER.createObjectNode().put("temperature", "0.5");
        assertNotNull(ConfigHandler.validateAgentUpdate(invalidTemperature));

        ObjectNode invalidPath = WebUtils.MAPPER.createObjectNode().put("nodeExecutablePath", "node");
        assertNotNull(ConfigHandler.validateAgentUpdate(invalidPath));

        ObjectNode invalidCompressionPercentage = WebUtils.MAPPER.createObjectNode()
                .put("compressTokenPercentage", 96);
        assertNotNull(ConfigHandler.validateAgentUpdate(invalidCompressionPercentage));

        ObjectNode valid = WebUtils.MAPPER.createObjectNode()
                .put("maxTokens", 16_384)
                .put("temperature", 0.7)
                .put("compressTokenPercentage", 75)
                .put("harnessBudgetTokens", 0);
        assertEquals(null, ConfigHandler.validateAgentUpdate(valid));
    }

    @Test
    void acceptsRuntimeDirectoryContainingExecutableAndRejectsMissingPath() throws Exception {
        Path root = Files.createDirectories(tempDir.resolve("node runtime"));
        Path bin = Files.createDirectories(root.resolve("bin"));
        boolean windows = System.getProperty("os.name").toLowerCase().contains("win");
        Path node = Files.createFile(bin.resolve(windows ? "node.exe" : "node"));
        node.toFile().setExecutable(true);
        assertEquals(null, ConfigHandler.validateAgentUpdate(WebUtils.MAPPER.createObjectNode()
                .put("nodeExecutablePath", root.toString())));
        assertNotNull(ConfigHandler.validateAgentUpdate(WebUtils.MAPPER.createObjectNode()
                .put("nodeExecutablePath", root.resolve("missing").toString())));
    }

    @Test
    void rejectsLegacyBlacklistWritesBeforeAnyMutation() {
        ObjectNode flat = WebUtils.MAPPER.createObjectNode();
        flat.putArray("commandBlacklist").add("rm -rf");
        flat.put("commandBlacklistEnabled", false);
        assertTrue(ConfigHandler.validateAgentUpdate(flat).contains("commandBlacklist"));

        ObjectNode nested = WebUtils.MAPPER.createObjectNode();
        nested.putObject("security").put("sandboxBackend", "APPLICATION");
        assertTrue(ConfigHandler.validateAgentUpdate(nested).contains("security.sandboxBackend"));
    }

    @Test
    void exportsConservativeSecuritySnapshotWithoutBroadAllow() throws Exception {
        Config config = Config.defaultConfig();
        AgentSecurityConfig policy = config.getAgent().getSecurity();
        policy.setFileAccess(AgentSecurityConfig.FileAccessScope.HOST_ACCESSIBLE);
        policy.getAuditAi().setEnabled(true);
        policy.getAuditAi().setModel("audit-model");

        ConfigHandler handler = handler(config);
        ByteArrayOutputStream responseBody = new ByteArrayOutputStream();
        handler.handle(mockExchange("GET", "/api/config/security/export", "", responseBody));

        var exported = WebUtils.MAPPER.readTree(responseBody.toString(StandardCharsets.UTF_8));
        // 导出绝不放大范围，也不自动打开审计 AI（§14.2/§14.3）。
        assertEquals("WORKSPACE_ONLY", exported.path("fileAccess").asText());
        assertTrue(!exported.path("auditAi").path("enabled").asBoolean());
        assertEquals("", exported.path("auditAi").path("model").asText());
        assertTrue(exported.path("commandRules").isArray());
        // 旧字段不再出现在读写契约里。
        assertTrue(exported.path("sandboxMode").isMissingNode());
        assertTrue(exported.path("networkPolicy").isMissingNode());
        assertTrue(exported.path("approvalPreset").isMissingNode());
    }

    @Test
    void apiMigratesSmartToAutoAndReportsSource() throws Exception {
        Config config = Config.defaultConfig();
        ConfigHandler handler = handler(config, tempDir.resolve("smart-config.json").toString());
        ByteArrayOutputStream responseBody = new ByteArrayOutputStream();
        HttpExchange exchange = mockExchange("PUT", "/api/config/agent",
                "{\"security\":{\"approvalMode\":\"SMART\"}}", responseBody);

        handler.handle(exchange);

        assertEquals(AgentSecurityConfig.ApprovalMode.AUTO,
                config.getAgent().getSecurity().getApprovalMode());
        JsonNode response = WebUtils.MAPPER.readTree(responseBody.toString(StandardCharsets.UTF_8));
        assertEquals("SMART", response.path("migratedFrom").asText());
    }

    @Test
    void rollsBackOnlySafePolicyAndPersistsItForRestart() throws Exception {
        Path configPath = tempDir.resolve("config.json");
        Config config = Config.defaultConfig();
        AgentSecurityConfig previous = config.getAgent().getSecurity();
        previous.setApprovalMode(AgentSecurityConfig.ApprovalMode.AUTO);
        previous.setApprovalPolicyVersion(4);
        previous.setFileAccess(AgentSecurityConfig.FileAccessScope.HOST_ACCESSIBLE);
        previous.setCommandRules(List.of(AgentSecurityConfig.CommandRule.executable(
                "rule-custom", "自定义规则", true, "curl -T", "向外上传")));
        ConfigLoader.save(configPath.toString(), config);

        config.getAgent().getSecurity().setApprovalMode(AgentSecurityConfig.ApprovalMode.MANUAL);
        ConfigLoader.save(configPath.toString(), config);

        ConfigHandler handler = handler(config, configPath.toString());
        ByteArrayOutputStream responseBody = new ByteArrayOutputStream();
        HttpExchange exchange = mockExchange("POST", "/api/config/security/rollback",
                "{\"confirm\":true}", responseBody);
        handler.handle(exchange);

        verify(exchange).sendResponseHeaders(200, responseBody.size());
        // 回滚恢复备份里的模式与规则，但目录范围收敛为仅工作空间、审计 AI 保持关闭。
        assertEquals(AgentSecurityConfig.ApprovalMode.AUTO,
                config.getAgent().getSecurity().getApprovalMode());
        assertEquals(AgentSecurityConfig.FileAccessScope.WORKSPACE_ONLY,
                config.getAgent().getSecurity().getFileAccess());
        assertTrue(config.getAgent().getSecurity().getCommandRules().stream()
                .anyMatch(rule -> "curl -T".equals(rule.pattern())));
        assertTrue(!config.getAgent().getSecurity().getAuditAi().isEnabled());

        Config restarted = ConfigLoader.load(configPath.toString());
        assertEquals(AgentSecurityConfig.ApprovalMode.AUTO,
                restarted.getAgent().getSecurity().getApprovalMode());
        assertEquals(AgentSecurityConfig.FileAccessScope.WORKSPACE_ONLY,
                restarted.getAgent().getSecurity().getFileAccess());
        assertTrue(Files.exists(configPath.resolveSibling("config.json.bak")));
    }

    private ConfigHandler handler(Config config) {
        return handler(config, tempDir.resolve("unused-config.json").toString());
    }

    private ConfigHandler handler(Config config, String configPath) {
        return new ConfigHandler(config, security, mock(ProvidersHandler.class), null,
                mock(MarketplaceConfigManager.class), configPath);
    }

    private HttpExchange mockExchange(String method, String path, String body) {
        return mockExchange(method, path, body, new ByteArrayOutputStream());
    }

    private HttpExchange mockExchange(String method, String path, String body,
                                      ByteArrayOutputStream responseBody) {
        HttpExchange exchange = mock(HttpExchange.class);
        when(exchange.getRequestMethod()).thenReturn(method);
        when(exchange.getRequestURI()).thenReturn(URI.create(path));
        when(exchange.getRequestBody()).thenReturn(new ByteArrayInputStream(body.getBytes(StandardCharsets.UTF_8)));
        when(exchange.getRequestHeaders()).thenReturn(new Headers());
        when(exchange.getResponseHeaders()).thenReturn(new Headers());
        when(exchange.getResponseBody()).thenReturn(responseBody);
        return exchange;
    }
}
