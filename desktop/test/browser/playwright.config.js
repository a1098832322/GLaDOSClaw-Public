const { defineConfig } = require('@playwright/test');
module.exports = defineConfig({
    outputDir: __dirname + '/test-results',
    testDir: __dirname,
    timeout: 30_000,
    expect: { timeout: 5000 },
    use: { baseURL: 'http://127.0.0.1:4174', headless: true, trace: 'retain-on-failure', viewport: { width: 1280, height: 900 } },
    webServer: { command: 'node server.js', cwd: __dirname, url: 'http://127.0.0.1:4174', reuseExistingServer: true },
});
