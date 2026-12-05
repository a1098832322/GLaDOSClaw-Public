package com.zl.ai.gladosclaw.providers.adapter;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

/**
 * 已编译但尚未发送的一次请求（需求 §4.2）：协议适配器 {@code prepare()} 的产物。
 *
 * <p>存在两个目的：</p>
 * <ol>
 *   <li>把「怎么发」与「发出去」分开，使静态干跑（分级自检第一档）能在
 *       <b>零外网</b>的前提下展示将要发送的内容；</li>
 *   <li>让契约测试可以逐字段比对报文。</li>
 * </ol>
 *
 * <p>{@link #redactedPreview()} 是唯一面向用户/日志的展示形态：鉴权头值一律
 * 打码，参考图字节一律不出现（只留长度与 SHA-256 指纹由调用方另行记录）。</p>
 */
public record PreparedImageRequest(String url, String method, Map<String, String> headers,
                                   byte[] body, String contentType, ObjectNode jsonBody) {

    /** 展示时必须打码的头部。 */
    private static final Set<String> SENSITIVE_HEADERS =
            Set.of("authorization", "x-goog-api-key", "api-key", "x-api-key");

    public PreparedImageRequest {
        headers = headers == null ? Map.of() : Map.copyOf(headers);
        body = body == null ? new byte[0] : body;
    }

    public static Builder builder(String url, String method) {
        return new Builder(url, method);
    }

    /** 便于按序构造 header 与 body 的构建器。 */
    public static final class Builder {
        private final String url;
        private final String method;
        private final Map<String, String> headers = new LinkedHashMap<>();
        private byte[] body = new byte[0];
        private String contentType;
        private ObjectNode jsonBody;

        private Builder(String url, String method) {
            this.url = url;
            this.method = method;
        }

        public Builder header(String name, String value) {
            if (value != null) headers.put(name, value);
            return this;
        }

        public Builder body(byte[] body, String contentType) {
            this.body = body;
            this.contentType = contentType;
            return this;
        }

        public Builder jsonBody(ObjectNode jsonBody) {
            this.jsonBody = jsonBody;
            return this;
        }

        public PreparedImageRequest build() {
            return new PreparedImageRequest(url, method, headers, body, contentType, jsonBody);
        }
    }

    /** 请求体文本（仅用于 JSON 形态；multipart 会包含图片字节，不得整段外泄）。 */
    public String bodyText() {
        return new String(body, StandardCharsets.UTF_8);
    }

    public boolean isMultipart() {
        return contentType != null && contentType.startsWith("multipart/");
    }

    /**
     * 脱敏预览：方法 + 地址 + 打码后的头部 + 内容类型 + 体积/字段名概要。
     * 绝不包含任何凭证值或图片字节。
     */
    public String redactedPreview() {
        StringBuilder preview = new StringBuilder();
        preview.append(method).append(' ').append(AdapterSupport.safeEndpoint(url)).append('\n');
        headers.forEach((name, value) -> preview.append(name).append(": ")
                .append(SENSITIVE_HEADERS.contains(name.toLowerCase(java.util.Locale.ROOT))
                        ? "***" : value)
                .append('\n'));
        preview.append("Content-Type: ").append(contentType == null ? "(none)" : contentType).append('\n');
        if (jsonBody != null) {
            preview.append("Body: ").append(redactLongStrings(jsonBody).toPrettyString());
        } else if (isMultipart()) {
            preview.append("Body: multipart ").append(body.length).append(" bytes");
        } else {
            preview.append("Body: ").append(body.length).append(" bytes");
        }
        return preview.toString();
    }

    /**
     * 超长字符串值截断后再展示：图生图的 body 里内嵌完整 base64 图片
     * （可达 10MB），原样打印既无法阅读也是数据外泄。
     */
    private static JsonNode redactLongStrings(JsonNode node) {
        if (node.isObject()) {
            ObjectNode copy = AdapterSupport.MAPPER.createObjectNode();
            node.fields().forEachRemaining(entry -> copy.set(entry.getKey(), redactLongStrings(entry.getValue())));
            return copy;
        }
        if (node.isArray()) {
            ArrayNode copy = AdapterSupport.MAPPER.createArrayNode();
            node.forEach(item -> copy.add(redactLongStrings(item)));
            return copy;
        }
        if (node.isTextual()) {
            String value = node.asText();
            int base64 = value.indexOf(";base64,");
            if (base64 >= 0) {
                // data URL：只留前缀，一个字节的图片内容都不展示
                return AdapterSupport.MAPPER.getNodeFactory().textNode(
                        value.substring(0, base64 + 8) + "<" + value.length() + " 字符，已截断>");
            }
            if (value.length() > MAX_PREVIEW_VALUE) {
                return AdapterSupport.MAPPER.getNodeFactory().textNode(
                        value.substring(0, PREVIEW_HEAD) + "…(共 " + value.length() + " 字符，已截断)");
            }
            return node;
        }
        return node;
    }

    private static final int MAX_PREVIEW_VALUE = 120;
    private static final int PREVIEW_HEAD = 60;
}
