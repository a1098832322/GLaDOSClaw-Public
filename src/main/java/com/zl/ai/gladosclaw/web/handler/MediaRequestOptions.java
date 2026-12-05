package com.zl.ai.gladosclaw.web.handler;

import com.fasterxml.jackson.databind.JsonNode;
import com.zl.ai.gladosclaw.web.WebUtils;
import java.util.Map;

final class MediaRequestOptions {
    private MediaRequestOptions() {}
    static Map<String, Object> parse(JsonNode node) {
        if (node == null || node.isNull() || node.isMissingNode()) return Map.of();
        if (!node.isObject() || node.size() > 64) throw new IllegalArgumentException("options 必须为最多 64 项的参数对象");
        return WebUtils.MAPPER.convertValue(node, new com.fasterxml.jackson.core.type.TypeReference<>() {});
    }
}
