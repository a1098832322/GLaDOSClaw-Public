package com.zl.ai.gladosclaw.channels;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import com.zl.ai.gladosclaw.bus.MessageBus;
import com.zl.ai.gladosclaw.config.Config;
import com.zl.ai.gladosclaw.config.ImageGenerationProtocol;
import com.zl.ai.gladosclaw.config.ModelsConfig;
import com.zl.ai.gladosclaw.config.ProvidersConfig;
import com.zl.ai.gladosclaw.image.DirectImageModeService;
import com.zl.ai.gladosclaw.plugin.BridgeProtocol;
import com.zl.ai.gladosclaw.plugin.PluginBridge;
import com.zl.ai.gladosclaw.providers.ImageGenerationService;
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
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.*;

/**
 * QQBOT 生图闭环（需求 FR-13）：入站 {@code /draw} 命令 → 直连生图 → 生成文件经
 * 通道附件契约回发（能力协商与 {@code OutboundMediaPolicy} 全程生效）。
 *
 * <p>用桥接替身模拟 QQ 插件：不启动任何子进程、不访问真实 QQ。</p>
 */
@DisplayName("QQBOT 生图命令闭环")
class QqBotImageCommandTest {

    private static final String TINY_PNG_B64 =
            "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mP8z8BQDwAEhQGAhKmMIQAAAABJRU5ErkJggg==";

    @TempDir
    Path workspace;

    private HttpServer provider;
    private ChannelImageCommandHandler imageCommands;
    private final List<String> generationBodies = new ArrayList<>();

    @BeforeEach
    void setUp() throws IOException {
        provider = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        provider.createContext("/v1/images/generations", exchange -> {
            generationBodies.add(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            respond(exchange, 200, "{\"data\":[{\"b64_json\":\"" + TINY_PNG_B64 + "\"}]}");
        });
        provider.start();

        Config config = Config.defaultConfig();
        config.getAgent().setWorkspace(workspace.toString());
        ProvidersConfig.ProviderConfig p = new ProvidersConfig.ProviderConfig();
        p.setApiBase("http://127.0.0.1:" + provider.getAddress().getPort() + "/v1");
        p.setApiKey("sk-qqbot");
        config.getProviders().addProvider("img", p);
        ModelsConfig.ModelDefinition model = new ModelsConfig.ModelDefinition("img", "gpt-image-2", null);
        model.setType(ModelsConfig.ModelDefinition.TYPE_IMAGE);
        model.setImageCapabilities(List.of("t2i", "i2i"));
        model.setImageProtocol(ImageGenerationProtocol.OPENAI_IMAGES);
        config.getModels().getDefinitions().put("gpt-image-2", model);

        imageCommands = new ChannelImageCommandHandler(() -> new DirectImageModeService(
                new ImageGenerationService(config.getModels(), config.getProviders()),
                new GeneratedImageStore(workspace.toString(),
                        AttachmentOwnershipStore.shared(workspace.toString())),
                new SessionManager(workspace.toString())), workspace.toString());
    }

    @AfterEach
    void tearDown() {
        if (imageCommands != null) imageCommands.shutdown();
        if (provider != null) provider.stop(0);
    }

    private static void respond(HttpExchange exchange, int status, String json) throws IOException {
        byte[] body = json.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, body.length);
        exchange.getResponseBody().write(body);
        exchange.close();
    }

    /** 记录请求并可脚本化返回的桥接替身（不启动子进程）。 */
    private static final class FakeBridge extends PluginBridge {
        final List<BridgeProtocol.Request> requests = new ArrayList<>();
        final Map<String, BridgeProtocol.Response> scripted = new HashMap<>();
        Consumer<BridgeProtocol.Event> listener;

        FakeBridge() {
            super(Path.of("."), 1000L);
        }

        void script(String method, Map<String, Object> result) {
            BridgeProtocol.Response response = new BridgeProtocol.Response();
            response.result = result;
            scripted.put(method, response);
        }

        @Override
        public void addEventListener(Consumer<BridgeProtocol.Event> listener) {
            this.listener = listener;
        }

        @Override
        public BridgeProtocol.Response sendRequest(String method, Map<String, Object> params) {
            requests.add(new BridgeProtocol.Request(method, params));
            BridgeProtocol.Response response = scripted.get(method);
            if (response != null) return response;
            BridgeProtocol.Response ok = new BridgeProtocol.Response();
            ok.result = Map.of("ok", true);
            return ok;
        }

        BridgeProtocol.Request lastRequest(String method) {
            for (int i = requests.size() - 1; i >= 0; i--) {
                if (method.equals(requests.get(i).method)) return requests.get(i);
            }
            return null;
        }
    }

    private static Map<String, Object> mediaCapabilities() {
        Map<String, Object> caps = new HashMap<>();
        caps.put("text", true);
        caps.put("image", true);
        caps.put("maxImageBytes", 10485760L);
        caps.put("maxAttachments", 10);
        caps.put("supportsDataUrl", true);
        caps.put("supportsLocalFileReference", false);
        return caps;
    }

    private static BridgeProtocol.Event inboundEvent(String content) {
        BridgeProtocol.Event event = new BridgeProtocol.Event();
        event.event = "channel.inbound";
        Map<String, Object> context = new HashMap<>();
        context.put("ChatId", "group-42");
        context.put("SenderId", "user-7");
        context.put("SessionKey", "qqbot:group-42");
        // 桥接把正文放在 context（BodyForAgent/Body），ingest 只带路由信息
        context.put("BodyForAgent", content);
        Map<String, Object> ingest = new HashMap<>();
        ingest.put("chatId", "group-42");
        event.payload = Map.of("context", context, "ingest", ingest);
        return event;
    }

    @Test
    @DisplayName("入站 /draw：生成图以通道附件回发，提示词不经聊天模型改写")
    void drawCommandReturnsImageAttachmentOverTheBridge() throws Exception {
        FakeBridge bridge = new FakeBridge();
        bridge.script(BridgeProtocol.METHOD_CHANNEL_CAPABILITIES, mediaCapabilities());
        PluginChannel channel = new PluginChannel("qqbot", "qqbot", "openclaw-qqbot", bridge,
                new MessageBus(), Map.of(), List.of(), null, workspace);
        channel.setImageCommandHandler(imageCommands);
        channel.start();

        assertNotNull(bridge.listener, "通道必须注册桥接事件监听器");
        bridge.listener.accept(inboundEvent("/draw 一只戴墨镜的橘猫"));

        // 生图是异步的：等待桥接收到 channel.send
        long deadline = System.currentTimeMillis() + 15_000L;
        BridgeProtocol.Request send = null;
        while (System.currentTimeMillis() < deadline) {
            send = bridge.lastRequest(BridgeProtocol.METHOD_CHANNEL_SEND);
            if (send != null) break;
            Thread.sleep(50);
        }
        assertNotNull(send, "生图完成后必须通过通道回发消息");

        @SuppressWarnings("unchecked")
        List<Map<String, Object>> attachments = (List<Map<String, Object>>) send.params.get("attachments");
        assertNotNull(attachments, "回复必须携带附件：" + send.params);
        assertEquals(1, attachments.size());
        Map<String, Object> attachment = attachments.get(0);
        assertEquals("image", String.valueOf(attachment.get("kind")));
        assertTrue(String.valueOf(attachment.get("dataUrl")).startsWith("data:image/png;base64,"),
                "QQ 侧不支持本地文件引用，必须内联 data URL：" + attachment.keySet());
        assertFalse(String.valueOf(send.params.get("text")).contains("base64"),
                "文本不得夹带图片正文");

        assertEquals(1, generationBodies.size());
        assertTrue(generationBodies.get(0).contains("一只戴墨镜的橘猫"), generationBodies.get(0));
        channel.stop();
    }

    @Test
    @DisplayName("生图命令被消费后不进入普通聊天链路")
    void imageCommandIsConsumedBeforeTheBus() throws Exception {
        FakeBridge bridge = new FakeBridge();
        bridge.script(BridgeProtocol.METHOD_CHANNEL_CAPABILITIES, mediaCapabilities());
        MessageBus bus = new MessageBus();
        PluginChannel channel = new PluginChannel("qqbot", "qqbot", "openclaw-qqbot", bridge,
                bus, Map.of(), List.of(), null, workspace);
        channel.setImageCommandHandler(imageCommands);
        channel.start();

        bridge.listener.accept(inboundEvent("/draw 一张图"));

        // 入站消息不得进入总线（否则会被当成普通聊天消息交给主模型）
        assertNull(bus.consumeInbound(500, java.util.concurrent.TimeUnit.MILLISECONDS),
                "生图命令不得进入聊天链路");
        channel.stop();
    }
}
