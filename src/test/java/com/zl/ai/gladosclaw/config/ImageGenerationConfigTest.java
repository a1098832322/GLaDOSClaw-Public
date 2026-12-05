package com.zl.ai.gladosclaw.config;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.exc.ValueInstantiationException;
import com.zl.ai.gladosclaw.providers.Message;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 图像模型扩展字段测试（§4.2）：协议枚举线值、模型类型缺省语义、ImageMeta 随消息持久化。
 */
@DisplayName("图像模型扩展字段测试")
class ImageGenerationConfigTest {

    // 与 ConfigLoader 的读取口径一致：配置演进会带来旧版本不认识的键，读取必须容错
    private static final ObjectMapper MAPPER = new ObjectMapper()
            .configure(com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);

    @Test
    @DisplayName("协议枚举：线值往返解析，未知值报错")
    void protocolWireValueRoundTrip() {
        assertEquals(ImageGenerationProtocol.OPENAI_IMAGES, ImageGenerationProtocol.fromJson("openai_images"));
        assertEquals(ImageGenerationProtocol.GOOGLE_GENERATE_CONTENT,
                ImageGenerationProtocol.fromJson("google-generate-content"));
        assertEquals(ImageGenerationProtocol.NONE, ImageGenerationProtocol.fromJson(""));
        assertEquals("none", ImageGenerationProtocol.NONE.wireValue());
        assertThrows(IllegalArgumentException.class, () -> ImageGenerationProtocol.fromJson("unknown_proto"));
    }

    @Test
    @DisplayName("模型类型缺省为 text；image/multimodal 视为可生图")
    void typeDefaults() {
        ModelsConfig.ModelDefinition definition = new ModelsConfig.ModelDefinition();
        assertEquals("text", definition.getType());
        assertFalse(definition.isImageCapable());

        definition.setType("image");
        assertTrue(definition.isImageCapable());
        definition.setType("multimodal");
        assertTrue(definition.isImageCapable());
    }

    @Test
    @DisplayName("图像能力大小写不敏感；成本正值才展示")
    void capabilityAndCostHelpers() {
        ModelsConfig.ModelDefinition definition = new ModelsConfig.ModelDefinition();
        definition.setImageCapabilities(List.of("T2I", "i2i"));
        assertTrue(definition.hasImageCapability("t2i"));
        assertTrue(definition.hasImageCapability("I2I"));
        assertFalse(definition.hasImageCapability("video"));

        assertFalse(definition.showsCost());
        definition.setCostPerImage(0.02);
        assertTrue(definition.showsCost());
        definition.setCostPerImage(0.0);
        assertFalse(definition.showsCost());
    }

    @Test
    @DisplayName("image_protocol 反序列化为枚举；缺省为 NONE")
    void protocolDeserialization() throws Exception {
        String json = "{\"provider\":\"p\",\"model\":\"m\",\"type\":\"image\","
                + "\"image_capabilities\":[\"t2i\"],\"image_protocol\":\"sd_webui\",\"cost_per_image\":0.5}";
        ModelsConfig.ModelDefinition definition = MAPPER.readValue(json, ModelsConfig.ModelDefinition.class);
        assertEquals(ImageGenerationProtocol.SD_WEBUI, definition.getSafeImageProtocol());
        assertEquals(0.5, definition.getCostPerImage(), 1e-9);
        assertTrue(definition.isImageCapable());
        assertEquals(ModelsConfig.ModelDefinition.TYPE_IMAGE, definition.getType());
    }

    @Test
    @DisplayName("旧配置无 type 字段时按文本模型处理（完全向后兼容）")
    void legacyConfigWithoutType() throws Exception {
        String json = "{\"provider\":\"p\",\"model\":\"m\",\"max_context_size\":128000}";
        ModelsConfig.ModelDefinition definition = MAPPER.readValue(json, ModelsConfig.ModelDefinition.class);
        assertEquals("text", definition.getType());
        assertFalse(definition.isImageCapable());
        assertEquals(ImageGenerationProtocol.NONE, definition.getSafeImageProtocol());
        assertNull(definition.getCostPerImage());
    }

    @Test
    @DisplayName("生成图元数据随消息持久化（base64 内联 + imageMetas 往返）")
    void imageMetaRoundTrip() throws Exception {
        Message message = Message.assistant("已生成图片");
        message.setImages(List.of("data:image/png;base64,ZmFrZQ=="));
        message.setImageMetas(List.of(new Message.ImageMeta("seedream-5.0", 0.02)));

        String json = MAPPER.writeValueAsString(message);
        Message restored = MAPPER.readValue(json, Message.class);
        assertEquals(1, restored.getImages().size());
        assertTrue(restored.getImages().get(0).startsWith("data:image/png;base64,"));
        assertEquals("seedream-5.0", restored.getImageMetas().get(0).getModel());
        assertEquals(0.02, restored.getImageMetas().get(0).getCost(), 1e-9);
    }

    @Test
    @DisplayName("旧会话消息无 imageMetas 字段时读取方按缺失处理")
    void legacyMessageWithoutMetas() throws Exception {
        String json = "{\"role\":\"assistant\",\"content\":\"hi\",\"images\":[\"uploads/a.png\"]}";
        Message restored = MAPPER.readValue(json, Message.class);
        assertNull(restored.getImageMetas());
        assertTrue(restored.hasImages());
    }

    // ==================== 能力与参数 Schema（Phase 1） ====================

    @Test
    @DisplayName("旧配置无 image_parameter_schema：逐字段无损，读取侧给出派生 Schema")
    void legacyConfigWithoutSchemaRoundTripsLosslessly() throws Exception {
        String legacy = """
                {"definitions":{"gpt-image-2":{"provider":"img","model":"gpt-image-2","type":"image",
                  "image_capabilities":["t2i","i2i"],"image_protocol":"openai_images",
                  "cost_per_image":0.02}}}""";
        ModelsConfig config = MAPPER.readValue(legacy, ModelsConfig.class);
        ModelsConfig.ModelDefinition definition = config.getDefinitions().get("gpt-image-2");
        assertNull(definition.getImageParameterSchema(), "缺字段必须是 null（旧配置不迁移）");

        String saved = MAPPER.writeValueAsString(config);
        JsonNode node = MAPPER.readTree(saved).get("definitions").get("gpt-image-2");
        // 未配置时不得凭空写入 Schema 内容
        assertTrue(node.path("image_parameter_schema").isMissingNode()
                || node.path("image_parameter_schema").isNull(), "不得写出 image_parameter_schema：" + node);
        // 旧字段逐字段保留（保存不改写既有语义）
        JsonNode before = MAPPER.readTree(legacy).get("definitions").get("gpt-image-2");
        for (String field : new String[]{"provider", "model", "type", "image_capabilities",
                "image_protocol", "cost_per_image"}) {
            assertEquals(before.get(field), node.get(field), "字段 " + field + " 在往返中发生了变化");
        }

        // 往返收敛：再读再写必须字节一致（无凭空新增）
        assertEquals(saved, MAPPER.writeValueAsString(MAPPER.readValue(saved, ModelsConfig.class)));

        // 读取侧仍按旧字段派生兼容 Schema，标记 DERIVED（不是厂商事实）
        assertEquals("derived", definition.effectiveImageSchema().getCapabilities().getEvidence().wireValue());
        assertEquals("openai_images", definition.effectiveImageSchema().getProtocol());
    }

    @Test
    @DisplayName("显式 Schema 读写往返无损（参数顺序与依赖保留）")
    void explicitSchemaRoundTripsLosslessly() throws Exception {
        String json = """
                {"provider":"img","model":"qwen-image-3.0","type":"image",
                 "image_capabilities":["t2i","i2i"],"image_protocol":"dashscope_mm",
                 "image_parameter_schema":{"schema_version":1,"protocol":"dashscope_mm",
                   "capabilities":{"tasks":["t2i","i2i"],"mask_edit":false,
                     "batch_count":{"min":1,"max":6},"reference_images":{"min":0,"max":3},
                     "evidence":"configured","source":"管理员确认"},
                   "parameters":{
                     "prompt":{"name":"prompt","type":"string","supported":true,"required":true,
                       "max_length":2100},
                     "n":{"name":"n","type":"integer","supported":true,"min":1,"max":6},
                     "promptExtendMode":{"name":"promptExtendMode","type":"enum","supported":true,
                       "values":["direct","agent"]},
                     "mask":{"name":"mask","type":"image","supported":true,"requires":"capability.maskEdit"}}}}""";
        ModelsConfig.ModelDefinition definition = MAPPER.readValue(json, ModelsConfig.ModelDefinition.class);
        ModelsConfig.ModelDefinition reloaded = MAPPER.readValue(MAPPER.writeValueAsString(definition),
                ModelsConfig.ModelDefinition.class);

        assertEquals(List.of("prompt", "n", "promptExtendMode", "mask"),
                List.copyOf(reloaded.getImageParameterSchema().getParameters().keySet()),
                "参数声明顺序必须保持（UI 渲染顺序）");
        assertEquals(2100, reloaded.getImageParameterSchema().parameter("prompt").getMaxLength());
        assertEquals(List.of("direct", "agent"),
                reloaded.getImageParameterSchema().parameter("promptExtendMode").getValues());
        assertEquals("capability.maskEdit",
                reloaded.getImageParameterSchema().parameter("mask").getRequires());
        assertEquals(3, reloaded.getImageParameterSchema().getCapabilities().maxReferenceImages());
        assertTrue(reloaded.getImageParameterSchema().validate().isEmpty());
    }

    // ==================== 生命周期状态与自检记录（Phase 4） ====================

    @Test
    @DisplayName("旧配置无 status/last_self_check：读写不新增键，有效状态按 enabled")
    void legacyConfigWithoutStatusStaysUntouched() throws Exception {
        String legacy = """
                {"definitions":{"gpt-image-2":{"provider":"img","model":"gpt-image-2","type":"image",
                  "image_capabilities":["t2i"],"image_protocol":"openai_images","cost_per_image":0.02}}}""";
        ModelsConfig config = MAPPER.readValue(legacy, ModelsConfig.class);
        ModelsConfig.ModelDefinition definition = config.getDefinitions().get("gpt-image-2");

        assertNull(definition.getStatus(), "缺字段必须是 null（不迁移、不写默认值）");
        assertEquals("enabled", definition.effectiveStatus(), "旧配置的有效状态必须是启用");
        assertTrue(definition.isAutoSelectable(), "升级后既有的自动选型行为不得改变");
        assertFalse(definition.isDisabled());
        assertFalse(definition.hasPassedSelfCheck(), "从未自检过");

        String saved = MAPPER.writeValueAsString(config);
        JsonNode node = MAPPER.readTree(saved).get("definitions").get("gpt-image-2");
        assertFalse(node.has("status"), "未配置时不得凭空写入 status：" + node);
        assertFalse(node.has("last_self_check"), "未自检时不得凭空写入 last_self_check：" + node);
        assertEquals(saved, MAPPER.writeValueAsString(MAPPER.readValue(saved, ModelsConfig.class)),
                "往返必须收敛（字节一致）");
    }

    @Test
    @DisplayName("状态往返：draft/enabled 原样保留；未配置与空白等价于清空")
    void statusRoundTrip() throws Exception {
        ModelsConfig.ModelDefinition definition = new ModelsConfig.ModelDefinition("img", "m", null);
        assertEquals("enabled", definition.effectiveStatus());
        assertNull(definition.getStatus(), "未配置与显式 enabled 必须可区分");

        definition.setStatus("draft");
        assertEquals("draft", definition.effectiveStatus());
        assertFalse(definition.isAutoSelectable(), "草稿不参与自动选型");
        assertFalse(definition.isDisabled());
        definition.setStatus("Draft");
        assertEquals("draft", definition.getStatus(), "归一化为小写");

        String json = MAPPER.writeValueAsString(definition);
        assertEquals("draft", MAPPER.readValue(json, ModelsConfig.ModelDefinition.class).getStatus());

        definition.setStatus("disabled");
        assertTrue(definition.isDisabled(), "停用模型不参与任何选用");
        assertFalse(definition.isAutoSelectable());

        definition.setStatus("  ");
        assertNull(definition.getStatus(), "空白 = 清空字段（回到旧配置语义）");
        assertEquals("enabled", definition.effectiveStatus());

        assertThrows(IllegalArgumentException.class, () -> definition.setStatus("beta"),
                "非法取值必须报错，不做兜底映射");
    }

    @Test
    @DisplayName("配置里写了非法状态：读取侧按 enabled 容错，不静默停用")
    void invalidStatusOnDiskFallsBackToEnabled() throws Exception {
        String json = """
                {"provider":"img","model":"m","type":"image","status":"production"}""";
        ModelsConfig.ModelDefinition definition = MAPPER.readValue(json, ModelsConfig.ModelDefinition.class);
        assertEquals("enabled", definition.effectiveStatus(),
                "一份笔误不该把模型静默停用");
        assertNotNull(definition.getStatus(), "原始值仍原样保留，供保存路径报错");
    }

    @Test
    @DisplayName("自检记录往返无损；ok=false 不作为启用凭据")
    void selfCheckRecordRoundTrip() throws Exception {
        ModelsConfig.ModelDefinition definition = new ModelsConfig.ModelDefinition("img", "m", null);
        definition.setLastSelfCheck(new ModelsConfig.SelfCheckRecord(
                "2026-10-14T02:00:00Z", "static", true, "OK", "admin"));
        assertTrue(definition.hasPassedSelfCheck());

        ModelsConfig.ModelDefinition back = MAPPER.readValue(MAPPER.writeValueAsString(definition),
                ModelsConfig.ModelDefinition.class);
        assertEquals("static", back.getLastSelfCheck().getMode());
        assertEquals("OK", back.getLastSelfCheck().getCategory());
        assertEquals("admin", back.getLastSelfCheck().getActor());
        assertEquals("2026-10-14T02:00:00Z", back.getLastSelfCheck().getAt());
        assertTrue(back.getLastSelfCheck().isOk());
        assertTrue(back.hasPassedSelfCheck());

        back.setLastSelfCheck(new ModelsConfig.SelfCheckRecord(
                "2026-10-14T02:10:00Z", "connectivity", false, "UNREACHABLE", "admin"));
        assertFalse(back.hasPassedSelfCheck(), "失败的自检不能当作启用凭据");
    }
}
