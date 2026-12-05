const { test, expect } = require('@playwright/test');

const cap = (page, kind) => page.locator(`[data-cap2="${kind}"]`);
const tool = (page, kind) => page.locator(`.chat-tool[data-tool="${kind}"]`);

async function start(page) {
    page.desktopErrors = [];
    page.on('pageerror', (error) => page.desktopErrors.push(error.message));
    const state = {
        model: { model: 'model-a', thinkingEnabled: true, thinkingLevel: 'low' },
        agent: { security: { approvalMode: 'MANUAL', auditAi: { enabled: false, model: 'model-a' } } },
        models: ['model-a', 'model-b'].map((name) => ({ name, model: name, provider: 'demo', authorized: true,
            supportsThinking: true, thinkingProtocol: 'reasoning_effort', thinkingLevels: ['low', 'high'], thinkingDefaultLevel: 'high', thinkingCanDisable: true })),
        calls: [], blocked: [], holdModel: false, failWrite: false, completedModelReads: 0,
        optimizeAvailable: true, optimizeText: '优化后的描述', optimizeWait: null, optimizeError: false,
    };
    await page.addInitScript(() => {
        localStorage.setItem('deskApiBase', location.origin);
        window.glaDOS = {
            platform: 'darwin',
            getPrefs: async () => ({ prefs: { theme: 'dark', onboardingDone: true, notifications: {} } }),
            getAuthStatus: async () => ({ authEnabled: false, authenticated: true, username: 'test' }),
            getBackendStatus: async () => ({ state: 'running' }),
            onPrefsChanged() {}, onBackendStateChange() {}, onWindowFocus() {}, onDeepLink() {}, rendererReady() {},
        };
    });
    await page.route('**/api/**', async (route) => {
        const req = route.request();
        const path = decodeURIComponent(new URL(req.url()).pathname);
        const method = req.method();
        const body = req.postData() ? req.postDataJSON() : null;
        state.calls.push({ path, method, body });
        let data = {};
        let status = 200;
        if (method === 'GET') {
            if (path === '/api/config/model') {
                data = structuredClone(state.model);
                if (state.holdModel) await new Promise((resolve) => state.blocked.push(resolve));
            } else if (path === '/api/prompt/optimize/status') data = { available: state.optimizeAvailable };
            else if (path === '/api/config/agent') data = state.agent;
            else if (path === '/api/models') data = state.models;
            else if (path === '/api/providers') data = [{ name: 'demo', displayName: 'Demo', apiKey: 'sk-****' }];
            else if (path === '/api/sessions' || path === '/api/security/approvals' || path === '/api/subagents') data = [];
            else if (path === '/api/agents') data = { agents: [] };
        } else if (path === '/api/prompt/optimize') {
            if (state.optimizeWait) await state.optimizeWait;
            if (state.optimizeError) { status = 503; data = { error: '优化服务不可用' }; }
            else data = { optimizedText: state.optimizeText };
        } else if (state.failWrite) {
            status = 500; data = { error: '保存失败' };
        } else if (path === '/api/config/model') {
            Object.assign(state.model, body); data = { success: true };
        } else if (path === '/api/config/agent') {
            if (body.security) Object.assign(state.agent.security, body.security);
            for (const field of ['model', 'thinkingEnabled', 'thinkingLevel']) {
                if (body[field] !== undefined) state.model[field] = body[field];
            }
            data = { success: true };
        } else if (path === '/api/config/share/import') {
            if (!state.models.some((model) => model.name === 'model-b')) {
                state.models.push({ ...state.models[0], name: 'model-b', model: 'model-b' });
            }
            state.model.model = 'model-b';
            state.model.thinkingEnabled = false;
            state.agent.security = { approvalMode: 'AUTO', auditAi: { enabled: true, model: 'model-b' } };
            data = { success: true };
        } else if (path.startsWith('/api/models/')) {
            const name = path.split('/').at(-1);
            if (method === 'DELETE') state.models = state.models.filter((model) => model.name !== name);
            else Object.assign(state.models.find((model) => model.name === name), body);
            data = { success: true };
        } else if (path === '/api/chat/stream') {
            return route.fulfill({ status: 200, contentType: 'text/event-stream', body: 'event: done\ndata: {}\n\n' });
        }
        await route.fulfill({ status, contentType: 'application/json', body: JSON.stringify(data) });
        if (method === 'GET' && path === '/api/config/model') state.completedModelReads++;
    });
    await page.goto('/#chat');
    await expect(tool(page, 'model')).toHaveText('model-a');
    await expect(tool(page, 'think')).toHaveText('思考 轻量');
    await expect(cap(page, 'model')).toContainText('model-a');
    return state;
}

async function go(page, id, params) {
    await page.evaluate(({ id, params }) => window.Desk.nav(id, params), { id, params });
}

async function send(page, state) {
    await page.getByRole('textbox', { name: '消息输入框' }).fill('检查当前使用的配置');
    await page.getByRole('button', { name: '发送', exact: true }).click();
    await expect.poll(() => state.calls.some((call) => call.path === '/api/chat/stream')).toBe(true);
    return state.calls.filter((call) => call.path === '/api/chat/stream').at(-1).body;
}

test.afterEach(async ({ page }) => expect(page.desktopErrors || []).toEqual([]));

test('顶部和输入框双向同步本轮工作空间范围，不写入全局配置', async ({ page }) => {
    const state = await start(page);
    await tool(page, 'approval').click();
    await page.getByRole('menuitemradio', { name: /允许读取工作空间外目录/ }).click();
    await expect(cap(page, 'approval')).toContainText('允许外部');
    await cap(page, 'approval').click();
    await expect(page.getByRole('menuitemradio', { name: /允许读取工作空间外目录/ })).toHaveAttribute('aria-checked', 'true');
    await page.getByRole('menuitemradio', { name: '仅工作空间' }).click();
    await expect(tool(page, 'approval')).not.toContainText('允许外部');
    await cap(page, 'approval').click();
    await page.getByRole('menuitemradio', { name: /允许读取工作空间外目录/ }).click();
    const request = await send(page, state);
    expect(request.securitySelection.fileAccess).toBe('HOST_ACCESSIBLE');
    expect(state.calls.filter(c => c.path === '/api/config/agent' && c.method === 'PUT')).toHaveLength(0);
    await go(page, 'tasks');
    await expect(cap(page, 'approval')).not.toContainText('允许外部');
    await go(page, 'chat');
    await expect(cap(page, 'approval')).toContainText('允许外部');
    await cap(page, 'approval').click();
    await page.getByRole('menuitemradio', { name: '工作空间范围跟随全局设置' }).click();
    await expect(cap(page, 'approval')).not.toContainText('允许外部');
});

test('输入框工具栏溢出时可向后和向前翻页', async ({ page }) => {
    await start(page);
    await page.locator('.chat-composer').evaluate(el => { el.style.width = '320px'; });
    const next = page.getByRole('button', { name: '显示后面的选项' });
    const prev = page.getByRole('button', { name: '显示前面的选项' });
    await expect(next).toBeVisible();
    await expect(prev).toBeHidden();
    await next.click();
    await expect(prev).toBeVisible();
    for (let i = 0; i < 10 && await next.isVisible(); i++) await next.click();
    await expect(tool(page, 'audit')).toBeInViewport();
    for (let i = 0; i < 10 && await prev.isVisible(); i++) await prev.click();
    await expect(prev).toBeHidden();
    await expect(next).toBeVisible();
    await expect(tool(page, 'model')).toBeVisible();
});

test('AI 优化描述先比较确认，再携带原文发送', async ({ page }) => {
    const state = await start(page);
    const input = page.getByRole('textbox', { name: '消息输入框' });
    await input.fill('原始需求');
    await page.getByRole('button', { name: 'AI 优化描述' }).click();
    const dialog = page.getByRole('dialog');
    await expect(dialog).toContainText('原始需求');
    await expect(dialog).toContainText('优化后的描述');
    await expect(page.getByRole('button', { name: '发送', exact: true })).toBeDisabled();
    await dialog.getByRole('button', { name: '使用优化后文案' }).click();
    await expect(input).toHaveValue('优化后的描述');
    await page.getByRole('button', { name: '发送', exact: true }).click();
    await expect.poll(() => state.calls.filter(c => c.path === '/api/chat/stream').length).toBe(1);
    const body = state.calls.find(c => c.path === '/api/chat/stream').body;
    expect(body.message).toBe('优化后的描述');
    expect(body.promptOriginal).toBe('原始需求');
    expect(body.promptOptimized).toBe(true);
});

test('优化取消保留原文，后续手动修改不会携带过期优化标记', async ({ page }) => {
    const state = await start(page);
    const input = page.getByRole('textbox', { name: '消息输入框' });
    await input.fill('原始需求');
    await page.getByRole('button', { name: 'AI 优化描述' }).click();
    await page.getByRole('dialog').getByRole('button', { name: '保留原文' }).click();
    await expect(input).toHaveValue('原始需求');
    await page.getByRole('button', { name: 'AI 优化描述' }).click();
    await page.getByRole('dialog').getByRole('button', { name: '使用优化后文案' }).click();
    await input.fill('手动修改');
    await page.getByRole('button', { name: '发送', exact: true }).click();
    await expect.poll(() => state.calls.filter(c => c.path === '/api/chat/stream').length).toBe(1);
    expect(state.calls.find(c => c.path === '/api/chat/stream').body.promptOptimized).toBeUndefined();
});

test('优化请求返回前修改草稿，迟到结果不能覆盖输入', async ({ page }) => {
    const state = await start(page);
    let release;
    state.optimizeWait = new Promise(resolve => { release = resolve; });
    const input = page.getByRole('textbox', { name: '消息输入框' });
    await input.fill('原始需求');
    await page.getByRole('button', { name: 'AI 优化描述' }).click();
    await expect.poll(() => state.calls.some(c => c.path === '/api/prompt/optimize' && c.method === 'POST')).toBe(true);
    await input.fill('新草稿');
    release();
    await expect(input).toHaveValue('新草稿');
    await expect(page.getByRole('dialog')).toHaveCount(0);
    await expect(page.getByRole('button', { name: '发送', exact: true })).toBeEnabled();
});

test('优化失败时保留原文并允许正常发送', async ({ page }) => {
    const state = await start(page);
    state.optimizeError = true;
    const input = page.getByRole('textbox', { name: '消息输入框' });
    await input.fill('原始需求');
    await page.getByRole('button', { name: 'AI 优化描述' }).click();
    await expect(page.locator('.toast-host')).toContainText('优化服务不可用');
    await expect(input).toHaveValue('原始需求');
    await page.getByRole('button', { name: '发送', exact: true }).click();
    await expect.poll(() => state.calls.some(c => c.path === '/api/chat/stream')).toBe(true);
    expect(state.calls.find(c => c.path === '/api/chat/stream').body.promptOptimized).toBeUndefined();
});

test('审批支持本轮工作空间范围并可恢复环境默认', async ({ page }) => {
    const state = await start(page);
    await tool(page, 'approval').click();
    await page.getByRole('menuitemradio', { name: /允许读取工作空间外目录/ }).click();
    await expect(tool(page, 'approval')).toContainText('允许外部');
    const request = await send(page, state);
    expect(request.securitySelection).toEqual({ fileAccess: 'HOST_ACCESSIBLE' });
    await tool(page, 'approval').click();
    await page.getByRole('menuitemradio', { name: '跟随全局审批设置' }).click();
    await expect(tool(page, 'approval')).not.toContainText('允许外部');
});

test('changing the default in settings immediately updates top bar and retained chat composer', async ({ page }) => {
    const state = await start(page);
    await go(page, 'settings', { tab: 'model' });
    await page.getByRole('button', { name: '默认模型', exact: true }).click();
    await page.getByRole('menuitemradio', { name: /^model-b/ }).click();
    // Assert before navigating away: no focus event, reload, or three-second navigation throttle.
    await expect(cap(page, 'model')).toContainText('model-b');
    await expect(tool(page, 'model')).toHaveText('model-b');
    await expect(tool(page, 'model')).not.toHaveClass(/\bon\b/);
    await go(page, 'chat');
    const request = await send(page, state);
    expect(request.modelSelection).toBeUndefined();
    expect(request.thinkingEnabled).toBe(true);
    expect(request.thinkingLevel).toBe('low');
});

test('approval and audit settings immediately refresh both surfaces, including model changes after enabling audit', async ({ page }) => {
    const state = await start(page);
    await go(page, 'settings', { tab: 'security' });
    await page.getByRole('radio', { name: /手动/ }).click();
    await expect(cap(page, 'approval')).toHaveAttribute('data-mode', 'MANUAL');
    await expect(cap(page, 'approval').locator('.capsule-value')).toHaveText('手动');
    await expect(tool(page, 'approval')).toHaveText('审批 手动');
    await expect(tool(page, 'approval')).not.toHaveClass(/\bon\b/);
    await page.getByRole('switch', { name: 'secAuditAi', exact: true }).check();
    await expect(cap(page, 'audit')).toHaveAttribute('data-tone', 'success');
    await expect(tool(page, 'audit')).toHaveText('审计 开');
    await page.getByRole('combobox', { name: '审计模型', exact: true }).selectOption('model-b');
    await expect(cap(page, 'audit')).toHaveAttribute('title', /model-b/);
    await expect(tool(page, 'audit')).toHaveAttribute('title', /model-b/);
    expect(state.agent.security.auditAi.model).toBe('model-b');
    await page.getByRole('switch', { name: 'secAuditAi', exact: true }).uncheck();
    await expect(cap(page, 'audit')).toHaveAttribute('data-tone', 'off');
    await expect(tool(page, 'audit')).toHaveText('审计 关');
});

test('thinking defaults and model capabilities refresh; sent requests use the displayed settings', async ({ page }) => {
    const state = await start(page);
    await page.evaluate(() => Desk.api.put('/api/config/model', { thinkingEnabled: false }));
    await expect(tool(page, 'think')).toHaveText('思考 关');
    await page.evaluate(() => Desk.api.put('/api/config/model', { thinkingEnabled: true, thinkingLevel: 'high' }));
    await expect(tool(page, 'think')).toHaveText('思考 深度');
    await page.evaluate(() => Desk.api.put('/api/models/model-a', { thinkingLevels: ['medium'], thinkingDefaultLevel: 'medium' }));
    await expect(tool(page, 'think')).toHaveText('思考 标准');
    const request = await send(page, state);
    expect(request.thinkingLevel).toBe('medium');
    expect(request.thinkingEnabled).toBe(true);
    await page.evaluate(() => Desk.api.put('/api/models/model-a', { supportsThinking: false }));
    await expect(tool(page, 'think')).toBeHidden();
});

test('per-turn choices keep global defaults accurate and can resume following settings', async ({ page }) => {
    const state = await start(page);
    await tool(page, 'model').click();
    await page.getByRole('menuitemradio', { name: /^model-b/ }).click();
    await expect(tool(page, 'model')).toHaveText('覆盖 · model-b');
    await expect(cap(page, 'model')).toContainText('model-a');
    await tool(page, 'approval').click();
    await page.getByRole('menuitemradio', { name: /^手动/ }).click();
    await expect(tool(page, 'approval')).toHaveText('审批 手动');
    await expect(cap(page, 'approval')).toHaveAttribute('data-mode', 'MANUAL');
    expect(state.calls.filter((call) => call.method !== 'GET')).toHaveLength(0);
    await page.evaluate(() => Desk.api.put('/api/config/agent', { security: { approvalMode: 'AUTO', auditAi: { enabled: true, model: 'model-a' } } }));
    await expect(cap(page, 'approval')).toHaveAttribute('data-mode', 'AUTO');
    await expect(tool(page, 'approval')).toHaveText('审批 手动');
    await expect(tool(page, 'audit')).toHaveText('审计 开');
    await tool(page, 'approval').click();
    await page.getByRole('menuitemradio', { name: '跟随全局审批设置' }).click();
    await expect(tool(page, 'approval')).toHaveText('审批 自动');
    await tool(page, 'model').click();
    await page.getByRole('menuitemradio', { name: '恢复默认模型' }).click();
    await expect(tool(page, 'model')).toHaveText('model-a');
    const request = await send(page, state);
    expect(request.modelSelection).toBeUndefined();
    expect(request.securitySelection).toBeUndefined();
});

test('deleting a locally selected model clears the invalid override; configuration import also refreshes all defaults', async ({ page }) => {
    await start(page);
    await tool(page, 'model').click();
    await page.getByRole('menuitemradio', { name: /^model-b/ }).click();
    await page.evaluate(() => Desk.api.del('/api/models/model-b'));
    await expect(tool(page, 'model')).toHaveText('model-a');
    await expect(tool(page, 'model')).not.toHaveClass(/\bon\b/);
    // Restore the model as an import would, then publish the successful import through the real API wrapper.
    await page.evaluate(() => Desk.api.post('/api/config/share/import', { confirm: true }));
    await expect(tool(page, 'approval')).toHaveText('审批 自动');
    await expect(tool(page, 'audit')).toHaveText('审计 开');
    await expect(cap(page, 'model')).toContainText('model-b');
    await expect(tool(page, 'model')).toHaveText('model-b');
    await expect(tool(page, 'think')).toHaveText('思考 关');
});

test('slow pre-save reads cannot revert freshly saved state', async ({ page }) => {
    const state = await start(page);
    state.holdModel = true;
    await page.evaluate(() => { Desk.bus.emit('focus', true); });
    await expect.poll(() => state.blocked.length).toBeGreaterThan(0);
    state.holdModel = false;
    await page.evaluate(() => Desk.api.put('/api/config/model', { model: 'model-b', thinkingLevel: 'high' }));
    await expect(tool(page, 'model')).toHaveText('model-b');
    await expect(cap(page, 'model')).toContainText('model-b');
    const completed = state.completedModelReads;
    state.blocked.forEach((release) => release());
    await expect.poll(() => state.completedModelReads).toBeGreaterThanOrEqual(completed + state.blocked.length);
    await page.evaluate(() => new Promise((resolve) => requestAnimationFrame(() => requestAnimationFrame(resolve))));
    await expect(tool(page, 'model')).toHaveText('model-b');
    await expect(tool(page, 'think')).toHaveText('思考 深度');
    await expect(cap(page, 'model')).toContainText('model-b');
});

test('a failed configuration save leaves the displayed and effective defaults intact', async ({ page }) => {
    const state = await start(page);
    state.failWrite = true;
    await go(page, 'settings', { tab: 'model' });
    await page.getByRole('button', { name: '默认模型', exact: true }).click();
    await page.getByRole('menuitemradio', { name: /^model-b/ }).click();
    await expect(page.getByRole('button', { name: '默认模型', exact: true })).toHaveText(/model-a/);
    await expect(cap(page, 'model')).toContainText('model-a');
    await expect(tool(page, 'model')).toHaveText('model-a');
});


test('top bar changes remain defaults and agent configuration changes refresh model and thinking too', async ({ page }) => {
    const state = await start(page);
    await cap(page, 'model').click();
    await page.getByRole('menuitemradio', { name: /^model-b/ }).click();
    await expect(tool(page, 'model')).toHaveText('model-b');
    await expect(tool(page, 'model')).not.toHaveClass(/\bon\b/);
    await cap(page, 'approval').click();
    await page.getByRole('menuitemradio', { name: /^自动\s/ }).click();
    await expect(tool(page, 'approval')).toHaveText('审批 自动');
    await expect(tool(page, 'approval')).not.toHaveClass(/\bon\b/);
    await page.evaluate(() => Desk.api.put('/api/config/agent', { model: 'model-a', thinkingEnabled: false }));
    await expect(cap(page, 'model')).toContainText('model-a');
    await expect(tool(page, 'model')).toHaveText('model-a');
    await expect(tool(page, 'think')).toHaveText('思考 关');
    const request = await send(page, state);
    expect(request.modelSelection).toBeUndefined();
    expect(request.securitySelection).toBeUndefined();
    expect(request.thinkingEnabled).toBe(false);
});


test('top and composer approval menus share Chinese labels, descriptions and full-auto confirmation', async ({ page }) => {
    await start(page);
    const modes = ['手动', '自动', '全自动'];
    await cap(page, 'approval').click();
    const top = await page.getByRole('menuitemradio').allTextContents();
    for (const label of modes) await expect(page.getByRole('menuitemradio', { name: new RegExp('^' + label + '\\s') })).toBeVisible();
    expect(top.join(' ')).not.toMatch(/MANUAL|SMART|FULL_AUTO|AUTO/);
    await page.keyboard.press('Escape');
    await tool(page, 'approval').click();
    expect((await page.getByRole('menuitemradio').allTextContents()).slice(0, modes.length)).toEqual(top.slice(0, modes.length));
    await page.keyboard.press('Escape');
    await cap(page, 'approval').click();
    await page.getByRole('menuitemradio', { name: /^全自动\s/ }).click();
    await expect(page.getByRole('dialog')).toContainText('切换到全自动模式');
    await page.getByRole('dialog').getByRole('button', { name: '切换到全自动模式', exact: true }).click();
    await expect(cap(page, 'approval').locator('.capsule-value')).toHaveText('全自动 · 允许外部');
    await expect(tool(page, 'approval')).toHaveText('审批 全自动 · 允许外部');
});
