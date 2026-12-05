package com.zl.ai.gladosclaw.webtools;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.MissingNode;

import java.util.ArrayList;
import java.util.List;

/**
 * 极简 JSONPath 解析器（零第三方依赖）。
 *
 * <p>只支持声明式描述符需要的语法子集：</p>
 * <ul>
 *   <li>{@code $} —— 根节点；</li>
 *   <li>{@code .field} —— 对象字段；</li>
 *   <li>{@code ['field']} / {@code ["field"]} —— 带特殊字符的字段；</li>
 *   <li>{@code [0]} —— 数组下标；</li>
 *   <li>{@code [*]} —— 数组通配。</li>
 * </ul>
 *
 * <p>路径可省略前导 {@code $}（如 {@code results[0].title}），便于在数组元素上
 * 做「相对路径」映射。缺失路径统一返回 {@code null}，不抛异常。</p>
 */
public final class JsonPath {

    private JsonPath() {}

    /**
     * 读取单个节点；路径不存在或最终值为 JSON null 时返回 {@code null}。
     */
    public static JsonNode read(JsonNode root, String path) {
        if (root == null) {
            return null;
        }
        List<JsonNode> nodes = resolve(root, path);
        for (JsonNode node : nodes) {
            if (node != null && !node.isMissingNode() && !node.isNull()) {
                return node;
            }
        }
        return null;
    }

    /**
     * 读取结果列表。
     *
     * <p>若最终节点是数组则展开为元素列表；若路径含 {@code [*]}，返回全部命中项。
     * 不存在时返回空列表。</p>
     */
    public static List<JsonNode> readList(JsonNode root, String path) {
        if (root == null) {
            return List.of();
        }
        List<JsonNode> values = new ArrayList<>();
        for (JsonNode node : resolve(root, path)) {
            if (node == null || node.isMissingNode() || node.isNull()) {
                continue;
            }
            if (node.isArray()) {
                node.forEach(child -> {
                    if (child != null && !child.isNull() && !child.isMissingNode()) {
                        values.add(child);
                    }
                });
            } else {
                values.add(node);
            }
        }
        return values;
    }

    /**
     * 判断路径是否缺失、为 null 或为空数组。
     *
     * <p>用于 {@code response.emptyWhenMissing} 语义：空结果应视为正常返回。</p>
     */
    public static boolean isMissingOrEmptyArray(JsonNode root, String path) {
        JsonNode node = read(root, path);
        return node == null || node.isMissingNode() || node.isNull()
                || (node.isArray() && node.isEmpty());
    }

    // ------------------------------------------------------------------
    // 解析与求值
    // ------------------------------------------------------------------

    private enum Kind { FIELD, INDEX, WILDCARD }

    private record Segment(Kind kind, String name, int index) {
        static Segment field(String name) {
            return new Segment(Kind.FIELD, name, -1);
        }

        static Segment index(int index) {
            return new Segment(Kind.INDEX, null, index);
        }

        static Segment wildcard() {
            return new Segment(Kind.WILDCARD, null, -1);
        }
    }

    private static List<JsonNode> resolve(JsonNode root, String path) {
        List<JsonNode> current = new ArrayList<>();
        current.add(root);
        for (Segment segment : parse(path)) {
            List<JsonNode> next = new ArrayList<>();
            for (JsonNode node : current) {
                apply(segment, node, next);
            }
            if (next.isEmpty()) {
                return List.of();
            }
            current = next;
        }
        return current;
    }

    private static void apply(Segment segment, JsonNode node, List<JsonNode> out) {
        if (node == null || node.isMissingNode() || node.isNull()) {
            return;
        }
        switch (segment.kind()) {
            case FIELD -> {
                if (node.isObject()) {
                    JsonNode child = node.get(segment.name());
                    if (child != null && !child.isMissingNode()) {
                        out.add(child);
                    }
                }
            }
            case INDEX -> {
                if (node.isArray()) {
                    int index = segment.index();
                    if (index >= 0 && index < node.size()) {
                        out.add(node.get(index));
                    }
                }
            }
            case WILDCARD -> {
                if (node.isArray()) {
                    node.forEach(out::add);
                } else if (node.isObject()) {
                    node.elements().forEachRemaining(out::add);
                }
            }
            default -> {
                // 不可能到达
            }
        }
    }

    private static List<Segment> parse(String path) {
        if (path == null || path.isBlank()) {
            return List.of();
        }
        String p = path.trim();
        int i = 0;
        if (p.charAt(0) == '$') {
            i = 1;
        }
        List<Segment> segments = new ArrayList<>();
        int len = p.length();
        while (i < len) {
            char c = p.charAt(i);
            if (c == '.') {
                i++;
                if (i >= len) {
                    break;
                }
                if (p.charAt(i) == '*') {
                    segments.add(Segment.wildcard());
                    i++;
                } else {
                    int start = i;
                    while (i < len && p.charAt(i) != '.' && p.charAt(i) != '[') {
                        i++;
                    }
                    addField(segments, p.substring(start, i));
                }
            } else if (c == '[') {
                int close = p.indexOf(']', i);
                if (close < 0) {
                    throw new IllegalArgumentException("JSONPath 缺少 ']'：" + path);
                }
                String inner = p.substring(i + 1, close).trim();
                if ("*".equals(inner)) {
                    segments.add(Segment.wildcard());
                } else if (isQuoted(inner)) {
                    segments.add(Segment.field(inner.substring(1, inner.length() - 1)));
                } else {
                    try {
                        segments.add(Segment.index(Integer.parseInt(inner)));
                    } catch (NumberFormatException e) {
                        addField(segments, inner);
                    }
                }
                i = close + 1;
            } else {
                int start = i;
                while (i < len && p.charAt(i) != '.' && p.charAt(i) != '[') {
                    i++;
                }
                addField(segments, p.substring(start, i));
            }
        }
        return segments;
    }

    private static void addField(List<Segment> segments, String name) {
        if (name != null && !name.isEmpty()) {
            segments.add(Segment.field(name));
        }
    }

    private static boolean isQuoted(String value) {
        return value.length() >= 2
                && ((value.startsWith("'") && value.endsWith("'"))
                || (value.startsWith("\"") && value.endsWith("\"")));
    }

    /** 供调试/测试使用的「路径是否存在」快捷方法。 */
    static boolean exists(JsonNode root, String path) {
        JsonNode node = read(root, path);
        return node != null && !(node instanceof MissingNode);
    }
}
