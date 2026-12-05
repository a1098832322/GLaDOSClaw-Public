package com.zl.ai.gladosclaw.providers.imagetask;

import com.zl.ai.gladosclaw.providers.ImagePhaseListener;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.zl.ai.gladosclaw.config.ImageExecutionConfig;
import com.zl.ai.gladosclaw.logger.GladosClawLogger;
import com.zl.ai.gladosclaw.providers.ImageGenerationResult;
import com.zl.ai.gladosclaw.providers.ImageGenerationRequest;
import com.zl.ai.gladosclaw.providers.ProviderLogSanitizer;
import com.zl.ai.gladosclaw.runtime.CancellationToken;
import com.zl.ai.gladosclaw.security.AllowedHostPattern;
import com.zl.ai.gladosclaw.tools.GeneratedImageStore;

import java.io.IOException;
import java.net.URI;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * 声明式异步生图任务执行内核（需求 §6.2 / §8）。
 *
 * <p>行为完全由 {@link ImageExecutionConfig} 驱动，不含任何按 Provider 名称的
 * 分支。流程：以既有协议构建器生成的 OpenAI Images JSON 体为基础注入异步字段 →
 * 提交一次（非幂等 POST 绝不自动重试）→ 从提交响应解析 task_id 与可选 poll_url →
 * 有界轮询（状态映射、未知状态 fail-closed、429/5xx 有限退避）→ 结果提取 →
 * 服务端下载/解码 → MIME/魔数/大小校验。返回统一的 {@link ImageGenerationResult}，
 * 落盘与归属登记仍由调用方走 {@link GeneratedImageStore}（需求 §8.1 第 9 步）。</p>
 *
 * <p>安全边界见 {@link TaskHttpClient}；资源上限见 {@link ImageTaskLimits}；
 * 日志只记录关联 ID、任务 ID、状态、耗时与脱敏错误摘录（需求 §9.2）。</p>
 */
public class ImageTaskEngine {

    private static final GladosClawLogger logger = GladosClawLogger.getLogger("agent.image.task");
    private static final ObjectMapper MAPPER = new ObjectMapper();

    /** 单张图片下载大小上限：与既有生图链路一致（10MB）。 */
    private static final long MAX_IMAGE_BYTES = 8 * 1024 * 1024;
    /** 轮询 JSON 响应上限。 */
    private static final long MAX_POLL_BODY_BYTES = 512 * 1024;

    private final TaskHttpClient http;
    private final ImageTaskGate gate;
    /** 批次总字节上限：默认服务端硬上限，测试可注入更小值（管理员只能收紧，需求 §9.3）。 */
    private final long maxBatchTotalBytes;

    public ImageTaskEngine() {
        this(new TaskHttpClient(), ImageTaskGate.shared(), ImageTaskLimits.MAX_BATCH_TOTAL_BYTES);
    }

    /** 测试注入。 */
    ImageTaskEngine(TaskHttpClient http) {
        this(http, ImageTaskGate.shared(), ImageTaskLimits.MAX_BATCH_TOTAL_BYTES);
    }

    /** 测试注入：独立闸门与更小的批次总字节上限。 */
    ImageTaskEngine(TaskHttpClient http, ImageTaskGate gate, long maxBatchTotalBytes) {
        this.http = http;
        this.gate = gate;
        this.maxBatchTotalBytes = maxBatchTotalBytes;
    }

    /**
     * 执行一次异步生图，阻塞到拿到最终图片或进入失败终态。
     *
     * <p>进入前先过全局资源闸门（需求 §9.3）：有界并发槽位 + 同一任务
     * 单活动轮询者；配置错误在获取槽位前快速失败，不占用并发额度。</p>
     *
     * @param baseSubmitBody 既有协议构建器产出的提交 JSON 体（本方法会深拷贝后注入异步字段）
     * @throws ImageTaskException 阶段化失败；{@link ImageTaskException#afterSubmission()}
     *                            为 true 时调用方不得换模型重试（任务已在供应商侧创建）
     */
    public ImageGenerationResult execute(ImageTaskSpec spec, ObjectNode baseSubmitBody,
                                         ImageGenerationRequest request, CancellationToken token)
            throws ImageTaskException {
        return execute(spec, baseSubmitBody, request, token, null);
    }

    /**
     * 带阶段监听的执行（需求 §6.3）。
     *
     * @param phaseListener 任务阶段回调（phase, 中文文案）；null 表示不需要。
     *                      只在状态真实变化时调用，绝不按普通文本百分比伪造进度
     */
    public ImageGenerationResult execute(ImageTaskSpec spec, ObjectNode baseSubmitBody,
                                         ImageGenerationRequest request, CancellationToken token,
                                         ImagePhaseListener phaseListener)
            throws ImageTaskException {
        ImageExecutionConfig.AsyncTaskConfig task = spec.execution() == null
                ? null : spec.execution().getAsyncTask();
        if (spec.execution() == null || !spec.execution().isAsync() || task == null) {
            throw fail(ImageTaskState.SUBMIT_FAILED, ImageTaskException.Phase.SUBMIT,
                    "模型未配置有效的异步任务配置");
        }
        ImageTaskGate.Handle slot;
        try {
            slot = gate.acquire(token);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw cancelled();
        }
        try {
            return runTask(spec, baseSubmitBody, request, token, phaseListener);
        } finally {
            slot.close();
        }
    }

    /** 持有并发槽位后的实际任务执行（提交 → 轮询 → 结果提取）。 */
    private ImageGenerationResult runTask(ImageTaskSpec spec, ObjectNode baseSubmitBody,
                                          ImageGenerationRequest request, CancellationToken token,
                                          ImagePhaseListener phaseListener)
            throws ImageTaskException {
        ImageExecutionConfig.AsyncTaskConfig task = spec.execution().getAsyncTask();

        // ---- VALIDATING：host 允许集合（apiBase + poll_base_url + 显式白名单）----
        Set<String> allowedHosts = new HashSet<>();
        String apiBase = spec.apiBase() == null ? "" : spec.apiBase().trim();
        List<String> configuredUrls = new ArrayList<>();
        configuredUrls.add(apiBase);
        if (task.getPoll().getPollBaseUrl() != null && !task.getPoll().getPollBaseUrl().isBlank()) {
            configuredUrls.add(task.getPoll().getPollBaseUrl().trim());
        }
        for (String urlOrHost : configuredUrls) {
            collectHost(urlOrHost, allowedHosts);
        }
        for (String host : task.getExtraAllowedHosts() == null ? List.<String>of() : task.getExtraAllowedHosts()) {
            allowedHosts.add(AllowedHostPattern.normalize(host));
        }
        // 需求 §9.1.3 豁免：管理员显式配置为回环/私网的本地 Provider（解析结果
        // 本身受限）只做解析与钉扎；公网 host 仍走完整 SSRF 黑名单
        Set<String> privateTrusted = new HashSet<>();
        for (String host : allowedHosts) {
            if (!AllowedHostPattern.isWildcard(host) && resolvesRestricted(host)) privateTrusted.add(host);
        }
        TaskHttpClient.HostPolicy policy =
                new TaskHttpClient.HostPolicy(allowedHosts, privateTrusted, task.isAllowInsecureHttp());

        Map<String, String> authHeaders = new LinkedHashMap<>();
        if (spec.apiKey() != null && !spec.apiKey().isBlank()) {
            // 需求 §9.2：API Key 只能放请求头，严禁进 URL
            authHeaders.put("Authorization", "Bearer " + spec.apiKey());
        }
        // 提交专用请求头（如 DashScope 异步的 X-DashScope-Async: enable）：只作用于提交，
        // 不污染轮询与下载的认证头（QWI-03）。
        Map<String, String> submitHeaders = new LinkedHashMap<>(authHeaders);
        if (task.getSubmit().getAddHeaders() != null) {
            submitHeaders.putAll(task.getSubmit().getAddHeaders());
        }

        // ---- SUBMITTING：仅一次，非幂等 POST 不自动重试（需求 §9.3）----
        ObjectNode body;
        try {
            body = baseSubmitBody.deepCopy();
        } catch (Exception e) {
            throw fail(ImageTaskState.SUBMIT_FAILED, ImageTaskException.Phase.SUBMIT,
                    "提交请求体构建失败");
        }
        if (task.getSubmit().getAddJsonFields() != null) {
            task.getSubmit().getAddJsonFields().forEach(body::set);
        }
        byte[] bodyBytes;
        try {
            bodyBytes = MAPPER.writeValueAsBytes(body);
        } catch (Exception e) {
            throw fail(ImageTaskState.SUBMIT_FAILED, ImageTaskException.Phase.SUBMIT,
                    "提交请求体序列化失败");
        }

        URI submitUri = resolveEndpoint(apiBase,
                task.getSubmit().effectivePath(request.isImageToImage()), "submit.path");
        long startedAt = System.currentTimeMillis();
        TaskHttpClient.HttpResult submitted;
        try {
            submitted = http.send(submitUri, task.getSubmit().normalizedMethod(), submitHeaders,
                    bodyBytes, policy, MAX_POLL_BODY_BYTES,
                    System.currentTimeMillis() + 60_000L, token);
        } catch (ImageTaskException e) {
            throw e;
        } catch (java.util.concurrent.CancellationException e) {
            throw cancelled();
        } catch (Exception e) {
            throw fail(ImageTaskState.SUBMIT_FAILED, ImageTaskException.Phase.SUBMIT,
                    "任务提交失败：" + categoryOf(e));
        }
        if (submitted.status() < 200 || submitted.status() >= 300) {
            throw fail(ImageTaskState.SUBMIT_FAILED, ImageTaskException.Phase.SUBMIT,
                    "任务提交被拒绝（HTTP " + submitted.status() + "）");
        }
        JsonNode submitBody = parseBody(submitted.body(), "提交响应");
        ImageExecutionConfig.ResponseConfig response = task.getResponse();
        String taskId = path(response.getTaskIdPath(), submitBody);
        if (taskId == null || taskId.isBlank()) {
            // 需求 §8.2：提交响应中无 task ID 即失败，绝不当作任务已创建
            throw fail(ImageTaskState.SUBMIT_FAILED, ImageTaskException.Phase.SUBMIT,
                    "提交响应未返回任务 ID（task_id_path=" + response.getTaskIdPath() + "）");
        }
        if (taskId.length() > 256) {
            throw fail(ImageTaskState.SUBMIT_FAILED, ImageTaskException.Phase.SUBMIT,
                    "任务 ID 超长，拒绝继续（可能是异常响应）");
        }
        log(spec, "task submitted", Map.of("status", submitted.status(),
                "elapsed_ms", System.currentTimeMillis() - startedAt));
        emitPhase(phaseListener, "SUBMITTED", "任务已提交");

        // ---- 同一任务只允许单个活动轮询者（需求 §9.3）：登记失败即 fail closed ----
        if (!gate.tryRegisterTask(taskId)) {
            throw fail(ImageTaskState.POLL_FAILED, ImageTaskException.Phase.POLL,
                    "同一任务已有活动轮询者，拒绝重复轮询");
        }
        try {
            return pollForResult(spec, task, response, taskId, submitBody, apiBase,
                    request, authHeaders, policy, token, phaseListener);
        } finally {
            gate.releaseTask(taskId);
        }
    }

    /** 有界轮询与结果提取：task ID 已登记，任何退出路径都会解除登记。 */
    private ImageGenerationResult pollForResult(ImageTaskSpec spec, ImageExecutionConfig.AsyncTaskConfig task,
                                                ImageExecutionConfig.ResponseConfig response, String taskId,
                                                JsonNode submitBody, String apiBase,
                                                ImageGenerationRequest request,
                                                Map<String, String> authHeaders, TaskHttpClient.HostPolicy policy,
                                                CancellationToken token,
                                                ImagePhaseListener phaseListener)
            throws ImageTaskException {
        // ---- 轮询地址解析：poll_url 优先，模板兜底（需求 §6.2）----
        String pollUrlText = response.getPollUrlPath() == null || response.getPollUrlPath().isBlank()
                ? null : path(response.getPollUrlPath(), submitBody);
        URI pollUri;
        try {
            if (pollUrlText != null && !pollUrlText.isBlank()) {
                pollUri = TaskHttpClient.parseUri(pollUrlText, "提交响应中的 poll_url");
            } else {
                String base = task.getPoll().getPollBaseUrl() != null
                        && !task.getPoll().getPollBaseUrl().isBlank()
                        ? task.getPoll().getPollBaseUrl() : apiBase;
                String rendered = PollUrlTemplate.parse(task.getPoll().getPathTemplate())
                        .render(Map.of("task_id", taskId, "model", spec.modelId(),
                                "request_id", spec.correlationId() == null ? "" : spec.correlationId()));
                pollUri = rendered.startsWith("http://") || rendered.startsWith("https://")
                        ? TaskHttpClient.parseUri(rendered, "poll.path_template")
                        : resolveEndpoint(base, rendered, "poll.path_template");
            }
        } catch (IOException e) {
            throw fail(ImageTaskState.POLL_FAILED, ImageTaskException.Phase.POLL,
                    "轮询地址不可用：" + e.getMessage());
        }

        // ---- 轮询：有界、可取消、未知状态 fail-closed（需求 §6.2 / §9.3）----
        ImageExecutionConfig.PollConfig poll = task.getPoll();
        long intervalMs = ImageTaskLimits.clampIntervalMs(poll.getIntervalMs());
        long deadline = System.currentTimeMillis() + ImageTaskLimits.clampTimeoutMs(poll.getTimeoutMs());
        int maxAttempts = ImageTaskLimits.clampMaxAttempts(poll.getMaxAttempts());
        JsonFieldPath statusPath = JsonFieldPath.parse(response.effectiveStatusPath());
        JsonNode pollBody = null;
        String lastPendingStatus = null;
        Integer lastProgress = null;
        for (int attempt = 1; attempt <= maxAttempts; attempt++) {
            if (System.currentTimeMillis() >= deadline) {
                throw fail(ImageTaskState.TIMEOUT, ImageTaskException.Phase.TIMEOUT,
                        "生图任务轮询超时（" + ImageTaskLimits.clampTimeoutMs(poll.getTimeoutMs()) + "ms，"
                                + (attempt - 1) + " 次查询）");
            }
            sleepCancellable(intervalMs, token);
            if (System.currentTimeMillis() >= deadline) {
                throw fail(ImageTaskState.TIMEOUT, ImageTaskException.Phase.TIMEOUT, "生图任务轮询超时");
            }
            TaskHttpClient.HttpResult result;
            try {
                result = http.get(pollUri, authHeaders, policy, MAX_POLL_BODY_BYTES, deadline, token);
            } catch (ImageTaskException e) {
                throw e;
            } catch (java.util.concurrent.CancellationException e) {
                throw cancelled();
            } catch (IOException e) {
                // 网络瞬断：有限退避重试，计入次数与总时长
                if (attempt == maxAttempts) {
                    throw fail(ImageTaskState.POLL_FAILED, ImageTaskException.Phase.POLL,
                            "任务查询失败：" + categoryOf(e));
                }
                logger.warn("Task poll failed, backing off", Map.of(
                        "attempt", attempt, "error", categoryOf(e)));
                sleepCancellable(backoffMs(intervalMs, attempt), token);
                continue;
            }
            if (result.status() == 429 || result.status() >= 500) {
                // 429/5xx 可按有限退避重试（需求 §6.2），不重复提交
                if (attempt == maxAttempts) {
                    throw fail(ImageTaskState.POLL_FAILED, ImageTaskException.Phase.POLL,
                            "任务查询持续失败（HTTP " + result.status() + "）");
                }
                sleepCancellable(backoffMs(intervalMs, attempt), token);
                continue;
            }
            if (result.status() < 200 || result.status() >= 300) {
                // 401/403/404 等不可盲目重试（需求 §6.2）
                throw fail(ImageTaskState.POLL_FAILED, ImageTaskException.Phase.POLL,
                        "任务查询被拒绝（HTTP " + result.status() + "），不重试");
            }
            pollBody = parseBody(result.body(), "轮询响应");
            String status = JsonFieldPath.normalizeStatus(statusPath.textOrNull(pollBody));
            if (containsNormalized(poll.getSuccessStatuses(), status)) {
                return extractResults(spec, task.getResult(), pollBody, request, authHeaders,
                        policy, deadline, token, phaseListener);
            }
            if (containsNormalized(poll.getFailureStatuses(), status)) {
                throw fail(ImageTaskState.TASK_FAILED, ImageTaskException.Phase.TASK,
                        describeTaskFailure(task.getResult(), pollBody));
            }
            if (!containsNormalized(poll.getPendingStatuses(), status)) {
                // 未知状态按安全失败处理，不继续无上限轮询（需求 §6.2）
                throw fail(ImageTaskState.POLL_FAILED, ImageTaskException.Phase.POLL,
                        "任务返回未知状态，按失败处理");
            }
            // 需求 §6.3：只把结构化状态映射为阶段事件；普通文本百分比不是可信进度
            if (lastPendingStatus == null || !lastPendingStatus.equals(status)) {
                lastPendingStatus = status;
                emitPhase(phaseListener, status.toUpperCase(Locale.ROOT),
                        "queued".equals(status) ? "任务排队中" : "供应商生成中");
            }
            // 需求 §7.2：仅当配置了 progress_path 且字段为 0..100 数值时才上报结构化进度；
            // 倒退/越界/类型错误一律退回不定进度，不显示错误数字
            Integer structured = readStructuredProgress(task.getPoll().getProgressPath(), pollBody);
            if (structured != null && (lastProgress == null || structured >= lastProgress)) {
                lastProgress = structured;
                emitPhase(phaseListener, status.toUpperCase(Locale.ROOT),
                        "queued".equals(status) ? "任务排队中" : "供应商生成中",
                        structured, "STRUCTURED_PROVIDER");
            }
            log(spec, "task pending", Map.of("attempt", attempt, "state", status));
        }
        throw fail(ImageTaskState.TIMEOUT, ImageTaskException.Phase.TIMEOUT,
                "生图任务轮询次数达到上限（" + maxAttempts + " 次）");
    }

    // ==================== 结果提取与下载 ====================

    private ImageGenerationResult extractResults(ImageTaskSpec spec, ImageExecutionConfig.ResultConfig result,
                                                 JsonNode pollBody, ImageGenerationRequest request,
                                                 Map<String, String> authHeaders, TaskHttpClient.HostPolicy policy,
                                                 long deadline, CancellationToken token,
                                                 ImagePhaseListener phaseListener)
            throws ImageTaskException {
        JsonNode items = JsonFieldPath.parse(result.getImagesPath()).resolve(pollBody);
        if (!items.isArray() || items.isEmpty()) {
            throw fail(ImageTaskState.RESULT_INVALID, ImageTaskException.Phase.RESULT,
                    "任务完成但未找到图片结果（images_path=" + result.getImagesPath() + "）");
        }
        // QWI-03：images_path 是混合数组时按 filter_path/filter_value 过滤（如 choices[].content[] 里只取 type=image）。
        List<JsonNode> filtered = new ArrayList<>();
        if (result.getFilterPath() != null && !result.getFilterPath().isBlank()) {
            JsonFieldPath filterPath = JsonFieldPath.parse(result.getFilterPath());
            for (JsonNode item : items) {
                String type = JsonFieldPath.normalizeStatus(filterPath.textOrNull(item));
                if (result.getFilterValue() == null || result.getFilterValue().isBlank()
                        || result.getFilterValue().equalsIgnoreCase(type)) {
                    filtered.add(item);
                }
            }
        } else {
            items.forEach(filtered::add);
        }
        if (filtered.isEmpty()) {
            throw fail(ImageTaskState.RESULT_INVALID, ImageTaskException.Phase.RESULT,
                    "任务完成但未找到图片结果（images_path=" + result.getImagesPath() + "）");
        }
        if (filtered.size() > ImageTaskLimits.MAX_IMAGES) {
            logger.warn("Task returned more images than requested; truncating", Map.of(
                    "returned", filtered.size(), "max", ImageTaskLimits.MAX_IMAGES));
        }
        JsonFieldPath urlPath = JsonFieldPath.parse(result.getImageUrlPath() == null
                || result.getImageUrlPath().isBlank() ? "$.url" : result.getImageUrlPath());
        JsonFieldPath b64Path = JsonFieldPath.parse(result.getB64Path() == null
                || result.getB64Path().isBlank() ? "$.b64_json" : result.getB64Path());
        JsonFieldPath mimePath = result.getMimeTypePath() == null || result.getMimeTypePath().isBlank()
                ? null : JsonFieldPath.parse(result.getMimeTypePath());

        Instant expiresAt = null;
        if (result.getExpiresAtPath() != null && !result.getExpiresAtPath().isBlank()) {
            String raw = JsonFieldPath.parse(result.getExpiresAtPath()).textOrNull(pollBody);
            if (raw != null && !raw.isBlank()) {
                expiresAt = parseExpiry(raw);
            }
        }

        List<ImageGenerationResult.ImageOutput> images = new ArrayList<>();
        long batchBytes = 0;
        int limit = Math.min(filtered.size(), Math.max(1, request.effectiveCount()));
        emitPhase(phaseListener, "DOWNLOADING", "正在取回图片");
        for (int index = 0; index < limit; index++) {
            JsonNode item = filtered.get(index);
            String declaredMime = mimePath == null ? null : mimePath.textOrNull(item);
            String url = urlPath.textOrNull(item);
            String b64 = b64Path.textOrNull(item);
            byte[] bytes;
            if (url != null && !url.isBlank()) {
                // 需求 §6.2：URL 图片由服务端在有效期内下载，绝不把临时 URL 写进历史
                bytes = download(url, declaredMime, expiresAt, authHeaders, policy, deadline, token);
            } else if (b64 != null && !b64.isBlank()) {
                bytes = decodeBase64(b64);
            } else {
                throw fail(ImageTaskState.RESULT_INVALID, ImageTaskException.Phase.RESULT,
                        "图片结果既无可下载 URL 也无 Base64 数据（第 " + (index + 1) + " 张）");
            }
            String mime = sniffMime(bytes, declaredMime);
            // 需求 §9.3：批次总字节数硬上限——单张合规但合计超限时整批失败
            batchBytes += bytes.length;
            if (batchBytes > maxBatchTotalBytes) {
                throw fail(ImageTaskState.RESULT_INVALID, ImageTaskException.Phase.RESULT,
                        "批次图片总大小（" + batchBytes + " 字节）超过上限（" + maxBatchTotalBytes
                                + " 字节），按失败处理");
            }
            images.add(new ImageGenerationResult.ImageOutput(mime,
                    java.util.Base64.getEncoder().encodeToString(bytes)));
        }
        if (images.isEmpty()) {
            throw fail(ImageTaskState.RESULT_INVALID, ImageTaskException.Phase.RESULT,
                    "任务完成但无有效图片");
        }
        return new ImageGenerationResult(images, spec.modelName(), null);
    }

    private byte[] download(String url, String declaredMime, Instant expiresAt,
                            Map<String, String> authHeaders, TaskHttpClient.HostPolicy policy,
                            long deadline, CancellationToken token) throws ImageTaskException {
        URI uri;
        try {
            uri = TaskHttpClient.parseUri(url, "图片下载地址");
        } catch (IOException e) {
            throw fail(ImageTaskState.DOWNLOAD_FAILED, ImageTaskException.Phase.DOWNLOAD,
                    "图片下载地址不合法：" + e.getMessage());
        }
        // 需求 §6.2：有过期时间必须在期限前完成；已过期直接失败，不写临时 URL
        if (expiresAt != null && !expiresAt.isAfter(Instant.now())) {
            throw fail(ImageTaskState.DOWNLOAD_FAILED, ImageTaskException.Phase.DOWNLOAD,
                    "图片链接已过期，未能及时取回");
        }
        long downloadDeadline = expiresAt == null ? deadline
                : Math.min(deadline, expiresAt.toEpochMilli());
        log(null, "downloading image", Map.of("host", String.valueOf(uri.getHost())));
        // 需求 §9.3：重试只覆盖幂等的下载 GET；提交 POST 绝不在这里出现
        for (int attempt = 1; attempt <= ImageTaskLimits.MAX_DOWNLOAD_ATTEMPTS; attempt++) {
            try {
                TaskHttpClient.HttpResult result = http.get(uri, authHeaders, policy,
                        MAX_IMAGE_BYTES, downloadDeadline, token);
                if (result.status() >= 200 && result.status() < 300) {
                    return result.body();
                }
                // 429/5xx 可按有限退避重试；其余状态码重试没有意义
                if ((result.status() == 429 || result.status() >= 500)
                        && attempt < ImageTaskLimits.MAX_DOWNLOAD_ATTEMPTS) {
                    sleepDownloadBackoff(downloadDeadline, attempt, token);
                    continue;
                }
                throw fail(ImageTaskState.DOWNLOAD_FAILED, ImageTaskException.Phase.DOWNLOAD,
                        "图片下载失败（HTTP " + result.status() + "）");
            } catch (ImageTaskException e) {
                throw e;
            } catch (java.util.concurrent.CancellationException e) {
                throw cancelled();
            } catch (IOException e) {
                if (attempt < ImageTaskLimits.MAX_DOWNLOAD_ATTEMPTS) {
                    sleepDownloadBackoff(downloadDeadline, attempt, token);
                    continue;
                }
                throw fail(ImageTaskState.DOWNLOAD_FAILED, ImageTaskException.Phase.DOWNLOAD,
                        "图片下载失败：" + categoryOf(e));
            }
        }
        throw fail(ImageTaskState.DOWNLOAD_FAILED, ImageTaskException.Phase.DOWNLOAD,
                "图片下载失败：重试次数已用尽");
    }

    /** 下载重试退避：指数退避且必须落在下载截止时间内，可被取消唤醒。 */
    private void sleepDownloadBackoff(long deadline, int attempt, CancellationToken token)
            throws ImageTaskException {
        long wait = Math.min(500L * (1L << Math.min(attempt, 4)),
                ImageTaskLimits.MAX_DOWNLOAD_RETRY_BACKOFF_MS);
        long now = System.currentTimeMillis();
        if (now >= deadline) {
            throw fail(ImageTaskState.DOWNLOAD_FAILED, ImageTaskException.Phase.DOWNLOAD,
                    "图片下载截止时间已到，停止重试");
        }
        sleepCancellable(Math.min(wait, deadline - now), token);
    }

    private static byte[] decodeBase64(String b64) throws ImageTaskException {
        try {
            String normalized = b64.contains(",") && b64.trim().startsWith("data:")
                    ? b64.substring(b64.indexOf(',') + 1) : b64;
            byte[] bytes = java.util.Base64.getDecoder().decode(normalized.trim());
            if (bytes.length == 0) throw new IllegalArgumentException("empty");
            return bytes;
        } catch (Exception e) {
            throw fail(ImageTaskState.RESULT_INVALID, ImageTaskException.Phase.RESULT,
                    "图片 Base64 数据解码失败");
        }
    }

    /**
     * MIME/魔数双重判定（需求 §6.2/§11.3）：声明 MIME 可信须通过魔数校验；
     * 未声明或对不上时按 PNG/JPEG/GIF/WEBP 魔数嗅探；全部不匹配按协议错误处理。
     */
    private static String sniffMime(byte[] bytes, String declaredMime) throws ImageTaskException {
        if (declaredMime != null && !declaredMime.isBlank()) {
            String normalized = declaredMime.trim().toLowerCase(Locale.ROOT);
            if (GeneratedImageStore.matchesFormat(bytes, normalized)) return normalized;
        }
        for (String mime : List.of("image/png", "image/jpeg", "image/gif", "image/webp")) {
            if (GeneratedImageStore.matchesFormat(bytes, mime)) return mime;
        }
        throw fail(ImageTaskState.RESULT_INVALID, ImageTaskException.Phase.RESULT,
                "下载内容不是受支持的图片格式（PNG/JPEG/GIF/WEBP）");
    }

    private static Instant parseExpiry(String raw) throws ImageTaskException {
        try {
            return Instant.parse(raw.trim());
        } catch (DateTimeParseException ignored) {
            // 尝试带时区偏移的 ISO 时间
        }
        try {
            return OffsetDateTime.parse(raw.trim()).toInstant();
        } catch (DateTimeParseException ignored) {
            // 尝试无时区的本地时间
        }
        try {
            return LocalDateTime.parse(raw.trim()).atZone(ZoneId.systemDefault()).toInstant();
        } catch (DateTimeParseException e) {
            throw fail(ImageTaskState.RESULT_INVALID, ImageTaskException.Phase.RESULT,
                    "图片过期时间格式无法解析，为避免展示失效图片按失败处理");
        }
    }

    // ==================== 辅助 ====================

    private URI resolveEndpoint(String base, String pathOrUrl, String label) throws ImageTaskException {
        if (pathOrUrl == null || pathOrUrl.isBlank()) {
            throw fail(ImageTaskState.SUBMIT_FAILED, ImageTaskException.Phase.SUBMIT,
                    label + "不能为空");
        }
        String trimmed = pathOrUrl.trim();
        URI uri;
        try {
            if (trimmed.startsWith("http://") || trimmed.startsWith("https://")) {
                uri = TaskHttpClient.parseUri(trimmed, label);
            } else {
                uri = TaskHttpClient.parseUri(joinUrl(base, trimmed), label);
            }
        } catch (IOException e) {
            throw fail(ImageTaskState.SUBMIT_FAILED, ImageTaskException.Phase.SUBMIT,
                    label + "不合法：" + e.getMessage());
        }
        return uri;
    }

    private static String joinUrl(String base, String path) {
        String b = base == null ? "" : base.trim();
        while (b.endsWith("/")) b = b.substring(0, b.length() - 1);
        return b + path;
    }

    private static void collectHost(String urlOrBase, Set<String> hosts) {
        if (urlOrBase == null || urlOrBase.isBlank()) return;
        try {
            URI uri = TaskHttpClient.parseUri(urlOrBase, "地址");
            String host = uri.getHost();
            if (host != null) hosts.add(host.toLowerCase(Locale.ROOT));
        } catch (IOException e) {
            // 交由运行时 parseUri 统一报错；这里只尽力收集
        }
    }

    /** 主机解析结果是否包含回环/私网等受限地址（管理员显式配置的本地 Provider 场景）。 */
    private static boolean resolvesRestricted(String host) {
        try {
            com.zl.ai.gladosclaw.security.SsrfGuard.resolveAndValidate(host);
            return false;
        } catch (Exception e) {
            return true;
        }
    }

    private static String path(String pathExpression, JsonNode root) {
        return JsonFieldPath.parse(pathExpression).textOrNull(root);
    }

    private static JsonNode parseBody(byte[] body, String label) throws ImageTaskException {
        try {
            return MAPPER.readTree(body);
        } catch (Exception e) {
            throw fail(ImageTaskState.POLL_FAILED, ImageTaskException.Phase.POLL,
                    label + "不是合法 JSON");
        }
    }

    private static boolean containsNormalized(List<String> statuses, String status) {
        for (String candidate : statuses) {
            if (JsonFieldPath.normalizeStatus(candidate).equals(status)) return true;
        }
        return false;
    }

    private String describeTaskFailure(ImageExecutionConfig.ResultConfig result, JsonNode pollBody) {
        String message = result.getErrorPath() == null || result.getErrorPath().isBlank()
                ? null : path(result.getErrorPath(), pollBody);
        // 需求 §9.2：上游错误摘录必经脱敏限长，不回灌原始 payload
        String excerpt = message == null ? "" : ProviderLogSanitizer.safeExcerpt(message, 200);
        return excerpt.isBlank() ? "生图任务在供应商侧失败" : "生图任务失败：" + excerpt;
    }

    private static void emitPhase(ImagePhaseListener listener, String phase, String label) {
        if (listener != null) listener.onPhase(phase, label);
    }

    /** 携带结构化进度的阶段上报；progress 为 null 时退回不定进度语义（§5.3/§7.2）。 */
    private static void emitPhase(ImagePhaseListener listener, String phase, String label,
                                  Integer progress, String progressSource) {
        if (listener != null) listener.onPhase(phase, label, progress, progressSource);
    }

    /**
     * 读取结构化进度（需求 §7.2）：仅接受 0..100 的数值字段；
     * 未配置路径、字段缺失、类型错误或越界一律返回 null（退回不定进度）。
     */
    private static Integer readStructuredProgress(String progressPath, JsonNode pollBody) {
        if (progressPath == null || progressPath.isBlank() || pollBody == null) return null;
        try {
            JsonNode node = JsonFieldPath.parse(progressPath).resolve(pollBody);
            if (node == null || node.isMissingNode() || node.isNull() || !node.isNumber()) return null;
            double value = node.asDouble();
            if (value < 0 || value > 100) return null;
            return (int) Math.floor(value);
        } catch (IllegalArgumentException badPath) {
            return null;
        }
    }

    private static long backoffMs(long intervalMs, int attempt) {
        long backoff = intervalMs * (1L << Math.min(attempt, 5));
        return Math.min(backoff, ImageTaskLimits.MAX_POLL_RETRY_BACKOFF_MS);
    }

    /** 可取消等待：取消立即唤醒，不必等满间隔。 */
    private void sleepCancellable(long ms, CancellationToken token) throws ImageTaskException {
        if (token != null && token.isCancelled()) throw cancelled();
        CountDownLatch latch = new CountDownLatch(1);
        CancellationToken.Registration registration =
                token == null ? null : token.onCancel(latch::countDown);
        try {
            if (!latch.await(ms, TimeUnit.MILLISECONDS) && token != null && token.isCancelled()) {
                throw cancelled();
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw cancelled();
        } finally {
            if (registration != null) registration.close();
        }
    }

    private static ImageTaskException cancelled() {
        return new ImageTaskException(ImageTaskState.CANCELLED, ImageTaskException.Phase.CANCELLED,
                "生图任务已被用户取消");
    }

    private static ImageTaskException fail(ImageTaskState state, ImageTaskException.Phase phase,
                                           String message) {
        return new ImageTaskException(state, phase, message);
    }

    private static String categoryOf(Exception e) {
        String raw = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
        String category = ProviderLogSanitizer.errorCategory(raw);
        String excerpt = ProviderLogSanitizer.safeExcerpt(raw, 160);
        return category + "：" + excerpt;
    }

    private void log(ImageTaskSpec spec, String event, Map<String, Object> fields) {
        Map<String, Object> all = new LinkedHashMap<>(fields);
        if (spec != null && spec.correlationId() != null) all.put("request_id", spec.correlationId());
        logger.info(event, all);
    }
}
