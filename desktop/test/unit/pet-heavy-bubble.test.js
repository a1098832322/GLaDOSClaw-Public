const test = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const os = require('node:os');
const path = require('node:path');
const { EventEmitter } = require('node:events');
const { PetController } = require('../../main/pet/controller');

/**
 * 重量级档回复气泡。
 *
 * 背景：Shimeji 是独立 Java 进程，GLaDOS 没有 petWindow 可参考，
 * 气泡定位只能靠桥上报的角色坐标（shimejiMascots 缓存，来自 /status 的 mascots）。
 * 修复前 bubblePosition() 在 petWindow 为 null 时直接返回 null，
 * showReplyBubble() 第一行也因 !this.petWindow 提前 return——气泡永不出现。
 */

function makeHeavyController() {
    const userDataDir = fs.mkdtempSync(path.join(os.tmpdir(), 'glados-pet-heavy-bubble-'));
    class FakeWindow extends EventEmitter {
        constructor(options) { super(); this.options = options; this.webContents = new EventEmitter(); this.webContents.setWindowOpenHandler = () => {}; this.webContents.send = () => {}; this.bounds = null; }
        isDestroyed() { return false; }
        isVisible() { return true; }
        getBounds() { return { x: 0, y: 0, width: 100, height: 100 }; }
        setBounds(bounds) { this.bounds = bounds; }
        loadFile() { return Promise.resolve(); }
        showInactive() {}
        destroy() { this.emit('closed'); }
    }
    const controller = new PetController({
        app: { getPath: () => userDataDir },
        BrowserWindowClass: FakeWindow,
        platform: 'darwin',
        screenApi: { getDisplayNearestPoint: () => ({ workArea: { x: 0, y: 0, width: 1200, height: 800 } }) },
        auth: { username: '', isLoggedIn: false, on() {} },
        apiProxy: {},
        userDataDir,
    });
    controller.store.savePreferences({ mode: 'heavy', desiredEnabled: true, replyBubbles: true });
    controller.shimeji = { state: 'running', getStatus: async () => ({ ok: true, status: { mascots: [{ x: 300, y: 400, width: 128, height: 128 }] } }) };
    controller.startPolling = () => {};
    return { controller, cleanup: () => fs.rmSync(userDataDir, { recursive: true, force: true }) };
}

test('重量级档 bubblePosition 使用桥上报的角色坐标定位', async () => {
    const { controller, cleanup } = makeHeavyController();
    try {
        await controller.refreshShimejiMascots();
        assert.equal(controller.shimejiMascots.length, 1);
        const bounds = controller.bubblePosition();
        assert.ok(bounds, '重档下气泡必须有定位');
        // 角色在 (300,400,128,128)，气泡应出现在角色上方（y 小于角色 y）
        assert.ok(bounds.y < 400, `气泡应在角色上方，实际 y=${bounds.y}`);
        assert.ok(bounds.width > 0 && bounds.height > 0);
    } finally { cleanup(); }
});

test('重量级档 showReplyBubble 不再因缺 petWindow 提前 return', async () => {
    const { controller, cleanup } = makeHeavyController();
    try {
        await controller.refreshShimejiMascots();
        controller.showReplyBubble('你好，重量级桌宠');
        assert.ok(controller.bubbleWindow, '重档下应创建气泡窗口');
        assert.equal(controller.bubbleText, '你好，重量级桌宠');
    } finally { cleanup(); }
});

test('重量级档无角色坐标时不弹气泡（不崩）', async () => {
    const { controller, cleanup } = makeHeavyController();
    try {
        controller.shimejiMascots = [];
        controller.showReplyBubble('没有坐标');
        assert.equal(controller.bubbleWindow, null);
    } finally { cleanup(); }
});

test('切回轻量级档后 bubblePosition 不再用 mascots（无 petWindow 时返回 null）', async () => {
    const { controller, cleanup } = makeHeavyController();
    try {
        controller.shimejiMascots = [{ x: 300, y: 400, width: 128, height: 128 }];
        controller.store.savePreferences({ mode: 'light' });
        // 轻量级档 petWindow 为 null（测试未 show），气泡不应再定位到 Shimeji 坐标
        assert.equal(controller.bubblePosition(), null);
    } finally { cleanup(); }
});
test('角色移动后气泡窗口跟随重排（坐标变化触发 positionBubble）', async () => {
    const { controller, cleanup } = makeHeavyController();
    try {
        // 先有气泡
        controller.shimejiMascots = [{ x: 300, y: 400, width: 128, height: 128 }];
        controller.showReplyBubble('跟随测试');
        const bubble = controller.bubbleWindow;
        assert.ok(bubble, '气泡应已创建');
        // 手动触发一次初始定位（did-finish-load 在单测里不触发）
        controller.positionBubble();
        const before = bubble.bounds;
        assert.ok(before, '初始定位后应有 bounds');
        // 角色移动（x 从 300 变 500）
        controller.shimeji = { state: 'running', getStatus: async () => ({ ok: true, status: { mascots: [{ x: 500, y: 400, width: 128, height: 128 }] } }) };
        await controller.refreshShimejiMascots();
        assert.ok(bubble.bounds, '气泡应被重新 setBounds');
        assert.notDeepEqual(bubble.bounds, before, '坐标变化后气泡位置应更新');
        assert.ok(bubble.bounds.x > before.x, `气泡应右移跟随角色，before.x=${before.x} after.x=${bubble.bounds.x}`);
    } finally { cleanup(); }
});

test('角色未移动时气泡不重复重排', async () => {
    const { controller, cleanup } = makeHeavyController();
    try {
        controller.shimejiMascots = [{ x: 300, y: 400, width: 128, height: 128 }];
        controller.showReplyBubble('不动测试');
        const bubble = controller.bubbleWindow;
        bubble.bounds = null;
        // 坐标没变
        await controller.refreshShimejiMascots();
        assert.equal(bubble.bounds, null, '坐标未变化不应触发 setBounds');
    } finally { cleanup(); }
});

test('move 事件更新坐标缓存并实时重排气泡', async () => {
    const { controller, cleanup } = makeHeavyController();
    try {
        controller.shimejiMascots = [{ x: 300, y: 400, width: 128, height: 128 }];
        controller.showReplyBubble('move 事件跟随');
        const bubble = controller.bubbleWindow;
        controller.positionBubble();
        const before = bubble.bounds;
        assert.ok(before, '初始定位后应有 bounds');
        // 模拟 move 事件（角色右移 200px）
        controller.applyShimejiMove({ x: 500, y: 400, width: 128, height: 128 });
        assert.equal(controller.shimejiMascots[0].x, 500, '缓存应更新为事件坐标');
        assert.ok(bubble.bounds.x > before.x, `气泡应实时右移，before.x=${before.x} after.x=${bubble.bounds.x}`);
    } finally { cleanup(); }
});

test('move 事件坏 payload 被忽略，不崩', async () => {
    const { controller, cleanup } = makeHeavyController();
    try {
        controller.shimejiMascots = [{ x: 300, y: 400, width: 128, height: 128 }];
        controller.applyShimejiMove(null);
        controller.applyShimejiMove({ x: 'abc' });
        controller.applyShimejiMove({});
        assert.equal(controller.shimejiMascots[0].x, 300, '坏 payload 不应改动缓存');
    } finally { cleanup(); }
});
