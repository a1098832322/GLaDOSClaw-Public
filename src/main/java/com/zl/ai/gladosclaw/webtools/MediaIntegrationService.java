package com.zl.ai.gladosclaw.webtools;

import com.zl.ai.gladosclaw.providers.ImageGenerationRequest;
import com.zl.ai.gladosclaw.providers.ImageGenerationResult;
import com.zl.ai.gladosclaw.providers.ImageGenerationService;
import com.zl.ai.gladosclaw.providers.MediaGenerationBridge;
import com.zl.ai.gladosclaw.providers.VideoGenerationRequest;
import com.zl.ai.gladosclaw.providers.VideoGenerationResult;
import com.zl.ai.gladosclaw.providers.VideoGenerationService;
import com.zl.ai.gladosclaw.providers.adapter.AdapterSupport;
import com.zl.ai.gladosclaw.tools.GeneratedImageStore;
import com.zl.ai.gladosclaw.tools.GeneratedVideoStore;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 把已保存的 IMAGE / VIDEO 声明式集成接到生成运行时（需求 §13 P5 / 验收 WT-01）。
 *
 * <p>核心约定：</p>
 * <ul>
 *   <li>模型名就是描述符 {@code id}（{@link IntegrationStore} 的 SAFE_ID 已保证唯一、安全），
 *       只有<b>显式点名</b>时才会执行；不参与默认自动选型，避免未经点名产生费用；</li>
 *   <li>请求参数按 {@link IntegrationDescriptor.ArgumentSpec} 的名称归一化后映射，
 *       只传递描述符声明过的参数；类型按声明做 integer/number/boolean 类型化；</li>
 *   <li>执行复用 {@link DeclarativeHttpEngine#executeAndMap}：同步直出与异步轮询
 *       都由引擎编排，缓存关闭、AI 生成来源透传审计；</li>
 *   <li>结果从映射 Map 的所有值里递归提取 URL/data URL/base64；下载只允许 http/https、
 *       禁止 userinfo，并对厂商返回的第三方地址做内网策略评估；</li>
 *   <li>成本未知（描述符没有价格声明），{@code estimatedCost} 一律为 null，
 *       由上层工具走人工确认，绝不把未知当 0。</li>
 * </ul>
 */
public class MediaIntegrationService implements MediaGenerationBridge {

    private static final String DECLARATIVE_PROTOCOL = "declarative";

    /** 结果下载允许的最大重定向次数；每一跳都会重新做地址安全校验。 */
    private static final int MAX_DOWNLOAD_REDIRECTS = 5;

    /**
     * 结果下载专用客户端：禁止自动跟随重定向，避免厂商公开地址 302 到内网/元数据地址
     * 绕过逐跳校验。不要修改 {@link AdapterSupport#CLIENT} 的全局重定向行为。
     */
    private static final OkHttpClient DOWNLOAD_CLIENT = AdapterSupport.CLIENT.newBuilder()
            .followRedirects(false)
            .followSslRedirects(false)
            .build();

    /** 1x1 PNG（固定字节，仅用于 /test 的样例参数）。 */
    public static final String SAMPLE_1X1_PNG_BASE64 =
            "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mNk+A8AAQUBAScY42YAAAAASUVORK5CYII=";
    public static final String SAMPLE_1X1_PNG_DATA_URL =
            "data:image/png;base64," + SAMPLE_1X1_PNG_BASE64;

    private static final Pattern DATA_URL =
            Pattern.compile("^data:([^;,]+)?(;base64)?,(.*)$", Pattern.DOTALL);
    private static final Pattern BASE64_TEXT =
            Pattern.compile("^[A-Za-z0-9+/=\\s]+$");

    private final WebToolHolder holder;

    public MediaIntegrationService(WebToolHolder holder) {
        this.holder = holder;
    }

    // ------------------------------------------------------------------
    // 模型清单与能力
    // ------------------------------------------------------------------

    @Override
    public List<ImageGenerationService.ImageModelInfo> listImageModels() {
        List<ImageGenerationService.ImageModelInfo> models = new ArrayList<>();
        for (IntegrationDescriptor descriptor : descriptors(IntegrationCategory.IMAGE)) {
            models.add(new ImageGenerationService.ImageModelInfo(
                    descriptor.getId(),
                    displayName(descriptor),
                    displayName(descriptor),
                    imageCapabilities(descriptor),
                    DECLARATIVE_PROTOCOL,
                    null,
                    descriptor.getPoll() != null,
                    true));
        }
        return models;
    }

    @Override
    public List<VideoGenerationService.VideoModelInfo> listVideoModels() {
        List<VideoGenerationService.VideoModelInfo> models = new ArrayList<>();
        for (IntegrationDescriptor descriptor : descriptors(IntegrationCategory.VIDEO)) {
            models.add(new VideoGenerationService.VideoModelInfo(
                    descriptor.getId(),
                    displayName(descriptor),
                    displayName(descriptor),
                    videoCapabilities(descriptor),
                    DECLARATIVE_PROTOCOL,
                    null,
                    descriptor.getPoll() != null,
                    true));
        }
        return models;
    }

    @Override
    public boolean supportsImageModel(String modelName) {
        return findDescriptor(IntegrationCategory.IMAGE, modelName) != null;
    }

    @Override
    public boolean supportsVideoModel(String modelName) {
        return findDescriptor(IntegrationCategory.VIDEO, modelName) != null;
    }

    @Override
    public boolean isAsyncImageModel(String modelName) {
        IntegrationDescriptor descriptor = findDescriptor(IntegrationCategory.IMAGE, modelName);
        return descriptor != null && descriptor.getPoll() != null;
    }

    @Override
    public boolean isAsyncVideoModel(String modelName) {
        IntegrationDescriptor descriptor = findDescriptor(IntegrationCategory.VIDEO, modelName);
        return descriptor != null && descriptor.getPoll() != null;
    }

    /**
     * 能力推断（不假装支持）：IMAGE 至少 t2i，声明了参考图参数才加 i2i；
     * VIDEO 至少 t2v，再按首尾帧/参考媒体/源视频参数加 i2v / r2v / video_edit。
     */
    private static List<String> imageCapabilities(IntegrationDescriptor descriptor) {
        LinkedHashSet<String> capabilities = new LinkedHashSet<>();
        capabilities.add("t2i");
        for (IntegrationDescriptor.ArgumentSpec spec : arguments(descriptor)) {
            if (isImageReferenceArgument(normalize(spec.getName()))) {
                capabilities.add("i2i");
                break;
            }
        }
        return List.copyOf(capabilities);
    }

    private static List<String> videoCapabilities(IntegrationDescriptor descriptor) {
        LinkedHashSet<String> capabilities = new LinkedHashSet<>();
        capabilities.add("t2v");
        for (IntegrationDescriptor.ArgumentSpec spec : arguments(descriptor)) {
            String key = normalize(spec.getName());
            if (key.contains("firstframe") || key.contains("lastframe")
                    || isImageReferenceArgument(key)) {
                capabilities.add("i2v");
            }
            if (key.contains("referenceimage") || key.contains("refimage")
                    || key.contains("referencevideo") || key.contains("refvideo")
                    || key.contains("referenceaudio") || key.contains("refaudio")) {
                capabilities.add("r2v");
            }
            if (key.contains("video")) {
                capabilities.add("video_edit");
            }
        }
        return List.copyOf(capabilities);
    }

    // ------------------------------------------------------------------
    // 执行
    // ------------------------------------------------------------------

    @Override
    public ImageGenerationResult generateImage(String modelName, ImageGenerationRequest request)
            throws Exception {
        IntegrationDescriptor descriptor = requireDescriptor(IntegrationCategory.IMAGE, modelName);
        if (request == null || request.getPrompt() == null || request.getPrompt().isBlank()) {
            throw new IllegalArgumentException("生图描述（prompt）不能为空");
        }
        if (request.getMaskImage() != null) {
            throw new IllegalArgumentException("声明式生图集成「" + descriptor.getId()
                    + "」不支持 mask 编辑");
        }
        DeclarativeHttpEngine engine = requireEngine();
        Map<String, Object> args = imageArguments(descriptor, request);
        validateRequired(descriptor, args);

        Map<String, Object> mapped = engine.executeAndMap(engineDescriptor(descriptor), args,
                holder.secretsFor(descriptor), executionOptions(descriptor));
        List<ImageGenerationResult.ImageOutput> images =
                extractImages(mapped, descriptor);
        if (images.isEmpty()) {
            throw new WebToolException("生图集成「" + displayName(descriptor)
                    + "」未返回可用的图片结果（请检查 response.fields 映射）");
        }
        return new ImageGenerationResult(images, descriptor.getId(), null);
    }

    @Override
    public VideoGenerationResult generateVideo(String modelName, VideoGenerationRequest request)
            throws Exception {
        IntegrationDescriptor descriptor = requireDescriptor(IntegrationCategory.VIDEO, modelName);
        if (request == null || request.getPrompt() == null || request.getPrompt().isBlank()) {
            throw new IllegalArgumentException("视频描述（prompt）不能为空");
        }
        DeclarativeHttpEngine engine = requireEngine();
        Map<String, Object> args = videoArguments(descriptor, request);
        validateRequired(descriptor, args);

        Map<String, Object> mapped = engine.executeAndMap(engineDescriptor(descriptor), args,
                holder.secretsFor(descriptor), executionOptions(descriptor));
        List<VideoGenerationResult.VideoOutput> videos =
                extractVideos(mapped, descriptor);
        if (videos.isEmpty()) {
            throw new WebToolException("视频集成「" + displayName(descriptor)
                    + "」未返回可用的视频结果（请检查 poll.resultFields 或 response.fields 映射）");
        }
        return new VideoGenerationResult(videos, descriptor.getId(), null);
    }

    /**
     * {@code /api/web-tools/test} 接缝：用调用方给定的参数执行一次并返回字段映射结果。
     *
     * <p>不做图片/视频内容提取与下载，避免测试连接时产生额外下载流量；只校验必填参数
     * 并复用统一引擎（缓存关闭、内网确认、AI 来源透传等选项由调用方传入）。</p>
     */
    public Map<String, Object> testIntegration(IntegrationDescriptor descriptor,
                                               Map<String, Object> args,
                                               Map<String, String> secrets,
                                               Map<String, Object> options)
            throws WebToolException {
        if (descriptor == null) {
            throw new WebToolException("描述符不能为空");
        }
        if (descriptor.getCategory() != IntegrationCategory.IMAGE
                && descriptor.getCategory() != IntegrationCategory.VIDEO) {
            throw new WebToolException("仅支持测试 IMAGE / VIDEO 集成");
        }
        Map<String, Object> effectiveArgs = args == null
                ? new LinkedHashMap<>() : args;
        validateRequired(descriptor, effectiveArgs);
        return requireEngine().executeAndMap(engineDescriptor(descriptor), effectiveArgs,
                secrets == null ? Map.of() : secrets,
                options == null ? Map.of() : options);
    }

    private Map<String, Object> executionOptions(IntegrationDescriptor descriptor) {
        Map<String, Object> options = new LinkedHashMap<>();
        options.put("cache", false);
        boolean aiGenerated = descriptor.getProvenance() != null
                && descriptor.getProvenance().getSource()
                == IntegrationDescriptor.Provenance.Source.AI_ANALYZED;
        options.put("aiGenerated", aiGenerated);
        // 不传 privateConfirmation：内网地址必须由用户显式确认，未确认时引擎抛出可读异常。
        return options;
    }

    private DeclarativeHttpEngine requireEngine() throws WebToolException {
        DeclarativeHttpEngine engine = holder == null ? null : holder.engine();
        if (engine == null) {
            throw new WebToolException("声明式执行引擎未初始化，无法执行生图/视频集成");
        }
        return engine;
    }

    /**
     * 必填校验由本轮映射负责：引擎在轮询准备时用空参数重新解析主请求参数，
     * 若仍保留 required 标记，任何必填参数都会让 poll 请求误报“缺少必填参数”。
     * 这里先按映射结果校验，再在异步执行副本上放开 required（语义不变）。
     */
    private static void validateRequired(IntegrationDescriptor descriptor,
                                         Map<String, Object> args) throws WebToolException {
        for (IntegrationDescriptor.ArgumentSpec spec : arguments(descriptor)) {
            if (spec.isRequired() && spec.getDefaultValue() == null
                    && !args.containsKey(spec.getName())) {
                throw new WebToolException("缺少必填参数：" + spec.getName());
            }
        }
    }

    /** 异步描述符的引擎副本：除 required 外原样共享其余配置。 */
    private static IntegrationDescriptor engineDescriptor(IntegrationDescriptor descriptor) {
        if (descriptor.getPoll() == null) {
            return descriptor;
        }
        IntegrationDescriptor copy = new IntegrationDescriptor();
        copy.setId(descriptor.getId());
        copy.setDisplayName(descriptor.getDisplayName());
        copy.setCategory(descriptor.getCategory());
        copy.setVersion(descriptor.getVersion());
        copy.setRequest(descriptor.getRequest());
        copy.setResponse(descriptor.getResponse());
        copy.setPoll(descriptor.getPoll());
        copy.setCapabilities(descriptor.getCapabilities());
        copy.setAuth(descriptor.getAuth());
        copy.setSecrets(descriptor.getSecrets());
        copy.setRateLimit(descriptor.getRateLimit());
        copy.setRetry(descriptor.getRetry());
        copy.setCache(descriptor.getCache());
        copy.setProvenance(descriptor.getProvenance());
        List<IntegrationDescriptor.ArgumentSpec> relaxed = new ArrayList<>();
        for (IntegrationDescriptor.ArgumentSpec spec : arguments(descriptor)) {
            IntegrationDescriptor.ArgumentSpec copySpec =
                    new IntegrationDescriptor.ArgumentSpec();
            copySpec.setName(spec.getName());
            copySpec.setType(spec.getType());
            copySpec.setRequired(false);
            copySpec.setDescription(spec.getDescription());
            copySpec.setDefaultValue(spec.getDefaultValue());
            copySpec.setMinimum(spec.getMinimum());
            copySpec.setMaximum(spec.getMaximum());
            copySpec.setEnumValues(spec.getEnumValues());
            copySpec.setExpose(spec.getExpose());
            relaxed.add(copySpec);
        }
        copy.setArguments(relaxed);
        return copy;
    }

    // ------------------------------------------------------------------
    // 参数映射
    // ------------------------------------------------------------------

    private static Map<String, Object> imageArguments(IntegrationDescriptor descriptor,
                                                      ImageGenerationRequest request) {
        Map<String, Object> args = new LinkedHashMap<>();
        int[] size = request.parseSize();
        Object reference = referenceImageValue(request);
        for (IntegrationDescriptor.ArgumentSpec spec : arguments(descriptor)) {
            String key = normalize(spec.getName());
            Object value;
            if (isOneOf(key, "prompt", "prompttext", "text")) {
                value = request.getPrompt();
            } else if (isOneOf(key, "negativeprompt")) {
                value = request.getNegativePrompt();
            } else if (isOneOf(key, "n", "count", "numimages", "numberofimages", "imagecount")) {
                value = request.effectiveCount();
            } else if ("size".equals(key)) {
                value = request.getSize();
            } else if ("width".equals(key)) {
                value = size == null ? null : size[0];
            } else if ("height".equals(key)) {
                value = size == null ? null : size[1];
            } else if ("seed".equals(key)) {
                value = request.getSeed();
            } else if ("watermark".equals(key)) {
                value = request.getWatermark();
            } else if (isOneOf(key, "promptextend", "promptextendmode")) {
                value = "promptextendmode".equals(key)
                        ? request.getPromptExtendMode() : request.getPromptExtend();
            } else if ("enablethinking".equals(key)) {
                value = request.getEnableThinking();
            } else if (isImageReferenceArgument(key)) {
                value = reference;
            } else {
                value = null;
            }
            if (value != null) {
                args.put(spec.getName(), typed(spec, value));
            }
        }
        return args;
    }

    private static Map<String, Object> videoArguments(IntegrationDescriptor descriptor,
                                                      VideoGenerationRequest request) {
        Map<String, Object> args = new LinkedHashMap<>();
        for (IntegrationDescriptor.ArgumentSpec spec : arguments(descriptor)) {
            String key = normalize(spec.getName());
            Object value;
            if (isOneOf(key, "prompt", "prompttext", "text")) {
                value = request.getPrompt();
            } else if ("resolution".equals(key)) {
                value = request.getResolution();
            } else if ("ratio".equals(key) || "aspectratio".equals(key)) {
                value = request.getRatio();
            } else if ("duration".equals(key) || "durationseconds".equals(key)) {
                value = request.getDuration();
            } else if ("seed".equals(key)) {
                value = request.getSeed();
            } else if ("watermark".equals(key)) {
                value = request.getWatermark();
            } else if ("audio".equals(key)) {
                value = request.getAudio();
            } else if ("promptextend".equals(key)) {
                value = request.getPromptExtend();
            } else {
                VideoGenerationRequest.VideoMedia media = mediaFor(key, request);
                value = media == null ? null : mediaValue(media);
            }
            if (value != null) {
                args.put(spec.getName(), typed(spec, value));
            }
        }
        return args;
    }

    /** 参考图优先 URL，其次 data URL。 */
    private static Object referenceImageValue(ImageGenerationRequest request) {
        if (request.getReferenceImages() == null) {
            return null;
        }
        for (ImageGenerationRequest.ImageInput image : request.getReferenceImages()) {
            if (image == null) {
                continue;
            }
            if (image.hasUrl()) {
                return image.getUrl();
            }
            if (image.hasBase64()) {
                return image.toDataUrl();
            }
        }
        return null;
    }

    /**
     * 按参数名推断语义媒体类型：先看显式语义前缀（first_frame/last_frame/reference_*），
     * 再看通用 image/video/audio/file/link，保证 first_frame_image_url 这类名字也能命中。
     */
    private static VideoGenerationRequest.VideoMedia mediaFor(String key,
                                                              VideoGenerationRequest request) {
        VideoGenerationRequest.MediaKind kind = null;
        if (key.contains("firstframe")) {
            kind = VideoGenerationRequest.MediaKind.FIRST_FRAME;
        } else if (key.contains("lastframe")) {
            kind = VideoGenerationRequest.MediaKind.LAST_FRAME;
        } else if (key.contains("referencevideo") || key.contains("refvideo")) {
            kind = VideoGenerationRequest.MediaKind.REFERENCE_VIDEO;
        } else if (key.contains("sourcevideo") || key.contains("inputvideo")) {
            kind = VideoGenerationRequest.MediaKind.VIDEO;
        } else if (key.contains("referenceaudio") || key.contains("refaudio")
                || key.contains("audio")) {
            kind = VideoGenerationRequest.MediaKind.REFERENCE_AUDIO;
        } else if (key.contains("referenceimage") || key.contains("refimage")) {
            kind = VideoGenerationRequest.MediaKind.REFERENCE_IMAGE;
        } else if (key.contains("video")) {
            kind = request.hasMedia(VideoGenerationRequest.MediaKind.VIDEO)
                    ? VideoGenerationRequest.MediaKind.VIDEO
                    : VideoGenerationRequest.MediaKind.REFERENCE_VIDEO;
        } else if (key.contains("image") || key.equals("img")) {
            if (request.hasMedia(VideoGenerationRequest.MediaKind.FIRST_FRAME)) {
                kind = VideoGenerationRequest.MediaKind.FIRST_FRAME;
            } else if (request.hasMedia(VideoGenerationRequest.MediaKind.LAST_FRAME)) {
                kind = VideoGenerationRequest.MediaKind.LAST_FRAME;
            } else {
                kind = VideoGenerationRequest.MediaKind.REFERENCE_IMAGE;
            }
        } else if (key.contains("file")) {
            kind = VideoGenerationRequest.MediaKind.FILE;
        } else if (key.contains("link") || "url".equals(key)) {
            kind = VideoGenerationRequest.MediaKind.LINK;
        }
        if (kind == null) {
            return null;
        }
        for (VideoGenerationRequest.VideoMedia media : request.mediaList()) {
            if (media.getKind() == kind) {
                return media;
            }
        }
        return null;
    }

    private static Object mediaValue(VideoGenerationRequest.VideoMedia media) {
        if (media.hasUrl()) {
            return media.getUrl();
        }
        if (media.hasBase64()) {
            return media.toDataUrl();
        }
        if (media.hasText()) {
            return media.getText();
        }
        return null;
    }

    /** 按描述符声明的类型做类型化；数值上下限仍由 DeclarativeHttpEngine 校验。 */
    private static Object typed(IntegrationDescriptor.ArgumentSpec spec, Object value) {
        String type = spec.getType() == null ? "string" : spec.getType();
        try {
            return switch (type) {
                case "integer" -> value instanceof Number number
                        ? number.longValue() : Long.parseLong(String.valueOf(value).trim());
                case "number" -> value instanceof Number number
                        ? number.doubleValue() : Double.parseDouble(String.valueOf(value).trim());
                case "boolean" -> value instanceof Boolean bool
                        ? bool : Boolean.parseBoolean(String.valueOf(value).trim());
                default -> String.valueOf(value);
            };
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("参数 " + spec.getName() + " 的类型应为 " + type);
        }
    }

    // ------------------------------------------------------------------
    // 结果提取
    // ------------------------------------------------------------------

    private List<ImageGenerationResult.ImageOutput> extractImages(
            Map<String, Object> mapped, IntegrationDescriptor descriptor) throws Exception {
        List<ImageGenerationResult.ImageOutput> outputs = new ArrayList<>();
        if (mapped == null) {
            return outputs;
        }
        Set<String> seen = new HashSet<>();
        walk(mapped, null, (key, value) -> {
            ImageGenerationResult.ImageOutput output = imageOutput(key, value, descriptor);
            if (output != null && output.getBase64Data() != null
                    && seen.add(output.getBase64Data())) {
                outputs.add(output);
            }
        });
        return outputs;
    }

    private ImageGenerationResult.ImageOutput imageOutput(String key, String value,
                                                          IntegrationDescriptor descriptor)
            throws Exception {
        String trimmed = value.trim();
        if (trimmed.isEmpty()) {
            return null;
        }
        if (trimmed.regionMatches(true, 0, "data:", 0, 5)) {
            return decodeImageDataUrl(trimmed);
        }
        if (isHttpUrl(trimmed)) {
            assertDownloadAllowed(trimmed, descriptor);
            return downloadImage(trimmed, descriptor);
        }
        // 裸 base64 可能挂在任意键名下（image / output / result…）：
        // 只有解码后通过图片格式校验才接受，避免把普通长字符串误当图片；
        // base64 语义键则严格报错，便于定位厂商返回格式问题。
        if (looksLikeBase64(trimmed)) {
            if (isBase64Key(key)) {
                return decodeImageBase64(trimmed, null);
            }
            try {
                return decodeImageBase64(trimmed, null);
            } catch (IOException ignored) {
                return null;
            }
        }
        return null;
    }

    private ImageGenerationResult.ImageOutput downloadImage(String url,
                                                            IntegrationDescriptor descriptor)
            throws IOException {
        try {
            Downloaded downloaded = downloadBytes(url, descriptor,
                    AdapterSupport.MAX_IMAGE_BYTES, "图片");
            String mime = downloaded.contentType() == null
                    ? null : cleanMime(downloaded.contentType());
            if (mime != null && mime.startsWith("image/")) {
                mime = normalizeImageMime(mime);
            } else {
                mime = detectImageMime(downloaded.bytes());
            }
            if (mime == null
                    || !GeneratedImageStore.matchesFormat(downloaded.bytes(), mime)) {
                throw new IOException("集成返回的内容不是受支持的图片格式（疑似非图片响应）："
                        + AdapterSupport.safeEndpoint(url));
            }
            return new ImageGenerationResult.ImageOutput(mime,
                    Base64.getEncoder().encodeToString(downloaded.bytes()));
        } catch (IOException e) {
            throw new IOException("下载生图结果失败：" + AdapterSupport.safeEndpoint(url), e);
        }
    }

    private static ImageGenerationResult.ImageOutput decodeImageDataUrl(String dataUrl)
            throws IOException {
        Matcher matcher = DATA_URL.matcher(dataUrl);
        if (!matcher.matches() || matcher.group(2) == null) {
            throw new IOException("集成返回的 data URL 不是 base64 图片");
        }
        String mime = normalizeImageMime(matcher.group(1));
        return decodeImageBase64(matcher.group(3), mime);
    }

    private static ImageGenerationResult.ImageOutput decodeImageBase64(String base64, String mime)
            throws IOException {
        byte[] bytes;
        try {
            bytes = Base64.getMimeDecoder().decode(base64.trim());
        } catch (IllegalArgumentException e) {
            throw new IOException("集成返回的图片 base64 无法解码", e);
        }
        if (bytes.length > AdapterSupport.MAX_IMAGE_BYTES) {
            throw new IOException("图片超过单张上限 "
                    + (AdapterSupport.MAX_IMAGE_BYTES / 1024 / 1024) + "MB");
        }
        String resolvedMime = mime == null ? detectImageMime(bytes) : normalizeImageMime(mime);
        if (resolvedMime == null || !GeneratedImageStore.matchesFormat(bytes, resolvedMime)) {
            throw new IOException("集成返回的内容不是受支持的图片格式（疑似非图片响应）");
        }
        return new ImageGenerationResult.ImageOutput(resolvedMime,
                Base64.getEncoder().encodeToString(bytes));
    }

    private List<VideoGenerationResult.VideoOutput> extractVideos(
            Map<String, Object> mapped, IntegrationDescriptor descriptor) throws Exception {
        List<VideoGenerationResult.VideoOutput> outputs = new ArrayList<>();
        if (mapped == null) {
            return outputs;
        }
        Set<String> seen = new HashSet<>();
        walk(mapped, null, (key, value) -> {
            if (isObviousImageKey(key)) {
                return;
            }
            VideoGenerationResult.VideoOutput output = videoOutput(key, value, descriptor);
            if (output != null && output.getBase64Data() != null
                    && seen.add(output.getBase64Data())) {
                outputs.add(output);
            }
        });
        return outputs;
    }

    private VideoGenerationResult.VideoOutput videoOutput(String key, String value,
                                                          IntegrationDescriptor descriptor)
            throws Exception {
        String trimmed = value.trim();
        if (trimmed.isEmpty()) {
            return null;
        }
        if (trimmed.regionMatches(true, 0, "data:", 0, 5)) {
            return decodeVideoDataUrl(trimmed);
        }
        if (isHttpUrl(trimmed)) {
            assertDownloadAllowed(trimmed, descriptor);
            return downloadVideo(trimmed, descriptor);
        }
        if (looksLikeBase64(trimmed)) {
            if (isBase64Key(key)) {
                return decodeVideoBase64(trimmed, null);
            }
            try {
                return decodeVideoBase64(trimmed, null);
            } catch (IOException ignored) {
                return null;
            }
        }
        return null;
    }

    private static VideoGenerationResult.VideoOutput decodeVideoDataUrl(String dataUrl)
            throws IOException {
        Matcher matcher = DATA_URL.matcher(dataUrl);
        if (!matcher.matches() || matcher.group(2) == null) {
            throw new IOException("集成返回的 data URL 不是 base64 视频");
        }
        String mime = matcher.group(1);
        return decodeVideoBase64(matcher.group(3),
                mime == null || mime.isBlank() ? "video/mp4" : mime);
    }

    private static VideoGenerationResult.VideoOutput decodeVideoBase64(String base64, String mime)
            throws IOException {
        byte[] bytes;
        try {
            bytes = Base64.getMimeDecoder().decode(base64.trim());
        } catch (IllegalArgumentException e) {
            throw new IOException("集成返回的视频 base64 无法解码", e);
        }
        if (bytes.length > GeneratedVideoStore.MAX_BYTES) {
            throw new IOException("视频超过单段上限 "
                    + (GeneratedVideoStore.MAX_BYTES / 1024 / 1024) + "MB");
        }
        String resolvedMime = mime == null || mime.isBlank() ? "video/mp4" : cleanMime(mime);
        if ("video/mp4".equals(resolvedMime)
                && !GeneratedVideoStore.matchesVideoFormat(bytes, resolvedMime)) {
            throw new IOException("集成返回的内容不是有效的 MP4 视频（疑似非视频响应）");
        }
        return new VideoGenerationResult.VideoOutput(resolvedMime,
                Base64.getEncoder().encodeToString(bytes));
    }

    /**
     * 视频下载：流式读取，上限 {@link GeneratedVideoStore#MAX_BYTES}（200MB）；
     * Content-Type 容忍 {@code video/*} 与 {@code application/octet-stream}。
     */
    private VideoGenerationResult.VideoOutput downloadVideo(String url,
                                                            IntegrationDescriptor descriptor)
            throws IOException {
        try {
            Downloaded downloaded = downloadBytes(url, descriptor,
                    GeneratedVideoStore.MAX_BYTES, "视频");
            String contentType = downloaded.contentType();
            if (contentType == null || contentType.isBlank()) {
                contentType = "application/octet-stream";
            }
            String mime = cleanMime(contentType);
            if (mime.startsWith("video/")) {
                mime = mime;
            } else if ("application/octet-stream".equalsIgnoreCase(mime)) {
                mime = "video/mp4";
            } else {
                throw new IOException("下载内容不是视频（Content-Type "
                        + mime + "）：" + AdapterSupport.safeEndpoint(url));
            }
            if ("video/mp4".equalsIgnoreCase(mime)
                    && !GeneratedVideoStore.matchesVideoFormat(downloaded.bytes(), mime)) {
                throw new IOException("下载内容不是有效的 MP4 视频（疑似非视频响应）："
                        + AdapterSupport.safeEndpoint(url));
            }
            return new VideoGenerationResult.VideoOutput(mime,
                    Base64.getEncoder().encodeToString(downloaded.bytes()));
        } catch (IOException e) {
            if (e.getMessage() != null && e.getMessage().startsWith("视频下载")) {
                throw e;
            }
            throw new IOException("下载视频结果失败：" + AdapterSupport.safeEndpoint(url), e);
        }
    }

    /**
     * 受控下载：手动跟随最多 {@value #MAX_DOWNLOAD_REDIRECTS} 次重定向，每一跳
     * （初始地址与每个 Location）都先过 {@link #assertDownloadAllowed}，再发请求，
     * 防止公开地址 302 到内网/云元数据地址绕过校验。错误信息只使用
     * {@link AdapterSupport#safeEndpoint}，不泄露 URL query。
     */
    private Downloaded downloadBytes(String url, IntegrationDescriptor descriptor,
                                     long maxBytes, String label) throws IOException {
        String currentUrl = url;
        int redirects = 0;
        while (true) {
            try {
                assertDownloadAllowed(currentUrl, descriptor);
            } catch (WebToolException e) {
                throw new IOException(e.getMessage(), e);
            }
            Request request = new Request.Builder().url(currentUrl).get().build();
            try (Response response = DOWNLOAD_CLIENT.newCall(request).execute()) {
                if (response.isRedirect()) {
                    String location = response.header("Location");
                    String endpoint = AdapterSupport.safeEndpoint(currentUrl);
                    if (location == null || location.isBlank()) {
                        throw new IOException("重定向响应缺少 Location：" + endpoint);
                    }
                    if (redirects >= MAX_DOWNLOAD_REDIRECTS) {
                        throw new IOException("重定向次数过多（最多 " + MAX_DOWNLOAD_REDIRECTS
                                + " 次）：" + endpoint);
                    }
                    URI resolved;
                    try {
                        resolved = URI.create(currentUrl).resolve(location.trim());
                    } catch (RuntimeException e) {
                        throw new IOException("重定向地址无效：" + endpoint, e);
                    }
                    if (resolved == null || resolved.getScheme() == null) {
                        throw new IOException("重定向地址无效：" + endpoint);
                    }
                    redirects++;
                    currentUrl = resolved.toString();
                    continue;
                }
                if (!response.isSuccessful()) {
                    throw new IOException(label + "下载 HTTP " + response.code()
                            + "：" + AdapterSupport.safeEndpoint(currentUrl));
                }
                if (response.body() == null) {
                    throw new IOException(label + "下载响应为空："
                            + AdapterSupport.safeEndpoint(currentUrl));
                }
                byte[] bytes = readLimited(response.body().byteStream(), maxBytes,
                        limitMessage(label, maxBytes));
                return new Downloaded(bytes, response.header("Content-Type"));
            }
        }
    }

    private static String limitMessage(String label, long maxBytes) {
        String unit = "图片".equals(label) ? "单张" : "单段";
        return label + "超过" + unit + "上限 " + (maxBytes / 1024 / 1024) + "MB";
    }

    /** 受控下载结果：原始字节与厂商声明的 Content-Type。 */
    private record Downloaded(byte[] bytes, String contentType) {
    }

    private static byte[] readLimited(InputStream in, long maxBytes, String overLimitMessage)
            throws IOException {
        try (InputStream input = in;
             ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            byte[] buffer = new byte[8192];
            long total = 0;
            int read;
            while ((read = input.read(buffer)) != -1) {
                total += read;
                if (total > maxBytes) {
                    throw new IOException(overLimitMessage);
                }
                out.write(buffer, 0, read);
            }
            return out.toByteArray();
        }
    }

    /** 深度优先遍历 Map/集合/数组，把字符串值连同最近的键名交给访问器。 */
    private static void walk(Object node, String key, StringVisitor visitor) throws Exception {
        if (node == null) {
            return;
        }
        if (node instanceof Map<?, ?> map) {
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                walk(entry.getValue(), String.valueOf(entry.getKey()), visitor);
            }
            return;
        }
        if (node instanceof Collection<?> collection) {
            for (Object child : collection) {
                walk(child, key, visitor);
            }
            return;
        }
        if (node instanceof Object[] array) {
            for (Object child : array) {
                walk(child, key, visitor);
            }
            return;
        }
        if (node instanceof String text) {
            visitor.visit(key, text);
        }
    }

    @FunctionalInterface
    private interface StringVisitor {
        void visit(String key, String value) throws Exception;
    }

    // ------------------------------------------------------------------
    // 下载安全
    // ------------------------------------------------------------------

    /**
     * 只允许 http/https、禁止 userinfo；与描述符 baseUrl 同 host:port 直接放行，
     * 其余地址在内网策略存在时必须评估：BLOCKED / NEEDS_CONFIRMATION 一律拒绝，
     * 防止厂商响应把请求引向内网或元数据地址。错误信息不含完整敏感 URL。
     */
    private void assertDownloadAllowed(String url, IntegrationDescriptor descriptor)
            throws WebToolException {
        URI target;
        try {
            target = URI.create(url);
        } catch (RuntimeException e) {
            throw new WebToolException("生成结果包含无效的下载地址");
        }
        String scheme = target.getScheme() == null
                ? "" : target.getScheme().toLowerCase(Locale.ROOT);
        if (!"http".equals(scheme) && !"https".equals(scheme)) {
            throw new WebToolException("拒绝下载非 http/https 地址："
                    + AdapterSupport.safeEndpoint(url));
        }
        if (target.getRawUserInfo() != null && !target.getRawUserInfo().isBlank()) {
            throw new WebToolException("拒绝下载包含用户信息的地址："
                    + AdapterSupport.safeEndpoint(url));
        }
        if (sameHostPort(descriptor, target)) {
            return;
        }
        PrivateNetworkPolicy policy = holder == null ? null : holder.policy();
        if (policy == null) {
            return;
        }
        PrivateNetworkPolicy.Assessment assessment = policy.assess(url);
        if (assessment.decision() == PrivateNetworkPolicy.Decision.BLOCKED
                || assessment.decision() == PrivateNetworkPolicy.Decision.NEEDS_CONFIRMATION) {
            throw new WebToolException("拒绝下载厂商返回的外部地址："
                    + AdapterSupport.safeEndpoint(url) + "（" + assessment.detail() + "）");
        }
    }

    private static boolean sameHostPort(IntegrationDescriptor descriptor, URI target) {
        if (descriptor == null || descriptor.getRequest() == null) {
            return false;
        }
        String baseUrl = descriptor.getRequest().getBaseUrl();
        if (baseUrl == null || baseUrl.isBlank()) {
            return false;
        }
        try {
            URI base = URI.create(baseUrl.trim());
            return base.getHost() != null && target.getHost() != null
                    && base.getHost().equalsIgnoreCase(target.getHost())
                    && effectivePort(base) == effectivePort(target);
        } catch (RuntimeException e) {
            return false;
        }
    }

    private static int effectivePort(URI uri) {
        if (uri.getPort() >= 0) {
            return uri.getPort();
        }
        return "https".equalsIgnoreCase(uri.getScheme()) ? 443 : 80;
    }

    // ------------------------------------------------------------------
    // /test 样例参数
    // ------------------------------------------------------------------

    /**
     * 为 {@code /test} 生成样例参数：必填且没有 default 的参数按名称/类型给值；
     * 非必填不填，让描述符 default 生效。
     */
    public static Map<String, Object> sampleArguments(IntegrationDescriptor descriptor) {
        Map<String, Object> samples = new LinkedHashMap<>();
        if (descriptor == null) {
            return samples;
        }
        for (IntegrationDescriptor.ArgumentSpec spec : arguments(descriptor)) {
            if (!spec.isRequired() || spec.getDefaultValue() != null) {
                continue;
            }
            samples.put(spec.getName(), sampleValue(spec));
        }
        return samples;
    }

    private static Object sampleValue(IntegrationDescriptor.ArgumentSpec spec) {
        String key = normalize(spec.getName());
        String type = spec.getType() == null ? "string" : spec.getType();
        if (key.contains("prompt") || "text".equals(key)) {
            return "测试";
        }
        if (isMediaSampleName(key)) {
            return SAMPLE_1X1_PNG_DATA_URL;
        }
        if ("integer".equals(type)) {
            double minimum = spec.getMinimum() == null ? 1 : spec.getMinimum();
            return (long) Math.ceil(minimum);
        }
        if ("number".equals(type)) {
            return spec.getMinimum() == null ? 1.0 : spec.getMinimum();
        }
        if ("boolean".equals(type)) {
            return false;
        }
        if (spec.getEnumValues() != null && !spec.getEnumValues().isEmpty()) {
            return spec.getEnumValues().get(0);
        }
        return "test";
    }

    private static boolean isMediaSampleName(String key) {
        if (key.contains("size") || key.contains("width") || key.contains("height")
                || key.contains("count") || key.contains("number")) {
            return false;
        }
        return key.contains("image") || key.contains("url")
                || key.contains("file") || key.contains("link");
    }

    // ------------------------------------------------------------------
    // 工具
    // ------------------------------------------------------------------

    private List<IntegrationDescriptor> descriptors(IntegrationCategory category) {
        List<IntegrationDescriptor> result = new ArrayList<>();
        if (holder == null || holder.store() == null) {
            return result;
        }
        for (IntegrationDescriptor descriptor : holder.store().loadAll()) {
            if (descriptor != null && descriptor.getId() != null
                    && descriptor.getCategory() == category) {
                result.add(descriptor);
            }
        }
        return result;
    }

    private IntegrationDescriptor findDescriptor(IntegrationCategory category, String modelName) {
        if (modelName == null || modelName.isBlank() || holder == null
                || holder.store() == null) {
            return null;
        }
        String id = modelName.trim();
        for (IntegrationDescriptor descriptor : holder.store().loadAll()) {
            if (descriptor != null && id.equals(descriptor.getId())
                    && descriptor.getCategory() == category) {
                return descriptor;
            }
        }
        return null;
    }

    private IntegrationDescriptor requireDescriptor(IntegrationCategory category, String modelName)
            throws WebToolException {
        IntegrationDescriptor descriptor = findDescriptor(category, modelName);
        if (descriptor == null) {
            throw new WebToolException("未知的" + (category == IntegrationCategory.IMAGE
                    ? "生图" : "视频") + "集成：" + modelName);
        }
        return descriptor;
    }

    private static List<IntegrationDescriptor.ArgumentSpec> arguments(
            IntegrationDescriptor descriptor) {
        return descriptor == null || descriptor.getArguments() == null
                ? List.of() : descriptor.getArguments();
    }

    private static String displayName(IntegrationDescriptor descriptor) {
        String displayName = descriptor.getDisplayName();
        return displayName == null || displayName.isBlank()
                ? descriptor.getId() : displayName;
    }

    private static boolean isImageReferenceArgument(String key) {
        if (key == null || key.isEmpty()) {
            return false;
        }
        if (key.contains("size") || key.contains("width") || key.contains("height")
                || key.contains("count") || key.contains("number")
                || key.contains("format") || key.contains("quality")) {
            return false;
        }
        return key.contains("image") || "img".equals(key);
    }

    private static boolean isOneOf(String value, String... candidates) {
        for (String candidate : candidates) {
            if (candidate.equals(value)) {
                return true;
            }
        }
        return false;
    }

    /** 参数名归一化：小写并去掉下划线/连字符/空格等非字母数字字符。 */
    static String normalize(String name) {
        if (name == null) {
            return "";
        }
        StringBuilder normalized = new StringBuilder(name.length());
        for (int i = 0; i < name.length(); i++) {
            char c = name.charAt(i);
            if (Character.isLetterOrDigit(c)) {
                normalized.append(Character.toLowerCase(c));
            }
        }
        return normalized.toString();
    }

    private static boolean isBase64Key(String key) {
        if (key == null) {
            return false;
        }
        String normalized = normalize(key);
        return normalized.contains("base64") || normalized.contains("b64")
                || "data".equals(normalized);
    }

    private static boolean isObviousImageKey(String key) {
        if (key == null) {
            return false;
        }
        String normalized = normalize(key);
        return normalized.contains("image") || normalized.contains("thumbnail")
                || normalized.contains("poster") || normalized.contains("cover");
    }

    private static boolean looksLikeBase64(String value) {
        String compact = value.replaceAll("\\s+", "");
        return compact.length() >= 24 && compact.length() % 4 == 0
                && BASE64_TEXT.matcher(value).matches();
    }

    private static boolean isHttpUrl(String value) {
        try {
            URI uri = URI.create(value);
            String scheme = uri.getScheme();
            return scheme != null && ("http".equalsIgnoreCase(scheme)
                    || "https".equalsIgnoreCase(scheme));
        } catch (RuntimeException e) {
            return false;
        }
    }

    private static String normalizeImageMime(String mime) {
        if (mime == null || mime.isBlank()) {
            return "image/png";
        }
        String cleaned = cleanMime(mime);
        if ("image/jpg".equals(cleaned)) {
            return "image/jpeg";
        }
        return cleaned;
    }

    private static String detectImageMime(byte[] bytes) {
        for (String mime : List.of("image/png", "image/jpeg", "image/gif", "image/webp")) {
            if (GeneratedImageStore.matchesFormat(bytes, mime)) {
                return mime;
            }
        }
        return null;
    }

    private static String cleanMime(String mime) {
        if (mime == null) {
            return "";
        }
        String trimmed = mime.trim().toLowerCase(Locale.ROOT);
        int semicolon = trimmed.indexOf(';');
        return semicolon > 0 ? trimmed.substring(0, semicolon).trim() : trimmed;
    }

    /** 供测试确认 1x1 PNG 样例确实可解码。 */
    static byte[] samplePngBytes() {
        return Base64.getDecoder().decode(SAMPLE_1X1_PNG_BASE64);
    }
}
