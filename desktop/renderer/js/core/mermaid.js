// Mermaid 渲染：Markdown 代码块转为安全的 SVG，并保留可展开的源码。
// 渲染任务串行执行并让出主线程，避免一页多个图表同时解析和布局。
(function () {
    const state = {
        initialized: false,
        theme: '',
        sequence: 0,
        active: false,
        scheduled: false,
        queue: [],
        roots: new WeakMap(),
    };

    function isDarkTheme() {
        const theme = document.documentElement.dataset.theme;
        return theme === 'dark' || (theme !== 'light' && window.matchMedia?.('(prefers-color-scheme: dark)').matches);
    }

    function init() {
        if (!window.mermaid) return false;
        const theme = isDarkTheme() ? 'dark' : 'default';
        if (state.initialized && state.theme === theme) return true;
        window.mermaid.initialize({
            startOnLoad: false,
            securityLevel: 'strict',
            theme,
            fontFamily: 'inherit',
            fontSize: 14,
            flowchart: { useMaxWidth: true, htmlLabels: true, curve: 'basis' },
        });
        state.initialized = true;
        state.theme = theme;
        return true;
    }

    function sourceDetails(source) {
        const details = document.createElement('details');
        details.className = 'mermaid-source';
        const summary = document.createElement('summary');
        summary.textContent = 'Mermaid 源码';
        const pre = document.createElement('pre');
        const code = document.createElement('code');
        code.className = 'language-mermaid';
        code.textContent = source;
        pre.appendChild(code);
        details.append(summary, pre);
        return details;
    }

    function scheduleDrain() {
        state.queue = state.queue.filter((job) => !job.signal.aborted && job.root.isConnected && job.pre.isConnected);
        if (state.scheduled || state.active || !state.queue.length) return;
        state.scheduled = true;
        const run = () => {
            state.scheduled = false;
            drain();
        };
        if (typeof window.requestIdleCallback === 'function') window.requestIdleCallback(run, { timeout: 120 });
        else window.setTimeout(run, 0);
    }

    function restore(job) {
        if (job.wrapper.isConnected) job.wrapper.replaceWith(job.pre);
    }

    function runJob(job) {
        const { pre, wrapper, svgHost, details, source, signal } = job;
        if (signal.aborted || !pre.isConnected || !init()) return Promise.resolve();
        pre.replaceWith(wrapper);
        const id = `glados-mermaid-${Date.now()}-${state.sequence++}`;
        return Promise.resolve()
            .then(() => window.mermaid.parse(source))
            .then(() => window.mermaid.render(id, source))
            .then((result) => {
                if (signal.aborted) { restore(job); return; }
                svgHost.className = 'mermaid-svg';
                svgHost.innerHTML = result.svg;
                if (result.bindFunctions) result.bindFunctions(svgHost);
                wrapper.appendChild(details);
                wrapper.dataset.mermaidRendered = 'true';
            })
            .catch((error) => {
                if (signal.aborted) { restore(job); return; }
                wrapper.className = 'mermaid-chart mermaid-error';
                svgHost.textContent = `Mermaid 渲染失败：${error?.message || '语法错误'}`;
                wrapper.append(svgHost, details);
                wrapper.dataset.mermaidRendered = 'true';
            });
    }

    function drain() {
        if (state.active || !state.queue.length) return;
        const job = state.queue.shift();
        if (!job || job.signal.aborted || !job.root.isConnected || !job.pre.isConnected) {
            scheduleDrain();
            return;
        }
        state.active = true;
        runJob(job).finally(() => {
            state.active = false;
            scheduleDrain();
        });
    }

    function render(root, { signal } = {}) {
        if (!root || !window.mermaid) return;
        state.roots.get(root)?.controller.abort();
        const controller = new AbortController();
        state.roots.set(root, { controller });
        if (signal) {
            if (signal.aborted) controller.abort();
            else signal.addEventListener('abort', () => controller.abort(), { once: true });
        }
        if (controller.signal.aborted) return;
        root.querySelectorAll([
            'pre > code.language-mermaid',
            'pre > code.lang-mermaid',
            'pre > code.language-mermaidjs',
            'pre > code.lang-mermaidjs',
        ].join(', ')).forEach((code) => {
            const pre = code.parentElement;
            if (!pre) return;
            const source = code.textContent ? code.textContent.trim() : '';
            if (!source) return;
            const wrapper = document.createElement('div');
            wrapper.className = 'mermaid-chart';
            const svgHost = document.createElement('div');
            wrapper.appendChild(svgHost);
            state.queue.push({ root, pre, source, wrapper, svgHost, details: sourceDetails(source), signal: controller.signal });
        });
        scheduleDrain();
    }

    window.GLaDOSMermaid = { render };
})();
