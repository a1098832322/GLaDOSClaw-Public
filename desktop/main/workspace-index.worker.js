// workspace-index.worker.js — 工作空间文件索引（运行在独立 worker 线程内）。
//
// 相比旧版「只在内存里建索引」，本版把索引持久化到工作空间内的隐藏文件，供后续 @ 提及、
// 工作空间菜单文件展示直接读取；同时加入目录 mtime 快照做增量更新、sha1 校验做一致性，
// 以及 fs.watch 变更检测（不支持时回退到 TTL / 调用方失效）。
//
// 由 main/workspace-index.js 以 eval:true 方式加载，只依赖 Node 内置模块，避免在主进程
// 事件循环上做递归遍历 / 大数组拼接（大项目下会导致界面卡顿）。
//
// 持久化文件：<workspace>/.gladosclaw/workspace-index.json（原子写入，隐藏目录）。
//
// 协议（parentPort 消息，均带 id 用于回包；不带 id 的为事件推送给主进程）：
//   { id, type:'ensure',     root }                       -> { id, type:'ensured',   building, exists, count }
//   { id, type:'rebuild',    root }                       -> { id, type:'built',     ok, exists, count, dirCount, truncated, tookMs }
//   { id, type:'search',     root, query, limit }         -> { id, type:'results',   items, indexed, pending, truncated, count, tookMs }
//   { id, type:'listDir',    root, relPath }              -> { id, type:'dir',       exists, isDirectory, path, files }
//   { id, type:'status',     root }                       -> { id, type:'indexStatus', exists, path, count, dirCount, truncated, generatedAt, tookMs }
//   { id, type:'invalidate', root }                       -> { id, type:'invalidated', ok }
//   { id, type:'shutdown' }                               -> { id, type:'bye', ok }
//
// 事件（无 id）：
//   { type:'built',   root, ok, count, dirCount, truncated }   // 后台 ensure 建索引完成
//   { type:'changed', root, count }                            // fs.watch 触发的增量刷新完成
'use strict';

const fsp = require('fs/promises');
const fs = require('fs');
const path = require('path');
const crypto = require('crypto');
const { parentPort } = require('worker_threads');

const INDEX_DIR = '.gladosclaw';
const INDEX_FILE = 'workspace-index.json';
// 索引结构/增量校验规则发生过变化时，旧文件必须自动重建，避免继续使用不完整的子目录条目。
const SCHEMA = 2;

// 默认跳过目录：依赖 / 构建产物 / 系统与编辑器缓存。名称按小写比较，避免大小写差异。
const DEFAULT_SKIP = new Set([
    '.git', '.svn', '.hg', 'node_modules', 'bower_components', 'uploads',
    'target', 'dist', 'build', 'out', 'coverage', '.next', '.nuxt', '.svelte-kit',
    '.cache', '.parcel-cache', '.turbo', '__pycache__', '.venv', 'venv', 'env',
    '.idea', '.vscode', '.gradle', '.cxx', 'DerivedData',
    INDEX_DIR, // 自己的索引目录，避免自索引
]);

const DEFAULT_MAX_DEPTH = 12;
const DEFAULT_MAX_ENTRIES = 120000;
const DEFAULT_TIME_BUDGET_MS = 30000;     // 后台建索引：足够完整走完
const REBUILD_TIME_BUDGET_MS = 15000;     // 显式重建：更快但可能截断
const FRESH_TTL_MS = 10 * 60 * 1000;      // 超过 10 分钟视为需要增量刷新（watch 兜底）
const WATCH_DEBOUNCE_MS = 500;

// root(规范化绝对路径) -> { entries, dirs, byRel, childrenMap, meta:{generatedAt,count,dirCount,truncated,tookMs,exists} }
const state = new Map();
const building = new Set();       // 正在建索引的 root
const watchTimers = new Map();    // root -> setTimeout
const watchers = new Map();       // root -> fs.FSWatcher
const invalidateAt = new Map();   // root -> ts，供下次访问判定需要刷新

function normalizeRoot(root) {
    let r = String(root || '').trim();
    if (!r) return '';
    try { r = path.resolve(r); } catch (_) { return ''; }
    return r.replace(/[\\/]+$/, '');
}

function sleep(ms) {
    return ms > 0 ? new Promise((res) => setTimeout(res, ms)) : Promise.resolve();
}

function depthOf(rel) {
    return rel ? (rel.match(/\//g) || []).length : 0;
}

function indexFilePath(root) {
    return path.join(root, INDEX_DIR, INDEX_FILE);
}

/** 一致性校验：对 entries + dirs 的稳定序列做 sha1，损坏/被篡改即可发现。 */
function checksum(entries, dirs) {
    const e = JSON.stringify(entries.map((x) => ({ r: x.r, b: x.b, d: x.d ? 1 : 0, m: x.m || 0, s: x.s || 0 })));
    const d = JSON.stringify(Object.keys(dirs || {}).sort().map((k) => [k, dirs[k]]));
    return crypto.createHash('sha1').update(e + '|' + d).digest('hex');
}

function buildMaps(st) {
    const byRel = new Map();
    const childrenMap = new Map();
    for (const e of st.entries) {
        byRel.set(e.r, e);
        const parent = e.r.includes('/') ? e.r.slice(0, e.r.lastIndexOf('/')) : '';
        let list = childrenMap.get(parent);
        if (!list) { list = []; childrenMap.set(parent, list); }
        list.push(e);
    }
    st.byRel = byRel;
    st.childrenMap = childrenMap;
}

async function isDirectory(root) {
    try { return (await fsp.stat(root)).isDirectory(); } catch (_) { return false; }
}

async function loadFromFile(root) {
    let raw;
    try { raw = await fsp.readFile(indexFilePath(root), 'utf8'); } catch (_) { return null; }
    let data;
    try { data = JSON.parse(raw); } catch (_) { return null; }
    if (!data || data.schema !== SCHEMA) return null;
    if (normalizeRoot(data.root) !== normalizeRoot(root)) return null;
    const entries = Array.isArray(data.entries) ? data.entries.map((e) => ({
        r: String(e.r || ''), b: String(e.b || ''), d: !!e.d, m: Number(e.m) || 0, s: Number(e.s) || 0, depth: depthOf(String(e.r || '')),
    })).filter((e) => e.r) : [];
    const dirs = (data.dirs && typeof data.dirs === 'object') ? data.dirs : {};
    if (checksum(entries, dirs) !== data.checksum) return null; // 校验失败 → 视为损坏，需重建
    const st = {
        entries, dirs,
        meta: {
            generatedAt: Number(data.generatedAt) || 0,
            count: entries.length,
            dirCount: Number(data.dirCount) || 0,
            truncated: !!data.truncated,
            tookMs: Number(data.tookMs) || 0,
            exists: true,
        },
    };
    buildMaps(st);
    return st;
}

async function persist(root, st) {
    const dir = path.join(root, INDEX_DIR);
    try { await fsp.mkdir(dir, { recursive: true }); } catch (_) { /* 权限不足等：忽略，内存索引仍可用 */ }
    const compact = st.entries.map((e) => ({ r: e.r, b: e.b, d: e.d ? 1 : 0, m: e.m || 0, s: e.s || 0 }));
    const data = {
        schema: SCHEMA,
        root: normalizeRoot(root),
        generatedAt: Date.now(),
        tookMs: st.meta.tookMs,
        truncated: st.meta.truncated,
        count: st.entries.length,
        dirCount: st.meta.dirCount,
        dirs: st.dirs,
        checksum: checksum(st.entries, st.dirs),
        entries: compact,
    };
    const target = indexFilePath(root);
    const tmp = target + '.tmp';
    try {
        await fsp.writeFile(tmp, JSON.stringify(data));
        await fsp.rename(tmp, target); // 原子替换，避免写一半损坏
    } catch (_) { /* 写入失败不致命 */ }
}

// ---------------------------------------------------------------- 全量遍历
// 顺序 DFS + 每目录节流，避免磁盘/CPU 峰值；记录每个目录的 mtime（供增量用）、每个文件的
// mtime/size（供菜单展示用）。
async function fullWalk(root, opts) {
    const start = Date.now();
    const maxDepth = opts.maxDepth ?? DEFAULT_MAX_DEPTH;
    const maxEntries = opts.maxEntries ?? DEFAULT_MAX_ENTRIES;
    const budget = opts.timeBudgetMs ?? DEFAULT_TIME_BUDGET_MS;
    const throttleMs = opts.throttleMs ?? 0;
    const skip = new Set(DEFAULT_SKIP);
    (opts.skipDirs || []).forEach((d) => skip.add(String(d).toLowerCase()));

    const entries = [];
    const dirs = {};
    const byRel = new Map();
    let dirCount = 0;
    let truncated = false;

    const stack = [{ abs: root, rel: '', depth: 0 }];
    while (stack.length) {
        if (entries.length >= maxEntries) { truncated = true; break; }
        if (Date.now() - start > budget) { truncated = true; break; }
        const job = stack.pop();
        if (job.depth > maxDepth) continue;
        let st;
        try { st = await fsp.stat(job.abs); } catch (_) { continue; }
        if (!st.isDirectory()) continue;
        dirs[job.rel] = st.mtimeMs;
        dirCount++;
        if (job.rel) { const en = byRel.get(job.rel); if (en) en.m = st.mtimeMs; }

        let dirents;
        try { dirents = await fsp.readdir(job.abs, { withFileTypes: true }); } catch (_) { continue; }
        if (throttleMs > 0) await sleep(throttleMs);

        for (const d of dirents) {
            if (entries.length >= maxEntries) { truncated = true; break; }
            const name = d.name;
            if (!name || name === '.' || name === '..') continue;
            if (d.isSymbolicLink()) continue; // 跳过符号链接，避免环与越界
            const rel = job.rel ? job.rel + '/' + name : name;
            const isDir = d.isDirectory();
            if (isDir && skip.has(name.toLowerCase())) continue;
            const depth = job.depth + 1;
            if (isDir) {
                if (depth < maxDepth) stack.push({ abs: path.join(job.abs, name), rel, depth });
                const en = { r: rel, b: name, d: true, m: 0, s: 0, depth };
                entries.push(en); byRel.set(rel, en);
            } else {
                let cst = null;
                try { cst = await fsp.stat(path.join(job.abs, name)); } catch (_) { /* 忽略 */ }
                entries.push({ r: rel, b: name, d: false, m: cst ? cst.mtimeMs : 0, s: cst ? cst.size : 0, depth });
            }
        }
    }
    entries.sort((a, b) => (a.r < b.r ? -1 : a.r > b.r ? 1 : 0));
    return { entries, dirs, dirCount, truncated, tookMs: Date.now() - start };
}

// ---------------------------------------------------------------- 增量更新
// 目录 mtime 只能反映该目录的直接子项变化，不能代表孙目录。因此增量更新仍需逐目录
// readdir/stat；目录 mtime 未变时只复用该目录下已有文件的 mtime/size，避免重复 stat 文件，
// 同时继续向子目录递归，确保新增的深层文件能被发现。
async function incrementalWalk(root, existing) {
    const start = Date.now();
    const maxDepth = DEFAULT_MAX_DEPTH;
    const maxEntries = DEFAULT_MAX_ENTRIES;
    const budget = DEFAULT_TIME_BUDGET_MS;
    const skip = new Set(DEFAULT_SKIP);

    const newEntries = [];
    const newDirs = {};
    let dirCount = 0;
    let truncated = false;
    async function visit(abs, rel, depth) {
        if (truncated || newEntries.length >= maxEntries) return;
        if (Date.now() - start > budget) { truncated = true; return; }
        let st;
        try { st = await fsp.stat(abs); } catch (_) { return; } // 目录已删除
        if (!st.isDirectory()) return;
        newDirs[rel] = st.mtimeMs;
        dirCount++;
        // 目录条目本身（根目录不作为条目）；mtime 取自本次 stat，供文件树展示。
        if (rel) newEntries.push({ r: rel, b: rel.slice(rel.lastIndexOf('/') + 1), d: true, m: st.mtimeMs, s: 0, depth });

        // 根目录也必须继续向下检查：根 mtime 不会随孙目录变化。
        const oldMtime = existing.dirs[rel];
        const directChildrenUnchanged = rel !== '' && oldMtime != null && oldMtime === st.mtimeMs;

        let dirents;
        try { dirents = await fsp.readdir(abs, { withFileTypes: true }); } catch (_) { return; }
        for (const d of dirents) {
            if (newEntries.length >= maxEntries) { truncated = true; break; }
            const name = d.name;
            if (!name || name === '.' || name === '..') continue;
            if (d.isSymbolicLink()) continue;
            const rel2 = rel ? rel + '/' + name : name;
            const isDir = d.isDirectory();
            if (isDir && skip.has(name.toLowerCase())) continue;
            const childDepth = depth + 1;
            if (isDir) {
                if (childDepth < maxDepth) await visit(path.join(abs, name), rel2, childDepth);
            } else {
                // 目录直接子项没有变化时，文件名索引无需重新 stat；新文件不在旧 map 中时
                // 仍会走 stat，文件树随后可获得正确的大小/mtime。
                const old = directChildrenUnchanged ? existing.byRel.get(rel2) : null;
                if (old && !old.d) {
                    newEntries.push({ ...old, depth: childDepth });
                    continue;
                }
                let cst = null;
                try { cst = await fsp.stat(path.join(abs, name)); } catch (_) { /* 忽略 */ }
                newEntries.push({ r: rel2, b: name, d: false, m: cst ? cst.mtimeMs : 0, s: cst ? cst.size : 0, depth: childDepth });
            }
        }
    }

    await visit(root, '', 0);

    newEntries.sort((a, b) => (a.r < b.r ? -1 : a.r > b.r ? 1 : 0));
    return {
        entries: newEntries,
        dirs: newDirs,
        dirCount,
        truncated,
        tookMs: Date.now() - start,
        incremental: true,
    };
}

// ---------------------------------------------------------------- 建索引编排
async function doBuild(root, { full, throttleMs, budget }) {
    const isDir = await isDirectory(root);
    if (!isDir) {
        const st = { entries: [], dirs: {}, byRel: new Map(), childrenMap: new Map(), meta: { generatedAt: Date.now(), count: 0, dirCount: 0, truncated: false, tookMs: 0, exists: false } };
        state.set(root, st);
        return st;
    }
    const existing = state.get(root) || await loadFromFile(root);
    let res;
    if (!full && existing && existing.meta.exists && !existing.meta.truncated) {
        res = await incrementalWalk(root, existing);
    } else {
        res = await fullWalk(root, { throttleMs: throttleMs ?? 0, timeBudgetMs: budget ?? DEFAULT_TIME_BUDGET_MS });
    }
    const st = {
        entries: res.entries, dirs: res.dirs,
        meta: { generatedAt: Date.now(), count: res.entries.length, dirCount: res.dirCount, truncated: res.truncated, tookMs: res.tookMs, exists: true },
    };
    buildMaps(st);
    state.set(root, st);
    await persist(root, st);
    startWatch(root);
    return st;
}

// ---------------------------------------------------------------- 变更检测
function startWatch(root) {
    if (watchers.has(root)) return;
    let watcher;
    try {
        watcher = fs.watch(root, { recursive: true }, (_eventType, filename) => {
            if (!filename) return;
            // 忽略自己写的索引目录，避免「写索引 → 触发 watch → 重建 → 再写」的死循环。
            const seg = String(filename).split(/[\\/]/).filter(Boolean);
            if (seg[0] === INDEX_DIR || seg.includes(INDEX_DIR)) return;
            scheduleIncremental(root);
        });
    } catch (_) {
        // recursive 不支持（老 Linux 等）→ 不启用 watch，靠 TTL / 调用方失效兜底。
        return;
    }
    watcher.on('error', () => { try { watcher.close(); } catch (_) { /* ignore */ } watchers.delete(root); });
    watchers.set(root, watcher);
}

function scheduleIncremental(root) {
    if (building.has(root)) return;
    const prev = watchTimers.get(root);
    if (prev) clearTimeout(prev);
    watchTimers.set(root, setTimeout(async () => {
        watchTimers.delete(root);
        try {
            await doBuild(root, { full: false });
            const st = state.get(root);
            replyEvent({ type: 'changed', root, count: st ? st.meta.count : 0 });
        } catch (_) { /* 刷新失败不致命 */ }
    }, WATCH_DEBOUNCE_MS));
}

// ---------------------------------------------------------------- 模糊匹配
function norm(s) {
    return String(s || '').normalize('NFKC').toLowerCase();
}

function tokensOf(q) {
    return norm(q).split(/[^\p{L}\p{N}]+/u).filter(Boolean);
}

/** 子序列匹配：needle 是否为 hay 的子序列；是则返回分数，否则 -1。偏好前缀匹配与连续片段。 */
function subseqScore(needle, hay, weight) {
    if (!needle) return 0;
    if (!hay) return -1;
    let ni = 0, hi = 0;
    let first = -1, last = -1, run = 0, maxRun = 0;
    while (ni < needle.length && hi < hay.length) {
        if (hay[hi] === needle[ni]) {
            if (first < 0) first = hi;
            last = hi; run++; ni++;
        } else if (run > 0) {
            if (run > maxRun) maxRun = run;
            run = 0;
        }
        hi++;
    }
    if (ni < needle.length) return -1;
    if (run > maxRun) maxRun = run;
    const spread = last - first;
    return weight * (200 - first * 2 - spread) + maxRun * 12;
}

function scoreEntry(tokens, e) {
    const base = norm(e.b);
    const rel = norm(e.r);
    let total = 0;
    for (const t of tokens) {
        let best = subseqScore(t, base, 10); // 优先匹配文件名
        if (best < 0) best = subseqScore(t, rel, 4); // 再匹配完整相对路径
        if (best < 0) return -1;
        total += best;
    }
    total += (e.d ? 2 : 0); // 目录微弱优先
    total -= e.depth;       // 浅路径优先
    return total;
}

function insertTop(arr, item, score, limit) {
    if (arr.length < limit) {
        let i = arr.length;
        while (i > 0 && arr[i - 1].score < score) i--;
        arr.splice(i, 0, { item, score });
        return;
    }
    if (score <= arr[arr.length - 1].score) return;
    let i = arr.length - 1;
    while (i > 0 && arr[i - 1].score < score) i--;
    arr.splice(i, 0, { item, score });
    arr.pop();
}

function searchIndex(st, query, limit) {
    const entries = st.entries;
    const q = String(query || '').trim();
    const toItem = (e) => ({ rel: e.r, base: e.b, dir: e.d, depth: e.depth });
    if (!q) {
        // 空查询：目录优先，再按路径字母序。避免旧版「按深度升序」导致默认列表几乎全是顶层条目，
        // 让子目录内的文件也能进入默认列表；输入字符后会对全部条目递归过滤。
        return entries.slice()
            .sort((a, b) => (b.d - a.d) || (a.r < b.r ? -1 : 1))
            .slice(0, limit).map(toItem);
    }
    const tokens = tokensOf(q);
    if (!tokens.length) return entries.slice(0, limit).map(toItem);
    const best = [];
    for (const e of entries) {
        const s = scoreEntry(tokens, e);
        if (s < 0) continue;
        insertTop(best, toItem(e), s, limit);
    }
    return best.map((x) => x.item);
}

function listDirOf(st, relPath) {
    const rel = String(relPath || '').replace(/^\/+|\/+$/g, '');
    const list = st.childrenMap.get(rel) || [];
    return list.map((e) => ({
        name: e.b,
        type: e.d ? 'directory' : 'file',
        size: e.d ? 0 : (e.s || 0),
        lastModified: e.m || 0,
    }));
}

// ---------------------------------------------------------------- 消息处理
function reply(id, payload) {
    try { parentPort.postMessage({ id, ...payload }); } catch (_) { /* 父线程已退出 */ }
}

function replyEvent(payload) {
    try { parentPort.postMessage(payload); } catch (_) { /* 父线程已退出 */ }
}

async function ensureLoaded(root) {
    if (state.has(root)) return state.get(root);
    const st = await loadFromFile(root);
    if (st) { state.set(root, st); return st; }
    return null;
}

function needsRefresh(root, st) {
    if (!st || !st.meta.exists) return false;
    const inv = invalidateAt.get(root) || 0;
    if (st.meta.generatedAt < inv) return true;
    return (Date.now() - st.meta.generatedAt) > FRESH_TTL_MS;
}

parentPort.on('message', async (msg) => {
    if (!msg || msg.id == null) return;
    const id = msg.id;
    try {
        if (msg.type === 'ensure') {
            const root = normalizeRoot(msg.root);
            if (!root) return reply(id, { type: 'ensured', root, building: false, exists: false, count: 0 });
            if (building.has(root)) {
                const st = state.get(root);
                return reply(id, { type: 'ensured', root, building: true, exists: !!(st && st.meta.exists), count: st ? st.meta.count : 0 });
            }
            const st = await ensureLoaded(root);
            if (st) {
                if (needsRefresh(root, st)) {
                    // 已存在但陈旧：后台增量刷新（轻量、静默，不打扰用户）。
                    building.add(root);
                    doBuild(root, { full: false }).catch(() => {}).finally(() => building.delete(root));
                }
                return reply(id, { type: 'ensured', root, building: false, exists: true, count: st.meta.count });
            }
            // 首次：无索引 → 回复「building」后后台全量构建。
            reply(id, { type: 'ensured', root, building: true, exists: false, count: 0 });
            building.add(root);
            doBuild(root, { full: true, throttleMs: 2 }).then((st) => {
                replyEvent({ type: 'built', root, ok: true, count: st.meta.count, dirCount: st.meta.dirCount, truncated: st.meta.truncated });
            }).catch(() => replyEvent({ type: 'built', root, ok: false })).finally(() => building.delete(root));
        } else if (msg.type === 'rebuild') {
            const root = normalizeRoot(msg.root);
            if (!root) return reply(id, { type: 'built', root, ok: false, error: 'empty root' });
            if (building.has(root)) {
                return reply(id, { type: 'built', root, ok: false, error: 'busy', building: true });
            }
            building.add(root);
            try {
                const st = await doBuild(root, { full: true, throttleMs: 0, budget: REBUILD_TIME_BUDGET_MS });
                reply(id, { type: 'built', root, ok: true, exists: st.meta.exists, count: st.meta.count, dirCount: st.meta.dirCount, truncated: st.meta.truncated, tookMs: st.meta.tookMs });
            } finally {
                building.delete(root);
            }
        } else if (msg.type === 'search') {
            const root = normalizeRoot(msg.root);
            const query = String(msg.query || '');
            const limit = Math.max(1, Math.min(Number(msg.limit) || 30, 100));
            if (!root) return reply(id, { type: 'results', root, query, items: [], indexed: false, pending: false, truncated: false });
            let st = await ensureLoaded(root);
            if (!st) {
                if (building.has(root)) {
                    // 另一个构建已在进行：返回 pending，调用方稍后重试。
                    return reply(id, { type: 'results', root, query, items: [], indexed: false, pending: true, truncated: false });
                }
                // 首次无索引：同步构建（在 worker 线程内，不阻塞主进程/UI），完成后直接返回结果，
                // 这样用户第一次输入 @ 也能一次等到结果，而不是先拿 pending 再反复轮询。
                building.add(root);
                try {
                    st = await doBuild(root, { full: true, throttleMs: 0 });
                } finally {
                    building.delete(root);
                }
                replyEvent({ type: 'built', root, ok: true, count: st.meta.count, dirCount: st.meta.dirCount, truncated: st.meta.truncated });
            } else if (needsRefresh(root, st) && !building.has(root)) {
                building.add(root);
                try { await doBuild(root, { full: false }); st = state.get(root) || st; } finally { building.delete(root); }
            }
            const items = searchIndex(st, query, limit);
            reply(id, { type: 'results', root, query, items, indexed: true, pending: false, truncated: st.meta.truncated, count: st.meta.count, tookMs: 0 });
        } else if (msg.type === 'listDir') {
            const root = normalizeRoot(msg.root);
            const relPath = String(msg.relPath || '');
            if (!root) return reply(id, { type: 'dir', root, exists: false });
            const st = await ensureLoaded(root);
            if (!st) {
                // 无索引：返回 exists=false，调用方（渲染进程）回退到后端接口。
                if (!building.has(root)) {
                    building.add(root);
                    doBuild(root, { full: true, throttleMs: 2 }).catch(() => {}).finally(() => building.delete(root));
                }
                return reply(id, { type: 'dir', root, exists: false, isDirectory: true, path: relPath, files: [] });
            }
            let cur = st;
            if (needsRefresh(root, st) && !building.has(root)) {
                building.add(root);
                try { await doBuild(root, { full: false }); cur = state.get(root) || st; } finally { building.delete(root); }
            }
            reply(id, { type: 'dir', root, exists: true, isDirectory: true, path: relPath, files: listDirOf(cur, relPath) });
        } else if (msg.type === 'status') {
            const root = normalizeRoot(msg.root);
            if (!root) return reply(id, { type: 'indexStatus', root, exists: false });
            const st = await ensureLoaded(root);
            if (!st) return reply(id, { type: 'indexStatus', root, exists: false, path: indexFilePath(root) });
            reply(id, {
                type: 'indexStatus', root, exists: st.meta.exists, path: indexFilePath(root),
                count: st.meta.count, dirCount: st.meta.dirCount, truncated: st.meta.truncated,
                generatedAt: st.meta.generatedAt, tookMs: st.meta.tookMs,
            });
        } else if (msg.type === 'invalidate') {
            const root = normalizeRoot(msg.root);
            if (root) {
                state.delete(root);
                invalidateAt.set(root, Date.now());
            }
            reply(id, { type: 'invalidated', root, ok: true });
        } else if (msg.type === 'shutdown') {
            reply(id, { type: 'bye', ok: true });
        } else {
            reply(id, { type: 'error', error: 'unknown message type: ' + msg.type });
        }
    } catch (e) {
        reply(id, { type: 'error', error: e && e.message ? e.message : String(e) });
    }
});
