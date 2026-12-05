package com.zl.ai.gladosclaw.bus;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** FR-BOT-M01：统一出站媒体模型与向后兼容。 */
class OutboundAttachmentTest {

    @Test
    void wireFormatCarriesOnlyDeclaredFields() {
        OutboundAttachment attachment = OutboundAttachment.builder()
                .kind(OutboundAttachment.Kind.IMAGE)
                .fileName("generated-20260925.png")
                .mimeType("IMAGE/PNG")
                .sizeBytes(2048)
                .dataUrl("data:image/png;base64,AAAA")
                .caption("生成结果")
                .sha256("abc123")
                .build();

        Map<String, Object> wire = attachment.toWireMap();
        assertEquals("image", wire.get("kind"));
        assertEquals("generated-20260925.png", wire.get("fileName"));
        // MIME 统一小写，避免平台侧大小写不一致导致的白名单漏判
        assertEquals("image/png", wire.get("mimeType"));
        assertEquals(2048L, wire.get("sizeBytes"));
        assertEquals("data:image/png;base64,AAAA", wire.get("dataUrl"));
        assertEquals("生成结果", wire.get("caption"));
        assertEquals("abc123", wire.get("sha256"));
        assertFalse(wire.containsKey("workspacePath"), "未设置的可选字段不得出现在线格式里");
    }

    @Test
    void describeNeverLeaksInlineContentOrFullPath() {
        OutboundAttachment attachment = OutboundAttachment.builder()
                .kind(OutboundAttachment.Kind.FILE)
                .fileName("report.pdf")
                .mimeType("application/pdf")
                .sizeBytes(1024)
                .workspacePath("C:/very/secret/place/report.pdf")
                .dataUrl("data:application/pdf;base64,SECRETPAYLOAD")
                .build();

        String described = attachment.describe();
        assertFalse(described.contains("SECRETPAYLOAD"), "审计摘要不得包含 base64 内容");
        assertFalse(described.contains("/very/secret"), "审计摘要不得包含宿主绝对路径");
        assertTrue(described.contains("report.pdf"));
    }

    @Test
    void blankOptionalFieldsAreDroppedAndKindDefaultsToFile() {
        OutboundAttachment attachment = OutboundAttachment.builder()
                .fileName("  ")
                .mimeType("   ")
                .dataUrl("  ")
                .build();
        assertEquals(OutboundAttachment.Kind.FILE, attachment.getKind());
        assertNull(attachment.getDataUrl());
        assertNull(attachment.getWorkspacePath());
        assertEquals("file-attachment", attachment.displayName());
        assertFalse(attachment.isSendable());
    }

    @Test
    void kindParsesWireValuesAndRejectsUnknown() {
        assertEquals(OutboundAttachment.Kind.IMAGE, OutboundAttachment.Kind.fromWire("IMAGE"));
        assertEquals(OutboundAttachment.Kind.FILE, OutboundAttachment.Kind.fromWire(" file "));
        assertNull(OutboundAttachment.Kind.fromWire("hologram"));
        assertNull(OutboundAttachment.Kind.fromWire(null));
    }

    @Test
    void messageKeepsTextOnlyConstructorsCompatible() {
        OutboundMessage message = new OutboundMessage("qqbot", "chat-1", "hello", "qqbot:chat-1");
        assertFalse(message.hasAttachments());
        assertEquals(List.of(), message.getAttachments());
        assertTrue(message.toString().contains("attachments=0"));

        message.setAttachments(List.of(OutboundAttachment.image("a.png", "image/png", "/ws/a.png")));
        assertTrue(message.hasAttachments());
        assertEquals(1, message.getAttachments().size());

        message.setAttachments(null);
        assertFalse(message.hasAttachments(), "null 必须收敛为空列表，调用方无需判空");
    }
}
