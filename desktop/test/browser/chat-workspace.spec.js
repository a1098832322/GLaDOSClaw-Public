const { test, expect } = require('@playwright/test');

async function start(page, options = {}) {
    const prefs = { theme: 'dark', onboardingDone: true, notifications: {}, workspacePickerPath: '/Users/test/previous', defaultWorkspacePath: options.defaultWorkspacePath || '' };
    const state = { calls: [], created: [], prefs };
    await page.addInitScript(({ session }) => {
        localStorage.setItem('deskApiBase', location.origin);
        window.glaDOS = {
            platform: 'darwin',
            getPrefs: async () => ({ prefs: window.__prefs }),
            setPrefs: async (patch) => { window.__prefs = { ...window.__prefs, ...patch }; return { ok: true, prefs: window.__prefs }; },
            pickDirectory: async (defaultPath) => { window.__pickedDefaultPath = defaultPath || ''; return { ok: true, path: '/Users/test/project' }; },
            previewFile: async (payload) => { window.__previewPayload = payload; return { ok: true }; },
            getAuthStatus: async () => ({ authEnabled: false, authenticated: true, username: 'test' }),
            getBackendStatus: async () => ({ state: 'running' }),
            onPrefsChanged() {}, onBackendStateChange() {}, onWindowFocus() {}, onDeepLink() {}, rendererReady() {},
        };
        if (session) localStorage.setItem('desk.chat.session', session);
        window.__prefs = { theme: 'dark', onboardingDone: true, notifications: {}, workspacePickerPath: '/Users/test/previous', defaultWorkspacePath: '' };
    }, { session: options.session || '' });
    await page.addInitScript((defaultWorkspacePath) => { window.__prefs.defaultWorkspacePath = defaultWorkspacePath || ''; }, options.defaultWorkspacePath || '');
    await page.route('**/api/**', async (route) => {
        const request = route.request();
        const url = new URL(request.url());
        const uri = decodeURIComponent(url.pathname);
        state.calls.push({ uri, method: request.method(), search: url.search });
        const reply = (data, status = 200, headers = {}) => route.fulfill({ status, contentType: 'application/json', headers, body: JSON.stringify(data) });
        if (uri === '/api/sessions' && request.method() === 'GET') return reply(options.sessions || []);
        if (uri === '/api/sessions' && request.method() === 'POST') {
            const body = request.postDataJSON(); state.created.push(body);
            return reply({ key: body.sessionKey, workspacePath: body.workspacePath || '' });
        }
        if (uri.startsWith('/api/sessions/') && request.method() === 'GET') {
            const session = (options.sessions || []).find(item => item.key === decodeURIComponent(uri.slice('/api/sessions/'.length)));
            return reply(session && session.messageCount
                ? [{ role: 'user', content: session.firstMessage || '已有消息' }, { role: 'assistant', content: '完成' }]
                : []);
        }
        if (uri === '/api/config/agent') return reply({ workspace: '/Users/test/default' });
        if (uri === '/api/workspace/summary') return reply({
            exists: true, workspacePath: '/Users/test/project', fileCount: 128, directoryCount: 12,
            totalBytes: 4.8 * 1024 * 1024, truncated: false, scannedAt: 1761732000000,
            recentFiles: [{ path: 'desktop/renderer/js/pages/chat.js', size: 68000, lastModified: 1761731940000 }],
        });
        if (uri === '/api/workspace/files') return reply({ path: 'src', exists: true, isDirectory: true, files: [] });
        if (uri === '/api/models') return reply([{ name: 'demo', authorized: true }]);
        if (uri === '/api/config/model') return reply({ model: 'demo' });
        if (uri === '/api/channels' || uri === '/api/security/approvals' || uri === '/api/subagents') return reply([]);
        if (uri === '/api/agents') return reply({ agents: [] });
        if (uri === '/api/chat/stream') return route.fulfill({ status: 200, contentType: 'text/event-stream', body: 'data: [DONE]\n\n' });
        return reply({});
    });
    await page.goto('/#/chat');
    await expect(page.locator('.view.chat')).toBeVisible();
    return state;
}

test('desktop设置默认工作空间后，下次新建对话自动使用该目录', async ({ page }) => {
    const state = await start(page);
    await page.evaluate(() => Desk.nav('settings', { tab: 'appearance' }));
    await page.getByRole('button', { name: '选择文件夹', exact: true }).click();
    await expect.poll(() => page.evaluate(() => window.__prefs.defaultWorkspacePath)).toBe('/Users/test/project');
    await page.locator('.nav-item[data-page="chat"]').click();
    await page.getByRole('button', { name: '新对话', exact: true }).click();
    await expect(page.getByRole('button', { name: 'project', exact: true })).toBeVisible();
    expect(state.created).toEqual([]);
});

test('desktop多个未发送新对话都保留在左侧列表', async ({ page }) => {
    await start(page, { sessions: [{ key: 'web:existing', updated: 1000, firstMessage: '已有会话' }] });
    const ids = [];
    for (let i = 0; i < 3; i += 1) {
        await page.getByRole('button', { name: '新对话', exact: true }).click();
        ids.push(await page.locator('.chat-sess.active').getAttribute('data-session-id'));
    }
    expect(new Set(ids).size).toBe(3);
    await expect(page.locator('.chat-sess')).toHaveCount(4);
    for (const id of ids) await expect(page.locator(`.chat-sess[data-session-id="${id}"]`)).toBeVisible();
});

test('新建对话可在标题旁直接选择工作空间并随会话创建请求提交', async ({ page }) => {
    const state = await start(page);
    await expect(page.getByRole('button', { name: '默认工作空间', exact: true })).toBeVisible();
    await page.getByRole('button', { name: '默认工作空间', exact: true }).click();
    await expect.poll(() => page.evaluate(() => window.__pickedDefaultPath)).toBe('/Users/test/previous');
    await expect(page.locator('.modal-backdrop')).toHaveCount(0);
    await expect(page.locator('.chat-head-workspace')).toHaveText('project');
    await expect(page.locator('.chat-side button', { hasText: '工作空间' })).toHaveCount(0);

    await page.getByRole('textbox', { name: '消息输入框' }).fill('测试工作空间');
    await page.getByRole('button', { name: '发送', exact: true }).click();
    await expect.poll(() => state.created.length).toBeGreaterThan(0);
    expect(state.created[0].workspacePath).toBe('/Users/test/project');
    await expect(page.locator('button.chat-head-workspace')).toHaveCount(0);
    await expect(page.locator('.chat-head-workspace')).toHaveText('project');
});

test('已有会话头部显示工作空间，工作空间接口携带 sessionKey', async ({ page }) => {
    const state = await start(page, {
        sessions: [{ key: 'web:workspace', updated: 1000, firstMessage: 'workspace', messageCount: 2, metadata: { title: '项目', workspacePath: '/Users/test/project' } }],
    });
    await expect(page.locator('.chat-head-workspace')).toHaveText('project');
    await expect(page.locator('button.chat-head-workspace')).toHaveCount(0);
    await expect(page.locator('.chat-workspace-card')).toContainText('128');
    await expect(page.locator('.chat-workspace-card')).toContainText('4.8 MB');
    await expect(page.locator('.chat-workspace-card')).toContainText('desktop/renderer/js/pages/chat.js');
    await expect(page.locator('.chat-sess-updated')).toHaveText(/^更新于 \d{4}-\d{2}-\d{2} \d{2}:\d{2}:\d{2}$/);
    const workspaceToggle = page.locator('.chat-workspace-toggle');
    await expect(workspaceToggle).toHaveAttribute('aria-expanded', 'false');
    await expect(page.locator('.chat-workspace-recent-head')).toBeHidden();
    await workspaceToggle.click();
    await expect(workspaceToggle).toHaveAttribute('aria-expanded', 'true');
    await expect(page.locator('.chat-workspace-head')).toContainText('project');
    await expect(page.locator('.chat-workspace-path')).toHaveText('/Users/test/project');
    await expect(page.locator('.chat-workspace-metrics')).toContainText('128');
    await expect(page.locator('.chat-workspace-metrics')).toContainText('4.8 MB');
    await page.locator('.chat-workspace-file').click();
    await expect.poll(() => page.evaluate(() => window.__previewPayload && ({ kind: window.__previewPayload.kind, title: window.__previewPayload.title }))).toEqual({ kind: 'text', title: 'chat.js' });
    await expect.poll(() => state.calls.some((call) => call.uri === '/api/workspace/summary' && call.search.includes('sessionKey=web%3Aworkspace'))).toBe(true);
    await page.locator('.nav-item[data-page="workspace"]').click();
    await expect(page.locator('.view[data-page="workspace"]')).toBeVisible();
    await expect.poll(() => state.calls.some((call) => call.uri === '/api/workspace/files' && call.search.includes('sessionKey=web%3Aworkspace'))).toBe(true);
});

test('工作空间页按对话归并目录，并在选中后展示容量和文件详情', async ({ page }) => {
    const state = await start(page, {
        sessions: [
            { key: 'web:project-a', updated: 2000, firstMessage: '项目 A', metadata: { workspacePath: '/Users/test/project' } },
            { key: 'web:project-b', updated: 1000, firstMessage: '项目 B', metadata: { workspacePath: '/Users/test/project' } },
            { key: 'web:default', updated: 500, firstMessage: '默认项目' },
        ],
    });
    await page.locator('.nav-item[data-page="workspace"]').click();
    await expect(page.locator('.view[data-page="workspace"]')).toBeVisible();
    await expect(page.locator('.ws-workspace-item')).toHaveCount(2);
    await expect(page.locator('.ws-workspace-item').filter({ hasText: 'project' })).toContainText('2 个对话');
    await expect(page.locator('.ws-summary-metric').nth(0)).toContainText('4.8 MB');
    await expect(page.locator('.ws-summary-metric').nth(1)).toContainText('128');
    await expect.poll(() => state.calls.some((call) => call.uri === '/api/workspace/summary' && call.search.includes('sessionKey=web%3Aproject-a'))).toBe(true);
});
