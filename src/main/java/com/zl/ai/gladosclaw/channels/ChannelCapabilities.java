package com.zl.ai.gladosclaw.channels;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 通道媒体能力画像（FR-BOT-M03）。
 *
 * <p>核心不得假设所有 BOT 平台支持相同的媒体形态。插件在启动或首次使用时通过
 * {@code channel.capabilities} 声明能力；协商失败或插件未实现协商时，一律退化为
 * {@link #textOnly()}，保证旧插件仍能发送纯文本。</p>
 *
 * <p>平台差异（是否先上传、是否支持 data URL、单条消息如何拆分）由插件适配层处理，
 * 核心只读取规范化能力与发送结果，不判断目标平台名称。</p>
 */
public record ChannelCapabilities(
        boolean text,
        boolean image,
        boolean file,
        boolean audio,
        boolean video,
        boolean card,
        boolean markdown,
        long maxImageBytes,
        long maxFileBytes,
        int maxAttachments,
        long maxTurnBytes,
        boolean supportsDataUrl,
        boolean supportsLocalFileReference,
        String replyMode) {

    /** 单附件大小上限的保守兜底，与 {@code OutboundMediaPolicy} 的默认值同口径。 */
    public static final long FALLBACK_MAX_IMAGE_BYTES = 10L * 1024 * 1024;
    public static final long FALLBACK_MAX_FILE_BYTES = 20L * 1024 * 1024;
    public static final int FALLBACK_MAX_ATTACHMENTS = 10;
    public static final long FALLBACK_MAX_TURN_BYTES = 30L * 1024 * 1024;

    public ChannelCapabilities {
        replyMode = replyMode == null || replyMode.isBlank() ? "single" : replyMode.trim();
        maxImageBytes = maxImageBytes > 0 ? maxImageBytes : FALLBACK_MAX_IMAGE_BYTES;
        maxFileBytes = maxFileBytes > 0 ? maxFileBytes : FALLBACK_MAX_FILE_BYTES;
        maxAttachments = maxAttachments > 0 ? maxAttachments : FALLBACK_MAX_ATTACHMENTS;
        maxTurnBytes = maxTurnBytes > 0 ? maxTurnBytes : FALLBACK_MAX_TURN_BYTES;
    }

    /**
     * 保守默认：只支持文本。插件未实现能力协商、协商超时或返回不可解析结果时使用，
     * 也是所有非插件通道的默认能力。
     */
    public static ChannelCapabilities textOnly() {
        return new ChannelCapabilities(true, false, false, false, false, false, false,
                0, 0, 0, 0, false, false, "single");
    }

    /** 是否具备任何媒体外发能力。 */
    public boolean supportsMedia() {
        return image || file || audio || video;
    }

    /** 是否支持该形态的附件。 */
    public boolean supports(com.zl.ai.gladosclaw.bus.OutboundAttachment.Kind kind) {
        if (kind == null) return false;
        return switch (kind) {
            case IMAGE -> image;
            case FILE -> file;
            case AUDIO -> audio;
            case VIDEO -> video;
        };
    }

    /**
     * 取「核心上限」与「插件声明上限」中更严格的一方。
     *
     * <p>插件返回的实际限制不能让核心上限失效：插件可以更保守，但不能更宽松。</p>
     */
    public ChannelCapabilities stricterOf(ChannelCapabilities pluginDeclared) {
        if (pluginDeclared == null) return this;
        return new ChannelCapabilities(
                text && pluginDeclared.text,
                image && pluginDeclared.image,
                file && pluginDeclared.file,
                audio && pluginDeclared.audio,
                video && pluginDeclared.video,
                card && pluginDeclared.card,
                markdown && pluginDeclared.markdown,
                Math.min(maxImageBytes, pluginDeclared.maxImageBytes),
                Math.min(maxFileBytes, pluginDeclared.maxFileBytes),
                Math.min(maxAttachments, pluginDeclared.maxAttachments),
                Math.min(maxTurnBytes, pluginDeclared.maxTurnBytes),
                supportsDataUrl && pluginDeclared.supportsDataUrl,
                supportsLocalFileReference && pluginDeclared.supportsLocalFileReference,
                pluginDeclared.replyMode);
    }

    /**
     * 解析插件 {@code channel.capabilities} 的返回体。字段缺失按保守值处理：
     * 只有插件显式声明 {@code true} 才认为该形态可用。
     */
    @SuppressWarnings("unchecked")
    public static ChannelCapabilities fromBridgeResult(Map<String, Object> result) {
        if (result == null || result.isEmpty()) return textOnly();
        // 插件可能把能力放在嵌套的 capabilities 节点下，两种形态都接受
        Object nested = result.get("capabilities");
        Map<String, Object> source = nested instanceof Map<?, ?> map
                ? toStringKeyedMap((Map<Object, Object>) map) : result;
        boolean text = bool(source, "text", true);
        return new ChannelCapabilities(
                text,
                bool(source, "image", false),
                bool(source, "file", false),
                bool(source, "audio", false),
                bool(source, "video", false),
                bool(source, "card", false),
                bool(source, "markdown", false),
                longValue(source, "maxImageBytes"),
                longValue(source, "maxFileBytes"),
                intValue(source, "maxAttachments"),
                longValue(source, "maxTurnBytes"),
                bool(source, "supportsDataUrl", false),
                bool(source, "supportsLocalFileReference", false),
                string(source, "replyMode"));
    }

    /** 供 Web 控制台展示的能力状态（文本/图片/文件）。 */
    public Map<String, Object> describe() {
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("text", text);
        view.put("image", image);
        view.put("file", file);
        view.put("audio", audio);
        view.put("video", video);
        view.put("maxImageBytes", maxImageBytes);
        view.put("maxFileBytes", maxFileBytes);
        view.put("maxAttachments", maxAttachments);
        view.put("supportsDataUrl", supportsDataUrl);
        view.put("supportsLocalFileReference", supportsLocalFileReference);
        view.put("replyMode", replyMode);
        return view;
    }

    private static Map<String, Object> toStringKeyedMap(Map<Object, Object> raw) {
        Map<String, Object> result = new LinkedHashMap<>();
        raw.forEach((key, value) -> result.put(String.valueOf(key), value));
        return result;
    }

    private static boolean bool(Map<String, Object> source, String key, boolean fallback) {
        Object value = source.get(key);
        return value instanceof Boolean b ? b : fallback;
    }

    private static long longValue(Map<String, Object> source, String key) {
        Object value = source.get(key);
        if (value instanceof Number number) return number.longValue();
        try {
            return value == null ? 0L : Long.parseLong(String.valueOf(value).trim());
        } catch (NumberFormatException e) {
            return 0L;
        }
    }

    private static int intValue(Map<String, Object> source, String key) {
        long value = longValue(source, key);
        return value <= 0 ? 0 : (int) Math.min(Integer.MAX_VALUE, value);
    }

    private static String string(Map<String, Object> source, String key) {
        Object value = source.get(key);
        return value == null ? "" : String.valueOf(value);
    }
}
