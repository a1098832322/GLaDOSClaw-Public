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
 * Google Gemini {@code generateContent} 协议适配器（Phase 0 矩阵第 5 行）。
 *
 * <p>三个与 OpenAI 形态不同的硬事实：</p>
 * <ul>
 *   <li>鉴权用 {@code x-goog-api-key} 头，<b>不是</b> {@code Authorization: Bearer}；</li>
 *   <li>端点把模型名编进路径：{@code /models/{model}:generateContent}；</li>
 *   <li>既没有 {@code n} 也没有 {@code size}，张数与尺寸由模型自行决定，
 *       参考图以 {@code inline_data}（base64）追加在文本之后。</li>
 * </ul>
 */
public final class GoogleGenerateContentAdapter extends AbstractSyncImageAdapter {

    @Override
    public ImageGenerationProtocol protocolId() {
        return ImageGenerationProtocol.GOOGLE_GENERATE_CONTENT;
    }

    /**
     * 构造 {@code generateContent} 请求体：{@code contents[0].parts}（先文本后参考图）
     * + {@code generationConfig.responseModalities}。
     *
     * <p>同步适配器与声明式异步引擎共用这一份体：RightCode 等 Gemini 中转站要求
     * 文生图与带参考图编辑走<b>同一个</b> {@code generateContent} 端点，异步字段
     * {@code async:true} 由引擎在其上注入，参考图结构与同步完全一致。</p>
     */
    public static ObjectNode buildBody(ImageGenerationRequest request) throws IOException {
        ObjectNode body = AdapterSupport.MAPPER.createObjectNode();
        ObjectNode content = body.putArray("contents").addObject();
        content.put("role", "user");
        ArrayNode parts = content.putArray("parts");
        parts.addObject().put("text", request.getPrompt());
        for (ImageGenerationRequest.ImageInput image : request.getReferenceImages()) {
            ObjectNode inline = parts.addObject().putObject("inline_data");
            inline.put("mime_type", AdapterSupport.imageMimeType(image));
            inline.put("data", AdapterSupport.resolveImageBase64(image));
        }
        body.putObject("generationConfig")
                .putArray("responseModalities")
                .add("TEXT")
                .add("IMAGE");
        return body;
    }

    @Override
    public PreparedImageRequest prepare(ImageGenerationRequest request,
                                        ModelsConfig.ModelDefinition definition,
                                        ProvidersConfig.ProviderConfig provider) throws IOException {
        ObjectNode body = buildBody(request);

        String url = AdapterSupport.joinUrl(provider.getApiBase(),
                "/models/" + definition.getModel() + ":generateContent");
        AdapterSupport.logImageRequest(url, definition, request, request.effectiveCount());
        return PreparedImageRequest.builder(url, "POST")
                // Google 原生端点用 x-goog-api-key，不用 Bearer
                .header("x-goog-api-key", AdapterSupport.nullToEmpty(provider.getApiKey()))
                .body(AdapterSupport.MAPPER.writeValueAsBytes(body), "application/json")
                .jsonBody(body)
                .build();
    }

    @Override
    protected ImageGenerationResult parse(String text,
                                          ModelsConfig.ModelDefinition definition,
                                          ProvidersConfig.ProviderConfig provider) throws IOException {
        JsonNode node = AdapterSupport.MAPPER.readTree(text);
        List<ImageGenerationResult.ImageOutput> images = new ArrayList<>();
        for (JsonNode part : node.path("candidates").path(0).path("content").path("parts")) {
            JsonNode inline = part.path("inline_data");
            if (inline.isObject() && inline.path("data").asText(null) != null) {
                images.add(new ImageGenerationResult.ImageOutput(
                        inline.path("mime_type").asText("image/png"),
                        inline.path("data").asText()));
            }
        }
        if (images.isEmpty()) {
            throw new IOException("Gemini 响应中未包含图片: " + AdapterSupport.preview(text));
        }
        return new ImageGenerationResult(images, definition.getModel(), null);
    }
}
