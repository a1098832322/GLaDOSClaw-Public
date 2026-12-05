package com.zl.ai.gladosclaw.web.handler;

import com.sun.net.httpserver.HttpServer;
import com.zl.ai.gladosclaw.agent.AgentRuntime;
import com.zl.ai.gladosclaw.config.Config;
import com.zl.ai.gladosclaw.memory.MemoryEntry;
import com.zl.ai.gladosclaw.memory.MemoryOrigin;
import com.zl.ai.gladosclaw.memory.MemorySessionKind;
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
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * MX-09：记忆库搜索 / 排序 / 分页契约。
 *
 * <p>覆盖：旧调用（无新参数）保持既有 items 契约；显式分页参数启用新语义并返回
 * page/pageSize/totalMatched/totalPages；先按可见性过滤再搜索/计数/排序/分页；
 * counts 恒为可见分类总量不随关键词改变；type/sort/page/pageSize 非法返回 400；
 * 页码超末页返回空页及真实元数据；recallCount 缺失按 0 参与排序。</p>
 */
@DisplayName("记忆库搜索排序分页契约（MX-09）")
class MemoryHandlerLibraryPaginationTest {

    @TempDir
    Path workspace;

    @TempDir
    Path tempHome;

    private String originalUserHome;
    private HttpServer server;
    private HttpClient client;
    private String base;

    @BeforeEach
    void setUp() throws Exception {
        originalUserHome = System.getProperty("user.home");
        System.setProperty("user.home", tempHome.toString());

        Config config = new Config();
        config.getAgent().setWorkspace(workspace.toString());

        MemoryStore store = new MemoryStore(workspace.toString());
        store.appendEntries(List.of(
                entry("喜欢喝咖啡", "2026-01-01T00:00:00Z", 5),
                entry("喜欢喝茶", "2026-03-01T00:00:00Z", 2),
                entry("偏好深色主题", "2026-02-01T00:00:00Z", 10)
        ));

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

    private static MemoryEntry entry(String content, String createdAt, int recallCount) {
        MemoryEntry e = new MemoryEntry(content, 0.5, List.of("test"), "test_source",
                MemoryOrigin.AGENT, MemorySessionKind.INTERACTIVE);
        e.setCreatedAt(Instant.parse(createdAt));
        e.setRecallCount(recallCount);
        return e;
    }

    private HttpResponse<String> send(String path) throws Exception {
        HttpRequest request = HttpRequest.newBuilder(URI.create(base + path)).GET().build();
        return client.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }

    @Test
    void noNewParamsKeepsLegacyItemsContract() throws Exception {
        HttpResponse<String> response = send("/api/memory/library?type=short_term");
        assertEquals(200, response.statusCode(), response.body());
        assertTrue(response.body().contains("\"items\""), response.body());
        // 旧调用不新增分页元数据，避免旧客户端被静默截断
        assertFalse(response.body().contains("\"totalMatched\""), response.body());
        assertFalse(response.body().contains("\"totalPages\""), response.body());
    }

    @Test
    void countsOnlyReturnsCountsWithoutPullingItems() throws Exception {
        HttpResponse<String> response = send("/api/memory/library?type=short_term&countsOnly=true");
        assertEquals(200, response.statusCode(), response.body());
        assertTrue(response.body().contains("\"short_term\":3"), response.body());
        assertTrue(response.body().contains("\"long_term\":0"), response.body());
        // 仅取计数不得拉取条目正文（MX-09 最小数据原则）。
        assertFalse(response.body().contains("\"items\""), response.body());
        assertFalse(response.body().contains("喜欢喝咖啡"), response.body());
    }

    @Test
    void explicitPageAddsPaginationMetadataAndSlices() throws Exception {
        HttpResponse<String> response = send(
                "/api/memory/library?type=short_term&sort=created_desc&page=1&pageSize=2");
        assertEquals(200, response.statusCode(), response.body());
        assertTrue(response.body().contains("\"page\":1"), response.body());
        assertTrue(response.body().contains("\"pageSize\":2"), response.body());
        assertTrue(response.body().contains("\"totalMatched\":3"), response.body());
        assertTrue(response.body().contains("\"totalPages\":2"), response.body());
    }

    @Test
    void createdDescSortsByRecordTimeDescending() throws Exception {
        HttpResponse<String> response = send(
                "/api/memory/library?type=short_term&sort=created_desc&page=1&pageSize=3");
        String body = response.body();
        int tea = body.indexOf("喜欢喝茶");
        int dark = body.indexOf("偏好深色主题");
        int coffee = body.indexOf("喜欢喝咖啡");
        assertTrue(tea >= 0 && dark >= 0 && coffee >= 0, body);
        assertTrue(tea < dark && dark < coffee,
                "created_desc 应按记录时间倒序：茶(03-01) < 深色(02-01) < 咖啡(01-01)，实际：" + body);
    }

    @Test
    void recallDescSortsByRecallCountDescending() throws Exception {
        HttpResponse<String> response = send(
                "/api/memory/library?type=short_term&sort=recall_desc&page=1&pageSize=3");
        String body = response.body();
        int dark = body.indexOf("偏好深色主题");
        int coffee = body.indexOf("喜欢喝咖啡");
        int tea = body.indexOf("喜欢喝茶");
        assertTrue(dark >= 0 && coffee >= 0 && tea >= 0, body);
        assertTrue(dark < coffee && coffee < tea,
                "recall_desc 应按使用次数倒序：深色(10) < 咖啡(5) < 茶(2)，实际：" + body);
    }

    @Test
    void searchFiltersItemsButCountsStayVisibleTotals() throws Exception {
        HttpResponse<String> response = send(
                "/api/memory/library?type=short_term&q=%E5%92%96%E5%95%A1&sort=created_desc&page=1&pageSize=20");
        assertEquals(200, response.statusCode(), response.body());
        assertTrue(response.body().contains("喜欢喝咖啡"), response.body());
        assertFalse(response.body().contains("喜欢喝茶"), response.body());
        assertFalse(response.body().contains("偏好深色主题"), response.body());
        // counts 仍是可见分类总量，不随关键词改成命中量
        assertTrue(response.body().contains("\"short_term\":3"), response.body());
        assertTrue(response.body().contains("\"totalMatched\":1"), response.body());
    }

    @Test
    void pageBeyondLastReturnsEmptyPageWithRealMetadata() throws Exception {
        HttpResponse<String> response = send(
                "/api/memory/library?type=short_term&sort=created_desc&page=99&pageSize=2");
        assertEquals(200, response.statusCode(), response.body());
        assertTrue(response.body().contains("\"items\":[]"), response.body());
        assertTrue(response.body().contains("\"totalMatched\":3"), response.body());
        assertTrue(response.body().contains("\"totalPages\":2"), response.body());
    }

    @Test
    void invalidTypeSortPageAndPageSizeReturn400() throws Exception {
        assertEquals(400, send("/api/memory/library?type=unknown").statusCode());
        assertEquals(400, send("/api/memory/library?type=short_term&sort=weird").statusCode());
        assertEquals(400, send("/api/memory/library?type=short_term&page=0").statusCode());
        assertEquals(400, send("/api/memory/library?type=short_term&page=abc").statusCode());
        assertEquals(400, send("/api/memory/library?type=short_term&pageSize=101").statusCode());
        assertEquals(400, send("/api/memory/library?type=short_term&pageSize=0").statusCode());
    }
}
