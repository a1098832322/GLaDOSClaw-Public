package com.zl.ai.gladosclaw.web.handler;

import com.fasterxml.jackson.databind.JsonNode;
import com.sun.net.httpserver.HttpServer;
import com.zl.ai.gladosclaw.config.*;
import com.zl.ai.gladosclaw.providers.LLMProtocol;
import com.zl.ai.gladosclaw.web.*;
import com.zl.ai.gladosclaw.web.session.AuthSessionStore;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import java.net.*;
import java.net.http.*;
import java.nio.file.Path;
import static org.junit.jupiter.api.Assertions.*;

class ModelsHandlerChatProtocolTest {
    @TempDir Path workspace;
    @TempDir Path home;
    private String originalHome;
    private Config config;
    private HttpServer server;
    private String base;
    @BeforeEach void setUp() throws Exception {
        originalHome = System.getProperty("user.home"); System.setProperty("user.home", home.toString());
        config = Config.defaultConfig(); config.getAgent().setWorkspace(workspace.toString());
        var provider = new ProvidersConfig.ProviderConfig(); provider.setApiKey("test"); provider.setApiBase("https://example.com/v1");
        config.getProviders().addProvider("fixture", provider);
        var security = new SecurityMiddleware(config, new AuthSessionStore(3_600_000, 3_600_000));
        var handler = new ModelsHandler(config, security, new ProvidersHandler(config, security, null), null);
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/models", handler::handle); server.start();
        base = "http://127.0.0.1:" + server.getAddress().getPort();
    }
    @AfterEach void tearDown() {
        if (server != null) server.stop(0);
        if (originalHome == null) System.clearProperty("user.home"); else System.setProperty("user.home", originalHome);
    }
    private HttpResponse<String> send(String method, String path, String body) throws Exception {
        var request = HttpRequest.newBuilder(URI.create(base + path)).header("Content-Type", "application/json")
                .method(method, body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(body));
        return HttpClient.newHttpClient().send(request.build(), HttpResponse.BodyHandlers.ofString());
    }
    @Test void createsUpdatesAndDisplaysProtocolWithoutLosingUnknownModelFields() throws Exception {
        assertEquals(201, send("POST", "/api/models", """
                {"name":"r","provider":"fixture","model":"m","chatProtocol":"RESPONSES","unsupportedParams":["temperature"]}
                """).statusCode());
        var definition = config.getModels().getDefinitions().get("r");
        assertEquals(LLMProtocol.RESPONSES, definition.getChatProtocol());
        definition.keepUnknownField("legacy_extension", WebUtils.MAPPER.readTree("{\"kept\":true}"));
        assertEquals(200, send("PUT", "/api/models/r", "{\"description\":\"updated\"}").statusCode());
        definition = config.getModels().getDefinitions().get("r");
        assertTrue(definition.unknownFields().get("legacy_extension").path("kept").asBoolean());
        JsonNode list = WebUtils.MAPPER.readTree(send("GET", "/api/models", null).body());
        assertTrue(list.toString().contains("RESPONSES")); assertTrue(list.toString().contains("temperature"));
    }
    @Test void invalidProtocolAndForbiddenFiltersDoNotMutateExistingDefinition() throws Exception {
        var definition = new ModelsConfig.ModelDefinition("fixture", "m", 8192);
        config.getModels().getDefinitions().put("r", definition);
        for (String body : new String[]{"{\"provider\":\"other\",\"chatProtocol\":\"AUTO\"}",
                "{\"description\":\"bad\",\"unsupportedParams\":[\"tools\"]}",
                "{\"responsesStateful\":true}", "{\"chatProtocol\":\"RESPONSES\",\"type\":\"image\"}"}) {
            assertEquals(400, send("PUT", "/api/models/r", body).statusCode(), body);
            assertEquals(LLMProtocol.CHAT_COMPLETIONS, definition.getChatProtocol());
            assertEquals("fixture", definition.getProvider()); assertNull(definition.getDescription());
        }
    }
    @Test void statefulContextChainingRequiresExplicitResponsesConfiguration() throws Exception {
        var response = send("POST", "/api/models", """
                {"name":"r","provider":"fixture","model":"m","chatProtocol":"RESPONSES","responsesStateful":true}
                """);
        assertEquals(201, response.statusCode(), response.body());
        assertTrue(config.getModels().getDefinitions().get("r").isResponsesStateful());
    }
    @Test void tokenPricesDefaultPersistAndRejectInvalidUpdates() throws Exception {
        assertEquals(201, send("POST", "/api/models", "{\"name\":\"r\",\"provider\":\"fixture\",\"model\":\"m\"}").statusCode());
        var def = config.getModels().getDefinitions().get("r");
        assertEquals(0, def.getInputCostPerMillion());
        assertEquals(200, send("PUT", "/api/models/r", "{\"inputCostPerMillion\":2.5,\"cachedInputCostPerMillion\":0.5,\"outputCostPerMillion\":8}").statusCode());
        def = config.getModels().getDefinitions().get("r");
        assertEquals(2.5, def.getInputCostPerMillion());
        assertEquals(8, def.getOutputCostPerMillion());
        var restored = WebUtils.MAPPER.readValue(WebUtils.MAPPER.writeValueAsBytes(def), ModelsConfig.ModelDefinition.class);
        assertEquals(2.5, restored.getInputCostPerMillion());
        assertEquals(8, restored.getOutputCostPerMillion());
        assertEquals(0.5, restored.getCachedInputCostPerMillion());
        assertEquals(400, send("PUT", "/api/models/r", "{\"cachedInputCostPerMillion\":-1}").statusCode());
        assertTrue(send("GET", "/api/models", null).body().contains("inputCostPerMillion"));
        for (String price : new String[]{"-1", "null", "\"bad\""}) {
            assertEquals(400, send("PUT", "/api/models/r", "{\"description\":\"bad\",\"inputCostPerMillion\":" + price + "}").statusCode());
            assertNotEquals("bad", def.getDescription());
            assertEquals(2.5, def.getInputCostPerMillion());
        }
    }

    @Test void modelMaxOutputTokensAreStoredAndReturned() throws Exception {
        assertEquals(201, send("POST", "/api/models", "{\"name\":\"r\",\"provider\":\"fixture\",\"model\":\"m\",\"maxOutputTokens\":4096}").statusCode());
        var def = config.getModels().getDefinitions().get("r");
        assertEquals(4096, def.getMaxOutputTokens());
        assertEquals(4096, def.effectiveMaxOutputTokens(16384));
        assertEquals(200, send("PUT", "/api/models/r", "{\"maxOutputTokens\":8192}").statusCode());
        assertEquals(8192, config.getModels().getDefinitions().get("r").getMaxOutputTokens());
        assertEquals(200, send("PUT", "/api/models/r", "{\"maxOutputTokens\":null}").statusCode());
        assertNull(config.getModels().getDefinitions().get("r").getMaxOutputTokens());
        assertTrue(send("GET", "/api/models", null).body().contains("maxOutputTokens"));
        assertEquals(400, send("PUT", "/api/models/r", "{\"maxOutputTokens\":0}").statusCode());
    }
}
