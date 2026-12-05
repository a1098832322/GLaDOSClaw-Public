package com.zl.ai.gladosclaw.memory.diary;

import com.zl.ai.gladosclaw.config.DreamingConfig;
import com.zl.ai.gladosclaw.memory.DreamDiaryStore;
import com.zl.ai.gladosclaw.memory.MemoryStore;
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
 * 验收 §3 P1：DREAMS.md 日记分区写入失败不能静默显示为成功。
 *
 * <p>覆盖：失败时结构化索引保留且状态/原因可见、API 侧有部分完成状态、重试按日期
 * 幂等（不重复追加）、重试后两处一致。</p>
 */
class DailyDiaryPersistFailureTest {

    @TempDir
    Path workspace;

    private static final class StubProvider implements LLMProvider {
        @Override
        public LLMResponse chat(List<Message> messages, List<ToolDefinition> tools,
                                String model, Map<String, Object> options) {
            return new LLMResponse("TOPIC|部署方案|web:a|1");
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

    private SessionManager sessions() {
        SessionManager sessions = new SessionManager(workspace.resolve("sessions").toString());
        sessions.addFullMessage("web:a", Message.user("把网关绑到回环地址"));
        sessions.addFullMessage("web:a", Message.assistant("已改为回环。"));
        return sessions;
    }

    private DailyDiaryService service(SessionManager sessions) {
        return new DailyDiaryService(new MemoryStore(workspace.toString()), sessions,
                new StubProvider(), "test-model", "", new DreamingConfig.Diary());
    }

    /** 让 DREAMS.md 的写入必然失败：把它占成一个目录，原子替换无法覆盖。 */
    private void breakDreamDiaryFile() throws Exception {
        Path dreams = workspace.resolve("DREAMS.md");
        Files.createDirectories(dreams);
        Files.writeString(dreams.resolve("blocker"), "x");
    }

    private void repairDreamDiaryFile() throws Exception {
        Path dreams = workspace.resolve("DREAMS.md");
        Files.deleteIfExists(dreams.resolve("blocker"));
        Files.deleteIfExists(dreams);
    }

    @Test
    void dreamSectionFailureKeepsStructuredDiaryAndReportsPartialSuccess() throws Exception {
        SessionManager sessions = sessions();
        DailyDiaryService service = service(sessions);
        breakDreamDiaryFile();

        var outcome = service.generate(service.today(), true);

        // 结构化日记仍然可用：不能因为文件被占用就让整次整理失败
        assertEquals(DailyDiaryService.GenerateStatus.COMPLETED, outcome.status());
        assertEquals(DiaryStatus.COMPLETED.name(), outcome.diary().getStatus());
        assertFalse(outcome.dreamSectionWritten(), "DREAMS.md 未写入时不得报告完全成功");
        assertTrue(outcome.warning().contains("DREAMS.md"), outcome.warning());
        assertEquals(DailyDiaryService.DreamSectionStatus.FAILED.name(),
                outcome.diary().getDreamSectionStatus());
        assertFalse(outcome.diary().getDreamSectionError().isBlank());

        // 索引里保存的是"文件区段失败"的日记，重新读取仍然看得到
        DailyDiary reloaded = new DailyDiaryStore(workspace.toString()).get(service.today());
        assertNotNull(reloaded);
        assertFalse(reloaded.getTopics().isEmpty());
        assertEquals(DailyDiaryService.DreamSectionStatus.FAILED.name(), reloaded.getDreamSectionStatus());
    }

    @Test
    void retrySyncsBothPlacesIdempotently() throws Exception {
        SessionManager sessions = sessions();
        DailyDiaryService service = service(sessions);
        breakDreamDiaryFile();
        var failed = service.generate(service.today(), true);
        assertFalse(failed.dreamSectionWritten());

        repairDreamDiaryFile();
        DailyDiary synced = service.resyncDreamSection(service.today());

        assertNotNull(synced);
        assertEquals(DailyDiaryService.DreamSectionStatus.WRITTEN.name(), synced.getDreamSectionStatus());
        assertTrue(synced.getDreamSectionError().isBlank());

        // 重试不重新调用模型，且按日期替换：不会重复追加
        String raw = new DreamDiaryStore(workspace.toString()).read();
        assertEquals(1, raw.split("<!-- diary:" + service.today() + ":start -->", -1).length - 1,
                "重试必须按日期替换而不是追加：" + raw);
        assertTrue(raw.contains("部署方案"));

        // 再重试一次仍然只有一份
        service.resyncDreamSection(service.today());
        String again = new DreamDiaryStore(workspace.toString()).read();
        assertEquals(raw, again, "幂等重试不应改变文件内容");
    }

    @Test
    void retryWithoutStructuredDiaryReportsNotFound() {
        DailyDiaryService service = service(sessions());
        assertNull(service.resyncDreamSection("2026-01-01"));
    }

    @Test
    void successfulPersistReportsWrittenSection() {
        DailyDiaryService service = service(sessions());
        var outcome = service.generate(service.today(), true);

        assertTrue(outcome.dreamSectionWritten());
        assertEquals("", outcome.warning());
        assertTrue(new DreamDiaryStore(workspace.toString()).read().contains("部署方案"));
    }

    @Test
    void failedGenerationStillRecordsDreamSectionFailureState() throws Exception {
        SessionManager sessions = sessions();
        DailyDiaryService service = new DailyDiaryService(new MemoryStore(workspace.toString()),
                sessions, null, "test-model", "", new DreamingConfig.Diary());
        breakDreamDiaryFile();

        var outcome = service.generate(service.today(), true);

        assertEquals(DailyDiaryService.GenerateStatus.FAILED, outcome.status());
        // 失败日记同样要如实标注文件区段状态，页面才能显示准确原因
        assertEquals(DailyDiaryService.DreamSectionStatus.FAILED.name(),
                outcome.diary().getDreamSectionStatus());
    }
}
