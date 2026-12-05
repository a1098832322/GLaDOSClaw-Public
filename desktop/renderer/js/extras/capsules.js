// 顶栏运行胶囊（需求 §7.0 / DSK-29 / 验收标准 7）：● 空闲 │ 模型 ▾ │ 审批 ▾ │ 任务 N │ 审计 ●
//
// 数据来源（全部是现有后端接口，不新增后端能力）：
//   模型      GET /api/config/model（当前默认模型）+ GET /api/models（列表）；切换 PUT /api/config/model {model}
//             语义：写的是全局配置 agent.model，即「新对话默认模型」，与 Gateway/CLI 共享；
//             对话页「本轮模型」是会话级覆盖，不在此处改动。
//   审批模式  GET /api/config/agent → security.approvalMode；切换 PUT /api/config/agent {security:{approvalMode}}
//             （后端没有 /api/security/policy 的读写接口，现有 Web 设置页也是走 /api/config/agent）
//   审计      GET /api/config/agent → security.auditAi.{enabled,model}；待审批数 GET /api/security/approvals
//   忙碌/任务 由对话页/任务页经 Desk.bus 推送：agent:busy(boolean)、tasks:count({running,queued,total})
//
// 事件契约：切换成功后 emit model:changed {name} / approval:changed {mode}；
// 同名事件的监听只更新显示，绝不再写后端，因此不会循环。
(function () {
    const Desk = window.Desk;
    const { h } = Desk.ui;

    const APPROVAL_MODES = Desk.approvalModes;
    const POLL_MS = 15000;

    const S = {
        online: true, // 后端是否运行（无桥时视为在线）
        busy: false,
        model: { name: '', state: 'loading' }, // state: loading | ok | error
        models: [],
        providers: [],
        approval: { mode: '', state: 'loading' },
        fileAccess: 'WORKSPACE_ONLY',
        chatAccess: null,
        audit: { enabled: false, model: '', pending: 0, state: 'loading' }, // state: loading | ok | error
        tasks: { running: 0, queued: 0, total: 0 },
    };
    const el = {};
    let started = false;
    let lastAll = 0;
    let modelRequest = 0;
    let configRequest = 0;

    const isRunning = () => !Desk.state.backend || Desk.state.backend.state === 'running';

    // ---------- 渲染 ----------
    function chevron() { return h('span.cap2-chev', { html: Desk.icon('chevron-down') }); }

    function build(container) {
        container.classList.add('cap2-root');
        container.setAttribute('role', 'toolbar');
        container.setAttribute('aria-label', '运行状态');

        el.busyDot = h('span.dot');
        el.busyText = h('span.cap2-value', '空闲');
        el.busy = h('button.capsule.cap2-cap', { type: 'button', dataset: { cap2: 'busy' }, onclick: () => Desk.backend.open() },
            el.busyDot, h('span.capsule-label.cap2-label', '后台'), el.busyText);

        el.modelValue = h('span.capsule-value', '—');
        el.model = h('button.capsule.cap2-cap', {
            type: 'button', dataset: { cap2: 'model' }, 'aria-haspopup': 'menu', onclick: () => openModelMenu(),
        }, h('span.capsule-label.cap2-label', '模型'), el.modelValue, chevron());

        el.approvalValue = h('span.capsule-value', '—');
        el.approval = h('button.capsule.cap2-cap', {
            type: 'button', dataset: { cap2: 'approval' }, 'aria-haspopup': 'menu', onclick: () => openApprovalMenu(),
        }, h('span.capsule-label.cap2-label', '审批'), el.approvalValue, chevron());

        el.tasksValue = h('span.capsule-value.num', '0');
        el.tasks = h('button.capsule.cap2-cap', {
            type: 'button', dataset: { cap2: 'tasks' }, onclick: () => Desk.nav('tasks'),
        }, h('span.cap2-ico', { html: Desk.icon('tasks') }), h('span.capsule-label.cap2-label', '任务'), el.tasksValue);

        el.auditDot = h('span.dot');
        el.auditCount = h('span.capsule-value.num.cap2-count', { hidden: true });
        el.audit = h('button.capsule.cap2-cap', {
            type: 'button', dataset: { cap2: 'audit' }, onclick: () => Desk.nav('settings', { tab: 'security', focus: 'audit' }),
        }, h('span.cap2-ico', { html: Desk.icon('shield') }), h('span.capsule-label.cap2-label', '审计'), el.auditDot, el.auditCount);

        container.append(el.busy, el.model, el.approval, el.tasks, el.audit);
    }

    function setAria(node, text) {
        node.title = text;
        node.setAttribute('aria-label', text);
    }

    function providerLabel(provider) {
        return (provider && provider.displayName && provider.displayName.trim()) || (provider && provider.name) || '';
    }

    function modelProviderLabel(model) {
        const provider = S.providers.find((x) => x.name === model.provider);
        return providerLabel(provider) || model.provider || '未知提供商';
    }

    function render() {
        // 忙碌 / 空闲 / 离线
        el.busyDot.className = 'dot' + (!S.online ? '' : S.busy ? ' busy' : ' success');
        el.busyText.textContent = !S.online ? '离线' : S.busy ? '忙碌' : '空闲';
        setAria(el.busy, (!S.online ? '后端未运行' : S.busy ? 'Agent 正在运行' : 'Agent 空闲') + '，点击管理后台服务');

        // 模型
        const m = S.model;
        let modelText = m.name;
        if (!S.online || m.state === 'error') modelText = '—';
        else if (m.state === 'loading') modelText = '…';
        else if (!m.name) modelText = '未配置';
        el.modelValue.textContent = modelText;
        el.model.classList.toggle('warn', S.online && m.state === 'ok' && !m.name);
        el.model.classList.toggle('degraded', !S.online || m.state === 'error');
        el.model.dataset.configured = m.name ? 'true' : 'false';
        const selectedModel = S.models.find((x) => x.name === m.name);
        const selectedProvider = selectedModel ? modelProviderLabel(selectedModel) : '';
        setAria(el.model, !S.online || m.state === 'error' ? '模型：无法读取（后端不可达），点击重试'
            : !m.name ? '模型：未配置，点击前往设置' : `新对话默认模型：${m.name}（${selectedProvider}，点击切换）`);

        // 审批
        const a = S.approval;
        const mode = APPROVAL_MODES.find((x) => x.id === a.mode);
        const access = Desk.currentPage === 'chat' && S.chatAccess ? S.chatAccess.value : S.fileAccess;
        const accessLabel = access === 'HOST_ACCESSIBLE' ? '允许外部' : '仅工作空间';
        el.approvalValue.textContent = !S.online || a.state === 'error' ? '—' : a.state === 'loading' ? '…' : (mode ? mode.label : a.mode || '—') + (access === 'HOST_ACCESSIBLE' ? ' · 允许外部' : '');
        el.approval.classList.toggle('danger', S.online && a.mode === 'FULL_AUTO');
        el.approval.classList.toggle('degraded', !S.online || a.state === 'error');
        el.approval.dataset.mode = a.mode || '';
        setAria(el.approval, !S.online || a.state === 'error' ? '审批模式：无法读取（后端不可达），点击重试'
            : `审批模式：${mode ? mode.tip : a.mode}；工作空间范围：${accessLabel}${Desk.currentPage === 'chat' && S.chatAccess && S.chatAccess.override ? '（本轮）' : '（全局默认）'}（点击切换）`);

        // 任务
        const t = S.tasks;
        el.tasksValue.textContent = String(t.running);
        setAria(el.tasks, `运行中任务 ${t.running}，排队 ${t.queued}（点击查看任务）`);
        el.tasks.classList.toggle('active', t.running > 0);

        // 审计
        const au = S.audit;
        let tone = ''; let text;
        if (!S.online || au.state === 'loading') { tone = ''; text = '审计状态未知'; }
        else if (au.state === 'error') { tone = 'error'; text = '审计状态读取失败'; }
        else if (!au.enabled) { tone = ''; text = '安全审计 AI 已关闭（点击前往设置）'; }
        else if (!au.model) { tone = 'warning'; text = '安全审计 AI 已开启但未配置模型'; }
        else if (au.pending > 0) { tone = 'warning'; text = `安全审计已开启，${au.pending} 项待审批（点击处理）`; }
        else { tone = 'success'; text = `安全审计已开启，无待审批（模型 ${au.model}）`; }
        el.auditDot.className = 'dot' + (tone ? ' ' + tone : '');
        el.audit.dataset.tone = tone || 'off';
        el.audit.classList.toggle('warn', tone === 'warning' && au.pending > 0);
        el.audit.classList.toggle('degraded', !S.online);
        el.auditCount.hidden = !(S.online && au.state === 'ok' && au.pending > 0);
        el.auditCount.textContent = String(au.pending);
        setAria(el.audit, text);
    }

    // ---------- 数据刷新（失败只降级，不弹错误） ----------
    async function refreshModel() {
        const request = ++modelRequest;
        try {
            const [cfg, list, providers] = await Promise.allSettled([Desk.api.get('/api/config/model'), Desk.api.get('/api/models'), Desk.api.get('/api/providers')]);
            if (request !== modelRequest) return;
            if (cfg.status === 'rejected' || list.status === 'rejected') throw new Error('模型配置读取失败');
            const modelConfig = cfg.status === 'fulfilled' ? cfg.value : null;
            const modelList = list.status === 'fulfilled' ? list.value : [];
            S.models = (Array.isArray(modelList) ? modelList : []).filter((x) => x && x.type !== 'image');
            S.providers = providers.status === 'fulfilled' && Array.isArray(providers.value) ? providers.value : [];
            const name = (modelConfig && modelConfig.model) || '';
            S.model = { name: S.models.some((x) => x.name === name) ? name : '', state: 'ok' };
        } catch (_) {
            if (request !== modelRequest) return;
            S.model = { name: S.model.name, state: 'error' };
        }
        render();
    }

    async function refreshConfig() {
        const request = ++configRequest;
        try {
            const cfg = await Desk.api.get('/api/config/agent');
            if (request !== configRequest) return;
            const sec = (cfg && cfg.security) || {};
            S.approval = { mode: sec.approvalMode || 'AUTO', state: 'ok' };
            S.fileAccess = sec.fileAccess || 'WORKSPACE_ONLY';
            const ai = sec.auditAi || {};
            S.audit = Object.assign({}, S.audit, { enabled: ai.enabled === true, model: ai.model || '', state: S.audit.state === 'error' ? 'loading' : 'ok' });
            if (S.audit.state === 'loading') S.audit.state = 'ok';
        } catch (_) {
            if (request !== configRequest) return;
            S.approval = { mode: S.approval.mode, state: 'error' };
            S.audit = Object.assign({}, S.audit, { state: 'error' });
        }
        render();
    }

    async function pendingCount() {
        if (Desk.security && typeof Desk.security.pendingApprovals === 'function') {
            const r = await Desk.security.pendingApprovals();
            if (Array.isArray(r)) return r.length;
            if (typeof r === 'number') return r;
            if (r && typeof r.count === 'number') return r.count;
            return 0;
        }
        const list = await Desk.api.get('/api/security/approvals');
        return Array.isArray(list) ? list.length : 0;
    }

    async function refreshPending() {
        try {
            S.audit.pending = await pendingCount();
            if (S.audit.state === 'error') S.audit.state = 'ok';
        } catch (e) {
            if (e && e.status === 403) S.audit.pending = 0; // 无 operator.read 权限：按 0 处理，不显示异常
            else S.audit.state = 'error';
        }
        render();
    }

    function refreshAll() {
        lastAll = Date.now();
        if (!S.online) return Promise.resolve();
        return Promise.all([refreshModel(), refreshConfig(), refreshPending()]);
    }

    function onBackend() {
        const was = S.online;
        S.online = isRunning();
        render();
        if (S.online && !was) refreshAll();
    }

    // ---------- 交互 ----------
    async function openModelMenu() {
        if (!S.online || S.model.state === 'error') { await refreshModel(); if (S.model.state === 'error') return; }
        if (!S.model.name && S.models.length === 0) { Desk.nav('settings', { tab: 'model' }); return; }
        await refreshModel(); // 打开前取最新，避免列表过期
        if (S.models.length === 0) { Desk.nav('settings', { tab: 'model' }); return; }
        const items = [{ head: '新对话默认模型' }];
        S.models.forEach((x) => items.push({
            label: x.name, searchText: [x.name, x.provider, modelProviderLabel(x), x.model].filter(Boolean).join(' '), sub: [modelProviderLabel(x), x.authorized === false ? '未授权' : ''].filter(Boolean).join(' · '),
            checked: x.name === S.model.name, disabled: x.authorized === false,
            onClick: () => switchModel(x.name),
        }));
        items.push({ sep: true }, { label: '管理模型…', searchable: false, onClick: () => Desk.nav('settings', { tab: 'model' }) });
        Desk.ui.menu(el.model, items, { align: 'left', minWidth: 300, search: '搜索模型或提供商' });
    }

    async function switchModel(name) {
        if (!name || name === S.model.name) return;
        try {
            await Desk.api.put('/api/config/model', { model: name });
            S.model = { name, state: 'ok' };
            render();
            Desk.bus.emit('model:changed', { name });
            Desk.ui.toast(`新对话默认模型已切换为 ${name}`, 'success');
        } catch (e) {
            Desk.ui.toast('切换模型失败：' + (e && e.message ? e.message : '未知错误'), 'error', 5000);
            refreshModel();
        }
    }

    async function openApprovalMenu() {
        if (!S.online || S.approval.state === 'error') { await refreshConfig(); if (S.approval.state === 'error') return; }
        const items = [{ head: '审批模式（全局默认）' }];
        APPROVAL_MODES.forEach((m) => items.push({
            label: m.label, sub: m.sub, checked: m.id === S.approval.mode, onClick: () => switchApproval(m.id),
        }));
        if (Desk.currentPage === 'chat' && S.chatAccess) {
            const lock = Desk.approvalModeScopeLock(S.chatAccess.effectiveMode || S.approval.mode);
            items.push({ sep: true }, { head: '本轮工作空间访问范围' },
                { label: '仅工作空间', checked: S.chatAccess.value === 'WORKSPACE_ONLY', disabled: !!lock, onClick: () => Desk.bus.emit('chat:set-workspace-access', 'WORKSPACE_ONLY') },
                { label: '允许读取工作空间外目录', sub: lock ? lock.hint : '仅本轮读取与目录查看', checked: S.chatAccess.value === 'HOST_ACCESSIBLE', disabled: !!lock, onClick: () => Desk.bus.emit('chat:set-workspace-access', 'HOST_ACCESSIBLE') });
            if (S.chatAccess.override) items.push({ sep: true }, { label: '工作空间范围跟随全局设置', onClick: () => Desk.bus.emit('chat:set-workspace-access', null) });
        }
        Desk.ui.menu(el.approval, items, { align: 'left', minWidth: 280 });
    }

    async function switchApproval(id) {
        if (!id || id === S.approval.mode) return;
        if (id === 'FULL_AUTO') {
            const ok = await Desk.ui.confirm({
                title: '切换到全自动模式？',
                message: '全自动模式下，AI 与子 Agent 的授权请求会全部自动放行，不再逐项确认。请仅在可信的任务与目录中使用。',
                confirmLabel: '切换到全自动模式', danger: true,
            });
            if (!ok) return;
        }
        try {
            const lock = Desk.approvalModeScopeLock(id);
            const patch = { approvalMode: id };
            // 全自动/自动的范围跟随模式强制写回（见 approval-modes.js），顶栏胶囊
            // 这个入口也要写，否则从这里切换模式时后端的 fileAccess 不会同步锁定。
            if (lock) patch.fileAccess = lock.forced;
            await Desk.api.put('/api/config/agent', { security: patch });
            S.approval = { mode: id, state: 'ok' };
            if (lock) S.fileAccess = lock.forced;
            render();
            Desk.bus.emit('approval:changed', { mode: id });
            Desk.ui.toast(`审批模式已切换为 ${APPROVAL_MODES.find((mode) => mode.id === id).label}`, 'success');
        } catch (e) {
            Desk.ui.toast('切换审批模式失败：' + (e && e.message ? e.message : '未知错误'), 'error', 5000);
            refreshConfig();
        }
    }

    // ---------- 初始化 ----------
    function init(container) {
        if (started || !container) return;
        started = true;
        build(container);
        S.online = isRunning();
        render();

        Desk.bus.on('agent:busy', (b) => { S.busy = Boolean(b); render(); });
        Desk.bus.on('chat:workspace-access', (access) => { S.chatAccess = access; render(); });
        Desk.bus.on('page', () => render());
        Desk.bus.on('tasks:count', (c) => {
            const n = (v) => (Number.isFinite(v) && v >= 0 ? v : 0);
            S.tasks = { running: n(c && c.running), queued: n(c && c.queued), total: n(c && c.total) };
            render();
        });
        // 同步显示：只改本地状态，不写后端
        Desk.bus.on('model:changed', (p) => {
            const name = p && p.name;
            if (typeof name !== 'string') return;
            if (name !== S.model.name) { S.model = { name, state: 'ok' }; render(); }
            if (!S.models.some((x) => x.name === name)) refreshModel(); // 新增模型后列表更新
        });
        Desk.bus.on('approval:changed', (p) => {
            const mode = p && p.mode;
            if (typeof mode === 'string' && mode !== S.approval.mode) { S.approval = { mode, state: 'ok' }; render(); }
        });
        Desk.bus.on('config:changed', ({ scopes }) => {
            if (!S.online) return;
            // Settings saves bypass navigation/focus throttling, including thinking and audit changes.
            if (scopes.includes('model')) refreshModel();
            if (scopes.includes('security')) refreshConfig();
        });
        Desk.bus.on('backend', onBackend);
        Desk.bus.on('focus', (f) => { if (f && S.online && Date.now() - lastAll > 3000) refreshAll(); });
        // 在设置页改过模型/审批/审计后回到别的页面时同步（节流 3s）
        Desk.bus.on('page', () => { if (S.online && Date.now() - lastAll > 3000) refreshAll(); });
        setInterval(() => {
            if (S.online && Desk.state.focused !== false && !document.hidden) refreshPending();
        }, POLL_MS);

        if (S.online) refreshAll();
    }

    Desk.capsules = { init, refresh: refreshAll };
})();
