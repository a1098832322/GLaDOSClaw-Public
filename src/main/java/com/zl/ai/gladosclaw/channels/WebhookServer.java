package com.zl.ai.gladosclaw.channels;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import com.zl.ai.gladosclaw.logger.GladosClawLogger;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.Executors;

/**
 * Minimal health endpoint. Platform callbacks belong to the OpenClaw channel
 * plugin, so the core no longer exposes hard-coded QQ/微信/钉钉 webhook routes.
 */
public class WebhookServer {
    private static final GladosClawLogger logger = GladosClawLogger.getLogger("webhook");
    private final String host; private final int port;
    private HttpServer httpServer;

    public WebhookServer(String host, int port, ChannelManager ignored) {
        this.host = host; this.port = port;
    }

    public void start() throws IOException {
        httpServer = HttpServer.create(new InetSocketAddress(host, port), 0);
        httpServer.setExecutor(Executors.newFixedThreadPool(2));
        httpServer.createContext("/health", this::handleHealth);
        httpServer.start();
        logger.info("Webhook health server started", Map.of("host", host, "port", port));
    }

    public void stop() { if (httpServer != null) httpServer.stop(2); }

    private void handleHealth(HttpExchange exchange) throws IOException {
        byte[] body = "{\"status\":\"ok\",\"service\":\"gladosclaw-webhook\"}".getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        exchange.sendResponseHeaders("GET".equalsIgnoreCase(exchange.getRequestMethod()) ? 200 : 405, body.length);
        try (OutputStream out = exchange.getResponseBody()) { out.write(body); }
    }
}
