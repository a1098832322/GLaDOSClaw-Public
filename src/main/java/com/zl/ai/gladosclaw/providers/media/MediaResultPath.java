package com.zl.ai.gladosclaw.providers.media;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.*;
import java.util.*;
import java.util.regex.Pattern;

/** Bounded field selection for adapter responses, including arrays and task-keyed workflow history. */
public final class MediaResultPath {
    private static final Pattern SEGMENT = Pattern.compile("(?:[A-Za-z0-9_-]+|\\*)(?:\\[(?:[0-9]+|\\*)])?");
    private MediaResultPath() {}
    public static void validate(String path) { segments(path); }
    private static String[] segments(String path) {
        MediaAdapterCatalog.require(path != null && path.startsWith("$.") && path.length() <= 256, "产物字段路径格式无效");
        String[] parts = path.substring(2).replace("${task.id}", "__task__").split("\\.", -1);
        MediaAdapterCatalog.require(parts.length <= 12, "产物字段路径最多 12 段");
        for (String part : parts) MediaAdapterCatalog.require(SEGMENT.matcher(part).matches(), "产物路径只支持字段、数组下标、通配符和 ${task.id}");
        return parts;
    }
    public static JsonNode resolve(String path, JsonNode root, JsonNode context) {
        List<JsonNode> current = List.of(root);
        boolean multiple = path.contains("*");
        for (String segment : segments(path)) {
            int bracket = segment.indexOf('[');
            String name = bracket < 0 ? segment : segment.substring(0, bracket);
            if ("__task__".equals(name)) name = context.path("task").path("id").asText();
            List<JsonNode> next = new ArrayList<>();
            for (JsonNode node : current) {
                List<JsonNode> fields = new ArrayList<>();
                if ("*".equals(name) && node.isContainerNode()) node.forEach(fields::add);
                else if (node.isObject() && node.has(name)) fields.add(node.get(name));
                for (JsonNode field : fields) {
                    if (bracket < 0) next.add(field);
                    else if (field.isArray()) {
                        String index = segment.substring(bracket + 1, segment.length() - 1);
                        if ("*".equals(index)) field.forEach(next::add);
                        else { try { int i = Integer.parseInt(index); if (i < field.size()) next.add(field.get(i)); }
                            catch (NumberFormatException error) { throw new IllegalArgumentException("产物数组下标过大"); } }
                    }
                }
                MediaAdapterCatalog.require(next.size() <= 1000, "产物路径匹配过多字段");
            }
            current = next;
        }
        if (!multiple) return current.isEmpty() ? MissingNode.getInstance() : current.get(0);
        ArrayNode result = JsonNodeFactory.instance.arrayNode(); current.forEach(result::add); return result;
    }
}
