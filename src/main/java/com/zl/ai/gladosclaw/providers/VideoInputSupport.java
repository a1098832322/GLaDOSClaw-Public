package com.zl.ai.gladosclaw.providers;

import com.zl.ai.gladosclaw.config.ModelsConfig;

/** Determines which video input semantic is supported by the configured model. */
public final class VideoInputSupport {
    private VideoInputSupport() {}

    public static String mode(ModelsConfig.ModelDefinition model) {
        if (model == null || !model.isVideoCapable() || model.getVideoCapabilities() == null) return "none";
        if (model.getMediaAdapter() != null) {
            var inputs = model.getMediaAdapter().selected().getInputs();
            if (inputs.containsKey("video") && inputs.get("video").getMax() > 0) return "edit";
            if (inputs.containsKey("referenceVideo") && inputs.get("referenceVideo").getMax() > 0) return "reference";
            return "none";
        }
        var caps = model.getVideoCapabilities();
        String name = model.getModel() == null ? "" : model.getModel().trim();
        if (name.startsWith("wan3.0-video")) {
            if (caps.contains("video_edit")) return "edit";
            if (caps.contains("r2v")) return "reference";
        } else if (name.startsWith("MiniMax")) {
            if (caps.contains("r2v")) return "reference";
        } else if (name.contains("video-edit") && caps.contains("video_edit")) return "edit";
        return "none";
    }
}
