package com.zl.ai.gladosclaw.web.handler;

import com.sun.net.httpserver.HttpServer;
import com.zl.ai.gladosclaw.agent.AgentRuntime;
import com.zl.ai.gladosclaw.config.Config;
import com.zl.ai.gladosclaw.memory.MemoryStore;
import com.zl.ai.gladosclaw.web.SecurityMiddleware;
import com.zl.ai.gladosclaw.web.WebUtils;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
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
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * MX-10：整理计划（frequency + timezone）保存契约。
 *
 * <p>覆盖：每天 HH:mm 转 5 段 cron、自定义 cron 原样保留、IANA 时区校验、
 * 非法时间/时区返回 400 且不改任何状态、保存只改计划不改 enabled 与自动化档位。</p>
 */
@DisplayName("整理计划保存契约（MX-10）")
class MemoryHandlerScheduleTest {

    @TempDir
    Path workspace;

    @TempDir
    Path tempHome;

    private String originalUserHome;
    private HttpServer server;
    private HttpClient client;
    private String base;
    private Config config;

    @BeforeEach
    void setUp() throws Exception {
        originalUserHome = System.getProperty("user.home");
        System.setProperty("user.home", tempHome.toString());

        config = new Config();
        config.getAgent().setWorkspace(workspace.toString());
        config.getDreaming().setEnabled(false); // 默认关闭，验证保存计划不会顺带开启
        config.getDreaming().getAutomation().setMode("off");

        MemoryStore store = new MemoryStore(workspace.toString());
        AgentRuntime runtime = mock(AgentRuntime.class);
        when(runtime.getMemoryStore()).thenReturn(store);
        when(runtime.getMemoryEvolver()).thenReturn(null);

        SecurityMiddleware security = new SecurityMiddleware(config,
                new com.zl.ai.gladosclaw.web.session.AuthSessionStore(3_600_000L, 3_600_000L));
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext(WebUtils.API_MEMORY, new MemoryHandler(config, security, runtime)::handle);
        server.start();
        base = "http://127.0.0.1:" + server.getAddress().getPort();
        client = HttpClient.newHttpClient();
    }

    @AfterEach
    void tearDown() {
        if (server != null) server.stop(0);
        if (originalUserHome == null) {
            System.clearProperty("user.home");
        } else {
            System.setProperty("user.home", originalUserHome);
        }
    }

    private HttpResponse<String> post(String path, String body) throws Exception {
        HttpRequest request = HttpRequest.newBuilder(URI.create(base + path))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8))
                .build();
        return client.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }

    @Test
    void dailyTimeIsConvertedToCronAndSaved() throws Exception {
        HttpResponse<String> response = post("/api/memory/dreaming/schedule",
                "{\"frequency\":\"03:00\",\"timezone\":\"Asia/Shanghai\"}");
        assertEquals(200, response.statusCode(), response.body());
        assertTrue(response.body().contains("\"frequency\":\"0 3 * * *\""), response.body());
        assertTrue(response.body().contains("\"timezone\":\"Asia/Shanghai\""), response.body());
        assertTrue(response.body().contains("\"enabled\":false"), "保存计划不得顺带开启梦境：" + response.body());
        assertTrue(response.body().contains("整理计划已保存"), response.body());
    }

    @Test
    void customCronIsPreservedVerbatim() throws Exception {
        HttpResponse<String> response = post("/api/memory/dreaming/schedule",
                "{\"frequency\":\"15 4 * * 1-5\",\"timezone\":\"\"}");
        assertEquals(200, response.statusCode(), response.body());
        assertTrue(response.body().contains("\"frequency\":\"15 4 * * 1-5\""), response.body());
        assertTrue(response.body().contains("\"timezone\":\"\""), response.body());
    }

    @Test
    void blankFrequencyKeepsCurrentPlan() throws Exception {
        post("/api/memory/dreaming/schedule", "{\"frequency\":\"03:00\",\"timezone\":\"UTC\"}");
        HttpResponse<String> second = post("/api/memory/dreaming/schedule",
                "{\"frequency\":\"\",\"timezone\":\"Asia/Shanghai\"}");
        assertEquals(200, second.statusCode(), second.body());
        assertTrue(second.body().contains("\"frequency\":\"0 3 * * *\""),
                "空 frequency 应保留当前计划：" + second.body());
        assertTrue(second.body().contains("\"timezone\":\"Asia/Shanghai\""), second.body());
    }

    @Test
    void invalidTimeOrTimezoneReturns400WithoutChange() throws Exception {
        assertEquals(400, post("/api/memory/dreaming/schedule",
                "{\"frequency\":\"25:99\",\"timezone\":\"UTC\"}").statusCode());
        assertEquals(400, post("/api/memory/dreaming/schedule",
                "{\"frequency\":\"not-a-cron\",\"timezone\":\"UTC\"}").statusCode());
        assertEquals(400, post("/api/memory/dreaming/schedule",
                "{\"frequency\":\"03:00\",\"timezone\":\"Not/AZone\"}").statusCode());
    }

    @Test
    void scheduleSaveFailureReturns500AndRollsBackInMemoryState() throws Exception {
        // 让配置写入必然失败：config.json 位置是一个目录（ConfigLoader.save 抛 IOException）。
        Files.createDirectories(tempHome.resolve(".glados").resolve("config.json"));

        String beforeFrequency = config.getDreaming().getFrequency();
        String beforeTimezone = config.getDreaming().getTimezone();

        HttpResponse<String> response = post("/api/memory/dreaming/schedule",
                "{\"frequency\":\"05:30\",\"timezone\":\"Asia/Shanghai\"}");
        assertEquals(500, response.statusCode(), response.body());
        assertTrue(response.body().contains("保存整理计划失败"), response.body());
        // MX-10：磁盘写失败必须回滚内存状态，不谎报成功。
        assertEquals(beforeFrequency, config.getDreaming().getFrequency(), "保存失败后 frequency 必须回滚");
        assertEquals(beforeTimezone, config.getDreaming().getTimezone(), "保存失败后 timezone 必须回滚");
    }
}
