package com.zl.ai.gladosclaw.tools;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.zl.ai.gladosclaw.providers.LLMRequestBuilder;
import com.zl.ai.gladosclaw.providers.Message;
import com.zl.ai.gladosclaw.session.SessionManager;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 生成图在会话历史与模型请求里的形态（需求 §4.3 / §6）。
 *
 * <p>会话只保存工作空间相对引用与元数据；磁盘上的会话 JSON 不得出现新图的
 * {@code data:image} 或 base64。旧记录的 data URL 仍然可读，但不会被改写。</p>
 */
@DisplayName("生成图会话历史形态测试")
class GeneratedImageHistoryTest {

    private static final String REFERENCE = "uploads/generated-images/abc123.png";

    @Test
    @DisplayName("挂到 assistant 消息上的是引用与元数据，不是图片字节")
    void attachesReferencesAndMetadata() {
        Message message = Message.assistant("已生成图片");

        GeneratedImageAttachments.attach(message, List.of(
                new GeneratedImage(REFERENCE, "seedream-5.0", 0.02)));

        assertEquals(List.of(REFERENCE), message.getImages());
        assertEquals(1, message.getImageMetas().size());
        assertEquals("seedream-5.0", message.getImageMetas().get(0).getModel());
        assertEquals(0.02, message.getImageMetas().get(0).getCost(), 1e-9);
        assertFalse(message.getImages().get(0).contains("base64"));
    }

    @Test
    @DisplayName("没有生成图时不写任何字段（不留下空数组）")
    void emptyListWritesNothing() {
        Message message = Message.assistant("没有图片");
        GeneratedImageAttachments.attach(message, List.of());
        GeneratedImageAttachments.attach(message, null);

        assertFalse(message.hasImages());
        assertNull(message.getImageMetas());
    }

    @Test
    @DisplayName("落盘的会话 JSON 不含 base64 或 data:image")
    void sessionJsonContainsNoBase64(@TempDir Path workspace) throws Exception {
        SessionManager sessions = new SessionManager(workspace.resolve("sessions").toString());
        Message assistant = Message.assistant("已生成图片");
        GeneratedImageAttachments.attach(assistant, List.of(
                new GeneratedImage(REFERENCE, "seedream-5.0", 0.02),
                new GeneratedImage("uploads/generated-images/def456.jpg", "local-sd", null)));
        sessions.addFullMessage("web:images", Message.user("画两只猫"));
        sessions.addFullMessage("web:images", assistant);
        sessions.save(sessions.getOrCreate("web:images"));

        String json = readSessionJson(workspace);
        assertTrue(json.contains(REFERENCE), "会话必须保存文件引用");
        assertTrue(json.contains("seedream-5.0"), "会话必须保存模型元数据");
        assertFalse(json.contains("base64"), "会话 JSON 不得包含 base64");
        assertFalse(json.contains("data:image"), "会话 JSON 不得包含内联图片");
    }

    @Test
    @DisplayName("旧会话里的 data URL 仍可原样读出（兼容只读，不迁移不改写）")
    void legacyDataUrlStillLoads(@TempDir Path workspace) throws Exception {
        SessionManager sessions = new SessionManager(workspace.resolve("sessions").toString());
        String legacy = "data:image/png;base64,QUJD";
        Message assistant = Message.assistant("上一轮生成的图");
        assistant.setImages(List.of(legacy));
        sessions.addFullMessage("web:legacy", assistant);
        sessions.save(sessions.getOrCreate("web:legacy"));

        List<Message> history = new SessionManager(workspace.resolve("sessions").toString())
                .getHistory("web:legacy");
        assertEquals(1, history.size());
        assertEquals(List.of(legacy), history.get(0).getImages());

        // 读取不触发迁移：磁盘内容保持原样
        assertTrue(readSessionJson(workspace).contains("data:image/png;base64,QUJD"));
    }

    @Test
    @DisplayName("生成图引用不会作为图片附件进入模型请求（assistant 消息不参与多模态拼装）")
    void generatedReferencesNeverReachTheModelAsImages() throws Exception {
        Message assistant = Message.assistant("已生成图片");
        GeneratedImageAttachments.attach(assistant, List.of(
                new GeneratedImage(REFERENCE, "seedream-5.0", 0.02)));

        LLMRequestBuilder builder = new LLMRequestBuilder(new ObjectMapper());
        String body = builder.toJson(builder.buildRequestBody(
                List.of(assistant), List.of(), "test-model", Map.of()));

        assertFalse(body.contains("base64"), body);
        assertFalse(body.contains(REFERENCE), "引用不应出现在模型请求里：" + body);
        assertFalse(body.contains("image_url"), body);
    }

    private static String readSessionJson(Path workspace) throws Exception {
        Path sessionsDir = workspace.resolve("sessions");
        try (var stream = Files.list(sessionsDir)) {
            Path file = stream.filter(path -> path.getFileName().toString().endsWith(".json"))
                    .findFirst().orElseThrow();
            return Files.readString(file);
        }
    }
}
