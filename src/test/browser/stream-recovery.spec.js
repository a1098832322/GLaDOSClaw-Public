const { test, expect } = require('@playwright/test');
const { installApiFixtures } = require('./support/console-api-fixtures');

/**
 * 流式断连重连与恢复（需求 §7.5 / §10.5 / §11.1 / §11.3 / §11.4）前端验收。
 *
 * 覆盖两条独立的渲染路径，且都要求"真实点击 + 检查可见结果"：
 * 1. 流式进行中：STREAM_RETRY 轻量状态条、STREAM_INTERRUPTED 中断卡、
 *    「继续生成」对同一气泡续写；
 * 2. 刷新/重载历史后：streamStatus=partial_interrupted / tool_ambiguous
 *    仍要渲染中断卡（否则用户刷新一次就再也接不上了）。
 */

const PARTIAL_MESSAGE_ID = 'msg-partial-1';
const INTERRUPTED_EVENT = {
    type: 'STREAM_INTERRUPTED',
    continuable: true,
    toolAmbiguous: false,
    reason: 'INCOMPLETE',
    messageId: PARTIAL_MESSAGE_ID,
    contentHash: 'ab12cd34',
    emittedTextLength: 6
};

const RETRY_EVENT = {
    type: 'STREAM_RETRY',
    attempt: 1,
    maxRetries: 3,
    delayMs: 500,
    reason: 'UPSTREAM_TRANSIENT',
    failureKind: 'UPSTREAM_TRANSIENT'
};

const PROVIDER_WITH_RECOVERY = {
    name: 'openai',
    displayName: 'OpenAI',
    authorized: true,
    apiBase: 'https://api.openai.com/v1',
    apiKey: 'sk-test-1234567890abcdef',
    streamRecoveryMode: 'continuation',
    streamMaxRetries: 4,
    streamRetryBaseDelayMs: 800,
    streamRetryMaxDelayMs: 12000,
    streamRetryJitter: false,
    streamRecoveryMaxDurationMs: 45000,
    streamTransport: 'http1',
    streamIdleTimeoutMs: 120000,
    allowTextContinuation: true,
    continuationMaxAttempts: 2,
    streamStats: {
        'llm_stream_retry_total{reason=UPSTREAM_TRANSIENT}': 3,
        'llm_stream_retry_success_total{attempt=1}': 2,
        'llm_stream_partial_interrupted_total': 1
    }
};

/** 把事件对象序列化成 SSE 行；字符串按原样输出（用于 [DONE]）。 */
function sse(...lines) {
    return lines.map(line => (typeof line === 'string' ? `data: ${line}` : `data: ${JSON.stringify(line)}`))
        .join('\n\n') + '\n\n';
}

/**
 * 启动主对话页。
 *
 * <p>历史走单独的路由（而不是夹具的精确路径表）：会话 key 会被
 * encodeURIComponent 编码，按 pathname 精确查表匹配不到。</p>
 */
async function bootChat(page, { history = [], providers = PROVIDER_WITH_RECOVERY } = {}) {
    await page.addInitScript(() => {
        localStorage.setItem('glados_appearance', JSON.stringify({
            version: 2, colorScheme: 'light', minimalAppearance: false
        }));
        localStorage.removeItem('glados_theme');
    });
    await installApiFixtures(page, { '/api/providers': [providers] });

    const state = { history: history.slice(), continueBodies: [], streamBodies: [] };
    // 可选闸门：需要断言"续写进行中"的 DOM 时先卡住历史重载，避免被重绘抢先。
    let releaseHistory = null;
    let historyGate = null;

    await page.route('**/api/sessions/**', async route => {
        if (route.request().method() !== 'GET') return route.fallback();
        if (historyGate) await historyGate;
        return route.fulfill({
            status: 200,
            contentType: 'application/json',
            body: JSON.stringify(state.history)
        });
    });

    await page.goto('/');
    await expect(page.locator('#chatInput')).toBeVisible();
    // 等亮色入场动画播完，几何断言（44px 触摸目标）才取终态。
    // 页面 CSP 禁止 unsafe-eval，waitForFunction 不可用，用 evaluate + rAF 轮询。
    await page.evaluate(() => new Promise(resolve => {
        const startedAt = performance.now();
        const check = () => {
            const active = document.querySelector('.page.active');
            const settled = !active || getComputedStyle(active).transform === 'none';
            if (settled || performance.now() - startedAt > 3000) resolve();
            else requestAnimationFrame(check);
        };
        check();
    }));

    return {
        state,
        gateHistory() {
            historyGate = new Promise(resolve => { releaseHistory = resolve; });
        },
        releaseHistory() {
            if (releaseHistory) releaseHistory();
            historyGate = null;
            releaseHistory = null;
        }
    };
}

/** 打桩 /api/chat/stream 并记录请求体。 */
async function stubChatStream(page, state, body) {
    await page.route('**/api/chat/stream', async route => {
        state.streamBodies.push(JSON.parse(route.request().postData() || '{}'));
        return route.fulfill({
            status: 200,
            headers: { 'Content-Type': 'text/event-stream' },
            body
        });
    });
}

/** 打桩 /api/chat/continue 并记录请求体；body 为函数时按其返回值决定响应。 */
async function stubChatContinue(page, state, handler) {
    await page.route('**/api/chat/continue', async route => {
        state.continueBodies.push(JSON.parse(route.request().postData() || '{}'));
        const response = typeof handler === 'function' ? handler() : handler;
        // 可选闸门：需要断言"续写进行中"的按钮/进度状态时先卡住响应。
        if (response.gate) await response.gate;
        if (response.status && response.status !== 200) {
            return route.fulfill({
                status: response.status,
                contentType: 'application/json',
                body: JSON.stringify({ error: response.error || '' })
            });
        }
        return route.fulfill({
            status: 200,
            headers: { 'Content-Type': 'text/event-stream' },
            body: response.sse
        });
    });
}

async function send(page, text) {
    await page.locator('#chatInput').fill(text);
    await page.locator('#sendBtn').click();
}

/**
 * 切换布尔开关。
 *
 * <p>`.bool-toggle` 是 `display:none` 的原生 checkbox，可见控件是紧随其后的
 * `.toggle-slider`；直接对 checkbox 调 check/uncheck 会因"元素不可见"而超时。</p>
 */
async function setToggle(page, checkboxId, checked) {
    const box = page.locator('#' + checkboxId);
    if ((await box.isChecked()) === checked) return;
    await page.locator('#' + checkboxId + ' + .toggle-slider').click();
    await expect(box).toBeChecked({ checked });
}

// ==================== a. STREAM_RETRY 轻量状态条 ====================

test('STREAM_RETRY 显示"正在重连 1/3"且重试明细可展开', async ({ page }) => {
    const { state } = await bootChat(page);
    // 只推重试事件、不推正文：连接尚未恢复时状态条必须一直可见（不能空白卡死）。
    await stubChatStream(page, state, sse(RETRY_EVENT));
    await send(page, '触发一次重试');

    const notice = page.locator('#chatMessages .stream-retry-notice');
    await expect(notice).toBeVisible();
    await expect(notice.locator('.stream-retry-text')).toHaveText('正在重连 1/3…');

    // 主流程不刷屏：重试次数与计费提示默认折叠。
    const details = notice.locator('.stream-retry-details');
    const detailBody = details.locator('.stream-retry-detail-body');
    await expect(detailBody).toBeHidden();
    await details.locator('summary').click();
    await expect(detailBody).toBeVisible();
    await expect(detailBody).toContainText('本次是第 1 次重试，最多重试 3 次');
    await expect(detailBody).toContainText('重复计费');
});

test('重试恢复后只渲染成功尝试的文本', async ({ page }) => {
    const { state } = await bootChat(page);
    await stubChatStream(page, state, sse(
        RETRY_EVENT,
        { type: 'CONTENT', content: '成功尝试的回答' },
        '[DONE]'
    ));
    await send(page, '重试后成功');

    const bubble = page.locator('#chatMessages .message.assistant');
    await expect(bubble).toHaveCount(1);
    await expect(bubble).toContainText('成功尝试的回答');
    // 重试状态条转为"已恢复"，不再宣称正在重试。
    await expect(page.locator('#chatMessages .stream-retry-notice')).toContainText('连接已恢复');
    await expect(page.locator('#chatMessages .stream-retry-text')).not.toHaveText(/正在重试/);
});

// ==================== b/c. STREAM_INTERRUPTED 中断卡 ====================

test('工具调用格式恢复继续同一轮任务，成功后不显示中断卡', async ({ page }) => {
    const { state } = await bootChat(page);
    await stubChatStream(page, state, sse(
        { ...RETRY_EVENT, maxRetries: 2, delayMs: 0, reason: 'invalid_tool_calls', failureKind: 'INVALID_TOOL_CALLS' },
        { type: 'CONTENT', content: '已经恢复并继续完成任务。' },
        '[DONE]'
    ));
    await send(page, '继续执行任务');
    await expect(page.locator('#chatMessages .stream-retry-notice')).toContainText('工具调用已恢复');
    await expect(page.locator('#chatMessages')).toContainText('已经恢复并继续完成任务。');
    await expect(page.locator('#chatMessages .stream-interrupted-card')).toHaveCount(0);
    await expect(page.locator('#chatMessages .message.assistant')).toHaveCount(1);
});

test('STREAM_INTERRUPTED（可继续）保留已显示文本并给出可点的继续按钮', async ({ page }) => {
    const { state } = await bootChat(page);
    await stubChatStream(page, state, sse(
        { type: 'CONTENT', content: '这是第一段' },
        INTERRUPTED_EVENT,
        '[DONE]'
    ));
    await send(page, '写一段长文');

    const card = page.locator('#chatMessages .stream-interrupted-card');
    await expect(card).toBeVisible();
    await expect(card).toContainText('流式响应中断');
    await expect(card).toContainText('已保留已生成的 6 个字符');
    await expect(card).toContainText('连接提前关闭，回答可能不完整');
    // 已显示文本必须保留，且不能被复制成第二份完整消息。
    await expect(page.locator('#chatMessages .message.assistant')).toHaveCount(1);
    await expect(page.locator('#chatMessages')).toContainText('这是第一段');

    await expect(card.locator('.stream-continue-btn')).toBeEnabled();
    await expect(card.locator('.stream-restart-btn')).toBeEnabled();
    await expect(card).toHaveAttribute('data-partial-message-id', PARTIAL_MESSAGE_ID);
    await expect(card.locator('.stream-interrupted-warning')).toHaveCount(0);
});

test('toolAmbiguous 时显示高优先级警告且继续按钮禁用', async ({ page }) => {
    const { state } = await bootChat(page);
    await stubChatStream(page, state, sse(
        { type: 'CONTENT', content: '调用了工具' },
        {
            type: 'STREAM_INTERRUPTED',
            continuable: false,
            toolAmbiguous: true,
            reason: 'INCOMPLETE',
            messageId: PARTIAL_MESSAGE_ID,
            contentHash: 'ff00ff00',
            emittedTextLength: 5
        },
        '[DONE]'
    ));
    await send(page, '执行一个工具');

    const card = page.locator('#chatMessages .stream-interrupted-card');
    await expect(card).toBeVisible();
    await expect(card).toHaveClass(/is-tool-ambiguous/);
    const warning = card.locator('.stream-interrupted-warning');
    await expect(warning).toBeVisible();
    await expect(warning).toContainText('工具调用过程中连接中断。为避免重复执行操作，系统没有自动重试。请检查工具执行状态后再决定是否继续。');
    await expect(card.locator('.stream-continue-btn')).toBeDisabled();
    await expect(card.locator('.stream-restart-btn')).toBeEnabled();
});

// ==================== d. 继续生成 ====================

test('继续生成只发一次 /api/chat/continue，续写追加到同一气泡', async ({ page }) => {
    const { state, gateHistory, releaseHistory } = await bootChat(page);
    await stubChatStream(page, state, sse(
        { type: 'CONTENT', content: '这是第一段' },
        INTERRUPTED_EVENT,
        '[DONE]'
    ));
    let releaseContinue = null;
    const continueGate = new Promise(resolve => { releaseContinue = resolve; });
    await stubChatContinue(page, state, () => ({
        gate: continueGate,
        sse: sse({ type: 'CONTENT', content: '，这是续写的第二段' }, '[DONE]')
    }));

    await send(page, '写一段长文');
    const sessionId = await page.evaluate(() => window.app.chatSessionId);

    // 卡住随后的历史重载：先断言"续写落在原气泡里"，而不是被重绘掩盖。
    gateHistory();
    await page.locator('#chatMessages .stream-continue-btn').click();

    // 进行中：按钮禁用并显示进度，避免重复提交。
    await expect(page.locator('#chatMessages .stream-continue-btn')).toBeDisabled();
    await expect(page.locator('#chatMessages .stream-restart-btn')).toBeDisabled();
    await expect(page.locator('#chatMessages .stream-interrupted-status')).toHaveText('正在继续生成…');

    await expect.poll(() => state.continueBodies.length).toBe(1);
    expect(state.continueBodies[0].sessionId).toBe(sessionId);
    expect(state.continueBodies[0].partialMessageId).toBe(PARTIAL_MESSAGE_ID);

    releaseContinue();

    // 续写内容进入同一个气泡，不新增气泡。
    await expect(page.locator('#chatMessages .message.assistant')).toHaveCount(1);
    await expect(page.locator('#chatMessages')).toContainText('这是第一段');
    await expect(page.locator('#chatMessages')).toContainText('，这是续写的第二段');

    // 放行重载：服务端结果为准，气泡数量不变。
    state.history = [
        { role: 'user', content: '写一段长文', messageId: 'u1' },
        {
            role: 'assistant',
            content: '这是第一段，这是续写的第二段',
            messageId: PARTIAL_MESSAGE_ID,
            streamStatus: 'completed',
            continuationAttempt: 1
        }
    ];
    releaseHistory();
    await expect(page.locator('#chatMessages .message.assistant')).toHaveCount(1);
    await expect(page.locator('#chatMessages')).toContainText('这是续写的第二段');
    await expect(page.locator('#chatMessages .stream-interrupted-card')).toHaveCount(0);
});

test('继续生成失败（409）时把后端 message 原样展示出来', async ({ page }) => {
    const { state } = await bootChat(page);
    await stubChatStream(page, state, sse(
        { type: 'CONTENT', content: '这是第一段' },
        INTERRUPTED_EVENT,
        '[DONE]'
    ));
    await stubChatContinue(page, state, {
        status: 409,
        error: '该部分回复正在继续生成，请勿重复提交'
    });

    await send(page, '写一段长文');
    await page.locator('#chatMessages .stream-continue-btn').click();

    const status = page.locator('#chatMessages .stream-interrupted-status');
    await expect(status).toContainText('该部分回复正在继续生成，请勿重复提交');
    // 失败后可重试：按钮重新可用。
    await expect(page.locator('#chatMessages .stream-continue-btn')).toBeEnabled();
    await expect(page.locator('#chatMessages .stream-restart-btn')).toBeEnabled();
});

test('实时中断事件不带 messageId 时，从会话历史补齐后再继续生成', async ({ page }) => {
    const { state } = await bootChat(page);
    // 与后端实际行为一致：STREAM_INTERRUPTED 的 messageId 为空串。
    await stubChatStream(page, state, sse(
        { type: 'CONTENT', content: '这是第一段' },
        Object.assign({}, INTERRUPTED_EVENT, { messageId: '' }),
        '[DONE]'
    ));
    await stubChatContinue(page, state, { sse: sse({ type: 'CONTENT', content: '续写' }, '[DONE]') });

    await send(page, '写一段长文');
    const sessionId = await page.evaluate(() => window.app.chatSessionId);
    const card = page.locator('#chatMessages .stream-interrupted-card');
    await expect(card).toBeVisible();
    await expect(card).toHaveAttribute('data-partial-message-id', '');

    // 历史接口（需求 §10.5）才带 messageId，用它补齐。
    state.history = [
        { role: 'user', content: '写一段长文', messageId: 'u1' },
        {
            role: 'assistant',
            content: '这是第一段',
            messageId: 'resolved-partial-id',
            streamStatus: 'partial_interrupted',
            streamInterruptReason: 'INCOMPLETE'
        }
    ];

    await page.locator('#chatMessages .stream-continue-btn').click();
    await expect.poll(() => state.continueBodies.length).toBe(1);
    expect(state.continueBodies[0].sessionId).toBe(sessionId);
    expect(state.continueBodies[0].partialMessageId).toBe('resolved-partial-id');
});

// ==================== f. 历史回放 ====================

test('历史里 streamStatus=partial_interrupted 的消息仍渲染中断卡与继续按钮', async ({ page }) => {
    const { state } = await bootChat(page, {
        history: [
            { role: 'user', content: '请写一段长文', messageId: 'u1' },
            {
                role: 'assistant',
                content: '刷新后仍然保留的部分内容',
                messageId: PARTIAL_MESSAGE_ID,
                streamStatus: 'partial_interrupted',
                streamInterruptReason: 'INCOMPLETE',
                streamContentHash: 'ab12cd34',
                continuationAttempt: 0
            }
        ]
    });
    expect(state.history.length).toBe(2);

    const card = page.locator('#chatMessages .stream-interrupted-card');
    await expect(card).toBeVisible();
    await expect(card).toHaveAttribute('data-partial-message-id', PARTIAL_MESSAGE_ID);
    await expect(card.locator('.stream-continue-btn')).toBeEnabled();
    await expect(page.locator('#chatMessages')).toContainText('刷新后仍然保留的部分内容');
});

test('历史里 streamStatus=tool_ambiguous 的消息渲染警告且禁用继续', async ({ page }) => {
    await bootChat(page, {
        history: [
            { role: 'user', content: '执行一个工具', messageId: 'u1' },
            {
                role: 'assistant',
                content: '工具执行到一半',
                messageId: 'msg-partial-2',
                streamStatus: 'tool_ambiguous',
                streamInterruptReason: 'INCOMPLETE'
            }
        ]
    });

    const card = page.locator('#chatMessages .stream-interrupted-card');
    await expect(card).toBeVisible();
    await expect(card.locator('.stream-interrupted-warning')).toBeVisible();
    await expect(card.locator('.stream-continue-btn')).toBeDisabled();
});

test('历史里 streamStatus=completed 的消息不渲染中断卡', async ({ page }) => {
    await bootChat(page, {
        history: [
            { role: 'user', content: '你好', messageId: 'u1' },
            { role: 'assistant', content: '完整回答', messageId: 'm1', streamStatus: 'completed' }
        ]
    });

    await expect(page.locator('#chatMessages .message.assistant')).toHaveCount(1);
    await expect(page.locator('#chatMessages')).toContainText('完整回答');
    await expect(page.locator('#chatMessages .stream-interrupted-card')).toHaveCount(0);
});

// ==================== g. Provider 表单 ====================

test('Provider 编辑弹窗回填流式恢复字段，保存时随 PUT 提交', async ({ page }) => {
    const writes = [];
    await bootChat(page);
    await page.route('**/api/providers/**', route => {
        if (route.request().method() !== 'GET') {
            writes.push({ method: route.request().method(), body: route.request().postDataJSON() });
        }
        return route.fallback();
    });

    await page.evaluate(() => { window.location.hash = '#models'; });
    await expect(page.locator('#page-models')).toHaveClass(/active/);
    await page.locator('.provider-card[data-provider="openai"] [data-app-action="editProvider"]').click();
    // 流式恢复区默认折叠（避免设置弹窗被高级项撑长）。
    await expect(page.locator('.provider-stream-recovery .model-advanced-body')).toBeHidden();
    await page.locator('.provider-stream-recovery > summary').click();

    // 回填：全部取自 provider 配置，而不是默认值。
    await expect(page.locator('#modalStreamRecoveryMode')).toHaveValue('continuation');
    await expect(page.locator('#modalStreamMaxRetries')).toHaveValue('4');
    await expect(page.locator('#modalStreamRetryBaseDelayMs')).toHaveValue('800');
    await expect(page.locator('#modalStreamRetryMaxDelayMs')).toHaveValue('12000');
    await expect(page.locator('#modalStreamRetryJitter')).not.toBeChecked();
    await expect(page.locator('#modalStreamRecoveryMaxDurationMs')).toHaveValue('45000');
    await expect(page.locator('#modalStreamTransport')).toHaveValue('http1');
    await expect(page.locator('#modalStreamIdleTimeoutMs')).toHaveValue('120000');
    await expect(page.locator('#modalStreamAllowTextContinuation')).toBeChecked();
    await expect(page.locator('#modalContinuationMaxAttempts')).toHaveValue('2');

    // 只读统计摘要。
    const stats = page.locator('.provider-stream-stats');
    await expect(stats).toBeVisible();
    await expect(stats).toContainText('重试 3 次 / 成功 2 / 中断 1');

    // 每项都有说明文字，避免用户猜数值含义。
    await expect(page.locator('.provider-stream-recovery small').first()).toContainText('已输出内容不会被重放');
    await expect(page.locator('.provider-stream-recovery')).toContainText('HTTP/1.1 回退');
    await expect(page.locator('.provider-stream-recovery')).toContainText('可能重复或改变结论，默认关闭');

    await page.locator('#modalStreamRecoveryMode').selectOption('safe');
    await page.locator('#modalStreamMaxRetries').fill('2');
    await setToggle(page, 'modalStreamAllowTextContinuation', false);
    await page.locator('#modalCancel').click();

    // 取消不写服务端。
    expect(writes.length).toBe(0);

    // 再次打开并保存：PUT body 必须带上全部流式恢复字段。
    await page.locator('.provider-card[data-provider="openai"] [data-app-action="editProvider"]').click();
    await page.locator('.provider-stream-recovery > summary').click();
    await page.locator('#modalStreamRecoveryMode').selectOption('safe');
    await page.locator('#modalStreamMaxRetries').fill('2');
    await setToggle(page, 'modalStreamRetryJitter', true);
    await setToggle(page, 'modalStreamAllowTextContinuation', false);
    await page.locator('#modalConfirm').click();

    await expect.poll(() => writes.length).toBe(1);
    expect(writes[0].method).toBe('PUT');
    const body = writes[0].body;
    expect(body.streamRecoveryMode).toBe('safe');
    expect(body.streamMaxRetries).toBe(2);
    expect(body.streamRetryJitter).toBe(true);
    expect(body.allowTextContinuation).toBe(false);
    expect(body.streamRetryBaseDelayMs).toBe(800);
    expect(body.streamRetryMaxDelayMs).toBe(12000);
    expect(body.streamRecoveryMaxDurationMs).toBe(45000);
    expect(body.streamTransport).toBe('http1');
    expect(body.streamIdleTimeoutMs).toBe(120000);
    expect(body.continuationMaxAttempts).toBe(2);
});

test('流式恢复非法值在前端被拦截并给出可读提示', async ({ page }) => {
    const writes = [];
    await bootChat(page);
    await page.route('**/api/providers/**', route => {
        if (route.request().method() !== 'GET') {
            writes.push({ method: route.request().method(), body: route.request().postDataJSON() });
        }
        return route.fallback();
    });

    await page.evaluate(() => { window.location.hash = '#models'; });
    await expect(page.locator('#page-models')).toHaveClass(/active/);
    await page.locator('.provider-card[data-provider="openai"] [data-app-action="editProvider"]').click();
    await page.locator('.provider-stream-recovery > summary').click();

    await page.locator('#modalStreamMaxRetries').fill('9');
    await page.locator('#modalConfirm').click();

    await expect(page.locator('#toastContainer')).toContainText('streamMaxRetries 必须在 0~5 之间，当前：9');
    // 弹窗保持打开、没有发出注定 400 的请求。
    await expect(page.locator('#modal')).toHaveClass(/active/);
    expect(writes.length).toBe(0);
});

// ==================== h. 无障碍 ====================

test('中断卡有 aria-live 文本，继续按钮触摸目标不小于 44px', async ({ page }) => {
    const { state } = await bootChat(page);
    await stubChatStream(page, state, sse(
        { type: 'CONTENT', content: '这是第一段' },
        INTERRUPTED_EVENT,
        '[DONE]'
    ));
    await send(page, '写一段长文');

    const card = page.locator('#chatMessages .stream-interrupted-card');
    await expect(card).toBeVisible();
    await expect(card).toHaveAttribute('aria-live', 'polite');
    // 状态必须有文本，不能只靠颜色区分。
    await expect(card.locator('.stream-interrupted-status')).toHaveAttribute('aria-live', 'polite');

    const box = await card.locator('.stream-continue-btn').boundingBox();
    expect(box).not.toBeNull();
    expect(box.height).toBeGreaterThanOrEqual(44);

    const restartBox = await card.locator('.stream-restart-btn').boundingBox();
    expect(restartBox).not.toBeNull();
    expect(restartBox.height).toBeGreaterThanOrEqual(44);
});

test('reduced motion 下重试状态条不播持续动画', async ({ page }) => {
    await page.emulateMedia({ reducedMotion: 'reduce' });
    const { state } = await bootChat(page);
    await stubChatStream(page, state, sse(RETRY_EVENT));
    await send(page, '触发一次重试');

    const notice = page.locator('#chatMessages .stream-retry-notice');
    await expect(notice).toBeVisible();
    const spinnerAnimation = await notice.locator('.stream-retry-spinner')
        .evaluate(el => getComputedStyle(el).animationName);
    expect(spinnerAnimation).toBe('none');
    // 状态仍以文本表达，不依赖动画。
    await expect(notice.locator('.stream-retry-text')).toContainText('正在重连');
});

test('仅思考重连清空旧思考，并保留恢复次数', async ({ page }) => {
    const { state } = await bootChat(page);
    await stubChatStream(page, state, sse(
        { type: 'THINKING', content: '旧思考不应拼接' },
        { ...RETRY_EVENT, maxRetries: 5, resetThinking: true },
        { type: 'THINKING', content: '新的思考过程' },
        { type: 'CONTENT', content: '恢复后的完整回答' }, '[DONE]'
    ));
    await send(page, '测试思考重连');
    const bubble = page.locator('#chatMessages .message.assistant');
    await expect(bubble).toContainText('新的思考过程');
    await expect(bubble).not.toContainText('旧思考不应拼接');
    await expect(bubble).toContainText('第 1 次重连成功');
});

test('5 次重连失败显示终态和操作，错误不混入正文', async ({ page }) => {
    const { state } = await bootChat(page);
    await stubChatStream(page, state, sse(
        ...Array.from({ length: 5 }, (_, i) => ({ ...RETRY_EVENT, attempt: i + 1, maxRetries: 5 })),
        '[ERROR]上游服务不可用'
    ));
    await send(page, '检查失败提示');
    const notice = page.locator('#chatMessages .stream-retry-notice');
    await expect(notice).toHaveClass(/is-failed/);
    await expect(notice).toContainText('已自动重连 5/5 次，仍无法连接');
    await expect(notice.getByRole('button', { name: '重试本轮', exact: true })).toBeVisible();
    await expect(notice.getByRole('button', { name: '编辑后重发', exact: true })).toBeVisible();
    await expect(page.locator('#chatMessages .stream-recovery-error')).toHaveText('上游服务不可用');
});

test('点击重试本轮使用 retry 端点，原位替换回复且不追加用户消息', async ({ page }) => {
    const { state } = await bootChat(page, { history: [
        { role: 'user', content: '原始问题', messageId: 'retry-u' },
        { role: 'assistant', content: '原有部分回复', messageId: 'retry-a', streamStatus: 'partial_interrupted' },
    ] });
    const requests = [];
    await page.route('**/api/chat/retry', async route => {
        requests.push(route.request().postDataJSON());
        state.history[1] = { ...state.history[1], content: '替换后的完整回复', streamStatus: 'completed' };
        await route.fulfill({ status: 200, contentType: 'text/event-stream', body: sse({ type: 'CONTENT', content: '替换后的完整回复' }, '[DONE]') });
    });
    await page.locator('#chatMessages .message.assistant .message-retry-btn').first().click();
    await expect.poll(() => requests.length).toBe(1);
    expect(requests[0].messageId).toBe('retry-a');
    expect(requests[0].message).toBeUndefined();
    await expect(page.locator('#chatMessages .message.assistant')).toContainText('替换后的完整回复');
    await expect(page.locator('#chatMessages .message.user')).toHaveCount(1);
    await expect(page.locator('#chatMessages .message.assistant')).toHaveCount(1);
    expect(state.streamBodies).toHaveLength(0);
});

test('传输断线只查询已有轮次，完成后恢复持久化正文', async ({ page }) => {
    const { state } = await bootChat(page);
    let running = true, reads = 0;
    await page.route('**/api/chat/status**', route => {
        reads++;
        return route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify({ running, state: running ? 'RUNNING' : 'COMPLETED', turnId: 'transport-1' }) });
    });
    await stubChatStream(page, state, sse({ type: 'CONTENT', content: '已经接收的部分' }));
    await send(page, '断线恢复');
    await expect(page.locator('#chatMessages .stream-transport-notice')).toContainText('后台仍在执行');
    expect(reads).toBeGreaterThan(0);
    state.history = [{ role: 'user', content: '断线恢复', messageId: 'u1' }, { role: 'assistant', content: '后台完成的最终正文', messageId: 'a1' }];
    running = false;
    await expect(page.locator('#chatMessages .message.assistant')).toContainText('后台完成的最终正文');
    expect(state.streamBodies).toHaveLength(1);
});

test('续写传输断线后等待原轮次完成，不重复请求生成', async ({ page }) => {
    const { state } = await bootChat(page, { history: [
        { role: 'user', content: '原始问题', messageId: 'u1' },
        { role: 'assistant', content: '已有正文', messageId: PARTIAL_MESSAGE_ID, streamStatus: 'partial_interrupted', streamContentHash: 'ab12cd34' }
    ] });
    let running = true, reads = 0;
    await page.route('**/api/chat/status**', route => {
        reads++;
        return route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify({ running, state: running ? 'RUNNING' : 'COMPLETED', turnId: 'continue-transport', startedAt: Date.now() }) });
    });
    await stubChatContinue(page, state, { sse: sse({ type: 'CONTENT', content: '新增片段' }) });
    await page.locator('#chatMessages .stream-continue-btn').click();
    await expect(page.locator('#chatMessages .stream-transport-notice')).toContainText('后台仍在执行');
    expect(reads).toBeGreaterThan(0);
    state.history[1] = { ...state.history[1], content: '已有正文新增片段最终内容', streamStatus: 'completed' };
    running = false;
    await expect(page.locator('#chatMessages .message.assistant')).toContainText('已有正文新增片段最终内容');
    expect(state.continueBodies).toHaveLength(1);
    expect(state.streamBodies).toHaveLength(0);
    await expect(page.locator('#chatMessages .message.user')).toHaveCount(1);
});

test('重试失败恢复原回复，错误提示不混入正文', async ({ page }) => {
    const { state, gateHistory, releaseHistory } = await bootChat(page, { history: [
        { role: 'user', content: '原始问题', messageId: 'u1' },
        { role: 'assistant', content: '应保留的原有正文', messageId: 'a1', streamStatus: 'partial_interrupted' }
    ] });
    await page.route('**/api/chat/retry', route => route.fulfill({ status: 200, contentType: 'text/event-stream', body: sse(
        { ...RETRY_EVENT, attempt: 5, maxRetries: 5 }, '[ERROR]上游始终不可用', '[DONE]'
    ) }));
    // 控制接收终态后的历史重载，检查错误不会成为 assistant 正文。
    // retryFailedTurn 会先读取一次历史以定位目标，之后才阻塞最终重载。
    let historyReads = 0;
    await page.route('**/api/sessions/**', async route => {
        if (route.request().method() !== 'GET') return route.fallback();
        historyReads++;
        if (historyReads > 1) return route.fallback();
        gateHistory();
        return route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify(state.history) });
    });
    await page.locator('#chatMessages .message.assistant .message-retry-btn').first().click();
    await expect(page.locator('#chatMessages .stream-retry-notice')).toContainText('已自动重连 5/5 次，仍无法连接');
    await expect(page.locator('#chatMessages .message-content-text')).toHaveCount(0);
    releaseHistory();
    await expect(page.locator('#chatMessages .message.assistant')).toContainText('应保留的原有正文');
    await expect(page.locator('#chatMessages .message.user')).toHaveCount(1);
    expect(state.streamBodies).toHaveLength(0);
});

test('断线查询忽略上一轮的过期终态，等待当前轮次登记', async ({ page }) => {
    const { state } = await bootChat(page);
    let current = false;
    await page.route('**/api/chat/status**', route => route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify(
        current ? { running: false, state: 'COMPLETED', turnId: 'current-turn', startedAt: Date.now() }
            : { running: false, state: 'COMPLETED', turnId: 'old-turn', startedAt: Date.now() - 60_000 }
    ) }));
    await stubChatStream(page, state, sse({ type: 'CONTENT', content: '本轮部分内容' }));
    await send(page, '当前轮次');
    await expect(page.locator('#chatMessages .stream-transport-notice')).toContainText('正在查询后台执行状态');
    await expect(page.locator('#chatMessages')).toContainText('本轮部分内容');
    state.history = [{ role: 'user', content: '当前轮次', messageId: 'u1' }, { role: 'assistant', content: '当前轮次最终结果', messageId: 'a1' }];
    current = true;
    await expect(page.locator('#chatMessages')).toContainText('当前轮次最终结果');
    expect(state.streamBodies).toHaveLength(1);
});
