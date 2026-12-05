package com.zl.ai.gladosclaw.webtools;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.util.Iterator;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * 内网响应凭证字段脱敏（需求 §10.4.8 / 验收「内网响应中的凭证类字段自动打码」）。
 *
 * <p>递归遍历对象/数组，字段名忽略大小写与 {@code _}/{@code -} 后命中凭证类名称时，
 * 把该字段值替换为 {@code "***"}。只做结构替换，不修改调用方传入的树。</p>
 */
public final class SensitiveResponseRedactor {

    /** 凭证类字段名（已归一化：小写且去掉分隔符）。 */
    private static final Set<String> SENSITIVE_FIELDS = Set.of(
            "authorization",
            "token",
            "accesstoken",
            "refreshtoken",
            "password",
            "passwd",
            "secret",
            "clientsecret",
            "apikey",
            "accesskey",
            "secretkey",
            "credential");

    private static final JsonNodeFactory NODES = JsonNodeFactory.instance;

    private SensitiveResponseRedactor() {
    }

    /**
     * 返回脱敏后的新树；{@code root} 为 null 时返回 null。
     */
    public static JsonNode redact(JsonNode root) {
        if (root == null) {
            return null;
        }
        if (root.isObject()) {
            ObjectNode result = NODES.objectNode();
            Iterator<Map.Entry<String, JsonNode>> fields = root.fields();
            while (fields.hasNext()) {
                Map.Entry<String, JsonNode> entry = fields.next();
                if (isSensitiveField(entry.getKey())) {
                    result.put(entry.getKey(), "***");
                } else {
                    result.set(entry.getKey(), redact(entry.getValue()));
                }
            }
            return result;
        }
        if (root.isArray()) {
            ArrayNode result = NODES.arrayNode();
            for (JsonNode item : root) {
                result.add(redact(item));
            }
            return result;
        }
        return root;
    }

    /** 字段名是否属于凭证类（忽略大小写与 {@code _}/{@code -}）。 */
    public static boolean isSensitiveField(String fieldName) {
        if (fieldName == null) {
            return false;
        }
        String normalized = fieldName
                .replace("_", "")
                .replace("-", "")
                .toLowerCase(Locale.ROOT);
        return SENSITIVE_FIELDS.contains(normalized);
    }
}
