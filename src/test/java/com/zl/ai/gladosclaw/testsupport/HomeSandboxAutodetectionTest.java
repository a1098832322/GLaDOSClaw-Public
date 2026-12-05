package com.zl.ai.gladosclaw.testsupport;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.Extension;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ServiceLoader;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 自动扩展注册的回归闸门。
 *
 * <p>真实事故（2026-09-28）：{@code META-INF/services/org.junit.jupiter.api.extension.Extension}
 * 存在，但 {@code junit.jupiter.extensions.autodetection.enabled} 没有打开，JUnit 5 根本不会
 * 读取那个文件，于是 {@link IsolatedHomeExtension} 从未执行、{@link HomeSandbox} 从未安装。
 * 一次全量测试把开发者真实的 {@code ~/.glados/config.json} 覆盖成了
 * {@code agent.workspace} 指向 JUnit 临时目录的默认 Config。</p>
 *
 * <p>当时没被发现的原因：{@link HomeSandboxTest} 自己在每个用例里调用
 * {@link HomeSandbox#ensure()}，所以无论自动注册是否生效它都是绿的。
 * 本类刻意<b>不</b>调用 {@code ensure()}，只断言"自动注册确实发生了"这件事。</p>
 *
 * <p>注意：本类断言的是平台配置与注册契约，不依赖用例执行顺序。</p>
 */
@DisplayName("测试 home 沙箱自动注册闸门")
class HomeSandboxAutodetectionTest {

    @Test
    @DisplayName("junit-platform.properties 必须开启自动扩展注册")
    void autodetectionIsEnabledInPlatformProperties() throws Exception {
        Path properties = Path.of("src", "test", "resources", "junit-platform.properties");
        assertTrue(Files.isRegularFile(properties),
                "缺少 junit-platform.properties：自动扩展注册默认关闭，HomeSandbox 不会安装");

        String content = Files.readString(properties);
        assertTrue(content.contains("junit.jupiter.extensions.autodetection.enabled=true"),
                "必须显式开启自动扩展注册，否则 IsolatedHomeExtension 永远不会执行");
    }

    @Test
    @DisplayName("IsolatedHomeExtension 必须能被 ServiceLoader 发现")
    void isolatedHomeExtensionIsDiscoverable() {
        boolean found = ServiceLoader.load(Extension.class).stream()
                .anyMatch(provider -> IsolatedHomeExtension.class.equals(provider.type()));

        assertTrue(found,
                "IsolatedHomeExtension 未注册到 META-INF/services，所有测试都会失去 home 隔离");
    }

    /**
     * 本用例不调用 {@link HomeSandbox#ensure()}：若自动注册失效，这里的断言必须变红。
     *
     * <p>只要有任何测试类先于本类执行，扩展就已经把 {@code user.home} 改写过；
     * 若自动注册被移除，本类会是第一个执行的类之一，属性仍是真实 home，断言失败。</p>
     */
    @Test
    @DisplayName("user.home 不得等于环境变量里的真实 HOME")
    void userHomeIsNeverTheRealHome() {
        Path configured = Path.of(System.getProperty("user.home")).toAbsolutePath().normalize();

        assertNotEquals(HomeSandbox.realHome(), configured,
                "user.home 仍指向真实 home：自动注册未生效，测试会写到真实 ~/.glados");
        assertFalse(configured.startsWith(HomeSandbox.realHome().resolve(".glados")),
                "user.home 不得落在真实 ~/.glados 之下，实际为 " + configured);
    }
}
