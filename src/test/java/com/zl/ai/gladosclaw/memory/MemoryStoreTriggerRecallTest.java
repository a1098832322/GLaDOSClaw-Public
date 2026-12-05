package com.zl.ai.gladosclaw.memory;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** FR-DR-R03：trigger 预过滤注入——仅精选层、阈值 0.72、上限 3 条。 */
class MemoryStoreTriggerRecallTest {

    @TempDir Path tempDir;

    @Test
    void triggerPrefilterInjectsOnlyPromotedEntries() {
        MemoryStore store = new MemoryStore(tempDir.toString());
        MemoryEntry promoted = new MemoryEntry("Keep the gateway on loopback.", 0.9,
                List.of("gateway", "network"), "user_explicit", MemoryOrigin.OWNER, MemorySessionKind.INTERACTIVE);
        promoted.setPromoted(true);
        MemoryEntry unpromoted = new MemoryEntry("Unpromoted gateway note.", 0.9,
                List.of("gateway"), "session_summary", MemoryOrigin.AGENT, MemorySessionKind.INTERACTIVE);
        store.appendEntries(List.of(promoted, unpromoted));

        String context = store.getMemoryContext("帮我检查 gateway 的 network 安全配置", 2048, "web", "web:test");

        // 精选层命中注入
        assertTrue(context.contains("Keep the gateway on loopback."), context);
        assertTrue(context.contains("Hidden Context (trigger recall)"));
        // trigger 通道只注入精选层：Hidden Context 区段内不出现非晋升条目
        int hiddenStart = context.indexOf("## Hidden Context");
        String hiddenSection = hiddenStart >= 0 ? context.substring(hiddenStart) : "";
        assertTrue(hiddenSection.contains("Keep the gateway on loopback."), hiddenSection);
        assertFalse(hiddenSection.contains("Unpromoted gateway note."), hiddenSection);
        // 等待异步落盘完成，避免 @TempDir 清理与后台写入竞争
        try {
            Thread.sleep(200);
        } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
        }
    }

    @Test
    void unrelatedMessageProducesNoTriggerInjection() {
        MemoryStore store = new MemoryStore(tempDir.toString());
        MemoryEntry promoted = new MemoryEntry("Keep the gateway on loopback.", 0.9,
                List.of("gateway", "network"), "user_explicit", MemoryOrigin.OWNER, MemorySessionKind.INTERACTIVE);
        promoted.setPromoted(true);
        store.appendEntries(List.of(promoted));

        String context = store.getMemoryContext("今天天气怎么样", 2048, "web", "web:test");
        assertFalse(context.contains("Hidden Context (trigger recall)"), context);
        // 等待异步落盘完成，避免 @TempDir 清理与后台写入竞争
        try {
            Thread.sleep(200);
        } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
        }
    }

    @Test
    void recallLoopIsBlockedStructurally() {
        MemoryStore store = new MemoryStore(tempDir.toString());
        MemoryEntry echoed = new MemoryEntry("echoed memory content", 0.9, List.of("tag"),
                "session_summary", MemoryOrigin.AGENT, MemorySessionKind.INTERACTIVE);
        echoed.setRecallDerived(true); // 从已召回内容派生的候选
        store.appendEntries(List.of(echoed));

        // 即使分数再高，recallDerived 候选也不得晋升
        assertFalse(store.evaluatePromotion(echoed).accepted());
    }
}
