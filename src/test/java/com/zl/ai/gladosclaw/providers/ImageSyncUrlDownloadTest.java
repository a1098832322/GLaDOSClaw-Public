package com.zl.ai.gladosclaw.providers;

import com.sun.net.httpserver.HttpServer;
import com.zl.ai.gladosclaw.config.ImageGenerationProtocol;
import com.zl.ai.gladosclaw.config.ModelsConfig;
import com.zl.ai.gladosclaw.config.ProvidersConfig;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 同步 url 形态响应的受控下载（需求 §13.2 场景 2/3/4/6/7 与 §9.3）：
 * URL GET 成功、HEAD 404 但 GET 成功、HTML 冒充图片、MIME 与魔数不一致。
 */
@DisplayName("同步图片 url 响应：受控 GET 与魔数嗅探")
class ImageSyncUrlDownloadTest {

    private static final String TINY_PNG_B64 =
            "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mNkYPhfDwAChwGA60e6kgAAAABJRU5ErkJggg==";

    private HttpServer server;

    @BeforeEach
    void setUp() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.start();
    }

    @AfterEach
    void tearDown() {
        if (server != null) server.stop(0);
    }

    private String base() {
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    private ImageGenerationResult generateWithUrl(String imagePath) throws Exception {
        server.createContext("/v1/images/generations", exchange -> {
            byte[] body = ("{\"data\":[{\"url\":\"" + base() + imagePath + "\"}]}")
                    .getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        ProvidersConfig.ProviderConfig provider = new ProvidersConfig.ProviderConfig();
        provider.setApiBase(base() + "/v1");
        ModelsConfig.ModelDefinition definition = new ModelsConfig.ModelDefinition("p", "m", null);
        definition.setType(ModelsConfig.ModelDefinition.TYPE_IMAGE);
        definition.setImageProtocol(ImageGenerationProtocol.OPENAI_IMAGES);
        return ImageRequestBuilder.generate(new ImageGenerationRequest("画一只猫"), definition, provider);
    }

    @Test
    @DisplayName("url GET 成功 → 图片字节进入统一结果（§13.2.3）")
    void urlGetSucceeds() throws Exception {
        byte[] png = java.util.Base64.getDecoder().decode(TINY_PNG_B64);
        server.createContext("/img/ok.png", exchange -> {
            exchange.getResponseHeaders().add("Content-Type", "image/png");
            exchange.sendResponseHeaders(200, png.length);
            exchange.getResponseBody().write(png);
            exchange.close();
        });
        ImageGenerationResult result = generateWithUrl("/img/ok.png");
        assertEquals(1, result.getImages().size());
        assertEquals("image/png", result.getImages().get(0).getMimeType());
        assertEquals(TINY_PNG_B64, result.getImages().get(0).getBase64Data());
    }

    @Test
    @DisplayName("HEAD 404 但 GET 成功 → 不得误判失败（适配器只使用受控 GET，§9.3/§13.2.4）")
    void headNotFoundButGetSucceeds() throws Exception {
        byte[] png = java.util.Base64.getDecoder().decode(TINY_PNG_B64);
        server.createContext("/img/head-mismatch.png", exchange -> {
            if ("HEAD".equalsIgnoreCase(exchange.getRequestMethod())) {
                // 某些网关对 HEAD 返回 404，但实际 GET 可用（需求 §9.3 明确的场景）
                exchange.sendResponseHeaders(404, -1);
                exchange.close();
                return;
            }
            exchange.getResponseHeaders().add("Content-Type", "image/png");
            exchange.sendResponseHeaders(200, png.length);
            exchange.getResponseBody().write(png);
            exchange.close();
        });
        ImageGenerationResult result = generateWithUrl("/img/head-mismatch.png");
        assertEquals(1, result.getImages().size(), "HEAD 404 不构成失败依据");
    }

    @Test
    @DisplayName("HTML 冒充图片 → 下载期魔数嗅探即失败（§13.2.6）")
    void htmlMasqueradingFails() {
        server.createContext("/img/fake.png", exchange -> {
            byte[] body = "<html><body>not an image</body></html>"
                    .getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "text/html");
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        IOException failure = assertThrows(IOException.class, () -> generateWithUrl("/img/fake.png"));
        assertTrue(failure.getMessage().contains("格式不符"), failure.getMessage());
    }

    @Test
    @DisplayName("MIME 与魔数不一致 → 下载期即失败（§13.2.7）")
    void mimeMagicMismatchFails() {
        server.createContext("/img/mismatch.png", exchange -> {
            byte[] body = "<html><body>not an image</body></html>"
                    .getBytes(StandardCharsets.UTF_8);
            // Content-Type 谎报为 image/png，内容仍是 HTML
            exchange.getResponseHeaders().add("Content-Type", "image/png");
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        IOException failure = assertThrows(IOException.class, () -> generateWithUrl("/img/mismatch.png"));
        assertTrue(failure.getMessage().contains("格式不符"), failure.getMessage());
    }
}
