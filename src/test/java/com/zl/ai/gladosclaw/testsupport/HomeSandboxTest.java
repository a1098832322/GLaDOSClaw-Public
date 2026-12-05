package com.zl.ai.gladosclaw.testsupport;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.zl.ai.gladosclaw.config.Config;
import com.zl.ai.gladosclaw.config.ConfigLoader;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.*;

/**
 * home 沙箱的回归闸门。
 *
 * <p>真实事故：测试把开发者真实的 {@code ~/.glados/config.json} 覆盖成了测试夹具。
 * 本测试守住那条底线——只要任何人移除或改坏 {@link IsolatedHomeExtension} 的自动注册、
 * 或让沙箱不再脱敏，这里立刻变红。</p>
 */
@DisplayName("测试 home 沙箱隔离闸门")
class HomeSandboxTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    /** 与 {@link HomeSandbox} 的脱敏契约保持一致。 */
    private static final Pattern SENSITIVE_KEY =
            Pattern.compile("(?i)(apikey|api_key|secret|token|password|credential)");

    @Test
    @DisplayName("ConfigLoader 的默认配置路径落在沙箱内，不是真实 ~/.glados")
    void defaultConfigPathLivesInSandbox() {
        Path sandbox = HomeSandbox.ensure();
        Path configPath = Path.of(ConfigLoader.getConfigPath()).toAbsolutePath().normalize();

        assertTrue(configPath.startsWith(sandbox),
                "默认配置路径必须位于沙箱内，实际为 " + configPath);
        assertNotEquals(HomeSandbox.realHome().resolve(".glados").resolve("config.json"),
                configPath, "默认配置路径绝不能指向真实 home");
    }

    @Test
    @DisplayName("user.home 已被改写，且不等于环境变量里的真实 HOME")
    void userHomeIsRedirectedAwayFromRealHome() {
        HomeSandbox.ensure();
        Path configured = Path.of(System.getProperty("user.home")).toAbsolutePath().normalize();

        assertNotEquals(HomeSandbox.realHome(), configured,
                "user.home 必须已被重定向，否则测试会写到真实配置");
        assertTrue(configured.startsWith(HomeSandbox.root()),
                "user.home 必须落在沙箱根之下，实际为 " + configured);
    }

    @Test
    @DisplayName("沙箱里的配置副本不携带任何可用凭据")
    void sandboxConfigCarriesNoLiveCredentials() throws Exception {
        HomeSandbox.ensure();
        Path config = HomeSandbox.sandboxConfigPath();
        if (!Files.isRegularFile(config)) {
            // 真实配置不存在时沙箱为空目录，与"临时空目录"下的既有行为一致
            return;
        }

        JsonNode tree = MAPPER.readTree(Files.readString(config));
        String leaked = firstLiveSecret(tree);
        assertNull(leaked, "沙箱副本里仍存在未脱敏的凭据字段：" + leaked);

        // 副本必须是可解析的真实配置，而不是被脱敏写坏的碎片
        Config loaded = ConfigLoader.load(config.toString());
        assertNotNull(loaded.getProviders(), "沙箱副本应能按真实配置结构加载");
    }

    /** 返回第一个非空的凭据叶子节点路径描述；没有则返回 {@code null}。 */
    private static String firstLiveSecret(JsonNode node) {
        if (node == null) return null;
        if (node instanceof com.fasterxml.jackson.databind.node.ObjectNode object) {
            var fields = object.fields();
            while (fields.hasNext()) {
                var entry = fields.next();
                String key = entry.getKey();
                JsonNode value = entry.getValue();
                if (SENSITIVE_KEY.matcher(key).find()) {
                    if (value.isTextual() && !value.asText().isEmpty()) {
                        return key;
                    }
                    String nested = firstLiveSecret(value);
                    if (nested != null) return key + "." + nested;
                } else {
                    String nested = firstLiveSecret(value);
                    if (nested != null) return key + "." + nested;
                }
            }
            return null;
        }
        if (node.isArray()) {
            for (int i = 0; i < node.size(); i++) {
                String nested = firstLiveSecret(node.get(i));
                if (nested != null) return i + "." + nested;
            }
        }
        return null;
    }
}
