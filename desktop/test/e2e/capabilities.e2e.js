// 能力页验收（需求 §7.5 能力页 / 验收标准 6 / DSK-33）：真实 Electron + 真实后端 jar。
// 市场用本地 http 假 registry（含 zip 下载），不依赖公网；MCP 用本地 http 假 Streamable HTTP 服务器。
const test = require('node:test');
const assert = require('node:assert/strict');
const fs = require('fs');
const http = require('http');
const path = require('path');
const zlib = require('zlib');
const h = require('../support/harness');

// ---------- 夹具 ----------
function crc32(buf) { return zlib.crc32(buf) >>> 0; }

/** 最小 zip 写入（stored，无压缩）：entries = {path: string|Buffer} */
function makeZip(entries) {
    const files = []; const central = []; let offset = 0;
    for (const [name, data] of Object.entries(entries)) {
        const nameBuf = Buffer.from(name); const buf = Buffer.from(data); const crc = crc32(buf);
        const local = Buffer.alloc(30);
        local.writeUInt32LE(0x04034b50, 0); local.writeUInt16LE(20, 4); local.writeUInt16LE(0x0800, 6);
        local.writeUInt32LE(crc, 14); local.writeUInt32LE(buf.length, 18); local.writeUInt32LE(buf.length, 22);
        local.writeUInt16LE(nameBuf.length, 26);
        files.push(local, nameBuf, buf);
        const cd = Buffer.alloc(46);
        cd.writeUInt32LE(0x02014b50, 0); cd.writeUInt16LE(20, 4); cd.writeUInt16LE(20, 6); cd.writeUInt16LE(0x0800, 8);
        cd.writeUInt32LE(crc, 16); cd.writeUInt32LE(buf.length, 20); cd.writeUInt32LE(buf.length, 24);
        cd.writeUInt16LE(nameBuf.length, 28); cd.writeUInt32LE(offset, 42);
        central.push(cd, nameBuf);
        offset += 30 + nameBuf.length + buf.length;
    }
    const cdBuf = Buffer.concat(central);
    const end = Buffer.alloc(22);
    end.writeUInt32LE(0x06054b50, 0); end.writeUInt16LE(Object.keys(entries).length, 8); end.writeUInt16LE(Object.keys(entries).length, 10);
    end.writeUInt32LE(cdBuf.length, 12); end.writeUInt32LE(offset, 16);
    return Buffer.concat([...files, cdBuf, end]);
}

function startFakeRegistry() {
    return new Promise((resolve) => {
        const skillDefs = [
            { name: 'weekly-report', version: '1.0.0', description: '根据本周工作记录生成周报', tags: ['办公'], author: 'acme' },
            { name: 'code-review-helper', version: '1.2.0', description: '按团队规范审查代码变更', tags: ['开发'], author: 'acme' },
            { name: 'sql-helper', version: '2.0.0', description: '把自然语言转成 SQL 并解释', tags: ['开发', '数据'], author: 'dbteam', noVersion: true },
        ];
        let base = '';
        const srv = http.createServer((req, res) => {
            if (req.url === '/registry.json') {
                res.setHeader('Content-Type', 'application/json');
                res.end(JSON.stringify({ skills: skillDefs.map(({ noVersion, ...s }) => ({ ...s, downloadUrl: `${base}/dl/${s.name}.zip` })) }));
            } else if (req.url.startsWith('/dl/')) {
                const name = req.url.slice(4).replace(/\.zip$/, '');
                const def = skillDefs.find((s) => s.name === name);
                if (!def) { res.statusCode = 404; return res.end(); }
                res.setHeader('Content-Type', 'application/zip');
                res.end(makeZip({ [`${name}/SKILL.md`]: `---\nname: ${name}\ndescription: ${def.description}\n${def.noVersion ? '' : `version: ${def.version}\n`}---\n\n# ${name}\n` }));
            } else { res.statusCode = 404; res.end(); }
        });
        srv.listen(0, '127.0.0.1', () => {
            base = `http://127.0.0.1:${srv.address().port}`;
            resolve({ base, url: `${base}/registry.json`, close: () => new Promise((r) => srv.close(r)) });
        });
    });
}

/** 假 MCP 服务器（Streamable HTTP）：initialize / tools/list 返回固定内容，通知回 202。 */
function startFakeMcp() {
    return new Promise((resolve) => {
        const srv = http.createServer((req, res) => {
            let body = '';
            req.on('data', (c) => { body += c; });
            req.on('end', () => {
                let m = {};
                try { m = JSON.parse(body); } catch (_) { /* ignore */ }
                if (m.id === undefined || m.id === null) { res.statusCode = 202; return res.end(); }
                let result = {};
                if (m.method === 'initialize') result = { protocolVersion: '2024-11-05', capabilities: { tools: {} }, serverInfo: { name: 'fake-mcp', version: '0.1.0' } };
                else if (m.method === 'tools/list') {
                    result = { tools: [
                        { name: 'echo', description: '原样返回文本', inputSchema: { type: 'object', properties: { text: { type: 'string', description: '要回显的文本' } }, required: ['text'] } },
                        { name: 'add', description: '两数相加', inputSchema: { type: 'object', properties: { a: { type: 'number' }, b: { type: 'number' } }, required: ['a', 'b'] } },
                    ] };
                }
                res.setHeader('Content-Type', 'application/json');
                res.end(JSON.stringify({ jsonrpc: '2.0', id: m.id, result }));
            });
        });
        srv.listen(0, '127.0.0.1', () => resolve({ url: `http://127.0.0.1:${srv.address().port}/mcp`, close: () => new Promise((r) => srv.close(r)) }));
    });
}

// ---------- 通用操作 ----------
const sel = {
    card: (kind, name) => `.cap-card[data-kind="${kind}"][data-name="${name}"]`,
    modalPrimary: '.modal-foot .btn-primary',
};
const api = (win, fn, ...args) => win.evaluate(fn, ...args);

async function toastText(win, re) {
    await until(win, (src) => [...document.querySelectorAll('.toast')].some((t) => new RegExp(src).test(t.textContent)), re.source, 15000);
}
/** 轮询页面内表达式（waitForFunction 在 Electron 的 CSP 下会被拦截 eval，故自己轮询 evaluate）。 */
async function until(win, fn, arg, timeout = 20000) {
    if (timeout && typeof timeout === 'object') timeout = timeout.timeout || 20000;
    const end = Date.now() + timeout;
    for (;;) {
        const v = await win.evaluate(fn, arg);
        if (v) return v;
        if (Date.now() > end) throw new Error('until 超时：' + fn.toString().slice(0, 120));
        await win.waitForTimeout(150);
    }
}
async function gotoTab(win, id) {
    await win.click(`.cap-page .tab[data-tab="${id}"]`);
    await win.waitForSelector(`.cap-page .tab[data-tab="${id}"][aria-selected="true"]`);
}
async function confirmDialog(win) {
    await win.waitForSelector('.modal .modal-foot .btn-danger');
    await win.click('.modal .modal-foot .btn-danger');
    await win.waitForSelector('.modal .modal-foot .btn-danger', { state: 'detached' });
}
async function shot(win, file, theme) {
    await win.evaluate((t) => { document.documentElement.dataset.theme = t; }, theme);
    await win.waitForTimeout(350);
    await win.screenshot({ path: file });
}

// ---------- 套件 ----------
const ctx = {};

test.before(async () => {
    ctx.env = await h.createEnv();
    ctx.reg = await startFakeRegistry();
    ctx.mcp = await startFakeMcp();
    // macOS 的 os.tmpdir() 位于 /var → /private/var 符号链接下，后端安装器会拒绝含符号链接的技能目录；
    // 把隔离环境里的工作空间改写成 realpath（仍在隔离临时目录内，不触碰真实 ~/.glados）。
    const cfgPath = path.join(ctx.env.home, '.glados', 'config.json');
    const cfg = JSON.parse(fs.readFileSync(cfgPath, 'utf8'));
    ctx.workspace = path.join(fs.realpathSync(ctx.env.home), '.glados', 'workspace');
    fs.mkdirSync(ctx.workspace, { recursive: true });
    cfg.agent = { ...(cfg.agent || {}), workspace: ctx.workspace };
    fs.writeFileSync(cfgPath, JSON.stringify(cfg, null, 2));
    // 预置一个插件（启动即可被发现）
    const pdir = path.join(ctx.workspace, 'plugins', 'demo-plugin');
    fs.mkdirSync(pdir, { recursive: true });
    fs.writeFileSync(path.join(pdir, 'openclaw.plugin.json'), JSON.stringify({ id: 'demo-plugin', name: 'Demo 插件', version: '0.3.0', description: '用于验收的演示插件' }));
    const { app, window } = await h.launch(ctx.env);
    ctx.app = app; ctx.win = window;
    window.on('pageerror', (e) => { ctx.pageErrors = (ctx.pageErrors || []).concat(String(e)); });
    await h.waitForView(window, 'login.html');
    await h.login(window, ctx.env);
    await window.setViewportSize({ width: 1280, height: 800 }).catch(() => {});
    // 首次启动引导会盖住界面：出现就点「稍后再说」
    const ob = await window.waitForSelector('#cap2Onboarding', { timeout: 8000 }).catch(() => null);
    if (ob) {
        await window.click('#cap2Onboarding .cap2ob-foot .btn');
        await window.waitForSelector('#cap2Onboarding', { state: 'detached' });
    }
    await window.click('.nav-item[data-page="capabilities"]');
    await window.waitForSelector('.cap-page');
});

test.after(async () => {
    if (ctx.app) await h.quit(ctx.app);
    if (ctx.reg) await ctx.reg.close();
    if (ctx.mcp) await ctx.mcp.close();
    if (ctx.env) await h.cleanup(ctx.env);
});

test('技能 Tab：内置技能列表渲染，内置项只有「详情」，可预览 SKILL.md', async () => {
    const { win } = ctx;
    await win.waitForSelector('.cap-card[data-kind="skill"]');
    const total = await win.locator('.cap-card[data-kind="skill"]').count();
    assert.ok(total > 0, '应至少有内置技能');
    // 内置技能：无编辑/删除
    const builtin = win.locator('.cap-card[data-kind="skill"]:has(.badge:text("内置"))').first();
    assert.equal(await builtin.locator('.cap-edit, .cap-del').count(), 0);
    await builtin.locator('button:text("详情")').click();
    await win.waitForSelector('.modal .cap-preview');
    assert.ok((await win.textContent('.modal .cap-preview')).trim().length > 0);
    await win.click('.modal .tab:text("源码")');
    assert.ok((await win.textContent('.modal .cap-raw')).includes('---'));
    await win.click('.modal-foot .btn');
    await win.waitForSelector('.modal-backdrop', { state: 'detached' });
});

test('技能：新建（校验）→ 预览 → 编辑保存 → 搜索过滤 → 删除二次确认', async () => {
    const { win } = ctx;
    await win.click('#capAddBtn');
    await win.waitForSelector('.modal [aria-label="技能名称"]');
    // 非法名称：保持弹窗并提示
    await win.fill('.modal [aria-label="技能名称"]', 'bad name!');
    await win.click(sel.modalPrimary);
    await toastText(win, /名称需为/);
    assert.equal(await win.locator('.modal').count(), 1);
    // 合法创建；描述自动写入模板
    await win.fill('.modal [aria-label="技能名称"]', 'e2e-demo');
    await win.fill('.modal [aria-label="技能描述"]', '端到端验收技能');
    const tpl = await win.inputValue('.modal textarea');
    assert.match(tpl, /name: e2e-demo/);
    assert.match(tpl, /description: 端到端验收技能/);
    await win.click('.modal .tab:text("预览")');
    assert.match(await win.textContent('.modal .cap-preview'), /e2e-demo/);
    await win.click(sel.modalPrimary);
    await win.waitForSelector(sel.card('skill', 'e2e-demo'));
    await toastText(win, /已创建/);
    assert.ok(fs.existsSync(path.join(ctx.workspace, 'skills', 'e2e-demo', 'SKILL.md')), '技能应写入隔离工作空间');

    // 重名拦截
    await win.click('#capAddBtn');
    await win.fill('.modal [aria-label="技能名称"]', 'e2e-demo');
    await win.click(sel.modalPrimary);
    await toastText(win, /已存在同名技能/);
    await win.click('.modal-foot .btn:text("取消")');
    await win.waitForSelector('.modal-backdrop', { state: 'detached' });

    // 编辑
    await win.click(`${sel.card('skill', 'e2e-demo')} .cap-edit`);
    await win.waitForSelector('.modal textarea');
    await win.fill('.modal textarea', '---\nname: e2e-demo\ndescription: 已编辑的描述\n---\n\n# 已编辑\n');
    await win.click(sel.modalPrimary);
    await win.waitForSelector(`${sel.card('skill', 'e2e-demo')} :text("已编辑的描述")`);
    const saved = await api(win, () => Desk.api.get('/api/skills/e2e-demo'));
    assert.match(saved.content, /已编辑/);

    // 搜索过滤
    await win.fill('.cap-search', 'e2e-demo');
    await until(win, () => document.querySelectorAll('.cap-card[data-kind="skill"]').length === 1);
    await win.fill('.cap-search', '不存在的关键词zzz');
    await win.waitForSelector('.cap-list .empty');
    await win.fill('.cap-search', '');
    await until(win, () => document.querySelectorAll('.cap-card[data-kind="skill"]').length > 1);

    // 删除：先取消不删，再确认
    await win.click(`${sel.card('skill', 'e2e-demo')} .cap-del`);
    await win.waitForSelector('.modal .modal-foot');
    await win.click('.modal-foot .btn:text("取消")');
    await win.waitForSelector('.modal-backdrop', { state: 'detached' });
    assert.equal(await win.locator(sel.card('skill', 'e2e-demo')).count(), 1);
    await win.click(`${sel.card('skill', 'e2e-demo')} .cap-del`);
    await confirmDialog(win);
    await win.waitForSelector(sel.card('skill', 'e2e-demo'), { state: 'detached' });
    assert.ok(!fs.existsSync(path.join(ctx.workspace, 'skills', 'e2e-demo')));
});

test('插件 Tab：列表 / 启停 / 扫描新插件 / 删除', async () => {
    const { win } = ctx;
    await gotoTab(win, 'plugins');
    await win.waitForSelector(sel.card('plugin', 'demo-plugin'));
    const card = win.locator(sel.card('plugin', 'demo-plugin'));
    assert.match(await card.textContent(), /Demo 插件/);
    assert.match(await card.textContent(), /v0\.3\.0/);
    // 启用：演示插件不是 Node 插件，后端拒绝 → 前端必须显示可读错误，开关回弹，卡片进入错误态（可重试）
    await card.locator('.switch input').click();
    await toastText(win, /未知的插件类型/);
    await until(win, (c) => {
        const el = document.querySelector(c);
        return el && /错误/.test(el.querySelector('.badge').textContent) && !el.querySelector('.switch input').checked
            && /未知的插件类型/.test(el.querySelector('.cap-error-line').textContent) && /重试/.test(el.textContent);
    }, sel.card('plugin', 'demo-plugin'));
    // 新放入的插件通过「扫描」发现
    const p2 = path.join(ctx.workspace, 'plugins', 'scanned-plugin');
    fs.mkdirSync(p2, { recursive: true });
    fs.writeFileSync(path.join(p2, 'openclaw.plugin.json'), JSON.stringify({ id: 'scanned-plugin', name: '扫描发现插件', version: '1.0.0' }));
    await win.click('.cap-toolbar button:text("扫描插件目录")');
    await win.waitForSelector(sel.card('plugin', 'scanned-plugin'));
    await toastText(win, /扫描完成/);
    // 搜索
    await win.fill('.cap-search', '扫描发现');
    await until(win, () => document.querySelectorAll('.cap-card[data-kind="plugin"]').length === 1);
    await win.fill('.cap-search', '');
    // 删除
    await win.click(`${sel.card('plugin', 'scanned-plugin')} .cap-del`);
    await confirmDialog(win);
    await win.waitForSelector(sel.card('plugin', 'scanned-plugin'), { state: 'detached' });
    assert.ok(!fs.existsSync(p2), '插件目录应被删除');
    // 非 ClawHub 模式：安装插件给出放入目录+扫描的指引
    await win.click('#capAddBtn');
    await win.waitForSelector('.modal');
    assert.match(await win.textContent('.modal'), /plugins 文件夹/);
    await win.click('.modal-foot .btn:text("关闭")');
    await win.waitForSelector('.modal-backdrop', { state: 'detached' });
});

test('MCP Tab：添加（stdio / 远程）→ 测试连接与工具列表 → 启停 → 编辑 → 总开关 → 删除', async () => {
    const { win } = ctx;
    await gotoTab(win, 'mcp');
    await win.waitForSelector('.cap-list .empty');
    // 添加本地命令服务器（配置层面）：只需名称 + 一行命令，含引号的参数被正确拆分
    await win.click('#capAddBtn');
    await win.waitForSelector('.modal [aria-label="名称"]');
    await win.fill('.modal [aria-label="名称"]', 'local-cmd');
    await win.click(sel.modalPrimary);
    await toastText(win, /请填写启动命令/);
    await win.fill('.modal [aria-label="启动命令"]', 'npx -y @scope/server-demo "/tmp/my dir"');
    await win.click(sel.modalPrimary);
    await win.waitForSelector(sel.card('mcp', 'local-cmd'));
    let cfg = await api(win, () => Desk.api.get('/api/mcp'));
    const s = cfg.servers.find((x) => x.name === 'local-cmd');
    assert.equal(s.type, 'stdio');
    assert.equal(s.command, 'npx');
    assert.deepEqual(s.args, ['-y', '@scope/server-demo', '/tmp/my dir']);
    assert.equal(s.enabled, true);
    assert.match(await win.textContent(sel.card('mcp', 'local-cmd')), /未检测/);
    // 编辑弹窗把命令还原成一行
    await win.click(`${sel.card('mcp', 'local-cmd')} .cap-edit`);
    await win.waitForSelector('.modal [aria-label="启动命令"]');
    assert.equal(await win.inputValue('.modal [aria-label="启动命令"]'), 'npx -y @scope/server-demo "/tmp/my dir"');
    await win.click('.modal-foot .btn:text("取消")');
    await win.waitForSelector('.modal-backdrop', { state: 'detached' });

    // 添加可用的远程服务器（地址自动识别为 Streamable HTTP）
    await win.click('#capAddBtn');
    await win.waitForSelector('.modal [aria-label="名称"]');
    await win.fill('.modal [aria-label="名称"]', 'fake-mcp');
    await win.click('.modal .tab:text("远程服务")');
    await win.fill('.modal [aria-label="服务地址"]', ctx.mcp.url);
    await win.click(sel.modalPrimary);
    await win.waitForSelector(sel.card('mcp', 'fake-mcp'));
    cfg = await api(win, () => Desk.api.get('/api/mcp'));
    assert.equal(cfg.servers.find((x) => x.name === 'fake-mcp').type, 'streamable-http');

    // 测试连接 → 已连接 · 2 个工具 → 工具列表
    await win.click(`${sel.card('mcp', 'fake-mcp')} button:text("测试")`);
    await win.waitForSelector(`${sel.card('mcp', 'fake-mcp')} :text("已连接")`, { timeout: 30000 });
    assert.match(await win.textContent(sel.card('mcp', 'fake-mcp')), /2 个工具/);
    await win.click(`${sel.card('mcp', 'fake-mcp')} .cap-tools-link`);
    await win.waitForSelector('.modal .cap-tool');
    const toolText = await win.textContent('.modal');
    assert.match(toolText, /echo/); assert.match(toolText, /add/); assert.match(toolText, /text\*/);
    await win.click('.modal-foot .btn');
    await win.waitForSelector('.modal-backdrop', { state: 'detached' });

    // 添加远程服务器（端口不可达）→ 测试失败有可读状态
    await win.click('#capAddBtn');
    await win.waitForSelector('.modal [aria-label="名称"]');
    await win.fill('.modal [aria-label="名称"]', 'remote-bad');
    await win.click('.modal .tab:text("远程服务")');
    await win.fill('.modal [aria-label="服务地址"]', 'ftp://nope');
    await win.click(sel.modalPrimary);
    await toastText(win, /http:\/\/ 或 https:\/\//);
    await win.fill('.modal [aria-label="服务地址"]', 'http://127.0.0.1:1/mcp');
    await win.click(sel.modalPrimary);
    await win.waitForSelector(sel.card('mcp', 'remote-bad'));
    const bad = (await api(win, () => Desk.api.get('/api/mcp'))).servers.find((x) => x.name === 'remote-bad');
    assert.equal(bad.type, 'streamable-http');
    await win.click(`${sel.card('mcp', 'remote-bad')} button:text("测试")`);
    await win.waitForSelector(`${sel.card('mcp', 'remote-bad')} :text("连接失败")`, { timeout: 40000 });

    // 编辑描述（高级项折叠里）
    await win.click(`${sel.card('mcp', 'fake-mcp')} .cap-edit`);
    await win.waitForSelector('.modal details');
    await win.click('.modal details summary');
    await win.fill('.modal [aria-label="描述"]', '验收用假 MCP');
    await win.click(sel.modalPrimary);
    await win.waitForSelector(`${sel.card('mcp', 'fake-mcp')} :text("验收用假 MCP")`);

    // 单服务器启停
    await win.locator(`${sel.card('mcp', 'fake-mcp')} .switch input`).click();
    await until(win, (c) => { const e = document.querySelector(c); return e && !e.querySelector('.switch input').checked; }, sel.card('mcp', 'fake-mcp'));
    assert.equal((await api(win, () => Desk.api.get('/api/mcp'))).servers.find((x) => x.name === 'fake-mcp').enabled, false);
    await win.locator(`${sel.card('mcp', 'fake-mcp')} .switch input`).click();
    await until(win, (c) => { const e = document.querySelector(c); return e && e.querySelector('.switch input').checked; }, sel.card('mcp', 'fake-mcp'));

    // 总开关：后端默认关闭 → 顶部提示 → 打开 → 关闭
    assert.equal((await api(win, () => Desk.api.get('/api/mcp'))).enabled, false);
    await win.waitForSelector('.cap-mcp-off');
    await win.locator('.cap-global .switch input').click();
    await win.waitForSelector('.cap-mcp-off', { state: 'detached' });
    assert.equal((await api(win, () => Desk.api.get('/api/mcp'))).enabled, true);
    await win.locator('.cap-global .switch input').click();
    await win.waitForSelector('.cap-mcp-off');
    assert.equal((await api(win, () => Desk.api.get('/api/mcp'))).enabled, false);
    await win.click('.cap-mcp-off .cap-mcp-on');
    await win.waitForSelector('.cap-mcp-off', { state: 'detached' });
    assert.equal((await api(win, () => Desk.api.get('/api/mcp'))).enabled, true);

    // 搜索 + 截图（亮/暗）
    await win.fill('.cap-search', 'fake');
    await until(win, () => document.querySelectorAll('.cap-card[data-kind="mcp"]').length === 1);
    await win.fill('.cap-search', '');
    await shot(win, '/tmp/capabilities-mcp-light.png', 'light');
    await shot(win, '/tmp/capabilities-mcp-dark.png', 'dark');
    await win.evaluate(() => { document.documentElement.dataset.theme = 'light'; });

    // 删除
    for (const n of ['remote-bad', 'fake-mcp', 'local-cmd']) {
        await win.click(`${sel.card('mcp', n)} .cap-del`);
        await confirmDialog(win);
        await win.waitForSelector(sel.card('mcp', n), { state: 'detached' });
    }
    assert.equal((await api(win, () => Desk.api.get('/api/mcp'))).servers.length, 0);
});

test('技能市场：未配置空态 → 前往配置 → 不可达友好空态 → 配置假 registry → 列表/搜索/分类 → 一键下载 → 卸载', async () => {
    const { win } = ctx;
    await gotoTab(win, 'skills');
    await win.click('#capMarketBtn');
    await win.waitForSelector('.cap-market');
    // 1) 未配置 registry：友好空态 + 前往配置
    await win.waitForSelector('.cap-market :text("尚未配置技能市场")');
    await win.click('#capMkGoCfg');
    await win.waitForSelector('#capMkUrl');
    // 2) 配成不可达地址：保存后（服务端同步失败）显示友好空态，不报堆栈
    await win.fill('#capMkUrl', 'http://127.0.0.1:1/registry.json');
    await win.click('#capMkSave');
    await win.waitForSelector('.cap-market :text("技能市场暂时无法访问")', { timeout: 30000 });
    const emptyText = await win.textContent('.cap-mk-list');
    assert.ok(!/at com\.|Exception|\.java/.test(emptyText), '不应泄露堆栈：' + emptyText);
    assert.ok(await win.locator('#capMkRetry').count() === 1);
    // 3) 前往配置 → 假 registry
    await win.click('.cap-mk-list #capMkGoCfg');
    await win.fill('#capMkUrl', ctx.reg.url);
    await win.click('#capMkSave');
    await win.waitForSelector('.cap-mk-item[data-name="weekly-report"]', { timeout: 30000 });
    assert.equal(await win.locator('.cap-mk-item').count(), 3);
    assert.equal(await win.locator('.cap-mk-item[data-status="not_installed"]').count(), 3);
    // 搜索过滤
    await win.fill('.cap-market .cap-mk-bar input', 'sql');
    await until(win, () => document.querySelectorAll('.cap-mk-item').length === 1);
    await win.fill('.cap-market .cap-mk-bar input', '');
    // 分类过滤
    await win.selectOption('.cap-mk-cat', '开发');
    await until(win, () => document.querySelectorAll('.cap-mk-item').length === 2);
    await win.selectOption('.cap-mk-cat', '');
    await until(win, () => document.querySelectorAll('.cap-mk-item').length === 3);
    await shot(win, '/tmp/capabilities-market-light.png', 'light');
    await shot(win, '/tmp/capabilities-market-dark.png', 'dark');
    await win.evaluate(() => { document.documentElement.dataset.theme = 'light'; });

    // 4) 一键下载 → 立即反馈 + 已安装
    const item = '.cap-mk-item[data-name="weekly-report"]';
    await win.click(`${item} .cap-mk-install`);
    await until(win, (c) => {
        const el = document.querySelector(c);
        if (!el) return false;
        const err = el.querySelector('.cap-error-line');
        if (err) return 'ERR:' + err.textContent;
        return el.dataset.status === 'installed' ? 'OK' : false;
    }, item, 30000).then((v) => assert.equal(v, 'OK', String(v)), async (e) => {
        throw new Error(e.message + ' | 市场弹窗：' + (await win.textContent('.cap-market')).slice(-200) + ' | toasts: ' + (await win.evaluate(() => [...document.querySelectorAll('.toast')].map((t) => t.textContent).join(' / '))));
    });
    await toastText(win, /安装成功/);
    assert.ok(fs.existsSync(path.join(ctx.workspace, 'skills', 'weekly-report', 'SKILL.md')));
    // 刷新同步
    await win.click('#capMkRefresh');
    await toastText(win, /技能列表已刷新/);
    await win.waitForSelector(`${item}[data-status="installed"]`);
    // 关闭弹窗后技能列表里出现该技能（来源：工作空间）
    await win.click('.cap-market .modal-foot .btn');
    await win.waitForSelector('.cap-market', { state: 'detached' });
    await win.waitForSelector(sel.card('skill', 'weekly-report'));
    assert.match(await win.textContent(sel.card('skill', 'weekly-report')), /工作空间/);

    // 4b) 包内没写 version 的技能：安装后也应显示「已安装」
    const item2 = '.cap-mk-item[data-name="sql-helper"]';
    await win.click('#capMarketBtn');
    await win.waitForSelector(`${item2}[data-status="not_installed"]`, { timeout: 30000 }).catch(async (e) => {
        const dbg = await win.evaluate(() => {
            const mk = document.querySelector('.cap-market');
            return {
                hasModal: !!mk,
                modalText: mk ? mk.textContent.slice(0, 400) : 'NO MODAL',
                itemCount: document.querySelectorAll('.cap-mk-item').length,
                statuses: [...document.querySelectorAll('.cap-mk-item')].map((x) => x.dataset.name + '=' + x.dataset.status),
                empties: [...document.querySelectorAll('.cap-mk-list .empty-title')].map((x) => x.textContent),
            };
        });
        throw new Error(e.message.split('\n')[0] + ' DBG:' + JSON.stringify(dbg));
    });
    await win.click(`${item2} .cap-mk-install`);
    await win.waitForSelector(`${item2}[data-status="installed"]`, { timeout: 30000 });
    await win.click(`${item2} .cap-mk-uninstall`);
    await confirmDialog(win);
    await win.waitForSelector(`${item2}[data-status="not_installed"]`, { timeout: 30000 });
    await win.click('.cap-market .modal-foot .btn');
    await win.waitForSelector('.cap-market', { state: 'detached' });

    // 5) 卸载
    await win.click('#capMarketBtn');
    await win.waitForSelector(`${item}[data-status="installed"]`, { timeout: 30000 });
    await win.click(`${item} .cap-mk-uninstall`);
    await confirmDialog(win);
    await win.waitForSelector(`${item}[data-status="not_installed"]`, { timeout: 30000 });
    assert.ok(!fs.existsSync(path.join(ctx.workspace, 'skills', 'weekly-report')));
    await win.click('.cap-market .modal-foot .btn');
    await win.waitForSelector(sel.card('skill', 'weekly-report'), { state: 'detached' });
});

test('深链接参数：?tab=mcp 切换 Tab；?market=1 直接打开市场弹窗', async () => {
    const { win } = ctx;
    await win.evaluate(() => Desk.nav('capabilities', { tab: 'mcp' }));
    await win.waitForSelector('.cap-page .tab[data-tab="mcp"][aria-selected="true"]');
    await win.evaluate(() => Desk.nav('capabilities', { tab: 'skills', market: '1' }));
    await win.waitForSelector('.cap-market');
    assert.equal(await win.locator('.cap-market').count(), 1);
    await win.click('.cap-market .modal-foot .btn');
    await win.waitForSelector('.cap-market', { state: 'detached' });
});

test('技能页亮/暗截图 + 页面无脚本错误', async () => {
    const { win } = ctx;
    await win.evaluate(() => Desk.nav('capabilities', { tab: 'skills' }));
    await win.waitForSelector('.cap-card[data-kind="skill"]');
    await shot(win, '/tmp/capabilities-light.png', 'light');
    await shot(win, '/tmp/capabilities-dark.png', 'dark');
    await win.evaluate(() => { delete document.documentElement.dataset.theme; });
    assert.deepEqual(ctx.pageErrors || [], []);
});
