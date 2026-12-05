package com.zl.ai.gladosclaw.providers.imagetask;

import com.zl.ai.gladosclaw.config.ImageGenerationProtocol;
import com.zl.ai.gladosclaw.config.ModelsConfig;
import com.zl.ai.gladosclaw.config.ProvidersConfig;
import com.zl.ai.gladosclaw.net.ProxySupport;
import com.zl.ai.gladosclaw.config.imageschema.ImageRequestValidator;
import com.zl.ai.gladosclaw.logger.GladosClawLogger;
import com.zl.ai.gladosclaw.providers.CostQuote;
import com.zl.ai.gladosclaw.providers.ImageGenerationRequest;
import com.zl.ai.gladosclaw.providers.ImageGenerationResult;
import com.zl.ai.gladosclaw.providers.ImageGenerationService;
import com.zl.ai.gladosclaw.providers.adapter.AdapterSupport;
import com.zl.ai.gladosclaw.providers.adapter.ImageProtocolAdapter;
import com.zl.ai.gladosclaw.providers.adapter.ImageProtocolAdapters;
import com.zl.ai.gladosclaw.providers.adapter.PreparedImageRequest;

import java.io.IOException;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 分级自检（通用生图架构 §6）：三档成本递增的配置验证，档位由用户显式选择。
 *
 * <ol>
 *   <li><b>static（静态干跑）</b>：只跑 Schema 校验 + {@code adapter.prepare()}，
 *       返回脱敏后的「将要发送什么」。<b>零外网</b>——参考图只接受内联字节，
 *       URL 形态在干跑中被拒绝（下载参考图就是一次网络请求）；</li>
 *   <li><b>connectivity（连通性探测）</b>：只发适配器声明的只读探测请求
 *       （本地 SD/ComfyUI 免鉴权；云端是 {@code GET /models}，会带鉴权头，
 *       因此必须先取得用户确认）；协议没有安全探测路径时如实说明改为最小真实生成；</li>
 *   <li><b>minimal（最小真实生成）</b>：两段式——先返回供应商/模型/参数/费用/目标主机
 *       与一次性确认令牌，凭令牌再次调用才真正生成一张（图片只校验不落盘）。</li>
 * </ol>
 *
 * <p>三道硬闸门：① 任何档位都不会因为「自检」而自动轮换模型；② 费用未知不会被
 * 当成 0；③ 没有有效令牌绝不执行最小真实生成。</p>
 */
public final class SelfCheckService {

    private static final GladosClawLogger logger = GladosClawLogger.getLogger("agent.image.selfcheck");

    /** 自检档位。 */
    public enum Mode {
        STATIC("static"), CONNECTIVITY("connectivity"), MINIMAL("minimal");
        private final String wire;
        Mode(String wire) { this.wire = wire; }
        public String wire() { return wire; }
        public static Mode fromWire(String value) {
            for (Mode mode : values()) {
                if (mode.wire.equalsIgnoreCase(value)) return mode;
            }
            return null;
        }
    }

    /** 结果分类：前端据此决定展示成「通过 / 需要确认 / 未通过」。 */
    public static final String OK = "OK";
    public static final String SCHEMA_INVALID = "SCHEMA_INVALID";
    public static final String UNREACHABLE = "UNREACHABLE";
    public static final String AUTH_FAILED = "AUTH_FAILED";
    public static final String INCONCLUSIVE = "INCONCLUSIVE";
    public static final String GENERATION_FAILED = "GENERATION_FAILED";
    public static final String GENERATION_UNKNOWN = "GENERATION_UNKNOWN";
    public static final String CONFIRM_REQUIRED = "CONFIRM_REQUIRED";
    public static final String TOKEN_INVALID = "TOKEN_INVALID";
    public static final String NOT_SUPPORTED = "NOT_SUPPORTED";

    /** 一次自检的结果。{@code networkSent} 如实标注本次是否真的发出了网络请求。 */
    public record CheckResult(boolean ok, Mode mode, String category, String message,
                              boolean networkSent, boolean confirmationRequired,
                              Map<String, Object> details) {

        static CheckResult of(Mode mode, String category, String message, boolean networkSent,
                              boolean confirmationRequired, Map<String, Object> details) {
            return new CheckResult(OK.equals(category), mode, category, message,
                    networkSent, confirmationRequired, details == null ? Map.of() : details);
        }

        public Map<String, Object> toMap() {
            Map<String, Object> map = new LinkedHashMap<>();
            map.put("ok", ok);
            map.put("mode", mode.wire());
            map.put("category", category);
            map.put("message", message == null ? "" : message);
            map.put("networkSent", networkSent);
            map.put("confirmationRequired", confirmationRequired);
            map.put("details", details);
            return map;
        }
    }

    /** 最小真实生成的预备信息（第二段调用凭 {@code confirmToken} 才真正执行）。 */
    public record MinimalPreview(String modelName, String configName, String provider, String providerHost,
                                 String operation, int count, CostQuote cost,
                                 String parameters, String confirmToken, long expiresInSeconds) {

        public Map<String, Object> toMap() {
            Map<String, Object> map = new LinkedHashMap<>();
            // model = 供应商侧真实模型 id（用户看的"要花谁的钱"），
            // configName = 本地配置里的模型名（第二段回传令牌时用的寻址键）——两者都要给，
            // 否则用户会对着 gpt-image-1 找不到自己配的是哪一条。
            map.put("model", modelName);
            map.put("configName", configName);
            map.put("provider", provider);
            map.put("providerHost", providerHost);
            map.put("operation", operation);
            map.put("count", count);
            Map<String, Object> quote = new LinkedHashMap<>();
            quote.put("kind", cost.kind().name());
            quote.put("amount", cost.amount());
            quote.put("currency", cost.currency());
            quote.put("display", cost.display());
            map.put("cost", quote);
            // 未知费用必须显式告警，绝不能被前端当成 0 展示
            map.put("costUnknown", !cost.isKnown());
            map.put("parameters", parameters);
            map.put("confirmToken", confirmToken);
            map.put("expiresInSeconds", expiresInSeconds);
            return map;
        }
    }

    private static final long TOKEN_TTL_SECONDS = 600;
    private static final SecureRandom RANDOM = new SecureRandom();

    private final ModelsConfig models;
    private final ProvidersConfig providers;
    private final ImageGenerationService imageService;
    private final HttpClient httpClient;
    private final Map<String, PendingMinimal> pending = new ConcurrentHashMap<>();

    private record PendingMinimal(String modelName, String parameters, Instant expiresAt) {}

    public SelfCheckService(ModelsConfig models, ProvidersConfig providers,
                            ImageGenerationService imageService) {
        this(models, providers, imageService, ProxySupport.apply(HttpClient.newBuilder())
                .connectTimeout(Duration.ofSeconds(10)).build());
    }

    SelfCheckService(ModelsConfig models, ProvidersConfig providers,
                     ImageGenerationService imageService, HttpClient httpClient) {
        this.models = models;
        this.providers = providers;
        this.imageService = imageService;
        this.httpClient = httpClient;
    }

    // ==================== 第一档：静态干跑（零外网） ====================

    /**
     * 静态干跑：Schema 校验 + 编译请求体，<b>不发送</b>。
     *
     * @param params 参数子集（prompt/size/n/count/seed 等），缺省用最小可跑参数
     */
    public CheckResult staticDryRun(String modelName, Map<String, Object> params) {
        ModelsConfig.ModelDefinition definition = requireImageModel(modelName);
        ProvidersConfig.ProviderConfig provider = requireProvider(definition);
        ImageProtocolAdapter adapter = adapterOf(definition);

        ImageGenerationRequest request = buildRequest(definition, params);
        Map<String, Object> details = new LinkedHashMap<>();
        // 1) 统一校验：失败如实报出，不做任何静默改写
        List<ImageRequestValidator.FieldError> errors =
                ImageRequestValidator.validateForModel(definition, request);
        details.put("parameters", ImageRequestValidator.canonicalParamsOf(request));
        details.put("errors", errors.stream().map(ImageRequestValidator.FieldError::describe).toList());

        // 2) 参考图：URL 形态需要下载 → 与「零外网」冲突，直接拒绝而不是偷偷发请求
        if (request.getReferenceImages() != null) {
            for (ImageGenerationRequest.ImageInput image : request.getReferenceImages()) {
                if (image != null && !image.hasBase64()) {
                    return CheckResult.of(Mode.STATIC, NOT_SUPPORTED,
                            "静态干跑不接受 URL 形态的参考图（下载参考图就是一次网络请求）："
                                    + "请改用本地上传的图片，或直接做连通性探测 / 最小真实生成",
                            false, false, details);
                }
            }
        }

        // 3) 编译（零外网）
        PreparedImageRequest prepared;
        try {
            prepared = adapter.prepare(request, definition, provider);
        } catch (IOException e) {
            return CheckResult.of(Mode.STATIC, SCHEMA_INVALID,
                    "请求编译失败：" + describe(e), false, false, details);
        }
        details.put("endpoint", AdapterSupport.safeEndpoint(prepared.url()));
        details.put("method", prepared.method());
        details.put("contentType", prepared.contentType() == null ? "" : prepared.contentType());
        details.put("bodyBytes", prepared.body().length);
        details.put("preview", prepared.redactedPreview());
        details.put("schemaVersion", definition.effectiveImageSchema() == null
                ? null : definition.effectiveImageSchema().getSchemaVersion());

        if (!errors.isEmpty()) {
            return CheckResult.of(Mode.STATIC, SCHEMA_INVALID,
                    "参数校验未通过：" + ImageRequestValidator.describe(errors),
                    false, false, details);
        }
        return CheckResult.of(Mode.STATIC, OK,
                "静态干跑通过：已编译出将发送的请求（未发出任何网络请求）", false, false, details);
    }

    // ==================== 第二档：连通性探测 ====================

    /**
     * 连通性探测。
     *
     * @param confirmed 云端协议必须显式确认——探测会带上鉴权头，部分厂商按请求计费
     */
    public CheckResult connectivityProbe(String modelName, boolean confirmed) {
        ModelsConfig.ModelDefinition definition = requireImageModel(modelName);
        ProvidersConfig.ProviderConfig provider = requireProvider(definition);
        ImageProtocolAdapter adapter = adapterOf(definition);
        PreparedImageRequest probe = adapter.probeRequest(definition, provider);
        Map<String, Object> details = new LinkedHashMap<>();

        if (probe == null) {
            return CheckResult.of(Mode.CONNECTIVITY, NOT_SUPPORTED,
                    "协议「" + definition.getSafeImageProtocol().wireValue()
                            + "」没有只读的免费探测路径：请改用最小真实生成（会真实出图一次并计费）",
                    false, false, details);
        }

        boolean local = ImageGenerationService.isLoopback(provider.getApiBase());
        if (!local && !confirmed) {
            details.put("endpoint", AdapterSupport.safeEndpoint(probe.url()));
            // networkSent=false 是事实：这一段没有任何请求出网。"将要出网"由 confirmationRequired
            // 与 message 的将来时表达——把这个标志也置真，会让界面和审计都以为已经花过钱。
            return CheckResult.of(Mode.CONNECTIVITY, CONFIRM_REQUIRED,
                    "探测将向 " + AdapterSupport.safeEndpoint(probe.url())
                            + " 发送一次带鉴权的读取请求（不会生成图片，但部分厂商按请求计费）",
                    false, true, details);
        }

        details.put("endpoint", AdapterSupport.safeEndpoint(probe.url()));
        long startedAt = System.currentTimeMillis();
        try {
            HttpRequest.Builder builder = HttpRequest.newBuilder(java.net.URI.create(probe.url()))
                    .timeout(Duration.ofSeconds(20)).GET();
            probe.headers().forEach(builder::header);
            HttpResponse<String> response = httpClient.send(builder.build(),
                    HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            details.put("httpStatus", response.statusCode());
            details.put("elapsedMs", System.currentTimeMillis() - startedAt);
            if (response.statusCode() >= 200 && response.statusCode() < 300) {
                return CheckResult.of(Mode.CONNECTIVITY, OK,
                        "连通性正常：服务可达且凭证被接受（未生成任何图片）", true, false, details);
            }
            if (response.statusCode() == 401 || response.statusCode() == 403) {
                return CheckResult.of(Mode.CONNECTIVITY, AUTH_FAILED,
                        "服务可达但凭证被拒绝（HTTP " + response.statusCode() + "）：请检查 API Key", true, false, details);
            }
            if (response.statusCode() == 404) {
                return CheckResult.of(Mode.CONNECTIVITY, INCONCLUSIVE,
                        "服务可达但探测端点不存在（HTTP 404）：该厂商可能不提供此读取端点，"
                                + "连通性无法判定，请改用最小真实生成", true, false, details);
            }
            return CheckResult.of(Mode.CONNECTIVITY, UNREACHABLE,
                    "探测失败：HTTP " + response.statusCode(), true, false, details);
        } catch (IOException e) {
            details.put("elapsedMs", System.currentTimeMillis() - startedAt);
            return CheckResult.of(Mode.CONNECTIVITY, UNREACHABLE,
                    "无法连接 " + AdapterSupport.safeEndpoint(probe.url()) + "：" + describe(e),
                    true, false, details);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return CheckResult.of(Mode.CONNECTIVITY, UNREACHABLE, "探测被中断", true, false, details);
        }
    }

    // ==================== 第三档：最小真实生成（两段式） ====================

    /**
     * 最小真实生成第一步：只返回「将要花什么钱、往哪里发」，<b>不执行</b>。
     *
     * <p>费用未知时 {@code cost.amount} 为 null 且 {@code costUnknown=true}——
     * 调用方必须显式提示用户，不得按 0 展示。</p>
     */
    public MinimalPreview previewMinimal(String modelName, Map<String, Object> params) {
        ModelsConfig.ModelDefinition definition = requireImageModel(modelName);
        ProvidersConfig.ProviderConfig provider = requireProvider(definition);
        ImageGenerationRequest request = buildRequest(definition, params);
        // 一次只生成一张：这里是「配置是否可用」的检查，不是产出入口
        request.setCount(1);
        String operation = request.isImageToImage() ? "I2I" : "T2I";
        CostQuote quote = imageService.quoteCost(request);
        String token = newToken();
        String parameterSummary = request.getPrompt() + " / n=1"
                + (request.getSize() == null || request.getSize().isBlank() ? "" : " / size=" + request.getSize());
        pending.put(token, new PendingMinimal(modelName, parameterSummary,
                Instant.now().plusSeconds(TOKEN_TTL_SECONDS)));
        return new MinimalPreview(definition.getModel(), modelName, definition.getProvider(),
                AdapterSupport.safeEndpoint(provider.getApiBase()), operation, 1, quote,
                parameterSummary, token, TOKEN_TTL_SECONDS);
    }

    /**
     * 最小真实生成第二步：凭令牌真正生成一张（图片只校验、不落盘、不登记归属）。
     *
     * @throws IllegalArgumentException 令牌无效/过期/与模型不匹配
     */
    public CheckResult minimalRealGen(String modelName, String confirmToken) {
        ModelsConfig.ModelDefinition definition = requireImageModel(modelName);
        PendingMinimal authorized = consumeToken(confirmToken, modelName);

        ImageGenerationRequest request = new ImageGenerationRequest("connectivity test");
        request.setModelName(modelName);
        request.setCount(1);
        String violation = definition.imageExecutionViolation().orElse(null);
        if (violation != null) {
            return CheckResult.of(Mode.MINIMAL, SCHEMA_INVALID, violation, false, false, Map.of());
        }
        List<ImageRequestValidator.FieldError> errors =
                ImageRequestValidator.validateForModel(definition, request);
        if (!errors.isEmpty()) {
            return CheckResult.of(Mode.MINIMAL, SCHEMA_INVALID,
                    "参数校验未通过：" + ImageRequestValidator.describe(errors), false, false,
                    Map.of("errors", errors.stream()
                            .map(ImageRequestValidator.FieldError::describe).toList()));
        }

        long startedAt = System.currentTimeMillis();
        try {
            // 点名模型 → 不参与候选轮换：自检失败就如实失败，绝不换一个模型"测过"
            ImageGenerationResult result = imageService.generate(request);
            long elapsed = System.currentTimeMillis() - startedAt;
            Map<String, Object> details = new LinkedHashMap<>();
            details.put("elapsedMs", elapsed);
            details.put("authorizedParameters", authorized.parameters());
            if (result == null || result.getImages() == null || result.getImages().isEmpty()) {
                return CheckResult.of(Mode.MINIMAL, GENERATION_FAILED,
                        "调用成功但未返回图片", true, false, details);
            }
            details.put("images", result.getImages().size());
            details.put("modelUsed", result.getModelUsed());
            details.put("cost", result.getEstimatedCost());
            details.put("persisted", false);
            logger.info("Image self-check minimal generation succeeded", Map.of(
                    "model", modelName, "elapsed_ms", elapsed,
                    "images", result.getImages().size()));
            return CheckResult.of(Mode.MINIMAL, OK,
                    "最小真实生成成功：取回并校验 " + result.getImages().size()
                            + " 张图片（测试图片不落盘）", true, false, details);
        } catch (RuntimeException e) {
            long elapsed = System.currentTimeMillis() - startedAt;
            Map<String, Object> details = new LinkedHashMap<>();
            details.put("elapsedMs", elapsed);
            // generate() 会把「提交后结果不可判定」包成 IllegalStateException（避免换模型重试），
            // 这里沿因果链找回原始阶段信息，如实区分「失败」与「未知」。
            ImageTaskException taskError = findTaskError(e);
            if (taskError != null) {
                details.put("state", taskError.state().name());
                if (taskError.afterSubmission()) {
                    return CheckResult.of(Mode.MINIMAL, GENERATION_UNKNOWN,
                            "任务已提交但结果无法确认（可能已出图并产生费用）：" + describe(e),
                            true, false, details);
                }
            }
            return CheckResult.of(Mode.MINIMAL, GENERATION_FAILED, describe(e), true, false, details);
        }
    }

    // ==================== 内部 ====================

    private PendingMinimal consumeToken(String token, String modelName) {
        if (token == null || token.isBlank()) {
            throw new IllegalArgumentException("缺少确认令牌：最小真实生成必须先取得费用与目标确认");
        }
        PendingMinimal authorized = pending.remove(token);
        if (authorized == null) {
            throw new IllegalArgumentException("确认令牌无效或已被使用，请重新发起最小真实生成确认");
        }
        if (authorized.expiresAt().isBefore(Instant.now())) {
            throw new IllegalArgumentException("确认令牌已过期，请重新发起最小真实生成确认");
        }
        if (modelName != null && !modelName.equals(authorized.modelName())) {
            throw new IllegalArgumentException("确认令牌与模型不匹配：" + authorized.modelName());
        }
        return authorized;
    }

    private ModelsConfig.ModelDefinition requireImageModel(String modelName) {
        if (modelName == null || modelName.isBlank()) {
            throw new IllegalArgumentException("缺少模型名");
        }
        ModelsConfig.ModelDefinition definition = models.getDefinitions().get(modelName);
        if (definition == null) {
            throw new IllegalArgumentException("模型不存在：" + modelName);
        }
        if (!definition.isImageCapable()) {
            throw new IllegalArgumentException("该模型不是图像模型，无法生图自检");
        }
        return definition;
    }

    private ProvidersConfig.ProviderConfig requireProvider(ModelsConfig.ModelDefinition definition) {
        ProvidersConfig.ProviderConfig provider = providers.getByName(definition.getProvider());
        if (provider == null || provider.getApiBase() == null || provider.getApiBase().isBlank()) {
            throw new IllegalArgumentException("模型所属提供商缺少 api_base，无法自检");
        }
        return provider;
    }

    private static ImageProtocolAdapter adapterOf(ModelsConfig.ModelDefinition definition) {
        ImageGenerationProtocol protocol = definition.getSafeImageProtocol();
        if (protocol == ImageGenerationProtocol.NONE) {
            throw new IllegalArgumentException("该模型未配置生图协议（image_protocol），无法自检");
        }
        return ImageProtocolAdapters.forProtocol(protocol);
    }

    /** 从参数子集构造一个可编译的最小请求（缺省只给一句占位提示词）。 */
    private static ImageGenerationRequest buildRequest(ModelsConfig.ModelDefinition definition,
                                                       Map<String, Object> params) {
        Map<String, Object> values = params == null ? Map.of() : params;
        Object prompt = values.get("prompt");
        String text = prompt == null || String.valueOf(prompt).isBlank()
                ? "connectivity test" : String.valueOf(prompt);
        ImageGenerationRequest request = new ImageGenerationRequest(text);
        request.setModelName(definition.getModel());
        Object count = values.containsKey("n") ? values.get("n") : values.get("count");
        if (count instanceof Number number) request.setCount(number.intValue());
        Object size = values.get("size");
        if (size != null && !String.valueOf(size).isBlank()) request.setSize(String.valueOf(size));
        Object negative = values.get("negativePrompt");
        if (negative != null && !String.valueOf(negative).isBlank()) {
            request.setNegativePrompt(String.valueOf(negative));
        }
        Object seed = values.get("seed");
        if (seed instanceof Number number) request.setSeed(number.longValue());
        Object watermark = values.get("watermark");
        if (watermark instanceof Boolean flag) request.setWatermark(flag);
        Object promptExtend = values.get("promptExtend");
        if (promptExtend instanceof Boolean flag) request.setPromptExtend(flag);
        Object enableThinking = values.get("enableThinking");
        if (enableThinking instanceof Boolean flag) request.setEnableThinking(flag);
        // 参考图只接受内联字节（URL 形态需要下载 → 违反零外网）
        List<ImageGenerationRequest.ImageInput> references = decodeReferences(values.get("referenceImages"));
        if (!references.isEmpty()) request.setReferenceImages(references);
        return request;
    }

    private static List<ImageGenerationRequest.ImageInput> decodeReferences(Object raw) {
        List<ImageGenerationRequest.ImageInput> references = new ArrayList<>();
        if (!(raw instanceof List<?> list)) return references;
        for (Object item : list) {
            if (!(item instanceof Map<?, ?> map)) continue;
            Object base64 = map.get("base64");
            if (base64 != null && !String.valueOf(base64).isBlank()) {
                Object mime = map.get("mimeType");
                references.add(ImageGenerationRequest.ImageInput.fromBase64(
                        mime == null ? "image/png" : String.valueOf(mime), String.valueOf(base64)));
                continue;
            }
            Object url = map.get("url");
            if (url != null && !String.valueOf(url).isBlank()) {
                // URL 形态必须原样带进请求：静态干跑会显式拒绝它（下载参考图就是一次网络请求）。
                // 在这里 continue 掉就等于静默少发了一张参考图——"零外网"不该以"悄悄改需求"为代价。
                references.add(ImageGenerationRequest.ImageInput.fromUrl(String.valueOf(url)));
            }
        }
        return references;
    }

    private static String newToken() {
        byte[] bytes = new byte[24];
        RANDOM.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    /** 沿因果链找出生图任务异常（generate() 会把它包进 IllegalStateException）。 */
    private static ImageTaskException findTaskError(Throwable error) {
        for (Throwable current = error; current != null; current = current.getCause()) {
            if (current instanceof ImageTaskException taskError) return taskError;
            if (current.getCause() == current) break;
        }
        return null;
    }

    private static String describe(Throwable error) {
        if (error == null) return "未知错误";
        String message = error.getMessage();
        return message == null || message.isBlank() ? error.getClass().getSimpleName() : message;
    }
}
