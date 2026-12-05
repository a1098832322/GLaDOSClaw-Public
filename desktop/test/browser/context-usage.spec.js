const { test, expect } = require('@playwright/test');
const messages = (page) => page.locator('.chat-msgs:not([hidden])');
const row = (page, id) => page.locator(`.chat-sess[data-session-id="${id}"] .chat-sess-main`);
const panel = (page) => page.locator('.context-panel');

/** 五段构成的样本：五段之和正好等于 promptTokens，与后端归一化的输出同构。 */
const SEGMENTS = [
    { key: 'system', tokens: 4352 },
    { key: 'tools', tokens: 15360 },
    { key: 'messages', tokens: 86784 },
    { key: 'mcp', tokens: 256 },
    { key: 'skills', tokens: 1536 },
];

async function start(page, { messages: historyMessages, theme = 'dark' } = {}) {
    const state = { errors: [] };
    page.on('pageerror', (error) => state.errors.push(error.message));
    await page.addInitScript((theme) => {
        localStorage.setItem('deskApiBase', location.origin);
        window.glaDOS = {
            platform: 'darwin', getPrefs: async () => ({ prefs: { theme, onboardingDone: true, notifications: {} } }),
            getAuthStatus: async () => ({ authenticated: true, authEnabled: false }), getBackendStatus: async () => ({ state: 'running' }),
            onPrefsChanged() {}, onBackendStateChange() {}, onWindowFocus() {}, onDeepLink() {}, rendererReady() {},
            openExternal() {}, apiAbort() {},
            apiRequest: async (spec, onChunk, onEnd) => {
                if (spec.path === '/api/chat/stream' || spec.path === '/api/chat/continue') {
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
    }, theme);
    await page.route('**/api/**', async (route) => {
        const uri = decodeURIComponent(new URL(route.request().url()).pathname);
        const data = {
            '/api/sessions': [{ key: 'web:main', firstMessage: 'main' }],
            '/api/sessions/web:main': historyMessages || [],
            '/api/models': [{ name: 'demo', authorized: true }],
            '/api/config/model': { model: 'demo' }, '/api/config/agent': {},
            '/api/security/approvals': [], '/api/subagents': [], '/api/agents': { agents: [] },
        }[uri] || {};
        return route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify(data) });
    });
    await page.goto('/#/chat?session=web%3Amain');
    await expect(row(page, 'web:main')).toBeVisible();
    return state;
}

function historyWithSegments() {
    return [
        { role: 'user', content: '现在有多少上下文？', messageId: 'u-1' },
        {
            role: 'assistant', content: '这是历史回复', messageId: 'a-1',
            createdAt: '2026-11-15T12:15:30+08:00',
            modelInfo: { modelDisplayName: 'demo' },
            tokenUsage: {
                promptTokens: 108288, requestPromptTokens: 108288, completionTokens: 512, totalTokens: 108800,
                cachedTokens: 64000, modelContextWindow: 256000,
                contextSource: 'provider_actual', contextWindowSource: 'configured',
                contextSegments: SEGMENTS, contextSegmentsSource: 'estimated_normalized',
            },
        },
    ];
}

test('history message opens the context composition panel with five segments', async ({ page }) => {
    await start(page, { messages: historyWithSegments() });
    const button = page.locator('.chat-msg.assistant .chat-context-usage').last();
    await expect(button).toHaveText('上下文 108.3K/256K · 42.30%');
    await button.click();
    await expect(panel(page)).toBeVisible();
    await expect(button).toHaveAttribute('aria-expanded', 'true');
    await expect(panel(page).locator('.context-panel-percent')).toHaveText('42.30%');
    await expect(panel(page).locator('.context-panel-used')).toHaveText('已使用 108.3K / 256K');
    await expect(panel(page).locator('.context-badge')).toHaveText('供应商实测');
    const rows = panel(page).locator('.context-legend-row');
    await expect(rows).toHaveCount(5);
    await expect(rows.nth(0)).toContainText('系统提示词');
    await expect(rows.nth(1)).toContainText('工具及子智能体');
    await expect(rows.nth(2)).toContainText('对话消息');
    await expect(rows.nth(3)).toContainText('MCP 与插件');
    await expect(rows.nth(4)).toContainText('技能');
    // 各行百分比相对上下文窗口，五行之和等于头部百分比。
    const percents = await panel(page).locator('.context-legend-percent').allInnerTexts();
    expect(percents).toEqual(['1.7%', '6%', '33.9%', '0.1%', '0.6%']);
    const sum = percents.reduce((acc, value) => acc + parseFloat(value), 0);
    expect(sum).toBeCloseTo(42.3, 1);
    await expect(panel(page).locator('.context-panel-foot')).toContainText('256K 上下文 · demo');
    await expect(panel(page).locator('.context-panel-note')).toContainText('构成按本地估算归一化');
});

test('panel closes with Escape and returns focus to the trigger', async ({ page }) => {
    await start(page, { messages: historyWithSegments() });
    const button = page.locator('.chat-msg.assistant .chat-context-usage').last();
    await button.focus();
    await page.keyboard.press('Enter');
    await expect(panel(page)).toBeVisible();
    await page.keyboard.press('Escape');
    await expect(panel(page)).toHaveCount(0);
    await expect(button).toHaveAttribute('aria-expanded', 'false');
    await expect(button).toBeFocused();
});

test('legacy message without segments degrades to a total-only panel', async ({ page }) => {
    await start(page, { messages: [
        { role: 'user', content: '旧会话问题', messageId: 'u-old' },
        {
            role: 'assistant', content: '旧会话回复', messageId: 'a-old',
            tokenUsage: { promptTokens: 51200, requestPromptTokens: 51200, totalTokens: 51840, modelContextWindow: 256000 },
        },
    ] });
    await page.locator('.chat-msg.assistant .chat-context-usage').last().click();
    await expect(panel(page)).toBeVisible();
    await expect(panel(page).locator('.context-legend-empty')).toContainText('没有构成明细');
    await expect(panel(page).locator('.context-legend-row')).toHaveCount(0);
    await expect(panel(page).locator('.context-meter-seg')).toHaveCount(1);
});

test('merged bubble keeps only the latest request composition', async ({ page }) => {
    // 连续 assistant 消息会合并成一个气泡：总量取最后一条，构成也必须取最后一条，
    // 否则面板会拿上一轮的构成配这一轮的总量。
    await start(page, { messages: [
        { role: 'user', content: '问', messageId: 'u' },
        {
            role: 'assistant', content: '第一段', messageId: 'a1',
            tokenUsage: {
                promptTokens: 40000, requestPromptTokens: 40000, totalTokens: 40100, modelContextWindow: 256000,
                contextSource: 'provider_actual', contextSegments: [{ key: 'messages', tokens: 40000 }],
                contextSegmentsSource: 'estimated_normalized',
            },
        },
        {
            role: 'assistant', content: '第二段', messageId: 'a2',
            tokenUsage: { promptTokens: 80000, requestPromptTokens: 80000, totalTokens: 80200, modelContextWindow: 256000 },
        },
    ] });
    await expect(page.locator('.chat-msg.assistant')).toHaveCount(1);
    const button = page.locator('.chat-context-usage').last();
    await expect(button).toContainText('上下文 80K/256K');
    await button.click();
    await expect(panel(page).locator('.context-legend-row')).toHaveCount(0);
    await expect(panel(page).locator('.context-legend-empty')).toContainText('没有构成明细');
});

test('panel stays inside a 960x620 window and does not overflow horizontally', async ({ page }) => {
    await page.setViewportSize({ width: 960, height: 620 });
    await start(page, { messages: historyWithSegments() });
    await page.locator('.chat-msg.assistant .chat-context-usage').last().click();
    await expect(panel(page)).toBeVisible();
    const box = await panel(page).boundingBox();
    expect(box.x).toBeGreaterThanOrEqual(0);
    expect(box.y).toBeGreaterThanOrEqual(0);
    expect(box.x + box.width).toBeLessThanOrEqual(960);
    expect(box.y + box.height).toBeLessThanOrEqual(620);
    const overflow = await page.evaluate(() => document.documentElement.scrollWidth - window.innerWidth);
    expect(overflow).toBeLessThanOrEqual(0);
});

test('streaming token usage carries segments into the footer panel', async ({ page }) => {
    await start(page, { messages: historyWithSegments() });
    await page.getByRole('textbox', { name: '消息输入框' }).fill('继续');
    await page.getByRole('button', { name: '发送', exact: true }).click();
    await expect.poll(() => page.evaluate(() => !!window.testStream)).toBe(true);
    await page.evaluate((segments) => testStream.emit({
        type: 'TOKEN_USAGE', promptTokens: 108288, requestPromptTokens: 108288, completionTokens: 20,
        totalTokens: 108308, modelContextWindow: 256000, contextSource: 'provider_actual',
        contextWindowSource: 'configured', contextSegments: segments, contextSegmentsSource: 'estimated_normalized',
    }), SEGMENTS);
    await page.evaluate(() => testStream.emit({ type: 'CONTENT', content: '好的' }));
    await page.evaluate(() => testStream.finish());
    const liveButton = page.locator('.chat-msg.assistant .chat-context-usage').last();
    await expect(liveButton).toContainText('上下文 108.3K/256K');
    await liveButton.click();
    await expect(panel(page).locator('.context-legend-row')).toHaveCount(5);
});

/**
 * 生成过程中（首个请求还没返回）也必须能看构成：请求发出前先到一条 CONTEXT_ESTIMATE，
 * 数字是本地估算，来源徽标必须如实标注；实测到达后就地换成供应商实测，面板不闪断。
 */
test('reply can open the estimated composition while it is still streaming', async ({ page }) => {
    await start(page, { messages: historyWithSegments() });
    await page.getByRole('textbox', { name: '消息输入框' }).fill('继续');
    await page.getByRole('button', { name: '发送', exact: true }).click();
    await expect.poll(() => page.evaluate(() => !!window.testStream)).toBe(true);

    const live = page.locator('.chat-live-meta');
    const button = live.locator('.chat-context-usage');
    // 一条用量都还没到：不做假入口，按钮禁用。
    await expect(button).toBeDisabled();
    await expect(button).toHaveText('上下文：等待用量');

    await page.evaluate((segments) => testStream.emit({
        type: 'CONTEXT_ESTIMATE', requestPromptTokens: 108288, modelContextWindow: 256000,
        contextSource: 'estimated', contextWindowSource: 'configured',
        contextSegments: segments, contextSegmentsSource: 'estimated',
    }), SEGMENTS);
    await expect(button).toBeEnabled();
    await expect(button).toHaveText('上下文 108.3K/256K · 42.30%');

    await button.click();
    await expect(panel(page)).toBeVisible();
    await expect(panel(page).locator('.context-badge')).toHaveText('本地估算');
    await expect(panel(page).locator('.context-legend-row')).toHaveCount(5);
    await expect(panel(page).locator('.context-panel-note')).toContainText('均为本地估算');

    // 实测到达：面板开着也要换成实测口径，而不是停在旧数字上。
    await page.evaluate((segments) => testStream.emit({
        type: 'TOKEN_USAGE', promptTokens: 108288, requestPromptTokens: 108288, completionTokens: 20,
        totalTokens: 108308, modelContextWindow: 256000, contextSource: 'provider_actual',
        contextWindowSource: 'configured', contextSegments: segments, contextSegmentsSource: 'estimated_normalized',
    }), SEGMENTS);
    await expect(panel(page).locator('.context-badge')).toHaveText('供应商实测');

    // 收尾时页脚接手同一个面板，锚点由状态行换到正式按钮，不该静默消失。
    await page.evaluate(() => testStream.emit({ type: 'CONTENT', content: '好的' }));
    await page.evaluate(() => testStream.finish());
    await expect(live).toHaveCount(0);
    await expect(panel(page)).toBeVisible();
    await expect(page.locator('.chat-msg.assistant').last().locator('.chat-msg-foot .chat-context-usage'))
        .toHaveAttribute('aria-expanded', 'true');
});
