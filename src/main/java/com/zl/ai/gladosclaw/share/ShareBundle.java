package com.zl.ai.gladosclaw.share;

import com.fasterxml.jackson.databind.JsonNode;
import com.zl.ai.gladosclaw.web.WebUtils;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 明文 payload（设计 §3.2）：providers / models / knowledgeBase.store /
 * knowledgeBase.embedding / environment。
 *
 * <p>解析走 <b>白名单</b>：顶层与 knowledgeBase 下只认 {@link ShareValidation} 里的键，
 * 出现任何其它键（agent、gateway、team、chunking…）抛 {@code SHARE_UNKNOWN_SECTION}
 * 拒绝整个包（设计 §1 失败语义）。</p>
 *
 * <p>providers/models 保留原始 JSON 节点而非映射 POJO：字段搬运交给 Jackson
 * 反序列化（`ProvidersConfig.ProviderConfig` / `ModelsConfig.ModelDefinition`），
 * 避免手工搬字段漏字段。这里只额外抽出 name/id/provider 等决策需要的关键字。</p>
 */
public class ShareBundle {

    private final int schema;
    private final String createdAt;
    private final String label;
    private final boolean includesSecrets;
    private final JsonNode producers;
    private final List<JsonNode> providers;
    private final List<JsonNode> models;
    private final JsonNode store;
    private final JsonNode embedding;
    private final JsonNode environment;

    private ShareBundle(int schema, String createdAt, String label, boolean includesSecrets,
                        JsonNode producers, List<JsonNode> providers, List<JsonNode> models,
                        JsonNode store, JsonNode embedding, JsonNode environment) {
        this.schema = schema;
        this.createdAt = createdAt;
        this.label = label;
        this.includesSecrets = includesSecrets;
        this.producers = producers;
        this.providers = providers;
        this.models = models;
        this.store = store;
        this.embedding = embedding;
        this.environment = environment;
    }

    // ==================== 解析（白名单） ====================

    public static ShareBundle parse(String plaintext, com.fasterxml.jackson.databind.ObjectMapper mapper) {
        JsonNode root;
        try {
            root = mapper.readTree(plaintext);
        } catch (Exception e) {
            throw new ShareValidation.ShareException(ShareValidation.ERR_MALFORMED, "分享文件格式不正确");
        }
        if (root == null || !root.isObject()) {
            throw new ShareValidation.ShareException(ShareValidation.ERR_MALFORMED, "分享文件格式不正确");
        }

        // 顶层白名单
        for (Iterator<String> it = root.fieldNames(); it.hasNext(); ) {
            String key = it.next();
            if (!ShareValidation.BUNDLE_KEYS.contains(key)) {
                throw new ShareValidation.ShareException(ShareValidation.ERR_UNKNOWN_SECTION,
                        "分享文件包含不受支持的配置项");
            }
        }

        int schema = root.path("schema").asInt(1);
        if (schema != 1) {
            throw new ShareValidation.ShareException(ShareValidation.ERR_VERSION_UNSUPPORTED,
                    "分享文件版本不受支持，请升级 GLaDOS");
        }

        String label = null;
        if (root.has("label") && root.get("label").isTextual()) {
            label = ShareValidation.truncateLabel(root.get("label").asText());
        }

        // providers
        List<JsonNode> providers = new ArrayList<>();
        if (root.has("providers")) {
            JsonNode node = root.get("providers");
            if (!node.isArray()) {
                throw invalid("providers");
            }
            ShareValidation.checkCount(node.size(), ShareValidation.MAX_PROVIDERS, "providers");
            for (JsonNode item : node) {
                if (!item.isObject() || !item.has("name") || !item.get("name").isTextual()) {
                    throw invalid("providers[].name");
                }
                String name = item.get("name").asText();
                ShareValidation.checkProviderName(name, "providers[].name");
                if (item.has("apiKey") && item.get("apiKey").isTextual()
                        && WebUtils.isSecretMasked(item.get("apiKey").asText())) {
                    throw invalid("providers[].apiKey");
                }
                providers.add(item);
            }
        }

        // models
        List<JsonNode> models = new ArrayList<>();
        if (root.has("models")) {
            JsonNode node = root.get("models");
            if (!node.isArray()) {
                throw invalid("models");
            }
            ShareValidation.checkCount(node.size(), ShareValidation.MAX_MODELS, "models");
            Set<String> ids = new LinkedHashSet<>();
            for (JsonNode item : node) {
                if (!item.isObject() || !item.has("id") || !item.get("id").isTextual()
                        || !item.has("provider") || !item.get("provider").isTextual()) {
                    throw invalid("models[].id/provider");
                }
                String id = item.get("id").asText();
                ShareValidation.checkModelId(id);
                if (!ids.add(id)) {
                    throw invalid("models[].id 重复");
                }
                models.add(item);
            }
        }

        // knowledgeBase（白名单：只允许 store / embedding）
        JsonNode store = null;
        JsonNode embedding = null;
        if (root.has("knowledgeBase")) {
            JsonNode kb = root.get("knowledgeBase");
            if (!kb.isObject()) {
                throw invalid("knowledgeBase");
            }
            for (Iterator<String> it = kb.fieldNames(); it.hasNext(); ) {
                String key = it.next();
                if (!ShareValidation.KNOWLEDGE_BASE_KEYS.contains(key)) {
                    throw new ShareValidation.ShareException(ShareValidation.ERR_UNKNOWN_SECTION,
                            "分享文件包含不受支持的配置项");
                }
            }
            store = kb.get("store");
            embedding = kb.get("embedding");
            validateStore(store);
            validateEmbedding(embedding);
        }

        JsonNode environment = null;
        if (root.has("environment")) {
            environment = root.get("environment");
            if (!environment.isObject()) throw invalid("environment");
        }

        // 通用字符串长度扫描（所有文本叶子，apiKey 上限单独收紧）
        scanStringLengths(root, "providers");
        scanStringLengths(root, "models");
        if (store != null) scanStringLengths(store, "knowledgeBase.store");
        if (embedding != null) scanStringLengths(embedding, "knowledgeBase.embedding");
        if (environment != null) scanStringLengths(environment, "environment");

        return new ShareBundle(schema,
                root.has("createdAt") && root.get("createdAt").isTextual()
                        ? root.get("createdAt").asText() : null,
                label,
                root.path("includesSecrets").asBoolean(true),
                root.get("producers"),
                providers, models, store, embedding, environment);
    }

    private static void validateStore(JsonNode store) {
        if (store == null || store.isNull()) return;
        if (!store.isObject() || !store.has("type") || !store.get("type").isTextual()) {
            throw invalid("knowledgeBase.store.type");
        }
        String type = store.get("type").asText();
        if (com.zl.ai.gladosclaw.knowledge.adapter.VectorStoreAdapters.find(type).isEmpty()) {
            throw new ShareValidation.ShareException(ShareValidation.ERR_INVALID_VALUE,
                    "分享文件中的配置值不合法：knowledgeBase.store.type");
        }
        if (store.has("apiKey") && store.get("apiKey").isTextual()
                && WebUtils.isSecretMasked(store.get("apiKey").asText())) {
            throw new ShareValidation.ShareException(ShareValidation.ERR_INVALID_VALUE,
                    "分享文件中的配置值不合法：knowledgeBase.store.apiKey");
        }
    }

    private static void validateEmbedding(JsonNode embedding) {
        if (embedding == null || embedding.isNull()) return;
        if (!embedding.isObject()) {
            throw invalid("knowledgeBase.embedding");
        }
        if (embedding.has("apiKey") && embedding.get("apiKey").isTextual()
                && WebUtils.isSecretMasked(embedding.get("apiKey").asText())) {
            throw new ShareValidation.ShareException(ShareValidation.ERR_INVALID_VALUE,
                    "分享文件中的配置值不合法：knowledgeBase.embedding.apiKey");
        }
    }

    /** 递归扫描文本叶子长度（apiKey 上限单独收紧，设计 §3.4）。 */
    private static void scanStringLengths(JsonNode node, String field) {
        if (node == null) return;
        if (node.isTextual()) {
            boolean apiKeyField = field.endsWith(".apiKey");
            ShareValidation.checkStringLength(node.asText(),
                    apiKeyField ? ShareValidation.MAX_API_KEY_LENGTH : ShareValidation.MAX_STRING_LENGTH,
                    field);
        } else if (node.isObject()) {
            node.fields().forEachRemaining(e -> scanStringLengths(e.getValue(), field + "." + e.getKey()));
        } else if (node.isArray()) {
            int i = 0;
            for (JsonNode item : node) {
                scanStringLengths(item, field + "[" + (i++) + "]");
            }
        }
    }

    private static ShareValidation.ShareException invalid(String field) {
        return new ShareValidation.ShareException(ShareValidation.ERR_INVALID_VALUE,
                "分享文件中的配置值不合法：" + field);
    }

    // ==================== 便捷访问 ====================

    /** provider 名集合（包内）。 */
    public Set<String> providerNames() {
        Set<String> names = new LinkedHashSet<>();
        for (JsonNode p : providers) names.add(p.get("name").asText());
        return names;
    }

    /** 包内某 provider 下的模型 ID 列表。 */
    public List<String> modelIdsFor(String providerName) {
        List<String> ids = new ArrayList<>();
        for (JsonNode m : models) {
            if (providerName.equals(m.get("provider").asText())) ids.add(m.get("id").asText());
        }
        return ids;
    }

    public String findProviderApiKey(String providerName) {
        for (JsonNode p : providers) {
            if (providerName.equals(p.get("name").asText())
                    && p.has("apiKey") && p.get("apiKey").isTextual()) {
                return p.get("apiKey").asText();
            }
        }
        return null;
    }

    // ==================== getter ====================

    public int schema() { return schema; }
    public String createdAt() { return createdAt; }
    public String label() { return label; }
    public boolean includesSecrets() { return includesSecrets; }
    public JsonNode producers() { return producers; }
    public List<JsonNode> providers() { return providers; }
    public List<JsonNode> models() { return models; }
    public JsonNode store() { return store; }
    public JsonNode embedding() { return embedding; }
    public JsonNode environment() { return environment; }
}
