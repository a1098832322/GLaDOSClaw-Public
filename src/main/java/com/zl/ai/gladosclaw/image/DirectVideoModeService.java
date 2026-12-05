package com.zl.ai.gladosclaw.image;

import com.zl.ai.gladosclaw.logger.GladosClawLogger;
import com.zl.ai.gladosclaw.providers.Message;
import com.zl.ai.gladosclaw.providers.VideoGenerationRequest;
import com.zl.ai.gladosclaw.providers.VideoGenerationResult;
import com.zl.ai.gladosclaw.providers.VideoGenerationService;
import com.zl.ai.gladosclaw.runtime.CancellationToken;
import com.zl.ai.gladosclaw.session.SessionManager;
import com.zl.ai.gladosclaw.tools.GeneratedVideo;
import com.zl.ai.gladosclaw.tools.GeneratedVideoAttachments;
import com.zl.ai.gladosclaw.tools.GeneratedImageStore;
import com.zl.ai.gladosclaw.tools.GeneratedVideoStore;

import java.util.List;
import java.util.Map;

/**
 * AI 视频模式的直连服务（需求 VGI-06/07）：任务式链路的执行语义与历史落盘。
 *
 * <p>与 {@link DirectImageModeService} 同构——本服务<b>不经过</b>主聊天模型、
 * ReAct 回路或工具链，直接调 {@link VideoGenerationService} 完成「提交 → 轮询 →
 * 下载转存」，再把已校验并落盘的视频作为一条 {@code mode=video} 的 assistant 消息
 * 写入同一会话历史。</p>
 *
 * <p>作为 {@link VideoGenerationTaskService.Executor} 的实现：任务服务只负责
 * 任务对象生命周期与阶段事件，真正的生成、落盘、历史写入都在这里完成，保证
 * 成功/失败/取消共用同一批落盘结果与同一套历史语义。</p>
 */
public final class DirectVideoModeService implements VideoGenerationTaskService.Executor {

    private static final GladosClawLogger logger = GladosClawLogger.getLogger("agent.video.mode");

    private final VideoGenerationService videoService;
    private final GeneratedVideoStore videoStore;
    private final GeneratedImageStore imageStore;
    private final SessionManager sessions;

    public DirectVideoModeService(VideoGenerationService videoService, GeneratedVideoStore videoStore,
                                  SessionManager sessions) {
        this(videoService, videoStore, null, sessions);
    }

    public DirectVideoModeService(VideoGenerationService videoService, GeneratedVideoStore videoStore,
                                  GeneratedImageStore imageStore, SessionManager sessions) {
        this.videoService = videoService;
        this.videoStore = videoStore;
        this.imageStore = imageStore;
        this.sessions = sessions;
    }

    @Override
    public List<String> prepareRequest(String sessionKey, String actor, VideoGenerationRequest request) {
        String session = requireText(sessionKey, "sessionId 不能为空");
        String owner = requireText(actor, "缺少视频归属身份");
        String prompt = requireText(request == null ? null : request.getPrompt(), "视频描述（prompt）不能为空");
        List<String> references = persistReferenceImages(request, owner);
        List<String> videos = new java.util.ArrayList<>();
        try {
            for (var media : request.mediaList()) {
                if (media != null && media.hasBase64() && (media.getKind() == VideoGenerationRequest.MediaKind.VIDEO
                        || media.getKind() == VideoGenerationRequest.MediaKind.REFERENCE_VIDEO)) {
                    videos.add(videoStore.store(media.getMimeType(), media.getBase64Data(), owner).reference());
                }
            }
            Message user = Message.user(prompt, references);
            user.setMode(Message.MODE_VIDEO);
            user.setVideoPrompt(prompt);
            if (!references.isEmpty()) user.setReferenceImages(references);
            if (!videos.isEmpty()) user.setVideos(videos);
            sessions.addFullMessage(session, user);
            sessions.save(sessions.getOrCreate(session));
        } catch (RuntimeException e) {
            videos.forEach(videoStore::deleteQuietly);
            if (imageStore != null) references.forEach(imageStore::deleteQuietly);
            throw e;
        }
        return references;
    }

    /**
     * 执行一次视频生成并落盘 + 写 mode=video 成功历史。
     *
     * @throws IllegalArgumentException 参数非法（提示词为空等）
     * @throws IllegalStateException    全部候选模型失败（消息汇总各模型错误）
     */
    @Override
    public VideoGenerationTaskService.Outcome generate(String sessionKey, String actor,
                                                       VideoGenerationRequest request,
                                                       CancellationToken token,
                                                       com.zl.ai.gladosclaw.providers.ImagePhaseListener phaseListener) {
        return generate(sessionKey, actor, request, token, phaseListener, List.of());
    }

    @Override
    public VideoGenerationTaskService.Outcome generate(String sessionKey, String actor,
                                                       VideoGenerationRequest request,
                                                       CancellationToken token,
                                                       com.zl.ai.gladosclaw.providers.ImagePhaseListener phaseListener,
                                                       List<String> referenceImages) {
        String session = requireText(sessionKey, "sessionId 不能为空");
        String owner = requireText(actor, "缺少视频归属身份");
        String prompt = requireText(request == null ? null : request.getPrompt(), "视频描述（prompt）不能为空");

        VideoGenerationResult result = videoService.generate(request, token, phaseListener);
        List<VideoGenerationResult.VideoOutput> outputs =
                result == null || result.getVideos() == null ? List.of() : result.getVideos();
        if (outputs.isEmpty()) {
            throw new IllegalStateException("视频生成未返回任何视频");
        }

        VideoGenerationResult.VideoOutput first = outputs.get(0);
        String model = result.getModelUsed() == null ? "" : result.getModelUsed();
        GeneratedVideoStore.StoredVideo stored;
        try {
            stored = videoStore.store(first.getMimeType(), first.getBase64Data(), owner);
        } catch (RuntimeException persistFailure) {
            logger.error("Direct video mode persistence failed", Map.of(
                    "session", session,
                    "error", persistFailure.getMessage() == null
                            ? persistFailure.getClass().getSimpleName() : persistFailure.getMessage()));
            throw persistFailure;
        }

        Message message = new Message("assistant", prompt);
        message.setMode(Message.MODE_VIDEO);
        message.setVideoPrompt(prompt);
        message.setVideoStatus("succeeded");
        if (referenceImages != null && !referenceImages.isEmpty()) {
            message.setReferenceImages(referenceImages);
        }
        GeneratedVideoAttachments.attach(message, List.of(new GeneratedVideo(
                stored.reference(), model, result.getEstimatedCost(),
                first.getDurationSeconds(), first.getFps())));
        sessions.addFullMessage(session, message);
        sessions.save(sessions.getOrCreate(session));

        logger.info("Direct video mode completed", Map.of(
                "session", session,
                "model", model,
                "reference", stored.reference(),
                "prompt_length", prompt.length()));
        return new VideoGenerationTaskService.Outcome(
                model, result.getEstimatedCost(), stored, first.getDurationSeconds(), first.getFps());
    }

    @Override
    public VideoGenerationTaskService.Outcome recover(String sessionKey, String actor, String providerModel,
                                                       String providerTaskId, VideoGenerationRequest request,
                                                       CancellationToken token,
                                                       com.zl.ai.gladosclaw.providers.ImagePhaseListener phaseListener,
                                                       List<String> referenceImages) {
        String session = requireText(sessionKey, "sessionId 不能为空");
        String owner = requireText(actor, "缺少视频归属身份");
        String prompt = requireText(request == null ? null : request.getPrompt(), "视频描述（prompt）不能为空");
        String recoveryModel = request.getRecoverySnapshot() != null && request.getModelName() != null
                ? request.getModelName() : providerModel;
        VideoGenerationResult result = videoService.recover(recoveryModel, providerTaskId, request,
                token, phaseListener);
        List<VideoGenerationResult.VideoOutput> outputs = result == null || result.getVideos() == null
                ? List.of() : result.getVideos();
        if (outputs.isEmpty()) throw new IllegalStateException("供应商任务未返回任何视频");
        VideoGenerationResult.VideoOutput first = outputs.get(0);
        GeneratedVideoStore.StoredVideo stored = videoStore.store(first.getMimeType(), first.getBase64Data(), owner);
        String model = result.getModelUsed() == null ? providerModel : result.getModelUsed();
        Message message = new Message("assistant", prompt);
        message.setMode(Message.MODE_VIDEO);
        message.setVideoPrompt(prompt);
        message.setVideoStatus("succeeded");
        if (referenceImages != null && !referenceImages.isEmpty()) message.setReferenceImages(referenceImages);
        GeneratedVideoAttachments.attach(message, List.of(new GeneratedVideo(
                stored.reference(), model, result.getEstimatedCost(), first.getDurationSeconds(), first.getFps())));
        sessions.addFullMessage(session, message);
        sessions.save(sessions.getOrCreate(session));
        return new VideoGenerationTaskService.Outcome(model, result.getEstimatedCost(), stored,
                first.getDurationSeconds(), first.getFps());
    }

    /**
     * 失败/取消也写入历史（VGI-07）：保留模式、提示词、失败状态与统一错误码，
     * 不保留敏感错误原文。{@code status} 为 {@code "failed"} 或 {@code "cancelled"}。
     */
    @Override
    public void recordFailure(String sessionKey, String operation, String prompt,
                              String status, String errorCode, String message) {
        recordFailure(sessionKey, operation, prompt, status, errorCode, message, List.of());
    }

    @Override
    public void recordFailure(String sessionKey, String operation, String prompt,
                              String status, String errorCode, String message,
                              List<String> referenceImages) {
        String session = sessionKey == null || sessionKey.isBlank() ? null : sessionKey.trim();
        if (session == null) return;
        boolean cancelled = "cancelled".equalsIgnoreCase(status);
        Message entry = new Message("assistant",
                message == null || message.isBlank()
                        ? (cancelled ? "视频已取消" : "视频生成失败") : message);
        entry.setMode(Message.MODE_VIDEO);
        if (prompt != null && !prompt.isBlank()) entry.setVideoPrompt(prompt);
        entry.setVideoStatus(cancelled ? "cancelled" : "failed");
        if (errorCode != null && !errorCode.isBlank()) entry.setVideoErrorCode(errorCode);
        if (referenceImages != null && !referenceImages.isEmpty()) {
            entry.setReferenceImages(referenceImages);
        }
        sessions.addFullMessage(session, entry);
        sessions.save(sessions.getOrCreate(session));
        logger.info("Direct video mode failure recorded", Map.of(
                "session", session,
                "status", cancelled ? "cancelled" : "failed",
                "error_code", String.valueOf(errorCode)));
    }

    private List<String> persistReferenceImages(VideoGenerationRequest request, String owner) {
        if (imageStore == null || request == null || request.mediaList().isEmpty()) return List.of();
        List<String> persisted = new java.util.ArrayList<>();
        try {
            for (VideoGenerationRequest.VideoMedia media : request.mediaList()) {
                if (media == null || !media.hasBase64()) continue;
                if (media.getKind() != VideoGenerationRequest.MediaKind.FIRST_FRAME
                        && media.getKind() != VideoGenerationRequest.MediaKind.REFERENCE_IMAGE) continue;
                persisted.add(imageStore.storeReference(media.getMimeType(), media.getBase64Data(), owner).reference());
            }
            return List.copyOf(persisted);
        } catch (RuntimeException e) {
            persisted.forEach(imageStore::deleteQuietly);
            throw e;
        }
    }

    private static String requireText(String value, String message) {
        if (value == null || value.isBlank()) throw new IllegalArgumentException(message);
        return value.trim();
    }
}
