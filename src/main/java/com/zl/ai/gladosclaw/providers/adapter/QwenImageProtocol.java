package com.zl.ai.gladosclaw.providers.adapter;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.zl.ai.gladosclaw.config.ModelsConfig;
import com.zl.ai.gladosclaw.providers.ImageGenerationRequest;
import com.zl.ai.gladosclaw.providers.ImageGenerationResult;
import com.zl.ai.gladosclaw.logger.GladosClawLogger;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 阿里云百炼新版多模态协议（qwen-image 全系 + wan2.6）的共享编解码。
 *
 * <p>独立成类的原因：同一份请求体既被同步协议适配器（{@code dashscope_mm}）使用，
 * 也被声明式异步任务引擎当成「基础提交体」（{@link #buildBody} —— 异步引擎在其上
 * 注入 {@code async:true} 等字段，需求 §6.1）。两处必须永远一致，所以只留一份实现。</p>
 */
public final class QwenImageProtocol {

    private static final GladosClawLogger logger = GladosClawLogger.getLogger("agent.image");

    private QwenImageProtocol() {
    }

    /** 构造新版多模态请求体（QWI-05）：model + input.messages[].content[] + parameters。 */
    public static ObjectNode buildBody(ImageGenerationRequest request,
                                       ModelsConfig.ModelDefinition definition) throws IOException {
        validateParams(request, definition);
        String model = definition.getModel();
        ObjectNode body = AdapterSupport.MAPPER.createObjectNode();
        body.put("model", model);

        ObjectNode input = body.putObject("input");
        ArrayNode messages = input.putArray("messages");
        ObjectNode message = messages.addObject();
        message.put("role", "user");
        ArrayNode content = message.putArray("content");
        if (request.isImageToImage()) {
            for (ImageGenerationRequest.ImageInput image : request.getReferenceImages()) {
                String ref;
                if (image.hasUrl()) ref = image.getUrl();
                else if (image.hasBase64()) ref = image.toDataUrl();
                else throw new IOException("参考图为空或无法读取");
                content.addObject().put("image", ref);
            }
        }
        content.addObject().put("text", request.getPrompt());

        ObjectNode parameters = body.putObject("parameters");
        parameters.put("n", request.effectiveCount());
        int[] size = request.parseSize();
        if (size != null) parameters.put("size", size[0] + "*" + size[1]);
        String negative = request.getNegativePrompt();
        if (negative != null && !negative.isBlank() && supportsNegativePrompt(model)) {
            parameters.put("negative_prompt", negative);
        }
        if (request.getPromptExtend() != null) parameters.put("prompt_extend", request.getPromptExtend());
        if (request.getPromptExtendMode() != null && !request.getPromptExtendMode().isBlank()) {
            parameters.put("prompt_extend_mode", request.getPromptExtendMode());
        }
        if (request.getEnableThinking() != null) parameters.put("enable_thinking", request.getEnableThinking());
        if (request.getSeed() != null) parameters.put("seed", request.getSeed());
        if (request.getWatermark() != null) parameters.put("watermark", request.getWatermark());
        return body;
    }

    /** 解析新版多模态响应（QWI-06）：output.choices[].message.content[] 中 type=image 项。 */
    public static List<ImageGenerationResult.ImageOutput> parseResponse(JsonNode node) throws IOException {
        List<ImageGenerationResult.ImageOutput> images = new ArrayList<>();
        for (JsonNode choice : node.path("output").path("choices")) {
            for (JsonNode item : choice.path("message").path("content")) {
                if (!"image".equals(item.path("type").asText(null))) continue;
                String url = item.path("image").asText(null);
                if (url != null && !url.isBlank()) {
                    images.add(AdapterSupport.downloadAsOutput(url));
                }
            }
        }
        return images;
    }

    /** 按模型分组的参数校验（QWI-04/07/12/13/14/15）；违规抛出可读错误。 */
    public static void validateParams(ImageGenerationRequest request,
                                      ModelsConfig.ModelDefinition definition) throws IOException {
        String model = definition.getModel();
        boolean qwen = isQwenImageModel(model);
        boolean wan26 = isWan26(model);

        // IGF-10：effectiveCount() 全局上限已放宽到 6，这里按模型收敛 n——
        // qwen-image 支持 1~6，wan2.6 仅支持 1~4，其余协议保守按 1~4。
        int n = request.effectiveCount();
        int maxN = qwen ? 6 : 4;
        if (n > maxN) {
            throw new IOException("模型 " + model + " 单次最多生成 " + maxN + " 张，当前 " + n);
        }
        if (request.isImageToImage()) {
            if (!qwen) {
                throw new IOException("模型 " + model + " 仅支持文生图（T2I），不支持图生图");
            }
            int refCount = request.getReferenceImages().size();
            int maxRef = isQwenImage30(model) ? 3 : 10;
            if (refCount > maxRef) {
                throw new IOException("模型 " + model + " 图生图最多 " + maxRef + " 张参考图，当前 " + refCount);
            }
        }
        if (!qwen) {
            if (request.getPromptExtendMode() != null && !request.getPromptExtendMode().isBlank()) {
                logger.warn("prompt_extend_mode 仅 qwen-image 支持，已忽略", Map.of("model", model));
            }
            if (request.getEnableThinking() != null) {
                logger.warn("enable_thinking 仅 qwen-image 支持，已忽略", Map.of("model", model));
            }
        } else if ("agent".equalsIgnoreCase(request.getPromptExtendMode()) && request.isImageToImage()) {
            throw new IOException("prompt_extend_mode=agent 仅支持文生图（T2I）");
        }
        if (request.getNegativePrompt() != null && !request.getNegativePrompt().isBlank()
                && qwen && !isQwenImage30(model)) {
            logger.warn("negative_prompt 仅 qwen-image 3.0 / wanx 支持，当前模型忽略", Map.of("model", model));
        }
        int[] size = request.parseSize();
        if (size != null) {
            validateSize(model, qwen, wan26, size[0], size[1]);
        }
        if (wan26 && request.getPrompt() != null && request.getPrompt().length() > 2100) {
            logger.warn("提示词超过 wan2.6 的 2100 字符上限，上游将自动截断", Map.of("model", model));
        }
    }

    /** qwen-image 与 wan2.6 的 size 分组校验（第 4 节参数对照表）。 */
    public static void validateSize(String model, boolean qwen, boolean wan26, int w, int h) throws IOException {
        long pixels = (long) w * h;
        if (qwen) {
            if (pixels < 512L * 512 || pixels > 2048L * 2048) {
                throw new IOException("模型 " + model + " 尺寸总像素需在 512²~2048² 之间，当前 " + w + "*" + h);
            }
            if (w / (double) h > 8.0 || h / (double) w > 8.0) {
                throw new IOException("模型 " + model + " 宽高比需在 1:8~8:1 之间，当前 " + w + "*" + h);
            }
        } else if (wan26) {
            if (pixels < 1280L * 1280 || pixels > 1440L * 1440) {
                throw new IOException("模型 " + model + " 尺寸总像素需在 1280²~1440² 之间，当前 " + w + "*" + h);
            }
            if (w / (double) h > 4.0 || h / (double) w > 4.0) {
                throw new IOException("模型 " + model + " 宽高比需在 1:4~4:1 之间，当前 " + w + "*" + h);
            }
        }
    }

    /** 是否为 qwen-image 系列模型（新版多模态协议）。 */
    public static boolean isQwenImageModel(String model) {
        return model != null && model.startsWith("qwen-image");
    }

    /** 是否为 qwen-image 3.0 系列（3.0 / 3.0-pro）。 */
    public static boolean isQwenImage30(String model) {
        return model != null && model.startsWith("qwen-image-3");
    }

    /** 是否为 wan2.6 系列。 */
    public static boolean isWan26(String model) {
        return model != null && model.startsWith("wan2.6");
    }

    /** negative_prompt 是否对当前模型可用（qwen 3.0 + wan2.6）。 */
    public static boolean supportsNegativePrompt(String model) {
        if (model == null) return false;
        if (isQwenImageModel(model)) return isQwenImage30(model);
        return isWan26(model);
    }

    /**
     * QWI-22：DashScope {@code {code,message}} 或 OpenAI 兼容 {@code {error:{...}}}
     * 映射为可读错误（已脱敏、已限长）。
     */
    public static String errorMessage(JsonNode node, String raw) {
        String code = node.path("code").asText(null);
        if (code == null || code.isBlank()) code = node.path("error").path("code").asText(null);
        String message = node.path("message").asText(null);
        if (message == null || message.isBlank()) message = node.path("error").path("message").asText(null);
        String mapped = mapErrorCode(code);
        if (mapped != null) {
            return (message == null || message.isBlank()) ? mapped : mapped + "：" + message;
        }
        return (message == null || message.isBlank()) ? AdapterSupport.preview(raw) : message;
    }

    public static String mapErrorCode(String code) {
        if (code == null || code.isBlank()) return null;
        return switch (code) {
            case "InvalidParameter" -> "请求参数不合法";
            case "InvalidApiKey" -> "API Key 无效或缺失";
            case "InternalError", "InternalError.Timeout" -> "服务内部错误或超时";
            case "IPInfringementSuspect", "DataInspectionFailed" ->
                    "提示词改写引入疑似受版权/审核内容，可关闭 prompt_extend 重试";
            default -> null;
        };
    }

    /** QWI-21：记录新版协议返回的图片计量。 */
    public static void logUsage(JsonNode node) {
        JsonNode usage = node.path("usage");
        if (usage.isObject()) {
            logger.info("qwen-image usage", Map.of(
                    "image_count", usage.path("image_count").asInt(0),
                    "total_tokens", usage.path("total_tokens").asInt(0)));
        }
    }
}
