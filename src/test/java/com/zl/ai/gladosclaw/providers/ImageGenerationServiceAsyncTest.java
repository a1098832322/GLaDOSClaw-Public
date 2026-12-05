package com.zl.ai.gladosclaw.providers;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.zl.ai.gladosclaw.config.ImageExecutionConfig;
import com.zl.ai.gladosclaw.config.ImageGenerationProtocol;
import com.zl.ai.gladosclaw.config.ImageTaskProtocol;
import com.zl.ai.gladosclaw.config.ModelsConfig;
import com.zl.ai.gladosclaw.config.ProvidersConfig;
import com.zl.ai.gladosclaw.providers.imagetask.ImageTaskSpec;
import com.zl.ai.gladosclaw.runtime.CancellationToken;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * ImageGenerationService 的异步分派（需求 §8.1）：async 走任务引擎、
 * 组合校验失败给可操作错误、任务提交后禁止换候选重试、指定模型不回退。
 */
@DisplayName("生图服务异步执行分派")
class ImageGenerationServiceAsyncTest {

    private static ModelsConfig.ModelDefinition imageModel(String name, ImageGenerationProtocol protocol,
                                                           ImageExecutionConfig execution) {
        ModelsConfig.ModelDefinition def = new ModelsConfig.ModelDefinition("p", name, null);
        def.setType(ModelsConfig.ModelDefinition.TYPE_IMAGE);
        def.setImageCapabilities(List.of("t2i"));
        def.setImageProtocol(protocol);
        def.setImageExecution(execution);
        return def;
    }

    private static ProvidersConfig.ProviderConfig provider() {
        ProvidersConfig.ProviderConfig config = new ProvidersConfig.ProviderConfig();
        config.setApiKey("sk-test");
        config.setApiBase("https://api.example.com");
        return config;
    }

    private static ImageExecutionConfig asyncConfig() {
        ImageExecutionConfig config = new ImageExecutionConfig();
        config.setMode(com.zl.ai.gladosclaw.config.ImageExecutionMode.ASYNC);
        ImageExecutionConfig.AsyncTaskConfig task = new ImageExecutionConfig.AsyncTaskConfig();
        task.setProtocol(ImageTaskProtocol.REST_JSON_TASK);
        ImageExecutionConfig.SubmitConfig submit = new ImageExecutionConfig.SubmitConfig();
        submit.setPath("/v1/images/generations");
        task.setSubmit(submit);
        ImageExecutionConfig.ResponseConfig response = new ImageExecutionConfig.ResponseConfig();
        response.setTaskIdPath("$.id");
        task.setResponse(response);
        ImageExecutionConfig.PollConfig poll = new ImageExecutionConfig.PollConfig();
        poll.setPathTemplate("/v1/tasks/{task_id}");
        poll.setPendingStatuses(List.of("queued"));
        poll.setSuccessStatuses(List.of("completed"));
        poll.setFailureStatuses(List.of("failed"));
        task.setPoll(poll);
        ImageExecutionConfig.ResultConfig result = new ImageExecutionConfig.ResultConfig();
        result.setImagesPath("$.data");
        task.setResult(result);
        config.setAsyncTask(task);
        return config;
    }

    private static ImageGenerationService service(ModelsConfig models, ProvidersConfig providers,
                                                  ImageGenerationService.TaskExecutor taskExecutor) {
        // sync 协议执行器用桩：不应在 async 分派中被调用
        return new ImageGenerationService(models, providers,
                (request, definition, providerConfig) -> {
                    throw new AssertionError("async 模型不得走同步协议执行器");
                }, taskExecutor);
    }

    @Test
    @DisplayName("async 模型走任务引擎并注入 async 字段")
    void asyncModelDispatchesToTaskEngine() throws Exception {
        ModelsConfig models = new ModelsConfig();
        models.getDefinitions().put("async-model", imageModel("async-model",
                ImageGenerationProtocol.OPENAI_IMAGES, asyncConfig()));
        ProvidersConfig providers = new ProvidersConfig();
        providers.addProvider("p", provider());

        AtomicInteger calls = new AtomicInteger();
        ImageGenerationService service = service(models, providers, (spec, baseBody, request, token, phaseListener) -> {
            calls.incrementAndGet();
            // 基础请求体来自既有协议构建器（async 字段由引擎在深拷贝上注入，
            // 见 ImageTaskEngineTest 的提交体断言）
            assertEquals(1, baseBody.path("n").asInt());
            assertEquals("async-model", baseBody.path("model").asText());
            assertFalse(baseBody.has("async"), "注入发生在引擎的深拷贝上，不污染原始体");
            assertNotNull(spec.correlationId(), "必须带关联 ID");
            return new ImageGenerationResult(List.of(
                    new ImageGenerationResult.ImageOutput("image/png", "AAA")), "async-model", null);
        });

        ImageGenerationResult result = service.generate(new ImageGenerationRequest("a cat"));
        assertEquals(1, calls.get());
        assertEquals("async-model", result.getModelUsed());
    }

    @Test
    @DisplayName("任务已提交后的失败不切换候选模型（防重复计费）")
    void failureAfterSubmissionDoesNotTryNextCandidate() {
        ModelsConfig models = new ModelsConfig();
        models.getDefinitions().put("async-a", imageModel("async-a",
                ImageGenerationProtocol.OPENAI_IMAGES, asyncConfig()));
        models.getDefinitions().put("async-b", imageModel("async-b",
                ImageGenerationProtocol.OPENAI_IMAGES, asyncConfig()));
        ProvidersConfig providers = new ProvidersConfig();
        providers.addProvider("p", provider());

        AtomicInteger submitAttempts = new AtomicInteger();
        ImageGenerationService service = service(models, providers, (spec, baseBody, request, token, phaseListener) -> {
            submitAttempts.incrementAndGet();
            throw new com.zl.ai.gladosclaw.providers.imagetask.ImageTaskException(
                    com.zl.ai.gladosclaw.providers.imagetask.ImageTaskState.TASK_FAILED,
                    com.zl.ai.gladosclaw.providers.imagetask.ImageTaskException.Phase.TASK,
                    "生图任务失败：供应商错误");
        });

        IllegalStateException e = assertThrows(IllegalStateException.class,
                () -> service.generate(new ImageGenerationRequest("a cat")));
        assertTrue(e.getMessage().contains("不再切换模型"), e.getMessage());
        assertEquals(1, submitAttempts.get(), "自动选型下也不得提交第二个任务");
    }

    @Test
    @DisplayName("提交前失败仍可尝试下一个候选")
    void failureBeforeSubmissionTriesNextCandidate() {
        ModelsConfig models = new ModelsConfig();
        models.getDefinitions().put("async-a", imageModel("async-a",
                ImageGenerationProtocol.OPENAI_IMAGES, asyncConfig()));
        models.getDefinitions().put("async-b", imageModel("async-b",
                ImageGenerationProtocol.OPENAI_IMAGES, asyncConfig()));
        ProvidersConfig providers = new ProvidersConfig();
        providers.addProvider("p", provider());

        AtomicInteger attempts = new AtomicInteger();
        ImageGenerationService service = service(models, providers, (spec, baseBody, request, token, phaseListener) -> {
            if (attempts.incrementAndGet() == 1) {
                throw new com.zl.ai.gladosclaw.providers.imagetask.ImageTaskException(
                        com.zl.ai.gladosclaw.providers.imagetask.ImageTaskState.SUBMIT_FAILED,
                        com.zl.ai.gladosclaw.providers.imagetask.ImageTaskException.Phase.SUBMIT,
                        "任务提交失败：连接被拒");
            }
            return new ImageGenerationResult(List.of(
                    new ImageGenerationResult.ImageOutput("image/png", "AAA")), "async-b", null);
        });
        ImageGenerationResult result = service.generate(new ImageGenerationRequest("a cat"));
        assertEquals(2, attempts.get());
        assertEquals("async-b", result.getModelUsed());
    }

    @Test
    @DisplayName("不兼容组合在执行前给出明确错误，不静默转模式")
    void incompatibleCombinationFailsWithActionableError() {
        ModelsConfig models = new ModelsConfig();
        // dashscope 协议 + async：组合违规
        models.getDefinitions().put("bad-model", imageModel("bad-model",
                ImageGenerationProtocol.DASHSCOPE, asyncConfig()));
        ProvidersConfig providers = new ProvidersConfig();
        providers.addProvider("p", provider());

        ImageGenerationService service = service(models, providers, (spec, baseBody, request, token, phaseListener) -> {
            throw new AssertionError("组合违规不得进入任务引擎");
        });
        IllegalStateException e = assertThrows(IllegalStateException.class,
                () -> service.generate(new ImageGenerationRequest("a cat")));
        assertTrue(e.getMessage().contains("openai_images"), e.getMessage());
    }

    @Test
    @DisplayName("openai_images 的 async 图生图把参考图作为 data URL 放进 JSON 提交体")
    void asyncI2iCarriesReferenceImagesInJsonBody() {
        ModelsConfig models = new ModelsConfig();
        ModelsConfig.ModelDefinition def = imageModel("async-model",
                ImageGenerationProtocol.OPENAI_IMAGES, asyncConfig());
        def.setImageCapabilities(List.of("t2i", "i2i"));
        models.getDefinitions().put("async-model", def);
        ProvidersConfig providers = new ProvidersConfig();
        providers.addProvider("p", provider());

        // 捕获进入任务引擎的基础提交体：参考图必须以 image 数组的 data URL 形态出现，
        // 否则服务端只收到 prompt，退化成纯文生图（RightCode 改图失效的根因）
        java.util.concurrent.atomic.AtomicReference<com.fasterxml.jackson.databind.node.ObjectNode> seen =
                new java.util.concurrent.atomic.AtomicReference<>();
        ImageGenerationService service = service(models, providers, (spec, baseBody, request, token, phaseListener) -> {
            seen.set(baseBody.deepCopy());
            return new com.zl.ai.gladosclaw.providers.ImageGenerationResult(
                    List.of(new com.zl.ai.gladosclaw.providers.ImageGenerationResult.ImageOutput(
                            "image/png", "AAAA")), "async-model", null);
        });
        ImageGenerationRequest request = new ImageGenerationRequest("edit this");
        request.setReferenceImages(List.of(ImageGenerationRequest.ImageInput.fromBase64("image/png", "x")));
        service.generate(request);

        com.fasterxml.jackson.databind.node.ObjectNode body = seen.get();
        assertNotNull(body, "请求必须进入异步任务引擎");
        var refs = body.path("image");
        assertTrue(refs.isArray() && !refs.isEmpty(), "异步提交体必须携带参考图: " + body);
        assertTrue(refs.get(0).asText().startsWith("data:image/png;base64,"),
                "参考图必须是 data URL: " + refs.get(0).asText());
    }

    @Test
    @DisplayName("不支持异步图生图的协议仍被明确拒绝")
    void asyncI2iRejectedForUnsupportedProtocol() {
        ModelsConfig models = new ModelsConfig();
        ModelsConfig.ModelDefinition def = imageModel("async-model",
                ImageGenerationProtocol.COMFYUI, asyncConfig());
        def.setImageCapabilities(List.of("t2i", "i2i"));
        models.getDefinitions().put("async-model", def);
        ProvidersConfig providers = new ProvidersConfig();
        providers.addProvider("p", provider());

        ImageGenerationService service = service(models, providers, (spec, baseBody, request, token, phaseListener) -> {
            throw new AssertionError("i2i 不得进入任务引擎");
        });
        ImageGenerationRequest request = new ImageGenerationRequest("edit this");
        request.setReferenceImages(List.of(ImageGenerationRequest.ImageInput.fromBase64("image/png", "x")));
        IllegalStateException e = assertThrows(IllegalStateException.class,
                () -> service.generate(request));
        // COMFYUI 在保存期组合校验就被拒绝（早于图生图检查），提示指向协议不支持异步
        assertTrue(e.getMessage().contains("异步") || e.getMessage().contains("图生图"), e.getMessage());
    }

    @Test
    @DisplayName("sync 模型仍走既有协议执行器，且取消令牌向后兼容")
    void syncModelStillUsesProtocolExecutor() {
        ModelsConfig models = new ModelsConfig();
        models.getDefinitions().put("sync-model", imageModel("sync-model",
                ImageGenerationProtocol.OPENAI_IMAGES, null));
        ProvidersConfig providers = new ProvidersConfig();
        providers.addProvider("p", provider());

        ImageGenerationService service = new ImageGenerationService(models, providers,
                (request, definition, providerConfig) ->
                        new ImageGenerationResult(List.of(
                                new ImageGenerationResult.ImageOutput("image/png", "AAA")),
                                "sync-model", null),
                (spec, baseBody, request, token, phaseListener) -> {
                    throw new AssertionError("sync 模型不得走任务引擎");
                });
        ImageGenerationResult result = service.generate(new ImageGenerationRequest("a cat"),
                new CancellationToken());
        assertEquals("sync-model", result.getModelUsed());
    }
}
