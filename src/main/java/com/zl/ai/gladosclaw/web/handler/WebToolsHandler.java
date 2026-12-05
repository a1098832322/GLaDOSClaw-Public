package com.zl.ai.gladosclaw.web.handler;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;
import com.zl.ai.gladosclaw.config.Config;
import com.zl.ai.gladosclaw.config.ToolsConfig;
import com.zl.ai.gladosclaw.logger.GladosClawLogger;
import com.zl.ai.gladosclaw.security.AuditLog;
import com.zl.ai.gladosclaw.security.OperatorAuthorization;
import com.zl.ai.gladosclaw.security.OperatorScopes;
import com.zl.ai.gladosclaw.web.SecurityMiddleware;
import com.zl.ai.gladosclaw.web.WebUtils;
import com.zl.ai.gladosclaw.webtools.ApiIntegrationAnalyzer;
import com.zl.ai.gladosclaw.webtools.BraveSearchProvider;
import com.zl.ai.gladosclaw.webtools.BuiltinDescriptors;
import com.zl.ai.gladosclaw.webtools.BuiltinFetchProvider;
import com.zl.ai.gladosclaw.webtools.DeclarativeFetchProvider;
import com.zl.ai.gladosclaw.webtools.DeclarativeSearchProvider;
import com.zl.ai.gladosclaw.webtools.DescriptorValidator;
import com.zl.ai.gladosclaw.webtools.IntegrationCategory;
import com.zl.ai.gladosclaw.webtools.IntegrationDescriptor;
import com.zl.ai.gladosclaw.webtools.IntegrationStore;
import com.zl.ai.gladosclaw.webtools.MediaIntegrationService;
import com.zl.ai.gladosclaw.webtools.PrivateNetworkAudit;
import com.zl.ai.gladosclaw.webtools.PrivateNetworkConfirmationRequiredException;
import com.zl.ai.gladosclaw.webtools.PrivateNetworkPolicy;
import com.zl.ai.gladosclaw.webtools.PreparedRequest;
import com.zl.ai.gladosclaw.webtools.SecretStore;
import com.zl.ai.gladosclaw.webtools.WebFetchProvider;
import com.zl.ai.gladosclaw.webtools.WebFetchResult;
import com.zl.ai.gladosclaw.webtools.WebSearchResponse;
import com.zl.ai.gladosclaw.webtools.WebSearchResult;
import com.zl.ai.gladosclaw.webtools.WebToolException;
import com.zl.ai.gladosclaw.webtools.WebToolHolder;

import java.io.IOException;
import java.net.InetAddress;
import java.net.URI;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * 网络工具 REST API（需求 §12）：搜索/抓取配置、集成描述符管理、连接测试、
 * 干跑与 AI 文档分析。
 *
 * <p>安全约定：</p>
 * <ul>
 *   <li>所有端点先经 {@link SecurityMiddleware#preCheck(HttpExchange)}；</li>
 *   <li>密钥只写不读——响应里只出现 {@code configured} 布尔值，绝不回显明文；</li>
 *   <li>错误统一为 {@code {error}}，描述符校验错误额外带
 *       {@code {errors:[{path,message}]}}；</li>
 *   <li>未知字段一律忽略（{@link DeserializationFeature#FAIL_ON_UNKNOWN_PROPERTIES}
 *       关闭），不因前端/未来版本多传字段而失败。</li>
 * </ul>
 */
public class WebToolsHandler {

    private static final GladosClawLogger logger = GladosClawLogger.getLogger("web");

    private static final ObjectMapper MAPPER = new ObjectMapper()
            .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);

    private static final String PREFIX = WebUtils.API_WEB_TOOLS;
    private static final String INTEGRATIONS = PREFIX + "/integrations";
    private static final String ENABLE_SUFFIX = "/enable";

    private static final String DEEPSEEK_SEARCH_ID = "deepseek-search";
    private static final String DEEPSEEK_FETCH_ID = "deepseek-fetch";

    private static final String CHOICE_ONCE = "ONCE";
    private static final String CHOICE_ALWAYS = "ALWAYS";

    private static final int DEFAULT_MAX_RESULTS = 5;
    private static final int DEFAULT_TEST_COUNT = 2;
    private static final int DEFAULT_FETCH_MAX_CHARS = 5000;
    private static final int PREVIEW_LENGTH = 500;
    private static final int DEFAULT_AUDIT_LIMIT = 50;
    private static final int MAX_AUDIT_LIMIT = 500;

    /** /test 响应预览上限：避免把 base64/data URL 整段回显给前端。 */
    private static final int MAX_TEST_PREVIEW_CHARS = 400;
    private static final int MAX_TEST_PREVIEW_ARRAY_ITEMS = 20;
    private static final int MAX_TEST_PREVIEW_OBJECT_KEYS = 30;
    private static final int MAX_TEST_PREVIEW_DEPTH = 6;

    private static final Pattern DOMAIN_PATTERN = Pattern.compile(
            "[A-Za-z0-9]([A-Za-z0-9-]{0,61}[A-Za-z0-9])?"
                    + "(\\.[A-Za-z0-9]([A-Za-z0-9-]{0,61}[A-Za-z0-9])?)*");

    private final Config config;
    private final SecurityMiddleware security;
    private final WebToolHolder holder;
    /** 测试接缝；生产路径为 {@code null}，每次分析时按最新配置新建。 */
    private final ApiIntegrationAnalyzer analyzer;
    private final PrivateNetworkAudit audit;
    private final Runnable configSaver;
    private final DescriptorValidator validator = new DescriptorValidator();

    public WebToolsHandler(Config config, SecurityMiddleware security, WebToolHolder holder,
                           ApiIntegrationAnalyzer analyzer, PrivateNetworkAudit audit,
                           Runnable configSaver) {
        this.config = config;
        this.security = security;
        this.holder = holder;
        this.analyzer = analyzer;
        this.audit = audit;
        this.configSaver = configSaver == null ? () -> { } : configSaver;
    }

    // ------------------------------------------------------------------
    // 路由
    // ------------------------------------------------------------------

    public void handle(HttpExchange exchange) throws IOException {
        if (!security.preCheck(exchange)) {
            return;
        }
        String path = exchange.getRequestURI().getPath();
        String method = exchange.getRequestMethod();
        String corsOrigin = config.getGateway().getCorsOrigin();

        try {
            dispatch(exchange, path, method, corsOrigin);
        } catch (WebUtils.RequestBodyTooLargeException e) {
            WebUtils.sendPayloadTooLarge(exchange, corsOrigin);
        } catch (ApiException e) {
            ObjectNode body = WebUtils.errorJson(e.getMessage());
            if (!e.errors.isEmpty()) {
                body.set("errors", MAPPER.valueToTree(e.errors));
            }
            WebUtils.sendJson(exchange, e.status, body, corsOrigin);
        } catch (IOException e) {
            throw e;
        } catch (Exception e) {
            // 只记录异常类型：异常消息可能携带替换后的 URL/请求体，避免密钥落日志。
            logger.error("Web tools API error", Map.of(
                    "type", e.getClass().getSimpleName()));
            WebUtils.sendJson(exchange, 500, WebUtils.internalErrorJson(), corsOrigin);
        }
    }

    private void dispatch(HttpExchange exchange, String path, String method, String corsOrigin)
            throws IOException {
        if (PREFIX.equals(path) || (PREFIX + "/").equals(path)) {
            if (WebUtils.HTTP_METHOD_GET.equals(method)) {
                WebUtils.sendJson(exchange, 200, buildState(), corsOrigin);
            } else {
                methodNotAllowed(exchange, corsOrigin);
            }
            return;
        }
        switch (path) {
            case PREFIX + "/search" -> {
                if (WebUtils.HTTP_METHOD_PUT.equals(method)) {
                    handlePutSearch(exchange, corsOrigin);
                } else {
                    methodNotAllowed(exchange, corsOrigin);
                }
            }
            case PREFIX + "/fetch" -> {
                if (WebUtils.HTTP_METHOD_PUT.equals(method)) {
                    handlePutFetch(exchange, corsOrigin);
                } else {
                    methodNotAllowed(exchange, corsOrigin);
                }
            }
            case PREFIX + "/private-network" -> {
                if (WebUtils.HTTP_METHOD_PUT.equals(method)) {
                    handlePutPrivateNetwork(exchange, corsOrigin);
                } else {
                    methodNotAllowed(exchange, corsOrigin);
                }
            }
            case PREFIX + "/test" -> {
                if (WebUtils.HTTP_METHOD_POST.equals(method)) {
                    handleTest(exchange, corsOrigin);
                } else {
                    methodNotAllowed(exchange, corsOrigin);
                }
            }
            case PREFIX + "/analyze" -> {
                if (WebUtils.HTTP_METHOD_POST.equals(method)) {
                    handleAnalyze(exchange, corsOrigin);
                } else {
                    methodNotAllowed(exchange, corsOrigin);
                }
            }
            case PREFIX + "/dry-run" -> {
                if (WebUtils.HTTP_METHOD_POST.equals(method)) {
                    handleDryRun(exchange, corsOrigin);
                } else {
                    methodNotAllowed(exchange, corsOrigin);
                }
            }
            case PREFIX + "/audit" -> {
                if (WebUtils.HTTP_METHOD_GET.equals(method)) {
                    handleGetAudit(exchange, corsOrigin);
                } else {
                    methodNotAllowed(exchange, corsOrigin);
                }
            }
            case INTEGRATIONS -> {
                if (WebUtils.HTTP_METHOD_GET.equals(method)) {
                    handleGetIntegrations(exchange, corsOrigin);
                } else {
                    methodNotAllowed(exchange, corsOrigin);
                }
            }
            default -> {
                if (path.startsWith(INTEGRATIONS + "/")) {
                    dispatchIntegrationSubResource(exchange, path, method, corsOrigin);
                } else {
                    WebUtils.sendJson(exchange, 404, WebUtils.errorJson("未找到"), corsOrigin);
                }
            }
        }
    }

    private void dispatchIntegrationSubResource(HttpExchange exchange, String path, String method,
                                                String corsOrigin) throws IOException {
        String remainder = path.substring((INTEGRATIONS + "/").length());
        if (remainder.isEmpty() || remainder.contains("/") && !remainder.endsWith(ENABLE_SUFFIX)) {
            WebUtils.sendJson(exchange, 404, WebUtils.errorJson("未找到"), corsOrigin);
            return;
        }
        if (remainder.endsWith(ENABLE_SUFFIX)) {
            String id = remainder.substring(0, remainder.length() - ENABLE_SUFFIX.length());
            if (id.isEmpty() || id.contains("/")) {
                WebUtils.sendJson(exchange, 404, WebUtils.errorJson("未找到"), corsOrigin);
                return;
            }
            if (WebUtils.HTTP_METHOD_POST.equals(method)) {
                handleEnable(exchange, id, corsOrigin);
            } else {
                methodNotAllowed(exchange, corsOrigin);
            }
            return;
        }
        if (WebUtils.HTTP_METHOD_DELETE.equals(method)) {
            handleDelete(exchange, remainder, corsOrigin);
        } else {
            methodNotAllowed(exchange, corsOrigin);
        }
    }

    private static void methodNotAllowed(HttpExchange exchange, String corsOrigin)
            throws IOException {
        WebUtils.sendJson(exchange, 405, WebUtils.errorJson("Method not allowed"), corsOrigin);
    }

    // ------------------------------------------------------------------
    // GET /api/web-tools
    // ------------------------------------------------------------------

    private ObjectNode buildState() {
        List<IntegrationDescriptor> descriptors = holder.store().loadAll();

        ObjectNode root = MAPPER.createObjectNode();
        root.set("search", buildSearchState());
        root.set("fetch", buildFetchState());
        ObjectNode providers = MAPPER.createObjectNode();
        providers.set("search", buildSearchProviders(descriptors));
        providers.set("fetch", buildFetchProviders(descriptors));
        root.set("providers", providers);

        ArrayNode integrations = MAPPER.createArrayNode();
        for (IntegrationDescriptor descriptor : descriptors) {
            integrations.add(buildIntegrationCard(descriptor));
        }
        root.set("integrations", integrations);

        root.set("privateNetwork", buildPrivateNetworkNode());
        root.set("warnings", MAPPER.valueToTree(holder.warnings()));

        // WT-07：分析器不可用时前端据此禁用 AI 分析入口，避免点击后才 503。
        ApiIntegrationAnalyzer activeAnalyzer = currentAnalyzer();
        root.put("analysisAvailable", activeAnalyzer.available());
        if (activeAnalyzer.unavailableReason() == null) {
            root.putNull("analysisUnavailableReason");
        } else {
            root.put("analysisUnavailableReason", activeAnalyzer.unavailableReason());
        }
        return root;
    }

    private ObjectNode buildSearchState() {
        ToolsConfig.WebSearchConfig search = searchConfig();
        ObjectNode node = MAPPER.createObjectNode();
        node.put("provider", providerOrEmpty(search == null ? null : search.getProvider()));
        node.put("effectiveProvider", effectiveSearchProvider());
        node.put("available", holder.searchAvailable());
        node.put("error", holder.searchError());
        node.put("maxResults", configuredMaxResults());
        node.put("apiKeyConfigured", !searchApiKey().isBlank());
        return node;
    }

    private ObjectNode buildFetchState() {
        ToolsConfig.WebFetchConfig fetch = fetchConfig();
        ObjectNode node = MAPPER.createObjectNode();
        node.put("provider", providerOrEmpty(fetch == null ? null : fetch.getProvider()));
        node.put("effectiveProvider", effectiveFetchProvider());
        node.put("available", holder.fetchAvailable());
        node.put("error", holder.fetchError());
        node.put("allowOnlyPublicUrls", fetch == null || fetch.isAllowOnlyPublicUrls());
        return node;
    }

    private ArrayNode buildSearchProviders(List<IntegrationDescriptor> descriptors) {
        String effective = effectiveSearchProvider();
        String explicit = providerOrEmpty(searchConfig() == null
                ? null : searchConfig().getProvider());
        int maxResults = configuredMaxResults();

        ArrayNode providers = MAPPER.createArrayNode();
        // none
        ObjectNode none = providerNode("none", "none", "无（关闭搜索）", "SEARCH",
                true, true, true, null, List.of(), List.of(), null, 0);
        ObjectNode noneCapabilities = MAPPER.createObjectNode();
        ObjectNode noneSyntax = MAPPER.createObjectNode();
        noneSyntax.put("mode", IntegrationDescriptor.QuerySyntaxSpec.Mode.NONE.name());
        noneCapabilities.set("querySyntax", noneSyntax);
        none.set("capabilities", noneCapabilities);
        providers.add(none);

        // brave
        boolean braveActive = matches(explicit, "brave") || matches(effective, "brave");
        boolean braveConfigured = !searchApiKey().isBlank();
        IntegrationDescriptor.CapabilitiesSpec braveCapabilities =
                new BraveSearchProvider("", maxResults).capabilities();
        providers.add(providerNode("brave", "brave", "Brave 搜索", "SEARCH",
                true, braveConfigured,
                braveActive ? holder.searchAvailable() : braveConfigured,
                braveActive ? holder.searchError() : null,
                List.of(), List.of(), braveCapabilities, maxResults));

        // deepseek (built-in descriptor, optionally backed by secrets.json)
        IntegrationDescriptor deepSeek = BuiltinDescriptors.deepSeekSearch();
        boolean deepSeekActive = matchesAny(explicit, "deepseek", DEEPSEEK_SEARCH_ID)
                || matchesAny(effective, "deepseek", DEEPSEEK_SEARCH_ID);
        boolean deepSeekConfigured = secretsConfigured(deepSeek);
        providers.add(providerNode("deepseek", DEEPSEEK_SEARCH_ID,
                displayName(deepSeek), "SEARCH", false, deepSeekConfigured,
                deepSeekActive ? holder.searchAvailable() : deepSeekConfigured,
                deepSeekActive ? holder.searchError() : null,
                exposedArguments(deepSeek),
                secretFields(deepSeek, "DeepSeek API Key"),
                deepSeek.getCapabilities(), descriptorDefaultCount(deepSeek)));

        for (IntegrationDescriptor descriptor : descriptors) {
            if (descriptor.getCategory() != IntegrationCategory.SEARCH) {
                continue;
            }
            boolean active = matches(explicit, descriptor.getId())
                    || matches(effective, descriptor.getId());
            boolean configured = secretsConfigured(descriptor);
            providers.add(providerNode(descriptor.getId(), descriptor.getId(),
                    displayName(descriptor), "SEARCH", false, configured,
                    active ? holder.searchAvailable() : configured,
                    active ? holder.searchError() : null,
                    exposedArguments(descriptor),
                    secretFields(descriptor, null),
                    descriptor.getCapabilities(), descriptorDefaultCount(descriptor)));
        }
        return providers;
    }

    private ArrayNode buildFetchProviders(List<IntegrationDescriptor> descriptors) {
        String effective = effectiveFetchProvider();
        String explicit = providerOrEmpty(fetchConfig() == null
                ? null : fetchConfig().getProvider());

        ArrayNode providers = MAPPER.createArrayNode();

        // builtin
        boolean builtinActive = isBlankProvider(explicit) || matches(explicit, "builtin")
                || isBlankProvider(effective) || matches(effective, "builtin");
        ObjectNode urlArgument = MAPPER.createObjectNode();
        urlArgument.put("name", "url");
        urlArgument.put("type", "string");
        urlArgument.put("required", true);
        urlArgument.put("description", "目标 URL");
        ObjectNode builtinNode = providerNode("builtin", "builtin", "内置（本地抓取）",
                "FETCH", true, true, builtinActive ? holder.fetchAvailable() : true,
                builtinActive ? holder.fetchError() : null,
                List.of(), List.of(), null, 1);
        ArrayNode builtinArgs = MAPPER.createArrayNode();
        builtinArgs.add(urlArgument);
        builtinNode.set("arguments", builtinArgs);
        ObjectNode builtinCapabilities = MAPPER.createObjectNode();
        builtinCapabilities.put("supportsContent", true);
        builtinCapabilities.put("maxCount", 1);
        builtinNode.set("capabilities", builtinCapabilities);
        providers.add(builtinNode);

        // deepseek
        IntegrationDescriptor deepSeek = BuiltinDescriptors.deepSeekFetch();
        boolean deepSeekActive = matchesAny(explicit, "deepseek", DEEPSEEK_FETCH_ID)
                || matchesAny(effective, "deepseek", DEEPSEEK_FETCH_ID);
        boolean deepSeekConfigured = secretsConfigured(deepSeek);
        providers.add(providerNode("deepseek", DEEPSEEK_FETCH_ID,
                displayName(deepSeek), "FETCH", false, deepSeekConfigured,
                deepSeekActive ? holder.fetchAvailable() : deepSeekConfigured,
                deepSeekActive ? holder.fetchError() : null,
                exposedArguments(deepSeek),
                secretFields(deepSeek, "DeepSeek API Key"),
                deepSeek.getCapabilities(), 1));

        for (IntegrationDescriptor descriptor : descriptors) {
            if (descriptor.getCategory() != IntegrationCategory.FETCH) {
                continue;
            }
            boolean active = matches(explicit, descriptor.getId())
                    || matches(effective, descriptor.getId());
            boolean configured = secretsConfigured(descriptor);
            providers.add(providerNode(descriptor.getId(), descriptor.getId(),
                    displayName(descriptor), "FETCH", false, configured,
                    active ? holder.fetchAvailable() : configured,
                    active ? holder.fetchError() : null,
                    exposedArguments(descriptor),
                    secretFields(descriptor, null),
                    descriptor.getCapabilities(), 1));
        }
        return providers;
    }

    private ObjectNode providerNode(String id, String integrationId, String displayName,
                                    String category, boolean builtin, boolean configured,
                                    boolean available, String error,
                                    List<IntegrationDescriptor.ArgumentSpec> arguments,
                                    List<SecretField> secretFields,
                                    IntegrationDescriptor.CapabilitiesSpec capabilities,
                                    int defaultCount) {
        ObjectNode node = MAPPER.createObjectNode();
        node.put("id", id);
        node.put("integrationId", integrationId);
        node.put("displayName", displayName);
        node.put("category", category);
        node.put("builtin", builtin);
        node.put("configured", configured);
        node.put("available", available);
        node.put("error", error);

        ArrayNode args = MAPPER.createArrayNode();
        for (IntegrationDescriptor.ArgumentSpec argument : arguments) {
            args.add(MAPPER.valueToTree(argument));
        }
        node.set("arguments", args);

        ArrayNode secrets = MAPPER.createArrayNode();
        for (SecretField field : secretFields) {
            ObjectNode secret = MAPPER.createObjectNode();
            secret.put("name", field.name());
            secret.put("label", field.label());
            secret.put("configured", field.configured());
            secrets.add(secret);
        }
        node.set("secretFields", secrets);

        node.set("capabilities", capabilities == null
                ? MAPPER.createObjectNode() : MAPPER.valueToTree(capabilities));
        node.put("defaultCount", defaultCount);
        return node;
    }

    private ObjectNode buildIntegrationCard(IntegrationDescriptor descriptor) {
        String explicitSearch = providerOrEmpty(searchConfig() == null
                ? null : searchConfig().getProvider());
        String explicitFetch = providerOrEmpty(fetchConfig() == null
                ? null : fetchConfig().getProvider());

        ObjectNode card = MAPPER.createObjectNode();
        card.put("id", descriptor.getId());
        card.put("displayName", displayName(descriptor));
        card.put("category", descriptor.getCategory() == null
                ? null : descriptor.getCategory().name());
        card.put("version", descriptor.getVersion());
        card.put("builtin", false);
        card.put("activeSearch", descriptor.getCategory() == IntegrationCategory.SEARCH
                && (matches(explicitSearch, descriptor.getId())
                || matches(effectiveSearchProvider(), descriptor.getId())));
        card.put("activeFetch", descriptor.getCategory() == IntegrationCategory.FETCH
                && (matches(explicitFetch, descriptor.getId())
                || matches(effectiveFetchProvider(), descriptor.getId())));
        card.put("requiresPrivateConfirmation", descriptor.isRequiresPrivateConfirmation());
        card.put("secretsConfigured", secretsConfigured(descriptor));
        card.set("provenance", descriptor.getProvenance() == null
                ? MAPPER.nullNode() : MAPPER.valueToTree(descriptor.getProvenance()));
        return card;
    }

    private ObjectNode buildPrivateNetworkNode() {
        ToolsConfig.PrivateNetworkConfig cfg = privateNetworkConfig();
        ObjectNode node = MAPPER.createObjectNode();
        node.put("enabled", cfg.isEnabled());
        node.set("hosts", MAPPER.valueToTree(
                cfg.getHosts() == null ? List.of() : cfg.getHosts()));
        node.set("cidrs", MAPPER.valueToTree(
                cfg.getCidrs() == null ? List.of() : cfg.getCidrs()));
        node.put("allowResponseToExternalModel", cfg.isAllowResponseToExternalModel());
        return node;
    }

    private void handleGetIntegrations(HttpExchange exchange, String corsOrigin)
            throws IOException {
        ObjectNode response = MAPPER.createObjectNode();
        ArrayNode cards = MAPPER.createArrayNode();
        for (IntegrationDescriptor descriptor : holder.store().loadAll()) {
            cards.add(buildIntegrationCard(descriptor));
        }
        response.set("integrations", cards);
        WebUtils.sendJson(exchange, 200, response, corsOrigin);
    }

    // ------------------------------------------------------------------
    // PUT /api/web-tools/search
    // ------------------------------------------------------------------

    private void handlePutSearch(HttpExchange exchange, String corsOrigin) throws IOException {
        if (!requireAdmin(exchange, corsOrigin)) {
            return;
        }
        ObjectNode body = readJson(exchange);
        ToolsConfig.WebSearchConfig search = requireSearchConfig();

        String provider = body.has("provider") && !body.get("provider").isNull()
                ? body.get("provider").asText().trim()
                : providerOrEmpty(search.getProvider());
        String resolvedDescriptorId = resolveSearchProvider(provider);

        Map<String, String> secrets = readSecrets(body);
        if (isBlankProvider(provider) || matches(provider, "brave")) {
            if (Boolean.TRUE.equals(boolField(body, "clearApiKey"))) {
                search.setApiKey("");
            } else {
                String apiKey = secrets.get("apiKey");
                if (apiKey != null && !apiKey.isBlank()) {
                    search.setApiKey(apiKey);
                }
            }
        } else if (DEEPSEEK_SEARCH_ID.equals(resolvedDescriptorId)) {
            holder.secretStore().put(DEEPSEEK_SEARCH_ID, secrets);
        } else if (resolvedDescriptorId != null) {
            holder.secretStore().put(resolvedDescriptorId, secrets);
        } else if (matchesAny(provider, "deepseek", DEEPSEEK_SEARCH_ID)) {
            holder.secretStore().put(DEEPSEEK_SEARCH_ID, secrets);
        }

        Integer maxResults = intField(body, "maxResults");
        if (maxResults != null) {
            search.setMaxResults(Math.max(1, Math.min(50, maxResults)));
        } else if (search.getMaxResults() <= 0) {
            search.setMaxResults(DEFAULT_MAX_RESULTS);
        }

        search.setProvider(provider);
        configSaver.run();
        holder.reload();
        WebUtils.sendJson(exchange, 200, stateWithOk(), corsOrigin);
    }

    /**
     * 校验搜索提供方并返回需要写入密钥的描述符 id；未知时抛 400。
     * brave/none/空返回 null。
     */
    private String resolveSearchProvider(String provider) {
        if (isBlankProvider(provider) || matches(provider, "none")
                || matches(provider, "brave")) {
            return null;
        }
        if (matchesAny(provider, "deepseek", DEEPSEEK_SEARCH_ID)) {
            return DEEPSEEK_SEARCH_ID;
        }
        for (IntegrationDescriptor descriptor : holder.store().loadAll()) {
            if (descriptor.getCategory() == IntegrationCategory.SEARCH
                    && matches(provider, descriptor.getId())) {
                return descriptor.getId();
            }
        }
        throw new ApiException(400, "未知的网络搜索提供方: " + provider);
    }

    // ------------------------------------------------------------------
    // PUT /api/web-tools/fetch
    // ------------------------------------------------------------------

    private void handlePutFetch(HttpExchange exchange, String corsOrigin) throws IOException {
        if (!requireAdmin(exchange, corsOrigin)) {
            return;
        }
        ObjectNode body = readJson(exchange);
        ToolsConfig.WebFetchConfig fetch = requireFetchConfig();

        String provider = body.has("provider") && !body.get("provider").isNull()
                ? body.get("provider").asText().trim()
                : providerOrEmpty(fetch.getProvider());
        String resolvedDescriptorId = resolveFetchProvider(provider);

        Map<String, String> secrets = readSecrets(body);
        if (resolvedDescriptorId != null) {
            holder.secretStore().put(resolvedDescriptorId, secrets);
        }

        Boolean allowOnlyPublicUrls = boolField(body, "allowOnlyPublicUrls");
        if (allowOnlyPublicUrls != null) {
            fetch.setAllowOnlyPublicUrls(allowOnlyPublicUrls);
        }
        fetch.setProvider(provider);
        configSaver.run();
        holder.reload();
        WebUtils.sendJson(exchange, 200, stateWithOk(), corsOrigin);
    }

    /**
     * 校验抓取提供方并返回需要写入密钥的描述符 id；builtin/空返回 null。
     */
    private String resolveFetchProvider(String provider) {
        if (isBlankProvider(provider) || matches(provider, "builtin")) {
            return null;
        }
        if (matchesAny(provider, "deepseek", DEEPSEEK_FETCH_ID)) {
            return DEEPSEEK_FETCH_ID;
        }
        for (IntegrationDescriptor descriptor : holder.store().loadAll()) {
            if (descriptor.getCategory() == IntegrationCategory.FETCH
                    && matches(provider, descriptor.getId())) {
                return descriptor.getId();
            }
        }
        throw new ApiException(400, "未知的网页抓取提供方: " + provider);
    }

    // ------------------------------------------------------------------
    // PUT /api/web-tools/private-network
    // ------------------------------------------------------------------

    private void handlePutPrivateNetwork(HttpExchange exchange, String corsOrigin)
            throws IOException {
        if (!requireAdmin(exchange, corsOrigin)) {
            return;
        }
        ObjectNode body = readJson(exchange);
        ToolsConfig.PrivateNetworkConfig cfg = privateNetworkConfig();

        Boolean enabled = boolField(body, "enabled");
        if (enabled != null) {
            cfg.setEnabled(enabled);
        }

        JsonNode hostsNode = body.get("hosts");
        if (hostsNode != null && !hostsNode.isNull()) {
            if (!hostsNode.isArray()) {
                throw new ApiException(400, "hosts 必须是字符串数组");
            }
            Set<String> hosts = new LinkedHashSet<>();
            for (JsonNode item : hostsNode) {
                String entry = item == null || item.isNull() ? null : item.asText();
                String normalized = normalizeHostPortEntry(entry);
                if (normalized == null) {
                    throw new ApiException(400, "非法的内网地址条目: "
                            + (entry == null ? "" : entry)
                            + "（必须是精确 host:port，不支持通配符、路径或 CIDR）");
                }
                hosts.add(normalized);
            }
            List<String> previous = cfg.getHosts() == null
                    ? List.of() : new ArrayList<>(cfg.getHosts());
            cfg.setHosts(new ArrayList<>(hosts));
            // §10.4.3：新增/移除的 host 逐条留痕（ADD / REVOKE）。
            auditEntryChanges("host", previous, hosts);
        }

        JsonNode cidrsNode = body.get("cidrs");
        if (cidrsNode != null && !cidrsNode.isNull()) {
            if (!cidrsNode.isArray()) {
                throw new ApiException(400, "cidrs 必须是字符串数组");
            }
            Set<String> cidrs = new LinkedHashSet<>();
            for (JsonNode item : cidrsNode) {
                String entry = item == null || item.isNull() ? null : item.asText();
                String normalized = normalizeCidr(entry);
                if (normalized == null) {
                    throw new ApiException(400, "非法的网段条目: "
                            + (entry == null ? "" : entry)
                            + "（IPv4 形如 a.b.c.d/n，IPv6 形如 [addr]/n）");
                }
                cidrs.add(normalized);
            }
            List<String> previousCidrs = cfg.getCidrs() == null
                    ? List.of() : new ArrayList<>(cfg.getCidrs());
            cfg.setCidrs(new ArrayList<>(cidrs));
            // CIDR 同样逐条留痕，避免新增网段没有审计记录。
            auditEntryChanges("cidr", previousCidrs, cidrs);
        }

        Boolean allowExternal = boolField(body, "allowResponseToExternalModel");
        if (allowExternal != null) {
            cfg.setAllowResponseToExternalModel(allowExternal);
        }

        configSaver.run();
        ObjectNode response = MAPPER.createObjectNode();
        response.put("ok", true);
        response.set("privateNetwork", buildPrivateNetworkNode());
        WebUtils.sendJson(exchange, 200, response, corsOrigin);
    }

    // ------------------------------------------------------------------
    // POST /api/web-tools/test
    // ------------------------------------------------------------------

    private void handleTest(HttpExchange exchange, String corsOrigin) throws IOException {
        if (!requireAdmin(exchange, corsOrigin)) {
            return;
        }
        ObjectNode body = readJson(exchange);
        IntegrationCategory category = parseCategory(textField(body, "category"));
        if (category != IntegrationCategory.SEARCH && category != IntegrationCategory.FETCH
                && category != IntegrationCategory.IMAGE
                && category != IntegrationCategory.VIDEO) {
            throw new ApiException(400, "暂不支持测试该类别");
        }

        String provider = providerOrEmpty(textField(body, "provider"));
        boolean aiGenerated = Boolean.TRUE.equals(boolField(body, "aiGenerated"));
        String confirmation = normalizeChoice(textField(body, "privateConfirmation"));

        IntegrationDescriptor descriptor = null;
        Map<String, String> secrets = readSecrets(body);
        JsonNode descriptorNode = body.get("descriptor");
        if (descriptorNode != null && !descriptorNode.isNull()) {
            descriptor = normalizeAndValidate(descriptorNode);
            secrets = mergeSecrets(holder.secretStore().get(descriptor.getId()), secrets);
        }

        Map<String, Object> args = readArgs(body.get("args"));
        Map<String, Object> options = new LinkedHashMap<>();
        options.put("cache", false);
        if (CHOICE_ONCE.equals(confirmation) || CHOICE_ALWAYS.equals(confirmation)) {
            options.put("privateConfirmation", confirmation);
        }
        if (aiGenerated) {
            options.put("aiGenerated", true);
        }

        try {
            if (category == IntegrationCategory.SEARCH) {
                handleTestSearch(exchange, corsOrigin, provider, descriptor, args, secrets,
                        options, aiGenerated);
            } else if (category == IntegrationCategory.FETCH) {
                handleTestFetch(exchange, corsOrigin, provider, descriptor, args, secrets,
                        options, aiGenerated);
            } else {
                handleTestMedia(exchange, corsOrigin, category, provider, descriptor, args,
                        secrets, options);
            }
        } catch (PrivateNetworkConfirmationRequiredException e) {
            String descriptorId = e.getDescriptorId() != null ? e.getDescriptorId()
                    : (descriptor != null ? descriptor.getId() : provider);
            WebUtils.sendJson(exchange, 409,
                    privateConflict(e.getMessage(), e.getAssessment(), descriptorId,
                            aiGenerated), corsOrigin);
        } catch (WebToolException e) {
            Integer upstream = e.getHttpStatus();
            int status = upstream != null && upstream >= 400 && upstream < 500 ? 400 : 502;
            WebUtils.sendJson(exchange, status,
                    WebUtils.errorJson(scrubSecrets(e.getMessage(), secrets)), corsOrigin);
        }
    }

    private void handleTestSearch(HttpExchange exchange, String corsOrigin, String provider,
                                  IntegrationDescriptor descriptor, Map<String, Object> args,
                                  Map<String, String> secrets, Map<String, Object> options,
                                  boolean aiGenerated) throws IOException, WebToolException {
        Object queryValue = args.get("query");
        String query = queryValue == null ? "" : String.valueOf(queryValue).trim();
        if (query.isEmpty()) {
            throw new ApiException(400, "query 不能为空");
        }
        int count = clampInt(args.get("count"), DEFAULT_TEST_COUNT, 1, 50);
        Map<String, Object> extra = new LinkedHashMap<>(args);
        extra.remove("query");
        extra.remove("count");

        WebSearchResponse response;
        if (descriptor != null) {
            response = new DeclarativeSearchProvider(descriptor, secrets, holder.engine(),
                    holder.policy()).search(query, count, extra, options);
        } else if (isBlankProvider(provider) || matches(provider, "none")) {
            throw new ApiException(400, "未启用网络搜索提供方");
        } else if (matches(provider, "brave")) {
            String bodyKey = secrets.get("apiKey");
            String apiKey = bodyKey != null && !bodyKey.isBlank() ? bodyKey : searchApiKey();
            response = new BraveSearchProvider(apiKey, configuredMaxResults())
                    .search(query, count, extra, options);
        } else {
            IntegrationDescriptor resolved = resolveSearchDescriptor(provider);
            if (resolved == null) {
                throw new ApiException(400, "未知的网络搜索提供方: " + provider);
            }
            Map<String, String> merged = mergeSecrets(
                    holder.secretStore().get(resolved.getId()), secrets);
            response = new DeclarativeSearchProvider(resolved, merged, holder.engine(),
                    holder.policy()).search(query, count, extra, options);
        }

        ObjectNode out = MAPPER.createObjectNode();
        out.put("ok", true);
        out.put("kind", "SEARCH");
        out.put("providerId", response.providerId());
        out.put("count", response.results().size());
        ArrayNode results = MAPPER.createArrayNode();
        for (WebSearchResult result : response.results()) {
            ObjectNode item = MAPPER.createObjectNode();
            item.put("title", result.title());
            item.put("url", result.url());
            item.put("snippet", result.snippet());
            item.put("summary", result.summary());
            item.put("content", result.content());
            item.put("siteName", result.siteName());
            item.put("date", result.date());
            item.set("authority", result.authority() == null
                    ? MAPPER.nullNode() : MAPPER.valueToTree(result.authority()));
            if (result.score() == null) {
                item.putNull("score");
            } else {
                item.put("score", result.score());
            }
            results.add(item);
        }
        out.set("results", results);
        WebUtils.sendJson(exchange, 200, out, corsOrigin);
    }

    private void handleTestFetch(HttpExchange exchange, String corsOrigin, String provider,
                                 IntegrationDescriptor descriptor, Map<String, Object> args,
                                 Map<String, String> secrets, Map<String, Object> options,
                                 boolean aiGenerated) throws IOException, WebToolException {
        Object urlValue = args.get("url");
        String url = urlValue == null ? "" : String.valueOf(urlValue).trim();
        validateFetchUrl(url);

        int maxChars = clampInt(args.get("maxChars"), DEFAULT_FETCH_MAX_CHARS, 100, 50000);

        WebFetchResult result;
        if (descriptor != null) {
            result = new DeclarativeFetchProvider(descriptor, secrets, holder.engine(),
                    holder.policy()).fetch(url, maxChars, options);
        } else if (isBlankProvider(provider) || matches(provider, "builtin")) {
            // 走 holder 持有的内置提供方（带内网策略确认闸门），options 透传确认选择。
            WebFetchProvider builtin = holder.fetchProvider();
            result = builtin != null
                    ? builtin.fetch(url, maxChars, options)
                    : new BuiltinFetchProvider().fetch(url, maxChars);
        } else {
            IntegrationDescriptor resolved = resolveFetchDescriptor(provider);
            if (resolved == null) {
                throw new ApiException(400, "未知的网页抓取提供方: " + provider);
            }
            Map<String, String> merged = mergeSecrets(
                    holder.secretStore().get(resolved.getId()), secrets);
            result = new DeclarativeFetchProvider(resolved, merged, holder.engine(),
                    holder.policy()).fetch(url, maxChars, options);
        }

        String text = result.text() == null ? "" : result.text();
        ObjectNode out = MAPPER.createObjectNode();
        out.put("ok", true);
        out.put("kind", "FETCH");
        out.put("providerId", result.providerId());
        out.put("status", result.status());
        out.put("truncated", result.truncated());
        out.put("length", result.length());
        out.put("extractor", result.extractor());
        out.put("preview", text.length() > PREVIEW_LENGTH
                ? text.substring(0, PREVIEW_LENGTH) : text);
        WebUtils.sendJson(exchange, 200, out, corsOrigin);
    }

    /**
     * IMAGE / VIDEO 连接测试：内联描述符优先，其次按 provider id 从已保存集成中查找；
     * 样例参数先由描述符必填项补齐，再用用户编辑的 args 覆盖。
     */
    private void handleTestMedia(HttpExchange exchange, String corsOrigin,
                                 IntegrationCategory category, String provider,
                                 IntegrationDescriptor descriptor, Map<String, Object> args,
                                 Map<String, String> secrets, Map<String, Object> options)
            throws IOException, WebToolException {
        if (descriptor == null) {
            descriptor = resolveMediaDescriptor(provider, category);
            secrets = mergeSecrets(holder.secretStore().get(descriptor.getId()), secrets);
        }

        Map<String, Object> mergedArgs = new LinkedHashMap<>(
                MediaIntegrationService.sampleArguments(descriptor));
        if (args != null) {
            mergedArgs.putAll(args);
        }

        Map<String, Object> mapped = new MediaIntegrationService(holder)
                .testIntegration(descriptor, mergedArgs, secrets, options);

        ObjectNode out = MAPPER.createObjectNode();
        out.put("ok", true);
        out.put("kind", category.name());
        out.put("providerId", descriptor.getId());
        out.put("mappedCount", mapped == null ? 0 : mapped.size());
        out.set("mapped", previewNode(MAPPER.valueToTree(mapped), secrets, 0));
        WebUtils.sendJson(exchange, 200, out, corsOrigin);
    }

    /** 按 id（大小写不敏感）和类别查找已保存的 IMAGE / VIDEO 描述符。 */
    private IntegrationDescriptor resolveMediaDescriptor(String provider,
                                                         IntegrationCategory category) {
        String label = category == IntegrationCategory.IMAGE ? "生图" : "视频";
        if (isBlankProvider(provider) || matches(provider, "none")) {
            throw new ApiException(400, "未指定" + label + "集成");
        }
        for (IntegrationDescriptor candidate : holder.store().loadAll()) {
            if (candidate != null && candidate.getCategory() == category
                    && matches(provider, candidate.getId())) {
                return candidate;
            }
        }
        throw new ApiException(400, "未知的" + label + "集成: " + provider);
    }

    /**
     * /test 响应预览：递归脱敏并裁剪，绝不回显密钥，也不把 base64/data URL 整段返回。
     * 字符串超过 {@link #MAX_TEST_PREVIEW_CHARS} 截断并标注原始长度；数组/对象/深度
     * 分别按 {@link #MAX_TEST_PREVIEW_ARRAY_ITEMS} / {@link #MAX_TEST_PREVIEW_OBJECT_KEYS}
     * / {@link #MAX_TEST_PREVIEW_DEPTH} 限制，超出部分用可见占位标记。
     */
    private static JsonNode previewNode(JsonNode node, Map<String, String> secrets, int depth) {
        if (node == null || node.isNull()) {
            return MAPPER.nullNode();
        }
        if (depth > MAX_TEST_PREVIEW_DEPTH) {
            return MAPPER.getNodeFactory().textNode(
                    "…（超过最大预览深度 " + MAX_TEST_PREVIEW_DEPTH + "，已省略）");
        }
        if (node.isTextual()) {
            String text = scrubSecrets(node.asText(), secrets);
            int originalLength = text.length();
            if (originalLength > MAX_TEST_PREVIEW_CHARS) {
                text = text.substring(0, MAX_TEST_PREVIEW_CHARS)
                        + "…（已截断，共 " + originalLength + " 字符）";
            }
            return MAPPER.getNodeFactory().textNode(text);
        }
        if (node.isObject()) {
            ObjectNode copy = MAPPER.createObjectNode();
            Iterator<Map.Entry<String, JsonNode>> fields = node.fields();
            int kept = 0;
            while (fields.hasNext() && kept < MAX_TEST_PREVIEW_OBJECT_KEYS) {
                Map.Entry<String, JsonNode> entry = fields.next();
                copy.set(scrubSecrets(entry.getKey(), secrets),
                        previewNode(entry.getValue(), secrets, depth + 1));
                kept++;
            }
            if (fields.hasNext()) {
                copy.put("…", "（其余字段已省略）");
            }
            return copy;
        }
        if (node.isArray()) {
            ArrayNode copy = MAPPER.createArrayNode();
            int kept = 0;
            for (JsonNode item : node) {
                if (kept >= MAX_TEST_PREVIEW_ARRAY_ITEMS) {
                    break;
                }
                copy.add(previewNode(item, secrets, depth + 1));
                kept++;
            }
            if (node.size() > MAX_TEST_PREVIEW_ARRAY_ITEMS) {
                copy.add("…（其余 " + (node.size() - MAX_TEST_PREVIEW_ARRAY_ITEMS)
                        + " 项已省略）");
            }
            return copy;
        }
        return node;
    }

    private static void validateFetchUrl(String url) {
        if (url.isEmpty()) {
            throw new ApiException(400, "url 不能为空");
        }
        URI uri;
        try {
            uri = URI.create(url);
        } catch (RuntimeException e) {
            throw new ApiException(400, "url 不合法");
        }
        String scheme = uri.getScheme();
        if (scheme == null || !("http".equalsIgnoreCase(scheme)
                || "https".equalsIgnoreCase(scheme))) {
            throw new ApiException(400, "仅支持 http/https URL");
        }
        if (uri.getHost() == null || uri.getHost().isBlank()) {
            throw new ApiException(400, "url 缺少有效主机名");
        }
        if (uri.getUserInfo() != null) {
            throw new ApiException(400, "url 不允许包含用户名或密码");
        }
    }

    // ------------------------------------------------------------------
    // POST /api/web-tools/dry-run
    // ------------------------------------------------------------------

    private void handleDryRun(HttpExchange exchange, String corsOrigin) throws IOException {
        ObjectNode body = readJson(exchange);
        IntegrationDescriptor descriptor = normalizeAndValidate(body.get("descriptor"));

        Map<String, String> secrets = mergeSecrets(
                holder.secretStore().get(descriptor.getId()), readSecrets(body));
        Map<String, Object> args = readArgs(body.get("args"));

        PreparedRequest preview;
        try {
            preview = holder.engine().preparePreview(descriptor, args, secrets);
        } catch (WebToolException e) {
            throw new ApiException(400, scrubSecrets(e.getMessage(), secrets));
        }

        List<String> warnings = new ArrayList<>(preview.warnings());
        ObjectNode pollRequest = null;
        if (descriptor.getPoll() != null) {
            try {
                pollRequest = MAPPER.valueToTree(holder.engine()
                        .preparePoll(descriptor, "{taskId}", secrets).toPreview());
            } catch (Exception e) {
                warnings.add("轮询请求预览生成失败: "
                        + (e.getMessage() == null ? e.getClass().getSimpleName()
                        : e.getMessage()));
            }
        }

        ObjectNode out = MAPPER.createObjectNode();
        out.put("ok", true);
        out.set("request", MAPPER.valueToTree(preview.toPreview()));
        if (pollRequest == null) {
            out.putNull("pollRequest");
        } else {
            out.set("pollRequest", pollRequest);
        }
        out.set("warnings", MAPPER.valueToTree(warnings));
        WebUtils.sendJson(exchange, 200, out, corsOrigin);
    }

    // ------------------------------------------------------------------
    // POST /api/web-tools/analyze
    // ------------------------------------------------------------------

    private void handleAnalyze(HttpExchange exchange, String corsOrigin) throws IOException {
        ObjectNode body = readJson(exchange);
        String rawCategory = textField(body, "category");
        IntegrationCategory category = rawCategory == null || rawCategory.isBlank()
                ? IntegrationCategory.SEARCH
                : parseCategory(rawCategory);

        ApiIntegrationAnalyzer activeAnalyzer = currentAnalyzer();
        if (!activeAnalyzer.available()) {
            throw new ApiException(503,
                    activeAnalyzer.unavailableReason() == null
                            ? "未配置可用于分析的模型"
                            : activeAnalyzer.unavailableReason());
        }

        try {
            ApiIntegrationAnalyzer.AnalysisResult result = activeAnalyzer.analyze(
                    textField(body, "docUrl"), textField(body, "docText"), category);
            ObjectNode out = MAPPER.createObjectNode();
            out.put("ok", true);
            out.set("descriptor", MAPPER.valueToTree(result.descriptor()));
            out.put("confidence", result.confidence());
            out.set("fieldConfidence",
                    MAPPER.valueToTree(result.fieldConfidence()));
            out.set("evidence", MAPPER.valueToTree(result.evidence()));
            out.set("warnings", MAPPER.valueToTree(result.warnings()));
            out.put("docTruncated", result.docTruncated());
            out.put("docLength", result.docLength());
            out.put("model", result.model());
            out.put("provider", result.provider());
            WebUtils.sendJson(exchange, 200, out, corsOrigin);
        } catch (ApiIntegrationAnalyzer.AnalysisException e) {
            ObjectNode out = WebUtils.errorJson(e.getMessage());
            if (!e.fieldErrors().isEmpty()) {
                out.set("errors", MAPPER.valueToTree(e.fieldErrors()));
            }
            WebUtils.sendJson(exchange, e.httpStatus(), out, corsOrigin);
        }
    }

    // ------------------------------------------------------------------
    // POST /api/web-tools/integrations/{id}/enable
    // ------------------------------------------------------------------

    private void handleEnable(HttpExchange exchange, String id, String corsOrigin)
            throws IOException {
        if (!requireAdmin(exchange, corsOrigin)) {
            return;
        }
        ObjectNode body = readJson(exchange);
        if (!IntegrationStore.isSafeId(id)) {
            throw new ApiException(400, "非法的描述符 id");
        }
        if (IntegrationStore.isReservedId(id)) {
            throw new ApiException(400, "集成 id 为内置保留别名，不能创建自定义集成：" + id);
        }
        JsonNode descriptorNode = body.get("descriptor");
        if (descriptorNode == null || !descriptorNode.isObject()) {
            throw new ApiException(400, "描述符不能为空");
        }
        IntegrationDescriptor descriptor = parseDescriptor(descriptorNode);
        if (descriptor == null) {
            throw new ApiException(400, "描述符不能为空");
        }
        if (!id.equals(descriptor.getId())) {
            throw new ApiException(400, "路径中的 id 与描述符 id 不一致");
        }
        descriptor = validator.normalize(descriptor);
        DescriptorValidator.Result validation = validator.validate(descriptor);
        if (!validation.valid()) {
            throw new ApiException(400, "描述符校验失败", validation.errors());
        }

        Map<String, String> secrets = readSecrets(body);
        boolean aiGenerated = Boolean.TRUE.equals(boolField(body, "aiGenerated"))
                || (descriptor.getProvenance() != null
                && descriptor.getProvenance().getSource()
                == IntegrationDescriptor.Provenance.Source.AI_ANALYZED);

        PrivateNetworkPolicy policy = holder.policy();
        if (policy != null) {
            PrivateNetworkPolicy.Assessment assessment = policy.assessDescriptor(descriptor);
            if (assessment.decision() == PrivateNetworkPolicy.Decision.BLOCKED) {
                throw new ApiException(400, "描述符目标地址被拒绝：" + assessment.detail());
            }
            if (assessment.decision()
                    == PrivateNetworkPolicy.Decision.NEEDS_CONFIRMATION) {
                String confirmation = normalizeChoice(textField(body, "privateConfirmation"));
                if (!CHOICE_ONCE.equals(confirmation)
                        && !CHOICE_ALWAYS.equals(confirmation)) {
                    WebUtils.sendJson(exchange, 409,
                            privateConflict("访问内网地址需要确认: " + assessment.hostPort(),
                                    assessment, id, aiGenerated), corsOrigin);
                    return;
                }
                policy.confirm(assessment, id, CHOICE_ALWAYS.equals(confirmation),
                        aiGenerated);
            }
        }

        holder.store().save(descriptor);
        holder.secretStore().put(id, secrets);
        holder.reload();

        if (Boolean.TRUE.equals(boolField(body, "activate"))
                && (descriptor.getCategory() == IntegrationCategory.SEARCH
                || descriptor.getCategory() == IntegrationCategory.FETCH)) {
            if (descriptor.getCategory() == IntegrationCategory.SEARCH) {
                requireSearchConfig().setProvider(id);
            } else {
                requireFetchConfig().setProvider(id);
            }
            configSaver.run();
            holder.reload();
        }

        WebUtils.sendJson(exchange, 200, stateWithOk(), corsOrigin);
    }

    // ------------------------------------------------------------------
    // DELETE /api/web-tools/integrations/{id}
    // ------------------------------------------------------------------

    private void handleDelete(HttpExchange exchange, String id, String corsOrigin)
            throws IOException {
        if (!requireAdmin(exchange, corsOrigin)) {
            return;
        }
        if (matchesAny(id, DEEPSEEK_SEARCH_ID, DEEPSEEK_FETCH_ID)) {
            throw new ApiException(400, "内置接口不可删除");
        }
        if (!IntegrationStore.isSafeId(id) || holder.store().find(id).isEmpty()) {
            throw new ApiException(404, "集成描述符不存在");
        }
        holder.store().delete(id);
        holder.secretStore().delete(id);

        if (matches(providerOrEmpty(searchConfig() == null
                ? null : searchConfig().getProvider()), id)
                || matches(effectiveSearchProvider(), id)) {
            requireSearchConfig().setProvider("none");
        }
        if (matches(providerOrEmpty(fetchConfig() == null
                ? null : fetchConfig().getProvider()), id)
                || matches(effectiveFetchProvider(), id)) {
            requireFetchConfig().setProvider("");
        }
        configSaver.run();
        holder.reload();
        WebUtils.sendJson(exchange, 200, stateWithOk(), corsOrigin);
    }

    // ------------------------------------------------------------------
    // GET /api/web-tools/audit
    // ------------------------------------------------------------------

    private void handleGetAudit(HttpExchange exchange, String corsOrigin) throws IOException {
        int limit = DEFAULT_AUDIT_LIMIT;
        String rawLimit = WebUtils.queryParam(exchange, "limit");
        if (rawLimit != null) {
            try {
                int parsed = Integer.parseInt(rawLimit.trim());
                if (parsed > 0) {
                    limit = Math.min(parsed, MAX_AUDIT_LIMIT);
                }
            } catch (NumberFormatException ignored) {
                // 保持默认 50
            }
        }
        List<Map<String, Object>> entries = audit == null
                ? List.of() : audit.readRecent(limit);
        ObjectNode out = MAPPER.createObjectNode();
        out.set("entries", MAPPER.valueToTree(entries));
        WebUtils.sendJson(exchange, 200, out, corsOrigin);
    }

    // ------------------------------------------------------------------
    // 状态 / 409 辅助
    // ------------------------------------------------------------------

    private ObjectNode stateWithOk() {
        ObjectNode state = buildState();
        state.put("ok", true);
        return state;
    }

    /**
     * 每次请求按当前配置构造分析器（§16.1）：复用当前生效的主对话模型，
     * 注入的 analyzer 仅用于测试接缝。
     */
    private ApiIntegrationAnalyzer currentAnalyzer() {
        return analyzer != null ? analyzer : new ApiIntegrationAnalyzer(config);
    }

    /**
     * 变更类接口要求 {@code operator.admin}。认证关闭或共享密钥单 owner 模式
     * 由 {@link OperatorAuthorization#hasScope} 现有语义放行。
     */
    private boolean requireAdmin(HttpExchange exchange, String corsOrigin) throws IOException {
        String actor = security.currentUsername(exchange);
        if (OperatorAuthorization.hasScope(config, actor, OperatorScopes.ADMIN)) {
            return true;
        }
        AuditLog.denied("web-tools.api", actor,
                exchange.getRequestURI().getPath(), "missing operator.admin");
        WebUtils.sendJson(exchange, 403,
                WebUtils.errorJson("缺少 operator.admin 权限"), corsOrigin);
        return false;
    }

    private ObjectNode privateConflict(String message,
                                       PrivateNetworkPolicy.Assessment assessment,
                                       String descriptorId, boolean aiGenerated) {
        ObjectNode out = MAPPER.createObjectNode();
        out.put("error", message);
        out.put("requiresPrivateConfirmation", true);

        ObjectNode address = MAPPER.createObjectNode();
        if (assessment != null) {
            address.put("host", assessment.host());
            address.put("port", assessment.port());
            address.put("hostPort", assessment.hostPort());
            address.put("type", assessment.type() == null
                    ? PrivateNetworkPolicy.AddressType.UNKNOWN.name()
                    : assessment.type().name());
            address.put("displayAddress", assessment.displayAddress());
            address.put("detail", assessment.detail());
        } else {
            address.put("host", "");
            address.put("port", 0);
            address.put("hostPort", "");
            address.put("type", PrivateNetworkPolicy.AddressType.UNKNOWN.name());
            address.put("displayAddress", "");
            address.put("detail", "");
        }
        address.put("descriptorId", descriptorId);
        address.put("aiGenerated", aiGenerated);
        out.set("privateAddress", address);

        PrivateNetworkPolicy.ModelExposure exposure =
                PrivateNetworkPolicy.describeCurrentModel(config);
        ObjectNode model = MAPPER.createObjectNode();
        model.put("name", exposure.name());
        model.put("provider", exposure.provider());
        model.put("external", exposure.external());
        model.put("note", exposure.note());
        out.set("model", model);
        return out;
    }

    // ------------------------------------------------------------------
    // 请求体 / 配置辅助
    // ------------------------------------------------------------------

    private ObjectNode readJson(HttpExchange exchange) throws IOException {
        String body = WebUtils.readRequestBodyLimited(exchange);
        if (body == null || body.isBlank()) {
            return MAPPER.createObjectNode();
        }
        JsonNode node;
        try {
            node = MAPPER.readTree(body);
        } catch (Exception e) {
            throw new ApiException(400, "请求体不是合法 JSON");
        }
        if (node == null || !node.isObject()) {
            throw new ApiException(400, "请求体必须是 JSON 对象");
        }
        return (ObjectNode) node;
    }

    private IntegrationDescriptor parseDescriptor(JsonNode node) {
        try {
            return MAPPER.treeToValue(node, IntegrationDescriptor.class);
        } catch (Exception e) {
            throw new ApiException(400, "描述符校验失败",
                    List.of(new DescriptorValidator.ValidationError(
                            "descriptor", "描述符无法解析")));
        }
    }

    /** 按 provider id 解析搜索描述符，自定义 id 做大小写不敏感兜底。 */
    private IntegrationDescriptor resolveSearchDescriptor(String provider) {
        IntegrationDescriptor resolved = holder.resolveSearchDescriptor(provider);
        if (resolved != null || provider == null) {
            return resolved;
        }
        return findDescriptorIgnoreCase(provider, IntegrationCategory.SEARCH);
    }

    /** 按 provider id 解析抓取描述符，自定义 id 做大小写不敏感兜底。 */
    private IntegrationDescriptor resolveFetchDescriptor(String provider) {
        IntegrationDescriptor resolved = holder.resolveFetchDescriptor(provider);
        if (resolved != null || provider == null) {
            return resolved;
        }
        return findDescriptorIgnoreCase(provider, IntegrationCategory.FETCH);
    }

    private IntegrationDescriptor findDescriptorIgnoreCase(String provider,
                                                            IntegrationCategory category) {
        for (IntegrationDescriptor descriptor : holder.store().loadAll()) {
            if (descriptor.getCategory() == category
                    && matches(provider, descriptor.getId())) {
                return descriptor;
            }
        }
        return null;
    }

    private IntegrationDescriptor normalizeAndValidate(JsonNode node) {
        if (node == null || node.isNull() || !node.isObject()) {
            throw new ApiException(400, "描述符校验失败",
                    List.of(new DescriptorValidator.ValidationError(
                            "descriptor", "描述符不能为空")));
        }
        IntegrationDescriptor descriptor = validator.normalize(parseDescriptor(node));
        DescriptorValidator.Result result = validator.validate(descriptor);
        if (!result.valid()) {
            throw new ApiException(400, "描述符校验失败", result.errors());
        }
        return descriptor;
    }

    private IntegrationCategory parseCategory(String raw) {
        String value = raw == null ? "" : raw.trim();
        if (value.isEmpty()) {
            throw new ApiException(400, "暂不支持测试该类别");
        }
        try {
            return IntegrationCategory.valueOf(value.toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            throw new ApiException(400, "暂不支持测试该类别");
        }
    }

    private static String textField(JsonNode body, String name) {
        JsonNode node = body.get(name);
        return node == null || node.isNull() ? null : node.asText();
    }

    private static Boolean boolField(JsonNode body, String name) {
        JsonNode node = body.get(name);
        if (node == null || node.isNull()) {
            return null;
        }
        if (node.isBoolean()) {
            return node.asBoolean();
        }
        if (node.isTextual()) {
            String value = node.asText().trim();
            if ("true".equalsIgnoreCase(value)) {
                return true;
            }
            if ("false".equalsIgnoreCase(value)) {
                return false;
            }
        }
        return null;
    }

    private static Integer intField(JsonNode body, String name) {
        JsonNode node = body.get(name);
        if (node == null || node.isNull()) {
            return null;
        }
        if (node.isNumber()) {
            return node.asInt();
        }
        if (node.isTextual()) {
            try {
                return Integer.parseInt(node.asText().trim());
            } catch (NumberFormatException ignored) {
                return null;
            }
        }
        return null;
    }

    private static Map<String, String> readSecrets(JsonNode body) {
        Map<String, String> secrets = new LinkedHashMap<>();
        JsonNode node = body.get("secrets");
        if (node == null || !node.isObject()) {
            return secrets;
        }
        node.fields().forEachRemaining(entry -> {
            JsonNode value = entry.getValue();
            if (value == null || value.isNull()) {
                return;
            }
            String text = value.asText();
            if (text != null && !text.isBlank()) {
                secrets.put(entry.getKey(), text);
            }
        });
        return secrets;
    }

    private static Map<String, Object> readArgs(JsonNode node) {
        if (node == null || node.isNull() || !node.isObject()) {
            return new LinkedHashMap<>();
        }
        try {
            return MAPPER.convertValue(node,
                    new TypeReference<LinkedHashMap<String, Object>>() {
                    });
        } catch (RuntimeException e) {
            return new LinkedHashMap<>();
        }
    }

    private static Map<String, String> mergeSecrets(Map<String, String> base,
                                                    Map<String, String> overrides) {
        Map<String, String> merged = new LinkedHashMap<>();
        if (base != null) {
            merged.putAll(base);
        }
        if (overrides != null) {
            merged.putAll(overrides);
        }
        return merged;
    }

    /** 兜底脱敏：任何异常/错误消息都不得回显请求中携带的密钥。 */
    private static String scrubSecrets(String message, Map<String, String> secrets) {
        String result = message == null || message.isBlank() ? "请求处理失败" : message;
        if (secrets != null) {
            for (String value : secrets.values()) {
                if (value != null && !value.isBlank()) {
                    result = result.replace(value, "***");
                }
            }
        }
        return result;
    }

    /**
     * 对比新旧白名单条目：新增写 ADD、移除写 REVOKE。比较大小写不敏感。
     */
    private void auditEntryChanges(String kind, List<String> previous,
                                   Set<String> current) {
        if (audit == null) {
            return;
        }
        for (String oldEntry : previous) {
            boolean stillPresent = current.stream()
                    .anyMatch(item -> item.equalsIgnoreCase(oldEntry));
            if (!stillPresent) {
                audit.recordRemove(kind, oldEntry);
            }
        }
        for (String newEntry : current) {
            boolean existed = previous.stream()
                    .anyMatch(item -> item.equalsIgnoreCase(newEntry));
            if (!existed) {
                audit.recordAdd(kind, newEntry);
            }
        }
    }

    private static String normalizeChoice(String value) {
        if (value == null) {
            return null;
        }
        String choice = value.trim().toUpperCase(Locale.ROOT);
        return CHOICE_ONCE.equals(choice) || CHOICE_ALWAYS.equals(choice) ? choice : null;
    }

    private static int clampInt(Object value, int fallback, int min, int max) {
        int parsed;
        if (value instanceof Number number) {
            parsed = number.intValue();
        } else if (value instanceof String text && !text.isBlank()) {
            try {
                parsed = (int) Double.parseDouble(text.trim());
            } catch (NumberFormatException e) {
                return fallback;
            }
        } else {
            return fallback;
        }
        return Math.max(min, Math.min(max, parsed));
    }

    private ToolsConfig.WebToolsConfig webConfig() {
        return config.getTools() == null ? null : config.getTools().getWeb();
    }

    private ToolsConfig.WebSearchConfig searchConfig() {
        ToolsConfig.WebToolsConfig web = webConfig();
        return web == null ? null : web.getSearch();
    }

    private ToolsConfig.WebFetchConfig fetchConfig() {
        ToolsConfig.WebToolsConfig web = webConfig();
        return web == null ? null : web.getFetch();
    }

    private ToolsConfig.WebSearchConfig requireSearchConfig() {
        ToolsConfig.WebSearchConfig search = searchConfig();
        if (search == null) {
            if (config.getTools() == null) {
                config.setTools(new ToolsConfig());
            }
            if (config.getTools().getWeb() == null) {
                config.getTools().setWeb(new ToolsConfig.WebToolsConfig());
            }
            if (config.getTools().getWeb().getSearch() == null) {
                config.getTools().getWeb().setSearch(new ToolsConfig.WebSearchConfig());
            }
            search = config.getTools().getWeb().getSearch();
        }
        return search;
    }

    private ToolsConfig.WebFetchConfig requireFetchConfig() {
        ToolsConfig.WebFetchConfig fetch = fetchConfig();
        if (fetch == null) {
            if (config.getTools() == null) {
                config.setTools(new ToolsConfig());
            }
            if (config.getTools().getWeb() == null) {
                config.getTools().setWeb(new ToolsConfig.WebToolsConfig());
            }
            if (config.getTools().getWeb().getFetch() == null) {
                config.getTools().getWeb().setFetch(new ToolsConfig.WebFetchConfig());
            }
            fetch = config.getTools().getWeb().getFetch();
        }
        return fetch;
    }

    private ToolsConfig.PrivateNetworkConfig privateNetworkConfig() {
        ToolsConfig.WebToolsConfig web = webConfig();
        if (web == null) {
            if (config.getTools() == null) {
                config.setTools(new ToolsConfig());
            }
            web = config.getTools().getWeb();
        }
        ToolsConfig.PrivateNetworkConfig cfg = web.getAllowPrivateNetwork();
        if (cfg == null) {
            cfg = new ToolsConfig.PrivateNetworkConfig();
            web.setAllowPrivateNetwork(cfg);
        }
        return cfg;
    }

    private String effectiveSearchProvider() {
        return config.getTools() == null ? "none"
                : config.getTools().effectiveSearchProvider();
    }

    private String effectiveFetchProvider() {
        return config.getTools() == null ? "builtin"
                : config.getTools().effectiveFetchProvider();
    }

    private String searchApiKey() {
        ToolsConfig.WebSearchConfig search = searchConfig();
        return search == null || search.getApiKey() == null
                ? "" : search.getApiKey().trim();
    }

    private int configuredMaxResults() {
        ToolsConfig.WebSearchConfig search = searchConfig();
        int maxResults = search == null ? 0 : search.getMaxResults();
        return maxResults > 0 ? maxResults : DEFAULT_MAX_RESULTS;
    }

    private boolean secretsConfigured(IntegrationDescriptor descriptor) {
        if (descriptor == null || descriptor.getSecrets() == null
                || descriptor.getSecrets().isEmpty()) {
            return true;
        }
        Map<String, String> secrets = holder.secretStore().get(descriptor.getId());
        for (String key : descriptor.getSecrets()) {
            if (key == null || key.isBlank()) {
                continue;
            }
            String value = secrets.get(key);
            if (value == null || value.isBlank()) {
                return false;
            }
        }
        return true;
    }

    private static List<IntegrationDescriptor.ArgumentSpec> exposedArguments(
            IntegrationDescriptor descriptor) {
        List<IntegrationDescriptor.ArgumentSpec> result = new ArrayList<>();
        if (descriptor == null || descriptor.getArguments() == null) {
            return result;
        }
        for (IntegrationDescriptor.ArgumentSpec argument : descriptor.getArguments()) {
            if (argument != null && argument.getName() != null && argument.isExposed()) {
                result.add(argument);
            }
        }
        return result;
    }

    private List<SecretField> secretFields(IntegrationDescriptor descriptor,
                                           String apiKeyLabel) {
        List<SecretField> fields = new ArrayList<>();
        if (descriptor == null || descriptor.getSecrets() == null) {
            return fields;
        }
        Map<String, String> values = holder.secretStore().get(descriptor.getId());
        for (String name : descriptor.getSecrets()) {
            if (name == null || name.isBlank()) {
                continue;
            }
            String value = values.get(name);
            String label = "apiKey".equals(name) && apiKeyLabel != null
                    ? apiKeyLabel
                    : ("apiKey".equals(name) ? "API Key" : name);
            fields.add(new SecretField(name, label, value != null && !value.isBlank()));
        }
        return fields;
    }

    private static int descriptorDefaultCount(IntegrationDescriptor descriptor) {
        if (descriptor != null && descriptor.getArguments() != null) {
            for (IntegrationDescriptor.ArgumentSpec argument : descriptor.getArguments()) {
                if (argument != null && "count".equals(argument.getName())
                        && argument.getDefaultValue() instanceof Number number) {
                    return number.intValue();
                }
            }
        }
        return DEFAULT_MAX_RESULTS;
    }

    private static String displayName(IntegrationDescriptor descriptor) {
        if (descriptor == null) {
            return "";
        }
        String name = descriptor.getDisplayName();
        return name == null || name.isBlank() ? descriptor.getId() : name;
    }

    private static String providerOrEmpty(String provider) {
        return provider == null ? "" : provider.trim();
    }

    private static boolean isBlankProvider(String provider) {
        return provider == null || provider.isBlank();
    }

    private static boolean matches(String value, String expected) {
        return value != null && expected != null && value.trim().equalsIgnoreCase(expected);
    }

    private static boolean matchesAny(String value, String... expected) {
        if (value == null) {
            return false;
        }
        for (String candidate : expected) {
            if (matches(value, candidate)) {
                return true;
            }
        }
        return false;
    }

    // ------------------------------------------------------------------
    // 内网白名单校验
    // ------------------------------------------------------------------

    /**
     * 精确 {@code host:port} 校验；支持 IPv4 / 域名 / {@code [IPv6]:port}。
     * 返回规范化条目，非法返回 {@code null}。
     */
    static String normalizeHostPortEntry(String raw) {
        if (raw == null) {
            return null;
        }
        String value = raw.trim();
        if (value.isEmpty() || !value.equals(raw)
                || value.chars().anyMatch(Character::isWhitespace)
                || value.contains("*") || value.contains("/")
                || value.contains("@") || value.contains("?")
                || value.contains("#") || value.contains("://")) {
            return null;
        }
        String host;
        String portText;
        if (value.startsWith("[")) {
            int close = value.indexOf(']');
            if (close < 0 || close + 2 > value.length()
                    || value.charAt(close + 1) != ':') {
                return null;
            }
            host = value.substring(1, close);
            portText = value.substring(close + 2);
            if (!isIpv6Literal(host)) {
                return null;
            }
            host = "[" + host.toLowerCase(Locale.ROOT) + "]";
        } else {
            int colon = value.lastIndexOf(':');
            if (colon <= 0 || value.indexOf(':') != colon) {
                return null;
            }
            host = value.substring(0, colon);
            portText = value.substring(colon + 1);
            if (!isHostNameOrIpv4(host)) {
                return null;
            }
            host = host.toLowerCase(Locale.ROOT);
        }
        int port = parsePort(portText);
        if (port <= 0) {
            return null;
        }
        return host + ":" + port;
    }

    /** 合法 IPv4 CIDR 或 {@code [IPv6]/n}；返回规范化条目。 */
    static String normalizeCidr(String raw) {
        if (raw == null) {
            return null;
        }
        String value = raw.trim();
        if (value.isEmpty() || !value.equals(raw)
                || value.chars().anyMatch(Character::isWhitespace)) {
            return null;
        }
        int slash = value.indexOf('/');
        if (slash <= 0 || slash != value.lastIndexOf('/')) {
            return null;
        }
        String base = value.substring(0, slash);
        String prefixText = value.substring(slash + 1);
        if (prefixText.isEmpty() || prefixText.length() > 3
                || !prefixText.chars().allMatch(Character::isDigit)) {
            return null;
        }
        int prefix;
        try {
            prefix = Integer.parseInt(prefixText);
        } catch (NumberFormatException e) {
            return null;
        }
        if (base.startsWith("[")) {
            if (!base.endsWith("]")) {
                return null;
            }
            String host = base.substring(1, base.length() - 1);
            if (!isIpv6Literal(host) || prefix > 128) {
                return null;
            }
            return "[" + host.toLowerCase(Locale.ROOT) + "]/" + prefix;
        }
        if (base.contains(":")) {
            return null;
        }
        if (!isStrictIpv4(base) || prefix > 32) {
            return null;
        }
        return base + "/" + prefix;
    }

    private static boolean isHostNameOrIpv4(String host) {
        if (host == null || host.isEmpty() || host.length() > 253) {
            return false;
        }
        if (host.chars().allMatch(c -> c == '.' || Character.isDigit(c))) {
            return isStrictIpv4(host);
        }
        return DOMAIN_PATTERN.matcher(host).matches();
    }

    private static boolean isStrictIpv4(String value) {
        String[] parts = value.split("\\.", -1);
        if (parts.length != 4) {
            return false;
        }
        for (String part : parts) {
            if (part.isEmpty() || part.length() > 3
                    || !part.chars().allMatch(Character::isDigit)) {
                return false;
            }
            int octet = Integer.parseInt(part);
            if (octet < 0 || octet > 255) {
                return false;
            }
        }
        return true;
    }

    private static boolean isIpv6Literal(String value) {
        if (value == null || value.isEmpty() || !value.contains(":")
                || value.contains("%") || value.contains("[")
                || value.contains("]") || value.chars().anyMatch(Character::isWhitespace)) {
            return false;
        }
        try {
            return InetAddress.getByName(value) instanceof java.net.Inet6Address;
        } catch (Exception e) {
            return false;
        }
    }

    private static int parsePort(String value) {
        if (value == null || value.isEmpty() || value.length() > 5
                || !value.chars().allMatch(Character::isDigit)) {
            return -1;
        }
        try {
            int port = Integer.parseInt(value);
            return port >= 1 && port <= 65535 ? port : -1;
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    // ------------------------------------------------------------------
    // 类型
    // ------------------------------------------------------------------

    private record SecretField(String name, String label, boolean configured) {
    }

    private static final class ApiException extends RuntimeException {

        private final int status;
        private final List<DescriptorValidator.ValidationError> errors;

        ApiException(int status, String message) {
            this(status, message, List.of());
        }

        ApiException(int status, String message,
                     List<DescriptorValidator.ValidationError> errors) {
            super(message);
            this.status = status;
            this.errors = errors == null ? List.of() : List.copyOf(errors);
        }
    }
}
