package com.zl.ai.gladosclaw.webtools;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.zl.ai.gladosclaw.net.ProxySupport;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * Brave 搜索提供方：包住原有 Brave 调用逻辑（P0 重构，行为不变）。
 *
 * <p>端点、请求头、查询参数与 2MB 响应上限均保持原样；输出改为统一的
 * {@link WebSearchResponse}。</p>
 */
public class BraveSearchProvider implements WebSearchProvider {

    private static final ObjectMapper OBJECT_MAPPER = new ObjectMapper();
    private static final int MAX_BYTES = 2 * 1024 * 1024;
    private static final String ENDPOINT =
            "https://api.search.brave.com/res/v1/web/search";

    private final String apiKey;
    private final int maxResults;
    private final OkHttpClient httpClient;
    private final IntegrationDescriptor.CapabilitiesSpec capabilities;

    public BraveSearchProvider(String apiKey, int maxResults) {
        this(apiKey, maxResults, defaultClient());
    }

    public BraveSearchProvider(String apiKey, int maxResults, OkHttpClient client) {
        this.apiKey = apiKey == null ? "" : apiKey;
        this.maxResults = maxResults > 0 && maxResults <= 10 ? maxResults : 5;
        this.httpClient = client == null ? defaultClient() : client;
        this.capabilities = buildCapabilities();
    }

    @Override
    public String id() {
        return "brave";
    }

    @Override
    public String displayName() {
        return "Brave 搜索";
    }

    @Override
    public IntegrationDescriptor.CapabilitiesSpec capabilities() {
        return capabilities;
    }

    @Override
    public List<IntegrationDescriptor.ArgumentSpec> extraArguments() {
        return List.of();
    }

    @Override
    public int defaultCount() {
        return maxResults;
    }

    @Override
    public WebSearchResponse search(String query, int count, Map<String, Object> extra)
            throws WebToolException {
        if (apiKey.isBlank()) {
            throw new WebToolException("BRAVE_API_KEY 未配置");
        }
        int effectiveCount = count > 0 && count <= 10 ? count : maxResults;
        String url = String.format("%s?q=%s&count=%d", ENDPOINT,
                URLEncoder.encode(query == null ? "" : query, StandardCharsets.UTF_8),
                effectiveCount);

        Request request = new Request.Builder()
                .url(url)
                .header("Accept", "application/json")
                .header("X-Subscription-Token", apiKey)
                .build();

        try (Response response = httpClient.newCall(request).execute()) {
            if (!response.isSuccessful()) {
                throw new WebToolException("搜索 API 返回状态 " + response.code(),
                        response.code());
            }
            String body = response.body() != null ? readBody(response.body()) : "{}";
            JsonNode root = OBJECT_MAPPER.readTree(body);

            List<WebSearchResult> results = new ArrayList<>();
            JsonNode webResults = root.path("web").path("results");
            if (webResults.isArray()) {
                for (JsonNode item : webResults) {
                    if (results.size() >= effectiveCount) {
                        break;
                    }
                    results.add(new WebSearchResult(
                            item.path("title").asText(""),
                            item.path("url").asText(""),
                            item.path("description").asText(""),
                            null,
                            null,
                            null,
                            null,
                            null,
                            null));
                }
            }
            return new WebSearchResponse(query, results, id());
        } catch (WebToolException e) {
            throw e;
        } catch (IOException e) {
            throw new WebToolException("搜索失败: " + message(e), e);
        } catch (RuntimeException e) {
            throw new WebToolException("搜索失败: " + message(e), e);
        }
    }

    private static IntegrationDescriptor.CapabilitiesSpec buildCapabilities() {
        IntegrationDescriptor.CapabilitiesSpec capabilities =
                new IntegrationDescriptor.CapabilitiesSpec();
        capabilities.setMaxCount(10);
        capabilities.setSupportsDate(false);
        capabilities.setSupportsContent(false);
        capabilities.setSupportsLongSummary(false);
        capabilities.setSupportsAuthority(false);

        IntegrationDescriptor.QuerySyntaxSpec syntax =
                new IntegrationDescriptor.QuerySyntaxSpec();
        syntax.setMode(IntegrationDescriptor.QuerySyntaxSpec.Mode.PASS_THROUGH);
        syntax.setOperators(new ArrayList<>(List.of(
                operator("site", "site:github.com", "限定站点，多个用 OR 连接"),
                operator("-site", "-site:example.com", "排除站点"),
                operator("lang", "lang:zh,en", "限定语言"),
                operator("exact", "\"精确短语\"", "精确匹配短语"))));
        capabilities.setQuerySyntax(syntax);
        return capabilities;
    }

    private static IntegrationDescriptor.QuerySyntaxSpec.Operator operator(String op,
                                                                            String usage,
                                                                            String desc) {
        IntegrationDescriptor.QuerySyntaxSpec.Operator operator =
                new IntegrationDescriptor.QuerySyntaxSpec.Operator();
        operator.setOp(op);
        operator.setUsage(usage);
        operator.setDesc(desc);
        return operator;
    }

    private static OkHttpClient defaultClient() {
        return ProxySupport.apply(new OkHttpClient.Builder())
                .connectTimeout(10, TimeUnit.SECONDS)
                .readTimeout(10, TimeUnit.SECONDS)
                .writeTimeout(10, TimeUnit.SECONDS)
                .build();
    }

    private static String readBody(okhttp3.ResponseBody body) throws IOException {
        if (body.contentLength() > MAX_BYTES) {
            throw new IOException("搜索响应超过大小限制");
        }
        try (var input = body.byteStream(); var output = new ByteArrayOutputStream()) {
            byte[] buffer = new byte[8192];
            int total = 0;
            int read;
            while ((read = input.read(buffer)) != -1) {
                total += read;
                if (total > MAX_BYTES) {
                    throw new IOException("搜索响应超过大小限制");
                }
                output.write(buffer, 0, read);
            }
            return output.toString(StandardCharsets.UTF_8);
        }
    }

    private static String message(Exception e) {
        return e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
    }
}
