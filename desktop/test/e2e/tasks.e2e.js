// 任务页 E2E：真实 Electron + 真实后端 jar。
//   - 真实链路：定时任务（/api/cron）与子代理（对话触发 spawn 工具 → /api/subagents）；
//   - 渲染层伪造：团队看板 / 协同任务 / 各子代理状态，通过拦截 Desk.api.get 注入，用来覆盖各状态与失败路径。
// 运行：cd desktop && node --test test/e2e/tasks.e2e.js

const { describe, it, before, after } = require('node:test');
const assert = require('node:assert/strict');
const http = require('http');
const fs = require('fs');
const path = require('path');
const harness = require('../support/harness');

// ---------- 自带 Mock LLM：用户消息含 [spawn] 时首轮触发 spawn(background)；含 [slow] 的请求慢速输出 ----------
function startSpawnMock() {
    const requests = [];
    const server = http.createServer((req, res) => {
        let body = '';
        req.on('data', (c) => { body += c; });
        req.on('end', () => {
            let json = {};
            try { json = JSON.parse(body); } catch (_) { /* ignore */ }
            requests.push(json);
            const messages = json.messages || [];
            let text = '';
            for (let i = messages.length - 1; i >= 0; i--) {
                if (messages[i].role === 'user') { text = typeof messages[i].content === 'string' ? messages[i].content : JSON.stringify(messages[i].content); break; }
            }
            const lastRole = messages.length ? messages[messages.length - 1].role : '';
            const hasSpawn = Array.isArray(json.tools) && json.tools.some((t) => t.function && t.function.name === 'spawn');
            const base = { id: 'chatcmpl-x' + requests.length, object: 'chat.completion.chunk', created: 1, model: 'mock-model' };
            const send = (chunks, delay) => {
                res.writeHead(200, { 'Content-Type': 'text/event-stream' });
                let i = 0;
                const tick = () => {
                    if (res.destroyed || res.writableEnded) return;
                    if (i >= chunks.length) { res.write('data: [DONE]\n\n'); res.end(); return; }
                    res.write(`data: ${JSON.stringify(chunks[i++])}\n\n`);
                    setTimeout(tick, delay);
                };
                tick();
            };
            if (text.includes('[spawn]') && lastRole !== 'tool' && hasSpawn) {
                const args = JSON.stringify({ task: '[slow] 审查代码并给出结论', label: '代码审查', mode: 'background' });
                const call = { index: 0, id: 'call_spawn_1', type: 'function', function: { name: 'spawn', arguments: args } };
                send([
                    { ...base, choices: [{ index: 0, delta: { role: 'assistant', tool_calls: [call] }, finish_reason: null }] },
                    { ...base, choices: [{ index: 0, delta: {}, finish_reason: 'tool_calls' }] },
                ], 10);
                return;
            }
            const reply = lastRole === 'tool' ? '已在后台启动子代理。' : `Mock 回复：${text.slice(0, 20)}`;
            const pieces = text.includes('[slow]') ? [...reply.padEnd(240, '。')] : reply.match(/[\s\S]{1,6}/g);
            const chunks = pieces.map((p, i) => ({ ...base, choices: [{ index: 0, delta: i === 0 ? { role: 'assistant', content: p } : { content: p }, finish_reason: null }] }));
            chunks.push({ ...base, choices: [{ index: 0, delta: {}, finish_reason: 'stop' }], usage: { prompt_tokens: 10, completion_tokens: pieces.length, total_tokens: 10 + pieces.length } });
            send(chunks, text.includes('[slow]') ? 250 : 8);
        });
    });
    return new Promise((resolve) => server.listen(0, '127.0.0.1', () => resolve({
        apiBase: `http://127.0.0.1:${server.address().port}/v1`,
        requests,
        close: () => new Promise((r) => { server.closeAllConnections && server.closeAllConnections(); server.close(r); }),
    })));
}

// ---------- 渲染层伪造夹具 ----------
const FAKE_INSTALL = () => {
    if (window.__fakeInstalled) return;
    window.__fakeInstalled = true;
    window.__fake = {};
    window.__hits = {};
    window.__origGet = Desk.api.get;
    Desk.api.get = (p) => {
        window.__hits[p] = (window.__hits[p] || 0) + 1;
        const f = window.__fake[p];
        if (f === undefined) return window.__origGet(p);
        if (f && f.__throw) return Promise.reject(new Error(f.__throw));
        return Promise.resolve(JSON.parse(JSON.stringify(f)));
    };
};

const NOW = () => Date.now();
function sub(id, label, state, extra = {}) {
    const now = NOW();
    const terminal = ['SUCCEEDED', 'FAILED', 'CANCELLED', 'TIMED_OUT', 'REJECTED', 'RECOVERY_REQUIRED'].includes(state);
    return {
        taskId: id, label, state, phase: state === 'RUNNING' ? 'tool_start' : 'completed', createdAt: now - 200000, queuedAt: now - 200000,
        startedAt: state === 'QUEUED' ? 0 : now - 130000, endedAt: terminal ? now - 20000 : 0, executionDurationMs: terminal ? 110000 : 0,
        retryAfterMs: 0, attempt: 1, ...extra,
    };
}

describe('任务页 E2E', { timeout: 600000 }, () => {
    let env, app, window, mock;
    let cronId;

    // CSP 禁止 eval，page.waitForFunction(fn, arg) 会触发 unsafe-eval；改为自轮询 evaluate
    const until = async (fn, arg, timeout = 15000) => {
        const end = Date.now() + timeout;
        for (;;) {
            if (await window.evaluate(fn, arg)) return;
            if (Date.now() > end) throw new Error('until 超时：' + fn.toString().slice(0, 160));
            await new Promise((r) => setTimeout(r, 100));
        }
    };
    const hasCard = (id) => window.locator(`.tasks-card[data-id="${id}"]`);
    const setFake = (map) => window.evaluate((m) => { Object.assign(window.__fake, m); }, map);
    const clearFake = (keys) => window.evaluate((ks) => { ks.forEach((k) => delete window.__fake[k]); }, keys);
    const showTasks = async (params) => {
        await window.evaluate((p) => Desk.nav('tasks', p), params || undefined);
        await window.waitForSelector('.view[data-page="tasks"]:not([hidden])');
    };
    const hideTasks = () => window.evaluate(() => Desk.nav('chat'));
    const refreshNow = () => window.evaluate(() => Desk.tasks.refresh());
    const groupOf = (id) => window.evaluate((i) => {
        const el = document.querySelector(`.tasks-card[data-id="${i}"]`);
        return el ? el.closest('.tasks-group').dataset.group : null;
    }, id);

    before(async () => {
        mock = await startSpawnMock();
        env = await harness.createEnv({
            config: {
                providers: { mock: { apiKey: 'sk-mock', apiBase: mock.apiBase, displayName: 'Mock' } },
                models: { definitions: { 'mock-model': {
                    chatCapable: true, provider: 'mock', model: 'mock-model', max_context_size: 32000, description: 'Mock 模型',
                    supports_thinking: false, supports_vision: false, type: 'text',
                } } },
                agent: { workspace: path.join(path.dirname(path.join(__dirname)), '.', 'x'), model: 'mock-model', provider: 'mock' },
            },
        });
        // workspace 指到隔离 HOME 内（上面 config 先占位，这里改写成真实路径）
        const cfgPath = path.join(env.home, '.glados', 'config.json');
        const cfg = JSON.parse(fs.readFileSync(cfgPath, 'utf8'));
        cfg.agent.workspace = path.join(env.home, '.glados', 'workspace');
        fs.writeFileSync(cfgPath, JSON.stringify(cfg, null, 2));

        ({ app, window } = await harness.launch(env));
        window.on('pageerror', (e) => console.log('[pageerror]', e.message));
        await harness.waitForView(window, 'login.html');
        await harness.login(window, env);
        await window.waitForFunction(() => window.Desk && Desk.tasks && Desk.state.backend && Desk.state.backend.state === 'running', null, { timeout: 60000 });
        // 首次启动的新手引导弹窗会遮挡点击：标记已完成并移除
        await window.evaluate(async () => {
            await Desk.prefs.set({ onboardingDone: true });
            document.querySelectorAll('#cap2Onboarding, .cap2ob-backdrop').forEach((n) => n.remove());
        });
    });

    after(async () => {
        if (app) await harness.quit(app);
        if (mock) await mock.close();
        if (env) await harness.cleanup(env);
    });

    it('任务页从未打开时，后台已低频计数并能发出 tasks:count', async () => {
        // 此时一直停留在对话页：任务页未挂载过
        assert.equal(await window.evaluate(() => Desk.router.current()), 'chat');
        assert.equal(await window.evaluate(() => !!document.querySelector('.view[data-page="tasks"]')), false);
        await window.waitForFunction(() => Desk.tasks.pollInfo().rounds >= 1, null, { timeout: 30000 });
        const info = await window.evaluate(() => Desk.tasks.pollInfo());
        assert.equal(info.mode, 'count');
        assert.equal(info.intervalMs, 10000);
        assert.deepEqual(await window.evaluate(() => Desk.tasks.counts()), { running: 0, queued: 0, total: 0 });
        await window.evaluate(FAKE_INSTALL);
        await window.evaluate(() => { window.__counts = []; Desk.bus.on('tasks:count', (c) => window.__counts.push(c)); });
        await setFake({ '/api/subagents': [sub('s-bg-1', '后台任务', 'RUNNING'), sub('s-bg-2', '排队任务', 'QUEUED')] });
        await refreshNow();
        const counts = await window.evaluate(() => window.__counts);
        assert.ok(counts.length >= 1);
        assert.deepEqual(counts[counts.length - 1], { running: 1, queued: 1, total: 2 });
        assert.equal(await window.evaluate(() => Desk.tasks.pollInfo().mode), 'count'); // 仍是后台计数模式
        assert.equal(await window.evaluate(() => (window.__hits['/api/cron'] || 0)), 0, '后台计数模式不请求 /api/cron');
        await clearFake(['/api/subagents']);
    });

    it('空态友好：没有任何任务时引导去对话', async () => {
        await showTasks();
        await window.waitForSelector('.tasks-empty:not([hidden]) .empty-title');
        assert.match(await window.textContent('.tasks-empty'), /还没有任务/);
        assert.match(await window.textContent('.tasks-empty'), /在对话里/);
        await window.click('.tasks-empty .btn');
        await window.waitForFunction(() => Desk.router.current() === 'chat');
    });

    it('真实后端：定时任务渲染 → 暂停 / 恢复', async () => {
        const created = await window.evaluate(() => Desk.api.post('/api/cron', { name: '每日备份', message: '备份工作区', cron: '0 3 * * *' }));
        cronId = 'cron:' + created.id;
        await showTasks();
        await hasCard(cronId).waitFor();
        assert.equal(await groupOf(cronId), 'scheduled');
        const text = await hasCard(cronId).textContent();
        assert.match(text, /每日备份/);
        assert.match(text, /定时/);
        assert.match(text, /每天 03:00/);
        assert.match(text, /0 3 \* \* \*/);
        assert.match(text, /下次/);
        assert.match(text, /已计划/);

        await hasCard(cronId).locator('[data-action="pause"]').click();
        await until((id) => { const el = document.querySelector(`.tasks-card[data-id="${id}"]`); return el && el.dataset.status === 'paused'; }, cronId);
        const jobs = await window.evaluate(() => Desk.api.get('/api/cron'));
        assert.equal(jobs.find((j) => `cron:${j.id}` === cronId).enabled, false, '后端确已禁用');
        assert.match(await hasCard(cronId).textContent(), /已暂停/);

        await hasCard(cronId).locator('[data-action="resume"]').click();
        await until((id) => { const el = document.querySelector(`.tasks-card[data-id="${id}"]`); return el && el.dataset.status === 'scheduled'; }, cronId);
        const jobs2 = await window.evaluate(() => Desk.api.get('/api/cron'));
        assert.equal(jobs2.find((j) => `cron:${j.id}` === cronId).enabled, true);
    });

    it('真实后端：对话触发子代理 → 运行中 → 取消 → 重试', async () => {
        // spawn 工具需要人工审批：对话流会停在审批上，测试里模拟用户点「允许一次」
        await window.evaluate(() => {
            window.__chat = (async () => {
                const res = await Desk.api.fetch('/api/chat/stream', { method: 'POST', body: { message: '[spawn] 请审查代码', sessionId: 'web:tasks-e2e' } });
                for await (const e of Desk.api.sse(res)) { /* 读到流结束 */ }
            })().catch(() => {});
        });
        await until(async () => {
            const a = await Desk.api.get('/api/security/approvals');
            const p = (a.approvals || []).find((x) => x.status === 'WAITING_HUMAN');
            if (!p) return false;
            await Desk.api.post('/api/security/approvals/' + p.id, { approved: true, scope: 'ONCE' });
            return true;
        }, null, 60000);
        await until(async () => (await Desk.api.get('/api/subagents')).length > 0, null, 60000);
        const backendList = await window.evaluate(() => Desk.api.get('/api/subagents'));
        const real = backendList[0];
        assert.equal(real.label, '代码审查');
        const sid = 'subagent:' + real.taskId;

        await refreshNow();
        await hasCard(sid).waitFor({ timeout: 15000 });
        assert.equal(await groupOf(sid), 'running');
        assert.match(await hasCard(sid).textContent(), /子代理/);
        assert.match(await hasCard(sid).textContent(), /运行中|启动中|已运行/);

        // 详情抽屉：真实 /api/subagents/{id}
        await hasCard(sid).locator('[data-action="view"]').click();
        await window.waitForSelector('.tasks-drawer:not([hidden])');
        await window.waitForSelector('.tasks-drawer .tasks-kv');
        assert.match(await window.textContent('.tasks-drawer'), /代码审查/);
        assert.match(await window.textContent('.tasks-drawer'), /执行轨迹/);
        await window.click('.tasks-drawer-head .btn');
        await window.waitForSelector('.tasks-drawer', { state: 'hidden' });

        // 取消（带确认）
        await hasCard(sid).locator('[data-action="cancel"]').click();
        await window.click('.modal .btn-danger');
        await until((id) => { const el = document.querySelector(`.tasks-card[data-id="${id}"]`); return el && el.dataset.group === 'done'; }, sid, 30000);
        assert.equal(await hasCard(sid).getAttribute('data-status'), 'cancelled');
        assert.match(await hasCard(sid).textContent(), /已取消/);

        // 重试：后端创建新尝试
        // 后端有重试退避（取消后约 1 秒内重试会被拒绝），按钮在退避期内禁用
        const retryBtn = hasCard(sid).locator('[data-action="retry"]');
        await retryBtn.waitFor();
        await window.waitForSelector(`.tasks-card[data-id="${sid}"] [data-action="retry"]:not([disabled])`, { timeout: 15000 });
        await retryBtn.click();
        await until(async () => (await Desk.api.get('/api/subagents')).length >= 2, null, 30000);
        const after = await window.evaluate(() => Desk.api.get('/api/subagents'));
        const retried = after.find((t) => t.retryOf === real.taskId);
        assert.ok(retried, '后端出现 retryOf 指向原任务的新任务');
        await refreshNow();
        await hasCard('subagent:' + retried.taskId).waitFor();
        assert.equal(await groupOf('subagent:' + retried.taskId), 'running');
        assert.match(await hasCard(sid).textContent(), /已重试/);
        assert.equal(await hasCard(sid).locator('[data-action="retry"]').count(), 0, '已重试的旧任务不再提供重试按钮');

        // 收尾：取消新任务，避免后台长跑
        await window.evaluate((id) => Desk.api.post(`/api/subagents/${id}/cancel`), retried.taskId);
        const c = await window.evaluate(() => Desk.tasks.counts());
        assert.ok(c.total >= 3);
    });

    it('各分组 / 状态渲染（伪造：团队看板、协同任务、各子代理状态）+ 亮暗截图', async () => {
        const now = NOW();
        await setFake({
            '/api/subagents': [
                sub('f-run', '代码审查', 'RUNNING'),
                sub('f-tmo', '长跑分析', 'TIMING_OUT', { phase: 'execution_timeout_stopping' }),
                sub('f-que', '文档整理', 'QUEUED'),
                sub('f-ok', '依赖升级', 'SUCCEEDED'),
                sub('f-bad', '数据迁移', 'FAILED', { failureDetail: '模型请求超时（HTTP 504），已达到最大重试次数' }),
                sub('f-tout', '性能基线', 'TIMED_OUT'),
                sub('f-rec', '发布流水线', 'RECOVERY_REQUIRED', { failureDetail: '服务重启时任务未确认终态' }),
            ],
            '/api/subagents/f-ok': { ...sub('f-ok', '依赖升级', 'SUCCEEDED', { tokenUsage: 18342, attempt: 2, retryOf: 'f-old' }),
                result: '## 升级结果\n\n- 共升级 **12** 个依赖\n- 全部测试通过\n\n```\nmvn -q test  # BUILD SUCCESS\n```', resultTotalChars: 80, resultTruncated: false,
                events: [
                    { sequence: 1, timestamp: now - 190000, state: 'QUEUED', phase: 'queued', summary: '任务已排队' },
                    { sequence: 2, timestamp: now - 130000, state: 'RUNNING', phase: 'starting', summary: '子代理开始执行' },
                    { sequence: 3, timestamp: now - 90000, state: 'RUNNING', phase: 'tool_start', summary: '调用工具 read_file' },
                    { sequence: 4, timestamp: now - 20000, state: 'SUCCEEDED', phase: 'completed', summary: '任务已完成' },
                ] },
            '/api/subagents/f-bad': { ...sub('f-bad', '数据迁移', 'FAILED', { failureDetail: '模型请求超时（HTTP 504），已达到最大重试次数' }), events: [
                { sequence: 1, timestamp: now - 130000, state: 'RUNNING', phase: 'model_request', summary: '等待模型响应' },
                { sequence: 2, timestamp: now - 20000, state: 'FAILED', phase: 'failed', summary: '模型请求超时' }] },
            '/api/teams': { teams: [{ id: 'team-a', name: '需求评审组' }, { id: 'team-b', name: '发布组' }] },
            '/api/teams/team-a/tasks': { tasks: [
                { id: 't1', title: '梳理需求边界', status: 'IN_PROGRESS', assignedName: '产品经理', createdAt: now - 600000, lastActivityAt: now - 30000, subagents: [{ taskId: 'f-run', label: '代码审查', state: 'RUNNING' }] },
                { id: 't2', title: '评审技术方案', status: 'PENDING', assignedName: '架构师', createdAt: now - 500000, lastActivityAt: now - 500000 },
                { id: 't3', title: '风险清单', status: 'BLOCKED', assignedName: '测试', waitingName: '架构师', createdAt: now - 400000, lastActivityAt: now - 300000 },
                { id: 't4', title: '输出会议纪要', status: 'DONE', assignedName: '助理', createdAt: now - 900000, lastActivityAt: now - 700000 },
                { id: 't5', title: '补充用例', status: 'CANCELLED', assignedName: '测试', createdAt: now - 900000, lastActivityAt: now - 800000 },
            ] },
            '/api/teams/team-b/tasks': { tasks: [] },
            '/api/collaboration/list': { records: [
                { id: 'collab-1', goal: 'Context drift radar：每周巡检上下文漂移并输出报告', mode: 'WORKFLOW', status: 'RUNNING', createdAt: now - 900000 },
                { id: 'collab-2', goal: '季度架构复盘', mode: 'TASKS', status: 'PLAN_PENDING', createdAt: now - 800000 },
                { id: 'collab-3', goal: '发布前检查', mode: 'WORKFLOW', status: 'APPROVED', createdAt: now - 700000 },
                { id: 'collab-4', goal: '竞品调研', mode: 'DISCUSS', status: 'DONE', createdAt: now - 3600000 },
                { id: 'collab-5', goal: '日志治理', mode: 'TASKS', status: 'FAILED', createdAt: now - 3000000 },
                { id: 'collab-6', goal: '草稿：性能专项', mode: 'TASKS', status: 'DRAFT', createdAt: now - 2000000 },
            ] },
        });
        await showTasks();
        await refreshNow();
        const expectGroup = async (id, group, status) => {
            await hasCard(id).waitFor({ timeout: 10000 });
            assert.equal(await groupOf(id), group, `${id} 分组`);
            if (status) assert.equal(await hasCard(id).getAttribute('data-status'), status, `${id} 状态`);
        };
        await expectGroup('subagent:f-run', 'running', 'running');
        await expectGroup('subagent:f-tmo', 'running', 'timing_out'); // TIMING_OUT 非终态
        assert.match(await hasCard('subagent:f-tmo').textContent(), /超时停止中/);
        assert.equal(await hasCard('subagent:f-tmo').locator('[data-action="cancel"]').count(), 0);
        assert.equal(await hasCard('subagent:f-tmo').locator('[data-action="retry"]').count(), 0);
        await expectGroup('subagent:f-que', 'queued');
        await expectGroup('subagent:f-ok', 'done', 'succeeded');
        await expectGroup('subagent:f-bad', 'done', 'failed');
        assert.match(await hasCard('subagent:f-bad').textContent(), /模型请求超时/);
        assert.equal(await hasCard('subagent:f-bad').locator('[data-action="retry"]').count(), 1);
        await expectGroup('subagent:f-tout', 'done', 'timedout');
        await expectGroup('subagent:f-rec', 'done', 'recovery');
        await expectGroup('team:team-a:t1', 'running');
        await expectGroup('team:team-a:t2', 'queued');
        assert.equal(await hasCard('team:team-a:t2').locator('[data-action="start"]').count(), 1);
        await expectGroup('team:team-a:t3', 'queued', 'blocked');
        await expectGroup('team:team-a:t4', 'done', 'succeeded');
        await expectGroup('team:team-a:t5', 'done', 'cancelled');
        assert.equal(await hasCard('team:team-a:t5').locator('[data-action="redo"]').count(), 1);
        await expectGroup('automation:collab-1', 'running');
        await expectGroup('automation:collab-2', 'queued', 'waiting');
        assert.equal(await hasCard('automation:collab-2').locator('[data-action="approve"]').count(), 1);
        assert.equal(await hasCard('automation:collab-2').locator('[data-action="reject"]').count(), 1);
        await expectGroup('automation:collab-3', 'queued', 'approved');
        await expectGroup('automation:collab-4', 'done', 'succeeded');
        await expectGroup('automation:collab-6', 'scheduled', 'draft');
        await expectGroup(cronId, 'scheduled');

        // 分组顺序：运行中 → 排队 → 已计划 → 已完成
        const order = await window.evaluate(() => [...document.querySelectorAll('.tasks-group:not([hidden])')].map((g) => g.dataset.group));
        assert.deepEqual(order, ['running', 'queued', 'scheduled', 'done']);

        // 计数契约：伪造数据里 running = f-run, f-tmo, t1, collab-1 (+真实子代理已被伪造覆盖)；queued = f-que, t2, t3, collab-2, collab-3
        const counts = await window.evaluate(() => Desk.tasks.counts());
        assert.equal(counts.running, 4);
        assert.equal(counts.queued, 5);

        // 详情：团队任务 + 协同任务
        await window.evaluate(() => { document.querySelector('.tasks-card[data-id="team:team-a:t1"] [data-action="view"]').click(); });
        await window.waitForSelector('.tasks-drawer:not([hidden]) .tasks-kv');
        assert.match(await window.textContent('.tasks-drawer'), /需求评审组/);
        assert.match(await window.textContent('.tasks-drawer'), /关联子代理/);

        // 截图：亮 / 暗
        await window.evaluate(() => { document.querySelector('.tasks-drawer-head .btn').click(); Desk.theme.apply('light'); });
        await window.setViewportSize({ width: 1180, height: 820 }).catch(() => {});
        await window.waitForTimeout(400);
        await window.screenshot({ path: '/tmp/tasks-light.png' });
        await window.evaluate(() => Desk.theme.apply('dark'));
        await window.waitForTimeout(400);
        await window.screenshot({ path: '/tmp/tasks-dark.png' });
        await window.evaluate(() => { document.querySelector('.tasks-card[data-id="subagent:f-bad"] [data-action="view"]').click(); });
        await window.waitForSelector('.tasks-drawer:not([hidden])');
        await window.waitForTimeout(500);
        await window.screenshot({ path: '/tmp/tasks-dark-drawer.png' });
        await window.evaluate(() => { document.querySelector('.tasks-card[data-id="subagent:f-ok"] [data-action="view"]').click(); });
        await window.waitForSelector('.tasks-drawer .tasks-events');
        await window.waitForTimeout(500);
        await window.screenshot({ path: '/tmp/tasks-dark-drawer-ok.png' });
        await window.evaluate(() => { document.querySelector('.tasks-drawer-head .btn').click(); Desk.theme.apply('light'); document.querySelector('.tasks-body').scrollTop = 99999; });
        await window.waitForTimeout(400);
        await window.screenshot({ path: '/tmp/tasks-light-bottom.png' });
        assert.ok(fs.existsSync('/tmp/tasks-light.png') && fs.existsSync('/tmp/tasks-dark.png'));
    });

    it('筛选：按类型 / 状态', async () => {
        await window.selectOption('select[data-filter="type"]', 'team');
        let types = await window.evaluate(() => [...new Set([...document.querySelectorAll('.tasks-card')].map((c) => c.dataset.type))]);
        assert.deepEqual(types, ['team']);
        await window.selectOption('select[data-filter="type"]', 'all');
        await window.selectOption('select[data-filter="status"]', 'running');
        let groups = await window.evaluate(() => [...new Set([...document.querySelectorAll('.tasks-card')].map((c) => c.dataset.group))]);
        assert.deepEqual(groups, ['running']);
        await window.selectOption('select[data-filter="status"]', 'problem');
        const ids = await window.evaluate(() => [...document.querySelectorAll('.tasks-card')].map((c) => c.dataset.id));
        assert.ok(ids.includes('subagent:f-bad') && ids.includes('subagent:f-rec') && ids.includes('subagent:f-tout'));
        assert.ok(!ids.includes('subagent:f-ok'));
        // 组合筛选无结果 → 友好空态，可清除筛选
        await window.selectOption('select[data-filter="type"]', 'cron');
        await window.waitForSelector('.tasks-empty:not([hidden])');
        assert.match(await window.textContent('.tasks-empty'), /没有符合筛选条件/);
        await window.click('.tasks-empty .btn');
        await hasCard('subagent:f-ok').waitFor();
        assert.equal(await window.inputValue('select[data-filter="type"]'), 'all');
    });

    it('团队 / 自动化操作：请求落到真实端点路径', async () => {
        await window.evaluate(() => {
            window.__posts = [];
            window.__origPost = Desk.api.post;
            Desk.api.post = (p, b) => { window.__posts.push([p, b]); return Promise.resolve({ success: true, message: '好的' }); };
        });
        await hasCard('automation:collab-2').locator('[data-action="approve"]').click();
        await hasCard('team:team-a:t2').locator('[data-action="start"]').click();
        await hasCard('team:team-a:t5').locator('[data-action="redo"]').click();
        await window.waitForFunction(() => window.__posts.length >= 3);
        const posts = await window.evaluate(() => window.__posts);
        assert.deepEqual(posts[0], ['/api/collaboration/collab-2/approve', undefined]);
        assert.deepEqual(posts[1], ['/api/teams/team-a/tasks/t2', { action: 'start' }]);
        assert.deepEqual(posts[2], ['/api/teams/team-a/tasks/t5', { action: 'redo' }]);
        await window.evaluate(() => { Desk.api.post = window.__origPost; });
    });

    it('?task= / glados://task 深链接：定位、展开、高亮', async () => {
        await hideTasks();
        await window.evaluate(() => Desk.nav('tasks', { task: 'team:team-a:t3' }));
        await window.waitForSelector('.tasks-drawer:not([hidden])');
        assert.equal(await window.evaluate(() => document.querySelector('.tasks-card.is-open').dataset.id), 'team:team-a:t3');
        assert.match(await window.textContent('.tasks-drawer-title'), /风险清单/);
        assert.ok(await window.evaluate(() => !!document.querySelector('.tasks-card.is-flash')));
        // 经 handleDeepLink（系统通知点击路径）
        await window.evaluate(() => Desk.nav('chat'));
        await window.evaluate(() => Desk.handleDeepLink({ kind: 'task', param: 'subagent:f-bad', url: 'glados://task/subagent%3Af-bad' }));
        await window.waitForFunction(() => document.querySelector('.tasks-card.is-open') && document.querySelector('.tasks-card.is-open').dataset.id === 'subagent:f-bad');
        assert.match(await window.textContent('.tasks-drawer-title'), /数据迁移/);
        // 筛选挡住时自动放开
        await window.selectOption('select[data-filter="type"]', 'cron');
        await window.evaluate(() => Desk.nav('tasks', { task: 'automation:collab-4' }));
        await window.waitForFunction(() => document.querySelector('.tasks-card.is-open') && document.querySelector('.tasks-card.is-open').dataset.id === 'automation:collab-4');
        assert.equal(await window.inputValue('select[data-filter="type"]'), 'all');
        // 不存在的任务：提示而不崩
        await window.evaluate(() => Desk.nav('tasks', { task: 'cron:nope' }));
        await window.waitForSelector('.toast.warning');
        await window.evaluate(() => { document.querySelector('.tasks-drawer-head .btn').click(); });
    });

    it('单个接口失败只显示该类型的局部错误条，其余照常', async () => {
        await setFake({ '/api/subagents': { __throw: '后端暂时不可用' } });
        await refreshNow();
        await window.waitForSelector('.tasks-srcerr[data-source="subagent"]');
        assert.match(await window.textContent('.tasks-srcerr[data-source="subagent"]'), /子代理加载失败：后端暂时不可用/);
        assert.equal(await window.locator('.tasks-srcerr').count(), 1);
        await hasCard(cronId).waitFor();                 // 定时任务照常
        await hasCard('team:team-a:t1').waitFor();       // 团队照常
        await hasCard('automation:collab-1').waitFor();  // 自动化照常
        assert.equal(await hasCard('subagent:f-run').count(), 1, '失败时保留上次快照，不闪空');
        // 单个团队看板失败 → 团队局部警告，其余团队/任务保留
        await setFake({ '/api/subagents': [sub('f-run', '代码审查', 'RUNNING')], '/api/teams/team-b/tasks': { __throw: '看板损坏' } });
        await refreshNow();
        await window.waitForFunction(() => { const e = document.querySelector('.tasks-srcerr[data-source="team"]'); return e && /1\/2 个团队看板加载失败/.test(e.textContent); });
        await hasCard('team:team-a:t1').waitFor();
        await window.click('.tasks-srcerr[data-source="team"] .btn');
        await setFake({ '/api/teams/team-b/tasks': { tasks: [] } });
        await refreshNow();
        await window.waitForSelector('.tasks-srcerr', { state: 'detached' });
        // 整个 teams 接口失败
        await setFake({ '/api/teams': { __throw: 'boom' } });
        await refreshNow();
        await window.waitForSelector('.tasks-srcerr[data-source="team"]');
        await setFake({ '/api/teams': { teams: [{ id: 'team-a', name: '需求评审组' }, { id: 'team-b', name: '发布组' }] } });
        await refreshNow();
        await window.waitForSelector('.tasks-srcerr', { state: 'detached' });
    });

    it('轮询：可见时完整聚合（含 cron），隐藏后只剩低频计数；有任务才高频', async () => {
        await window.evaluate(() => { Object.assign(Desk.tasks._cfg, { active: 300, idle: 600, background: 700 }); });
        await showTasks();
        const hits = (p) => window.evaluate((k) => window.__hits[k] || 0, p);
        // 可见：cron 与 subagents 都在被轮询；有运行中任务 → 高频
        let c0 = await hits('/api/cron');
        await until((n) => window.__hits['/api/cron'] >= n + 3, c0, 15000);
        assert.equal((await window.evaluate(() => Desk.tasks.pollInfo())).mode, 'full');
        assert.equal((await window.evaluate(() => Desk.tasks.pollInfo())).intervalMs, 300);
        // 隐藏：cron 请求停止，subagents 计数轮询继续
        await hideTasks();
        await window.waitForTimeout(400);
        assert.equal((await window.evaluate(() => Desk.tasks.pollInfo())).mode, 'count');
        const cronFrozen = await hits('/api/cron');
        const subBefore = await hits('/api/subagents');
        await window.waitForTimeout(3000);
        assert.equal(await hits('/api/cron'), cronFrozen, '隐藏后不再请求 /api/cron（完整轮询已停止）');
        assert.ok(await hits('/api/subagents') >= subBefore + 2, '后台计数仍在轮询 /api/subagents');
        // 再次显示：立即恢复完整聚合
        await showTasks();
        await until((n) => window.__hits['/api/cron'] > n, cronFrozen, 10000);
        assert.equal((await window.evaluate(() => Desk.tasks.pollInfo())).mode, 'full');
        // 无运行/排队任务 → 降到低频
        await setFake({
            '/api/subagents': [], '/api/teams': { teams: [] }, '/api/collaboration/list': { records: [] },
        });
        await refreshNow();
        await window.waitForFunction(() => Desk.tasks.pollInfo().intervalMs === 600);
        await hideTasks();
    });

    it('系统通知：运行中 → 完成/失败时（窗口未聚焦）触发；历史完成任务不触发', async () => {
        await window.evaluate(() => {
            window.__notes = [];
            window.__origNotify = Desk.notify;
            Desk.notify = (...a) => { window.__notes.push(a); return Promise.resolve({ shown: true }); };
            Desk.state.focused = false;
        });
        // 先放入一个「首次加载就已完成」的历史任务 + 一个运行中任务
        await setFake({
            '/api/teams': { teams: [] }, '/api/collaboration/list': { records: [] },
            '/api/subagents': [sub('n-old', '历史任务', 'SUCCEEDED'), sub('n-a', '会成功', 'RUNNING'), sub('n-b', '会失败', 'RUNNING'), sub('n-c', '被取消', 'RUNNING')],
        });
        await refreshNow();
        assert.equal(await window.evaluate(() => window.__notes.length), 0, '首次出现的已完成任务不通知');
        await setFake({
            '/api/subagents': [sub('n-old', '历史任务', 'SUCCEEDED'), sub('n-a', '会成功', 'SUCCEEDED'),
                sub('n-b', '会失败', 'FAILED'), sub('n-c', '被取消', 'CANCELLED'), sub('n-new', '新出现已完成', 'SUCCEEDED')],
        });
        await refreshNow();
        await refreshNow(); // 重复聚合不重复通知
        const notes = await window.evaluate(() => window.__notes);
        assert.deepEqual(notes.map((n) => [n[0], n[1], n[2], n[3]]), [
            ['taskDone', '任务已完成', '会成功', 'glados://task/subagent%3An-a'],
            ['taskDone', '任务失败', '会失败', 'glados://task/subagent%3An-b'],
        ]);
        // 窗口聚焦时不打扰
        await window.evaluate(() => { Desk.state.focused = true; window.__notes.length = 0; });
        await setFake({ '/api/subagents': [sub('n-d', '聚焦时', 'RUNNING')] });
        await refreshNow();
        await setFake({ '/api/subagents': [sub('n-d', '聚焦时', 'SUCCEEDED')] });
        await refreshNow();
        assert.equal(await window.evaluate(() => window.__notes.length), 0);
        await window.evaluate(() => { Desk.notify = window.__origNotify; });
    });
});
