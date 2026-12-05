const { defineConfig } = require('@playwright/test');

module.exports = defineConfig({
    testDir: './src/test/browser',
    timeout: 30_000,
    expect: { timeout: 5_000 },
    // V-10 口径统一：[diagnostic] 标记的手动诊断用例不进正式回归门禁
    // （zz-visual 的几何断言已作为正式回归运行，不带该标记）。
    grepInvert: /\[diagnostic\]/,
    use: {
        baseURL: 'http://127.0.0.1:4173',
        headless: true,
        trace: 'retain-on-failure'
    },
    webServer: {
        command: 'node scripts/static-web-server.js',
        url: 'http://127.0.0.1:4173',
        reuseExistingServer: true,
        timeout: 30_000
    }
});
