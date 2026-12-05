package com.zl.ai.gladosclaw.memory;

import com.zl.ai.gladosclaw.config.DreamingConfig;
import com.zl.ai.gladosclaw.providers.LLMProvider;
import com.zl.ai.gladosclaw.providers.LLMResponse;
import com.zl.ai.gladosclaw.session.SessionManager;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** FR-DR-R04：Lane 2 子代理召回——双触发条件、超时不阻塞、来源标注。 */
class RecallEscalationServiceTest {

    @TempDir
    Path tempDir;

    private LLMProvider providerReturning(String content) {
        return org.mockito.Mockito.mock(LLMProvider.class,
                org.mockito.Mockito.withSettings().defaultAnswer(invocation -> {
                    LLMResponse response = new LLMResponse();
                    response.setContent(content);
                    return response;
                }));
    }

    @Test
    void disabledByDefaultNeverEscalates() {
        MemoryStore store = new MemoryStore(tempDir.toString());
        RecallEscalationService service = new RecallEscalationService(store,
                new SessionManager(tempDir.resolve("sessions").toString()),
                providerReturning("- [web:x] 旧决定"), () -> "m", new DreamingConfig.Lane2());
        // Lane2 默认 enabled=false：即使问历史也返回 null
        assertNull(service.maybeEscalate("我们上次决定过什么部署方式？"));
    }

    @Test
    void noRecallIntentSkipsEvenWhenEnabled() {
        MemoryStore store = new MemoryStore(tempDir.toString());
        DreamingConfig.Lane2 lane2 = new DreamingConfig.Lane2();
        lane2.setEnabled(true);
        RecallEscalationService service = new RecallEscalationService(store,
                new SessionManager(tempDir.resolve("sessions").toString()),
                providerReturning("- [web:x] 旧决定"), () -> "m", lane2);
        assertNull(service.maybeEscalate("帮我写个排序算法"));
    }

    @Test
    void lane1StrongHitSkipsEscalation() {
        MemoryStore store = new MemoryStore(tempDir.toString());
        MemoryEntry promoted = new MemoryEntry("部署方式是 Docker Compose，端口 10086。", 0.9,
                List.of("gateway", "network"), "user_explicit", MemoryOrigin.OWNER,
                MemorySessionKind.INTERACTIVE);
        promoted.setPromoted(true);
        store.appendEntries(List.of(promoted));
        assertTrue(store.strongRecallHit("我们上次决定的 gateway 配置是什么？"));

        DreamingConfig.Lane2 lane2 = new DreamingConfig.Lane2();
        lane2.setEnabled(true);
        RecallEscalationService service = new RecallEscalationService(store,
                new SessionManager(tempDir.resolve("sessions").toString()),
                providerReturning("- [web:x] 旧决定"), () -> "m", lane2);
        assertNull(service.maybeEscalate("我们上次决定的 gateway 配置是什么？"),
                "Lane 1 强命中时不得升级 Lane 2");
    }

    @Test
    void escalationReturnsSourcedContextWhenBothConditionsHold() {
        MemoryStore store = new MemoryStore(tempDir.toString());
        MemoryEntry unrelated = new MemoryEntry("完全无关的记忆内容。", 0.9,
                List.of("cooking"), "user_explicit", MemoryOrigin.OWNER, MemorySessionKind.INTERACTIVE);
        unrelated.setPromoted(true);
        store.appendEntries(List.of(unrelated));
        assertFalse(store.strongRecallHit("我们之前讨论过的部署方案是什么？"));

        DreamingConfig.Lane2 lane2 = new DreamingConfig.Lane2();
        lane2.setEnabled(true);
        RecallEscalationService service = new RecallEscalationService(store,
                new SessionManager(tempDir.resolve("sessions").toString()),
                providerReturning("- [web:old-1] 当时决定使用 Docker Compose 部署"), () -> "m", lane2);
        String result = service.maybeEscalate("我们之前讨论过的部署方案是什么？");
        assertNotNull(result);
        assertTrue(result.contains("Recall Lane 2"));
        assertTrue(result.contains("web:old-1"), "结果必须附来源");
    }

    @Test
    void timeoutDoesNotBlockReply() {
        MemoryStore store = new MemoryStore(tempDir.toString());
        DreamingConfig.Lane2 lane2 = new DreamingConfig.Lane2();
        lane2.setEnabled(true);
        lane2.setTimeoutMs(1000);
        // provider 挂起超过超时
        LLMProvider hanging = org.mockito.Mockito.mock(LLMProvider.class,
                org.mockito.Mockito.withSettings().defaultAnswer(invocation -> {
                    Thread.sleep(10_000);
                    return new LLMResponse();
                }));
        RecallEscalationService service = new RecallEscalationService(store,
                new SessionManager(tempDir.resolve("sessions").toString()),
                hanging, () -> "m", lane2);
        long start = System.currentTimeMillis();
        String result = service.maybeEscalate("我们以前怎么配置的？");
        long elapsed = System.currentTimeMillis() - start;
        assertNull(result);
        assertTrue(elapsed < 5000, "超时必须在配置时间内返回，阻塞了 " + elapsed + "ms");
    }

    @Test
    void intentDetectionCoversTimeAndHistoryPhrases() {
        assertTrue(RecallEscalationService.hasRecallIntent("我们上次说过什么？"));
        assertTrue(RecallEscalationService.hasRecallIntent("Remember what we agreed on"));
        assertFalse(RecallEscalationService.hasRecallIntent("今天天气如何"));
    }
}
