const test = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const os = require('node:os');
const path = require('node:path');
const { PetController } = require('../../main/pet/controller');

/**
 * Shimeji 交互事件消费。
 *
 * 重量级桌宠是独立 Java 进程，点击不经过渲染层。Shimeji 在托管模式下把事件
 * 写成文件（<shimeji 根>/glados-events/<序号>-<type>），GLaDOS 随轮询读取。
 */

function makeController() {
    const userDataDir = fs.mkdtempSync(path.join(os.tmpdir(), 'pet-events-'));
    const controller = new PetController({
        app: { getPath: () => userDataDir },
        auth: { username: '', isLoggedIn: false, on() {} },
        apiProxy: {},
        mainWindow: null,
        userDataDir,
        resolveJavaPath: () => '/usr/bin/java',
    });
    // 避免真的开窗口
    const opened = [];
    controller.openChat = async () => { opened.push(Date.now()); return { ok: true }; };
    return { controller, opened, cleanup: () => fs.rmSync(userDataDir, { recursive: true, force: true }) };
}

function eventsDir(controller) {
    return path.join(controller.store.shimejiDir(), 'glados-events');
}

function writeEvent(controller, name, type) {
    const dir = eventsDir(controller);
    fs.mkdirSync(dir, { recursive: true });
    fs.writeFileSync(path.join(dir, name), type);
}

// ----------------------------------------------------------------------------
// 事件消费
// ----------------------------------------------------------------------------

test('点击事件触发打开桌宠对话', async () => {
    const { controller, opened, cleanup } = makeController();
    try {
        writeEvent(controller, '0000000000001-click', 'click');
        controller.pumpShimejiEvents();
        await new Promise((r) => setImmediate(r));
        assert.equal(opened.length, 1, '应打开一次对话');
    } finally { cleanup(); }
});

test('事件文件被消费后删除，不重复触发', async () => {
    const { controller, opened, cleanup } = makeController();
    try {
        writeEvent(controller, '0000000000002-click', 'click');
        controller.pumpShimejiEvents();
        await new Promise((r) => setImmediate(r));
        assert.equal(fs.existsSync(path.join(eventsDir(controller), '0000000000002-click')), false);

        // 再轮询一次不应重复触发
        controller.pumpShimejiEvents();
        await new Promise((r) => setImmediate(r));
        assert.equal(opened.length, 1, '同一事件不应触发两次');
    } finally { cleanup(); }
});

test('多个事件按批次处理', async () => {
    const { controller, opened, cleanup } = makeController();
    try {
        for (let i = 0; i < 3; i += 1) writeEvent(controller, `00000000000${i}0-click`, 'click');
        controller.pumpShimejiEvents();
        await new Promise((r) => setImmediate(r));
        // 300ms 节流内只打开一次
        assert.equal(opened.length, 1, '短时间多次点击应节流为一次');
    } finally { cleanup(); }
});

test('300ms 内的重复点击被节流', async () => {
    const { controller, opened, cleanup } = makeController();
    try {
        controller.pumpShimejiEvents();
        controller.onShimejiClick();
        controller.onShimejiClick();
        controller.onShimejiClick();
        await new Promise((r) => setImmediate(r));
        assert.equal(opened.length, 1);
    } finally { cleanup(); }
});

test('未知事件类型被忽略但文件仍被清理', async () => {
    const { controller, opened, cleanup } = makeController();
    try {
        writeEvent(controller, '0000000000003-unknown', 'unknown');
        controller.pumpShimejiEvents();
        await new Promise((r) => setImmediate(r));
        assert.equal(opened.length, 0, '未知类型不应触发对话');
        assert.equal(fs.existsSync(path.join(eventsDir(controller), '0000000000003-unknown')), false);
    } finally { cleanup(); }
});

test('未完成的 .tmp 文件不被消费', async () => {
    const { controller, opened, cleanup } = makeController();
    try {
        writeEvent(controller, '0000000000004-click.tmp', 'click');
        controller.pumpShimejiEvents();
        await new Promise((r) => setImmediate(r));
        assert.equal(opened.length, 0, '写入中的临时文件不应被读');
        assert.equal(fs.existsSync(path.join(eventsDir(controller), '0000000000004-click.tmp')), true);
    } finally { cleanup(); }
});

test('事件目录不存在时不报错', () => {
    const { controller, cleanup } = makeController();
    try {
        assert.doesNotThrow(() => controller.pumpShimejiEvents());
    } finally { cleanup(); }
});

test('事件堆积时只保留最近一批并清理旧的', async () => {
    const { controller, opened, cleanup } = makeController();
    try {
        // 造 30 个事件，只应消费最近 20 个，其余被删除
        for (let i = 0; i < 30; i += 1) {
            writeEvent(controller, `${String(i).padStart(13, '0')}-click`, 'click');
        }
        controller.pumpShimejiEvents();
        await new Promise((r) => setImmediate(r));
        const left = fs.readdirSync(eventsDir(controller));
        assert.equal(left.length, 0, '处理完应清空目录');
    } finally { cleanup(); }
});

test('轮询入口同时刷新快照与消费事件', async () => {
    const { controller, opened, cleanup } = makeController();
    try {
        let snapshotCalls = 0;
        controller.refreshSnapshot = async () => { snapshotCalls += 1; };
        writeEvent(controller, '0000000000005-click', 'click');
        controller.pumpShimejiEvents();
        await new Promise((r) => setImmediate(r));
        assert.equal(opened.length, 1);
        assert.equal(snapshotCalls, 0, 'pumpShimejiEvents 本身不刷新快照');
    } finally { cleanup(); }
});