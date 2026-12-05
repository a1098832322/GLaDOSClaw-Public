package com.zl.ai.gladosclaw.memory;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 需求 §10.5 / §15.1 DreamDiaryMergeTest：同日更新不重复追加、自动区与手动备注区互不覆盖、
 * 旧格式 {@code DREAMS.md} 可读取并安全迁移。
 */
class DreamDiarySectionTest {

    @TempDir Path tempDir;

    private DreamDiaryStore store() {
        return new DreamDiaryStore(tempDir.toString());
    }

    private String read() throws Exception {
        return Files.readString(tempDir.resolve("DREAMS.md"));
    }

    @Test
    void firstWriteCreatesSectionedFile() throws Exception {
        store().append("Deep Sleep", "- Outcome: completed");

        String content = read();
        assertTrue(content.startsWith("# Dream Diary"));
        assertTrue(content.contains(DreamDiaryStore.RUN_LOG_START));
        assertTrue(content.contains(DreamDiaryStore.RUN_LOG_END));
        assertTrue(content.contains(DreamDiaryStore.MANUAL_NOTES_START));
        assertTrue(content.contains("Outcome: completed"));
    }

    @Test
    void runLogEntriesAccumulateInsideTheirSection() {
        DreamDiaryStore store = store();
        store.append("Light Sleep", "- deduped 2");
        store.append("Deep Sleep", "- outcome: completed");

        String runLog = store.readRunLog();
        assertTrue(runLog.contains("deduped 2"));
        assertTrue(runLog.contains("outcome: completed"));
        // 追加不会重复写分区标记
        assertEquals(1, countOccurrences(store.read(), DreamDiaryStore.RUN_LOG_START));
    }

    @Test
    void automaticWritesNeverTouchManualNotes() throws Exception {
        DreamDiaryStore store = store();
        store.append("Deep Sleep", "- 第一次整理");

        // 用户在工作空间编辑器里往备注区写内容
        String withNotes = read().replace(DreamDiaryStore.MANUAL_NOTES_END,
                "这段是用户自己写的备注。\n" + DreamDiaryStore.MANUAL_NOTES_END);
        Files.writeString(tempDir.resolve("DREAMS.md"), withNotes);

        store.append("Deep Sleep", "- 第二次整理");
        store.writeDiarySection("2026-09-25", "### 今天聊了什么\n- 网关绑定");

        String content = read();
        assertTrue(content.contains("这段是用户自己写的备注。"), "自动整理不得覆盖用户备注");
        assertTrue(content.contains("第二次整理"));
        assertEquals("这段是用户自己写的备注。", store.readManualNotes());
    }

    @Test
    void diarySectionIsReplacedNotAppended() throws Exception {
        DreamDiaryStore store = store();
        store.writeDiarySection("2026-09-25", "### 今天聊了什么\n- 第一次总结");
        store.writeDiarySection("2026-09-25", "### 今天聊了什么\n- 第二次总结");

        String content = read();
        assertFalse(content.contains("第一次总结"), "同日更新必须替换而不是追加");
        assertTrue(content.contains("第二次总结"));
        assertEquals(1, countOccurrences(content, "<!-- diary:2026-09-25:start -->"));
        assertEquals(List.of("2026-09-25"), store.diaryDates());
    }

    @Test
    void diarySectionSitsAboveTheRunLog() {
        DreamDiaryStore store = store();
        store.append("Deep Sleep", "- run log entry");
        store.writeDiarySection("2026-09-25", "- diary body");

        String content = store.read();
        assertTrue(content.indexOf("## 2026-09-25 对话日记")
                        < content.indexOf("## Dreaming Run Log"),
                "日记应排在运行流水之前，用户先看到今天的总结");
    }

    @Test
    void multipleDiariesCoexist() {
        DreamDiaryStore store = store();
        store.writeDiarySection("2026-09-24", "- 前一天");
        store.writeDiarySection("2026-09-25", "- 今天");

        assertEquals(List.of("2026-09-24", "2026-09-25"), store.diaryDates());
        assertEquals("- 前一天", store.readDiarySection("2026-09-24"));
        assertEquals("- 今天", store.readDiarySection("2026-09-25"));
        assertEquals("", store.readDiarySection("2026-09-26"));
    }

    @Test
    void legacyFileIsBackedUpAndMigratedIntoTheRunLogSection() throws Exception {
        Path file = tempDir.resolve("DREAMS.md");
        Files.writeString(file, "# Dream Diary\n\n## Light Sleep - 2026-01-01T03:00:00Z\n\n- 旧记录\n");

        DreamDiaryStore store = store();
        store.append("Deep Sleep", "- 新记录");

        String content = read();
        assertTrue(content.contains(DreamDiaryStore.RUN_LOG_START));
        assertTrue(content.contains("旧记录"), "旧内容必须保留在运行流水区里");
        assertTrue(content.contains("新记录"));

        // 迁移前先备份，可回滚
        try (var stream = Files.list(tempDir)) {
            List<Path> backups = stream
                    .filter(path -> path.getFileName().toString().startsWith("DREAMS.md.bak-"))
                    .toList();
            assertEquals(1, backups.size(), "迁移前必须生成备份");
            assertTrue(Files.readString(backups.get(0)).contains("旧记录"));
        }
    }

    @Test
    void legacyReadStillWorksBeforeAnyWrite() throws Exception {
        Files.writeString(tempDir.resolve("DREAMS.md"), "# Dream Diary\n\n## Light Sleep - 2026-01-01T03:00:00Z\n");

        DreamDiaryStore store = store();
        // 只读不迁移：读取路径不能有副作用
        assertTrue(store.read().contains("Light Sleep"));
        assertTrue(store.readRunLog().isEmpty(), "旧格式没有分区标记，运行流水区为空");
    }

    @Test
    void rejectsNonIsoDates() {
        DreamDiaryStore store = store();
        assertThrows(IllegalArgumentException.class, () -> store.writeDiarySection("../../etc/passwd", "x"));
        assertThrows(IllegalArgumentException.class, () -> store.writeDiarySection(null, "x"));
        assertEquals("", store.readDiarySection("not-a-date"));
    }

    private static int countOccurrences(String content, String needle) {
        int count = 0;
        int index = content.indexOf(needle);
        while (index >= 0) {
            count++;
            index = content.indexOf(needle, index + needle.length());
        }
        return count;
    }
}
