package com.zl.ai.gladosclaw.web.handler;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import com.zl.ai.gladosclaw.config.Config;
import com.zl.ai.gladosclaw.web.SecurityMiddleware;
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
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

class WorkspaceSummaryTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    @TempDir
    Path workspace;

    private HttpServer server;
    private HttpClient client;
    private String base;

    @BeforeEach
    void setUp() throws Exception {
        Config config = new Config();
        config.getAgent().setWorkspace(workspace.toString());
        WorkspaceHandler handler = new WorkspaceHandler(config, new SecurityMiddleware(config));
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/workspace", handler::handle);
        server.start();
        base = "http://127.0.0.1:" + server.getAddress().getPort();
        client = HttpClient.newHttpClient();
    }

    @AfterEach
    void tearDown() {
        if (server != null) server.stop(0);
    }

    @Test
    void summaryCountsFilesBytesAndRecentFilesWhileSkippingGeneratedDirectories() throws Exception {
        Files.createDirectories(workspace.resolve("src/main"));
        Files.createDirectories(workspace.resolve("node_modules/pkg"));
        Files.createDirectories(workspace.resolve(".git/objects"));
        Files.writeString(workspace.resolve("README.md"), "hello");
        Files.writeString(workspace.resolve("src/main/App.java"), "class App {}\n");
        Files.writeString(workspace.resolve("node_modules/pkg/ignored.js"), "ignored");
        Files.writeString(workspace.resolve(".git/objects/ignored"), "ignored");

        HttpResponse<String> response = get("/api/workspace/summary");
        assertEquals(200, response.statusCode(), response.body());
        JsonNode json = MAPPER.readTree(response.body());
        assertTrue(json.path("exists").asBoolean());
        assertEquals(2, json.path("fileCount").asInt());
        assertEquals(5 + 13, json.path("totalBytes").asLong());
        assertFalse(json.path("truncated").asBoolean());
        assertEquals(2, json.path("recentFiles").size());
        assertTrue(json.path("recentFiles").toString().contains("src/main/App.java"));
        assertFalse(json.path("recentFiles").toString().contains("ignored.js"));
    }

    private HttpResponse<String> get(String path) throws Exception {
        return client.send(HttpRequest.newBuilder(URI.create(base + path)).GET().build(),
                HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }
}
