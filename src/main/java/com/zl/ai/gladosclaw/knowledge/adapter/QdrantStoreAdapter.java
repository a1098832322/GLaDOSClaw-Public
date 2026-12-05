package com.zl.ai.gladosclaw.knowledge.adapter;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.zl.ai.gladosclaw.knowledge.KnowledgeBaseCatalog;
import com.zl.ai.gladosclaw.knowledge.KnowledgeBaseException;
import com.zl.ai.gladosclaw.knowledge.VectorHit;
import com.zl.ai.gladosclaw.knowledge.VectorRecord;
import com.zl.ai.gladosclaw.knowledge.VectorStoreConfig;
import okhttp3.Request;
import okhttp3.Response;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.OptionalLong;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;
import java.util.regex.Pattern;

import static com.zl.ai.gladosclaw.knowledge.adapter.VectorStoreAdapterSupport.*;

/**
 * Qdrant 向量库适配器（SPI v2，§5 Qdrant 段）：REST API 直调，不引入官方 gRPC/Java
 * 客户端（用户决定：优先走 API 对接，避免引入过重的 Java 依赖）。
 *
 * <p>硬约定（对齐 {@code ImageProtocolAdapter}）：本类不做分段合法性等业务校验，
 * 不做模型回退；维度一致性校验是本类的职责（{@link #ensureCollection}），因为这是
 * 「向量库层面的硬约束」而非业务规则。</p>
 *
 * <p>本类<b>不推导物理集合名</b>：名字由 {@code PhysicalNamePolicy} 解析、
 * {@code KnowledgeBaseCatalog} 登记，适配器只按
 * {@link StoreCollection#physicalName()} 原文寻址。唯一例外是
 * {@link #legacyKbId(String)}——它是"升级前旧集合名=kbId"的历史兼容识别，天然只能看
 * 物理名说话。</p>
 *
 * <p>Qdrant 原生返回的就是余弦相似度（{@code distance: Cosine}），分数无需换算。</p>
 */
public class QdrantStoreAdapter implements VectorStoreAdapter {

    private static final VectorStoreCapabilities CAPABILITIES = new VectorStoreCapabilities(
            IdKind.UUID,
            Layout.COLLECTION_PER_KB,
            NamingRule.lenient(),
            true,   // scroll
            true,   // discover
            true,   // readAfterWrite（?wait=true）
            Set.of(FilterOp.EQ, FilterOp.IN, FilterOp.AND),
            true,   // filterNeedsIndex：Qdrant Cloud 严格模式下过滤字段需先建 payload 索引
            100,
            100,
            65536);

    /**
     * 合法 kbId 字符集（与 {@code WebUtils.isValidIdentifier} 同规则）：这里不直接依赖
     * {@code web} 包的工具类，避免给 {@code knowledge.adapter} 引入向上（业务→Web 层）
     * 的反向依赖，宁可就近复制一份同样的正则。
     */
    private static final Pattern SAFE_KB_ID = Pattern.compile("^[A-Za-z0-9_\\-\\u4e00-\\u9fff]{1,128}$");

    /**
     * 新命名规则的两种形状（剥离配置前缀后）：{@code kb_<8位十六进制>}（无可读段的系统
     * 标识）与 {@code kb_<可读段>_<8位十六进制>}（带别名/可读段）。两者都是本系统产出的
     * 名字，见 {@link #matchesNewSchemeName}。
     */
    private static final Pattern NEW_SCHEME_NAME = Pattern.compile("^kb_([0-9a-f]{8}|.+_[0-9a-f]{8})$");

    /** 建库时固定预建的 payload 索引字段（§4.7）；{@code source} 为历史字段，保留以兼容旧过滤。 */
    private static final List<String> INITIAL_FILTER_FIELDS = List.of("documentId", "sourceKey", "source");

    private VectorStoreConfig cfg;

    /**
     * 已确认可过滤的 {@code 物理名|字段} 缓存：{@link #ensureFilterIndex} 每次调用都发一次
     * 建索引请求太浪费（过滤在每次检索都会发生），但也不能盲目返回 true——只有真正拿到
     * 2xx 才记入缓存，失败的下次还会重试。
     */
    private final Set<String> filterIndexCache = ConcurrentHashMap.newKeySet();

    @Override
    public VectorStoreCapabilities capabilities() {
        return CAPABILITIES;
    }

    @Override
    public void initialize(VectorStoreConfig cfg) {
        this.cfg = cfg;
    }

    @Override
    public StoreProbe probe() {
        long start = System.currentTimeMillis();
        Request request = new Request.Builder()
                .url(joinUrl(cfg.getUrl(), "/collections"))
                .get()
                .headers(authHeaders())
                .build();
        try (Response response = execute(request)) {
            long elapsed = System.currentTimeMillis() - start;
            if (!response.isSuccessful()) {
                KnowledgeBaseException ex = mapError(response);
                return StoreProbe.failed(elapsed, ex.getMessage());
            }
            return StoreProbe.ok(elapsed);
        } catch (KnowledgeBaseException e) {
            return StoreProbe.failed(System.currentTimeMillis() - start, e.getMessage());
        }
    }

    /** 保留供内部/契约测试直接校验连通性时复用（抛异常版）。 */
    void validate() throws KnowledgeBaseException {
        Request request = new Request.Builder()
                .url(joinUrl(cfg.getUrl(), "/collections"))
                .get()
                .headers(authHeaders())
                .build();
        try (Response response = execute(request)) {
            if (!response.isSuccessful()) {
                throw mapError(response);
            }
        }
    }

    @Override
    public StoreCollection ensureCollection(StoreCollection requested) throws KnowledgeBaseException {
        if (requested == null || requested.physicalName() == null || requested.physicalName().isBlank()) {
            throw new KnowledgeBaseException("physical_name_invalid", "物理集合名不能为空", false);
        }
        String name = requested.physicalName();
        Request getRequest = new Request.Builder()
                .url(joinUrl(cfg.getUrl(), "/collections/" + name))
                .get()
                .headers(authHeaders())
                .build();
        try (Response response = execute(getRequest)) {
            if (response.isSuccessful()) {
                String body = readBodyText(response);
                int existingDim = parseCollectionDimension(body);
                if (existingDim > 0 && requested.dimension() > 0 && existingDim != requested.dimension()) {
                    throw new KnowledgeBaseException("store_dimension_mismatch",
                            "知识库 '" + requested.kbId() + "' 已建库维度为 " + existingDim + "，当前 embedding 维度为 "
                                    + requested.dimension() + "，需重建库或更换模型", false);
                }
                requireOwnership(requested, name);
                return new StoreCollection(requested.kbId(), name, requested.namespace(),
                        existingDim > 0 ? existingDim : requested.dimension());
            }
            if (response.code() != 404) {
                throw mapError(response);
            }
        }

        ObjectNode body = MAPPER.createObjectNode();
        ObjectNode vectors = body.putObject("vectors");
        vectors.put("size", requested.dimension());
        vectors.put("distance", "Cosine");

        Request createRequest = new Request.Builder()
                .url(joinUrl(cfg.getUrl(), "/collections/" + name))
                .put(jsonBody(body))
                .headers(authHeaders())
                .build();
        try (Response response = execute(createRequest)) {
            if (!response.isSuccessful()) {
                throw mapError(response);
            }
        }

        // Qdrant Cloud 严格模式下过滤字段需先建 payload 索引（filterNeedsIndex=true）；
        // 首批可过滤字段固定为 documentId/sourceKey/source（§4.7，source 为历史字段）。
        // 索引创建失败不阻断建库——降级为"该字段过滤暂不可用"，而不是让知识库整体建不起来。
        for (String field : INITIAL_FILTER_FIELDS) {
            registerFilterIndex(name, field);
        }

        return new StoreCollection(requested.kbId(), name, requested.namespace(), requested.dimension());
    }

    /**
     * 归属校验（2026-10-22 §4.4 修订）：物理名现在由用户别名决定，名字可能与用户向量库里
     * 一个完全无关的外部集合撞上。直接接管会让本系统往别人的集合里写数据、甚至按自己的
     * 分段规则删掉别人的点。因此"集合已存在"时必须能证明它是本系统管理的——读哨兵记录的
     * {@code _kbId} 必须等于本次请求的 kbId；哨兵缺失（旧版建的集合或外部集合）一律拒绝，
     * 交给用户显式 adopt，绝不静默接管。
     */
    private void requireOwnership(StoreCollection requested, String name) throws KnowledgeBaseException {
        StoreCollection probe = new StoreCollection(requested.kbId(), name, requested.namespace(), 0);
        Optional<VectorRecord> sentinel = fetch(probe, KnowledgeBaseCatalog.SENTINEL_DOC_ID);
        String owner = sentinel.map(VectorRecord::metadata)
                .map(m -> m == null ? null : m.get("_kbId"))
                .orElse(null);
        if (owner == null || owner.isBlank()) {
            throw new KnowledgeBaseException("physical_name_conflict",
                    "物理集合 '" + name + "' 已存在但不是本系统管理的集合，拒绝接管", false);
        }
        if (!owner.equals(requested.kbId())) {
            throw new KnowledgeBaseException("physical_name_conflict",
                    "物理集合 '" + name + "' 已存在且属于其它知识库，拒绝覆盖", false);
        }
    }

    /**
     * 建 payload 索引（幂等）。
     *
     * @return 是否确认该字段可过滤（2xx 为真，任何失败为假）
     */
    private boolean createPayloadIndex(String collection, String field) {
        try {
            ObjectNode body = MAPPER.createObjectNode();
            body.put("field_name", field);
            body.put("field_schema", "keyword");
            Request request = new Request.Builder()
                    .url(joinUrl(cfg.getUrl(), "/collections/" + collection + "/index"))
                    .put(jsonBody(body))
                    .headers(authHeaders())
                    .build();
            try (Response response = execute(request)) {
                // 失败不抛：索引是过滤场景的性能/合规增强，不是建库硬前提。
                return response.isSuccessful();
            }
        } catch (KnowledgeBaseException ignored) {
            return false;
        }
    }

    /** 建索引并只在确认成功后记入缓存——建库时调用方忽略返回值，但缓存要跟上。 */
    private void registerFilterIndex(String collection, String field) {
        if (createPayloadIndex(collection, field)) {
            filterIndexCache.add(collection + "|" + field);
        }
    }

    @Override
    public boolean ensureFilterIndex(StoreCollection collection, String field) throws KnowledgeBaseException {
        if (collection == null || field == null || field.isBlank()) {
            return false;
        }
        String physicalName = collection.physicalName();
        if (physicalName == null || physicalName.isBlank()) {
            return false;
        }
        String cacheKey = physicalName + "|" + field;
        if (filterIndexCache.contains(cacheKey)) {
            return true;
        }
        if (createPayloadIndex(physicalName, field)) {
            filterIndexCache.add(cacheKey);
            return true;
        }
        return false;
    }

    @Override
    public void upsert(StoreCollection collection, List<VectorRecord> batch) throws KnowledgeBaseException {
        if (batch == null || batch.isEmpty()) return;
        ObjectNode body = MAPPER.createObjectNode();
        ArrayNode points = body.putArray("points");
        for (VectorRecord record : batch) {
            ObjectNode point = MAPPER.createObjectNode();
            point.put("id", pointId(record.docId()));
            ArrayNode vectorNode = point.putArray("vector");
            for (float v : record.vector()) vectorNode.add(v);
            ObjectNode payload = point.putObject("payload");
            payload.put("_docId", record.docId());
            if (record.text() != null) payload.put("_text", record.text());
            if (record.metadata() != null) record.metadata().forEach(payload::put);
            points.add(point);
        }

        Request request = new Request.Builder()
                .url(joinUrl(cfg.getUrl(), "/collections/" + collection.physicalName() + "/points?wait=true"))
                .put(jsonBody(body))
                .headers(authHeaders())
                .build();
        try (Response response = execute(request)) {
            if (!response.isSuccessful()) {
                throw mapError(response);
            }
        }
    }

    @Override
    public void delete(StoreCollection collection, Collection<String> docIds) throws KnowledgeBaseException {
        if (docIds == null || docIds.isEmpty()) return;
        ObjectNode body = MAPPER.createObjectNode();
        ArrayNode ids = body.putArray("points");
        for (String docId : docIds) {
            ids.add(pointId(docId));
        }

        Request request = new Request.Builder()
                .url(joinUrl(cfg.getUrl(), "/collections/" + collection.physicalName() + "/points/delete?wait=true"))
                .post(jsonBody(body))
                .headers(authHeaders())
                .build();
        try (Response response = execute(request)) {
            if (!response.isSuccessful()) {
                throw mapError(response);
            }
        }
    }

    @Override
    public void drop(StoreCollection collection) throws KnowledgeBaseException {
        Request request = new Request.Builder()
                .url(joinUrl(cfg.getUrl(), "/collections/" + collection.physicalName()))
                .delete()
                .headers(authHeaders())
                .build();
        try (Response response = execute(request)) {
            if (!response.isSuccessful() && response.code() != 404) {
                throw mapError(response);
            }
        }
    }

    @Override
    public List<VectorHit> search(StoreCollection collection, float[] query, int topK, VectorFilter filter)
            throws KnowledgeBaseException {
        ObjectNode body = MAPPER.createObjectNode();
        ArrayNode queryVector = body.putArray("query");
        for (float v : query) queryVector.add(v);
        body.put("limit", topK);
        body.put("with_payload", true);
        if (filter != null) {
            body.set("filter", translateFilter(filter));
        }

        Request request = new Request.Builder()
                .url(joinUrl(cfg.getUrl(), "/collections/" + collection.physicalName() + "/points/query"))
                .post(jsonBody(body))
                .headers(authHeaders())
                .build();
        try (Response response = execute(request)) {
            if (!response.isSuccessful()) {
                throw mapError(response);
            }
            JsonNode root = parseJson(readBodyText(response));
            JsonNode points = root.path("result").path("points");
            List<VectorHit> hits = new ArrayList<>();
            for (JsonNode p : points) {
                hits.add(toVectorHit(p));
            }
            return hits;
        }
    }

    @Override
    public OptionalLong count(StoreCollection collection) throws KnowledgeBaseException {
        Request request = new Request.Builder()
                .url(joinUrl(cfg.getUrl(), "/collections/" + collection.physicalName() + "/points/count"))
                .post(jsonBody(MAPPER.createObjectNode()))
                .headers(authHeaders())
                .build();
        try (Response response = execute(request)) {
            if (!response.isSuccessful()) {
                if (response.code() == 404) return OptionalLong.of(0L);
                throw mapError(response);
            }
            JsonNode root = parseJson(readBodyText(response));
            return OptionalLong.of(root.path("result").path("count").asLong(0L));
        }
    }

    @Override
    public Optional<VectorRecord> fetch(StoreCollection collection, String docId) throws KnowledgeBaseException {
        ObjectNode body = MAPPER.createObjectNode();
        ArrayNode ids = body.putArray("ids");
        ids.add(pointId(docId));
        body.put("with_payload", true);
        body.put("with_vector", true);

        Request request = new Request.Builder()
                .url(joinUrl(cfg.getUrl(), "/collections/" + collection.physicalName() + "/points"))
                .post(jsonBody(body))
                .headers(authHeaders())
                .build();
        try (Response response = execute(request)) {
            if (!response.isSuccessful()) {
                if (response.code() == 404) return Optional.empty();
                throw mapError(response);
            }
            JsonNode result = parseJson(readBodyText(response)).path("result");
            if (!result.isArray() || result.isEmpty()) return Optional.empty();
            return Optional.of(toVectorRecord(collection.kbId(), result.get(0)));
        }
    }

    @Override
    public void scroll(StoreCollection collection, int batchSize, Consumer<List<VectorRecord>> onBatch)
            throws KnowledgeBaseException {
        String physicalName = collection.physicalName();
        JsonNode offset = null;
        while (true) {
            ObjectNode body = MAPPER.createObjectNode();
            body.put("limit", batchSize);
            body.put("with_payload", true);
            body.put("with_vector", true);
            if (offset != null && !offset.isNull()) {
                body.set("offset", offset);
            }

            Request request = new Request.Builder()
                    .url(joinUrl(cfg.getUrl(), "/collections/" + physicalName + "/points/scroll"))
                    .post(jsonBody(body))
                    .headers(authHeaders())
                    .build();

            JsonNode result;
            try (Response response = execute(request)) {
                if (!response.isSuccessful()) {
                    if (response.code() == 404) return;
                    throw mapError(response);
                }
                result = parseJson(readBodyText(response)).path("result");
            }

            List<VectorRecord> batch = new ArrayList<>();
            for (JsonNode p : result.path("points")) {
                batch.add(toVectorRecord(collection.kbId(), p));
            }
            if (!batch.isEmpty()) {
                onBatch.accept(batch);
            }

            JsonNode nextOffset = result.path("next_page_offset");
            if (nextOffset.isMissingNode() || nextOffset.isNull() || batch.isEmpty()) {
                break;
            }
            offset = nextOffset;
        }
    }

    @Override
    public List<String> listCollections() throws KnowledgeBaseException {
        Request request = new Request.Builder()
                .url(joinUrl(cfg.getUrl(), "/collections"))
                .get()
                .headers(authHeaders())
                .build();
        try (Response response = execute(request)) {
            if (!response.isSuccessful()) {
                throw mapError(response);
            }
            JsonNode root = parseJson(readBodyText(response));
            JsonNode collections = root.path("result").path("collections");
            String prefix = cfg.getCollectionPrefix();
            List<String> names = new ArrayList<>();
            for (JsonNode c : collections) {
                String name = c.path("name").asText("");
                if (name.isEmpty()) continue;
                if (prefix != null && !prefix.isBlank() && !name.startsWith(prefix)) continue;
                names.add(name);
            }
            return names;
        }
    }

    @Override
    public Optional<String> legacyKbId(String physicalName) {
        String prefix = cfg.getCollectionPrefix();
        // 新方案建的集合（prefix + "kb_" + [可读段 + "_"] + hex8(sha256(kbId))）即使缺哨兵，
        // 也不能拿物理名当 legacy kbId 去猜——这种名字本来就不是"旧集合名=kbId"的旧规则
        // 产物，猜出来的字符串只是一段哈希/别名拼接，既不对应任何真实 kbId，也会在
        // ensureBackfilled 里把一个"新方案建的、只是还没写上哨兵"的集合误登记成一个
        // 无意义的知识库。
        if (matchesNewSchemeName(physicalName, prefix)) {
            return Optional.empty();
        }
        String candidate = stripLegacyPrefix(physicalName, prefix);
        if (candidate == null || !SAFE_KB_ID.matcher(candidate).matches()) {
            return Optional.empty();
        }
        if (prefix == null || prefix.isBlank()) {
            // collectionPrefix 为空时，旧命名规则等于"任何合法集合名都当成 legacy kbId"——
            // 这会命中用户向量库里完全无关的外部集合（2026-10-17 评审修订：数据污染缺陷）。
            // 额外要求该集合是单一未命名向量配置（dimensionOf 有值）：命名向量/多向量集合
            // 本来就不是 GLaDOS 能用的形态，无法通过这层确认时宁可返回 empty，交给用户显式
            // adopt 而不是自动猜测。dimensionOf 探测失败时同样视为"无法确认"而不是传播异常，
            // 因为 legacyKbId 的接口签名不允许抛出受检异常。
            try {
                if (dimensionOf(physicalName).isEmpty()) {
                    return Optional.empty();
                }
            } catch (KnowledgeBaseException e) {
                return Optional.empty();
            }
        }
        return Optional.of(candidate);
    }

    /**
     * 物理名（剥离配置前缀后）是否形如新命名规则的两种形状之一：
     * {@code kb_<8位十六进制>} 或 {@code kb_<可读段>_<8位十六进制>}。
     *
     * <p>两种都要认：{@code PhysicalNamePolicy} 在有别名/可读段时产出第二种，纯哈希的
     * 系统标识才是第一种。只认第一种会把带别名的集合误判成"旧集合名=kbId"的历史集合，
     * 进而被自动回灌登记成一个用可读段拼出来的假 kbId。</p>
     */
    private boolean matchesNewSchemeName(String physicalName, String prefix) {
        String stripped = stripLegacyPrefix(physicalName, prefix);
        return stripped != null && NEW_SCHEME_NAME.matcher(stripped).matches();
    }

    @Override
    public OptionalInt dimensionOf(String physicalName) throws KnowledgeBaseException {
        Request request = new Request.Builder()
                .url(joinUrl(cfg.getUrl(), "/collections/" + physicalName))
                .get()
                .headers(authHeaders())
                .build();
        try (Response response = execute(request)) {
            if (!response.isSuccessful()) {
                if (response.code() == 404) return OptionalInt.empty();
                throw mapError(response);
            }
            int dim = parseCollectionDimension(readBodyText(response));
            return dim > 0 ? OptionalInt.of(dim) : OptionalInt.empty();
        }
    }

    @Override
    public void close() {
        // OkHttp 共享客户端由 VectorStoreAdapterSupport 管理生命周期，这里无需关闭。
    }

    // ==================== 内部辅助 ====================

    static String hex8(String kbId) {
        try {
            byte[] hash = java.security.MessageDigest.getInstance("SHA-256")
                    .digest(kbId.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder();
            for (byte b : hash) hex.append(String.format("%02x", b));
            return hex.substring(0, 8);
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    /**
     * 兼容旧数据：旧 Qdrant 集合名形如 {@code prefix + kbId}（可逆，无哨兵）。
     * 供 {@code KnowledgeBaseCatalog} 回灌时识别这种旧名并剥离前缀还原 kbId。
     */
    static String stripLegacyPrefix(String collectionName, String prefix) {
        if (prefix == null || prefix.isBlank()) {
            return collectionName;
        }
        if (!collectionName.startsWith(prefix)) {
            return null;
        }
        return collectionName.substring(prefix.length());
    }

    /** Qdrant point id 只接受 uint64 或 UUID；用 docId 的确定性 UUID（基于 NameUUID）映射。 */
    private String pointId(String docId) {
        return UUID.nameUUIDFromBytes(docId.getBytes(java.nio.charset.StandardCharsets.UTF_8)).toString();
    }

    private okhttp3.Headers authHeaders() {
        okhttp3.Headers.Builder builder = new okhttp3.Headers.Builder();
        if (cfg.getApiKey() != null && !cfg.getApiKey().isBlank()) {
            builder.add("api-key", cfg.getApiKey());
        }
        return builder.build();
    }

    private ObjectNode translateFilter(VectorFilter filter) throws KnowledgeBaseException {
        ObjectNode filterNode = MAPPER.createObjectNode();
        ArrayNode must = filterNode.putArray("must");
        appendFilter(must, filter);
        return filterNode;
    }

    private void appendFilter(ArrayNode must, VectorFilter filter) throws KnowledgeBaseException {
        if (filter instanceof VectorFilter.Eq eq) {
            ObjectNode condition = MAPPER.createObjectNode();
            condition.put("key", eq.key());
            condition.putObject("match").put("value", eq.value());
            must.add(condition);
        } else if (filter instanceof VectorFilter.In in) {
            ObjectNode condition = MAPPER.createObjectNode();
            condition.put("key", in.key());
            ArrayNode any = condition.putObject("match").putArray("any");
            in.values().forEach(any::add);
            must.add(condition);
        } else if (filter instanceof VectorFilter.And and) {
            for (VectorFilter child : and.all()) {
                appendFilter(must, child);
            }
        } else {
            throw KnowledgeBaseException.unsupported("filter:" + filter.getClass().getSimpleName());
        }
    }

    private VectorHit toVectorHit(JsonNode p) {
        JsonNode payload = p.path("payload");
        Map<String, String> metadata = extractMetadata(payload);
        String text = payload.path("_text").isMissingNode() ? "" : payload.path("_text").asText("");
        String docId = payload.path("_docId").isMissingNode() ? p.path("id").asText("") : payload.path("_docId").asText();
        // Qdrant 建库固定 distance: Cosine，返回的 score 原生即为余弦相似度，无需换算（§4.6）。
        float score = (float) p.path("score").asDouble(0.0);
        return new VectorHit(docId, score, metadata, text);
    }

    private VectorRecord toVectorRecord(String kbId, JsonNode p) {
        JsonNode payload = p.path("payload");
        Map<String, String> metadata = extractMetadata(payload);
        String text = payload.path("_text").isMissingNode() ? "" : payload.path("_text").asText("");
        String docId = payload.path("_docId").isMissingNode() ? p.path("id").asText("") : payload.path("_docId").asText();
        float[] vector = extractVector(p.path("vector"));
        return new VectorRecord(kbId, docId, vector, metadata, text);
    }

    private Map<String, String> extractMetadata(JsonNode payload) {
        Map<String, String> metadata = new HashMap<>();
        Iterator<String> fields = payload.fieldNames();
        while (fields.hasNext()) {
            String field = fields.next();
            if (field.equals("_text") || field.equals("_docId")) continue;
            metadata.put(field, payload.path(field).asText(""));
        }
        return metadata;
    }

    private float[] extractVector(JsonNode vectorNode) {
        if (vectorNode == null || !vectorNode.isArray()) return new float[0];
        float[] result = new float[vectorNode.size()];
        for (int i = 0; i < result.length; i++) {
            result[i] = (float) vectorNode.get(i).asDouble();
        }
        return result;
    }

    private int parseCollectionDimension(String body) throws KnowledgeBaseException {
        JsonNode root = parseJson(body);
        JsonNode vectors = root.path("result").path("config").path("params").path("vectors");
        if (vectors.has("size")) {
            return vectors.path("size").asInt(0);
        }
        return 0;
    }

    private JsonNode parseJson(String text) throws KnowledgeBaseException {
        try {
            return MAPPER.readTree(text);
        } catch (Exception e) {
            throw new KnowledgeBaseException("parse_error", "解析 Qdrant 响应失败: " + e.getMessage(), false, e);
        }
    }

    private KnowledgeBaseException mapError(Response response) throws KnowledgeBaseException {
        String body = readBodyText(response);
        String message = extractErrorMessage(body);
        int code = response.code();
        if (code == 401 || code == 403) {
            return new KnowledgeBaseException("store_auth_failed",
                    "Qdrant 鉴权失败 (HTTP " + code + "): " + (message.isBlank() ? preview(body) : message), false);
        }
        boolean retryable = code >= 500;
        return new KnowledgeBaseException("store_http_" + code,
                "Qdrant HTTP " + code + ": " + (message.isBlank() ? preview(body) : message), retryable);
    }

    private String extractErrorMessage(String body) {
        try {
            JsonNode root = MAPPER.readTree(body);
            JsonNode error = root.path("status").path("error");
            return error.isMissingNode() ? "" : error.asText("");
        } catch (Exception e) {
            return "";
        }
    }
}
