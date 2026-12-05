const { test, expect } = require('@playwright/test');
const msgs = page => page.locator('.chat-msgs:not([hidden])');
async function start(page) {
    const state = { history: [{ role: 'user', content: '原始问题', messageId: 'u1' }, { role: 'assistant', content: '原有回复', messageId: 'a1' }], errors: [], statusReads: 0, status: null };
    page.on('pageerror', error => state.errors.push(error.message));
    await page.addInitScript(() => {
        localStorage.setItem('deskApiBase', location.origin);
        window.requests = [];
        window.glaDOS = {
            platform: 'win32', getPrefs: async () => ({ prefs: { theme: 'dark', onboardingDone: true } }),
            getAuthStatus: async () => ({ authEnabled: false }), getBackendStatus: async () => ({ state: 'running', ownsProcess: true }),
            restartBackend: async () => { window.restarts = (window.restarts || 0) + 1; return { ok: true }; },
            onPrefsChanged() {}, onBackendStateChange() {}, onWindowFocus() {}, onDeepLink() {}, rendererReady() {}, apiAbort() {},
            apiRequest: async (spec, onChunk, onEnd) => {
                if (['/api/chat/stream', '/api/chat/retry'].includes(spec.path)) {
                    window.requests.push({ path: spec.path, body: JSON.parse(spec.body) });
                    const encoder = new TextEncoder();
                    window.stream = {
                        emit: event => onChunk(encoder.encode('data: ' + JSON.stringify(event) + '\n\n')),
                        fail: () => { onChunk(encoder.encode('data: [ERROR]上游不可用\n\n')); onEnd(null); },
                        disconnect: () => onEnd(null),
                        finish: () => { onChunk(encoder.encode('data: [DONE]\n\n')); onEnd(null); },
                    };
                    return { id: 'stream', meta: { status: 200, headers: { 'Content-Type': 'text/event-stream' } } };
                }
                const r = await fetch(spec.path, { method: spec.method, headers: spec.headers, body: spec.body });
                onChunk(new Uint8Array(await r.arrayBuffer())); onEnd(null);
                return { id: spec.path, meta: { status: r.status, headers: { 'Content-Type': 'application/json' } } };
            },
        };
    });
    await page.route('**/api/**', async route => {
        const path = decodeURIComponent(new URL(route.request().url()).pathname);
        let data = {
            '/api/sessions': [{ key: 'web:main', firstMessage: '原始问题' }], '/api/sessions/web:main': state.history,
            '/api/models': [{ name: 'demo', authorized: true }], '/api/config/model': { model: 'demo' }, '/api/config/agent': {},
            '/api/security/approvals': [], '/api/subagents': [], '/api/agents': { agents: [] },
        }[path] || {};
        if (path === '/api/chat/status') { state.statusReads++; data = state.status || {}; }
        await route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify(data) });
    });
    await page.goto('/#chat?session=web%3Amain');
    await expect(msgs(page)).toContainText('原有回复');
    page.recoveryState = state;
    return state;
}
async function send(page) {
    await page.getByRole('textbox', { name: '消息输入框' }).fill('新问题');
    await page.getByRole('button', { name: '发送', exact: true }).click();
    await expect.poll(() => page.evaluate(() => !!window.stream)).toBe(true);
}
test.afterEach(async ({ page }) => expect(page.recoveryState?.errors || []).toEqual([]));

test('连接中断且后台状态未知时提供服务管理和安全恢复，不伪造空回复', async ({ page }) => {
    const state = await start(page); await send(page);
    await page.evaluate(() => stream.disconnect());
    await expect(msgs(page)).toContainText('无法确认后台执行状态', { timeout: 15000 });
    await expect(msgs(page)).not.toContainText('模型没有返回内容');
    await msgs(page).getByRole('button', { name: '管理后台服务' }).click();
    const dialog = page.getByRole('dialog').filter({ hasText: '服务状态：运行中' });
    await expect(dialog).toBeVisible();
    await dialog.getByRole('button', { name: '重启后台服务' }).click();
    const confirm = page.getByRole('dialog').filter({ hasText: '重启会中断正在进行的对话和任务' });
    await confirm.getByRole('button', { name: '重启后台服务', exact: true }).click();
    await expect.poll(() => page.evaluate(() => window.restarts || 0)).toBe(1);
    expect(await page.evaluate(() => requests.length)).toBe(1);
    state.status = { state: 'COMPLETED', running: false };
    state.history = [...state.history, { role: 'user', messageId: 'u2', content: '新问题' }, { role: 'assistant', messageId: 'a2', content: '已保存的结果' }];
    await msgs(page).getByRole('button', { name: '恢复会话' }).click();
    await expect(msgs(page)).toContainText('已保存的结果');
    expect(await page.evaluate(() => requests.length)).toBe(1);
});

test('thinking-only retries clear old thinking on new output and retain recovered count', async ({ page }) => {
    await start(page); await send(page);
    await page.evaluate(() => stream.emit({ type: 'THINKING', content: '旧思考内容' }));
    await expect(msgs(page).locator('.chat-think')).toHaveCount(1);
    await page.evaluate(() => stream.emit({ type: 'STREAM_RETRY', attempt: 1, maxRetries: 5, resetThinking: true }));
    await expect(msgs(page)).toContainText('正在重连 1/5');
    await page.evaluate(() => { stream.emit({ type: 'THINKING', content: '新思考内容' }); stream.emit({ type: 'CONTENT', content: '恢复后的回答' }); stream.finish(); });
    await expect(msgs(page)).toContainText('连接已恢复（第 1 次重连成功）');
    await expect(msgs(page)).not.toContainText('旧思考内容');
    await expect(msgs(page)).toContainText('新思考内容');
});

test('LLM stream errors keep one detailed error banner when interruption and error events both arrive', async ({ page }) => {
    await start(page); await send(page);
    await page.evaluate(() => {
        stream.emit({ type: 'STREAM_INTERRUPTED', continuable: false, reason: 'LLMException' });
        stream.fail();
    });
    await expect(msgs(page).locator('.chat-int')).toHaveCount(0);
    await expect(msgs(page).locator('.chat-err')).toHaveCount(1);
    await expect(msgs(page).locator('.chat-err')).toContainText('上游不可用');
});

test('exhausted retries have a final count and retry replaces assistant without posting a new user', async ({ page }) => {
    const state = await start(page); await send(page);
    state.history = [...state.history, { role: 'user', messageId: 'u2', content: '新问题' }, { role: 'assistant', messageId: 'a2', content: '', streamStatus: 'failed' }];
    await page.evaluate(() => { for (let attempt = 1; attempt <= 5; attempt++) stream.emit({ type: 'STREAM_RETRY', attempt, maxRetries: 5 }); stream.fail(); });
    await expect(msgs(page)).toContainText('已自动重连 5/5 次，仍无法连接');
    await expect(msgs(page).getByText('查看详情', { exact: true })).toBeVisible();
    await msgs(page).locator('.chat-err').getByRole('button', { name: '重试本轮' }).click();
    await expect.poll(() => page.evaluate(() => requests.at(-1)?.path)).toBe('/api/chat/retry');
    expect(await page.evaluate(() => requests.at(-1).body.messageId)).toBe('a2');
    expect(await page.evaluate(() => requests.filter(r => r.path === '/api/chat/stream').length)).toBe(1);
    state.history.at(-1).content = '重试成功'; state.history.at(-1).streamStatus = 'completed';
    await page.evaluate(() => { stream.emit({ type: 'CONTENT', content: '重试成功' }); stream.finish(); });
    await expect(msgs(page)).toContainText('重试成功');
    await expect(msgs(page).locator('.chat-msg.user')).toHaveCount(2);
    await expect(msgs(page).locator('.chat-msg.assistant')).toHaveCount(2);
});

test('transport disconnect polls the existing turn and loads the persisted result without another generation', async ({ page }) => {
    const state = await start(page); await send(page);
    state.status = { turnId: 'turn-1', running: true, state: 'RUNNING', startedAt: Date.now() };
    await page.evaluate(() => { stream.emit({ type: 'CONTENT', content: '部分正文' }); stream.disconnect(); });
    await expect.poll(() => state.statusReads).toBeGreaterThan(0);
    await expect(msgs(page)).toContainText('后台仍在执行');
    state.history = [...state.history, { role: 'user', messageId: 'u2', content: '新问题' }, { role: 'assistant', messageId: 'a2', content: '后台完整结果' }];
    state.status = { ...state.status, running: false, state: 'COMPLETED' };
    await expect(msgs(page)).toContainText('后台完整结果');
    expect(await page.evaluate(() => requests.length)).toBe(1);
    await expect(msgs(page)).not.toContainText('部分正文');
});

test('transport recovery displays growing snapshots without duplicating streamed text', async ({ page }) => {
    const state = await start(page); await send(page);
    state.status = { turnId: 'turn-1', running: true, state: 'RUNNING', startedAt: Date.now(), streamingContent: '工具前', streamingProgress: '正在调用工具' };
    await page.evaluate(() => {
        stream.emit({ type: 'CONTENT', content: '工具前' });
        stream.emit({ type: 'TOOL_START', content: '搜索', toolCallId: 'call-1' });
        stream.disconnect();
    });
    await expect(msgs(page)).toContainText('正在调用工具');
    state.status = { ...state.status, streamingContent: '工具前工具后新增', streamingProgress: 'AI 正在生成回复' };
    await expect(msgs(page)).toContainText('工具后新增');
    await expect(msgs(page)).toContainText('AI 正在生成回复');
    await expect(msgs(page).locator('.chat-msg.assistant').last().locator('.chat-text')).toHaveCount(2);
    expect((await msgs(page).locator('.chat-msg.assistant').last().innerText()).split('工具前').length - 1).toBe(1);
    state.status = { ...state.status, streamingContent: '工具前' };
    await expect.poll(() => state.statusReads).toBeGreaterThanOrEqual(3);
    await expect(msgs(page)).toContainText('工具后新增');
    state.status = { ...state.status, streamingContent: '工具前工具后新增继续' };
    await expect(msgs(page)).toContainText('工具后新增继续');
    state.history = [...state.history, { role: 'user', messageId: 'u2', content: '新问题' }, { role: 'assistant', messageId: 'a2', content: '最终持久化结果' }];
    state.status = { ...state.status, running: false, state: 'COMPLETED' };
    await expect(msgs(page)).toContainText('最终持久化结果');
    await expect(msgs(page)).not.toContainText('工具后新增');
    expect(await page.evaluate(() => requests.length)).toBe(1);
});

test('transport recovery ignores a stale terminal turn before binding the current turn', async ({ page }) => {
    const state = await start(page); await send(page);
    state.status = { turnId: 'old-turn', running: false, state: 'COMPLETED', startedAt: Date.now() - 60_000 };
    await page.evaluate(() => { stream.emit({ type: 'CONTENT', content: '当前部分正文' }); stream.disconnect(); });
    await expect(msgs(page)).toContainText('正在查询后台执行状态');
    await expect(msgs(page)).toContainText('当前部分正文');
    state.status = { turnId: 'new-turn', running: true, state: 'RUNNING', startedAt: Date.now() };
    await expect(msgs(page)).toContainText('后台仍在执行');
    state.history = [...state.history, { role: 'user', messageId: 'u2', content: '新问题' }, { role: 'assistant', messageId: 'a2', content: '当前轮次最终正文' }];
    state.status = { ...state.status, running: false, state: 'COMPLETED' };
    await expect(msgs(page)).toContainText('当前轮次最终正文');
    expect(await page.evaluate(() => requests.length)).toBe(1);
});
