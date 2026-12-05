package com.zl.ai.gladosclaw.config;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.zl.ai.gladosclaw.providers.imagetask.JsonFieldPath;
import com.zl.ai.gladosclaw.providers.imagetask.PollUrlTemplate;
import com.zl.ai.gladosclaw.security.AllowedHostPattern;
import lombok.Data;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * 图片模型的执行模式与异步任务配置（需求 §6）。
 *
 * <p>归属 {@link ModelsConfig.ModelDefinition}，{@code null} 表示未配置 = 同步模式，
 * 旧配置零迁移。结构校验集中在 {@link #validate()}：路径格式、模板占位符、状态
 * 集合互斥、method 白名单、互斥字段、数值硬钳制。需要模型协议上下文的组合校验
 * （async+非 openai_images 等）在 {@code ModelDefinition.imageExecutionViolation()}，
 * 因为只有那里能同时看到 {@code image_protocol} 与 {@code type}。</p>
 */
@Data
public class ImageExecutionConfig {

    /** 执行模式；缺省 sync（Jackson 不为缺失字段调 setter，保留字段默认值）。 */
    @JsonProperty("mode")
    private ImageExecutionMode mode = ImageExecutionMode.SYNC;

    /** 异步任务配置；sync 模式下必须为 null。 */
    @JsonProperty("async_task")
    private AsyncTaskConfig asyncTask;

    /** 是否异步模式；派生值，不参与 JSON 序列化。 */
    @JsonIgnore
    public boolean isAsync() {
        return mode == ImageExecutionMode.ASYNC;
    }

    /**
     * 结构校验。
     *
     * @return 空表示通过；非空为可直接展示给管理员的中文错误描述
     */
    @JsonIgnore
    public Optional<String> validate() {
        if (mode == null) {
            return Optional.of("image_execution.mode 不能为空，只允许 sync 或 async");
        }
        if (!isAsync()) {
            if (asyncTask != null) {
                return Optional.of("同步模式（mode=sync）不得配置 async_task；如需异步请把 mode 改为 async");
            }
            return Optional.empty();
        }
        if (asyncTask == null) {
            return Optional.of("异步模式（mode=async）必须配置完整的 async_task");
        }
        return asyncTask.validate();
    }

    /**
     * 异步任务配置（需求 §6.2）。字段路径与模板的具体解析规则见
     * {@link JsonFieldPath} / {@link PollUrlTemplate}。
     */
    @Data
    public static class AsyncTaskConfig {

        /** 任务协议；首期仅 rest_json_task。 */
        @JsonProperty("protocol")
        private ImageTaskProtocol protocol;

        /** 提交请求配置。 */
        @JsonProperty("submit")
        private SubmitConfig submit;

        /** 提交响应解析配置。 */
        @JsonProperty("response")
        private ResponseConfig response;

        /** 轮询配置。 */
        @JsonProperty("poll")
        private PollConfig poll;

        /** 完成结果提取配置。 */
        @JsonProperty("result")
        private ResultConfig result;

        /**
         * 是否允许 HTTP（非 TLS）轮询/下载。默认 false；仅限用户显式启用的
         * 本机/受信内网图片 Provider 场景（需求 §9.1.2），云 Provider 不得开启。
         */
        @JsonProperty("allow_insecure_http")
        private boolean allowInsecureHttp;

        /** 额外允许的轮询/图片 CDN 主机（apiBase 与 poll_base_url 之外的白名单）。 */
        @JsonProperty("extra_allowed_hosts")
        private List<String> extraAllowedHosts = new ArrayList<>();

        @JsonIgnore
        Optional<String> validate() {
            if (protocol == null) {
                return Optional.of("async_task.protocol 不能为空，首期仅支持 rest_json_task");
            }
            if (submit == null) {
                return Optional.of("async_task.submit 不能为空");
            }
            Optional<String> submitError = submit.validate();
            if (submitError.isPresent()) return submitError;
            if (response == null) {
                return Optional.of("async_task.response 不能为空");
            }
            Optional<String> responseError = response.validate();
            if (responseError.isPresent()) return responseError;
            if (poll == null) {
                return Optional.of("async_task.poll 不能为空");
            }
            Optional<String> pollError = poll.validate();
            if (pollError.isPresent()) return pollError;
            if (result == null) {
                return Optional.of("async_task.result 不能为空");
            }
            Optional<String> resultError = result.validate();
            if (resultError.isPresent()) return resultError;
            int hostIndex = 0;
            for (String host : extraAllowedHosts == null ? List.<String>of() : extraAllowedHosts) {
                if (host == null || host.isBlank()) {
                    return Optional.of("extra_allowed_hosts 不得包含空项");
                }
                Optional<String> patternError = AllowedHostPattern.validate(host);
                if (patternError.isPresent()) {
                    return Optional.of("extra_allowed_hosts 第 " + (hostIndex + 1) + " 项不合法："
                            + patternError.get());
                }
                hostIndex++;
            }
            return Optional.empty();
        }
    }

    /** 提交请求配置（需求 §6.2「提交请求」）。 */
    @Data
    public static class SubmitConfig {

        /** HTTP method；首期仅 POST。 */
        @JsonProperty("method")
        private String method = "POST";

        /** 提交路径：相对 Provider api_base，或显式 http(s) 绝对 URL。 */
        @JsonProperty("path")
        private String path;

        /**
         * 图生图专用提交路径（可选）。缺省沿用 {@link #path}。
         *
         * <p>OpenAI Images 形态把文生图与图生图拆成两个端点
         * （{@code /images/generations} 与 {@code /images/edits}），而
         * {@link #path} 只能写一个；两者共用一个路径必然有一侧 404。</p>
         */
        @JsonProperty("i2i_path")
        private String i2iPath;

        /**
         * 注入提交 JSON 的固定字段（如 {@code async: true}）。键必须是合法 JSON
         * 字段名；注入 {@code async} 与 {@code stream} 互斥（需求 §6.2）。
         */
        @JsonProperty("add_json_fields")
        private Map<String, com.fasterxml.jackson.databind.JsonNode> addJsonFields;

        /** 提交请求额外请求头（如 DashScope 异步的 {@code X-DashScope-Async: enable}），仅作用于提交请求。 */
        @JsonProperty("add_headers")
        private Map<String, String> addHeaders;

        @JsonIgnore
        Optional<String> validate() {
            String normalized = method == null ? "" : method.trim().toUpperCase(Locale.ROOT);
            if (!"POST".equals(normalized)) {
                return Optional.of("submit.method 首期仅支持 POST，当前：" + method);
            }
            if (path == null || path.isBlank()) {
                return Optional.of("submit.path 不能为空");
            }
            if (i2iPath != null && i2iPath.isBlank()) {
                return Optional.of("submit.i2i_path 不得为空字符串；不需要请直接省略该字段");
            }
            if (addJsonFields != null) {
                boolean hasAsync = addJsonFields.containsKey("async");
                boolean hasStream = addJsonFields.containsKey("stream");
                if (hasAsync && hasStream) {
                    return Optional.of("add_json_fields 不允许同时注入 async 与 stream（互斥，需求 §6.2）");
                }
            }
            if (addHeaders != null) {
                for (String name : addHeaders.keySet()) {
                    if (name == null || name.isBlank() || name.indexOf('\r') >= 0 || name.indexOf('\n') >= 0) {
                        return Optional.of("submit.add_headers 包含非法请求头名");
                    }
                }
            }
            return Optional.empty();
        }

        /** 归一化后的 method（大写）。 */
        @JsonIgnore
        public String normalizedMethod() {
            return method == null ? "POST" : method.trim().toUpperCase(Locale.ROOT);
        }

        /**
         * 本次请求实际应提交到的路径：图生图且配置了 {@link #i2iPath} 时用它，
         * 否则回退到 {@link #path}。空值统一回退，避免调用方各自判空。
         */
        @JsonIgnore
        public String effectivePath(boolean imageToImage) {
            if (imageToImage && i2iPath != null && !i2iPath.isBlank()) {
                return i2iPath.trim();
            }
            return path;
        }
    }

    /** 提交响应解析配置。 */
    @Data
    public static class ResponseConfig {

        /** 任务 ID 字段路径（必填），如 {@code $.id}、{@code $.task_id}。 */
        @JsonProperty("task_id_path")
        private String taskIdPath;

        /** 轮询 URL 字段路径（可选），如 CCTQ 的 {@code $.poll_url}。 */
        @JsonProperty("poll_url_path")
        private String pollUrlPath;

        /** 状态字段路径；提交响应与轮询响应共用，缺省 {@code $.status}。 */
        @JsonProperty("pending_status_path")
        private String pendingStatusPath = "$.status";

        @JsonIgnore
        Optional<String> validate() {
            try {
                if (taskIdPath == null || taskIdPath.isBlank()) {
                    return Optional.of("response.task_id_path 不能为空（需求 §6.2：未取得 task ID 按提交失败处理）");
                }
                JsonFieldPath.parse(taskIdPath);
            } catch (IllegalArgumentException e) {
                return Optional.of("response.task_id_path 不合法：" + e.getMessage());
            }
            if (pollUrlPath != null && !pollUrlPath.isBlank()) {
                try {
                    JsonFieldPath.parse(pollUrlPath);
                } catch (IllegalArgumentException e) {
                    return Optional.of("response.poll_url_path 不合法：" + e.getMessage());
                }
            }
            try {
                JsonFieldPath.parse(pendingStatusPath == null || pendingStatusPath.isBlank()
                        ? "$.status" : pendingStatusPath);
            } catch (IllegalArgumentException e) {
                return Optional.of("response.pending_status_path 不合法：" + e.getMessage());
            }
            return Optional.empty();
        }

        /** 实际生效的状态字段路径（空值回退 $.status）。 */
        @JsonIgnore
        public String effectiveStatusPath() {
            return pendingStatusPath == null || pendingStatusPath.isBlank() ? "$.status" : pendingStatusPath;
        }
    }

    /** 轮询配置（需求 §6.2「轮询请求」/ §9.3 资源上限）。 */
    @Data
    public static class PollConfig {

        /** HTTP method；首期仅 GET。 */
        @JsonProperty("method")
        private String method = "GET";

        /**
         * 轮询地址模板，占位符白名单 {@code {task_id}/{poll_url}/{model}/{request_id}}；
         * 使用 {@code {poll_url}} 时提交响应必须提供轮询地址（CCTQ 场景）。
         */
        @JsonProperty("path_template")
        private String pathTemplate;

        /**
         * 独立轮询基址（RightAPI 场景：站点级地址，与绘图 api_base 分离）；
         * 缺省使用 Provider api_base。
         */
        @JsonProperty("poll_base_url")
        private String pollBaseUrl;

        /** 轮询间隔（毫秒），服务端钳制 [200, 30000]，默认 2000。 */
        @JsonProperty("interval_ms")
        private Long intervalMs;

        /** 单次生图总等待上限（毫秒），硬上限 600000。 */
        @JsonProperty("timeout_ms")
        private Long timeoutMs;

        /** 最大轮询次数，硬上限 1000。 */
        @JsonProperty("max_attempts")
        private Integer maxAttempts;

        /** 处理中状态集合（必填，如 queued/in_progress/processing）。 */
        @JsonProperty("pending_statuses")
        private List<String> pendingStatuses;

        /** 成功状态集合（必填，如 completed）。 */
        @JsonProperty("success_statuses")
        private List<String> successStatuses;

        /** 失败状态集合（必填，如 failed）。三者不得重叠（需求 §6.2）。 */
        @JsonProperty("failure_statuses")
        private List<String> failureStatuses;

        /**
         * 结构化进度字段路径（可选，如 {@code $.progress}，需求 §7.2）。
         * 仅当字段为 0..100 的数值且未倒退时上报 {@code STRUCTURED_PROVIDER} 进度；
         * 缺失/类型错误/越界一律退回不定进度。缺省不解析任何百分比。
         */
        @JsonProperty("progress_path")
        private String progressPath;

        public String getProgressPath() {
            return progressPath;
        }

        public void setProgressPath(String progressPath) {
            this.progressPath = progressPath;
        }

        @JsonIgnore
        Optional<String> validate() {
            String normalized = method == null ? "" : method.trim().toUpperCase(Locale.ROOT);
            if (!"GET".equals(normalized)) {
                return Optional.of("poll.method 首期仅支持 GET，当前：" + method);
            }
            if (pathTemplate == null || pathTemplate.isBlank()) {
                return Optional.of("poll.path_template 不能为空");
            }
            try {
                PollUrlTemplate.parse(pathTemplate);
            } catch (IllegalArgumentException e) {
                return Optional.of("poll.path_template 不合法：" + e.getMessage());
            }
            if (progressPath != null && !progressPath.isBlank()) {
                try {
                    JsonFieldPath.parse(progressPath);
                } catch (IllegalArgumentException e) {
                    return Optional.of("poll.progress_path 不合法：" + e.getMessage());
                }
            }
            if (pendingStatuses == null || pendingStatuses.isEmpty()) {
                return Optional.of("poll.pending_statuses 不能为空（未知状态按安全失败处理，必须显式声明）");
            }
            if (successStatuses == null || successStatuses.isEmpty()) {
                return Optional.of("poll.success_statuses 不能为空");
            }
            if (failureStatuses == null || failureStatuses.isEmpty()) {
                return Optional.of("poll.failure_statuses 不能为空");
            }
            Set<String> pending = normalizedSet(pendingStatuses);
            Set<String> success = normalizedSet(successStatuses);
            Set<String> failure = normalizedSet(failureStatuses);
            for (String status : pending) {
                if (success.contains(status) || failure.contains(status)) {
                    return Optional.of("状态集合不得重叠：'" + status + "' 同时出现在 pending 与 success/failure 中");
                }
            }
            for (String status : success) {
                if (failure.contains(status)) {
                    return Optional.of("状态集合不得重叠：'" + status + "' 同时出现在 success 与 failure 中");
                }
            }
            return Optional.empty();
        }

        private static Set<String> normalizedSet(List<String> statuses) {
            Set<String> set = new HashSet<>();
            for (String status : statuses) {
                set.add(JsonFieldPath.normalizeStatus(status));
            }
            return set;
        }

        /** 归一化后的 method（大写）。 */
        @JsonIgnore
        public String normalizedMethod() {
            return method == null ? "GET" : method.trim().toUpperCase(Locale.ROOT);
        }
    }

    /** 完成结果提取配置（需求 §6.2「完成结果提取」）。 */
    @Data
    public static class ResultConfig {

        /** 图片结果数组路径（必填），如 {@code $.result.data}、{@code $.data}。 */
        @JsonProperty("images_path")
        private String imagesPath;

        /** 图片 URL 字段路径，缺省 {@code $.url}。 */
        @JsonProperty("image_url_path")
        private String imageUrlPath = "$.url";

        /** 图片 Base64 字段路径，缺省 {@code $.b64_json}。 */
        @JsonProperty("b64_path")
        private String b64Path = "$.b64_json";

        /** MIME 类型字段路径（可选；缺省时靠响应头与魔数嗅探）。 */
        @JsonProperty("mime_type_path")
        private String mimeTypePath;

        /** 过期时间字段路径（可选，ISO-8601），如 {@code $.expires_at}。 */
        @JsonProperty("expires_at_path")
        private String expiresAtPath;

        /** 任务失败错误消息字段路径，如 {@code $.error.message}。 */
        @JsonProperty("error_path")
        private String errorPath;

        /**
         * 结果项过滤字段路径（可选）：{@code images_path} 是混合数组时按该项值过滤，
         * 如 DashScope 新版协议的 {@code choices[].message.content[]} 用 {@code $.type} 过滤。
         */
        @JsonProperty("filter_path")
        private String filterPath;

        /** 过滤保留的取值（配合 {@link #filterPath}，大小写不敏感），如 {@code image}。 */
        @JsonProperty("filter_value")
        private String filterValue;

        @JsonIgnore
        Optional<String> validate() {
            if (imagesPath == null || imagesPath.isBlank()) {
                return Optional.of("result.images_path 不能为空");
            }
            try {
                JsonFieldPath.parse(imagesPath);
            } catch (IllegalArgumentException e) {
                return Optional.of("result.images_path 不合法：" + e.getMessage());
            }
            for (String[] field : new String[][]{
                    {"image_url_path", imageUrlPath}, {"b64_path", b64Path},
                    {"mime_type_path", mimeTypePath}, {"expires_at_path", expiresAtPath},
                    {"error_path", errorPath}, {"filter_path", filterPath}}) {
                String value = field[1];
                if (value == null || value.isBlank()) continue;
                try {
                    JsonFieldPath.parse(value);
                } catch (IllegalArgumentException e) {
                    return Optional.of("result." + field[0] + " 不合法：" + e.getMessage());
                }
            }
            return Optional.empty();
        }
    }
}
