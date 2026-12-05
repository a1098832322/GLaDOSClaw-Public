package com.zl.ai.gladosclaw.providers.adapter;

import java.util.Map;

/**
 * 上游任务的引用（需求 §4.2）：轮询该任务所需的全部标识。
 *
 * @param taskId     上游任务 ID（百炼 {@code output.task_id} / ComfyUI {@code prompt_id}）
 * @param pollUrl    供应商给出的轮询地址；为空时由适配器按自身协议拼接
 * @param attributes 适配器私有上下文（如 ComfyUI 的 client_id），调用方不得解释
 */
public record ProviderTaskRef(String taskId, String pollUrl, Map<String, String> attributes) {

    public ProviderTaskRef {
        attributes = attributes == null ? Map.of() : Map.copyOf(attributes);
    }

    public static ProviderTaskRef of(String taskId) {
        return new ProviderTaskRef(taskId, null, Map.of());
    }

    public String attribute(String name) {
        return attributes.get(name);
    }
}
