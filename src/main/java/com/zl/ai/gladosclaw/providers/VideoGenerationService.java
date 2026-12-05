package com.zl.ai.gladosclaw.providers;

import com.zl.ai.gladosclaw.config.ModelsConfig;
import com.zl.ai.gladosclaw.config.ProvidersConfig;
import com.zl.ai.gladosclaw.config.VideoGenerationProtocol;
import com.zl.ai.gladosclaw.logger.GladosClawLogger;
import com.zl.ai.gladosclaw.providers.imagetask.ImageTaskException;
import com.zl.ai.gladosclaw.providers.imagetask.ImageTaskSpec;
import com.zl.ai.gladosclaw.providers.videotask.VideoTaskEngine;
import com.zl.ai.gladosclaw.runtime.CancellationToken;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;

/**
 * 统一视频生成服务（需求 VGI-05 / VGI-08）：模型选择、成本计算、异步执行编排。
 *
 * <p>与 {@link ImageGenerationService} 同构：视频 API 只支持异步，因此没有同步
 * 分支，直接复用声明式异步任务引擎（{@code ImageTaskSpec} 快照 + {@code VideoTaskEngine}
 * 提交/轮询/下载）。视频请求构建差异全部收敛在 {@link VideoRequestBuilder}。</p>
 *
 * <p>成本护栏（需求 D4）：视频按秒计费，成本 = {@code cost_per_second × duration}，
 * 远高于生图；本服务只负责<b>回写成本</b>，确认弹窗与阈值自动放行由工具化层（阶段三）
 * 复用生图 IGF 方案实现。</p>
 */
public class VideoGenerationService {

    private static final GladosClawLogger logger = GladosClawLogger.getLogger("agent.video");

    /** 未显式指定时长时的默认秒数（wan3 / happyhorse 默认 5，调研 §2.3）。 */
    private static final int DEFAULT_DURATION_SECONDS = 5;

    private final ModelsConfig models;
    private final ProvidersConfig providers;

    /** 可注入的异步任务执行器，测试时替换为桩实现。 */
    interface TaskExecutor {
        VideoGenerationResult execute(ImageTaskSpec spec,
                                      com.fasterxml.jackson.databind.node.ObjectNode baseSubmitBody,
                                      VideoGenerationRequest request,
                                      CancellationToken token,
                                      ImagePhaseListener phaseListener) throws Exception;

        default VideoGenerationResult recover(ImageTaskSpec spec, String providerTaskId,
                                              VideoGenerationRequest request,
                                              CancellationToken token,
                                              ImagePhaseListener phaseListener) throws Exception {
            throw new UnsupportedOperationException("视频供应商不支持结果恢复");
        }
    }

    private final TaskExecutor taskExecutor;

    /**
     * 已保存的声明式 VIDEO 集成桥接（WT-01）。只接受<b>显式点名</b>的模型；
     * 未点名时完全不参与自动选型，避免未经确认产生费用。
     */
    private volatile MediaGenerationBridge mediaGenerationBridge;
    private com.zl.ai.gladosclaw.providers.media.MediaAdapterRuntime mediaAdapters = new com.zl.ai.gladosclaw.providers.media.MediaAdapterRuntime();
    public void setMediaAdapterRuntime(com.zl.ai.gladosclaw.providers.media.MediaAdapterRuntime runtime) { this.mediaAdapters = runtime; }
    private volatile com.zl.ai.gladosclaw.tools.TokenUsageStore usageStore;

    public void setTokenUsageStore(com.zl.ai.gladosclaw.tools.TokenUsageStore store) { this.usageStore = store; }

    public void setMediaGenerationBridge(MediaGenerationBridge bridge) {
        this.mediaGenerationBridge = bridge;
    }

    public VideoGenerationService(ModelsConfig models, ProvidersConfig providers) {
        VideoTaskEngine engine = new VideoTaskEngine();
        this.models = models;
        this.providers = providers;
        this.taskExecutor = new TaskExecutor() {
            @Override
            public VideoGenerationResult execute(ImageTaskSpec spec,
                                                  com.fasterxml.jackson.databind.node.ObjectNode body,
                                                  VideoGenerationRequest request,
                                                  CancellationToken token,
                                                  ImagePhaseListener listener) throws Exception {
                return engine.execute(spec, body, request, token, listener);
            }

            @Override
            public VideoGenerationResult recover(ImageTaskSpec spec, String providerTaskId,
                                                 VideoGenerationRequest request,
                                                 CancellationToken token,
                                                 ImagePhaseListener listener) throws Exception {
                return engine.recover(spec, providerTaskId, request, token, listener);
            }
        };
    }

    VideoGenerationService(ModelsConfig models, ProvidersConfig providers, TaskExecutor taskExecutor) {
        this.models = models;
        this.providers = providers;
        this.taskExecutor = taskExecutor;
    }

    /** Query an already submitted provider task and download its result without resubmitting. */
    public VideoGenerationResult recover(String modelName, String providerTaskId,
                                         VideoGenerationRequest request,
                                         CancellationToken token,
                                         ImagePhaseListener phaseListener) {
        if (providerTaskId == null || providerTaskId.isBlank() || providerTaskId.length() > 1024
                || providerTaskId.chars().anyMatch(Character::isISOControl)) {
            throw new IllegalArgumentException("供应商任务 ID 格式无效");
        }
        Candidate candidate;
        var recovery = request == null ? null : request.getRecoverySnapshot();
        if (recovery != null) {
            var provider = providers.getByName(recovery.getProvider());
            if (provider == null || !java.util.Objects.equals(provider.getApiBase(), recovery.getApiBase()))
                throw new IllegalArgumentException("原任务供应商连接已更换，无法使用新连接查询旧任务");
            var definition = new ModelsConfig.ModelDefinition(); definition.setType("video"); definition.setProvider(recovery.getProvider()); definition.setModel(recovery.getModel());
            com.zl.ai.gladosclaw.providers.media.MediaAdapterModels.apply(definition, recovery.getBinding());
            candidate = new Candidate(modelName, definition, provider);
        } else candidate = findCandidate(modelName);
        if (candidate == null) throw new IllegalArgumentException("视频模型已不存在或未配置异步协议");
        if (!candidate.definition().usesCustomMediaAdapter() && !providerTaskId.matches("[A-Za-z0-9._~-]{1,256}"))
            throw new IllegalArgumentException("供应商任务 ID 格式无效");
        String violation = candidate.definition().videoExecutionViolation().orElse(null);
        if (violation != null) throw new IllegalStateException(violation);
        try {
            ImageTaskSpec spec = ImageTaskSpec.ofVideo(candidate.definition(), candidate.provider(),
                    ProviderLogSanitizer.correlationId(Map.of()));
            VideoGenerationResult raw = candidate.definition().usesCustomMediaAdapter()
                    ? mediaAdapters.video(request == null ? new VideoGenerationRequest() : request, candidate.definition(), candidate.provider(), token, phaseListener, providerTaskId)
                    : taskExecutor.recover(spec, providerTaskId, request, token, phaseListener);
            List<VideoGenerationResult.VideoOutput> videos = raw == null ? List.of() : raw.getVideos();
            if (videos.isEmpty()) throw new IllegalStateException("供应商任务未返回可用的视频结果");
            Double cost = candidate.definition().showsVideoCost() && recovery == null && request != null && effectiveSeconds(request, candidate.definition()) > 0
                    ? round4(candidate.definition().getCostPerSecond() * effectiveSeconds(request, candidate.definition())) : null;
            return new VideoGenerationResult(videos, candidate.name(), cost);
        } catch (ImageTaskException e) {
            throw new IllegalStateException("视频结果恢复失败：" + e.getMessage(), e);
        } catch (UnsupportedOperationException e) {
            throw new IllegalStateException("当前视频供应商不支持结果恢复", e);
        } catch (Exception e) {
            if (e instanceof RuntimeException runtime) throw runtime;
            throw new IllegalStateException("视频结果恢复失败：" + e.getMessage(), e);
        }
    }

    public ModelsConfig.ModelDefinition definitionByName(String name) { return models.getDefinitions().get(name); }

    private Candidate findCandidate(String modelName) {
        if (modelName == null || modelName.isBlank()) return null;
        for (Map.Entry<String, ModelsConfig.ModelDefinition> entry : models.getDefinitions().entrySet()) {
            ModelsConfig.ModelDefinition definition = entry.getValue();
            if (!entry.getKey().equals(modelName) && !modelName.equals(definition.getModel())) continue;
            if (!definition.isVideoCapable() || definition.getSafeVideoProtocol() == VideoGenerationProtocol.NONE) continue;
            ProvidersConfig.ProviderConfig provider = providers.getByName(definition.getProvider());
            if (provider == null || provider.getApiBase() == null || provider.getApiBase().isBlank()) return null;
            return new Candidate(entry.getKey(), definition, provider);
        }
        return null;
    }

    public VideoGenerationResult generate(VideoGenerationRequest request) {
        return generate(request, null, null);
    }

    public VideoGenerationResult generate(VideoGenerationRequest request, CancellationToken token) {
        return generate(request, token, null);
    }

    /**
     * 执行一次视频生成。
     *
     * @throws IllegalArgumentException 请求不合法或没有任何可用视频模型
     * @throws IllegalStateException 全部候选模型都失败（消息汇总各模型错误）
     */
    public VideoGenerationResult generate(VideoGenerationRequest request, CancellationToken token,
                                          ImagePhaseListener phaseListener) {
        if (request == null || request.getPrompt() == null || request.getPrompt().isBlank()) {
            throw new IllegalArgumentException("视频描述（prompt）不能为空");
        }
        // WT-01：点名声明式集成时直连，不回退到其他模型。
        String requestedIntegration = namedIntegration(request.getModelName());
        MediaGenerationBridge bridge = bridgeFor(requestedIntegration);
        if (bridge != null) {
            try {
                VideoGenerationResult result = bridge.generateVideo(requestedIntegration, request);
                List<VideoGenerationResult.VideoOutput> videos =
                        result == null ? List.of() : result.getVideos();
                if (videos.isEmpty()) {
                    throw new IllegalStateException("视频集成「" + requestedIntegration
                            + "」未返回可用的视频结果");
                }
                if (usageStore != null) usageStore.recordMedia("video", "integration", requestedIntegration, null,
                        "media", "VideoGenerationService.generate");
                return new VideoGenerationResult(videos, requestedIntegration, null);
            } catch (Exception e) {
                String reason = e.getMessage() == null
                        ? e.getClass().getSimpleName() : e.getMessage();
                logger.warn("Video integration generation failed; not falling back", Map.of(
                        "model", requestedIntegration,
                        "error", reason));
                throw new IllegalStateException("视频集成「" + requestedIntegration
                        + "」调用失败：" + reason, e);
            }
        }
        String capability = request.capability();
        List<Candidate> candidates = selectCandidates(request, capability);
        if (candidates.isEmpty()) {
            throw new IllegalArgumentException("未找到支持" + capabilityLabel(capability)
                    + "的视频模型：请在「模型管理」中添加类型为 video、能力包含 " + capability
                    + " 且配置了视频协议（video_protocol）与 video_execution 的模型");
        }

        List<String> failures = new ArrayList<>();
        for (Candidate candidate : candidates) {
            String violation = candidate.definition().videoExecutionViolation().orElse(null);
            if (violation != null) {
                failures.add(candidate.name() + ": " + violation);
                continue;
            }
            try {
                var executionRequest = com.zl.ai.gladosclaw.providers.media.BuiltinMediaOptions.video(request, candidate.definition());
                VideoGenerationResult raw;
                if (candidate.definition().usesCustomMediaAdapter()) {
                    raw = mediaAdapters.video(executionRequest, candidate.definition(), candidate.provider(), token, phaseListener, null);
                } else {
                    String correlationId = ProviderLogSanitizer.correlationId(Map.of());
                    ImageTaskSpec spec = ImageTaskSpec.ofVideo(candidate.definition(), candidate.provider(), correlationId);
                    var baseBody = VideoRequestBuilder.buildSubmitBody(executionRequest, candidate.definition());
                    raw = taskExecutor.execute(spec, baseBody, executionRequest, token, phaseListener);
                }
                List<VideoGenerationResult.VideoOutput> videos =
                        raw != null ? raw.getVideos() : List.of();
                if (videos.isEmpty()) {
                    failures.add(candidate.name() + ": 响应中无视频");
                    continue;
                }
                Double cost = candidate.definition().showsVideoCost() && effectiveSeconds(executionRequest, candidate.definition()) > 0
                        ? round4(candidate.definition().getCostPerSecond() * effectiveSeconds(executionRequest, candidate.definition()))
                        : null;
                if (usageStore != null) usageStore.recordMedia("video", candidate.definition().getProvider(), candidate.name(), cost,
                        "media", "VideoGenerationService.generate");
                return new VideoGenerationResult(videos, candidate.name(), cost);
            } catch (ImageTaskException e) {
                String reason = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
                if (e.afterSubmission()) {
                    // 任务已在供应商侧创建，换模型重新生成会重复计费（需求 D4 禁自动重试）
                    logger.error("Video task failed after submission; not retrying other candidates", Map.of(
                            "model", candidate.name(), "state", e.state().name(), "error", reason));
                    throw new IllegalStateException(
                            "视频任务已提交但未完成，为避免重复计费不再切换模型重试：" + reason, e);
                }
                logger.warn("Async video task failed, trying next candidate", Map.of(
                        "model", candidate.name(), "state", e.state().name(), "error", reason));
                failures.add(candidate.name() + ": " + reason);
            } catch (java.util.concurrent.CancellationException e) {
                throw new IllegalStateException("视频生成已被用户取消", e);
            } catch (Exception e) {
                String reason = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
                logger.warn("Video generation failed, trying next candidate", Map.of(
                        "model", candidate.name(), "error", reason));
                failures.add(candidate.name() + ": " + reason);
            }
        }
        throw new IllegalStateException("所有视频模型都调用失败：" + String.join("；", failures));
    }

    /**
     * 已配置视频模型清单（供 generate_video 工具让 AI 看到可点名的模型）。
     *
     * <p>口径与 {@link #selectCandidates} 一致：video 类型、视频协议非 NONE、
     * provider 有 apiBase；不按本次操作能力过滤，清单展示每个模型的全部能力。
     * 排序本地优先（无需 apiKey），其余保持配置顺序；之后追加已保存的 VIDEO 集成。</p>
     */
    public List<VideoModelInfo> listVideoModels() {
        List<Candidate> candidates = new ArrayList<>();
        for (Map.Entry<String, ModelsConfig.ModelDefinition> entry : models.getDefinitions().entrySet()) {
            ModelsConfig.ModelDefinition definition = entry.getValue();
            if (!definition.isVideoCapable()) continue;
            if (definition.getSafeVideoProtocol() == VideoGenerationProtocol.NONE) continue;
            ProvidersConfig.ProviderConfig provider = providers.getByName(definition.getProvider());
            if (provider == null || provider.getApiBase() == null
                    || provider.getApiBase().isBlank()) continue;
            candidates.add(new Candidate(entry.getKey(), definition, provider));
        }
        candidates.sort(Comparator.comparingInt((Candidate c) -> c.provider().getApiKey() == null
                || c.provider().getApiKey().isBlank() ? 0 : 1));
        List<VideoModelInfo> infos = new ArrayList<>(candidates.size());
        for (Candidate candidate : candidates) {
            ModelsConfig.ModelDefinition definition = candidate.definition();
            List<String> capabilities = definition.getVideoCapabilities() == null
                    ? List.of() : List.copyOf(definition.getVideoCapabilities());
            infos.add(new VideoModelInfo(
                    candidate.name(),
                    definition.getModel(),
                    definition.getProvider(),
                    capabilities,
                    definition.getSafeVideoProtocol().wireValue(),
                    definition.showsVideoCost() ? definition.getCostPerSecond() : null,
                    true,
                    candidate.provider().isValid() || candidate.provider().isValidForLocal()));
        }
        MediaGenerationBridge bridge = mediaGenerationBridge;
        if (bridge != null) {
            infos.addAll(bridge.listVideoModels());
        }
        return infos;
    }

    /** 已配置视频模型的可读快照（{@code name} 为可点名名称）。 */
    public record VideoModelInfo(String name, String model, String provider,
                                 List<String> capabilities, String protocol,
                                 Double costPerSecond, boolean async, boolean authorized) {}

    /** 执行计划：返回执行模型信息，不发起任何上游请求。 */
    public record VideoExecutionPlan(String modelName, String violation) {}

    public VideoExecutionPlan resolvePlan(VideoGenerationRequest request) {
        if (request == null || request.getPrompt() == null || request.getPrompt().isBlank()) return null;
        String requestedIntegration = namedIntegration(request.getModelName());
        if (bridgeFor(requestedIntegration) != null) {
            return new VideoExecutionPlan(requestedIntegration, null);
        }
        List<Candidate> candidates = selectCandidates(request, request.capability());
        if (candidates.isEmpty()) return null;
        Candidate first = candidates.get(0);
        return new VideoExecutionPlan(first.name(), first.definition().videoExecutionViolation().orElse(null));
    }

    /**
     * 预估本次视频生成成本（不发起上游请求），用于确认弹窗与成本阈值自动放行（需求 D4）。
     *
     * <p>成本 = {@code cost_per_second × duration}；时长未显式指定时按默认 5 秒估算。</p>
     */
    public Double estimateCost(VideoGenerationRequest request) {
        if (request == null || request.getPrompt() == null || request.getPrompt().isBlank()) {
            return null;
        }
        // 声明式集成没有价格声明：未知成本 → null，让工具层走人工确认。
        if (bridgeFor(namedIntegration(request.getModelName())) != null) {
            return null;
        }
        VideoExecutionPlan plan = resolvePlan(request);
        if (plan == null || plan.modelName() == null) return null;
        ModelsConfig.ModelDefinition definition = models.getDefinitions().get(plan.modelName());
        if (definition == null || !definition.showsVideoCost()) return null;
        int seconds = effectiveSeconds(request, definition);
        return seconds > 0 ? round4(definition.getCostPerSecond() * seconds) : null;
    }

    private static int effectiveSeconds(VideoGenerationRequest request, ModelsConfig.ModelDefinition definition) {
        if (definition.getMediaAdapter() != null) {
            var input = com.zl.ai.gladosclaw.providers.media.MediaAdapterInputs.validate(definition.getMediaAdapter().selected(),
                    com.zl.ai.gladosclaw.providers.media.MediaAdapterInputs.video(request));
            return input.hasNonNull("duration") ? Math.max(0, input.path("duration").asInt()) : 0;
        }
        Integer duration = request.getDuration();
        if (duration == null || duration < 1) return DEFAULT_DURATION_SECONDS;
        return duration;
    }

    private static String capabilityLabel(String capability) {
        return switch (capability) {
            case "i2v" -> "图生视频（i2v）";
            case "r2v" -> "参考生视频（r2v）";
            case "video_edit" -> "视频编辑（video_edit）";
            default -> "文生视频（t2v）";
        };
    }

    /** 按场景能力过滤并排序候选模型：指定模型优先（不回退），否则本地优先。 */
    private List<Candidate> selectCandidates(VideoGenerationRequest request, String capability) {
        List<Candidate> candidates = new ArrayList<>();
        for (Map.Entry<String, ModelsConfig.ModelDefinition> entry : models.getDefinitions().entrySet()) {
            ModelsConfig.ModelDefinition definition = entry.getValue();
            if (!definition.isVideoCapable()) continue;
            if (!definition.hasVideoCapability(capability)) continue;
            if (definition.getSafeVideoProtocol() == VideoGenerationProtocol.NONE) continue;
            ProvidersConfig.ProviderConfig provider = providers.getByName(definition.getProvider());
            if (provider == null || provider.getApiBase() == null || provider.getApiBase().isBlank()) continue;
            candidates.add(new Candidate(entry.getKey(), definition, provider));
        }

        String requested = request.getModelName();
        if (requested != null && !requested.isBlank()) {
            return candidates.stream()
                    .filter(c -> c.name().equals(requested))
                    .limit(1)
                    .toList();
        }

        List<Candidate> sorted = new ArrayList<>(candidates);
        sorted.sort(Comparator.comparingInt((Candidate c) -> c.provider().getApiKey() == null
                || c.provider().getApiKey().isBlank() ? 0 : 1));
        return sorted;
    }

    private static double round4(double value) {
        return Math.round(value * 10000.0) / 10000.0;
    }

    private static String namedIntegration(String modelName) {
        return modelName == null || modelName.isBlank() ? null : modelName.trim();
    }

    /** 只有显式点名且确实是已保存 VIDEO 集成时才返回桥接。 */
    private MediaGenerationBridge bridgeFor(String namedModel) {
        MediaGenerationBridge bridge = mediaGenerationBridge;
        if (bridge == null || namedModel == null) {
            return null;
        }
        return bridge.supportsVideoModel(namedModel) ? bridge : null;
    }

    private record Candidate(String name, ModelsConfig.ModelDefinition definition,
                             ProvidersConfig.ProviderConfig provider) {}
}
