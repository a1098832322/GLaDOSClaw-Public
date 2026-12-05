const { test, expect } = require('@playwright/test');
const messages = (page) => page.locator('.chat-msgs:not([hidden])');
const row = (page, id) => page.locator(`.chat-sess[data-session-id="${id}"] .chat-sess-main`);

async function start(page, { holdHistory = false, messages: historyMessages, expectedText = '历史回复', routing = null } = {}) {
    const state = { errors: [], releaseHistory: null, historyStarted: false };
    page.on('pageerror', (error) => state.errors.push(error.message));
    await page.addInitScript(() => {
        localStorage.setItem('deskApiBase', location.origin);
        window.glaDOS = {
            platform: 'darwin', getPrefs: async () => ({ prefs: { theme: 'dark', onboardingDone: true, notifications: {} } }),
            getAuthStatus: async () => ({ authenticated: true, authEnabled: false }), getBackendStatus: async () => ({ state: 'running' }),
            onPrefsChanged() {}, onBackendStateChange() {}, onWindowFocus() {}, onDeepLink() {}, rendererReady() {},
            openExternal: (url) => { window.openedExternal = url; },
            apiAbort() {},
            // Exercise the same incremental callback protocol used by Electron's preload.
            apiRequest: async (spec, onChunk, onEnd) => {
                if (spec.path === '/api/chat/stream' || spec.path === '/api/chat/continue') {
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
        let data = {
            '/api/sessions': ['main', 'other'].map((id) => ({ key: 'web:' + id, firstMessage: id })),
            '/api/sessions/web:main': historyMessages || [{ role: 'user', content: '历史问题', messageId: 'old-u' }, { role: 'assistant', content: '历史回复', messageId: 'old-a' }],
            '/api/sessions/web:other': [{ role: 'user', content: '另一段对话', messageId: 'other-u' }],
            '/api/models': [{ name: 'demo', authorized: true }, { name: 'manual', authorized: true }], '/api/config/model': { model: 'demo', desktopModelRouting: routing }, '/api/config/agent': {},
            '/api/security/approvals': [], '/api/subagents': [], '/api/agents': { agents: [] },
        }[uri] || {};
        if (uri === '/api/sessions/web:main' && holdHistory) {
            state.historyStarted = true;
            await new Promise((resolve) => { state.releaseHistory = resolve; });
        }
        return route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify(data) });
    });
    await page.goto('/#/chat?session=web%3Amain');
    await expect(row(page, 'web:main')).toBeVisible();
    if (!holdHistory) await expect(messages(page)).toContainText(expectedText);
    else await expect.poll(() => state.historyStarted).toBe(true);
    return state;
}
async function send(page) {
    await page.getByRole('textbox', { name: '消息输入框' }).fill('继续回答');
    await page.getByRole('button', { name: '发送', exact: true }).click();
    await expect.poll(() => page.evaluate(() => !!window.testStream)).toBe(true);
}
async function emit(page, content) { await page.evaluate((content) => testStream.emit({ type: 'CONTENT', content }), content); }
async function nav(page, id) { await page.locator(`.nav-item[data-page="${id}"]`).click(); }

test('user messages expose a copy button for history and newly sent text', async ({ page }) => {
    await start(page);
    await page.evaluate(() => { window.copiedMessages = []; Desk.clipboard.writeText = async (text) => { window.copiedMessages.push(text); }; });
    const users = messages(page).locator('.chat-msg.user');
    await users.first().getByRole('button', { name: '复制消息' }).click();
    await send(page);
    await users.last().getByRole('button', { name: '复制消息' }).click();
    expect(await page.evaluate(() => window.copiedMessages)).toEqual(['历史问题', '继续回答']);
    await expect(users.first().getByRole('button', { name: '消息操作' })).toBeVisible();
});

test('history user image opens a keyboard accessible preview', async ({ page }) => {
    const image = 'data:image/png;base64,aW1hZ2U=';
    await start(page, { messages: [
        { role: 'user', content: '历史图片', images: [image], messageId: 'image-u' },
        { role: 'assistant', content: '历史回复', messageId: 'image-a' },
    ] });
    const button = page.getByRole('button', { name: '放大查看图片：图片' });
    await button.focus();
    await page.keyboard.press('Enter');
    const dialog = page.getByRole('dialog', { name: '图片' });
    await expect(dialog.locator('.chat-preview-img')).toHaveAttribute('src', image);
    await expect(dialog.getByRole('button', { name: '重置为 100%' })).toBeDisabled();
    await dialog.getByRole('button', { name: '放大' }).click();
    await expect(dialog.locator('.chat-preview-img')).toHaveCSS('transform', /matrix\(1\.25/);
    await expect(dialog.getByRole('button', { name: '重置为 100%' })).toBeEnabled();
    await dialog.locator('.chat-preview-stage').focus();
    await page.keyboard.press('0');
    await expect(dialog.locator('.chat-preview-img')).toHaveCSS('transform', /matrix\(1/);
    await dialog.getByRole('button', { name: '关闭' }).click();
    await expect(page.getByRole('dialog', { name: '图片' })).toHaveCount(0);
});

test('reloaded image history keeps the user prompt, role order and reference image', async ({ page }) => {
    const reference = 'data:image/png;base64,aW1hZ2U=';
    const history = [
        {
            role: 'user', content: '请基于参考图生成一张新图', mode: 'image',
            referenceImages: [reference], messageId: 'image-user', createdAt: 1757000000001,
        },
        {
            role: 'assistant', content: '', mode: 'image', imagePrompt: '请基于参考图生成一张新图',
            imageStatus: 'succeeded', images: ['uploads/generated-images/result.png'],
            messageId: 'image-assistant', createdAt: 1757000000002,
        },
    ];
    await start(page, { messages: history, expectedText: '请基于参考图生成一张新图' });
    const visible = messages(page);
    await expect(visible.locator('.chat-msg')).toHaveCount(2);
    await expect(visible.locator('.chat-msg').nth(0)).toHaveAttribute('data-role', 'user');
    await expect(visible.locator('.chat-msg').nth(1)).toHaveAttribute('data-role', 'assistant');
    await expect(visible.locator('.chat-msg.user .chat-user-text')).toHaveText('请基于参考图生成一张新图');
    await expect(visible.locator('.chat-msg.user .chat-att-img')).toHaveAttribute('src', reference);

    // 页面重新加载等价于桌面壳/后端重启后的历史回放。
    await page.reload();
    await expect(messages(page).locator('.chat-msg')).toHaveCount(2);
    await expect(messages(page).locator('.chat-msg.user .chat-user-text')).toHaveText('请基于参考图生成一张新图');
    await expect(messages(page).locator('.chat-msg.assistant .chat-user-text')).toHaveCount(0);
    await expect(messages(page).locator('.chat-msg.user .chat-att-img')).toHaveAttribute('src', reference);
});

test('chat previews media links, inline images and historical audio attachments', async ({ page }) => {
    const image = 'data:image/png;base64,aW1hZ2U=';
    await start(page, { messages: [
        { role: 'user', content: '录音附件', images: ['uploads/voice.mp3'], messageId: 'u-media' },
        { role: 'assistant', content: `历史回复\n\n![图](${image})\n\n[本地视频](file:///tmp/demo.mp4)\n\n[音频](uploads/voice.mp3)\n\n[网络视频](https://example.test/demo.mp4?key=1)`, messageId: 'a-media' },
    ] });
    await page.getByRole('button', { name: '预览音频：voice.mp3' }).click();
    await expect(page.getByRole('dialog', { name: 'voice.mp3' }).locator('audio[controls]')).toHaveCount(1);
    await page.getByRole('dialog').getByRole('button', { name: '关闭' }).click();
    await page.getByRole('button', { name: '预览图片：图' }).focus();
    await page.keyboard.press('Enter');
    await expect(page.getByRole('dialog', { name: '图' }).locator('img')).toHaveAttribute('src', image);
    await page.getByRole('dialog').getByRole('button', { name: '关闭' }).click();
    await page.getByRole('link', { name: '本地视频' }).click();
    await expect(page.getByRole('dialog', { name: '本地视频' }).locator('video[controls]')).toHaveCount(1);
    expect(await page.evaluate(() => window.openedExternal)).toBeUndefined();
    await page.getByRole('dialog').getByRole('button', { name: '关闭' }).click();
    await page.getByRole('link', { name: '音频', exact: true }).click();
    await expect(page.getByRole('dialog', { name: '音频' }).locator('audio[controls]')).toHaveCount(1);
    await page.getByRole('dialog').getByRole('button', { name: '关闭' }).click();
    await page.getByRole('link', { name: '网络视频' }).click();
    await expect(page.getByRole('dialog', { name: '网络视频' }).locator('video')).toHaveAttribute('src', 'https://example.test/demo.mp4?key=1');
});

test('pending image video and audio attachments open previews without removing files', async ({ page }) => {
    await start(page);
    await page.locator('.chat-composer input[type="file"][multiple]').setInputFiles([
        { name: 'image.png', mimeType: 'image/png', buffer: Buffer.from('image') },
        { name: 'clip.mp4', mimeType: 'video/mp4', buffer: Buffer.from('video') },
        { name: 'voice.mp3', mimeType: 'audio/mpeg', buffer: Buffer.from('audio') },
    ]);
    for (const [name, selector] of [['image.png', 'img'], ['clip.mp4', 'video'], ['voice.mp3', 'audio']]) {
        await page.getByRole('button', { name: '预览 ' + name }).click();
        await expect(page.getByRole('dialog', { name }).locator(selector)).toHaveCount(1);
        await page.getByRole('dialog', { name }).getByRole('button', { name: '关闭' }).click();
    }
    await expect(page.locator('.chat-chip')).toHaveCount(3);
});

test('audio preview loads real audio and exposes playback controls', async ({ page }) => {
    await start(page);
    await page.locator('.chat-composer input[type="file"][multiple]').setInputFiles('src/test/resources/media/sample.wav');
    await page.getByRole('button', { name: '预览 sample.wav' }).click();
    const audio = page.getByRole('dialog', { name: 'sample.wav' }).locator('audio[controls]');
    await expect.poll(() => audio.evaluate((el) => el.readyState)).toBeGreaterThanOrEqual(1);
    await audio.evaluate((el) => el.play());
    await expect.poll(() => audio.evaluate((el) => el.currentTime)).toBeGreaterThan(0);
    await page.getByRole('dialog').getByRole('button', { name: '关闭' }).click();
    await expect(page.getByRole('dialog')).toHaveCount(0);
});

test('incremental text continues after leaving the page and switching conversations before completion', async ({ page }) => {
    const state = await start(page);
    await send(page);
    await expect(page.locator('.chat-task-status')).toBeVisible();
    await expect(page.locator('.chat-task-status')).toHaveText('正在生成回复…');
    await expect(page.locator('.chat-composer .chat-task-status').locator('..').locator('.chat-input-box')).toBeVisible();
    await emit(page, '第一段');
    await expect(messages(page)).toContainText('第一段');
    await nav(page, 'settings');
    await emit(page, '，后台继续');
    await nav(page, 'chat');
    await expect(messages(page)).toContainText('第一段，后台继续');
    await emit(page, '，回来继续');
    await expect(messages(page)).toContainText('第一段，后台继续，回来继续');
    await row(page, 'web:other').click();
    await emit(page, '，其他会话期间继续');
    await row(page, 'web:main').click();
    await emit(page, '，切回仍继续');
    await expect(messages(page)).toContainText('第一段，后台继续，回来继续，其他会话期间继续，切回仍继续');
    await page.evaluate(() => testStream.finish());
    await expect(page.locator('.chat-task-status')).toBeHidden();
    await expect(page.getByRole('button', { name: '发送', exact: true })).toBeVisible();
    expect(state.errors).toEqual([]);
});

test('assistant footer displays current model context usage', async ({ page }) => {
    await start(page);
    await send(page);
    await emit(page, '带上下文统计的回复');
    await page.evaluate(() => {
        testStream.emit({ type: 'MODEL_INFO', modelDisplayName: 'demo' });
        testStream.emit({
            type: 'TOKEN_USAGE',
            promptTokens: 100000,
            requestPromptTokens: 100000,
            completionTokens: 120,
            totalTokens: 100120,
            cachedTokens: 98270,
            modelContextWindow: 300000,
        });
    });
    await page.evaluate(() => testStream.finish());
    const footer = page.locator('.chat-msg.assistant .chat-msg-foot').last();
    await expect(footer.locator('.chat-meta-model')).toHaveText('demo');
    await expect(footer).toContainText('上下文 100K/300K · 33.33%');
    await expect(footer).toContainText('缓存命中率: 98.27%');
    const styles = await footer.evaluate((element) => {
        const properties = ['color', 'fontFamily', 'fontSize', 'fontWeight', 'lineHeight'];
        return ['.faint.micro', '.chat-context-usage', '.chat-cache-usage'].map((selector) => {
            const style = getComputedStyle(element.querySelector(selector));
            return properties.map((property) => style[property]);
        });
    });
    expect(styles[1]).toEqual(styles[0]);
    expect(styles[2]).toEqual(styles[0]);
});

test('streaming model and usage update before completion and fallback events remain visible', async ({ page }) => {
    await start(page);
    await send(page);
    const reply = messages(page).locator('.chat-msg.assistant').last();
    const live = reply.locator('.chat-live-meta');
    await expect(live).toContainText('模型：等待确认');
    await page.evaluate(() => testStream.emit({ type: 'MODEL_INFO', modelDisplayName: '首选模型' }));
    await expect(live).toContainText('模型：首选模型');
    await page.evaluate(() => testStream.emit({ type: 'TOKEN_USAGE', promptTokens: 1000, totalTokens: 1100, cachedTokens: 500, modelContextWindow: 10000 }));
    await expect(live).toContainText('1,100 tokens');
    await expect(live).toContainText('上下文 1K/10K · 10.00%');
    await expect(live).toContainText('缓存命中率: 50.00%');
    await page.evaluate(() => testStream.emit({ type: 'MODEL_ROUTE', fromModel: '首选模型', toModel: '备选模型', reason: 'LLM_HTTP_503', recoveryMode: 'RETRY_TOOL_CONTEXT' }));
    await expect(reply.locator('.chat-route-note')).toContainText('已切换到备选模型：备选模型');
    await expect(reply.locator('.chat-route-note')).toContainText('模型「首选模型」不可用');
    await expect(reply.locator('.chat-route-note')).toContainText('工具结果未知');
    await expect(live).toContainText('模型：备选模型');
    await expect(live).toContainText('上下文：等待用量');
    await expect(live).not.toContainText('缓存命中率');
    await page.evaluate(() => {
        testStream.emit({ type: 'MODEL_INFO', modelDisplayName: '备选模型显示名' });
        testStream.emit({ type: 'CONTENT', content: '接续回答' });
        testStream.finish();
    });
    await expect(reply.locator('.chat-live-meta')).toHaveCount(0);
    await expect(reply.locator('.chat-msg-foot')).toContainText('备选模型显示名');
    await expect(reply.locator('.chat-route-note')).toBeVisible();
});

test('reply shows selected model identity and upstream ID during streaming and in history', async ({ page }) => {
    const modelInfo = { modelDisplayName: 'manual', effectiveModelId: 'upstream-id' };
    await start(page, { messages: [
        { role: 'user', content: '问题' },
        { role: 'assistant', content: '历史回复', modelInfo },
    ] });
    await expect(messages(page).locator('.chat-msg.assistant .chat-meta-model').first()).toHaveText('manual（实际 ID：upstream-id）');
    await page.locator('[data-tool="model"]').click();
    await page.getByRole('menuitemradio', { name: /manual/ }).click();
    await send(page);
    await page.evaluate(info => testStream.emit({ type: 'MODEL_INFO', ...info }), modelInfo);
    const reply = messages(page).locator('.chat-msg.assistant').last();
    await expect(reply.locator('.chat-live-meta')).toContainText('模型：manual（实际 ID：upstream-id）');
    await page.evaluate(() => { testStream.emit({ type: 'CONTENT', content: '回复' }); testStream.finish(); });
    await expect(reply.locator('.chat-meta-model')).toHaveText('manual（实际 ID：upstream-id）');
});

test('selected conversation model and routing accompany normal and continuation requests', async ({ page }) => {
    // 候选数由备选列表决定，不再有 maxAttempts（旧字段会被服务端忽略）。
    const routing = { enabled: true, fallbackModels: ['demo'], perModelTimeoutSeconds: 30, totalTimeoutSeconds: 180 };
    await start(page, { routing });
    await page.locator('[data-tool="model"]').click();
    await page.getByRole('menuitemradio', { name: /manual/ }).click();
    await send(page);
    await expect.poll(() => page.evaluate(() => window.testRequests?.[0]?.body)).toMatchObject({ modelSelection: { model: 'manual' }, desktopRouting: routing });
    await page.evaluate(() => {
        testStream.emit({ type: 'CONTENT', content: '部分回复' });
        testStream.emit({ type: 'STREAM_INTERRUPTED', continuable: true, messageId: 'partial-1', contentHash: 'hash' });
        testStream.finish();
    });
    await page.getByRole('button', { name: '继续生成' }).click();
    await expect.poll(() => page.evaluate(() => window.testRequests?.[1]?.body)).toMatchObject({ modelSelection: { model: 'manual' }, desktopRouting: routing, partialMessageId: 'partial-1' });
    await page.evaluate(() => testStream.finish());
});

test('new conversation resets a per-turn model selection to the chat default', async ({ page }) => {
    await start(page);
    await page.locator('[data-tool="model"]').click();
    await page.getByRole('menuitemradio', { name: 'manual' }).click();
    await expect(page.locator('[data-tool="model"]')).toContainText('manual');
    await page.getByRole('button', { name: '新对话', exact: true }).click();
    await expect(page.locator('[data-tool="model"]')).toContainText('demo');
    await expect(page.locator('[data-tool="model"]')).not.toContainText('manual');
});

test('history generated image footer displays model and cost', async ({ page }) => {
    await start(page, { expectedText: 'Seedream 5.0', messages: [
        { role: 'user', content: '生成图片', messageId: 'media-u' },
        {
            role: 'assistant', content: '', mode: 'image', messageId: 'media-a',
            images: ['data:image/png;base64,aW1hZ2U='], imageMetas: [{ model: 'Seedream 5.0', cost: 0.2 }],
            imageStatus: 'succeeded',
        },
    ] });
    const footer = page.locator('.chat-msg.assistant .chat-msg-foot').last();
    await expect(footer.locator('.chat-meta-model')).toHaveText('Seedream 5.0');
    await expect(footer.locator('.chat-meta-cost')).toHaveText('¥0.20');
});

test('streamed video footer displays model and cost', async ({ page }) => {
    await start(page);
    await send(page);
    await page.evaluate(() => testStream.emit({
        type: 'VIDEO', videoReference: 'uploads/generated-videos/result.mp4', model: 'Veo 3.1', cost: 1.8,
    }));
    await page.evaluate(() => testStream.finish());
    const footer = page.locator('.chat-msg.assistant .chat-msg-foot').last();
    await expect(footer.locator('.chat-meta-model')).toHaveText('Veo 3.1');
    await expect(footer.locator('.chat-meta-cost')).toHaveText('¥1.80');
});

test('history assistant message restores model context usage', async ({ page }) => {
    await start(page, {
        messages: [
            { role: 'user', content: '历史问题', messageId: 'old-u' },
            {
                role: 'assistant', content: '历史回复', messageId: 'old-a',
                modelInfo: { modelDisplayName: 'demo' },
                tokenUsage: { promptTokens: 263268, requestPromptTokens: 263268, cachedTokens: 0, totalTokens: 263400, modelContextWindow: 1000000 },
            },
        ],
    });
    const footer = page.locator('.chat-msg.assistant .chat-msg-foot').last();
    await expect(footer).toContainText('上下文 263.3K/1M · 26.33%');
    await expect(footer).toContainText('缓存命中率: 0.00%');
});

test('every history assistant footer keeps its usage and exposes full details on hover', async ({ page }) => {
    await start(page, {
        messages: [
            { role: 'user', content: '历史问题', messageId: 'old-u' },
            {
                role: 'assistant', content: '较早的历史回复', messageId: 'old-a',
                createdAt: '2026-11-15T09:02:00+08:00',
                modelInfo: { modelDisplayName: 'demo' },
                tokenUsage: {
                    promptTokens: 51200, requestPromptTokens: 51200, completionTokens: 640, totalTokens: 51840,
                    cachedTokens: 12800, modelContextWindow: 1000000,
                    contextSource: 'provider_actual', contextWindowSource: 'configured',
                },
            },
            { role: 'user', content: '继续追问', messageId: 'old-u2' },
            { role: 'assistant', content: '历史回复', messageId: 'old-a2',
                createdAt: '2026-11-15T12:15:30+08:00',
                modelInfo: { modelDisplayName: 'demo' },
                tokenUsage: {
                    promptTokens: 263268, requestPromptTokens: 263268, completionTokens: 1340, totalTokens: 264608,
                    cachedTokens: 164000, modelContextWindow: 1000000,
                    contextSource: 'provider_actual', contextWindowSource: 'configured',
                },
            },
        ],
    });
    // 重启/刷新后不是只有最后一条才有用量：两条气泡各自的页脚都要保留。
    await expect(page.locator('.chat-msg.assistant')).toHaveCount(2);
    await expect(page.locator('.chat-msg.assistant .chat-context-usage').first()).toHaveText('上下文 51.2K/1M · 5.12%');
    await expect(page.locator('.chat-msg.assistant .chat-cache-usage').first()).toHaveText('缓存命中率: 25.00%');
    // 明细卡只在「上下文」按钮上悬停才展示：悬停其它项（模型）满 2 秒也不弹。
    await page.locator('.chat-msg.assistant .chat-meta-model').last().hover();
    await page.waitForTimeout(2300);
    await expect(page.locator('.chat-meta-tip')).toHaveCount(0);

    const meta = page.locator('.chat-msg.assistant .chat-context-usage').last();
    await meta.hover();
    const tip = page.locator('.chat-meta-tip');
    await expect(tip).toBeVisible();
    await expect(tip).toContainText('上下文与用量');
    await expect(tip).toContainText('供应商实测');
    await expect(tip).toContainText('输入 263.3K · 输出 1.3K');
    await expect(tip).toContainText('263.3K / 1M · 26.33%');
    await expect(tip).toContainText('模型定义配置');
    await expect(tip).toContainText('缓存命中');
    await expect(tip).toContainText('已缓存 164K');
    await page.mouse.move(4, 4);
    await expect(tip).toHaveCount(0);
});

test('assistant footer wraps long metadata instead of truncating it', async ({ page }) => {
    await page.setViewportSize({ width: 620, height: 760 });
    await start(page, {
        messages: [
            { role: 'user', content: '历史问题', messageId: 'old-u' },
            {
                role: 'assistant', content: '历史回复', messageId: 'old-a',
                modelInfo: { modelDisplayName: 'DeepSeek-V4.1-Flash' },
                tokenUsage: { promptTokens: 263268, requestPromptTokens: 263268, completionTokens: 1200, totalTokens: 264468, cachedTokens: 164000, modelContextWindow: 256000 },
            },
        ],
    });
    const shape = await page.locator('.chat-msg.assistant .chat-msg-meta').last().evaluate((el) => {
        const style = getComputedStyle(el);
        const item = el.querySelector('.chat-meta-item');
        return {
            whiteSpace: style.whiteSpace,
            overflow: style.overflow,
            height: el.getBoundingClientRect().height,
            lineHeight: parseFloat(getComputedStyle(item).lineHeight),
            items: el.querySelectorAll('.chat-meta-item').length,
        };
    });
    expect(shape.whiteSpace).toBe('normal');
    expect(shape.overflow).not.toBe('hidden');
    expect(shape.items).toBeGreaterThanOrEqual(5);
    expect(shape.height).toBeGreaterThan(shape.lineHeight * 1.5);
});

test('cache rate is hidden when the latest request omits or reports invalid cache data', async ({ page }) => {
    await start(page);
    await send(page);
    await emit(page, '缓存用量');
    await page.evaluate(() => {
        testStream.emit({ type: 'TOKEN_USAGE', promptTokens: 100, cachedTokens: 98, totalTokens: 110 });
        testStream.emit({ type: 'TOKEN_USAGE', promptTokens: 100, cachedTokens: 101, totalTokens: 110 });
        testStream.finish();
    });
    await expect(page.locator('.chat-msg.assistant .chat-msg-foot').last()).not.toContainText('缓存命中率');
});

test('missing cache data in the last request does not reuse an earlier rate', async ({ page }) => {
    await start(page);
    await send(page);
    await emit(page, '缓存用量');
    await page.evaluate(() => {
        testStream.emit({ type: 'TOKEN_USAGE', promptTokens: 100, cachedTokens: 98, totalTokens: 110 });
        testStream.emit({ type: 'TOKEN_USAGE', promptTokens: 200, totalTokens: 210 });
        testStream.finish();
    });
    await expect(page.locator('.chat-msg.assistant .chat-msg-foot').last()).not.toContainText('缓存命中率');
});

test('history requested before the current turn cannot overwrite the completed streaming response on return', async ({ page }) => {
    const state = await start(page, { holdHistory: true });
    await send(page);
    await emit(page, '这次生成的完整回复');
    await expect(messages(page)).toContainText('这次生成的完整回复');
    await nav(page, 'settings');
    await page.evaluate(() => testStream.finish());
    const historyResponse = page.waitForResponse((result) => decodeURIComponent(new URL(result.url()).pathname) === '/api/sessions/web:main');
    state.releaseHistory();
    await (await historyResponse).finished();
    await nav(page, 'chat');
    await expect(messages(page)).toContainText('这次生成的完整回复');
    await expect(messages(page).locator('.chat-msg.user')).toContainText(['继续回答']);
    expect(state.errors).toEqual([]);
});

test('local Markdown file links are routed through the glados private protocol', async ({ page }) => {
    await start(page);
    const href = await page.evaluate(() => {
        const host = document.createElement('div');
        document.body.appendChild(host);
        Desk.md.mount(host, '[查看项目概览 HTML](file:///tmp/project%20overview.html)');
        host.querySelector('a').click();
        return window.openedExternal;
    });
    expect(href).toBe('glados://file/file%3A%2F%2F%2Ftmp%2Fproject%2520overview.html');
});

test('route recovery does not show an interruption card while the turn is running', async ({ page }) => {
    await start(page);
    await send(page);
    await page.evaluate(() => testStream.emit({ type: 'STREAM_INTERRUPTED', continuable: false, toolAmbiguous: true }));
    await expect(messages(page).locator('.chat-int')).toHaveCount(0);
    await page.evaluate(() => {
        testStream.emit({ type: 'MODEL_ROUTE', fromModel: '原模型', toModel: '备选模型' });
        testStream.emit({ type: 'CONTENT', content: '[文件](file:///tmp/report.txt)' });
    });
    const link = messages(page).locator('.chat-text a').last();
    await expect(link).toBeVisible();
    await expect(link).toHaveCSS('text-decoration-line', 'underline');
    await expect(messages(page).locator('.chat-int')).toHaveCount(0);
    await page.evaluate(() => testStream.finish());
    await expect(messages(page).locator('.chat-int')).toHaveCount(0);
});

test('live command events show observed deleted files even on failure', async ({ page }) => {
    await start(page);
    await send(page);
    await page.evaluate(() => {
        testStream.emit({ type: 'TOOL_START', tool: 'exec', activityId: 'delete-1', args: { command: 'remove file' } });
        testStream.emit({ type: 'TOOL_END', tool: 'exec', activityId: 'delete-1', success: false, result: 'failed', workspaceDeletions: { deletedPaths: ['gone.txt'], incomplete: false } });
    });
    const panel = page.getByRole('complementary', { name: 'Agent 活动面板', includeHidden: true });
    await expect(panel.locator('[data-file-path="gone.txt"]')).toContainText('检测到删除');
    await expect(panel.locator('[data-tool-name="exec"]')).toContainText('检测到删除 1 项');
    await page.evaluate(() => testStream.finish());
});

test('tool summary chip opens the activity panel and focuses the latest call', async ({ page }) => {
    await start(page);
    await send(page);
    await page.evaluate(() => {
        testStream.emit({ type: 'TOOL_START', tool: 'exec', activityId: 'chip-1', args: { command: 'pwd' } });
        testStream.emit({ type: 'TOOL_END', tool: 'exec', activityId: 'chip-1', success: true, result: 'ok' });
    });
    const chip = messages(page).locator('.chat-exec-chip').last();
    await expect(chip).toHaveAttribute('aria-label', '打开右侧工具详情并定位到最新调用');
    const panel = page.getByRole('complementary', { name: 'Agent 活动面板', includeHidden: true });
    await page.locator('.chat-act-toggle').click();
    await expect(panel).toBeHidden();
    await chip.click();
    await expect(panel).toBeVisible();
    await expect.poll(() => page.evaluate(() => document.activeElement?.dataset?.toolName || '')).toBe('exec');
    await page.evaluate(() => testStream.finish());
});

test('client log timestamps are displayed in local yyyy-MM-dd HH:mm:ss format', async ({ page }) => {
    await start(page);
    const result = await page.evaluate(() => ({
        shell: Desk.settingsAbout.formatLogText('2026-10-30T01:28:41.929Z [INFO] ready', 'shell'),
        backend: Desk.settingsAbout.formatLogText('2026-10-30T01:28:41.929Z [INFO] ready', 'backend'),
    }));
    expect(result.shell).toMatch(/^\d{4}-\d{2}-\d{2} \d{2}:\d{2}:\d{2} \[INFO\] ready$/);
    expect(result.shell).not.toContain('T01:28:41.929Z');
    expect(result.backend).toContain('T01:28:41.929Z');
});
