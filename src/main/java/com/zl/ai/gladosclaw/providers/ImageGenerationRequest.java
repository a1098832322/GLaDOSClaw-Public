package com.zl.ai.gladosclaw.providers;

import java.util.List;
import java.util.Locale;

/**
 * 统一生图请求模型（文生图 + 图生图一体）。
 *
 * <p>T2I / I2I 由 {@link #referenceImages} 是否为空区分：空 = 纯文生图，
 * 非空 = 带参考图的改图。同一套请求贯穿对话工具与直接 API 两个入口。</p>
 */
public class ImageGenerationRequest {

    /** 参考图输入：base64 数据或 URL，协议分发层负责转成各厂商的线格式。 */
    public static class ImageInput {
        private String mimeType;   // image/png, image/jpeg...
        private String base64Data; // base64 编码的图片数据（不含 data: 前缀）
        private String url;        // 或图片 URL

        public ImageInput() {}

        public static ImageInput fromBase64(String mimeType, String base64Data) {
            ImageInput input = new ImageInput();
            input.mimeType = mimeType;
            input.base64Data = base64Data;
            return input;
        }

        public static ImageInput fromUrl(String url) {
            ImageInput input = new ImageInput();
            input.url = url;
            return input;
        }

        public String getMimeType() { return mimeType; }
        public void setMimeType(String mimeType) { this.mimeType = mimeType; }
        public String getBase64Data() { return base64Data; }
        public void setBase64Data(String base64Data) { this.base64Data = base64Data; }
        public String getUrl() { return url; }
        public void setUrl(String url) { this.url = url; }

        public boolean hasUrl() { return url != null && !url.isBlank(); }
        public boolean hasBase64() { return base64Data != null && !base64Data.isBlank(); }

        /** data: URL 形式（无 base64 时返回 null）。 */
        public String toDataUrl() {
            if (!hasBase64()) return null;
            String mime = mimeType == null || mimeType.isBlank() ? "image/png" : mimeType;
            return "data:" + mime + ";base64," + base64Data;
        }
    }

    /** 必填：图像描述（T2I 与 I2I 共用）。 */
    private java.util.Map<String, Object> options = new java.util.LinkedHashMap<>();
    public java.util.Map<String, Object> getOptions() { return options; }
    public void setOptions(java.util.Map<String, Object> value) { options = value == null ? java.util.Map.of() : new java.util.LinkedHashMap<>(value); }

    private String prompt;
    /** 可选：I2I 参考图；非空即视为图生图。 */
    private List<ImageInput> referenceImages = List.of();
    /** 可选：图像编辑遮罩；当前仅 OpenAI Images 协议支持。 */
    private ImageInput maskImage;
    /** 可选：尺寸，如 1024x1024；协议不支持时忽略。 */
    private String size;
    /** 可选：生成数量，默认 1。 */
    private Integer count;
    /** 可选：负面提示。 */
    private String negativePrompt;
    /** 可选：指定生图模型（ModelsConfig 登记名）；空则按本地优先策略自动选型。 */
    private String modelName;
    /** 可选：提示词智能改写（dashscope_mm / dashscope；默认 true）。 */
    private Boolean promptExtend;
    /** 可选：提示词改写模式 direct/agent（仅 qwen-image）。 */
    private String promptExtendMode;
    /** 可选：思考模式（仅 qwen-image）。 */
    private Boolean enableThinking;
    /** 可选：随机种子。 */
    private Long seed;
    /** 可选：是否添加水印（默认 false）。 */
    private Boolean watermark;

    public ImageGenerationRequest() {}

    public ImageGenerationRequest(String prompt) {
        this.prompt = prompt;
    }

    public String getPrompt() { return prompt; }
    public void setPrompt(String prompt) { this.prompt = prompt; }
    public List<ImageInput> getReferenceImages() { return referenceImages; }
    public void setReferenceImages(List<ImageInput> referenceImages) {
        this.referenceImages = referenceImages == null ? List.of() : referenceImages;
    }
    public ImageInput getMaskImage() { return maskImage; }
    public void setMaskImage(ImageInput maskImage) { this.maskImage = maskImage; }
    public String getSize() { return size; }
    public void setSize(String size) { this.size = size; }
    public Integer getCount() { return count; }
    public void setCount(Integer count) { this.count = count; }
    public String getNegativePrompt() { return negativePrompt; }
    public void setNegativePrompt(String negativePrompt) { this.negativePrompt = negativePrompt; }
    public String getModelName() { return modelName; }
    public void setModelName(String modelName) { this.modelName = modelName; }
    public Boolean getPromptExtend() { return promptExtend; }
    public void setPromptExtend(Boolean promptExtend) { this.promptExtend = promptExtend; }
    public String getPromptExtendMode() { return promptExtendMode; }
    public void setPromptExtendMode(String promptExtendMode) { this.promptExtendMode = promptExtendMode; }
    public Boolean getEnableThinking() { return enableThinking; }
    public void setEnableThinking(Boolean enableThinking) { this.enableThinking = enableThinking; }
    public Long getSeed() { return seed; }
    public void setSeed(Long seed) { this.seed = seed; }
    public Boolean getWatermark() { return watermark; }
    public void setWatermark(Boolean watermark) { this.watermark = watermark; }

    /** 生成数量下限保护（IGF-10）：全局上限放宽到 6，模型级上限由协议层按模型收敛。 */
    public int effectiveCount() {
        return count == null || count < 1 ? 1 : Math.min(count, 6);
    }

    /** 是否为图生图（带参考图）。 */
    public boolean isImageToImage() {
        return referenceImages != null && !referenceImages.isEmpty();
    }

    /** 解析 "宽x高" 尺寸；非法或缺省返回 null。 */
    public int[] parseSize() {
        if (size == null || size.isBlank()) return null;
        String[] parts = size.trim().toLowerCase(Locale.ROOT).split("[x×*]");
        if (parts.length != 2) return null;
        try {
            int w = Integer.parseInt(parts[0].trim());
            int h = Integer.parseInt(parts[1].trim());
            if (w < 16 || h < 16 || w > 8192 || h > 8192) return null;
            return new int[]{w, h};
        } catch (NumberFormatException e) {
            return null;
        }
    }
}
