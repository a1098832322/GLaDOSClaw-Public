package com.zl.ai.gladosclaw.memory;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 对话日记边界修复（需求 §4.5）。
 *
 * <p>覆盖：备份名毫秒/UUID 唯一（同秒多次认领不互相覆盖）、无标题旧分区不误删前一个
 * 分区的标题（标题边界）。</p>
 */
@DisplayName("对话日记边界修复")
class DreamDiaryBoundaryTest {

    @TempDir
    Path tempDir;

    private Path diaryFile() {
        return tempDir.resolve("DREAMS.md");
    }

    private DreamDiaryStore store() {
        return new DreamDiaryStore(tempDir.toString());
    }

    private String read() throws Exception {
        return Files.readString(diaryFile());
    }

    private static String legacyBody(String date, String body) {
        return "<!-- diary:" + date + ":start -->\n" + body + "\n<!-- diary:" + date + ":end -->\n";
    }

    @Test
    @DisplayName("同一秒两次认领生成两个不冲突的备份")
    void backupNamesDoNotCollideWithinTheSameSecond() throws Exception {
        Files.writeString(diaryFile(),
                "# Dream Diary\n\n"
                        + "## Dreaming Run Log\n" + DreamDiaryStore.RUN_LOG_START + "\n"
                        + "- 旧记录\n" + DreamDiaryStore.RUN_LOG_END + "\n\n"
                        + "## 用户手动备注\n" + DreamDiaryStore.MANUAL_NOTES_START + "\n\n"
                        + DreamDiaryStore.MANUAL_NOTES_END + "\n\n"
                        + legacyBody("2026-09-24", "- 24 的日记")
                        + legacyBody("2026-09-25", "- 25 的日记"));

        DreamDiaryStore diary = store();
        assertTrue(diary.claimLegacySection("alice", "2026-09-24"));
        assertTrue(diary.claimLegacySection("alice", "2026-09-25"));

        try (var files = Files.list(tempDir)) {
            List<Path> backups = files
                    .filter(path -> path.getFileName().toString().startsWith("DREAMS.md.bak-"))
                    .sorted()
                    .toList();
            assertEquals(2, backups.size(),
                    "两次认领必须生成两个独立备份，第二个不得覆盖第一个：" + backups);
        }
    }

    @Test
    @DisplayName("无标题旧分区认领时不得误删前一个分区的标题")
    void claimingHeadinglessLegacySectionKeepsPreviousHeading() throws Exception {
        // 旧式共享分区没有自己的标题，紧跟在“用户手动备注”分区之后。
        Files.writeString(diaryFile(),
                "# Dream Diary\n\n"
                        + "## Dreaming Run Log\n" + DreamDiaryStore.RUN_LOG_START + "\n"
                        + "- 旧记录\n" + DreamDiaryStore.RUN_LOG_END + "\n\n"
                        + "## 用户手动备注\n" + DreamDiaryStore.MANUAL_NOTES_START + "\n"
                        + "- 我手写的备注\n" + DreamDiaryStore.MANUAL_NOTES_END + "\n\n"
                        + "<!-- diary:2026-09-25:start -->\n- 旧日记正文\n<!-- diary:2026-09-25:end -->\n");

        DreamDiaryStore diary = store();
        assertTrue(diary.claimLegacySection("alice", "2026-09-25"));

        String content = read();
        assertTrue(content.contains("## 用户手动备注"),
                "无标题旧分区认领不得误删前一个分区的标题：" + content);
        assertTrue(content.contains("- 我手写的备注"), "手动备注内容必须保留");
        assertTrue(content.contains("<!-- diary:alice:2026-09-25:start -->"),
                "认领后应写入带 actor 的分区：" + content);
        assertEquals("- 旧日记正文", diary.readDiarySection("alice", "2026-09-25"));
    }
}
