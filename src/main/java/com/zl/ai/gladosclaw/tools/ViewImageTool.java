package com.zl.ai.gladosclaw.tools;

import com.zl.ai.gladosclaw.agent.AgentExecutionContext;
import com.zl.ai.gladosclaw.config.Config;
import com.zl.ai.gladosclaw.logger.GladosClawLogger;
import com.zl.ai.gladosclaw.providers.LLMProvider;
import com.zl.ai.gladosclaw.providers.Message;
import com.zl.ai.gladosclaw.providers.ProviderLogSanitizer;
import com.zl.ai.gladosclaw.security.OperationApproval;
import com.zl.ai.gladosclaw.security.OperationDescriptor;
import com.zl.ai.gladosclaw.security.SecurityApprovalService;
import com.zl.ai.gladosclaw.security.SecurityGuard;

import javax.imageio.ImageIO;
import javax.imageio.ImageReader;
import javax.imageio.stream.ImageInputStream;
import java.io.IOException;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.PathMatcher;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * 看图工具（view_image）。
 *
 * <p>让 AI 能把<b>本地磁盘上的图片</b>真正"看"进当前对话。本工具是全系统唯一的看图入口
 * （原先只管单文件、只会转述的 {@code vision_analyze} 已并入此处），优先走真·多模态：
 * 把图片作为图片附件注入当前对话，由主模型自己读图。</p>
 *
 * <h2>两种通路（自动降级）</h2>
 * <ol>
 *   <li><b>真·多模态</b>：本轮主模型（执行上下文捕获的 {@code actualModel}，无上下文时
 *       回退全局 {@code agent.model}）在模型管理里标记了
 *       {@code supportsVision} 时，工具只登记图片路径（{@link ImageAttachingTool}），
 *       由 ReAct 回路把图片作为多模态内容追加进对话。模型看到的是原图。</li>
 *   <li><b>识图模型转述</b>：主模型不支持多模态时，自动改用 {@code agent.visionModel}
 *       逐张描述，把文字描述作为工具结果返回。信息有损，但链路可用。</li>
 * </ol>
 * <p>两条都不满足（主模型不支持多模态、又没配识图模型）时返回可操作的提示，
 * 而不是静默失败。</p>
 *
 * <h2>批量与翻页</h2>
 * <p>目录扫描按文件名升序确定性排序，用 {@code offset}/{@code limit} 分批取，
 * 默认每批 8 张、上限 20 张。返回文本里会写明"本批 N 张 / 共 M 张"以及下一批的
 * {@code offset}，由 AI 自己决定看几轮。这样 40+ 张截图的目录不会一次性撑爆上下文。</p>
 */
public class ViewImageTool implements Tool, ImageAttachingTool, SecurityApprovalAware, WorkspaceAware {

    private static final GladosClawLogger logger = GladosClawLogger.getLogger("agent.tool");

    /**
     * 可交给模型读的图片扩展名。
     * 必须与 {@code LLMRequestBuilder.isImageFile} 保持一致：否则工具会宣称"已加载"，
     * 而请求层却把该文件当成普通文档附件处理。
     */
    private static final Set<String> IMAGE_EXTENSIONS =
            Set.of("png", "jpg", "jpeg", "gif", "webp");

    /** 默认每批张数：兼顾"一次能对比几张"和"不撑爆上下文"。 */
    static final int DEFAULT_LIMIT = 8;
    /** 单批张数上限，防止模型一次要太多把上下文打满。 */
    static final int MAX_LIMIT = 20;
    /** 单张图片大小上限；超过则不加载，只在清单里说明。 */
    static final long MAX_IMAGE_BYTES = 10L * 1024 * 1024;

    private final Config config;
    private final SecurityGuard securityGuard;
    /** 识图模型独立路由解析（VRT-04）；null 表示未接线，识图回退给可读提示而非串路由。 */
    private final VisionModelRouter visionRouter;

    /** 本次执行登记的图片（仅执行线程可见，见 {@link ImageAttachingTool}）。 */
    private final ThreadLocal<List<String>> attachedImages = new ThreadLocal<>();

    private volatile SecurityApprovalService approvalService;
    private final ThreadLocal<String> approvalSessionKey = new ThreadLocal<>();
    private final ThreadLocal<AgentExecutionContext> approvalExecutionContext = new ThreadLocal<>();
    private final ThreadLocal<String> executionWorkspace = new ThreadLocal<>();

    public ViewImageTool(Config config, SecurityGuard securityGuard, VisionModelRouter visionRouter) {
        this.config = java.util.Objects.requireNonNull(config, "config");
        this.securityGuard = securityGuard;
        this.visionRouter = visionRouter;
    }

    @Override
    public String name() {
        return "view_image";
    }

    @Override
    public String description() {
        return "查看并分析本地图片内容——这是看到图片的唯一途径，不要因为读不到图片就放弃。"
                + "传入单个图片文件路径即可分析这一张；传入装着图片的目录则批量查看（分批返回，可翻页）。"
                + "当你需要识别或评价截图、UI 稿、图表、报错画面等内容时使用本工具——"
                + "list_dir / read_file 只能拿到文件名和文本，看不到图片里的内容。"
                + "参数 path 为图片文件或图片目录（绝对路径，或相对于 workspace 的路径）。";
    }

    @Override
    public Map<String, Object> parameters() {
        Map<String, Object> properties = new LinkedHashMap<>();
        properties.put("path", Map.of(
                "type", "string",
                "description", "图片文件路径，或包含图片的目录路径（绝对路径或相对于 workspace）"));
        properties.put("offset", Map.of(
                "type", "integer",
                "description", "目录批量查看时，从第几张开始（从 0 开始，默认 0）。用于翻页。"));
        properties.put("limit", Map.of(
                "type", "integer",
                "description", "本次最多加载几张（默认 " + DEFAULT_LIMIT + "，上限 " + MAX_LIMIT + "）"));
        properties.put("pattern", Map.of(
                "type", "string",
                "description", "目录扫描时的文件名 glob 过滤，如 \"dark-*.png\"；不传则取目录下所有图片"));
        properties.put("recursive", Map.of(
                "type", "boolean",
                "description", "目录扫描是否递归子目录（默认 false）"));
        properties.put("question", Map.of(
                "type", "string",
                "description", "看图时希望重点关注的问题（可选）。走识图模型转述时会作为提问一并传入。"));

        Map<String, Object> params = new LinkedHashMap<>();
        params.put("type", "object");
        params.put("properties", properties);
        params.put("required", List.of("path"));
        return params;
    }

    @Override
    public String execute(Map<String, Object> args) throws ToolException {
        String rawPath = asString(args.get("path"));
        if (rawPath == null || rawPath.isBlank()) {
            return "错误: 请提供图片路径或目录路径 (path)";
        }

        String resolvedPath = resolvePath(rawPath);
        if (securityGuard != null) {
            String policyError = com.zl.ai.gladosclaw.security.FileOperationApproval.check(
                    securityGuard, approvalService, approvalSessionKey.get(),
                    approvalExecutionContext.get(), name(), OperationDescriptor.OperationKind.FILE_READ,
                    resolvedPath, true, false,
                    "Agent 请求读取图片：" + resolvedPath, "read " + resolvedPath,
                    executionWorkspace.get(), executionWorkspace.get());
            if (policyError != null) throw new SecurityException(policyError);
        }

        Path root = Paths.get(resolvedPath);
        if (!Files.exists(root)) {
            return "错误: 路径不存在 — " + root.toAbsolutePath();
        }
        if (!Files.isDirectory(root) && !Files.isRegularFile(root)) {
            return "错误: 路径既不是文件也不是目录 — " + root.toAbsolutePath();
        }

        int offset = Math.max(0, asInt(args.get("offset"), 0));
        int limit = clampLimit(asInt(args.get("limit"), DEFAULT_LIMIT));
        boolean recursive = asBoolean(args.get("recursive"));
        String pattern = asString(args.get("pattern"));
        String question = asString(args.get("question"));

        List<Path> allImages;
        try {
            allImages = discoverImages(root, pattern, recursive);
        } catch (IOException e) {
            throw new ToolException("扫描图片失败: " + e.getMessage(), e);
        }

        if (allImages.isEmpty()) {
            return Files.isDirectory(root)
                    ? "目录下没有找到可查看的图片（支持 png/jpg/jpeg/gif/webp）: " + root.toAbsolutePath()
                            + (pattern != null && !pattern.isBlank() ? "（pattern=" + pattern + "）" : "")
                    : "不是可查看的图片文件（支持 png/jpg/jpeg/gif/webp）: " + root.toAbsolutePath();
        }

        if (offset >= allImages.size()) {
            return "offset=" + offset + " 超出范围：共 " + allImages.size() + " 张图片，有效 offset 为 0~"
                    + (allImages.size() - 1) + "。";
        }

        int end = Math.min(offset + limit, allImages.size());
        List<Path> batch = allImages.subList(offset, end);

        // 逐个校验并收集元信息；超限/读不出的跳过而不是整体失败
        List<ImageEntry> entries = new ArrayList<>();
        List<String> skipped = new ArrayList<>();
        for (Path image : batch) {
            long size;
            try {
                size = Files.size(image);
            } catch (IOException e) {
                skipped.add(image.getFileName() + "（无法读取）");
                continue;
            }
            if (size > MAX_IMAGE_BYTES) {
                skipped.add(image.getFileName() + "（" + humanSize(size) + "，超过单张上限 "
                        + humanSize(MAX_IMAGE_BYTES) + "）");
                continue;
            }
            int[] dims = readDimensions(image);
            entries.add(new ImageEntry(image.toAbsolutePath().normalize(), image.getFileName().toString(),
                    size, dims));
        }

        if (entries.isEmpty()) {
            return "本批 " + batch.size() + " 张图片全部无法加载：\n- " + String.join("\n- ", skipped);
        }

        return currentModelSupportsVision()
                ? attachAndReport(root, entries, offset, end, allImages.size(), skipped)
                : describeWithVisionModel(root, entries, offset, end, allImages.size(), skipped, question);
    }

    // ==================== 本轮模型解析（MCH-07/08 + VRT-01/03/04） ====================

    /**
     * 降级文案里的「当前主模型」：优先本轮执行上下文的登记名快照（与实际 ID 同一条
     * 定义）；快照缺失时退而显示实际模型 ID（仍是本轮真实模型，只是无法折算登记名）；
     * 无上下文时（冷启动/后台路径）回退全局 {@code agent.model}（本身就是登记名）。
     */
    private String currentModelDisplayName() {
        AgentExecutionContext context = approvalExecutionContext.get();
        if (context != null) {
            if (context.definitionName() != null && !context.definitionName().isBlank()) {
                return context.definitionName();
            }
            if (context.actualModel() != null && !context.actualModel().isBlank()) {
                return context.actualModel();
            }
        }
        return config.getAgent().getModel();
    }

    /**
     * 本轮模型是否支持多模态（VRT-03）：有登记名快照时直接读快照——主对话每轮
     * applyModelSelection 已经拿到同一条 {@code ModelDefinition}，不在工具里用
     * 「实际模型 ID 反查登记名键」二次猜（登记名 ≠ 实际 ID 时必然查不到）。
     * 快照缺失时回退全局查询——全局 {@code agent.model} 本身就是登记名，查询键正确。
     */
    private boolean currentModelSupportsVision() {
        AgentExecutionContext context = approvalExecutionContext.get();
        if (context != null && context.definitionName() != null && !context.definitionName().isBlank()) {
            return context.supportsVision();
        }
        return config.getModels().supportsVision(config.getAgent().getModel());
    }

    /** Provider 已被关闭/重载：不再把原始异常透给用户，换成人话提示。 */
    private static boolean isProviderUnavailable(Exception e) {
        Throwable current = e;
        while (current != null) {
            if (current instanceof com.zl.ai.gladosclaw.GladosClawException claw
                    && "LLM_PROVIDER_CLOSED".equals(claw.getErrorCode())) {
                return true;
            }
            String message = current.getMessage();
            if (message != null && message.toLowerCase(Locale.ROOT).contains("provider is closed")) {
                return true;
            }
            current = current.getCause();
        }
        return false;
    }

    /**
     * 解析识图模型的独立路由（VRT-04/06/09）：识图模型有自己的 Provider、自己的
     * 实际模型 ID。失败时返回可读说明文本（服务端生成、不含凭据），调用方原样返回。
     */
    private VisionModelRouter.VisionRoute resolveVisionRoute(String visionModelName) {
        if (visionRouter == null) {
            return null;
        }
        try {
            return visionRouter.resolve(visionModelName);
        } catch (RuntimeException e) {
            logger.warn("Vision model route resolution failed", Map.of(
                    "vision_model", String.valueOf(visionModelName),
                    "error", e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage()));
            throw e;
        }
    }

    // ==================== 通路一：真·多模态 ====================

    /**
     * 登记图片路径，交由 ReAct 回路把原图注入当前对话。
     * 工具结果本身只给清单——图片内容由图片附件承载，模型看得见原图。
     */
    private String attachAndReport(Path root, List<ImageEntry> entries, int offset, int end,
                                   int total, List<String> skipped) {
        List<String> paths = new ArrayList<>(entries.size());
        for (ImageEntry entry : entries) {
            paths.add(entry.path().toString());
        }
        attachedImages.set(paths);

        StringBuilder sb = new StringBuilder();
        sb.append("已加载 ").append(entries.size()).append(" 张图片作为图片附件（第 ")
                .append(offset + 1).append('-').append(end).append(" 张，共 ").append(total).append(" 张）。\n");
        sb.append("目录: ").append(root.toAbsolutePath()).append('\n');
        appendEntryList(sb, entries);
        appendSkipped(sb, skipped);
        sb.append("\n图片已直接加入本次对话，你可以看到图片内容本身，无需再调用其他工具读取。");
        appendNextBatchHint(sb, end, total);
        return sb.toString();
    }

    // ==================== 通路二：识图模型转述 ====================

    /**
     * 主模型不支持多模态时的降级通路：用 {@code agent.visionModel} 逐张转述成文字。
     * 图片本身不会进入当前对话，模型只能看到转述结果——信息有损，但不至于失败。
     */
    private String describeWithVisionModel(Path root, List<ImageEntry> entries, int offset, int end,
                                           int total, List<String> skipped, String question) {
        String visionModel = config.getAgent().getVisionModel();
        if (visionModel == null || visionModel.isBlank()) {
            return "无法查看图片：当前主模型 " + currentModelDisplayName()
                    + " 未标记为支持多模态，且未配置识图模型。\n"
                    + "解决方式（任选其一）：\n"
                    + "1) 在「模型管理」中把主模型标记为支持多模态（supports_vision）；\n"
                    + "2) 在「设置 → 识图模型」中指定一个多模态模型，由它代为转述图片内容。";
        }
        // VRT-04/09：按登记名解析识图模型自己的 Provider + 实际模型 ID——
        // 绝不借用主对话/本轮 modelSelection 的 Provider，也不把登记名当请求体模型名
        VisionModelRouter.VisionRoute route;
        try {
            route = resolveVisionRoute(visionModel);
        } catch (RuntimeException e) {
            // resolve 抛出的消息是服务端生成的人话说明（未登记/定义不完整/提供商未配置）
            String reason = e.getMessage() == null || e.getMessage().isBlank()
                    ? "识图模型路由解析失败" : ProviderLogSanitizer.safeExcerpt(e.getMessage());
            return "无法查看图片：" + reason;
        }
        if (route == null || route.provider() == null) {
            // 路由解析器未接线（旧构造路径）：可读提示，禁止回退主 Provider 发识图模型名
            return "无法查看图片：识图模型路由未就绪，请稍后重试或检查「设置 → 识图模型」。";
        }
        String visionModelId = route.actualModelId() != null && !route.actualModelId().isBlank()
                ? route.actualModelId() : visionModel;
        LLMProvider provider = route.provider();

        String prompt = question != null && !question.isBlank()
                ? "请详细描述这张图片的内容，并重点回答以下问题：" + question
                : "请详细描述这张图片的内容。";

        StringBuilder sb = new StringBuilder();
        sb.append("当前主模型 ").append(currentModelDisplayName())
                .append(" 不支持多模态，已改用识图模型 ").append(visionModel)
                .append("（提供商 ").append(route.provider().getName()).append("）")
                .append(" 转述图片内容（第 ").append(offset + 1).append('-').append(end)
                .append(" 张，共 ").append(total).append(" 张）。\n");
        sb.append("注意：以下为识图模型的转述结果，不是你直接看到的原图。\n");

        for (ImageEntry entry : entries) {
            sb.append("\n## ").append(entry.name()).append(" (")
                    .append(entry.dimensionText()).append(", ").append(humanSize(entry.sizeBytes())).append(")\n");
            try {
                List<Message> msgs = List.of(Message.user(prompt, List.of(entry.path().toString())));
                var response = provider.chat(msgs, null, visionModelId, Map.of(
                        "_usage_source", "vision",
                        "_usage_origin", "ViewImageTool.describeImagesWithVisionModel"));
                String text = response != null ? response.getContent() : null;
                sb.append(text != null && !text.isBlank() ? text : "（识图模型返回空响应）").append('\n');
            } catch (Exception e) {
                logger.warn("Vision fallback failed for image", Map.of(
                        "path", entry.path().toString(),
                        "error", e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage()));
                if (isProviderUnavailable(e)) {
                    // MCH-09：Provider 已随模型切换/热重载关闭，原始异常对用户无意义
                    sb.append("（识图模型暂不可用，请稍后重试）\n");
                    continue;
                }
                // 该文本会作为工具结果持久化进会话并在后续每轮重发，必须脱敏限长
                sb.append("（识图调用失败: ")
                        .append(ProviderLogSanitizer.safeExcerpt(
                                e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage()))
                        .append("）\n");
            }
        }

        appendSkipped(sb, skipped);
        appendNextBatchHint(sb, end, total);
        return sb.toString();
    }

    // ==================== 目录扫描 ====================

    /** 扫描候选图片并按文件名升序排序（确定性顺序，保证翻页稳定）。 */
    private List<Path> discoverImages(Path root, String pattern, boolean recursive) throws IOException {
        PathMatcher matcher = compileMatcher(pattern);
        List<Path> images = new ArrayList<>();

        if (Files.isRegularFile(root)) {
            if (isImage(root) && (matcher == null || matcher.matches(root.getFileName()))) {
                images.add(root);
            }
            return images;
        }

        if (recursive) {
            try (var stream = Files.walk(root)) {
                stream.filter(Files::isRegularFile).filter(this::isImage)
                        .filter(p -> matcher == null || matcher.matches(p.getFileName()))
                        .forEach(images::add);
            }
        } else {
            try (var stream = Files.list(root)) {
                stream.filter(Files::isRegularFile).filter(this::isImage)
                        .filter(p -> matcher == null || matcher.matches(p.getFileName()))
                        .forEach(images::add);
            }
        }
        images.sort(Comparator.comparing(p -> p.getFileName().toString(), String.CASE_INSENSITIVE_ORDER));
        return images;
    }

    /** 非法 glob 不报错，退化为"不过滤"，避免模型因写错 pattern 就完全用不了工具。 */
    private PathMatcher compileMatcher(String pattern) {
        if (pattern == null || pattern.isBlank()) {
            return null;
        }
        try {
            return FileSystems.getDefault().getPathMatcher("glob:" + pattern.trim());
        } catch (RuntimeException e) {
            logger.warn("Invalid glob pattern for view_image, ignoring", Map.of("pattern", pattern));
            return null;
        }
    }

    private boolean isImage(Path path) {
        String name = path.getFileName().toString();
        int dot = name.lastIndexOf('.');
        if (dot < 0 || dot == name.length() - 1) {
            return false;
        }
        return IMAGE_EXTENSIONS.contains(name.substring(dot + 1).toLowerCase(Locale.ROOT));
    }

    /** 只读图片头拿宽高，不做整图解码（目录里几十张 500KB 截图时差别很大）。 */
    private int[] readDimensions(Path path) {
        try (ImageInputStream in = ImageIO.createImageInputStream(path.toFile())) {
            if (in == null) {
                return null;
            }
            Iterator<ImageReader> readers = ImageIO.getImageReaders(in);
            if (!readers.hasNext()) {
                return null;
            }
            ImageReader reader = readers.next();
            try {
                reader.setInput(in);
                return new int[]{reader.getWidth(0), reader.getHeight(0)};
            } finally {
                reader.dispose();
            }
        } catch (Exception e) {
            return null;
        }
    }

    // ==================== 输出拼装 ====================

    private void appendEntryList(StringBuilder sb, List<ImageEntry> entries) {
        for (int i = 0; i < entries.size(); i++) {
            ImageEntry entry = entries.get(i);
            sb.append(i + 1).append(". ").append(entry.name())
                    .append(" — ").append(entry.dimensionText())
                    .append(", ").append(humanSize(entry.sizeBytes())).append('\n');
        }
    }

    private void appendSkipped(StringBuilder sb, List<String> skipped) {
        if (skipped.isEmpty()) {
            return;
        }
        sb.append("\n跳过 ").append(skipped.size()).append(" 张：\n");
        for (String item : skipped) {
            sb.append("- ").append(item).append('\n');
        }
    }

    private void appendNextBatchHint(StringBuilder sb, int end, int total) {
        if (end < total) {
            sb.append("\n还有 ").append(total - end).append(" 张未看。如需继续，再次调用 view_image，")
                    .append("path 传同一路径、offset=").append(end).append("。");
        } else {
            sb.append("\n已到末尾，这是最后一批。");
        }
    }

    private static int clampLimit(int value) {
        if (value <= 0) {
            return DEFAULT_LIMIT;
        }
        return Math.min(value, MAX_LIMIT);
    }

    private static String humanSize(long bytes) {
        if (bytes >= 1024 * 1024) {
            return String.format(Locale.ROOT, "%.1f MB", bytes / 1024.0 / 1024.0);
        }
        return String.format(Locale.ROOT, "%.0f KB", Math.max(1, bytes) / 1024.0);
    }

    private static String asString(Object value) {
        return value == null ? null : String.valueOf(value);
    }

    private static int asInt(Object value, int fallback) {
        if (value instanceof Number number) {
            return number.intValue();
        }
        if (value instanceof String text && !text.isBlank()) {
            try {
                return Integer.parseInt(text.trim());
            } catch (NumberFormatException ignored) {
                return fallback;
            }
        }
        return fallback;
    }

    private static boolean asBoolean(Object value) {
        if (value instanceof Boolean bool) {
            return bool;
        }
        return value instanceof String text && "true".equalsIgnoreCase(text.trim());
    }

    private String resolvePath(String path) {
        Path p = Paths.get(path);
        if (p.isAbsolute()) {
            return path;
        }
        String base = executionWorkspace.get();
        if (base != null && !base.isBlank()) return Paths.get(base, path).normalize().toString();
        if (securityGuard == null || securityGuard.getWorkspace() == null) return path;
        return Paths.get(securityGuard.getWorkspace(), path).normalize().toString();
    }

    // ==================== ImageAttachingTool ====================

    @Override
    public List<String> drainAttachedImages() {
        List<String> images = attachedImages.get();
        attachedImages.remove();
        return images == null ? List.of() : images;
    }

    // ==================== SecurityApprovalAware ====================

    @Override public void setApprovalService(SecurityApprovalService service) { this.approvalService = service; }
    @Override public void setApprovalSessionKey(String sessionKey) { approvalSessionKey.set(sessionKey); }
    @Override public void setApprovalExecutionContext(AgentExecutionContext context) {
        if (context == null) approvalExecutionContext.remove(); else approvalExecutionContext.set(context);
    }
    @Override public void clearApprovalContext() { approvalSessionKey.remove(); approvalExecutionContext.remove(); }
    @Override public void setExecutionWorkspace(String workspace) { if (workspace == null) executionWorkspace.remove(); else executionWorkspace.set(workspace); }
    @Override public void clearExecutionWorkspace() { executionWorkspace.remove(); }

    /** 一张已通过校验的图片。 */
    private record ImageEntry(Path path, String name, long sizeBytes, int[] dimensions) {
        String dimensionText() {
            return dimensions != null ? dimensions[0] + "x" + dimensions[1] : "尺寸未知";
        }
    }
}
