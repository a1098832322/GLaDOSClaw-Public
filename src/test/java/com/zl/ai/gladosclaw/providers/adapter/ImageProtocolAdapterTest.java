package com.zl.ai.gladosclaw.providers.adapter;

import com.sun.net.httpserver.HttpServer;
import com.zl.ai.gladosclaw.config.ImageGenerationProtocol;
import com.zl.ai.gladosclaw.config.ModelsConfig;
import com.zl.ai.gladosclaw.config.ProvidersConfig;
import com.zl.ai.gladosclaw.providers.ImageGenerationRequest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 协议适配器层契约（通用生图架构 Phase 2 §4.2）。
 *
 * <p>与 {@code ImageProtocolContractTest}（线上报文逐字节安全网）分工不同：这里
 * 断言的是<b>适配器接口本身</b>的约定——注册表完整性、能力声明的诚实性、以及
 * {@code prepare()} 的「零外网」性质（Phase 4 分级自检第一档的地基）。</p>
 */
@DisplayName("生图协议适配器层")
class ImageProtocolAdapterTest {

    private static final String TINY_PNG_B64 =
            "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mP8z8BQDwAEhQGAhKmMIQAAAABJRU5ErkJggg==";
    private static final String API_KEY = "sk-secret-value";

    private HttpServer server;
    private String apiBase;
    private final AtomicInteger received = new AtomicInteger();

    @BeforeEach
    void setUp() throws Exception {
        received.set(0);
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            received.incrementAndGet();
            byte[] body = "{}".getBytes(java.nio.charset.StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
        apiBase = "http://127.0.0.1:" + server.getAddress().getPort() + "/v1";
    }

    @AfterEach
    void tearDown() {
        if (server != null) server.stop(0);
    }

    // ==================== 夹具 ====================

    private ProvidersConfig.ProviderConfig provider() {
        ProvidersConfig.ProviderConfig provider = new ProvidersConfig.ProviderConfig();
        provider.setApiBase(apiBase);
        provider.setApiKey(API_KEY);
        return provider;
    }

    /** 每个已注册协议的代表模型名（前缀判定决定请求体形态）。 */
    private static String modelFor(ImageGenerationProtocol protocol) {
        return switch (protocol) {
            case OPENAI_IMAGES -> "gpt-image-1";
            case VOLC_SEEDREAM -> "seedream-3.0";
            case DASHSCOPE -> "wanx-v1";
            case DASHSCOPE_MM -> "qwen-image-3.0";
            case GOOGLE_GENERATE_CONTENT -> "gemini-2.5-flash-image";
            case SD_WEBUI -> "sd-model";
            case COMFYUI -> "sdxl";
            case NONE, MEDIA_ADAPTER -> throw new IllegalArgumentException("NONE 没有代表模型");
        };
    }

    private static ModelsConfig.ModelDefinition model(String name, ImageGenerationProtocol protocol) {
        ModelsConfig.ModelDefinition definition = new ModelsConfig.ModelDefinition("p", name, null);
        definition.setType(ModelsConfig.ModelDefinition.TYPE_IMAGE);
        definition.setImageCapabilities(new ArrayList<>(List.of("t2i", "i2i")));
        definition.setImageProtocol(protocol);
        return definition;
    }

    private static ImageGenerationRequest i2i(String prompt) {
        ImageGenerationRequest request = new ImageGenerationRequest(prompt);
        request.setReferenceImages(List.of(
                ImageGenerationRequest.ImageInput.fromBase64("image/png", TINY_PNG_B64)));
        return request;
    }

    private static List<ImageGenerationProtocol> registeredProtocols() {
        return List.of(ImageGenerationProtocol.OPENAI_IMAGES, ImageGenerationProtocol.VOLC_SEEDREAM,
                ImageGenerationProtocol.DASHSCOPE, ImageGenerationProtocol.DASHSCOPE_MM,
                ImageGenerationProtocol.GOOGLE_GENERATE_CONTENT, ImageGenerationProtocol.SD_WEBUI,
                ImageGenerationProtocol.COMFYUI);
    }

    // ==================== 注册表 ====================

    @Nested
    @DisplayName("注册表")
    class Registry {

        @Test
        @DisplayName("七个协议全部注册，协议 ID 与实现自述一致")
        void allSevenProtocolsRegistered() {
            assertEquals(7, ImageProtocolAdapters.count());
            for (ImageGenerationProtocol protocol : registeredProtocols()) {
                assertEquals(protocol, ImageProtocolAdapters.forProtocol(protocol).protocolId(),
                        protocol + " 的适配器自述协议不一致");
            }
        }

        @Test
        @DisplayName("NONE 不注册：未配置协议必须由业务层显式拒绝，不能落进适配器")
        void noneIsNotRegistered() {
            assertThrows(IllegalStateException.class,
                    () -> ImageProtocolAdapters.forProtocol(ImageGenerationProtocol.NONE));
        }
    }

    // ==================== 能力声明 ====================

    @Nested
    @DisplayName("能力声明")
    class Capabilities {

        @Test
        @DisplayName("仅 openai_images 原生支持遮罩；仅 dashscope / comfyui 需要轮询")
        void capabilitiesAreHonest() {
            for (ImageGenerationProtocol protocol : registeredProtocols()) {
                AdapterCapabilities capabilities = ImageProtocolAdapters.forProtocol(protocol).capabilities();
                boolean async = protocol == ImageGenerationProtocol.DASHSCOPE
                        || protocol == ImageGenerationProtocol.COMFYUI;
                assertEquals(async, capabilities.supportsPoll(), protocol + " 的轮询能力与实际不符");
                assertEquals(!async, capabilities.resultInSubmit(), protocol + " 的直出能力与实际不符");
                assertEquals(protocol == ImageGenerationProtocol.OPENAI_IMAGES,
                        capabilities.supportsMask(), protocol + " 的遮罩能力与实际不符");
                // Phase 0 清点结论：七个协议当前都没有上游取消接口，不得伪称支持
                assertFalse(capabilities.supportsCancel(), protocol + " 谎称支持上游取消");
            }
        }
    }

    // ==================== 静态干跑（零外网）====================

    @Nested
    @DisplayName("prepare 零外网")
    class PrepareIsOffline {

        @ParameterizedTest(name = "{0} 文生图")
        @EnumSource(value = ImageGenerationProtocol.class, mode = EnumSource.Mode.EXCLUDE, names = {"NONE", "MEDIA_ADAPTER"})
        @DisplayName("prepare 单独调用不产生任何网络请求")
        void prepareSendsNothing(ImageGenerationProtocol protocol) throws IOException {
            ImageGenerationRequest request = new ImageGenerationRequest("一只猫");
            ImageProtocolAdapters.forProtocol(protocol)
                    .prepare(request, model(modelFor(protocol), protocol), provider());

            assertEquals(0, received.get(), protocol + " 的 prepare 发了网络请求");
        }

        @ParameterizedTest(name = "{0} 图生图")
        @EnumSource(value = ImageGenerationProtocol.class, mode = EnumSource.Mode.EXCLUDE, names = {"NONE", "MEDIA_ADAPTER"})
        @DisplayName("base64 参考图的 prepare 同样零外网（URL 形态需取回输入，属已知例外）")
        void prepareOfflineForInlineReference(ImageGenerationProtocol protocol) throws IOException {
            ImageProtocolAdapters.forProtocol(protocol)
                    .prepare(i2i("改成油画"), model(modelFor(protocol), protocol), provider());

            assertEquals(0, received.get(), protocol + " 的 prepare 发了网络请求");
        }

        @Test
        @DisplayName("redactedPreview 不透出凭证，也不内嵌参考图字节")
        void previewIsRedacted() throws IOException {
            PreparedImageRequest prepared = ImageProtocolAdapters
                    .forProtocol(ImageGenerationProtocol.DASHSCOPE_MM)
                    .prepare(i2i("改成油画"), model("qwen-image-3.0", ImageGenerationProtocol.DASHSCOPE_MM),
                            provider());

            String preview = prepared.redactedPreview();
            assertFalse(preview.contains(API_KEY), preview);
            assertTrue(preview.contains("Authorization: ***"), preview);
            assertFalse(preview.contains(TINY_PNG_B64), "预览不得包含完整 base64 图片");
            assertTrue(preview.contains("已截断"), "超长值应给出截断标记：" + preview);
            // 地址与结构仍要可读（静态干跑的意义所在）
            assertTrue(preview.contains("POST " + apiBase + "/services/aigc/multimodal-generation/generation"),
                    preview);
            assertTrue(preview.contains("\"messages\""), preview);
        }

        @Test
        @DisplayName("Google 的 x-goog-api-key 同样打码")
        void googleKeyIsRedacted() throws IOException {
            PreparedImageRequest prepared = ImageProtocolAdapters
                    .forProtocol(ImageGenerationProtocol.GOOGLE_GENERATE_CONTENT)
                    .prepare(new ImageGenerationRequest("一只猫"),
                            model("gemini-2.5-flash-image", ImageGenerationProtocol.GOOGLE_GENERATE_CONTENT),
                            provider());

            String preview = prepared.redactedPreview();
            assertFalse(preview.contains(API_KEY), preview);
            assertTrue(preview.contains("x-goog-api-key: ***"), preview);
        }

        @Test
        @DisplayName("ComfyUI 的 prepare 不含本地运行时信息，用占位标注待提交时补齐")
        void comfyuiPreviewMarksPendingValues() throws IOException {
            PreparedImageRequest prepared = ImageProtocolAdapters
                    .forProtocol(ImageGenerationProtocol.COMFYUI)
                    .prepare(new ImageGenerationRequest("一只猫"),
                            model("sdxl", ImageGenerationProtocol.COMFYUI), provider());

            assertEquals(0, received.get());
            String preview = prepared.redactedPreview();
            assertTrue(preview.contains(ComfyuiAdapter.PENDING_CHECKPOINT), preview);
            assertTrue(preview.contains("EmptyLatentImage"), preview);
        }
    }
}
