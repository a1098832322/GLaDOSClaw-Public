package com.zl.ai.gladosclaw.memory;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

class DreamDiaryStoreTest {
    @TempDir Path tempDir;

    @Test
    void appendsHumanReadableEntriesAtomically() throws Exception {
        DreamDiaryStore store = new DreamDiaryStore(tempDir.toString());
        store.append("Deep Sleep", "- Outcome: completed");
        store.append("Deep Sleep (degraded)", "- Outcome: degraded");

        String content = Files.readString(tempDir.resolve("DREAMS.md"));
        assertTrue(content.startsWith("# Dream Diary"));
        assertTrue(content.contains("Outcome: completed"));
        assertTrue(content.contains("Outcome: degraded"));
    }

    @Test
    void scopedDiarySectionIsRejectedBeforeCreatingBackup() throws Exception {
        DreamDiaryStore store = new DreamDiaryStore(tempDir.toString());
        // 旧文件含按用户隔离的日记分区，且缺 run-log 标记：整体迁移必须被拒。
        String legacy = "# Dream Diary\n\n旧内容\n\n"
                + "<!-- diary:alice:2026-10-11:start -->\nalice 的日记\n"
                + "<!-- diary:2026-10-11:end -->\n";
        assertThrows(IllegalStateException.class, () -> store.migrateIfLegacy(legacy));

        // run-log 迁移：被拒的提交不得先落 .bak 备份文件（旧实现会先备份再抛错，
        // 反复提交会反复产生无意义备份）。
        try (var stream = Files.list(tempDir)) {
            boolean hasBackup = stream.anyMatch(p -> p.getFileName().toString().startsWith("DREAMS.md.bak-"));
            assertFalse(hasBackup, "被拒绝的迁移不得产生备份文件");
        }
    }
}
