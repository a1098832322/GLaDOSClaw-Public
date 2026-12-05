const { test, expect } = require('@playwright/test');

async function start(page, packaged = true, { theme = 'light', platform = 'darwin', backendVersion = '3.0.0' } = {}) {
    const calls = [], errors = [];
    page.on('pageerror', (error) => errors.push(error.message));
    await page.addInitScript(({ packaged, theme, platform }) => {
        localStorage.setItem('deskApiBase', location.origin);
        const prefs = { theme, onboardingDone: true, notifications: {}, updateServerUrl: '', autoCheckUpdates: false };
        const update = window.testUpdate = { state: { status: 'idle', current: '3.0.0' }, checks: 0, downloads: 0, installs: 0 };
        let listener = null;
        update.emit = (state) => { update.state = { current: '3.0.0', ...state }; if (listener) listener(update.state); };
        window.glaDOS = {
            platform, getPrefs: async () => ({ prefs }),
            setPrefs: async (patch) => ({ prefs: Object.assign(prefs, patch) }),
            getAuthStatus: async () => ({ authEnabled: false, authenticated: true, username: 'test' }),
            getBackendStatus: async () => ({ state: 'running', ownsProcess: true }),
            getAppInfo: async () => ({ version: '3.0.0', electron: '45.0.0', chrome: '156.0.8078.48', platform, arch: platform === 'win32' ? 'x64' : 'arm64', packaged }),
            getUpdaterState: async () => update.state,
            checkForUpdates: async () => { update.checks++; update.emit(packaged ? { status: 'available', version: '3.0.1', releaseNotes: '修复启动问题\n优化更新提示' } : { status: 'unavailable', message: '开发模式不检查应用更新，请使用安装版验证更新流程' }); return update.state; },
            downloadUpdate: async () => { update.downloads++; update.emit({ status: 'downloading', version: '3.0.1', progress: 35 }); },
            installUpdate: async () => { update.installs++; return { ok: true }; },
            onUpdaterState: (callback) => { listener = callback; return () => { listener = null; }; },
            onPrefsChanged() {}, onBackendStateChange() {}, onWindowFocus() {}, onDeepLink() {}, rendererReady() {},
        };
    }, { packaged, theme, platform });
    await page.route('**/api/**', (route) => {
        const uri = new URL(route.request().url()).pathname;
        calls.push(uri);
        const data = {
            '/api/feedback/version': { version: backendVersion }, '/api/config/agent': {}, '/api/config/model': {}, '/api/models': [],
            '/api/security/approvals': { approvals: [], auditing: [], pendingVerifications: [] },
        }[uri] || {};
        return route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify(data) });
    });
    await page.goto('/#/settings?tab=about');
    await expect(page.locator('[data-role="app-info"]')).toContainText('v3.0.0');
    page.updateFixture = { calls, errors };
    return { calls, errors };
}

test.afterEach(async ({ page }) => expect(page.updateFixture?.errors || []).toEqual([]));

test('the desktop has one application update entry and never invokes independent backend update APIs', async ({ page }) => {
    const { calls } = await start(page, true, { theme: 'dark', platform: 'win32' });
    await expect(page.locator('#brandVersion')).toHaveText('v3.0.0');
    await expect(page.locator('[data-role="app-info"] [data-k="version"]')).toHaveText('v3.0.0_build_45.0.0/156.0.8078.48_win_x64');
    await expect(page.locator('[data-role="app-info"] [data-k="mode"]')).toHaveText('安装版');
    await expect(page.locator('[data-role="app-info"] .set-row')).toHaveCount(2);
    await expect(page.locator('#nav > [data-page="knowledge"]')).toHaveCount(1);
    await expect(page.locator('#nav > [data-page="settings"]')).toHaveCount(1);
    await expect(page.locator('#nav > .nav-spacer')).toHaveCount(1);
    const knowledge = await page.locator('#nav > [data-page="knowledge"]').boundingBox();
    const settings = await page.locator('#nav > [data-page="settings"]').boundingBox();
    expect(settings.y - knowledge.y - knowledge.height).toBeCloseTo(6, 0);
    await expect(page.locator('.settings-section')).toContainText('作为一个版本统一更新');
    await expect(page.locator('.settings-section')).not.toContainText('后端服务更新');
    await expect(page.getByRole('textbox', { name: '更新服务器地址', exact: true })).toHaveCount(1);
    const preset = page.getByRole('combobox', { name: '预置更新地址', exact: true });
    const url = page.getByRole('textbox', { name: '更新服务器地址', exact: true });
    await expect(preset).toHaveValue('');
    await expect(preset.locator('option')).toContainText(['使用安装包内置地址', '测试环境', '生产环境', '自定义地址']);
    await preset.selectOption('http://172.253.67.194/glados/');
    await expect(url).toHaveValue('http://172.253.67.194/glados/');
    await preset.selectOption('__custom__');
    await url.fill('https://updates.example.test/app/');
    await page.locator('[data-role="update-url-save"]').click();
    await expect.poll(() => page.evaluate(() => Desk.prefs.get().updateServerUrl)).toBe('https://updates.example.test/app/');
    await expect(page.getByRole('button', { name: '检查更新', exact: true })).toHaveCount(1);
    const autoCheck = page.getByRole('checkbox', { name: '程序启动时自动检查更新', exact: true });
    await expect(autoCheck).toBeVisible();
    await autoCheck.check();
    await expect.poll(() => page.evaluate(() => Desk.prefs.get().autoCheckUpdates)).toBe(true);
    expect(await page.evaluate(() => testUpdate.checks)).toBe(0);
    await page.getByRole('button', { name: '检查更新', exact: true }).click();
    await expect(page.getByRole('button', { name: '下载更新', exact: true })).toBeVisible();
    await expect(page.locator('[data-role="update-release-notes"]')).toContainText('修复启动问题');
    await expect(page.locator('[data-role="update-release-notes"]')).toContainText('优化更新提示');
    expect(await page.evaluate(() => testUpdate.downloads)).toBe(0);
    await page.getByRole('button', { name: '下载更新', exact: true }).click();
    await expect(page.getByRole('progressbar')).toHaveAttribute('aria-valuenow', '35');
    await expect(page.locator('[data-role="update-url-save"]')).toBeDisabled();
    await page.evaluate(() => testUpdate.emit({ status: 'downloaded', version: '3.0.1' }));
    await expect(page.getByRole('button', { name: '重启并安装', exact: true })).toBeVisible();
    expect(await page.evaluate(() => testUpdate.installs)).toBe(0);
    await page.getByRole('button', { name: '重启并安装', exact: true }).click();
    await expect(page.getByRole('dialog')).toContainText('内置 Java 后端和随包运行时');
    await page.getByRole('dialog').getByRole('button', { name: '取消', exact: true }).click();
    expect(await page.evaluate(() => testUpdate.installs)).toBe(0);
    await page.getByRole('button', { name: '重启并安装', exact: true }).click();
    await page.getByRole('dialog').getByRole('button', { name: '重启并安装', exact: true }).click();
    expect(await page.evaluate(() => testUpdate.installs)).toBe(1);
    expect(calls.filter((uri) => uri.startsWith('/api/update/'))).toEqual([]);
    await page.screenshot({ path: 'test-results/app-update-unified.png' });
});

test('development mode explains the limitation and still permits editing the single update source', async ({ page }) => {
    const { calls } = await start(page, false, { backendVersion: '3.0.0-beta' });
    await expect(page.locator('[data-role="app-info"] [data-k="version"]')).toHaveText('v3.0.0-beta_build_45.0.0/156.0.8078.48_mac_arm64');
    await expect(page.locator('[data-role="app-info"] [data-k="mode"]')).toHaveText('开发模式');
    await expect(page.locator('[data-role="shell-update-status"]')).toHaveAttribute('data-status', 'unavailable');
    await expect(page.locator('.settings-section')).toContainText('开发模式不检查应用更新');
    await expect(page.getByRole('button', { name: '下载更新', exact: true })).toHaveCount(0);
    const url = page.getByRole('textbox', { name: '更新服务器地址', exact: true });
    await url.fill('https://updates.example.test/app/');
    await page.locator('[data-role="update-url-save"]').click();
    await expect.poll(() => page.evaluate(() => Desk.prefs.get().updateServerUrl)).toBe('https://updates.example.test/app/');
    await url.fill('not-a-url');
    await page.locator('[data-role="update-url-save"]').click();
    await expect(page.getByRole('alert')).toContainText('地址需以');
    expect(calls.filter((uri) => uri.startsWith('/api/update/'))).toEqual([]);
    await page.setViewportSize({ width: 900, height: 620 });
    expect(await page.locator('.settings-content').evaluate((el) => el.scrollWidth <= el.clientWidth)).toBe(true);
    await expect(page.locator('#brandVersion')).toBeVisible();
    await page.screenshot({ path: 'test-results/app-about-compact-light.png' });
});

test('backend version failures do not substitute the desktop package version', async ({ page }) => {
    await start(page);
    await page.route('**/api/feedback/version', route => route.fulfill({ status: 503, body: '{}' }));
    await page.reload();
    await expect(page.locator('[data-role="app-info"] [data-k="version"]')).toHaveText('无法读取后端版本');
    await expect(page.locator('[data-role="app-info"] .set-row')).toHaveCount(2);
});

test('the workbench uses the bundled font and shows its original license without adding version rows', async ({ page, context }) => {
    await start(page);
    await expect(page.locator('.settings-section .set-head p')).toContainText('GLaDOS 桌面客户端');
    await expect(page.locator('.settings-section .set-head p')).toContainText('更新地址需要点击保存');
    await expect(page.locator('[data-role="app-info"] .set-row')).toHaveCount(2);
    await page.evaluate(() => document.fonts.ready);
    const cdp = await context.newCDPSession(page);
    await cdp.send('DOM.enable');
    await cdp.send('CSS.enable');
    try {
        const { root } = await cdp.send('DOM.getDocument');
        const { nodeId } = await cdp.send('DOM.querySelector', { nodeId: root.nodeId, selector: '.settings-section .set-head h2' });
        const { fonts } = await cdp.send('CSS.getPlatformFontsForNode', { nodeId });
        expect(fonts.length).toBeGreaterThan(0);
        expect(fonts.every(font => font.isCustomFont && font.familyName.startsWith('HarmonyOS Sans SC'))).toBe(true);
    } finally { await cdp.detach(); }
    await page.getByRole('tab', { name: '帮助与反馈', exact: true }).click();
    await page.locator('[data-role="font-license"]').click();
    await expect(page.getByRole('dialog')).toContainText('Copyright 2021 Huawei Device Co., Ltd.');
    await expect(page.getByRole('dialog')).toContainText('HarmonyOS Sans Fonts License Agreement');
    await expect(page.getByRole('dialog')).toContainText('NO LIABILITY');
});
