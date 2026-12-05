package com.zl.ai.gladosclaw.image;

import com.zl.ai.gladosclaw.runtime.CancellationToken;
import com.zl.ai.gladosclaw.tools.GeneratedImageStore;
import com.zl.ai.gladosclaw.web.WebUtils;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

/**
 * 统一服务端生图任务对象（需求 §4.1）。
 *
 * <p>字段约束：不保存 API Key、完整 Base64、未校验的第三方 URL、主模型隐式上下文；
 * 参考图/遮罩的原始字节只存在于内存中的执行请求（{@link #request}），不进入事件与任务日志。
 * 参考图<b>落盘后的受控相对引用</b>（uploads/reference-images/…，MCH-03）会进入 API 投影，
 * 供前端刷新恢复任务卡时重建参考图缩略图。</p>
 */
public final class ImageTaskRecord {

    private final String taskId;
    private final String sessionKey;
    private final String actor;
    private final String operation;
    private final String executionMode;
    private final String mode;
    private final String prompt;
    private final String finalPrompt;
    private final boolean promptOptimized;
    private final boolean hasReferenceImage;
    private final int referenceCount;
    private final boolean hasMask;
    private final int imageCount;
    private final long createdAt;

    /** 执行请求（含参考图/遮罩字节）：仅在内存中存在，绝不序列化。 */
    private final com.zl.ai.gladosclaw.image.DirectImageModeService.Request request;

    private final CancellationToken token = new CancellationToken();

    private com.zl.ai.gladosclaw.providers.media.MediaTaskSnapshot mediaTaskSnapshot;
    public synchronized com.zl.ai.gladosclaw.providers.media.MediaTaskSnapshot mediaTaskSnapshot() { return mediaTaskSnapshot; }
    synchronized void setMediaTaskSnapshot(com.zl.ai.gladosclaw.providers.media.MediaTaskSnapshot value) { mediaTaskSnapshot = value; }
    private String model;
    private ImageTaskPhase phase = ImageTaskPhase.CREATED;
    private String phaseLabel;
    private Integer progress;
    private String progressSource = ImageTaskEvent.SOURCE_INDETERMINATE;
    private String errorCode;
    private String errorMessage;
    private boolean retryable;
    private long updatedAt;
    /** 单张预估成本（元，IGF-08）；null 表示未配置成本，恢复时同样不展示。 */
    private Double perImageCost;

    /** 冻结的执行计划（需求 §4.1）；未选到模型时为 null。 */
    private com.zl.ai.gladosclaw.image.plan.ExecutionPlan plan;
    /** 已记录的授权凭据（需求 §8.4）；未授权时为 null。 */
    private com.zl.ai.gladosclaw.image.plan.PlanAuthorization authorization;
    /** 费用三态报价（未知 ≠ 0）；永不为 null，未选到模型时为「未计算」。 */
    private com.zl.ai.gladosclaw.providers.CostQuote costQuote =
            com.zl.ai.gladosclaw.providers.CostQuote.unknown("未计算");
    /** 恢复出来的历史错误码别名（如 PROVIDER_INCOMPLETE），仅供旧前端/旧日志对照。 */
    private String legacyErrorCode;
    /** 执行是否已经交给工作线程：放在记录锁下，双击「确认」不会重复提交。 */
    private boolean executionClaimed;

    private final List<GeneratedImageStore.StoredImage> results = new ArrayList<>();
    private final List<ImageTaskEvent> events = new ArrayList<>();
    private final List<Consumer<ImageTaskEvent>> subscribers = new ArrayList<>();

    /** 执行前落盘的用户参考图受控引用（MCH-03）；仅相对路径，绝无 base64 字节。 */
    private List<String> referenceImages = List.of();

    ImageTaskRecord(String taskId, String sessionKey, String actor, String operation,
                    String executionMode, String mode, String prompt, String finalPrompt,
                    boolean promptOptimized, boolean hasReferenceImage, int referenceCount,
                    boolean hasMask, int imageCount, String model,
                    DirectImageModeService.Request request) {
        this.taskId = taskId;
        this.sessionKey = sessionKey;
        this.actor = actor;
        this.operation = operation;
        this.executionMode = executionMode;
        this.mode = mode;
        this.prompt = prompt;
        this.finalPrompt = finalPrompt;
        this.promptOptimized = promptOptimized;
        this.hasReferenceImage = hasReferenceImage;
        this.referenceCount = referenceCount;
        this.hasMask = hasMask;
        this.imageCount = imageCount;
        this.model = model;
        this.request = request;
        this.createdAt = System.currentTimeMillis();
        this.updatedAt = this.createdAt;
    }

    public String taskId() { return taskId; }
    public String sessionKey() { return sessionKey; }
    public String actor() { return actor; }
    public String operation() { return operation; }
    public String executionMode() { return executionMode; }
    public String mode() { return mode; }
    public int imageCount() { return imageCount; }
    public long createdAt() { return createdAt; }
    public synchronized long updatedAt() { return updatedAt; }
    public CancellationToken token() { return token; }
    DirectImageModeService.Request request() { return request; }

    public synchronized ImageTaskPhase phase() { return phase; }
    public synchronized String phaseLabel() { return phaseLabel; }
    public synchronized Integer progress() { return progress; }
    public synchronized String progressSource() { return progressSource; }
    public synchronized String errorCode() { return errorCode; }
    public synchronized String errorMessage() { return errorMessage; }
    public synchronized boolean retryable() { return retryable; }
    public synchronized String model() { return model; }
    synchronized boolean beginRecovery() {
        if (!isTerminal() || phase == ImageTaskPhase.SUCCEEDED || phase == ImageTaskPhase.CANCELLED
                || mediaTaskSnapshot == null || mediaTaskSnapshot.getTask() == null || !mediaTaskSnapshot.getTask().hasNonNull("id")) return false;
        phase = ImageTaskPhase.QUEUED; phaseLabel = "正在查询原任务结果"; errorCode = null; errorMessage = null; progress = null;
        return true;
    }
    public synchronized boolean isTerminal() { return phase.isTerminal(); }
    public synchronized boolean promptOptimized() { return promptOptimized; }
    public synchronized String finalPrompt() { return finalPrompt; }
    public synchronized List<GeneratedImageStore.StoredImage> results() { return List.copyOf(results); }
    public synchronized List<String> referenceImages() { return List.copyOf(referenceImages); }
    public synchronized com.zl.ai.gladosclaw.image.plan.ExecutionPlan plan() { return plan; }
    public synchronized com.zl.ai.gladosclaw.image.plan.PlanAuthorization authorization() { return authorization; }
    public synchronized com.zl.ai.gladosclaw.providers.CostQuote costQuote() { return costQuote; }
    public synchronized String legacyErrorCode() { return legacyErrorCode; }
    public synchronized String planHash() { return plan == null ? null : plan.planHash(); }
    public synchronized String planDescription() { return plan == null ? null : plan.describe(); }

    synchronized void setModel(String model) { this.model = model; }

    /** 挂上冻结的执行计划与费用报价（创建时一次写入，之后不再变）。 */
    synchronized void attachPlan(com.zl.ai.gladosclaw.image.plan.ExecutionPlan plan,
                                 com.zl.ai.gladosclaw.providers.CostQuote costQuote) {
        this.plan = plan;
        this.costQuote = costQuote == null
                ? com.zl.ai.gladosclaw.providers.CostQuote.unknown("未计算") : costQuote;
    }

    /** 记录授权凭据；未授权时传 null（如等待确认的任务）。 */
    synchronized void attachAuthorization(
            com.zl.ai.gladosclaw.image.plan.ExecutionPlan plan,
            com.zl.ai.gladosclaw.image.plan.PlanAuthorization authorization) {
        if (plan != null) this.plan = plan;
        this.authorization = authorization;
    }

    /**
     * 认领执行权：只有第一次返回 true。
     *
     * <p>「创建即执行」与「等待确认后再执行」两条路径共用本方法，保证一个任务
     * 只会被投递一次（用户重复点确认不会重复提交上游请求）。</p>
     */
    synchronized boolean claimExecution() {
        if (executionClaimed) return false;
        executionClaimed = true;
        return true;
    }

    /** 记录执行前已落盘的参考图引用（MCH-03）；只收一次，重复调用以首次为准。 */
    synchronized void attachReferenceImages(List<String> references) {
        if (this.referenceImages.isEmpty() && references != null && !references.isEmpty()) {
            this.referenceImages = List.copyOf(references);
        }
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
        this.progressSource = progressSource == null ? ImageTaskEvent.SOURCE_INDETERMINATE : progressSource;
        this.phaseLabel = label != null ? label : this.phaseLabel;
        this.updatedAt = System.currentTimeMillis();
    }

    synchronized void markFailed(String code, String message, boolean retryable) {
        if (this.phase.isTerminal()) return;
        this.phase = ImageTaskPhase.FAILED;
        this.errorCode = code;
        this.errorMessage = message;
        this.retryable = retryable;
        this.updatedAt = System.currentTimeMillis();
    }

    /**
     * 结果不可判定（需求 §4.2）：任务已提交但拿不到确定结果。
     *
     * <p>与 {@link #markFailed} 分开记：{@code retryable=false} 是硬约束——
     * 上游可能已经出图并计费，自动/一键重试会重复计费，必须走显式确认。</p>
     */
    synchronized void markUnknown(String code, String message) {
        if (this.phase.isTerminal()) return;
        this.phase = ImageTaskPhase.UNKNOWN;
        this.errorCode = code;
        this.errorMessage = message;
        this.retryable = false;
        this.updatedAt = System.currentTimeMillis();
    }

    /** 标记旧错误码别名（仅重启恢复路径使用；与 {@link #markUnknown} 搭配）。 */
    synchronized void setLegacyErrorCode(String legacyErrorCode) {
        this.legacyErrorCode = legacyErrorCode;
    }

    synchronized void markCancelled() {
        if (this.phase.isTerminal()) return;
        this.phase = ImageTaskPhase.CANCELLED;
        this.updatedAt = System.currentTimeMillis();
    }

    synchronized void addResult(GeneratedImageStore.StoredImage image) {
        this.results.add(image);
        this.updatedAt = System.currentTimeMillis();
    }

    // ===== 事件日志与订阅（统一在记录锁下维护，保证订阅/回放/直播不丢不重） =====

    /** 订阅并回放既有事件快照（刷新恢复走这里）。 */
    public synchronized List<ImageTaskEvent> subscribe(Consumer<ImageTaskEvent> subscriber) {
        subscribers.add(subscriber);
        return List.copyOf(events);
    }

    public synchronized void unsubscribe(Consumer<ImageTaskEvent> subscriber) {
        subscribers.remove(subscriber);
    }

    synchronized boolean hasSubscribers() { return !subscribers.isEmpty(); }

    /** 记录并广播事件；日志有上限，终态后仍保留供迟到订阅者回放。 */
    synchronized void record(ImageTaskEvent event) {
        if (events.size() < 256) events.add(event);
        for (Consumer<ImageTaskEvent> subscriber : subscribers) {
            try {
                subscriber.accept(event);
            } catch (RuntimeException ignored) {
                // 单个订阅者写失败（客户端断开）不影响其他订阅者与任务推进
            }
        }
    }

    /** 面向前端/查询的脱敏投影：不含参考图字节、供应商 URL 与凭据（需求 §8.2）。 */
    /** 记录单张预估成本（IGF-08）；同一批图成本一致，恢复时逐张回填。 */
    public synchronized void setPerImageCost(Double perImageCost) {
        this.perImageCost = perImageCost;
    }

    public synchronized com.fasterxml.jackson.databind.node.ObjectNode toApiJson() {
        com.fasterxml.jackson.databind.node.ObjectNode json = WebUtils.MAPPER.createObjectNode();
        json.put("taskId", taskId);
        json.put("recoverable", mediaTaskSnapshot != null && mediaTaskSnapshot.getTask() != null && mediaTaskSnapshot.getTask().hasNonNull("id") && phase != ImageTaskPhase.SUCCEEDED && phase != ImageTaskPhase.CANCELLED);
        json.put("sessionKey", sessionKey);
        json.put("operation", operation);
        json.put("executionMode", executionMode);
        json.put("mode", mode);
        if (model != null) json.put("model", model);
        json.put("status", phase.status());
        json.put("phase", phase.name());
        if (phaseLabel != null) json.put("phaseLabel", phaseLabel);
        if (progress != null) json.put("progress", progress);
        json.put("progressSource", progressSource);
        json.put("hasReferenceImage", hasReferenceImage);
        if (hasReferenceImage) json.put("referenceCount", referenceCount);
        if (!referenceImages.isEmpty()) {
            var refs = json.putArray("referenceImages");
            referenceImages.forEach(refs::add);
        }
        json.put("hasMask", hasMask);
        json.put("imageCount", imageCount);
        if (finalPrompt != null) json.put("prompt", finalPrompt);
        json.put("createdAt", createdAt);
        json.put("updatedAt", updatedAt);
        if (phase == ImageTaskPhase.SUCCEEDED) {
            var images = json.putArray("images");
            for (GeneratedImageStore.StoredImage image : results) {
                var item = images.addObject();
                item.put("reference", image.reference());
                item.put("mimeType", image.mimeType());
                item.put("sizeBytes", image.sizeBytes());
                if (perImageCost != null && perImageCost > 0) {
                    item.put("cost", perImageCost);
                }
            }
        }
        if (phase == ImageTaskPhase.FAILED || phase == ImageTaskPhase.UNKNOWN) {
            json.put("code", errorCode);
            json.put("retryable", retryable);
            if (errorMessage != null) json.put("message", errorMessage);
            if (legacyErrorCode != null) json.put("legacyCode", legacyErrorCode);
        }
        // 费用三态（需求 §8.4）：未知时 amount 必须是 null 而不是 0——前端据此显示
        // 「费用未知」并要求显式确认，绝不允许退化成「¥0，免费」
        var cost = json.putObject("cost");
        cost.put("kind", costQuote.kind().name());
        if (costQuote.amount() == null) cost.putNull("amount"); else cost.put("amount", costQuote.amount());
        cost.put("currency", costQuote.currency());
        cost.put("display", costQuote.display());
        if (costQuote.basis() != null) cost.put("basis", costQuote.basis());
        if (costQuote.note() != null) cost.put("note", costQuote.note());
        if (plan != null) {
            json.put("planHash", plan.planHash());
            json.put("plan", plan.describe());
        }
        if (authorization != null && authorization.authorizationId() != null) {
            json.put("authorizationId", authorization.authorizationId());
            json.put("authorizedBy", authorization.source().name());
        }
        return json;
    }
}
