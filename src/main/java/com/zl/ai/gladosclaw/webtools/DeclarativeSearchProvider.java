package com.zl.ai.gladosclaw.webtools;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 声明式搜索提供方（P2 / P5）：完全由 {@link IntegrationDescriptor} 驱动。
 */
public class DeclarativeSearchProvider implements WebSearchProvider {

    private static final ObjectMapper OBJECT_MAPPER = new ObjectMapper();

    private final IntegrationDescriptor descriptor;
    private final Map<String, String> secrets;
    private final DeclarativeHttpEngine engine;
    private final PrivateNetworkPolicy policy;
    private final IntegrationDescriptor.CapabilitiesSpec capabilities;

    public DeclarativeSearchProvider(IntegrationDescriptor descriptor,
                                     Map<String, String> secrets,
                                     DeclarativeHttpEngine engine,
                                     PrivateNetworkPolicy policy) {
        this.descriptor = descriptor;
        this.secrets = secrets == null ? Map.of() : Map.copyOf(secrets);
        this.engine = engine;
        this.policy = policy;
        this.capabilities = descriptor.getCapabilities() == null
                ? new IntegrationDescriptor.CapabilitiesSpec()
                : descriptor.getCapabilities();
    }

    @Override
    public String id() {
        return descriptor.getId();
    }

    @Override
    public String displayName() {
        String displayName = descriptor.getDisplayName();
        return displayName == null || displayName.isBlank() ? descriptor.getId() : displayName;
    }

    @Override
    public IntegrationDescriptor.CapabilitiesSpec capabilities() {
        return capabilities;
    }

    @Override
    public List<IntegrationDescriptor.ArgumentSpec> extraArguments() {
        List<IntegrationDescriptor.ArgumentSpec> result = new ArrayList<>();
        if (descriptor.getArguments() == null) {
            return result;
        }
        for (IntegrationDescriptor.ArgumentSpec argument : descriptor.getArguments()) {
            if (argument == null || argument.getName() == null) {
                continue;
            }
            String name = argument.getName();
            if ("query".equals(name) || "count".equals(name) || !argument.isExposed()) {
                continue;
            }
            result.add(argument);
        }
        return result;
    }

    @Override
    public int defaultCount() {
        if (descriptor.getArguments() != null) {
            for (IntegrationDescriptor.ArgumentSpec argument : descriptor.getArguments()) {
                if (argument != null && "count".equals(argument.getName())
                        && argument.getDefaultValue() instanceof Number number) {
                    return number.intValue();
                }
            }
        }
        return 5;
    }

    @Override
    public WebSearchResponse search(String query, int count, Map<String, Object> extra)
            throws WebToolException {
        return search(query, count, extra, Map.of());
    }

    @Override
    public WebSearchResponse search(String query, int count, Map<String, Object> extra,
                                    Map<String, Object> options) throws WebToolException {
        Map<String, Object> args = buildArguments(query, count, extra);
        PreparedRequest prepared = engine.prepare(descriptor, args, secrets);
        String body = engine.execute(descriptor, prepared, options);
        JsonNode root = parse(body);
        boolean privateEndpoint = policy != null && policy.isPrivateEndpoint(descriptor);
        if (privateEndpoint) {
            // §10.4.8：内网响应先脱敏凭证字段，再做映射，避免密钥进入模型上下文。
            root = SensitiveResponseRedactor.redact(root);
        }
        List<WebSearchResult> results = engine.mapSearch(descriptor, root);
        results = suppressPrivateContent(results, privateEndpoint);
        return new WebSearchResponse(query, results, id());
    }

    private Map<String, Object> buildArguments(String query, int count, Map<String, Object> extra) {
        Map<String, Object> args = new LinkedHashMap<>();
        if (descriptor.getArguments() != null) {
            for (IntegrationDescriptor.ArgumentSpec argument : descriptor.getArguments()) {
                if (argument != null && argument.getName() != null
                        && argument.getDefaultValue() != null) {
                    args.put(argument.getName(), argument.getDefaultValue());
                }
            }
        }
        if (extra != null) {
            for (Map.Entry<String, Object> entry : extra.entrySet()) {
                if (entry.getKey() != null && entry.getValue() != null) {
                    args.put(entry.getKey(), entry.getValue());
                }
            }
        }
        args.put("query", query);
        if (count > 0) {
            args.put("count", count);
        } else if (!args.containsKey("count")) {
            // 工具层用 0 表示「未指定」，此时显式落 provider 默认值，保证请求完整。
            args.put("count", defaultCount());
        }
        return args;
    }

    private JsonNode parse(String body) throws WebToolException {
        try {
            return OBJECT_MAPPER.readTree(body == null || body.isBlank() ? "{}" : body);
        } catch (Exception e) {
            throw new WebToolException("解析搜索响应失败："
                    + (e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage()), e);
        }
    }

    /**
     * 需求 §10.4.7：内网描述符且策略禁止外发时，摘要/正文一律替换为长度提示。
     */
    private List<WebSearchResult> suppressPrivateContent(List<WebSearchResult> results,
                                                         boolean privateEndpoint) {
        if (!privateEndpoint || policy == null || policy.allowResponseToExternalModel()) {
            return results;
        }
        List<WebSearchResult> suppressed = new ArrayList<>(results.size());
        for (WebSearchResult result : results) {
            // 标题/URL/站点/日期/权威度/分数同样可能携带内网信息，禁止外发时全部抑制；
            // 只保留结果结构，不保留任何目标内容或地址。
            suppressed.add(new WebSearchResult(
                    SUPPRESSED,
                    SUPPRESSED,
                    suppress(result.snippet()),
                    suppress(result.summary()),
                    suppress(result.content()),
                    SUPPRESSED,
                    SUPPRESSED,
                    null,
                    null));
        }
        return suppressed;
    }

    /** 抑制外发时替换短字段的占位符（不含目标信息）。 */
    private static final String SUPPRESSED = "***";

    private static String suppress(String text) {
        if (text == null) {
            return null;
        }
        return "已获取内容（长度 " + text.length() + " 字符），因策略限制不展示";
    }
}
