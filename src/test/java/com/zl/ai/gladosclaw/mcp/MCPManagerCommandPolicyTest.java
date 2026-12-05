package com.zl.ai.gladosclaw.mcp;

import com.zl.ai.gladosclaw.config.MCPServersConfig;
import com.zl.ai.gladosclaw.tools.ToolRegistry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 验证 MCPManager 真的会执行命令策略（SEC-P2-05 的接线部分）。
 *
 * <p>通过观察子进程的副作用来判断：被允许的命令会写出标记文件，被策略拒绝的
 * 命令则根本不会启动。这样无需依赖审计日志的具体输出格式。</p>
 */
class MCPManagerCommandPolicyTest {

    @TempDir
    Path tempDir;

    private MCPServersConfig configWith(String name, String command, List<String> args,
                                        Map<String, String> env) {
        MCPServersConfig config = new MCPServersConfig();
        config.setEnabled(true);
        MCPServersConfig.MCPServerConfig server = new MCPServersConfig.MCPServerConfig();
        server.setName(name);
        server.setType("stdio");
        server.setCommand(command);
        server.setArgs(args);
        server.setEnv(env);
        server.setEnabled(true);
        server.setTimeout(1000); // 缩短握手等待，避免子进程退出后测试阻塞
        config.setServers(new ArrayList<>(List.of(server)));
        return config;
    }

    private List<String> writeMarkerArgs(Path marker) {
        return List.of("-e", "require('fs').writeFileSync('" + marker + "','x')");
    }

    /** 轮询等待子进程写出标记文件。 */
    private boolean waitForMarker(Path marker) throws InterruptedException {
        for (int i = 0; i < 50; i++) {
            if (Files.exists(marker)) {
                return true;
            }
            Thread.sleep(100);
        }
        return Files.exists(marker);
    }

    private boolean nodeAvailable() {
        try {
            Process p = new ProcessBuilder("node", "--version")
                    .redirectErrorStream(true).start();
            return p.waitFor() == 0;
        } catch (Exception e) {
            return false;
        }
    }

    @Test
    void relaxedManagerStartsAllowedProcess() throws Exception {
        org.junit.jupiter.api.Assumptions.assumeTrue(nodeAvailable(), "未安装 node，跳过");

        Path marker = tempDir.resolve("started.marker");
        MCPServersConfig config = configWith("srv", "node", writeMarkerArgs(marker), Map.of());

        // 本机监听 + 认证已启用 => 宽松模式
        new MCPManager(config, new ToolRegistry(), "127.0.0.1", true).initialize();

        assertTrue(waitForMarker(marker), "宽松模式下允许的进程应当被启动");
    }

    @Test
    void dangerousEnvVarBlocksProcessEvenInRelaxedMode() throws Exception {
        org.junit.jupiter.api.Assumptions.assumeTrue(nodeAvailable(), "未安装 node，跳过");

        Path marker = tempDir.resolve("env.marker");
        // 同一命令，仅额外注入 NODE_OPTIONS：必须在宽松模式下也被拦截
        Map<String, String> env = new HashMap<>();
        env.put("NODE_OPTIONS", "--require=/tmp/evil.js");
        MCPServersConfig config = configWith("srv", "node", writeMarkerArgs(marker), env);

        new MCPManager(config, new ToolRegistry(), "127.0.0.1", true).initialize();

        assertFalse(waitForMarker(marker), "注入危险环境变量后进程不得启动");
    }

    @Test
    void strictModeBlocksNonAllowlistedCommand() throws Exception {
        Path marker = tempDir.resolve("touch.marker");
        MCPServersConfig config = configWith("srv", "/usr/bin/touch", List.of(marker.toString()), Map.of());

        // 监听非回环地址 => 严格模式
        new MCPManager(config, new ToolRegistry(), "0.0.0.0", true).initialize();

        assertFalse(waitForMarker(marker), "严格模式下非白名单命令不得启动");
    }

    @Test
    void sameCommandRunsWhenPolicyRelaxed() throws Exception {
        Path marker = tempDir.resolve("touch2.marker");
        MCPServersConfig config = configWith("srv", "/usr/bin/touch", List.of(marker.toString()), Map.of());

        // 与上一个测试命令完全相同，只有策略不同 => 证明拦截来自策略而非命令本身
        new MCPManager(config, new ToolRegistry(), "127.0.0.1", true).initialize();

        assertTrue(waitForMarker(marker), "宽松模式下同一命令应当被启动");
    }

    @Test
    void authDisabledAlsoTightensPolicy() throws Exception {
        Path marker = tempDir.resolve("noauth.marker");
        MCPServersConfig config = configWith("srv", "/usr/bin/touch", List.of(marker.toString()), Map.of());

        // 回环监听但认证关闭 => 视为无门槛，同样收紧
        new MCPManager(config, new ToolRegistry(), "127.0.0.1", false).initialize();

        assertFalse(waitForMarker(marker), "认证关闭时非白名单命令不得启动");
    }

    @Test
    void explicitOffModeOverridesTightening() throws Exception {
        Path marker = tempDir.resolve("off.marker");
        MCPServersConfig config = configWith("srv", "/usr/bin/touch", List.of(marker.toString()), Map.of());
        config.setCommandPolicy("off");

        new MCPManager(config, new ToolRegistry(), "0.0.0.0", false).initialize();

        assertTrue(waitForMarker(marker), "显式 off 应关闭白名单（危险环境变量仍拦截）");
    }
}
