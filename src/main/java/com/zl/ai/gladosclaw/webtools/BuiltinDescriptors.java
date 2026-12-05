package com.zl.ai.gladosclaw.webtools;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 内置集成描述符（需求 §5.2 / 交付阶段 P2）。
 *
 * <p>DeepSeek 搜索/抓取是验证通用引擎能力的首个真实外部 API。端点与字段按需求
 * 设计文档整理，接入前应核对 DeepSeek 官方文档最新版本（见 provenance.warnings）。</p>
 */
public final class BuiltinDescriptors {

    private static final String DEEPSEEK_SEARCH_DOC =
            "https://api-docs.deepseek.com/zh-cn/guides/search";
    private static final String DEEPSEEK_FETCH_DOC =
            "https://api-docs.deepseek.com/zh-cn/guides/fetch";
    private static final String VERIFY_WARNING =
            "端点与字段按需求设计文档整理；接入前请核对 DeepSeek 官方文档最新版本";

    private BuiltinDescriptors() {}

    /**
     * DeepSeek 搜索描述符。
     */
    public static IntegrationDescriptor deepSeekSearch() {
        IntegrationDescriptor descriptor = new IntegrationDescriptor();
        descriptor.setId("deepseek-search");
        descriptor.setDisplayName("DeepSeek 搜索");
        descriptor.setCategory(IntegrationCategory.SEARCH);
        descriptor.setVersion(1);

        IntegrationDescriptor.RequestSpec request = new IntegrationDescriptor.RequestSpec();
        request.setMethod("POST");
        request.setBaseUrl("https://api.deepseek.com");
        request.setPath("/v1/tools/search");
        request.getHeaders().put("Authorization", "Bearer {secret.apiKey}");
        request.getHeaders().put("Content-Type", "application/json");
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("query", "{arg.query}");
        body.put("count", "{arg.count}");
        body.put("need_content", "{arg.needContent}");
        body.put("ori_question", "{arg.oriQuestion}");
        request.setBody(body);
        descriptor.setRequest(request);

        List<IntegrationDescriptor.ArgumentSpec> arguments = new ArrayList<>();
        arguments.add(argument("query", "string", true,
                "搜索词，1~128 字符", null, null, null));
        arguments.add(argument("count", "integer", false,
                "返回结果数量", 5, 1.0, 50.0));
        arguments.add(argument("needContent", "boolean", false,
                "是否返回网页正文；仅在确实需要正文时置 true，成本较高", false, null, null));
        arguments.add(argument("oriQuestion", "string", false,
                "原始问题，用于服务端理解搜索意图", null, null, null));
        descriptor.setArguments(arguments);

        IntegrationDescriptor.ResponseSpec response = new IntegrationDescriptor.ResponseSpec();
        response.setResultsPath("$.results");
        response.setEmptyWhenMissing("$.results");
        response.getFields().put("title", "$.title");
        response.getFields().put("url", "$.url");
        response.getFields().put("snippet", "$.snippet");
        response.getFields().put("summary", "$.summary");
        response.getFields().put("content", "$.content");
        response.getFields().put("siteName", "$.site_name");
        response.getFields().put("date", "$.date");
        response.getFields().put("authority", "$.authority");
        response.getFields().put("score", "$.rerank_score");
        descriptor.setResponse(response);

        IntegrationDescriptor.CapabilitiesSpec capabilities =
                new IntegrationDescriptor.CapabilitiesSpec();
        capabilities.setSupportsLongSummary(true);
        capabilities.setSupportsContent(true);
        capabilities.setSupportsDate(true);
        capabilities.setSupportsAuthority(true);
        capabilities.setSupportsLocalization(true);
        capabilities.setMaxCount(50);
        capabilities.setQuerySyntax(passThroughSyntax());
        descriptor.setCapabilities(capabilities);

        descriptor.setAuth(auth("apiKey"));
        descriptor.setSecrets(new ArrayList<>(List.of("apiKey")));
        descriptor.setRateLimit(new IntegrationDescriptor.RateLimitSpec());
        descriptor.setRetry(new IntegrationDescriptor.RetrySpec());
        descriptor.setCache(new IntegrationDescriptor.CacheSpec());
        descriptor.setProvenance(provenance(DEEPSEEK_SEARCH_DOC));
        return descriptor;
    }

    /**
     * DeepSeek 网页抓取描述符。
     */
    public static IntegrationDescriptor deepSeekFetch() {
        IntegrationDescriptor descriptor = new IntegrationDescriptor();
        descriptor.setId("deepseek-fetch");
        descriptor.setDisplayName("DeepSeek 网页抓取");
        descriptor.setCategory(IntegrationCategory.FETCH);
        descriptor.setVersion(1);

        IntegrationDescriptor.RequestSpec request = new IntegrationDescriptor.RequestSpec();
        request.setMethod("POST");
        request.setBaseUrl("https://api.deepseek.com");
        request.setPath("/v1/tools/fetch");
        request.getHeaders().put("Authorization", "Bearer {secret.apiKey}");
        request.getHeaders().put("Content-Type", "application/json");
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("url", "{arg.url}");
        request.setBody(body);
        descriptor.setRequest(request);

        List<IntegrationDescriptor.ArgumentSpec> arguments = new ArrayList<>();
        arguments.add(argument("url", "string", true,
                "要抓取的网页 URL（http/https，不能包含用户名/密码）", null, null, null));
        descriptor.setArguments(arguments);

        IntegrationDescriptor.ResponseSpec response = new IntegrationDescriptor.ResponseSpec();
        response.getFields().put("text", "$.content");
        response.setTextPath("$.content");
        descriptor.setResponse(response);

        IntegrationDescriptor.CapabilitiesSpec capabilities =
                new IntegrationDescriptor.CapabilitiesSpec();
        capabilities.setSupportsContent(true);
        descriptor.setCapabilities(capabilities);

        descriptor.setAuth(auth("apiKey"));
        descriptor.setSecrets(new ArrayList<>(List.of("apiKey")));
        descriptor.setRateLimit(new IntegrationDescriptor.RateLimitSpec());
        descriptor.setRetry(new IntegrationDescriptor.RetrySpec());
        descriptor.setCache(new IntegrationDescriptor.CacheSpec());
        descriptor.setProvenance(provenance(DEEPSEEK_FETCH_DOC));
        return descriptor;
    }

    // ------------------------------------------------------------------
    // 构造辅助
    // ------------------------------------------------------------------

    private static IntegrationDescriptor.ArgumentSpec argument(String name, String type,
                                                               boolean required,
                                                               String description,
                                                               Object defaultValue,
                                                               Double minimum,
                                                               Double maximum) {
        IntegrationDescriptor.ArgumentSpec spec = new IntegrationDescriptor.ArgumentSpec();
        spec.setName(name);
        spec.setType(type);
        spec.setRequired(required);
        spec.setDescription(description);
        spec.setDefaultValue(defaultValue);
        spec.setMinimum(minimum);
        spec.setMaximum(maximum);
        return spec;
    }

    private static IntegrationDescriptor.AuthSpec auth(String secretKey) {
        IntegrationDescriptor.AuthSpec auth = new IntegrationDescriptor.AuthSpec();
        auth.setType(IntegrationDescriptor.AuthSpec.Type.BEARER);
        auth.setSecretKey(secretKey);
        return auth;
    }

    private static IntegrationDescriptor.QuerySyntaxSpec passThroughSyntax() {
        IntegrationDescriptor.QuerySyntaxSpec syntax =
                new IntegrationDescriptor.QuerySyntaxSpec();
        syntax.setMode(IntegrationDescriptor.QuerySyntaxSpec.Mode.PASS_THROUGH);
        syntax.setOperators(new ArrayList<>(List.of(
                operator("site", "site:github.com", "限定站点，多个用 OR 连接"),
                operator("-site", "-site:example.com", "排除站点"),
                operator("lang", "lang:zh,en", "限定语言"),
                operator("after", "after:2025-01-01", "发布日期下限"),
                operator("before", "before:2026-06-01", "发布日期上限"),
                operator("exact", "\"精确短语\"", "精确匹配短语")
        )));
        return syntax;
    }

    private static IntegrationDescriptor.QuerySyntaxSpec.Operator operator(String op, String usage,
                                                                          String desc) {
        IntegrationDescriptor.QuerySyntaxSpec.Operator operator =
                new IntegrationDescriptor.QuerySyntaxSpec.Operator();
        operator.setOp(op);
        operator.setUsage(usage);
        operator.setDesc(desc);
        return operator;
    }

    private static IntegrationDescriptor.Provenance provenance(String docUrl) {
        IntegrationDescriptor.Provenance provenance = new IntegrationDescriptor.Provenance();
        provenance.setSource(IntegrationDescriptor.Provenance.Source.BUILTIN);
        provenance.setDocUrl(docUrl);
        provenance.setConfidence(1.0d);
        provenance.setWarnings(new ArrayList<>(List.of(VERIFY_WARNING)));
        return provenance;
    }
}
