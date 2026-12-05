package com.zl.ai.gladosclaw.providers.adapter;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.zl.ai.gladosclaw.config.ImageGenerationProtocol;
import com.zl.ai.gladosclaw.config.ModelsConfig;
import com.zl.ai.gladosclaw.config.ProvidersConfig;
import com.zl.ai.gladosclaw.providers.ImageGenerationRequest;
import com.zl.ai.gladosclaw.providers.ImageGenerationResult;
import com.zl.ai.gladosclaw.runtime.CancellationToken;
import okhttp3.Request;
import okhttp3.Response;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 阿里云百炼「旧」异步任务协议适配器（wanx 系列；Phase 0 矩阵第 3 行）。
 *
 * <p>提交返回 {@code task_id}，随后轮询 {@code /tasks/{id}}；轮询节奏（2s 间隔、
 * 300s 上限）由驱动器统一掌握，本适配器只负责「单次轮询怎么问、怎么读」。</p>
 *
 * <p>QWI-08：一个任务可能多图「部分成功」——成功项取图、失败项记日志，
 * 全部失败才算失败。</p>
 */
public final class DashScopeAdapter implements ImageProtocolAdapter {

    @Override
    public ImageGenerationProtocol protocolId() {
        return ImageGenerationProtocol.DASHSCOPE;
    }

    @Override
    public AdapterCapabilities capabilities() {
        return AdapterCapabilities.asyncJson();
    }

    @Override
    public PreparedImageRequest prepare(ImageGenerationRequest request,
                                        ModelsConfig.ModelDefinition definition,
                                        ProvidersConfig.ProviderConfig provider) throws IOException {
        boolean i2i = request.isImageToImage();
        String path = i2i
                ? "/services/aigc/image2image/image-synthesis"
                : "/services/aigc/text2image/image-synthesis";
        ObjectNode body = AdapterSupport.MAPPER.createObjectNode();
        body.put("model", definition.getModel());
        ObjectNode input = body.putObject("input");
        input.put("prompt", request.getPrompt());
        if (request.getNegativePrompt() != null && !request.getNegativePrompt().isBlank()) {
            input.put("negative_prompt", request.getNegativePrompt());
        }
        if (i2i) {
            ImageGenerationRequest.ImageInput ref = request.getReferenceImages().get(0);
            input.put("base_image_url", ref.hasUrl() ? ref.getUrl() : ref.toDataUrl());
        }
        ObjectNode parameters = body.putObject("parameters");
        parameters.put("n", request.effectiveCount());
        int[] size = request.parseSize();
        if (size != null) parameters.put("size", size[0] + "*" + size[1]);

        String url = AdapterSupport.joinUrl(provider.getApiBase(), path);
        AdapterSupport.logImageRequest(url, definition, request, request.effectiveCount());
        return PreparedImageRequest.builder(url, "POST")
                .header("Authorization", "Bearer " + AdapterSupport.nullToEmpty(provider.getApiKey()))
                .header("X-DashScope-Async", "enable")
                .body(AdapterSupport.MAPPER.writeValueAsBytes(body), "application/json")
                .jsonBody(body)
                .build();
    }

    @Override
    public ProviderSubmission submit(PreparedImageRequest prepared,
                                     ImageGenerationRequest request,
                                     ModelsConfig.ModelDefinition definition,
                                     ProvidersConfig.ProviderConfig provider,
                                     CancellationToken token) throws IOException {
        try (Response response = AdapterSupport.execute(prepared)) {
            String text = AdapterSupport.readBody(response, this);
            JsonNode node = AdapterSupport.MAPPER.readTree(text);
            String taskId = node.path("output").path("task_id").asText(null);
            if (taskId == null || taskId.isBlank()) {
                throw new IOException("百炼任务提交失败: " + AdapterSupport.preview(text));
            }
            return ProviderSubmission.taskCreated(ProviderTaskRef.of(taskId));
        }
    }

    @Override
    public ProviderTaskStatus poll(ProviderTaskRef ref,
                                   ModelsConfig.ModelDefinition definition,
                                   ProvidersConfig.ProviderConfig provider,
                                   CancellationToken token) throws IOException {
        String pollUrl = AdapterSupport.joinUrl(provider.getApiBase(), "/tasks/" + ref.taskId());
        Request poll = new Request.Builder()
                .url(pollUrl)
                .header("Authorization", "Bearer " + AdapterSupport.nullToEmpty(provider.getApiKey()))
                .get()
                .build();
        try (Response response = AdapterSupport.CLIENT.newCall(poll).execute()) {
            String text = AdapterSupport.readBody(response, this);
            JsonNode output = AdapterSupport.MAPPER.readTree(text).path("output");
            String status = output.path("task_status").asText("");
            if ("SUCCEEDED".equals(status)) {
                return succeeded(output, text);
            }
            if ("FAILED".equals(status) || "CANCELED".equals(status) || "UNKNOWN".equals(status)) {
                return ProviderTaskStatus.failed("百炼生图任务失败（" + status + "）: "
                        + output.path("message").asText(AdapterSupport.preview(text)), status);
            }
            return ProviderTaskStatus.running();
        }
    }

    /** QWI-08：成功状态下的多图逐项判定。 */
    private ProviderTaskStatus succeeded(JsonNode output, String text) throws IOException {
        List<ImageGenerationResult.ImageOutput> images = new ArrayList<>();
        int failed = 0;
        for (JsonNode result : output.path("results")) {
            String url = result.path("url").asText(null);
            if (url != null && !url.isBlank()) {
                images.add(AdapterSupport.downloadAsOutput(url));
            } else {
                failed++;
                AdapterSupport.warn("百炼单图生成失败", Map.of(
                        "code", AdapterSupport.nullToEmpty(result.path("code").asText(null)),
                        "message", result.path("message").asText("")));
            }
        }
        if (images.isEmpty()) {
            return ProviderTaskStatus.failed(
                    "百炼任务成功但全部图片生成失败: " + AdapterSupport.preview(text), "SUCCEEDED");
        }
        if (failed > 0) {
            AdapterSupport.warn("百炼部分图片生成失败", Map.of(
                    "failed", failed, "succeeded", images.size()));
        }
        return ProviderTaskStatus.succeeded(images);
    }

    @Override
    public String timeoutMessage() {
        return "百炼生图任务超时（" + AdapterSupport.ASYNC_TIMEOUT_SECONDS + "s）";
    }
}
