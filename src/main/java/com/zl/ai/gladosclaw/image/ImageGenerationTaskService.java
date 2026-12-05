package com.zl.ai.gladosclaw.image;

import com.zl.ai.gladosclaw.image.plan.ExecutionPlan;
import com.zl.ai.gladosclaw.image.plan.ExecutionPlanFactory;
import com.zl.ai.gladosclaw.image.plan.PlanAuthorization;
import com.zl.ai.gladosclaw.logger.GladosClawLogger;
import com.zl.ai.gladosclaw.providers.CostQuote;
import com.zl.ai.gladosclaw.providers.ImageGenerationService;
import com.zl.ai.gladosclaw.providers.imagetask.ImageTaskException;
import com.zl.ai.gladosclaw.providers.imagetask.ImageTaskState;
import com.zl.ai.gladosclaw.runtime.CancellationToken;
import com.zl.ai.gladosclaw.tools.GeneratedImageStore;

import javax.imageio.ImageIO;
import javax.imageio.ImageReader;
import javax.imageio.stream.ImageInputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/**
 * 统一生图任务服务（需求 §4/§5/§7/§8.2）：把「提交即占位、阶段结构化、
 * 结果必须落盘校验、失败可读可重试」的统一协议接到既有直连生图链路上。
 *
 * <p>执行复用 {@link DirectImageModeService}（参数校验、落盘、归属登记、历史写入、
 * 批次回滚全部沿用），本服务只负责：</p>
 * <ul>
 *   <li>任务对象生命周期与状态机（先建占位再发起上游请求，§5.2）；</li>
 *   <li>把异步引擎的阶段回调桥接为 {@code IMAGE_PHASE} 事件（同步路径按
 *       CREATED/SUBMITTING/GENERATING/VALIDATING/RESULT 发出，P0-3）；</li>
 *   <li>异常到统一错误码（§5.5）的映射与人话错误消息；</li>
 *   <li>失败/取消写入历史（§11.5），成功历史仍由直连服务写入。</li>
 * </ul>
 *
 * <p>计费保护沿用既有语义：任务提交后失败不自动换模型重提；用户重试创建全新任务
 * （新 taskId），不复用旧供应商任务。</p>
 */
public final class ImageGenerationTaskService {

    private static final GladosClawLogger logger = GladosClawLogger.getLogger("agent.image.task");

    /** 执行 seam：生产绑定 {@link DirectImageModeService}，测试注入桩。 */
    public interface Executor {
        /** 把请求内的 base64 参考图落盘为受控引用（MCH-02），成功/失败历史共用同一批。 */
        List<String> persistReferenceImages(DirectImageModeService.Request request);
        DirectImageModeService.Outcome generate(DirectImageModeService.Request request,
                                                CancellationToken token,
                                                com.zl.ai.gladosclaw.providers.ImagePhaseListener phaseListener,
                                                List<String> persistedReferences);
        default DirectImageModeService.Outcome recover(ImageTaskRecord record, CancellationToken token,
                com.zl.ai.gladosclaw.providers.ImagePhaseListener listener) { throw new UnsupportedOperationException("不支持结果恢复"); }
        void recordFailure(String sessionKey, String mode, String originalPrompt, String finalPrompt,
                           boolean promptOptimized, String status, String errorCode, String message,
                           List<String> referenceImages);
    }

    private final Executor executor;
    private final ImageGenerationService imageService;
    private final ImageTaskRegistry registry;
    private final ThreadPoolExecutor workers;
    private final Path workspacePath;

    public ImageGenerationTaskService(Executor executor, ImageGenerationService imageService,
                                      ImageTaskRegistry registry, String workspacePath) {
        this.executor = executor;
        this.imageService = imageService;
        this.registry = registry;
        this.workspacePath = Path.of(workspacePath);
        this.workers = new ThreadPoolExecutor(2, 4, 60L, TimeUnit.SECONDS,
                new LinkedBlockingQueue<>(16),
                runnable -> {
                    Thread thread = new Thread(runnable, "image-task-worker");
                    thread.setDaemon(true);
                    return thread;
                });
        this.workers.allowCoreThreadTimeOut(true);
    }

    /**
     * 创建生图任务：立即返回任务对象（前端随即建占位卡并订阅事件流），
     * 实际生图在后台执行；创建后的一切失败都通过 {@code IMAGE_FAILURE} 事件表达。
     *
     * @throws IllegalArgumentException 请求缺失关键字段（不建任务，HTTP 400）
     * @throws RejectedExecutionException 服务饱和（不建任务，HTTP 503）
     */
    public ImageTaskRecord create(DirectImageModeService.Request request) {
        return create(request, PlanAuthorization.Source.DIRECT_UI, false);
    }

    /**
     * 创建生图任务（带授权上下文）。
     *
     * <p>创建时先冻结执行计划与费用报价（需求 §4.1/§8.4）：</p>
     * <ul>
     *   <li>费用确定 → 记下授权凭据后立即投递执行（Web 直连里「用户点击」本身
     *       就是授权，不额外加弹窗）；</li>
     *   <li><b>费用未知</b> → 停在 {@link ImageTaskPhase#AWAITING_AUTHORIZATION}，
     *       不发起任何上游请求，等 {@link #confirm} 收到显式确认才执行。
     *       未知绝不退化成「免费自动放行」。</li>
     * </ul>
     *
     * @param source           授权来源（Web 直连 / 重试确认）
     * @param costPreConfirmed 调用方已在带外取得费用确认（重试流程）
     */
    ImageTaskRecord create(DirectImageModeService.Request request,
                           PlanAuthorization.Source source, boolean costPreConfirmed) {
        String sessionKey = request.sessionKey() == null ? "" : request.sessionKey().trim();
        if (sessionKey.isEmpty()) throw new IllegalArgumentException("sessionId 不能为空");
        if (request.prompt() == null || request.prompt().isBlank()) {
            throw new IllegalArgumentException("生图描述（prompt）不能为空");
        }
        registry.evictExpired();

        boolean editMode = request.mode() != null
                && ("edit".equalsIgnoreCase(request.mode().trim())
                    || com.zl.ai.gladosclaw.providers.Message.MODE_IMAGE_EDIT.equalsIgnoreCase(request.mode().trim()));
        if (editMode && (request.references() == null || request.references().isEmpty())) {
            throw new IllegalArgumentException("智能修图需要至少一张参考图片");
        }

        String finalPrompt = request.finalPrompt() == null || request.finalPrompt().isBlank()
                ? request.prompt() : request.finalPrompt();
        boolean optimized = Boolean.TRUE.equals(request.promptOptimized())
                && !finalPrompt.equals(request.prompt());

        var probe = probeFor(request);
        String taskId = "img-" + java.util.UUID.randomUUID();
        var resolved = imageService.resolvePlan(probe);
        String modelName = resolved == null ? null : resolved.modelName();
        CostQuote quote = imageService.quoteCost(probe);
        ExecutionPlan plan = ExecutionPlanFactory.create(taskId, probe, modelName,
                modelName == null ? null : imageService.definitionByName(modelName), quote);
        String operation = request.references() != null && !request.references().isEmpty() ? "I2I" : "T2I";
        String executionMode = plan != null && plan.async() ? "ASYNC" : "SYNC";

        ImageTaskRecord record = new ImageTaskRecord(taskId,
                sessionKey, request.actor(), operation, executionMode,
                editMode ? com.zl.ai.gladosclaw.providers.Message.MODE_IMAGE_EDIT
                        : com.zl.ai.gladosclaw.providers.Message.MODE_IMAGE,
                request.prompt(), finalPrompt, optimized,
                request.references() != null && !request.references().isEmpty(),
                request.references() == null ? 0 : request.references().size(),
                request.mask() != null, request.count() == null ? 1 : Math.max(1, request.count()),
                modelName, request);
        record.attachPlan(plan, quote);
        registry.register(record);
        emitPhase(record, ImageTaskPhase.CREATED, "任务已创建", ImageTaskEvent.SOURCE_LOCAL);
        record.record(ImageTaskEvent.taskCreated(record.taskId(), operation, executionMode,
                modelName, record.imageCount(),
                record.request().references() != null && !record.request().references().isEmpty(),
                record.request().references() == null ? 0 : record.request().references().size(),
                record.request().mask() != null, record.createdAt()));

        if (plan != null && !costPreConfirmed && imageService.requiresCostConfirmation(probe)) {
            // 费用未知且可能是笔真实开销：停在等待授权（§8.4），此阶段不发任何上游请求
            emitPhase(record, ImageTaskPhase.AWAITING_AUTHORIZATION,
                    quote.display() + "，确认后开始生成", ImageTaskEvent.SOURCE_LOCAL);
            return record;
        }
        if (plan != null) {
            authorize(record, plan, source, request.actor());
        }
        startExecution(record);
        return record;
    }

    /** 记录授权凭据并把授权后的计划挂回任务（hash 不变，仅补 authorizationId）。 */
    private void authorize(ImageTaskRecord record, ExecutionPlan plan,
                           PlanAuthorization.Source source, String actor) {
        PlanAuthorization authorization = PlanAuthorization.forPlan(plan, source, true, actor);
        record.attachAuthorization(plan.withAuthorization(authorization.authorizationId()), authorization);
    }

    /** 投递执行（只生效一次）：创建路径与确认路径共用。 */
    private void startExecution(ImageTaskRecord record) {
        if (!record.claimExecution()) return;
        dispatch(record);
    }

    /**
     * 投递已持有执行权的任务（调用方必须已 {@link ImageTaskRecord#claimExecution()}）。
     *
     * <p>把「认领」与「投递」拆开，是为了让并发/重复的入口（如确认端点）以
     * {@code claimExecution()} 的原子结果作为唯一裁决依据——否则两次确认都可能
     * 被判定为「接受」，而实际上只有一次真正执行。</p>
     */
    private void dispatch(ImageTaskRecord record) {
        try {
            workers.execute(() -> run(record));
        } catch (RejectedExecutionException e) {
            // 饱和拒绝发生在执行前，参考图尚未落盘，历史记录无参考图可带
            fail(record, "SUBMIT_FAILED", "生图服务繁忙，请稍后重试。", true, null, List.of());
        }
    }

    /** 把任务的请求快照还原为执行请求（选型/计费/计划都基于它，字段与创建时一致）。 */
    private static com.zl.ai.gladosclaw.providers.ImageGenerationRequest probeFor(
            DirectImageModeService.Request request) {
        String finalPrompt = request.finalPrompt() == null || request.finalPrompt().isBlank()
                ? request.prompt() : request.finalPrompt();
        var probe = new com.zl.ai.gladosclaw.providers.ImageGenerationRequest(finalPrompt);
        if (request.references() != null && !request.references().isEmpty()) {
            probe.setReferenceImages(request.references());
        }
        probe.setMaskImage(request.mask());
        probe.setOptions(request.options());
        if (request.modelName() != null && !request.modelName().isBlank()) {
            probe.setModelName(request.modelName().trim());
        }
        if (request.negativePrompt() != null) probe.setNegativePrompt(request.negativePrompt());
        if (request.size() != null) probe.setSize(request.size());
        if (request.count() != null) probe.setCount(request.count());
        return probe;
    }

    /**
     * 确认费用未知的计划并开始执行（需求 §8.4）。
     *
     * <p>只对停在 {@link ImageTaskPhase#AWAITING_AUTHORIZATION} 的任务生效；
     * 携带的 {@code planHash} 与当前计划不一致（配置/参数已变化）时拒绝并要求重新提交，
     * 避免「拿旧确认跑新参数」。</p>
     */
    public ConfirmResult confirm(ImageTaskRecord record, String planHash, String actor) {
        if (record == null) throw new IllegalArgumentException("任务不存在或已过期");
        ExecutionPlan plan = record.plan();
        if (record.phase() != ImageTaskPhase.AWAITING_AUTHORIZATION || plan == null) {
            return new ConfirmResult(false, record.phase().status(),
                    "任务不在等待费用确认的状态", record.planHash());
        }
        if (planHash != null && !planHash.isBlank() && !planHash.equals(plan.planHash())) {
            return new ConfirmResult(false, record.phase().status(),
                    "计划已变化（模型/参数/费用与确认时不一致），请重新提交", plan.planHash());
        }
        var currentDefinition = imageService.definitionByName(plan.modelName());
        if (currentDefinition != null && currentDefinition.getMediaAdapter() != null) {
            var probe = probeFor(record.request());
            var current = ExecutionPlanFactory.create(record.taskId(), probe, plan.modelName(), currentDefinition, imageService.quoteCost(probe));
            if (!plan.planHash().equals(current.planHash()))
                return new ConfirmResult(false, record.phase().status(), "适配包、参数或费用已变化，请重新创建任务确认", current.planHash());
        }
        // 以执行权的原子认领作为唯一裁决依据：并发/重复确认里只有一次真正开始执行。
        // 先认领再授权，避免第二个确认线程覆盖掉授权凭据。
        if (!record.claimExecution()) {
            return new ConfirmResult(false, record.phase().status(),
                    "任务已开始执行（重复确认已忽略）", plan.planHash());
        }
        authorize(record, plan, PlanAuthorization.Source.DIRECT_UI, actor);
        logger.info("Image task cost confirmed", Map.of(
                "image_task_id", record.taskId(),
                "session_key", record.sessionKey(),
                "actor", String.valueOf(actor),
                "plan_hash", plan.planHash(),
                "cost", plan.costQuote().display()));
        dispatch(record);
        return new ConfirmResult(true, "RUNNING", "已确认，开始生成图片", plan.planHash());
    }

    /** 确认结果：{@code accepted=false} 时 {@code message} 说明为什么没开始。 */
    public record ConfirmResult(boolean accepted, String status, String message, String planHash) {}

    /**
     * 重试：先给出计划与费用快照，再由调用方二次确认（需求 §8.2/§8.4）。
     *
     * <p>对「结果未知」与「提交后失败」的任务，重试可能造成<b>重复计费</b>：
     * 因此 {@code confirmed=false} 时不创建任何任务，只返回将要执行的计划指纹与费用，
     * 必须由用户看过这份快照后以 {@code confirmed=true} 再次调用。</p>
     */
    public RetryResult retryWithConfirmation(ImageTaskRecord record, boolean confirmed, String actor) {
        if (record == null) throw new IllegalArgumentException("任务不存在或已过期");
        if (!record.isTerminal()) {
            return new RetryResult(false, true, record.planHash(), null,
                    record.costQuote().display(), null, "任务尚未结束，无法重试");
        }
        DirectImageModeService.Request original = record.request();
        if (original == null) {
            return new RetryResult(false, true, null, null, null, null,
                    "任务请求快照已失效（可能因服务重启），请重新提交生图");
        }
        var probe = probeFor(original);
        var resolved = imageService.resolvePlan(probe);
        String modelName = resolved == null ? null : resolved.modelName();
        CostQuote quote = imageService.quoteCost(probe);
        ExecutionPlan plan = ExecutionPlanFactory.create(record.taskId() + "-retry", probe, modelName,
                modelName == null ? null : imageService.definitionByName(modelName), quote);
        String planHash = plan == null ? null : plan.planHash();
        String description = plan == null ? "未找到可用的图像模型" : plan.describe();
        if (!confirmed) {
            return new RetryResult(false, true, planHash, description, quote.display(), null,
                    "重试会重新提交一次生图（可能再次计费），确认后开始");
        }
        ImageTaskRecord retried = create(original, PlanAuthorization.Source.DIRECT_UI, true);
        logger.info("Image task retry confirmed", Map.of(
                "image_task_id", record.taskId(),
                "retry_task_id", retried.taskId(),
                "actor", String.valueOf(actor),
                "plan_hash", String.valueOf(planHash),
                "cost", quote.display()));
        return new RetryResult(true, false, retried.planHash(),
                retried.plan() == null ? description : retried.plan().describe(),
                retried.costQuote().display(), retried, "已重新提交生图");
    }

    /**
     * 重试结论。
     *
     * @param started              是否已创建并投递新任务
     * @param confirmationRequired 是否仍需用户确认（{@code started=false} 且本字段为 true）
     * @param planHash             将要执行的计划指纹
     * @param plan                 计划的人话描述（模型/协议/张数/费用）
     * @param costDisplay          费用文案（未知时明确显示「费用未知」，绝不为 ¥0）
     * @param task                 新建的任务（未确认时为 null）
     */
    public record RetryResult(boolean started, boolean confirmationRequired, String planHash,
                              String plan, String costDisplay, ImageTaskRecord task, String message) {}

    /** 取消：返回实际处理结果，不伪造成功（需求 §8.2）。 */
    public CancelResult cancel(ImageTaskRecord record) {
        if (record.isTerminal()) {
            return new CancelResult(false, record.phase().status(), "任务已结束，无法取消");
        }
        boolean accepted = record.token().cancel();
        return new CancelResult(accepted, "CANCELLING",
                accepted ? "取消请求已发出，等待执行方确认" : "任务已在收尾，无法取消");
    }

    public record CancelResult(boolean accepted, String status, String message) {}

    public ImageTaskRecord recover(String taskId) {
        var record = registry.get(taskId);
        if (record == null || !record.beginRecovery()) throw new IllegalArgumentException("该任务没有可恢复的供应商任务引用");
        try { workers.execute(() -> run(record, true)); }
        catch (RejectedExecutionException error) { record.markUnknown("PROVIDER_RESULT_UNKNOWN", "恢复队列繁忙，请稍后再试"); throw error; }
        return record;
    }

    private void run(ImageTaskRecord record) { run(record, false); }

    private void run(ImageTaskRecord record, boolean recovering) {
        DirectImageModeService.Request request = record.request();
        // MCH-02：执行前先把 base64 参考图落盘为受控引用——成功/失败/取消历史与
        // 任务详情投影共用同一批引用，重试不产生第二份副本
        List<String> referenceImages = List.of();
        try {
            if (record.token().isCancelled()) {
                cancelRecord(record, referenceImages);
                return;
            }
            emitPhase(record, ImageTaskPhase.SUBMITTING, "正在提交生图请求", ImageTaskEvent.SOURCE_LOCAL);
            referenceImages = recovering ? record.referenceImages() : executor.persistReferenceImages(request);
            record.attachReferenceImages(referenceImages);
            if ("SYNC".equals(record.executionMode())) {
                // 同步协议没有中间阶段信号：进入执行即处于生成中，不伪造百分比
                emitPhase(record, ImageTaskPhase.GENERATING, "正在生成图片", ImageTaskEvent.SOURCE_LOCAL);
            }
            DirectImageModeService.Outcome outcome =
                    recovering ? executor.recover(record, record.token(), bridge(record)) : executor.generate(request, record.token(), bridge(record), referenceImages);
            emitPhase(record, ImageTaskPhase.VALIDATING, "正在校验图片", ImageTaskEvent.SOURCE_LOCAL);
            record.setModel(outcome.model());
            var stored = outcome.images();
            Double perImageCost = perImageCost(outcome.cost(), stored.size());
            record.setPerImageCost(perImageCost);
            for (int i = 0; i < stored.size(); i++) {
                GeneratedImageStore.StoredImage image = stored.get(i);
                record.addResult(image);
                int[] dims = dimensions(workspacePath.resolve(image.reference()));
                record.record(ImageTaskEvent.result(record.taskId(), i, stored.size(),
                        image.reference(), image.mimeType(), image.sizeBytes(),
                        dims == null ? null : dims[0], dims == null ? null : dims[1],
                        outcome.model(), perImageCost));
            }
            record.advance(ImageTaskPhase.SUCCEEDED, "图片已生成");
            registry.appendTerminal(record);
            logger.info("Image task succeeded", Map.of(
                    "image_task_id", record.taskId(),
                    "session_key", record.sessionKey(),
                    "model", String.valueOf(outcome.model()),
                    "operation", record.operation(),
                    "execution_mode", record.executionMode(),
                    "image_count", stored.size()));
        } catch (RuntimeException e) {
            if (isCancellation(e, record.token())) {
                cancelRecord(record, referenceImages);
                return;
            }
            if (outcomeUnknown(e)) {
                markUnknownOutcome(record, readableMessage(e, "PROVIDER_RESULT_UNKNOWN"), referenceImages);
                return;
            }
            String code = errorCodeFor(e);
            fail(record, code, readableMessage(e, code), retryableFor(code), e, referenceImages);
        } catch (Error e) {
            fail(record, "SUBMIT_FAILED", "生图执行发生内部错误，请重试。", true, null, referenceImages);
            throw e;
        }
    }

    /** 异步引擎阶段回调 → IMAGE_PHASE 事件（只接受已知阶段，异常倒退忽略）。 */
    /**
     * 异步引擎阶段回调 → IMAGE_PHASE 事件（只接受已知阶段，异常倒退忽略）。
     * 携带结构化进度时按 STRUCTURED_PROVIDER 上报，缺失时退回 LOCAL_PHASE（§7.2）。
     */
    private com.zl.ai.gladosclaw.providers.ImagePhaseListener bridge(ImageTaskRecord record) {
        return new com.zl.ai.gladosclaw.providers.ImagePhaseListener() {
            @Override public void onMediaTaskSnapshot(com.zl.ai.gladosclaw.providers.media.MediaTaskSnapshot snapshot) throws java.io.IOException {
                record.setMediaTaskSnapshot(snapshot); registry.appendAdapterSubmitted(record);
            }

            @Override
            public void onPhase(String phase, String label) {
                handle(phase, label, null, ImageTaskEvent.SOURCE_LOCAL);
            }

            @Override
            public void onPhase(String phase, String label, Integer progress, String progressSource) {
                boolean structured = progress != null
                        && ImageTaskEvent.SOURCE_STRUCTURED.equals(progressSource);
                handle(phase, label, structured ? progress : null,
                        structured ? ImageTaskEvent.SOURCE_STRUCTURED : ImageTaskEvent.SOURCE_LOCAL);
            }

            private void handle(String phase, String label, Integer progress, String source) {
                ImageTaskPhase target;
                try {
                    target = ImageTaskPhase.valueOf(phase);
                } catch (IllegalArgumentException unknownPhase) {
                    return;
                }
                if (target == ImageTaskPhase.CREATED || target == ImageTaskPhase.SUBMITTING
                        || target.isTerminal()) return;
                if (record.advance(target, label)) {
                    record.setProgress(progress, source, label);
                    record.record(ImageTaskEvent.phase(record.taskId(), target.name(), label,
                            progress, source));
                }
            }
        };
    }

    private void emitPhase(ImageTaskRecord record, ImageTaskPhase phase, String label, String source) {
        if (!record.advance(phase, label)) return;
        record.setProgress(null, source, label);
        record.record(ImageTaskEvent.phase(record.taskId(), phase.name(), label, null, source));
    }

    private void cancelRecord(ImageTaskRecord record, List<String> referenceImages) {
        record.markCancelled();
        record.record(ImageTaskEvent.cancelled(record.taskId(), record.phase().name()));
        executor.recordFailure(record.sessionKey(), record.mode(), record.request().prompt(),
                record.finalPrompt(), record.promptOptimized(),
                "cancelled", null, "生图已取消", referenceImages);
        registry.appendTerminal(record);
        logger.info("Image task cancelled", Map.of(
                "image_task_id", record.taskId(),
                "session_key", record.sessionKey(),
                "phase", record.phase().name()));
    }

    /**
     * 结果不可判定（需求 §4.2/§8.2）：任务已提交但轮询失败或超时，供应商侧可能已出图
     * 并计费——既不能当成功，也不能当「可以放心重试的失败」。
     *
     * <p>因此这里不写 {@code IMAGE_FAILURE} 而是写 {@code IMAGE_UNKNOWN}，
     * {@code retryable=false}，重试只能走 {@link #retryWithConfirmation}。</p>
     *
     * <p>历史条目沿用 {@code failed} 状态（历史渲染契约只有 failed/cancelled 两种），
     * 但错误码是 {@code PROVIDER_RESULT_UNKNOWN}、消息明说「结果未知」，不会与真正的
     * 失败混淆。</p>
     */
    private void markUnknownOutcome(ImageTaskRecord record, String message,
                                    List<String> referenceImages) {
        record.markUnknown("PROVIDER_RESULT_UNKNOWN", message);
        record.record(ImageTaskEvent.unknown(record.taskId(), record.phase().name(),
                "PROVIDER_RESULT_UNKNOWN", message, record.planHash(), record.costQuote().display()));
        executor.recordFailure(record.sessionKey(), record.mode(), record.request().prompt(),
                record.finalPrompt(), record.promptOptimized(),
                "failed", "PROVIDER_RESULT_UNKNOWN", message, referenceImages);
        registry.appendTerminal(record);
        logger.warn("Image task outcome unknown", Map.of(
                "image_task_id", record.taskId(),
                "session_key", record.sessionKey(),
                "result_code", "PROVIDER_RESULT_UNKNOWN",
                "error", message));
    }

    /**
     * 异常是否属于「提交后结果不可判定」。
     *
     * <p>只有轮询失败与超时算：任务已创建在供应商侧而结果拿不到。真正的任务失败
     * （TASK_FAILED）与下载/校验/落盘失败都不算——那些的结论是确定的。</p>
     */
    static boolean outcomeUnknown(Throwable e) {
        Throwable current = e;
        while (current != null) {
            if (current instanceof ImageTaskException taskException) {
                ImageTaskState state = taskException.state();
                return state == ImageTaskState.POLL_FAILED || state == ImageTaskState.TIMEOUT || state == ImageTaskState.SUBMISSION_UNKNOWN;
            }
            current = current.getCause();
        }
        return false;
    }

    private void fail(ImageTaskRecord record, String code, String message, boolean retryable,
                      Exception cause, List<String> referenceImages) {
        record.markFailed(code, message, retryable);
        record.record(ImageTaskEvent.failure(record.taskId(), record.phase().name(), code,
                retryable, message));
        executor.recordFailure(record.sessionKey(), record.mode(), record.request().prompt(),
                record.finalPrompt(), record.promptOptimized(),
                "failed", code, message, referenceImages);
        registry.appendTerminal(record);
        logger.warn("Image task failed: " + code, Map.of(
                "image_task_id", record.taskId(),
                "session_key", record.sessionKey(),
                "operation", String.valueOf(record.operation()),
                "execution_mode", String.valueOf(record.executionMode()),
                "result_code", code,
                "error", message));
    }

    private static boolean isCancellation(Throwable e, CancellationToken token) {
        if (token.isCancelled()) return true;
        while (e != null) {
            if (e instanceof java.util.concurrent.CancellationException) return true;
            String message = e.getMessage();
            if (message != null && message.contains("已被用户取消")) return true;
            e = e.getCause();
        }
        return false;
    }

    /**
     * 统一错误码映射（需求 §5.5）。{@link ImageTaskException} 的失败终态直接映射；
     * 其余按异常类型与消息保守归类，默认可重试。
     */
    static String errorCodeFor(Throwable e) {
        Throwable current = e;
        while (current != null) {
            if (current instanceof ImageTaskException taskException) {
                return codeForState(taskException.state());
            }
            current = current.getCause();
        }
        String message = e.getMessage() == null ? "" : e.getMessage();
        String lower = message.toLowerCase();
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
            case POLL_FAILED -> "POLL_FAILED";
            case TASK_FAILED -> "PROVIDER_INCOMPLETE";
            case TIMEOUT -> "PROVIDER_TIMEOUT";
            case DOWNLOAD_FAILED -> "IMAGE_DOWNLOAD_FAILED";
            case RESULT_INVALID -> "IMAGE_FORMAT_INVALID";
            case STORAGE_FAILED -> "IMAGE_OWNERSHIP_FAILED";
            case CANCELLED -> "SUBMIT_FAILED";
            default -> "SUBMIT_FAILED";
        };
    }

    private static boolean retryableFor(String code) {
        return !"INVALID_REQUEST".equals(code) && !"AUTH_FAILED".equals(code)
                && !"MODEL_NOT_SUPPORTED".equals(code) && !"MASK_UNSUPPORTED".equals(code)
                && !"REFERENCE_IMAGE_INVALID".equals(code);
    }

    /** 面向用户的人话错误：异常消息来自服务端内部（已脱敏限长），原样可读。 */
    private static String readableMessage(Throwable e, String code) {
        String message = e.getMessage();
        if (message == null || message.isBlank()) {
            message = e.getClass().getSimpleName();
        }
        if (message.length() > 300) message = message.substring(0, 300) + "…";
        if ("IMAGE_DOWNLOAD_FAILED".equals(code)) {
            return "图片已生成，但下载到本地失败，请重试。" + message;
        }
        if ("PROVIDER_RESULT_UNKNOWN".equals(code)) {
            return "生图任务已提交，但结果无法确认（可能已经出图并产生费用）：" + message;
        }
        return message;
    }

    private static Double perImageCost(Double cost, int imageCount) {
        if (cost == null || cost <= 0 || imageCount <= 0) return null;
        return Math.round(cost / imageCount * 10000.0) / 10000.0;
    }

    /** 从文件头读取图片尺寸（不整图解码），失败返回 null（尺寸只是可选元数据）。 */
    private static int[] dimensions(Path file) {
        if (!Files.isRegularFile(file)) return null;
        try (ImageInputStream in = ImageIO.createImageInputStream(Files.newInputStream(file))) {
            Iterator<ImageReader> readers = ImageIO.getImageReaders(in);
            if (!readers.hasNext()) return null;
            ImageReader reader = readers.next();
            try {
                reader.setInput(in);
                return new int[]{reader.getWidth(0), reader.getHeight(0)};
            } finally {
                reader.dispose();
            }
        } catch (Exception ignored) {
            return null;
        }
    }
}
