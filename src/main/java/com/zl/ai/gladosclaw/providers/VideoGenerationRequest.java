package com.zl.ai.gladosclaw.providers;

import java.util.ArrayList;
import java.util.List;

/**
 * 统一视频生成请求模型（文生视频 + 图生视频 + 参考生视频 + 视频编辑一体）。
 *
 * <p>与 {@link ImageGenerationRequest} 同源设计：同一套请求贯穿未来的对话工具与
 * 直接 API 入口。视频请求与生图请求的区别在于「素材」语义更丰富——不再是单一
 * 「参考图」，而是首帧/尾帧/参考图/参考视频/参考音频/文件/链接/视频八种语义媒体
 * （需求 VGI-02 / D6「语义化媒体类型」）。</p>
 *
 * <p>请求侧用语义类型表达，协议构建层（{@link VideoRequestBuilder}）再按模型把
 * 语义类型映射到各厂商的 wire 值（如 MiniMax 的参考图是 {@code image_url}）。</p>
 */
public class VideoGenerationRequest {

    /** 语义化媒体类型（需求 D6）：与厂商 wire 值解耦。 */
    public enum MediaKind {
        /** 首帧（严格作视频第一帧）。 */
        FIRST_FRAME,
        /** 尾帧（严格作视频最后一帧）。 */
        LAST_FRAME,
        /** 参考图（多图参考 / 风格参考）。 */
        REFERENCE_IMAGE,
        /** 参考视频。 */
        REFERENCE_VIDEO,
        /** 参考音频。 */
        REFERENCE_AUDIO,
        /** 文件（文档/表格/PPT/PDF 等，仅万相 All-in-One）。 */
        FILE,
        /** 网页链接（仅万相 All-in-One）。 */
        LINK,
        /** 待编辑的源视频（视频编辑）。 */
        VIDEO
    }

    /**
     * 一段媒体素材：二进制的图片/视频/音频用 {@code url} 或 {@code base64Data} 承载，
     * 文件/链接用 {@code text} 承载（文件为工作空间路径或 URL，链接为网页 URL）。
     */
    public static class VideoMedia {
        private MediaKind kind;
        private String mimeType;
        private String url;
        private String base64Data;
        private String text;

        public VideoMedia() {}

        public static VideoMedia of(MediaKind kind) {
            VideoMedia media = new VideoMedia();
            media.kind = kind;
            return media;
        }

        public static VideoMedia image(MediaKind kind, String mimeType, String base64Data) {
            VideoMedia media = of(kind);
            media.mimeType = mimeType;
            media.base64Data = base64Data;
            return media;
        }

        public static VideoMedia imageUrl(MediaKind kind, String mimeType, String url) {
            VideoMedia media = of(kind);
            media.mimeType = mimeType;
            media.url = url;
            return media;
        }

        public static VideoMedia text(MediaKind kind, String text) {
            VideoMedia media = of(kind);
            media.text = text;
            return media;
        }

        public MediaKind getKind() { return kind; }
        public void setKind(MediaKind kind) { this.kind = kind; }
        public String getMimeType() { return mimeType; }
        public void setMimeType(String mimeType) { this.mimeType = mimeType; }
        public String getUrl() { return url; }
        public void setUrl(String url) { this.url = url; }
        public String getBase64Data() { return base64Data; }
        public void setBase64Data(String base64Data) { this.base64Data = base64Data; }
        public String getText() { return text; }
        public void setText(String text) { this.text = text; }

        public boolean hasUrl() { return url != null && !url.isBlank(); }
        public boolean hasBase64() { return base64Data != null && !base64Data.isBlank(); }
        public boolean hasText() { return text != null && !text.isBlank(); }

        /** data: URL 形式（无 base64 时返回 null）。 */
        public String toDataUrl() {
            if (!hasBase64()) return null;
            String mime = mimeType == null || mimeType.isBlank() ? "application/octet-stream" : mimeType;
            return "data:" + mime + ";base64," + base64Data;
        }
    }

    /** 必填：视频描述。 */
    private java.util.Map<String, Object> options = new java.util.LinkedHashMap<>();
    public java.util.Map<String, Object> getOptions() { return options; }
    public void setOptions(java.util.Map<String, Object> value) { options = value == null ? java.util.Map.of() : new java.util.LinkedHashMap<>(value); }

    private String prompt;
    /** 可选：媒体素材列表（非空即图生/参考生/编辑等）。 */
    private List<VideoMedia> media = List.of();
    /** 可选：分辨率（1080P/720P/480P/768P/2K），各模型取值不同。 */
    private String resolution;
    /** 可选：宽高比（16:9/9:16/1:1/4:3/3:4/21:9/adaptive 等）。 */
    private String ratio;
    /** 可选：时长（秒），各模型范围不同。 */
    private Integer duration;
    /** 可选：是否生成音频（wan3）。 */
    private Boolean audio;
    /** 可选：随机种子。 */
    private Long seed;
    /** 可选：是否添加水印（默认按模型）。 */
    private Boolean watermark;
    /** 可选：提示词智能改写（wan3）。 */
    private Boolean promptExtend;
    /** 可选：指定视频模型（ModelsConfig 登记名）；空则自动选型。 */
    private String modelName;
    private com.zl.ai.gladosclaw.providers.media.MediaTaskSnapshot recoverySnapshot;
    public com.zl.ai.gladosclaw.providers.media.MediaTaskSnapshot getRecoverySnapshot() { return recoverySnapshot; }
    public void setRecoverySnapshot(com.zl.ai.gladosclaw.providers.media.MediaTaskSnapshot value) { recoverySnapshot = value; }

    public VideoGenerationRequest() {}

    public VideoGenerationRequest(String prompt) {
        this.prompt = prompt;
    }

    public String getPrompt() { return prompt; }
    public void setPrompt(String prompt) { this.prompt = prompt; }
    public List<VideoMedia> getMedia() { return media; }
    public void setMedia(List<VideoMedia> media) { this.media = media == null ? List.of() : media; }
    public String getResolution() { return resolution; }
    public void setResolution(String resolution) { this.resolution = resolution; }
    public String getRatio() { return ratio; }
    public void setRatio(String ratio) { this.ratio = ratio; }
    public Integer getDuration() { return duration; }
    public void setDuration(Integer duration) { this.duration = duration; }
    public Boolean getAudio() { return audio; }
    public void setAudio(Boolean audio) { this.audio = audio; }
    public Long getSeed() { return seed; }
    public void setSeed(Long seed) { this.seed = seed; }
    public Boolean getWatermark() { return watermark; }
    public void setWatermark(Boolean watermark) { this.watermark = watermark; }
    public Boolean getPromptExtend() { return promptExtend; }
    public void setPromptExtend(Boolean promptExtend) { this.promptExtend = promptExtend; }
    public String getModelName() { return modelName; }
    public void setModelName(String modelName) { this.modelName = modelName; }

    /** 指定语义类型的媒体数量。 */
    public int mediaCount(MediaKind kind) {
        int count = 0;
        for (VideoMedia m : media) {
            if (m != null && m.getKind() == kind) count++;
        }
        return count;
    }

    /** 是否含有指定语义类型的媒体。 */
    public boolean hasMedia(MediaKind kind) {
        return mediaCount(kind) > 0;
    }

    /** 是否含首帧/尾帧（图生视频）。 */
    public boolean hasFrame() {
        return hasMedia(MediaKind.FIRST_FRAME) || hasMedia(MediaKind.LAST_FRAME);
    }

    /**
     * 推断本次请求的场景能力（t2v / i2v / r2v / video_edit），用于模型选型过滤。
     *
     * <ul>
     *   <li>含待编辑源视频 → {@code video_edit}；</li>
     *   <li>含首帧/尾帧 → {@code i2v}（图生视频）；</li>
     *   <li>含参考图/参考视频/参考音频 → {@code r2v}（参考生视频）；</li>
     *   <li>其余 → {@code t2v}（文生视频）。</li>
     * </ul>
     */
    public String capability() {
        if (hasMedia(MediaKind.VIDEO)) return "video_edit";
        if (hasFrame()) return "i2v";
        if (hasMedia(MediaKind.REFERENCE_IMAGE) || hasMedia(MediaKind.REFERENCE_VIDEO)
                || hasMedia(MediaKind.REFERENCE_AUDIO)) return "r2v";
        return "t2v";
    }

    /** 有效时长：未配置时返回各模型的默认值由构建层处理，这里只做下限保护。 */
    public int effectiveDuration() {
        return duration == null || duration < 1 ? 1 : duration;
    }

    /** 收集全部媒体（非 null），供构建层遍历。 */
    public List<VideoMedia> mediaList() {
        List<VideoMedia> result = new ArrayList<>();
        for (VideoMedia m : media) {
            if (m != null) result.add(m);
        }
        return result;
    }
}
