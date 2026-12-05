package com.zl.ai.gladosclaw.providers;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class LLMRequestBuilderAttachmentTest {

    @TempDir
    Path tempDir;

    @Test
    void sendsDocumentPathAndNameInsteadOfTryingToParseIt() throws Exception {
        Path document = tempDir.resolve("requirements.docx");
        Files.writeString(document, "placeholder");

        Object request = new LLMRequestBuilder().buildRequestBody(
                List.of(Message.user("请分析附件", List.of(document.toString()))),
                List.of(), "test-model", Map.of());

        String requestJson = request.toString();
        assertTrue(requestJson.contains("requirements.docx"));
        // JSON 序列化会把 Windows 路径的反斜杠转义成 \\，断言时对路径做同样转义以跨平台一致
        assertTrue(requestJson.contains(document.toString().replace("\\", "\\\\")));
    }

    @Test
    void movesMisplacedSystemMessageToTheFront() throws Exception {
        // 模拟空响应恢复提示把 system 追加到 user/assistant 之后的情形：
        // 序列化时 system 必须全部归位到消息列表开头。
        ObjectNode request = new LLMRequestBuilder().buildRequestBody(
                List.of(
                        Message.system("主系统提示词"),
                        Message.user("你好"),
                        Message.assistant("好的"),
                        Message.system("请确保提供完整且有意义的回复。")),
                List.of(), "test-model", Map.of());

        JsonNode roles = new ObjectMapper().readTree(request.toString()).get("messages");
        assertEquals("system", roles.get(0).get("role").asText());
        assertEquals("system", roles.get(1).get("role").asText());
        assertEquals("user", roles.get(2).get("role").asText());
        assertEquals("assistant", roles.get(3).get("role").asText());
        // 归位后原有相对顺序保持：主系统提示在前，恢复提示在第二位。
        assertEquals("主系统提示词", roles.get(0).get("content").asText());
        assertEquals("请确保提供完整且有意义的回复。", roles.get(1).get("content").asText());
    }

    @Test
    void missingImageAttachmentDegradesToTextInsteadOfFailingTheWholeRequest() throws Exception {
        // 历史消息里的图片可能已被清理（如渲染产物重跑后帧号变化）。
        // 此时必须降级为文字占位，否则整轮请求构建失败，该会话将永久无法继续。
        Path missing = tempDir.resolve("s01").resolve("t001.40.png");

        Message userMessage = Message.user("帮我看看这张图",
                List.of(missing.toString()));

        ObjectNode request = new LLMRequestBuilder().buildRequestBody(
                List.of(userMessage), List.of(), "test-model", Map.of());

        JsonNode content = new ObjectMapper().readTree(request.toString())
                .get("messages").get(0).get("content");
        assertTrue(content.isArray(), "多模态消息的 content 应为数组");
        assertTrue(content.toString().contains("图片附件已失效"),
                "缺失图片应降级为失效说明文本: " + content);
        assertTrue(content.toString().contains("t001.40.png"),
                "说明文本应保留原文件名，便于定位: " + content);
        assertTrue(!content.toString().contains("image_url"),
                "缺失图片不应产出 image_url 节点: " + content);
        assertTrue(content.toString().contains("帮我看看这张图"),
                "原始文本内容必须保留: " + content);
        // 文本与附件说明只合并成一个节点，避免用户输入被重复发送
        assertEquals(1, content.toString().split("帮我看看这张图", -1).length - 1,
                "用户文本在 content 中只能出现一次: " + content);
    }

    @Test
    void documentAttachmentDoesNotDuplicateTheUserText() throws Exception {
        // 回归：文本曾先作为独立节点加入、随后又拼进附件段落再发一次，导致输入重复、token 翻倍。
        Path document = tempDir.resolve("spec.docx");
        Files.writeString(document, "x");

        ObjectNode request = new LLMRequestBuilder().buildRequestBody(
                List.of(Message.user("请分析这份文档", List.of(document.toString()))),
                List.of(), "test-model", Map.of());

        JsonNode content = new ObjectMapper().readTree(request.toString())
                .get("messages").get(0).get("content");
        assertEquals(1, content.toString().split("请分析这份文档", -1).length - 1,
                "用户文本在 content 中只能出现一次: " + content);
        assertEquals("text", content.get(0).get("type").asText(),
                "文字节点应位于数组首位: " + content);
        assertTrue(content.toString().contains("spec.docx"), "附件名仍需保留: " + content);
    }

    @Test
    void availableImageStillSentWhenAnotherImageIsMissing() throws Exception {
        // 同一消息里既有可用图片也有失效图片时，可用图片不能因同伴失效而一起丢掉。
        Path valid = tempDir.resolve("valid.png");
        Files.write(valid, new byte[] {(byte) 0x89, 'P', 'N', 'G'});
        Path missing = tempDir.resolve("gone.png");

        ObjectNode request = new LLMRequestBuilder().buildRequestBody(
                List.of(Message.user("对比两张图",
                        List.of(valid.toString(), missing.toString()))),
                List.of(), "test-model", Map.of());

        JsonNode content = new ObjectMapper().readTree(request.toString())
                .get("messages").get(0).get("content");
        assertTrue(content.toString().contains("image_url"),
                "可用图片应正常作为视觉内容发送: " + content);
        assertTrue(content.toString().contains("data:image/png;base64,"),
                "可用图片应以 data URI 形式嵌入: " + content);
        assertTrue(content.toString().contains("图片附件已失效"),
                "失效图片应单独标注，不影响同伴: " + content);
    }
}
