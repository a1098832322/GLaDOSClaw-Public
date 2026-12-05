package com.zl.ai.gladosclaw.channels;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import com.zl.ai.gladosclaw.logger.GladosClawLogger;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Minimal health endpoint. Platform callbacks belong to the OpenClaw channel
 * plugin, so the core no longer exposes hard-coded QQ/微信/钉钉 webhook routes.
 */
public class WebhookServer {
    private static final GladosClawLogger logger = GladosClawLogger.getLogger("webhook");
    private static final int WORKER_COUNT = 2;
    private static final int STOP_DELAY_SECONDS = 2;
    private final ExecutorService executor = Executors.newFixedThreadPool(WORKER_COUNT, runnable -> {
        Thread thread = new Thread(runnable, "glados-webhook");
        thread.setDaemon(true);
        return thread;
    });
    private final String host; private final int port;
    private HttpServer httpServer;

    public WebhookServer(String host, int port, ChannelManager ignored) {
        this.host = host; this.port = port;
    }

    public void start() throws IOException {
        httpServer = HttpServer.create(new InetSocketAddress(host, port), 0);
        httpServer.setExecutor(executor);
        httpServer.createContext("/health", this::handleHealth);
        httpServer.start();
        logger.info("Webhook health server started", Map.of("host", host, "port", port));
    }

    public void stop() {
        if (httpServer != null) httpServer.stop(STOP_DELAY_SECONDS);
        executor.shutdownNow();
    }

    private void handleHealth(HttpExchange exchange) throws IOException {
        byte[] body = "{\"status\":\"ok\",\"service\":\"gladosclaw-webhook\"}".getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        boolean get = "GET".equalsIgnoreCase(exchange.getRequestMethod());
        if (!get) exchange.getResponseHeaders().set("Allow", "GET");
        exchange.sendResponseHeaders(get ? 200 : 405, body.length);
        try (OutputStream out = exchange.getResponseBody()) { out.write(body); }
    }
}
