package com.zl.ai.gladosclaw.image;

import com.zl.ai.gladosclaw.providers.VideoGenerationRequest;
import com.zl.ai.gladosclaw.runtime.CancellationToken;
import com.zl.ai.gladosclaw.tools.GeneratedVideoStore;
import com.zl.ai.gladosclaw.web.WebUtils;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

/**
 * 统一服务端视频任务对象（需求 VGI-06）。
 *
 * <p>与 {@link ImageTaskRecord} 同构：字段约束相同——不保存 API Key、完整 Base64、
 * 未校验的第三方 URL；视频/首帧参考的原始字节只存在于内存中的执行请求
 * （{@link #request}），不进入事件与任务日志。视频产物<b>落盘后的受控相对引用</b>
 * （uploads/generated-videos/…）会进入 API 投影，供前端刷新恢复任务卡时重建播放器。</p>
 *
 * <p>视频单次只生成一段（{@code MAX_N=1}），因此结果用单个 {@link StoredVideo}
 * 承载，而非图片的列表。</p>
 */
public final class VideoTaskRecord {

    private final String taskId;
    private final String sessionKey;
    private final String actor;
    private final String operation;
    private final String prompt;
    private final Integer duration;
    private final String resolution;
    private final String ratio;
    private final boolean hasReference;
    private final long createdAt;

    /** 执行请求（含首帧/源视频字节）：仅在内存中存在，绝不序列化。 */
    private final VideoGenerationRequest request;

    private final CancellationToken token = new CancellationToken();

    private com.zl.ai.gladosclaw.providers.media.MediaTaskSnapshot mediaTaskSnapshot;
    public synchronized com.zl.ai.gladosclaw.providers.media.MediaTaskSnapshot mediaTaskSnapshot() { return mediaTaskSnapshot; }
    synchronized void setMediaTaskSnapshot(com.zl.ai.gladosclaw.providers.media.MediaTaskSnapshot value) { mediaTaskSnapshot = value; }
    private String model;
    private ImageTaskPhase phase = ImageTaskPhase.CREATED;
    private String phaseLabel;
    private Integer progress;
    private String progressSource = VideoTaskEvent.SOURCE_INDETERMINATE;
    private String errorCode;
    private String errorMessage;
    private boolean retryable;
    private String providerTaskId;
    private String providerRequestId;
    private String providerModel;
    private long providerSubmittedAt;
    private String providerTaskStatus;
    private String providerResultHost;
    private String providerResultFingerprint;
    private Long providerResultExpiresAt;
    private String downloadStatus = "NOT_STARTED";
    private int downloadAttempts;
    private final List<String> referenceImages = new ArrayList<>();
    private long updatedAt;
    /** 预估总成本（元，VGI-08）；null 表示未配置成本。 */
    private Double cost;
    /** 视频实际时长（秒），未知时 null。 */
    private Integer durationSeconds;
    /** 视频帧率，未知时 null。 */
    private Integer fps;

    /** 成功落盘的视频结果（单段）。 */
    private GeneratedVideoStore.StoredVideo video;

    private final List<VideoTaskEvent> events = new ArrayList<>();
    private final List<Consumer<VideoTaskEvent>> subscribers = new ArrayList<>();

    VideoTaskRecord(String taskId, String sessionKey, String actor, String operation,
                    String prompt, Integer duration, String resolution, String ratio,
                    boolean hasReference, String model, VideoGenerationRequest request) {
        this.taskId = taskId;
        this.sessionKey = sessionKey;
        this.actor = actor;
        this.operation = operation;
        this.prompt = prompt;
        this.duration = duration;
        this.resolution = resolution;
        this.ratio = ratio;
        this.hasReference = hasReference;
        this.model = model;
        this.request = request;
        this.createdAt = System.currentTimeMillis();
        this.updatedAt = this.createdAt;
    }

    public String taskId() { return taskId; }
    public String sessionKey() { return sessionKey; }
    public String actor() { return actor; }
    public String operation() { return operation; }
    public String prompt() { return prompt; }
    public Integer duration() { return duration; }
    public String resolution() { return resolution; }
    public String ratio() { return ratio; }
    public boolean hasReference() { return hasReference; }
    public long createdAt() { return createdAt; }
    public synchronized long updatedAt() { return updatedAt; }
    public CancellationToken token() { return token; }
    VideoGenerationRequest request() { return request; }

    public synchronized ImageTaskPhase phase() { return phase; }
    public synchronized String phaseLabel() { return phaseLabel; }
    public synchronized Integer progress() { return progress; }
    public synchronized String progressSource() { return progressSource; }
    public synchronized String errorCode() { return errorCode; }
    public synchronized String errorMessage() { return errorMessage; }
    public synchronized boolean retryable() { return retryable; }
    public synchronized String model() { return model; }
    public synchronized String providerTaskId() { return providerTaskId; }
    synchronized String providerRequestId() { return providerRequestId; }
    synchronized String providerModel() { return providerModel; }
    synchronized long providerSubmittedAt() { return providerSubmittedAt; }
    synchronized String providerTaskStatus() { return providerTaskStatus; }
    synchronized String providerResultHost() { return providerResultHost; }
    synchronized String providerResultFingerprint() { return providerResultFingerprint; }
    synchronized Long providerResultExpiresAt() { return providerResultExpiresAt; }
    synchronized String downloadStatus() { return downloadStatus; }
    synchronized int downloadAttempts() { return downloadAttempts; }
    public synchronized List<String> referenceImages() { return List.copyOf(referenceImages); }
    public synchronized boolean isTerminal() { return phase.isTerminal(); }
    public synchronized Double cost() { return cost; }
    public synchronized Integer durationSeconds() { return durationSeconds; }
    public synchronized Integer fps() { return fps; }
    public synchronized GeneratedVideoStore.StoredVideo video() { return video; }

    synchronized void setModel(String model) { this.model = model; }

    synchronized void setProviderSubmission(String taskId, String requestId, String model, long submittedAt) {
        this.providerTaskId = taskId;
        this.providerRequestId = requestId;
        this.providerModel = model;
        this.providerSubmittedAt = submittedAt;
        this.providerTaskStatus = "PENDING";
        this.updatedAt = System.currentTimeMillis();
    }

    synchronized void setReferenceImages(List<String> references) {
        referenceImages.clear();
        if (references != null) {
            references.stream().filter(ref -> ref != null && !ref.isBlank()).forEach(referenceImages::add);
        }
        this.updatedAt = System.currentTimeMillis();
    }

    synchronized void setProviderTaskStatus(String status) {
        if (status != null && !status.isBlank()) this.providerTaskStatus = status;
        this.updatedAt = System.currentTimeMillis();
    }

    synchronized void setDownloadStatus(String status) {
        if (status != null && !status.isBlank()) this.downloadStatus = status;
        this.updatedAt = System.currentTimeMillis();
    }

    synchronized void setProviderResult(String host, String fingerprint, Long expiresAt) {
        if (host != null && !host.isBlank()) this.providerResultHost = host;
        if (fingerprint != null && !fingerprint.isBlank()) this.providerResultFingerprint = fingerprint;
        if (expiresAt != null && expiresAt > 0) this.providerResultExpiresAt = expiresAt;
        if ((host != null && !host.isBlank()) || (fingerprint != null && !fingerprint.isBlank())
                || (expiresAt != null && expiresAt > 0)) {
            this.providerTaskStatus = "SUCCEEDED";
        }
        this.updatedAt = System.currentTimeMillis();
    }

    synchronized void setDownloadAttempts(int attempts) {
        this.downloadAttempts = Math.max(this.downloadAttempts, Math.max(0, attempts));
        this.updatedAt = System.currentTimeMillis();
    }

    /** Reopen a provider-backed terminal record for an explicit query/download recovery. */
    synchronized boolean beginRecovery() {
        if (providerTaskId == null || providerTaskId.isBlank() || phase == ImageTaskPhase.SUCCEEDED
                || phase == ImageTaskPhase.CANCELLED) return false;
        phase = ImageTaskPhase.QUEUED;
        phaseLabel = "正在重新查询供应商任务";
        errorCode = null;
        errorMessage = null;
        retryable = false;
        downloadStatus = "NOT_STARTED";
        updatedAt = System.currentTimeMillis();
        return true;
    }

    /** 推进阶段（非法推进被忽略并返回 false），仅在阶段真实变化时返回 true。 */
    synchronized boolean advance(ImageTaskPhase target, String label) {
        ImageTaskPhase next = ImageTaskPhase.transition(this.phase, target).orElse(null);
        if (next == null) return false;
        this.phase = next;
        this.phaseLabel = label;
        this.updatedAt = System.currentTimeMillis();
        return true;
    }

    synchronized void setProgress(Integer progress, String progressSource, String label) {
        this.progress = progress;
        this.progressSource = progressSource == null
                ? VideoTaskEvent.SOURCE_INDETERMINATE : progressSource;
        this.phaseLabel = label != null ? label : this.phaseLabel;
        this.updatedAt = System.currentTimeMillis();
    }

    synchronized void markFailed(String code, String message, boolean retryable) {
        if (this.phase.isTerminal()) return;
        this.phase = ImageTaskPhase.FAILED;
        this.errorCode = code;
        this.errorMessage = message;
        this.retryable = retryable;
        if ("VIDEO_DOWNLOAD_FAILED".equals(code) || "VIDEO_FORMAT_INVALID".equals(code)
                || "VIDEO_OWNERSHIP_FAILED".equals(code)) {
            this.downloadStatus = "FAILED";
        } else if ("PROVIDER_INCOMPLETE".equals(code) || "PROVIDER_TIMEOUT".equals(code)
                || "POLL_FAILED".equals(code)) {
            if (this.providerTaskStatus == null) this.providerTaskStatus = "UNKNOWN";
        }
        this.updatedAt = System.currentTimeMillis();
    }

    synchronized void markCancelled() {
        if (this.phase.isTerminal()) return;
        this.phase = ImageTaskPhase.CANCELLED;
        this.updatedAt = System.currentTimeMillis();
    }

    synchronized void setResult(GeneratedVideoStore.StoredVideo video, Double cost,
                                Integer durationSeconds, Integer fps) {
        this.video = video;
        this.cost = cost;
        this.durationSeconds = durationSeconds;
        this.fps = fps;
        this.providerTaskStatus = "SUCCEEDED";
        this.downloadStatus = "SUCCEEDED";
        this.updatedAt = System.currentTimeMillis();
    }

    // ===== 事件日志与订阅（统一在记录锁下维护，保证订阅/回放/直播不丢不重） =====

    /** 订阅并回放既有事件快照（刷新恢复走这里）。 */
    public synchronized List<VideoTaskEvent> subscribe(Consumer<VideoTaskEvent> subscriber) {
        subscribers.add(subscriber);
        return List.copyOf(events);
    }

    public synchronized void unsubscribe(Consumer<VideoTaskEvent> subscriber) {
        subscribers.remove(subscriber);
    }

    synchronized boolean hasSubscribers() { return !subscribers.isEmpty(); }

    /** 记录并广播事件；日志有上限，终态后仍保留供迟到订阅者回放。 */
    synchronized void record(VideoTaskEvent event) {
        if (events.size() < 256) events.add(event);
        for (Consumer<VideoTaskEvent> subscriber : subscribers) {
            try {
                subscriber.accept(event);
            } catch (RuntimeException ignored) {
                // 单个订阅者写失败（客户端断开）不影响其他订阅者与任务推进
            }
        }
    }

    /** 面向前端/查询的脱敏投影：不含参考/源视频字节、供应商 URL 与凭据（VGI-06）。 */
    public synchronized com.fasterxml.jackson.databind.node.ObjectNode toApiJson() {
        com.fasterxml.jackson.databind.node.ObjectNode json = WebUtils.MAPPER.createObjectNode();
        json.put("taskId", taskId);
        json.put("localTaskId", taskId);
        if (providerModel != null) json.put("providerModel", providerModel);
        if (providerSubmittedAt > 0) json.put("providerSubmittedAt", providerSubmittedAt);
        if (providerTaskId != null) json.put("providerTaskId", providerTaskId);
        if (providerRequestId != null) json.put("providerRequestId", providerRequestId);
        if (providerTaskStatus != null) json.put("providerTaskStatus", providerTaskStatus);
        if (providerResultHost != null) json.put("providerResultHost", providerResultHost);
        if (providerResultFingerprint != null) json.put("providerResultFingerprint", providerResultFingerprint);
        if (providerResultExpiresAt != null) json.put("providerResultExpiresAt", providerResultExpiresAt);
        json.put("downloadStatus", downloadStatus);
        json.put("downloadAttempts", downloadAttempts);
        json.put("referenceImageCount", referenceImages.size());
        // A journal entry recovered without an executable request is retained for audit, but
        // must not be advertised as an actionable retry. Download failures with a provider ID
        // remain recoverable through the provider query path.
        json.put("recoverable", providerTaskId != null && phase != ImageTaskPhase.SUCCEEDED
                && !(phase == ImageTaskPhase.FAILED && "PROVIDER_INCOMPLETE".equals(errorCode)));
        json.put("sessionKey", sessionKey);
        json.put("operation", operation);
        if (model != null) json.put("model", model);
        json.put("status", phase.status());
        json.put("phase", phase.name());
        if (phaseLabel != null) json.put("phaseLabel", phaseLabel);
        if (progress != null) json.put("progress", progress);
        json.put("progressSource", progressSource);
        if (duration != null) json.put("duration", duration);
        if (resolution != null) json.put("resolution", resolution);
        if (ratio != null) json.put("ratio", ratio);
        json.put("hasReference", hasReference);
        if (!referenceImages.isEmpty()) {
            json.set("referenceImages", WebUtils.MAPPER.valueToTree(referenceImages));
        }
        if (prompt != null) json.put("prompt", prompt);
        json.put("createdAt", createdAt);
        json.put("updatedAt", updatedAt);
        if (phase == ImageTaskPhase.SUCCEEDED && video != null) {
            var item = json.putObject("video");
            item.put("reference", video.reference());
            item.put("mimeType", video.mimeType());
            item.put("sizeBytes", video.sizeBytes());
            if (durationSeconds != null) item.put("durationSeconds", durationSeconds);
            if (fps != null) item.put("fps", fps);
            if (cost != null && cost > 0) item.put("cost", cost);
        }
        if (phase == ImageTaskPhase.FAILED) {
            json.put("code", errorCode);
            json.put("errorCode", errorCode);
            json.put("retryable", retryable);
            if (errorMessage != null) json.put("message", errorMessage);
        }
        return json;
    }
}
