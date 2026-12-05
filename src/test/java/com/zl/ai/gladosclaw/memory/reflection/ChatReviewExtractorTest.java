package com.zl.ai.gladosclaw.memory.reflection;

import com.zl.ai.gladosclaw.config.DreamingConfig;
import com.zl.ai.gladosclaw.memory.MemoryEntry;
import com.zl.ai.gladosclaw.memory.MemoryOrigin;
import com.zl.ai.gladosclaw.memory.MemorySessionKind;
import com.zl.ai.gladosclaw.memory.MemoryStore;
import com.zl.ai.gladosclaw.memory.diary.DiaryExclusionStore;
import com.zl.ai.gladosclaw.memory.diary.WebMainChatCollector;
import com.zl.ai.gladosclaw.providers.LLMProvider;
import com.zl.ai.gladosclaw.providers.LLMResponse;
import com.zl.ai.gladosclaw.providers.Message;
import com.zl.ai.gladosclaw.providers.ToolDefinition;
import com.zl.ai.gladosclaw.session.SessionManager;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 需求 §15.1 DreamPhaseMappingTest：浅睡产出短期候选、快速眼动期产出反思候选，
 * 两者都不直接写长期记忆。
 */
class ChatReviewExtractorTest {

    @TempDir Path tempDir;

    private static final class StubProvider implements LLMProvider {
        private final String reply;
        volatile String lastPrompt = "";

        StubProvider(String reply) {
            this.reply = reply;
        }

        @Override
        public LLMResponse chat(List<Message> messages, List<ToolDefinition> tools,
                                String model, Map<String, Object> options) {
            lastPrompt = messages.isEmpty() ? "" : String.valueOf(messages.get(0).getContent());
            return new LLMResponse(reply);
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
            return "stub";
        }
    }

    private SessionManager sessionsWithWebChat() {
        SessionManager sessions = new SessionManager(tempDir.resolve("sessions").toString());
        sessions.addFullMessage("web:default", Message.user("需求文档先看重点，再生成全文"));
        sessions.addFullMessage("web:default", Message.assistant("好的。"));
        // 非 Web 主对话：不得进入提取范围
        sessions.addFullMessage("cron-daily", Message.user("定时任务内容"));
        sessions.addFullMessage("cron-daily", Message.assistant("定时任务回复"));
        return sessions;
    }

    private ChatReviewExtractor extractor(SessionManager sessions, LLMProvider provider) {
        MemoryStore store = new MemoryStore(tempDir.toString());
        WebMainChatCollector collector = new WebMainChatCollector(sessions, store,
                new DiaryExclusionStore(tempDir.toString()), ZoneId.systemDefault());
        return new ChatReviewExtractor(provider, "test-model", collector, new DreamingConfig.Diary());
    }

    private String today() {
        return java.time.LocalDate.now().format(java.time.format.DateTimeFormatter.ISO_LOCAL_DATE);
    }

    // ==================== 浅睡 ====================

    @Test
    void lightPhaseProducesShortTermCandidates() {
        StubProvider provider = new StubProvider(
                "MEM|PREFERENCE|0.8|preference|web:default|1|需求文档先看重点，再生成全文");
        ChatReviewExtractor extractor = extractor(sessionsWithWebChat(), provider);

        var result = extractor.extractShortTermCandidates(today(), Set.of());

        assertEquals(1, result.added());
        MemoryEntry entry = result.entries().get(0);
        assertEquals("需求文档先看重点，再生成全文", entry.getContent());
        assertEquals(MemoryOrigin.AGENT, entry.getOrigin());
        assertEquals(MemorySessionKind.INTERACTIVE, entry.getSessionKind());
        assertEquals("dream_chat_extract", entry.getSource());
        assertTrue(entry.getTags().contains("short_term_candidate"));
        assertTrue(entry.getTags().contains("session_key:web:default"));
        // 提取出的候选不写 MEMORY.md：晋升与否由门槛或用户确认决定
        assertFalse(entry.isPromoted());
        assertFalse(entry.isUserConfirmed());
    }

    @Test
    void lightPhaseSkipsContentAlreadyInMemory() {
        StubProvider provider = new StubProvider(
                "MEM|PREFERENCE|0.8|preference|web:default|1|需求文档先看重点，再生成全文");
        ChatReviewExtractor extractor = extractor(sessionsWithWebChat(), provider);

        var result = extractor.extractShortTermCandidates(today(),
                Set.of("需求文档先看重点，再生成全文"));

        assertEquals(0, result.added());
        assertEquals(1, result.deduped());
    }

    @Test
    void lightPhaseDropsInventedSessionKeys() {
        StubProvider provider = new StubProvider(
                "MEM|FACT|0.6|fact|web:does-not-exist|3|某个事实");
        ChatReviewExtractor extractor = extractor(sessionsWithWebChat(), provider);

        var result = extractor.extractShortTermCandidates(today(), Set.of());

        assertEquals(1, result.added());
        assertFalse(result.entries().get(0).getTags().stream()
                .anyMatch(tag -> tag.startsWith("session_key:")), "不得保留编造的会话键");
    }

    @Test
    void lightPhaseSkipsUnknownKindsAndMalformedLines() {
        StubProvider provider = new StubProvider(
                "MEM|MADE_UP|0.5|tag|web:default|1|不该出现\n"
                        + "这不是一行候选\n"
                        + "MEM|TODO|not-a-number|todo|web:default|2|补一份迁移说明");
        ChatReviewExtractor extractor = extractor(sessionsWithWebChat(), provider);

        var result = extractor.extractShortTermCandidates(today(), Set.of());

        assertEquals(1, result.added());
        assertEquals("补一份迁移说明", result.entries().get(0).getContent());
    }

    @Test
    void lightPhaseDoesNotReadNonWebSessions() {
        StubProvider provider = new StubProvider("NONE");
        ChatReviewExtractor extractor = extractor(sessionsWithWebChat(), provider);

        extractor.extractShortTermCandidates(today(), Set.of());

        assertTrue(provider.lastPrompt.contains("需求文档先看重点"));
        assertFalse(provider.lastPrompt.contains("定时任务内容"),
                "BOT/定时任务/子代理会话不得进入提取范围");
    }

    @Test
    void lightPhaseSkipsWhenProviderIsUnavailable() {
        ChatReviewExtractor extractor = extractor(sessionsWithWebChat(), null);
        var result = extractor.extractShortTermCandidates(today(), Set.of());
        assertEquals(0, result.added());
        assertFalse(result.message().isBlank());
    }

    // ==================== 快速眼动期 ====================

    @Test
    void remPhaseProducesReflectionCandidates() {
        StubProvider provider = new StubProvider(
                "REFLECTION|user_correction|web:default|1|已纠正概念混淆\n"
                        + "REFLECTION|made_up|web:default|2|不该出现");
        ChatReviewExtractor extractor = extractor(sessionsWithWebChat(), provider);
        ReflectionItemStore store = new ReflectionItemStore(tempDir.toString());

        var result = extractor.extractReflections(today(), store);

        assertEquals(1, result.added(), "未知反思类型必须被跳过");
        ReflectionItem item = store.all().get(0);
        assertEquals(ReflectionItem.TYPE_USER_CORRECTION, item.getType());
        assertEquals("已纠正概念混淆", item.getContent());
        assertEquals("web:default", item.getSourceSessionKey());
        assertEquals(ReflectionItem.STATUS_PENDING, item.getStatus());
    }

    @Test
    void remPhaseDeduplicatesAcrossRuns() {
        StubProvider provider = new StubProvider(
                "REFLECTION|ai_error|web:default|1|答案不准确");
        ChatReviewExtractor extractor = extractor(sessionsWithWebChat(), provider);
        ReflectionItemStore store = new ReflectionItemStore(tempDir.toString());

        assertEquals(1, extractor.extractReflections(today(), store).added());
        assertEquals(0, extractor.extractReflections(today(), store).added());
        assertEquals(1, store.all().size());
    }

    @Test
    void reflectionsNeverBecomeLongTermMemoryOnTheirOwn() {
        StubProvider provider = new StubProvider(
                "REFLECTION|tool_failure|web:default|1|工具连续失败 3 次");
        ChatReviewExtractor extractor = extractor(sessionsWithWebChat(), provider);
        ReflectionItemStore store = new ReflectionItemStore(tempDir.toString());

        extractor.extractReflections(today(), store);

        MemoryStore memoryStore = new MemoryStore(tempDir.toString());
        assertTrue(memoryStore.getEntries().isEmpty(),
                "反思候选不得自动成为长期记忆候选");
        assertTrue(memoryStore.getPromotionCandidates().isEmpty());
    }

    @Test
    void noWebChatYieldsNoWork() {
        SessionManager sessions = new SessionManager(tempDir.resolve("sessions").toString());
        sessions.addFullMessage("cron-daily", Message.user("只有定时任务"));
        StubProvider provider = new StubProvider("REFLECTION|ai_error|web:default|1|x");
        ChatReviewExtractor extractor = extractor(sessions, provider);

        var light = extractor.extractShortTermCandidates(today(), Set.of());
        var rem = extractor.extractReflections(today(), new ReflectionItemStore(tempDir.toString()));

        assertEquals(0, light.added());
        assertEquals(0, rem.added());
        assertEquals("", provider.lastPrompt, "没有可扫描的主对话时不应调用模型");
    }
}
