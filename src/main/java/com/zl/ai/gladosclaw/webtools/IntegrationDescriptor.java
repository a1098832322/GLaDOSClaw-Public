package com.zl.ai.gladosclaw.webtools;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.net.URI;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 集成描述符：用 JSON 声明「怎么发请求、怎么读响应」。
 *
 * <p>设计原则（需求 §5.1）：声明式、可校验、可干跑、能力自述。描述符本身不含
 * 任何业务逻辑，执行由 {@link DeclarativeHttpEngine} 完成。</p>
 *
 * <p>该类及全部嵌套类型均为 Jackson 友好的 POJO（无参构造 + getter/setter），
 * 可直接落盘到 {@code <dataDir>/integrations/<id>.json}。</p>
 */
@Getter
@Setter
@NoArgsConstructor
public class IntegrationDescriptor {

    /** 唯一标识，同时作为文件名。 */
    private String id;

    /** 展示名称。 */
    private String displayName;

    /** 类别：SEARCH / FETCH / IMAGE / VIDEO。 */
    private IntegrationCategory category;

    /** 描述符结构版本，便于未来迁移。 */
    private int version = 1;

    /** 主请求模板。 */
    private RequestSpec request;

    /** 对模型暴露的参数声明。 */
    private List<ArgumentSpec> arguments = new ArrayList<>();

    /** 响应映射规则。 */
    private ResponseSpec response;

    /** 可选：异步任务轮询配置（IMAGE / VIDEO 使用）。 */
    private PollSpec poll;

    /** 能力自述。 */
    private CapabilitiesSpec capabilities;

    /** 鉴权方式。 */
    private AuthSpec auth;

    /** 需要用户填写的敏感项名称列表。 */
    private List<String> secrets = new ArrayList<>();

    /** 本地限流。 */
    private RateLimitSpec rateLimit = new RateLimitSpec();

    /** 重试策略。 */
    private RetrySpec retry = new RetrySpec();

    /** 缓存策略。 */
    private CacheSpec cache = new CacheSpec();

    /** 来源与审计信息。 */
    private Provenance provenance;

    /**
     * 是否命中私网/回环/链路本地/CGNAT 等需要强确认的地址。
     *
     * <p>计算属性：序列化时输出 {@code requiresPrivateConfirmation} 供前端展示，
     * 反序列化时忽略该字段（描述符由服务端计算，不接受客户端伪造）。仅根据 baseUrl 的
     * <b>字面量主机</b>判断；域名形式的地址需要调用方通过
     * {@link PrivateNetworkPolicy#assess(String)} 做 DNS 解析后判断（AI 分析器写入
     * 描述符前应完成该检查）。</p>
     */
    @JsonProperty(value = "requiresPrivateConfirmation", access = JsonProperty.Access.READ_ONLY)
    public boolean isRequiresPrivateConfirmation() {
        if (request == null || request.getBaseUrl() == null) {
            return false;
        }
        try {
            URI uri = URI.create(request.getBaseUrl().trim());
            return PrivateNetworkPolicy.isObviousPrivateHost(uri.getHost());
        } catch (RuntimeException e) {
            return false;
        }
    }

    // ------------------------------------------------------------------
    // 嵌套结构
    // ------------------------------------------------------------------

    /** 主请求模板。 */
    @Getter
    @Setter
    @NoArgsConstructor
    public static class RequestSpec {
        /** HTTP 方法，默认 GET。 */
        private String method = "GET";
        /** 绝对 http/https 基础地址。 */
        private String baseUrl;
        /** 路径，可含 {arg.x} / {secret.x} / {taskId} 占位符。 */
        private String path;
        /** 请求头模板。 */
        private LinkedHashMap<String, String> headers = new LinkedHashMap<>();
        /** URL query 参数模板。 */
        private Map<String, Object> query = new LinkedHashMap<>();
        /** JSON body 模板（Map/List/标量），占位符按参数类型做类型化替换。 */
        private Object body;
        /** 单次请求超时（毫秒）。 */
        private long timeoutMs = 15000;
    }

    /** 模型可见的参数声明。 */
    @Getter
    @Setter
    @NoArgsConstructor
    public static class ArgumentSpec {
        /** 参数名。 */
        private String name;
        /** 类型：string / integer / number / boolean。 */
        private String type = "string";
        /** 是否必填。 */
        private boolean required;
        /** 展示给模型的说明。 */
        private String description;
        /** 默认值（JSON 字段名 {@code default}）。 */
        private Object defaultValue;
        /** 数值下限。 */
        private Double minimum;
        /** 数值上限。 */
        private Double maximum;
        /** 枚举候选（JSON 字段名 {@code enum}）。 */
        private List<String> enumValues = new ArrayList<>();
        /**
         * 是否对模型暴露该参数（JSON 字段名 {@code expose}）。
         *
         * <p>{@code null} 视为 true；{@code false} 表示仅用于描述符内部（例如由用户
         * 在配置层固定、不交给模型填写的参数）。校验器忽略该字段。</p>
         */
        @JsonInclude(JsonInclude.Include.NON_NULL)
        private Boolean expose;

        /** 是否对模型暴露；{@code null} 默认 true。 */
        @JsonIgnore
        public boolean isExposed() {
            return expose == null || expose;
        }

        @JsonProperty("default")
        public Object getDefaultValue() {
            return defaultValue;
        }

        @JsonProperty("default")
        public void setDefaultValue(Object defaultValue) {
            this.defaultValue = defaultValue;
        }

        @JsonProperty("enum")
        public List<String> getEnumValues() {
            return enumValues;
        }

        @JsonProperty("enum")
        public void setEnumValues(List<String> enumValues) {
            this.enumValues = enumValues;
        }
    }

    /** 响应映射规则。 */
    @Getter
    @Setter
    @NoArgsConstructor
    public static class ResponseSpec {
        /** 结果数组位置（SEARCH）。 */
        private String resultsPath;
        /** 输出字段名 -> 元素内相对 JSONPath。 */
        private LinkedHashMap<String, String> fields = new LinkedHashMap<>();
        /** 该路径为空数组时视为正常无结果。 */
        private String emptyWhenMissing;
        /** FETCH 便捷正文路径（fields 仍是主映射）。 */
        private String textPath;
    }

    /** 异步任务轮询配置。 */
    @Getter
    @Setter
    @NoArgsConstructor
    public static class PollSpec {
        /** 提交响应中任务 ID 的路径。 */
        private String taskIdPath;
        /** 轮询请求模板，可含 {taskId}。 */
        private RequestSpec request;
        /** 状态字段路径。 */
        private String statusPath;
        /** 服务端状态值 -> 统一状态（RUNNING/PENDING/SUCCESS/FAILURE）。 */
        private Map<String, String> statusMapping = new LinkedHashMap<>();
        /** 终态结果字段 -> 响应路径。 */
        private Map<String, String> resultFields = new LinkedHashMap<>();
        /** 失败原因路径。 */
        private String errorPath;
        /** 轮询间隔（毫秒）。 */
        private long intervalMs = 2000;
        /** 总超时（毫秒）。 */
        private long maxWaitMs = 300000;
        /** 最大轮询次数。 */
        private int maxAttempts = 150;
    }

    /** 能力自述：声明支持什么，绝不假装支持。 */
    @Getter
    @Setter
    @NoArgsConstructor
    public static class CapabilitiesSpec {
        private boolean supportsLongSummary;
        private boolean supportsContent;
        private boolean supportsDate;
        private boolean supportsAuthority;
        private boolean supportsLocalization;
        /** 单次最多返回条数。 */
        private Integer maxCount;
        /** 搜索语法声明。 */
        private QuerySyntaxSpec querySyntax;
    }

    /** 搜索语法能力声明。 */
    @Getter
    @Setter
    @NoArgsConstructor
    public static class QuerySyntaxSpec {

        /** 语法模式。 */
        public enum Mode {
            /** 原样透传。 */
            PASS_THROUGH,
            /** 结构化翻译。 */
            STRUCTURED,
            /** 不支持搜索语法。 */
            NONE
        }

        /** 单个操作符说明。 */
        @Getter
        @Setter
        @NoArgsConstructor
        public static class Operator {
            private String op;
            private String usage;
            private String desc;
        }

        private Mode mode = Mode.PASS_THROUGH;
        private List<Operator> operators = new ArrayList<>();
    }

    /** 鉴权方式。 */
    @Getter
    @Setter
    @NoArgsConstructor
    public static class AuthSpec {

        /** 鉴权类型。 */
        public enum Type {
            NONE,
            BEARER,
            HEADER,
            QUERY,
            BASIC
        }

        private Type type = Type.NONE;
        /** secrets 中的键名。 */
        private String secretKey;
        /** HEADER/QUERY 类型使用的头名/参数名。 */
        private String headerName;
    }

    /** 本地令牌桶配置。 */
    @Getter
    @Setter
    @NoArgsConstructor
    public static class RateLimitSpec {
        private int qps = 4;
        private int burst = 8;
    }

    /** 重试策略。 */
    @Getter
    @Setter
    @NoArgsConstructor
    public static class RetrySpec {
        private List<Integer> retryable = new ArrayList<>(List.of(408, 429, 500, 502, 503, 504));
        private int maxAttempts = 3;
        private List<Long> backoffMs = new ArrayList<>(List.of(500L, 1500L));
        private List<Integer> nonRetryable = new ArrayList<>(List.of(400, 401, 402, 403, 404, 413));
    }

    /** 缓存策略。 */
    @Getter
    @Setter
    @NoArgsConstructor
    public static class CacheSpec {
        private int ttlSeconds = 60;
    }

    /** 来源与审计信息。 */
    @Getter
    @Setter
    @NoArgsConstructor
    public static class Provenance {

        /** 描述符来源。 */
        public enum Source {
            AI_ANALYZED,
            MANUAL,
            BUILTIN
        }

        private Source source;
        private String docUrl;
        /** ISO-8601 分析时间。 */
        private String analyzedAt;
        /** AI 分析置信度 0~1。 */
        private Double confidence;
        private List<String> warnings = new ArrayList<>();
        /** 提取项 -> 文档原文依据。 */
        private Map<String, String> evidence = new LinkedHashMap<>();
    }
}
