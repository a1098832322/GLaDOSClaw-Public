const { test, expect } = require('@playwright/test');

test('workspace recovery shares fault animations and only dismisses after the current success', async ({ page }) => {
    const errors = [];
    page.on('pageerror', (error) => errors.push(error.message));
    await page.clock.install();
    await page.addInitScript(() => {
        localStorage.setItem('deskApiBase', location.origin);
        window.glaDOS = {
            platform: 'darwin',
            getPrefs: async () => ({ prefs: { theme: 'dark', onboardingDone: true, notifications: {} } }),
            getAuthStatus: async () => ({ authEnabled: false, authenticated: true }),
            getBackendStatus: async () => ({ state: 'running' }),
            getAppInfo: async () => ({ version: '3.0.1-beta.1' }),
            onBackendStateChange: (fn) => { window.backendState = fn; },
            onPrefsChanged() {}, onWindowFocus() {}, onDeepLink() {}, rendererReady() {},
            restartBackend: async () => { window.restarts = (window.restarts || 0) + 1; return { ok: true }; },
            revealLog: () => { window.openedLog = true; },
        };
    });
    await page.route('**/api/**', (route) => route.fulfill({ contentType: 'application/json', body: '{}' }));
    await page.goto('/#/settings?tab=about');
    await page.waitForFunction(() => Boolean(window.backendState));
    const overlay = page.locator('#backendOverlay');
    const mark = overlay.locator('.startup-mark');
    await expect(overlay).toBeHidden();
    await page.locator('[data-cap2="busy"]').click();
    await expect(page.getByRole('dialog').filter({ hasText: '后台服务' })).toContainText('服务状态：运行中');
    await page.getByRole('dialog').getByRole('button', { name: '重启后台服务' }).click();
    const confirmation = page.getByRole('dialog').filter({ hasText: '重启会中断正在进行的对话和任务' });
    await expect(confirmation).toBeVisible();
    await confirmation.getByRole('button', { name: '取消' }).click();
    expect(await page.evaluate(() => window.restarts || 0)).toBe(0);
    await page.evaluate(() => { window.glaDOS.restartBackend = async () => ({ ok: false, error: '当前后端由其他程序启动，请先停止外部服务。' }); });
    await page.getByRole('dialog').getByRole('button', { name: '重启后台服务' }).click();
    await confirmation.getByRole('button', { name: '重启后台服务', exact: true }).click();
    await expect(page.getByRole('dialog')).toContainText('当前后端由其他程序启动');
    await page.getByRole('dialog').getByRole('button', { name: '关闭', exact: true }).click();
    await page.evaluate(() => { window.glaDOS.restartBackend = async () => { window.restarts = (window.restarts || 0) + 1; return { ok: true }; }; });
    await page.evaluate(() => window.backendState({ state: 'starting' }));
    await expect(mark).toHaveAttribute('data-state', 'loading');
    await page.evaluate(() => window.backendState({ state: 'stopped', reason: 'timeout' }));
    await page.clock.runFor(800);
    await expect(mark).toHaveAttribute('data-state', 'timeout');
    await overlay.getByRole('button', { name: '查看后端日志' }).click();
    expect(await page.evaluate(() => window.openedLog)).toBe(true);
    await overlay.getByRole('button', { name: '重启后端' }).click();
    expect(await page.evaluate(() => window.restarts)).toBe(1);
    await page.evaluate(() => window.backendState({ state: 'starting' }));
    await page.evaluate(() => window.backendState({ state: 'running' }));
    await page.clock.runFor(500);
    await expect(mark).toHaveAttribute('data-state', 'success');
    await page.evaluate(() => window.backendState({ state: 'stopped', reason: 'crashed' }));
    await page.clock.runFor(2000);
    await expect(overlay).toBeVisible();
    await expect(mark).toHaveAttribute('data-state', 'failed');
    await page.evaluate(() => window.backendState({ state: 'starting' }));
    const ready = page.evaluate(() => new Promise((resolve) => {
        document.querySelector('#backendOverlay .startup-mark').addEventListener('startup-ready', () => resolve(true), { once: true });
    }));
    await page.evaluate(() => window.backendState({ state: 'running' }));
    await page.clock.runFor(1300);
    await ready;
    await expect(mark).toHaveAttribute('data-state', 'ready');
    await expect(overlay).toBeVisible();
    await page.clock.runFor(400);
    await expect(overlay).toBeHidden();
    expect(errors).toEqual([]);
});
