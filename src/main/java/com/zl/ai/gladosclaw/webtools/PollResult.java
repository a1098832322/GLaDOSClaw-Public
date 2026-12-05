package com.zl.ai.gladosclaw.webtools;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 异步轮询的终态结果。
 *
 * @param status 统一状态（当前实现仅返回 SUCCESS；失败以异常表达）
 * @param fields 按 {@code poll.resultFields} 映射出的结果字段（缺失字段保留 null）
 * @param taskId 服务端任务 ID
 */
public record PollResult(String status, Map<String, Object> fields, String taskId) {

    public PollResult {
        fields = fields == null ? Map.of()
                : Collections.unmodifiableMap(new LinkedHashMap<>(fields));
    }
}
