package com.zl.ai.gladosclaw.capability.marketplace;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class CustomPackCatalogClientTest {
    @TempDir Path temp;
    HttpServer server;
    String registryUrl;
    byte[] archive;
    int downloads;

    @BeforeEach
    void startServer() throws IOException {
        archive = Files.readAllBytes(CapabilityPackArchiveTest.packZip(
                temp.resolve("remote.zip"), "remote-pack", "published", "wrapper"));
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/registry.json", exchange -> respond(exchange, 200, objectRegistry()));
        server.createContext("/array.json", exchange -> respond(exchange, 200, arrayRegistry()));
        server.createContext("/artifacts/pack.zip", exchange -> {
            downloads++;
            respond(exchange, 200, archive);
        });
        server.start();
        registryUrl = "http://127.0.0.1:" + server.getAddress().getPort() + "/registry.json";
    }

    @AfterEach
    void stopServer() {
        if (server != null) server.stop(0);
    }

    @Test
    void acceptsObjectAndArrayRegistriesAndFiltersSkills() throws Exception {
        for (String url : List.of(registryUrl, registryUrl.replace("registry.json", "array.json"))) {
            List<MarketplacePackItem> items = new CustomPackCatalogClient(url).list(null);
            assertEquals(2, items.size());
            assertEquals(List.of("remote-pack", "second-pack"), items.stream().map(MarketplacePackItem::id).toList());
            assertTrue(items.stream().allMatch(item -> item.source().equals("custom")));
        }
    }

    @Test
    void resolvesRelativeZipAndInstallsDraftOnlyAfterConfirmation() throws Exception {
        ConfigFixture fixture = new ConfigFixture();
        fixture.config.getMarketplace().setSource("custom");
        fixture.config.getMarketplace().setCustomUrl(registryUrl);
        PackMarketplaceService service = new PackMarketplaceService(fixture.config, temp.resolve("packs"));
        MarketplacePackItem item = service.get("remote-pack").orElseThrow();
        assertEquals("http://127.0.0.1:" + server.getAddress().getPort() + "/artifacts/pack.zip",
                item.downloadUrl());
        assertThrows(IllegalArgumentException.class, () -> service.installDraft(item, false));
        assertEquals(0, downloads);
        PackMarketplaceService.InstallResult installed = service.installDraft(item, true);
        assertEquals("remote-pack", installed.id());
        assertEquals("draft", installed.status());
        assertEquals("local", installed.source());
        assertEquals("custom", installed.marketSource());
        assertEquals("draft", new com.fasterxml.jackson.databind.ObjectMapper()
                .readTree(installed.path().resolve("pack.json").toFile()).get("status").asText());
        assertEquals(1, downloads);
    }

    private String objectRegistry() {
        return "{\"skills\":[" + pack("remote-pack", "packs", "artifacts/pack.zip") + ","
                + pack("second-pack", "CAPABILITY-PACK", "second.zip") + ","
                + "{\"id\":\"plain-skill\",\"name\":\"skill\",\"downloadUrl\":\"skill.zip\"},"
                + pack("wrong-kind", "skills", "wrong.zip") + "]}";
    }

    private String arrayRegistry() {
        return "[" + pack("remote-pack", "pack", "/artifacts/pack.zip") + ","
                + pack("second-pack", "packs", "second.zip") + ","
                + "{\"id\":\"untyped\",\"downloadUrl\":\"untyped.zip\"}]";
    }

    private static String pack(String id, String kind, String url) {
        return "{\"id\":\"" + id + "\",\"kind\":\"" + kind + "\",\"name\":\"" + id
                + "\",\"version\":\"1.0.0\",\"description\":\"pack\",\"downloadUrl\":\"" + url
                + "\",\"tags\":[\"test\"]}";
    }

    private static void respond(HttpExchange exchange, int status, String body) throws IOException {
        respond(exchange, status, body.getBytes(StandardCharsets.UTF_8));
    }

    private static void respond(HttpExchange exchange, int status, byte[] body) throws IOException {
        exchange.sendResponseHeaders(status, body.length);
        exchange.getResponseBody().write(body);
        exchange.close();
    }

    static final class ConfigFixture {
        final com.zl.ai.gladosclaw.config.Config config = com.zl.ai.gladosclaw.config.Config.defaultConfig();
    }
}
