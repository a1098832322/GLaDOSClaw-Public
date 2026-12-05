// Prepare a self-contained snapshot; original Markdown is never reconstructed from rendered innerText.
(function () {
    const Desk = window.Desk;
    const DATA_IMAGE = /^data:image\/(png|jpeg|gif|webp);base64,/i;
    const IMAGE_FILE = /\.(png|jpe?g|gif|webp)(?:\?.*)?$/i;
    const filename = (source) => String(source).split(/[\\/]/).pop() || '图片';
    async function prepare(title, rows, format, sessionKey) {
        const assets = {};
        const pending = new Map();
        async function imageData(source) {
            if (DATA_IMAGE.test(source)) return source;
            if (pending.has(source)) return pending.get(source);
            const promise = (async () => {
                if (!source.startsWith('/api/') && !source.startsWith('blob:')) throw new Error('图片地址不受支持。');
                let requestPath = source;
                if (source.startsWith('/api/local-file?') && sessionKey) {
                    const url = new URL(source, location.origin);
                    url.searchParams.set('sessionKey', sessionKey);
                    requestPath = url.pathname + url.search;
                }
                const response = source.startsWith('/api/')
                    ? await Desk.api.fetch(requestPath, { signal: AbortSignal.timeout(15000) })
                    : await fetch(source, { signal: AbortSignal.timeout(15000) });
                if (!response.ok) throw new Error(`图片读取失败（HTTP ${response.status}），请重试。`);
                const blob = await response.blob();
                if (!/^image\/(png|jpeg|gif|webp)(?:;|$)/i.test(blob.type)) throw new Error('图片格式不受支持，请使用 PNG、JPEG、GIF 或 WebP。');
                const data = await new Promise((resolve, reject) => {
                    const reader = new FileReader();
                    reader.onload = () => resolve(reader.result);
                    reader.onerror = () => reject(new Error('无法读取导出图片。'));
                    reader.readAsDataURL(blob);
                });
                return data;
            })();
            pending.set(source, promise);
            return promise;
        }
        const messages = [];
        for (const row of rows) {
            const message = { role: row.role, content: row.content, createdAt: row.createdAt, attachments: [] };
            if (row.role === 'assistant') {
                const document = new DOMParser().parseFromString(Desk.md.render(row.content), 'text/html');
                for (const image of document.querySelectorAll('img')) {
                    const source = image.getAttribute('data-api-src') || image.getAttribute('src') || '';
                    if (source && !DATA_IMAGE.test(source)) assets[source] = await imageData(source);
                }
            }
            for (const source of row.images || []) {
                const data = DATA_IMAGE.test(source) ? source : IMAGE_FILE.test(source) ? await imageData(Desk.chatParts.attachmentApiPath(source, sessionKey)) : '';
                message.attachments.push({ name: source.startsWith('data:') ? '图片' : filename(source), data });
            }
            messages.push(message);
        }
        return { title, format, messages, assets };
    }
    Desk.chatExport = { prepare };
})();
