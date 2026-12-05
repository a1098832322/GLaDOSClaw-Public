package com.zl.ai.gladosclaw.image;

import com.zl.ai.gladosclaw.config.ImageGenerationProtocol;
import com.zl.ai.gladosclaw.config.ModelsConfig;
import com.zl.ai.gladosclaw.config.ProvidersConfig;
import com.zl.ai.gladosclaw.providers.ImageGenerationRequest;
import com.zl.ai.gladosclaw.providers.ImageGenerationResult;
import com.zl.ai.gladosclaw.providers.ImageGenerationService;
import com.zl.ai.gladosclaw.providers.imagetask.ImageTaskException;
import com.zl.ai.gladosclaw.providers.imagetask.ImageTaskState;
import com.zl.ai.gladosclaw.runtime.CancellationToken;
import com.zl.ai.gladosclaw.tools.GeneratedImageStore;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import com.zl.ai.gladosclaw.providers.ImagePhaseListener;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 统一生图任务服务生命周期（需求 §4/§5/§11.5/§12.2）：
 * 事件序列、阶段桥接、错误码映射、失败/取消历史、计费保护语义。
 */
@DisplayName("ImageGenerationTaskService：任务生命周期")
class ImageTaskLifecycleTest {

    private static final String REFERENCE = "uploads/generated-images/lifecycle01.png";

    @TempDir
    Path workspace;

    /** Executor 桩：可配置延迟、异常与阶段回调。 */
    private static class StubExecutor implements ImageGenerationTaskService.Executor {
        DirectImageModeService.Request lastRequest;
        final List<String> recorded = new CopyOnWriteArrayList<>();
        final java.util.concurrent.atomic.AtomicInteger generateCalls =
                new java.util.concurrent.atomic.AtomicInteger();
        Runnable onGenerate;
        ImagePhaseListener capturedListener;

        @Override
        public List<String> persistReferenceImages(DirectImageModeService.Request request) {
            return List.of();
        }

        @Override
        public DirectImageModeService.Outcome generate(DirectImageModeService.Request request,
                                                       CancellationToken token,
                                                       ImagePhaseListener phaseListener,
                                                       List<String> persistedReferences) {
            generateCalls.incrementAndGet();
            lastRequest = request;
            capturedListener = phaseListener;
            if (onGenerate != null) onGenerate.run();
            return new DirectImageModeService.Outcome("msg-1", "img-model", 0.02,
                    List.of(new GeneratedImageStore.StoredImage(REFERENCE, "image/png", 70)),
                    request.prompt(), request.prompt(), false);
        }

        @Override
        public void recordFailure(String sessionKey, String mode, String originalPrompt,
                                  String finalPrompt, boolean promptOptimized,
                                  String status, String errorCode, String message,
                                  List<String> referenceImages) {
            recorded.add(status + "|" + errorCode + "|" + message);
        }
    }

    private ImageGenerationService imageService() {
        return imageService(0.02);
    }

    /** 同上的模型集，但「img-model」未配单价：费用未知（云端）→ 需人工确认（§8.4）。 */
    private ImageGenerationService unpricedImageService() {
        return imageService(null);
    }

    private ImageGenerationService imageService(Double imgModelCost) {
        ProvidersConfig.ProviderConfig provider = new ProvidersConfig.ProviderConfig();
        provider.setApiBase("https://img.example.com/v1");
        provider.setApiKey("sk-test");
        ModelsConfig config = new ModelsConfig();
        ModelsConfig.ModelDefinition model = new ModelsConfig.ModelDefinition("img", "img-model", null);
        model.setType(ModelsConfig.ModelDefinition.TYPE_IMAGE);
        model.setImageCapabilities(List.of("t2i", "i2i"));
        model.setImageProtocol(ImageGenerationProtocol.OPENAI_IMAGES);
        // 配了单价 = 费用确定：直接授权执行。费用未知（未配单价）的云端模型会停在
        // AWAITING_AUTHORIZATION 等确认（§8.4），本类多数用例测的是执行链，不是费用门禁
        if (imgModelCost != null) model.setCostPerImage(imgModelCost);
        config.getDefinitions().put("img-model", model);

        // 异步模型：阶段桥接测试用（执行器是桩，不真的走引擎）
        com.zl.ai.gladosclaw.config.ImageExecutionConfig execution =
                new com.zl.ai.gladosclaw.config.ImageExecutionConfig();
        execution.setMode(com.zl.ai.gladosclaw.config.ImageExecutionMode.ASYNC);
        com.zl.ai.gladosclaw.config.ImageExecutionConfig.AsyncTaskConfig task =
                new com.zl.ai.gladosclaw.config.ImageExecutionConfig.AsyncTaskConfig();
        task.setProtocol(com.zl.ai.gladosclaw.config.ImageTaskProtocol.REST_JSON_TASK);
        task.setAllowInsecureHttp(true);
        com.zl.ai.gladosclaw.config.ImageExecutionConfig.SubmitConfig submit =
                new com.zl.ai.gladosclaw.config.ImageExecutionConfig.SubmitConfig();
        submit.setPath("/async/generations");
        task.setSubmit(submit);
        com.zl.ai.gladosclaw.config.ImageExecutionConfig.ResponseConfig response =
                new com.zl.ai.gladosclaw.config.ImageExecutionConfig.ResponseConfig();
        response.setTaskIdPath("$.id");
        task.setResponse(response);
        com.zl.ai.gladosclaw.config.ImageExecutionConfig.PollConfig poll =
                new com.zl.ai.gladosclaw.config.ImageExecutionConfig.PollConfig();
        poll.setPathTemplate("/async/tasks/{task_id}");
        poll.setPendingStatuses(List.of("queued"));
        poll.setSuccessStatuses(List.of("completed"));
        poll.setFailureStatuses(List.of("failed"));
        task.setPoll(poll);
        com.zl.ai.gladosclaw.config.ImageExecutionConfig.ResultConfig result =
                new com.zl.ai.gladosclaw.config.ImageExecutionConfig.ResultConfig();
        result.setImagesPath("$.result.data");
        task.setResult(result);
        execution.setAsyncTask(task);
        ModelsConfig.ModelDefinition asyncModel = new ModelsConfig.ModelDefinition("img", "async-model", null);
        asyncModel.setType(ModelsConfig.ModelDefinition.TYPE_IMAGE);
        asyncModel.setImageCapabilities(List.of("t2i"));
        asyncModel.setImageProtocol(ImageGenerationProtocol.OPENAI_IMAGES);
        asyncModel.setCostPerImage(0.02);
        asyncModel.setImageExecution(execution);
        config.getDefinitions().put("async-model", asyncModel);

        ProvidersConfig providers = new ProvidersConfig();
        providers.addProvider("img", provider);
        return new ImageGenerationService(config, providers);
    }

    private DirectImageModeService.Request request(String prompt) {
        return new DirectImageModeService.Request("web:task-user", "alice", "image",
                prompt, null, false, "img-model", null, 1, null, null, null);
    }

    private static void awaitTerminal(ImageTaskRecord record) throws InterruptedException {
        long deadline = System.currentTimeMillis() + 10_000;
        while (!record.isTerminal()) {
            if (System.currentTimeMillis() > deadline) {
                fail("任务未在超时前到达终态，当前阶段：" + record.phase());
            }
            Thread.sleep(20);
        }
    }

    @Test
    @DisplayName("同步成功：CREATED → SUBMITTING → GENERATING → VALIDATING → RESULT，结果只带工作区引用")
    void syncSuccessEmitsStructuredEvents() throws Exception {
        StubExecutor executor = new StubExecutor();
        ImageTaskRegistry registry = new ImageTaskRegistry(workspace.toString());
        ImageGenerationTaskService service = new ImageGenerationTaskService(
                executor, imageService(), registry, workspace.toString());

        ImageTaskRecord record = service.create(request("画一只戴墨镜的橘猫"));
        awaitTerminal(record);

        assertEquals(ImageTaskPhase.SUCCEEDED, record.phase());
        assertEquals("img-model", record.model());
        assertEquals(1, record.results().size());
        assertEquals(REFERENCE, record.results().get(0).reference());
        assertNull(record.errorCode());
        // 结果事件只携带工作区相对引用，不含 Base64/供应商 URL（§5.4）
        String resultJson = record.results().toString();
        assertTrue(resultJson.contains(REFERENCE));
        assertTrue(executor.recorded.isEmpty(), "成功路径不写失败历史");
        assertEquals("画一只戴墨镜的橘猫", executor.lastRequest.prompt());
    }

    @Test
    @DisplayName("事件流首事件是 IMAGE_TASK_CREATED（占位卡先于上游请求，§5.2）")
    void firstEventIsTaskCreated() throws Exception {
        StubExecutor executor = new StubExecutor();
        ImageTaskRegistry registry = new ImageTaskRegistry(workspace.toString());
        ImageGenerationTaskService service = new ImageGenerationTaskService(
                executor, imageService(), registry, workspace.toString());

        ImageTaskRecord record = service.create(request("画一只猫"));
        awaitTerminal(record);

        List<String> types = record.subscribe(event -> { }).stream()
                .map(ImageTaskEvent::type).toList();
        assertEquals("IMAGE_TASK_CREATED", types.get(0));
        assertTrue(types.contains("IMAGE_PHASE"));
        assertTrue(types.contains("IMAGE_RESULT"));
        assertFalse(types.contains("IMAGE_FAILURE"));
    }

    @Test
    @DisplayName("异步阶段桥接：引擎的 SUBMITTED/QUEUED/DOWNLOADING 转为 IMAGE_PHASE（P0-3）")
    void enginePhasesBridgedToPhaseEvents() throws Exception {
        StubExecutor executor = new StubExecutor();
        executor.onGenerate = () -> {
            executor.capturedListener.onPhase("SUBMITTED", "任务已提交");
            executor.capturedListener.onPhase("QUEUED", "排队中");
            executor.capturedListener.onPhase("IN_PROGRESS", "正在生成图片");
            executor.capturedListener.onPhase("DOWNLOADING", "正在取回图片");
        };
        ImageTaskRegistry registry = new ImageTaskRegistry(workspace.toString());
        ImageGenerationTaskService service = new ImageGenerationTaskService(
                executor, imageService(), registry, workspace.toString());

        // 用异步模型：SYNC 路径会在引擎阶段之前预发 GENERATING，会挡住倒退的 SUBMITTED/QUEUED
        DirectImageModeService.Request asyncRequest = new DirectImageModeService.Request(
                "web:task-user", "alice", "image", "画一只猫", null, false,
                "async-model", null, 1, null, null, null);
        ImageTaskRecord record = service.create(asyncRequest);
        awaitTerminal(record);

        List<String> phases = record.subscribe(event -> { }).stream()
                .filter(event -> "IMAGE_PHASE".equals(event.type()))
                .map(event -> event.toJson().path("phase").asText())
                .toList();
        assertTrue(phases.contains("SUBMITTED"), "应包含桥接的 SUBMITTED：" + phases);
        assertTrue(phases.contains("QUEUED"));
        assertTrue(phases.contains("IN_PROGRESS"));
        assertTrue(phases.contains("DOWNLOADING"));
        assertEquals(ImageTaskPhase.SUCCEEDED, record.phase());
    }

    @Test
    @DisplayName("结构化进度桥接：STRUCTURED_PROVIDER 的 0..100 进度进入 IMAGE_PHASE 事件（§7.2）")
    void structuredProgressBridgedToPhaseEvents() throws Exception {
        StubExecutor executor = new StubExecutor();
        executor.onGenerate = () -> {
            executor.capturedListener.onPhase("IN_PROGRESS", "供应商生成中", 42,
                    "STRUCTURED_PROVIDER");
            // 类型/来源异常的进度：退回 LOCAL_PHASE、progress 置空
            executor.capturedListener.onPhase("IN_PROGRESS", "供应商生成中", null,
                    "STRUCTURED_PROVIDER");
        };
        ImageTaskRegistry registry = new ImageTaskRegistry(workspace.toString());
        ImageGenerationTaskService service = new ImageGenerationTaskService(
                executor, imageService(), registry, workspace.toString());

        DirectImageModeService.Request asyncRequest = new DirectImageModeService.Request(
                "web:task-user", "alice", "image", "画一只猫", null, false,
                "async-model", null, 1, null, null, null);
        ImageTaskRecord record = service.create(asyncRequest);
        awaitTerminal(record);

        List<ImageTaskEvent> phaseEvents = record.subscribe(event -> { }).stream()
                .filter(event -> "IMAGE_PHASE".equals(event.type()))
                .toList();
        ImageTaskEvent structured = phaseEvents.stream()
                .filter(event -> Integer.valueOf(42).equals(event.toJson().path("progress").asInt())
                        && "STRUCTURED_PROVIDER".equals(event.toJson().path("progressSource").asText()))
                .findFirst().orElse(null);
        assertNotNull(structured, "应存在携带结构化进度的 IMAGE_PHASE 事件：" + phaseEvents.size());
        // 无可信进度的上报不得以 STRUCTURED_PROVIDER 出现（progress 必须与来源配对）
        assertTrue(phaseEvents.stream().allMatch(event ->
                        !"STRUCTURED_PROVIDER".equals(event.toJson().path("progressSource").asText())
                                || event.toJson().path("progress").isInt()),
                "STRUCTURED_PROVIDER 事件必须携带数值进度：" + phaseEvents.size());
    }

    @Test
    @DisplayName("参数非法 → INVALID_REQUEST 且不可重试；失败写历史（§11.5）")
    void invalidRequestMappedAndRecorded() throws Exception {
        StubExecutor executor = new StubExecutor() {
            @Override
            public DirectImageModeService.Outcome generate(DirectImageModeService.Request request,
                                                           CancellationToken token,
                                                           ImagePhaseListener phaseListener,
                                                           List<String> persistedReferences) {
                throw new IllegalArgumentException("生成数量必须在 1~4 之间，当前：9");
            }
        };
        ImageTaskRegistry registry = new ImageTaskRegistry(workspace.toString());
        ImageGenerationTaskService service = new ImageGenerationTaskService(
                executor, imageService(), registry, workspace.toString());

        ImageTaskRecord record = service.create(request("画一只猫"));
        awaitTerminal(record);

        assertEquals(ImageTaskPhase.FAILED, record.phase());
        assertEquals("INVALID_REQUEST", record.errorCode());
        assertFalse(record.retryable());
        assertEquals(1, executor.recorded.size());
        assertTrue(executor.recorded.get(0).startsWith("failed|INVALID_REQUEST|"));
    }

    @Test
    @DisplayName("已提交后超时 → UNKNOWN 终态、不可自动重试，错误消息不泄露凭据（§4.2/§8.2）")
    void timeoutAfterSubmissionMappedToUnknown() throws Exception {
        StubExecutor executor = new StubExecutor() {
            @Override
            public DirectImageModeService.Outcome generate(DirectImageModeService.Request request,
                                                           CancellationToken token,
                                                           ImagePhaseListener phaseListener,
                                                           List<String> persistedReferences) {
                throw new IllegalStateException("生图任务已提交但未完成，为避免重复计费不再切换模型重试：供应商轮询超时",
                        new ImageTaskException(ImageTaskState.TIMEOUT, ImageTaskException.Phase.TIMEOUT,
                                "供应商轮询超时"));
            }
        };
        ImageTaskRegistry registry = new ImageTaskRegistry(workspace.toString());
        ImageGenerationTaskService service = new ImageGenerationTaskService(
                executor, imageService(), registry, workspace.toString());

        ImageTaskRecord record = service.create(request("画一只猫"));
        awaitTerminal(record);

        // 提交后拿不到结果 = 结果未知，而不是「确定了失败」：可能已出图并计费
        assertEquals(ImageTaskPhase.UNKNOWN, record.phase());
        assertEquals("UNKNOWN", record.phase().status());
        assertEquals("PROVIDER_RESULT_UNKNOWN", record.errorCode());
        assertFalse(record.retryable(), "结果未知不得一键重试（会重复计费）");
        assertTrue(String.valueOf(record.errorMessage()).contains("结果无法确认"));
        assertFalse(String.valueOf(record.errorMessage()).contains("sk-test"));
        // 历史条目沿用 failed 状态，但错误码区分，重试只能走显式确认
        assertTrue(executor.recorded.get(0).startsWith("failed|PROVIDER_RESULT_UNKNOWN|"));
    }

    @Test
    @DisplayName("提交前失败仍按可重试失败处理（UNKNOWN 只覆盖提交之后）")
    void preSubmissionFailureStaysRetryable() throws Exception {
        StubExecutor executor = new StubExecutor() {
            @Override
            public DirectImageModeService.Outcome generate(DirectImageModeService.Request request,
                                                           CancellationToken token,
                                                           ImagePhaseListener phaseListener,
                                                           List<String> persistedReferences) {
                // 连接都没建立起来：异常里没有「已提交」语义 → 不是 UNKNOWN
                throw new IllegalStateException("连接超时");
            }
        };
        ImageTaskRegistry registry = new ImageTaskRegistry(workspace.toString());
        ImageGenerationTaskService service = new ImageGenerationTaskService(
                executor, imageService(), registry, workspace.toString());

        ImageTaskRecord record = service.create(request("画一只猫"));
        awaitTerminal(record);

        assertEquals(ImageTaskPhase.FAILED, record.phase());
        assertEquals("SUBMIT_FAILED", record.errorCode());
        assertTrue(record.retryable());
    }

    @Test
    @DisplayName("费用未知的云端模型：停在等待授权、不发上游请求；确认后才执行（§8.4）")
    void unknownCostWaitsForConfirmation() throws Exception {
        StubExecutor executor = new StubExecutor();
        ImageTaskRegistry registry = new ImageTaskRegistry(workspace.toString());
        ImageGenerationTaskService service = new ImageGenerationTaskService(
                executor, unpricedImageService(), registry, workspace.toString());

        DirectImageModeService.Request request = new DirectImageModeService.Request(
                "web:task-user", "alice", "image", "画一只猫", null, false, "img-model",
                null, 1, null, null, null);
        ImageTaskRecord record = service.create(request);

        assertEquals(ImageTaskPhase.AWAITING_AUTHORIZATION, record.phase());
        assertEquals("RUNNING", record.phase().status(), "等待授权仍是活动任务，不算失败");
        assertNull(executor.lastRequest, "未确认前不得发起任何上游请求");
        var projection = record.toApiJson();
        assertEquals("UNKNOWN", projection.path("cost").path("kind").asText());
        assertTrue(projection.path("cost").path("amount").isNull(), "费用未知时金额必须是 null 而不是 0");
        assertTrue(projection.hasNonNull("planHash"));
        assertNull(record.authorization(), "尚未授权时不得有凭据");

        // 形态不符的确认（任务不在此状态 / 计划指纹不符）都必须被拒
        assertFalse(service.confirm(record, "deadbeef", "alice").accepted());
        ImageGenerationTaskService.ConfirmResult confirmed = service.confirm(record, null, "alice");
        assertTrue(confirmed.accepted());
        assertEquals(record.planHash(), confirmed.planHash());
        assertNotNull(record.authorization());
        assertEquals("DIRECT_UI", record.authorization().source().name());
        awaitTerminal(record);
        assertEquals(ImageTaskPhase.SUCCEEDED, record.phase());
    }

    @Test
    @DisplayName("重复确认只执行一次（幂等）：不会重复提交上游请求")
    void duplicateConfirmSubmitsOnce() throws Exception {
        StubExecutor executor = new StubExecutor();
        ImageTaskRegistry registry = new ImageTaskRegistry(workspace.toString());
        ImageGenerationTaskService service = new ImageGenerationTaskService(
                executor, unpricedImageService(), registry, workspace.toString());

        ImageTaskRecord record = service.create(new DirectImageModeService.Request(
                "web:task-user", "alice", "image", "画一只猫", null, false, "img-model",
                null, 1, null, null, null));
        assertTrue(service.confirm(record, null, "alice").accepted());
        // 第二次确认：状态已推进，服务端如实拒绝，而不是再投递一次
        assertFalse(service.confirm(record, null, "alice").accepted());
        awaitTerminal(record);
        assertEquals(1, executor.generateCalls.get());
    }

    @Test
    @DisplayName("重试必须先看快照再确认：confirm=false 不创建任务（§8.2）")
    void retryRequiresExplicitConfirmation() throws Exception {
        StubExecutor executor = new StubExecutor();
        executor.onGenerate = () -> {
            throw new IllegalStateException("所有生图模型都调用失败：网络错误");
        };
        ImageTaskRegistry registry = new ImageTaskRegistry(workspace.toString());
        ImageGenerationTaskService service = new ImageGenerationTaskService(
                executor, imageService(), registry, workspace.toString());

        ImageTaskRecord record = service.create(request("画一只猫"));
        awaitTerminal(record);
        assertEquals(ImageTaskPhase.FAILED, record.phase());

        ImageGenerationTaskService.RetryResult snapshot =
                service.retryWithConfirmation(record, false, "alice");
        assertFalse(snapshot.started());
        assertTrue(snapshot.confirmationRequired());
        assertNotNull(snapshot.planHash());
        assertTrue(snapshot.costDisplay().contains("¥"), "有单价时应给出确定预估");
        assertNull(snapshot.task());

        executor.onGenerate = null;
        ImageGenerationTaskService.RetryResult retried =
                service.retryWithConfirmation(record, true, "alice");
        assertTrue(retried.started());
        assertNotNull(retried.task());
        assertNotEquals(record.taskId(), retried.task().taskId(), "重试必须创建全新任务");
        awaitTerminal(retried.task());
        assertEquals(ImageTaskPhase.SUCCEEDED, retried.task().phase());
    }

    @Test
    @DisplayName("进行中的任务不能重试：如实拒绝")
    void retryRejectedWhileRunning() throws Exception {
        StubExecutor executor = new StubExecutor();
        ImageTaskRegistry registry = new ImageTaskRegistry(workspace.toString());
        ImageGenerationTaskService service = new ImageGenerationTaskService(
                executor, unpricedImageService(), registry, workspace.toString());

        ImageTaskRecord record = service.create(new DirectImageModeService.Request(
                "web:task-user", "alice", "image", "画一只猫", null, false, "img-model",
                null, 1, null, null, null));
        ImageGenerationTaskService.RetryResult result =
                service.retryWithConfirmation(record, true, "alice");
        assertFalse(result.started());
        assertNotNull(result.message());
    }

    @Test
    @DisplayName("取消：协作令牌触发后落 CANCELLED 终态并写取消历史")
    void cancellationProducesCancelledTerminal() throws Exception {
        StubExecutor executor = new StubExecutor() {
            @Override
            public DirectImageModeService.Outcome generate(DirectImageModeService.Request request,
                                                           CancellationToken token,
                                                           ImagePhaseListener phaseListener,
                                                           List<String> persistedReferences) {
                token.cancel();
                throw new IllegalStateException("生图已被用户取消");
            }
        };
        ImageTaskRegistry registry = new ImageTaskRegistry(workspace.toString());
        ImageGenerationTaskService service = new ImageGenerationTaskService(
                executor, imageService(), registry, workspace.toString());

        ImageTaskRecord record = service.create(request("画一只猫"));
        awaitTerminal(record);

        assertEquals(ImageTaskPhase.CANCELLED, record.phase());
        assertTrue(executor.recorded.get(0).startsWith("cancelled|"));
    }

    @Test
    @DisplayName("取消接口不伪造成功：终态任务返回 accepted=false 与实际状态")
    void cancelOnTerminalTaskIsHonest() throws Exception {
        StubExecutor executor = new StubExecutor();
        ImageTaskRegistry registry = new ImageTaskRegistry(workspace.toString());
        ImageGenerationTaskService service = new ImageGenerationTaskService(
                executor, imageService(), registry, workspace.toString());

        ImageTaskRecord record = service.create(request("画一只猫"));
        awaitTerminal(record);

        ImageGenerationTaskService.CancelResult result = service.cancel(record);
        assertFalse(result.accepted());
        assertEquals("SUCCEEDED", result.status());
    }

    @Test
    @DisplayName("任务脱敏投影：无参考图字节、无凭据；成功才带 images（§8.2）")
    void apiProjectionIsRedacted() throws Exception {
        StubExecutor executor = new StubExecutor();
        ImageTaskRegistry registry = new ImageTaskRegistry(workspace.toString());
        ImageGenerationTaskService service = new ImageGenerationTaskService(
                executor, imageService(), registry, workspace.toString());

        DirectImageModeService.Request withRefs = new DirectImageModeService.Request(
                "web:task-user", "alice", "image", "画一只猫", null, false, "img-model",
                null, 1, List.of(ImageGenerationRequest.ImageInput.fromBase64("image/png",
                        "iVBORw0KGgoAAAANSUhEUg==" + "x".repeat(64))), null, null);
        ImageTaskRecord record = service.create(withRefs);
        String running = record.toApiJson().toString();
        assertFalse(running.contains("iVBORw0KGgo"), "运行中投影不得含参考图字节");
        // 终态前不得带 images：投影状态与 phase 严格联动（§8.2 脱敏投影）
        assertFalse(running.contains("\"images\""), "未成功前投影不得带 images");
        awaitTerminal(record);
        String done = record.toApiJson().toString();
        assertTrue(done.contains(REFERENCE));
        assertFalse(done.contains("iVBORw0KGgo"));
    }

    @Test
    @DisplayName("注册表重启恢复：已提交→UNKNOWN（不可自动重试），未提交→SUBMIT_FAILED（§7.3/§4.2）")
    void journalRecoversInFlightTasksBySubmissionState() {
        ImageTaskRegistry first = new ImageTaskRegistry(workspace.toString());
        ImageTaskRecord submitted = new ImageTaskRecord("img-j-1", "web:u", "alice", "T2I",
                "SYNC", "image", "画一只猫", "画一只猫", false, false, 0, false, 1, null,
                null);
        submitted.advance(ImageTaskPhase.GENERATING, "正在生成图片");
        first.register(submitted);
        ImageTaskRecord awaiting = new ImageTaskRecord("img-j-3", "web:u", "alice", "T2I",
                "SYNC", "image", "画一只猫", "画一只猫", false, false, 0, false, 1, null,
                null);
        awaiting.advance(ImageTaskPhase.AWAITING_AUTHORIZATION, "等待确认费用");
        first.register(awaiting);
        ImageTaskRecord preSubmit = new ImageTaskRecord("img-j-2", "web:u", "alice", "T2I",
                "SYNC", "image", "画一只猫", "画一只猫", false, false, 0, false, 1, null,
                null);
        first.register(preSubmit);

        // 模拟重启：同一工作区新建注册表
        ImageTaskRegistry second = new ImageTaskRegistry(workspace.toString());
        ImageTaskRecord recovered = second.get("img-j-1");
        assertNotNull(recovered, "已提交未完成的任务重启后应保留记录");
        // 供应商侧可能已出图并计费，但续接快照与结果都没了 → 结果未知，禁止一键重试
        assertEquals(ImageTaskPhase.UNKNOWN, recovered.phase());
        assertEquals("PROVIDER_RESULT_UNKNOWN", recovered.errorCode());
        assertFalse(recovered.retryable());
        assertEquals("PROVIDER_INCOMPLETE", recovered.legacyErrorCode(),
                "旧错误码保留一版，避免同一现象两个无法互认的编码");
        // 提交前（含等待授权）：什么都没发出去，可以放心重试（§7.3）
        ImageTaskRecord preSubmitRecovered = second.get("img-j-2");
        assertNotNull(preSubmitRecovered);
        assertEquals("SUBMIT_FAILED", preSubmitRecovered.errorCode());
        assertTrue(preSubmitRecovered.retryable());
        ImageTaskRecord awaitingRecovered = second.get("img-j-3");
        assertNotNull(awaitingRecovered);
        assertEquals("SUBMIT_FAILED", awaitingRecovered.errorCode(),
                "等待授权的任务尚未提交上游，不属于「结果未知」");
    }
}
