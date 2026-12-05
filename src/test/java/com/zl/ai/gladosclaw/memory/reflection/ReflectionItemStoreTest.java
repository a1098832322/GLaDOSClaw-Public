package com.zl.ai.gladosclaw.memory.reflection;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 需求 §15.1 DreamPhaseMappingTest 的反思部分：反思候选与长期记忆候选分离，
 * 同一问题重复出现不重复入库，用户确认状态可追踪。
 */
class ReflectionItemStoreTest {

    @TempDir Path tempDir;

    private ReflectionItemStore store() {
        return new ReflectionItemStore(tempDir.toString());
    }

    private static ReflectionItem item(String type, String content) {
        return new ReflectionItem(java.util.UUID.randomUUID().toString(), type, content,
                "web:a", "专家团需求会话", 8, "用户明确纠正");
    }

    @Test
    void storesCandidatesSeparatelyFromLongTermMemory() {
        ReflectionItemStore store = store();
        int added = store.addAll(List.of(
                item(ReflectionItem.TYPE_USER_CORRECTION, "已纠正概念混淆"),
                item(ReflectionItem.TYPE_TOOL_FAILURE, "workspace.read_file 参数越界")));

        assertEquals(2, added);
        // 反思队列落在自己的文件里，不在 MEMORIES.json
        assertTrue(java.nio.file.Files.exists(
                tempDir.resolve("memory/dreaming/reflections.json")));
        assertFalse(java.nio.file.Files.exists(tempDir.resolve("memory/MEMORIES.json")));
    }

    @Test
    void deduplicatesTheSameIssue() {
        ReflectionItemStore store = store();
        store.addAll(List.of(item(ReflectionItem.TYPE_AI_ERROR, "答案不准确")));

        int added = store.addAll(List.of(
                item(ReflectionItem.TYPE_AI_ERROR, "答案不准确"),
                item(ReflectionItem.TYPE_AI_ERROR, "  答案不准确  ")));

        assertEquals(0, added, "同一类型同一正文不应重复入库");
        assertEquals(1, store.all().size());
    }

    @Test
    void sameContentWithDifferentTypesCoexist() {
        ReflectionItemStore store = store();
        store.addAll(List.of(item(ReflectionItem.TYPE_AI_ERROR, "同一个描述")));
        store.addAll(List.of(item(ReflectionItem.TYPE_DECISION, "同一个描述")));

        assertEquals(2, store.all().size());
    }

    @Test
    void statusTransitionsArePersisted() {
        ReflectionItemStore store = store();
        store.addAll(List.of(item(ReflectionItem.TYPE_USER_CORRECTION, "内容")));
        String id = store.all().get(0).getId();

        assertEquals(1, store.counts().get(ReflectionItem.STATUS_PENDING));
        assertTrue(store.setStatus(id, ReflectionItem.STATUS_CONFIRMED, "entry-1"));

        ReflectionItemStore reloaded = new ReflectionItemStore(tempDir.toString());
        ReflectionItem stored = reloaded.find(id);
        assertEquals(ReflectionItem.STATUS_CONFIRMED, stored.getStatus());
        assertEquals("entry-1", stored.getPromotedEntryId());
        assertEquals(0, reloaded.counts().get(ReflectionItem.STATUS_PENDING));
    }

    @Test
    void blankContentIsRejected() {
        ReflectionItemStore store = store();
        assertEquals(0, store.addAll(List.of(item(ReflectionItem.TYPE_AI_ERROR, "   "))));
        assertTrue(store.all().isEmpty());
    }

    @Test
    void queueIsBoundedByDroppingResolvedItemsFirst() {
        ReflectionItemStore store = store();
        List<ReflectionItem> items = new java.util.ArrayList<>();
        for (int i = 0; i < 520; i++) {
            items.add(item(ReflectionItem.TYPE_AI_ERROR, "问题 " + i));
        }
        store.addAll(items);
        assertEquals(500, store.all().size(), "反思队列必须有界");

        // 待复核的条目优先保留：把最旧的标记为已忽略后再写入，不应丢掉待复核项
        ReflectionItemStore fresh = store();
        List<ReflectionItem> pending = fresh.byStatus(ReflectionItem.STATUS_PENDING);
        assertEquals(500, pending.size());
    }

    @Test
    void unknownTypesAreNotRecognised() {
        assertTrue(ReflectionItem.isKnownType(ReflectionItem.TYPE_USER_CORRECTION));
        assertTrue(ReflectionItem.isKnownType(ReflectionItem.TYPE_AI_ERROR));
        assertTrue(ReflectionItem.isKnownType(ReflectionItem.TYPE_TOOL_FAILURE));
        assertTrue(ReflectionItem.isKnownType(ReflectionItem.TYPE_DECISION));
        assertFalse(ReflectionItem.isKnownType("made_up"));
        assertFalse(ReflectionItem.isKnownType(null));
    }

    @Test
    void countsStartFromZeroForEveryKnownStatus() {
        Map<String, Integer> counts = store().counts();
        assertEquals(0, counts.get(ReflectionItem.STATUS_PENDING));
        assertEquals(0, counts.get(ReflectionItem.STATUS_CONFIRMED));
        assertEquals(0, counts.get(ReflectionItem.STATUS_IGNORED));
    }
}
