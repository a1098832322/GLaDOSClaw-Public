package com.zl.ai.gladosclaw.providers.videotask;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.zl.ai.gladosclaw.config.ImageExecutionConfig;
import com.zl.ai.gladosclaw.logger.GladosClawLogger;
import com.zl.ai.gladosclaw.providers.ImagePhaseListener;
import com.zl.ai.gladosclaw.providers.ProviderLogSanitizer;
import com.zl.ai.gladosclaw.providers.VideoGenerationRequest;
import com.zl.ai.gladosclaw.providers.VideoGenerationResult;
import com.zl.ai.gladosclaw.providers.imagetask.ImageTaskException;
import com.zl.ai.gladosclaw.providers.imagetask.ImageTaskGate;
import com.zl.ai.gladosclaw.providers.imagetask.ImageTaskLimits;
import com.zl.ai.gladosclaw.providers.imagetask.ImageTaskSpec;
import com.zl.ai.gladosclaw.providers.imagetask.ImageTaskState;
import com.zl.ai.gladosclaw.providers.imagetask.JsonFieldPath;
import com.zl.ai.gladosclaw.providers.imagetask.PollUrlTemplate;
import com.zl.ai.gladosclaw.providers.imagetask.TaskHttpClient;
import com.zl.ai.gladosclaw.runtime.CancellationToken;
import com.zl.ai.gladosclaw.tools.GeneratedVideoStore;

import java.io.IOException;
import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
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
 * 声明式异步视频生成任务执行内核（需求 VGI-05 / D2）。
 *
 * <p>复用生图异步任务引擎的同一套基础设施（{@link TaskHttpClient} 安全客户端、
 * {@link ImageTaskGate} 并发闸门、{@link ImageTaskLimits} 资源上限、{@link JsonFieldPath}
 * 字段路径、{@link PollUrlTemplate} 轮询模板、{@link ImageTaskSpec} 快照），
 * 提交/轮询与生图同构；差异只在<b>结果提取</b>：视频成功态取
 * {@code output.video_url}（单段视频）+ {@code output.usage}，并在任务成功后的
 * 24h 有效期内<b>立即下载</b>（绝不只存临时 URL），经 MP4 魔数校验后返回。</p>
 *
 * <p>阿里云百炼视频 API 只支持异步（{@code X-DashScope-Async: enable} 必选），
 * 因此视频没有同步路径，比生图更简单。</p>
 */
public class VideoTaskEngine {

    private static final GladosClawLogger logger = GladosClawLogger.getLogger("agent.video.task");
    private static final ObjectMapper MAPPER = new ObjectMapper();

    /** 单段视频下载大小上限：与 {@link GeneratedVideoStore#MAX_BYTES} 对齐（需求 VGI-04）。 */
    private static final long MAX_VIDEO_BYTES = GeneratedVideoStore.MAX_BYTES;
    /** 轮询 JSON 响应上限。 */
    private static final long MAX_POLL_BODY_BYTES = 512 * 1024;

    /** 视频结果的 video_url 字段路径（阿里云百炼视频合成响应，调研 §2.1）。 */
    private static final String VIDEO_URL_PATH = "$.output.video_url";
    /** usage 字段路径（MiniMax 的 image_count 等计量，调研 §2.3.6）。 */
    private static final String USAGE_PATH = "$.output.usage";

    private final TaskHttpClient http;
    private final ImageTaskGate gate;

    public VideoTaskEngine() {
        this(new TaskHttpClient(), ImageTaskGate.shared());
    }

    /** 测试注入。 */
    VideoTaskEngine(TaskHttpClient http) {
        this(http, ImageTaskGate.shared());
    }

    VideoTaskEngine(TaskHttpClient http, ImageTaskGate gate) {
        this.http = http;
        this.gate = gate;
    }

    /**
     * 执行一次异步视频生成，阻塞到拿到最终视频或进入失败终态。
     *
     * @param spec          视频模型/异步配置快照（{@code video_execution}）
     * @param baseSubmitBody 请求构建器产出的提交 JSON 体（本方法深拷贝后注入异步字段）
     * @throws ImageTaskException 阶段化失败；{@code afterSubmission()} 为 true 时调用方不得换模型重试
     */
    public VideoGenerationResult execute(ImageTaskSpec spec, ObjectNode baseSubmitBody,
                                         VideoGenerationRequest request, CancellationToken token,
                                         ImagePhaseListener phaseListener)
            throws ImageTaskException {
        ImageExecutionConfig.AsyncTaskConfig task = spec.execution() == null
                ? null : spec.execution().getAsyncTask();
        if (spec.execution() == null || !spec.execution().isAsync() || task == null) {
            throw fail(ImageTaskState.SUBMIT_FAILED, ImageTaskException.Phase.SUBMIT,
                    "视频模型未配置有效的异步任务配置（video_execution）");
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

    /**
     * Recover an existing provider task. This path deliberately skips submit and only
     * uses the configured poll endpoint plus the persisted provider task ID.
     */
    public VideoGenerationResult recover(ImageTaskSpec spec, String providerTaskId,
                                         VideoGenerationRequest request, CancellationToken token,
                                         ImagePhaseListener phaseListener) throws ImageTaskException {
        if (spec == null || spec.execution() == null || !spec.execution().isAsync()
                || spec.execution().getAsyncTask() == null) {
            throw fail(ImageTaskState.POLL_FAILED, ImageTaskException.Phase.POLL,
                    "视频模型未配置有效的异步任务配置（video_execution）");
        }
        if (providerTaskId == null || !providerTaskId.matches("[A-Za-z0-9._~-]{1,256}")) {
            throw fail(ImageTaskState.POLL_FAILED, ImageTaskException.Phase.POLL,
                    "供应商任务 ID 格式无效");
        }
        ImageExecutionConfig.AsyncTaskConfig task = spec.execution().getAsyncTask();
        Set<String> allowedHosts = new HashSet<>();
        String apiBase = spec.apiBase() == null ? "" : spec.apiBase().trim();
        collectHost(apiBase, allowedHosts);
        if (task.getPoll().getPollBaseUrl() != null && !task.getPoll().getPollBaseUrl().isBlank()) {
            collectHost(task.getPoll().getPollBaseUrl().trim(), allowedHosts);
        }
        for (String host : task.getExtraAllowedHosts() == null ? List.<String>of() : task.getExtraAllowedHosts()) {
            if (host != null && !host.isBlank()) allowedHosts.add(host.trim().toLowerCase(Locale.ROOT));
        }
        Set<String> privateTrusted = new HashSet<>();
        for (String host : allowedHosts) if (resolvesRestricted(host)) privateTrusted.add(host);
        TaskHttpClient.HostPolicy policy = new TaskHttpClient.HostPolicy(
                allowedHosts, privateTrusted, task.isAllowInsecureHttp());
        Map<String, String> authHeaders = new LinkedHashMap<>();
        if (spec.apiKey() != null && !spec.apiKey().isBlank()) {
            authHeaders.put("Authorization", "Bearer " + spec.apiKey());
        }
        ImageTaskGate.Handle slot;
        try {
            slot = gate.acquire(token);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw cancelled();
        }
        if (!gate.tryRegisterTask(providerTaskId)) {
            slot.close();
            throw fail(ImageTaskState.POLL_FAILED, ImageTaskException.Phase.POLL,
                    "同一供应商任务已有活动恢复者，拒绝并发补查");
        }
        try {
            return pollForResult(spec, task, task.getResponse(), providerTaskId,
                    MAPPER.createObjectNode(), apiBase, request, authHeaders, policy, token, phaseListener);
        } finally {
            gate.releaseTask(providerTaskId);
            slot.close();
        }
    }

    private VideoGenerationResult runTask(ImageTaskSpec spec, ObjectNode baseSubmitBody,
                                          VideoGenerationRequest request, CancellationToken token,
                                          ImagePhaseListener phaseListener)
            throws ImageTaskException {
        ImageExecutionConfig.AsyncTaskConfig task = spec.execution().getAsyncTask();

        // ---- VALIDATING：host 允许集合（与生图引擎同口径，复用 TaskHttpClient 白名单）----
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
            allowedHosts.add(host.trim().toLowerCase(Locale.ROOT));
        }
        Set<String> privateTrusted = new HashSet<>();
        for (String host : allowedHosts) {
            if (resolvesRestricted(host)) privateTrusted.add(host);
        }
        TaskHttpClient.HostPolicy policy =
                new TaskHttpClient.HostPolicy(allowedHosts, privateTrusted, task.isAllowInsecureHttp());

        Map<String, String> authHeaders = new LinkedHashMap<>();
        if (spec.apiKey() != null && !spec.apiKey().isBlank()) {
            authHeaders.put("Authorization", "Bearer " + spec.apiKey());
        }
        Map<String, String> submitHeaders = new LinkedHashMap<>(authHeaders);
        if (task.getSubmit().getAddHeaders() != null) {
            submitHeaders.putAll(task.getSubmit().getAddHeaders());
        }

        // ---- SUBMITTING：仅一次，非幂等 POST 不自动重试 ----
        ObjectNode body;
        try {
            body = baseSubmitBody.deepCopy();
        } catch (Exception e) {
            throw fail(ImageTaskState.SUBMIT_FAILED, ImageTaskException.Phase.SUBMIT, "提交请求体构建失败");
        }
        if (task.getSubmit().getAddJsonFields() != null) {
            task.getSubmit().getAddJsonFields().forEach(body::set);
        }
        byte[] bodyBytes;
        try {
            bodyBytes = MAPPER.writeValueAsBytes(body);
        } catch (Exception e) {
            throw fail(ImageTaskState.SUBMIT_FAILED, ImageTaskException.Phase.SUBMIT, "提交请求体序列化失败");
        }

        URI submitUri = resolveEndpoint(apiBase, task.getSubmit().getPath(), "submit.path");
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
                    "视频任务提交失败：" + categoryOf(e));
        }
        if (submitted.status() < 200 || submitted.status() >= 300) {
            throw fail(ImageTaskState.SUBMIT_FAILED, ImageTaskException.Phase.SUBMIT,
                    "视频任务提交被拒绝（HTTP " + submitted.status() + "）");
        }
        JsonNode submitBody = parseBody(submitted.body(), "提交响应");
        ImageExecutionConfig.ResponseConfig response = task.getResponse();
        String taskId = path(response.getTaskIdPath(), submitBody);
        if (taskId == null || taskId.isBlank()) {
            throw fail(ImageTaskState.SUBMIT_FAILED, ImageTaskException.Phase.SUBMIT,
                    "提交响应未返回任务 ID（task_id_path=" + response.getTaskIdPath() + "）");
        }
        if (!taskId.matches("[A-Za-z0-9._~-]{1,256}")) {
            throw fail(ImageTaskState.POLL_FAILED, ImageTaskException.Phase.POLL,
                    "供应商任务 ID 格式无效，任务可能已提交，请勿直接重新生成");
        }
        String providerRequestId = submitBody.path("request_id").asText(null);
        if (providerRequestId != null && !providerRequestId.matches("[A-Za-z0-9._~-]{1,256}")) {
            providerRequestId = null;
        }
        if (phaseListener != null) {
            try {
                phaseListener.onVideoSubmitted(taskId, providerRequestId, spec.modelId());
            } catch (IOException | RuntimeException e) {
                throw new ImageTaskException(ImageTaskState.PERSISTENCE_FAILED,
                        ImageTaskException.Phase.POLL, "供应商任务已提交，但任务身份保存失败；请勿重新生成", e);
            }
        }
        log(spec, "video task submitted", Map.of("status", submitted.status(),
                "elapsed_ms", System.currentTimeMillis() - startedAt));
        emitPhase(phaseListener, "SUBMITTED", "任务已提交");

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

    private VideoGenerationResult pollForResult(ImageTaskSpec spec, ImageExecutionConfig.AsyncTaskConfig task,
                                                ImageExecutionConfig.ResponseConfig response, String taskId,
                                                JsonNode submitBody, String apiBase,
                                                VideoGenerationRequest request,
                                                Map<String, String> authHeaders, TaskHttpClient.HostPolicy policy,
                                                CancellationToken token, ImagePhaseListener phaseListener)
            throws ImageTaskException {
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

        ImageExecutionConfig.PollConfig poll = task.getPoll();
        long intervalMs = ImageTaskLimits.clampIntervalMs(poll.getIntervalMs());
        long deadline = System.currentTimeMillis() + ImageTaskLimits.clampTimeoutMs(poll.getTimeoutMs());
        int maxAttempts = ImageTaskLimits.clampMaxAttempts(poll.getMaxAttempts());
        JsonFieldPath statusPath = JsonFieldPath.parse(response.effectiveStatusPath());
        JsonNode pollBody = null;
        String lastPendingStatus = null;
        for (int attempt = 1; attempt <= maxAttempts; attempt++) {
            if (System.currentTimeMillis() >= deadline) {
                throw fail(ImageTaskState.TIMEOUT, ImageTaskException.Phase.TIMEOUT,
                        "视频任务轮询超时（" + (attempt - 1) + " 次查询）");
            }
            sleepCancellable(intervalMs, token);
            if (System.currentTimeMillis() >= deadline) {
                throw fail(ImageTaskState.TIMEOUT, ImageTaskException.Phase.TIMEOUT, "视频任务轮询超时");
            }
            TaskHttpClient.HttpResult result;
            try {
                result = http.get(pollUri, authHeaders, policy, MAX_POLL_BODY_BYTES, deadline, token);
            } catch (ImageTaskException e) {
                throw e;
            } catch (java.util.concurrent.CancellationException e) {
                throw cancelled();
            } catch (IOException e) {
                if (attempt == maxAttempts) {
                    throw fail(ImageTaskState.POLL_FAILED, ImageTaskException.Phase.POLL,
                            "任务查询失败：" + categoryOf(e));
                }
                sleepCancellable(backoffMs(intervalMs, attempt), token);
                continue;
            }
            if (result.status() == 429 || result.status() >= 500) {
                if (attempt == maxAttempts) {
                    throw fail(ImageTaskState.POLL_FAILED, ImageTaskException.Phase.POLL,
                            "任务查询持续失败（HTTP " + result.status() + "）");
                }
                sleepCancellable(backoffMs(intervalMs, attempt), token);
                continue;
            }
            if (result.status() < 200 || result.status() >= 300) {
                throw fail(ImageTaskState.POLL_FAILED, ImageTaskException.Phase.POLL,
                        "任务查询被拒绝（HTTP " + result.status() + "），不重试");
            }
            pollBody = parseBody(result.body(), "轮询响应");
            String status = JsonFieldPath.normalizeStatus(statusPath.textOrNull(pollBody));
            if (containsNormalized(poll.getSuccessStatuses(), status)) {
                return extractVideo(spec, pollBody, request, taskId, authHeaders, policy, deadline, token, phaseListener);
            }
            if (containsNormalized(poll.getFailureStatuses(), status)) {
                throw fail(ImageTaskState.TASK_FAILED, ImageTaskException.Phase.TASK,
                        describeTaskFailure(pollBody));
            }
            if (!containsNormalized(poll.getPendingStatuses(), status)) {
                throw fail(ImageTaskState.POLL_FAILED, ImageTaskException.Phase.POLL,
                        "任务返回未知状态，按失败处理");
            }
            if (lastPendingStatus == null || !lastPendingStatus.equals(status)) {
                lastPendingStatus = status;
                emitPhase(phaseListener, status.toUpperCase(Locale.ROOT),
                        "queued".equals(status) ? "任务排队中" : "供应商生成中");
            }
            log(spec, "video task pending", Map.of("attempt", attempt, "state", status));
        }
        throw fail(ImageTaskState.TIMEOUT, ImageTaskException.Phase.TIMEOUT,
                "视频任务轮询次数达到上限（" + maxAttempts + " 次）");
    }

    // ==================== 视频结果提取与下载 ====================

    private VideoGenerationResult extractVideo(ImageTaskSpec spec, JsonNode pollBody,
                                               VideoGenerationRequest request,
                                               String providerTaskId,
                                               Map<String, String> authHeaders, TaskHttpClient.HostPolicy policy,
                                               long deadline, CancellationToken token,
                                               ImagePhaseListener phaseListener)
            throws ImageTaskException {
        String videoUrl = JsonFieldPath.parse(VIDEO_URL_PATH).textOrNull(pollBody);
        if (videoUrl == null || videoUrl.isBlank()) {
            throw fail(ImageTaskState.RESULT_INVALID, ImageTaskException.Phase.RESULT,
                    "视频任务成功但未返回 video_url");
        }
        if (phaseListener != null) {
            try {
                URI resultUri = TaskHttpClient.parseUri(videoUrl, "视频下载地址");
                phaseListener.onVideoResultAvailable(resultUri.getHost(), fingerprint(videoUrl),
                        resultExpiresAt(resultUri));
            } catch (IOException e) {
                throw new ImageTaskException(ImageTaskState.PERSISTENCE_FAILED,
                        ImageTaskException.Phase.RESULT,
                        "视频结果信息保存失败；请勿重新生成", e);
            } catch (RuntimeException e) {
                throw fail(ImageTaskState.RESULT_INVALID, ImageTaskException.Phase.RESULT,
                        "视频下载地址不可用");
            }
        }
        emitPhase(phaseListener, "DOWNLOADING", "正在取回视频");
        byte[] bytes = download(videoUrl, authHeaders, policy, deadline, token, phaseListener);
        String mime = sniffVideoMime(bytes);
        Integer duration = request.getDuration();
        Integer fps = null;
        try {
            fps = com.zl.ai.gladosclaw.providers.VideoRequestBuilder.defaultFps(
                    com.zl.ai.gladosclaw.providers.VideoRequestBuilder.classify(spec.modelId()));
        } catch (IOException ignored) {
            // 模型未知时帧率留空，不阻断主流程
        }
        logUsage(spec, pollBody, providerTaskId);
        var output = new VideoGenerationResult.VideoOutput(mime,
                java.util.Base64.getEncoder().encodeToString(bytes), duration, fps);
        return new VideoGenerationResult(List.of(output), spec.modelName(), null);
    }

    private byte[] download(String url, Map<String, String> authHeaders, TaskHttpClient.HostPolicy policy,
                            long deadline, CancellationToken token, ImagePhaseListener phaseListener)
            throws ImageTaskException {
        URI uri;
        try {
            uri = TaskHttpClient.parseUri(url, "视频下载地址");
        } catch (IOException e) {
            throw fail(ImageTaskState.DOWNLOAD_FAILED, ImageTaskException.Phase.DOWNLOAD,
                    "视频下载地址不合法：" + e.getMessage());
        }
        log(null, "downloading video", Map.of("host", String.valueOf(uri.getHost())));
        for (int attempt = 1; attempt <= ImageTaskLimits.MAX_DOWNLOAD_ATTEMPTS; attempt++) {
            if (token != null && token.isCancelled()) throw cancelled();
            try {
                if (phaseListener != null) {
                    try {
                        phaseListener.onVideoDownloadAttempt(attempt);
                    } catch (IOException e) {
                        throw new ImageTaskException(ImageTaskState.PERSISTENCE_FAILED,
                                ImageTaskException.Phase.DOWNLOAD,
                                "视频下载状态保存失败；请勿重新生成", e);
                    }
                }
                TaskHttpClient.HttpResult result = http.get(uri, authHeaders, policy,
                        MAX_VIDEO_BYTES, deadline, token);
                if (result.status() >= 200 && result.status() < 300) {
                    return result.body();
                }
                if ((result.status() == 429 || result.status() >= 500)
                        && attempt < ImageTaskLimits.MAX_DOWNLOAD_ATTEMPTS) {
                    sleepDownloadBackoff(deadline, attempt, token);
                    continue;
                }
                throw fail(ImageTaskState.DOWNLOAD_FAILED, ImageTaskException.Phase.DOWNLOAD,
                        "视频下载失败（HTTP " + result.status() + "）");
            } catch (ImageTaskException e) {
                throw e;
            } catch (java.util.concurrent.CancellationException e) {
                throw cancelled();
            } catch (IOException e) {
                if (attempt < ImageTaskLimits.MAX_DOWNLOAD_ATTEMPTS) {
                    sleepDownloadBackoff(deadline, attempt, token);
                    continue;
                }
                throw fail(ImageTaskState.DOWNLOAD_FAILED, ImageTaskException.Phase.DOWNLOAD,
                        "视频下载失败：" + categoryOf(e));
            }
        }
        throw fail(ImageTaskState.DOWNLOAD_FAILED, ImageTaskException.Phase.DOWNLOAD,
                "视频下载失败：重试次数已用尽");
    }

    private static String fingerprint(String url) {
        try {
            URI uri = TaskHttpClient.parseUri(url, "视频下载地址");
            String normalized = uri.getScheme().toLowerCase(Locale.ROOT) + "://"
                    + uri.getHost().toLowerCase(Locale.ROOT)
                    + (uri.getPort() > 0 ? ":" + uri.getPort() : "")
                    + (uri.getRawPath() == null ? "" : uri.getRawPath());
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(normalized.getBytes(StandardCharsets.UTF_8));
            StringBuilder out = new StringBuilder(16);
            for (int i = 0; i < 8; i++) out.append(String.format("%02x", digest[i]));
            return out.toString();
        } catch (Exception e) {
            return "unknown";
        }
    }

    private static Long resultExpiresAt(URI uri) {
        String query = uri.getRawQuery();
        if (query == null || query.isBlank()) return null;
        for (String pair : query.split("&")) {
            int equals = pair.indexOf('=');
            String key = equals < 0 ? pair : pair.substring(0, equals);
            if (!key.equalsIgnoreCase("Expires") && !key.equalsIgnoreCase("expires")) continue;
            String value = equals < 0 ? "" : URLDecoder.decode(pair.substring(equals + 1), StandardCharsets.UTF_8);
            try {
                long seconds = Long.parseLong(value);
                return seconds > 0 && seconds < 100_000_000_000L ? seconds * 1000L : seconds;
            } catch (NumberFormatException ignored) {
                return null;
            }
        }
        return null;
    }

    private void sleepDownloadBackoff(long deadline, int attempt, CancellationToken token)
            throws ImageTaskException {
        long wait = Math.min(500L * (1L << Math.min(attempt, 4)),
                ImageTaskLimits.MAX_DOWNLOAD_RETRY_BACKOFF_MS);
        long now = System.currentTimeMillis();
        if (now >= deadline) {
            throw fail(ImageTaskState.DOWNLOAD_FAILED, ImageTaskException.Phase.DOWNLOAD,
                    "视频下载截止时间已到，停止重试");
        }
        sleepCancellable(Math.min(wait, deadline - now), token);
    }

    /** 视频 MIME/魔数判定：仅接受 MP4（ISO BMFF ftyp 盒）。 */
    private static String sniffVideoMime(byte[] bytes) throws ImageTaskException {
        if (GeneratedVideoStore.matchesVideoFormat(bytes, "video/mp4")) return "video/mp4";
        throw fail(ImageTaskState.RESULT_INVALID, ImageTaskException.Phase.RESULT,
                "下载内容不是受支持的视频格式（MP4/H.264）");
    }

    /** 记录视频计量（usage），失败不阻断主流程。 */
    private static void logUsage(ImageTaskSpec spec, JsonNode pollBody, String providerTaskId) {
        JsonNode usage = JsonFieldPath.parse(USAGE_PATH).resolve(pollBody);
        Map<String, Object> fields = new LinkedHashMap<>();
        fields.put("provider", "video");
        fields.put("model", spec == null ? "" : String.valueOf(spec.modelName()));
        fields.put("protocol", "video_async");
        fields.put("provider_task_id", redactId(providerTaskId));
        fields.put("cache_field_path", "$.output.usage.cached_tokens");
        Integer cachedTokens = usage != null && usage.isObject() && usage.has("cached_tokens")
                && usage.get("cached_tokens").canConvertToInt() ? usage.get("cached_tokens").asInt() : null;
        String cacheStatus = cachedTokens == null ? "UNKNOWN" : cachedTokens > 0 ? "HIT" : "MISS";
        fields.put("cache_status", cacheStatus);
        fields.put("cached_tokens", cachedTokens == null ? "unknown" : cachedTokens);
        if (usage != null && usage.isObject()) {
            fields.put("image_count", usage.path("image_count").asInt(0));
            fields.put("video_duration", usage.path("video_duration").asText(""));
            fields.put("video_seconds", usage.path("video_seconds").asText(""));
        }
        logger.info("video usage", fields);
    }

    private static String redactId(String value) {
        if (value == null || value.isBlank()) return "unknown";
        if (value.length() <= 8) return "...";
        return value.substring(0, 4) + "..." + value.substring(value.length() - 4);
    }

    // ==================== 辅助（与生图引擎同口径） ====================

    private URI resolveEndpoint(String base, String pathOrUrl, String label) throws ImageTaskException {
        if (pathOrUrl == null || pathOrUrl.isBlank()) {
            throw fail(ImageTaskState.SUBMIT_FAILED, ImageTaskException.Phase.SUBMIT, label + "不能为空");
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
            // 交由运行时 parseUri 统一报错
        }
    }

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
            throw fail(ImageTaskState.POLL_FAILED, ImageTaskException.Phase.POLL, label + "不是合法 JSON");
        }
    }

    private static boolean containsNormalized(List<String> statuses, String status) {
        for (String candidate : statuses) {
            if (JsonFieldPath.normalizeStatus(candidate).equals(status)) return true;
        }
        return false;
    }

    private String describeTaskFailure(JsonNode pollBody) {
        String message = path("$.output.message", pollBody);
        if (message == null || message.isBlank()) message = path("$.output.code", pollBody);
        String excerpt = message == null ? "" : ProviderLogSanitizer.safeExcerpt(message, 200);
        return excerpt.isBlank() ? "视频任务在供应商侧失败" : "视频任务失败：" + excerpt;
    }

    private static void emitPhase(ImagePhaseListener listener, String phase, String label) {
        if (listener != null) listener.onPhase(phase, label);
    }

    private static long backoffMs(long intervalMs, int attempt) {
        long backoff = intervalMs * (1L << Math.min(attempt, 5));
        return Math.min(backoff, ImageTaskLimits.MAX_POLL_RETRY_BACKOFF_MS);
    }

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
                "视频任务已被用户取消");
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
