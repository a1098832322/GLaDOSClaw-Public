package com.zl.ai.gladosclaw.providers.imagetask;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.zl.ai.gladosclaw.config.ModelsConfig;
import com.zl.ai.gladosclaw.config.ProvidersConfig;
import com.zl.ai.gladosclaw.logger.GladosClawLogger;
import com.zl.ai.gladosclaw.providers.ImageGenerationRequest;
import com.zl.ai.gladosclaw.providers.ImageGenerationResult;
import com.zl.ai.gladosclaw.providers.ImageRequestBuilder;
import com.zl.ai.gladosclaw.runtime.CancellationToken;

import java.io.IOException;
import java.util.Map;

/**
 * 异步生图配置的"测试配置"动作（需求 §7.2 / §16.6）。
 *
 * <p>只在用户显式点击时调用：会真实提交一次生图任务并轮询到结果，可能产生费用。
 * 绝不随页面打开、保存模型或启动应用自动触发。测试结果按需求 §7.2 的分类返回，
 * 便于前端给出可操作提示；测试产出的图片只做校验，不落盘、不登记归属。</p>
 */
public final class ImageTaskProbeService {

    private static final GladosClawLogger logger = GladosClawLogger.getLogger("agent.image.task");

    /** 结果分类（需求 §7.2 的七类 + 供应商侧任务失败）。 */
    public enum Category {
        CONNECTION_AUTH_FAILED,
        NO_TASK_ID,
        TASK_QUERY_FAILED,
        TASK_FAILED,
        TIMEOUT,
        COMPLETED_NO_IMAGES,
        DOWNLOAD_FAILED,
        COMPLETED,
        CANCELLED
    }

    /** 探测结果。 */
    public record ProbeResult(boolean ok, Category category, String message,
                              String taskId, long elapsedMs) {
        public Map<String, Object> toMap() {
            Map<String, Object> map = new java.util.LinkedHashMap<>();
            map.put("ok", ok);
            map.put("category", category.name());
            map.put("message", message == null ? "" : message);
            map.put("elapsedMs", elapsedMs);
            return map;
        }
    }

    private final ModelsConfig models;
    private final ProvidersConfig providers;
    private final ImageTaskEngine engine;

    public ImageTaskProbeService(ModelsConfig models, ProvidersConfig providers) {
        this(models, providers, new ImageTaskEngine());
    }

    ImageTaskProbeService(ModelsConfig models, ProvidersConfig providers, ImageTaskEngine engine) {
        this.models = models;
        this.providers = providers;
        this.engine = engine;
    }

    /**
     * 对指定模型执行一次真实连通测试。
     *
     * @throws IllegalArgumentException 模型不存在、不是图像模型或未配置异步执行
     */
    public ProbeResult test(String modelName) {
        ModelsConfig.ModelDefinition definition = models.getDefinitions().get(modelName);
        if (definition == null) {
            throw new IllegalArgumentException("模型不存在：" + modelName);
        }
        if (!definition.isImageCapable()) {
            throw new IllegalArgumentException("该模型不是图像模型，无法测试生图执行配置");
        }
        String violation = definition.imageExecutionViolation().orElse(null);
        if (violation != null) {
            throw new IllegalArgumentException(violation);
        }
        if (!definition.isAsyncExecution()) {
            throw new IllegalArgumentException("该模型当前是同步模式，无需异步任务测试");
        }
        ProvidersConfig.ProviderConfig provider = providers.getByName(definition.getProvider());
        if (provider == null || provider.getApiBase() == null || provider.getApiBase().isBlank()) {
            throw new IllegalArgumentException("模型所属提供商缺少 api_base，无法发起测试");
        }

        long startedAt = System.currentTimeMillis();
        String correlationId = com.zl.ai.gladosclaw.providers.ProviderLogSanitizer.correlationId(Map.of());
        ImageTaskSpec spec = ImageTaskSpec.of(definition, provider, correlationId);
        // 固定最小请求：不读用户输入，避免把测试变成任意提示词入口
        ImageGenerationRequest request = new ImageGenerationRequest("connectivity test");
        request.setCount(1);
        ObjectNode baseBody;
        try {
            baseBody = ImageRequestBuilder.buildAsyncSubmitBody(request, definition);
        } catch (IOException e) {
            throw new IllegalArgumentException("提交体构建失败：" + e.getMessage(), e);
        }
        try {
            ImageGenerationResult result = engine.execute(spec, baseBody, request, new CancellationToken());
            long elapsed = System.currentTimeMillis() - startedAt;
            if (result == null || result.getImages().isEmpty()) {
                return new ProbeResult(false, Category.COMPLETED_NO_IMAGES,
                        "任务已完成但未返回可用图片", null, elapsed);
            }
            logger.info("Image task probe succeeded", Map.of(
                    "model", modelName, "elapsed_ms", elapsed,
                    "request_id", correlationId));
            return new ProbeResult(true, Category.COMPLETED,
                    "异步生图链路正常（已取回并校验 " + result.getImages().size() + " 张图片，测试图片不落盘）",
                    null, elapsed);
        } catch (ImageTaskException e) {
            long elapsed = System.currentTimeMillis() - startedAt;
            logger.warn("Image task probe failed", Map.of(
                    "model", modelName, "state", e.state().name(), "elapsed_ms", elapsed,
                    "request_id", correlationId));
            return new ProbeResult(false, classify(e), e.getMessage(), null, elapsed);
        } catch (RuntimeException e) {
            long elapsed = System.currentTimeMillis() - startedAt;
            return new ProbeResult(false, Category.TASK_QUERY_FAILED,
                    e.getMessage() == null ? "测试失败" : e.getMessage(), null, elapsed);
        }
    }

    /** 把阶段化失败映射到需求 §7.2 的分类。 */
    static Category classify(ImageTaskException e) {
        String message = e.getMessage() == null ? "" : e.getMessage();
        return switch (e.state()) {
            case TIMEOUT -> Category.TIMEOUT;
            case DOWNLOAD_FAILED -> Category.DOWNLOAD_FAILED;
            case CANCELLED -> Category.CANCELLED;
            case TASK_FAILED -> Category.TASK_FAILED;
            case RESULT_INVALID -> message.contains("图片结果") || message.contains("无有效图片")
                    ? Category.COMPLETED_NO_IMAGES : Category.DOWNLOAD_FAILED;
            case SUBMIT_FAILED -> message.contains("任务 ID")
                    ? Category.NO_TASK_ID : Category.CONNECTION_AUTH_FAILED;
            default -> Category.TASK_QUERY_FAILED;
        };
    }
}
