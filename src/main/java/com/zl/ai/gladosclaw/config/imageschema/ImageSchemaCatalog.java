package com.zl.ai.gladosclaw.config.imageschema;

import com.zl.ai.gladosclaw.config.ImageGenerationProtocol;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

/**
 * 内置模型能力模板目录（需求 §6 步骤 3）：优先读取内置模板，接口不可用时
 * 采用显式人工选择的模型模板，并标注来源与证据等级。
 *
 * <p>模板取材《生图协议差异矩阵-2026-10》Phase 0 清点结果；每条模板的证据
 * 等级如实反映覆盖情况，<b>未经验证的能力不得标 TESTED</b>。模板只用于
 * 配置向导的初始值，最终能力以用户确认后写入的 Schema 为准。</p>
 */
public final class ImageSchemaCatalog {

    private ImageSchemaCatalog() {
    }

    /** 一条模板：协议 + 模型名前缀匹配 + 预置 Schema。 */
    public record Template(String id, String label, String protocol, String modelPrefix,
                           String source, ImageModelSchema schema) {

        /** 该模板是否适用于给定模型（协议一致 + 前缀匹配或模板不限模型）。 */
        public boolean matches(ImageGenerationProtocol candidateProtocol, String model) {
            if (candidateProtocol == null || !candidateProtocol.wireValue().equals(protocol)) return false;
            if (modelPrefix == null || modelPrefix.isBlank()) return true;
            return model != null && model.toLowerCase(Locale.ROOT)
                    .startsWith(modelPrefix.toLowerCase(Locale.ROOT));
        }
    }

    private static final List<Template> TEMPLATES = buildTemplates();

    public static List<Template> templates() {
        return TEMPLATES;
    }

    /**
     * 按协议与模型名匹配模板；无匹配返回 empty（调用方回落到派生 Schema）。
     */
    public static Optional<Template> match(ImageGenerationProtocol protocol, String model) {
        return TEMPLATES.stream().filter(t -> t.matches(protocol, model)).findFirst();
    }

    private static List<Template> buildTemplates() {
        List<Template> templates = new ArrayList<>();
        templates.add(qwenImage("qwen-image", "阿里云百炼 qwen-image（新版多模态）"));
        templates.add(qwenImage("wan2.6", "阿里云百炼 wan2.6"));
        templates.add(openAiImages());
        templates.add(volcSeedream());
        templates.add(dashscopeLegacy());
        templates.add(sdWebui());
        templates.add(comfyui());
        templates.add(googleGenerateContent());
        return List.copyOf(templates);
    }

    /** qwen-image 全系：参数取自 QwenImageProtocol.validateParams 与 QWI 系列测试（证据 TESTED）。 */
    private static Template qwenImage(String prefix, String label) {
        boolean wan26 = "wan2.6".equals(prefix);
        ImageModelSchema schema = new ImageModelSchema();
        schema.setProtocol(ImageGenerationProtocol.DASHSCOPE_MM.wireValue());

        ImageCapabilitySchema capabilities = new ImageCapabilitySchema();
        capabilities.setTasks(wan26 ? List.of("t2i") : List.of("t2i", "i2i"));
        capabilities.setMaskEdit(false);
        capabilities.setBatchCount(new ImageCapabilitySchema.Range(1, wan26 ? 4 : 6));
        capabilities.setReferenceImages(new ImageCapabilitySchema.ReferenceImages(0, wan26 ? 0 : 3));
        capabilities.setOutputFormats(List.of("png", "jpeg"));
        capabilities.setEvidence(EvidenceLevel.TESTED);
        capabilities.setSource("ImageRequestBuilderQwenImageTest / Phase 0 矩阵");
        schema.setCapabilities(capabilities);

        Map<String, ImageParameterSchema> parameters = new LinkedHashMap<>();
        ImageParameterSchema prompt = ImageParameterSchema.of("prompt",
                ImageParameterSchema.ParamType.STRING).required();
        // wan2.6 提示词上限 2100（超出上游自动截断，这里如实声明）
        if (wan26) prompt.setMaxLength(2100);
        parameters.put("prompt", prompt);
        parameters.put("n", ImageParameterSchema.of("n", ImageParameterSchema.ParamType.INTEGER)
                .range(1, wan26 ? 4 : 6));
        parameters.put("size", ImageParameterSchema.of("size", ImageParameterSchema.ParamType.STRING));
        parameters.put("negativePrompt", ImageParameterSchema.of("negativePrompt",
                ImageParameterSchema.ParamType.STRING));
        parameters.put("seed", ImageParameterSchema.of("seed", ImageParameterSchema.ParamType.INTEGER));
        parameters.put("watermark", ImageParameterSchema.of("watermark", ImageParameterSchema.ParamType.BOOLEAN));
        parameters.put("promptExtend", ImageParameterSchema.of("promptExtend",
                ImageParameterSchema.ParamType.BOOLEAN));
        parameters.put("promptExtendMode", ImageParameterSchema.of("promptExtendMode",
                ImageParameterSchema.ParamType.ENUM).values("direct", "agent"));
        parameters.put("enableThinking", ImageParameterSchema.of("enableThinking",
                ImageParameterSchema.ParamType.BOOLEAN));
        parameters.put("steps", ImageParameterSchema.of("steps",
                ImageParameterSchema.ParamType.INTEGER).unsupported());
        parameters.put("mask", ImageParameterSchema.of("mask",
                ImageParameterSchema.ParamType.IMAGE).unsupported());
        schema.setParameters(parameters);
        return new Template(prefix, label, ImageGenerationProtocol.DASHSCOPE_MM.wireValue(),
                prefix, "内置模板（Phase 0 矩阵 + QWI 测试）", schema);
    }

    private static Template openAiImages() {
        ImageModelSchema schema = new ImageModelSchema();
        schema.setProtocol(ImageGenerationProtocol.OPENAI_IMAGES.wireValue());

        ImageCapabilitySchema capabilities = new ImageCapabilitySchema();
        capabilities.setTasks(List.of("t2i", "i2i"));
        capabilities.setMaskEdit(true);
        capabilities.setBatchCount(new ImageCapabilitySchema.Range(1, 6));
        capabilities.setReferenceImages(new ImageCapabilitySchema.ReferenceImages(0, 4));
        capabilities.setOutputFormats(List.of("png", "jpeg", "webp"));
        capabilities.setEvidence(EvidenceLevel.DOCUMENTED);
        capabilities.setSource("OpenAI Images API 文档（本地未实测）");
        schema.setCapabilities(capabilities);

        Map<String, ImageParameterSchema> parameters = new LinkedHashMap<>();
        parameters.put("prompt", ImageParameterSchema.of("prompt",
                ImageParameterSchema.ParamType.STRING).required());
        parameters.put("n", ImageParameterSchema.of("n", ImageParameterSchema.ParamType.INTEGER).range(1, 6));
        parameters.put("size", ImageParameterSchema.of("size", ImageParameterSchema.ParamType.STRING));
        parameters.put("mask", ImageParameterSchema.of("mask", ImageParameterSchema.ParamType.IMAGE)
                .requires("capability.maskEdit"));
        parameters.put("negativePrompt", ImageParameterSchema.of("negativePrompt",
                ImageParameterSchema.ParamType.STRING).unsupported());
        parameters.put("seed", ImageParameterSchema.of("seed",
                ImageParameterSchema.ParamType.INTEGER).unsupported());
        parameters.put("steps", ImageParameterSchema.of("steps",
                ImageParameterSchema.ParamType.INTEGER).unsupported());
        schema.setParameters(parameters);
        return new Template("openai-images", "OpenAI Images（gpt-image 等）",
                ImageGenerationProtocol.OPENAI_IMAGES.wireValue(), null,
                "内置模板（官方文档；本地未实测）", schema);
    }

    private static Template volcSeedream() {
        ImageModelSchema schema = new ImageModelSchema();
        schema.setProtocol(ImageGenerationProtocol.VOLC_SEEDREAM.wireValue());

        ImageCapabilitySchema capabilities = new ImageCapabilitySchema();
        capabilities.setTasks(List.of("t2i", "i2i"));
        capabilities.setMaskEdit(false);
        capabilities.setBatchCount(new ImageCapabilitySchema.Range(1, 6));
        capabilities.setReferenceImages(new ImageCapabilitySchema.ReferenceImages(0, 4));
        capabilities.setEvidence(EvidenceLevel.DERIVED);
        capabilities.setSource("Phase 0 矩阵（仅代码，无 stub 契约测试）");
        schema.setCapabilities(capabilities);

        Map<String, ImageParameterSchema> parameters = new LinkedHashMap<>();
        parameters.put("prompt", ImageParameterSchema.of("prompt",
                ImageParameterSchema.ParamType.STRING).required());
        parameters.put("n", ImageParameterSchema.of("n", ImageParameterSchema.ParamType.INTEGER).range(1, 6));
        parameters.put("size", ImageParameterSchema.of("size", ImageParameterSchema.ParamType.STRING));
        parameters.put("negativePrompt", ImageParameterSchema.of("negativePrompt",
                ImageParameterSchema.ParamType.STRING).unsupported());
        parameters.put("seed", ImageParameterSchema.of("seed",
                ImageParameterSchema.ParamType.INTEGER).unsupported());
        parameters.put("mask", ImageParameterSchema.of("mask",
                ImageParameterSchema.ParamType.IMAGE).unsupported());
        schema.setParameters(parameters);
        return new Template("volc-seedream", "火山方舟 Seedream",
                ImageGenerationProtocol.VOLC_SEEDREAM.wireValue(), "seedream",
                "内置模板（Phase 0 矩阵）", schema);
    }

    private static Template dashscopeLegacy() {
        ImageModelSchema schema = new ImageModelSchema();
        schema.setProtocol(ImageGenerationProtocol.DASHSCOPE.wireValue());

        ImageCapabilitySchema capabilities = new ImageCapabilitySchema();
        capabilities.setTasks(List.of("t2i", "i2i"));
        capabilities.setMaskEdit(false);
        capabilities.setBatchCount(new ImageCapabilitySchema.Range(1, 6));
        // 旧异步协议只取第一张参考图
        capabilities.setReferenceImages(new ImageCapabilitySchema.ReferenceImages(0, 1));
        capabilities.setEvidence(EvidenceLevel.DERIVED);
        capabilities.setSource("Phase 0 矩阵（仅代码，无 stub 契约测试）");
        schema.setCapabilities(capabilities);

        Map<String, ImageParameterSchema> parameters = new LinkedHashMap<>();
        parameters.put("prompt", ImageParameterSchema.of("prompt",
                ImageParameterSchema.ParamType.STRING).required());
        parameters.put("n", ImageParameterSchema.of("n", ImageParameterSchema.ParamType.INTEGER).range(1, 6));
        parameters.put("size", ImageParameterSchema.of("size", ImageParameterSchema.ParamType.STRING));
        parameters.put("negativePrompt", ImageParameterSchema.of("negativePrompt",
                ImageParameterSchema.ParamType.STRING));
        parameters.put("seed", ImageParameterSchema.of("seed",
                ImageParameterSchema.ParamType.INTEGER).unsupported());
        parameters.put("mask", ImageParameterSchema.of("mask",
                ImageParameterSchema.ParamType.IMAGE).unsupported());
        schema.setParameters(parameters);
        return new Template("dashscope-task", "阿里云百炼（旧异步任务协议）",
                ImageGenerationProtocol.DASHSCOPE.wireValue(), null,
                "内置模板（Phase 0 矩阵）", schema);
    }

    private static Template sdWebui() {
        ImageModelSchema schema = new ImageModelSchema();
        schema.setProtocol(ImageGenerationProtocol.SD_WEBUI.wireValue());

        ImageCapabilitySchema capabilities = new ImageCapabilitySchema();
        capabilities.setTasks(List.of("t2i", "i2i"));
        capabilities.setMaskEdit(false);
        // WebUI 无 n 参数，固定单张
        capabilities.setBatchCount(new ImageCapabilitySchema.Range(1, 1));
        capabilities.setReferenceImages(new ImageCapabilitySchema.ReferenceImages(0, 4));
        capabilities.setEvidence(EvidenceLevel.DOCUMENTED);
        capabilities.setSource("SD WebUI API 文档（/txt2img、/img2img）");
        schema.setCapabilities(capabilities);

        Map<String, ImageParameterSchema> parameters = new LinkedHashMap<>();
        parameters.put("prompt", ImageParameterSchema.of("prompt",
                ImageParameterSchema.ParamType.STRING).required());
        parameters.put("negativePrompt", ImageParameterSchema.of("negativePrompt",
                ImageParameterSchema.ParamType.STRING));
        parameters.put("size", ImageParameterSchema.of("size", ImageParameterSchema.ParamType.STRING));
        parameters.put("n", ImageParameterSchema.of("n",
                ImageParameterSchema.ParamType.INTEGER).unsupported());
        parameters.put("seed", ImageParameterSchema.of("seed",
                ImageParameterSchema.ParamType.INTEGER).unsupported());
        parameters.put("mask", ImageParameterSchema.of("mask",
                ImageParameterSchema.ParamType.IMAGE).unsupported());
        schema.setParameters(parameters);
        return new Template("sd-webui", "Stable Diffusion WebUI（本地）",
                ImageGenerationProtocol.SD_WEBUI.wireValue(), null,
                "内置模板（WebUI API 文档）", schema);
    }

    private static Template comfyui() {
        ImageModelSchema schema = new ImageModelSchema();
        schema.setProtocol(ImageGenerationProtocol.COMFYUI.wireValue());

        ImageCapabilitySchema capabilities = new ImageCapabilitySchema();
        capabilities.setTasks(List.of("t2i", "i2i"));
        capabilities.setMaskEdit(false);
        capabilities.setBatchCount(new ImageCapabilitySchema.Range(1, 6));
        // ComfyUI 只取第一张参考图
        capabilities.setReferenceImages(new ImageCapabilitySchema.ReferenceImages(0, 1));
        capabilities.setEvidence(EvidenceLevel.DERIVED);
        capabilities.setSource("Phase 0 矩阵（工作流参数硬编码，无 stub 契约测试）");
        schema.setCapabilities(capabilities);

        Map<String, ImageParameterSchema> parameters = new LinkedHashMap<>();
        parameters.put("prompt", ImageParameterSchema.of("prompt",
                ImageParameterSchema.ParamType.STRING).required());
        // T2I 走 EmptyLatentImage.batch_size；I2I 固定单张
        parameters.put("n", ImageParameterSchema.of("n", ImageParameterSchema.ParamType.INTEGER)
                .range(1, 6).requires("task=t2i"));
        parameters.put("negativePrompt", ImageParameterSchema.of("negativePrompt",
                ImageParameterSchema.ParamType.STRING));
        parameters.put("size", ImageParameterSchema.of("size", ImageParameterSchema.ParamType.STRING));
        parameters.put("seed", ImageParameterSchema.of("seed",
                ImageParameterSchema.ParamType.INTEGER).unsupported());
        parameters.put("steps", ImageParameterSchema.of("steps",
                ImageParameterSchema.ParamType.INTEGER).unsupported());
        parameters.put("mask", ImageParameterSchema.of("mask",
                ImageParameterSchema.ParamType.IMAGE).unsupported());
        schema.setParameters(parameters);
        return new Template("comfyui", "ComfyUI（本地工作流）",
                ImageGenerationProtocol.COMFYUI.wireValue(), null,
                "内置模板（Phase 0 矩阵）", schema);
    }

    private static Template googleGenerateContent() {
        ImageModelSchema schema = new ImageModelSchema();
        schema.setProtocol(ImageGenerationProtocol.GOOGLE_GENERATE_CONTENT.wireValue());

        ImageCapabilitySchema capabilities = new ImageCapabilitySchema();
        capabilities.setTasks(List.of("t2i", "i2i"));
        capabilities.setMaskEdit(false);
        // Gemini 无 n/size 参数，固定单张
        capabilities.setBatchCount(new ImageCapabilitySchema.Range(1, 1));
        capabilities.setReferenceImages(new ImageCapabilitySchema.ReferenceImages(0, 4));
        capabilities.setEvidence(EvidenceLevel.DOCUMENTED);
        capabilities.setSource("Gemini generateContent 文档（responseModalities 含 IMAGE）");
        schema.setCapabilities(capabilities);

        Map<String, ImageParameterSchema> parameters = new LinkedHashMap<>();
        parameters.put("prompt", ImageParameterSchema.of("prompt",
                ImageParameterSchema.ParamType.STRING).required());
        parameters.put("n", ImageParameterSchema.of("n",
                ImageParameterSchema.ParamType.INTEGER).unsupported());
        parameters.put("size", ImageParameterSchema.of("size",
                ImageParameterSchema.ParamType.STRING).unsupported());
        parameters.put("negativePrompt", ImageParameterSchema.of("negativePrompt",
                ImageParameterSchema.ParamType.STRING).unsupported());
        parameters.put("seed", ImageParameterSchema.of("seed",
                ImageParameterSchema.ParamType.INTEGER).unsupported());
        parameters.put("mask", ImageParameterSchema.of("mask",
                ImageParameterSchema.ParamType.IMAGE).unsupported());
        schema.setParameters(parameters);
        return new Template("google-generate-content", "Google Gemini（generateContent）",
                ImageGenerationProtocol.GOOGLE_GENERATE_CONTENT.wireValue(), null,
                "内置模板（官方文档；本地未实测）", schema);
    }
}
