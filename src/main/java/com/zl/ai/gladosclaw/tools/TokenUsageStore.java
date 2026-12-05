package com.zl.ai.gladosclaw.tools;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.zl.ai.gladosclaw.logger.GladosClawLogger;
import com.zl.ai.gladosclaw.providers.CacheUsage;
import com.zl.ai.gladosclaw.providers.LLMResponse;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.concurrent.locks.ReentrantReadWriteLock;

/**
 * Token 消耗数据存储，负责将每次 LLM 调用的 token 使用情况持久化到 JSON 文件。
 *
 * <p>数据按月分片追加写，文件路径格式为：{workspace}/token-usage/YYYY-MM.jsonl。</p>
 * <p>线程安全，支持并发读写。</p>
 */
public class TokenUsageStore {

    private static final GladosClawLogger logger = GladosClawLogger.getLogger("agent.token");
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final DateTimeFormatter MONTH_FORMATTER = DateTimeFormatter.ofPattern("yyyy-MM");
    private static final DateTimeFormatter DATE_FORMATTER = DateTimeFormatter.ofPattern("yyyy-MM-dd");
    private static final String SUBDIR = "token-usage";

    private final Path storageDir;
    private final ReentrantReadWriteLock lock = new ReentrantReadWriteLock();
    private volatile QueryCache queryCache;

    public TokenUsageStore(String workspace) {
        this.storageDir = Paths.get(workspace, SUBDIR);
        ensureDirectoryExists();
    }

    /**
     * 记录一次 LLM 调用的 token 消耗。
     *
     * @param provider        提供商名称
     * @param model           模型名称
     * @param promptTokens    输入 token 数
     * @param completionTokens 输出 token 数
     */
    public void record(String provider, String model, int promptTokens, int completionTokens) {
        record(provider, model, promptTokens, completionTokens, null);
    }

    public void record(String provider, String model, int promptTokens, int completionTokens, Integer cachedTokens) {
        recordInternal(provider, model, promptTokens, completionTokens, cachedTokens, null, null, "unknown", null);
    }

    public void record(String provider, String model, String protocol, LLMResponse.UsageInfo usage) {
        record(provider, model, protocol, usage, "unknown", null);
    }

    public void record(String provider, String model, String protocol, LLMResponse.UsageInfo usage, String source) {
        record(provider, model, protocol, usage, source, null);
    }

    public void record(String provider, String model, String protocol, LLMResponse.UsageInfo usage,
                       String source, String origin) {
        if (usage == null) return;
        recordInternal(provider, model, usage.getPromptTokens(), usage.getCompletionTokens(),
                usage.getCachedTokens(), protocol, usage.getCacheUsage(), source, origin);
    }

    public void recordAttempt(String provider, String model, String protocol, LLMResponse.UsageInfo usage,
                              String requestId, String logicalRequestId, String physicalAttemptId) {
        recordAttempt(provider, model, protocol, usage, requestId, logicalRequestId, physicalAttemptId, "unknown", null);
    }

    public void recordAttempt(String provider, String model, String protocol, LLMResponse.UsageInfo usage,
                              String requestId, String logicalRequestId, String physicalAttemptId, String source) {
        recordAttempt(provider, model, protocol, usage, requestId, logicalRequestId, physicalAttemptId, source, null);
    }

    public void recordAttempt(String provider, String model, String protocol, LLMResponse.UsageInfo usage,
                              String requestId, String logicalRequestId, String physicalAttemptId,
                              String source, String origin) {
        int prompt = usage == null ? 0 : usage.getPromptTokens();
        int completion = usage == null ? 0 : usage.getCompletionTokens();
        CacheUsage cache = usage == null || usage.getCacheUsage() == null ? CacheUsage.unknown() : usage.getCacheUsage();
        ObjectNode entry = MAPPER.createObjectNode();
        entry.put("timestamp", Instant.now().toEpochMilli());
        entry.put("provider", provider == null ? "unknown" : provider);
        entry.put("model", model == null ? "unknown" : model);
        entry.put("protocol", protocol == null ? "unknown" : protocol);
        entry.put("source", normalizeSource(source));
        putOrigin(entry, origin);
        entry.put("promptTokens", prompt);
        entry.put("completionTokens", completion);
        entry.put("totalTokens", prompt + completion);
        entry.put("usageAvailable", usage != null && !Boolean.FALSE.equals(usage.getPromptTokensReported())
                && !Boolean.FALSE.equals(usage.getCompletionTokensReported()));
        if (usage != null && usage.getCachedTokens() != null) entry.put("cachedTokens", usage.getCachedTokens());
        entry.set("cacheUsage", MAPPER.valueToTree(cache));
        if (requestId != null) entry.put("requestId", requestId);
        if (logicalRequestId != null) entry.put("logicalRequestId", logicalRequestId);
        if (physicalAttemptId != null) entry.put("physicalAttemptId", physicalAttemptId);
        Path file = storageDir.resolve(LocalDate.now().format(MONTH_FORMATTER) + ".jsonl");
        lock.writeLock().lock();
        try {
            Files.writeString(file, MAPPER.writeValueAsString(entry) + System.lineSeparator(),
                    StandardOpenOption.CREATE, StandardOpenOption.WRITE, StandardOpenOption.APPEND);
            queryCache = null;
        } catch (IOException e) {
            logger.error("Failed to record LLM attempt", Map.of("error", e.toString()));
        } finally { lock.writeLock().unlock(); }
    }

    private void recordInternal(String provider, String model, int promptTokens, int completionTokens,
                                Integer cachedTokens, String protocol, CacheUsage cache, String source, String origin) {
        if (promptTokens <= 0 && completionTokens <= 0) {
            return;
        }

        long timestamp = Instant.now().toEpochMilli();
        String month = LocalDate.now().format(MONTH_FORMATTER);
        Path filePath = storageDir.resolve(month + ".jsonl");

        lock.writeLock().lock();
        try {
            ObjectNode entry = MAPPER.createObjectNode();
            entry.put("timestamp", timestamp);
            entry.put("provider", provider != null ? provider : "unknown");
            entry.put("model", model != null ? model : "unknown");
            entry.put("source", normalizeSource(source));
            putOrigin(entry, origin);
            entry.put("promptTokens", promptTokens);
            entry.put("completionTokens", completionTokens);
            if (cachedTokens != null && cachedTokens >= 0 && cachedTokens <= promptTokens) {
                entry.put("cachedTokens", cachedTokens);
            }
            entry.put("totalTokens", promptTokens + completionTokens);
            if (protocol != null) entry.put("protocol", protocol);
            if (cache != null) entry.set("cacheUsage", MAPPER.valueToTree(cache));
            Files.writeString(filePath, MAPPER.writeValueAsString(entry) + System.lineSeparator(),
                    StandardOpenOption.CREATE, StandardOpenOption.WRITE, StandardOpenOption.APPEND);
            queryCache = null;
        } catch (IOException e) {
            logger.error("Failed to record token usage", Map.of("error", e.getMessage()));
        } finally {
            lock.writeLock().unlock();
        }
    }

    /** 记录成功生成的媒体费用；未知价格保留为空，不视为免费。 */
    public void recordMedia(String type, String provider, String model, Double cost) {
        recordMedia(type, provider, model, cost, "media", null);
    }

    public void recordMedia(String type, String provider, String model, Double cost, String source) {
        recordMedia(type, provider, model, cost, source, null);
    }

    public void recordMedia(String type, String provider, String model, Double cost, String source, String origin) {
        if (!"image".equals(type) && !"video".equals(type)) return;
        ObjectNode entry = MAPPER.createObjectNode();
        entry.put("timestamp", Instant.now().toEpochMilli());
        entry.put("type", type);
        entry.put("provider", provider == null ? "unknown" : provider);
        entry.put("model", model == null ? "unknown" : model);
        entry.put("source", normalizeSource(source));
        putOrigin(entry, origin);
        if (cost != null && Double.isFinite(cost) && cost >= 0) entry.put("estimatedCost", cost);
        Path file = storageDir.resolve(LocalDate.now().format(MONTH_FORMATTER) + ".jsonl");
        lock.writeLock().lock();
        try {
            Files.writeString(file, MAPPER.writeValueAsString(entry) + System.lineSeparator(),
                    StandardOpenOption.CREATE, StandardOpenOption.WRITE, StandardOpenOption.APPEND);
            queryCache = null;
        } catch (IOException e) {
            logger.error("Failed to record media usage", Map.of("error", e.toString()));
        } finally { lock.writeLock().unlock(); }
    }

    /**
     * 查询指定日期范围内的 token 消耗统计。
     *
     * @param startDate 开始日期（含），格式 yyyy-MM-dd
     * @param endDate   结束日期（含），格式 yyyy-MM-dd
     * @return 统计结果，包含总量、按模型分组、按日期分组
     */
    public TokenStats query(String startDate, String endDate) {
        LocalDate start = LocalDate.parse(startDate, DATE_FORMATTER);
        LocalDate end = LocalDate.parse(endDate, DATE_FORMATTER);

        long startMs = start.atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli();
        long endMs = end.plusDays(1).atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli();

        // 收集需要读取的月份文件
        Set<String> months = new LinkedHashSet<>();
        LocalDate cursor = start.withDayOfMonth(1);
        while (!cursor.isAfter(end)) {
            months.add(cursor.format(MONTH_FORMATTER));
            cursor = cursor.plusMonths(1);
        }
        Map<String, Long> fileStamps = fileStamps(months);

        lock.readLock().lock();
        try {
            QueryCache cached = queryCache;
            if (cached != null && cached.matches(startDate, endDate, fileStamps)) return cached.stats;
        } finally {
            lock.readLock().unlock();
        }

        long totalPromptTokens = 0;
        long totalCompletionTokens = 0;
        long totalCalls = 0;

        // key: "provider::model"
        Map<String, long[]> byModel = new LinkedHashMap<>();
        Map<String, Long> missingUsageByModel = new LinkedHashMap<>();
        // key: "yyyy-MM-dd"
        Map<String, long[]> byDate = new LinkedHashMap<>();
        Map<String, MediaStats> media = new LinkedHashMap<>();
        Map<String, CacheStats> cacheStats = new LinkedHashMap<>();
        Map<String, CacheRequestStats> requests = new LinkedHashMap<>();
        List<CallStats> calls = new ArrayList<>();

        lock.readLock().lock();
        try {
            for (String month : months) {
                ArrayNode records = loadMonthRecords(month);
                for (var node : records) {
                    long ts = node.path("timestamp").asLong();
                    if (ts < startMs || ts >= endMs) {
                        continue;
                    }

                    String type = node.path("type").asText();
                    if ("image".equals(type) || "video".equals(type)) {
                        String provider = node.path("provider").asText("unknown");
                        String model = node.path("model").asText("unknown");
                        MediaStats row = media.computeIfAbsent(type + "::" + provider + "::" + model,
                                k -> new MediaStats(type, provider, model));
                        row.callCount++;
                        var cost = node.get("estimatedCost");
                        if (cost != null && cost.isNumber() && Double.isFinite(cost.doubleValue()) && cost.doubleValue() >= 0)
                            row.estimatedCost = row.estimatedCost.add(cost.decimalValue());
                        else row.unknownCostCalls++;
                    calls.add(CallStats.media(ts, type, provider, model,
                                node.path("source").asText("media"), node.path("origin").asText(""),
                                cost == null || !cost.isNumber() ? null : cost.doubleValue()));
                        continue;
                    }

                    int promptTokens = node.path("promptTokens").asInt();
                    int completionTokens = node.path("completionTokens").asInt();
                    String provider = node.path("provider").asText("unknown");
                    String model = node.path("model").asText("unknown");

                    String protocol = node.path("protocol").asText("unknown");
                    CacheStats cacheRow = cacheStats.computeIfAbsent(provider + "::" + model + "::" + protocol,
                            k -> new CacheStats(provider, model, protocol));
                    var cache = node.path("cacheUsage");
                    var cacheValue = node.get("cachedTokens");
                    String status = cache.path("cacheStatus").asText("");
                    if (!List.of("HIT", "MISS", "UNKNOWN").contains(status)) {
                        status = cacheValue != null && cacheValue.isIntegralNumber() && cacheValue.longValue() >= 0
                                && cacheValue.longValue() <= promptTokens ? (cacheValue.longValue() > 0 ? "HIT" : "MISS") : "UNKNOWN";
                    }
                    switch (status) {
                        case "HIT" -> cacheRow.hitCalls++;
                        case "MISS" -> cacheRow.missCalls++;
                        default -> cacheRow.unknownCalls++;
                    }
                    if (!"UNKNOWN".equals(status) && cacheValue != null && cacheValue.isIntegralNumber()
                            && cacheValue.longValue() >= 0 && (promptTokens <= 0 || cacheValue.longValue() <= promptTokens)) {
                        cacheRow.cachedInputTokens += cacheValue.longValue();
                        if (promptTokens > 0) {
                            cacheRow.measuredInputTokens += promptTokens;
                            cacheRow.measuredCachedInputTokens += cacheValue.longValue();
                        }
                    }
                    if (!"UNKNOWN".equals(status) && cache.path("uncachedInputTokens").isIntegralNumber()) {
                        cacheRow.uncachedInputTokens += cache.path("uncachedInputTokens").longValue();
                        cacheRow.uncachedReportedCalls++;
                    }
                    if (cache.path("cacheCreationInputTokens").isIntegralNumber()) {
                        cacheRow.cacheCreationInputTokens += cache.path("cacheCreationInputTokens").longValue();
                        cacheRow.creationReportedCalls++;
                    }
                    if (cache.path("usageParseError").asBoolean()) cacheRow.parseErrorCalls++;
                    String logicalId = node.path("logicalRequestId").asText("");
                    if (!logicalId.isBlank()) {
                        CacheRequestStats request = requests.computeIfAbsent(logicalId,
                                k -> new CacheRequestStats(logicalId, node.path("requestId").asText(""), provider, model, protocol));
                        request.attempts++;
                        if ("HIT".equals(status)) request.hitAttempts++;
                        else if ("MISS".equals(status)) request.missAttempts++;
                        else request.unknownAttempts++;
                    }
                    if (ts >= cacheRow.lastTimestamp) {
                        cacheRow.lastTimestamp = ts;
                        cacheRow.lastStatus = status;
                        cacheRow.lastSourceType = cache.path("sourceType").asText("NONE");
                        cacheRow.lastCachedInputTokens = cache.path("cachedInputTokens").isIntegralNumber() ? cache.path("cachedInputTokens").intValue() : null;
                        cacheRow.lastUncachedInputTokens = cache.path("uncachedInputTokens").isIntegralNumber() ? cache.path("uncachedInputTokens").intValue() : null;
                        cacheRow.lastCacheCreationInputTokens = cache.path("cacheCreationInputTokens").isIntegralNumber() ? cache.path("cacheCreationInputTokens").intValue() : null;
                        cacheRow.lastParseError = cache.path("usageParseError").asBoolean();
                        cacheRow.lastRawFieldPaths = cache.path("rawFieldPaths").isArray()
                                ? MAPPER.convertValue(cache.path("rawFieldPaths"), new com.fasterxml.jackson.core.type.TypeReference<List<String>>() {}) : List.of();
                    }

                    totalPromptTokens += promptTokens;
                    totalCompletionTokens += completionTokens;
                    totalCalls++;
                    calls.add(CallStats.llm(ts, provider, model, protocol, node.path("source").asText("unknown"), node.path("origin").asText(""), promptTokens, completionTokens,
                            node.path("usageAvailable").asBoolean(true), node.path("requestId").asText(""),
                            node.path("logicalRequestId").asText(""), node.path("physicalAttemptId").asText("")));

                    // 缓存命中属于输入 Token 的子集；缺失或异常数据不能当作零命中。
                    String modelKey = provider + "::" + model;
                    if (node.has("usageAvailable") && !node.path("usageAvailable").asBoolean())
                        missingUsageByModel.merge(modelKey, 1L, Long::sum);
                    byModel.computeIfAbsent(modelKey, k -> new long[5]);
                    byModel.get(modelKey)[0] += promptTokens;
                    byModel.get(modelKey)[1] += completionTokens;
                    byModel.get(modelKey)[2]++;
                    var cached = node.get("cachedTokens");
                    if (cached != null && cached.isIntegralNumber() && cached.canConvertToLong()
                            && cached.longValue() >= 0 && cached.longValue() <= promptTokens) {
                        byModel.get(modelKey)[3] += cached.longValue();
                    } else if (promptTokens > 0) {
                        byModel.get(modelKey)[4]++;
                    }

                    // 按日期聚合
                    String dateKey = LocalDate.ofInstant(
                            Instant.ofEpochMilli(ts), ZoneId.systemDefault()
                    ).format(DATE_FORMATTER);
                    byDate.computeIfAbsent(dateKey, k -> new long[3]);
                    byDate.get(dateKey)[0] += promptTokens;
                    byDate.get(dateKey)[1] += completionTokens;
                    byDate.get(dateKey)[2]++;
                }
            }
        } finally {
            lock.readLock().unlock();
        }

        TokenStats result = new TokenStats(totalPromptTokens, totalCompletionTokens, totalCalls, byModel, byDate);
        result.media = List.copyOf(media.values());
        result.cache = List.copyOf(cacheStats.values());
        result.cacheRequests = List.copyOf(requests.values());
        result.missingUsageByModel = Map.copyOf(missingUsageByModel);
        result.calls = List.copyOf(calls);
        queryCache = new QueryCache(startDate, endDate, fileStamps, result);
        return result;
    }

    // ==================== 内部工具方法 ====================

    private ArrayNode loadRecords(Path filePath) {
        if (!Files.exists(filePath)) {
            return MAPPER.createArrayNode();
        }
        try {
            return (ArrayNode) MAPPER.readTree(filePath.toFile());
        } catch (IOException e) {
            logger.warn("Failed to load token usage file, starting fresh", Map.of(
                    "file", filePath.toString(), "error", e.getMessage()));
            return MAPPER.createArrayNode();
        }
    }

    private Map<String, Long> fileStamps(Set<String> months) {
        Map<String, Long> stamps = new LinkedHashMap<>();
        for (String month : months) {
            Path jsonl = storageDir.resolve(month + ".jsonl");
            Path legacy = storageDir.resolve(month + ".json");
            Path file = Files.exists(jsonl) ? jsonl : legacy;
            try {
                stamps.put(month, Files.exists(file) ? Files.getLastModifiedTime(file).toMillis() : 0L);
            } catch (IOException e) {
                stamps.put(month, -1L);
            }
        }
        return stamps;
    }

    private static final class QueryCache {
        private final String startDate;
        private final String endDate;
        private final Map<String, Long> fileStamps;
        private final TokenStats stats;

        private QueryCache(String startDate, String endDate, Map<String, Long> fileStamps, TokenStats stats) {
            this.startDate = startDate;
            this.endDate = endDate;
            this.fileStamps = Map.copyOf(fileStamps);
            this.stats = stats;
        }

        private boolean matches(String startDate, String endDate, Map<String, Long> currentStamps) {
            return this.startDate.equals(startDate) && this.endDate.equals(endDate)
                    && this.fileStamps.equals(currentStamps);
        }
    }

    /** Reads append-only JSONL first and falls back to the legacy JSON array. */
    private ArrayNode loadMonthRecords(String month) {
        Path jsonl = storageDir.resolve(month + ".jsonl");
        if (!Files.exists(jsonl)) return loadRecords(storageDir.resolve(month + ".json"));
        ArrayNode records = MAPPER.createArrayNode();
        try (var lines = Files.lines(jsonl)) {
            lines.filter(line -> !line.isBlank()).forEach(line -> {
                try { records.add(MAPPER.readTree(line)); }
                catch (IOException e) { logger.warn("Skipping invalid token usage record", Map.of("month", month)); }
            });
        } catch (IOException e) {
            logger.warn("Failed to load token usage file", Map.of("month", month, "error", e.getMessage()));
        }
        return records;
    }

    private void ensureDirectoryExists() {
        File dir = storageDir.toFile();
        if (!dir.exists() && !dir.mkdirs()) {
            logger.error("Failed to create token usage directory", Map.of("path", storageDir.toString()));
        }
    }

    // ==================== 统计结果数据类 ====================

    /**
     * Token 消耗统计结果。
     */
    public static class TokenStats {
        public List<MediaStats> media = List.of();
        public List<CacheStats> cache = List.of();
        public List<CacheRequestStats> cacheRequests = List.of();
        public Map<String, Long> missingUsageByModel = Map.of();
        public List<CallStats> calls = List.of();
        public final long totalPromptTokens;
        public final long totalCompletionTokens;
        public final long totalCalls;
        /** key: "provider::model", value: [promptTokens, completionTokens, callCount, cachedTokens, unknownCacheCalls] */
        public final Map<String, long[]> byModel;
        /** key: "yyyy-MM-dd", value: [promptTokens, completionTokens, callCount] */
        public final Map<String, long[]> byDate;

        public TokenStats(long totalPromptTokens, long totalCompletionTokens, long totalCalls,
                          Map<String, long[]> byModel, Map<String, long[]> byDate) {
            this.totalPromptTokens = totalPromptTokens;
            this.totalCompletionTokens = totalCompletionTokens;
            this.totalCalls = totalCalls;
            this.byModel = byModel;
            this.byDate = byDate;
        }
    }

    /** 单次模型或媒体调用明细，默认仅在设置页按需展示。 */
    public static class CallStats {
        public final long timestamp;
        public final String type, provider, model, protocol, source, origin;
        public final int promptTokens, completionTokens;
        public final boolean usageAvailable;
        public final String requestId, logicalRequestId, physicalAttemptId;
        public final Double estimatedCost;

        private CallStats(long timestamp, String type, String provider, String model, String protocol,
                          String source, String origin, int promptTokens, int completionTokens, boolean usageAvailable,
                          String requestId, String logicalRequestId, String physicalAttemptId, Double estimatedCost) {
            this.timestamp = timestamp; this.type = type; this.provider = provider; this.model = model;
            this.protocol = protocol; this.source = normalizeSource(source); this.origin = normalizeOrigin(origin); this.promptTokens = promptTokens; this.completionTokens = completionTokens;
            this.usageAvailable = usageAvailable; this.requestId = requestId; this.logicalRequestId = logicalRequestId;
            this.physicalAttemptId = physicalAttemptId; this.estimatedCost = estimatedCost;
        }

        static CallStats llm(long timestamp, String provider, String model, String protocol, String source, String origin,
                             int promptTokens, int completionTokens, boolean usageAvailable,
                             String requestId, String logicalRequestId, String physicalAttemptId) {
            return new CallStats(timestamp, "llm", provider, model, protocol, source, origin, promptTokens, completionTokens,
                    usageAvailable, requestId, logicalRequestId, physicalAttemptId, null);
        }

        static CallStats media(long timestamp, String type, String provider, String model, String source, String origin, Double cost) {
            return new CallStats(timestamp, type, provider, model, "", source, origin, 0, 0, true, "", "", "", cost);
        }
    }

    private static String normalizeSource(String source) {
        String value = source == null ? "" : source.trim().toLowerCase(Locale.ROOT);
        return value.isBlank() ? "unknown" : value;
    }

    private static String normalizeOrigin(String origin) {
        return origin == null ? "" : origin.trim();
    }

    private static void putOrigin(ObjectNode entry, String origin) {
        String value = normalizeOrigin(origin);
        if (!value.isBlank()) entry.put("origin", value);
    }

    public static class MediaStats {
        public final String type, provider, model;
        public long callCount, unknownCostCalls;
        public java.math.BigDecimal estimatedCost = java.math.BigDecimal.ZERO;
        MediaStats(String type, String provider, String model) {
            this.type = type; this.provider = provider; this.model = model;
        }
    }

    public static class CacheStats {
        public final String provider, model, protocol;
        public long hitCalls, missCalls, unknownCalls, parseErrorCalls;
        public long cachedInputTokens, measuredInputTokens, measuredCachedInputTokens, uncachedInputTokens, cacheCreationInputTokens;
        public long uncachedReportedCalls, creationReportedCalls;
        public long lastTimestamp;
        public String lastStatus = "UNKNOWN", lastSourceType = "NONE";
        public Integer lastCachedInputTokens, lastUncachedInputTokens, lastCacheCreationInputTokens;
        public boolean lastParseError;
        public List<String> lastRawFieldPaths = List.of();
        CacheStats(String provider, String model, String protocol) {
            this.provider = provider; this.model = model; this.protocol = protocol;
        }
    }

    public static class CacheRequestStats {
        public final String logicalRequestId, requestId, provider, model, protocol;
        public long attempts, hitAttempts, missAttempts, unknownAttempts;
        CacheRequestStats(String logicalRequestId, String requestId, String provider, String model, String protocol) {
            this.logicalRequestId = logicalRequestId; this.requestId = requestId;
            this.provider = provider; this.model = model; this.protocol = protocol;
        }
    }
}
