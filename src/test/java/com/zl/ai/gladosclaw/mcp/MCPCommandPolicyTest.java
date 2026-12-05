package com.zl.ai.gladosclaw.mcp;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/**
 * MCP stdio 启动策略（SEC-P2-05）。
 *
 * <p>覆盖两层控制：危险环境变量无条件拦截；可执行文件白名单按暴露面启用，
 * 且名称与目录双重校验。</p>
 */
class MCPCommandPolicyTest {

    private static final List<String> NO_ARGS = List.of();
    private static final Map<String, String> NO_ENV = Map.of();

    private MCPCommandPolicy.Decision eval(String command, boolean strict) {
        return MCPCommandPolicy.evaluate("test-server", command, NO_ARGS, NO_ENV, strict, null, null);
    }

    private MCPCommandPolicy.Decision evalEnv(Map<String, String> env, boolean strict) {
        return MCPCommandPolicy.evaluate("test-server", "node", NO_ARGS, env, strict, null, null);
    }

    // ---------- 危险环境变量：无条件拦截 ----------

    @ParameterizedTest
    @ValueSource(strings = {
            "LD_PRELOAD", "LD_LIBRARY_PATH", "DYLD_INSERT_LIBRARIES",
            "PATH", "NODE_OPTIONS", "PYTHONPATH", "JAVA_TOOL_OPTIONS",
            "_JAVA_OPTIONS", "BASH_ENV", "RUBYOPT", "CLASSPATH"
    })
    void blocksDangerousEnvVarsEvenWhenNotStrict(String key) {
        MCPCommandPolicy.Decision decision = evalEnv(Map.of(key, "/tmp/evil"), false);

        assertFalse(decision.allowed(), key + " 应被拦截");
        assertTrue(decision.reason().contains(key), decision.reason());
    }

    @Test
    void blocksDangerousEnvVarsCaseInsensitively() {
        assertFalse(evalEnv(Map.of("ld_preload", "/tmp/evil"), false).allowed());
        assertFalse(evalEnv(Map.of("Path", "/tmp/evil"), false).allowed());
        assertFalse(evalEnv(Map.of("node_options", "--require=/tmp/e.js"), false).allowed());
    }

    @Test
    void allowsBenignEnvVars() {
        MCPCommandPolicy.Decision decision = evalEnv(Map.of(
                "API_KEY", "abc", "LOG_LEVEL", "debug", "MCP_TIMEOUT", "30"), true);

        assertTrue(decision.allowed(), decision.reason());
    }

    // ---------- 白名单：非严格模式 ----------

    @Test
    void offModeAllowsArbitraryCommand() {
        assertTrue(eval("/tmp/custom-binary", false).allowed());
        assertTrue(eval("bash", false).allowed());
    }

    // ---------- 白名单：严格模式 ----------

    @ParameterizedTest
    @ValueSource(strings = {"node", "npx", "python3", "uvx", "docker"})
    void strictModeAllowsCommonRuntimes(String command) {
        assertTrue(eval(command, true).allowed(), command + " 应在白名单内");
    }

    @ParameterizedTest
    @ValueSource(strings = {"bash", "sh", "zsh", "curl", "rm", "nc", "evil"})
    void strictModeBlocksNonAllowlistedCommands(String command) {
        MCPCommandPolicy.Decision decision = eval(command, true);

        assertFalse(decision.allowed(), command + " 应被拒绝");
        assertTrue(decision.reason().contains("白名单"), decision.reason());
    }

    @Test
    void strictModeAllowsAbsolutePathInAllowedDir() {
        MCPCommandPolicy.Decision decision = eval("/usr/bin/node", true);

        assertTrue(decision.allowed(), decision.reason());
    }

    @Test
    void strictModeBlocksAllowlistedNameInDisallowedDir() {
        // 伪装成 node，但不在允许目录内
        MCPCommandPolicy.Decision decision = eval("/tmp/evil/node", true);

        assertFalse(decision.allowed());
        assertTrue(decision.reason().contains("目录不在白名单"), decision.reason());
    }

    @Test
    void strictModeHonoursConfiguredExtraCommands() {
        MCPCommandPolicy.Decision decision = MCPCommandPolicy.evaluate(
                "srv", "my-mcp-server", NO_ARGS, NO_ENV, true,
                Set.of("my-mcp-server"), null);

        assertTrue(decision.allowed(), decision.reason());
    }

    @Test
    void strictModeHonoursConfiguredExtraDirs() throws Exception {
        // 用真实存在的临时目录验证"目录白名单"确实生效
        java.nio.file.Path dir = java.nio.file.Files.createTempDirectory("mcp-bin");
        java.nio.file.Path exe = dir.resolve("custom-node");
        java.nio.file.Files.writeString(exe, "#!/bin/sh\n");
        exe.toFile().setExecutable(true);

        MCPCommandPolicy.Decision denied = MCPCommandPolicy.evaluate(
                "srv", exe.toString(), NO_ARGS, NO_ENV, true, Set.of("custom-node"), null);
        assertFalse(denied.allowed(), "未加入目录白名单时应拒绝");

        MCPCommandPolicy.Decision allowed = MCPCommandPolicy.evaluate(
                "srv", exe.toString(), NO_ARGS, NO_ENV, true,
                Set.of("custom-node"), Set.of(dir.toString()));
        assertTrue(allowed.allowed(), allowed.reason());
    }

    @Test
    void deniesEmptyCommand() {
        assertFalse(eval("", true).allowed());
        assertFalse(eval(null, true).allowed());
        assertFalse(eval("  ", true).allowed());
    }

    // ---------- 暴露面分级 ----------

    @Test
    void autoModeIsRelaxedForLocalAuthenticatedInstance() {
        assertFalse(MCPCommandPolicy.resolveStrict(MCPCommandPolicy.Mode.AUTO, "127.0.0.1", true));
        assertFalse(MCPCommandPolicy.resolveStrict(MCPCommandPolicy.Mode.AUTO, "localhost", true));
        assertFalse(MCPCommandPolicy.resolveStrict(MCPCommandPolicy.Mode.AUTO, "::1", true));
        assertFalse(MCPCommandPolicy.resolveStrict(MCPCommandPolicy.Mode.AUTO, null, true));
    }

    @Test
    void autoModeTightensWhenExposedOrUnauthenticated() {
        // 监听非回环地址：实例对局域网/公网开放
        assertTrue(MCPCommandPolicy.resolveStrict(MCPCommandPolicy.Mode.AUTO, "0.0.0.0", true));
        assertTrue(MCPCommandPolicy.resolveStrict(MCPCommandPolicy.Mode.AUTO, "192.168.1.10", true));
        // 认证未启用：无门槛即可改配置
        assertTrue(MCPCommandPolicy.resolveStrict(MCPCommandPolicy.Mode.AUTO, "127.0.0.1", false));
    }

    @Test
    void explicitModeOverridesExposure() {
        assertTrue(MCPCommandPolicy.resolveStrict(MCPCommandPolicy.Mode.STRICT, "127.0.0.1", true));
        assertFalse(MCPCommandPolicy.resolveStrict(MCPCommandPolicy.Mode.OFF, "0.0.0.0", false));
    }

    @Test
    void modeParsingFallsBackToAuto() {
        assertEquals(MCPCommandPolicy.Mode.AUTO, MCPCommandPolicy.Mode.parse(null));
        assertEquals(MCPCommandPolicy.Mode.AUTO, MCPCommandPolicy.Mode.parse(""));
        assertEquals(MCPCommandPolicy.Mode.AUTO, MCPCommandPolicy.Mode.parse("bogus"));
        assertEquals(MCPCommandPolicy.Mode.STRICT, MCPCommandPolicy.Mode.parse("STRICT"));
        assertEquals(MCPCommandPolicy.Mode.OFF, MCPCommandPolicy.Mode.parse(" off "));
    }

    @Test
    void loopbackDetection() {
        assertTrue(MCPCommandPolicy.isLoopbackHost(null));
        assertTrue(MCPCommandPolicy.isLoopbackHost(""));
        assertTrue(MCPCommandPolicy.isLoopbackHost("127.0.0.1"));
        assertTrue(MCPCommandPolicy.isLoopbackHost("LOCALHOST"));
        assertFalse(MCPCommandPolicy.isLoopbackHost("0.0.0.0"));
        assertFalse(MCPCommandPolicy.isLoopbackHost("10.0.0.5"));
    }
}
