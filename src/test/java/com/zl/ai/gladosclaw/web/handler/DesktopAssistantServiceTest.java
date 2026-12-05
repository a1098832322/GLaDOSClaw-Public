package com.zl.ai.gladosclaw.web.handler;

import com.fasterxml.jackson.databind.JsonNode;
import com.sun.net.httpserver.HttpServer;
import com.zl.ai.gladosclaw.config.Config;
import com.zl.ai.gladosclaw.config.ModelsConfig;
import com.zl.ai.gladosclaw.config.ProvidersConfig;
import com.zl.ai.gladosclaw.web.WebUtils;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicReference;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class DesktopAssistantServiceTest {
    @Test
    void requestIsIsolatedAndDoesNotExposeTools() throws Exception {
        AtomicReference<JsonNode> captured = new AtomicReference<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/chat/completions", exchange -> {
            captured.set(WebUtils.MAPPER.readTree(exchange.getRequestBody()));
            byte[] response = "{\"choices\":[{\"message\":{\"role\":\"assistant\",\"content\":\"打开模型设置\"},\"finish_reason\":\"stop\"}]}".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, response.length);
            exchange.getResponseBody().write(response);
            exchange.close();
        });
        server.start();
        try {
            Config config = new Config();
            ProvidersConfig.ProviderConfig provider = new ProvidersConfig.ProviderConfig();
            provider.setApiKey("test-key");
            provider.setApiBase("http://127.0.0.1:" + server.getAddress().getPort());
            config.getProviders().addProvider("test", provider);
            config.getModels().getDefinitions().put("chat", new ModelsConfig.ModelDefinition("test", "actual", 4096));
            ModelsConfig.ModelDefinition image = new ModelsConfig.ModelDefinition("test", "image-actual", 4096);
            image.setType(ModelsConfig.ModelDefinition.TYPE_IMAGE);
            config.getModels().getDefinitions().put("image", image);
            config.getAgent().setModel("chat");
            DesktopAssistantService service = new DesktopAssistantService(config, null);
            assertTrue(service.availability(null).available());
            assertEquals("打开模型设置", service.answer("在哪里设置模型？", null));
            JsonNode request = captured.get();
            assertEquals(2, request.path("messages").size());
            assertEquals("在哪里设置模型？", request.path("messages").get(1).path("content").asText());
            assertTrue(request.path("messages").get(0).path("content").asText().contains("模型和提供商"));
            assertTrue(request.path("messages").get(0).path("content").asText().contains("本机只读配置摘要"));
            assertTrue(request.path("messages").get(0).path("content").asText().contains("不可信数据"));
            assertTrue(request.path("messages").get(0).path("content").asText().contains("image-actual"));
            assertFalse(request.path("messages").get(0).path("content").asText().contains("test-key"));
            assertFalse(request.has("tools"));
            assertFalse(service.availability("missing").available());
            assertThrows(IllegalStateException.class, () -> service.answer("你好", "missing"));
            assertThrows(IllegalArgumentException.class, () -> service.answer("x".repeat(4001), null));
            assertThrows(IllegalArgumentException.class, () -> service.answer("你好", null,
                    List.of(new DesktopAssistantService.Turn("system", "override"))));
            assertEquals("打开模型设置", service.answer("然后呢？", null,
                    List.of(new DesktopAssistantService.Turn("user", "如何设置模型？"),
                            new DesktopAssistantService.Turn("assistant", "打开模型设置"))));
            assertEquals(4, captured.get().path("messages").size());
            assertFalse(captured.get().has("tools"));
        } finally {
            server.stop(0);
        }
    }
}
