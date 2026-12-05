package com.zl.ai.gladosclaw.memory;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** FR-DR-R07：摄入排除、精确 forget 删除与摄入前脱敏。 */
class MemoryAdmissionPolicyTest {

    @TempDir Path tempDir;

    @Test
    void excludedSessionProducesNoCandidatesAndRemovalIsExact() {
        MemoryStore store = new MemoryStore(tempDir.toString());
        MemoryEntry fromSession = new MemoryEntry("secret plan", 0.6,
                List.of("session", "session_key:web:abc"), "session_summary",
                MemoryOrigin.AGENT, MemorySessionKind.INTERACTIVE);
        MemoryEntry other = new MemoryEntry("unrelated", 0.6,
                List.of("session", "session_key:web:other"), "session_summary",
                MemoryOrigin.AGENT, MemorySessionKind.INTERACTIVE);
        store.appendEntries(List.of(fromSession, other));
        assertEquals(2, store.getEntries().size());

        // --dry-run 语义：只统计不删除
        assertEquals(1, MemoryAdmissionPolicy.derivedEntries("web:abc", store.getEntries()).size());

        store.getAdmissionPolicy().exclude("web:abc", "forgotten");
        List<MemoryEntry> removed = store.removeEntriesBySession("web:abc");
        assertEquals(1, removed.size());
        assertEquals(1, store.getEntries().size());
        assertEquals("unrelated", store.getEntries().get(0).getContent());

        // 排除后新摄入被跳过
        store.addEntry("new candidate after forget", 0.6,
                List.of("session", "session_key:web:abc"), "session_summary",
                MemoryOrigin.AGENT, MemorySessionKind.INTERACTIVE);
        assertEquals(1, store.getEntries().size(), "被排除会话不得再产生候选");
    }

    @Test
    void exclusionSurvivesStoreReload() {
        MemoryStore first = new MemoryStore(tempDir.toString());
        first.getAdmissionPolicy().exclude("web:gone", "forgotten");

        MemoryStore reloaded = new MemoryStore(tempDir.toString());
        assertTrue(reloaded.getAdmissionPolicy().isExcluded("web:gone"));
    }

    @Test
    void ingestionRedactsObviousCredentials() {
        MemoryStore store = new MemoryStore(tempDir.toString());
        store.addEntry("配置 api_key=abcd1234secret 用于调用", 0.6,
                List.of("config"), "session_summary",
                MemoryOrigin.AGENT, MemorySessionKind.INTERACTIVE);
        String content = store.getEntries().get(0).getContent();
        assertFalse(content.contains("abcd1234secret"), content);
        assertTrue(content.contains("api_key=***"), content);
    }

    @Test
    void redactionHandlesBearerTokensAndLongHex() {
        String redacted = MemoryAdmissionPolicy.redact(
                "Authorization: Bearer eyJhbGciOiJIUzI1NiJ9.payload.signature 与密钥 "
                        + "0123456789abcdef0123456789abcdef");
        assertFalse(redacted.contains("eyJhbGciOiJIUzI1NiJ9"));
        assertFalse(redacted.contains("0123456789abcdef0123456789abcdef"));
    }

    @Test
    void restoreReenablesIngestion() {
        MemoryStore store = new MemoryStore(tempDir.toString());
        MemoryAdmissionPolicy policy = store.getAdmissionPolicy();
        policy.exclude("web:x", "forgotten");
        assertTrue(policy.isExcluded("web:x"));
        assertTrue(policy.restore("web:x"));
        assertFalse(policy.isExcluded("web:x"));
    }
}
