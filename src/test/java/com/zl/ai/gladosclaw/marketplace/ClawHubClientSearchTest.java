package com.zl.ai.gladosclaw.marketplace;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class ClawHubClientSearchTest {

    @Test
    void queryUsesRegistrySearchEndpointInsteadOfFirstPageFeed() throws Exception {
        AtomicReference<String> requestedPath = new AtomicReference<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/v1/search", exchange -> {
            requestedPath.set(exchange.getRequestURI().toString());
            respond(exchange, "{\"items\":[{\"slug\":\"deep-skill\",\"version\":\"1.2.0\",\"summary\":\"match\"},"
                    + "{\"slug\":\"unrelated-skill\",\"version\":\"1.0.0\",\"summary\":\"other\"}]}");
        });
        server.start();
        try {
            ClawHubClient client = new ClawHubClient("http://127.0.0.1:" + server.getAddress().getPort());
            var results = client.list("skills", "deep search");
            assertEquals(1, results.size());
            assertEquals("deep-skill", results.get(0).getId());
            assertTrue(requestedPath.get().contains("q=deep%20search"));
        } finally {
            server.stop(0);
        }
    }

    @Test
    void pluginSearchUsesDedicatedPluginFeedAndKeepsUntypedPluginRecords() throws Exception {
        AtomicReference<String> requestedPath = new AtomicReference<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/v1/plugins", exchange -> {
            requestedPath.set(exchange.getRequestURI().toString());
            respond(exchange, "{\"items\":[{\"id\":\"demo-plugin\",\"name\":\"Demo Plugin\",\"version\":\"1.0.0\"}]}");
        });
        server.start();
        try {
            ClawHubClient client = new ClawHubClient("http://127.0.0.1:" + server.getAddress().getPort());
            var results = client.list("plugins", "demo");
            assertEquals(1, results.size());
            assertEquals("demo-plugin", results.get(0).getId());
            assertTrue(requestedPath.get().contains("q=demo"));
        } finally {
            server.stop(0);
        }
    }

    @Test
    void pluginSearchResolvesNestedPluginFeed() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/v1/plugins", exchange -> respond(exchange,
                "{\"data\":{\"items\":[{\"id\":\"nested-plugin\","
                        + "\"name\":\"Nested Plugin\",\"version\":\"1.0.0\"}]}}"));
        server.start();
        try {
            ClawHubClient client = new ClawHubClient("http://127.0.0.1:" + server.getAddress().getPort());
            var results = client.list("plugins", "nested");
            assertEquals(1, results.size());
            assertEquals("nested-plugin", results.get(0).getId());
        } finally {
            server.stop(0);
        }
    }

    @Test
    void resolvesNestedLatestVersionAndDownloadMetadata() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/v1/skills/nested-skill", exchange -> respond(exchange,
                "{\"data\":{\"slug\":\"nested-skill\",\"latestVersion\":{" +
                        "\"version\":\"2.3.4\",\"downloadUrl\":\"/artifacts/nested.zip\"}}}"));
        server.start();
        try {
            ClawHubClient client = new ClawHubClient("http://127.0.0.1:" + server.getAddress().getPort());
            MarketplaceItem item = client.get("skills", "nested-skill");
            assertEquals("2.3.4", item.getVersion());
            assertEquals("/artifacts/nested.zip", item.getDownloadUrl());
        } finally {
            server.stop(0);
        }
    }

    @Test
    void keepsSiblingSkillAndLatestVersionFieldsFromClawHubDetail() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/v1/skills/sibling-skill", exchange -> respond(exchange,
                "{\"skill\":{\"slug\":\"sibling-skill\",\"displayName\":\"Sibling\"}," +
                        "\"latestVersion\":{\"version\":\"1.3.1\",\"downloadUrl\":\"/artifact.zip\"}}"));
        server.start();
        try {
            ClawHubClient client = new ClawHubClient("http://127.0.0.1:" + server.getAddress().getPort());
            MarketplaceItem item = client.get("skills", "sibling-skill");
            assertEquals("sibling-skill", item.getId());
            assertEquals("1.3.1", item.getVersion());
            assertEquals("/artifact.zip", item.getDownloadUrl());
        } finally {
            server.stop(0);
        }
    }

    @Test
    void normalizesNativeSearchFieldsAndFillsMissingVersionFromDetail() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/v1/search", exchange -> respond(exchange,
                "{\"results\":[{" +
                        "\"id\":\"clawhub:internal-id\",\"displayName\":\"Playwright\", " +
                        "\"install\":{\"kind\":\"clawhub\",\"reference\":\"ivangdavila/playwright\"}," +
                        "\"native\":{\"owner\":{\"displayName\":\"Iván\",\"handle\":\"ivangdavila\"}," +
                        "\"skill\":{\"slug\":\"playwright\",\"displayName\":\"Playwright\", " +
                        "\"latestVersionId\":\"internal-version-id\"}}}]}"));
        server.createContext("/api/v1/skills/playwright", exchange -> respond(exchange,
                "{\"owner\":{\"displayName\":\"Iván\",\"handle\":\"ivangdavila\"}," +
                        "\"skill\":{\"slug\":\"playwright\",\"displayName\":\"Playwright\"}," +
                        "\"latestVersion\":{\"version\":\"1.0.4\"}}"));
        server.start();
        try {
            ClawHubClient client = new ClawHubClient("http://127.0.0.1:" + server.getAddress().getPort());
            MarketplaceItem item = client.list("skills", "playwright").get(0);
            assertEquals("playwright", item.getId());
            assertEquals("Playwright", item.getName());
            assertEquals("Iván", item.getAuthor());
            assertEquals("1.0.4", item.getVersion());
        } finally {
            server.stop(0);
        }
    }

    @Test
    void usesOfficialSharedSkillDownloadEndpoint() throws Exception {
        java.util.concurrent.atomic.AtomicReference<String> requested = new java.util.concurrent.atomic.AtomicReference<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/v1/skills/downloaded-skill", exchange -> respond(exchange,
                "{\"skill\":{\"slug\":\"downloaded-skill\"},\"latestVersion\":{\"version\":\"1.0.0\"}}"));
        server.createContext("/api/v1/download", exchange -> {
            requested.set(exchange.getRequestURI().toString());
            byte[] bytes = "not found".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(404, bytes.length);
            try (var output = exchange.getResponseBody()) {
                output.write(bytes);
            }
        });
        server.start();
        try {
            ClawHubClient client = new ClawHubClient("http://127.0.0.1:" + server.getAddress().getPort());
            MarketplaceItem item = client.get("skills", "downloaded-skill");
            assertThrows(Exception.class, () -> client.download(item));
            assertEquals("/api/v1/download?slug=downloaded-skill&version=1.0.0", requested.get());
        } finally {
            server.stop(0);
        }
    }

    @Test
    void marksThirdPartySkillsShSearchItemAsExternal() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/v1/search", exchange -> respond(exchange,
                "{\"results\":[{\"id\":\"skills-sh:tt-a1i/archify/archify\","
                        + "\"slug\":\"archify\",\"displayName\":\"archify\","
                        + "\"source\":\"skills-sh\",\"native\":null,"
                        + "\"install\":{\"kind\":\"skills-sh\","
                        + "\"reference\":\"skills-sh:tt-a1i/archify/archify\"}}]}"));
        server.createContext("/api/v1/skills/archify", exchange -> respond404(exchange));
        server.start();
        try {
            ClawHubClient client = new ClawHubClient("http://127.0.0.1:" + server.getAddress().getPort());
            List<MarketplaceItem> results = client.list("skills", "archify");
            assertEquals(1, results.size());
            MarketplaceItem item = results.get(0);
            assertEquals("archify", item.getId());
            assertEquals("skills-sh", item.getSource());
            assertTrue(item.isExternal());
            assertTrue(item.getDownloadUrl().isBlank());
            assertTrue(item.getVersion().isBlank());
        } finally {
            server.stop(0);
        }
    }

    @Test
    void downloadOfThirdPartyItemFailsFastWithoutHittingDownloadEndpoint() throws Exception {
        AtomicReference<Boolean> downloadHit = new AtomicReference<>(false);
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/v1/search", exchange -> respond(exchange,
                "{\"results\":[{\"slug\":\"archify\",\"source\":\"skills-sh\","
                        + "\"install\":{\"kind\":\"skills-sh\"}}]}"));
        server.createContext("/api/v1/skills/archify", exchange -> respond404(exchange));
        server.createContext("/api/v1/download", exchange -> downloadHit.set(true));
        server.start();
        try {
            ClawHubClient client = new ClawHubClient("http://127.0.0.1:" + server.getAddress().getPort());
            MarketplaceItem item = client.get("skills", "archify");
            assertTrue(item.isExternal());
            IOException ex = assertThrows(IOException.class, () -> client.download(item));
            assertTrue(ex.getMessage().contains("第三方来源"), ex.getMessage());
            assertFalse(downloadHit.get());
        } finally {
            server.stop(0);
        }
    }

    @Test
    void nativeItemWithoutSourceFieldIsNotExternal() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/v1/search", exchange -> respond(exchange,
                "{\"results\":[{\"slug\":\"native-skill\",\"source\":\"clawhub\","
                        + "\"native\":{},\"install\":{\"kind\":\"clawhub\"}}]}"));
        server.createContext("/api/v1/skills/native-skill", exchange -> respond404(exchange));
        server.start();
        try {
            ClawHubClient client = new ClawHubClient("http://127.0.0.1:" + server.getAddress().getPort());
            MarketplaceItem item = client.list("skills", "native-skill").get(0);
            assertEquals("clawhub", item.getSource());
            assertFalse(item.isExternal());
        } finally {
            server.stop(0);
        }
    }

    private void respond404(HttpExchange exchange) throws java.io.IOException {
        byte[] bytes = "Skill not found".getBytes(StandardCharsets.UTF_8);
        exchange.sendResponseHeaders(404, bytes.length);
        try (var output = exchange.getResponseBody()) {
            output.write(bytes);
        }
    }

    private void respond(HttpExchange exchange, String body) throws java.io.IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(200, bytes.length);
        try (var output = exchange.getResponseBody()) {
            output.write(bytes);
        }
    }
}
