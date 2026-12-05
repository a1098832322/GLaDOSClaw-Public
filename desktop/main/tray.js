// GLaDOS Desktop - 系统托盘（DSK-10/24）
//
// 右键菜单：显示/隐藏、新建对话、退出。macOS 使用 Template 图标以适配明暗菜单栏。
// Windows / Linux 的彩色 tray*.png 使用橙色外圈与白色内部图案。

const { Tray, Menu, nativeImage } = require('electron');
const path = require('path');

function loadTrayImage() {
    const dir = path.join(__dirname, '..', 'resources', 'icons');
    const isMac = process.platform === 'darwin';
    const base = path.join(dir, isMac ? 'trayTemplate.png' : 'tray.png');
    const retina = path.join(dir, isMac ? 'trayTemplate@2x.png' : 'tray@2x.png');
    let image = nativeImage.createFromPath(base);
    if (image.isEmpty()) return nativeImage.createEmpty();
    const retinaImage = nativeImage.createFromPath(retina);
    if (!retinaImage.isEmpty()) {
        image.addRepresentation({ scaleFactor: 2.0, buffer: retinaImage.toPNG() });
    }
    if (isMac) image.setTemplateImage(true);
    return image;
}

/**
 * @param {{ isVisible: () => boolean, onShow: () => void, onHide: () => void,
 *           onNewChat: () => void, onQuit: () => void, isPetVisible?: () => boolean,
 *           onShowPet?: () => void, onHidePet?: () => void, onPetSettings?: () => void }} handlers
 * @returns {{ tray: Tray, refresh: () => void }}
 */
function createTray(handlers) {
    const tray = new Tray(loadTrayImage());
    tray.setToolTip('GLaDOS');

    const refresh = () => {
        const visible = handlers.isVisible();
        tray.setContextMenu(Menu.buildFromTemplate([
            visible
                ? { label: '隐藏主窗口', click: () => handlers.onHide() }
                : { label: '显示主窗口', click: () => handlers.onShow() },
            { label: '新建对话', click: () => handlers.onNewChat() },
            ...(handlers.onShowPet && handlers.onHidePet ? [
                { type: 'separator' },
                { label: handlers.isPetVisible && handlers.isPetVisible() ? '隐藏桌宠' : '显示桌宠', click: () => {
                    if (handlers.isPetVisible && handlers.isPetVisible()) handlers.onHidePet(); else handlers.onShowPet();
                } },
                ...(handlers.onPetSettings ? [{ label: '桌宠设置', click: () => handlers.onPetSettings() }] : []),
            ] : []),
            { type: 'separator' },
            { label: '退出 GLaDOS', click: () => handlers.onQuit() },
        ]));
    };
    refresh();

    // Windows / Linux：单击托盘图标恢复窗口；macOS 单击弹出菜单，不拦截
    if (process.platform !== 'darwin') {
        tray.on('click', () => handlers.onShow());
    }
    return { tray, refresh };
}

module.exports = { createTray };
