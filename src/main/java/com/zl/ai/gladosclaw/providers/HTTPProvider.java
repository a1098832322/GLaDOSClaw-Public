package com.zl.ai.gladosclaw.providers;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.zl.ai.gladosclaw.config.Config;
import com.zl.ai.gladosclaw.logger.GladosClawLogger;
import okhttp3.ConnectionPool;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;

import java.io.IOException;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.ConnectException;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import javax.net.ssl.SSLException;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.OptionalInt;

/**
 * 基于 HTTP 的 LLM Provider 实现。
 * 
 * 支持 OpenAI 兼容的 API 接口，包括但不限于：
 * - OpenAI、Anthropic、OpenRouter
 * - 智谱 AI、阿里云 DashScope
 * - Ollama、Gemini 等本地和云端服务
 * 
 * 核心功能：
 * - 支持流式和非流式对话
 * - 支持工具调用（Tool Calls）
 * - 自动路由不同服务商的 API
 * - 统一的错误处理和日志记录
 */
public class HTTPProvider implements CancellableLLMProvider, ContextWindowAware, AutoCloseable,
        StreamResumeCapability {
    private static final long MAX_RESPONSE_BODY_BYTES = 4L * 1024 * 1024;
    
    private static final GladosClawLogger logger = GladosClawLogger.getLogger("provider");
    private static final ObjectMapper objectMapper = new ObjectMapper();
    private static final MediaType JSON = MediaType.parse("application/json; charset=utf-8");
    
    // 超时配置
    private static final int CONNECT_TIMEOUT_SECONDS = 30;     // 连接超时
    private static final int READ_TIMEOUT_SECONDS = 300;       // 读取超时
    private static final int WRITE_TIMEOUT_SECONDS = 30;       // 写入超时
    
    // 其他常量
    private static final int MAX_ERROR_RESPONSE_LENGTH = 500;  // 错误响应最大长度
    private static final String AUTHORIZATION_PREFIX = "Bearer ";
    
    private final String apiKey;              // API 密鑰
    private final String apiBase;             // API 基础 URL
    private final String name;               // Provider 名称
    private volatile com.zl.ai.gladosclaw.tools.TokenUsageStore usageStore;
    private final ThreadLocal<String> usageSource = ThreadLocal.withInitial(() -> "unknown");
    private final OkHttpClient httpClient;    // HTTP 客户端
    private final LLMProtocolAdapter adapter;
    private final List<String> unsupportedParams;
    private final boolean supportsReasoning;
    private final boolean responsesStateful;
    private final ResponsesConversationState conversationState = new ResponsesConversationState();
    private final ConcurrentHashMap<String, okhttp3.Call> activeCalls = new ConcurrentHashMap<>();
    private final java.util.Set<okhttp3.Call> explicitlyCancelledCalls = ConcurrentHashMap.newKeySet();
    private final ConcurrentHashMap<String, Integer> contextWindows = new ConcurrentHashMap<>();
    /**
     * Gateway 已确认拒绝思考参数的模型路由。
     *
     * <p>缓存随 Provider 实例存活，而 {@code ProviderManager} 每次热重载/模型配置保存
     * 都会重建实例，因此模型能力更新后该缓存自然失效，无需额外清理入口。</p>
     */
    private final java.util.Set<String> reasoningUnsupportedModels = ConcurrentHashMap.newKeySet();

    /**
     * 生命周期锁：使"注册新调用"与"关闭时取消所有调用"互斥（ARCH-P2-03）。
     * 否则 close() 遍历完 activeCalls 之后仍可能有新调用注册进来而逃过取消。
     */
    private final Object lifecycleLock = new Object();

    /** 是否已关闭；关闭后拒绝新请求并保持 close() 幂等。 */
    private volatile boolean closed = false;

    /** 当前实例的最大重试次数。 */
    private final int maxRetries;

    /** 可重试的最大次数（不含首次请求）。 */
    static final int MAX_RETRIES = 5;

    /** 退避基准毫秒数，实际等待按指数增长并叠加抖动。 */
    static final long RETRY_BASE_DELAY_MS = 500L;

    /** 单次退避等待上限，避免上游 Retry-After 让线程长时间挂起。 */
    static final long RETRY_MAX_DELAY_MS = 30_000L;
        
    private final int readTimeoutSeconds;

    // ==================== 流式恢复（需求 §7/§8/§9） ====================
    /** Provider 级流式恢复配置。 */
    private final StreamRecoveryConfig recoveryConfig;
    /** 恢复决策策略（副作用优先）。 */
    private final StreamRecoveryPolicy recoveryPolicy;
    /** 传输方式选择与 HTTP/1.1 回退客户端。 */
    private final StreamTransportSelector transportSelector;
    /** 传输方式短期熔断（跨 turn 保持）。 */
    private final StreamTransportCircuitBreaker transportBreaker = new StreamTransportCircuitBreaker();
    /** 流式恢复指标（按 Provider 名跨实例共享，需求 §12.4）。 */
    private final StreamRecoveryMetrics recoveryMetrics;
    /** 退避等待的可取消登记：runId → 等待闩锁，cancel/close 时立即唤醒。 */
    private final java.util.concurrent.ConcurrentHashMap<String, java.util.concurrent.CountDownLatch>
            pendingWaits = new java.util.concurrent.ConcurrentHashMap<>();

    public HTTPProvider(String apiKey, String apiBase, String name) {
        this(apiKey, apiBase, name, 0);
    }

    public HTTPProvider(String apiKey, String apiBase, String name, int readTimeoutSeconds) {
        this(apiKey, apiBase, name, readTimeoutSeconds, MAX_RETRIES);
    }

    /**
     * 完整构造：可显式指定可重试次数。
     *
     * @param maxRetries 最大重试次数（不含首次请求）；0 表示不重试
     */
    public HTTPProvider(String apiKey, String apiBase, String name, int readTimeoutSeconds,
                        int maxRetries) {
        this(apiKey, apiBase, name, CONNECT_TIMEOUT_SECONDS, readTimeoutSeconds, maxRetries);
    }

    /**
     * 完整构造：允许调用方同时控制连接、读取超时和重试次数。
     *
     * <p>模型连通性探测使用较短超时且不重试，避免一次点击长期占用 Web 请求线程，
     * 也避免用户误以为只发起了一次探测却产生多次上游请求。</p>
     */
    public HTTPProvider(String apiKey, String apiBase, String name, int connectTimeoutSeconds,
                        int readTimeoutSeconds, int maxRetries) {
        this(apiKey, apiBase, name, connectTimeoutSeconds, readTimeoutSeconds, maxRetries,
                StreamRecoveryConfig.defaults());
    }

    /** 生产对话入口：保留默认连接超时及非流式重试上限，注入提供商流式恢复配置。 */
    public HTTPProvider(String apiKey, String apiBase, String name, int readTimeoutSeconds,
                        StreamRecoveryConfig recoveryConfig) {
        this(apiKey, apiBase, name, CONNECT_TIMEOUT_SECONDS, readTimeoutSeconds, MAX_RETRIES,
                recoveryConfig);
    }

    /**
     * 完整构造：额外注入 Provider 级流式恢复配置（需求 §9）。
     *
     * <p>生产调用方（{@code ProviderManager}/{@code AgentRuntime}/CLI）应传
     * {@code ProviderConfig.resolveStreamRecovery()}；探测类调用方传
     * {@link StreamRecoveryConfig#disabled()}，避免一次点击触发多次上游请求。</p>
     */
    public HTTPProvider(String apiKey, String apiBase, String name, int connectTimeoutSeconds,
                        int readTimeoutSeconds, int maxRetries, StreamRecoveryConfig recoveryConfig) {
        this(apiKey, apiBase, name, connectTimeoutSeconds, readTimeoutSeconds, maxRetries, recoveryConfig, null);
    }

    public HTTPProvider(String apiKey, String apiBase, String name, int readTimeoutSeconds,
                        StreamRecoveryConfig recoveryConfig,
                        com.zl.ai.gladosclaw.config.ModelsConfig.ModelDefinition model) {
        this(apiKey, apiBase, name, CONNECT_TIMEOUT_SECONDS, readTimeoutSeconds, MAX_RETRIES, recoveryConfig, model);
    }

    public HTTPProvider(String apiKey, String apiBase, String name, int connectTimeoutSeconds,
                        int readTimeoutSeconds, int maxRetries, StreamRecoveryConfig recoveryConfig,
                        com.zl.ai.gladosclaw.config.ModelsConfig.ModelDefinition model) {
        this.adapter = LLMProtocolAdapterFactory.create(objectMapper, model);
        this.supportsReasoning = model != null && model.isSupportsThinking();
        this.responsesStateful = model != null && model.isResponsesStateful();
        this.unsupportedParams = model == null || model.getUnsupportedParams() == null
                ? List.of() : java.util.Collections.unmodifiableList(new java.util.ArrayList<>(model.getUnsupportedParams()));
        this.maxRetries = Math.max(0, maxRetries);
        this.apiKey = apiKey;
        this.apiBase = apiBase;
        this.name = name != null ? name : "unknown";
        int effectiveConnectTimeout = connectTimeoutSeconds > 0
                ? connectTimeoutSeconds : CONNECT_TIMEOUT_SECONDS;
        this.readTimeoutSeconds = readTimeoutSeconds > 0 ? readTimeoutSeconds : READ_TIMEOUT_SECONDS;
        this.recoveryConfig = recoveryConfig == null
                ? StreamRecoveryConfig.defaults() : recoveryConfig;
        this.recoveryPolicy = new StreamRecoveryPolicy(this.recoveryConfig);
        this.recoveryMetrics = StreamRecoveryMetrics.forProvider(this.name);
        this.transportSelector = new StreamTransportSelector(this.recoveryConfig,
                effectiveConnectTimeout, effectiveStreamReadTimeoutSeconds());
        this.httpClient = transportSelector.buildPrimary();

    }

    public LLMProtocol getChatProtocol() { return adapter.protocol(); }
    public void setTokenUsageStore(com.zl.ai.gladosclaw.tools.TokenUsageStore store) { this.usageStore = store; }
    public void setTokenUsageSource(String source) { this.usageSource.set(source == null || source.isBlank() ? "unknown" : source); }
    public ProtocolCapabilities protocolCapabilities() { return adapter.capabilities(); }

    /** Reuse only an equivalent route snapshot, including parameter capabilities. */
    public boolean matchesRoute(com.zl.ai.gladosclaw.config.ModelsConfig.ModelDefinition model) {
        return model != null && adapter.protocol() == model.getChatProtocol()
                && responsesStateful == model.isResponsesStateful()
                && (adapter.protocol() != LLMProtocol.RESPONSES || supportsReasoning == model.isSupportsThinking())
                && unsupportedParams.equals(model.getUnsupportedParams());
    }

    @Override
    public LLMResponse chatStream(List<Message> messages, List<ToolDefinition> tools, String model,
                                  Map<String, Object> options, StreamCallback callback) {
        if (apiBase == null || apiBase.isEmpty()) {
            throw new IllegalStateException("API base not configured");
        }

        String requestUsageSource = requestUsageSource(options);
        String requestUsageOrigin = requestUsageOrigin(options);
        Map<String, Object> effectiveOptions = optionsForRequest(model, options);
        String runId = runId(options);
        boolean fallbackAttempted = !hasReasoningParameter(options)
                || !hasReasoningParameter(effectiveOptions);
        boolean reasoningDropped = !hasReasoningParameter(effectiveOptions) && hasReasoningParameter(options);
        // 关联 ID 在进入重试循环前定一次：reasoning 回退与流式重连都属于同一次逻辑请求，
        // 复用同一 ID 才能把前后多条日志串起来（需求 §5.1）。
        String requestId = ProviderLogSanitizer.correlationId(effectiveOptions);
        // 需求 §5.1/§7.1：逻辑请求 → 多次物理尝试，各自带 attempt
        StreamRecoveryState recovery = new StreamRecoveryState();
        // 需求 §8.4：HTTP/2 连续本地失败后，后续 turn 直接改用 HTTP/1.1；
        // 需求 §9.2 方案 E：冷却到期放行一次半开探测（探测者用 HTTP/2，其余用 HTTP/1.1）
        boolean probeHttp2 = recoveryConfig.transport() == StreamRecoveryConfig.Transport.AUTO
                && transportBreaker.shouldProbeHttp2();
        boolean useHttp1 = !probeHttp2
                && transportBreaker.preferredTransport(recoveryConfig.transport())
                == StreamRecoveryConfig.Transport.HTTP1;
        String modelCallId = java.util.UUID.randomUUID().toString();
        PreparedRequest prepared = prepareRequest(messages, tools, model, effectiveOptions, true);
        String requestJson = prepared.json();
        for (;;) {
            recovery.recordAttempt();
            String physicalAttemptId = modelCallId + "#" + recovery.attempts();
            // 需求 §6.5：请求日志只保留 provider、model、请求关联 ID、工具数量/名称摘要，
            // 不记录请求体（此前记了前 500 字符，含系统提示词与用户消息）。
            // 注意：Map.of 上限 10 对，新增 configured_transport 后必须用 LinkedHashMap 逐个 put。
            Map<String, Object> requestLog = new LinkedHashMap<>();
            requestLog.put("request_id", requestId);
            requestLog.put("physical_attempt_id", physicalAttemptId);
            requestLog.put("model", model);
            requestLog.put("provider", name);
            requestLog.put("chat_protocol", adapter.protocol().name());
            requestLog.put("attempt", recovery.attempts());
            requestLog.put("configured_transport", recoveryConfig.transport().wireValue());
            requestLog.put("transport", useHttp1 ? "http1" : recoveryConfig.transport().wireValue());
            requestLog.put("messages_count", String.valueOf(messages.size()));
            requestLog.put("tools_count", String.valueOf(tools != null ? tools.size() : 0));
            requestLog.put("tools_digest", ProviderLogSanitizer.toolCatalogDigest(tools));
            requestLog.put("reasoning_fallback", fallbackAttempted);
            logger.info("LLM stream request", requestLog);

            Request request = buildHttpRequest(requestJson, apiKeyOverride(effectiveOptions));
            okhttp3.Call call = registerCall(request, runId, useHttp1);
            long attemptStarted = System.nanoTime();
            long attemptElapsed = -1;
            LLMResponse observedResponse = null;
            if (recovery.totalRetriesDone() > 0) call.timeout().timeout(
                    Math.max(1, recovery.remainingDurationMs(recoveryConfig.maxDurationMs())), TimeUnit.MILLISECONDS);
            try (Response response = call.execute()) {
                // 需求 §6.4：响应头一到就记录实际协商协议（含非 2xx 与随后流中断的场景）。
                // 注意连接在响应头之前失败时拿不到 protocol，此处不会执行，不伪造协议。
                logger.info("LLM stream response protocol", Map.of(
                        "request_id", requestId,
                        "physical_attempt_id", physicalAttemptId,
                        "provider", name,
                        "model", model,
                        "attempt", recovery.attempts(),
                        "configured_transport", recoveryConfig.transport().wireValue(),
                        "transport", useHttp1 ? "http1" : recoveryConfig.transport().wireValue(),
                        "protocol", response.protocol().toString(),
                        "status_code", response.code()));
                if (!response.isSuccessful()) {
                    attemptElapsed = elapsedMillis(attemptStarted);
                    invalidateConversation(prepared);
                    String errorPreview = "";
                    if (response.code() == 400) {
                        errorPreview = readErrorPreviewSafely(response, model);
                    }
                    if (!fallbackAttempted && shouldFallbackReasoning(model, options, response, errorPreview)) {
                        reasoningUnsupportedModels.add(reasoningModelKey(model));
                        effectiveOptions = withoutReasoningParameter(effectiveOptions);
                        prepared = prepareRequest(messages, tools, model, effectiveOptions, true);
                        requestJson = prepared.json();
                        fallbackAttempted = true;
                        reasoningDropped = true;
                        logger.warn("Retrying stream request without unsupported reasoning parameter", Map.of(
                                "model", model, "provider", name, "status_code", response.code()));
                        continue;
                    }
                    // 需求 §7.1：HTTP 层失败同样进入恢复决策（429/5xx/408 可重试，4xx 不可）
                    StreamFailure failure = StreamFailureClassifier.fromHttpStatus(response.code(),
                            errorPreview, StreamProgressSnapshot.empty(), recovery.attempts(),
                            requestId, parseRetryAfterMs(response.header("Retry-After")));
                    if (recoverStream(failure, recovery, callback, call, runId, model, requestId, useHttp1)) {
                        useHttp1 = useHttp1 || recovery.transportFallbackUsed();
                        continue;
                    }
                    // 需求 §7.3：退避等待期间被 cancel/close 打断时，用户看到的是"已取消"，
                    // 而不是一个无关的上游状态码
                    if (isExplicitCancellation(call, null)) {
                        throw new LLMException("LLM request cancelled", "LLM_CANCELLED");
                    }
                    throw httpFailure(response, errorPreview, model);
                }
                observeContextWindow(response, model);
                transportBreaker.recordSuccess(transportKey(useHttp1));
                recoveryMetrics.recordTransportOutcome(transportKey(useHttp1), true);
                LLMResponse result;
                try {
                    result = adapter.parseStreamResponse(response.body().source(), callback, requestId, physicalAttemptId);
                } catch (IOException parseFailure) {
                    attemptElapsed = elapsedMillis(attemptStarted);
                    invalidateConversation(prepared);
                    Map<String, Object> failureFields = new LinkedHashMap<>();
                    failureFields.put("request_id", requestId);
                    failureFields.put("physical_attempt_id", physicalAttemptId);
                    failureFields.put("error_type", parseFailure.getClass().getSimpleName());
                    failureFields.put("thread_interrupted", Thread.currentThread().isInterrupted());
                    failureFields.put("call_is_cancelled", call.isCanceled());
                    if (parseFailure instanceof LLMStreamException typed) {
                        failureFields.put("error_kind", typed.kind().name());
                        if (typed.providerCode() != null) failureFields.put("provider_code", typed.providerCode());
                        if (typed.providerType() != null) failureFields.put("provider_type", typed.providerType());
                        if (typed.errorSummary() != null) {
                            failureFields.put("error_summary", ProviderLogSanitizer.safeErrorSummary(typed.errorSummary()));
                        }
                    }
                    logger.warn("LLM stream attempt failed", failureFields);
                    if (isExplicitCancellation(call, parseFailure)) {
                        logger.info("LLM stream request cancelled", Map.of(
                                "model", model, "provider", name,
                                "error", parseFailure.getMessage() != null
                                        ? parseFailure.getMessage() : parseFailure.getClass().getSimpleName()
                        ));
                        throw new LLMException("LLM request cancelled", parseFailure, "LLM_CANCELLED");
                    }
                    StreamFailure failure = classifyStreamFailure(parseFailure, recovery.attempts(), requestId);
                    if (recoverStream(failure, recovery, callback, call, runId, model, requestId, useHttp1)) {
                        useHttp1 = useHttp1 || recovery.transportFallbackUsed();
                        continue;
                    }
                    // 需求 §7.3：同 HTTP 分支——退避期间被取消不应报成上游失败
                    if (isExplicitCancellation(call, parseFailure)) {
                        throw new LLMException("LLM request cancelled", parseFailure, "LLM_CANCELLED");
                    }
                    throw streamFailure(parseFailure, model);
                }
                logger.info("LLM stream response completed", Map.of(
                        "physical_attempt_id", physicalAttemptId,
                        "model", model, "provider", name,
                        "attempt", recovery.attempts(),
                        "retry_count", recovery.retriesDone(),
                        "elapsed_ms", recovery.elapsedMs(),
                        "totalTokens", result.getUsage() != null
                                ? String.valueOf(result.getUsage().getTotalTokens()) : "none"
                ));
                if (recovery.totalRetriesDone() > 0) {
                    recoveryMetrics.recordRetrySuccess(recovery.attempts());
                    recoveryMetrics.recordRecoveryLatency(recovery.elapsedMs());
                }
                if (reasoningDropped) markReasoningDegraded(result);
                observedResponse = result;
                attemptElapsed = elapsedMillis(attemptStarted);
                commitConversation(prepared, result, model);
                return result;
            } catch (IOException e) {
                attemptElapsed = elapsedMillis(attemptStarted);
                invalidateConversation(prepared);
                boolean cancelled = isExplicitCancellation(call, e);
                if (cancelled) {
                    logger.info("LLM stream request cancelled", Map.of(
                            "model", model, "provider", name,
                            "attempt", recovery.attempts()));
                    throw new LLMException("LLM request cancelled", e, "LLM_CANCELLED");
                }
                // 需求 §6.2/§6.4：本地传输层失败按传输错误分类，可重试且可触发 HTTP/1.1 回退
                StreamFailure failure = StreamFailureClassifier.fromTransport(e, StreamProgressSnapshot.empty(),
                        recovery.attempts(), requestId);
                if (recoverStream(failure, recovery, callback, call, runId, model, requestId, useHttp1)) {
                    useHttp1 = useHttp1 || recovery.transportFallbackUsed();
                    continue;
                }
                logger.error("LLM stream HTTP error", failure.diagnosticFields());
                throw networkFailure(e);
            } finally {
                recordUsageSafely(observedResponse, model, requestId, modelCallId, physicalAttemptId,
                        attemptElapsed >= 0 ? attemptElapsed : elapsedMillis(attemptStarted), requestUsageSource, requestUsageOrigin);
                synchronized (lifecycleLock) {
                    if (runId != null) activeCalls.remove(runId, call);
                    explicitlyCancelledCalls.remove(call);
                }
            }
        }
    }

    /** 把解析失败分类为结构化失败：结构化异常直接用，其余按传输错误处理。 */
    private static StreamFailure classifyStreamFailure(IOException parseFailure, int attempt, String requestId) {
        if (parseFailure instanceof LLMStreamException typed) {
            return StreamFailureClassifier.fromStreamException(typed, attempt, requestId);
        }
        logger.warn("Untyped transport failure escaped parser", Map.of(
                "request_id", requestId, "attempt", attempt,
                "error_type", parseFailure.getClass().getSimpleName()));
        return StreamFailureClassifier.fromTransport(parseFailure, StreamProgressSnapshot.empty(),
                attempt, requestId);
    }

    /**
     * 流式恢复决策与执行（需求 §7.1/§7.2/§7.3/§8.2）。
     *
     * @return true 表示已按决策安排好下一次尝试（调用方应 continue 重发）；
     *         false 表示不得重试（调用方按原失败路径抛出）
     */
    private boolean recoverStream(StreamFailure failure, StreamRecoveryState recovery,
                                  StreamCallback callback, okhttp3.Call call, String runId,
                                  String model, String requestId, boolean useHttp1) {
        boolean network = StreamRecoveryPolicy.isNetworkFailure(failure);
        long nextDelay = network
                ? recoveryConfig.networkBackoff().delayFor(recovery.networkRetriesDone() + 1, null)
                : recoveryConfig.backoff().delayFor(recovery.retriesDone() + 1, failure.retryAfterMs());
        StreamRecoveryPolicy.Action action = recoveryPolicy.decide(failure, recovery, nextDelay);
        Map<String, Object> base = new java.util.LinkedHashMap<>(failure.diagnosticFields());
        base.put("model", model);
        base.put("provider", name);
        base.put("request_id", requestId);
        base.put("retry_count", recovery.retriesDone());

        switch (action) {
            case GIVE_UP_TOOL_AMBIGUOUS -> {
                // 需求 §7.8：工具调用是最高优先级保护边界，宁可人工确认
                recoveryMetrics.recordToolAmbiguous();
                logger.error("LLM stream recovery blocked by tool call", base);
                return false;
            }
            case GIVE_UP_PARTIAL -> {
                // 需求 §7.4：保留已输出内容，交给上层进入部分中断流程
                recoveryMetrics.recordPartialInterrupted();
                logger.warn("LLM stream recovery blocked after output", base);
                return false;
            }
            case GIVE_UP_DISABLED -> {
                logger.warn("LLM stream recovery disabled by provider config", base);
                return false;
            }
            case GIVE_UP_SAFE -> {
                recoveryMetrics.recordRetryExhausted(failure.kind().name());
                logger.warn("LLM stream retry exhausted", base);
                return false;
            }
            case FALLBACK_TRANSPORT -> {
                if (!transportSelector.fallbackAvailable()) return false;
                transportBreaker.recordTransportFailure(transportKey(useHttp1));
                recoveryMetrics.recordTransportFallback("http2", "http1");
                recovery.recordTransportFallback();
                // 需求 §7.2：回退也是一次重试，必须消耗重试预算，否则次数上限形同虚设
                if (network) recovery.recordNetworkRetry(nextDelay);
                else recovery.recordRetry(nextDelay);
                StreamTransportSelector.evictConnections(httpClient);
                logger.warn("LLM stream transport fallback", base);
                notifyRetry(callback, failure, recovery, nextDelay, "transport_fallback");
                return awaitRetryDelay(nextDelay, runId, model, call)
                        && recovery.remainingDurationMs(recoveryConfig.maxDurationMs()) > 0;
            }
            case RETRY -> {
                recoveryMetrics.recordRetry(failure.kind().name());
                // 需求 §7.2：记录已消耗的重试次数与等待时间，供下一次决策判断预算
                if (network) recovery.recordNetworkRetry(nextDelay);
                else recovery.recordRetry(nextDelay);
                if (failure.failureOrigin().equals(StreamProgressSnapshot.ORIGIN_LOCAL_TRANSPORT)) {
                    transportBreaker.recordTransportFailure(transportKey(useHttp1));
                    recoveryMetrics.recordTransportOutcome(transportKey(useHttp1), false);
                }
                logger.warn("LLM stream retry scheduled", base);
                notifyRetry(callback, failure, recovery, nextDelay, failure.kind().name().toLowerCase(java.util.Locale.ROOT));
                return awaitRetryDelay(nextDelay, runId, model, call)
                        && recovery.remainingDurationMs(recoveryConfig.maxDurationMs()) > 0;
            }
        }
        return false;
    }

    /** 向前端发送"连接波动，正在重试 x/y"状态（需求 §11.1）。 */
    private void notifyRetry(StreamCallback callback, StreamFailure failure,
                             StreamRecoveryState recovery, long delayMs, String reason) {
        if (!(callback instanceof LLMProvider.EnhancedStreamCallback enhanced)) return;
        boolean network = StreamRecoveryPolicy.isNetworkFailure(failure);
        StreamEvent event = StreamEvent.streamRetry(network ? recovery.networkRetriesDone() : recovery.retriesDone(),
                network ? recoveryConfig.networkMaxRetries() : recoveryConfig.maxRetries(),
                delayMs, reason, failure.kind().name());
        event.getMetadata().put("resetThinking", failure.thinkingEmittedOnly());
        enhanced.onEvent(event);
    }

    /**
     * 可取消的退避等待（需求 §7.3）：用户停止、Provider 关闭或线程中断都会立即结束。
     *
     * @return true 表示等待结束且未取消；false 表示已取消（调用方应停止重试）
     */
    private boolean awaitRetryDelay(long delayMs, String runId, String model, okhttp3.Call call) {
        java.util.concurrent.CountDownLatch latch = new java.util.concurrent.CountDownLatch(1);
        if (runId != null) pendingWaits.put(runId, latch);
        try {
            // 登记后复查，覆盖取消发生在重试通知或闩锁登记之前的窗口。
            if (closed || call.isCanceled()) return false;
            if (runId != null) {
                boolean cancelledSignal = latch.await(Math.max(0, delayMs), TimeUnit.MILLISECONDS);
                if (cancelledSignal) {
                    logger.info("LLM stream retry cancelled", Map.of(
                            "provider", name, "model", model, "run_id", runId));
                    return false;
                }
                return !closed && !call.isCanceled();
            }
            // 没有 runId 时无法被 cancel() 定向唤醒：按片等待，保证 close() 能及时生效
            long remaining = Math.max(0, delayMs);
            long slice = 200L;
            while (remaining > 0) {
                if (closed || call.isCanceled()) return false;
                long wait = Math.min(slice, remaining);
                if (latch.await(wait, TimeUnit.MILLISECONDS)) {
                    logger.info("LLM stream retry cancelled", Map.of("provider", name, "model", model));
                    return false;
                }
                remaining -= wait;
            }
            return !closed && !call.isCanceled();
        } catch (InterruptedException e) {
            // 线程中断不得被吞掉（需求 §7.3）
            Thread.currentThread().interrupt();
            return false;
        } finally {
            if (runId != null) pendingWaits.remove(runId, latch);
        }
    }

    private static String transportKey(boolean useHttp1) {
        return useHttp1 ? "http1" : "http2";
    }
    
    @Override
    public LLMResponse chat(List<Message> messages, List<ToolDefinition> tools, String model, 
                           Map<String, Object> options) {
        if (apiBase == null || apiBase.isEmpty()) {
            throw new IllegalStateException("API base not configured");
        }
        
        String requestUsageSource = requestUsageSource(options);
        String requestUsageOrigin = requestUsageOrigin(options);
        Map<String, Object> effectiveOptions = optionsForRequest(model, options);
        boolean fallbackAttempted = !hasReasoningParameter(options)
                || !hasReasoningParameter(effectiveOptions);
        boolean reasoningDropped = !hasReasoningParameter(effectiveOptions) && hasReasoningParameter(options);
        PreparedRequest prepared = prepareRequest(messages, tools, model, effectiveOptions, false);
        String requestJson = prepared.json();
        
        String requestId = ProviderLogSanitizer.correlationId(effectiveOptions);
        String modelCallId = java.util.UUID.randomUUID().toString();
        logger.debug("LLM request", Map.of(
                "request_id", requestId,
                "model", model,
                "provider", name,
                "chat_protocol", adapter.protocol().name(),
                "messages_count", messages.size(),
                "tools_count", tools != null ? tools.size() : 0,
                "request_length", requestJson.length()
        ));
        
        // 构建并执行 HTTP 请求（带安全重试）
        String runId = runId(options);
        Request request = buildHttpRequest(requestJson, apiKeyOverride(effectiveOptions));

        int businessRetries = 0;
        int networkRetries = 0;
        long startedAt = System.nanoTime();
        for (int attempt = 0; ; attempt++) {
            okhttp3.Call call = registerCall(request, runId);
            String physicalAttemptId = modelCallId + "#" + (attempt + 1);
            long attemptStarted = System.nanoTime();
            long attemptElapsed = -1;
            LLMResponse observedResponse = null;
            if (businessRetries + networkRetries > 0) call.timeout().timeout(
                    Math.max(1, recoveryConfig.maxDurationMs() - elapsedMillis(startedAt)), TimeUnit.MILLISECONDS);
            try (Response response = call.execute()) {
                observeContextWindow(response, model);

                if (!response.isSuccessful()) {
                    attemptElapsed = elapsedMillis(attemptStarted);
                    invalidateConversation(prepared);
                    String errorPreview = readErrorPreviewSafely(response, model);
                    if (!fallbackAttempted && shouldFallbackReasoning(model, options, response, errorPreview)) {
                        reasoningUnsupportedModels.add(reasoningModelKey(model));
                        effectiveOptions = withoutReasoningParameter(effectiveOptions);
                        prepared = prepareRequest(messages, tools, model, effectiveOptions, false);
                        requestJson = prepared.json();
                        request = buildHttpRequest(requestJson, apiKeyOverride(effectiveOptions));
                        fallbackAttempted = true;
                        reasoningDropped = true;
                        logger.warn("Retrying request without unsupported reasoning parameter", Map.of(
                                "model", model, "provider", name, "status_code", response.code()));
                        continue;
                    }
                    if (shouldRetry(response.code()) && businessRetries < maxRetries) {
                        long delay = retryDelayMs(response, businessRetries);
                        if (elapsedMillis(startedAt) + delay >= recoveryConfig.maxDurationMs()) {
                            throw httpFailure(response, errorPreview, model);
                        }
                        businessRetries++;
                        logger.warn("Retrying LLM request after retryable status", Map.of(
                                "model", model, "provider", name,
                                "status_code", response.code(),
                                "attempt", attempt + 1,
                                "delay_ms", delay));
                        if (!awaitRetryDelay(delay, runId, model, call)) {
                            throw new LLMException("LLM request cancelled", "LLM_CANCELLED");
                        }
                        continue;
                    }
                    if (errorPreview.isBlank()) errorPreview = readErrorPreviewSafely(response, model);
                    throw httpFailure(response, errorPreview, model);
                }

                String responseBody = readResponseBodyLimited(response);
                try {
                    LLMResponse parsed = adapter.parseResponse(responseBody);
                    if (reasoningDropped) markReasoningDegraded(parsed);
                    observedResponse = parsed;
                    attemptElapsed = elapsedMillis(attemptStarted);
                    commitConversation(prepared, parsed, model);
                    return parsed;
                } catch (IOException parseFailure) {
                    invalidateConversation(prepared);
                    throw parseFailure instanceof LLMStreamException
                            ? streamFailure(parseFailure, model)
                            : new LLMException("LLM response parse failed", parseFailure, "LLM_RESPONSE_PARSE");
                }
            } catch (IOException e) {
                attemptElapsed = elapsedMillis(attemptStarted);
                invalidateConversation(prepared);
                if (call.isCanceled()) {
                    logger.info("LLM request cancelled", Map.of(
                            "model", model, "provider", name,
                            "error", e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName()
                    ));
                    throw new LLMException("LLM request cancelled", e, "LLM_CANCELLED");
                }
                // 网络类错误（连接失败/超时/读中断）可重试；已有响应体的错误不会走到这里
                boolean network = StreamRecoveryPolicy.isNetworkFailure(StreamFailureClassifier.fromTransport(
                        e, StreamProgressSnapshot.empty(), attempt + 1, ""));
                int limit = network ? (maxRetries == 0 ? 0 : recoveryConfig.networkMaxRetries()) : maxRetries;
                int used = network ? networkRetries : businessRetries;
                long delay = network ? recoveryConfig.networkBackoff().delayFor(used + 1, null) : retryDelayMs(null, used);
                if (used < limit && elapsedMillis(startedAt) + delay < recoveryConfig.maxDurationMs()) {
                    if (network) networkRetries++; else businessRetries++;
                    logger.warn("Retrying LLM request after network failure", Map.of(
                            "model", model, "provider", name,
                            "attempt", attempt + 1,
                            "delay_ms", delay,
                            "error", e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName()));
                    if (!awaitRetryDelay(delay, runId, model, call)) {
                        throw new LLMException("LLM request cancelled", e, "LLM_CANCELLED");
                    }
                    continue;
                }
                throw networkFailure(e);
            } finally {
                recordUsageSafely(observedResponse, model, requestId, modelCallId, physicalAttemptId,
                        attemptElapsed >= 0 ? attemptElapsed : elapsedMillis(attemptStarted), requestUsageSource, requestUsageOrigin);
                if (runId != null) activeCalls.remove(runId, call);
            }
        }
    }

    /**
     * 注册调用，使其可被 {@link #cancel} / {@link #close} 取消。
     *
     * @throws LLMException 提供者已关闭
     */
    private okhttp3.Call registerCall(Request request, String runId) {
        return registerCall(request, runId, false);
    }

    private boolean isExplicitCancellation(okhttp3.Call call, IOException failure) {
        if (!call.isCanceled()) return false;
        if (closed || explicitlyCancelledCalls.contains(call) || Thread.currentThread().isInterrupted()) return true;
        if (failure == null) return false;
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            if (cause instanceof java.io.InterruptedIOException
                    && "timeout".equalsIgnoreCase(cause.getMessage())) return false;
        }
        return true;
    }

    /**
     * 登记物理调用。
     *
     * @param useHttp1 true 时使用独立的 HTTP/1.1 回退客户端（需求 §8.2：
     *                 回退必须用新连接池，避免复用已损坏的 HTTP/2 连接）
     */
    private okhttp3.Call registerCall(Request request, String runId, boolean useHttp1) {
        OkHttpClient client = useHttp1 && transportSelector.fallbackAvailable()
                ? transportSelector.http1Fallback() : httpClient;
        okhttp3.Call call = client.newCall(request);
        synchronized (lifecycleLock) {
            if (closed) {
                throw new LLMException("LLM provider is closed", "LLM_PROVIDER_CLOSED");
            }
            if (runId != null) {
                activeCalls.put(runId, call);
            }
        }
        return call;
    }

    private void recordUsageSafely(LLMResponse result, String model, String requestId, String logicalId,
                                   String attemptId, long elapsedMs, String requestUsageSource, String requestUsageOrigin) {
        boolean interrupted = Thread.interrupted();
        try {
            recordUsage(result, model, requestId, logicalId, attemptId, elapsedMs, requestUsageSource, requestUsageOrigin);
        } catch (RuntimeException error) {
            logger.warn("LLM cache observation failed", Map.of("error_type", error.getClass().getSimpleName()));
        } finally {
            if (interrupted) Thread.currentThread().interrupt();
        }
    }

    private void recordUsage(LLMResponse result, String model, String requestId, String logicalId,
                             String attemptId, long elapsedMs, String requestUsageSource, String requestUsageOrigin) {
        var usage = result == null ? null : result.getUsage();
        var cache = usage == null || usage.getCacheUsage() == null ? CacheUsage.unknown() : usage.getCacheUsage();
        recoveryMetrics.recordCacheUsage(model, adapter.protocol(), usage);
        String safeRequestId = ProviderLogSanitizer.safeExcerpt(requestId, 128);
        var store = usageStore;
        if (store != null) store.recordAttempt(name, model, adapter.protocol().name(), usage, safeRequestId, logicalId, attemptId,
                requestUsageSource, requestUsageOrigin);
        Map<String, Object> fields = new LinkedHashMap<>();
        fields.put("provider", name);
        fields.put("model", model);
        fields.put("protocol", adapter.protocol().name());
        fields.put("cache_status", cache.cacheStatus().name());
        fields.put("cached_input_tokens", cache.cachedInputTokens() == null ? "unknown" : cache.cachedInputTokens());
        fields.put("uncached_input_tokens", cache.uncachedInputTokens() == null ? "unknown" : cache.uncachedInputTokens());
        fields.put("cache_creation_input_tokens", cache.cacheCreationInputTokens() == null ? "unknown" : cache.cacheCreationInputTokens());
        fields.put("raw_field_path", cache.rawFieldPaths());
        fields.put("source_type", cache.sourceType().name());
        fields.put("usage_parse_error", cache.usageParseError());
        fields.put("request_id", safeRequestId);
        fields.put("physical_attempt_id", attemptId);
        fields.put("elapsed_ms", elapsedMs);
        logger.info("LLM cache usage", fields);
    }

    private static long elapsedMillis(long startedAt) {
        return TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedAt);
    }

    /** 429/5xx 属于可重试的服务端瞬时状态。 */
    static boolean shouldRetry(int statusCode) {
        return statusCode == 429 || (statusCode >= 500 && statusCode <= 599 && statusCode != 524);
    }

    /**
     * 计算退避时长：优先遵循 429 的 {@code Retry-After}，否则指数退避并叠加抖动。
     */
    static long retryDelayMs(Response response, int attempt) {
        if (response != null) {
            Long fromHeader = parseRetryAfterMs(response.header("Retry-After"));
            if (fromHeader != null) {
                return Math.min(fromHeader, RETRY_MAX_DELAY_MS);
            }
        }
        long exponential = RETRY_BASE_DELAY_MS << Math.min(attempt, 8);
        // 抖动：在 [1x, 1.5x) 之间，避免多个客户端同时重试形成尖峰
        long jitter = java.util.concurrent.ThreadLocalRandom.current()
                .nextLong(exponential / 2 + 1);
        return Math.min(exponential + jitter, RETRY_MAX_DELAY_MS);
    }

    /** 解析 Retry-After（秒数或 HTTP 日期）；无法解析返回 null。 */
    static Long parseRetryAfterMs(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        String trimmed = value.trim();
        try {
            long seconds = Long.parseLong(trimmed);
            return seconds < 0 ? null : seconds * 1000L;
        } catch (NumberFormatException ignored) {
            // 继续尝试 HTTP-date
        }
        try {
            var date = java.time.format.DateTimeFormatter.RFC_1123_DATE_TIME
                    .parse(trimmed, java.time.Instant::from);
            long delta = date.toEpochMilli() - System.currentTimeMillis();
            return delta < 0 ? 0L : delta;
        } catch (Exception e) {
            return null;
        }
    }

    @Override
    public boolean cancel(String runId) {
        if (runId == null) return false;
        // 必须先发布 Call 的取消状态，再唤醒等待者；登记由请求 finally 清理，
        // 不提前 remove，避免 close 或其他取消方在中间窗口失去调用引用。
        okhttp3.Call call;
        synchronized (lifecycleLock) {
            call = activeCalls.get(runId);
            if (call != null) {
                explicitlyCancelledCalls.add(call);
                call.cancel();
            }
        }
        java.util.concurrent.CountDownLatch wait = pendingWaits.get(runId);
        if (wait != null) wait.countDown();
        boolean cancelled = call != null || wait != null;
        if (cancelled) {
            // 诊断放在必要动作之后，日志写入不能改变取消的可见顺序。
            logger.info("LLM cancellation requested", Map.of(
                    "run_id", runId, "provider", name,
                    "cancel_origin", "execution_cancel",
                    "thread_interrupted", Thread.currentThread().isInterrupted()));
        }
        return cancelled;
    }

    /**
     * 释放 dispatcher 线程与连接池资源。
     *
     * <p>幂等，且与 {@link #registerCall} 互斥：关闭后再提交的请求会收到明确的
     * {@code LLM_PROVIDER_CLOSED}，而不是依赖已关闭线程池抛出的
     * RejectedExecutionException（ARCH-P2-03）。</p>
     */
    @Override
    public void close() {
        synchronized (lifecycleLock) {
            if (closed) {
                return;
            }
            closed = true;
            logger.info("LLM provider closing", Map.of(
                    "provider", name, "cancel_origin", "provider_close",
                    "active_calls", activeCalls.size()));
            activeCalls.values().forEach(call -> {
                explicitlyCancelledCalls.add(call);
                call.cancel();
            });
            activeCalls.clear();
            // 关闭时立即结束所有退避等待（需求 §7.3：Provider close 后不得继续重试）
            pendingWaits.values().forEach(java.util.concurrent.CountDownLatch::countDown);
            pendingWaits.clear();
        }
        conversationState.clear();
        httpClient.connectionPool().evictAll();
        httpClient.dispatcher().executorService().shutdown();
    }

    /**
     * 流式读取空闲超时（需求 §9.2 方案 D / STREAM-FAIL-04）：接入
     * {@link StreamRecoveryConfig#idleTimeoutMs()}。OkHttp 的 {@code readTimeout}
     * 语义即「两次成功读取之间的空闲超时」，正好对应用户配置的流空闲超时；
     * 未显式配置（≤0，如 {@code disabled()}）时退回通用 readTimeoutSeconds。
     */
    private int effectiveStreamReadTimeoutSeconds() {
        long idleMs = this.recoveryConfig.idleTimeoutMs();
        if (idleMs > 0) {
            return (int) Math.max(1, Math.min(idleMs / 1000, READ_TIMEOUT_SECONDS * 10L));
        }
        return this.readTimeoutSeconds;
    }

    /** 该 Provider 的流式恢复配置（上层据此判断是否允许自动续写）。 */
    public StreamRecoveryConfig streamRecoveryConfig() {
        return recoveryConfig;
    }

    /** 是否允许纯文本自动续写（需求 §7.6：需 mode=continuation 且显式开启）。 */
    public boolean textContinuationEnabled() {
        return recoveryConfig.textContinuationEnabled();
    }

    /** 自动续写的最大次数。 */
    public int continuationMaxAttempts() {
        return recoveryConfig.continuationMaxAttempts();
    }

    /** 该 Provider 的流式恢复指标快照。 */
    public java.util.Map<String, Object> streamRecoveryStats() {
        return recoveryMetrics.snapshot();
    }

    // ==================== 原生续传能力（需求 §14.3） ====================
    /**
     * 当前 Provider 不支持原生流式续传。
     *
     * <p>Chat Completions 没有游标语义。Responses 的 previous_response_id
     * 仅串联上下文，不恢复同一条 HTTP 流。因此已输出后的中断仍交由上层处理。</p>
     */
    @Override
    public boolean supportsNativeResume() {
        return false;
    }

    @Override
    public String capabilityName() {
        return adapter.protocol() == LLMProtocol.RESPONSES
                ? "openai_responses_no_cursor" : "openai_chat_completions_no_cursor";
    }

    @Override
    public OptionalInt getKnownContextWindow(String model) {        Integer value = model == null ? null : contextWindows.get(model);
        return value == null ? OptionalInt.empty() : OptionalInt.of(value);
    }

    /** Providers may expose this in a response header without changing the chat schema. */
    private void observeContextWindow(Response response, String model) {
        if (model == null) return;
        String value = response.header("x-model-context-window");
        if (value == null) value = response.header("x-context-window");
        if (value == null) return;
        try {
            int tokens = Integer.parseInt(value.trim());
            if (tokens > 0 && tokens <= 10_000_000) contextWindows.put(model, tokens);
        } catch (NumberFormatException ignored) {
            logger.debug("Provider returned invalid context window header", Map.of("value", value));
        }
    }

    private String runId(Map<String, Object> options) {
        Object value = options == null ? null : options.get("execution_run_id");
        return value == null ? null : String.valueOf(value);
    }

    private String requestUsageSource(Map<String, Object> options) {
        Object requested = options == null ? null : options.get("_usage_source");
        if (requested != null && !String.valueOf(requested).isBlank()) return String.valueOf(requested);
        String fallback = usageSource.get();
        return fallback == null || fallback.isBlank() ? "conversation" : fallback;
    }

    private String requestUsageOrigin(Map<String, Object> options) {
        Object requested = options == null ? null : options.get("_usage_origin");
        if (requested != null && !String.valueOf(requested).isBlank()) return String.valueOf(requested);
        return "";
    }

    private record PreparedRequest(String json, ResponsesConversationState.Context context) { }

    private PreparedRequest prepareRequest(List<Message> messages, List<ToolDefinition> tools, String model,
                                            Map<String, Object> options, boolean stream) {
        try {
            ObjectNode body = adapter.buildRequestBody(messages, tools, model, options, stream);
            String session = options != null && options.get("prompt_cache_key") instanceof String key && !key.isBlank()
                    ? ResponsesConversationState.hash(key) : null;
            ResponsesConversationState.Context context = null;
            if (session != null) {
                String credential = apiKeyOverride(options);
                String identity = ResponsesConversationState.hash(name + "|" + apiBase + "|" + model + "|"
                        + adapter.protocol() + "|" + (credential == null ? apiKey : credential));
                String generation = ResponsesConversationState.activate(session, identity);
                if (responsesStateful && adapter.protocol() == LLMProtocol.RESPONSES) {
                    context = conversationState.prepare(body, session, generation, true);
                } else conversationState.invalidate(session);
            }
            return new PreparedRequest(objectMapper.writeValueAsString(body), context);
        } catch (Exception e) { throw new LLMException("构建请求体失败", e); }
    }

    private void invalidateConversation(PreparedRequest prepared) {
        if (prepared.context() != null) conversationState.invalidate(prepared.context().session());
    }

    private void commitConversation(PreparedRequest prepared, LLMResponse response, String model) {
        conversationState.commit(prepared.context(), response, responsesStateful);
        if (responsesStateful && prepared.context() != null && response.getResponseId() != null) {
            logger.info("Responses context mapping", Map.of("provider", name, "model", model,
                    "session_hash", prepared.context().session(), "response_id", ProviderLogSanitizer.safeExcerpt(response.getResponseId(), 160),
                    "previous_response_used", prepared.context().previousResponseId() != null));
        }
    }

    private Map<String, Object> optionsForRequest(String model, Map<String, Object> options) {
        if (!unsupportedParams.isEmpty()) {
            options = options == null ? new HashMap<>() : new HashMap<>(options);
            options.put("unsupported_params", unsupportedParams);
        }
        options = RequestParameterFilter.options(options);
        if (!hasReasoningParameter(options) || !reasoningUnsupportedModels.contains(reasoningModelKey(model))) {
            return options;
        }
        return withoutReasoningParameter(options);
    }

    /**
     * 请求里是否带有任一思考控制参数。
     *
     * <p>不能只认 {@code reasoning_effort}：{@code enable_thinking=false} 与
     * {@code thinking:{type:disabled}} 同样是需要被网关接受或剔除的思考参数。</p>
     */
    private static boolean hasReasoningParameter(Map<String, Object> options) {
        if (options == null) return false;
        return isPresent(options, "reasoning_effort")
                || options.containsKey("enable_thinking")
                || isPresent(options, "thinking");
    }

    private static boolean isPresent(Map<String, Object> options, String key) {
        if (!options.containsKey(key)) return false;
        Object value = options.get(key);
        if (value == null) return false;
        if (value instanceof Map<?, ?> map) return !map.isEmpty();
        return !String.valueOf(value).isBlank();
    }

    /** 剔除全部思考控制参数；无参数时原样返回，避免多余拷贝。 */
    private static Map<String, Object> withoutReasoningParameter(Map<String, Object> options) {
        if (!hasReasoningParameter(options)) return options;
        Map<String, Object> copy = new HashMap<>(options);
        copy.remove("reasoning_effort");
        copy.remove("enable_thinking");
        copy.remove("thinking");
        return copy;
    }

    /** 无参数重试成功后标记降级，使"未使用所选档位"对用户可见。 */
    private static void markReasoningDegraded(LLMResponse response) {
        if (response == null) return;
        response.setReasoningStatus("degraded");
        response.setReasoningDetail("unsupported_parameter");
    }

    private String reasoningModelKey(String model) {
        return model == null ? "" : model.trim();
    }

    private boolean shouldFallbackReasoning(String model, Map<String, Object> options,
                                            Response response, String errorPreview) {
        return adapter.protocol() == LLMProtocol.CHAT_COMPLETIONS && response != null && response.code() == 400 && hasReasoningParameter(options)
                && isUnsupportedParameterError(errorPreview);
    }

    /** Accept only explicit unsupported-parameter diagnostics; ordinary 400s are not retried. */
    static boolean isUnsupportedParameterError(String errorPreview) {
        if (errorPreview == null || errorPreview.isBlank()) return false;
        String text = errorPreview.toLowerCase(Locale.ROOT).replace('-', '_');
        if (text.contains("unsupported_parameter") || text.contains("unsupported parameter")) return true;
        boolean unsupported = text.contains("unsupported") || text.contains("not supported")
                || text.contains("does not support") || text.contains("unrecognized")
                || text.contains("unknown parameter");
        if (!unsupported) return false;
        return text.contains("reasoning_effort") || text.contains("reasoning effort")
                || text.contains("thinking");
    }

    private String readErrorPreviewSafely(Response response, String model) {
        try {
            return readErrorPreview(response);
        } catch (IOException e) {
            logger.warn("Failed to read LLM API error response", Map.of(
                    "model", model,
                    "status_code", response.code(),
                    "error", e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName()
            ));
            return "";
        }
    }

    private String readResponseBodyLimited(Response response) throws IOException {
        if (response.body() == null) return "";
        long declared = response.body().contentLength();
        if (declared > MAX_RESPONSE_BODY_BYTES) {
            throw new IOException("LLM response body exceeds limit");
        }
        try (InputStream input = response.body().byteStream()) {
            ByteArrayOutputStream output = new ByteArrayOutputStream();
            byte[] buffer = new byte[8192];
            long total = 0;
            int read;
            while ((read = input.read(buffer)) != -1) {
                total += read;
                if (total > MAX_RESPONSE_BODY_BYTES) {
                    throw new IOException("LLM response body exceeds limit");
                }
                output.write(buffer, 0, read);
            }
            return output.toString(StandardCharsets.UTF_8);
        }
    }
    
    /**
     * 构建 HTTP 请求对象。
     *
     * @param requestJson JSON 请求体字符串
     * @param apiKeyOverride 本次请求的 API key 覆盖（FR-TM-R03 每人账号）；null 使用全局 key
     * @return HTTP 请求对象
     */
    private Request buildHttpRequest(String requestJson, String apiKeyOverride) {
        String url = apiBase.replaceAll("/+$", "") + adapter.endpointPath();
        RequestBody body = RequestBody.create(requestJson, JSON);
        Request.Builder requestBuilder = new Request.Builder()
                .url(url)
                .post(body)
                .header("Content-Type", "application/json");

        String effectiveKey = apiKeyOverride != null && !apiKeyOverride.isEmpty() ? apiKeyOverride : apiKey;
        if (effectiveKey != null && !effectiveKey.isEmpty()) {
            requestBuilder.header("Authorization", AUTHORIZATION_PREFIX + effectiveKey);
        }

        return requestBuilder.build();
    }

    /** 从 options 中提取请求级 API key 覆盖（FR-TM-R03），无覆盖时返回 null。 */
    static String apiKeyOverride(Map<String, Object> options) {
        if (options == null) return null;
        Object override = options.get("api_key_override");
        return override instanceof String text && !text.isBlank() ? text : null;
    }

    /**
     * 验证 HTTP 响应状态（流式请求）。
     *
     * @param response HTTP 响应对象
     * @param model    请求使用的模型名称
     * @throws LLMException 响应失败时抛出带 HTTP 状态码的异常
     */
    private void validateResponse(Response response, String model) {
        if (response.isSuccessful()) {
            return;
        }

        String errorPreview = "";
        try {
            errorPreview = readErrorPreview(response);
        } catch (IOException e) {
            logger.warn("Failed to read LLM API error response", Map.of(
                    "model", model,
                    "status_code", response.code(),
                    "error", e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName()
            ));
        }
        throw httpFailure(response, errorPreview, model);
    }

    private LLMException httpFailure(Response response, String errorPreview, String model) {
        String retryAfter = response.header("Retry-After");
        // §6.5：错误日志记类别与脱敏摘录，不记原始响应体。
        logger.error("LLM API error", Map.of(
                "model", model,
                "api_base", redactedApiBase(),
                "status_code", response.code(),
                "retry_after", retryAfter != null ? retryAfter : "",
                "error_category", ProviderLogSanitizer.errorCategory(errorPreview),
                "response_excerpt", ProviderLogSanitizer.safeExcerpt(errorPreview)
        ));
        String retryDetail = response.code() == 429 && retryAfter != null && !retryAfter.isBlank()
                ? ", retry_after=" + retryAfter : "";
        // 把服务端返回的错误体拼进异常消息，让 Web/CLI 的错误展示不再只有 status=400 这种空壳。
        // 该消息会经工具结果持久化进会话并在后续每一轮重发（见 ToolInvocationService），
        // 因此必须脱敏 + 限长：既保留诊断价值，又不让凭据进入对话历史。
        String safePreview = ProviderLogSanitizer.safeExcerpt(errorPreview);
        String serverDetail = safePreview.isBlank() ? "" : ": " + safePreview;
        return new LLMException("LLM API request failed (status=" + response.code() + retryDetail + ")"
                + serverDetail, "LLM_HTTP_" + response.code());
    }

    private String readErrorPreview(Response response) throws IOException {
        if (response.body() == null) return "";
        // 逐块读取而不是 readUtf8(N)：错误响应体通常远短于 N 字节，
        // readUtf8(N) 在体不足 N 字节时会抛 EOFException，导致服务端真正的
        // 错误信息（如 "thinking is not supported"）被吞掉（此前日志一直显示
        // response="" 即由此而来）。InputStream.read 在读到流尾时返回 -1，不会抛错。
        try (InputStream in = response.body().byteStream()) {
            byte[] buf = new byte[MAX_ERROR_RESPONSE_LENGTH + 1];
            int total = 0;
            while (total < buf.length) {
                int n = in.read(buf, total, buf.length - total);
                if (n == -1) break;
                total += n;
            }
            String value = new String(buf, 0, total, StandardCharsets.UTF_8);
            return total > MAX_ERROR_RESPONSE_LENGTH
                    ? value.substring(0, MAX_ERROR_RESPONSE_LENGTH) + "... [truncated]" : value;
        }
    }

    private String redactedApiBase() {
        return redactedApiBase(apiBase);
    }

    /** 只保留 scheme://host:port，丢掉 userinfo、路径与查询串（可能带凭据）。 */
    private static String redactedApiBase(String value) {
        try {
            URI uri = URI.create(value);
            return uri.getScheme() + "://" + uri.getHost()
                    + (uri.getPort() >= 0 ? ":" + uri.getPort() : "");
        } catch (RuntimeException ignored) {
            return "invalid";
        }
    }

    /**
     * 把流式读取期的 IOException 映射为稳定的错误码。
     *
     * <p>此前这里对一切非取消的 IOException 都返回 {@code LLM_RESPONSE_PARSE}，
     * 于是连接被重置、读超时、流提前结束，用户看到的都是「提供商返回了无法解析的响应」
     * ——把传输问题说成了上游数据问题，方向完全指错。</p>
     *
     * <p>{@link LLMStreamException} 是解析器自己判定出的语义失败；其余 IOException
     * 都来自 okhttp/okio 的传输层（重置、超时、断连），按类型归到网络类错误码。</p>
     */
    private LLMException streamFailure(IOException failure, String model) {
        if (failure instanceof LLMStreamException typed) {
            return switch (typed.kind()) {
                // 上游在流里明确报了错（如 context_length_exceeded）：不是解析失败
                case UPSTREAM_ERROR -> new LLMException(
                        "LLM upstream error: " + failure.getMessage(), typed, "LLM_UPSTREAM_ERROR");
                // chunk 不是可解析的响应体：这才是真正的解析失败
                case CHUNK_PARSE -> new LLMException(
                        "LLM stream response parse failed", typed, "LLM_RESPONSE_PARSE");
                case INVALID_TOOL_CALLS -> new LLMException(
                        "LLM returned incomplete tool calls", typed, "LLM_INVALID_TOOL_CALLS");
                // 流在 [DONE] 之前结束：上游/网络提前收尾
                case INCOMPLETE -> new LLMException(
                        "LLM stream incomplete", typed, "LLM_STREAM_INCOMPLETE");
                // 读取中传输层中断：保持既有对外错误码，但已带进度快照供恢复策略判定
                case TRANSPORT -> new LLMException(
                        "LLM stream interrupted mid-response", typed,
                        StreamFailureClassifier.hasCause(typed, java.net.SocketTimeoutException.class)
                                ? "LLM_TIMEOUT" : "LLM_STREAM_INTERRUPTED");
            };
        }
        if (failure instanceof java.net.SocketTimeoutException
                || failure instanceof java.io.InterruptedIOException) {
            logger.warn("LLM stream read timed out", Map.of(
                    "model", model, "provider", name,
                    "error", failure.getMessage() == null ? "timeout" : failure.getMessage()));
            return new LLMException("LLM stream read timed out", failure, "LLM_TIMEOUT");
        }
        logger.warn("LLM stream interrupted mid-response", Map.of(
                "model", model, "provider", name,
                "error", failure.getMessage() == null
                        ? failure.getClass().getSimpleName() : failure.getMessage()));
        return new LLMException("LLM stream interrupted", failure, "LLM_STREAM_INTERRUPTED");
    }

    private LLMException networkFailure(IOException cause) {        String code = cause instanceof SocketTimeoutException ? "LLM_TIMEOUT"
                : cause instanceof UnknownHostException ? "LLM_DNS"
                : cause instanceof SSLException ? "LLM_TLS"
                : cause instanceof ConnectException ? "LLM_NETWORK"
                : "LLM_NETWORK";
        return new LLMException("LLM request failed: " + cause.getClass().getSimpleName(), cause, code);
    }
    
    @Override
    public String getDefaultModel() {
        return "";
    }

    @Override
    public String getName() {
        return name;
    }

    /**
     * 解析 API Base URL。
     *
     * @param configuredBase 配置的 Base URL
     * @param defaultBase 默认 Base URL
     * @return 最终使用的 Base URL
     */
    private static String resolveApiBase(String configuredBase, String defaultBase) {
        return (configuredBase != null && !configuredBase.isEmpty()) ? configuredBase : defaultBase;
    }
}
