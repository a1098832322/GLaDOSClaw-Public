package com.zl.ai.gladosclaw.image;

import com.zl.ai.gladosclaw.logger.GladosClawLogger;
import com.zl.ai.gladosclaw.providers.ImagePhaseListener;
import com.zl.ai.gladosclaw.providers.VideoGenerationRequest;
import com.zl.ai.gladosclaw.providers.VideoGenerationService;
import com.zl.ai.gladosclaw.providers.imagetask.ImageTaskException;
import com.zl.ai.gladosclaw.providers.imagetask.ImageTaskState;
import com.zl.ai.gladosclaw.runtime.CancellationToken;
import com.zl.ai.gladosclaw.tools.GeneratedVideoStore;

import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/**
 * 统一视频任务服务（需求 VGI-06/07）：把「提交即占位、阶段结构化、结果必须落盘
 * 校验、失败可读可重试」的统一协议接到视频生成链路上。
 *
 * <p>与 {@link ImageGenerationTaskService} 同构，差异只在：视频 API 只走异步
 * （无同步分支），结果只有单段视频，成本按秒计价（失败不自动重试的语义更强）。</p>
 *
 * <p>执行复用 {@link DirectVideoModeService}（生成、落盘、归属登记、历史写入全部
 * 沿用），本服务只负责：</p>
 * <ul>
 *   <li>任务对象生命周期与状态机（先建占位再发起上游请求）；</li>
 *   <li>把异步引擎的阶段回调桥接为 {@code VIDEO_PHASE} 事件；</li>
 *   <li>异常到统一错误码的映射与人话错误消息；</li>
 *   <li>失败/取消写入历史。</li>
 * </ul>
 */
public final class VideoGenerationTaskService {

    private static final GladosClawLogger logger = GladosClawLogger.getLogger("agent.video.task");

    /** 执行 seam：生产绑定 {@link DirectVideoModeService}，测试注入桩。 */
    public interface Executor {
        /** Persist the immutable attachment snapshot before any provider request is made. */
        default List<String> prepareRequest(String sessionKey, String actor,
                                             VideoGenerationRequest request) {
            return List.of();
        }

        /** 生成一段视频并落盘 + 写 mode=video 成功历史。 */
        Outcome generate(String sessionKey, String actor, VideoGenerationRequest request,
                         CancellationToken token, ImagePhaseListener phaseListener);

        /** Compatibility overload carrying the already-persisted attachment snapshot. */
        default Outcome generate(String sessionKey, String actor, VideoGenerationRequest request,
                                 CancellationToken token, ImagePhaseListener phaseListener,
                                 List<String> referenceImages) {
            return generate(sessionKey, actor, request, token, phaseListener);
        }

        /** Query and download an already submitted provider task; must never submit again. */
        default Outcome recover(String sessionKey, String actor, String providerModel,
                                String providerTaskId, VideoGenerationRequest request,
                                CancellationToken token, ImagePhaseListener phaseListener,
                                List<String> referenceImages) {
            throw new UnsupportedOperationException("视频供应商不支持结果恢复");
        }

        /** 失败/取消写历史。 */
        void recordFailure(String sessionKey, String operation, String prompt,
                           String status, String errorCode, String message);

        /** Failure history must use the same attachment snapshot as the original task. */
        default void recordFailure(String sessionKey, String operation, String prompt,
                                   String status, String errorCode, String message,
                                   List<String> referenceImages) {
            recordFailure(sessionKey, operation, prompt, status, errorCode, message);
        }
    }

    /** 一次生成结果（视频已落盘并登记归属）。 */
    public record Outcome(String model, Double cost, GeneratedVideoStore.StoredVideo video,
                          Integer durationSeconds, Integer fps) {}

    private final Executor executor;
    private final VideoGenerationService videoService;
    private final VideoTaskRegistry registry;
    private final ThreadPoolExecutor workers;

    public VideoGenerationTaskService(Executor executor, VideoGenerationService videoService,
                                      VideoTaskRegistry registry) {
        this.executor = executor;
        this.videoService = videoService;
        this.registry = registry;
        this.workers = new ThreadPoolExecutor(2, 4, 60L, TimeUnit.SECONDS,
                new LinkedBlockingQueue<>(16),
                runnable -> {
                    Thread thread = new Thread(runnable, "video-task-worker");
                    thread.setDaemon(true);
                    return thread;
                });
        this.workers.allowCoreThreadTimeOut(true);
    }

    /**
     * 创建视频任务：立即返回任务对象（前端随即建占位卡并订阅事件流），
     * 实际生成在后台执行；创建后的一切失败都通过 {@code VIDEO_FAILURE} 事件表达。
     *
     * @throws IllegalArgumentException 请求缺失关键字段或没有可用视频模型（不建任务）
     * @throws RejectedExecutionException 服务饱和（不建任务）
     */
    public VideoTaskRecord create(String sessionKey, String actor, VideoGenerationRequest request) {
        String session = sessionKey == null ? "" : sessionKey.trim();
        if (session.isEmpty()) throw new IllegalArgumentException("sessionId 不能为空");
        if (request == null || request.getPrompt() == null || request.getPrompt().isBlank()) {
            throw new IllegalArgumentException("视频描述（prompt）不能为空");
        }
        registry.evictExpired();

        String operation = request.capability();
        VideoGenerationService.VideoExecutionPlan plan = videoService.resolvePlan(request);
        if (plan == null || plan.modelName() == null) {
            throw new IllegalArgumentException("未找到支持" + capabilityLabel(operation)
                    + "的视频模型：请在「模型管理」中添加类型为 video、能力包含 " + operation
                    + " 且配置了视频协议（video_protocol）与 video_execution 的模型");
        }

        VideoTaskRecord record = new VideoTaskRecord("vid-" + java.util.UUID.randomUUID(),
                session, actor, operation, request.getPrompt(), request.getDuration(),
                request.getResolution(), request.getRatio(),
                !request.mediaList().isEmpty(), plan.modelName(), request);
        registry.register(record);
        emitPhase(record, ImageTaskPhase.CREATED, "任务已创建", VideoTaskEvent.SOURCE_LOCAL);
        record.record(VideoTaskEvent.taskCreated(record.taskId(), operation, plan.modelName(),
                request.getDuration(), request.getResolution(), request.getRatio(),
                !request.mediaList().isEmpty(), record.createdAt()));
        try {
            workers.execute(() -> run(record));
        } catch (RejectedExecutionException e) {
            fail(record, "SUBMIT_FAILED", "视频生成服务繁忙，请稍后重试。", true, null);
        }
        return record;
    }

    /** 取消：返回实际处理结果，不伪造成功（VGI-06）。 */
    public CancelResult cancel(VideoTaskRecord record) {
        if (record.isTerminal()) {
            return new CancelResult(false, record.phase().status(), "任务已结束，无法取消");
        }
        boolean accepted = record.token().cancel();
        return new CancelResult(accepted, "CANCELLING",
                accepted ? "取消请求已发出，等待执行方确认" : "任务已在收尾，无法取消");
    }

    /** Explicitly query/download an existing provider task without generating a new one. */
    public boolean recover(VideoTaskRecord record) {
        if (record == null || !record.beginRecovery()) return false;
        try {
            // Persist the recovery transition before any provider query starts. A crash after
            // the button press must leave the task identifiable as provider-backed work.
            registry.appendSubmitted(record);
        } catch (java.io.IOException e) {
            record.markFailed("PERSISTENCE_FAILED", "视频恢复状态保存失败，请稍后重试。", false);
            registry.appendTerminal(record);
            return false;
        }
        record.record(VideoTaskEvent.phase(record.taskId(), ImageTaskPhase.QUEUED.name(),
                "正在重新查询供应商任务", null, VideoTaskEvent.SOURCE_LOCAL));
        try {
            workers.execute(() -> runRecovery(record));
        } catch (RejectedExecutionException e) {
            fail(record, "SUBMIT_FAILED", "视频恢复服务繁忙，请稍后重试。", true, null);
        }
        return true;
    }

    public record CancelResult(boolean accepted, String status, String message) {}

    private void run(VideoTaskRecord record) {
        try {
            if (record.token().isCancelled()) {
                cancelRecord(record);
                return;
            }
            emitPhase(record, ImageTaskPhase.SUBMITTING, "正在提交视频生成请求", VideoTaskEvent.SOURCE_LOCAL);
            List<String> referenceImages = executor.prepareRequest(record.sessionKey(), record.actor(), record.request());
            record.setReferenceImages(referenceImages);
            Outcome outcome = executor.generate(record.sessionKey(), record.actor(), record.request(),
                    record.token(), bridge(record), referenceImages);
            emitPhase(record, ImageTaskPhase.VALIDATING, "正在校验视频", VideoTaskEvent.SOURCE_LOCAL);
            record.setModel(outcome.model());
            record.setResult(outcome.video(), outcome.cost(), outcome.durationSeconds(), outcome.fps());
            record.record(VideoTaskEvent.result(record.taskId(), outcome.video().reference(),
                    outcome.video().mimeType(), outcome.video().sizeBytes(),
                    outcome.durationSeconds(), outcome.fps(), outcome.model(), outcome.cost()));
            record.advance(ImageTaskPhase.SUCCEEDED, "视频已生成");
            registry.appendTerminal(record);
            logger.info("Video task succeeded", Map.of(
                    "video_task_id", record.taskId(),
                    "session_key", record.sessionKey(),
                    "model", String.valueOf(outcome.model()),
                    "operation", record.operation()));
        } catch (RuntimeException e) {
            if (isCancellation(e, record.token())) {
                cancelRecord(record);
                return;
            }
            String code = errorCodeFor(e);
            fail(record, code, readableMessage(e, code), retryableFor(code) && !afterSubmission(e), e);
        } catch (Error e) {
            fail(record, "SUBMIT_FAILED", "视频生成执行发生内部错误，请重试。", true, null);
            throw e;
        }
    }

    private void runRecovery(VideoTaskRecord record) {
        try {
            VideoGenerationRequest request = new VideoGenerationRequest(record.prompt());
            request.setModelName(record.model());
            request.setDuration(record.duration());
            request.setResolution(record.resolution());
            request.setRatio(record.ratio());
            request.setRecoverySnapshot(record.mediaTaskSnapshot());
            Outcome outcome = executor.recover(record.sessionKey(), record.actor(), record.providerModel(),
                    record.providerTaskId(), request, record.token(), bridge(record), record.referenceImages());
            emitPhase(record, ImageTaskPhase.VALIDATING, "正在校验视频", VideoTaskEvent.SOURCE_LOCAL);
            record.setModel(outcome.model());
            record.setResult(outcome.video(), outcome.cost(), outcome.durationSeconds(), outcome.fps());
            record.record(VideoTaskEvent.result(record.taskId(), outcome.video().reference(),
                    outcome.video().mimeType(), outcome.video().sizeBytes(), outcome.durationSeconds(),
                    outcome.fps(), outcome.model(), outcome.cost()));
            record.advance(ImageTaskPhase.SUCCEEDED, "视频已恢复");
            registry.appendTerminal(record);
        } catch (RuntimeException e) {
            if (isCancellation(e, record.token())) {
                cancelRecord(record);
                return;
            }
            String code = errorCodeFor(e);
            fail(record, code, readableMessage(e, code), false, e);
        }
    }

    /** 异步引擎阶段回调 → VIDEO_PHASE 事件（供应商的 PENDING/RUNNING 归一为 QUEUED/IN_PROGRESS）。 */
    private ImagePhaseListener bridge(VideoTaskRecord record) {
        return new ImagePhaseListener() {
            @Override public void onMediaTaskSnapshot(com.zl.ai.gladosclaw.providers.media.MediaTaskSnapshot snapshot) throws java.io.IOException {
                record.setMediaTaskSnapshot(snapshot);
                if (snapshot.getTask() != null && snapshot.getTask().hasNonNull("id"))
                    record.setProviderSubmission(snapshot.getTask().path("id").asText(), snapshot.getRequestId(), snapshot.getModel(), System.currentTimeMillis());
                registry.appendSubmitted(record);
            }

            @Override
            public void onVideoSubmitted(String taskId, String requestId, String model) throws java.io.IOException {
                record.setProviderSubmission(taskId, requestId, model, System.currentTimeMillis());
                registry.appendSubmitted(record);
            }

            @Override
            public void onVideoResultAvailable(String host, String fingerprint, Long expiresAt)
                    throws java.io.IOException {
                record.setProviderResult(host, fingerprint, expiresAt);
                registry.appendSubmitted(record);
            }

            @Override
            public void onVideoDownloadAttempt(int attempt) throws java.io.IOException {
                record.setDownloadAttempts(attempt);
                record.setDownloadStatus("DOWNLOADING");
                registry.appendSubmitted(record);
            }

            @Override
            public void onPhase(String phase, String label) {
                handle(phase, label, null, VideoTaskEvent.SOURCE_LOCAL);
            }

            @Override
            public void onPhase(String phase, String label, Integer progress, String progressSource) {
                boolean structured = progress != null
                        && VideoTaskEvent.SOURCE_STRUCTURED.equals(progressSource);
                handle(phase, label, structured ? progress : null,
                        structured ? VideoTaskEvent.SOURCE_STRUCTURED : VideoTaskEvent.SOURCE_LOCAL);
            }

            private void handle(String phase, String label, Integer progress, String source) {
                ImageTaskPhase target = normalizePhase(phase);
                if (target == null) return;
                record.setProviderTaskStatus(providerStatus(phase));
                if ("DOWNLOADING".equalsIgnoreCase(phase)) record.setDownloadStatus("DOWNLOADING");
                if (target == ImageTaskPhase.CREATED || target == ImageTaskPhase.SUBMITTING
                        || target.isTerminal()) return;
                if (record.advance(target, label)) {
                    record.setProgress(progress, source, label);
                    record.record(VideoTaskEvent.phase(record.taskId(), target.name(), label,
                            progress, source));
                }
            }
        };
    }

    private static String providerStatus(String phase) {
        if (phase == null) return null;
        return switch (phase.toUpperCase(Locale.ROOT)) {
            case "SUBMITTED", "PENDING", "QUEUED" -> "PENDING";
            case "RUNNING", "IN_PROGRESS", "GENERATING" -> "RUNNING";
            case "SUCCEEDED", "SUCCESS" -> "SUCCEEDED";
            case "FAILED" -> "FAILED";
            case "CANCELED", "CANCELLED" -> "CANCELED";
            default -> null;
        };
    }

    /** 供应商原始阶段名归一为任务阶段：视频 API 的 PENDING/RUNNING 与生图命名不同。 */
    private static ImageTaskPhase normalizePhase(String phase) {
        if (phase == null) return null;
        String upper = phase.toUpperCase(Locale.ROOT);
        switch (upper) {
            case "PENDING":
                return ImageTaskPhase.QUEUED;
            case "RUNNING":
                return ImageTaskPhase.IN_PROGRESS;
            default:
                try {
                    return ImageTaskPhase.valueOf(upper);
                } catch (IllegalArgumentException unknown) {
                    return null;
                }
        }
    }

    private void emitPhase(VideoTaskRecord record, ImageTaskPhase phase, String label, String source) {
        if (!record.advance(phase, label)) return;
        record.setProgress(null, source, label);
        record.record(VideoTaskEvent.phase(record.taskId(), phase.name(), label, null, source));
    }

    private void cancelRecord(VideoTaskRecord record) {
        record.markCancelled();
        record.record(VideoTaskEvent.cancelled(record.taskId(), record.phase().name()));
        executor.recordFailure(record.sessionKey(), record.operation(), record.prompt(),
                "cancelled", null, "视频已取消", record.referenceImages());
        registry.appendTerminal(record);
        logger.info("Video task cancelled", Map.of(
                "video_task_id", record.taskId(),
                "session_key", record.sessionKey(),
                "phase", record.phase().name()));
    }

    private void fail(VideoTaskRecord record, String code, String message, boolean retryable,
                      Exception cause) {
        retryable = retryable && record.providerTaskId() == null && !"PERSISTENCE_FAILED".equals(code);
        record.markFailed(code, message, retryable);
        record.record(VideoTaskEvent.failure(record.taskId(), record.phase().name(), code,
                retryable, message));
        executor.recordFailure(record.sessionKey(), record.operation(), record.prompt(),
                "failed", code, message, record.referenceImages());
        registry.appendTerminal(record);
        logger.warn("Video task failed: " + code, Map.of(
                "video_task_id", record.taskId(),
                "session_key", record.sessionKey(),
                "operation", String.valueOf(record.operation()),
                "result_code", code,
                "error", message));
    }

    private static boolean isCancellation(Throwable e, CancellationToken token) {
        if (token.isCancelled()) return true;
        while (e != null) {
            if (e instanceof java.util.concurrent.CancellationException) return true;
            String message = e.getMessage();
            if (message != null && (message.contains("已被用户取消") || message.contains("已取消"))) return true;
            e = e.getCause();
        }
        return false;
    }

    private static boolean afterSubmission(Throwable error) {
        while (error != null) {
            if (error instanceof ImageTaskException task && task.afterSubmission()) return true;
            error = error.getCause();
        }
        return false;
    }

    /** 统一错误码映射（VGI-06）。{@link ImageTaskException} 的失败终态直接映射到视频命名。 */
    static String errorCodeFor(Throwable e) {
        Throwable current = e;
        while (current != null) {
            if (current instanceof ImageTaskException taskException) {
                return codeForState(taskException.state());
            }
            current = current.getCause();
        }
        String message = e.getMessage() == null ? "" : e.getMessage();
        String lower = message.toLowerCase(Locale.ROOT);
        if (lower.contains("401") || lower.contains("403") || lower.contains("unauthorized")
                || lower.contains("鉴权") || lower.contains("认证失败") || lower.contains("api key")) {
            return "AUTH_FAILED";
        }
        if (e instanceof IllegalArgumentException) return "INVALID_REQUEST";
        return "SUBMIT_FAILED";
    }

    private static String codeForState(ImageTaskState state) {
        return switch (state) {
            case SUBMIT_FAILED -> "SUBMIT_FAILED";
            case SUBMISSION_UNKNOWN -> "PROVIDER_RESULT_UNKNOWN";
            case PERSISTENCE_FAILED -> "PERSISTENCE_FAILED";
            case POLL_FAILED -> "POLL_FAILED";
            case TASK_FAILED -> "PROVIDER_INCOMPLETE";
            case TIMEOUT -> "PROVIDER_TIMEOUT";
            case DOWNLOAD_FAILED -> "VIDEO_DOWNLOAD_FAILED";
            case RESULT_INVALID -> "VIDEO_FORMAT_INVALID";
            case STORAGE_FAILED -> "VIDEO_OWNERSHIP_FAILED";
            case CANCELLED -> "SUBMIT_FAILED";
            default -> "SUBMIT_FAILED";
        };
    }

    private static boolean retryableFor(String code) {
        return !"INVALID_REQUEST".equals(code) && !"AUTH_FAILED".equals(code)
                && !"MODEL_NOT_SUPPORTED".equals(code);
    }

    /** 面向用户的人话错误：异常消息来自服务端内部（已脱敏限长），原样可读。 */
    private static String readableMessage(Throwable e, String code) {
        String message = com.zl.ai.gladosclaw.providers.ProviderLogSanitizer.safeErrorSummary(e.getMessage());
        if (message == null || message.isBlank()) {
            message = e.getClass().getSimpleName();
        }
        if (message.length() > 300) message = message.substring(0, 300) + "…";
        if ("VIDEO_DOWNLOAD_FAILED".equals(code)) {
            return "视频已生成，但下载到本地失败；请勿直接重新生成。" + message;
        }
        return message;
    }

    private static String capabilityLabel(String capability) {
        return switch (capability) {
            case "i2v" -> "图生视频（i2v）";
            case "r2v" -> "参考生视频（r2v）";
            case "video_edit" -> "视频编辑（video_edit）";
            default -> "文生视频（t2v）";
        };
    }
}
