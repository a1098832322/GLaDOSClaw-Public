const test = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const os = require('node:os');
const path = require('node:path');
const { PetController } = require('../../main/pet/controller');

function makeController() {
    const userDataDir = fs.mkdtempSync(path.join(os.tmpdir(), 'glados-heavy-'));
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

/** 造一份最小可用引擎包：shimeji.jar + conf/。 */
function makeEngine(root, { withJar = true, withConf = true } = {}) {
    if (withConf) {
        fs.mkdirSync(path.join(root, 'conf'), { recursive: true });
        fs.writeFileSync(path.join(root, 'conf', 'settings.properties'), 'Language=zh\nActiveShimeji=妹红\n');
    }
    if (withJar) fs.writeFileSync(path.join(root, 'shimeji.jar'), Buffer.alloc(4096, 0x50));
    return root;
}

/** 造一个皮肤目录（角色目录内是 shimeX.png）。 */
function makeSkin(root, name, { extra = {} } = {}) {
    const dir = path.join(root, name);
    fs.mkdirSync(dir, { recursive: true });
    for (let i = 1; i <= 3; i += 1) fs.writeFileSync(path.join(dir, `shime${i}.png`), 'png');
    for (const [file, content] of Object.entries(extra)) fs.writeFileSync(path.join(dir, file), content);
    return dir;
}

test('内置引擎与默认皮肤随包自动安装', () => {
    const { controller, cleanup } = makeController();
    try {
        const root = controller.store.shimejiDir();
        assert.ok(fs.existsSync(path.join(root, 'conf', 'settings.properties')), '内置 conf 应已安装');
        assert.ok(controller.resolveShimejiJar(), '应能找到内置 shimeji.jar');
        assert.ok(fs.existsSync(path.join(root, 'img')), 'img 目录应存在');
        const skins = controller.heavySkins();
        assert.ok(skins.length >= 1, `应有内置皮肤，实际 ${skins.length}`);
        assert.ok(skins.every((skin) => skin.source === 'builtin'));
        const state = controller.heavyState();
        assert.equal(state.engineInstalled, true);
        assert.equal(state.resourceInstalled, true);
    } finally { cleanup(); }
});

test('内置资源重复初始化不重复安装（幂等）', () => {
    const { controller, cleanup } = makeController();
    try {
        const before = controller.heavySkins().length;
        controller.ensureBuiltInHeavy();
        controller.ensureBuiltInHeavy();
        assert.equal(controller.heavySkins().length, before);
    } finally { cleanup(); }
});

test('导入引擎包（目录）：替换 jar 与 conf，保留皮肤', async () => {
    const { controller, cleanup } = makeController();
    const src = fs.mkdtempSync(path.join(os.tmpdir(), 'eng-src-'));
    try {
        const skinsBefore = controller.heavySkins().map((s) => s.folder).sort();
        makeEngine(src);
        fs.writeFileSync(path.join(src, 'conf', 'settings.properties'), 'Language=zh\nActiveShimeji=自定义\n');
        const result = await controller.importShimejiEngine(src);
        assert.equal(result.ok, true, JSON.stringify(result));
        const root = controller.store.shimejiDir();
        assert.match(fs.readFileSync(path.join(root, 'conf', 'settings.properties'), 'utf8'), /自定义/);
        const skinsAfter = controller.heavySkins().map((s) => s.folder).sort();
        assert.deepEqual(skinsAfter, skinsBefore, '导入引擎不应影响皮肤');
        assert.equal(controller.heavyState().engineInstalled, true);
    } finally {
        fs.rmSync(src, { recursive: true, force: true });
        cleanup();
    }
});

test('导入引擎：缺少 jar 时拒绝', async () => {
    const { controller, cleanup } = makeController();
    const src = fs.mkdtempSync(path.join(os.tmpdir(), 'eng-nojar-'));
    try {
        makeEngine(src, { withJar: false });
        const result = await controller.importShimejiEngine(src);
        assert.equal(result.ok, false);
        assert.equal(result.error.code, 'PACKAGE_INVALID');
    } finally {
        fs.rmSync(src, { recursive: true, force: true });
        cleanup();
    }
});

test('导入引擎：旧版 jar（无控制桥）被拒绝', async () => {
    const { controller, cleanup } = makeController();
    const src = fs.mkdtempSync(path.join(os.tmpdir(), 'eng-old-'));
    const oldJar = '/Users/zhenglong/IdeaProjects/shimeji/demo/shimeji.jar';
    try {
        if (!fs.existsSync(oldJar)) return; // 旧包不存在时跳过，保持测试可移植
        makeEngine(src, { withJar: false });
        fs.copyFileSync(oldJar, path.join(src, 'shimeji.jar'));
        const result = await controller.importShimejiEngine(src);
        assert.equal(result.ok, false);
        assert.match(result.error.message, /控制桥/);
    } finally {
        fs.rmSync(src, { recursive: true, force: true });
        cleanup();
    }
});

test('导入引擎：直接给裸 jar 会被拒绝（引擎包应为目录或 ZIP）', async () => {
    const { controller, cleanup } = makeController();
    const src = fs.mkdtempSync(path.join(os.tmpdir(), 'eng-bare-'));
    try {
        const jar = path.join(src, 'shimeji.jar');
        fs.writeFileSync(jar, Buffer.alloc(4096, 0x50));
        const result = await controller.importShimejiEngine(jar);
        assert.equal(result.ok, false);
        assert.match(result.error.message, /ZIP 或已展开的引擎目录/);
    } finally {
        fs.rmSync(src, { recursive: true, force: true });
        cleanup();
    }
});

test('导入单个皮肤：安装到 img/<角色>', async () => {
    const { controller, cleanup } = makeController();
    const src = fs.mkdtempSync(path.join(os.tmpdir(), 'skin-one-'));
    try {
        const skinDir = makeSkin(src, '自定义角色');
        const result = await controller.importShimejiSkin(skinDir);
        assert.equal(result.ok, true, JSON.stringify(result));
        assert.deepEqual(result.skins, ['自定义角色']);
        const installed = path.join(controller.store.shimejiImgDir(), '自定义角色');
        assert.ok(fs.existsSync(path.join(installed, 'shime1.png')));
        const record = controller.heavySkins().find((s) => s.folder === '自定义角色');
        assert.ok(record);
        assert.equal(record.source, 'imported');
    } finally {
        fs.rmSync(src, { recursive: true, force: true });
        cleanup();
    }
});

test('导入皮肤：清单在 rename 前读取，version/displayName 不丢失', async () => {
    const { controller, cleanup } = makeController();
    const src = fs.mkdtempSync(path.join(os.tmpdir(), 'skin-manifest-'));
    try {
        makeSkin(src, '清单角色', {
            extra: {
                'skin.json': JSON.stringify({
                    schemaVersion: 1, kind: 'skin', id: 'clean-role', version: '1.0.1',
                    displayName: '清单显示名', engine: 'shimeji', engineRange: '>=1.0.0 <2.0.0',
                }),
            },
        });
        const result = await controller.importShimejiSkin(path.join(src, '清单角色'));
        assert.equal(result.ok, true, JSON.stringify(result));
        const record = controller.heavySkins().find((s) => s.folder === '清单角色');
        assert.ok(record, '应注册皮肤记录');
        // rename 之后 staging 目录已不存在；若实现从旧路径读清单，这两项会回退成默认值
        assert.equal(record.version, '1.0.1', 'version 必须取自 skin.json');
        assert.equal(record.displayName, '清单显示名', 'displayName 必须取自 skin.json');
        assert.equal(record.key, '清单角色@1.0.1');
    } finally {
        fs.rmSync(src, { recursive: true, force: true });
        cleanup();
    }
});

test('导入含多个角色的父目录：全部识别', async () => {
    const { controller, cleanup } = makeController();
    const src = fs.mkdtempSync(path.join(os.tmpdir(), 'skin-many-'));
    try {
        makeSkin(src, '角色A');
        makeSkin(src, '角色B');
        const result = await controller.importShimejiSkin(src);
        assert.equal(result.ok, true, JSON.stringify(result));
        assert.deepEqual(result.skins.sort(), ['角色A', '角色B'].sort());
        const imgDir = controller.store.shimejiImgDir();
        assert.ok(fs.existsSync(path.join(imgDir, '角色A', 'shime1.png')));
        assert.ok(fs.existsSync(path.join(imgDir, '角色B', 'shime1.png')));
    } finally {
        fs.rmSync(src, { recursive: true, force: true });
        cleanup();
    }
});

test('导入皮肤：目录里没有 shime1.png 时拒绝', async () => {
    const { controller, cleanup } = makeController();
    const src = fs.mkdtempSync(path.join(os.tmpdir(), 'skin-bad-'));
    try {
        fs.mkdirSync(path.join(src, 'not-a-skin'), { recursive: true });
        fs.writeFileSync(path.join(src, 'not-a-skin', 'readme.txt'), 'x');
        const result = await controller.importShimejiSkin(src);
        assert.equal(result.ok, false);
        assert.equal(result.error.code, 'PACKAGE_INVALID');
    } finally {
        fs.rmSync(src, { recursive: true, force: true });
        cleanup();
    }
});

test('导入皮肤时过滤系统垃圾文件', async () => {
    const { controller, cleanup } = makeController();
    const src = fs.mkdtempSync(path.join(os.tmpdir(), 'skin-junk-'));
    try {
        const dir = makeSkin(src, '带垃圾');
        fs.writeFileSync(path.join(dir, 'Thumbs.db'), 'x');
        fs.writeFileSync(path.join(dir, '.DS_Store'), 'x');
        assert.equal((await controller.importShimejiSkin(dir)).ok, true);
        const installed = path.join(controller.store.shimejiImgDir(), '带垃圾');
        assert.equal(fs.existsSync(path.join(installed, 'Thumbs.db')), false);
        assert.equal(fs.existsSync(path.join(installed, '.DS_Store')), false);
    } finally {
        fs.rmSync(src, { recursive: true, force: true });
        cleanup();
    }
});

test('删除皮肤：同时清理记录；删掉当前使用角色时自动切到其他皮肤', async () => {
    const { controller, cleanup } = makeController();
    const src = fs.mkdtempSync(path.join(os.tmpdir(), 'skin-del-'));
    try {
        makeSkin(src, '甲');
        makeSkin(src, '乙');
        await controller.importShimejiSkin(src);
        controller.store.savePreferences({ mode: 'heavy', heavy: { role: '甲' } });

        const result = await controller.removeShimejiSkin('甲');
        assert.equal(result.ok, true);
        assert.equal(fs.existsSync(path.join(controller.store.shimejiImgDir(), '甲')), false);
        assert.equal(controller.heavySkins().some((s) => s.folder === '甲'), false);
        assert.notEqual(controller.store.preferences().heavy.role, '甲', '应自动切换到其他皮肤');
    } finally {
        fs.rmSync(src, { recursive: true, force: true });
        cleanup();
    }
});

test('删除皮肤：拒绝路径穿越', async () => {
    const { controller, cleanup } = makeController();
    try {
        for (const bad of ['../etc', 'a/b', '..', '.']) {
            const result = await controller.removeShimejiSkin(bad);
            assert.equal(result.ok, false, `${bad} 应被拒绝`);
            assert.equal(result.error.code, 'INVALID_ARGUMENT');
        }
    } finally { cleanup(); }
});

test('卸载引擎：删除 jar 与 conf，保留皮肤', async () => {
    const { controller, cleanup } = makeController();
    try {
        const skinsBefore = controller.heavySkins().length;
        assert.equal(controller.heavyState().engineInstalled, true);
        const result = await controller.removeShimejiEngine();
        assert.equal(result.ok, true);
        const root = controller.store.shimejiDir();
        assert.equal(fs.existsSync(path.join(root, 'conf')), false);
        assert.equal(controller.resolveShimejiJar(), null);
        assert.equal(controller.heavyState().engineInstalled, false);
        assert.equal(controller.heavySkins().length, skinsBefore, '皮肤应保留');
    } finally { cleanup(); }
});

test('ActiveShimeji 同步：指向实际存在的皮肤', async () => {
    const { controller, cleanup } = makeController();
    try {
        const ok = controller.syncActiveShimeji('');
        assert.equal(ok, true);
        const settings = fs.readFileSync(
            path.join(controller.store.shimejiDir(), 'conf', 'settings.properties'), 'utf8',
        );
        const match = settings.match(/^ActiveShimeji=(.*)$/m);
        assert.ok(match, '应写入 ActiveShimeji');
        const installed = controller.heavySkins().map((s) => s.folder);
        assert.ok(installed.includes(match[1].trim()), `ActiveShimeji=${match[1]} 必须是已装皮肤`);
    } finally { cleanup(); }
});

test('ActiveShimeji 同步：优先使用指定角色', async () => {
    const { controller, cleanup } = makeController();
    try {
        const skins = controller.heavySkins();
        if (skins.length < 2) return; // 内置皮肤不足两个时跳过
        const target = skins[1].folder;
        assert.equal(controller.syncActiveShimeji(target), true);
        const settings = fs.readFileSync(
            path.join(controller.store.shimejiDir(), 'conf', 'settings.properties'), 'utf8',
        );
        assert.match(settings, new RegExp(`^ActiveShimeji=${target}$`, 'm'));
    } finally { cleanup(); }
});

test('启动前置校验：没有皮肤时拒绝启动并说明原因', async () => {
    const { controller, cleanup } = makeController();
    try {
        const imgDir = controller.store.shimejiImgDir();
        for (const item of fs.readdirSync(imgDir)) fs.rmSync(path.join(imgDir, item), { recursive: true, force: true });
        const installed = controller.store.installed();
        installed.heavySkins = {};
        controller.store.saveInstalled(installed);

        const result = await controller.startHeavy({ heavy: { role: '' } });
        assert.equal(result.ok, false);
        assert.equal(result.error.code, 'SKIN_MISSING');
        // 关键：不能真的去启动进程（否则会卡 15 秒并留下僵尸子进程）
        assert.equal(controller.shimeji.status().state, 'stopped');
    } finally { cleanup(); }
});

test('启动前置校验：没有引擎时拒绝启动并说明原因', async () => {
    const { controller, cleanup } = makeController();
    try {
        await controller.removeShimejiEngine();
        const result = await controller.startHeavy({ heavy: { role: '' } });
        assert.equal(result.ok, false);
        assert.equal(result.error.code, 'ENGINE_MISSING');
        assert.equal(controller.shimeji.status().state, 'stopped');
    } finally { cleanup(); }
});