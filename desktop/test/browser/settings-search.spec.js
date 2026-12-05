const { test, expect } = require('@playwright/test');

async function start(page, platform = 'darwin') {
    page.errors = [];
    page.on('pageerror', (error) => page.errors.push(error.message));
    await page.addInitScript((platform) => {
        localStorage.setItem('deskApiBase', location.origin);
        window.glaDOS = {
            platform, getPrefs: async () => ({ prefs: { theme: 'light', onboardingDone: true, notifications: {} } }),
            getAuthStatus: async () => ({ authEnabled: false, authenticated: true }),
            getBackendStatus: async () => ({ state: 'running' }), readLog: async () => ({ text: 'test log' }),
            onPrefsChanged() {}, onBackendStateChange() {}, onWindowFocus() {}, onDeepLink() {}, rendererReady() {},
        };
    }, platform);
    await page.route('**/api/**', async (route) => {
        if (new URL(route.request().url()).pathname === '/api/config/agent') await new Promise((resolve) => setTimeout(resolve, 150));
        return route.fulfill({ status: 200, contentType: 'application/json', body: '{}' });
    });
    await page.goto('/#/settings?tab=home');
    await expect(page.locator('.settings-task-grid')).toBeVisible();
}
test.afterEach(async ({ page }) => expect(page.errors || []).toEqual([]));

test('settings categories place related pages together and preserve deep links', async ({ page }) => {
    await start(page);
    await page.locator('.settings-task[data-group="ai"]').click();
    await expect(page.locator('.settings-link[data-target="model"]')).toBeVisible();
    await expect(page.locator('.settings-link[data-target="compression"]')).toBeVisible();
    await page.evaluate(() => Desk.settings.open('compression'));
    await expect(page.locator('.settings-nav-item.active[data-section="compression"]')).toBeVisible();
    await expect(page).toHaveURL(/tab=compression/);
});

test('search highlights an asynchronous nested setting and expands its section', async ({ page }) => {
    await start(page, 'win32');
    await page.getByRole('searchbox', { name: '搜索设置' }).fill('WSL 发行版');
    const result = page.locator('.settings-link[data-result="environment"]');
    await expect(result).toContainText('WSL 发行版');
    await expect(result.locator('mark')).toHaveText('WSL 发行版');
    await expect(page.locator('.settings-nav-match mark')).toHaveText('WSL 发行版');
    await result.click();
    const group = page.locator('.set-env-groups details[data-group="runtime"]');
    await expect(group).toHaveAttribute('open', '');
    await expect(group.locator('.field.settings-search-target')).toContainText('WSL 发行版');
    await expect(page.locator('.settings-nav-item.active[data-section="environment"]')).toBeVisible();
});

test('search opens the about subtab and highlights aliases and no-result state', async ({ page }) => {
    await start(page);
    const search = page.getByRole('searchbox', { name: '搜索设置' });
    await search.fill('排障');
    const result = page.locator('.settings-link[data-result="about"]');
    await expect(result.locator('mark')).toHaveText('排障');
    await result.click();
    await expect(page.getByRole('tab', { name: '日志', exact: true })).toHaveAttribute('aria-selected', 'true');
    await expect(page.getByRole('tab', { name: '日志', exact: true })).toHaveClass(/settings-search-target/);
    await expect(page.locator('[data-role="log-view"]')).toHaveText('test log');
    await search.fill('没有这样的设置项');
    await expect(page.locator('.settings-section')).toContainText('没有找到相关设置');
    await search.fill('');
    await expect(page.getByRole('tab', { name: '日志', exact: true })).toHaveAttribute('aria-selected', 'true');
});

test('search results remain usable in the minimum desktop viewport', async ({ page }) => {
    await page.setViewportSize({ width: 900, height: 600 });
    await start(page);
    await page.getByRole('searchbox', { name: '搜索设置' }).fill('模型与对话');
    await expect(page.locator('.settings-link[data-result="model"]')).toBeVisible();
    await expect(page.locator('.settings-link[data-result="compression"]')).toBeVisible();
    await expect(page.locator('.settings-link[data-result="model"] mark')).toHaveText('模型与对话');
    expect(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth)).toBe(true);
});
