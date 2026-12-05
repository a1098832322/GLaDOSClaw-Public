// GLaDOS Desktop - 受控 API 代理
//
// 渲染进程（file:// 来源）不直接访问网关：
//   1. 网关默认 CORS 只放行同源，file:// 跨源会被拦；
//   2. token 只在主进程，渲染进程永远拿不到。
//
// 协议（单一通道覆盖 JSON / SSE / 下载 / 上传）：
//   invoke  'api:request'  spec{ id, path, method, headers, body, bodyBase64? }  → 返回响应头元信息
//   event   'api:chunk'    { id, chunk: Uint8Array }                             → 响应体数据块
//   event   'api:end'      { id, error? }                                        → 结束（或出错）
//   invoke  'api:abort'    id                                                    → 取消（SSE 断开/用户中止）
//
// 安全：只接受以 "/" 开头的路径，解析后 origin 必须等于网关；禁止渲染进程覆盖 Authorization/Cookie 等头；
// 遇 401 且有已记住的凭据时静默续登并重放一次（请求体可重放时）。

const { getGateway } = require('./gateway');

const FORBIDDEN_REQUEST_HEADERS = new Set([
    'authorization', 'cookie', 'host', 'origin', 'referer', 'connection', 'content-length',
    'transfer-encoding', 'x-auth-mode',
]);
const MAX_BODY_BYTES = 64 * 1024 * 1024;

/** 把渲染进程给的 path 解析成网关 URL；不合法返回 null。防 `//evil.com`、`@evil.com`、反斜杠等绕过 */
function resolveGatewayUrl(rawPath) {
    if (typeof rawPath !== 'string' || !rawPath.startsWith('/') || rawPath.startsWith('//') || rawPath.includes('\\')) {
        return null;
    }
    const { baseUrl } = getGateway();
    let url;
    try {
        url = new URL(rawPath, baseUrl);
    } catch (_) {
        return null;
    }
    if (url.origin !== new URL(baseUrl).origin || url.username || url.password) return null;
    return url;
}

function cleanHeaders(input) {
    const out = {};
    if (input && typeof input === 'object') {
        for (const [key, value] of Object.entries(input)) {
            if (typeof value !== 'string') continue;
            if (FORBIDDEN_REQUEST_HEADERS.has(key.toLowerCase())) continue;
            out[key] = value;
        }
    }
    return out;
}

function toBuffer(body) {
    if (body === undefined || body === null) return undefined;
    if (typeof body === 'string') return Buffer.from(body, 'utf8');
    if (body instanceof ArrayBuffer) return Buffer.from(body);
    if (ArrayBuffer.isView(body)) return Buffer.from(body.buffer, body.byteOffset, body.byteLength);
    return undefined;
}

class ApiProxy {
    /**
     * @param {{ authHeaders: () => object, reauth: () => Promise<boolean>, isAuthEnabled: () => boolean,
     *           onSessionExpired: () => void }} auth
     */
    constructor(auth) {
        this.auth = auth;
        /** @type {Map<string, AbortController>} */
        this.inflight = new Map();
    }

    async request(sender, spec) {
        const id = spec && typeof spec.id === 'string' ? spec.id : '';
        if (!id || id.length > 64) return { ok: false, status: 0, error: 'invalid request id' };
        const url = resolveGatewayUrl(spec.path);
        if (!url) return { ok: false, status: 0, error: '仅允许访问本地 Gateway 的 API 路径' };

        const method = String(spec.method || 'GET').toUpperCase();
        if (!['GET', 'POST', 'PUT', 'PATCH', 'DELETE', 'HEAD'].includes(method)) {
            return { ok: false, status: 0, error: 'unsupported method' };
        }
        const body = method === 'GET' || method === 'HEAD' ? undefined : toBuffer(spec.body);
        if (body && body.length > MAX_BODY_BYTES) {
            return { ok: false, status: 0, error: '请求体过大' };
        }
        const headers = cleanHeaders(spec.headers);

        const controller = new AbortController();
        this.inflight.set(id, controller);

        let res;
        try {
            res = await this._send(url, method, headers, body, controller.signal);
            if (res.status === 401 && this.auth.isAuthEnabled()) {
                // 会话过期：静默续登一次后重放；续登失败交给主进程回登录页
                const refreshed = await this.auth.reauth();
                if (refreshed) {
                    res = await this._send(url, method, headers, body, controller.signal);
                }
                if (res.status === 401) this.auth.onSessionExpired();
            }
        } catch (err) {
            this.inflight.delete(id);
            if (controller.signal.aborted) return { ok: false, status: 0, aborted: true, error: 'aborted' };
            return { ok: false, status: 0, error: '无法连接后端服务：' + (err && err.message ? err.message : err) };
        }

        const meta = {
            ok: res.ok,
            status: res.status,
            statusText: res.statusText,
            headers: Object.fromEntries(res.headers.entries()),
        };
        // 响应体异步泵送，invoke 先返回元信息，渲染进程据此构造 Response
        this._pump(sender, id, res, controller).catch(() => { /* 已在内部上报 */ });
        return meta;
    }

    async _send(url, method, headers, body, signal) {
        return fetch(url, {
            method,
            headers: { ...headers, ...this.auth.authHeaders() },
            body,
            signal,
            redirect: 'manual',
        });
    }

    async _pump(sender, id, res, controller) {
        const alive = () => !sender.isDestroyed();
        try {
            if (!res.body) {
                if (alive()) sender.send('api:end', { id });
                return;
            }
            const reader = res.body.getReader();
            for (;;) {
                const { done, value } = await reader.read();
                if (done) break;
                if (!alive()) {
                    controller.abort();
                    return;
                }
                sender.send('api:chunk', { id, chunk: value });
            }
            if (alive()) sender.send('api:end', { id });
        } catch (err) {
            if (alive() && !controller.signal.aborted) {
                if ((res.headers.get('content-type') || '').includes('text/event-stream')) {
                    console.warn('[api-proxy] SSE response interrupted', { code: err?.cause?.code || err?.code || 'unknown' });
                }
                sender.send('api:end', { id, error: err && err.message ? err.message : String(err) });
            }
        } finally {
            this.inflight.delete(id);
        }
    }

    abort(id) {
        const controller = this.inflight.get(id);
        if (controller) {
            controller.abort();
            this.inflight.delete(id);
        }
        return true;
    }

    abortAll() {
        for (const controller of this.inflight.values()) controller.abort();
        this.inflight.clear();
    }
}

module.exports = { ApiProxy, resolveGatewayUrl };
