const { test, expect } = require('@playwright/test');

async function start(page) {
    const state = { errors: [], sent: [] };
    page.on('pageerror', (error) => state.errors.push(error.message));
    await page.addInitScript(() => {
        localStorage.setItem('deskApiBase', location.origin);
        window.petState = { binding: { sessionId: 'pet-test' }, preferences: { desiredEnabled: false }, snapshot: {} };
        window.glaDOS = {
            platform: 'darwin', getPrefs: async () => ({ prefs: { theme: 'light', onboardingDone: true, notifications: {} } }),
            getAuthStatus: async () => ({ authenticated: true, authEnabled: false }), getBackendStatus: async () => ({ state: 'running' }),
            getPetState: async () => structuredClone(window.petState), onPetChanged: (fn) => { window.updatePet = (enabled) => {
                window.petState.preferences.desiredEnabled = enabled; fn(structuredClone(window.petState));
            }; },
            onPrefsChanged() {}, onBackendStateChange() {}, onWindowFocus() {}, onDeepLink() {}, rendererReady() {},
        };
    });
    await page.route('**/api/**', async (route) => {
        const request = route.request(), uri = decodeURIComponent(new URL(request.url()).pathname);
        if (uri === '/api/chat/stream') state.sent.push(request.postData());
        const data = {
            '/api/sessions': [{ key: 'pet-test', firstMessage: '桌宠历史' }, { key: 'web:main', firstMessage: '普通对话' },
                { key: 'qqbot:account:group:test', firstMessage: '渠道历史', protected: true, channel: 'qqbot' }],
            '/api/sessions/pet-test': [{ role: 'user', content: '历史问题', messageId: 'pet-u' }, { role: 'assistant', content: '历史回答', messageId: 'pet-a' }],
            '/api/sessions/web:main': [{ role: 'user', content: '普通问题', messageId: 'web-u' }, { role: 'assistant', content: '普通回答', messageId: 'web-a' }],
            '/api/models': [{ name: 'demo', authorized: true }], '/api/config/model': { model: 'demo' },
            '/api/security/approvals': [], '/api/subagents': [], '/api/agents': { agents: [] },
        }[uri] || {};
        return route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify(data) });
    });
    await page.goto('/#/chat?session=pet-test');
    await expect(page.locator('.chat-msgs:not([hidden])')).toContainText('历史回答');
    return state;
}

test('pet session shows its identity and follows channel conversations', async ({ page }) => {
    const state = await start(page);
    const groups = page.locator('.chat-session-group');
    const order = await groups.evaluateAll((nodes) => nodes.map((node) => node.dataset.group));
    expect(order.indexOf('pet')).toBe(order.indexOf('channel') + 1);
    const badge = page.locator('.chat-head-main .chat-session-badge[data-kind="pet"]');
    await expect(badge).toHaveText('桌宠');
    await page.locator('.chat-sess[data-session-id="web:main"] .chat-sess-main').click();
    await expect(badge).toHaveCount(0);
    await page.locator('.chat-sess[data-session-id="pet-test"] .chat-sess-main').click();
    await expect(badge).toHaveText('桌宠');
    expect(state.errors).toEqual([]);
});

test('disabled pet session is read-only and follows live enable changes', async ({ page }) => {
    const state = await start(page);
    const input = page.getByRole('textbox', { name: '消息输入框' });
    const attach = page.locator('[data-tool="attach"]');
    await expect(input).toBeDisabled();
    await expect(input).toHaveAttribute('placeholder', /桌宠未启用/);
    await expect(attach).toBeDisabled();
    const toolbar = page.getByRole('toolbar', { name: '对话选项' });
    for (const control of ['聊天', '生图', '视频']) await expect(toolbar.getByRole('button', { name: control, exact: true })).toBeDisabled();
    await expect(toolbar.locator('[data-tool="model"]')).toBeDisabled();
    await expect(toolbar.locator('[data-tool="approval"]')).toBeDisabled();
    expect(await toolbar.locator('button, input, select, textarea').evaluateAll((items) => items.every((item) => item.matches(':disabled')))).toBe(true);
    await page.evaluate(() => Desk.chat._addFiles([new File(['test'], 'test.txt', { type: 'text/plain' })]));
    await expect(page.locator('.chat-chip')).toHaveCount(0);
    await page.evaluate(() => updatePet(true));
    await expect(input).toBeEnabled();
    await expect(toolbar.getByRole('button', { name: '生图', exact: true })).toBeEnabled();
    await input.fill('保留的草稿');
    await toolbar.locator('[data-tool="model"]').click();
    await expect(page.locator('.popover')).toBeVisible();
    await page.evaluate(() => updatePet(false));
    await expect(page.locator('.popover')).toHaveCount(0);
    await expect(input).toBeDisabled();
    await expect(input).toHaveValue('保留的草稿');
    await expect(page.getByRole('button', { name: '发送', exact: true })).toBeDisabled();
    await page.locator('.chat-sess[data-session-id="web:main"] .chat-sess-main').click();
    await expect(input).toBeEnabled();
    await expect(toolbar.locator('[data-tool="model"]')).toBeEnabled();
    await expect(toolbar.getByRole('button', { name: '生图', exact: true })).toBeEnabled();
    await page.locator('.chat-sess[data-session-id="pet-test"] .chat-sess-main').click();
    await expect(input).toBeDisabled();
    await expect(input).toHaveValue('保留的草稿');
    await page.evaluate(() => updatePet(true));
    await expect(input).toBeEnabled();
    await expect(page.getByRole('button', { name: '发送', exact: true })).toBeEnabled();
    expect(state.sent).toEqual([]);
    expect(state.errors).toEqual([]);
});

test('a stale pet state response cannot undo a newer disable event', async ({ page }) => {
    const state = await start(page);
    await page.evaluate(() => {
        updatePet(true);
        window.glaDOS.getPetState = () => new Promise((resolve) => { window.resolveOldPetState = resolve; });
        Desk.bus.emit('backend', { state: 'running' });
    });
    await expect.poll(() => page.evaluate(() => typeof window.resolveOldPetState)).toBe('function');
    await page.evaluate(async () => {
        updatePet(false);
        window.resolveOldPetState({ binding: { sessionId: 'pet-test' }, preferences: { desiredEnabled: true }, snapshot: {} });
        await new Promise((resolve) => requestAnimationFrame(() => requestAnimationFrame(resolve)));
    });
    await expect(page.getByRole('textbox', { name: '消息输入框' })).toBeDisabled();
    await expect(page.locator('.chat-sess[data-session-id="pet-test"]')).toBeVisible();
    expect(state.errors).toEqual([]);
});

for (const viewport of [{ width: 2520, height: 1080 }, { width: 1280, height: 800 }, { width: 900, height: 600 }]) {
    test(`chat content fits and expands at ${viewport.width}px`, async ({ page }) => {
        await page.setViewportSize(viewport);
        const state = await start(page);
        const dims = await page.evaluate(() => {
            const main = document.querySelector('.chat-main').getBoundingClientRect();
            const message = document.querySelector('.chat-msgs:not([hidden]) .chat-msg.assistant').getBoundingClientRect();
            const composer = document.querySelector('.chat-composer').getBoundingClientRect();
            return { main: main.width, message: message.width, composer: composer.width,
                messageCenter: message.x + message.width / 2, composerCenter: composer.x + composer.width / 2,
                overflow: document.documentElement.scrollWidth > innerWidth };
        });
        expect(dims.overflow).toBe(false);
        expect(Math.abs(dims.messageCenter - dims.composerCenter)).toBeLessThan(4);
        if (viewport.width > 2000) {
            expect(dims.message).toBeGreaterThan(1400);
            expect(dims.composer).toBeGreaterThan(1400);
            expect(dims.message / dims.main).toBeGreaterThan(0.85);
        } else {
            expect(dims.message).toBeLessThanOrEqual(dims.main);
            expect(dims.composer).toBeLessThanOrEqual(dims.main);
        }
        expect(state.errors).toEqual([]);
    });
}
