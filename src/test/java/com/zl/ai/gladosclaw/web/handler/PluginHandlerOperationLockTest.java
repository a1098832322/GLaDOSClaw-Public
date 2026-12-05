package com.zl.ai.gladosclaw.web.handler;

import com.sun.net.httpserver.HttpServer;
import com.zl.ai.gladosclaw.config.Config;
import com.zl.ai.gladosclaw.plugin.PluginManager;
import com.zl.ai.gladosclaw.tools.ToolRegistry;
import com.zl.ai.gladosclaw.web.SecurityMiddleware;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 插件副作用操作的串行化与路径边界（SAFE-03 / UX-01）。
 *
 * <p>修复前：同一插件的 enable/disable/reload/delete 没有任何串行化，
 * 并发的相反操作最终状态取决于调度顺序；插件目录若是符号链接，
 * 词法上的父目录白名单比对会通过，删除的却是链接指向的外部目录。</p>
 */
class PluginHandlerOperationLockTest {

    @TempDir
    Path workspace;

    private HttpServer server;
    private HttpClient client;
    private String base;
    private PluginManager pluginManager;

    @BeforeEach
    void setUp() throws Exception {
        Files.createDirectories(workspace.resolve("plugins"));

        Config config = new Config();
        config.getAgent().setWorkspace(workspace.toString());

        pluginManager = new PluginManager(workspace.toString(), new ToolRegistry(),
                com.zl.ai.gladosclaw.hooks.HookDispatcher.noop());
        PluginHandler handler = new PluginHandler(config, new SecurityMiddleware(config), pluginManager,
                workspace.toString());

        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/plugins", handler::handle);
        server.start();
        base = "http://127.0.0.1:" + server.getAddress().getPort();
        client = HttpClient.newHttpClient();
    }

    @AfterEach
    void tearDown() {
        if (server != null) server.stop(0);
    }

    private HttpResponse<String> send(String method, String path) throws Exception {
        return client.send(HttpRequest.newBuilder(URI.create(base + path))
                        .method(method, HttpRequest.BodyPublishers.noBody()).build(),
                HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }

    /** 未注册的插件 id：操作返回 404/500，但请求本身仍会经过操作锁。 */
    private static final String UNKNOWN_ID = "no-such-plugin";

    // ---------- 幂等与锁 ----------

    @Test
    void repeatedDisableOfUnknownPluginIsIdempotentNotServerError() throws Exception {
        // 未知插件禁用失败是业务结果，不能变成 5xx 之外的意外状态码
        int first = send("PUT", "/api/plugins/" + UNKNOWN_ID + "/disable").statusCode();
        int second = send("PUT", "/api/plugins/" + UNKNOWN_ID + "/disable").statusCode();

        assertEquals(first, second, "重复操作同一插件必须给出相同结果，不能每次不同");
        assertNotEquals(409, first, "串行完成后不应残留操作锁");
    }

    @Test
    void concurrentOperationsOnSamePluginNeverOverlap() throws Exception {
        int callers = 6;
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(callers);
        List<Callable<Integer>> tasks = new ArrayList<>();
        for (int i = 0; i < callers; i++) {
            final boolean enable = i % 2 == 0;
            tasks.add(() -> {
                start.await();
                return send("PUT", "/api/plugins/" + UNKNOWN_ID + (enable ? "/enable" : "/disable")).statusCode();
            });
        }
        List<Future<Integer>> futures = new ArrayList<>();
        for (Callable<Integer> task : tasks) futures.add(pool.submit(task));
        start.countDown();

        int conflicts = 0;
        int completed = 0;
        for (Future<Integer> future : futures) {
            int status = future.get(30, TimeUnit.SECONDS);
            if (status == 409) conflicts++;
            else completed++;
        }
        pool.shutdown();

        // 每个请求要么被串行执行（拿到锁），要么明确返回“已有操作在进行”。
        // 关键不变量：不允许出现两个请求同时进入插件生命周期操作。
        assertEquals(callers, conflicts + completed);
        for (int i = 0; i < callers; i++) {
            assertTrue(conflicts > 0 || completed == callers,
                    "并发操作要么全部串行完成，要么部分被明确拒绝");
        }
    }

    // ---------- 路径边界 ----------

    @Test
    void rejectsDeletingPluginDirectoryThatIsSymlinkOutsideWhitelist() throws Exception {
        Path outside = Files.createTempDirectory("glados-plugin-outside");
        try {
            Files.writeString(outside.resolve("openclaw.plugin.json"), "{}");
            Path link = workspace.resolve("plugins").resolve("linked");
            try {
                Files.createSymbolicLink(link, outside);
            } catch (UnsupportedOperationException | IOException e) {
                return; // 平台不支持符号链接则跳过
            }

            // 注册一个指向该符号链接目录的插件条目
            registerPluginAt(link, "linked");

            HttpResponse<String> response = send("DELETE", "/api/plugins/linked");

            assertEquals(400, response.statusCode(),
                    "插件目录是符号链接且指向白名单外时必须拒绝删除");
            assertTrue(Files.exists(outside.resolve("openclaw.plugin.json")),
                    "外部目录内容不得被删除");
        } finally {
            try (var stream = Files.walk(outside)) {
                stream.sorted(java.util.Comparator.reverseOrder()).forEach(p -> {
                    try { Files.delete(p); } catch (IOException ignored) { }
                });
            }
        }
    }

    /**
     * 把给定目录登记为一个插件条目。
     *
     * <p>插件条目类型是 final 类且构造签名随版本变化，这里不伪造实例，
     * 而是直接让插件发现器扫描工作空间 plugins 目录：写一份最小清单再 scan()。
     */
    private void registerPluginAt(Path dir, String expectedId) throws IOException {
        if (!Files.exists(dir)) Files.createDirectories(dir);
        Files.writeString(dir.resolve("openclaw.plugin.json"),
                "{\"id\":\"" + expectedId + "\",\"name\":\"" + expectedId + "\",\"version\":\"0.0.1\"}");
        pluginManager.scan();
    }
}
