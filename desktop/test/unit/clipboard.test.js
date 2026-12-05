const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const test = require('node:test');
const vm = require('node:vm');

const source = fs.readFileSync(path.join(__dirname, '../../renderer/js/core/clipboard.js'), 'utf8');

function load({ bridge, navigator = {}, document = {} } = {}) {
    const context = {
        window: { Desk: {}, glaDOS: bridge },
        navigator,
        document,
    };
    vm.runInNewContext(source, context, { filename: 'clipboard.js' });
    return context.window.Desk.clipboard;
}

test('desktop clipboard prefers the Electron main-process bridge', async () => {
    let nativeValue = null;
    let browserCalled = false;
    const clipboard = load({
        bridge: { writeClipboardText: async (value) => { nativeValue = value; return { ok: true }; } },
        navigator: { clipboard: { writeText: async () => { browserCalled = true; } } },
    });

    await clipboard.writeText('来自桌面应用的复制内容');
    assert.equal(nativeValue, '来自桌面应用的复制内容');
    assert.equal(browserCalled, false);
});

test('browser clipboard remains available when no desktop bridge exists', async () => {
    let browserValue = null;
    const clipboard = load({
        navigator: { clipboard: { writeText: async (value) => { browserValue = value; } } },
    });

    await clipboard.writeText('浏览器预览内容');
    assert.equal(browserValue, '浏览器预览内容');
});
