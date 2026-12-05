package com.zl.ai.gladosclaw.webtools;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 已编译、可直接发送的请求（干跑与执行共用）。
 *
 * <p>安全约定：{@link #headers()} / {@link #body()} / {@link #url()} 是真实请求内容，
 * 可能含密钥；任何回显/日志/接口返回必须使用 {@link #redactedHeaders()}、
 * {@link #redactedBody()} 与 {@link #redactedUrl()}，或直接调用 {@link #toPreview()}。</p>
 *
 * @param method           HTTP 方法
 * @param url              真实请求 URL（可能含 query 密钥）
 * @param headers          真实请求头
 * @param body             JSON body（无 body 时为 null）
 * @param redactedHeaders  脱敏后的请求头
 * @param redactedBody     脱敏后的 body（JSON 为 Map/List，非 JSON 为字符串）
 * @param redactedUrl      脱敏后的 URL
 * @param warnings         预览阶段产生的告警（如未填写密钥）
 */
public record PreparedRequest(String method,
                              String url,
                              Map<String, String> headers,
                              String body,
                              Map<String, String> redactedHeaders,
                              Object redactedBody,
                              String redactedUrl,
                              List<String> warnings) {

    public PreparedRequest {
        headers = immutableHeaders(headers);
        redactedHeaders = immutableHeaders(redactedHeaders);
        warnings = warnings == null ? List.of() : List.copyOf(warnings);
        if (redactedUrl == null) {
            redactedUrl = url;
        }
    }

    /** 兼容构造：无 warnings，脱敏 URL 取真实 URL。 */
    public PreparedRequest(String method, String url, Map<String, String> headers, String body,
                           Map<String, String> redactedHeaders, Object redactedBody) {
        this(method, url, headers, body, redactedHeaders, redactedBody, url, List.of());
    }

    /** 兼容构造：带 warnings，脱敏 URL 取真实 URL。 */
    public PreparedRequest(String method, String url, Map<String, String> headers, String body,
                           Map<String, String> redactedHeaders, Object redactedBody,
                           List<String> warnings) {
        this(method, url, headers, body, redactedHeaders, redactedBody, url, warnings);
    }

    /**
     * 干跑预览视图：绝不包含真实密钥。
     */
    public Map<String, Object> toPreview() {
        Map<String, Object> preview = new LinkedHashMap<>();
        preview.put("method", method);
        preview.put("url", redactedUrl);
        preview.put("headers", redactedHeaders);
        preview.put("body", redactedBody);
        preview.put("bodyIsJson", bodyIsJson());
        if (!warnings.isEmpty()) {
            preview.put("warnings", warnings);
        }
        return preview;
    }

    /** body 是否为 JSON 对象/数组文本。 */
    public boolean bodyIsJson() {
        if (body == null) {
            return false;
        }
        String trimmed = body.trim();
        return trimmed.startsWith("{") || trimmed.startsWith("[");
    }

    private static Map<String, String> immutableHeaders(Map<String, String> source) {
        if (source == null || source.isEmpty()) {
            return Map.of();
        }
        return Collections.unmodifiableMap(new LinkedHashMap<>(source));
    }
}
