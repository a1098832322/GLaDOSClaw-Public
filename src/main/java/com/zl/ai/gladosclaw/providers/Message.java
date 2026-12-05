package com.zl.ai.gladosclaw.providers;

import lombok.Getter;
import lombok.Setter;

import java.util.List;
import java.util.Objects;
import java.util.UUID;

@Getter
@Setter
/**
 * LLM 消息表示，支持多模态内容（文本+图片）
 */
public class Message {

    /** Stable identity used to associate persisted execution events with a visible message. */
    private String messageId = UUID.randomUUID().toString();
    private String role;
    private String content;
    private long createdAt = System.currentTimeMillis();  // 消息创建时间戳（毫秒）
    private List<String> images;  // 图片列表：本地路径（uploads/…）或 data: URL（生成图内联）
    private List<ImageMeta> imageMetas;  // 与 images 一一对应的元数据（仅生成图携带：模型 + 预估成本）
    private List<String> videos;  // 生成视频列表：工作空间相对引用（uploads/generated-videos/…）
    private List<VideoMeta> videoMetas;  // 与 videos 一一对应的元数据（模型 + 成本 + 时长 + 帧率）
    /** 本轮使用的专家身份快照；普通助手消息为 null。 */
    private ExpertSnapshot expert;
    private List<ToolCall> toolCalls;
    private String toolCallId;
    /** 本条消息对应的 Token 消耗（assistant 消息存储 LLM 响应 usage，user 消息存储 input token 估算） */
    private TokenUsage tokenUsage;
    /** 模型思考/推理过程内容（仅 assistant 消息，用于历史回放时展示） */
    private String thinkingContent;
    /** 结构化 provenance（FR-DR-R01）：如 memory-recall-lane2，标记内容来自已注入记忆，不可由文本伪造 */
    private String provenance;
    /** Trusted provider/model snapshot for this visible assistant response. */
    private ModelInfo modelInfo;

    /**
     * 本轮思考参数的处理结果（applied / degraded / disabled / cannot_disable /
     * not_requested / unsupported）。
     *
     * <p>它是 {@link #reasoning} 的兼容投影，便于只关心状态的调用方直接读取；
     * 两个字段始终同步写入，不会出现一个有一个没有。</p>
     */
    private String reasoningStatus;

    /** reasoningStatus 的可读说明；无异常时为 null。 */
    private String reasoningDetail;

    /**
     * 本轮思考参数的结构化快照（requested / effective / protocol / status）。
     *
     * <p>与 {@link #reasoningDetail} 一起持久化，使刷新后仍能解释页面选择与实际生效的差异。
     * 旧会话没有该字段，读取方必须按"无快照"处理，不得用当前配置回填。</p>
     */
    private ReasoningSnapshot reasoning;

    /**
     * 本轮流式响应状态（需求 §10.5）：
     * {@code completed} / {@code partial_interrupted} / {@code tool_ambiguous} / {@code cancelled}。
     *
     * <p>为 {@code null} 表示旧会话消息（无状态信息，按正常完成处理）。部分内容绝不
     * 伪装成完整回复：只有 {@code completed} 才是正常终态。</p>
     */
    private String streamStatus;

    /** 流式状态常量：正常完成。 */
    public static final String STREAM_STATUS_COMPLETED = "completed";
    /** 流式状态常量：已保留部分输出，可尝试手动继续。 */
    public static final String STREAM_STATUS_PARTIAL_INTERRUPTED = "partial_interrupted";
    /** 流式状态常量：工具调用过程中中断，状态不确定，禁止自动继续。 */
    public static final String STREAM_STATUS_TOOL_AMBIGUOUS = "tool_ambiguous";
    /** 流式状态常量：用户/Agent 取消。 */
    public static final String STREAM_STATUS_CANCELLED = "cancelled";

    /**
     * 消息所属产品模式（需求 §14 / FR-12.1）。
     *
     * <p>{@code null} 表示旧会话的普通聊天消息。聊天与 AI 生图共用同一条历史时间线，
     * 但执行上下文严格隔离：生图消息及其提示词/图片不得注入普通聊天 LLM 上下文，
     * 聊天消息也不得自动进入图像请求。</p>
     */
    private String mode;

    /** 模式常量：普通聊天。 */
    public static final String MODE_CHAT = "chat";
    /** 模式常量：AI 生图（文生图）。 */
    public static final String MODE_IMAGE = "image";
    /** 模式常量：AI 生图（智能修图 / 图生图）。 */
    public static final String MODE_IMAGE_EDIT = "image_edit";
    /** 模式常量：AI 视频（文生视频 / 图生视频 / 视频编辑）。 */
    public static final String MODE_VIDEO = "video";

    /** 生图请求实际提交给图像模型的提示词（最终值）。 */
    private String imagePrompt;

    /** 用户原始输入的提示词（未优化时与最终值逐字一致，需求 FR-10.1/FR-10.3）。 */
    private String imagePromptOriginal;

    /** 最终提示词是否经过用户主动开启的 AI 优化（需求 FR-10.2）。 */
    private Boolean imagePromptOptimized;

    /** 普通聊天消息：用户确认 AI 优化前的原始输入（未优化时为 null，PPO-06）。 */
    private String promptOriginal;

    /** 普通聊天消息：最终发送内容是否为用户确认过的 AI 优化文案（PPO-06）。 */
    private Boolean promptOptimized;

    /** 生图结果状态（需求 §11.5）：succeeded / failed / cancelled；null 为旧记录（视为成功）。 */
    private String imageStatus;

    /** 生图失败时的统一错误码（需求 §5.5）；不保留敏感错误原文。 */
    private String imageErrorCode;

    /** 视频请求实际提交给视频模型的提示词（最终值，需求 VGI-06/07）。 */
    private String videoPrompt;

    /** 视频结果状态（需求 VGI-07）：succeeded / failed / cancelled；null 为旧记录（视为成功）。 */
    private String videoStatus;

    /** 视频失败时的统一错误码；不保留敏感错误原文。 */
    private String videoErrorCode;

    /**
     * 本条生图记录提交时的用户参考图（MCH-02）：受控 {@code uploads/reference-images/}
     * 引用（落盘 + 归属登记），刷新后前端据此恢复参考图缩略图。
     * {@code image}/{@code image_edit}/{@code video} 模式均可写入；成功/失败/取消记录都保留。
     */
    private List<String> referenceImages;

    /** 部分中断的原因类别（结构化失败 Kind），仅诊断用；不含任何用户内容。 */
    private String streamInterruptReason;

    /** 已输出内容的哈希（继续生成时校验部分消息未被新消息覆盖）。 */
    private String streamContentHash;

    /** 该消息已接受过的"继续生成"次数。 */
    private Integer continuationAttempt;

    /** 单轮思考参数的结构化结果，随 assistant 消息持久化。
     *
     * <p>保留 requested 与 effective 两个档位，是为了让"页面选 high、实际发 medium"这类
     * 降级在刷新后仍可解释；只存一句可读文本会在前端换文案时丢失语义。</p>
     */
    public static class ReasoningSnapshot {
        /** 用户本轮请求的档位；未指定时为空串。 */
        @Getter
        private String requestedLevel = "";
        /** 实际发出的档位；无档位概念（二值协议/未请求）时为空串。 */
        @Getter
        private String effectiveLevel = "";
        /** 实际使用的请求协议线值（reasoning_effort / enable_thinking / thinking_object / none）。 */
        @Getter
        private String protocol = "none";
        /** 处理结果状态，取值见 ReActExecutor.ReasoningOutcome 的 STATUS_* 常量。 */
        @Getter
        private String status = "";
        /** Empty for explicit/global choices; pack:<id> for a pack suggestion. */
        @Getter
        private String source = "";

        public ReasoningSnapshot() {}

        public ReasoningSnapshot(String requestedLevel, String effectiveLevel, String protocol, String status) {
            this(requestedLevel, effectiveLevel, protocol, status, "");
        }

        public ReasoningSnapshot(String requestedLevel, String effectiveLevel, String protocol, String status,
                                 String source) {
            this.requestedLevel = requestedLevel != null ? requestedLevel : "";
            this.effectiveLevel = effectiveLevel != null ? effectiveLevel : "";
            this.protocol = protocol != null && !protocol.isBlank() ? protocol : "none";
            this.status = status != null ? status : "";
            this.source = source != null ? source : "";
        }

        public void setRequestedLevel(String requestedLevel) {
            this.requestedLevel = requestedLevel != null ? requestedLevel : "";
        }

        public void setEffectiveLevel(String effectiveLevel) {
            this.effectiveLevel = effectiveLevel != null ? effectiveLevel : "";
        }

        public void setProtocol(String protocol) {
            this.protocol = protocol != null && !protocol.isBlank() ? protocol : "none";
        }

        public void setStatus(String status) { this.status = status != null ? status : ""; }

        public void setSource(String source) { this.source = source != null ? source : ""; }

        @Override
        public boolean equals(Object other) {
            if (this == other) return true;
            if (!(other instanceof ReasoningSnapshot snapshot)) return false;
            return Objects.equals(requestedLevel, snapshot.requestedLevel)
                    && Objects.equals(effectiveLevel, snapshot.effectiveLevel)
                    && Objects.equals(protocol, snapshot.protocol)
                    && Objects.equals(source, snapshot.source)
                    && Objects.equals(status, snapshot.status);
        }

        @Override
        public int hashCode() {
            return Objects.hash(requestedLevel, effectiveLevel, protocol, status, source);
        }
    }

    /**
     * 本轮执行使用的专家身份快照（验收 §3 P1）。
     *
     * <p>会话元数据里的 {@code expertConfigVersion} 只在绑定时写入，说明的是"当前绑定
     * 的版本"，不能回答"这一轮到底用的哪一版 Prompt"。逐轮快照补上这个证据：
     * 改了专家 Prompt 之后，旧消息保留旧版本，新消息记录新版本，多次切换专家也可追溯。</p>
     */
    @Getter
    @Setter
    public static class ExpertSnapshot {
        /** 本轮使用的专家 ID。 */
        private String expertId;
        /** 本轮使用的专家配置版本（AgentDefinition.updatedAt）。 */
        private String configVersion;
        /** 本轮实际生效的模型与 Provider。 */
        private String model;
        private String provider;
        /** 本轮生效的工具白名单；空表示未收紧。 */
        private List<String> allowedTools;
    }

    @Getter
    @Setter
    /**
     * 生成图片的元数据（随消息持久化，前端用它渲染模型角标与预估成本）。
     *
     * <p>与 {@link #images} 按下标对应；用户上传图片不产生元数据，读取方必须按
     * "下标越界或字段缺失"处理为无元数据，不得用当前配置回填。</p>
     */
    public static class ImageMeta {
        /** 生成该图使用的图像模型登记名（如 seedream-5.0）。 */
        private String model;
        /** 单张预估成本（元）；null 或 ≤0 表示不展示。 */
        private Double cost;

        public ImageMeta() {}

        public ImageMeta(String model, Double cost) {
            this.model = model;
            this.cost = cost;
        }

    }

    @Getter
    @Setter
    /**
     * 生成视频的元数据（随消息持久化，前端用它渲染视频卡与预估成本，需求 VGI-16）。
     *
     * <p>与 {@link #videos} 按下标对应；读取方必须按"下标越界或字段缺失"处理为无元数据。</p>
     */
    public static class VideoMeta {
        /** 生成该视频使用的视频模型登记名（如 wan3.0-video）。 */
        private String model;
        /** 预估总成本（元）；null 或 ≤0 表示不展示。 */
        private Double cost;
        /** 时长（秒），未知时 null。 */
        private Integer durationSeconds;
        /** 帧率，未知时 null。 */
        private Integer fps;

        public VideoMeta() {}

        public VideoMeta(String model, Double cost, Integer durationSeconds, Integer fps) {
            this.model = model;
            this.cost = cost;
            this.durationSeconds = durationSeconds;
            this.fps = fps;
        }
    }

    @Getter
    @Setter
    /**
     * Token 消耗统计（内嵌于 Message，随会话持久化）。
     *
     * <p>语义说明：本统计始终对应<b>单次 LLM 调用</b>（即单次请求的 usage），
     * 不是"本轮累计"。累计值由前端按 TOKEN_USAGE SSE 事件自行累加。</p>
     *
     * <p>{@link #contextSource} 用于标记数据来源，取值见
     * {@link #SOURCE_PROVIDER_ACTUAL} / {@link #SOURCE_ESTIMATED} / {@link #SOURCE_UNKNOWN}。
     * 旧会话反序列化后该字段可能为 null，输出层应视为 {@link #SOURCE_UNKNOWN}。</p>
     *
     * <p>{@code ignoreUnknown} 保证回滚到旧版本时仍能读取含 {@code contextSegments} 的会话文件。</p>
     */
    @com.fasterxml.jackson.annotation.JsonIgnoreProperties(ignoreUnknown = true)
    public static class TokenUsage {
        /** Provider 响应返回的 usage，优先级最高 */
        public static final String SOURCE_PROVIDER_ACTUAL = "provider_actual";
        /** 本地估算值，展示时必须标注"约/本地估算" */
        public static final String SOURCE_ESTIMATED = "estimated";
        /** 无法确认来源，UI 不得伪装成准确统计 */
        public static final String SOURCE_UNKNOWN = "unknown";

        private int promptTokens;
        private int completionTokens;
        private int totalTokens;
        private Integer cachedTokens;
        private int modelContextWindow;
        private String contextSource;
        private String contextWindowSource;
        /**
         * 本次请求的上下文构成（系统提示词/工具/对话/MCP/技能）。
         *
         * <p>Provider 只返回总量，逐段值是请求期按字符量估算、再用实际 promptTokens
         * 归一化的结果，因此只用于展示比例，不能拿去和账单对账。旧会话为 null。</p>
         */
        private List<ContextSegment> contextSegments;
        /** {@code estimated_normalized}（按实测总量归一化）或 {@code estimated}（无实测，纯估算）。 */
        private String contextSegmentsSource;

        public TokenUsage() {}

        public TokenUsage(int promptTokens, int completionTokens, int totalTokens) {
            this(promptTokens, completionTokens, totalTokens, 0, SOURCE_PROVIDER_ACTUAL);
        }

        public TokenUsage(int promptTokens, int completionTokens, int totalTokens, int modelContextWindow) {
            this(promptTokens, completionTokens, totalTokens, modelContextWindow, SOURCE_PROVIDER_ACTUAL);
        }

        public TokenUsage(int promptTokens, int completionTokens, int totalTokens, int modelContextWindow,
                          String contextSource) {
            this.promptTokens = promptTokens;
            this.completionTokens = completionTokens;
            this.totalTokens = totalTokens;
            this.modelContextWindow = modelContextWindow;
            this.contextSource = contextSource != null ? contextSource : SOURCE_UNKNOWN;
            this.contextWindowSource = "fallback";
        }

        /**
         * 上下文构成的一段。
         *
         * <p>key 取 {@code system} / {@code tools} / {@code messages} / {@code mcp} / {@code skills}；
         * tokens 是该段归一化后的估算 token 数。</p>
         */
        @Getter
        @Setter
        public static class ContextSegment {
            private String key;
            private int tokens;

            public ContextSegment() {
            }

            public ContextSegment(String key, int tokens) {
                this.key = key;
                this.tokens = tokens;
            }
        }

    }

    public Message() {
    }

    public Message(String role, String content) {
        this.role = role;
        this.content = content;
    }

    // Getter 和 Setter 方法

    /**
     * 检查消息是否包含图片
     */
    public boolean hasImages() {
        return images != null && !images.isEmpty();
    }

    /**
     * 同步写入结构化快照与它的兼容投影。
     *
     * <p>两个字段必须一起更新：调用方只记得写其中一个时，刷新后的解释会与实时流不一致。</p>
     */
    public void setReasoningOutcome(ReasoningSnapshot snapshot, String detail) {
        this.reasoning = snapshot;
        this.reasoningStatus = snapshot != null ? snapshot.getStatus() : null;
        this.reasoningDetail = detail;
    }

    // Builder 方法
    public static Message system(String content) {
        return new Message("system", content);
    }

    public static Message user(String content) {
        return new Message("user", content);
    }

    /**
     * 创建带图片的用户消息
     */
    public static Message user(String content, List<String> images) {
        Message msg = new Message("user", content);
        msg.setImages(images);
        return msg;
    }

    public static Message assistant(String content) {
        return new Message("assistant", content);
    }

    @Override
    public boolean equals(Object other) {
        if (this == other) return true;
        if (!(other instanceof Message message)) return false;
        return createdAt == message.createdAt
                && Objects.equals(role, message.role)
                && Objects.equals(content, message.content)
                && Objects.equals(images, message.images)
                && Objects.equals(toolCalls, message.toolCalls)
                && Objects.equals(toolCallId, message.toolCallId)
                && Objects.equals(thinkingContent, message.thinkingContent)
                && Objects.equals(provenance, message.provenance)
                && Objects.equals(modelInfo, message.modelInfo)
                && Objects.equals(reasoningStatus, message.reasoningStatus)
                && Objects.equals(reasoningDetail, message.reasoningDetail)
                && Objects.equals(reasoning, message.reasoning);
    }

    @Override
    public int hashCode() {
        return Objects.hash(role, content, createdAt, images, toolCalls, toolCallId, thinkingContent,
                provenance, modelInfo, reasoningStatus, reasoningDetail, reasoning);
    }

    public static Message tool(String toolCallId, String content) {
        Message msg = new Message("tool", content);
        msg.setToolCallId(toolCallId);
        return msg;
    }
}
