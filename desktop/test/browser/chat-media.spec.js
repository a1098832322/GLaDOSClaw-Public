const { test, expect } = require('@playwright/test');

test('video attachments follow the selected model and are sent as video input', async ({ page }) => {
    const calls = [];
    await page.addInitScript(() => {
        localStorage.setItem('deskApiBase', location.origin);
        window.glaDOS = {
            platform: 'darwin', getPrefs: async () => ({ prefs: { theme: 'dark', onboardingDone: true, notifications: {} } }),
            getAuthStatus: async () => ({ authenticated: true, authEnabled: false }), getBackendStatus: async () => ({ state: 'running' }),
            onPrefsChanged() {}, onBackendStateChange() {}, onWindowFocus() {}, onDeepLink() {}, rendererReady() {},
        };
    });
    await page.route('**/api/**', (route) => {
        const req = route.request(), uri = decodeURIComponent(new URL(req.url()).pathname);
        if (uri === '/api/video/tasks' && req.method() === 'POST') calls.push(req.postDataJSON());
        const data = {
            '/api/sessions': [{ key: 'web:main', firstMessage: '历史' }],
            '/api/sessions/web:main': [{ role: 'user', content: '旧素材', videos: ['uploads/generated-videos/source.mp4'] }],
            '/api/models': [{ name: 'text', type: 'text' },
                { name: 'unsupported', type: 'video', videoProtocol: 'dashscope_video', videoInputMode: 'none' },
                { name: 'supported', type: 'video', videoProtocol: 'dashscope_video', videoInputMode: 'reference', videoCapabilities: ['r2v'] }],
            '/api/config/model': { model: 'text' }, '/api/config/agent': {}, '/api/agents': { agents: [] },
            '/api/video/tasks': req.method() === 'POST' ? { taskId: 'vid-1', status: 'SUCCEEDED', video: { reference: 'uploads/new.mp4' } } : { tasks: [] },
        }[uri] || {};
        if (uri.startsWith('/api/files/')) return route.fulfill({ status: 200, contentType: 'video/mp4', body: 'video' });
        return route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify(data) });
    });
    await page.goto('/#/chat?session=web%3Amain');
    await expect(page.locator('.chat-msg.user video.chat-att-video')).toHaveCount(1);
    await page.getByRole('button', { name: '视频', exact: true }).click();
    const file = { name: 'source.mp4', mimeType: 'video/mp4', buffer: Buffer.from([0, 0, 0, 24, 102, 116, 121, 112, 105, 115, 111, 109]) };
    const input = page.locator('.chat-composer input[type="file"][multiple]');
    await input.setInputFiles(file);
    await expect(page.getByText('所选视频模型不支持视频附件')).toBeVisible();
    await expect(page.locator('.chat-chip-name')).toHaveCount(0);
    await page.locator('.chat-composer').getByRole('button', { name: /unsupported/ }).click();
    await page.getByText('supported', { exact: true }).click();
    await input.setInputFiles(file);
    await expect(page.locator('.chat-chip-name')).toHaveText('source.mp4');
    await page.locator('.chat-composer').getByRole('button', { name: /supported/ }).click();
    await page.getByText('unsupported', { exact: true }).click();
    await page.getByRole('textbox', { name: '消息输入框' }).fill('修改视频');
    await page.getByRole('button', { name: '发送', exact: true }).click();
    await expect(page.locator('.chat-chip-name')).toHaveText('source.mp4');
    expect(calls).toHaveLength(0);
    await page.locator('.chat-composer').getByRole('button', { name: /unsupported/ }).click();
    await page.getByText('supported', { exact: true }).click();
    await page.getByRole('button', { name: '发送', exact: true }).click();
    await expect.poll(() => calls.length).toBe(1);
    expect(calls[0]).toMatchObject({ model: 'supported', prompt: '修改视频', referenceVideoData: 'data:video/mp4;base64,AAAAGGZ0eXBpc29t' });
    await expect(page.locator('.chat-msg.user video.chat-att-video')).toHaveCount(2);
});

test('media options stay on the toolbar and remain reachable with overflow arrows', async ({ page }) => {
    await page.addInitScript(() => {
        localStorage.setItem('deskApiBase', location.origin);
        window.glaDOS = {
            platform: 'darwin', getPrefs: async () => ({ prefs: { theme: 'dark', onboardingDone: true, notifications: {} } }),
            getAuthStatus: async () => ({ authenticated: true, authEnabled: false }), getBackendStatus: async () => ({ state: 'running' }),
            onPrefsChanged() {}, onBackendStateChange() {}, onWindowFocus() {}, onDeepLink() {}, rendererReady() {},
        };
    });
    await page.route('**/api/**', (route) => {
        const uri = decodeURIComponent(new URL(route.request().url()).pathname);
        const data = {
            '/api/sessions': [{ key: 'web:main', firstMessage: '对话' }], '/api/sessions/web:main': [],
            '/api/models': [{ name: 'text', type: 'text' }, { name: 'picture', type: 'image', imageProtocol: 'dashscope', imageCapabilities: ['t2i', 'i2i'] }, { name: 'movie', type: 'video', videoProtocol: 'dashscope_video' }],
            '/api/config/model': { model: 'text' }, '/api/config/agent': {}, '/api/security/approvals': [], '/api/subagents': [], '/api/agents': { agents: [] },
        }[uri] || {};
        return route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify(data) });
    });
    await page.goto('/#/chat?session=web%3Amain');
    await page.locator('.chat-composer input[type="file"][multiple]').setInputFiles('src/test/resources/media/sample.mp4');
    await expect(page.locator('.chat-chip-name')).toHaveText('sample.mp4');
    await page.getByRole('button', { name: '移除 sample.mp4' }).click();
    await page.locator('.chat-composer').evaluate((el) => { el.style.width = '430px'; });
    const toolbar = page.locator('.chat-toolbar');
    const strip = page.locator('.chat-tools-strip');
    const next = page.getByRole('button', { name: '显示后面的选项' });
    const prev = page.getByRole('button', { name: '显示前面的选项' });
    await page.getByRole('button', { name: '生图', exact: true }).click();
    await expect(next).toBeVisible();
    const layout = await page.evaluate(() => {
        const toolbar = document.querySelector('.chat-toolbar').getBoundingClientRect();
        const params = document.querySelector('[aria-label="生图参数"]').getBoundingClientRect();
        return { toolbarTop: toolbar.top, toolbarBottom: toolbar.bottom, paramsTop: params.top, paramsBottom: params.bottom };
    });
    expect(layout.paramsTop).toBeGreaterThanOrEqual(layout.toolbarTop);
    expect(layout.paramsBottom).toBeLessThanOrEqual(layout.toolbarBottom);
    await next.click();
    await expect(prev).toBeVisible();
    await expect.poll(() => strip.evaluate((el) => el.scrollLeft)).toBeGreaterThan(0);
    await page.getByLabel('负面提示词').fill('模糊');
    await next.click();
    await expect(next).toBeHidden();
    for (let i = 0; i < 10 && await prev.isVisible(); i++) await prev.click();
    await expect.poll(() => strip.evaluate((el) => el.scrollLeft)).toBe(0);
    await page.getByRole('button', { name: '视频', exact: true }).click();
    const duration = page.getByLabel('视频时长');
    await duration.selectOption('5');
    await page.getByLabel('视频分辨率').selectOption('720P');
    await duration.focus();
    await expect(duration).toHaveCSS('outline-style', 'none');
    await expect(duration).toHaveCSS('border-color', 'rgb(251, 146, 60)');
    const video = await page.getByRole('group', { name: '视频参数' }).boundingBox();
    const bounds = await toolbar.boundingBox();
    expect(video.y).toBeGreaterThanOrEqual(bounds.y);
    expect(video.y + video.height).toBeLessThanOrEqual(bounds.y + bounds.height);
});

test('desktop media models use task APIs, request explicit cost confirmation and restore video history', async ({ page }) => {
    const calls = [], errors = [];
    let confirmed = false, cancelled = false;
    page.on('pageerror', (error) => errors.push(error.message));
    await page.addInitScript(() => {
        localStorage.setItem('deskApiBase', location.origin);
        window.glaDOS = {
            platform: 'darwin', getPrefs: async () => ({ prefs: { theme: 'dark', onboardingDone: true, notifications: {} } }),
            getAuthStatus: async () => ({ authenticated: true, authEnabled: false }), getBackendStatus: async () => ({ state: 'running' }),
            onPrefsChanged() {}, onBackendStateChange() {}, onWindowFocus() {}, onDeepLink() {}, rendererReady() {}, apiAbort() {},
            apiRequest: async (spec, onChunk, onEnd) => {
                const response = await fetch(spec.path, { method: spec.method, headers: spec.headers, body: spec.body });
                onChunk(new Uint8Array(await response.arrayBuffer())); onEnd(null);
                return { id: spec.path, meta: { status: response.status, headers: { 'Content-Type': response.headers.get('Content-Type') } } };
            },
        };
    });
    await page.route('**/api/**', (route) => {
        const req = route.request(), uri = decodeURIComponent(new URL(req.url()).pathname);
        calls.push({ uri, method: req.method(), body: req.postData() ? req.postDataJSON() : null });
        if (uri === '/api/image/tasks/img-1/confirm') confirmed = true;
        if (uri === '/api/image/tasks/img-1/cancel') cancelled = true;
        if (uri === '/api/image/tasks' && req.method() === 'POST') cancelled = false;
        const data = {
            '/api/sessions': [{ key: 'web:main', firstMessage: '历史' }],
            '/api/sessions/web:main': [
                { role: 'assistant', mode: 'video', content: '', videos: ['uploads/generated-videos/old.mp4'], videoStatus: 'succeeded' },
                { role: 'assistant', content: '', audios: ['uploads/generated-audio/old.mp3'] },
                { role: 'assistant', mode: 'image', content: '旧提示词', imagePrompt: '旧提示词', imageStatus: 'failed' },
            ],
            '/api/models': [{ name: 'text', type: 'text' }, { name: 'picture', type: 'image', imageProtocol: 'dashscope', imageCapabilities: ['t2i'] }, { name: 'movie', type: 'video', videoProtocol: 'dashscope_video' },
                { name: 'multi', type: 'multimodal', imageProtocol: 'openai_images', imageCapabilities: ['t2i', 'i2i'] }],
            '/api/config/model': { model: 'text' }, '/api/config/agent': {}, '/api/security/approvals': [], '/api/subagents': [], '/api/agents': { agents: [] },
            '/api/image/tasks': req.method() === 'POST' ? { taskId: 'img-1', phase: 'AWAITING_AUTHORIZATION', status: 'RUNNING', planHash: 'hash' } : { tasks: [] },
            '/api/video/tasks': req.method() === 'POST' ? { taskId: 'vid-1', status: 'SUCCEEDED', video: { reference: 'uploads/new.mp4' } } : { tasks: [] },
            '/api/image/tasks/img-1': cancelled ? { taskId: 'img-1', status: 'CANCELLED' } : confirmed ? { taskId: 'img-1', status: 'SUCCEEDED', images: [{ reference: 'uploads/new.png' }] } : {},
        }[uri] || {};
        if (uri.startsWith('/api/files/')) return route.fulfill({ status: 200, contentType: 'application/octet-stream', body: 'media' });
        return route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify(data) });
    });
    await page.goto('/#/chat?session=web%3Amain');
    await expect(page.locator('video[aria-label="生成的视频"]')).toHaveCount(1);
    await expect(page.locator('audio[aria-label="生成的音频"]')).toHaveCount(1);
    await expect(page.getByRole('button', { name: '下载生成的视频' })).toHaveCount(1);
    await expect(page.getByRole('button', { name: '下载生成的音频' })).toHaveCount(1);
    const oldVideoDownload = page.waitForEvent('download');
    await page.getByRole('button', { name: '下载生成的视频' }).click();
    expect((await oldVideoDownload).suggestedFilename()).toBe('old.mp4');
    const oldAudioDownload = page.waitForEvent('download');
    await page.getByRole('button', { name: '下载生成的音频' }).click();
    expect((await oldAudioDownload).suggestedFilename()).toBe('old.mp3');
    await page.locator('.chat-composer').getByRole('button', { name: /模型|text/ }).first().click();
    await expect(page.getByText('picture', { exact: true })).toHaveCount(0);
    await page.keyboard.press('Escape');
    await page.getByRole('button', { name: '生图', exact: true }).click();
    await expect(page.getByRole('button', { name: '生图', exact: true })).toHaveAttribute('aria-pressed', 'true');
    await page.locator('.chat-composer').getByRole('button', { name: /picture/ }).first().click();
    await expect(page.getByText('movie', { exact: true })).toHaveCount(0);
    await page.getByText('picture', { exact: true }).click();
    await page.getByLabel('图片画幅').selectOption('1280x720');
    await page.getByLabel('生成数量').selectOption('2');
    await page.getByLabel('负面提示词').fill('模糊');
    await page.getByRole('textbox', { name: '消息输入框' }).fill('画一张图');
    await page.getByRole('button', { name: '发送', exact: true }).click();
    await expect(page.getByText('费用未知，确认后可能产生费用。')).toBeVisible();
    expect(confirmed).toBe(false);
    await page.getByRole('button', { name: '停止生成' }).click();
    await expect(page.getByText('任务已取消')).toBeVisible();
    expect(calls.some((c) => c.uri === '/api/image/tasks/img-1/cancel')).toBe(true);
    await page.getByRole('button', { name: '重新生成' }).click();
    await expect(page.getByText('费用未知，确认后可能产生费用。')).toBeVisible();
    await page.getByRole('button', { name: '确认并生成' }).click();
    await expect(page.locator('img[alt="生成的图片"]')).toHaveCount(1);
    const imageDownload = page.waitForEvent('download');
    await page.getByRole('button', { name: '下载生成的图片' }).last().click();
    expect((await imageDownload).suggestedFilename()).toBe('new.png');
    expect(calls.find((c) => c.uri === '/api/image/tasks' && c.method === 'POST').body).toMatchObject({ model: 'picture', prompt: '画一张图', mode: 'image', size: '1280x720', count: 2, negativePrompt: '模糊' });
    expect(calls.find((c) => c.uri.endsWith('/confirm')).body).toEqual({ planHash: 'hash' });
    await page.getByRole('button', { name: '视频', exact: true }).click();
    await page.getByLabel('视频时长').selectOption('30');
    await page.getByLabel('视频分辨率').selectOption('720P');
    await page.locator('.chat-composer input[type="file"][multiple]').setInputFiles({ name: 'reference.png', mimeType: 'image/png', buffer: Buffer.from('reference') });
    await page.getByRole('textbox', { name: '消息输入框' }).fill('生成视频');
    await page.getByRole('button', { name: '发送', exact: true }).click();
    await expect(page.locator('video[aria-label="生成的视频"]')).toHaveCount(2);
    const newVideoDownload = page.waitForEvent('download');
    await page.getByRole('button', { name: '下载生成的视频' }).last().click();
    expect((await newVideoDownload).suggestedFilename()).toBe('new.mp4');
    await page.getByRole('button', { name: '放大查看图片：reference.png' }).click();
    await expect(page.getByRole('dialog', { name: 'reference.png' }).locator('.chat-preview-img')).toHaveAttribute('src', 'data:image/png;base64,cmVmZXJlbmNl');
    await page.keyboard.press('Escape');
    await expect(page.getByRole('dialog', { name: 'reference.png' })).toHaveCount(0);
    expect(calls.find((c) => c.uri === '/api/video/tasks' && c.method === 'POST').body).toMatchObject({ model: 'movie', prompt: '生成视频', duration: 30, resolution: '720P' });
    await page.getByRole('button', { name: '编辑后重试' }).click();
    await expect(page.getByRole('button', { name: '生图', exact: true })).toHaveAttribute('aria-pressed', 'true');
    await expect(page.getByRole('textbox', { name: '消息输入框' })).toHaveValue('旧提示词');
    await page.locator('.chat-composer').getByRole('button', { name: /picture/ }).first().click();
    await page.getByText('multi', { exact: true }).click();
    await expect(page.locator('.chat-composer').getByRole('button', { name: /multi/ })).toBeVisible();
    await expect(page.getByLabel('负面提示词')).toBeDisabled();
    await page.getByRole('button', { name: '智能修图' }).click();
    await page.getByRole('textbox', { name: '消息输入框' }).fill('修图');
    await page.getByRole('button', { name: '发送', exact: true }).click();
    await expect(page.getByRole('textbox', { name: '消息输入框' })).toHaveValue('修图');
    const image = { name: 'ref.png', mimeType: 'image/png', buffer: Buffer.from('reference') };
    await page.locator('.chat-composer input[type="file"][multiple]').setInputFiles(image);
    await expect(page.getByRole('button', { name: '选择遮罩图片' })).toBeEnabled();
    await page.locator('.chat-composer input[accept="image/png,image/jpeg,image/webp"]').setInputFiles({ name: 'mask.png', mimeType: 'image/png', buffer: Buffer.from('mask') });
    await expect(page.getByText('mask.png', { exact: true })).toBeVisible();
    await page.getByRole('button', { name: '发送', exact: true }).click();
    await expect.poll(() => calls.filter((c) => c.uri === '/api/image/tasks' && c.method === 'POST').length).toBe(3);
    expect(calls.filter((c) => c.uri === '/api/image/tasks' && c.method === 'POST').at(-1).body).toMatchObject({ model: 'multi', mode: 'edit', negativePrompt: '', mask: 'data:image/png;base64,bWFzaw==', referenceImages: ['data:image/png;base64,cmVmZXJlbmNl'] });
    await page.getByRole('button', { name: '确认并生成' }).click();
    await expect(page.getByRole('button', { name: '聊天', exact: true })).toBeEnabled();
    await page.getByRole('button', { name: '聊天', exact: true }).click();
    await page.getByRole('button', { name: '生图', exact: true }).click();
    await expect(page.locator('.chat-composer').getByRole('button', { name: /multi/ })).toBeVisible();
    await page.setViewportSize({ width: 900, height: 812 });
    const switchBounds = await page.getByRole('group', { name: '对话模式' }).boundingBox();
    const toolbarBounds = await page.locator('.chat-toolbar').boundingBox();
    expect(switchBounds.x).toBeGreaterThanOrEqual(toolbarBounds.x);
    expect(switchBounds.x + switchBounds.width).toBeLessThanOrEqual(toolbarBounds.x + toolbarBounds.width);
    await page.route('**/api/models', (route) => route.fulfill({ status: 200, contentType: 'application/json', body: '[]' }));
    await page.evaluate(() => Desk.bus.emit('config:changed', { scopes: ['model'] }));
    await page.getByRole('button', { name: '视频', exact: true }).click();
    await expect(page.locator('.chat-composer').getByRole('button', { name: /无可用模型/ })).toBeVisible();
    await page.getByRole('textbox', { name: '消息输入框' }).fill('不能发送到聊天');
    await page.getByRole('textbox', { name: '消息输入框' }).press('Enter');
    await expect(page.getByRole('textbox', { name: '消息输入框' })).toHaveValue('不能发送到聊天');
    expect(calls.some((c) => c.uri === '/api/chat/stream')).toBe(false);
    expect(errors).toEqual([]);
});

test('a first-turn media conversation remains visible after switching conversations', async ({ page }) => {
    const sessions = [{ key: 'web:existing', firstMessage: '已有对话' }];
    await page.addInitScript(() => {
        localStorage.setItem('deskApiBase', location.origin);
        window.glaDOS = {
            platform: 'darwin', getPrefs: async () => ({ prefs: { theme: 'dark', onboardingDone: true, notifications: {} } }),
            getAuthStatus: async () => ({ authenticated: true, authEnabled: false }), getBackendStatus: async () => ({ state: 'running' }),
            onPrefsChanged() {}, onBackendStateChange() {}, onWindowFocus() {}, onDeepLink() {}, rendererReady() {}, apiAbort() {},
            apiRequest: async (spec, onChunk, onEnd) => {
                const response = await fetch(spec.path, { method: spec.method, headers: spec.headers, body: spec.body });
                onChunk(new Uint8Array(await response.arrayBuffer())); onEnd(null);
                return { id: spec.path, meta: { status: response.status, headers: { 'Content-Type': response.headers.get('Content-Type') } } };
            },
        };
    });
    await page.route('**/api/**', async (route) => {
        const request = route.request();
        const uri = decodeURIComponent(new URL(request.url()).pathname);
        if (uri === '/api/sessions' && request.method() === 'POST') {
            const body = request.postDataJSON();
            if (!sessions.some((item) => item.key === body.sessionKey)) sessions.push({ key: body.sessionKey, firstMessage: '首轮生图' });
            return route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify({ success: true }) });
        }
        const data = {
            '/api/sessions': sessions,
            '/api/sessions/web:existing': [],
            '/api/models': [{ name: 'text', type: 'text' }, { name: 'picture', type: 'image', imageProtocol: 'dashscope', imageCapabilities: ['t2i'] }],
            '/api/config/model': { model: 'text' }, '/api/config/agent': {}, '/api/security/approvals': [],
            '/api/subagents': [], '/api/agents': { agents: [] }, '/api/image/tasks': { taskId: 'img-first', status: 'SUCCEEDED', images: [{ reference: 'uploads/first.png' }] },
            '/api/image/tasks/img-first': { taskId: 'img-first', status: 'SUCCEEDED', images: [{ reference: 'uploads/first.png' }] },
        }[uri] || {};
        return route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify(data) });
    });
    await page.goto('/#/chat?session=web%3Aexisting');
    await page.getByRole('button', { name: '新对话', exact: true }).click();
    const firstTurnId = await page.locator('.chat-sess.active').getAttribute('data-session-id');
    await page.getByRole('button', { name: '生图', exact: true }).click();
    await page.getByRole('textbox', { name: '消息输入框' }).fill('画一只猫');
    await page.getByRole('button', { name: '发送', exact: true }).click();
    await expect(page.locator('.chat-sess[data-session-id="' + firstTurnId + '"]')).toBeVisible();
    await page.locator('.chat-sess[data-session-id="web:existing"] .chat-sess-main').click();
    await expect(page.locator('.chat-sess[data-session-id="' + firstTurnId + '"]')).toBeVisible();
});

test('view_image history stays out of the transcript instead of becoming a user message', async ({ page }) => {
    await page.addInitScript(() => {
        localStorage.setItem('deskApiBase', location.origin);
        window.glaDOS = {
            platform: 'darwin', getPrefs: async () => ({ prefs: { theme: 'dark', onboardingDone: true, notifications: {} } }),
            getAuthStatus: async () => ({ authenticated: true, authEnabled: false }), getBackendStatus: async () => ({ state: 'running' }),
            onPrefsChanged() {}, onBackendStateChange() {}, onWindowFocus() {}, onDeepLink() {}, rendererReady() {},
        };
    });
    const png = Buffer.from('iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAusB9Wl2nXQAAAAASUVORK5CYII=', 'base64');
    await page.route('**/api/**', (route) => {
        const uri = decodeURIComponent(new URL(route.request().url()).pathname);
        if (uri.startsWith('/api/files/') || uri === '/api/local-file') return route.fulfill({ status: 200, contentType: 'image/png', body: png });
        const data = {
            '/api/sessions': [{ key: 'web:main', firstMessage: '看图' }],
            '/api/sessions/web:main': [
                { role: 'user', content: '帮我看看这张图', messageId: 'u1', images: ['uploads/user.png'] },
                { role: 'assistant', content: '我先看一下。', messageId: 'a1', toolCallRecords: [{ toolName: 'view_image', argsSummary: '', resultSummary: '', success: true }] },
                { role: 'user', content: '（view_image 加载的图片：preview.png）', messageId: 'tm1', images: ['/Users/test/.glados/workspace/uploads/preview.png'], origin: 'tool_media', toolName: 'view_image', mediaAction: 'load' },
                { role: 'assistant', content: '图里是一只猫。', messageId: 'a2' },
            ],
            '/api/models': [{ name: 'text', type: 'text' }], '/api/config/model': { model: 'text' }, '/api/config/agent': {},
            '/api/security/approvals': [], '/api/subagents': [], '/api/agents': { agents: [] },
        }[uri] || {};
        return route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify(data) });
    });
    await page.goto('/#/chat?session=web%3Amain');
    await expect(page.locator('.chat-msg.user')).toHaveCount(1);
    await expect(page.locator('.chat-msg.user .chat-att-img')).toHaveCount(1);
    await expect(page.locator('.chat-msg.assistant')).toHaveCount(1);
    // view_image 只是中间过程：既不建用户气泡，也不在历史正文里留工具产物。
    await expect(page.locator('.chat-tool-media')).toHaveCount(0);
    await expect(page.locator('.chat-msg.assistant')).not.toContainText('view_image');
    await expect(page.locator('.chat-msg.assistant .chat-text').last()).toContainText('图里是一只猫');
});

test('legacy history without origin still keeps tool images out of user bubbles', async ({ page }) => {
    await page.addInitScript(() => {
        localStorage.setItem('deskApiBase', location.origin);
        window.glaDOS = {
            platform: 'darwin', getPrefs: async () => ({ prefs: { theme: 'dark', onboardingDone: true, notifications: {} } }),
            getAuthStatus: async () => ({ authenticated: true, authEnabled: false }), getBackendStatus: async () => ({ state: 'running' }),
            onPrefsChanged() {}, onBackendStateChange() {}, onWindowFocus() {}, onDeepLink() {}, rendererReady() {},
        };
    });
    const png = Buffer.from('iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAusB9Wl2nXQAAAAASUVORK5CYII=', 'base64');
    await page.route('**/api/**', (route) => {
        const uri = decodeURIComponent(new URL(route.request().url()).pathname);
        if (uri.startsWith('/api/files/') || uri === '/api/local-file') return route.fulfill({ status: 200, contentType: 'image/png', body: png });
        const data = {
            '/api/sessions': [{ key: 'web:main', firstMessage: '看图' }],
            '/api/sessions/web:main': [
                { role: 'user', content: '看看', messageId: 'u1' },
                { role: 'assistant', content: '', messageId: 'a1' },
                { role: 'user', content: '（generate_image 生成的图片：cat.png）', messageId: 'tm1', images: ['/Users/test/.glados/workspace/uploads/generated-images/cat.png'] },
                { role: 'assistant', content: '画好了。', messageId: 'a2' },
            ],
            '/api/models': [{ name: 'text', type: 'text' }], '/api/config/model': { model: 'text' }, '/api/config/agent': {},
            '/api/security/approvals': [], '/api/subagents': [], '/api/agents': { agents: [] },
        }[uri] || {};
        return route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify(data) });
    });
    await page.goto('/#/chat?session=web%3Amain');
    await expect(page.locator('.chat-msg.user')).toHaveCount(1);
    const block = page.locator('.chat-msg.assistant .chat-tool-media');
    await expect(block).toHaveCount(1);
    await expect(block.locator('.chat-tool-media-meta')).toContainText('生成的图片');
    await expect(block.locator('img.chat-gen-img')).toHaveCount(1);
    // 绝对路径的生成物必须走 local-file 白名单并真正解码，而不是裂图。
    await expect.poll(() => block.locator('img.chat-gen-img').evaluate((img) => img.naturalWidth)).toBeGreaterThan(0);
});
