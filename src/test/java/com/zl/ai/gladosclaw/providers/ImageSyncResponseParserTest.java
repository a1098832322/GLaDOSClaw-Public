package com.zl.ai.gladosclaw.providers;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 同步图片响应解析器（需求 §9.1/§9.2/§13.2）：
 * 只解析标准同步图片 JSON（b64_json / url），URL 下载交给受控下载器；
 * 普通文本、进度文案、Markdown 图片永远不进入这里。
 */
@DisplayName("ImageSyncResponseParser：同步图片 JSON 解析")
class ImageSyncResponseParserTest {

    /** 下载器桩：记录 URL 并返回固定输出。 */
    private static final class RecordingDownloader implements ImageSyncResponseParser.UrlImageDownloader {
        final List<String> urls = new java.util.ArrayList<>();

        @Override
        public ImageGenerationResult.ImageOutput download(String url) {
            urls.add(url);
            return new ImageGenerationResult.ImageOutput("image/png", "ZG93bmxvYWRlZA==");
        }
    }

    @Test
    @DisplayName("b64_json 项解析为图片输出，mime_type 缺省 image/png")
    void parsesBase64Items() throws IOException {
        RecordingDownloader downloader = new RecordingDownloader();
        List<ImageGenerationResult.ImageOutput> images = ImageSyncResponseParser.parse(
                "{\"data\":[{\"b64_json\":\"aGVsbG8=\", \"mime_type\":\"image/webp\"},"
                        + "{\"b64_json\":\"d29ybGQ=\"}]}",
                downloader);
        assertEquals(2, images.size());
        assertEquals("image/webp", images.get(0).getMimeType());
        assertEquals("aGVsbG8=", images.get(0).getBase64Data());
        assertEquals("image/png", images.get(1).getMimeType());
        assertTrue(downloader.urls.isEmpty(), "b64 项不应触发下载");
    }

    @Test
    @DisplayName("url 项交给受控下载器取回（§9.3：可用性以受控 GET 为准）")
    void downloadsUrlItems() throws IOException {
        RecordingDownloader downloader = new RecordingDownloader();
        List<ImageGenerationResult.ImageOutput> images = ImageSyncResponseParser.parse(
                "{\"data\":[{\"url\":\"https://img.example.com/a.png\"}]}",
                downloader);
        assertEquals(1, images.size());
        assertEquals("ZG93bmxvYWRlZA==", images.get(0).getBase64Data());
        assertEquals(List.of("https://img.example.com/a.png"), downloader.urls);
    }

    @Test
    @DisplayName("空 data / 非法 JSON / 缺字段的项都抛出异常，错误只带脱敏摘录")
    void rejectsInvalidResponses() {
        RecordingDownloader downloader = new RecordingDownloader();
        assertThrows(IOException.class, () -> ImageSyncResponseParser.parse(
                "{\"data\":[]}", downloader));
        assertThrows(IOException.class, () -> ImageSyncResponseParser.parse(
                "not json at all", downloader));
        // 供应商返回普通文本/进度文案 + Markdown URL：不是标准图片响应，必须失败（§13.2.8）
        IOException text = assertThrows(IOException.class, () -> ImageSyncResponseParser.parse(
                "Progressing... 1% 2% 100%\n![image](https://img.example.com/a.png)", downloader));
        assertTrue(text.getMessage().contains("生图响应"));
        IOException missing = assertThrows(IOException.class, () -> ImageSyncResponseParser.parse(
                "{\"data\":[{\"revised_prompt\":\"一只猫\"}]}", downloader));
        assertTrue(missing.getMessage().contains("b64_json/url"));
    }
}
