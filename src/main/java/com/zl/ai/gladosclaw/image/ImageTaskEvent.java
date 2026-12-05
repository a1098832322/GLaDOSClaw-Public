package com.zl.ai.gladosclaw.image;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.zl.ai.gladosclaw.web.WebUtils;

/**
 * 统一结构化生图事件（需求 §5）。
 *
 * <p>生图链路不得用普通文本承载进度、完成文案或图片结果；供应商返回的一切内容
 * 都要在服务端被解析成这里定义的结构化事件，通过任务事件流（SSE）发给前端：</p>
 *
 * <ul>
 *   <li>{@code IMAGE_TASK_CREATED}：占位卡创建依据，必须在上游请求发出前发送（§5.2）；</li>
 *   <li>{@code IMAGE_PHASE}：阶段推进；{@code progress} 只有在
 *       {@code progressSource=STRUCTURED_PROVIDER} 时才允许为数值（§5.3）；</li>
 *   <li>{@code IMAGE_RESULT}：只携带工作区相对引用，图片必须已落盘并校验（§5.4）；</li>
 *   <li>{@code IMAGE_FAILURE} / {@code IMAGE_CANCELLED}：终态事件（§5.5）。</li>
 * </ul>
 *
 * <p>实现为不可变 JSON 载荷：序列化前后都不会引入供应商原始文本之外的字段，
 * 错误消息在构造方（任务服务）已经过筛选，不含 API Key、签名 URL 或 Base64。</p>
 */
public final class ImageTaskEvent {

    public static final String TASK_CREATED = "IMAGE_TASK_CREATED";
    public static final String PHASE = "IMAGE_PHASE";
    public static final String RESULT = "IMAGE_RESULT";
    public static final String FAILURE = "IMAGE_FAILURE";
    public static final String CANCELLED = "IMAGE_CANCELLED";
    /**
     * 结果不可判定（需求 §4.2）：与 {@code IMAGE_FAILURE} 分开成一种事件，
     * 因为「失败」会让用户直接重试，而「未知」重试会重复计费，必须先确认。
     */
    public static final String UNKNOWN = "IMAGE_UNKNOWN";

    /** 阶段进度来源（需求 §5.3）：结构化供应商进度 / 本地阶段 / 不定进度。 */
    public static final String SOURCE_STRUCTURED = "STRUCTURED_PROVIDER";
    public static final String SOURCE_LOCAL = "LOCAL_PHASE";
    public static final String SOURCE_INDETERMINATE = "INDETERMINATE";

    private final ObjectNode json;

    private ImageTaskEvent(com.fasterxml.jackson.databind.node.ObjectNode json) {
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

    static ImageTaskEvent taskCreated(String taskId, String operation, String executionMode,
                                      String model, int imageCount,
                                      boolean hasReferenceImage, int referenceCount, boolean hasMask,
                                      long createdAt) {
        ObjectNode json = WebUtils.MAPPER.createObjectNode();
        json.put("type", TASK_CREATED);
        json.put("taskId", taskId);
        json.put("operation", operation);
        json.put("executionMode", executionMode);
        if (model != null && !model.isBlank()) json.put("model", model);
        json.put("count", imageCount);
        json.put("hasReferenceImage", hasReferenceImage);
        if (hasReferenceImage) json.put("referenceCount", referenceCount);
        json.put("hasMask", hasMask);
        json.put("createdAt", createdAt);
        return new ImageTaskEvent(json);
    }

    static ImageTaskEvent phase(String taskId, String phase, String label,
                                Integer progress, String progressSource) {
        ObjectNode json = WebUtils.MAPPER.createObjectNode();
        json.put("type", PHASE);
        json.put("taskId", taskId);
        json.put("phase", phase);
        if (label != null && !label.isBlank()) json.put("label", label);
        if (progress != null) json.put("progress", progress);
        json.put("progressSource", progressSource == null ? SOURCE_INDETERMINATE : progressSource);
        return new ImageTaskEvent(json);
    }

    static ImageTaskEvent result(String taskId, int index, int count, String imageReference,
                                 String mimeType, long sizeBytes, Integer width, Integer height,
                                 String model, Double cost) {
        ObjectNode json = WebUtils.MAPPER.createObjectNode();
        json.put("type", RESULT);
        json.put("taskId", taskId);
        json.put("imageReference", imageReference);
        if (mimeType != null) json.put("mimeType", mimeType);
        json.put("sizeBytes", sizeBytes);
        if (width != null) json.put("width", width);
        if (height != null) json.put("height", height);
        if (model != null && !model.isBlank()) json.put("model", model);
        if (cost != null && cost > 0) json.put("cost", cost);
        json.put("index", index);
        json.put("count", count);
        return new ImageTaskEvent(json);
    }

    static ImageTaskEvent failure(String taskId, String phase, String code,
                                  boolean retryable, String message) {
        ObjectNode json = WebUtils.MAPPER.createObjectNode();
        json.put("type", FAILURE);
        json.put("taskId", taskId);
        if (phase != null) json.put("phase", phase);
        json.put("code", code);
        json.put("retryable", retryable);
        if (message != null && !message.isBlank()) json.put("message", message);
        return new ImageTaskEvent(json);
    }

    static ImageTaskEvent cancelled(String taskId, String phase) {
        ObjectNode json = WebUtils.MAPPER.createObjectNode();
        json.put("type", CANCELLED);
        json.put("taskId", taskId);
        if (phase != null) json.put("phase", phase);
        return new ImageTaskEvent(json);
    }

    /**
     * 结果未知事件：{@code retryable} 恒为 false（重试必须显式确认），
     * 并携带计划指纹与费用文案供前端展示确认内容。
     */
    static ImageTaskEvent unknown(String taskId, String phase, String code, String message,
                                  String planHash, String costDisplay) {
        ObjectNode json = WebUtils.MAPPER.createObjectNode();
        json.put("type", UNKNOWN);
        json.put("taskId", taskId);
        if (phase != null) json.put("phase", phase);
        json.put("code", code);
        json.put("retryable", false);
        if (message != null && !message.isBlank()) json.put("message", message);
        if (planHash != null) json.put("planHash", planHash);
        if (costDisplay != null) json.put("cost", costDisplay);
        return new ImageTaskEvent(json);
    }
}
