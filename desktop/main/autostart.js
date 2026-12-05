// GLaDOS Desktop - 开机自启（DSK-15，默认关）
//
// macOS / Windows：app.setLoginItemSettings；Linux：写 ~/.config/autostart/*.desktop。
// 自启时带 --hidden，启动后直接进托盘不弹窗。开发模式（electron .）不注册，避免登记一个无效入口。

const { app } = require('electron');
const fs = require('fs');
const os = require('os');
const path = require('path');

const HIDDEN_ARG = '--hidden';
const DESKTOP_FILE = path.join(os.homedir(), '.config', 'autostart', 'glados-desktop.desktop');

function wasLaunchedHidden() {
    if (process.argv.includes(HIDDEN_ARG)) return true;
    try {
        return app.getLoginItemSettings().wasOpenedAtLogin === true;
    } catch (_) {
        return false;
    }
}

function isAutoLaunchEnabled() {
    if (process.platform === 'linux') return fs.existsSync(DESKTOP_FILE);
    try {
        return app.getLoginItemSettings().openAtLogin === true;
    } catch (_) {
        return false;
    }
}

/** @returns {{ ok: boolean, error?: string }} */
function setAutoLaunch(enabled) {
    if (!app.isPackaged) {
        return { ok: false, error: '开发模式不支持开机自启（安装包版本可用）' };
    }
    try {
        if (process.platform === 'linux') {
            if (enabled) {
                fs.mkdirSync(path.dirname(DESKTOP_FILE), { recursive: true });
                const exec = process.env.APPIMAGE || process.execPath;
                fs.writeFileSync(DESKTOP_FILE, [
                    '[Desktop Entry]', 'Type=Application', 'Name=GLaDOS',
                    `Exec="${exec}" ${HIDDEN_ARG}`, 'X-GNOME-Autostart-enabled=true', '',
                ].join('\n'));
            } else if (fs.existsSync(DESKTOP_FILE)) {
                fs.unlinkSync(DESKTOP_FILE);
            }
        } else {
            app.setLoginItemSettings({ openAtLogin: enabled, args: [HIDDEN_ARG] });
        }
        return { ok: true };
    } catch (err) {
        return { ok: false, error: err.message };
    }
}

module.exports = { setAutoLaunch, isAutoLaunchEnabled, wasLaunchedHidden, HIDDEN_ARG };
