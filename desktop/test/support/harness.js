// Desktop E2E 测试夹具：隔离 HOME / userData / 端口，启动真实 Electron + 真实后端 jar。
//
// 隔离要点（避免污染用户真实环境）：
//   - GLADOS_DESKTOP_HOME：后端 user.home 与壳读取 config.json 的根，指向临时目录；
//   - --user-data-dir：Electron userData（偏好、凭据、日志、单实例锁）指向临时目录；
//   - GLADOS_GATEWAY_PORT：避开用户可能已开的 10086。

const fs = require('fs');
const os = require('os');
const path = require('path');
const net = require('net');
const { startMockLlm } = require('./mock-llm');
const { _electron: electron } = require('../../../node_modules/playwright-core');

const DESKTOP_DIR = path.resolve(__dirname, '..', '..');

function listenOnce(port) {
    return new Promise((resolve) => {
        const srv = net.createServer();
        srv.once('error', () => resolve(false));
        srv.listen(port, '127.0.0.1', () => srv.close(() => resolve(true)));
    });
}

/**
 * 找到相邻两个空闲端口 p、p+1（gateway.port 是 Webhook，p+1 是 Web Console API）。
 * 取 20000-40000 区间，避开系统临时端口段，否则探测连接的临时端口可能恰好抢占 p+1。
 */
async function freePort() {
    for (let i = 0; i < 200; i++) {
        const port = 20000 + Math.floor(Math.random() * 20000);
        if (await listenOnce(port) && await listenOnce(port + 1)) return port;
    }
    throw new Error('找不到可用的相邻端口');
}

/**
 * 创建隔离环境。
 * @param {{ auth?: boolean, port?: number, mockLlm?: boolean, config?: object }} opts
 *   mockLlm=true：启动 Mock LLM，并在 config 里配置 provider「mock」+ 模型「mock-model」作为默认模型。
 *   config 会与默认值浅合并（gateway 段深合并）。
 */
async function createEnv(opts = {}) {
    const root = fs.mkdtempSync(path.join(os.tmpdir(), 'glados-desk-'));
    const home = path.join(root, 'home');
    const userData = path.join(root, 'userData');
    fs.mkdirSync(path.join(home, '.glados'), { recursive: true });
    fs.mkdirSync(userData, { recursive: true });
    const port = opts.port || await freePort();
    const auth = opts.auth !== false;
    let mock = null;
    const extra = {};
    if (opts.mockLlm) {
        mock = await startMockLlm();
        extra.providers = { mock: { apiKey: 'sk-mock', apiBase: mock.apiBase, displayName: 'Mock' } };
        extra.models = { definitions: { 'mock-model': {
            chatCapable: true, provider: 'mock', model: 'mock-model', max_context_size: 32000, description: 'Mock 模型',
            supports_thinking: false, supports_vision: false, type: 'text',
        } } };
        extra.agent = { workspace: path.join(home, '.glados', 'workspace'), model: 'mock-model', provider: 'mock' };
    }
    const config = {
        ...extra,
        ...(opts.config || {}),
        gateway: {
            host: '127.0.0.1', port, username: auth ? 'tester' : '', password: auth ? 'secret-123' : '',
            ...((opts.config && opts.config.gateway) || {}),
        },
    };
    fs.writeFileSync(path.join(home, '.glados', 'config.json'), JSON.stringify(config, null, 2));
    return { root, home, userData, mock, port, apiPort: port + 1, username: 'tester', password: 'secret-123', auth, baseUrl: `http://127.0.0.1:${port + 1}` };
}

async function launchOnce(env, extra) {
    const app = await electron.launch({
        executablePath: require(path.join(DESKTOP_DIR, 'node_modules', 'electron')),
        args: [DESKTOP_DIR, `--user-data-dir=${env.userData}`, ...(extra.args || [])],
        env: {
            ...process.env,
            GLADOS_DESKTOP_HOME: env.home,
            GLADOS_GATEWAY_PORT: String(env.port),
            ...(extra.env || {}),
        },
        timeout: 60000,
    });
    const window = await app.firstWindow();
    return { app, window };
}

/** 并行测试时多个 Electron 同时起会偶发启动即退，重试一次 */
async function launch(env, extra = {}) {
    try {
        return await launchOnce(env, extra);
    } catch (err) {
        await new Promise((r) => setTimeout(r, 1500));
        return launchOnce(env, extra);
    }
}

/** 等待窗口加载到指定页面（按文件名匹配） */
async function waitForView(window, name, timeout = 90000) {
    await window.waitForURL((url) => url.pathname.endsWith('/' + name), { timeout });
}

async function login(window, env, remember = false) {
    await window.fill('#username', env.username);
    await window.fill('#password', env.password);
    if (remember) await window.check('#remember');
    await window.click('#loginBtn');
    await waitForView(window, 'index.html');
}

/** 直接探测后端 /api/auth/check，返回 HTTP 状态码（不可达返回 0） */
async function apiCheck(env) {
    try { return (await fetch(`${env.baseUrl}/api/auth/check`)).status; } catch (_) { return 0; }
}

async function quit(app) {
    try { await app.evaluate(({ app: a }) => a.quit()); } catch (_) { /* 进程已退出 */ }
    await app.waitForEvent('close', { timeout: 20000 }).catch(() => {});
}

async function cleanup(env) {
    if (env.mock) await env.mock.close().catch(() => {});
    try { fs.rmSync(env.root, { recursive: true, force: true }); } catch (_) { /* ignore */ }
}

module.exports = { createEnv, launch, apiCheck, waitForView, login, quit, cleanup, freePort, DESKTOP_DIR };
