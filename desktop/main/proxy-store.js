// GLaDOS Desktop - 代理认证凭据存储
// 代理密码只进入系统安全存储，不写入 preferences.json、命令行或后端日志。

const { safeStorage } = require('electron');
const fs = require('fs');
const path = require('path');

class ProxyCredentialStore {
    constructor(userDataDir) {
        this.file = path.join(userDataDir, 'proxy-credentials.bin');
    }

    canStore() {
        try {
            if (!safeStorage.isEncryptionAvailable()) return false;
            if (process.platform === 'linux' && typeof safeStorage.getSelectedStorageBackend === 'function') {
                return safeStorage.getSelectedStorageBackend() !== 'basic_text';
            }
            return true;
        } catch (_) {
            return false;
        }
    }

    save(password) {
        const value = String(password == null ? '' : password);
        if (!value) return this.clear();
        if (!this.canStore()) return { ok: false, error: '系统安全存储不可用，无法保存代理密码。' };
        try {
            fs.mkdirSync(path.dirname(this.file), { recursive: true });
            fs.writeFileSync(this.file, safeStorage.encryptString(value), { mode: 0o600 });
            try { fs.chmodSync(this.file, 0o600); } catch (_) { /* Windows 无此权限模型 */ }
            return { ok: true };
        } catch (err) {
            return { ok: false, error: '保存代理密码失败：' + (err.message || err) };
        }
    }

    read() {
        try {
            if (!fs.existsSync(this.file) || !this.canStore()) return '';
            return safeStorage.decryptString(fs.readFileSync(this.file));
        } catch (_) {
            return '';
        }
    }

    clear() {
        try { if (fs.existsSync(this.file)) fs.unlinkSync(this.file); } catch (_) { /* ignore */ }
        return { ok: true };
    }
}

module.exports = { ProxyCredentialStore };
