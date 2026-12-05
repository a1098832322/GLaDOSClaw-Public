package com.zl.ai.gladosclaw.knowledge.embedding;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.zl.ai.gladosclaw.knowledge.EmbeddingConfig;
import com.zl.ai.gladosclaw.knowledge.KnowledgeBaseException;
import com.zl.ai.gladosclaw.logger.GladosClawLogger;
import okhttp3.Request;
import okhttp3.Response;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static com.zl.ai.gladosclaw.knowledge.adapter.VectorStoreAdapterSupport.*;

/**
 * OpenAI 兼容 Embedding 实现：唯一协议，覆盖 OpenAI / 阿里云百炼 / 智谱 / 硅基流动 /
 * Ollama / vLLM / LM Studio 等所有暴露 {@code POST /v1/embeddings} 的服务。
 */
public class OpenAiCompatibleEmbeddingProvider implements EmbeddingProvider {

    private static final GladosClawLogger logger = GladosClawLogger.getLogger("knowledge.embedding");

    private final EmbeddingConfig config;
    private volatile int cachedDimension = 0;

    public OpenAiCompatibleEmbeddingProvider(EmbeddingConfig config) {
        this.config = config;
    }

    @Override
    public String protocol() {
        return EmbeddingConfig.PROTOCOL_OPENAI_COMPATIBLE;
    }

    @Override
    public List<float[]> embed(List<String> texts) throws KnowledgeBaseException {
        if (texts == null || texts.isEmpty()) {
            return List.of();
        }

        ObjectNode body = MAPPER.createObjectNode();
        body.put("model", config.getModel());
        ArrayNode input = body.putArray("input");
        texts.forEach(input::add);

        Request request = new Request.Builder()
                .url(joinUrl(config.getBaseUrl(), "/embeddings"))
                .post(jsonBody(body))
                .headers(authHeaders())
                .build();

        try (Response response = execute(request)) {
            if (!response.isSuccessful()) {
                throw mapError(response);
            }
            JsonNode root = parseJson(readBodyText(response));
            return extractOrderedEmbeddings(root, texts.size());
        }
    }

    @Override
    public int dimension() throws KnowledgeBaseException {
        if (config.getDimension() > 0) {
            return config.getDimension();
        }
        int cached = cachedDimension;
        if (cached > 0) {
            return cached;
        }
        List<float[]> probe = embed(List.of("dimension probe"));
        if (probe.isEmpty()) {
            throw new KnowledgeBaseException("embedding_dimension_probe_failed",
                    "无法探测 embedding 维度：服务返回空结果", true);
        }
        cachedDimension = probe.get(0).length;
        return cachedDimension;
    }

    @Override
    public void validate() {
        try {
            dimension();
        } catch (KnowledgeBaseException e) {
            logger.warn("Embedding provider validation failed (non-fatal at startup)",
                    Map.of("endpoint", safeEndpoint(config.getBaseUrl()), "error", e.getMessage()));
        }
    }

    // ==================== 内部辅助 ====================

    private okhttp3.Headers authHeaders() {
        okhttp3.Headers.Builder builder = new okhttp3.Headers.Builder();
        builder.add("Content-Type", "application/json");
        if (config.getApiKey() != null && !config.getApiKey().isBlank()) {
            builder.add("Authorization", "Bearer " + config.getApiKey());
        }
        return builder.build();
    }

    /** 响应 data[] 按 index 字段显式排序还原顺序，不假设数组天然有序。 */
    private List<float[]> extractOrderedEmbeddings(JsonNode root, int expectedCount) throws KnowledgeBaseException {
        JsonNode data = root.path("data");
        if (!data.isArray()) {
            throw new KnowledgeBaseException("embedding_bad_response", "embedding 响应缺少 data 数组", false);
        }
        float[][] ordered = new float[expectedCount][];
        for (JsonNode item : data) {
            int index = item.path("index").asInt(-1);
            JsonNode embeddingNode = item.path("embedding");
            if (index < 0 || index >= expectedCount || !embeddingNode.isArray()) {
                continue;
            }
            float[] vector = new float[embeddingNode.size()];
            for (int i = 0; i < vector.length; i++) {
                vector[i] = (float) embeddingNode.get(i).asDouble();
            }
            ordered[index] = vector;
        }
        List<float[]> result = new ArrayList<>(expectedCount);
        for (int i = 0; i < expectedCount; i++) {
            if (ordered[i] == null) {
                throw new KnowledgeBaseException("embedding_bad_response",
                        "embedding 响应缺少 index=" + i + " 的结果", false);
            }
            result.add(ordered[i]);
        }
        return result;
    }

    private JsonNode parseJson(String text) throws KnowledgeBaseException {
        try {
            return MAPPER.readTree(text);
        } catch (Exception e) {
            throw new KnowledgeBaseException("parse_error", "解析 embedding 响应失败: " + e.getMessage(), false, e);
        }
    }

    private KnowledgeBaseException mapError(Response response) throws KnowledgeBaseException {
        String body = readBodyText(response);
        boolean retryable = response.code() >= 500;
        return new KnowledgeBaseException("embedding_http_" + response.code(),
                "Embedding 服务 HTTP " + response.code() + ": " + preview(body), retryable);
    }
}
