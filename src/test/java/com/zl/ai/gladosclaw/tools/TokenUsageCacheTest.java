package com.zl.ai.gladosclaw.tools;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.LocalDate;

import static org.junit.jupiter.api.Assertions.*;

class TokenUsageCacheTest {
    @TempDir Path workspace;

    @Test void mediaCostsPersistAndRemainSeparateFromTokens() {
        var store = new TokenUsageStore(workspace.toString());
        String today = LocalDate.now().toString();
        store.query(today, today);
        store.recordMedia("image", "p", "img", 0.25);
        store.recordMedia("image", "p", "img", null);
        store.recordMedia("video", "p", "vid", 1.5);
        var stats = new TokenUsageStore(workspace.toString()).query(today, today);
        assertEquals(0, stats.totalCalls);
        assertEquals(2, stats.media.size());
        var image = stats.media.stream().filter(row -> row.type.equals("image")).findFirst().orElseThrow();
        assertEquals(2, image.callCount);
        assertEquals(1, image.unknownCostCalls);
        assertEquals(0, image.estimatedCost.compareTo(new java.math.BigDecimal("0.25")));
        assertEquals(2, store.query(today, today).media.size());
    }

    @Test void persistsKnownCacheAndMarksLegacyAndInvalidCountsUnknown() {
        var store = new TokenUsageStore(workspace.toString());
        store.record("p", "m", 100, 10, 80);
        store.record("p", "m", 50, 5, 0);
        store.record("p", "m", 30, 3);
        store.record("p", "m", 20, 2, 21);
        String today = LocalDate.now().toString();
        assertArrayEquals(new long[]{200, 20, 4, 80, 2}, store.query(today, today).byModel.get("p::m"));
        var reloaded = new TokenUsageStore(workspace.toString());
        assertArrayEquals(new long[]{200, 20, 4, 80, 2}, reloaded.query(today, today).byModel.get("p::m"));
    }

    @Test void routeAndProtocolStatsDoNotMix() {
        var store = new TokenUsageStore(workspace.toString());
        var usage = new com.zl.ai.gladosclaw.providers.LLMResponse.UsageInfo(100, 5, 105);
        usage.setCachedTokens(80);
        usage.setCacheUsage(new com.zl.ai.gladosclaw.providers.CacheUsage(
                com.zl.ai.gladosclaw.providers.CacheUsage.Status.HIT, 80, 20, 10, null,
                java.util.List.of("usage.prompt_cache_hit_tokens"),
                com.zl.ai.gladosclaw.providers.CacheUsage.SourceType.PROVIDER_USAGE, false));
        store.recordAttempt("p", "m", "RESPONSES", usage, "run", "one", "one#1");
        store.recordAttempt("p", "m", "CHAT_COMPLETIONS", null, "run", "two", "two#1");
        store.recordAttempt("other", "m", "RESPONSES", usage, "run", "three", "three#1");
        String today = LocalDate.now().toString();
        var stats = store.query(today, today);
        assertEquals(3, stats.cache.size());
        assertEquals(2, stats.cache.stream().mapToLong(row -> row.hitCalls).sum());
        assertEquals(1, stats.cache.stream().mapToLong(row -> row.unknownCalls).sum());
        assertEquals(1, stats.missingUsageByModel.get("p::m"));
        assertEquals(3, stats.cacheRequests.size());
    }
}
