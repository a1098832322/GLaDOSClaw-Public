package com.zl.ai.gladosclaw.providers.adapter;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.zl.ai.gladosclaw.config.ImageGenerationProtocol;
import com.zl.ai.gladosclaw.config.ModelsConfig;
import com.zl.ai.gladosclaw.config.ProvidersConfig;
import com.zl.ai.gladosclaw.providers.ImageGenerationRequest;
import com.zl.ai.gladosclaw.providers.ImageGenerationResult;

import java.io.IOException;
import java.util.List;

/**
 * 阿里云百炼新版多模态协议适配器（qwen-image 全系 / wan2.6；Phase 0 矩阵第 4 行）。
 *
 * <p>同步返回：{@code POST {apiBase}/services/aigc/multimodal-generation/generation}，
 * 请求体与响应体编解码全部复用 {@link QwenImageProtocol}（同一份实现也被声明式异步
 * 任务引擎当作基础提交体使用，见需求 §6.1）。</p>
 *
 * <p>错误映射（QWI-22）覆写默认文案：百炼给的是结构化 {@code {code,message}}，
 * 必须翻成人话而不是把原始 JSON 丢给用户。</p>
 */
public final class DashScopeMmAdapter extends AbstractSyncImageAdapter {

    private static final String PATH = "/services/aigc/multimodal-generation/generation";

    @Override
    public ImageGenerationProtocol protocolId() {
        return ImageGenerationProtocol.DASHSCOPE_MM;
    }

    @Override
    public PreparedImageRequest prepare(ImageGenerationRequest request,
                                        ModelsConfig.ModelDefinition definition,
                                        ProvidersConfig.ProviderConfig provider) throws IOException {
        ObjectNode body = QwenImageProtocol.buildBody(request, definition);
        String url = AdapterSupport.joinUrl(provider.getApiBase(), PATH);
        AdapterSupport.logImageRequest(url, definition, request, request.effectiveCount());
        return PreparedImageRequest.builder(url, "POST")
                .header("Authorization", "Bearer " + AdapterSupport.nullToEmpty(provider.getApiKey()))
                .body(AdapterSupport.MAPPER.writeValueAsBytes(body), "application/json")
                .jsonBody(body)
                .build();
    }

    @Override
    protected ImageGenerationResult parse(String text,
                                          ModelsConfig.ModelDefinition definition,
                                          ProvidersConfig.ProviderConfig provider) throws IOException {
        JsonNode node = AdapterSupport.MAPPER.readTree(text);
        List<ImageGenerationResult.ImageOutput> images = QwenImageProtocol.parseResponse(node);
        if (images.isEmpty()) {
            throw new IOException("百炼响应中未包含图片: " + AdapterSupport.preview(text));
        }
        QwenImageProtocol.logUsage(node);
        return new ImageGenerationResult(images, definition.getModel(), null);
    }

    @Override
    public ProviderError mapError(int httpStatus, String body, Throwable cause) {
        JsonNode node = null;
        try {
            node = AdapterSupport.MAPPER.readTree(body);
        } catch (IOException ignored) {
            // 非 JSON 错误体：退回脱敏摘录
        }
        String detail = node == null ? AdapterSupport.preview(body) : QwenImageProtocol.errorMessage(node, body);
        return new ProviderError(String.valueOf(httpStatus),
                "百炼生图失败（HTTP " + httpStatus + "）: " + detail, false);
    }
}
