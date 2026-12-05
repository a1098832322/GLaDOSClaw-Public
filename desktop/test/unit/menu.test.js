const test = require('node:test');
const assert = require('node:assert/strict');

const { applicationMenuTemplate } = require('../../main/menu');

function labels(items) {
    return items.filter((item) => item && item.label).map((item) => item.label);
}

test('macOS menu uses GLaDOS branding and omits Electron-only editing extras', () => {
    const calls = [];
    const menu = applicationMenuTemplate({
        platform: 'darwin',
        onNewConversation: () => calls.push('new'),
        onOpenAssistant: () => calls.push('assistant'),
        onOpenHelp: () => calls.push('help'),
    });
    assert.equal(menu[0].label, 'GLaDOS');
    assert.deepEqual(labels(menu), ['GLaDOS', '文件', '编辑', '视图', '窗口', '帮助']);
    const edit = menu.find((item) => item.label === '编辑').submenu;
    assert.deepEqual(labels(edit), ['撤销', '重做', '剪切', '拷贝', '粘贴', '全选']);
    assert.equal(edit.some((item) => /替换|语音|听写|表情/.test(item.label || '')), false);
    menu.find((item) => item.label === '文件').submenu[0].click();
    const help = menu.find((item) => item.label === '帮助').submenu;
    assert.equal(help[0].label, '打开使用助手');
    assert.equal(help[0].accelerator, 'CommandOrControl+Shift+A');
    help[0].click();
    help[2].click();
    assert.deepEqual(calls, ['new', 'assistant', 'help']);
});

test('non-macOS menu keeps the app menu out of the menu bar', () => {
    const menu = applicationMenuTemplate({ platform: 'win32' });
    assert.equal(menu.some((item) => item.label === 'GLaDOS'), false);
    assert.deepEqual(labels(menu), ['文件', '编辑', '视图', '窗口', '帮助']);
});
