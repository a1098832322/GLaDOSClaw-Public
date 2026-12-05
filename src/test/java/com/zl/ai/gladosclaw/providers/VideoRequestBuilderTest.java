package com.zl.ai.gladosclaw.providers;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.zl.ai.gladosclaw.config.ModelsConfig;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 视频请求构建器（需求 VGI-02 / VGI-09~13）：6 类模型分类、语义媒体类型映射（D6）、
 * 素材组合校验（D5）与参数校验。
 */
@DisplayName("VideoRequestBuilder 视频请求构建测试")
class VideoRequestBuilderTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static ModelsConfig.ModelDefinition def(String model) {
        ModelsConfig.ModelDefinition d = new ModelsConfig.ModelDefinition("dashscope", model, 8192);
        d.setType(ModelsConfig.ModelDefinition.TYPE_VIDEO);
        return d;
    }

    private static VideoGenerationRequest req(String prompt) {
        return new VideoGenerationRequest(prompt);
    }

    // ==================== 模型分类（D1） ====================

    @Test
    @DisplayName("按模型前缀正确分类 6 类模型")
    void classifiesModels() throws Exception {
        assertEquals(VideoRequestBuilder.VideoModelKind.WAN3, VideoRequestBuilder.classify("wan3.0-video"));
        assertEquals(VideoRequestBuilder.VideoModelKind.WAN3, VideoRequestBuilder.classify("wan3.0-video-prime"));
        assertEquals(VideoRequestBuilder.VideoModelKind.HAPPYHORSE_T2V, VideoRequestBuilder.classify("happyhorse-1.1-t2v"));
        assertEquals(VideoRequestBuilder.VideoModelKind.HAPPYHORSE_I2V, VideoRequestBuilder.classify("happyhorse-1.0-i2v"));
        assertEquals(VideoRequestBuilder.VideoModelKind.HAPPYHORSE_R2V, VideoRequestBuilder.classify("happyhorse-1.1-r2v"));
        assertEquals(VideoRequestBuilder.VideoModelKind.HAPPYHORSE_VIDEO_EDIT, VideoRequestBuilder.classify("happyhorse-1.0-video-edit"));
        assertEquals(VideoRequestBuilder.VideoModelKind.MINIMAX, VideoRequestBuilder.classify("MiniMax/MiniMax-H3"));
        assertThrows(Exception.class, () -> VideoRequestBuilder.classify("gpt-4o"));
    }

    // ==================== 文生视频（t2v） ====================

    @Test
    @DisplayName("万相 3.0 文生视频构建 input.prompt + parameters")
    void buildsWan3T2v() throws Exception {
        VideoGenerationRequest r = req("一只猫在奔跑");
        r.setDuration(8);
        r.setResolution("720P");
        ObjectNode body = VideoRequestBuilder.buildSubmitBody(r, def("wan3.0-video"));

        assertEquals("wan3.0-video", body.path("model").asText());
        assertEquals("一只猫在奔跑", body.path("input").path("prompt").asText());
        assertFalse(body.path("input").has("media"), "文生视频不应有 media");
        assertEquals(8, body.path("parameters").path("duration").asInt());
        assertEquals("720P", body.path("parameters").path("resolution").asText());
    }

    @Test
    void wan3AcceptsThirtySecondsAndPassesItToProvider() throws Exception {
        VideoGenerationRequest r = req("视频");
        r.setDuration(30);
        ObjectNode body = VideoRequestBuilder.buildSubmitBody(r, def("wan3.0-video"));
        assertEquals(30, body.path("parameters").path("duration").asInt());
    }

    // ==================== 媒体类型映射（D6） ====================

    @Test
    @DisplayName("万相 3.0 首帧映射为 first_frame")
    void mapsWan3FirstFrame() throws Exception {
        VideoGenerationRequest r = req("首帧动画");
        r.setMedia(List.of(VideoGenerationRequest.VideoMedia.imageUrl(
                VideoGenerationRequest.MediaKind.FIRST_FRAME, "image/png", "https://x/a.png")));
        ObjectNode body = VideoRequestBuilder.buildSubmitBody(r, def("wan3.0-video"));

        JsonNode media = body.path("input").path("media");
        assertEquals(1, media.size());
        assertEquals("first_frame", media.get(0).path("type").asText());
        assertEquals("https://x/a.png", media.get(0).path("url").asText());
    }

    @Test
    @DisplayName("MiniMax 参考图/参考视频/参考音频映射为 image_url/feature/driving_audio")
    void mapsMiniMaxMediaWireTypes() throws Exception {
        VideoGenerationRequest r = req("参考这段画面生成");
        r.setDuration(5);
        r.setResolution("768P");
        r.setMedia(List.of(
                VideoGenerationRequest.VideoMedia.imageUrl(VideoGenerationRequest.MediaKind.REFERENCE_IMAGE, "image/png", "https://x/img.png"),
                VideoGenerationRequest.VideoMedia.imageUrl(VideoGenerationRequest.MediaKind.REFERENCE_VIDEO, "video/mp4", "https://x/v.mp4"),
                VideoGenerationRequest.VideoMedia.imageUrl(VideoGenerationRequest.MediaKind.REFERENCE_AUDIO, "audio/mp3", "https://x/a.mp3")));
        ObjectNode body = VideoRequestBuilder.buildSubmitBody(r, def("MiniMax/MiniMax-H3"));

        JsonNode media = body.path("input").path("media");
        assertEquals(3, media.size());
        assertEquals("image_url", media.get(0).path("type").asText());
        assertEquals("feature", media.get(1).path("type").asText());
        assertEquals("driving_audio", media.get(2).path("type").asText());
    }

    @Test
    @DisplayName("HappyHorse 视频编辑映射 video + reference_image")
    void mapsVideoEditMedia() throws Exception {
        VideoGenerationRequest r = req("换成油画风格");
        r.setMedia(List.of(
                VideoGenerationRequest.VideoMedia.imageUrl(VideoGenerationRequest.MediaKind.VIDEO, "video/mp4", "https://x/src.mp4"),
                VideoGenerationRequest.VideoMedia.imageUrl(VideoGenerationRequest.MediaKind.REFERENCE_IMAGE, "image/png", "https://x/style.png")));
        ObjectNode body = VideoRequestBuilder.buildSubmitBody(r, def("happyhorse-1.0-video-edit"));

        JsonNode media = body.path("input").path("media");
        assertEquals(2, media.size());
        assertEquals("video", media.get(0).path("type").asText());
        assertEquals("reference_image", media.get(1).path("type").asText());
    }

    // ==================== 素材组合校验（D5） ====================

    @Test
    @DisplayName("万相 3.0 首尾帧与参考图互斥被拦截")
    void rejectsWan3FrameWithReference() {
        VideoGenerationRequest r = req("混合素材");
        r.setMedia(List.of(
                VideoGenerationRequest.VideoMedia.imageUrl(VideoGenerationRequest.MediaKind.FIRST_FRAME, "image/png", "https://x/a.png"),
                VideoGenerationRequest.VideoMedia.imageUrl(VideoGenerationRequest.MediaKind.REFERENCE_IMAGE, "image/png", "https://x/b.png")));
        Exception e = assertThrows(Exception.class,
                () -> VideoRequestBuilder.buildSubmitBody(r, def("wan3.0-video")));
        assertTrue(e.getMessage().contains("互斥"));
    }

    @Test
    @DisplayName("MiniMax 图生与多模态参考生互斥被拦截")
    void rejectsMiniMaxFrameWithReference() {
        VideoGenerationRequest r = req("混合");
        r.setDuration(5);
        r.setResolution("2K");
        r.setMedia(List.of(
                VideoGenerationRequest.VideoMedia.imageUrl(VideoGenerationRequest.MediaKind.FIRST_FRAME, "image/png", "https://x/a.png"),
                VideoGenerationRequest.VideoMedia.imageUrl(VideoGenerationRequest.MediaKind.REFERENCE_IMAGE, "image/png", "https://x/b.png")));
        Exception e = assertThrows(Exception.class,
                () -> VideoRequestBuilder.buildSubmitBody(r, def("MiniMax/MiniMax-H3")));
        assertTrue(e.getMessage().contains("互斥"));
    }

    @Test
    @DisplayName("HappyHorse 图生视频必须恰好一张首帧")
    void rejectsHappyHorseI2vWrongFrameCount() {
        VideoGenerationRequest zero = req("无首帧");
        assertThrows(Exception.class,
                () -> VideoRequestBuilder.buildSubmitBody(zero, def("happyhorse-1.0-i2v")));

        VideoGenerationRequest two = req("两张首帧");
        two.setMedia(List.of(
                VideoGenerationRequest.VideoMedia.imageUrl(VideoGenerationRequest.MediaKind.FIRST_FRAME, "image/png", "https://x/a.png"),
                VideoGenerationRequest.VideoMedia.imageUrl(VideoGenerationRequest.MediaKind.FIRST_FRAME, "image/png", "https://x/b.png")));
        assertThrows(Exception.class,
                () -> VideoRequestBuilder.buildSubmitBody(two, def("happyhorse-1.0-i2v")));
    }

    @Test
    @DisplayName("HappyHorse 视频编辑必须恰好一段源视频")
    void rejectsVideoEditWithoutSourceVideo() {
        VideoGenerationRequest r = req("无源视频");
        r.setMedia(List.of(VideoGenerationRequest.VideoMedia.imageUrl(
                VideoGenerationRequest.MediaKind.REFERENCE_IMAGE, "image/png", "https://x/a.png")));
        assertThrows(Exception.class,
                () -> VideoRequestBuilder.buildSubmitBody(r, def("happyhorse-1.0-video-edit")));
    }

    // ==================== 参数校验（VGI-13） ====================

    @Test
    @DisplayName("MiniMax 必填 resolution 与 duration，缺失被拦截")
    void rejectsMiniMaxMissingRequired() {
        VideoGenerationRequest r = req("文生视频");
        r.setResolution("768P");
        // 缺 duration
        Exception e1 = assertThrows(Exception.class,
                () -> VideoRequestBuilder.buildSubmitBody(r, def("MiniMax/MiniMax-H3")));
        assertTrue(e1.getMessage().contains("duration"));

        r.setDuration(5);
        r.setResolution(null);
        Exception e2 = assertThrows(Exception.class,
                () -> VideoRequestBuilder.buildSubmitBody(r, def("MiniMax/MiniMax-H3")));
        assertTrue(e2.getMessage().contains("resolution"));
    }

    @Test
    @DisplayName("MiniMax 文生视频 ratio 不能为 adaptive")
    void rejectsMiniMaxAdaptiveRatio() {
        VideoGenerationRequest r = req("文生视频");
        r.setDuration(5);
        r.setResolution("768P");
        r.setRatio("adaptive");
        Exception e = assertThrows(Exception.class,
                () -> VideoRequestBuilder.buildSubmitBody(r, def("MiniMax/MiniMax-H3")));
        assertTrue(e.getMessage().contains("adaptive"));
    }

    @Test
    @DisplayName("HappyHorse 图生视频不发送 ratio（宽高比跟随首帧）")
    void happyHorseI2vHasNoRatio() throws Exception {
        VideoGenerationRequest r = req("动起来");
        r.setRatio("16:9");
        r.setMedia(List.of(VideoGenerationRequest.VideoMedia.imageUrl(
                VideoGenerationRequest.MediaKind.FIRST_FRAME, "image/png", "https://x/a.png")));
        ObjectNode body = VideoRequestBuilder.buildSubmitBody(r, def("happyhorse-1.0-i2v"));
        assertFalse(body.path("parameters").has("ratio"), "i2v 不应发送 ratio");
    }

    @Test
    @DisplayName("空提示词被拒绝")
    void rejectsBlankPrompt() {
        assertThrows(Exception.class,
                () -> VideoRequestBuilder.buildSubmitBody(req("  "), def("wan3.0-video")));
    }
}
