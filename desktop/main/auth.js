// GLaDOS Desktop - Bearer 登录 + 记住我（DSK-25）
//
// 安全边界：
//   - token 只存在主进程内存（this.token），绝不暴露给渲染进程
//   - 「记住我」= safeStorage 加密存 username+password，启动自动重登（方案 B）
//   - 后端会话是内存态（进程重启即失效），所以不存 token，只存凭据重登
//   - safeStorage 不可用（或 Linux 退化为 basic_text 弱后端）时拒绝「记住我」，绝不落明文（D2/§11）
//   - 自动重登只尝试 1 次；仅「凭据失效」清理凭据，后端暂不可达则保留（防登录爆破误伤，§7）
//   - 会话过期（后端 401）由 reauth() 用已记住的凭据静默续登，失败才回登录页

const { safeStorage } = require('electron');
const fs = require('fs');
const path = require('path');
const { EventEmitter } = require('events');
const { getGateway } = require('./gateway');

const CRED_FILE = 'credentials.bin';

class AuthManager extends EventEmitter {
    /**
     * @param {string} userDataDir Electron userData 目录（存放加密凭据）
     */
    constructor(userDataDir) {
        super();
        this.userDataDir = userDataDir;
        this.token = null;
        this.username = null;
        this.role = '';
        this.authEnabled = null; // null=未知 / true=启用 / false=未启用
        this._reauthPromise = null;
        this.credPath = path.join(userDataDir, CRED_FILE);
    }

    get baseUrl() {
        return getGateway().baseUrl;
    }

    /** 当前平台能否安全加密保存凭据（决定登录页「记住我」是否可用） */
    canRemember() {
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

    /** 认证未启用时无需 token 也视为已登录；启用时必须有 token */
    get isLoggedIn() {
        return this.authEnabled === false || Boolean(this.token);
    }

    /** 探测后端认证状态（决定启动时走登录页还是直接进入） */
    async authStatus() {
        try {
            const res = await fetch(`${this.baseUrl}/api/auth/check`);
            const data = await res.json().catch(() => ({}));
            return {
                authenticated: data.authenticated === true,
                authEnabled: data.authEnabled !== false,
                username: data.username || '',
            };
        } catch (_) {
            // 后端不可达时按「认证启用」处理，走登录页，登录时再报连接错误
            return { authenticated: false, authEnabled: true, username: '' };
        }
    }

    /**
     * Bearer 登录。
     * @returns {Promise<{ ok: true, username: string, role: string, authEnabled: boolean }>}
     * @throws {Error} 登录失败（凭据错误 / 429 / 后端不可达）
     */
    async login(username, password, remember) {
        username = String(username || '').trim();
        if (!username || !password) {
            throw new Error('请输入用户名和密码');
        }
        let res;
        try {
            res = await fetch(`${this.baseUrl}/api/auth/login`, {
                method: 'POST',
                headers: { 'Content-Type': 'application/json', 'X-Auth-Mode': 'bearer' },
                body: JSON.stringify({ username, password }),
            });
        } catch (_) {
            const err = new Error('无法连接后端服务，请确认服务已启动');
            err.isConnectionError = true;
            throw err;
        }
        const data = await res.json().catch(() => ({}));
        if (!res.ok || data.success !== true) {
            const err = new Error(data.error || data.message || `登录失败（HTTP ${res.status}）`);
            err.status = res.status;
            throw err;
        }
        this.token = data.token || null;
        this.username = username;
        this.role = typeof data.role === 'string' ? data.role : '';
        // 认证未启用时后端返回 success=true 但不带 token
        this.authEnabled = Boolean(data.token);
        if (remember) this._saveCredentials(username, password);
        else this._clearCredentials();
        this.emit('state', { loggedIn: true, username });
        return { ok: true, username, role: this.role, authEnabled: this.authEnabled };
    }

    /** 启动自动重登：有凭据则试一次，失败即回登录页（只试 1 次，防爆破） */
    async autoLogin() {
        const creds = this._readCredentials();
        if (!creds) return { ok: false, reason: 'no-credentials' };
        try {
            const result = await this.login(creds.username, creds.password, true);
            return { ok: true, username: result.username };
        } catch (err) {
            // 仅「凭据失效」（401/403）清理凭据；后端未起、429 限流等暂时性失败保留，下次启动重试。
            if (err.status === 401 || err.status === 403) this._clearCredentials();
            return {
                ok: false,
                reason: err.isConnectionError ? 'backend-unreachable' : 'login-failed',
                error: err.message,
            };
        }
    }

    /**
     * 会话过期后的静默续登：用已记住的凭据换新 token。并发调用共享同一次请求（避免触发登录爆破限流）。
     * @returns {Promise<boolean>} 是否续登成功
     */
    reauth() {
        if (!this._reauthPromise) {
            this._reauthPromise = this.autoLogin()
                .then((r) => r.ok === true)
                .finally(() => { this._reauthPromise = null; });
        }
        return this._reauthPromise;
    }

    /** 认证未启用（开发环境）：标记为已登录，跳过登录页直接进入 */
    markAuthDisabled(username) {
        this.authEnabled = false;
        this.username = username || 'owner';
        this.role = '';
        this.token = null;
        this.emit('state', { loggedIn: true, username: this.username });
    }

    /**
     * 忘记密码：用一次性恢复码重设本机账号密码。
     *
     * <p>只走主进程：恢复码与新密码不进渲染器的通用请求链路。成功后后端已撤销该账号
     * 全部会话，本地 token 与「记住我」凭据都必须一起清掉，避免旧密码自动重登。</p>
     *
     * @returns {Promise<{ ok: true, username: string }>}
     * @throws {Error} 恢复失败（恢复码错误 / 限流 / 后端不可达）
     */
    async recoverPassword({ username, recoveryCode, newPassword } = {}) {
        const name = String(username || '').trim();
        const code = String(recoveryCode || '').trim();
        if (!name || !code || !newPassword) throw new Error('请填写用户名、恢复码和新密码');
        let res;
        try {
            res = await fetch(`${this.baseUrl}/api/auth/password/recovery`, {
                method: 'POST',
                headers: { 'Content-Type': 'application/json' },
                body: JSON.stringify({ username: name, recoveryCode: code, newPassword }),
            });
        } catch (_) {
            const err = new Error('无法连接后端服务，请确认服务已启动');
            err.isConnectionError = true;
            throw err;
        }
        const data = await res.json().catch(() => ({}));
        if (!res.ok) {
            const err = new Error(data.error || `重置失败（HTTP ${res.status}）`);
            err.status = res.status;
            throw err;
        }
        this.token = null;
        this.username = null;
        this.role = '';
        this.authEnabled = null;
        this._clearCredentials();
        this.emit('state', { loggedIn: false });
        return { ok: true, username: name };
    }

    async logout() {
        // 尽力撤销后端会话（后端为内存态，进程重启本就失效）；本地一律清理
        if (this.token) {
            try {
                await fetch(`${this.baseUrl}/api/auth/logout`, {
                    method: 'DELETE',
                    headers: { Authorization: `Bearer ${this.token}` },
                });
            } catch (_) { /* ignore */ }
        }
        this.token = null;
        this.username = null;
        this.role = '';
        this.authEnabled = null;
        this._clearCredentials();
        this.emit('state', { loggedIn: false });
        return { ok: true };
    }

    /** 为请求附加 Bearer 头（仅主进程内部使用，绝不下发 token 原文给渲染进程） */
    authHeaders() {
        return this.token ? { Authorization: `Bearer ${this.token}` } : {};
    }

    _saveCredentials(username, password) {
        if (!this.canRemember()) {
            console.warn('[auth] 系统密钥存储不可用，已拒绝保存凭据（不落明文）');
            this._clearCredentials();
            return;
        }
        try {
            const encrypted = safeStorage.encryptString(JSON.stringify({ username, password }));
            fs.writeFileSync(this.credPath, encrypted, { mode: 0o600 });
        } catch (err) {
            console.error('[auth] 保存凭据失败:', err.message);
        }
    }

    _readCredentials() {
        try {
            if (!fs.existsSync(this.credPath)) return null;
            if (!this.canRemember()) {
                this._clearCredentials();
                return null;
            }
            const parsed = JSON.parse(safeStorage.decryptString(fs.readFileSync(this.credPath)));
            if (parsed && parsed.username && parsed.password) return parsed;
            return null;
        } catch (err) {
            console.error('[auth] 读取凭据失败（将清理）:', err.message);
            this._clearCredentials();
            return null;
        }
    }

    _clearCredentials() {
        try {
            if (fs.existsSync(this.credPath)) fs.unlinkSync(this.credPath);
        } catch (_) { /* ignore */ }
    }
}

module.exports = { AuthManager };
