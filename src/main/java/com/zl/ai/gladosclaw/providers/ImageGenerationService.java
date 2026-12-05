package com.zl.ai.gladosclaw.providers;

import com.zl.ai.gladosclaw.config.ModelsConfig;
import com.zl.ai.gladosclaw.config.ProvidersConfig;
import com.zl.ai.gladosclaw.logger.GladosClawLogger;
import com.zl.ai.gladosclaw.runtime.CancellationToken;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;

/**
 * 统一生图服务：T2I / I2I 判定、模型选择（本地优先，云端回退）、成本计算。
 *
 * <p>模型选择策略（§6.3）：</p>
 * <ul>
 *   <li>默认自动选型：从 {@code image_capabilities} 覆盖本次场景（t2i / i2i）的
 *       图像模型中选，本地提供商（只需 apiBase、无需 apiKey）优先；</li>
 *   <li>高级用户指定：{@code request.modelName} 命中已登记图像模型时直接使用，
 *       失败不回退（用户点名了就如实报错，不悄悄换模型）；</li>
 *   <li>自动选型下逐个候选尝试，前一个失败（网络/协议错）时回退下一个。</li>
 * </ul>
 */
public class ImageGenerationService {

    private static final GladosClawLogger logger = GladosClawLogger.getLogger("agent.image");

    private final ModelsConfig models;
    private final ProvidersConfig providers;

    /** 可注入的协议执行器，测试时替换为桩实现。 */
    interface ProtocolExecutor {
        ImageGenerationResult generate(ImageGenerationRequest request,
                                       ModelsConfig.ModelDefinition definition,
                                       ProvidersConfig.ProviderConfig provider) throws Exception;
    }

    /**
     * 可注入的异步任务执行器（声明式通用任务引擎，imagetask 包）。
     * 仅在模型 {@code image_execution.mode=async} 时调用。
     */
    interface TaskExecutor {
        ImageGenerationResult execute(com.zl.ai.gladosclaw.providers.imagetask.ImageTaskSpec spec,
                                      com.fasterxml.jackson.databind.node.ObjectNode baseSubmitBody,
                                      ImageGenerationRequest request,
                                      com.zl.ai.gladosclaw.runtime.CancellationToken token,
                                      ImagePhaseListener phaseListener)
                throws Exception;
    }

    private final ProtocolExecutor executor;
    private final TaskExecutor taskExecutor;

    /**
     * 已保存的声明式 IMAGE 集成桥接（WT-01）。只接受<b>显式点名</b>的模型；
     * 未点名时完全不参与自动选型，避免未经确认产生费用。
     */
    private volatile MediaGenerationBridge mediaGenerationBridge;
    private com.zl.ai.gladosclaw.providers.media.MediaAdapterRuntime mediaAdapters = new com.zl.ai.gladosclaw.providers.media.MediaAdapterRuntime();
    public void setMediaAdapterRuntime(com.zl.ai.gladosclaw.providers.media.MediaAdapterRuntime runtime) { this.mediaAdapters = runtime; }
    private volatile com.zl.ai.gladosclaw.tools.TokenUsageStore usageStore;

    public ImageGenerationResult recover(com.zl.ai.gladosclaw.providers.media.MediaTaskSnapshot snapshot,
                                         CancellationToken token, ImagePhaseListener listener) {
        var provider = providers.getByName(snapshot.getProvider());
        if (provider == null || !java.util.Objects.equals(provider.getApiBase(), snapshot.getApiBase()))
            throw new IllegalArgumentException("原任务供应商连接已更换，无法查询旧任务");
        try { return mediaAdapters.recoverImage(snapshot, provider, token, listener); }
        catch (Exception error) { throw new IllegalStateException("原任务结果恢复失败", error); }
    }

    public void setTokenUsageStore(com.zl.ai.gladosclaw.tools.TokenUsageStore store) { this.usageStore = store; }

    public void setMediaGenerationBridge(MediaGenerationBridge bridge) {
        this.mediaGenerationBridge = bridge;
    }

    public ImageGenerationService(ModelsConfig models, ProvidersConfig providers) {
        this(models, providers, ImageRequestBuilder::generate,
                new com.zl.ai.gladosclaw.providers.imagetask.ImageTaskEngine()::execute);
    }

    ImageGenerationService(ModelsConfig models, ProvidersConfig providers, ProtocolExecutor executor) {
        this(models, providers, executor,
                new com.zl.ai.gladosclaw.providers.imagetask.ImageTaskEngine()::execute);
    }

    ImageGenerationService(ModelsConfig models, ProvidersConfig providers, ProtocolExecutor executor,
                           TaskExecutor taskExecutor) {
        this.models = models;
        this.providers = providers;
        this.executor = executor;
        this.taskExecutor = taskExecutor;
    }

    /**
     * 执行一次生图。
     *
     * @throws IllegalArgumentException 请求不合法或没有任何可用生图模型
     * @throws IllegalStateException 全部候选模型都失败（消息汇总各模型错误）
     */
    public ImageGenerationResult generate(ImageGenerationRequest request) {
        return generate(request, null);
    }

    /**
     * 执行一次生图，可携带协作取消令牌（异步轮询与下载会响应取消）。
     *
     * @param token 可为 null（不响应取消，如独立 Web 接口）
     */
    public ImageGenerationResult generate(ImageGenerationRequest request,
                                          com.zl.ai.gladosclaw.runtime.CancellationToken token) {
        return generate(request, token, null);
    }

    /**
     * 执行一次生图，并把异步任务的结构化阶段与进度回报给调用方（需求 §6.3/§7.2）。
     *
     * @param phaseListener 阶段回调；null 表示不需要。lambda 形态
     *                      {@code (phase, label) -> ...} 仍然可用
     */
    public ImageGenerationResult generate(ImageGenerationRequest request,
                                          com.zl.ai.gladosclaw.runtime.CancellationToken token,
                                          ImagePhaseListener phaseListener) {
        if (request == null || request.getPrompt() == null || request.getPrompt().isBlank()) {
            throw new IllegalArgumentException("生图描述（prompt）不能为空");
        }
        // WT-01：点名声明式集成时直连，不回退到其他模型。
        String requestedIntegration = namedIntegration(request.getModelName());
        MediaGenerationBridge bridge = bridgeFor(requestedIntegration);
        if (bridge != null) {
            if (request.getMaskImage() != null) {
                throw new IllegalArgumentException("声明式生图集成「" + requestedIntegration
                        + "」不支持 mask 编辑");
            }
            try {
                ImageGenerationResult result = bridge.generateImage(requestedIntegration, request);
                List<ImageGenerationResult.ImageOutput> images =
                        result == null ? List.of() : result.getImages();
                if (images.isEmpty()) {
                    throw new IllegalStateException("生图集成「" + requestedIntegration
                            + "」未返回可用的图片结果");
                }
                if (usageStore != null) usageStore.recordMedia("image", "integration", requestedIntegration, null,
                        "media", "ImageGenerationService.generate");
                return new ImageGenerationResult(images, requestedIntegration, null);
            } catch (Exception e) {
                String reason = e.getMessage() == null
                        ? e.getClass().getSimpleName() : e.getMessage();
                logger.warn("Image integration generation failed; not falling back", Map.of(
                        "model", requestedIntegration,
                        "error", reason));
                throw new IllegalStateException("生图集成「" + requestedIntegration
                        + "」调用失败：" + reason, e);
            }
        }
        String capability = request.isImageToImage() ? "i2i" : "t2i";
        List<Candidate> candidates = selectCandidates(request, capability);
        if (candidates.isEmpty()) {
            throw new IllegalArgumentException("未找到支持" + (request.isImageToImage() ? "图生图（i2i）" : "文生图（t2i）")
                    + "的图像模型：请在「模型管理」中添加类型为图像、能力包含" + capability
                    + "且配置了生图协议（image_protocol）的模型");
        }
        if (request.getMaskImage() != null) {
            candidates = candidates.stream().filter(candidate -> supportsMask(candidate.definition())).toList();
            if (candidates.isEmpty()) throw new IllegalArgumentException("没有兼容的图像模型支持遮罩编辑");
            if (request.getReferenceImages().size() != 1) {
                candidates = candidates.stream().filter(candidate -> candidate.definition().usesCustomMediaAdapter()).toList();
                if (candidates.isEmpty()) throw new IllegalArgumentException("当前 mask 编辑只支持恰好一张参考图");
            }
        }
        candidates = validateAgainstSchemas(request, candidates);

        List<String> failures = new ArrayList<>();
        for (Candidate candidate : candidates) {
            // 需求 §8.1：执行前固化模型/Provider/异步配置快照，轮询途中不受热更新影响
            String violation = candidate.definition().imageExecutionViolation().orElse(null);
            if (violation != null) {
                failures.add(candidate.name() + ": " + violation);
                continue;
            }
            try {
                var executionRequest = com.zl.ai.gladosclaw.providers.media.BuiltinMediaOptions.image(request, candidate.definition());
                ImageGenerationResult raw;
                if (candidate.definition().usesCustomMediaAdapter()) {
                    raw = mediaAdapters.image(executionRequest, candidate.definition(), candidate.provider(), token, phaseListener);
                } else if (candidate.definition().isAsyncExecution()) {
                    boolean dashscopeMm = candidate.definition().getSafeImageProtocol()
                            == com.zl.ai.gladosclaw.config.ImageGenerationProtocol.DASHSCOPE_MM;
                    boolean openAiImages = candidate.definition().getSafeImageProtocol()
                            == com.zl.ai.gladosclaw.config.ImageGenerationProtocol.OPENAI_IMAGES;
                    boolean googleContent = candidate.definition().getSafeImageProtocol()
                            == com.zl.ai.gladosclaw.config.ImageGenerationProtocol.GOOGLE_GENERATE_CONTENT;
                    if (executionRequest.isImageToImage() && !dashscopeMm && !openAiImages && !googleContent) {
                        // openai_images 的图生图在异步模式下改用 JSON 提交体（参考图转 data URL），
                        // google_generate_content 本就只有一个端点、参考图走 inline_data；
                        // 其余协议仍未支持异步图生图
                        throw new com.zl.ai.gladosclaw.providers.imagetask.ImageTaskException(
                                com.zl.ai.gladosclaw.providers.imagetask.ImageTaskState.SUBMIT_FAILED,
                                com.zl.ai.gladosclaw.providers.imagetask.ImageTaskException.Phase.SUBMIT,
                                "异步执行模式暂不支持该协议的图生图；请改用同步模式或仅使用文生图");
                    }
                    if (executionRequest.getMaskImage() != null) {
                        throw new com.zl.ai.gladosclaw.providers.imagetask.ImageTaskException(
                                com.zl.ai.gladosclaw.providers.imagetask.ImageTaskState.SUBMIT_FAILED,
                                com.zl.ai.gladosclaw.providers.imagetask.ImageTaskException.Phase.SUBMIT,
                                "异步执行模式不支持 mask 编辑");
                    }
                    String correlationId = com.zl.ai.gladosclaw.providers.ProviderLogSanitizer
                            .correlationId(Map.of());
                    var spec = com.zl.ai.gladosclaw.providers.imagetask.ImageTaskSpec.of(
                            candidate.definition(), candidate.provider(), correlationId);
                    var baseBody = ImageRequestBuilder.buildAsyncSubmitBody(
                            executionRequest, candidate.definition());
                    raw = taskExecutor.execute(spec, baseBody, executionRequest, token, phaseListener);
                } else {
                    raw = executor.generate(executionRequest, candidate.definition(), candidate.provider());
                }
                List<ImageGenerationResult.ImageOutput> images = raw != null ? raw.getImages() : List.of();
                if (images.isEmpty()) {
                    failures.add(candidate.name() + ": 响应中无图片");
                    continue;
                }
                // 模型名与成本在这里统一回填（协议层只管厂商差异）
                Double cost = candidate.definition().showsCost()
                        ? round4(candidate.definition().getCostPerImage() * images.size())
                        : null;
                if (usageStore != null) usageStore.recordMedia("image", candidate.definition().getProvider(), candidate.name(), cost,
                        "media", "ImageGenerationService.generate");
                return new ImageGenerationResult(images, candidate.name(), cost);
            } catch (com.zl.ai.gladosclaw.providers.imagetask.ImageTaskException e) {
                String reason = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
                if (e.afterSubmission()) {
                    // 需求 §8.2：任务已在供应商侧创建，换模型重新生成会重复计费
                    logger.error("Image task failed after submission; not retrying other candidates", Map.of(
                            "model", candidate.name(),
                            "state", e.state().name(),
                            "error", reason));
                    throw new IllegalStateException(
                            "生图任务已提交但未完成，为避免重复计费不再切换模型重试：" + reason, e);
                }
                logger.warn("Async image task failed, trying next candidate", Map.of(
                        "model", candidate.name(),
                        "state", e.state().name(),
                        "error", reason));
                failures.add(candidate.name() + ": " + reason);
            } catch (java.util.concurrent.CancellationException e) {
                // 用户取消不得当作"候选失败"继续换模型
                throw new IllegalStateException("生图已被用户取消", e);
            } catch (Exception e) {
                String reason = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
                logger.warn("Image generation failed, trying next candidate", Map.of(
                        "model", candidate.name(),
                        "error", reason));
                failures.add(candidate.name() + ": " + reason);
            }
        }
        throw new IllegalStateException("所有生图模型都调用失败：" + String.join("；", failures));
    }

    /**
     * 需求 §5 / §11.1：以模型能力与参数 Schema 为唯一事实源做校验。
     *
     * <p>两条路径都不允许静默改写请求：</p>
     * <ul>
     *   <li><b>用户点名模型</b>：参数不被该模型 Schema 接受时直接抛出字段级错误——
     *       不 clamp、不丢弃参数、不悄悄换模型；</li>
     *   <li><b>自动选型</b>：按 Schema 过滤出真正接受本次参数的候选（能力匹配），
     *       没有任何候选接受时报告字段级错误，而不是先按"本地优先"选中再把参数
     *       丢掉。</li>
     * </ul>
     */
    private List<Candidate> validateAgainstSchemas(ImageGenerationRequest request, List<Candidate> candidates) {
        boolean named = request.getModelName() != null && !request.getModelName().isBlank();
        if (named) {
            List<com.zl.ai.gladosclaw.config.imageschema.ImageRequestValidator.FieldError> errors =
                    com.zl.ai.gladosclaw.config.imageschema.ImageRequestValidator
                            .validateForModel(candidates.get(0).definition(), request);
            if (!errors.isEmpty()) {
                throw new IllegalArgumentException("生图参数不被模型「" + candidates.get(0).name()
                        + "」接受：" + com.zl.ai.gladosclaw.config.imageschema.ImageRequestValidator.describe(errors));
            }
            return candidates;
        }
        List<Candidate> accepting = new ArrayList<>();
        for (Candidate candidate : candidates) {
            if (com.zl.ai.gladosclaw.config.imageschema.ImageRequestValidator
                    .validateForModel(candidate.definition(), request).isEmpty()) {
                accepting.add(candidate);
            }
        }
        if (!accepting.isEmpty()) return accepting;
        List<com.zl.ai.gladosclaw.config.imageschema.ImageRequestValidator.FieldError> errors =
                com.zl.ai.gladosclaw.config.imageschema.ImageRequestValidator
                        .validateForModel(candidates.get(0).definition(), request);
        throw new IllegalArgumentException("生图参数不被任何可用图像模型接受："
                + com.zl.ai.gladosclaw.config.imageschema.ImageRequestValidator.describe(errors));
    }

    /**
     * 按登记名取模型定义（供直连模式把数量上限对齐模型能力 Schema）。
     *
     * @return 未登记时返回 null
     */
    public ModelsConfig.ModelDefinition definitionByName(String modelName) {
        if (modelName == null || modelName.isBlank()) return null;
        return models.getDefinitions().get(modelName.trim());
    }

    /**
     * 执行计划：任务创建接口（需求 §8.2）据此返回执行模式与模型信息，
     * 不发起任何上游请求。
     */
    public record ImageExecutionPlan(String modelName, boolean async, String violation) {}

    /**
     * 解析本次请求将使用的候选模型与执行模式（与 {@link #generate} 同一套选型规则：
     * 指定模型不回退，否则本地优先；mask 只考虑 OpenAI Images 协议）。
     * 无可用候选时返回 null（由任务链路以 INVALID_REQUEST 失败）。
     */
    public ImageExecutionPlan resolvePlan(ImageGenerationRequest request) {
        if (request == null || request.getPrompt() == null || request.getPrompt().isBlank()) return null;
        String requestedIntegration = namedIntegration(request.getModelName());
        MediaGenerationBridge bridge = bridgeFor(requestedIntegration);
        if (bridge != null) {
            return new ImageExecutionPlan(requestedIntegration,
                    bridge.isAsyncImageModel(requestedIntegration), null);
        }
        String capability = request.isImageToImage() ? "i2i" : "t2i";
        List<Candidate> candidates = selectCandidates(request, capability);
        if (candidates.isEmpty()) return null;
        if (request.getMaskImage() != null) {
            candidates = candidates.stream().filter(candidate -> supportsMask(candidate.definition())
                            && (candidate.definition().usesCustomMediaAdapter() || request.getReferenceImages().size() == 1))
                    .toList();
            if (candidates.isEmpty()) return null;
        }
        Candidate first = candidates.get(0);
        return new ImageExecutionPlan(first.name(), first.definition().isAsyncExecution(),
                first.definition().imageExecutionViolation().orElse(null));
    }

    private static boolean supportsMask(ModelsConfig.ModelDefinition definition) {
        if (definition.getMediaAdapter() != null) {
            var limit = definition.getMediaAdapter().selected().getInputs().get("mask");
            return limit != null && limit.getMax() > 0;
        }
        return definition.getSafeImageProtocol() == com.zl.ai.gladosclaw.config.ImageGenerationProtocol.OPENAI_IMAGES;
    }

    /**
     * 费用报价（需求 §8.4）：三态而不是「有/无金额」——没配单价不等于免费。
     *
     * <p>与 {@link #generate} 使用同一套选型规则（{@link #resolvePlan}），不发起
     * 任何上游请求。返回 {@link CostQuote#UNKNOWN} 的场景（模型没配单价、选型失败）
     * <b>不能</b>被当成 0：调用方必须走人工确认，费用阈值自动放行不适用。</p>
     */
    public CostQuote quoteCost(ImageGenerationRequest request) {
        if (request == null || request.getPrompt() == null || request.getPrompt().isBlank()) {
            return CostQuote.unknown("请求不完整，无法选型");
        }
        String requestedIntegration = namedIntegration(request.getModelName());
        if (bridgeFor(requestedIntegration) != null) {
            return CostQuote.unknown("生图集成「" + requestedIntegration + "」未配置单价");
        }
        ImageExecutionPlan plan = resolvePlan(request);
        if (plan == null || plan.modelName() == null) {
            return CostQuote.unknown("未找到可用的图像模型");
        }
        ModelsConfig.ModelDefinition definition = models.getDefinitions().get(plan.modelName());
        if (definition == null) {
            return CostQuote.unknown("模型未登记");
        }
        if (!definition.showsCost()) {
            return CostQuote.unknown("模型「" + definition.getModel() + "」未配置单价");
        }
        int count = Math.max(1, request.effectiveCount());
        if (definition.getMediaAdapter() != null) {
            var input = com.zl.ai.gladosclaw.providers.media.MediaAdapterInputs.validate(definition.getMediaAdapter().selected(),
                    com.zl.ai.gladosclaw.providers.media.MediaAdapterInputs.image(request));
            count = input.path("count").asInt(1);
        }
        double total = round4(definition.getCostPerImage() * count);
        return CostQuote.estimate(total, definition.getModel() + " 单价 ¥"
                + definition.getCostPerImage() + " × " + count + " 张");
    }

    /**
     * 预估本次生图的成本（不发起任何上游请求），用于确认弹窗与成本阈值自动放行（D2-b / D5）。
     *
     * <p>{@link #quoteCost} 的兼容外壳：费用未知（含未配单价）时仍返回 null，
     * 需要区分「未知」与「未配置」的调用方请直接用三态接口。</p>
     */
    public Double estimateCost(ImageGenerationRequest request) {
        CostQuote quote = quoteCost(request);
        return quote.isKnown() ? quote.amount() : null;
    }

    /**
     * 本次请求的费用是否必须由人工确认（需求 §8.4「未知成本不是 0」）。
     *
     * <p>判据是报价三态而不是金额：</p>
     * <ul>
     *   <li>有确定预估 → false：交给成本阈值裁决（阈值内自动放行是既有产品行为）；</li>
     *   <li>费用未知 + 云端提供商 → true：可能是笔真金白银的开销，不得按 0 放行；</li>
     *   <li>费用未知 + <b>本机</b>提供商（SD WebUI / ComfyUI 跑在 loopback）→ false：
     *       本机推理没有可供不确定的账单，按「无需确认」处理，但仍会在计划与展示里
     *       如实标注「费用未知」。</li>
     * </ul>
     *
     * <p>只看字面 loopback 主机名/地址，不做 DNS 解析——本方法会在静态干跑等
     * 零外网路径上被调用。</p>
     */
    public boolean requiresCostConfirmation(ImageGenerationRequest request) {
        if (quoteCost(request).isKnown()) return false;
        // 声明式集成没有价格声明：费用未知必须人工确认，即使同名模型恰好配置了本地 provider。
        if (bridgeFor(request == null ? null : namedIntegration(request.getModelName())) != null) {
            return true;
        }
        ImageExecutionPlan plan = resolvePlan(request);
        if (plan == null || plan.modelName() == null) return true;
        ModelsConfig.ModelDefinition definition = models.getDefinitions().get(plan.modelName());
        if (definition == null) return true;
        ProvidersConfig.ProviderConfig provider = providers.getByName(definition.getProvider());
        return provider == null || !isLoopback(provider.getApiBase());
    }

    /** 字面判定 loopback（localhost / 127.0.0.0-8 / ::1），不触发 DNS。 */
    public static boolean isLoopback(String apiBase) {
        if (apiBase == null || apiBase.isBlank()) return false;
        String host;
        try {
            host = java.net.URI.create(apiBase.trim()).getHost();
        } catch (RuntimeException malformed) {
            return false;
        }
        if (host == null) return false;
        host = host.toLowerCase(java.util.Locale.ROOT);
        if (host.equals("localhost") || host.endsWith(".localhost")) return true;
        if (host.equals("[::1]") || host.equals("::1") || host.equals("0:0:0:0:0:0:0:1")) return true;
        if (host.startsWith("127.")) return true;
        return false;
    }

    /**
     * 已配置的生图模型清单（供 generate_image 工具让 AI 看到可点名的模型）。
     *
     * <p>口径与 {@link #selectCandidates} 一致：图像模型（image/multimodal）、配置了生图协议
     * （非 NONE）、且其 provider 有 apiBase。区别是<strong>不</strong>按本次操作（t2i/i2i）
     * 过滤——清单要展示每个模型的全部能力，由调用方按操作自行挑选。排序同样本地优先
     * （无需 apiKey），其余保持配置顺序，保证确定性与选型一致。</p>
     *
     * <p>停用（disabled）模型不出现在清单里：这份清单是给 AI 点名用的，列出停用模型
     * 只会让模型调用必然失败。草稿（draft）保留——它的用途正是点名试跑。</p>
     */
    public List<ImageModelInfo> listImageModels() {
        List<Candidate> candidates = new ArrayList<>();
        for (Map.Entry<String, ModelsConfig.ModelDefinition> entry : models.getDefinitions().entrySet()) {
            ModelsConfig.ModelDefinition definition = entry.getValue();
            if (!definition.isImageCapable()) continue;
            if (definition.isDisabled()) continue;
            if (definition.getSafeImageProtocol() == com.zl.ai.gladosclaw.config.ImageGenerationProtocol.NONE) continue;
            ProvidersConfig.ProviderConfig provider = providers.getByName(definition.getProvider());
            if (provider == null || provider.getApiBase() == null || provider.getApiBase().isBlank()) continue;
            candidates.add(new Candidate(entry.getKey(), definition, provider));
        }
        candidates.sort(Comparator.comparingInt((Candidate c) -> c.provider().getApiKey() == null
                || c.provider().getApiKey().isBlank() ? 0 : 1));
        List<ImageModelInfo> infos = new ArrayList<>(candidates.size());
        for (Candidate candidate : candidates) {
            ModelsConfig.ModelDefinition definition = candidate.definition();
            List<String> capabilities = definition.getImageCapabilities() == null
                    ? List.of() : List.copyOf(definition.getImageCapabilities());
            infos.add(new ImageModelInfo(
                    candidate.name(),
                    definition.getModel(),
                    definition.getProvider(),
                    capabilities,
                    definition.getSafeImageProtocol().wireValue(),
                    definition.showsCost() ? definition.getCostPerImage() : null,
                    definition.isAsyncExecution(),
                    candidate.provider().isValid() || candidate.provider().isValidForLocal()));
        }
        MediaGenerationBridge bridge = mediaGenerationBridge;
        if (bridge != null) {
            infos.addAll(bridge.listImageModels());
        }
        return infos;
    }

    /**
     * 已配置生图模型的可读快照：能力清单供 AI / UI 展示；{@code authorized=false}
     * 仅表示缺少 apiKey（本地服务无 apiKey 也可用）。
     */
    public record ImageModelInfo(String name, String model, String provider,
                                 List<String> capabilities, String protocol,
                                 Double costPerImage, boolean async, boolean authorized) {}

    /**
     * 按场景能力过滤并排序候选模型：指定模型优先（不回退），否则本地优先。
     */
    private List<Candidate> selectCandidates(ImageGenerationRequest request, String capability) {
        String requested = request.getModelName();
        boolean named = requested != null && !requested.isBlank();
        List<Candidate> candidates = new ArrayList<>();
        for (Map.Entry<String, ModelsConfig.ModelDefinition> entry : models.getDefinitions().entrySet()) {
            ModelsConfig.ModelDefinition definition = entry.getValue();
            if (!definition.isImageCapable()) continue;
            // 停用（disabled）模型任何路径都不选用；草稿（draft）只允许点名试跑，不参与自动选型。
            if (definition.isDisabled()) continue;
            if (!named && !definition.isAutoSelectable()) continue;
            if (!definition.hasImageCapability(capability)) continue;
            if (definition.getSafeImageProtocol() == com.zl.ai.gladosclaw.config.ImageGenerationProtocol.NONE) continue;
            ProvidersConfig.ProviderConfig provider = providers.getByName(definition.getProvider());
            if (provider == null || provider.getApiBase() == null || provider.getApiBase().isBlank()) continue;
            candidates.add(new Candidate(entry.getKey(), definition, provider));
        }

        if (named) {
            return candidates.stream()
                    .filter(c -> c.name().equals(requested))
                    .limit(1)
                    .toList();
        }

        // 本地（无需 apiKey）优先，其余保持配置顺序；稳定的确定性排序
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

    /** 只有显式点名且确实是已保存 IMAGE 集成时才返回桥接。 */
    private MediaGenerationBridge bridgeFor(String namedModel) {
        MediaGenerationBridge bridge = mediaGenerationBridge;
        if (bridge == null || namedModel == null) {
            return null;
        }
        return bridge.supportsImageModel(namedModel) ? bridge : null;
    }

    private record Candidate(String name, ModelsConfig.ModelDefinition definition,
                             ProvidersConfig.ProviderConfig provider) {}
}
