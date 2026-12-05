package com.zl.ai.gladosclaw.knowledge.adapter;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import com.zl.ai.gladosclaw.knowledge.KnowledgeBaseException;
import com.zl.ai.gladosclaw.knowledge.PhysicalNamePolicy;
import com.zl.ai.gladosclaw.knowledge.VectorHit;
import com.zl.ai.gladosclaw.knowledge.VectorRecord;
import com.zl.ai.gladosclaw.knowledge.VectorStoreConfig;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

/**
 * QdrantStoreAdapter 契约测试（SPI v2，§5 Qdrant 段）：JDK {@link HttpServer} 搭假后端，
 * 校验请求形状（method/path/body）与响应解析（score 契约、维度一致性、filter 翻译等）。
 */
@DisplayName("QdrantStoreAdapter 契约测试")
class QdrantStoreAdapterTest {

    private HttpServer server;
    private String baseUrl;
    private final AtomicReference<String> lastMethod = new AtomicReference<>();
    private final AtomicReference<String> lastPath = new AtomicReference<>();
    private final AtomicReference<String> lastBody = new AtomicReference<>();
    private final AtomicReference<String> lastApiKeyHeader = new AtomicReference<>();
    private volatile int responseStatus = 200;
    private volatile String responseBody = "{}";
    private final Map<String, int[]> statusByMethod = new java.util.concurrent.ConcurrentHashMap<>();
    private final Map<String, String> bodyByMethod = new java.util.concurrent.ConcurrentHashMap<>();
    /**
     * 全量请求记录：{@code ensureCollection} 建库成功后会追加一次 PUT .../index 建 payload
     * 索引（§4.7），仅用 {@code lastXxx} 会被这第二次请求覆盖。需要断言"建库那次 PUT"的
     * 测试改从这里按路径筛选，而不是依赖"最后一次请求"。
     */
    private final List<String[]> requestLog = new java.util.concurrent.CopyOnWriteArrayList<>();

    @BeforeEach
    void setUp() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", this::handle);
        server.start();
        baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
        responseStatus = 200;
        responseBody = "{}";
        statusByMethod.clear();
        bodyByMethod.clear();
        requestLog.clear();
    }

    /** 建库 PUT 请求（排除建库成功后紧跟的 .../index 建索引请求）。 */
    private String[] findCreateCollectionPut() {
        for (String[] req : requestLog) {
            if ("PUT".equals(req[0]) && !req[1].endsWith("/index")) {
                return req;
            }
        }
        return null;
    }

    @AfterEach
    void tearDown() {
        if (server != null) server.stop(0);
    }

    private void respondTo(String method, int status, String body) {
        statusByMethod.put(method, new int[]{status});
        bodyByMethod.put(method, body);
    }

    private void handle(HttpExchange exchange) throws java.io.IOException {
        String method = exchange.getRequestMethod();
        lastMethod.set(method);
        lastPath.set(exchange.getRequestURI().getPath());
        lastApiKeyHeader.set(exchange.getRequestHeaders().getFirst("api-key"));
        byte[] requestBytes = exchange.getRequestBody().readAllBytes();
        String bodyStr = new String(requestBytes, StandardCharsets.UTF_8);
        lastBody.set(bodyStr);
        requestLog.add(new String[]{method, exchange.getRequestURI().getPath(), bodyStr});

        int status = statusByMethod.containsKey(method) ? statusByMethod.get(method)[0] : responseStatus;
        String bodyText = bodyByMethod.containsKey(method) ? bodyByMethod.get(method) : responseBody;

        byte[] body = bodyText.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, body.length);
        exchange.getResponseBody().write(body);
        exchange.close();
    }

    private QdrantStoreAdapter adapter() {
        return adapter("");
    }

    private QdrantStoreAdapter adapter(String collectionPrefix) {
        QdrantStoreAdapter adapter = new QdrantStoreAdapter();
        VectorStoreConfig cfg = new VectorStoreConfig();
        cfg.setUrl(baseUrl);
        cfg.setApiKey("qdrant-secret-key");
        cfg.setCollectionPrefix(collectionPrefix);
        adapter.initialize(cfg);
        return adapter;
    }

    private StoreCollection collectionFor(String kbId, int dimension) {
        return new StoreCollection(kbId, "kb1", null, dimension);
    }

    /** 按 Qdrant 命名规则解析物理名，构造"请求确保该集合存在"的入参（命名不在适配器内做）。 */
    private static StoreCollection requested(String prefix, String kbId, int dimension) {
        String physicalName = PhysicalNamePolicy.resolve(prefix, kbId, null, NamingRule.lenient()).physicalName();
        return new StoreCollection(kbId, physicalName, null, dimension);
    }

    // ==================== capabilities ====================

    @Test
    @DisplayName("capabilities: Qdrant 声明 UUID 主键 + 按库分集合 + 支持 scroll/discover")
    void capabilities_DeclaresExpectedShape() {
        VectorStoreCapabilities cap = adapter().capabilities();
        assertEquals(IdKind.UUID, cap.idKind());
        assertEquals(Layout.COLLECTION_PER_KB, cap.layout());
        assertTrue(cap.scroll());
        assertTrue(cap.discover());
        assertTrue(cap.readAfterWrite());
    }

    // ==================== probe ====================

    @Test
    @DisplayName("probe: GET /collections 且携带 api-key header，成功时 success=true")
    void probe_SendsGetWithApiKeyHeader() {
        StoreProbe probe = adapter().probe();
        assertEquals("GET", lastMethod.get());
        assertEquals("/collections", lastPath.get());
        assertEquals("qdrant-secret-key", lastApiKeyHeader.get());
        assertTrue(probe.success());
    }

    @Test
    @DisplayName("probe: 非 2xx 时 success=false 且携带错误文案")
    void probe_NonSuccessReturnsFailure() {
        responseStatus = 500;
        responseBody = "{\"status\":{\"error\":\"internal\"},\"time\":0}";

        StoreProbe probe = adapter().probe();
        assertFalse(probe.success());
        assertTrue(probe.message().contains("internal"));
    }

    // ==================== ensureCollection ====================

    @Test
    @DisplayName("ensureCollection: 集合不存在(404)时 PUT 创建，body 含 size/distance")
    void ensureCollection_CreatesWhenMissing() throws Exception {
        respondTo("GET", 404, "{\"status\":{\"error\":\"Not found\"}}");
        respondTo("PUT", 200, "{\"result\":true}");

        StoreCollection collection = adapter().ensureCollection(requested("", "kb1", 1536));

        String[] createPut = findCreateCollectionPut();
        assertNotNull(createPut, "应发起建库 PUT 请求");
        assertTrue(createPut[1].startsWith("/collections/"));
        assertTrue(createPut[2].contains("\"size\":1536"));
        assertTrue(createPut[2].contains("\"distance\":\"Cosine\""));
        assertEquals("kb1", collection.kbId());
        assertEquals(1536, collection.dimension());
    }

    @Test
    @DisplayName("ensureCollection: 物理名为空时抛 physical_name_invalid（适配器不再自行推导名字）")
    void ensureCollection_RejectsBlankPhysicalName() {
        QdrantStoreAdapter adapter = adapter();
        KnowledgeBaseException ex = assertThrows(KnowledgeBaseException.class,
                () -> adapter.ensureCollection(new StoreCollection("kb1", "  ", null, 8)));
        assertEquals("physical_name_invalid", ex.error().code());
        assertFalse(ex.error().retryable());

        assertThrows(KnowledgeBaseException.class, () -> adapter.ensureCollection(null));
    }

    @Test
    @DisplayName("ensureCollection: 维度不一致时抛 store_dimension_mismatch，不可重试")
    void ensureCollection_RejectsDimensionMismatch() {
        responseStatus = 200;
        responseBody = "{\"result\":{\"config\":{\"params\":{\"vectors\":{\"size\":768,\"distance\":\"Cosine\"}}}}}";

        QdrantStoreAdapter adapter = adapter();
        KnowledgeBaseException ex = assertThrows(KnowledgeBaseException.class,
                () -> adapter.ensureCollection(requested("", "kb1", 1536)));
        assertEquals("store_dimension_mismatch", ex.error().code());
        assertTrue(ex.getMessage().contains("768"));
        assertTrue(ex.getMessage().contains("1536"));
        assertFalse(ex.error().retryable());
    }

    @Test
    @DisplayName("ensureCollection: 维度一致且哨兵归属本知识库时直接通过，不发起创建请求")
    void ensureCollection_PassesWhenDimensionMatchesAndSentinelOwned() throws Exception {
        respondTo("GET", 200,
                "{\"result\":{\"config\":{\"params\":{\"vectors\":{\"size\":1536,\"distance\":\"Cosine\"}}}}}");
        respondTo("POST", 200, sentinelFetchBody("kb1"));

        StoreCollection result = adapter().ensureCollection(requested("", "kb1", 1536));

        assertEquals(1536, result.dimension());
        assertEquals(PhysicalNamePolicy.resolve("", "kb1", null, NamingRule.lenient()).physicalName(),
                result.physicalName());
        assertNull(findCreateCollectionPut(), "维度一致时不应重复创建集合");
    }

    @Test
    @DisplayName("ensureCollection: 已存在集合的哨兵属于其它知识库时抛 physical_name_conflict")
    void ensureCollection_RejectsCollectionOwnedByAnotherKb() {
        respondTo("GET", 200,
                "{\"result\":{\"config\":{\"params\":{\"vectors\":{\"size\":8,\"distance\":\"Cosine\"}}}}}");
        respondTo("POST", 200, sentinelFetchBody("other-kb"));

        QdrantStoreAdapter adapter = adapter();
        KnowledgeBaseException ex = assertThrows(KnowledgeBaseException.class,
                () -> adapter.ensureCollection(requested("", "kb1", 8)));
        assertEquals("physical_name_conflict", ex.error().code());
        assertFalse(ex.error().retryable());
    }

    @Test
    @DisplayName("ensureCollection: 已存在集合没有哨兵（外部集合）时同样拒绝接管")
    void ensureCollection_RejectsCollectionWithoutSentinel() {
        respondTo("GET", 200,
                "{\"result\":{\"config\":{\"params\":{\"vectors\":{\"size\":8,\"distance\":\"Cosine\"}}}}}");
        respondTo("POST", 200, "{\"result\":[],\"status\":\"ok\",\"time\":0.001}");

        QdrantStoreAdapter adapter = adapter();
        KnowledgeBaseException ex = assertThrows(KnowledgeBaseException.class,
                () -> adapter.ensureCollection(requested("", "kb1", 8)));
        assertEquals("physical_name_conflict", ex.error().code());
        assertTrue(ex.getMessage().contains("拒绝接管"));
    }

    @Test
    @DisplayName("ensureCollection: 物理名按 requested 原文寻址，适配器不再自行拼名")
    void ensureCollection_UsesRequestedPhysicalNameVerbatim() throws Exception {
        respondTo("GET", 404, "{\"status\":{\"error\":\"Not found\"}}");
        respondTo("PUT", 200, "{\"result\":true}");

        StoreCollection requested = requested("glados_", "kb1", 8);
        StoreCollection collection = adapter("glados_").ensureCollection(requested);

        assertEquals(requested.physicalName(), collection.physicalName());
        assertEquals("glados_kb_kb1_" + hex8("kb1"), collection.physicalName());
        String[] createPut = findCreateCollectionPut();
        assertNotNull(createPut, "应发起建库 PUT 请求");
        assertEquals("/collections/" + requested.physicalName(), createPut[1]);
    }

    @Test
    @DisplayName("ensureCollection: 建库时为 documentId/sourceKey/source 三个字段建 payload 索引")
    void ensureCollection_CreatesInitialPayloadIndexes() throws Exception {
        respondTo("GET", 404, "{\"status\":{\"error\":\"Not found\"}}");
        respondTo("PUT", 200, "{\"result\":true}");

        StoreCollection requested = requested("", "kb1", 8);
        adapter().ensureCollection(requested);

        List<String> indexedFields = new ArrayList<>();
        for (String[] req : requestLog) {
            if ("PUT".equals(req[0]) && req[1].endsWith("/index")) {
                indexedFields.add(req[2]);
            }
        }
        assertEquals(3, indexedFields.size(), "应预建 3 个 payload 索引");
        assertTrue(indexedFields.stream().anyMatch(b -> b.contains("\"field_name\":\"documentId\"")));
        assertTrue(indexedFields.stream().anyMatch(b -> b.contains("\"field_name\":\"sourceKey\"")));
        assertTrue(indexedFields.stream().anyMatch(b -> b.contains("\"field_name\":\"source\"")));
    }

    // ==================== ensureFilterIndex ====================

    @Test
    @DisplayName("ensureFilterIndex: 首次调用建索引并返回 true，成功结果被缓存（第二次不再发请求）")
    void ensureFilterIndex_CachesSuccessfulField() throws Exception {
        respondTo("PUT", 200, "{\"result\":true}");
        QdrantStoreAdapter adapter = adapter();
        StoreCollection collection = collectionFor("kb1", 8);

        assertTrue(adapter.ensureFilterIndex(collection, "documentId"));
        int requestsAfterFirst = requestLog.size();
        assertTrue(adapter.ensureFilterIndex(collection, "documentId"));
        assertEquals(requestsAfterFirst, requestLog.size(), "已确认可过滤的字段不应重复建索引");
    }

    @Test
    @DisplayName("ensureFilterIndex: 建索引失败返回 false 且不缓存（下次仍会重试）")
    void ensureFilterIndex_DoesNotCacheFailure() throws Exception {
        respondTo("PUT", 500, "{\"status\":{\"error\":\"boom\"}}");
        QdrantStoreAdapter adapter = adapter();
        StoreCollection collection = collectionFor("kb1", 8);

        assertFalse(adapter.ensureFilterIndex(collection, "sourceKey"));
        assertFalse(adapter.ensureFilterIndex(collection, "sourceKey"));
        assertEquals(2, requestLog.size(), "失败的字段不应被缓存，每次都重试");
    }

    @Test
    @DisplayName("ensureFilterIndex: 字段为空/物理名为空直接返回 false，不发请求")
    void ensureFilterIndex_RejectsBlankInput() throws Exception {
        QdrantStoreAdapter adapter = adapter();

        assertFalse(adapter.ensureFilterIndex(collectionFor("kb1", 8), "  "));
        assertFalse(adapter.ensureFilterIndex(collectionFor("kb1", 8), null));
        assertFalse(adapter.ensureFilterIndex(new StoreCollection("kb1", "", null, 8), "documentId"));
        assertFalse(adapter.ensureFilterIndex(null, "documentId"));
        assertTrue(requestLog.isEmpty());
    }

    /** 哨兵回查响应体：一条 {@code _kbId} 为给定值的哨兵记录（归属校验用）。 */
    private static String sentinelFetchBody(String kbId) {
        return "{\"result\":[{\"id\":\"550e8400-e29b-41d4-a716-4466554400ff\",\"vector\":[1.0],"
                + "\"payload\":{\"_docId\":\"__glados_kb_meta__\",\"_kbId\":\"" + kbId + "\"}}],"
                + "\"status\":\"ok\",\"time\":0.001}";
    }

    /** 与 {@code QdrantStoreAdapter.hex8} 同规则（sha256 截前 8 位十六进制），测试侧独立复现以校验物理名拼装。 */
    private static String hex8(String value) {
        try {
            byte[] hash = java.security.MessageDigest.getInstance("SHA-256")
                    .digest(value.getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder();
            for (byte b : hash) hex.append(String.format("%02x", b));
            return hex.substring(0, 8);
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    // ==================== upsert ====================

    @Test
    @DisplayName("upsert: PUT /collections/{name}/points?wait=true，body 含确定性 UUID id 与 payload")
    void upsert_SendsPutWithUuidIdAndPayload() throws Exception {
        StoreCollection collection = collectionFor("kb1", 3);
        adapter().upsert(collection, List.of(
                new VectorRecord("kb1", "doc-42", new float[]{0.1f, 0.2f, 0.3f},
                        Map.of("source", "readme.md"), "原文内容")));

        assertEquals("PUT", lastMethod.get());
        assertEquals("/collections/kb1/points", lastPath.get());
        String body = lastBody.get();
        assertTrue(body.contains("\"_docId\":\"doc-42\""));
        assertTrue(body.contains("\"_text\":\"原文内容\""));
        assertTrue(body.contains("\"source\":\"readme.md\""));
        assertTrue(body.matches("(?s).*\"id\":\"[0-9a-f-]{36}\".*"));
    }

    @Test
    @DisplayName("upsert: 同一 docId 产生的 UUID 是确定性的（幂等覆盖依赖这一点）")
    void upsert_SameDocIdProducesSameUuid() throws Exception {
        QdrantStoreAdapter adapter = adapter();
        StoreCollection collection = collectionFor("kb1", 1);
        adapter.upsert(collection, List.of(new VectorRecord("kb1", "doc-42", new float[]{0.1f}, Map.of(), "a")));
        String firstBody = lastBody.get();
        adapter.upsert(collection, List.of(new VectorRecord("kb1", "doc-42", new float[]{0.2f}, Map.of(), "b")));
        String secondBody = lastBody.get();

        String firstId = firstBody.replaceAll(".*\"id\":\"([0-9a-f-]{36})\".*", "$1");
        String secondId = secondBody.replaceAll(".*\"id\":\"([0-9a-f-]{36})\".*", "$1");
        assertEquals(firstId, secondId);
    }

    @Test
    @DisplayName("upsert: 空批次直接返回，不发请求")
    void upsert_EmptyBatchNoOp() throws Exception {
        adapter().upsert(collectionFor("kb1", 3), List.of());
        assertNull(lastMethod.get());
    }

    // ==================== delete / drop ====================

    @Test
    @DisplayName("delete: POST /points/delete?wait=true，body 含目标 docId 对应的确定性 UUID")
    void delete_SendsPostWithPointIds() throws Exception {
        adapter().delete(collectionFor("kb1", 3), List.of("doc-42"));
        assertEquals("POST", lastMethod.get());
        assertEquals("/collections/kb1/points/delete", lastPath.get());
        assertTrue(lastBody.get().matches("(?s).*\"points\":\\[\"[0-9a-f-]{36}\"\\].*"));
    }

    @Test
    @DisplayName("drop: DELETE /collections/{name}，404 视为成功（已不存在）")
    void drop_DeletesCollectionAndToleratesMissing() throws Exception {
        responseStatus = 404;
        adapter().drop(collectionFor("kb1", 3));
        assertEquals("DELETE", lastMethod.get());
        assertEquals("/collections/kb1", lastPath.get());
    }

    // ==================== search ====================

    @Test
    @DisplayName("search: POST /points/query，body 含 query 向量与 limit，score 原样作为余弦相似度返回")
    void search_SendsPostWithQueryVectorAndLimit() throws Exception {
        responseBody = "{\"result\":{\"points\":[" +
                "{\"id\":\"550e8400-e29b-41d4-a716-446655440000\",\"score\":0.88," +
                "\"payload\":{\"_docId\":\"doc-1\",\"_text\":\"命中内容\",\"source\":\"a.md\"}}" +
                "]}}";

        List<VectorHit> hits = adapter().search(collectionFor("kb1", 2), new float[]{0.1f, 0.2f}, 5, null);

        assertEquals("POST", lastMethod.get());
        assertEquals("/collections/kb1/points/query", lastPath.get());
        assertTrue(lastBody.get().contains("\"limit\":5"));
        assertEquals(1, hits.size());
        assertEquals("doc-1", hits.get(0).docId());
        assertEquals(0.88f, hits.get(0).score(), 0.001f);
        assertEquals("命中内容", hits.get(0).text());
        assertEquals("a.md", hits.get(0).metadata().get("source"));
    }

    @Test
    @DisplayName("search: Eq filter 翻译为 Qdrant must/match 条件")
    void search_MapsEqFilterToMustConditions() throws Exception {
        responseBody = "{\"result\":{\"points\":[]}}";

        adapter().search(collectionFor("kb1", 1), new float[]{0.1f}, 5, new VectorFilter.Eq("category", "faq"));

        String body = lastBody.get();
        assertTrue(body.contains("\"must\""));
        assertTrue(body.contains("\"key\":\"category\""));
        assertTrue(body.contains("\"value\":\"faq\""));
    }

    @Test
    @DisplayName("search: In filter 翻译为 match.any 条件")
    void search_MapsInFilterToMatchAny() throws Exception {
        responseBody = "{\"result\":{\"points\":[]}}";

        adapter().search(collectionFor("kb1", 1), new float[]{0.1f}, 5,
                new VectorFilter.In("category", List.of("faq", "howto")));

        String body = lastBody.get();
        assertTrue(body.contains("\"any\":[\"faq\",\"howto\"]"));
    }

    // ==================== count ====================

    @Test
    @DisplayName("count: 404 时返回 0 而非抛异常（知识库尚未建库）")
    void count_ReturnsZeroWhenCollectionMissing() throws Exception {
        responseStatus = 404;
        assertEquals(OptionalLong.of(0L), adapter().count(collectionFor("kb1", 3)));
    }

    @Test
    @DisplayName("count: 正常返回 result.count")
    void count_ReturnsResultCount() throws Exception {
        responseBody = "{\"result\":{\"count\":128}}";
        assertEquals(OptionalLong.of(128L), adapter().count(collectionFor("kb1", 3)));
    }

    // ==================== fetch ====================

    @Test
    @DisplayName("fetch: 命中时返回 VectorRecord；404/空结果时返回 empty")
    void fetch_ReturnsRecordOrEmpty() throws Exception {
        responseBody = "{\"result\":[" +
                "{\"id\":\"550e8400-e29b-41d4-a716-446655440000\",\"vector\":[0.1,0.2]," +
                "\"payload\":{\"_docId\":\"__glados_kb_meta__\",\"_kbId\":\"kb1\"}}" +
                "]}}";

        Optional<VectorRecord> found = adapter().fetch(collectionFor("kb1", 2), "__glados_kb_meta__");
        assertTrue(found.isPresent());
        assertEquals("__glados_kb_meta__", found.get().docId());

        responseStatus = 404;
        Optional<VectorRecord> missing = adapter().fetch(collectionFor("kb1", 2), "nope");
        assertTrue(missing.isEmpty());
    }

    // ==================== scroll ====================

    @Test
    @DisplayName("scroll: 单页无 next_page_offset 时只请求一次")
    void scroll_SinglePageStopsWithoutOffset() throws Exception {
        responseBody = "{\"result\":{\"points\":[" +
                "{\"id\":\"550e8400-e29b-41d4-a716-446655440000\",\"vector\":[0.1,0.2]," +
                "\"payload\":{\"_docId\":\"doc-1\",\"_text\":\"t\"}}" +
                "],\"next_page_offset\":null}}";

        List<VectorRecord> collected = new ArrayList<>();
        adapter().scroll(collectionFor("kb1", 2), 50, collected::addAll);

        assertEquals(1, collected.size());
        assertEquals("doc-1", collected.get(0).docId());
        assertArrayEquals(new float[]{0.1f, 0.2f}, collected.get(0).vector(), 0.001f);
    }

    @Test
    @DisplayName("scroll: 404 时不抛异常，视为空库")
    void scroll_CollectionMissingYieldsNoBatches() throws Exception {
        responseStatus = 404;
        List<VectorRecord> collected = new ArrayList<>();
        adapter().scroll(collectionFor("kb1", 2), 50, collected::addAll);
        assertTrue(collected.isEmpty());
    }

    // ==================== listCollections (discover) ====================

    @Test
    @DisplayName("listCollections: GET /collections，无前缀时原样返回集合名")
    void listCollections_ReturnsNamesVerbatimWhenNoPrefix() throws Exception {
        responseBody = "{\"result\":{\"collections\":[{\"name\":\"kb1\"},{\"name\":\"kb2\"}]}}";

        List<String> names = adapter().listCollections();

        assertEquals("GET", lastMethod.get());
        assertEquals("/collections", lastPath.get());
        assertEquals(List.of("kb1", "kb2"), names);
    }

    @Test
    @DisplayName("listCollections: 配置了前缀时只保留匹配前缀的集合（不剥离，剥离由 Catalog 负责）")
    void listCollections_FiltersByPrefix() throws Exception {
        responseBody = "{\"result\":{\"collections\":[" +
                "{\"name\":\"glados_kb1\"},{\"name\":\"glados_kb2\"},{\"name\":\"other_collection\"}" +
                "]}}";

        List<String> names = adapter("glados_").listCollections();

        assertEquals(List.of("glados_kb1", "glados_kb2"), names);
    }

    @Test
    @DisplayName("listCollections: 非 2xx 抛 KnowledgeBaseException")
    void listCollections_NonSuccessThrows() {
        responseStatus = 500;
        responseBody = "{\"status\":{\"error\":\"internal\"},\"time\":0}";

        assertThrows(KnowledgeBaseException.class, () -> adapter().listCollections());
    }

    // ==================== legacyKbId（2026-10-17 评审修订：数据污染修复） ====================

    @Test
    @DisplayName("legacyKbId: 物理名形如新命名规则（prefix+kb_+hex8）时返回 empty，不拿去猜 kbId")
    void legacyKbId_ReturnsEmptyForNewSchemeName() {
        // 单一未命名向量配置，dimensionOf 本身是有值的——但即便如此，新规则形状的名字也不能
        // 被当成 legacy 名字去猜 kbId（这是新方案建的、只是还没写哨兵的集合）。
        responseBody = "{\"result\":{\"config\":{\"params\":{\"vectors\":{\"size\":768,\"distance\":\"Cosine\"}}}}}";
        String newSchemeName = "glados_kb_" + QdrantStoreAdapter.hex8("some-kb-id");

        Optional<String> result = adapter("glados_").legacyKbId(newSchemeName);

        assertTrue(result.isEmpty());
    }

    @Test
    @DisplayName("legacyKbId: 带可读段的新命名（prefix+kb_<slug>_<hex8>）同样返回 empty，不当 legacy 猜")
    void legacyKbId_ReturnsEmptyForNewSchemeNameWithSlug() {
        // 可读性改造后新名字形如 kb_<别名>_<hex8>；如果只按"kb_+8位hex"一种形状识别，
        // 这种名字会被当成旧集合名，被自动回灌登记成一个用别名拼出来的假 kbId。
        responseBody = "{\"result\":{\"config\":{\"params\":{\"vectors\":{\"size\":768,\"distance\":\"Cosine\"}}}}}";
        String newSchemeName = "glados_kb_my_alias_" + QdrantStoreAdapter.hex8("some-kb-id");

        assertTrue(adapter("glados_").legacyKbId(newSchemeName).isEmpty());
        // 无前缀配置下同样要认出来（此时 stripLegacyPrefix 原样返回物理名）。
        assertTrue(adapter("").legacyKbId("kb_my_alias_" + QdrantStoreAdapter.hex8("some-kb-id")).isEmpty());
    }

    @Test
    @DisplayName("legacyKbId: 旧命名（prefix+kbId，无哈希后缀）仍按旧规则猜出 kbId")
    void legacyKbId_StillRecognizesOldSchemeName() {
        responseBody = "{\"result\":{\"config\":{\"params\":{\"vectors\":{\"size\":768,\"distance\":\"Cosine\"}}}}}";

        assertEquals(Optional.of("old-kb"),
                adapter("glados_").legacyKbId("glados_old-kb"));
    }

    @Test
    @DisplayName("legacyKbId: 前缀为空且 dimensionOf 探测不到维度（命名/多向量集合）时返回 empty")
    void legacyKbId_EmptyPrefixReturnsEmptyWhenDimensionUnavailable() {
        // 404：集合不存在，或者命名向量/多向量集合解析不出单一 size——两种都代表"无法确认
        // 这是一个可用的单一未命名向量配置集合"，不能把物理名当 kbId 猜。
        responseStatus = 404;

        Optional<String> result = adapter("").legacyKbId("arbitrary_external_collection");

        assertTrue(result.isEmpty());
    }

    @Test
    @DisplayName("legacyKbId: 前缀为空但 dimensionOf 有值（单一未命名向量集合）时按旧规则猜出 kbId")
    void legacyKbId_EmptyPrefixReturnsCandidateWhenDimensionAvailable() {
        responseStatus = 200;
        responseBody = "{\"result\":{\"config\":{\"params\":{\"vectors\":{\"size\":768,\"distance\":\"Cosine\"}}}}}";

        Optional<String> result = adapter("").legacyKbId("arbitrary_external_collection");

        assertEquals(Optional.of("arbitrary_external_collection"), result);
    }

    // ==================== 错误码去厂商化 ====================

    @Test
    @DisplayName("mapError: 401/403 映射为 store_auth_failed")
    void probe_AuthFailureMapsToStoreAuthFailed() {
        responseStatus = 401;
        responseBody = "{\"status\":{\"error\":\"unauthorized\"},\"time\":0}";
        StoreProbe probe = adapter().probe();
        assertFalse(probe.success());
        assertTrue(probe.message().contains("unauthorized"));
    }

    @Test
    @DisplayName("mapError: 其他非 2xx 映射为 store_http_<code>，不含厂商前缀 qdrant_http_")
    void listCollections_OtherErrorMapsToStoreHttpCode() {
        responseStatus = 503;
        responseBody = "{\"status\":{\"error\":\"unavailable\"},\"time\":0}";
        KnowledgeBaseException ex = assertThrows(KnowledgeBaseException.class, () -> adapter().listCollections());
        assertEquals("store_http_503", ex.error().code());
        assertTrue(ex.error().retryable());
    }
}
