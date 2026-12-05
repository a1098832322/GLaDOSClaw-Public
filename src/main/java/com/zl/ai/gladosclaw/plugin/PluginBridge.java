package com.zl.ai.gladosclaw.plugin;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.zl.ai.gladosclaw.logger.GladosClawLogger;
import lombok.Getter;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.function.Consumer;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Node.js 插件子进程桥接。
 * 通过桥接适配器脚本（bridge-adapter.js）包装 OpenClaw 插件，
 * 提供 stdin/stdout JSON-RPC 通信。
 */
public class PluginBridge implements AutoCloseable {

    private static final GladosClawLogger logger = GladosClawLogger.getLogger("plugin");

    /** 桥接适配器脚本在 classpath 中的路径 */
    private static final String BRIDGE_ADAPTER_RESOURCE = "/plugin-bridge/bridge-adapter.js";

    private final Path pluginDir;
    private final Path bridgeAdapterPath;
    private final long timeoutMs;
    private final String nodeExecutable;
    private final AtomicBoolean running = new AtomicBoolean(false);
    private Process process;
    private BufferedWriter writer;
    private BufferedReader reader;
    private Thread stderrReader;
    private final Map<String, CompletableFuture<BridgeProtocol.Response>> pendingRequests = new ConcurrentHashMap<>();
    private ExecutorService executor;
    @Getter
    private volatile String lastError;
    private final CopyOnWriteArrayList<Consumer<BridgeProtocol.Event>> eventListeners = new CopyOnWriteArrayList<>();

    public PluginBridge(Path pluginDir, long timeoutMs) {
        this(pluginDir, timeoutMs, "node", resolveBridgeAdapter());
    }

    PluginBridge(Path pluginDir, long timeoutMs, Path bridgeAdapterPath) {
        this(pluginDir, timeoutMs, "node", bridgeAdapterPath);
    }

    public PluginBridge(Path pluginDir, long timeoutMs, String nodeExecutable) {
        this(pluginDir, timeoutMs, nodeExecutable, resolveBridgeAdapter());
    }

    private PluginBridge(Path pluginDir, long timeoutMs, String nodeExecutable, Path bridgeAdapterPath) {
        this.pluginDir = pluginDir;
        this.bridgeAdapterPath = bridgeAdapterPath;
        this.timeoutMs = timeoutMs;
        this.nodeExecutable = nodeExecutable == null || nodeExecutable.isBlank() ? "node" : nodeExecutable;
    }

    /** 将 classpath 中的桥接脚本解压到临时文件 */
    private static Path resolveBridgeAdapter() {
        try {
            java.io.InputStream in = PluginBridge.class.getResourceAsStream(BRIDGE_ADAPTER_RESOURCE);
            if (in == null) return null;
            Path tmp = Files.createTempFile("glados-bridge-", ".js");
            Files.copy(in, tmp, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            tmp.toFile().deleteOnExit();
            return tmp;
        } catch (Exception e) {
            return null;
        }
    }

    /** 启动子进程 */
    public boolean start() {
        if (running.get()) return true;

        if (bridgeAdapterPath == null) {
            lastError = "桥接适配器脚本缺失（classpath:/plugin-bridge/bridge-adapter.js）";
            return false;
        }

        if (!Files.exists(pluginDir.resolve("package.json"))) {
            lastError = "缺少 package.json（不是有效的 Node.js 插件）";
            return false;
        }

        if (!isNodeAvailable()) {
            lastError = "Node.js 未安装或不在 PATH 中";
            return false;
        }

        try {
            // 使用桥接适配器脚本：node bridge-adapter.js <plugin-dir>
            ProcessBuilder pb = new ProcessBuilder(
                    nodeExecutable, bridgeAdapterPath.toString(), pluginDir.toAbsolutePath().toString());
            pb.directory(pluginDir.toFile());
            pb.redirectErrorStream(false);

            process = pb.start();
            writer = new BufferedWriter(new OutputStreamWriter(process.getOutputStream(), StandardCharsets.UTF_8));
            reader = new BufferedReader(new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8));
            executor = Executors.newSingleThreadExecutor(r -> {
                Thread t = new Thread(r, "plugin-bridge-" + pluginDir.getFileName());
                t.setDaemon(true);
                return t;
            });

            stderrReader = new Thread(() -> {
                try (BufferedReader err = new BufferedReader(
                        new InputStreamReader(process.getErrorStream(), StandardCharsets.UTF_8))) {
                    String line;
                    while ((line = err.readLine()) != null) {
                        logger.info("[" + pluginDir.getFileName() + "] " + line);
                    }
                } catch (IOException ignored) {}
            }, "plugin-err-" + pluginDir.getFileName());
            stderrReader.setDaemon(true);
            stderrReader.start();

            running.set(true);
            executor.submit(this::readResponses);

            // 健康检查（等待插件初始化完成，增加超时）
            BridgeProtocol.Response pong = sendRequest(BridgeProtocol.METHOD_PING, null);
            if (pong == null || pong.isError()) {
                String detail = pong != null && pong.error != null && pong.error.message != null
                        ? pong.error.message : "未收到健康检查响应";
                lastError = "插件健康检查失败: " + detail;
                logger.warn("Plugin health check failed", Map.of("plugin", pluginDir.toString(), "error", detail));
                stop();
                return false;
            }

            logger.info("Plugin bridge started", Map.of("plugin", pluginDir.getFileName().toString()));
            return true;
        } catch (IOException e) {
            lastError = "启动失败: " + e.getMessage();
            logger.error("Failed to start plugin bridge", Map.of("plugin", pluginDir.toString(), "error", e.getMessage()));
            return false;
        }
    }

    /** 发送请求并同步等待响应 */
    public BridgeProtocol.Response sendRequest(String method, Map<String, Object> params) {
        if (!running.get()) return null;

        try {
            BridgeProtocol.Request request = new BridgeProtocol.Request(method, params);
            CompletableFuture<BridgeProtocol.Response> future = new CompletableFuture<>();
            pendingRequests.put(request.id, future);

            String json = BridgeProtocol.MAPPER.writeValueAsString(request);
            synchronized (writer) {
                writer.write(json);
                writer.newLine();
                writer.flush();
            }

            return future.get(timeoutMs, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return null;
        } catch (TimeoutException e) {
            logger.warn("Plugin request timed out", Map.of("method", method));
            return null;
        } catch (Exception e) {
            logger.error("Plugin request failed", Map.of("method", method, "error", e.getMessage()));
            return null;
        }
    }

    /** 停止子进程 */
    public void stop() {
        running.set(false);
        if (executor != null) executor.shutdownNow();
        if (process != null && process.isAlive()) {
            process.destroyForcibly();
            try { process.waitFor(5, TimeUnit.SECONDS); } catch (InterruptedException ignored) {}
        }
        pendingRequests.values().forEach(f -> f.completeExceptionally(new RuntimeException("Bridge stopped")));
        pendingRequests.clear();
    }

    public boolean isRunning() { return running.get(); }
    public long getPid() { return process != null ? process.pid() : -1; }

    /** 注册 Bridge 主动事件监听器，例如 channel.inbound。 */
    public void setEventListener(Consumer<BridgeProtocol.Event> listener) {
        eventListeners.clear();
        if (listener != null) eventListeners.add(listener);
    }

    /** Adds a listener without replacing listeners registered by other channels of the same plugin. */
    public void addEventListener(Consumer<BridgeProtocol.Event> listener) {
        if (listener != null) eventListeners.addIfAbsent(listener);
    }

    public void removeEventListener(Consumer<BridgeProtocol.Event> listener) {
        if (listener != null) eventListeners.remove(listener);
    }

    /** 注册 Bridge 主动事件监听器，例如 channel.inbound。 */
    public void setEventListener(Consumer<BridgeProtocol.Event> listener) {
        eventListeners.clear();
        if (listener != null) eventListeners.add(listener);
    }

    /** Adds a listener without replacing listeners registered by other channels of the same plugin. */
    public void addEventListener(Consumer<BridgeProtocol.Event> listener) {
        if (listener != null) eventListeners.addIfAbsent(listener);
    }

    @Override
    public void close() { stop(); }

    /** 智能查找插件入口文件（用于 isNodePlugin 判断） */
    static Path findEntryPoint(Path pluginDir) {
        Path distIndex = pluginDir.resolve("dist").resolve("index.js");
        if (distIndex.toFile().exists()) return distIndex;
        Path rootIndex = pluginDir.resolve("index.js");
        if (rootIndex.toFile().exists()) return rootIndex;
        Path srcIndex = pluginDir.resolve("src").resolve("index.js");
        if (srcIndex.toFile().exists()) return srcIndex;
        Path pkgJson = pluginDir.resolve("package.json");
        if (pkgJson.toFile().exists()) {
            try {
                String json = Files.readString(pkgJson);
                com.fasterxml.jackson.databind.ObjectMapper m = new com.fasterxml.jackson.databind.ObjectMapper();
                com.fasterxml.jackson.databind.JsonNode node = m.readTree(json);
                String main = node.has("main") ? node.get("main").asText() : null;
                if (main != null && !main.isBlank()) {
                    Path mainPath = pluginDir.resolve(main);
                    if (mainPath.toFile().exists()) return mainPath;
                }
            } catch (Exception ignored) {}
        }
        return null;
    }

    private boolean isNodeAvailable() {
        try {
            ProcessBuilder pb = new ProcessBuilder(nodeExecutable, "--version");
            Process p = pb.start();
            int exitCode = p.waitFor();
            return exitCode == 0;
        } catch (Exception e) {
            return false;
        }
    }

    private void readResponses() {
        try {
            String line;
            while (running.get() && (line = reader.readLine()) != null) {
                try {
                    com.fasterxml.jackson.databind.JsonNode node = BridgeProtocol.MAPPER.readTree(line);
                    if (node.hasNonNull("id")) {
                        BridgeProtocol.Response response = BridgeProtocol.MAPPER.treeToValue(node, BridgeProtocol.Response.class);
                        CompletableFuture<BridgeProtocol.Response> future = pendingRequests.remove(response.id);
                        if (future != null) {
                            future.complete(response);
                        }
                    } else if (node.hasNonNull("event")) {
                        BridgeProtocol.Event event = BridgeProtocol.MAPPER.treeToValue(node, BridgeProtocol.Event.class);
                        logger.info("Plugin bridge event received", Map.of(
                                "plugin", pluginDir.getFileName().toString(),
                                "event", String.valueOf(event.event),
                                "payload_keys", event.payload == null ? "[]" : event.payload.keySet().toString()));
                        for (Consumer<BridgeProtocol.Event> listener : eventListeners) {
                            try {
                                listener.accept(event);
                            } catch (Exception e) {
                                logger.warn("Plugin event listener failed: " + e.getMessage());
                            }
                        }
                    }
                } catch (JsonProcessingException e) {
                    logger.warn("Failed to parse plugin response: " + line);
                }
            }
        } catch (IOException e) {
            if (running.get()) {
                logger.warn("Plugin bridge read error: " + e.getMessage());
            }
        }
    }
}
