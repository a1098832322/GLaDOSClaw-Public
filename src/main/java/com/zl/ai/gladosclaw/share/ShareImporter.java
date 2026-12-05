package com.zl.ai.gladosclaw.share;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.zl.ai.gladosclaw.config.Config;
import com.zl.ai.gladosclaw.config.ConfigLoader;
import com.zl.ai.gladosclaw.config.AgentConfig;
import com.zl.ai.gladosclaw.config.ExternalServicesConfig;
import com.zl.ai.gladosclaw.config.MarketplaceConfig;
import com.zl.ai.gladosclaw.config.ModelReferenceGuard;
import com.zl.ai.gladosclaw.config.ModelsConfig;
import com.zl.ai.gladosclaw.config.ProvidersConfig;
import com.zl.ai.gladosclaw.config.UpdateConfig;
import com.zl.ai.gladosclaw.knowledge.EmbeddingConfig;
import com.zl.ai.gladosclaw.knowledge.KnowledgeBaseConfig;
import com.zl.ai.gladosclaw.knowledge.VectorStoreConfig;
import com.zl.ai.gladosclaw.web.WebUtils;

import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 依据决策把 {@link ShareBundle} 合并进本机 {@link Config}（设计 §7.3）。
 *
 * <p>安全契约：</p>
 * <ul>
 *   <li>冲突项默认 {@code skip}，覆盖与重命名必须是显式决策；</li>
 *   <li>掩码值不可写入配置；</li>
 *   <li>先快照、再应用、再校验、最后 strict 落盘；任何一步失败都回滚到快照；</li>
 *   <li>全程不发起任何出站请求。</li>
 * </ul>
 */
public class ShareImporter {

    private static final ObjectMapper IMPORT_MAPPER = new ObjectMapper()
            .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);

    /** 决策动作。 */
    public static final String SKIP = "skip";
    public static final String OVERWRITE = "overwrite";
    public static final String RENAME_PREFIX = "rename:";

    private final ObjectMapper mapper;

    public ShareImporter(ObjectMapper mapper) {
        this.mapper = mapper;
    }

    /** 导入结果摘要（不含任何密钥材料）。 */
    public record Result(
            int providersAdded,
            int providersUpdated,
            int providersSkipped,
            int modelsAdded,
            int modelsUpdated,
            int modelsSkipped,
            boolean storeApplied,
            boolean embeddingApplied,
            boolean environmentApplied,
            List<String> notes) {

        public Result(int providersAdded, int providersUpdated, int providersSkipped,
                      int modelsAdded, int modelsUpdated, int modelsSkipped,
                      boolean storeApplied, boolean embeddingApplied, List<String> notes) {
            this(providersAdded, providersUpdated, providersSkipped,
                    modelsAdded, modelsUpdated, modelsSkipped,
                    storeApplied, embeddingApplied, false, notes);
        }
    }

    /**
     * 应用导入。失败时内存配置回滚到导入前，磁盘不动。
     *
     * @param configPath 配置路径（调用方传入，便于测试与会话内覆盖）
     */
    public Result apply(Config config, String configPath, ShareBundle bundle,
                        Map<String, String> decisions) {
        Map<String, String> safeDecisions = decisions == null ? Map.of() : decisions;

        // 1) 快照（按 section，Config 对象本身由调用方持有 final 引用）
        String providersSnapshot = writeSnapshot(config.getProviders());
        String modelsSnapshot = writeSnapshot(config.getModels());
        String kbSnapshot = writeSnapshot(config.getKnowledgeBase());
        String agentSnapshot = writeSnapshot(config.getAgent());
        String updateSnapshot = writeSnapshot(config.getUpdate());
        String marketplaceSnapshot = writeSnapshot(config.getMarketplace());
        String externalServicesSnapshot = writeSnapshot(config.getExternalServices());
        Set<String> danglingBefore = danglingReferences(config);

        try {
            Result result = merge(config, bundle, safeDecisions);

            // 2) 校验（不信任 inspect 阶段结果）
            config.validate().ifPresent(error -> {
                throw new ShareValidation.ShareException(ShareValidation.ERR_INVALID_VALUE,
                        "导入后的配置未通过校验：" + error);
            });
            config.isolationViolation().ifPresent(violation -> {
                throw new ShareValidation.ShareException(ShareValidation.ERR_INVALID_VALUE,
                        "导入后的配置违反用户隔离不变量：" + violation);
            });
            verifyNoDanglingReferences(config, danglingBefore);

            // 3) strict 落盘：写失败必须抛，不能吞
            try {
                ConfigLoader.save(configPath, config);
            } catch (IOException e) {
                throw new ShareValidation.ShareException(ShareValidation.ERR_WRITE_FAILED,
                        "配置写入失败，已回滚");
            }
            return result;
        } catch (RuntimeException e) {
            rollback(config, providersSnapshot, modelsSnapshot, kbSnapshot,
                    agentSnapshot, updateSnapshot, marketplaceSnapshot, externalServicesSnapshot);
            throw e;
        }
    }

    // ==================== 合并 ====================

    private Result merge(Config config, ShareBundle bundle, Map<String, String> decisions) {
        int providersAdded = 0, providersUpdated = 0, providersSkipped = 0;
        int modelsAdded = 0, modelsUpdated = 0, modelsSkipped = 0;
        boolean storeApplied = false, embeddingApplied = false;
        boolean environmentApplied = false;
        List<String> notes = new ArrayList<>();

        // 包内 provider 原始名 → 最终名（rename 后模型引用要跟着改）
        Map<String, String> finalProviderNames = new LinkedHashMap<>();

        for (JsonNode providerNode : bundle.providers()) {
            String name = providerNode.get("name").asText();
            boolean exists = config.getProviders().getByName(name) != null;
            String decision = decisions.getOrDefault(
                    ShareValidation.DECISION_PROVIDER + name, SKIP);
            String action = actionOf(decision);

            if (exists && SKIP.equals(action)) {
                providersSkipped++;
                finalProviderNames.put(name, name);
                continue;
            }

            String targetName = name;
            if (RENAME_PREFIX.equals(action)) {
                targetName = decision.substring(RENAME_PREFIX.length());
                if (!ShareValidation.isValidProviderName(targetName)) {
                    throw new ShareValidation.ShareException(ShareValidation.ERR_INVALID_VALUE,
                            "重命名目标不合法：" + targetName);
                }
                if (config.getProviders().getByName(targetName) != null
                        || bundle.providerNames().contains(targetName)) {
                    throw new ShareValidation.ShareException(ShareValidation.ERR_INVALID_VALUE,
                            "重命名目标已存在：" + targetName);
                }
            } else if (OVERWRITE.equals(action) && !exists) {
                // 本地不存在时 overwrite 等价于新增；不报错，保持幂等
                targetName = name;
            }

            ProvidersConfig.ProviderConfig merged = toProviderConfig(providerNode, name);
            boolean wasExisting = config.getProviders().getByName(targetName) != null;
            config.getProviders().addProvider(targetName, merged);
            finalProviderNames.put(name, targetName);
            if (wasExisting) providersUpdated++; else providersAdded++;
        }

        for (JsonNode modelNode : bundle.models()) {
            String id = modelNode.get("id").asText();
            String originalProvider = modelNode.get("provider").asText();
            String provider = finalProviderNames.getOrDefault(originalProvider, originalProvider);

            // provider 未随包导入且本地也不存在 → 模型无效，跳过
            if (config.getProviders().getByName(provider) == null) {
                modelsSkipped++;
                notes.add("模型 " + id + " 引用的提供商 " + provider + " 不存在，已跳过。");
                continue;
            }

            boolean exists = config.getModels().getDefinitions().containsKey(id);
            String decision = decisions.getOrDefault(
                    ShareValidation.DECISION_MODEL + id, SKIP);
            String action = actionOf(decision);

            if (exists && SKIP.equals(action)) {
                modelsSkipped++;
                continue;
            }

            String targetId = id;
            if (RENAME_PREFIX.equals(action)) {
                targetId = decision.substring(RENAME_PREFIX.length());
                if (targetId.isBlank() || targetId.length() > ShareValidation.MAX_STRING_LENGTH) {
                    throw new ShareValidation.ShareException(ShareValidation.ERR_INVALID_VALUE,
                            "重命名目标不合法：" + targetId);
                }
                if (config.getModels().getDefinitions().containsKey(targetId)) {
                    throw new ShareValidation.ShareException(ShareValidation.ERR_INVALID_VALUE,
                            "重命名目标已存在：" + targetId);
                }
                // 本机若仍有字段引用旧模型 ID，重命名会留下悬挂引用 → 拒绝
                List<ModelReferenceGuard.Reference> refs =
                        ModelReferenceGuard.referencesToModel(config, id);
                if (!refs.isEmpty()) {
                    throw new ShareValidation.ShareException(ShareValidation.ERR_INVALID_VALUE,
                            "模型 " + id + " 仍被以下配置引用，无法重命名：" + ModelReferenceGuard.describeAll(refs));
                }
            }

            ModelsConfig.ModelDefinition definition = toModelDefinition(modelNode, provider);
            if (definition == null) {
                modelsSkipped++;
                continue;
            }
            boolean wasExisting = config.getModels().getDefinitions().containsKey(targetId);
            config.getModels().getDefinitions().put(targetId, definition);
            if (wasExisting) modelsUpdated++; else modelsAdded++;
        }

        // 知识库：本地未配置 → 新增；已配置 → 默认 skip，overwrite 才应用
        KnowledgeBaseConfig kb = config.getKnowledgeBase();
        if (bundle.store() != null) {
            String decision = actionOf(decisions.getOrDefault(ShareValidation.DECISION_KB_STORE, SKIP));
            boolean localConfigured = kb.getStore().isRemoteConfigured();
            if (!localConfigured || OVERWRITE.equals(decision)) {
                JsonNode store = bundle.store();
                VectorStoreConfig target = new VectorStoreConfig();
                target.setType(store.path("type").asText(VectorStoreConfig.TYPE_QDRANT));
                target.setUrl(store.path("url").asText(""));
                if (store.has("apiKey") && store.get("apiKey").isTextual()) {
                    target.setApiKey(store.get("apiKey").asText());
                }
                target.setCollectionPrefix(store.path("collectionPrefix").asText(""));
                if (store.has("options") && store.get("options").isObject()) {
                    Map<String, String> options = new LinkedHashMap<>();
                    store.get("options").fields().forEachRemaining(e ->
                            options.put(e.getKey(), e.getValue().asText("")));
                    target.setOptions(options);
                }
                kb.setStore(target);
                storeApplied = true;
            }
        }
        if (bundle.embedding() != null) {
            String decision = actionOf(decisions.getOrDefault(ShareValidation.DECISION_KB_EMBEDDING, SKIP));
            boolean localConfigured = kb.getEmbedding().isConfigured();
            if (!localConfigured || OVERWRITE.equals(decision)) {
                JsonNode embedding = bundle.embedding();
                EmbeddingConfig target = kb.getEmbedding();
                target.setProtocol(embedding.path("protocol").asText(EmbeddingConfig.PROTOCOL_OPENAI_COMPATIBLE));
                target.setBaseUrl(embedding.path("baseUrl").asText(""));
                if (embedding.has("apiKey") && embedding.get("apiKey").isTextual()) {
                    target.setApiKey(embedding.get("apiKey").asText());
                }
                target.setModel(embedding.path("model").asText(""));
                target.setDimension(embedding.path("dimension").asInt(0));
                embeddingApplied = true;
            }
        }

        if (bundle.environment() != null) {
            String decision = actionOf(decisions.getOrDefault(ShareValidation.DECISION_ENVIRONMENT, SKIP));
            if (OVERWRITE.equals(decision)) {
                applyEnvironment(config, bundle.environment());
                environmentApplied = true;
            }
        }

        return new Result(providersAdded, providersUpdated, providersSkipped,
                modelsAdded, modelsUpdated, modelsSkipped,
                storeApplied, embeddingApplied, environmentApplied, notes);
    }

    /** 应用环境配置 section；模型、提供商和工作空间由导出端显式排除，不会被迁移覆盖。 */
    private void applyEnvironment(Config config, JsonNode environment) {
        try {
            if (environment.path("agent").isObject()) {
                ObjectNode merged = mapper.valueToTree(config.getAgent());
                merged.setAll((ObjectNode) environment.get("agent"));
                config.setAgent(IMPORT_MAPPER.treeToValue(merged, AgentConfig.class));
            }
            if (environment.path("update").isObject()) {
                ObjectNode merged = mapper.valueToTree(config.getUpdate());
                merged.setAll((ObjectNode) environment.get("update"));
                config.setUpdate(IMPORT_MAPPER.treeToValue(merged, UpdateConfig.class));
            }
            if (environment.path("marketplace").isObject()) {
                ObjectNode merged = mapper.valueToTree(config.getMarketplace());
                merged.setAll((ObjectNode) environment.get("marketplace"));
                config.setMarketplace(IMPORT_MAPPER.treeToValue(merged, MarketplaceConfig.class));
            }
            if (environment.path("externalServices").isObject()) {
                ObjectNode merged = mapper.valueToTree(config.getExternalServices());
                merged.setAll((ObjectNode) environment.get("externalServices"));
                config.setExternalServices(IMPORT_MAPPER.treeToValue(merged, ExternalServicesConfig.class));
            }
        } catch (Exception e) {
            throw new ShareValidation.ShareException(ShareValidation.ERR_INVALID_VALUE,
                    "分享文件中的环境配置值不合法");
        }
    }

    // ==================== 转换 ====================

    /** 把分享节点转成 ProviderConfig（去掉 name 之类的非配置字段）。 */
    private ProvidersConfig.ProviderConfig toProviderConfig(JsonNode node, String name) {
        ObjectNode copy = mapper.createObjectNode();
        node.fields().forEachRemaining(entry -> {
            if (!"name".equals(entry.getKey())) copy.set(entry.getKey(), entry.getValue());
        });
        try {
            ProvidersConfig.ProviderConfig config =
                    IMPORT_MAPPER.treeToValue(copy, ProvidersConfig.ProviderConfig.class);
            // 掩码值绝不可写入（设计 §7.4）
            if (config.getApiKey() != null && WebUtils.isSecretMasked(config.getApiKey())) {
                throw new ShareValidation.ShareException(ShareValidation.ERR_INVALID_VALUE,
                        "分享文件中的配置值不合法：providers.apiKey");
            }
            // 流式恢复字段同样先校验再落盘
            config.streamRecoveryViolation().ifPresent(violation -> {
                throw new ShareValidation.ShareException(ShareValidation.ERR_INVALID_VALUE,
                        "提供商 " + name + " 的流式恢复配置非法：" + violation);
            });
            return config;
        } catch (ShareValidation.ShareException e) {
            throw e;
        } catch (Exception e) {
            throw new ShareValidation.ShareException(ShareValidation.ERR_INVALID_VALUE,
                    "分享文件中的配置值不合法：providers." + name);
        }
    }

    /** 把分享节点转成 ModelDefinition（id 是 Map key，不属于对象字段）。 */
    private ModelsConfig.ModelDefinition toModelDefinition(JsonNode node, String provider) {
        ObjectNode copy = mapper.createObjectNode();
        node.fields().forEachRemaining(entry -> {
            if (!"id".equals(entry.getKey())) copy.set(entry.getKey(), entry.getValue());
        });
        copy.put("provider", provider);
        try {
            return IMPORT_MAPPER.treeToValue(copy, ModelsConfig.ModelDefinition.class);
        } catch (Exception e) {
            throw new ShareValidation.ShareException(ShareValidation.ERR_INVALID_VALUE,
                    "分享文件中的配置值不合法：models." + node.path("id").asText(""));
        }
    }

    // ==================== 校验与回滚 ====================

    /**
     * 导入不允许产生<b>新的</b>悬挂模型引用。
     *
     * <p>只比对导入前后的差集：历史上已存在的悬挂引用不应阻塞一次正常导入，
     * 但导入本身制造出来的必须拒绝。</p>
     */
    private void verifyNoDanglingReferences(Config config,
                                           Set<String> danglingBefore) {
        for (ModelReferenceGuard.Reference reference : ModelReferenceGuard.allReferences(config)) {
            if (config.getModels() == null || config.getModels().getDefinitions() == null) continue;
            if (config.getModels().getDefinitions().containsKey(reference.modelName())) continue;
            if (!danglingBefore.contains(reference.field() + "=" + reference.modelName())) {
                throw new ShareValidation.ShareException(ShareValidation.ERR_INVALID_VALUE,
                        "导入会产生悬挂的模型引用：" + reference.describe());
            }
        }
    }

    /** 当前配置里已经悬挂的引用（字段=模型名），用于 diff。 */
    private static Set<String> danglingReferences(Config config) {
        Set<String> dangling = new java.util.LinkedHashSet<>();
        if (config.getModels() == null || config.getModels().getDefinitions() == null) return dangling;
        for (ModelReferenceGuard.Reference reference : ModelReferenceGuard.allReferences(config)) {
            if (!config.getModels().getDefinitions().containsKey(reference.modelName())) {
                dangling.add(reference.field() + "=" + reference.modelName());
            }
        }
        return dangling;
    }

    private void rollback(Config config, String providersSnapshot, String modelsSnapshot,
                          String kbSnapshot, String agentSnapshot, String updateSnapshot,
                          String marketplaceSnapshot, String externalServicesSnapshot) {
        try {
            config.setProviders(IMPORT_MAPPER.readValue(providersSnapshot, ProvidersConfig.class));
            config.setModels(IMPORT_MAPPER.readValue(modelsSnapshot, ModelsConfig.class));
            config.setKnowledgeBase(IMPORT_MAPPER.readValue(kbSnapshot, KnowledgeBaseConfig.class));
            config.setAgent(IMPORT_MAPPER.readValue(agentSnapshot, AgentConfig.class));
            config.setUpdate(IMPORT_MAPPER.readValue(updateSnapshot, UpdateConfig.class));
            config.setMarketplace(IMPORT_MAPPER.readValue(marketplaceSnapshot, MarketplaceConfig.class));
            config.setExternalServices(IMPORT_MAPPER.readValue(externalServicesSnapshot, ExternalServicesConfig.class));
        } catch (Exception e) {
            // 回滚失败属于内部错误：不把快照内容写进日志（含明文 Key）
            org.slf4j.LoggerFactory.getLogger(ShareImporter.class)
                    .error("Failed to roll back share import; configuration may be inconsistent");
        }
    }

    private String writeSnapshot(Object section) {
        try {
            return mapper.writeValueAsString(section);
        } catch (Exception e) {
            throw new IllegalStateException("无法创建配置快照", e);
        }
    }

    private static String actionOf(String decision) {
        if (decision == null || decision.isBlank()) return SKIP;
        String value = decision.trim();
        if (value.startsWith(RENAME_PREFIX)) return RENAME_PREFIX;
        return value;
    }
}
