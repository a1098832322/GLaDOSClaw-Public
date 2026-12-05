package com.zl.ai.gladosclaw.providers.adapter;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.zl.ai.gladosclaw.config.ImageGenerationProtocol;
import com.zl.ai.gladosclaw.config.ModelsConfig;
import com.zl.ai.gladosclaw.config.ProvidersConfig;
import com.zl.ai.gladosclaw.providers.ImageGenerationRequest;
import com.zl.ai.gladosclaw.providers.ImageGenerationResult;
import okhttp3.MediaType;
import okhttp3.MultipartBody;
import okhttp3.RequestBody;

import java.io.IOException;

/**
 * OpenAI Images 协议适配器（需求 §4.2；Phase 0 矩阵第 1 行）。
 *
 * <ul>
 *   <li>T2I：{@code POST {apiBase}/images/generations}，JSON 体 model/prompt/n/size；</li>
 *   <li>I2I：{@code POST {apiBase}/images/edits}，multipart 表单（gpt-image 系列只认这种形态），
 *       参考图 {@code image}（可重复）、遮罩 {@code mask} 均以原始字节上传；
 *       字段名用 {@code image} 而非 {@code image[]}——后者是 OpenAI 官方 SDK 的写法，
 *       RightCode 等中转站不识别，会把参考图当未知字段静默丢弃，退化成纯文生图；</li>
 *   <li>唯一原生支持遮罩编辑的协议，故 {@code capabilities().supportsMask() == true}。</li>
 * </ul>
 *
 * <p>兼容分支说明：火山方舟与「OpenAI 兼容模式的 qwen-image」都复用本类的 JSON 形态，
 * 前者由 {@link VolcSeedreamAdapter} 覆写 {@link #isVolc()} 打开专有字段，
 * 后者由 {@link #isQwenCompat} 判定后平铺 negative_prompt/seed/image。</p>
 */
public class OpenAiImagesAdapter extends AbstractSyncImageAdapter {

    @Override
    public ImageGenerationProtocol protocolId() {
        return ImageGenerationProtocol.OPENAI_IMAGES;
    }

    @Override
    public AdapterCapabilities capabilities() {
        // encoding 指默认（T2I）形态；I2I 走 multipart，由 prepared.isMultipart() 反映实况
        return new AdapterCapabilities(AdapterCapabilities.ENCODING_JSON, true, false, false, true);
    }

    /** 火山方舟 Seedream：OpenAI 风格 + response_format/watermark/image 专有字段。 */
    protected boolean isVolc() {
        return false;
    }

    /** OpenAI 兼容模式的 qwen-image：扩展字段平铺顶层（QWI-19）。 */
    protected boolean isQwenCompat(String model) {
        return QwenImageProtocol.isQwenImageModel(model);
    }

    @Override
    public PreparedImageRequest prepare(ImageGenerationRequest request,
                                        ModelsConfig.ModelDefinition definition,
                                        ProvidersConfig.ProviderConfig provider) throws IOException {
        int count = request.effectiveCount();
        PreparedImageRequest.Builder builder;
        if (request.isImageToImage() && !isVolc() && !isQwenCompat(definition.getModel())) {
            builder = prepareEdits(request, definition, provider, count);
        } else {
            builder = prepareGenerations(request, definition, provider, count);
        }
        builder.header("Authorization", AdapterSupport.bearer(provider.getApiKey()));
        return builder.build();
    }

    /**
     * 连通性探测：{@code GET {apiBase}/models}。
     *
     * <p>OpenAI 兼容族的模型清单端点是只读的：它能同时验证「地址可达 + 凭证有效」，
     * 且不会创建任何生成任务。注意它仍是一次带鉴权的云端请求，因此调用方必须
     * 先取得用户确认（部分厂商按请求计费）。火山方舟同源，沿用本实现。</p>
     */
    @Override
    public PreparedImageRequest probeRequest(ModelsConfig.ModelDefinition definition,
                                             ProvidersConfig.ProviderConfig provider) {
        return PreparedImageRequest.builder(
                        AdapterSupport.joinUrl(provider.getApiBase(), "/models"), "GET")
                .header("Authorization", AdapterSupport.bearer(provider.getApiKey()))
                .build();
    }

    /** I2I：multipart /images/edits。 */
    private PreparedImageRequest.Builder prepareEdits(ImageGenerationRequest request,
                                                      ModelsConfig.ModelDefinition definition,
                                                      ProvidersConfig.ProviderConfig provider,
                                                      int count) throws IOException {
        int[] size = request.parseSize();
        MultipartBody.Builder multipart = new MultipartBody.Builder()
                .setType(MultipartBody.FORM)
                .addFormDataPart("model", definition.getModel())
                .addFormDataPart("prompt", request.getPrompt())
                .addFormDataPart("n", String.valueOf(count));
        if (size != null) multipart.addFormDataPart("size", size[0] + "x" + size[1]);
        for (int index = 0; index < request.getReferenceImages().size(); index++) {
            ImageGenerationRequest.ImageInput image = request.getReferenceImages().get(index);
            byte[] imageData = AdapterSupport.resolveImageData(image);
            String mime = AdapterSupport.imageMimeType(image);
            // 字段名必须是 image（RightCode 等中转站不识别 image[]，会把参考图当未知字段丢弃）；
            // 多张参考图用同一字段名重复传，故这里逐个 addFormDataPart 而非拼数组下标
            multipart.addFormDataPart("image",
                    "reference-" + (index + 1) + AdapterSupport.extensionForMime(mime),
                    RequestBody.create(imageData, MediaType.parse(mime)));
            AdapterSupport.logImageInput("reference", index, imageData, mime);
        }
        if (request.getMaskImage() != null) {
            ImageGenerationRequest.ImageInput mask = request.getMaskImage();
            byte[] maskData = AdapterSupport.resolveImageData(mask);
            String mime = AdapterSupport.imageMimeType(mask);
            multipart.addFormDataPart("mask",
                    "mask" + AdapterSupport.extensionForMime(mime),
                    RequestBody.create(maskData, MediaType.parse(mime)));
            AdapterSupport.logImageInput("mask", 0, maskData, mime);
        }

        String url = AdapterSupport.joinUrl(provider.getApiBase(), "/images/edits");
        AdapterSupport.logImageRequest(url, definition, request, count);
        MultipartBody body = multipart.build();
        // 序列化成字节后按同一 boundary 发送：发出的报文与直接发送 MultipartBody 逐字节一致，
        // 但可被契约测试与静态干跑（Phase 4）完整检视
        return PreparedImageRequest.builder(url, "POST")
                .body(AdapterSupport.serialize(body), body.contentType().toString());
    }

    /** T2I（以及火山 / qwen 兼容的 I2I）：JSON /images/generations。 */
    private PreparedImageRequest.Builder prepareGenerations(ImageGenerationRequest request,
                                                            ModelsConfig.ModelDefinition definition,
                                                            ProvidersConfig.ProviderConfig provider,
                                                            int count) throws IOException {
        ObjectNode body = AdapterSupport.openAiImagesJsonBody(request, definition);
        if (isVolc()) {
            body.put("response_format", "b64_json");
            body.put("watermark", false);
            if (request.isImageToImage()) {
                addReferenceImages(body, request);
            }
        } else if (isQwenCompat(definition.getModel())) {
            if (request.getNegativePrompt() != null && !request.getNegativePrompt().isBlank()) {
                body.put("negative_prompt", request.getNegativePrompt());
            }
            if (request.getSeed() != null) body.put("seed", request.getSeed());
            if (request.isImageToImage()) {
                addReferenceImages(body, request);
            }
        }
        String url = AdapterSupport.joinUrl(provider.getApiBase(), "/images/generations");
        AdapterSupport.logImageRequest(url, definition, request, count);
        return PreparedImageRequest.builder(url, "POST")
                .body(AdapterSupport.MAPPER.writeValueAsBytes(body), "application/json")
                .jsonBody(body);
    }

    /** 参考图数组：有 url 用 url，否则用 data URL（火山与 qwen 兼容一致）。 */
    private static void addReferenceImages(ObjectNode body, ImageGenerationRequest request) {
        AdapterSupport.addReferenceImages(body, request);
    }

    @Override
    protected ImageGenerationResult parse(String text,
                                          ModelsConfig.ModelDefinition definition,
                                          ProvidersConfig.ProviderConfig provider) throws IOException {
        return AdapterSupport.parseOpenAiStyle(text);
    }
}
