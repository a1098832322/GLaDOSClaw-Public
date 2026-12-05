package com.zl.ai.gladosclaw.security;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class ApprovalCardSanitizerTest {
    @Test
    void diffIsBoundedHasHashAndRedactsSecrets() {
        ApprovalCardSanitizer.DiffSummary summary = ApprovalCardSanitizer.diff(
                "config.env", "API_KEY=old\nkeep\n", "API_KEY=new\nchanged\n");

        assertTrue(summary.inline());
        assertEquals(1, summary.fileCount());
        assertEquals(2, summary.addedLines());
        assertEquals(2, summary.removedLines());
        assertEquals(64, summary.sha256().length());
        assertFalse(summary.fullDiff().contains("new"));
        assertTrue(summary.fullDiff().contains("[REDACTED]"));
    }

    @Test
    void largeDiffShowsHeadAndTailButRetainsHash() {
        StringBuilder value = new StringBuilder();
        for (int i = 0; i < 1_200; i++) value.append("line-").append(i).append('\n');
        ApprovalCardSanitizer.DiffSummary summary = ApprovalCardSanitizer.diff("large.txt", "", value.toString());

        assertFalse(summary.inline());
        assertTrue(summary.inlineDiff().contains("first/last 200"));
        assertEquals(64, summary.sha256().length());
        assertEquals(1, summary.fileCount());
    }

    @Test
    void justificationUsesConservativeFallbackForCodeOrMissingText() {
        OperationDescriptor operation = OperationDescriptor.builder(
                        "edit_file", OperationDescriptor.OperationKind.FILE_EDIT)
                .path("/workspace/settings.json").read(true).write(true)
                .risk(OperationDescriptor.Risk.NORMAL).build();

        String fallback = ApprovalCardSanitizer.justification(
                "```json {\\\"token\\\":\\\"secret\\\"} ```",
                "OPERATION", operation, "write settings.json");
        assertTrue(fallback.startsWith("修改项目资源"));
        assertFalse(fallback.contains("secret"));
        assertEquals(fallback, ApprovalCardSanitizer.justification(
                "", "OPERATION", operation, "write settings.json"));
    }

    @Test
    void justificationStripsControlAndBidiCharactersAndBoundsLength() {
        OperationDescriptor operation = OperationDescriptor.builder(
                        "exec", OperationDescriptor.OperationKind.PROCESS_EXECUTION)
                .risk(OperationDescriptor.Risk.SAFE).build();
        String value = "需要运行测试\u202E\u0007" + "x".repeat(300);
        String safe = ApprovalCardSanitizer.justification(value, "OPERATION", operation, "mvn test");
        assertTrue(safe.length() <= ApprovalCardSanitizer.JUSTIFICATION_LIMIT);
        assertFalse(safe.contains("\u202E"));
        assertFalse(safe.contains("\u0007"));
    }
}
