package com.zl.ai.gladosclaw.web.handler;

import com.zl.ai.gladosclaw.config.Config;
import com.zl.ai.gladosclaw.config.ModelsConfig;
import com.zl.ai.gladosclaw.config.ProvidersConfig;
import com.zl.ai.gladosclaw.logger.GladosClawLogger;
import com.zl.ai.gladosclaw.providers.HTTPProvider;
import com.zl.ai.gladosclaw.providers.LLMFailureMessages;
import com.zl.ai.gladosclaw.providers.LLMException;
import com.zl.ai.gladosclaw.providers.LLMResponse;
import com.zl.ai.gladosclaw.providers.Message;
import lombok.RequiredArgsConstructor;

import java.util.List;
import java.util.Map;

/** Executes a small, isolated non-streaming request for model connectivity checks. */
@RequiredArgsConstructor
public final class ModelProbeService {

    private static final GladosClawLogger logger = GladosClawLogger.getLogger("web");
    private static final int CONNECT_TIMEOUT_SECONDS = 5;
    private static final int READ_TIMEOUT_SECONDS = 15;
    // 思考型模型会先产出推理文本：预算太小会把可见内容挤空，导致正常模型被误判为失败。
    static final int MAX_OUTPUT_TOKENS = 512;
    private static final int MAX_PREVIEW_LENGTH = 160;

    private final Config config;

    /**
     * Probes the configured provider/model binding without changing active agent state.
     * Thinking parameters, tools, and global retry policy are intentionally excluded.
     */
    public ProbeResult probe(String modelName) {
        long startedAt = System.nanoTime();
        ModelsConfig.ModelDefinition definition = config.getModels().getDefinitions().get(modelName);
        if (definition == null) {
            return failure(modelName, "", "MODEL_NOT_FOUND", "模型未登记", null, startedAt);
        }

        String providerName = trim(definition.getProvider());
        String actualModel = trim(definition.getModel());
        if (providerName.isBlank() || actualModel.isBlank()) {
            return failure(modelName, providerName, "MODEL_CONFIG_INVALID", "模型配置不完整", null, startedAt);
        }

        ProvidersConfig.ProviderConfig providerConfig = config.getProviders().getByName(providerName);
        if (providerConfig == null) {
            return failure(modelName, providerName, "PROVIDER_NOT_FOUND", "提供商未配置", null, startedAt);
        }

        String apiBase = providerConfig.getApiBaseOrDefault(ProvidersConfig.getDefaultApiBase(providerName));
        if (apiBase == null || apiBase.isBlank()) {
            return failure(modelName, providerName, "PROVIDER_API_BASE_INVALID", "提供商 API 地址未配置", null, startedAt);
        }

        try (HTTPProvider provider = new HTTPProvider(
                providerConfig.getApiKey(), apiBase, providerName,
                CONNECT_TIMEOUT_SECONDS, READ_TIMEOUT_SECONDS, 0,
                // 探测是一次显式点击，不得因流式恢复配置产生多次上游请求
                com.zl.ai.gladosclaw.providers.StreamRecoveryConfig.disabled(), definition)) {
            LLMResponse response = provider.chat(
                    List.of(Message.user("请仅回复 OK")),
                    null,
                    actualModel,
                    Map.of("max_tokens", MAX_OUTPUT_TOKENS, "stream", false,
                            "_usage_source", "model_probe",
                            "_usage_origin", "ModelProbeService.probe"));
            String content = response == null ? "" : preview(response.getContent());
            if (content.isBlank()) {
                // 思考型模型可能把输出预算全部用于推理，可见文本为空：
                // HTTP 层已成功返回 chat completion，连接性已验证，不再判为失败。
                return new ProbeResult(true, modelName, providerName, elapsedMs(startedAt),
                        "模型已响应（未返回可见文本，可能是思考型模型）", "", "", null);
            }
            return new ProbeResult(true, modelName, providerName, elapsedMs(startedAt), content,
                    "", "", null);
        } catch (LLMException error) {
            String errorCode = error.getErrorCode() == null || error.getErrorCode().isBlank()
                    ? "LLM_PROBE_FAILED" : error.getErrorCode();
            Integer statusCode = httpStatus(errorCode);
            logger.warn("Model connectivity probe failed", Map.of(
                    "model", modelName,
                    "provider", providerName,
                    "error_code", errorCode,
                    "status_code", statusCode == null ? "" : String.valueOf(statusCode)));
            return failure(modelName, providerName, errorCode, friendlyMessage(errorCode), statusCode, startedAt);
        } catch (RuntimeException error) {
            logger.warn("Model connectivity probe could not be executed", Map.of(
                    "model", modelName,
                    "provider", providerName,
                    "error", error.getClass().getSimpleName()));
            return failure(modelName, providerName, "LLM_PROBE_FAILED", "模型检测失败，请检查提供商配置",
                    null, startedAt);
        }
    }

    private ProbeResult failure(String modelName, String providerName, String errorCode, String message,
                                Integer statusCode, long startedAt) {
        return new ProbeResult(false, modelName, providerName, elapsedMs(startedAt), "",
                errorCode, message, statusCode);
    }

    private static String friendlyMessage(String errorCode) {
        String friendly = LLMFailureMessages.friendlyMessage(errorCode);
        return friendly != null ? friendly : "模型检测失败，请检查提供商配置";
    }

    private static Integer httpStatus(String errorCode) {
        if (errorCode == null || !errorCode.startsWith("LLM_HTTP_")) return null;
        try {
            return Integer.valueOf(errorCode.substring("LLM_HTTP_".length()));
        } catch (NumberFormatException ignored) {
            return null;
        }
    }

    private static long elapsedMs(long startedAt) {
        return Math.max(0L, (System.nanoTime() - startedAt) / 1_000_000L);
    }

    private static String trim(String value) {
        return value == null ? "" : value.trim();
    }

    private static String preview(String value) {
        if (value == null) return "";
        String normalized = value.replaceAll("\\s+", " ").trim();
        return normalized.length() <= MAX_PREVIEW_LENGTH
                ? normalized : normalized.substring(0, MAX_PREVIEW_LENGTH) + "...";
    }

    public record ProbeResult(boolean ok, String model, String provider, long latencyMs,
                              String responsePreview, String errorCode, String message,
                              Integer statusCode) {
    }
}
