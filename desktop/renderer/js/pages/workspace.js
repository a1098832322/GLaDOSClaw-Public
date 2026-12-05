// 工作空间页：文件树（虚拟化、懒加载）+ 最近变更（前端快照比对 diff）+ 文件预览 + 上传/拖放。
//
// 数据源说明（务必如实）：
//   后端没有任何可聚合出「before/after 文件内容」的现成接口（审计账本只有元数据，审批 diff 只存内存且仅限需审批的操作），
//   所以「最近变更」采用退化方案：遍历工作空间按修改时间倒序，并由本页面对相邻两次内容快照做行级 diff。
//   diff 只反映「本窗口打开期间观察到的改动」，不是 Agent 工具调用的真实审计记录。
(function () {
    const Desk = window.Desk;
    const { h, fmt } = Desk.ui;

    const ROW_H = 28;
    const SCAN_SKIP_DIRS = new Set(['node_modules', '.git', 'uploads']);
    const SCAN_MAX_DIRS = 400;
    const SCAN_MAX_DEPTH = 6;
    const SNAP_MAX_BYTES = 256 * 1024;
    const SNAP_MAX_FILES = 150;
    const SNAP_TOTAL_CHARS = 6 * 1024 * 1024;
    const RECENT_SHOW = 30;
    const HIST_MAX = 8;
    const POLL_MS = 15000;
    const TEXT_PUT_LIMIT = 900 * 1024; // 后端 JSON 请求体上限 1MB
    const ATTACH_MAX = 10 * 1024 * 1024;
    const PAGE_LINES = 400;

    const IMAGE_EXT = new Set(['png', 'jpg', 'jpeg', 'gif', 'webp', 'bmp', 'ico', 'svg', 'avif']);
    const MD_EXT = new Set(['md', 'markdown']);
    const BINARY_EXT = new Set(['pdf', 'zip', 'gz', 'tar', '7z', 'rar', 'jar', 'class', 'exe', 'dll', 'so', 'dylib', 'bin', 'doc', 'docx',
        'xls', 'xlsx', 'ppt', 'pptx', 'mp3', 'mp4', 'mov', 'avi', 'wav', 'woff', 'woff2', 'ttf', 'otf', 'sqlite', 'db', 'png', 'jpg', 'jpeg',
        'gif', 'webp', 'bmp', 'ico', 'dmg', 'iso']);
    const ATTACH_MIME = {
        jpg: 'image/jpeg', jpeg: 'image/jpeg', png: 'image/png', gif: 'image/gif', webp: 'image/webp', pdf: 'application/pdf',
        doc: 'application/msword', docx: 'application/vnd.openxmlformats-officedocument.wordprocessingml.document',
        xls: 'application/vnd.ms-excel', xlsx: 'application/vnd.openxmlformats-officedocument.spreadsheetml.sheet',
        ppt: 'application/vnd.ms-powerpoint', pptx: 'application/vnd.openxmlformats-officedocument.presentationml.presentation',
        txt: 'text/plain', json: 'application/json',
    };
    const DIARY_NOTE = '这是梦境日记文件，由系统自动维护；多用户模式下只显示属于你的日记分区。';

    // ---------------------------------------------------------------- 工具
    const extOf = (name) => { const i = name.lastIndexOf('.'); return i <= 0 || i === name.length - 1 ? '' : name.slice(i + 1).toLowerCase(); };
    const baseName = (p) => p.slice(p.lastIndexOf('/') + 1);
    const dirName = (p) => { const i = p.lastIndexOf('/'); return i < 0 ? '' : p.slice(0, i); };
    const join = (a, b) => (a ? a + '/' + b : b);
    const q = (p) => encodeURIComponent(p === '' ? '.' : p);
    const workspaceName = (p) => {
        const value = String(p || '').replace(/[\\/]+$/, '');
        return value.split(/[\\/]/).filter(Boolean).pop() || '默认工作空间';
    };
    const workspaceKey = (p) => {
        const value = String(p || '').replace(/[\\/]+$/, '').replace(/\\/g, '/');
        return /^[A-Za-z]:\//.test(value) || value.startsWith('//') ? value.toLowerCase() : value;
    };
    const sessionWorkspace = (session) => String((session && ((session.metadata && session.metadata.workspacePath) || session.workspacePath)) || '').trim();
    function sessionKey() {
        return (Desk.chat && typeof Desk.chat.currentSessionKey === 'function' && Desk.chat.currentSessionKey()) || '';
    }
    function workspaceApi(path) {
        const key = (S.selectedWorkspace && S.selectedWorkspace.sessionKey) || sessionKey();
        return workspaceApiFor(path, key);
    }

    function workspaceApiFor(path, key) {
        return key ? path + (path.includes('?') ? '&' : '?') + 'sessionKey=' + encodeURIComponent(key) : path;
    }
    const encSegs = (p) => p.split('/').map(encodeURIComponent).join('/');
    const isUploads = (p) => p === 'uploads' || p.startsWith('uploads/');
    const cjk = (s) => /[一-龥]/.test(s || '');
    const pad2 = (n) => String(n).padStart(2, '0');
    const clock = (d) => `${pad2(d.getHours())}:${pad2(d.getMinutes())}:${pad2(d.getSeconds())}`;

    /** 把后端错误翻译成可读提示（绝不暴露堆栈/英文报文） */
    function explain(err, ctx = {}) {
        if (err && err.network) return '无法连接后端服务，请稍后重试。';
        const status = err && err.status;
        const msg = String((err && err.message) || '');
        if (status === 403) {
            if (ctx.uploads) return '无权访问该附件：uploads/ 下的文件按上传者隔离，只有上传者本人或管理员可以查看。';
            if (/超出工作空间/.test(msg)) return '该路径位于工作空间之外，已拒绝访问。';
            return cjk(msg) ? msg : '没有权限执行该操作。';
        }
        if (status === 401) return '登录已过期，请重新登录。';
        if (status === 404) return '文件或目录不存在，可能已被删除或移动。';
        if (status === 413) return '文件过大，超过 20 MB 的读取上限，请在本机用其他工具打开。';
        if (status === 415) return '该类型暂不支持预览。';
        if (status === 503) return cjk(msg) ? msg : '工作空间目录不存在。';
        if (status === 409) return cjk(msg) ? msg : '操作冲突，请刷新后重试。';
        if (status >= 500) return ctx.fallback || '服务器处理失败，请稍后重试。';
        return cjk(msg) ? msg : (ctx.fallback || '操作失败，请重试。');
    }

    async function errFromResponse(res) {
        let data = null;
        try { data = JSON.parse(await res.text()); } catch (_) { /* 非 JSON */ }
        const m = data && (data.error || data.message);
        return new Desk.api.ApiError(typeof m === 'string' ? m : `HTTP ${res.status}`, { status: res.status, data });
    }

    async function fetchBlob(url) {
        const res = await Desk.api.fetch(url);
        if (!res.ok) throw await errFromResponse(res);
        return res.blob();
    }

    function copyText(text) {
        const done = () => Desk.ui.toast('已复制', 'success', 1400);
        const fallback = () => {
            const ta = h('textarea', { style: { position: 'fixed', left: '-9999px', top: '0' } });
            ta.value = text;
            document.body.appendChild(ta);
            ta.select();
            let ok = false;
            try { ok = document.execCommand('copy'); } catch (_) { /* ignore */ }
            ta.remove();
            if (ok) done(); else Desk.ui.toast('复制失败', 'error');
        };
        if (Desk.clipboard && Desk.clipboard.writeText) Desk.clipboard.writeText(text).then(done, fallback);
        else fallback();
    }

    async function pool(items, n, fn) {
        let i = 0;
        const workers = Array.from({ length: Math.min(n, items.length) }, async () => {
            while (i < items.length) { const k = i++; await fn(items[k], k); }
        });
        await Promise.all(workers);
    }

    // ---------------------------------------------------------------- 行级 diff
    function splitLines(text) {
        if (!text) return [];
        const lines = text.split(/\r\n|\r|\n/);
        if (lines.length && lines[lines.length - 1] === '') lines.pop();
        return lines;
    }

    function lcsOps(a, b) {
        const n = a.length; const m = b.length;
        if (n === 0) return b.map((s) => ({ t: '+', s }));
        if (m === 0) return a.map((s) => ({ t: '-', s }));
        const w = m + 1;
        const dp = new Uint32Array((n + 1) * w);
        for (let i = n - 1; i >= 0; i--) {
            for (let j = m - 1; j >= 0; j--) {
                dp[i * w + j] = a[i] === b[j] ? dp[(i + 1) * w + j + 1] + 1 : Math.max(dp[(i + 1) * w + j], dp[i * w + j + 1]);
            }
        }
        const ops = [];
        let i = 0; let j = 0;
        while (i < n && j < m) {
            if (a[i] === b[j]) { ops.push({ t: ' ', s: a[i] }); i++; j++; }
            else if (dp[(i + 1) * w + j] >= dp[i * w + j + 1]) { ops.push({ t: '-', s: a[i++] }); }
            else { ops.push({ t: '+', s: b[j++] }); }
        }
        while (i < n) ops.push({ t: '-', s: a[i++] });
        while (j < m) ops.push({ t: '+', s: b[j++] });
        return ops;
    }

    /** 返回 {added, removed, hunks:[{header, lines:[{t,o,n,s}]}], coarse} */
    function lineDiff(oldText, newText, ctx = 3) {
        const a = splitLines(oldText); const b = splitLines(newText);
        const max = Math.min(a.length, b.length);
        let p = 0;
        while (p < max && a[p] === b[p]) p++;
        let s = 0;
        while (s < max - p && a[a.length - 1 - s] === b[b.length - 1 - s]) s++;
        const am = a.slice(p, a.length - s); const bm = b.slice(p, b.length - s);
        let coarse = false; let mid;
        if (am.length * bm.length > 4000000) {
            coarse = true;
            mid = am.map((x) => ({ t: '-', s: x })).concat(bm.map((x) => ({ t: '+', s: x })));
        } else mid = lcsOps(am, bm);
        const full = a.slice(0, p).map((x) => ({ t: ' ', s: x })).concat(mid, a.slice(a.length - s).map((x) => ({ t: ' ', s: x })));
        let o = 1; let nn = 1; let added = 0; let removed = 0;
        const items = full.map((x) => {
            const it = { t: x.t, s: x.s, o: x.t === '+' ? null : o, n: x.t === '-' ? null : nn };
            if (x.t !== '+') o++;
            if (x.t !== '-') nn++;
            if (x.t === '+') added++; else if (x.t === '-') removed++;
            return it;
        });
        const hunks = [];
        let cur = null;
        for (let i = 0; i < items.length; i++) {
            if (items[i].t === ' ') continue;
            const start = Math.max(0, i - ctx); const end = Math.min(items.length - 1, i + ctx);
            if (cur && start <= cur.end + 1) cur.end = end; else { cur = { start, end }; hunks.push(cur); }
        }
        return {
            added, removed, coarse,
            hunks: hunks.map(({ start, end }) => {
                const lines = items.slice(start, end + 1);
                const olds = lines.filter((l) => l.o !== null); const news = lines.filter((l) => l.n !== null);
                return {
                    header: `@@ -${olds.length ? olds[0].o : 0},${olds.length} +${news.length ? news[0].n : 0},${news.length} @@`,
                    lines,
                };
            }),
        };
    }

    /** 整文件新增/删除的 diff（无需对齐） */
    function wholeDiff(text, kind) {
        const lines = splitLines(text).map((s, i) => (kind === '+' ? { t: '+', o: null, n: i + 1, s } : { t: '-', o: i + 1, n: null, s }));
        return {
            added: kind === '+' ? lines.length : 0, removed: kind === '-' ? lines.length : 0, coarse: false,
            hunks: lines.length ? [{ header: kind === '+' ? `@@ -0,0 +1,${lines.length} @@` : `@@ -1,${lines.length} +0,0 @@`, lines }] : [],
        };
    }

    // ---------------------------------------------------------------- 页面状态
    const S = {
        el: {}, rootAbs: '', rootLabel: '工作空间', sep: '/',
        nodes: new Map(), rootNode: null, rows: [], selected: '',
        workspaces: [], selectedWorkspace: null, workspaceLoading: false, workspaceError: '', summary: null,
        tab: 'changes', pvSeq: 0, pv: null, pvUrls: [],
        inited: false, visible: false, timer: null, uploading: false,
        scan: { running: false, at: null, count: 0, truncated: false, error: '' },
        snap: new Map(), hist: new Map(), known: null, firstDone: false, snapChars: 0, nonText: new Set(),
        entries: [], openChanges: new Set(), histPick: new Map(), sig: '',
        focusRefreshAt: 0, indexStatus: null, indexRebuilding: false,
    };

    // ---------------------------------------------------------------- 会话工作空间索引
    function workspaceEntry(path, session, defaultPath) {
        const normalized = String(path || defaultPath || '').trim();
        return {
            key: workspaceKey(normalized), path: normalized, name: workspaceName(normalized),
            isDefault: workspaceKey(normalized) === workspaceKey(defaultPath),
            sessionKey: session && (session.key || session.sessionKey) || '',
            sessionCount: 0, sessions: [], latest: 0,
        };
    }

    function renderWorkspaceList() {
        const list = S.el.workspaceList;
        if (!list) return;
        list.replaceChildren();
        if (S.workspaceLoading) {
            list.appendChild(h('div.ws-workspace-state', h('span.spinner'), '正在整理对话工作空间…'));
            return;
        }
        if (S.workspaceError) {
            list.appendChild(h('div.ws-workspace-state.is-error', h('span', { html: Desk.icon('alert') }), S.workspaceError,
                h('button.btn.btn-ghost.btn-sm', { type: 'button', onclick: () => loadWorkspaces(true) }, '重试')));
            return;
        }
        if (!S.workspaces.length) {
            list.appendChild(h('div.ws-workspace-state', h('span', { html: Desk.icon('folder') }), '还没有对话工作空间'));
            return;
        }
        S.workspaces.forEach((entry) => {
            const active = S.selectedWorkspace && S.selectedWorkspace.key === entry.key;
            const latest = entry.latest ? fmt.dateTime(entry.latest) : '暂无对话';
            const sessionLabel = entry.sessionCount === 1 ? '1 个对话' : `${entry.sessionCount} 个对话`;
            list.appendChild(h('button.ws-workspace-item', {
                type: 'button', class: active ? 'active' : '',
                dataset: { workspaceKey: entry.key },
                title: entry.path || '默认工作空间',
                'aria-pressed': active ? 'true' : 'false',
                onclick: () => selectWorkspace(entry),
            },
            h('span.ws-workspace-item-icon', { html: Desk.icon(entry.isDefault ? 'home' : 'folder') }),
            h('span.ws-workspace-item-main',
                h('strong.ws-workspace-item-name.ellipsis', entry.isDefault ? '默认工作空间' : entry.name),
                h('span.ws-workspace-item-path.ellipsis', entry.path || '使用系统默认目录')),
            h('span.ws-workspace-item-meta', h('span', sessionLabel), h('span', latest))));
        });
    }

    function renderWorkspaceSummary(summary) {
        const box = S.el.workspaceSummary;
        if (!box) return;
        box.replaceChildren();
        const entry = S.selectedWorkspace;
        if (!entry) {
            box.appendChild(h('div.ws-summary-empty', '从左侧选择一个对话工作空间查看详情。'));
            return;
        }
        if (!summary) {
            box.appendChild(h('div.ws-summary-loading', h('span.spinner'), '正在读取容量与文件统计…'));
            return;
        }
        if (summary.exists === false) {
            box.appendChild(h('div.ws-summary-error', h('span', { html: Desk.icon('alert') }), '工作空间目录不存在或已被移动。',
                h('span.ws-summary-path', entry.path)));
            return;
        }
        const recent = Array.isArray(summary.recentFiles) ? summary.recentFiles.slice(0, 3) : [];
        const headRight = [
            h('span.badge', `${entry.sessionCount} 个对话`),
            h('button.btn.btn-sm.btn-ghost', {
                type: 'button', title: '在系统文件管理器中打开', 'aria-label': '在系统文件管理器中打开',
                onclick: () => Desk.files.reveal(summary.workspacePath || entry.path).then((r) => { if (r && r.ok === false) Desk.ui.toast(r.error || '打开失败', 'error'); }),
            }, h('span', { html: Desk.icon('folder') }), '打开文件夹'),
        ];
        if (hasIndexBridge()) {
            // 文件索引（@ 文件提及的底座）是 beta.10 之后新增的能力，入口打 BETA 标记。
            const rebuildBtn = h('button.btn.btn-sm.btn-ghost', {
                type: 'button', title: '重建文件索引', 'aria-label': '重建文件索引', disabled: !!S.indexRebuilding,
                onclick: () => rebuildIndex(),
            }, S.indexRebuilding ? h('span.spinner') : h('span', { html: Desk.icon('refresh') }), S.indexRebuilding ? '重建中…' : '重建索引');
            Desk.ui.markBeta(rebuildBtn, { title: '「文件索引」为测试版功能' });
            headRight.push(rebuildBtn);
        }
        box.appendChild(h('div.ws-summary-head',
            h('div.ws-summary-title', h('span.ws-summary-icon', { html: Desk.icon(entry.isDefault ? 'home' : 'folder') }),
                h('div', h('strong', entry.isDefault ? '默认工作空间' : entry.name),
                    h('span.ws-summary-path.ellipsis', { title: summary.workspacePath || entry.path }, summary.workspacePath || entry.path))),
            headRight));
        box.appendChild(h('div.ws-summary-metrics',
            h('div.ws-summary-metric', h('span', '总容量'), h('strong', fmt.bytes(summary.totalBytes || 0))),
            h('div.ws-summary-metric', h('span', '文件数'), h('strong', String(summary.fileCount || 0))),
            h('div.ws-summary-metric', h('span', '目录数'), h('strong', String(summary.directoryCount || 0)))));
        const il = indexLine();
        if (il) box.appendChild(il);
        box.appendChild(h('div.ws-summary-foot',
            h('span', summary.truncated ? '统计已达到扫描上限，数值为近似值' : `扫描于 ${fmt.dateTime(summary.scannedAt)}`),
            recent.length ? h('span', `最近文件 ${recent.length} 个`) : null));
    }

    // 文件索引状态行（.gladosclaw/workspace-index.json）
    function indexLine() {
        if (S.indexRebuilding) {
            return h('div.ws-index-line', h('span.spinner'), h('span', '正在重建文件索引，期间可能有轻微性能影响…'));
        }
        const st = S.indexStatus;
        if (st && st.exists) {
            return h('div.ws-index-line',
                h('span', { html: Desk.icon('file') }),
                h('span', `文件索引已就绪：${st.count} 个条目${st.truncated ? '（已达到上限，部分截断）' : ''}`),
                st.generatedAt ? h('span.faint', fmt.dateTime(st.generatedAt)) : null);
        }
        if (st && st.exists === false) {
            return h('div.ws-index-line.faint',
                h('span', { html: Desk.icon('info') }),
                h('span', '尚未建立文件索引（首次对话发送后自动建立，也可点「重建索引」手动建立）'));
        }
        return null;
    }

    async function loadIndexStatus() {
        if (!S.selectedWorkspace) return;
        const key = S.selectedWorkspace.key;
        const root = indexRoot();
        if (!root || !hasIndexBridge()) { S.indexStatus = null; return; }
        try {
            const st = await window.glaDOS.workspaceStatus(root);
            if (!S.selectedWorkspace || S.selectedWorkspace.key !== key) return;
            S.indexStatus = st || null;
        } catch (_) {
            S.indexStatus = null;
        }
        renderWorkspaceSummary(S.summary);
    }

    async function rebuildIndex() {
        const root = indexRoot();
        if (!root || !hasIndexBridge()) { Desk.ui.toast('当前环境不支持文件索引', 'warning'); return; }
        if (S.indexRebuilding) return;
        S.indexRebuilding = true;
        Desk.ui.toast('正在重建文件索引，期间可能有轻微性能影响…', 'info', 4000);
        renderWorkspaceSummary(S.summary);
        try {
            const res = await window.glaDOS.workspaceRebuild(root);
            if (res && res.ok) {
                Desk.ui.toast(`文件索引已更新（${res.count} 个条目${res.truncated ? '，已达到上限截断' : ''}）`, 'success', 3200);
            } else {
                Desk.ui.toast((res && res.error) || '重建文件索引失败', 'error');
            }
        } catch (err) {
            Desk.ui.toast('重建文件索引失败：' + (err.message || err), 'error');
        } finally {
            S.indexRebuilding = false;
            await loadIndexStatus();
            // 刷新文件树（索引已重建，目录结构可能变化）
            if (S.rootNode) {
                S.rootNode.loaded = false;
                S.rootNode.children = [];
                S.rootNode.count = null;
                await loadDir(S.rootNode);
            }
        }
    }

    async function loadWorkspaceSummary() {
        if (!S.selectedWorkspace) return;
        const selectedKey = S.selectedWorkspace.key;
        S.summary = null;
        renderWorkspaceSummary(null);
        try {
            const summary = await Desk.api.get(workspaceApi('/api/workspace/summary'));
            if (!S.selectedWorkspace || S.selectedWorkspace.key !== selectedKey) return;
            S.summary = summary || null;
            renderWorkspaceSummary(S.summary);
            loadIndexStatus();
        } catch (err) {
            if (!S.selectedWorkspace || S.selectedWorkspace.key !== selectedKey) return;
            S.summary = { exists: false };
            renderWorkspaceSummary(S.summary);
            loadIndexStatus();
            Desk.ui.toast(explain(err, { fallback: '工作空间统计读取失败' }), 'error');
        }
    }

    function resetWorkspaceState() {
        stopPolling();
        if (S.pv) closePreview();
        S.rootAbs = ''; S.rootLabel = '工作空间'; S.sep = '/';
        S.nodes = new Map(); S.rootNode = null; S.rows = []; S.selected = '';
        S.inited = false; S.summary = null;
        S.indexStatus = null; S.indexRebuilding = false;
        S.scan = { running: false, at: null, count: 0, truncated: false, error: '' };
        S.snap = new Map(); S.hist = new Map(); S.known = null; S.firstDone = false; S.snapChars = 0; S.nonText = new Set();
        S.entries = []; S.openChanges = new Set(); S.histPick = new Map(); S.sig = '';
        if (S.el.rootPath) { S.el.rootPath.textContent = '读取中…'; S.el.rootPath.title = ''; }
        renderPreviewEmpty();
    }

    async function selectWorkspace(entry) {
        if (!entry || (S.selectedWorkspace && S.selectedWorkspace.key === entry.key && S.inited)) return;
        S.selectedWorkspace = entry;
        renderWorkspaceList();
        resetWorkspaceState();
        if (!S.visible) return;
        startPolling();
        await init();
    }

    async function loadWorkspaces(force = false) {
        if (S.workspaceLoading && !force) return;
        S.workspaceLoading = true; S.workspaceError = '';
        renderWorkspaceList();
        try {
            const [sessionResult, configResult] = await Promise.allSettled([
                Desk.api.get('/api/sessions'),
                Desk.api.get('/api/config/agent'),
            ]);
            if (sessionResult.status !== 'fulfilled') throw sessionResult.reason || new Error('无法读取对话工作空间');
            const sessions = sessionResult.status === 'fulfilled' && Array.isArray(sessionResult.value) ? sessionResult.value : [];
            const defaultPath = configResult.status === 'fulfilled' && configResult.value
                ? String(configResult.value.workspace || configResult.value.workspacePath || '').trim() : '';
            const byKey = new Map();
            const add = (path, session) => {
                const entry = workspaceEntry(path, session, defaultPath);
                if (!entry.key && !defaultPath) return;
                const existing = byKey.get(entry.key);
                if (!existing) { byKey.set(entry.key, entry); return; }
                if (!existing.sessionKey && entry.sessionKey) existing.sessionKey = entry.sessionKey;
            };
            if (defaultPath) add(defaultPath, sessions.find((session) => !sessionWorkspace(session)));
            sessions.forEach((session) => {
                add(sessionWorkspace(session) || defaultPath, session);
            });
            byKey.forEach((entry) => {
                const related = sessions.filter((session) => workspaceKey(sessionWorkspace(session) || defaultPath) === entry.key);
                entry.sessions = related;
                entry.sessionCount = related.length;
                entry.latest = related.reduce((max, session) => Math.max(max, Number(session.updated || 0)), 0);
                if (!entry.sessionKey) {
                    const representative = related.find((session) => !sessionWorkspace(session)) || related[0];
                    entry.sessionKey = representative && (representative.key || representative.sessionKey) || '';
                }
            });
            S.workspaces = [...byKey.values()].sort((a, b) => (b.latest - a.latest) || a.name.localeCompare(b.name));
            if (!S.workspaces.length && defaultPath) S.workspaces = [workspaceEntry(defaultPath, null, defaultPath)];
            const currentKey = S.selectedWorkspace && S.selectedWorkspace.key;
            S.selectedWorkspace = S.workspaces.find((entry) => entry.key === currentKey) || S.workspaces[0] || null;
        } catch (err) {
            S.workspaceError = explain(err, { fallback: '无法读取对话工作空间' });
        } finally {
            S.workspaceLoading = false;
            renderWorkspaceList();
        }
    }

    // ---------------------------------------------------------------- 文件树
    function mkNode(parent, e) {
        const path = join(parent.path, e.name);
        return { path, name: e.name, isDir: e.type === 'directory', size: e.size || 0, mtime: e.lastModified || 0, depth: parent.depth + 1,
            parent, expanded: false, loaded: false, loading: false, error: '', children: [], count: null };
    }

    function dropSubtree(node) {
        S.nodes.delete(node.path);
        node.children.forEach(dropSubtree);
    }

    function mergeChildren(node, entries) {
        const old = new Map(node.children.map((c) => [c.name, c]));
        const next = [];
        for (const e of entries) {
            const prev = old.get(e.name);
            const isDir = e.type === 'directory';
            if (prev && prev.isDir === isDir) {
                prev.size = e.size || 0; prev.mtime = e.lastModified || 0;
                old.delete(e.name); next.push(prev);
            } else {
                if (prev) { dropSubtree(prev); old.delete(e.name); }
                const c = mkNode(node, e);
                S.nodes.set(c.path, c);
                next.push(c);
            }
        }
        old.forEach(dropSubtree);
        node.children = next;
        node.count = next.length;
    }

    // ---------------------------------------------------------------- 本地文件索引（.gladosclaw/workspace-index.json）
    function indexRoot() {
        const e = S.selectedWorkspace;
        return e && String(e.path || '').trim() ? String(e.path).replace(/[\\/]+$/, '') : '';
    }
    function hasIndexBridge() {
        return !!(window.glaDOS && window.glaDOS.workspaceListDir && window.glaDOS.workspaceStatus && window.glaDOS.workspaceRebuild);
    }
    function invalidateIndex() {
        const root = indexRoot();
        if (root && window.glaDOS && window.glaDOS.workspaceInvalidate) window.glaDOS.workspaceInvalidate(root).catch(() => {});
    }
    // 优先从本地索引读取目录子项（快、离线可用）；无索引或调用失败时回退到后端接口。
    async function loadDirData(node) {
        const root = indexRoot();
        if (root && hasIndexBridge()) {
            try {
                const res = await window.glaDOS.workspaceListDir(root, node.path);
                if (res && res.exists !== false) {
                    return { path: root, exists: true, isDirectory: true, files: res.files || [] };
                }
            } catch (_) { /* 索引不可用，回退后端 */ }
        }
        return Desk.api.get(workspaceApi('/api/workspace/files?path=' + q(node.path)));
    }

    async function loadDir(node) {
        if (node.loadingPromise) return node.loadingPromise;
        node.loading = true; node.error = '';
        rebuildRows();
        node.loadingPromise = (async () => {
            try {
                const data = await loadDirData(node);
                if (node === S.rootNode && data && data.path) {
                    S.rootAbs = data.path;
                    S.sep = data.path.includes('\\') && !data.path.includes('/') ? '\\' : '/';
                    S.rootLabel = data.path.split(/[\\/]/).filter(Boolean).pop() || '工作空间';
                    S.el.rootPath.textContent = data.path;
                    S.el.rootPath.title = data.path;
                }
                if (data && data.exists === false) throw new Desk.api.ApiError('目录不存在', { status: 404 });
                if (data && data.isDirectory === false) throw new Desk.api.ApiError('该路径不是目录', { status: 400 });
                mergeChildren(node, (data && data.files) || []);
                node.loaded = true;
            } catch (err) {
                node.error = explain(err, { uploads: isUploads(node.path), fallback: '目录加载失败' });
            } finally {
                node.loading = false; node.loadingPromise = null;
                rebuildRows();
            }
        })();
        return node.loadingPromise;
    }

    function rebuildRows() {
        const rows = [];
        (function walk(n) {
            rows.push(n);
            if (!(n.isDir && n.expanded)) return;
            if (n.loading && !n.loaded) rows.push({ kind: 'status', depth: n.depth + 1, text: '加载中…', key: n.path + '\u0000l' });
            else if (n.error) rows.push({ kind: 'status', depth: n.depth + 1, text: n.error, error: true, retry: n, key: n.path + '\u0000e' });
            else if (n.loaded && n.children.length === 0) rows.push({ kind: 'status', depth: n.depth + 1, text: '空目录', key: n.path + '\u0000z' });
            else n.children.forEach(walk);
        })(S.rootNode);
        S.rows = rows;
        renderRows();
    }

    function renderRows() {
        const sc = S.el.scroll;
        if (!sc || !S.rootNode) return;
        const total = S.rows.length * ROW_H;
        S.el.spacer.style.height = total + 'px';
        const vh = sc.clientHeight || 400;
        const first = Math.max(0, Math.floor(sc.scrollTop / ROW_H) - 8);
        const last = Math.min(S.rows.length, Math.ceil((sc.scrollTop + vh) / ROW_H) + 8);
        S.el.win.style.transform = `translateY(${first * ROW_H}px)`;
        const frag = document.createDocumentFragment();
        for (let i = first; i < last; i++) frag.appendChild(rowEl(S.rows[i]));
        S.el.win.replaceChildren(frag);
    }

    function rowEl(r) {
        const indent = 10 + (r.depth || 0) * 14;
        if (r.kind === 'status') {
            const el = h('div.ws-row.ws-row-status', { class: r.error ? 'is-error' : '', style: { paddingLeft: indent + 18 + 'px' } }, r.text,
                r.retry ? h('button.btn.btn-ghost.btn-sm', { type: 'button', dataset: { retry: r.retry.path } }, '重试') : null);
            return el;
        }
        const sel = r.path === S.selected;
        const meta = r.isDir ? (r.count !== null ? `${r.count} 项` : '') : fmt.bytes(r.size);
        const time = r.mtime ? fmt.time(r.mtime) : '';
        const label = r.path === '' ? S.rootLabel + '/' : r.name;
        const el = h('div.ws-row', {
            role: 'treeitem', class: sel ? 'selected' : '', style: { paddingLeft: indent + 'px' },
            'aria-level': String(r.depth + 1), 'aria-selected': sel ? 'true' : 'false',
            'aria-expanded': r.isDir ? (r.expanded ? 'true' : 'false') : null,
            dataset: { path: r.path, dir: r.isDir ? '1' : '0' }, title: r.path || S.rootAbs,
        },
        h('span.ws-chev', { class: r.isDir && r.expanded ? 'open' : '', html: r.isDir ? Desk.icon('chevron-right') : '' }),
        h('span.ws-ic', { class: r.isDir ? 'dir' : 'file', html: Desk.icon(r.isDir ? 'folder' : 'file') }),
        h('span.ws-name', label),
        r.loading ? h('span.spinner.ws-mini') : null,
        h('span.ws-meta', meta, time ? h('span.ws-time', time) : null),
        h('button.btn.btn-ghost.btn-icon.btn-sm.ws-more', { type: 'button', title: '更多操作', 'aria-label': '更多操作', dataset: { more: r.path }, html: Desk.icon('more') }));
        return el;
    }

    function scrollToPath(path) {
        const idx = S.rows.findIndex((r) => r.path === path && !r.kind);
        if (idx < 0) return;
        const sc = S.el.scroll;
        const top = idx * ROW_H;
        if (top < sc.scrollTop || top + ROW_H > sc.scrollTop + sc.clientHeight) sc.scrollTop = Math.max(0, top - sc.clientHeight / 3);
        renderRows();
    }

    async function toggleDir(node) {
        if (node.expanded) { node.expanded = false; rebuildRows(); return; }
        node.expanded = true;
        if (!node.loaded) await loadDir(node); else rebuildRows();
    }

    function select(path) {
        S.selected = path;
        renderRows();
        updateUploadTitle();
    }

    function currentDir() {
        const n = S.nodes.get(S.selected);
        if (!n) return '';
        return n.isDir ? n.path : dirName(n.path);
    }

    function updateUploadTitle() {
        const d = currentDir();
        S.el.uploadBtn.title = `上传到 ${d ? d + '/' : '工作空间根目录'}`;
    }

    function onTreeClick(e) {
        const more = e.target.closest('[data-more]');
        const retry = e.target.closest('[data-retry]');
        if (retry) { const n = S.nodes.get(retry.dataset.retry); if (n) loadDir(n); return; }
        if (more) {
            const n = S.nodes.get(more.dataset.more);
            if (n) showMenu(n, more);
            e.stopPropagation();
            return;
        }
        const row = e.target.closest('.ws-row[data-path]');
        if (!row) return;
        const node = S.nodes.get(row.dataset.path);
        if (!node) return;
        select(node.path);
        if (node.isDir) toggleDir(node); else openFile(node.path);
        S.el.scroll.focus({ preventScroll: true });
    }

    function onTreeContext(e) {
        const row = e.target.closest('.ws-row[data-path]');
        if (!row) return;
        e.preventDefault();
        const node = S.nodes.get(row.dataset.path);
        if (!node) return;
        select(node.path);
        const anchor = h('div', { style: { position: 'fixed', left: e.clientX + 'px', top: e.clientY + 'px', width: '1px', height: '1px' } });
        document.body.appendChild(anchor);
        const clean = () => setTimeout(() => anchor.remove(), 0);
        document.addEventListener('mousedown', clean, { capture: true, once: true });
        document.addEventListener('keydown', clean, { capture: true, once: true });
        showMenu(node, anchor);
    }

    function onTreeKey(e) {
        const idx = S.rows.findIndex((r) => !r.kind && r.path === S.selected);
        const node = idx >= 0 ? S.rows[idx] : null;
        const move = (d) => {
            let i = idx < 0 ? (d > 0 ? -1 : S.rows.length) : idx;
            do { i += d; } while (i >= 0 && i < S.rows.length && S.rows[i].kind);
            if (i >= 0 && i < S.rows.length) { select(S.rows[i].path); scrollToPath(S.rows[i].path); }
        };
        switch (e.key) {
        case 'ArrowDown': e.preventDefault(); move(1); break;
        case 'ArrowUp': e.preventDefault(); move(-1); break;
        case 'ArrowRight':
            if (node && node.isDir) { e.preventDefault(); if (!node.expanded) toggleDir(node); else move(1); }
            break;
        case 'ArrowLeft':
            if (node) {
                e.preventDefault();
                if (node.isDir && node.expanded) toggleDir(node);
                else if (node.parent) { select(node.parent.path); scrollToPath(node.parent.path); }
            }
            break;
        case 'Enter': case ' ':
            if (node) { e.preventDefault(); if (node.isDir) toggleDir(node); else openFile(node.path); }
            break;
        case 'F2': if (node && node !== S.rootNode) { e.preventDefault(); renameNode(node); } break;
        case 'Delete': if (node && node !== S.rootNode) { e.preventDefault(); deleteNode(node); } break;
        default:
        }
    }

    // ---------------------------------------------------------------- 菜单与文件操作
    function fullPath(p) { return p ? S.rootAbs + S.sep + (S.sep === '\\' ? p.replace(/\//g, '\\') : p) : S.rootAbs; }

    async function showMenu(node, anchor) {
        const items = [];
        if (node.isDir) {
            items.push({ label: '新建文件夹', onClick: () => newFolder(node) });
            items.push({ label: '上传到此文件夹', onClick: () => pickAndUpload(node.path) });
        } else {
            items.push({ label: '预览', onClick: () => { select(node.path); openFile(node.path); } });
            items.push({ label: '下载', onClick: () => downloadFile(node.path) });
            // 知识库清单要在菜单里直接列出来：只写"存入知识库"的话，用户不知道会进哪个库。
            // warm() 命中缓存时只是一个微任务，右键菜单不会卡住。
            await Desk.kb.warm();
            items.push({ sep: true });
            items.push(...Desk.kb.items({ path: node.path, read: () => readText(node.path) }));
        }
        items.push({ sep: true });
        items.push({ label: '复制相对路径', onClick: () => copyText(node.path || '.') });
        items.push({ label: '复制完整路径', onClick: () => copyText(fullPath(node.path)) });
        items.push({ label: '在系统文件管理器中显示', onClick: () => Desk.files.reveal(fullPath(node.path)) });
        if (node !== S.rootNode) {
            items.push({ sep: true });
            items.push({ label: '重命名', onClick: () => renameNode(node) });
            items.push({ label: '删除', onClick: () => deleteNode(node) });
        }
        Desk.ui.menu(anchor, items, { align: 'left', minWidth: 168 });
    }

    function validName(name, siblings, self) {
        const n = (name || '').trim();
        if (!n) return { err: '名称不能为空' };
        if (n === '.' || n === '..' || /[\\/\u0000]/.test(n)) return { err: '名称不能为 . 或 .. ，也不能包含 / \\' };
        if (siblings && siblings.some((c) => c.name === n && c !== self)) return { err: `“${n}”已存在` };
        return { name: n };
    }

    async function ensureLoaded(node) { if (!node.loaded) await loadDir(node); return node.error ? false : true; }

    async function newFolder(parent) {
        if (!(await ensureLoaded(parent))) { Desk.ui.toast(parent.error || '目录加载失败', 'error'); return; }
        const name = await Desk.ui.prompt({ title: '新建文件夹', label: `位置：${parent.path ? parent.path + '/' : '工作空间根目录'}`, placeholder: '文件夹名称', confirmLabel: '创建' });
        if (name === null) return;
        const v = validName(name, parent.children);
        if (v.err) { Desk.ui.toast(v.err, 'warning'); return; }
        try {
            await Desk.api.post(workspaceApi('/api/workspace/mkdir'), { path: join(parent.path, v.name) });
            invalidateIndex();
            parent.expanded = true;
            await loadDir(parent);
            select(join(parent.path, v.name));
            scrollToPath(join(parent.path, v.name));
            Desk.ui.toast('文件夹已创建', 'success', 1800);
            scanChanges();
        } catch (err) {
            Desk.ui.toast(explain(err, { fallback: '创建文件夹失败' }), 'error');
        }
    }

    async function renameNode(node) {
        const parent = node.parent;
        const name = await Desk.ui.prompt({ title: node.isDir ? '重命名文件夹' : '重命名文件', label: '新名称', value: node.name, confirmLabel: '重命名' });
        if (name === null || name.trim() === node.name) return;
        await ensureLoaded(parent);
        const v = validName(name, parent.children, node);
        if (v.err) { Desk.ui.toast(v.err, 'warning'); return; }
        const oldPath = node.path; const newPath = join(parent.path, v.name);
        try {
            await Desk.api.put(workspaceApi('/api/workspace/rename'), { path: oldPath, newName: v.name });
        } catch (err) {
            Desk.ui.toast(explain(err, { fallback: '重命名失败，目标可能已存在或被占用。' }), 'error');
            return;
        }
        invalidateIndex();
        const affected = S.selected === oldPath || S.selected.startsWith(oldPath + '/');
        const wasFile = S.pv && S.pv.path === S.selected;
        await loadDir(parent);
        if (affected) {
            S.selected = newPath + S.selected.slice(oldPath.length);
            if (wasFile && !node.isDir) openFile(S.selected); else if (S.pv && S.pv.path.startsWith(oldPath)) closePreview();
        }
        rebuildRows();
        Desk.ui.toast('已重命名', 'success', 1800);
        scanChanges();
    }

    async function deleteNode(node) {
        const ok = await Desk.ui.confirm({
            title: node.isDir ? '删除文件夹' : '删除文件',
            message: node.isDir ? `确定删除文件夹“${node.name}”及其全部内容吗？此操作无法撤销。` : `确定删除文件“${node.name}”吗？此操作无法撤销。`,
            confirmLabel: '删除', danger: true,
        });
        if (!ok) return;
        try {
            await Desk.api.del(workspaceApi('/api/workspace/delete'), { path: node.path });
        } catch (err) {
            Desk.ui.toast(explain(err, { fallback: '删除失败' }), 'error');
            return;
        }
        invalidateIndex();
        const affected = S.selected === node.path || S.selected.startsWith(node.path + '/');
        if (affected) { S.selected = ''; if (S.pv) closePreview(); updateUploadTitle(); }
        await loadDir(node.parent);
        Desk.ui.toast('已删除', 'success', 1800);
        scanChanges();
    }

    // ---------------------------------------------------------------- 预览
    function clearPvUrls() { S.pvUrls.forEach((u) => URL.revokeObjectURL(u)); S.pvUrls = []; }

    function closePreview() {
        S.pvSeq++; clearPvUrls(); S.pv = null;
        renderPreviewEmpty();
        switchTab('changes');
    }

    function renderPreviewEmpty() {
        S.el.pvBody.replaceChildren(Desk.ui.empty({ icon: 'file', title: '选择文件以预览', desc: '在左侧文件树中点击文件，可预览文本、Markdown、代码和图片。' }));
        S.el.pvHead.replaceChildren();
    }

    function switchTab(tab) {
        S.tab = tab;
        S.el.tabChanges.setAttribute('aria-selected', String(tab === 'changes'));
        S.el.tabPreview.setAttribute('aria-selected', String(tab === 'preview'));
        S.el.tabChanges.classList.toggle('active', tab === 'changes');
        S.el.tabPreview.classList.toggle('active', tab === 'preview');
        S.el.paneChanges.hidden = tab !== 'changes';
        S.el.panePreview.hidden = tab !== 'preview';
        S.el.scanStatus.hidden = tab !== 'changes';
    }

    function numberedLines(lines, start, limit) {
        const end = Math.min(lines.length, start + limit);
        const frag = document.createDocumentFragment();
        for (let i = start; i < end; i++) {
            frag.appendChild(h('div.ws-line', h('span.ws-ln', String(i + 1)), h('span.ws-lt', lines[i] === '' ? '​' : lines[i])));
        }
        return frag;
    }

    function textView(content) {
        const lines = splitLines(content);
        const wrap = h('div.ws-code');
        const body = h('div.ws-lines');
        wrap.appendChild(body);
        let shown = 0;
        const more = h('button.btn.btn-sm.ws-more-btn', { type: 'button' });
        const step = () => {
            body.appendChild(numberedLines(lines, shown, PAGE_LINES * 5));
            shown = Math.min(lines.length, shown + PAGE_LINES * 5);
            if (shown >= lines.length) more.remove(); else more.textContent = `显示更多（剩余 ${fmt.number(lines.length - shown)} 行）`;
        };
        more.addEventListener('click', step);
        if (lines.length === 0) body.appendChild(h('div.ws-empty-file', '（空文件）'));
        else { step(); if (shown < lines.length) wrap.appendChild(more); }
        return wrap;
    }

    function infoCard(path, node, reason, { downloadable }) {
        return h('div.ws-info', h('span.ws-info-ic', { html: Desk.icon('file') }),
            h('div.ws-info-name', baseName(path)),
            h('div.small.muted', [node && !node.isDir ? fmt.bytes(node.size) : '', node && node.mtime ? ' · ' + fmt.time(node.mtime) : ''].join('')),
            h('div.small.muted.ws-info-reason', reason),
            downloadable ? h('button.btn', { type: 'button', onclick: () => downloadFile(path) }, h('span', { html: Desk.icon('download') }), '下载') : null);
    }

    function renderPvHead(path, node, extra) {
        const dir = dirName(path);
        const electronPreview = h('button.btn.btn-sm', {
            type: 'button', title: '在 Electron 窗口中预览', 'data-act': 'electron-preview',
            onclick: () => previewPath(path).catch((err) => Desk.ui.toast(err.message || '预览失败', 'error')),
        }, h('span', { html: Desk.icon('external-link') }), '预览');
        const absolute = fullPath(path);
        const reveal = h('button.btn.btn-sm.btn-ghost', {
            type: 'button', title: '在系统文件管理器中显示', 'aria-label': '在系统文件管理器中显示',
            onclick: () => Desk.files.reveal(absolute).then((r) => { if (r && r.ok === false) Desk.ui.toast(r.error || '打开失败', 'error'); }),
        }, h('span', { html: Desk.icon('folder') }), '文件管理器');
        const system = ['html', 'htm'].includes(extOf(baseName(path))) ? h('button.btn.btn-sm.btn-ghost', {
            type: 'button', title: '使用系统默认浏览器打开', 'aria-label': '使用系统默认浏览器打开',
            onclick: () => Desk.files.openBrowser(absolute).then((r) => { if (r && r.ok === false) Desk.ui.toast(r.error || '打开失败', 'error'); }),
        }, h('span', { html: Desk.icon('external-link') }), '系统浏览器') : null;
        S.el.pvHead.replaceChildren(...[
            h('div.ws-pv-title', h('span.ws-pv-dir', dir ? dir + '/' : ''), h('span.ws-pv-name', baseName(path))),
            h('div.ws-pv-meta.micro.faint', [node && node.size !== undefined && !node.isDir ? fmt.bytes(node.size) : '', node && node.mtime ? fmt.time(node.mtime) : ''].filter(Boolean).join(' · ')),
            h('div.spacer'),
            extra || null,
            electronPreview, reveal, system,
            h('button.btn.btn-sm', { type: 'button', title: '下载', 'data-act': 'download', onclick: () => downloadFile(path) }, h('span', { html: Desk.icon('download') }), '下载'),
            h('button.btn.btn-sm.btn-ghost', { type: 'button', title: '复制相对路径', onclick: () => copyText(path) }, h('span', { html: Desk.icon('copy') }), '复制路径'),
            h('button.btn.btn-sm.btn-ghost.btn-icon', { type: 'button', title: '关闭预览', 'aria-label': '关闭预览', onclick: closePreview, html: Desk.icon('x') }),
        ].filter(Boolean));
    }

    function normalizePreviewValue(raw) {
        return String(raw || '').trim().replace(/\\/g, '/').replace(/^\.\/+/, '').replace(/^\/+/, '').replace(/\/+$/, '');
    }

    function relativeToRoot(raw, root) {
        const value = String(raw || '').trim().replace(/\\/g, '/');
        const normalizedRoot = String(root || '').trim().replace(/\\/g, '/').replace(/\/+$/, '');
        if (!normalizedRoot) return '';
        if (value === normalizedRoot) return '';
        if (value.startsWith(normalizedRoot + '/')) return normalizePreviewValue(value.slice(normalizedRoot.length));
        return '';
    }

    function pathForRoot(root, rel) {
        const base = String(root || '').trim();
        if (!base) return rel;
        const separator = base.includes('\\') && !base.includes('/') ? '\\' : '/';
        return base.replace(/[\\/]+$/, '') + separator + (separator === '\\' ? rel.replace(/\//g, '\\') : rel);
    }

    /**
     * 把"工作区相对路径 / 绝对路径 / 会话内路径"解析成 {@code { rel, root, requestKey }}。
     * 预览与"存进知识库"必须走同一套解析：一个按会话根目录找文件，另一个按默认工作区找，
     * 同一行文件就会指向不同内容。
     */
    async function resolveTarget(raw, sessionKeyOverride, rootOverride, alternateRoots = []) {
        const key = String(sessionKeyOverride || (S.selectedWorkspace && S.selectedWorkspace.sessionKey) || sessionKey() || '');
        const roots = [];
        const addRoot = (root, session) => {
            const path = String(root || '').trim();
            if (!path || roots.some((entry) => entry.path.replace(/[\\/]+$/, '') === path.replace(/[\\/]+$/, ''))) return;
            roots.push({ path, sessionKey: String(session || '') });
        };
        addRoot(rootOverride, key);
        (Array.isArray(alternateRoots) ? alternateRoots : [alternateRoots]).forEach((entry) => {
            if (typeof entry === 'string') addRoot(entry, '');
            else if (entry && typeof entry === 'object') addRoot(entry.path, entry.sessionKey);
        });

        let rel = '';
        let selectedRoot = roots[0] || { path: '', sessionKey: key };
        const rawValue = String(raw || '').trim();
        const absolute = /^[A-Za-z]:[\\/]/.test(rawValue) || rawValue.startsWith('/') || rawValue.startsWith('\\\\');
        if (absolute) {
            for (const candidate of roots) {
                const candidateRel = relativeToRoot(rawValue, candidate.path);
                if (candidateRel) { rel = candidateRel; selectedRoot = candidate; break; }
            }
        } else if (rawValue && !rawValue.split(/[\\/]/).includes('..')) {
            rel = normalizePreviewValue(rawValue);
        }

        if (!rel && key) {
            try {
                const summary = await Desk.api.get(workspaceApiFor('/api/workspace/summary', key));
                const currentRoot = summary && summary.workspacePath;
                addRoot(currentRoot, key);
                const candidateRel = relativeToRoot(rawValue, currentRoot);
                if (candidateRel) { rel = candidateRel; selectedRoot = roots.find((entry) => entry.path === currentRoot) || { path: currentRoot, sessionKey: key }; }
            } catch (_) { /* 下面给出统一的路径提示 */ }
        }
        if (!rel) throw new Error('文件路径不在当前工作空间或默认工作空间内');
        return { rel, root: selectedRoot, requestKey: selectedRoot.sessionKey };
    }

    /** 读取工作区文件的文本内容，供"存进知识库"使用；返回相对路径以便稳定文档身份。 */
    async function readText(raw, sessionKeyOverride, rootOverride, alternateRoots = []) {
        const { rel, requestKey } = await resolveTarget(raw, sessionKeyOverride, rootOverride, alternateRoots);
        if (isUploads(rel)) {
            return { text: await (await fetchBlob('/api/files/' + encSegs(rel))).text(), relativePath: rel };
        }
        const data = await Desk.api.get(workspaceApiFor('/api/workspace/content?path=' + q(rel), requestKey));
        if (!data || data.isText === false) throw new Error('该文件不是可导入的文本文件');
        return { text: String(data.content || ''), relativePath: rel };
    }

    async function previewPath(raw, sessionKeyOverride, rootOverride, alternateRoots = []) {
        const { rel, root: selectedRoot, requestKey } = await resolveTarget(raw, sessionKeyOverride, rootOverride, alternateRoots);
        const name = baseName(rel);
        const ext = extOf(name);
        const kind = ext === 'pdf' ? 'pdf' : IMAGE_EXT.has(ext) ? 'image' : MD_EXT.has(ext) ? 'markdown' : ['html', 'htm'].includes(ext) ? 'html' : 'text';
        const absolutePath = pathForRoot(selectedRoot.path, rel);
        const payload = { kind, title: name, key: `${requestKey}:${rel}` };
        if (kind === 'html' && absolutePath && Desk.files?.previewLocal) {
            const result = await Desk.files.previewLocal(absolutePath);
            if (!result || result.ok === false) throw new Error(result && result.error || '打开预览失败');
            return result;
        }
        if (kind === 'image' || kind === 'pdf') {
            const blob = isUploads(rel)
                ? await fetchBlob('/api/files/' + encSegs(rel))
                : await fetchBlob(workspaceApiFor('/api/workspace/raw?path=' + q(rel), requestKey));
            payload.src = await readDataUrl(blob);
            if (kind === 'pdf' && !/^data:application\/pdf[;,]/i.test(payload.src)) {
                payload.src = payload.src.replace(/^data:[^;,]+/i, 'data:application/pdf');
            }
        } else if (isUploads(rel)) {
            payload.content = await (await fetchBlob('/api/files/' + encSegs(rel))).text();
        } else {
            const data = await Desk.api.get(workspaceApiFor('/api/workspace/content?path=' + q(rel), requestKey));
            if (!data || data.isText === false) throw new Error('该文件不是可预览的文本文件');
            payload.content = String(data.content || '');
        }
        if (!window.glaDOS || typeof window.glaDOS.previewFile !== 'function') throw new Error('当前 Desktop 版本不支持 Electron 文件预览');
        const result = await window.glaDOS.previewFile(payload);
        if (!result || result.ok === false) throw new Error(result && result.error || '打开预览失败');
        return result;
    }

    async function openFile(path) {
        S.selected = path;
        renderRows();
        updateUploadTitle();
        const node = S.nodes.get(path) || null;
        const seq = ++S.pvSeq;
        clearPvUrls();
        S.pv = { path, kind: 'loading' };
        switchTab('preview');
        renderPvHead(path, node);
        S.el.pvBody.replaceChildren(Desk.ui.loading('加载预览…'));
        const ext = extOf(baseName(path));
        const up = isUploads(path);
        const stale = () => seq !== S.pvSeq;
        try {
            if (up) {
                if (IMAGE_EXT.has(ext)) {
                    const blob = await fetchBlob('/api/files/' + encSegs(path));
                    if (stale()) return;
                    showImage(path, node, blob, seq);
                } else if (ext === 'txt' || ext === 'json') {
                    const blob = await fetchBlob('/api/files/' + encSegs(path));
                    const text = await blob.text();
                    if (stale()) return;
                    showText(path, node, text, seq);
                } else {
                    // 先探测归属：无权时给出明确提示，而不是等到点下载才失败
                    await fetchBlob('/api/files/' + encSegs(path));
                    if (stale()) return;
                    S.pv = { path, kind: 'info', downloadable: true };
                    S.el.pvBody.replaceChildren(infoCard(path, node, '该类型暂不支持在线预览，可下载后用本机应用打开。', { downloadable: true }));
                }
                return;
            }
            if (IMAGE_EXT.has(ext)) {
                const blob = await fetchBlob(workspaceApi('/api/workspace/raw?path=' + q(path)));
                if (stale()) return;
                showImage(path, node, blob, seq);
                return;
            }
            if (ext === 'pdf') {
                const blob = await fetchBlob(workspaceApi('/api/workspace/raw?path=' + q(path)));
                if (stale()) return;
                S.pv = { path, kind: 'info', downloadable: true, blob };
                S.el.pvBody.replaceChildren(infoCard(path, node, 'PDF 已加载。点击“预览”在桌面窗口中打开。', { downloadable: true }));
                return;
            }
            if (BINARY_EXT.has(ext)) {
                S.pv = { path, kind: 'info', downloadable: false };
                S.el.pvBody.replaceChildren(infoCard(path, node, '二进制文件：后端仅提供文本、图片与 PDF 的读取，暂不支持预览或下载。', { downloadable: false }));
                hideDownload();
                return;
            }
            const data = await Desk.api.get(workspaceApi('/api/workspace/content?path=' + q(path)));
            if (stale()) return;
            if (!data.isText) {
                S.pv = { path, kind: 'info', downloadable: false };
                S.el.pvBody.replaceChildren(infoCard(path, Object.assign({}, node || {}, { size: data.size, isDir: false }), '二进制文件：后端仅提供文本、图片与 PDF 的读取，暂不支持预览或下载。', { downloadable: false }));
                hideDownload();
                return;
            }
            showText(path, node || { size: data.size }, data.content, seq);
            seedSnapshot(path, node, data.content);
        } catch (err) {
            if (stale()) return;
            const locked = err && err.status === 403;
            S.pv = { path, kind: 'error' };
            S.el.pvBody.replaceChildren(h('div.empty.ws-pv-error', { role: 'alert' },
                h('span', { html: Desk.icon(locked ? 'shield' : 'alert') }),
                h('div.empty-title', locked ? '无法访问该文件' : '无法预览该文件'),
                h('div.small.ws-pv-error-msg', explain(err, { uploads: up, fallback: '读取文件失败' }))));
            hideDownload();
        }
    }

    function hideDownload() {
        const b = S.el.pvHead.querySelector('[data-act="download"]');
        if (b) b.remove();
    }

    function showImage(path, node, blob, seq) {
        const url = URL.createObjectURL(blob);
        S.pvUrls.push(url);
        S.pv = { path, kind: 'image', downloadable: true };
        const dim = h('span.micro.faint');
        const img = h('img.ws-img', { src: url, alt: baseName(path) });
        img.addEventListener('load', () => { if (seq === S.pvSeq) dim.textContent = `${img.naturalWidth} × ${img.naturalHeight}`; });
        img.addEventListener('error', () => { dim.textContent = '图片无法解码'; });
        S.el.pvBody.replaceChildren(h('div.ws-img-wrap', img, dim));
    }

    function showText(path, node, content, seq) {
        const md = MD_EXT.has(extOf(baseName(path)));
        S.pv = { path, kind: md ? 'markdown' : 'text', downloadable: true, content };
        const note = baseName(path).toUpperCase() === 'DREAMS.MD' ? h('div.notice.small.ws-note', DIARY_NOTE) : null;
        const holder = h('div.ws-pv-content');
        const renderMode = (mode) => {
            if (seq !== S.pvSeq) return;
            holder.replaceChildren();
            if (mode === 'render') {
                const box = h('div.ws-md');
                Desk.md.mount(box, content.length > 400000 ? content.slice(0, 400000) : content);
                holder.appendChild(box);
                if (content.length > 400000) holder.appendChild(h('div.small.muted.ws-trunc', '内容较长，渲染仅显示前 400,000 个字符，请切换到“源码”查看全部。'));
            } else holder.appendChild(textView(content));
        };
        const wrap = h('div.ws-pv-wrap', note);
        let extra = null;
        if (md) {
            const tr = h('button.tab.active', { type: 'button', 'aria-selected': 'true' }, '渲染');
            const ts = h('button.tab', { type: 'button', 'aria-selected': 'false' }, '源码');
            const set = (mode) => { tr.classList.toggle('active', mode === 'render'); ts.classList.toggle('active', mode === 'source'); tr.setAttribute('aria-selected', String(mode === 'render')); ts.setAttribute('aria-selected', String(mode === 'source')); renderMode(mode); };
            tr.addEventListener('click', () => set('render')); ts.addEventListener('click', () => set('source'));
            extra = h('div.tabs.ws-mini-tabs', tr, ts);
        }
        if (S.hist.has(path) && S.hist.get(path).length) {
            const btn = h('button.btn.btn-sm.btn-ghost', { type: 'button', onclick: () => { S.openChanges.add(path); switchTab('changes'); renderChanges(true); } }, h('span', { html: Desk.icon('git-diff') }), '查看变更');
            extra = extra ? h('div.ws-pv-extra', extra, btn) : btn;
        }
        renderPvHead(path, node, extra);
        wrap.appendChild(holder);
        S.el.pvBody.replaceChildren(wrap);
        renderMode(md ? 'render' : 'source');
    }

    async function downloadFile(path) {
        try {
            const ext = extOf(baseName(path));
            let blob;
            if (isUploads(path)) blob = await fetchBlob('/api/files/' + encSegs(path));
            else if (IMAGE_EXT.has(ext) || ext === 'pdf') blob = await fetchBlob(workspaceApi('/api/workspace/raw?path=' + q(path)));
            else if (BINARY_EXT.has(ext)) { Desk.ui.toast('该类型后端暂不支持下载（仅支持文本、图片与 PDF）。', 'warning'); return; }
            else {
                const data = await Desk.api.get(workspaceApi('/api/workspace/content?path=' + q(path)));
                if (!data.isText) { Desk.ui.toast('该文件是二进制文件，后端暂不支持下载。', 'warning'); return; }
                blob = new Blob([data.content], { type: 'text/plain;charset=utf-8' });
            }
            const url = URL.createObjectURL(blob);
            const a = h('a', { href: url, download: baseName(path), style: { display: 'none' } });
            document.body.appendChild(a);
            a.click();
            a.remove();
            setTimeout(() => URL.revokeObjectURL(url), 30000);
        } catch (err) {
            Desk.ui.toast(explain(err, { uploads: isUploads(path), fallback: '下载失败' }), 'error');
        }
    }

    // ---------------------------------------------------------------- 最近变更（遍历 + 快照比对）
    function snapSet(path, rec) {
        const prev = S.snap.get(path);
        if (prev) S.snapChars -= prev.content.length;
        S.snap.set(path, rec);
        S.snapChars += rec.content.length;
        if (S.snapChars > SNAP_TOTAL_CHARS) {
            const olds = Array.from(S.snap.entries()).sort((x, y) => x[1].mtime - y[1].mtime);
            for (const [k, v] of olds) {
                if (S.snapChars <= SNAP_TOTAL_CHARS * 0.8) break;
                if (k === path) continue;
                S.snap.delete(k); S.snapChars -= v.content.length;
            }
        }
    }

    function seedSnapshot(path, node, content) {
        if (S.snap.has(path) || content.length > SNAP_MAX_BYTES) return;
        snapSet(path, { mtime: node ? node.mtime : 0, size: node ? node.size : content.length, content });
    }

    async function listDirRaw(rel) {
        const data = await Desk.api.get(workspaceApi('/api/workspace/files?path=' + q(rel)));
        return (data && data.exists !== false && data.isDirectory !== false && data.files) || [];
    }

    async function walkFiles() {
        const files = [];
        let dirs = 0; let truncated = false;
        let level = [{ path: '', depth: 0 }];
        while (level.length) {
            const next = [];
            await pool(level, 6, async (d) => {
                if (dirs >= SCAN_MAX_DIRS) { truncated = true; return; }
                dirs++;
                let list;
                try { list = await listDirRaw(d.path); } catch (_) { return; }
                for (const e of list) {
                    const p = join(d.path, e.name);
                    if (e.type === 'directory') {
                        if (SCAN_SKIP_DIRS.has(e.name) && (d.path === '' || e.name !== 'uploads')) continue;
                        if (d.depth + 1 >= SCAN_MAX_DEPTH) { truncated = true; continue; }
                        next.push({ path: p, depth: d.depth + 1 });
                    } else if (e.name !== '.DS_Store') {
                        files.push({ path: p, name: e.name, size: e.size || 0, mtime: e.lastModified || 0 });
                    }
                }
            });
            level = next;
        }
        return { files, truncated };
    }

    function pushHist(path, rec) {
        const list = S.hist.get(path) || [];
        list.unshift(rec);
        if (list.length > HIST_MAX) list.length = HIST_MAX;
        S.hist.set(path, list);
    }

    async function scanChanges(opts = {}) {
        if (S.scan.running) return;
        S.scan.running = true; S.scan.error = '';
        updateScanStatus();
        try {
            const { files, truncated } = await walkFiles();
            files.sort((x, y) => y.mtime - x.mtime);
            const nowKnown = new Set(files.map((f) => f.path));
            const wasFirst = !S.firstDone;
            const prevKnown = S.known;
            const cands = files.filter((f) => f.size <= SNAP_MAX_BYTES && !BINARY_EXT.has(extOf(f.name))).slice(0, SNAP_MAX_FILES);
            const fetches = [];
            for (const f of cands) {
                const prev = S.snap.get(f.path);
                if (prev && prev.mtime === f.mtime && prev.size === f.size) continue;
                if (S.nonText.has(f.path + '@' + f.mtime)) continue;
                fetches.push({ f, prev });
            }
            await pool(fetches, 4, async ({ f, prev }) => {
                let data;
                try { data = await Desk.api.get(workspaceApi('/api/workspace/content?path=' + q(f.path))); } catch (_) { return; }
                if (!data.isText) { S.nonText.add(f.path + '@' + f.mtime); return; }
                const content = data.content || '';
                if (prev) {
                    if (prev.content !== content) {
                        const d = lineDiff(prev.content, content);
                        if (d.added + d.removed > 0) pushHist(f.path, { ts: f.mtime, kind: 'M', added: d.added, removed: d.removed, diff: d });
                    }
                } else if (wasFirst) {
                    // 首次扫描：只建立基线，不产生变更记录
                } else if (!prevKnown || !prevKnown.has(f.path)) {
                    const d = wholeDiff(content, '+');
                    pushHist(f.path, { ts: f.mtime, kind: 'A', added: d.added, removed: 0, diff: d });
                } else {
                    pushHist(f.path, { ts: f.mtime, kind: 'M', noBase: true, content: content.length > 200000 ? content.slice(0, 200000) : content });
                }
                snapSet(f.path, { mtime: f.mtime, size: f.size, content });
            });
            if (prevKnown) {
                for (const p of prevKnown) {
                    if (nowKnown.has(p)) continue;
                    const prev = S.snap.get(p);
                    if (prev) {
                        const d = wholeDiff(prev.content, '-');
                        pushHist(p, { ts: Date.now(), kind: 'D', added: 0, removed: d.removed, diff: d });
                        S.snapChars -= prev.content.length; S.snap.delete(p);
                    }
                }
            }
            S.known = nowKnown; S.firstDone = true;
            S.scan.count = files.length; S.scan.truncated = truncated; S.scan.at = new Date();
            buildEntries(files);
        } catch (err) {
            S.scan.error = explain(err, { fallback: '扫描工作空间失败' });
        } finally {
            S.scan.running = false;
            updateScanStatus();
            renderChanges(opts.force);
        }
    }

    function buildEntries(files) {
        const entries = files.slice(0, RECENT_SHOW).map((f) => ({ path: f.path, mtime: f.mtime, size: f.size, deleted: false }));
        const have = new Set(entries.map((e) => e.path));
        for (const [p, list] of S.hist) {
            if (list[0].kind === 'D' && !S.known.has(p) && !have.has(p)) entries.push({ path: p, mtime: list[0].ts, size: 0, deleted: true });
            else if (!have.has(p) && S.known.has(p) && list[0].ts >= (entries.length ? entries[entries.length - 1].mtime : 0)) {
                const f = files.find((x) => x.path === p);
                if (f) entries.push({ path: p, mtime: f.mtime, size: f.size, deleted: false });
            }
        }
        entries.sort((x, y) => y.mtime - x.mtime);
        S.entries = entries;
    }

    function updateScanStatus() {
        const s = S.scan;
        let t;
        if (s.running) t = '扫描中…';
        else if (s.error) t = s.error;
        else if (s.at) t = `共 ${fmt.number(s.count)} 个文件 · ${clock(s.at)} 更新${s.truncated ? ' · 仅扫描了部分目录' : ''}`;
        else t = '';
        S.el.scanStatus.textContent = t;
        S.el.scanStatus.classList.toggle('is-error', Boolean(s.error));
    }

    function statKind(k) {
        return h('span.badge.ws-kind', { class: k === 'A' ? 'success' : k === 'D' ? 'error' : '', title: k === 'A' ? '新增' : k === 'D' ? '已删除' : '已修改' }, k);
    }

    function diffRow(l) {
        if (l.t === '@') return h('div.ws-dl.hunk', h('span.ws-dn'), h('span.ws-dn'), h('span.ws-ds'), h('span.ws-dt', l.s));
        return h('div.ws-dl', { class: l.t === '+' ? 'add' : l.t === '-' ? 'del' : '' },
            h('span.ws-dn', l.o === null ? '' : String(l.o)), h('span.ws-dn', l.n === null ? '' : String(l.n)),
            h('span.ws-ds', l.t === ' ' ? '' : l.t), h('span.ws-dt', l.s === '' ? '​' : l.s));
    }

    function diffView(d) {
        const flat = [];
        d.hunks.forEach((hk) => { flat.push({ t: '@', s: hk.header }); hk.lines.forEach((l) => flat.push(l)); });
        const box = h('div.ws-diff');
        const body = h('div.ws-diff-body');
        box.appendChild(body);
        let shown = 0;
        const more = h('button.btn.btn-sm.ws-more-btn', { type: 'button' });
        const step = () => {
            const end = Math.min(flat.length, shown + PAGE_LINES);
            const frag = document.createDocumentFragment();
            for (let i = shown; i < end; i++) frag.appendChild(diffRow(flat[i]));
            body.appendChild(frag);
            shown = end;
            if (shown >= flat.length) more.remove(); else more.textContent = `显示更多（剩余 ${fmt.number(flat.length - shown)} 行）`;
        };
        more.addEventListener('click', step);
        step();
        if (shown < flat.length) box.appendChild(more);
        if (d.coarse) box.appendChild(h('div.micro.faint.ws-trunc', '改动范围较大，未做逐行对齐：中间区域按“整块删除 + 整块新增”显示。'));
        return box;
    }

    function entryEl(en) {
        const list = S.hist.get(en.path) || [];
        const idx = Math.min(S.histPick.get(en.path) || 0, Math.max(0, list.length - 1));
        const cur = list[idx];
        const kind = en.deleted ? 'D' : cur ? cur.kind : 'M';
        const open = S.openChanges.has(en.path);
        const dir = dirName(en.path);
        const head = h('button.ws-ch-head', { type: 'button', 'aria-expanded': String(open), dataset: { path: en.path } },
            h('span.ws-chev', { class: open ? 'open' : '', html: Desk.icon('chevron-right') }),
            h('span.ws-ch-time.num', fmt.time(en.mtime)),
            statKind(kind),
            h('span.ws-ch-path', h('span.ws-ch-dir', dir ? dir + '/' : ''), h('span.ws-ch-name', baseName(en.path))),
            cur && (cur.added || cur.removed) ? h('span.ws-ch-stat.num', h('span.plus', `+${cur.added}`), h('span.minus', `−${cur.removed}`)) : h('span.ws-ch-stat.muted', cur && cur.noBase ? '无基线' : '无对比'),
            h('span.ws-ch-size.micro.faint', en.deleted ? '已删除' : fmt.bytes(en.size)));
        const wrap = h('div.ws-ch', { class: open ? 'open' : '', dataset: { path: en.path } }, head);
        if (open) {
            const body = h('div.ws-ch-body');
            if (list.length > 1) {
                body.appendChild(h('div.ws-vers', h('span.micro.faint', '本窗口观察到的变更：'), ...list.map((v, i) => h('button.btn.btn-sm.btn-ghost.ws-ver', {
                    type: 'button', class: i === idx ? 'active' : '', onclick: () => { S.histPick.set(en.path, i); renderChanges(true); },
                }, `${fmt.time(v.ts)} ${v.kind} +${v.added || 0} −${v.removed || 0}`))));
            }
            if (cur && cur.diff) body.appendChild(diffView(cur.diff));
            else if (cur && cur.noBase) {
                body.appendChild(h('div.notice.small', '该文件在本窗口首次扫描时不在基线内，无法得到修改前的内容；以下为当前内容。'));
                body.appendChild(textView(cur.content));
            } else {
                const snap = S.snap.get(en.path);
                body.appendChild(h('div.notice.small', snap
                    ? '本窗口打开期间没有观察到该文件的内容变化，因此没有可对比的版本；以下为当前内容。'
                    : '该文件较大或不是文本，不做内容对比。'));
                if (snap) body.appendChild(textView(snap.content));
            }
            if (!en.deleted) {
                body.appendChild(h('div.ws-ch-actions',
                    h('button.btn.btn-sm', { type: 'button', onclick: () => previewPath(en.path).catch((err) => Desk.ui.toast(err.message || '预览失败', 'error')) }, h('span', { html: Desk.icon('external-link') }), '预览'),
                    h('button.btn.btn-sm.btn-ghost', { type: 'button', onclick: () => { ensureVisiblePath(en.path).then(() => openFile(en.path)); } }, '页面预览'),
                    h('button.btn.btn-sm.btn-ghost', { type: 'button', onclick: () => copyText(en.path) }, '复制路径')));
            }
            wrap.appendChild(body);
        }
        return wrap;
    }

    function renderChanges(force) {
        const sig = S.entries.map((e) => `${e.path}|${e.mtime}|${(S.hist.get(e.path) || []).length}|${e.deleted ? 1 : 0}`).join(';') + '#' + S.scan.error;
        if (!force && sig === S.sig) return;
        S.sig = sig;
        const list = S.el.chList;
        const top = S.el.paneChanges.scrollTop;
        list.replaceChildren();
        if (!S.firstDone && !S.scan.error) { list.appendChild(Desk.ui.loading('正在扫描工作空间…')); return; }
        if (S.scan.error && !S.entries.length) {
            list.appendChild(Desk.ui.errorBox(S.scan.error));
            return;
        }
        if (!S.entries.length) { list.appendChild(Desk.ui.empty({ icon: 'git-diff', title: '工作空间还没有文件', desc: '上传文件，或让 Agent 写入文件后会在这里出现。' })); return; }
        S.entries.forEach((en) => list.appendChild(entryEl(en)));
        S.el.paneChanges.scrollTop = top;
    }

    function onChangesClick(e) {
        const head = e.target.closest('.ws-ch-head');
        if (!head) return;
        const p = head.dataset.path;
        if (S.openChanges.has(p)) S.openChanges.delete(p); else S.openChanges.add(p);
        renderChanges(true);
    }

    // ---------------------------------------------------------------- 路径定位（深链接）
    async function ensureVisiblePath(rel) {
        const parts = rel.split('/').filter(Boolean);
        let node = S.rootNode;
        if (!node.loaded) await loadDir(node);
        for (let i = 0; i < parts.length; i++) {
            const next = node.children.find((c) => c.name === parts[i]);
            if (!next) return null;
            node = next;
            if (i < parts.length - 1) {
                if (!node.isDir) return null;
                if (!node.expanded) node.expanded = true;
                if (!node.loaded) await loadDir(node);
                if (node.error) return null;
            }
        }
        rebuildRows();
        return node;
    }

    function normalizeRel(p) {
        let s = String(p || '').trim().replace(/\\/g, '/');
        if (S.rootAbs) {
            const root = S.rootAbs.replace(/\\/g, '/');
            if (s === root) s = '';
            else if (s.startsWith(root + '/')) s = s.slice(root.length + 1);
        }
        s = s.replace(/^\.\/+/, '').replace(/^\/+/, '').replace(/\/+$/, '');
        return s;
    }

    async function openPath(raw) {
        const rel = normalizeRel(raw);
        if (!rel) return;
        if (rel.split('/').includes('..')) { Desk.ui.toast('路径不能包含 ..', 'warning'); return; }
        const node = await ensureVisiblePath(rel);
        if (!node) { Desk.ui.toast(`工作空间中找不到 ${rel}`, 'warning'); return; }
        select(node.path);
        scrollToPath(node.path);
        if (node.isDir) { if (!node.expanded) await toggleDir(node); } else openFile(node.path);
    }

    // ---------------------------------------------------------------- 上传
    function setStrip(lines, { busy, kind } = {}) {
        const el = S.el.strip;
        if (!lines || !lines.length) { el.hidden = true; el.replaceChildren(); return; }
        el.hidden = false;
        el.className = 'ws-strip notice small' + (kind ? ' ' + kind : '');
        el.replaceChildren(...[
            busy ? h('span.spinner') : null,
            h('div.ws-strip-lines', ...lines.map((t) => h('div', t))),
            busy ? null : h('button.btn.btn-ghost.btn-icon.btn-sm', { type: 'button', 'aria-label': '关闭', onclick: () => setStrip(null), html: Desk.icon('x') }),
        ].filter(Boolean));
    }

    function readDataUrl(blob) {
        return new Promise((resolve, reject) => {
            const fr = new FileReader();
            fr.onload = () => resolve(fr.result);
            fr.onerror = () => reject(fr.error);
            fr.readAsDataURL(blob);
        });
    }

    function uniqueName(name, taken) {
        const i = name.lastIndexOf('.');
        const stem = i > 0 ? name.slice(0, i) : name; const ext = i > 0 ? name.slice(i) : '';
        for (let k = 1; k < 1000; k++) { const c = `${stem} (${k})${ext}`; if (!taken.has(c)) return c; }
        return `${stem}-${Date.now()}${ext}`;
    }

    function askConflict(name, dirLabel, remaining) {
        return new Promise((resolve) => {
            const all = h('input.check', { type: 'checkbox' });
            const body = h('div.field', h('p.muted', `“${name}”在 ${dirLabel} 中已存在。后端写入会直接覆盖同名文件。`),
                remaining > 0 ? h('label.field-row.small', all, `对其余 ${remaining} 个同名文件执行相同操作`) : null);
            let choice = 'skip';
            const m = Desk.ui.modal({
                title: '同名文件', body,
                actions: [
                    { label: '跳过', value: 'skip', onClick: () => { choice = 'skip'; } },
                    { label: '保留两者', value: 'both', onClick: () => { choice = 'both'; } },
                    { label: '覆盖', kind: 'danger', value: 'overwrite', onClick: () => { choice = 'overwrite'; } },
                ],
                onClose: () => resolve({ choice, all: all.checked }),
            });
            return m;
        });
    }

    async function uploadFiles(files, targetDir, { dirSkipped = 0 } = {}) {
        if (S.uploading) { Desk.ui.toast('上一批上传尚未完成', 'warning'); return; }
        const list = Array.from(files || []);
        if (!list.length) { if (dirSkipped) Desk.ui.toast('暂不支持上传文件夹，请选择文件。', 'warning'); return; }
        S.uploading = true;
        const dirNode = S.nodes.get(targetDir) || S.rootNode;
        const dirLabel = dirNode.path ? dirNode.path + '/' : '工作空间根目录';
        const results = [];
        let policy = null;
        try {
            let siblings;
            try { siblings = new Set((await listDirRaw(dirNode.path)).map((e) => e.name)); } catch (err) { siblings = new Set(); }
            for (let i = 0; i < list.length; i++) {
                const f = list[i];
                setStrip([`正在上传 ${i + 1}/${list.length} · ${f.name}`], { busy: true });
                try {
                    const buf = new Uint8Array(await f.arrayBuffer());
                    let text = null;
                    if (buf.indexOf(0) < 0) {
                        try { text = new TextDecoder('utf-8', { fatal: true, ignoreBOM: true }).decode(buf); } catch (_) { text = null; }
                    }
                    const ext = extOf(f.name);
                    if (text !== null && JSON.stringify({ path: join(dirNode.path, f.name), content: text }).length <= TEXT_PUT_LIMIT) {
                        let name = f.name;
                        if (siblings.has(name)) {
                            let c = policy;
                            if (!c) {
                                const remainingSame = list.slice(i + 1).filter((x) => siblings.has(x.name)).length;
                                const ans = await askConflict(name, dirLabel, remainingSame);
                                c = ans.choice; if (ans.all) policy = c;
                            }
                            if (c === 'skip') { results.push({ name: f.name, ok: false, skipped: true, msg: '已跳过（同名）' }); continue; }
                            if (c === 'both') name = uniqueName(name, siblings);
                        }
                        await Desk.api.put(workspaceApi('/api/workspace/content'), { path: join(dirNode.path, name), content: text });
                        siblings.add(name);
                        results.push({ name: f.name, ok: true, msg: name === f.name ? `已上传到 ${dirLabel}` : `已上传到 ${dirLabel}，重命名为 ${name}` });
                        continue;
                    }
                    // 二进制或超过文本写入上限：后端只提供附件上传接口（落到 uploads/，文件名由后端重新生成）
                    if (!ATTACH_MIME[ext]) {
                        results.push({ name: f.name, ok: false, msg: text !== null ? '文本超过 900 KB，后端写入接口放不下，且该类型不能作为附件上传' : '不支持的类型：二进制文件只能上传图片、PDF 与 Office 文档（作为附件存入 uploads/）' });
                        continue;
                    }
                    if (buf.length > ATTACH_MAX) { results.push({ name: f.name, ok: false, msg: '超过 10 MB 的附件大小上限' }); continue; }
                    const dataUrl = await readDataUrl(new Blob([buf], { type: ATTACH_MIME[ext] }));
                    const resp = await Desk.api.post('/api/upload', { images: [{ data: dataUrl, name: f.name, type: ATTACH_MIME[ext] }] });
                    if (!resp || !resp.files || !resp.files.length) { results.push({ name: f.name, ok: false, msg: '后端拒绝了该文件（类型不被允许或超过大小上限）' }); continue; }
                    results.push({ name: f.name, ok: true, attach: resp.files[0], msg: `已作为附件存入 ${resp.files[0]}（后端不支持把二进制文件写入其他目录）` });
                } catch (err) {
                    results.push({ name: f.name, ok: false, msg: explain(err, { fallback: '上传失败' }) });
                }
            }
        } finally {
            S.uploading = false;
        }
        const okN = results.filter((r) => r.ok).length;
        const bad = results.filter((r) => !r.ok);
        const lines = [`上传完成：成功 ${okN} 个${bad.length ? `，未成功 ${bad.length} 个` : ''}`];
        results.slice(0, 6).forEach((r) => lines.push(`${r.ok ? '✓' : '✕'} ${r.name} — ${r.msg}`));
        if (results.length > 6) lines.push(`… 另有 ${results.length - 6} 项`);
        if (dirSkipped) lines.push(`已忽略 ${dirSkipped} 个文件夹（暂不支持上传文件夹）`);
        setStrip(lines, { kind: bad.length && !okN ? 'warning' : '' });
        if (okN) Desk.ui.toast(`已上传 ${okN} 个文件`, 'success', 2200);
        else if (bad.length) Desk.ui.toast(bad[0].skipped ? '已跳过' : '上传未成功：' + bad[0].msg, bad[0].skipped ? 'info' : 'error', 4500);
        invalidateIndex();
        dirNode.expanded = true;
        await loadDir(dirNode);
        const upl = S.nodes.get('uploads');
        if (upl && upl.loaded && results.some((r) => r.attach)) loadDir(upl);
        else if (!upl && results.some((r) => r.attach)) loadDir(S.rootNode);
        scanChanges();
        return results;
    }

    async function pickAndUpload(dir) {
        const target = dir === undefined ? currentDir() : dir;
        if (window.glaDOS && window.glaDOS.pickFiles) {
            const r = await window.glaDOS.pickFiles({ multiple: true });
            if (!r || r.ok === false || !r.files) { if (r && r.error) Desk.ui.toast(r.error, 'error'); return; }
            const bad = r.files.filter((f) => f.error);
            const good = r.files.filter((f) => !f.error).map((f) => Desk.ui.fileFromPicked(f));
            if (bad.length) Desk.ui.toast(`${bad.length} 个文件无法读取：${bad[0].error}`, 'warning', 4000);
            if (good.length) await uploadFiles(good, target);
        } else {
            const input = h('input', { type: 'file', multiple: true, style: { display: 'none' } });
            input.addEventListener('change', () => { uploadFiles(input.files, target); input.remove(); });
            document.body.appendChild(input);
            input.click();
        }
    }

    function bindDrop(root) {
        let depth = 0;
        const hasFiles = (e) => e.dataTransfer && Array.from(e.dataTransfer.types || []).includes('Files');
        root.addEventListener('dragenter', (e) => {
            if (!hasFiles(e)) return;
            e.preventDefault(); depth++;
            S.el.dropText.textContent = `松开以上传到 ${currentDir() || '工作空间根目录'}${currentDir() ? '/' : ''}`;
            S.el.drop.hidden = false;
        });
        root.addEventListener('dragover', (e) => { if (hasFiles(e)) { e.preventDefault(); e.dataTransfer.dropEffect = 'copy'; } });
        root.addEventListener('dragleave', (e) => { if (!hasFiles(e)) return; depth = Math.max(0, depth - 1); if (!depth) S.el.drop.hidden = true; });
        root.addEventListener('drop', (e) => {
            if (!hasFiles(e)) return;
            e.preventDefault(); e.stopPropagation(); depth = 0; S.el.drop.hidden = true;
            const files = []; let dirs = 0;
            const items = Array.from(e.dataTransfer.items || []);
            if (items.length) {
                items.forEach((it) => {
                    if (it.kind !== 'file') return;
                    const ent = it.webkitGetAsEntry && it.webkitGetAsEntry();
                    if (ent && ent.isDirectory) { dirs++; return; }
                    const f = it.getAsFile();
                    if (f) files.push(f);
                });
            } else Array.from(e.dataTransfer.files || []).forEach((f) => files.push(f));
            uploadFiles(files, currentDir(), { dirSkipped: dirs });
        });
    }

    // ---------------------------------------------------------------- 刷新与生命周期
    async function refreshAll() {
        const expanded = [];
        (function walk(n) { if (n.isDir && n.expanded && n.loaded) { expanded.push(n); n.children.forEach(walk); } })(S.rootNode);
        await pool(expanded, 4, (n) => loadDir(n));
        const pvPath = S.pv && S.pv.path;
        const tasks = [scanChanges({ force: true }), loadWorkspaceSummary(), loadWorkspaces(true)];
        if (pvPath && S.tab === 'preview' && S.nodes.has(pvPath)) tasks.push(openFile(pvPath));
        await Promise.all(tasks);
    }

    async function init() {
        if (!S.selectedWorkspace) return;
        S.inited = true;
        S.rootNode = { path: '', name: '', isDir: true, depth: 0, parent: null, expanded: true, loaded: false, loading: false, error: '', children: [], count: null, size: 0, mtime: 0 };
        S.nodes.set('', S.rootNode);
        S.selected = '';
        await loadDir(S.rootNode);
        scanChanges();
        loadWorkspaceSummary();
    }

    function startPolling() {
        stopPolling();
        S.timer = setInterval(() => { if (S.visible && !document.hidden && !S.uploading) scanChanges(); }, POLL_MS);
    }
    function stopPolling() { if (S.timer) { clearInterval(S.timer); S.timer = null; } }

    function mount(root) {
        const E = S.el;
        E.rootPath = h('span.ws-root-path.small.muted.ellipsis', '');
        E.uploadBtn = h('button.btn', { type: 'button', id: 'wsUpload', onclick: () => pickAndUpload() }, h('span', { html: Desk.icon('upload') }), '上传');
        E.refreshBtn = h('button.btn', { type: 'button', id: 'wsRefresh', onclick: (e) => Desk.ui.busy(e.currentTarget, refreshAll) }, h('span', { html: Desk.icon('refresh') }), '刷新');
        E.strip = h('div.ws-strip.notice.small', { hidden: true, role: 'status' });
        E.workspaceList = h('div.ws-workspace-list', { role: 'list', 'aria-label': '对话工作空间列表' });
        E.workspaceSummary = h('div.ws-summary');
        E.workspaceRefresh = h('button.btn.btn-ghost.btn-icon.btn-sm', {
            type: 'button', title: '刷新对话工作空间', 'aria-label': '刷新对话工作空间', html: Desk.icon('refresh'),
            onclick: (e) => Desk.ui.busy(e.currentTarget, () => loadWorkspaces(true)),
        });

        E.scroll = h('div.ws-tree-scroll', { tabindex: '0', role: 'tree', 'aria-label': '工作空间文件树' });
        E.spacer = h('div.ws-spacer');
        E.win = h('div.ws-win');
        E.spacer.appendChild(E.win);
        E.scroll.appendChild(E.spacer);
        let raf = 0;
        E.scroll.addEventListener('scroll', () => { if (!raf) raf = requestAnimationFrame(() => { raf = 0; renderRows(); }); });
        E.scroll.addEventListener('click', onTreeClick);
        E.scroll.addEventListener('contextmenu', onTreeContext);
        E.scroll.addEventListener('keydown', onTreeKey);
        if (window.ResizeObserver) new ResizeObserver(() => renderRows()).observe(E.scroll);

        const treeHead = h('div.ws-pane-head', h('span.small.muted', '文件'), h('div.spacer'),
            h('button.btn.btn-ghost.btn-icon.btn-sm', { type: 'button', id: 'wsNewFolder', title: '新建文件夹', 'aria-label': '新建文件夹', html: Desk.icon('plus'),
                onclick: () => { const n = S.nodes.get(currentDir()) || S.rootNode; newFolder(n); } }));
        const treeCard = h('div.card.flat.ws-card.ws-tree-card', treeHead, E.scroll);

        E.tabChanges = h('button.tab.active', { type: 'button', role: 'tab', id: 'wsTabChanges', 'aria-selected': 'true', onclick: () => switchTab('changes') }, '最近变更');
        E.tabPreview = h('button.tab', { type: 'button', role: 'tab', id: 'wsTabPreview', 'aria-selected': 'false', onclick: () => switchTab('preview') }, '预览');
        E.scanStatus = h('span.micro.faint.ws-scan-status', { role: 'status' });
        const rightHead = h('div.ws-pane-head', h('div.tabs', { role: 'tablist' }, E.tabChanges, E.tabPreview), h('div.spacer'), E.scanStatus);

        E.chList = h('div.ws-ch-list');
        E.paneChanges = h('div.ws-pane-body.ws-changes', { id: 'wsChanges' },
            h('div.ws-honest.micro.faint', h('span', { html: Desk.icon('info') }),
                h('span', '按修改时间排序。diff 由本窗口对相邻两次内容快照比对得出，只反映窗口打开期间观察到的改动，不是 Agent 工具调用的审计记录。')),
            E.chList);
        E.chList.addEventListener('click', onChangesClick);
        E.pvHead = h('div.ws-pv-head');
        E.pvBody = h('div.ws-pv-body');
        E.panePreview = h('div.ws-pane-body.ws-preview', { id: 'wsPreview', hidden: true }, E.pvHead, E.pvBody);
        const rightCard = h('div.card.flat.ws-card.ws-right-card', rightHead, E.paneChanges, E.panePreview);

        E.dropText = h('div.ws-drop-text', '松开以上传');
        E.drop = h('div.ws-drop', { hidden: true }, h('span', { html: Desk.icon('upload') }), E.dropText);

        const workspaceIndex = h('aside.card.flat.ws-card.ws-workspace-index',
            h('div.ws-pane-head', h('div', h('strong', '对话工作空间'), h('span.small.muted', '按会话归档')), h('div.spacer'), E.workspaceRefresh),
            E.workspaceList);
        const details = h('div.ws-details', E.workspaceSummary, h('div.ws-body', treeCard, rightCard));
        const page = h('div.page.ws-page',
            h('div.page-header', h('h1', '工作空间'), E.rootPath, h('div.toolbar', E.uploadBtn, E.refreshBtn)),
            E.strip,
            h('div.ws-shell', workspaceIndex, details),
            E.drop);
        root.replaceChildren(page);
        bindDrop(root);
        renderWorkspaceList();
        renderWorkspaceSummary(null);
        renderPreviewEmpty();
        Desk.bus.on('focus', (f) => {
            if (f && S.visible && Date.now() - S.focusRefreshAt > 3000) { S.focusRefreshAt = Date.now(); scanChanges(); }
        });
        // 索引事件：后台建索引完成（built）/ 文件变更后增量刷新完成（changed）→ 刷新摘要与文件树。
        if (window.glaDOS && window.glaDOS.onWorkspaceIndex) {
            window.glaDOS.onWorkspaceIndex((payload) => {
                const norm = (p) => String(p || '').replace(/\\/g, '/').replace(/\/+$/, '');
                const root = indexRoot();
                if (!root || !payload || norm(payload.root) !== norm(root)) return;
                loadIndexStatus();
                if (S.visible && S.rootNode) {
                    S.rootNode.loaded = false;
                    S.rootNode.children = [];
                    S.rootNode.count = null;
                    loadDir(S.rootNode);
                }
            });
        }
    }

    Desk.registerPage('workspace', {
        mount,
        async onShow(params) {
            S.visible = true;
            startPolling();
            Desk.kb.warm();
            const previousWorkspaceKey = S.selectedWorkspace && S.selectedWorkspace.key;
            await loadWorkspaces();
            if (previousWorkspaceKey && S.selectedWorkspace && previousWorkspaceKey !== S.selectedWorkspace.key) {
                resetWorkspaceState();
                startPolling();
            }
            if (!S.inited) await init(); else { scanChanges(); loadWorkspaceSummary(); }
            renderRows();
            if (params && params.path) openPath(params.path);
        },
        onHide() { S.visible = false; stopPolling(); },
        onDeepLink(link) {
            if (link && (link.kind === 'file' || link.kind === 'path') && link.param) openPath(link.param);
        },
    });

    // 供测试与其他页面使用
    Desk.workspace = { lineDiff, openPath, previewPath, readText, refresh: refreshAll, scan: scanChanges, uploadFiles: (files, dir) => uploadFiles(files, dir === undefined ? currentDir() : dir), _state: S };
})();
