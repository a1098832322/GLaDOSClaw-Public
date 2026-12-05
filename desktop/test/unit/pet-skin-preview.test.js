const test = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const os = require('node:os');
const path = require('node:path');
const { PetController } = require('../../main/pet/controller');

function makeController() {
    const userDataDir = fs.mkdtempSync(path.join(os.tmpdir(), 'pet-preview-'));
    const controller = new PetController({
        app: { getPath: () => userDataDir },
        auth: { username: '', isLoggedIn: false, on() {} },
        apiProxy: {},
        mainWindow: null,
        userDataDir,
        resolveJavaPath: () => '/usr/bin/java',
    });
    return { controller, userDataDir, cleanup: () => fs.rmSync(userDataDir, { recursive: true, force: true }) };
}

/** 造一个最小 PNG（仅 8 字节头 + IHDR 足够用于存在性判断）。 */
function fakePng() {
    return Buffer.from('89504e470d0a1a0a0000000d49484452', 'hex');
}

/** 造一个带 manifest 的轻量级皮肤目录。 */
function makeSkin(root, id, { preview = null, atlasFile = 'atlases/body.png' } = {}) {
    const dir = path.join(root, id);
    fs.mkdirSync(path.join(dir, 'atlases'), { recursive: true });
    fs.writeFileSync(path.join(dir, 'atlases', 'body.png'), fakePng());
    const manifest = {
        schemaVersion: 1,
        kind: 'skin',
        id,
        version: '1.0.0',
        displayName: id,
        atlases: { body: { file: atlasFile, frameWidth: 96, frameHeight: 112, columns: 8, rows: 2 } },
        actions: { idle: { atlas: 'body', frames: [0, 1], loop: true } },
    };
    if (preview) {
        manifest.preview = preview;
        fs.writeFileSync(path.join(dir, preview), fakePng());
    }
    fs.writeFileSync(path.join(dir, 'skin.json'), JSON.stringify(manifest));
    return dir;
}

// ----------------------------------------------------------------------------
// 轻量级皮肤预览
// ----------------------------------------------------------------------------

test('轻量级皮肤：有 preview 声明时优先用 preview 图', () => {
    const { controller, cleanup } = makeController();
    try {
        const src = fs.mkdtempSync(path.join(os.tmpdir(), 'skin-src-'));
        const id = 'with-preview';
        makeSkin(src, id, { preview: 'preview.png' });

        // 直接构造记录校验 skinPreview，避免依赖完整安装流程
        const record = {
            id, version: '1.0.0', root: path.join(src, id),
            manifest: JSON.parse(fs.readFileSync(path.join(src, id, 'skin.json'), 'utf8')),
        };
        const preview = controller.skinPreview(record);
        assert.equal(preview.type, 'image');
        assert.match(preview.url, /^glados-pet:\/\/asset\/skin\/with-preview\/1\.0\.0\/preview\.png$/);
        fs.rmSync(src, { recursive: true, force: true });
    } finally { cleanup(); }
});

test('轻量级皮肤：没有 preview 时回退到图集 idle 首帧', () => {
    const { controller, cleanup } = makeController();
    try {
        const src = fs.mkdtempSync(path.join(os.tmpdir(), 'skin-src-'));
        const id = 'no-preview';
        makeSkin(src, id);
        const record = {
            id, version: '1.0.0', root: path.join(src, id),
            manifest: JSON.parse(fs.readFileSync(path.join(src, id, 'skin.json'), 'utf8')),
        };
        const preview = controller.skinPreview(record);
        assert.equal(preview.type, 'atlas');
        assert.match(preview.url, /atlases\/body\.png$/);
        assert.equal(preview.frameWidth, 96);
        assert.equal(preview.frameHeight, 112);
        assert.equal(preview.columns, 8);
        assert.equal(preview.frame, 0);
        fs.rmSync(src, { recursive: true, force: true });
    } finally { cleanup(); }
});

test('轻量级皮肤：preview 指向不存在的文件时回退到图集', () => {
    const { controller, cleanup } = makeController();
    try {
        const src = fs.mkdtempSync(path.join(os.tmpdir(), 'skin-src-'));
        const id = 'broken-preview';
        const dir = makeSkin(src, id);
        // 声明的 preview 文件不存在
        const manifest = JSON.parse(fs.readFileSync(path.join(dir, 'skin.json'), 'utf8'));
        manifest.preview = 'missing.png';
        fs.writeFileSync(path.join(dir, 'skin.json'), JSON.stringify(manifest));

        const preview = controller.skinPreview({ id, version: '1.0.0', root: dir, manifest });
        assert.equal(preview.type, 'atlas', '应回退到图集而不是返回坏链接');
        fs.rmSync(src, { recursive: true, force: true });
    } finally { cleanup(); }
});

test('轻量级皮肤：preview 路径穿越被拒绝', () => {
    const { controller, cleanup } = makeController();
    try {
        const src = fs.mkdtempSync(path.join(os.tmpdir(), 'skin-src-'));
        const id = 'evil';
        const dir = makeSkin(src, id);
        const preview = controller.skinPreview({
            id, version: '1.0.0', root: dir,
            manifest: { preview: '../../../etc/passwd', atlases: {}, actions: {} },
        });
        assert.equal(preview, null, '穿越路径不应产出 URL');
        fs.rmSync(src, { recursive: true, force: true });
    } finally { cleanup(); }
});

test('轻量级皮肤：既无 preview 也无图集时返回 null', () => {
    const { controller, cleanup } = makeController();
    try {
        const src = fs.mkdtempSync(path.join(os.tmpdir(), 'skin-src-'));
        const dir = path.join(src, 'empty');
        fs.mkdirSync(dir, { recursive: true });
        const preview = controller.skinPreview({ id: 'empty', version: '1.0.0', root: dir, manifest: { atlases: {}, actions: {} } });
        assert.equal(preview, null);
        fs.rmSync(src, { recursive: true, force: true });
    } finally { cleanup(); }
});

test('内置皮肤能在状态里拿到预览信息', () => {
    const { controller, cleanup } = makeController();
    try {
        const state = controller.state();
        const skins = state.installed.skins;
        assert.ok(skins.length > 0, '应有内置皮肤');
        const demo = skins[0];
        assert.ok(demo.preview, '内置皮肤应带 preview');
        assert.ok(['image', 'atlas'].includes(demo.preview.type));
        assert.match(demo.preview.url, /^glados-pet:\/\/asset\/skin\//);
    } finally { cleanup(); }
});

// ----------------------------------------------------------------------------
// Shimeji（重量级）皮肤预览
// ----------------------------------------------------------------------------

test('Shimeji 皮肤：用 shime1.png 作为预览', () => {
    const { controller, cleanup } = makeController();
    try {
        const skins = controller.heavySkins();
        assert.ok(skins.length > 0, '应内置至少一个 Shimeji 皮肤');
        for (const skin of skins) {
            assert.equal(skin.preview, 'shime1.png', `${skin.folder} 应使用 shime1.png`);
            assert.match(skin.previewUrl, /^glados-pet:\/\/asset\/heavy-skin\//);
            assert.ok(skin.previewUrl.endsWith('/shime1.png'));
        }
    } finally { cleanup(); }
});

test('Shimeji 皮肤：缺少 shime1.png 时回退到序号最小帧', () => {
    const { controller, cleanup } = makeController();
    try {
        const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'shj-skin-'));
        fs.writeFileSync(path.join(dir, 'shime3.png'), fakePng());
        fs.writeFileSync(path.join(dir, 'shime7.png'), fakePng());
        const preview = controller.heavySkinPreview({ root: dir });
        assert.equal(preview, 'shime3.png', '应按序号取最小，而不是字典序');
        fs.rmSync(dir, { recursive: true, force: true });
    } finally { cleanup(); }
});

test('Shimeji 皮肤：目录里没有帧图时预览为空', () => {
    const { controller, cleanup } = makeController();
    try {
        const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'shj-empty-'));
        assert.equal(controller.heavySkinPreview({ root: dir }), '');
        fs.rmSync(dir, { recursive: true, force: true });
    } finally {
        cleanup();
    }
});

test('Shimeji 皮肤：没有 root 时预览为空', () => {
    const { controller, cleanup } = makeController();
    try {
        assert.equal(controller.heavySkinPreview({}), '');
        assert.equal(controller.heavySkinPreview(null), '');
    } finally { cleanup(); }
});

// ----------------------------------------------------------------------------
// 协议：图片可被渲染层读取
// ----------------------------------------------------------------------------

test('协议：Shimeji 皮肤图片可读', async () => {
    const { controller, cleanup } = makeController();
    try {
        const skins = controller.heavySkins();
        assert.ok(skins.length > 0);
        const skin = skins[0];
        const response = controller.protocolResponse(skin.previewUrl);
        assert.equal(response.status, 200);
        assert.equal(response.headers.get('content-type'), 'image/png');
    } finally { cleanup(); }
});

test('协议：Shimeji 皮肤路径穿越被拒绝', async () => {
    const { controller, cleanup } = makeController();
    try {
        const skins = controller.heavySkins();
        const folder = encodeURIComponent(skins[0].folder);
        const response = controller.protocolResponse(`glados-pet://asset/heavy-skin/${folder}/../../../etc/passwd`);
        assert.equal(response.status, 404);
    } finally { cleanup(); }
});

test('协议：未知 Shimeji 皮肤返回 404', async () => {
    const { controller, cleanup } = makeController();
    try {
        const response = controller.protocolResponse('glados-pet://asset/heavy-skin/不存在/shime1.png');
        assert.equal(response.status, 404);
    } finally { cleanup(); }
});