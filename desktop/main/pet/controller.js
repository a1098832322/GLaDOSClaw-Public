const fs = require('fs');
const path = require('path');
const crypto = require('crypto');
const { execFile } = require('child_process');
const { promisify } = require('util');
const { EventEmitter } = require('events');
const { BrowserWindow, screen, dialog } = require('electron');
const semver = require('semver');
const { PetStore } = require('./store');
const { validatePackageDirectory, validateManifest, issue } = require('./validator');
const { SEMANTICS, activityForEvent, safeActivity, actionSemantic } = require('./activity');
const { ShimejiManager } = require('./shimeji-manager');
const { ShimejiBridge } = require('./shimeji-bridge');
const execFileAsync = promisify(execFile);

const PET_PRELOAD = path.join(__dirname, '..', '..', 'preload', 'pet-preload.js');
const PET_SHELL = path.join(__dirname, '..', '..', 'renderer', 'pet-shell', 'index.html');
const BUBBLE_SHELL = path.join(__dirname, '..', '..', 'renderer', 'pet-shell', 'bubble.html');
const BUBBLE_PRELOAD = path.join(__dirname, '..', '..', 'preload', 'pet-bubble-preload.js');
const APPROVAL_SHELL = path.join(__dirname, '..', '..', 'renderer', 'pet-shell', 'approval.html');
const APPROVAL_PRELOAD = path.join(__dirname, '..', '..', 'preload', 'pet-approval-preload.js');
const PET_DEFAULT_ROOT = path.join(__dirname, '..', '..', 'resources', 'pet-default');
// 重量级（Shimeji）的内置资源：引擎包（jar + conf）与默认皮肤（img/<角色>）。
// 与轻量级 pet-default 同一思路——随包携带，首次使用时安装到用户目录，
// 之后由用户手动更新，不做自动更新。
//
// 打包后这些文件被 asarUnpack 解到 app.asar.unpacked：Java 子进程必须从真实
// 文件路径启动 jar，asar 内路径 spawn 会失败，所以这里改写到解包目录。
const PET_HEAVY_ROOT = resolveResourcePath(path.join(__dirname, '..', '..', 'resources', 'pet-heavy'));
const BUBBLE_TIMEOUT_MS = 15000;
const PET_WINDOW_WIDTH = 160;
const PET_WINDOW_HEIGHT = 202;

// 7zip-bin 的 path7za 在打包后指向 app.asar 内部：Electron 补丁过的 fs 会让
// existsSync 返回 true（能读出文件内容），但 child_process 无法执行归档内的路径
// （实测 spawn 直接失败）。因此必须改写到 electron-builder asarUnpack 生成的
// app.asar.unpacked 同级目录，并拒绝任何仍落在 .asar 内的候选，避免误判成可用。
const SEVENZIP_FALLBACK_HINT = '未随包携带解压组件（7zip-bin），请改为导入已展开的皮肤目录，或重新打包并配置 asarUnpack。';
// 打包后 7za 存在但不可执行（npm 安装时统一成 0644），spawn 报 EACCES。
// 提示要短到能放进 toast，同时给出用户真能照做的两步。
const SEVENZIP_NOT_EXECUTABLE_HINT = '随包解压组件（7za）缺少执行权限，无法解压 ZIP。'
    + '请把应用拖到「应用程序」后重试，或改为导入已展开的皮肤目录。';

function sevenZipCandidates(reported) {
    const list = [];
    const asarSep = `${path.sep}app.asar${path.sep}`;
    if (reported) {
        list.push(reported);
        const at = reported.indexOf(asarSep);
        if (at >= 0) list.push(reported.slice(0, at) + `${path.sep}app.asar.unpacked${path.sep}` + reported.slice(at + asarSep.length));
    }
    return list;
}

/**
 * 确认文件可执行；npm 装的 7za 是 0644，能读不能执行，这里顺手补一次权限。
 * 应用装在只读位置（挂载中的 dmg）时 chmod 会失败，此时如实返回 false。
 */
function ensureExecutable(file, { access = fs.accessSync, chmod = fs.chmodSync } = {}) {
    try { access(file, fs.constants.X_OK); return true; } catch (_) { /* 继续尝试补执行位 */ }
    try {
        chmod(file, 0o755);
        access(file, fs.constants.X_OK);
        return true;
    } catch (_) { return false; }
}

function resolveSevenZip({ requireImpl = () => require('7zip-bin'), platform = process.platform, exists = fs.existsSync, envPath = process.env.PATH || '', isExecutable = ensureExecutable, diagnostics } = {}) {
    let reported = null;
    try { reported = requireImpl().path7za; } catch (_) { /* 依赖缺失：走系统 PATH 兜底 */ }
    for (const candidate of sevenZipCandidates(reported)) {
        if (candidate.includes(`${path.sep}app.asar${path.sep}`)) continue;
        if (!exists(candidate)) continue;
        // 存在 ≠ 能执行：打包产物里 7za 往往是 0644，直接交给 spawn 只会得到 EACCES。
        if (!isExecutable(candidate)) {
            if (diagnostics) diagnostics.notExecutable = candidate;
            continue;
        }
        return candidate;
    }
    // 兜底：系统安装的 7z/7za。逐个探测 PATH，避免把不存在的命令名交给 spawn
    // 而抛出难以理解的 "spawn 7z ENOENT"。
    const names = platform === 'win32' ? ['7z.exe'] : ['7za', '7z'];
    for (const dir of envPath.split(path.delimiter).filter(Boolean)) {
        for (const name of names) {
            const full = path.join(dir, name);
            if (exists(full) && isExecutable(full)) return full;
        }
    }
    return null;
}

/** spawn 失败原因转成可照做的中文提示；其余错误原样透出，便于排查。 */
function describeSpawnFailure(error) {
    const code = error && error.code;
    if (code === 'EACCES' || code === 'EPERM') return SEVENZIP_NOT_EXECUTABLE_HINT;
    if (code === 'ENOENT') return SEVENZIP_FALLBACK_HINT;
    return (error && error.message) || 'ZIP 解压失败';
}

/**
 * 把 resources 下的路径改写到 asarUnpack 生成的解包目录。
 *
 * 打包后 app.asar 内的 jar 无法被 Java 子进程执行；electron-builder 会把
 * asarUnpack 命中的文件放到同级的 app.asar.unpacked 下，路径形态等价。
 */
function resolveResourcePath(target) {
    const asarSep = `${path.sep}app.asar${path.sep}`;
    const at = target.indexOf(asarSep);
    if (at >= 0) {
        return target.slice(0, at) + `${path.sep}app.asar.unpacked${path.sep}` + target.slice(at + asarSep.length);
    }
    return target;
}

function clone(value) { return JSON.parse(JSON.stringify(value)); }
function now() { return new Date().toISOString(); }
function nonceKey(value) { return String(value || '').trim().slice(0, 128); }
function codePointLength(value) { return [...String(value || '')].length; }

// 复制 Shimeji 资源时过滤系统垃圾，避免把 Thumbs.db / .DS_Store 一并装进去
const SHIMEJI_COPY_SKIP = new Set(['Thumbs.db', 'thumbs.db', '.DS_Store', 'desktop.ini']);
function shimejiCopyFilter(src) {
    return !SHIMEJI_COPY_SKIP.has(path.basename(src));
}

class PetController extends EventEmitter {
    constructor({ app, BrowserWindowClass = BrowserWindow, dialogApi = dialog, screenApi = screen, platform = process.platform, prefs, auth, apiProxy, mainWindow, userDataDir, sendMain, resolveJavaPath }) {
        super();
        this.app = app;
        this.BrowserWindow = BrowserWindowClass;
        this.dialog = dialogApi;
        this.screen = screenApi;
        this.platform = platform;
        this.resolveJavaPath = resolveJavaPath;
        this.prefs = prefs;
        this.auth = auth;
        this.apiProxy = apiProxy;
        this.mainWindow = mainWindow;
        this.sendMain = sendMain || (() => {});
        this.store = new PetStore(userDataDir || app.getPath('userData'));
        try { this.ensureBuiltInComponents(); } catch (error) { console.warn('[pet] built-in component setup failed:', error.message); }
        try { this.ensureBuiltInHeavy(); } catch (error) { console.warn('[pet] built-in heavy component setup failed:', error.message); }
        this.petWindow = null;
        this.chatWindow = null;
        this.bubbleWindow = null;
        this.approvalWindow = null;
        this.approvals = [];
        this.seenApprovals = new Set();
        this.approvalBusy = false;
        this.approvalRevision = 0;
        this.bubbleTimer = null;
        this.bubbleHovered = false;
        this.bubbleText = '';
        this.lastExternalReply = '';
        this.generation = 0;
        this.drag = null;
        this.pollTimer = null;
        this.refreshing = false;
        this.request = null;
        this.bindingPromise = null;
        this.nonces = new Map();
        this.replyProjection = [];
        this.hydratedSessionId = '';
        this.historyError = '';
        this.snapshot = {
            schemaVersion: 1, revision: 0, bindingEpoch: 1, sessionId: '', turnId: '', connection: 'locked',
            taskState: 'idle', attentionKind: null, presentation: 'idle', label: '请先登录', canSend: false,
            canCancel: false, updatedAt: now(),
        };
        // 重量级桌宠（Shimeji）：独立 Java 进程 + 状态桥
        this.shimeji = this.createShimejiManager();
        this.bridge = new ShimejiBridge({ manager: this.shimeji, logger: console });
        this.heavySwitching = false;
        // Shimeji 角色屏幕坐标缓存：/status 轮询时更新。
        // 轻量级角色窗口就是 petWindow，气泡直接相对它定位；
        // 重量级角色是独立 Java 进程，GLaDOS 拿不到窗口，
        // 只能靠桥上报的 mascots 坐标来放气泡。
        this.shimejiMascots = [];
        this.bindShimejiEvents();
    }

    /** 崩溃自愈：非预期退出且用户仍停留在重量级档时，按 autoRestart 重启（限频）。 */
    bindShimejiEvents() {
        this.shimeji.on('exit', async ({ expected }) => {
            if (expected) { this.emitState(); return; }
            const preferences = this.store.preferences();
            if (preferences.mode !== 'heavy' || !preferences.desiredEnabled) { this.emitState(); return; }
            const heavy = preferences.heavy || {};
            if (heavy.autoRestart === false) {
                console.warn('[pet] Shimeji 已退出，自动重启已关闭');
                this.emitState();
                return;
            }
            if (!this.shimeji.allowRestart()) {
                console.warn('[pet] Shimeji 反复崩溃，已停止自动重启');
                this.emitState();
                return;
            }
            console.warn('[pet] Shimeji 意外退出，正在重启');
            const restarted = await this.startHeavy(preferences).catch(() => null);
            if (restarted && restarted.ok) this.bridge.resync(this.snapshot);
            this.emitState();
        });
        this.shimeji.on('state', () => this.emitState());
    }

    /** 重量级桌宠（Shimeji）资源与运行时解析：jar 在 pet DLC 目录，Java 复用后端同一套探测。 */
    createShimejiManager() {
        this.shimejiResolveJar = () => this.resolveShimejiJar();
        return new ShimejiManager({
            platform: this.platform,
            homeDir: this.store.shimejiDir(),
            resolveJar: this.shimejiResolveJar,
            resolveJava: () => (typeof this.resolveJavaPath === 'function' ? this.resolveJavaPath() : null),
            logger: console,
            jvmOptions: this.heavyJvmOptions(),
        });
    }

    /**
     * 内置引擎声明的 JVM 内存约束。
     *
     * 读不到就返回空对象，交给 ShimejiManager 的 DEFAULT_JVM 兜底——
     * 用户手动导入的引擎没有 jvm 字段时也能受到内存限制。
     */
    heavyJvmOptions() {
        try {
            const manifest = JSON.parse(fs.readFileSync(path.join(PET_HEAVY_ROOT, 'engine', 'engine.json'), 'utf8'));
            return manifest && manifest.jvm && typeof manifest.jvm === 'object' ? manifest.jvm : {};
        } catch (_) { return {}; }
    }

    // ---------------------------------------------------------------- 重量级资源（引擎 / 皮肤）

    /**
     * 安装随包内置的 Shimeji 引擎与默认皮肤。
     *
     * 与轻量级 ensureBuiltInComponents 同一思路：包内资源首次使用时安装到用户目录，
     * 已存在则跳过；之后引擎与皮肤都由用户手动导入更新，不做自动更新。
     */
    ensureBuiltInHeavy() {
        const manifestFile = path.join(PET_HEAVY_ROOT, 'engine', 'engine.json');
        if (!fs.existsSync(manifestFile)) return false;
        let manifest;
        try { manifest = JSON.parse(fs.readFileSync(manifestFile, 'utf8')); } catch (_) { return false; }
        const engineDir = this.store.shimejiDir();
        const installed = this.store.installed();
        let changed = false;

        // 引擎：jar + conf，直接装在运行根。版本不一致时覆盖（随应用升级同步内置引擎）。
        // 除了 version，还要比 revision：内置引擎在「同版本内修 bug」很常见
        // （例如 glados-behaviors.xml 补 Action），只比 version 会导致
        // 用户机器上的旧 jar 永远不会被覆盖，修复看似提交了却没生效。
        const record = installed.heavyEngine || null;
        const jarOk = record && this.resolveShimejiJar();
        const confOk = record && fs.existsSync(path.join(engineDir, 'conf'));
        const revisionChanged = String(record?.revision || '') !== String(manifest.revision || '');
        if (!jarOk || !confOk || record.version !== manifest.version || record.id !== manifest.id || revisionChanged) {
            const staging = path.join(this.store.root, 'staging', `builtin-heavy-engine-${manifest.id}-${manifest.version}`);
            fs.rmSync(staging, { recursive: true, force: true });
            fs.cpSync(path.join(PET_HEAVY_ROOT, 'engine'), staging, { recursive: true, dereference: false, filter: shimejiCopyFilter });
            // 只替换 jar 与 conf，img/ 由皮肤管理，不能在这里清掉
            fs.rmSync(path.join(engineDir, 'conf'), { recursive: true, force: true });
            try {
                for (const item of fs.readdirSync(engineDir)) {
                    if (/\.jar$/i.test(item)) fs.rmSync(path.join(engineDir, item), { force: true });
                }
            } catch (_) { /* ignore */ }
            for (const item of fs.readdirSync(staging)) {
                fs.rmSync(path.join(engineDir, item), { recursive: true, force: true });
                fs.renameSync(path.join(staging, item), path.join(engineDir, item));
            }
            fs.rmSync(staging, { recursive: true, force: true });
            installed.heavyEngine = {
                id: manifest.id,
                version: manifest.version,
                revision: manifest.revision || '',
                displayName: manifest.displayName,
                license: manifest.license,
                source: 'builtin',
                installedAt: (record && record.installedAt) || now(),
                root: engineDir,
            };
            changed = true;
        }

        // 皮肤：img/<角色>。只补缺失的，不覆盖用户已导入的同名皮肤。
        const skinsRoot = path.join(PET_HEAVY_ROOT, 'skins');
        installed.heavySkins = installed.heavySkins || {};
        const imgDir = this.store.shimejiImgDir();
        if (fs.existsSync(skinsRoot)) {
            for (const entry of fs.readdirSync(skinsRoot)) {
                const skinRoot = path.join(skinsRoot, entry);
                if (!fs.statSync(skinRoot).isDirectory()) continue;
                let skinManifest = {};
                try { skinManifest = JSON.parse(fs.readFileSync(path.join(skinRoot, 'skin.json'), 'utf8')); } catch (_) { /* 允许无 manifest */ }
                const id = skinManifest.id || entry;
                const key = `${id}@${skinManifest.version || '1.0.0'}`;
                const targetDir = path.join(imgDir, entry);
                const key2 = installed.heavySkins[key];
                if (!fs.existsSync(targetDir)) {
                    const staging = path.join(this.store.root, 'staging', `builtin-heavy-skin-${id}`);
                    fs.rmSync(staging, { recursive: true, force: true });
                    fs.cpSync(skinRoot, staging, { recursive: true, dereference: false, filter: shimejiCopyFilter });
                    fs.rmSync(targetDir, { recursive: true, force: true });
                    fs.mkdirSync(path.dirname(targetDir), { recursive: true });
                    fs.renameSync(staging, targetDir);
                }
                if (!key2 || !fs.existsSync(targetDir)) {
                    installed.heavySkins[key] = {
                        id,
                        version: skinManifest.version || '1.0.0',
                        displayName: skinManifest.displayName || id,
                        folder: entry,
                        source: 'builtin',
                        installedAt: (key2 && key2.installedAt) || now(),
                        root: targetDir,
                    };
                    changed = true;
                }
            }
        }
        if (changed) this.store.saveInstalled(installed);
        return changed;
    }

    /** 清理 installed.json 中指向已删除目录的皮肤记录。 */
    pruneHeavySkins() {
        const installed = this.store.installed();
        installed.heavySkins = installed.heavySkins || {};
        let changed = false;
        for (const [key, record] of Object.entries(installed.heavySkins)) {
            if (!record || !record.folder || !fs.existsSync(path.join(this.store.shimejiImgDir(), record.folder))) {
                delete installed.heavySkins[key];
                changed = true;
            }
        }
        if (changed) this.store.saveInstalled(installed);
    }

    /** 已安装的重量级皮肤列表（按目录实际存在过滤）。 */
    heavySkins() {
        const installed = this.store.installed();
        const imgDir = this.store.shimejiImgDir();
        return Object.entries(installed.heavySkins || {})
            .filter(([, record]) => record && record.folder && fs.existsSync(path.join(imgDir, record.folder)))
            .map(([key, record]) => ({
                key,
                ...record,
                preview: this.heavySkinPreview(record),
                // 供前端直接拼 <img src>：glados-pet://asset/heavy-skin/<folder>/<file>
                previewUrl: (() => {
                    const file = this.heavySkinPreview(record);
                    return file ? `glados-pet://asset/heavy-skin/${encodeURIComponent(record.folder)}/${encodeURIComponent(file)}` : '';
                })(),
            }));
    }

    /**
     * 找 Shimeji 皮肤的预览图文件名。
     *
     * Shimeji 皮肤只有 shimeN.png 序列，没有专门的预览图，约定用 shime1.png
     * （原版就是这样：shime1 是站立姿态的首帧）。找不到则回退到序号最小的。
     */
    heavySkinPreview(record) {
        if (!record || !record.root) return '';
        const frames = [];
        try {
            for (const item of fs.readdirSync(record.root)) {
                const match = /^shime(\d+)\.png$/i.exec(item);
                if (match) frames.push({ file: item, index: Number(match[1]) });
            }
        } catch (_) { return ''; }
        if (!frames.length) return '';
        const first = frames.find((frame) => frame.index === 1);
        if (first) return first.file;
        frames.sort((a, b) => a.index - b.index);
        return frames[0].file;
    }

    /** 引擎包是否已安装（jar 与 conf 都在运行根才算可用）。 */
    heavyEngineInstalled() {
        const dir = this.store.shimejiDir();
        return Boolean(this.resolveShimejiJar() && fs.existsSync(path.join(dir, 'conf')));
    }

    /**
     * Shimeji 的工作目录：运行根。
     * 引擎（jar + conf）与皮肤（img/<角色>）都装在这里，Shimeji 用相对路径读取。
     */
    shimejiWorkDir() {
        return this.store.shimejiDir();
    }

    /** 导入 Shimeji 引擎包（jar + conf），不影响已安装的皮肤。 */
    async importShimejiEngine(source) {
        if (!source || !fs.existsSync(source)) return this.error('PACKAGE_INVALID', '引擎包路径不存在');
        const isZip = fs.statSync(source).isFile();
        let root = source;
        let staging = null;
        try {
            if (isZip) {
                if (!/\.zip$/i.test(source)) return this.error('PACKAGE_INVALID', '仅支持 ZIP 或已展开的引擎目录');
                if (fs.statSync(source).size > 200 * 1024 * 1024) return this.error('PACKAGE_INVALID', '压缩包超过 200MB 限制');
                try { root = await this.extractZipRaw(source); } catch (error) { return this.error(error.code || 'PACKAGE_INVALID', error.message || 'ZIP 解压失败'); }
                staging = root;
            }
            const located = this.locateShimejiEngineRoot(root);
            if (!located) return this.error('PACKAGE_INVALID', '未找到 shimeji.jar 或其配套的 conf/ 目录。引擎包应包含 shimeji.jar 与 conf/');
            const compatible = await this.checkShimejiJar(located.jar);
            if (!compatible.ok) return compatible;

            const engineDir = this.store.shimejiEngineDir();
            const tmp = path.join(this.store.root, 'staging', `shimeji-engine-${crypto.randomUUID()}`);
            fs.mkdirSync(tmp, { recursive: true });
            fs.cpSync(located.root, tmp, { recursive: true, dereference: false, filter: shimejiCopyFilter });
            this.store.clearShimejiEngine();
            for (const item of fs.readdirSync(tmp)) fs.renameSync(path.join(tmp, item), path.join(engineDir, item));
            fs.rmSync(tmp, { recursive: true, force: true });

            const installed = this.store.installed();
            installed.heavyEngine = {
                id: 'shimeji',
                version: 'custom',
                displayName: 'Shimeji 引擎（手动导入）',
                source: 'imported',
                installedAt: now(),
                root: engineDir,
            };
            this.store.saveInstalled(installed);
            this.emitState();
            return { ok: true, path: engineDir, jar: this.resolveShimejiJar() };
        } catch (error) {
            return this.error(error.code || 'PACKAGE_INVALID', error.message || '引擎包安装失败');
        } finally {
            if (staging) fs.rmSync(staging, { recursive: true, force: true });
        }
    }

    /** 选择并导入 Shimeji 引擎包（jar + conf）。 */
    async pickAndImportShimejiEngine(mode = 'any') {
        const owner = this.mainWindowRef();
        const normalizedMode = ['file', 'directory'].includes(mode) ? mode : 'any';
        const properties = normalizedMode === 'file' ? ['openFile']
            : normalizedMode === 'directory' ? ['openDirectory'] : ['openFile', 'openDirectory'];
        const options = { properties };
        if (normalizedMode !== 'directory') options.filters = [{ name: 'Shimeji 引擎 ZIP', extensions: ['zip'] }];
        const result = await this.dialog.showOpenDialog(owner && !owner.isDestroyed() ? owner : undefined, options);
        if (result.canceled || !result.filePaths[0]) return { ok: true, canceled: true };
        return this.importShimejiEngine(result.filePaths[0]);
    }

    /** 选择并导入 Shimeji 皮肤（角色图片目录或 ZIP）。 */
    async pickAndImportShimejiSkin(mode = 'any') {
        const owner = this.mainWindowRef();
        const normalizedMode = ['file', 'directory'].includes(mode) ? mode : 'any';
        const properties = normalizedMode === 'file' ? ['openFile']
            : normalizedMode === 'directory' ? ['openDirectory'] : ['openFile', 'openDirectory'];
        const options = { properties };
        if (normalizedMode !== 'directory') options.filters = [{ name: 'Shimeji 皮肤 ZIP', extensions: ['zip'] }];
        const result = await this.dialog.showOpenDialog(owner && !owner.isDestroyed() ? owner : undefined, options);
        if (result.canceled || !result.filePaths[0]) return { ok: true, canceled: true };
        return this.importShimejiSkin(result.filePaths[0]);
    }

    /** 在目录中定位引擎根（含 shimeji.jar 与 conf/，最多向下 3 层）。 */
    locateShimejiEngineRoot(dir, depth = 0) {
        if (depth > 3) return null;
        const jar = this.findShimejiJar(dir);
        if (jar && fs.existsSync(path.join(dir, 'conf'))) return { root: dir, jar };
        // jar 在 conf 的上一级但当前目录只有 jar：也接受（conf 从同级补）
        if (jar) return { root: dir, jar };
        let entries = [];
        try { entries = fs.readdirSync(dir); } catch (_) { return null; }
        for (const item of entries) {
            const full = path.join(dir, item);
            try { if (!fs.statSync(full).isDirectory()) continue; } catch (_) { continue; }
            const found = this.locateShimejiEngineRoot(full, depth + 1);
            if (found) return found;
        }
        return null;
    }

    /** 导入一个或多个 Shimeji 皮肤（img/<角色> 形式，或含多个角色的目录/ZIP）。 */
    async importShimejiSkin(source) {
        if (!source || !fs.existsSync(source)) return this.error('PACKAGE_INVALID', '皮肤路径不存在');
        const isZip = fs.statSync(source).isFile();
        let root = source;
        let staging = null;
        try {
            if (isZip) {
                if (!/\.zip$/i.test(source)) return this.error('PACKAGE_INVALID', '仅支持 ZIP 或已展开的皮肤目录');
                if (fs.statSync(source).size > 100 * 1024 * 1024) return this.error('PACKAGE_INVALID', '皮肤包超过 100MB 限制');
                try { root = await this.extractZipRaw(source); } catch (error) { return this.error(error.code || 'PACKAGE_INVALID', error.message || 'ZIP 解压失败'); }
                staging = root;
            }
            const candidates = this.locateShimejiSkins(root);
            if (!candidates.length) {
                return this.error('PACKAGE_INVALID', '未找到皮肤图片目录。皮肤包应包含至少一个角色目录，目录内有 shime1.png 等图片');
            }
            const imgDir = this.store.shimejiImgDir();
            const installed = this.store.installed();
            installed.heavySkins = installed.heavySkins || {};
            const added = [];
            for (const skin of candidates) {
                const folder = skin.name;
                const targetDir = path.join(imgDir, folder);
                const staging2 = path.join(this.store.root, 'staging', `shimeji-skin-${crypto.randomUUID()}`);
                fs.mkdirSync(staging2, { recursive: true });
                fs.cpSync(skin.dir, staging2, { recursive: true, dereference: false, filter: shimejiCopyFilter });
                // 清单必须在 rename 之前读：rename 之后 staging2 已不存在，
                // 从旧路径读必然失败，会导致 version 恒为 1.0.0、displayName 恒为文件夹名。
                let manifest = {};
                try { manifest = JSON.parse(fs.readFileSync(path.join(staging2, 'skin.json'), 'utf8')); } catch (_) { /* 无 manifest 属正常 */ }
                fs.rmSync(targetDir, { recursive: true, force: true });
                fs.mkdirSync(path.dirname(targetDir), { recursive: true });
                fs.renameSync(staging2, targetDir);
                const key = `${folder}@${manifest.version || '1.0.0'}`;
                installed.heavySkins[key] = {
                    id: folder,
                    version: manifest.version || '1.0.0',
                    displayName: manifest.displayName || folder,
                    folder,
                    source: 'imported',
                    installedAt: now(),
                    root: targetDir,
                };
                added.push(folder);
            }
            this.store.saveInstalled(installed);
            this.emitState();
            return { ok: true, skins: added };
        } catch (error) {
            return this.error(error.code || 'PACKAGE_INVALID', error.message || '皮肤安装失败');
        } finally {
            if (staging) fs.rmSync(staging, { recursive: true, force: true });
        }
    }

    /**
     * 在目录中找皮肤：要么当前目录本身就是一个角色（含 shime1.png），
     * 要么下一层的若干子目录各自是角色。
     */
    locateShimejiSkins(dir, depth = 0) {
        if (depth > 2) return [];
        let entries = [];
        try { entries = fs.readdirSync(dir); } catch (_) { return []; }
        const hasShime = entries.some((item) => /^shime1\.png$/i.test(item));
        if (hasShime) return [{ name: path.basename(dir), dir }];
        const found = [];
        for (const item of entries) {
            const full = path.join(dir, item);
            try { if (!fs.statSync(full).isDirectory()) continue; } catch (_) { continue; }
            const nested = this.locateShimejiSkins(full, depth + 1);
            for (const skin of nested) {
                // 同一皮肤只保留一份（shime1.png 判定已覆盖）
                if (!found.some((s) => s.name === skin.name)) found.push(skin);
            }
        }
        return found;
    }

    /** 卸载一个皮肤。 */
    async removeShimejiSkin(folder) {
        const name = String(folder || '').trim();
        if (!name || name.includes('/') || name.includes('\\') || name === '.' || name === '..') {
            return this.error('INVALID_ARGUMENT', '皮肤名不合法');
        }
        const targetDir = path.join(this.store.shimejiImgDir(), name);
        fs.rmSync(targetDir, { recursive: true, force: true });
        const installed = this.store.installed();
        installed.heavySkins = installed.heavySkins || {};
        for (const [key, record] of Object.entries(installed.heavySkins)) {
            if (record && record.folder === name) delete installed.heavySkins[key];
        }
        this.store.saveInstalled(installed);
        const preferences = this.store.preferences();
        if (preferences.mode === 'heavy' && preferences.heavy?.role === name) {
            const remaining = this.heavySkins();
            this.store.savePreferences({ heavy: { role: remaining[0]?.folder || '' } });
            this.applyHeavyPreferences();
        }
        this.emitState();
        return { ok: true };
    }

    /** 卸载引擎包（保留皮肤目录，便于换引擎后继续使用）。 */
    async removeShimejiEngine() {
        const preferences = this.store.preferences();
        if (preferences.mode === 'heavy') await this.stopHeavy();
        this.store.clearShimejiEngine();
        const installed = this.store.installed();
        delete installed.heavyEngine;
        this.store.saveInstalled(installed);
        if (preferences.mode === 'heavy') this.store.savePreferences({ mode: 'light', desiredEnabled: false, visible: false });
        this.emitState();
        return { ok: true };
    }

    findShimejiJar(dir) {
        const candidates = [path.join(dir, 'shimeji.jar')];
        try {
            for (const item of fs.readdirSync(dir)) {
                if (/^shimeji.*\.jar$/i.test(item) && item !== 'shimeji.jar') candidates.push(path.join(dir, item));
            }
        } catch (_) { /* ignore */ }
        return candidates.find((file) => fs.existsSync(file)) || null;
    }

    /** 校验 jar 可执行性：必须包含 GLaDOS 控制桥类，否则启动后无法被控制。 */
    async checkShimejiJar(jar) {
        const size = fs.statSync(jar).size;
        if (size < 1024) return this.error('PACKAGE_INVALID', 'shimeji.jar 文件异常（过小）');
        const seven = this.resolveSevenZip({});
        if (!seven) return { ok: true, skippedJarCheck: true };
        try {
            const listing = await execFileAsync(seven, ['l', '-ba', jar], { maxBuffer: 16 * 1024 * 1024 });
            const hasBridge = /com[\\/]group_finity[\\/]mascot[\\/]glados[\\/]GladosBridge\.class/.test(String(listing.stdout || ''));
            if (!hasBridge) {
                return this.error('PACKAGE_INVALID', '该 shimeji.jar 不包含 GLaDOS 控制桥（旧版本）。请使用 shimeji 仓库 feature/glados-integration 分支的构建产物');
            }
            return { ok: true };
        } catch (error) {
            // 列包失败不阻断安装：可能是 7za 权限问题，交给启动阶段报错
            console.warn('[pet] 无法校验 shimeji.jar 内容：', error.message);
            return { ok: true, skippedJarCheck: true };
        }
    }

    /** 解析已安装的 shimeji.jar：运行根优先，兼容旧布局。 */
    resolveShimejiJar() {
        const dir = this.store.shimejiDir();
        const candidates = [
            path.join(dir, 'shimeji.jar'),
            path.join(dir, 'engine', 'shimeji.jar'),
            path.join(dir, 'app', 'shimeji.jar'),
        ];
        for (const file of candidates) {
            if (fs.existsSync(file)) return file;
        }
        // 允许任意 shimeji*.jar 命名
        try {
            for (const item of fs.readdirSync(dir)) {
                if (/^shimeji.*\.jar$/i.test(item)) return path.join(dir, item);
            }
        } catch (_) { /* ignore */ }
        return null;
    }

    /** 清空整份重量级资源（引擎 + 全部皮肤）。 */
    async removeShimeji() {
        const preferences = this.store.preferences();
        if (preferences.mode === 'heavy') await this.stopHeavy();
        this.store.clearShimeji();
        const installed = this.store.installed();
        delete installed.heavyEngine;
        installed.heavySkins = {};
        this.store.saveInstalled(installed);
        if (preferences.mode === 'heavy') this.store.savePreferences({ mode: 'light', desiredEnabled: false, visible: false });
        this.emitState();
        return { ok: true };
    }

    init() {
        this.auth.on('state', (state) => {
            if (!state || state.loggedIn === false) this.onAccountChanged('');
            else this.onAccountChanged(state.username || this.auth.username || '');
        });
        const p = this.store.preferences();
        // 只在用户上次明确「显示桌宠」（desiredEnabled 且 visible）时才恢复。
        // visible 默认为 true，所以必须同时看 desiredEnabled——否则全新用户
        // 一启动应用桌宠就自己冒出来。切档、改设置都不会走到这里。
        const shouldRestore = p.desiredEnabled === true && p.visible !== false;
        if (shouldRestore) {
            if (p.mode === 'heavy') {
                this.startHeavy(p).catch((error) => console.warn('[pet] 恢复重量级桌宠失败:', error.message));
            } else if (this.readyToRun()) {
                this.show();
            }
        }
        this.emitState();
    }

    componentDefinitions() {
        return [
            { kind: 'engine', folder: 'engine', manifestFile: 'engine.json' },
            { kind: 'skin', folder: 'skin-demo', manifestFile: 'skin.json' },
            { kind: 'action-pack', folder: 'action-pack-demo', manifestFile: 'action-pack.json' },
        ];
    }

    packageSize(root) {
        let size = 0;
        const walk = (dir) => {
            for (const item of fs.readdirSync(dir)) {
                const full = path.join(dir, item);
                const stat = fs.lstatSync(full);
                if (stat.isSymbolicLink()) continue;
                if (stat.isDirectory()) walk(full); else size += stat.size;
            }
        };
        walk(root);
        return size;
    }

    ensureBuiltInComponents() {
        const installed = this.store.installed();
        installed.engines = installed.engines || {};
        installed.skins = installed.skins || {};
        installed.actionPacks = installed.actionPacks || {};
        installed.active = installed.active || {};
        let changed = false;
        for (const definition of this.componentDefinitions()) {
            const sourceRoot = path.join(PET_DEFAULT_ROOT, definition.folder);
            const sourceManifest = path.join(sourceRoot, definition.manifestFile);
            if (!fs.existsSync(sourceManifest)) continue;
            const manifest = JSON.parse(fs.readFileSync(sourceManifest, 'utf8'));
            const checked = definition.kind === 'engine' ? this.validateEngine(sourceRoot) : validatePackageDirectory(sourceRoot, definition.kind);
            const target = this.store.packagePath(definition.kind, manifest.id, manifest.version);
            const bucketName = definition.kind === 'engine' ? 'engines' : definition.kind === 'skin' ? 'skins' : 'actionPacks';
            const bucket = installed[bucketName];
            const key = `${manifest.id}@${manifest.version}`;
            if (!fs.existsSync(target)) {
                fs.mkdirSync(path.dirname(target), { recursive: true });
                const staging = path.join(this.store.root, 'staging', `builtin-${definition.kind}-${manifest.id}-${manifest.version}`);
                fs.rmSync(staging, { recursive: true, force: true });
                fs.cpSync(sourceRoot, staging, { recursive: true, errorOnExist: true, dereference: false });
                fs.renameSync(staging, target);
                changed = true;
            }
            if (!bucket[key] || !fs.existsSync(bucket[key].root)) {
                bucket[key] = {
                    kind: definition.kind,
                    id: manifest.id,
                    version: manifest.version,
                    displayName: manifest.displayName,
                    author: manifest.author,
                    license: manifest.license,
                    root: target,
                    source: 'builtin',
                    installedAt: bucket[key]?.installedAt || now(),
                    manifest: checked.manifest,
                    compatible: true,
                    enabled: true,
                    size: this.packageSize(target),
                };
                changed = true;
            }
            if ((definition.kind === 'engine' || definition.kind === 'skin')
                && (!installed.active[definition.kind] || !bucket[installed.active[definition.kind]]
                    || !fs.existsSync(bucket[installed.active[definition.kind]].root))) {
                installed.active[definition.kind] = key;
                changed = true;
            }
        }
        if (changed) this.store.saveInstalled(installed);
        return installed;
    }

    readyToRun() {
        const installed = this.store.installed();
        installed.active = installed.active || {};
        const engine = installed.active && installed.active.engine ? installed.engines[installed.active.engine] : null;
        const skin = installed.active && installed.active.skin ? installed.skins[installed.active.skin] : null;
        return Boolean(engine && skin && fs.existsSync(engine.root) && fs.existsSync(skin.root));
    }

    currentUsername() { return this.auth.username || ''; }
    mainWindowRef() { return typeof this.mainWindow === 'function' ? this.mainWindow() : this.mainWindow; }

    binding() {
        const username = this.currentUsername();
        return username ? this.store.binding(username) : { sessionId: '', displayName: '桌宠' };
    }

    activeRecords() {
        const installed = this.store.installed();
        return {
            engine: installed.active?.engine ? installed.engines[installed.active.engine] || null : null,
            skin: installed.active?.skin ? installed.skins[installed.active.skin] || null : null,
            actionPacks: Object.values(installed.actionPacks || {}).filter((v) => v.enabled !== false),
        };
    }

    actionPackCompatibility(record, active = this.activeRecords()) {
        const pack = record?.manifest;
        if (!active.skin || !active.engine || !pack) return '缺少当前皮肤或引擎';
        if (pack.targetSkinId !== active.skin.id || !semver.satisfies(active.skin.version, pack.targetSkinRange)) return '不适用于当前皮肤';
        if (!semver.satisfies(active.engine.version, pack.engineRange)) return '不兼容当前引擎';
        return '';
    }

    runtimeSkin(active = this.activeRecords()) {
        if (!active.skin?.manifest) return null;
        const manifest = clone(active.skin.manifest);
        const assets = {};
        const actions = [];
        let prefix = '__glados_action_pack__';
        const skinFiles = new Set(Object.values(manifest.atlases).map((atlas) => atlas.file));
        while ([...skinFiles].some((file) => file.startsWith(prefix + '/'))) prefix += '_';
        for (const [index, pack] of active.actionPacks.entries()) {
            if (this.actionPackCompatibility(pack, active)) continue;
            for (const [name, atlas] of Object.entries(pack.manifest.atlases)) {
                const key = `pack:${pack.id}@${pack.version}:${name}`;
                const file = `${prefix}/${index}/${name}`;
                manifest.atlases[key] = { ...atlas, file };
                assets[file] = { kind: 'action-pack', id: pack.id, version: pack.version, file: atlas.file };
            }
            for (const [name, action] of Object.entries(pack.manifest.actions)) {
                const key = `pack:${pack.id}@${pack.version}:${name}`;
                manifest.actions[key] = { ...action, atlas: `pack:${pack.id}@${pack.version}:${action.atlas}`,
                    ...(action.fallback ? { fallback: `pack:${pack.id}@${pack.version}:${action.fallback}` } : {}) };
                actions.push({ key, name, packId: pack.id, packVersion: pack.version, packName: pack.displayName, frames: action.frames.length, loop: action.loop });
            }
        }
        if (!manifest.mappings?.waiting && manifest.actions.waiting) manifest.mappings = { ...manifest.mappings, waiting: 'waiting' };
        if (active.skin.source === 'builtin' && active.skin.id === 'glados-demo-pet') {
            const defaults = { approval: 'waiting', question: 'waiting', thinking: 'waiting', tool: 'running', collaborating: 'running', responding: 'wave', media: 'wave', retrying: 'waiting', interrupted: 'failed' };
            for (const [semantic, action] of Object.entries(defaults)) if (!manifest.mappings[semantic] && manifest.actions[action]) manifest.mappings[semantic] = action;
        }
        for (const [semantic, action] of Object.entries(this.store.override(active.skin.id).semanticMappings || {})) {
            if (SEMANTICS.includes(semantic) && manifest.actions[action]) manifest.mappings = { ...manifest.mappings, [semantic]: action };
        }
        return { manifest, assets, actions };
    }

    state() {
        const preferences = this.store.preferences();
        const installed = this.store.installed();
        const binding = this.binding();
        const active = this.activeRecords();
        return {
            ok: true,
            preferences: {
                desiredEnabled: Boolean(preferences.desiredEnabled), visible: preferences.visible !== false,
                alwaysOnTop: preferences.alwaysOnTop !== false, scale: preferences.scale,
                reduceMotion: preferences.reduceMotion, idleVariation: preferences.idleVariation !== false,
                replyBubbles: preferences.replyBubbles !== false,
                mode: preferences.mode || 'light', heavy: clone(preferences.heavy || {}),
            },
            installed: {
                engines: Object.values(installed.engines || {}).map((record) => this.publicRecord(record)),
                skins: Object.values(installed.skins || {}).map((record) => this.publicRecord(record)),
                actionPacks: Object.values(installed.actionPacks || {}).map((record) => ({ ...this.publicRecord(record), enabled: record.enabled !== false, compatibilityError: this.actionPackCompatibility(record, active) })),
                builtinSize: Object.values({ ...(installed.engines || {}), ...(installed.skins || {}), ...(installed.actionPacks || {}) })
                    .filter((record) => record.source === 'builtin').reduce((total, record) => total + (record.size || 0), 0),
                active: { engine: active.engine && active.engine.id, engineVersion: active.engine && active.engine.version, skin: active.skin && active.skin.id, skinVersion: active.skin && active.skin.version },
            },
            runtimeSkin: this.runtimeSkin(active),
            binding: { sessionId: binding.sessionId || '', displayName: binding.displayName || '桌宠' },
            overrides: active.skin ? this.store.override(active.skin.id) : null,
            engineMode: this.heavyState(),
            snapshot: { ...clone(this.snapshot), actionSemantic: actionSemantic(this.snapshot, Boolean(this.drag)) },
            projection: clone(this.replyProjection),
            historyError: this.historyError,
            activeRequest: this.request ? { requestId: this.request.requestId, text: this.request.text, content: this.request.content } : null,
            diagnostics: {
                windows: [this.petWindow, this.chatWindow].filter((w) => w && !w.isDestroyed()).length,
                petWindowId: this.petWindow && !this.petWindow.isDestroyed() ? this.petWindow.id : null,
                petWebContentsId: this.petWindow && !this.petWindow.isDestroyed() ? this.petWindow.webContents.id : null,
                chatWindowId: this.chatWindow && !this.chatWindow.isDestroyed() ? this.chatWindow.id : null,
                chatWebContentsId: this.chatWindow && !this.chatWindow.isDestroyed() ? this.chatWindow.webContents.id : null,
                generation: this.generation, activeRequests: this.request ? 1 : 0, poller: Boolean(this.pollTimer),
            },
        };
    }

    publicRecord(record) {
        return { id: record.id, version: record.version, displayName: record.displayName, author: record.author,
            license: record.license, kind: record.kind, source: record.source || 'local-unverified', size: record.size || 0,
            installedAt: record.installedAt, compatible: record.compatible !== false, root: undefined,
            engineRange: record.kind === 'skin' || record.kind === 'action-pack' ? record.manifest?.engineRange : undefined,
            manifest: record.kind === 'skin' ? record.manifest : undefined,
            preview: record.kind === 'skin' ? this.skinPreview(record) : undefined };
    }

    /**
     * 计算轻量级皮肤的预览来源。
     *
     * 优先用 manifest 声明的 preview 图片；没有就用图集里 idle 首帧裁剪，
     * 这样第三方皮肤即使只提供 atlases 也能看到长相，不至于全是占位块。
     * 返回 { type: 'image', url } 或 { type: 'atlas', url, frameWidth, frameHeight, columns, frame }。
     */
    skinPreview(record) {
        if (!record || !record.root) return null;
        const manifest = record.manifest || {};
        const base = `glados-pet://asset/skin/${encodeURIComponent(record.id)}/${encodeURIComponent(record.version)}`;
        const declared = manifest.preview;
        if (declared && typeof declared === 'string' && !declared.includes('..')) {
            const file = path.resolve(record.root, declared);
            if (file.startsWith(path.resolve(record.root) + path.sep) && fs.existsSync(file)) {
                return { type: 'image', url: `${base}/${declared.split(path.sep).join('/')}` };
            }
        }
        // 兜底：图集 idle 首帧
        const atlases = manifest.atlases || {};
        const idle = manifest.actions?.idle;
        const atlasKey = idle?.atlas || Object.keys(atlases)[0];
        const atlas = atlasKey ? atlases[atlasKey] : null;
        if (!atlas || !atlas.file) return null;
        const file = path.resolve(record.root, atlas.file);
        if (!file.startsWith(path.resolve(record.root) + path.sep) || !fs.existsSync(file)) return null;
        const frame = Array.isArray(idle?.frames) && idle.frames.length ? Number(idle.frames[0]) : 0;
        return {
            type: 'atlas',
            url: `${base}/${atlas.file.split(path.sep).join('/')}`,
            frameWidth: Number(atlas.frameWidth) || 0,
            frameHeight: Number(atlas.frameHeight) || 0,
            columns: Number(atlas.columns) || 1,
            frame: Number.isFinite(frame) ? frame : 0,
        };
    }

    emitState() {
        this.sendMain('pet:changed', this.state());
        for (const window of [this.petWindow, this.chatWindow]) if (window && !window.isDestroyed()) window.webContents.send('pet:state', this.state());
        this.emit('changed', this.state());
    }

    updateSnapshot(patch) {
        const nextPresentation = patch.presentation ?? this.snapshot.presentation;
        const nextTurnId = patch.turnId ?? this.snapshot.turnId;
        const newTurn = Boolean(nextTurnId && this.snapshot.turnId && nextTurnId !== this.snapshot.turnId);
        if (nextPresentation === 'review') {
            if (this.snapshot.presentation !== 'review' || newTurn || !this.snapshot.reviewStartedAt) patch = { ...patch, reviewStartedAt: Date.now() };
        } else if (this.snapshot.presentation === 'review') patch = { ...patch, reviewStartedAt: null };
        this.snapshot = { ...this.snapshot, ...patch, revision: this.snapshot.revision + 1, updatedAt: now() };
        this.pushShimejiState();
        this.emitState();
    }

    /** 把当前任务快照推给 Shimeji（桥内部去抖 + 去重，未启用时静默返回）。 */
    pushShimejiState() {
        try {
            if (this.bridge && this.bridge.enabled) this.bridge.onSnapshot(this.snapshot);
        } catch (error) {
            console.warn('[pet] Shimeji 状态推送失败:', error.message);
        }
    }

    async setPreferences(patch) {
        const input = patch && typeof patch === 'object' ? patch : {};
        const allowed = ['desiredEnabled', 'visible', 'alwaysOnTop', 'scale', 'reduceMotion', 'idleVariation', 'replyBubbles', 'mode', 'heavy'];
        const clean = {};
        for (const key of allowed) if (input[key] !== undefined) clean[key] = input[key];
        if (clean.scale !== undefined && (!Number.isFinite(clean.scale) || clean.scale < 0.5 || clean.scale > 2)) return this.error('INVALID_ARGUMENT', '缩放必须在0.5到2之间');
        if (clean.reduceMotion !== undefined && !['system', 'on', 'off'].includes(clean.reduceMotion)) return this.error('INVALID_ARGUMENT', '动态效果设置无效');
        if (clean.mode !== undefined && !['light', 'heavy'].includes(clean.mode)) return this.error('INVALID_ARGUMENT', '桌宠引擎只能是 light 或 heavy');
        if (clean.heavy !== undefined) {
            if (!clean.heavy || typeof clean.heavy !== 'object') return this.error('INVALID_ARGUMENT', 'heavy 参数无效');
            const heavy = {};
            if (clean.heavy.role !== undefined) heavy.role = String(clean.heavy.role || '').slice(0, 120);
            if (clean.heavy.behavior !== undefined) {
                if (!['auto', 'calm', 'mischievous', 'professional'].includes(clean.heavy.behavior)) return this.error('INVALID_ARGUMENT', '行为模式只能是 auto/calm/mischievous/professional');
                heavy.behavior = clean.heavy.behavior;
            }
            if (clean.heavy.autoRestart !== undefined) heavy.autoRestart = Boolean(clean.heavy.autoRestart);
            if (clean.heavy.bridgeEnabled !== undefined) heavy.bridgeEnabled = Boolean(clean.heavy.bridgeEnabled);
            clean.heavy = heavy;
        }
        // heavy 档不依赖轻量级引擎/皮肤，跳过该档的组件校验。
        const targetMode = clean.mode !== undefined ? clean.mode : this.store.preferences().mode;
        if (clean.desiredEnabled === true && targetMode === 'light' && !this.readyToRun()) return this.error('MISSING_COMPONENT', '请先安装兼容的引擎和皮肤');
        // 切档前先记录"桌宠当前是否正在显示"。必须在 savePreferences 之前取，
        // 因为保存后 mode 已经变成新值，isPetRunning() 会按新档位判断（切到 heavy 时
        // Shimeji 还没启动，永远是 false），拿不到真实的原状态。
        const wasRunningBeforeSwitch = clean.mode !== undefined ? this.isPetRunning() : false;
        const next = this.store.savePreferences(clean);
        if (clean.mode !== undefined) {
            const switched = await this.applyModeSwitch(next, wasRunningBeforeSwitch);
            if (switched && switched.ok === false) return switched;
            this.emitState();
            return this.state();
        }
        // 标记本轮是否已经在「desiredEnabled=true」分支里处理过可见性，
        // 避免后面 visible=true 再触发一次启动/开窗。
        let visibilityHandled = false;
        if (clean.desiredEnabled === true) {
            visibilityHandled = true;
            // 按档位分发：重量级要拉起 Shimeji 进程，不能只开轻量级窗口。
            // 之前无条件调 show()，导致 heavy 档点「显示桌宠」毫无反应，
            // 只有切换档位时才会走 applyModeSwitch 把进程拉起来。
            const targetMode = clean.mode !== undefined ? clean.mode : this.store.preferences().mode;
            if (targetMode === 'heavy') {
                // 已经在跑就直接复用，不要重复拉起（ShimejiManager.start 会返回 ALREADY_RUNNING）
                const running = this.shimeji && this.shimeji.status().state === 'running';
                if (!running) {
                    const started = await this.startHeavy(this.store.preferences());
                    // ALREADY_RUNNING 属于并发/重复点击，不是真失败
                    if (started && started.ok === false && started.error?.code !== 'ALREADY_RUNNING') {
                        this.store.savePreferences({ desiredEnabled: false });
                        return started;
                    }
                }
                this.store.savePreferences({ visible: true });
            } else {
                const shown = await this.show();
                if (!shown || shown.ok === false) {
                    this.store.savePreferences({ desiredEnabled: false });
                    return shown || this.error('PET_START_FAILED', '桌宠启动失败，请检查组件状态');
                }
            }
        }
        if (clean.desiredEnabled === false) await this.disable();
        if (clean.visible === false) this.hide();
        // 同样按档位分发：重量级没有轻量级窗口，show() 对它无效。
        // （前面 desiredEnabled=true 的分支已经拉起过进程，这里只处理
        //   「仅切换 visible」的场景。）
        if (clean.visible === true && next.desiredEnabled && !visibilityHandled) {
            if ((next.mode || 'light') === 'heavy') {
                if (!this.isPetRunning()) await this.startHeavy(next);
            } else {
                await this.show();
            }
        }
        if (clean.alwaysOnTop !== undefined) {
            for (const window of [this.petWindow, this.chatWindow, this.bubbleWindow, this.approvalWindow]) if (window && !window.isDestroyed()) window.setAlwaysOnTop(Boolean(clean.alwaysOnTop));
        }
        if (clean.replyBubbles === false) this.closeBubble();
        if (clean.heavy !== undefined) this.applyHeavyPreferences();
        this.emitState();
        return this.state();
    }

    /** 切换档位：轻量级 ↔ 重量级串行执行。
     *
     * 关键约束：切档本身绝不启动/显示桌宠。桌宠只在用户点击「显示桌宠」时出现，
     * 切档只改变「下次显示时用哪个引擎」，并保证已显示的那一档被正确停掉。
     * 之前这里只要 desiredEnabled 为真就 startHeavy()/show()，导致用户只点了
     * 「重量级」分段、桌宠就自己跑起来。
     */
    async applyModeSwitch(preferences, wasRunning = false) {
        if (this.heavySwitching) return this.error('SWITCH_IN_PROGRESS', '正在切换桌宠引擎，请稍候');
        this.heavySwitching = true;
        try {
            if (preferences.mode === 'heavy') {
                // 轻量级窗口必须先销毁，否则两档会同时显示
                await this.detachLightPet();
                // 组件不全时给出可照做的提示，但不启动进程
                if (!this.heavyEngineInstalled()) {
                    this.store.savePreferences({ mode: 'light', visible: false, desiredEnabled: false });
                    return this.error('ENGINE_MISSING', '重量级桌宠引擎未安装，请在设置 → 桌宠 → 重量级资源中导入引擎');
                }
                if (!this.heavySkins().length) {
                    this.store.savePreferences({ mode: 'light', visible: false, desiredEnabled: false });
                    return this.error('SKIN_MISSING', '重量级桌宠没有可用皮肤，请在设置 → 桌宠 → 重量级资源中导入皮肤');
                }
                // 切档前就在显示 → 按新档位重建，保持显示状态连续
                if (wasRunning) {
                    const started = await this.startHeavy(preferences);
                    if (started && started.ok === false) {
                        this.store.savePreferences({ mode: 'light', visible: false, desiredEnabled: false });
                        return started;
                    }
                } else {
                    // 切档前没显示 → 什么都不启动，只落一个「已关闭」状态
                    this.store.savePreferences({ visible: false, desiredEnabled: false });
                }
                this.emitState();
                return { ok: true };
            }

            // 切回轻量级
            await this.stopHeavy();
            if (wasRunning && this.readyToRun()) {
                await this.show();
            } else {
                this.store.savePreferences({ visible: false, desiredEnabled: false });
            }
            this.emitState();
            return { ok: true };
        } finally {
            this.heavySwitching = false;
        }
    }

    /** 销毁轻量级引擎窗口（不动偏好，切回时可直接恢复）。 */
    async detachLightPet() {
        this.closeBubble();
        this.closeApproval();
        this.approvals = []; this.seenApprovals.clear();
        for (const window of [this.chatWindow, this.petWindow]) if (window && !window.isDestroyed()) window.destroy();
        this.chatWindow = null; this.petWindow = null;
        this.generation += 1;
    }

    async attachLightPet() {
        const preferences = this.store.preferences();
        if (!preferences.desiredEnabled || preferences.visible === false) return;
        if (!this.readyToRun()) return;
        await this.show();
    }

    async startHeavy(preferences) {
        const heavy = preferences.heavy || {};
        // 前置校验：引擎与皮肤缺一不可。
        // Shimeji 在受管模式下若找不到任何形象会卡在选择框上，表现为 15 秒后
        // START_TIMEOUT，并留下一个永远起不来的子进程。这里提前拦住，给出可照做的提示。
        if (!this.heavyEngineInstalled()) {
            return this.error('ENGINE_MISSING', '重量级桌宠引擎未安装，请在设置 → 桌宠 → 重量级资源中导入引擎');
        }
        const skins = this.heavySkins();
        if (!skins.length) {
            return this.error('SKIN_MISSING', '重量级桌宠没有可用皮肤，请在设置 → 桌宠 → 重量级资源中导入皮肤');
        }
        // 启动前把 ActiveShimeji 对齐到实际存在的皮肤，避免内置配置指向未安装的角色
        // 导致 Shimeji 启动后没有形象。
        this.syncActiveShimeji(heavy.role || '');
        const result = await this.shimeji.start({
            role: heavy.role || '',
            logFile: path.join(this.store.petDir, 'logs', 'shimeji.log'),
        });
        if (result && result.ok === false) return result;
        if (heavy.role) await this.shimeji.sendControl('setRole', { role: heavy.role });
        this.bridge.setEnabled(heavy.bridgeEnabled !== false);
        // 重量级没有轻量级窗口，但需要轮询来消费 Shimeji 上报的交互事件
        // （点击唤出对话）。轻量级的 startPolling 只在 show() 里调用，切到
        // heavy 后那条路径不再执行，所以这里显式启动。
        if (!this.pollTimer) this.startPolling();
        this.pushShimejiState();
        this.emitState();
        return { ok: true };
    }

    /**
     * 把 conf/settings.properties 的 ActiveShimeji 同步为「首个可用皮肤」。
     *
     * Shimeji 用 / 分隔多个角色名（不是路径），启动时按此创建形象。
     * 内置的默认值可能指向未安装的角色，必须收敛到当前实际存在的皮肤。
     */
    syncActiveShimeji(role) {
        const settingsFile = path.join(this.store.shimejiDir(), 'conf', 'settings.properties');
        if (!fs.existsSync(settingsFile)) return false;
        const imgDir = this.store.shimejiImgDir();
        const available = [];
        try {
            for (const item of fs.readdirSync(imgDir)) {
                const full = path.join(imgDir, item);
                if (!fs.statSync(full).isDirectory()) continue;
                if (fs.existsSync(path.join(full, 'shime1.png'))) available.push(item);
            }
        } catch (_) { /* 无皮肤目录 */ }
        if (!available.length) return false;
        const preferred = role && available.includes(role) ? role : available[0];
        let text = '';
        try { text = fs.readFileSync(settingsFile, 'utf8'); } catch (_) { return false; }
        const next = /^ActiveShimeji=.*$/m.test(text)
            ? text.replace(/^ActiveShimeji=.*$/m, `ActiveShimeji=${preferred}`)
            : `${text.replace(/\s*$/, '')}\nActiveShimeji=${preferred}\n`;
        if (next === text) return true;
        try {
            fs.writeFileSync(settingsFile, next, 'utf8');
            return true;
        } catch (_) { return false; }
    }

    async stopHeavy() {
        this.bridge.reset();
        this.bridge.setEnabled(false);
        if (this.shimeji) await this.shimeji.stop();
    }

    /** 重量级参数变化时热应用：角色、行为模式、桥开关。 */
    applyHeavyPreferences() {
        const preferences = this.store.preferences();
        if (preferences.mode !== 'heavy') return;
        const heavy = preferences.heavy || {};
        if (this.shimeji.state !== 'running') return;
        if (heavy.role) this.shimeji.sendControl('setRole', { role: heavy.role }).catch(() => {});
        this.bridge.setEnabled(heavy.bridgeEnabled !== false);
        if (heavy.bridgeEnabled !== false) this.pushShimejiState();
    }

    /** 手动重启重量级桌宠（设置页与崩溃提示共用）。 */
    async restartHeavy() {
        const preferences = this.store.preferences();
        if (preferences.mode !== 'heavy') return this.error('NOT_HEAVY_MODE', '当前不是重量级桌宠');
        await this.stopHeavy();
        const result = await this.startHeavy(preferences);
        this.emitState();
        return result;
    }

    /** 重量级桌宠状态（供设置页展示）。 */
    heavyState() {
        const preferences = this.store.preferences();
        const status = this.shimeji ? this.shimeji.status() : { state: 'stopped' };
        const installed = this.store.installed();
        const engine = installed.heavyEngine || null;
        const skins = this.heavySkins();
        return {
            mode: preferences.mode || 'light',
            heavy: preferences.heavy || {},
            shimeji: status,
            bridgeEnabled: Boolean(this.bridge && this.bridge.enabled),
            engineInstalled: this.heavyEngineInstalled(),
            engine: engine ? { ...engine, jarPresent: Boolean(this.resolveShimejiJar()) } : null,
            skins,
            resourceInstalled: this.heavyEngineInstalled() && skins.length > 0,
            javaAvailable: Boolean(this.resolveJavaPath && this.resolveJavaPath()),
        };
    }

    error(code, message, retryable = false) { return { ok: false, error: { code, message, retryable } }; }

    // 可被测试覆盖（this.sevenZipOverride 注入解析结果或抛错场景）
    resolveSevenZip(diagnostics) {
        if (this.sevenZipOverride !== undefined) {
            if (this.sevenZipOverride instanceof Error) throw this.sevenZipOverride;
            return this.sevenZipOverride;
        }
        return resolveSevenZip({ platform: this.platform, diagnostics });
    }

    async pickAndImport(kind, mode = 'any') {
        const owner = this.mainWindowRef();
        const normalizedMode = ['file', 'directory'].includes(mode) ? mode : 'any';
        const properties = normalizedMode === 'file' ? ['openFile']
            : normalizedMode === 'directory' ? ['openDirectory'] : ['openFile', 'openDirectory'];
        const options = { properties };
        if (normalizedMode !== 'directory') options.filters = [{ name: '桌宠 ZIP 包', extensions: ['zip'] }];
        const result = await this.dialog.showOpenDialog(owner && !owner.isDestroyed() ? owner : undefined, options);
        if (result.canceled || !result.filePaths[0]) return { ok: true, canceled: true };
        return this.importPackage(result.filePaths[0], kind);
    }

    async importPackage(source, expectedKind) {
        if (!source || !fs.existsSync(source)) return this.error('PACKAGE_INVALID', '资源路径不存在');
        let root = source;
        const sourceSize = fs.statSync(source).isFile() ? fs.statSync(source).size : 0;
        const cleanupExtracted = () => { if (root !== source && root.startsWith(path.join(this.store.root, 'staging'))) fs.rmSync(root, { recursive: true, force: true }); };
        if (fs.statSync(source).isFile()) {
            if (!/\.zip$/i.test(source)) return this.error('PACKAGE_INVALID', '仅支持ZIP或已展开包目录');
            try { root = await this.extractZip(source); } catch (error) { return this.error(error.code || 'PACKAGE_INVALID', error.message || 'ZIP解压失败'); }
        }
        let kind;
        if (fs.existsSync(path.join(root, 'skin.json'))) kind = 'skin';
        else if (fs.existsSync(path.join(root, 'action-pack.json'))) kind = 'action-pack';
        else if (fs.existsSync(path.join(root, 'engine.json'))) kind = 'engine';
        else { cleanupExtracted(); return this.error('PACKAGE_INVALID', '未找到skin.json、action-pack.json或engine.json'); }
        if (expectedKind && expectedKind !== kind) { cleanupExtracted(); return this.error('PACKAGE_INVALID', `所选组件类型为 ${kind}，请导入 ${expectedKind}`); }
        if (sourceSize && sourceSize > (kind === 'engine' ? 16 : 32) * 1024 * 1024) { cleanupExtracted(); return this.error('PACKAGE_INVALID', '压缩包超过大小限制'); }
        if (root !== source) {
            let unpacked = 0;
            const measure = (dir) => fs.readdirSync(dir).forEach((item) => { const full = path.join(dir, item); const stat = fs.lstatSync(full); if (stat.isDirectory()) measure(full); else unpacked += stat.size; });
            measure(root);
            if (unpacked > (kind === 'engine' ? 32 : 64) * 1024 * 1024) { cleanupExtracted(); return this.error('PACKAGE_INVALID', '展开大小超过限制'); }
        }
        try {
            const checked = kind === 'engine' ? this.validateEngine(root) : validatePackageDirectory(root, kind);
            const manifest = checked.manifest;
            const target = this.store.packagePath(kind, manifest.id, manifest.version);
            if (fs.existsSync(target)) return this.error('ALREADY_INSTALLED', '该组件版本已安装，请在列表中选择或启用');
            fs.mkdirSync(path.dirname(target), { recursive: true });
            const staging = path.join(this.store.root, 'staging', crypto.randomUUID());
            fs.cpSync(root, staging, { recursive: true, errorOnExist: true, dereference: false });
            fs.renameSync(staging, target);
            const installed = this.store.installed();
            const record = { kind, id: manifest.id, version: manifest.version, displayName: manifest.displayName,
                author: manifest.author, license: manifest.license, root: target, source: 'local-unverified', installedAt: now(),
                manifest, compatible: true, enabled: true, size: this.packageSize(target) };
            const bucket = kind === 'engine' ? 'engines' : kind === 'skin' ? 'skins' : 'actionPacks';
            installed[bucket][`${manifest.id}@${manifest.version}`] = record;
            installed.active = installed.active || {};
            if (kind === 'action-pack') record.enabled = false;
            this.store.saveInstalled(installed);
            this.emitState();
            return { ok: true, record: this.publicRecord(record) };
        } catch (error) {
            return this.error(error.code || 'PACKAGE_INVALID', error.message || '资源校验失败');
        } finally {
            cleanupExtracted();
        }
    }

    async extractZip(source) {
        const diagnostics = {};
        const seven = this.resolveSevenZip(diagnostics);
        if (!seven) {
            // 区分"没带组件"和"带了但不可执行"：后者是权限问题，提示要能直接照做。
            if (diagnostics.notExecutable) {
                console.warn('[pet] 7za 缺少执行权限，无法解压 ZIP：', diagnostics.notExecutable);
                throw issue('zip', `压缩包导入失败：${SEVENZIP_NOT_EXECUTABLE_HINT}`);
            }
            throw issue('zip', `压缩包导入失败：${SEVENZIP_FALLBACK_HINT}`);
        }
        const listing = await execFileAsync(seven, ['l', '-slt', source], { maxBuffer: 4 * 1024 * 1024 })
            .catch((error) => { throw issue('zip', describeSpawnFailure(error)); });
        const entries = [];
        let current = null;
        for (const line of String(listing.stdout || '').split(/\r?\n/)) {
            if (line === '----------') { if (current?.Path) entries.push(current); current = {}; continue; }
            const match = /^([^=]+) = (.*)$/.exec(line);
            if (match && current) current[match[1].trim()] = match[2];
        }
        if (current?.Path) entries.push(current);
        if (entries.length > 256) throw issue('zip', '条目数超过256');
        const seen = new Set();
        for (const entry of entries) {
            const name = String(entry.Path || '');
            if (!name || name === source || name.endsWith('/')) continue;
            if (path.isAbsolute(name) || name.includes('\\') || name.includes('\0') || name.split('/').includes('..')) throw issue(`zip.${name}`, '路径越界');
            const normalized = name.normalize('NFC').toLowerCase();
            if (seen.has(normalized)) throw issue(`zip.${name}`, '重复或大小写折叠条目');
            seen.add(normalized);
            if (Number(entry.Size || 0) > 32 * 1024 * 1024) throw issue(`zip.${name}`, '单条目超过32MiB');
            if (/L|S/.test(String(entry.Attributes || ''))) throw issue(`zip.${name}`, '不允许符号链接');
        }
        const staging = path.join(this.store.root, 'staging', crypto.randomUUID());
        fs.mkdirSync(staging, { recursive: true });
        try {
            await execFileAsync(seven, ['x', source, `-o${staging}`, '-y'], { maxBuffer: 2 * 1024 * 1024 })
                .catch((error) => { throw issue('zip', describeSpawnFailure(error)); });
            const manifests = [];
            const walk = (dir, depth = 0) => {
                if (depth > 8) throw issue('zip', '目录深度超过8');
                for (const item of fs.readdirSync(dir)) {
                    const full = path.join(dir, item);
                    const stat = fs.lstatSync(full);
                    if (stat.isSymbolicLink()) throw issue(item, '不允许符号链接');
                    if (stat.isDirectory()) walk(full, depth + 1);
                    else if (/^(skin|action-pack|engine)\.json$/.test(item)) manifests.push(path.dirname(full));
                }
            };
            walk(staging);
            const unique = [...new Set(manifests)];
            if (unique.length !== 1) throw issue('zip', '必须包含且只能包含一个组件清单');
            return unique[0];
        } catch (error) {
            fs.rmSync(staging, { recursive: true, force: true });
            throw error;
        }
    }

    validateEngine(root) {
        const file = path.join(root, 'engine.json');
        let manifest;
        try { manifest = JSON.parse(fs.readFileSync(file, 'utf8')); } catch (error) { throw issue('engine.json', `读取失败：${error.message}`); }
        if (!manifest || manifest.schemaVersion !== 1 || manifest.kind !== 'engine') throw issue('engine.json', '仅支持schemaVersion=1且kind=engine');
        if (!/^[a-z0-9][a-z0-9-]{0,63}$/.test(manifest.id) || !semver.valid(manifest.version)) throw issue('engine.json', 'id/version无效');
        if (!semver.valid(manifest.bridgeVersion || '')) throw issue('engine.bridgeVersion', 'bridgeVersion必须是合法SemVer');
        if (typeof manifest.entry !== 'string' || !/^[-a-zA-Z0-9_./]+\.js$/.test(manifest.entry) || manifest.entry.includes('..')) throw issue('engine.entry', '入口必须是包内JS');
        if (!fs.statSync(path.join(root, manifest.entry)).isFile()) throw issue('engine.entry', '入口文件不存在');
        const walk = (dir) => {
            for (const item of fs.readdirSync(dir)) {
                const full = path.join(dir, item); const relative = path.relative(root, full).split(path.sep).join('/'); const stat = fs.lstatSync(full);
                if (stat.isSymbolicLink()) throw issue(relative, '不允许符号链接');
                if (stat.isDirectory()) walk(full);
                else if (relative !== 'engine.json' && relative !== manifest.entry && !/\.css$/i.test(relative)) throw issue(relative, '引擎包只允许JS/CSS和清单');
            }
        };
        walk(root);
        return { manifest, root };
    }

    /** 解压 Shimeji 资源 ZIP（不做"必须含组件清单"的校验，只做安全校验）。 */
    async extractZipRaw(source) {
        const seven = this.resolveSevenZip({});
        if (!seven) throw issue('zip', SEVENZIP_FALLBACK_HINT);
        const staging = path.join(this.store.root, 'staging', crypto.randomUUID());
        fs.mkdirSync(staging, { recursive: true });
        try {
            const listing = await execFileAsync(seven, ['l', '-slt', source], { maxBuffer: 8 * 1024 * 1024 })
                .catch((error) => { throw issue('zip', describeSpawnFailure(error)); });
            const entries = [];
            let current = null;
            for (const line of String(listing.stdout || '').split(/\r?\n/)) {
                if (line === '----------') { if (current?.Path) entries.push(current); current = {}; continue; }
                const match = /^([^=]+) = (.*)$/.exec(line);
                if (match && current) current[match[1].trim()] = match[2];
            }
            if (current?.Path) entries.push(current);
            if (entries.length > 8000) throw issue('zip', '条目数超过 8000');
            let total = 0;
            for (const entry of entries) {
                const name = String(entry.Path || '');
                if (!name || name === source || name.endsWith('/')) continue;
                if (path.isAbsolute(name) || name.includes('\\') || name.includes('\0') || name.split('/').includes('..')) throw issue(`zip.${name}`, '路径越界');
                if (/L|S/.test(String(entry.Attributes || ''))) throw issue(`zip.${name}`, '不允许符号链接');
                const size = Number(entry.Size || 0);
                if (size > 64 * 1024 * 1024) throw issue(`zip.${name}`, '单条目超过 64MiB');
                total += size;
            }
            if (total > 400 * 1024 * 1024) throw issue('zip', '展开大小超过 400MB 限制');
            await execFileAsync(seven, ['x', source, `-o${staging}`, '-y'], { maxBuffer: 4 * 1024 * 1024 })
                .catch((error) => { throw issue('zip', describeSpawnFailure(error)); });
            // 解压后再次确认无符号链接（防止解压器创建）
            const walk = (dir) => {
                for (const item of fs.readdirSync(dir)) {
                    const full = path.join(dir, item);
                    const stat = fs.lstatSync(full);
                    if (stat.isSymbolicLink()) throw issue(item, '不允许符号链接');
                    if (stat.isDirectory()) walk(full);
                }
            };
            walk(staging);
            return staging;
        } catch (error) {
            fs.rmSync(staging, { recursive: true, force: true });
            throw error;
        }
    }

    async disable() {
        this.store.savePreferences({ desiredEnabled: false, visible: false });
        this.stopPolling();
        await this.cancelRequest(false);
        this.closeBubble();
        this.closeApproval(); this.approvals = []; this.seenApprovals.clear();
        for (const window of [this.chatWindow, this.petWindow]) if (window && !window.isDestroyed()) window.destroy();
        this.chatWindow = null; this.petWindow = null; this.generation += 1;
        await this.stopHeavy();
        this.emitState();
        return this.state();
    }

    async shutdown() {
        this.stopPolling();
        await this.cancelRequest(false);
        this.closeBubble();
        this.closeApproval(); this.approvals = []; this.seenApprovals.clear();
        for (const window of [this.chatWindow, this.petWindow]) if (window && !window.isDestroyed()) window.destroy();
        this.chatWindow = null; this.petWindow = null;
        this.generation += 1;
        // 必须先停 Shimeji，否则 Java 进程会成为孤儿
        try { await this.stopHeavy(); } catch (_) { /* 退出路径尽力而为 */ }
        this.bridge.dispose();
        this.shimeji.dispose();
    }

    async hide() {
        this.closeBubble();
        this.closeApproval();
        this.approvals = [];
        this.seenApprovals.clear();
        for (const window of [this.chatWindow, this.petWindow]) if (window && !window.isDestroyed()) window.destroy();
        this.chatWindow = null; this.petWindow = null;
        // 重量级档的「隐藏」必须停进程：Shimeji 是独立 Java 进程，
        // 销毁窗口对它无效（它本来就没有轻量级窗口）。
        if (this.store.preferences().mode === 'heavy') await this.stopHeavy();
        // desiredEnabled 一并置 false：否则下次启动应用 init() 会重新拉起桌宠，
        // 与「当且仅当用户点显示桌宠才出现」不符。
        this.store.savePreferences({ visible: false, desiredEnabled: false });
        this.emitState();
        return { ok: true };
    }

    /** 桌宠当前是否在运行（供托盘菜单判断文案）。 */
    isPetRunning() {
        const preferences = this.store.preferences();
        if (preferences.mode === 'heavy') {
            return Boolean(this.shimeji && this.shimeji.status().state === 'running');
        }
        return Boolean(this.petWindow && !this.petWindow.isDestroyed() && this.petWindow.isVisible());
    }

    prepareOverlayWindow(window) {
        if (this.platform !== 'darwin') return;
        try {
            window.setVisibleOnAllWorkspaces(true, { visibleOnFullScreen: true, skipTransformProcessType: true });
        } catch (_) { /* 窗口关闭或平台不支持时继续显示 */ }
    }

    show() {
        const preferences = this.store.preferences();
        // 重量级档不使用轻量级引擎窗口；由 Shimeji 独立进程承载。
        if (preferences.mode === 'heavy') return { ok: true, delegated: 'shimeji' };
        if (!preferences.desiredEnabled || !this.readyToRun()) return this.error('MISSING_COMPONENT', '桌宠组件未准备好');
        if (preferences.visible === false) this.store.savePreferences({ visible: true });
        if (this.petWindow && !this.petWindow.isDestroyed()) { this.petWindow.showInactive(); return { ok: true, existing: true }; }
        const active = this.activeRecords();
        const placement = this.restorePlacement(preferences.placement);
        const window = new this.BrowserWindow({
            width: PET_WINDOW_WIDTH, height: PET_WINDOW_HEIGHT, x: placement.x, y: placement.y, frame: false, transparent: true,
            resizable: false, movable: true, minimizable: false, maximizable: false, fullscreenable: false, closable: false,
            skipTaskbar: true, show: false, alwaysOnTop: preferences.alwaysOnTop !== false,
            hasShadow: false, backgroundColor: '#00000000', webPreferences: {
                preload: PET_PRELOAD, contextIsolation: true, nodeIntegration: false, sandbox: true,
                webSecurity: true, backgroundThrottling: true,
            },
        });
        this.prepareOverlayWindow(window);
        this.petWindow = window;
        const generation = ++this.generation;
        window.on('closed', () => { if (this.petWindow === window) { this.petWindow = null; this.closeBubble(); } this.emitState(); });
        window.on('move', () => { this.savePlacement(window); this.positionBubble(); });
        window.on('blur', () => { if (this.drag) { this.drag = null; this.emitState(); } });
        window.webContents.setWindowOpenHandler(() => ({ action: 'deny' }));
        window.loadFile(PET_SHELL, { query: { role: 'pet', generation: String(generation), skin: active.skin.id, engine: active.engine.id } }).catch(() => this.onRendererCrash(window));
        window.webContents.once('did-finish-load', async () => {
            if (window.isDestroyed()) return;
            try {
                const handshake = await Promise.race([
                    window.webContents.executeJavaScript('window.petEngine && window.petEngine.handshake ? window.petEngine.handshake() : null', true),
                    new Promise((resolve) => setTimeout(() => resolve(null), 5000)),
                ]);
                if (!handshake || handshake.engineId !== active.engine.manifest.id || handshake.engineVersion !== active.engine.manifest.version
                    || handshake.bridgeVersion !== active.engine.manifest.bridgeVersion) this.onRendererCrash(window);
            } catch (_) { this.onRendererCrash(window); }
        });
        window.once('ready-to-show', () => { if (!window.isDestroyed()) { window.showInactive(); this.emitState(); } });
        this.startPolling();
        return { ok: true };
    }

    openChat() {
        this.refreshHistory().then(() => this.emitState()).catch(() => this.emitState());
        if (this.chatWindow && !this.chatWindow.isDestroyed()) { this.chatWindow.show(); this.chatWindow.focus(); return { ok: true, existing: true }; }
        const p = this.store.preferences();
        const window = new this.BrowserWindow({ width: 380, height: 460, minWidth: 320, minHeight: 360, frame: true,
            title: 'GLaDOS 桌宠', show: false, alwaysOnTop: p.alwaysOnTop !== false, webPreferences: {
                preload: PET_PRELOAD, contextIsolation: true, nodeIntegration: false, sandbox: true, webSecurity: true,
            } });
        this.chatWindow = window;
        window.on('move', () => this.positionBubble());
        window.on('resize', () => this.positionBubble());
        const generation = this.generation;
        window.on('closed', () => { if (this.chatWindow === window) this.chatWindow = null; this.emitState(); });
        window.webContents.setWindowOpenHandler(() => ({ action: 'deny' }));
        let revealed = false;
        const reveal = () => {
            if (revealed || window.isDestroyed()) return;
            revealed = true;
            window.show();
            window.focus();
            this.positionBubble();
        };
        window.once('ready-to-show', reveal);
        window.loadFile(PET_SHELL, { query: { role: 'chat', generation: String(generation) } }).then(reveal).catch(() => this.onRendererCrash(window));
        return { ok: true };
    }

    closeApproval() {
        const window = this.approvalWindow;
        this.approvalWindow = null;
        if (window && !window.isDestroyed()) window.destroy();
    }

    approvalState() { return { approvals: clone(this.approvals), busy: this.approvalBusy }; }

    emitApprovals() {
        const window = this.approvalWindow;
        if (window && !window.isDestroyed()) window.webContents.send('pet:approval-state', this.approvalState());
    }

    openApproval() {
        if (!this.approvals.length || !this.petWindow || this.petWindow.isDestroyed()) return this.error('NO_APPROVAL', '当前没有待处理的审批');
        if (this.approvalWindow && !this.approvalWindow.isDestroyed()) {
            this.approvalWindow.show(); this.approvalWindow.focus(); return { ok: true };
        }
        const pet = this.petWindow.getBounds();
        const area = this.screen.getDisplayNearestPoint({ x: pet.x, y: pet.y }).workArea;
        const width = Math.min(460, area.width), height = Math.min(620, area.height);
        const preferredX = pet.x - width - 12 >= area.x ? pet.x - width - 12 : pet.x + pet.width + 12;
        const x = Math.round(Math.max(area.x, Math.min(preferredX, area.x + area.width - width)));
        const y = Math.round(Math.max(area.y, Math.min(pet.y + pet.height - height, area.y + area.height - height)));
        const window = new this.BrowserWindow({ x, y, width, height, minWidth: Math.min(320, width), minHeight: Math.min(360, height),
            title: '桌宠审批授权', show: false, fullscreenable: false, alwaysOnTop: this.store.preferences().alwaysOnTop !== false,
            webPreferences: { preload: APPROVAL_PRELOAD, contextIsolation: true, nodeIntegration: false, sandbox: true, webSecurity: true } });
        this.prepareOverlayWindow(window);
        this.approvalWindow = window;
        this.closeBubble();
        window.on('closed', () => { if (this.approvalWindow === window) this.approvalWindow = null; });
        window.webContents.setWindowOpenHandler(() => ({ action: 'deny' }));
        window.once('ready-to-show', () => { if (!window.isDestroyed() && this.approvalWindow === window) window.showInactive(); });
        window.loadFile(APPROVAL_SHELL).catch(() => { if (!window.isDestroyed()) window.destroy(); });
        return { ok: true };
    }

    updateApprovals(data, sessionId) {
        const list = Array.isArray(data) ? data : data?.approvals;
        if (!Array.isArray(list)) return;
        const next = list.filter((item) => item && item.id && (item.sessionKey === sessionId || item.originSessionKey === sessionId));
        const changed = JSON.stringify(next) !== JSON.stringify(this.approvals);
        const hasNew = next.some((item) => !this.seenApprovals.has(item.id));
        if (this.petWindow && !this.petWindow.isDestroyed()) next.forEach((item) => this.seenApprovals.add(item.id));
        this.approvals = next;
        if (!next.length) this.closeApproval();
        else if (hasNew && this.petWindow && !this.petWindow.isDestroyed()) this.openApproval();
        if (changed) this.emitApprovals();
    }

    async resolveApproval(args) {
        if (this.approvalBusy) return this.error('BUSY', '正在处理审批');
        const item = this.approvals.find((entry) => entry.id === args?.id);
        if (!item || typeof args.approved !== 'boolean' || !['ONCE', 'SESSION', 'TURN_DELEGATED'].includes(args.scope)
            || (!args.approved && args.scope !== 'ONCE') || (args.scope === 'SESSION' && item.sessionScopeAllowed === false)
            || (args.scope === 'TURN_DELEGATED' && item.turnScopeAllowed !== true) || args.policyVersion !== item.policyVersion) return this.error('INVALID_APPROVAL', '审批已变化，请重新确认');
        const username = this.currentUsername(), sessionId = this.binding().sessionId, epoch = this.snapshot.bindingEpoch;
        const validContext = () => this.auth.isLoggedIn && username && username === this.currentUsername() && sessionId === this.binding().sessionId && epoch === this.snapshot.bindingEpoch;
        this.approvalBusy = true; this.emitApprovals();
        try {
            const data = await this.apiJson('/api/security/approvals');
            if (!validContext()) throw new Error('账号或桌宠会话已切换');
            const list = Array.isArray(data) ? data : data?.approvals;
            if (!Array.isArray(list)) throw new Error('无法核对审批状态');
            const fresh = list.find((entry) => entry.id === item.id && (entry.sessionKey === sessionId || entry.originSessionKey === sessionId));
            if (!fresh || JSON.stringify(fresh) !== JSON.stringify(item)) {
                this.updateApprovals(data, sessionId);
                throw new Error('审批内容已变化，请重新确认');
            }
            await this.apiJson(`/api/security/approvals/${encodeURIComponent(item.id)}`, 'POST', { approved: args.approved, scope: args.scope, policyVersion: item.policyVersion });
            if (validContext()) {
                this.approvalRevision += 1;
                this.approvals = this.approvals.filter((entry) => entry.id !== item.id);
                if (!this.approvals.length) this.closeApproval(); else this.emitApprovals();
                this.refreshSnapshot().catch(() => {});
            }
            return { ok: true };
        } catch (error) {
            if (validContext()) this.refreshSnapshot().catch(() => {});
            return this.error('APPROVAL_FAILED', error.message || '审批处理失败');
        } finally { this.approvalBusy = false; this.emitApprovals(); }
    }

    async approvalDiff(id) {
        const item = this.approvals.find((entry) => entry.id === id && entry.fullDiffAvailable);
        if (!item) return this.error('INVALID_APPROVAL', '审批不存在或没有完整变更');
        const username = this.currentUsername(), epoch = this.snapshot.bindingEpoch, sessionId = this.binding().sessionId;
        const valid = () => this.auth.isLoggedIn && username === this.currentUsername() && epoch === this.snapshot.bindingEpoch && sessionId === this.binding().sessionId && this.approvals.some((entry) => JSON.stringify(entry) === JSON.stringify(item));
        try {
            const prefix = `/api/security/approvals/${encodeURIComponent(id)}/diff`;
            const meta = await this.apiJson(prefix);
            if (!valid()) throw new Error('审批状态已变化');
            const url = new URL(meta.downloadPath, 'http://localhost');
            if (url.origin !== 'http://localhost' || url.pathname !== prefix || !url.searchParams.get('token') || [...url.searchParams.keys()].some((key) => key !== 'token')) throw new Error('变更下载地址无效');
            const content = await this.apiJson(url.pathname + url.search, 'GET', undefined, true);
            if (!valid()) throw new Error('审批状态已变化');
            return { ok: true, content };
        } catch (error) { return this.error('DIFF_FAILED', error.message || '读取完整变更失败'); }
    }

    onRendererCrash(window) {
        if (window && !window.isDestroyed()) window.destroy();
        this.emitState();
    }

    /** 刷新 Shimeji 角色屏幕坐标缓存（气泡定位用）。 */
    async refreshShimejiMascots() {
        const result = await this.shimeji.getStatus();
        if (!result.ok || !result.status) return;
        const mascots = Array.isArray(result.status.mascots) ? result.status.mascots : [];
        const next = mascots.filter((m) => m && Number.isFinite(m.x) && Number.isFinite(m.y)
            && Number.isFinite(m.width) && Number.isFinite(m.height));
        const previous = this.shimejiMascots;
        this.shimejiMascots = next;
        // 角色移动后气泡要跟着走：重量级没有 petWindow 的 move 事件可依赖，
        // 只能靠这里轮询到坐标变化时主动重排。坐标没变就不动，避免无谓 setBounds。
        const moved = next.length && previous.length && (next[0].x !== previous[0].x || next[0].y !== previous[0].y);
        const appeared = next.length && !previous.length;
        if ((moved || appeared) && this.bubbleWindow && !this.bubbleWindow.isDestroyed() && this.bubbleText) {
            this.positionBubble();
        }
    }

    bubblePosition() {
        // 重量级档：角色是独立 Java 进程，没有 petWindow。
        // 用桥上报的角色坐标（mascots 缓存）代替，气泡定位到角色上方。
        const pet = (this.store.preferences().mode === 'heavy' && this.shimejiMascots.length)
            ? { x: this.shimejiMascots[0].x, y: this.shimejiMascots[0].y, width: this.shimejiMascots[0].width, height: this.shimejiMascots[0].height }
            : (this.petWindow && !this.petWindow.isDestroyed() ? this.petWindow.getBounds() : null);
        if (!pet) return null;
        const area = this.screen.getDisplayNearestPoint({ x: pet.x + Math.floor(pet.width / 2), y: pet.y + Math.floor(pet.height / 2) }).workArea;
        const width = Math.min(280, area.width);
        const height = Math.min(220, area.height);
        const clamp = (value, min, max) => Math.max(min, Math.min(value, max));
        const centerX = clamp(pet.x + (pet.width - width) / 2, area.x, area.x + area.width - width);
        const centerY = clamp(pet.y + (pet.height - height) / 2, area.y, area.y + area.height - height);
        const candidates = [
            { x: centerX, y: pet.y - height - 4 },
            { x: pet.x + pet.width + 4, y: clamp(pet.y, area.y, area.y + area.height - height) },
            { x: pet.x - width - 4, y: clamp(pet.y, area.y, area.y + area.height - height) },
            { x: pet.x + pet.width + 4, y: centerY },
            { x: pet.x - width - 4, y: centerY },
            { x: centerX, y: pet.y + pet.height + 4 },
        ];
        const chat = this.chatWindow && !this.chatWindow.isDestroyed() && this.chatWindow.isVisible() ? this.chatWindow.getBounds() : null;
        const overlaps = (a, b) => b && a.x < b.x + b.width && a.x + a.width > b.x && a.y < b.y + b.height && a.y + a.height > b.y;
        return candidates.map((p) => ({ x: Math.round(p.x), y: Math.round(p.y), width, height }))
            .find((p) => p.x >= area.x && p.y >= area.y && p.x + width <= area.x + area.width && p.y + height <= area.y + area.height && !overlaps(p, pet) && !overlaps(p, chat)) || null;
    }

    positionBubble() {
        if (!this.bubbleWindow || this.bubbleWindow.isDestroyed()) return;
        const bounds = this.bubblePosition();
        if (!bounds) { this.bubbleWindow.hide(); return; }
        this.bubbleWindow.setBounds(bounds);
        if (this.bubbleText) this.bubbleWindow.showInactive();
    }

    showReplyBubble(content) {
        // 轻量级：气泡挂在 petWindow 上，窗口不可见就不弹。
        // 重量级：角色是独立 Java 进程，气泡定位用桥上报的坐标缓存，
        // 只要进程在跑、有坐标就弹（shimejiMascots 非空）。
        const heavy = this.store.preferences().mode === 'heavy';
        const petVisible = heavy
            ? Boolean(this.shimeji && this.shimeji.state === 'running' && this.shimejiMascots.length)
            : Boolean(this.petWindow && !this.petWindow.isDestroyed() && this.petWindow.isVisible());
        if (!this.store.preferences().replyBubbles || (this.approvalWindow && !this.approvalWindow.isDestroyed()) || !petVisible) return;
        const text = String(content || '').trim();
        if (!text) return;
        const bounds = this.bubblePosition();
        if (!bounds) return;
        this.bubbleText = text;
        let window = this.bubbleWindow;
        if (!window || window.isDestroyed()) {
            window = new this.BrowserWindow({ ...bounds, frame: false, transparent: true, focusable: true, resizable: false,
                movable: false, fullscreenable: false, skipTaskbar: true, show: false, alwaysOnTop: this.store.preferences().alwaysOnTop !== false,
                hasShadow: false, backgroundColor: '#00000000', webPreferences: { preload: BUBBLE_PRELOAD, contextIsolation: true, nodeIntegration: false, sandbox: true, webSecurity: true } });
            this.prepareOverlayWindow(window);
            this.bubbleWindow = window;
            window.webContents.setWindowOpenHandler(() => ({ action: 'deny' }));
            window.webContents.on('will-navigate', (event) => event.preventDefault());
            window.on('closed', () => { if (this.bubbleWindow === window) this.bubbleWindow = null; });
            window.webContents.once('did-finish-load', () => {
                if (this.bubbleWindow === window && !window.isDestroyed() && this.bubbleText) { window.webContents.send('pet:bubble', this.bubbleText); this.positionBubble(); }
            });
            window.loadFile(BUBBLE_SHELL).catch(() => { if (!window.isDestroyed()) window.destroy(); });
        } else {
            window.webContents.send('pet:bubble', this.bubbleText);
            this.positionBubble();
        }
        this.scheduleBubbleClose();
    }

    scheduleBubbleClose() {
        if (this.bubbleTimer) clearTimeout(this.bubbleTimer);
        this.bubbleTimer = null;
        if (!this.bubbleHovered) this.bubbleTimer = setTimeout(() => this.closeBubble(), BUBBLE_TIMEOUT_MS);
    }

    setBubbleHovered(hovered) {
        this.bubbleHovered = Boolean(hovered);
        this.scheduleBubbleClose();
    }

    closeBubble() {
        if (this.bubbleTimer) clearTimeout(this.bubbleTimer);
        this.bubbleTimer = null;
        this.bubbleHovered = false;
        this.bubbleText = '';
        const window = this.bubbleWindow;
        this.bubbleWindow = null;
        if (window && !window.isDestroyed()) window.destroy();
    }

    restorePlacement(saved) {
        const displays = this.screen.getAllDisplays();
        const display = displays.find((d) => d.id === saved?.displayId) || this.screen.getPrimaryDisplay();
        const area = display.workArea;
        const x = Number.isFinite(saved?.x) ? saved.x : area.x + area.width - 200;
        const y = Number.isFinite(saved?.y) ? saved.y : area.y + area.height - 220;
        return this.clampPosition(x, y, display);
    }

    clampPosition(x, y, display = this.screen.getDisplayNearestPoint({ x, y })) {
        const area = display.workArea;
        return { x: Math.min(Math.max(x, area.x), Math.max(area.x, area.x + area.width - PET_WINDOW_WIDTH)), y: Math.min(Math.max(y, area.y), Math.max(area.y, area.y + area.height - PET_WINDOW_HEIGHT)) };
    }

    savePlacement(window) {
        if (!window || window.isDestroyed()) return;
        const bounds = window.getBounds();
        const display = this.screen.getDisplayNearestPoint({ x: bounds.x, y: bounds.y });
        this.store.savePreferences({ placement: { displayId: display.id, x: bounds.x, y: bounds.y, workArea: display.workArea } });
    }

    startDrag() {
        if (!this.petWindow || this.petWindow.isDestroyed()) return this.error('WINDOW_UNAVAILABLE', '桌宠窗口不可用');
        const cursor = this.screen.getCursorScreenPoint();
        const bounds = this.petWindow.getBounds();
        this.drag = { offsetX: cursor.x - bounds.x, offsetY: cursor.y - bounds.y };
        this.emitState();
        return { ok: true };
    }

    moveDrag() {
        if (!this.drag || !this.petWindow || this.petWindow.isDestroyed()) return { ok: false };
        const cursor = this.screen.getCursorScreenPoint();
        const position = this.clampPosition(cursor.x - this.drag.offsetX, cursor.y - this.drag.offsetY);
        this.petWindow.setPosition(position.x, position.y);
        return { ok: true, position };
    }

    endDrag() { this.drag = null; if (this.petWindow) this.savePlacement(this.petWindow); this.emitState(); return { ok: true }; }

    startPolling() {
        this.stopPolling();
        this.pollTimer = setInterval(() => {
            this.refreshSnapshot().catch(() => {});
            this.pumpShimejiEvents();
        }, 2000);
        this.refreshSnapshot().catch(() => {});
    }

    /**
     * 消费 Shimeji 上报的交互事件。
     *
     * 重量级桌宠是独立 Java 进程，用户的点击不经过 GLaDOS 渲染层。
     * Shimeji 在托管模式下把事件写成文件（<shimeji 根>/glados-events/<序号>-<type>），
     * 这里随轮询读取并分发，与轻量级点击行为保持一致（唤起桌宠对话）。
     *
     * 为什么是文件而不是 HTTP 回调：GLaDOS 主进程不监听端口，且桥的方向相反
     * （GLaDOS 是客户端）。文件 + 已有轮询不引入新端口与失败重试逻辑。
     */
    pumpShimejiEvents() {
        const dir = path.join(this.store.shimejiDir(), 'glados-events');
        let names = [];
        try {
            names = fs.readdirSync(dir).filter((name) => !name.endsWith('.tmp')).sort();
        } catch (_) {
            return; // 目录不存在 = 没有事件
        }
        if (!names.length) return;
        // 只取最近一批，避免长时间停机后一次性涌入
        const batch = names.slice(-20);
        for (const name of batch) {
            const full = path.join(dir, name);
            // 文件名形如 <时间戳><序号>-<type>
            const type = name.includes('-') ? name.slice(name.lastIndexOf('-') + 1) : '';
            let payload = null;
            try {
                const content = fs.readFileSync(full, 'utf8');
                // 内容为 type 或 type\npayload 两行
                const nl = content.indexOf('\n');
                if (nl >= 0) {
                    const raw = content.slice(nl + 1).trim();
                    if (raw) { try { payload = JSON.parse(raw); } catch (_) { /* 忽略坏 payload */ } }
                }
            } catch (_) { /* 已被清掉 */ }
            try { fs.rmSync(full, { force: true }); } catch (_) { /* 已被清掉 */ }
            if (type === 'click') this.onShimejiClick();
            else if (type === 'move' && payload) this.applyShimejiMove(payload);
        }
        // 清掉更早的残留，防止无限堆积
        for (const name of names.slice(0, Math.max(0, names.length - 20))) {
            try { fs.rmSync(path.join(dir, name), { force: true }); } catch (_) { /* ignore */ }
        }
    }

    /** 应用 Shimeji 角色移动事件：更新坐标缓存，气泡实时跟随。 */
    applyShimejiMove(payload) {
        if (!payload || !Number.isFinite(payload.x) || !Number.isFinite(payload.y)
            || !Number.isFinite(payload.width) || !Number.isFinite(payload.height)) return;
        this.shimejiMascots = [{ x: payload.x, y: payload.y, width: payload.width, height: payload.height }];
        // 气泡存在且有内容时实时重排；没有气泡时只更新缓存，等 showReplyBubble 用
        if (this.bubbleWindow && !this.bubbleWindow.isDestroyed() && this.bubbleText) {
            this.positionBubble();
        }
    }

    /** Shimeji 被点击：与轻量级一致，打开桌宠快捷对话。 */
    onShimejiClick() {
        // 300ms 内的重复点击只算一次（用户手抖或双击）
        const now = Date.now();
        if (this.lastShimejiClickAt && now - this.lastShimejiClickAt < 300) return;
        this.lastShimejiClickAt = now;
        try {
            // openChat() 是同步方法，返回普通对象而不是 Promise，
            // 之前在这里挂 .catch 会抛 TypeError（主进程未捕获异常弹窗）。
            this.openChat();
        } catch (error) {
            console.warn('[pet] 打开桌宠对话失败:', error.message);
        }
    }

    stopPolling() { if (this.pollTimer) clearInterval(this.pollTimer); this.pollTimer = null; }

    async refreshHistory() {
        const username = this.currentUsername();
        const sessionId = this.binding().sessionId;
        const epoch = this.snapshot.bindingEpoch;
        if (!username || !sessionId || this.request) return;
        try {
            const history = await this.apiJson(`/api/sessions/${encodeURIComponent(sessionId)}`);
            if (username !== this.currentUsername() || epoch !== this.snapshot.bindingEpoch || this.request) return;
            const messages = Array.isArray(history) ? history : (history?.messages || []);
            const previous = this.replyProjection;
            const projection = messages.filter((item) => item && ['user', 'assistant'].includes(item.role)
                && typeof item.content === 'string' && item.content.trim())
                .map((item) => ({
                    role: item.role, text: item.content,
                    messageId: item.messageId || '', createdAt: item.createdAt || '',
                }));
            const last = projection[projection.length - 1];
            const oldAssistant = [...previous].reverse().find((item) => item.role === 'assistant');
            if (this.hydratedSessionId === sessionId && last?.role === 'assistant' && last.messageId
                && !previous.some((item) => item.messageId === last.messageId) && oldAssistant?.text !== last.text) {
                this.showReplyBubble(last.text);
            }
            this.replyProjection = projection;
            this.hydratedSessionId = sessionId;
            this.historyError = '';
        } catch (_) {
            if (username === this.currentUsername() && epoch === this.snapshot.bindingEpoch) this.historyError = '历史消息加载失败，请重新打开对话重试';
        }
    }

    async refreshSnapshot() {
        if (this.refreshing || !this.store.preferences().desiredEnabled) return;
        const binding = this.binding();
        const username = this.currentUsername();
        const epoch = this.snapshot.bindingEpoch;
        const approvalRevision = this.approvalRevision;
        if (!binding.sessionId) {
            if (this.auth.isLoggedIn && this.currentUsername()) {
                try { await this.ensureBinding(); this.emitState(); } catch (_) { /* 后端就绪后重试 */ }
            }
            this.updateSnapshot({ sessionId: '', connection: this.auth.isLoggedIn ? 'ready' : 'locked', taskState: 'idle', presentation: 'idle', label: this.auth.isLoggedIn ? '点击角色开始对话' : '请先登录', canSend: this.auth.isLoggedIn, canCancel: false });
            return;
        }
        this.refreshing = true;
        try {
            // 重量级档：顺带刷新 Shimeji 角色坐标缓存，气泡定位用。
            // 不 await，失败不影响主流程——角色没动时坐标基本不变。
            if (this.store.preferences().mode === 'heavy' && this.shimeji?.state === 'running') {
                this.refreshShimejiMascots().catch(() => {});
            }
            const [status, turn, approvalData, questionData] = await Promise.all([
                this.apiJson(`/api/chat/status?sessionId=${encodeURIComponent(binding.sessionId)}`),
                this.apiJson(`/api/turns/current?sessionId=${encodeURIComponent(binding.sessionId)}`).catch(() => null),
                this.apiJson('/api/security/approvals').catch(() => null),
                this.apiJson('/api/agent/questions').catch(() => ({})),
            ]);
            if (username !== this.currentUsername() || epoch !== this.snapshot.bindingEpoch || binding.sessionId !== this.binding().sessionId) return;
            const running = Boolean(this.request || status?.running === true);
            if (!this.request && running && typeof status.streamingContent === 'string' && status.streamingContent.trim()) {
                const reply = `${status.turnId || ''}\n${status.streamingContent}`;
                if (reply !== this.lastExternalReply) { this.lastExternalReply = reply; this.showReplyBubble(status.streamingContent); }
            } else if (!running) this.lastExternalReply = '';
            if (!this.request) await this.refreshHistory();
            if (username !== this.currentUsername() || epoch !== this.snapshot.bindingEpoch || binding.sessionId !== this.binding().sessionId) return;
            const state = String(turn?.state || (running ? 'running' : 'idle')).toLowerCase();
            if (approvalData && approvalRevision === this.approvalRevision) this.updateApprovals(approvalData, binding.sessionId);
            const questions = Array.isArray(questionData) ? questionData : (questionData?.questions || questionData?.pending || []);
            const belongs = (item) => item && (item.sessionKey === binding.sessionId || item.originSessionKey === binding.sessionId);
            const attention = this.approvals.length ? 'approval' : status?.attentionKind || (questions.some(belongs) ? 'question' : null);
            const presentation = attention === 'approval' || attention === 'question' ? 'waiting' : running ? 'running' : state === 'failed' ? 'failed' : state === 'completed' ? 'review' : 'idle';
            const activity = running ? (this.request ? safeActivity(this.snapshot.activity) : safeActivity(status?.petActivity)) : null;
            this.updateSnapshot({ sessionId: binding.sessionId, turnId: status?.turnId || turn?.turnId || '', connection: 'ready', taskState: running ? 'running' : state, attentionKind: attention, activity, presentation, label: attention === 'approval' ? '等待你的审批' : attention === 'question' ? '等待你的回答' : running ? '正在处理' : state === 'failed' ? '任务失败' : state === 'completed' ? '已完成，待查看' : '空闲', canSend: !running && this.auth.isLoggedIn, canCancel: running });
        } catch (_) {
            if (username === this.currentUsername() && epoch === this.snapshot.bindingEpoch) this.updateSnapshot({ connection: 'disconnected', presentation: this.approvals.length ? 'waiting' : 'disconnected', label: this.approvals.length ? '等待你的审批' : '后端连接中断', canSend: false });
        } finally { this.refreshing = false; }
    }

    async ensureBinding() {
        const username = this.currentUsername();
        if (!username || !this.auth.isLoggedIn) throw Object.assign(new Error('请先登录'), { code: 'AUTH_REQUIRED' });
        const current = this.store.binding(username);
        if (current.sessionId) return current;
        if (this.bindingPromise?.username === username) return this.bindingPromise.promise;
        const promise = (async () => {
            const sessionId = `pet-${crypto.createHash('sha256').update(username).digest('hex').slice(0, 20)}`;
            await this.apiJson('/api/sessions', 'POST', { sessionKey: sessionId });
            if (username !== this.currentUsername() || !this.auth.isLoggedIn) throw new Error('账号已切换');
            const binding = this.store.saveBinding(username, { sessionId, displayName: '桌宠' });
            this.emitState();
            return binding;
        })();
        this.bindingPromise = { username, promise };
        try { return await promise; } finally { if (this.bindingPromise?.promise === promise) this.bindingPromise = null; }
    }

    async submit({ clientNonce, text }) {
        const nonce = nonceKey(clientNonce);
        const message = String(text || '');
        if (!nonce || codePointLength(message.trim()) === 0) return this.error('INVALID_ARGUMENT', '消息不能为空');
        if (codePointLength(message) > 4000) return this.error('INVALID_ARGUMENT', '消息不能超过4000个Unicode字符');
        const old = this.nonces.get(nonce);
        if (old) return { ok: true, requestId: old.requestId, duplicate: true };
        if (this.request) return this.error('SESSION_BUSY', '当前会话已有任务运行，请先等待完成或打开主窗口');
        let binding;
        try { binding = await this.ensureBinding(); } catch (error) { return this.error(error.code || 'AUTH_REQUIRED', error.message); }
        const requestId = `pet-${crypto.randomUUID()}`;
        const apiId = `pet-api-${crypto.randomUUID()}`;
        this.request = { requestId, apiId, nonce, sessionId: binding.sessionId, text: message, content: '', startedAt: Date.now() };
        this.nonces.set(nonce, { requestId, createdAt: Date.now() });
        this.updateSnapshot({ sessionId: binding.sessionId, connection: 'ready', taskState: 'running', attentionKind: null, activity: 'thinking', presentation: 'running', label: '正在处理', canSend: false, canCancel: true });
        this.stream(apiId, '/api/chat/stream', { message, sessionId: binding.sessionId }).then(() => {
            if (this.request?.requestId !== requestId) return;
            const done = this.request;
            this.request = null;
            this.replyProjection.push({ role: 'user', text: done.text }, { role: 'assistant', text: done.content });
            this.updateSnapshot({ taskState: 'completed', presentation: 'review', label: '已完成，待查看', canSend: this.auth.isLoggedIn, canCancel: false });
            this.refreshHistory().then(() => this.emitState());
        }).catch((error) => {
            if (this.request?.requestId !== requestId) return;
            this.request = null;
            this.replyProjection.push({ role: 'user', text: message }, { role: 'assistant', text: `请求失败：${error.message || '连接中断'}`, error: true });
            this.updateSnapshot({ taskState: 'failed', presentation: 'failed', label: error.message || '任务失败', canSend: this.auth.isLoggedIn, canCancel: false });
        });
        return { ok: true, requestId };
    }

    async cancel(requestId) {
        if (!this.request || this.request.requestId !== requestId) return this.error('TURN_CHANGED', '请求已结束或已被替换');
        const current = this.request;
        try { await this.apiJson('/api/chat/abort', 'POST', { sessionId: current.sessionId, turnId: this.snapshot.turnId }); } catch (_) { /* 仍然关闭本地流 */ }
        this.apiProxy.abort(current.apiId);
        this.request = null;
        this.updateSnapshot({ taskState: 'cancelled', attentionKind: null, activity: null, presentation: 'idle', label: '已停止', canSend: this.auth.isLoggedIn, canCancel: false });
        return { ok: true };
    }

    async cancelRequest(sendAbort = true) {
        if (!this.request) return;
        if (sendAbort) await this.cancel(this.request.requestId).catch(() => {});
        else this.apiProxy.abort(this.request.apiId);
        this.request = null;
    }

    async onAccountChanged(username) {
        this.generation += 1;
        this.closeBubble();
        this.closeApproval();
        this.approvals = [];
        this.seenApprovals.clear();
        this.lastExternalReply = '';
        this.snapshot.bindingEpoch += 1;
        await this.cancelRequest(false);
        this.replyProjection = [];
        this.hydratedSessionId = '';
        this.historyError = '';
        this.snapshot = { ...this.snapshot, sessionId: '', turnId: '', connection: username ? 'ready' : 'locked', taskState: 'idle', attentionKind: null, activity: null, presentation: username ? 'idle' : 'locked', label: username ? '点击角色开始对话' : '请先登录', canSend: Boolean(username), canCancel: false, revision: this.snapshot.revision + 1, updatedAt: now() };
        this.emitState();
    }

    async apiJson(requestPath, method = 'GET', body, raw = false) {
        const id = `pet-json-${crypto.randomUUID()}`;
        let buffer = Buffer.alloc(0);
        let resolveEnd;
        let rejectEnd;
        const done = new Promise((resolve, reject) => { resolveEnd = resolve; rejectEnd = reject; });
        const sender = { isDestroyed: () => false, send: (channel, payload) => {
            if (channel === 'api:chunk') buffer = Buffer.concat([buffer, Buffer.from(payload.chunk)]);
            if (channel === 'api:end') payload.error ? rejectEnd(new Error(payload.error)) : resolveEnd();
        } };
        const meta = await this.apiProxy.request(sender, { id, path: requestPath, method, headers: { 'Content-Type': 'application/json' }, body: body === undefined ? undefined : JSON.stringify(body) });
        if (!meta || !meta.ok) throw new Error(meta?.error || `HTTP ${meta?.status || 0}`);
        await done;
        return raw ? buffer.toString('utf8') : buffer.length ? JSON.parse(buffer.toString('utf8')) : {};
    }

    async stream(id, requestPath, body) {
        let buffer = '';
        let end;
        let fail;
        const finished = new Promise((resolve, reject) => { end = resolve; fail = reject; });
        const sender = { isDestroyed: () => false, send: (channel, payload) => {
            if (channel === 'api:chunk') {
                buffer += Buffer.from(payload.chunk).toString('utf8');
                let split;
                while ((split = buffer.indexOf('\n\n')) >= 0) {
                    const block = buffer.slice(0, split); buffer = buffer.slice(split + 2);
                    const line = block.split('\n').find((v) => v.startsWith('data:'));
                    if (!line) continue;
                    const data = line.slice(5).trim();
                    if (data === '[DONE]') { end(); continue; }
                    try {
                        const event = JSON.parse(data);
                        const activity = activityForEvent(event.type);
                        if (activity && this.request?.apiId === id && activity !== this.snapshot.activity) this.updateSnapshot({ activity });
                        if (event.type === 'CONTENT' && typeof event.content === 'string' && this.request?.apiId === id) {
                            this.request.content += event.content;
                            this.sendWindow('pet:reply', { requestId: this.request.requestId, delta: event.content, content: this.request.content });
                            this.showReplyBubble(this.request.content);
                        }
                    } catch (_) { /* 忽略非文本事件，安全气泡只显示CONTENT */ }
                }
            }
            if (channel === 'api:end') payload.error ? fail(new Error(payload.error)) : end();
        } };
        const meta = await this.apiProxy.request(sender, { id, path: requestPath, method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify(body) });
        if (!meta || !meta.ok) throw new Error(meta?.error || `HTTP ${meta?.status || 0}`);
        return finished;
    }

    sendWindow(channel, payload) { for (const window of [this.petWindow, this.chatWindow]) if (window && !window.isDestroyed()) window.webContents.send(channel, payload); }

    handleRoleRequest(role, channel, args) {
        if (role !== 'pet' && role !== 'chat') return this.error('FORBIDDEN', '窗口角色无效');
        switch (channel) {
        case 'state': return this.state();
        case 'open-chat': return this.openChat();
        case 'open-approval': return this.openApproval();
        case 'submit': return this.submit(args || {});
        case 'cancel': return this.cancel(args && args.requestId);
        case 'drag-start': return this.startDrag();
        case 'drag-move': return this.moveDrag();
        case 'drag-end': return this.endDrag();
        case 'hide': return this.hide();
        case 'open-main':
            const owner = this.mainWindowRef();
            if (owner && !owner.isDestroyed()) { if (owner.isMinimized()) owner.restore(); owner.show(); owner.focus(); this.sendMain('pet:open-session', { sessionId: this.binding().sessionId }); }
            return { ok: true };
        case 'play': {
            const actionKey = String(args?.actionKey || 'idle').slice(0, 512);
            const skin = this.activeRecords().skin;
            if (!skin?.manifest?.actions?.[actionKey]) return this.error('INVALID_ARGUMENT', '动作不存在');
            if (this.petWindow && !this.petWindow.isDestroyed()) this.petWindow.webContents.send('pet:play', { actionKey });
            return { ok: true, actionKey };
        }
        default: return this.error('FORBIDDEN', '不允许的桌宠操作');
        }
    }

    senderRole(sender) {
        const senderId = Number(sender && sender.id);
        let senderWindow = null;
        try { senderWindow = BrowserWindow.fromWebContents(sender); } catch (_) { /* 测试替身或窗口已销毁 */ }
        let urlRole = '';
        try {
            const url = new URL(sender.getURL());
            const localShell = path.resolve(decodeURIComponent(url.pathname)) === path.resolve(PET_SHELL);
            const candidate = url.searchParams.get('role');
            if (localShell && (candidate === 'pet' || candidate === 'chat')) urlRole = candidate;
        } catch (_) { /* sender已销毁或仍未完成导航 */ }
        const matches = (window) => {
            if (!window || window.isDestroyed()) return false;
            const contents = window.webContents;
            return sender === contents
                || (Number.isInteger(senderId) && senderId > 0 && senderId === contents.id)
                || Boolean(senderWindow && Number.isInteger(window.id) && senderWindow.id === window.id);
        };
        if (matches(this.petWindow)) return 'pet';
        if (matches(this.chatWindow)) return 'chat';
        if (urlRole) {
            if (senderWindow && urlRole === 'pet') this.petWindow = senderWindow;
            if (senderWindow && urlRole === 'chat') this.chatWindow = senderWindow;
            return urlRole;
        }
        return '';
    }

    handleManagement(channel, args) {
        switch (channel) {
        case 'state': return this.state();
        case 'set-preferences': return this.setPreferences(args);
        case 'heavy-restart': return this.restartHeavy();
        case 'heavy-status': return this.heavyState();
        case 'shimeji-engine-import': return this.pickAndImportShimejiEngine(args?.mode);
        case 'shimeji-engine-remove': return this.removeShimejiEngine();
        case 'shimeji-skin-import': return this.pickAndImportShimejiSkin(args?.mode);
        case 'shimeji-skin-remove': return this.removeShimejiSkin(args?.folder);
        case 'shimeji-remove': return this.removeShimeji();
        case 'pick-import': return this.pickAndImport(args?.kind, args?.mode);
        case 'import': return this.importPackage(String(args?.path || ''));
        case 'disable': return this.disable();
        case 'show': return this.show();
        case 'hide': return this.hide();
        case 'open-chat': return this.openChat();
        case 'set-overrides': return this.setOverrides(args);
        case 'activate': return this.activatePackage(args);
        case 'set-action-pack-enabled': return this.setActionPackEnabled(args);
        case 'remove': return this.removePackage(args);
        case 'play': {
            const actionKey = String(args?.actionKey || 'idle').slice(0, 128);
            const skin = this.activeRecords().skin;
            if (!skin || !this.runtimeSkin()?.manifest.actions[actionKey]) return this.error('INVALID_ARGUMENT', '动作不存在或动作包未启用');
            if (!this.petWindow || this.petWindow.isDestroyed()) return this.error('WINDOW_UNAVAILABLE', '请先显示桌宠，再预览动作');
            if (this.petWindow && !this.petWindow.isDestroyed()) this.petWindow.webContents.send('pet:play', { actionKey });
            return { ok: true };
        }
        case 'reset-position': {
            this.store.savePreferences({ placement: null });
            if (this.petWindow && !this.petWindow.isDestroyed()) { const position = this.restorePlacement(null); this.petWindow.setPosition(position.x, position.y); }
            return { ok: true };
        }
        default: return this.error('FORBIDDEN', '不允许的桌宠管理操作');
        }
    }

    setOverrides(args) {
        const skinId = String(args?.skinId || '');
        const active = this.activeRecords().skin;
        if (!active || active.id !== skinId) return this.error('INVALID_ARGUMENT', '当前皮肤不存在');
        const patch = args?.patch && typeof args.patch === 'object' ? args.patch : {};
        const clean = {};
        const existing = this.store.override(skinId);
        if (patch.displayName !== undefined && typeof patch.displayName === 'string' && patch.displayName.trim().length <= 80) clean.displayName = patch.displayName.trim();
        if (patch.aliases && typeof patch.aliases === 'object') {
            clean.aliases = { ...(existing.aliases || {}) };
            for (const [key, value] of Object.entries(patch.aliases)) if (active.manifest.actions[key] && typeof value === 'string') clean.aliases[key] = value.slice(0, 80);
        }
        if (patch.enabledActions && typeof patch.enabledActions === 'object') {
            clean.enabledActions = { ...(existing.enabledActions || {}) };
            for (const [key, value] of Object.entries(patch.enabledActions)) if (active.manifest.actions[key] && key !== 'idle' && typeof value === 'boolean') clean.enabledActions[key] = value;
            clean.enabledActions.idle = true;
        }
        if (patch.automaticWeights && typeof patch.automaticWeights === 'object') {
            clean.automaticWeights = { ...(existing.automaticWeights || {}) };
            for (const [key, value] of Object.entries(patch.automaticWeights)) if (active.manifest.actions[key] && Number.isInteger(value) && value >= 0 && value <= 100) clean.automaticWeights[key] = value;
        }
        if (patch.semanticMappings && typeof patch.semanticMappings === 'object' && !Array.isArray(patch.semanticMappings)) {
            const actions = this.runtimeSkin()?.manifest.actions || {};
            const mappings = { ...(existing.semanticMappings || {}) };
            for (const [key, value] of Object.entries(patch.semanticMappings)) {
                if (!SEMANTICS.includes(key) || (value !== null && (typeof value !== 'string' || !Object.hasOwn(actions, value)))) return this.error('INVALID_ARGUMENT', '语义或动作不存在，或动作包未启用');
                if (value === null) delete mappings[key]; else mappings[key] = value;
            }
            clean.semanticMappings = mappings;
        }
        const result = this.store.saveOverride(skinId, clean);
        this.emitState();
        return { ok: true, overrides: result };
    }

    activatePackage(args) {
        const kind = String(args?.kind || '');
        const id = String(args?.id || '');
        const version = String(args?.version || '');
        const installed = this.store.installed();
        installed.active = installed.active || {};
        const bucket = kind === 'engine' ? installed.engines : kind === 'skin' ? installed.skins : kind === 'action-pack' ? installed.actionPacks : null;
        const key = `${id}@${version}`;
        if (!bucket || !bucket[key] || !fs.existsSync(bucket[key].root)) return this.error('INCOMPATIBLE', '组件版本不存在或已损坏');
        const engine = kind === 'engine' ? bucket[key] : (installed.engines || {})[installed.active.engine];
        const skin = kind === 'skin' ? bucket[key] : (installed.skins || {})[installed.active.skin];
        if (engine && skin && !semver.satisfies(engine.version, skin.manifest.engineRange)) return this.error('INCOMPATIBLE', '皮肤与当前引擎版本不兼容');
        if (kind === 'engine') installed.active.engine = key;
        else if (kind === 'skin') installed.active.skin = key;
        else return this.setActionPackEnabled({ id, version, enabled: true });
        this.store.saveInstalled(installed);
        if (kind === 'engine' && this.petWindow && !this.petWindow.isDestroyed()) {
            const oldWindow = this.petWindow;
            this.closeBubble();
            this.petWindow = null;
            oldWindow.destroy();
            this.show();
        }
        this.emitState();
        return { ok: true, active: installed.active };
    }

    setActionPackEnabled(args) {
        const installed = this.store.installed();
        const record = installed.actionPacks?.[`${String(args?.id || '')}@${String(args?.version || '')}`];
        if (!record || typeof args?.enabled !== 'boolean') return this.error('INVALID_ARGUMENT', '动作包或启用状态无效');
        const incompatibility = this.actionPackCompatibility(record);
        if (args.enabled && incompatibility) return this.error('INCOMPATIBLE', incompatibility);
        record.enabled = args.enabled;
        this.store.saveInstalled(installed);
        this.emitState();
        return { ok: true };
    }

    removePackage(args) {
        const kind = String(args?.kind || ''); const id = String(args?.id || ''); const version = String(args?.version || '');
        const installed = this.store.installed(); const bucket = kind === 'engine' ? installed.engines : kind === 'skin' ? installed.skins : kind === 'action-pack' ? installed.actionPacks : null;
        const key = `${id}@${version}`; const record = bucket && bucket[key];
        if (!record) return this.error('INVALID_ARGUMENT', '组件版本不存在');
        if (record.source === 'builtin') return this.error('IN_USE', '内置组件不能卸载，可以切换或停用');
        if ((kind === 'engine' && installed.active?.engine === key) || (kind === 'skin' && installed.active?.skin === key)) return this.error('IN_USE', '当前激活组件不能直接卸载，请先切换版本或关闭桌宠');
        fs.rmSync(record.root, { recursive: true, force: true }); delete bucket[key]; this.store.saveInstalled(installed); this.emitState(); return { ok: true };
    }

    protocolResponse(requestUrl) {
        let url;
        try { url = new URL(requestUrl); } catch (_) { return new Response('bad url', { status: 400 }); }
        const active = this.activeRecords();
        const parts = url.pathname.split('/').filter(Boolean).map(decodeURIComponent);
        if (url.hostname === 'engine' && parts[0] === 'current' && active.engine) {
            const file = path.resolve(active.engine.root, active.engine.manifest.entry);
            if (file.startsWith(path.resolve(active.engine.root) + path.sep) && fs.existsSync(file)) return new Response(fs.readFileSync(file), { headers: { 'content-type': 'text/javascript; charset=utf-8' } });
        }
        if (url.hostname === 'asset' && parts.length >= 4) {
            const kind = parts[0]; const id = parts[1]; const version = parts[2]; const relative = parts.slice(3).join('/');
            // 轻量级组件：skins / action-packs 按 <id>@<version> 索引
            const record = kind === 'skin' ? (this.store.installed().skins[`${id}@${version}`]) : kind === 'action-pack' ? this.store.installed().actionPacks[`${id}@${version}`] : null;
            if (record && !relative.includes('..')) {
                const file = path.resolve(record.root, relative);
                if (file.startsWith(path.resolve(record.root) + path.sep) && fs.existsSync(file)) {
                    const type = /\.json$/i.test(file) ? 'application/json' : /\.webp$/i.test(file) ? 'image/webp' : /\.png$/i.test(file) ? 'image/png' : 'text/plain';
                    return new Response(fs.readFileSync(file), { headers: { 'content-type': type } });
                }
            }
        }
        // 重量级（Shimeji）皮肤：只有图片，没有轻量级 manifest。
        // 路径形态 glados-pet://asset/heavy-skin/<folder>/<any>/shime1.png
        // （第三段随意，保持与 asset 四段结构一致，便于前端统一拼接）
        if (url.hostname === 'asset' && parts[0] === 'heavy-skin' && parts.length >= 3) {
            const folder = parts[1];
            const relative = parts.slice(2).join('/');
            const record = this.heavySkins().find((item) => item.folder === folder);
            if (record && !relative.includes('..')) {
                const file = path.resolve(record.root, relative);
                if (file.startsWith(path.resolve(record.root) + path.sep) && fs.existsSync(file)) {
                    const type = /\.json$/i.test(file) ? 'application/json' : /\.webp$/i.test(file) ? 'image/webp' : /\.png$/i.test(file) ? 'image/png' : 'text/plain';
                    return new Response(fs.readFileSync(file), { headers: { 'content-type': type } });
                }
            }
        }
        return new Response('not found', { status: 404 });
    }
}

module.exports = { PetController, resolveSevenZip, sevenZipCandidates, ensureExecutable, describeSpawnFailure, SEVENZIP_FALLBACK_HINT, SEVENZIP_NOT_EXECUTABLE_HINT };
