package com.zl.ai.gladosclaw.config;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonValue;

import java.util.Locale;

/**
 * 视频生成请求协议：视频模型定义通过 {@code video_protocol} 声明自己说哪种"方言"，
 * 请求构建端按协议分发到不同端点与请求体格式。
 *
 * <p>与 {@link ImageGenerationProtocol} 语义分离（需求 VGI-01 / D1）：视频生成与
 * 生图虽共用同一套异步任务引擎与状态机，但协议值独立登记，避免生图协议语义纠缠。
 * 首期仅阿里云百炼 6 类视频模型（万相 3.0 / HappyHorse 系 / MiniMax），它们共用
 * 同一套 DashScope 异步视频合成端点（需求调研 §2.1）。</p>
 */
public enum VideoGenerationProtocol {

    /** 阿里云百炼视频生成（异步任务制）：POST {apiBase}/api/v1/services/aigc/video-generation/video-synthesis，轮询 /api/v1/tasks/{task_id}。 */
    DASHSCOPE_VIDEO("dashscope_video"),

    /** 未配置协议：视频模型不可用，请求端不得猜测。 */
    MEDIA_ADAPTER("media_adapter"),

    NONE("none");

    private final String wireValue;

    VideoGenerationProtocol(String wireValue) {
        this.wireValue = wireValue;
    }

    @JsonValue
    public String wireValue() {
        return wireValue;
    }

    @JsonCreator
    public static VideoGenerationProtocol fromJson(String value) {
        if (value == null || value.isBlank()) return NONE;
        String normalized = value.trim().toLowerCase(Locale.ROOT).replace('-', '_');
        for (VideoGenerationProtocol protocol : values()) {
            if (protocol.wireValue.equals(normalized) || protocol.name().equals(normalized.toUpperCase(Locale.ROOT))) {
                return protocol;
            }
        }
        throw new IllegalArgumentException("Unknown video generation protocol: " + value);
    }
}
