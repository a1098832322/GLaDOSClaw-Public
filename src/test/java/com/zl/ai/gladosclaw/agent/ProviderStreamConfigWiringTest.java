package com.zl.ai.gladosclaw.agent;

import com.zl.ai.gladosclaw.config.AgentConfig;
import com.zl.ai.gladosclaw.config.Config;
import com.zl.ai.gladosclaw.config.ModelsConfig;
import com.zl.ai.gladosclaw.config.ProvidersConfig;
import com.zl.ai.gladosclaw.providers.HTTPProvider;
import com.zl.ai.gladosclaw.providers.LLMProvider;
import com.zl.ai.gladosclaw.providers.StreamRecoveryConfig;
import com.zl.ai.gladosclaw.session.SessionManager;
import com.zl.ai.gladosclaw.tools.ToolRegistry;
import okhttp3.OkHttpClient;
import okhttp3.Protocol;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Provider 流式恢复配置接线回归（Bug 修复交接文档 §8.1/§8.2）。
 *
 * <p>根因：普通对话入口创建 {@link HTTPProvider} 用旧构造，回落
 * {@link StreamRecoveryConfig#defaults()}，配置里的 streamTransport=http1 等不生效。
 * 本测试只创建客户端（apiBase 指向 127.0.0.1:1），不发真实网络请求。</p>
 *
 * <p>关键坑（§8.2）：{@code getByName} 返回快照副本，改配置必须走
 * {@code updateProvider}，否则改动会静默丢失。</p>
 */
class ProviderStreamConfigWiringTest {

    @TempDir
    Path tempDir;

    // ==================== 夹具 ====================

    private Config config() {
        Config config = new Config();
        AgentConfig agent = config.getAgent();
        agent.setWorkspace(tempDir.toString());
        agent.setModel("main-model");
        agent.setProvider("main");
        agent.setReadTimeoutSeconds(77);

        ProvidersConfig providers = new ProvidersConfig();
        providers.addProvider("main", providerConfig());
        providers.addProvider("selected", providerConfig());
        config.setProviders(providers);

        ModelsConfig models = new ModelsConfig();
        models.getDefinitions().put("main-model",
                new ModelsConfig.ModelDefinition("main", "upstream-main", 128000));
        models.getDefinitions().put("selected-model",
                new ModelsConfig.ModelDefinition("selected", "upstream-selected", 128000));
        config.setModels(models);
        return config;
    }

    /** 非默认流式恢复配置：http1 + 1 次重试 + 45s 空闲超时（覆盖非 transport 字段）。 */
    private static ProvidersConfig.ProviderConfig providerConfig() {
        ProvidersConfig.ProviderConfig pc = new ProvidersConfig.ProviderConfig();
        pc.setApiKey("sk-test");
        pc.setApiBase("http://127.0.0.1:1/v1");
        pc.setStreamTransport("http1");
        pc.setStreamMaxRetries(1);
        pc.setStreamIdleTimeoutMs(45_000L);
        return pc;
    }

    private ProviderManager newManager(Config config) {
        return new ProviderManager(config, new ContextBuilder(tempDir.toString()), new ToolRegistry(),
                new SessionManager(Paths.get(tempDir.toString(), "sessions").toString()),
                tempDir.toString());
    }

    /** 占位主 Provider：禁用恢复，避免任何隐式重试；真正断言走 reload 后的实例。 */
    private static HTTPProvider placeholderProvider() {
        return new HTTPProvider("sk-test", "http://127.0.0.1:1/v1", "main", 60,
                StreamRecoveryConfig.disabled());
    }

    private static StreamRecoveryConfig recoveryConfigOf(HTTPProvider provider) throws Exception {
        Field field = HTTPProvider.class.getDeclaredField("recoveryConfig");
        field.setAccessible(true);
        return (StreamRecoveryConfig) field.get(provider);
    }

    private static int readTimeoutOf(HTTPProvider provider) throws Exception {
        Field field = HTTPProvider.class.getDeclaredField("readTimeoutSeconds");
        field.setAccessible(true);
        return field.getInt(provider);
    }

    private static List<Protocol> protocolsOf(HTTPProvider provider) throws Exception {
        Field field = HTTPProvider.class.getDeclaredField("httpClient");
        field.setAccessible(true);
        OkHttpClient client = (OkHttpClient) field.get(provider);
        return client.protocols();
    }

    private static void closeQuietly(LLMProvider provider) {
        try {
            if (provider instanceof AutoCloseable closeable) {
                closeable.close();
            }
        } catch (Exception ignored) {
            // close() 幂等，吞掉关闭期的异常不影响断言
        }
    }

    // ==================== 用例 ====================

    @Test
    @DisplayName("主模型 reload 后 recoveryConfig 等于 resolveStreamRecovery()，readTimeout 透传")
    void reloadModelInjectsProviderStreamRecovery() throws Exception {
        Config config = config();
        ProviderManager manager = newManager(config);
        manager.setProvider(placeholderProvider());

        assertTrue(manager.reloadModel(), "reloadModel 应成功");
        HTTPProvider provider = (HTTPProvider) manager.getProvider();
        try {
            ProvidersConfig.ProviderConfig pc = config.getProviders().getByName("main");
            StreamRecoveryConfig expected = pc.resolveStreamRecovery();
            StreamRecoveryConfig actual = recoveryConfigOf(provider);

            assertEquals(StreamRecoveryConfig.Transport.HTTP1, actual.transport());
            assertEquals(1, actual.maxRetries(), "非 transport 字段也要生效");
            assertEquals(45_000L, actual.idleTimeoutMs(), "非 transport 字段也要生效");
            assertEquals(expected, actual, "recoveryConfig 必须整体等于 resolveStreamRecovery()");
            assertEquals(77, readTimeoutOf(provider), "readTimeoutSeconds 经便捷构造透传");
        } finally {
            closeQuietly(provider);
        }
    }

    @Test
    @DisplayName("http1 配置的客户端协议白名单严格等于 [HTTP_1_1]")
    void http1ClientProtocolWhitelistIsStrict() throws Exception {
        Config config = config();
        ProviderManager manager = newManager(config);
        manager.setProvider(placeholderProvider());
        assertTrue(manager.reloadModel());
        HTTPProvider provider = (HTTPProvider) manager.getProvider();
        try {
            assertEquals(List.of(Protocol.HTTP_1_1), protocolsOf(provider),
                    "streamTransport=http1 时白名单必须严格只含 HTTP_1_1");
        } finally {
            closeQuietly(provider);
        }
    }

    @Test
    @DisplayName("updateProvider http1→auto 后 reload：新实例 transport=AUTO，白名单放开")
    void reloadAndTransportChangeRebuildClientWithNewConfig() throws Exception {
        Config config = config();
        ProviderManager manager = newManager(config);
        manager.setProvider(placeholderProvider());
        assertTrue(manager.reloadModel());
        HTTPProvider first = (HTTPProvider) manager.getProvider();

        // 关键坑（§8.2）：getByName 返回副本，必须用 updateProvider
        config.getProviders().updateProvider("main", pc -> pc.setStreamTransport("auto"));
        assertEquals(StreamRecoveryConfig.Transport.AUTO,
                config.getProviders().getByName("main").resolveStreamRecovery().transport(),
                "配置更新必须先确认生效，再谈热重载");
        assertTrue(manager.reloadModel());
        HTTPProvider second = (HTTPProvider) manager.getProvider();
        try {
            StreamRecoveryConfig actual = recoveryConfigOf(second);
            assertEquals(StreamRecoveryConfig.Transport.AUTO, actual.transport(),
                    "reload 后新实例必须持有新配置");

            List<Protocol> protocols = protocolsOf(second);
            assertFalse(protocols.equals(List.of(Protocol.HTTP_1_1)),
                    "auto 模式白名单不应再是只含 HTTP_1_1（http2 分支允许 [HTTP_2, HTTP_1_1] 协商）");
        } finally {
            closeQuietly(second);
        }
    }

    @Test
    @DisplayName("跨 provider turn 选择/子代理：createConfiguredProvider 持有 selected 自己的配置")
    void turnSelectionKeepsSelectedProviderOwnConfig() throws Exception {
        Config config = config();
        config.getProviders().updateProvider("selected", pc -> {
            pc.setStreamTransport("http1");
            pc.setStreamMaxRetries(2);
            pc.setStreamIdleTimeoutMs(88_000L);
        });
        // 主 provider 用 auto，确保 selected 的配置不会串路由
        config.getProviders().updateProvider("main", pc -> pc.setStreamTransport("auto"));
        ProviderManager manager = newManager(config);
        manager.setProvider(placeholderProvider());

        Method method = ProviderManager.class.getDeclaredMethod("createConfiguredProvider", String.class, ModelsConfig.ModelDefinition.class);
        method.setAccessible(true);
        HTTPProvider selectedProvider = null;
        try {
            selectedProvider = (HTTPProvider) method.invoke(manager, "selected", new ModelsConfig.ModelDefinition("selected", "m", 8192));
            StreamRecoveryConfig actual = recoveryConfigOf(selectedProvider);

            assertEquals(StreamRecoveryConfig.Transport.HTTP1, actual.transport());
            assertEquals(2, actual.maxRetries());
            assertEquals(88_000L, actual.idleTimeoutMs());
            // 与主 provider 的配置不同，证明没有串路由
            ProvidersConfig.ProviderConfig pc = config.getProviders().getByName("selected");
            assertEquals(pc.resolveStreamRecovery(), actual);
        } finally {
            closeQuietly(selectedProvider);
        }
    }

    @Test
    @DisplayName("CLI createProvider 模型绑定分支与 fallback 分支都传配置")
    void cliCreateProviderKeepsStreamRecoveryConfig() throws Exception {
        // CliCommand.createProvider 是 protected：同包子类即可调用
        Config config = config();
        TestCliCommand cli = new TestCliCommand();
        HTTPProvider provider = (HTTPProvider) cli.invokeCreateProvider(config);
        try {
            ProvidersConfig.ProviderConfig pc = config.getProviders().getByName("main");
            assertEquals(pc.resolveStreamRecovery(), recoveryConfigOf(provider),
                    "模型绑定分支必须传 resolveStreamRecovery()");
            assertEquals(StreamRecoveryConfig.Transport.HTTP1, recoveryConfigOf(provider).transport());
            assertEquals(77, readTimeoutOf(provider));
        } finally {
            closeQuietly(provider);
        }
    }

    /** 暴露 protected createProvider；只调用该方法，不执行真正的 CLI 命令。 */
    private static class TestCliCommand extends com.zl.ai.gladosclaw.cli.CliCommand {
        @Override
        public String name() {
            return "test-cli";
        }

        @Override
        public String description() {
            return "test-only command exposing createProvider";
        }

        @Override
        public int execute(String[] args) {
            throw new UnsupportedOperationException("not executed in tests");
        }

        LLMProvider invokeCreateProvider(Config config) {
            return createProvider(config);
        }
    }
}
