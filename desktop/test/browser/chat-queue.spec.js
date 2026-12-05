const { test, expect } = require('@playwright/test');

// 待发送队列：生成中提交的消息不丢失，进入会话队列；本轮正常结束后按顺序自动发送，
// 并支持排序、编辑回填、取消发送与停止后手动继续。
async function start(page) {
    const state = { errors: [] };
    page.on('pageerror', (error) => state.errors.push(error.message));
    await page.addInitScript(() => {
        localStorage.setItem('deskApiBase', location.origin);
        window.glaDOS = {
            platform: 'darwin', getPrefs: async () => ({ prefs: { theme: 'dark', onboardingDone: true, notifications: {} } }),
            getAuthStatus: async () => ({ authenticated: true, authEnabled: false }), getBackendStatus: async () => ({ state: 'running' }),
            onPrefsChanged() {}, onBackendStateChange() {}, onWindowFocus() {}, onDeepLink() {}, rendererReady() {},
            openExternal() {}, apiAbort() {},
            apiRequest: async (spec, onChunk, onEnd) => {
                if (spec.path === '/api/chat/stream') {
                    window.testRequests = window.testRequests || [];
                    window.testRequests.push({ path: spec.path, body: typeof spec.body === 'string' ? JSON.parse(spec.body) : spec.body });
                    const encoder = new TextEncoder();
                    window.testStream = {
                        emit: (event) => onChunk(encoder.encode('data: ' + JSON.stringify(event) + '\n\n')),
                        finish: () => { onChunk(encoder.encode('data: [DONE]\n\n')); onEnd(null); },
                    };
                    return { id: 'test-stream', meta: { status: 200, headers: { 'Content-Type': 'text/event-stream' } } };
                }
                const response = await fetch(spec.path, { method: spec.method, headers: spec.headers, body: spec.body });
                const bytes = new Uint8Array(await response.arrayBuffer());
                onChunk(bytes); onEnd(null);
                return { id: spec.path, meta: { status: response.status, headers: { 'Content-Type': 'application/json' } } };
            },
        };
    });
    await page.route('**/api/**', async (route) => {
        const uri = decodeURIComponent(new URL(route.request().url()).pathname);
        const data = {
            '/api/sessions': ['main', 'other'].map((id) => ({ key: 'web:' + id, firstMessage: id })),
            '/api/sessions/web:main': [{ role: 'user', content: '历史问题', messageId: 'old-u' }, { role: 'assistant', content: '历史回复', messageId: 'old-a' }],
            '/api/sessions/web:other': [{ role: 'user', content: '另一段对话', messageId: 'other-u' }],
            '/api/models': [{ name: 'demo', authorized: true }], '/api/config/model': { model: 'demo' }, '/api/config/agent': {},
            '/api/security/approvals': [], '/api/subagents': [], '/api/agents': { agents: [] },
        }[uri] || {};
        return route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify(data) });
    });
    await page.goto('/#/chat?session=web%3Amain');
    await expect(page.locator('.chat-msgs:not([hidden])')).toContainText('历史回复');
    return state;
}

const input = (page) => page.getByRole('textbox', { name: '消息输入框' });
const queue = (page) => page.locator('.chat-queue');
const items = (page) => page.locator('.chat-queue-item');
const requestCount = (page) => page.evaluate(() => (window.testRequests || []).length);
const requestMessage = (page, index) => page.evaluate((i) => window.testRequests && window.testRequests[i] && window.testRequests[i].body.message, index);

async function sendFirst(page, text) {
    await input(page).fill(text);
    await page.getByRole('button', { name: '发送', exact: true }).click();
    await expect.poll(() => requestCount(page)).toBe(1);
    await expect(page.getByRole('button', { name: '停止生成' })).toBeVisible();
}
async function queueMessage(page, text) {
    await input(page).fill(text);
    await input(page).press('Enter');
}

test.afterEach(async ({ page }) => expect(page.__errors || []).toEqual([]));

test('生成中发送的消息进入待发送队列，本轮结束后自动按顺序发出', async ({ page }) => {
    const state = await start(page);
    page.__errors = state.errors;
    await sendFirst(page, '第一条');

    await input(page).fill('第二条');
    // 生成中有输入时主按钮是「加入待发送队列」，停止按钮仍在，不牺牲停止能力。
    const queueButton = page.getByRole('button', { name: '加入待发送队列' });
    await expect(queueButton).toBeVisible();
    await expect(page.getByRole('button', { name: '停止生成' })).toBeVisible();
    await queueButton.click();
    await expect(queue(page)).toBeVisible();
    await expect(items(page)).toHaveCount(1);
    await expect(items(page).first().locator('.chat-queue-text')).toHaveText('第二条');
    await expect(input(page)).toHaveValue('');
    await expect(queue(page)).toContainText('回复结束后自动按顺序发送');
    expect(await requestCount(page)).toBe(1);

    await page.evaluate(() => testStream.finish());
    await expect.poll(() => requestCount(page)).toBe(2);
    expect(await requestMessage(page, 1)).toBe('第二条');
    await expect(queue(page)).toBeHidden();
});

test('待发送消息支持拖动与键盘调整顺序', async ({ page }) => {
    const state = await start(page);
    page.__errors = state.errors;
    await sendFirst(page, '第一条');
    await queueMessage(page, '第二条');
    await queueMessage(page, '第三条');
    await expect(items(page)).toHaveCount(2);

    // 拖动第二条到第一条前面，再键盘把顺序换回来。
    await items(page).nth(1).dragTo(items(page).nth(0));
    await expect(items(page).nth(0).locator('.chat-queue-text')).toHaveText('第三条');
    await items(page).nth(0).focus();
    await page.keyboard.press('Alt+ArrowDown');
    await expect(items(page).nth(0).locator('.chat-queue-text')).toHaveText('第二条');
    await expect(items(page).nth(1).locator('.chat-queue-text')).toHaveText('第三条');

    await page.evaluate(() => testStream.finish());
    await expect.poll(() => requestCount(page)).toBe(2);
    expect(await requestMessage(page, 1)).toBe('第二条');

    // 链式续发：第二条结束后，第三条继续按顺序发出。
    await expect.poll(() => page.evaluate(() => !!window.testStream)).toBe(true);
    await page.evaluate(() => testStream.finish());
    await expect.poll(() => requestCount(page)).toBe(3);
    expect(await requestMessage(page, 2)).toBe('第三条');
    await expect(queue(page)).toBeHidden();
});

test('待发送消息可编辑回填，取消发送后不再发出', async ({ page }) => {
    const state = await start(page);
    page.__errors = state.errors;
    await sendFirst(page, '第一条');
    await queueMessage(page, '第二条');
    await queueMessage(page, '第三条');
    await expect(items(page)).toHaveCount(2);

    await items(page).nth(1).getByRole('button', { name: '取消第 2 条待发送消息' }).click();
    await expect(items(page)).toHaveCount(1);
    await expect(queue(page)).not.toContainText('第三条');

    await items(page).first().getByRole('button', { name: '编辑第 1 条待发送消息' }).click();
    await expect(queue(page)).toBeHidden();
    await expect(input(page)).toHaveValue('第二条');

    await page.evaluate(() => testStream.finish());
    await expect(page.getByRole('button', { name: '发送', exact: true })).toBeVisible();
    expect(await requestCount(page)).toBe(1);
    await input(page).press('Enter');
    await expect.poll(() => requestCount(page)).toBe(2);
    expect(await requestMessage(page, 1)).toBe('第二条');
});

test('停止生成后队列暂停，可手动继续发送', async ({ page }) => {
    const state = await start(page);
    page.__errors = state.errors;
    await sendFirst(page, '第一条');
    await queueMessage(page, '第二条');
    await expect(items(page)).toHaveCount(1);

    await page.getByRole('button', { name: '停止生成' }).click();
    await expect(page.getByRole('button', { name: '停止生成' })).toBeHidden();
    await expect(queue(page)).toContainText('上一轮未正常结束');
    expect(await requestCount(page)).toBe(1);

    await page.getByRole('button', { name: '继续发送' }).click();
    await expect.poll(() => requestCount(page)).toBe(2);
    expect(await requestMessage(page, 1)).toBe('第二条');
    await expect(queue(page)).toBeHidden();
});

test('待发送队列按会话隔离，切换会话只显示各自队列', async ({ page }) => {
    const state = await start(page);
    page.__errors = state.errors;
    await sendFirst(page, '第一条');
    await queueMessage(page, '第二条');
    await expect(items(page)).toHaveCount(1);

    await page.locator('.chat-sess[data-session-id="web:other"] .chat-sess-main').click();
    await expect(page.locator('.chat-msgs:not([hidden])')).toContainText('另一段对话');
    await expect(queue(page)).toBeHidden();

    await page.locator('.chat-sess[data-session-id="web:main"] .chat-sess-main').click();
    await expect(items(page)).toHaveCount(1);
    await expect(items(page).first().locator('.chat-queue-text')).toHaveText('第二条');
});
