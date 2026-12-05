package com.zl.ai.gladosclaw.config.imageschema;

import com.fasterxml.jackson.databind.JsonNode;
import com.zl.ai.gladosclaw.config.ImageGenerationProtocol;
import com.zl.ai.gladosclaw.config.ModelsConfig;
import com.zl.ai.gladosclaw.web.WebUtils;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 能力与参数 Schema（需求 §4.1 / §11.4）：
 *
 * <ul>
 *   <li>旧配置派生必须<b>忠实反映当前代码真实发送的范围</b>——不放大未确认能力，
 *       也不凭空收紧；</li>
 *   <li>显式 Schema 优先于派生；</li>
 *   <li>Schema 必须可静态校验且 JSON 往返无损；</li>
 *   <li>内置模板目录的模板本身必须是合法 Schema。</li>
 * </ul>
 */
@DisplayName("生图能力与参数 Schema")
class ImageModelSchemaTest {

    private static ModelsConfig.ModelDefinition imageModel(String model,
                                                           ImageGenerationProtocol protocol,
                                                           String... capabilities) {
        ModelsConfig.ModelDefinition definition = new ModelsConfig.ModelDefinition("cctq", model, null);
        definition.setType(ModelsConfig.ModelDefinition.TYPE_IMAGE);
        definition.setImageCapabilities(new ArrayList<>(List.of(capabilities)));
        definition.setImageProtocol(protocol);
        return definition;
    }

    @Nested
    @DisplayName("旧配置派生")
    class Derivation {

        /**
         * 每条用例对应 Phase 0 矩阵中的一行：数量上限、mask、参考图上限都必须与
         * {@code ImageRequestBuilder} / {@code validateQwenImageParams} 实际发送范围一致。
         */
        static Stream<Arguments> derivationCases() {
            return Stream.of(
                    Arguments.of("openai_images", ImageGenerationProtocol.OPENAI_IMAGES, "gpt-image-1",
                            List.of("t2i", "i2i"), 6, true, 4),
                    Arguments.of("volc_seedream", ImageGenerationProtocol.VOLC_SEEDREAM, "seedream-3.0",
                            List.of("t2i", "i2i"), 6, false, 4),
                    Arguments.of("dashscope", ImageGenerationProtocol.DASHSCOPE, "wanx-v1",
                            List.of("t2i", "i2i"), 6, false, 1),
                    Arguments.of("dashscope_mm/qwen-image-3.0", ImageGenerationProtocol.DASHSCOPE_MM,
                            "qwen-image-3.0", List.of("t2i", "i2i"), 6, false, 3),
                    Arguments.of("dashscope_mm/qwen-image", ImageGenerationProtocol.DASHSCOPE_MM,
                            "qwen-image", List.of("t2i", "i2i"), 6, false, 10),
                    Arguments.of("dashscope_mm/wan2.6", ImageGenerationProtocol.DASHSCOPE_MM,
                            "wan2.6-t2i", List.of("t2i"), 4, false, 0),
                    Arguments.of("google", ImageGenerationProtocol.GOOGLE_GENERATE_CONTENT,
                            "gemini-2.5-flash-image", List.of("t2i", "i2i"), 1, false, 4),
                    Arguments.of("sd_webui", ImageGenerationProtocol.SD_WEBUI, "sd-model",
                            List.of("t2i", "i2i"), 1, false, 4),
                    Arguments.of("comfyui", ImageGenerationProtocol.COMFYUI, "sdxl-workflow",
                            List.of("t2i", "i2i"), 6, false, 1));
        }

        @ParameterizedTest(name = "{0}")
        @MethodSource("derivationCases")
        @DisplayName("派生能力忠实反映协议实际发送范围")
        void derivesCapabilitiesFaithfully(String label, ImageGenerationProtocol protocol, String model,
                                           List<String> tasks, int maxBatch, boolean maskEdit,
                                           int maxRefs) {
            ImageModelSchema schema = ImageModelSchema.deriveFrom(imageModel(model, protocol,
                    tasks.toArray(String[]::new)));

            assertEquals(protocol.wireValue(), schema.getProtocol(), label);
            assertEquals(tasks, schema.getCapabilities().getTasks(), label);
            assertEquals(maxBatch, schema.getCapabilities().maxBatchCount(), label + " 数量上限");
            assertEquals(maskEdit, schema.getCapabilities().isMaskEdit(), label + " mask");
            assertEquals(maxRefs, schema.getCapabilities().maxReferenceImages(), label + " 参考图上限");
            // 推导值不是厂商事实，必须标 DERIVED，不得冒称 TESTED
            assertEquals(EvidenceLevel.DERIVED, schema.getCapabilities().getEvidence(), label);
            assertTrue(schema.validate().isEmpty(),
                    label + " 派生 Schema 必须可通过静态校验：" + schema.validate().orElse(""));
        }

        @Test
        @DisplayName("sd_webui 与 google 无 n 参数，且 google 无 size")
        void protocolsWithoutBatchParameterDeclareItUnsupported() {
            ImageModelSchema sd = ImageModelSchema.deriveFrom(imageModel("sd-model",
                    ImageGenerationProtocol.SD_WEBUI, "t2i", "i2i"));
            assertFalse(sd.parameter("n").isSupported());
            assertTrue(sd.parameter("size").isSupported());
            assertTrue(sd.parameter("negativePrompt").isSupported());

            ImageModelSchema google = ImageModelSchema.deriveFrom(imageModel("gemini-2.5-flash-image",
                    ImageGenerationProtocol.GOOGLE_GENERATE_CONTENT, "t2i", "i2i"));
            assertFalse(google.parameter("n").isSupported());
            assertFalse(google.parameter("size").isSupported());
        }

        @Test
        @DisplayName("comfyui 的 n 依赖 task=t2i（I2I 固定单张）")
        void comfyuiBatchRequiresT2i() {
            ImageModelSchema schema = ImageModelSchema.deriveFrom(imageModel("sdxl-workflow",
                    ImageGenerationProtocol.COMFYUI, "t2i", "i2i"));
            assertTrue(schema.parameter("n").isSupported());
            assertEquals("task=t2i", schema.parameter("n").getRequires());
        }

        @Test
        @DisplayName("negativePrompt 只在该协议真实发送时才声明支持")
        void negativePromptSupportMirrorsImplementation() {
            assertTrue(ImageModelSchema.deriveFrom(imageModel("wanx-v1",
                    ImageGenerationProtocol.DASHSCOPE, "t2i")).parameter("negativePrompt").isSupported());
            assertTrue(ImageModelSchema.deriveFrom(imageModel("sdxl-workflow",
                    ImageGenerationProtocol.COMFYUI, "t2i")).parameter("negativePrompt").isSupported());
            // dashscope_mm 仅 qwen-image 3.0 与 wan2.6 会发送
            assertTrue(ImageModelSchema.deriveFrom(imageModel("qwen-image-3.0",
                    ImageGenerationProtocol.DASHSCOPE_MM, "t2i")).parameter("negativePrompt").isSupported());
            assertTrue(ImageModelSchema.deriveFrom(imageModel("wan2.6-t2i",
                    ImageGenerationProtocol.DASHSCOPE_MM, "t2i")).parameter("negativePrompt").isSupported());
            // 其余 dashscope_mm 模型旧行为是"告警后忽略"，Schema 里改为显式不支持
            assertFalse(ImageModelSchema.deriveFrom(imageModel("qwen-image",
                    ImageGenerationProtocol.DASHSCOPE_MM, "t2i")).parameter("negativePrompt").isSupported());
            assertFalse(ImageModelSchema.deriveFrom(imageModel("gpt-image-1",
                    ImageGenerationProtocol.OPENAI_IMAGES, "t2i")).parameter("negativePrompt").isSupported());
        }

        @Test
        @DisplayName("seed 仅 dashscope_mm 声明支持；wan2.6 提示词上限 2100")
        void seedAndPromptLengthFollowProtocol() {
            ImageModelSchema mm = ImageModelSchema.deriveFrom(imageModel("qwen-image-3.0",
                    ImageGenerationProtocol.DASHSCOPE_MM, "t2i"));
            assertTrue(mm.parameter("seed").isSupported());

            ImageModelSchema openai = ImageModelSchema.deriveFrom(imageModel("gpt-image-1",
                    ImageGenerationProtocol.OPENAI_IMAGES, "t2i"));
            assertFalse(openai.parameter("seed").isSupported());
            assertNull(openai.parameter("prompt").getMaxLength(), "非 wan2.6 不得凭空加长度上限");

            ImageModelSchema wan26 = ImageModelSchema.deriveFrom(imageModel("wan2.6-t2i",
                    ImageGenerationProtocol.DASHSCOPE_MM, "t2i"));
            assertEquals(2100, wan26.parameter("prompt").getMaxLength());
        }

        @Test
        @DisplayName("dashscope_mm 之外的协议不声明 promptExtend / enableThinking 等专有参数")
        void providerSpecificParametersOnlyForDashscopeMm() {
            ImageModelSchema mm = ImageModelSchema.deriveFrom(imageModel("qwen-image-3.0",
                    ImageGenerationProtocol.DASHSCOPE_MM, "t2i"));
            for (String name : new String[]{"promptExtend", "promptExtendMode", "enableThinking", "watermark"}) {
                assertNotNull(mm.parameter(name), name);
            }
            ImageModelSchema openai = ImageModelSchema.deriveFrom(imageModel("gpt-image-1",
                    ImageGenerationProtocol.OPENAI_IMAGES, "t2i"));
            assertNull(openai.parameter("promptExtend"));
        }
    }

    @Nested
    @DisplayName("显式 Schema 优先")
    class ExplicitSchema {

        @Test
        @DisplayName("显式配置时不再派生，原样返回（含更严格的声明）")
        void explicitSchemaWins() {
            ModelsConfig.ModelDefinition definition = imageModel("gpt-image-1",
                    ImageGenerationProtocol.OPENAI_IMAGES, "t2i");
            ImageModelSchema explicit = ImageModelSchema.deriveFrom(definition);
            explicit.getCapabilities().setEvidence(EvidenceLevel.CONFIGURED);
            explicit.getCapabilities().setBatchCount(new ImageCapabilitySchema.Range(1, 2));
            definition.setImageParameterSchema(explicit);

            ImageModelSchema effective = definition.effectiveImageSchema();
            assertSame(explicit, effective);
            assertEquals(2, effective.getCapabilities().maxBatchCount());
            assertEquals(EvidenceLevel.CONFIGURED, effective.getCapabilities().getEvidence());
        }

        @Test
        @DisplayName("JSON 往返无损：协议、参数名/类型/范围/依赖全部保留")
        void schemaRoundTripsThroughJson() throws Exception {
            ImageModelSchema original = ImageSchemaCatalog.templates().get(0).schema();
            String json = WebUtils.MAPPER.writeValueAsString(original);
            ImageModelSchema parsed = WebUtils.MAPPER.readValue(json, ImageModelSchema.class);

            assertEquals(original.getProtocol(), parsed.getProtocol());
            assertEquals(original.getCapabilities().getTasks(), parsed.getCapabilities().getTasks());
            assertEquals(original.getCapabilities().maxBatchCount(), parsed.getCapabilities().maxBatchCount());
            assertEquals(original.getParameters().keySet(), parsed.getParameters().keySet(),
                    "参数顺序（UI 渲染顺序）必须保持");
            ImageParameterSchema n = parsed.parameter("n");
            assertEquals(ImageParameterSchema.ParamType.INTEGER, n.getType());
            assertEquals(1.0, n.getMin());
            assertTrue(parsed.validate().isEmpty(), parsed.validate().orElse(""));
        }

        @Test
        @DisplayName("参数类型用 wire 值序列化（boolean/integer/enum/string/image）")
        void parameterTypeUsesWireValue() {
            ImageModelSchema schema = new ImageModelSchema();
            schema.setParameters(new java.util.LinkedHashMap<>(java.util.Map.of(
                    "flag", ImageParameterSchema.of("flag", ImageParameterSchema.ParamType.BOOLEAN))));
            JsonNode node = WebUtils.MAPPER.valueToTree(schema);
            assertEquals("boolean", node.get("parameters").get("flag").get("type").asText());
            assertEquals(ImageParameterSchema.ParamType.BOOLEAN,
                    WebUtils.MAPPER.convertValue(node.get("parameters").get("flag").get("type"),
                            ImageParameterSchema.ParamType.class));
        }
    }

    @Nested
    @DisplayName("结构校验")
    class StructuralValidation {

        @Test
        @DisplayName("缺 protocol / capabilities / parameters 均被拒绝")
        void missingRequiredSectionsAreRejected() {
            assertTrue(new ImageModelSchema().validate().orElse("").contains("protocol"));

            ImageModelSchema noCapabilities = new ImageModelSchema();
            noCapabilities.setProtocol(ImageGenerationProtocol.SD_WEBUI.wireValue());
            assertTrue(noCapabilities.validate().orElse("").contains("capabilities"));

            ImageModelSchema noParameters = new ImageModelSchema();
            noParameters.setProtocol(ImageGenerationProtocol.SD_WEBUI.wireValue());
            noParameters.setCapabilities(new ImageCapabilitySchema());
            noParameters.setParameters(null);
            assertTrue(noParameters.validate().orElse("").contains("parameters"));
        }

        @Test
        @DisplayName("非法协议 / 非法任务名 / min>max 在保存阶段被拒绝")
        void illegalStructuresAreRejected() {
            ImageModelSchema badProtocol = new ImageModelSchema();
            badProtocol.setProtocol("not_a_protocol");
            badProtocol.setCapabilities(new ImageCapabilitySchema());
            assertTrue(badProtocol.validate().orElse("").contains("protocol"));

            ImageCapabilitySchema tasks = new ImageCapabilitySchema();
            tasks.setTasks(new ArrayList<>(List.of("t2i", "t2v")));
            assertTrue(tasks.validate().orElse("").contains("t2i 或 i2i"));

            ImageCapabilitySchema range = new ImageCapabilitySchema();
            range.setBatchCount(new ImageCapabilitySchema.Range(6, 2));
            assertTrue(range.validate().orElse("").contains("min"));
        }

        @Test
        @DisplayName("requires 仅接受静态形式；ENUM 必须声明 values")
        void requiresSyntaxIsWhitelisted() {
            assertTrue(ImageParameterSchema.isStaticRequires("capability.maskEdit"));
            assertTrue(ImageParameterSchema.isStaticRequires("task=i2i"));
            assertFalse(ImageParameterSchema.isStaticRequires("capability."));
            assertFalse(ImageParameterSchema.isStaticRequires("user.role==admin"));
            assertFalse(ImageParameterSchema.isStaticRequires(null));

            ImageParameterSchema scripted = ImageParameterSchema.of("x",
                    ImageParameterSchema.ParamType.STRING).requires("javascript:1");
            assertTrue(scripted.validate().orElse("").contains("requires"));

            ImageParameterSchema emptyEnum = ImageParameterSchema.of("mode",
                    ImageParameterSchema.ParamType.ENUM);
            assertTrue(emptyEnum.validate().orElse("").contains("values"));
        }
    }

    @Nested
    @DisplayName("证据等级与内置模板")
    class EvidenceAndCatalog {

        @Test
        @DisplayName("UNVERIFIED 不参与自动能力判断；未知取值解析失败而不是静默降级")
        void evidenceLevelSemantics() {
            assertTrue(EvidenceLevel.TESTED.isTrusted());
            assertTrue(EvidenceLevel.DOCUMENTED.isTrusted());
            assertTrue(EvidenceLevel.CONFIGURED.isTrusted());
            assertTrue(EvidenceLevel.DERIVED.isTrusted());
            assertFalse(EvidenceLevel.UNVERIFIED.isTrusted());

            assertEquals(EvidenceLevel.DERIVED, EvidenceLevel.fromJson("  "));
            assertEquals(EvidenceLevel.DERIVED, EvidenceLevel.fromJson(null));
            assertThrows(IllegalArgumentException.class, () -> EvidenceLevel.fromJson("verified"));
        }

        @Test
        @DisplayName("每条内置模板自身必须是合法 Schema，且证据等级如实标注")
        void catalogTemplatesAreValidSchemas() {
            assertFalse(ImageSchemaCatalog.templates().isEmpty());
            for (ImageSchemaCatalog.Template template : ImageSchemaCatalog.templates()) {
                ImageModelSchema schema = template.schema();
                assertTrue(schema.validate().isEmpty(), template.id() + "：" + schema.validate().orElse(""));
                assertNotNull(schema.getCapabilities().getEvidence(), template.id());
                assertTrue(schema.getCapabilities().getEvidence().isTrusted(),
                        template.id() + " 模板不得把能力标为未验证");
                assertNotNull(schema.getCapabilities().getSource(), template.id());
                assertFalse(template.label().isBlank(), template.id());
            }
        }

        @Test
        @DisplayName("按协议 + 模型前缀匹配模板；无匹配返回空（调用方回落派生）")
        void catalogMatchesByProtocolAndPrefix() {
            assertEquals("qwen-image", ImageSchemaCatalog
                    .match(ImageGenerationProtocol.DASHSCOPE_MM, "qwen-image-3.0").orElseThrow().id());
            assertEquals("volc-seedream", ImageSchemaCatalog
                    .match(ImageGenerationProtocol.VOLC_SEEDREAM, "seedream-3.0").orElseThrow().id());
            // 协议不符时不得跨协议匹配 qwen 模板——同协议下前缀不匹配的落到该协议的通配模板
            assertEquals("sd-webui", ImageSchemaCatalog
                    .match(ImageGenerationProtocol.SD_WEBUI, "qwen-image-3.0").orElseThrow().id());
            // 该协议没有通配模板时返回空，由调用方回落派生
            assertTrue(ImageSchemaCatalog
                    .match(ImageGenerationProtocol.DASHSCOPE_MM, "gpt-image-1").isEmpty());
            // 同一协议下前缀不匹配时回落到该协议的通配模板
            assertEquals("dashscope-task", ImageSchemaCatalog
                    .match(ImageGenerationProtocol.DASHSCOPE, "wanx-v1").orElseThrow().id());
        }
    }
}
