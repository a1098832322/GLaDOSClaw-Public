package com.zl.ai.gladosclaw.tools;

import com.zl.ai.gladosclaw.agent.AgentExecutionContext;
import com.zl.ai.gladosclaw.config.AgentSecurityConfig;
import com.zl.ai.gladosclaw.config.Config;
import com.zl.ai.gladosclaw.logger.GladosClawLogger;
import com.zl.ai.gladosclaw.providers.CostQuote;
import com.zl.ai.gladosclaw.providers.ImageGenerationRequest;
import com.zl.ai.gladosclaw.providers.ImageGenerationResult;
import com.zl.ai.gladosclaw.providers.ImageGenerationService;
import com.zl.ai.gladosclaw.providers.Message;
import com.zl.ai.gladosclaw.security.ApprovalPolicyEngine;
import com.zl.ai.gladosclaw.security.OperationApproval;
import com.zl.ai.gladosclaw.security.OperationDescriptor;
import com.zl.ai.gladosclaw.security.SecurityApprovalService;
import com.zl.ai.gladosclaw.security.SecurityGuard;

import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 生图工具（generate_image）：把「生图 / 改图」注册为文本对话模型可自主调用的工具，
 * 使「正常文本对话 + 生图 + 改图」在同一个 ReAct 回路里无缝融合（需求 IGF-01~10）。
 *
 * <p>职责边界（D1）：只负责接收结构化参数 → 调现有生图服务 → 返回引用 + 成本；
 * 上下文理解由模型通过 schema + 多模态上下文完成，本工具不猜语义。</p>
 *
 * <p>安全护栏（D2/D3/D8）：</p>
 * <ul>
 *   <li>确认粒度 = 一次工具调用（与张数无关）；预估成本 ≤ 阈值自动放行，否则走人工确认；</li>
 *   <li>改图（I2I）确认弹窗额外强调「可能产生多次生成」；</li>
 *   <li>本工具不声明可取消/可重试（{@link ToolCapability#forBuiltIn} 已登记），
 *       生图失败必须人工重试，模型不得因「结果不满意」自动重跑。</li>
 * </ul>
 *
 * <p>产物双通道：</p>
 * <ul>
 *   <li>{@link ImageProducingTool}：工作空间相对引用 + 模型 + 单张成本，挂到 assistant 消息供前端展示；</li>
 *   <li>{@link ImageAttachingTool}：主模型支持多模态时，把生成图绝对路径回传给 ReAct 回路，
 *       作为多模态 image content 进入上下文，使下一轮「再改改」能真正看图理解（D7）。</li>
 * </ul>
 */
public class GenerateImageTool implements Tool, ImageProducingTool, ImageAttachingTool,
        ImageModelAware, ExecutionContextAware, SecurityApprovalAware, WorkspaceAware,
        MediaGenerationConfirmationAware {

    private static final GladosClawLogger logger = GladosClawLogger.getLogger("agent.tool");

    /** 单次生图张数上限（qwen 系列支持到 6，见 IGF-10）。 */
    public static final int MAX_N = 6;

    /** 工具基础描述（不含动态模型清单）；{@link #description()} 在其后追加当前可点名模型。 */
    private static final String BASE_DESCRIPTION =
            "生成或修改图片（文生图 T2I / 图生图 I2I）。当用户要求画图、生成图片、或修改上一张已生成的图片时使用。"
                    + "纯生图（T2I）不填 reference；改图（I2I）必须把 reference 填为上一张生成图的引用 ID。"
                    + "用户给出主观模糊反馈（如「整体不够高级」「差点意思」「再精致点」）时，不要照搬原话，"
                    + "而是翻译成具体的视觉改动：对比度与影调、色彩倾向、构图与留白、材质与细节、光影层次等。"
                    + "示例：\n"
                    + "1) 用户「画一只坐在窗边的橘猫」→ generate_image({prompt:\"一只橘猫坐在窗边，午后阳光，写实摄影风格\"})\n"
                    + "2) 用户「手型不自然，再改改」（上一张引用 uploads/generated-images/abc.png）→ generate_image({prompt:\"保持原图构图，手部自然放松，五指分开\", reference:\"uploads/generated-images/abc.png\", negative_prompt:\"畸形手指、多余手指、手指粘连\"})\n"
                    + "3) 用户「生成 4 张候选」→ generate_image({prompt:\"...\", n:4})\n"
                    + "4) 用户「整体不够高级」（上一张引用 uploads/generated-images/abc.png）→ generate_image({prompt:\"提升画面质感：增加明暗对比与柔和高光，背景留白，主体边缘更锐利，配色改为低饱和高级灰调\", reference:\"uploads/generated-images/abc.png\"})";

    private final Config config;
    private final SecurityGuard securityGuard;
    private final ImageGenerationService imageService;
    private final GeneratedImageStore imageStore;
    /** 识图模型独立路由（IGF-12）：主模型不支持 vision 时，用识图模型转述生成图内容。 */
    private final VisionModelRouter visionRouter;

    private volatile SecurityApprovalService approvalService;
    private volatile com.zl.ai.gladosclaw.agent.MediaGenerationConfirmationService mediaConfirmationService;
    private final ThreadLocal<String> approvalSessionKey = new ThreadLocal<>();
    private final ThreadLocal<String> executionWorkspace = new ThreadLocal<>();
    private final ThreadLocal<String> preferredImageModel = new ThreadLocal<>();
    private final ThreadLocal<AgentExecutionContext> context = new ThreadLocal<>();

    private final ThreadLocal<List<GeneratedImage>> generatedImages = new ThreadLocal<>();
    private final ThreadLocal<List<String>> attachedImagePaths = new ThreadLocal<>();

    public GenerateImageTool(Config config, SecurityGuard securityGuard,
                             ImageGenerationService imageService, GeneratedImageStore imageStore,
                             VisionModelRouter visionRouter) {
        this.config = config;
        this.securityGuard = securityGuard;
        this.imageService = imageService;
        this.imageStore = imageStore;
        this.visionRouter = visionRouter;
    }

    @Override
    public String name() {
        return "generate_image";
    }

    @Override
    public String description() {
        return BASE_DESCRIPTION + imageModelCatalogHint();
    }

    /**
     * 已配置生图模型清单提示（需求：工具需让 AI 看到可点名的模型）。
     *
     * <p>动态拼进工具描述：AI 每次都看得到当前有哪些生图模型、各自支持文生图/图生图，
     * 从而可用 {@code model} 参数直接点名；无需额外查询往返。清单过长时截断，避免描述膨胀。</p>
     */
    private String imageModelCatalogHint() {
        List<ImageGenerationService.ImageModelInfo> models;
        try {
            models = imageService.listImageModels();
        } catch (RuntimeException e) {
            return "\n（当前无法读取已配置的生图模型清单，请省略 model 参数走自动选型。）";
        }
        if (models.isEmpty()) {
            return "\n（当前没有可用的生图模型：请先在「模型管理 → 生图模型」中登记后再调用；"
                    + "此时省略 model 参数即可。）";
        }
        int limit = 20;
        StringBuilder sb = new StringBuilder("\n当前已配置的生图模型（可用 model 参数点名，省略则自动选型）：");
        for (int i = 0; i < models.size(); i++) {
            if (i >= limit) {
                sb.append("\n  … 其余 ").append(models.size() - limit).append(" 个");
                break;
            }
            ImageGenerationService.ImageModelInfo model = models.get(i);
            sb.append("\n  - ").append(model.name());
            sb.append(com.zl.ai.gladosclaw.providers.media.MediaAdapterContract.describe(imageService.definitionByName(model.name())));
            List<String> caps = new ArrayList<>();
            if (model.capabilities().contains("t2i")) caps.add("文生图");
            if (model.capabilities().contains("i2i")) caps.add("图生图");
            if (!caps.isEmpty()) sb.append("（").append(String.join("/", caps)).append("）");
            if (model.async()) sb.append("·异步");
            if (model.costPerImage() != null) sb.append("·¥").append(fmtCost(model.costPerImage()));
        }
        return sb.toString();
    }

    @Override
    public Map<String, Object> parameters() {
        Map<String, Object> properties = new LinkedHashMap<>();
        properties.put("prompt", Map.of(
                "type", "string",
                "description", "正向提示词：具体视觉描述（主体、动作、风格、构图、光影、材质等），"
                        + "避免「高级、好看」这类抽象评价；改图时把主观模糊反馈转成具体视觉改动"));
        properties.put("negative_prompt", Map.of(
                "type", "string",
                "description", "负面提示词（可选）：用具体视觉负面词，如「畸形手指、多余手指、手指粘连、"
                        + "画面扭曲」，不要用「不自然」这类抽象词"));
        properties.put("reference", Map.of(
                "type", "string",
                "description", "改图（图生图）时引用上一张生成图的引用 ID（形如 uploads/generated-images/xxx.png）。"
                        + "纯生图不填此项"));
        properties.put("model", Map.of(
                "type", "string",
                "description", "生图模型名称（可选）：必须是当前已配置的生图模型之一"
                        + "（见工具描述末尾的清单）；省略则自动选型。"
                        + "改图（I2I）请选清单中标注支持「图生图」的模型"));
        properties.put("n", Map.of(
                "type", "integer",
                "description", "生成张数（可选，默认 1，最多 " + MAX_N + "）"));
        properties.put("size", Map.of(
                "type", "string",
                "description", "画面尺寸（可选），如 1024x1024；省略则用模型默认"));

        properties.put("options", Map.of("type", "object", "description", "所选适配包声明的扩展参数，名称、类型和范围见模型能力声明"));
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("type", "object");
        params.put("properties", properties);
        params.put("required", List.of("prompt"));
        return params;
    }

    @Override
    public String execute(Map<String, Object> args) throws ToolException {
        String prompt = requireText(args.get("prompt"), "生图描述（prompt）不能为空");
        String negativePrompt = text(args.get("negative_prompt"));
        String reference = text(args.get("reference"));
        String requestedModel = text(args.get("model"));
        int n = parseCount(args.get("n"));
        String size = validateSize(text(args.get("size")));

        ImageGenerationRequest request = new ImageGenerationRequest(prompt);
        if (args.get("options") instanceof Map<?, ?> options) request.setOptions(com.zl.ai.gladosclaw.providers.media.MediaAdapterCatalog.JSON.convertValue(options, new com.fasterxml.jackson.core.type.TypeReference<Map<String, Object>>() {}));
        request.setNegativePrompt(negativePrompt);
        if (args.containsKey("n")) request.setCount(n);
        request.setSize(size);
        // 点名模型优先级：显式 model 参数 > 会话级 preferredImageModel；均空则自动选型。
        String model = resolveImageModel(requestedModel, preferredImageModel.get(),
                availableImageModelNames());
        if (model != null) {
            request.setModelName(model);
        }

        boolean isImageToImage = reference != null && !reference.isBlank();
        if (isImageToImage) {
            ImageGenerationRequest.ImageInput ref = imageStore.readReference(reference.trim());
            request.setReferenceImages(List.of(ref));
        }

        // 确认（D2/D2-b/§8.4）：预估成本 ≤ 阈值自动放行，否则走人工确认；改图额外强调「可能多次生成」。
        // 费用三态：未知 ≠ 0——未知费用不得被阈值当 0 放行（见 approve 的费用裁决）。
        CostQuote costQuote = imageService.quoteCost(request);
        boolean costNeedsConfirmation = imageService.requiresCostConfirmation(request);
        String approvalError = approve(request, costQuote, costNeedsConfirmation, isImageToImage);
        if (approvalError != null) {
            throw new SecurityException(approvalError);
        }

        ImageGenerationResult result = imageService.generate(request);
        List<ImageGenerationResult.ImageOutput> outputs = result == null || result.getImages() == null
                ? List.of() : result.getImages();
        if (outputs.isEmpty()) {
            throw new IllegalStateException("生图未返回任何图片");
        }

        String actor = actorId();
        String modelUsed = result.getModelUsed() == null ? "" : result.getModelUsed();
        Double perImage = perImageCost(result, outputs.size());
        List<GeneratedImage> produced = new ArrayList<>();
        List<GeneratedImageStore.StoredImage> storedImages = new ArrayList<>();
        List<String> visionPaths = new ArrayList<>();
        boolean attachVision = currentModelSupportsVision();
        try {
            for (ImageGenerationResult.ImageOutput output : outputs) {
                GeneratedImageStore.StoredImage stored = imageStore.store(
                        output.getMimeType(), output.getBase64Data(), actor);
                storedImages.add(stored);
                produced.add(new GeneratedImage(stored.reference(), modelUsed, perImage));
                if (attachVision) {
                    visionPaths.add(absolutePath(stored.reference()));
                }
            }
        } catch (RuntimeException persistFailure) {
            for (GeneratedImage image : produced) {
                imageStore.deleteQuietly(image.imageReference());
            }
            logger.error("generate_image persistence failed; rolled back batch", Map.of(
                    "count", produced.size(),
                    "error", persistFailure.getMessage() == null
                            ? persistFailure.getClass().getSimpleName() : persistFailure.getMessage()));
            throw persistFailure;
        }

        generatedImages.set(produced);
        if (!visionPaths.isEmpty()) {
            attachedImagePaths.set(visionPaths);
        }
        // IGF-12：主模型不支持 vision 时，用识图模型转述生成图内容作为文字锚点，
        // 支撑下一轮「再改改」的指代与改图意图。
        List<String> transcriptions = attachVision ? List.of() : transcribeForNonVision(storedImages);
        return buildResultText(produced, modelUsed, perImage, isImageToImage, transcriptions);
    }

    // ==================== 确认与审批（D2 / D2-b / D8） ====================

    /**
     * 两级裁决（需求 §8.4）：<b>费用</b>与<b>安全授权</b>是两件事，分开判定。
     *
     * <ol>
     *   <li>费用裁决：只有「有确定预估」的报价才适用成本阈值自动放行——费用未知时
     *       {@link CostQuote#amount()} 为 null，绝不等于 0，因此不会被阈值当免费放行；</li>
     *   <li>安全授权：照旧走 {@link OperationApproval}（模式矩阵、规则命中、审计模型）。</li>
     * </ol>
     *
     * <p>FULL_AUTO 不能绕过明确要求的费用确认：该模式下没有人工确认环节，
     * 费用未知的云端生图直接拒绝并说明补救方式，而不是静默按 0 执行。</p>
     */
    private String approve(ImageGenerationRequest request, CostQuote quote,
                           boolean costNeedsConfirmation, boolean isImageToImage) {
        AgentExecutionContext ctx = context.get();
        OperationDescriptor operation = OperationDescriptor.builder(name(),
                        OperationDescriptor.OperationKind.NETWORK_REQUEST)
                .action("generate_image")
                .externalSideEffect(true)
                .risk(OperationDescriptor.Risk.NORMAL)
                .withinWorkspace(true)
                .authority(ctx, approvalSessionKey.get())
                .build();

        double threshold = config.getAgent().getImageAutoApproveCost();
        boolean thresholdAutoAllowed = !costNeedsConfirmation && quote.isKnown()
                && threshold > 0 && quote.amount() <= threshold;
        if (thresholdAutoAllowed) {
            if (approvalService != null) {
                approvalService.recordAutoAllowed(approvalSessionKey.get(), ctx, operation,
                        new ApprovalPolicyEngine.PolicyDecision(
                                ApprovalPolicyEngine.Decision.ALLOW, "IMAGE_COST_THRESHOLD",
                                "预估成本 ¥" + fmtCost(quote.amount()) + " ≤ 阈值 ¥"
                                        + fmtCost(threshold) + "，自动放行",
                                List.of(), AgentSecurityConfig.ApprovalMode.AUTO, List.of(), List.of()));
            }
            return null;
        }
        if (costNeedsConfirmation && fullAutoMode()) {
            logger.warn("generate_image refused: unknown cost under FULL_AUTO", Map.of(
                    "reason", String.valueOf(quote.note()),
                    "count", request.effectiveCount()));
            return "本次生图费用未知（" + quote.note() + "），FULL_AUTO 模式下不会静默放行未知费用："
                    + "请为该模型配置单价，或切换到需要人工确认的模式后重试。";
        }
        if (!thresholdAutoAllowed && mediaConfirmationService != null) {
            String model = request.getModelName();
            ImageGenerationService.ImageExecutionPlan plan = imageService.resolvePlan(request);
            if ((model == null || model.isBlank()) && plan != null) model = plan.modelName();
            String cost = quote.display();
            String summary = "生成 " + request.effectiveCount() + " 张图片"
                    + (isImageToImage ? "（基于参考图修改）" : "")
                    + (request.getSize() == null || request.getSize().isBlank() ? "" : "，尺寸 " + request.getSize());
            var decision = mediaConfirmationService.request(approvalSessionKey.get(),
                    com.zl.ai.gladosclaw.agent.MediaGenerationConfirmationService.MediaKind.IMAGE,
                    name(), model, request.getPrompt(), cost, quote.isKnown(), summary,
                    ctx == null ? null : ctx.cancellationToken());
            if (decision == com.zl.ai.gladosclaw.agent.MediaGenerationConfirmationService.Decision.DENIED) {
                return "用户拒绝了本次生图费用确认，未执行生图。";
            }
        }
        return OperationApproval.check(securityGuard, approvalService, approvalSessionKey.get(),
                ctx, operation, buildJustification(request, quote, isImageToImage),
                buildCommand(request, quote), workspaceDir());
    }

    /**
     * 当前是否处于 FULL_AUTO（执行期快照优先，与 {@link OperationApproval} 的取值口径一致）。
     */
    private boolean fullAutoMode() {
        AgentExecutionContext ctx = context.get();
        if (ctx != null && ctx.toolInvocationPolicy() != null
                && ctx.toolInvocationPolicy().approvalPolicyVersion() != null
                && !ctx.toolInvocationPolicy().approvalPolicyVersion().isBlank()) {
            return ctx.toolInvocationPolicy().approvalMode()
                    == AgentSecurityConfig.ApprovalMode.FULL_AUTO;
        }
        return securityGuard != null && securityGuard.securityConfig() != null
                && securityGuard.securityConfig().getApprovalMode()
                == AgentSecurityConfig.ApprovalMode.FULL_AUTO;
    }

    private String buildJustification(ImageGenerationRequest request, CostQuote quote,
                                      boolean isImageToImage) {
        StringBuilder sb = new StringBuilder();
        sb.append("AI 请求生图 ").append(request.effectiveCount()).append(" 张，")
                .append(quote.display());
        if (!quote.isKnown()) {
            sb.append("（模型未提供单价，实际支出无法预估）");
        }
        sb.append("：").append(truncate(request.getPrompt(), 60));
        if (isImageToImage) {
            sb.append("（本次为改图，可能产生多次生成）");
        }
        return sb.toString();
    }

    private String buildCommand(ImageGenerationRequest request, CostQuote quote) {
        return "generate_image n=" + request.effectiveCount()
                + " cost=" + (quote.isKnown() ? "¥" + fmtCost(quote.amount()) : "未知")
                + " prompt=" + truncate(request.getPrompt(), 80);
    }

    // ==================== 结果文本（IGF-04 元数据锚点） ====================

    private String buildResultText(List<GeneratedImage> produced, String modelUsed, Double perImage,
                                   boolean isImageToImage, List<String> transcriptions) {
        StringBuilder sb = new StringBuilder();
        sb.append("已").append(isImageToImage ? "改" : "生成").append("图 ")
                .append(produced.size()).append(" 张");
        if (modelUsed != null && !modelUsed.isBlank()) {
            sb.append("（模型 ").append(modelUsed).append("）");
        }
        if (perImage != null && perImage > 0) {
            sb.append("，单张预估 ¥").append(fmtCost(perImage));
        }
        sb.append("。\n");
        for (int i = 0; i < produced.size(); i++) {
            sb.append("引用: ").append(produced.get(i).imageReference()).append("\n");
            if (i < transcriptions.size() && transcriptions.get(i) != null
                    && !transcriptions.get(i).isBlank()) {
                sb.append("图片内容（识图模型转述）：").append(truncate(transcriptions.get(i), 400)).append("\n");
            }
        }
        sb.append("如需基于上一张图改图，下次调用 generate_image 时把 reference 填为上面的引用 ID。");
        return sb.toString();
    }

    // ==================== 识图降级转述（IGF-12） ====================

    /**
     * 主模型不支持 vision 时，用识图模型逐张转述生成图内容作为文字锚点。
     *
     * <p>降级链路有损但可用：主模型看不到原图，只能靠转述文字理解「手型不自然」
     * 「把左边的人去掉」等改图意图。任一转述失败都返回空串（不阻塞生图结果），
     * 由 {@link #buildResultText} 静默跳过。</p>
     */
    private List<String> transcribeForNonVision(List<GeneratedImageStore.StoredImage> storedImages) {
        if (storedImages == null || storedImages.isEmpty()) return List.of();
        String visionModel = config.getAgent().getVisionModel();
        if (visionModel == null || visionModel.isBlank()) return List.of();
        VisionModelRouter.VisionRoute route;
        try {
            route = visionRouter == null ? null : visionRouter.resolve(visionModel);
        } catch (RuntimeException e) {
            logger.warn("Vision route resolution failed during generate_image transcription", Map.of(
                    "vision_model", visionModel,
                    "error", e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage()));
            return List.of();
        }
        if (route == null || route.provider() == null) return List.of();
        String modelId = route.actualModelId() != null && !route.actualModelId().isBlank()
                ? route.actualModelId() : visionModel;
        List<String> transcriptions = new ArrayList<>(storedImages.size());
        for (GeneratedImageStore.StoredImage image : storedImages) {
            transcriptions.add(describeImage(route, modelId, absolutePath(image.reference())));
        }
        return transcriptions;
    }

    private String describeImage(VisionModelRouter.VisionRoute route, String modelId, String absolutePath) {
        try {
            List<Message> msgs = List.of(Message.user(
                    "请客观描述这张图片的画面内容，重点说明主体、姿态、手部/肢体细节、构图与光影。",
                    List.of(absolutePath)));
            var response = route.provider().chat(msgs, null, modelId, Map.of(
                    "_usage_source", "vision",
                    "_usage_origin", "GenerateImageTool.describeImage"));
            String text = response != null ? response.getContent() : null;
            return text != null && !text.isBlank() ? text : "";
        } catch (Exception e) {
            logger.warn("Vision transcription failed for generated image", Map.of(
                    "path", absolutePath,
                    "error", e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage()));
            return "";
        }
    }

    // ==================== 上下文与模型 ====================

    private boolean currentModelSupportsVision() {
        AgentExecutionContext ctx = context.get();
        if (ctx != null && ctx.definitionName() != null && !ctx.definitionName().isBlank()) {
            return ctx.supportsVision();
        }
        return config.getModels().supportsVision(config.getAgent().getModel());
    }

    private String actorId() {
        AgentExecutionContext ctx = context.get();
        return ctx != null && ctx.actorId() != null && !ctx.actorId().isBlank()
                ? ctx.actorId() : "local:default";
    }

    private String workspaceDir() {
        String base = executionWorkspace.get();
        return base == null || base.isBlank() ? config.getWorkspacePath() : base;
    }

    private String absolutePath(String reference) {
        return Paths.get(workspaceDir(), reference).toAbsolutePath().normalize().toString();
    }

    // ==================== 点名模型解析（需求：支持 AI 指定模型） ====================

    /** 当前已配置的生图模型名称清单（供点名解析与错误提示）。 */
    private List<String> availableImageModelNames() {
        return imageService.listImageModels().stream()
                .map(ImageGenerationService.ImageModelInfo::name)
                .toList();
    }

    /**
     * 解析本次点名的生图模型：显式 {@code model} 参数优先于会话级 preferredImageModel。
     *
     * <p>点名模型必须存在于已配置清单中，否则抛出可读错误并列出可用模型（AI 可据此自纠）。
     * 两者都为空白时返回 null，交由服务端自动选型。抽为纯函数便于单测。</p>
     */
    static String resolveImageModel(String requested, String preferred, List<String> availableModels) {
        String candidate = requested != null && !requested.isBlank() ? requested.trim()
                : (preferred != null && !preferred.isBlank() ? preferred.trim() : null);
        if (candidate == null) return null;
        if (availableModels == null || !availableModels.contains(candidate)) {
            String options = availableModels == null || availableModels.isEmpty()
                    ? "（当前没有已配置的生图模型，请先在「模型管理 → 生图模型」中添加）"
                    : String.join("、", availableModels);
            throw new IllegalArgumentException("模型「" + candidate + "」不是当前可用的生图模型。可选：" + options);
        }
        return candidate;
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

    private static int parseCount(Object value) {
        int n;
        if (value instanceof Number number) {
            n = number.intValue();
        } else if (value instanceof String s && !s.isBlank()) {
            try {
                n = Integer.parseInt(s.trim());
            } catch (NumberFormatException ignored) {
                return 1;
            }
        } else {
            return 1;
        }
        if (n < 1 || n > MAX_N) {
            throw new IllegalArgumentException("生成张数 n 必须在 1~" + MAX_N + " 之间，当前 " + n);
        }
        return n;
    }

    private static String validateSize(String size) {
        if (size == null || size.isBlank()) return null;
        String trimmed = size.trim();
        ImageGenerationRequest probe = new ImageGenerationRequest("size probe");
        probe.setSize(trimmed);
        if (probe.parseSize() == null) {
            throw new IllegalArgumentException("画面尺寸格式非法：" + trimmed
                    + "（应为 宽x高，如 1024x1024，边长 16~8192）");
        }
        return trimmed;
    }

    private static Double perImageCost(ImageGenerationResult result, int imageCount) {
        if (result.getEstimatedCost() == null || imageCount <= 0) return null;
        return result.getEstimatedCost() / imageCount;
    }

    private static String fmtCost(double value) {
        if (value >= 0.01) return String.format(Locale.ROOT, "%.2f", value);
        return String.format(Locale.ROOT, "%.4f", value);
    }

    private static String truncate(String value, int max) {
        if (value == null) return "";
        return value.length() <= max ? value : value.substring(0, max) + "…";
    }

    // ==================== ImageProducingTool / ImageAttachingTool ====================

    @Override
    public List<GeneratedImage> drainGeneratedImages() {
        List<GeneratedImage> images = generatedImages.get();
        generatedImages.remove();
        return images == null ? List.of() : images;
    }

    @Override
    public List<String> drainAttachedImages() {
        List<String> paths = attachedImagePaths.get();
        attachedImagePaths.remove();
        return paths == null ? List.of() : paths;
    }

    // ==================== Aware 注入 ====================

    @Override public void setPreferredImageModel(String modelName) {
        if (modelName == null || modelName.isBlank()) preferredImageModel.remove();
        else preferredImageModel.set(modelName);
    }
    @Override public void clearPreferredImageModel() { preferredImageModel.remove(); }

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
