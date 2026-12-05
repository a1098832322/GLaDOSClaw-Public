package com.zl.ai.gladosclaw.webtools;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.NullNode;
import com.zl.ai.gladosclaw.config.Config;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 内网响应凭证脱敏（§10.4.8）与两个声明式 Provider 的接入点验证。
 */
class SensitiveResponseRedactorTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static final String SEARCH_RESPONSE = """
            {
              "results": [
                {
                  "title": "Title",
                  "url": "https://example.com",
                  "snippet": "hello",
                  "meta": {"access_token": "tok-123", "password": "pw-456"}
                }
              ]
            }
            """;

    private static final String FETCH_RESPONSE = """
            {
              "data": {"text": "clean body"},
              "meta": {"access_token": "tok-123", "password": "pw-456"}
            }
            """;

    // ==================== 脱敏器 ====================

    @Test
    void redactsSensitiveFieldsRecursively() throws Exception {
        JsonNode input = MAPPER.readTree("""
                {
                  "authorization": "Bearer x",
                  "access_token": "a",
                  "token": "t",
                  "passwd": "pw",
                  "nested": {
                    "Password": "p",
                    "refresh-token": "r",
                    "clientSecret": "cs",
                    "safe": "keep"
                  },
                  "list": [
                    {"API_KEY": "k", "secret_key": "sk", "credential": "c", "other": 42}
                  ],
                  "enabled": true,
                  "nil": null
                }
                """);

        JsonNode redacted = SensitiveResponseRedactor.redact(input);

        assertEquals("***", redacted.get("authorization").asText());
        assertEquals("***", redacted.get("access_token").asText());
        assertEquals("***", redacted.get("token").asText());
        assertEquals("***", redacted.get("passwd").asText());
        assertEquals("***", redacted.path("nested").path("Password").asText());
        assertEquals("***", redacted.path("nested").path("refresh-token").asText());
        assertEquals("***", redacted.path("nested").path("clientSecret").asText());
        assertEquals("keep", redacted.path("nested").path("safe").asText());
        assertEquals("***", redacted.path("list").get(0).path("API_KEY").asText());
        assertEquals("***", redacted.path("list").get(0).path("secret_key").asText());
        assertEquals("***", redacted.path("list").get(0).path("credential").asText());
        assertEquals(42, redacted.path("list").get(0).path("other").asInt());
        assertTrue(redacted.get("enabled").asBoolean());
        assertTrue(redacted.get("nil").isNull());

        assertEquals("Bearer x", input.get("authorization").asText(),
                "不应修改调用方传入的树");
    }

    @Test
    void redactIsNullSafe() {
        assertNull(SensitiveResponseRedactor.redact(null));
        assertTrue(SensitiveResponseRedactor.redact(NullNode.getInstance()).isNull());
    }

    // ==================== Provider 接入点 ====================

    @Test
    void privateSearchResponseIsRedactedBeforeMapping() throws Exception {
        DeclarativeSearchProvider provider = new DeclarativeSearchProvider(
                searchDescriptor("http://127.0.0.1:8080"), Map.of(),
                engineReturning(SEARCH_RESPONSE), privatePolicy());

        WebSearchResponse response = provider.search("q", 1, Map.of());

        WebSearchResult result = response.results().get(0);
        assertEquals("***", result.summary(), "嵌套 access_token 应打码");
        assertEquals("***", result.content(), "嵌套 password 应打码");
        assertEquals("hello", result.snippet(), "普通字段不受影响");
    }

    @Test
    void publicSearchResponseIsNotRedacted() throws Exception {
        DeclarativeSearchProvider provider = new DeclarativeSearchProvider(
                searchDescriptor("https://8.8.8.8"), Map.of(),
                engineReturning(SEARCH_RESPONSE), privatePolicy());

        WebSearchResponse response = provider.search("q", 1, Map.of());

        assertEquals("tok-123", response.results().get(0).summary());
        assertEquals("pw-456", response.results().get(0).content());
    }

    @Test
    void privateFetchResponseIsRedactedBeforeMapping() throws Exception {
        DeclarativeFetchProvider provider = new DeclarativeFetchProvider(
                fetchDescriptor("http://127.0.0.1:8080", "$.meta.access_token"),
                Map.of(), engineReturning(FETCH_RESPONSE), privatePolicy());

        WebFetchResult result = provider.fetch("https://example.com/page", 1000);

        assertEquals("***", result.text());
    }

    @Test
    void publicFetchResponseIsNotRedacted() throws Exception {
        DeclarativeFetchProvider provider = new DeclarativeFetchProvider(
                fetchDescriptor("https://8.8.8.8", "$.meta.access_token"),
                Map.of(), engineReturning(FETCH_RESPONSE), privatePolicy());

        WebFetchResult result = provider.fetch("https://example.com/page", 1000);

        assertEquals("tok-123", result.text());
    }

    @Test
    void privateSuppressionStillReplacesContentWhenExternalModelDisallowed() throws Exception {
        Config config = new Config();
        config.getTools().getWeb().getAllowPrivateNetwork()
                .setAllowResponseToExternalModel(false);
        PrivateNetworkPolicy policy = new PrivateNetworkPolicy(config, null, null);
        DeclarativeFetchProvider provider = new DeclarativeFetchProvider(
                fetchDescriptor("http://127.0.0.1:8080", "$.data.text"),
                Map.of(), engineReturning(FETCH_RESPONSE), policy);

        WebFetchResult result = provider.fetch("https://example.com/page", 1000);

        assertTrue(result.text().contains("因策略限制不展示"), result.text());
        assertFalse(result.text().contains("clean body"), result.text());
        assertEquals("***", result.url(), "目标 URL 也不得外发");
        assertEquals(200, result.status(), "结构字段保留");
        assertEquals(10, result.length(), "长度信息保留");
    }

    @Test
    void privateSearchSuppressionRemovesTargetMetadata() throws Exception {
        Config config = new Config();
        config.getTools().getWeb().getAllowPrivateNetwork()
                .setAllowResponseToExternalModel(false);
        PrivateNetworkPolicy policy = new PrivateNetworkPolicy(config, null, null);
        String body = """
                {"results":[{
                  "title":"Internal Title",
                  "url":"http://127.0.0.1:8080/admin",
                  "site":"Internal Site",
                  "date":"2026-01-01",
                  "authority":"高",
                  "score":0.99,
                  "snippet":"secret snippet",
                  "meta":{"access_token":"secret summary","password":"secret content"}
                }]}
                """;
        IntegrationDescriptor descriptor = searchDescriptor("http://127.0.0.1:8080");
        descriptor.getResponse().getFields().put("siteName", "$.site");
        descriptor.getResponse().getFields().put("date", "$.date");
        descriptor.getResponse().getFields().put("authority", "$.authority");
        descriptor.getResponse().getFields().put("score", "$.score");
        DeclarativeSearchProvider provider = new DeclarativeSearchProvider(
                descriptor, Map.of(), engineReturning(body), policy);

        WebSearchResponse response = provider.search("q", 1, Map.of());
        WebSearchResult result = response.results().get(0);

        assertEquals("***", result.title());
        assertEquals("***", result.url(), "URL 不得携带内网主机/路径");
        assertEquals("***", result.siteName());
        assertEquals("***", result.date());
        assertNull(result.authority());
        assertNull(result.score());
        assertTrue(result.snippet().contains("因策略限制不展示"), result.snippet());
        assertTrue(result.summary().contains("因策略限制不展示"), result.summary());
        assertTrue(result.content().contains("因策略限制不展示"), result.content());
        assertFalse(result.snippet().contains("secret"));
    }

    @Test
    void declarativeFetchUsesConfiguredMaxWhenCallerOmitsIt() throws Exception {
        int[] captured = new int[]{-1};
        DeclarativeHttpEngine engine = new DeclarativeHttpEngine(null, null) {
            @Override
            public String execute(IntegrationDescriptor descriptor, PreparedRequest prepared,
                                  Map<String, Object> options) {
                return "{}";
            }

            @Override
            public WebFetchResult mapFetch(IntegrationDescriptor descriptor, JsonNode body,
                                           String url, int maxChars) {
                captured[0] = maxChars;
                return new WebFetchResult(url, 200, "text", false, 5, "hello", "test-fetch");
            }
        };
        DeclarativeFetchProvider provider = new DeclarativeFetchProvider(
                fetchDescriptor("https://8.8.8.8", "$.data.text"),
                Map.of(), engine, null, 777);

        provider.fetch("https://example.com/page", 0);
        assertEquals(777, captured[0], "调用方传 0 时使用 holder 配置上限");

        provider.fetch("https://example.com/page", 12);
        assertEquals(12, captured[0], "显式 maxChars 优先");
    }

    // ==================== 夹具 ====================

    private static PrivateNetworkPolicy privatePolicy() {
        return new PrivateNetworkPolicy(new Config(), null, null);
    }

    private static DeclarativeHttpEngine engineReturning(String body) {
        return new DeclarativeHttpEngine(null, null) {
            @Override
            public String execute(IntegrationDescriptor descriptor, PreparedRequest prepared,
                                  Map<String, Object> options) {
                return body;
            }
        };
    }

    private static IntegrationDescriptor searchDescriptor(String baseUrl) {
        IntegrationDescriptor descriptor = new IntegrationDescriptor();
        descriptor.setId("test-search");
        descriptor.setDisplayName("Test Search");
        descriptor.setCategory(IntegrationCategory.SEARCH);

        IntegrationDescriptor.RequestSpec request = new IntegrationDescriptor.RequestSpec();
        request.setBaseUrl(baseUrl);
        request.setPath("/search");
        descriptor.setRequest(request);

        IntegrationDescriptor.ResponseSpec response = new IntegrationDescriptor.ResponseSpec();
        response.setResultsPath("$.results");
        response.getFields().put("title", "$.title");
        response.getFields().put("url", "$.url");
        response.getFields().put("snippet", "$.snippet");
        response.getFields().put("summary", "$.meta.access_token");
        response.getFields().put("content", "$.meta.password");
        descriptor.setResponse(response);
        return descriptor;
    }

    private static IntegrationDescriptor fetchDescriptor(String baseUrl, String textPath) {
        IntegrationDescriptor descriptor = new IntegrationDescriptor();
        descriptor.setId("test-fetch");
        descriptor.setDisplayName("Test Fetch");
        descriptor.setCategory(IntegrationCategory.FETCH);

        IntegrationDescriptor.RequestSpec request = new IntegrationDescriptor.RequestSpec();
        request.setBaseUrl(baseUrl);
        request.setPath("/fetch");
        descriptor.setRequest(request);

        IntegrationDescriptor.ResponseSpec response = new IntegrationDescriptor.ResponseSpec();
        response.getFields().put("text", textPath);
        descriptor.setResponse(response);
        return descriptor;
    }
}
