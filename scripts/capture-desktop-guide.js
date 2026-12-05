// Capture the desktop renderer with isolated demonstration data.
const http = require('node:http');
const fs = require('node:fs');
const path = require('node:path');
const { chromium } = require('@playwright/test');

const root = path.resolve(__dirname, '../desktop/renderer');
const output = path.resolve(__dirname, '../docs/guide-images');
const mime = { '.html': 'text/html', '.js': 'text/javascript', '.css': 'text/css', '.png': 'image/png', '.svg': 'image/svg+xml', '.ttf': 'font/ttf' };
const server = http.createServer((req, res) => {
    const pathname = new URL(req.url, 'http://localhost').pathname;
    const file = path.resolve(root, '.' + (pathname === '/' ? '/index.html' : decodeURIComponent(pathname)));
    if (!file.startsWith(root + path.sep) || !fs.existsSync(file) || !fs.statSync(file).isFile()) { res.writeHead(404); res.end(); return; }
    res.writeHead(200, { 'Content-Type': mime[path.extname(file)] || 'application/octet-stream' });
    fs.createReadStream(file).pipe(res);
});

async function main() {
    await new Promise((resolve) => server.listen(0, '127.0.0.1', resolve));
    let browser;
    try {
        browser = await chromium.launch({ headless: true });
        const page = await browser.newPage({ viewport: { width: 1440, height: 900 }, deviceScaleFactor: 1 });
        const errors = [];
        page.on('pageerror', (error) => errors.push(error.message));
        await page.addInitScript(() => {
            localStorage.setItem('deskApiBase', location.origin);
            const skin = { engineRange: '>=1.0.0', actions: { idle: { loop: true, frames: [0] } } };
            const pet = { binding: { sessionId: 'pet-demo' }, preferences: { desiredEnabled: true, scale: 1, replyBubbles: true }, snapshot: { label: '空闲' },
                installed: { engines: [{ id: 'builtin-engine', version: '1.0.0', displayName: '内置渲染引擎', source: 'builtin' }],
                    skins: [{ id: 'builtin-skin', version: '1.0.0', displayName: '内置桌宠', source: 'builtin', manifest: skin }],
                    actionPacks: [{ id: 'builtin-actions', version: '1.0.0', displayName: '内置动作', source: 'builtin', enabled: true, engineRange: '>=1.0.0' }],
                    active: { engine: 'builtin-engine', engineVersion: '1.0.0', skin: 'builtin-skin', skinVersion: '1.0.0' } }, runtimeSkin: { actions: [] }, overrides: {} };
            window.glaDOS = { platform: 'darwin', getPrefs: async () => ({ prefs: { theme: 'light', onboardingDone: true, notifications: {} } }),
                getAuthStatus: async () => ({ authEnabled: false, authenticated: true, username: 'demo' }),
                getBackendStatus: async () => ({ state: 'running' }), getPetState: async () => pet, onPetChanged: () => () => {},
                onPrefsChanged() {}, onBackendStateChange() {}, onWindowFocus() {}, onDeepLink() {}, rendererReady() {} };
        });
        const timestamp = Date.UTC(2026, 10, 10, 2, 0);
        const data = {
            '/api/sessions': [
                { key: 'web:demo', updated: timestamp, firstMessage: '整理项目计划', metadata: { title: '整理项目计划' }, pinned: true },
                { key: 'web:notes', updated: timestamp - 60000, firstMessage: '会议纪要', metadata: { title: '会议纪要' } },
                { key: 'pet-demo', updated: timestamp - 120000, firstMessage: '桌宠对话' },
                { key: 'qqbot:demo:group:example', updated: timestamp - 180000, firstMessage: '渠道消息', protected: true, channel: 'qqbot' },
            ],
            '/api/sessions/web:demo': [
                { role: 'user', messageId: 'u1', content: '帮我整理项目的下一步计划，列出重点和待确认事项。' },
                { role: 'assistant', messageId: 'a1', content: '可以先按三个方面推进：\n\n1. **明确目标**：确认本阶段的交付范围和验收标准。\n2. **整理任务**：拆分工作项，标注负责人和优先级。\n3. **跟踪风险**：记录依赖、待确认问题和下一次检查时间。\n\n我可以继续根据工作空间中的资料细化这份计划。' },
            ],
            '/api/models': [{ name: 'demo-model', provider: 'demo', model: 'demo-model', authorized: true }],
            '/api/providers': [{ name: 'demo', displayName: '演示提供商', apiBase: 'https://example.invalid/v1' }],
            '/api/config/model': { model: 'demo-model', provider: 'demo' }, '/api/config/agent': {}, '/api/channels': [{ name: 'qqbot', enabled: true }],
            '/api/workspace/summary': { exists: true, workspacePath: '/demo/project', fileCount: 3, totalBytes: 8192, recentFiles: [] },
            '/api/security/approvals': [], '/api/subagents': [], '/api/agents': { agents: [] },
        };
        await page.route('**/api/**', (route) => {
            const pathname = decodeURIComponent(new URL(route.request().url()).pathname);
            return route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify(data[pathname] ?? {}) });
        });
        const base = `http://127.0.0.1:${server.address().port}`;
        await page.goto(base + '/#/chat?session=web:demo');
        await page.locator('.chat-msgs:not([hidden])').getByText('明确目标', { exact: false }).first().waitFor();
        await page.screenshot({ path: path.join(output, 'desktop-chat-current.png'), animations: 'disabled' });
        await page.goto(base + '/#/settings?tab=model');
        await page.getByText('默认模型', { exact: true }).first().waitFor();
        await page.screenshot({ path: path.join(output, 'desktop-model-current.png'), animations: 'disabled' });
        await page.goto(base + '/#/settings?tab=pet');
        await page.getByLabel('启用桌宠').waitFor();
        await page.screenshot({ path: path.join(output, 'desktop-pet-settings.png'), animations: 'disabled' });
        if (errors.length) throw new Error('Renderer errors: ' + errors.join('; '));
        console.log('Captured desktop chat, model, and pet settings screenshots.');
    } finally {
        if (browser) await browser.close();
        await new Promise((resolve) => server.close(resolve));
    }
}
main().catch((error) => { console.error(error); process.exitCode = 1; });
