package com.zl.ai.gladosclaw.providers.imagetask;

import com.sun.net.httpserver.HttpServer;
import com.zl.ai.gladosclaw.config.ImageGenerationProtocol;
import com.zl.ai.gladosclaw.config.ModelsConfig;
import com.zl.ai.gladosclaw.config.ProvidersConfig;
import com.zl.ai.gladosclaw.providers.CostQuote;
import com.zl.ai.gladosclaw.providers.ImageGenerationRequest;
import com.zl.ai.gladosclaw.providers.ImageGenerationResult;
import com.zl.ai.gladosclaw.providers.ImageGenerationService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.InetSocketAddress;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 分级自检（通用生图架构 Phase 4）：三档各自的边界必须靠断言钉死，而不是靠实现者自觉。
 *
 * <p>四类硬约束：</p>
 * <ol>
 *   <li><b>静态干跑零外网</b>：计数器断言收到的请求数为 0（不是"看起来没发"）；</li>
 *   <li><b>云端探测需确认</b>：未确认时直接返回 CONFIRM_REQUIRED，且不触碰 HTTP 客户端；</li>
 *   <li><b>最小真实生成两段式</b>：没有令牌绝不发请求、绝不落盘；令牌一次性；</li>
 *   <li><b>不回退选型</b>：自检点名哪张模型就用哪张，失败如实失败。</li>
 * </ol>
 */
@DisplayName("生图分级自检")
class SelfCheckServiceTest {

    @TempDir
    Path workspace;

    @TempDir
    Path tempHome;

    private String originalUserHome;
    private HttpServer server;
    private String localBase;
    private AtomicInteger requests;
    private AtomicInteger responseStatus;
    private ModelsConfig models;
    private ProvidersConfig providers;

    @BeforeEach
    void setUp() throws Exception {
        originalUserHome = System.getProperty("user.home");
        System.setProperty("user.home", tempHome.toString());

        requests = new AtomicInteger();
        responseStatus = new AtomicInteger(200);
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            requests.incrementAndGet();
            byte[] body = "{}".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(responseStatus.get(), body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
        localBase = "http://127.0.0.1:" + server.getAddress().getPort();

        models = new ModelsConfig();
        providers = new ProvidersConfig();
        ProvidersConfig.ProviderConfig local = new ProvidersConfig.ProviderConfig();
        local.setApiBase(localBase);
        local.setApiKey("local-key");
        providers.addProvider("local", local);
        ProvidersConfig.ProviderConfig cloud = new ProvidersConfig.ProviderConfig();
        cloud.setApiBase("https://img.example.com/v1");
        cloud.setApiKey("sk-cloud-secret");
        providers.addProvider("cloud", cloud);

        models.getDefinitions().put("sd-model",
                imageModel("local", "sd-xl", ImageGenerationProtocol.SD_WEBUI));
        models.getDefinitions().put("cloud-model",
                imageModel("cloud", "gpt-image-1", ImageGenerationProtocol.OPENAI_IMAGES));
        models.getDefinitions().put("mm-model",
                imageModel("cloud", "qwen-image-3.0", ImageGenerationProtocol.DASHSCOPE_MM));
        ModelsConfig.ModelDefinition noProtocol = imageModel("local", "mystery",
                ImageGenerationProtocol.NONE);
        models.getDefinitions().put("no-protocol", noProtocol);
    }

    @AfterEach
    void tearDown() {
        if (server != null) server.stop(0);
        if (originalUserHome == null) {
            System.clearProperty("user.home");
        } else {
            System.setProperty("user.home", originalUserHome);
        }
    }

    private static ModelsConfig.ModelDefinition imageModel(String provider, String model,
                                                           ImageGenerationProtocol protocol) {
        ModelsConfig.ModelDefinition definition = new ModelsConfig.ModelDefinition(provider, model, null);
        definition.setType(ModelsConfig.ModelDefinition.TYPE_IMAGE);
        definition.setImageCapabilities(List.of("t2i"));
        definition.setImageProtocol(protocol);
        return definition;
    }

    private SelfCheckService service(ImageGenerationService imageService, HttpClient client) {
        return new SelfCheckService(models, providers, imageService, client);
    }

    private static ImageGenerationService unusedImageService() {
        return mock(ImageGenerationService.class);
    }

    // ==================== 第一档：静态干跑（零外网） ====================

    @Nested
    @DisplayName("静态干跑")
    class StaticDryRun {

        @Test
        @DisplayName("只编译不发送：请求计数为 0，且预览不含凭证值")
        void sendsNothingAndRedactsCredentials() throws Exception {
            HttpClient client = mock(HttpClient.class);
            SelfCheckService service = service(unusedImageService(), client);

            SelfCheckService.CheckResult result = service.staticDryRun("cloud-model",
                    Map.of("prompt", "一只猫", "n", 2));

            assertTrue(result.ok(), result.message());
            assertEquals(SelfCheckService.OK, result.category());
            assertFalse(result.networkSent(), "静态干跑不得发送任何网络请求");
            assertEquals(0, requests.get(), "本地桩服务器不得收到请求");
            verify(client, never()).send(any(), any());

            String preview = String.valueOf(result.details().get("preview"));
            assertTrue(preview.contains("GET") || preview.contains("POST"), preview);
            assertFalse(preview.contains("sk-cloud-secret"), "预览不得泄露 API Key：" + preview);
            assertTrue(preview.contains("Authorization: ***"),
                    "鉴权头必须是打码后的固定形态：" + preview);
        }

        @Test
        @DisplayName("URL 形态的参考图：明确拒绝（NOT_SUPPORTED），不是静默丢掉")
        void rejectsUrlReferenceImages() {
            String url = localBase + "/foo.png";
            SelfCheckService.CheckResult result =
                    service(unusedImageService(), mock(HttpClient.class))
                            .staticDryRun("sd-model", Map.of("referenceImages", List.of(Map.of("url", url))));

            assertEquals(SelfCheckService.NOT_SUPPORTED, result.category(), result.message());
            assertTrue(result.message().contains("URL"), result.message());
            assertEquals(0, requests.get(), "拒绝路径更不该出网");
        }

        @Test
        @DisplayName("内联 base64 参考图的预览被截断，不整段回显图片字节")
        void truncatesInlineReferenceInPreview() {
            String base64 = "iVBORw0KGgo".repeat(40);
            SelfCheckService.CheckResult result =
                    service(unusedImageService(), mock(HttpClient.class))
                            .staticDryRun("mm-model", Map.of(
                                    "prompt", "改成水彩",
                                    "referenceImages", List.of(Map.of("mimeType", "image/png", "base64", base64))));

            String preview = String.valueOf(result.details().get("preview"));
            assertEquals(0, requests.get());
            assertFalse(preview.contains(base64), "不得整段回显参考图字节");
        }

        @Test
        @DisplayName("未配置生图协议：如实拒绝，不猜一个协议去测")
        void refusesModelWithoutProtocol() {
            IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                    () -> service(unusedImageService(), mock(HttpClient.class))
                            .staticDryRun("no-protocol", Map.of()));
            assertTrue(error.getMessage().contains("生图协议"), error.getMessage());
            assertEquals(0, requests.get());
        }

        @Test
        @DisplayName("模型不存在 / 非图像模型：拒绝并说明原因")
        void refusesUnknownAndNonImageModels() {
            SelfCheckService service = service(unusedImageService(), mock(HttpClient.class));
            assertTrue(assertThrows(IllegalArgumentException.class,
                    () -> service.staticDryRun("nope", Map.of())).getMessage().contains("模型不存在"));

            ModelsConfig.ModelDefinition text = new ModelsConfig.ModelDefinition("local", "gpt-4o", null);
            models.getDefinitions().put("text-model", text);
            assertTrue(assertThrows(IllegalArgumentException.class,
                    () -> service.staticDryRun("text-model", Map.of())).getMessage().contains("不是图像模型"));
        }
    }

    // ==================== 第二档：连通性探测 ====================

    @Nested
    @DisplayName("连通性探测")
    class Connectivity {

        @Test
        @DisplayName("云端未确认：返回 CONFIRM_REQUIRED 且不发起任何请求")
        void requiresConfirmationForCloud() throws Exception {
            HttpClient client = mock(HttpClient.class);
            SelfCheckService.CheckResult result = service(unusedImageService(), client)
                    .connectivityProbe("cloud-model", false);

            assertEquals(SelfCheckService.CONFIRM_REQUIRED, result.category(), result.message());
            assertTrue(result.confirmationRequired());
            // 是"将要出网"，不是"已经出网"：这一档一个请求都没发，
            // networkSent 置真会让界面与审计都以为已经花过钱
            assertFalse(result.networkSent(), "等待确认时不得声称已发出请求");
            assertTrue(String.valueOf(result.message()).contains("将向"),
                    "未出网这件事要靠将来时的话术表达：" + result.message());
            verify(client, never()).send(any(), any());
            assertFalse(String.valueOf(result.message()).contains("sk-cloud-secret"),
                    "提示里不得回显凭证");
        }

        @Test
        @DisplayName("回环地址免确认：真发一次只读探测并计数")
        void loopbackProbeActuallyRuns() {
            responseStatus.set(200);
            SelfCheckService.CheckResult result = service(unusedImageService(), HttpClient.newHttpClient())
                    .connectivityProbe("sd-model", false);

            assertEquals(SelfCheckService.OK, result.category(), result.message());
            assertEquals(1, requests.get(), "回环地址不需要确认，应真的探测一次");
        }

        @Test
        @DisplayName("凭证被拒 → AUTH_FAILED（服务可达，问题在 Key）")
        void reportsAuthFailure() {
            responseStatus.set(401);
            SelfCheckService.CheckResult result = service(unusedImageService(), HttpClient.newHttpClient())
                    .connectivityProbe("sd-model", false);

            assertEquals(SelfCheckService.AUTH_FAILED, result.category(), result.message());
            assertFalse(result.ok());
        }

        @Test
        @DisplayName("探测端点不存在 → INCONCLUSIVE：不谎报成功也不谎报失败")
        void reportsInconclusiveOn404() {
            responseStatus.set(404);
            SelfCheckService.CheckResult result = service(unusedImageService(), HttpClient.newHttpClient())
                    .connectivityProbe("sd-model", false);

            assertEquals(SelfCheckService.INCONCLUSIVE, result.category(), result.message());
            assertFalse(result.ok());
        }

        @Test
        @DisplayName("没有免费只读探测路径的协议：NOT_SUPPORTED，并指向最小真实生成")
        void reportsNotSupportedWithoutProbe() {
            SelfCheckService.CheckResult result =
                    service(unusedImageService(), mock(HttpClient.class)).connectivityProbe("mm-model", true);

            assertEquals(SelfCheckService.NOT_SUPPORTED, result.category(), result.message());
            assertTrue(result.message().contains("最小真实生成"), result.message());
            assertFalse(result.networkSent());
        }
    }

    // ==================== 第三档：最小真实生成 ====================

    @Nested
    @DisplayName("最小真实生成")
    class Minimal {

        @Test
        @DisplayName("第一步只报计划与费用：未配置单价时必须显式标记费用未知（不是 0）")
        void previewReportsUnknownCostExplicitly() {
            ImageGenerationService imageService = mock(ImageGenerationService.class);
            when(imageService.quoteCost(any())).thenReturn(CostQuote.unknown("模型未配置单价"));

            SelfCheckService.MinimalPreview preview =
                    service(imageService, mock(HttpClient.class)).previewMinimal("cloud-model", Map.of());

            assertEquals("gpt-image-1", preview.modelName(), "展示的是供应商侧真实模型 id");
            assertEquals("cloud-model", preview.configName(), "回传令牌时要用的本地配置名");
            assertEquals("cloud", preview.provider());
            assertEquals(1, preview.count());
            assertEquals("T2I", preview.operation());
            assertFalse(preview.confirmToken().isBlank());

            Map<String, Object> payload = preview.toMap();
            assertEquals(Boolean.TRUE, payload.get("costUnknown"));
            @SuppressWarnings("unchecked")
            Map<String, Object> cost = (Map<String, Object>) payload.get("cost");
            assertNull(cost.get("amount"), "费用未知时金额必须为 null，不能被当成 0");
            assertEquals("UNKNOWN", cost.get("kind"));
            assertEquals(0, requests.get(), "预览阶段不得出网");
            verify(imageService, never()).generate(any());
        }

        @Test
        @DisplayName("没有确认令牌：拒绝执行且不发请求")
        void refusesWithoutToken() {
            ImageGenerationService imageService = mock(ImageGenerationService.class);
            SelfCheckService service = service(imageService, mock(HttpClient.class));

            assertTrue(assertThrows(IllegalArgumentException.class,
                    () -> service.minimalRealGen("cloud-model", null)).getMessage().contains("确认令牌"));
            assertTrue(assertThrows(IllegalArgumentException.class,
                    () -> service.minimalRealGen("cloud-model", " ")).getMessage().contains("确认令牌"));
            verify(imageService, never()).generate(any());
            assertEquals(0, requests.get());
        }

        @Test
        @DisplayName("令牌无效 / 已用过 / 与模型不匹配：一律拒绝执行")
        void refusesBadTokens() {
            ImageGenerationService imageService = mock(ImageGenerationService.class);
            when(imageService.quoteCost(any())).thenReturn(CostQuote.estimate(0.2, "单价 ¥0.2"));
            when(imageService.generate(any())).thenReturn(result());
            SelfCheckService service = service(imageService, mock(HttpClient.class));

            assertTrue(assertThrows(IllegalArgumentException.class,
                    () -> service.minimalRealGen("cloud-model", "not-a-token")).getMessage().contains("无效"));

            String token = service.previewMinimal("cloud-model", Map.of()).confirmToken();
            // 令牌绑定了 cloud-model：换个模型即拒绝
            assertTrue(assertThrows(IllegalArgumentException.class,
                    () -> service.minimalRealGen("mm-model", token)).getMessage().contains("不匹配"));
            verify(imageService, never()).generate(any());
        }

        @Test
        @DisplayName("凭令牌执行：点名模型不参与轮换，成功后图片不落盘，令牌一次性")
        void generatesExactlyOnceWithoutFallback() {
            ImageGenerationService imageService = mock(ImageGenerationService.class);
            when(imageService.quoteCost(any())).thenReturn(CostQuote.estimate(0.2, "单价 ¥0.2"));
            when(imageService.generate(any())).thenReturn(result());
            SelfCheckService service = service(imageService, mock(HttpClient.class));

            String token = service.previewMinimal("cloud-model", Map.of("prompt", "自检")).confirmToken();
            SelfCheckService.CheckResult result = service.minimalRealGen("cloud-model", token);

            assertTrue(result.ok(), result.message());
            assertEquals(SelfCheckService.OK, result.category());
            assertTrue(result.networkSent());
            assertEquals(Boolean.FALSE, result.details().get("persisted"));

            org.mockito.ArgumentCaptor<ImageGenerationRequest> captor =
                    org.mockito.ArgumentCaptor.forClass(ImageGenerationRequest.class);
            verify(imageService).generate(captor.capture());
            assertEquals("cloud-model", captor.getValue().getModelName(),
                    "自检必须点名固定模型（配置名），不得回退到候选轮换");
            assertEquals(1, captor.getValue().getCount());

            // 令牌一次性：重放必须失败
            assertThrows(IllegalArgumentException.class, () -> service.minimalRealGen("cloud-model", token));
            verify(imageService).generate(any());
        }

        @Test
        @DisplayName("提交后结果不可判定 → GENERATION_UNKNOWN（禁止自动重提）")
        void reportsUnknownAfterSubmission() {
            ImageGenerationService imageService = mock(ImageGenerationService.class);
            when(imageService.quoteCost(any())).thenReturn(CostQuote.estimate(0.2, "单价 ¥0.2"));
            when(imageService.generate(any())).thenThrow(new IllegalStateException("poll failed",
                    new ImageTaskException(ImageTaskState.POLL_FAILED, ImageTaskException.Phase.POLL, "轮询失败")));
            SelfCheckService service = service(imageService, mock(HttpClient.class));

            String token = service.previewMinimal("cloud-model", Map.of()).confirmToken();
            SelfCheckService.CheckResult result = service.minimalRealGen("cloud-model", token);

            assertEquals(SelfCheckService.GENERATION_UNKNOWN, result.category(), result.message());
            assertFalse(result.ok());
            verify(imageService).generate(any());
        }

        @Test
        @DisplayName("提交前失败 → GENERATION_FAILED（可以安全重试）")
        void reportsFailedBeforeSubmission() {
            ImageGenerationService imageService = mock(ImageGenerationService.class);
            when(imageService.quoteCost(any())).thenReturn(CostQuote.estimate(0.2, "单价 ¥0.2"));
            when(imageService.generate(any())).thenThrow(new IllegalArgumentException("401 未授权"));
            SelfCheckService service = service(imageService, mock(HttpClient.class));

            String token = service.previewMinimal("cloud-model", Map.of()).confirmToken();
            SelfCheckService.CheckResult result = service.minimalRealGen("cloud-model", token);

            assertEquals(SelfCheckService.GENERATION_FAILED, result.category(), result.message());
            assertFalse(result.ok());
        }

        private static ImageGenerationResult result() {
            return new ImageGenerationResult(
                    List.of(new ImageGenerationResult.ImageOutput("image/png", "AQID")),
                    "gpt-image-1", 0.2);
        }
    }
}
