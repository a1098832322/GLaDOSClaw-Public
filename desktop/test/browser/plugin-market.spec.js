const { test, expect } = require('@playwright/test');

async function start(page, source = 'clawhub') {
    const state = { installed: false, installs: 0, errors: [] };
    page.on('pageerror', error => state.errors.push(error.message));
    await page.addInitScript(() => {
        localStorage.setItem('deskApiBase', location.origin);
        window.glaDOS = {
            platform: 'darwin', getPrefs: async () => ({ prefs: { onboardingDone: true, notifications: {} } }),
            getAuthStatus: async () => ({ authenticated: true, authEnabled: false }), getBackendStatus: async () => ({ state: 'running' }),
            onPrefsChanged() {}, onBackendStateChange() {}, onWindowFocus() {}, onDeepLink() {}, rendererReady() {},
        };
    });
    await page.route('**/api/**', async route => {
        const uri = new URL(route.request().url()).pathname;
        if (uri === '/api/plugins/marketplace/install-stream/demo') {
            state.installs++;
            state.installed = true;
            return route.fulfill({ status: 200, contentType: 'text/event-stream', body: 'data: {"type":"complete","progress":100,"message":"完成"}\n\ndata: [DONE]\n\n' });
        }
        const data = {
            '/api/sessions': [], '/api/skills': [], '/api/plugins': { plugins: [], nodeAvailable: true },
            '/api/skill-marketplace/config': { source, url: '' },
            '/api/plugins/marketplace': [
                { id: 'demo', name: '演示插件', version: '1.0', description: '演示', installed: state.installed, localVersion: state.installed ? '1.0' : null },
                { id: 'external', name: '外部插件', external: true },
            ],
            '/api/models': [], '/api/config/model': {}, '/api/config/agent': {}, '/api/security/approvals': [], '/api/subagents': [], '/api/agents': { agents: [] },
        }[uri] || {};
        return route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify(data) });
    });
    await page.goto('/#capabilities?tab=plugins');
    await expect(page.getByRole('tab', { name: '插件', exact: true })).toHaveAttribute('aria-selected', 'true');
    return state;
}

test('plugin market has a discoverable entry and supports confirmed installation', async ({ page }) => {
    const state = await start(page);
    await expect(page.getByRole('button', { name: '安装插件', exact: true })).toBeHidden();
    await page.getByRole('button', { name: '插件市场', exact: true }).click();
    const market = page.locator('.cap-market');
    await expect(market).toContainText('演示插件');
    await expect(market.getByRole('button', { name: '外部来源' })).toBeDisabled();
    await market.locator('[data-id="demo"]').getByRole('button', { name: '安装' }).click();
    await expect(page.getByText('安装后不会自动启用', { exact: false })).toBeVisible();
    await page.locator('.modal').last().getByRole('button', { name: '安装', exact: true }).click();
    await expect(market.locator('[data-id="demo"]')).toContainText('已安装');
    expect(state.installs).toBe(1);
    expect(state.errors).toEqual([]);
});

test('custom source explains how to select ClawHub and market button follows tabs', async ({ page }) => {
    const state = await start(page, 'custom');
    await page.getByRole('button', { name: '插件市场', exact: true }).click();
    await expect(page.getByText('当前技能市场不是 ClawHub，没有在线插件源。')).toBeVisible();
    await page.getByRole('button', { name: '设置市场来源' }).click();
    await expect(page.locator('.cap-market')).toContainText('技能市场');
    await page.locator('.cap-market .modal-foot').getByRole('button', { name: '关闭' }).click();
    await page.getByRole('tab', { name: '技能', exact: true }).click();
    await expect(page.getByRole('button', { name: '技能市场', exact: true })).toBeVisible();
    await expect(page.getByRole('button', { name: '新建技能', exact: true })).toBeVisible();
    await page.getByRole('tab', { name: 'MCP', exact: true }).click();
    await expect(page.locator('#capMarketBtn')).toBeHidden();
    await expect(page.getByRole('button', { name: '添加 MCP', exact: true })).toBeVisible();
    expect(state.errors).toEqual([]);
});
