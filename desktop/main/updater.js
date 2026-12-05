// GLaDOS Desktop - 应用整体更新
//
// electron-updater 更新整个应用：Electron 界面、resources/backend/glados-claw.jar 与随包 Java 运行时。
// 桌面界面不再提供 Gateway /api/update 的独立后端升级入口。
// 更新源优先级：偏好 updateServerUrl > 打包时 electron-builder publish 配置（app-update.yml）。

const { app } = require('electron');
const { EventEmitter } = require('events');
const fs = require('node:fs');
const path = require('node:path');

class UpdaterService extends EventEmitter {
    /** @param {import('./prefs').PrefsStore} prefs */
    constructor(prefs) {
        super();
        this.prefs = prefs;
        this.updater = null;
        this.state = { status: 'idle', current: app.getVersion() };
    }

    _set(patch) {
        this.state = { current: app.getVersion(), ...patch };
        this.emit('state', this.state);
    }

    _releaseNotes(value) {
        const normalize = (item) => {
            if (typeof item === 'string') return item.trim();
            if (!item || typeof item !== 'object') return '';
            const note = typeof item.note === 'string' ? item.note
                : typeof item.notes === 'string' ? item.notes : '';
            const version = typeof item.version === 'string' && item.version.trim()
                ? `v${item.version.trim()}\n` : '';
            return (version + note.trim()).trim();
        };
        const text = Array.isArray(value) ? value.map(normalize).filter(Boolean).join('\n\n') : normalize(value);
        return text.slice(0, 20000);
    }

    _ensure() {
        if (this.updater) return this.updater;
        if (!app.isPackaged) {
            this._set({ status: 'unavailable', message: '开发模式不检查应用更新，请使用安装版验证更新流程' });
            return null;
        }
        let autoUpdater;
        try {
            ({ autoUpdater } = require('electron-updater'));
        } catch (err) {
            this._set({ status: 'unavailable', message: '更新组件不可用：' + err.message });
            return null;
        }
        autoUpdater.autoDownload = false;
        // 只通过明确的「重启并安装」安装，普通退出不自动应用。
        autoUpdater.autoInstallOnAppQuit = false;
        autoUpdater.logger = console;
        const url = this.prefs.get().updateServerUrl;
        if (url) autoUpdater.setFeedURL({ provider: 'generic', url });
        else {
            const bundledConfig = typeof process.resourcesPath === 'string'
                ? path.join(process.resourcesPath, 'app-update.yml') : null;
            if (!bundledConfig || !fs.existsSync(bundledConfig)) {
                this._set({
                    status: 'unavailable',
                    message: '未配置应用更新源，请在「关于 → 应用更新」填写更新服务器地址，或使用带内置更新地址的安装包',
                });
                return null;
            }
        }
        autoUpdater.on('checking-for-update', () => this._set({ status: 'checking' }));
        autoUpdater.on('update-available', (info) => this._set({
            status: 'available', version: info.version, releaseNotes: this._releaseNotes(info.releaseNotes),
        }));
        autoUpdater.on('update-not-available', () => this._set({ status: 'not-available' }));
        autoUpdater.on('download-progress', (p) => this._set({
            status: 'downloading', version: this.state.version, releaseNotes: this.state.releaseNotes,
            progress: Math.round(p.percent || 0),
        }));
        autoUpdater.on('update-downloaded', (info) => this._set({
            status: 'downloaded', version: info.version,
            releaseNotes: this._releaseNotes(info.releaseNotes) || this.state.releaseNotes,
        }));
        autoUpdater.on('error', (err) => this._set({ status: 'error', message: err && err.message ? err.message : String(err) }));
        this.updater = autoUpdater;
        return autoUpdater;
    }

    /** 偏好里的更新服务器变更后，丢弃实例让下次检查重新绑定 */
    reset() {
        this.updater = null;
    }

    async check() {
        const u = this._ensure();
        if (!u) return this.state;
        try {
            await u.checkForUpdates();
        } catch (err) {
            this._set({ status: 'error', message: err.message });
        }
        return this.state;
    }

    async download() {
        const u = this._ensure();
        if (!u || this.state.status !== 'available') return this.state;
        try {
            await u.downloadUpdate();
        } catch (err) {
            this._set({ status: 'error', message: err.message });
        }
        return this.state;
    }

    /** 安装前由调用方确保后端已停止 */
    install() {
        if (this.updater && this.state.status === 'downloaded') this.updater.quitAndInstall();
    }
}

module.exports = { UpdaterService };
