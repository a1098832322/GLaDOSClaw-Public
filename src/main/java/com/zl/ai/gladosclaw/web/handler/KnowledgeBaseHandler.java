package com.zl.ai.gladosclaw.web.handler;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;
import com.zl.ai.gladosclaw.config.Config;
import com.zl.ai.gladosclaw.knowledge.EmbeddingConfig;
import com.zl.ai.gladosclaw.knowledge.IngestSource;
import com.zl.ai.gladosclaw.knowledge.KnowledgeBaseConfig;
import com.zl.ai.gladosclaw.knowledge.KnowledgeBaseCatalog;
import com.zl.ai.gladosclaw.knowledge.KnowledgeBaseException;
import com.zl.ai.gladosclaw.knowledge.KnowledgeBaseService;
import com.zl.ai.gladosclaw.knowledge.VectorHit;
import com.zl.ai.gladosclaw.knowledge.VectorStoreConfig;
import com.zl.ai.gladosclaw.knowledge.adapter.StoreFieldSpec;
import com.zl.ai.gladosclaw.knowledge.adapter.VectorStoreAdapter;
import com.zl.ai.gladosclaw.knowledge.adapter.VectorStoreAdapters;
import com.zl.ai.gladosclaw.knowledge.adapter.VectorStoreDescriptor;
import com.zl.ai.gladosclaw.knowledge.embedding.EmbeddingProvider;
import com.zl.ai.gladosclaw.logger.GladosClawLogger;
import com.zl.ai.gladosclaw.web.SecurityMiddleware;
import com.zl.ai.gladosclaw.web.WebUtils;
import lombok.RequiredArgsConstructor;

import java.io.IOException;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

/**
 * 处理本地知识库与向量库对接 API（/api/knowledge-base）。
 *
 * <p>所有端点需要向量库/{@link #embeddingProvider} 配置齐全才真正可用；未配置时返回
 * 503，而不是 NPE——与 {@code CollaborationHandler} 的可选依赖处理方式保持一致。</p>
 *
 * <p>路径前缀沿用代码既有的 {@code /api/knowledge-base}（设计文档 §4.11 的示例路径用的是
 * {@code /api/knowledge} 简写，这里不做无关的破坏性改名）。</p>
 */
@RequiredArgsConstructor
public class KnowledgeBaseHandler {

    private static final GladosClawLogger logger = GladosClawLogger.getLogger("web");

    /**
     * {@code DELETE /documents?key=} 的键长度上限：documentId/sourceKey 都是固定长度的十六进制
     * 标识，超过这个长度必然是构造的脏输入，直接 400 而不是拿去查表。
     */
    private static final int MAX_DOCUMENT_KEY_LENGTH = 512;

    private final Config config;
    private final SecurityMiddleware security;
    private final EmbeddingProvider embeddingProvider;
    private final KnowledgeBaseService service;
    /**
     * Agent 工具（{@code knowledge_base_search}）是否已在 AgentRuntime 注册（K2 状态条）。
     * 用 {@link java.util.function.BooleanSupplier} 而不是在构造时固化成 boolean——
     * 工具注册发生在 AgentRuntime 启动后，此时序列可能晚于本 Handler 构造。
     */
    private final java.util.function.BooleanSupplier agentToolRegistered;
    /**
     * 索引同步检查调度器。可为 null（知识库未配置时不启动）；
     * 为 null 时相关接口返回 503，而不是 NPE。
     */
    private final com.zl.ai.gladosclaw.knowledge.SyncCheckScheduler syncCheckScheduler;
    /** 同步检查执行体，手动触发时直接调用。 */
    private final com.zl.ai.gladosclaw.knowledge.KnowledgeBaseSyncChecker syncChecker;

    public void handle(HttpExchange exchange) throws IOException {
        if (!security.preCheck(exchange)) return;
        String path = exchange.getRequestURI().getPath();
        String method = exchange.getRequestMethod();
        String corsOrigin = config.getGateway().getCorsOrigin();

        try {
            if (WebUtils.API_KNOWLEDGE_BASE_STORE_TYPES.equals(path) && WebUtils.HTTP_METHOD_GET.equals(method)) {
                handleListStoreTypes(exchange, corsOrigin);
            } else if (WebUtils.API_KNOWLEDGE_BASE_STORE_DISCOVER.equals(path) && WebUtils.HTTP_METHOD_GET.equals(method)) {
                handleDiscoverStores(exchange, corsOrigin);
            } else if (WebUtils.API_KNOWLEDGE_BASE_STORE_TEST.equals(path) && WebUtils.HTTP_METHOD_POST.equals(method)) {
                handleTestStoreConnection(exchange, corsOrigin);
            } else if (WebUtils.API_KNOWLEDGE_BASE_STORE.equals(path)) {
                if (WebUtils.HTTP_METHOD_GET.equals(method)) {
                    handleGetStoreConfig(exchange, corsOrigin);
                } else if (WebUtils.HTTP_METHOD_PUT.equals(method)) {
                    handlePutStoreConfig(exchange, corsOrigin);
                } else {
                    WebUtils.sendJson(exchange, 405, WebUtils.errorJson("Method not allowed"), corsOrigin);
                }
            } else if (WebUtils.API_KNOWLEDGE_BASE_STATUS.equals(path) && WebUtils.HTTP_METHOD_GET.equals(method)) {
                handleGetStatus(exchange, corsOrigin);
            } else if (WebUtils.API_KNOWLEDGE_BASE_SYNC_CHECK_RUN.equals(path)
                    && WebUtils.HTTP_METHOD_POST.equals(method)) {
                handleRunSyncCheck(exchange, corsOrigin);
            } else if (WebUtils.API_KNOWLEDGE_BASE_SYNC_CHECK.equals(path)) {
                if (WebUtils.HTTP_METHOD_GET.equals(method)) {
                    handleGetSyncCheckConfig(exchange, corsOrigin);
                } else if (WebUtils.HTTP_METHOD_PUT.equals(method)) {
                    handlePutSyncCheckConfig(exchange, corsOrigin);
                } else {
                    WebUtils.sendJson(exchange, 405, WebUtils.errorJson("Method not allowed"), corsOrigin);
                }
            } else if (WebUtils.API_KNOWLEDGE_BASE_EMBEDDING_TEST.equals(path)
                    && WebUtils.HTTP_METHOD_POST.equals(method)) {
                handleTestEmbedding(exchange, corsOrigin);
            } else if (WebUtils.API_KNOWLEDGE_BASE_EMBEDDING.equals(path)) {
                if (WebUtils.HTTP_METHOD_GET.equals(method)) {
                    handleGetEmbeddingConfig(exchange, corsOrigin);
                } else if (WebUtils.HTTP_METHOD_PUT.equals(method)) {
                    handlePutEmbeddingConfig(exchange, corsOrigin);
                } else {
                    WebUtils.sendJson(exchange, 405, WebUtils.errorJson("Method not allowed"), corsOrigin);
                }
            } else if (WebUtils.API_KNOWLEDGE_BASE_BASES_ADOPT.equals(path) && WebUtils.HTTP_METHOD_POST.equals(method)) {
                handleAdoptBase(exchange, corsOrigin);
            } else if (WebUtils.API_KNOWLEDGE_BASE_BASES_NAME_PREVIEW.equals(path)
                    && WebUtils.HTTP_METHOD_POST.equals(method)) {
                // 必须早于下面的 bases/{kbId} 泛匹配：否则 "name-preview" 会被当成一个知识库标识。
                handlePreviewBaseName(exchange, corsOrigin);
            } else if (WebUtils.API_KNOWLEDGE_BASE_BASES.equals(path)) {
                if (WebUtils.HTTP_METHOD_GET.equals(method)) {
                    handleListBases(exchange, corsOrigin);
                } else if (WebUtils.HTTP_METHOD_POST.equals(method)) {
                    handleCreateBase(exchange, corsOrigin);
                } else {
                    WebUtils.sendJson(exchange, 405, WebUtils.errorJson("Method not allowed"), corsOrigin);
                }
            } else if (path.startsWith(WebUtils.API_KNOWLEDGE_BASE_BASES + WebUtils.PATH_SEPARATOR)) {
                handleBaseSubResource(exchange, path, method, corsOrigin);
            } else {
                WebUtils.sendJson(exchange, 404, WebUtils.errorJson("未找到"), corsOrigin);
            }
        } catch (IllegalArgumentException e) {
            WebUtils.sendJson(exchange, 400, WebUtils.errorJson(e.getMessage()), corsOrigin);
        } catch (Exception e) {
            logger.error("Knowledge base API error", Map.of("error", String.valueOf(e.getMessage())));
            WebUtils.sendJson(exchange, 500, WebUtils.internalErrorJson(), corsOrigin);
        }
    }

    // ==================== /bases/{kbId}[...] ====================

    private void handleBaseSubResource(HttpExchange exchange, String path, String method, String corsOrigin)
            throws IOException {
        String remainder = path.substring((WebUtils.API_KNOWLEDGE_BASE_BASES + WebUtils.PATH_SEPARATOR).length());
        String kbId;
        String action;
        int slash = remainder.indexOf('/');
        if (slash < 0) {
            kbId = remainder;
            action = "";
        } else {
            kbId = remainder.substring(0, slash);
            action = remainder.substring(slash + 1);
        }
        if (!WebUtils.isValidIdentifier(kbId)) {
            WebUtils.sendJson(exchange, 400, WebUtils.errorJson("非法的知识库标识符"), corsOrigin);
            return;
        }

        if (action.isEmpty() && WebUtils.HTTP_METHOD_DELETE.equals(method)) {
            handleDeleteBase(exchange, kbId, corsOrigin);
        } else if ("ingest".equals(action) && WebUtils.HTTP_METHOD_POST.equals(method)) {
            handleIngest(exchange, kbId, corsOrigin);
        } else if ("search".equals(action) && WebUtils.HTTP_METHOD_POST.equals(method)) {
            handleSearch(exchange, kbId, corsOrigin);
        } else if ("documents".equals(action)) {
            if (WebUtils.HTTP_METHOD_GET.equals(method)) {
                handleListDocuments(exchange, kbId, corsOrigin);
            } else if (WebUtils.HTTP_METHOD_DELETE.equals(method)) {
                handleDeleteDocument(exchange, kbId, corsOrigin);
            } else {
                WebUtils.sendJson(exchange, 405, WebUtils.errorJson("Method not allowed"), corsOrigin);
            }
        } else if ("scopes".equals(action)) {
            if (WebUtils.HTTP_METHOD_GET.equals(method)) {
                handleListScopes(exchange, kbId, corsOrigin);
            } else if (WebUtils.HTTP_METHOD_POST.equals(method)) {
                handleCreateScope(exchange, kbId, corsOrigin);
            } else {
                WebUtils.sendJson(exchange, 405, WebUtils.errorJson("Method not allowed"), corsOrigin);
            }
        } else {
            WebUtils.sendJson(exchange, 404, WebUtils.errorJson("未找到"), corsOrigin);
        }
    }

    // ==================== 向量库类型 / 发现 ====================

    /** GET /store/types：全部已注册向量库类型 + 字段 Schema + 能力声明，供前端动态渲染配置表单。 */
    private void handleListStoreTypes(HttpExchange exchange, String corsOrigin) throws IOException {
        ArrayNode types = WebUtils.MAPPER.createArrayNode();
        for (VectorStoreDescriptor descriptor : VectorStoreAdapters.all()) {
            ObjectNode node = WebUtils.MAPPER.createObjectNode();
            node.put("type", descriptor.type());
            node.put("displayName", descriptor.displayName());
            node.put("group", descriptor.group().name());
            ArrayNode fields = node.putArray("fields");
            for (StoreFieldSpec field : descriptor.fields()) {
                ObjectNode fieldNode = fields.addObject();
                fieldNode.put("key", field.key());
                fieldNode.put("label", field.label());
                fieldNode.put("kind", field.kind().name());
                fieldNode.put("required", field.required());
                fieldNode.put("defaultValue", field.defaultValue() == null ? "" : field.defaultValue());
                fieldNode.set("choices", WebUtils.MAPPER.valueToTree(field.choices()));
                fieldNode.put("help", field.help() == null ? "" : field.help());
            }
            ObjectNode capabilities = node.putObject("capabilities");
            var cap = descriptor.capabilities();
            capabilities.put("scroll", cap.scroll());
            capabilities.put("discover", cap.discover());
            capabilities.put("readAfterWrite", cap.readAfterWrite());
            capabilities.put("maxBatchSize", cap.maxBatchSize());
            capabilities.put("maxTopK", cap.maxTopK());
            capabilities.put("maxDimension", cap.maxDimension());
            types.add(node);
        }
        WebUtils.sendJson(exchange, 200, types, corsOrigin);
    }

    /** GET /store/discover：列出向量库里尚未登记进本地知识库目录的物理集合，供"认领"用。 */
    private void handleDiscoverStores(HttpExchange exchange, String corsOrigin) throws IOException {
        if (!config.getKnowledgeBase().getStore().isRemoteConfigured()) {
            WebUtils.sendJson(exchange, 503, WebUtils.errorJson("向量库未配置"), corsOrigin);
            return;
        }
        try {
            List<KnowledgeBaseService.DiscoveredCollection> candidates = service.discoverUnregistered();
            ArrayNode result = WebUtils.MAPPER.createArrayNode();
            for (KnowledgeBaseService.DiscoveredCollection c : candidates) {
                ObjectNode node = WebUtils.MAPPER.createObjectNode();
                node.put("physicalName", c.physicalName());
                if (c.suggestedKbId() == null) {
                    node.putNull("suggestedKbId");
                } else {
                    node.put("suggestedKbId", c.suggestedKbId());
                }
                node.put("dimension", c.dimension());
                node.put("hasSentinel", c.hasSentinel());
                result.add(node);
            }
            WebUtils.sendJson(exchange, 200, result, corsOrigin);
        } catch (KnowledgeBaseException e) {
            WebUtils.sendJson(exchange, 502, errorJsonWithCode(e), corsOrigin);
        }
    }

    /** POST /bases/adopt：认领一个未登记的物理集合为知识库。 */
    private void handleAdoptBase(HttpExchange exchange, String corsOrigin) throws IOException {
        String body = WebUtils.readRequestBodyLimited(exchange);
        JsonNode json = WebUtils.MAPPER.readTree(body);
        String physicalName = json.has("physicalName") ? json.get("physicalName").asText("").trim() : "";
        String kbId = json.has("kbId") ? json.get("kbId").asText("").trim() : "";
        if (physicalName.isEmpty()) {
            WebUtils.sendJson(exchange, 400, WebUtils.errorJson("physicalName 不能为空"), corsOrigin);
            return;
        }
        if (!kbId.isEmpty() && !WebUtils.isValidIdentifier(kbId)) {
            WebUtils.sendJson(exchange, 400, WebUtils.errorJson("知识库标识符无效"), corsOrigin);
            return;
        }
        try {
            String adoptedKbId = service.adopt(physicalName, kbId.isEmpty() ? null : kbId);
            ObjectNode result = WebUtils.successJson("已认领为知识库 '" + adoptedKbId + "'");
            result.put("kbId", adoptedKbId);
            WebUtils.sendJson(exchange, 200, result, corsOrigin);
        } catch (KnowledgeBaseException e) {
            WebUtils.sendJson(exchange, 502, errorJsonWithCode(e), corsOrigin);
        }
    }

    // ==================== 向量库配置 ====================

    private void handleGetStoreConfig(HttpExchange exchange, String corsOrigin) throws IOException {
        VectorStoreConfig store = config.getKnowledgeBase().getStore();
        ObjectNode result = WebUtils.MAPPER.createObjectNode();
        result.put("type", store.getType());
        result.put("url", store.getUrl());
        result.put("apiKey", WebUtils.maskSecret(store.getApiKey()));
        result.put("collectionPrefix", store.getCollectionPrefix());
        result.put("configured", store.isRemoteConfigured());
        ObjectNode options = result.putObject("options");
        Optional<VectorStoreDescriptor> descriptor = VectorStoreAdapters.find(store.getType());
        for (Map.Entry<String, String> entry : store.getOptions().entrySet()) {
            if (isSecretOption(descriptor, entry.getKey())) {
                options.put(entry.getKey(), WebUtils.maskSecret(entry.getValue()));
            } else {
                options.put(entry.getKey(), entry.getValue());
            }
        }
        WebUtils.sendJson(exchange, 200, result, corsOrigin);
    }

    private void handlePutStoreConfig(HttpExchange exchange, String corsOrigin) throws IOException {
        String body = WebUtils.readRequestBodyLimited(exchange);
        JsonNode json = WebUtils.MAPPER.readTree(body);

        VectorStoreConfig store = config.getKnowledgeBase().getStore();
        String prevType = store.getType();
        String prevUrl = store.getUrl();
        String prevApiKey = store.getApiKey();
        String prevCollectionPrefix = store.getCollectionPrefix();
        Map<String, String> prevOptions = new LinkedHashMap<>(store.getOptions());

        boolean typeOrAddressChanged = false;

        if (json.has("type")) {
            String newType = json.get("type").asText();
            if (!newType.equals(prevType)) typeOrAddressChanged = true;
            store.setType(newType);
        }
        if (json.has("url")) {
            String newUrl = json.get("url").asText().trim();
            if (!newUrl.equals(prevUrl)) typeOrAddressChanged = true;
            store.setUrl(newUrl);
        }
        if (json.has("apiKey") && !WebUtils.isSecretMasked(json.get("apiKey").asText())) {
            store.setApiKey(json.get("apiKey").asText());
        }
        if (json.has("collectionPrefix")) store.setCollectionPrefix(json.get("collectionPrefix").asText().trim());
        if (json.has("options") && json.get("options").isObject()) {
            Optional<VectorStoreDescriptor> descriptor = VectorStoreAdapters.find(store.getType());
            Map<String, String> merged = new LinkedHashMap<>(prevOptions);
            Iterator<Map.Entry<String, JsonNode>> fields = json.get("options").fields();
            while (fields.hasNext()) {
                Map.Entry<String, JsonNode> entry = fields.next();
                String value = entry.getValue().asText("");
                // 掩码回显值原样提交时保留旧值，不让前端"看不清就不敢保存"的字段被清空覆盖。
                if (isSecretOption(descriptor, entry.getKey()) && WebUtils.isSecretMasked(value)) {
                    continue;
                }
                merged.put(entry.getKey(), value);
            }
            store.setOptions(merged);
        }

        // §4.9：类型/必填字段校验移到这里（描述符驱动），Config.validate() 只保留 http/https 格式检查。
        Optional<VectorStoreDescriptor> descriptor = VectorStoreAdapters.find(store.getType());
        if (descriptor.isEmpty()) {
            restoreStore(store, prevType, prevUrl, prevApiKey, prevCollectionPrefix, prevOptions);
            WebUtils.sendJson(exchange, 400, WebUtils.errorJson("store_unsupported_type: 不支持的向量库类型 '" + store.getType() + "'"), corsOrigin);
            return;
        }
        String missingField = findMissingRequiredField(descriptor.get(), store);
        if (missingField != null) {
            restoreStore(store, prevType, prevUrl, prevApiKey, prevCollectionPrefix, prevOptions);
            WebUtils.sendJson(exchange, 400, WebUtils.errorJson("缺少必填字段: " + missingField), corsOrigin);
            return;
        }

        var violation = config.validate();
        if (violation.isPresent()) {
            restoreStore(store, prevType, prevUrl, prevApiKey, prevCollectionPrefix, prevOptions);
            WebUtils.sendJson(exchange, 400, WebUtils.errorJson(violation.get()), corsOrigin);
            return;
        }

        WebUtils.saveConfig(config, logger);

        // A2：不管 type/地址是否变化，统一走 service.switchStore——哪怕只是凭证/前缀/options
        // 变化，也必须整体切换（新建适配器 + 原子换 catalog/keywordIndexStore 分区），不能
        // 再对 current 做"原地 initialize"。原地 initialize 会在旧适配器仍被其他线程持有
        // 引用、且 catalog/keywordIndexStore 分区未变的情况下就地改状态，与 A1 的大锁语义
        // 冲突（相当于绕开了 switchStore 的锁），也不符合"指纹变化就应该是新分区"的设计
        // （C8 指纹已经把非密钥 options 纳入计算，前缀/options 变化本来就可能导致指纹变化）。
        boolean switched = service.switchStore(store);

        ObjectNode result = WebUtils.successJson("向量库配置已保存");
        result.put("switched", typeOrAddressChanged);
        result.put("usable", switched);
        result.put("visibleKbCount", service.catalogSize());
        WebUtils.sendJson(exchange, 200, result, corsOrigin);
    }

    private void restoreStore(VectorStoreConfig store, String type, String url, String apiKey,
                               String collectionPrefix, Map<String, String> options) {
        store.setType(type);
        store.setUrl(url);
        store.setApiKey(apiKey);
        store.setCollectionPrefix(collectionPrefix);
        store.setOptions(options);
    }

    private String findMissingRequiredField(VectorStoreDescriptor descriptor, VectorStoreConfig store) {
        for (StoreFieldSpec field : descriptor.fields()) {
            if (!field.required()) continue;
            String value = resolveFieldValue(field.key(), store);
            if (value == null || value.isBlank()) {
                return field.key();
            }
        }
        return null;
    }

    private String resolveFieldValue(String key, VectorStoreConfig store) {
        switch (key) {
            case "url": return store.getUrl();
            case "apiKey": return store.getApiKey();
            case "collectionPrefix": return store.getCollectionPrefix();
            default:
                if (key.startsWith("options.")) {
                    return store.getOptions().get(key.substring("options.".length()));
                }
                return store.getOptions().get(key);
        }
    }

    private boolean isSecretOption(Optional<VectorStoreDescriptor> descriptor, String key) {
        if (descriptor.isEmpty()) return false;
        for (StoreFieldSpec field : descriptor.get().fields()) {
            String fieldKey = field.key().startsWith("options.") ? field.key().substring("options.".length()) : field.key();
            if (fieldKey.equals(key)) {
                return field.kind() == com.zl.ai.gladosclaw.knowledge.adapter.FieldKind.SECRET;
            }
        }
        return false;
    }

    /**
     * K1：向量库独立连通性测试（GET /collections 等），不依赖「新建知识库」这种有副作用的
     * 操作去验证。支持请求体携带草稿配置（§4.11）：前端"先测试再保存"时，不落盘、不影响
     * 当前生效配置，临时建一个适配器探测完即关闭。
     */
    private void handleTestStoreConnection(HttpExchange exchange, String corsOrigin) throws IOException {
        String body = WebUtils.readRequestBodyLimited(exchange);
        VectorStoreConfig draft = parseDraftStoreConfig(body);

        VectorStoreConfig store = draft != null ? draft : config.getKnowledgeBase().getStore();
        if (!store.isRemoteConfigured()) {
            WebUtils.sendJson(exchange, 503, WebUtils.errorJson("向量库未配置"), corsOrigin);
            return;
        }

        Optional<VectorStoreDescriptor> descriptor = VectorStoreAdapters.find(store.getType());
        if (descriptor.isEmpty()) {
            ObjectNode result = WebUtils.errorJson("store_unsupported_type: 不支持的向量库类型 '" + store.getType() + "'");
            result.put("success", false);
            WebUtils.sendJson(exchange, 200, result, corsOrigin);
            return;
        }

        VectorStoreAdapter adapter = draft != null ? descriptor.get().factory().get() : service.vectorStore();
        boolean temporary = draft != null;
        try {
            if (temporary) adapter.initialize(store);
            if (adapter == null) {
                WebUtils.sendJson(exchange, 503, WebUtils.errorJson("向量库未配置"), corsOrigin);
                return;
            }
            var probe = adapter.probe();
            ObjectNode result = WebUtils.MAPPER.createObjectNode();
            result.put("success", probe.success());
            result.put("elapsedMs", probe.elapsedMs());
            if (!probe.success()) result.put("error", probe.message());
            WebUtils.sendJson(exchange, 200, result, corsOrigin);
        } finally {
            if (temporary) adapter.close();
        }
    }

    /** 请求体里带了 type/url 才认为是草稿配置；否则返回 null，表示测试当前已保存的配置。 */
    private VectorStoreConfig parseDraftStoreConfig(String body) throws IOException {
        if (body == null || body.isBlank()) return null;
        JsonNode json = WebUtils.MAPPER.readTree(body);
        if (!json.has("type") && !json.has("url")) return null;

        VectorStoreConfig draft = new VectorStoreConfig();
        VectorStoreConfig current = config.getKnowledgeBase().getStore();
        draft.setType(json.has("type") ? json.get("type").asText() : current.getType());
        draft.setUrl(json.has("url") ? json.get("url").asText().trim() : current.getUrl());
        if (json.has("apiKey") && !WebUtils.isSecretMasked(json.get("apiKey").asText())) {
            draft.setApiKey(json.get("apiKey").asText());
        } else {
            draft.setApiKey(current.getApiKey());
        }
        draft.setCollectionPrefix(json.has("collectionPrefix")
                ? json.get("collectionPrefix").asText().trim() : current.getCollectionPrefix());

        Map<String, String> options = new LinkedHashMap<>(current.getOptions());
        if (json.has("options") && json.get("options").isObject()) {
            Iterator<Map.Entry<String, JsonNode>> fields = json.get("options").fields();
            while (fields.hasNext()) {
                Map.Entry<String, JsonNode> entry = fields.next();
                String value = entry.getValue().asText("");
                if (!WebUtils.isSecretMasked(value)) {
                    options.put(entry.getKey(), value);
                }
            }
        }
        draft.setOptions(options);
        return draft;
    }

    /**
     * K2：就绪状态条。
     *
     * <p>{@code usable} 现在表示"知识库功能可用"（本地轨恒可用，只看总开关），
     * 向量库/embedding 的状态单独放在 {@code vectorReady} 里——前端据此决定要不要展示
     * 「高级：语义检索」入口，而不是拿它当整个板块的开关。</p>
     */
    private void handleGetStatus(HttpExchange exchange, String corsOrigin) throws IOException {
        KnowledgeBaseConfig kbConfig = config.getKnowledgeBase();
        ObjectNode result = WebUtils.MAPPER.createObjectNode();
        result.put("storeConfigured", kbConfig.getStore().isRemoteConfigured());
        result.put("embeddingConfigured", kbConfig.getEmbedding().isConfigured());
        result.put("usable", service.isReady());
        result.put("vectorReady", service.vectorReady());
        result.put("localBaseCount", service.listKnowledgeBaseIds(KnowledgeBaseCatalog.BACKEND_LOCAL).size());
        result.put("vectorBaseCount", service.listKnowledgeBaseIds(KnowledgeBaseCatalog.BACKEND_VECTOR).size());
        result.put("agentToolRegistered", agentToolRegistered.getAsBoolean());
        WebUtils.sendJson(exchange, 200, result, corsOrigin);
    }

    // ==================== 索引同步检查 ====================

    /** 读取同步检查配置 + 上次检查结果摘要。 */
    private void handleGetSyncCheckConfig(HttpExchange exchange, String corsOrigin) throws IOException {
        var cfg = config.getKnowledgeBase().getSyncCheck();
        ObjectNode result = WebUtils.MAPPER.createObjectNode();
        result.put("enabled", cfg.isEnabled());
        result.put("intervalValue", cfg.getIntervalValue());
        result.put("intervalUnit", cfg.getIntervalUnit());
        result.put("alertOnMismatch", cfg.isAlertOnMismatch());
        result.put("autoFix", cfg.isAutoFix());
        result.put("intervalLabel", cfg.intervalLabel());

        if (syncCheckScheduler != null && syncCheckScheduler.lastRunAt() > 0) {
            var last = syncCheckScheduler.lastResult();
            result.put("lastRunAt", syncCheckScheduler.lastRunAt());
            if (last != null) {
                result.put("lastHealthy", last.isHealthy());
                result.put("lastIssueCount", last.dataIssueCount());
            }
        }
        WebUtils.sendJson(exchange, 200, result, corsOrigin);
    }

    /** 保存同步检查配置；保存后立即按新间隔重新排期。 */
    private void handlePutSyncCheckConfig(HttpExchange exchange, String corsOrigin) throws IOException {
        String body = WebUtils.readRequestBodyLimited(exchange);
        JsonNode json = WebUtils.MAPPER.readTree(body == null ? "{}" : body);
        var cfg = config.getKnowledgeBase().getSyncCheck();

        if (json.has("enabled")) cfg.setEnabled(json.get("enabled").asBoolean());
        if (json.has("intervalValue")) {
            int v = json.get("intervalValue").asInt(cfg.getIntervalValue());
            if (v < 0) throw new IllegalArgumentException("间隔不能为负数");
            cfg.setIntervalValue(v);
        }
        if (json.has("intervalUnit")) {
            String unit = json.get("intervalUnit").asText("HOURS").trim().toUpperCase();
            if (!"MINUTES".equals(unit) && !"HOURS".equals(unit)) {
                throw new IllegalArgumentException("间隔单位只能是 MINUTES 或 HOURS");
            }
            cfg.setIntervalUnit(unit);
        }
        if (json.has("alertOnMismatch")) cfg.setAlertOnMismatch(json.get("alertOnMismatch").asBoolean());
        if (json.has("autoFix")) cfg.setAutoFix(json.get("autoFix").asBoolean());

        WebUtils.saveConfig(config, logger);
        if (syncCheckScheduler != null) syncCheckScheduler.reschedule();

        ObjectNode result = WebUtils.MAPPER.createObjectNode();
        result.put("ok", true);
        result.put("intervalLabel", cfg.intervalLabel());
        WebUtils.sendJson(exchange, 200, result, corsOrigin);
    }

    /** 立即执行一次同步检查（只读，不修改数据）。 */
    private void handleRunSyncCheck(HttpExchange exchange, String corsOrigin) throws IOException {
        if (syncChecker == null) {
            WebUtils.sendJson(exchange, 503, WebUtils.errorJson("知识库未配置，无法执行检查"), corsOrigin);
            return;
        }
        com.zl.ai.gladosclaw.knowledge.SyncCheckResult r = syncChecker.check();

        ObjectNode result = WebUtils.MAPPER.createObjectNode();
        result.put("healthy", r.isHealthy());
        result.put("startedAt", r.getStartedAt());
        result.put("finishedAt", r.getFinishedAt());
        result.put("issueCount", r.dataIssueCount());

        ArrayNode stats = result.putArray("stats");
        for (var s : r.getStats()) {
            ObjectNode n = stats.addObject();
            n.put("kbId", s.getKbId());
            n.put("storePoints", s.getStorePoints());
            n.put("catalogDocuments", s.getCatalogDocuments());
            n.put("indexRecords", s.getIndexRecords());
        }

        ArrayNode issues = result.putArray("issues");
        for (var i : r.getIssues()) {
            ObjectNode n = issues.addObject();
            n.put("type", i.getType().name());
            n.put("kbId", i.getKbId());
            n.put("detail", i.getDetail());
        }
        WebUtils.sendJson(exchange, 200, result, corsOrigin);
    }

    // ==================== Embedding 配置 ====================

    private void handleGetEmbeddingConfig(HttpExchange exchange, String corsOrigin) throws IOException {
        EmbeddingConfig embedding = config.getKnowledgeBase().getEmbedding();
        ObjectNode result = WebUtils.MAPPER.createObjectNode();
        result.put("protocol", embedding.getProtocol());
        result.put("baseUrl", embedding.getBaseUrl());
        result.put("apiKey", WebUtils.maskSecret(embedding.getApiKey()));
        result.put("model", embedding.getModel());
        result.put("dimension", embedding.getDimension());
        result.put("configured", embedding.isConfigured());
        WebUtils.sendJson(exchange, 200, result, corsOrigin);
    }

    private void handlePutEmbeddingConfig(HttpExchange exchange, String corsOrigin) throws IOException {
        String body = WebUtils.readRequestBodyLimited(exchange);
        JsonNode json = WebUtils.MAPPER.readTree(body);

        EmbeddingConfig embedding = config.getKnowledgeBase().getEmbedding();
        String prevProtocol = embedding.getProtocol();
        String prevBaseUrl = embedding.getBaseUrl();
        String prevApiKey = embedding.getApiKey();
        String prevModel = embedding.getModel();
        int prevDimension = embedding.getDimension();

        if (json.has("protocol")) embedding.setProtocol(json.get("protocol").asText());
        if (json.has("baseUrl")) embedding.setBaseUrl(json.get("baseUrl").asText().trim());
        if (json.has("apiKey") && !WebUtils.isSecretMasked(json.get("apiKey").asText())) {
            embedding.setApiKey(json.get("apiKey").asText());
        }
        if (json.has("model")) embedding.setModel(json.get("model").asText().trim());
        if (json.has("dimension")) embedding.setDimension(json.get("dimension").asInt());

        var violation = config.validate();
        if (violation.isPresent()) {
            embedding.setProtocol(prevProtocol);
            embedding.setBaseUrl(prevBaseUrl);
            embedding.setApiKey(prevApiKey);
            embedding.setModel(prevModel);
            embedding.setDimension(prevDimension);
            WebUtils.sendJson(exchange, 400, WebUtils.errorJson(violation.get()), corsOrigin);
            return;
        }

        WebUtils.saveConfig(config, logger);
        // A3：Embedding 配置变化不经过 switchStore（向量库适配器没变），但"整体是否就绪"
        // 可能因此从 false 变成 true（先配好向量库、后配 Embedding 的顺序）——不主动刷新的话
        // CLI 侧 knowledge_base_search 工具的注册/反注册永远不会被触发。
        service.refreshReadiness();
        WebUtils.sendJson(exchange, 200, WebUtils.successJson("Embedding 配置已保存"), corsOrigin);
    }

    private void handleTestEmbedding(HttpExchange exchange, String corsOrigin) throws IOException {
        EmbeddingConfig embedding = config.getKnowledgeBase().getEmbedding();
        if (!embedding.isConfigured()) {
            WebUtils.sendJson(exchange, 503, WebUtils.errorJson("Embedding 未配置"), corsOrigin);
            return;
        }
        long start = System.currentTimeMillis();
        try {
            List<float[]> probe = embeddingProvider.embed(List.of("连接测试"));
            long elapsedMs = System.currentTimeMillis() - start;
            ObjectNode result = WebUtils.MAPPER.createObjectNode();
            result.put("success", true);
            result.put("dimension", probe.isEmpty() ? 0 : probe.get(0).length);
            result.put("elapsedMs", elapsedMs);
            WebUtils.sendJson(exchange, 200, result, corsOrigin);
        } catch (KnowledgeBaseException e) {
            ObjectNode result = WebUtils.errorJson("连接失败: " + e.getMessage());
            WebUtils.sendJson(exchange, 200, result, corsOrigin);
        }
    }

    // ==================== 知识库 CRUD ====================

    private void handleListBases(HttpExchange exchange, String corsOrigin) throws IOException {
        ArrayNode bases = WebUtils.MAPPER.createArrayNode();
        for (String kbId : service.listKnowledgeBaseIds()) {
            ObjectNode node = WebUtils.MAPPER.createObjectNode();
            node.put("kbId", kbId);
            try {
                node.put("count", service.count(kbId));
            } catch (KnowledgeBaseException e) {
                node.put("count", -1);
            }
            // 物理名只来自 Catalog 的登记值：没有登记就是 JSON null（前端显示"尚未获取"），
            // 绝不在这里按命名规则现推一个——那会让界面显示的名字和真实集合名不一致（FR-N01 #4）。
            String physicalName = service.physicalName(kbId);
            if (physicalName == null) {
                node.putNull("physicalName");
            } else {
                node.put("physicalName", physicalName);
            }
            node.put("storeType", service.storeType());
            // 实现轨：前端据此显示「本地」/「语义」徽标。旧条目缺省 vector（零迁移），
            // 因此这里直接问服务，而不是让前端按"有没有向量库配置"猜。
            node.put("backend", service.isLocal(kbId)
                    ? KnowledgeBaseCatalog.BACKEND_LOCAL : KnowledgeBaseCatalog.BACKEND_VECTOR);
            node.put("documentCount", service.documentCount(kbId));
            node.put("chunkCount", service.localChunkCount(kbId));
            bases.add(node);
        }
        WebUtils.sendJson(exchange, 200, bases, corsOrigin);
    }

    /**
     * POST /bases/name-preview：预览建库会使用的物理集合名（FR-N01）。
     *
     * <p>严格只读：不建集合、不写 Catalog、不触发迁移——预览接口一旦有副作用，用户在弹窗里
     * 来回改几次名字就会留下若干空集合。真正创建时 {@code createBase} 走同一份
     * {@link com.zl.ai.gladosclaw.knowledge.PhysicalNamePolicy#resolve}，预览与实际结果不会漂移。</p>
     */
    private void handlePreviewBaseName(HttpExchange exchange, String corsOrigin) throws IOException {
        String body = WebUtils.readRequestBodyLimited(exchange);
        JsonNode json = WebUtils.MAPPER.readTree(body == null ? "{}" : body);
        String name = json.has("name") ? json.get("name").asText("").trim() : "";
        String alias = json.has("alias") ? json.get("alias").asText("") : null;
        String backend = resolveBackend(json);
        if (backend == null) {
            WebUtils.sendJson(exchange, 400, WebUtils.errorJson("存储方式只能是 local 或 vector"), corsOrigin);
            return;
        }

        if (!WebUtils.isValidIdentifier(name)) {
            WebUtils.sendJson(exchange, 400, WebUtils.errorJson("知识库名称无效"), corsOrigin);
            return;
        }
        String aliasError = com.zl.ai.gladosclaw.knowledge.PhysicalNamePolicy.validateAlias(alias);
        if (aliasError != null) {
            WebUtils.sendJson(exchange, 400, WebUtils.errorJson(aliasError), corsOrigin);
            return;
        }

        try {
            var resolved = service.previewPhysicalName(name, alias, backend);
            ObjectNode result = WebUtils.MAPPER.createObjectNode();
            result.put("physicalName", resolved.physicalName());
            if (resolved.readableSlug() == null) {
                result.putNull("readableSlug");
            } else {
                result.put("readableSlug", resolved.readableSlug());
            }
            result.put("systemName", resolved.systemName());
            result.put("readable", resolved.readable());
            ArrayNode warnings = result.putArray("warnings");
            for (String warning : resolved.warnings()) {
                warnings.add(warning);
            }
            WebUtils.sendJson(exchange, 200, result, corsOrigin);
        } catch (KnowledgeBaseException e) {
            WebUtils.sendJson(exchange, 502, errorJsonWithCode(e), corsOrigin);
        }
    }

    /**
     * POST /bases：{@code {name, alias?, backend?}}。{@code alias} 是可选的可读别名（FR-N02），
     * 不传时由 {@link com.zl.ai.gladosclaw.knowledge.PhysicalNamePolicy} 从 name 抽可读段；
     * 抽不出可读段时退回系统标识名，并在预览接口的 warnings 里明确告知用户。
     *
     * <p>{@code backend} 省略时取 {@code local}（默认轨，零配置）；显式传 {@code vector} 才走
     * 向量库链路，此时若向量库/embedding 未配置才返回 503——不能再像以前那样"没配向量库就
     * 连建库按钮都用不了"。</p>
     */
    private void handleCreateBase(HttpExchange exchange, String corsOrigin) throws IOException {
        String body = WebUtils.readRequestBodyLimited(exchange);
        JsonNode json = WebUtils.MAPPER.readTree(body);
        String kbId = json.has("name") ? json.get("name").asText().trim() : "";
        // 可选别名（FR-N02）：与 /bases/name-preview 共用同一份 PhysicalNamePolicy 校验与解析，
        // 否则"预览看到的名字"和"真正建出来的名字"会漂移，用户会以为自己填的别名没生效。
        String alias = json.has("alias") ? json.get("alias").asText("").trim() : "";
        String backend = resolveBackend(json);
        if (backend == null) {
            WebUtils.sendJson(exchange, 400, WebUtils.errorJson("存储方式只能是 local 或 vector"), corsOrigin);
            return;
        }
        if (KnowledgeBaseCatalog.BACKEND_VECTOR.equals(backend) && !config.getKnowledgeBase().isUsable()) {
            WebUtils.sendJson(exchange, 503,
                    WebUtils.errorJson("高级模式需要先配置向量库与向量化模型"), corsOrigin);
            return;
        }
        if (!WebUtils.isValidIdentifier(kbId)) {
            WebUtils.sendJson(exchange, 400, WebUtils.errorJson("知识库名称无效"), corsOrigin);
            return;
        }
        String aliasError = com.zl.ai.gladosclaw.knowledge.PhysicalNamePolicy.validateAlias(alias);
        if (aliasError != null) {
            WebUtils.sendJson(exchange, 400, WebUtils.errorJson(aliasError), corsOrigin);
            return;
        }
        if (service.exists(kbId)) {
            WebUtils.sendJson(exchange, 409, WebUtils.errorJson("知识库 '" + kbId + "' 已存在"), corsOrigin);
            return;
        }

        try {
            service.createBase(kbId, alias.isEmpty() ? null : alias, backend);
        } catch (KnowledgeBaseException e) {
            WebUtils.sendJson(exchange, 502, errorJsonWithCode(e), corsOrigin);
            return;
        }
        ObjectNode created = WebUtils.successJson("知识库 '" + kbId + "' 已创建");
        created.put("backend", backend);
        String physicalName = service.physicalName(kbId);
        if (physicalName == null) {
            created.putNull("physicalName");
        } else {
            created.put("physicalName", physicalName);
        }
        WebUtils.sendJson(exchange, 201, created, corsOrigin);
    }

    /**
     * 解析请求里的 {@code backend}：省略/空白取默认轨 {@code local}；未知值返回 {@code null}
     * 让调用方转 400，不静默猜一个——猜错会让用户以为自己在用向量检索，实际只建了本地索引。
     */
    private String resolveBackend(JsonNode json) {
        String raw = json != null && json.has("backend") ? json.get("backend").asText("").trim() : "";
        if (raw.isEmpty()) {
            return KnowledgeBaseCatalog.BACKEND_LOCAL;
        }
        String normalized = raw.toLowerCase(java.util.Locale.ROOT);
        if (KnowledgeBaseCatalog.BACKEND_LOCAL.equals(normalized)
                || KnowledgeBaseCatalog.BACKEND_VECTOR.equals(normalized)) {
            return normalized;
        }
        return null;
    }

    private void handleDeleteBase(HttpExchange exchange, String kbId, String corsOrigin) throws IOException {
        if (!service.exists(kbId)) {
            WebUtils.sendJson(exchange, 404, WebUtils.errorJson("知识库 '" + kbId + "' 不存在"), corsOrigin);
            return;
        }
        try {
            service.deleteBase(kbId);
        } catch (KnowledgeBaseException e) {
            WebUtils.sendJson(exchange, 502, errorJsonWithCode(e), corsOrigin);
            return;
        }
        WebUtils.sendJson(exchange, 200, WebUtils.successJson("知识库 '" + kbId + "' 已删除"), corsOrigin);
    }

    /**
     * POST /bases/{kb}/ingest：双模式，由请求体是否带 {@code source} 对象决定（§10 接口契约）。
     *
     * <ul>
     *   <li>带 {@code source}：受控来源入库，返回逐文档结构化状态（FR-D04），HTTP 状态按状态区分；</li>
     *   <li>不带 {@code source}：旧 {@code {title,text}} 路径，响应格式保持不变（兼容旧客户端）。</li>
     * </ul>
     */
    private void handleIngest(HttpExchange exchange, String kbId, String corsOrigin) throws IOException {
        if (!service.exists(kbId)) {
            WebUtils.sendJson(exchange, 404, WebUtils.errorJson("知识库 '" + kbId + "' 不存在"), corsOrigin);
            return;
        }
        String body = WebUtils.readRequestBodyLimited(exchange);
        JsonNode json = WebUtils.MAPPER.readTree(body);
        if (json != null && json.has("source") && json.get("source").isObject()) {
            handleIdentityIngest(exchange, kbId, json, corsOrigin);
            return;
        }

        String title = json != null && json.has("title") ? json.get("title").asText("") : "";
        String text = json != null && json.has("text") ? json.get("text").asText("") : "";
        if (text.isBlank()) {
            WebUtils.sendJson(exchange, 400, WebUtils.errorJson("入库文本不能为空"), corsOrigin);
            return;
        }

        int chunks;
        try {
            chunks = service.ingest(kbId, List.of(new IngestSource(title, text)));
        } catch (KnowledgeBaseException e) {
            WebUtils.sendJson(exchange, 502, errorJsonWithCode(e), corsOrigin);
            return;
        }
        ObjectNode result = WebUtils.successJson("入库成功");
        result.put("chunks", chunks);
        WebUtils.sendJson(exchange, 200, result, corsOrigin);
    }

    /**
     * 受控来源入库（FR-D02/D04）：只从请求体取 title/text/source/mode 四项，其余字段一律忽略——
     * 客户端不能自带 documentId 或任意 metadata 来影响身份与删除范围。
     */
    private void handleIdentityIngest(HttpExchange exchange, String kbId, JsonNode json, String corsOrigin)
            throws IOException {
        JsonNode sourceNode = json.get("source");
        String title = json.has("title") ? json.get("title").asText("") : "";
        String text = json.has("text") ? json.get("text").asText("") : "";
        String kind = sourceNode.has("kind") ? sourceNode.get("kind").asText("") : "";
        String scopeId = sourceNode.has("scopeId") ? sourceNode.get("scopeId").asText("") : "";
        String relativePath = sourceNode.has("relativePath") ? sourceNode.get("relativePath").asText("") : "";

        // 未知/缺省 mode 视为 append；给了无法识别的字面量则明确 400，不静默当成 append——
        // 那会让"用户以为在替换"变成"悄悄追加新版本，旧片段残留"。
        com.zl.ai.gladosclaw.knowledge.IngestDocument.Mode mode =
                com.zl.ai.gladosclaw.knowledge.IngestDocument.Mode.APPEND;
        if (json.has("mode") && !json.get("mode").isNull()) {
            String rawMode = json.get("mode").asText("").trim();
            if (!rawMode.isEmpty()) {
                try {
                    mode = com.zl.ai.gladosclaw.knowledge.IngestDocument.Mode.valueOf(rawMode.toUpperCase(Locale.ROOT));
                } catch (IllegalArgumentException e) {
                    WebUtils.sendJson(exchange, 400, WebUtils.errorJson("不支持的 mode: " + rawMode), corsOrigin);
                    return;
                }
            }
        }

        com.zl.ai.gladosclaw.knowledge.IngestOutcome outcome;
        try {
            outcome = service.ingestDocument(kbId, new com.zl.ai.gladosclaw.knowledge.IngestDocument(
                    title, text,
                    new com.zl.ai.gladosclaw.knowledge.IngestDocument.Source(kind, scopeId, relativePath),
                    mode));
        } catch (KnowledgeBaseException e) {
            // 请求侧的问题（来源不合法、范围不属于本库、正文为空）不是网关故障：批量队列按
            // HTTP 状态区分"这个文件本身不行"与"服务暂时不可用"，回 502 会让前端把确定性
            // 参数错误当成可重试故障，从而对同一个文件反复重试（FR-B03）。
            String code = e.error() == null ? null : e.error().code();
            boolean clientError = "invalid_source".equals(code) || "empty_content".equals(code)
                    || "scope_not_found".equals(code) || "document_not_tracked".equals(code);
            WebUtils.sendJson(exchange, clientError ? 400 : 502, errorJsonWithCode(e), corsOrigin);
            return;
        }

        ObjectNode result = WebUtils.MAPPER.createObjectNode();
        result.put("success", outcome.success());
        result.put("status", outcome.wireStatus());
        putNullable(result, "documentId", outcome.documentId());
        putNullable(result, "sourceKey", outcome.sourceKey());
        putNullable(result, "title", outcome.title());
        putNullable(result, "relativePath", outcome.relativePath());
        result.put("chunks", outcome.chunks());
        putNullable(result, "message", outcome.message());

        int httpStatus;
        switch (outcome.status()) {
            case CREATED, SKIPPED_UNCHANGED -> httpStatus = 200;
            case CONFLICT -> {
                httpStatus = 409;
                result.put("code", outcome.errorCode());
            }
            case PARTIAL -> {
                // 部分完成绝不是成功：200 + success:false，让前端能明确提示"需一致性检查"。
                httpStatus = 200;
                result.put("code", outcome.errorCode());
            }
            default -> {
                httpStatus = 502;
                if (outcome.errorCode() != null) {
                    result.put("code", outcome.errorCode());
                }
            }
        }
        WebUtils.sendJson(exchange, httpStatus, result, corsOrigin);
    }

    private void handleSearch(HttpExchange exchange, String kbId, String corsOrigin) throws IOException {
        if (!service.exists(kbId)) {
            WebUtils.sendJson(exchange, 404, WebUtils.errorJson("知识库 '" + kbId + "' 不存在"), corsOrigin);
            return;
        }
        String body = WebUtils.readRequestBodyLimited(exchange);
        JsonNode json = WebUtils.MAPPER.readTree(body);
        String query = json != null && json.has("query") ? json.get("query").asText("") : "";
        int topK = json != null && json.has("topK") ? json.get("topK").asInt() : 0;
        // 可选文档过滤（FR-R01）：不传/空白 = 全库检索，语义与旧版完全一致。
        String documentId = json != null && json.has("documentId") ? json.get("documentId").asText("").trim() : "";

        List<VectorHit> hits;
        try {
            hits = service.retrieve(kbId, query, topK, documentId.isEmpty() ? null : documentId);
        } catch (KnowledgeBaseException e) {
            WebUtils.sendJson(exchange, 502, errorJsonWithCode(e), corsOrigin);
            return;
        }

        ArrayNode result = WebUtils.MAPPER.createArrayNode();
        for (VectorHit hit : hits) {
            ObjectNode node = WebUtils.MAPPER.createObjectNode();
            node.put("docId", hit.docId());
            node.put("score", hit.score());
            node.put("text", hit.text());
            node.set("metadata", WebUtils.MAPPER.valueToTree(hit.metadata()));
            result.add(node);
        }
        WebUtils.sendJson(exchange, 200, result, corsOrigin);
    }

    /**
     * GET /bases/{kb}/documents：分页文档清单（FR-C01/§10）。
     *
     * <p>旧版登记没有 {@code documentId}，用 {@code hasIdentity=false} 显式标记，而不是拿标题
     * 伪造一个身份——前端据此提示"该文档需重新入库才能按文档过滤/精确删除"。</p>
     */
    private void handleListDocuments(HttpExchange exchange, String kbId, String corsOrigin) throws IOException {
        if (!service.exists(kbId)) {
            WebUtils.sendJson(exchange, 404, WebUtils.errorJson("知识库 '" + kbId + "' 不存在"), corsOrigin);
            return;
        }
        int offset = Math.max(0, intQueryParam(exchange, "offset", 0));
        int limit = intQueryParam(exchange, "limit", 0);
        String query = WebUtils.queryParam(exchange, "q");
        String scopeId = WebUtils.queryParam(exchange, "scopeId");

        var page = service.documentsPage(kbId, offset, limit, query, scopeId);
        ObjectNode result = WebUtils.MAPPER.createObjectNode();
        result.put("total", page.total());
        result.put("offset", offset);
        result.put("limit", limit);
        ArrayNode documents = result.putArray("documents");
        for (var document : page.documents()) {
            ObjectNode node = documents.addObject();
            putNullable(node, "documentId", document.documentId());
            putNullable(node, "sourceKey", document.sourceKey());
            putNullable(node, "title", document.title());
            putNullable(node, "relativePath", document.relativePath());
            node.put("chunks", document.chunkCount());
            node.put("ingestedAt", document.ingestedAt());
            putNullable(node, "scopeId", document.scopeId());
            putNullable(node, "contentHash", document.contentHash());
            node.put("identityVersion", document.identityVersion());
            node.put("hasIdentity", document.documentId() != null && !document.documentId().isBlank());
        }
        WebUtils.sendJson(exchange, 200, result, corsOrigin);
    }

    /**
     * DELETE /bases/{kb}/documents?key=&confirm=true：按稳定身份精确删除（FR-R03）。
     *
     * <p>删除不可逆，必须显式确认：未确认时返回 400 {@code confirm_required} 并在消息里说明
     * 将要删除多少分段，让用户在真正执行前看到影响面。同一标题对应多篇登记时返回 409
     * {@code document_ambiguous}，绝不退化成"按标题删掉一批同名文档"。</p>
     */
    private void handleDeleteDocument(HttpExchange exchange, String kbId, String corsOrigin) throws IOException {
        if (!service.exists(kbId)) {
            WebUtils.sendJson(exchange, 404, WebUtils.errorJson("知识库 '" + kbId + "' 不存在"), corsOrigin);
            return;
        }
        String key = WebUtils.queryParam(exchange, "key");
        if (key == null || key.isBlank()) {
            WebUtils.sendJson(exchange, 400, WebUtils.errorJson("key 不能为空"), corsOrigin);
            return;
        }
        if (key.length() > MAX_DOCUMENT_KEY_LENGTH) {
            WebUtils.sendJson(exchange, 400, WebUtils.errorJson("key 过长"), corsOrigin);
            return;
        }

        // key 通常是 documentId；为兼容旧调用方也接受 sourceKey——不是 doc_ 开头时经 Catalog 解析
        // 归一成稳定身份，解析不到就按原样交给服务层走旧路径（可能 document_ambiguous）。
        var entry = service.findDocument(kbId, key);
        if (entry == null) {
            ObjectNode notFound = WebUtils.errorJson("未找到文档 '" + key + "' 的登记信息");
            notFound.put("code", "document_not_tracked");
            WebUtils.sendJson(exchange, 404, notFound, corsOrigin);
            return;
        }
        String documentId = entry.documentId() != null && !entry.documentId().isBlank()
                ? entry.documentId()
                : key;

        if (!isDeleteConfirmed(exchange)) {
            ObjectNode result = WebUtils.errorJson("删除不可撤销：将删除文档「"
                    + (entry.title() == null ? "" : entry.title()) + "」的 " + entry.chunkCount()
                    + " 个分段，请传入 confirm=true 确认");
            result.put("code", "confirm_required");
            result.put("deletedChunks", entry.chunkCount());
            WebUtils.sendJson(exchange, 400, result, corsOrigin);
            return;
        }

        int deleted;
        try {
            deleted = service.deleteDocumentById(kbId, documentId);
        } catch (KnowledgeBaseException e) {
            if ("document_ambiguous".equals(e.error().code())) {
                WebUtils.sendJson(exchange, 409, errorJsonWithCode(e), corsOrigin);
            } else if ("document_not_tracked".equals(e.error().code())) {
                WebUtils.sendJson(exchange, 404, errorJsonWithCode(e), corsOrigin);
            } else {
                WebUtils.sendJson(exchange, 502, errorJsonWithCode(e), corsOrigin);
            }
            return;
        }
        ObjectNode result = WebUtils.successJson("已删除文档");
        result.put("deletedChunks", deleted);
        WebUtils.sendJson(exchange, 200, result, corsOrigin);
    }

    /** 确认标志：{@code ?confirm=true} 或请求体 {@code {"confirm":true}} 二者之一。 */
    private boolean isDeleteConfirmed(HttpExchange exchange) throws IOException {
        if ("true".equalsIgnoreCase(WebUtils.queryParam(exchange, "confirm"))) {
            return true;
        }
        String body = WebUtils.readRequestBodyLimited(exchange);
        if (body == null || body.isBlank()) {
            return false;
        }
        JsonNode json = WebUtils.MAPPER.readTree(body);
        return json != null && json.path("confirm").asBoolean(false);
    }

    /** GET /bases/{kb}/scopes：列出该库的导入来源范围（§4.6）。 */
    private void handleListScopes(HttpExchange exchange, String kbId, String corsOrigin) throws IOException {
        if (!service.exists(kbId)) {
            WebUtils.sendJson(exchange, 404, WebUtils.errorJson("知识库 '" + kbId + "' 不存在"), corsOrigin);
            return;
        }
        ArrayNode scopes = WebUtils.MAPPER.createArrayNode();
        for (var scope : service.listScopes(kbId)) {
            scopes.add(scopeJson(scope));
        }
        ObjectNode result = WebUtils.MAPPER.createObjectNode();
        result.set("scopes", scopes);
        WebUtils.sendJson(exchange, 200, result, corsOrigin);
    }

    /** POST /bases/{kb}/scopes：新建一个来源范围（服务端发号，浏览器只回传 scopeId）。 */
    private void handleCreateScope(HttpExchange exchange, String kbId, String corsOrigin) throws IOException {
        if (!service.exists(kbId)) {
            WebUtils.sendJson(exchange, 404, WebUtils.errorJson("知识库 '" + kbId + "' 不存在"), corsOrigin);
            return;
        }
        String body = WebUtils.readRequestBodyLimited(exchange);
        JsonNode json = WebUtils.MAPPER.readTree(body == null ? "{}" : body);
        String name = json.has("name") ? json.get("name").asText("") : "";
        try {
            var scope = service.createScope(kbId, name);
            WebUtils.sendJson(exchange, 201, scopeJson(scope), corsOrigin);
        } catch (KnowledgeBaseException e) {
            WebUtils.sendJson(exchange, 502, errorJsonWithCode(e), corsOrigin);
        }
    }

    private ObjectNode scopeJson(com.zl.ai.gladosclaw.knowledge.KnowledgeScopeStore.Scope scope) {
        ObjectNode node = WebUtils.MAPPER.createObjectNode();
        node.put("scopeId", scope.scopeId());
        node.put("name", scope.name());
        node.put("createdAt", scope.createdAt());
        node.put("lastUsedAt", scope.lastUsedAt());
        return node;
    }

    /** 查询参数里的整数值；缺失/非法时用默认值。 */
    private int intQueryParam(HttpExchange exchange, String name, int defaultValue) {
        String raw = WebUtils.queryParam(exchange, name);
        if (raw == null || raw.isBlank()) {
            return defaultValue;
        }
        try {
            return Integer.parseInt(raw.trim());
        } catch (NumberFormatException e) {
            return defaultValue;
        }
    }

    /** 可空字段统一写成 JSON null（而不是空串），让前端能区分"没有这个值"与"值是空字符串"。 */
    private static void putNullable(ObjectNode node, String field, String value) {
        if (value == null) {
            node.putNull(field);
        } else {
            node.put(field, value);
        }
    }

    /** 统一错误响应：带上结构化 code，供前端区分"不支持的能力"等场景展示不同提示。 */
    private ObjectNode errorJsonWithCode(KnowledgeBaseException e) {
        ObjectNode result = WebUtils.errorJson(e.getMessage());
        result.put("code", e.error().code());
        result.put("retryable", e.error().retryable());
        return result;
    }
}
