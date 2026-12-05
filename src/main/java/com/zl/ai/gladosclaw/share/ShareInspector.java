package com.zl.ai.gladosclaw.share;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.zl.ai.gladosclaw.config.Config;
import com.zl.ai.gladosclaw.config.ModelsConfig;
import com.zl.ai.gladosclaw.config.ProvidersConfig;
import com.zl.ai.gladosclaw.knowledge.KnowledgeBaseConfig;
import com.zl.ai.gladosclaw.web.WebUtils;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * 解密 + 结构校验 + 与本机配置的差异分析（设计 §7.2）。
 *
 * <p>只读：不修改 {@link Config}，不发起任何出站请求，不写盘。</p>
 */
public class ShareInspector {

    public static final String STATUS_NEW = "new";
    public static final String STATUS_CONFLICT = "conflict";
    public static final String STATUS_INVALID = "invalid";

    private final ObjectMapper mapper;
    private final ShareCipher cipher;

    public ShareInspector(ObjectMapper mapper, ShareCipher cipher) {
        this.mapper = mapper;
        this.cipher = cipher;
    }

    /** 解密并解析；密码/格式错误原样抛 {@link ShareValidation.ShareException}。 */
    public ShareBundle open(String shareText, char[] password) {
        ShareEnvelope.Envelope envelope = cipher.parseEnvelope(shareText);
        String plaintext = cipher.decrypt(envelope, password);
        return ShareBundle.parse(plaintext, mapper);
    }

    /**
     * 生成本地差异预览节点（设计 §7.2 的响应体）。
     */
    public ObjectNode inspect(Config config, ShareBundle bundle) {
        ObjectNode result = mapper.createObjectNode();
        result.put("success", true);
        result.put("format", ShareValidation.FORMAT_V1);
        if (bundle.createdAt() != null) result.put("createdAt", bundle.createdAt());
        if (bundle.label() != null) result.put("label", bundle.label());
        result.put("includesSecrets", bundle.includesSecrets());
        if (bundle.producers() != null) result.set("producers", bundle.producers());

        List<String> warnings = new ArrayList<>();

        // ===== providers =====
        ArrayNode providersNode = result.putArray("providers");
        Set<String> bundleProviderNames = bundle.providerNames();
        for (JsonNode p : bundle.providers()) {
            String name = p.get("name").asText();
            ObjectNode node = providersNode.addObject();
            node.put("name", name);
            node.put("displayName", p.path("displayName").asText(""));
            node.put("apiBase", p.path("apiBase").asText(""));
            String apiKey = p.has("apiKey") && p.get("apiKey").isTextual() ? p.get("apiKey").asText() : null;
            node.put("apiKeyMasked", WebUtils.maskSecret(apiKey == null ? "" : apiKey));
            node.put("hasSecret", apiKey != null && !apiKey.isEmpty());
            node.put("needsCredential", !bundle.includesSecrets() || apiKey == null || apiKey.isEmpty());
            node.put("modelCount", bundle.modelIdsFor(name).size());

            ProvidersConfig.ProviderConfig local = config.getProviders() == null
                    ? null : config.getProviders().getByName(name);
            if (local == null) {
                node.put("status", STATUS_NEW);
            } else {
                node.put("status", STATUS_CONFLICT);
                node.put("localApiBase", local.getApiBase() == null ? "" : local.getApiBase());
                String remoteBase = p.path("apiBase").asText("");
                if (!remoteBase.isEmpty() && !remoteBase.equals(local.getApiBase())) {
                    warnings.add("提供商 " + name + " 的 apiBase 与本机不同，覆盖后现有模型将指向新地址。");
                }
            }
        }

        // ===== models =====
        ArrayNode modelsNode = result.putArray("models");
        Set<String> localModelIds = config.getModels() == null || config.getModels().getDefinitions() == null
                ? Set.of() : config.getModels().getDefinitions().keySet();
        for (JsonNode m : bundle.models()) {
            String id = m.get("id").asText();
            String provider = m.get("provider").asText();
            ObjectNode node = modelsNode.addObject();
            node.put("id", id);
            node.put("provider", provider);
            boolean providerResolvable = bundleProviderNames.contains(provider)
                    || (config.getProviders() != null && config.getProviders().getByName(provider) != null);
            if (!providerResolvable) {
                node.put("status", STATUS_INVALID);
                node.put("reason", "提供商 " + provider + " 既不在分享包内，也不在本机");
            } else if (localModelIds.contains(id)) {
                node.put("status", STATUS_CONFLICT);
            } else {
                node.put("status", STATUS_NEW);
            }
            ModelsConfig.ModelDefinition localDef = config.getModels() == null
                    || config.getModels().getDefinitions() == null
                    ? null : config.getModels().getDefinitions().get(id);
            if (localDef != null) {
                node.put("localProvider", localDef.getProvider());
            }
        }

        // ===== knowledgeBase =====
        if (bundle.store() != null || bundle.embedding() != null) {
            ObjectNode kbNode = result.putObject("knowledgeBase");
            KnowledgeBaseConfig kb = config.getKnowledgeBase();
            if (bundle.store() != null) {
                JsonNode store = bundle.store();
                ObjectNode node = kbNode.putObject("store");
                node.put("type", store.path("type").asText(""));
                node.put("url", store.path("url").asText(""));
                boolean localConfigured = kb != null && kb.getStore().isRemoteConfigured();
                node.put("status", localConfigured ? STATUS_CONFLICT : STATUS_NEW);
                if (localConfigured) {
                    node.put("localUrl", kb.getStore().getUrl());
                    node.put("localType", kb.getStore().getType());
                }
                String url = store.path("url").asText("");
                if (isPrivateHost(url)) {
                    warnings.add("向量库地址指向内网/回环地址，接收方机器上可能没有该服务。");
                }
            }
            if (bundle.embedding() != null) {
                JsonNode embedding = bundle.embedding();
                ObjectNode node = kbNode.putObject("embedding");
                node.put("protocol", embedding.path("protocol").asText(""));
                node.put("baseUrl", embedding.path("baseUrl").asText(""));
                node.put("model", embedding.path("model").asText(""));
                node.put("dimension", embedding.path("dimension").asInt(0));
                boolean localConfigured = kb != null && kb.getEmbedding().isConfigured();
                node.put("status", localConfigured ? STATUS_CONFLICT : STATUS_NEW);
                if (localConfigured) {
                    node.put("localModel", kb.getEmbedding().getModel());
                    node.put("localDimension", kb.getEmbedding().getDimension());
                    int remoteDimension = embedding.path("dimension").asInt(0);
                    int localDimension = kb.getEmbedding().getDimension();
                    if (remoteDimension > 0 && localDimension > 0 && remoteDimension != localDimension) {
                        warnings.add("Embedding 维度 " + remoteDimension + " 与本机当前 "
                                + localDimension + " 不一致，导入后已有索引将不可用。");
                    }
                }
            }
        }

        if (bundle.environment() != null) {
            ObjectNode environmentNode = result.putObject("environment");
            environmentNode.put("status", STATUS_CONFLICT);
            environmentNode.put("label", "环境配置");
            environmentNode.put("includesSecurity", bundle.environment().has("agent")
                    && bundle.environment().path("agent").has("security"));
            warnings.add("环境配置会覆盖本机对应的运行参数；其中安全审计、命令审批规则和更新源也会一起应用。");
        }

        if (bundle.includesSecrets()) {
            warnings.add("导入的提供商与向量库地址将成为实际目标：提示词、代码与文档内容会被发送到该地址。");
        } else {
            warnings.add("分享包不包含 API Key，导入后需要为相关提供商手工填写凭据。");
        }

        ArrayNode warningsNode = result.putArray("warnings");
        for (String warning : new LinkedHashSet<>(warnings)) warningsNode.add(warning);
        return result;
    }

    /** 回环/私网/本地主机判定，仅用于展示提示，不做安全阻断（设计 §7.4）。 */
    static boolean isPrivateHost(String url) {
        if (url == null || url.isBlank()) return false;
        try {
            java.net.URI uri = java.net.URI.create(url);
            String host = uri.getHost();
            if (host == null) return false;
            if ("localhost".equalsIgnoreCase(host)) return true;
            java.net.InetAddress address = java.net.InetAddress.getByName(host);
            return address.isLoopbackAddress() || address.isSiteLocalAddress()
                    || address.isLinkLocalAddress() || address.isAnyLocalAddress();
        } catch (Exception e) {
            return false;
        }
    }
}
