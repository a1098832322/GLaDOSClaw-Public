package com.zl.ai.gladosclaw.providers;

import com.fasterxml.jackson.core.JsonProcessingException;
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
import java.util.List;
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
public class HTTPProvider implements CancellableLLMProvider, ContextWindowAware, AutoCloseable {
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
    private static final String CHAT_COMPLETIONS_ENDPOINT = "/chat/completions";
    private static final String AUTHORIZATION_PREFIX = "Bearer ";
    
    private final String apiKey;              // API 密鑰
    private final String apiBase;             // API 基础 URL
    private final String name;               // Provider 名称
    private final OkHttpClient httpClient;    // HTTP 客户端
    private final LLMRequestBuilder requestBuilder;       // 请求构建器
    private final StreamResponseParser responseParser;    // 响应解析器
    private final ConcurrentHashMap<String, okhttp3.Call> activeCalls = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Integer> contextWindows = new ConcurrentHashMap<>();
        
    private final int readTimeoutSeconds;

    public HTTPProvider(String apiKey, String apiBase, String name) {
        this(apiKey, apiBase, name, 0);
    }

    public HTTPProvider(String apiKey, String apiBase, String name, int readTimeoutSeconds) {
        this.apiKey = apiKey;
        this.apiBase = apiBase;
        this.name = name != null ? name : "unknown";
        this.readTimeoutSeconds = readTimeoutSeconds > 0 ? readTimeoutSeconds : READ_TIMEOUT_SECONDS;
        this.httpClient = new OkHttpClient.Builder()
                .connectTimeout(CONNECT_TIMEOUT_SECONDS, TimeUnit.SECONDS)
                .readTimeout(this.readTimeoutSeconds, TimeUnit.SECONDS)
                .writeTimeout(WRITE_TIMEOUT_SECONDS, TimeUnit.SECONDS)
                .connectionPool(new ConnectionPool(5, 5, TimeUnit.MINUTES))
                .build();
        this.requestBuilder = new LLMRequestBuilder(objectMapper);
        this.responseParser = new StreamResponseParser(objectMapper);
    }
    
    @Override
    public LLMResponse chatStream(List<Message> messages, List<ToolDefinition> tools, String model, 
                                  Map<String, Object> options, StreamCallback callback) {
        if (apiBase == null || apiBase.isEmpty()) {
            throw new IllegalStateException("API base not configured");
        }
        
        // 构建请求体并启用流式输出
        ObjectNode requestBody;
        try {
            requestBody = requestBuilder.buildRequestBody(messages, tools, model, options);
        } catch (Exception e) {
            throw new LLMException("构建请求体失败", e);
        }
        requestBody.put("stream", true);
        // 显式要求在流式响应的最后一个 chunk 中返回 usage 信息（OpenAI 兼容 API 标准）
        ObjectNode streamOptions = requestBody.putObject("stream_options");
        streamOptions.put("include_usage", true);
        
        String requestJson;
        try {
            requestJson = requestBuilder.toJson(requestBody);
        } catch (JsonProcessingException e) {
            throw new LLMException("序列化请求失败", e);
        }
        String requestPreview = requestJson.length() > 500
                ? requestJson.substring(0, 500) + "...(total " + requestJson.length() + " chars)" : requestJson;
        logger.info("LLM stream request", Map.of(
                "model", model, "provider", name,
                "messages_count", String.valueOf(messages.size()),
                "tools_count", String.valueOf(tools != null ? tools.size() : 0),
                "requestBody", requestPreview
        ));

        // 构建并执行 HTTP 请求
        Request request = buildHttpRequest(requestJson);
        okhttp3.Call call = httpClient.newCall(request);
        String runId = runId(options);
        if (runId != null) activeCalls.put(runId, call);
        try (Response response = call.execute()) {
            validateResponse(response, model);
            observeContextWindow(response, model);
            LLMResponse result;
            try {
                result = responseParser.parseStreamResponse(response.body().source(), callback);
            } catch (IOException parseFailure) {
                if (call.isCanceled()) {
                    logger.info("LLM stream request cancelled", Map.of(
                            "model", model, "provider", name,
                            "error", parseFailure.getMessage() != null
                                    ? parseFailure.getMessage() : parseFailure.getClass().getSimpleName()
                    ));
                    throw new LLMException("LLM request cancelled", parseFailure, "LLM_CANCELLED");
                }
                throw new LLMException("LLM stream response parse failed", parseFailure, "LLM_RESPONSE_PARSE");
            }
            logger.info("LLM stream response completed", Map.of(
                    "model", model, "provider", name,
                    "totalTokens", result.getUsage() != null
                            ? String.valueOf(result.getUsage().getTotalTokens()) : "none"
            ));
            return result;
        } catch (IOException e) {
            boolean cancelled = call.isCanceled();
            Map<String, Object> details = Map.of(
                    "model", model, "provider", name,
                    "error", e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName()
            );
            if (cancelled) {
                logger.info("LLM stream request cancelled", details);
                throw new LLMException("LLM request cancelled", e, "LLM_CANCELLED");
            }
            logger.error("LLM stream HTTP error", details);
            throw networkFailure(e);
        } finally {
            if (runId != null) activeCalls.remove(runId, call);
        }
    }
    
    @Override
    public LLMResponse chat(List<Message> messages, List<ToolDefinition> tools, String model, 
                           Map<String, Object> options) {
        if (apiBase == null || apiBase.isEmpty()) {
            throw new IllegalStateException("API base not configured");
        }
        
        // 构建请求体
        ObjectNode requestBody;
        try {
            requestBody = requestBuilder.buildRequestBody(messages, tools, model, options);
        } catch (Exception e) {
            throw new LLMException("构建请求体失败", e);
        }
        String requestJson;
        try {
            requestJson = requestBuilder.toJson(requestBody);
        } catch (JsonProcessingException e) {
            throw new LLMException("序列化请求失败", e);
        }
        
        logger.debug("LLM request", Map.of(
                "model", model,
                "messages_count", messages.size(),
                "tools_count", tools != null ? tools.size() : 0,
                "request_length", requestJson.length()
        ));
        
        // 构建并执行 HTTP 请求
        Request request = buildHttpRequest(requestJson);
        okhttp3.Call call = httpClient.newCall(request);
        String runId = runId(options);
        if (runId != null) activeCalls.put(runId, call);
        try (Response response = call.execute()) {
            observeContextWindow(response, model);
            String responseBody = readResponseBodyLimited(response);
            validateResponse(response, responseBody, model);
            try {
                return responseParser.parseResponse(responseBody);
            } catch (IOException parseFailure) {
                throw new LLMException("LLM response parse failed", parseFailure, "LLM_RESPONSE_PARSE");
            }
        } catch (IOException e) {
            if (call.isCanceled()) {
                logger.info("LLM request cancelled", Map.of(
                        "model", model, "provider", name,
                        "error", e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName()
                ));
                throw new LLMException("LLM request cancelled", e, "LLM_CANCELLED");
            }
            throw networkFailure(e);
        } finally {
            if (runId != null) activeCalls.remove(runId, call);
        }
    }

    @Override
    public boolean cancel(String runId) {
        okhttp3.Call call = runId == null ? null : activeCalls.remove(runId);
        if (call == null) return false;
        call.cancel();
        return true;
    }

    /** Releases dispatcher threads and pooled sockets for a retired provider generation. */
    @Override
    public void close() {
        activeCalls.values().forEach(okhttp3.Call::cancel);
        activeCalls.clear();
        httpClient.connectionPool().evictAll();
        httpClient.dispatcher().executorService().shutdown();
    }

    @Override
    public OptionalInt getKnownContextWindow(String model) {
        Integer value = model == null ? null : contextWindows.get(model);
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
     * @return HTTP 请求对象
     */
    private Request buildHttpRequest(String requestJson) {
        String url = apiBase + CHAT_COMPLETIONS_ENDPOINT;
        RequestBody body = RequestBody.create(requestJson, JSON);
        Request.Builder requestBuilder = new Request.Builder()
                .url(url)
                .post(body)
                .header("Content-Type", "application/json");
        
        if (apiKey != null && !apiKey.isEmpty()) {
            requestBuilder.header("Authorization", AUTHORIZATION_PREFIX + apiKey);
        }
        
        return requestBuilder.build();
    }
    
    /**
     * 验证 HTTP 响应状态（流式请求）。
     *
     * @param response HTTP 响应对象
     * @param model    请求使用的模型名称
     * @throws IOException 响应失败时抛出异常
     */
    private void validateResponse(Response response, String model) throws IOException {
        if (response.isSuccessful()) {
            return;
        }

        throw httpFailure(response, readErrorPreview(response), model);
    }

    /**
     * 验证 HTTP 响应状态（非流式请求，带响应体参数）。
     *
     * @param response     HTTP 响应对象
     * @param responseBody 响应体内容
     * @param model        请求使用的模型名称
     * @throws IOException 响应失败时抛出异常
     */
    private void validateResponse(Response response, String responseBody, String model) {
        if (response.isSuccessful()) {
            return;
        }

        String errorPreview = responseBody.substring(0, Math.min(MAX_ERROR_RESPONSE_LENGTH, responseBody.length()));
        if (responseBody.length() > MAX_ERROR_RESPONSE_LENGTH) errorPreview += "... [truncated]";
        throw httpFailure(response, errorPreview, model);
    }

    private LLMException httpFailure(Response response, String errorPreview, String model) {
        String retryAfter = response.header("Retry-After");
        logger.error("LLM API error", Map.of(
                "model", model,
                "api_base", redactedApiBase(),
                "status_code", response.code(),
                "retry_after", retryAfter != null ? retryAfter : "",
                "response", errorPreview
        ));
        String retryDetail = response.code() == 429 && retryAfter != null && !retryAfter.isBlank()
                ? ", retry_after=" + retryAfter : "";
        return new LLMException("LLM API request failed (status=" + response.code() + retryDetail + ")",
                "LLM_HTTP_" + response.code());
    }

    private String readErrorPreview(Response response) throws IOException {
        if (response.body() == null) return "";
        String value = response.body().source().readUtf8(MAX_ERROR_RESPONSE_LENGTH + 1L);
        return value.length() > MAX_ERROR_RESPONSE_LENGTH
                ? value.substring(0, MAX_ERROR_RESPONSE_LENGTH) + "... [truncated]" : value;
    }

    private String redactedApiBase() {
        try {
            URI uri = URI.create(apiBase);
            return uri.getScheme() + "://" + uri.getHost()
                    + (uri.getPort() >= 0 ? ":" + uri.getPort() : "");
        } catch (RuntimeException ignored) {
            return "invalid";
        }
    }

    private LLMException networkFailure(IOException cause) {
        String code = cause instanceof SocketTimeoutException ? "LLM_TIMEOUT"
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
     * 根据配置创建 HTTPProvider 实例。
     * 
     * 路由机制：
     * 1. 从 models.definitions 中精确匹配模型
     * 2. 根据 provider 名称获取对应的 API Key 和 API Base
     * 3. 验证配置完整性
     * 
     * @param config 配置对象
     * @return HTTPProvider 实例
     * @throws IllegalStateException 配置错误时抛出异常
     */
    public static LLMProvider createProvider(Config config) {
        String modelName = config.getAgent().getModel();
        
        // 从配置中查找模型定义
        var modelDef = config.getModels().getDefinitions().get(modelName);
        if (modelDef == null) {
            throwModelNotFoundError(modelName, config);
        }
        
        String providerName = modelDef.getProvider();
        // 使用实际的模型名称（modelDef.getModel()）而不是配置的 name 作为 LLM 请求的模型参数
        String actualModelName = modelDef.getModel();
        
        logger.info("创建 Provider", Map.of(
            "model", modelName,
            "actualModel", actualModelName,
            "provider", providerName,
            "max_context", modelDef.getMaxContextSize() != null ? modelDef.getMaxContextSize() : "unknown"
        ));
        
        // 获取 provider 配置
        ProviderConfig providerConfig = resolveProviderConfig(providerName, config);
        
        // 验证配置完整性
        validateProviderConfig(providerName, modelName, providerConfig);
        
        logger.info("Created HTTP provider", Map.of(
            "provider", providerName,
            "model", modelName,
            "actualModel", actualModelName,
            "api_base", providerConfig.apiBase
        ));
        
        return new HTTPProvider(providerConfig.apiKey, providerConfig.apiBase, providerName);
    }
    
    /**
     * Provider 配置封装类。
     */
    private static class ProviderConfig {
        String apiKey;
        String apiBase;
        
        ProviderConfig(String apiKey, String apiBase) {
            this.apiKey = apiKey;
            this.apiBase = apiBase;
        }
    }
    
    /**
     * 抛出模型未找到异常。
     * 
     * @param modelName 模型名称
     * @param config 配置对象
     * @throws IllegalStateException 始终抛出异常
     */
    private static void throwModelNotFoundError(String modelName, Config config) {
        var availableModels = config.getModels().getDefinitions().keySet();
        String availableList = availableModels.isEmpty() 
            ? "无可用模型" 
            : String.join(", ", availableModels);
        
        throw new IllegalStateException(
            "未知模型: " + modelName + "\n" +
            "请在 config.models.definitions 中定义此模型\n" +
            "可用模型: " + availableList
        );
    }
    
    /**
     * 解析 provider 配置。
     * 
     * @param providerName provider 名称
     * @param config 配置对象
     * @return provider 配置对象
     * @throws IllegalStateException 不支持的 provider 时抛出异常
     */
    private static ProviderConfig resolveProviderConfig(String providerName, Config config) {
        return switch (providerName) {
            case "dashscope" -> {
                var provider = config.getProviders().getDashscope();
                yield new ProviderConfig(
                    provider.getApiKey(),
                    resolveApiBase(provider.getApiBase(), "https://dashscope.aliyuncs.com/compatible-mode/v1")
                );
            }
            default -> throw new IllegalStateException(
                "不支持的 provider: " + providerName + ". 请检查配置"
            );
        };
    }
    
    /**
     * 验证 provider 配置完整性。
     * 
     * @param providerName provider 名称
     * @param modelName 模型名称
     * @param config provider 配置
     * @throws IllegalStateException 配置不完整时抛出异常
     */
    private static void validateProviderConfig(String providerName, String modelName, ProviderConfig config) {
        // 验证 API Base
        if (config.apiBase == null || config.apiBase.isEmpty()) {
            throw new IllegalStateException(
                "Provider " + providerName + " 的 apiBase 未配置 (model: " + modelName + ")"
            );
        }
        
        // 对于非本地服务，检查 API Key
        boolean isLocalService = "ollama".equals(providerName) || "vllm".equals(providerName);
        if (!isLocalService && (config.apiKey == null || config.apiKey.isEmpty())) {
            throw new IllegalStateException(
                "Provider " + providerName + " 的 apiKey 未配置 (model: " + modelName + ")"
            );
        }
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
