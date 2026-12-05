// GLaDOS Desktop - 界面偏好存储（D4：界面偏好独立存 userData，不与 Gateway 配置混淆）
//
// 只存桌面专属偏好：主题、关闭行为、全局快捷键、开机自启、通知开关、窗口位置。
// 写入走「临时文件 + rename」，避免崩溃时留下半截 JSON。

const fs = require('fs');
const path = require('path');
const { EventEmitter } = require('events');

const DEFAULTS = Object.freeze({
    theme: 'system', // system | light | dark
    closeToTray: true, // D3：默认关窗最小化到托盘
    shortcut: 'CommandOrControl+Shift+G', // D8
    autoLaunch: false, // DSK-15：默认关
    autoCheckUpdates: false, // 应用启动时自动检查更新
    notifications: { approval: true, question: true, taskDone: true, busyIdle: true },
    updateServerUrl: '', // 应用整体更新服务器（自建），空=使用打包时 publish 配置
    proxy: {
        enabled: false,
        type: 'http', // http | socks5
        host: '',
        port: 7890,
        username: '',
        passwordSet: false,
        noProxy: 'localhost,127.0.0.1,::1',
    },
    onboardingDone: false,
    assistantEnabled: true,
    workspacePickerPath: '', // 新建对话工作空间选择器的上次位置
    defaultWorkspacePath: '', // 新建对话默认使用的工作空间（仅桌面端前端偏好）
    windowBounds: null, // { x, y, width, height }
});

const THEMES = new Set(['system', 'light', 'dark']);
const PROXY_TYPES = new Set(['http', 'socks5']);
// Electron accelerator：修饰键 + 单个主键。这里做保守校验，真正可用性由 globalShortcut.register 判定。
const ACCELERATOR_RE = /^((CommandOrControl|CmdOrCtrl|Command|Cmd|Control|Ctrl|Alt|Option|AltGr|Shift|Super|Meta)\+)+([A-Z0-9]|F([1-9]|1[0-9]|2[0-4])|Space|Tab|Backspace|Delete|Insert|Return|Enter|Up|Down|Left|Right|Home|End|PageUp|PageDown|Escape|Esc|Plus|[`~!@#$%^&*()\-_=\[\]{};:'",.<>/?\\|])$/i;

function isAccelerator(value) {
    return typeof value === 'string' && value.length <= 64 && ACCELERATOR_RE.test(value);
}

function sanitize(input) {
    const out = {};
    if (input.theme !== undefined && THEMES.has(input.theme)) out.theme = input.theme;
    if (typeof input.closeToTray === 'boolean') out.closeToTray = input.closeToTray;
    if (isAccelerator(input.shortcut)) out.shortcut = input.shortcut;
    if (typeof input.autoLaunch === 'boolean') out.autoLaunch = input.autoLaunch;
    if (typeof input.autoCheckUpdates === 'boolean') out.autoCheckUpdates = input.autoCheckUpdates;
    if (typeof input.onboardingDone === 'boolean') out.onboardingDone = input.onboardingDone;
    if (typeof input.assistantEnabled === 'boolean') out.assistantEnabled = input.assistantEnabled;
    if (typeof input.workspacePickerPath === 'string' && input.workspacePickerPath.length <= 4096) {
        out.workspacePickerPath = input.workspacePickerPath.trim();
    }
    if (typeof input.defaultWorkspacePath === 'string' && input.defaultWorkspacePath.length <= 4096) {
        out.defaultWorkspacePath = input.defaultWorkspacePath.trim();
    }
    if (typeof input.updateServerUrl === 'string') {
        const url = input.updateServerUrl.trim();
        if (url === '' || /^https?:\/\/[^\s]+$/i.test(url)) out.updateServerUrl = url;
    }
    if (input.proxy && typeof input.proxy === 'object') {
        const p = {};
        if (typeof input.proxy.enabled === 'boolean') p.enabled = input.proxy.enabled;
        if (typeof input.proxy.type === 'string' && PROXY_TYPES.has(input.proxy.type)) p.type = input.proxy.type;
        if (typeof input.proxy.host === 'string' && input.proxy.host.length <= 255
            && !/[\r\n\s]/.test(input.proxy.host)) p.host = input.proxy.host.trim();
        if (Number.isInteger(input.proxy.port) && input.proxy.port >= 1 && input.proxy.port <= 65535) {
            p.port = input.proxy.port;
        }
        if (typeof input.proxy.username === 'string' && input.proxy.username.length <= 256
            && !/[\r\n]/.test(input.proxy.username)) p.username = input.proxy.username;
        if (typeof input.proxy.passwordSet === 'boolean') p.passwordSet = input.proxy.passwordSet;
        if (typeof input.proxy.noProxy === 'string' && input.proxy.noProxy.length <= 4096
            && !/[\r\n]/.test(input.proxy.noProxy)) p.noProxy = input.proxy.noProxy.trim();
        out.proxy = p;
    }
    if (input.notifications && typeof input.notifications === 'object') {
        const n = {};
        for (const key of ['approval', 'question', 'taskDone', 'busyIdle']) {
            if (typeof input.notifications[key] === 'boolean') n[key] = input.notifications[key];
        }
        out.notifications = n;
    }
    if (input.windowBounds === null) out.windowBounds = null;
    else if (input.windowBounds && typeof input.windowBounds === 'object') {
        const b = input.windowBounds;
        if ([b.x, b.y, b.width, b.height].every((v) => Number.isFinite(v))) {
            out.windowBounds = { x: b.x, y: b.y, width: b.width, height: b.height };
        }
    }
    return out;
}

class PrefsStore extends EventEmitter {
    constructor(userDataDir) {
        super();
        this.file = path.join(userDataDir, 'preferences.json');
        this.data = this._load();
    }

    _load() {
        let stored = {};
        try {
            stored = sanitize(JSON.parse(fs.readFileSync(this.file, 'utf8')));
        } catch (_) { /* 首次启动或文件损坏：用默认值 */ }
        return this._merge(structuredClone(DEFAULTS), stored);
    }

    _merge(base, patch) {
        for (const [key, value] of Object.entries(patch)) {
            if (key === 'notifications') base.notifications = { ...base.notifications, ...value };
            else if (key === 'proxy') base.proxy = { ...base.proxy, ...value };
            else base[key] = value;
        }
        return base;
    }

    get() {
        return structuredClone(this.data);
    }

    /** 合并并持久化补丁，返回最新全量偏好；非法字段被忽略 */
    set(patch) {
        const clean = sanitize(patch && typeof patch === 'object' ? patch : {});
        const before = this.data;
        this.data = this._merge(structuredClone(before), clean);
        this._persist();
        this.emit('change', this.get(), before, clean);
        return this.get();
    }

    _persist() {
        try {
            fs.mkdirSync(path.dirname(this.file), { recursive: true });
            const tmp = this.file + '.tmp';
            fs.writeFileSync(tmp, JSON.stringify(this.data, null, 2), 'utf8');
            fs.renameSync(tmp, this.file);
        } catch (err) {
            console.error('[prefs] 保存偏好失败:', err);
        }
    }
}

module.exports = { PrefsStore, DEFAULTS, isAccelerator };
