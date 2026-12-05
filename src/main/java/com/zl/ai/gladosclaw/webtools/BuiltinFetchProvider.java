package com.zl.ai.gladosclaw.webtools;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.zl.ai.gladosclaw.security.SsrfGuard;
import com.zl.ai.gladosclaw.tools.WebFetchTool;

import java.net.InetAddress;
import java.util.Locale;
import java.util.Map;

/**
 * 内置网页抓取提供方：包住现有 {@link WebFetchTool}（P0 重构）。
 *
 * <p>本类只负责把工具的 JSON 结果解析成统一模型。抓取目标仍是本机发起的请求：</p>
 * <ul>
 *   <li>未注入 {@link PrivateNetworkPolicy}（{@code policy == null}）时走原有
 *       {@code SsrfGuard} 全量校验路径，回环/私网/链路本地一律拒绝（fail closed）；</li>
 *   <li>注入策略时先 {@link PrivateNetworkPolicy#assess(String)} 评估目标：
 *       BLOCKED 直接拒绝；NEEDS_CONFIRMATION 要求 {@code privateConfirmation}
 *       （"ONCE"/"ALWAYS"，与声明式引擎同口径）后经
 *       {@link WebFetchTool#fetchJsonAllowPrivate} 放行内网/回环基址；ALLOW
 *       直接放行（公网目标行为与原路径一致，DNS 仍钉扎）。</li>
 * </ul>
 *
 * <p>云元数据地址在任何通路下都永久硬禁（{@link SsrfGuard#isMetadataAddress}）。</p>
 */
public class BuiltinFetchProvider implements WebFetchProvider {

    private static final ObjectMapper OBJECT_MAPPER = new ObjectMapper();

    private final WebFetchTool tool;
    private final int configuredMaxChars;
    private final PrivateNetworkPolicy policy;

    public BuiltinFetchProvider() {
        this(WebFetchTool.DEFAULT_MAX_CHARS);
    }

    public BuiltinFetchProvider(int maxChars) {
        this(maxChars, null);
    }

    /**
     * @param policy 内网访问策略；{@code null} 时保持原 SsrfGuard 全量校验路径。
     */
    public BuiltinFetchProvider(int maxChars, PrivateNetworkPolicy policy) {
        this.configuredMaxChars = maxChars > 0 ? maxChars : WebFetchTool.DEFAULT_MAX_CHARS;
        this.policy = policy;
        this.tool = new WebFetchTool(this.configuredMaxChars);
    }

    @Override
    public String id() {
        return "builtin";
    }

    @Override
    public String displayName() {
        return "内置网页抓取（支持内网确认）";
    }

    @Override
    public WebFetchResult fetch(String url, int maxChars) throws WebToolException {
        // 普通工具调用不带运行时选项；内网确认只在 REST 测试链路经三参 fetch 传入。
        return fetch(url, maxChars, Map.of());
    }

    @Override
    public WebFetchResult fetch(String url, int maxChars, Map<String, Object> options)
            throws WebToolException {
        int effectiveMax = maxChars > 0 ? maxChars : configuredMaxChars;
        boolean allowPrivate = false;
        if (policy != null) {
            allowPrivate = assessForConfirmation(url, options);
        }
        String json;
        try {
            json = allowPrivate
                    ? tool.fetchJsonAllowPrivate(url, effectiveMax)
                    : tool.fetchJson(url, effectiveMax);
        } catch (Exception e) {
            throw new WebToolException(message(e), e);
        }
        return parseResult(json, url, effectiveMax);
    }

    /**
     * 策略评估与确认闸门：返回是否可放行内网基址。
     *
     * <p>BLOCKED 抛 {@link WebToolException}；NEEDS_CONFIRMATION 缺确认时抛
     * {@link PrivateNetworkConfirmationRequiredException}（对应 REST 409），
     * 有确认时记账并放行；ALLOW 直接放行。</p>
     */
    private boolean assessForConfirmation(String url, Map<String, Object> options)
            throws WebToolException {
        PrivateNetworkPolicy.Assessment assessment = policy.assess(url);
        if (assessment.decision() == PrivateNetworkPolicy.Decision.BLOCKED) {
            throw new WebToolException("访问被拒绝：" + assessment.detail());
        }
        if (assessment.decision() != PrivateNetworkPolicy.Decision.NEEDS_CONFIRMATION) {
            return true;
        }
        String choice = confirmation(options);
        if (!"ONCE".equals(choice) && !"ALWAYS".equals(choice)) {
            throw new PrivateNetworkConfirmationRequiredException(
                    "访问内网地址需要确认：" + assessment.hostPort()
                            + "（" + assessment.detail() + "）",
                    id(), assessment, policy.describeConfirmation(assessment));
        }
        // 与声明式引擎一致：同一 options 只记账一次，避免重试路径重复确认。
        if (!Boolean.TRUE.equals(option(options, "_confirmationRecorded"))) {
            policy.confirm(assessment, id(), "ALWAYS".equals(choice),
                    Boolean.TRUE.equals(option(options, "aiGenerated")));
            markConfirmationRecorded(options);
        }
        return true;
    }

    private WebFetchResult parseResult(String json, String url, int effectiveMax)
            throws WebToolException {
        if (json != null && json.startsWith("错误:")) {
            throw new WebToolException(json);
        }
        try {
            JsonNode root = OBJECT_MAPPER.readTree(json == null ? "{}" : json);
            String text = root.path("text").asText("");
            return new WebFetchResult(
                    root.path("url").asText(url),
                    root.path("status").asInt(200),
                    root.path("extractor").asText("raw"),
                    root.path("truncated").asBoolean(false),
                    root.path("length").asInt(text.length()),
                    text,
                    id());
        } catch (Exception e) {
            throw new WebToolException("解析抓取结果失败: " + message(e), e);
        }
    }

    private static Object option(Map<String, Object> options, String key) {
        return options == null ? null : options.get(key);
    }

    private static String confirmation(Map<String, Object> options) {
        Object value = option(options, "privateConfirmation");
        if (value == null) {
            return null;
        }
        return String.valueOf(value).trim().toUpperCase(Locale.ROOT);
    }

    private static void markConfirmationRecorded(Map<String, Object> options) {
        if (options == null) {
            return;
        }
        try {
            options.put("_confirmationRecorded", Boolean.TRUE);
        } catch (UnsupportedOperationException ignored) {
            // 调用方传入不可变 Map：由调用方自行保证不重复确认
        }
    }

    private static String message(Exception e) {
        return e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
    }
}
