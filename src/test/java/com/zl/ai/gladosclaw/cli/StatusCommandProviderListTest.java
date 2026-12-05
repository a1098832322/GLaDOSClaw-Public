package com.zl.ai.gladosclaw.cli;

import com.zl.ai.gladosclaw.config.Config;
import com.zl.ai.gladosclaw.config.ConfigLoader;
import com.zl.ai.gladosclaw.config.ProvidersConfig;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 回归：{@code glados status} 不得对提供商名字做任何硬编码假设。
 *
 * <p>真实事故（2026-09-28）：`printApiKeyStatus` 写死 example-provider/dashscope 并直接解引用
 * 具名访问器。用户在提供商页面删掉 `example-provider` 后，一条与配置无关的 `status` 命令
 * 直接抛 NPE 整个失败（{@code getExampleProvider() 返回 null}）。</p>
 *
 * <p>本测试锁定：按实际配置的提供商逐条列出、名字任意、缺密钥显示未设置、
 * 无提供商时给出明确空态，且任何组合都不抛异常。</p>
 */
@DisplayName("status 命令的提供商展示不依赖硬编码名字")
class StatusCommandProviderListTest {

    @TempDir
    Path workspace;

    /** 构造一份只含指定提供商（名称任意）的配置。 */
    private Config configWith(String... providerNames) {
        Config config = new Config();
        config.getAgent().setWorkspace(workspace.toString());
        for (String name : providerNames) {
            ProvidersConfig.ProviderConfig provider = new ProvidersConfig.ProviderConfig();
            provider.setApiBase("http://127.0.0.1:1");
            provider.setApiKey("key-" + name);
            config.getProviders().addProvider(name, provider);
        }
        return config;
    }

    /** 用临时配置文件跑一次 status，返回标准输出。 */
    private String runStatus(Config config) throws Exception {
        Path configFile = workspace.resolve("status-config.json");
        ConfigLoader.save(configFile.toString(), config);
        StatusCommand command = new StatusCommand();
        command.setConfigPath(configFile.toString());

        PrintStream original = System.out;
        ByteArrayOutputStream captured = new ByteArrayOutputStream();
        try {
            System.setOut(new PrintStream(captured, true, StandardCharsets.UTF_8));
            command.execute(new String[] {});
        } finally {
            System.setOut(original);
        }
        return captured.toString(StandardCharsets.UTF_8);
    }

    @Test
    @DisplayName("提供商里没有 example-provider/dashscope 时不再抛 NPE，并列出实际提供商")
    void arbitraryProvidersDoNotBreakStatus() throws Exception {
        String output = runStatus(configWith("my-gateway", "local-vllm"));

        assertTrue(output.contains("my-gateway"), output);
        assertTrue(output.contains("local-vllm"), output);
        assertFalse(output.contains("example-provider"), "不应出现未配置的硬编码名字：" + output);
        assertFalse(output.contains("dashscope"), "不应出现未配置的硬编码名字：" + output);
    }

    @Test
    @DisplayName("缺少密钥的提供商显示未设置，其余显示通过")
    void providerWithoutKeyShowsNotSet() throws Exception {
        Config config = configWith("with-key", "without-key");
        // 抹掉其中一个的密钥
        config.getProviders().updateProvider("without-key", p -> p.setApiKey(""));

        String output = runStatus(config);

        assertTrue(output.contains("with-key: ✓"), output);
        assertTrue(output.contains("without-key: 未设置"), output);
    }

    @Test
    @DisplayName("完全没有提供商时给出明确空态，而不是空白或异常")
    void emptyProvidersShowExplicitEmptyState() throws Exception {
        String output = runStatus(configWith());

        assertTrue(output.contains("API 密钥:"), output);
        assertTrue(output.contains("未配置任何提供商"), output);
    }

    @Test
    @DisplayName("保留 example-provider/dashscope 时照常显示（向后兼容不倒退）")
    void legacyNamesStillDisplayedWhenPresent() throws Exception {
        String output = runStatus(configWith("example-provider", "dashscope"));

        assertTrue(output.contains("example-provider: ✓"), output);
        assertTrue(output.contains("dashscope: ✓"), output);
    }

    @Test
    @DisplayName("已删除的具名访问器不再存在（防止重新引入硬编码名字）")
    void namedAccessorsAreGone() {
        for (String method : new String[] {"getExampleProvider", "getDashscope", "setExampleProvider", "setDashscope"}) {
            boolean exists = java.util.Arrays.stream(ProvidersConfig.class.getMethods())
                    .anyMatch(m -> m.getName().equals(method));
            assertFalse(exists, "具名访问器 " + method + " 已删除，不应重新引入");
        }
        assertNotNull(new ProvidersConfig().getProviderNames(), "通用按名字查询必须保留");
    }
}
