package com.zl.ai.gladosclaw.web.handler;

import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpExchange;
import com.zl.ai.gladosclaw.agent.AgentRuntime;
import com.zl.ai.gladosclaw.config.Config;
import com.zl.ai.gladosclaw.config.DreamingConfig;
import com.zl.ai.gladosclaw.memory.MemoryStore;
import com.zl.ai.gladosclaw.web.SecurityMiddleware;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 需求 §5.3 / §6.5 / §11：自动化 API 只暴露模式与预设档位，
 * 不接受阈值、不接受 promoted、不存在写入档位。
 */
class MemoryHandlerAutomationTest {

    @TempDir
    Path tempDir;

    private Config config;

    /**
     * 本类会走 {@code WebUtils.saveConfig} → {@code ConfigLoader.getConfigPath()}，
     * 即直接写 {@code $user.home/.glados/config.json}。真实事故（2026-09-28）正是
     * 本类在全局 home 沙箱失效时把开发者配置覆盖成了测试夹具，因此这里自己做一层
     * 兜底隔离：即使 {@code IsolatedHomeExtension} 没生效，也绝不写真实 home。
     */
    @org.junit.jupiter.api.BeforeAll
    static void isolateUserHome() {
        System.setProperty("user.home",
                Path.of(System.getProperty("java.io.tmpdir"), "glados-automation-test-home")
                        .toString());
    }

    private HttpExchange exchange(String method, String path, String body) {
        HttpExchange exchange = mock(HttpExchange.class);
        when(exchange.getRequestMethod()).thenReturn(method);
        when(exchange.getRequestURI()).thenReturn(URI.create(path));
        when(exchange.getRequestHeaders()).thenReturn(new Headers());
        when(exchange.getResponseHeaders()).thenReturn(new Headers());
        when(exchange.getRequestBody()).thenReturn(
                new ByteArrayInputStream((body == null ? "" : body).getBytes(StandardCharsets.UTF_8)));
        when(exchange.getResponseBody()).thenReturn(new ByteArrayOutputStream());
        return exchange;
    }

    private String handle(HttpExchange exchange) throws Exception {
        config = new Config();
        config.getAgent().setWorkspace(tempDir.toString());
        SecurityMiddleware security = mock(SecurityMiddleware.class);
        when(security.preCheck(any())).thenReturn(true);
        AgentRuntime runtime = mock(AgentRuntime.class);
        when(runtime.getMemoryStore()).thenReturn(new MemoryStore(tempDir.toString()));
        new MemoryHandler(config, security, runtime).handle(exchange);
        return ((ByteArrayOutputStream) exchange.getResponseBody()).toString(StandardCharsets.UTF_8);
    }

    @Test
    void statusExposesPolicyAndDeclaresNoWriteMode() throws Exception {
        String body = handle(exchange("GET", "/api/memory/automation", null));

        assertTrue(body.contains("\"mode\":\"shadow\""), body);
        assertTrue(body.contains("\"writesMemory\":false"), "必须声明本阶段不写入记忆：" + body);
        assertTrue(body.contains("\"tier\":\"conservative\""), body);
        assertTrue(body.contains("strategyVersion"), body);
        assertTrue(body.contains("thresholds"), body);
        assertTrue(body.contains("availableTiers"), body);
        assertTrue(body.contains("recentDecisions"), body);
        // 模式只有 off/shadow 两个可选值——不暴露任何写入档位
        assertFalse(body.contains("auto_promote"), body);
    }

    @Test
    void tierChangeAcceptsPresetNameOnly() throws Exception {
        String body = handle(exchange("POST", "/api/memory/automation/tier", "{\"tier\":\"eager\"}"));

        assertTrue(body.contains("\"tier\":\"eager\""), body);
        assertEquals(DreamingConfig.Automation.TIER_EAGER, config.getDreaming().getAutomation().getTier());
        // 档位由服务端推导阈值，客户端不传数值
        assertEquals(0.5, config.getDreaming().getAutomation().getMinScore());
    }

    @Test
    void tierChangeRejectsUnknownPreset() throws Exception {
        String body = handle(exchange("POST", "/api/memory/automation/tier", "{\"tier\":\"yolo\"}"));

        assertTrue(body.contains("不支持的档位"), body);
        assertEquals(DreamingConfig.Automation.TIER_CONSERVATIVE,
                config.getDreaming().getAutomation().getTier(), "非法档位不得改变配置");
    }

    @Test
    void tierChangeRejectsClientSuppliedThresholds() throws Exception {
        // §5.3 / §6.5：阈值只能由服务端推导，客户端不得直接传
        String body = handle(exchange("POST", "/api/memory/automation/tier",
                "{\"tier\":\"eager\",\"minScore\":0.01}"));

        assertTrue(body.contains("只支持修改 tier"), body);
        assertEquals(0.75, config.getDreaming().getAutomation().getMinScore(),
                "被拒绝的请求不得改动阈值");
    }

    @Test
    void tierChangeRejectsModeEscalation() throws Exception {
        // 关键门禁：不能通过档位接口顺手打开自动写入
        String body = handle(exchange("POST", "/api/memory/automation/tier",
                "{\"tier\":\"eager\",\"mode\":\"auto_promote\"}"));

        assertTrue(body.contains("只支持修改 tier"), body);
        assertEquals(DreamingConfig.Automation.MODE_SHADOW,
                config.getDreaming().getAutomation().getMode());
    }

    @Test
    void shadowEvaluateReportsSummaryWithoutWritingMemory() throws Exception {
        MemoryStore store = new MemoryStore(tempDir.toString());
        String body = handle(exchange("POST", "/api/memory/automation/shadow/evaluate", "{}"));

        assertTrue(body.contains("\"summary\""), body);
        assertTrue(body.contains("wouldPromote"), body);
        assertTrue(store.getLongTermEntries().isEmpty(), "按需评估不得写入长期记忆");
    }

    @Test
    void shadowEvaluateIsRefusedWhenModeIsOff() throws Exception {
        config = new Config();
        config.getAgent().setWorkspace(tempDir.toString());
        config.getDreaming().getAutomation().setMode(DreamingConfig.Automation.MODE_OFF);

        HttpExchange exchange = exchange("POST", "/api/memory/automation/shadow/evaluate", "{}");
        SecurityMiddleware security = mock(SecurityMiddleware.class);
        when(security.preCheck(any())).thenReturn(true);
        AgentRuntime runtime = mock(AgentRuntime.class);
        when(runtime.getMemoryStore()).thenReturn(new MemoryStore(tempDir.toString()));
        new MemoryHandler(config, security, runtime).handle(exchange);

        String body = ((ByteArrayOutputStream) exchange.getResponseBody()).toString(StandardCharsets.UTF_8);
        assertTrue(body.contains("影子评估未启用"), body);
    }

    @Test
    void unknownAutomationSubpathIsNotFound() throws Exception {
        String body = handle(exchange("POST", "/api/memory/automation/promote-everything", "{}"));

        assertNotNull(body);
        assertFalse(body.contains("summary"), "未定义的自动化子路径不得被当作有效操作：" + body);
    }
}
