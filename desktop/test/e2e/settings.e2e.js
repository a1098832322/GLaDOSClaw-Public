// 设置页核心子项验收（验收标准 4/11/13/15/17，DSK-05/08/09/12/15/17/34/35）：真实 Electron + 真实后端 jar。
// 一个隔离环境内顺序执行；外观偏好持久化用例会退出并用同一 userData 重启。
const test = require('node:test');
const assert = require('node:assert/strict');
const fs = require('fs');
const path = require('path');
const h = require('../support/harness');

const SHOT = (name) => `/tmp/settings-${name}.png`;
const PKG = require('../../package.json');

const ctx = { env: null, app: null, window: null, quitDone: false };


/** 轮询 evaluate（页面 CSP 禁止 unsafe-eval，Playwright 的 waitForFunction 在含正则/异步谓词时会失败） */
async function until(page, fn, arg, opts) {
    const timeout = (opts && opts.timeout) || 15000;
    const end = Date.now() + timeout;
    for (;;) {
        const v = await page.evaluate(fn, arg).catch(() => false);
        if (v) return v;
        if (Date.now() > end) throw new Error('until 超时：' + String(fn).slice(0, 160));
        await new Promise((r) => setTimeout(r, 120));
    }
}

async function openSection(id) {
    await ctx.window.evaluate((sid) => {
        if (Desk.currentPage === 'settings' && Desk.settings.activeId() === sid) Desk.settings.open(sid);
        else Desk.nav('settings', { tab: sid });
    }, id);
    await ctx.window.waitForSelector(`.settings-nav-item.active[data-section="${id}"]`);
    await ctx.window.waitForSelector('.settings-section');
}

async function api(method, p, body) {
    return ctx.window.evaluate(async ([m, path_, b]) => {
        try { return { ok: true, data: await Desk.api[m](path_, b) }; } catch (e) { return { ok: false, status: e.status, error: e.message }; }
    }, [method, p, body]);
}

async function launchLoggedIn() {
    const { app, window } = await h.launch(ctx.env);
    ctx.app = app; ctx.window = window;
    window.on('pageerror', (e) => { ctx.errors.push(String(e)); });
    await h.waitForView(window, 'login.html');
    await h.login(window, ctx.env);
    await until(window, () => Boolean(window.Desk && Desk.settings && Desk.state.prefs));
}

test.before(async () => {
    ctx.errors = [];
    ctx.env = await h.createEnv({ mockLlm: true });
    // 跳过首次启动引导（它会盖住整个界面）
    fs.writeFileSync(path.join(ctx.env.userData, 'preferences.json'), JSON.stringify({ onboardingDone: true }));
    await launchLoggedIn();
});

test.after(async () => {
    if (ctx.app && !ctx.quitDone) await h.quit(ctx.app);
    if (ctx.env) await h.cleanup(ctx.env);
});

test('设置页：全部子项保留并可通过原链接访问', async () => {
    await openSection('model');
    const ids = await ctx.window.$$eval('.settings-nav-item', (els) => els.map((e) => e.dataset.section));
    assert.equal(ids.includes('web-tools'), false, '网络工具应合并到网络菜单');
    for (const id of ['model', 'channel', 'network', 'members', 'token', 'appearance', 'shortcuts', 'about']) assert.ok(ids.includes(id), '缺少子项 ' + id);
    const mine = ids.filter((i) => ['model', 'channel', 'network', 'members', 'token', 'appearance', 'shortcuts', 'about'].includes(i));
    assert.equal(mine.length, 8);
    for (const id of mine) {
        await openSection(id);
        await until(ctx.window, () => !document.querySelector('.settings-section .spinner'), null, { timeout: 15000 });
        assert.equal(await ctx.window.locator('.settings-section .error-box').count(), 0, id + ' 渲染出错：' + await ctx.window.locator('.settings-section .error-box').allTextContents());
    }
    assert.deepEqual(ctx.errors, []);
});

test('设置首页：任务入口、分类导航、搜索和密码定位', async () => {
    const w = ctx.window;
    await w.evaluate(() => Desk.nav('settings', { tab: 'home' }));
    await w.waitForSelector('.settings-task-grid');
    assert.equal(await w.locator('.settings-task').count(), 7);
    await w.click('.settings-task[data-group="ai"]');
    await w.click('.settings-link[data-target="model"]');
    await w.waitForSelector('.settings-nav-item.active[data-section="model"]');
    await w.fill('.settings-search', '密码');
    await w.click('.settings-link[data-result="security"]');
    await w.waitForSelector('.modal-head:has-text("修改密码")');
    await w.keyboard.press('Escape');
    await w.waitForSelector('#secChangePassword');
    assert.equal(await w.locator('.settings-nav-item.active[data-section="security"]').count(), 1);
    await w.fill('.settings-search', '权限');
    await w.evaluate(() => Desk.nav('settings', { tab: 'security' }));
    await w.waitForSelector('#secChangePassword');
    assert.equal(await w.inputValue('.settings-search'), '');
    await openSection('environment');
    await w.waitForSelector('.set-env-groups');
    assert.equal(await w.locator('.set-env-groups > details[open]').count(), 0);
});

test('设置首页：最小窗口下导航与任务入口可见', async () => {
    const w = ctx.window;
    await w.setViewportSize({ width: 900, height: 600 });
    try {
        await w.evaluate(() => Desk.nav('settings', { tab: 'home' }));
        await w.waitForSelector('.settings-task-grid');
        assert.equal(await w.evaluate(() => document.documentElement.scrollWidth <= innerWidth), true);
        assert.equal(await w.locator('.settings-search').isVisible(), true);
        assert.equal(await w.locator('.settings-task[data-group="ai"]').isVisible(), true);
        await w.click('.settings-task[data-group="advanced"]');
        await w.click('.settings-link[data-target="environment"]');
        await w.waitForSelector('.set-env-groups');
        assert.equal(await w.evaluate(() => document.documentElement.scrollWidth <= innerWidth), true);
    } finally {
        await w.setViewportSize({ width: 1280, height: 800 });
    }
});

test('网络：方案 C 配置入口与代理弹窗渲染', async () => {
    const w = ctx.window;
    await openSection('network');
    await w.waitForSelector('[data-role="proxy-summary"]');
    assert.match(await w.textContent('[data-role="proxy-summary"]'), /未使用代理/);
    await w.click('[data-role="configure-proxy"]');
    await w.waitForSelector('.modal [data-role="proxy-mode"]');
    assert.equal(await w.inputValue('.modal [data-role="proxy-mode"]'), 'direct');
    assert.ok(await w.locator('.modal [data-role="proxy-host"]').count());
    assert.ok(await w.locator('.modal [data-role="proxy-no-proxy"]').count());
    await w.click('.modal .modal-foot .btn:first-child');
});

test('网络工具：搜索和抓取配置与后端同步，密钥不回显', async () => {
    const w = ctx.window;
    await openSection('network');
    await w.waitForSelector('[data-role="search-provider"]');
    const before = await api('get', '/api/web-tools');
    assert.equal(before.ok, true);
    assert.ok(await w.locator('[data-role="fetch-provider"]').count());
    assert.ok(await w.locator('[data-role="proxy-summary"]').count());
    await w.selectOption('[data-role="search-provider"]', 'brave');
    await w.fill('input[aria-label="Brave Search API Key"]', 'desktop-test-secret');
    await w.fill('input[aria-label="搜索结果数"]', '8');
    await w.click('[data-role="search-save"]');
    await until(w, () => document.querySelector('input[aria-label="Brave Search API Key"]')?.placeholder.includes('已配置'));
    const saved = await api('get', '/api/web-tools');
    assert.equal(saved.data.search.provider, 'brave');
    assert.equal(saved.data.search.maxResults, 8);
    assert.equal(JSON.stringify(saved.data).includes('desktop-test-secret'), false);
    assert.equal((await w.textContent('.settings-section')).includes('desktop-test-secret'), false);
    await w.uncheck('input[aria-label="仅允许公网地址"]');
    await w.click('[data-role="fetch-save"]');
    await until(w, () => document.querySelector('input[aria-label="仅允许公网地址"]')?.checked === false
        && !document.querySelector('[data-role="fetch-save"]')?.disabled);
    assert.equal((await api('get', '/api/web-tools')).data.fetch.allowOnlyPublicUrls, false);
    assert.equal((await api('put', '/api/web-tools/fetch', {
        provider: before.data.fetch.provider || before.data.fetch.effectiveProvider,
        allowOnlyPublicUrls: before.data.fetch.allowOnlyPublicUrls !== false, secrets: {}
    })).ok, true);
    assert.equal((await api('put', '/api/web-tools/search', {
        provider: before.data.search.provider || before.data.search.effectiveProvider,
        maxResults: before.data.search.maxResults || 5, secrets: {}, clearApiKey: true
    })).ok, true);
    await w.screenshot({ path: SHOT('web-tools') });
});

test('旧网络工具链接跳转到合并后的网络设置', async () => {
    const w = ctx.window;
    await w.evaluate(() => Desk.nav('settings', { tab: 'web-tools' }));
    await w.waitForSelector('.settings-nav-item.active[data-section="network"]');
    await w.waitForSelector('[data-role="search-provider"]');
    assert.match(await w.evaluate(() => location.hash), /tab=network/);
    assert.match(await w.evaluate(() => location.hash), /focus=web-tools/);
});

test('运行环境：展示运行时配置并拒绝不存在的路径', async () => {
    const w = ctx.window;
    await openSection('environment');
    await w.click('[data-group="runtime"] > summary');
    await w.waitForSelector('[data-role="node-path"]');
    assert.match(await w.textContent('[data-role="current-shell"]'), /当前命令执行：/);
    const original = await w.inputValue('[data-role="node-path"]');
    await w.fill('[data-role="node-path"]', path.join(ctx.env.userData, 'missing-node'));
    await w.click('[data-role="runtime-save"]');
    await until(w, () => document.querySelector('[data-role="runtime-status"]')?.textContent.includes('nodeExecutablePath'));
    const result = await api('get', '/api/config/agent');
    assert.equal(result.data.nodeExecutablePath || '', original);
});

test('运行环境：不展示 Web 控制台更新配置，也不提交更新字段', async () => {
    const w = ctx.window;
    await openSection('environment');
    const text = await w.textContent('.settings-section');
    for (const label of ['更新检测地址', '强制使用 HTTPS 更新源', '启动时自动检查更新', '允许无签名更新']) {
        assert.equal(text.includes(label), false, `不应展示 Web 更新配置：${label}`);
    }
    for (const label of ['更新检测地址', '强制使用 HTTPS 更新源', '启动时自动检查更新', '允许无签名更新']) {
        assert.equal(await w.locator(`[aria-label="${label}"]`).count(), 0, `不应存在 Web 更新控件：${label}`);
    }

    await w.click('[data-group="agent"] > summary');
    await w.waitForSelector('[aria-label="温度参数"]');
    const original = (await api('get', '/api/config/agent')).data;
    const nextTemperature = original.temperature === 0.4 ? 0.5 : 0.4;
    await w.evaluate(() => {
        window.__environmentAgentPuts = [];
        window.__environmentOriginalPut = Desk.api.put;
        Desk.api.put = async (path, body) => {
            if (path === '/api/config/agent') window.__environmentAgentPuts.push(body);
            return window.__environmentOriginalPut(path, body);
        };
    });
    try {
        await w.fill('[aria-label="温度参数"]', String(nextTemperature));
        await w.click('[data-role="runtime-save"]');
        await until(w, () => [...document.querySelectorAll('.toast')].some((el) => el.textContent.includes('运行环境已保存')));
        const puts = await w.evaluate(() => window.__environmentAgentPuts || []);
        assert.ok(puts.length > 0, '保存运行环境应提交配置');
        const forbidden = ['updateUrl', 'autoCheckEnabled', 'allowInsecureHttp', 'allowUnsignedUpdates'];
        for (const body of puts) for (const key of forbidden) assert.equal(Object.prototype.hasOwnProperty.call(body, key), false, `不应提交 Web 更新字段：${key}`);
    } finally {
        await w.evaluate(() => {
            Desk.api.put = window.__environmentOriginalPut;
            delete window.__environmentOriginalPut;
            delete window.__environmentAgentPuts;
        });
        await api('put', '/api/config/agent', { temperature: original.temperature });
    }
});

test('运行环境：共享配置双向同步并可刷新探测', async () => {
    const w = ctx.window;
    await openSection('environment');
    await w.click('[data-group="runtime"] > summary');
    await w.waitForSelector('[data-role="node-path"]');
    const original = (await api('get', '/api/config/agent')).data.nodeExecutablePath || '';
    const nodeDirectory = path.dirname(process.execPath);
    try {
        await w.fill('[data-role="node-path"]', nodeDirectory);
        await w.click('[data-role="runtime-save"]');
        const end = Date.now() + 15000;
        while (Date.now() < end && (await api('get', '/api/config/agent')).data.nodeExecutablePath !== nodeDirectory) {
            await new Promise((resolve) => setTimeout(resolve, 120));
        }
        assert.equal((await api('get', '/api/config/agent')).data.nodeExecutablePath, nodeDirectory);
        const checked = await api('post', '/api/config/runtime-check', { nodeExecutablePath: nodeDirectory, refreshShells: true });
        assert.equal(checked.ok, true);
        assert.equal(checked.data.node.available, true);
        assert.ok(Array.isArray(checked.data.shells));
        assert.equal((await api('put', '/api/config/agent', { nodeExecutablePath: original })).ok, true);
        await openSection('model');
        await openSection('environment');
        await w.click('[data-group="runtime"] > summary');
        await w.waitForSelector('[data-role="node-path"]');
        assert.equal(await w.inputValue('[data-role="node-path"]'), original);
    } finally {
        await api('put', '/api/config/agent', { nodeExecutablePath: original });
    }
});

test('运行环境：保存编辑字段时保留其他窗口的新配置', async () => {
    const w = ctx.window;
    await openSection('environment');
    await w.click('[data-group="agent"] > summary');
    await w.waitForSelector('[aria-label="温度参数"]');
    const original = (await api('get', '/api/config/agent')).data;
    const nextTemperature = original.temperature === 0.4 ? 0.5 : 0.4;
    try {
        assert.equal((await api('put', '/api/config/agent', { heartbeatEnabled: !original.heartbeatEnabled })).ok, true);
        await w.fill('[aria-label="温度参数"]', String(nextTemperature));
        await w.click('[data-role="runtime-save"]');
        await until(w, () => [...document.querySelectorAll('.toast')].some((el) => el.textContent.includes('运行环境已保存')));
        const current = (await api('get', '/api/config/agent')).data;
        assert.equal(current.temperature, nextTemperature);
        assert.equal(current.heartbeatEnabled, !original.heartbeatEnabled);
    } finally {
        await api('put', '/api/config/agent', { temperature: original.temperature, heartbeatEnabled: original.heartbeatEnabled });
    }
});

test('模型：提供商/模型增删改在隔离配置生效，API Key 不回显', async () => {
    const w = ctx.window;
    await openSection('model');
    await w.waitForSelector('[data-role="default-model"]');
    assert.ok((await w.textContent('[data-role="default-model"]')).includes('mock-model'));
    assert.ok(await w.locator('[data-provider="mock"]').count(), '应展示 mock 提供商');
    assert.equal((await w.textContent('[data-provider="mock"]')).includes('sk-mock'), false, '不应出现已保存的 Key');

    // 添加提供商
    await w.click('text=添加提供商 >> nth=0');
    await w.waitForSelector('.modal');
    await w.selectOption('.modal select', 'deepseek');
    assert.equal(await w.inputValue('.modal input[type="text"] >> nth=0'), 'deepseek');
    await w.fill('.modal input[type="password"]', 'sk-secret-1234567890');
    await w.click('.modal .btn-primary');
    await w.waitForSelector('[data-provider="deepseek"]');
    let r = await api('get', '/api/providers');
    const ds = r.data.find((p) => p.name === 'deepseek');
    assert.ok(ds && ds.authorized, '提供商应已授权');
    assert.equal(ds.apiBase, 'https://api.deepseek.com');
    assert.ok(!JSON.stringify(r.data).includes('sk-secret-1234567890'), '接口不得回显明文 Key');
    const dom = await w.evaluate(() => document.documentElement.outerHTML);
    assert.ok(!dom.includes('sk-secret-1234567890'), 'DOM 不得含明文 Key');

    // 编辑：改显示名，Key 留空保持不变
    await w.click('[data-provider="deepseek"] >> text=编辑');
    await w.waitForSelector('.modal');
    assert.equal(await w.inputValue('.modal input[type="password"]'), '', '编辑时 Key 输入框必须为空');
    await w.click('.modal summary');
    await w.fill('.modal .set-details input >> nth=0', '深度求索');
    await w.click('.modal .btn-primary');
    await until(w, () => document.querySelector('[data-provider="deepseek"]')?.textContent.includes('深度求索'));
    r = await api('get', '/api/providers');
    assert.equal(r.data.find((p) => p.name === 'deepseek').displayName, '深度求索');
    assert.ok(r.data.find((p) => p.name === 'deepseek').authorized, 'Key 仍保持配置');

    // 添加模型 → 设为默认 → 删除
    await w.click('[data-provider="deepseek"] >> text=添加模型');
    await w.waitForSelector('.modal');
    await w.fill('.modal input[type="text"] >> nth=0', 'deepseek-chat');
    await w.click('.modal .btn-primary');
    await w.waitForSelector('[data-model="deepseek-chat"]');
    r = await api('get', '/api/models');
    assert.ok(r.data.some((m) => m.name === 'deepseek-chat' && m.provider === 'deepseek'));

    await w.click('[data-model="deepseek-chat"] >> text=设为默认');
    await until(w, () => document.querySelector('[data-role="default-model"]')?.textContent.includes('deepseek-chat'));
    r = await api('get', '/api/config/model');
    assert.equal(r.data.model, 'deepseek-chat');
    // 切回 mock，才能删除 deepseek
    await w.click('[data-role="default-model"]');
    await w.click('[role="menuitemradio"] >> text=mock-model');
    await until(w, async () => (await Desk.api.get('/api/config/model')).model === 'mock-model');

    // 测试连通性（mock LLM）
    await w.click('[data-model="mock-model"] >> text=测试');
    await until(w, () => /连通正常|失败/.test(document.querySelector('[data-model="mock-model"] .set-probe')?.textContent || ''), null, { timeout: 30000 });

    await w.screenshot({ path: SHOT('model-tmp') });
    await w.click('[data-model="deepseek-chat"] >> [aria-label="删除模型 deepseek-chat"]');
    await w.click('.modal .btn-danger');
    await until(w, () => !document.querySelector('[data-model="deepseek-chat"]'));
    await w.click('[data-provider="deepseek"] >> [aria-label="删除提供商 deepseek"]');
    await w.click('.modal .btn-danger');
    await until(w, () => !document.querySelector('[data-provider="deepseek"]'));
    r = await api('get', '/api/providers');
    assert.ok(!r.data.some((p) => p.name === 'deepseek'));

    // 被引用的提供商不可删，后端原因要展示给用户
    await w.click('[data-provider="mock"] >> [aria-label="删除提供商 mock"]');
    await w.click('.modal .btn-danger');
    await w.waitForSelector('.toast.error');
    assert.ok(await w.locator('[data-provider="mock"]').count(), 'mock 提供商应仍存在');
});

test('模型 AI 推荐：独立应用可信能力，保留不确定项并标示来源链接', async () => {
    const w = ctx.window;
    await openSection('model');
    await w.waitForSelector('[data-provider="mock"]');
    await w.evaluate(() => {
        window._originalRecommendPost = Desk.api.post;
        window._recommendResult = {
            certain: false, supportsThinking: false, thinkingProtocol: 'none', thinkingLevels: [],
            thinkingDefaultLevel: '', thinkingDisableValue: '', maxContextSize: 131072,
            supportsVision: true, explanation: '思考参数证据不足',
            sources: [{ title: '官方文档', url: 'https://example.com/docs' }]
        };
        Desk.api.post = async (path, body) => path === '/api/models/thinking-recommend'
            ? window._recommendResult : window._originalRecommendPost(path, body);
    });
    try {
        await w.click('[data-provider="mock"] >> text=添加模型');
        await w.waitForSelector('.modal [data-role="model-recommend"]');
        await w.fill('.modal input[type="text"] >> nth=0', 'example-model');
        await w.evaluate(() => {
            document.querySelector('.modal [data-role="model-thinking"]').checked = true;
            document.querySelector('.modal [data-role="model-context"]').value = '4096';
        });
        await w.click('.modal [data-role="model-recommend"]');
        await w.waitForSelector('.modal [data-role="model-recommend-apply"]:not([hidden])');
        assert.match(await w.textContent('.modal .model-recommend'), /思考：无法确定/);
        assert.equal(await w.locator('.modal .model-recommend-sources a').evaluate(el => getComputedStyle(el).textDecorationLine), 'underline');
        assert.equal(await w.locator('.modal .model-recommend').evaluate(el => !!el.closest('details')), false);
        await w.click('.modal [data-role="model-recommend-apply"]');
        assert.equal(await w.inputValue('.modal [data-role="model-context"]'), '131072');
        assert.equal(await w.isChecked('.modal [data-role="model-vision"]'), true);
        assert.equal(await w.isChecked('.modal [data-role="model-thinking"]'), true);
        await w.screenshot({ path: SHOT('model-recommend') });
        await w.evaluate(() => { window._recommendResult = {
            certain: true, supportsThinking: false, thinkingProtocol: 'none', thinkingLevels: [],
            thinkingDefaultLevel: '', thinkingDisableValue: '', maxContextSize: null,
            supportsVision: null, explanation: '仅确认思考能力', sources: []
        }; });
        await w.fill('.modal input[type="text"] >> nth=0', 'another-model');
        assert.equal(await w.locator('.modal .model-recommend-sources a').count(), 0);
        await w.click('.modal [data-role="model-recommend"]');
        await w.waitForSelector('.modal [data-role="model-recommend-apply"]:not([hidden])');
        await w.click('.modal [data-role="model-recommend-apply"]');
        assert.equal(await w.inputValue('.modal [data-role="model-context"]'), '131072');
        assert.equal(await w.isChecked('.modal [data-role="model-vision"]'), true);
        assert.equal(await w.isChecked('.modal [data-role="model-thinking"]'), false);
        await w.click('.modal .modal-foot .btn:first-child');
    } finally {
        await w.evaluate(() => { Desk.api.post = window._originalRecommendPost; delete window._originalRecommendPost; delete window._recommendResult; });
    }
});

test('模型选择统一入口：排除纯图片和视频模型并保留多模态对话模型', async () => {
    const w = ctx.window;
    const priorAgent = (await api('get', '/api/config/agent')).data;
    const priorModel = (await api('get', '/api/config/model')).data;
    await w.evaluate(() => {
        window._originalModelsGet = Desk.api.get;
        Desk.api.get = async (path) => {
            const data = await window._originalModelsGet(path);
            return path === '/api/models' ? [...data,
                { name: 'only-image', model: 'only-image', provider: 'mock', type: 'image', supportsVision: true, authorized: true },
                { name: 'only-video', model: 'only-video', provider: 'mock', type: 'video', supportsVision: true, authorized: true },
                { name: 'chat-vision', model: 'chat-vision', provider: 'mock', type: 'multimodal', supportsVision: true, authorized: true }
            ] : data;
        };
    });
    try {
        await api('put', '/api/config/agent', { security: { auditAi: { enabled: false, model: '' } } });
        await api('put', '/api/config/model', { desktopModelRouting: { ...priorModel.desktopModelRouting, fallbackModels: ['mock-model'] } });
        await openSection('channel');
        await openSection('model');
        await w.waitForSelector('[aria-label="默认模型"]');
        await w.click('summary:has-text("其他模型配置")');
        await w.click('summary:has-text("对话模型自动路由")');
        for (const label of ['默认模型', '识图模型', '子代理模型', '路由模型', '安全审计模型']) {
            await w.click(`[aria-label="${label}"]`);
            await w.waitForSelector('[role="menuitemradio"]');
            const options = await w.locator('[role="menuitemradio"]').allTextContents();
            assert.ok(options.some(text => text.includes('chat-vision')), label + '应包含多模态聊天模型');
            assert.ok(!options.some(text => /only-image|only-video/.test(text)), label + '不得包含纯生图或视频模型');
            await w.keyboard.press('Escape');
        }
        await w.click('[aria-label="安全审计模型"]');
        await w.click('[role="menuitemradio"] >> text=mock-model');
        await until(w, async () => (await Desk.api.get('/api/config/agent')).security.auditAi.model === 'mock-model');
        assert.equal((await api('get', '/api/config/agent')).data.security.auditAi.enabled, false);
        await w.click('summary:has-text("其他模型配置")');
        await w.click('[data-row="embedding-model"] button');
        await w.waitForSelector('input[aria-label="向量化模型名称"]:visible');
        assert.equal(await w.evaluate(() => document.activeElement?.getAttribute('aria-label')), '向量化模型名称');
        await openSection('security');
        await w.waitForSelector('#secAuditModel');
        const auditOptions = await w.locator('#secAuditModel option').allTextContents();
        assert.ok(!auditOptions.some(text => /only-image|only-video/.test(text)));
    } finally {
        await api('put', '/api/config/agent', { security: { auditAi: priorAgent.security.auditAi } });
        await api('put', '/api/config/model', { desktopModelRouting: priorModel.desktopModelRouting });
        await w.evaluate(() => { Desk.api.get = window._originalModelsGet; delete window._originalModelsGet; });
    }
});

test('通道：渲染（无插件时为空态，有通道时可启停）', async () => {
    await openSection('channel');
    await until(ctx.window, () => !document.querySelector('.settings-section .spinner'));
    const txt = await ctx.window.textContent('.settings-section');
    assert.match(txt, /通道/);
    const list = await api('get', '/api/channels');
    assert.ok(list.ok);
    if (!list.data.length) assert.match(txt, /暂无可用通道/);
    else assert.ok(await ctx.window.locator('[data-channel]').count());
});

test('成员与权限：团队未启用时给出说明，可添加/删除成员', async () => {
    const w = ctx.window;
    await openSection('members');
    await w.waitForSelector('[aria-label="团队模式"]');
    assert.match(await w.textContent('.settings-section'), /未启用/);
    assert.equal(await w.isChecked('[aria-label="团队模式"]'), false);

    await w.click('text=添加成员 >> nth=0');
    await w.waitForSelector('.modal');
    await w.fill('.modal input[type="text"] >> nth=0', 'alice');
    await w.fill('.modal input[type="password"]', 'password-123');
    await w.click('.modal .btn-primary');
    await w.waitForSelector('[data-user="alice"]');
    let r = await api('get', '/api/team/config');
    assert.ok(r.data.users.some((u) => u.username === 'alice'));
    assert.ok(!JSON.stringify(r.data).includes('password-123'));

    // 过短密码被拦截并给出原因
    await w.click('text=添加成员 >> nth=0');
    await w.fill('.modal input[type="text"] >> nth=0', 'bob');
    await w.fill('.modal input[type="password"]', 'short');
    await w.click('.modal .btn-primary');
    await w.waitForSelector('.modal .set-inline-err:not([hidden])');
    await w.click('.modal-foot >> text=取消');

    await w.click('[data-user="alice"] >> [aria-label="删除成员 alice"]');
    await w.click('.modal .btn-danger');
    await until(w, () => !document.querySelector('[data-user="alice"]'));
    r = await api('get', '/api/team/config');
    assert.ok(!r.data.users.some((u) => u.username === 'alice'));
});

test('Token 用量：概览与表格渲染', async () => {
    const w = ctx.window;
    await openSection('token');
    await w.waitForSelector('[data-stat="total"]');
    for (const k of ['total', 'prompt', 'completion', 'calls']) assert.ok(await w.locator(`[data-stat="${k}"]`).count());
    await w.click('.tab:has-text("近 30 天")');
    await w.waitForSelector('[data-stat="total"]');
    const r = await api('get', '/api/token-stats');
    assert.ok(r.ok && typeof r.data.totalTokens === 'number');
});

test('外观：主题切换并持久化到 userData，重启后仍生效', async () => {
    const w = ctx.window;
    await openSection('appearance');
    await w.click('[data-role="theme"] [data-value="dark"]');
    await until(w, () => document.documentElement.dataset.theme === 'dark');
    await until(w, () => Desk.state.prefs.theme === 'dark');
    const file = path.join(ctx.env.userData, 'preferences.json');
    await ctx.app.evaluate(() => new Promise((r) => setTimeout(r, 200)));
    assert.equal(JSON.parse(fs.readFileSync(file, 'utf8')).theme, 'dark');
    const src = await ctx.app.evaluate(({ nativeTheme }) => nativeTheme.themeSource);
    assert.equal(src, 'dark', '主进程 nativeTheme 应同步');

    // 其它偏好：通知开关
    await w.click('[data-row="notif-busyIdle"] label.switch');
    await until(w, () => Desk.state.prefs.notifications.busyIdle === false);

    await h.quit(ctx.app);
    await launchLoggedIn();
    await until(ctx.window, () => document.documentElement.dataset.theme === 'dark');
    assert.equal(await ctx.window.evaluate(() => Desk.state.prefs.notifications.busyIdle), false);
    await openSection('appearance');
    assert.equal(await ctx.window.getAttribute('[data-role="theme"] [data-value="dark"]', 'aria-selected'), 'true');
    // 还原跟随系统 / 开启回复完成通知
    await ctx.window.click('[data-role="theme"] [data-value="system"]');
    await until(ctx.window, () => !document.documentElement.dataset.theme);
    await ctx.window.click('[data-row="notif-busyIdle"] label.switch');
});

test('外观：开机自启在开发模式给出不支持提示且开关回退', async () => {
    const w = ctx.window;
    await openSection('appearance');
    await w.click('[data-row="autoLaunch"] label.switch');
    await w.waitForSelector('[data-role="autolaunch-err"]:not([hidden])');
    assert.match(await w.textContent('[data-role="autolaunch-err"]'), /开发模式/);
    assert.equal(await w.isChecked('[data-row="autoLaunch"] input'), false);
    assert.equal(await w.evaluate(() => Desk.state.prefs.autoLaunch), false);
});

test('快捷键：录制新组合键、保存、恢复默认；占用时显示错误且旧键保持', async () => {
    const w = ctx.window;
    const mac = process.platform === 'darwin';
    const accelOf = (k) => (mac ? `Control+Alt+${k}` : `CommandOrControl+Alt+${k}`);
    await openSection('shortcuts');
    await w.waitForSelector('[data-role="shortcut-record"]');
    const defaultText = await w.textContent('[data-role="shortcut-record"]');
    assert.ok(mac ? defaultText.includes('⌘') && defaultText.includes('⇧') : /Ctrl.*Shift/.test(defaultText), '默认展示：' + defaultText);

    const registered = (a) => ctx.app.evaluate(({ globalShortcut }, acc) => globalShortcut.isRegistered(acc), a);
    const canRegister = await registered('CommandOrControl+Shift+G');

    // 无修饰键 → 不接受
    await w.click('[data-role="shortcut-record"]');
    await w.keyboard.press('KeyK');
    assert.match(await w.textContent('[data-role="shortcut-live"]'), /修饰键/);
    // Esc 取消
    await w.keyboard.press('Escape');
    assert.equal(await w.evaluate(() => Desk.state.prefs.shortcut), 'CommandOrControl+Shift+G');

    // 录制 Ctrl+Alt+K
    await w.click('[data-role="shortcut-record"]');
    await w.keyboard.press('Control+Alt+KeyK');
    const want = accelOf('K');
    if (canRegister) {
        await until(w, (a) => Desk.state.prefs.shortcut === a, want);
        assert.equal(await registered(want), true, '新快捷键应已注册');
        assert.equal(await registered('CommandOrControl+Shift+G'), false, '旧快捷键应注销');
        // 恢复默认
        await w.click('[data-role="shortcut-reset"]');
        await until(w, () => Desk.state.prefs.shortcut === 'CommandOrControl+Shift+G');
        assert.equal(await registered('CommandOrControl+Shift+G'), true);

        // 被占用：先让主进程占住 Ctrl+Alt+J，再录制同一组合
        const taken = accelOf('J');
        await ctx.app.evaluate(({ globalShortcut }, acc) => globalShortcut.register(acc, () => {}), taken);
        await w.click('[data-role="shortcut-record"]');
        await w.keyboard.press('Control+Alt+KeyJ');
        await w.waitForSelector('[data-role="shortcut-err"]:not([hidden])');
        assert.match(await w.textContent('[data-role="shortcut-err"]'), /无法使用/);
        assert.equal(await w.evaluate(() => Desk.state.prefs.shortcut), 'CommandOrControl+Shift+G', '旧键保持');
        assert.equal(await registered('CommandOrControl+Shift+G'), true);
        await ctx.app.evaluate(({ globalShortcut }, acc) => globalShortcut.unregister(acc), taken);
    } else {
        // Linux/CI 无法注册全局快捷键：必须显示错误提示
        await w.waitForSelector('[data-role="shortcut-err"]:not([hidden])');
        assert.match(await w.textContent('[data-role="shortcut-err"]'), /无法使用/);
    }
    // 应用内快捷键列表
    assert.equal(await w.locator('.settings-section kbd').count() >= 5 + 2, true);
});

test('关于：本地字体加载及许可离线读取', async () => {
    const w = ctx.window;
    await openSection('about');
    const fontInfo = await w.evaluate(async () => {
        await document.fonts.ready;
        return { family: getComputedStyle(document.body).fontFamily,
            loaded: [...document.fonts].filter(font => font.status === 'loaded').map(font => font.family) };
    });
    assert.ok(fontInfo.family.startsWith('"HarmonyOS Sans SC"'));
    assert.ok(fontInfo.loaded.includes('HarmonyOS Sans SC'));
    await w.getByRole('tab', { name: '帮助与反馈', exact: true }).click();
    await w.locator('[data-role="font-license"]').click();
    await w.getByRole('dialog').getByText('HarmonyOS Sans Fonts License Agreement', { exact: false }).waitFor();
    assert.match(await w.textContent('[role="dialog"] .set-font-license'), /Copyright 2021 Huawei Device Co., Ltd./);
    await w.screenshot({ path: SHOT('font-license') });
    await w.getByRole('dialog').getByRole('button', { name: '关闭', exact: true }).click();
    assert.deepEqual(ctx.errors, []);
});

test('关于：版本信息、应用整体更新（开发模式 unavailable）', async () => {
    const w = ctx.window;
    await openSection('about');
    await w.getByRole('tab', { name: '版本与更新', exact: true }).click();
    await w.locator('[data-role="app-info"] [data-k="version"]').filter({ hasText: '_build_' }).waitFor();
    const info = await w.evaluate(() => window.glaDOS.getAppInfo());
    const backend = await w.evaluate(() => Desk.api.get('/api/feedback/version'));
    const platform = { win32: 'win', darwin: 'mac', linux: 'linux' }[info.platform] || info.platform;
    assert.equal(await w.textContent('[data-k="version"]'), `v${backend.version.replace(/^v/i, '')}_build_${info.electron}/${info.chrome}_${platform}_${info.arch}`);
    assert.equal(await w.locator('#brandVersion').getAttribute('aria-label'), '应用版本 v' + PKG.version);
    assert.equal(await w.locator('[data-role="app-info"] .set-row').count(), 2);
    assert.equal(await w.locator('#nav > [data-page="knowledge"] + [data-page="settings"] + .nav-spacer').count(), 1);

    await w.waitForSelector('[data-role="shell-update-status"][data-status="unavailable"]');
    assert.match(await w.textContent('.settings-section'), /开发模式不检查应用更新/);
    const text = await w.textContent('.settings-section');
    assert.match(text, /作为一个版本统一更新/);
    assert.doesNotMatch(text, /后端服务更新|壳更新|相互独立/);

    // 更新服务器地址保存
    await w.fill('[data-role="update-url"]', 'https://updates.example.com/glados/');
    await w.click('[data-role="update-url-save"]');
    await until(w, () => Desk.state.prefs.updateServerUrl === 'https://updates.example.com/glados/');
    await w.fill('[data-role="update-url"]', 'not-a-url');
    await w.click('[data-role="update-url-save"]');
    assert.equal(await w.evaluate(() => Desk.state.prefs.updateServerUrl), 'https://updates.example.com/glados/', '非法地址不保存');
    await w.fill('[data-role="update-url"]', '');
    await w.click('[data-role="update-url-save"]');
    await until(w, () => Desk.state.prefs.updateServerUrl === '');

    assert.equal(await w.locator('[data-role="backend-check"]').count(), 0, '桌面不再提供单独升级后端的入口');
});

test('关于：日志视图能读到后端与客户端日志', async () => {
    const w = ctx.window;
    await openSection('about');
    await w.click('[data-role="about-tabs"] [data-value="logs"]');
    await until(w, () => {
        const t = document.querySelector('[data-role="log-view"]')?.textContent || '';
        return t.length > 20 && !t.includes('暂无日志');
    }, null, { timeout: 15000 });
    const meta = await w.textContent('[data-role="log-meta"]');
    assert.match(meta, /\.log/);
    await w.click('[data-role="log-kind"] [data-value="shell"]');
    await until(w, () => /shell\.log/.test(document.querySelector('[data-role="log-meta"]')?.textContent || ''));
    await until(w, () => (document.querySelector('[data-role="log-view"]')?.textContent || '').length > 10);
    await w.click('[data-role="log-refresh"]');
    assert.ok(await w.locator('[data-role="log-reveal"]').count());
    assert.ok(await w.locator('[data-role="log-copy"]').count());
});

test('关于：帮助——用户手册应用内渲染，问题反馈可提交', async () => {
    const w = ctx.window;
    await w.evaluate(() => {
        const originalGet = Desk.api.get;
        Desk.api.get = async (path) => {
            if (path === '/api/feedback') return [
                { id: 'public-1', title: '公开问题', reporter: 'tester', version: 'desktop 3.0.2-beta.6', isPublic: true, status: 'replied', createdAt: 1700000000000, replies: [{ author: '管理员', content: '已处理', createdAt: 1700000001000 }] },
                { id: 'private-1', title: '我的问题', reporter: 'tester', version: 'desktop 3.0.2-beta.6', isPublic: false, status: 'open', createdAt: 1700000002000, replies: [] },
            ];
            if (path === '/api/feedback/private-1') return { id: 'private-1', title: '我的问题', reporter: 'tester', version: 'desktop 3.0.2-beta.6', isPublic: false, status: 'open', createdAt: 1700000002000, content: '详情内容', replies: [] };
            return originalGet(path);
        };
    });
    await openSection('about');
    await w.click('[data-role="about-tabs"] [data-value="help"]');
    await w.click('[data-role="open-guide"]');
    await until(w, () => Boolean(document.querySelector('.modal .set-guide h1, .modal .set-guide h2, .modal .set-guide .error-box')), null, { timeout: 15000 });
    assert.equal(await w.locator('.modal .set-guide .error-box').count(), 0, '用户手册应渲染成功');
    await w.screenshot({ path: SHOT('about-guide') });
    await w.click('.modal-foot >> text=关闭');

    await w.fill('[data-role="fb-title"]', '测试反馈');
    await w.fill('[data-role="fb-content"]', '这是 e2e 提交的反馈内容');
    await w.click('[data-role="fb-submit"]');
    await w.locator('.toast.success').filter({ hasText: '反馈已提交' }).waitFor();
    assert.equal(await w.inputValue('[data-role="fb-title"]'), '', '提交后清空表单');
    await w.locator('[data-role="fb-my-list"] [aria-label="查看反馈 我的问题"]').click();
    await w.locator('.modal').filter({ hasText: '详情内容' }).waitFor();
    await w.click('.modal-foot >> text=关闭');
    assert.equal(await w.locator('[data-role="fb-public-list"] [aria-label="查看反馈 公开问题"]').count(), 1);
    assert.equal(await w.locator('[data-role="fb-my-list"] [aria-label="查看反馈 我的问题"]').count(), 1);
    await w.click('[data-role="fb-public-refresh"]');
    await w.locator('[data-role="fb-public-list"] [aria-label="查看反馈 公开问题"]').waitFor();
    // 空内容被拦截
    await w.click('[data-role="fb-submit"]');
    await w.waitForSelector('.settings-section .set-inline-err:not([hidden])');
});

test('截图：各子项亮/暗色', async () => {
    const w = ctx.window;
    for (const theme of ['light', 'dark']) {
        await w.evaluate((t) => { Desk.theme.apply(t); }, theme);
        for (const id of ['model', 'channel', 'members', 'token', 'appearance', 'shortcuts', 'about']) {
            await openSection(id);
            await until(w, () => !document.querySelector('.settings-section .spinner'), null, { timeout: 15000 });
            await w.waitForTimeout(300);
            await w.screenshot({ path: SHOT(`${id}-${theme}`) });
        }
    }
    await w.evaluate(() => Desk.theme.apply('system'));
});

test('关闭窗口：默认最小化到托盘（进程保留），改为完全退出后关窗即退出', async () => {
    const w = ctx.window;
    await openSection('appearance');
    assert.equal(await w.evaluate(() => Desk.state.prefs.closeToTray), true);
    const trayOk = await ctx.app.evaluate(() => {
        // 托盘在无图形环境下可能创建失败；此时 close 会走退出分支，不属于本用例断言范围
        return process.platform === 'darwin' || process.platform === 'win32' || Boolean(process.env.DISPLAY);
    });
    if (trayOk) {
        await ctx.app.evaluate(({ BrowserWindow }) => BrowserWindow.getAllWindows()[0].close());
        await new Promise((r) => setTimeout(r, 600));
        const vis = await ctx.app.evaluate(({ BrowserWindow }) => { const b = BrowserWindow.getAllWindows()[0]; return b ? b.isVisible() : null; });
        assert.equal(vis, false, '默认关窗应隐藏而不是退出');
        await ctx.app.evaluate(({ BrowserWindow }) => BrowserWindow.getAllWindows()[0].show());
    }
    // 改为完全退出
    await w.click('[data-row="closeToTray"] label.switch');
    await until(w, () => Desk.state.prefs.closeToTray === false);
    assert.match(await w.textContent('[data-row="closeToTray"]'), /完全退出/);
    const closed = ctx.app.waitForEvent('close', { timeout: 30000 });
    await ctx.app.evaluate(({ BrowserWindow }) => BrowserWindow.getAllWindows()[0].close());
    await closed;
    ctx.quitDone = true;
    assert.equal(fs.existsSync(path.join(ctx.env.userData, 'preferences.json')), true);
    assert.equal(JSON.parse(fs.readFileSync(path.join(ctx.env.userData, 'preferences.json'), 'utf8')).closeToTray, false);
});
