// Shimeji 进程管理（重量级桌宠）
//
// 职责：spawn / stop / 崩溃检测 / 状态查询 / 控制命令。
// 协议来源：shimeji 仓库 docs/glados-ai-integration-design.md §4
//   - 启动参数：--glados-managed --glados-port 0 --glados-home <dir>
//   - 端口文件：<home>/glados-bridge.port（内容是实际监听端口）
//   - GET /status  → { role, count, paused, behavior, managed, version }
//   - POST /control { cmd, role?, behavior? } → { ok } | { ok:false, error }

const { spawn } = require('child_process');
const fs = require('fs');
const path = require('path');
const http = require('http');
const { EventEmitter } = require('events');

const PORT_FILE = 'glados-bridge.port';
const COMMANDS = new Set(['setRole', 'setBehavior', 'pause', 'resume', 'createMascot', 'remainOne', 'disposeAll', 'quit']);

/**
 * 默认 JVM 内存约束。
 *
 * 不设置时 JVM 的默认 MaxHeapSize 是物理内存的 1/4（16GB 机器即 4GB），
 * G1 会随运行时间逐步扩展堆，长跑后 RSS 能到 1GB 上下——对桌宠这种
 * 「一个角色 + 一张图集」的负载完全没必要。
 *
 * 实测（macOS + Java 17，3000 次行为切换压测）：
 *   默认(G1)          峰值 RSS 216MB  committed heap 68MB
 *   Xmx128m+SerialGC  峰值 RSS 126MB  committed heap 23MB
 * 选 SerialGC 而不是 G1：128MB 小堆下 G1 的 region 管理开销反而更重，
 * 实测 RSS 168MB vs SerialGC 107MB。堆本来就小，GC 停顿不影响动画。
 */
const DEFAULT_JVM = {
    maxHeapMb: 128,
    initialHeapMb: 32,
    options: ['-XX:+UseSerialGC', '-XX:MaxMetaspaceSize=96m', '-XX:+ExitOnOutOfMemoryError'],
};

function buildJvmArgs(options = {}) {
    const config = {
        maxHeapMb: Number.isFinite(options.maxHeapMb) ? options.maxHeapMb : DEFAULT_JVM.maxHeapMb,
        initialHeapMb: Number.isFinite(options.initialHeapMb) ? options.initialHeapMb : DEFAULT_JVM.initialHeapMb,
        options: Array.isArray(options.options) ? options.options : DEFAULT_JVM.options,
    };
    const args = [];
    if (config.maxHeapMb > 0) args.push(`-Xmx${Math.round(config.maxHeapMb)}m`);
    if (config.initialHeapMb > 0) args.push(`-Xms${Math.round(config.initialHeapMb)}m`);
    for (const option of config.options) {
        // 只接受 JVM 风格参数：-Xmx… / -XX:… / -D…，必须以单个 - 开头。
        // `--foo` 这类是应用程序长选项（如 Shimeji 自己的 --glados-managed），
        // 放进 JVM 参数区会让 java 直接报 "Unrecognized option" 启动失败。
        if (typeof option === 'string' && /^-[^-]/.test(option)) args.push(option);
    }
    return args;
}

function sleep(ms) { return new Promise((resolve) => setTimeout(resolve, ms)); }

class ShimejiManager extends EventEmitter {
    constructor({
        platform = process.platform,
        homeDir,
        resolveJar,
        resolveJava,
        spawnFn = spawn,
        logger = console,
        portTimeoutMs = 15000,
        quitTimeoutMs = 5000,
        requestTimeoutMs = 3000,
        jvmOptions = null,
    } = {}) {
        super();
        this.platform = platform;
        this.homeDir = homeDir;
        this.resolveJar = resolveJar;
        this.resolveJava = resolveJava;
        this.spawnFn = spawnFn;
        this.logger = logger;
        this.portTimeoutMs = portTimeoutMs;
        this.quitTimeoutMs = quitTimeoutMs;
        this.requestTimeoutMs = requestTimeoutMs;
        this.jvmOptions = jvmOptions || {};
        this.child = null;
        this.state = 'stopped';
        this.port = null;
        this.role = '';
        this.stopping = false;
        this.restartTimes = [];
        this.lastError = '';
        this.logStream = null;
    }

    portFile() { return path.join(this.homeDir, PORT_FILE); }

    /**
     * 解析 Shimeji 的工作目录。
     * Shimeji 用相对路径读 conf/settings.properties 与 img/，必须指向资源根目录。
     * 兼容两种 DLC 布局：
     *   <dlc>/conf + <dlc>/img + <dlc>/shimeji.jar
     *   <dlc>/app/conf + <dlc>/app/img + <dlc>/app/shimeji.jar
     */
    resolveWorkDir(jar) {
        const jarDir = path.dirname(jar);
        if (fs.existsSync(path.join(jarDir, 'conf'))) return jarDir;
        const parent = path.dirname(jarDir);
        if (fs.existsSync(path.join(parent, 'conf'))) return parent;
        return jarDir;
    }

    /** 清除残留端口文件；否则上一次崩溃的旧端口会被误读。 */
    clearPortFile() {
        try { fs.rmSync(this.portFile(), { force: true }); } catch (_) { /* ignore */ }
    }

    status() {
        return { state: this.state, port: this.port, role: this.role, lastError: this.lastError, pid: this.child && this.child.pid || null };
    }

    setState(next) {
        if (this.state === next) return;
        this.state = next;
        this.emit('state', this.status());
    }

    async start({ role = '', jarPath, javaPath, logFile } = {}) {
        if (this.child) return { ok: false, error: { code: 'ALREADY_RUNNING', message: 'Shimeji 已在运行' } };
        const jar = jarPath || (this.resolveJar && this.resolveJar());
        if (!jar || !fs.existsSync(jar)) {
            const message = '未找到 Shimeji 资源（shimeji.jar），请先安装重量级桌宠资源包';
            this.lastError = message;
            this.setState('stopped');
            return { ok: false, error: { code: 'MISSING_RESOURCE', message } };
        }
        const java = javaPath || (this.resolveJava && this.resolveJava());
        if (!java) {
            const message = '未找到可用的 Java 运行时，无法启动 Shimeji';
            this.lastError = message;
            this.setState('stopped');
            return { ok: false, error: { code: 'MISSING_JAVA', message } };
        }

        this.clearPortFile();
        this.role = String(role || '');
        this.stopping = false;
        this.lastError = '';
        this.setState('starting');

        try {
            fs.mkdirSync(this.homeDir, { recursive: true });
            if (logFile) {
                fs.mkdirSync(path.dirname(logFile), { recursive: true });
                this.logStream = fs.createWriteStream(logFile, { flags: 'a' });
            }
        } catch (error) {
            this.logger.warn('[shimeji] 准备目录失败:', error.message);
        }

        const args = [
            // JVM 内存约束必须放在 -jar 之前，否则会被当作程序参数传给 Shimeji。
            ...buildJvmArgs(this.jvmOptions),
            '-Dfile.encoding=UTF-8',
            '-jar', jar,
            '--glados-managed',
            '--glados-port', '0',
            '--glados-home', this.homeDir,
        ];

        let child;
        try {
            // Shimeji 通过相对路径读取 conf/settings.properties 与 img/，
            // cwd 必须是资源根目录（jar 通常就在该目录或其下）。
            child = this.spawnFn(java, args, {
                cwd: this.resolveWorkDir(jar),
                stdio: ['ignore', 'pipe', 'pipe'],
                windowsHide: true,
            });
        } catch (error) {
            this.lastError = error.message;
            this.setState('crashed');
            return { ok: false, error: { code: 'SPAWN_FAILED', message: error.message } };
        }
        this.child = child;

        if (child.stdout) child.stdout.on('data', (chunk) => { if (this.logStream) this.logStream.write(chunk); });
        if (child.stderr) child.stderr.on('data', (chunk) => { if (this.logStream) this.logStream.write(chunk); });

        child.once('error', (error) => {
            this.lastError = error.message;
            this.logger.warn('[shimeji] 进程错误:', error.message);
        });
        child.once('exit', (code, signal) => {
            const expected = this.stopping;
            this.child = null;
            this.port = null;
            this.setState(expected ? 'stopped' : 'crashed');
            this.emit('exit', { code, signal, expected });
        });

        const port = await this.waitForPort();
        if (!port) {
            this.forceKill();
            const message = 'Shimeji 启动超时（未生成端口文件）';
            this.lastError = message;
            this.setState('crashed');
            return { ok: false, error: { code: 'START_TIMEOUT', message } };
        }
        this.port = port;
        this.setState('running');
        return { ok: true, port };
    }

    /** 超时兜底 kill：只在 start 失败路径调用。 */
    forceKill() {
        this.stopping = true;
        try { if (this.child) this.child.kill('SIGKILL'); } catch (_) { /* ignore */ }
        this.child = null;
        this.port = null;
        this.clearPortFile();
    }

    async waitForPort() {
        const deadline = Date.now() + this.portTimeoutMs;
        while (Date.now() < deadline) {
            if (!this.child) return null;
            try {
                const raw = fs.readFileSync(this.portFile(), 'utf8').trim();
                const port = Number.parseInt(raw, 10);
                if (Number.isInteger(port) && port > 0 && port < 65536) return port;
            } catch (_) { /* 文件未生成 */ }
            await sleep(200);
        }
        return null;
    }

    request(method, urlPath, body) {
        return new Promise((resolve, reject) => {
            if (!this.port) {
                reject(new Error('bridge not ready'));
                return;
            }
            const payload = body ? Buffer.from(JSON.stringify(body), 'utf8') : null;
            const req = http.request({
                host: '127.0.0.1',
                port: this.port,
                path: urlPath,
                method,
                timeout: this.requestTimeoutMs,
                headers: payload ? { 'content-type': 'application/json; charset=utf-8', 'content-length': payload.length } : {},
            }, (res) => {
                const chunks = [];
                res.on('data', (chunk) => chunks.push(chunk));
                res.on('end', () => {
                    const text = Buffer.concat(chunks).toString('utf8');
                    let json = null;
                    try { json = JSON.parse(text); } catch (_) { /* 非 JSON */ }
                    resolve({ statusCode: res.statusCode, json, text });
                });
            });
            req.on('timeout', () => req.destroy(new Error('request timeout')));
            req.on('error', reject);
            if (payload) req.write(payload);
            req.end();
        });
    }

    async getStatus() {
        try {
            const res = await this.request('GET', '/status');
            if (res.statusCode !== 200 || !res.json) return { ok: false, error: { code: 'BAD_RESPONSE', message: `HTTP ${res.statusCode}` } };
            return { ok: true, status: res.json };
        } catch (error) {
            return { ok: false, error: { code: 'REQUEST_FAILED', message: error.message } };
        }
    }

    /** 发送控制命令；命令白名单在本地先校验一次。 */
    async sendControl(cmd, params = {}) {
        if (!COMMANDS.has(cmd)) return { ok: false, error: { code: 'UNKNOWN_COMMAND', message: `不支持的命令：${cmd}` } };
        if (this.state !== 'running') return { ok: false, error: { code: 'NOT_RUNNING', message: 'Shimeji 未运行' } };
        try {
            const res = await this.request('POST', '/control', { cmd, ...params });
            if (res.json && res.json.ok === true) {
                if (cmd === 'setRole' && params.role) this.role = String(params.role);
                return { ok: true };
            }
            const message = (res.json && res.json.error) || `HTTP ${res.statusCode}`;
            return { ok: false, error: { code: 'COMMAND_FAILED', message } };
        } catch (error) {
            return { ok: false, error: { code: 'REQUEST_FAILED', message: error.message } };
        }
    }

    async stop() {
        if (!this.child) {
            this.clearPortFile();
            this.setState('stopped');
            return { ok: true };
        }
        this.stopping = true;
        try {
            await this.request('POST', '/control', { cmd: 'quit' });
        } catch (_) { /* 忽略：后面还有 kill 兜底 */ }
        const deadline = Date.now() + this.quitTimeoutMs;
        while (Date.now() < deadline) {
            if (!this.child) break;
            await sleep(150);
        }
        if (this.child) {
            try { this.child.kill('SIGKILL'); } catch (_) { /* ignore */ }
            this.child = null;
        }
        if (this.logStream) {
            try { this.logStream.end(); } catch (_) { /* ignore */ }
            this.logStream = null;
        }
        this.clearPortFile();
        this.port = null;
        this.setState('stopped');
        return { ok: true };
    }

    /** 崩溃自愈限频：10 秒内最多 3 次重启。 */
    allowRestart() {
        const cutoff = Date.now() - 10000;
        this.restartTimes = this.restartTimes.filter((t) => t > cutoff);
        if (this.restartTimes.length >= 3) return false;
        this.restartTimes.push(Date.now());
        return true;
    }

    dispose() {
        this.removeAllListeners();
        try { if (this.child) this.child.kill('SIGKILL'); } catch (_) { /* ignore */ }
        this.child = null;
        if (this.logStream) {
            try { this.logStream.end(); } catch (_) { /* ignore */ }
            this.logStream = null;
        }
    }
}

module.exports = { ShimejiManager, PORT_FILE, COMMANDS, DEFAULT_JVM, buildJvmArgs };