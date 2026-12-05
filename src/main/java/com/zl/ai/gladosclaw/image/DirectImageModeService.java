package com.zl.ai.gladosclaw.image;

import com.zl.ai.gladosclaw.config.ModelsConfig;
import com.zl.ai.gladosclaw.config.imageschema.ImageModelSchema;
import com.zl.ai.gladosclaw.logger.GladosClawLogger;
import com.zl.ai.gladosclaw.providers.ImageGenerationRequest;
import com.zl.ai.gladosclaw.providers.ImageGenerationResult;
import com.zl.ai.gladosclaw.providers.ImageGenerationService;
import com.zl.ai.gladosclaw.providers.Message;
import com.zl.ai.gladosclaw.runtime.CancellationToken;
import com.zl.ai.gladosclaw.session.SessionManager;
import com.zl.ai.gladosclaw.tools.GeneratedImage;
import com.zl.ai.gladosclaw.tools.GeneratedImageAttachments;
import com.zl.ai.gladosclaw.tools.GeneratedImageStore;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * AI 生图模式的直连服务（需求 §14 / FR-09~FR-12）。
 *
 * <p>与聊天模式严格隔离：本服务<b>不经过</b>主聊天模型、ReAct 回路或工具链，
 * 直接把用户的原始提示词与显式参数交给 {@link ImageGenerationService}，再把已校验
 * 并落盘的图片作为一条带模式标记的 assistant 消息写入同一会话历史。</p>
 *
 * <p>硬性约定：</p>
 * <ul>
 *   <li>FR-10.1：默认逐字提交用户输入（{@code finalPrompt} 未显式给出时等于原始提示词），
 *       不做总结/翻译/改写，也不读取任何聊天上下文；</li>
 *   <li>FR-10.3：消息同时记录原始与最终提示词，便于审计区分；</li>
 *   <li>FR-11.1：参数不被静默丢弃——数量越界、尺寸非法、模型不支持能力都直接报错；</li>
 *   <li>FR-12.1：落一条 {@code mode=image|image_edit} 的消息，携带图片、模型、提示词与状态；</li>
 *   <li>失败不写入任何历史（不产生"假成功"记录），已落盘的图片按批次回滚。</li>
 * </ul>
 */
public final class DirectImageModeService implements ImageGenerationTaskService.Executor {

    private static final GladosClawLogger logger = GladosClawLogger.getLogger("agent.image.mode");

    /** 单次生图数量上限（与 ImageGenerationRequest 一致，超限直接拒绝而不是静默截断）。 */
    public static final int MAX_COUNT = 4;

    private final ImageGenerationService imageService;
    private final GeneratedImageStore imageStore;
    private final SessionManager sessions;

    public DirectImageModeService(ImageGenerationService imageService, GeneratedImageStore imageStore,
                                  SessionManager sessions) {
        this.imageService = imageService;
        this.imageStore = imageStore;
        this.sessions = sessions;
    }

    /** 一次生图请求（字段即用户显式选择的参数）。 */
    public record Request(String sessionKey, String actor, String mode, String prompt,
                          String finalPrompt, Boolean promptOptimized, String modelName,
                          String size, Integer count,
                          List<ImageGenerationRequest.ImageInput> references,
                          ImageGenerationRequest.ImageInput mask, String negativePrompt,
                          Boolean promptExtend, String promptExtendMode, Boolean enableThinking,
                          Long seed, Boolean watermark, Map<String, Object> options) {

        public Request(String sessionKey, String actor, String mode, String prompt,
                       String finalPrompt, Boolean promptOptimized, String modelName,
                       String size, Integer count, List<ImageGenerationRequest.ImageInput> references,
                       ImageGenerationRequest.ImageInput mask, String negativePrompt,
                       Boolean promptExtend, String promptExtendMode, Boolean enableThinking, Long seed, Boolean watermark) {
            this(sessionKey, actor, mode, prompt, finalPrompt, promptOptimized, modelName, size, count,
                    references, mask, negativePrompt, promptExtend, promptExtendMode, enableThinking, seed, watermark, Map.of());
        }

        /** 兼容旧调用方：不带 dashscope_mm 专有参数。 */
        public Request(String sessionKey, String actor, String mode, String prompt,
                       String finalPrompt, Boolean promptOptimized, String modelName,
                       String size, Integer count,
                       List<ImageGenerationRequest.ImageInput> references,
                       ImageGenerationRequest.ImageInput mask, String negativePrompt) {
            this(sessionKey, actor, mode, prompt, finalPrompt, promptOptimized, modelName, size, count,
                    references, mask, negativePrompt, null, null, null, null, null);
        }
    }

    /** 一次生图结果（图片已落盘并登记归属）。 */
    public record Outcome(String messageId, String model, Double cost,
                          List<GeneratedImageStore.StoredImage> images,
                          String prompt, String promptOriginal, boolean promptOptimized) {}

    /**
     * 把请求里的 base64 参考图落盘为受控引用（MCH-02）。
     *
     * <p>任务式链路由 {@link ImageGenerationTaskService} 在执行前调用一次，
     * 成功/失败/取消的历史记录共用同一批引用，重试也不会产生第二份副本；
     * 同步内联链路（{@link #generate(Request, CancellationToken, ImagePhaseListener)}）
     * 在参数校验通过后才落盘，不留孤儿。URL 形式的参考图不是本地受控附件，不落盘。</p>
     *
     * <p>任一张失败即回滚已落盘的部分——绝不把半批引用交给上层。</p>
     *
     * @throws IllegalArgumentException 缺少归属身份或图片格式/大小非法
     */
    public List<String> persistReferenceImages(Request request) {
        String actor = requireText(request.actor(), "缺少图片归属身份");
        List<ImageGenerationRequest.ImageInput> references = request.references() == null
                ? List.of() : request.references();
        List<String> persisted = new ArrayList<>();
        try {
            for (ImageGenerationRequest.ImageInput input : references) {
                if (input == null || !input.hasBase64()) continue;
                GeneratedImageStore.StoredImage image =
                        imageStore.storeReference(input.getMimeType(), input.getBase64Data(), actor);
                persisted.add(image.reference());
            }
        } catch (RuntimeException e) {
            persisted.forEach(imageStore::deleteQuietly);
            throw e;
        }
        return List.copyOf(persisted);
    }

    /**
     * 执行一次直连生图并写入会话历史。
     *
     * <p>同步内联入口：参考图在参数校验通过后落盘并随成功消息入历史。</p>
     *
     * @throws IllegalArgumentException 参数非法（提示词为空、数量/尺寸越界、模型不可用等）
     * @throws IllegalStateException    全部候选模型失败（消息汇总各模型错误）
     */
    public Outcome generate(Request request, CancellationToken token,
                            com.zl.ai.gladosclaw.providers.ImagePhaseListener phaseListener) {
        return generate(request, token, phaseListener, null);
    }

    /**
     * 任务式入口（MCH-02）：参考图已由任务服务统一落盘并传入，
     * 成功历史与失败/取消历史共用同一批受控引用。
     *
     * @param persistedReferences 已落盘的参考图引用；null 表示由本方法自行落盘（同步链路）
     */
    public Outcome generate(Request request, CancellationToken token,
                            com.zl.ai.gladosclaw.providers.ImagePhaseListener phaseListener,
                            List<String> persistedReferences) {
        return generateWithResult(request, token, phaseListener, persistedReferences, null);
    }

    @Override
    public Outcome recover(ImageTaskRecord record, CancellationToken token,
                            com.zl.ai.gladosclaw.providers.ImagePhaseListener listener) {
        var recovered = imageService.recover(record.mediaTaskSnapshot(), token, listener);
        var result = new ImageGenerationResult(recovered.getImages(), record.model(), recovered.getEstimatedCost());
        var request = new Request(record.sessionKey(), record.actor(), record.mode(), record.finalPrompt(),
                null, false, record.model(), null, null, List.of(), null, null);
        return generateWithResult(request, token, listener, record.referenceImages(), result);
    }

    private Outcome generateWithResult(Request request, CancellationToken token,
                            com.zl.ai.gladosclaw.providers.ImagePhaseListener phaseListener,
                            List<String> persistedReferences, ImageGenerationResult recovered) {
        String sessionKey = requireText(request.sessionKey(), "sessionId 不能为空");
        String actor = requireText(request.actor(), "缺少图片归属身份");
        String originalPrompt = requireText(request.prompt(), "生图描述（prompt）不能为空");
        // FR-10.1：默认逐字提交原始输入；只有用户显式确认过优化版本时才使用最终值
        String finalPrompt = request.finalPrompt() == null || request.finalPrompt().isBlank()
                ? originalPrompt : request.finalPrompt();
        boolean optimized = Boolean.TRUE.equals(request.promptOptimized())
                && !finalPrompt.equals(originalPrompt);
        String mode = isEditMode(request.mode()) ? Message.MODE_IMAGE_EDIT : Message.MODE_IMAGE;

        List<ImageGenerationRequest.ImageInput> references = request.references() == null
                ? List.of() : request.references();
        if (recovered == null && isEditMode(request.mode()) && references.isEmpty()) {
            throw new IllegalArgumentException("智能修图需要至少一张参考图片");
        }
        if (request.mask() != null && references.size() != 1) {
            throw new IllegalArgumentException("遮罩编辑只支持恰好一张参考图片");
        }

        ImageGenerationRequest imageRequest = new ImageGenerationRequest(finalPrompt);
        if (!references.isEmpty()) imageRequest.setReferenceImages(references);
        imageRequest.setMaskImage(request.mask());
        imageRequest.setOptions(request.options());
        if (request.modelName() != null && !request.modelName().isBlank()) {
            imageRequest.setModelName(request.modelName().trim());
        }
        if (request.negativePrompt() != null && !request.negativePrompt().isBlank()) {
            imageRequest.setNegativePrompt(request.negativePrompt().trim());
        }
        var definition = imageService.definitionByName(request.modelName());
        imageRequest.setSize(definition != null && definition.usesCustomMediaAdapter() ? request.size() : validateSize(request.size()));
        if (request.count() != null || definition == null || definition.getMediaAdapter() == null
                || definition.getMediaAdapter().selected().getParameters().containsKey("count"))
            imageRequest.setCount(validateCount(request.count(), request.modelName()));
        imageRequest.setPromptExtend(request.promptExtend());
        imageRequest.setPromptExtendMode(request.promptExtendMode());
        imageRequest.setEnableThinking(request.enableThinking());
        imageRequest.setSeed(request.seed());
        imageRequest.setWatermark(request.watermark());

        ImageGenerationResult result = recovered != null ? recovered : imageService.generate(imageRequest, token, phaseListener);
        List<ImageGenerationResult.ImageOutput> outputs = result == null || result.getImages() == null
                ? List.of() : result.getImages();
        if (outputs.isEmpty()) {
            throw new IllegalStateException("生图未返回任何图片");
        }

        // 落盘 + 归属登记：任一失败即回滚本批已落盘文件，绝不留孤儿
        List<GeneratedImageStore.StoredImage> stored = new ArrayList<>();
        List<GeneratedImage> produced = new ArrayList<>();
        try {
            for (ImageGenerationResult.ImageOutput output : outputs) {
                GeneratedImageStore.StoredImage image = imageStore.store(output.getMimeType(),
                        output.getBase64Data(), actor);
                stored.add(image);
                produced.add(new GeneratedImage(image.reference(), result.getModelUsed(),
                        perImageCost(result, outputs.size())));
            }
        } catch (RuntimeException persistFailure) {
            stored.forEach(image -> imageStore.deleteQuietly(image.reference()));
            logger.error("Direct image mode persistence failed; rolled back batch", Map.of(
                    "session", sessionKey,
                    "stored", stored.size(),
                    "error", persistFailure.getMessage() == null
                            ? persistFailure.getClass().getSimpleName() : persistFailure.getMessage()));
            throw persistFailure;
        }

        if (persistedReferences == null) {
            persistedReferences = persistReferenceImages(request);
        }
        // 生图请求与普通聊天一样必须以 user → assistant 的顺序落盘。此前只有前端
        // 临时渲染了 user 气泡，重启后服务端只返回 assistant，导致提示词被错误显示
        // 为 AI 回复；参考图也没有可归属的用户消息。
        Message userMessage = imageUserMessage(mode, finalPrompt, originalPrompt, optimized, persistedReferences);
        sessions.addFullMessage(sessionKey, userMessage);

        Message message = new Message("assistant", "");
        message.setMode(mode);
        message.setImagePrompt(finalPrompt);
        message.setImagePromptOriginal(originalPrompt);
        message.setImagePromptOptimized(optimized);
        message.setImageStatus("succeeded");
        // MCH-02：参考图只归属于 user 消息；assistant 只保存生成结果，避免历史
        // 回放时把请求附件误并入助手气泡。
        GeneratedImageAttachments.attach(message, produced);
        sessions.addFullMessage(sessionKey, message);
        sessions.save(sessions.getOrCreate(sessionKey));

        logger.info("Direct image mode completed", Map.of(
                "session", sessionKey,
                "mode", mode,
                "model", String.valueOf(result.getModelUsed()),
                "images", stored.size(),
                "prompt_optimized", optimized,
                "prompt_length", finalPrompt.length()));
        return new Outcome(message.getMessageId(), result.getModelUsed(),
                result.getEstimatedCost(), List.copyOf(stored), finalPrompt, originalPrompt, optimized);
    }

    private static Double perImageCost(ImageGenerationResult result, int imageCount) {
        if (result.getEstimatedCost() == null || imageCount <= 0) return null;
        return result.getEstimatedCost() / imageCount;
    }

    /**
     * 失败/取消也写入历史（需求 §11.5）：保留模式、提示词、失败状态与统一错误码，
     * 不保留敏感错误原文——{@code message} 必须是服务端生成的人话说明（已脱敏限长），
     * 不得携带供应商原始响应、API Key、签名 URL 或图片字节。
     *
     * <p>{@code status} 为 {@code "failed"} 或 {@code "cancelled"}；错误码为 null 时
     * 不写 {@code imageErrorCode}。</p>
     */
    public void recordFailure(String sessionKey, String mode, String originalPrompt,
                              String finalPrompt, boolean promptOptimized,
                              String status, String errorCode, String message) {
        recordFailure(sessionKey, mode, originalPrompt, finalPrompt, promptOptimized,
                status, errorCode, message, List.of());
    }

    /**
     * 失败/取消也写入历史（需求 §11.5）：保留模式、提示词、失败状态与统一错误码，
     * 不保留敏感错误原文——{@code message} 必须是服务端生成的人话说明（已脱敏限长），
     * 不得携带供应商原始响应、API Key、签名 URL 或图片字节。
     *
     * <p>MCH-02：{@code referenceImages} 为提交时已落盘的用户参考图引用，
     * 随失败/取消记录入历史，刷新后同样可恢复展示。</p>
     *
     * <p>{@code status} 为 {@code "failed"} 或 {@code "cancelled"}；错误码为 null 时
     * 不写 {@code imageErrorCode}。</p>
     */
    public void recordFailure(String sessionKey, String mode, String originalPrompt,
                              String finalPrompt, boolean promptOptimized,
                              String status, String errorCode, String message,
                              List<String> referenceImages) {
        String session = sessionKey == null || sessionKey.isBlank() ? null : sessionKey.trim();
        if (session == null) return;
        boolean cancelled = "cancelled".equalsIgnoreCase(status);
        String resolvedPrompt = finalPrompt != null && !finalPrompt.isBlank() ? finalPrompt : originalPrompt;
        boolean optimized = promptOptimized && finalPrompt != null && originalPrompt != null
                && !finalPrompt.equals(originalPrompt);
        sessions.addFullMessage(session,
                imageUserMessage(mode, resolvedPrompt, originalPrompt, optimized, referenceImages));

        Message entry = new Message("assistant",
                message == null || message.isBlank()
                        ? (cancelled ? "生图已取消" : "图片生成失败") : message);
        entry.setMode(isEditMode(mode) ? Message.MODE_IMAGE_EDIT : Message.MODE_IMAGE);
        if (finalPrompt != null && !finalPrompt.isBlank()) entry.setImagePrompt(finalPrompt);
        if (originalPrompt != null && !originalPrompt.isBlank()) {
            entry.setImagePromptOriginal(originalPrompt);
        }
        if (optimized) entry.setImagePromptOptimized(true);
        entry.setImageStatus(cancelled ? "cancelled" : "failed");
        if (errorCode != null && !errorCode.isBlank()) entry.setImageErrorCode(errorCode);
        // 失败/取消时参考图已经归属于前面的 user 消息；assistant 只保存状态与错误。
        sessions.addFullMessage(session, entry);
        sessions.save(sessions.getOrCreate(session));
        logger.info("Direct image mode failure recorded", Map.of(
                "session", session,
                "status", cancelled ? "cancelled" : "failed",
                "error_code", String.valueOf(errorCode)));
    }

    /** 创建可在重启后恢复的生图用户消息；参考图只保存受控工作区引用。 */
    private static Message imageUserMessage(String mode, String finalPrompt, String originalPrompt,
                                             boolean optimized, List<String> referenceImages) {
        Message user = Message.user(finalPrompt == null ? "" : finalPrompt);
        user.setMode(isEditMode(mode) ? Message.MODE_IMAGE_EDIT : Message.MODE_IMAGE);
        if (finalPrompt != null && !finalPrompt.isBlank()) user.setImagePrompt(finalPrompt);
        if (originalPrompt != null && !originalPrompt.isBlank()) user.setImagePromptOriginal(originalPrompt);
        if (optimized) user.setImagePromptOptimized(true);
        if (referenceImages != null && !referenceImages.isEmpty()) user.setReferenceImages(referenceImages);
        return user;
    }

    /** 模式归一化：接口层用 {@code edit}，历史消息用 {@code image_edit}，两者等价。 */
    private static boolean isEditMode(String mode) {
        return mode != null && ("edit".equalsIgnoreCase(mode.trim())
                || Message.MODE_IMAGE_EDIT.equalsIgnoreCase(mode.trim()));
    }

    private static String requireText(String value, String message) {
        if (value == null || value.isBlank()) throw new IllegalArgumentException(message);
        return value.trim();
    }

    /** FR-11.1：尺寸非法直接拒绝，不静默忽略。 */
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

    /**
     * FR-11.1：数量越界直接拒绝，不静默截断到上限。
     *
     * <p>上限来源统一为模型能力 Schema（需求 §5：UI 与后端同一份规范）：
     * 点名模型且该模型可解析时按其 {@code capabilities.batch_count.max}
     * （例如 qwen-image 为 6、sd_webui 为 1），否则用全局默认
     * {@link #MAX_COUNT}（与派生默认一致，保持旧行为）。</p>
     */
    private Integer validateCount(Integer count, String modelName) {
        if (count == null) return null;
        int max = maxCountFor(modelName);
        if (count < 1 || count > max) {
            throw new IllegalArgumentException("生成数量必须在 1~" + max + " 之间，当前：" + count);
        }
        return count;
    }

    /** 解析点名模型的数量上限；无模型上下文时回落到全局默认。 */
    private int maxCountFor(String modelName) {
        ModelsConfig.ModelDefinition definition = imageService.definitionByName(modelName);
        if (definition == null || !definition.isImageCapable()) return MAX_COUNT;
        if (definition.usesCustomMediaAdapter()) {
            var count = definition.getMediaAdapter().selected().getParameters().get("count");
            return count == null ? 1 : count.getMax() == null ? MAX_COUNT : Math.min(20, count.getMax().intValue());
        }
        ImageModelSchema schema = definition.effectiveImageSchema();
        if (schema == null || schema.getCapabilities() == null) return MAX_COUNT;
        return schema.getCapabilities().maxBatchCount();
    }
}
