package com.zl.ai.gladosclaw.providers;

import lombok.Getter;
import lombok.Setter;

import java.util.List;
import java.util.Locale;

@Getter
/**
 * 统一生图响应：图片 base64 + 使用的模型 + 预估成本，屏蔽厂商差异。
 */
public class ImageGenerationResult {

    @Getter
    @Setter
    /** 一张生成结果图。 */
    public static class ImageOutput {
        private String mimeType;   // 默认 image/png
        private String base64Data; // 不含 data: 前缀

        public ImageOutput() {}

        public ImageOutput(String mimeType, String base64Data) {
            this.mimeType = mimeType;
            this.base64Data = base64Data;
        }

        /** 前端内联渲染用 data: URL。 */
        public String toDataUrl() {
            String mime = mimeType == null || mimeType.isBlank() ? "image/png" : mimeType;
            return "data:" + mime + ";base64," + base64Data;
        }
    }

    private final List<ImageOutput> images;
    private final String modelUsed;
    /** 单张预估成本（元）；null = 未配置成本，不展示。 */
    private final Double estimatedCost;

    public ImageGenerationResult(List<ImageOutput> images, String modelUsed, Double estimatedCost) {
        this.images = images == null ? List.of() : images;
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
