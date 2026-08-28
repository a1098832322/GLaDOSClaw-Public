package com.zl.ai.gladosclaw.web.handler;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpExchange;
import com.zl.ai.gladosclaw.config.Config;
import com.zl.ai.gladosclaw.skills.MarketplaceConfigManager;
import com.zl.ai.gladosclaw.web.SecurityMiddleware;
import com.zl.ai.gladosclaw.web.WebUtils;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ConfigHandlerValidationTest {

    @Test
    void rejectsInvalidValuesBeforeMutatingAgentConfig() throws Exception {
        Config config = Config.defaultConfig();
        int originalMaxTokens = config.getAgent().getMaxTokens();
        SecurityMiddleware security = mock(SecurityMiddleware.class);
        when(security.preCheck(any())).thenReturn(true);
        ConfigHandler handler = new ConfigHandler(config, security, mock(ProvidersHandler.class), null,
                mock(MarketplaceConfigManager.class));
        HttpExchange exchange = mockExchange("PUT", "/api/config/agent", "{\"maxTokens\":0}");

        handler.handle(exchange);

        assertEquals(originalMaxTokens, config.getAgent().getMaxTokens());
        verify(exchange).sendResponseHeaders(400, ((ByteArrayOutputStream) exchange.getResponseBody()).size());
        assertTrue(((ByteArrayOutputStream) exchange.getResponseBody()).toString(StandardCharsets.UTF_8)
                .contains("maxTokens"));
    }

    @Test
    void validatesNumericTypesAndRuntimePaths() {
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
                .put("compressMessageThreshold", 80)
                .put("compressTokenPercentage", 75)
                .put("harnessBudgetTokens", 0);
        assertEquals(null, ConfigHandler.validateAgentUpdate(valid));
    }

    private HttpExchange mockExchange(String method, String path, String body) {
        HttpExchange exchange = mock(HttpExchange.class);
        when(exchange.getRequestMethod()).thenReturn(method);
        when(exchange.getRequestURI()).thenReturn(URI.create(path));
        when(exchange.getRequestBody()).thenReturn(new ByteArrayInputStream(body.getBytes(StandardCharsets.UTF_8)));
        when(exchange.getResponseHeaders()).thenReturn(new Headers());
        when(exchange.getResponseBody()).thenReturn(new ByteArrayOutputStream());
        return exchange;
    }
}
