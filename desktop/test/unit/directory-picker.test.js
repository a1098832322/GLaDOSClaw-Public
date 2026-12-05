const test = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const { createDirectoryPicker, logDirectoryPick } = require('../../main/directory-picker');

const source = fs.readFileSync(path.join(__dirname, '../../main/directory-picker.js'), 'utf8');

/** 记录 showOpenDialog 的入参，并按需延迟返回。 */
function fakeDialog(result, { delayMs = 0 } = {}) {
    const calls = [];
    const showOpenDialog = async (owner, options) => {
        calls.push({ owner, options });
        if (delayMs) await new Promise((resolve) => setTimeout(resolve, delayMs));
        return result;
    };
    return { calls, showOpenDialog };
}

test('Windows 选择目录走 Electron 原生对话框，不再启动 PowerShell 子进程', async () => {
    const dialog = fakeDialog({ canceled: false, filePaths: ['C:\\work\\project'] });
    const pick = createDirectoryPicker({ platform: 'win32', getOwner: () => 'owner', showOpenDialog: dialog.showOpenDialog });

    assert.deepEqual(await pick('C:\\work\\project'), { ok: true, path: 'C:\\work\\project' });
    assert.equal(dialog.calls.length, 1);
    assert.equal(dialog.calls[0].owner, 'owner');
    assert.deepEqual(dialog.calls[0].options, { properties: ['openDirectory'], defaultPath: 'C:\\work\\project' });
});

test('源码里不再保留 PowerShell 选择器与子进程依赖', () => {
    // 回归闸：WinForms FolderBrowserDialog 会在 UI 线程同步枚举整棵目录树，
    // 巨型目录下卡死主进程；任何人把它加回来都应该先失败在这条断言上。
    // 注释里会保留这段历史说明，所以先剥掉注释再断言。
    const code = source.replace(/\/\*[\s\S]*?\*\//g, '').replace(/(^|[^:])\/\/.*$/gm, '$1');
    assert.doesNotMatch(code, /powershell/i);
    assert.doesNotMatch(code, /child_process/);
    assert.doesNotMatch(code, /FolderBrowserDialog/);
    assert.doesNotMatch(code, /spawn\s*\(/);
});

test('用户取消原生对话框返回空路径', async () => {
    const dialog = fakeDialog({ canceled: true, filePaths: [] });
    const pick = createDirectoryPicker({ platform: 'win32', showOpenDialog: dialog.showOpenDialog });
    assert.deepEqual(await pick('D:\\data'), { ok: true, path: '' });
});

test('没有 defaultPath 时不给 Electron 传空字符串', async () => {
    const dialog = fakeDialog({ canceled: false, filePaths: ['/tmp/project'] });
    const pick = createDirectoryPicker({ platform: 'darwin', showOpenDialog: dialog.showOpenDialog });
    await pick('');
    assert.deepEqual(dialog.calls[0].options, { properties: ['openDirectory'] });
});

test('macOS 行为与改动前一致：原生对话框 + defaultPath 透传', async () => {
    const dialog = fakeDialog({ canceled: false, filePaths: ['/tmp/project'] });
    const pick = createDirectoryPicker({ platform: 'darwin', getOwner: () => 'owner', showOpenDialog: dialog.showOpenDialog });

    assert.deepEqual(await pick('/tmp/previous'), { ok: true, path: '/tmp/project' });
    assert.deepEqual(dialog.calls[0], {
        owner: 'owner',
        options: { properties: ['openDirectory'], defaultPath: '/tmp/previous' },
    });
});

test('Windows 对话框超时未返回时提示改用应用内浏览，但不改写返回值', async () => {
    const dialog = fakeDialog({ canceled: false, filePaths: ['C:\\slow'] }, { delayMs: 30 });
    const slow = [];
    const pick = createDirectoryPicker({
        platform: 'win32',
        showOpenDialog: dialog.showOpenDialog,
        slowHintMs: 10,
        onSlow: (payload) => slow.push(payload),
    });

    assert.deepEqual(await pick('C:\\slow'), { ok: true, path: 'C:\\slow' });
    assert.equal(slow.length, 1);
    assert.ok(slow[0].elapsedMs >= 10, `elapsedMs=${slow[0].elapsedMs}`);
    assert.equal(slow[0].defaultPath, 'C:\\slow');
});

test('对话框及时返回时不会发出超时提示', async () => {
    const dialog = fakeDialog({ canceled: false, filePaths: ['C:\\fast'] });
    const slow = [];
    const pick = createDirectoryPicker({
        platform: 'win32',
        showOpenDialog: dialog.showOpenDialog,
        slowHintMs: 20,
        onSlow: (payload) => slow.push(payload),
    });

    await pick('');
    await new Promise((resolve) => setTimeout(resolve, 40));
    assert.equal(slow.length, 0);
});

test('超时提示只在 Windows 生效', async () => {
    const dialog = fakeDialog({ canceled: false, filePaths: ['/tmp/slow'] }, { delayMs: 25 });
    const slow = [];
    const pick = createDirectoryPicker({
        platform: 'darwin',
        showOpenDialog: dialog.showOpenDialog,
        slowHintMs: 5,
        onSlow: (payload) => slow.push(payload),
    });

    await pick('');
    assert.equal(slow.length, 0);
});

test('缺少 showOpenDialog 时立即报错，避免静默失效', () => {
    assert.throws(() => createDirectoryPicker({ platform: 'win32' }), TypeError);
});

test('选择记录写入壳日志，且只接受已知的选择方式', () => {
    const lines = [];
    const original = console.log;
    console.log = (...args) => lines.push(args.join(' '));
    try {
        logDirectoryPick({ method: 'browse', path: 'D:\\Projects', elapsedMs: 12.7, fallback: true });
        logDirectoryPick({ method: 'eval', path: null, elapsedMs: Number.NaN });
        logDirectoryPick(null);
    } finally {
        console.log = original;
    }

    assert.equal(lines[0], '[dialog] 目录选择 method=browse ms=13 fallback=1 path=D:\\Projects');
    assert.equal(lines[1], '[dialog] 目录选择 method=unknown ms=0 path=(未选择)');
    assert.equal(lines[2], '[dialog] 目录选择 method=unknown ms=0 path=(未选择)');
});
