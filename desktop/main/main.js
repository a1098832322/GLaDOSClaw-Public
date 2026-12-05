// GLaDOS Desktop - 主进程入口
//
// 编排：单实例锁 → 日志/偏好 → 窗口（先显示启动页）→ sidecar 后端 → 登录态状态机 →
//       托盘 / 全局快捷键 / 深链接 / 通知 / 自启 / 壳更新。
//
// 视图状态机：boot.html（后端启动中/失败）→ login.html（未登录）→ index.html（工作台）

const { app, BrowserWindow, ipcMain, clipboard, dialog, nativeTheme, session, shell, Menu, protocol } = require('electron');
const fs = require('fs');
const path = require('path');
const { pathToFileURL } = require('url');

const { initLogger, readTail } = require('./logger');
const { PrefsStore } = require('./prefs');
const { ProxyCredentialStore } = require('./proxy-store');
const { getGateway } = require('./gateway');
const { BackendManager, resolveJavaPath } = require('./backend');
const { BootTransition } = require('./boot-transition');
const { createChatExporter } = require('./chat-export');
const { AuthManager } = require('./auth');
const { ApiProxy } = require('./api-proxy');
const { createTray } = require('./tray');
const { registerShortcut, changeShortcut, currentShortcut, unregisterAll } = require('./shortcuts');
const {
    initDeepLink, setDeepLinkReady, setDeepLinkNotReady, enqueueOrDeliver, findDeepLink,
} = require('./deeplink');
const { ensureSingleInstance } = require('./single-instance');
const { showNotification } = require('./notify');
const { setAutoLaunch, isAutoLaunchEnabled, wasLaunchedHidden } = require('./autostart');
const { UpdaterService } = require('./updater');
const { PetController } = require('./pet/controller');
const { createDirectoryPicker, logDirectoryPick } = require('./directory-picker');
const { WorkspaceIndex } = require('./workspace-index');
const { localFilePath } = require('./external-links');
const { previewKind } = require('./file-preview');
const { installApplicationMenu } = require('./menu');
const {
    captureOwnerState,
    previewWindowOptions,
    preparePreviewWindow,
    releasePreviewWindow,
    restoreOwnerWindow,
} = require('./preview-window');

protocol.registerSchemesAsPrivileged([{
    scheme: 'glados-pet',
    privileges: { standard: true, secure: true, supportFetchAPI: true, corsEnabled: false, stream: true },
}]);

const RENDERER_DIR = path.join(__dirname, '..', 'renderer');
const FILE_PREVIEW_PAGE = path.join(RENDERER_DIR, 'file-preview', 'index.html');
const PRELOAD = path.join(__dirname, '..', 'preload', 'preload.js');
const exportChat = createChatExporter({ BrowserWindow, dialog, rendererDir: RENDERER_DIR });
const APP_ICON = path.join(__dirname, '..', 'resources', 'icons', 'icon.png');
const THEME_COLORS = {
    light: { bg: '#f4f5f7', fg: '#1a1d23' },
    dark: { bg: '#0d0e11', fg: '#f2f3f5' },
};
const TITLEBAR_HEIGHT = 56;

/** @type {BrowserWindow | null} */
let mainWindow = null;
/** @type {PrefsStore | null} */
let prefs = null;
let proxyCredentials = null;
/** @type {BackendManager | null} */
let backend = null;
/** @type {AuthManager | null} */
let auth = null;
/** @type {ApiProxy | null} */
let apiProxy = null;
/** @type {UpdaterService | null} */
let updater = null;
/** @type {PetController | null} */
let pet = null;
/** @type {WorkspaceIndex | null} */
let workspaceIndex = null;
/** @type {{ tray: import('electron').Tray, refresh: () => void } | null} */
let trayHandle = null;
const bootTransition = new BootTransition({ onTimeout: () => console.warn('[boot] 启动动画未及时确认，继续进入应用') });
let previousBackendState = 'stopped';
let currentView = 'boot'; // boot | login | index
let quitting = false;
let backendStopped = false;
let handlingExpiry = false;
let startHidden = false;
const previewWindows = new Map();
const pickDirectory = createDirectoryPicker({
    platform: process.platform,
    showOpenDialog: (owner, options) => dialog.showOpenDialog(owner, options),
    getOwner: () => mainWindow,
    // 原生对话框在大目录上可能很久才返回；不阻塞、不改契约，只提示用户改用应用内「浏览」。
    onSlow: (payload) => send('dialog:pickDirectorySlow', payload),
});

// ---- 单实例锁（必须在 app ready 之前获取）；拿不到锁时本进程立刻退出，不做任何初始化 ----
if (ensureSingleInstance(onSecondInstance)) {
    app.setName('GLaDOS');
    initLogger(app.getPath('userData'));
    initDeepLink();
    app.on('open-url', () => showWindow()); // 任何 glados:// 链接都至少唤起窗口
    app.whenReady().then(onReady).catch((err) => {
        console.error('[main] 启动失败:', err);
        dialog.showErrorBox('GLaDOS 启动失败', String(err && err.message ? err.message : err));
        app.exit(1);
    });
}

function onSecondInstance(argv) {
    showWindow();
    const url = findDeepLink(argv);
    if (url) enqueueOrDeliver(url);
}

// ==================== 窗口 ====================

function themeColors() {
    return nativeTheme.shouldUseDarkColors ? THEME_COLORS.dark : THEME_COLORS.light;
}

function applyTitleBarOverlay() {
    if (!mainWindow || process.platform === 'darwin') return;
    const c = themeColors();
    try {
        mainWindow.setTitleBarOverlay({ color: c.bg, symbolColor: c.fg, height: TITLEBAR_HEIGHT });
    } catch (_) { /* 平台不支持 */ }
}

function visibleBounds(saved) {
    if (!saved) return null;
    const { screen } = require('electron');
    const ok = screen.getAllDisplays().some((d) => {
        const a = d.workArea;
        return saved.x < a.x + a.width - 80 && saved.x + saved.width > a.x + 80
            && saved.y >= a.y - 10 && saved.y < a.y + a.height - 80;
    });
    return ok ? saved : null;
}

function createWindow() {
    const saved = visibleBounds(prefs.get().windowBounds);
    const isMac = process.platform === 'darwin';
    mainWindow = new BrowserWindow({
        width: saved ? saved.width : 1280,
        height: saved ? saved.height : 820,
        x: saved ? saved.x : undefined,
        y: saved ? saved.y : undefined,
        minWidth: 960,
        minHeight: 620,
        title: 'GLaDOS',
        icon: APP_ICON,
        show: false,
        backgroundColor: themeColors().bg,
        titleBarStyle: isMac ? 'hiddenInset' : 'hidden',
        trafficLightPosition: isMac ? { x: 16, y: 20 } : undefined,
        titleBarOverlay: isMac ? undefined : {
            color: themeColors().bg, symbolColor: themeColors().fg, height: TITLEBAR_HEIGHT,
        },
        webPreferences: {
            preload: PRELOAD,
            contextIsolation: true,
            nodeIntegration: false,
            sandbox: true,
            webSecurity: true,
            spellcheck: false,
            backgroundThrottling: false,
        },
    });

    const wc = mainWindow.webContents;

    mainWindow.once('ready-to-show', () => {
        if (!startHidden) mainWindow.show();
        startHidden = false;
        refreshTray();
    });

    // 导航收口：只允许加载本地 renderer 目录；外链交给系统浏览器；禁止弹新窗口
    wc.setWindowOpenHandler(({ url }) => {
        openExternalSafe(url);
        return { action: 'deny' };
    });
    wc.on('will-navigate', (event, url) => {
        if (!isLocalRendererUrl(url)) {
            event.preventDefault();
            openExternalSafe(url);
        }
    });
    // 页内导航（hash 路由切换）不算换页，否则首次路由后深链接会永久排队
    wc.on('did-start-navigation', (_e, _url, isInPlace, isMainFrame) => {
        if (isMainFrame && !isInPlace) setDeepLinkNotReady();
    });

    mainWindow.on('focus', () => wc.send('window:focus', true));
    mainWindow.on('blur', () => wc.send('window:focus', false));
    mainWindow.on('show', refreshTray);
    mainWindow.on('hide', refreshTray);

    let boundsTimer = null;
    const saveBounds = () => {
        clearTimeout(boundsTimer);
        boundsTimer = setTimeout(() => {
            if (mainWindow && !mainWindow.isDestroyed() && !mainWindow.isMaximized()
                && !mainWindow.isMinimized() && !mainWindow.isFullScreen()) {
                prefs.set({ windowBounds: mainWindow.getBounds() });
            }
        }, 500);
    };
    mainWindow.on('resize', saveBounds);
    mainWindow.on('move', saveBounds);

    // 关闭行为（D3 / DSK-05）：默认最小化到托盘；偏好改为「关窗即退出」时真正退出
    mainWindow.on('close', (event) => {
        if (quitting) return;
        event.preventDefault();
        if (prefs.get().closeToTray && trayHandle) mainWindow.hide();
        else quitApp();
    });
    mainWindow.on('closed', () => {
        mainWindow = null;
        bootTransition.cancel();
        setDeepLinkNotReady();
    });
}

function isLocalRendererUrl(url) {
    try {
        const u = new URL(url);
        if (u.protocol !== 'file:') return false;
        const file = path.normalize(decodeURIComponent(u.pathname.replace(/^\/([A-Za-z]:)/, '$1')));
        return file === RENDERER_DIR || file.startsWith(RENDERER_DIR + path.sep);
    } catch (_) {
        return false;
    }
}

function openExternalSafe(url) {
    try {
        const u = new URL(url);
        if (u.protocol === 'http:' || u.protocol === 'https:' || u.protocol === 'mailto:') {
            shell.openExternal(u.toString());
            return;
        }
        if (u.protocol === 'glados:') {
            // 本地链接也走注册过的私有协议，避免 renderer / 浏览器直接导航 file:// 被拦截。
            enqueueOrDeliver(u.toString());
            return;
        }
        if (u.protocol === 'file:') {
            const file = localFilePath(u.toString());
            if (file) openLocalFile(file);
        }
    } catch (_) { /* 非法 URL 忽略 */ }
}

function openLocalFile(filePath) {
    let file;
    try {
        const stat = fs.statSync(filePath);
        if (!stat.isFile()) return;
        file = path.resolve(filePath);
    } catch (_) {
        return;
    }
    const kind = previewKind(file);
    if (kind !== 'system') {
        openFilePreview(file, kind);
        return;
    }
    shell.openPath(file);
}

function resolveLocalFileInput(value, { directory = false } = {}) {
    try {
        const raw = String(value || '').trim();
        if (!raw) return null;
        const file = path.resolve(raw.startsWith('file:') ? localFilePath(raw) : raw);
        if (!path.isAbsolute(file)) return null;
        const stat = fs.statSync(file);
        if (directory ? (!stat.isFile() && !stat.isDirectory()) : !stat.isFile()) return null;
        return file;
    } catch (_) { return null; }
}

function revealLocalFile(value) {
    const file = resolveLocalFileInput(value, { directory: true });
    if (!file) return { ok: false, error: '文件或目录不存在' };
    try {
        if (fs.statSync(file).isDirectory()) shell.openPath(file);
        else shell.showItemInFolder(file);
        return { ok: true, path: file };
    } catch (err) { return { ok: false, error: err.message || '无法打开系统文件管理器' }; }
}

function openLocalFileSystem(value) {
    const file = resolveLocalFileInput(value, { directory: true });
    if (!file) return { ok: false, error: '文件或目录不存在' };
    shell.openPath(file);
    return { ok: true, path: file };
}

function openLocalFileBrowser(value) {
    const file = resolveLocalFileInput(value);
    if (!file || !/\.html?$/i.test(file)) return { ok: false, error: '仅支持打开 HTML 文件' };
    shell.openExternal(pathToFileURL(file).href);
    return { ok: true, path: file };
}

function previewPayload(file, kind) {
    const payload = {
        kind,
        title: path.basename(file),
        src: pathToFileURL(file).href,
        baseHref: pathToFileURL(path.join(path.dirname(file), path.sep)).href,
    };
    if (kind === 'markdown' || kind === 'text') {
        payload.content = fs.readFileSync(file, 'utf8');
    }
    return payload;
}

function injectFilePreview(preview, payload) {
    const serialized = JSON.stringify(payload).replace(/</g, '\\u003c');
    return preview.webContents.executeJavaScript(
        `window.__GLADOS_PREVIEW__ = ${serialized}; window.dispatchEvent(new Event('glados-preview-data'));`,
        true,
    );
}

function previewPayloadKind(payload) {
    const kind = String(payload && payload.kind || '');
    return new Set(['html', 'pdf', 'image', 'markdown', 'text']).has(kind) ? kind : null;
}

function openInlinePreview(payload) {
    const kind = previewPayloadKind(payload);
    if (!kind || !payload || typeof payload !== 'object') return { ok: false, error: '不支持的预览类型' };
    const title = String(payload.title || '文件预览').slice(0, 240);
    const content = typeof payload.content === 'string' ? payload.content : '';
    const src = typeof payload.src === 'string' ? payload.src : '';
    const serializedSize = Buffer.byteLength(JSON.stringify({ kind, title, content, src }), 'utf8');
    if (serializedSize > 16 * 1024 * 1024) return { ok: false, error: '文件过大，无法在 Electron 窗口中预览' };
    if (kind === 'pdf' && !/^data:application\/pdf(?:;[^,]*)?,/i.test(src)) return { ok: false, error: 'PDF 预览数据无效' };
    if (kind === 'image' && !/^data:image\/[A-Za-z0-9.+-]+(?:;[^,]*)?,/i.test(src)) return { ok: false, error: '图片预览数据无效' };
    if (['html', 'markdown', 'text'].includes(kind) && !content) return { ok: false, error: '文件内容为空' };

    const ownerState = captureOwnerState(mainWindow);
    const windowPolicy = previewWindowOptions({
        ownerWindow: mainWindow,
        platform: process.platform,
        icon: APP_ICON,
        title: `GLaDOS · ${title}`,
        backgroundColor: '#f4f5f7',
        webPreferences: {
            contextIsolation: true,
            nodeIntegration: false,
            sandbox: true,
            webSecurity: true,
            spellcheck: false,
        },
    });
    const preview = new BrowserWindow(windowPolicy.options);
    preparePreviewWindow(preview, { platform: process.platform, ownerIsFullScreen: windowPolicy.ownerIsFullScreen });
    preview.once('close', () => releasePreviewWindow(preview, {
        platform: process.platform,
        ownerIsFullScreen: windowPolicy.ownerIsFullScreen,
    }));
    preview.once('closed', () => restoreOwnerWindow(mainWindow, ownerState));
    preview.once('ready-to-show', () => preview.show());
    const wc = preview.webContents;
    wc.setWindowOpenHandler(({ url }) => {
        openExternalSafe(url);
        return { action: 'deny' };
    });
    wc.on('will-navigate', (event, url) => {
        if (kind === 'pdf' && (url.startsWith('data:application/pdf') || url.startsWith('chrome-extension:'))) return;
        event.preventDefault();
        openExternalSafe(url);
    });
    const load = kind === 'pdf' ? preview.loadURL(src) : preview.loadFile(FILE_PREVIEW_PAGE);
    load.catch(() => { if (!preview.isDestroyed()) preview.close(); });
    if (kind !== 'pdf') {
        wc.once('did-finish-load', () => {
            if (preview.isDestroyed()) return;
            injectFilePreview(preview, {
                kind, title, content, src,
                baseHref: typeof payload.baseHref === 'string' ? payload.baseHref : '',
            }).catch(() => { if (!preview.isDestroyed()) preview.close(); });
        });
    }
    return { ok: true };
}

function openFilePreview(file, kind) {
    const existing = previewWindows.get(file);
    if (existing && !existing.isDestroyed()) {
        const ownerState = captureOwnerState(mainWindow);
        preparePreviewWindow(existing, {
            platform: process.platform,
            ownerIsFullScreen: ownerState.fullScreen,
        });
        if (existing.isMinimized()) existing.restore();
        existing.show();
        existing.focus();
        return;
    }

    let payload = null;
    if (kind === 'markdown' || kind === 'text' || kind === 'image') {
        try {
            payload = previewPayload(file, kind);
        } catch (_) {
            return;
        }
    }
    const initialUrl = kind === 'html' || kind === 'pdf'
        ? pathToFileURL(file).href
        : pathToFileURL(FILE_PREVIEW_PAGE).href;
    const ownerState = captureOwnerState(mainWindow);
    const windowPolicy = previewWindowOptions({
        ownerWindow: mainWindow,
        platform: process.platform,
        icon: APP_ICON,
        title: `GLaDOS · ${path.basename(file)}`,
        backgroundColor: '#f4f5f7',
        webPreferences: {
            contextIsolation: true,
            nodeIntegration: false,
            sandbox: true,
            webSecurity: true,
            spellcheck: false,
        },
    });
    const preview = new BrowserWindow(windowPolicy.options);
    preparePreviewWindow(preview, { platform: process.platform, ownerIsFullScreen: windowPolicy.ownerIsFullScreen });
    previewWindows.set(file, preview);
    preview.once('close', () => releasePreviewWindow(preview, {
        platform: process.platform,
        ownerIsFullScreen: windowPolicy.ownerIsFullScreen,
    }));
    preview.on('closed', () => {
        if (previewWindows.get(file) === preview) previewWindows.delete(file);
        restoreOwnerWindow(mainWindow, ownerState);
    });
    preview.once('ready-to-show', () => preview.show());

    const wc = preview.webContents;
    wc.setWindowOpenHandler(({ url }) => {
        openExternalSafe(url);
        return { action: 'deny' };
    });
    wc.on('will-navigate', (event, url) => {
        // Chromium PDF 查看器会把主框架切换到内置 chrome-extension 页面，必须放行这一步。
        if (kind === 'pdf' && url.startsWith('chrome-extension:')) return;
        if (url.startsWith('file:')) {
            const target = localFilePath(url);
            if (target && path.resolve(target) === file && (kind === 'html' || kind === 'pdf')) return;
            event.preventDefault();
            if (target) openLocalFile(target);
            return;
        }
        event.preventDefault();
        openExternalSafe(url);
    });

    let load;
    if (kind === 'html') load = preview.loadFile(file);
    else if (kind === 'pdf') load = preview.loadURL(initialUrl);
    else load = preview.loadFile(FILE_PREVIEW_PAGE);
    load.catch(() => {
        if (!preview.isDestroyed()) preview.close();
    });
    if (payload) {
        wc.once('did-finish-load', () => {
            if (preview.isDestroyed()) return;
            injectFilePreview(preview, payload).catch(() => {
                if (!preview.isDestroyed()) preview.close();
            });
        });
    }
}

function loadView(view, query) {
    if (!mainWindow) return;
    currentView = view;
    if (view === 'boot') bootTransition.begin();
    else bootTransition.cancel();
    const file = { boot: 'boot.html', login: 'login.html', index: 'index.html' }[view];
    mainWindow.loadFile(path.join(RENDERER_DIR, file), query ? { query } : undefined);
}

function showWindow() {
    if (!mainWindow) {
        if (app.isReady()) {
            createWindow();
            loadView(auth && auth.isLoggedIn ? 'index' : 'login');
        }
        return;
    }
    if (mainWindow.isMinimized()) mainWindow.restore();
    mainWindow.show();
    mainWindow.focus();
    if (process.platform === 'darwin') app.focus({ steal: true });
}

function hideWindow() {
    if (mainWindow) mainWindow.hide();
}

function toggleWindow() {
    if (mainWindow && mainWindow.isVisible() && mainWindow.isFocused()) hideWindow();
    else showWindow();
}

function refreshTray() {
    if (trayHandle) trayHandle.refresh();
}

function send(channel, payload) {
    if (mainWindow && !mainWindow.isDestroyed()) mainWindow.webContents.send(channel, payload);
}

// ==================== 深链接 / 通知 ====================

function activateFromNotification(parsed) {
    showWindow();
    if (parsed) enqueueOrDeliver(parsed.url);
}

// ==================== IPC ====================

function isTrustedSender(event) {
    const frame = event.senderFrame;
    return Boolean(frame && mainWindow && event.sender === mainWindow.webContents && isLocalRendererUrl(frame.url));
}

function isTrustedPetSender(event) {
    if (!pet || !event || (event.senderFrame && event.senderFrame.isMainFrame === false)) return false;
    return Boolean(pet.senderRole(event.sender));
}

/** 所有 IPC 都经此注册：只接受来自本应用 renderer 页面的调用 */
function handle(channel, fn) {
    ipcMain.handle(channel, async (event, ...args) => {
        if (!isTrustedSender(event)) {
            console.warn('[ipc] 拒绝非可信来源调用:', channel);
            return { ok: false, error: 'untrusted sender' };
        }
        return fn(event, ...args);
    });
}

function backendInfo() {
    const gw = getGateway();
    return {
        ...backend.status,
        ownsProcess: backend.ownsProcess,
        host: gw.host,
        port: gw.port,
        view: currentView,
        startupId: currentView === 'boot' ? bootTransition.id : null,
    };
}

function authInfo() {
    return {
        loggedIn: auth.isLoggedIn,
        username: auth.username || '',
        role: auth.role || '',
        authEnabled: auth.authEnabled !== false,
    };
}

function applyPrefSideEffects(patch) {
    const errors = {};
    if (patch.theme !== undefined) {
        nativeTheme.themeSource = patch.theme;
        applyTitleBarOverlay();
    }
    if (patch.shortcut !== undefined) {
        const r = changeShortcut(patch.shortcut);
        if (!r.ok) {
            errors.shortcut = r.error;
            prefs.set({ shortcut: r.accelerator || prefs.get().shortcut });
        }
    }
    if (patch.autoLaunch !== undefined) {
        const r = setAutoLaunch(patch.autoLaunch);
        if (!r.ok) {
            errors.autoLaunch = r.error;
            prefs.set({ autoLaunch: isAutoLaunchEnabled() });
        }
    }
    if (patch.updateServerUrl !== undefined && updater) updater.reset();
    return errors;
}

function scheduleAutomaticUpdateCheck() {
    if (!prefs || !prefs.get().autoCheckUpdates) return;
    setTimeout(() => {
        if (!prefs || !updater || !prefs.get().autoCheckUpdates) return;
        updater.check().catch((err) => console.error('[updater] 启动自动检查失败:', err));
    }, 2000);
}

async function readPickedFiles(options) {
    const result = await dialog.showOpenDialog(mainWindow, {
        properties: ['openFile', ...(options && options.multiple === false ? [] : ['multiSelections'])],
        filters: options && Array.isArray(options.filters) ? options.filters : undefined,
    });
    if (result.canceled) return { ok: true, files: [] };
    const MAX_EACH = 50 * 1024 * 1024;
    const files = [];
    for (const file of result.filePaths) {
        const stat = fs.statSync(file);
        if (stat.size > MAX_EACH) {
            files.push({ name: path.basename(file), size: stat.size, error: '文件超过 50MB 上限' });
            continue;
        }
        files.push({ name: path.basename(file), size: stat.size, bytes: fs.readFileSync(file) });
    }
    return { ok: true, files };
}

function registerIpc() {
    // ---- 后端 ----
    handle('backend:status', () => backendInfo());
    handle('backend:bootAnimationDone', (event, id) => {
        const isBootPage = new URL(event.senderFrame.url).pathname.endsWith('/boot.html');
        return { ok: isBootPage && currentView === 'boot' && backend.status.state === 'running'
            && bootTransition.complete(id) };
    });
    handle('backend:restart', async () => {
        try {
            const result = await backend.restart();
            if (currentView === 'boot') await resolveInitialView();
            return { ok: true, reused: result.reused };
        } catch (err) {
            if (err.reason === 'setup-required' && currentView !== 'boot') loadView('boot');
            return { ok: false, error: err.message, reason: err.reason || 'start-failed' };
        }
    });
    handle('backend:initialize', async (_e, credentials) => {
        try {
            const result = await backend.start(credentials);
            const startupId = bootTransition.id;
            if (result.initialized) {
                try {
                    await auth.login(credentials.username.trim(), credentials.password.trim(), false);
                    await enterAfterBoot('index', startupId);
                } catch (_) {
                    await resolveInitialView();
                }
            } else {
                await resolveInitialView();
            }
            return { ok: true };
        } catch (err) {
            return { ok: false, error: err.message, reason: err.reason || 'onboard-failed' };
        }
    });
    handle('backend:logPath', () => backend.logPath);

    // ---- 登录态 ----
    handle('auth:status', () => authInfo());
    handle('auth:capabilities', () => ({ canRemember: auth.canRemember() }));
    handle('auth:login', async (_e, username, password, remember) => {
        try {
            const result = await auth.login(username, password, Boolean(remember));
            loadView('index');
            return { ok: true, username: result.username };
        } catch (err) {
            return { ok: false, error: err.message };
        }
    });
    handle('auth:logout', async () => {
        await auth.logout();
        loadView('login');
        return { ok: true };
    });
    handle('auth:recover-password', async (_e, payload) => {
        try {
            const result = await auth.recoverPassword(payload || {});
            return { ok: true, username: result.username };
        } catch (err) {
            return { ok: false, error: err.message };
        }
    });

    // ---- API 代理 ----
    handle('api:request', (event, spec) => apiProxy.request(event.sender, spec));
    handle('api:abort', (_e, id) => apiProxy.abort(String(id)));

    // ---- 偏好 ----
    handle('prefs:get', () => ({ prefs: prefs.get(), shortcutActive: currentShortcut() }));
    handle('prefs:set', (_e, patch) => {
        const requested = patch && typeof patch === 'object' ? patch : {};
        const cleanPatch = { ...requested };
        const proxyPatch = requested.proxy && typeof requested.proxy === 'object'
            ? { ...requested.proxy } : null;
        if (proxyPatch) {
            if (Object.prototype.hasOwnProperty.call(proxyPatch, 'password')) {
                const password = String(proxyPatch.password || '');
                const result = password ? proxyCredentials.save(password) : proxyCredentials.clear();
                if (!result.ok) return { ok: false, prefs: prefs.get(), shortcutActive: currentShortcut(), errors: { proxy: result.error } };
                proxyPatch.passwordSet = Boolean(password);
                delete proxyPatch.password;
            }
            if (proxyPatch.clearPassword) {
                proxyCredentials.clear();
                proxyPatch.passwordSet = false;
                delete proxyPatch.clearPassword;
            }
            cleanPatch.proxy = proxyPatch;
        }
        prefs.set(cleanPatch);
        const errors = applyPrefSideEffects(cleanPatch);
        const final = prefs.get();
        send('prefs:changed', final);
        return { ok: Object.keys(errors).length === 0, prefs: final, shortcutActive: currentShortcut(), errors };
    });

    // ---- 应用信息 / 日志 ----
    handle('app:info', () => ({
        version: app.getVersion(),
        electron: process.versions.electron,
        chrome: process.versions.chrome,
        platform: process.platform,
        arch: process.arch,
        packaged: app.isPackaged,
        userData: app.getPath('userData'),
        autoLaunchEnabled: isAutoLaunchEnabled(),
    }));
    handle('logs:read', (_e, kind) => {
        const file = kind === 'backend' ? backend.logPath : path.join(app.getPath('userData'), 'logs', 'shell.log');
        return { ok: true, path: file, ...readTail(file) };
    });
    handle('logs:reveal', (_e, kind) => {
        const file = kind === 'backend' ? backend.logPath : path.join(app.getPath('userData'), 'logs', 'shell.log');
        if (fs.existsSync(file)) shell.showItemInFolder(file);
        else shell.openPath(path.dirname(file));
        return { ok: true };
    });

    // ---- 原生能力 ----
    handle('notify:show', (_e, payload) => showNotification(payload, {
        prefs,
        isWindowFocused: () => Boolean(mainWindow && mainWindow.isFocused() && mainWindow.isVisible()),
        onActivate: activateFromNotification,
    }));
    handle('clipboard:writeText', (_event, text) => {
        if (typeof text !== 'string') return { ok: false, error: '剪贴板内容必须是文本' };
        clipboard.writeText(text);
        return { ok: true };
    });
    handle('chat:export', (_event, payload) => exportChat(mainWindow, payload));
    handle('file:preview', (_e, payload) => openInlinePreview(payload));
    handle('file:previewLocal', (_e, filePath) => {
        const file = resolveLocalFileInput(filePath);
        if (!file) return { ok: false, error: '文件不存在' };
        openLocalFile(file);
        return { ok: true, path: file };
    });
    handle('file:reveal', (_e, filePath) => revealLocalFile(filePath));
    handle('file:openSystem', (_e, filePath) => openLocalFileSystem(filePath));
    handle('file:openBrowser', (_e, filePath) => openLocalFileBrowser(filePath));
    handle('dialog:openFiles', (_e, options) => readPickedFiles(options));
    handle('dialog:openDirectory', (_e, defaultPath) => pickDirectory(defaultPath));
    // 应用内选择器 / 手动输入的选择记录（需求 §3.4 可审计）。只写 shell.log，不返回任何数据。
    handle('dialog:reportPick', (_e, entry) => {
        logDirectoryPick(entry);
        return { ok: true };
    });

    // ---- 工作空间文件索引（后台 worker 线程，持久化到 .gladosclaw/workspace-index.json） ----
    handle('workspace:search', (_e, p) => workspaceIndex.search(p && p.root, p && p.query, p && p.limit));
    handle('workspace:ensure', (_e, p) => workspaceIndex.ensure(p && p.root));
    handle('workspace:rebuild', (_e, p) => workspaceIndex.rebuild(p && p.root));
    handle('workspace:listDir', (_e, p) => workspaceIndex.listDir(p && p.root, p && p.relPath));
    handle('workspace:status', (_e, p) => workspaceIndex.status(p && p.root));
    handle('workspace:invalidate', (_e, p) => workspaceIndex.invalidate(p && p.root));
    handle('shell:openExternal', (_e, url) => {
        openExternalSafe(url);
        return { ok: true };
    });
    handle('app:quit', () => {
        quitApp();
        return { ok: true };
    });
    handle('renderer:ready', () => {
        if (currentView === 'index') setDeepLinkReady((parsed) => {
            if (parsed.kind === 'file') openExternalSafe(parsed.param);
            else send('deeplink', parsed);
        });
        return { ok: true };
    });

    // ---- 应用整体更新 ----
    handle('updater:state', () => updater.state);
    handle('updater:check', () => updater.check());
    handle('updater:download', () => updater.download());
    handle('updater:install', async () => {
        if (updater.state.status !== 'downloaded') return { ok: false, error: '尚未下载完成' };
        quitting = true;
        await stopBackendOnce();
        updater.install();
        return { ok: true };
    });

    // ---- 桌宠：角色窗口只允许窄操作，设置页使用独立管理通道 ----
    ipcMain.handle('pet:role', async (event, channel, args) => {
        if (!isTrustedPetSender(event)) return { ok: false, error: { code: 'FORBIDDEN', message: '当前桌宠窗口已过期，请从托盘隐藏后再显示桌宠' } };
        return pet.handleRoleRequest(pet.senderRole(event.sender), String(channel || ''), args);
    });
    ipcMain.handle('pet:approval', async (event, channel, args) => {
        const window = pet?.approvalWindow;
        const frame = event.senderFrame;
        let local = false;
        try { local = new URL(frame.url).protocol === 'file:' && require('url').fileURLToPath(frame.url) === path.join(__dirname, '..', 'renderer', 'pet-shell', 'approval.html'); } catch (_) { /* invalid frame */ }
        if (!window || window.isDestroyed() || event.sender !== window.webContents || !frame || frame !== event.sender.mainFrame || !local)
            return { ok: false, error: { code: 'FORBIDDEN', message: '审批窗口已失效' } };
        if (channel === 'state') return pet.approvalState();
        if (channel === 'resolve') return pet.resolveApproval(args);
        if (channel === 'diff') return pet.approvalDiff(args?.id);
        return { ok: false, error: { code: 'FORBIDDEN', message: '不允许的操作' } };
    });
    ipcMain.handle('pet:bubble-action', async (event, channel, args) => {
        const window = pet?.bubbleWindow;
        const frame = event.senderFrame;
        let local = false;
        try { local = require('url').fileURLToPath(frame.url) === path.join(__dirname, '..', 'renderer', 'pet-shell', 'bubble.html'); } catch (_) { /* invalid frame */ }
        if (!window || window.isDestroyed() || event.sender !== window.webContents || !frame || frame !== event.sender.mainFrame || !local) return { ok: false };
        if (channel === 'hover' && typeof args === 'boolean') { pet.setBubbleHovered(args); return { ok: true }; }
        if (channel === 'close') { pet.closeBubble(); return { ok: true }; }
        if (channel === 'open-link' && typeof args === 'string' && /^https?:\/\//i.test(args)) { openExternalSafe(args); return { ok: true }; }
        return { ok: false };
    });
    handle('pet:manage', (_event, channel, args) => pet.handleManagement(String(channel || ''), args));
}

// ==================== 启动流程 ====================

function lockDownSession() {
    // 渲染进程不需要任何浏览器权限（通知走主进程）
    session.defaultSession.setPermissionRequestHandler((_wc, _permission, callback) => callback(false));
    session.defaultSession.setPermissionCheckHandler(() => false);
}

async function onReady() {
    // 开发模式下 Electron 可执行文件名默认为 Electron；显式设置应用名，确保 macOS 菜单栏使用 GLaDOS。
    app.setName('GLaDOS');
    // 开发启动也显式使用应用图标；打包后的 Finder 图标仍由 electron-builder 写入。
    if (process.platform === 'darwin' && app.dock) app.dock.setIcon(APP_ICON);

    const userData = app.getPath('userData');
    prefs = new PrefsStore(userData);
    proxyCredentials = new ProxyCredentialStore(userData);
    backend = new BackendManager(userData, {
        getProxyConfig: () => {
            const proxy = prefs.get().proxy || {};
            return { ...proxy, password: proxyCredentials.read() };
        },
    });
    auth = new AuthManager(userData);
    updater = new UpdaterService(prefs);
    apiProxy = new ApiProxy({
        authHeaders: () => auth.authHeaders(),
        reauth: () => auth.reauth(),
        isAuthEnabled: () => auth.authEnabled !== false,
        onSessionExpired: handleSessionExpired,
    });
    pet = new PetController({ app, BrowserWindowClass: BrowserWindow, dialogApi: dialog, prefs, auth, apiProxy,
        mainWindow: () => mainWindow, userDataDir: userData, sendMain: send, resolveJavaPath });
    workspaceIndex = new WorkspaceIndex({
        onEvent: (payload) => {
            if (!payload || !mainWindow || mainWindow.isDestroyed()) return;
            send('workspace:index', payload);
        },
    });

    startHidden = wasLaunchedHidden();
    nativeTheme.themeSource = prefs.get().theme;
    nativeTheme.on('updated', applyTitleBarOverlay);
    lockDownSession();
    protocol.handle('glados-pet', (request) => pet ? pet.protocolResponse(request.url) : new Response('not ready', { status: 503 }));
    installApplicationMenu({
        Menu,
        platform: process.platform,
        onNewConversation: () => {
            showWindow();
            send('deeplink', { kind: 'command', param: 'new-chat' });
        },
        onOpenAssistant: () => {
            showWindow();
            send('menu:command', { command: 'open-assistant' });
        },
        onOpenHelp: () => {
            showWindow();
            send('menu:command', { command: 'open-help' });
        },
    });

    backend.on('state', (status) => {
        if (currentView === 'boot' && (status.state === 'stopped'
                || (status.state === 'starting' && previousBackendState !== 'starting'))) bootTransition.begin();
        previousBackendState = status.state;
        send('backend:state', { ...status, ownsProcess: backend.ownsProcess,
            startupId: currentView === 'boot' ? bootTransition.id : null });
    });
    updater.on('state', (state) => send('updater:state', state));

    registerIpc();
    pet.init();
    pet.on('changed', refreshTray);
    createWindow();
    loadView('boot');
    scheduleAutomaticUpdateCheck();

    registerShortcut(prefs.get().shortcut, toggleWindow);
    trayHandle = createTray({
        isVisible: () => Boolean(mainWindow && mainWindow.isVisible()),
        onShow: showWindow,
        onHide: hideWindow,
        onNewChat: () => {
            showWindow();
            send('deeplink', { kind: 'command', param: 'new-chat' });
        },
        // 桌宠菜单的状态与轻量级/重量级无关：统一走 pet.isPetRunning()。
        // 之前只看 petWindow，重量级（Shimeji 独立进程）永远显示为"隐藏"，
        // 点「显示桌宠」也只调 pet.show()，不会拉起进程。
        isPetVisible: () => Boolean(pet && pet.isPetRunning()),
        onShowPet: () => pet && pet.setPreferences({ desiredEnabled: true, visible: true }).then((result) => {
            if (result && result.ok === false) showWindow();
        }).catch(() => showWindow()),
        onHidePet: () => pet && pet.hide(),
        onPetSettings: () => { showWindow(); send('deeplink', { kind: 'command', param: 'pet-settings' }); },
        onQuit: quitApp,
    });

    app.on('activate', showWindow);

    // 先拉起后端（失败不阻塞窗口：启动页给出明确原因 + 重试入口，不白屏）
    try {
        const result = await backend.start();
        console.log('[backend] started, reused =', result.reused);
        await resolveInitialView();
    } catch (err) {
        console.error('[backend] start failed:', err.message);
        // 启动页通过 backend:state / backend:status 展示失败原因
    }
}

/** 决定启动加载哪个视图：有凭据→自动重登；认证未启用→直接进入；否则→登录页 */
async function resolveInitialView() {
    const startupId = bootTransition.id;
    const auto = await auth.autoLogin();
    if (auto.ok) {
        await enterAfterBoot('index', startupId);
        return;
    }
    const status = await auth.authStatus();
    if (status.authEnabled === false) {
        auth.markAuthDisabled(status.username);
        await enterAfterBoot('index', startupId);
    } else {
        await enterAfterBoot('login', startupId);
    }
}

async function enterAfterBoot(view, startupId = bootTransition.id) {
    const finished = await bootTransition.wait(startupId);
    if (finished && currentView === 'boot' && startupId === bootTransition.id
            && mainWindow && backend.status.state === 'running') loadView(view);
}

/** 会话过期且无法静默续登：回登录页（并发请求只处理一次） */
function handleSessionExpired() {
    if (handlingExpiry || currentView !== 'index') return;
    handlingExpiry = true;
    auth.token = null;
    auth.authEnabled = null;
    loadView('login', { expired: '1' });
    setTimeout(() => { handlingExpiry = false; }, 2000);
}

// ==================== 退出 ====================

async function stopBackendOnce() {
    if (backendStopped) return;
    backendStopped = true;
    if (pet) await pet.shutdown().catch(() => {});
    if (apiProxy) apiProxy.abortAll();
    if (workspaceIndex) { workspaceIndex.dispose(); workspaceIndex = null; }
    if (backend) {
        try { await backend.stop(); } catch (_) { /* ignore */ }
    }
}

/** 真正退出：停 sidecar（仅自己拉起的）后 app.quit */
async function quitApp() {
    quitting = true;
    await stopBackendOnce();
    app.quit();
}

// Cmd+Q / 系统关机 等绕过 quitApp 的退出路径：先挂起退出，停完后端再继续，避免孤儿 Java 进程
app.on('before-quit', (event) => {
    quitting = true;
    unregisterAll();
    if (!backendStopped && backend) {
        event.preventDefault();
        stopBackendOnce().finally(() => app.quit());
    }
});

app.on('window-all-closed', () => {
    // 窗口关闭由 close 事件处理（托盘常驻或退出），这里不自动退出
});

