const test = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const os = require('node:os');
const path = require('node:path');
const { PetController } = require('../../main/pet/controller');

/**
 * 档位分发：「显示桌宠」必须按当前档位走不同路径。
 *
 * 修复前 setPreferences 在 desiredEnabled=true 时无条件调 show()（轻量级窗口），
 * 导致重量级档点「显示桌宠」毫无反应——只有切换档位（applyModeSwitch）
 * 才会把 Shimeji 进程拉起来。
 */

function makeController() {
    const userDataDir = fs.mkdtempSync(path.join(os.tmpdir(), 'pet-mode-'));
    const controller = new PetController({
        app: { getPath: () => userDataDir },
        auth: { username: '', isLoggedIn: false, on() {} },
        apiProxy: {},
        mainWindow: null,
        userDataDir,
        resolveJavaPath: () => '/usr/bin/java',
        screenApi: {
            getAllDisplays: () => [{ id: 1, workArea: { x: 0, y: 0, width: 1440, height: 900 }, bounds: { x: 0, y: 0, width: 1440, height: 900 } }],
            getPrimaryDisplay: () => ({ id: 1, workArea: { x: 0, y: 0, width: 1440, height: 900 }, bounds: { x: 0, y: 0, width: 1440, height: 900 } }),
            getDisplayNearestPoint: () => ({ id: 1, workArea: { x: 0, y: 0, width: 1440, height: 900 }, bounds: { x: 0, y: 0, width: 1440, height: 900 } }),
            getCursorScreenPoint: () => ({ x: 0, y: 0 }),
        },
    });
    return { controller, cleanup: () => fs.rmSync(userDataDir, { recursive: true, force: true }) };
}

test('重量级档点「显示桌宠」应拉起 Shimeji，而不是开轻量级窗口', async () => {
    const { controller, cleanup } = makeController();
    try {
        controller.store.savePreferences({ mode: 'heavy', heavy: { role: '灵梦' }, desiredEnabled: false, visible: false });

        let heavyStarted = 0;
        let lightShown = 0;
        controller.startHeavy = async () => { heavyStarted += 1; return { ok: true }; };
        controller.show = async () => { lightShown += 1; return { ok: true }; };

        const result = await controller.setPreferences({ desiredEnabled: true, visible: true });
        assert.equal(result.ok !== false, true);
        assert.equal(heavyStarted, 1, '应启动 Shimeji 进程');
        assert.equal(lightShown, 0, '不应打开轻量级窗口');
    } finally { cleanup(); }
});

test('轻量级档点「显示桌宠」仍走轻量级窗口', async () => {
    const { controller, cleanup } = makeController();
    try {
        controller.store.savePreferences({ mode: 'light', desiredEnabled: false, visible: false });

        let heavyStarted = 0;
        let lightShown = 0;
        controller.startHeavy = async () => { heavyStarted += 1; return { ok: true }; };
        controller.show = async () => { lightShown += 1; return { ok: true }; };

        await controller.setPreferences({ desiredEnabled: true, visible: true });
        assert.equal(lightShown, 1, '应打开轻量级窗口');
        assert.equal(heavyStarted, 0, '不应启动 Shimeji');
    } finally { cleanup(); }
});

test('Shimeji 已在运行时重复点显示不会重复启动', async () => {
    const { controller, cleanup } = makeController();
    try {
        controller.store.savePreferences({ mode: 'heavy', heavy: { role: '灵梦' }, desiredEnabled: true, visible: true });
        // 伪造运行中状态
        controller.shimeji.state = 'running';

        let heavyStarted = 0;
        controller.startHeavy = async () => { heavyStarted += 1; return { ok: true }; };

        await controller.setPreferences({ desiredEnabled: true, visible: true });
        assert.equal(heavyStarted, 0, '已在运行不应再次启动');
    } finally { cleanup(); }
});

test('ALREADY_RUNNING 不算启动失败，不应把 desiredEnabled 置回 false', async () => {
    const { controller, cleanup } = makeController();
    try {
        controller.store.savePreferences({ mode: 'heavy', heavy: { role: '灵梦' }, desiredEnabled: false, visible: false });
        controller.shimeji.state = 'stopped';
        controller.startHeavy = async () => ({ ok: false, error: { code: 'ALREADY_RUNNING', message: '已在运行' } });

        await controller.setPreferences({ desiredEnabled: true, visible: true });
        assert.equal(controller.store.preferences().desiredEnabled, true, '并发启动不应被当成失败');
    } finally { cleanup(); }
});

test('真正的启动失败仍会关闭 desiredEnabled', async () => {
    const { controller, cleanup } = makeController();
    try {
        controller.store.savePreferences({ mode: 'heavy', heavy: { role: '灵梦' }, desiredEnabled: false, visible: false });
        controller.shimeji.state = 'stopped';
        controller.startHeavy = async () => ({ ok: false, error: { code: 'SKIN_MISSING', message: '缺少皮肤' } });

        const result = await controller.setPreferences({ desiredEnabled: true, visible: true });
        assert.equal(result.ok, false);
        assert.equal(controller.store.preferences().desiredEnabled, false);
    } finally { cleanup(); }
});

test('重量级档隐藏桌宠应停止 Shimeji 进程', async () => {
    const { controller, cleanup } = makeController();
    try {
        controller.store.savePreferences({ mode: 'heavy', desiredEnabled: true, visible: true });
        controller.shimeji.state = 'running';
        let stopped = 0;
        controller.stopHeavy = async () => { stopped += 1; controller.shimeji.state = 'stopped'; };

        await controller.hide();
        assert.equal(stopped, 1, '隐藏重量级桌宠必须停进程（它没有轻量级窗口）');
        assert.equal(controller.store.preferences().visible, false);
    } finally { cleanup(); }
});

test('轻量级档隐藏桌宠不触碰 Shimeji', async () => {
    const { controller, cleanup } = makeController();
    try {
        controller.store.savePreferences({ mode: 'light', desiredEnabled: true, visible: true });
        let stopped = 0;
        controller.stopHeavy = async () => { stopped += 1; };

        await controller.hide();
        assert.equal(stopped, 0);
    } finally { cleanup(); }
});

test('isPetRunning 按档位判断，供托盘菜单使用', async () => {
    const { controller, cleanup } = makeController();
    try {
        // 重量级：看进程状态
        controller.store.savePreferences({ mode: 'heavy' });
        controller.shimeji.state = 'running';
        assert.equal(controller.isPetRunning(), true);
        controller.shimeji.state = 'stopped';
        assert.equal(controller.isPetRunning(), false);

        // 轻量级：看窗口
        controller.store.savePreferences({ mode: 'light' });
        controller.petWindow = null;
        assert.equal(controller.isPetRunning(), false);
    } finally { cleanup(); }
});
// ---------------------------------------------------------------------------
// 切档不得擅自启动桌宠
//
// 用户明确要求：桌宠「当且仅当」点击「显示桌宠」时出现，切轻量/重量档
// 不得自动启动并展示。修复前 applyModeSwitch 只看 desiredEnabled，
// 而它会被持久化为真，导致用户只点分段、桌宠就自己跑起来。
// ---------------------------------------------------------------------------

function primeHeavyReady(controller) {
    controller.heavyEngineInstalled = () => true;
    controller.heavySkins = () => [{ key: '灵梦@1.0.0', folder: '灵梦' }];
}

test('切到重量级：之前未显示时不得启动 Shimeji', async () => {
    const { controller, cleanup } = makeController();
    try {
        primeHeavyReady(controller);
        // 用户之前显示过（desiredEnabled 持久化为真），但现在没在跑
        controller.store.savePreferences({ mode: 'light', desiredEnabled: true, visible: true });
        let heavyStarted = 0;
        controller.startHeavy = async () => { heavyStarted += 1; return { ok: true }; };
        controller.detachLightPet = async () => {};
        controller.isPetRunning = () => false;

        await controller.setPreferences({ mode: 'heavy' });
        assert.equal(heavyStarted, 0, '切档前没在显示，切到重量级不应启动 Shimeji');
        assert.equal(controller.store.preferences().desiredEnabled, false, '应落为未启用');
    } finally { cleanup(); }
});

test('切到轻量级：之前未显示时不得打开轻量级窗口', async () => {
    const { controller, cleanup } = makeController();
    try {
        controller.store.savePreferences({ mode: 'heavy', heavy: { role: '灵梦' }, desiredEnabled: true, visible: true });
        let shown = 0;
        controller.show = async () => { shown += 1; return { ok: true }; };
        controller.stopHeavy = async () => {};
        controller.isPetRunning = () => false;

        await controller.setPreferences({ mode: 'light' });
        assert.equal(shown, 0, '切档前没在显示，切回轻量级不应打开窗口');
        assert.equal(controller.store.preferences().desiredEnabled, false);
    } finally { cleanup(); }
});

test('切到重量级：之前正在显示时保持显示（按新档位重建）', async () => {
    const { controller, cleanup } = makeController();
    try {
        primeHeavyReady(controller);
        controller.store.savePreferences({ mode: 'light', desiredEnabled: true, visible: true });
        let heavyStarted = 0;
        controller.startHeavy = async () => { heavyStarted += 1; return { ok: true }; };
        controller.detachLightPet = async () => {};
        controller.isPetRunning = () => true;

        await controller.setPreferences({ mode: 'heavy' });
        assert.equal(heavyStarted, 1, '原本在显示，切到重量级应重建为 Shimeji');
    } finally { cleanup(); }
});

test('切到重量级：组件缺失时报错且不启动', async () => {
    const { controller, cleanup } = makeController();
    try {
        controller.heavyEngineInstalled = () => false;
        controller.heavySkins = () => [];
        controller.store.savePreferences({ mode: 'light', desiredEnabled: true, visible: true });
        let heavyStarted = 0;
        controller.startHeavy = async () => { heavyStarted += 1; return { ok: true }; };
        controller.detachLightPet = async () => {};
        controller.isPetRunning = () => false;

        const result = await controller.setPreferences({ mode: 'heavy' });
        assert.equal(result.ok, false);
        assert.equal(heavyStarted, 0, '组件缺失不应启动');
        assert.equal(controller.store.preferences().mode, 'light', '应回退轻量级');
    } finally { cleanup(); }
});
