package com.zl.ai.gladosclaw.image;

import com.zl.ai.gladosclaw.config.ModelsConfig;
import com.zl.ai.gladosclaw.config.ProvidersConfig;
import com.zl.ai.gladosclaw.config.VideoGenerationProtocol;
import com.zl.ai.gladosclaw.providers.ImagePhaseListener;
import com.zl.ai.gladosclaw.providers.VideoGenerationRequest;
import com.zl.ai.gladosclaw.providers.VideoGenerationService;
import com.zl.ai.gladosclaw.providers.imagetask.ImageTaskException;
import com.zl.ai.gladosclaw.providers.imagetask.ImageTaskState;
import com.zl.ai.gladosclaw.runtime.CancellationToken;
import com.zl.ai.gladosclaw.tools.GeneratedVideoStore;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 统一视频任务服务生命周期（需求 VGI-06/07）：
 * 事件序列、阶段桥接（PENDING/RUNNING 归一）、错误码映射、失败/取消、计费保护语义。
 */
@DisplayName("VideoGenerationTaskService：任务生命周期")
class VideoTaskLifecycleTest {

    private static final String REFERENCE = "uploads/generated-videos/lifecycle01.mp4";

    @TempDir
    Path workspace;

    /** Executor 桩：可配置延迟、异常与阶段回调。 */
    private static class StubExecutor implements VideoGenerationTaskService.Executor {
        VideoGenerationRequest lastRequest;
        String lastActor;
        final List<String> recorded = new CopyOnWriteArrayList<>();
        Runnable onGenerate;
        ImagePhaseListener capturedListener;

        @Override
        public VideoGenerationTaskService.Outcome generate(String sessionKey, String actor,
                                                           VideoGenerationRequest request,
                                                           CancellationToken token,
                                                           ImagePhaseListener phaseListener) {
            lastRequest = request;
            lastActor = actor;
            capturedListener = phaseListener;
            if (onGenerate != null) onGenerate.run();
            return new VideoGenerationTaskService.Outcome("vid-model", 0.05,
                    new GeneratedVideoStore.StoredVideo(REFERENCE, "video/mp4", 1024),
                    5, 24);
        }

        @Override
        public void recordFailure(String sessionKey, String operation, String prompt,
                                  String status, String errorCode, String message) {
            recorded.add(status + "|" + errorCode + "|" + message);
        }
    }

    private VideoGenerationService videoService() {
        ProvidersConfig.ProviderConfig provider = new ProvidersConfig.ProviderConfig();
        provider.setApiBase("https://vid.example.com/v1");
        provider.setApiKey("sk-test");
        ModelsConfig config = new ModelsConfig();
        ModelsConfig.ModelDefinition model = new ModelsConfig.ModelDefinition("vid", "vid-model", null);
        model.setType(ModelsConfig.ModelDefinition.TYPE_VIDEO);
        model.setVideoCapabilities(List.of("t2v", "i2v"));
        model.setVideoProtocol(VideoGenerationProtocol.DASHSCOPE_VIDEO);
        config.getDefinitions().put("vid-model", model);
        ProvidersConfig providers = new ProvidersConfig();
        providers.addProvider("vid", provider);
        return new VideoGenerationService(config, providers);
    }

    private VideoGenerationRequest request(String prompt) {
        return new VideoGenerationRequest(prompt);
    }

    private static void awaitTerminal(VideoTaskRecord record) throws InterruptedException {
        long deadline = System.currentTimeMillis() + 10_000;
        while (!record.isTerminal()) {
            if (System.currentTimeMillis() > deadline) {
                fail("任务未在超时前到达终态，当前阶段：" + record.phase());
            }
            Thread.sleep(20);
        }
    }

    @Test
    @DisplayName("同步成功：CREATED → SUBMITTING → VALIDATING → RESULT，结果只带工作区引用")
    void successEmitsStructuredEvents() throws Exception {
        StubExecutor executor = new StubExecutor();
        VideoTaskRegistry registry = new VideoTaskRegistry(workspace.toString());
        VideoGenerationTaskService service = new VideoGenerationTaskService(
                executor, videoService(), registry);

        VideoTaskRecord record = service.create("web:task-user", "alice", request("一段猫咪奔跑的视频"));
        awaitTerminal(record);

        assertEquals(ImageTaskPhase.SUCCEEDED, record.phase());
        assertEquals("vid-model", record.model());
        assertEquals("t2v", record.operation());
        assertEquals(REFERENCE, record.video().reference());
        assertEquals(5, record.durationSeconds());
        assertEquals(0.05, record.cost(), 1e-9);
        assertNull(record.errorCode());
        assertTrue(executor.recorded.isEmpty(), "成功路径不写失败历史");
        assertEquals("alice", executor.lastActor);
        assertEquals("一段猫咪奔跑的视频", executor.lastRequest.getPrompt());
    }

    @Test
    @DisplayName("事件流首事件是 VIDEO_TASK_CREATED（占位卡先于上游请求）")
    void firstEventIsTaskCreated() throws Exception {
        StubExecutor executor = new StubExecutor();
        VideoTaskRegistry registry = new VideoTaskRegistry(workspace.toString());
        VideoGenerationTaskService service = new VideoGenerationTaskService(
                executor, videoService(), registry);

        VideoTaskRecord record = service.create("web:task-user", "alice", request("一段视频"));
        awaitTerminal(record);

        List<String> types = record.subscribe(event -> { }).stream()
                .map(VideoTaskEvent::type).toList();
        assertEquals("VIDEO_TASK_CREATED", types.get(0));
        assertTrue(types.contains("VIDEO_PHASE"));
        assertTrue(types.contains("VIDEO_RESULT"));
        assertFalse(types.contains("VIDEO_FAILURE"));
    }

    @Test
    @DisplayName("异步阶段桥接：供应商 PENDING/RUNNING 归一为 QUEUED/IN_PROGRESS")
    void enginePhasesBridgedToPhaseEvents() throws Exception {
        StubExecutor executor = new StubExecutor();
        executor.onGenerate = () -> {
            executor.capturedListener.onPhase("SUBMITTED", "任务已提交");
            executor.capturedListener.onPhase("PENDING", "任务排队中");
            executor.capturedListener.onPhase("RUNNING", "供应商生成中");
            executor.capturedListener.onPhase("DOWNLOADING", "正在取回视频");
        };
        VideoTaskRegistry registry = new VideoTaskRegistry(workspace.toString());
        VideoGenerationTaskService service = new VideoGenerationTaskService(
                executor, videoService(), registry);

        VideoTaskRecord record = service.create("web:task-user", "alice", request("一段视频"));
        awaitTerminal(record);

        List<String> phases = record.subscribe(event -> { }).stream()
                .filter(event -> "VIDEO_PHASE".equals(event.type()))
                .map(event -> event.toJson().path("phase").asText())
                .toList();
        assertTrue(phases.contains("SUBMITTED"), "应包含桥接的 SUBMITTED：" + phases);
        assertTrue(phases.contains("QUEUED"), "PENDING 应归一为 QUEUED：" + phases);
        assertTrue(phases.contains("IN_PROGRESS"), "RUNNING 应归一为 IN_PROGRESS：" + phases);
        assertTrue(phases.contains("DOWNLOADING"));
        assertEquals(ImageTaskPhase.SUCCEEDED, record.phase());
    }

    @Test
    @DisplayName("参数非法 → INVALID_REQUEST 且不可重试；失败写历史")
    void invalidRequestMappedAndRecorded() throws Exception {
        StubExecutor executor = new StubExecutor() {
            @Override
            public VideoGenerationTaskService.Outcome generate(String sessionKey, String actor,
                                                               VideoGenerationRequest request,
                                                               CancellationToken token,
                                                               ImagePhaseListener phaseListener) {
                throw new IllegalArgumentException("视频时长 duration 必须在 1~60 秒之间，当前 99");
            }
        };
        VideoTaskRegistry registry = new VideoTaskRegistry(workspace.toString());
        VideoGenerationTaskService service = new VideoGenerationTaskService(
                executor, videoService(), registry);

        VideoTaskRecord record = service.create("web:task-user", "alice", request("一段视频"));
        awaitTerminal(record);

        assertEquals(ImageTaskPhase.FAILED, record.phase());
        assertEquals("INVALID_REQUEST", record.errorCode());
        assertFalse(record.retryable());
        assertEquals(1, executor.recorded.size());
        assertTrue(executor.recorded.get(0).startsWith("failed|INVALID_REQUEST|"));
    }

    @Test
    @DisplayName("下载失败 → VIDEO_DOWNLOAD_FAILED，错误消息不泄露凭据")
    void downloadFailureMapped() throws Exception {
        StubExecutor executor = new StubExecutor() {
            @Override
            public VideoGenerationTaskService.Outcome generate(String sessionKey, String actor,
                                                               VideoGenerationRequest request,
                                                               CancellationToken token,
                                                               ImagePhaseListener phaseListener) {
                throw new IllegalStateException("所有视频模型都调用失败：视频下载失败：网络超时",
                        new ImageTaskException(ImageTaskState.DOWNLOAD_FAILED,
                                ImageTaskException.Phase.DOWNLOAD, "视频下载失败：网络超时"));
            }
        };
        VideoTaskRegistry registry = new VideoTaskRegistry(workspace.toString());
        VideoGenerationTaskService service = new VideoGenerationTaskService(
                executor, videoService(), registry);

        VideoTaskRecord record = service.create("web:task-user", "alice", request("一段视频"));
        awaitTerminal(record);

        assertEquals("VIDEO_DOWNLOAD_FAILED", record.errorCode());
        assertFalse(record.retryable());
        assertFalse(String.valueOf(record.errorMessage()).contains("sk-test"));
    }

    @Test
    @DisplayName("取消：协作令牌触发后落 CANCELLED 终态并写取消历史")
    void cancellationProducesCancelledTerminal() throws Exception {
        StubExecutor executor = new StubExecutor() {
            @Override
            public VideoGenerationTaskService.Outcome generate(String sessionKey, String actor,
                                                               VideoGenerationRequest request,
                                                               CancellationToken token,
                                                               ImagePhaseListener phaseListener) {
                token.cancel();
                throw new IllegalStateException("视频生成已被用户取消");
            }
        };
        VideoTaskRegistry registry = new VideoTaskRegistry(workspace.toString());
        VideoGenerationTaskService service = new VideoGenerationTaskService(
                executor, videoService(), registry);

        VideoTaskRecord record = service.create("web:task-user", "alice", request("一段视频"));
        awaitTerminal(record);

        assertEquals(ImageTaskPhase.CANCELLED, record.phase());
        assertTrue(executor.recorded.get(0).startsWith("cancelled|"));
    }

    @Test
    @DisplayName("取消接口不伪造成功：终态任务返回 accepted=false 与实际状态")
    void cancelOnTerminalTaskIsHonest() throws Exception {
        StubExecutor executor = new StubExecutor();
        VideoTaskRegistry registry = new VideoTaskRegistry(workspace.toString());
        VideoGenerationTaskService service = new VideoGenerationTaskService(
                executor, videoService(), registry);

        VideoTaskRecord record = service.create("web:task-user", "alice", request("一段视频"));
        awaitTerminal(record);

        VideoGenerationTaskService.CancelResult result = service.cancel(record);
        assertFalse(result.accepted());
        assertEquals("SUCCEEDED", result.status());
    }

    @Test
    @DisplayName("无视频模型：create 直接 400（不建任务）")
    void noVideoModelRejected() {
        // 模型目录里没有任何 video 模型
        ModelsConfig config = new ModelsConfig();
        ProvidersConfig providers = new ProvidersConfig();
        VideoGenerationService service = new VideoGenerationService(config, providers);
        VideoTaskRegistry registry = new VideoTaskRegistry(workspace.toString());
        VideoGenerationTaskService taskService = new VideoGenerationTaskService(
                new StubExecutor(), service, registry);

        assertThrows(IllegalArgumentException.class,
                () -> taskService.create("web:task-user", "alice", request("一段视频")));
    }

    @Test
    @DisplayName("任务脱敏投影：无视频字节、无凭据；成功才带 video（VGI-06）")
    void apiProjectionIsRedacted() throws Exception {
        StubExecutor executor = new StubExecutor();
        VideoTaskRegistry registry = new VideoTaskRegistry(workspace.toString());
        VideoGenerationTaskService service = new VideoGenerationTaskService(
                executor, videoService(), registry);

        VideoTaskRecord record = service.create("web:task-user", "alice", request("一段视频"));
        String running = record.toApiJson().toString();
        assertFalse(running.contains("base64"), "运行中投影不得含视频字节");
        assertFalse(running.contains("\"video\""), "未成功前投影不得带 video");
        awaitTerminal(record);
        String done = record.toApiJson().toString();
        assertTrue(done.contains(REFERENCE));
        assertFalse(done.contains("sk-test"));
        assertFalse(done.contains("base64"));
    }

    @Test
    @DisplayName("注册表重启恢复：非终态任务按是否已提交区分失败码（VGI-06）")
    void journalRecoversInFlightTasksAsFailed() {
        VideoTaskRegistry first = new VideoTaskRegistry(workspace.toString());
        VideoTaskRecord submitted = new VideoTaskRecord("vid-j-1", "web:u", "alice", "t2v",
                "一段视频", 5, null, null, false, "vid-model", null);
        submitted.advance(ImageTaskPhase.GENERATING, "正在生成视频");
        first.register(submitted);
        VideoTaskRecord preSubmit = new VideoTaskRecord("vid-j-2", "web:u", "alice", "t2v",
                "一段视频", 5, null, null, false, "vid-model", null);
        first.register(preSubmit);

        // 模拟重启：同一工作区新建注册表
        VideoTaskRegistry second = new VideoTaskRegistry(workspace.toString());
        VideoTaskRecord recovered = second.get("vid-j-1");
        assertNotNull(recovered, "已提交未完成的视频任务重启后应保留失败记录");
        assertEquals(ImageTaskPhase.FAILED, recovered.phase());
        assertEquals("UNRECOVERABLE_LEGACY_TASK", recovered.errorCode());
        assertFalse(recovered.retryable());
        // 提交前失败：同样保留记录，但错误码区分
        VideoTaskRecord preSubmitRecovered = second.get("vid-j-2");
        assertNotNull(preSubmitRecovered);
        assertEquals("SUBMIT_FAILED", preSubmitRecovered.errorCode());
        assertFalse(preSubmitRecovered.retryable());
        assertNotNull(new VideoTaskRegistry(workspace.toString()).get("vid-j-1"));
    }

    @Test
    void restartPreservesAmbiguousAdapterSubmissionAcrossTwoRestarts() throws Exception {
        var registry = new VideoTaskRegistry(workspace.toString());
        var record = new VideoTaskRecord("vid-unknown", "web:u", "alice", "t2v",
                "prompt", 5, null, null, false, "vid-model", null);
        registry.register(record);
        record.advance(ImageTaskPhase.SUBMITTING, "正在提交");
        record.setMediaTaskSnapshot(new com.zl.ai.gladosclaw.providers.media.MediaTaskSnapshot());
        registry.appendSubmitted(record);
        for (int restart = 0; restart < 2; restart++) {
            registry = new VideoTaskRegistry(workspace.toString());
            var restored = registry.get("vid-unknown");
            assertNotNull(restored);
            assertEquals("SUBMISSION_UNKNOWN", restored.errorCode());
            assertFalse(restored.retryable());
            assertNotNull(restored.mediaTaskSnapshot());
            assertFalse(restored.toApiJson().path("recoverable").asBoolean());
            registry.appendTerminal(restored);
        }
    }

    @Test
    void submittedIdentitySurvivesRepeatedRestart() throws Exception {
        VideoTaskRegistry registry = new VideoTaskRegistry(workspace.toString());
        VideoTaskRecord record = new VideoTaskRecord("vid-j-3", "web:u", "alice", "t2v",
                "prompt", 5, null, null, false, "vid-model", null);
        registry.register(record);
        record.setProviderSubmission("provider-123", "request-456", "vid-model", 12345);
        registry.appendSubmitted(record);
        for (int i = 0; i < 2; i++) {
            VideoTaskRecord recovered = new VideoTaskRegistry(workspace.toString()).get("vid-j-3");
            assertNotNull(recovered);
            assertEquals("provider-123", recovered.providerTaskId());
            assertEquals("alice", recovered.actor());
            assertFalse(recovered.toApiJson().path("recoverable").asBoolean());
            assertFalse(recovered.retryable());
        }
    }
}
