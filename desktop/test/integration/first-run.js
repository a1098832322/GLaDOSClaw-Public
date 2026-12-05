// Runs the real Java onboard + gateway in an isolated home. Requires a freshly built backend jar.
const assert = require('node:assert/strict');
const fs = require('node:fs');
const os = require('node:os');
const path = require('node:path');
const net = require('node:net');
const { spawn } = require('node:child_process');
const { BackendManager, probe, resolveJavaPath, resolveJarPath } = require('../../main/backend');
const { getGateway } = require('../../main/gateway');

async function availablePorts() {
    for (let attempt = 0; attempt < 30; attempt++) {
        const port = 20000 + Math.floor(Math.random() * 30000);
        const servers = [net.createServer(), net.createServer()];
        try {
            await Promise.all(servers.map((server, index) => new Promise((resolve, reject) => {
                server.once('error', reject);
                server.listen(port + index, '127.0.0.1', resolve);
            })));
            return port;
        } catch (_) {
            // Try another adjacent pair.
        } finally {
            await Promise.all(servers.map((server) => new Promise((resolve) => server.close(resolve))));
        }
    }
    throw new Error('No free port pair');
}

(async () => {
    const home = fs.mkdtempSync(path.join(os.tmpdir(), 'glados-java-first-run-'));
    const oldHome = process.env.GLADOS_DESKTOP_HOME;
    const oldPort = process.env.GLADOS_GATEWAY_PORT;
    process.env.GLADOS_DESKTOP_HOME = home;
    delete process.env.GLADOS_GATEWAY_PORT;
    const configPath = path.join(home, '.glados', 'config.json');
    const java = process.env.GLADOS_TEST_JAVA || resolveJavaPath();
    const jar = process.env.GLADOS_JAR || resolveJarPath();
    assert.ok(java && jar, 'Java and backend jar are required');
    const port = await availablePorts();
    let gatewaySpawned = false;
    let onboardCount = 0;
    const manager = new BackendManager(path.join(home, 'desktop'), {
        resolveJavaPath: () => java, resolveJarPath: () => jar,
        probe: () => gatewaySpawned ? probe() : Promise.resolve({ reachable: false, isGateway: false }),
        spawn(executable, args, options) {
            if (args.includes('onboard')) onboardCount++;
            if (args.includes('gateway')) {
                // A random pair avoids interfering with any gateway in the developer's real home.
                const config = JSON.parse(fs.readFileSync(configPath, 'utf8'));
                config.gateway.port = port;
                fs.writeFileSync(configPath, JSON.stringify(config));
                gatewaySpawned = true;
            }
            const env = Object.fromEntries(Object.entries(process.env).filter(([name]) => !name.startsWith('GLADOS_')));
            return spawn(executable, args, { ...options, cwd: home, env });
        },
    });
    manager.on('state', ({ state, reason }) => console.log(`backend ${state}${reason ? ': ' + reason : ''}`));
    try {
        await assert.rejects(manager.start(), { reason: 'setup-required' });
        const credentials = { username: 'desktop-test', password: 'first-run-test-密碼-123' };
        assert.deepEqual(await manager.start(credentials), { reused: false, initialized: true });
        const config = JSON.parse(fs.readFileSync(configPath, 'utf8'));
        assert.equal(config.gateway.username, credentials.username);
        assert.ok(config.gateway.passwordHash);
        assert.ok(!fs.readFileSync(configPath, 'utf8').includes(credentials.password));
        for (const file of ['AGENTS.md', 'SOUL.md', 'USER.md', 'IDENTITY.md', 'PROFILE.md', 'memory/MEMORY.md', 'memory/HEARTBEAT.md']) {
            assert.ok(fs.statSync(path.join(home, '.glados', 'workspace', file)).isFile(), file);
        }
        const login = await fetch(`${getGateway().baseUrl}/api/auth/login`, {
            method: 'POST', headers: { 'Content-Type': 'application/json', 'X-Auth-Mode': 'bearer' },
            body: JSON.stringify(credentials),
        });
        const authenticated = await login.json();
        assert.equal(login.status, 200);
        assert.equal(authenticated.success, true);
        assert.ok(authenticated.token, 'newly created account must support desktop bearer login');
        const existing = new BackendManager(path.join(home, 'other-desktop'));
        assert.deepEqual(await existing.start(), { reused: true });
        await existing.stop();
        assert.equal((await probe()).isGateway, true, 'reusing desktop must not kill the owner process');
        await manager.stop();
        gatewaySpawned = false;
        assert.deepEqual(await manager.start(), { reused: false, initialized: false });
        assert.equal(onboardCount, 1);
        const after = JSON.parse(fs.readFileSync(configPath, 'utf8'));
        assert.equal(after.gateway.username, config.gateway.username);
        assert.equal(after.gateway.passwordHash, config.gateway.passwordHash);
        await manager.stop();
        await new Promise((resolve) => setTimeout(resolve, 100));
        assert.ok(!fs.readFileSync(manager.logPath, 'utf8').includes(credentials.password));
        console.log('PASS: clean-home initialization, workspace, hashed login, gateway reuse and second launch');
    } catch (error) {
        console.error(error.message);
        if (fs.existsSync(manager.logPath)) console.error(fs.readFileSync(manager.logPath, 'utf8').slice(-6000));
        process.exitCode = 1;
    } finally {
        await manager.stop();
        if (oldHome === undefined) delete process.env.GLADOS_DESKTOP_HOME;
        else process.env.GLADOS_DESKTOP_HOME = oldHome;
        if (oldPort === undefined) delete process.env.GLADOS_GATEWAY_PORT;
        else process.env.GLADOS_GATEWAY_PORT = oldPort;
        fs.rmSync(home, { recursive: true, force: true });
    }
})().catch((error) => { console.error(error); process.exitCode = 1; });
