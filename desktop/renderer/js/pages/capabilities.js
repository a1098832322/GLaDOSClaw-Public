// 能力页：技能 / 插件 / MCP / 能力包四个二级 Tab + 技能市场（市场弹窗见 capabilities-market.js）。
// 只做后端真实支持的能力：
//   技能   GET/PUT/DELETE /api/skills[/{name}]（仅工作空间技能可编辑/删除；后端无启停）
//   插件   /api/plugins（启用/禁用/重载/删除/扫描；市场安装仅 ClawHub 模式）
//   MCP    /api/mcp（总开关、服务器增删改与启停、/{name}/test 连通性与工具列表）
// 对外：Desk.cap = { reloadSkills, reloadPlugins, toastError, NAME_RE }，供市场模块回调。
(function () {
    const Desk = window.Desk;
    const { h, toast, modal, confirm } = Desk.ui;
    const api = Desk.api;

    const TABS = [
        { id: 'skills', title: '技能', icon: 'wrench', search: '搜索技能名称或描述', empty: '还没有技能', emptyDesc: '新建一个技能，或到技能市场一键下载。' },
        { id: 'plugins', title: '插件', icon: 'puzzle', search: '搜索插件', empty: '还没有插件', emptyDesc: '安装插件，或把插件放入工作空间 plugins 目录后扫描。' },
        { id: 'mcp', title: 'MCP', icon: 'terminal', search: '搜索 MCP 服务器', empty: '还没有 MCP 服务器', emptyDesc: '添加 MCP 服务器后，外部工具会出现在这里。' },
        { id: 'packs', title: '能力包', icon: 'puzzle', search: '搜索能力包', empty: '还没有能力包', emptyDesc: '能力包将按任务推荐，也可在对话的角色菜单中启用。', beta: true },
    ];
    const NAME_RE = /^[A-Za-z0-9_\-一-鿿]{1,128}$/;
    const SRC_LABEL = { workspace: '工作空间', global: '全局', builtin: '内置' };
    const PLUGIN_STATE = {
        enabled: ['已启用', 'success'], disabled: ['已禁用', ''], error: ['错误', 'error'],
        loaded: ['已加载', ''], validated: ['已校验', ''], discovered: ['已发现', ''],
    };

    const S = {
        tab: 'skills',
        q: { skills: '', plugins: '', mcp: '', packs: '' },
        data: { skills: null, plugins: null, mcp: null, packs: null },
        packSelection: new Set(), packSelectedId: '', packView: 'overview', packDraft: null,
        packPreview: null, packPreviewEpoch: 0,
        err: { skills: null, plugins: null, mcp: null, packs: null },
        seq: { skills: 0, plugins: 0, mcp: 0, packs: 0 },
        mcpStatus: new Map(), // name → {state:'busy'|'ok'|'fail', tools, info, error}
        busy: new Set(),
        importing: false,
        nodeAvailable: true,
    };
    let els = {};
    let marketOpenParam = false;

    // ---------- 工具 ----------
    function errMsg(e) { return (e && e.message) || '操作失败'; }
    function toastError(prefix, e) { toast(prefix ? `${prefix}：${errMsg(e)}` : errMsg(e), 'error', 5000); }
    const enc = encodeURIComponent;

    function matches(q, ...fields) {
        const s = q.trim().toLowerCase();
        if (!s) return true;
        return fields.some((f) => String(f || '').toLowerCase().includes(s));
    }

    function switchEl({ checked, label, disabled, onChange }) {
        const input = h('input', { type: 'checkbox', checked: checked ? true : null, disabled: disabled ? true : null, 'aria-label': label });
        input.checked = !!checked;
        input.addEventListener('change', () => onChange(input.checked, input));
        return h('label.switch', { title: label }, input, h('span.track'));
    }

    function iconBtn(icon, title, onclick, extra = '') {
        return h('button.btn.btn-ghost.btn-icon.btn-sm', { type: 'button', title, 'aria-label': title, html: Desk.icon(icon), onclick, class: extra });
    }
    function textBtn(label, onclick, kind = '', icon = null) {
        return h('button.btn.btn-sm', { type: 'button', class: kind, onclick }, icon ? h('span', { html: Desk.icon(icon), style: { display: 'inline-flex' } }) : null, label);
    }

    // ---------- 加载 ----------
    async function load(tab, silent) {
        const token = ++S.seq[tab];
        if (!silent && !S.data[tab]) { S.err[tab] = null; render(); }
        try {
            if (tab === 'skills') {
                const r = await api.get('/api/skills');
                if (token !== S.seq[tab]) return;
                S.data.skills = Array.isArray(r) ? r : [];
            } else if (tab === 'plugins') {
                const r = await api.get('/api/plugins');
                if (token !== S.seq[tab]) return;
                S.data.plugins = (r && r.plugins) || [];
                S.nodeAvailable = !r || r.nodeAvailable !== false;
            } else if (tab === 'packs') {
                const r = await api.get('/api/capability-packs');
                if (token !== S.seq[tab]) return;
                S.data.packs = { packs: (r && r.packs) || [], defaults: (r && r.defaults) || [] };
            } else {
                const r = await api.get('/api/mcp');
                if (token !== S.seq[tab]) return;
                S.data.mcp = { enabled: !!r && r.enabled === true, servers: (r && r.servers) || [] };
            }
            S.err[tab] = null;
        } catch (e) {
            if (token !== S.seq[tab]) return;
            S.err[tab] = errMsg(e);
        }
        render();
    }
    const reloadSkills = () => load('skills', true);
    const reloadPlugins = () => load('plugins', true);

    // ---------- 渲染骨架 ----------
    function mount(root) {
        const tabsEl = h('div.tabs', { role: 'tablist', 'aria-label': '能力类别' });
        TABS.forEach((t) => tabsEl.appendChild((() => {
            const btn = h('button.tab', {
                type: 'button', role: 'tab', dataset: { tab: t.id }, 'aria-selected': 'false', onclick: () => setTab(t.id),
            }, t.title);
            // 能力包是 beta.10 之后新增的菜单，Tab 上挂 BETA 标记。
            if (t.beta) Desk.ui.markBeta(btn, { title: `「${t.title}」为测试版功能` });
            return btn;
        })()));
        const search = h('input.input.cap-search', { type: 'search', placeholder: TABS[0].search, 'aria-label': '搜索', autocomplete: 'off' });
        search.addEventListener('input', () => { S.q[S.tab] = search.value; render(); });
        const marketBtn = h('button.btn', { type: 'button', id: 'capMarketBtn', onclick: () => S.tab === 'plugins' ? addPlugin() : openMarket() },
            h('span', { html: Desk.icon('store'), style: { display: 'inline-flex' } }), h('span.cap-market-label', '技能市场'));
        const importBtn = h('button.btn', { type: 'button', id: 'capImportBtn', title: '导入本地 .zip 技能包', onclick: () => importSkillPackage() },
            h('span', { html: Desk.icon('upload'), style: { display: 'inline-flex' } }), h('span', '导入技能包'));
        const addBtn = h('button.btn.btn-primary', { type: 'button', id: 'capAddBtn', onclick: () => onAdd() },
            h('span', { html: Desk.icon('plus'), style: { display: 'inline-flex' } }), h('span.cap-add-label', '添加能力'));
        const toolbar = h('div.cap-toolbar');
        const list = h('div.cap-list');
        const body = h('div.page-body.cap-body', toolbar, list);
        root.appendChild(h('div.page.cap-page',
            h('div.page-header.cap-header', h('h1', '技能'), tabsEl, search, marketBtn, importBtn, addBtn),
            body));
        els = { root, tabsEl, search, marketBtn, importBtn, addBtn, toolbar, list, body };
        render();
    }

    function setTab(id, opts = {}) {
        if (!TABS.some((t) => t.id === id)) return;
        S.tab = id;
        els.search.value = S.q[id];
        if (!opts.noLoad) load(id, !!S.data[id]);
        render();
    }

    function render() {
        if (!els.list) return;
        const tab = TABS.find((t) => t.id === S.tab);
        els.tabsEl.querySelectorAll('.tab').forEach((b) => b.setAttribute('aria-selected', String(b.dataset.tab === S.tab)));
        els.search.placeholder = tab.search;
        els.marketBtn.hidden = S.tab === 'mcp' || S.tab === 'packs';
        els.marketBtn.querySelector('.cap-market-label').textContent = S.tab === 'plugins' ? '插件市场' : '技能市场';
        els.marketBtn.title = S.tab === 'plugins' ? '浏览 ClawHub 插件市场' : '浏览并一键下载 SKILL';
        els.addBtn.hidden = S.tab === 'plugins' || S.tab === 'packs';
        els.importBtn.hidden = S.tab !== 'skills';
        els.addBtn.querySelector('.cap-add-label').textContent = { skills: '新建技能', plugins: '安装插件', mcp: '添加 MCP' }[S.tab];
        const top = els.body.scrollTop;
        els.toolbar.replaceChildren();
        els.list.replaceChildren();
        const data = S.data[S.tab];
        if (S.err[S.tab]) {
            els.list.appendChild(errorState(S.err[S.tab], S.tab, () => load(S.tab)));
            return;
        }
        if (!data) {
            els.list.appendChild(S.err[S.tab]
                ? errorState(S.err[S.tab], S.tab, () => load(S.tab))
                : Desk.ui.loading('加载中…'));
            return;
        }
        if (S.tab === 'skills') renderSkills(data);
        else if (S.tab === 'plugins') renderPlugins(data);
        else if (S.tab === 'packs') renderPacks(data);
        else renderMcp(data);
        els.body.scrollTop = top;
    }

    function errorState(message, tab, retry) {
        return h('div.cap-error',
            h('div.error-box', { role: 'alert' },
                h('strong', { skills: '技能', plugins: '插件', packs: '能力包列表', mcp: 'MCP 服务' }[tab] + '读取失败'),
                h('details.cap-error-details', h('summary', '技术详情'), h('code', message))),
            h('button.btn.btn-sm', { type: 'button', onclick: retry }, '重试'),
            h('button.btn.btn-sm.btn-ghost', { type: 'button', onclick: () => Desk.nav('settings', { tab: 'about', subtab: 'logs' }) }, '打开日志'));
    }

    function summary(text, ...right) {
        els.toolbar.appendChild(h('span.small.muted.cap-summary', text));
        els.toolbar.appendChild(h('span.spacer'));
        right.forEach((r) => r && els.toolbar.appendChild(r));
    }

    function emptyOrFiltered(tab, total) {
        if (total === 0) {
            return Desk.ui.empty({ icon: tab.icon, title: tab.empty, desc: tab.emptyDesc });
        }
        return Desk.ui.empty({ icon: 'search', title: '没有匹配的结果', desc: '换个关键词试试。' });
    }

    function card({ icon, title, badges, desc, meta, extra, actions, dataset }) {
        return h('div.row.cap-card', { dataset },
            h('span.cap-ico', { html: Desk.icon(icon) }),
            h('div.row-main',
                h('div.cap-title', h('span.row-title.ellipsis', title), badges),
                desc ? h('div.row-sub.cap-desc', desc) : null,
                meta ? h('div.micro.faint.cap-meta', meta) : null,
                extra),
            h('div.row-actions', actions));
    }
    const badge = (text, kind = '', title) => h('span.badge', { class: kind, title }, text);

    // ---------- 技能 ----------
    function renderSkills(all) {
        const list = all.filter((s) => matches(S.q.skills, s.name, s.description, SRC_LABEL[s.source]));
        summary(`${all.length} 个技能 · ${all.filter((s) => s.source === 'workspace').length} 个来自工作空间`,
            textBtn('刷新', () => load('skills', true), 'btn-ghost', 'refresh'));
        if (!list.length) { els.list.appendChild(emptyOrFiltered(TABS[0], all.length)); return; }
        list.forEach((s) => {
            const own = s.source === 'workspace';
            const actions = [textBtn('详情', () => showSkill(s))];
            if (own) {
                actions.push(iconBtn('edit', '编辑 SKILL.md', () => editSkill(s.name), 'cap-edit'));
                actions.push(iconBtn('trash', '删除技能', () => deleteSkill(s.name), 'cap-del'));
            }
            els.list.appendChild(card({
                icon: 'wrench', title: s.name, dataset: { kind: 'skill', name: s.name },
                badges: badge(SRC_LABEL[s.source] || s.source || '—', own ? 'primary' : ''),
                desc: s.description || '暂无描述', actions,
            }));
        });
    }

    function skillTemplate(name, desc) {
        return `---\nname: ${name || 'my-skill'}\ndescription: ${desc || '一句话说明这个技能做什么、何时使用'}\n---\n\n# ${name || 'my-skill'}\n\n## 何时使用\n\n- 当用户需要……时使用本技能\n\n## 步骤\n\n1. ……\n2. ……\n`;
    }

    /** SKILL.md 编辑器：编辑 / 预览切换，等宽 textarea。 */
    function skillEditor(initial, onChange) {
        const ta = h('textarea.textarea.cap-mono', { spellcheck: 'false', rows: 16, 'aria-label': 'SKILL.md 内容' });
        ta.value = initial || '';
        const preview = h('div.md.cap-preview', { hidden: true });
        const tabs = h('div.tabs');
        const bEdit = h('button.tab', { type: 'button', 'aria-selected': 'true' }, '编辑');
        const bPrev = h('button.tab', { type: 'button', 'aria-selected': 'false' }, '预览');
        const show = (mode) => {
            const p = mode === 'preview';
            bEdit.setAttribute('aria-selected', String(!p));
            bPrev.setAttribute('aria-selected', String(p));
            ta.hidden = p; preview.hidden = !p;
            if (p) Desk.md.mount(preview, ta.value || '*（空）*');
        };
        bEdit.onclick = () => show('edit');
        bPrev.onclick = () => show('preview');
        tabs.append(bEdit, bPrev);
        ta.addEventListener('input', () => onChange && onChange(ta.value));
        return { el: h('div.cap-editor', tabs, ta, preview), ta, value: () => ta.value, set: (v) => { ta.value = v; } };
    }

    function addSkill() {
        const name = h('input.input', { type: 'text', placeholder: '例如 weekly-report（字母/数字/下划线/连字符/中文）', maxlength: '128', 'aria-label': '技能名称' });
        const desc = h('input.input', { type: 'text', placeholder: '一句话说明用途，模型据此决定何时调用', 'aria-label': '技能描述' });
        let touched = false;
        const editor = skillEditor(skillTemplate('', ''), () => { touched = true; });
        const regen = () => { if (!touched) editor.set(skillTemplate(name.value.trim(), desc.value.trim())); };
        name.addEventListener('input', regen);
        desc.addEventListener('input', regen);
        const hint = h('div.field-hint', '已按名称与描述生成 SKILL.md 模板，可直接修改；保存后立即对对话生效。');
        const body = h('div.cap-form',
            h('div.field-row.cap-two',
                h('div.field', h('label', '名称'), name),
                h('div.field', h('label', '描述'), desc)),
            h('div.field', h('label', 'SKILL.md'), editor.el, hint));
        modal({
            title: '新建技能', body, wide: true, dismissible: false,
            actions: [
                { label: '取消', value: false },
                {
                    label: '创建', kind: 'primary', keepOpen: true, onClick: async (close) => {
                        const n = name.value.trim();
                        if (!NAME_RE.test(n)) { toast('名称需为 1-128 位字母、数字、下划线、连字符或中文', 'warning'); name.focus(); return; }
                        if ((S.data.skills || []).some((s) => s.name === n)) { toast(`已存在同名技能「${n}」`, 'warning'); name.focus(); return; }
                        try {
                            await api.put(`/api/skills/${enc(n)}`, { content: editor.value() });
                            close();
                            toast(`技能「${n}」已创建`, 'success');
                            S.q.skills = ''; els.search.value = '';
                            setTab('skills', { noLoad: true });
                            await reloadSkills();
                        } catch (e) { toastError('创建失败', e); }
                    },
                },
            ],
        });
        setTimeout(() => name.focus(), 30);
    }

    async function editSkill(name) {
        let content;
        try { content = (await api.get(`/api/skills/${enc(name)}`)).content || ''; } catch (e) { toastError('读取技能失败', e); return; }
        const editor = skillEditor(content);
        const save = async (close) => {
            try {
                await api.put(`/api/skills/${enc(name)}`, { content: editor.value() });
                close();
                toast(`技能「${name}」已保存`, 'success');
                await reloadSkills();
            } catch (e) { toastError('保存失败', e); }
        };
        let closeFn = null;
        editor.ta.addEventListener('keydown', (ev) => {
            if ((ev.metaKey || ev.ctrlKey) && ev.key.toLowerCase() === 's') { ev.preventDefault(); if (closeFn) save(closeFn); }
        });
        const m = modal({
            title: `编辑技能：${name}`, wide: true, dismissible: false,
            body: h('div.cap-form', editor.el, h('div.field-hint', '保存快捷键 ⌘/Ctrl + S。仅工作空间技能可编辑。')),
            actions: [
                { label: '取消', value: false },
                { label: '保存', kind: 'primary', keepOpen: true, onClick: (close) => save(close) },
            ],
        });
        closeFn = m.close;
    }

    async function showSkill(s) {
        let content;
        try { content = (await api.get(`/api/skills/${enc(s.name)}`)).content || ''; } catch (e) { toastError('读取技能失败', e); return; }
        const view = h('div.md.cap-preview');
        const raw = h('pre.cap-raw', content);
        raw.hidden = true;
        Desk.md.mount(view, content);
        const bRender = h('button.tab', { type: 'button', 'aria-selected': 'true' }, '渲染');
        const bRaw = h('button.tab', { type: 'button', 'aria-selected': 'false' }, '源码');
        const sw = (rawMode) => {
            bRender.setAttribute('aria-selected', String(!rawMode)); bRaw.setAttribute('aria-selected', String(rawMode));
            view.hidden = rawMode; raw.hidden = !rawMode;
        };
        bRender.onclick = () => sw(false); bRaw.onclick = () => sw(true);
        const actions = [{ label: '关闭', value: false }];
        if (s.source === 'workspace') actions.unshift({ label: '编辑', onClick: (close) => { close(); editSkill(s.name); }, keepOpen: true });
        modal({
            title: `技能：${s.name}`, wide: true, actions,
            body: h('div.cap-form',
                h('div.cap-detail-meta', badge(SRC_LABEL[s.source] || s.source || '—', s.source === 'workspace' ? 'primary' : ''),
                    h('span.micro.faint.mono.ellipsis', { title: s.path || '' }, s.path || ''),
                    s.path ? h('button.btn.btn-ghost.btn-icon.btn-sm', {
                        type: 'button', title: '在系统文件管理器中显示', 'aria-label': '在系统文件管理器中显示',
                        html: Desk.icon('folder'), onclick: () => Desk.files.reveal(s.path),
                    }) : null),
                h('div.tabs', bRender, bRaw), view, raw),
        });
    }

    async function deleteSkill(name) {
        if (!await confirm({ title: '删除技能', message: `确定删除工作空间技能「${name}」吗？此操作不可恢复。`, confirmLabel: '删除', danger: true })) return;
        try {
            await api.del(`/api/skills/${enc(name)}`);
            toast(`技能「${name}」已删除`, 'success');
        } catch (e) { toastError('删除失败', e); }
        await reloadSkills();
    }

    // ---------- 导入技能包 ----------
    // 后端会解压到临时目录、递归找出所有含 SKILL.md 的技能根目录，再按
    // 「目录名或 frontmatter name」写入工作空间 skills/；前端只负责选包、预览与确认冲突策略。
    const MAX_IMPORT_BYTES = 60 * 1024 * 1024;

    function humanSize(bytes) {
        if (typeof bytes !== 'number' || bytes < 0) return '';
        if (bytes < 1024) return `${bytes} B`;
        if (bytes < 1024 * 1024) return `${(bytes / 1024).toFixed(1)} KB`;
        return `${(bytes / 1024 / 1024).toFixed(1)} MB`;
    }

    /** 选择本地 .zip：优先走主进程原生对话框，纯浏览器调试退化为 input[type=file]。 */
    function pickZipFile() {
        const filters = [{ name: '技能包', extensions: ['zip'] }];
        if (window.glaDOS && window.glaDOS.pickFiles) {
            return window.glaDOS.pickFiles({ multiple: false, filters }).then((r) => {
                if (!r || r.ok === false) {
                    if (r && r.error) toast(r.error, 'error', 5000);
                    return null;
                }
                const file = (r.files || [])[0];
                if (!file) return null;
                if (file.error) { toast(`${file.name}：${file.error}`, 'warning', 5000); return null; }
                return { name: file.name, size: file.size || (file.bytes ? file.bytes.length : 0), bytes: file.bytes };
            });
        }
        return new Promise((resolve) => {
            const input = h('input', { type: 'file', accept: '.zip,application/zip', style: { display: 'none' } });
            input.addEventListener('change', async () => {
                const file = input.files && input.files[0];
                input.remove();
                if (!file) return resolve(null);
                if (file.size > MAX_IMPORT_BYTES) { toast('技能包超过 60MB，请拆分后再导入', 'warning', 5000); return resolve(null); }
                resolve({ name: file.name, size: file.size, bytes: new Uint8Array(await file.arrayBuffer()) });
            });
            document.body.appendChild(input);
            input.click();
        });
    }

    /** 分块转 Base64，避免 String.fromCharCode 一次展开超大数组导致栈溢出。 */
    function toBase64(bytes) {
        const view = bytes instanceof Uint8Array ? bytes : new Uint8Array(bytes);
        const CHUNK = 0x8000;
        let binary = '';
        for (let offset = 0; offset < view.length; offset += CHUNK) {
            binary += String.fromCharCode.apply(null, view.subarray(offset, offset + CHUNK));
        }
        return btoa(binary);
    }

    async function importSkillPackage() {
        if (S.importing) return;
        const picked = await pickZipFile();
        if (!picked) return;
        if (!picked.bytes || !picked.bytes.length) { toast('读取技能包失败：文件为空或无法读取', 'error', 5000); return; }
        if (picked.size > MAX_IMPORT_BYTES) { toast('技能包超过 60MB，请拆分后再导入', 'warning', 5000); return; }
        S.importing = true;
        els.importBtn.disabled = true;
        const tip = toast(`正在解析「${picked.name}」…`, 'info', 60000);
        try {
            const data = toBase64(picked.bytes);
            const preview = await api.post('/api/skills/import', { filename: picked.name, data, dryRun: true });
            tip.remove();
            const skills = (preview && Array.isArray(preview.skills)) ? preview.skills : [];
            if (!skills.length) { toast('技能包里没有识别到技能，请确认包内含 <技能名>/SKILL.md', 'warning', 6000); return; }
            openImportPreview(picked, data, preview);
        } catch (e) {
            tip.remove();
            toastError('解析技能包失败', e);
        } finally {
            S.importing = false;
            els.importBtn.disabled = false;
        }
    }

    function openImportPreview(picked, data, preview) {
        const skills = preview.skills;
        const conflicts = skills.filter((s) => s.conflict);
        const policy = h('select.select', { 'aria-label': '同名技能处理方式' },
            h('option', { value: 'rename' }, '保留两者（新技能加 -2 后缀）'),
            h('option', { value: 'overwrite' }, '覆盖已有技能'),
            h('option', { value: 'skip' }, '跳过同名技能'));
        const items = skills.map((s) => h('div.cap-import-item', { dataset: { skill: s.name } },
            h('div.row-main',
                h('div.cap-title', h('span.row-title.ellipsis', s.name),
                    s.conflict ? badge('同名已存在', 'warning') : badge('新增', 'success'),
                    s.files ? badge(`${s.files} 个文件`) : null),
                h('div.row-sub.cap-desc', s.description || 'SKILL.md 未写描述，模型可能难以判断何时使用'),
                h('div.micro.faint.cap-import-src',
                    s.source && s.source !== '.' ? `包内路径 ${s.source}` : '位于包根目录',
                    s.note ? ` · ${s.note}` : ''))));
        const body = h('div.cap-form',
            h('div.cap-import-head',
                h('span.small.muted', `${picked.name} · ${humanSize(picked.size)} · 识别到 ${skills.length} 个技能`)),
            conflicts.length ? h('div.field', h('label', '同名技能处理'),
                policy,
                h('div.field-hint', `已存在 ${conflicts.length} 个同名技能：${conflicts.map((s) => s.name).join('、')}。`
                    + '默认保留已有技能，避免覆盖你改过的内容；选择覆盖后旧目录会被整体替换。')) : null,
            h('div.cap-import-list', items),
            h('div.field-hint', '导入后写入工作空间 skills 目录：每个技能一个文件夹，保留 SKILL.md 及其 scripts/、references/ 等附属文件，立即对对话生效。'));
        modal({
            title: '导入技能包', body, wide: true, dismissible: false,
            actions: [
                { label: '取消', value: false },
                {
                    label: '导入', kind: 'primary', keepOpen: true, onClick: async (close) => {
                        try {
                            const r = await api.post('/api/skills/import',
                                { filename: picked.name, data, dryRun: false, policy: policy.value });
                            const installed = (r && r.installed) || [];
                            close();
                            if (!installed.length) {
                                toast('没有导入技能：同名技能已跳过', 'warning', 5000);
                            } else {
                                const names = installed.map((i) => i.name);
                                toast(`已导入 ${names.length} 个技能：${names.slice(0, 3).join('、')}${names.length > 3 ? ' 等' : ''}`, 'success', 5000);
                                const replaced = installed.filter((i) => i.replaced).length;
                                if (replaced) toast(`${replaced} 个同名技能已被覆盖`, 'info', 4000);
                            }
                            if (((r && r.warnings) || []).length) toast(r.warnings.join('；'), 'info', 6000);
                            S.q.skills = ''; els.search.value = '';
                            setTab('skills', { noLoad: true });
                            await reloadSkills();
                        } catch (e) { toastError('导入失败', e); }
                    },
                },
            ],
        });
    }

    // ---------- 插件 ----------
    function renderPlugins(all) {
        const list = all.filter((p) => matches(S.q.plugins, p.id, p.name, p.description, p.type));
        const active = all.filter((p) => p.active).length;
        summary(`${all.length} 个插件 · ${active} 已启用`, textBtn('扫描插件目录', scanPlugins, 'btn-ghost', 'refresh'));
        if (!S.nodeAvailable) {
            els.list.appendChild(h('div.notice.warning.cap-node-warn', { role: 'alert' },
                '未检测到 Node.js（需 ≥ 22 且 node 在 PATH 中）。插件依赖 Node.js 运行，安装 Node 后才能启用。'));
        }
        if (!list.length) { els.list.appendChild(emptyOrFiltered(TABS[1], all.length)); return; }
        list.forEach((p) => {
            const [stateText, stateKind] = PLUGIN_STATE[p.state] || [p.state || '未知', ''];
            const busy = S.busy.has('plugin:' + p.id);
            const actions = [];
            if (p.active || p.state === 'error') actions.push(textBtn(p.active ? '重载' : '重试', () => pluginAction(p, 'reload'), '', 'refresh'));
            actions.push(iconBtn('trash', '删除插件', () => deletePlugin(p), 'cap-del'));
            actions.push(switchEl({
                checked: p.active, label: p.active ? '禁用插件' : '启用插件', disabled: busy,
                onChange: (on, input) => { input.disabled = true; pluginAction(p, on ? 'enable' : 'disable'); },
            }));
            els.list.appendChild(card({
                icon: 'puzzle', title: p.name || p.id, dataset: { kind: 'plugin', id: p.id, name: p.id },
                badges: [badge(stateText, stateKind), p.version ? badge('v' + p.version) : null, p.type ? badge(p.type) : null, p.bridged ? badge('Node.js') : null],
                desc: p.description || '暂无描述',
                extra: p.error ? h('div.small.cap-error-line', p.error) : null,
                actions,
            }));
        });
    }

    async function pluginAction(p, action) {
        const key = 'plugin:' + p.id;
        if (S.busy.has(key)) return;
        S.busy.add(key);
        render();
        const ok = { enable: '插件已启用', disable: '插件已禁用', reload: '插件已重载' }[action];
        try {
            const method = action === 'reload' ? 'post' : 'put';
            const r = await api[method](`/api/plugins/${enc(p.id)}/${action}`);
            toast((r && r.message) || ok, 'success');
        } catch (e) {
            toast(e.status === 409 ? (errMsg(e)) : `操作失败：${errMsg(e)}`, e.status === 409 ? 'warning' : 'error', 5000);
        } finally {
            S.busy.delete(key);
        }
        await reloadPlugins();
    }

    async function deletePlugin(p) {
        if (!await confirm({ title: '删除插件', message: `确定删除插件「${p.name || p.id}」吗？将停止插件并删除整个插件目录（含依赖），不可恢复。`, confirmLabel: '删除', danger: true })) return;
        const key = 'plugin:' + p.id;
        S.busy.add(key); render();
        try {
            const r = await api.del(`/api/plugins/${enc(p.id)}`);
            toast((r && r.message) || '插件已删除', 'success');
        } catch (e) { toastError('删除失败', e); } finally { S.busy.delete(key); }
        await reloadPlugins();
    }

    async function scanPlugins() {
        try {
            const r = await api.post('/api/plugins/scan');
            toast(`扫描完成：发现 ${r.newCount || 0} 个新插件`, 'success');
        } catch (e) { toastError('扫描失败', e); }
        await reloadPlugins();
    }

    /** 安装插件：ClawHub 模式列出市场并 SSE 安装；其它模式提示放入目录后扫描。 */
    async function addPlugin() {
        let source = 'custom';
        try { source = (await api.get('/api/skill-marketplace/config')).source; } catch (e) { toastError('读取市场配置失败', e); return; }
        if (source !== 'clawhub') {
            modal({
                title: '插件市场',
                body: h('div.cap-form',
                    h('p.muted', '当前技能市场不是 ClawHub，没有在线插件源。'),
                    h('p.muted', '把插件目录（含 openclaw.plugin.json）放入工作空间的 plugins 文件夹，然后点击「扫描」即可发现；安装后默认不启用。')),
                actions: [
                    { label: '关闭', value: false },
                    { label: '扫描插件目录', onClick: () => scanPlugins() },
                    { label: '设置市场来源', kind: 'primary', onClick: () => openMarket() },
                ],
            });
            return;
        }
        const state = { items: null, q: '', busy: null, progress: 0, msg: '' };
        const search = h('input.input', { type: 'search', placeholder: '搜索 ClawHub 插件', 'aria-label': '搜索插件市场' });
        const listEl = h('div.cap-mk-list');
        const prog = h('div.cap-progress', { hidden: true }, h('div.small.muted.cap-prog-text'), h('div.cap-prog-track', h('div.cap-prog-fill')));
        const refresh = h('button.btn', { type: 'button', onclick: () => fetchItems() }, h('span', { html: Desk.icon('refresh') }), '刷新');
        const body = h('div.cap-mk-body', h('div.cap-mk-bar', search, refresh), prog, listEl);
        const m = modal({ title: '插件市场（ClawHub）', body, wide: true, actions: [{ label: '关闭', value: false }] });
        m.el.classList.add('cap-market');
        const paint = () => {
            listEl.replaceChildren();
            if (state.items === null) { listEl.appendChild(Desk.ui.loading('正在加载插件市场…')); return; }
            if (state.items.error) { listEl.appendChild(Desk.ui.empty({ icon: 'alert', title: '插件市场暂时无法访问', desc: state.items.error })); return; }
            const items = state.items.filter((it) => matches(state.q, it.id, it.name, it.description, it.author, ...(it.tags || [])));
            if (!items.length) { listEl.appendChild(Desk.ui.empty({ icon: 'search', title: '没有可显示的插件' })); return; }
            items.forEach((it) => {
                const act = it.installed ? badge(it.localVersion === it.version ? '已安装' : '本地版本不同', it.localVersion === it.version ? 'success' : '')
                    : it.external ? h('button.btn.btn-sm', { type: 'button', disabled: true, title: '第三方托管，不提供打包下载' }, '外部来源')
                        : h('button.btn.btn-sm.btn-primary', { type: 'button', disabled: !!state.busy, onclick: () => install(it) }, state.busy === it.id ? '安装中…' : '安装');
                listEl.appendChild(h('div.cap-mk-item', { dataset: { id: it.id } },
                    h('div.row-main', h('div.cap-title', h('span.row-title.ellipsis', it.name || it.id),
                        it.version ? badge('v' + it.version) : null, it.author ? badge(it.author) : null),
                    h('div.row-sub.cap-desc', it.description || '暂无描述'),
                    it.installed ? h('div.row-sub', `本地版本：${it.localVersion || '未知'}`) : null),
                    h('div.row-actions', act)));
            });
        };
        let requestSeq = 0;
        const fetchItems = async () => {
            const seq = ++requestSeq;
            try {
                const items = await api.get('/api/plugins/marketplace' + (state.q ? '?q=' + enc(state.q) : ''));
                if (seq !== requestSeq) return;
                state.items = Array.isArray(items) ? items : [];
            } catch (e) { if (seq !== requestSeq) return; state.items = { error: errMsg(e) }; }
            paint();
        };
        const install = async (it) => {
            if (state.busy || !await confirm({ title: '安装插件', message: `确定安装插件「${it.name || it.id}」吗？安装后不会自动启用。`, confirmLabel: '安装' })) return;
            if (state.busy) return;
            state.busy = it.id; paint();
            prog.hidden = false;
            const setProg = (pct, text) => {
                prog.querySelector('.cap-prog-text').textContent = text;
                prog.querySelector('.cap-prog-fill').style.width = Math.max(0, Math.min(100, pct)) + '%';
            };
            setProg(0, '准备安装插件…');
            try {
                const res = await api.fetch(`/api/plugins/marketplace/install-stream/${enc(it.id)}`, { method: 'POST' });
                if (!res.ok) throw new Error(`安装请求失败（HTTP ${res.status}）`);
                let done = false;
                for await (const ev of api.sse(res)) {
                    if (ev.data === '[DONE]') continue;
                    const d = ev.json();
                    if (!d) continue;
                    if (d.type === 'error') throw new Error(d.message || '安装失败');
                    setProg(d.progress || 0, d.message || '正在安装插件…');
                    if (d.type === 'complete') done = true;
                }
                if (!done) throw new Error('安装进度流未正常结束');
                toast('插件安装成功，请在插件列表中启用', 'success');
                await reloadPlugins();
                await fetchItems();
            } catch (e) { toastError('插件安装失败', e); } finally {
                state.busy = null; prog.hidden = true; paint();
            }
        };
        let timer;
        search.addEventListener('input', () => { clearTimeout(timer); timer = setTimeout(() => { state.q = search.value.trim(); fetchItems(); }, 300); });
        paint();
        fetchItems();
    }

    // ---------- 能力包 ----------
    const PACK_SOURCE = { builtin: '内置', local: '本地', workspace: '工作空间', global: '全局' };
    const packById = (id) => ((S.data.packs && S.data.packs.packs) || []).find((p) => p.id === id) || null;
    function packMissing(pack) {
        return pack && pack.availability && Array.isArray(pack.availability.missing) ? pack.availability.missing : [];
    }
    const isLocalPack = (p) => p && (p.source === 'local' || p.source === 'workspace');

    function openPackGuide() {
        const steps = [
            '在左侧清单选择一个能力包。',
            '在右侧勾选最多 3 个已发布包，点击「在对话中启用」让当前会话使用它们。',
            '内置包可点击「复制后编辑」创建本地草稿；本地包可直接编辑。',
            '修改说明、PACK.md 与触发关键词，完成校验后人工审核发布。',
            '也可用「管理全局默认」设置对所有通道生效的包。',
        ];
        modal({
            title: '能力包新手引导', wide: true,
            body: h('div.cap-form.cap-pack-guide',
                h('p', '能力包是一组可复用的工作流程、技能与偏好，用来规范特定任务的工作方式。'),
                h('p.small.muted', '草稿不会生效；内置包随应用发布，不直接改写。复制内置包后，修改的是独立本地草稿。'),
                h('ol.cap-pack-guide-steps', steps.map((step) => h('li', step))),
                h('p.small.muted', '保存后需重新审核发布；正在进行的回合不受影响，下一轮使用已发布版本。')),
            actions: [{ label: '知道了', kind: 'primary', value: true }],
        });
    }

    function renderPacks(data) {
        const list = data.packs.filter((p) => matches(S.q.packs, p.id, p.name, p.description, p.version, p.status, PACK_SOURCE[p.source]));
        summary(`${S.q.packs ? `匹配 ${list.length} / 共 ${data.packs.length} 个能力包` : `${data.packs.length} 个能力包`} · ${data.defaults.length} 个全局默认（对所有通道生效，并与会话选择合并）`,
            textBtn('新手引导', openPackGuide, 'btn-ghost', 'info'),
            textBtn('管理全局默认', openPackDefaults, 'btn-ghost', 'edit'),
            textBtn('导入 / 导出', packTransfer, 'btn-ghost', 'upload'),
            textBtn('生成新包', createPack, 'btn-ghost', 'sparkles'),
            textBtn('刷新', () => load('packs', true), 'btn-ghost', 'refresh'));
        els.list.appendChild(h('div.cap-pack-guide-hint',
            h('strong', '从选择到启用'),
            h('span', '选择能力包 → 右侧勾选已发布包 →「在对话中启用」。需要自定义时，复制内置包或编辑本地包，校验并审核发布后再启用。'),
            h('span.small.muted', '能力包是一组可复用的工作流程、技能与偏好；草稿不会生效，内置包随应用发布，不直接改写。')));
        els.list.appendChild(h('p.micro.faint', '能力包市场尚未开放，请使用本地导入。'));
        if (!list.length) {
            els.list.appendChild(h('div.cap-pack-workbench', packCatalog([]),
                h('section.cap-pack-workspace', emptyOrFiltered(TABS.find((t) => t.id === 'packs'), data.packs.length)), packComposer()));
            return;
        }
        els.list.appendChild(h('div.cap-pack-workbench', packCatalog(list), packWorkspace(), packComposer()));
    }

    function packCatalog(list) {
        return h('section.cap-pack-catalog', { 'aria-label': '能力包清单' },
            h('div.cap-pack-pane-head', h('strong', '能力包'), h('span.micro.faint', `${list.length} 项`)),
            h('div.cap-pack-catalog-list', list.map((p) => h('button.cap-pack-catalog-item', {
                type: 'button', class: S.packSelectedId === p.id ? 'active' : '',
                dataset: { packId: p.id }, onclick: () => { S.packSelectedId = p.id; loadPackPreview(p); render(); },
            }, h('span.cap-ico', { html: Desk.icon(p.icon || 'cube') }),
                h('span.row-main', h('strong', p.name || p.id), h('span.row-sub', p.description || ''),
                    packMissing(p).length ? h('span.row-sub.cap-error-line', `缺少依赖：${packMissing(p).join('；')}`) : null),
                p.status === 'draft' ? badge('草稿', 'warning') : null))));
    }

    async function loadPackPreview(pack) {
        if (!pack || S.packDraft?.id === pack.id) return;
        try {
            const detail = await api.get(`/api/capability-packs/${enc(pack.id)}`);
            if (S.packSelectedId === pack.id) S.packDraft = { ...detail, id: pack.id, packMarkdown: detail.packMarkdown || '', learning: detail.learning || '' };
            render();
        } catch (_) { /* 详情失败时保留包清单，不阻断工作台 */ }
    }

    function selectedPack() {
        const packs = S.data.packs?.packs || [];
        return packs.find((p) => p.id === S.packSelectedId) || packs[0] || null;
    }

    function packWorkspace() {
        const p = selectedPack();
        if (!p) return h('section.cap-pack-workspace', Desk.ui.empty({ title: '选择一个能力包查看详情' }));
        if (S.packSelectedId !== p.id) { S.packSelectedId = p.id; loadPackPreview(p); }
        const views = [['overview', '概览'], ['content', '内容'], ['maintenance', '维护']];
        const tabs = h('div.tabs', views.map(([id, label]) => h('button.tab', { type: 'button', 'aria-selected': String(S.packView === id), onclick: () => { S.packView = id; render(); } }, label)));
        const info = h('div.cap-pack-info-grid',
            h('span', '状态'), h('span', p.status === 'draft' ? '草稿，未发布' : '已发布'),
            h('span', '来源'), h('span', PACK_SOURCE[p.source] || p.source || '内置'),
            h('span', '版本'), h('span', p.version || '—'),
            h('span', '依赖'), h('span', packMissing(p).length ? `缺少 ${packMissing(p).length} 项` : '已就绪'),
            h('span', '思考建议'), h('span', { high: '深度', medium: '中等', low: '轻量' }[p.thinkingLevel] || p.thinkingLevel || '无'),
            h('span', '发布状态'), h('span', isLocalPack(p)
                ? (p.status === 'draft' ? '待校验、人工审核后发布' : '已发布；保存后重新审核')
                : '已发布，可在对话中启用'),
            h('span', '学习记录'), h('span', S.packDraft?.id === p.id && S.packDraft.learning ? '有独立学习记录' : '无独立学习记录'));
        const actions = h('div.cap-pack-actions',
            isLocalPack(p) ? textBtn('编辑', () => editPack(p), 'btn-primary', 'edit') : textBtn('复制后编辑', () => copyPack(p), 'btn-primary', 'copy'),
            textBtn('完整详情', () => showPack(p)),
            textBtn('导出', () => exportPack(p)),
            isLocalPack(p) && p.status === 'draft' ? textBtn('审核发布', () => publishPack(p)) : null,
            isLocalPack(p) ? textBtn('删除', () => deletePack(p), 'btn-ghost cap-pack-delete', 'trash') : null,
            textBtn('A/B 对照', () => evaluatePack(p)));
        const preview = h('div.md.cap-pack-content-preview');
        Desk.md.mount(preview, S.packView === 'content' ? (S.packDraft?.id === p.id ? S.packDraft.packMarkdown : '点击“完整详情”读取 PACK.md 与脚本说明。') : `# ${p.name || p.id}\n\n${p.description || ''}`);
        return h('section.cap-pack-workspace', { dataset: { selectedPack: p.id } },
            h('div.cap-pack-pane-head', h('strong', p.name || p.id), h('span.micro.faint', p.id)), tabs, info, actions, preview);
    }

    async function loadPackComposition() {
        const ids = [...S.packSelection];
        const epoch = ++S.packPreviewEpoch;
        if (!ids.length) { S.packPreview = null; return; }
        try {
            const preview = await api.get(`/api/capability-packs/workbench-preview?ids=${enc(ids.join(','))}`);
            if (epoch === S.packPreviewEpoch) S.packPreview = preview;
            render();
        } catch (_) { /* 预览失败不影响包清单与维护操作 */ }
    }

    async function enableSelectedPacks() {
        const key = 'pack:enable-session';
        if (S.busy.has(key) || !S.packSelection.size) return;
        S.busy.add(key); render();
        try {
            const sessions = await api.get('/api/sessions');
            const session = (Array.isArray(sessions) ? sessions : []).find((item) => item.key === 'web:main');
            if (!session) throw new Error('当前没有可启用的主对话，请先打开对话');
            const bindings = [...S.packSelection].map((id) => packById(id)).filter(Boolean)
                .map((pack) => Desk.capabilityPackUtils.togglePackBinding([], pack, true).packs[0]);
            await api.put(`/api/sessions/${enc(session.key)}/capability-packs`, { packs: bindings });
            toast(`已为当前对话启用 ${bindings.length} 个能力包`, 'success');
            Desk.nav('chat', { session: session.key });
        } catch (e) { toastError('启用会话能力包失败', e); }
        finally { S.busy.delete(key); if (S.tab === 'packs') render(); }
    }

    function packComposer() {
        const packs = S.data.packs?.packs || [];
        const selected = [...S.packSelection].map((id) => packs.find((p) => p.id === id)).filter(Boolean);
        const estimatedTokens = selected.reduce((sum, p) => sum + Math.ceil(String(S.packDraft?.id === p.id ? S.packDraft.packMarkdown : p.description || '').length / 4), 0);
        const conflicts = selected.length > 1 ? selected.flatMap((p, index) => selected.slice(index + 1)
            .filter((other) => (p.domains || []).some((domain) => (other.domains || []).includes(domain)))
            .map((other) => `${p.name} 与 ${other.name} 有相同领域，需要确认是否叠加`)) : [];
        const previewText = selected.length ? selected.map((p) => `## ${p.name}（${p.id} v${p.version}）\n${S.packDraft?.id === p.id ? S.packDraft.packMarkdown : p.description || ''}`).join('\n\n') : '尚未选择能力包。';
        return h('aside.cap-pack-composer', { 'aria-label': '能力包编排预览' },
            h('div.cap-pack-pane-head', h('strong', '编排预览'), h('span.micro.faint', `${selected.length}/3`)),
            h('p.small.muted', '选择最多 3 个已发布包，预览组合和预算；不会自动启用或修改会话。'),
            packs.map((p) => h('label.cap-pack-choice',
                h('input.check', { type: 'checkbox', checked: S.packSelection.has(p.id) ? true : null,
                    disabled: p.status !== 'published' || (!S.packSelection.has(p.id) && S.packSelection.size >= 3),
                    onchange: (event) => { if (event.target.checked) S.packSelection.add(p.id); else S.packSelection.delete(p.id); loadPackComposition(); render(); } }),
                h('span', p.name || p.id),
                p.status === 'draft' ? badge('草稿未发布', 'warning') : null)),
            h('div.cap-pack-preview-meta', `预计正文预算：${estimatedTokens || 0} token（4 字符/token，超额时降级为按需读取）`),
            conflicts.length ? h('div.notice.warning', conflicts.join('；')) : null,
            h('div.cap-pack-preview', selected.length ? (S.packPreview?.prompt || previewText) : '尚未选择能力包。'),
            h('button.btn.btn-sm.btn-primary', { type: 'button', disabled: !selected.length || S.busy.has('pack:enable-session'), onclick: enableSelectedPacks }, '在对话中启用'));
    }

    function packDetailList(title, items) {
        if (!items?.length) return null;
        return h('section.cap-pack-field', h('h3', title), h('ul.cap-pack-requirements', items.map((item) => h('li', item))));
    }
    function packRequirements(requires = {}) {
        const labels = { tools: '工具', skills: '技能', models: '模型', mcpServers: 'MCP 服务' };
        return Object.entries(requires).flatMap(([key, value]) => {
            const values = Array.isArray(value) ? value : value == null || value === false ? [] : [String(value)];
            return values.map((item) => `${labels[key] || key}：${typeof item === 'string' ? item : JSON.stringify(item)}`);
        });
    }
    async function showPack(summaryPack) {
        let p;
        try { p = await api.get(`/api/capability-packs/${enc(summaryPack.id)}`); }
        catch (e) { toastError('读取能力包详情失败', e); return; }
        const markdown = h('div.md.cap-preview');
        Desk.md.mount(markdown, p.packMarkdown || '*（没有 PACK.md 内容）*');
        const missing = packMissing(p);
        const meta = h('div.cap-pack-detail-grid',
            h('span', 'ID'), h('code', p.id || '—'),
            h('span', '版本 / 状态'), h('span', `${p.version || '—'} / ${p.status === 'draft' ? '草稿' : p.status === 'published' ? '已发布' : '未知'}`),
            h('span', '来源'), h('span', PACK_SOURCE[p.source] || p.source || '—'),
            h('span', '思考建议'), h('span', p.thinkingLevel || '无'),
            h('span', '包含技能'), h('span', (p.skills || []).join('、') || '无'),
            h('span', '全局默认'), h('span', p.globalDefault ? '是' : '否'));
        modal({
            title: `能力包：${p.name || p.id}`, wide: true,
            body: h('div.cap-form.cap-pack-detail',
                h('p.row-sub', p.description || '暂无描述'),
                isLocalPack(p) ? h('p.small.muted', '编辑请在选中包的工作台中点击「编辑」；此详情仅用于查看。') : null,
                missing.length ? h('div.notice.warning', h('strong', '缺少依赖'), h('ul', missing.map((m) => h('li', m)))) : null,
                meta,
                packDetailList('依赖要求', packRequirements(p.requires)),
                packDetailList('MCP 服务（每项需单独同意）', (p.mcpServers || []).map((server) => `${server.name || '未命名服务'} · ${server.transport || server.endpoint || '连接方式未记录'}`)),
                packDetailList('验收清单', p.checklist),
                packDetailList('依赖安装指引', p.installGuide),
                h('details.cap-adv', h('summary', '开发者信息'), h('div.cap-adv-body',
                    packDetailList('偏好', Object.entries(p.preferences || {}).map(([key, value]) => `${key}：${typeof value === 'string' ? value : JSON.stringify(value)}`)),
                    packDetailList('版本生成信息', Object.entries(p.generator || {}).map(([key, value]) => `${key}：${typeof value === 'string' ? value : JSON.stringify(value)}`)))),
                h('section.cap-pack-field', h('h3', 'PACK.md'), markdown)),
            actions: [
                !isLocalPack(p) ? { label: '复制为本地草稿', keepOpen: true, onClick: async (close) => { close(); await copyPack(p); } } : null,
                { label: '关闭', value: false },
            ].filter(Boolean),
        });
    }

    function openPackDefaults() {
        const data = S.data.packs;
        if (!data) return;
        let selected = data.defaults.slice(0, 3);
        const list = h('div.cap-pack-default-list');
        const hint = h('div.field-hint');
        const paint = () => {
            hint.textContent = `已选 ${selected.length}/3；全局默认对所有通道生效，并与会话内选择合并（最多 3 个）。`;
            list.querySelectorAll('input[type="checkbox"]').forEach((input) => {
                input.checked = selected.includes(input.value);
                input.disabled = !input.checked && selected.length >= 3;
            });
        };
        data.packs.forEach((p) => {
            const input = h('input.check', { type: 'checkbox', value: p.id, 'aria-label': `默认启用 ${p.name || p.id}` });
            input.addEventListener('change', () => {
                if (input.checked) {
                    if (selected.length >= 3) { input.checked = false; toast('全局默认最多选择 3 个能力包', 'warning'); return; }
                    selected = selected.concat(p.id);
                } else selected = selected.filter((id) => id !== p.id);
                paint();
            });
            list.appendChild(h('label.cap-pack-default', input,
                h('span.row-main', h('span.row-title', p.name || p.id),
                    h('span.row-sub', [p.id, p.description, packMissing(p).length ? `缺少依赖：${packMissing(p).join('；')}` : ''].filter(Boolean).join(' · ')))));
        });
        paint();
        modal({
            title: '管理全局默认能力包', body: h('div.cap-form', hint, list), dismissible: false,
            actions: [
                { label: '取消', value: false },
                { label: '保存', kind: 'primary', keepOpen: true, onClick: async (close) => {
                    try {
                        const r = await api.put('/api/capability-packs/defaults', { defaults: selected });
                        data.defaults = (r && r.defaults) || selected.slice();
                        const defaults = new Set(data.defaults);
                        data.packs.forEach((p) => { p.globalDefault = defaults.has(p.id); });
                        close(); toast('全局默认能力包已保存', 'success'); render();
                    } catch (e) { toastError('保存全局默认失败', e); }
                } },
            ],
        });
    }

    async function copyPack(pack) {
        const key = 'pack:' + pack.id;
        if (S.busy.has(key)) return;
        S.busy.add(key); render();
        let copiedId = '';
        try {
            const r = await api.post(`/api/capability-packs/${enc(pack.id)}/copy`, { id: '' });
            copiedId = r.id;
            S.packSelectedId = copiedId;
            S.packDraft = null;
            await load('packs', true);
            toast(`已复制为本地草稿「${copiedId}」，可直接编辑`, 'success', 6000);
            const copied = packById(copiedId);
            if (copied && isLocalPack(copied)) await editPack(copied);
            else if (copied) toast('新草稿已选中，请点击工作台中的「编辑」', 'info', 6000);
        } catch (e) { toastError('复制能力包失败', e); }
        finally { S.busy.delete(key); if (S.tab === 'packs') render(); }
    }

    const PACK_SEMVER = /^(0|[1-9]\d*)\.(0|[1-9]\d*)\.(0|[1-9]\d*)(?:-[0-9A-Za-z-]+(?:\.[0-9A-Za-z-]+)*)?(?:\+[0-9A-Za-z-]+(?:\.[0-9A-Za-z-]+)*)?$/;
    function packManifestFrom(detail, pack) {
        if (detail.manifestJson) return detail.manifestJson;
        const known = new Set(['packMarkdown', 'manifestJson', 'learning', 'contentHash', 'availability', 'path', 'globalDefault']);
        const manifest = {};
        Object.keys(detail).forEach((key) => { if (!known.has(key)) manifest[key] = detail[key]; });
        manifest.id = pack.id;
        return JSON.stringify(manifest, null, 2);
    }

    async function editPack(pack) {
        if (!isLocalPack(pack)) { toast('内置包不能直接编辑，请先复制为本地草稿', 'warning'); return; }
        let detail;
        try { detail = await api.get(`/api/capability-packs/${enc(pack.id)}`); }
        catch (e) { toastError('读取能力包失败', e); return; }
        if (!isLocalPack(detail)) { toast('内置包不能直接编辑，请先复制为本地草稿', 'warning'); return; }
        let initial;
        try { initial = JSON.parse(packManifestFrom(detail, pack)); }
        catch (e) { toastError('读取 pack.json 失败', e); return; }
        const originalId = pack.id;
        initial.id = originalId;
        const initialText = JSON.stringify(initial, null, 2);
        const name = h('input.input', { type: 'text', maxlength: '128', 'aria-label': '能力包名称' });
        name.value = initial.name || '';
        const description = h('textarea.textarea', { rows: 3, 'aria-label': '能力包描述' });
        description.value = initial.description || '';
        const version = h('input.input.cap-mono', { type: 'text', 'aria-label': '能力包版本', placeholder: '例如 1.2.0' });
        version.value = initial.version || '';
        const keywords = h('textarea.textarea', { rows: 3, 'aria-label': '触发关键词（中文）', placeholder: '每行一个，或用逗号分隔' });
        keywords.value = ((initial.triggers && initial.triggers.keywords && initial.triggers.keywords.zh) || []).join('\n');
        const markdown = h('textarea.textarea.cap-mono.cap-pack-markdown', { rows: 12, spellcheck: 'false', 'aria-label': 'PACK.md 内容' });
        markdown.value = detail.packMarkdown || '';
        const manifest = h('textarea.textarea.cap-mono.cap-pack-manifest', { rows: 16, spellcheck: 'false', 'aria-label': '完整 pack.json' });
        manifest.value = initialText;
        let saving = false;
        let closeEditor = null;
        const save = async (close) => {
            if (saving) return;
            const n = name.value.trim();
            const v = version.value.trim();
            if (!n) { toast('请填写能力包名称', 'warning'); name.focus(); return; }
            if (!PACK_SEMVER.test(v)) { toast('版本需为 SemVer，例如 1.2.0 或 1.2.0-beta.1', 'warning'); version.focus(); return; }
            let value;
            try {
                value = JSON.parse(manifest.value);
                if (!value || Array.isArray(value) || typeof value !== 'object') throw new Error('pack.json 顶层必须是对象');
            } catch (e) { toast(`pack.json 格式错误：${errMsg(e)}`, 'error', 6000); manifest.focus(); return; }
            value.id = originalId;
            value.name = n;
            value.description = description.value.trim();
            value.version = v;
            if (!value.triggers || Array.isArray(value.triggers) || typeof value.triggers !== 'object') value.triggers = {};
            if (!value.triggers.keywords || Array.isArray(value.triggers.keywords) || typeof value.triggers.keywords !== 'object') value.triggers.keywords = {};
            value.triggers.keywords.zh = keywords.value.split(/[\n,，]/).map((word) => word.trim()).filter(Boolean);
            saving = true;
            try {
                const result = await api.put(`/api/capability-packs/${enc(originalId)}`, {
                    manifest: value, packMarkdown: markdown.value, expectedContentHash: detail.contentHash || pack.contentHash || '',
                });
                close();
                S.packSelectedId = originalId;
                S.packDraft = { ...detail, ...result, id: originalId, packMarkdown: markdown.value };
                toast('已保存为本地草稿，请校验并重新人工审核发布', 'success', 6000);
                await load('packs', true);
            } catch (e) { toastError('保存能力包失败', e); }
            finally { saving = false; }
        };
        const body = h('div.cap-form.cap-pack-edit',
            h('div.cap-two',
                h('div.field', h('label', '名称（必填）'), name),
                h('div.field', h('label', '版本（SemVer）'), version)),
            h('div.field', h('label', '描述'), description),
            h('div.field', h('label', '触发关键词（中文）'), keywords, h('div.field-hint', '每行一个，或用中英文逗号分隔。')),
            h('div.field', h('label', 'PACK.md'), markdown),
            h('details.cap-adv', h('summary', '高级：完整 pack.json'),
                h('div.cap-adv-body', h('div.field', h('label', 'pack.json'), manifest,
                    h('div.field-hint', '保存时同步名称、描述、版本与中文触发关键词；requires、mcpServers、checklist 等其它字段原样保留。ID 固定不可修改。')))),
            h('p.small.muted', '保存后需重新审核发布；正在进行的回合不受影响，下一轮使用已发布版本。'),
            h('p.micro.faint', '快捷键 ⌘/Ctrl + S。并发修改时会按内容哈希拒绝覆盖。'));
        const dialog = modal({
            title: `编辑能力包：${pack.name || originalId}`, body, wide: true, dismissible: false,
            actions: [
                { label: '取消', value: false },
                { label: '保存为草稿', kind: 'primary', keepOpen: true, onClick: (close) => save(close) },
            ],
        });
        closeEditor = dialog.close;
        body.addEventListener('keydown', (event) => {
            if ((event.metaKey || event.ctrlKey) && event.key.toLowerCase() === 's') {
                event.preventDefault(); if (closeEditor) save(closeEditor);
            }
        });
    }

    async function deletePack(pack) {
        if (!isLocalPack(pack)) return;
        if (!await confirm({
            title: '永久删除本地能力包',
            message: `确定永久删除「${pack.name || pack.id}」的整个本地目录吗？此操作不可恢复，同时会移除它的全局默认和所有会话选择。`,
            confirmLabel: '永久删除', danger: true,
        })) return;
        try {
            await api.del(`/api/capability-packs/${enc(pack.id)}`, { confirmation: true });
            S.packSelection.delete(pack.id);
            S.packPreviewEpoch++;
            S.packPreview = null;
            const packs = S.data.packs?.packs || [];
            const index = Math.max(0, packs.findIndex((p) => p.id === pack.id));
            const remaining = packs.filter((p) => p.id !== pack.id);
            S.packSelectedId = remaining[Math.min(index, remaining.length - 1)]?.id || '';
            S.packDraft = null;
            if (S.data.packs) S.data.packs.defaults = S.data.packs.defaults.filter((id) => id !== pack.id);
            toast(`已删除本地能力包「${pack.name || pack.id}」`, 'success');
            await load('packs', true);
            if (S.packSelection.size) await loadPackComposition();
        } catch (e) { toastError('删除能力包失败', e); }
    }

    async function openPackMarket() {
        const body = h('div.cap-form', Desk.ui.loading('读取能力包市场…'));
        const dialog = modal({ title: '能力包市场（ClawHub / 自定义 Skill 市场）', body, wide: true,
            actions: [{ label: '关闭', value: false }] });
        try {
            const result = await api.get('/api/capability-packs/market');
            const packs = result.packs || [];
            const list = h('div.cap-pack-default-list', packs.length ? packs.map((item) => h('div.cap-pack-default',
                h('div.row-main', h('strong', item.name || item.id), h('div.row-sub', item.description || ''),
                    h('div.micro.faint', `${item.id} · v${item.version || '—'} · ${item.source || result.source}`)),
                textBtn('安装为草稿', async () => {
                    if (!await confirm({ title: '安装市场能力包', message: `将下载并校验「${item.name || item.id}」，安装后默认为本地草稿，不参与推荐。\n来源：${item.source || result.source}`, confirmLabel: '下载安装' })) return;
                    try { const r = await api.post('/api/capability-packs/market/install', { id: item.id, confirmed: true });
                        toast(`「${r.id}」已安装为草稿，请在能力页审核后发布`, 'success'); await load('packs', true);
                    } catch (e) { toastError('市场安装失败', e); }
                }))) : Desk.ui.empty({ title: '当前市场没有能力包条目', desc: '自定义市场条目需声明 kind/type=packs 或 capability-pack。' }));
            body.replaceChildren(h('p.small.muted', `当前来源：${result.source === 'clawhub' ? 'ClawHub' : '自定义 Skill 市场'}；安装逐项确认，默认草稿。`), list);
        } catch (e) { body.replaceChildren(Desk.ui.errorBox(errMsg(e))); }
    }

    function packTransfer() {
        const input = h('input', { type: 'file', accept: '.zip,application/zip' });
        const importButton = textBtn('选择 ZIP 并导入为草稿', () => input.click(), 'btn-primary', 'upload');
        const body = h('div.cap-form', h('p.small.muted', '导入先进行路径、权限和内容校验；不会覆盖已有能力包或内置包。'), input, importButton);
        input.addEventListener('change', async () => {
            const file = input.files?.[0];
            if (!file) return;
            if (file.size > 50 * 1024 * 1024) { toast('能力包 ZIP 不能超过 50MB', 'warning'); return; }
            if (!await confirm({ title: '导入能力包', message: `确认导入「${file.name}」？包将以草稿状态安装。`, confirmLabel: '导入' })) return;
            importButton.disabled = true;
            try {
                const data = await toBase64(new Uint8Array(await file.arrayBuffer()));
                const r = await api.post('/api/capability-packs/import', { filename: file.name, data, confirmed: true });
                toast(`已导入「${r.id}」为本地草稿`, 'success'); dialog.close(); await load('packs', true);
            } catch (e) { toastError('导入失败', e); } finally { importButton.disabled = false; }
        });
        const dialog = modal({ title: '导入 / 导出能力包', body, actions: [{ label: '关闭', value: false }] });
    }

    function exportPack(pack) {
        const url = `/api/capability-packs/export?id=${enc(pack.id)}`;
        const link = h('a', { href: url, download: `${pack.id}.zip`, hidden: true });
        document.body.appendChild(link); link.click(); link.remove();
        toast(`正在导出「${pack.name || pack.id}」`, 'success');
    }

    async function publishPack(pack) {
        if (!await confirm({ title: '人工审核并发布', message: `请确认已审阅「${pack.name || pack.id}」的 PACK.md、技能、脚本、权限和评测结果。发布后才可启用和推荐。`, confirmLabel: '确认审核并发布' })) return;
        try { await api.post(`/api/capability-packs/${enc(pack.id)}/publish`, { confirmed: true });
            toast('已发布本地能力包', 'success'); await load('packs', true);
        } catch (e) { toastError('发布失败', e); }
    }

    function createPack() {
        const id = h('input.input', { type: 'text', placeholder: '例如 weekly-review', 'aria-label': '能力包 ID' });
        const blueprint = h('textarea.textarea.cap-mono', { rows: 15, 'aria-label': '能力包蓝图', placeholder: '领域范围、目标场景、不在范围内的事项、复用工具/技能、外部依赖、质量标准、触发词种子、评测用例种子。' });
        modal({ title: '生成新能力包：先写蓝图', wide: true,
            body: h('div.cap-form', h('div.field', h('label', '新包 ID（小写字母/数字/连字符）'), id),
                h('div.field', h('label', 'blueprint.md'), blueprint,
                    h('div.field-hint', '蓝图描述这个包要做什么、适用场景、依赖和验收标准；保存后据此生成草稿。')),
                h('p.small.muted', '保存后仍是草稿；在对话中调用 pack-creator 技能生成内容，完成校验、diff 和人工审核后才可发布。')),
            actions: [{ label: '取消', value: false }, { label: '生成草稿', kind: 'primary', keepOpen: true, onClick: async (close) => {
                try { const r = await api.post('/api/capability-packs/generate', { id: id.value.trim(), blueprint: blueprint.value });
                    close(); toast(`已保存「${r.id}」蓝图草稿；${r.nextStep}`, 'success', 7000); await load('packs', true);
                } catch (e) { toastError('保存蓝图失败', e); }
            } }] });
    }

    function evaluatePack(pack) {
        const task = h('textarea.textarea', { rows: 6, 'aria-label': 'A/B 对照任务', placeholder: '输入一项独立、可验收的评测任务；不会改动真实对话的包配置。' });
        const base = h('input.input', { type: 'number', min: '0', max: '1', step: '0.01', value: '0.5', 'aria-label': '无包评分' });
        const treatment = h('input.input', { type: 'number', min: '0', max: '1', step: '0.01', value: '0.8', 'aria-label': '有包评分' });
        const result = h('pre.cap-raw', { hidden: true });
        modal({ title: `有包 / 无包对照：${pack.name || pack.id}`, wide: true,
            body: h('div.cap-form', h('p.small.muted', '显式派生两个独立子任务；分数由你按验收标准评定，结果不自动发布。'), task,
                h('div.cap-two', h('div.field', h('label', '无包人工评分（0–1）'), base), h('div.field', h('label', '有包人工评分（0–1）'), treatment)), result),
            actions: [{ label: '关闭', value: false }, { label: '确认运行对照', kind: 'primary', keepOpen: true, onClick: async () => {
                if (!task.value.trim()) { toast('请填写评测任务', 'warning'); return; }
                if (!await confirm({ title: '运行独立 A/B 任务', message: '将派生无包和有包两个独立子代理任务，可能产生模型调用成本。确认继续？', confirmLabel: '运行' })) return;
                try { const r = await api.post('/api/capability-packs/evaluate', { id: pack.id, confirmed: true,
                    tasks: [{ id: 'case-1', task: task.value.trim(), maxTokens: 1024 }],
                    scores: [{ id: 'case-1', baseline: Number(base.value), treatment: Number(treatment.value) }] });
                    result.hidden = false; result.textContent = JSON.stringify(r, null, 2);
                } catch (e) { toastError('A/B 评测失败', e); }
            } }] });
    }

    // ---------- MCP ----------
    function renderMcp(data) {
        const { enabled, servers } = data;
        const list = servers.filter((s) => matches(S.q.mcp, s.name, s.description, s.endpoint, s.command));
        const globalSwitch = h('div.cap-global', { title: 'MCP 总开关：关闭后所有 MCP 服务器都不会连接' },
            h('span.small.muted', 'MCP 总开关'),
            switchEl({
                checked: enabled, label: 'MCP 总开关',
                onChange: async (on, input) => {
                    input.disabled = true;
                    try { await api.put('/api/mcp', { enabled: on }); toast(on ? 'MCP 已启用' : 'MCP 已禁用', 'success'); } catch (e) { toastError('更新失败', e); }
                    await load('mcp', true);
                },
            }));
        summary(`${servers.length} 个服务器 · ${servers.filter((s) => s.enabled).length} 已启用`,
            servers.some((s) => s.enabled) ? textBtn('检测全部', testAll, 'btn-ghost', 'play') : null, globalSwitch);
        if (!enabled) {
            els.list.appendChild(h('div.notice.cap-mcp-off',
                h('span', 'MCP 总开关已关闭：服务器不会被对话使用，仍可编辑与测试。'),
                h('button.btn.btn-sm.cap-mcp-on', { type: 'button', onclick: async () => {
                    try { await api.put('/api/mcp', { enabled: true }); toast('MCP 已启用', 'success'); } catch (e) { toastError('更新失败', e); }
                    await load('mcp', true);
                } }, '开启')));
        }
        if (!list.length) { els.list.appendChild(emptyOrFiltered(TABS[2], servers.length)); return; }
        list.forEach((s) => {
            const st = S.mcpStatus.get(s.name);
            const stdio = s.type === 'stdio';
            const where = stdio ? [s.command, ...(s.args || [])].filter(Boolean).join(' ') : s.endpoint;
            let statusEl;
            if (!st) statusEl = h('span.cap-status.faint', h('span.dot'), '未检测');
            else if (st.state === 'busy') statusEl = h('span.cap-status.muted', h('span.dot.busy'), '检测中…');
            else if (st.state === 'ok') {
                statusEl = h('span.cap-status', h('span.dot.success'), '已连接 · ',
                    h('a.cap-tools-link', { role: 'button', tabindex: '0', title: '查看工具列表', onclick: () => showTools(s.name),
                        onkeydown: (e) => { if (e.key === 'Enter') showTools(s.name); } }, `${st.tools.length} 个工具`));
            } else statusEl = h('span.cap-status', { title: st.error }, h('span.dot.error'), '连接失败');
            const actions = [
                textBtn('测试', () => testMcp(s.name), '', 'play'),
                iconBtn('edit', '编辑', () => mcpForm(s), 'cap-edit'),
                iconBtn('trash', '删除', () => deleteMcp(s.name), 'cap-del'),
                switchEl({
                    checked: s.enabled, label: s.enabled ? '禁用此服务器' : '启用此服务器',
                    onChange: async (on, input) => {
                        input.disabled = true;
                        try { await api.put(`/api/mcp/${enc(s.name)}`, { enabled: on }); toast(`「${s.name}」已${on ? '启用' : '禁用'}`, 'success'); } catch (e) { toastError('更新失败', e); }
                        await load('mcp', true);
                    },
                }),
            ];
            els.list.appendChild(card({
                icon: 'terminal', title: s.name, dataset: { kind: 'mcp', name: s.name },
                badges: [badge(stdio ? '本地命令' : (s.type === 'sse' ? 'SSE' : 'HTTP')), s.enabled ? null : badge('已禁用')],
                desc: s.description || null,
                meta: [where || '未设置', `超时 ${s.timeout}ms`].join('  ·  '),
                extra: h('div.small.cap-status-row', statusEl,
                    st && st.state === 'fail' ? h('span.cap-error-line', st.error) : null,
                    st && st.state === 'ok' && st.info ? h('span.faint', st.info) : null),
                actions,
            }));
        });
    }

    async function testMcp(name, quiet) {
        S.mcpStatus.set(name, { state: 'busy' });
        render();
        try {
            const r = await api.post(`/api/mcp/${enc(name)}/test`);
            if (r && r.success) {
                const si = r.serverInfo || {};
                S.mcpStatus.set(name, { state: 'ok', tools: r.tools || [], info: [si.name, si.version && 'v' + si.version].filter(Boolean).join(' ') });
                if (!quiet) toast(`「${name}」连接成功，${(r.tools || []).length} 个工具`, 'success');
            } else {
                S.mcpStatus.set(name, { state: 'fail', error: (r && r.error) || '连接失败，请检查服务器配置' });
                if (!quiet) toast(`「${name}」连接失败：${(r && r.error) || '请检查配置'}`, 'error', 5000);
            }
        } catch (e) {
            S.mcpStatus.set(name, { state: 'fail', error: errMsg(e) });
            if (!quiet) toastError(`「${name}」测试失败`, e);
        }
        render();
    }

    async function testAll() {
        const names = (S.data.mcp ? S.data.mcp.servers : []).filter((s) => s.enabled).map((s) => s.name);
        for (const n of names) await testMcp(n, true);
        const ok = names.filter((n) => (S.mcpStatus.get(n) || {}).state === 'ok').length;
        toast(`检测完成：${ok}/${names.length} 个已连接`, ok === names.length ? 'success' : 'warning');
    }

    function showTools(name) {
        const st = S.mcpStatus.get(name);
        const tools = (st && st.tools) || [];
        const body = tools.length
            ? h('div.cap-tools', tools.map((t) => h('div.cap-tool',
                h('div.mono', t.name),
                t.description ? h('div.small.muted', t.description) : null,
                (t.parameters || []).length ? h('div.cap-params', t.parameters.map((p) => h('span.badge', { title: p.description || '' },
                    p.name + ((t.required || []).includes(p.name) ? '*' : '') + (p.type ? ' : ' + p.type : '')))) : null)))
            : Desk.ui.empty({ icon: 'wrench', title: '该服务器没有暴露工具' });
        modal({ title: `工具列表：${name}`, wide: true, body, actions: [{ label: '关闭', value: false }] });
    }

    /** 简单的命令行拆分：支持单双引号。 */
    function splitCommand(line) {
        const out = []; let cur = ''; let q = null; let has = false;
        for (const ch of line.trim()) {
            if (q) { if (ch === q) q = null; else cur += ch; } else if (ch === '"' || ch === "'") { q = ch; has = true; } else if (/\s/.test(ch)) { if (cur || has) { out.push(cur); cur = ''; has = false; } } else cur += ch;
        }
        if (cur || has) out.push(cur);
        return out;
    }
    const joinCommand = (cmd, args) => [cmd, ...(args || [])].filter((x) => x !== '' && x != null).map((x) => (/[\s"']/.test(x) ? `"${x.replace(/"/g, '\\"')}"` : x)).join(' ');

    /** 添加 / 编辑 MCP 服务器。必填项最少，高级项折叠。 */
    function mcpForm(server) {
        const edit = !!server;
        let kind = edit ? (server.type === 'stdio' ? 'stdio' : 'remote') : 'stdio';
        const name = h('input.input', { type: 'text', placeholder: '例如 filesystem', disabled: edit ? true : null, 'aria-label': '名称' });
        name.value = edit ? server.name : '';
        const cmd = h('input.input.cap-mono', { type: 'text', placeholder: 'npx -y @modelcontextprotocol/server-filesystem /path', 'aria-label': '启动命令' });
        cmd.value = edit && kind === 'stdio' ? joinCommand(server.command, server.args) : '';
        const url = h('input.input', { type: 'text', placeholder: 'https://example.com/mcp', 'aria-label': '服务地址' });
        url.value = edit && kind === 'remote' ? (server.endpoint || '') : '';
        const desc = h('input.input', { type: 'text', placeholder: '可选', 'aria-label': '描述' });
        desc.value = edit ? (server.description || '') : '';
        const key = h('input.input', { type: 'text', placeholder: '可选（留空保持不变）', autocomplete: 'off', 'aria-label': 'API Key' });
        key.value = edit ? (server.apiKey || '') : '';
        const origKey = key.value;
        const envLines = edit && server.env ? Object.entries(server.env).map(([k, v]) => `${k}=${v}`).join('\n') : '';
        const env = h('textarea.textarea.cap-mono', { rows: 3, placeholder: 'KEY=VALUE（每行一个）', 'aria-label': '环境变量' });
        env.value = envLines;
        const proto = h('select.select', { 'aria-label': '协议' },
            h('option', { value: 'auto' }, '自动识别'), h('option', { value: 'streamable-http' }, 'Streamable HTTP'), h('option', { value: 'sse' }, 'SSE'));
        proto.value = edit && kind === 'remote' && (server.type === 'sse' || server.type === 'streamable-http') ? server.type : 'auto';
        const timeout = h('input.input', { type: 'number', min: '1000', step: '1000', 'aria-label': '超时（毫秒）' });
        timeout.value = edit ? String(server.timeout || 30000) : '30000';

        const bStdio = h('button.tab', { type: 'button' }, '本地命令');
        const bRemote = h('button.tab', { type: 'button' }, '远程服务');
        const fStdio = h('div.field', h('label', '启动命令'), cmd, h('div.field-hint', '像在终端里一样写，参数含空格时用引号包起来。'));
        const fRemote = h('div.field', h('label', '服务地址'), url, h('div.field-hint', '以 /sse 结尾按 SSE 连接，其余按 Streamable HTTP（可在高级里改）。'));
        const advStdio = h('div.field', h('label', '环境变量'), env, edit ? h('div.field-hint', '已保存的值不回显；修改此处会整体覆盖原有环境变量。') : null);
        const advRemote = h('div.cap-adv-remote', h('div.field', h('label', 'API Key'), key), h('div.field', h('label', '协议'), proto));
        const apply = () => {
            bStdio.setAttribute('aria-selected', String(kind === 'stdio'));
            bRemote.setAttribute('aria-selected', String(kind === 'remote'));
            fStdio.hidden = advStdio.hidden = kind !== 'stdio';
            fRemote.hidden = advRemote.hidden = kind !== 'remote';
        };
        bStdio.onclick = () => { kind = 'stdio'; apply(); };
        bRemote.onclick = () => { kind = 'remote'; apply(); };
        apply();

        const body = h('div.cap-form',
            h('div.field', h('label', '名称'), name),
            h('div.field', h('label', '连接方式'), h('div.tabs', bStdio, bRemote)),
            fStdio, fRemote,
            h('details.cap-adv', h('summary', '高级选项'),
                h('div.cap-adv-body',
                    h('div.field', h('label', '描述'), desc), advStdio, advRemote,
                    h('div.field', h('label', '超时（毫秒）'), timeout))));

        modal({
            title: edit ? `编辑 MCP：${server.name}` : '添加 MCP 服务器', body, dismissible: false,
            actions: [
                { label: '取消', value: false },
                {
                    label: edit ? '保存' : '添加', kind: 'primary', keepOpen: true, onClick: async (close) => {
                        const n = name.value.trim();
                        if (!n) { toast('请填写服务器名称', 'warning'); name.focus(); return; }
                        const payload = { description: desc.value.trim(), timeout: parseInt(timeout.value, 10) || 30000 };
                        if (kind === 'stdio') {
                            const parts = splitCommand(cmd.value);
                            if (!parts.length) { toast('请填写启动命令', 'warning'); cmd.focus(); return; }
                            payload.type = 'stdio'; payload.command = parts[0]; payload.args = parts.slice(1);
                            if (env.value !== envLines) {
                                payload.env = {};
                                env.value.split('\n').map((l) => l.trim()).filter(Boolean).forEach((l) => {
                                    const i = l.indexOf('=');
                                    if (i > 0) payload.env[l.slice(0, i).trim()] = l.slice(i + 1);
                                });
                            }
                        } else {
                            const ep = url.value.trim();
                            if (!/^https?:\/\//i.test(ep)) { toast('服务地址需以 http:// 或 https:// 开头', 'warning'); url.focus(); return; }
                            payload.endpoint = ep;
                            payload.type = proto.value !== 'auto' ? proto.value : (/\/sse\/?(\?.*)?$/i.test(ep) ? 'sse' : 'streamable-http');
                            if (!edit || key.value !== origKey) payload.apiKey = key.value.trim();
                        }
                        try {
                            if (edit) await api.put(`/api/mcp/${enc(server.name)}`, payload);
                            else await api.post('/api/mcp', { name: n, enabled: true, ...payload });
                            close();
                            S.mcpStatus.delete(n);
                            toast(edit ? `「${n}」已更新` : `MCP 服务器「${n}」已添加`, 'success');
                            if (!edit) { S.q.mcp = ''; els.search.value = ''; setTab('mcp', { noLoad: true }); }
                            await load('mcp', true);
                        } catch (e) { toastError(edit ? '保存失败' : '添加失败', e); }
                    },
                },
            ],
        });
        setTimeout(() => (edit ? cmd : name).focus(), 30);
    }

    async function deleteMcp(name) {
        if (!await confirm({ title: '删除 MCP 服务器', message: `确定删除 MCP 服务器「${name}」吗？`, confirmLabel: '删除', danger: true })) return;
        try {
            await api.del(`/api/mcp/${enc(name)}`);
            S.mcpStatus.delete(name);
            toast(`「${name}」已删除`, 'success');
        } catch (e) { toastError('删除失败', e); }
        await load('mcp', true);
    }

    // ---------- 入口 ----------
    function onAdd() {
        if (S.tab === 'skills') addSkill();
        else if (S.tab === 'plugins') addPlugin();
        else mcpForm(null);
    }

    function openMarket() {
        if (Desk.cap && Desk.cap.openMarket) Desk.cap.openMarket();
        else toast('技能市场模块未加载', 'error');
    }

    Desk.cap = Object.assign(Desk.cap || {}, { reloadSkills, reloadPlugins, toastError, errMsg, NAME_RE, badge, matches });

    Desk.registerPage('capabilities', {
        mount,
        onShow(params) {
            params = params || {};
            const tab = TABS.some((t) => t.id === params.tab) ? params.tab : S.tab;
            setTab(tab, { noLoad: true });
            load(tab, !!S.data[tab]);
            // 其它 Tab 的数据下次切换时再刷新；市场安装可能改变技能列表，回到本页时保证新鲜
            if (params.market === '1') {
                if (!marketOpenParam) { marketOpenParam = true; openMarket(); }
                history.replaceState(null, '', `#/capabilities?tab=${tab}`);
            } else marketOpenParam = false;
        },
        onHide() { /* 保持挂载，状态保留 */ },
        onDeepLink() { /* 目标参数由 hash 路由经 onShow 传入 */ },
    });
})();
