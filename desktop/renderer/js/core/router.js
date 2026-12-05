// 页面注册与路由（hash：#/chat、#/chat?session=abc）。
//
// 页面契约（Desk.registerPage）：
//   Desk.registerPage('chat', {
//     mount(root, ctx)      首次进入时调用一次，root 是该页专属容器；ctx = { params }
//     onShow(params)        每次切到该页（含参数变化）时调用；params 为 hash 查询参数对象
//     onHide()              切走时调用（页面保持挂载，后台任务如流式对话不会被打断）
//     onDeepLink(link)      收到深链接且目标是本页时调用（link = {kind, param}）
//   })
// 页面始终保持挂载，只切换显示，因此切换页面不会丢失输入框内容与正在进行的流式输出。
(function () {
    const Desk = window.Desk;
    const PAGES = [
        { id: 'chat', title: '对话', icon: 'chat' },
        // 保留路由以兼容已有深链接，但当前版本不在主导航展示。
        { id: 'tasks', title: '任务', icon: 'tasks', hidden: true },
        // beta.10 之后新增的一级入口在主导航上打 BETA 角标。
        { id: 'cron', title: '定时任务', icon: 'clock', beta: true },
        { id: 'workspace', title: '工作空间', icon: 'folder' },
        { id: 'capabilities', title: '技能', icon: 'puzzle' },
        { id: 'experts', title: '专家团', icon: 'users' },
        { id: 'settings', title: '设置', icon: 'settings' },
        { id: 'knowledge', title: '知识库', icon: 'book' },
    ];
    const registry = new Map();
    const mounted = new Map(); // id → { root, page }
    let current = null;
    let viewsEl = null;

    Desk.PAGES = PAGES;
    // 主导航展示顺序 = ⌘1..⌘9 快捷键编号顺序，此处是唯一来源（nav 构建、快捷键列表、按键切换都用它）。
    // 规则：按 PAGES 数组顺序展示，「设置」固定锚在导航底部。
    Desk.navPages = () => {
        const list = PAGES.filter((p) => !p.hidden);
        return [...list.filter((p) => p.id !== 'settings'), ...list.filter((p) => p.id === 'settings')];
    };
    Desk.registerPage = (id, page) => { registry.set(id, page); };

    function parseHash() {
        const raw = (location.hash || '').replace(/^#\/?/, '');
        const [id, query = ''] = raw.split('?');
        const params = {};
        new URLSearchParams(query).forEach((v, k) => { params[k] = v; });
        return { id: PAGES.some((p) => p.id === id) ? id : 'chat', params };
    }

    function buildHash(id, params) {
        const q = new URLSearchParams();
        Object.entries(params || {}).forEach(([k, v]) => { if (v !== undefined && v !== null && v !== '') q.set(k, String(v)); });
        const s = q.toString();
        return `#/${id}${s ? '?' + s : ''}`;
    }

    function ensureMounted(id, params) {
        if (mounted.has(id)) return mounted.get(id);
        const root = document.createElement('section');
        root.className = 'view';
        root.dataset.page = id;
        root.hidden = true;
        viewsEl.appendChild(root);
        const page = registry.get(id);
        const entry = { root, page };
        mounted.set(id, entry);
        if (!page) {
            root.innerHTML = '<div class="empty"><div class="empty-title">页面未加载</div></div>';
            return entry;
        }
        try {
            page.mount(root, { params });
        } catch (err) {
            console.error('[router] mount failed', id, err);
            root.innerHTML = '';
            root.appendChild(Desk.ui.errorBox(`页面加载失败：${err.message}`));
        }
        return entry;
    }

    function show(id, params) {
        if (current && current !== id) {
            const prev = mounted.get(current);
            if (prev) {
                prev.root.hidden = true;
                if (prev.page && prev.page.onHide) try { prev.page.onHide(); } catch (e) { console.error(e); }
            }
        }
        const entry = ensureMounted(id, params);
        entry.root.hidden = false;
        current = id;
        Desk.currentPage = id;
        document.querySelectorAll('.nav-item').forEach((b) => {
            const active = b.dataset.page === id;
            b.classList.toggle('active', active);
            b.setAttribute('aria-current', active ? 'page' : 'false');
        });
        if (entry.page && entry.page.onShow) {
            try { entry.page.onShow(params || {}); } catch (e) { console.error('[router] onShow', id, e); }
        }
        Desk.bus.emit('page', { id, params });
    }

    /** 程序化导航：Desk.nav('chat', { session: 'abc' }) */
    Desk.nav = (id, params) => {
        const hash = buildHash(id, params);
        if (location.hash === hash) show(id, params || {});
        else location.hash = hash;
    };

    /** 深链接分发：glados://session/<id> 等 */
    Desk.handleDeepLink = (link) => {
        if (!link) return;
        const { kind, param } = link;
        let target = null;
        if (kind === 'open') target = { id: param, params: {} };
        else if (kind === 'session') target = { id: 'chat', params: { session: param } };
        else if (kind === 'approval') target = { id: 'chat', params: { approval: param } };
        else if (kind === 'task') target = { id: 'tasks', params: { task: param } };
        else if (kind === 'command' && param === 'new-chat') target = { id: 'chat', params: { new: String(Date.now()) } };
        else if (kind === 'command' && param === 'pet-settings') target = { id: 'settings', params: { tab: 'pet' } };
        if (!target) return;
        Desk.nav(target.id, target.params);
        const entry = mounted.get(target.id);
        if (entry && entry.page && entry.page.onDeepLink) {
            try { entry.page.onDeepLink(link); } catch (e) { console.error(e); }
        }
        Desk.bus.emit('deeplink', link);
    };

    Desk.router = {
        init(views) {
            viewsEl = views;
            window.addEventListener('hashchange', () => {
                const { id, params } = parseHash();
                show(id, params);
            });
            const { id, params } = parseHash();
            // 问询和审批轮询属于常驻任务，即使从其他页面深链接启动也要运行。
            if (id !== 'chat') ensureMounted('chat', {});
            show(id, params);
        },
        current: () => current,
    };
})();
