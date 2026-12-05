package com.zl.ai.gladosclaw.config;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.zl.ai.gladosclaw.providers.imagetask.ImageTaskLimits;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * image_execution 配置（需求 §6.1/§6.2）：缺省 sync、snake_case 往返、
 * 结构校验与协议/模式组合矩阵。
 */
@DisplayName("生图执行模式与异步任务配置")
class ImageExecutionConfigTest {

    private final ObjectMapper mapper = new ObjectMapper();

    // ==================== 兼容与序列化 ====================

    @Test
    void missingImageExecutionMeansSyncAndOldConfigIsUntouched() throws Exception {
        ModelsConfig config = mapper.readValue("""
                {"definitions":{"legacy":{"provider":"p","model":"m","type":"image",
                  "image_protocol":"openai_images"}}}""", ModelsConfig.class);
        ModelsConfig.ModelDefinition def = config.getDefinitions().get("legacy");
        assertNull(def.getImageExecution(), "缺字段必须是 null（区分未配置）");
        assertEquals(ImageExecutionMode.SYNC, def.getExecutionMode());
        assertFalse(def.isAsyncExecution());
        assertTrue(def.imageExecutionViolation().isEmpty(), "旧配置零校验错误");
    }

    @Test
    void snakeCaseRoundTripPreservesAsyncConfig() throws Exception {
        String json = """
                {"mode":"async","async_task":{"protocol":"rest_json_task",
                  "submit":{"method":"POST","path":"/v1/images/generations",
                    "add_json_fields":{"async":true}},
                  "response":{"task_id_path":"$.id","poll_url_path":"$.poll_url"},
                  "poll":{"method":"GET","path_template":"/v1/images/tasks/{task_id}",
                    "interval_ms":3000,"timeout_ms":300000,"max_attempts":100,
                    "pending_statuses":["queued","in_progress"],
                    "success_statuses":["completed"],"failure_statuses":["failed"]},
                  "result":{"images_path":"$.result.data","expires_at_path":"$.expires_at",
                    "error_path":"$.error.message"}}}""";
        ImageExecutionConfig config = mapper.readValue(json, ImageExecutionConfig.class);
        assertTrue(config.isAsync());
        assertEquals(ImageTaskProtocol.REST_JSON_TASK, config.getAsyncTask().getProtocol());
        assertTrue(config.getAsyncTask().getSubmit().getAddJsonFields().get("async").asBoolean());
        assertEquals("$.poll_url", config.getAsyncTask().getResponse().getPollUrlPath());
        assertEquals(3000L, config.getAsyncTask().getPoll().getIntervalMs());
        // 序列化回 snake_case 线值
        String written = mapper.writeValueAsString(config);
        assertTrue(written.contains("\"async_task\""), written);
        assertTrue(written.contains("\"task_id_path\""), written);
        assertTrue(written.contains("\"rest_json_task\""), written);
        assertTrue(written.contains("\"async\""), written);
        // 往返再读入等价
        ImageExecutionConfig reparsed = mapper.readValue(written, ImageExecutionConfig.class);
        assertEquals(config, reparsed);
    }

    @Test
    void unknownModeAndProtocolAreRejectedNotSilentlyDowngraded() {
        // @JsonCreator 抛出的 IllegalArgumentException 会被 Jackson 包装后继续拒绝加载
        assertThrows(com.fasterxml.jackson.databind.JsonMappingException.class,
                () -> mapper.readValue("{\"mode\":\"auto\"}", ImageExecutionConfig.class),
                "未知 mode 必须拒绝（需求 §10.5）");
        ImageExecutionConfig config = new ImageExecutionConfig();
        config.setMode(ImageExecutionMode.ASYNC);
        ImageExecutionConfig.AsyncTaskConfig task = new ImageExecutionConfig.AsyncTaskConfig();
        task.setProtocol(null);
        config.setAsyncTask(task);
        assertTrue(config.validate().orElse("").contains("protocol"),
                "缺 protocol 必须给可操作错误");
    }

    // ==================== 结构校验 ====================

    private ImageExecutionConfig validAsync() {
        ImageExecutionConfig config = new ImageExecutionConfig();
        config.setMode(ImageExecutionMode.ASYNC);
        ImageExecutionConfig.AsyncTaskConfig task = new ImageExecutionConfig.AsyncTaskConfig();
        task.setProtocol(ImageTaskProtocol.REST_JSON_TASK);
        ImageExecutionConfig.SubmitConfig submit = new ImageExecutionConfig.SubmitConfig();
        submit.setPath("/v1/images/generations");
        submit.setAddJsonFields(Map.of("async", com.fasterxml.jackson.databind.node.BooleanNode.TRUE));
        task.setSubmit(submit);
        ImageExecutionConfig.ResponseConfig response = new ImageExecutionConfig.ResponseConfig();
        response.setTaskIdPath("$.id");
        response.setPollUrlPath("$.poll_url");
        task.setResponse(response);
        ImageExecutionConfig.PollConfig poll = new ImageExecutionConfig.PollConfig();
        poll.setPathTemplate("/v1/images/tasks/{task_id}");
        poll.setPendingStatuses(List.of("queued", "in_progress"));
        poll.setSuccessStatuses(List.of("completed"));
        poll.setFailureStatuses(List.of("failed"));
        task.setPoll(poll);
        ImageExecutionConfig.ResultConfig result = new ImageExecutionConfig.ResultConfig();
        result.setImagesPath("$.result.data");
        task.setResult(result);
        config.setAsyncTask(task);
        return config;
    }

    @Test
    void validAsyncConfigPassesValidation() {
        assertTrue(validAsync().validate().isEmpty());
    }

    @Test
    void extraAllowedHostsSupportsControlledSubdomainWildcard() {
        ImageExecutionConfig config = validAsync();
        config.getAsyncTask().setExtraAllowedHosts(List.of("*.aliyuncs.com"));
        assertTrue(config.validate().isEmpty());

        config.getAsyncTask().setExtraAllowedHosts(List.of("*"));
        assertTrue(config.validate().orElse("").contains("通配符"));

        config.getAsyncTask().setExtraAllowedHosts(List.of("aliyuncs.*.com"));
        assertTrue(config.validate().orElse("").contains("通配符"));

        config.getAsyncTask().setExtraAllowedHosts(List.of("*.com"));
        assertTrue(config.validate().orElse("").contains("至少两段"));
    }

    @Test
    void progressPathIsOptionalButMustBeAValidFieldPath() throws Exception {
        // 需求 §7.2：缺省不解析任何百分比；配置了就必须是受限点路径
        ImageExecutionConfig config = validAsync();
        config.getAsyncTask().getPoll().setProgressPath("$.progress");
        assertTrue(config.validate().isEmpty());

        config.getAsyncTask().getPoll().setProgressPath("$.items[*].progress");
        assertTrue(config.validate().orElse("").contains("progress_path"),
                "下标/通配符路径必须被拒绝，而不是在轮询时静默失效");

        // snake_case 往返：progress_path 随配置持久化
        config.getAsyncTask().getPoll().setProgressPath("$.data.progress");
        String json = new com.fasterxml.jackson.databind.ObjectMapper().writeValueAsString(config);
        assertTrue(json.contains("\"progress_path\":\"$.data.progress\""), json);
    }

    @Test
    void syncModeMustNotCarryAsyncTask() {
        ImageExecutionConfig config = validAsync();
        config.setMode(ImageExecutionMode.SYNC);
        assertTrue(config.validate().orElse("").contains("不得配置 async_task"));
    }

    @Test
    void asyncRequiresCompleteTaskSections() {
        ImageExecutionConfig config = new ImageExecutionConfig();
        config.setMode(ImageExecutionMode.ASYNC);
        assertTrue(config.validate().orElse("").contains("async_task"));
        config.setAsyncTask(new ImageExecutionConfig.AsyncTaskConfig());
        assertTrue(config.validate().orElse("").contains("protocol"));
    }

    @Test
    void rejectsBadPathsTemplatesAndOverlappingStatuses() {
        ImageExecutionConfig config = validAsync();
        config.getAsyncTask().getResponse().setTaskIdPath("$.a[*]");
        assertTrue(config.validate().orElse("").contains("task_id_path"));

        config = validAsync();
        config.getAsyncTask().getResponse().setTaskIdPath("id");
        assertTrue(config.validate().orElse("").contains("task_id_path"));

        config = validAsync();
        config.getAsyncTask().getPoll().setPathTemplate("/x/{evil}");
        assertTrue(config.validate().orElse("").contains("path_template"));

        config = validAsync();
        config.getAsyncTask().getPoll().setPendingStatuses(List.of("completed"));
        assertTrue(config.validate().orElse("").contains("重叠"), "状态集合互斥（需求 §6.2）");

        config = validAsync();
        config.getAsyncTask().getPoll().setSuccessStatuses(List.of());
        assertTrue(config.validate().orElse("").contains("success_statuses"));

        config = validAsync();
        config.getAsyncTask().getResult().setImagesPath("$.data[*]");
        assertTrue(config.validate().orElse("").contains("images_path"));
    }

    @Test
    void asyncAndStreamFieldsAreMutuallyExclusive() {
        ImageExecutionConfig config = validAsync();
        config.getAsyncTask().getSubmit().setAddJsonFields(Map.of(
                "async", com.fasterxml.jackson.databind.node.BooleanNode.TRUE,
                "stream", com.fasterxml.jackson.databind.node.BooleanNode.TRUE));
        assertTrue(config.validate().orElse("").contains("stream"), "需求 §6.2 互斥约束");
    }

    @Test
    void submitAndPollMethodsAreWhitelisted() {
        ImageExecutionConfig config = validAsync();
        config.getAsyncTask().getSubmit().setMethod("PUT");
        assertTrue(config.validate().orElse("").contains("submit.method"));
        config = validAsync();
        config.getAsyncTask().getPoll().setMethod("POST");
        assertTrue(config.validate().orElse("").contains("poll.method"));
    }

    // ==================== 组合矩阵（需求 §6.1） ====================

    private ModelsConfig.ModelDefinition imageModel(ImageGenerationProtocol protocol,
                                                    ImageExecutionConfig execution) {
        ModelsConfig.ModelDefinition def = new ModelsConfig.ModelDefinition("p", "m", null);
        def.setType(ModelsConfig.ModelDefinition.TYPE_IMAGE);
        def.setImageProtocol(protocol);
        def.setImageExecution(execution);
        return def;
    }

    @Test
    void combinationMatrixIsEnforcedAtSaveTime() {
        // openai_images + async：唯一允许的异步组合
        assertTrue(imageModel(ImageGenerationProtocol.OPENAI_IMAGES, validAsync())
                .imageExecutionViolation().isEmpty());
        // openai_images + sync：现状
        assertTrue(imageModel(ImageGenerationProtocol.OPENAI_IMAGES, null)
                .imageExecutionViolation().isEmpty());
        // 其他协议 + async：拒绝（DashScope/ComfyUI 协议内轮询保持现状，不迁移）
        for (ImageGenerationProtocol protocol : new ImageGenerationProtocol[]{
                ImageGenerationProtocol.VOLC_SEEDREAM, ImageGenerationProtocol.DASHSCOPE,
                ImageGenerationProtocol.SD_WEBUI, ImageGenerationProtocol.COMFYUI}) {
            String error = imageModel(protocol, validAsync()).imageExecutionViolation().orElseThrow();
            assertTrue(error.contains("openai_images"), protocol + "：" + error);
        }
        // google_generate_content + async：允许（RightCode 的 nano-banana 系列走
        // generateContent 单端点，参考图以 inline_data 跟随文本，没有独立编辑端点）
        assertTrue(imageModel(ImageGenerationProtocol.GOOGLE_GENERATE_CONTENT, validAsync())
                .imageExecutionViolation().isEmpty());
        // 文本模型配置 image_execution：拒绝
        ModelsConfig.ModelDefinition text = new ModelsConfig.ModelDefinition("p", "m", null);
        text.setImageExecution(validAsync());
        assertTrue(text.imageExecutionViolation().orElse("").contains("图像模型"));
        // 结构错误冒泡：task_id 缺失
        ImageExecutionConfig broken = validAsync();
        broken.getAsyncTask().getResponse().setTaskIdPath(null);
        assertTrue(imageModel(ImageGenerationProtocol.OPENAI_IMAGES, broken)
                .imageExecutionViolation().orElse("").contains("task_id_path"));
    }

    @Test
    void limitsAreClampedServerSide() {
        assertEquals(ImageTaskLimits.DEFAULT_INTERVAL_MS,
                ImageTaskLimits.clampIntervalMs(null));
        assertEquals(ImageTaskLimits.MIN_INTERVAL_MS + 100,
                ImageTaskLimits.clampIntervalMs(ImageTaskLimits.MIN_INTERVAL_MS + 100));
        assertEquals(ImageTaskLimits.MAX_INTERVAL_MS, ImageTaskLimits.clampIntervalMs(999_999L));
        assertEquals(ImageTaskLimits.MAX_TIMEOUT_MS, ImageTaskLimits.clampTimeoutMs(86_400_000L));
        assertEquals(ImageTaskLimits.DEFAULT_TIMEOUT_MS, ImageTaskLimits.clampTimeoutMs(null));
        assertEquals(1, ImageTaskLimits.clampMaxAttempts(-5));
        assertEquals(ImageTaskLimits.MAX_ATTEMPTS, ImageTaskLimits.clampMaxAttempts(1_000_000));
    }
}
