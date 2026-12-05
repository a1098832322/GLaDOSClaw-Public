// 专家身份管理。所有专家和会话操作均由后端校验权限与状态。
(function () {
    const Desk = window.Desk;
    const { h, toast, modal, confirm, fmt } = Desk.ui;
    const api = Desk.api;
    const state = { agents: null, selected: '', detail: null, query: '', status: '', seq: 0, detailSeq: 0, busy: new Set() };
    let el = {};
    const url = (id) => '/api/agents/' + encodeURIComponent(id);
    const statusLabels = { active: '活跃', busy: '忙碌', offline: '离线', idle: '空闲' };
    const statusText = (a) => statusLabels[a.status] || a.status || '空闲';
    const isAvailable = (a) => a && a.availableForIdentityChat === true;
    const errText = (error) => (error && error.message) || '请求失败';
    const icon = (name) => h('span', { html: Desk.icon(name) });
    const iconButton = (name, label, action) => h('button.btn.btn-ghost.btn-icon', { type: 'button', title: label, 'aria-label': label, html: Desk.icon(name), onclick: action });

    function mount(root) {
        el.search = h('input.input.experts-search', { type: 'search', placeholder: '搜索专家名称、描述或标签', 'aria-label': '搜索专家' });
        el.search.addEventListener('input', () => { state.query = el.search.value; renderList(); });
        el.filter = h('select.select.experts-filter', { 'aria-label': '专家状态筛选' },
            h('option', { value: '' }, '全部状态'), h('option', { value: 'available' }, '可对话'),
            h('option', { value: 'offline' }, '离线'), h('option', { value: 'busy' }, '忙碌'), h('option', { value: 'unavailable' }, '不可对话'));
        el.filter.addEventListener('change', () => { state.status = el.filter.value; renderList(); });
        el.list = h('div.experts-list', { role: 'listbox', 'aria-label': '专家列表' });
        el.count = h('div.experts-count');
        el.detail = h('section.experts-detail', { 'aria-label': '专家详情' });
        root.appendChild(h('div.experts-page',
            h('div.page-header', h('h1', '专家团'), iconButton('refresh', '刷新专家', () => load()),
                h('button.btn.btn-primary', { type: 'button', onclick: () => openForm(null) }, icon('plus'), '创建专家')),
            h('div.experts-toolbar', el.search, el.filter),
            h('div.experts-content', h('div.experts-list-pane', el.list, el.count), el.detail)));
    }

    function matching(a) {
        const q = state.query.trim().toLowerCase();
        if (q && ![a.name, a.description, ...(a.tags || [])].some(v => String(v || '').toLowerCase().includes(q))) return false;
        if (state.status === 'available') return isAvailable(a);
        if (state.status === 'unavailable') return !isAvailable(a);
        return !state.status || a.status === state.status;
    }

    async function load(preferred) {
        const seq = ++state.seq;
        if (!state.agents) el.list.replaceChildren(h('div.experts-message', { role: 'status' }, '正在加载专家…'));
        try {
            const data = await api.get('/api/agents');
            if (seq !== state.seq) return;
            if (!data || !Array.isArray(data.agents)) throw new Error('专家列表格式异常');
            state.agents = data.agents;
            const selected = preferred || state.selected;
            state.selected = state.agents.some(a => a.id === selected) ? selected : (state.agents[0] && state.agents[0].id) || '';
            renderList();
            if (state.selected) await select(state.selected);
            else { state.detail = null; renderDetail(); }
        } catch (error) {
            if (seq !== state.seq) return;
            if (!state.agents) el.list.replaceChildren(h('div.experts-message', { role: 'alert' }, '加载失败：' + errText(error),
                h('button.btn.btn-sm', { type: 'button', onclick: () => load() }, '重试')));
            else toast('加载专家失败：' + errText(error), 'error');
        }
    }

    function renderList() {
        if (!state.agents) return;
        const agents = state.agents.filter(matching);
        el.list.replaceChildren();
        if (!agents.length) el.list.appendChild(h('div.experts-message', state.agents.length ? '没有匹配的专家' : '暂无专家'));
        agents.forEach(a => el.list.appendChild(h('button.experts-item', { type: 'button', role: 'option', 'aria-selected': a.id === state.selected ? 'true' : 'false', onclick: () => select(a.id) },
            h('div.experts-item-head', h('span.experts-dot', { class: a.status || '' }), h('span.experts-item-name', a.name || a.id),
                h('span.experts-status', statusText(a)), !isAvailable(a) ? h('span.badge.warning', '不可对话') : null),
            h('div.experts-item-desc', { title: a.description || '暂无描述' }, a.description || '暂无描述'),
            h('div.experts-item-meta', { title: [a.model || '未配置模型', a.provider || '未配置提供商', (a.allowedTools || []).length ? a.allowedTools.length + ' 个工具' : '全部工具'].join(' · ') }, [a.model || '未配置模型', a.provider || '未配置提供商', (a.allowedTools || []).length ? a.allowedTools.length + ' 个工具' : '全部工具'].join(' · ')))));
        el.count.textContent = state.query || state.status ? `${agents.length} / ${state.agents.length} 个专家` : `共 ${state.agents.length} 个专家`;
    }

    async function select(id) {
        state.selected = id; state.detail = null; const seq = ++state.detailSeq;
        renderList();
        el.detail.replaceChildren(h('div.experts-message', { role: 'status' }, '正在加载详情…'));
        try {
            const data = await api.get(url(id));
            if (seq !== state.detailSeq || state.selected !== id) return;
            state.detail = data; renderDetail();
        } catch (error) {
            if (seq !== state.detailSeq) return;
            el.detail.replaceChildren(h('div.experts-message', { role: 'alert' }, '加载详情失败：' + errText(error),
                h('button.btn.btn-sm', { type: 'button', onclick: () => select(id) }, '重试')));
        }
    }

    function renderDetail() {
        const a = state.detail;
        if (!a) { el.detail.replaceChildren(h('div.experts-message', '选择专家查看详情')); return; }
        const tools = Array.isArray(a.allowedTools) && a.allowedTools.length ? a.allowedTools.join('、') : '全部工具';
        const facts = h('dl.experts-facts');
        const fact = (name, value) => facts.append(h('dt', name), h('dd', value || '未设置'));
        fact('模型', a.model); fact('提供商', a.provider); fact('工具权限', tools);
        fact('标签', Array.isArray(a.tags) && a.tags.length ? a.tags.join('、') : '无');
        fact('待处理消息', String(a.queueSize || 0));
        if (typeof a.averageScore === 'number') fact('平均评分', a.averageScore.toFixed(1));
        const more = iconButton('more', '专家更多操作', (event) => Desk.ui.menu(event.currentTarget, [
            { label: a.status === 'offline' ? '启用专家' : '停用专家', onClick: () => setOnline(a, a.status === 'offline') },
            { label: '删除专家', onClick: () => remove(a) },
        ], { align: 'right', minWidth: 160 }));
        Desk.ui.replace(el.detail,
            h('div.experts-detail-head', h('span.experts-dot', { class: a.status || '' }), h('span.experts-detail-title', a.name || a.id),
                h('span.experts-status', statusText(a)), h('button.btn.btn-sm', { type: 'button', onclick: () => openForm(a.id) }, icon('edit'), '编辑')),
            h('p.experts-detail-desc', a.description || '暂无描述'), facts,
            h('section.experts-prompt', h('strong', '身份提示词'), h('pre', a.systemPrompt || '未配置身份提示词')),
            !isAvailable(a) ? h('p.small.muted', '专家已离线或未配置身份提示词，暂时不能开启对话。') : null,
            h('div.experts-actions',
                h('button.btn.btn-primary', { type: 'button', disabled: !isAvailable(a), title: isAvailable(a) ? '与专家对话' : '专家已离线或未配置身份提示词', onclick: () => openChat(a) }, icon('chat'), '与专家对话'),
                h('button.btn', { type: 'button', onclick: () => openWorkspace(a) }, icon('folder'), '查看产出'),
                h('button.btn', { type: 'button', onclick: () => openQueue(a) }, icon('send'), '队列消息'), more));
    }

    async function once(key, task) {
        if (state.busy.has(key)) return;
        state.busy.add(key);
        try { await task(); } catch (error) { toast(errText(error), 'error', 5000); } finally { state.busy.delete(key); }
    }
    async function openChat(a) {
        await once('chat:' + a.id, async () => {
            const result = await api.post('/api/expert-sessions', { expertId: a.id, resume: true, source: 'expert_card' });
            if (!result || !result.sessionKey) throw new Error('无法打开专家对话：服务端未返回会话');
            Desk.nav('chat', { session: result.sessionKey });
        });
    }
    async function setOnline(a, online) {
        await once('status:' + a.id, async () => { await api.put(url(a.id) + (online ? '/online' : '/offline'), {}); await load(a.id); });
    }
    async function remove(a) {
        const ok = await confirm({ title: '删除专家', message: `确定删除「${a.name}」？此操作无法撤销。`, confirmLabel: '删除', danger: true });
        if (!ok) return;
        await once('delete:' + a.id, async () => { await api.del(url(a.id)); toast('专家已删除', 'success'); await load(); });
    }

    async function openForm(id) {
        await once('form:' + (id || 'new'), async () => {
            const [agent, models, providers] = await Promise.all([
                id ? api.get(url(id)) : Promise.resolve(null), api.get('/api/models'), api.get('/api/providers'),
            ]);
            const modelList = Array.isArray(models) ? models.filter(m => !['image', 'video'].includes(m.type || 'text')) : [];
            const providerList = Array.isArray(providers) ? providers : (providers && providers.providers) || [];
            const name = h('input.input', { 'aria-label': '名称', value: agent ? agent.name : '', maxlength: 128 });
            const desc = h('input.input', { 'aria-label': '描述', value: agent ? agent.description : '' });
            const provider = h('select.select', { 'aria-label': '提供商' }, h('option', { value: '' }, '请选择提供商'));
            const names = new Set(providerList.map(p => p.name).filter(Boolean));
            if (agent && agent.provider) names.add(agent.provider);
            names.forEach(n => provider.appendChild(h('option', { value: n }, n)));
            provider.value = agent ? agent.provider || '' : '';
            const model = h('select.select', { 'aria-label': '模型' });
            function refreshModels(selected) {
                model.replaceChildren(h('option', { value: '' }, '请选择模型'));
                modelList.filter(m => m.provider === provider.value).forEach(m => model.appendChild(h('option', { value: m.name }, m.name)));
                if (selected && ![...model.options].some(o => o.value === selected)) model.appendChild(h('option', { value: selected }, selected + '（未登记）'));
                model.value = selected || '';
            }
            refreshModels(agent && agent.model);
            provider.addEventListener('change', () => refreshModels(''));
            const prompt = h('textarea.textarea', { 'aria-label': '身份提示词', placeholder: '定义专家的职责、行为和沟通风格' });
            prompt.value = agent ? agent.systemPrompt || '' : '';
            const tags = h('input.input', { 'aria-label': '标签', value: agent && agent.tags ? agent.tags.join(', ') : '', placeholder: '用逗号分隔' });
            const error = h('div.experts-form-error.full', { role: 'alert' });
            const field = (label, input, full) => h('div.field', { class: full ? 'full' : '' }, h('label', label), input);
            const body = h('div.experts-form', field('名称 *', name), field('提供商 *', provider), field('模型 *', model),
                field('描述', desc), field('身份提示词 *', prompt, true), field('标签', tags, true), error);
            modal({ title: id ? '编辑专家' : '创建专家', body, wide: true, actions: [
                { label: '取消' }, { label: '保存专家', kind: 'primary', keepOpen: true, onClick: async (close) => {
                    const payload = { name: name.value.trim(), description: desc.value.trim(), provider: provider.value, model: model.value,
                        systemPrompt: prompt.value.trim(), tags: tags.value.split(/[,，]/).map(t => t.trim()).filter(Boolean) };
                    if (!/^[\u4e00-\u9fa5A-Za-z0-9]+$/.test(payload.name)) { error.textContent = '名称只能包含中英文和数字，不能为空。'; return; }
                    if (!payload.provider || !payload.model || !payload.systemPrompt) { error.textContent = '请选择提供商和模型，并填写身份提示词。'; return; }
                    error.textContent = '';
                    try {
                        const saved = id ? await api.put(url(id), payload) : await api.post('/api/agents', payload);
                        close(); toast(id ? '专家已更新' : '专家已创建', 'success'); await load(saved && saved.id || id);
                    } catch (e) { error.textContent = '保存失败：' + errText(e); }
                } },
            ] });
        });
    }

    async function openWorkspace(a) {
        await once('workspace:' + a.id, async () => {
            const path = a.workspacePath || '~/.glados/agents/' + a.id;
            const result = await api.get('/api/workspace/files?path=' + encodeURIComponent(path));
            const actual = result.path || path;
            const files = h('div.experts-files');
            if (result.exists === false) files.appendChild(h('div.small.muted', '目录不存在'));
            else if (!Array.isArray(result.files) || !result.files.length) files.appendChild(h('div.small.muted', '目录为空'));
            else result.files.forEach(f => files.appendChild(h('div', icon(f.type === 'directory' ? 'folder' : 'file'), ' ', f.name, f.size ? ' · ' + fmt.bytes(f.size) : '')));
            const copyPath = h('button.btn.btn-sm.btn-ghost', { type: 'button', onclick: async () => { try { await Desk.clipboard.writeText(actual); toast('路径已复制', 'success'); } catch (e) { toast('复制失败：' + errText(e), 'error'); } } }, icon('copy'), '复制路径');
            const body = h('div', h('div.small.muted', '工作空间路径'), h('div.row-actions', h('p', actual), copyPath), h('strong', '文件列表'), files);
            modal({ title: a.name + '的产出', body, wide: true, actions: [
                { label: '在文件管理器中打开', kind: 'primary', keepOpen: true, onClick: async () => { try { await api.post('/api/workspace/open', { path: actual }); } catch (e) { toast('打开失败：' + errText(e), 'error'); } } },
                { label: '关闭' },
            ] });
        });
    }
    async function openQueue(a) {
        await once('queue:' + a.id, async () => {
            const [conversation, queue] = await Promise.all([api.get(url(a.id) + '/conversation'), api.get(url(a.id) + '/queue')]);
            const history = h('div.experts-history');
            const entries = (Array.isArray(conversation.history) ? conversation.history : []).slice(-20).reverse();
            if (!entries.length) history.appendChild(h('div.small.muted', '暂无消息记录'));
            entries.forEach(m => history.appendChild(h('div', h('span.small.muted', (m.direction === 'in' ? '收到' : '发出') + (m.timestamp ? ' · ' + fmt.dateTime(m.timestamp) : '')), h('pre', m.content || ''))));
            const input = h('textarea.textarea.experts-queue-input', { 'aria-label': '队列消息内容', placeholder: '输入消息内容' });
            const error = h('div.experts-form-error', { role: 'alert' });
            const count = Array.isArray(queue.messages) ? queue.messages.length : (conversation.pendingCount || 0);
            modal({ title: a.name + '的队列消息', body: h('div', h('p.small.muted', `待处理 ${count} 条`), history, input, error), wide: true, actions: [
                { label: '关闭' }, { label: '发送', kind: 'primary', keepOpen: true, onClick: async (close) => {
                    const message = input.value.trim();
                    if (!message) { error.textContent = '消息内容不能为空'; return; }
                    try { await api.post(url(a.id) + '/message', { message }); close(); toast('消息已发送', 'success'); load(a.id); }
                    catch (e) { error.textContent = '发送失败：' + errText(e); }
                } },
            ] });
        });
    }
    Desk.registerPage('experts', { mount, onShow: () => load() });
})();
