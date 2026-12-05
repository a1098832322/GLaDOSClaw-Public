// 顶栏运行胶囊（DSK-29 / 验收标准 7）+ 首次启动引导（DSK-06）：真实 Electron + 真实后端 jar。
// 截图输出到 /tmp/extras-*.png 供人工查看。
const test = require('node:test');
const assert = require('node:assert/strict');
const h = require('../support/harness');
const { startMockLlm } = require('../support/mock-llm');

const SHOT = (name) => `/tmp/extras-${name}.png`;

async function waitFor(fn, timeout = 15000, step = 150) {
    const end = Date.now() + timeout;
    for (;;) {
        const v = await fn();
        if (v) return v;
        if (Date.now() > end) throw new Error('waitFor 超时');
        await new Promise((r) => setTimeout(r, step));
    }
}

async function withApp(opts, fn) {
    const env = await h.createEnv(opts);
    let ctx = null;
    try {
        ctx = await h.launch(env);
        const { window } = ctx;
        window.on('pageerror', (e) => console.log('[pageerror]', e.message));
        await h.waitForView(window, 'login.html');
        await h.login(window, env);
        await window.waitForSelector('#capsules .cap2-cap');
        await fn({ env, ...ctx });
    } finally {
        if (ctx) await h.quit(ctx.app);
        await h.cleanup(env);
    }
}

const cap = (window, id) => window.locator(`[data-cap2="${id}"]`);
const capText = async (window, id) => (await cap(window, id).textContent()).replace(/\s+/g, ' ').trim();
const apiGet = (window, p) => window.evaluate((path) => Desk.api.get(path), p);
const settle = (ms = 450) => new Promise((r) => setTimeout(r, ms)); // 等主题过渡/弹层淡入结束，截图才是稳态
const setTheme = async (window, t) => { await window.evaluate((x) => Desk.theme.apply(x), t); await settle(); };

/** 引导遮罩出现后点「稍后再说」 */
async function skipOnboarding(window) {
    await window.waitForSelector('#cap2Onboarding');
    await window.click('#cap2Onboarding .cap2ob-foot .btn');
    await window.waitForSelector('#cap2Onboarding', { state: 'detached' });
}

test('胶囊：渲染/模型切换/审批切换/事件驱动/审计/窄窗口/后端降级', async () => {
    await withApp({ mockLlm: true }, async ({ env, app, window }) => {
        // ---- 引导（已有可用模型：第三步直接「已就绪」，可直接完成） ----
        await window.waitForSelector('#cap2Onboarding');
        await window.waitForSelector('[data-ob-step="3"][data-model="mock-model"]');
        assert.equal(await window.getAttribute('[data-ob-step="1"]', 'data-status'), 'done');
        assert.equal(await window.getAttribute('[data-ob-step="2"]', 'data-status'), 'done');
        assert.match(await window.textContent('[data-ob-step="3"]'), /已检测到可用模型：mock-model/);
        assert.equal(await window.locator('#cap2ObKey').count(), 0, '已有模型时不应出现配置表单');
        await settle(); await window.screenshot({ path: SHOT('onboarding-ready-light') });
        await setTheme(window, 'dark');
        await settle(); await window.screenshot({ path: SHOT('onboarding-ready-dark') });
        await setTheme(window, 'light');
        await window.click('[data-ob="probe"]');
        await waitFor(async () => /连接正常/.test(await window.textContent('[data-ob="probe-result"]')), 30000);
        await window.click('[data-ob="finish"]');
        await window.waitForSelector('#cap2Onboarding', { state: 'detached' });
        assert.equal(await window.evaluate(() => Desk.state.prefs.onboardingDone), true);
        assert.equal((await window.evaluate(() => window.glaDOS.getPrefs())).prefs.onboardingDone, true, '主进程偏好已持久化');

        // ---- 渲染 ----
        assert.match(await capText(window, 'busy'), /空闲/);
        assert.match(await capText(window, 'model'), /模型\s*mock-model/);
        assert.match(await capText(window, 'approval'), /审批\s*智能/);
        assert.match(await capText(window, 'tasks'), /任务\s*0/);
        assert.equal(await cap(window, 'audit').getAttribute('data-tone'), 'off', '默认审计未开启=灰');
        for (const id of ['busy', 'model', 'approval', 'tasks', 'audit']) {
            assert.ok(await cap(window, id).getAttribute('title'), `${id} 胶囊有 tooltip`);
            assert.ok(await cap(window, id).getAttribute('aria-label'), `${id} 胶囊有无障碍标签`);
        }
        // 胶囊在 no-drag 区，无阴影、发丝线边框
        const style = await window.evaluate(() => {
            const c = document.querySelector('[data-cap2="model"]');
            const cs = getComputedStyle(c);
            return { drag: getComputedStyle(document.getElementById('capsules')).webkitAppRegion, shadow: cs.boxShadow, border: cs.borderTopWidth };
        });
        assert.equal(style.drag, 'no-drag');
        assert.equal(style.shadow, 'none');
        assert.equal(style.border, '1px');
        await settle(); await window.screenshot({ path: SHOT('capsules-light'), clip: { x: 0, y: 0, width: 1280, height: 120 } });
        await setTheme(window, 'dark');
        await settle(); await window.screenshot({ path: SHOT('capsules-dark'), clip: { x: 0, y: 0, width: 1280, height: 120 } });
        await setTheme(window, 'light');

        // ---- 模型切换（全局默认=新对话默认模型） ----
        await window.evaluate(() => Desk.api.post('/api/models', { name: 'mock-model-2', provider: 'mock', model: 'mock-model-2', description: '第二个' }));
        await window.evaluate(() => {
            window.__ev = [];
            window.__puts = 0;
            Desk.bus.on('model:changed', (p) => window.__ev.push(['model', p.name]));
            Desk.bus.on('approval:changed', (p) => window.__ev.push(['approval', p.mode]));
            const put = Desk.api.put;
            Desk.api.put = (...a) => { window.__puts++; return put(...a); };
        });
        await cap(window, 'model').click();
        await window.waitForSelector('.popover .menu-item');
        const items = await window.locator('.popover .menu-item').allInnerTexts();
        assert.ok(items.some((t) => t.includes('mock-model-2')), items.join('|'));
        assert.equal(await window.locator('.popover .menu-item[aria-checked="true"]').count(), 1);
        await settle(); await window.screenshot({ path: SHOT('menu-model-light') });
        await setTheme(window, 'dark');
        await settle(); await window.screenshot({ path: SHOT('menu-model-dark') });
        await setTheme(window, 'light');
        await window.click('.popover .menu-item:has-text("mock-model-2")');
        await waitFor(async () => /mock-model-2/.test(await capText(window, 'model')));
        assert.equal((await apiGet(window, '/api/config/model')).model, 'mock-model-2', '写入全局默认模型');
        assert.deepEqual(await window.evaluate(() => window.__ev), [['model', 'mock-model-2']]);
        assert.equal(await window.evaluate(() => window.__puts), 1);
        // 对话页的本轮模型覆盖不改变顶栏或后端的全局默认。
        await window.click('.chat-tool[data-tool="model"]');
        await window.getByRole('menuitemradio', { name: /^mock-model(?:\s|$)/ }).click();
        assert.match(await window.textContent('.chat-tool[data-tool="model"]'), /mock-model/);
        assert.match(await capText(window, 'model'), /mock-model-2/);
        assert.equal(await window.evaluate(() => window.__puts), 1, '本轮覆盖不得写入全局配置');
        assert.equal((await apiGet(window, '/api/config/model')).model, 'mock-model-2');
        await window.evaluate(() => Desk.capsules.refresh());
        await waitFor(async () => /mock-model-2/.test(await capText(window, 'model')));

        // ---- 审批切换 ----
        await window.evaluate(() => { window.__puts = 0; window.__ev = []; });
        await cap(window, 'approval').click();
        await window.waitForSelector('.popover .menu-item');
        const modes = await window.locator('.popover .menu-item').allInnerTexts();
        assert.ok(modes.length >= 4);
        assert.deepEqual(modes.slice(0, 4).map((text) => text.trim().split(/\s+/)[0]), ['手动', '智能', '自动', '全自动']);
        assert.ok(modes.slice(0, 4).every((t) => /\S+\s+\S+/.test(t.replace(/\n/g, ' '))), '每档带一句话说明');
        await settle(); await window.screenshot({ path: SHOT('menu-approval-light') });
        await setTheme(window, 'dark');
        await settle(); await window.screenshot({ path: SHOT('menu-approval-dark') });
        await setTheme(window, 'light');
        await window.click('.popover .menu-item:has-text("手动")');
        await waitFor(async () => /手动/.test(await capText(window, 'approval')));
        assert.equal((await apiGet(window, '/api/config/agent')).security.approvalMode, 'MANUAL');
        assert.deepEqual(await window.evaluate(() => window.__ev), [['approval', 'MANUAL']]);

        // FULL_AUTO：二次确认，取消则不变
        await cap(window, 'approval').click();
        await window.click('.popover .menu-item:has-text("全自动")');
        await window.waitForSelector('.modal-backdrop .btn-danger');
        await settle(); await window.screenshot({ path: SHOT('confirm-fullauto-light') });
        await setTheme(window, 'dark');
        await settle(); await window.screenshot({ path: SHOT('confirm-fullauto-dark') });
        await setTheme(window, 'light');
        await window.click('.modal-foot .btn:not(.btn-danger)');
        await window.waitForSelector('.modal-backdrop', { state: 'detached' });
        assert.match(await capText(window, 'approval'), /手动/);
        assert.equal((await apiGet(window, '/api/config/agent')).security.approvalMode, 'MANUAL');
        // 确认则切换并 emit
        await cap(window, 'approval').click();
        await window.click('.popover .menu-item:has-text("全自动")');
        await window.click('.modal-foot .btn-danger');
        await waitFor(async () => /全自动/.test(await capText(window, 'approval')));
        assert.equal((await apiGet(window, '/api/config/agent')).security.approvalMode, 'FULL_AUTO');
        assert.ok(await cap(window, 'approval').evaluate((e) => e.classList.contains('danger')));
        // 外部事件只同步显示
        const putsBefore = await window.evaluate(() => window.__puts);
        await window.evaluate(() => Desk.bus.emit('approval:changed', { mode: 'SMART' }));
        await waitFor(async () => /智能/.test(await capText(window, 'approval')));
        assert.equal(await window.evaluate(() => window.__puts), putsBefore, '收到事件不得再写后端');
        assert.equal((await apiGet(window, '/api/config/agent')).security.approvalMode, 'FULL_AUTO');
        // 刷新后回到后端真实值，再还原为 SMART（真实写入）
        await window.evaluate(() => Desk.capsules.refresh());
        await waitFor(async () => /全自动/.test(await capText(window, 'approval')));
        await cap(window, 'approval').click();
        await window.click('.popover .menu-item:has-text("智能")');
        await waitFor(async () => (await apiGet(window, '/api/config/agent')).security.approvalMode === 'SMART');

        // ---- 事件驱动：忙碌 / 任务数 ----
        await window.evaluate(() => Desk.bus.emit('agent:busy', true));
        assert.match(await capText(window, 'busy'), /忙碌/);
        assert.ok(await window.locator('[data-cap2="busy"] .dot.busy').count());
        await window.evaluate(() => Desk.bus.emit('agent:busy', false));
        assert.match(await capText(window, 'busy'), /空闲/);
        await window.evaluate(() => Desk.bus.emit('tasks:count', { running: 3, queued: 2, total: 9 }));
        assert.match(await capText(window, 'tasks'), /任务\s*3/);
        assert.match(await cap(window, 'tasks').getAttribute('title'), /排队 2/);
        await window.evaluate(() => Desk.bus.emit('agent:busy', true));
        await settle(); await window.screenshot({ path: SHOT('capsules-busy-light'), clip: { x: 0, y: 0, width: 1280, height: 120 } });
        await window.evaluate(() => Desk.bus.emit('agent:busy', false));
        await cap(window, 'tasks').click();
        await waitFor(async () => (await window.evaluate(() => location.hash)).startsWith('#/tasks'));
        await window.evaluate(() => Desk.bus.emit('tasks:count', { running: 0, queued: 0, total: 0 }));

        // ---- 审计：开启→绿；待审批→橙 + 数量；点击跳设置·安全 ----
        await window.evaluate(() => Desk.api.put('/api/config/agent', { security: { auditAi: { enabled: true, model: 'mock-model' } } }));
        await window.evaluate(() => Desk.capsules.refresh());
        await waitFor(async () => (await cap(window, 'audit').getAttribute('data-tone')) === 'success');
        await window.evaluate(() => { Desk.security = { pendingApprovals: async () => [{ id: 'a' }, { id: 'b' }] }; return Desk.capsules.refresh(); });
        await waitFor(async () => (await cap(window, 'audit').getAttribute('data-tone')) === 'warning');
        assert.match(await capText(window, 'audit'), /2/);
        await settle(); await window.screenshot({ path: SHOT('capsules-audit-pending-light'), clip: { x: 0, y: 0, width: 1280, height: 120 } });
        await window.evaluate(() => { delete Desk.security; });
        await cap(window, 'audit').click();
        await waitFor(async () => /#\/settings\?tab=security/.test(await window.evaluate(() => location.hash)));
        // 还原审计关闭，避免影响后续
        await window.evaluate(() => Desk.api.put('/api/config/agent', { security: { auditAi: { enabled: false, model: 'mock-model' } } }));

        // ---- 窄窗口：不溢出标题栏 ----
        const measure = () => window.evaluate(() => {
            const tb = document.querySelector('.titlebar').getBoundingClientRect();
            const cs = getComputedStyle(document.querySelector('.titlebar'));
            const caps = document.getElementById('capsules');
            const r = caps.getBoundingClientRect();
            const limit = tb.right - parseFloat(cs.paddingRight);
            const kids = [...caps.querySelectorAll('.cap2-cap')].map((k) => { const kr = k.getBoundingClientRect(); return { right: kr.right, hidden: kr.width === 0 }; });
            return { w: window.innerWidth, capsRight: r.right, limit, clipped: caps.scrollWidth - caps.clientWidth, kidsOverflow: kids.some((k) => k.right > r.right + 0.5), titleOverflow: document.querySelector('.titlebar').scrollWidth - document.querySelector('.titlebar').clientWidth };
        });
        await app.evaluate(({ BrowserWindow }) => BrowserWindow.getAllWindows()[0].setMinimumSize(420, 400));
        const results = [];
        for (const width of [1280, 1000, 960, 760, 640, 520]) {
            await app.evaluate(({ BrowserWindow }, w) => { const win = BrowserWindow.getAllWindows()[0]; win.setSize(w, 700); }, width);
            await waitFor(async () => (await window.evaluate(() => window.innerWidth)) === width, 5000).catch(() => {});
            await new Promise((r) => setTimeout(r, 200));
            const m = await measure();
            results.push(m);
            assert.ok(m.capsRight <= m.limit + 0.5, `宽 ${m.w}：胶囊右缘 ${m.capsRight} 超出标题栏可用边界 ${m.limit}`);
            assert.ok(m.clipped <= 1, `宽 ${m.w}：胶囊被裁切 ${m.clipped}px`);
            assert.ok(!m.kidsOverflow, `宽 ${m.w}：子胶囊溢出`);
            assert.ok(m.titleOverflow <= 0, `宽 ${m.w}：标题栏出现横向滚动`);
            if ([960, 640].includes(width)) await window.screenshot({ path: SHOT(`capsules-w${width}`), clip: { x: 0, y: 0, width, height: 120 } });
        }
        await app.evaluate(({ BrowserWindow }) => BrowserWindow.getAllWindows()[0].setSize(1280, 820));
        await waitFor(async () => (await window.evaluate(() => window.innerWidth)) === 1280, 5000).catch(() => {});

        // ---- 后端不可达：降级而非报错 ----
        await window.evaluate(() => Desk.bus.emit('backend', { state: 'stopped', reason: 'crashed' }));
        // app.js 的 Desk.state.backend 由壳维护；这里模拟状态更新
        await window.evaluate(() => { Desk.state.backend = { state: 'stopped' }; Desk.bus.emit('backend', Desk.state.backend); });
        assert.match(await capText(window, 'busy'), /离线/);
        assert.match(await capText(window, 'model'), /—/);
        assert.match(await capText(window, 'approval'), /—/);
        await settle(); await window.screenshot({ path: SHOT('capsules-offline-light'), clip: { x: 0, y: 0, width: 1280, height: 120 } });
        await window.evaluate(() => { Desk.state.backend = { state: 'running' }; Desk.bus.emit('backend', Desk.state.backend); });
        await waitFor(async () => /mock-model/.test(await capText(window, 'model')) && /空闲/.test(await capText(window, 'busy')));
        // 请求失败（后端在线但接口报错）也只降级
        await window.evaluate(() => {
            window.__get = Desk.api.get;
            Desk.api.get = () => Promise.reject(new Desk.api.ApiError('boom', { network: true }));
            return Desk.capsules.refresh();
        });
        assert.match(await capText(window, 'model'), /—/);
        assert.equal(await cap(window, 'audit').getAttribute('data-tone'), 'error');
        await window.evaluate(() => { Desk.api.get = window.__get; return Desk.capsules.refresh(); });
        await waitFor(async () => /mock-model/.test(await capText(window, 'model')));
    });
});

test('胶囊：无可用模型显示「未配置」，点击跳设置·模型', async () => {
    await withApp({}, async ({ window }) => {
        await skipOnboarding(window);
        await waitFor(async () => /未配置/.test(await capText(window, 'model')));
        assert.equal(await cap(window, 'model').getAttribute('data-configured'), 'false');
        await cap(window, 'model').click();
        await waitFor(async () => /#\/settings\?tab=model/.test(await window.evaluate(() => location.hash)));
        assert.equal(await window.locator('.popover').count(), 0);
    });
});

test('引导：无模型 → 三步 → 填表保存 → /api/models 出现新模型、onboardingDone=true、胶囊同步', async () => {
    const mock = await startMockLlm();
    try {
        await withApp({}, async ({ window }) => {
            await window.waitForSelector('#cap2Onboarding');
            await window.waitForSelector('#cap2ObKey');
            assert.equal(await window.getAttribute('[data-ob-step="1"]', 'data-status'), 'done');
            assert.equal(await window.getAttribute('[data-ob-step="2"]', 'data-status'), 'done');
            assert.match(await window.textContent('[data-ob-step="2"] .cap2ob-step-note'), /后端/);
            assert.equal(await window.getAttribute('[data-ob-step="3"]', 'data-status'), 'active');
            assert.equal(await window.evaluate(() => Desk.state.prefs.onboardingDone), false);
            await settle(); await window.screenshot({ path: SHOT('onboarding-form-light') });
            await setTheme(window, 'dark');
            await settle(); await window.screenshot({ path: SHOT('onboarding-form-dark') });
            await setTheme(window, 'light');

            // 校验：空表单不提交
            await window.selectOption('#cap2ObProvider', 'custom');
            await window.click('[data-ob="save"]');
            await window.waitForSelector('#cap2Onboarding .error-box');
            assert.equal((await apiGet(window, '/api/models')).length, 0);
            await settle(); await window.screenshot({ path: SHOT('onboarding-form-error-light') });

            // 自定义 OpenAI 兼容（指向本地 Mock）
            await window.fill('#cap2ObBase', mock.apiBase);
            await window.fill('#cap2ObKey', 'sk-secret-onboarding');
            await window.fill('#cap2ObModel', 'mock-onboard');
            const logs = [];
            window.on('console', (m) => logs.push(m.text()));
            await window.click('[data-ob="save"]');
            await window.waitForSelector('[data-ob="finish"]');
            assert.equal(await window.locator('#cap2ObKey').count(), 0, 'API Key 输入框保存后已移除');
            assert.ok(!(await window.content()).includes('sk-secret-onboarding'), 'API Key 不应出现在 DOM');
            assert.ok(!logs.some((l) => l.includes('sk-secret-onboarding')), 'API Key 不得写入日志');
            const models = await apiGet(window, '/api/models');
            assert.ok(models.some((m) => m.name === 'mock-onboard' && m.provider === 'custom' && m.authorized === true), JSON.stringify(models));
            assert.equal((await apiGet(window, '/api/config/model')).model, 'mock-onboard');
            const providers = await apiGet(window, '/api/providers');
            const custom = providers.find((p) => p.name === 'custom');
            assert.ok(custom && !JSON.stringify(custom).includes('sk-secret-onboarding'), '后端回显的 Key 已脱敏');
            await settle(); await window.screenshot({ path: SHOT('onboarding-saved-light') });

            await window.click('[data-ob="probe"]');
            await waitFor(async () => /连接正常|连接失败|测试失败/.test(await window.textContent('[data-ob="probe-result"]')), 30000);
            assert.match(await window.textContent('[data-ob="probe-result"]'), /连接正常/);
            await settle(); await window.screenshot({ path: SHOT('onboarding-probed-dark-pre') });

            await window.click('[data-ob="finish"]');
            await window.waitForSelector('#cap2Onboarding', { state: 'detached' });
            assert.equal(await window.evaluate(() => Desk.state.prefs.onboardingDone), true);
            assert.equal((await window.evaluate(() => window.glaDOS.getPrefs())).prefs.onboardingDone, true);
            await waitFor(async () => /mock-onboard/.test(await capText(window, 'model')));
            // 再次触发不再打扰
            await window.evaluate(() => Desk.onboarding.maybeStart());
            assert.equal(await window.locator('#cap2Onboarding').count(), 0);
        });
    } finally {
        await mock.close();
    }
});

test('引导：稍后再说（置位 onboardingDone、不保存任何模型）；后端检测失败可重试', async () => {
    await withApp({}, async ({ window }) => {
        // 先走一遍失败重试：skip 之前不会置位，所以先在现有引导里模拟——重开一次引导来注入失败
        await window.waitForSelector('#cap2Onboarding');
        await window.waitForSelector('#cap2ObKey');
        await window.click('#cap2Onboarding .cap2ob-foot .btn'); // 稍后再说
        await window.waitForSelector('#cap2Onboarding', { state: 'detached' });
        assert.equal(await window.evaluate(() => Desk.state.prefs.onboardingDone), true);
        assert.equal((await window.evaluate(() => window.glaDOS.getPrefs())).prefs.onboardingDone, true);
        assert.equal((await apiGet(window, '/api/models')).length, 0, '跳过不应创建模型');
        await window.evaluate(() => Desk.onboarding.maybeStart());
        assert.equal(await window.locator('#cap2Onboarding').count(), 0, '已置位后不再弹出');

        // 复位后注入「后端不可达」，验证可操作提示与重试
        await window.evaluate(async () => {
            await Desk.prefs.set({ onboardingDone: false });
            window.__get = Desk.api.get;
            Desk.api.get = (p) => (p === '/api/auth/check' ? Promise.reject(new Desk.api.ApiError('connect ECONNREFUSED', { network: true })) : window.__get(p));
            Desk.onboarding.maybeStart();
        });
        await window.waitForSelector('[data-ob-step="2"][data-status="fail"]');
        assert.match(await window.textContent('[data-ob-step="2"] .error-box'), /无法连接后端服务/);
        assert.equal(await window.locator('[data-ob-step="3"]').getAttribute('data-status'), 'idle');
        assert.ok(await window.locator('[data-ob-step="2"] button:has-text("重启后端")').count());
        assert.ok(await window.locator('[data-ob-step="2"] button:has-text("查看后端日志")').count());
        await settle(); await window.screenshot({ path: SHOT('onboarding-fail-light') });
        await setTheme(window, 'dark');
        await settle(); await window.screenshot({ path: SHOT('onboarding-fail-dark') });
        await setTheme(window, 'light');
        // 后端中途停止：引导让出界面（否则会盖住后端状态遮罩）；恢复后自动重新检测
        await window.evaluate(() => Desk.bus.emit('backend', { state: 'stopped', reason: 'crashed' }));
        assert.equal(await window.locator('#cap2Onboarding').isVisible(), false);
        await window.evaluate(() => Desk.bus.emit('backend', { state: 'running' }));
        await window.waitForSelector('#cap2Onboarding', { state: 'visible' });
        await window.waitForSelector('[data-ob-step="2"][data-status="fail"]'); // 注入的故障仍在
        await window.evaluate(() => { Desk.api.get = window.__get; });
        await window.click('[data-ob="retry"]');
        await window.waitForSelector('#cap2ObKey');
        assert.equal(await window.getAttribute('[data-ob-step="2"]', 'data-status'), 'done');
        await window.click('#cap2Onboarding .cap2ob-foot .btn');
        await window.waitForSelector('#cap2Onboarding', { state: 'detached' });
    });
});
