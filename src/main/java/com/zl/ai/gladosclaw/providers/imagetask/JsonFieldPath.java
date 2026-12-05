package com.zl.ai.gladosclaw.providers.imagetask;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.MissingNode;

import java.util.Locale;
import java.util.Objects;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 受限的 {@code $.a.b[0].c} 点路径：声明式异步配置里读取任务 ID、状态、图片 URL 等
 * 字段的唯一取值方式（需求 §6.2「受限 JSONPath/字段路径」）。
 *
 * <p>刻意不引入 json-path 依赖，也绝不支持任意表达式：只允许 {@code $.} 前缀、
 * 字母/数字/下划线/连字符组成的段，以及<b>非负整数数组下标</b>（{@code name[0]}，
 * QWI-03 的 DashScope 新版协议需要 {@code choices[0].message.content}）。下标越界
 * 由 Jackson 安全返回 missing，不构成注入原语。通配符、负数下标、过滤器、括号、
 * 引号一律拒绝。</p>
 */
public final class JsonFieldPath {

    private static final int MAX_SEGMENTS = 8;
    private static final int MAX_LENGTH = 128;
    /** 段形如 {@code name} 或 {@code name[非负整数]}。 */
    private static final Pattern SEGMENT = Pattern.compile("([A-Za-z0-9_-]+)(?:\\[(\\d+)\\])?");

    private final String raw;
    private final Segment[] segments;

    private record Segment(String name, Integer index) {}

    private JsonFieldPath(String raw, Segment[] segments) {
        this.raw = raw;
        this.segments = segments;
    }

    /** 解析并校验字段路径；格式不合法时抛 {@code IllegalArgumentException}。 */
    public static JsonFieldPath parse(String path) {
        Objects.requireNonNull(path, "path");
        String trimmed = path.trim();
        if (trimmed.isEmpty()) {
            throw new IllegalArgumentException("字段路径不能为空");
        }
        if (trimmed.length() > MAX_LENGTH) {
            throw new IllegalArgumentException("字段路径过长（最多 " + MAX_LENGTH + " 字符）：" + path);
        }
        if (!trimmed.startsWith("$.")) {
            throw new IllegalArgumentException("字段路径必须以 $. 开头：" + path);
        }
        String body = trimmed.substring(2);
        String[] parts = body.split("\\.", -1);
        if (parts.length == 0 || parts.length > MAX_SEGMENTS || body.isEmpty()) {
            throw new IllegalArgumentException("字段路径段数非法（1-" + MAX_SEGMENTS + " 段）：" + path);
        }
        Segment[] segments = new Segment[parts.length];
        for (int i = 0; i < parts.length; i++) {
            Matcher matcher = SEGMENT.matcher(parts[i]);
            if (!matcher.matches()) {
                throw new IllegalArgumentException(
                        "字段路径段只允许 name 或 name[非负整数下标]，不支持通配符/过滤器/负数下标：" + path);
            }
            Integer index = null;
            if (matcher.group(2) != null) {
                try {
                    index = Integer.parseInt(matcher.group(2));
                } catch (NumberFormatException e) {
                    throw new IllegalArgumentException("数组下标过大：" + path);
                }
            }
            segments[i] = new Segment(matcher.group(1), index);
        }
        return new JsonFieldPath(trimmed, segments);
    }

    /** 按路径逐层取值；任一层缺失或类型不符时返回 {@code missing} 节点。 */
    public JsonNode resolve(JsonNode root) {
        JsonNode current = root;
        for (Segment segment : segments) {
            if (current == null || current.isMissingNode()) return MissingNode.getInstance();
            if (segment.index() == null) {
                if (!current.isObject()) return MissingNode.getInstance();
                current = current.path(segment.name());
            } else {
                if (!current.isObject()) return MissingNode.getInstance();
                JsonNode field = current.path(segment.name());
                if (!field.isArray()) return MissingNode.getInstance();
                current = field.path(segment.index());
            }
        }
        return current;
    }

    /** 取文本值；缺失、null 或非文本节点返回 {@code null}。 */
    public String textOrNull(JsonNode root) {
        JsonNode node = resolve(root);
        return node != null && node.isTextual() ? node.asText() : null;
    }

    @Override
    public String toString() {
        return raw;
    }

    /** 归一化为小写（用于状态集合比较等场景）。 */
    public static String normalizeStatus(String status) {
        return status == null ? "" : status.trim().toLowerCase(Locale.ROOT);
    }
}
