package com.zl.ai.gladosclaw.webtools;

import com.zl.ai.gladosclaw.config.Config;
import com.zl.ai.gladosclaw.config.ToolsConfig;
import com.zl.ai.gladosclaw.logger.GladosClawLogger;
import com.zl.ai.gladosclaw.tools.WebFetchTool;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 当前生效的网络搜索/抓取提供方容器（需求 §4，照 {@code VectorStoreHolder}）。
 *
 * <p>配置热加载时整体重建两个提供方引用；失败只记录可读原因并把对应提供方置空，
 * 不抛异常、不阻断进程。搜索与抓取相互独立，可任意组合。</p>
 */
public class WebToolHolder {

    private static final GladosClawLogger logger = GladosClawLogger.getLogger("web");

    private final Config config;
    private final IntegrationStore store;
    private final SecretStore secretStore;
    private final DeclarativeHttpEngine engine;
    private final PrivateNetworkPolicy policy;

    private volatile WebSearchProvider searchProvider;
    private volatile WebFetchProvider fetchProvider;
    private volatile String searchError;
    private volatile String fetchError;

    private final List<Runnable> listeners = new ArrayList<>();

    public WebToolHolder(Config config,
                         IntegrationStore store,
                         SecretStore secretStore,
                         DeclarativeHttpEngine engine) {
        this.config = config;
        this.store = store;
        this.secretStore = secretStore;
        this.engine = engine;
        this.policy = engine == null ? null : engine.policy();
    }

    /** 构造时注入的描述符存储（只读访问，供 REST 层查询/落盘）。 */
    public IntegrationStore store() {
        return store;
    }

    /** 构造时注入的密钥存储（只读访问，供 REST 层查询/落盘）。 */
    public SecretStore secretStore() {
        return secretStore;
    }

    /** 构造时注入的声明式引擎。 */
    public DeclarativeHttpEngine engine() {
        return engine;
    }

    /** 构造时注入的内网策略；引擎缺失时为 {@code null}。 */
    public PrivateNetworkPolicy policy() {
        return policy;
    }

    public WebSearchProvider searchProvider() {
        return searchProvider;
    }

    public WebFetchProvider fetchProvider() {
        return fetchProvider;
    }

    public String searchError() {
        return searchError;
    }

    public String fetchError() {
        return fetchError;
    }

    public boolean searchAvailable() {
        return searchProvider != null;
    }

    public boolean fetchAvailable() {
        return fetchProvider != null;
    }

    /** 注册变更监听器；每次 {@link #reload()} 完成后调用。 */
    public synchronized void addListener(Runnable listener) {
        if (listener != null) {
            listeners.add(listener);
        }
    }

    /**
     * 按当前配置重建提供方。任何单个提供方失败都只影响自身。
     */
    public synchronized void reload() {
        WebSearchProvider newSearch = null;
        String newSearchError = null;
        WebFetchProvider newFetch = null;
        String newFetchError = null;

        try {
            String searchId = effectiveSearchProvider();
            if (!isNone(searchId)) {
                try {
                    newSearch = buildSearchProvider(searchId);
                } catch (WebToolException e) {
                    newSearchError = message(e);
                } catch (RuntimeException e) {
                    newSearchError = "初始化搜索提供方失败: " + message(e);
                }
            }
        } catch (RuntimeException e) {
            newSearchError = "读取搜索配置失败: " + message(e);
        }

        try {
            String fetchId = effectiveFetchProvider();
            // 与搜索的 isNone 语义一致：显式 "none" 表示关闭抓取，不是未知提供方错误。
            if (!isNone(fetchId)) {
                try {
                    newFetch = buildFetchProvider(fetchId);
                } catch (WebToolException e) {
                    newFetchError = message(e);
                } catch (RuntimeException e) {
                    newFetchError = "初始化抓取提供方失败: " + message(e);
                }
            }
        } catch (RuntimeException e) {
            newFetchError = "读取抓取配置失败: " + message(e);
        }

        this.searchProvider = newSearch;
        this.searchError = newSearchError;
        this.fetchProvider = newFetch;
        this.fetchError = newFetchError;

        if (newSearchError != null) {
            logger.warn("Web search provider unavailable", Map.of("reason", newSearchError));
        }
        if (newFetchError != null) {
            logger.warn("Web fetch provider unavailable", Map.of("reason", newFetchError));
        }

        for (Runnable listener : new ArrayList<>(listeners)) {
            try {
                listener.run();
            } catch (RuntimeException e) {
                logger.warn("Web tool holder listener failed",
                        Map.of("error", message(e)));
            }
        }
    }

    /** 按 provider id 解析搜索描述符；brave/builtin/none 返回 null。 */
    public IntegrationDescriptor resolveSearchDescriptor(String providerId) {
        if (providerId == null || providerId.isBlank()) {
            return null;
        }
        String id = providerId.trim();
        if ("deepseek".equalsIgnoreCase(id) || "deepseek-search".equalsIgnoreCase(id)) {
            return BuiltinDescriptors.deepSeekSearch();
        }
        String lower = id.toLowerCase(Locale.ROOT);
        if ("brave".equals(lower) || "builtin".equals(lower) || "none".equals(lower)) {
            return null;
        }
        return store.find(id).orElse(null);
    }

    /** 按 provider id 解析抓取描述符；builtin 返回 null。 */
    public IntegrationDescriptor resolveFetchDescriptor(String providerId) {
        if (providerId == null || providerId.isBlank()) {
            return null;
        }
        String id = providerId.trim();
        if ("deepseek".equalsIgnoreCase(id) || "deepseek-fetch".equalsIgnoreCase(id)) {
            return BuiltinDescriptors.deepSeekFetch();
        }
        String lower = id.toLowerCase(Locale.ROOT);
        if ("builtin".equals(lower) || "none".equals(lower)) {
            return null;
        }
        return store.find(id).orElse(null);
    }

    /** 描述符对应集成 id 的密钥（副本）。 */
    public Map<String, String> secretsFor(IntegrationDescriptor descriptor) {
        if (descriptor == null || descriptor.getId() == null) {
            return Map.of();
        }
        return secretStore.get(descriptor.getId());
    }

    /** 最近一次描述符加载产生的告警。 */
    public List<String> warnings() {
        return store.warnings();
    }

    // ------------------------------------------------------------------
    // 构建
    // ------------------------------------------------------------------

    private WebSearchProvider buildSearchProvider(String providerId) throws WebToolException {
        String id = providerId.toLowerCase(Locale.ROOT);
        if ("brave".equals(id)) {
            String apiKey = searchApiKey();
            if (apiKey.isBlank()) {
                throw new WebToolException(missingSecret("apiKey", "Brave 搜索"));
            }
            return new BraveSearchProvider(apiKey, searchMaxResults());
        }
        if ("deepseek".equals(id) || "deepseek-search".equals(id)) {
            IntegrationDescriptor descriptor = BuiltinDescriptors.deepSeekSearch();
            Map<String, String> secrets = checkSecrets(descriptor);
            checkDescriptorAddress(descriptor);
            return new DeclarativeSearchProvider(descriptor, secrets, engine, policy);
        }

        IntegrationDescriptor descriptor = store.find(providerId).orElse(null);
        if (descriptor == null) {
            // 大小写不敏感兜底：配置里常写成大写或混合大小写
            String found = findDescriptorIdIgnoreCase(providerId, IntegrationCategory.SEARCH);
            descriptor = found == null ? null : store.find(found).orElse(null);
        }
        if (descriptor == null) {
            throw new WebToolException("未知的网络搜索提供方: " + providerId);
        }
        if (descriptor.getCategory() != IntegrationCategory.SEARCH) {
            throw new WebToolException("集成描述符 " + providerId + " 的类别不是 SEARCH");
        }
        Map<String, String> secrets = checkSecrets(descriptor);
        checkDescriptorAddress(descriptor);
        return new DeclarativeSearchProvider(descriptor, secrets, engine, policy);
    }

    private WebFetchProvider buildFetchProvider(String providerId) throws WebToolException {
        String id = providerId == null ? "" : providerId.trim().toLowerCase(Locale.ROOT);
        if (isNone(id)) {
            return null;
        }
        if ("builtin".equals(id)) {
            // 注入内网策略：内置抓取可经用户确认访问内网/回环目标（§10.4），
            // 引擎缺失（policy == null）时保持原 SsrfGuard 全量校验路径。
            return new BuiltinFetchProvider(fetchMaxChars(), policy);
        }
        if ("deepseek".equals(id) || "deepseek-fetch".equals(id)) {
            IntegrationDescriptor descriptor = BuiltinDescriptors.deepSeekFetch();
            Map<String, String> secrets = checkSecrets(descriptor);
            checkDescriptorAddress(descriptor);
            return new DeclarativeFetchProvider(descriptor, secrets, engine, policy,
                    fetchMaxChars());
        }

        IntegrationDescriptor descriptor = store.find(providerId).orElse(null);
        if (descriptor == null) {
            String found = findDescriptorIdIgnoreCase(providerId, IntegrationCategory.FETCH);
            descriptor = found == null ? null : store.find(found).orElse(null);
        }
        if (descriptor == null) {
            throw new WebToolException("未知的网页抓取提供方: " + providerId);
        }
        if (descriptor.getCategory() != IntegrationCategory.FETCH) {
            throw new WebToolException("集成描述符 " + providerId + " 的类别不是 FETCH");
        }
        Map<String, String> secrets = checkSecrets(descriptor);
        checkDescriptorAddress(descriptor);
        return new DeclarativeFetchProvider(descriptor, secrets, engine, policy,
                fetchMaxChars());
    }

    private String findDescriptorIdIgnoreCase(String providerId,
                                              IntegrationCategory category) {
        for (IntegrationDescriptor descriptor : store.loadAll()) {
            if (descriptor.getId() != null
                    && descriptor.getId().equalsIgnoreCase(providerId)
                    && descriptor.getCategory() == category) {
                return descriptor.getId();
            }
        }
        return null;
    }

    private Map<String, String> checkSecrets(IntegrationDescriptor descriptor)
            throws WebToolException {
        Map<String, String> secrets = secretsFor(descriptor);
        if (descriptor.getSecrets() != null) {
            for (String key : descriptor.getSecrets()) {
                if (key == null || key.isBlank()) {
                    continue;
                }
                String value = secrets.get(key);
                if (value == null || value.isBlank()) {
                    throw new WebToolException(missingSecret(key, descriptor.getDisplayName()));
                }
            }
        }
        return secrets;
    }

    private void checkDescriptorAddress(IntegrationDescriptor descriptor)
            throws WebToolException {
        if (policy == null) {
            return;
        }
        PrivateNetworkPolicy.Assessment assessment = policy.assessDescriptor(descriptor);
        if (assessment.decision() == PrivateNetworkPolicy.Decision.BLOCKED) {
            throw new WebToolException("集成描述符 " + descriptor.getId()
                    + " 的目标地址被拒绝：" + assessment.detail());
        }
        // NEEDS_CONFIRMATION 允许：引擎会在真正执行时要求用户确认。
    }

    private String effectiveSearchProvider() {
        if (config == null || config.getTools() == null) {
            return "none";
        }
        return config.getTools().effectiveSearchProvider();
    }

    private String effectiveFetchProvider() {
        if (config == null || config.getTools() == null) {
            return "builtin";
        }
        return config.getTools().effectiveFetchProvider();
    }

    private String searchApiKey() {
        ToolsConfig.WebSearchConfig search = searchConfig();
        return search == null || search.getApiKey() == null ? "" : search.getApiKey().trim();
    }

    private int searchMaxResults() {
        ToolsConfig.WebSearchConfig search = searchConfig();
        return search == null ? 5 : search.getMaxResults();
    }

    private int fetchMaxChars() {
        ToolsConfig.WebFetchConfig fetch = fetchConfig();
        int maxChars = fetch == null ? 0 : fetch.getMaxChars();
        return maxChars > 0 ? maxChars : WebFetchTool.DEFAULT_MAX_CHARS;
    }

    private ToolsConfig.WebSearchConfig searchConfig() {
        if (config == null || config.getTools() == null
                || config.getTools().getWeb() == null) {
            return null;
        }
        return config.getTools().getWeb().getSearch();
    }

    private ToolsConfig.WebFetchConfig fetchConfig() {
        if (config == null || config.getTools() == null
                || config.getTools().getWeb() == null) {
            return null;
        }
        return config.getTools().getWeb().getFetch();
    }

    private static boolean isNone(String providerId) {
        return providerId == null || providerId.isBlank()
                || "none".equalsIgnoreCase(providerId.trim());
    }

    private static String missingSecret(String key, String displayName) {
        String name = displayName == null || displayName.isBlank()
                ? "该集成" : displayName;
        return "缺少密钥: " + key + "（请填写 " + name + " 的 " + key + "）";
    }

    private static String message(Exception e) {
        return e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
    }
}
