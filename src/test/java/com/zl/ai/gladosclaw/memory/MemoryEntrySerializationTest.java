package com.zl.ai.gladosclaw.memory;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 记忆持久化回归：派生字段不得进入 JSON，未知字段不得导致既有记忆读取失败。
 * （修复前 getUniqueQueryCount 被序列化，反序列化直接失败并清空 MEMORIES.json。）
 */
class MemoryEntrySerializationTest {

    @TempDir Path tempDir;

    @Test
    void derivedGetterIsNotSerialized() throws Exception {
        MemoryStore store = new MemoryStore(tempDir.toString());
        store.addEntry("keep gateway on loopback", 0.8, List.of("gateway"),
                "user_explicit", MemoryOrigin.OWNER, MemorySessionKind.INTERACTIVE);

        Path memories = tempDir.resolve("memory/MEMORIES.json");
        String json = Files.readString(memories);
        assertFalse(json.contains("uniqueQueryCount"),
                "派生值不应写入 JSON，否则反序列化会失败: " + json);
    }

    @Test
    void unknownFieldsInExistingFileDoNotWipeMemories() throws Exception {
        // 模拟旧版本写出的文件：含只有 getter 的派生字段
        Path memoryDir = tempDir.resolve("memory");
        Files.createDirectories(memoryDir);
        Files.writeString(memoryDir.resolve("MEMORIES.json"), """
                [{
                  "id": "m-1",
                  "content": "existing memory",
                  "importance": 0.7,
                  "tags": ["a"],
                  "source": "session_summary",
                  "origin": "AGENT",
                  "sessionKind": "INTERACTIVE",
                  "recallCount": 2,
                  "uniqueQueryCount": 2,
                  "recallQueryKeys": ["q1", "q2"]
                }]
                """);

        MemoryStore store = new MemoryStore(tempDir.toString());
        assertEquals(1, store.getEntries().size(), "未知字段不得导致既有记忆被丢弃");
        MemoryEntry entry = store.getEntries().get(0);
        assertEquals("existing memory", entry.getContent());
        assertEquals(2, entry.getUniqueQueryCount());
        assertEquals(2, entry.getRecallCount());
    }

    @Test
    void recallSignalsSurviveRoundTrip() {
        MemoryStore store = new MemoryStore(tempDir.toString());
        MemoryEntry entry = new MemoryEntry("round trip", 0.6, List.of("t"), "session_summary",
                MemoryOrigin.AGENT, MemorySessionKind.INTERACTIVE);
        entry.recordRecall("q1", 5);
        entry.recordRecall("q2", 3);
        store.appendEntries(List.of(entry));

        MemoryStore reloaded = new MemoryStore(tempDir.toString());
        MemoryEntry loaded = reloaded.getEntries().get(0);
        assertTrue(loaded.isRecalled());
        assertEquals(2, loaded.getRecallCount());
        assertEquals(2, loaded.getUniqueQueryCount());
    }
}
