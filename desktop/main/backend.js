// GLaDOS Desktop - sidecar 后端管理器（DSK-01/03/04）
//
// 职责：
//   1. 首次运行先通过 onboard 初始化，再拉起 `java -jar glados-claw.jar gateway`
//   2. healthcheck 轮询（探测网关端口是否就绪）
//   3. 监听子进程 exit，区分「主动停止」与「崩溃」并广播
//   4. 优雅停止（只停自己拉起的子进程，绝不动用户手动开的 gateway）
//
// 状态：{ state: stopped|starting|running, reason, message }
//   reason：no-java | no-jar | port-conflict | crashed | start-failed | timeout | setup-required | onboard-failed（仅 stopped 时有意义）

const { spawn, spawnSync } = require('child_process');
const http = require('http');
const fs = require('fs');
const path = require('path');
const { EventEmitter } = require('events');
const { getGateway, homeDir } = require('./gateway');

const START_TIMEOUT_MS = 45000;
const POLL_INTERVAL_MS = 500;
const STOP_GRACE_MS = 8000;

function sleep(ms) {
    return new Promise((resolve) => setTimeout(resolve, ms));
}

function waitForExit(child, timeoutMs) {
    if (child.exitCode !== null || child.signalCode !== null) return Promise.resolve();
    return new Promise((resolve) => {
        const done = () => {
            clearTimeout(timer);
            child.removeListener('exit', done);
            resolve();
        };
        const timer = setTimeout(done, timeoutMs);
        child.once('exit', done);
    });
}

class BackendError extends Error {
    constructor(reason, message) {
        super(message);
        this.reason = reason;
    }
}

function exeName() {
    return process.platform === 'win32' ? 'java.exe' : 'java';
}

function isFile(p) {
    try { return fs.statSync(p).isFile(); } catch (_) { return false; }
}

/** 解析 Java 可执行文件：随包 JRE > JAVA_HOME > macOS java_home > 项目内 lib/ JDK > PATH */
function resolveJavaPath() {
    const exe = exeName();
    const candidates = [];
    if (process.resourcesPath) candidates.push(path.join(process.resourcesPath, 'jre', 'bin', exe));
    if (process.env.JAVA_HOME) candidates.push(path.join(process.env.JAVA_HOME, 'bin', exe));
    if (process.platform === 'darwin') {
        const r = spawnSync('/usr/libexec/java_home', ['-v', '17+'], { encoding: 'utf8' });
        if (r.status === 0 && r.stdout.trim()) candidates.push(path.join(r.stdout.trim(), 'bin', exe));
    }
    const libRoot = path.join(__dirname, '..', '..', 'lib');
    const osDir = { darwin: 'mac', linux: 'linux', win32: 'windows' }[process.platform];
    if (osDir) {
        for (const sub of [`${osDir}_${process.arch}`, osDir]) {
            const dir = path.join(libRoot, sub);
            try {
                for (const jdk of fs.readdirSync(dir)) candidates.push(path.join(dir, jdk, 'bin', exe));
            } catch (_) { /* 目录不存在 */ }
        }
    }
    for (const c of candidates) {
        if (isFile(c)) return c;
    }
    // 最后回退到 PATH 中的 java
    const probe = spawnSync(exe, ['-version'], { encoding: 'utf8' });
    if (!probe.error) return exe;
    return null;
}

/** 解析后端 jar：发布期 resources/backend/，开发期通配 target/glados-claw-*.jar（取最新版本） */
function resolveJarPath() {
    if (process.resourcesPath) {
        const packed = path.join(process.resourcesPath, 'backend', 'glados-claw.jar');
        if (isFile(packed)) return packed;
    }
    const targetDir = path.join(__dirname, '..', '..', 'target');
    let jars = [];
    try {
        jars = fs.readdirSync(targetDir).filter(
            (f) => /^glados-claw-.*\.jar$/.test(f) && !f.startsWith('original-')
        );
    } catch (_) { /* target 不存在 */ }
    if (jars.length === 0) return null;
    jars.sort((a, b) => a.localeCompare(b, undefined, { numeric: true }));
    return path.join(targetDir, jars[jars.length - 1]);
}

/** 请求 /api/auth/check：返回 { reachable, isGateway }。端口被别的服务占用时 reachable=true 但 isGateway=false */
function probe(timeoutMs = 2000) {
    const { host, port } = getGateway();
    return new Promise((resolve) => {
        const req = http.get({ host, port, path: '/api/auth/check', timeout: timeoutMs }, (res) => {
            let body = '';
            res.setEncoding('utf8');
            res.on('data', (chunk) => { if (body.length < 4096) body += chunk; });
            res.on('end', () => {
                let isGateway = false;
                try {
                    const json = JSON.parse(body);
                    isGateway = json !== null && typeof json === 'object';
                } catch (_) { /* 非 JSON */ }
                resolve({ reachable: true, isGateway });
            });
        });
        req.on('error', () => resolve({ reachable: false, isGateway: false }));
        req.on('timeout', () => {
            req.destroy();
            resolve({ reachable: false, isGateway: false });
        });
    });
}

class BackendManager extends EventEmitter {
    /** @param {string} userDataDir Electron userData 目录（存放后端日志） */
    constructor(userDataDir, runtime = {}) {
        super();
        this.userDataDir = userDataDir;
        this.child = null;
        this.status = { state: 'stopped', reason: '', message: '' };
        this.stopping = false;
        this._starting = null;
        this._restarting = null;
        this._generation = 0;
        this.runtime = { spawn, probe, resolveJavaPath, resolveJarPath,
            getProxyConfig: () => null,
            startTimeoutMs: START_TIMEOUT_MS, pollIntervalMs: POLL_INTERVAL_MS, ...runtime };
    }

    get state() {
        return this.status.state;
    }

    get logPath() {
        const dir = path.join(this.userDataDir, 'logs');
        fs.mkdirSync(dir, { recursive: true });
        return path.join(dir, 'backend.log');
    }

    _logTailHas(re) {
        try {
            const fd = fs.openSync(this.logPath, 'r');
            try {
                const size = fs.fstatSync(fd).size;
                const len = Math.min(size, 8192);
                const buf = Buffer.alloc(len);
                fs.readSync(fd, buf, 0, len, size - len);
                return re.test(buf.toString('utf8'));
            } finally {
                fs.closeSync(fd);
            }
        } catch (_) {
            return false;
        }
    }

    _setStatus(state, reason = '', message = '') {
        this.status = { state, reason, message };
        this.emit('state', this.status);
    }

    /** 并发安全：重复调用复用同一次启动 */
    start(credentials) {
        if (!this._starting) {
            this.stopping = false;
            const generation = ++this._generation;
            this._starting = this._start(credentials, generation).finally(() => { this._starting = null; });
        }
        return this._starting;
    }

    _assertActive(generation) {
        if (this.stopping || generation !== this._generation) {
            throw new BackendError('cancelled', '后端启动已取消。');
        }
    }

    _javaArgs(jarPath, command) {
        const args = [
            '-Dfile.encoding=UTF-8',
            '-Dsun.stdout.encoding=UTF-8',
            '-Dsun.stderr.encoding=UTF-8',
            '-Dsun.jnu.encoding=UTF-8',
        ];
        if (process.env.GLADOS_DESKTOP_HOME) args.push(`-Duser.home=${homeDir()}`);
        args.push('-jar', jarPath, command);
        return args;
    }

    _spawnOptions() {
        const proxy = this.runtime.getProxyConfig && this.runtime.getProxyConfig();
        const env = { ...process.env };
        for (const key of [
            'GLADOS_DESKTOP_PROXY_ENABLED', 'GLADOS_DESKTOP_PROXY_TYPE',
            'GLADOS_DESKTOP_PROXY_HOST', 'GLADOS_DESKTOP_PROXY_PORT',
            'GLADOS_DESKTOP_PROXY_USERNAME', 'GLADOS_DESKTOP_PROXY_PASSWORD',
            'GLADOS_DESKTOP_PROXY_NO_PROXY',
        ]) delete env[key];
        if (proxy && proxy.enabled && proxy.host && Number.isInteger(proxy.port)) {
            env.GLADOS_DESKTOP_PROXY_ENABLED = 'true';
            env.GLADOS_DESKTOP_PROXY_TYPE = proxy.type === 'socks5' ? 'socks5' : 'http';
            env.GLADOS_DESKTOP_PROXY_HOST = proxy.host;
            env.GLADOS_DESKTOP_PROXY_PORT = String(proxy.port);
            env.GLADOS_DESKTOP_PROXY_USERNAME = proxy.username || '';
            env.GLADOS_DESKTOP_PROXY_PASSWORD = proxy.password || '';
            env.GLADOS_DESKTOP_PROXY_NO_PROXY = proxy.noProxy || 'localhost,127.0.0.1,::1';
        }
        return { stdio: ['ignore', 'pipe', 'pipe'], windowsHide: true, env };
    }

    async _initialize(javaPath, jarPath, credentials, generation) {
        const username = typeof credentials.username === 'string' ? credentials.username.trim() : '';
        const password = typeof credentials.password === 'string' ? credentials.password.trim() : '';
        if (!username || username.length > 128 || /[\r\n]/.test(username)
            || password.length < 12 || password.length > 1024 || /[\r\n]/.test(password)) {
            throw this._fail('setup-required', '请输入有效用户名（最多 128 字符）和密码（12 至 1024 字符）。');
        }
        this._setStatus('starting', '', '正在初始化配置、工作空间和模板文件…');
        const args = [...this._javaArgs(jarPath, 'onboard'), '--desktop'];
        const log = fs.createWriteStream(this.logPath, { flags: 'a' });
        log.write(`\n===== ${new Date().toISOString()} onboard --desktop =====\n`);
        let timer;
        let timedOut = false;
        let child;
        try {
            await new Promise((resolve, reject) => {
                child = this.runtime.spawn(javaPath, args, { ...this._spawnOptions(), stdio: ['pipe', 'pipe', 'pipe'] });
                this.child = child;
                child.stdout.pipe(log, { end: false });
                child.stderr.pipe(log, { end: false });
                child.once('error', reject);
                child.stdin.on('error', () => { /* Child failure is handled by error/close. */ });
                child.once('close', (code, signal) => {
                    if (!log.writableEnded) log.write(`===== onboard exit code=${code} signal=${signal} =====\n`);
                    if (code === 0 && !timedOut) resolve();
                    else reject(new Error(timedOut ? '初始化超时，请检查目录写入权限后重试。' : `初始化进程退出（code=${code}），请查看后端日志后重试。`));
                });
                timer = setTimeout(() => {
                    timedOut = true;
                    child.kill('SIGKILL');
                }, this.runtime.startTimeoutMs);
                // Credentials never enter process arguments or desktop logs.
                child.stdin.end(JSON.stringify({ username, password }));
            });
        } catch (err) {
            this._assertActive(generation);
            throw this._fail('onboard-failed', err.message);
        } finally {
            clearTimeout(timer);
            if (this.child === child) this.child = null;
            log.end();
        }
        this._assertActive(generation);
        if (!isFile(path.join(homeDir(), '.glados', 'config.json'))) {
            throw this._fail('onboard-failed', '初始化结束但未生成配置文件，请查看后端日志后重试。');
        }
    }

    async _start(credentials, generation) {
        const found = await this.runtime.probe();
        this._assertActive(generation);
        if (found.reachable) {
            if (!found.isGateway) {
                const { port } = getGateway();
                throw this._fail('port-conflict',
                    `端口 ${port} 已被其他程序占用（不是 GLaDOS 后端），无法启动。请关闭占用该端口的程序后点击「重试」。`);
            }
            // 已有 Gateway 在跑（用户手动开的）：直接复用，且 stop() 不会动它
            this._setStatus('running');
            return { reused: true };
        }

        const javaPath = this.runtime.resolveJavaPath();
        if (!javaPath) {
            throw this._fail('no-java', '未找到 Java 17 运行环境。请安装 JDK 17 或设置 JAVA_HOME 后重试。');
        }
        const jarPath = this.runtime.resolveJarPath();
        if (!jarPath) {
            throw this._fail('no-jar', '找不到后端 jar（target/ 或 resources/backend/ 均无），请先构建后端。');
        }

        const initialized = !fs.existsSync(path.join(homeDir(), '.glados', 'config.json'));
        if (initialized) {
            if (!credentials || typeof credentials !== 'object') {
                throw this._fail('setup-required', '首次使用需要创建本机访问账号，并初始化配置和工作空间。');
            }
            await this._initialize(javaPath, jarPath, credentials, generation);
        }
        this._assertActive(generation);
        this._setStatus('starting', '', '正在启动 GLaDOS 后端服务…');
        const args = this._javaArgs(jarPath, 'gateway');

        const logStream = fs.createWriteStream(this.logPath, { flags: 'a' });
        logStream.write(`\n===== ${new Date().toISOString()} spawn ${javaPath} ${args.join(' ')} =====\n`);
        const child = this.runtime.spawn(javaPath, args, this._spawnOptions());
        this.child = child;
        child.stdout.pipe(logStream, { end: false });
        child.stderr.pipe(logStream, { end: false });
        child.on('error', (err) => {
            logStream.end(`spawn error: ${err.message}\n`);
            if (this.child === child) this.child = null;
            if (!this.stopping) this._setStatus('stopped', 'start-failed', `无法启动后端：${err.message}`);
        });
        child.on('exit', (code, signal) => {
            logStream.end(`===== exit code=${code} signal=${signal} =====\n`);
            if (this.child === child) this.child = null;
            if (this.stopping) {
                this._setStatus('stopped');
            } else if (this._logTailHas(/Address already in use|BindException/i)) {
                // 启动时端口（含 webhook 的 port+1）被占：给出可操作的提示，而不是笼统的「已退出」
                this._setStatus('stopped', 'port-conflict',
                    `网关端口 ${getGateway().webhookPort} / ${getGateway().port} 已被其他程序占用，无法启动后端。请释放端口后点击「重试」。`);
            } else {
                this._setStatus('stopped', 'crashed',
                    `后端进程已退出（code=${code}${signal ? ', signal=' + signal : ''}），详见日志。`);
            }
            this.emit('exit', { code, signal, intentional: this.stopping });
        });

        const deadline = Date.now() + this.runtime.startTimeoutMs;
        while (Date.now() < deadline) {
            await sleep(this.runtime.pollIntervalMs);
            this._assertActive(generation);
            if (this.child !== child) {
                // 子进程已退出：exit 处理器已写入 crashed 状态
                throw new BackendError(this.status.reason || 'crashed', this.status.message || '后端进程启动后立即退出，详见日志。');
            }
            const r = await this.runtime.probe();
            this._assertActive(generation);
            if (this.child !== child) throw new BackendError(this.status.reason || 'crashed', this.status.message);
            if (r.reachable && r.isGateway) {
                this._setStatus('running');
                return { reused: false, initialized };
            }
        }
        // 超时：杀掉半死不活的子进程，避免留下孤儿
        await this.stop();
        throw this._fail('timeout',
            `后端启动超时（${START_TIMEOUT_MS / 1000} 秒内未就绪）。若端口被占用请先释放。`);
    }

    _fail(reason, message) {
        this._setStatus('stopped', reason, message);
        return new BackendError(reason, message);
    }

    /** 外部服务不归壳管理；仅在它已不可达时尝试启动本地后端。 */
    restart() {
        if (this._restarting) return this._restarting;
        this._restarting = (async () => {
            if (!this.child && this.state === 'running') {
                const current = await this.runtime.probe();
                if (current.reachable) throw new BackendError('external-backend',
                    '当前后端由其他程序启动，桌面应用无法重启它。请先在启动该服务的位置停止它，再重试。');
            }
            const starting = this._starting;
            await this.stop();
            if (starting) await starting.catch(() => {});
            const result = await this.start();
            if (result.reused) throw new BackendError('external-backend',
                '检测到由其他程序启动的后端，桌面应用无法重启它。请先在启动该服务的位置停止它，再重试。');
            return result;
        })().finally(() => { this._restarting = null; });
        return this._restarting;
    }

    /** 优雅停止：SIGTERM 触发 Java shutdown hook，超时再 SIGKILL。仅停止自己拉起的子进程。 */
    async stop() {
        this.stopping = true;
        ++this._generation;
        const child = this.child;
        if (!child) {
            if (this.status.state !== 'stopped') this._setStatus('stopped');
            return;
        }
        this.stopping = true;
        const exited = waitForExit(child, STOP_GRACE_MS);
        child.kill('SIGTERM');
        await exited;
        if (child.exitCode === null && child.signalCode === null) {
            try { child.kill('SIGKILL'); } catch (_) { /* already dead */ }
            await waitForExit(child, 2000);
        }
        if (this.child === child) this.child = null;
        this._setStatus('stopped');
    }

    get ownsProcess() {
        return this.child !== null;
    }
}

module.exports = { BackendManager, BackendError, resolveJavaPath, resolveJarPath, probe };
