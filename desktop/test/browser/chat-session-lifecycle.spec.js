const { test, expect } = require('@playwright/test');

const row = (page, id) => page.locator(`.chat-sess[data-session-id="${id}"]`);
const active = (page) => page.locator('.chat-sess.active');
const input = (page) => page.getByRole('textbox', { name: '消息输入框' });
const session = (key, updated) => ({ key, updated, firstMessage: key, metadata: { title: key } });

async function start(page, options = {}) {
    const state = {
        sessions: options.sessions || [session('web:older', 1000), session('web:newer', 2000)],
        calls: [], errors: [], failDelete: false, holdList: options.holdList || null, holdHistory: null,
    };
    page.on('pageerror', (error) => state.errors.push(error.message));
    await page.addInitScript(({ saved }) => {
        localStorage.setItem('deskApiBase', location.origin);
        if (saved) localStorage.setItem('desk.chat.session', saved);
        window.glaDOS = {
            platform: 'darwin',
            getPrefs: async () => ({ prefs: { theme: 'dark', onboardingDone: true, notifications: {} } }),
            getAuthStatus: async () => ({ authEnabled: false, authenticated: true, username: 'test' }),
            getBackendStatus: async () => ({ state: 'running' }),
            onPrefsChanged() {}, onBackendStateChange() {}, onWindowFocus() {}, onDeepLink() {}, rendererReady() {},
        };
    }, { saved: options.saved || '' });
    await page.route('**/api/**', async (route) => {
        const request = route.request();
        const uri = decodeURIComponent(new URL(request.url()).pathname);
        const method = request.method();
        state.calls.push({ uri, method });
        const reply = (data, status = 200) => route.fulfill({ status, contentType: 'application/json', body: JSON.stringify(data) });
        if (uri === '/api/sessions' && method === 'GET') {
            const snapshot = structuredClone(state.sessions);
            if (state.holdList) {
                const hold = state.holdList;
                state.holdList = null;
                await hold(snapshot);
            }
            return reply(snapshot);
        }
        if (/^\/api\/sessions\/[^/]+$/.test(uri)) {
            const id = uri.slice('/api/sessions/'.length);
            if (method === 'DELETE') {
                if (state.failDelete) return reply({ error: '模拟删除失败' }, 500);
                state.sessions = state.sessions.filter((item) => item.key !== id);
                return reply({ message: '会话已删除' });
            }
            const exists = state.sessions.some((item) => item.key === id);
            if (state.holdHistory) {
                const hold = state.holdHistory;
                state.holdHistory = null;
                await hold();
            }
            return reply(exists ? [
                { messageId: id + '-u', role: 'user', content: '问题 ' + id },
                { messageId: id + '-a', role: 'assistant', content: '回答 ' + id },
            ] : { error: '会话不存在' }, exists ? 200 : 404);
        }
        const defaults = {
            '/api/models': [{ name: 'demo', authorized: true }], '/api/config/model': { model: 'demo' },
            '/api/config/agent': {}, '/api/channels': [], '/api/security/approvals': [],
            '/api/subagents': [], '/api/agents': { agents: [] },
        };
        return reply(defaults[uri] || {});
    });
    await page.goto(options.enterFromTasks ? '/#/tasks' : (options.url || '/#/chat'));
    if (options.enterFromTasks) await page.locator('.nav-item[data-page="chat"]').click();
    await expect(page.locator('.view.chat')).toBeVisible();
    await expect.poll(() => state.calls.filter((call) => call.uri === '/api/sessions').length).toBeGreaterThan(0);
    return state;
}

async function deleteMenu(page, id) {
    await row(page, id).hover();
    await row(page, id).getByRole('button', { name: '更多操作' }).click();
    await page.getByRole('menuitemradio', { name: '删除', exact: true }).click();
    await expect(page.getByRole('dialog')).toContainText('删除会话');
}
async function remove(page, id) {
    await deleteMenu(page, id);
    await page.getByRole('dialog').getByRole('button', { name: '删除', exact: true }).click();
}
async function reenter(page) {
    await page.evaluate(() => Desk.nav('tasks'));
    await expect(page.locator('.view[data-page="tasks"]')).toBeVisible();
    await page.evaluate(() => Desk.nav('chat'));
    await expect(page.locator('.view[data-page="chat"]')).toBeVisible();
}
function deferred() {
    let resolve;
    const promise = new Promise((r) => { resolve = r; });
    return { promise, resolve };
}

test('entering chat restores saved session and preserves selection and unsent text across navigation', async ({ page }) => {
    const state = await start(page, { saved: 'web:older', enterFromTasks: true });
    await expect(active(page)).toHaveAttribute('data-session-id', 'web:older');
    await expect(page.locator('.chat-sess')).toHaveCount(2);
    await input(page).fill('尚未发送的草稿');
    await reenter(page);
    await page.locator('.nav-item[data-page="chat"]').click();
    await expect(active(page)).toHaveAttribute('data-session-id', 'web:older');
    await expect(input(page)).toHaveValue('尚未发送的草稿');
    await row(page, 'web:older').locator('.chat-sess-main').click();
    await expect(input(page)).toHaveValue('尚未发送的草稿');
    await expect(page.locator('.chat-sess')).toHaveCount(2);
    expect(state.calls.filter((call) => call.uri === '/api/sessions' && call.method === 'POST')).toEqual([]);
    expect(state.errors).toEqual([]);
});

test('missing or invalid saved session opens the latest existing session', async ({ page }) => {
    await start(page, { saved: 'web:gone' });
    await expect(active(page)).toHaveAttribute('data-session-id', 'web:newer');
    await expect(page.locator('.chat-sess')).toHaveCount(2);
});

test('explicit new conversation remains available and is preserved on reentry', async ({ page }) => {
    await start(page, { saved: 'web:older' });
    await expect(active(page)).toHaveAttribute('data-session-id', 'web:older');
    await page.getByRole('button', { name: '新对话', exact: true }).click();
    await expect(page.locator('.chat-welcome:visible')).toBeVisible();
    const id = await active(page).getAttribute('data-session-id');
    await input(page).fill('新会话草稿');
    await reenter(page);
    await expect(active(page)).toHaveAttribute('data-session-id', id);
    await expect(input(page)).toHaveValue('新会话草稿');
    await expect(page.locator('.chat-sess')).toHaveCount(3);
});

test('deleting selected deep-linked conversation selects remaining history and stays deleted on reentry', async ({ page }) => {
    const state = await start(page, { url: '/#/chat?session=web%3Aolder' });
    await expect(active(page)).toHaveAttribute('data-session-id', 'web:older');
    await remove(page, 'web:older');
    await expect(row(page, 'web:older')).toHaveCount(0);
    await expect(active(page)).toHaveAttribute('data-session-id', 'web:newer');
    expect(await page.evaluate(() => localStorage.getItem('desk.chat.session'))).toBe('web:newer');
    expect(await page.evaluate(() => location.hash)).not.toContain('older');
    await reenter(page);
    await expect(page.locator('.chat-sess')).toHaveCount(1);
    await expect(active(page)).toHaveAttribute('data-session-id', 'web:newer');
    expect(state.errors).toEqual([]);
});

test('deleting a background conversation keeps current conversation and draft text', async ({ page }) => {
    await start(page, { url: '/#/chat?session=web%3Anewer' });
    await expect(active(page)).toHaveAttribute('data-session-id', 'web:newer');
    await input(page).fill('当前会话草稿');
    await remove(page, 'web:older');
    await expect(row(page, 'web:older')).toHaveCount(0);
    await expect(active(page)).toHaveAttribute('data-session-id', 'web:newer');
    await expect(input(page)).toHaveValue('当前会话草稿');
});

test('cancelled and failed deletion preserve selected conversation', async ({ page }) => {
    const state = await start(page, { url: '/#/chat?session=web%3Aolder' });
    await deleteMenu(page, 'web:older');
    await page.getByRole('dialog').getByRole('button', { name: '取消', exact: true }).click();
    expect(state.calls.some((call) => call.method === 'DELETE')).toBe(false);
    state.failDelete = true;
    await remove(page, 'web:older');
    await expect(page.locator('.toast')).toContainText('删除失败');
    await expect(active(page)).toHaveAttribute('data-session-id', 'web:older');
    await expect(page.locator('.chat-sess')).toHaveCount(2);
});

test('deleting the last conversation leaves one reusable empty draft', async ({ page }) => {
    const state = await start(page, { sessions: [session('web:only', 1000)], url: '/#/chat?session=web%3Aonly' });
    await expect(active(page)).toHaveAttribute('data-session-id', 'web:only');
    await remove(page, 'web:only');
    await expect(row(page, 'web:only')).toHaveCount(0);
    await expect(page.locator('.chat-sess')).toHaveCount(1);
    await expect(page.locator('.chat-welcome:visible')).toBeVisible();
    const draft = await active(page).getAttribute('data-session-id');
    await reenter(page);
    await expect(active(page)).toHaveAttribute('data-session-id', draft);
    expect(state.sessions).toEqual([]);
});

test('a stale session list cannot resurrect the deleted selected conversation', async ({ page }) => {
    const state = await start(page, { url: '/#/chat?session=web%3Aolder' });
    await expect(active(page)).toHaveAttribute('data-session-id', 'web:older');
    const pending = deferred(), started = deferred();
    state.holdList = async () => { started.resolve(); await pending.promise; };
    await page.evaluate(() => Desk.bus.emit('backend', { state: 'running' }));
    await started.promise;
    await remove(page, 'web:older');
    await expect(row(page, 'web:older')).toHaveCount(0);
    const staleResponse = page.waitForResponse((response) => new URL(response.url()).pathname === '/api/sessions');
    pending.resolve();
    await (await staleResponse).finished();
    // Even another stale server snapshot must not bring back the deleted id.
    state.sessions.push(session('web:older', 1000));
    const refreshed = page.waitForResponse((response) => new URL(response.url()).pathname === '/api/sessions');
    await page.evaluate(() => Desk.bus.emit('backend', { state: 'running' }));
    await (await refreshed).finished();
    await expect(active(page)).toHaveAttribute('data-session-id', 'web:newer');
    await expect(page.locator('.chat-sess')).toHaveCount(1);
    // A stale external navigation must not reopen a locally deleted id.
    await page.evaluate(() => Desk.nav('chat', { session: 'web:older' }));
    await expect(active(page)).toHaveAttribute('data-session-id', 'web:newer');
    await expect(row(page, 'web:older')).toHaveCount(0);
    expect(state.errors).toEqual([]);
});


test('late initialization preserves an explicitly created draft and its text', async ({ page }) => {
    const pending = deferred(), started = deferred();
    await start(page, { saved: 'web:older', holdList: async () => { started.resolve(); await pending.promise; } });
    await started.promise;
    await page.getByRole('button', { name: '新对话', exact: true }).click();
    await input(page).fill('初始化期间输入的草稿');
    const id = await active(page).getAttribute('data-session-id');
    pending.resolve();
    await expect(page.locator('.chat-sess')).toHaveCount(3);
    await expect(active(page)).toHaveAttribute('data-session-id', id);
    await expect(input(page)).toHaveValue('初始化期间输入的草稿');
});

test('late history of a deleted conversation does not replace the new selection', async ({ page }) => {
    const state = await start(page, { url: '/#/chat?session=web%3Anewer' });
    await expect(page.locator('.chat-msgs-host')).toContainText('回答 web:newer');
    const pending = deferred(), started = deferred();
    state.holdHistory = async () => { started.resolve(); await pending.promise; };
    await row(page, 'web:older').locator('.chat-sess-main').click();
    await started.promise;
    await remove(page, 'web:older');
    await expect(active(page)).toHaveAttribute('data-session-id', 'web:newer');
    const response = page.waitForResponse((result) => decodeURIComponent(new URL(result.url()).pathname) === '/api/sessions/web:older');
    pending.resolve();
    await (await response).finished();
    await expect(row(page, 'web:older')).toHaveCount(0);
    await expect(active(page)).toHaveAttribute('data-session-id', 'web:newer');
    await expect(page.locator('.chat-msgs-host')).toContainText('回答 web:newer');
    expect(state.errors).toEqual([]);
});
