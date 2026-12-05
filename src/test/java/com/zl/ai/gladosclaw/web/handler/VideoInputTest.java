package com.zl.ai.gladosclaw.web.handler;

import com.zl.ai.gladosclaw.config.ModelsConfig;
import com.zl.ai.gladosclaw.providers.VideoGenerationRequest;
import com.zl.ai.gladosclaw.providers.VideoInputSupport;
import com.zl.ai.gladosclaw.providers.VideoRequestBuilder;
import org.junit.jupiter.api.Test;

import java.util.Base64;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class VideoInputTest {
    private static final String VIDEO = "data:video/mp4;base64," + Base64.getEncoder().encodeToString(
            new byte[]{0, 0, 0, 24, 'f', 't', 'y', 'p', 'i', 's', 'o', 'm'});

    private static ModelsConfig.ModelDefinition model(String name, String... capabilities) {
        var model = new ModelsConfig.ModelDefinition("p", name, 1000);
        model.setType(ModelsConfig.ModelDefinition.TYPE_VIDEO);
        model.setVideoCapabilities(List.of(capabilities));
        return model;
    }

    @Test void supportRequiresVideoCapabilityAndKnownReferenceProtocol() {
        assertEquals("none", VideoInputSupport.mode(model("wan3.0-video", "i2v")));
        assertEquals("reference", VideoInputSupport.mode(model("wan3.0-video", "r2v")));
        assertEquals("reference", VideoInputSupport.mode(model("MiniMax/H3", "r2v")));
        assertEquals("reference", VideoInputSupport.mode(model("MiniMax/H3", "r2v", "video_edit")));
        assertEquals("none", VideoInputSupport.mode(model("MiniMax/H3", "video_edit")));
        assertEquals("none", VideoInputSupport.mode(model("unknown", "video_edit")));
        assertEquals("none", VideoInputSupport.mode(model("happyhorse-1.1-r2v", "r2v")));
        assertEquals("edit", VideoInputSupport.mode(model("happyhorse-1.0-video-edit", "video_edit")));
    }

    @Test void validatedInputReachesProviderWithCorrectSemantic() throws Exception {
        var media = VideoTaskHandler.parseVideoData(VIDEO, "reference");
        var request = new VideoGenerationRequest("视频");
        request.setMedia(List.of(media));
        assertEquals("r2v", request.capability());
        var body = VideoRequestBuilder.buildSubmitBody(request, model("wan3.0-video", "r2v"));
        assertEquals("reference_video", body.path("input").path("media").get(0).path("type").asText());
        assertEquals(VIDEO, body.path("input").path("media").get(0).path("url").asText());
        request.setMedia(List.of(VideoTaskHandler.parseVideoData(VIDEO, "edit")));
        assertEquals("video_edit", request.capability());
        body = VideoRequestBuilder.buildSubmitBody(request, model("happyhorse-1.0-video-edit", "video_edit"));
        assertEquals("video", body.path("input").path("media").get(0).path("type").asText());
    }

    @Test void rejectsInvalidOrMislabeledVideo() {
        assertThrows(IllegalArgumentException.class, () -> VideoTaskHandler.parseVideoData("data:video/webm;base64,AAAA", "edit"));
        assertThrows(IllegalArgumentException.class, () -> VideoTaskHandler.parseVideoData("data:video/mp4;base64,@@@@", "edit"));
        assertThrows(IllegalArgumentException.class, () -> VideoTaskHandler.parseVideoData("data:video/mp4;base64,YWJj", "edit"));
    }
}
