const { test, expect } = require('@playwright/test');
const API = '/api/knowledge-base';

// 工作空间文件 → 知识库：菜单必须自己说清楚"进哪个库"，所以这里既断言菜单文案，
// 也断言真正发出去的请求体（来源范围 + 相对路径 + 正文）。
async function boot(page, custom = {}) {
    const calls = [];
    await page.addInitScript(() => {
        localStorage.setItem('deskApiBase', location.origin);
        window.glaDOS = {
            platform: 'darwin',
            getPrefs: async () => ({ prefs: { theme: 'dark', onboardingDone: true } }),
            setPrefs: async (patch) => ({ ok: true, prefs: patch }),
            getAuthStatus: async () => ({ authEnabled: false, authenticated: true, username: 'test' }),
            getBackendStatus: async () => ({ state: 'running' }),
            onPrefsChanged() {}, onBackendStateChange() {}, onWindowFocus() {}, onDeepLink() {}, rendererReady() {},
        };
    });
    const defaults = {
        '/api/sessions': [{ key: 'web:a', title: '会话', updatedAt: Date.now(), workspacePath: '/Users/test/project' }],
        '/api/workspace/summary': {
            exists: true, workspacePath: '/Users/test/project', fileCount: 2, directoryCount: 0,
            totalBytes: 240, truncated: false, scannedAt: Date.now(), recentFiles: [],
        },
        '/api/workspace/files': {
            path: '/Users/test/project', exists: true, isDirectory: true,
            files: [
                { name: 'meeting.md', isDirectory: false, size: 18, lastModified: Date.now() },
                { name: 'chart.png', isDirectory: false, size: 2048, lastModified: Date.now() },
            ],
        },
        '/api/workspace/content': { isText: true, size: 18, content: '# 会议纪要\n下周灰度' },
        [API + '/bases']: [
            { kbId: '项目资料', backend: 'local', documentCount: 3 },
            { kbId: '语义库', backend: 'vector', documentCount: 7 },
        ],
        [API + '/status']: { usable: true, storeConfigured: true, embeddingConfigured: true, vectorReady: true },
        [API + '/bases/项目资料/scopes']: { scopes: [{ scopeId: 'scope-1', name: '导入的文档' }] },
        [API + '/bases/语义库/scopes']: { scopes: [{ scopeId: 'scope-v', name: '导入的文档' }] },
        '/api/models': [], '/api/config/model': {}, '/api/config/agent': { workspace: '/Users/test/project' },
        '/api/subagents': [], '/api/security/approvals': [], '/api/channels': [], '/api/agents': { agents: [] },
    };
    await page.route('**/api/**', async (route) => {
        const request = route.request();
        const url = new URL(request.url());
        const path = decodeURIComponent(url.pathname);
        const call = { path, method: request.method(), body: request.postData() ? request.postDataJSON() : null };
        calls.push(call);
        const handler = custom[call.method + ' ' + path] ?? custom[path];
        if (typeof handler === 'function') return handler(route, call);
        const value = handler ?? defaults[path] ?? (call.method === 'GET' ? {} : { success: true });
        await route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify(value) });
    });
    await page.goto('/#workspace');
    await expect(page.locator('.ws-row[data-path="meeting.md"]')).toBeVisible();
    return calls;
}

test('工作空间右键菜单按个人/向量分组列出每个知识库', async ({ page }) => {
    await boot(page);
    await page.locator('.ws-row[data-path="meeting.md"]').click({ button: 'right' });
    const menu = page.locator('.popover');
    await expect(menu).toContainText('个人知识库 · 本机索引，不消耗模型额度');
    await expect(menu.locator('.menu-item', { hasText: '项目资料' })).toContainText('3 个文件');
    await expect(menu).toContainText('向量知识库 · 会调用向量化模型');
    await expect(menu.locator('.menu-item', { hasText: '语义库' })).toContainText('语义检索');
});

test('选中某个库后按该库的来源范围入库，正文取自工作区文件', async ({ page }) => {
    const calls = await boot(page, {
        ['POST ' + API + '/bases/项目资料/ingest']: { success: true, status: 'created', chunks: 2 },
    });
    await page.locator('.ws-row[data-path="meeting.md"]').click({ button: 'right' });
    await page.locator('.popover .menu-item', { hasText: '项目资料' }).click();
    await expect.poll(() => calls.some((call) => call.method === 'POST' && call.path.endsWith('/ingest'))).toBe(true);
    const ingest = calls.find((call) => call.method === 'POST' && call.path.endsWith('/ingest'));
    expect(ingest.path).toBe(API + '/bases/项目资料/ingest');
    expect(ingest.body.title).toBe('meeting');
    expect(ingest.body.text).toBe('# 会议纪要\n下周灰度');
    expect(ingest.body.source).toEqual({ kind: 'browser_file', scopeId: 'scope-1', relativePath: 'meeting.md' });
    await expect(page.locator('.toast-host')).toContainText('已存入「项目资料」');
});

test('非 Markdown/TXT 文件的库项禁用并说明原因', async ({ page }) => {
    await boot(page);
    await page.locator('.ws-row[data-path="chart.png"]').click({ button: 'right' });
    const menu = page.locator('.popover');
    await expect(menu.locator('.menu-item', { hasText: '项目资料' })).toBeDisabled();
    await expect(menu).toContainText('只支持 Markdown / TXT 文件');
});

test('向量库未就绪时库项禁用且标注需先配置', async ({ page }) => {
    await boot(page, {
        [API + '/status']: { usable: true, storeConfigured: false, embeddingConfigured: false, vectorReady: false },
    });
    await page.locator('.ws-row[data-path="meeting.md"]').click({ button: 'right' });
    const menu = page.locator('.popover');
    await expect(menu).toContainText('向量知识库 · 尚未配置，暂不可用');
    await expect(menu.locator('.menu-item', { hasText: '语义库' })).toBeDisabled();
    await expect(menu.locator('.menu-item', { hasText: '项目资料' })).toBeEnabled();
});

// ---------- Agent 活动 ----------

// 活动面板中的文件由历史执行事件恢复，不再经过工作空间树；这里只关心"能不能从这里存进库"。
async function bootChat(page) {
    const calls = [];
    await page.addInitScript(() => {
        localStorage.setItem('deskApiBase', location.origin);
        window.glaDOS = {
            platform: 'darwin',
            getPrefs: async () => ({ prefs: { theme: 'dark', onboardingDone: true } }),
            setPrefs: async (patch) => ({ ok: true, prefs: patch }),
            getAuthStatus: async () => ({ authEnabled: false, authenticated: true, username: 'test' }),
            getBackendStatus: async () => ({ state: 'running' }),
            onPrefsChanged() {}, onBackendStateChange() {}, onWindowFocus() {}, onDeepLink() {}, rendererReady() {},
        };
    });
    const activity = {
        activityId: 'file1', kind: 'tool', label: 'write_file', phase: 'start', status: 'RUNNING', timestamp: 1000,
        fileChange: { path: 'docs/login.md', op: 'write', before: '', after: 'export const login = true;', truncated: false },
    };
    const defaults = {
        '/api/sessions': [{ key: 'web:main', metadata: { title: '登录功能' } }],
        '/api/sessions/web:main': [
            { role: 'user', content: '添加登录功能', messageId: 'u1' },
            { role: 'assistant', content: '已添加登录页。', messageId: 'a1', executionEvents: [activity] },
        ],
        '/api/workspace/content': { isText: true, size: 26, content: 'export const login = true;' },
        '/api/workspace/summary': { exists: true, workspacePath: '/Users/test/project', fileCount: 1, directoryCount: 0, totalBytes: 26, truncated: false, scannedAt: Date.now(), recentFiles: [] },
        [API + '/bases']: [
            { kbId: '项目资料', backend: 'local', documentCount: 3 },
            { kbId: '语义库', backend: 'vector', documentCount: 7 },
        ],
        [API + '/status']: { usable: true, storeConfigured: true, embeddingConfigured: true, vectorReady: true },
        [API + '/bases/项目资料/scopes']: { scopes: [{ scopeId: 'scope-1', name: '导入的文档' }] },
        '/api/models': [{ name: 'demo', authorized: true }], '/api/config/model': { model: 'demo' },
        '/api/config/agent': { workspace: '/Users/test/project' },
        '/api/subagents': [], '/api/security/approvals': [], '/api/agents': { agents: [] }, '/api/channels': [],
    };
    await page.route('**/api/**', async (route) => {
        const request = route.request();
        const url = new URL(request.url());
        const path = decodeURIComponent(url.pathname);
        const call = { path, method: request.method(), body: request.postData() ? request.postDataJSON() : null };
        calls.push(call);
        const value = defaults[path] ?? (call.method === 'GET' ? {} : { success: true, status: 'created', chunks: 1 });
        await route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify(value) });
    });
    await page.goto('/#chat?session=web%3Amain');
    await expect(page.locator('.chat-sess')).toHaveCount(1);
    return calls;
}

test('Agent 活动的文件行用「更多操作」列库并入库', async ({ page }) => {
    const calls = await bootChat(page);
    const row = page.locator('[data-file-path="docs/login.md"]');
    await expect(row).toBeVisible();
    await row.locator('..').getByRole('button', { name: '更多操作：docs/login.md' }).click();
    const menu = page.locator('.popover');
    await expect(menu).toContainText('个人知识库 · 本机索引，不消耗模型额度');
    await expect(menu.locator('.menu-item', { hasText: '项目资料' })).toContainText('3 个文件');
    await menu.locator('.menu-item', { hasText: '项目资料' }).click();
    await expect.poll(() => calls.some((call) => call.method === 'POST' && call.path.endsWith('/ingest'))).toBe(true);
    const ingest = calls.find((call) => call.method === 'POST' && call.path.endsWith('/ingest'));
    expect(ingest.body.text).toBe('export const login = true;');
    expect(ingest.body.source.relativePath).toBe('docs/login.md');
});
