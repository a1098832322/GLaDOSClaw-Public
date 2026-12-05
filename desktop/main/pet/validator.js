const fs = require('fs');
const path = require('path');
const semver = require('semver');

const ID_RE = /^[a-z0-9][a-z0-9-]{0,63}$/;
const ACTION_RE = /^[a-z][a-z0-9_-]{0,63}$/;
const RESERVED_KEYS = new Set(['__proto__', 'constructor', 'prototype']);
const { SEMANTICS } = require('./activity');
const SKIN_KEYS = new Set([
    'schemaVersion', 'kind', 'id', 'version', 'displayName', 'author', 'license', 'licenseFile',
    'description', 'preview', 'renderer', 'engineRange', 'atlases', 'actions', 'mappings',
    'presentation', 'defaults',
]);
const PACK_KEYS = new Set([
    'schemaVersion', 'kind', 'id', 'version', 'displayName', 'author', 'license', 'licenseFile',
    'description', 'targetSkinId', 'targetSkinRange', 'engineRange', 'atlases', 'actions',
]);
const MAX_IMAGE_EDGE = 8192;
const MAX_RGBA_BYTES = 128 * 1024 * 1024;

function issue(field, message) {
    const error = new Error(`${field}: ${message}`);
    error.code = 'PACKAGE_INVALID';
    error.field = field;
    return error;
}

function text(value, field, max, required = false) {
    if (typeof value !== 'string' || (required && !value.trim())) throw issue(field, '必须是非空字符串');
    if (value.length > max || /[\u0000-\u001f\u007f]/.test(value)) throw issue(field, '长度或控制字符不符合限制');
    return value;
}

function checkUnknown(value, allowed, field) {
    for (const key of Object.keys(value || {})) {
        if (!allowed.has(key) || RESERVED_KEYS.has(key)) throw issue(`${field}.${key}`, '未知字段');
    }
}

function validateAction(action, name, atlases) {
    if (!action || typeof action !== 'object' || Array.isArray(action)) throw issue(`actions.${name}`, '必须是对象');
    const allowed = new Set(['atlas', 'frames', 'durationsMs', 'loop', 'fallback', 'anchor', 'mirror']);
    checkUnknown(action, allowed, `actions.${name}`);
    if (!ACTION_RE.test(name) || RESERVED_KEYS.has(name)) throw issue(`actions.${name}`, '动作键无效');
    if (typeof action.atlas !== 'string' || !atlases[action.atlas]) throw issue(`actions.${name}.atlas`, '引用的图集不存在');
    if (!Array.isArray(action.frames) || action.frames.length < 1 || action.frames.length > 256) throw issue(`actions.${name}.frames`, '帧数必须为1-256');
    if (!Array.isArray(action.durationsMs) || action.durationsMs.length !== action.frames.length) throw issue(`actions.${name}.durationsMs`, '必须与frames等长');
    const atlas = atlases[action.atlas];
    const frameCount = atlas.columns * atlas.rows;
    action.frames.forEach((frame, index) => {
        if (!Number.isInteger(frame) || frame < 0 || frame >= frameCount) throw issue(`actions.${name}.frames[${index}]`, '帧索引越界');
    });
    action.durationsMs.forEach((duration, index) => {
        if (!Number.isInteger(duration) || duration < 16 || duration > 60000) throw issue(`actions.${name}.durationsMs[${index}]`, '帧时长必须为16-60000毫秒整数');
    });
    if (action.durationsMs.reduce((a, b) => a + b, 0) > 120000) throw issue(`actions.${name}.durationsMs`, '轨道总时长不能超过120秒');
    if (typeof action.loop !== 'boolean' || typeof action.mirror !== 'boolean') throw issue(`actions.${name}`, 'loop/mirror必须是布尔值');
    if (action.fallback !== undefined && (typeof action.fallback !== 'string' || !ACTION_RE.test(action.fallback))) throw issue(`actions.${name}.fallback`, 'fallback无效');
    const anchor = action.anchor;
    if (!Array.isArray(anchor) || anchor.length !== 2 || anchor.some((v) => !Number.isFinite(v) || v < 0 || v > 1)) throw issue(`actions.${name}.anchor`, 'anchor必须是[0,1]归一化坐标');
}

function validateAtlases(atlases) {
    if (!atlases || typeof atlases !== 'object' || Array.isArray(atlases)) throw issue('atlases', '必须是对象');
    const names = Object.keys(atlases);
    if (!names.length || names.length > 16) throw issue('atlases', '图集数量必须为1-16');
    let rgba = 0;
    for (const name of names) {
        if (!/^[a-z][a-z0-9_-]{0,63}$/.test(name) || RESERVED_KEYS.has(name)) throw issue(`atlases.${name}`, '图集键无效');
        const atlas = atlases[name];
        if (!atlas || typeof atlas !== 'object') throw issue(`atlases.${name}`, '必须是对象');
        const file = text(atlas.file, `atlases.${name}.file`, 240, true);
        if (path.isAbsolute(file) || file.includes('..') || file.includes('\\') || !/\.(png|webp)$/i.test(file)) throw issue(`atlases.${name}.file`, '仅允许包内PNG/WebP相对路径');
        for (const key of ['frameWidth', 'frameHeight', 'columns', 'rows']) {
            if (!Number.isInteger(atlas[key]) || atlas[key] < 1 || atlas[key] > (key.startsWith('frame') ? 2048 : 256)) throw issue(`atlases.${name}.${key}`, '数值超出范围');
        }
        const width = atlas.frameWidth * atlas.columns;
        const height = atlas.frameHeight * atlas.rows;
        if (width > MAX_IMAGE_EDGE || height > MAX_IMAGE_EDGE) throw issue(`atlases.${name}`, '图集尺寸超过8192边界');
        rgba += width * height * 4;
        if (rgba > MAX_RGBA_BYTES) throw issue('atlases', '图集RGBA预算超过128MiB');
    }
    return rgba;
}

function validateManifest(manifest, kind = 'skin') {
    if (!manifest || typeof manifest !== 'object' || Array.isArray(manifest)) throw issue('manifest', '必须是JSON对象');
    const allowed = kind === 'skin' ? SKIN_KEYS : PACK_KEYS;
    checkUnknown(manifest, allowed, 'manifest');
    if (manifest.schemaVersion !== 1) throw issue('schemaVersion', '仅支持schemaVersion=1');
    if (manifest.kind !== kind) throw issue('kind', `必须为${kind}`);
    if (typeof manifest.id !== 'string' || !ID_RE.test(manifest.id)) throw issue('id', '必须匹配^[a-z0-9][a-z0-9-]{0,63}$');
    if (!semver.valid(manifest.version)) throw issue('version', '必须是合法SemVer');
    text(manifest.displayName, 'displayName', 80, true);
    text(manifest.author, 'author', 120, true);
    text(manifest.license, 'license', 120, true);
    text(manifest.licenseFile, 'licenseFile', 240, true);
    if (manifest.description !== undefined) text(manifest.description, 'description', 500);
    if (kind === 'skin') {
        if (manifest.renderer !== 'sprite2d') throw issue('renderer', '仅支持sprite2d');
        if (!semver.validRange(manifest.engineRange)) throw issue('engineRange', '引擎兼容范围无效');
        text(manifest.preview, 'preview', 240, true);
    } else {
        if (typeof manifest.targetSkinId !== 'string' || !ID_RE.test(manifest.targetSkinId)) throw issue('targetSkinId', '目标皮肤ID无效');
        if (!semver.validRange(manifest.targetSkinRange)) throw issue('targetSkinRange', '目标皮肤兼容范围无效');
        if (!semver.validRange(manifest.engineRange)) throw issue('engineRange', '引擎兼容范围无效');
    }
    validateAtlases(manifest.atlases);
    if (!manifest.actions || typeof manifest.actions !== 'object' || Array.isArray(manifest.actions)) throw issue('actions', '必须是对象');
    const actions = Object.keys(manifest.actions);
    if (!actions.includes('idle') && kind === 'skin') throw issue('actions.idle', '必须提供idle动作');
    if (actions.length > 128) throw issue('actions', '动作数量不能超过128');
    actions.forEach((name) => validateAction(manifest.actions[name], name, manifest.atlases));
    const fallback = (name) => manifest.actions[name].fallback;
    for (const name of actions) {
        const seen = new Set([name]);
        let current = name;
        for (let i = 0; i < 8; i += 1) {
            const next = fallback(current);
            if (!next) break;
            if (!manifest.actions[next]) throw issue(`actions.${current}.fallback`, 'fallback目标不存在');
            if (seen.has(next) && !(name === 'idle' && next === 'idle')) throw issue(`actions.${name}.fallback`, 'fallback形成环');
            seen.add(next); current = next;
        }
        if (seen.size > 9) throw issue(`actions.${name}.fallback`, 'fallback链超过8层');
    }
    if (kind === 'skin') {
        const mappings = manifest.mappings || {};
        if (typeof mappings !== 'object' || Array.isArray(mappings)) throw issue('mappings', '必须是对象');
        for (const [key, action] of Object.entries(mappings)) {
            if (!SEMANTICS.includes(key)) throw issue(`mappings.${key}`, '语义键无效');
            if (typeof action !== 'string' || !manifest.actions[action]) throw issue(`mappings.${key}`, '动作不存在');
        }
        if (manifest.presentation !== undefined) {
            const p = manifest.presentation;
            if (!Array.isArray(p.bubbleAnchor) || p.bubbleAnchor.length !== 2 || p.bubbleAnchor.some((v) => !Number.isFinite(v) || v < 0 || v > 1)) throw issue('presentation.bubbleAnchor', '坐标无效');
            if (p.defaultScale !== undefined && (!Number.isFinite(p.defaultScale) || p.defaultScale < 0.5 || p.defaultScale > 2)) throw issue('presentation.defaultScale', '缩放必须为0.5-2');
        }
    }
    return manifest;
}

function safeRelative(file) {
    return typeof file === 'string' && file.length <= 240 && !path.isAbsolute(file)
        && !file.includes('..') && !file.includes('\\') && !file.includes('\0');
}

function imageInfo(file) {
    const data = fs.readFileSync(file);
    if (data.length < 12) throw issue(file, '图片文件过小');
    if (data.readUInt32BE(0) === 0x89504e47 && data.toString('ascii', 1, 4) === 'PNG') {
        return { width: data.readUInt32BE(16), height: data.readUInt32BE(20), type: 'png' };
    }
    if (data.toString('ascii', 0, 4) === 'RIFF' && data.toString('ascii', 8, 12) === 'WEBP') {
        return { width: 1, height: 1, type: 'webp' };
    }
    throw issue(file, '仅支持PNG或静态WebP');
}

function validatePackageDirectory(root, kind) {
    const manifestPath = path.join(root, kind === 'skin' ? 'skin.json' : 'action-pack.json');
    let manifest;
    try { manifest = JSON.parse(fs.readFileSync(manifestPath, 'utf8')); }
    catch (error) { throw issue(manifestPath, `清单读取失败：${error.message}`); }
    validateManifest(manifest, kind);
    const required = kind === 'skin'
        ? [manifest.preview, manifest.licenseFile, ...Object.values(manifest.atlases).map((a) => a.file)]
        : [manifest.licenseFile, ...Object.values(manifest.atlases).map((a) => a.file)];
    const allowed = new Set([kind === 'skin' ? 'skin.json' : 'action-pack.json', ...required]);
    for (const file of required) {
        if (!safeRelative(file)) throw issue(file, '包内路径无效');
        const full = path.resolve(root, file);
        if (!full.startsWith(path.resolve(root) + path.sep)) throw issue(file, '路径越界');
        const stat = fs.lstatSync(full);
        if (!stat.isFile() || stat.isSymbolicLink()) throw issue(file, '必须是普通文件');
        if (/\.(png|webp)$/i.test(file)) {
            const info = imageInfo(full);
            if (info.width > MAX_IMAGE_EDGE || info.height > MAX_IMAGE_EDGE) throw issue(file, '图片边长超过8192');
        }
    }
    const walk = (dir) => {
        for (const item of fs.readdirSync(dir)) {
            const full = path.join(dir, item);
            const relative = path.relative(root, full).split(path.sep).join('/');
            const stat = fs.lstatSync(full);
            if (stat.isSymbolicLink()) throw issue(relative, '不允许符号链接');
            if (stat.isDirectory()) walk(full);
            else if (!allowed.has(relative)) throw issue(relative, '清单未声明该文件');
        }
    };
    walk(root);
    return { manifest, root: path.resolve(root), kind };
}

module.exports = {
    ID_RE,
    ACTION_RE,
    MAX_RGBA_BYTES,
    validateManifest,
    validatePackageDirectory,
    issue,
};
