package com.zl.ai.gladosclaw.channels;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import com.zl.ai.gladosclaw.bus.OutboundAttachment;
import com.zl.ai.gladosclaw.bus.OutboundMessage;
import com.zl.ai.gladosclaw.config.Config;
import com.zl.ai.gladosclaw.config.ImageGenerationProtocol;
import com.zl.ai.gladosclaw.config.ModelsConfig;
import com.zl.ai.gladosclaw.config.ProvidersConfig;
import com.zl.ai.gladosclaw.image.DirectImageModeService;
import com.zl.ai.gladosclaw.providers.ImageGenerationService;
import com.zl.ai.gladosclaw.providers.Message;
import com.zl.ai.gladosclaw.session.SessionManager;
import com.zl.ai.gladosclaw.tools.GeneratedImageStore;
import com.zl.ai.gladosclaw.web.session.AttachmentOwnershipStore;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 通道显式生图命令（需求 §14 FR-13）：命令解析、入站参考图字节、出站附件回传与失败可读。
 */
@DisplayName("通道生图命令")
class ChannelImageCommandHandlerTest {

    private static final String TINY_PNG_B64 =
            "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mP8z8BQDwAEhQGAhKmMIQAAAABJRU5ErkJggg==";

    @TempDir
    Path workspace;

    private HttpServer provider;
    private ChannelImageCommandHandler handler;
    private final LinkedBlockingQueue<OutboundMessage> outbox = new LinkedBlockingQueue<>();
    private final List<String> sentBodies = new ArrayList<>();

    @BeforeEach
    void setUp() throws IOException {
        provider = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        provider.createContext("/v1/images/generations", exchange -> {
            sentBodies.add(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            respond(exchange, 200, "{\"data\":[{\"b64_json\":\"" + TINY_PNG_B64 + "\"}]}");
        });
        provider.createContext("/v1/images/edits", exchange -> {
            sentBodies.add(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.ISO_8859_1));
            respond(exchange, 200, "{\"data\":[{\"b64_json\":\"" + TINY_PNG_B64 + "\"}]}");
        });
        provider.start();

        Config config = Config.defaultConfig();
        config.getAgent().setWorkspace(workspace.toString());
        ProvidersConfig.ProviderConfig p = new ProvidersConfig.ProviderConfig();
        p.setApiBase("http://127.0.0.1:" + provider.getAddress().getPort() + "/v1");
        p.setApiKey("sk-channel");
        config.getProviders().addProvider("img", p);
        ModelsConfig.ModelDefinition model = new ModelsConfig.ModelDefinition("img", "gpt-image-2", null);
        model.setType(ModelsConfig.ModelDefinition.TYPE_IMAGE);
        model.setImageCapabilities(List.of("t2i", "i2i"));
        model.setImageProtocol(ImageGenerationProtocol.OPENAI_IMAGES);
        config.getModels().getDefinitions().put("gpt-image-2", model);

        var modeService = new DirectImageModeService(
                new ImageGenerationService(config.getModels(), config.getProviders()),
                new GeneratedImageStore(workspace.toString(),
                        AttachmentOwnershipStore.shared(workspace.toString())),
                new SessionManager(workspace.toString()));
        handler = new ChannelImageCommandHandler(() -> modeService, workspace.toString());
    }

    @AfterEach
    void tearDown() {
        if (handler != null) handler.shutdown();
        if (provider != null) provider.stop(0);
    }

    private static void respond(HttpExchange exchange, int status, String json) throws IOException {
        byte[] body = json.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, body.length);
        exchange.getResponseBody().write(body);
        exchange.close();
    }

    private OutboundMessage awaitReply() throws InterruptedException {
        OutboundMessage message = outbox.poll(15, TimeUnit.SECONDS);
        assertNotNull(message, "未收到通道回复");
        return message;
    }

    // ==================== 命令解析 ====================

    @Test
    @DisplayName("命令解析：支持中英文命令与多行提示词，非命令不拦截")
    void parsesImageCommands() {
        assertEquals(Optional.of("一只戴墨镜的橘猫"), ChannelImageCommandInterceptorPrompt("/draw 一只戴墨镜的橘猫"));
        assertEquals(Optional.of("a cat"), ChannelImageCommandInterceptorPrompt("/image a cat"));
        assertEquals(Optional.of("雪山背景\n人物不变"),
                ChannelImageCommandInterceptorPrompt("/生图 雪山背景\n人物不变"));
        assertEquals(Optional.of("夜景"), ChannelImageCommandInterceptorPrompt("/画图 夜景"));

        assertTrue(ChannelImageCommandInterceptorPrompt("/draw").isEmpty(), "缺少提示词不算命令");
        assertTrue(ChannelImageCommandInterceptorPrompt("帮我画一只猫").isEmpty(), "模糊请求不得自动改模式");
        assertTrue(ChannelImageCommandInterceptorPrompt("/new").isEmpty());
        assertTrue(ChannelImageCommandInterceptorPrompt(null).isEmpty());
    }

    private static Optional<String> ChannelImageCommandInterceptorPrompt(String content) {
        return ChannelImageCommandHandler.extractPrompt(content);
    }

    // ==================== 成功路径 ====================

    @Test
    @DisplayName("文生图命令：提示词逐字直达、图片以附件回传（含 dataUrl 与工作空间路径）")
    void generatesAndReturnsImageAttachment() throws Exception {
        String content = "/draw 一只戴墨镜的橘猫\n背景：霓虹雨夜";
        assertTrue(handler.handle("qqbot", "group-1", "qqbot:group-1", "alice", content,
                List.of(), outbox::add));

        OutboundMessage reply = awaitReply();
        assertTrue(reply.getContent().contains("已生成 1 张图片"), reply.getContent());
        assertEquals(1, reply.getAttachments().size());
        OutboundAttachment attachment = reply.getAttachments().get(0);
        assertEquals(OutboundAttachment.Kind.IMAGE, attachment.getKind());
        assertTrue(attachment.hasInlineData(), "QQ 侧只接受内联 data URL，必须带 dataUrl");
        assertTrue(attachment.getDataUrl().startsWith("data:image/png;base64,"));
        assertTrue(attachment.hasWorkspacePath(), "同时携带工作空间路径供支持的通道直接读取");
        assertFalse(attachment.getSha256().isBlank(), "必须带内容哈希供平台校验");
        assertFalse(attachment.describe().contains("base64"), "摘要不得泄露图片正文");

        // 提示词逐字进入协议层（不经任何模型改写）
        assertEquals(1, sentBodies.size());
        assertTrue(sentBodies.get(0).contains("一只戴墨镜的橘猫"), sentBodies.get(0));
        assertTrue(sentBodies.get(0).contains("霓虹雨夜"), sentBodies.get(0));
    }

    @Test
    @DisplayName("带参考图的命令走修图：入站图片以字节进入协议层")
    void inboundReferenceImageIsPassedAsBytes() throws Exception {
        Path reference = workspace.resolve("ref.png");
        Files.write(reference, java.util.Base64.getDecoder().decode(TINY_PNG_B64));

        assertTrue(handler.handle("qqbot", "group-1", "qqbot:group-1", "alice",
                "/draw 只把背景换成雪山", List.of(reference.toString()), outbox::add));

        OutboundMessage reply = awaitReply();
        assertTrue(reply.getContent().contains("已生成"), reply.getContent());
        assertEquals(1, sentBodies.size());
        assertTrue(sentBodies.get(0).contains("name=\"image\"; filename=\"reference-1.png\""),
                "入站参考图必须以图像数据进入协议层：" + sentBodies.get(0));
    }

    // ==================== 失败路径 ====================

    @Test
    @DisplayName("非图片的入站附件：给出可读拒绝，且不发起生图")
    void nonImageInboundAttachmentIsRejected() throws Exception {
        Path notAnImage = workspace.resolve("notes.txt");
        Files.writeString(notAnImage, "这不是图片");

        assertTrue(handler.handle("qqbot", "group-1", "qqbot:group-1", "alice",
                "/draw 一张图", List.of(notAnImage.toString()), outbox::add));

        OutboundMessage reply = awaitReply();
        assertTrue(reply.getContent().contains("不是受支持的图片格式"), reply.getContent());
        assertTrue(reply.getAttachments().isEmpty());
        assertTrue(sentBodies.isEmpty(), "校验失败不得发起生图调用");
    }

    @Test
    @DisplayName("上游失败：返回可读原因，绝不表述为已送达")
    void upstreamFailureIsReportedReadably() throws Exception {
        provider.stop(0);
        provider = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        provider.createContext("/v1/images/generations",
                exchange -> respond(exchange, 500, "{\"error\":{\"message\":\"boom\"}}"));
        provider.start();

        assertTrue(handler.handle("qqbot", "group-1", "qqbot:group-1", "alice",
                "/draw 一张图", List.of(), outbox::add));

        OutboundMessage reply = awaitReply();
        assertTrue(reply.getContent().contains("生图失败"), reply.getContent());
        assertTrue(reply.getAttachments().isEmpty());
        assertFalse(reply.getContent().contains("已生成"), "失败不得说成已生成：" + reply.getContent());
    }

    @Test
    @DisplayName("非命令消息不被消费（继续走普通聊天链路）")
    void nonCommandIsNotConsumed() {
        assertFalse(handler.handle("qqbot", "group-1", "qqbot:group-1", "alice",
                "帮我画一只猫", List.of(), outbox::add));
        assertTrue(outbox.isEmpty());
    }
}
