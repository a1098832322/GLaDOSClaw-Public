package com.zl.ai.gladosclaw.memory.diary;

import com.zl.ai.gladosclaw.config.DreamingConfig;
import com.zl.ai.gladosclaw.memory.DreamDiaryStore;
import com.zl.ai.gladosclaw.memory.MemoryEvolutionCoordinator;
import com.zl.ai.gladosclaw.memory.MemoryStore;
import com.zl.ai.gladosclaw.providers.LLMProvider;
import com.zl.ai.gladosclaw.providers.LLMResponse;
import com.zl.ai.gladosclaw.providers.Message;
import com.zl.ai.gladosclaw.providers.ToolDefinition;
import com.zl.ai.gladosclaw.session.SessionManager;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 需求 §15.1 DreamDiaryConcurrencyTest：自动整理与手动整理互斥，同日更新不产生重复内容。
 */
class DailyDiaryConcurrencyTest {

    @TempDir Path tempDir;

    @AfterEach
    void releaseCoordinator() {
        MemoryEvolutionCoordinator.end(tempDir.toString());
    }

    private static final class SlowProvider implements LLMProvider {
        final AtomicInteger calls = new AtomicInteger();
        private final CountDownLatch entered = new CountDownLatch(1);

        @Override
        public LLMResponse chat(List<Message> messages, List<ToolDefinition> tools,
                                String model, Map<String, Object> options) {
            calls.incrementAndGet();
            entered.countDown();
            try {
                Thread.sleep(250);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return new LLMResponse("TOPIC|主题|web:default|1");
        }

        boolean awaitEntry() throws InterruptedException {
            return entered.await(5, TimeUnit.SECONDS);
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
            return "slow";
        }
    }

    private SessionManager sessionsWithWebChat() {
        SessionManager sessions = new SessionManager(tempDir.resolve("sessions").toString());
        sessions.addFullMessage("web:default", Message.user("今天聊了部署"));
        sessions.addFullMessage("web:default", Message.assistant("好的。"));
        return sessions;
    }

    private DailyDiaryService service(SessionManager sessions, LLMProvider provider) {
        DreamingConfig config = new DreamingConfig();
        return new DailyDiaryService(new MemoryStore(tempDir.toString()), sessions, provider,
                "test-model", "", config.getDiary(), config);
    }

    @Test
    void dreamSweepInFlightBlocksDiaryGeneration() {
        DailyDiaryService service = service(sessionsWithWebChat(), new SlowProvider());
        String workspace = tempDir.toString();

        // 模拟梦境 sweep 已持有工作空间锁
        assertTrue(MemoryEvolutionCoordinator.tryBegin(workspace));
        try {
            var outcome = service.generate(service.today(), true);
            assertEquals(DailyDiaryService.GenerateStatus.SKIPPED_BUSY, outcome.status());
            assertFalse(outcome.applied(), "被拒绝的一次不得报告已写入");
            // 尚未生成过时如实返回"未生成"，不伪装成"无可整理内容"
            assertEquals(DiaryStatus.NOT_GENERATED.name(), outcome.diary().getStatus());
            assertTrue(outcome.message().contains("记忆整理正在进行中"));
        } finally {
            MemoryEvolutionCoordinator.end(workspace);
        }
    }

    @Test
    void concurrentManualGenerationRunsOnlyOnce() throws Exception {
        SessionManager sessions = sessionsWithWebChat();
        SlowProvider provider = new SlowProvider();
        DailyDiaryService service = service(sessions, provider);
        String date = service.today();

        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch start = new CountDownLatch(1);
        try {
            Future<DailyDiaryService.GenerateStatus> first = pool.submit(() -> {
                start.await();
                return service.generate(date, true).status();
            });
            Future<DailyDiaryService.GenerateStatus> second = pool.submit(() -> {
                start.await();
                return service.generate(date, true).status();
            });
            start.countDown();

            var statuses = List.of(first.get(30, TimeUnit.SECONDS), second.get(30, TimeUnit.SECONDS));
            long applied = statuses.stream()
                    .filter(status -> status == DailyDiaryService.GenerateStatus.COMPLETED).count();
            long skipped = statuses.stream()
                    .filter(status -> status == DailyDiaryService.GenerateStatus.SKIPPED_BUSY).count();

            assertEquals(1, applied, "同一天的并发整理只能有一次真正执行");
            assertEquals(1, skipped, "另一次必须报告忙碌而不是并发写入");
            assertEquals(1, provider.calls.get(), "被拒绝的那次不应调用模型");
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void sameDayRegenerationKeepsASingleEntry() {
        SessionManager sessions = sessionsWithWebChat();
        DailyDiaryService service = service(sessions, new SlowProvider());
        String date = service.today();

        service.generate(date, true);
        service.generate(date, true);

        DailyDiaryStore store = new DailyDiaryStore(tempDir.toString());
        assertEquals(1, store.all().size(), "同一天只保留一篇日记");
        assertEquals(1, store.get(date).getVersion(), "内容未变化时不推进版本号");
    }

    @Test
    void diaryWriteAndStructuredIndexStayConsistent() throws Exception {
        SessionManager sessions = sessionsWithWebChat();
        DailyDiaryService service = service(sessions, new SlowProvider());
        String date = service.today();

        service.generate(date, true);

        DailyDiaryStore store = new DailyDiaryStore(tempDir.toString());
        DailyDiary diary = store.get(date);
        assertNotNull(diary);
        assertEquals(DiaryStatus.COMPLETED.name(), diary.getStatus());
        // DREAMS.md 的日记分区与结构化索引必须描述同一天、同一批来源
        DreamDiaryStore dreamDiary = new DreamDiaryStore(tempDir.toString());
        assertTrue(dreamDiary.diaryDates().contains(date));
        assertEquals(String.join(",", diary.sourceSessionIds()),
                "web:default");
        assertFalse(dreamDiary.readDiarySection(date).isBlank());
        assertFalse(diary.getConfigVersion().isBlank(), "日记必须记录生成时的配置版本");
    }
}
