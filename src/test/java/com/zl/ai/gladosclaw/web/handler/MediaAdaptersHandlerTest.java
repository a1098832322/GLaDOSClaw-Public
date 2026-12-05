package com.zl.ai.gladosclaw.web.handler;

import com.sun.net.httpserver.HttpServer;
import com.zl.ai.gladosclaw.config.*;
import com.zl.ai.gladosclaw.web.*;
import com.zl.ai.gladosclaw.web.session.AuthSessionStore;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import java.net.*;
import java.net.http.*;
import java.nio.file.Path;
import static org.junit.jupiter.api.Assertions.*;

class MediaAdaptersHandlerTest {
    @TempDir Path workspace;
    @TempDir Path home;
    String previousHome, base;
    Config config;
    HttpServer server;
    HttpClient client = HttpClient.newHttpClient();
    static final String PACK = """
        {"id":"test-http","name":"Generic API","version":"1.0.0","kind":"http","operations":{"generate":{
          "mediaType":"image","tasks":["t2i"],"parameters":{"prompt":{"required":true}},
          "submit":{"id":"submit","path":"/generate","body":{"model":"${model}","prompt":"${input.prompt}"}},"outputsPath":"$.images"}}}
        """;
    @BeforeEach void setup() throws Exception {
        previousHome = System.getProperty("user.home"); System.setProperty("user.home", home.toString());
        config = Config.defaultConfig(); config.getAgent().setWorkspace(workspace.toString());
        var provider = new ProvidersConfig.ProviderConfig("http://127.0.0.1:1"); provider.setApiKey("secret");
        config.getProviders().addProvider("custom", provider);
        var security = new SecurityMiddleware(config, new AuthSessionStore(3600000, 3600000));
        var providers = new ProvidersHandler(config, security, null);
        var models = new ModelsHandler(config, security, providers, null);
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/models", models::handle); server.createContext("/api/providers", providers::handle);
        server.start(); base = "http://127.0.0.1:" + server.getAddress().getPort();
    }
    @AfterEach void cleanup() { server.stop(0); System.setProperty("user.home", previousHome); }
    HttpResponse<String> send(String method, String path, String body) throws Exception {
        return client.send(HttpRequest.newBuilder(URI.create(base + path)).header("Content-Type", "application/json")
                .method(method, body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(body)).build(), HttpResponse.BodyHandlers.ofString());
    }
    void addModel() throws Exception {
        var response = send("POST", "/api/models", """
            {"name":"image-alias","model":"any-reseller-id","provider":"custom","type":"image","mediaAdapter":{"id":"test-http","operation":"generate"},"costPerImage":0.1}
            """);
        assertEquals(201, response.statusCode(), response.body());
    }
    @Test void importBindProviderDefaultAndReloadShareTheSameContract() throws Exception {
        assertEquals(200, send("POST", "/api/models/media-adapters/validate", PACK).statusCode());
        assertEquals(201, send("POST", "/api/models/media-adapters", PACK).statusCode());
        assertEquals(200, send("PUT", "/api/providers/custom", "{\"mediaAdapterId\":\"test-http\"}").statusCode());
        assertEquals("test-http", config.getProviders().getByName("custom").getMediaAdapterId());
        addModel();
        var definition = config.getModels().getDefinitions().get("image-alias");
        assertTrue(definition.usesCustomMediaAdapter()); assertEquals(0.1, definition.getCostPerImage());
        assertEquals("1.0.0", definition.getMediaAdapter().getSnapshot().getVersion());
        var restored = ConfigLoader.load(ConfigLoader.getConfigPath());
        assertEquals("test-http", restored.getProviders().getByName("custom").getMediaAdapterId());
        assertTrue(restored.getModels().getDefinitions().get("image-alias").usesCustomMediaAdapter());
        assertEquals(400, send("DELETE", "/api/models/media-adapters/test-http", null).statusCode());
        assertTrue(send("GET", "/api/models/media-adapters/test-http", null).body().contains("Generic API"));
        var probe = send("POST", "/api/models/image-alias/probe", "{}");
        assertEquals(200, probe.statusCode());
        var result = WebUtils.MAPPER.readTree(probe.body());
        assertTrue(result.path("ok").asBoolean()); assertEquals("configuration", result.path("checkMode").asText());
        assertFalse(result.path("networkSent").asBoolean()); assertFalse(probe.body().contains("secret"));
    }
    @Test void packageUpdatesRemainPinnedUntilExplicitRefreshAndRejectedEditsAreAtomic() throws Exception {
        assertEquals(201, send("POST", "/api/models/media-adapters", PACK).statusCode()); addModel();
        String newer = PACK.replace("1.0.0", "1.1.0").replace("/generate", "/v2/generate");
        assertEquals(400, send("POST", "/api/models/media-adapters", PACK.replace("/generate", "/changed")).statusCode());
        assertEquals(201, send("POST", "/api/models/media-adapters", newer).statusCode());
        assertEquals(200, send("PUT", "/api/models/image-alias", "{\"description\":\"new title\"}").statusCode());
        assertEquals("1.0.0", config.getModels().getDefinitions().get("image-alias").getMediaAdapter().getSnapshot().getVersion());
        var invalid = send("PUT", "/api/models/image-alias", "{\"description\":\"bad\",\"provider\":\"missing\",\"refreshMediaAdapter\":true,\"mediaAdapter\":{\"id\":\"test-http\",\"operation\":\"generate\"}}");
        assertEquals(400, invalid.statusCode());
        assertEquals("new title", config.getModels().getDefinitions().get("image-alias").getDescription());
        assertEquals(400, send("PUT", "/api/models/image-alias", "{\"description\":\"bad price\",\"costPerImage\":-1}").statusCode());
        assertEquals("new title", config.getModels().getDefinitions().get("image-alias").getDescription());
        assertEquals("1.0.0", config.getModels().getDefinitions().get("image-alias").getMediaAdapter().getSnapshot().getVersion());
        assertEquals(200, send("PUT", "/api/models/image-alias", "{\"refreshMediaAdapter\":true,\"mediaAdapter\":{\"id\":\"test-http\",\"operation\":\"generate\"}}").statusCode());
        assertEquals("1.1.0", config.getModels().getDefinitions().get("image-alias").getMediaAdapter().getSnapshot().getVersion());
        assertEquals(400, send("PUT", "/api/providers/custom", "{\"apiBase\":\"https://changed.invalid\",\"mediaAdapterId\":\"missing\"}").statusCode());
        assertEquals("http://127.0.0.1:1", config.getProviders().getByName("custom").getApiBase());
    }
}
