(function () {
    'use strict';

    const title = document.getElementById('fileTitle');
    const kindLabel = document.getElementById('fileKind');
    const root = document.getElementById('preview');
    const labels = { image: '图片', markdown: 'Markdown', text: '文本' };

    function escapeHtml(value) {
        return String(value == null ? '' : value).replace(/[&<>"']/g, (ch) => ({
            '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;', "'": '&#39;',
        }[ch]));
    }

    function safeUrl(value, { image = false } = {}) {
        const raw = String(value || '').trim();
        if (!raw) return false;
        try {
            const url = new URL(raw, document.baseURI);
            if (url.protocol === 'file:') return true;
            if (!image && (url.protocol === 'http:' || url.protocol === 'https:' || url.protocol === 'mailto:')) return true;
            return image && (url.protocol === 'data:' || url.protocol === 'blob:');
        } catch (_) { return false; }
    }

    function sanitize(html) {
        const doc = new DOMParser().parseFromString(String(html || ''), 'text/html');
        const allowedTags = new Set([
            'a', 'b', 'blockquote', 'br', 'code', 'del', 'em', 'h1', 'h2', 'h3', 'h4', 'h5', 'h6',
            'hr', 'i', 'img', 'li', 'ol', 'p', 'pre', 'strong', 'table', 'tbody', 'td', 'th', 'thead',
            'tr', 'ul', 'details', 'summary', 'input',
        ]);
        const globalAttrs = new Set(['class', 'title', 'aria-label', 'colspan', 'rowspan']);
        const tagAttrs = {
            a: new Set(['href', 'target', 'rel']),
            img: new Set(['src', 'alt', 'width', 'height']),
            input: new Set(['type', 'checked', 'disabled']),
        };
        doc.body.querySelectorAll('*').forEach((el) => {
            const tag = el.tagName.toLowerCase();
            if (!allowedTags.has(tag)) { el.remove(); return; }
            for (const attr of Array.from(el.attributes)) {
                const name = attr.name.toLowerCase();
                const allowed = globalAttrs.has(name) || (tagAttrs[tag] && tagAttrs[tag].has(name));
                if (!allowed || name.startsWith('on')) { el.removeAttribute(attr.name); continue; }
                if (tag === 'a' && name === 'href' && !safeUrl(attr.value)) el.removeAttribute(attr.name);
                if (tag === 'img' && name === 'src' && !safeUrl(attr.value, { image: true })) el.removeAttribute(attr.name);
            }
            if (tag === 'a' && el.hasAttribute('href')) {
                el.setAttribute('target', '_blank');
                el.setAttribute('rel', 'noreferrer');
            }
            if (tag === 'input') {
                el.setAttribute('disabled', '');
                if ((el.getAttribute('type') || '').toLowerCase() !== 'checkbox') el.remove();
            }
        });
        return doc.body.innerHTML;
    }

    function renderMarkdown(content) {
        if (!window.marked) return `<pre class="text-viewer">${escapeHtml(content)}</pre>`;
        try {
            return sanitize(window.marked.parse(String(content || ''), { gfm: true, breaks: true }));
        } catch (_) {
            return `<pre class="text-viewer">${escapeHtml(content)}</pre>`;
        }
    }

    function show(payload) {
        const data = payload || {};
        document.title = data.title ? `GLaDOS · ${data.title}` : 'GLaDOS · 文件预览';
        title.textContent = data.title || '文件预览';
        kindLabel.textContent = labels[data.kind] || '';
        if (data.baseHref) {
            const base = document.createElement('base');
            base.href = data.baseHref;
            document.head.appendChild(base);
        }
        if (data.kind === 'image') {
            const wrapper = document.createElement('div');
            wrapper.className = 'image-viewer';
            const image = document.createElement('img');
            image.src = data.src;
            image.alt = data.title || '图片预览';
            wrapper.appendChild(image);
            root.replaceChildren(wrapper);
            return;
        }
        if (data.kind === 'markdown') {
            const documentView = document.createElement('article');
            documentView.className = 'document md';
            documentView.innerHTML = renderMarkdown(data.content);
            root.replaceChildren(documentView);
            if (window.GLaDOSMermaid) GLaDOSMermaid.render(documentView);
            return;
        }
        if (data.kind === 'html') {
            const documentView = document.createElement('article');
            documentView.className = 'document html';
            documentView.innerHTML = sanitize(data.content);
            root.replaceChildren(documentView);
            return;
        }
        const text = document.createElement('pre');
        text.className = 'text-viewer';
        text.textContent = String(data.content || '');
        root.replaceChildren(text);
    }

    window.renderGLaDOSFilePreview = show;
    window.addEventListener('glados-preview-data', () => show(window.__GLADOS_PREVIEW__));
    if (window.__GLADOS_PREVIEW__) show(window.__GLADOS_PREVIEW__);
}());
