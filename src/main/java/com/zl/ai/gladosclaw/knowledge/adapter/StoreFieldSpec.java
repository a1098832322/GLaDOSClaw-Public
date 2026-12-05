package com.zl.ai.gladosclaw.knowledge.adapter;

import java.util.List;

/**
 * 向量库类型描述符里的单个配置字段（§4.1）。{@code key} 为 {@code "url"} /
 * {@code "apiKey"} / {@code "options.database"} 这类点路径，前端据此动态渲染表单，
 * 后端据此做必填校验与密钥统一脱敏（{@code kind=SECRET}）。
 */
public record StoreFieldSpec(
        String key,
        String label,
        FieldKind kind,
        boolean required,
        String defaultValue,
        List<String> choices,
        String help) {

    public static StoreFieldSpec text(String key, String label, boolean required, String help) {
        return new StoreFieldSpec(key, label, FieldKind.TEXT, required, "", List.of(), help);
    }

    public static StoreFieldSpec url(String key, String label, boolean required, String help) {
        return new StoreFieldSpec(key, label, FieldKind.URL, required, "", List.of(), help);
    }

    public static StoreFieldSpec secret(String key, String label, boolean required, String help) {
        return new StoreFieldSpec(key, label, FieldKind.SECRET, required, "", List.of(), help);
    }

    public static StoreFieldSpec select(String key, String label, boolean required,
                                         String defaultValue, List<String> choices, String help) {
        return new StoreFieldSpec(key, label, FieldKind.SELECT, required, defaultValue, choices, help);
    }
}
