const { test, expect } = require('@playwright/test');

// 头像菜单：账号相关操作（修改账号 / 修改密码 / 重置密码 / 退出登录）全部收在左下头像里。
async function start(page) {
    const state = { calls: [], errors: [], logout: 0 };
    page.on('pageerror', (error) => state.errors.push(error.message));
    await page.addInitScript(() => {
        localStorage.setItem('deskApiBase', location.origin);
        window.__accountLogout = 0;
        window.glaDOS = {
            platform: 'darwin',
            getPrefs: async () => ({ prefs: { theme: 'light', onboardingDone: true, notifications: {} } }),
            getAuthStatus: async () => ({ authEnabled: true, authenticated: true, username: 'owner' }),
            getBackendStatus: async () => ({ state: 'running' }),
            logout: async () => { window.__accountLogout += 1; return { ok: true }; },
            onPrefsChanged() {}, onBackendStateChange() {}, onWindowFocus() {}, onDeepLink() {}, rendererReady() {},
        };
    });
    await page.route('**/api/**', async (route) => {
        const request = route.request();
        const uri = decodeURIComponent(new URL(request.url()).pathname);
        const body = request.postData() ? request.postDataJSON() : null;
        state.calls.push({ uri, method: request.method(), body });
        const data = {
            '/api/auth/account': {
                username: 'owner', displayName: '本机所有者', role: 'owner', authEnabled: true,
                localAccount: true, passwordIdentity: true, hasRecoveryCode: false,
            },
            '/api/auth/recovery-code': { success: true, recoveryCode: 'ABCD-EFGH-JKLM-NPQR', createdAt: Date.now() },
            '/api/sessions': [], '/api/models': [], '/api/config/model': {}, '/api/config/agent': {},
            '/api/security/approvals': { approvals: [], auditing: [], pendingVerifications: [] },
            '/api/security/approvals/grants': { grants: [] }, '/api/security/approvals/audit': { events: [] },
            '/api/subagents': [], '/api/agents': { agents: [] },
        }[uri] || {};
        return route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify(data) });
    });
    await page.goto('/#chat');
    await expect(page.locator('.nav-user-btn')).toBeVisible();
    return state;
}

async function openMenu(page) {
    await page.locator('.nav-user-btn').click();
    await expect(page.locator('.account-menu')).toBeVisible();
}

test('头像菜单集中展示账号操作并能关闭', async ({ page }) => {
    const state = await start(page);
    await openMenu(page);

    await expect(page.locator('.account-name')).toHaveText('本机所有者');
    await expect(page.locator('.account-meta')).toContainText('@owner');
    await expect(page.locator('.account-meta')).toContainText('所有者');
    for (const label of ['修改账号', '修改密码', '重置密码', '退出登录']) {
        await expect(page.locator('.account-item', { hasText: label })).toBeVisible();
    }
    await expect(page.locator('.nav-user-btn')).toHaveAttribute('aria-expanded', 'true');

    await page.keyboard.press('Escape');
    await expect(page.locator('.account-menu')).toHaveCount(0);
    await expect(page.locator('.nav-user-btn')).toHaveAttribute('aria-expanded', 'false');
    expect(state.errors).toEqual([]);
});

test('修改密码先做本地校验，成功后回到登录页', async ({ page }) => {
    const state = await start(page);
    await openMenu(page);
    await page.locator('.account-item', { hasText: '修改密码' }).click();

    const dialog = page.locator('.modal');
    await expect(dialog.locator('.modal-head')).toHaveText('修改密码');

    await dialog.locator('input[autocomplete="current-password"]').fill('old-password');
    await dialog.locator('input[autocomplete="new-password"]').first().fill('new-password-1');
    await dialog.locator('input[autocomplete="new-password"]').nth(1).fill('new-password-2');
    await dialog.locator('.modal-foot .btn-primary').click();
    await expect(dialog.locator('.field-err:not([hidden])')).toHaveText('两次输入的新密码不一致');
    expect(state.calls.filter((call) => call.uri === '/api/auth/password')).toHaveLength(0);

    await dialog.locator('input[autocomplete="new-password"]').nth(1).fill('new-password-1');
    await dialog.locator('.modal-foot .btn-primary').click();
    await expect(page.locator('.modal')).toHaveCount(0);

    const call = state.calls.find((item) => item.uri === '/api/auth/password');
    expect(call.body).toEqual({ currentPassword: 'old-password', newPassword: 'new-password-1' });
    await expect.poll(() => page.evaluate(() => window.__accountLogout)).toBe(1);
    expect(state.errors).toEqual([]);
});

test('恢复码弹窗生成一次性恢复码并提示只显示一次', async ({ page }) => {
    const state = await start(page);
    await openMenu(page);
    await page.locator('.account-item').filter({ has: page.locator('.account-item-label', { hasText: '恢复码' }) }).click();

    const dialog = page.locator('.modal');
    await expect(dialog.locator('.modal-head')).toHaveText('恢复码');
    await expect(dialog).toContainText('当前还没有恢复码');

    // 未填当前密码时错误显示在字段下方，不发请求。
    await dialog.locator('.modal-foot .btn-primary').click();
    await expect(dialog.locator('.field-err:not([hidden])')).toHaveText('请输入当前密码');
    expect(state.calls.filter((call) => call.uri === '/api/auth/recovery-code')).toHaveLength(0);

    await dialog.locator('input[autocomplete="current-password"]').fill('old-password');
    await dialog.locator('.modal-foot .btn-primary').click();

    await expect(dialog.locator('.account-code-value')).toHaveText('ABCD-EFGH-JKLM-NPQR');
    await expect(dialog.locator('.account-code-row')).toContainText('只显示这一次');
    await expect(dialog.locator('input[autocomplete="current-password"]')).toHaveValue('');

    const call = state.calls.find((item) => item.uri === '/api/auth/recovery-code');
    expect(call.method).toBe('POST');
    expect(call.body).toEqual({ currentPassword: 'old-password' });
    expect(state.errors).toEqual([]);
});

test('重置密码弹窗只做重置，校验错误就近显示', async ({ page }) => {
    const state = await start(page);
    await openMenu(page);
    await page.locator('.account-item', { hasText: '重置密码' }).click();

    const dialog = page.locator('.modal');
    await expect(dialog.locator('.modal-head')).toHaveText('重置密码');
    // 单一任务：生成恢复码已经独立成「恢复码」弹窗。
    await expect(dialog.locator('input[autocomplete="current-password"]')).toHaveCount(0);
    await expect(dialog.locator('.account-code-row')).toHaveCount(0);
    await expect(dialog).toContainText('头像菜单 →「恢复码」');

    await dialog.locator('.modal-foot .btn-primary').click();
    await expect(dialog.locator('.field-err:not([hidden])')).toHaveText('请输入恢复码');
    expect(state.calls.filter((call) => call.uri === '/api/auth/password/recovery')).toHaveLength(0);

    await dialog.locator('input[placeholder="XXXX-XXXX-XXXX-XXXX"]').fill('ABCD-EFGH-JKLM-NPQR');
    await dialog.locator('input[autocomplete="new-password"]').first().fill('new-password-1');
    await dialog.locator('input[autocomplete="new-password"]').nth(1).fill('new-password-2');
    await dialog.locator('.modal-foot .btn-primary').click();
    await expect(dialog.locator('.field-err:not([hidden])')).toHaveText('两次输入的新密码不一致');
    expect(state.errors).toEqual([]);
});

test('菜单键盘可达：方向键移动焦点，Esc 关闭后焦点回到头像', async ({ page }) => {
    const state = await start(page);
    await openMenu(page);

    const items = page.locator('.account-menu .account-item');
    // 鼠标打开：焦点在菜单容器上，不抢到第一项（避免刚点开就亮焦点环）。
    await expect(page.locator('.account-menu-list')).toBeFocused();
    await page.keyboard.press('ArrowDown');
    await expect(items.first()).toBeFocused();
    await page.keyboard.press('End');
    await expect(items.last()).toBeFocused();

    await page.keyboard.press('Escape');
    await expect(page.locator('.account-menu')).toHaveCount(0);
    await expect(page.locator('.nav-user-btn')).toBeFocused();

    // 键盘打开：焦点直接落在第一项。
    await page.keyboard.press('Enter');
    await expect(page.locator('.account-menu')).toBeVisible();
    await expect(items.first()).toBeFocused();
    expect(state.errors).toEqual([]);
});

test('修改账号：改用户名必须验证当前密码，改显示名直接保存', async ({ page }) => {
    const state = await start(page);
    await openMenu(page);
    await page.locator('.account-item', { hasText: '修改账号' }).click();

    const dialog = page.locator('.modal');
    await expect(dialog.locator('.modal-head')).toHaveText('修改账号');

    await dialog.locator('input[autocomplete="username"]').fill('new-owner');
    await dialog.locator('.modal-foot .btn-primary').click();
    await expect(dialog.locator('.field-err:not([hidden])')).toHaveText('修改用户名需要输入当前密码');
    expect(state.calls.filter((call) => call.method === 'PUT')).toHaveLength(0);

    await dialog.locator('input[autocomplete="username"]').fill('owner');
    await dialog.locator('input[autocomplete="nickname"]').fill('新名字');
    await dialog.locator('input[autocomplete="current-password"]').fill('old-password');
    await dialog.locator('.modal-foot .btn-primary').click();
    await expect(page.locator('.modal')).toHaveCount(0);

    const call = state.calls.find((item) => item.uri === '/api/auth/account' && item.method === 'PUT');
    expect(call.body).toEqual({ displayName: '新名字', currentPassword: 'old-password' });
    expect(state.errors).toEqual([]);
});

test('设置页账号行调起同一个密码弹窗', async ({ page }) => {
    const state = await start(page);
    await page.goto('/#/settings?tab=security');
    await expect(page.locator('#secChangeAccount')).toBeVisible();

    await expect(page.locator('.set-account .set-row-title')).toHaveText(['登录账号', '登录密码', '密码找回', '恢复码']);
    await page.locator('#secChangePassword').click();
    await expect(page.locator('.modal-head')).toHaveText('修改密码');
    expect(state.errors).toEqual([]);
});

test('设置搜索「恢复码」直达恢复码弹窗', async ({ page }) => {
    const state = await start(page);
    await page.goto('/#/settings');
    await page.locator('.settings-search').fill('恢复码');
    await page.locator('.settings-link[data-result="security"]')
        .filter({ has: page.locator('strong', { hasText: /^恢复码$/ }) }).first().click();
    await expect(page.locator('.modal-head')).toHaveText('恢复码');
    expect(state.errors).toEqual([]);
});
