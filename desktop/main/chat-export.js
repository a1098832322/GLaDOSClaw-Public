// Native conversation export. Only structured text/data images enter the isolated render window.
const fs = require('node:fs/promises');
const path = require('node:path');

const FORMATS = { png: 'PNG 长图', pdf: 'PDF 文档', markdown: 'Markdown 文档' };
const EXTENSIONS = { png: 'png', pdf: 'pdf', markdown: 'md' };
const PNG_WIDTH = 1040;
const MAX_PNG_HEIGHT = 30000;

function validateExport(input) {
    if (!input || !Object.hasOwn(FORMATS, input.format) || !Array.isArray(input.messages)
        || !input.messages.length || input.messages.length > 10000) {
        throw new Error('请选择消息和有效的导出格式。');
    }
    const dataImage = (value) => typeof value === 'string' && /^data:image\/(png|jpeg|gif|webp);base64,[A-Za-z0-9+/=\s]+$/i.test(value);
    const assets = {};
    for (const [key, value] of Object.entries(input.assets || {})) {
        if (!key.startsWith('/api/') && !key.startsWith('blob:')) throw new Error('导出图片地址无效。');
        if (!dataImage(value)) throw new Error('导出图片格式无效。');
        assets[key] = value;
    }
    const messages = input.messages.map((message) => {
        if (!message || !['user', 'assistant'].includes(message.role) || typeof message.content !== 'string') {
            throw new Error('导出消息格式无效。');
        }
        const attachments = (Array.isArray(message.attachments) ? message.attachments : []).map((attachment) => {
            if (attachment.data && !dataImage(attachment.data)) throw new Error('导出附件图片格式无效。');
            return { name: String(attachment.name || '附件').slice(0, 300), data: attachment.data || '' };
        });
        return { role: message.role, content: message.content, createdAt: typeof message.createdAt === 'number' || typeof message.createdAt === 'string' ? message.createdAt : '', attachments };
    });
    return { format: input.format, title: String(input.title || '对话').slice(0, 300), messages, assets };
}

function filename(title) {
    const safe = String(title).replace(/[<>:"/\\|?*\x00-\x1f]/g, '_').replace(/[. ]+$/g, '').slice(0, 80) || '对话';
    return /^(CON|PRN|AUX|NUL|COM[1-9]|LPT[1-9])(?:\.|$)/i.test(safe) ? '_' + safe : safe;
}

function markdownText(payload) {
    const heading = payload.title.replace(/[\r\n]+/g, ' ');
    const rows = payload.messages.map((message) => {
        // Keep original Markdown, including code, lists and tables. Embed resolved images for portability.
        let content = message.content;
        for (const [source, data] of Object.entries(payload.assets)) content = content.split(source).join(data);
        const attachments = message.attachments.map((attachment) => attachment.data
            ? `![${attachment.name.replace(/[\[\]\\\r\n]/g, '_')}](${attachment.data})`
            : `附件：${attachment.name}`).join('\n\n');
        return `## ${message.role === 'user' ? '用户' : 'GLaDOS'}\n\n${content}${attachments ? '\n\n' + attachments : ''}`;
    });
    return `# ${heading}\n\n${rows.join('\n\n---\n\n')}\n`;
}

function createChatExporter({ BrowserWindow, dialog, rendererDir }) {
    let busy = false;
    return async function exportChat(parent, input) {
        if (busy) return { ok: false, error: '已有对话正在导出，请稍候。' };
        busy = true;
        let window;
        let timer;
        try {
            const payload = validateExport(input);
            const extension = EXTENSIONS[payload.format];
            const chosen = await dialog.showSaveDialog(parent, {
                title: '导出对话', defaultPath: `${filename(payload.title)}.${extension}`,
                buttonLabel: '导出', filters: [{ name: FORMATS[payload.format], extensions: [extension] }],
                properties: ['createDirectory', 'showOverwriteConfirmation'],
            });
            if (chosen.canceled || !chosen.filePath) return { ok: true, canceled: true };
            let bytes;
            if (payload.format === 'markdown') bytes = Buffer.from(markdownText(payload), 'utf8');
            else {
                window = new BrowserWindow({
                    width: PNG_WIDTH, height: 800, show: false, backgroundColor: '#ffffff',
                    webPreferences: { contextIsolation: true, nodeIntegration: false, sandbox: true,
                        offscreen: true, backgroundThrottling: false, partition: 'chat-export' },
                });
                const wc = window.webContents;
                wc.setWindowOpenHandler(() => ({ action: 'deny' }));
                wc.on('will-navigate', (event) => event.preventDefault());
                wc.session.setPermissionRequestHandler((_wc, _permission, callback) => callback(false));
                wc.session.setPermissionCheckHandler(() => false);
                const render = async () => {
                    await window.loadFile(path.join(rendererDir, 'chat-export.html'));
                    const size = await wc.executeJavaScript(`window.renderChatExport(${JSON.stringify(payload)})`);
                    if (payload.format === 'pdf') {
                        return wc.printToPDF({ printBackground: true, pageSize: 'A4', preferCSSPageSize: true,
                            margins: { top: 0.45, bottom: 0.45, left: 0.4, right: 0.4 }, generateTaggedPDF: true });
                    }
                    if (!size || !Number.isFinite(size.height) || size.height < 1 || size.height > MAX_PNG_HEIGHT) {
                        throw new Error('内容过长，无法生成完整 PNG 长图。请减少选中消息，或改用 PDF / Markdown。');
                    }
                    wc.debugger.attach('1.3');
                    try {
                        await wc.debugger.sendCommand('Emulation.setDeviceMetricsOverride', {
                            width: PNG_WIDTH, height: 800, deviceScaleFactor: 1, mobile: false,
                        });
                        const screenshot = await wc.debugger.sendCommand('Page.captureScreenshot', {
                            format: 'png', fromSurface: true, captureBeyondViewport: true,
                            clip: { x: 0, y: 0, width: PNG_WIDTH, height: Math.ceil(size.height), scale: 1 },
                        });
                        return Buffer.from(screenshot.data, 'base64');
                    } finally { wc.debugger.detach(); }
                };
                bytes = await Promise.race([render(), new Promise((_, reject) => {
                    timer = setTimeout(() => reject(new Error('导出渲染超时，请减少选中的消息后重试。')), 60000);
                })]);
            }
            // Render first: cancellation/failure never replaces an existing file with an empty document.
            await fs.writeFile(chosen.filePath, bytes);
            return { ok: true, canceled: false, filePath: chosen.filePath };
        } catch (error) {
            return { ok: false, error: error.message || '导出失败，请重试。' };
        } finally {
            clearTimeout(timer);
            if (window && !window.isDestroyed()) window.destroy();
            busy = false;
        }
    };
}

module.exports = { createChatExporter, validateExport, markdownText, filename, MAX_PNG_HEIGHT };
