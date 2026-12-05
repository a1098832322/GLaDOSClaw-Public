// 应用内目录选择器（需求 §4.2）：只列一层、异步加载、可新建文件夹。
//
// 为什么需要它：Windows 的系统文件夹对话框会在 UI 线程同步枚举整棵目录树，OneDrive、
// 网络盘、几十万文件的巨型目录下能卡住数分钟。这里的每一层列表都是一次独立的
// /api/fs/list 请求，先返回先渲染，目录再大也不会拖住界面。
//
// 用法：
//   const path = await Desk.DirPicker.open({ initialPath, title });  // 取消返回 null
//   await Desk.DirPicker.validatePath(path);                         // 手动输入校验，失败抛 ApiError
(function () {
    const Desk = window.Desk;
    const { h } = Desk.ui;

    let active = null; // 同一时刻只允许一个选择器实例（需求 §8.3）

    const isWinPath = (p) => /^[A-Za-z]:/.test(p || '');
    const sepOf = (p) => (isWinPath(p) ? '\\' : '/');

    /** 拼接子目录；Windows 盘根已带反斜杠时不再重复。 */
    function joinPath(dir, name) {
        if (!dir) return name;
        const sep = sepOf(dir);
        return /[\\/]$/.test(dir) ? dir + name : dir + sep + name;
    }

    /** 上一级；根目录返回自身（选择器里据此隐藏".."）。 */
    function parentOf(p) {
        if (!p) return '';
        const trimmed = p.replace(/[\\/]+$/, '');
        if (!trimmed) return p;
        const idx = Math.max(trimmed.lastIndexOf('/'), trimmed.lastIndexOf('\\'));
        if (idx < 0) return p;
        if (idx === 0) return p.slice(0, 1);
        const parent = trimmed.slice(0, idx);
        return /^[A-Za-z]:$/.test(parent) ? parent + '\\' : parent;
    }

    /** 面包屑：每一段都可点击回到该层。 */
    function crumbsOf(p) {
        if (!p) return [];
        const parts = p.split(/[\\/]+/).filter(Boolean);
        const out = [];
        if (isWinPath(p)) {
            const drive = parts[0] + '\\';
            out.push({ label: parts[0], path: drive });
            let acc = drive;
            for (let i = 1; i < parts.length; i += 1) {
                acc = acc.endsWith('\\') ? acc + parts[i] : acc + '\\' + parts[i];
                out.push({ label: parts[i], path: acc });
            }
            return out;
        }
        let acc = '';
        for (const part of parts) {
            acc += '/' + part;
            out.push({ label: part, path: acc });
        }
        if (!out.length) out.push({ label: '/', path: '/' });
        return out;
    }

    function errorText(err) {
        const code = err && err.data && err.data.code;
        if (code === 'PATH_NOT_ACCESSIBLE') return '目录不存在或无权访问';
        if (code === 'PATH_NOT_DIRECTORY') return '该路径不是目录';
        if (code === 'PATH_OUT_OF_SCOPE') return '路径超出可浏览范围';
        return (err && err.message) || '目录加载失败';
    }

    /** 手动输入 / 设置页校验：必须存在、是目录、在可浏览范围内。 */
    async function validatePath(path) {
        const clean = String(path || '').trim();
        if (!clean) throw new Desk.api.ApiError('请输入目录路径', { status: 400 });
        return Desk.api.get('/api/fs/stat?path=' + encodeURIComponent(clean));
    }

    /**
     * 打开选择器。initialPath 不合法时回落到「主目录」而不是直接失败——
     * 用户点「浏览」的诉求是"换个目录"，不该被一个过期路径挡住。
     */
    function open({ initialPath = '', title = '选择文件夹' } = {}) {
        if (active) {
            active.focus();
            return Promise.resolve(null);
        }
        return new Promise((resolve) => {
            const S = { path: '', entries: null, cache: new Map(), loading: true, error: '', errorPath: '', truncated: false, scanned: 0, roots: [] };
            let picked = null;
            let disposed = false;

            const crumbs = h('nav.dp-crumbs', { 'aria-label': '当前路径' });
            const input = h('input.input.dp-input', {
                type: 'text', spellcheck: 'false', 'aria-label': '目录路径',
                placeholder: '粘贴完整路径后回车',
            });
            const list = h('div.dp-list', { role: 'listbox', 'aria-label': '文件夹列表', tabindex: '-1' });
            const status = h('div.dp-status.muted.small');
            const error = h('div.dp-error', { role: 'alert', hidden: true });
            const goBtn = h('button.btn.btn-ghost', { type: 'button', title: '打开输入的路径' }, '前往');
            const newBtn = h('button.btn.btn-ghost', { type: 'button', title: '在当前目录下新建文件夹' },
                h('span', { html: Desk.icon('plus') }), h('span', '新建文件夹'));
            const refreshBtn = h('button.btn.btn-ghost.btn-icon', { type: 'button', title: '刷新', 'aria-label': '刷新' },
                h('span', { html: Desk.icon('refresh') }));

            const body = h('div.dp',
                h('div.dp-bar', input, goBtn),
                crumbs,
                h('div.dp-tools', status, h('div.dp-tools-actions', refreshBtn, newBtn)),
                error,
                list);

            const m = Desk.ui.modal({
                title,
                wide: true,
                body,
                actions: [
                    { label: '取消', value: null },
                    { label: '选择此目录', kind: 'primary', onClick: () => { picked = S.path; } },
                ],
                onClose: () => { disposed = true; active = null; resolve(picked); },
            });
            const pickBtn = m.el.querySelector('.modal-foot .btn-primary');

            // ---- 渲染 ----
            function renderCrumbs() {
                crumbs.replaceChildren(...crumbsOf(S.path).map((c) => h('button.dp-crumb', {
                    type: 'button', title: c.path, onclick: () => load(c.path),
                }, c.label)));
            }

            function renderStatus() {
                if (S.loading) { status.textContent = '正在读取…'; return; }
                const count = S.entries ? S.entries.length : 0;
                const parts = [`${count} 个文件夹`];
                if (S.truncated) parts.push(`条目过多，仅显示前 ${count} 个（扫描 ${S.scanned} 项），可直接输入路径`);
                status.textContent = parts.join(' · ');
            }

            function renderError() {
                error.hidden = !S.error;
                error.replaceChildren();
                if (!S.error) return;
                error.append(h('span', S.error), h('button.btn.btn-ghost.dp-retry', {
                    type: 'button', onclick: () => load(S.errorPath || S.path, { refresh: true }),
                }, '重试'));
            }

            function renderList() {
                const rows = [];
                const parent = parentOf(S.path);
                if (parent && parent !== S.path) {
                    rows.push(h('button.dp-row', {
                        type: 'button', role: 'option', dataset: { path: parent, kind: 'up' },
                        onclick: () => load(parent),
                    }, h('span.dp-icon', { html: Desk.icon('chevron-up') }), h('span.dp-name', '上一级')));
                }
                for (const entry of S.entries || []) {
                    rows.push(h('button.dp-row', {
                        type: 'button', role: 'option', dataset: { path: joinPath(S.path, entry.name), kind: 'dir' },
                        onclick: () => load(joinPath(S.path, entry.name)),
                    }, h('span.dp-icon', { html: Desk.icon('folder') }), h('span.dp-name', entry.name)));
                }
                if (!rows.length) {
                    rows.push(h('div.dp-empty.muted.small', S.loading ? '正在读取…' : '该目录下没有子文件夹'));
                }
                list.replaceChildren(...rows);
            }

            function render() {
                if (document.activeElement !== input) input.value = S.path;
                renderCrumbs();
                renderStatus();
                renderError();
                renderList();
                if (pickBtn) pickBtn.disabled = S.loading || !S.path || !!S.error;
            }

            // ---- 数据 ----
            async function load(path, { refresh = false } = {}) {
                const target = String(path || '').trim();
                if (!target) return;
                if (!refresh && S.cache.has(target)) {
                    apply(S.cache.get(target));
                    return;
                }
                S.loading = true;
                S.error = '';
                render();
                try {
                    const data = await Desk.api.get('/api/fs/list?path=' + encodeURIComponent(target));
                    if (disposed) return;
                    S.cache.set(target, data);
                    if (data.path && data.path !== target) S.cache.set(data.path, data);
                    apply(data);
                } catch (err) {
                    if (disposed) return;
                    S.loading = false;
                    // 记住失败的路径：重试要重试这一层，而不是停在上一层反复刷新。
                    S.errorPath = target;
                    S.error = errorText(err);
                    render();
                }
            }

            function apply(data) {
                S.loading = false;
                S.error = '';
                S.errorPath = '';
                S.path = data.path || '';
                S.entries = data.entries || [];
                S.truncated = !!data.truncated;
                S.scanned = data.scanned || 0;
                S.roots = data.roots || [];
                renderRoots();
                render();
            }

            // 快捷入口：主目录 / 工作空间 / 盘符。只在首屏渲染一次，避免每层都重绘。
            function renderRoots() {
                let bar = body.querySelector('.dp-roots');
                if (!S.roots.length) {
                    if (bar) bar.remove();
                    return;
                }
                if (!bar) {
                    bar = h('div.dp-roots', { 'aria-label': '快速位置' });
                    body.insertBefore(bar, crumbs.nextSibling);
                }
                bar.replaceChildren(...S.roots.map((root) => h('button.dp-chip', {
                    type: 'button', title: root.path, dataset: { path: root.path },
                    onclick: () => load(root.path),
                }, root.name)));
            }

            // ---- 交互 ----
            async function createFolder() {
                if (!S.path) return;
                const name = await Desk.ui.prompt({ title: '新建文件夹', label: '文件夹名称', placeholder: '例如 my-project', confirmLabel: '创建' });
                if (!name) return;
                try {
                    const created = await Desk.api.post('/api/fs/mkdir', { path: S.path, name });
                    S.cache.delete(S.path); // 父目录缓存已过期
                    Desk.ui.toast('已创建文件夹', 'success', 1800);
                    // 直接进入新目录：用户建完通常就想选它。
                    if (created && created.created) await load(created.created, { refresh: true });
                } catch (err) {
                    Desk.ui.toast(errorText(err), 'error', 4000);
                }
            }

            goBtn.addEventListener('click', () => load(input.value));
            refreshBtn.addEventListener('click', () => load(S.path, { refresh: true }));
            newBtn.addEventListener('click', createFolder);
            input.addEventListener('keydown', (e) => {
                if (e.key === 'Enter') { e.preventDefault(); load(input.value); }
            });

            active = { focus: () => input.focus() };

            // 首屏：优先用传入路径，失败则回落到主目录。
            (async () => {
                const start = String(initialPath || '').trim();
                if (start) {
                    try {
                        const data = await Desk.api.get('/api/fs/list?path=' + encodeURIComponent(start));
                        if (disposed) return;
                        S.cache.set(start, data);
                        if (data.path) S.cache.set(data.path, data);
                        apply(data);
                        return;
                    } catch (_) { /* 过期路径：继续回落到主目录 */ }
                }
                try {
                    const home = await Desk.api.get('/api/fs/list?path=' + encodeURIComponent('~'));
                    if (disposed) return;
                    apply(home);
                } catch (err) {
                    if (disposed) return;
                    S.loading = false;
                    S.error = errorText(err);
                    render();
                }
            })();

            render();
        });
    }

    Desk.DirPicker = { open, validatePath, joinPath, parentOf, crumbsOf };
})();
