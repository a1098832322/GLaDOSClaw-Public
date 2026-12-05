package com.zl.ai.gladosclaw.knowledge;

/**
 * 向量化（Embedding）配置。唯一协议：OpenAI 兼容 {@code POST /v1/embeddings}。
 */
public class EmbeddingConfig {

    public static final String PROTOCOL_OPENAI_COMPATIBLE = "openai-compatible";

    private String protocol = PROTOCOL_OPENAI_COMPATIBLE;
    private String baseUrl = "";
    private String apiKey = "";
    private String model = "";
    /** 显式指定维度；省略（0）则首次调用自动探测并缓存。 */
    private int dimension = 0;

    public String getProtocol() { return protocol; }
    public void setProtocol(String protocol) { this.protocol = protocol == null ? PROTOCOL_OPENAI_COMPATIBLE : protocol; }

    public String getBaseUrl() { return baseUrl; }
    public void setBaseUrl(String baseUrl) { this.baseUrl = baseUrl == null ? "" : baseUrl; }

    public String getApiKey() { return apiKey; }
    public void setApiKey(String apiKey) { this.apiKey = apiKey == null ? "" : apiKey; }

    public String getModel() { return model; }
    public void setModel(String model) { this.model = model == null ? "" : model; }

    public int getDimension() { return dimension; }
    public void setDimension(int dimension) { this.dimension = dimension; }

    public boolean isConfigured() {
        return baseUrl != null && !baseUrl.isBlank() && model != null && !model.isBlank();
    }
}
