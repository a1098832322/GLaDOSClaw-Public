package com.zl.ai.gladosclaw.webtools;

import com.zl.ai.gladosclaw.config.Config;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class WebToolHolderTest {

    @TempDir
    Path tempDir;

    private Config config;
    private IntegrationStore store;
    private SecretStore secretStore;
    private WebToolHolder holder;

    @BeforeEach
    void setUp() {
        config = new Config();
        store = new IntegrationStore(tempDir);
        secretStore = new SecretStore(tempDir);
        PrivateNetworkPolicy policy = new NoDnsPolicy(config);
        DeclarativeHttpEngine engine = new DeclarativeHttpEngine(policy, null);
        holder = new WebToolHolder(config, store, secretStore, engine);
    }

    @Test
    void legacyApiKeyImpliesBraveAndBuiltinFetch() {
        config.getTools().getWeb().getSearch().setApiKey("legacy-key");
        config.getTools().getWeb().getSearch().setMaxResults(3);

        holder.reload();

        WebSearchProvider search = holder.searchProvider();
        assertInstanceOf(BraveSearchProvider.class, search);
        assertEquals("brave", search.id());
        assertEquals(3, search.defaultCount());
        assertInstanceOf(BuiltinFetchProvider.class, holder.fetchProvider());
        assertEquals("builtin", holder.fetchProvider().id());
        assertTrue(holder.searchAvailable());
        assertTrue(holder.fetchAvailable());
        assertNull(holder.searchError());
        assertNull(holder.fetchError());
    }

    @Test
    void explicitBraveWithoutKeyReportsReadableError() {
        config.getTools().getWeb().getSearch().setProvider("brave");

        holder.reload();

        assertNull(holder.searchProvider());
        assertNotNull(holder.searchError());
        assertTrue(holder.searchError().contains("缺少密钥: apiKey"), holder.searchError());
        // 抓取仍可用：搜索失败不影响抓取
        assertInstanceOf(BuiltinFetchProvider.class, holder.fetchProvider());
    }

    @Test
    void noneProviderIsNotAnError() {
        config.getTools().getWeb().getSearch().setProvider("none");

        holder.reload();

        assertNull(holder.searchProvider());
        assertNull(holder.searchError());
    }

    @Test
    void noneFetchProviderIsNotAnError() {
        config.getTools().getWeb().getFetch().setProvider("none");

        holder.reload();

        assertNull(holder.fetchProvider());
        assertNull(holder.fetchError());
        assertFalse(holder.fetchAvailable());
    }

    @Test
    void deepSeekSearchAndFetchUseSecrets() throws Exception {
        config.getTools().getWeb().getSearch().setProvider("deepseek");
        config.getTools().getWeb().getFetch().setProvider("deepseek");
        secretStore.put("deepseek-search", Map.of("apiKey", "sk-search"));
        secretStore.put("deepseek-fetch", Map.of("apiKey", "sk-fetch"));

        holder.reload();

        assertInstanceOf(DeclarativeSearchProvider.class, holder.searchProvider());
        assertEquals("deepseek-search", holder.searchProvider().id());
        assertInstanceOf(DeclarativeFetchProvider.class, holder.fetchProvider());
        assertEquals("deepseek-fetch", holder.fetchProvider().id());

        IntegrationDescriptor searchDescriptor = holder.resolveSearchDescriptor("deepseek");
        assertNotNull(searchDescriptor);
        assertEquals("deepseek-search", searchDescriptor.getId());
        assertEquals("sk-search", holder.secretsFor(searchDescriptor).get("apiKey"));

        IntegrationDescriptor fetchDescriptor = holder.resolveFetchDescriptor("deepseek");
        assertNotNull(fetchDescriptor);
        assertEquals("deepseek-fetch", fetchDescriptor.getId());
        assertEquals("sk-fetch", holder.secretsFor(fetchDescriptor).get("apiKey"));
    }

    @Test
    void deepSeekWithoutSecretReportsMissingKey() {
        config.getTools().getWeb().getSearch().setProvider("deepseek");
        config.getTools().getWeb().getFetch().setProvider("deepseek");

        holder.reload();

        assertNull(holder.searchProvider());
        assertTrue(holder.searchError().contains("缺少密钥: apiKey"), holder.searchError());
        assertNull(holder.fetchProvider());
        assertTrue(holder.fetchError().contains("缺少密钥: apiKey"), holder.fetchError());
    }

    @Test
    void customDescriptorsAreResolvedByCategory() throws Exception {
        store.save(searchDescriptor("my-search", "https://1.1.1.1"));
        store.save(fetchDescriptor("my-fetch", "https://1.1.1.1"));
        config.getTools().getWeb().getSearch().setProvider("my-search");
        config.getTools().getWeb().getFetch().setProvider("my-fetch");

        holder.reload();

        assertInstanceOf(DeclarativeSearchProvider.class, holder.searchProvider());
        assertEquals("my-search", holder.searchProvider().id());
        assertInstanceOf(DeclarativeFetchProvider.class, holder.fetchProvider());
        assertEquals("my-fetch", holder.fetchProvider().id());
        assertNotNull(holder.resolveSearchDescriptor("my-search"));
        assertNotNull(holder.resolveFetchDescriptor("my-fetch"));
    }

    @Test
    void customDescriptorWrongCategoryIsRejected() throws Exception {
        store.save(fetchDescriptor("wrong", "https://1.1.1.1"));
        config.getTools().getWeb().getSearch().setProvider("wrong");

        holder.reload();

        assertNull(holder.searchProvider());
        assertTrue(holder.searchError().contains("类别不是 SEARCH"), holder.searchError());
    }

    @Test
    void unknownProvidersDegradeWithReadableErrors() {
        config.getTools().getWeb().getSearch().setProvider("mystery");
        config.getTools().getWeb().getFetch().setProvider("mystery");

        holder.reload();

        assertNull(holder.searchProvider());
        assertTrue(holder.searchError().contains("未知的网络搜索提供方: mystery"),
                holder.searchError());
        assertNull(holder.fetchProvider());
        assertTrue(holder.fetchError().contains("未知的网页抓取提供方: mystery"),
                holder.fetchError());
    }

    @Test
    void searchAndFetchSwitchIndependently() throws Exception {
        config.getTools().getWeb().getSearch().setApiKey("brave-key");
        store.save(fetchDescriptor("my-fetch", "https://1.1.1.1"));
        config.getTools().getWeb().getFetch().setProvider("my-fetch");

        holder.reload();

        assertInstanceOf(BraveSearchProvider.class, holder.searchProvider());
        assertInstanceOf(DeclarativeFetchProvider.class, holder.fetchProvider());
    }

    @Test
    void listenersFireAfterEachReload() {
        AtomicInteger calls = new AtomicInteger();
        holder.addListener(calls::incrementAndGet);

        holder.reload();
        holder.reload();

        assertEquals(2, calls.get());
    }

    @Test
    void blockedDescriptorTargetDisablesProvider() throws Exception {
        store.save(searchDescriptor("metadata", "http://169.254.169.254"));
        config.getTools().getWeb().getSearch().setProvider("metadata");

        holder.reload();

        assertNull(holder.searchProvider());
        assertTrue(holder.searchError().contains("被拒绝"), holder.searchError());
    }

    // ------------------------------------------------------------------
    // 夹具
    // ------------------------------------------------------------------

    private static IntegrationDescriptor searchDescriptor(String id, String baseUrl) {
        IntegrationDescriptor descriptor = new IntegrationDescriptor();
        descriptor.setId(id);
        descriptor.setDisplayName(id);
        descriptor.setCategory(IntegrationCategory.SEARCH);
        IntegrationDescriptor.RequestSpec request = new IntegrationDescriptor.RequestSpec();
        request.setMethod("GET");
        request.setBaseUrl(baseUrl);
        request.setPath("/search");
        descriptor.setRequest(request);
        IntegrationDescriptor.ResponseSpec response = new IntegrationDescriptor.ResponseSpec();
        response.setResultsPath("$.results");
        response.getFields().put("title", "$.title");
        response.getFields().put("url", "$.url");
        descriptor.setResponse(response);
        descriptor.setArguments(List.of());
        descriptor.setSecrets(List.of());
        return descriptor;
    }

    private static IntegrationDescriptor fetchDescriptor(String id, String baseUrl) {
        IntegrationDescriptor descriptor = new IntegrationDescriptor();
        descriptor.setId(id);
        descriptor.setDisplayName(id);
        descriptor.setCategory(IntegrationCategory.FETCH);
        IntegrationDescriptor.RequestSpec request = new IntegrationDescriptor.RequestSpec();
        request.setMethod("GET");
        request.setBaseUrl(baseUrl);
        request.setPath("/fetch");
        descriptor.setRequest(request);
        IntegrationDescriptor.ResponseSpec response = new IntegrationDescriptor.ResponseSpec();
        response.getFields().put("text", "$.content");
        descriptor.setResponse(response);
        descriptor.setArguments(List.of());
        descriptor.setSecrets(List.of());
        return descriptor;
    }

    /** 测试用策略：避免对公网域名做 DNS，仅按字面量/语法判定。 */
    private static final class NoDnsPolicy extends PrivateNetworkPolicy {
        NoDnsPolicy(Config config) {
            super(config, null, null);
        }

        @Override
        public Assessment assessDescriptor(IntegrationDescriptor descriptor) {
            if (descriptor == null) {
                return new Assessment("", 0, "", AddressType.UNKNOWN,
                        Decision.ALLOW, "", "", List.of());
            }
            if (descriptor.getRequest() != null) {
                return assessExternalFetchTarget(descriptor.getRequest().getBaseUrl());
            }
            return new Assessment("", 0, "", AddressType.UNKNOWN,
                    Decision.ALLOW, "", "", List.of());
        }
    }
}
