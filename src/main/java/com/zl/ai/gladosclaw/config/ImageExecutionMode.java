package com.zl.ai.gladosclaw.config;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonValue;

import java.util.Locale;

/**
 * 生图执行模式：模型级 sync/async 选择（需求 §6.1）。
 *
 * <p>执行模式属于具体模型路由而不是 Provider：同一 Provider 可能同时有同步模型
 * 和异步模型。不提供含义模糊的 {@code auto}；若未来增加自动选择，需另行定义
 * 能力探测与降级规则。</p>
 */
public enum ImageExecutionMode {

    /** 同步执行：一次请求等待结果（既有行为，缺省值）。 */
    SYNC("sync"),

    /** 异步执行：提交任务后由服务端在本次调用内有界轮询，等待最终图片。 */
    ASYNC("async");

    private final String wireValue;

    ImageExecutionMode(String wireValue) {
        this.wireValue = wireValue;
    }

    @JsonValue
    public String wireValue() {
        return wireValue;
    }

    @JsonCreator
    public static ImageExecutionMode fromJson(String value) {
        if (value == null || value.isBlank()) return SYNC;
        String normalized = value.trim().toLowerCase(Locale.ROOT);
        for (ImageExecutionMode mode : values()) {
            if (mode.wireValue.equals(normalized)) return mode;
        }
        throw new IllegalArgumentException("Unknown image execution mode: " + value);
    }
}
