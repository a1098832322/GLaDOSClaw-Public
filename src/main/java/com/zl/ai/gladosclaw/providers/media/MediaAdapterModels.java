package com.zl.ai.gladosclaw.providers.media;

import com.zl.ai.gladosclaw.config.*;

/** Projects one bound operation into legacy model fields consumed by existing callers. */
public final class MediaAdapterModels {
    private MediaAdapterModels() {}
    public static void apply(ModelsConfig.ModelDefinition model, MediaAdapterBinding binding) {
        var op = binding.selected();
        model.setMediaAdapter(MediaAdapterCatalog.copy(binding, MediaAdapterBinding.class));
        model.setImageExecution(null); model.setVideoExecution(null); model.setImageParameterSchema(null);
        model.setImageCapabilities(java.util.List.of()); model.setVideoCapabilities(java.util.List.of());
        model.setImageProtocol(ImageGenerationProtocol.NONE); model.setVideoProtocol(VideoGenerationProtocol.NONE);
        if ("image".equals(op.getMediaType())) {
            model.setImageCapabilities(op.getTasks());
            model.setImageProtocol(binding.custom() ? ImageGenerationProtocol.MEDIA_ADAPTER : ImageGenerationProtocol.fromJson(op.getProtocol()));
        } else {
            model.setVideoCapabilities(op.getTasks());
            model.setVideoProtocol(binding.custom() ? VideoGenerationProtocol.MEDIA_ADAPTER : VideoGenerationProtocol.fromJson(op.getProtocol()));
            if (!binding.custom()) {
                try (var stream = MediaAdapterModels.class.getResourceAsStream("/media-adapters/dashscope-video-execution.json")) {
                    model.setVideoExecution(MediaAdapterCatalog.JSON.readValue(stream, ImageExecutionConfig.class));
                } catch (Exception e) { throw new IllegalStateException("内置视频适配配置缺失", e); }
            }
        }
    }
}
