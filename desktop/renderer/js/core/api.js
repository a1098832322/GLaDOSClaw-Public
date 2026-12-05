// API 客户端：所有后端请求都经主进程代理（附加 Bearer、绕开 CORS），渲染进程拿不到 token。
//
//   Desk.api.fetch(path, init)  → Promise<Response>   标准 Response，可流式读取（SSE 直接用 .body）
//   Desk.api.json(path, init)   → Promise<any>        自动 JSON 编解码；非 2xx 抛 ApiError
//   Desk.api.get/post/put/patch/del(path, body?)
//   Desk.api.sse(response)      → AsyncGenerator<{event, data, id}>   解析 text/event-stream
//   Desk.api.blobUrl(path)      → Promise<string>     带鉴权拉取图片/文件，返回 object URL
//   Desk.api.upload(path, FormData) → Promise<any>
//
// 无 glaDOS 桥（纯浏览器调试）时退化为 window.fetch，基址取 localStorage.deskApiBase。
(function () {
    const Desk = window.Desk;

    class ApiError extends Error {
        constructor(message, { status = 0, data = null, network = false } = {}) {
            super(message);
            this.name = 'ApiError';
            this.status = status;
            this.data = data;
            this.network = network;
        }
    }

    const NULL_BODY_STATUS = new Set([101, 204, 205, 304]);

    async function normalize(init) {
        const headers = Object.assign({}, init.headers || {});
        let body = init.body;
        if (body === undefined || body === null) return { headers, body: undefined };
        if (typeof body === 'string') return { headers, body };
        if (body instanceof ArrayBuffer || ArrayBuffer.isView(body)) return { headers, body };
        if (body instanceof FormData || body instanceof URLSearchParams || body instanceof Blob) {
            const probe = new Response(body);
            const ct = probe.headers.get('content-type');
            if (ct && !headers['Content-Type'] && !headers['content-type']) headers['Content-Type'] = ct;
            return { headers, body: new Uint8Array(await probe.arrayBuffer()) };
        }
        if (!headers['Content-Type'] && !headers['content-type']) headers['Content-Type'] = 'application/json';
        return { headers, body: JSON.stringify(body) };
    }

    function viaBridge(path, init, headers, body) {
        return new Promise((resolve, reject) => {
            const signal = init.signal;
            if (signal && signal.aborted) return reject(new DOMException('Aborted', 'AbortError'));
            let controller;
            let requestId = null;
            let aborted = false;
            const stream = new ReadableStream({
                start(c) { controller = c; },
                cancel() { if (requestId) window.glaDOS.apiAbort(requestId); },
            });
            const onAbort = () => {
                aborted = true;
                if (requestId) window.glaDOS.apiAbort(requestId);
                try { controller.error(new DOMException('Aborted', 'AbortError')); } catch (_) { /* 已结束 */ }
                reject(new DOMException('Aborted', 'AbortError'));
            };
            if (signal) signal.addEventListener('abort', onAbort, { once: true });
            window.glaDOS.apiRequest(
                { path, method: (init.method || 'GET').toUpperCase(), headers, body },
                (chunk) => { try { controller.enqueue(chunk); } catch (_) { /* 已关闭 */ } },
                (error) => {
                    if (signal) signal.removeEventListener('abort', onAbort);
                    try {
                        if (error) controller.error(new ApiError(error, { network: true }));
                        else controller.close();
                    } catch (_) { /* 已关闭 */ }
                }
            ).then(({ id, meta }) => {
                requestId = id;
                if (aborted) { window.glaDOS.apiAbort(id); return; }
                if (!meta || !meta.status) {
                    if (signal) signal.removeEventListener('abort', onAbort);
                    reject(new ApiError((meta && meta.error) || '无法连接后端服务', { network: true }));
                    return;
                }
                const nullBody = NULL_BODY_STATUS.has(meta.status) || (init.method || 'GET').toUpperCase() === 'HEAD';
                resolve(new Response(nullBody ? null : stream, {
                    status: meta.status, statusText: meta.statusText || '', headers: meta.headers || {},
                }));
            }).catch(reject);
        });
    }

    async function apiFetch(path, init = {}) {
        if (typeof path !== 'string' || !path.startsWith('/')) throw new ApiError('API 路径必须以 / 开头');
        const { headers, body } = await normalize(init);
        if (window.glaDOS && window.glaDOS.apiRequest) return viaBridge(path, init, headers, body);
        const base = localStorage.getItem('deskApiBase') || 'http://127.0.0.1:10086';
        try {
            return await window.fetch(base + path, { method: init.method || 'GET', headers, body, signal: init.signal, credentials: 'include' });
        } catch (err) {
            if (err && err.name === 'AbortError') throw err;
            throw new ApiError('无法连接后端服务', { network: true });
        }
    }

    function errorMessage(data, res) {
        if (data && typeof data === 'object') {
            const m = data.error || data.message;
            if (typeof m === 'string' && m) return m;
        }
        if (typeof data === 'string' && data && data.length < 200) return data;
        return `请求失败（HTTP ${res.status}）`;
    }

    // Publish only successful persisted configuration changes. Local chat choices never enter this channel.
    function configScopes(path, method) {
        if (!['POST', 'PUT', 'PATCH', 'DELETE'].includes(method)) return [];
        const resource = path.split('?')[0];
        if (resource === '/api/config/model' || /^\/api\/(models|providers)(\/[^/]+)?$/.test(resource)) return ['model'];
        if (resource === '/api/config/agent') return ['model', 'security'];
        if (resource === '/api/config/security/rollback') return ['security'];
        if (resource === '/api/config/share/import') return ['model', 'security'];
        return [];
    }

    async function json(path, init = {}) {
        const res = await apiFetch(path, init);
        const text = await res.text();
        let data = null;
        if (text) {
            try { data = JSON.parse(text); } catch (_) { data = text; }
        }
        if (!res.ok) throw new ApiError(errorMessage(data, res), { status: res.status, data });
        const method = String(init.method || 'GET').toUpperCase();
        const scopes = configScopes(path, method);
        if (scopes.length) Desk.bus.emit('config:changed', { scopes, path, method });
        return data;
    }

    async function* sse(response) {
        if (!response.body) return;
        const reader = response.body.getReader();
        const decoder = new TextDecoder();
        let buffer = '';
        try {
            for (;;) {
                const { done, value } = await reader.read();
                if (done) break;
                buffer += decoder.decode(value, { stream: true });
                let idx;
                while ((idx = buffer.search(/\r?\n\r?\n/)) !== -1) {
                    const block = buffer.slice(0, idx);
                    buffer = buffer.slice(idx).replace(/^\r?\n\r?\n/, '');
                    const evt = parseBlock(block);
                    if (evt) yield evt;
                }
            }
            buffer += decoder.decode();
            const tail = parseBlock(buffer);
            if (tail) yield tail;
        } finally {
            try { reader.releaseLock(); } catch (_) { /* ignore */ }
        }
    }

    function parseBlock(block) {
        if (!block || !block.trim()) return null;
        let event = 'message';
        let id = '';
        const data = [];
        for (const line of block.split(/\r?\n/)) {
            if (!line || line.startsWith(':')) continue;
            const i = line.indexOf(':');
            const field = i === -1 ? line : line.slice(0, i);
            const val = i === -1 ? '' : line.slice(i + 1).replace(/^ /, '');
            if (field === 'event') event = val;
            else if (field === 'data') data.push(val);
            else if (field === 'id') id = val;
        }
        if (!data.length && event === 'message') return null;
        const raw = data.join('\n');
        return { event, id, data: raw, json() { try { return JSON.parse(raw); } catch (_) { return null; } } };
    }

    async function blobUrl(path) {
        const res = await apiFetch(path);
        if (!res.ok) throw new ApiError(`加载失败（HTTP ${res.status}）`, { status: res.status });
        return URL.createObjectURL(await res.blob());
    }

    // 能力包的会话投影在列表与详情历史中有过不同形状；统一在这里收敛，页面不猜字段。
    const MAX_CAPABILITY_PACKS = 3;
    function sessionPackBindings(session) {
        if (!session) return [];
        const candidates = [session.capabilityPacks, session.metadata && session.metadata.capabilityPacks,
            session.server && session.server.capabilityPacks, session.server && session.server.metadata && session.server.metadata.capabilityPacks];
        // 空数组不能算命中：列表投影里常有 capabilityPacks: [] 残留，会遮蔽 server.capabilityPacks 里的真实绑定。
        const source = candidates.find((v) => Array.isArray(v) && v.length) || candidates.find(Array.isArray) || [];
        return source.filter((p) => p && typeof p.id === 'string' && p.id).slice(0, MAX_CAPABILITY_PACKS).map((p) => ({
            id: p.id, version: p.version || '', contentHash: p.contentHash || '',
            enabledBy: p.enabledBy === 'recommendation' ? 'recommendation' : 'user', enabledAt: p.enabledAt || '',
        }));
    }
    function syncSessionPackBindings(session, packs) {
        if (!session) return [];
        const normalized = packs.map((p) => ({ ...p }));
        session.capabilityPacks = normalized.map((p) => ({ ...p }));
        if (session.metadata) session.metadata.capabilityPacks = normalized.map((p) => ({ ...p }));
        if (session.server) {
            session.server.capabilityPacks = normalized.map((p) => ({ ...p }));
            if (session.server.metadata) session.server.metadata.capabilityPacks = normalized.map((p) => ({ ...p }));
        }
        return normalized;
    }
    function togglePackBinding(bindings, pack, enabled) {
        const current = sessionPackBindings({ capabilityPacks: bindings });
        const index = current.findIndex((p) => p.id === pack.id);
        if (!enabled) return { ok: true, packs: current.filter((p) => p.id !== pack.id) };
        if (index < 0 && current.length >= MAX_CAPABILITY_PACKS) return { ok: false, reason: 'limit', packs: current };
        const binding = {
            id: pack.id, version: pack.version || '', contentHash: pack.contentHash || '',
            enabledBy: pack.enabledBy === 'recommendation' ? 'recommendation' : 'user',
            enabledAt: index >= 0 ? current[index].enabledAt : (pack.enabledAt || new Date().toISOString()),
        };
        if (index >= 0) current[index] = binding; else current.push(binding);
        return { ok: true, packs: current };
    }
    function resolveThinkingPreference(manual, suggestion, defaults, levels, canDisable) {
        if (!Array.isArray(levels) || !levels.length) return null;
        const fallback = levels.includes(defaults && defaults.thinkingLevel) ? defaults.thinkingLevel : levels[0];
        const pack = suggestion && levels.includes(suggestion.level) ? suggestion : null;
        const selected = manual || pack;
        const enabled = selected ? selected.enabled !== false : !!(defaults && defaults.thinkingEnabled === true);
        return {
            level: selected ? selected.level : fallback,
            enabled: canDisable === false ? true : enabled,
            source: manual ? 'manual' : pack ? 'pack' : 'default',
            packSource: pack ? String(pack.source || '') : '',
        };
    }
    Desk.capabilityPackUtils = { MAX_CAPABILITY_PACKS, sessionPackBindings, syncSessionPackBindings, togglePackBinding, resolveThinkingPreference };

    Desk.api = {
        ApiError,
        fetch: apiFetch,
        json,
        sse,
        blobUrl,
        get: (path) => json(path),
        post: (path, body) => json(path, { method: 'POST', body: body === undefined ? {} : body }),
        put: (path, body) => json(path, { method: 'PUT', body }),
        patch: (path, body) => json(path, { method: 'PATCH', body }),
        del: (path, body) => json(path, body === undefined ? { method: 'DELETE' } : { method: 'DELETE', body }),
        upload: (path, formData) => json(path, { method: 'POST', body: formData }),
    };
    Desk.files = {
        reveal: (filePath) => window.glaDOS?.revealFile ? window.glaDOS.revealFile(filePath) : Promise.resolve({ ok: false, error: '当前环境不支持文件管理器操作' }),
        openSystem: (filePath) => window.glaDOS?.openFileSystem ? window.glaDOS.openFileSystem(filePath) : Promise.resolve({ ok: false, error: '当前环境不支持系统打开' }),
        openBrowser: (filePath) => window.glaDOS?.openFileBrowser ? window.glaDOS.openFileBrowser(filePath) : Promise.resolve({ ok: false, error: '当前环境不支持系统浏览器打开' }),
        previewLocal: (filePath) => window.glaDOS?.previewLocalFile ? window.glaDOS.previewLocalFile(filePath) : Promise.resolve({ ok: false, error: '当前环境不支持本地文件预览' }),
    };
})();
