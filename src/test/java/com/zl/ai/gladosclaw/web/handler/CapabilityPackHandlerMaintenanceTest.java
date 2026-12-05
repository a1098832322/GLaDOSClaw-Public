package com.zl.ai.gladosclaw.web.handler;

import com.fasterxml.jackson.databind.JsonNode;
import com.sun.net.httpserver.HttpServer;
import com.zl.ai.gladosclaw.capability.CapabilityPackService;
import com.zl.ai.gladosclaw.config.Config;
import com.zl.ai.gladosclaw.config.TeamConfig;
import com.zl.ai.gladosclaw.session.SessionManager;
import com.zl.ai.gladosclaw.team.TeamSessionStore;
import com.zl.ai.gladosclaw.web.SecurityMiddleware;
import com.zl.ai.gladosclaw.web.WebUtils;
import com.zl.ai.gladosclaw.web.session.AuthSessionStore;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class CapabilityPackHandlerMaintenanceTest {
    @TempDir Path root;
    private String originalHome;
    private HttpServer server;
    private HttpClient client;
    private String base;
    private AuthSessionStore authSessions;
    private SessionManager sessions;
    private CapabilityPackService service;

    @BeforeEach
    void setUp() throws Exception {
        originalHome = System.getProperty("user.home");
        System.setProperty("user.home", root.toString());
        Config config = new Config();
        config.getTeam().setEnabled(true);
        config.getTeam().getUsers().put("owner", user("owner"));
        config.getTeam().getUsers().put("writer", user("writer"));
        config.getTeam().getRoles().put("writer",
                TeamConfig.TeamRole.of("none", List.of("operator.read", "operator.write"), "inherit"));
        authSessions = new AuthSessionStore(3_600_000L, 3_600_000L);
        sessions = new SessionManager(root.resolve("sessions").toString());
        service = new CapabilityPackService(config, sessions, root.resolve("packs"), root.resolve("config.json"));
        service.copyAsLocal("writing", "writing-custom", "owner");
        var security = new SecurityMiddleware(config, authSessions);
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext(CapabilityPackHandler.API,
                new CapabilityPackHandler(config, security, service, new TeamSessionStore(root.toString()))::handle);
        server.start();
        base = "http://127.0.0.1:" + server.getAddress().getPort();
        client = HttpClient.newHttpClient();
    }

    @AfterEach
    void tearDown() {
        if (server != null) server.stop(0);
        if (sessions != null) sessions.close();
        if (originalHome == null) System.clearProperty("user.home");
        else System.setProperty("user.home", originalHome);
    }

    @Test
    void getReturnsRawManifestAndPutUsesExpectedHash() throws Exception {
        JsonNode detail = json(request("GET", "/writing-custom", "owner", null));
        assertEquals(200, lastStatus);
        String rawManifest = detail.path("manifestJson").asText();
        assertTrue(rawManifest.contains("\"id\""));
        assertEquals("writing-custom", WebUtils.MAPPER.readTree(rawManifest).path("id").asText());
        String hash = detail.path("contentHash").asText();
        var manifest = (com.fasterxml.jackson.databind.node.ObjectNode) WebUtils.MAPPER.readTree(rawManifest);
        manifest.put("description", "edited over HTTP");
        String body = WebUtils.MAPPER.writeValueAsString(Map.of("manifest", manifest,
                "packMarkdown", detail.path("packMarkdown").asText() + "\nHTTP edit\n",
                "expectedContentHash", hash));

        JsonNode edited = json(request("PUT", "/writing-custom", "writer", body));
        assertEquals(200, lastStatus);
        assertEquals("edited over HTTP", edited.path("description").asText());
        assertEquals("draft", edited.path("status").asText());
        assertEquals(409, request("PUT", "/writing-custom", "writer", body).statusCode());
    }

    @Test
    void deleteRequiresAdminScopeAndConfirmedAdminRequestDeletesPack() throws Exception {
        JsonNode detail = json(request("GET", "/writing-custom", "owner", null));
        String putBody = WebUtils.MAPPER.writeValueAsString(Map.of("manifest",
                WebUtils.MAPPER.readTree(detail.path("manifestJson").asText()),
                "packMarkdown", detail.path("packMarkdown").asText()));
        assertEquals(403, request("PUT", "/writing", "guest", putBody).statusCode());

        assertEquals(403, request("DELETE", "/writing-custom", "writer", "{\"confirmation\":true}").statusCode());
        assertTrue(service.getRegistry().find("writing-custom").isPresent());
        assertEquals(400, request("DELETE", "/writing-custom", "owner", "{}").statusCode());
        assertTrue(service.getRegistry().find("writing-custom").isPresent());
        assertEquals(200, request("DELETE", "/writing-custom", "owner", "{\"confirmation\":true}").statusCode());
        assertTrue(service.getRegistry().find("writing-custom").isEmpty());
    }

    @Test
    void malformedJsonReturns400WithoutChangingPack() throws Exception {
        Path manifest = root.resolve("packs/writing-custom/pack.json");
        byte[] before = java.nio.file.Files.readAllBytes(manifest);
        assertEquals(400, request("PUT", "/writing-custom", "writer", "{broken").statusCode());
        assertArrayEquals(before, java.nio.file.Files.readAllBytes(manifest));
    }

    private int lastStatus;

    private HttpResponse<String> request(String method, String suffix, String username, String body) throws Exception {
        var builder = HttpRequest.newBuilder(URI.create(base + CapabilityPackHandler.API + suffix))
                .header("Authorization", "Bearer " + authSessions.create(username))
                .header("Content-Type", "application/json")
                .method(method, body == null ? HttpRequest.BodyPublishers.noBody()
                        : HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8));
        HttpResponse<String> response = client.send(builder.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        lastStatus = response.statusCode();
        return response;
    }

    private static JsonNode json(HttpResponse<String> response) throws Exception {
        return WebUtils.MAPPER.readTree(response.body());
    }

    private static TeamConfig.TeamUser user(String role) {
        var user = new TeamConfig.TeamUser();
        user.setRole(role);
        user.setEnabled(true);
        return user;
    }
}
