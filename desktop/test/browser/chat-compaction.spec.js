const { test, expect } = require('@playwright/test');

// 主对话压缩的两类提示：
//   1) 自动压缩（COMPACTION SSE）在正文之前渲染「正在压缩 / 已压缩」状态行；
//   2) 手动「压缩对话上下文」在主对话内用纯文字系统提示展示进行中、完成、
//      无需压缩、超时、失败与异常，不使用 Toast / 气泡 / 弹窗。

const input = (page) => page.getByRole('textbox', { name: '消息输入框' });
const compactNote = (page) => page.locator('.chat-compact-note');
const sysNote = (page) => page.locator('.chat-sys-note');
const requestCount = (page) => page.evaluate(() => (window.testRequests || []).length);

function deferred() {
    let resolve;
    const promise = new Promise((r) => { resolve = r; });
    return { promise, resolve };
}

async function start(page, options = {}) {
    const state = {
        errors: [], historyLoads: 0, summarizeCalls: 0,
        holdSummarize: options.holdSummarize || null,
        summarizeResponse: options.summarizeResponse || {
            success: true, applied: true, reason: 'APPLIED',
            message: '已压缩：82k → 14k tokens，保留 40 条最近消息',
            beforeTokens: 82000, afterTokens: 14000, keptMessages: 40, durationMs: 18400,
        },
        summarizeStatus: options.summarizeStatus || 200,
        summarizeAbort: !!options.summarizeAbort,
    };
    page.on('pageerror', (error) => state.errors.push(error.message));
    await page.addInitScript(() => {
        localStorage.setItem('deskApiBase', location.origin);
        window.glaDOS = {
            platform: 'darwin',
            getPrefs: async () => ({ prefs: { theme: 'dark', onboardingDone: true, notifications: {} } }),
            getAuthStatus: async () => ({ authenticated: true, authEnabled: false }),
            getBackendStatus: async () => ({ state: 'running' }),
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
        const reply = (data, status = 200) => route.fulfill({ status, contentType: 'application/json', body: JSON.stringify(data) });
        if (uri.endsWith('/summarize')) {
            state.summarizeCalls += 1;
            if (state.summarizeAbort) return route.abort('failed');
            if (state.holdSummarize) {
                const hold = state.holdSummarize;
                state.holdSummarize = null;
                await hold;
            }
            return reply(state.summarizeResponse, state.summarizeStatus);
        }
        if (uri === '/api/sessions/web:main') {
            state.historyLoads += 1;
            return reply([
                { role: 'user', content: '历史问题', messageId: 'old-u' },
                { role: 'assistant', content: '历史回复', messageId: 'old-a' },
            ]);
        }
        const data = {
            '/api/sessions': [{ key: 'web:main', firstMessage: 'main' }, { key: 'web:other', firstMessage: 'other' }],
            '/api/models': [{ name: 'demo', authorized: true }], '/api/config/model': { model: 'demo' },
            '/api/config/agent': {}, '/api/security/approvals': [], '/api/subagents': [], '/api/agents': { agents: [] },
        }[uri] || {};
        return reply(data);
    });
    await page.goto('/#/chat?session=web%3Amain');
    await expect(page.locator('.chat-msgs:not([hidden])')).toContainText('历史回复');
    return state;
}

async function clickCompress(page) {
    await page.getByRole('button', { name: '更多对话操作' }).click();
    await page.getByRole('menuitemradio', { name: '压缩对话上下文' }).click();
}

test.afterEach(async ({ page }) => expect(page.__errors || []).toEqual([]));

test('COMPACTION 事件在正文之前显示压缩状态，并随终态更新文案', async ({ page }) => {
    const state = await start(page);
    page.__errors = state.errors;

    await input(page).fill('继续这段长对话');
    await page.getByRole('button', { name: '发送', exact: true }).click();
    await expect.poll(() => requestCount(page)).toBe(1);

    await page.evaluate(() => testStream.emit({
        type: 'COMPACTION', phase: 'STARTED', label: '正在压缩上下文（82.0k / 128.0k tokens），本轮回复稍后开始…',
        tokens: 82000, contextWindow: 128000, threshold: 76800,
    }));
    await expect(compactNote(page)).toHaveAttribute('data-phase', 'STARTED');
    await expect(compactNote(page)).toContainText('正在压缩上下文');
    await expect(page.locator('.chat-msgs:not([hidden])')).not.toContainText('回答内容');

    await page.evaluate(() => testStream.emit({
        type: 'COMPACTION', phase: 'COMPLETED', label: '上下文已压缩：82.0k → 14.0k tokens，保留 40 条最近消息',
        beforeTokens: 82000, afterTokens: 14000, afterMessages: 40, durationMs: 18400, reason: 'APPLIED',
    }));
    await expect(compactNote(page)).toHaveAttribute('data-phase', 'COMPLETED');
    await expect(compactNote(page)).toContainText('上下文已压缩');

    await page.evaluate(() => testStream.emit({ type: 'CONTENT', content: '回答内容' }));
    await page.evaluate(() => testStream.finish());
    await expect(page.locator('.chat-msgs:not([hidden])')).toContainText('回答内容');
    await expect(compactNote(page)).toHaveCount(1);
});

test('MID_TURN 压缩事件在正文途中用独立状态行，不打断已输出内容', async ({ page }) => {
    const state = await start(page);
    page.__errors = state.errors;

    await input(page).fill('继续这段长对话');
    await page.getByRole('button', { name: '发送', exact: true }).click();
    await expect.poll(() => requestCount(page)).toBe(1);

    await page.evaluate(() => testStream.emit({ type: 'CONTENT', content: '前半段回答' }));
    await expect(page.locator('.chat-msgs:not([hidden])')).toContainText('前半段回答');

    await page.evaluate(() => testStream.emit({
        type: 'COMPACTION', stage: 'MID_TURN', phase: 'STARTED',
        label: '本轮上下文接近窗口上限，正在压缩旧消息…',
        tokens: 90000, contextWindow: 100000, threshold: 85000,
    }));
    const mid = page.locator('.chat-compact-note.mid-turn');
    await expect(mid).toHaveCount(1);
    await expect(mid).toContainText('正在压缩旧消息');
    await expect(page.locator('.chat-msgs:not([hidden])')).toContainText('前半段回答');

    await page.evaluate(() => testStream.emit({
        type: 'COMPACTION', stage: 'MID_TURN', phase: 'COMPLETED',
        label: '本轮上下文已压缩：90.0k → 30.0k tokens', reason: 'APPLIED',
        beforeTokens: 90000, afterTokens: 30000,
    }));
    await expect(mid).toHaveAttribute('data-phase', 'COMPLETED');
    await expect(mid).toContainText('本轮上下文已压缩');

    await page.evaluate(() => testStream.emit({ type: 'CONTENT', content: '后半段回答' }));
    await page.evaluate(() => testStream.finish());
    await expect(page.locator('.chat-msgs:not([hidden])')).toContainText('后半段回答');
    await expect(page.locator('.chat-compact-note:not(.mid-turn)')).toHaveCount(0,
        'MidTurn 不应复用 PreTurn 的状态行');
});

test('手动压缩在主对话内显示进行中与完成提示，完成后只刷新一次历史', async ({ page }) => {
    const hold = deferred();
    const state = await start(page, { holdSummarize: hold.promise });
    page.__errors = state.errors;
    const before = state.historyLoads;

    await clickCompress(page);
    await expect.poll(() => state.summarizeCalls).toBe(1);

    // 点击后立刻有文字反馈，且不是气泡 / 卡片 / 弹窗 / Toast。
    await expect(sysNote(page)).toHaveAttribute('data-state', 'running');
    await expect(sysNote(page)).toContainText('正在压缩对话上下文');
    const box = await sysNote(page).evaluate((el) => {
        const css = getComputedStyle(el);
        return { background: css.backgroundColor, border: css.borderTopWidth, radius: css.borderRadius, fontSize: css.fontSize };
    });
    expect(box.background).toBe('rgba(0, 0, 0, 0)');
    expect(box.border).toBe('0px');
    expect(box.radius).toBe('0px');
    expect(box.fontSize).toBe('12px');
    await expect(page.locator('.toast')).toHaveCount(0);

    // 请求未完成前，菜单项保持禁用，避免用户重复触发第二次压缩。
    await page.getByRole('button', { name: '更多对话操作' }).click();
    await expect(page.getByRole('menuitemradio', { name: '压缩对话上下文' })).toBeDisabled();
    await page.keyboard.press('Escape');

    hold.resolve();
    await expect(sysNote(page)).toHaveAttribute('data-state', 'ok');
    await expect(sysNote(page)).toContainText('上下文已压缩');
    await expect(sysNote(page)).toContainText('82K → 14K tokens');
    await expect(sysNote(page)).toContainText('保留 40 条最近消息');
    await expect(page.locator('.toast')).toHaveCount(0);
    await expect.poll(() => state.historyLoads).toBe(before + 1);
    // 旧的 setTimeout 猜刷新会在 1.2s / 4s 各刷一次；同步化后只能是 1 次。
    await page.waitForTimeout(4300);
    expect(state.historyLoads).toBe(before + 1);
    expect(state.summarizeCalls).toBe(1);
});

test('无需压缩时给出可执行的系统提示，且不刷新历史', async ({ page }) => {
    const state = await start(page, { summarizeResponse: {
        success: true, applied: false, reason: 'EMPTY_HISTORY', message: '当前历史不足，无需压缩',
        beforeTokens: 0, afterTokens: 0, keptMessages: 0, durationMs: 20,
    } });
    page.__errors = state.errors;
    const before = state.historyLoads;

    await clickCompress(page);
    await expect(sysNote(page)).toHaveAttribute('data-state', 'ok');
    await expect(sysNote(page)).toContainText('当前还没有可压缩的对话历史');
    expect(state.historyLoads).toBe(before);
    await expect(page.locator('.toast')).toHaveCount(0);
});

test('压缩超时显示超时提示与重试入口，不暴露内部错误码', async ({ page }) => {
    const state = await start(page, { summarizeResponse: {
        success: false, applied: false, reason: 'TIMEOUT', message: '压缩超过 120 秒，本轮继续使用原历史',
        beforeTokens: 0, afterTokens: 0, keptMessages: 0, durationMs: 120000,
    } });
    page.__errors = state.errors;

    await clickCompress(page);
    await expect(sysNote(page)).toHaveAttribute('data-state', 'timeout');
    await expect(sysNote(page)).toContainText('压缩超时');
    await expect(sysNote(page)).toContainText('请稍后重试');
    await expect(sysNote(page)).not.toContainText('TIMEOUT');
    await expect(sysNote(page).getByRole('button', { name: '重新压缩对话上下文' })).toBeVisible();
    await expect(page.locator('.toast')).toHaveCount(0);
});

test('压缩失败说明对象、原因与下一步，不展示裸错误码', async ({ page }) => {
    const state = await start(page, { summarizeResponse: {
        success: false, applied: false, reason: 'SUMMARY_OVERFLOW',
        message: '压缩未完成，本轮历史保持不变：SUMMARY_OVERFLOW',
        beforeTokens: 0, afterTokens: 0, keptMessages: 0, durationMs: 9000,
    } });
    page.__errors = state.errors;

    await clickCompress(page);
    await expect(sysNote(page)).toHaveAttribute('data-state', 'error');
    await expect(sysNote(page)).toContainText('摘要超出上下文窗口');
    await expect(sysNote(page)).toContainText('对话历史未改动');
    await expect(sysNote(page)).not.toContainText('SUMMARY_OVERFLOW');
    await expect(sysNote(page).getByRole('button', { name: '重新压缩对话上下文' })).toBeVisible();
});

test('后端 500 与网络中断分别给出可执行的系统提示', async ({ page }) => {
    const state = await start(page, { summarizeStatus: 500, summarizeResponse: { error: 'boom' } });
    page.__errors = state.errors;

    await clickCompress(page);
    await expect(sysNote(page)).toHaveAttribute('data-state', 'error');
    await expect(sysNote(page)).toContainText('后端处理压缩时出错');
    await expect(sysNote(page)).not.toContainText('boom');
    await expect(page.locator('.toast')).toHaveCount(0);
});

test('请求异常时提示可重试，且菜单恢复可用', async ({ page }) => {
    const state = await start(page, { summarizeAbort: true });
    page.__errors = state.errors;

    await clickCompress(page);
    await expect(sysNote(page)).toHaveAttribute('data-state', 'error');
    await expect(sysNote(page)).toContainText('压缩过程中出现异常');
    await expect(sysNote(page)).toContainText('请稍后重试');

    await page.getByRole('button', { name: '更多对话操作' }).click();
    await expect(page.getByRole('menuitemradio', { name: '压缩对话上下文' })).toBeEnabled();
});

test('亮暗双主题 960×620 下提示仍是纯文字，且不产生横向溢出', async ({ page }) => {
    const state = await start(page, { summarizeResponse: {
        success: false, applied: false, reason: 'TIMEOUT', message: '压缩超过 120 秒',
        beforeTokens: 0, afterTokens: 0, keptMessages: 0, durationMs: 120000,
    } });
    page.__errors = state.errors;
    await page.setViewportSize({ width: 960, height: 620 });
    await clickCompress(page);
    await expect(sysNote(page)).toHaveAttribute('data-state', 'timeout');

    for (const theme of ['light', 'dark']) {
        await page.evaluate((value) => document.documentElement.setAttribute('data-theme', value), theme);
        const metrics = await sysNote(page).evaluate((note) => {
            const css = getComputedStyle(note);
            const retry = note.querySelector('.chat-sys-note-retry');
            return {
                fontSize: css.fontSize, border: css.borderTopWidth, radius: css.borderRadius,
                background: css.backgroundColor, color: css.color,
                overflow: note.scrollWidth - note.clientWidth,
                retryHeight: retry ? retry.getBoundingClientRect().height : 0,
            };
        });
        expect(metrics.fontSize).toBe('12px');           // TY-01：只用令牌字号
        expect(metrics.border).toBe('0px');              // 不是气泡 / 卡片
        expect(metrics.radius).toBe('0px');
        expect(metrics.background).toBe('rgba(0, 0, 0, 0)');
        expect(metrics.overflow).toBeLessThanOrEqual(0); // TY-09 / LY-01
        expect(metrics.retryHeight).toBeGreaterThanOrEqual(24); // AC-01
        expect(metrics.color).toBe(theme === 'light' ? 'rgb(180, 83, 9)' : 'rgb(251, 191, 36)'); // CL-05 语义令牌
        await sysNote(page).screenshot({ path: `test-results/compress-sys-note-${theme}.png`, animations: 'disabled' });
        await page.screenshot({ path: `test-results/compress-sys-note-page-${theme}.png`, animations: 'disabled' });
    }
});
