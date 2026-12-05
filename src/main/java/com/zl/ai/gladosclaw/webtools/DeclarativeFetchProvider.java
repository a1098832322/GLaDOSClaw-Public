package com.zl.ai.gladosclaw.webtools;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.zl.ai.gladosclaw.tools.WebFetchTool;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 声明式网页抓取提供方（P2 / P5）。
 *
 * <p>与内置抓取不同，这里的 URL 会被发送给第三方服务（需求 §10.1），因此执行前
 * 先用 {@link PrivateNetworkPolicy#assessExternalFetchTarget(String)} 做语法与
 * 公网性校验；结论非 ALLOW 直接拒绝，不做本地确认。</p>
 */
public class DeclarativeFetchProvider implements WebFetchProvider {

    private static final ObjectMapper OBJECT_MAPPER = new ObjectMapper();

    private final IntegrationDescriptor descriptor;
    private final Map<String, String> secrets;
    private final DeclarativeHttpEngine engine;
    private final PrivateNetworkPolicy policy;
    private final int configuredMaxChars;

    public DeclarativeFetchProvider(IntegrationDescriptor descriptor,
                                    Map<String, String> secrets,
                                    DeclarativeHttpEngine engine,
                                    PrivateNetworkPolicy policy) {
        this(descriptor, secrets, engine, policy, 0);
    }

    /**
     * @param configuredMaxChars 配置的抓取上限；调用方未显式指定 maxChars 时使用。
     *                           {@code <= 0} 回退到 {@link WebFetchTool#DEFAULT_MAX_CHARS}。
     */
    public DeclarativeFetchProvider(IntegrationDescriptor descriptor,
                                    Map<String, String> secrets,
                                    DeclarativeHttpEngine engine,
                                    PrivateNetworkPolicy policy,
                                    int configuredMaxChars) {
        this.descriptor = descriptor;
        this.secrets = secrets == null ? Map.of() : Map.copyOf(secrets);
        this.engine = engine;
        this.policy = policy;
        this.configuredMaxChars = configuredMaxChars > 0
                ? configuredMaxChars : WebFetchTool.DEFAULT_MAX_CHARS;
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
    public WebFetchResult fetch(String url, int maxChars) throws WebToolException {
        return fetch(url, maxChars, Map.of());
    }

    @Override
    public WebFetchResult fetch(String url, int maxChars, Map<String, Object> options)
            throws WebToolException {
        if (policy != null) {
            PrivateNetworkPolicy.Assessment assessment =
                    policy.assessExternalFetchTarget(url);
            if (assessment.decision() != PrivateNetworkPolicy.Decision.ALLOW) {
                throw new WebToolException(assessment.detail());
            }
        }

        Map<String, Object> args = new LinkedHashMap<>();
        if (descriptor.getArguments() != null) {
            for (IntegrationDescriptor.ArgumentSpec argument : descriptor.getArguments()) {
                if (argument != null && argument.getName() != null
                        && argument.getDefaultValue() != null) {
                    args.put(argument.getName(), argument.getDefaultValue());
                }
            }
        }
        args.put("url", url);

        PreparedRequest prepared = engine.prepare(descriptor, args, secrets);
        String body = engine.execute(descriptor, prepared, options);
        JsonNode root = parse(body);
        boolean privateEndpoint = policy != null && policy.isPrivateEndpoint(descriptor);
        if (privateEndpoint) {
            // §10.4.8：内网响应先脱敏凭证字段，再做映射，避免密钥进入模型上下文。
            root = SensitiveResponseRedactor.redact(root);
        }
        // 未显式指定 maxChars（0）时使用配置上限；显式值优先。
        int effectiveMaxChars = maxChars > 0 ? maxChars : configuredMaxChars;
        WebFetchResult result = engine.mapFetch(descriptor, root, url, effectiveMaxChars);
        return suppressPrivateContent(result, privateEndpoint);
    }

    private JsonNode parse(String body) throws WebToolException {
        try {
            return OBJECT_MAPPER.readTree(body == null || body.isBlank() ? "{}" : body);
        } catch (Exception e) {
            throw new WebToolException("解析抓取响应失败："
                    + (e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage()), e);
        }
    }

    /**
     * 需求 §10.4.7：内网描述符且策略禁止外发时，正文替换为长度提示。
     */
    private WebFetchResult suppressPrivateContent(WebFetchResult result,
                                                  boolean privateEndpoint) {
        if (!privateEndpoint || policy == null || policy.allowResponseToExternalModel()) {
            return result;
        }
        String text = result.text() == null ? "" : result.text();
        String message = "已获取内容（长度 " + text.length() + " 字符），因策略限制不展示";
        // 目标 URL 也可能带内网主机/路径信息，禁止外发时一并抑制；
        // status/extractor/truncated/length 等结构字段保留。
        return new WebFetchResult(SUPPRESSED, result.status(), "suppressed",
                result.truncated(), result.length(), message, id());
    }

    /** 抑制外发时替换 URL 的占位符（不含任何目标地址信息）。 */
    private static final String SUPPRESSED = "***";
}
