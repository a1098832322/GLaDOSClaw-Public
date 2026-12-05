// chat-mention.js — 对话输入框 @ 文件提及：按名字模糊匹配，弹出当前工作空间及子目录的备选文件。
//
// 数据来自主进程后台 worker 线程维护的索引（window.glaDOS.workspaceSearch / workspaceListDir），
// 渲染进程只做：触发检测 → 防抖查询 → 渲染下拉 → 键盘/鼠标选择 → 目录展开浏览 → 替换成「@相对路径」。
// 因此无论工作空间多大，遍历与匹配都不在 UI 线程进行。
//
// 交互约定：
//   - 在行首或空白后输入 @ 触发；@ 后跟的字符作为模糊查询（不含空白），递归匹配全部子目录。
//   - ↑/↓ 移动选中，Enter/Tab 确认，Esc 关闭；鼠标悬停/点击亦可。
//   - 选中「目录」时进入该目录浏览其子项（←/Backspace 返回上级），选中「文件」时写入「@相对路径」。
//   - 写入文件引用后补一个空格，便于继续输入下一个 @ 引用（多文件引用）。
(function () {
    const Desk = window.Desk;
    const { h } = Desk.ui;

    const DEBOUNCE_MS = 120;
    const MAX_ITEMS = 60;
    const PENDING_RETRY_MS = 220;
    const PENDING_MAX = 20; // 约 4.4s：覆盖大项目首次建索引
    const DEFAULT_ROOT_TTL_MS = 60000;

    function attach(opts) {
        const textarea = opts && opts.textarea;
        const getWorkspace = (opts && opts.getWorkspace) || (() => '');
        if (!textarea || !window.glaDOS || !window.glaDOS.workspaceSearch) {
            return { destroy() {}, refresh() {} };
        }

        let pop = null;          // 下拉容器
        let listEl = null;
        let items = [];
        let sel = -1;
        let seq = 0;             // 查询序号，用于丢弃过期结果
        let tokenStart = -1;     // 当前 @ 在 textarea.value 中的绝对下标
        let inputTimer = null;
        let composing = false;
        let defaultRootPromise = null;
        let defaultRootCache = '';
        let defaultRootAt = 0;
        let destroyed = false;
        let unsubFocus = null;
        let suppressInput = false; // 确认选中后补发的 input 事件要跳过，避免立刻再次触发
        let mode = 'search';      // 'search' 全工作空间模糊搜索 | 'browse' 浏览某目录子项
        let browseDir = '';       // browse 模式下当前目录的相对路径（'' 表示工作空间根）
        let browseCache = [];     // browse 模式下当前目录的子项缓存（来自 listDir）

        async function resolveDefaultRoot() {
            const now = Date.now();
            if (defaultRootCache && now - defaultRootAt < DEFAULT_ROOT_TTL_MS) return defaultRootCache;
            if (defaultRootPromise) return defaultRootPromise;
            defaultRootPromise = (async () => {
                try {
                    const cfg = await Desk.api.get('/api/config/agent');
                    const v = String((cfg && (cfg.workspace || cfg.workspacePath)) || '').trim();
                    defaultRootCache = v; defaultRootAt = Date.now();
                    return v;
                } catch (_) {
                    defaultRootCache = ''; defaultRootAt = now;
                    return '';
                }
            })().finally(() => { defaultRootPromise = null; });
            return defaultRootPromise;
        }

        async function currentRoot() {
            let r = String(getWorkspace() || '').trim();
            if (!r) r = await resolveDefaultRoot();
            return r.replace(/[\\/]+$/, '');
        }

        function close() {
            if (pop) { pop.remove(); pop = null; }
            listEl = null; items = []; sel = -1;
            mode = 'search'; browseDir = ''; browseCache = [];
            seq++;
            clearTimeout(inputTimer);
        }

        function detectToken() {
            const value = textarea.value;
            const caret = textarea.selectionStart == null ? value.length : textarea.selectionStart;
            const lineStart = value.lastIndexOf('\n', caret - 1) + 1;
            const segment = value.slice(lineStart, caret);
            const at = segment.lastIndexOf('@');
            if (at < 0) return null;
            // @ 必须是行首或紧跟空白，避免误触发 email / @用户
            if (at > 0 && !/\s/.test(segment[at - 1])) return null;
            const query = segment.slice(at + 1);
            if (/\s/.test(query)) return null;
            return { start: lineStart + at, query };
        }

        function currentQuery() {
            const t = detectToken();
            return t ? t.query : '';
        }

        function showBox() {
            if (pop) return pop;
            pop = h('div.chat-mention', { role: 'listbox', 'aria-label': '工作空间文件提及' });
            const head = h('div.chat-mention-head');
            listEl = h('div.chat-mention-list');
            pop.append(head, listEl);
            document.body.appendChild(pop);
            renderHead();
            return pop;
        }

        function renderHead() {
            if (!pop) return;
            const head = pop.querySelector('.chat-mention-head');
            if (!head) return;
            if (mode === 'browse') {
                const back = h('button.chat-mention-back', { type: 'button', title: '返回上级 (←)', 'aria-label': '返回上级' },
                    h('span.chat-mention-back-arrow', '\u2190'));
                back.addEventListener('mousedown', (e) => e.preventDefault());
                back.addEventListener('click', () => { goUp(); textarea.focus(); });
                const crumb = h('span.chat-mention-crumb',
                    h('span', { html: Desk.icon('folder') }),
                    h('span.chat-mention-crumb-path.ellipsis', browseDir ? browseDir : '工作空间根'));
                const children = [back, crumb];
                if (browseDir) {
                    const ref = h('button.chat-mention-ref', { type: 'button', title: '引用整个目录', 'aria-label': '引用整个目录' }, '引用此目录');
                    ref.addEventListener('mousedown', (e) => e.preventDefault());
                    ref.addEventListener('click', () => { refDir(); textarea.focus(); });
                    children.push(ref);
                }
                head.replaceChildren(...children);
            } else {
                head.replaceChildren(
                    h('span', { html: Desk.icon('search') }),
                    h('span.chat-mention-title', '工作空间文件'),
                    h('span.chat-mention-hint.faint.micro', '\u2191\u2193 选择 \u00b7 Enter 进入/确认 \u00b7 Esc 关闭'));
                // @ 文件提及是 beta.10 之后新增的入口，浮层标题上打 BETA 标记。
                Desk.ui.markBeta(head.querySelector('.chat-mention-title'), { title: '「@ 文件提及」为测试版功能' });
            }
        }

        function position() {
            if (!pop) return;
            const r = textarea.getBoundingClientRect();
            const popH = pop.offsetHeight || 0;
            let top = r.top - popH - 6;
            if (top < 8) top = r.bottom + 6;
            let left = r.left;
            left = Math.max(8, Math.min(left, window.innerWidth - pop.offsetWidth - 8));
            pop.style.left = left + 'px';
            pop.style.top = top + 'px';
        }

        function setList(entries, extra) {
            items = entries || [];
            sel = items.length ? 0 : -1;
            renderList(extra);
        }

        function renderList(extra) {
            showBox();
            if (!items.length) {
                listEl.replaceChildren(h('div.chat-mention-empty',
                    extra && extra.empty === 'loading' ? h('span.spinner') : h('span', { html: Desk.icon('file') }),
                    h('span', extra && extra.message ? extra.message : '没有匹配文件')));
                position();
                return;
            }
            listEl.replaceChildren(...items.map((it, i) => {
                const isDir = !!it.dir;
                const btn = h('button.chat-mention-item', { type: 'button', role: 'option', 'aria-selected': i === sel ? 'true' : 'false', class: i === sel ? 'is-active' : '' },
                    h('span.chat-mention-ico', { html: Desk.icon(isDir ? 'folder' : 'file') }),
                    h('span.chat-mention-name.ellipsis', it.base),
                    isDir ? h('span.chat-mention-dir.faint.micro', '/') : null,
                    h('span.chat-mention-path.ellipsis.faint', it.rel),
                    isDir ? h('span.chat-mention-enter', { html: Desk.icon('chevron-right') }) : null);
                btn.addEventListener('mousemove', () => { if (sel !== i) { sel = i; paintActive(); } });
                btn.addEventListener('mousedown', (e) => e.preventDefault());
                btn.addEventListener('click', () => { if (isDir) enterDir(it); else acceptFile(it); });
                return btn;
            }));
            paintActive();
            position();
        }

        function paintActive() {
            if (!listEl) return;
            const nodes = listEl.querySelectorAll('.chat-mention-item');
            nodes.forEach((n, i) => n.classList.toggle('is-active', i === sel));
            if (sel >= 0 && nodes[sel] && nodes[sel].scrollIntoView) nodes[sel].scrollIntoView({ block: 'nearest' });
        }

        function move(delta) {
            if (!items.length) return;
            sel = (sel + delta + items.length) % items.length;
            paintActive();
        }

        // ---------- 选中与写入 ----------
        function insertToken(insertText) {
            const value = textarea.value;
            const caret = textarea.selectionStart == null ? value.length : textarea.selectionStart;
            const before = value.slice(0, tokenStart);
            const after = value.slice(caret);
            textarea.value = before + insertText + after;
            const pos = tokenStart + insertText.length;
            close();
            textarea.focus();
            textarea.setSelectionRange(pos, pos);
            // 手动赋值不触发原生 input，这里补发一个，让 composer 重新测量高度并启用发送。
            suppressInput = true;
            textarea.dispatchEvent(new InputEvent('input', { bubbles: true, inputType: 'insertText', data: insertText }));
        }

        // 选中文件：写入「@相对路径 」（末尾补空格，便于继续引用下一个文件）。
        function acceptFile(item) {
            if (!item || !pop) return;
            insertToken('@' + item.rel + ' ');
        }

        // 引用整个目录（browse 模式标题栏「引用此目录」）。
        function refDir() {
            if (!pop || !browseDir) return;
            insertToken('@' + browseDir + '/ ');
        }

        // 进入目录浏览其子项。
        function enterDir(item) {
            if (!item || !item.dir || !pop) return;
            loadBrowse(item.rel, '');
        }

        // 返回上级目录；已在工作空间根时回到全工作空间搜索。
        function goUp() {
            if (!pop || mode !== 'browse') return;
            if (!browseDir) {
                mode = 'search';
                renderHead();
                const t = detectToken();
                if (t) query(t.query);
                else setList([], { empty: 'loading', message: '正在搜索…' });
                return;
            }
            const idx = browseDir.lastIndexOf('/');
            const parent = idx < 0 ? '' : browseDir.slice(0, idx);
            loadBrowse(parent, '');
        }

        // ---------- 查询：search 模式（递归模糊搜索） ----------
        async function query(q) {
            const my = ++seq;
            const root = await currentRoot();
            if (my !== seq || destroyed) return;
            if (!root) {
                setList([], { empty: 'empty', message: '尚未设置工作空间目录' });
                return;
            }
            setList([], { empty: 'loading', message: '正在搜索…' });
            let pending = 0;
            const run = async () => {
                if (my !== seq || destroyed) return;
                let res;
                try {
                    res = await window.glaDOS.workspaceSearch(root, q, MAX_ITEMS);
                } catch (_) {
                    if (my === seq && !destroyed) setList([], { empty: 'empty', message: '搜索失败，请重试' });
                    return;
                }
                if (my !== seq || destroyed) return;
                if (res && res.pending) {
                    pending++;
                    if (pending <= PENDING_MAX) { setTimeout(run, PENDING_RETRY_MS); return; }
                    setList([], { empty: 'loading', message: '索引建立中，请稍候…' });
                    return;
                }
                const found = (res && res.items) || [];
                if (!found.length && q) {
                    setList([], { empty: 'empty', message: '没有匹配「' + q + '」的文件' });
                } else {
                    setList(found, (res && res.truncated) ? { message: '结果过多，已截断' } : {});
                }
            };
            run();
        }

        // ---------- 查询：browse 模式（列目录 + 客户端过滤） ----------
        function currentBrowseFilter(q) {
            let f = String(q || '');
            if (!browseDir) return f.replace(/^\/+/, '');
            if (f === browseDir) return '';
            if (f.startsWith(browseDir + '/')) return f.slice(browseDir.length + 1);
            if (f.startsWith(browseDir)) return f.slice(browseDir.length).replace(/^\/+/, '');
            return f; // 用户改动了前缀（如删除了部分目录名），按原样过滤
        }

        function filterBrowse(kw) {
            let list = browseCache.slice();
            const k = String(kw || '').replace(/\/+$/, '').toLowerCase();
            if (k) list = list.filter((f) => String(f.name || '').toLowerCase().includes(k));
            list.sort((a, b) => ((b.type === 'directory') - (a.type === 'directory')) || (a.name < b.name ? -1 : 1));
            return list.map((f) => ({
                rel: browseDir ? browseDir + '/' + f.name : f.name,
                base: f.name,
                dir: f.type === 'directory',
                depth: 0,
            }));
        }

        async function loadBrowse(dir, filter, retry) {
            const my = ++seq;
            const root = await currentRoot();
            if (my !== seq || destroyed) return;
            if (!root) { setList([], { empty: 'empty', message: '尚未设置工作空间目录' }); return; }
            setList([], { empty: 'loading', message: '正在读取目录…' });
            let res;
            try {
                res = await window.glaDOS.workspaceListDir(root, dir);
            } catch (_) {
                if (my === seq && !destroyed) setList([], { empty: 'empty', message: '目录读取失败' });
                return;
            }
            if (my !== seq || destroyed) return;
            if (!res || res.exists === false) {
                if ((retry || 0) < PENDING_MAX) { setTimeout(() => loadBrowse(dir, filter, (retry || 0) + 1), PENDING_RETRY_MS); return; }
                setList([], { empty: 'loading', message: '索引建立中，请稍候…' });
                return;
            }
            browseCache = (res.files || []).map((f) => ({ name: f.name, type: f.type === 'directory' ? 'directory' : 'file' }));
            browseDir = dir;
            mode = 'browse';
            renderHead();
            const list = filterBrowse(filter);
            setList(list, list.length ? {} : { empty: 'empty', message: '空目录' });
        }

        // ---------- 事件 ----------
        function onInput(e) {
            if (suppressInput) { suppressInput = false; return; }
            // Chromium emits interim input events while an IME is composing.  The value is
            // not yet the committed query at that point; closing here made a Chinese IME
            // erase the @ popup and some platforms do not emit a second input event after
            // compositionend.  Keep the popup alive and refresh once the text is committed.
            if (composing || (e && e.isComposing)) return;
            const t = detectToken();
            if (!t) { close(); return; }
            tokenStart = t.start;
            clearTimeout(inputTimer);
            if (mode === 'browse') {
                // 目录浏览：实时客户端过滤（子项少，无需防抖）。
                const filter = currentBrowseFilter(t.query);
                const list = filterBrowse(filter);
                setList(list, list.length ? {} : { empty: 'empty', message: '无匹配子项' });
            } else {
                inputTimer = setTimeout(() => query(t.query), DEBOUNCE_MS);
            }
        }

        function onCompositionStart() {
            composing = true;
        }

        function onCompositionEnd() {
            composing = false;
            // compositionend is the first reliable point at which the committed CJK query
            // is visible in textarea.value.  Reuse the normal input path so search and browse
            // modes behave exactly like pasted/Latin text.
            onInput({ isComposing: false });
        }

        // 捕获阶段处理，抢在 composer 的 Enter 发送逻辑之前。
        function onKeydown(e) {
            if (!pop) return;
            if (e.isComposing || e.keyCode === 229) return;
            if (e.key === 'ArrowDown') { e.preventDefault(); e.stopImmediatePropagation(); move(1); return; }
            if (e.key === 'ArrowUp') { e.preventDefault(); e.stopImmediatePropagation(); move(-1); return; }
            if (e.key === 'ArrowRight') { e.preventDefault(); e.stopImmediatePropagation(); const it = items[sel]; if (it && it.dir) enterDir(it); return; }
            if (e.key === 'ArrowLeft' || e.key === 'Backspace') {
                if (mode === 'browse') {
                    const t = detectToken();
                    const filter = t ? currentBrowseFilter(t.query) : '';
                    if (!filter) { e.preventDefault(); e.stopImmediatePropagation(); goUp(); return; }
                }
                return; // 有输入内容：Backspace 正常删除字符，不拦截
            }
            if (e.key === 'Enter' && !e.shiftKey) { e.preventDefault(); e.stopImmediatePropagation(); const it = items[sel]; if (it) { if (it.dir) enterDir(it); else acceptFile(it); } return; }
            if (e.key === 'Tab') { e.preventDefault(); e.stopImmediatePropagation(); const it = items[sel]; if (it) { if (it.dir) enterDir(it); else acceptFile(it); } return; }
            if (e.key === 'Escape') { e.preventDefault(); e.stopImmediatePropagation(); close(); return; }
        }

        function onBlur() {
            setTimeout(() => { if (pop && !pop.contains(document.activeElement)) close(); }, 0);
        }

        function onDocDown(e) {
            if (pop && !pop.contains(e.target) && e.target !== textarea) close();
        }

        // 弹出框内部（列表）滚动不关闭下拉（否则键盘/鼠标选中触发 scrollIntoView 会误关）；
        // 只有外部页面滚动才关闭（此时弹出位置已失效）。
        function onScroll(e) {
            if (pop && e && e.target && listEl && (e.target === listEl || listEl.contains(e.target))) return;
            close();
        }

        // 窗口重新聚焦时失效索引（配合 TTL，让改动尽快反映出来）。
        if (window.glaDOS.onWindowFocus) {
            unsubFocus = window.glaDOS.onWindowFocus(() => {
                currentRoot().then((r) => { if (r && window.glaDOS.workspaceInvalidate) window.glaDOS.workspaceInvalidate(r); });
            });
        }

        textarea.addEventListener('input', onInput);
        textarea.addEventListener('compositionstart', onCompositionStart);
        textarea.addEventListener('compositionend', onCompositionEnd);
        textarea.addEventListener('keydown', onKeydown, true);
        textarea.addEventListener('blur', onBlur);
        document.addEventListener('mousedown', onDocDown, true);
        window.addEventListener('scroll', onScroll, true);
        window.addEventListener('resize', onScroll);

        return {
            destroy() {
                destroyed = true;
                close();
                textarea.removeEventListener('input', onInput);
                textarea.removeEventListener('compositionstart', onCompositionStart);
                textarea.removeEventListener('compositionend', onCompositionEnd);
                textarea.removeEventListener('keydown', onKeydown, true);
                textarea.removeEventListener('blur', onBlur);
                document.removeEventListener('mousedown', onDocDown, true);
                window.removeEventListener('scroll', onScroll, true);
                window.removeEventListener('resize', onScroll);
                if (unsubFocus) { unsubFocus(); unsubFocus = null; }
            },
            refresh() { close(); },
        };
    }

    (Desk.chatParts = Desk.chatParts || {}).mention = { attach };
})();
