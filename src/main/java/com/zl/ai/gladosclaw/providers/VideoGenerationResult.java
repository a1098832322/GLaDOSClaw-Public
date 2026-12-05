package com.zl.ai.gladosclaw.providers;

import lombok.Getter;
import lombok.Setter;

import java.util.List;
import java.util.Locale;

@Getter
/**
 * 统一视频生成响应：视频 base64（或引用）+ 使用的模型 + 预估成本 + 时长/帧率，屏蔽厂商差异。
 *
 * <p>与 {@link ImageGenerationResult} 同源：协议层负责厂商差异，成本与模型名由
 * {@code VideoGenerationService} 统一回填。视频产物体积大（几十 MB），视频字节
 * 只存在于内存中的返回对象，落盘与归属登记由 {@code GeneratedVideoStore} 完成。</p>
 */
public class VideoGenerationResult {

    @Getter
    @Setter
    /** 一段生成结果视频。 */
    public static class VideoOutput {
        private String mimeType;        // 默认 video/mp4
        private String base64Data;      // 不含 data: 前缀
        private Integer durationSeconds; // 时长（秒），已知时填写
        private Integer fps;            // 帧率，已知时填写

        public VideoOutput() {}

        public VideoOutput(String mimeType, String base64Data) {
            this(mimeType, base64Data, null, null);
        }

        public VideoOutput(String mimeType, String base64Data, Integer durationSeconds, Integer fps) {
            this.mimeType = mimeType;
            this.base64Data = base64Data;
            this.durationSeconds = durationSeconds;
            this.fps = fps;
        }

        /** 前端内联渲染用 data: URL。 */
        public String toDataUrl() {
            String mime = mimeType == null || mimeType.isBlank() ? "video/mp4" : mimeType;
            return "data:" + mime + ";base64," + base64Data;
        }
    }

    private final List<VideoOutput> videos;
    private final String modelUsed;
    /** 预估总成本（元）；null = 未配置成本，不展示。 */
    private final Double estimatedCost;

    public VideoGenerationResult(List<VideoOutput> videos, String modelUsed, Double estimatedCost) {
        this.videos = videos == null ? List.of() : videos;
        this.modelUsed = modelUsed;
        this.estimatedCost = estimatedCost;
    }

    /** 成本展示文案；不展示时返回空串。 */
    public String costText() {
        if (estimatedCost == null || estimatedCost <= 0) return "";
        if (estimatedCost >= 0.01) {
            return String.format(Locale.ROOT, "¥%.2f", estimatedCost);
        }
        return String.format(Locale.ROOT, "¥%.4f", estimatedCost);
    }
}
