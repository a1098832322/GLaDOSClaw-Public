package com.zl.ai.gladosclaw.config.imageschema;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import com.zl.ai.gladosclaw.config.ImageGenerationProtocol;
import com.zl.ai.gladosclaw.config.ModelsConfig;

/**
 * 模型能力与参数 Schema 聚合根（需求 §4.1 / §8）：一份版本化 JSON，同时驱动
 * 前端动态表单与后端校验（需求 §5：UI 只解释 Schema，后端基于同一份规范验证，
 * 不信任前端送来的 schema 或 maxN）。
 *
 * <p>序列化进 {@code config.json} 的 {@code image_parameter_schema} 子树；
 * 旧配置缺失该字段时由 {@link #deriveFrom(ModelDefinition)} 从旧字段
 * （imageCapabilities / imageProtocol）推导兼容读取，推导值标注
 * {@link EvidenceLevel#DERIVED}。</p>
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public final class ImageModelSchema {

    /** 当前 schema 版本。 */
    public static final int CURRENT_SCHEMA_VERSION = 1;

    /** 派生默认的单次数量上限：与 DirectImageModeService.MAX_COUNT 及
     *  QwenImageProtocol.validateParams 非 qwen 分支一致。 */
    public static final int DERIVED_DEFAULT_MAX_COUNT = 4;

    /** 派生默认的参考图上限：数组透传协议的保守默认。 */
    public static final int DERIVED_DEFAULT_MAX_REFERENCES = 4;

    @JsonProperty("schema_version")
    private int schemaVersion = CURRENT_SCHEMA_VERSION;

    /** 协议 wire 值；Schema 声明「能力」，协议声明「怎么说话」，两者都要写明但不可互推。 */
    @JsonProperty("protocol")
    private String protocol;

    @JsonProperty("capabilities")
    private ImageCapabilitySchema capabilities;

    /** 参数契约，按规范名索引；LinkedHashMap 保持声明顺序（UI 渲染顺序）。 */
    @JsonProperty("parameters")
    private Map<String, ImageParameterSchema> parameters = new LinkedHashMap<>();

    /**
     * 供应商扩展字段白名单（需求 §5.1）：有命名空间、类型和允许名单，
     * 不给任意 JSON 透传入口。
     */
    @JsonProperty("provider_options")
    private List<String> providerOptions = new ArrayList<>();

    public ImageModelSchema() {
    }

    // ==================== 派生（旧配置兼容读取） ====================

    /**
     * 从旧版 ModelDefinition 字段（imageCapabilities / imageProtocol / model 名）
     * 推导一份保守 Schema，证据等级一律 DERIVED。
     *
     * <p>推导规则与 Phase 0 协议差异矩阵一致，只声明当前代码真实发送的参数；
     * 未经确认的能力不放大。模型名前缀（qwen-image / wan2.6）仅用于复刻
     * {@code QwenImageProtocol.validateParams} 的既有分组，属于迁移期兼容，不是新的
     * 「按名称推导能力」。</p>
     */
    public static ImageModelSchema deriveFrom(ModelsConfig.ModelDefinition definition) {
        ImageGenerationProtocol protocol = definition.getSafeImageProtocol();
        ImageModelSchema schema = new ImageModelSchema();
        schema.protocol = protocol.wireValue();
        schema.capabilities = deriveCapabilities(definition, protocol);
        schema.parameters = deriveParameters(definition, protocol);
        return schema;
    }

    private static ImageCapabilitySchema deriveCapabilities(ModelsConfig.ModelDefinition definition,
                                                            ImageGenerationProtocol protocol) {
        ImageCapabilitySchema capabilities = new ImageCapabilitySchema();
        capabilities.setTasks(new ArrayList<>(definition.getImageCapabilities()));
        capabilities.setMaskEdit(protocol == ImageGenerationProtocol.OPENAI_IMAGES);
        boolean qwen = ImageRequestSchemaFacts.isQwenImageModel(definition.getModel());
        ImageCapabilitySchema.Range batch = new ImageCapabilitySchema.Range();
        batch.setMax(deriveMaxBatch(protocol, qwen));
        capabilities.setBatchCount(batch);
        ImageCapabilitySchema.ReferenceImages refs = new ImageCapabilitySchema.ReferenceImages();
        refs.setMax(switch (protocol) {
            case DASHSCOPE, COMFYUI -> 1;               // 代码只取第一张参考图
            case DASHSCOPE_MM -> qwen ? (ImageRequestSchemaFacts.isQwenImage30(definition.getModel()) ? 3 : 10) : 0;
            case OPENAI_IMAGES, VOLC_SEEDREAM, GOOGLE_GENERATE_CONTENT, SD_WEBUI -> DERIVED_DEFAULT_MAX_REFERENCES;
            case NONE, MEDIA_ADAPTER -> 0;
        });
        capabilities.setReferenceImages(refs);
        capabilities.setEvidence(EvidenceLevel.DERIVED);
        capabilities.setSource("derived from legacy image fields");
        return capabilities;
    }

    /**
     * 派生单次生成数量上限。
     *
     * <p>忠实反映当前代码真实发送范围：全局 {@code effectiveCount()} 上限为 6；
     * 仅 dashscope_mm 按模型分组收敛（qwen-image 1~6，wan2.6 及其余 1~4，
     * 与 {@code QwenImageProtocol.validateParams} 一致）；sd_webui / google 固定单张。</p>
     */
    private static int deriveMaxBatch(ImageGenerationProtocol protocol, boolean qwen) {
        return switch (protocol) {
            case DASHSCOPE_MM -> qwen ? 6 : DERIVED_DEFAULT_MAX_COUNT;
            case SD_WEBUI, GOOGLE_GENERATE_CONTENT -> 1;
            case NONE, MEDIA_ADAPTER -> 1;
            case OPENAI_IMAGES, VOLC_SEEDREAM, DASHSCOPE, COMFYUI -> 6;
        };
    }

    /** 复刻 {@code QwenImageProtocol.supportsNegativePrompt} 的分组条件。 */
    private static boolean supportsNegativePrompt(String model, boolean qwen, boolean wan26) {
        if (qwen) return ImageRequestSchemaFacts.isQwenImage30(model);
        return wan26;
    }

    private static Map<String, ImageParameterSchema> deriveParameters(ModelsConfig.ModelDefinition definition,
                                                                      ImageGenerationProtocol protocol) {
        Map<String, ImageParameterSchema> parameters = new LinkedHashMap<>();
        boolean qwen = ImageRequestSchemaFacts.isQwenImageModel(definition.getModel());
        boolean wan26 = ImageRequestSchemaFacts.isWan26(definition.getModel());
        boolean dashscopeMm = protocol == ImageGenerationProtocol.DASHSCOPE_MM;
        int maxBatch = deriveMaxBatch(protocol, qwen);

        ImageParameterSchema prompt = ImageParameterSchema.of("prompt", ImageParameterSchema.ParamType.STRING)
                .required().errorMessage("生图描述（prompt）不能为空");
        // 仅 wan2.6 有明确的 2100 字符上限；其余协议不设长度限制（避免凭空收紧）
        if (wan26) prompt.setMaxLength(2100);
        parameters.put("prompt", prompt);

        ImageParameterSchema n = ImageParameterSchema.of("n", ImageParameterSchema.ParamType.INTEGER)
                .range(1, maxBatch);
        n.setErrorMessage("生成数量超出该模型上限（1~" + maxBatch + "）");
        // sd_webui / google 无 n 参数（固定单张）
        if (protocol == ImageGenerationProtocol.SD_WEBUI
                || protocol == ImageGenerationProtocol.GOOGLE_GENERATE_CONTENT) {
            n.unsupported();
        } else if (protocol == ImageGenerationProtocol.COMFYUI) {
            // ComfyUI 的 T2I 走 EmptyLatentImage.batch_size；I2I 固定单张
            n.requires("task=t2i");
        }
        parameters.put("n", n);

        ImageParameterSchema size = ImageParameterSchema.of("size", ImageParameterSchema.ParamType.STRING);
        size.setErrorMessage("画面尺寸格式非法（应为 宽x高）");
        if (protocol == ImageGenerationProtocol.GOOGLE_GENERATE_CONTENT) {
            size.unsupported();
        }
        parameters.put("size", size);

        ImageParameterSchema negativePrompt =
                ImageParameterSchema.of("negativePrompt", ImageParameterSchema.ParamType.STRING);
        negativePrompt.setErrorMessage("该模型不支持 negative_prompt");
        // 与适配器层的真实发送条件对齐（OpenAiImagesAdapter / DashScopeAdapter / SdWebuiAdapter）：dashscope/sd_webui/comfyui 直接发送；
        // dashscope_mm 仅 qwen-image 3.0 与 wan2.6 会发送（其余模型旧行为是"告警后忽略"，
        // 这里改为显式不支持——不允许静默丢弃用户参数）
        boolean negativeSupported = switch (protocol) {
            case DASHSCOPE, SD_WEBUI, COMFYUI -> true;
            case DASHSCOPE_MM -> supportsNegativePrompt(definition.getModel(), qwen, wan26);
            default -> false;
        };
        if (!negativeSupported) negativePrompt.unsupported();
        parameters.put("negativePrompt", negativePrompt);

        ImageParameterSchema seed = ImageParameterSchema.of("seed", ImageParameterSchema.ParamType.INTEGER);
        if (!dashscopeMm) seed.unsupported();
        parameters.put("seed", seed);

        ImageParameterSchema steps = ImageParameterSchema.of("steps", ImageParameterSchema.ParamType.INTEGER)
                .unsupported().errorMessage("该模型不支持自定义 steps");
        parameters.put("steps", steps);

        ImageParameterSchema mask = ImageParameterSchema.of("mask", ImageParameterSchema.ParamType.IMAGE)
                .requires("capability.maskEdit")
                .errorMessage("mask 仅适用于支持遮罩的图生图模型");
        if (protocol != ImageGenerationProtocol.OPENAI_IMAGES) mask.unsupported();
        parameters.put("mask", mask);

        if (dashscopeMm) {
            parameters.put("promptExtend", ImageParameterSchema.of(
                    "promptExtend", ImageParameterSchema.ParamType.BOOLEAN));
            parameters.put("promptExtendMode", ImageParameterSchema.of(
                    "promptExtendMode", ImageParameterSchema.ParamType.ENUM).values("direct", "agent"));
            parameters.put("enableThinking", ImageParameterSchema.of(
                    "enableThinking", ImageParameterSchema.ParamType.BOOLEAN));
            parameters.put("watermark", ImageParameterSchema.of(
                    "watermark", ImageParameterSchema.ParamType.BOOLEAN));
        }
        return parameters;
    }

    // ==================== 校验与访问 ====================

    /**
     * 结构校验（保存配置时调用，需求 §6 步骤 6：静态校验）。返回首个错误；
     * 空表示通过。
     */
    public Optional<String> validate() {
        if (protocol == null || protocol.isBlank()) {
            return Optional.of("image_parameter_schema 缺少 protocol");
        }
        try {
            ImageGenerationProtocol.fromJson(protocol);
        } catch (IllegalArgumentException e) {
            return Optional.of("image_parameter_schema.protocol 不合法：" + protocol);
        }
        if (capabilities == null) {
            return Optional.of("image_parameter_schema 缺少 capabilities");
        }
        Optional<String> capabilityError = capabilities.validate();
        if (capabilityError.isPresent()) return capabilityError;
        if (parameters == null) {
            return Optional.of("image_parameter_schema 缺少 parameters");
        }
        for (ImageParameterSchema parameter : parameters.values()) {
            Optional<String> parameterError = parameter.validate();
            if (parameterError.isPresent()) return parameterError;
        }
        return Optional.empty();
    }

    public ImageParameterSchema parameter(String name) {
        return parameters == null ? null : parameters.get(name);
    }

    public boolean isProtocol(ImageGenerationProtocol expected) {
        return protocol != null && ImageGenerationProtocol.fromJson(protocol) == expected;
    }

    public ImageGenerationProtocol protocolValue() {
        return ImageGenerationProtocol.fromJson(protocol);
    }

    public int getSchemaVersion() { return schemaVersion; }
    public void setSchemaVersion(int schemaVersion) { this.schemaVersion = schemaVersion; }
    public String getProtocol() { return protocol; }
    public void setProtocol(String protocol) { this.protocol = protocol; }
    public ImageCapabilitySchema getCapabilities() { return capabilities; }
    public void setCapabilities(ImageCapabilitySchema capabilities) { this.capabilities = capabilities; }
    public Map<String, ImageParameterSchema> getParameters() { return parameters; }
    public void setParameters(Map<String, ImageParameterSchema> parameters) { this.parameters = parameters; }
    public List<String> getProviderOptions() { return providerOptions; }
    public void setProviderOptions(List<String> providerOptions) { this.providerOptions = providerOptions; }

    @JsonIgnore
    public boolean isEmpty() {
        return protocol == null && (capabilities == null || capabilities.getTasks().isEmpty());
    }
}
