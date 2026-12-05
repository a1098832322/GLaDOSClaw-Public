const test = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');

const source = fs.readFileSync(path.join(__dirname, '../../renderer/js/pages/chat-composer.js'), 'utf8');

test('native chat attachment picker includes Markdown extensions', () => {
    assert.match(source, /extensions: \[[^\]]*'md', 'markdown'/);
    assert.match(source, /accept: '\.png,[^']*\.md,\.markdown/);
    assert.match(source, /md: 'text\/markdown', markdown: 'text\/markdown'/);
});
