package com.zl.ai.gladosclaw.config;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonProperty;
import lombok.Data;
import lombok.Setter;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 模型配置
 * 通过 definitions 定义具体模型与 provider 的映射关系
 */
@Data
public class ModelsConfig {

    /**
     * 模型定义映射表
     * key: 模型名称（如 "qwen3-max", "gpt-4o"）
     * value: 模型定义
     */
    @JsonProperty("definitions")
    private Map<String, ModelDefinition> definitions = new ConcurrentHashMap<>();

    @JsonProperty("adapter_packages")
    private Map<String, com.zl.ai.gladosclaw.providers.media.MediaAdapterPack> adapterPackages = new ConcurrentHashMap<>();

    public ModelsConfig() {
        // 模型定义从配置文件加载，不写入硬编码默认值
        this.definitions = new ConcurrentHashMap<>();
    }

    /**
     * 指定模型是否声明支持多模态（识图）。
     *
     * <p>未定义、或未显式标记 {@code supports_vision} 的模型一律返回 false。
     * 调用方不得把"没配置"当成"支持"——否则会把图片内容发给纯文本模型。</p>
     *
     * @param modelName 模型名称（与 {@code agent.model}、{@code agent.visionModel} 同源）
     * @return 该模型是否可用于读取图片
     */
    public boolean supportsVision(String modelName) {
        if (modelName == null || modelName.isBlank()) {
            return false;
        }
        ModelDefinition def = definitions.get(modelName);
        return def != null && def.isSupportsVision();
    }

    /**
     * 模型定义
     */
    @Data
    public static class ModelDefinition {
        /**
         * 使用的提供商（必须在 providers 中定义）
         */
        @JsonProperty("provider")
        private String provider;

        /**
         * 实际的模型名称
         */
        @JsonProperty("model")
        private String model;

        @JsonProperty("media_adapter")
        private com.zl.ai.gladosclaw.providers.media.MediaAdapterBinding mediaAdapter;

        @JsonIgnore
        public boolean usesCustomMediaAdapter() { return mediaAdapter != null && mediaAdapter.custom(); }

        /** 人民币元 / 百万 Token。 */
        @JsonProperty("input_cost_per_million")
        private double inputCostPerMillion;

        @JsonProperty("cached_input_cost_per_million")
        private double cachedInputCostPerMillion;

        @JsonProperty("output_cost_per_million")
        private double outputCostPerMillion;

        /**
         * 最大上下文长度（Token）
         */
        @JsonProperty("max_context_size")
        private Integer maxContextSize;

        /**
         * 单次响应允许生成的最大 Token 数。为空时兼容旧配置，回退到 Agent 全局默认值。
         */
        @JsonProperty("max_output_tokens")
        @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
        private Integer maxOutputTokens;

        /**
         * 模型描述（可选）
         */
        @JsonProperty("description")
        private String description;

        /**
         * 是否支持思考/推理过程（如 DeepSeek R1、Qwen3-thinking、OpenAI o1）
         */
        @JsonProperty("supports_thinking")
        private boolean supportsThinking;

        /**
         * Request protocol used when thinking is enabled.  NONE is deliberate:
         * an unconfigured route must not guess a provider-specific parameter.
         */
        @JsonProperty("chat_protocol")
        @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
        private com.zl.ai.gladosclaw.providers.LLMProtocol chatProtocol;

        @JsonIgnore
        public com.zl.ai.gladosclaw.providers.LLMProtocol getChatProtocol() {
            return chatProtocol == null ? com.zl.ai.gladosclaw.providers.LLMProtocol.CHAT_COMPLETIONS : chatProtocol;
        }

        /** Explicit opt-in: saved upstream responses and context chaining; never stream resumption. */
        @JsonProperty("responses_stateful")
        @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_DEFAULT)
        private boolean responsesStateful;

        @JsonIgnore
        private Map<String, com.fasterxml.jackson.databind.JsonNode> extraFields = new java.util.LinkedHashMap<>();

        @com.fasterxml.jackson.annotation.JsonAnySetter
        public void keepUnknownField(String key, com.fasterxml.jackson.databind.JsonNode value) {
            if (!java.util.Set.of("safeImageProtocol", "imageCapable", "chatCapable", "videoCapable",
                    "safeVideoProtocol", "thinkingDisableSupported").contains(key)) extraFields.put(key, value);
        }

        @com.fasterxml.jackson.annotation.JsonAnyGetter
        public Map<String, com.fasterxml.jackson.databind.JsonNode> unknownFields() { return extraFields; }

        @JsonProperty("unsupported_params")
        @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_EMPTY)
        private List<String> unsupportedParams = new ArrayList<>();

        public void setChatProtocol(com.zl.ai.gladosclaw.providers.LLMProtocol protocol) {
            this.chatProtocol = protocol;
        }

        public void setUnsupportedParams(List<String> params) {
            this.unsupportedParams = params == null ? new ArrayList<>() : new ArrayList<>(params);
            for (String param : this.unsupportedParams) {
                if (!com.zl.ai.gladosclaw.providers.RequestParameterFilter.isSupported(param)) {
                    com.zl.ai.gladosclaw.logger.GladosClawLogger.getLogger("config")
                            .warn("Unknown unsupported_params entry", Map.of("parameter", String.valueOf(param)));
                }
            }
        }

        @JsonProperty("thinking_protocol")
        private ReasoningProtocol thinkingProtocol = ReasoningProtocol.NONE;

        /** Explicit levels supported by this model route; empty uses protocol defaults. */
        @JsonProperty("thinking_levels")
        private List<String> thinkingLevels = new ArrayList<>();

        /** Optional route-specific default level. */
        @JsonProperty("thinking_default_level")
        private String thinkingDefaultLevel = "";

        /**
         * 显式关闭思考时发送的厂商值，三态语义：
         * <ul>
         *   <li>{@code null}（未配置）：使用 {@link ReasoningProtocol#defaultDisableValue()} 的协议默认值；</li>
         *   <li>{@code ""}（显式空串）：该模型不可关闭（固定思考），请求端省略参数并在 UI 说明；</li>
         *   <li>其它：原样归一化后作为关闭值发送。</li>
         * </ul>
         */
        @JsonProperty("thinking_disable_value")
        private String thinkingDisableValue;

        /** 是否支持多模态（识图等） */
        @JsonProperty("supports_vision")
        private boolean supportsVision;

        /** Maximum in-flight requests for this provider/model. Zero means unlimited. */
        @JsonProperty("max_concurrency")
        private int maxConcurrency;

        /** Maximum requests started in a rolling minute. Zero means unlimited. */
        @JsonProperty("rpm_limit")
        private int rpmLimit;

        /**
         * 模型类型：text（默认，现有文本模型）/ image（图像模型）/ multimodal（识图+生图）。
         * 旧配置缺失该字段时按 text 处理，现有文本模型完全不受影响。
         */
        @Setter
        @JsonProperty("type")
        private String type = "text";

        /**
         * 图像能力列表：t2i（文生图）/ i2i（图生图）。
         * 仅 type 为 image/multimodal 时有意义；决定对话触发时的选型过滤。
         */
        @JsonProperty("image_capabilities")
        private List<String> imageCapabilities = new ArrayList<>();

        /**
         * 生图请求协议。仅图像模型需要；NONE 表示未配置，请求端不得猜测。
         */
        @JsonProperty("image_protocol")
        private ImageGenerationProtocol imageProtocol = ImageGenerationProtocol.NONE;

        /**
         * 单张生图预估成本（元/次）。null = 未配置，生图后不展示成本；
         * 本地模型留空即为 0，同样不展示。
         */
        @JsonProperty("cost_per_image")
        private Double costPerImage;

        /**
         * 生图执行模式与异步任务配置（需求 §6.1）。
         *
         * <p>{@code null} = 未配置 = 同步模式，旧配置零迁移。结构与组合校验见
         * {@link ImageExecutionConfig#validate()} 与 {@link #imageExecutionViolation()}。</p>
         */
        @JsonProperty("image_execution")
        private ImageExecutionConfig imageExecution;

        /**
         * 能力与参数 Schema（通用生图架构 §4.1）：版本化能力/参数契约，驱动
         * 前端动态表单与后端统一校验。
         *
         * <p>{@code null} = 未配置 = 旧配置，由 {@link #effectiveImageSchema()}
         * 从旧字段派生兼容读取，不迁移、不改写；结构校验见
         * {@link com.zl.ai.gladosclaw.config.imageschema.ImageModelSchema#validate()}。</p>
         */
        @JsonProperty("image_parameter_schema")
        private com.zl.ai.gladosclaw.config.imageschema.ImageModelSchema imageParameterSchema;

        /**
         * 模型生命周期状态（通用生图架构 §7）：{@code draft}（草稿，可点名试跑，
         * 不参与自动选型）/ {@code verified}（自检通过）/ {@code enabled}（启用）/
         * {@code disabled}（停用，任何路径都不再选用）。
         *
         * <p>{@code null} = 配置里没写过 = <b>启用</b>：旧配置必须保持原语义，
         * 否则升级即静默失效。读取侧一律走 {@link #effectiveStatus()} /
         * {@link #isAutoSelectable()}，不要把本字段当默认值用。</p>
         *
         * <p>{@code NON_NULL}：本工程默认把 null 写进 JSON（{@code cost_per_image: null}
         * 等），但状态是"没写过"和"写成启用"必须区分的一类字段——未配置时干脆不落盘，
         * 旧配置保存后逐字段 diff 才真的是空的。</p>
         */
        @JsonProperty("status")
        @com.fasterxml.jackson.annotation.JsonInclude(
                com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
        private String status;

        /**
         * 最近一次自检的结果（通用生图架构 §7）：{@code enabled} 的「未验证启用」
         * 判定与前端状态徽章都读它。
         *
         * <p>{@code null} = 从未自检过（含全部旧配置）。失败的自检同样会记录，
         * 但 {@code ok=false} 不能作为「已验证」的依据。</p>
         *
         * <p>{@code NON_NULL} 同 {@code status}：没自检过就不写这个键。</p>
         */
        @JsonProperty("last_self_check")
        @com.fasterxml.jackson.annotation.JsonInclude(
                com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
        private SelfCheckRecord lastSelfCheck;

        /**
         * 视频能力列表：t2v（文生视频）/ i2v（图生视频）/ r2v（参考生视频）/
         * video_edit（视频编辑）/ extend（视频延长）。
         * 仅 type 为 video 时有意义；决定视频生成的选型过滤。
         */
        @JsonProperty("video_capabilities")
        private List<String> videoCapabilities = new ArrayList<>();

        /**
         * 视频生成请求协议。仅视频模型需要；NONE 表示未配置，请求端不得猜测。
         */
        @JsonProperty("video_protocol")
        private VideoGenerationProtocol videoProtocol = VideoGenerationProtocol.NONE;

        /**
         * 每秒视频预估成本（元/秒）。null = 未配置，生成后不展示成本。
         * 视频按秒计费（需求 VGI-08 / 未决问题 4），成本 = {@code cost_per_second × duration}。
         */
        @JsonProperty("cost_per_second")
        private Double costPerSecond;

        /**
         * 视频生成执行配置（异步任务制，视频只支持异步）。
         *
         * <p>{@code null} = 未配置 = 视频模型不可用于生成。结构与组合校验见
         * {@link ImageExecutionConfig#validate()} 与 {@link #videoExecutionViolation()}。</p>
         */
        @JsonProperty("video_execution")
        private ImageExecutionConfig videoExecution;

        public ModelDefinition() {
        }

        public ModelDefinition(String provider, String model, Integer maxContextSize) {
            this.provider = provider;
            this.model = model;
            this.maxContextSize = maxContextSize;
        }

        /** 返回该模型的最大输出 Token，未配置时使用调用方提供的兼容回退值。 */
        @JsonIgnore
        public int effectiveMaxOutputTokens(int fallback) {
            return maxOutputTokens != null && maxOutputTokens > 0 ? maxOutputTokens : fallback;
        }

        public ReasoningProtocol getThinkingProtocol() {
            return thinkingProtocol == null ? ReasoningProtocol.NONE : thinkingProtocol;
        }

        public void setThinkingProtocol(ReasoningProtocol thinkingProtocol) {
            this.thinkingProtocol = thinkingProtocol == null ? ReasoningProtocol.NONE : thinkingProtocol;
        }

        public List<String> getThinkingLevels() {
            if (!supportsThinking) return List.of();
            List<String> configured = ReasoningLevels.normalize(thinkingLevels);
            if (!configured.isEmpty()) return configured;
            return ReasoningLevels.defaults(getThinkingProtocol());
        }

        public void setThinkingLevels(List<String> thinkingLevels) {
            this.thinkingLevels = ReasoningLevels.mutableCopy(thinkingLevels);
        }

        public String getThinkingDefaultLevel() {
            return ReasoningLevels.normalize(thinkingDefaultLevel);
        }

        public void setThinkingDefaultLevel(String thinkingDefaultLevel) {
            this.thinkingDefaultLevel = ReasoningLevels.normalize(thinkingDefaultLevel);
        }

        /** Resolves a configured user preference against this route's supported levels. */
        public String resolveThinkingLevel(String requestedLevel) {
            return ReasoningLevels.choose(getThinkingLevels(), requestedLevel, getThinkingDefaultLevel());
        }

        /**
         * 该模型是否声明了可用的关闭值。
         *
         * <p>{@code false} 表示固定思考模型（显式配置了空串）或协议本身无法表达关闭，
         * 调用方必须省略参数并如实告知用户，不得伪造"关闭成功"。</p>
         */
        public boolean isThinkingDisableSupported() {
            return resolveThinkingDisableValue() != null;
        }

        /**
         * 解析本模型路由的显式关闭值。
         *
         * @return 需要发送的关闭值；未启用思考、协议为 NONE、或模型声明不可关闭时返回 {@code null}
         */
        public String resolveThinkingDisableValue() {
            if (!supportsThinking) return null;
            // 只有配置方真正写过该字段才用它的值：Jackson 不会为缺失字段调用 setter，
            // 因此这里能区分"配置里没写"和"配置里写了空串（=不可关闭）"。
            if (thinkingDisableValue != null) {
                String explicit = thinkingDisableValue.trim();
                if (explicit.isEmpty()) return null;
                String normalized = ReasoningLevels.normalize(explicit);
                return normalized.isBlank() ? null : normalized;
            }
            return getThinkingProtocol().defaultDisableValue();
        }

        /** 设置显式关闭值；{@code null} 恢复协议默认，空串表示不可关闭。 */
        public void setThinkingDisableValue(String thinkingDisableValue) {
            if (thinkingDisableValue == null) {
                this.thinkingDisableValue = null;
                return;
            }
            String trimmed = thinkingDisableValue.trim();
            this.thinkingDisableValue = trimmed.isEmpty() ? "" : ReasoningLevels.normalize(trimmed);
        }

        /** 模型类型常量：与 config 中 type 字段的合法取值一致。 */
        public static final String TYPE_TEXT = "text";
        public static final String TYPE_IMAGE = "image";
        public static final String TYPE_MULTIMODAL = "multimodal";
        public static final String TYPE_VIDEO = "video";

        public String getType() {
            return type == null || type.isBlank() ? TYPE_TEXT : type;
        }

        /** 是否具备生图能力（image 或 multimodal 类型）。 */
        public boolean isImageCapable() {
            return TYPE_IMAGE.equals(getType()) || TYPE_MULTIMODAL.equals(getType());
        }

        /** 是否具备视频生成能力（video 类型）。 */
        public boolean isVideoCapable() {
            return TYPE_VIDEO.equals(getType());
        }

        /**
         * 该模型是否可作普通对话模型（需求 FR-02：同步优先方案的模型分流门禁）。
         *
         * <p>{@code type=image}/{@code type=video} 表示仅用于图片/视频生成——这类
         * 模型通常不接受 {@code /chat/completions} 对话语义，把它选成主对话/子代理
         * 模型只会在运行时报错。multimodal 保留对话能力（识图属于输入模态），不受此限。</p>
         */
        public boolean isChatCapable() {
            return !TYPE_IMAGE.equals(getType()) && !TYPE_VIDEO.equals(getType());
        }

        /** 声明的图像能力是否包含指定项（t2i / i2i）。 */
        public boolean hasImageCapability(String capability) {
            if (imageCapabilities == null) return false;
            return imageCapabilities.stream().anyMatch(c -> c != null && c.equalsIgnoreCase(capability));
        }

        /** 声明的视频能力是否包含指定项（t2v / i2v / r2v / video_edit / extend）。 */
        public boolean hasVideoCapability(String capability) {
            if (videoCapabilities == null) return false;
            return videoCapabilities.stream().anyMatch(c -> c != null && c.equalsIgnoreCase(capability));
        }

        public VideoGenerationProtocol getSafeVideoProtocol() {
            return usesCustomMediaAdapter() && isVideoCapable() ? VideoGenerationProtocol.MEDIA_ADAPTER
                    : videoProtocol == null ? VideoGenerationProtocol.NONE : videoProtocol;
        }

        public void setVideoProtocol(VideoGenerationProtocol videoProtocol) {
            this.videoProtocol = videoProtocol == null ? VideoGenerationProtocol.NONE : videoProtocol;
        }

        /** 视频成本是否需要展示：配置了正值才展示；未配置则不展示。 */
        public boolean showsVideoCost() {
            return costPerSecond != null && costPerSecond > 0;
        }

        /**
         * 生图参数 Schema 的有效值（需求 Phase 0）：显式配置时直接用，未配置时
         * 从旧字段（imageCapabilities / imageProtocol）推导一份兼容 Schema。
         * 推导值证据等级为 DERIVED。
         */
        public com.zl.ai.gladosclaw.config.imageschema.ImageModelSchema effectiveImageSchema() {
            if (imageParameterSchema != null) return imageParameterSchema;
            return com.zl.ai.gladosclaw.config.imageschema.ImageModelSchema.deriveFrom(this);
        }

        /** 显式配置的能力与参数 Schema；{@code null} = 未配置（读取侧按旧字段派生）。 */
        public com.zl.ai.gladosclaw.config.imageschema.ImageModelSchema getImageParameterSchema() {
            return imageParameterSchema;
        }

        // ==================== 生命周期状态（Phase 4） ====================

        /** 草稿：配置还在写，只允许点名试跑，绝不参与自动选型。 */
        public static final String STATUS_DRAFT = "draft";
        /** 已验证：跑通过自检，仍未参与自动选型——等用户显式点"启用"。 */
        public static final String STATUS_VERIFIED = "verified";
        /** 已启用：参与自动选型（旧配置缺省即此值）。 */
        public static final String STATUS_ENABLED = "enabled";
        /** 已停用：自动选型与点名使用都排除。 */
        public static final String STATUS_DISABLED = "disabled";

        /** 合法状态值（顺序即 UI 上的推荐流转顺序：draft → verified → enabled）。 */
        public static final List<String> STATUS_VALUES =
                List.of(STATUS_DRAFT, STATUS_VERIFIED, STATUS_ENABLED, STATUS_DISABLED);

        /**
         * 归一化给定的状态字符串；不认识的值返回 {@code null}（由调用方如实报错，
         * 不静默改写用户配置）。
         */
        public static String normalizeStatus(String raw) {
            if (raw == null) return null;
            String normalized = raw.trim().toLowerCase(java.util.Locale.ROOT);
            if (normalized.isEmpty()) return null;
            return STATUS_VALUES.contains(normalized) ? normalized : null;
        }

        /**
         * 有效状态：配置未写 = {@link #STATUS_ENABLED}（旧配置零迁移）。
         *
         * <p>配置里写了非法值时同样按 {@code enabled} 读取，以免一份笔误把模型
         * 静默停用；非法值由保存路径拒绝（见 {@code ModelsHandler}）。</p>
         */
        @com.fasterxml.jackson.annotation.JsonIgnore
        public String effectiveStatus() {
            String normalized = normalizeStatus(status);
            return normalized == null ? STATUS_ENABLED : normalized;
        }

        /** 配置里显式写过的状态原始值；{@code null} = 从未写过。 */
        public String getStatus() {
            return status;
        }

        /**
         * 反序列化入口：<b>不校验取值</b>，原样留住（只归一化大小写与空白）。
         *
         * <p>校验放这里会让一份手改错的 config.json 直接读不进来——{@code ConfigLoader}
         * 遇到映射失败会整体退回默认配置，等于把用户所有模型和提供商一起丢掉。
         * 因此读取容错（非法值按 {@code enabled} 生效，见 {@link #effectiveStatus()}），
         * 由写入路径（{@link #setStatus}）与 API 层负责拒绝非法值。</p>
         */
        @com.fasterxml.jackson.annotation.JsonSetter("status")
        public void setStatusFromConfig(String status) {
            String trimmed = status == null ? null : status.trim();
            this.status = trimmed == null || trimmed.isEmpty()
                    ? null : trimmed.toLowerCase(java.util.Locale.ROOT);
        }

        /**
         * 写入状态（程序内部/API 路径）：{@code null}/空白 = 清除该字段（回到"未配置"）；
         * 非法值抛异常——不让非法取值有机会落盘。
         */
        public void setStatus(String status) {
            if (status == null || status.isBlank()) {
                this.status = null;
                return;
            }
            String normalized = normalizeStatus(status);
            if (normalized == null) {
                throw new IllegalArgumentException("模型状态取值非法：" + status
                        + "（可选：" + String.join(" / ", STATUS_VALUES) + "）");
            }
            this.status = normalized;
        }

        /** 是否已停用：停用模型不参与任何选用（自动选型与点名选型都排除）。 */
        @com.fasterxml.jackson.annotation.JsonIgnore
        public boolean isDisabled() {
            return STATUS_DISABLED.equals(effectiveStatus());
        }

        /**
         * 是否可以参与<b>自动</b>选型：只有 {@code enabled} 算数。
         *
         * <p>草稿（draft）与已验证（verified）都<b>不</b>参与自动选型，只允许按名字
         * 点名使用——这正是配置向导存在的意义：自检证明"这张配置能用"，是否让它
         * 参与候选轮换仍然要用户点一下"启用"，不能因为跑通了一次自检就悄悄进入
         * 自动选型（那等于绕过"保存≠启用"）。停用（disabled）连点名都不允许。</p>
         */
        @com.fasterxml.jackson.annotation.JsonIgnore
        public boolean isAutoSelectable() {
            return STATUS_ENABLED.equals(effectiveStatus());
        }

        /** 是否已经过自检（启用或已验证）：状态徽章与"保存≠启用"提示共用。 */
        @com.fasterxml.jackson.annotation.JsonIgnore
        public boolean isVerified() {
            String effective = effectiveStatus();
            return STATUS_VERIFIED.equals(effective) || STATUS_ENABLED.equals(effective);
        }

        /** 最近一次自检记录；{@code null} = 从未自检过。 */
        public SelfCheckRecord getLastSelfCheck() {
            return lastSelfCheck;
        }

        public void setLastSelfCheck(SelfCheckRecord lastSelfCheck) {
            this.lastSelfCheck = lastSelfCheck;
        }

        /**
         * 是否已有一次<b>通过</b>的自检记录。
         *
         * <p>这是「保存≠启用」的判定依据：没有通过过自检的模型要显式启用必须带
         * {@code force=true}。旧配置没有该字段，因此旧模型的显式启用同样需要 force——
         * 但旧配置根本不会写 {@code status}，所以升级不会因此被拦住。</p>
         */
        @com.fasterxml.jackson.annotation.JsonIgnore
        public boolean hasPassedSelfCheck() {
            return lastSelfCheck != null && lastSelfCheck.isOk();
        }

        public void setImageParameterSchema(
                com.zl.ai.gladosclaw.config.imageschema.ImageModelSchema imageParameterSchema) {
            this.imageParameterSchema = imageParameterSchema;
        }

        public ImageGenerationProtocol getSafeImageProtocol() {
            return usesCustomMediaAdapter() && isImageCapable() ? ImageGenerationProtocol.MEDIA_ADAPTER
                    : imageProtocol == null ? ImageGenerationProtocol.NONE : imageProtocol;
        }

        public void setImageProtocol(ImageGenerationProtocol imageProtocol) {
            this.imageProtocol = imageProtocol == null ? ImageGenerationProtocol.NONE : imageProtocol;
        }

        /**
         * 单张生图成本是否需要展示：配置了正值才展示；本地模型留空即为 0，不展示。
         */
        public boolean showsCost() {
            return costPerImage != null && costPerImage > 0;
        }

        /** 生图执行模式：未配置 image_execution 时按同步处理（需求 §10.1）。派生值，不参与 JSON。 */
        @JsonIgnore
        public ImageExecutionMode getExecutionMode() {
            return imageExecution == null || imageExecution.getMode() == null
                    ? ImageExecutionMode.SYNC : imageExecution.getMode();
        }

        /** 是否按异步任务模式执行（需求 §6.1）。派生值，不参与 JSON 序列化。 */
        @JsonIgnore
        public boolean isAsyncExecution() {
            return usesCustomMediaAdapter() ? mediaAdapter.asynchronous() : getExecutionMode() == ImageExecutionMode.ASYNC;
        }

        /**
         * 执行模式与协议/类型的组合校验（需求 §6.1：不兼容组合在保存阶段拒绝，
         * 不得静默转模式）。
         *
         * <p>结构校验委托 {@link ImageExecutionConfig#validate()}；这里只做需要
         * {@code image_protocol}/{@code type} 上下文的组合判断。首期异步仅支持
         * openai_images 协议的文生图（/images/edits 为 multipart 表单，异步字段
         * 注入未实现，不支持伪称已覆盖）。</p>
         *
         * @return 空表示通过；非空为可直接展示的中文错误描述
         */
        public java.util.Optional<String> imageExecutionViolation() {
            if (usesCustomMediaAdapter() && isImageCapable()) return java.util.Optional.empty();
            if (imageExecution == null) return java.util.Optional.empty();
            java.util.Optional<String> structural = imageExecution.validate();
            if (structural.isPresent()) return structural;
            if (!isImageCapable()) {
                return java.util.Optional.of("image_execution 仅对图像模型（type=image/multimodal）有意义，"
                        + "文本模型不得配置");
            }
            if (!isAsyncExecution()) return java.util.Optional.empty();
            if (getSafeImageProtocol() != ImageGenerationProtocol.OPENAI_IMAGES
                    && getSafeImageProtocol() != ImageGenerationProtocol.DASHSCOPE_MM
                    && getSafeImageProtocol() != ImageGenerationProtocol.GOOGLE_GENERATE_CONTENT) {
                return java.util.Optional.of("异步执行（mode=async）仅支持 openai_images / dashscope_mm / "
                        + "google_generate_content 协议；当前协议 " + getSafeImageProtocol().wireValue()
                        + " 请使用同步模式");
            }
            return java.util.Optional.empty();
        }

        /**
         * 视频执行配置与协议/类型的组合校验（需求 VGI-01 / D2）。
         *
         * <p>视频 API 只支持异步（调研 §2.1：{@code X-DashScope-Async: enable} 必选，
         * 缺失报错），因此视频模型的执行模式必须为 async，且协议必须为
         * {@code dashscope_video}；结构校验委托 {@link ImageExecutionConfig#validate()}。</p>
         *
         * @return 空表示通过；非空为可直接展示的中文错误描述
         */
        public java.util.Optional<String> videoExecutionViolation() {
            if (usesCustomMediaAdapter() && isVideoCapable()) return java.util.Optional.empty();
            if (!isVideoCapable()) {
                if (videoExecution != null || getSafeVideoProtocol() != VideoGenerationProtocol.NONE
                        || !videoCapabilities.isEmpty()) {
                    return java.util.Optional.of("video_protocol / video_capabilities / video_execution 仅对"
                            + "视频模型（type=video）有意义，非视频模型不得配置");
                }
                return java.util.Optional.empty();
            }
            if (getSafeVideoProtocol() == VideoGenerationProtocol.NONE) {
                return java.util.Optional.of("视频模型必须配置生视频协议（video_protocol=dashscope_video）");
            }
            if (videoExecution == null) {
                return java.util.Optional.of("视频模型必须配置 video_execution（视频 API 仅支持异步）");
            }
            java.util.Optional<String> structural = videoExecution.validate();
            if (structural.isPresent()) return structural;
            if (!videoExecution.isAsync()) {
                return java.util.Optional.of("视频 API 只支持异步，video_execution.mode 必须为 async");
            }
            if (getSafeVideoProtocol() != VideoGenerationProtocol.DASHSCOPE_VIDEO) {
                return java.util.Optional.of("视频生成首期仅支持 dashscope_video 协议，当前协议 "
                        + getSafeVideoProtocol().wireValue());
            }
            return java.util.Optional.empty();
        }
    }

    /**
     * 最近一次自检的结果快照（通用生图架构 §6/§7）。
     *
     * <p>只记事实（什么时候、哪一档、通过与否、谁触发的），不记请求体与凭证——
     * 它是「这个模型被验证过」的凭据，不是自检过程的日志。</p>
     */
    public static class SelfCheckRecord {
        @JsonProperty("at")
        private String at;

        @JsonProperty("mode")
        private String mode;

        @JsonProperty("ok")
        private boolean ok;

        @JsonProperty("category")
        private String category;

        @JsonProperty("actor")
        private String actor;

        public SelfCheckRecord() {
        }

        public SelfCheckRecord(String at, String mode, boolean ok, String category, String actor) {
            this.at = at;
            this.mode = mode;
            this.ok = ok;
            this.category = category;
            this.actor = actor;
        }

        public String getAt() { return at; }
        public void setAt(String at) { this.at = at; }
        public String getMode() { return mode; }
        public void setMode(String mode) { this.mode = mode; }
        public boolean isOk() { return ok; }
        public void setOk(boolean ok) { this.ok = ok; }
        public String getCategory() { return category; }
        public void setCategory(String category) { this.category = category; }
        public String getActor() { return actor; }
        public void setActor(String actor) { this.actor = actor; }
    }
}
