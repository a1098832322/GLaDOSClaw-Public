// UI 工具：DOM 构造、转义、Toast、弹窗、浮层菜单、格式化。页面统一使用，保证视觉与交互一致。
(function () {
    const Desk = window.Desk;

    function esc(value) {
        return String(value == null ? '' : value)
            .replace(/&/g, '&amp;').replace(/</g, '&lt;').replace(/>/g, '&gt;')
            .replace(/"/g, '&quot;').replace(/'/g, '&#39;');
    }

    /**
     * h('div.card#id', { class:'x', style:{}, onclick:fn, dataset:{}, html:'<b>' }, ...children)
     * children 支持 string / Node / 数组 / null / false（后两者忽略）。string 一律作为文本，绝不当 HTML。
     */
    function h(tag, attrs, ...children) {
        const m = /^([a-zA-Z0-9]+)((?:[.#][\w-]+)*)$/.exec(tag) || [null, 'div', ''];
        const el = document.createElement(m[1]);
        (m[2].match(/[.#][\w-]+/g) || []).forEach((p) => {
            if (p[0] === '.') el.classList.add(p.slice(1)); else el.id = p.slice(1);
        });
        if (attrs && typeof attrs === 'object' && !(attrs instanceof Node) && !Array.isArray(attrs)) {
            for (const [k, v] of Object.entries(attrs)) {
                if (v === undefined || v === null || v === false) continue;
                if (k === 'class') v.split(/\s+/).filter(Boolean).forEach((c) => el.classList.add(c));
                else if (k === 'style' && typeof v === 'object') Object.assign(el.style, v);
                else if (k === 'dataset') Object.assign(el.dataset, v);
                else if (k === 'html') el.innerHTML = v;
                else if (k.startsWith('on') && typeof v === 'function') el.addEventListener(k.slice(2).toLowerCase(), v);
                else if (v === true) el.setAttribute(k, '');
                else el.setAttribute(k, String(v));
            }
        } else if (attrs !== undefined && attrs !== null) {
            children.unshift(attrs);
        }
        const append = (c) => {
            if (c === null || c === undefined || c === false) return;
            if (Array.isArray(c)) c.forEach(append);
            else if (c instanceof Node) el.appendChild(c);
            else el.appendChild(document.createTextNode(String(c)));
        };
        children.forEach(append);
        return el;
    }

    // 原生 replaceChildren 会把 null/数组转成可见文字；与 h() 的可选子节点语义保持一致。
    function replace(el, ...children) {
        el.replaceChildren(...children.flat(Infinity).filter((child) => child !== null && child !== undefined && child !== false));
    }

    /**
     * BETA 标记：标在 3.0.2-beta.10 之后新增的菜单与功能位置上。
     * 用 data-beta 属性驱动 CSS 伪元素渲染——生成内容不进 DOM，宿主的 textContent 不变。
     *
     * 但 Chromium 计算 name-from-contents 时会把生成内容算进可访问名（aria-hidden 也拦不住），
     * 于是按钮名会变成「粘贴文本 BETA」，既有按名字精确匹配的用例与语音点按都会被干扰。
     * 这里把可访问名钉回控件自身文案，让 BETA 只作视觉注解，语义由 title + aria-description 承担。
     * 可访问名随文案变化的控件（如实时上下文用量）在改完文案后重调本函数即可刷新；
     * 显式传 opts.label 的跟随调用方，不自动改写。
     */
    function markBeta(el, opts = {}) {
        if (!el) return el;
        const hint = opts.title || '测试版功能：行为与接口仍可能调整';
        if (!el.dataset.beta) {
            el.dataset.beta = opts.variant || 'inline';
            el.setAttribute('aria-description', hint);
            const existing = el.getAttribute('title');
            el.setAttribute('title', existing ? `${existing} · ${hint}` : hint);
        } else if (opts.variant) {
            el.dataset.beta = opts.variant;
        }
        const sync = el.dataset.betaSync === '1';
        if (!el.getAttribute('aria-label') || sync) {
            const label = opts.label || (el.textContent || '').replace(/\s+/g, ' ').trim();
            if (label) {
                el.setAttribute('aria-label', label);
                if (opts.label) delete el.dataset.betaSync; else el.dataset.betaSync = '1';
            }
        }
        return el;
    }

    function toast(message, type = 'info', ms = 3500) {
        let host = document.querySelector('.toast-host');
        if (!host) {
            host = h('div.toast-host', { role: 'status', 'aria-live': 'polite' });
            document.body.appendChild(host);
        }
        const semantic = {
            success: ['check', '成功'],
            error: ['alert', '错误'],
            warning: ['alert', '注意'],
            info: ['info', '提示'],
        }[type] || ['info', '提示'];
        const existing = host.querySelectorAll('.toast');
        if (existing.length >= 3) existing[0].remove();
        const el = h('div.toast', { class: type, role: type === 'error' ? 'alert' : 'status' },
            h('span.toast-icon', { html: Desk.icon(semantic[0]) }),
            h('span.toast-text', `${semantic[1]}：${String(message)}`));
        host.appendChild(el);
        setTimeout(() => el.remove(), ms);
        return el;
    }

    /** 通用弹窗。actions: [{label, kind:'primary'|'danger'|'', onClick(close) , keepOpen}] */
    function modal({ title, body, actions = [], wide = false, dismissible = true, onClose } = {}) {
        const bodyEl = h('div.modal-body', body instanceof Node ? body : (typeof body === 'string' ? h('p', body) : null));
        const foot = h('div.modal-foot');
        const box = h('div.modal', { class: wide ? 'wide' : '', role: 'dialog', 'aria-modal': 'true' },
            title ? h('div.modal-head', title) : null, bodyEl, foot);
        const backdrop = h('div.modal-backdrop', box);
        let closed = false;
        const close = (result) => {
            if (closed) return;
            closed = true;
            document.removeEventListener('keydown', onKey, true);
            backdrop.remove();
            if (onClose) onClose(result);
        };
        const onKey = (e) => { if (e.key === 'Escape' && dismissible && backdrop === [...document.querySelectorAll('.modal-backdrop')].at(-1)) { e.stopImmediatePropagation(); close(undefined); } };
        document.addEventListener('keydown', onKey, true);
        if (dismissible) backdrop.addEventListener('mousedown', (e) => { if (e.target === backdrop) close(undefined); });
        actions.forEach((a) => {
            const btn = h('button.btn', { type: 'button', class: a.kind === 'primary' ? 'btn-primary' : a.kind === 'danger' ? 'btn-danger solid' : '' }, a.label);
            btn.addEventListener('click', async () => {
                if (a.onClick) {
                    btn.disabled = true;
                    const idle = btn.textContent;
                    if (a.busyLabel) btn.textContent = a.busyLabel;
                    try { await a.onClick(close); } finally {
                        btn.disabled = false;
                        if (a.busyLabel && btn.isConnected) btn.textContent = idle;
                    }
                    if (!a.keepOpen && !closed) close(a.value);
                } else close(a.value);
            });
            foot.appendChild(btn);
        });
        document.body.appendChild(backdrop);
        const first = box.querySelector('input,textarea,select')
            || (foot.querySelector('.btn-danger') ? foot.querySelector('button') : foot.querySelector('.btn-primary'));
        if (first) setTimeout(() => first.focus(), 0);
        return { el: box, body: bodyEl, backdrop, close };
    }

    function confirm({ title = '请确认', message = '', confirmLabel = '确定', cancelLabel = '取消', danger = false } = {}) {
        return new Promise((resolve) => {
            modal({
                title, body: h('p', { class: 'muted' }, message),
                dismissible: !danger,
                actions: [
                    { label: cancelLabel, value: false },
                    { label: confirmLabel, kind: danger ? 'danger' : 'primary', value: true },
                ],
                onClose: (r) => resolve(r === true),
            });
        });
    }

    function prompt({ title = '输入', label = '', value = '', placeholder = '', confirmLabel = '确定' } = {}) {
        return new Promise((resolve) => {
            const input = h('input.input', { type: 'text', value, placeholder });
            const body = h('div.field', label ? h('label', label) : null, input);
            let result = null;
            const m = modal({
                title, body,
                actions: [
                    { label: '取消', value: null },
                    { label: confirmLabel, kind: 'primary', onClick: () => { result = input.value; } },
                ],
                onClose: () => resolve(result),
            });
            input.addEventListener('keydown', (e) => { if (e.key === 'Enter') { result = input.value; m.close(); } });
        });
    }

    /** 锚定浮层。content 为 Node；点击外部 / Esc 关闭。返回 close()。onClose 在任意关闭路径上都会触发。 */
    function popover(anchor, content, { align = 'left', offset = 6, minWidth, className = '', onClose } = {}) {
        document.querySelectorAll('.popover[data-auto]').forEach((p) => p.remove());
        const pop = h('div.popover', { class: className, dataset: { auto: '1' } }, content);
        if (minWidth) pop.style.minWidth = minWidth + 'px';
        document.body.appendChild(pop);
        const r = anchor.getBoundingClientRect();
        const pw = pop.offsetWidth;
        const ph = pop.offsetHeight;
        let left = align === 'right' ? r.right - pw : r.left;
        left = Math.max(8, Math.min(left, window.innerWidth - pw - 8));
        let top = r.bottom + offset;
        if (top + ph > window.innerHeight - 8) top = Math.max(8, r.top - ph - offset);
        pop.style.left = left + 'px';
        pop.style.top = top + 'px';
        const close = () => {
            document.removeEventListener('mousedown', onDown, true);
            document.removeEventListener('keydown', onKey, true);
            if (pop.contains(document.activeElement)) anchor.focus({ preventScroll: true });
            pop.remove();
            if (onClose) onClose();
        };
        const onDown = (e) => { if (!pop.contains(e.target) && !anchor.contains(e.target)) close(); };
        const onKey = (e) => { if (e.key === 'Escape') close(); };
        setTimeout(() => {
            document.addEventListener('mousedown', onDown, true);
            document.addEventListener('keydown', onKey, true);
        }, 0);
        return close;
    }

    // 忽略大小写、空格与标点，支持多关键词及不连续字符匹配。
    function fuzzyMatch(query, ...values) {
        const normalize = (value) => String(value || '').normalize('NFKC').toLocaleLowerCase().replace(/[^\p{L}\p{N}]/gu, '');
        const haystack = values.map(normalize).join(' ');
        return String(query || '').trim().split(/\s+/).every((word) => {
            const needle = normalize(word);
            let i = 0;
            for (const char of haystack) { if (char === needle[i]) i++; if (i === needle.length) return true; }
            return !needle;
        });
    }

    /** items 可附 searchText；searchable:false 的操作项在搜索时保持可见。 */
    function menu(anchor, items, opts = {}) {
        const box = h('div');
        const list = h('div.menu-list');
        let close = () => {};
        const input = opts.search ? h('input.input.menu-search', { type: 'search', placeholder: opts.search, 'aria-label': opts.search, autocomplete: 'off' }) : null;
        function draw() {
            const query = input ? input.value : '';
            let count = 0;
            list.replaceChildren();
            items.forEach((it) => {
                if (it.sep) { if (!query) list.appendChild(h('div.menu-sep')); return; }
                if (it.head) {
                    if (!query) {
                        const head = h('div.menu-head', it.head);
                        if (it.beta) markBeta(head);
                        list.appendChild(head);
                    }
                    return;
                }
                if (query && it.searchable !== false && !fuzzyMatch(query, it.label, it.sub, it.searchText)) return;
                if (it.searchable !== false) count++;
                const btn = h('button.menu-item', { type: 'button', role: 'menuitemradio', 'aria-checked': it.checked ? 'true' : 'false', disabled: it.disabled },
                    it.checked ? h('span', { html: Desk.icon('check') }) : h('span', { style: { width: '16px' } }),
                    h('span', it.label), it.sub ? h('span.menu-sub', it.sub) : null);
                if (it.beta) markBeta(btn);
                btn.addEventListener('click', () => { close(); if (it.onClick) it.onClick(); });
                list.appendChild(btn);
            });
            if (query && !count) list.prepend(h('div.menu-head', { role: 'status' }, '没有匹配的模型'));
        }
        if (input) {
            box.appendChild(h('div.menu-search-wrap', input));
            input.addEventListener('input', draw);
        }
        box.appendChild(list);
        box.addEventListener('keydown', (e) => {
            if (e.isComposing || !['ArrowDown', 'ArrowUp', 'Enter'].includes(e.key)) return;
            const buttons = [...list.querySelectorAll('button:not(:disabled)')];
            if (!buttons.length) return;
            const i = buttons.indexOf(document.activeElement);
            if (e.key === 'Enter') { if (document.activeElement === input) { e.preventDefault(); buttons[0].click(); } return; }
            e.preventDefault();
            const next = i < 0 ? (e.key === 'ArrowDown' ? 0 : buttons.length - 1)
                : (i + (e.key === 'ArrowDown' ? 1 : -1) + buttons.length) % buttons.length;
            buttons[next].focus();
        });
        draw();
        close = popover(anchor, box, { ...opts, className: input ? 'popover-searchable' : '' });
        if (input) input.focus({ preventScroll: true });
        return close;
    }

    function pad(n) { return String(n).padStart(2, '0'); }
    const fmt = {
        /** 'MM-DD HH:mm'；传入毫秒/秒时间戳或日期字符串 */
        time(ts) {
            const d = toDate(ts);
            return d ? `${pad(d.getMonth() + 1)}-${pad(d.getDate())} ${pad(d.getHours())}:${pad(d.getMinutes())}` : '—';
        },
        /** 'yyyy-MM-dd HH:mm:ss'；使用当前系统本地时区 */
        dateTime(ts) {
            const d = toDate(ts);
            return d ? `${d.getFullYear()}-${pad(d.getMonth() + 1)}-${pad(d.getDate())} ${pad(d.getHours())}:${pad(d.getMinutes())}:${pad(d.getSeconds())}` : '—';
        },
        clock(ts) {
            const d = toDate(ts);
            return d ? `${pad(d.getHours())}:${pad(d.getMinutes())}` : '—';
        },
        duration(ms) {
            if (!Number.isFinite(ms) || ms < 0) return '—';
            if (ms < 1000) return `${Math.round(ms)}ms`;
            const s = Math.floor(ms / 1000);
            if (s < 60) return `${s}s`;
            const m = Math.floor(s / 60);
            if (m < 60) return `${m}m${pad(s % 60)}s`;
            return `${Math.floor(m / 60)}h${pad(m % 60)}m`;
        },
        bytes(n) {
            if (!Number.isFinite(n)) return '—';
            if (n < 1024) return `${n} B`;
            if (n < 1024 * 1024) return `${(n / 1024).toFixed(1)} KB`;
            if (n < 1024 * 1024 * 1024) return `${(n / 1024 / 1024).toFixed(1)} MB`;
            return `${(n / 1024 / 1024 / 1024).toFixed(1)} GB`;
        },
        relative(ts) {
            const d = toDate(ts);
            if (!d) return '—';
            const diff = Date.now() - d.getTime();
            if (diff < 60e3) return '刚刚';
            if (diff < 3600e3) return `${Math.floor(diff / 60e3)} 分钟前`;
            if (diff < 86400e3) return `${Math.floor(diff / 3600e3)} 小时前`;
            if (diff < 7 * 86400e3) return `${Math.floor(diff / 86400e3)} 天前`;
            return fmt.time(d);
        },
        number(n) {
            return Number.isFinite(n) ? n.toLocaleString('zh-CN') : '—';
        },
    };
    function toDate(ts) {
        if (ts === null || ts === undefined || ts === '') return null;
        if (ts instanceof Date) return ts;
        if (typeof ts === 'number') return new Date(ts < 1e11 ? ts * 1000 : ts);
        const d = new Date(ts);
        return Number.isNaN(d.getTime()) ? null : d;
    }

    function empty({ icon = 'info', title = '', desc = '', action = null } = {}) {
        return h('div.empty', h('span', { html: Desk.icon(icon) }), title ? h('div.empty-title', title) : null,
            desc ? h('div.small', desc) : null, action);
    }

    function errorBox(message) {
        return h('div.error-box', { role: 'alert' }, String(message || '出错了'));
    }

    function loading(text = '加载中…') {
        return h('div.empty', h('span.spinner'), h('div.small', text));
    }

    function debounce(fn, ms = 250) {
        let t;
        return (...args) => { clearTimeout(t); t = setTimeout(() => fn(...args), ms); };
    }

    /** 按钮点击期间禁用并显示进度，避免重复提交 */
    async function busy(button, fn) {
        if (button.disabled) return undefined;
        button.disabled = true;
        try { return await fn(); } finally { button.disabled = false; }
    }

    /** 拖放 / 选择得到的 File → 上传前的统一读取（IPC 选择的文件是 {name, bytes}） */
    function fileFromPicked(p) {
        return new File([p.bytes], p.name);
    }

    Desk.ui = { h, replace, esc, toast, modal, confirm, prompt, popover, menu, fuzzyMatch, fmt, empty, errorBox, loading, debounce, busy, fileFromPicked, markBeta };
})();
