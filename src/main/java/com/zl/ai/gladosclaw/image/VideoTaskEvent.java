package com.zl.ai.gladosclaw.image;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.zl.ai.gladosclaw.web.WebUtils;

/**
 * 统一结构化视频任务事件（需求 VGI-07）。
 *
 * <p>与生图的 {@link ImageTaskEvent} 同构：视频链路不得用普通文本承载进度、
 * 完成文案或视频结果，供应商返回的一切内容都在服务端解析成这里定义的结构化事件，
 * 通过任务事件流（SSE）发给前端：</p>
 *
 * <ul>
 *   <li>{@code VIDEO_TASK_CREATED}：占位卡创建依据，必须在上游请求发出前发送；</li>
 *   <li>{@code VIDEO_PHASE}：阶段推进；{@code progress} 只有在
 *       {@code progressSource=STRUCTURED_PROVIDER} 时才允许为数值；</li>
 *   <li>{@code VIDEO_RESULT}：只携带工作空间相对引用，视频必须已落盘并校验；</li>
 *   <li>{@code VIDEO_FAILURE} / {@code VIDEO_CANCELLED}：终态事件。</li>
 * </ul>
 *
 * <p>实现为不可变 JSON 载荷：错误消息在构造方（任务服务）已经过筛选，
 * 不含 API Key、签名 URL 或视频字节。</p>
 */
public final class VideoTaskEvent {

    public static final String TASK_CREATED = "VIDEO_TASK_CREATED";
    public static final String PHASE = "VIDEO_PHASE";
    public static final String RESULT = "VIDEO_RESULT";
    public static final String FAILURE = "VIDEO_FAILURE";
    public static final String CANCELLED = "VIDEO_CANCELLED";

    /** 阶段进度来源：结构化供应商进度 / 本地阶段 / 不定进度。 */
    public static final String SOURCE_STRUCTURED = "STRUCTURED_PROVIDER";
    public static final String SOURCE_LOCAL = "LOCAL_PHASE";
    public static final String SOURCE_INDETERMINATE = "INDETERMINATE";

    private final ObjectNode json;

    private VideoTaskEvent(ObjectNode json) {
        this.json = json;
    }

    public String type() {
        return json.path("type").asText();
    }

    public String taskId() {
        return json.path("taskId").asText("");
    }

    public ObjectNode toJson() {
        return json.deepCopy();
    }

    /** 单行序列化（SSE data 载荷），保证不含真实换行符。 */
    public String serialize() {
        return json.toString();
    }

    static VideoTaskEvent taskCreated(String taskId, String operation, String model,
                                      Integer duration, String resolution, String ratio,
                                      boolean hasReference, long createdAt) {
        ObjectNode json = WebUtils.MAPPER.createObjectNode();
        json.put("type", TASK_CREATED);
        json.put("taskId", taskId);
        json.put("operation", operation);
        if (model != null && !model.isBlank()) json.put("model", model);
        if (duration != null) json.put("duration", duration);
        if (resolution != null && !resolution.isBlank()) json.put("resolution", resolution);
        if (ratio != null && !ratio.isBlank()) json.put("ratio", ratio);
        json.put("hasReference", hasReference);
        json.put("createdAt", createdAt);
        return new VideoTaskEvent(json);
    }

    static VideoTaskEvent phase(String taskId, String phase, String label,
                                Integer progress, String progressSource) {
        ObjectNode json = WebUtils.MAPPER.createObjectNode();
        json.put("type", PHASE);
        json.put("taskId", taskId);
        json.put("phase", phase);
        if (label != null && !label.isBlank()) json.put("label", label);
        if (progress != null) json.put("progress", progress);
        json.put("progressSource", progressSource == null ? SOURCE_INDETERMINATE : progressSource);
        return new VideoTaskEvent(json);
    }

    static VideoTaskEvent result(String taskId, String videoReference, String mimeType,
                                 long sizeBytes, Integer durationSeconds, Integer fps,
                                 String model, Double cost) {
        ObjectNode json = WebUtils.MAPPER.createObjectNode();
        json.put("type", RESULT);
        json.put("taskId", taskId);
        json.put("videoReference", videoReference);
        if (mimeType != null) json.put("mimeType", mimeType);
        json.put("sizeBytes", sizeBytes);
        if (durationSeconds != null) json.put("durationSeconds", durationSeconds);
        if (fps != null) json.put("fps", fps);
        if (model != null && !model.isBlank()) json.put("model", model);
        if (cost != null && cost > 0) json.put("cost", cost);
        return new VideoTaskEvent(json);
    }

    static VideoTaskEvent failure(String taskId, String phase, String code,
                                  boolean retryable, String message) {
        ObjectNode json = WebUtils.MAPPER.createObjectNode();
        json.put("type", FAILURE);
        json.put("taskId", taskId);
        if (phase != null) json.put("phase", phase);
        json.put("code", code);
        json.put("retryable", retryable);
        if (message != null && !message.isBlank()) json.put("message", message);
        return new VideoTaskEvent(json);
    }

    static VideoTaskEvent cancelled(String taskId, String phase) {
        ObjectNode json = WebUtils.MAPPER.createObjectNode();
        json.put("type", CANCELLED);
        json.put("taskId", taskId);
        if (phase != null) json.put("phase", phase);
        return new VideoTaskEvent(json);
    }
}
