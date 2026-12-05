package com.zl.ai.gladosclaw.providers.adapter;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.zl.ai.gladosclaw.config.ModelsConfig;
import com.zl.ai.gladosclaw.logger.GladosClawLogger;
import com.zl.ai.gladosclaw.net.ProxySupport;
import com.zl.ai.gladosclaw.providers.ImageGenerationRequest;
import com.zl.ai.gladosclaw.providers.ImageGenerationResult;
import com.zl.ai.gladosclaw.providers.ImageSyncResponseParser;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;

import java.io.IOException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Base64;
import java.util.HexFormat;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * 协议适配器共用的传输、编解码与日志工具（需求 §4.2）。
 *
 * <p>凡是「七个协议长得一样」的部分都收敛到这里：HTTP 客户端与超时、响应读取与
 * 脱敏摘录、URL 拼接、参考图字节解析、受控图片下载、请求日志。协议差异一律留在
 * 各自的 Adapter 里，<b>这里不得出现任何按协议分支</b>。</p>
 */
public final class AdapterSupport {

    /** 单张参考图上限（与 view_image 的单图上限一致），防止请求体失控。 */
    public static final long MAX_IMAGE_BYTES = 10L * 1024 * 1024;

    /** 异步协议（dashscope / comfyui）轮询上限。 */
    public static final long ASYNC_TIMEOUT_SECONDS = 300;

    /** 异步轮询间隔（各协议一致）。 */
    public static final long ASYNC_POLL_INTERVAL_MS = 2000;

    public static final ObjectMapper MAPPER = new ObjectMapper();

    private static final GladosClawLogger logger = GladosClawLogger.getLogger("agent.image");

    public static final OkHttpClient CLIENT = ProxySupport.apply(new OkHttpClient.Builder())
            .connectTimeout(30, TimeUnit.SECONDS)
            // 本地 SD/ComfyUI 出一张图可能要几分钟，读超时放宽
            .readTimeout(ASYNC_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .writeTimeout(120, TimeUnit.SECONDS)
            .build();

    private AdapterSupport() {
    }

    // ==================== URL ====================

    public static String joinUrl(String apiBase, String path) {
        String base = apiBase == null ? "" : apiBase.trim();
        while (base.endsWith("/")) base = base.substring(0, base.length() - 1);
        return base + path;
    }

    /** Exclude user-info and query parameters so diagnostics never expose credentials in apiBase. */
    public static String safeEndpoint(String endpoint) {
        try {
            java.net.URI uri = java.net.URI.create(endpoint);
            String host = uri.getHost();
            if (host == null) return "<invalid-endpoint>";
            String authority = host.contains(":") ? "[" + host + "]" : host;
            if (uri.getPort() >= 0) authority += ":" + uri.getPort();
            String path = uri.getRawPath() == null ? "" : uri.getRawPath();
            return uri.getScheme() + "://" + authority + path;
        } catch (RuntimeException e) {
            return "<invalid-endpoint>";
        }
    }

    // ==================== 发送 ====================

    /**
     * 把已编译请求还原成 OkHttp 请求。
     *
     * <p>鉴权头一律用 {@link PreparedImageRequest#header} 明文写入（发送必须带真实
     * 凭证），脱敏只发生在展示层 {@link PreparedImageRequest#redactedPreview()}。</p>
     */
    public static Request toOkHttpRequest(PreparedImageRequest prepared) {
        Request.Builder builder = new Request.Builder().url(prepared.url());
        prepared.headers().forEach(builder::header);
        if ("GET".equalsIgnoreCase(prepared.method())) {
            return builder.get().build();
        }
        return builder.method(prepared.method(), RequestBody.create(prepared.body(),
                prepared.contentType() == null ? null : MediaType.parse(prepared.contentType()))).build();
    }

    /** 把 OkHttp 请求体序列化为字节（multipart 走这条路径，保证发出的字节可被断言）。 */
    public static byte[] serialize(RequestBody body) throws IOException {
        okio.Buffer buffer = new okio.Buffer();
        body.writeTo(buffer);
        return buffer.readByteArray();
    }

    /** 发送已编译请求；调用方负责关闭响应。 */
    public static Response execute(PreparedImageRequest prepared) throws IOException {
        return CLIENT.newCall(toOkHttpRequest(prepared)).execute();
    }

    /** Bearer 鉴权头（key 为空时不加头，与历史实现一致）。 */
    public static String bearer(String apiKey) {
        return (apiKey == null || apiKey.isBlank()) ? null : "Bearer " + apiKey;
    }

    // ==================== 响应读取 ====================

    /**
     * 读取 2xx 响应体；非 2xx 交由适配器的 {@link ImageProtocolAdapter#mapError}
     * 转换为可读错误（默认映射与历史行为一致：{@code 生图 HTTP 状态: 摘录}）。
     */
    public static String readBody(Response response, ImageProtocolAdapter adapter) throws IOException {
        if (!response.isSuccessful()) {
            String text = readBodyText(response);
            throw new IOException(adapter.mapError(response.code(), text, null).message());
        }
        return readBodyText(response);
    }

    public static byte[] readBodyBytes(Response response) throws IOException {
        if (!response.isSuccessful()) {
            throw new IOException("图片下载 HTTP " + response.code());
        }
        byte[] bytes = response.body() != null ? response.body().bytes() : new byte[0];
        if (bytes.length > MAX_IMAGE_BYTES) {
            throw new IOException("图片超过单张上限 " + (MAX_IMAGE_BYTES / 1024 / 1024) + "MB");
        }
        return bytes;
    }

    public static String readBodyText(Response response) throws IOException {
        return response.body() != null ? response.body().string() : "";
    }

    /**
     * 同步协议失败时的结构化告警（与历史实现同字段，便于线上排障口径不变）。
     */
    public static void logHttpFailure(String url, ImageGenerationRequest request,
                                      ModelsConfig.ModelDefinition definition, int status, String message) {
        logger.warn("Image generation HTTP failure", Map.of(
                "endpoint", safeEndpoint(url),
                "model", definition.getModel(),
                "protocol", definition.getSafeImageProtocol().wireValue(),
                "operation", request.isImageToImage() ? "i2i" : "t2i",
                "reference_count", request.getReferenceImages().size(),
                "has_mask", request.getMaskImage() != null,
                "status", status,
                "response", preview(message)));
    }

    /** OpenAI 风格同步响应解析（{@code data[].b64_json|url}）；model 留空由服务层回填。 */
    public static ImageGenerationResult parseOpenAiStyle(String text) throws IOException {
        return new ImageGenerationResult(
                ImageSyncResponseParser.parse(text, AdapterSupport::downloadAsOutput), null, null);
    }

    public static String preview(String text) {
        if (text == null) return "";
        return text.length() > 300 ? text.substring(0, 300) + "…" : text;
    }

    public static String nullToEmpty(String value) {
        return value == null ? "" : value;
    }

    public static void sleepQuietly(long millis) throws IOException {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("生图轮询被中断", e);
        }
    }

    // ==================== 参考图 ====================

    /** 参考图统一转成字节（URL 下载或 base64 解码）。 */
    public static byte[] resolveImageData(ImageGenerationRequest.ImageInput image) throws IOException {
        byte[] data = resolveImageBytesOrNull(image);
        if (data == null) throw new IOException("参考图为空或无法读取");
        return data;
    }

    public static String resolveImageBase64(ImageGenerationRequest.ImageInput image) throws IOException {
        return Base64.getEncoder().encodeToString(resolveImageData(image));
    }

    private static byte[] resolveImageBytesOrNull(ImageGenerationRequest.ImageInput image) throws IOException {
        if (image.hasBase64()) {
            byte[] data = Base64.getDecoder().decode(image.getBase64Data());
            if (data.length > MAX_IMAGE_BYTES) {
                throw new IOException("参考图超过单张上限 " + (MAX_IMAGE_BYTES / 1024 / 1024) + "MB");
            }
            return data;
        }
        if (image.hasUrl()) {
            return readBodyBytes(CLIENT.newCall(new Request.Builder().url(image.getUrl()).get().build()).execute());
        }
        return null;
    }

    public static String imageMimeType(ImageGenerationRequest.ImageInput image) {
        return imageMimeTypeOr(image.getMimeType(), "image/png");
    }

    public static String imageMimeTypeOr(String mimeType, String fallback) {
        return mimeType == null || mimeType.isBlank() ? fallback : mimeType;
    }

    public static String extensionForMime(String mimeType) {
        if (mimeType == null) return ".png";
        return switch (mimeType.toLowerCase(Locale.ROOT)) {
            case "image/jpeg", "image/jpg" -> ".jpg";
            case "image/webp" -> ".webp";
            default -> ".png";
        };
    }

    // ==================== 受控下载 ====================

    /** 下载 URL 指向的图片并转为 base64 输出（异步协议与 url 形态响应共用）。 */
    public static ImageGenerationResult.ImageOutput downloadAsOutput(String url) throws IOException {
        // 受控 GET（§9.3）：不使用 HEAD 判定可用性；大小受 MAX_IMAGE_BYTES 限制，
        // 下载后立即做 MIME/魔数一致性嗅探（与异步引擎同一套判定），HTML 冒充在下载期即失败
        Request request = new Request.Builder().url(url).get().build();
        try (Response response = CLIENT.newCall(request).execute()) {
            byte[] bytes = readBodyBytes(response);
            String mimeType = response.header("Content-Type");
            if (mimeType == null || !mimeType.startsWith("image/")) mimeType = "image/png";
            String cleanMime = mimeType.split(";")[0];
            if (!com.zl.ai.gladosclaw.tools.GeneratedImageStore.matchesFormat(bytes, cleanMime)) {
                throw new IOException("下载内容与图片格式不符（疑似非图片响应）：" + safeEndpoint(url));
            }
            return new ImageGenerationResult.ImageOutput(cleanMime,
                    Base64.getEncoder().encodeToString(bytes));
        }
    }

    // ==================== 日志 ====================

    public static void logImageRequest(String endpoint, ModelsConfig.ModelDefinition definition,
                                       ImageGenerationRequest request, int count) {
        int[] size = request.parseSize();
        logger.info("Image generation request", Map.of(
                "endpoint", safeEndpoint(endpoint),
                "model", definition.getModel(),
                "protocol", definition.getSafeImageProtocol().wireValue(),
                "operation", request.isImageToImage() ? "i2i" : "t2i",
                "reference_count", request.getReferenceImages().size(),
                "has_mask", request.getMaskImage() != null,
                "size", size == null ? "auto" : size[0] + "x" + size[1],
                "count", count));
    }

    public static void logImageInput(String kind, int index, byte[] data, String mimeType) {
        logger.info("Image generation input fingerprint", Map.of(
                "kind", kind,
                "index", index,
                "mime_type", mimeType,
                "bytes", data.length,
                "sha256", sha256(data)));
    }

    public static void warn(String message, Map<String, Object> context) {
        logger.warn(message, context);
    }

    private static String sha256(byte[] data) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    // ==================== 共享请求体 ====================

    /**
     * OpenAI 风格文生图 JSON 体（model/prompt/n/size）。
     *
     * <p>同步协议与声明式异步任务引擎共用这一份基础体；异步引擎在其上按模型配置
     * 注入 {@code async: true} 等固定字段（需求 §6.1）。</p>
     */
    public static ObjectNode openAiImagesJsonBody(ImageGenerationRequest request,
                                                  ModelsConfig.ModelDefinition definition) {
        ObjectNode body = MAPPER.createObjectNode();
        body.put("model", definition.getModel());
        body.put("prompt", request.getPrompt());
        body.put("n", request.effectiveCount());
        int[] size = request.parseSize();
        if (size != null) body.put("size", size[0] + "x" + size[1]);
        return body;
    }

    /**
     * 把参考图追加为 {@code image} 数组（元素为公网 URL 或 base64 data URL）。
     *
     * <p>同步（火山 / qwen 兼容）与声明式异步引擎共用：OpenAI Images 的 JSON 形态
     * 统一用 {@code image} 字段承载参考图；multipart 形态见
     * {@code OpenAiImagesAdapter#prepareEdits}。</p>
     */
    public static void addReferenceImages(ObjectNode body, ImageGenerationRequest request) {
        ArrayNode refs = body.putArray("image");
        for (ImageGenerationRequest.ImageInput image : request.getReferenceImages()) {
            if (image.hasUrl()) refs.add(image.getUrl());
            else refs.add(image.toDataUrl());
        }
    }

    public static ArrayNode nodeRef(String id, int slot) {
        ArrayNode ref = MAPPER.createArrayNode();
        ref.add(id);
        ref.add(slot);
        return ref;
    }

    public static RequestBody jsonBody(ObjectNode body) throws IOException {
        return RequestBody.create(MAPPER.writeValueAsBytes(body), MediaType.parse("application/json"));
    }
}
