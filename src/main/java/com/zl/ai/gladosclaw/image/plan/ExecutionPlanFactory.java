package com.zl.ai.gladosclaw.image.plan;

import com.zl.ai.gladosclaw.providers.CostQuote;
import com.zl.ai.gladosclaw.config.ModelsConfig;
import com.zl.ai.gladosclaw.providers.ImageGenerationRequest;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 执行计划工厂（需求 §4.1）：把「已选型的模型 + 请求参数 + 费用报价」冻成一份
 * 不可变 {@link ExecutionPlan}。
 *
 * <p>刻意<b>不做</b>选型：选型规则（点名不回退、本地优先、mask 只认 openai_images）
 * 属 {@code ImageGenerationService}，这里只负责在被选中的模型上做快照。这样
 * 「谁被选中」与「选了之后怎么执行」两件事不会各写一份而互相漂移。</p>
 */
public final class ExecutionPlanFactory {

    private ExecutionPlanFactory() {
    }

    /**
     * 生成计划。
     *
     * @param modelName  选型结果（登记名）
     * @param definition 选中的模型定义；null 表示本次没有可用模型
     * @param costQuote  费用报价；null 视为未知（未知 ≠ 0）
     * @return 未选到模型时返回 null（由调用方以 INVALID_REQUEST 失败）
     */
    public static ExecutionPlan create(String taskId, ImageGenerationRequest request,
                                       String modelName, ModelsConfig.ModelDefinition definition,
                                       CostQuote costQuote) {
        if (request == null || modelName == null || modelName.isBlank() || definition == null) {
            return null;
        }
        String taskMode = request.isImageToImage() ? "I2I" : "T2I";
        return new ExecutionPlan(taskId, modelName, definition.getModel(), definition.getProvider(),
                definition.getSafeImageProtocol().wireValue(), taskMode,
                definition.isAsyncExecution(), parameters(request, definition), inputDescriptors(request),
                costQuote == null ? CostQuote.unknown("未计算") : costQuote,
                null, System.currentTimeMillis());
    }

    /**
     * 参与执行与 hash 的参数快照。
     *
     * <p>覆盖全部会改变上游报文的字段（含 AI 通过工具传入的模型参数），
     * 但不含任何凭据。</p>
     */
    private static Map<String, Object> parameters(ImageGenerationRequest request, ModelsConfig.ModelDefinition definition) {
        if (definition.getMediaAdapter() != null) {
            var input = com.zl.ai.gladosclaw.providers.media.MediaAdapterInputs.validate(definition.getMediaAdapter().selected(),
                    com.zl.ai.gladosclaw.providers.media.MediaAdapterInputs.image(request));
            input.remove("task");
            com.zl.ai.gladosclaw.providers.media.MediaAdapterInputs.ROLES.forEach(input::remove);
            Map<String, Object> values = com.zl.ai.gladosclaw.providers.media.MediaAdapterCatalog.JSON.convertValue(input,
                    new com.fasterxml.jackson.core.type.TypeReference<LinkedHashMap<String, Object>>() {});
            values.put("n", input.path("count").asInt(1));
            values.put("adapterFingerprint", fingerprint(com.zl.ai.gladosclaw.providers.media.MediaAdapterCatalog.JSON.valueToTree(definition.getMediaAdapter()).toString()));
            return values;
        }
        Map<String, Object> parameters = new LinkedHashMap<>();
        parameters.put("prompt", request.getPrompt());
        if (request.getNegativePrompt() != null) {
            parameters.put("negative_prompt", request.getNegativePrompt());
        }
        parameters.put("n", request.effectiveCount());
        if (request.getSize() != null) parameters.put("size", request.getSize());
        if (request.getModelName() != null) parameters.put("requested_model", request.getModelName());
        if (request.getPromptExtend() != null) parameters.put("prompt_extend", request.getPromptExtend());
        if (request.getPromptExtendMode() != null) {
            parameters.put("prompt_extend_mode", request.getPromptExtendMode());
        }
        if (request.getEnableThinking() != null) {
            parameters.put("enable_thinking", request.getEnableThinking());
        }
        if (request.getSeed() != null) parameters.put("seed", request.getSeed());
        if (request.getWatermark() != null) parameters.put("watermark", request.getWatermark());
        return parameters;
    }

    /**
     * 参考图与遮罩的<b>不可逆描述符</b>：序号 / MIME / 字节规模 / 内容指纹。
     *
     * <p>指纹让「换一张同尺寸的图」也会改变计划 hash（授权随之失效），
     * 同时不保留任何可还原内容：base64 只取其 SHA-256 前 16 位，URL 形态只取
     * URL 本身的 SHA-256（不发起下载，静态干跑仍然零外网）。</p>
     */
    private static List<String> inputDescriptors(ImageGenerationRequest request) {
        List<String> descriptors = new ArrayList<>();
        List<ImageGenerationRequest.ImageInput> references = request.getReferenceImages();
        for (int i = 0; i < references.size(); i++) {
            descriptors.add("reference[" + i + "]:" + describe(references.get(i)));
        }
        if (request.getMaskImage() != null) {
            descriptors.add("mask:" + describe(request.getMaskImage()));
        }
        return descriptors;
    }

    private static String describe(ImageGenerationRequest.ImageInput input) {
        String mime = input.getMimeType() == null || input.getMimeType().isBlank()
                ? "image/png" : input.getMimeType();
        if (input.hasBase64()) {
            // base64 长度 → 原始字节数（4 字符对应 3 字节）；指纹只留摘要
            long bytes = (long) input.getBase64Data().length() / 4 * 3;
            return mime + "/" + bytes + "B/" + fingerprint(input.getBase64Data());
        }
        if (input.hasUrl()) {
            return mime + "/url/" + fingerprint(input.getUrl());
        }
        return mime + "/empty";
    }

    private static String fingerprint(String value) {
        try {
            byte[] digest = java.security.MessageDigest.getInstance("SHA-256")
                    .digest(value.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            return java.util.HexFormat.of().formatHex(digest, 0, 8);
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }
}
