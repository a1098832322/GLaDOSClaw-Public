// 技能市场弹窗（能力页的一部分）：列出可用 SKILL、一键下载（安装/更新）、卸载、刷新同步、市场来源配置。
// 后端语义：
//   GET  /api/skill-marketplace/config            {source:'custom'|'clawhub', url}
//   GET  /api/skill-marketplace/skills[?q=]       [{id,name,version,description,author,tags,downloadUrl,status,localVersion,external}]
//   POST /api/skill-marketplace/refresh           自定义市场：服务端拉取 registry 并同步（ClawHub 模式无需）
//   POST /api/skill-marketplace/sync              本地路径 registry：前端取到数据后提交
//   POST /api/skill-marketplace/install/{name}    {downloadUrl?}
//   DELETE /api/skill-marketplace/uninstall/{name}
//   PUT  /api/skill-marketplace/config {url}      设为自定义市场并尝试同步
//   PUT  /api/config/agent {marketSelection}      切换到 ClawHub
(function () {
    const Desk = window.Desk;
    const { h, toast, modal, confirm } = Desk.ui;
    const api = Desk.api;
    const enc = encodeURIComponent;
    const C = () => Desk.cap;

    let current = null; // 已打开的市场弹窗（同一时刻只开一个）

    function friendly(e) {
        const m = (e && e.message) || '';
        if (e && e.network) return '无法连接后端服务，请稍后重试。';
        return m || '未知错误';
    }

    function openMarket() {
        if (current) return;
        const mk = { installed: new Set(), cfg: null, items: [], state: 'loading', error: '', syncError: '', q: '', cat: '', pending: new Set(), itemErr: new Map(), showCfg: false };
        const search = h('input.input', { type: 'search', placeholder: '搜索技能名称、描述、作者', 'aria-label': '搜索市场技能', autocomplete: 'off' });
        const cat = h('select.select.cap-mk-cat', { 'aria-label': '分类' }, h('option', { value: '' }, '全部分类'));
        const refreshBtn = h('button.btn', { type: 'button', id: 'capMkRefresh', title: '从市场重新同步技能列表' },
            h('span', { html: Desk.icon('refresh'), style: { display: 'inline-flex' } }), '刷新');
        const cfgBtn = h('button.btn.btn-ghost', { type: 'button', id: 'capMkCfgBtn' }, '市场设置');
        const cfgPanel = h('div.cap-mk-config', { hidden: true });
        const status = h('div.small.muted.cap-mk-status');
        const listEl = h('div.cap-mk-list');
        const body = h('div.cap-mk-body',
            h('div.cap-mk-bar', search, cat, h('span.spacer'), refreshBtn, cfgBtn),
            cfgPanel, status, listEl);
        const m = modal({
            title: '技能市场 · 一键下载 SKILL', body, wide: true, actions: [{ label: '关闭', value: false }],
            onClose: () => { current = null; },
        });
        m.el.classList.add('cap-market');
        current = m;

        const isClaw = () => mk.cfg && mk.cfg.source === 'clawhub';
        const tagsOf = (it) => (Array.isArray(it.tags) ? it.tags.filter(Boolean) : []);

        /** 统一整理列表条目：后端按 SKILL.md 里的 version 判断安装状态，包内缺 version 时会误报未安装，这里用本次会话的安装记录兜底。 */
        function normalize(items) {
            return (Array.isArray(items) ? items : []).map((it) => {
                const key = it.id || it.name;
                const status = it.status || 'not_installed';
                return { ...it, name: it.name || it.id, status: status === 'not_installed' && mk.installed.has(key) ? 'installed' : status };
            });
        }

        function paintCats() {
            const set = new Set();
            mk.items.forEach((it) => tagsOf(it).forEach((t) => set.add(t)));
            const keep = mk.cat;
            cat.replaceChildren(h('option', { value: '' }, '全部分类'), ...[...set].sort().map((t) => h('option', { value: t }, t)));
            cat.value = set.has(keep) ? keep : '';
            mk.cat = cat.value;
            cat.hidden = set.size === 0;
        }

        function paintConfig() {
            cfgPanel.hidden = !mk.showCfg;
            if (!mk.showCfg) return;
            cfgPanel.replaceChildren();
            const src = h('select.select', { id: 'capMkSource', 'aria-label': '市场来源' },
                h('option', { value: 'custom' }, '自定义 registry'), h('option', { value: 'clawhub' }, 'ClawHub 官方'));
            src.value = isClaw() ? 'clawhub' : 'custom';
            const url = h('input.input', { type: 'text', id: 'capMkUrl', placeholder: 'https://example.com/registry.json 或 /api/skill-marketplace/registry', 'aria-label': 'registry 地址' });
            url.value = (mk.cfg && mk.cfg.url) || '';
            const urlField = h('div.field', h('label', 'registry 地址'), url,
                h('div.field-hint', '返回 {"skills":[…]} 或技能数组；条目含 name、version、description、tags、downloadUrl（下载地址须与 registry 同源）。'));
            const sync = () => { urlField.hidden = src.value === 'clawhub'; };
            src.addEventListener('change', sync); sync();
            const save = h('button.btn.btn-primary.btn-sm', { type: 'button', id: 'capMkSave' }, '保存并同步');
            save.addEventListener('click', () => Desk.ui.busy(save, async () => {
                try {
                    if (src.value === 'clawhub') {
                        await api.put('/api/config/agent', { marketSelection: 'clawhub' });
                    } else {
                        const u = url.value.trim();
                        if (!u) { toast('请填写 registry 地址', 'warning'); return; }
                        await api.put('/api/skill-marketplace/config', { url: u });
                    }
                    toast('市场设置已保存', 'success');
                    mk.showCfg = false;
                    await load(true);
                } catch (e) { C().toastError('保存失败', e); }
            }));
            cfgPanel.append(h('div.field-row.cap-two', h('div.field', h('label', '市场来源'), src), urlField),
                h('div.cap-cfg-actions', save, h('button.btn.btn-ghost.btn-sm', { type: 'button', onclick: () => { mk.showCfg = false; paintConfig(); } }, '收起')));
        }

        function paintList() {
            listEl.replaceChildren();
            status.textContent = '';
            if (mk.state === 'loading') { listEl.appendChild(Desk.ui.loading('正在加载技能市场…')); return; }
            if (mk.state === 'unconfigured') {
                listEl.appendChild(Desk.ui.empty({
                    icon: 'store', title: '尚未配置技能市场',
                    desc: '填写自定义 registry 地址，或切换到 ClawHub 官方市场后即可浏览并一键下载技能。',
                    action: h('button.btn.btn-primary.btn-sm', { type: 'button', id: 'capMkGoCfg', onclick: () => { mk.showCfg = true; paintConfig(); } }, '前往配置'),
                }));
                return;
            }
            if (mk.state === 'error') {
                listEl.appendChild(Desk.ui.empty({
                    icon: 'alert', title: '技能市场暂时无法访问',
                    desc: mk.error || '请检查网络或市场地址是否正确。',
                    action: h('div.toolbar', {
                        style: { justifyContent: 'center' },
                    }, h('button.btn.btn-sm', { type: 'button', id: 'capMkRetry', onclick: () => load(true) }, '重试'),
                    h('button.btn.btn-primary.btn-sm', { type: 'button', id: 'capMkGoCfg', onclick: () => { mk.showCfg = true; paintConfig(); } }, '前往配置')),
                }));
                return;
            }
            const items = mk.items.filter((it) => C().matches(mk.q, it.name, it.id, it.description, it.author, tagsOf(it).join(' '))
                && (!mk.cat || tagsOf(it).includes(mk.cat)));
            const installed = mk.items.filter((it) => it.status !== 'not_installed').length;
            status.textContent = `${isClaw() ? 'ClawHub' : '自定义市场'} · 共 ${mk.items.length} 个技能，已安装 ${installed} 个`
                + (mk.syncError ? ` · 上次同步失败：${mk.syncError}（显示本地缓存）` : '');
            if (!items.length) {
                listEl.appendChild(Desk.ui.empty({
                    icon: mk.items.length ? 'search' : 'store',
                    title: mk.items.length ? '没有匹配的技能' : '市场里还没有技能',
                    desc: mk.items.length ? '换个关键词或分类试试。' : '点击「刷新」从市场同步，或检查市场设置。',
                }));
                return;
            }
            items.forEach((it) => listEl.appendChild(itemRow(it)));
        }

        function itemRow(it) {
            const key = it.id || it.name;
            const busy = mk.pending.has(key);
            let action;
            if (busy) {
                action = h('button.btn.btn-sm.btn-primary', { type: 'button', disabled: true, 'aria-busy': 'true' }, h('span.spinner'), it.status === 'updatable' ? '更新中…' : '安装中…');
            } else if (it.external && it.status === 'not_installed') {
                action = h('button.btn.btn-sm', { type: 'button', disabled: true, title: `该技能由 ${it.source || '第三方'} 托管，市场不提供打包下载` }, '外部来源');
            } else if (it.status === 'not_installed') {
                action = h('button.btn.btn-sm.btn-primary.cap-mk-install', { type: 'button', onclick: () => install(it) },
                    h('span', { html: Desk.icon('download'), style: { display: 'inline-flex' } }), '一键下载');
            } else if (it.status === 'updatable') {
                action = h('div.row-actions',
                    h('button.btn.btn-sm.btn-primary.cap-mk-install', { type: 'button', onclick: () => install(it, true) }, '更新'),
                    h('button.btn.btn-sm.btn-danger.cap-mk-uninstall', { type: 'button', onclick: () => uninstall(it) }, '卸载'));
            } else {
                action = h('div.row-actions', C().badge('已安装', 'success'),
                    h('button.btn.btn-sm.btn-danger.cap-mk-uninstall', { type: 'button', onclick: () => uninstall(it) }, '卸载'));
            }
            const err = mk.itemErr.get(key);
            return h('div.cap-mk-item', { dataset: { name: it.name, status: it.status } },
                h('span.cap-ico', { html: Desk.icon('wrench') }),
                h('div.row-main',
                    h('div.cap-title', h('span.row-title.ellipsis', it.name),
                        it.version ? C().badge('v' + it.version) : null,
                        it.status === 'updatable' && it.localVersion ? C().badge('本地 v' + it.localVersion, 'warning') : null,
                        it.author ? C().badge(it.author) : null,
                        tagsOf(it).slice(0, 4).map((t) => C().badge(t, 'primary'))),
                    h('div.row-sub.cap-desc', it.description || '暂无描述'),
                    err ? h('div.small.cap-error-line', err) : null),
                h('div.row-actions', action));
        }

        async function syncCustom(url) {
            if (url.startsWith('/')) {
                const data = await api.get(url);
                const skills = Array.isArray(data) ? data : (data && data.skills);
                if (!Array.isArray(skills)) throw new Error('registry 格式无效：缺少 skills 数组');
                await api.post('/api/skill-marketplace/sync', { skills });
            } else {
                await api.post('/api/skill-marketplace/refresh');
            }
        }

        let seq = 0;
        async function load(sync) {
            const token = ++seq;
            mk.state = 'loading'; mk.syncError = ''; paintList();
            try {
                mk.cfg = await api.get('/api/skill-marketplace/config');
                if (token !== seq) return;
                paintConfig();
                if (!isClaw() && !mk.cfg.url) { mk.items = []; mk.state = 'unconfigured'; paintCats(); paintList(); return; }
                if (sync && !isClaw()) {
                    try { await syncCustom(mk.cfg.url); } catch (e) { mk.syncError = friendly(e); }
                    if (token !== seq) return;
                }
                const q = isClaw() && mk.q.trim() ? '?q=' + enc(mk.q.trim()) : '';
                const items = await api.get('/api/skill-marketplace/skills' + q);
                if (token !== seq) return;
                mk.items = normalize(items);
                if (!mk.items.length && mk.syncError) {
                    mk.state = 'error';
                    mk.error = `无法从市场获取技能列表（${mk.syncError}）。请检查 registry 地址与网络。`;
                } else mk.state = 'ready';
            } catch (e) {
                if (token !== seq) return;
                mk.items = []; mk.state = 'error';
                mk.error = isClaw() ? `ClawHub 暂时无法访问（${friendly(e)}）。请检查网络后重试。` : `无法读取市场：${friendly(e)}`;
            }
            paintCats(); paintList();
        }

        async function install(it, isUpdate) {
            const key = it.id || it.name;
            if (mk.pending.has(key)) return;
            mk.pending.add(key); mk.itemErr.delete(key); paintList();
            const verb = isUpdate ? '更新' : '安装';
            try {
                const body = it.downloadUrl ? { downloadUrl: it.downloadUrl } : {};
                const r = await api.post(`/api/skill-marketplace/install/${enc(key)}`, body);
                mk.installed.add(key);
                toast((r && r.message) || `技能「${it.name}」${verb}成功`, 'success');
                C().reloadSkills();
            } catch (e) {
                mk.itemErr.set(key, `${verb}失败：${friendly(e)}`);
                toast(`${verb}失败：${friendly(e)}`, 'error', 5000);
            } finally {
                mk.pending.delete(key);
            }
            await refreshItems();
        }

        async function uninstall(it) {
            const key = it.id || it.name;
            if (!await confirm({ title: '卸载技能', message: `确定卸载技能「${it.name}」吗？将删除其本地目录。`, confirmLabel: '卸载', danger: true })) return;
            mk.pending.add(key); mk.itemErr.delete(key); paintList();
            try {
                const r = await api.del(`/api/skill-marketplace/uninstall/${enc(key)}`);
                mk.installed.delete(key);
                toast((r && r.message) || `技能「${it.name}」已卸载`, 'success');
                C().reloadSkills();
            } catch (e) {
                mk.itemErr.set(key, `卸载失败：${friendly(e)}`);
                toast(`卸载失败：${friendly(e)}`, 'error', 5000);
            } finally { mk.pending.delete(key); }
            // 自定义市场：后端卸载会一并移除服务端缓存的 registry 条目，只读列表会让该技能整条消失；
            // 这里重新同步 registry，使已卸载技能回到「未安装」可再次下载，而非从市场列表中删除。
            await load(true);
        }

        /** 只重新读取列表（不重新同步），保留已有 UI 状态。 */
        async function refreshItems() {
            try {
                const q = isClaw() && mk.q.trim() ? '?q=' + enc(mk.q.trim()) : '';
                const items = await api.get('/api/skill-marketplace/skills' + q);
                mk.items = normalize(items);
                mk.state = 'ready';
            } catch (e) { /* 保留旧列表 */ }
            paintCats(); paintList();
        }

        let timer;
        search.addEventListener('input', () => {
            mk.q = search.value;
            paintList();
            if (isClaw()) { clearTimeout(timer); timer = setTimeout(refreshItems, 300); }
        });
        cat.addEventListener('change', () => { mk.cat = cat.value; paintList(); });
        refreshBtn.addEventListener('click', () => Desk.ui.busy(refreshBtn, async () => {
            await load(true);
            if (mk.state === 'ready') toast('技能列表已刷新', 'success');
            else if (mk.state === 'error') toast('刷新失败：市场暂时无法访问', 'warning');
        }));
        cfgBtn.addEventListener('click', () => { mk.showCfg = !mk.showCfg; paintConfig(); });
        paintList();
        load(true);
    }

    Desk.cap = Object.assign(Desk.cap || {}, { openMarket });
})();
