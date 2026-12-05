package com.zl.ai.gladosclaw.tools;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.zl.ai.gladosclaw.webtools.WebFetchProvider;
import com.zl.ai.gladosclaw.webtools.WebFetchResult;
import com.zl.ai.gladosclaw.webtools.WebToolException;
import org.junit.jupiter.api.Test;
import okhttp3.ResponseBody;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class WebFetchToolProviderTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    @Test
    void executeSerializesProviderResultWithLegacyFieldNames() throws Exception {
        FakeFetchProvider provider = new FakeFetchProvider();
        WebFetchTool tool = new WebFetchTool(() -> provider);

        String json = tool.execute(Map.of("url", "https://example.com", "maxChars", 500));
        JsonNode root = MAPPER.readTree(json);

        assertEquals("https://example.com", root.path("url").asText());
        assertEquals(200, root.path("status").asInt());
        assertEquals("text", root.path("extractor").asText());
        assertFalse(root.path("truncated").asBoolean());
        assertEquals(5, root.path("length").asInt());
        assertEquals("hello", root.path("text").asText());
        // 历史字段集合不包含 providerId
        assertFalse(root.has("providerId"));

        assertEquals("https://example.com", provider.lastUrl);
        assertEquals(500, provider.lastMaxChars);
    }

    @Test
    void absentMaxCharsIsPassedAsZeroSoProviderConfigApplies() throws Exception {
        FakeFetchProvider provider = new FakeFetchProvider();
        WebFetchTool tool = new WebFetchTool(() -> provider);

        tool.execute(Map.of("url", "https://example.com"));

        assertEquals(0, provider.lastMaxChars,
                "未显式指定 maxChars 时工具层传 0，由提供方使用配置上限");
    }

    @Test
    void nullProviderReturnsReadableError() throws Exception {
        WebFetchTool tool = new WebFetchTool(() -> null);

        assertEquals("错误: 未配置网页抓取提供方",
                tool.execute(Map.of("url", "https://example.com")));
    }

    @Test
    void providerExceptionIsConvertedToErrorText() throws Exception {
        FakeFetchProvider provider = new FakeFetchProvider();
        provider.failure = new WebToolException("boom");
        WebFetchTool tool = new WebFetchTool(() -> provider);

        assertEquals("错误: boom", tool.execute(Map.of("url", "https://example.com")));
    }

    @Test
    void legacyPrivateFieldsAndMethodsRemainAvailable() throws Exception {
        // 现有 WebFetchToolTest 依赖这些成员：字段名、包内方法签名必须保持稳定。
        Field httpClient = WebFetchTool.class.getDeclaredField("httpClient");
        assertNotNull(httpClient);

        Method redirects = WebFetchTool.class.getDeclaredMethod(
                "fetchWithRedirects", String.class, boolean.class, int.class);
        assertNotNull(redirects);

        Method readBody = WebFetchTool.class.getDeclaredMethod(
                "readBodyWithLimit", ResponseBody.class);
        assertNotNull(readBody);

        Method fetchJson = WebFetchTool.class.getDeclaredMethod(
                "fetchJson", String.class, int.class);
        assertTrue(java.lang.reflect.Modifier.isPublic(fetchJson.getModifiers()));

        // 新旧构造器共存
        assertNotNull(new WebFetchTool(1000));
        assertNotNull(new WebFetchTool(() -> null));

        // WebSearchTool 仍保留同名 httpClient 字段（连接池共享测试）
        assertNotNull(WebSearchTool.class.getDeclaredField("httpClient"));
    }

    private static final class FakeFetchProvider implements WebFetchProvider {
        private String lastUrl;
        private int lastMaxChars;
        private WebToolException failure;

        @Override
        public String id() {
            return "fake-fetch";
        }

        @Override
        public String displayName() {
            return "Fake 抓取";
        }

        @Override
        public WebFetchResult fetch(String url, int maxChars) throws WebToolException {
            lastUrl = url;
            lastMaxChars = maxChars;
            if (failure != null) {
                throw failure;
            }
            return new WebFetchResult(url, 200, "text", false, 5, "hello", id());
        }
    }
}
