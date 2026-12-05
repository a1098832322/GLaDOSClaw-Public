const test = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const os = require('node:os');
const path = require('node:path');
const http = require('node:http');
const { ShimejiManager } = require('../../main/pet/shimeji-manager');
const { ShimejiBridge, behaviorForSnapshot } = require('../../main/pet/shimeji-bridge');

function tmpDir(prefix) {
    return fs.mkdtempSync(path.join(os.tmpdir(), prefix));
}

/** 假子进程：模拟 spawn 返回值与生命周期事件。 */
function fakeChild() {
    const { EventEmitter } = require('node:events');
    const child = new EventEmitter();
    child.pid = 12345;
    child.killed = false;
    child.stdout = new EventEmitter();
    child.stderr = new EventEmitter();
    child.kill = (signal) => { child.killed = true; child.signal = signal; child.emit('exit', null, signal); return true; };
    return child;
}

function makeManager(homeDir, overrides = {}) {
    // 真实创建一个空 jar 占位：start() 会检查文件存在性
    const jar = path.join(homeDir, 'shimeji.jar');
    try { if (!fs.existsSync(jar)) fs.writeFileSync(jar, 'placeholder'); } catch (_) { /* ignore */ }
    return new ShimejiManager({
        homeDir,
        resolveJar: () => jar,
        resolveJava: () => '/usr/bin/java',
        logger: { warn() {}, info() {}, error() {} },
        portTimeoutMs: 1500,
        quitTimeoutMs: 600,
        requestTimeoutMs: 800,
        ...overrides,
    });
}

// ---------------------------------------------------------------- 状态桥行为映射

test('状态桥把任务快照映射为 Shimeji 行为名', () => {
    assert.equal(behaviorForSnapshot({ presentation: 'idle' }), 'AIIdle');
    assert.equal(behaviorForSnapshot({ presentation: 'running' }), 'AIWorking');
    assert.equal(behaviorForSnapshot({ presentation: 'waiting' }), 'AIWaiting');
    assert.equal(behaviorForSnapshot({ presentation: 'review' }), 'AIReview');
    assert.equal(behaviorForSnapshot({ presentation: 'failed' }), 'AIFailed');
    assert.equal(behaviorForSnapshot({ presentation: 'disconnected' }), 'AIDisconnected');
});

test('审批与提问优先映射为等待行为', () => {
    assert.equal(behaviorForSnapshot({ presentation: 'running', attentionKind: 'approval' }), 'AIWaiting');
    assert.equal(behaviorForSnapshot({ presentation: 'running', attentionKind: 'question' }), 'AIWaiting');
});

test('未知快照不产生行为', () => {
    assert.equal(behaviorForSnapshot(null), null);
    assert.equal(behaviorForSnapshot({}), null);
    assert.equal(behaviorForSnapshot({ presentation: 'unknown' }), null);
});

test('状态桥未启用时不推送', () => {
    const sent = [];
    const manager = { state: 'running', port: 1234, sendControl: async (cmd, params) => { sent.push([cmd, params]); return { ok: true }; } };
    const bridge = new ShimejiBridge({ manager, debounceMs: 0 });
    assert.equal(bridge.onSnapshot({ presentation: 'running' }), false);
    assert.equal(sent.length, 0);
});

test('状态桥启用后推送一次，相同状态不重复', async () => {
    const sent = [];
    const manager = { state: 'running', port: 1234, sendControl: async (cmd, params) => { sent.push([cmd, params]); return { ok: true }; } };
    const bridge = new ShimejiBridge({ manager, debounceMs: 1 });
    bridge.setEnabled(true);
    assert.equal(bridge.onSnapshot({ presentation: 'running' }), true);
    await new Promise((r) => setTimeout(r, 30));
    assert.deepEqual(sent, [['setBehavior', { behavior: 'AIWorking' }]]);
    // 相同状态第二次不排队
    assert.equal(bridge.onSnapshot({ presentation: 'running' }), false);
    await new Promise((r) => setTimeout(r, 30));
    assert.equal(sent.length, 1);
});

test('状态桥去抖：快速连续变化只推送最后一个', async () => {
    const sent = [];
    const manager = { state: 'running', port: 1234, sendControl: async (cmd, params) => { sent.push(params.behavior); return { ok: true }; } };
    const bridge = new ShimejiBridge({ manager, debounceMs: 40 });
    bridge.setEnabled(true);
    bridge.onSnapshot({ presentation: 'running' });
    bridge.onSnapshot({ presentation: 'waiting' });
    bridge.onSnapshot({ presentation: 'failed' });
    await new Promise((r) => setTimeout(r, 90));
    assert.deepEqual(sent, ['AIFailed']);
});

test('Shimeji 未运行时状态桥静默跳过', () => {
    const manager = { state: 'stopped', port: null, sendControl: async () => { throw new Error('should not call'); } };
    const bridge = new ShimejiBridge({ manager, debounceMs: 0 });
    bridge.setEnabled(true);
    assert.equal(bridge.onSnapshot({ presentation: 'running' }), false);
});

test('resync 清空去重记录后重新推送当前状态', async () => {
    const sent = [];
    const manager = { state: 'running', port: 1234, sendControl: async (cmd, params) => { sent.push(params.behavior); return { ok: true }; } };
    const bridge = new ShimejiBridge({ manager, debounceMs: 1 });
    bridge.setEnabled(true);
    bridge.onSnapshot({ presentation: 'running' });
    await new Promise((r) => setTimeout(r, 25));
    assert.equal(sent.length, 1);
    bridge.resync({ presentation: 'running' });
    await new Promise((r) => setTimeout(r, 25));
    assert.deepEqual(sent, ['AIWorking', 'AIWorking']);
});

// ---------------------------------------------------------------- ShimejiManager

test('缺少 jar 时启动失败并给出明确错误码', async () => {
    const home = tmpDir('shimeji-nojar-');
    try {
        const manager = makeManager(home, { resolveJar: () => path.join(home, 'missing.jar') });
        const result = await manager.start();
        assert.equal(result.ok, false);
        assert.equal(result.error.code, 'MISSING_RESOURCE');
        assert.equal(manager.status().state, 'stopped');
    } finally { fs.rmSync(home, { recursive: true, force: true }); }
});

test('缺少 Java 运行时时启动失败', async () => {
    const home = tmpDir('shimeji-nojava-');
    try {
        const manager = makeManager(home, { resolveJava: () => null });
        const result = await manager.start();
        assert.equal(result.ok, false);
        assert.equal(result.error.code, 'MISSING_JAVA');
    } finally { fs.rmSync(home, { recursive: true, force: true }); }
});

test('端口文件超时判定启动失败并清理进程', async () => {
    const home = tmpDir('shimeji-timeout-');
    const child = fakeChild();
    try {
        const manager = makeManager(home, { spawnFn: () => child, portTimeoutMs: 300 });
        const result = await manager.start();
        assert.equal(result.ok, false);
        assert.equal(result.error.code, 'START_TIMEOUT');
        assert.equal(child.killed, true, '超时后必须 kill 子进程，避免孤儿');
    } finally { fs.rmSync(home, { recursive: true, force: true }); }
});

test('读取端口文件后进入 running', async () => {
    const home = tmpDir('shimeji-ok-');
    const child = fakeChild();
    try {
        const manager = makeManager(home, {
            spawnFn: () => {
                // 模拟 Shimeji 写端口文件
                setTimeout(() => fs.writeFileSync(path.join(home, 'glados-bridge.port'), '45678'), 30);
                return child;
            },
        });
        const result = await manager.start();
        assert.equal(result.ok, true);
        assert.equal(result.port, 45678);
        assert.equal(manager.status().state, 'running');
    } finally { fs.rmSync(home, { recursive: true, force: true }); }
});

test('残留端口文件不会被误读为本次启动成功', async () => {
    const home = tmpDir('shimeji-stale-');
    const child = fakeChild();
    try {
        // 上次崩溃遗留的旧端口文件
        fs.writeFileSync(path.join(home, 'glados-bridge.port'), '11111');
        let started = false;
        const manager = makeManager(home, {
            spawnFn: () => {
                started = true;
                // 本次启动迟迟不写新端口文件
                setTimeout(() => fs.writeFileSync(path.join(home, 'glados-bridge.port'), '22222'), 400);
                return child;
            },
            portTimeoutMs: 250,
        });
        const result = await manager.start();
        assert.equal(started, true);
        assert.equal(result.ok, false, '不能读到旧端口就宣布成功');
        assert.equal(result.error.code, 'START_TIMEOUT');
    } finally { fs.rmSync(home, { recursive: true, force: true }); }
});

test('非白名单命令被本地拒绝，不发请求', async () => {
    const home = tmpDir('shimeji-cmd-');
    try {
        const manager = makeManager(home);
        manager.state = 'running';
        manager.port = 1;
        const result = await manager.sendControl('dropDatabase');
        assert.equal(result.ok, false);
        assert.equal(result.error.code, 'UNKNOWN_COMMAND');
    } finally { fs.rmSync(home, { recursive: true, force: true }); }
});

test('未运行时控制命令返回 NOT_RUNNING', async () => {
    const home = tmpDir('shimeji-nr-');
    try {
        const manager = makeManager(home);
        const result = await manager.sendControl('pause');
        assert.equal(result.ok, false);
        assert.equal(result.error.code, 'NOT_RUNNING');
    } finally { fs.rmSync(home, { recursive: true, force: true }); }
});

test('退出时先发 quit，超时后 kill 兜底', async () => {
    const home = tmpDir('shimeji-quit-');
    const child = fakeChild();
    try {
        const manager = makeManager(home, { spawnFn: () => child });
        manager.child = child;
        manager.state = 'running';
        manager.port = null; // 让 quit 请求直接失败，走 kill 路径
        const result = await manager.stop();
        assert.equal(result.ok, true);
        assert.equal(child.killed, true);
        assert.equal(manager.status().state, 'stopped');
    } finally { fs.rmSync(home, { recursive: true, force: true }); }
});

test('崩溃自愈限频：10 秒内最多 3 次', () => {
    const home = tmpDir('shimeji-rate-');
    try {
        const manager = makeManager(home);
        assert.equal(manager.allowRestart(), true);
        assert.equal(manager.allowRestart(), true);
        assert.equal(manager.allowRestart(), true);
        assert.equal(manager.allowRestart(), false);
    } finally { fs.rmSync(home, { recursive: true, force: true }); }
});

// ---------------------------------------------------------------- 真实 HTTP 联调

test('与模拟 Shimeji HTTP 服务端联调：状态查询与命令', async () => {
    const home = tmpDir('shimeji-http-');
    const received = [];
    const server = http.createServer((req, res) => {
        if (req.url === '/status') {
            res.writeHead(200, { 'content-type': 'application/json' });
            res.end(JSON.stringify({ role: '魔理沙', count: 1, paused: false, behavior: 'AIIdle', managed: true, version: '1.0.4' }));
            return;
        }
        let body = '';
        req.on('data', (c) => { body += c; });
        req.on('end', () => {
            received.push(JSON.parse(body));
            res.writeHead(200, { 'content-type': 'application/json' });
            res.end('{"ok":true}');
        });
    });
    await new Promise((resolve) => server.listen(0, '127.0.0.1', resolve));
    const port = server.address().port;
    try {
        const manager = makeManager(home);
        manager.state = 'running';
        manager.port = port;

        const status = await manager.getStatus();
        assert.equal(status.ok, true);
        assert.equal(status.status.role, '魔理沙');

        const pause = await manager.sendControl('pause');
        assert.equal(pause.ok, true);
        assert.deepEqual(received[0], { cmd: 'pause' });
    } finally {
        await new Promise((resolve) => server.close(resolve));
        fs.rmSync(home, { recursive: true, force: true });
    }
});

test('服务端返回错误时透传 message', async () => {
    const home = tmpDir('shimeji-err-');
    const server = http.createServer((req, res) => {
        res.writeHead(400, { 'content-type': 'application/json' });
        res.end('{"ok":false,"error":"unknown behavior: Nope"}');
    });
    await new Promise((resolve) => server.listen(0, '127.0.0.1', resolve));
    const port = server.address().port;
    try {
        const manager = makeManager(home);
        manager.state = 'running';
        manager.port = port;
        const result = await manager.sendControl('setBehavior', { behavior: 'Nope' });
        assert.equal(result.ok, false);
        assert.match(result.error.message, /unknown behavior/);
    } finally {
        await new Promise((resolve) => server.close(resolve));
        fs.rmSync(home, { recursive: true, force: true });
    }
});