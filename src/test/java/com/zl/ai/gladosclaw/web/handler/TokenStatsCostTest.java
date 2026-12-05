package com.zl.ai.gladosclaw.web.handler;

import com.zl.ai.gladosclaw.config.Config;
import com.zl.ai.gladosclaw.config.ModelsConfig;
import com.zl.ai.gladosclaw.web.WebUtils;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class TokenStatsCostTest {
    @Test void persistedCacheIsIncludedInInputAndDiscountedInApiCost(@org.junit.jupiter.api.io.TempDir java.nio.file.Path dir) {
        var store = new com.zl.ai.gladosclaw.tools.TokenUsageStore(dir.toString());
        var usage = new com.zl.ai.gladosclaw.providers.LLMResponse.UsageInfo(1000000, 500000, 1500000);
        usage.setCachedTokens(400000);
        usage.setCacheUsage(new com.zl.ai.gladosclaw.providers.CacheUsage(
                com.zl.ai.gladosclaw.providers.CacheUsage.Status.HIT, 400000, 600000, null, null,
                java.util.List.of("usage.cached_tokens"),
                com.zl.ai.gladosclaw.providers.CacheUsage.SourceType.PROVIDER_USAGE, false));
        store.recordAttempt("p", "m", "RESPONSES", usage, "run", "one", "one#1");
        store.record("p", "m", 100000, 0);
        var config = Config.defaultConfig();
        config.getModels().getDefinitions().clear();
        var def = new ModelsConfig.ModelDefinition("p", "m", 1000);
        def.setInputCostPerMillion(2.5);
        def.setCachedInputCostPerMillion(0.5);
        def.setOutputCostPerMillion(8);
        config.getModels().getDefinitions().put("test", def);
        String today = java.time.LocalDate.now().toString();
        var response = new TokenStatsHandler(config, store, null).buildResponse(store.query(today, today), today, today);
        assertEquals(1100000, response.path("totalPromptTokens").asLong());
        assertEquals(1600000, response.path("totalTokens").asLong());
        var model = response.path("byModel").get(0);
        assertEquals(400000, model.path("cachedTokens").asLong());
        assertEquals(1, model.path("unknownCacheCalls").asLong());
        assertEquals(5.95, model.path("estimatedCost").asDouble(), 0.000001);
        assertEquals("cache_incomplete", model.path("costStatus").asText());
    }

    @Test void missingProviderUsageDoesNotBecomeAFreeCall(@org.junit.jupiter.api.io.TempDir java.nio.file.Path dir) {
        var store = new com.zl.ai.gladosclaw.tools.TokenUsageStore(dir.toString());
        store.recordAttempt("p", "m", "RESPONSES", null, "run", "one", "one#1");
        String today = java.time.LocalDate.now().toString();
        var config = Config.defaultConfig();
        config.getModels().getDefinitions().clear();
        config.getModels().getDefinitions().put("test", new ModelsConfig.ModelDefinition("p", "m", 1000));
        var response = new TokenStatsHandler(config, store, null).buildResponse(store.query(today, today), today, today);
        assertTrue(response.path("byModel").get(0).path("estimatedCost").isNull());
        assertTrue(response.path("byModel").get(0).path("cachedTokens").isNull());
        assertEquals("usage_incomplete", response.path("byModel").get(0).path("costStatus").asText());
        var row = response.path("cacheByRoute").get(0);
        assertEquals("UNKNOWN", row.path("lastCacheStatus").asText());
        assertTrue(row.path("cachedInputTokens").isNull());
        assertTrue(row.path("cacheCreationInputTokens").isNull());
        assertTrue(row.path("cacheHitRate").isNull());
        assertEquals(1, response.path("cacheByRequest").get(0).path("attempts").asInt());
    }

    @Test void callDetailsAreAvailableOnlyWhenRequested(@org.junit.jupiter.api.io.TempDir java.nio.file.Path dir) {
        var store = new com.zl.ai.gladosclaw.tools.TokenUsageStore(dir.toString());
        store.recordAttempt("p", "m", "RESPONSES", new com.zl.ai.gladosclaw.providers.LLMResponse.UsageInfo(12, 8, 20), "run", "logical", "physical", "subagent", "SubagentManager.execute");
        String today = java.time.LocalDate.now().toString();
        var config = Config.defaultConfig();
        var handler = new TokenStatsHandler(config, store, null);
        var stats = store.query(today, today);
        var summary = handler.buildResponse(stats, today, today);
        assertFalse(summary.has("callDetails"));
        var details = WebUtils.MAPPER.createObjectNode();
        handler.addCallDetails(details, stats);
        assertEquals(1, details.path("callDetails").size());
        assertEquals("m", details.path("callDetails").get(0).path("model").asText());
        assertEquals("subagent", details.path("callDetails").get(0).path("source").asText());
        assertEquals("SubagentManager.execute", details.path("callDetails").get(0).path("origin").asText());
        assertEquals("physical", details.path("callDetails").get(0).path("physicalAttemptId").asText());
    }
    @Test void estimatesCurrentPricesAndDetectsUnresolvableModels() {
        var config = Config.defaultConfig();
        config.getModels().getDefinitions().clear();
        var def = new ModelsConfig.ModelDefinition("provider", "model", 1000);
        def.setInputCostPerMillion(2.5);
        def.setOutputCostPerMillion(8);
        def.setCachedInputCostPerMillion(0.5);
        config.getModels().getDefinitions().put("first", def);
        var handler = new TokenStatsHandler(config, null, null);
        var node = WebUtils.MAPPER.createObjectNode();
        handler.addEstimatedCost(node, "provider", "model", new long[]{1000000, 500000, 1});
        assertEquals(6.5, node.get("estimatedCost").asDouble());
        assertEquals("cache_incomplete", node.get("costStatus").asText());
        handler.addEstimatedCost(node, "provider", "model", new long[]{1000000, 500000, 1, 400000, 0});
        assertEquals(5.7, node.get("estimatedCost").asDouble());
        assertEquals("estimated", node.get("costStatus").asText());
        def.setInputCostPerMillion(1);
        handler.addEstimatedCost(node, "provider", "model", new long[]{1000000, 500000, 1});
        assertEquals(5, node.get("estimatedCost").asDouble());
        var duplicate = new ModelsConfig.ModelDefinition("provider", "model", 1000);
        config.getModels().getDefinitions().put("second", duplicate);
        handler.addEstimatedCost(node, "provider", "model", new long[]{1, 1, 1});
        assertTrue(node.get("estimatedCost").isNull());
        assertEquals("ambiguous", node.get("costStatus").asText());
        handler.addEstimatedCost(node, "provider", "deleted", new long[]{1, 1, 1});
        assertTrue(node.get("estimatedCost").isNull());
        assertEquals("unconfigured", node.get("costStatus").asText());
    }
}
