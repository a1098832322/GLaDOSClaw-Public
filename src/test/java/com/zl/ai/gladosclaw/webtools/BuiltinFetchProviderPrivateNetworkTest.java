package com.zl.ai.gladosclaw.webtools;

import com.sun.net.httpserver.HttpServer;
import com.zl.ai.gladosclaw.config.Config;
import com.zl.ai.gladosclaw.security.SsrfGuard;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 内置抓取（{@link BuiltinFetchProvider}）的内网确认闸门（需求 §10.4）。
 *
 * <p>覆盖：policy 确认后经 allowPrivate 通路抓取回环夹具成功；云元数据地址在
 * allowPrivate 通路下依然硬禁；缺确认抛 {@link PrivateNetworkConfirmationRequiredException}；
 * policy 缺失时保持原 SsrfGuard 全量校验路径（fail closed）。</p>
 */
class BuiltinFetchProviderPrivateNetworkTest {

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

    private PrivateNetworkPolicy policy(Config config) {
        return new PrivateNetworkPolicy(config, () -> { }, new PrivateNetworkAudit(tempDir));
    }

    private String serverUrl() {
        return "http://127.0.0.1:" + server.getAddress().getPort() + "/doc.md";
    }

    @Test
    void metadataAddressIsHardBlockedEvenWithPolicyPresent() {
        BuiltinFetchProvider provider = new BuiltinFetchProvider(1000, policy(new Config()));

        // 策略层 BLOCKED：任何确认选项都无法放行云元数据地址。
        for (String confirmation : new String[]{null, "ONCE", "ALWAYS"}) {
            Map<String, Object> options = new HashMap<>();
            if (confirmation != null) {
                options.put("privateConfirmation", confirmation);
            }
            WebToolException e = assertThrows(WebToolException.class,
                    () -> provider.fetch("http://169.254.169.254/latest/meta-data/", 1000, options));
            assertTrue(e.getMessage().contains("元数据"), e.getMessage());
        }
    }

    @Test
    void allowPrivatePathStillRejectsMetadataWhenPolicyBypassedAssessment() throws Exception {
        // 评估层被绕过（如白名单外直连字面 IP）时，工具层 allowPrivate 通路
        // 仍要硬禁元数据地址：这是 SsrfGuard.isMetadataAddress 的直接契约。
        assertTrue(SsrfGuard.isMetadataAddress(InetAddress.getByName("169.254.169.254")));
        assertTrue(SsrfGuard.isMetadataAddress(InetAddress.getByName("[fd00:ec2::254]")));
        assertTrue(SsrfGuard.isMetadataAddress(
                InetAddress.getByName("::ffff:169.254.169.254")));
        assertFalse(SsrfGuard.isMetadataAddress(InetAddress.getByName("127.0.0.1")));
        assertFalse(SsrfGuard.isMetadataAddress(InetAddress.getByName("8.8.8.8")));
    }

    @Test
    void missingConfirmationThrowsConflictException() {
        BuiltinFetchProvider provider = new BuiltinFetchProvider(1000, policy(new Config()));

        PrivateNetworkConfirmationRequiredException e = assertThrows(
                PrivateNetworkConfirmationRequiredException.class,
                () -> provider.fetch(serverUrl(), 1000));
        assertEquals("builtin", e.getDescriptorId());
        assertNotNull(e.getAssessment());
        assertEquals("127.0.0.1:" + server.getAddress().getPort(),
                e.getAssessment().hostPort());
    }

    @Test
    void confirmedLoopbackFetchSucceedsWithAllowPrivatePath() throws Exception {
        BuiltinFetchProvider provider = new BuiltinFetchProvider(1000, policy(new Config()));
        Map<String, Object> options = new HashMap<>();
        options.put("privateConfirmation", "ALWAYS");

        WebFetchResult result = provider.fetch(serverUrl(), 1000, options);

        assertEquals(200, result.status());
        assertEquals("loopback-content", result.text());
        // 确认已记账，且 ALWAYS 已写入白名单（下次评估直接 ALLOW）。
        assertEquals(Boolean.TRUE, options.get("_confirmationRecorded"));
    }

    @Test
    void nullPolicyKeepsFailClosedLoopbackRejection() {
        BuiltinFetchProvider provider = new BuiltinFetchProvider(1000, null);

        // 未注入策略时走原 SsrfGuard 全量校验：回环仍被拒绝，不抛确认冲突。
        WebToolException e = assertThrows(WebToolException.class,
                () -> provider.fetch(serverUrl(), 1000));
        assertFalse(e instanceof PrivateNetworkConfirmationRequiredException);
        assertTrue(e.getMessage().contains("SSRF") || e.getMessage().contains("受限")
                || e.getMessage().contains("守卫"), e.getMessage());
    }

    @Test
    void confirmAlwaysIsRecordedOncePerOptionsMap() throws Exception {
        Config config = new Config();
        PrivateNetworkPolicy policy = policy(config);
        BuiltinFetchProvider provider = new BuiltinFetchProvider(1000, policy);

        // 第一次：缺确认 → 冲突异常。
        assertThrows(PrivateNetworkConfirmationRequiredException.class,
                () -> provider.fetch(serverUrl(), 1000));
        assertFalse(config.getTools().getWeb().getAllowPrivateNetwork().isEnabled());

        // 第二次：带 ALWAYS 确认 → 放行并写白名单。
        Map<String, Object> options = new HashMap<>();
        options.put("privateConfirmation", "ALWAYS");
        assertEquals("loopback-content", provider.fetch(serverUrl(), 1000, options).text());
        assertTrue(config.getTools().getWeb().getAllowPrivateNetwork().getHosts()
                .contains("127.0.0.1:" + server.getAddress().getPort()));

        // 重试携带同一 options：_confirmationRecorded 防止重复记账。
        assertEquals("loopback-content", provider.fetch(serverUrl(), 1000, options).text());
    }
}
