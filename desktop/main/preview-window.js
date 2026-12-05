// 文件预览窗口的跨平台窗口策略。
// macOS 全屏窗口不适合作为 BrowserWindow 子窗口，否则预览可能进入无标题栏的窗口层级，
// 关闭预览后主窗口也可能没有重新取得焦点。

function usableWindow(window) {
    return Boolean(window && typeof window.isDestroyed === 'function' && !window.isDestroyed());
}

function captureOwnerState(ownerWindow) {
    if (!usableWindow(ownerWindow)) return { visible: false, fullScreen: false };
    return {
        visible: typeof ownerWindow.isVisible === 'function' && ownerWindow.isVisible(),
        fullScreen: typeof ownerWindow.isFullScreen === 'function' && ownerWindow.isFullScreen(),
    };
}

function previewWindowOptions({ ownerWindow, platform, icon, title, backgroundColor, webPreferences }) {
    const ownerIsFullScreen = platform === 'darwin'
        && usableWindow(ownerWindow)
        && typeof ownerWindow.isFullScreen === 'function'
        && ownerWindow.isFullScreen();

    const options = {
        width: 1120,
        height: 760,
        minWidth: 640,
        minHeight: 420,
        title,
        icon,
        show: false,
        autoHideMenuBar: true,
        // 预览窗口必须保留系统窗口控制按钮，尤其是 macOS 的红/黄/绿按钮。
        frame: true,
        resizable: true,
        minimizable: true,
        maximizable: true,
        closable: true,
        fullscreenable: false,
        backgroundColor,
        webPreferences,
    };

    if (platform === 'darwin') {
        options.titleBarStyle = 'default';
        // 全屏主窗口的子窗口在 macOS 上可能进入异常的无标题栏层级。
        if (ownerIsFullScreen) {
            options.parent = undefined;
        } else if (usableWindow(ownerWindow)) {
            options.parent = ownerWindow;
        }
    } else if (usableWindow(ownerWindow)) {
        options.parent = ownerWindow;
    }

    return { options, ownerIsFullScreen };
}

function preparePreviewWindow(previewWindow, { platform, ownerIsFullScreen }) {
    if (!usableWindow(previewWindow) || platform !== 'darwin' || !ownerIsFullScreen) return;
    // 确保预览窗口能出现在主窗口的全屏 Space 中，同时仍是独立的标准窗口。
    try {
        if (typeof previewWindow.setParentWindow === 'function') previewWindow.setParentWindow(null);
    } catch (_) { /* 已创建的窗口可能不允许在当前状态解除父窗口 */ }
    try {
        // 跳过 Electron 默认的进程类型切换，避免预览关闭后菜单栏覆盖全屏内容。
        previewWindow.setVisibleOnAllWorkspaces(true, {
            visibleOnFullScreen: true,
            skipTransformProcessType: true,
        });
    } catch (_) {
        try { previewWindow.setVisibleOnAllWorkspaces(true); } catch (_) { /* 平台不支持 */ }
    }
}

function releasePreviewWindow(previewWindow, { platform, ownerIsFullScreen }) {
    if (!usableWindow(previewWindow) || platform !== 'darwin' || !ownerIsFullScreen) return;
    try {
        previewWindow.setVisibleOnAllWorkspaces(false, { skipTransformProcessType: true });
    } catch (_) { /* 关闭竞态或平台不支持 */ }
}

function focusOwnerWindow(ownerWindow) {
    if (!usableWindow(ownerWindow)) return;
    if (typeof ownerWindow.isMinimized === 'function' && ownerWindow.isMinimized()) ownerWindow.restore();
    if (typeof ownerWindow.isVisible === 'function' && !ownerWindow.isVisible()) ownerWindow.show();
    if (typeof ownerWindow.focus === 'function') ownerWindow.focus();
    // 通知渲染进程重新进入聚焦态，帮助 Chromium 在 macOS 全屏空间中恢复绘制。
    if (ownerWindow.webContents && !ownerWindow.webContents.isDestroyed()) {
        if (typeof ownerWindow.webContents.invalidate === 'function') ownerWindow.webContents.invalidate();
        ownerWindow.webContents.send('window:focus', true);
    }
}

function restoreOwnerWindow(ownerWindow, state) {
    if (!usableWindow(ownerWindow) || !state || (!state.visible && !state.fullScreen)) return;
    try {
        const needsFullscreen = state.fullScreen
            && typeof ownerWindow.isFullScreen === 'function'
            && !ownerWindow.isFullScreen()
            && typeof ownerWindow.setFullScreen === 'function';
        if (!needsFullscreen) {
            focusOwnerWindow(ownerWindow);
            return;
        }

        // macOS 全屏切换是异步的。等待 enter-full-screen 后再聚焦，避免留下“全屏尺寸 + 菜单栏覆盖”的中间状态。
        let finished = false;
        const finish = () => {
            if (finished) return;
            finished = true;
            focusOwnerWindow(ownerWindow);
        };
        if (typeof ownerWindow.once === 'function') ownerWindow.once('enter-full-screen', finish);
        ownerWindow.setFullScreen(true);
        const fallback = setTimeout(finish, 600);
        if (fallback && typeof fallback.unref === 'function') fallback.unref();
    } catch (_) {
        // 关闭窗口竞态下，恢复主窗口失败不应影响预览窗口的关闭。
    }
}

module.exports = {
    captureOwnerState,
    previewWindowOptions,
    preparePreviewWindow,
    releasePreviewWindow,
    restoreOwnerWindow,
};
