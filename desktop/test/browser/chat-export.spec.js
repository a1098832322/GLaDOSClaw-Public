const { test, expect } = require('@playwright/test');
const fs = require('node:fs/promises');
const path = require('node:path');
const { createChatExporter } = require('../../main/chat-export');
const PIXEL = 'iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+j1XcAAAAASUVORK5CYII=';
const IMAGE = 'data:image/png;base64,' + PIXEL;
const TEXT = '## 保留原文\n\n**粗体** 与 [链接](https://example.com)\n\n```js\nconst value = 42;\n```\n\n| 名称 | 状态 |\n| --- | --- |\n| 导出 | 正常 |\n\n![示例](/api/files/uploads/example.png)';

async function start(page, options = {}) {
    page.desktopErrors = [];
    page.on('pageerror', (error) => page.desktopErrors.push(error.message));
    const state = { exports: [], result: { ok: true }, writes: [], imageRequests: [], imageFailure: false, historyFailure: false };
    await page.exposeFunction('saveConversation', (payload) => { state.exports.push(payload); return state.result; });
    await page.addInitScript(() => {
        localStorage.setItem('deskApiBase', location.origin);
        window.glaDOS = {
            platform: 'darwin', getPrefs: async () => ({ prefs: { theme: 'dark', onboardingDone: true, notifications: {} } }),
            getAuthStatus: async () => ({ authEnabled: false, authenticated: true, username: 'test' }),
            getBackendStatus: async () => ({ state: 'running' }),
            onPrefsChanged() {}, onBackendStateChange() {}, onWindowFocus() {}, onDeepLink() {}, rendererReady() {},
            exportChat: (payload) => window.saveConversation(payload),
        };
    });
    const history = [
        { messageId: 'u1', role: 'user', content: '第一条：要导出的用户消息', createdAt: 1793000000000 },
        { messageId: 'a1', role: 'assistant', content: TEXT, createdAt: 1793000010000 },
        { messageId: 'a2', role: 'assistant', content: '助手回复的第二段。', createdAt: 1793000020000 },
        { messageId: 'u2', role: 'user', content: '未勾选内容不可导出', createdAt: 1793000030000 },
    ];
    if (options.attachments) history[0].images = ['uploads/example.png', 'uploads/manual.pdf'];
    if (options.absoluteImages) {
        history[0].images = ['/Users/test/.glados/workspace/uploads/example.png', 'C:\\Users\\test\\workspace\\uploads\\windows.png'];
        history[0].referenceImages = ['uploads/reference.png'];
    }
    if (options.localImage) history[1].content = '![本地图片](file:///tmp/picture.png)';
    await page.route('**/api/**', async (route) => {
        const req = route.request();
        const uri = decodeURIComponent(new URL(req.url()).pathname);
        if (options.absoluteImages && (uri.startsWith('/api/files/') || uri === '/api/local-file')) {
            state.imageRequests.push(uri);
            return route.fulfill(['/api/files/uploads/example.png', '/api/files/uploads/windows.png', '/api/files/uploads/reference.png'].includes(uri)
                ? { status: 200, contentType: 'image/png', body: Buffer.from(PIXEL, 'base64') } : { status: 403 });
        }
        if (options.localImage && uri === '/api/local-file') {
            const query = new URL(req.url()).searchParams;
            state.imageRequests.push({ path: query.get('path'), sessionKey: query.get('sessionKey') });
            return route.fulfill(query.get('sessionKey') === 'web:export' ? { status: 200, contentType: 'image/png', body: Buffer.from(PIXEL, 'base64') } : { status: 403 });
        }
        if (uri.endsWith('example.png')) return route.fulfill(state.imageFailure ? { status: 404 } : { status: 200, contentType: 'image/png', body: Buffer.from(PIXEL, 'base64') });
        if (req.method() !== 'GET') state.writes.push({ path: uri, body: req.postDataJSON() });
        const data = {
            '/api/sessions': [{ key: 'web:export', title: '中文导出验证', updatedAt: Date.now() }],
            '/api/sessions/web:export': history,
            '/api/models': [{ name: 'demo', authorized: true }], '/api/config/model': { model: 'demo' },
            '/api/config/agent': {}, '/api/security/approvals': [], '/api/subagents': [], '/api/agents': { agents: [] },
        };
        if (uri === '/api/sessions/web:export' && state.historyFailure) return route.fulfill({ status: 500, contentType: 'application/json', body: '{"error":"读取失败"}' });
        return route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify(data[uri] || {}) });
    });
    await page.goto('/#chat?session=web%3Aexport');
    await expect(page.locator('.chat-msgs:not([hidden]) .chat-msg')).toHaveCount(3);
    await page.getByRole('button', { name: '导出', exact: true }).click();
    await expect(page.locator('.chat-msg-select:enabled')).toHaveCount(3);
    return state;
}

test('exports historical absolute upload paths and reference images through the attachment endpoint', async ({ page }) => {
    const state = await start(page, { absoluteImages: true });
    await checks(page).nth(0).check();
    await submit(page).click();
    await expect.poll(() => state.exports.length).toBe(1);
    expect(state.exports[0].messages[0].attachments.map((item) => item.data)).toEqual([IMAGE, IMAGE, IMAGE]);
    expect(state.imageRequests).toEqual(expect.arrayContaining([
        '/api/files/uploads/example.png', '/api/files/uploads/windows.png', '/api/files/uploads/reference.png',
    ]));
    expect(state.imageRequests.every((uri) => uri.startsWith('/api/files/uploads/'))).toBe(true);
});

test('exports assistant local images using the selected session identity', async ({ page }) => {
    const state = await start(page, { localImage: true });
    await checks(page).nth(1).check();
    await submit(page).click();
    await expect.poll(() => state.exports.length).toBe(1);
    expect(state.imageRequests).toContainEqual({ path: '/tmp/picture.png', sessionKey: 'web:export' });
    expect(state.exports[0].assets['/api/local-file?path=%2Ftmp%2Fpicture.png']).toBe(IMAGE);
});

test('prepares an attachment larger than 20 MB without duplicating it in assets', async ({ page }) => {
    await start(page);
    const result = await page.evaluate(async () => {
        const originalFetch = Desk.api.fetch;
        Desk.api.fetch = async () => new Response(new Blob([new Uint8Array(21 * 1024 * 1024)], { type: 'image/png' }));
        try {
            const payload = await Desk.chatExport.prepare('大图', [{ role: 'user', content: '', images: ['uploads/large.png'] }], 'markdown', 'web:export');
            return { size: payload.messages[0].attachments[0].data.length, assets: Object.keys(payload.assets) };
        } finally { Desk.api.fetch = originalFetch; }
    });
    expect(result.size).toBeGreaterThan(20 * 1024 * 1024);
    expect(result.assets).toEqual([]);
});
const checks = (page) => page.locator('.chat-msgs:not([hidden]) .chat-msg-select');
const submit = (page) => page.getByRole('button', { name: /^导出选中的/ });

test.afterEach(async ({ page }) => expect(page.desktopErrors || []).toEqual([]));

test('checkboxes form one left column across user/assistant messages; all/clear/cancel behave correctly', async ({ page }) => {
    await page.setViewportSize({ width: 960, height: 620 });
    await start(page);
    const locations = await checks(page).evaluateAll((nodes) => nodes.map((node) => {
        const box = node.getBoundingClientRect();
        return { x: box.x, top: box.top, rowLeft: node.parentElement.getBoundingClientRect().left };
    }));
    expect(new Set(locations.map((location) => Math.round(location.x))).size).toBe(1);
    expect(locations.every((location) => location.x - location.rowLeft <= 12)).toBe(true);
    await expect(submit(page)).toBeDisabled();
    await page.getByRole('button', { name: '全选', exact: true }).click();
    await expect(checks(page).nth(0)).toBeChecked();
    await expect(checks(page).nth(1)).toBeChecked();
    await expect(submit(page)).toHaveText('导出选中的 3 条');
    await page.getByRole('button', { name: '清空选择', exact: true }).click();
    await expect(submit(page)).toBeDisabled();
    await expect(page.getByRole('radio', { name: 'PNG 长图' })).toBeInViewport();
    await expect(submit(page)).toBeInViewport();
    expect(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth)).toBe(true);
    await page.screenshot({ path: 'test-results/chat-export-selection-dark.png' });
    await page.getByRole('button', { name: '取消', exact: true }).click();
    await expect(checks(page)).toHaveCount(0);
    await expect(page.getByRole('textbox', { name: '消息输入框' })).toBeVisible();
});

for (const [format, label] of [['png', 'PNG 长图'], ['pdf', 'PDF'], ['markdown', 'Markdown (.md)']]) {
    test(`${format} exports only selected messages in conversation order and preserves source Markdown`, async ({ page }) => {
        const state = await start(page, { attachments: true });
        // Select in reverse order, including a grouped assistant reply with two underlying IDs.
        await checks(page).nth(1).check();
        await checks(page).nth(0).check();
        await expect(submit(page)).toHaveText('导出选中的 2 条');
        await page.getByRole('radio', { name: label, exact: true }).check();
        await submit(page).click();
        await expect.poll(() => state.exports.length).toBe(1);
        const payload = state.exports[0];
        expect(payload.format).toBe(format);
        expect(payload.messages).toHaveLength(2);
        expect(payload.messages[0].role).toBe('user');
        expect(payload.messages[1].content).toBe(TEXT + '\n\n助手回复的第二段。');
        expect(JSON.stringify(payload)).not.toContain('未勾选内容不可导出');
        expect(payload.assets['/api/files/uploads/example.png']).toBe(IMAGE);
        expect(payload.messages[0].attachments[0].data).toBe(IMAGE);
        expect(payload.messages[0].attachments[1]).toEqual({ name: 'manual.pdf', data: '' });
        await expect(checks(page)).toHaveCount(0);
        expect(state.writes).toEqual([]);
    });
}

test('canceling save or a native failure preserves selected messages and format for retry', async ({ page }) => {
    const state = await start(page);
    state.result = { ok: true, canceled: true };
    await checks(page).nth(0).check();
    await page.getByRole('radio', { name: 'PDF', exact: true }).check();
    await submit(page).click();
    await expect.poll(() => state.exports.length).toBe(1);
    await expect(submit(page)).toBeEnabled();
    await expect(checks(page).nth(0)).toBeChecked();
    await expect(page.getByRole('radio', { name: 'PDF', exact: true })).toBeChecked();
    state.result = { ok: false, error: '磁盘不可写' };
    await submit(page).click();
    await expect(page.locator('.toast.error')).toContainText('磁盘不可写');
    await expect(checks(page).nth(0)).toBeChecked();
    state.result = { ok: true };
    await submit(page).click();
    await expect(checks(page)).toHaveCount(0);
});

test('missing images fail explicitly without exporting incomplete content', async ({ page }) => {
    const state = await start(page);
    state.imageFailure = true;
    await checks(page).nth(1).check();
    await submit(page).click();
    await expect(page.locator('.toast.error')).toContainText('图片读取失败');
    expect(state.exports).toHaveLength(0);
    await expect(checks(page).nth(1)).toBeChecked();
});

test('selection reload failure returns to the composer without exporting stale messages', async ({ page }) => {
    const state = await start(page);
    await page.getByRole('button', { name: '取消', exact: true }).click();
    state.historyFailure = true;
    await page.getByRole('button', { name: '导出', exact: true }).click();
    await expect(page.getByRole('textbox', { name: '消息输入框' })).toBeVisible();
    await expect(checks(page)).toHaveCount(0);
    await expect(page.locator('.chat-load-err')).toBeVisible();
    expect(state.exports).toHaveLength(0);
});

test('delete uses the same checkbox column and deletes all underlying IDs of a grouped reply', async ({ page }) => {
    const state = await start(page);
    await page.getByRole('button', { name: '取消', exact: true }).click();
    await page.getByRole('button', { name: '删除', exact: true }).click();
    await expect(checks(page)).toHaveCount(3);
    await expect(page.getByRole('radio', { name: 'PDF', exact: true })).toHaveCount(0);
    await checks(page).nth(1).check();
    await page.getByRole('button', { name: '删除选中的 1 条', exact: true }).click();
    await page.locator('.modal-foot').getByRole('button', { name: '删除', exact: true }).click();
    await expect.poll(() => state.writes.length).toBe(1);
    expect(state.writes[0]).toEqual({ path: '/api/sessions/web:export/messages', body: { messageIds: ['a1', 'a2'] } });
    await expect(page.getByRole('textbox', { name: '消息输入框' })).toBeVisible();
    await expect(page.locator('.chat-msgs.selecting')).toHaveCount(0);
});

function chromiumWindows(browser, baseURL) {
    const windows = [];
    class RenderWindow {
        constructor(options) {
            this.closed = false;
            this.ready = browser.newPage({ viewport: { width: options.width, height: options.height } }).then(async (page) => {
                this.page = page;
                this.cdp = await page.context().newCDPSession(page);
                this.errors = [];
                page.on('pageerror', (error) => this.errors.push(error.message));
                return page;
            });
            this.webContents = {
                session: { setPermissionRequestHandler() {}, setPermissionCheckHandler() {} },
                setWindowOpenHandler() {}, on() {},
                executeJavaScript: async (script) => (await this.ready).evaluate(script),
                printToPDF: async () => (await this.ready).pdf({ printBackground: true, preferCSSPageSize: true, format: 'A4' }),
                debugger: { attach() {}, detach() {}, sendCommand: (method, args) => this.cdp.send(method, args) },
            };
            windows.push(this);
        }
        async loadFile(file) { return (await this.ready).goto(baseURL + '/' + path.basename(file)); }
        isDestroyed() { return this.closed; }
        destroy() { this.closed = true; this.closePromise = this.ready.then((page) => page.close()); }
    }
    return { RenderWindow, windows };
}

test('real export pipeline generates readable Markdown, full-height PNG, and a multipage PDF', async ({ browser, baseURL }, info) => {
    const { RenderWindow, windows } = chromiumWindows(browser, baseURL);
    let destination;
    const exporter = createChatExporter({ BrowserWindow: RenderWindow, rendererDir: path.resolve('desktop/renderer'),
        dialog: { showSaveDialog: async () => ({ filePath: destination, canceled: false }) } });
    const payload = { title: '中文导出验证', assets: { '/api/files/uploads/example.png': IMAGE }, messages: [
        { role: 'user', content: '请保留中文与代码。', attachments: [{ name: '示例', data: IMAGE }] },
        { role: 'assistant', content: TEXT + '\n\n' + '长文分页验证。\n\n'.repeat(110) + 'FINAL-MESSAGE-MARKER', attachments: [] },
    ] };
    for (const format of ['markdown', 'png', 'pdf']) {
        destination = info.outputPath('conversation.' + (format === 'markdown' ? 'md' : format));
        await fs.mkdir(path.dirname(destination), { recursive: true });
        const result = await exporter(null, { ...payload, format });
        expect(result.ok, result.error).toBe(true);
        const buffer = await fs.readFile(destination);
        if (format === 'markdown') {
            const text = buffer.toString('utf8');
            expect(text).toContain('```js\nconst value = 42;\n```');
            expect(text).toContain('FINAL-MESSAGE-MARKER');
            expect(text).toContain('| 名称 | 状态 |');
            expect(text).toContain(IMAGE);
        } else if (format === 'png') {
            expect(buffer.subarray(1, 4).toString()).toBe('PNG');
            expect(buffer.readUInt32BE(16)).toBe(1040);
            expect(buffer.readUInt32BE(20)).toBeGreaterThan(3000);
            await info.attach('PNG 长图', { path: destination, contentType: 'image/png' });
        } else {
            expect(buffer.subarray(0, 5).toString()).toBe('%PDF-');
            expect((buffer.toString('latin1').match(/\/Type\s*\/Page\b/g) || []).length).toBeGreaterThan(1);
            await info.attach('PDF 导出', { path: destination, contentType: 'application/pdf' });
        }
    }
    for (const window of windows) {
        await window.closePromise;
        expect(window.closed).toBe(true);
        expect(window.errors).toEqual([]);
    }
});

test('export document strips active HTML and renders complete code, table, image and last row', async ({ page }) => {
    const requests = [];
    page.desktopErrors = [];
    page.on('pageerror', (error) => page.desktopErrors.push(error.message));
    page.on('request', (request) => { if (request.url().startsWith('https:')) requests.push(request.url()); });
    await page.goto('/chat-export.html');
    const content = TEXT + '\n\n<script>window.pwned=true</script><img src="https://invalid.test/secret" onerror="window.pwned=true"><iframe src="https://invalid.test"></iframe>\n\nFINAL-MESSAGE-MARKER';
    await page.evaluate((payload) => window.renderChatExport(payload), { title: '<script>title</script>', assets: { '/api/files/uploads/example.png': IMAGE },
        messages: [{ role: 'assistant', content, attachments: [] }] });
    await expect(page.locator('pre code')).toHaveText('const value = 42;\n');
    await expect(page.locator('table')).toBeVisible();
    await expect(page.locator('#exportDocument img')).toHaveCount(1);
    await expect(page.locator('#exportDocument')).toContainText('FINAL-MESSAGE-MARKER');
    expect(await page.evaluate(() => window.pwned)).toBeUndefined();
    expect(requests).toEqual([]);
    expect(await page.locator('#exportDocument').evaluate((el) => el.querySelectorAll('script,iframe,[onerror]').length)).toBe(0);
});
