package com.zl.ai.gladosclaw.providers.adapter;

import com.zl.ai.gladosclaw.config.ImageGenerationProtocol;

import java.util.EnumMap;
import java.util.List;
import java.util.Map;

/**
 * 生图协议适配器注册表（需求 §4.2）：协议枚举 → 适配器实现的唯一映射。
 *
 * <p>{@link ImageGenerationProtocol#NONE} 刻意<b>不注册</b>——「没配协议」不是一种
 * 协议，调用方必须显式处理（保持历史错误文案：未配置生图协议）。</p>
 */
public final class ImageProtocolAdapters {

    private static final Map<ImageGenerationProtocol, ImageProtocolAdapter> ADAPTERS = build();

    private ImageProtocolAdapters() {
    }

    private static Map<ImageGenerationProtocol, ImageProtocolAdapter> build() {
        Map<ImageGenerationProtocol, ImageProtocolAdapter> map = new EnumMap<>(ImageGenerationProtocol.class);
        for (ImageProtocolAdapter adapter : List.of(
                new OpenAiImagesAdapter(),
                new VolcSeedreamAdapter(),
                new DashScopeAdapter(),
                new DashScopeMmAdapter(),
                new GoogleGenerateContentAdapter(),
                new SdWebuiAdapter(),
                new ComfyuiAdapter())) {
            map.put(adapter.protocolId(), adapter);
        }
        return Map.copyOf(map);
    }

    /**
     * 取协议对应的适配器。
     *
     * @throws IllegalStateException 协议为 {@code NONE} 或尚未注册——调用方必须在
     *         进入这里之前用业务语言拒绝（见 {@code ImageRequestBuilder.generate}），
     *         本异常只用于暴露编程错误
     */
    public static ImageProtocolAdapter forProtocol(ImageGenerationProtocol protocol) {
        ImageProtocolAdapter adapter = ADAPTERS.get(protocol);
        if (adapter == null) {
            throw new IllegalStateException("未注册的生图协议适配器: " + protocol);
        }
        return adapter;
    }

    /** 已注册协议数（供自检/诊断使用）。 */
    public static int count() {
        return ADAPTERS.size();
    }
}
