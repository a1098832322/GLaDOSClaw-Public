const { test } = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const os = require('node:os');
const path = require('node:path');
const { EventEmitter } = require('node:events');
const { PassThrough } = require('node:stream');
const { BackendManager } = require('../../main/backend');

function fixture(t, behavior = {}) {
    const home = fs.mkdtempSync(path.join(os.tmpdir(), 'glados-first-run-'));
    const previousHome = process.env.GLADOS_DESKTOP_HOME;
    process.env.GLADOS_DESKTOP_HOME = home;
    const configPath = path.join(home, '.glados', 'config.json');
    const children = [];
    const calls = [];
    const logClosures = [];
    let gatewayRunning = false;
    const backend = new BackendManager(path.join(home, 'desktop'), {
        resolveJavaPath: () => '/test/java', resolveJarPath: () => '/test/backend.jar',
        pollIntervalMs: 1, startTimeoutMs: 2000,
        probe: behavior.probe || (async () => ({ reachable: gatewayRunning, isGateway: gatewayRunning })),
        spawn(java, args, options) {
            calls.push({ java, args, options });
            const child = new EventEmitter();
            children.push(child);
            child.stdin = new PassThrough();
            child.stdout = new PassThrough();
            child.stdout.pipe = function (destination, options) {
                logClosures.push(new Promise((resolve) => destination.once('close', resolve)));
                return PassThrough.prototype.pipe.call(this, destination, options);
            };
            child.stderr = new PassThrough();
            child.exitCode = null;
            child.signalCode = null;
            child.finish = (code, signal = null) => {
                child.exitCode = code;
                child.signalCode = signal;
                gatewayRunning = false;
                child.stdout.end();
                child.stderr.end();
                child.emit('exit', code, signal);
                child.emit('close', code, signal);
            };
            child.kill = (signal) => { queueMicrotask(() => child.finish(null, signal)); return true; };
            if (args.includes('onboard')) {
                let input = '';
                child.stdin.on('data', (chunk) => { input += chunk; });
                child.stdin.on('finish', () => {
                    child.credentials = JSON.parse(input);
                    if (behavior.hang) return;
                    queueMicrotask(() => {
                        if (behavior.spawnError) {
                            child.emit('error', new Error('spawn failed'));
                            child.emit('close', -1, null);
                            return;
                        }
                        if (behavior.fail) { child.finish(1); return; }
                        if (!behavior.missingConfig) {
                            fs.mkdirSync(path.dirname(configPath), { recursive: true });
                            fs.writeFileSync(configPath, JSON.stringify({ gateway: { username: child.credentials.username } }));
                        }
                        child.finish(0);
                    });
                });
            } else gatewayRunning = true;
            return child;
        },
    });
    t.after(async () => {
        await backend.stop();
        await Promise.all(logClosures);
        if (previousHome === undefined) delete process.env.GLADOS_DESKTOP_HOME;
        else process.env.GLADOS_DESKTOP_HOME = previousHome;
        await fs.promises.rm(home, { recursive: true, force: true });
    });
    return { backend, configPath, home, calls, children };
}
const credentials = { username: 'admin', password: 'test-password-123' };

test('fresh installation waits for desktop credentials without spawning a failing gateway', async (t) => {
    const { backend, calls } = fixture(t);
    await assert.rejects(backend.start(), { reason: 'setup-required' });
    assert.equal(backend.status.reason, 'setup-required');
    assert.equal(calls.length, 0);
});

test('first run initializes once, then starts gateway with identical Java and home; concurrent starts share work', async (t) => {
    const { backend, home, calls, children } = fixture(t);
    const first = backend.start(credentials);
    assert.equal(first, backend.start(credentials));
    assert.deepEqual(await first, { reused: false, initialized: true });
    assert.equal(calls.length, 2);
    assert.deepEqual(calls[0].args.slice(-2), ['onboard', '--desktop']);
    assert.equal(calls[1].args.at(-1), 'gateway');
    for (const call of calls) {
        assert.equal(call.java, '/test/java');
        assert.deepEqual(call.args.slice(0, 5), [
            '-Dfile.encoding=UTF-8',
            '-Dsun.stdout.encoding=UTF-8',
            '-Dsun.stderr.encoding=UTF-8',
            '-Dsun.jnu.encoding=UTF-8',
            `-Duser.home=${home}`,
        ]);
        assert.equal(call.options.windowsHide, true);
        assert.equal(call.args.join(' ').includes(credentials.password), false);
    }
    assert.deepEqual(children[0].credentials, credentials);
    assert.equal(backend.state, 'running');
    await backend.stop();
    await new Promise((resolve) => setTimeout(resolve, 20));
    assert.equal(fs.readFileSync(backend.logPath, 'utf8').includes(credentials.password), false);
});

test('existing configuration is preserved and onboard is skipped', async (t) => {
    const { backend, calls, configPath } = fixture(t);
    fs.mkdirSync(path.dirname(configPath), { recursive: true });
    fs.writeFileSync(configPath, 'existing configuration');
    await backend.start(credentials);
    assert.equal(calls.length, 1);
    assert.equal(calls[0].args.at(-1), 'gateway');
    assert.equal(fs.readFileSync(configPath, 'utf8'), 'existing configuration');
});

test('desktop proxy is passed to the Java child through environment, never command arguments', async (t) => {
    const { backend, calls, configPath, home } = fixture(t);
    fs.mkdirSync(path.dirname(configPath), { recursive: true });
    fs.writeFileSync(configPath, '{}');
    backend.runtime.getProxyConfig = () => ({
        enabled: true, type: 'socks5', host: '127.0.0.1', port: 1080,
        username: 'proxy-user', password: 'proxy-password', noProxy: 'localhost,127.0.0.1,::1',
    });
    await backend.start();
    const env = calls[0].options.env;
    assert.equal(env.GLADOS_DESKTOP_PROXY_ENABLED, 'true');
    assert.equal(env.GLADOS_DESKTOP_PROXY_TYPE, 'socks5');
    assert.equal(env.GLADOS_DESKTOP_PROXY_HOST, '127.0.0.1');
    assert.equal(env.GLADOS_DESKTOP_PROXY_PORT, '1080');
    assert.equal(env.GLADOS_DESKTOP_PROXY_PASSWORD, 'proxy-password');
    assert.equal(calls[0].args.join(' ').includes('proxy-password'), false);
    assert.equal(fs.readFileSync(backend.logPath, 'utf8').includes('proxy-password'), false);
    assert.equal(env.GLADOS_DESKTOP_HOME, home);
});

test('manually running gateway is reused without onboarding and is never stopped', async (t) => {
    const { backend, calls } = fixture(t, { probe: async () => ({ reachable: true, isGateway: true }) });
    assert.deepEqual(await backend.start(), { reused: true });
    await backend.stop();
    assert.equal(calls.length, 0);
    assert.equal(backend.ownsProcess, false);
});

test('restart replaces an owned backend once even for concurrent requests', async (t) => {
    const { backend, calls, children, configPath } = fixture(t);
    fs.mkdirSync(path.dirname(configPath), { recursive: true });
    fs.writeFileSync(configPath, '{}');
    await backend.start();
    const first = backend.restart();
    assert.equal(first, backend.restart());
    await first;
    assert.equal(children[0].signalCode, 'SIGTERM');
    assert.equal(calls.length, 2);
    assert.equal(backend.state, 'running');
    assert.equal(backend.ownsProcess, true);
});

test('restart never stops or reports success for a live external backend', async (t) => {
    const { backend, calls } = fixture(t, { probe: async () => ({ reachable: true, isGateway: true }) });
    await backend.start();
    await assert.rejects(backend.restart(), { reason: 'external-backend' });
    assert.equal(calls.length, 0);
    assert.equal(backend.state, 'running');
});

test('restart starts a local backend after an external backend disappears', async (t) => {
    let reachable = true;
    const { backend, calls, configPath } = fixture(t, { probe: async () => ({ reachable, isGateway: reachable }) });
    fs.mkdirSync(path.dirname(configPath), { recursive: true });
    fs.writeFileSync(configPath, '{}');
    await backend.start();
    reachable = false;
    const originalSpawn = backend.runtime.spawn;
    backend.runtime.spawn = (...args) => { const child = originalSpawn(...args); reachable = true; return child; };
    await backend.restart();
    assert.equal(calls.length, 1);
    assert.equal(backend.ownsProcess, true);
});

for (const behavior of [{ fail: true }, { missingConfig: true }, { spawnError: true }]) {
    test(`initialization failure prevents gateway launch: ${JSON.stringify(behavior)}`, async (t) => {
        const { backend, calls } = fixture(t, behavior);
        await assert.rejects(backend.start(credentials), { reason: 'onboard-failed' });
        assert.equal(calls.length, 1);
        assert.equal(backend.state, 'stopped');
        assert.equal(backend.ownsProcess, false);
    });
}

test('stop during initialization cancels startup and never launches a gateway', async (t) => {
    const { backend, calls } = fixture(t, { hang: true });
    const started = backend.start(credentials);
    const rejected = assert.rejects(started, { reason: 'cancelled' });
    await new Promise((resolve) => setImmediate(resolve));
    await backend.stop();
    await rejected;
    assert.equal(calls.length, 1);
    assert.equal(backend.state, 'stopped');
});

test('stopping during the initial health probe also cancels startup', async (t) => {
    let finishProbe;
    const { backend, calls } = fixture(t, { probe: () => new Promise((resolve) => { finishProbe = resolve; }) });
    const started = backend.start(credentials);
    const rejected = assert.rejects(started, { reason: 'cancelled' });
    await backend.stop();
    finishProbe({ reachable: false, isGateway: false });
    await rejected;
    assert.equal(calls.length, 0);
});

test('initialization timeout terminates the child and reports a retryable failure', async (t) => {
    const { backend, calls } = fixture(t, { hang: true });
    backend.runtime.startTimeoutMs = 20;
    await assert.rejects(backend.start(credentials), { reason: 'onboard-failed' });
    assert.match(backend.status.message, /超时/);
    assert.equal(calls.length, 1);
    assert.equal(backend.ownsProcess, false);
});
