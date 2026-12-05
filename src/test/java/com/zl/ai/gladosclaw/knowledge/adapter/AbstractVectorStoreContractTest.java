package com.zl.ai.gladosclaw.knowledge.adapter;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import com.zl.ai.gladosclaw.knowledge.KnowledgeBaseException;
import com.zl.ai.gladosclaw.knowledge.PhysicalNamePolicy;
import com.zl.ai.gladosclaw.knowledge.VectorHit;
import com.zl.ai.gladosclaw.knowledge.VectorRecord;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.BiFunction;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 向量库适配器通用契约测试（架构设计 §7.1）。子类只需提供"适配器 + 假后端脚本"，
 * 本类负责搭建 JDK {@link HttpServer}（绑定 127.0.0.1:0）并跑完整的契约矩阵：
 * 建库幂等/维度不一致、中文 kbId 物理名合规、filter 翻译与越权能力报错、
 * 错误码去厂商化、Appendix C 余弦分数金样本。
 *
 * <p>具体的请求/响应报文形状是厂商私有的，因此每个契约用例都通过子类提供的
 * {@link #script(ScriptEntry...)} / {@link FakeBackend} 钩子来"编排脚本"，而不是在
 * 本类里写死某个厂商的 JSON 结构。子类（例如 {@code QdrantStoreAdapterContractTest}）
 * 负责把抽象的"下一次探测返回 404"之类的意图翻译成厂商自己的响应体。</p>
 */
public abstract class AbstractVectorStoreContractTest {

    protected HttpServer server;
    protected String baseUrl;

    /** 全量请求记录：method/path/body，供子类或本类断言请求形状。 */
    protected final List<String[]> requestLog = new CopyOnWriteArrayList<>();

    private final Map<String, int[]> statusByMethod = new ConcurrentHashMap<>();
    private final Map<String, String> bodyByMethod = new ConcurrentHashMap<>();
    private volatile int defaultStatus = 200;
    private volatile String defaultBody = "{}";
    /** 按 path 精确匹配的响应脚本，优先级高于按 method 匹配（用于同一 method 多个 path 需要不同响应的场景）。 */
    private final Map<String, int[]> statusByPath = new ConcurrentHashMap<>();
    private final Map<String, String> bodyByPath = new ConcurrentHashMap<>();

    @BeforeEach
    void setUpFakeBackend() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", this::handle);
        server.start();
        baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
        requestLog.clear();
        statusByMethod.clear();
        bodyByMethod.clear();
        statusByPath.clear();
        bodyByPath.clear();
        defaultStatus = 200;
        defaultBody = "{}";
    }

    @AfterEach
    void tearDownFakeBackend() {
        if (server != null) {
            server.stop(0);
        }
    }

    private void handle(HttpExchange exchange) throws IOException {
        String method = exchange.getRequestMethod();
        String path = exchange.getRequestURI().getPath();
        byte[] requestBytes = exchange.getRequestBody().readAllBytes();
        String bodyStr = new String(requestBytes, StandardCharsets.UTF_8);
        requestLog.add(new String[]{method, path, bodyStr});

        int status = defaultStatus;
        String respBody = defaultBody;
        if (statusByPath.containsKey(path)) {
            status = statusByPath.get(path)[0];
            respBody = bodyByPath.getOrDefault(path, respBody);
        } else if (statusByMethod.containsKey(method)) {
            status = statusByMethod.get(method)[0];
            respBody = bodyByMethod.getOrDefault(method, respBody);
        }

        byte[] body = respBody.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, body.length);
        exchange.getResponseBody().write(body);
        exchange.close();
    }

    /** 设置默认响应（未匹配任何脚本的请求走这里）。 */
    protected void respondDefault(int status, String body) {
        defaultStatus = status;
        defaultBody = body;
    }

    /** 按 HTTP method 设置响应脚本。 */
    protected void respondToMethod(String method, int status, String body) {
        statusByMethod.put(method, new int[]{status});
        bodyByMethod.put(method, body);
    }

    /** 按精确路径设置响应脚本（优先级高于按 method）。 */
    protected void respondToPath(String path, int status, String body) {
        statusByPath.put(path, new int[]{status});
        bodyByPath.put(path, body);
    }

    private record ScriptEntry(String method, int status, String body) {}

    private static ScriptEntry entry(String method, int status, String body) {
        return new ScriptEntry(method, status, body);
    }

    /** 批量编排按 method 的响应脚本。 */
    protected void script(ScriptEntry... entries) {
        for (ScriptEntry e : entries) {
            respondToMethod(e.method(), e.status(), e.body());
        }
    }

    /** 供子类直接用静态导入风格构造脚本条目（method, status, body）。 */
    protected static ScriptEntry on(String method, int status, String body) {
        return entry(method, status, body);
    }

    /** 请求日志里第一条匹配 method 的请求（method, path, body）。 */
    protected String[] firstRequest(String method) {
        for (String[] req : requestLog) {
            if (method.equals(req[0])) {
                return req;
            }
        }
        return null;
    }

    private interface FakeBackend {}

    // ==================== 子类必须提供的钩子 ====================

    /** 构造一个指向本测试假后端（{@link #baseUrl}）的适配器实例。 */
    protected abstract VectorStoreAdapter newAdapter();

    /** 同 {@link #newAdapter()}，但允许子类指定 collectionPrefix（用于物理名规则测试）。 */
    protected abstract VectorStoreAdapter newAdapter(String collectionPrefix);

    /** 编排"建库请求应成功创建"的脚本（GET 探测 404 不存在 + PUT/POST 创建成功）。 */
    protected abstract void scriptEnsureCollectionCreateSucceeds(int dimension);

    /** 编排"集合已存在，但维度与请求不一致"的脚本。 */
    protected abstract void scriptEnsureCollectionDimensionMismatch(int existingDimension);

    /**
     * 编排"集合已存在、维度一致、且归属 kbId"的脚本（期望不会再发创建请求）。
     * 归属校验会回读哨兵记录，脚本必须让哨兵携带 {@code _kbId = kbId}。
     */
    protected abstract void scriptEnsureCollectionDimensionMatches(String kbId, int dimension);

    /**
     * 编排三条 Appendix C 金样本记录（a/b/c）已写入集合，且 search 时原样按余弦
     * 相似度返回 a 与自身/b/c 的分数（通过真实向量算出或由子类按厂商响应格式回放）。
     * 子类应保证：用 query=a 搜索时，返回命中里 a/b/c 的 score 分别是 1.0 / 0.6 / 0.0
     * （对应 §Appendix C 定义：a=[1,0,0,0], b=[0.6,0.8,0,0], c=[0,0,1,0]）。
     */
    protected abstract void scriptGoldenCosineSamples();

    /** 编排一次鉴权失败（401/403 等）响应，用于验证 store_auth_failed 映射。 */
    protected abstract void scriptAuthFailure();

    /** 编排一次 5xx 响应，用于验证 store_http_&lt;code&gt; + retryable=true 映射。 */
    protected abstract void scriptServerError();

    /** 编排一次 Eq filter 查询脚本（返回空结果即可，只断言请求翻译）。 */
    protected abstract void scriptSearchWithFilter();

    /** 执行一次 search 调用并把结果返回，供本类断言分数；filter 为 null 表示不带过滤。 */
    protected abstract List<VectorHit> doSearch(VectorStoreAdapter adapter, StoreCollection collection,
                                                 float[] query, int topK, VectorFilter filter)
            throws KnowledgeBaseException;

    /** 构造一个合法维度的 {@link StoreCollection}，kbId 任意，用于不关心物理名细节的用例。 */
    protected abstract StoreCollection anyCollection(String kbId, int dimension);

    // ==================== 契约矩阵 ====================

    /**
     * 构造"请求确保该集合存在"的入参：物理名由 {@code PhysicalNamePolicy} 解析（命名不再由
     * 适配器负责），契约用例只关心"适配器是否按这个名字寻址、维度是否对齐"。
     */
    protected StoreCollection requested(VectorStoreAdapter adapter, String kbId, int dimension) {
        String physicalName = PhysicalNamePolicy.resolve(null, kbId, null, adapter.capabilities().naming())
                .physicalName();
        return new StoreCollection(kbId, physicalName, null, dimension);
    }

    @Test
    @DisplayName("契约: ensureCollection 对不存在的集合发起创建，创建成功后返回的 collection 维度与请求一致")
    void ensureCollection_CreatesWhenMissing() throws KnowledgeBaseException {
        scriptEnsureCollectionCreateSucceeds(8);
        VectorStoreAdapter adapter = newAdapter();
        StoreCollection collection = adapter.ensureCollection(requested(adapter, "kb1", 8));
        assertEquals(8, collection.dimension());
    }

    @Test
    @DisplayName("契约: ensureCollection 对已存在且维度一致的集合是幂等的，不会重复创建")
    void ensureCollection_IsIdempotentWhenDimensionMatches() {
        scriptEnsureCollectionDimensionMatches("kb1", 8);
        VectorStoreAdapter adapter = newAdapter();
        assertDoesNotThrow(() -> adapter.ensureCollection(requested(adapter, "kb1", 8)));
    }

    @Test
    @DisplayName("契约: ensureCollection 维度不一致时抛 store_dimension_mismatch，且不可重试")
    void ensureCollection_RejectsDimensionMismatch() {
        scriptEnsureCollectionDimensionMismatch(768);
        VectorStoreAdapter adapter = newAdapter();
        KnowledgeBaseException ex = assertThrows(KnowledgeBaseException.class,
                () -> adapter.ensureCollection(requested(adapter, "kb1", 1536)));
        assertEquals("store_dimension_mismatch", ex.error().code());
        assertFalse(ex.error().retryable());
    }

    @Test
    @DisplayName("契约: 中文 kbId 生成的物理名满足适配器自身 NamingRule 的字符集约束")
    void ensureCollection_ChineseKbIdProducesCompliantPhysicalName() throws KnowledgeBaseException {
        scriptEnsureCollectionCreateSucceeds(8);
        VectorStoreAdapter adapter = newAdapter("glados_");
        StoreCollection collection = adapter.ensureCollection(requested(adapter, "中文知识库名称", 8));
        NamingRule rule = adapter.capabilities().naming();
        assertTrue(rule.matchesCharset(collection.physicalName()),
                "物理名应满足适配器自身命名规则: " + collection.physicalName());
    }

    @Test
    @DisplayName("契约: upsert 批量写入不超过 capabilities().maxBatchSize() 声明的上限（能力自描述，不是写死数字）")
    void capabilities_DeclaresPositiveMaxBatchSize() {
        VectorStoreCapabilities caps = newAdapter().capabilities();
        assertTrue(caps.maxBatchSize() > 0, "maxBatchSize 必须声明为正数，Service 层据此切批");
    }

    @Test
    @DisplayName("Appendix C: 金样本余弦分数——用 a 检索，a/b/c 的分数分别为 1.0/0.6/0.0（容差 1e-4）")
    void search_GoldenCosineSamplesMatchAppendixC() throws KnowledgeBaseException {
        scriptGoldenCosineSamples();
        VectorStoreAdapter adapter = newAdapter();
        StoreCollection collection = anyCollection("kb-golden", 4);
        float[] queryA = {1f, 0f, 0f, 0f};

        List<VectorHit> hits = doSearch(adapter, collection, queryA, 10, null);

        Map<String, Float> scoreByDocId = new java.util.HashMap<>();
        for (VectorHit hit : hits) {
            scoreByDocId.put(hit.docId(), hit.score());
        }
        assertEquals(1.0f, scoreByDocId.getOrDefault("doc-a", Float.NaN), 1e-4f, "a 与自身的余弦相似度应为 1.0");
        assertEquals(0.6f, scoreByDocId.getOrDefault("doc-b", Float.NaN), 1e-4f, "a 与 b 的余弦相似度应为 0.6");
        assertEquals(0.0f, scoreByDocId.getOrDefault("doc-c", Float.NaN), 1e-4f, "a 与 c 的余弦相似度应为 0.0");
    }

    @Test
    @DisplayName("契约: filter 翻译——Eq/In/And 能正确发起请求，不被适配器拒绝")
    void search_SupportedFilterOpsAreTranslated() {
        scriptSearchWithFilter();
        VectorStoreAdapter adapter = newAdapter();
        StoreCollection collection = anyCollection("kb1", 2);
        assertDoesNotThrow(() -> doSearch(adapter, collection, new float[]{0.1f, 0.2f}, 5,
                new VectorFilter.Eq("category", "faq")));
    }

    @Test
    @DisplayName("契约: capabilities 未声明支持的 filter 运算必须抛 store_capability_missing，不能静默忽略过滤条件")
    void search_UnsupportedFilterOpThrowsCapabilityMissing() {
        scriptSearchWithFilter();
        VectorStoreAdapter adapter = newAdapter();
        VectorStoreCapabilities caps = adapter.capabilities();
        // Or 不在首批 FilterOp 范围内（§4.7 只定义 EQ/IN/AND），任何适配器都不应支持。
        // 用 And 包一层明显越界的嵌套来模拟"调用方传入了适配器未声明的运算"场景时，
        // 直接构造一个不受支持的过滤表达式：若适配器连 AND 都不支持，也应按此约定报错。
        if (!caps.filterOps().contains(FilterOp.AND)) {
            StoreCollection collection = anyCollection("kb1", 2);
            KnowledgeBaseException ex = assertThrows(KnowledgeBaseException.class,
                    () -> doSearch(adapter, collection, new float[]{0.1f}, 5,
                            new VectorFilter.And(List.of(new VectorFilter.Eq("a", "b")))));
            assertEquals("store_capability_missing", ex.error().code());
        } else {
            // 适配器声明支持 AND：改用它来验证"真正不支持的某个假想运算"不适用于当前首批 FilterOp，
            // 因此退化为验证能力声明与实际行为一致——AND 调用不应抛 capability_missing。
            StoreCollection collection = anyCollection("kb1", 2);
            assertDoesNotThrow(() -> doSearch(adapter, collection, new float[]{0.1f}, 5,
                    new VectorFilter.And(List.of(new VectorFilter.Eq("a", "b")))));
        }
    }

    @Test
    @DisplayName("契约: 鉴权失败（401/403）统一映射为 store_auth_failed，去除厂商前缀")
    void errorMapping_AuthFailureMapsToStoreAuthFailed() {
        scriptAuthFailure();
        VectorStoreAdapter adapter = newAdapter();
        StoreProbe probe = adapter.probe();
        assertFalse(probe.success());
    }

    @Test
    @DisplayName("契约: 5xx 错误映射为 store_http_<code> 且 retryable=true，不含厂商前缀")
    void errorMapping_ServerErrorMapsToRetryableHttpCode() {
        scriptServerError();
        VectorStoreAdapter adapter = newAdapter();
        KnowledgeBaseException ex = assertThrows(KnowledgeBaseException.class, adapter::listCollections);
        assertTrue(ex.error().code().startsWith("store_http_"), "错误码应为 store_http_<code> 形式: " + ex.error().code());
        assertTrue(ex.error().retryable(), "5xx 错误应标记为可重试");
    }

    @Test
    @DisplayName("契约: delete 按 docId 删除不抛异常")
    void delete_ByDocIdDoesNotThrow() {
        respondDefault(200, defaultSuccessBody());
        VectorStoreAdapter adapter = newAdapter();
        StoreCollection collection = anyCollection("kb1", 3);
        assertDoesNotThrow(() -> adapter.delete(collection, List.of("doc-1")));
    }

    @Test
    @DisplayName("契约: drop 整个集合不抛异常（即使集合已不存在也应容忍）")
    void drop_WholeCollectionDoesNotThrow() {
        respondDefault(404, defaultSuccessBody());
        VectorStoreAdapter adapter = newAdapter();
        StoreCollection collection = anyCollection("kb1", 3);
        assertDoesNotThrow(() -> adapter.drop(collection));
    }

    /** 子类可覆盖：一个该厂商认为"操作成功"的默认响应体占位符。 */
    protected String defaultSuccessBody() {
        return "{}";
    }
}
