// workspace-index.js — 主进程侧：工作空间文件索引的门面。
//
// 维护一个常驻 worker 线程（workspace-index.worker.js，eval:true 加载，规避 asar 内 worker
// 脚本路径问题）。索引持久化到工作空间内的隐藏文件 .gladosclaw/workspace-index.json，遍历、
// 增量更新、模糊搜索都在 worker 内完成，主进程只做消息转发，因此大项目下不会阻塞主进程。
//
// 渲染进程通过 IPC 访问：
//   workspace:search / ensure / rebuild / listDir / status / invalidate
'use strict';

const { Worker } = require('worker_threads');
const fs = require('fs');
const path = require('path');

let WORKER_SOURCE = '';
try {
    WORKER_SOURCE = fs.readFileSync(path.join(__dirname, 'workspace-index.worker.js'), 'utf8');
} catch (e) {
    console.error('[workspace-index] 读取 worker 脚本失败，工作空间索引不可用:', e && e.message);
}
const DEFAULT_LIMIT = 30;

class WorkspaceIndex {
    constructor({ onEvent } = {}) {
        this.worker = null;
        this.seq = 0;
        this.pending = new Map();
        this.disposed = false;
        this.available = Boolean(WORKER_SOURCE);
        this.onEvent = onEvent || null;
        if (this.available) this._spawn();
    }

    _spawn() {
        this.worker = new Worker(WORKER_SOURCE, { eval: true });
        this.worker.on('message', (msg) => this._onMessage(msg));
        this.worker.on('error', (err) => {
            console.error('[workspace-index] worker 错误:', err && err.message);
            this._failAll(err);
        });
        this.worker.on('exit', (code) => {
            this._failAll(new Error('worker exited: ' + code));
            if (!this.disposed && code !== 0) {
                console.warn('[workspace-index] worker 异常退出，正在重启');
                this._spawn();
            }
        });
    }

    _call(type, payload) {
        if (!this.available || !this.worker) {
            if (type === 'search') return Promise.resolve({ items: [], indexed: false, pending: false, truncated: false, count: 0 });
            return Promise.resolve({ ok: false, error: '索引服务不可用' });
        }
        const id = ++this.seq;
        return new Promise((resolve, reject) => {
            this.pending.set(id, { resolve, reject, type });
            try {
                this.worker.postMessage({ id, type, ...payload });
            } catch (e) {
                this.pending.delete(id);
                reject(e);
            }
        });
    }

    _onMessage(msg) {
        if (!msg) return;
        if (msg.id == null) {
            // 事件（无 id）：built / changed
            if (this.onEvent) {
                try { this.onEvent(msg); } catch (_) { /* 忽略回调异常 */ }
            }
            return;
        }
        const h = this.pending.get(msg.id);
        if (!h) return;
        this.pending.delete(msg.id);
        if (msg.type === 'error') h.reject(new Error(msg.error));
        else h.resolve(msg);
    }

    _failAll(err) {
        for (const h of this.pending.values()) h.reject(err);
        this.pending.clear();
    }

    /** 后台确保索引存在（首轮对话后调用）。无索引时返回 building=true（触发全量构建）。 */
    async ensure(root) {
        const msg = await this._call('ensure', { root });
        return { ok: msg && msg.ok !== false, building: !!(msg && msg.building), exists: !!(msg && msg.exists), count: (msg && msg.count) || 0 };
    }

    /** 显式重建（工作空间菜单「重建索引」按钮）。等待构建完成后返回。 */
    async rebuild(root) {
        try {
            const msg = await this._call('rebuild', { root });
            return {
                ok: msg && msg.ok !== false,
                exists: !!(msg && msg.exists),
                count: (msg && msg.count) || 0,
                dirCount: (msg && msg.dirCount) || 0,
                truncated: !!(msg && msg.truncated),
                tookMs: (msg && msg.tookMs) || 0,
                error: (msg && msg.error) || '',
            };
        } catch (e) {
            return { ok: false, error: e.message };
        }
    }

    async search(root, query, limit) {
        const msg = await this._call('search', { root, query, limit: Number(limit) || DEFAULT_LIMIT });
        return {
            items: Array.isArray(msg.items) ? msg.items : [],
            indexed: !!msg.indexed,
            pending: !!msg.pending,
            truncated: !!msg.truncated,
            count: msg.count || 0,
            tookMs: msg.tookMs || 0,
        };
    }

    /** 工作空间菜单文件树：返回某目录的子项（来自索引），无索引时 exists=false。 */
    async listDir(root, relPath) {
        const msg = await this._call('listDir', { root, relPath: String(relPath || '') });
        return {
            exists: !!(msg && msg.exists),
            isDirectory: msg ? msg.isDirectory !== false : true,
            path: (msg && msg.path) || '',
            files: (msg && Array.isArray(msg.files)) ? msg.files : [],
        };
    }

    async status(root) {
        try {
            const msg = await this._call('status', { root });
            return {
                exists: !!(msg && msg.exists),
                path: (msg && msg.path) || '',
                count: (msg && msg.count) || 0,
                dirCount: (msg && msg.dirCount) || 0,
                truncated: !!(msg && msg.truncated),
                generatedAt: (msg && msg.generatedAt) || 0,
                tookMs: (msg && msg.tookMs) || 0,
            };
        } catch (e) {
            return { exists: false, error: e.message };
        }
    }

    async invalidate(root) {
        try {
            const msg = await this._call('invalidate', { root });
            return { ok: msg && msg.ok !== false };
        } catch (e) {
            return { ok: false, error: e.message };
        }
    }

    dispose() {
        this.disposed = true;
        try { if (this.worker) this.worker.postMessage({ type: 'shutdown' }); } catch (_) { /* ignore */ }
        try { if (this.worker) this.worker.terminate(); } catch (_) { /* ignore */ }
        this.worker = null;
        this.pending.clear();
    }
}

module.exports = { WorkspaceIndex };
