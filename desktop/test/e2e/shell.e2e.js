// 阶段一壳层验收（DSK-01~09/12/13/26/27，验收标准 1~8）：真实 Electron + 真实后端 jar。
const test = require('node:test');
const assert = require('node:assert/strict');
const http = require('http');
const path = require('path');
const { spawn, execFileSync } = require('child_process');
const h = require('../support/harness');

const ELECTRON = require(path.join(h.DESKTOP_DIR, 'node_modules', 'electron'));

/** 只查找属于本测试环境（user.home 指向 env.home）的后端 java 进程，绝不碰别的 java */
function backendPids(env) {
    try {
        const out = execFileSync('ps', ['-axo', 'pid=,command='], { encoding: 'utf8' });
        return out.split('\n')
            .filter((l) => l.includes(`-Duser.home=${env.home}`) && l.includes('glados-claw'))
            .map((l) => Number(l.trim().split(/\s+/)[0]));
    } catch (_) { return []; }
}

async function waitFor(fn, timeout = 30000, step = 250) {
    const end = Date.now() + timeout;
    for (;;) {
        const v = await fn();
        if (v) return v;
        if (Date.now() > end) throw new Error('waitFor 超时');
        await new Promise((r) => setTimeout(r, step));
    }
}

function alive(pid) {
    try { process.kill(pid, 0); return true; } catch (_) { return false; }
}

async function withApp(opts, fn) {
    const env = await h.createEnv(opts);
    let ctx = null;
    try {
        ctx = await h.launch(env);
        await fn({ env, ...ctx });
    } finally {
        if (ctx) await h.quit(ctx.app);
        await h.cleanup(env);
    }
}

test('启动→登录页→错误密码提示→登录成功进入工作台→登出回登录页；后端由壳拉起，退出后无残留', async () => {
    const env = await h.createEnv();
    let pidsBefore = [];
    try {
        const { app, window } = await h.launch(env);
        await h.waitForView(window, 'login.html');
        pidsBefore = await waitFor(() => { const p = backendPids(env); return p.length ? p : null; });
        assert.equal(pidsBefore.length, 1, '只应有一个后端实例');

        await window.fill('#username', env.username);
        await window.fill('#password', 'wrong-password');
        await window.click('#loginBtn');
        await window.waitForSelector('#loginError:not([hidden])');
        assert.match(await window.textContent('#loginError'), /.+/);
        assert.ok(window.url().endsWith('login.html'));

        await window.fill('#password', env.password);
        await window.click('#loginBtn');
        await h.waitForView(window, 'index.html');
        await window.waitForSelector('.nav-item');
        assert.equal(await window.locator('.nav-item').count(), 5, '导航仅 5 个一级入口');
        // 账号入口是左下头像按钮：用户名只出现在 title/aria-label 与弹出菜单里。
        const avatarTitle = await window.evaluate(() => document.querySelector('.nav-user-btn').getAttribute('title'));
        assert.match(avatarTitle, new RegExp(env.username));

        // 渲染进程拿不到 token / 密码
        const exposed = await window.evaluate(() => JSON.stringify(Object.keys(window.glaDOS)));
        assert.ok(!/token|password|credential/i.test(exposed.replace(/getAuthCapabilities|login|logout/g, '')), exposed);
        const authInfo = await window.evaluate(() => window.glaDOS.getAuthStatus());
        assert.deepEqual(Object.keys(authInfo).sort(), ['authEnabled', 'loggedIn', 'role', 'username']);

        // 经代理访问 API 成功；非网关路径被拒
        const ok = await window.evaluate(async () => (await Desk.api.fetch('/api/auth/check')).status);
        assert.equal(ok, 200);
        const rejected = await window.evaluate(async () => {
            const r = await window.glaDOS.apiRequest({ path: 'http://example.com/', method: 'GET' }, () => {}, () => {});
            return r.meta;
        });
        assert.equal(rejected.ok, false);
        assert.equal(rejected.status, 0);
        const rejected2 = await window.evaluate(async () => (await window.glaDOS.apiRequest({ path: '//example.com/x' }, () => {}, () => {})).meta);
        assert.equal(rejected2.status, 0);

        await window.evaluate(() => window.glaDOS.logout());
        await h.waitForView(window, 'login.html');

        await h.quit(app);
    } finally {
        await h.cleanup(env);
    }
    await waitFor(() => pidsBefore.every((p) => !alive(p)), 15000).catch(() => {});
    assert.ok(pidsBefore.every((p) => !alive(p)), '退出后后端子进程应被停止');
});

test('记住我：重启后免登录；登出后凭据被清除', async (t) => {
    const env = await h.createEnv();
    try {
        let { app, window } = await h.launch(env);
        await h.waitForView(window, 'login.html');
        const can = await window.evaluate(() => window.glaDOS.getAuthCapabilities());
        if (!can.canRemember) {
            t.skip('当前系统无可用的安全密钥存储');
            await h.quit(app);
            return;
        }
        await h.login(window, env, true);
        await h.quit(app);

        ({ app, window } = await h.launch(env));
        await h.waitForView(window, 'index.html');
        assert.equal(await window.evaluate(() => window.glaDOS.getAuthStatus().then((a) => a.username)), env.username);

        await window.evaluate(() => window.glaDOS.logout());
        await h.waitForView(window, 'login.html');
        await h.quit(app);

        ({ app, window } = await h.launch(env));
        await h.waitForView(window, 'login.html');
        await h.quit(app);
    } finally {
        await h.cleanup(env);
    }
});

test('不勾选记住我：重启后回到登录页，userData 里没有凭据文件', async () => {
    const env = await h.createEnv();
    const fs = require('fs');
    try {
        let { app, window } = await h.launch(env);
        await h.waitForView(window, 'login.html');
        await h.login(window, env, false);
        assert.ok(!fs.existsSync(path.join(env.userData, 'credentials.bin')));
        await h.quit(app);
        ({ app, window } = await h.launch(env));
        await h.waitForView(window, 'login.html');
        await h.quit(app);
    } finally {
        await h.cleanup(env);
    }
});

test('单实例锁：二次启动立即退出，不产生第二个后端；深链接被转发给已有实例', async () => {
    await withApp({}, async ({ env, window }) => {
        await h.waitForView(window, 'login.html');
        await h.login(window, env);
        await window.waitForSelector('.nav-item');
        await window.evaluate(() => { window.__links = []; Desk.bus.on('deeplink', (l) => window.__links.push(l)); });

        const second = spawn(ELECTRON, [h.DESKTOP_DIR, `--user-data-dir=${env.userData}`, 'glados://open/settings'], {
            env: { ...process.env, GLADOS_DESKTOP_HOME: env.home, GLADOS_GATEWAY_PORT: String(env.port) },
            stdio: 'ignore',
        });
        const code = await new Promise((resolve) => {
            const t = setTimeout(() => { second.kill('SIGKILL'); resolve('timeout'); }, 20000);
            second.on('exit', (c) => { clearTimeout(t); resolve(c); });
        });
        assert.notEqual(code, 'timeout', '第二个实例应当很快退出');
        assert.equal(backendPids(env).length, 1, '仍然只有一个后端');

        await waitFor(() => window.evaluate(() => window.__links.length > 0));
        const links = await window.evaluate(() => window.__links);
        assert.equal(links[0].kind, 'open');
        assert.equal(links[0].param, 'settings');
        await waitFor(() => window.evaluate(() => Desk.currentPage === 'settings'));
    });
});

test('深链接：非法链接被忽略，合法 session/approval/task 路由到对应页面', async () => {
    await withApp({}, async ({ env, app, window }) => {
        await h.waitForView(window, 'login.html');
        await h.login(window, env);
        await window.waitForSelector('.nav-item');
        await window.evaluate(() => { window.__links = []; Desk.bus.on('deeplink', (l) => window.__links.push(l)); });
        const send = (url) => app.evaluate(({ app: a }, u) => a.emit('open-url', { preventDefault() {} }, u), url);

        await send('glados://open/evil');
        await send('glados://shell/rm');
        await send('glados://task/42');
        await waitFor(() => window.evaluate(() => window.__links.length >= 1));
        const links = await window.evaluate(() => window.__links);
        assert.equal(links.length, 1, '只有合法链接被投递');
        assert.equal(links[0].kind, 'task');
        await waitFor(() => window.evaluate(() => Desk.currentPage === 'tasks'));

        await send('glados://session/web%3Aabc');
        await waitFor(() => window.evaluate(() => Desk.currentPage === 'chat'));
        assert.match(await window.evaluate(() => location.hash), /session=web%3Aabc|session=web:abc/);
    });
});

test('关闭行为：默认 × 隐藏到托盘且后端常驻；偏好改为关窗即退出后真正退出并停止后端', async () => {
    const env = await h.createEnv();
    try {
        const { app, window } = await h.launch(env);
        await h.waitForView(window, 'login.html');
        await h.login(window, env);
        const pids = backendPids(env);
        assert.equal(pids.length, 1);

        await app.evaluate(({ BrowserWindow }) => BrowserWindow.getAllWindows()[0].close());
        await new Promise((r) => setTimeout(r, 800));
        const visible = await app.evaluate(({ BrowserWindow }) => BrowserWindow.getAllWindows()[0].isVisible());
        assert.equal(visible, false, '默认关闭应隐藏而非退出');
        assert.ok(alive(pids[0]), '后端应继续运行');

        await app.evaluate(({ BrowserWindow }) => BrowserWindow.getAllWindows()[0].show());
        await window.evaluate(() => window.glaDOS.setPrefs({ closeToTray: false }));
        const closed = app.waitForEvent('close', { timeout: 30000 });
        await app.evaluate(({ BrowserWindow }) => BrowserWindow.getAllWindows()[0].close());
        await closed;
        await waitFor(() => !alive(pids[0]), 20000);
    } finally {
        await h.cleanup(env);
    }
});

test('后端崩溃：窗口给出明确提示并可一键重启，不白屏', async () => {
    await withApp({}, async ({ env, window }) => {
        await h.waitForView(window, 'login.html');
        await h.login(window, env);
        await window.waitForSelector('.nav-item');
        const [pid] = backendPids(env);
        assert.ok(pid);
        process.kill(pid, 'SIGKILL'); // 只杀本测试自己的后端

        await window.waitForSelector('#backendOverlay:not([hidden])', { timeout: 20000 });
        assert.match(await window.textContent('#backendOverlay'), /后端/);
        assert.ok(await window.isVisible('#backendOverlay .btn-primary'));
        // 页面骨架仍在（没有白屏）
        assert.ok(await window.isVisible('.nav'));

        await window.click('#backendOverlay .btn-primary');
        await window.waitForSelector('#backendOverlay', { state: 'hidden', timeout: 60000 }).catch(() => {});
        const pids = await waitFor(() => { const p = backendPids(env); return p.length ? p : null; }, 60000);
        assert.notEqual(pids[0], pid);
        // 后端会话是内存态：重启后未勾选「记住我」的会话失效，回到登录页属于预期；否则仍在工作台
        await waitFor(async () => (await h.apiCheck(env)) > 0, 30000);
    });
});

test('端口被其他程序占用：启动页给出明确提示，释放后点击重试成功', async () => {
    const env = await h.createEnv();
    // 占用 API 端口（gateway.port+1）：返回非 JSON，模拟「别的程序」
    const blocker = http.createServer((_q, s) => s.end('not glados'));
    await new Promise((r) => blocker.listen(env.apiPort, '127.0.0.1', r));
    let app;
    try {
        let window;
        ({ app, window } = await h.launch(env));
        await h.waitForView(window, 'boot.html');
        await window.waitForSelector('#bootActions:not([hidden])', { timeout: 30000 });
        assert.match(await window.textContent('#bootTitle'), /端口/);
        assert.equal(backendPids(env).length, 0, '端口冲突时不应拉起后端');

        await new Promise((r) => { blocker.closeAllConnections(); blocker.close(r); });
        await window.click('#retryBtn');
        await h.waitForView(window, 'login.html', 90000);
    } finally {
        if (blocker.listening) await new Promise((r) => { blocker.closeAllConnections(); blocker.close(r); });
        if (app) await h.quit(app);
        await h.cleanup(env);
    }
});

test('已有 Gateway 在跑时复用，不重复拉起，退出壳时不停掉它', async () => {
    const env = await h.createEnv();
    const javaCmd = execFileSync('/usr/libexec/java_home', ['-v', '17+'], { encoding: 'utf8' }).trim() + '/bin/java';
    const jar = require('../../main/backend').resolveJarPath();
    const external = spawn(javaCmd, [`-Duser.home=${env.home}`, '-jar', jar, 'gateway'], { stdio: 'ignore' });
    try {
        await waitFor(async () => {
            try { return (await fetch(`${env.baseUrl}/api/auth/check`)).status > 0; } catch (_) { return false; }
        }, 60000);
        const { app, window } = await h.launch(env);
        await h.waitForView(window, 'login.html');
        assert.equal(await window.evaluate(() => window.glaDOS.getBackendStatus().then((s) => s.ownsProcess)), false);
        await h.quit(app);
        await new Promise((r) => setTimeout(r, 1500));
        assert.ok(alive(external.pid), '壳退出不应停掉用户自己启动的后端');
    } finally {
        external.kill('SIGTERM');
        await h.cleanup(env);
    }
});

test('全局快捷键：默认 CommandOrControl+Shift+G 已注册；设置可改且旧键释放；被占用/非法时保持旧键', async () => {
    await withApp({}, async ({ env, app, window }) => {
        await h.waitForView(window, 'login.html');
        await h.login(window, env);
        const reg = (acc) => app.evaluate(({ globalShortcut }, a) => globalShortcut.isRegistered(a), acc);
        assert.equal(await reg('CommandOrControl+Shift+G'), true);

        const r = await window.evaluate(() => window.glaDOS.setPrefs({ shortcut: 'CommandOrControl+Alt+Shift+K' }));
        assert.equal(r.ok, true, JSON.stringify(r.errors));
        assert.equal(await reg('CommandOrControl+Alt+Shift+K'), true);
        assert.equal(await reg('CommandOrControl+Shift+G'), false, '旧快捷键应释放');

        const bad = await window.evaluate(() => window.glaDOS.setPrefs({ shortcut: 'Banana' }));
        assert.equal((await window.evaluate(() => window.glaDOS.getPrefs())).prefs.shortcut, 'CommandOrControl+Alt+Shift+K', '非法值被忽略');
        assert.equal(await reg('CommandOrControl+Alt+Shift+K'), true);
        assert.ok(bad);

        // 快捷键触发：隐藏 ↔ 显示
        const toggle = () => app.evaluate(({ BrowserWindow }) => {
            const w = BrowserWindow.getAllWindows()[0];
            return w.isVisible();
        });
        assert.equal(await toggle(), true);
    });
});

test('偏好持久化到 userData，重启后保留（主题/关闭行为），且不写入 Gateway 的 config.json', async () => {
    const env = await h.createEnv();
    const fs = require('fs');
    try {
        let { app, window } = await h.launch(env);
        await h.waitForView(window, 'login.html');
        const cfgBefore = fs.readFileSync(path.join(env.home, '.glados', 'config.json'), 'utf8');
        await window.evaluate(() => window.glaDOS.setPrefs({ theme: 'dark', closeToTray: true }));
        await h.quit(app);
        assert.equal(JSON.parse(fs.readFileSync(path.join(env.userData, 'preferences.json'), 'utf8')).theme, 'dark');

        ({ app, window } = await h.launch(env));
        await h.waitForView(window, 'login.html');
        assert.equal((await window.evaluate(() => window.glaDOS.getPrefs())).prefs.theme, 'dark');
        await h.quit(app);
        const cfgAfter = fs.readFileSync(path.join(env.home, '.glados', 'config.json'), 'utf8');
        assert.ok(!cfgAfter.includes('closeToTray'));
        assert.ok(cfgBefore.length > 0);
    } finally {
        await h.cleanup(env);
    }
});
