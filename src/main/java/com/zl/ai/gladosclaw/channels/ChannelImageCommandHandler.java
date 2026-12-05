package com.zl.ai.gladosclaw.channels;

import com.zl.ai.gladosclaw.bus.OutboundAttachment;
import com.zl.ai.gladosclaw.bus.OutboundMessage;
import com.zl.ai.gladosclaw.image.DirectImageModeService;
import com.zl.ai.gladosclaw.logger.GladosClawLogger;
import com.zl.ai.gladosclaw.providers.ImageGenerationRequest;
import com.zl.ai.gladosclaw.tools.GeneratedImageStore;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 通道（QQBOT 等）显式生图命令（需求 §14 FR-13）。
 *
 * <p>设计要点：</p>
 * <ul>
 *   <li><b>显式入口</b>（FR-13.1）：只有明确命令（{@code /draw}、{@code /image}、
 *       {@code /生图}、{@code /画图}）才触发生图，且提示词<b>逐字</b>取自命令之后，
 *       不经过主聊天模型改写；模糊请求不自动改模式。</li>
 *   <li><b>入站参考图</b>（FR-13.2）：把通道侧给出的图片<b>字节</b>（不是路径字符串）
 *       送进协议层；读取时限制大小并做魔数校验，非图片文件一律拒绝。</li>
 *   <li><b>出站回传</b>（FR-13.3）：落盘后的生成文件转换为协议无关的
 *       {@link OutboundAttachment}（内联 dataUrl + 工作空间路径），随文本回复一起交给
 *       通道；平台上传与媒体消息发送由适配器负责，Java 侧不含任何 QQ API。</li>
 *   <li><b>失败可读</b>（FR-13.5）：任何失败都回一条可读原因，绝不说成"QQ 已收到图片"；
 *       权限/大小/类型限制仍由既有 {@code OutboundMediaPolicy} 与通道能力协商把关。</li>
 * </ul>
 */
public final class ChannelImageCommandHandler {

    private static final GladosClawLogger logger = GladosClawLogger.getLogger("channels.image");

    /** 生图命令：/draw、/image、/生图、/画图，后跟提示词（允许换行）。 */
    private static final Pattern COMMAND = Pattern.compile(
            "^/(draw|image|生图|画图|绘图)\\s+(.+)$", Pattern.CASE_INSENSITIVE | Pattern.DOTALL);

    /** 入站参考图大小上限（与生图链路一致）。 */
    private static final long MAX_INBOUND_IMAGE_BYTES = 8 * 1024 * 1024;

    /** 生图任务执行线程：串行、守护，避免阻塞桥接事件线程。 */
    private final ExecutorService executor = Executors.newSingleThreadExecutor(runnable -> {
        Thread thread = new Thread(runnable, "channel-image-command");
        thread.setDaemon(true);
        return thread;
    });
    private final AtomicInteger inFlight = new AtomicInteger();

    private final Supplier<DirectImageModeService> imageModeService;
    private final String workspace;

    public ChannelImageCommandHandler(Supplier<DirectImageModeService> imageModeService, String workspace) {
        this.imageModeService = imageModeService;
        this.workspace = workspace;
    }

    /** 解析生图命令：返回命令之后的原始提示词（未命中命令时为空）。 */
    public static Optional<String> extractPrompt(String content) {
        if (content == null || content.isBlank()) return Optional.empty();
        Matcher matcher = COMMAND.matcher(content.strip());
        if (!matcher.matches()) return Optional.empty();
        String prompt = matcher.group(2).strip();
        return prompt.isEmpty() ? Optional.empty() : Optional.of(prompt);
    }

    /**
     * 处理一条生图命令：异步生成并把结果（文本 + 附件）回发到通道。
     *
     * @param sender 通道发送器（通常是 {@code PluginChannel::send}）
     * @return true 表示已消费该消息（不再进入普通聊天链路）
     */
    public boolean handle(String channel, String chatId, String sessionKey, String actor,
                          String content, List<String> mediaPaths, Consumer<OutboundMessage> sender) {
        Optional<String> prompt = extractPrompt(content);
        if (prompt.isEmpty()) return false;
        DirectImageModeService service = imageModeService == null ? null : imageModeService.get();
        if (service == null) {
            send(sender, new OutboundMessage(channel, chatId, "生图服务当前不可用，请稍后重试。"));
            return true;
        }
        if (inFlight.get() >= 1) {
            send(sender, new OutboundMessage(channel, chatId, "上一条生图任务还在进行中，请稍候再发。"));
            return true;
        }
        inFlight.incrementAndGet();
        executor.execute(() -> {
            try {
                run(service, channel, chatId, sessionKey, actor, prompt.get(), mediaPaths, sender);
            } finally {
                inFlight.decrementAndGet();
            }
        });
        return true;
    }

    private void run(DirectImageModeService service, String channel, String chatId, String sessionKey,
                     String actor, String prompt, List<String> mediaPaths, Consumer<OutboundMessage> sender) {
        List<ImageGenerationRequest.ImageInput> references;
        try {
            references = readInboundImages(mediaPaths);
        } catch (IllegalArgumentException e) {
            send(sender, new OutboundMessage(channel, chatId, e.getMessage()));
            return;
        }
        String mode = references.isEmpty() ? "image" : "edit";
        try {
            DirectImageModeService.Outcome outcome = service.generate(new DirectImageModeService.Request(
                    sessionKey, actor, mode, prompt, prompt, false, null, null, null,
                    references, null, null), null, null);

            OutboundMessage reply = new OutboundMessage(channel, chatId,
                    "已生成 " + outcome.images().size() + " 张图片"
                            + (outcome.model() == null || outcome.model().isBlank()
                                    ? "" : "（模型 " + outcome.model() + "）"));
            reply.setSessionKey(sessionKey);
            List<OutboundAttachment> attachments = new ArrayList<>();
            for (GeneratedImageStore.StoredImage image : outcome.images()) {
                OutboundAttachment attachment = toAttachment(image);
                if (attachment != null) attachments.add(attachment);
            }
            if (attachments.isEmpty()) {
                send(sender, new OutboundMessage(channel, chatId,
                        "图片已生成，但读取生成文件失败，未能回传。请稍后重试。"));
                return;
            }
            reply.setAttachments(attachments);
            send(sender, reply);
            logger.info("Channel image command completed", Map.of(
                    "channel", channel, "chat_id", logAlias(chatId),
                    "images", attachments.size(), "mode", mode));
        } catch (IllegalArgumentException e) {
            send(sender, new OutboundMessage(channel, chatId, "生图参数有问题：" + e.getMessage()));
        } catch (RuntimeException e) {
            logger.warn("Channel image command failed", Map.of(
                    "channel", channel, "chat_id", logAlias(chatId),
                    "error", e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage()));
            send(sender, new OutboundMessage(channel, chatId,
                    "生图失败：" + (e.getMessage() == null ? "未知错误" : e.getMessage())));
        }
    }

    /**
     * 读取入站参考图字节（FR-13.2）。
     *
     * <p>只接受真实存在的普通文件、大小受限且魔数校验通过的图片；非图片一律拒绝，
     * 不做"把路径当图片"的降级。</p>
     */
    private List<ImageGenerationRequest.ImageInput> readInboundImages(List<String> mediaPaths) {
        List<ImageGenerationRequest.ImageInput> references = new ArrayList<>();
        if (mediaPaths == null) return references;
        for (String rawPath : mediaPaths) {
            if (rawPath == null || rawPath.isBlank()) continue;
            Path path;
            try {
                path = Path.of(rawPath);
            } catch (RuntimeException e) {
                throw new IllegalArgumentException("参考图路径无法解析");
            }
            if (!Files.isRegularFile(path)) {
                throw new IllegalArgumentException("参考图文件不存在或不可读");
            }
            byte[] bytes;
            try {
                long size = Files.size(path);
                if (size <= 0 || size > MAX_INBOUND_IMAGE_BYTES) {
                    throw new IllegalArgumentException("参考图大小超出限制（最大 8MB）");
                }
                bytes = Files.readAllBytes(path);
            } catch (IOException e) {
                throw new IllegalArgumentException("参考图读取失败");
            }
            String mime = sniffMime(bytes);
            if (mime == null) {
                throw new IllegalArgumentException("参考图不是受支持的图片格式（PNG/JPEG/GIF/WEBP）");
            }
            references.add(ImageGenerationRequest.ImageInput.fromBase64(mime,
                    Base64.getEncoder().encodeToString(bytes)));
        }
        return references;
    }

    /** 生成文件 → 协议无关附件：内联 dataUrl（平台适配器可直接上传）+ 工作空间路径。 */
    private OutboundAttachment toAttachment(GeneratedImageStore.StoredImage image) {
        try {
            Path path = Path.of(workspace == null ? "" : workspace).resolve(image.reference());
            byte[] bytes = Files.readAllBytes(path);
            return OutboundAttachment.builder()
                    .kind(OutboundAttachment.Kind.IMAGE)
                    .fileName(fileNameOf(image.reference()))
                    .mimeType(image.mimeType())
                    .sizeBytes(bytes.length)
                    .dataUrl("data:" + image.mimeType() + ";base64,"
                            + Base64.getEncoder().encodeToString(bytes))
                    .workspacePath(path.toString())
                    .sha256(sha256(bytes))
                    .build();
        } catch (IOException | RuntimeException e) {
            logger.warn("Failed to build outbound attachment for generated image", Map.of(
                    "reference", image.reference(),
                    "error", e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage()));
            return null;
        }
    }

    private static String fileNameOf(String reference) {
        int slash = reference == null ? -1 : reference.lastIndexOf('/');
        return slash < 0 ? String.valueOf(reference) : reference.substring(slash + 1);
    }

    private static String sha256(byte[] bytes) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(bytes);
            StringBuilder hex = new StringBuilder();
            for (byte b : digest) hex.append(String.format("%02x", b));
            return hex.toString();
        } catch (Exception e) {
            return "";
        }
    }

    private static String sniffMime(byte[] bytes) {
        for (String mime : List.of("image/png", "image/jpeg", "image/gif", "image/webp")) {
            if (GeneratedImageStore.matchesFormat(bytes, mime)) return mime;
        }
        return null;
    }

    private static void send(Consumer<OutboundMessage> sender, OutboundMessage message) {
        try {
            sender.accept(message);
        } catch (RuntimeException e) {
            logger.warn("Failed to send channel image command reply", Map.of(
                    "error", e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage()));
        }
    }

    /** 会话标识脱敏：日志只出现不可逆别名（与通道侧同一口径）。 */
    private static String logAlias(String value) {
        return ChannelContextRedactor.alias("chat_id", value);
    }

    /** 关闭执行线程（进程退出或通道停止时调用）。 */
    public void shutdown() {
        executor.shutdownNow();
    }

    /** 命令名清单（供帮助文案与文档使用）。 */
    public static List<String> commandNames() {
        return List.of("/draw", "/image", "/生图", "/画图");
    }

    /** 供 UI/帮助展示的命令说明。 */
    public static String helpText() {
        return "生图命令：" + String.join("、", commandNames())
                + " <描述>（描述会原样发给图像模型，不经聊天模型改写）";
    }

    /** 归一化命令名（测试用）。 */
    static String normalizeCommand(String command) {
        return command == null ? "" : command.trim().toLowerCase(Locale.ROOT);
    }
}
