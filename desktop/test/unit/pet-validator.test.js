const test = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const os = require('node:os');
const path = require('node:path');
const { validateManifest, validatePackageDirectory } = require('../../main/pet/validator');

function skin(overrides = {}) {
    return {
        schemaVersion: 1, kind: 'skin', id: 'demo', version: '1.0.0', displayName: 'Demo', author: 'Test', license: 'CC0', licenseFile: 'LICENSE.txt', preview: 'preview.png', renderer: 'sprite2d', engineRange: '>=1.0.0 <2.0.0',
        atlases: { body: { file: 'atlases/body.png', frameWidth: 16, frameHeight: 16, columns: 2, rows: 1 } },
        actions: { idle: { atlas: 'body', frames: [0], durationsMs: [100], loop: true, fallback: 'idle', anchor: [0.5, 1], mirror: false } },
        mappings: { idle: 'idle' }, presentation: { bubbleAnchor: [0.5, 0.05], defaultScale: 1 }, ...overrides,
    };
}

test('桌宠皮肤清单接受最小合法sprite2d协议', () => {
    assert.equal(validateManifest(skin()).id, 'demo');
});

test('桌宠皮肤拒绝未知字段和不受支持的fps字段', () => {
    assert.throws(() => validateManifest(skin({ fps: 12 })), /未知字段/);
    assert.throws(() => validateManifest(skin({ actions: { idle: { atlas: 'body', frames: [0], durationsMs: [8], loop: true, fallback: 'idle', anchor: [0.5, 1], mirror: false } } })), /16-60000/);
});

test('桌宠皮肤拒绝fallback环和越界帧', () => {
    assert.throws(() => validateManifest(skin({ actions: {
        idle: { atlas: 'body', frames: [2], durationsMs: [100], loop: true, fallback: 'idle', anchor: [0.5, 1], mirror: false },
    } })), /帧索引越界/);
    assert.throws(() => validateManifest(skin({ actions: {
        idle: { atlas: 'body', frames: [0], durationsMs: [100], loop: true, fallback: 'wave', anchor: [0.5, 1], mirror: false },
        wave: { atlas: 'body', frames: [1], durationsMs: [100], loop: false, fallback: 'idle', anchor: [0.5, 1], mirror: false },
    } })), /fallback形成环/);
});

test('桌宠包目录拒绝清单未声明的文件', () => {
    const root = fs.mkdtempSync(path.join(os.tmpdir(), 'pet-skin-'));
    fs.mkdirSync(path.join(root, 'atlases'));
    const png = Buffer.alloc(24); png.writeUInt32BE(0x89504e47, 0); png.write('PNG', 1, 'ascii'); png.writeUInt32BE(16, 16); png.writeUInt32BE(16, 20);
    fs.writeFileSync(path.join(root, 'preview.png'), png);
    fs.writeFileSync(path.join(root, 'atlases', 'body.png'), png);
    fs.writeFileSync(path.join(root, 'LICENSE.txt'), 'CC0');
    fs.writeFileSync(path.join(root, 'skin.json'), JSON.stringify(skin()));
    fs.writeFileSync(path.join(root, 'unexpected.txt'), 'reject');
    assert.throws(() => validatePackageDirectory(root, 'skin'), /清单未声明/);
    fs.rmSync(root, { recursive: true, force: true });
});
