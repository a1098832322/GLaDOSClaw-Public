package com.zl.ai.gladosclaw.config;

import com.zl.ai.gladosclaw.evolution.EvolutionConfig;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Config 配置类单元测试
 *
 * <h2>学习目标</h2>
 * <ul>
 *   <li>使用 @TempDir 创建临时目录进行文件操作测试</li>
 *   <li>测试配置类的默认值</li>
 *   <li>测试配置的序列化和反序列化</li>
 * </ul>
 *
 * <h2>运行方式</h2>
 * <pre>
 * mvn test -Dtest=ConfigTest
 * </pre>
 */
@DisplayName("Config 配置类测试")
class ConfigTest {

    @TempDir
    Path tempDir;

    // ==================== Config 默认值测试 ====================

    @Test
    @DisplayName("defaultConfig: 返回有效的默认配置")
    void defaultConfig_ReturnsValidConfig() {
        Config config = Config.defaultConfig();
        
        assertNotNull(config);
        assertNotNull(config.getAgent());
        assertNotNull(config.getProviders());
        assertNotNull(config.getChannels());
        assertNotNull(config.getGateway());
        assertNotNull(config.getTools());
    }

    @Test
    @DisplayName("defaultConfig: Agent 默认值正确")
    void defaultConfig_AgentDefaults_AreCorrect() {
        Config config = Config.defaultConfig();
        AgentConfig defaults = config.getAgent();
        
        assertNotNull(defaults.getWorkspace());
        assertNotNull(defaults.getModel());
        assertTrue(defaults.getMaxTokens() > 0);
        assertTrue(defaults.getTemperature() >= 0 && defaults.getTemperature() <= 2);
        assertTrue(defaults.getMaxToolIterations() > 0);
    }

    @Test
    @DisplayName("defaultConfig: Gateway 默认值正确")
    void defaultConfig_GatewayDefaults_AreCorrect() {
        Config config = Config.defaultConfig();
        GatewayConfig gateway = config.getGateway();
        
        assertNotNull(gateway.getHost());
        assertTrue(gateway.getPort() > 0);
        assertEquals(GatewayConfig.DEFAULT_ALLOW_HOST, gateway.getHost());
        assertEquals(GatewayConfig.DEFAULT_PORT, gateway.getPort());
    }

    @Test
    @DisplayName("Agent/MCP/Evolution 默认值与回退值保持一致")
    void defaultTimeoutsAndIntervals_AreCentralized() {
        AgentConfig agent = new AgentConfig();
        assertEquals(AgentConfig.DEFAULT_READ_TIMEOUT_SECONDS, agent.getReadTimeoutSeconds());
        assertEquals(AgentConfig.DEFAULT_EXEC_TIMEOUT_SECONDS, agent.getExecTimeoutSeconds());
        assertEquals(AgentConfig.DEFAULT_HOOK_TIMEOUT_SECONDS, agent.getHookTimeoutSeconds());
        assertEquals(AgentConfig.DEFAULT_PLUGIN_BRIDGE_TIMEOUT_SECONDS,
                agent.getPluginBridgeTimeoutSeconds());
        assertEquals(AgentConfig.DEFAULT_MCP_TOOL_TIMEOUT_SECONDS, agent.getMcpToolTimeoutSeconds());
        assertEquals(AgentConfig.DEFAULT_HEARTBEAT_INTERVAL_MINUTES, agent.getHeartbeatIntervalMinutes());
        assertEquals(AgentConfig.DEFAULT_COMPRESS_RETAIN_COUNT, agent.getCompressRetainCount());
        assertEquals(com.zl.ai.gladosclaw.agent.AgentConstants.DEFAULT_COMPRESSION_INTENSITY,
                agent.getCompressIntensity());

        agent.setExecTimeoutSeconds(0);
        agent.setHookTimeoutSeconds(0);
        agent.setPluginBridgeTimeoutSeconds(0);
        agent.setMcpToolTimeoutSeconds(0);
        agent.setCompressRetainCount(0);
        assertEquals(AgentConfig.DEFAULT_EXEC_TIMEOUT_SECONDS, agent.getExecTimeoutSeconds());
        assertEquals(AgentConfig.DEFAULT_HOOK_TIMEOUT_SECONDS, agent.getHookTimeoutSeconds());
        assertEquals(AgentConfig.DEFAULT_PLUGIN_BRIDGE_TIMEOUT_SECONDS,
                agent.getPluginBridgeTimeoutSeconds());
        assertEquals(AgentConfig.DEFAULT_MCP_TOOL_TIMEOUT_SECONDS, agent.getMcpToolTimeoutSeconds());
        assertEquals(AgentConfig.DEFAULT_COMPRESS_RETAIN_COUNT, agent.getCompressRetainCount());

        agent.setCompressIntensity("detailed");
        assertEquals("DETAILED", agent.getCompressIntensity());
        agent.setCompressIntensity("unsupported");
        assertEquals(com.zl.ai.gladosclaw.agent.AgentConstants.DEFAULT_COMPRESSION_INTENSITY,
                agent.getCompressIntensity());

        assertEquals(EvolutionConfig.DEFAULT_EVOLUTION_INTERVAL_HOURS,
                new EvolutionConfig().getEvolutionIntervalHours());
        assertEquals(MCPServersConfig.DEFAULT_TIMEOUT_MS,
                new MCPServersConfig.MCPServerConfig().getTimeout());
    }

    @Test
    @DisplayName("UpdateConfig: 默认不启用自动检查且不固化公网地址")
    void updateConfig_DefaultsAreSafe() {
        UpdateConfig update = new UpdateConfig();

        assertFalse(update.isAutoCheckEnabled());
        assertFalse(UpdateConfig.DEFAULT_UPDATE_URL.contains("172.253.67.194"));
        assertFalse(update.isAllowInsecureHttp());
    }

    // ==================== AgentConfig 测试 ====================

    @Test
    @DisplayName("AgentConfig: Getter/Setter 正常工作")
    void agentConfig_GetterSetter_Works() {
        AgentConfig defaults = new AgentConfig();
        
        defaults.setModel("gpt-4");
        defaults.setMaxTokens(4096);
        defaults.setTemperature(0.5);
        defaults.setMaxToolIterations(10);
        defaults.setHeartbeatEnabled(true);
        defaults.setRestrictToWorkspace(false);
        defaults.setNodeExecutablePath("~/.nvm/versions/node/v24.19.0/bin/node");
        defaults.setPythonExecutablePath("~/.venv/bin/python3");

        assertEquals("gpt-4", defaults.getModel());
        assertEquals(4096, defaults.getMaxTokens());
        assertEquals(0.5, defaults.getTemperature(), 0.001);
        assertEquals(10, defaults.getMaxToolIterations());
        assertTrue(defaults.isHeartbeatEnabled());
        assertFalse(defaults.isRestrictToWorkspace());
        assertEquals("~/.nvm/versions/node/v24.19.0/bin/node", defaults.getNodeExecutablePath());
        assertEquals("~/.venv/bin/python3", defaults.getPythonExecutablePath());
    }

    // ==================== ChannelsConfig 测试 ====================

    @Test
    @DisplayName("ChannelsConfig: 默认没有预置通道")
    void channelsConfig_HasNoPresetChannels() {
        ChannelsConfig channels = new ChannelsConfig();
        assertTrue(channels.getEntries().isEmpty());
    }

    // ==================== ProvidersConfig 测试 ====================

    @Test
    @DisplayName("defaultConfig: 全新安装不预置任何 Provider 与模型样例")
    void defaultConfig_HasNoPresetProvidersOrModels() {
        Config config = Config.defaultConfig();

        assertTrue(config.getProviders().getProviderNames().isEmpty(),
                "初始化不应自动生成 example-provider/dashscope 等样例提供商");
        assertTrue(config.getModels().getDefinitions().isEmpty(),
                "初始化不应自动生成挂在样例提供商下的模型");
        assertTrue(config.getAgent().getModel() == null || config.getAgent().getModel().isBlank(),
                "未配置模型时不应留下指向样例模型的默认值");
    }

    @Test
    @DisplayName("ProvidersConfig: 新建实例为空，不再有模板提供商")
    void providersConfig_StartsEmpty() {
        // 构造函数不预置 example-provider/dashscope：否则 Jackson 反序列化已有配置时
        // 已删除的模板会从默认值复活（删除落盘后重启又出现）
        ProvidersConfig providers = new ProvidersConfig();

        assertNull(providers.getByName("example-provider"));
        assertNull(providers.getByName("dashscope"));
        assertTrue(providers.getProviderNames().isEmpty());
    }

    @Test
    @DisplayName("ProvidersConfig.ProviderConfig: isValid 判断正确")
    void providerConfig_IsValid_ChecksApiKey() {
        ProvidersConfig.ProviderConfig provider = new ProvidersConfig.ProviderConfig();
        
        // 默认无 API Key，应该无效
        assertFalse(provider.isValid());
        
        // 设置空字符串，仍然无效
        provider.setApiKey("");
        assertFalse(provider.isValid());
        
        // 设置有效 API Key
        provider.setApiKey("sk-valid-key");
        assertTrue(provider.isValid());
    }

    @Test
    @DisplayName("ProvidersConfig: getDefaultApiBase 返回正确的默认地址")
    void getDefaultApiBase_ReturnsCorrectDefaults() {
        assertEquals("https://openrouter.ai/api/v1", ProvidersConfig.getDefaultApiBase("openrouter"));
        assertEquals("https://api.openai.com/v1", ProvidersConfig.getDefaultApiBase("openai"));
        assertEquals("https://api.anthropic.com/v1", ProvidersConfig.getDefaultApiBase("anthropic"));
        assertEquals("https://open.bigmodel.cn/api/paas/v4", ProvidersConfig.getDefaultApiBase("zhipu"));
        assertEquals("https://dashscope.aliyuncs.com/compatible-mode/v1", ProvidersConfig.getDefaultApiBase("dashscope"));
        assertEquals("http://localhost:11434/v1", ProvidersConfig.getDefaultApiBase("ollama"));
    }

    @Test
    @DisplayName("ProvidersConfig: getFirstValidProvider 返回第一个有效提供商")
    void getFirstValidProvider_ReturnsFirstValid() {
        ProvidersConfig providers = new ProvidersConfig();

        // 无提供商时为空
        assertTrue(providers.getFirstValidProvider().isEmpty());

        // 添加并设置 dashscope 有效
        providers.addProvider("dashscope", new ProvidersConfig.ProviderConfig(
                ProvidersConfig.getDefaultApiBase("dashscope")));
        providers.updateProvider("dashscope", provider -> provider.setApiKey("valid-key"));
        assertTrue(providers.getFirstValidProvider().isPresent());
    }

    @Test
    @DisplayName("ProvidersConfig: 具名读取返回快照，不能绕过受控更新")
    void providerReadReturnsDefensiveSnapshot() {
        ProvidersConfig providers = new ProvidersConfig();
        providers.addProvider("dashscope", new ProvidersConfig.ProviderConfig(
                ProvidersConfig.getDefaultApiBase("dashscope")));
        providers.updateProvider("dashscope", provider -> provider.setApiKey("stored-key"));

        ProvidersConfig.ProviderConfig snapshot = providers.getByName("dashscope");
        snapshot.setApiKey("changed-only-in-snapshot");

        assertEquals("stored-key", providers.getByName("dashscope").getApiKey());
    }

    // ==================== ConfigLoader 测试 ====================

    @Test
    @DisplayName("ConfigLoader.save/load: 配置可以保存和加载")
    void configLoader_SaveAndLoad_Works() throws IOException {
        Path configPath = tempDir.resolve("config.json");
        Config original = Config.defaultConfig();
        original.getAgent().setModel("test-model");
        original.getGateway().setPort(9999);
        
        ConfigLoader.save(configPath.toString(), original);
        assertTrue(Files.exists(configPath));
        
        Config loaded = ConfigLoader.load(configPath.toString());
        
        assertEquals("test-model", loaded.getAgent().getModel());
        assertEquals(9999, loaded.getGateway().getPort());
    }

    @Test
    @DisplayName("ConfigLoader.load: 文件不存在返回默认配置")
    void configLoader_FileNotExists_ReturnsDefault() throws IOException {
        Path nonExistent = tempDir.resolve("non-existent.json");

        Config config = ConfigLoader.load(nonExistent.toString());

        assertNotNull(config);
        // 应该返回默认配置
        assertNotNull(config.getAgent());
    }

    @Test
    @DisplayName("删除提供商落盘后重启不复活：反序列化不得从构造默认回填")
    void configLoader_DeletedProviderStaysDeletedAfterReload() throws IOException {
        Path configPath = tempDir.resolve("config.json");

        // 用户自行添加两个提供商后落盘（全新安装本身不再预置任何提供商）
        Config original = Config.defaultConfig();
        original.getProviders().addProvider("openai", new ProvidersConfig.ProviderConfig(
                ProvidersConfig.getDefaultApiBase("openai")));
        original.getProviders().addProvider("deepseek", new ProvidersConfig.ProviderConfig(
                ProvidersConfig.getDefaultApiBase("deepseek")));
        ConfigLoader.save(configPath.toString(), original);

        // 用户删除 openai，再次落盘（与 ProvidersHandler 删除路径一致）
        Config afterDelete = ConfigLoader.load(configPath.toString());
        afterDelete.getProviders().removeProvider("openai");
        ConfigLoader.save(configPath.toString(), afterDelete);
        assertNull(ConfigLoader.load(configPath.toString()).getProviders().getByName("openai"),
                "落盘后文件里不应再有 openai");

        // 关键回归：重启加载——修复前构造函数预置的模板会从默认值复活
        Config reloaded = ConfigLoader.load(configPath.toString());
        assertNull(reloaded.getProviders().getByName("openai"),
                "已删除的提供商在重启加载后不得复活");

        // 未删除的提供商与字段完整保留
        assertNotNull(reloaded.getProviders().getByName("deepseek"));
    }

    @Test
    @DisplayName("ConfigLoader.expandHome: 正确扩展 ~ 路径")
    void expandHome_ExpandsTilde() {
        String expanded = ConfigLoader.expandHome("~/test/path");
        assertFalse(expanded.startsWith("~"));
        assertTrue(expanded.contains("test/path"));
        
        String unchanged = ConfigLoader.expandHome("/absolute/path");
        assertEquals("/absolute/path", unchanged);
        
        String nullInput = ConfigLoader.expandHome(null);
        assertNull(nullInput);
        
        String emptyInput = ConfigLoader.expandHome("");
        assertEquals("", emptyInput);
    }

    // ==================== GatewayConfig 测试 ====================

    @Test
    @DisplayName("GatewayConfig: Getter/Setter 正常工作")
    void gatewayConfig_GetterSetter_Works() {
        GatewayConfig gateway = new GatewayConfig();
        
        gateway.setHost("127.0.0.1");
        gateway.setPort(8080);
        
        assertEquals("127.0.0.1", gateway.getHost());
        assertEquals(8080, gateway.getPort());
    }
}
