const { test } = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs/promises');
const os = require('node:os');
const path = require('node:path');
const { createChatExporter, validateExport, markdownText, filename, MAX_PNG_HEIGHT } = require('../../main/chat-export');
const payload = { format: 'markdown', title: 'CON', messages: [
    { role: 'user', content: '原始 **Markdown**', attachments: [] },
    { role: 'assistant', content: '```js\nconst answer = 42;\n```', attachments: [] },
] };

test('invalid formats, empty messages, active image formats and untrusted image addresses are rejected before saving', () => {
    for (const invalid of [null, { ...payload, format: '__proto__' }, { ...payload, messages: [] },
        { ...payload, messages: [{ role: 'system', content: 'not a selected conversation message' }] },
        { ...payload, assets: { 'https://example.com/file': 'data:image/png;base64,YQ==' } },
        { ...payload, assets: { '/api/files/image.svg': 'data:image/svg+xml;base64,YQ==' } },
        { ...payload, messages: [{ role: 'assistant', content: 'x', attachments: [{ data: 'file:///etc/passwd' }] }] },
    ]) assert.throws(() => validateExport(invalid));
    assert.equal(filename('CON'), '_CON');
    assert.equal(filename('notes:/\\<file>?*'), 'notes____file___');
});

test('Markdown retains source syntax, user/assistant order and portable data images', () => {
    const exported = validateExport({ ...payload, assets: { '/api/files/image.png': 'data:image/png;base64,YQ==' },
        messages: [...payload.messages, { role: 'assistant', content: '![image](/api/files/image.png)' }] });
    const text = markdownText(exported);
    assert.match(text, /原始 \*\*Markdown\*\*/);
    assert.match(text, /```js\nconst answer = 42;\n```/);
    assert.match(text, /!\[image\]\(data:image\/png;base64,YQ==\)/);
    assert.ok(text.indexOf('## 用户') < text.indexOf('## GLaDOS'));
});

test('exports a Markdown conversation exceeding 32 MB', async (t) => {
    const root = await fs.mkdtemp(path.join(os.tmpdir(), 'glados-export-large-'));
    t.after(() => fs.rm(root, { recursive: true, force: true }));
    const destination = path.join(root, 'conversation.md');
    const image = 'data:image/png;base64,' + 'A'.repeat(33 * 1024 * 1024);
    const exporter = createChatExporter({ BrowserWindow: class {}, rendererDir: '/unused',
        dialog: { showSaveDialog: async () => ({ filePath: destination }) } });
    const result = await exporter(null, { format: 'markdown', title: '大图', messages: [
        { role: 'user', content: '图片', attachments: [{ name: 'large.png', data: image }] },
    ] });
    assert.equal(result.ok, true, result.error);
    assert.ok((await fs.stat(destination)).size > 32 * 1024 * 1024);
});

test('canceling the save dialog does not create a renderer or change the destination', async () => {
    const exporter = createChatExporter({ BrowserWindow: class { constructor() { throw new Error('must not render'); } },
        dialog: { showSaveDialog: async () => ({ canceled: true }) }, rendererDir: '/unused' });
    assert.deepEqual(await exporter(null, { ...payload, format: 'pdf' }), { ok: true, canceled: true });
});

test('render failure and oversized PNG leave an existing destination intact and destroy the export window', async (t) => {
    const root = await fs.mkdtemp(path.join(os.tmpdir(), 'glados-export-test-'));
    t.after(() => fs.rm(root, { recursive: true, force: true }));
    const destination = path.join(root, 'conversation.png');
    await fs.writeFile(destination, 'existing file');
    let destroyed = 0;
    let failLoad = false;
    class Window {
        webContents = { setWindowOpenHandler() {}, on() {},
            session: { setPermissionRequestHandler() {}, setPermissionCheckHandler() {} },
            executeJavaScript: async () => ({ height: MAX_PNG_HEIGHT + 1 }) };
        async loadFile() { if (failLoad) throw new Error('renderer unavailable'); }
        isDestroyed() { return false; }
        destroy() { destroyed++; }
    }
    const exporter = createChatExporter({ BrowserWindow: Window, rendererDir: '/unused',
        dialog: { showSaveDialog: async () => ({ filePath: destination }) } });
    const tooLarge = await exporter(null, { ...payload, format: 'png' });
    assert.equal(tooLarge.ok, false);
    assert.match(tooLarge.error, /内容过长/);
    assert.equal(await fs.readFile(destination, 'utf8'), 'existing file');
    failLoad = true;
    const failure = await exporter(null, { ...payload, format: 'pdf' });
    assert.equal(failure.ok, false);
    assert.equal(failure.error, 'renderer unavailable');
    assert.equal(destroyed, 2);
    assert.equal(await fs.readFile(destination, 'utf8'), 'existing file');
});

test('concurrent export is rejected until the first save completes; retry works after cancellation', async () => {
    let resolveSave;
    const exporter = createChatExporter({ BrowserWindow: class {}, rendererDir: '/unused',
        dialog: { showSaveDialog: () => new Promise((resolve) => { resolveSave = resolve; }) } });
    const first = exporter(null, payload);
    assert.equal((await exporter(null, payload)).ok, false);
    resolveSave({ canceled: true });
    assert.deepEqual(await first, { ok: true, canceled: true });
    const next = exporter(null, payload);
    resolveSave({ canceled: true });
    assert.equal((await next).ok, true);
});
