package com.zl.ai.gladosclaw.providers.adapter;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.zl.ai.gladosclaw.config.ImageGenerationProtocol;
import com.zl.ai.gladosclaw.config.ModelsConfig;
import com.zl.ai.gladosclaw.config.ProvidersConfig;
import com.zl.ai.gladosclaw.providers.ImageGenerationRequest;
import com.zl.ai.gladosclaw.providers.ImageGenerationResult;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

/**
 * Stable Diffusion WebUI（AUTOMATIC1111）协议适配器（Phase 0 矩阵第 6 行）。
 *
 * <ul>
 *   <li>T2I → {@code POST {apiBase}/txt2img}，I2I → {@code POST {apiBase}/img2img}；</li>
 *   <li><b>没有</b> {@code n} 参数（多张要靠批量脚本），故首期固定单张，
 *       尺寸拆成 {@code width}/{@code height} 两个字段；</li>
 *   <li>本地服务不需要鉴权头（key 为空时不发 {@code Authorization}）；</li>
 *   <li>响应是裸 base64 数组，部分版本带 {@code data:} 前缀，两种都要认。</li>
 * </ul>
 */
public final class SdWebuiAdapter extends AbstractSyncImageAdapter {

    @Override
    public ImageGenerationProtocol protocolId() {
        return ImageGenerationProtocol.SD_WEBUI;
    }

    @Override
    public PreparedImageRequest prepare(ImageGenerationRequest request,
                                        ModelsConfig.ModelDefinition definition,
                                        ProvidersConfig.ProviderConfig provider) throws IOException {
        boolean i2i = request.isImageToImage();
        ObjectNode body = AdapterSupport.MAPPER.createObjectNode();
        body.put("prompt", request.getPrompt());
        if (request.getNegativePrompt() != null && !request.getNegativePrompt().isBlank()) {
            body.put("negative_prompt", request.getNegativePrompt());
        }
        int[] size = request.parseSize();
        if (size != null) {
            body.put("width", size[0]);
            body.put("height", size[1]);
        }
        if (i2i) {
            ArrayNode init = body.putArray("init_images");
            for (ImageGenerationRequest.ImageInput image : request.getReferenceImages()) {
                init.add(AdapterSupport.resolveImageBase64(image));
            }
            body.put("denoising_strength", 0.75);
        }
        String url = AdapterSupport.joinUrl(provider.getApiBase(), i2i ? "/img2img" : "/txt2img");
        AdapterSupport.logImageRequest(url, definition, request, request.effectiveCount());
        return PreparedImageRequest.builder(url, "POST")
                .body(AdapterSupport.MAPPER.writeValueAsBytes(body), "application/json")
                .jsonBody(body)
                .build();
    }

    /**
     * 连通性探测：{@code GET {apiBase}/options}。
     *
     * <p>本机服务、无需鉴权、不生成任何图片——分级自检里唯一「零成本且非纯静态」
     * 的一档。</p>
     */
    @Override
    public PreparedImageRequest probeRequest(ModelsConfig.ModelDefinition definition,
                                             ProvidersConfig.ProviderConfig provider) {
        return PreparedImageRequest.builder(
                AdapterSupport.joinUrl(provider.getApiBase(), "/options"), "GET").build();
    }

    @Override
    protected ImageGenerationResult parse(String text,
                                          ModelsConfig.ModelDefinition definition,
                                          ProvidersConfig.ProviderConfig provider) throws IOException {
        JsonNode node = AdapterSupport.MAPPER.readTree(text);
        List<ImageGenerationResult.ImageOutput> images = new ArrayList<>();
        for (JsonNode image : node.path("images")) {
            String data = image.asText();
            // WebUI 返回裸 base64（也可能带 data: 前缀，取决于版本）
            if (data.startsWith("data:")) {
                int comma = data.indexOf(',');
                String mime = data.substring(5, comma > 0 ? comma : data.length())
                        .replace(";base64", "");
                images.add(new ImageGenerationResult.ImageOutput(mime,
                        comma > 0 ? data.substring(comma + 1) : data));
            } else {
                images.add(new ImageGenerationResult.ImageOutput("image/png", data));
            }
        }
        if (images.isEmpty()) {
            throw new IOException("SD WebUI 响应中未包含图片: " + AdapterSupport.preview(text));
        }
        return new ImageGenerationResult(images, definition.getModel(), null);
    }
}
