package com.zl.ai.gladosclaw.web.handler;

import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;
import com.zl.ai.gladosclaw.tools.TokenUsageStore;
import com.zl.ai.gladosclaw.config.Config;
import com.zl.ai.gladosclaw.logger.GladosClawLogger;
import com.zl.ai.gladosclaw.web.SecurityMiddleware;
import com.zl.ai.gladosclaw.web.WebUtils;
import lombok.RequiredArgsConstructor;

import java.io.IOException;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.Map;
import java.util.Objects;
import java.math.BigDecimal;

/**
 * Token 消耗统计 API（/api/token-stats）。
 *
 * <p>支持按日期范围查询 token 消耗，返回总量、按模型分组、按日期分组三个维度的数据。</p>
 *
 * <p>请求示例：GET /api/token-stats?startDate=2026-02-17&endDate=2026-03-19</p>
 */
@RequiredArgsConstructor
public class TokenStatsHandler {

    private static final GladosClawLogger logger = GladosClawLogger.getLogger("web");
    private static final DateTimeFormatter DATE_FORMATTER = DateTimeFormatter.ofPattern("yyyy-MM-dd");

    private final Config config;
    private final TokenUsageStore tokenUsageStore;
    private final SecurityMiddleware security;

    /**
     * 处理 GET /api/token-stats 请求。
     * 查询参数：startDate（yyyy-MM-dd）、endDate（yyyy-MM-dd），均可选，默认最近 30 天。
     */
    public void handle(HttpExchange exchange) throws IOException {
        if (!security.preCheck(exchange)) return;
        String corsOrigin = config.getGateway().getCorsOrigin();

        if (!WebUtils.HTTP_METHOD_GET.equals(exchange.getRequestMethod())) {
            WebUtils.sendJson(exchange, 405, WebUtils.errorJson("Method not allowed"), corsOrigin);
            return;
        }

        try {
            String query = exchange.getRequestURI().getQuery();
            Map<String, String> params = parseQueryParams(query);

            String endDate = params.getOrDefault("endDate", LocalDate.now().format(DATE_FORMATTER));
            String startDate = params.getOrDefault("startDate",
                    LocalDate.now().minusDays(30).format(DATE_FORMATTER));
            boolean includeCalls = "1".equals(params.get("includeCalls")) || "true".equalsIgnoreCase(params.get("includeCalls"));

            TokenUsageStore.TokenStats stats = tokenUsageStore.query(startDate, endDate);

            ObjectNode result = buildResponse(stats, startDate, endDate);
            if (includeCalls) addCallDetails(result, stats);
            WebUtils.sendJson(exchange, 200, result, corsOrigin);

        } catch (Exception e) {
            logger.error("Token stats API error", Map.of("error", e.getMessage()));
            WebUtils.sendJson(exchange, 500, WebUtils.internalErrorJson(), corsOrigin);
        }
    }

    void addCallDetails(ObjectNode result, TokenUsageStore.TokenStats stats) {
        ArrayNode calls = result.putArray("callDetails");
        // 明细仅用于设置页展开查看，限制单次响应规模，优先保留最近调用。
        int start = Math.max(0, stats.calls.size() - 5000);
        for (int i = stats.calls.size() - 1; i >= start; i--) {
            TokenUsageStore.CallStats row = stats.calls.get(i);
            ObjectNode item = calls.addObject();
            item.put("timestamp", row.timestamp);
            item.put("type", row.type);
            item.put("provider", row.provider);
            item.put("model", row.model);
            item.put("source", row.source);
            if (row.origin != null && !row.origin.isBlank()) item.put("origin", row.origin);
            if (row.protocol != null && !row.protocol.isBlank()) item.put("protocol", row.protocol);
            item.put("promptTokens", row.promptTokens);
            item.put("completionTokens", row.completionTokens);
            item.put("totalTokens", (long) row.promptTokens + row.completionTokens);
            item.put("usageAvailable", row.usageAvailable);
            if (row.estimatedCost == null) item.putNull("estimatedCost"); else item.put("estimatedCost", row.estimatedCost);
            if (row.requestId != null && !row.requestId.isBlank()) item.put("requestId", row.requestId);
            if (row.logicalRequestId != null && !row.logicalRequestId.isBlank()) item.put("logicalRequestId", row.logicalRequestId);
            if (row.physicalAttemptId != null && !row.physicalAttemptId.isBlank()) item.put("physicalAttemptId", row.physicalAttemptId);
        }
        result.put("callDetailsTruncated", start > 0);
    }

    // ==================== 内部工具方法 ====================

    ObjectNode buildResponse(TokenUsageStore.TokenStats stats,
                                     String startDate, String endDate) {
        ObjectNode result = WebUtils.MAPPER.createObjectNode();
        result.put("startDate", startDate);
        result.put("endDate", endDate);
        result.put("totalPromptTokens", stats.totalPromptTokens);
        result.put("totalCompletionTokens", stats.totalCompletionTokens);
        result.put("totalTokens", stats.totalPromptTokens + stats.totalCompletionTokens);
        result.put("totalCalls", stats.totalCalls);

        // 按模型分组
        ArrayNode byModelArray = WebUtils.MAPPER.createArrayNode();
        for (Map.Entry<String, long[]> entry : stats.byModel.entrySet()) {
            String[] parts = entry.getKey().split("::", 2);
            long[] values = entry.getValue();
            ObjectNode modelNode = WebUtils.MAPPER.createObjectNode();
            modelNode.put("provider", parts.length > 0 ? parts[0] : "unknown");
            modelNode.put("model", parts.length > 1 ? parts[1] : "unknown");
            modelNode.put("promptTokens", values[0]);
            modelNode.put("completionTokens", values[1]);
            modelNode.put("totalTokens", values[0] + values[1]);
            modelNode.put("callCount", values[2]);
            long missingUsage = stats.missingUsageByModel.getOrDefault(entry.getKey(), 0L);
            if (values[2] > 0 && values[4] + missingUsage >= values[2]) modelNode.putNull("cachedTokens");
            else modelNode.put("cachedTokens", values[3]);
            modelNode.put("unknownCacheCalls", values[4]);
            modelNode.put("unknownUsageCalls", missingUsage);
            addEstimatedCost(modelNode, parts.length > 0 ? parts[0] : "unknown",
                    parts.length > 1 ? parts[1] : "unknown", values);
            if (missingUsage > 0 && !modelNode.path("estimatedCost").isNull()) {
                if (missingUsage >= values[2]) modelNode.putNull("estimatedCost");
                modelNode.put("costStatus", "usage_incomplete");
            }
            byModelArray.add(modelNode);
        }
        result.set("byModel", byModelArray);

        ArrayNode cacheArray = result.putArray("cacheByRoute");
        for (var row : stats.cache) {
            ObjectNode item = cacheArray.addObject();
            item.put("provider", row.provider);
            item.put("model", row.model);
            item.put("protocol", row.protocol);
            item.put("hitCalls", row.hitCalls);
            item.put("missCalls", row.missCalls);
            item.put("unknownCalls", row.unknownCalls);
            item.put("parseErrorCalls", row.parseErrorCalls);
            if (row.hitCalls + row.missCalls == 0) item.putNull("cachedInputTokens");
            else item.put("cachedInputTokens", row.cachedInputTokens);
            item.put("measuredInputTokens", row.measuredInputTokens);
            if (row.uncachedReportedCalls == 0) item.putNull("uncachedInputTokens");
            else item.put("uncachedInputTokens", row.uncachedInputTokens);
            if (row.creationReportedCalls == 0) item.putNull("cacheCreationInputTokens");
            else item.put("cacheCreationInputTokens", row.cacheCreationInputTokens);
            item.put("uncachedReportedCalls", row.uncachedReportedCalls);
            item.put("creationReportedCalls", row.creationReportedCalls);
            if (row.measuredInputTokens > 0) item.put("cacheHitRate", (double) row.measuredCachedInputTokens / row.measuredInputTokens);
            else item.putNull("cacheHitRate");
            item.put("lastCacheStatus", row.lastStatus);
            item.put("lastSourceType", row.lastSourceType);
            item.put("lastUsageParseError", row.lastParseError);
            if (row.lastCachedInputTokens == null) item.putNull("lastCachedInputTokens"); else item.put("lastCachedInputTokens", row.lastCachedInputTokens);
            if (row.lastUncachedInputTokens == null) item.putNull("lastUncachedInputTokens"); else item.put("lastUncachedInputTokens", row.lastUncachedInputTokens);
            if (row.lastCacheCreationInputTokens == null) item.putNull("lastCacheCreationInputTokens"); else item.put("lastCacheCreationInputTokens", row.lastCacheCreationInputTokens);
            item.put("lastObservedAt", java.time.Instant.ofEpochMilli(row.lastTimestamp).toString());
            var paths = item.putArray("lastRawFieldPaths");
            row.lastRawFieldPaths.forEach(paths::add);
        }

        result.set("cacheByRequest", WebUtils.MAPPER.valueToTree(stats.cacheRequests));

        ArrayNode capabilities = result.putArray("cacheCapabilities");
        for (String[] row : new String[][] {
                {"OpenAI Responses", "RESPONSES", "supported"},
                {"OpenAI 兼容 / DashScope / 火山方舟", "CHAT_COMPLETIONS", "supported"},
                {"DeepSeek", "CHAT_COMPLETIONS", "supported"},
                {"Anthropic Messages", "native", "parser_only"},
                {"Gemini Generate Content / SDK", "native", "parser_only"} }) {
            ObjectNode item = capabilities.addObject();
            item.put("provider", row[0]);
            item.put("protocol", row[1]);
            item.put("officialSupport", true);
            item.put("projectSupport", row[2]);
        }

        ArrayNode mediaArray = result.putArray("media");
        for (var row : stats.media) {
            ObjectNode item = mediaArray.addObject();
            item.put("type", row.type);
            item.put("provider", row.provider);
            item.put("model", row.model);
            item.put("callCount", row.callCount);
            item.put("unknownCostCalls", row.unknownCostCalls);
            item.put("estimatedCost", row.estimatedCost);
        }

        // 按日期分组（按日期升序排列）
        ArrayNode byDateArray = WebUtils.MAPPER.createArrayNode();
        stats.byDate.entrySet().stream()
                .sorted(Map.Entry.comparingByKey())
                .forEach(entry -> {
                    long[] values = entry.getValue();
                    ObjectNode dateNode = WebUtils.MAPPER.createObjectNode();
                    dateNode.put("date", entry.getKey());
                    dateNode.put("promptTokens", values[0]);
                    dateNode.put("completionTokens", values[1]);
                    dateNode.put("totalTokens", values[0] + values[1]);
                    dateNode.put("callCount", values[2]);
                    byDateArray.add(dateNode);
                });
        result.set("byDate", byDateArray);

        return result;
    }

    void addEstimatedCost(ObjectNode node, String provider, String model, long[] tokens) {
        com.zl.ai.gladosclaw.config.ModelsConfig.ModelDefinition match = null;
        for (var def : config.getModels().getDefinitions().values()) {
            if (!Objects.equals(provider, def.getProvider()) || !Objects.equals(model, def.getModel())) continue;
            if (match != null && (Double.compare(match.getInputCostPerMillion(), def.getInputCostPerMillion()) != 0
                    || Double.compare(match.getCachedInputCostPerMillion(), def.getCachedInputCostPerMillion()) != 0
                    || Double.compare(match.getOutputCostPerMillion(), def.getOutputCostPerMillion()) != 0)) {
                node.putNull("estimatedCost");
                node.put("costStatus", "ambiguous");
                return;
            }
            match = def;
        }
        if (match == null || !Double.isFinite(match.getInputCostPerMillion()) || !Double.isFinite(match.getOutputCostPerMillion())
                || !Double.isFinite(match.getCachedInputCostPerMillion()) || match.getCachedInputCostPerMillion() < 0
                || match.getInputCostPerMillion() < 0 || match.getOutputCostPerMillion() < 0) {
            node.putNull("estimatedCost");
            node.put("costStatus", "unconfigured");
            return;
        }
        long cachedTokens = tokens.length > 3 ? tokens[3] : 0;
        boolean incomplete = tokens.length <= 4 || tokens[4] > 0;
        BigDecimal cost = BigDecimal.valueOf(match.getInputCostPerMillion()).multiply(BigDecimal.valueOf(tokens[0] - cachedTokens))
                .add(BigDecimal.valueOf(match.getCachedInputCostPerMillion()).multiply(BigDecimal.valueOf(cachedTokens)))
                .add(BigDecimal.valueOf(match.getOutputCostPerMillion()).multiply(BigDecimal.valueOf(tokens[1])))
                .movePointLeft(6);
        node.put("estimatedCost", cost);
        node.put("costStatus", incomplete ? "cache_incomplete" : "estimated");
    }

    /**
     * 解析 URL 查询字符串为键值对 Map。
     */
    private Map<String, String> parseQueryParams(String query) {
        Map<String, String> params = new java.util.HashMap<>();
        if (query == null || query.isBlank()) {
            return params;
        }
        for (String pair : query.split("&")) {
            String[] kv = pair.split("=", 2);
            if (kv.length == 2) {
                params.put(kv[0], kv[1]);
            }
        }
        return params;
    }
}
