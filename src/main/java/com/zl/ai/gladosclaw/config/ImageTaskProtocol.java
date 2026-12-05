package com.zl.ai.gladosclaw.config;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonValue;

import java.util.Locale;

/**
 * 异步任务协议：描述提交后如何轮询和取结果的声明式协议族（需求 §6.2）。
 *
 * <p>与 {@link ImageGenerationProtocol}（提交请求的"方言"）职责分离：前者管
 * 提交请求怎么构造，这里管提交之后怎么轮询、怎么取图。首期只有一个通用
 * REST/JSON 任务协议；新供应商若需要全新签名算法或非 JSON 编码，应通过
 * 安全评审后新增受控协议实现，而不是放宽这里的表达能力。</p>
 */
public enum ImageTaskProtocol {

    /** 通用 REST/JSON 任务协议：JSON 提交 + GET 轮询 + 声明式字段路径取结果。 */
    REST_JSON_TASK("rest_json_task");

    private final String wireValue;

    ImageTaskProtocol(String wireValue) {
        this.wireValue = wireValue;
    }

    @JsonValue
    public String wireValue() {
        return wireValue;
    }

    @JsonCreator
    public static ImageTaskProtocol fromJson(String value) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException("异步任务协议（async_task.protocol）不能为空");
        }
        String normalized = value.trim().toLowerCase(Locale.ROOT);
        for (ImageTaskProtocol protocol : values()) {
            if (protocol.wireValue.equals(normalized)) return protocol;
        }
        throw new IllegalArgumentException("Unknown image task protocol: " + value);
    }
}
