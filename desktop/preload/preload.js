// GLaDOS Desktop - 渲染进程安全桥
//
// contextIsolation + sandbox 已开启：渲染进程只能通过 window.glaDOS 访问主进程能力。
// token 与密码只存在于主进程，渲染进程只拿「登录态」与「后端状态」。

const { contextBridge, ipcRenderer } = require('electron');

const invoke = (channel, ...args) => ipcRenderer.invoke(channel, ...args);

/** 订阅主进程事件，返回取消订阅函数（contextBridge 会代理回调函数） */
function subscribe(channel, callback) {
    const listener = (_event, payload) => callback(payload);
    ipcRenderer.on(channel, listener);
    return () => ipcRenderer.removeListener(channel, listener);
}

// ---- API 代理：按 id 分发响应体数据块 ----
const streams = new Map();
let seq = 0;
ipcRenderer.on('api:chunk', (_e, { id, chunk }) => {
    const h = streams.get(id);
    if (h) h.onChunk(chunk);
});
ipcRenderer.on('api:end', (_e, { id, error }) => {
    const h = streams.get(id);
    if (h) {
        streams.delete(id);
        h.onEnd(error || null);
    }
});

contextBridge.exposeInMainWorld('glaDOS', {
    version: '3.0.0',
    platform: process.platform,

    // ---- 后端 ----
    getBackendStatus: () => invoke('backend:status'),
    completeBootAnimation: (id) => invoke('backend:bootAnimationDone', id),
    restartBackend: () => invoke('backend:restart'),
    initializeBackend: (credentials) => invoke('backend:initialize', credentials),
    getBackendLogPath: () => invoke('backend:logPath'),
    onBackendStateChange: (cb) => subscribe('backend:state', cb),

    // ---- 登录态 ----
    getAuthStatus: () => invoke('auth:status'),
    getAuthCapabilities: () => invoke('auth:capabilities'),
    login: (username, password, remember) => invoke('auth:login', username, password, remember),
    logout: () => invoke('auth:logout'),
    // 忘记密码：恢复码与新密码经主进程调用后端，不经过渲染器通用请求日志。
    recoverPassword: (payload) => invoke('auth:recover-password', payload),

    // ---- API 代理（主进程附加 Bearer；渲染进程拿不到 token） ----
    // spec: { path:'/api/...', method, headers, body(string|ArrayBuffer|Uint8Array) }
    // 返回 { meta, abort }：meta 为响应头信息；响应体经 onChunk/onEnd 回调推送
    apiRequest: async (spec, onChunk, onEnd) => {
        const id = `r${Date.now().toString(36)}${(seq += 1)}`;
        streams.set(id, { onChunk, onEnd });
        const meta = await invoke('api:request', { ...spec, id });
        if (!meta || meta.status === 0 || meta.error) {
            streams.delete(id);
        }
        return { id, meta };
    },
    apiAbort: (id) => {
        streams.delete(id);
        return invoke('api:abort', id);
    },

    // ---- 偏好 / 应用信息 / 日志 ----
    getPrefs: () => invoke('prefs:get'),
    setPrefs: (patch) => invoke('prefs:set', patch),
    onPrefsChanged: (cb) => subscribe('prefs:changed', cb),
    getAppInfo: () => invoke('app:info'),
    readLog: (kind) => invoke('logs:read', kind),
    revealLog: (kind) => invoke('logs:reveal', kind),

    // ---- 原生能力 ----
    // file:// 页面在 desktop 中不一定拥有浏览器剪贴板权限，复制统一经主进程写入系统剪贴板。
    writeClipboardText: (text) => invoke('clipboard:writeText', String(text == null ? '' : text)),
    notify: (payload) => invoke('notify:show', payload),
    exportChat: (payload) => invoke('chat:export', payload),
    previewFile: (payload) => invoke('file:preview', payload),
    previewLocalFile: (filePath) => invoke('file:previewLocal', filePath),
    revealFile: (filePath) => invoke('file:reveal', filePath),
    openFileSystem: (filePath) => invoke('file:openSystem', filePath),
    openFileBrowser: (filePath) => invoke('file:openBrowser', filePath),
    pickFiles: (options) => invoke('dialog:openFiles', options),
    pickDirectory: (defaultPath) => invoke('dialog:openDirectory', defaultPath),
    // 原生对话框长时间未返回时的提示（仅 Windows；不影响 pickDirectory 的等待与返回值）
    onPickDirectorySlow: (cb) => subscribe('dialog:pickDirectorySlow', cb),
    // 选择方式审计（native/browse/manual + 耗时），只落壳日志
    reportDirectoryPick: (entry) => invoke('dialog:reportPick', entry),
    // 工作空间文件索引：后台预读建索引并持久化到 .gladosclaw/workspace-index.json，
    // 供 @ 提及模糊搜索与工作空间菜单文件展示直接读取。
    workspaceSearch: (root, query, limit) => invoke('workspace:search', { root, query, limit }),
    workspaceEnsure: (root) => invoke('workspace:ensure', { root }),
    workspaceRebuild: (root) => invoke('workspace:rebuild', { root }),
    workspaceListDir: (root, relPath) => invoke('workspace:listDir', { root, relPath }),
    workspaceStatus: (root) => invoke('workspace:status', { root }),
    workspaceInvalidate: (root) => invoke('workspace:invalidate', { root }),
    // 订阅索引事件（built：后台建索引完成；changed：文件变更后增量刷新完成）
    onWorkspaceIndex: (cb) => subscribe('workspace:index', cb),
    openExternal: (url) => invoke('shell:openExternal', url),
    quitApp: () => invoke('app:quit'),
    onWindowFocus: (cb) => subscribe('window:focus', cb),

    // ---- 深链接 / 渲染就绪 ----
    rendererReady: () => invoke('renderer:ready'),
    onDeepLink: (cb) => subscribe('deeplink', cb),
    onMenuCommand: (cb) => subscribe('menu:command', cb),

    // ---- 壳更新 ----
    getUpdaterState: () => invoke('updater:state'),
    checkForUpdates: () => invoke('updater:check'),
    downloadUpdate: () => invoke('updater:download'),
    installUpdate: () => invoke('updater:install'),
    onUpdaterState: (cb) => subscribe('updater:state', cb),

    // ---- 桌宠管理（仅主窗口设置页；角色窗口使用独立 pet-preload） ----
    getPetState: () => invoke('pet:manage', 'state'),
    setPetPreferences: (patch) => invoke('pet:manage', 'set-preferences', patch),
    pickPetImport: (kind, mode) => invoke('pet:manage', 'pick-import', { kind, mode }),
    importPetPackage: (filePath) => invoke('pet:manage', 'import', { path: filePath }),
    activatePetPackage: (args) => invoke('pet:manage', 'activate', args),
    setPetActionPackEnabled: (args) => invoke('pet:manage', 'set-action-pack-enabled', args),
    removePetPackage: (args) => invoke('pet:manage', 'remove', args),
    showPet: () => invoke('pet:manage', 'show'),
    hidePet: () => invoke('pet:manage', 'hide'),
    disablePet: () => invoke('pet:manage', 'disable'),
    openPetChat: () => invoke('pet:manage', 'open-chat'),
    resetPetPosition: () => invoke('pet:manage', 'reset-position'),
    setPetOverrides: (args) => invoke('pet:manage', 'set-overrides', args),
    playPetAction: (actionKey) => invoke('pet:manage', 'play', { actionKey }),
    restartHeavyPet: () => invoke('pet:manage', 'heavy-restart'),
    importShimejiEngine: (mode) => invoke('pet:manage', 'shimeji-engine-import', { mode }),
    removeShimejiEngine: () => invoke('pet:manage', 'shimeji-engine-remove'),
    importShimejiSkin: (mode) => invoke('pet:manage', 'shimeji-skin-import', { mode }),
    removeShimejiSkin: (folder) => invoke('pet:manage', 'shimeji-skin-remove', { folder }),
    removeShimejiResource: () => invoke('pet:manage', 'shimeji-remove'),
    onPetChanged: (cb) => subscribe('pet:changed', cb),
    onPetOpenSession: (cb) => subscribe('pet:open-session', cb),
});
