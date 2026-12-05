package com.zl.ai.gladosclaw.providers.media;

import com.zl.ai.gladosclaw.config.ModelsConfig;
import com.zl.ai.gladosclaw.providers.*;

/** Apply the bound contract before delegating to existing protocol executors. */
public final class BuiltinMediaOptions {
    private BuiltinMediaOptions() {}

    public static ImageGenerationRequest image(ImageGenerationRequest source, ModelsConfig.ModelDefinition model) {
        requireDeclaredOptions(source.getOptions(), model);
        if (model.getMediaAdapter() == null || model.usesCustomMediaAdapter()) return source;
        var input = MediaAdapterInputs.validate(model.getMediaAdapter().selected(), MediaAdapterInputs.image(source));
        var request = new ImageGenerationRequest(source.getPrompt());
        request.setModelName(source.getModelName()); request.setReferenceImages(source.getReferenceImages()); request.setMaskImage(source.getMaskImage());
        if (input.hasNonNull("count")) request.setCount(input.get("count").intValue());
        if (model.getSafeImageProtocol() == com.zl.ai.gladosclaw.config.ImageGenerationProtocol.COMFYUI
                && source.isImageToImage() && Integer.valueOf(1).equals(request.getCount())) request.setCount(null);
        if (input.hasNonNull("size")) request.setSize(input.get("size").asText());
        if (input.hasNonNull("negativePrompt")) request.setNegativePrompt(input.get("negativePrompt").asText());
        if (input.hasNonNull("seed")) request.setSeed(input.get("seed").longValue());
        if (input.hasNonNull("watermark")) request.setWatermark(input.get("watermark").booleanValue());
        if (input.hasNonNull("promptExtend")) request.setPromptExtend(input.get("promptExtend").booleanValue());
        if (input.hasNonNull("promptExtendMode")) request.setPromptExtendMode(input.get("promptExtendMode").asText());
        if (input.hasNonNull("enableThinking")) request.setEnableThinking(input.get("enableThinking").booleanValue());
        return request;
    }

    public static VideoGenerationRequest video(VideoGenerationRequest source, ModelsConfig.ModelDefinition model) {
        requireDeclaredOptions(source.getOptions(), model);
        if (model.getMediaAdapter() == null || model.usesCustomMediaAdapter()) return source;
        var input = MediaAdapterInputs.validate(model.getMediaAdapter().selected(), MediaAdapterInputs.video(source));
        var request = new VideoGenerationRequest(source.getPrompt()); request.setModelName(source.getModelName()); request.setMedia(source.getMedia());
        if (input.hasNonNull("duration")) request.setDuration(input.get("duration").intValue());
        if (input.hasNonNull("resolution")) request.setResolution(input.get("resolution").asText());
        if (input.hasNonNull("ratio")) request.setRatio(input.get("ratio").asText());
        if (input.hasNonNull("seed")) request.setSeed(input.get("seed").longValue());
        if (input.hasNonNull("watermark")) request.setWatermark(input.get("watermark").booleanValue());
        if (input.hasNonNull("audio")) request.setAudio(input.get("audio").booleanValue());
        if (input.hasNonNull("promptExtend")) request.setPromptExtend(input.get("promptExtend").booleanValue());
        return request;
    }

    private static void requireDeclaredOptions(java.util.Map<String, Object> options, ModelsConfig.ModelDefinition model) {
        if (model.getMediaAdapter() == null && options != null && !options.isEmpty())
            throw new IllegalArgumentException("该模型未绑定适配包，不支持扩展参数 options");
    }
}
