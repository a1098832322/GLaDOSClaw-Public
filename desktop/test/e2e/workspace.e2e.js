// 工作空间页 E2E：真实 Electron + 真实后端 jar（隔离 HOME）。
// 运行：cd desktop && node --test test/e2e/workspace.e2e.js
//
// 后端以「团队模式」启动（tester 与 alice 两个用户、guest 角色看不到他人会话），这样才能触发真实的
// 隔离规则：他人上传的 uploads/ 附件 403、DREAMS.md 备份文件 403 且不出现在列表里。
const { test, before, after } = require('node:test');
const assert = require('node:assert/strict');
const fs = require('fs');
const path = require('path');
const h = require('../support/harness.js');

let env; let app; let window; let ws;
const consoleErrors = [];

const row = (p) => `.ws-row[data-path="${p}"]`;
const wsFile = (...p) => path.join(ws, ...p);
const PNG = Buffer.from('iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mP8z8BQDwAEhQGAhKmMIQAAAABJRU5ErkJggg==', 'base64');

function seed() {
    fs.mkdirSync(wsFile('notes'), { recursive: true });
    fs.mkdirSync(wsFile('src'), { recursive: true });
    fs.mkdirSync(wsFile('big'), { recursive: true });
    fs.mkdirSync(wsFile('uploads'), { recursive: true });
    fs.mkdirSync(wsFile('state'), { recursive: true });
    fs.writeFileSync(wsFile('README.md'), '# 项目说明\n\n这是 **Markdown** 预览。\n\n- 条目一\n- 条目二\n');
    fs.writeFileSync(wsFile('notes', 'todo.txt'), 'line1\nline2\nline3\nline4\nline5\n');
    fs.writeFileSync(wsFile('notes', 'gone.txt'), 'will be deleted\nbye\n');
    fs.writeFileSync(wsFile('src', 'Main.java'), 'public class Main {\n    public static void main(String[] a) {\n        System.out.println("hi");\n    }\n}\n');
    fs.writeFileSync(wsFile('pic.png'), PNG);
    fs.writeFileSync(wsFile('data.bin'), Buffer.from([1, 2, 3, 0, 4, 5, 0, 6]));
    fs.writeFileSync(wsFile('report.pdf'), '%PDF-1.4\n%fake\n');
    fs.writeFileSync(wsFile('DREAMS.md'), '# 梦境日记\n\n- 今天很安静\n');
    fs.writeFileSync(wsFile('DREAMS.md.bak-123'), '# 备份\n全部用户的日记\n');
    // 他人上传的附件：归属 alice，tester 无权读取
    fs.writeFileSync(wsFile('uploads', 'alice-secret.png'), PNG);
    fs.writeFileSync(wsFile('state', 'attachment-ownership.json'), JSON.stringify([
        { path: 'uploads/alice-secret.png', owner: 'alice', name: 'secret.png', uploadedAt: Date.now() }]));
    // 大目录：3000 项，mtime 调到很久以前，避免挤占「最近变更」
    const old = new Date('2020-01-01T00:00:00Z');
    for (let i = 0; i < 3000; i++) {
        const f = wsFile('big', `file${String(i).padStart(4, '0')}.txt`);
        fs.writeFileSync(f, 'x');
        fs.utimesSync(f, old, old);
    }
}

async function openPage(params) {
    await window.evaluate((p) => Desk.nav('workspace', p), params || {});
    await window.waitForSelector('.ws-page', { state: 'visible' });
}
const scanIdle = () => until(() => { const s = Desk.workspace._state; return s.firstDone && !s.scan.running; }, null, 30000);

// 页面 CSP 禁止 unsafe-eval，Playwright 的 waitForFunction 会失败，改用 evaluate 轮询
async function until(fn, arg, timeout = 15000) {
    const end = Date.now() + timeout;
    let last;
    while (Date.now() < end) {
        last = await window.evaluate(fn, arg);
        if (last) return last;
        await new Promise((r) => setTimeout(r, 100));
    }
    throw new Error('until 超时：' + fn.toString().slice(0, 120));
}
const touchFuture = (f, sec = 5) => { const t = new Date(Date.now() + sec * 1000); fs.utimesSync(f, t, t); };

before(async () => {
    env = await h.createEnv({
        mockLlm: true,
        config: {
            team: {
                enabled: true,
                users: { tester: { role: 'guest' }, alice: { role: 'guest' } },
                roles: { guest: { sessionsOthers: 'none', agents: [], scopes: ['operator.read', 'operator.write'], sandbox: 'inherit' } },
            },
        },
    });
    ws = path.join(env.home, '.glados', 'workspace');
    fs.mkdirSync(ws, { recursive: true });
    seed();
    ({ app, window } = await h.launch(env));
    window.on('console', (m) => { if (m.type() === 'error') consoleErrors.push(m.text()); });
    window.on('pageerror', (e) => consoleErrors.push('pageerror: ' + e.message));
    await h.waitForView(window, 'login.html');
    await h.login(window, env);
    await window.waitForSelector('#nav .nav-item');
    // 全新环境首次进入会弹出首次启动引导（其他页面的功能），先点「稍后再说」关掉，避免挡住点击
    const ob = await window.waitForSelector('#cap2Onboarding', { timeout: 8000 }).catch(() => null);
    if (ob) {
        await window.click('#cap2Onboarding button:has-text("稍后再说")');
        await window.waitForSelector('#cap2Onboarding', { state: 'detached' });
    }
});

after(async () => {
    if (app) await h.quit(app);
    if (env) await h.cleanup(env);
});

test('diff 引擎：行号、增删统计、上下文分块', async () => {
    const r = await window.evaluate(() => {
        const d = Desk.workspace.lineDiff('a\nb\nc\nd\ne\nf\ng\nh\ni\nj\n', 'a\nB\nc\nd\ne\nf\ng\nh\ni\nj\nk\n');
        return { added: d.added, removed: d.removed, hunks: d.hunks.map((x) => ({ header: x.header, n: x.lines.length })) };
    });
    assert.equal(r.added, 2);
    assert.equal(r.removed, 1);
    assert.equal(r.hunks.length, 2);
    assert.match(r.hunks[0].header, /^@@ -1,\d+ \+1,\d+ @@$/);
});

test('文件树：根目录、相对路径、日记备份文件不暴露', async () => {
    await openPage();
    await window.waitForSelector(row('README.md'));
    for (const n of ['notes', 'src', 'big', 'uploads', 'README.md', 'pic.png', 'DREAMS.md']) {
        assert.equal(await window.locator(row(n)).count(), 1, n);
    }
    assert.equal(await window.locator(row('DREAMS.md.bak-123')).count(), 0, '后端不应列出日记备份文件');
    const rootText = await window.textContent('.ws-root-path');
    assert.equal(fs.realpathSync(rootText), fs.realpathSync(ws));
    // 侧栏目录行显示相对名而不是绝对路径
    assert.equal((await window.textContent(`${row('notes')} .ws-name`)).trim(), 'notes');
});

test('懒加载：展开目录才请求其子项', async () => {
    await window.evaluate(() => {
        window.__calls = [];
        const orig = Desk.api.get;
        Desk.api.get = (p) => { window.__calls.push(p); return orig(p); };
    });
    assert.equal(await window.locator(row('notes/todo.txt')).count(), 0);
    await window.click(row('notes'));
    await window.waitForSelector(row('notes/todo.txt'));
    const calls = await window.evaluate(() => window.__calls.filter((c) => c.startsWith('/api/workspace/files')));
    assert.ok(calls.some((c) => c.includes('path=notes')), '应请求 notes');
    assert.ok(!calls.some((c) => c.includes('path=big') || c.includes('path=src')), '不应预取其他目录');
    // 再点一次折叠
    await window.click(row('notes'));
    await window.waitForSelector(row('notes/todo.txt'), { state: 'detached' });
    await window.click(row('notes'));
    await window.waitForSelector(row('notes/todo.txt'));
});

test('大目录（3000 项）虚拟化：DOM 行数有限，可滚到末尾', async () => {
    await window.click(row('big'));
    await window.waitForSelector(row('big/file0000.txt'));
    const info = await window.evaluate(() => ({
        rendered: document.querySelectorAll('.ws-row').length,
        spacer: parseInt(document.querySelector('.ws-spacer').style.height, 10),
    }));
    assert.ok(info.rendered < 120, `渲染行数应受控，实际 ${info.rendered}`);
    assert.ok(info.spacer >= 3000 * 28, `占位高度应覆盖全部行，实际 ${info.spacer}`);
    await window.evaluate(() => { const s = document.querySelector('.ws-tree-scroll'); s.scrollTop = s.scrollHeight; });
    await window.waitForSelector(row('big/file2999.txt'));
    await window.evaluate(() => { document.querySelector('.ws-tree-scroll').scrollTop = 0; });
    await window.click(row('big'));
    await window.waitForSelector(row('big/file0000.txt'), { state: 'detached' });
});

test('预览：代码（行号等宽）、Markdown 渲染/源码、图片、二进制与 PDF 信息卡', async () => {
    await window.click(row('src'));
    await window.waitForSelector(row('src/Main.java'));
    await window.click(row('src/Main.java'));
    await window.waitForSelector('.ws-lines .ws-line');
    assert.equal(await window.locator('.ws-lines .ws-line').count(), 5);
    assert.match(await window.textContent('.ws-pv-title'), /src\/Main\.java/);
    assert.match(await window.textContent('.ws-lines'), /System\.out\.println/);

    await window.click(row('README.md'));
    await window.waitForSelector('.ws-md h1');
    assert.equal((await window.textContent('.ws-md h1')).trim(), '项目说明');
    assert.equal(await window.locator('.ws-md li').count(), 2);
    await window.click('.ws-mini-tabs .tab:has-text("源码")');
    await window.waitForSelector('.ws-lines .ws-line');
    assert.match(await window.textContent('.ws-lines'), /# 项目说明/);

    await window.click(row('pic.png'));
    await window.waitForSelector('img.ws-img');
    assert.doesNotMatch(await window.textContent('.ws-pv-head'), /null|undefined/);
    await until(() => { const i = document.querySelector('img.ws-img'); return i && i.complete && i.naturalWidth === 1; });

    await window.click(row('data.bin'));
    await window.waitForSelector('.ws-info');
    assert.match(await window.textContent('.ws-info'), /二进制文件/);
    assert.equal(await window.locator('[data-act="download"]').count(), 0, '无法下载的类型不应显示下载按钮');

    await window.click(row('report.pdf'));
    await window.waitForSelector('.ws-info');
    assert.match(await window.textContent('.ws-info'), /PDF/);
    assert.equal(await window.locator('.ws-info button:has-text("下载")').count(), 1);
});

test('受限路径：他人附件 403 给友好提示；DREAMS.md 备份被后端拒绝；.. 深链被挡', async () => {
    // 后端真实规则
    const raw = await window.evaluate(async () => {
        const out = {};
        for (const [k, u] of Object.entries({
            otherUpload: '/api/files/uploads/alice-secret.png',
            rawUploads: '/api/workspace/raw?path=uploads%2Falice-secret.png',
            diaryBak: '/api/workspace/content?path=DREAMS.md.bak-123',
            outside: '/api/workspace/content?path=..%2F..%2Fetc%2Fpasswd',
        })) { const r = await Desk.api.fetch(u); out[k] = r.status; }
        return out;
    });
    assert.deepEqual(raw, { otherUpload: 403, rawUploads: 403, diaryBak: 403, outside: 403 });

    // UI：点开 uploads 下他人的文件
    await window.click(row('uploads'));
    await window.waitForSelector(row('uploads/alice-secret.png'));
    await window.click(row('uploads/alice-secret.png'));
    await window.waitForSelector('.ws-pv-error');
    const msg = await window.textContent('.ws-pv-error');
    assert.match(msg, /无权访问该附件/);
    assert.doesNotMatch(msg, /Access denied|Exception|at com\./);
    assert.equal(await window.locator('[data-act="download"]').count(), 0);

    // 深链 ..
    await window.evaluate(() => Desk.workspace.openPath('../../etc/passwd'));
    await window.waitForSelector('.toast:has-text("不能包含")');
    // 不存在 / 被隐藏的路径
    await window.evaluate(() => Desk.workspace.openPath('DREAMS.md.bak-123'));
    await window.waitForSelector('.toast:has-text("找不到 DREAMS.md.bak-123")');

    // DREAMS.md 本身可读（单用户视图），并带自动维护说明
    await window.click(row('DREAMS.md'));
    await window.waitForSelector('.ws-note');
    assert.match(await window.textContent('.ws-note'), /梦境日记/);
});

test('?path= 深链：展开祖先并预览', async () => {
    await window.evaluate(() => Desk.nav('chat'));
    await window.evaluate(() => Desk.nav('workspace', { path: 'src/Main.java' }));
    await window.waitForSelector('.ws-lines .ws-line');
    assert.match(await window.textContent('.ws-pv-title'), /Main\.java/);
    assert.equal(await window.locator(`${row('src/Main.java')}.selected`).count(), 1);
    // 绝对路径也能折算成相对路径
    await window.evaluate((p) => Desk.workspace.openPath(p), path.join(fs.realpathSync(ws), 'notes', 'todo.txt'));
    await until(() => (document.querySelector('.ws-pv-title')?.textContent || '').includes('todo.txt'));
});

test('新建文件夹 / 重命名 / 删除（含重名校验与二次确认）', async () => {
    // 新建：右键 notes → 新建文件夹
    await window.click(row('notes'), { button: 'right' });
    await window.click('.popover .menu-item:has-text("新建文件夹")');
    await window.fill('.modal input', 'sub');
    await window.click('.modal .btn-primary');
    await window.waitForSelector(row('notes/sub'));
    assert.ok(fs.statSync(wsFile('notes', 'sub')).isDirectory());

    // 重名：再建同名应被前端拦下
    await window.click(row('notes'), { button: 'right' });
    await window.click('.popover .menu-item:has-text("新建文件夹")');
    await window.fill('.modal input', 'sub');
    await window.click('.modal .btn-primary');
    await window.waitForSelector('.toast:has-text("已存在")');

    // 重命名文件（⋯ 菜单）
    await window.hover(row('notes/todo.txt'));
    await window.click(`${row('notes/todo.txt')} .ws-more`);
    await window.click('.popover .menu-item:has-text("重命名")');
    await window.fill('.modal input', 'todo-renamed.txt');
    await window.click('.modal .btn-primary');
    await window.waitForSelector(row('notes/todo-renamed.txt'));
    assert.ok(fs.existsSync(wsFile('notes', 'todo-renamed.txt')));
    assert.ok(!fs.existsSync(wsFile('notes', 'todo.txt')));
    // 重命名成已有名称
    await window.click(row('notes/todo-renamed.txt'), { button: 'right' });
    await window.click('.popover .menu-item:has-text("重命名")');
    await window.fill('.modal input', 'gone.txt');
    await window.click('.modal .btn-primary');
    await window.waitForSelector('.toast:has-text("“gone.txt”已存在")');

    // 删除：先取消，文件还在；再确认
    await window.click(row('notes/gone.txt'), { button: 'right' });
    await window.click('.popover .menu-item:has-text("删除")');
    await window.waitForSelector('.modal');
    assert.match(await window.textContent('.modal'), /无法撤销/);
    await window.click('.modal .btn:has-text("取消")');
    assert.ok(fs.existsSync(wsFile('notes', 'gone.txt')));
    await window.click(row('notes/gone.txt'), { button: 'right' });
    await window.click('.popover .menu-item:has-text("删除")');
    await window.click('.modal .btn-danger');
    await window.waitForSelector(row('notes/gone.txt'), { state: 'detached' });
    assert.ok(!fs.existsSync(wsFile('notes', 'gone.txt')));

    // 删除目录（递归）
    await window.click(row('notes/sub'), { button: 'right' });
    await window.click('.popover .menu-item:has-text("删除")');
    await window.click('.modal .btn-danger');
    await window.waitForSelector(row('notes/sub'), { state: 'detached' });
    assert.ok(!fs.existsSync(wsFile('notes', 'sub')));
});

test('上传：原生选择器、拖放、同名冲突、二进制附件与不支持类型', async () => {
    // 选中 notes 目录作为上传目标，用原生选择器（stub dialog）
    await window.click(row('notes'));
    await window.waitForSelector(row('notes/todo-renamed.txt'), { state: 'detached' }).catch(() => {});
    const tmp = path.join(env.root, 'pick');
    fs.mkdirSync(tmp, { recursive: true });
    fs.writeFileSync(path.join(tmp, 'picked.md'), '# picked\nhello\n');
    fs.writeFileSync(path.join(tmp, 'logo.png'), PNG);
    fs.writeFileSync(path.join(tmp, 'archive.zip'), Buffer.from([80, 75, 3, 4, 0, 0, 0]));
    await app.evaluate(({ dialog }, files) => { dialog.showOpenDialog = async () => ({ canceled: false, filePaths: files }); },
        ['picked.md', 'logo.png', 'archive.zip'].map((f) => path.join(tmp, f)));
    await window.click('#wsUpload');
    await window.waitForSelector('.ws-strip:not([hidden]) .ws-strip-lines:has-text("上传完成")', { timeout: 20000 });
    const strip = await window.textContent('.ws-strip');
    assert.doesNotMatch(strip, /null|undefined/);
    assert.match(strip, /成功 2 个，未成功 1 个/);
    assert.match(strip, /picked\.md/);
    assert.match(strip, /作为附件存入 uploads\//);
    assert.match(strip, /不支持的类型/);
    // 文本落到所选目录；二进制进了 uploads/ 且被后端改名
    assert.equal(fs.readFileSync(wsFile('notes', 'picked.md'), 'utf8'), '# picked\nhello\n');
    const ups = fs.readdirSync(wsFile('uploads')).filter((f) => f.endsWith('.png') && f !== 'alice-secret.png');
    assert.equal(ups.length, 1);
    await window.waitForSelector(row('notes/picked.md'));

    // 同名冲突：保留两者
    await window.evaluate(() => { Desk.workspace.uploadFiles([new File(['# v2\n'], 'picked.md')], 'notes'); });
    await window.waitForSelector('.modal:has-text("同名文件")');
    await window.click('.modal .btn:has-text("保留两者")');
    await window.waitForSelector('.ws-strip-lines:has-text("picked (1).md")');
    assert.equal(fs.readFileSync(wsFile('notes', 'picked.md'), 'utf8'), '# picked\nhello\n');
    assert.equal(fs.readFileSync(wsFile('notes', 'picked (1).md'), 'utf8'), '# v2\n');

    // 同名冲突：覆盖
    await window.evaluate(() => { Desk.workspace.uploadFiles([new File(['# v3\n'], 'picked.md')], 'notes'); });
    await window.waitForSelector('.modal:has-text("同名文件")');
    await window.click('.modal .btn-danger');
    await until(() => /成功 1 个/.test(document.querySelector('.ws-strip').textContent));
    assert.equal(fs.readFileSync(wsFile('notes', 'picked.md'), 'utf8'), '# v3\n');

    // 同名冲突：跳过
    await window.evaluate(() => { Desk.workspace.uploadFiles([new File(['# v4\n'], 'picked.md')], 'notes'); });
    await window.waitForSelector('.modal:has-text("同名文件")');
    await window.click('.modal .btn:has-text("跳过")');
    await until(() => /已跳过/.test(document.querySelector('.ws-strip').textContent));
    assert.equal(fs.readFileSync(wsFile('notes', 'picked.md'), 'utf8'), '# v3\n');

    // 拖放：向页面根派发带文件的 drop 事件，目标是当前选中目录（notes）
    await window.evaluate(() => {
        const dt = new DataTransfer();
        dt.items.add(new File(['dropped!\n'], 'dropped.txt'));
        const root = document.querySelector('section[data-page="workspace"]');
        root.dispatchEvent(new DragEvent('dragenter', { dataTransfer: dt, bubbles: true, cancelable: true }));
        root.dispatchEvent(new DragEvent('drop', { dataTransfer: dt, bubbles: true, cancelable: true }));
    });
    await window.waitForSelector(row('notes/dropped.txt'));
    assert.equal(fs.readFileSync(wsFile('notes', 'dropped.txt'), 'utf8'), 'dropped!\n');
    assert.equal(await window.locator('.ws-drop:not([hidden])').count(), 0);
});

test('最近变更：基线 → 修改/新增/删除后刷新得到 diff（行号、+N −M、着色）', async () => {
    await scanIdle();
    // 基线里有 README.md / src/Main.java；改前者、新建一个、删除后者
    const readme = wsFile('README.md');
    fs.writeFileSync(readme, '# 项目说明\n\n这是 CHANGED 预览。\n\n- 条目一\n- 条目二\n- 条目三\n');
    touchFuture(readme, 5);
    fs.writeFileSync(wsFile('notes', 'brand-new.md'), '# new\nsecond\n');
    touchFuture(wsFile('notes', 'brand-new.md'), 6);
    fs.unlinkSync(wsFile('src', 'Main.java'));

    await window.click('#wsTabChanges');
    await window.click('#wsRefresh');
    const sel = (p) => `.ws-ch[data-path="${p}"]`;
    await window.waitForSelector(sel('README.md') + ' .ws-ch-stat .plus');
    assert.equal((await window.textContent(sel('README.md') + ' .ws-kind')).trim(), 'M');
    assert.equal((await window.textContent(sel('README.md') + ' .plus')).trim(), '+2');
    assert.equal((await window.textContent(sel('README.md') + ' .minus')).trim(), '−1');
    assert.equal((await window.textContent(sel('notes/brand-new.md') + ' .ws-kind')).trim(), 'A');
    assert.equal((await window.textContent(sel('src/Main.java') + ' .ws-kind')).trim(), 'D');

    // 展开 diff
    await window.click(sel('README.md') + ' .ws-ch-head');
    await window.waitForSelector(sel('README.md') + ' .ws-dl.add');
    const diff = await window.evaluate((s) => {
        const rows = Array.from(document.querySelectorAll(s + ' .ws-dl')).map((r) => ({
            cls: r.className, nums: Array.from(r.querySelectorAll('.ws-dn')).map((x) => x.textContent), text: r.querySelector('.ws-dt').textContent,
        }));
        const add = document.querySelector(s + ' .ws-dl.add');
        const del = document.querySelector(s + ' .ws-dl.del');
        return { rows, addBg: getComputedStyle(add).backgroundColor, delBg: getComputedStyle(del).backgroundColor };
    }, sel('README.md'));
    const del = diff.rows.find((r) => r.cls.includes('del'));
    assert.equal(del.text, '这是 **Markdown** 预览。');
    assert.deepEqual(del.nums, ['3', '']);
    const adds = diff.rows.filter((r) => r.cls.includes('add'));
    assert.deepEqual(adds.map((r) => r.text), ['这是 CHANGED 预览。', '- 条目三']);
    assert.deepEqual(adds[0].nums, ['', '3']);
    assert.deepEqual(adds[1].nums, ['', '7']);
    assert.notEqual(diff.addBg, diff.delBg);
    assert.notEqual(diff.addBg, 'rgba(0, 0, 0, 0)');

    // 新增 / 删除的整文件 diff
    await window.click(sel('notes/brand-new.md') + ' .ws-ch-head');
    await window.waitForSelector(sel('notes/brand-new.md') + ' .ws-dl.add');
    assert.equal(await window.locator(sel('notes/brand-new.md') + ' .ws-dl.add').count(), 2);
    await window.click(sel('src/Main.java') + ' .ws-ch-head');
    await window.waitForSelector(sel('src/Main.java') + ' .ws-dl.del');
    assert.equal(await window.locator(sel('src/Main.java') + ' .ws-dl.del').count(), 5);

    // 再改一次 → 出现多版本切换
    fs.writeFileSync(readme, '# 项目说明\n\n这是 CHANGED AGAIN 预览。\n\n- 条目一\n- 条目二\n- 条目三\n');
    touchFuture(readme, 9);
    await window.click('#wsRefresh');
    await window.waitForSelector(sel('README.md') + ' .ws-ver');
    assert.equal(await window.locator(sel('README.md') + ' .ws-ver').count(), 2);

    // 预览页里的「查看变更」入口
    await window.click(row('README.md'));
    await window.waitForSelector('.ws-md h1');
    await window.click('.ws-pv-head button:has-text("查看变更")');
    await window.waitForSelector(sel('README.md') + ' .ws-dl.add');

    // 诚实说明始终可见
    assert.match(await window.textContent('.ws-honest'), /不是 Agent 工具调用的审计记录/);
});

test('大文件 diff 截断保护：超过 400 行分页显示', async () => {
    const big = Array.from({ length: 1500 }, (_, i) => `row ${i}`).join('\n') + '\n';
    const f = wsFile('notes', 'long.txt');
    fs.writeFileSync(f, 'a\n');
    touchFuture(f, 10);
    await window.click('#wsRefresh');
    await window.waitForSelector('.ws-ch[data-path="notes/long.txt"]');
    fs.writeFileSync(f, big);
    touchFuture(f, 12);
    await window.click('#wsRefresh');
    await window.click('.ws-ch[data-path="notes/long.txt"] .ws-ch-head');
    await window.waitForSelector('.ws-ch[data-path="notes/long.txt"] .ws-more-btn');
    const n1 = await window.locator('.ws-ch[data-path="notes/long.txt"] .ws-dl').count();
    assert.ok(n1 <= 401, `首屏最多渲染 400 行，实际 ${n1}`);
    await window.click('.ws-ch[data-path="notes/long.txt"] .ws-more-btn');
    assert.ok(await window.locator('.ws-ch[data-path="notes/long.txt"] .ws-dl').count() > n1);
});

test('截图：亮色（最近变更 + diff）与暗色（Markdown 预览）', async () => {
    const tidy = async () => {
        await window.evaluate(() => {
            document.querySelectorAll('.toast').forEach((t) => t.remove());
            document.querySelector('.ws-tree-scroll').scrollTop = 0;
        });
    };
    await window.setViewportSize({ width: 1280, height: 800 }).catch(() => {});
    await window.click('.ws-strip button[aria-label="关闭"]').catch(() => {});
    await window.evaluate(() => { document.documentElement.dataset.theme = 'light'; });
    await window.click('#wsTabChanges');
    // 折叠长 diff，展开 README 的 diff，让截图里有行号与增删着色
    await window.click('.ws-ch[data-path="notes/long.txt"] .ws-ch-head');
    await window.evaluate(() => document.querySelector('.ws-ch[data-path="README.md"]').scrollIntoView({ block: 'start' }));
    await tidy();
    await window.waitForTimeout(400);
    await window.screenshot({ path: '/tmp/workspace-light.png' });
    await window.evaluate(() => { document.documentElement.dataset.theme = 'dark'; });
    await window.click(row('README.md'));
    await window.waitForSelector('.ws-md h1');
    await tidy();
    await window.waitForTimeout(400);
    await window.screenshot({ path: '/tmp/workspace-dark.png' });
    await window.click('#wsTabChanges');
    await tidy();
    await window.waitForTimeout(300);
    await window.screenshot({ path: '/tmp/workspace-dark-changes.png' });
    await window.evaluate(() => { document.documentElement.dataset.theme = 'light'; });
    await window.click(row('pic.png'));
    await window.waitForSelector('img.ws-img');
    await tidy();
    await window.waitForTimeout(300);
    await window.screenshot({ path: '/tmp/workspace-light-preview.png' });
});

test('没有未处理的渲染进程错误', async () => {
    const real = consoleErrors.filter((e) => !/Failed to load resource/.test(e));
    assert.deepEqual(real, []);
});
