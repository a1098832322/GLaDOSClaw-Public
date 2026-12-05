package com.zl.ai.gladosclaw.tools;

import com.sun.net.httpserver.HttpServer;
import com.zl.ai.gladosclaw.agent.AgentExecutionContext;
import com.zl.ai.gladosclaw.config.Config;
import com.zl.ai.gladosclaw.providers.LLMProvider;
import com.zl.ai.gladosclaw.security.OperationDescriptor;
import com.zl.ai.gladosclaw.security.SecurityApprovalService;
import com.zl.ai.gladosclaw.webtools.BuiltinFetchProvider;
import com.zl.ai.gladosclaw.webtools.PrivateNetworkAudit;
import com.zl.ai.gladosclaw.webtools.PrivateNetworkPolicy;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

/**
 * {@code web_fetch} 工具路径的内网强确认（需求 §10.4.4 / §10.4.5）。
 *
 * <p>模型直接调用内置抓取时没有页面级确认框，此前只会拿到一句"需要确认"的工具
 * 错误——用户看不到任何可点的东西。这里断言缺口已闭合：命中内网地址时打开真实
 * 审批卡（带具体地址、地址类型与模型外发提示），用户批准后本次抓取成功、拒绝则
 * 取消；没有审批通道时 fail closed 并指向白名单入口；云元数据地址永不成为可确认
 * 的卡片。</p>
 *
 * <h2>运行方式</h2>
 * <pre>mvn test -Dtest=WebFetchToolPrivateConfirmationTest</pre>
 */
@DisplayName("web_fetch 内网强确认测试")
class WebFetchToolPrivateConfirmationTest {

    @TempDir
    Path tempDir;

    private HttpServer server;

    @BeforeEach
    void startServer() throws IOException {
        server = HttpServer.create(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 0);
        byte[] payload = "loopback-content".getBytes(StandardCharsets.UTF_8);
        server.createContext("/", exchange -> {
            exchange.sendResponseHeaders(200, payload.length);
            exchange.getResponseBody().write(payload);
            exchange.close();
        });
        server.start();
    }

    @AfterEach
    void stopServer() {
        server.stop(0);
    }

    private String loopbackUrl() {
        return "http://127.0.0.1:" + server.getAddress().getPort() + "/doc.md";
    }

    private String loopbackHostPort() {
        return "127.0.0.1:" + server.getAddress().getPort();
    }

    private WebFetchTool tool(Config config) {
        PrivateNetworkPolicy policy = new PrivateNetworkPolicy(
                config, () -> { }, new PrivateNetworkAudit(tempDir));
        BuiltinFetchProvider provider = new BuiltinFetchProvider(1000, policy);
        return new WebFetchTool(() -> provider);
    }

    /** 带主对话模型的配置：确认说明必须点名是哪个模型会把内网数据带走。 */
    private static Config configWithModel() {
        Config config = new Config();
        config.getAgent().setProvider("openai");
        config.getAgent().setModel("gpt-4o");
        return config;
    }

    private static AgentExecutionContext context() {
        return new AgentExecutionContext(mock(LLMProvider.class), "openai", "gpt-4o",
                10, 4096, 128_000, false, 0.7, 1, null, null, 0L, null, null,
                "exec-1", "", "root-1", "actor-1", "tenant-1", "project-1", "web:s1");
    }

    private static SecurityApprovalService.PendingApproval awaitPending(
            SecurityApprovalService approvals) throws Exception {
        for (int i = 0; i < 600; i++) {
            SecurityApprovalService.PendingApproval pending = approvals.getPending().stream()
                    .findFirst().orElse(null);
            if (pending != null) {
                return pending;
            }
            Thread.sleep(5);
        }
        throw new AssertionError("内网确认没有创建审批卡");
    }

    @Test
    @DisplayName("没有可用审批通道时 fail closed，并指向白名单入口")
    void withoutApprovalChannelFailsClosed() {
        WebFetchTool tool = tool(new Config());

        String result = tool.execute(Map.of("url", loopbackUrl()));

        assertTrue(result.startsWith("错误:"), result);
        assertTrue(result.contains(loopbackHostPort()), result);
        assertTrue(result.contains("内网"), result);
        assertTrue(result.contains("白名单"), "必须告诉用户怎么长期放行：" + result);
    }

    @Test
    @DisplayName("批准后本次抓取成功：审批卡带地址与模型外发提示，且不写白名单")
    void approvedConfirmationFetchesLoopbackTarget() throws Exception {
        Config config = configWithModel();
        WebFetchTool tool = tool(config);
        SecurityApprovalService approvals = new SecurityApprovalService();
        approvals.setTimeoutMillis(5_000);

        AtomicReference<String> result = new AtomicReference<>();
        Thread worker = new Thread(() -> {
            tool.setInternalApprovalContext(approvals, "web:s1", context());
            result.set(tool.execute(Map.of("url", loopbackUrl())));
        });
        worker.start();

        SecurityApprovalService.PendingApproval pending = awaitPending(approvals);
        assertNotNull(pending.operation, "审批卡必须带结构化操作");
        assertEquals("web_fetch", pending.operation.toolId());
        assertEquals("private-network", pending.operation.action());
        assertEquals(OperationDescriptor.OperationKind.NETWORK_REQUEST,
                pending.operation.operationKind());
        assertEquals(OperationDescriptor.Risk.HIGH, pending.operation.risk());
        assertEquals(List.of(loopbackHostPort()), pending.operation.networkTargets());
        assertTrue(pending.operation.forceConfirmation(),
                "内网确认不能被审批模式静默跳过");
        // §10.4.5：确认依据必须写清具体地址、地址类型与模型外发提示。
        assertTrue(pending.justification.contains(loopbackHostPort()), pending.justification);
        assertTrue(pending.justification.contains("回环"), pending.justification);
        assertTrue(pending.justification.contains("gpt-4o"), pending.justification);

        assertTrue(approvals.resolve(pending.id, true));
        worker.join(5_000);
        assertFalse(worker.isAlive());
        assertTrue(result.get().contains("loopback-content"), result.get());
        // 「仅允许这一次」只覆盖本次抓取：白名单保持为空，下次仍需确认。
        List<String> hosts = config.getTools().getWeb().getAllowPrivateNetwork().getHosts();
        assertTrue(hosts == null || hosts.isEmpty(), "单次确认不得写入白名单：" + hosts);
    }

    @Test
    @DisplayName("用户拒绝后抓取取消，不再发出请求")
    void deniedConfirmationCancelsFetch() throws Exception {
        WebFetchTool tool = tool(new Config());
        SecurityApprovalService approvals = new SecurityApprovalService();
        approvals.setTimeoutMillis(5_000);

        AtomicReference<String> result = new AtomicReference<>();
        Thread worker = new Thread(() -> {
            tool.setInternalApprovalContext(approvals, "web:s1", context());
            result.set(tool.execute(Map.of("url", loopbackUrl())));
        });
        worker.start();

        SecurityApprovalService.PendingApproval pending = awaitPending(approvals);
        assertTrue(approvals.resolve(pending.id, false));
        worker.join(5_000);
        assertFalse(worker.isAlive());
        assertTrue(result.get().startsWith("错误:"), result.get());
        assertTrue(result.get().contains("未获批准"), result.get());
        assertFalse(result.get().contains("loopback-content"), result.get());
    }

    @Test
    @DisplayName("云元数据地址永久硬禁：不生成可确认的审批卡")
    void metadataAddressNeverBecomesConfirmable() {
        WebFetchTool tool = tool(new Config());
        SecurityApprovalService approvals = new SecurityApprovalService();
        approvals.setTimeoutMillis(1_000);
        tool.setInternalApprovalContext(approvals, "web:s1", context());

        String result = tool.execute(Map.of("url", "http://169.254.169.254/latest/meta-data/"));

        assertTrue(result.startsWith("错误:"), result);
        assertTrue(result.contains("元数据"), result);
        assertTrue(approvals.getPending().isEmpty(), "元数据地址不得进入确认流程");
    }
}
