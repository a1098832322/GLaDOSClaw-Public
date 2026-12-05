package com.zl.ai.gladosclaw.config;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonValue;

import java.util.Locale;

/**
 * 生图请求协议：一张图像模型定义通过 {@code image_protocol} 声明自己说哪种"方言"，
 * 请求构建端按协议分发到不同端点与请求体格式（借鉴 {@link ReasoningProtocol}
 * 的"按协议分发"模式）。
 *
 * <p>协议属于模型路由而非提供商：同一个提供商下可以既有 openai_images 的模型
 * 也有 sd_webui 的本地服务。</p>
 */
public enum ImageGenerationProtocol {

    /** OpenAI Images API：POST {apiBase}/images/generations，同步返回 b64_json 或 url */
    OPENAI_IMAGES("openai_images"),

    /** 火山方舟 Seedream：POST {apiBase}/images/generations，OpenAI 风格但带 Ark 专有参数 */
    VOLC_SEEDREAM("volc_seedream"),

    /** 阿里云百炼：异步任务制，提交后轮询任务结果 */
    DASHSCOPE("dashscope"),

    /** 阿里云百炼新版多模态协议（qwen-image 全系 + wan2.6）：POST {apiBase}/services/aigc/multimodal-generation/generation，同步+异步 */
    DASHSCOPE_MM("dashscope_mm"),

    /** Google Gemini：POST {apiBase}/models/{model}:generateContent，responseModalities 含 IMAGE */
    GOOGLE_GENERATE_CONTENT("google_generate_content"),

    /** Stable Diffusion WebUI：POST {apiBase}/txt2img 或 /img2img */
    SD_WEBUI("sd_webui"),

    /** ComfyUI：POST {apiBase}/prompt 提交工作流，轮询 /history 取图 */
    COMFYUI("comfyui"),

    /** 未配置协议：图像模型不可用，请求端不得猜测 */
    MEDIA_ADAPTER("media_adapter"),

    NONE("none");

    private final String wireValue;

    ImageGenerationProtocol(String wireValue) {
        this.wireValue = wireValue;
    }

    @JsonValue
    public String wireValue() {
        return wireValue;
    }

    @JsonCreator
    public static ImageGenerationProtocol fromJson(String value) {
        if (value == null || value.isBlank()) return NONE;
        String normalized = value.trim().toLowerCase(Locale.ROOT).replace('-', '_');
        for (ImageGenerationProtocol protocol : values()) {
            if (protocol.wireValue.equals(normalized) || protocol.name().equals(normalized.toUpperCase(Locale.ROOT))) {
                return protocol;
            }
        }
        throw new IllegalArgumentException("Unknown image generation protocol: " + value);
    }

    /** 该协议是否原生支持图生图（带参考图）。 */
    public boolean supportsImageToImage() {
        return switch (this) {
            case OPENAI_IMAGES, VOLC_SEEDREAM, DASHSCOPE, DASHSCOPE_MM, GOOGLE_GENERATE_CONTENT, SD_WEBUI, COMFYUI -> true;
            case MEDIA_ADAPTER, NONE -> false;
        };
    }
}
