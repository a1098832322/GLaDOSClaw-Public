package com.zl.ai.gladosclaw.memory;

import com.zl.ai.gladosclaw.config.DreamingConfig;
import com.zl.ai.gladosclaw.memory.reflection.ReflectionItem;
import com.zl.ai.gladosclaw.memory.reflection.ReflectionItemStore;
import com.zl.ai.gladosclaw.providers.LLMProvider;
import com.zl.ai.gladosclaw.providers.LLMResponse;
import com.zl.ai.gladosclaw.providers.Message;
import com.zl.ai.gladosclaw.providers.ToolDefinition;
import com.zl.ai.gladosclaw.session.SessionManager;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 需求 §15.1 DreamPhaseMappingTest / §16 阶段六：浅睡产出短期候选、快速眼动期产出反思候选，
 * 深睡才进入长期记忆整理，日记与反思都不会自己变成长期记忆。
 */
class DreamPhaseAlignmentTest {

    @TempDir Path tempDir;

    /** 按提示词内容分别回答浅睡与快速眼动期的两个问题。 */
    private static final class PhaseAwareProvider implements LLMProvider {
        @Override
        public LLMResponse chat(List<Message> messages, List<ToolDefinition> tools,
                                String model, Map<String, Object> options) {
            String prompt = messages.isEmpty() ? "" : String.valueOf(messages.get(0).getContent());
            if (prompt.contains("浅睡")) {
                return new LLMResponse(
                        "MEM|PREFERENCE|0.8|preference|web:default|1|需求文档先看重点，再生成全文");
            }
            if (prompt.contains("快速眼动期")) {
                return new LLMResponse("REFLECTION|user_correction|web:default|1|已纠正概念混淆");
            }
            return new LLMResponse("NONE");
        }

        @Override
        public LLMResponse chatStream(List<Message> messages, List<ToolDefinition> tools, String model,
                                      Map<String, Object> options, StreamCallback callback) {
            return chat(messages, tools, model, options);
        }

        @Override
        public String getDefaultModel() {
            return "test-model";
        }

        @Override
        public String getName() {
            return "phase-aware";
        }
    }

    private MemoryEvolver evolver(MemoryStore store, SessionManager sessions, DreamingConfig config) {
        return new MemoryEvolver(store, new PhaseAwareProvider(), "test-model", "",
                config.getPhases().getDeep(), config, sessions);
    }

    private SessionManager sessionsWithWebChat() {
        SessionManager sessions = new SessionManager(tempDir.resolve("sessions").toString());
        sessions.addFullMessage("web:default", Message.user("需求文档先看重点，再生成全文"));
        sessions.addFullMessage("web:default", Message.assistant("好的。"));
        return sessions;
    }

    @Test
    void lightSleepWritesShortTermCandidatesButNotLongTermMemory() throws Exception {
        MemoryStore store = new MemoryStore(tempDir.toString());
        MemoryEvolver evolver = evolver(store, sessionsWithWebChat(), new DreamingConfig());
        String indexBefore = store.readIndex();

        evolver.phaseLight();

        List<MemoryEntry> entries = store.getEntries();
        assertEquals(1, entries.size(), "浅睡应产出 1 条短期候选");
        assertFalse(entries.get(0).isPromoted(), "浅睡的产出不得直接成为长期记忆");
        assertEquals(indexBefore, store.readIndex(), "浅睡不得改写 MEMORY.md 索引");
        assertEquals(1, evolver.statusSnapshot().get("shortTermCandidatesExtracted"));
    }

    @Test
    void remSleepWritesReflectionCandidatesButNotLongTermMemory() throws Exception {
        MemoryStore store = new MemoryStore(tempDir.toString());
        MemoryEvolver evolver = evolver(store, sessionsWithWebChat(), new DreamingConfig());
        String indexBefore = store.readIndex();

        evolver.phaseRem();

        assertTrue(store.getEntries().isEmpty(), "快速眼动期不得写入长期记忆候选");
        assertEquals(indexBefore, store.readIndex(), "快速眼动期不得改写 MEMORY.md 索引");

        ReflectionItemStore reflections = evolver.getReflectionStore();
        assertEquals(1, reflections.all().size());
        ReflectionItem item = reflections.all().get(0);
        assertEquals(ReflectionItem.TYPE_USER_CORRECTION, item.getType());
        assertEquals(ReflectionItem.STATUS_PENDING, item.getStatus());
        assertFalse(item.getConfigVersion().isBlank(), "反思候选必须记录生成时的配置版本");
    }

    @Test
    void shortTermCandidatesStillNeedEvidenceOrConfirmationToPromote() {
        MemoryStore store = new MemoryStore(tempDir.toString());
        MemoryEvolver evolver = evolver(store, sessionsWithWebChat(), new DreamingConfig());
        evolver.phaseLight();

        String id = store.getEntries().get(0).getId();
        assertTrue(store.getPromotionCandidates().isEmpty(),
                "提取出来的候选没有召回证据，不应直接进入候选集");
        assertTrue(store.confirmEntry(id));
        assertTrue(store.getPromotionCandidates().stream().anyMatch(e -> id.equals(e.getId())),
                "用户确认后才进入长期记忆晋升流程");
    }

    @Test
    void reflectionsNeverEnterTheMemoryCandidateSet() {
        MemoryStore store = new MemoryStore(tempDir.toString());
        MemoryEvolver evolver = evolver(store, sessionsWithWebChat(), new DreamingConfig());
        evolver.phaseRem();

        assertTrue(store.getEntries().isEmpty());
        assertTrue(store.getPromotionCandidates().isEmpty());
        assertTrue(store.getShortTermEntries().isEmpty());
        assertTrue(store.getLongTermEntries().isEmpty());
    }

    @Test
    void extractionCanBeDisabledByConfig() {
        MemoryStore store = new MemoryStore(tempDir.toString());
        DreamingConfig config = new DreamingConfig();
        config.getDiary().setExtractShortTermCandidates(false);
        MemoryEvolver evolver = evolver(store, sessionsWithWebChat(), config);

        evolver.phaseLight();

        assertTrue(store.getEntries().isEmpty(), "关闭开关后浅睡不应产生新的短期候选");
    }

    @Test
    void phasesDegradeGracefullyWithoutSessionStore() throws Exception {
        MemoryStore store = new MemoryStore(tempDir.toString());
        MemoryEvolver evolver = new MemoryEvolver(store, new PhaseAwareProvider(), "test-model");
        String indexBefore = store.readIndex();

        // 没有会话存储时只做确定性工作，不报错也不写入
        assertDoesNotThrow(evolver::phaseLight);
        assertDoesNotThrow(evolver::phaseRem);

        assertTrue(store.getEntries().isEmpty());
        assertEquals(indexBefore, store.readIndex());
        assertTrue(evolver.getReflectionStore().all().isEmpty());
    }

    @Test
    void configFingerprintTracksRelevantChanges() {
        DreamingConfig base = new DreamingConfig();
        String fingerprint = base.fingerprint();
        assertFalse(fingerprint.isBlank());
        assertEquals(fingerprint, new DreamingConfig().fingerprint(), "同样配置必须得到同样指纹");

        DreamingConfig changed = new DreamingConfig();
        changed.setFrequency("0 4 * * *");
        assertNotEquals(fingerprint, changed.fingerprint(), "调度变化必须反映在配置版本里");

        DreamingConfig diaryChanged = new DreamingConfig();
        diaryChanged.getDiary().setExtractShortTermCandidates(false);
        assertNotEquals(fingerprint, diaryChanged.fingerprint(),
                "影响产出的开关变化必须反映在配置版本里");
    }

    @Test
    void phasesReportWhatTheyProducedWithoutPromotingAnything() {
        MemoryStore store = new MemoryStore(tempDir.toString());
        MemoryEvolver evolver = evolver(store, sessionsWithWebChat(), new DreamingConfig());
        String indexBefore = store.readIndex();

        evolver.phaseLight();
        evolver.phaseRem();

        var status = evolver.statusSnapshot();
        assertEquals(1, status.get("shortTermCandidatesExtracted"));
        assertEquals(1, status.get("reflectionCandidatesRecorded"));
        assertEquals(1, status.get("pendingReflections"));
        // 两个阶段都不碰 MEMORY.md，也不产生已晋升条目
        assertEquals(indexBefore, store.readIndex());
        assertTrue(store.getEntries().stream().noneMatch(MemoryEntry::isPromoted));
        assertTrue(store.getPromotionCandidates().isEmpty(),
                "浅睡候选没有召回证据，候选集仍为空");
    }
}
