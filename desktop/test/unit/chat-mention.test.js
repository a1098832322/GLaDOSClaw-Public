const test = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');

const source = fs.readFileSync(path.join(__dirname, '../../renderer/js/pages/chat-mention.js'), 'utf8');

test('文件提及在中文输入法组合态结束后重新查询，不会被 interim input 关闭', () => {
    assert.match(source, /addEventListener\('compositionstart', onCompositionStart\)/);
    assert.match(source, /addEventListener\('compositionend', onCompositionEnd\)/);
    assert.match(source, /if \(composing \|\| \(e && e\.isComposing\)\) return;/);
    assert.match(source, /function onCompositionEnd\(\) \{[\s\S]*onInput\(\{ isComposing: false \}\);/);
    assert.doesNotMatch(source, /if \(e && e\.isComposing\) \{ close\(\); return; \}/);
});
