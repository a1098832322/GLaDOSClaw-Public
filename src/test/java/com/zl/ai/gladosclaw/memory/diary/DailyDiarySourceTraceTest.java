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

import static org.junit.jupiter.api.Assertions.*;

/**
 * 需求 §15.1 DailyDiarySourceTraceTest：日记条目保留来源会话，来源不可用时不得伪造链接。
 */
class DailyDiarySourceTraceTest {

    @TempDir Path tempDir;

    private static final class StubProvider implements LLMProvider {
        private final String reply;

        StubProvider(String reply) {
            this.reply = reply;
        }

        @Override
        public LLMResponse chat(List<Message> messages, List<ToolDefinition> tools,
                                String model, Map<String, Object> options) {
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

    private DailyDiaryService newService(SessionManager sessions, String reply) {
        return new DailyDiaryService(new MemoryStore(tempDir.toString()), sessions,
                new StubProvider(reply), "test-model", "", new DreamingConfig.Diary());
    }

    @Test
    void itemsKeepTheSourceSessionAndTurn() {
        SessionManager sessions = newSessions();
        sessions.addFullMessage("web:default", Message.user("专家团是菜单容器"));
        sessions.addFullMessage("web:default", Message.assistant("明白。"));
        DailyDiaryService service = newService(sessions,
                "DECISION|专家团是菜单容器，专家是可选择的预置身份。|web:default|1");

        var outcome = service.generate(service.today(), true);

        assertEquals(1, outcome.diary().getDecisions().size());
        DiaryItem decision = outcome.diary().getDecisions().get(0);
        assertEquals("web:default", decision.getSourceSessionKey());
        assertEquals(Integer.valueOf(1), decision.getSourceTurn());
        assertTrue(decision.hasSource());
        assertEquals("web:default", decision.getSourceTitle());
    }

    @Test
    void inventedSessionKeysAreDroppedInsteadOfFabricatingALink() {
        SessionManager sessions = newSessions();
        sessions.addFullMessage("web:default", Message.user("内容"));
        sessions.addFullMessage("web:default", Message.assistant("回复"));
        DailyDiaryService service = newService(sessions,
                "DECISION|看起来很重要的决定|web:does-not-exist|7");

        var outcome = service.generate(service.today(), true);

        DiaryItem decision = outcome.diary().getDecisions().get(0);
        assertEquals("看起来很重要的决定", decision.getContent());
        // 内容保留，但来源被丢弃——绝不渲染一个指向不存在会话的链接
        assertFalse(decision.hasSource());
        assertNull(decision.getSourceTurn());
    }

    @Test
    void unknownReflectionTypesAreSkipped() {
        SessionManager sessions = newSessions();
        sessions.addFullMessage("web:default", Message.user("内容"));
        sessions.addFullMessage("web:default", Message.assistant("回复"));
        DailyDiaryService service = newService(sessions,
                "REFLECTION|made_up_type|编造的反思|web:default|1\n"
                        + "REFLECTION|user_correction|用户纠正了概念混淆|web:default|1");

        var outcome = service.generate(service.today(), true);

        assertEquals(1, outcome.diary().getReflections().size());
        assertEquals(DiaryReflection.TYPE_USER_CORRECTION,
                outcome.diary().getReflections().get(0).getType());
    }

    @Test
    void deletedSourceIsReportedUnavailable() {
        SessionManager sessions = newSessions();
        sessions.addFullMessage("web:default", Message.user("内容"));
        sessions.addFullMessage("web:default", Message.assistant("回复"));
        DailyDiaryService service = newService(sessions, "TOPIC|主题|web:default|1");
        var outcome = service.generate(service.today(), true);

        assertEquals(Boolean.TRUE, service.sourceAvailability(outcome.diary()).get("web:default"));

        sessions.deleteSession("web:default");
        assertEquals(Boolean.FALSE, service.sourceAvailability(outcome.diary()).get("web:default"));
    }

    @Test
    void itemsWithoutSourceAreStillListed() {
        SessionManager sessions = newSessions();
        sessions.addFullMessage("web:default", Message.user("内容"));
        sessions.addFullMessage("web:default", Message.assistant("回复"));
        DailyDiaryService service = newService(sessions, "FOLLOWUP|还需要补一份迁移说明");

        var outcome = service.generate(service.today(), true);

        assertEquals(1, outcome.diary().getFollowUps().size());
        assertFalse(outcome.diary().getFollowUps().get(0).hasSource());
        assertTrue(service.sourceAvailability(outcome.diary()).isEmpty());
    }
}
