package com.zl.ai.gladosclaw.config.imageschema;

import com.zl.ai.gladosclaw.config.ModelsConfig;
import com.zl.ai.gladosclaw.providers.ImageGenerationRequest;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 统一生图请求校验器（需求 §5 / §11）：以 {@link ImageModelSchema} 为唯一事实源，
 * 按字段返回机器码 + 用户可读原因 + 安全的修正建议。
 *
 * <p>硬性约定（设计文档 §5.2）：</p>
 * <ul>
 *   <li>校验失败<b>不</b>静默截断 n、不改变尺寸、不删除不支持参数、不回退模型；</li>
 *   <li>没有可靠修正值时不给建议（宁可只报错，不误导）；</li>
 *   <li>未声明的参数按 UNKNOWN_PARAM 拒绝——不允许前端显示但后端忽略，
 *       也不允许后端静默剥掉用户选项。</li>
 * </ul>
 */
public final class ImageRequestValidator {

    private ImageRequestValidator() {
    }

    /** 字段级错误（需求 §5.2：机器码 + 可读原因 + 修正建议）。 */
    public record FieldError(String field, String code, String message, String suggestion) {

        /** 汇总为人话消息（不含供应商原始响应）。 */
        public String describe() {
            return message + (suggestion == null || suggestion.isBlank() ? "" : "（" + suggestion + "）");
        }
    }

    /** 错误机器码。 */
    public enum Code {
        /** Schema 未声明该参数。 */
        UNKNOWN_PARAM,
        /** 声明了但该模型不支持。 */
        UNSUPPORTED_PARAM,
        /** 必填参数缺失。 */
        MISSING_REQUIRED,
        /** 类型不合法。 */
        INVALID_TYPE,
        /** 超出范围/长度/数量上限。 */
        OUT_OF_RANGE,
        /** 条件依赖不满足（requires）。 */
        CONDITION_UNMET
    }

    /** 本次请求对能力的使用方式（从 ImageGenerationRequest 提取）。 */
    public record Usage(String task, int referenceCount, boolean hasMask) {

        public static Usage from(ImageGenerationRequest request) {
            boolean i2i = request != null && request.isImageToImage();
            return new Usage(i2i ? "i2i" : "t2i",
                    request == null || request.getReferenceImages() == null
                            ? 0 : request.getReferenceImages().size(),
                    request != null && request.getMaskImage() != null);
        }
    }

    /**
     * 校验一次生图请求对指定模型 Schema 的合法性。
     *
     * @return 错误列表；空 = 通过。调用方不得对失败请求做任何静默改写
     */
    public static List<FieldError> validate(ImageModelSchema schema, Usage usage,
                                            Map<String, Object> canonicalParams) {
        List<FieldError> errors = new ArrayList<>();
        if (schema == null || schema.getCapabilities() == null) {
            // 无 Schema 时由调用方决定回退路径；这里如实报告无法校验
            errors.add(new FieldError("schema", Code.INVALID_TYPE.name(),
                    "模型缺少能力与参数 Schema，无法校验请求", null));
            return errors;
        }
        ImageCapabilitySchema capabilities = schema.getCapabilities();

        // 任务能力
        if (!capabilities.supportsTask(usage.task())) {
            errors.add(new FieldError("task", Code.UNSUPPORTED_PARAM.name(),
                    usage.task().equals("i2i")
                            ? "该模型仅支持文生图（T2I），不支持图生图"
                            : "该模型仅支持图生图（I2I），不支持文生图", null));
        }
        // mask 依赖
        if (usage.hasMask() && !capabilities.isMaskEdit()) {
            errors.add(new FieldError("mask", Code.CONDITION_UNMET.name(),
                    "该模型不支持遮罩编辑（mask）", null));
        }
        // 参考图数量
        if (usage.referenceCount() > capabilities.maxReferenceImages()) {
            errors.add(new FieldError("referenceImages", Code.OUT_OF_RANGE.name(),
                    "该模型图生图最多 " + capabilities.maxReferenceImages() + " 张参考图，当前 "
                            + usage.referenceCount(),
                    usage.referenceCount() > 1 && capabilities.maxReferenceImages() == 1
                            ? "仅保留 1 张参考图" : null));
        }

        if (canonicalParams != null) {
            for (Map.Entry<String, Object> entry : canonicalParams.entrySet()) {
                validateParameter(schema, capabilities, entry.getKey(), entry.getValue(), usage, errors);
            }
            // 必填检查
            for (ImageParameterSchema parameter : schema.getParameters().values()) {
                if (parameter.isRequired() && parameter.isSupported()
                        && canonicalParams.get(parameter.getName()) == null) {
                    errors.add(new FieldError(parameter.getName(), Code.MISSING_REQUIRED.name(),
                            parameterErrorMessage(parameter, "必填参数 " + parameter.getName() + " 缺失"),
                            null));
                }
            }
        }
        return errors;
    }

    /**
     * 便捷入口：从 {@link ImageGenerationRequest} 提取规范参数并校验。
     */
    public static List<FieldError> validateRequest(ImageModelSchema schema,
                                                   ImageGenerationRequest request) {
        return validate(schema, Usage.from(request), canonicalParamsOf(request));
    }

    /** 把请求转换为规范参数表（只包含用户显式给出的项；缺省项不出现）。 */
    public static Map<String, Object> canonicalParamsOf(ImageGenerationRequest request) {
        Map<String, Object> params = new LinkedHashMap<>();
        if (request == null) return params;
        if (request.getPrompt() != null) params.put("prompt", request.getPrompt());
        if (request.getCount() != null) params.put("n", request.getCount());
        if (request.getSize() != null && !request.getSize().isBlank()) params.put("size", request.getSize());
        if (request.getNegativePrompt() != null && !request.getNegativePrompt().isBlank()) {
            params.put("negativePrompt", request.getNegativePrompt());
        }
        if (request.getSeed() != null) params.put("seed", request.getSeed());
        if (request.getWatermark() != null) params.put("watermark", request.getWatermark());
        if (request.getPromptExtend() != null) params.put("promptExtend", request.getPromptExtend());
        if (request.getPromptExtendMode() != null && !request.getPromptExtendMode().isBlank()) {
            params.put("promptExtendMode", request.getPromptExtendMode());
        }
        if (request.getEnableThinking() != null) params.put("enableThinking", request.getEnableThinking());
        if (request.getMaskImage() != null) params.put("mask", Boolean.TRUE);
        return params;
    }

    private static void validateParameter(ImageModelSchema schema, ImageCapabilitySchema capabilities,
                                          String name, Object value, Usage usage,
                                          List<FieldError> errors) {
        ImageParameterSchema parameter = schema.parameter(name);
        if (parameter == null) {
            errors.add(new FieldError(name, Code.UNKNOWN_PARAM.name(),
                    "模型 Schema 未声明参数 " + name + "，已拒绝而不静默丢弃", null));
            return;
        }
        if (!parameter.isSupported()) {
            errors.add(new FieldError(name, Code.UNSUPPORTED_PARAM.name(),
                    parameterErrorMessage(parameter, "该模型不支持参数 " + name),
                    name.equals("seed") || name.equals("steps") ? "移除该参数后重试" : null));
            return;
        }
        // 条件依赖（静态可验证）
        if (parameter.getRequires() != null) {
            String requires = parameter.getRequires().trim();
            if (requires.startsWith("capability.")) {
                String flag = requires.substring("capability.".length());
                boolean met = switch (flag) {
                    case "maskEdit" -> capabilities.isMaskEdit();
                    default -> true; // 未知能力标志按 Schema 校验期白名单已拦截
                };
                if (!met) {
                    errors.add(new FieldError(name, Code.CONDITION_UNMET.name(),
                            parameterErrorMessage(parameter, "参数 " + name + " 的依赖条件不满足：" + requires),
                            null));
                    return;
                }
            } else if (requires.startsWith("task=")) {
                String task = requires.substring("task=".length());
                if (!task.equalsIgnoreCase(usage.task())) {
                    errors.add(new FieldError(name, Code.CONDITION_UNMET.name(),
                            parameterErrorMessage(parameter, "参数 " + name + " 仅适用于 "
                                    + task + " 任务，本次为 " + usage.task()), null));
                    return;
                }
            }
        }
        if (value == null) return;

        switch (parameter.getType()) {
            case BOOLEAN -> {
                if (!(value instanceof Boolean)) {
                    errors.add(new FieldError(name, Code.INVALID_TYPE.name(),
                            "参数 " + name + " 必须是布尔值", null));
                }
            }
            case INTEGER, NUMBER -> validateNumber(name, value, parameter, capabilities, errors);
            case ENUM -> {
                String text = String.valueOf(value);
                if (parameter.getValues() != null && !parameter.getValues().isEmpty()
                        && parameter.getValues().stream().noneMatch(v -> v.equalsIgnoreCase(text))) {
                    errors.add(new FieldError(name, Code.OUT_OF_RANGE.name(),
                            parameterErrorMessage(parameter, "参数 " + name + " 仅允许 "
                                    + parameter.getValues() + "，当前：" + text),
                            "改为 " + parameter.getValues().get(0)));
                }
            }
            case STRING -> {
                if (!(value instanceof String)) {
                    errors.add(new FieldError(name, Code.INVALID_TYPE.name(),
                            "参数 " + name + " 必须是字符串", null));
                    return;
                }
                if (parameter.getMaxLength() != null
                        && ((String) value).length() > parameter.getMaxLength()) {
                    errors.add(new FieldError(name, Code.OUT_OF_RANGE.name(),
                            parameterErrorMessage(parameter, "参数 " + name + " 最长 "
                                    + parameter.getMaxLength() + " 字符，当前 "
                                    + ((String) value).length()), null));
                }
            }
            case IMAGE -> {
                // 图片参数的存在性已由 Usage 表达；类型/大小/归属由上传链路校验
            }
        }
    }

    private static void validateNumber(String name, Object value, ImageParameterSchema parameter,
                                       ImageCapabilitySchema capabilities, List<FieldError> errors) {
        Double number;
        if (value instanceof Number num) {
            number = num.doubleValue();
            if (parameter.getType() == ImageParameterSchema.ParamType.INTEGER
                    && number != Math.floor(number)) {
                errors.add(new FieldError(name, Code.INVALID_TYPE.name(),
                        "参数 " + name + " 必须是整数", null));
                return;
            }
            if (!Double.isFinite(number)) {
                errors.add(new FieldError(name, Code.INVALID_TYPE.name(),
                        "参数 " + name + " 必须是有限数值", null));
                return;
            }
        } else {
            errors.add(new FieldError(name, Code.INVALID_TYPE.name(),
                    "参数 " + name + " 必须是数字", null));
            return;
        }
        // n 的上限取参数声明与能力 batchCount 的交集（都声明时从严）
        double min = parameter.getMin() != null ? parameter.getMin() : 0;
        double max = parameter.getMax() != null ? parameter.getMax() : Double.MAX_VALUE;
        if (name.equals("n")) {
            max = Math.min(max, capabilities.maxBatchCount());
            min = Math.max(min, capabilities.minBatchCount());
        }
        if (number < min || number > max) {
            boolean hasBound = parameter.getMax() != null || capabilities.maxBatchCount() > 0;
            errors.add(new FieldError(name, Code.OUT_OF_RANGE.name(),
                    parameterErrorMessage(parameter, "参数 " + name + " 超出范围（"
                            + trim(min) + "~" + trim(max) + "），当前：" + trim(number)),
                    hasBound && name.equals("n") ? "调整到 1~" + trim(max) + " 之间" : null));
        }
    }

    private static String parameterErrorMessage(ImageParameterSchema parameter, String fallback) {
        return parameter.getErrorMessage() == null || parameter.getErrorMessage().isBlank()
                ? fallback : parameter.getErrorMessage();
    }

    private static String trim(double value) {
        return value == Math.floor(value) && !Double.isInfinite(value)
                ? String.valueOf((long) value) : String.valueOf(value);
    }

    /** 汇总错误为单条消息（无错误时返回 null）。 */
    public static String describe(List<FieldError> errors) {
        if (errors == null || errors.isEmpty()) return null;
        List<String> parts = new ArrayList<>();
        for (FieldError error : errors) {
            parts.add(error.describe());
        }
        return String.join("；", parts);
    }

    /** 指定模型是否对请求校验通过（无 Schema 或校验错误均返回错误列表）。 */
    public static List<FieldError> validateForModel(ModelsConfig.ModelDefinition definition,
                                                    ImageGenerationRequest request) {
        if (definition != null && definition.usesCustomMediaAdapter()) {
            try {
                com.zl.ai.gladosclaw.providers.media.MediaAdapterInputs.validate(definition.getMediaAdapter().selected(),
                        com.zl.ai.gladosclaw.providers.media.MediaAdapterInputs.image(request));
                return List.of();
            } catch (IllegalArgumentException error) {
                return List.of(new FieldError("input", Code.INVALID_TYPE.name(), error.getMessage(), null));
            }
        }

        try {
            return validateRequest(definition.effectiveImageSchema(),
                    com.zl.ai.gladosclaw.providers.media.BuiltinMediaOptions.image(request, definition));
        } catch (IllegalArgumentException error) {
            return List.of(new FieldError("input", Code.INVALID_TYPE.name(), error.getMessage(), null));
        }
    }
}
