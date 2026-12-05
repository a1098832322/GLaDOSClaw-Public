package com.zl.ai.gladosclaw.knowledge;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 向量库连接配置。类型由 {@code type} 字符串区分，具体支持哪些类型见
 * {@link com.zl.ai.gladosclaw.knowledge.adapter.VectorStoreAdapters}。
 *
 * <p>{@code type} 用字符串而非 enum：未知值在反序列化时不会报错，留给
 * {@link com.zl.ai.gladosclaw.config.Config#validate()} 统一拒绝，不在模型层炸配置。</p>
 *
 * <p>{@code options}（§4.9）：各家向量库私有的扩展配置（如 Milvus 的 database 名、
 * ES 的 index 模板），key 对应描述符 {@code StoreFieldSpec.key()} 里 {@code "options."}
 * 前缀去掉后的部分。旧配置没有这个字段，反序列化时为 {@code null}，getter 兜底返回
 * 空 map，保持向后兼容。</p>
 */
public class VectorStoreConfig {

    /** No vector index: the local keyword track is the default. */
    public static final String TYPE_NONE = "none";
    /** Reserved local vector index type for the optional embedded track. */
    public static final String TYPE_EMBEDDED = "embedded";
    public static final String TYPE_QDRANT = "qdrant";

    private String type = TYPE_NONE;
    private String url = "";
    private String apiKey = "";
    /** 集合名前缀，避免多实例共用同一 Qdrant 时集合名冲突；可留空。 */
    private String collectionPrefix = "";
    private Map<String, String> options;

    public String getType() { return type; }
    public void setType(String type) { this.type = type == null || type.isBlank() ? TYPE_NONE : type; }

    public String getUrl() { return url; }
    public void setUrl(String url) { this.url = url == null ? "" : url; }

    public String getApiKey() { return apiKey; }
    public void setApiKey(String apiKey) { this.apiKey = apiKey == null ? "" : apiKey; }

    public String getCollectionPrefix() { return collectionPrefix; }
    public void setCollectionPrefix(String collectionPrefix) { this.collectionPrefix = collectionPrefix == null ? "" : collectionPrefix; }

    /** 旧配置反序列化后该字段为 null，这里兜底成空 map，调用方不需要判空。 */
    public Map<String, String> getOptions() {
        return options == null ? Map.of() : options;
    }

    public void setOptions(Map<String, String> options) {
        this.options = options == null ? null : new LinkedHashMap<>(options);
    }

    /** none/embedded are local configurations and need no URL. */
    public boolean isConfigured() {
        return TYPE_NONE.equalsIgnoreCase(type) || TYPE_EMBEDDED.equalsIgnoreCase(type)
                || (url != null && !url.isBlank());
    }

    /** Whether an external vector service is configured (none/embedded are local modes). */
    public boolean isRemoteConfigured() {
        return !TYPE_NONE.equalsIgnoreCase(type) && !TYPE_EMBEDDED.equalsIgnoreCase(type)
                && url != null && !url.isBlank();
    }
}
