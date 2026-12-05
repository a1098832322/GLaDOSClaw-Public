package com.zl.ai.gladosclaw.testsupport;

import org.junit.jupiter.api.extension.BeforeAllCallback;
import org.junit.jupiter.api.extension.ExtensionContext;

/**
 * 在所有测试类执行前安装 {@link HomeSandbox}。
 *
 * <p>通过 {@code src/test/resources/META-INF/services/org.junit.jupiter.api.extension.Extension}
 * 自动注册，因此无需在 245 个测试类上逐个标注 {@code @ExtendWith}——
 * 新写的测试即使完全不知道 home 隔离这回事，也碰不到开发者真实的
 * {@code ~/.glados/config.json}。</p>
 */
public class IsolatedHomeExtension implements BeforeAllCallback {

    @Override
    public void beforeAll(ExtensionContext context) {
        HomeSandbox.ensure();
    }
}
