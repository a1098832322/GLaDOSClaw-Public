package com.zl.ai.gladosclaw.tools;

import com.zl.ai.gladosclaw.agent.AgentExecutionContext;
import com.zl.ai.gladosclaw.config.AgentSecurityConfig;
import com.zl.ai.gladosclaw.config.Config;
import com.zl.ai.gladosclaw.logger.GladosClawLogger;
import com.zl.ai.gladosclaw.providers.VideoGenerationRequest;
import com.zl.ai.gladosclaw.providers.VideoGenerationResult;
import com.zl.ai.gladosclaw.providers.VideoGenerationService;
import com.zl.ai.gladosclaw.security.ApprovalPolicyEngine;
import com.zl.ai.gladosclaw.security.OperationApproval;
import com.zl.ai.gladosclaw.security.OperationDescriptor;
import com.zl.ai.gladosclaw.security.SecurityApprovalService;
import com.zl.ai.gladosclaw.security.SecurityGuard;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 视频生成工具（generate_video）：把「文生视频 / 图生视频 / 参考生视频 / 视频编辑」
 * 注册为文本对话模型可自主调用的工具，使视频生成与生图一样无缝融入对话（需求 VGI-14）。
 *
 * <p>职责边界（对齐 IGF D1）：只负责接收结构化参数 → 调 {@link VideoGenerationService}
 * → 返回引用 + 成本；上下文理解由模型通过 schema 完成，本工具不猜语义。</p>
 *
 * <p>成本护栏（需求 VGI-15 / VGI-18 / D4）：视频按秒计费、成本远高于生图，
 * 确认弹窗明确展示「预估时长 + 预估成本」；预估成本 ≤ {@code videoAutoApproveCost}
 * 阈值自动放行，否则走人工确认。本工具不声明可取消/可重试（{@link ToolCapability#forBuiltIn}
 * 已登记 EXTERNAL + 禁重试），视频失败必须人工重试，模型不得自动重跑。</p>
 *
 * <p>产物（需求 VGI-16 元数据锚点 + VGI-17 指代消解）：视频落盘为工作空间相对引用
 * 挂到 assistant 消息；工具结果文本返回引用 ID 作为「元数据锚点」，并提示模型下次
 * 视频编辑/延长时把该 ID 填进 {@code reference}，实现「上一段视频再改」的指代消解。
 * 视频<b>不</b>整段进多模态上下文。</p>
 */
public class GenerateVideoTool implements Tool, VideoProducingTool,
        ExecutionContextAware, SecurityApprovalAware, WorkspaceAware, MediaGenerationConfirmationAware {

    private static final GladosClawLogger logger = GladosClawLogger.getLogger("agent.tool");

    /** 单次视频生成段数上限（视频成本高，默认只支持单段）。 */
    public static final int MAX_N = 1;

    private final Config config;
    private final SecurityGuard securityGuard;
    private final VideoGenerationService videoService;
    private final GeneratedVideoStore videoStore;
    private final GeneratedImageStore imageStore;

    private volatile SecurityApprovalService approvalService;
    private volatile com.zl.ai.gladosclaw.agent.MediaGenerationConfirmationService mediaConfirmationService;
    private final ThreadLocal<String> approvalSessionKey = new ThreadLocal<>();
    private final ThreadLocal<String> executionWorkspace = new ThreadLocal<>();
    private final ThreadLocal<AgentExecutionContext> context = new ThreadLocal<>();

    private final ThreadLocal<List<GeneratedVideo>> generatedVideos = new ThreadLocal<>();

    public GenerateVideoTool(Config config, SecurityGuard securityGuard,
                             VideoGenerationService videoService,
                             GeneratedVideoStore videoStore,
                             GeneratedImageStore imageStore) {
        this.config = config;
        this.securityGuard = securityGuard;
        this.videoService = videoService;
        this.videoStore = videoStore;
        this.imageStore = imageStore;
    }

    @Override
    public String name() {
        return "generate_video";
    }

    @Override
    public String description() {
        return "生成或修改视频（文生视频 / 图生视频 / 视频编辑）。当用户要求生成视频、把图片变成动画、"
                + "或修改上一段已生成的视频时使用。"
                + "纯文生视频不填 reference；图生视频把 reference 填为首帧图片引用 ID；"
                + "视频编辑（改上一段视频）把 reference 填为上一段视频引用 ID。"
                + "视频按秒计费、成本远高于图片，务必先确认用户明确要视频且默认使用较短时长。"
                + "示例：\n"
                + "1) 用户「生成一段猫咪奔跑的 5 秒视频」→ generate_video({prompt:\"一只橘猫在草地上奔跑，写实风格\", duration:5})\n"
                + "2) 用户「把这张图变成视频」（首帧引用 uploads/generated-images/abc.png）→ generate_video({prompt:\"镜头缓慢推进，画面动起来\", reference:\"uploads/generated-images/abc.png\", duration:5})\n"
                + "3) 用户「上一段视频换成油画风格」（视频引用 uploads/generated-videos/xyz.mp4）→ generate_video({prompt:\"整体转为油画风格，保留原构图与动作\", reference:\"uploads/generated-videos/xyz.mp4\"})"
                + videoModelCatalogHint();
    }

    /**
     * 当前可用视频模型清单提示（含已保存的声明式 VIDEO 集成）。
     *
     * <p>动态拼进工具描述，AI 可用 {@code model} 参数点名；清单过长时截断，
     * 读取失败时提示省略 model 走自动选型。</p>
     */
    private String videoModelCatalogHint() {
        List<VideoGenerationService.VideoModelInfo> models;
        try {
            models = videoService.listVideoModels();
        } catch (RuntimeException e) {
            return "\n（当前无法读取已配置的视频模型清单，请省略 model 参数走自动选型。）";
        }
        if (models == null || models.isEmpty()) {
            return "\n（当前没有可用的视频模型：请先在「模型管理 → 视频模型」中登记后再调用；"
                    + "此时省略 model 参数即可。）";
        }
        int limit = 20;
        StringBuilder sb = new StringBuilder("\n当前可用的视频模型（可用 model 参数点名，省略则自动选型）：");
        for (int i = 0; i < models.size(); i++) {
            if (i >= limit) {
                sb.append("\n  … 其余 ").append(models.size() - limit).append(" 个");
                break;
            }
            VideoGenerationService.VideoModelInfo model = models.get(i);
            sb.append("\n  - ").append(model.name());
            sb.append(com.zl.ai.gladosclaw.providers.media.MediaAdapterContract.describe(videoService.definitionByName(model.name())));
            List<String> caps = new ArrayList<>();
            for (String capability : model.capabilities()) {
                switch (capability) {
                    case "t2v" -> caps.add("文生视频");
                    case "i2v" -> caps.add("图生视频");
                    case "r2v" -> caps.add("参考生视频");
                    case "video_edit" -> caps.add("视频编辑");
                    case "extend" -> caps.add("视频延长");
                    default -> { }
                }
            }
            if (!caps.isEmpty()) sb.append("（").append(String.join("/", caps)).append("）");
            if (model.async()) sb.append("·异步");
            if (model.costPerSecond() != null) {
                sb.append("·¥").append(fmtCost(model.costPerSecond())).append("/秒");
            }
        }
        return sb.toString();
    }

    @Override
    public Map<String, Object> parameters() {
        Map<String, Object> properties = new LinkedHashMap<>();
        properties.put("prompt", Map.of(
                "type", "string",
                "description", "正向提示词：具体画面与运动描述（主体、动作、镜头、风格、光影等），"
                        + "避免「高级、好看」这类抽象评价"));
        properties.put("reference", Map.of(
                "type", "string",
                "description", "图生视频填首帧图片引用 ID（uploads/generated-images/xxx.png）；"
                        + "视频编辑填上一段视频引用 ID（uploads/generated-videos/xxx.mp4）。纯文生视频不填"));
        properties.put("reference_role", Map.of("type", "string",
                "enum", List.of("firstFrame", "lastFrame", "referenceImages", "referenceVideo", "video"),
                "description", "素材角色（可选），须符合所选模型的适配声明；省略时优先采用声明中的必填角色"));
        properties.put("model", Map.of(
                "type", "string",
                "description", "视频模型名称（可选）：必须是当前可用的视频模型清单之一"
                        + "（见工具描述末尾的清单，含声明式集成 id）；省略则自动选型"));
        properties.put("duration", Map.of(
                "type", "integer",
                "description", "时长秒数（可选，默认 5；范围因模型而异，通常 2~15 或 2~30）。视频按秒计费，尽量短"));
        properties.put("resolution", Map.of(
                "type", "string",
                "description", "分辨率（可选），如 1080P / 720P / 480P；MiniMax 需 768P 或 2K"));
        properties.put("ratio", Map.of(
                "type", "string",
                "description", "宽高比（可选），如 16:9 / 9:16 / 1:1 / 4:3 / 3:4"));
        properties.put("seed", Map.of(
                "type", "integer",
                "description", "随机种子（可选）"));
        properties.put("watermark", Map.of(
                "type", "boolean",
                "description", "是否添加水印（可选，默认不加）"));
        properties.put("audio", Map.of(
                "type", "boolean",
                "description", "是否生成音频（可选，默认按模型）"));

        properties.put("options", Map.of("type", "object", "description", "所选适配包声明的扩展参数，名称、类型和范围见模型能力声明"));
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("type", "object");
        params.put("properties", properties);
        params.put("required", List.of("prompt"));
        return params;
    }

    @Override
    public String execute(Map<String, Object> args) throws ToolException {
        String prompt = requireText(args.get("prompt"), "视频描述（prompt）不能为空");
        String reference = text(args.get("reference"));
        String model = text(args.get("model"));
        Integer duration = parseDuration(args.get("duration"));
        String resolution = text(args.get("resolution"));
        String ratio = text(args.get("ratio"));
        Long seed = parseSeed(args.get("seed"));
        Boolean watermark = bool(args.get("watermark"));
        Boolean audio = bool(args.get("audio"));

        VideoGenerationRequest request = new VideoGenerationRequest(prompt);
        if (args.get("options") instanceof Map<?, ?> options) request.setOptions(com.zl.ai.gladosclaw.providers.media.MediaAdapterCatalog.JSON.convertValue(options, new com.fasterxml.jackson.core.type.TypeReference<Map<String, Object>>() {}));
        request.setModelName(model);
        request.setDuration(duration);
        request.setResolution(resolution);
        request.setRatio(ratio);
        request.setSeed(seed);
        request.setWatermark(watermark);
        request.setAudio(audio);

        boolean hasReference = reference != null && !reference.isBlank();
        if (hasReference) {
            request.setMedia(List.of(resolveReferenceMedia(reference.trim(), model, text(args.get("reference_role")))));
        }

        // 成本护栏（VGI-15/VGI-18）：预估时长 + 预估成本，阈值内自动放行，否则人工确认。
        Double estimatedCost = videoService.estimateCost(request);
        String approvalError = approve(request, estimatedCost);
        if (approvalError != null) {
            throw new SecurityException(approvalError);
        }

        VideoGenerationResult result = videoService.generate(request);
        List<VideoGenerationResult.VideoOutput> outputs =
                result == null || result.getVideos() == null ? List.of() : result.getVideos();
        if (outputs.isEmpty()) {
            throw new IllegalStateException("视频生成未返回任何视频");
        }

        String actor = actorId();
        String modelUsed = result.getModelUsed() == null ? "" : result.getModelUsed();
        List<GeneratedVideo> produced = new ArrayList<>();
        try {
            for (VideoGenerationResult.VideoOutput output : outputs) {
                GeneratedVideoStore.StoredVideo stored = videoStore.store(
                        output.getMimeType(), output.getBase64Data(), actor);
                produced.add(new GeneratedVideo(stored.reference(), modelUsed,
                        result.getEstimatedCost(), output.getDurationSeconds(), output.getFps()));
            }
        } catch (RuntimeException persistFailure) {
            for (GeneratedVideo video : produced) {
                videoStore.deleteQuietly(video.videoReference());
            }
            logger.error("generate_video persistence failed; rolled back", Map.of(
                    "count", produced.size(),
                    "error", persistFailure.getMessage() == null
                            ? persistFailure.getClass().getSimpleName() : persistFailure.getMessage()));
            throw persistFailure;
        }

        generatedVideos.set(produced);
        return buildResultText(produced, modelUsed, result.getEstimatedCost());
    }

    // ==================== 参考媒体解析（VGI-17 指代消解） ====================

    /**
     * 把 reference 引用 ID 解析为语义媒体：视频引用 → VIDEO（视频编辑），
     * 图片引用 → FIRST_FRAME（图生视频）。按目录前缀确定性判断，不做语义猜测。
     */
    private VideoGenerationRequest.VideoMedia resolveReferenceMedia(String reference, String model, String requestedRole) {
        boolean video = reference.startsWith(GeneratedVideoStore.RELATIVE_PREFIX);
        var kind = referenceKind(model, requestedRole, video);
        if (video) {
            var media = videoStore.readReference(reference);
            media.setKind(kind);
            return media;
        }
        // 图片引用：生成图 / 用户参考图，作为首帧
        com.zl.ai.gladosclaw.providers.ImageGenerationRequest.ImageInput image =
                imageStore.readReference(reference);
        String mime = image.getMimeType() == null ? "image/png" : image.getMimeType();
        if (image.hasBase64()) {
            return VideoGenerationRequest.VideoMedia.image(
                    kind, mime, image.getBase64Data());
        }
        return VideoGenerationRequest.VideoMedia.imageUrl(
                kind, mime, image.getUrl());
    }

    private VideoGenerationRequest.MediaKind referenceKind(String model, String requestedRole, boolean video) {
        List<String> roles = video ? List.of("video", "referenceVideo") : List.of("firstFrame", "referenceImages", "lastFrame");
        var definition = model == null ? null : videoService.definitionByName(model);
        var binding = definition == null ? null : definition.getMediaAdapter();
        String role = requestedRole;
        if (role == null && binding != null) {
            var inputs = binding.selected().getInputs();
            role = roles.stream().filter(r -> inputs.containsKey(r) && inputs.get(r).getMax() > 0 && inputs.get(r).getMin() > 0)
                    .findFirst().orElseGet(() -> roles.stream().filter(r -> inputs.containsKey(r) && inputs.get(r).getMax() > 0).findFirst().orElse(null));
        }
        if (role == null) role = roles.get(0);
        if (!roles.contains(role) || (binding != null && (!binding.selected().getInputs().containsKey(role)
                || binding.selected().getInputs().get(role).getMax() < 1)))
            throw new IllegalArgumentException("素材角色不符合所选模型的适配声明：" + role);
        return switch (role) {
            case "lastFrame" -> VideoGenerationRequest.MediaKind.LAST_FRAME;
            case "referenceImages" -> VideoGenerationRequest.MediaKind.REFERENCE_IMAGE;
            case "referenceVideo" -> VideoGenerationRequest.MediaKind.REFERENCE_VIDEO;
            case "video" -> VideoGenerationRequest.MediaKind.VIDEO;
            default -> VideoGenerationRequest.MediaKind.FIRST_FRAME;
        };
    }

    // ==================== 确认与审批（VGI-15 / VGI-18） ====================

    private String approve(VideoGenerationRequest request, Double estimatedCost) {
        AgentExecutionContext ctx = context.get();
        OperationDescriptor operation = OperationDescriptor.builder(name(),
                        OperationDescriptor.OperationKind.NETWORK_REQUEST)
                .action("generate_video")
                .externalSideEffect(true)
                .risk(OperationDescriptor.Risk.NORMAL)
                .withinWorkspace(true)
                .authority(ctx, approvalSessionKey.get())
                .build();

        double threshold = config.getAgent().getVideoAutoApproveCost();
        boolean thresholdAutoAllowed = threshold > 0 && estimatedCost != null && estimatedCost <= threshold;
        if (thresholdAutoAllowed) {
            if (approvalService != null) {
                approvalService.recordAutoAllowed(approvalSessionKey.get(), ctx, operation,
                        new ApprovalPolicyEngine.PolicyDecision(
                                ApprovalPolicyEngine.Decision.ALLOW, "VIDEO_COST_THRESHOLD",
                                "预估成本 ¥" + fmtCost(estimatedCost) + " ≤ 阈值 ¥" + fmtCost(threshold)
                                        + "，自动放行",
                                List.of(), AgentSecurityConfig.ApprovalMode.AUTO, List.of(), List.of()));
            }
            return null;
        }
        if (mediaConfirmationService != null) {
            String model = request.getModelName();
            VideoGenerationService.VideoExecutionPlan plan = videoService.resolvePlan(request);
            if ((model == null || model.isBlank()) && plan != null) model = plan.modelName();
            String cost = estimatedCost == null ? "费用未知" : "预估 ¥" + fmtCost(estimatedCost);
            String summary = "生成 " + (request.getDuration() == null ? 5 : request.getDuration()) + " 秒视频"
                    + (request.getResolution() == null || request.getResolution().isBlank() ? "" : "，分辨率 " + request.getResolution())
                    + (request.getRatio() == null || request.getRatio().isBlank() ? "" : "，比例 " + request.getRatio());
            var decision = mediaConfirmationService.request(approvalSessionKey.get(),
                    com.zl.ai.gladosclaw.agent.MediaGenerationConfirmationService.MediaKind.VIDEO,
                    name(), model, request.getPrompt(), cost, estimatedCost != null, summary,
                    ctx == null ? null : ctx.cancellationToken());
            if (decision == com.zl.ai.gladosclaw.agent.MediaGenerationConfirmationService.Decision.DENIED) {
                return "用户拒绝了本次生视频费用确认，未执行生视频。";
            }
        }
        return OperationApproval.check(securityGuard, approvalService, approvalSessionKey.get(),
                ctx, operation, buildJustification(request, estimatedCost),
                buildCommand(request, estimatedCost), workspaceDir());
    }

    private String buildJustification(VideoGenerationRequest request, Double estimatedCost) {
        StringBuilder sb = new StringBuilder();
        sb.append("AI 请求生成视频");
        if (request.getDuration() != null) {
            sb.append(" ").append(request.getDuration()).append(" 秒");
        }
        if (estimatedCost != null) {
            sb.append("，预估成本 ¥").append(fmtCost(estimatedCost));
        }
        sb.append("：").append(truncate(request.getPrompt(), 60));
        return sb.toString();
    }

    private String buildCommand(VideoGenerationRequest request, Double estimatedCost) {
        return "generate_video"
                + (request.getDuration() != null ? " duration=" + request.getDuration() : "")
                + (estimatedCost != null ? " cost=¥" + fmtCost(estimatedCost) : "")
                + " prompt=" + truncate(request.getPrompt(), 80);
    }

    // ==================== 结果文本（VGI-16 元数据锚点） ====================

    private String buildResultText(List<GeneratedVideo> produced, String modelUsed, Double cost) {
        StringBuilder sb = new StringBuilder();
        sb.append("已生成视频 ").append(produced.size()).append(" 段");
        if (modelUsed != null && !modelUsed.isBlank()) {
            sb.append("（模型 ").append(modelUsed).append("）");
        }
        GeneratedVideo first = produced.get(0);
        if (first.durationSeconds() != null) {
            sb.append("，时长 ").append(first.durationSeconds()).append(" 秒");
        }
        if (cost != null && cost > 0) {
            sb.append("，预估 ¥").append(fmtCost(cost));
        }
        sb.append("。\n");
        for (GeneratedVideo video : produced) {
            sb.append("引用: ").append(video.videoReference()).append("\n");
        }
        sb.append("如需基于这段视频继续修改（视频编辑/延长），下次调用 generate_video 时把 reference 填为上面的引用 ID。");
        return sb.toString();
    }

    // ==================== 上下文与身份 ====================

    private String actorId() {
        AgentExecutionContext ctx = context.get();
        return ctx != null && ctx.actorId() != null && !ctx.actorId().isBlank()
                ? ctx.actorId() : "local:default";
    }

    private String workspaceDir() {
        String base = executionWorkspace.get();
        return base == null || base.isBlank() ? config.getWorkspacePath() : base;
    }

    // ==================== 参数解析 ====================

    private static String requireText(Object value, String message) {
        if (value == null || String.valueOf(value).isBlank()) {
            throw new IllegalArgumentException(message);
        }
        return String.valueOf(value).trim();
    }

    private static String text(Object value) {
        if (value == null) return null;
        String s = String.valueOf(value).trim();
        return s.isBlank() ? null : s;
    }

    private static Boolean bool(Object value) {
        if (value instanceof Boolean b) return b;
        if (value instanceof String s && !s.isBlank()) return Boolean.parseBoolean(s.trim());
        return null;
    }

    private static Integer parseDuration(Object value) {
        if (value == null) return null;
        int d;
        if (value instanceof Number number) {
            d = number.intValue();
        } else if (value instanceof String s && !s.isBlank()) {
            try {
                d = Integer.parseInt(s.trim());
            } catch (NumberFormatException ignored) {
                return null;
            }
        } else {
            return null;
        }
        if (d < 1 || d > 60) {
            throw new IllegalArgumentException("视频时长 duration 必须在 1~60 秒之间，当前 " + d);
        }
        return d;
    }

    private static Long parseSeed(Object value) {
        if (value == null) return null;
        if (value instanceof Number number) return number.longValue();
        if (value instanceof String s && !s.isBlank()) {
            try {
                return Long.parseLong(s.trim());
            } catch (NumberFormatException ignored) {
                return null;
            }
        }
        return null;
    }

    private static String fmtCost(double value) {
        if (value >= 0.01) return String.format(Locale.ROOT, "%.2f", value);
        return String.format(Locale.ROOT, "%.4f", value);
    }

    private static String truncate(String value, int max) {
        if (value == null) return "";
        return value.length() <= max ? value : value.substring(0, max) + "…";
    }

    // ==================== VideoProducingTool ====================

    @Override
    public List<GeneratedVideo> drainGeneratedVideos() {
        List<GeneratedVideo> videos = generatedVideos.get();
        generatedVideos.remove();
        return videos == null ? List.of() : videos;
    }

    // ==================== Aware 注入 ====================

    @Override public void setExecutionContext(AgentExecutionContext context) {
        if (context == null) this.context.remove(); else this.context.set(context);
    }
    @Override public void clearExecutionContext() { context.remove(); }

    @Override public void setApprovalService(SecurityApprovalService service) { this.approvalService = service; }
    @Override public void setApprovalSessionKey(String sessionKey) { approvalSessionKey.set(sessionKey); }
    @Override public void setApprovalExecutionContext(AgentExecutionContext context) {
        if (context == null) this.context.remove(); else this.context.set(context);
    }
    @Override public void clearApprovalContext() {
        approvalSessionKey.remove();
        context.remove();
    }

    @Override
    public void setMediaGenerationConfirmationService(
            com.zl.ai.gladosclaw.agent.MediaGenerationConfirmationService service) {
        this.mediaConfirmationService = service;
    }

    @Override public void setExecutionWorkspace(String workspace) {
        if (workspace == null) executionWorkspace.remove(); else executionWorkspace.set(workspace);
    }
    @Override public void clearExecutionWorkspace() { executionWorkspace.remove(); }
}
