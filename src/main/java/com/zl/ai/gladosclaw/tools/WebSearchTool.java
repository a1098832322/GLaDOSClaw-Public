package com.zl.ai.gladosclaw.tools;

import com.zl.ai.gladosclaw.webtools.BraveSearchProvider;
import com.zl.ai.gladosclaw.webtools.IntegrationDescriptor;
import com.zl.ai.gladosclaw.webtools.WebSearchProvider;
import com.zl.ai.gladosclaw.webtools.WebSearchResponse;
import com.zl.ai.gladosclaw.webtools.WebSearchResult;
import com.zl.ai.gladosclaw.webtools.WebToolException;
import okhttp3.OkHttpClient;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

/**
 * 网络搜索工具：对外工具名与参数保持不变，内部委托给 {@link WebSearchProvider}。
 *
 * <p>描述与参数按当前提供方的能力动态生成（需求 §8），避免向模型承诺实际不支持
 * 的语法、日期或正文能力。</p>
 */
public class WebSearchTool implements Tool {

    private static final String BASE_DESCRIPTION =
            "搜索网络获取当前信息。返回搜索结果的标题、URL 和摘要。";

    private final String apiKey;
    private final int maxResults;
    private final OkHttpClient httpClient;
    private final Supplier<WebSearchProvider> providerSupplier;

    public WebSearchTool(String apiKey, int maxResults) {
        this.apiKey = apiKey;
        this.maxResults = maxResults > 0 && maxResults <= 10 ? maxResults : 5;
        this.httpClient = ToolHttpClient.withTimeouts(10, 10, 10);
        BraveSearchProvider brave = new BraveSearchProvider(
                apiKey == null ? "" : apiKey, this.maxResults, this.httpClient);
        this.providerSupplier = () -> brave;
    }

    /**
     * Provider 路径构造：每次执行从 {@code supplier} 取当前生效的提供方。
     */
    public WebSearchTool(Supplier<WebSearchProvider> providerSupplier) {
        this.apiKey = null;
        this.maxResults = 5;
        this.httpClient = ToolHttpClient.withTimeouts(10, 10, 10);
        this.providerSupplier = providerSupplier;
    }

    @Override
    public String name() {
        return "web_search";
    }

    @Override
    public String description() {
        WebSearchProvider provider = currentProvider();
        if (provider == null) {
            return BASE_DESCRIPTION;
        }
        StringBuilder description = new StringBuilder(BASE_DESCRIPTION);
        description.append("当前搜索提供方：").append(provider.displayName()).append("。");

        IntegrationDescriptor.CapabilitiesSpec capabilities = provider.capabilities();
        if (capabilities != null && capabilities.getQuerySyntax() != null
                && capabilities.getQuerySyntax().getMode()
                == IntegrationDescriptor.QuerySyntaxSpec.Mode.PASS_THROUGH) {
            List<IntegrationDescriptor.QuerySyntaxSpec.Operator> operators =
                    capabilities.getQuerySyntax().getOperators();
            if (operators != null && !operators.isEmpty()) {
                description.append("\nquery 支持以下搜索语法（原样透传）：");
                for (IntegrationDescriptor.QuerySyntaxSpec.Operator operator : operators) {
                    if (operator == null) {
                        continue;
                    }
                    description.append("\n  - ").append(operator.getUsage());
                    if (operator.getDesc() != null && !operator.getDesc().isBlank()) {
                        description.append("：").append(operator.getDesc());
                    }
                }
            }
        }
        // 只有提供方确实暴露 needContent 参数时才提示，避免承诺不存在的字段。
        if (exposesArgument(provider, "needContent")) {
            description.append("\n需要网页正文时把 needContent 置 true"
                    + "（会显著增加返回体积，仅在确有必要时使用）。");
        }
        // capabilities.supportsDate == false 时不输出任何日期相关说明。
        return description.toString();
    }

    @Override
    public Map<String, Object> parameters() {
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("type", "object");

        Map<String, Object> properties = new LinkedHashMap<>();

        Map<String, Object> queryParam = new LinkedHashMap<>();
        queryParam.put("type", "string");
        queryParam.put("description", "搜索查询");
        properties.put("query", queryParam);

        WebSearchProvider provider = currentProvider();
        IntegrationDescriptor.CapabilitiesSpec capabilities =
                provider == null ? null : provider.capabilities();
        int maxCount = capabilities != null && capabilities.getMaxCount() != null
                && capabilities.getMaxCount() > 0 ? capabilities.getMaxCount() : 10;

        Map<String, Object> countParam = new LinkedHashMap<>();
        countParam.put("type", "integer");
        countParam.put("description", "结果数量 (1-" + maxCount + ")");
        countParam.put("minimum", 1);
        countParam.put("maximum", maxCount);
        properties.put("count", countParam);

        List<String> required = new ArrayList<>();
        required.add("query");
        if (provider != null) {
            List<IntegrationDescriptor.ArgumentSpec> extraArguments =
                    provider.extraArguments();
            if (extraArguments != null) {
                for (IntegrationDescriptor.ArgumentSpec argument : extraArguments) {
                    if (argument == null || argument.getName() == null
                            || argument.getName().isBlank()
                            || "query".equals(argument.getName())
                            || "count".equals(argument.getName())
                            || !argument.isExposed()) {
                        continue;
                    }
                    Map<String, Object> property = new LinkedHashMap<>();
                    property.put("type", argument.getType() == null
                            ? "string" : argument.getType());
                    if (argument.getDescription() != null) {
                        property.put("description", argument.getDescription());
                    }
                    if (argument.getDefaultValue() != null) {
                        property.put("default", argument.getDefaultValue());
                    }
                    if (argument.getMinimum() != null) {
                        property.put("minimum", argument.getMinimum());
                    }
                    if (argument.getMaximum() != null) {
                        property.put("maximum", argument.getMaximum());
                    }
                    if (argument.getEnumValues() != null
                            && !argument.getEnumValues().isEmpty()) {
                        property.put("enum", new ArrayList<>(argument.getEnumValues()));
                    }
                    properties.put(argument.getName(), property);
                    if (argument.isRequired()) {
                        required.add(argument.getName());
                    }
                }
            }
        }

        params.put("properties", properties);
        params.put("required", required.toArray(String[]::new));
        return params;
    }

    private static boolean exposesArgument(WebSearchProvider provider, String name) {
        if (provider == null || name == null) {
            return false;
        }
        List<IntegrationDescriptor.ArgumentSpec> extraArguments = provider.extraArguments();
        if (extraArguments == null) {
            return false;
        }
        for (IntegrationDescriptor.ArgumentSpec argument : extraArguments) {
            if (argument != null && name.equals(argument.getName())
                    && argument.isExposed()) {
                return true;
            }
        }
        return false;
    }

    @Override
    public String execute(Map<String, Object> args) throws ToolException {
        WebSearchProvider provider = currentProvider();
        if (provider == null) {
            return "错误: 未配置网络搜索提供方";
        }

        String query = args == null ? null : (String) args.get("query");
        if (query == null || query.isEmpty()) {
            throw new IllegalArgumentException("query 参数是必需的");
        }

        int count = 0;
        Object countObj = args.get("count");
        if (countObj instanceof Number number) {
            int value = number.intValue();
            if (value > 0) {
                count = value;
            }
        }

        Map<String, Object> extra = new LinkedHashMap<>();
        for (Map.Entry<String, Object> entry : args.entrySet()) {
            String key = entry.getKey();
            if (key == null || "query".equals(key) || "count".equals(key)
                    || entry.getValue() == null) {
                continue;
            }
            extra.put(key, entry.getValue());
        }

        try {
            WebSearchResponse response = provider.search(query, count, extra);
            return format(query, response);
        } catch (WebToolException e) {
            return "错误: " + e.getMessage();
        } catch (RuntimeException e) {
            return "错误: " + (e.getMessage() == null
                    ? e.getClass().getSimpleName() : e.getMessage());
        }
    }

    private WebSearchProvider currentProvider() {
        return providerSupplier == null ? null : providerSupplier.get();
    }

    private static String format(String query, WebSearchResponse response) {
        List<WebSearchResult> results = response == null ? null : response.results();
        if (results == null || results.isEmpty()) {
            return "未找到匹配结果";
        }
        StringBuilder result = new StringBuilder("搜索结果: ").append(query).append("\n");
        int index = 1;
        for (WebSearchResult item : results) {
            if (item == null) {
                continue;
            }
            result.append(index).append(". ")
                    .append(text(item.title())).append("\n");
            result.append("   ").append(text(item.url())).append("\n");
            if (notBlank(item.snippet())) {
                result.append("   ").append(item.snippet()).append("\n");
            }
            if (notBlank(item.siteName())) {
                result.append("   来源: ").append(item.siteName()).append("\n");
            }
            if (notBlank(item.date())) {
                result.append("   日期: ").append(item.date()).append("\n");
            }
            if (item.authority() != null) {
                result.append("   权威度: ").append(item.authority()).append("\n");
            }
            index++;
        }
        return result.toString();
    }

    private static String text(String value) {
        return value == null ? "" : value;
    }

    private static boolean notBlank(String value) {
        return value != null && !value.isBlank();
    }
}
