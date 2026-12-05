const test = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const os = require('node:os');
const path = require('node:path');
const { EventEmitter } = require('node:events');
const { PetController } = require('../../main/pet/controller');

test('完成提示时间在轮询时保持，新任务完成时更新', () => {
    const userDataDir = fs.mkdtempSync(path.join(os.tmpdir(), 'glados-pet-review-'));
    const originalNow = Date.now;
    try {
        const controller = new PetController({ app: { getPath: () => userDataDir }, auth: { username: '', isLoggedIn: false, on() {} }, apiProxy: {}, userDataDir });
        Date.now = () => 1000;
        controller.updateSnapshot({ presentation: 'review', turnId: 'one' });
        assert.equal(controller.snapshot.reviewStartedAt, 1000);
        Date.now = () => 7000;
        controller.updateSnapshot({ presentation: 'review', turnId: 'one' });
        assert.equal(controller.snapshot.reviewStartedAt, 1000);
        controller.updateSnapshot({ presentation: 'review', turnId: 'two' });
        assert.equal(controller.snapshot.reviewStartedAt, 7000);
        controller.updateSnapshot({ presentation: 'running' });
        assert.equal(controller.snapshot.reviewStartedAt, null);
    } finally { Date.now = originalNow; fs.rmSync(userDataDir, { recursive: true, force: true }); }
});

test('桌宠控制器首次初始化自动准备内置引擎、皮肤和动作包', () => {
    const userDataDir = fs.mkdtempSync(path.join(os.tmpdir(), 'glados-pet-defaults-'));
    try {
        const controller = new PetController({
            app: { getPath: () => userDataDir },
            auth: { username: '', isLoggedIn: false, on() {} },
            apiProxy: {},
            mainWindow: null,
            userDataDir,
        });
        const state = controller.state();
        assert.equal(state.installed.engines.length, 1);
        assert.equal(state.installed.skins.length, 1);
        assert.equal(state.installed.actionPacks.length, 1);
        assert.equal(state.installed.engines[0].source, 'builtin');
        assert.equal(state.installed.skins[0].source, 'builtin');
        assert.equal(state.installed.actionPacks[0].source, 'builtin');
        assert.equal(state.installed.skins[0].engineRange, controller.activeRecords().skin.manifest.engineRange);
        assert.equal(state.installed.actionPacks[0].engineRange, controller.activeRecords().actionPacks[0].manifest.engineRange);
        assert.equal(controller.readyToRun(), true);
        assert.ok(state.installed.builtinSize > 0);
    } finally {
        fs.rmSync(userDataDir, { recursive: true, force: true });
    }
});

test('桌宠及附属窗口在 macOS 全屏空间中保持普通窗口尺寸', () => {
    const userDataDir = fs.mkdtempSync(path.join(os.tmpdir(), 'glados-pet-spaces-'));
    class FakeWindow extends EventEmitter {
        constructor(options) {
            super(); this.options = options; this.webContents = new EventEmitter();
            this.webContents.setWindowOpenHandler = () => {}; this.webContents.send = () => {};
        }
        isDestroyed() { return false; }
        isVisible() { return true; }
        getBounds() { return { x: 500, y: 500, width: 160, height: 202 }; }
        setVisibleOnAllWorkspaces(...args) { this.workspaceOptions = args; }
        loadFile() { return Promise.resolve(); }
        showInactive() {}
        destroy() { this.emit('closed'); }
    }
    try {
        const controller = new PetController({ app: { getPath: () => userDataDir }, BrowserWindowClass: FakeWindow,
            platform: 'darwin', screenApi: { getDisplayNearestPoint: () => ({ workArea: { x: 0, y: 0, width: 1200, height: 800 } }) },
            auth: { username: '', isLoggedIn: false, on() {} }, apiProxy: {}, userDataDir });
        controller.store.savePreferences({ desiredEnabled: true, replyBubbles: true });
        controller.restorePlacement = () => ({ x: 500, y: 500 });
        controller.startPolling = () => {};
        assert.equal(controller.show().ok, true);
        controller.showReplyBubble('测试回复');
        const bubble = controller.bubbleWindow;
        controller.approvals = [{ id: 'approval' }];
        assert.equal(controller.openApproval().ok, true);
        for (const window of [controller.petWindow, bubble, controller.approvalWindow]) {
            assert.equal(window.options.fullscreenable, false);
            assert.deepEqual(window.workspaceOptions, [true, { visibleOnFullScreen: true, skipTransformProcessType: true }]);
        }
        assert.equal(controller.petWindow.options.width, 160);
        assert.equal(controller.petWindow.options.height, 202);
        controller.platform = 'linux';
        const other = new FakeWindow({});
        controller.prepareOverlayWindow(other);
        assert.equal(other.workspaceOptions, undefined);
    } finally { fs.rmSync(userDataDir, { recursive: true, force: true }); }
});

test('桌宠点击打开对话时，页面加载完成后会显示聊天窗口', async () => {
    const userDataDir = fs.mkdtempSync(path.join(os.tmpdir(), 'glados-pet-chat-'));
    class FakeWindow extends EventEmitter {
        constructor() {
            super();
            this.destroyed = false;
            this.shown = false;
            this.focused = false;
            this.webContents = { setWindowOpenHandler() {}, send() {} };
        }
        isDestroyed() { return this.destroyed; }
        loadFile() { return Promise.resolve(); }
        show() { this.shown = true; }
        focus() { this.focused = true; }
    }
    try {
        const controller = new PetController({
            app: { getPath: () => userDataDir },
            BrowserWindowClass: FakeWindow,
            auth: { username: '', isLoggedIn: false, on() {} },
            apiProxy: {},
            mainWindow: null,
            userDataDir,
        });
        const result = controller.openChat();
        assert.equal(result.ok, true);
        await new Promise((resolve) => setImmediate(resolve));
        assert.equal(controller.chatWindow.shown, true);
        assert.equal(controller.chatWindow.focused, true);
    } finally {
        fs.rmSync(userDataDir, { recursive: true, force: true });
    }
});

test('桌宠窗口按webContents id自动识别角色，不要求renderer对象引用相同', () => {
    const userDataDir = fs.mkdtempSync(path.join(os.tmpdir(), 'glados-pet-sender-'));
    class FakeWindow extends EventEmitter {
        constructor() { super(); this.destroyed = false; this.webContents = { id: 42, setWindowOpenHandler() {} }; }
        isDestroyed() { return this.destroyed; }
    }
    try {
        const controller = new PetController({
            app: { getPath: () => userDataDir },
            BrowserWindowClass: FakeWindow,
            auth: { username: '', isLoggedIn: false, on() {} },
            apiProxy: {},
            mainWindow: null,
            userDataDir,
        });
        controller.petWindow = new FakeWindow();
        controller.petWindow.webContents.id = 42;
        assert.equal(controller.senderRole({ id: 42 }), 'pet');
        assert.equal(controller.senderRole({ id: 43 }), '');
    } finally {
        fs.rmSync(userDataDir, { recursive: true, force: true });
    }
});

test('桌宠恢复绑定会话的完整历史，并丢弃切换账号前的异步结果', async () => {
    const userDataDir = fs.mkdtempSync(path.join(os.tmpdir(), 'glados-pet-history-'));
    try {
        const auth = { username: 'alice', isLoggedIn: true, on() {} };
        const controller = new PetController({ app: { getPath: () => userDataDir }, auth, apiProxy: {}, userDataDir });
        controller.store.saveBinding('alice', { sessionId: 'pet-alice' });
        controller.apiJson = async () => Array.from({ length: 12 }, (_, i) => ({ role: i % 2 ? 'assistant' : 'user', content: `message ${i}` }));
        await controller.refreshHistory();
        assert.deepEqual(controller.state().projection.map((item) => item.text), Array.from({ length: 12 }, (_, i) => `message ${i}`));
        let resolveHistory;
        controller.apiJson = () => new Promise((resolve) => { resolveHistory = resolve; });
        const pending = controller.refreshHistory();
        auth.username = 'bob';
        await controller.onAccountChanged('bob');
        resolveHistory([{ role: 'user', content: 'private' }]);
        await pending;
        assert.deepEqual(controller.state().projection, []);
    } finally { fs.rmSync(userDataDir, { recursive: true, force: true }); }
});

test('皮肤和动作包独立安装、切换、播放和停用', async () => {
    const userDataDir = fs.mkdtempSync(path.join(os.tmpdir(), 'glados-pet-packages-'));
    try {
        const controller = new PetController({ app: { getPath: () => userDataDir }, auth: { username: '', isLoggedIn: false, on() {} }, apiProxy: {}, userDataDir });
        const original = controller.state().installed.active;
        const skinDir = path.join(userDataDir, 'skin');
        fs.cpSync(path.join(__dirname, '../../pet-fixtures/skin-demo'), skinDir, { recursive: true });
        const skinPath = path.join(skinDir, 'skin.json');
        const skin = JSON.parse(fs.readFileSync(skinPath));
        skin.id = 'another-skin';
        fs.writeFileSync(skinPath, JSON.stringify(skin));
        assert.equal((await controller.importPackage(skinDir, 'action-pack')).ok, false);
        assert.equal((await controller.importPackage(skinDir, 'skin')).ok, true);
        assert.equal(controller.state().installed.active.skin, original.skin);
        assert.equal((await controller.importPackage(skinDir, 'skin')).error.code, 'ALREADY_INSTALLED');

        const packDir = path.join(userDataDir, 'pack');
        fs.cpSync(path.join(__dirname, '../../pet-fixtures/action-pack-demo'), packDir, { recursive: true });
        const packPath = path.join(packDir, 'action-pack.json');
        const importedPack = JSON.parse(fs.readFileSync(packPath));
        importedPack.id = 'another-pack';
        fs.writeFileSync(packPath, JSON.stringify(importedPack));
        assert.equal((await controller.importPackage(packDir, 'action-pack')).ok, true);
        assert.equal(controller.state().installed.actionPacks.find((item) => item.id === importedPack.id).enabled, false);
        assert.equal(controller.setActionPackEnabled({ id: importedPack.id, version: importedPack.version, enabled: true }).ok, true);
        assert.equal(controller.state().runtimeSkin.actions.filter((item) => item.name === 'cheer').length, 2);
        assert.equal(controller.removePackage({ kind: 'action-pack', id: importedPack.id, version: importedPack.version }).ok, true);

        const pack = controller.state().installed.actionPacks[0];
        const action = controller.state().runtimeSkin.actions.find((item) => item.name === 'cheer');
        assert.ok(action);
        const sent = [];
        controller.petWindow = { isDestroyed: () => false, webContents: { send: (...args) => sent.push(args) } };
        assert.equal(controller.handleManagement('play', { actionKey: action.key }).ok, true);
        assert.ok(sent.some(([channel, payload]) => channel === 'pet:play' && payload.actionKey === action.key));
        assert.equal(controller.setActionPackEnabled({ id: pack.id, version: pack.version, enabled: false }).ok, true);
        assert.equal(controller.state().runtimeSkin.actions.length, 0);
        assert.equal(controller.handleManagement('play', { actionKey: action.key }).ok, false);
        assert.equal(controller.activatePackage({ kind: 'skin', id: skin.id, version: skin.version }).ok, true);
        assert.equal(controller.state().installed.active.skin, skin.id);
        assert.equal(controller.state().installed.actionPacks[0].compatibilityError, '不适用于当前皮肤');
        assert.equal(controller.setActionPackEnabled({ id: pack.id, version: pack.version, enabled: true }).ok, false);
        assert.equal(controller.removePackage({ kind: 'skin', id: skin.id, version: skin.version }).error.code, 'IN_USE');
        assert.equal(controller.activatePackage({ kind: 'skin', id: original.skin, version: original.skinVersion }).ok, true);
        assert.equal(controller.removePackage({ kind: 'skin', id: skin.id, version: skin.version }).ok, true);
        assert.equal(controller.setActionPackEnabled({ id: pack.id, version: pack.version, enabled: true }).ok, true);
        assert.ok(controller.state().runtimeSkin.actions.find((item) => item.name === 'cheer'));
    } finally { fs.rmSync(userDataDir, { recursive: true, force: true }); }
});

test('回复气泡只接收当前请求的可见文本并在关闭时清理', async () => {
    const userDataDir = fs.mkdtempSync(path.join(os.tmpdir(), 'glados-pet-bubble-'));
    class FakeWindow extends EventEmitter {
        constructor(options) { super(); this.bounds = options; this.webContents = new EventEmitter(); this.webContents.send = (_channel, text) => { this.text = text; }; this.webContents.setWindowOpenHandler = () => {}; this.destroyed = false; }
        isDestroyed() { return this.destroyed; }
        isVisible() { return true; }
        setIgnoreMouseEvents() {}
        setBounds(bounds) { this.bounds = bounds; }
        showInactive() { this.shown = true; }
        hide() { this.shown = false; }
        loadFile() { return Promise.resolve(); }
        destroy() { this.destroyed = true; this.emit('closed'); }
    }
    try {
        const controller = new PetController({ app: { getPath: () => userDataDir }, BrowserWindowClass: FakeWindow,
            screenApi: { getDisplayNearestPoint: () => ({ workArea: { x: 0, y: 0, width: 1200, height: 800 } }) },
            auth: { username: 'alice', isLoggedIn: true, on() {} }, userDataDir,
            apiProxy: { abort() {}, request: async (sender) => {
                sender.send('api:chunk', { chunk: Buffer.from('data: {"type":"THINKING","content":"secret"}\n\ndata: {"type":"CONTENT","content":"你好"}\n\ndata: [DONE]\n\n') });
                return { ok: true };
            } },
        });
        controller.petWindow = { isDestroyed: () => false, isVisible: () => true, getBounds: () => ({ x: 500, y: 500, width: 160, height: 176 }), webContents: { send() {} } };
        controller.chatWindow = { isDestroyed: () => false, isVisible: () => true, getBounds: () => ({ x: 450, y: 380, width: 380, height: 110 }), webContents: { send() {} } };
        controller.request = { apiId: 'current', requestId: 'r1', content: '' };
        await controller.stream('current', '/api/chat/stream', {});
        assert.equal(controller.bubbleText, '你好');
        const longReply = '开始 ' + '长内容'.repeat(3000) + ' 结束';
        controller.showReplyBubble(longReply);
        assert.equal(controller.bubbleText, longReply);
        controller.setBubbleHovered(true);
        assert.equal(controller.bubbleTimer, null);
        controller.setBubbleHovered(false);
        assert.ok(controller.bubbleTimer);
        controller.showReplyBubble('你好');
        assert.ok(controller.bubbleWindow.bounds.x >= 660);
        controller.bubbleWindow.webContents.emit('did-finish-load');
        assert.equal(controller.bubbleWindow.text, '你好');
        assert.equal(controller.bubbleWindow.shown, true);
        await controller.onAccountChanged('bob');
        assert.equal(controller.bubbleWindow, null);
        assert.equal(controller.bubbleText, '');
    } finally { fs.rmSync(userDataDir, { recursive: true, force: true }); }
});

test('会话历史首次加载不弹气泡，后续新回复出现一次', async () => {
    const userDataDir = fs.mkdtempSync(path.join(os.tmpdir(), 'glados-pet-bubble-history-'));
    try {
        const controller = new PetController({ app: { getPath: () => userDataDir }, auth: { username: 'alice', isLoggedIn: true, on() {} }, apiProxy: {}, userDataDir });
        controller.store.saveBinding('alice', { sessionId: 'pet-test' });
        let history = [{ role: 'assistant', content: '旧回复', messageId: 'old' }];
        const bubbles = [];
        controller.apiJson = async () => history;
        controller.showReplyBubble = (text) => bubbles.push(text);
        await controller.refreshHistory();
        assert.deepEqual(bubbles, []);
        history = [...history, { role: 'user', content: '问题', messageId: 'user' }, { role: 'assistant', content: '新回复', messageId: 'new' }];
        await controller.refreshHistory();
        await controller.refreshHistory();
        assert.deepEqual(bubbles, ['新回复']);
    } finally { fs.rmSync(userDataDir, { recursive: true, force: true }); }
});
