package com.zl.ai.gladosclaw.config.imageschema;

import com.zl.ai.gladosclaw.config.ImageGenerationProtocol;
import com.zl.ai.gladosclaw.config.ModelsConfig;
import com.zl.ai.gladosclaw.providers.ImageGenerationRequest;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 统一生图请求校验器（需求 §5.2 / §11.1）：
 *
 * <ul>
 *   <li>校验失败<b>不</b>静默截断/丢弃/改写参数；</li>
 *   <li>没有可靠修正值时不给建议；</li>
 *   <li>未声明的参数按 UNKNOWN_PARAM 拒绝；</li>
 *   <li>同一份 Schema 同时驱动 UI 与后端（数量上限 6 vs 4 是收敛样例）。</li>
 * </ul>
 */
@DisplayName("生图请求校验器")
class ImageRequestValidatorTest {

    // ==================== 工具 ====================

    private static ModelsConfig.ModelDefinition imageModel(String model,
                                                           ImageGenerationProtocol protocol,
                                                           String... capabilities) {
        ModelsConfig.ModelDefinition definition = new ModelsConfig.ModelDefinition("cctq", model, null);
        definition.setType(ModelsConfig.ModelDefinition.TYPE_IMAGE);
        definition.setImageCapabilities(new ArrayList<>(List.of(capabilities)));
        definition.setImageProtocol(protocol);
        return definition;
    }

    private static ImageGenerationRequest request(String prompt) {
        return new ImageGenerationRequest(prompt);
    }

    private static ImageGenerationRequest i2i(String prompt, int references) {
        ImageGenerationRequest request = request(prompt);
        List<ImageGenerationRequest.ImageInput> inputs = new ArrayList<>();
        for (int i = 0; i < references; i++) {
            inputs.add(ImageGenerationRequest.ImageInput.fromUrl("https://example.com/" + i + ".png"));
        }
        request.setReferenceImages(inputs);
        return request;
    }

    private static List<ImageRequestValidator.FieldError> validate(ModelsConfig.ModelDefinition definition,
                                                                   ImageGenerationRequest request) {
        return ImageRequestValidator.validateForModel(definition, request);
    }

    private static ImageRequestValidator.FieldError errorOn(List<ImageRequestValidator.FieldError> errors,
                                                            String field) {
        return errors.stream().filter(e -> field.equals(e.field())).findFirst().orElse(null);
    }

    private static void assertCode(List<ImageRequestValidator.FieldError> errors, String field,
                                   ImageRequestValidator.Code expected) {
        ImageRequestValidator.FieldError error = errorOn(errors, field);
        assertNotNull(error, field + " 应有校验错误：" + ImageRequestValidator.describe(errors));
        assertEquals(expected.name(), error.code(), field + "：" + error.message());
    }

    // ==================== 数量上限 ====================

    @Nested
    @DisplayName("数量上限（6 vs 4，Schema 单一事实源）")
    class BatchCount {

        @Test
        @DisplayName("qwen-image 允许 1~6；wan2.6 收敛到 1~4")
        void qwenAndWanHaveDifferentBatchCeilings() {
            ModelsConfig.ModelDefinition qwen = imageModel("qwen-image-3.0",
                    ImageGenerationProtocol.DASHSCOPE_MM, "t2i", "i2i");
            ModelsConfig.ModelDefinition wan = imageModel("wan2.6-t2i",
                    ImageGenerationProtocol.DASHSCOPE_MM, "t2i");

            ImageGenerationRequest atMax = request("一只猫");
            atMax.setCount(6);
            assertTrue(validate(qwen, atMax).isEmpty(), "qwen-image 上限为 6");

            ImageGenerationRequest overQwen = request("一只猫");
            overQwen.setCount(7);
            List<ImageRequestValidator.FieldError> errors = validate(qwen, overQwen);
            assertCode(errors, "n", ImageRequestValidator.Code.OUT_OF_RANGE);
            assertEquals("调整到 1~6 之间", errorOn(errors, "n").suggestion());
            assertTrue(errorOn(errors, "n").message().contains("6"), errorOn(errors, "n").message());

            ImageGenerationRequest overWan = request("一只猫");
            overWan.setCount(5);
            List<ImageRequestValidator.FieldError> wanErrors = validate(wan, overWan);
            assertCode(wanErrors, "n", ImageRequestValidator.Code.OUT_OF_RANGE);
            assertEquals("调整到 1~4 之间", errorOn(wanErrors, "n").suggestion());

            ImageGenerationRequest wanAtMax = request("一只猫");
            wanAtMax.setCount(4);
            assertTrue(validate(wan, wanAtMax).isEmpty(), "wan2.6 上限为 4");
        }

        @Test
        @DisplayName("下限以下（0 或负数）同样拒绝而不是静默改成 1")
        void belowMinimumIsRejected() {
            ModelsConfig.ModelDefinition qwen = imageModel("qwen-image-3.0",
                    ImageGenerationProtocol.DASHSCOPE_MM, "t2i");
            ImageGenerationRequest zero = request("一只猫");
            zero.setCount(0);
            assertCode(validate(qwen, zero), "n", ImageRequestValidator.Code.OUT_OF_RANGE);
        }

        @Test
        @DisplayName("sd_webui / google 无 n 参数：携带即拒绝，不静默丢弃")
        void protocolsWithoutBatchRejectTheParameter() {
            ModelsConfig.ModelDefinition sd = imageModel("sd-model",
                    ImageGenerationProtocol.SD_WEBUI, "t2i");
            ImageGenerationRequest countTwo = request("一只猫");
            countTwo.setCount(2);
            assertCode(validate(sd, countTwo), "n", ImageRequestValidator.Code.UNSUPPORTED_PARAM);
        }
    }

    // ==================== 不支持参数 ====================

    @Nested
    @DisplayName("不支持参数")
    class UnsupportedParameters {

        @Test
        @DisplayName("未声明支持的参数被拒绝；有移除建议时给出，否则不给")
        void unsupportedParametersAreReportedWithHonestSuggestions() {
            ModelsConfig.ModelDefinition openai = imageModel("gpt-image-1",
                    ImageGenerationProtocol.OPENAI_IMAGES, "t2i", "i2i");

            ImageGenerationRequest withNegative = request("一只猫");
            withNegative.setNegativePrompt("模糊");
            List<ImageRequestValidator.FieldError> negative = validate(openai, withNegative);
            assertCode(negative, "negativePrompt", ImageRequestValidator.Code.UNSUPPORTED_PARAM);
            assertNull(errorOn(negative, "negativePrompt").suggestion(),
                    "没有可靠修正值时不得给建议");

            ImageGenerationRequest withSeed = request("一只猫");
            withSeed.setSeed(42L);
            List<ImageRequestValidator.FieldError> seed = validate(openai, withSeed);
            assertCode(seed, "seed", ImageRequestValidator.Code.UNSUPPORTED_PARAM);
            assertEquals("移除该参数后重试", errorOn(seed, "seed").suggestion());
        }

        @Test
        @DisplayName("Schema 未声明的参数按 UNKNOWN_PARAM 拒绝（不静默剥掉用户选项）")
        void undeclaredParametersAreUnknown() {
            ModelsConfig.ModelDefinition openai = imageModel("gpt-image-1",
                    ImageGenerationProtocol.OPENAI_IMAGES, "t2i");
            Map<String, Object> params = new LinkedHashMap<>();
            params.put("prompt", "一只猫");
            params.put("promptExtend", Boolean.TRUE);
            List<ImageRequestValidator.FieldError> errors = ImageRequestValidator.validate(
                    openai.effectiveImageSchema(),
                    new ImageRequestValidator.Usage("t2i", 0, false), params);
            assertCode(errors, "promptExtend", ImageRequestValidator.Code.UNKNOWN_PARAM);
        }
    }

    // ==================== 条件依赖 ====================

    @Nested
    @DisplayName("条件依赖")
    class ConditionalDependencies {

        @Test
        @DisplayName("不支持 mask 的模型携带 mask → CONDITION_UNMET，且不给修正建议")
        void maskOnNonMaskModelIsConditionUnmet() {
            ModelsConfig.ModelDefinition comfyui = imageModel("sdxl-workflow",
                    ImageGenerationProtocol.COMFYUI, "t2i", "i2i");
            ImageGenerationRequest request = i2i("改一下", 1);
            request.setMaskImage(ImageGenerationRequest.ImageInput.fromUrl("https://example.com/mask.png"));

            List<ImageRequestValidator.FieldError> errors = validate(comfyui, request);
            assertCode(errors, "mask", ImageRequestValidator.Code.CONDITION_UNMET);
            assertNull(errorOn(errors, "mask").suggestion());
        }

        @Test
        @DisplayName("OpenAI Images 支持 mask（capability.maskEdit 满足）")
        void maskOnOpenAiIsAccepted() {
            ModelsConfig.ModelDefinition openai = imageModel("gpt-image-1",
                    ImageGenerationProtocol.OPENAI_IMAGES, "t2i", "i2i");
            ImageGenerationRequest request = i2i("改一下", 1);
            request.setMaskImage(ImageGenerationRequest.ImageInput.fromUrl("https://example.com/mask.png"));
            assertTrue(validate(openai, request).isEmpty(),
                    ImageRequestValidator.describe(validate(openai, request)));
        }

        @Test
        @DisplayName("comfyui 的 n 依赖 task=t2i：图生图携带 n 被拒绝")
        void comfyuiBatchIsT2iOnly() {
            ModelsConfig.ModelDefinition comfyui = imageModel("sdxl-workflow",
                    ImageGenerationProtocol.COMFYUI, "t2i", "i2i");
            ImageGenerationRequest t2i = request("一只猫");
            t2i.setCount(4);
            assertTrue(validate(comfyui, t2i).isEmpty(),
                    ImageRequestValidator.describe(validate(comfyui, t2i)));

            ImageGenerationRequest i2i = i2i("改一下", 1);
            i2i.setCount(4);
            assertCode(validate(comfyui, i2i), "n", ImageRequestValidator.Code.CONDITION_UNMET);
        }
    }

    // ==================== 能力与参考图 ====================

    @Nested
    @DisplayName("任务能力与参考图")
    class TasksAndReferences {

        @Test
        @DisplayName("仅 t2i 的模型收到图生图请求 → 任务能力错误")
        void t2iOnlyModelRejectsI2i() {
            ModelsConfig.ModelDefinition wan = imageModel("wan2.6-t2i",
                    ImageGenerationProtocol.DASHSCOPE_MM, "t2i");
            List<ImageRequestValidator.FieldError> errors = validate(wan, i2i("改一下", 1));
            assertCode(errors, "task", ImageRequestValidator.Code.UNSUPPORTED_PARAM);
        }

        @Test
        @DisplayName("参考图超上限 → OUT_OF_RANGE；上限为 1 时给出「仅保留 1 张」建议")
        void referenceOverflowIsReportedWithSuggestion() {
            ModelsConfig.ModelDefinition comfyui = imageModel("sdxl-workflow",
                    ImageGenerationProtocol.COMFYUI, "t2i", "i2i");
            List<ImageRequestValidator.FieldError> errors = validate(comfyui, i2i("改一下", 2));
            assertCode(errors, "referenceImages", ImageRequestValidator.Code.OUT_OF_RANGE);
            assertEquals("仅保留 1 张参考图", errorOn(errors, "referenceImages").suggestion());

            assertTrue(validate(comfyui, i2i("改一下", 1)).isEmpty());
        }

        @Test
        @DisplayName("参考图超出多张上限但不为 1 时不给「只留 1 张」的错误建议")
        void referenceOverflowWithoutSingleCeilingHasNoSuggestion() {
            ModelsConfig.ModelDefinition qwen3 = imageModel("qwen-image-3.0",
                    ImageGenerationProtocol.DASHSCOPE_MM, "t2i", "i2i");
            List<ImageRequestValidator.FieldError> errors = validate(qwen3, i2i("改一下", 4));
            assertCode(errors, "referenceImages", ImageRequestValidator.Code.OUT_OF_RANGE);
            assertNull(errorOn(errors, "referenceImages").suggestion());
        }
    }

    // ==================== 类型与范围 ====================

    @Nested
    @DisplayName("类型、范围与枚举")
    class TypesAndRanges {

        @Test
        @DisplayName("n 非整数 → INVALID_TYPE（不做四舍五入）")
        void fractionBatchIsInvalidType() {
            ModelsConfig.ModelDefinition qwen = imageModel("qwen-image-3.0",
                    ImageGenerationProtocol.DASHSCOPE_MM, "t2i");
            Map<String, Object> params = new LinkedHashMap<>();
            params.put("prompt", "一只猫");
            params.put("n", 2.5d);
            List<ImageRequestValidator.FieldError> errors = ImageRequestValidator.validate(
                    qwen.effectiveImageSchema(),
                    new ImageRequestValidator.Usage("t2i", 0, false), params);
            assertCode(errors, "n", ImageRequestValidator.Code.INVALID_TYPE);
        }

        @Test
        @DisplayName("prompt 缺失 → MISSING_REQUIRED")
        void missingPromptIsRequired() {
            ModelsConfig.ModelDefinition qwen = imageModel("qwen-image-3.0",
                    ImageGenerationProtocol.DASHSCOPE_MM, "t2i");
            List<ImageRequestValidator.FieldError> errors = validate(qwen, request(null));
            assertCode(errors, "prompt", ImageRequestValidator.Code.MISSING_REQUIRED);
        }

        @Test
        @DisplayName("wan2.6 提示词超 2100 字符 → OUT_OF_RANGE（不静默截断）")
        void promptLengthIsBoundedOnlyWhereDeclared() {
            ModelsConfig.ModelDefinition wan = imageModel("wan2.6-t2i",
                    ImageGenerationProtocol.DASHSCOPE_MM, "t2i");
            String atLimit = "猫".repeat(2100);
            assertTrue(validate(wan, request(atLimit)).isEmpty());

            List<ImageRequestValidator.FieldError> errors = validate(wan, request(atLimit + "猫"));
            assertCode(errors, "prompt", ImageRequestValidator.Code.OUT_OF_RANGE);

            ModelsConfig.ModelDefinition openai = imageModel("gpt-image-1",
                    ImageGenerationProtocol.OPENAI_IMAGES, "t2i");
            assertTrue(validate(openai, request(atLimit + "猫")).isEmpty(), "未声明上限时不得凭空收紧");
        }

        @Test
        @DisplayName("枚举参数只接受声明集合内的值，并给出首选建议")
        void enumParameterRejectsUnknownValue() {
            ModelsConfig.ModelDefinition qwen = imageModel("qwen-image-3.0",
                    ImageGenerationProtocol.DASHSCOPE_MM, "t2i");

            ImageGenerationRequest valid = request("一只猫");
            valid.setPromptExtendMode("agent");
            assertTrue(validate(qwen, valid).isEmpty());

            ImageGenerationRequest invalid = request("一只猫");
            invalid.setPromptExtendMode("creative");
            List<ImageRequestValidator.FieldError> errors = validate(qwen, invalid);
            assertCode(errors, "promptExtendMode", ImageRequestValidator.Code.OUT_OF_RANGE);
            assertEquals("改为 direct", errorOn(errors, "promptExtendMode").suggestion());
        }
    }

    // ==================== 汇总与降级 ====================

    @Nested
    @DisplayName("错误汇总与无 Schema 降级")
    class Aggregation {

        @Test
        @DisplayName("多个字段错误一次返回，describe 用分号连接")
        void multipleErrorsAreAggregated() {
            ModelsConfig.ModelDefinition openai = imageModel("gpt-image-1",
                    ImageGenerationProtocol.OPENAI_IMAGES, "t2i");
            ImageGenerationRequest request = request("一只猫");
            request.setNegativePrompt("模糊");
            request.setSeed(1L);
            request.setCount(9);

            List<ImageRequestValidator.FieldError> errors = validate(openai, request);
            assertTrue(errors.size() >= 3, ImageRequestValidator.describe(errors));
            String described = ImageRequestValidator.describe(errors);
            assertTrue(described.contains("；"), described);
            assertNull(ImageRequestValidator.describe(List.of()));
            assertNull(ImageRequestValidator.describe(null));
        }

        @Test
        @DisplayName("显式 Schema 缺失 capabilities 时如实报告无法校验（不静默放行）")
        void schemaWithoutCapabilitiesIsReported() {
            ModelsConfig.ModelDefinition definition = imageModel("gpt-image-1",
                    ImageGenerationProtocol.OPENAI_IMAGES, "t2i");
            ImageModelSchema broken = new ImageModelSchema();
            broken.setProtocol(ImageGenerationProtocol.OPENAI_IMAGES.wireValue());
            definition.setImageParameterSchema(broken);

            List<ImageRequestValidator.FieldError> errors = validate(definition, request("一只猫"));
            assertCode(errors, "schema", ImageRequestValidator.Code.INVALID_TYPE);
        }

        @Test
        @DisplayName("canonicalParamsOf 只包含用户显式给出的项")
        void canonicalParamsIncludeOnlyExplicitValues() {
            ImageGenerationRequest minimal = request("一只猫");
            assertEquals(List.of("prompt"),
                    List.copyOf(ImageRequestValidator.canonicalParamsOf(minimal).keySet()));

            ImageGenerationRequest full = request("一只猫");
            full.setCount(2);
            full.setSize("1024x1024");
            full.setWatermark(Boolean.FALSE);
            assertEquals(List.of("prompt", "n", "size", "watermark"),
                    List.copyOf(ImageRequestValidator.canonicalParamsOf(full).keySet()));
            assertTrue(ImageRequestValidator.canonicalParamsOf(null).isEmpty());
        }

        @Test
        @DisplayName("Usage 从请求提取任务类型与参考图数量")
        void usageReflectsRequestShape() {
            assertEquals("t2i", ImageRequestValidator.Usage.from(request("x")).task());
            ImageRequestValidator.Usage i2i = ImageRequestValidator.Usage.from(i2i("x", 2));
            assertEquals("i2i", i2i.task());
            assertEquals(2, i2i.referenceCount());
            assertFalse(i2i.hasMask());
            assertEquals("t2i", ImageRequestValidator.Usage.from(null).task());
        }
    }

    // ==================== 表驱动：所有协议的 t2i 最小请求都应通过 ====================

    @Nested
    @DisplayName("跨协议最小请求")
    class MinimalRequestAcrossProtocols {

        static Stream<ModelsConfig.ModelDefinition> t2iModels() {
            return Stream.of(
                    imageModel("qwen-image-3.0", ImageGenerationProtocol.DASHSCOPE_MM, "t2i", "i2i"),
                    imageModel("wan2.6-t2i", ImageGenerationProtocol.DASHSCOPE_MM, "t2i"),
                    imageModel("gpt-image-1", ImageGenerationProtocol.OPENAI_IMAGES, "t2i", "i2i"),
                    imageModel("seedream-3.0", ImageGenerationProtocol.VOLC_SEEDREAM, "t2i", "i2i"),
                    imageModel("wanx-v1", ImageGenerationProtocol.DASHSCOPE, "t2i", "i2i"),
                    imageModel("gemini-2.5-flash-image", ImageGenerationProtocol.GOOGLE_GENERATE_CONTENT,
                            "t2i", "i2i"),
                    imageModel("sd-model", ImageGenerationProtocol.SD_WEBUI, "t2i", "i2i"),
                    imageModel("sdxl-workflow", ImageGenerationProtocol.COMFYUI, "t2i", "i2i"));
        }

        @Test
        @DisplayName("只有 prompt 的请求对每个协议都合法")
        void minimalRequestIsAcceptedByEveryProtocol() {
            for (ModelsConfig.ModelDefinition definition : t2iModels().toList()) {
                List<ImageRequestValidator.FieldError> errors = validate(definition, request("一只猫"));
                assertTrue(errors.isEmpty(), definition.getModel() + "："
                        + ImageRequestValidator.describe(errors));
            }
        }
    }
}
