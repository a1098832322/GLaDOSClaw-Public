const { test, expect } = require('@playwright/test');

async function start(page) {
    const state = {
        calls: [], errors: [], failSave: false, slowDetails: null,
        agents: [
            { id: 'security', name: '安全专家', description: '权限与风险审查', status: 'idle', model: 'model-a', provider: 'demo', tags: ['安全'], systemPrompt: '审查权限问题', allowedTools: ['read_file'], availableForIdentityChat: true, queueSize: 1 },
            { id: 'inactive', name: '停用专家', description: '历史专家', status: 'offline', model: 'model-b', provider: 'demo', tags: ['文档'], systemPrompt: '历史身份', allowedTools: [], availableForIdentityChat: false, queueSize: 0 },
        ],
    };
    page.on('pageerror', error => state.errors.push(error.message));
    await page.addInitScript(() => {
        localStorage.setItem('deskApiBase', location.origin);
        window.glaDOS = {
            platform: 'darwin', getPrefs: async () => ({ prefs: { theme: 'dark', onboardingDone: true, notifications: {} } }),
            getAuthStatus: async () => ({ authEnabled: false, authenticated: true, username: 'test' }),
            getBackendStatus: async () => ({ state: 'running' }), onPrefsChanged() {}, onBackendStateChange() {},
            onWindowFocus() {}, onDeepLink() {}, rendererReady() {},
        };
    });
    await page.route('**/api/**', async route => {
        const req = route.request();
        const u = new URL(req.url());
        const path = decodeURIComponent(u.pathname);
        const method = req.method();
        const body = req.postData() ? req.postDataJSON() : null;
        state.calls.push({ path, method, body, query: u.searchParams.toString() });
        let data = {}, status = 200;
        const match = path.match(/^\/api\/agents\/([^/]+)(?:\/(.*))?$/);
        if (path === '/api/agents' && method === 'GET') data = { agents: state.agents };
        else if (path === '/api/agents' && method === 'POST') {
            if (state.failSave) { status = 400; data = { error: '名称重复' }; }
            else { data = { ...body, id: 'new-expert', status: 'idle', availableForIdentityChat: true, allowedTools: [] }; state.agents.push(data); }
        } else if (match) {
            const agent = state.agents.find(a => a.id === match[1]);
            if (!agent) { status = 404; data = { error: '专家不存在' }; }
            else if (!match[2] && method === 'GET') { if (state.slowDetails && match[1] === 'security') await state.slowDetails; data = { ...agent }; }
            else if (!match[2] && method === 'PUT') { Object.assign(agent, body); data = agent; }
            else if (!match[2] && method === 'DELETE') { state.agents = state.agents.filter(a => a.id !== agent.id); data = { success: true }; }
            else if (match[2] === 'conversation') data = { pendingCount: 1, history: [{ direction: 'in', content: '之前的队列消息', timestamp: Date.now() }] };
            else if (match[2] === 'queue') data = { messages: [{ content: '等待处理' }] };
            else if (match[2] === 'message') data = { success: true };
            else if (match[2] === 'online' || match[2] === 'offline') { agent.status = match[2] === 'online' ? 'idle' : 'offline'; agent.availableForIdentityChat = match[2] === 'online'; data = { success: true }; }
        } else if (path === '/api/models') data = [{ name: 'model-a', provider: 'demo' }, { name: 'model-b', provider: 'other' }];
        else if (path === '/api/providers') data = [{ name: 'demo', authorized: true }, { name: 'other', authorized: true }];
        else if (path === '/api/expert-sessions') data = { sessionKey: 'web:expert', expertName: '安全专家', created: false };
        else if (path === '/api/sessions') data = [{ key: 'web:expert', firstMessage: '专家会话', metadata: { expertId: 'security', expertNameSnapshot: '安全专家', conversationGroup: 'expert_team' } }];
        else if (path === '/api/sessions/web:expert') data = [];
        else if (path === '/api/workspace/files') data = { exists: true, path: '/tmp/expert', files: [{ name: '报告.md', type: 'file', size: 100 }] };
        else if (path === '/api/security/approvals' || path === '/api/subagents') data = [];
        return route.fulfill({ status, contentType: 'application/json', body: JSON.stringify(data) });
    });
    await page.goto('/#experts');
    await expect(page.getByRole('heading', { name: '专家团' })).toBeVisible();
    await expect(page.getByRole('region', { name: '专家详情' })).toContainText('审查权限问题');
    await expect(page.getByRole('region', { name: '专家详情' })).not.toContainText('null');
    page.expertState = state;
    return state;
}
test.afterEach(async ({ page }) => expect(page.expertState?.errors || []).toEqual([]));

test('专家列表搜索、筛选与详情展示，停用专家不能进入对话', async ({ page }) => {
    await start(page);
    await expect(page.getByRole('option', { name: /安全专家/ })).toBeVisible();
    await expect(page.getByRole('region', { name: '专家详情' })).toContainText('read_file');
    await page.getByRole('searchbox', { name: '搜索专家' }).fill('文档');
    await expect(page.getByRole('option', { name: /安全专家/ })).toHaveCount(0);
    await page.getByRole('option', { name: /停用专家/ }).click();
    await expect(page.getByRole('button', { name: '与专家对话' })).toBeDisabled();
    await page.getByRole('searchbox', { name: '搜索专家' }).clear();
    await page.getByRole('combobox', { name: '专家状态筛选' }).selectOption('available');
    await expect(page.getByRole('option', { name: /停用专家/ })).toHaveCount(0);
});

test('创建专家校验、失败保留表单、按提供商筛选模型', async ({ page }) => {
    const state = await start(page);
    await page.getByRole('button', { name: '创建专家' }).click();
    const dialog = page.getByRole('dialog');
    await dialog.getByRole('button', { name: '保存专家' }).click();
    await expect(dialog.getByRole('alert')).toContainText('名称');
    await dialog.getByRole('textbox', { name: '名称' }).fill('测试专家');
    await dialog.getByRole('combobox', { name: '提供商' }).selectOption('demo');
    await expect(dialog.getByRole('combobox', { name: '模型' }).locator('option')).toHaveCount(2);
    await dialog.getByRole('combobox', { name: '模型' }).selectOption('model-a');
    await dialog.getByRole('textbox', { name: '身份提示词' }).fill('测试身份');
    await dialog.getByRole('textbox', { name: '标签' }).fill('测试，安全');
    state.failSave = true;
    await dialog.getByRole('button', { name: '保存专家' }).click();
    await expect(dialog.getByRole('alert')).toContainText('名称重复');
    await expect(dialog.getByRole('textbox', { name: '身份提示词' })).toHaveValue('测试身份');
    state.failSave = false;
    await dialog.getByRole('button', { name: '保存专家' }).click();
    await expect(dialog).toHaveCount(0);
    await expect(page.getByRole('region', { name: '专家详情' })).toContainText('测试专家');
    const sent = state.calls.filter(c => c.path === '/api/agents' && c.method === 'POST').at(-1).body;
    expect(sent.tags).toEqual(['测试', '安全']);
    expect(sent.allowedTools).toBeUndefined();
});

test('编辑专家不覆盖工具权限，专家会话使用后端恢复接口', async ({ page }) => {
    const state = await start(page);
    await page.getByRole('button', { name: '编辑', exact: true }).click();
    const dialog = page.getByRole('dialog');
    await dialog.getByRole('textbox', { name: '描述' }).fill('更新后的职责');
    await dialog.getByRole('button', { name: '保存专家' }).click();
    await expect(page.getByRole('region', { name: '专家详情' })).toContainText('更新后的职责');
    expect(state.calls.find(c => c.path === '/api/agents/security' && c.method === 'PUT').body.allowedTools).toBeUndefined();
    await page.getByRole('button', { name: '与专家对话' }).click();
    await expect(page.locator('section[data-page="chat"]')).toBeVisible();
    expect(state.calls.find(c => c.path === '/api/expert-sessions').body).toEqual({ expertId: 'security', resume: true, source: 'expert_card' });
});

test('产出与队列消息走各自的接口', async ({ page }) => {
    const state = await start(page);
    await page.getByRole('button', { name: '查看产出' }).click();
    await expect(page.getByRole('dialog')).toContainText('报告.md');
    await page.getByRole('dialog').getByRole('button', { name: '在文件管理器中打开' }).click();
    await expect.poll(() => state.calls.some(c => c.path === '/api/workspace/open')).toBe(true);
    await page.getByRole('dialog').getByRole('button', { name: '关闭' }).click();
    await page.getByRole('button', { name: '队列消息' }).click();
    const dialog = page.getByRole('dialog');
    await expect(dialog).toContainText('之前的队列消息');
    await expect(dialog).toContainText('待处理 1 条');
    await dialog.getByRole('textbox', { name: '队列消息内容' }).fill('请审查这个问题');
    await dialog.getByRole('button', { name: '发送', exact: true }).click();
    await expect.poll(() => state.calls.some(c => c.path === '/api/agents/security/message')).toBe(true);
    expect(state.calls.find(c => c.path === '/api/agents/security/message').body).toEqual({ message: '请审查这个问题' });
});

test('启用、停用与删除需使用独立接口并刷新列表', async ({ page }) => {
    const state = await start(page);
    await page.getByRole('option', { name: /停用专家/ }).click();
    await page.getByRole('button', { name: '专家更多操作' }).click();
    await page.getByRole('menuitemradio', { name: '启用专家' }).click();
    await expect(page.getByRole('button', { name: '与专家对话' })).toBeEnabled();
    await page.getByRole('button', { name: '专家更多操作' }).click();
    await page.getByRole('menuitemradio', { name: '删除专家' }).click();
    await page.getByRole('dialog').getByRole('button', { name: '删除', exact: true }).click();
    await expect(page.getByRole('option', { name: /停用专家/ })).toHaveCount(0);
    expect(state.calls.some(c => c.path === '/api/agents/inactive/online' && c.method === 'PUT')).toBe(true);
    expect(state.calls.some(c => c.path === '/api/agents/inactive' && c.method === 'DELETE')).toBe(true);
});

test('迟到的详情响应不能覆盖当前选择', async ({ page }) => {
    const state = await start(page);
    let release;
    state.slowDetails = new Promise(resolve => { release = resolve; });
    await page.getByRole('option', { name: /安全专家/ }).click();
    await page.getByRole('option', { name: /停用专家/ }).click();
    await expect(page.getByRole('region', { name: '专家详情' })).toContainText('历史身份');
    release();
    await expect(page.getByRole('region', { name: '专家详情' })).toContainText('历史身份');
});

test('桌面和窄窗口布局不溢出，主要操作可见', async ({ page }) => {
    await start(page);
    await page.screenshot({ path: '/tmp/glados-experts-desktop.png' });
    await page.setViewportSize({ width: 640, height: 800 });
    await expect(page.getByRole('heading', { name: '专家团' })).toBeVisible();
    await expect(page.getByRole('button', { name: '创建专家' })).toBeVisible();
    await expect(page.getByRole('option', { name: /安全专家/ })).toBeVisible();
    expect(await page.locator('.experts-page').evaluate(el => el.scrollWidth <= el.clientWidth)).toBe(true);
    await page.screenshot({ path: '/tmp/glados-experts-narrow.png' });
});
