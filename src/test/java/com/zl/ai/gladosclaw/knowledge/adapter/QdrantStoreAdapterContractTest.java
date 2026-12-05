package com.zl.ai.gladosclaw.knowledge.adapter;

import com.zl.ai.gladosclaw.knowledge.VectorHit;
import com.zl.ai.gladosclaw.knowledge.VectorStoreConfig;
import org.junit.jupiter.api.DisplayName;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URISyntaxException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Objects;

/**
 * {@link QdrantStoreAdapter} 对 {@link AbstractVectorStoreContractTest} 通用契约矩阵
 * 的具体实现（架构设计 §7.1 + Appendix C）。报文样本取自 Qdrant 官方 REST 响应格式，
 * 落盘在 {@code src/test/resources/vector-store/qdrant/}，便于其余厂商的契约测试
 * 对照同一套用例补自己的样本文件。
 *
 * <p>厂商私有的请求/响应形状断言（method/path/body 细节、UUID 确定性等）已经在
 * {@link QdrantStoreAdapterTest} 里覆盖，本类不重复，只负责跑通用契约矩阵。</p>
 */
@DisplayName("QdrantStoreAdapter 通用契约矩阵")
class QdrantStoreAdapterContractTest extends AbstractVectorStoreContractTest {

    private static String fixture(String name) {
        try {
            Path path = Path.of(Objects.requireNonNull(
                    QdrantStoreAdapterContractTest.class.getResource("/vector-store/qdrant/" + name)).toURI());
            return Files.readString(path, StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        } catch (URISyntaxException e) {
            throw new IllegalStateException(e);
        }
    }

    @Override
    protected VectorStoreAdapter newAdapter() {
        return newAdapter("");
    }

    @Override
    protected VectorStoreAdapter newAdapter(String collectionPrefix) {
        QdrantStoreAdapter adapter = new QdrantStoreAdapter();
        VectorStoreConfig cfg = new VectorStoreConfig();
        cfg.setUrl(baseUrl);
        cfg.setApiKey("qdrant-secret-key");
        cfg.setCollectionPrefix(collectionPrefix);
        adapter.initialize(cfg);
        return adapter;
    }

    @Override
    protected void scriptEnsureCollectionCreateSucceeds(int dimension) {
        respondToMethod("GET", 404, fixture("collection-not-found.json"));
        respondToMethod("PUT", 200, fixture("create-collection-ok.json"));
    }

    @Override
    protected void scriptEnsureCollectionDimensionMismatch(int existingDimension) {
        String body = fixture("get-collection-info.json").replace("1536", String.valueOf(existingDimension));
        respondToMethod("GET", 200, body);
    }

    @Override
    protected void scriptEnsureCollectionDimensionMatches(String kbId, int dimension) {
        String body = fixture("get-collection-info.json").replace("1536", String.valueOf(dimension));
        respondToMethod("GET", 200, body);
        // 已存在集合的归属校验会 fetch 哨兵（POST /points）：回放一条属于 kbId 的哨兵记录，
        // 证明这个集合确实是本系统管理的，否则会被判成"撞上了外部集合"而拒绝接管。
        respondToMethod("POST", 200, "{\"result\":[{\"id\":\"550e8400-e29b-41d4-a716-4466554400ff\","
                + "\"vector\":[1.0],\"payload\":{\"_docId\":\"__glados_kb_meta__\",\"_kbId\":\""
                + kbId + "\"}}],\"status\":\"ok\",\"time\":0.001}");
    }

    @Override
    protected void scriptGoldenCosineSamples() {
        respondToMethod("POST", 200, fixture("search-golden-cosine.json"));
    }

    @Override
    protected void scriptAuthFailure() {
        respondToMethod("GET", 401, fixture("auth-failed.json"));
    }

    @Override
    protected void scriptServerError() {
        respondDefault(503, fixture("server-error.json"));
    }

    @Override
    protected void scriptSearchWithFilter() {
        respondToMethod("POST", 200, fixture("search-empty.json"));
    }

    @Override
    protected List<VectorHit> doSearch(VectorStoreAdapter adapter, StoreCollection collection,
                                        float[] query, int topK, VectorFilter filter)
            throws com.zl.ai.gladosclaw.knowledge.KnowledgeBaseException {
        return adapter.search(collection, query, topK, filter);
    }

    @Override
    protected StoreCollection anyCollection(String kbId, int dimension) {
        return new StoreCollection(kbId, "kb-golden", null, dimension);
    }

    @Override
    protected String defaultSuccessBody() {
        return "{\"result\":true,\"status\":\"ok\",\"time\":0.001}";
    }
}
