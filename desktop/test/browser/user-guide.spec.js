const { test, expect } = require('@playwright/test');
const fs = require('node:fs/promises');
const path = require('node:path');
const { pathToFileURL } = require('node:url');
const root = path.resolve(__dirname, '../../..');
const guide = fs.readFile(path.join(root, 'user_guide.md'), 'utf8');

// Exercise the desktop IPC transport: docs are not served by the renderer's HTTP origin.
async function start(page) {
    const state = { requested: [], blocked: [], holdImages: false, failImage: false, errors: [] };
    page.on('pageerror', (error) => state.errors.push(error.message));
    await page.exposeFunction('loadGateway', async (uri) => {
        state.requested.push(uri);
        if (uri.startsWith('/api/local-file?')) {
            const image = new URL(uri, 'http://localhost').searchParams.get('path');
            if (image.endsWith('/missing.png')) return { status: 404, body: '' };
            return { status: 200, type: 'image/png', body: (await fs.readFile(path.join(root, 'docs/guide-images/03-chat.png'))).toString('base64') };
        }
        if (uri === '/docs/user_guide.md') return { status: 200, type: 'text/markdown', body: Buffer.from(await guide).toString('base64') };
        if (/^\/docs\/guide-images\/[\w-]+\.png$/.test(uri)) {
            if (state.holdImages) await new Promise((resolve) => state.blocked.push(resolve));
            if (state.failImage && uri.endsWith('/desktop-chat-current.png')) return { status: 404, body: '' };
            return { status: 200, type: 'image/png', body: (await fs.readFile(path.join(root, uri.slice(1)))).toString('base64') };
        }
        const data = {
            '/api/sessions': [], '/api/models': [], '/api/config/model': {}, '/api/config/agent': {},
            '/api/security/approvals': [], '/api/subagents': [], '/api/agents': { agents: [] },
        };
        return { status: 200, type: 'application/json', body: Buffer.from(JSON.stringify(data[uri] || {})).toString('base64') };
    });
    await page.addInitScript(() => {
        window.imageUrls = { created: [], revoked: [] };
        window.externalUrls = [];
        const create = URL.createObjectURL.bind(URL), revoke = URL.revokeObjectURL.bind(URL);
        URL.createObjectURL = (blob) => { const url = create(blob); imageUrls.created.push(url); return url; };
        URL.revokeObjectURL = (url) => { imageUrls.revoked.push(url); revoke(url); };
        window.glaDOS = {
            platform: 'darwin', getPrefs: async () => ({ prefs: { theme: 'dark', onboardingDone: true, notifications: {} } }),
            getAuthStatus: async () => ({ authEnabled: false, authenticated: true, username: 'test' }),
            getBackendStatus: async () => ({ state: 'running' }),
            onPrefsChanged() {}, onBackendStateChange() {}, onWindowFocus() {}, onDeepLink() {}, rendererReady() {},
            apiAbort() {},
            openExternal: (url) => window.externalUrls.push(url),
            async apiRequest(request, onChunk, onEnd) {
                const response = await window.loadGateway(request.path);
                if (response.body.length) onChunk(Uint8Array.from(atob(response.body), (char) => char.charCodeAt(0)));
                onEnd();
                return { id: request.path, meta: { status: response.status, headers: { 'content-type': response.type || 'text/plain' } } };
            },
        };
    });
    await page.goto('/#chat');
    await expect.poll(() => page.evaluate(() => !!window.Desk?.settingsAbout?.openGuide)).toBe(true);
    return state;
}
const open = (page) => page.evaluate(() => { Desk.settingsAbout.openGuide(); });
const close = (page) => page.getByRole('dialog').getByRole('button', { name: '关闭', exact: true }).click();
const loadedCount = (page) => page.locator('.set-guide img').evaluateAll((imgs) => imgs.filter((img) => img.complete && img.naturalWidth > 0).length);

test('all real manual screenshots load via the desktop proxy, and reopening releases previous images', async ({ page }) => {
    const state = await start(page);
    const references = [...(await guide).matchAll(/!\[[^\]]*\]\((docs\/guide-images\/[^)]+)\)/g)].map((match) => '/' + match[1]);
    expect(references.length).toBeGreaterThan(15);
    expect(references.every((uri) => uri.startsWith('/docs/guide-images/desktop-'))).toBe(true);
    await open(page);
    await expect(page.locator('.set-guide img')).toHaveCount(references.length);
    await expect.poll(() => loadedCount(page)).toBe(references.length);
    expect(state.requested.filter((uri) => uri.startsWith('/docs/guide-images/')).sort()).toEqual([...references].sort());
    await page.getByRole('dialog').screenshot({ path: 'test-results/user-guide-images-dark.png' });
    await close(page);
    expect(await page.evaluate(() => imageUrls.revoked.length)).toBe(references.length);
    await open(page);
    await expect.poll(() => loadedCount(page)).toBe(references.length);
    await close(page);
    expect(await page.evaluate(() => imageUrls.revoked.sort())).toEqual(await page.evaluate(() => imageUrls.created.sort()));
    expect(state.errors).toEqual([]);
});

test('closing while screenshots load revokes late URLs and keeps the next manual usable', async ({ page }) => {
    const state = await start(page);
    state.holdImages = true;
    await open(page);
    const count = [...(await guide).matchAll(/!\[[^\]]*\]\(docs\/guide-images\//g)].length;
    await expect.poll(() => state.blocked.length).toBe(count);
    await close(page);
    state.holdImages = false;
    state.blocked.forEach((release) => release());
    await expect.poll(() => page.evaluate(() => imageUrls.revoked.length)).toBe(count);
    await open(page);
    await expect.poll(() => loadedCount(page)).toBe(count);
    await close(page);
    expect(state.errors).toEqual([]);
});

test('chat markdown keeps local file links and opens them through the desktop bridge', async ({ page }) => {
    await start(page);
    const result = await page.evaluate(() => {
        const root = document.createElement('div');
        Desk.md.mount(root, '可视化页面： <file:///tmp/answer%20page.html>');
        document.body.appendChild(root);
        const link = root.querySelector('a');
        link.click();
        return { href: link.getAttribute('href'), calls: window.externalUrls };
    });
    expect(result.href).toBe('file:///tmp/answer%20page.html');
    expect(result.calls).toEqual(['glados://file/' + encodeURIComponent('file:///tmp/answer%20page.html')]);
});

test('chat markdown renders Mermaid diagrams and keeps the source expandable', async ({ page }) => {
    await start(page);
    await page.evaluate(() => {
        const root = document.createElement('div');
        root.id = 'mermaid-test';
        document.body.appendChild(root);
        Desk.md.mount(root, '```mermaid\ngraph TD\n  A[开始] --> B[完成]\n```');
    });
    const root = page.locator('#mermaid-test');
    await expect(root.locator('.mermaid-chart svg')).toBeVisible({ timeout: 10000 });
    await expect(root.locator('.mermaid-source summary')).toHaveText('Mermaid 源码');
    await expect(root.locator('.mermaid-source code')).toContainText('graph TD');
});

test('chat markdown also renders mermaidjs fenced blocks', async ({ page }) => {
    await start(page);
    await page.evaluate(() => {
        const root = document.createElement('div');
        root.id = 'mermaidjs-test';
        document.body.appendChild(root);
        Desk.md.mount(root, '```mermaidjs\ngraph LR\n  A[开始] --> B[完成]\n```');
    });
    await expect(page.locator('#mermaidjs-test .mermaid-chart svg')).toBeVisible({ timeout: 10000 });
});

test('standalone Markdown file preview renders Mermaid diagrams', async ({ page }) => {
    await page.goto(pathToFileURL(path.join(root, 'desktop/renderer/file-preview/index.html')).href);
    await page.evaluate(() => window.renderGLaDOSFilePreview({
        kind: 'markdown', title: 'diagram.md', content: '```mermaid\nsequenceDiagram\n  Alice->>Bob: Hello\n```',
    }));
    await expect(page.locator('.document.md .mermaid-chart svg')).toBeVisible({ timeout: 10000 });
    await expect(page.locator('.document.md .mermaid-source summary')).toHaveText('Mermaid 源码');
});

test('multiple Mermaid diagrams render one at a time', async ({ page }) => {
    await start(page);
    const result = await page.evaluate(async () => {
        const original = window.mermaid.render;
        let active = 0;
        let maximum = 0;
        let calls = 0;
        window.mermaid.render = async (...args) => {
            active += 1;
            maximum = Math.max(maximum, active);
            calls += 1;
            await new Promise((resolve) => setTimeout(resolve, 20));
            try { return await original(...args); } finally { active -= 1; }
        };
        const root = document.createElement('div');
        document.body.appendChild(root);
        Desk.md.mount(root, [1, 2, 3].map((n) => `\`\`\`mermaid\ngraph TD\n  A${n}[开始] --> B${n}[完成]\n\`\`\``).join('\n\n'));
        await new Promise((resolve, reject) => {
            const deadline = Date.now() + 10000;
            const check = () => {
                if (root.querySelectorAll('.mermaid-chart svg').length === 3) resolve();
                else if (Date.now() > deadline) reject(new Error('Mermaid diagrams did not finish rendering'));
                else setTimeout(check, 20);
            };
            check();
        });
        return { calls, maximum };
    });
    expect(result.calls).toBe(3);
    expect(result.maximum).toBe(1);
});

test('manual image scope stays narrow and ordinary chat still rejects docs and unsafe images', async ({ page }) => {
    await start(page);
    const result = await page.evaluate(() => {
        const html = '<img src="docs/guide-images/03-chat.png" onerror="alert(1)">'
            + '<img src="/docs/guide-images/03a-workspace.png">'
            + ['https://example.com/a.png', 'file:///tmp/a.png', '//example.com/a.png',
                'docs/guide-images/../secret.png', 'docs/guide-images/%2e%2e/secret.png',
                'docs/guide-images/a.svg', 'docs/guide-images/a.png?x=1', 'docs/guide-images/a/b.png']
                .map((src) => `<img src="${src}">`).join('')
            + '<img data-api-src="/docs/secret.png">';
        const parse = (options) => {
            const el = document.createElement('div');
            el.innerHTML = Desk.md.sanitize(html, options);
            return { paths: [...el.querySelectorAll('[data-api-src]')].map((img) => img.dataset.apiSrc), sources: el.querySelectorAll('[src], [onerror]').length };
        };
        return { chat: parse(), guide: parse({ guideImages: true }) };
    });
    expect(result.chat).toEqual({ paths: ['/api/local-file?path=%2Ftmp%2Fa.png'], sources: 0 });
    expect(result.guide).toEqual({ paths: ['/docs/guide-images/03-chat.png', '/docs/guide-images/03a-workspace.png', '/api/local-file?path=%2Ftmp%2Fa.png'], sources: 0 });
});

test('local markdown images load through the authenticated proxy with the originating session', async ({ page }) => {
    const state = await start(page);
    await page.evaluate(() => {
        const root = document.createElement('div');
        root.id = 'local-image-test';
        document.body.appendChild(root);
        Desk.md.mount(root, '![截图](file:///tmp/my%20image.png)\n\n![缺失](file:///tmp/missing.png)', { sessionKey: 'web:other' });
    });
    const img = page.locator('#local-image-test img').first();
    await expect.poll(() => img.evaluate((el) => el.naturalWidth)).toBeGreaterThan(0);
    await expect(page.locator('#local-image-test img').nth(1)).toHaveAttribute('alt', /图片加载失败/);
    const paths = state.requested.filter((uri) => uri.startsWith('/api/local-file?')).map((uri) => new URL(uri, 'http://localhost'));
    expect(paths.map((url) => url.searchParams.get('path'))).toEqual(['/tmp/my image.png', '/tmp/missing.png']);
    expect(paths.every((url) => url.searchParams.get('sessionKey') === 'web:other')).toBe(true);
    await page.evaluate(() => Desk.md.mount(document.querySelector('#local-image-test'), '更新'));
    expect(await page.evaluate(() => imageUrls.revoked.length)).toBeGreaterThan(0);
    expect(state.errors).toEqual([]);
});

test('failed screenshots show a useful error and load successfully when reopened', async ({ page }) => {
    const state = await start(page);
    state.failImage = true;
    await open(page);
    await expect(page.locator('.set-guide img[alt^="桌面对话页"]')).toHaveAttribute('title', /图片加载失败/);
    state.failImage = false;
    await close(page);
    await open(page);
    await expect.poll(() => page.locator('.set-guide img[alt="桌面对话页"]').evaluate((img) => img.naturalWidth)).toBeGreaterThan(0);
    await close(page);
    expect(state.errors).toEqual([]);
});
