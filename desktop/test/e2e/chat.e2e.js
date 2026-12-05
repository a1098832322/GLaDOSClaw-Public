// 对话页 E2E：真实 Electron + 真实后端 jar + Mock LLM。
// 运行：cd desktop && node --test test/e2e/chat.e2e.js
//
// 注意：页面 CSP 禁止 eval，Playwright 的 waitForFunction 会因此失败；这里统一用
// win.evaluate + 轮询的 waitFor 代替。首次启动的引导浮层（#cap2Onboarding）会拦截点击，
// 在 before 里先关掉。
const { describe, it, before, after } = require('node:test');
const assert = require('node:assert/strict');
const http = require('node:http');
const fs = require('node:fs');
const path = require('node:path');
const h = require('../support/harness');
const { startMockLlm } = require('../support/mock-llm');

// 代理在 Mock LLM 前面：支持 [call:<工具名> <JSON 参数>]（带参数的工具调用，用来触发写文件/审批），其余原样转发。
function startProxy(upstream) {
    const server = http.createServer((req, res) => {
        // 必须按字节收集请求体：按字符串拼接会在多字节 UTF-8 字符跨 chunk 时把字符拆坏，
        // 使转发体的字节数与原 content-length 不一致，Mock 侧解析出错并回空 400。
        const chunks = [];
        req.on('data', (c) => { chunks.push(c); });
        req.on('end', () => {
            const raw = Buffer.concat(chunks);
            let json = {};
            try { json = JSON.parse(raw.toString('utf8')); } catch (_) { /* ignore */ }
            const msgs = json.messages || [];
            let text = '';
            for (let i = msgs.length - 1; i >= 0; i--) {
                if (msgs[i].role === 'user') { text = typeof msgs[i].content === 'string' ? msgs[i].content : (msgs[i].content || []).map((p) => p.text || '').join(''); break; }
            }
            const last = msgs.length ? msgs[msgs.length - 1].role : '';
            const m = /\[call:([A-Za-z0-9_]+) (\{.*?\})\]/s.exec(text);
            if (m && last !== 'tool' && Array.isArray(json.tools) && json.tools.length && json.stream) {
                res.writeHead(200, { 'Content-Type': 'text/event-stream' });
                const base = { id: 'chatcmpl-proxy', object: 'chat.completion.chunk', created: 1, model: json.model || 'mock-model' };
                const call = { index: 0, id: 'call_proxy_1', type: 'function', function: { name: m[1], arguments: m[2] } };
                res.write(`data: ${JSON.stringify({ ...base, choices: [{ index: 0, delta: { role: 'assistant', tool_calls: [call] }, finish_reason: null }] })}\n\n`);
                res.write(`data: ${JSON.stringify({ ...base, choices: [{ index: 0, delta: {}, finish_reason: 'tool_calls' }] })}\n\n`);
                res.write('data: [DONE]\n\n');
                res.end();
                return;
            }
            const fwdHeaders = Object.assign({}, req.headers);
            delete fwdHeaders.connection;
            const up = http.request({ host: '127.0.0.1', port: upstream.port, path: req.url, method: req.method, headers: fwdHeaders, agent: false }, (ur) => {
                res.writeHead(ur.statusCode, ur.headers);
                ur.pipe(res);
            });
            up.on('error', () => { try { res.writeHead(502).end('{}'); } catch (_) { /* 已发送 */ } });
            up.end(raw);
        });
    });
    return new Promise((resolve) => server.listen(0, '127.0.0.1', () => resolve({ server, port: server.address().port, close: () => new Promise((r) => { server.closeAllConnections(); server.close(r); }) })));
}

describe('对话页 E2E', { timeout: 600000 }, () => {
    let env, app, win, upstream, proxy;
    const errors = [];

    const idleSelector = '.chat-send:not([hidden])';
    const sendMsg = async (text) => {
        await win.fill('.chat-input', text);
        await win.press('.chat-input', 'Enter');
    };
    const waitIdle = (timeout = 40000) => win.waitForSelector(idleSelector, { timeout });
    const currentSession = () => win.evaluate(() => document.querySelector('.chat-msgs:not([hidden])').dataset.session);
    const visibleText = (sel) => win.locator(`.chat-msgs:not([hidden]) ${sel}`).allInnerTexts();

    // CSP 禁止 eval → waitForFunction 会失败；用 evaluate + 轮询替代。
    async function waitFor(fn, arg, timeout = 15000) {
        const end = Date.now() + timeout;
        let lastErr = '';
        while (Date.now() < end) {
            try {
                if (await win.evaluate(fn, arg)) return;
            } catch (e) { lastErr = String(e); }
            await new Promise((r) => setTimeout(r, 120));
        }
        throw new Error('waitFor 超时' + (lastErr ? '：' + lastErr : ''));
    }

    before(async () => {
        upstream = await startMockLlm();
        proxy = await startProxy(upstream);
        env = await h.createEnv({ mockLlm: true, config: {
            providers: { mock: { apiKey: 'sk-mock', apiBase: `http://127.0.0.1:${proxy.port}`, displayName: 'Mock' } },
            // 附件用例会粘贴图片；主模型必须声明支持多模态，否则后端按「不支持识图且未配识图模型」直接拒图、
            // 不调用 LLM，也就拿不到含 [本轮上传附件] 的请求体。models 段是整体替换，需给出完整定义。
            models: { definitions: { 'mock-model': {
                chatCapable: true, provider: 'mock', model: 'mock-model', max_context_size: 32000, description: 'Mock 模型',
                supports_thinking: false, supports_vision: true, type: 'text',
            } } },
        } });
        ({ app, window: win } = await h.launch(env));
        win.on('pageerror', (e) => errors.push(String(e)));
        await h.waitForView(win, 'login.html');
        await h.login(win, env);
        await win.waitForSelector('.view.chat .chat-input', { timeout: 30000 });
        // 关掉首次引导浮层（会拦截 pointer 事件）
        const ob = await win.waitForSelector('#cap2Onboarding', { timeout: 8000 }).catch(() => null);
        if (ob) {
            await win.click('#cap2Onboarding .cap2ob-foot .btn-ghost');
            await win.waitForSelector('#cap2Onboarding', { state: 'detached', timeout: 10000 }).catch(() => {});
        }
        // 采集 agent:busy 事件，便于断言契约
        await win.evaluate(() => { window.__busy = []; Desk.bus.on('agent:busy', (b) => window.__busy.push(b)); });
    });

    after(async () => {
        if (app) await h.quit(app);
        if (proxy) await proxy.close();
        if (upstream) await upstream.close();
        if (env) await h.cleanup(env);
    });

    it('发送消息 → 流式显示助手回复 → 会话出现在左栏', async () => {
        await sendMsg('你好 GLaDOS');
        await win.waitForSelector('.chat-msgs:not([hidden]) .chat-msg.assistant .chat-text', { timeout: 30000 });
        await waitIdle();
        const user = await visibleText('.chat-msg.user .chat-user-text');
        assert.deepEqual(user, ['你好 GLaDOS']);
        const reply = (await visibleText('.chat-msg.assistant .chat-text')).join('');
        assert.match(reply, /Mock 回复：你好 GLaDOS/);
        await waitFor(() => [...document.querySelectorAll('.chat-sess-title')].some((n) => n.textContent.includes('你好')), null, 15000);
        const busy = await win.evaluate(() => window.__busy);
        assert.equal(busy[0], true, '开始时发出 agent:busy=true');
        assert.equal(busy[busy.length - 1], false, '结束后发出 agent:busy=false');
        assert.equal(await win.evaluate(() => Desk.chat.isBusy()), false);
    });

    it('Enter 发送 / Shift+Enter 换行 / 输入法组合态 Enter 不发送', async () => {
        const beforeCount = (await visibleText('.chat-msg.user')).length;
        await win.fill('.chat-input', '第一行');
        await win.press('.chat-input', 'Shift+Enter');
        await win.keyboard.type('第二行');
        assert.equal(await win.inputValue('.chat-input'), '第一行\n第二行');
        await win.evaluate(() => {
            const ta = document.querySelector('.chat-input');
            ta.dispatchEvent(new KeyboardEvent('keydown', { key: 'Enter', isComposing: true, keyCode: 229, bubbles: true, cancelable: true }));
        });
        await win.waitForTimeout(400);
        assert.equal((await visibleText('.chat-msg.user')).length, beforeCount, '组合态 Enter 没有发送');
        assert.equal(await win.inputValue('.chat-input'), '第一行\n第二行');
        await win.fill('.chat-input', '');
    });

    it('停止生成', async () => {
        await sendMsg('[slow] 请慢慢说');
        await win.waitForSelector('.chat-stop:not([hidden])', { timeout: 20000 });
        assert.equal(await win.evaluate(() => Desk.chat.isBusy()), true);
        await win.waitForSelector('.chat-msgs:not([hidden]) .chat-msg.assistant .chat-text', { timeout: 20000 });
        await win.click('.chat-stop');
        await waitIdle(20000);
        const foot = await win.locator('.chat-msgs:not([hidden]) .chat-msg.assistant .chat-msg-foot').last().innerText();
        assert.match(foot, /已停止/);
        assert.equal(await win.evaluate(() => Desk.chat.isBusy()), false);
        await sendMsg('停止之后继续');
        await waitIdle();
        assert.match((await visibleText('.chat-msg.assistant .chat-text')).join(''), /Mock 回复：停止之后继续/);
    });

    it('新建 / 切换 / 重命名 / 删除会话', async () => {
        const first = await currentSession();
        await win.click('.chat-new');
        const second = await currentSession();
        assert.notEqual(first, second);
        assert.equal((await visibleText('.chat-msg')).length, 0, '新对话是空的');
        await sendMsg('第二个会话的问题');
        await waitIdle();
        await waitFor(() => [...document.querySelectorAll('.chat-sess-title')].some((n) => n.textContent.includes('第二个会话')), null, 15000);
        // 切回第一个会话：能看到第一个会话的历史
        await win.click(`.chat-sess[data-session-id="${first}"] .chat-sess-main`);
        await win.waitForSelector('.chat-msgs:not([hidden]) .chat-msg.user .chat-user-text', { timeout: 10000 });
        assert.equal(await currentSession(), first);
        assert.match((await visibleText('.chat-user-text')).join('|'), /你好 GLaDOS/);
        // 切到第二个：只有它自己的内容
        await win.click(`.chat-sess[data-session-id="${second}"] .chat-sess-main`);
        await win.waitForSelector('.chat-msgs:not([hidden]) .chat-msg.user .chat-user-text', { timeout: 10000 });
        const t = (await visibleText('.chat-user-text')).join('|');
        assert.match(t, /第二个会话的问题/);
        assert.doesNotMatch(t, /你好 GLaDOS/);
        // 搜索过滤
        await win.fill('.chat-search', '第二个');
        await win.waitForTimeout(200);
        assert.equal(await win.locator('.chat-sess').count(), 1);
        await win.fill('.chat-search', '');
        await win.waitForTimeout(200);
        // 重命名
        await win.hover(`.chat-sess[data-session-id="${second}"]`);
        await win.click(`.chat-sess[data-session-id="${second}"] .chat-sess-more`, { force: true });
        await win.click('.popover .menu-item:has-text("重命名")');
        await win.fill('.modal input.input', '已改名的会话');
        await win.click('.modal .btn-primary');
        await waitFor(() => [...document.querySelectorAll('.chat-sess-title')].some((n) => n.textContent === '已改名的会话'), null, 10000);
        const titles = await win.evaluate(async () => (await Desk.api.get('/api/sessions')).map((s) => s.metadata && s.metadata.title));
        assert.ok(titles.includes('已改名的会话'));
        // 删除
        await win.hover(`.chat-sess[data-session-id="${second}"]`);
        await win.click(`.chat-sess[data-session-id="${second}"] .chat-sess-more`, { force: true });
        await win.click('.popover .menu-item:has-text("删除")');
        await win.click('.modal .btn-danger');
        await waitFor((id) => !document.querySelector(`.chat-sess[data-session-id="${id}"]`), second, 10000);
        const keys = await win.evaluate(async () => (await Desk.api.get('/api/sessions')).map((s) => s.key));
        assert.ok(!keys.includes(second), '服务端也已删除');
    });

    it('切到别的页再切回，流式输出未丢', async () => {
        await win.click('.chat-new');
        await sendMsg('[slow] 切页测试');
        await win.waitForSelector('.chat-stop:not([hidden])', { timeout: 20000 });
        await win.evaluate(() => Desk.nav('tasks'));
        await waitFor(() => Desk.currentPage === 'tasks', null, 5000);
        assert.equal(await win.evaluate(() => Desk.chat.isBusy()), true, '离开对话页后仍在生成');
        await win.waitForTimeout(2500);
        await win.evaluate(() => Desk.nav('chat'));
        await waitFor(() => Desk.currentPage === 'chat', null, 5000);
        await waitIdle(40000);
        const reply = (await visibleText('.chat-msg.assistant .chat-text')).join('');
        assert.match(reply, /Mock 回复：切页测试/);
        assert.ok(reply.length > 20, '完整回复都到了');
    });

    it('附件：拖放高亮 + 上传 + 用户消息展示附件', async () => {
        await win.click('.chat-new');
        await win.evaluate(() => {
            const dt = new DataTransfer();
            dt.items.add(new File(['hello attachment'], 'note.txt', { type: 'text/plain' }));
            window.__dt = dt;
            document.dispatchEvent(new DragEvent('dragenter', { dataTransfer: dt, bubbles: true, cancelable: true }));
        });
        await win.waitForSelector('.chat-drop:not([hidden])');
        await win.evaluate(() => document.dispatchEvent(new DragEvent('drop', { dataTransfer: window.__dt, bubbles: true, cancelable: true })));
        await win.waitForSelector('.chat-chip[data-attach-name="note.txt"]');
        assert.equal(await win.locator('.chat-drop:not([hidden])').count(), 0, '放下后高亮层消失');
        await win.evaluate(() => {
            const b64 = 'iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mP8z8BQDwAEhQGAhKmMIQAAAABJRU5ErkJggg==';
            const bin = atob(b64); const u8 = new Uint8Array(bin.length); for (let i = 0; i < bin.length; i++) u8[i] = bin.charCodeAt(i);
            const dt = new DataTransfer();
            dt.items.add(new File([u8], 'pasted.png', { type: 'image/png' }));
            const ev = new ClipboardEvent('paste', { clipboardData: dt, bubbles: true, cancelable: true });
            document.querySelector('.chat-input').dispatchEvent(ev);
        });
        await win.waitForSelector('.chat-chip[data-attach-name="pasted.png"]');
        await sendMsg('请看附件');
        await waitIdle();
        const names = await win.evaluate(() => [...document.querySelectorAll('.chat-msgs:not([hidden]) .chat-msg.user .chat-atts > *')].map((n) => n.dataset.attName || n.textContent.trim()));
        assert.ok(names.includes('pasted.png'), '图片缩略图');
        assert.ok(names.some((n) => n.includes('note.txt')), '文件卡片');
        const sent = JSON.stringify(upstream.requests.slice(-3));
        assert.match(sent, /本轮上传附件/);
        assert.match(sent, /note\.txt/);
        assert.equal(await win.locator('.chat-attach-strip:not([hidden])').count(), 0, '发送后附件条清空');
        const uploads = path.join(env.home, '.glados', 'workspace', 'uploads');
        assert.ok(fs.existsSync(uploads) && fs.readdirSync(uploads).length >= 2);
    });

    it('pickFiles 字节文件进入附件条（IPC 返回 {name,bytes}）', async () => {
        assert.equal(await win.locator('.chat-tool[data-tool="attach"]').count(), 1, '附件按钮存在');
        // 与 window.glaDOS.pickFiles 相同的数据形态（非 Blob，而是 {name,bytes}）：
        // 原生文件对话框无法在自动化里点击，这里直接走 addFiles 的字节路径。
        await win.evaluate(() => {
            Desk.chat._addFiles([{ name: 'picked.json', size: 2, bytes: new Uint8Array([123, 125]) }]);
        });
        await win.waitForSelector('.chat-chip[data-attach-name="picked.json"]');
        await win.click('.chat-chip[data-attach-name="picked.json"] button');
        assert.equal(await win.locator('.chat-chip').count(), 0);
    });

    it('工具调用出现在右栏活动面板（只读工具，无需审批）', async () => {
        await win.click('.chat-new');
        await sendMsg('[call:list_dir {"path":"."}] 看看目录');
        await win.waitForSelector('.chat-act [data-tool-name="list_dir"]', { timeout: 30000 });
        await waitIdle();
        const status = await win.getAttribute('.chat-act [data-tool-name="list_dir"]', 'data-tool-status');
        assert.equal(status, 'ok');
        const chip = (await visibleText('.chat-exec-chip')).join('');
        assert.match(chip, /工具 1/);
        await win.click('.chat-act [data-tool-name="list_dir"]');
        assert.match(await win.locator('.chat-act-detail:not([hidden])').first().innerText(), /path/);
        await win.click('.chat-act .btn');
        assert.equal(await win.locator('.chat-act').isVisible(), false);
        await win.click('.chat-act-toggle');
        assert.equal(await win.locator('.chat-act').isVisible(), true);
    });

    it('审批卡：MANUAL 下写文件需要批准；批准后出现文件变更与 diff', async () => {
        await win.click('.chat-new');
        await win.click('.chat-tool[data-tool="approval"]');
        await win.click('.popover .menu-item:has-text("手动")');
        assert.match(await win.innerText('.chat-tool[data-tool="approval"]'), /手动/);
        await sendMsg('[call:write_file {"path":"chat-e2e.txt","content":"hello\\nworld"}] 写个文件');
        await win.waitForSelector('.chat-msgs:not([hidden]) .chat-ap-card', { timeout: 40000 });
        assert.equal(await win.getAttribute('.chat-act [data-tool-name="write_file"]', 'data-tool-status'), 'running');
        assert.equal(await win.evaluate(() => Desk.chat.isBusy()), true);
        await win.click('.chat-ap-card [data-action="ONCE"]');
        await waitIdle(40000);
        assert.equal(await win.locator('.chat-ap-card').count(), 0, '处理后审批卡消失');
        assert.equal(await win.getAttribute('.chat-act [data-tool-name="write_file"]', 'data-tool-status'), 'ok');
        await win.waitForSelector('.chat-act [data-file-path="chat-e2e.txt"]');
        await win.click('.chat-act [data-file-path="chat-e2e.txt"]');
        const diff = await win.locator('.chat-act .chat-diff').first().innerText();
        assert.match(diff, /hello/);
        assert.match(diff, /world/);
        const file = path.join(env.home, '.glados', 'workspace', 'chat-e2e.txt');
        assert.ok(fs.existsSync(file), '文件真的写入了');
    });

    it('深链接 ?approval= 定位并高亮审批；拒绝后工具失败', async () => {
        await sendMsg('[call:write_file {"path":"chat-e2e-2.txt","content":"x"}] 再写一个');
        await win.waitForSelector('.chat-msgs:not([hidden]) .chat-ap-card', { timeout: 40000 });
        const id = await win.getAttribute('.chat-ap-card', 'data-approval-id');
        const sess = await currentSession();
        await win.click('.chat-new');
        assert.notEqual(await currentSession(), sess);
        await win.waitForSelector('.chat-banner:not([hidden])', { timeout: 10000 });
        await win.evaluate((approvalId) => Desk.handleDeepLink({ kind: 'approval', param: approvalId }), id);
        await waitFor((s) => document.querySelector('.chat-msgs:not([hidden])').dataset.session === s, sess, 10000);
        await win.waitForSelector(`.chat-ap-card[data-approval-id="${id}"].chat-ap-flash`, { timeout: 5000 });
        await win.evaluate(() => Desk.handleDeepLink({ kind: 'approval', param: 'no-such-approval' }));
        await win.waitForSelector('.toast:has-text("已处理或不存在")');
        await win.click(`.chat-ap-card[data-approval-id="${id}"] [data-action="REJECT"]`);
        await waitIdle(40000);
        assert.equal(await win.getAttribute('.chat-act [data-tool-name="write_file"]', 'data-tool-status'), 'fail');
        assert.ok(!fs.existsSync(path.join(env.home, '.glados', 'workspace', 'chat-e2e-2.txt')), '被拒绝的写入没有发生');
    });

    it('深链接 ?session= / ?new=', async () => {
        const sessions = await win.evaluate(async () => (await Desk.api.get('/api/sessions')).filter((s) => s.key.startsWith('web:')).map((s) => s.key));
        const target = sessions[sessions.length - 1];
        await win.evaluate(() => Desk.nav('settings'));
        await win.evaluate((k) => Desk.nav('chat', { session: k }), target);
        await waitFor((k) => Desk.currentPage === 'chat' && document.querySelector('.chat-msgs:not([hidden])').dataset.session === k, target, 10000);
        await win.evaluate(() => Desk.nav('tasks'));
        const other = sessions[0];
        await win.evaluate((k) => Desk.handleDeepLink({ kind: 'session', param: k }), other);
        await waitFor((k) => document.querySelector('.chat-msgs:not([hidden])').dataset.session === k, other, 10000);
        await win.evaluate(() => Desk.nav('chat', { new: String(Date.now()) }));
        await waitFor(() => !document.querySelector('.chat-msgs:not([hidden]) .chat-msg') && document.activeElement && document.activeElement.classList.contains('chat-input'), null, 10000);
    });

    it('通知：窗口未聚焦时回复结束触发 busyIdle', async () => {
        await win.evaluate(() => { window.__notes = []; Desk.notify = (...a) => { window.__notes.push(a); return Promise.resolve({ shown: true }); }; Desk.state.focused = false; });
        await sendMsg('通知测试');
        await waitIdle();
        const notes = await win.evaluate(() => window.__notes);
        await win.evaluate(() => { Desk.state.focused = true; });
        const n = notes.find((x) => x[0] === 'busyIdle');
        assert.ok(n, '触发了 busyIdle');
        assert.match(n[3], /^glados:\/\/session\//);
    });

    it('全局配置刷新，输入框本轮选择不改顶栏默认值', async () => {
        await win.evaluate(async () => {
            await Desk.api.put('/api/config/agent', { security: { approvalMode: 'AUTO' } });
            await Desk.api.put('/api/config/model', { model: 'mock-model' });
        });
        await waitFor(() => document.querySelector('.chat-tool[data-tool="approval"]').textContent.includes('自动'));
        assert.match(await win.innerText('.chat-tool[data-tool="approval"]'), /自动/);
        assert.match(await win.innerText('.chat-tool[data-tool="model"]'), /mock-model/);
        await win.evaluate(() => { window.__approvalEvents = []; Desk.bus.on('approval:changed', (p) => window.__approvalEvents.push(p.mode)); });
        await win.click('.chat-tool[data-tool="approval"]');
        await win.click('.popover .menu-item:has-text("智能")');
        const evs = await win.evaluate(() => window.__approvalEvents);
        assert.deepEqual(evs, [], '本轮审批选择不广播全局配置事件');
        assert.equal((await win.evaluate(() => Desk.api.get('/api/config/agent'))).security.approvalMode, 'AUTO');
        assert.equal(await win.getAttribute('[data-cap2="approval"]', 'data-mode'), 'AUTO');
    });

    it('后端不可用时给出可读提示，输入内容不丢', async () => {
        await win.evaluate(() => { window.__backendBackup = Desk.state.backend; Desk.state.backend = { state: 'crashed' }; });
        await win.fill('.chat-input', '离线测试');
        await win.press('.chat-input', 'Enter');
        await win.waitForSelector('.toast:has-text("后端服务未运行")');
        assert.equal(await win.inputValue('.chat-input'), '离线测试');
        await win.evaluate(() => { Desk.state.backend = window.__backendBackup; });
        await win.fill('.chat-input', '');
    });

    it('截图：亮色 / 暗色', async () => {
        await win.setViewportSize({ width: 1440, height: 900 }).catch(() => {});
        await win.click('.chat-new');
        await sendMsg('[call:list_dir {"path":"."}] 展示一下界面');
        await waitIdle();
        await sendMsg('再说一句话，顺便确认 **Markdown** 渲染与 `代码` 样式');
        await waitIdle();
        await win.evaluate(() => { document.documentElement.dataset.theme = 'light'; });
        await win.waitForTimeout(400);
        await win.screenshot({ path: '/tmp/chat-light.png' });
        await win.evaluate(() => { document.documentElement.dataset.theme = 'dark'; });
        await win.waitForTimeout(400);
        await win.screenshot({ path: '/tmp/chat-dark.png' });
        const size = await win.evaluate(() => [window.innerWidth, window.innerHeight]);
        assert.ok(size[0] > 0);
    });

    it('页面没有未捕获异常', () => {
        assert.deepEqual(errors, []);
    });
});
