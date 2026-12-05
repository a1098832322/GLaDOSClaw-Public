const fs = require('fs');
const path = require('path');
const crypto = require('crypto');

const DEFAULT_PREFERENCES = Object.freeze({
    schemaVersion: 1,
    desiredEnabled: false,
    visible: true,
    alwaysOnTop: true,
    scale: 1,
    reduceMotion: 'system',
    idleVariation: true,
    autoCheckDlcUpdates: false,
    replyBubbles: true,
    binding: null,
    placement: null,
    // 桌宠引擎档位：light = 现有 sprite2d 引擎包；heavy = Shimeji 独立进程
    mode: 'light',
    heavy: Object.freeze({
        role: '',
        behavior: 'auto',
        autoRestart: true,
        bridgeEnabled: true,
    }),
});

function clone(value) {
    return JSON.parse(JSON.stringify(value));
}

function accountKey(username) {
    return crypto.createHash('sha256').update(String(username || 'anonymous')).digest('hex').slice(0, 32);
}

class PetStore {
    constructor(userDataDir) {
        this.root = path.join(userDataDir, 'dlc', 'pet');
        this.stateDir = path.join(this.root, 'state');
        this.petDir = path.join(userDataDir, 'pet');
        this.accountsDir = path.join(this.petDir, 'accounts');
        this.overridesDir = path.join(this.petDir, 'overrides');
        this.ensureDirs();
    }

    ensureDirs() {
        for (const dir of [this.root, this.stateDir, this.accountsDir, this.overridesDir,
            path.join(this.root, 'engines'), path.join(this.root, 'skins'), path.join(this.root, 'action-packs'),
            path.join(this.root, 'staging'), path.join(this.petDir, 'logs'), this.shimejiEngineDir(), this.shimejiImgDir()]) fs.mkdirSync(dir, { recursive: true });
    }

    /**
     * 重量级桌宠（Shimeji）运行根目录。
     *
     * Shimeji 以相对路径读取 conf/ 与 img/，所以运行根必须同时包含：
     *   shimeji.jar + conf/ + img/<角色>/
     * 这三者分别来自「引擎包」（jar + conf）与「皮肤包」（img/<角色>）。
     */
    shimejiDir() {
        return path.join(this.root, 'shimeji');
    }

    /**
     * 引擎包安装目录。
     *
     * Shimeji 用相对路径同时读取 conf/ 与 img/，两者必须位于同一个 cwd，
     * 所以引擎（jar + conf）直接装在运行根，皮肤装在根下的 img/<角色>/。
     */
    shimejiEngineDir() {
        return this.shimejiDir();
    }

    /** 皮肤目录：Shimeji 按 img/<角色>/ 识别形象。 */
    shimejiImgDir() {
        return path.join(this.shimejiDir(), 'img');
    }

    /** 清空整份重量级资源（引擎 + 全部皮肤）。 */
    clearShimeji() {
        fs.rmSync(this.shimejiDir(), { recursive: true, force: true });
        fs.mkdirSync(this.shimejiImgDir(), { recursive: true });
    }

    /** 清空引擎包（jar + conf），保留已安装皮肤。 */
    clearShimejiEngine() {
        const dir = this.shimejiDir();
        fs.rmSync(path.join(dir, 'conf'), { recursive: true, force: true });
        try {
            for (const item of fs.readdirSync(dir)) {
                if (/\.jar$/i.test(item)) fs.rmSync(path.join(dir, item), { force: true });
            }
        } catch (_) { /* 目录不存在时忽略 */ }
    }

    readJson(file, fallback) {
        try { return JSON.parse(fs.readFileSync(file, 'utf8')); }
        catch (_) { return clone(fallback); }
    }

    writeJson(file, value) {
        fs.mkdirSync(path.dirname(file), { recursive: true });
        const tmp = `${file}.${process.pid}.${Date.now()}.tmp`;
        fs.writeFileSync(tmp, JSON.stringify(value, null, 2), { encoding: 'utf8', mode: 0o600 });
        fs.renameSync(tmp, file);
    }

    preferences() {
        const stored = this.readJson(path.join(this.petDir, 'preferences.json'), {});
        const defaults = clone(DEFAULT_PREFERENCES);
        const merged = { ...defaults, ...stored };
        // heavy 是嵌套对象，浅合并会丢掉新版本新增的默认字段。
        merged.heavy = { ...defaults.heavy, ...(stored && typeof stored.heavy === 'object' && stored.heavy ? stored.heavy : {}) };
        return merged;
    }

    savePreferences(patch) {
        const incoming = clone(patch || {});
        const next = { ...this.preferences(), ...incoming };
        if (incoming.heavy && typeof incoming.heavy === 'object') {
            next.heavy = { ...this.preferences().heavy, ...incoming.heavy };
        }
        this.writeJson(path.join(this.petDir, 'preferences.json'), next);
        return next;
    }

    installed() {
        return this.readJson(path.join(this.stateDir, 'installed.json'), { engines: {}, skins: {}, actionPacks: {}, active: {} });
    }

    saveInstalled(value) {
        this.writeJson(path.join(this.stateDir, 'installed.json'), value);
        return clone(value);
    }

    transactions() {
        return this.readJson(path.join(this.stateDir, 'transactions.json'), {});
    }

    saveTransactions(value) {
        this.writeJson(path.join(this.stateDir, 'transactions.json'), value);
        return clone(value);
    }

    binding(username) {
        const file = path.join(this.accountsDir, accountKey(username), 'binding.json');
        return this.readJson(file, { schemaVersion: 1, usernameKey: accountKey(username), sessionId: '', displayName: '桌宠' });
    }

    saveBinding(username, value) {
        const safe = { schemaVersion: 1, usernameKey: accountKey(username), sessionId: String(value.sessionId || ''), displayName: String(value.displayName || '桌宠').slice(0, 80) };
        this.writeJson(path.join(this.accountsDir, accountKey(username), 'binding.json'), safe);
        return safe;
    }

    override(skinId) {
        return this.readJson(path.join(this.overridesDir, `${skinId}.json`), {
            schemaVersion: 1, skinId, aliases: {}, enabledActions: {}, automaticWeights: {}, manualOrder: [], speedOverrides: {}, semanticMappings: {},
        });
    }

    saveOverride(skinId, value) {
        const next = { ...this.override(skinId), ...clone(value || {}), schemaVersion: 1, skinId };
        this.writeJson(path.join(this.overridesDir, `${skinId}.json`), next);
        return next;
    }

    packagePath(kind, id, version) {
        const folder = kind === 'engine' ? 'engines' : kind === 'skin' ? 'skins' : 'action-packs';
        return path.join(this.root, folder, id, version);
    }
}

module.exports = { PetStore, DEFAULT_PREFERENCES, accountKey };
