// Markdown 渲染：marked 解析 + 白名单净化（模型输出可能含原始 HTML，绝不能直接进 innerHTML）。
//   Desk.md.render(src) → 安全 HTML 字符串
//   Desk.md.mount(el, src, options) → 渲染并绑定外链/图片/代码复制
// 图片：仅允许 data:image / blob: / 以 /api/ 开头的相对路径；后者会改写成 data-api-src，
// 由 hydrate 经主进程代理带鉴权拉取（<img src> 自身无法携带 Bearer）。
// 手册显式启用 guideImages，只额外接受 docs/guide-images 下的普通图片文件。
(function () {
    const Desk = window.Desk;
    const ALLOWED_TAGS = new Set(['a', 'abbr', 'b', 'blockquote', 'br', 'code', 'del', 'details', 'div', 'em', 'h1', 'h2', 'h3', 'h4', 'h5', 'h6',
        'hr', 'i', 'img', 'input', 'li', 'ol', 'p', 'pre', 's', 'span', 'strong', 'summary', 'table', 'tbody', 'td', 'th', 'thead', 'tr', 'ul']);
    const GLOBAL_ATTRS = new Set(['class', 'title', 'align', 'aria-label']);
    const TAG_ATTRS = { a: new Set(['href']), img: new Set(['src', 'alt', 'width', 'height']), input: new Set(['type', 'checked', 'disabled']) };

    function safeHref(v) { return /^(https?:|mailto:|file:|glados:|#)/i.test(String(v || '').trim()); }
    function safeImg(v) {
        const s = String(v || '').trim();
        return /^data:image\/(png|jpeg|gif|webp);base64,/i.test(s) || /^blob:/i.test(s) || /^\/api\/[A-Za-z0-9_\-./%?=&]+$/.test(s);
    }
    /** 本地图片：CSP 与沙箱都不允许 <img> 直连 file:，需经主进程代理取回字节。 */
    function isLocalImage(v) {
        try {
            const url = new URL(String(v || '').trim());
            return url.protocol === 'file:' && (!url.hostname || url.hostname === 'localhost')
                && /\.(png|jpe?g|gif|webp|svg)$/i.test(decodeURIComponent(url.pathname));
        } catch (_) { return false; }
    }
    /** file:///abs/path → /api/local-file?path=<encoded> */
    function localFileApiPath(fileUrl) {
        let abs = decodeURIComponent(new URL(fileUrl).pathname);
        if (window.glaDOS?.platform === 'win32' && /^\/[A-Za-z]:\//.test(abs)) abs = abs.slice(1);
        return '/api/local-file?path=' + encodeURIComponent(abs);
    }

    function sanitize(html, { guideImages = false, mediaLinks = false } = {}) {
        if (!html) return '';
        const doc = new DOMParser().parseFromString(String(html), 'text/html');
        for (const el of Array.from(doc.body.querySelectorAll('*'))) {
            const tag = el.tagName.toLowerCase();
            if (!ALLOWED_TAGS.has(tag)) { el.remove(); continue; }
            for (const attr of Array.from(el.attributes)) {
                const name = attr.name.toLowerCase();
                const ok = GLOBAL_ATTRS.has(name) || (TAG_ATTRS[tag] && TAG_ATTRS[tag].has(name));
                if (!ok || name.startsWith('on')) { el.removeAttribute(attr.name); continue; }
                if (tag === 'a' && name === 'href' && !safeHref(attr.value)
                    && !(mediaLinks && /^(?:\/api\/files\/|uploads\/)[^\s?#]+(?:[?#][^\s]*)?$/i.test(attr.value))) el.removeAttribute('href');
                if (tag === 'img' && name === 'src') {
                    const src = attr.value.trim();
                    const guidePath = guideImages && /^\/?docs\/guide-images\/[A-Za-z0-9][A-Za-z0-9_-]*\.(png|jpe?g|gif|webp)$/i.test(src)
                        ? '/' + src.replace(/^\//, '') : null;
                    // 本地图片不走直连：CSP 禁止 file:，改为标记后由 hydrate 经主进程取回。
                    if (!guidePath && isLocalImage(src)) {
                        el.setAttribute('data-api-src', localFileApiPath(src));
                        el.removeAttribute('src');
                        continue;
                    }
                    if (!guidePath && !safeImg(src)) { el.removeAttribute('src'); continue; }
                    if (guidePath || src.startsWith('/api/')) {
                        el.setAttribute('data-api-src', guidePath || src);
                        el.removeAttribute('src');
                    }
                }
            }
            if (tag === 'input') {
                el.setAttribute('disabled', '');
                if ((el.getAttribute('type') || '') !== 'checkbox') el.remove();
            }
        }
        return doc.body.innerHTML;
    }

    function render(src, options) {
        const text = String(src == null ? '' : src);
        if (!window.marked) return Desk.ui.esc(text).replace(/\n/g, '<br>');
        try {
            return sanitize(window.marked.parse(text, { gfm: true, breaks: true }), options);
        } catch (_) {
            return Desk.ui.esc(text).replace(/\n/g, '<br>');
        }
    }

    function hydrate(root, { signal, sessionKey } = {}) {
        const urls = new Set();
        if (signal) signal.addEventListener('abort', () => {
            urls.forEach((url) => URL.revokeObjectURL(url));
            urls.clear();
        }, { once: true });
        root.querySelectorAll('img[data-api-src]').forEach((img) => {
            let path = img.getAttribute('data-api-src');
            img.removeAttribute('data-api-src');
            if (sessionKey && path.startsWith('/api/local-file?')) {
                const url = new URL(path, 'http://localhost');
                url.searchParams.set('sessionKey', sessionKey);
                path = url.pathname + url.search;
            }
            if (signal && signal.aborted) return;
            const failed = () => {
                img.alt = (img.alt ? img.alt + '：' : '') + '图片加载失败';
                img.title = '图片加载失败，文件可能不存在或无权访问';
            };
            Desk.api.blobUrl(path).then((url) => {
                if (signal && signal.aborted) { URL.revokeObjectURL(url); return; }
                if (signal) urls.add(url);
                img.addEventListener('error', failed, { once: true });
                img.src = url;
            }).catch(() => { if (!signal || !signal.aborted) failed(); });
        });
        root.querySelectorAll('pre').forEach((pre) => {
            if (pre.querySelector('.code-copy')) return;
            pre.style.position = 'relative';
            const btn = Desk.ui.h('button.btn.btn-ghost.btn-sm.code-copy', {
                type: 'button', title: '复制', style: { position: 'absolute', top: '4px', right: '4px' },
                html: Desk.icon('copy'),
                onclick: () => {
                    Desk.clipboard.writeText(pre.innerText).then(() => Desk.ui.toast('已复制', 'success', 1200)).catch(() => {});
                },
            });
            pre.appendChild(btn);
        });
    }

    // 外链和本地文件统一交给桌面壳处理（窗口导航已被主进程拦截，这里负责触发）
    document.addEventListener('click', (e) => {
        const a = e.target.closest && e.target.closest('a[href]');
        if (!a) return;
        const href = a.getAttribute('href') || '';
        // 允许应用生成的同源 Blob 下载；Markdown 净化器不允许 download 属性或 blob 链接。
        if (a.hasAttribute('download') && href.startsWith('blob:')) {
            try { if (new URL(href).origin === location.origin) return; } catch (_) { /* 非法 URL 仍拦截 */ }
        }
        if (/^(https?:|mailto:)/i.test(href)) {
            e.preventDefault();
            if (window.glaDOS && window.glaDOS.openExternal) window.glaDOS.openExternal(href);
        } else if (/^file:/i.test(href)) {
            e.preventDefault();
            if (window.glaDOS && window.glaDOS.openExternal) {
                window.glaDOS.openExternal(`glados://file/${encodeURIComponent(href)}`);
            }
        } else if (/^glados:/i.test(href)) {
            e.preventDefault();
            if (window.glaDOS && window.glaDOS.openExternal) window.glaDOS.openExternal(href);
        } else if (!href.startsWith('#')) {
            e.preventDefault();
        }
    });

    const mounted = new WeakMap();
    function mount(el, src, options = {}) {
        mounted.get(el)?.abort();
        const controller = new AbortController();
        mounted.set(el, controller);
        if (options.signal) {
            if (options.signal.aborted) controller.abort();
            else options.signal.addEventListener('abort', () => controller.abort(), { once: true });
        }
        el.classList.add('md');
        el.innerHTML = render(src, options);
        if (window.GLaDOSMermaid) GLaDOSMermaid.render(el, { signal: controller.signal });
        hydrate(el, { ...options, signal: controller.signal });
    }

    Desk.md = { render, sanitize, hydrate, mount };
})();
