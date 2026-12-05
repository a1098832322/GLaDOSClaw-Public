package com.zl.ai.gladosclaw.channels;

import com.zl.ai.gladosclaw.bus.MessageBus;
import com.zl.ai.gladosclaw.bus.OutboundAttachment;
import com.zl.ai.gladosclaw.bus.OutboundMessage;
import com.zl.ai.gladosclaw.plugin.BridgeProtocol;
import com.zl.ai.gladosclaw.plugin.PluginBridge;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * FR-BOT-M03：能力协商、媒体出站、能力不足时的明确提示与旧插件纯文本回退。
 */
class PluginChannelMediaTest {

    @TempDir
    Path workspace;

    /** 记录请求并按脚本返回结果的桥接替身；不启动任何子进程。 */
    private static final class FakeBridge extends PluginBridge {
        final List<BridgeProtocol.Request> requests = new ArrayList<>();
        final Map<String, BridgeProtocol.Response> scripted = new HashMap<>();

        FakeBridge() { super(Path.of("."), 1000L); }

        void script(String method, Map<String, Object> result) {
            BridgeProtocol.Response response = new BridgeProtocol.Response();
            response.result = result;
            scripted.put(method, response);
        }

        void scriptError(String method, String message) {
            BridgeProtocol.Response response = new BridgeProtocol.Response();
            BridgeProtocol.ErrorInfo error = new BridgeProtocol.ErrorInfo();
            error.code = -32601;
            error.message = message;
            response.error = error;
            scripted.put(method, response);
        }

        @Override
        public BridgeProtocol.Response sendRequest(String method, Map<String, Object> params) {
            BridgeProtocol.Request request = new BridgeProtocol.Request(method, params);
            requests.add(request);
            BridgeProtocol.Response response = scripted.get(method);
            if (response == null) {
                BridgeProtocol.Response ok = new BridgeProtocol.Response();
                ok.result = Map.of("ok", true);
                return ok;
            }
            return response;
        }

        BridgeProtocol.Request lastRequest(String method) {
            for (int i = requests.size() - 1; i >= 0; i--) {
                if (method.equals(requests.get(i).method)) return requests.get(i);
            }
            return null;
        }
    }

    private PluginChannel channel(FakeBridge bridge, Map<String, Object> pluginConfig) {
        PluginChannel channel = new PluginChannel("qqbot", "qqbot", "openclaw-qqbot", bridge,
                new MessageBus(), pluginConfig, List.of(), null, workspace);
        // 走真实的 start() 路径：配置注入 → channel.start → 能力协商，
        // 替身桥接不启动任何子进程。
        channel.start();
        return channel;
    }

    private static Map<String, Object> mediaCapabilities() {
        Map<String, Object> caps = new HashMap<>();
        caps.put("text", true);
        caps.put("image", true);
        caps.put("file", true);
        caps.put("maxImageBytes", 10485760L);
        caps.put("maxFileBytes", 20971520L);
        caps.put("maxAttachments", 10);
        caps.put("supportsDataUrl", true);
        caps.put("supportsLocalFileReference", false);
        return caps;
    }

    @Test
    void negotiatesCapabilitiesOnceAndCachesThem() {
        FakeBridge bridge = new FakeBridge();
        bridge.script(BridgeProtocol.METHOD_CHANNEL_CAPABILITIES, mediaCapabilities());
        PluginChannel channel = channel(bridge, Map.of());

        assertTrue(channel.capabilities().image());
        assertTrue(channel.capabilities().file());
        assertTrue(channel.capabilities().supportsMedia());

        channel.capabilities();
        long negotiations = bridge.requests.stream()
                .filter(r -> BridgeProtocol.METHOD_CHANNEL_CAPABILITIES.equals(r.method)).count();
        assertEquals(1, negotiations, "能力协商必须缓存，不能每次发送都问一次");
    }

    @Test
    void oldPluginWithoutCapabilitiesFallsBackToTextOnly() {
        FakeBridge bridge = new FakeBridge();
        bridge.scriptError(BridgeProtocol.METHOD_CHANNEL_CAPABILITIES, "Unknown method: channel.capabilities");
        PluginChannel channel = channel(bridge, Map.of());

        assertFalse(channel.capabilities().supportsMedia());
        // 旧插件仍可发送纯文本，且请求里不出现 attachments
        channel.send(new OutboundMessage("qqbot", "chat-1", "hello"));
        BridgeProtocol.Request sent = bridge.lastRequest(BridgeProtocol.METHOD_CHANNEL_SEND);
        assertEquals("hello", sent.params.get("text"));
        assertFalse(sent.params.containsKey("attachments"));
    }

    @Test
    void mediaAttachmentIsSentAndTextStillDelivered() throws IOException {
        FakeBridge bridge = new FakeBridge();
        bridge.script(BridgeProtocol.METHOD_CHANNEL_CAPABILITIES, mediaCapabilities());
        PluginChannel channel = channel(bridge, Map.of());
        Path image = workspace.resolve("uploads/pic.png");
        Files.createDirectories(image.getParent());
        Files.write(image, new byte[64]);

        OutboundMessage message = new OutboundMessage("qqbot", "chat-1", "已为你生成图片");
        message.setAttachments(List.of(OutboundAttachment.builder()
                .kind(OutboundAttachment.Kind.IMAGE).fileName("pic.png")
                .mimeType("image/png").workspacePath(image.toString()).build()));
        channel.send(message);

        BridgeProtocol.Request sent = bridge.lastRequest(BridgeProtocol.METHOD_CHANNEL_SEND);
        assertEquals("已为你生成图片", sent.params.get("text"));
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> attachments = (List<Map<String, Object>>) sent.params.get("attachments");
        assertEquals(1, attachments.size());
        assertEquals("image", attachments.get(0).get("kind"));
        assertEquals("pic.png", attachments.get(0).get("fileName"));
    }

    @Test
    void unsupportedMediaIsReportedInTextNotSilentlyDropped() throws IOException {
        FakeBridge bridge = new FakeBridge();
        bridge.script(BridgeProtocol.METHOD_CHANNEL_CAPABILITIES, mediaCapabilities());
        PluginChannel channel = channel(bridge, Map.of());
        Path file = workspace.resolve("uploads/report.pdf");
        Files.createDirectories(file.getParent());
        Files.write(file, new byte[64]);

        OutboundMessage message = new OutboundMessage("qqbot", "chat-1", "报告已生成");
        message.setAttachments(List.of(OutboundAttachment.builder()
                .kind(OutboundAttachment.Kind.FILE).fileName("report.pdf")
                .mimeType("application/pdf").workspacePath(file.toString()).build()));
        channel.send(message);

        BridgeProtocol.Request sent = bridge.lastRequest(BridgeProtocol.METHOD_CHANNEL_SEND);
        String text = String.valueOf(sent.params.get("text"));
        assertTrue(text.contains("报告已生成"), "文本必须照常送达");
        assertTrue(text.contains("以下附件未能发送"), "被拒绝的附件必须明确说明，不得静默丢弃");
        assertTrue(text.contains("report.pdf"));
        assertFalse(sent.params.containsKey("attachments"), "策略默认只允许图片，文件不应进入附件列表");
    }

    @Test
    void textOnlyChannelExplainsThatMediaIsUnsupported() throws IOException {
        FakeBridge bridge = new FakeBridge();
        bridge.scriptError(BridgeProtocol.METHOD_CHANNEL_CAPABILITIES, "Unknown method");
        PluginChannel channel = channel(bridge, Map.of());
        Path image = workspace.resolve("uploads/pic.png");
        Files.createDirectories(image.getParent());
        Files.write(image, new byte[64]);

        OutboundMessage message = new OutboundMessage("qqbot", "chat-1", "图片");
        message.setAttachments(List.of(OutboundAttachment.builder()
                .kind(OutboundAttachment.Kind.IMAGE).fileName("pic.png")
                .mimeType("image/png").workspacePath(image.toString()).build()));
        channel.send(message);

        BridgeProtocol.Request sent = bridge.lastRequest(BridgeProtocol.METHOD_CHANNEL_SEND);
        String text = String.valueOf(sent.params.get("text"));
        assertTrue(text.contains("当前 BOT 通道不支持发送图片/文件"));
    }

    @Test
    void sensitiveFileIsRejectedBeforeReachingThePlugin() throws IOException {
        FakeBridge bridge = new FakeBridge();
        bridge.script(BridgeProtocol.METHOD_CHANNEL_CAPABILITIES, mediaCapabilities());
        PluginChannel channel = channel(bridge, Map.of());
        Path secret = workspace.resolve(".ssh/id_rsa");
        Files.createDirectories(secret.getParent());
        Files.write(secret, new byte[64]);

        OutboundMessage message = new OutboundMessage("qqbot", "chat-1", "看看这个");
        message.setAttachments(List.of(OutboundAttachment.builder()
                .kind(OutboundAttachment.Kind.IMAGE).fileName("id_rsa")
                .mimeType("image/png").workspacePath(secret.toString()).build()));
        channel.send(message);

        BridgeProtocol.Request sent = bridge.lastRequest(BridgeProtocol.METHOD_CHANNEL_SEND);
        assertFalse(sent.params.containsKey("attachments"));
        assertTrue(String.valueOf(sent.params.get("text")).contains("敏感目录"));
    }

    @Test
    void pluginDeclaredLimitsCannotWidenCoreCeiling() {
        FakeBridge bridge = new FakeBridge();
        Map<String, Object> generous = mediaCapabilities();
        // 插件谎报一个远大于核心上限的值：核心必须取更严格的一方
        generous.put("maxImageBytes", 500L * 1024 * 1024);
        bridge.script(BridgeProtocol.METHOD_CHANNEL_CAPABILITIES, generous);
        PluginChannel channel = channel(bridge, Map.of());

        assertEquals(com.zl.ai.gladosclaw.security.OutboundMediaPolicy.MAX_IMAGE_BYTES,
                channel.capabilities().maxImageBytes());
    }

    @Test
    void transportFailureStillThrowsSoDispatcherCanRetry() {
        FakeBridge bridge = new FakeBridge();
        bridge.scriptError(BridgeProtocol.METHOD_CHANNEL_SEND, "bridge exploded");
        PluginChannel channel = channel(bridge, Map.of());
        assertThrows(IllegalStateException.class,
                () -> channel.send(new OutboundMessage("qqbot", "chat-1", "hello")));
    }
}
