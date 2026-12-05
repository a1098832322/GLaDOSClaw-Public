package com.zl.ai.gladosclaw.memory.diary;

import com.zl.ai.gladosclaw.config.DreamingConfig;
import com.zl.ai.gladosclaw.memory.MemoryStore;
import com.zl.ai.gladosclaw.providers.LLMProvider;
import com.zl.ai.gladosclaw.providers.LLMResponse;
import com.zl.ai.gladosclaw.providers.Message;
import com.zl.ai.gladosclaw.providers.ToolDefinition;
import com.zl.ai.gladosclaw.session.SessionManager;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 需求 §15.1 DailyDiaryGenerationTest：按工作空间时区分日、同日幂等、无会话/无模型状态。
 */
class DailyDiaryGenerationTest {

    @TempDir Path tempDir;

    /** 记录最后一次提示词的 stub provider，便于断言"模型看到了什么"。 */
    private static final class StubProvider implements LLMProvider {
        private final String reply;
        final AtomicInteger calls = new AtomicInteger();
        volatile String lastPrompt = "";

        StubProvider(String reply) {
            this.reply = reply;
        }

        @Override
        public LLMResponse chat(List<Message> messages, List<ToolDefinition> tools,
                                String model, Map<String, Object> options) {
            calls.incrementAndGet();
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

    private SessionManager newSessions() {
        return new SessionManager(tempDir.resolve("sessions").toString());
    }

    private DailyDiaryService newService(SessionManager sessions, LLMProvider provider) {
        return new DailyDiaryService(new MemoryStore(tempDir.toString()), sessions, provider,
                "test-model", "", new DreamingConfig.Diary());
    }

    private static void seed(SessionManager sessions, String key, String userText, String assistantText) {
        sessions.addFullMessage(key, Message.user(userText));
        sessions.addFullMessage(key, Message.assistant(assistantText));
    }

    @Test
    void collectsOnlyWebMainChatSessions() {
        SessionManager sessions = newSessions();
        seed(sessions, "web:default", "把网关绑到回环地址", "好的，已改为回环。");
        seed(sessions, "cron-daily", "定时任务内容", "定时任务回复");
        seed(sessions, "subagent:task-1", "子代理内容", "子代理回复");
        seed(sessions, "agent:reviewer", "Agent 私聊内容", "Agent 私聊回复");
        seed(sessions, "team:flow", "团队群聊内容", "团队群聊回复");
        seed(sessions, "qqbot:1:private:2", "BOT 内容", "BOT 回复");
        seed(sessions, "web:team-alpha", "团队共享会话内容", "团队共享会话回复");

        DailyDiaryService service = newService(sessions, new StubProvider("TOPIC|网关|web:default|1"));
        List<DiarySourceSession> sources = service.collectSourceSessions(service.today());

        assertEquals(1, sources.size());
        assertEquals("web:default", sources.get(0).getSessionKey());
        assertEquals(WebMainChatScope.SOURCE_TYPE_WEB_MAIN_CHAT, sources.get(0).getSourceType());
    }

    @Test
    void generationIsIdempotentWithinTheSameDay() {
        SessionManager sessions = newSessions();
        seed(sessions, "web:default", "需求文档先看重点", "明白，我先看重点。");
        StubProvider provider = new StubProvider(
                "TOPIC|需求文档阅读顺序|web:default|1\n"
                        + "PREFERENCE|需求文档先看重点，再生成全文|web:default|1");
        DailyDiaryService service = newService(sessions, provider);
        String date = service.today();

        var first = service.generate(date, true);
        assertEquals(DailyDiaryService.GenerateStatus.COMPLETED, first.status());
        assertEquals(1, first.diary().getVersion());

        var second = service.generate(date, true);
        assertEquals(DailyDiaryService.GenerateStatus.COMPLETED, second.status());
        // 内容未变化时不推进版本号，避免"刷新一次涨一个版本"的噪声
        assertEquals(1, second.diary().getVersion());
        // 同一天只有一篇日记：按日期更新而不是追加
        assertEquals(1, new DailyDiaryStore(tempDir.toString()).all().size());
        assertEquals(2, provider.calls.get());
    }

    @Test
    void versionAdvancesWhenContentChanges() {
        SessionManager sessions = newSessions();
        seed(sessions, "web:default", "问题一", "回答一");
        DailyDiaryService service = newService(sessions, new StubProvider("TOPIC|主题一|web:default|1"));
        String date = service.today();
        service.generate(date, true);

        seed(sessions, "web:default", "问题二", "回答二");
        DailyDiaryService updated = newService(sessions,
                new StubProvider("TOPIC|主题二|web:default|2"));
        var outcome = updated.generate(date, true);

        assertEquals(DailyDiaryService.GenerateStatus.COMPLETED, outcome.status());
        assertEquals(2, outcome.diary().getVersion());
    }

    @Test
    void noWebSessionsYieldsNoContent() {
        SessionManager sessions = newSessions();
        seed(sessions, "cron-daily", "只有定时任务", "只有定时任务回复");
        DailyDiaryService service = newService(sessions, new StubProvider("TOPIC|x|web:default|1"));

        var outcome = service.generate(service.today(), true);

        assertEquals(DailyDiaryService.GenerateStatus.NO_CONTENT, outcome.status());
        assertEquals(DiaryStatus.NO_CONTENT.name(), outcome.diary().getStatus());
        assertFalse(outcome.applied());
    }

    @Test
    void missingProviderYieldsFailedWithActionableMessage() {
        SessionManager sessions = newSessions();
        seed(sessions, "web:default", "今天聊了部署", "好的。");
        DailyDiaryService service = newService(sessions, null);

        var outcome = service.generate(service.today(), true);

        assertEquals(DailyDiaryService.GenerateStatus.FAILED, outcome.status());
        assertEquals(DiaryStatus.FAILED.name(), outcome.diary().getStatus());
        assertTrue(outcome.message().contains("模型暂不可用"));
    }

    @Test
    void excludedSessionIsMarkedAndNotSentToTheModel() {
        SessionManager sessions = newSessions();
        seed(sessions, "web:secret", "敏感的私密讨论", "好的。");
        seed(sessions, "web:default", "普通讨论", "好的。");
        StubProvider provider = new StubProvider("TOPIC|普通讨论|web:default|1");
        DailyDiaryService service = newService(sessions, provider);
        service.exclude("web:secret", "user_excluded");

        var outcome = service.generate(service.today(), true);

        assertEquals(DailyDiaryService.GenerateStatus.COMPLETED, outcome.status());
        assertEquals(1, outcome.diary().coveredSessionCount());
        assertEquals(1, outcome.diary().excludedSessionCount());
        assertFalse(provider.lastPrompt.contains("敏感的私密讨论"));
        // 排除状态在页面可恢复
        assertTrue(service.exclusions().containsKey("web:secret"));
    }

    @Test
    void restoringAnExclusionMakesTheSessionEligibleAgain() {
        SessionManager sessions = newSessions();
        seed(sessions, "web:secret", "内容", "回复");
        DailyDiaryService service = newService(sessions, new StubProvider(""));
        service.exclude("web:secret", "user_excluded");
        assertTrue(service.restore("web:secret"));
        assertFalse(service.restore("web:secret"));
        assertFalse(service.exclusions().containsKey("web:secret"));
    }

    @Test
    void invalidDateFallsBackToTodayInsteadOfFailing() {
        DailyDiaryService service = newService(newSessions(), new StubProvider(""));
        assertEquals(service.today(), service.normalizeDate("not-a-date"));
        assertEquals(service.today(), service.normalizeDate(null));
        assertEquals("2026-09-25", service.normalizeDate("2026-09-25"));
    }
}
