package com.zl.ai.gladosclaw.memory;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 验收 §3 P0：DREAMS.md 是工作空间共享文件，但日记分区按用户隔离。
 *
 * <p>覆盖：分区按 actor 标记、读取只返回本人分区、工作空间编辑器视图不泄露他人
 * 日记、保存时他人分区不被覆盖也不被暴露、旧式共享分区只对非隔离模式可见。</p>
 */
class DreamDiarySectionIsolationTest {

    @TempDir
    Path workspace;

    private DreamDiaryStore store() {
        return new DreamDiaryStore(workspace.toString());
    }

    @Test
    void diarySectionsAreMarkedPerActor() {
        DreamDiaryStore diary = store();
        diary.writeDiarySection("alice", "2026-09-25", "### 今天聊了什么\n- alice 的内容");
        diary.writeDiarySection("bob", "2026-09-25", "### 今天聊了什么\n- bob 的内容");

        String raw = diary.read();
        assertTrue(raw.contains("<!-- diary:alice:2026-09-25:start -->"), raw);
        assertTrue(raw.contains("<!-- diary:bob:2026-09-25:start -->"), raw);
        assertEquals("### 今天聊了什么\n- alice 的内容", diary.readDiarySection("alice", "2026-09-25"));
        assertEquals("### 今天聊了什么\n- bob 的内容", diary.readDiarySection("bob", "2026-09-25"));
        assertEquals(List.of("2026-09-25"), diary.diaryDates("alice"));
        assertEquals(List.of("2026-09-25"), diary.diaryDates("bob"));
    }

    @Test
    void oneUsersWriteDoesNotOverwriteAnothersSection() {
        DreamDiaryStore diary = store();
        diary.writeDiarySection("alice", "2026-09-25", "第一版 alice");
        diary.writeDiarySection("bob", "2026-09-25", "bob 的内容");
        // 同一天重复写入：按 actor + 日期替换，不追加
        diary.writeDiarySection("alice", "2026-09-25", "第二版 alice");

        assertEquals("第二版 alice", diary.readDiarySection("alice", "2026-09-25"));
        assertEquals("bob 的内容", diary.readDiarySection("bob", "2026-09-25"));
        String raw = diary.read();
        assertEquals(1, raw.split("<!-- diary:alice:2026-09-25:start -->", -1).length - 1,
                "同一天不得重复追加分区");
        assertFalse(raw.contains("第一版 alice"), "旧版本必须被替换而不是并存");
    }

    @Test
    void readForHidesOtherUsersDiarySectionsButKeepsSharedContent() {
        DreamDiaryStore diary = store();
        diary.append("Deep Sleep", "- 共享运行流水");
        diary.writeDiarySection("alice", "2026-09-25", "alice 的私密日记");
        diary.writeDiarySection("bob", "2026-09-25", "bob 的私密日记");

        String aliceView = diary.readFor("alice");

        assertTrue(aliceView.contains("alice 的私密日记"));
        assertFalse(aliceView.contains("bob 的私密日记"), "他人日记分区不得出现在读取视图里：" + aliceView);
        assertFalse(aliceView.contains("diary:bob:"), "他人分区的标记也必须一起剔除");
        assertTrue(aliceView.contains("共享运行流水"), "运行流水等共享内容仍然可见");
        assertTrue(aliceView.contains(DreamDiaryStore.RUN_LOG_START));
        assertTrue(aliceView.contains(DreamDiaryStore.MANUAL_NOTES_START));
    }

    @Test
    void legacySharedSectionIsOnlyVisibleInNonIsolatedMode() {
        DreamDiaryStore diary = store();
        // 旧式共享分区（没有 actor 段）
        diary.writeDiarySection(null, "2026-09-24", "历史共享日记");

        assertEquals("历史共享日记", diary.readDiarySection(null, "2026-09-24"));
        assertEquals(List.of("2026-09-24"), diary.diaryDates(null));
        assertFalse(diary.readFor("alice").contains("历史共享日记"),
                "隔离模式下旧式共享分区不得暴露给任何用户");
        assertTrue(diary.readFor(null).contains("历史共享日记"), "非隔离模式保持原样可见");
    }

    @Test
    void legacySharedSectionsCanBeListedAndClaimedByExplicitUserAction() {
        DreamDiaryStore diary = store();
        diary.append("Deep Sleep", "- 共享运行流水");
        // 旧式共享分区（没有 actor 段）
        diary.writeDiarySection(null, "2026-09-24", "历史共享日记");

        // 隔离模式下旧分区不对任何用户可见，但可以被列出（验收 §1 P1）
        assertFalse(diary.readFor("alice").contains("历史共享日记"),
                "隔离模式下旧式共享分区不得暴露给任何用户");
        assertEquals(List.of("2026-09-24"), List.copyOf(diary.legacyDiarySections().keySet()));
        assertTrue(diary.legacyDiarySections().get("2026-09-24").contains("历史共享日记"));

        // 用户显式认领：原位置替换为带 actor 的分区，不追加第二份
        assertTrue(diary.claimLegacySection("alice", "2026-09-24"));
        assertFalse(diary.legacyDiarySections().containsKey("2026-09-24"),
                "认领后不再有未归属分区");
        assertTrue(diary.readFor("alice").contains("历史共享日记"));
        assertFalse(diary.readFor("bob").contains("历史共享日记"),
                "认领后的历史日记只对认领者可见");
        String raw = diary.read();
        assertEquals(0, raw.split("<!-- diary:2026-09-24:start -->", -1).length - 1,
                "认领后不得再留下未归属的旧式分区：" + raw);
        assertEquals(1, raw.split("<!-- diary:alice:2026-09-24:start -->", -1).length - 1,
                "认领是按日期替换，不得出现第二份分区：" + raw);
        assertTrue(raw.contains("共享运行流水"), "运行流水不受影响");

        // 已认领的日期再次认领：没有未归属分区可认领
        assertFalse(diary.claimLegacySection("alice", "2026-09-24"));
        assertTrue(diary.readFor(null).contains("历史共享日记"),
                "认领后该内容对非隔离视图仍然可见（它现在是 alice 的分区）");
    }

    @Test
    void claimingLegacySectionBacksUpBeforeMigration() throws Exception {
        DreamDiaryStore diary = store();
        diary.writeDiarySection(null, "2026-09-24", "历史共享日记");
        diary.claimLegacySection("bob", "2026-09-24");

        try (var files = Files.list(workspace)) {
            assertTrue(files.anyMatch(path -> path.getFileName().toString()
                            .startsWith("DREAMS.md.bak-")),
                    "认领前必须留下备份，迁移失败也不丢历史日记");
        } catch (Exception e) {
            fail("遍历工作空间失败：" + e.getMessage());
        }
    }

    @Test
    void claimingIsRefusedWhenTheUserAlreadyHasThatDate() {
        DreamDiaryStore diary = store();
        diary.writeDiarySection(null, "2026-09-24", "历史共享日记");
        diary.writeDiarySection("alice", "2026-09-24", "alice 已有的日记");

        assertThrows(IllegalStateException.class,
                () -> diary.claimLegacySection("alice", "2026-09-24"),
                "同日期已有自己的分区时必须拒绝，避免出现两份同名分区");
        assertTrue(diary.readFor("alice").contains("alice 已有的日记"));
    }

    @Test
    void mergeForeignSectionsKeepsOtherUsersDiaryOnSave() {        DreamDiaryStore diary = store();
        diary.append("Deep Sleep", "- 共享运行流水");
        diary.writeDiarySection("bob", "2026-09-25", "bob 的私密日记");

        // alice 读到的是过滤视图，然后原样保存（模拟工作空间编辑器）
        String aliceView = diary.readFor("alice");
        assertFalse(aliceView.contains("bob 的私密日记"));

        String merged = diary.mergeForeignSections(aliceView, "alice");
        diary.write(merged);

        String raw = diary.read();
        assertTrue(raw.contains("bob 的私密日记"), "保存他人的过滤视图不得删掉他人日记：" + raw);
        assertTrue(raw.contains("共享运行流水"));
        // 合并结果仍然只对 bob 自己可见
        assertFalse(diary.readFor("alice").contains("bob 的私密日记"));
    }

    @Test
    void mergeForeignSectionsIsIdempotent() {
        DreamDiaryStore diary = store();
        diary.append("Deep Sleep", "- 共享运行流水");
        diary.writeDiarySection("bob", "2026-09-25", "bob 的私密日记");

        String once = diary.mergeForeignSections(diary.readFor("alice"), "alice");
        diary.write(once);
        String twice = diary.mergeForeignSections(diary.readFor("alice"), "alice");
        diary.write(twice);

        String raw = diary.read();
        assertEquals(1, raw.split("<!-- diary:bob:2026-09-25:start -->", -1).length - 1,
                "重复保存不得把他人分区复制成多份：" + raw);
    }

    @Test
    void nonIsolatedModeIsUnchanged() {
        DreamDiaryStore diary = store();
        diary.writeDiarySection("2026-09-25", "旧式共享日记");
        assertEquals(diary.read(), diary.readFor(null),
                "非隔离模式（actor 为 null）不做任何过滤");
        assertTrue(diary.readFor(null).contains("旧式共享日记"));
    }

    @Test
    void unusableActorGetsNothingInsteadOfEverything() {
        DreamDiaryStore diary = store();
        diary.writeDiarySection("alice", "2026-09-25", "alice 的日记");
        diary.writeDiarySection("2026-09-25", "旧式共享日记");

        assertTrue(diary.readFor("").isBlank(), "空 actor 必须 fail closed，不得看到全部内容");
        assertTrue(diary.readFor("../..").isBlank(), "穿越写法必须 fail closed");
        assertTrue(diary.readDiarySection("", "2026-09-25").isEmpty());
    }

    @Test
    void actorCannotInjectMarkersThroughTheScopeName() {
        DreamDiaryStore diary = store();
        // 注入写法里的冒号与尖括号都会被白名单化，产生的标记不可能指向另一个用户
        diary.writeDiarySection("alice\n<!-- diary:bob:2026-09-25:start -->",
                "2026-09-25", "内容");

        String raw = diary.read();
        assertFalse(raw.contains("<!-- diary:bob:2026-09-25:start -->"),
                "scope 必须被白名单化，不得把注入内容当标记写进文件：" + raw);
        assertTrue(raw.contains("2026-09-25:start -->"), "仍应写入一个合法的分区标记：" + raw);
        assertFalse(diary.readDiarySection("bob", "2026-09-25").contains("内容"),
                "白名单化后的分区不得被 bob 当成自己的日记读到");
    }

    @Test
    void legacyFileIsMigratedOnceAndKeepsManualNotes() throws Exception {
        Path file = workspace.resolve("DREAMS.md");
        Files.writeString(file, "# Dream Diary\n\n- 旧的手写内容\n");

        DreamDiaryStore diary = store();
        diary.writeDiarySection("alice", "2026-09-25", "alice 的内容");

        String raw = Files.readString(file);
        assertTrue(raw.contains("旧的手写内容"), "迁移必须保留旧内容：" + raw);
        assertTrue(raw.contains(DreamDiaryStore.MANUAL_NOTES_START));
        assertTrue(raw.contains("alice 的内容"));
        assertTrue(Files.list(workspace).anyMatch(path -> path.getFileName().toString()
                .startsWith("DREAMS.md.bak-")), "迁移前必须留下备份");
    }
}
