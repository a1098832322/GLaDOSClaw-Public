package com.zl.ai.gladosclaw.providers.adapter;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.zl.ai.gladosclaw.config.ImageGenerationProtocol;
import com.zl.ai.gladosclaw.config.ModelsConfig;
import com.zl.ai.gladosclaw.config.ProvidersConfig;
import com.zl.ai.gladosclaw.providers.ImageGenerationRequest;
import com.zl.ai.gladosclaw.providers.ImageGenerationResult;
import com.zl.ai.gladosclaw.runtime.CancellationToken;
import okhttp3.MediaType;
import okhttp3.MultipartBody;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;

import java.io.IOException;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ThreadLocalRandom;

/**
 * ComfyUI 协议适配器（Phase 0 矩阵第 7 行）：提交工作流后轮询 history。
 *
 * <p>本协议是唯一「多步提交」的：{@code prepare} 只能给出不含本地运行时信息的
 * 工作流模板（checkpoint 名、上传后的参考图名都要先问 ComfyUI 才知道），因此</p>
 * <ul>
 *   <li>{@code prepare}：构建完整工作流图（节点结构、采样参数、批量数），
 *       checkpoint 与参考图名留空占位——静态干跑因此能得到有意义的预览且<b>零外网</b>；</li>
 *   <li>{@code submit}：查 {@code /object_info/CheckpointLoaderSimple} 取可用 checkpoint、
 *       需要时先 {@code /upload/image} 上传参考图，补齐模板后提交 {@code /prompt}；</li>
 *   <li>{@code poll}：查 {@code /history/{prompt_id}}，取到 SaveImage 输出文件后经
 *       {@code /view} 下载回来（先到先返回，与历史实现一致）。</li>
 * </ul>
 */
public final class ComfyuiAdapter implements ImageProtocolAdapter {

    /** prepare 阶段的占位值：真实值在 submit 时补齐（见类注释）。 */
    static final String PENDING_CHECKPOINT = "(提交时查 /object_info 自动选择)";
    static final String PENDING_IMAGE = "(提交时上传)";

    @Override
    public ImageGenerationProtocol protocolId() {
        return ImageGenerationProtocol.COMFYUI;
    }

    @Override
    public AdapterCapabilities capabilities() {
        return AdapterCapabilities.asyncJson();
    }

    @Override
    public PreparedImageRequest prepare(ImageGenerationRequest request,
                                        ModelsConfig.ModelDefinition definition,
                                        ProvidersConfig.ProviderConfig provider) throws IOException {
        String clientId = "glados-" + Long.toHexString(System.currentTimeMillis());
        ObjectNode workflow = buildWorkflow(request, PENDING_CHECKPOINT,
                request.isImageToImage() ? PENDING_IMAGE : null);
        ObjectNode body = AdapterSupport.MAPPER.createObjectNode();
        body.set("prompt", workflow);
        body.put("client_id", clientId);

        String url = AdapterSupport.joinUrl(provider.getApiBase(), "/prompt");
        AdapterSupport.logImageRequest(url, definition, request, request.effectiveCount());
        return PreparedImageRequest.builder(url, "POST")
                .body(AdapterSupport.MAPPER.writeValueAsBytes(body), "application/json")
                .jsonBody(body)
                .build();
    }

    /**
     * 连通性探测：{@code GET {apiBase}/system_stats}。
     *
     * <p>ComfyUI 的系统状态端点是只读的，返回队列/显存信息，不提交工作流、
     * 不产生任何图片。本机服务通常无需鉴权。</p>
     */
    @Override
    public PreparedImageRequest probeRequest(ModelsConfig.ModelDefinition definition,
                                             ProvidersConfig.ProviderConfig provider) {
        return PreparedImageRequest.builder(
                AdapterSupport.joinUrl(provider.getApiBase(), "/system_stats"), "GET").build();
    }

    @Override
    public ProviderSubmission submit(PreparedImageRequest prepared,
                                     ImageGenerationRequest request,
                                     ModelsConfig.ModelDefinition definition,
                                     ProvidersConfig.ProviderConfig provider,
                                     CancellationToken token) throws IOException {
        ObjectNode body = prepared.jsonBody().deepCopy();
        ObjectNode workflow = (ObjectNode) body.get("prompt");
        String clientId = body.path("client_id").asText();

        ((ObjectNode) workflow.get("1")).put("ckpt_name",
                firstAvailableCheckpoint(provider.getApiBase()));
        if (request.isImageToImage()) {
            // 参考图先上传到 ComfyUI input 目录，再经 LoadImage → VAEEncode 进入采样
            ImageGenerationRequest.ImageInput ref = request.getReferenceImages().get(0);
            ((ObjectNode) workflow.get("4")).put("image", uploadComfyImage(provider.getApiBase(),
                    AdapterSupport.resolveImageData(ref), AdapterSupport.imageMimeType(ref), clientId));
        }

        PreparedImageRequest submission = PreparedImageRequest.builder(prepared.url(), "POST")
                .body(AdapterSupport.MAPPER.writeValueAsBytes(body), "application/json")
                .build();
        try (Response response = AdapterSupport.execute(submission)) {
            String text = AdapterSupport.readBody(response, this);
            String promptId = AdapterSupport.MAPPER.readTree(text).path("prompt_id").asText(null);
            if (promptId == null || promptId.isBlank()) {
                throw new IOException("ComfyUI 工作流提交失败: " + AdapterSupport.preview(text));
            }
            return ProviderSubmission.taskCreated(
                    new ProviderTaskRef(promptId, null, Map.of("client_id", clientId)));
        }
    }

    @Override
    public ProviderTaskStatus poll(ProviderTaskRef ref,
                                   ModelsConfig.ModelDefinition definition,
                                   ProvidersConfig.ProviderConfig provider,
                                   CancellationToken token) throws IOException {
        String historyUrl = AdapterSupport.joinUrl(provider.getApiBase(), "/history/" + ref.taskId());
        Request poll = new Request.Builder().url(historyUrl).get().build();
        try (Response response = AdapterSupport.CLIENT.newCall(poll).execute()) {
            String text = AdapterSupport.readBody(response, this);
            JsonNode history = AdapterSupport.MAPPER.readTree(text).path(ref.taskId());
            if (history.isMissingNode() || history.isNull()) {
                return ProviderTaskStatus.running(); // 尚未入队完成
            }
            for (JsonNode output : history.path("outputs")) {
                for (JsonNode image : output.path("images")) {
                    String filename = image.path("filename").asText(null);
                    if (filename == null) continue;
                    String viewUrl = AdapterSupport.joinUrl(provider.getApiBase(), "/view?filename="
                            + URLEncoder.encode(filename, StandardCharsets.UTF_8)
                            + "&subfolder=" + URLEncoder.encode(
                                    image.path("subfolder").asText(""), StandardCharsets.UTF_8)
                            + "&type=" + image.path("type").asText("output"));
                    return ProviderTaskStatus.succeeded(List.of(AdapterSupport.downloadAsOutput(viewUrl)));
                }
            }
            JsonNode status = history.path("status");
            if ("error".equals(status.path("status_str").asText(""))) {
                return ProviderTaskStatus.failed("ComfyUI 工作流执行失败: " + AdapterSupport.preview(text),
                        "error");
            }
            return ProviderTaskStatus.running();
        }
    }

    @Override
    public String timeoutMessage() {
        return "ComfyUI 生图超时（" + AdapterSupport.ASYNC_TIMEOUT_SECONDS + "s）";
    }

    // ==================== 工作流 ====================

    /**
     * 构建 API 格式工作流图。
     *
     * @param checkpoint CheckpointLoaderSimple 的 ckpt_name
     * @param uploadedImage I2I 时为 LoadImage 的文件名；T2I 传 null
     */
    private static ObjectNode buildWorkflow(ImageGenerationRequest request, String checkpoint,
                                            String uploadedImage) {
        int[] size = request.parseSize();
        int width = size != null ? size[0] : 1024;
        int height = size != null ? size[1] : 1024;

        ObjectNode workflow = AdapterSupport.MAPPER.createObjectNode();
        ObjectNode checkpointNode = workflow.putObject("1");
        checkpointNode.put("ckpt_name", checkpoint);
        checkpointNode.put("class_type", "CheckpointLoaderSimple");

        ObjectNode positiveNode = workflow.putObject("2");
        positiveNode.put("text", request.getPrompt());
        positiveNode.set("clip", AdapterSupport.nodeRef("1", 1));
        positiveNode.put("class_type", "CLIPTextEncode");

        String negative = request.getNegativePrompt() == null || request.getNegativePrompt().isBlank()
                ? "" : request.getNegativePrompt();
        ObjectNode negativeNode = workflow.putObject("3");
        negativeNode.put("text", negative);
        negativeNode.set("clip", AdapterSupport.nodeRef("1", 1));
        negativeNode.put("class_type", "CLIPTextEncode");

        String latentNode;
        float denoise;
        if (request.isImageToImage()) {
            ObjectNode loadImageNode = workflow.putObject("4");
            loadImageNode.put("image", uploadedImage);
            loadImageNode.put("class_type", "LoadImage");
            ObjectNode vaeEncodeNode = workflow.putObject("10");
            vaeEncodeNode.set("pixels", AdapterSupport.nodeRef("4", 0));
            vaeEncodeNode.set("vae", AdapterSupport.nodeRef("1", 2));
            vaeEncodeNode.put("class_type", "VAEEncode");
            latentNode = "10";
            denoise = 0.75f;
        } else {
            ObjectNode emptyLatentNode = workflow.putObject("4");
            emptyLatentNode.put("width", width);
            emptyLatentNode.put("height", height);
            emptyLatentNode.put("batch_size", request.effectiveCount());
            emptyLatentNode.put("class_type", "EmptyLatentImage");
            latentNode = "4";
            denoise = 1.0f;
        }

        ObjectNode samplerNode = workflow.putObject("5");
        samplerNode.put("seed", ThreadLocalRandom.current().nextLong(0, Long.MAX_VALUE));
        samplerNode.put("steps", 20);
        samplerNode.put("cfg", 8.0);
        samplerNode.put("sampler_name", "euler");
        samplerNode.put("scheduler", "normal");
        samplerNode.put("denoise", denoise);
        samplerNode.set("model", AdapterSupport.nodeRef("1", 0));
        samplerNode.set("positive", AdapterSupport.nodeRef("2", 0));
        samplerNode.set("negative", AdapterSupport.nodeRef("3", 0));
        samplerNode.set("latent_image", AdapterSupport.nodeRef(latentNode, 0));
        samplerNode.put("class_type", "KSampler");

        ObjectNode decodeNode = workflow.putObject("6");
        decodeNode.set("samples", AdapterSupport.nodeRef("5", 0));
        decodeNode.set("vae", AdapterSupport.nodeRef("1", 2));
        decodeNode.put("class_type", "VAEDecode");

        ObjectNode saveNode = workflow.putObject("7");
        saveNode.put("filename_prefix", "gladosclaw");
        saveNode.set("images", AdapterSupport.nodeRef("6", 0));
        saveNode.put("class_type", "SaveImage");
        return workflow;
    }

    /** 取 ComfyUI 可用的第一个 checkpoint 名（无可用列表时报错，不猜）。 */
    private String firstAvailableCheckpoint(String apiBase) throws IOException {
        Request request = new Request.Builder()
                .url(AdapterSupport.joinUrl(apiBase, "/object_info/CheckpointLoaderSimple")).get().build();
        try (Response response = AdapterSupport.CLIENT.newCall(request).execute()) {
            String text = AdapterSupport.readBody(response, this);
            JsonNode names = AdapterSupport.MAPPER.readTree(text)
                    .path("CheckpointLoaderSimple")
                    .path("input").path("required").path("ckpt_name");
            if (names.isArray() && names.size() > 0 && names.get(0).isArray() && names.get(0).size() > 0) {
                return names.get(0).get(0).asText();
            }
        }
        throw new IOException("无法获取 ComfyUI 可用 checkpoint 列表（/object_info/CheckpointLoaderSimple）");
    }

    private String uploadComfyImage(String apiBase, byte[] data, String mimeType,
                                    String clientId) throws IOException {
        RequestBody fileBody = RequestBody.create(data,
                MediaType.parse(AdapterSupport.imageMimeTypeOr(mimeType, "image/png")));
        MultipartBody body = new MultipartBody.Builder()
                .setType(MultipartBody.FORM)
                .addFormDataPart("image", "reference.png", fileBody)
                .addFormDataPart("overwrite", "true")
                .addFormDataPart("client_id", clientId)
                .build();
        Request request = new Request.Builder()
                .url(AdapterSupport.joinUrl(apiBase, "/upload/image")).post(body).build();
        try (Response response = AdapterSupport.CLIENT.newCall(request).execute()) {
            String text = AdapterSupport.readBody(response, this);
            String name = AdapterSupport.MAPPER.readTree(text).path("name").asText(null);
            if (name == null || name.isBlank()) {
                throw new IOException("ComfyUI 参考图上传失败: " + AdapterSupport.preview(text));
            }
            return name;
        }
    }
}
