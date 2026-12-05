package com.zl.ai.gladosclaw.share;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.zl.ai.gladosclaw.config.Config;
import com.zl.ai.gladosclaw.config.AgentSecurityConfig;
import com.zl.ai.gladosclaw.config.ModelsConfig;
import com.zl.ai.gladosclaw.config.ProvidersConfig;
import com.zl.ai.gladosclaw.knowledge.EmbeddingConfig;
import com.zl.ai.gladosclaw.knowledge.KnowledgeBaseConfig;
import com.zl.ai.gladosclaw.knowledge.VectorStoreConfig;

import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * 从本机 {@link Config} 组装明文 {@link ShareBundle}（设计 §6.1）。
 *
 * <p>只取白名单 section。provider 的选择会自动带出其下的全部模型定义；
 * 额外模型必须能解析到包内或本机 provider，否则拒绝导出——
 * 避免生成一个导入侧必然判为 invalid 的包。</p>
 */
public class ShareExporter {

    private final ObjectMapper mapper;

    public ShareExporter(ObjectMapper mapper) {
        this.mapper = mapper;
    }

    /**
     * 组装 payload 的 JSON 节点。
     *
     * @return 明文 payload 节点（调用方随后交给 {@link ShareCipher#encrypt}）
     */
    public ObjectNode buildBundle(Config config, ShareSelection selection, String appVersion) {
        if (config == null || config.getProviders() == null) {
            throw new ShareValidation.ShareException(ShareValidation.ERR_INVALID_VALUE,
                    "本机没有可分享的提供商配置");
        }

        Set<String> selectedProviders = new LinkedHashSet<>();
        List<String> warnings = new ArrayList<>();
        if (selection != null && selection.providers() != null) {
            for (String name : selection.providers()) {
                if (name == null || name.isBlank()) continue;
                if (config.getProviders().getByName(name) == null) {
                    throw new ShareValidation.ShareException(ShareValidation.ERR_INVALID_VALUE,
                            "提供商不存在：" + name);
                }
                selectedProviders.add(name);
            }
        }

        ModelsConfig models = config.getModels();
        Set<String> selectedModels = new LinkedHashSet<>();
        // provider 选择自动带出该 provider 的全部模型
        if (models != null && models.getDefinitions() != null) {
            for (var entry : models.getDefinitions().entrySet()) {
                if (selectedProviders.contains(entry.getValue().getProvider())) {
                    selectedModels.add(entry.getKey());
                }
            }
        }
        if (selection != null && selection.extraModels() != null) {
            for (String id : selection.extraModels()) {
                if (id == null || id.isBlank()) continue;
                ModelsConfig.ModelDefinition def = models == null || models.getDefinitions() == null
                        ? null : models.getDefinitions().get(id);
                if (def == null) {
                    throw new ShareValidation.ShareException(ShareValidation.ERR_INVALID_VALUE,
                            "模型不存在：" + id);
                }
                // 模型必须能解析到包内或本机 provider
                if (!selectedProviders.contains(def.getProvider())
                        && config.getProviders().getByName(def.getProvider()) == null) {
                    throw new ShareValidation.ShareException(ShareValidation.ERR_INVALID_VALUE,
                            "模型 " + id + " 引用的提供商不存在：" + def.getProvider());
                }
                selectedModels.add(id);
            }
        }

        if (selectedProviders.isEmpty() && selectedModels.isEmpty()
                && !selectionIncludeAnyKb(config, selection)
                && (selection == null || !selection.includesEnvironment())) {
            throw new ShareValidation.ShareException(ShareValidation.ERR_INVALID_VALUE,
                    "没有选择任何可分享的内容");
        }

        ObjectNode root = mapper.createObjectNode();
        root.put("schema", 1);
        root.put("createdAt", OffsetDateTime.now(ZoneOffset.UTC)
                .format(DateTimeFormatter.ISO_OFFSET_DATE_TIME));
        if (selection != null && selection.label() != null
                && !selection.label().isBlank()) {
            root.put("label", ShareValidation.truncateLabel(selection.label()));
        }
        boolean includesSecrets = selection == null || selection.includesSecrets();
        root.put("includesSecrets", includesSecrets);
        ObjectNode producers = root.putObject("producers");
        producers.put("app", "glados");
        producers.put("version", appVersion == null ? "" : appVersion);

        // providers
        ArrayNode providersNode = root.putArray("providers");
        for (String name : selectedProviders) {
            ProvidersConfig.ProviderConfig provider = config.getProviders().getByName(name);
            ObjectNode node = providerToNode(name, provider, includesSecrets);
            providersNode.add(node);
        }

        // models
        ArrayNode modelsNode = root.putArray("models");
        if (models != null && models.getDefinitions() != null) {
            for (String id : selectedModels) {
                ModelsConfig.ModelDefinition def = models.getDefinitions().get(id);
                ObjectNode node = mapper.valueToTree(def);
                // 模型定义不携带 id 字段（id 是 Map 的 key），显式补上
                ObjectNode withId = mapper.createObjectNode();
                withId.put("id", id);
                withId.setAll(node);
                modelsNode.add(withId);
            }
        }

        // knowledgeBase
        boolean wantStore = selection != null && selection.includesStore();
        boolean wantEmbedding = selection != null && selection.includesEmbedding();
        if (wantStore || wantEmbedding) {
            KnowledgeBaseConfig kb = config.getKnowledgeBase();
            ObjectNode kbNode = root.putObject("knowledgeBase");
            if (wantStore) {
                VectorStoreConfig store = kb.getStore();
                ObjectNode storeNode = mapper.createObjectNode();
                storeNode.put("type", store.getType());
                storeNode.put("url", store.getUrl());
                if (includesSecrets) {
                    storeNode.put("apiKey", store.getApiKey());
                }
                storeNode.put("collectionPrefix", store.getCollectionPrefix());
                storeNode.set("options", mapper.valueToTree(store.getOptions()));
                kbNode.set("store", storeNode);
            }
            if (wantEmbedding) {
                EmbeddingConfig embedding = kb.getEmbedding();
                ObjectNode embNode = mapper.createObjectNode();
                embNode.put("protocol", embedding.getProtocol());
                embNode.put("baseUrl", embedding.getBaseUrl());
                if (includesSecrets) {
                    embNode.put("apiKey", embedding.getApiKey());
                }
                embNode.put("model", embedding.getModel());
                embNode.put("dimension", embedding.getDimension());
                kbNode.set("embedding", embNode);
            }
        }

        if (selection != null && selection.includesEnvironment()) {
            root.set("environment", environmentToNode(config));
        }

        return root;
    }

    /**
     * 导出警告（设计 §6.2）：只描述类别与数量，不包含 Key 或完整 URL。
     * 返回给前端展示，不参与加密。
     */
    public List<String> warnings(Config config, ShareSelection selection, ObjectNode bundle) {
        List<String> warnings = new ArrayList<>();
        boolean includesSecrets = bundle.path("includesSecrets").asBoolean(true);
        int keyCount = 0;
        for (JsonNode p : bundle.path("providers")) {
            if (p.has("apiKey") && !p.get("apiKey").asText().isEmpty()) keyCount++;
        }
        if (bundle.has("knowledgeBase")) {
            JsonNode kb = bundle.get("knowledgeBase");
            if (kb.has("store") && kb.get("store").path("apiKey").asText("").length() > 0) keyCount++;
            if (kb.has("embedding") && kb.get("embedding").path("apiKey").asText("").length() > 0) keyCount++;
        }
        if (includesSecrets && keyCount > 0) {
            warnings.add("分享内容包含 " + keyCount
                    + " 个 API Key。解密后可被任何拿到口令的人使用，且无法远程吊销。");
        }
        if (bundle.has("knowledgeBase")) {
            JsonNode kb = bundle.get("knowledgeBase");
            if (kb.has("store") && !kb.has("embedding")) {
                warnings.add("只分享了向量库连接，没有分享 Embedding 配置：接收方可能需要自行补充。");
            }
            if (kb.has("embedding") && !kb.has("store")) {
                warnings.add("只分享了 Embedding 配置，没有分享向量库连接：接收方可能需要自行补充。");
            }
        }
        if (bundle.has("environment")) {
            warnings.add("分享内容包含环境配置（包括压缩、AI 主动检查、安全审计与外部服务设置）。导入时请确认目标机器适用。");
        }
        return warnings;
    }

    /**
     * 环境配置使用显式投影，不直接导出 Config：模型选择、工作空间路径和旧版内部字段
     * 不属于“环境配置”，也不应被一次迁移覆盖。Agent 中其余可序列化配置覆盖当前
     * 环境页的运行参数、压缩、Harness、进化等设置；security 再收敛为 Web v3 可见白名单。
     */
    private ObjectNode environmentToNode(Config config) {
        ObjectNode environment = mapper.createObjectNode();
        ObjectNode agent = mapper.valueToTree(config.getAgent());
        agent.remove(List.of("workspace", "model", "provider", "visionModel", "subagentModel",
                "commandBlacklist", "commandBlacklistEnabled"));
        agent.set("security", securityToNode(config.getAgent().getSecurity()));
        environment.set("agent", agent);

        ObjectNode update = mapper.createObjectNode();
        var updateConfig = config.getUpdate();
        update.put("updateUrl", updateConfig.getUpdateUrl() == null ? "" : updateConfig.getUpdateUrl());
        update.put("autoCheckEnabled", updateConfig.isAutoCheckEnabled());
        update.put("allowInsecureHttp", updateConfig.isAllowInsecureHttp());
        update.put("allowUnsignedUpdates", updateConfig.isAllowUnsignedUpdates());
        environment.set("update", update);

        ObjectNode marketplace = mapper.createObjectNode();
        marketplace.put("source", config.getMarketplace().getSource());
        marketplace.put("customUrl", config.getMarketplace().getCustomUrl());
        environment.set("marketplace", marketplace);

        ObjectNode externalServices = mapper.createObjectNode();
        externalServices.put("feedbackServerUrl", config.getExternalServices().getFeedbackServerUrl());
        environment.set("externalServices", externalServices);
        return environment;
    }

    private ObjectNode securityToNode(AgentSecurityConfig security) {
        ObjectNode node = mapper.createObjectNode();
        node.put("approvalMode", security.getApprovalMode().name());
        node.put("fileAccess", security.getFileAccess().name());
        node.put("approvalPolicyVersion", security.getApprovalPolicyVersion());
        ArrayNode rules = node.putArray("commandRules");
        for (AgentSecurityConfig.CommandRule rule : security.getCommandRules()) {
            ObjectNode item = rules.addObject();
            item.put("id", rule.id());
            item.put("name", rule.name());
            item.put("enabled", rule.enabled());
            item.put("matchType", rule.matchType().name());
            item.put("pattern", rule.pattern());
            item.put("description", rule.description());
            item.put("revision", rule.revision());
        }
        ObjectNode audit = node.putObject("auditAi");
        audit.put("enabled", security.getAuditAi().isEnabled());
        audit.put("model", security.getAuditAi().getModel());
        return node;
    }

    private boolean selectionIncludeAnyKb(Config config, ShareSelection selection) {
        if (selection == null) return false;
        KnowledgeBaseConfig kb = config.getKnowledgeBase();
        if (selection.includesStore() && kb != null) return true;
        return selection.includesEmbedding() && kb != null;
    }

    /** provider 节点：沿用 ProviderConfig 的 Jackson 字段名，includesSecrets=false 时省略 apiKey。 */
    private ObjectNode providerToNode(String name, ProvidersConfig.ProviderConfig provider,
                                      boolean includesSecrets) {
        ObjectNode node = mapper.createObjectNode();
        node.put("name", name);
        if (provider.getDisplayName() != null) {
            node.put("displayName", provider.getDisplayName());
        }
        node.put("apiBase", provider.getApiBase() == null ? "" : provider.getApiBase());
        if (includesSecrets) {
            node.put("apiKey", provider.getApiKey() == null ? "" : provider.getApiKey());
        }
        node.put("streamRecoveryMode", provider.getStreamRecoveryMode());
        node.put("streamMaxRetries", provider.getStreamMaxRetries());
        node.put("streamRetryBaseDelayMs", provider.getStreamRetryBaseDelayMs());
        node.put("streamRetryMaxDelayMs", provider.getStreamRetryMaxDelayMs());
        node.put("streamRetryJitter", provider.getStreamRetryJitter());
        node.put("streamRecoveryMaxDurationMs", provider.getStreamRecoveryMaxDurationMs());
        node.put("streamTransport", provider.getStreamTransport());
        node.put("streamIdleTimeoutMs", provider.getStreamIdleTimeoutMs());
        node.put("allowTextContinuation", provider.getAllowTextContinuation());
        node.put("continuationMaxAttempts", provider.getContinuationMaxAttempts());
        return node;
    }

    /** 生成默认文件名（设计 §6.2）。 */
    public static String defaultFilename() {
        return "glados-share-" + OffsetDateTime.now()
                .format(DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss")) + ".gladoss";
    }
}
