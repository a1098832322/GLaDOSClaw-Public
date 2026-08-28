package com.zl.ai.gladosclaw.providers;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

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
        assertTrue(requestJson.contains(document.toString()));
    }
}
