// 应用外壳启动：加载偏好/登录态/后端状态 → 主题 → 导航 → 路由 → 后端状态遮罩 → 深链接。
(function () {
    const Desk = window.Desk;
    const { h } = Desk.ui;
    const bridge = window.glaDOS;

    if (bridge && bridge.onMenuCommand) bridge.onMenuCommand((payload) => {
        if (!payload) return;
        if (payload.command === 'open-assistant') {
            if (Desk.assistant) Desk.assistant.enableAndOpen();
            return;
        }
        if (payload.command === 'open-help') Desk.nav('settings', { tab: 'about', subtab: 'help' });
    });
    if (bridge && bridge.onPetOpenSession) bridge.onPetOpenSession((payload) => {
        if (payload && payload.sessionId) Desk.nav('chat', { session: payload.sessionId });
    });

    const BACKEND_REASON = {
        'port-conflict': '端口被其他程序占用',
        'no-java': '未找到 Java 运行环境',
        'no-jar': '找不到后端程序包',
        crashed: '后端服务已停止',
        timeout: '后端启动超时',
        'start-failed': '后端启动失败',
        'setup-required': '需要初始化本机配置',
        'onboard-failed': '本机初始化失败',
    };

    function applyTheme(pref) {
        const root = document.documentElement;
        if (pref === 'light' || pref === 'dark') root.dataset.theme = pref;
        else delete root.dataset.theme;
    }

    function themeName(pref) {
        return pref === 'light' ? '亮色' : pref === 'dark' ? '暗色' : '跟随系统';
    }

    function syncThemeToggle(pref) {
        const button = document.getElementById('themeToggle');
        if (!button) return;
        const icon = button.querySelector('.theme-toggle-icon');
        const label = button.querySelector('.theme-toggle-label');
        const next = pref === 'system' ? 'light' : pref === 'light' ? 'dark' : 'system';
        if (icon) icon.innerHTML = Desk.icon(pref === 'dark' ? 'moon' : pref === 'light' ? 'sun' : 'monitor');
        if (label) label.textContent = themeName(pref);
        button.title = `当前：${themeName(pref)}，点击切换为${themeName(next)}`;
        button.setAttribute('aria-label', button.title);
        button.dataset.theme = pref || 'system';
    }

    async function cycleTheme() {
        const current = (Desk.prefs.get() && Desk.prefs.get().theme) || 'system';
        const next = current === 'system' ? 'light' : current === 'light' ? 'dark' : 'system';
        applyTheme(next);
        syncThemeToggle(next);
        try {
            const result = await Desk.prefs.set({ theme: next });
            if (result && result.ok === false) throw new Error('主题偏好保存失败');
        } catch (error) {
            Desk.ui.toast(error.message || '主题切换失败', 'error');
        }
    }

    function buildThemeToggle() {
        const button = document.getElementById('themeToggle');
        if (button) button.addEventListener('click', cycleTheme);
        syncThemeToggle((Desk.prefs.get() && Desk.prefs.get().theme) || 'system');
    }

    Desk.theme = { apply: (pref) => { applyTheme(pref); syncThemeToggle(pref); } };

    Desk.backend = {
        open() {
            if (!bridge || typeof bridge.restartBackend !== 'function') return;
            const status = Desk.state.backend || {};
            const state = status.state === 'running' ? '运行中' : status.state === 'starting' ? '启动中' : '已停止';
            const detail = status.state === 'running' && status.ownsProcess === false
                ? '当前连接到外部启动的服务。桌面应用无法停止该服务。'
                : '重启后可继续查看已保存的对话。';
            const message = h('p.small.muted', detail);
            const feedback = h('p.small', { role: 'status', 'aria-live': 'polite', hidden: true });
            const restart = h('button.btn.btn-primary', { type: 'button', disabled: status.state === 'starting', onclick: async () => {
                if (Desk.state.backend && Desk.state.backend.state === 'running') {
                    const ok = await Desk.ui.confirm({ title: '重启后台服务？',
                        message: '重启会中断正在进行的对话和任务。已保存的对话不会删除；可能需要重新登录，未发送的输入可能丢失。',
                        confirmLabel: '重启后台服务', danger: true });
                    if (!ok) return;
                }
                // 保留服务管理弹窗用于显示失败原因，但在重启期间把它放到启动遮罩下面，
                // 这样后端重启动画不会被一个仍打开的父弹窗盖住。
                if (dialog.backdrop) dialog.backdrop.classList.add('backend-restart-pending');
                restart.disabled = true;
                feedback.hidden = false; feedback.textContent = '正在重启后台服务…';
                try {
                    const result = await bridge.restartBackend();
                    if (!result || result.ok === false) throw new Error(result && result.error || '重启失败');
                    dialog.close();
                } catch (error) {
                    if (dialog.backdrop) dialog.backdrop.classList.remove('backend-restart-pending');
                    feedback.textContent = error.message || '重启失败，请查看后端日志。';
                } finally { restart.disabled = false; }
            } }, '重启后台服务');
            const actions = h('div.backend-manage-actions', restart,
                typeof bridge.revealLog === 'function' ? h('button.btn', { type: 'button', onclick: () => bridge.revealLog('backend') }, '查看后端日志') : null);
            const dialog = Desk.ui.modal({ title: '后台服务', body: h('div.backend-manage',
                h('p', h('strong', '服务状态：'), state), message, feedback, actions), actions: [{ label: '关闭' }] });
        },
    };

    Desk.prefs = {
        get: () => Desk.state.prefs,
        async set(patch) {
            const r = await bridge.setPrefs(patch);
            Desk.state.prefs = r.prefs;
            return r;
        },
    };

    /** 触发原生系统通知（偏好开关与窗口聚焦判断由主进程处理）。kind: approval | question | taskDone | busyIdle */
    Desk.notify = (kind, title, body, deeplink) => {
        if (!bridge || !bridge.notify) return Promise.resolve({ shown: false });
        return bridge.notify({ kind, title, body, deeplink }).catch(() => ({ shown: false }));
    };

    function loadBrandVersion() {
        if (!bridge || typeof bridge.getAppInfo !== 'function') return;
        bridge.getAppInfo().then((info) => {
            if (!info || !info.version) return;
            const label = document.getElementById('brandVersion');
            const version = String(info.version).replace(/^v/i, '');
            const parts = /^(\d+\.\d+\.\d+)(?:-([^+]+))?(?:\+.*)?$/.exec(version);
            label.replaceChildren(h('span.brand-version-tag.brand-version-main', 'v' + (parts ? parts[1] : version)));
            if (parts && parts[2]) label.appendChild(h('span.brand-version-tag.brand-version-prerelease', parts[2]));
            label.setAttribute('aria-label', '应用版本 v' + version);
            label.title = 'v' + version;
            label.hidden = false;
        }).catch(() => { /* 无版本信息时不显示占位，避免影响应用启动。 */ });
    }

    function bindGlobalShareDrop() {
        if (!bridge || !Desk.share) return;
        const handledEvents = new WeakSet();
        const filesFromDrop = (event) => {
            const files = Array.from(event.dataTransfer?.files || []);
            const itemFiles = Array.from(event.dataTransfer?.items || [])
                .filter((item) => item && item.kind === 'file')
                .map((item) => {
                    try { return item.getAsFile(); } catch (_) { return null; }
                })
                .filter(Boolean);
            return files.concat(itemFiles.filter((file) => !files.includes(file)));
        };
        const findShareFile = (event) => filesFromDrop(event)
            .find((file) => /\.gladoss$/i.test(file.name || ''));
        const isFileDrag = (event) => Array.from(event.dataTransfer?.items || [])
            .some((item) => item && item.kind === 'file') || Array.from(event.dataTransfer?.files || []).length > 0;
        const onDragOver = (event) => {
            const file = findShareFile(event);
            if (!file && !isFileDrag(event)) return;
            event.preventDefault();
            event.dataTransfer.dropEffect = 'copy';
        };
        const onDrop = async (event) => {
            if (handledEvents.has(event)) return;
            const file = findShareFile(event);
            if (!file) return;
            handledEvents.add(event);
            event.preventDefault();
            try {
                if (file.size > 2 * 1024 * 1024) throw new Error('配置文件不能超过 2 MB');
                const text = await file.text();
                Desk.share.importConfig({ shareText: text, filename: file.name });
            } catch (error) {
                Desk.ui.toast(error.message || '读取配置文件失败', 'error');
            }
        };
        // 原生 Electron 拖放在不同平台可能只在 window 或 document 上提供文件数据。
        [window, document].forEach((target) => {
            target.addEventListener('dragover', onDragOver, true);
            target.addEventListener('drop', onDrop, true);
        });
    }

    // ---------- 导航 ----------
    function buildNav() {
        const nav = document.getElementById('nav');
        // 展示顺序与快捷键编号共用 Desk.navPages()（「设置」固定最后），不再各自排序。
        const visiblePages = Desk.navPages();
        visiblePages.forEach((p, i) => {
            const shortcut = `${navigator.platform.includes('Mac') ? '⌘' : 'Ctrl+'}${i + 1}`;
            const button = h('button.nav-item', {
                type: 'button', dataset: { page: p.id },
                title: `${p.title}${p.beta ? ' · 测试版功能' : ''}（${shortcut}）`,
                'aria-label': `${p.title}${p.beta ? '（测试版功能）' : ''}`,
                onclick: () => Desk.nav(p.id),
            }, h('span', { html: Desk.icon(p.icon) }), h('span.nav-label', p.title));
            // beta.10 之后新增的一级入口，在图标栏右上角挂 BETA 角标。
            if (p.beta) Desk.ui.markBeta(button, { variant: 'corner', title: `「${p.title}」为测试版功能` });
            nav.appendChild(button);
        });
        nav.appendChild(h('button.nav-assistant', {
            type: 'button', title: '使用助手', 'aria-label': '打开使用助手',
            onclick: () => Desk.assistant.enableAndOpen(),
        }, h('span', { html: Desk.icon('bot') })));
        nav.appendChild(h('div.nav-spacer'));
        // 头像即账号入口：修改账号、修改密码、重置密码、退出登录都在这个菜单里。
        // 账号菜单本身是 beta.10 之后新增的入口，BETA 标记打在菜单内的具体项上（见 extras/account.js），
        // 这里不再挂角标，避免导航栏长期挂着噪声。
        const avatar = h('button.nav-user-btn', {
            type: 'button', title: '账号', 'aria-label': '账号菜单', 'aria-haspopup': 'menu', 'aria-expanded': 'false',
            html: Desk.icon('user'),
        });
        avatar.addEventListener('click', (event) => {
            if (Desk.account) Desk.account.toggleMenu(avatar, { keyboard: event.detail === 0 });
        });
        nav.appendChild(h('div.nav-user', avatar));
        Desk.bus.on('auth', (a) => {
            const name = (a && (a.displayName || a.username)) || '';
            avatar.title = name ? `${name} · 账号` : '账号';
            avatar.setAttribute('aria-label', name ? `${name} 的账号菜单` : '账号菜单');
            if (Desk.account && Desk.account.refresh) Desk.account.refresh().catch(() => {});
        });
        document.addEventListener('keydown', (e) => {
            if (!(e.metaKey || e.ctrlKey) || e.shiftKey || e.altKey) return;
            const n = Number(e.key);
            if (n >= 1 && n <= visiblePages.length) { e.preventDefault(); Desk.nav(visiblePages[n - 1].id); }
        });
    }

    // ---------- 后端状态遮罩（崩溃不白屏） ----------
    let backendScreen = null;
    let backendScreenVersion = 0;
    function clearBackendScreen() {
        const overlay = document.getElementById('backendOverlay');
        if (backendScreen) backendScreen.mark.destroy();
        backendScreen = null;
        overlay.hidden = true;
        overlay.replaceChildren();
    }
    function renderBackendOverlay(status) {
        const overlay = document.getElementById('backendOverlay');
        const version = ++backendScreenVersion;
        if (!status) { clearBackendScreen(); return; }
        if (status.state === 'running') {
            if (!backendScreen) return;
            const screen = backendScreen;
            screen.title.textContent = '后台服务已启动';
            screen.desc.textContent = '正在恢复工作空间…';
            screen.actions.hidden = true;
            screen.mark.complete().then((finished) => {
                if (finished && version === backendScreenVersion) clearBackendScreen();
            });
            return;
        }
        overlay.hidden = false;
        if (!backendScreen) {
            const mark = Desk.createStartupMark();
            const title = h('h2');
            const desc = h('p');
            const restart = h('button.btn.btn-primary', { type: 'button', onclick: async (e) => {
                e.target.disabled = true;
                try {
                    const result = await bridge.restartBackend();
                    if (result && result.ok === false) Desk.ui.toast(result.error || '重启失败', 'error', 5000);
                } catch (error) { Desk.ui.toast(error.message || '重启失败', 'error', 5000); }
                finally { e.target.disabled = false; }
            } }, '重启后端');
            const actions = h('div.startup-actions',
                h('p.small.muted', '重启可能中断任务，并需要重新登录；未发送的输入可能丢失。'), restart,
                h('button.btn', { type: 'button', onclick: () => bridge.revealLog('backend') }, '查看后端日志'));
            backendScreen = { mark, title, desc, actions };
            mark.el.addEventListener('startup-ready', () => {
                title.textContent = 'GLaDOS 已就绪';
                desc.textContent = '工作空间已恢复。';
            });
            overlay.replaceChildren(h('div.backend-card', mark.el,
                h('div.startup-caption', { role: 'status', 'aria-live': 'polite', 'aria-atomic': 'true' }, title, desc), h('div.startup-action-slot', actions)));
        }
        const screen = backendScreen;
        const starting = status.state === 'starting';
        screen.title.textContent = starting ? '正在启动 GLaDOS' : (BACKEND_REASON[status.reason] || '后端服务已停止');
        screen.desc.textContent = status.message || (starting ? '后台服务启动中，请稍候…' : '请重试或查看后端日志。');
        screen.actions.hidden = starting;
        if (starting) screen.mark.start();
        else screen.mark.fail(status.reason);
    }

    // ---------- 启动 ----------
    async function boot() {
        document.documentElement.classList.add('plat-' + (bridge ? bridge.platform : 'web'));
        buildThemeToggle();
        loadBrandVersion();
        buildNav();
        if (bridge) {
            const [{ prefs }, auth, backend] = await Promise.all([bridge.getPrefs(), bridge.getAuthStatus(), bridge.getBackendStatus()]);
            Desk.state.prefs = prefs;
            Desk.state.auth = auth;
            Desk.state.backend = backend;
            applyTheme(prefs.theme);
            syncThemeToggle(prefs.theme);
            bridge.onPrefsChanged((p) => { Desk.state.prefs = p; applyTheme(p.theme); Desk.bus.emit('prefs', p); });
            bridge.onBackendStateChange((s) => { Desk.state.backend = s; renderBackendOverlay(s); Desk.bus.emit('backend', s); });
            bridge.onWindowFocus((f) => { Desk.state.focused = f; Desk.bus.emit('focus', f); });
            bridge.onDeepLink((link) => Desk.handleDeepLink(link));
            renderBackendOverlay(backend);
            Desk.bus.emit('auth', auth);
        }
        Desk.router.init(document.getElementById('views'));
        if (Desk.assistant) Desk.assistant.init();
        bindGlobalShareDrop();
        if (Desk.capsules) Desk.capsules.init(document.getElementById('capsules'));
        Desk.bus.emit('ready');
        if (bridge) await bridge.rendererReady();
        if (Desk.onboarding) Desk.onboarding.maybeStart();
    }

    window.addEventListener('DOMContentLoaded', () => {
        boot().catch((err) => {
            console.error('[app] boot failed', err);
            document.getElementById('views').appendChild(Desk.ui.errorBox('应用启动失败：' + err.message));
        });
    });
})();
