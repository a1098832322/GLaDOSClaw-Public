// Run with Electron: electron desktop/test/integration/export-native.js /tmp/glados-export-check
const { app, BrowserWindow } = require('electron');
const fs = require('node:fs');
const path = require('node:path');
const assert = require('node:assert/strict');
const { createChatExporter } = require('../../main/chat-export');

app.whenReady().then(async () => {
    const output = process.argv[2];
    assert.ok(output, 'Provide a temporary output directory');
    fs.mkdirSync(output, { recursive: true });
    const parent = new BrowserWindow({ show: false });
    let destination;
    const exporter = createChatExporter({ BrowserWindow, rendererDir: path.resolve(__dirname, '../../renderer'),
        dialog: { showSaveDialog: async () => ({ filePath: destination, canceled: false }) } });
    const payload = { title: '导出验证：中文、代码与表格', assets: {}, messages: [
        { role: 'user', content: '请保留 Markdown **原文** 与中文。', attachments: [], createdAt: 1793000000000 },
        { role: 'assistant', content: '# 回答\n\n```js\nconst answer = 42;\n```\n\n| 项目 | 状态 |\n| --- | --- |\n| 导出 | 正常 |\n\n' + '完整内容验证。\n\n'.repeat(120) + 'FINAL-MESSAGE-MARKER', attachments: [] },
    ] };
    for (const format of ['markdown', 'png', 'pdf']) {
        destination = path.join(output, 'conversation.' + (format === 'markdown' ? 'md' : format));
        const result = await exporter(parent, { ...payload, format });
        assert.equal(result.ok, true, result.error);
        const data = fs.readFileSync(destination);
        assert.ok(data.length > 100);
        if (format === 'markdown') assert.match(data.toString('utf8'), /FINAL-MESSAGE-MARKER/);
        if (format === 'png') {
            assert.equal(data.subarray(1, 4).toString(), 'PNG');
            assert.equal(data.readUInt32BE(16), 1040);
            assert.ok(data.readUInt32BE(20) > 800, 'Long image must include content beyond the viewport');
        }
        if (format === 'pdf') assert.equal(data.subarray(0, 5).toString(), '%PDF-');
        console.log('PASS native export:', format, data.length, 'bytes');
    }
    app.exit(0);
}).catch((error) => { console.error(error); app.exit(1); });
