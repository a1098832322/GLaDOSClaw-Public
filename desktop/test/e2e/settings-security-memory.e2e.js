// E2E：设置 → 安全与权限 / 记忆与成长（真实 Electron + 真实后端 jar + Mock LLM）
//   node --test test/e2e/settings-security-memory.e2e.js
const { test, before, after } = require('node:test');
const assert = require('node:assert/strict');
const fs = require('fs');
const path = require('path');
const h = require('../support/harness');

let env;
let app;
let win;

const NOW = Date.now();
const MEMORIES = [
    { id: 'm-style', content: '沟通风格：随意', tags: ['偏好'], source: 'user_explicit', promoted: true },
    { id: 'm-tz', content: '时区：Asia/Shanghai', tags: ['preference'], source: 'user_explicit', promoted: true },
    { id: 'm-lang', content: '主力语言：Java', tags: ['project'], source: 'user_explicit', promoted: true },
    { id: 'm-tool', content: '常用 web-search', tags: ['habit'], source: 'session_summary', promoted: false },
    { id: 'm-learn', content: '远程审批与权限控制', tags: [], source: 'evolution', promoted: true },
].map((e, i) => ({
    importance: 0.8, createdAt: new Date(NOW - (i + 1) * 3600e3).toISOString(), lastAccessedAt: new Date(NOW).toISOString(),
    accessCount: 0, origin: 'OWNER', ...e,
}));

function ev(ts, eventType, operationId, toolId, decision, extra = {}) {
    return {
        timestamp: ts, eventType, approvalId: 'ap-' + operationId, operationId, toolId, operationKind: 'EXEC', decision,
        preset: 'SMART', policyVersion: '3', actor: 'tester', sessionKey: 'web:t1', rootExecutionId: 'r-' + operationId,
        matchedRule: '', scope: 'ONCE', sandboxAvailable: false, capabilities: [], waitMs: 0, exitCode: null,
        resultSummary: '', durationMs: 0, teamId: '', ...extra,
    };
}

before(async () => {
    env = await h.createEnv({ mockLlm: true });
    const ws = path.join(env.home, '.glados', 'workspace');
    fs.mkdirSync(path.join(ws, 'memory'), { recursive: true });
    fs.mkdirSync(path.join(ws, 'state'), { recursive: true });
    fs.writeFileSync(path.join(ws, 'memory', 'MEMORIES.json'), JSON.stringify(MEMORIES, null, 2));
    const events = [
        ev(NOW - 50 * 60e3, 'requested', 'op1', 'exec', 'PENDING', { matchedRule: 'rm-rule' }),
        ev(NOW - 49 * 60e3, 'approved', 'op1', 'exec', 'APPROVED'),
        ev(NOW - 48 * 60e3, 'execution_finished', 'op1', 'exec', 'SUCCEEDED', { exitCode: 0, resultSummary: '列出目录完成', durationMs: 120 }),
        ev(NOW - 30 * 60e3, 'denied', 'op2', 'write_file', 'DENIED', { matchedRule: '写入受保护路径' }),
        ev(NOW - 10 * 60e3, 'execution_finished', 'op3', 'exec', 'FAILED', { exitCode: 2, resultSummary: '命令退出码非零' }),
    ];
    fs.writeFileSync(path.join(ws, 'state', 'approval-audit.jsonl'), events.map((e) => JSON.stringify(e)).join('\n') + '\n');
    ({ app, window: win } = await h.launch(env));
    await h.waitForView(win, 'login.html');
    await h.login(win, env);
    await until(() => !!(window.Desk && Desk.settings && Desk.nav));
    // 首次启动引导（其它模块的功能）会弹出遮罩：先稍后再说，避免挡住点击
    const ob = await win.waitForSelector('#cap2Onboarding', { timeout: 6000 }).catch(() => null);
    if (ob) {
        await win.click('#cap2Onboarding .btn-ghost');
        await win.waitForSelector('#cap2Onboarding', { state: 'detached' });
    }
});

after(async () => {
    if (app) await h.quit(app);
    if (env) await h.cleanup(env);
});

const go = async (tab) => {
    await win.evaluate((t) => Desk.nav('settings', { tab: t }), tab);
    await win.waitForSelector(`.settings-nav-item.active[data-section="${tab}"]`);
};
const until = async (fn, arg, timeout = 8000) => {
    const end = Date.now() + timeout;
    for (;;) {
        if (await win.evaluate(fn, arg)) return;
        if (Date.now() > end) throw new Error('until 超时：' + fn.toString().slice(0, 120));
        await new Promise((r) => setTimeout(r, 50));
    }
};
const config = () => win.evaluate(() => Desk.api.get('/api/config/agent'));
const toastText = () => win.evaluate(() => [...document.querySelectorAll('.toast')].map((t) => t.textContent).join('|'));

// 把 Desk.api 的某些调用替换为桩（用于造待审批 / 403），返回恢复函数名
async function stub(code) {
    await win.evaluate(`(() => {
        window.__orig = window.__orig || { get: Desk.api.get, post: Desk.api.post, put: Desk.api.put };
        const orig = window.__orig;
        const mk = (status, message) => Object.assign(new Desk.api.ApiError(message, { status }), {});
        window.__mk = mk;
        ${code}
    })()`);
}
const unstub = () => win.evaluate(() => { if (window.__orig) Object.assign(Desk.api, window.__orig); });

test('审批模式：读取当前档位并展示四档说明', async () => {
    await go('security');
    await win.waitForSelector('.sec-mode.active[data-mode="SMART"]');
    const labels = await win.$$eval('.sec-mode', (els) => els.map((e) => e.querySelector('.sec-mode-title').textContent));
    assert.deepEqual(labels.map((l) => l.replace('高风险', '')), ['手动', '智能', '自动', '全自动']);
    assert.match(await win.textContent('#secStatusMode'), /智能/);
    assert.match(await win.textContent('.sec-mode[data-mode="FULL_AUTO"] .sec-mode-desc'), /不再弹出授权询问/);
});

test('审批模式：切换并广播 approval:changed，且不循环写入', async () => {
    await win.evaluate(() => {
        window.__changed = [];
        window.__puts = 0;
        Desk.bus.on('approval:changed', (e) => window.__changed.push(e.mode));
        const put = Desk.api.put;
        Desk.api.put = (...a) => { window.__puts++; return put(...a); };
        window.__putOrig = put;
    });
    await win.click('.sec-mode[data-mode="MANUAL"]');
    await win.waitForSelector('.sec-mode.active[data-mode="MANUAL"]');
    assert.equal((await config()).security.approvalMode, 'MANUAL');
    assert.deepEqual(await win.evaluate(() => window.__changed), ['MANUAL']);
    assert.equal(await win.evaluate(() => window.__puts), 1);
    // 外部（顶栏胶囊）改了：只同步展示，不回写
    await win.evaluate(() => Desk.bus.emit('approval:changed', { mode: 'AUTO' }));
    await win.waitForSelector('.sec-mode.active[data-mode="AUTO"]');
    assert.equal(await win.evaluate(() => window.__puts), 1, '同步事件不应触发写入');
    assert.equal((await config()).security.approvalMode, 'MANUAL');
    await win.evaluate(() => { Desk.api.put = window.__putOrig; });
});

test('审批模式：全自动需要二次确认（取消不生效，确认后生效）', async () => {
    await win.click('.sec-mode[data-mode="SMART"]');
    await win.waitForSelector('.sec-mode.active[data-mode="SMART"]');
    await win.click('.sec-mode[data-mode="FULL_AUTO"]');
    await win.waitForSelector('.modal');
    assert.match(await win.textContent('.modal-head'), /全自动/);
    await win.click('.modal-foot .btn:not(.btn-danger)');
    await win.waitForSelector('.modal', { state: 'detached' });
    assert.equal((await config()).security.approvalMode, 'SMART');
    await win.click('.sec-mode[data-mode="FULL_AUTO"]');
    await win.waitForSelector('.modal');
    await win.click('.modal-foot .btn-danger');
    await win.waitForSelector('.sec-mode.active[data-mode="FULL_AUTO"]');
    assert.equal((await config()).security.approvalMode, 'FULL_AUTO');
    assert.ok(await win.isVisible('.sec-note'));
    await win.click('.sec-mode[data-mode="SMART"]');
    await win.waitForSelector('.sec-mode.active[data-mode="SMART"]');
    assert.equal((await config()).security.approvalMode, 'SMART');
});

test('安全策略：全自动/自动锁定访问范围，不可单独调整（且真正写回后端）', async () => {
    // 先手动打开「允许外部」，验证切到 AUTO 后不仅 UI 显示仅工作空间，
    // 后端配置也真的被强制改回 WORKSPACE_ONLY，而不是停留在旧值。
    await win.click('.sec-mode[data-mode="SMART"]');
    await win.waitForSelector('.sec-mode.active[data-mode="SMART"]');
    if (!(await win.isChecked('#secFileAccess'))) {
        await win.click('#secFileAccess');
        await win.waitForSelector('.modal');
        await win.click('.modal-foot .btn-danger');
    }
    assert.equal((await config()).security.fileAccess, 'HOST_ACCESSIBLE');

    await win.click('.sec-mode[data-mode="AUTO"]');
    await win.waitForSelector('.sec-mode.active[data-mode="AUTO"]');
    assert.equal(await win.isChecked('#secFileAccess'), false, '自动固定为仅工作空间');
    assert.equal(await win.isDisabled('#secFileAccess'), true);
    assert.equal((await config()).security.fileAccess, 'WORKSPACE_ONLY', '后端配置必须跟着锁定值一并写回');

    await win.click('.sec-mode[data-mode="FULL_AUTO"]');
    await win.waitForSelector('.modal');
    await win.click('.modal-foot .btn-danger');
    await win.waitForSelector('.sec-mode.active[data-mode="FULL_AUTO"]');
    assert.equal(await win.isChecked('#secFileAccess'), true, '全自动固定为允许外部');
    assert.equal(await win.isDisabled('#secFileAccess'), true);
    assert.match(await win.evaluate(() => document.querySelector('#secFileAccess').closest('.set-row').textContent), /范围不可单独调整/);
    assert.equal((await config()).security.fileAccess, 'HOST_ACCESSIBLE', '后端配置必须跟着锁定值一并写回');

    await win.click('.sec-mode[data-mode="SMART"]');
    await win.waitForSelector('.sec-mode.active[data-mode="SMART"]');
    assert.equal(await win.isDisabled('#secFileAccess'), false, '智能/手动模式下范围可自由调整');
    // 切回智能后保留 FULL_AUTO 留下的锁定值（HOST_ACCESSIBLE），不会自动改回——
    // 这是预期行为，不是本测试的断言点；为不影响下一个测试，这里收尾复位
    // （关闭开关不经过二次确认，只有打开才会弹）。
    await win.click('#secFileAccess');
    await until(() => document.querySelector('#secFileAccess').checked === false);
    assert.equal((await config()).security.fileAccess, 'WORKSPACE_ONLY');
});

test('安全策略：展示真实配置，高级区含命令规则', async () => {
    assert.ok(await win.isVisible('#secFileAccess'));
    assert.equal(await win.isChecked('#secFileAccess'), false);
    assert.match(await win.textContent('#secRulesBadge'), /\d+ 条启用/);
    assert.equal(await win.isVisible('#secPreviewInput'), false, '高级区默认折叠');
    await win.click('#secAdvanced > summary');
    await win.fill('#secPreviewInput', 'rm -rf /tmp/x');
    await win.press('#secPreviewInput', 'Enter');
    await until(() => document.querySelector('#secPreviewOut').textContent.length > 0);
    assert.match(await win.textContent('#secPreviewOut'), /命中规则|未命中|暂不支持规则测试/);
    await win.click('#secAdvanced > summary');
});

test('待处理审批：真实接口为空时的空态与状态条', async () => {
    await win.waitForSelector('.sec-pending .empty');
    assert.match(await win.textContent('.sec-pending'), /没有待处理的审批/);
    assert.match(await win.textContent('#secStatusPending'), /无待审批/);
    assert.equal(await win.evaluate(() => Desk.security.pendingApprovals()), 0);
});

test('待处理审批：批准 / 拒绝 / 撤销授权（接口桩造数据）', async () => {
    await stub(`
        window.__calls = [];
        let pending = [
            { id: 'ap1', command: 'rm -rf ./build', reasonDetail: '命中规则：删除文件', risk: 'HIGH', createdAt: Date.now() - 60000, sessionKey: 'web:t1', policyVersion: '3' },
            { id: 'ap2', command: 'git push origin main', justification: '推送代码', risk: 'MEDIUM', createdAt: Date.now() - 120000, sessionKey: 'web:t2', policyVersion: '3' },
        ];
        let grants = [{ grantId: 'g1', resource: '/workspace/src', actions: ['write'], scope: 'SESSION', expiresAt: Date.now() + 3600e3, revoked: false, expired: false }];
        Desk.api.get = (p) => {
            if (p === '/api/security/approvals') return Promise.resolve({ approvals: pending, auditing: [], pendingVerifications: [] });
            if (p === '/api/security/approvals/grants') return Promise.resolve({ grants });
            return orig.get(p);
        };
        Desk.api.post = (p, b) => {
            window.__calls.push([p, b]);
            if (p === '/api/security/approvals/ap1') { pending = pending.filter((x) => x.id !== 'ap1'); return Promise.resolve({ success: true }); }
            if (p === '/api/security/approvals/ap2') { pending = pending.filter((x) => x.id !== 'ap2'); return Promise.resolve({ success: true }); }
            if (p === '/api/security/approvals/grants/g1/revoke') { grants = []; return Promise.resolve({ success: true }); }
            return orig.post(p, b);
        };
    `);
    assert.equal(await win.evaluate(() => Desk.security.pendingApprovals()), 2);
    await win.click('#secRefreshPending');
    await win.waitForSelector('[data-approval="ap1"]');
    assert.equal(await win.locator('[data-approval]').count(), 2);
    assert.match(await win.textContent('#secStatusPending'), /待审批 2/);
    await win.click('[data-approval="ap1"] [data-act="approve"]');
    await win.waitForSelector('[data-approval="ap1"]', { state: 'detached' });
    await win.click('[data-approval="ap2"] [data-act="deny"]');
    await win.waitForSelector('[data-approval="ap2"]', { state: 'detached' });
    const calls = await win.evaluate(() => window.__calls);
    assert.equal(calls[0][1].approved, true);
    assert.equal(calls[0][1].scope, 'ONCE');
    assert.equal(calls[1][1].approved, false);
    await win.waitForSelector('[data-grant="g1"]').catch(() => {});
    // 授权列表在刷新时才出现；此时已被两次操作后的刷新取到
    assert.equal(await win.locator('[data-grant="g1"]').count(), 1);
    await win.click('[data-grant="g1"] .btn-danger');
    await win.waitForSelector('.modal');
    await win.click('.modal-foot .btn-danger');
    await win.waitForSelector('[data-grant="g1"]', { state: 'detached' });
    assert.ok((await win.evaluate(() => window.__calls)).some((c) => c[0].endsWith('/grants/g1/revoke')));
    await unstub();
});

test('审批 403：友好提示，不崩溃', async () => {
    await stub(`
        Desk.api.get = (p) => (p === '/api/security/approvals' ? Promise.reject(__mk(403, '无权查看审批')) : orig.get(p));
    `);
    await win.click('#secRefreshPending');
    await win.waitForSelector('.sec-pending .error-box');
    assert.match(await win.textContent('.sec-pending .error-box'), /没有权限/);
    await unstub();
    await win.click('#secRefreshPending');
    await win.waitForSelector('.sec-pending .empty');
});

test('安全审计记录：渲染、关键词与结果筛选、导出', async () => {
    await win.waitForSelector('.sec-event');
    assert.equal(await win.locator('.sec-event').count(), 5);
    const first = await win.textContent('.sec-event');
    assert.match(first, /执行结束|命令退出码非零/, '最新一条在最前');
    await win.fill('#secKeyword', 'write_file');
    await until(() => document.querySelectorAll('.sec-event').length === 1);
    assert.match(await win.textContent('.sec-event'), /已拒绝/);
    await win.fill('#secKeyword', '不存在的关键词zzz');
    await win.waitForSelector('.sec-audit .empty');
    await win.fill('#secKeyword', '');
    await until(() => document.querySelectorAll('.sec-event').length === 5);
    await win.selectOption('#secDecision', 'FAILED');
    await until(() => document.querySelectorAll('.sec-event').length === 1);
    assert.match(await win.textContent('.sec-event'), /执行失败/);
    await win.selectOption('#secDecision', '');
    await until(() => document.querySelectorAll('.sec-event').length === 5);
    // 导出：拦截 <a download> 点击（避免弹出系统保存对话框），校验文件名与 CSV 内容
    await win.evaluate(() => {
        window.__dl = null;
        HTMLAnchorElement.prototype.click = function () {
            if (!this.download) return;
            const name = this.download;
            fetch(this.href).then((r) => r.text()).then((text) => { window.__dl = { name, text }; });
        };
    });
    await win.click('#secExport');
    await until(() => !!window.__dl);
    const dl = await win.evaluate(() => window.__dl);
    assert.match(dl.name, /audit\.csv$/);
    assert.equal(dl.text.trim().split('\n').length, 6, '表头 + 5 条');
    assert.match(dl.text, /write_file/);
    assert.match(await toastText(), /已导出 5 条/);
});

test('审计记录 403 与空态', async () => {
    await stub(`
        Desk.api.get = (p) => (p.startsWith('/api/security/approvals/audit') ? Promise.reject(__mk(403, 'x')) : orig.get(p));
    `);
    await win.click('#secRefreshAudit');
    await win.waitForSelector('.sec-audit .error-box');
    assert.match(await win.textContent('.sec-audit .error-box'), /没有权限/);
    await stub(`
        Desk.api.get = (p) => (p.startsWith('/api/security/approvals/audit') ? Promise.resolve({ events: [] }) : orig.get(p));
    `);
    await win.click('#secRefreshAudit');
    await win.waitForSelector('.sec-audit .empty');
    await unstub();
    await win.click('#secRefreshAudit');
    await win.waitForSelector('.sec-event');
});

test('记忆与成长：总开关 + 列表 + 学习，且不出现内部术语', async () => {
    await go('memory');
    await win.waitForSelector('.mem-item');
    assert.equal(await win.locator('.mem-item').count(), 5);
    assert.equal(await win.isChecked('#memToggle'), true);
    assert.match(await win.textContent('#memToggleText'), /已开启/);
    const cats = await win.$$eval('.mem-item .mem-cat', (els) => els.map((e) => e.textContent));
    assert.ok(cats.includes('偏好') && cats.includes('项目') && cats.includes('习惯'), cats.join());
    assert.match(await win.textContent('.mem-learn'), /学会了「远程审批与权限控制」/);
    const text = await win.textContent('.settings-section');
    for (const banned of ['记忆索引', '主题记忆', '梦境', '自动化', '复盘', '进化']) assert.ok(!text.includes(banned), '不应出现：' + banned);
    // 只读：学习区没有按钮；整个页面可操作控件只有 开关/勾选/删除/清空
    assert.equal(await win.locator('.mem-learn button, .mem-learn input').count(), 0);
    const buttons = await win.$$eval('.settings-section button', (els) => els.map((e) => e.id));
    assert.deepEqual(buttons.sort(), ['memClear', 'memDelete']);
});

test('记忆与成长：总开关切换落到后端配置', async () => {
    await win.click('label.switch:has(#memToggle)');
    await until(() => document.querySelector('#memToggleText').textContent.includes('已关闭'));
    const off = await win.evaluate(() => Desk.api.get('/api/memory'));
    assert.equal(off.schedule.enabled, false);
    await win.click('label.switch:has(#memToggle)');
    await until(() => document.querySelector('#memToggleText').textContent.includes('已开启'));
    const on = await win.evaluate(() => Desk.api.get('/api/memory'));
    assert.notEqual(on.schedule.enabled, false);
});

test('记忆与成长：开关 403 友好提示并回退', async () => {
    await stub(`
        Desk.api.post = (p, b) => (p === '/api/memory/dreaming/enabled' ? Promise.reject(__mk(403, '无权')) : orig.post(p, b));
    `);
    await win.click('label.switch:has(#memToggle)');
    await until(() => document.querySelector('.toast.error'));
    assert.match(await toastText(), /全局设置.*无权/);
    assert.equal(await win.isChecked('#memToggle'), true, '失败后开关回到原状态');
    await unstub();
});

test('记忆与成长：勾选删除', async () => {
    assert.equal(await win.isDisabled('#memDelete'), true);
    await win.click('.mem-item[data-id="m-tz"] input');
    await win.click('.mem-item[data-id="m-tool"] input');
    assert.match(await win.textContent('#memDelete'), /删除选中（2）/);
    await win.click('#memDelete');
    await until(() => document.querySelectorAll('.mem-item').length === 3);
    const ids = await win.$$eval('.mem-item', (els) => els.map((e) => e.dataset.id));
    assert.ok(!ids.includes('m-tz') && !ids.includes('m-tool'));
    const lib = await win.evaluate(async () => {
        const [l, s] = await Promise.all([Desk.api.get('/api/memory/library?type=long_term'), Desk.api.get('/api/memory/library?type=short_term')]);
        return [...l.items, ...s.items].map((e) => e.id).sort();
    });
    assert.deepEqual(lib, ['m-lang', 'm-learn', 'm-style']);
});

test('记忆与成长：清空需要二次确认；删除 403 友好提示', async () => {
    await win.click('#memClear');
    await win.waitForSelector('.modal');
    assert.match(await win.textContent('.modal-head'), /清空全部记忆/);
    await win.click('.modal-foot .btn:not(.btn-danger)');
    await win.waitForSelector('.modal', { state: 'detached' });
    assert.equal(await win.locator('.mem-item').count(), 3, '取消后不应删除');
    // 403：桩掉 remove
    await stub(`
        Desk.api.post = (p, b) => (p.endsWith('/remove') ? Promise.reject(__mk(403, 'x')) : orig.post(p, b));
    `);
    await win.click('#memClear');
    await win.waitForSelector('.modal');
    await win.click('.modal-foot .btn-danger');
    await until(() => [...document.querySelectorAll('.toast.error')].some((t) => /没有权限/.test(t.textContent)));
    assert.equal(await win.locator('.mem-item').count(), 3);
    await unstub();
});

test('截图：亮/暗两套（安全与记忆）', async () => {
    await win.evaluate(() => document.querySelectorAll('.toast').forEach((t) => t.remove()));
    for (const theme of ['light', 'dark']) {
        await win.evaluate((t) => { document.documentElement.dataset.theme = t; }, theme);
        await go('security');
        await win.waitForSelector('.sec-event');
        await win.screenshot({ path: `/tmp/settings-sec-${theme}-top.png` });
        await win.evaluate(() => document.querySelector('.settings-content').scrollTo(0, 99999));
        await win.screenshot({ path: `/tmp/settings-sec-${theme}-bottom.png` });
        await go('memory');
        await win.waitForSelector('.mem-item');
        await win.screenshot({ path: `/tmp/settings-mem-${theme}.png` });
    }
    await win.evaluate(() => { delete document.documentElement.dataset.theme; });
});

test('记忆与成长：确认清空 → 空态；之后再进入仍为空', async () => {
    await go('memory');
    await win.waitForSelector('.mem-item');
    await win.click('#memClear');
    await win.waitForSelector('.modal');
    await win.click('.modal-foot .btn-danger');
    await win.waitForSelector('.mem-list .empty');
    assert.match(await win.textContent('.mem-list'), /还没有记住任何内容/);
    assert.equal(await win.isDisabled('#memClear'), true);
    assert.match(await win.textContent('.mem-learn'), /暂时还没有新的学习|学会了/);
    await go('security');
    await go('memory');
    await win.waitForSelector('.mem-list .empty');
    await win.screenshot({ path: '/tmp/settings-mem-empty.png' });
});
