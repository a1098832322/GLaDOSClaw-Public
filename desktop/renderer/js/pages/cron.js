// 定时任务页：三列状态看板（需求 §6.6）。
//
// 三列：运行中 / 待运行 · 需要处理 · 已停用
//   - 需要处理：启用且 lastStatus = error（或 timeout）的任务，失败自动上浮
//   - 列内排序：优先级 高→中→低，同优先级按 nextRunAtMs 升序
//
// 数据源：GET /api/cron（后端 CronHandler 已重写，返回 priority / permission(requested+effective)
//          / runs 摘要 / nextRunAtMs / lastStatus / successCount / failureCount 等新字段）
// 操作：运行 POST /api/cron/{id}/run · 启停 PUT /api/cron/{id}/enable ·
//       删除 DELETE /api/cron/{id} · 优先级 PUT /api/cron/{id}/priority
//
// 诚实性（§6.6.7）：权限区必须显示「沙箱仅限制写入范围，不限制读取」，禁用「完全隔离」等表述。
(function () {
    const Desk = window.Desk;
    const { h, replace, fmt, esc } = Desk.ui;
    const enc = encodeURIComponent;

    // ---------------------------------------------------------------- 常量
    const COLS = [
        { id: 'active', title: '运行中 / 待运行', dot: '', empty: '这一列没有任务' },
        { id: 'attention', title: '需要处理', dot: 'error', empty: '没有需要处理的任务' },
        { id: 'off', title: '已停用', dot: '', empty: '这一列没有任务' },
    ];
    const PRIO = {
        high: { label: '高', tone: 'error', rank: 0 },
        medium: { label: '中', tone: 'warning', rank: 1 },
        low: { label: '低', tone: 'muted', rank: 2 },
    };
    // 审批档位展示：需确认 / 自动 / 全自动；SMART 已迁移为 AUTO（曾智能）
    const PERM_LABEL = {
        MANUAL: '需确认', AUTO: '自动', FULL_AUTO: '全自动',
    };

    const S = {
        jobs: [],            // 后端返回的原始任务数组
        loaded: false,
        error: '',
        visible: false,
        inflight: false,
        draggingId: null,    // 拖拽中的任务 id
    };

    // ---------------------------------------------------------------- 工具
    const num = (v) => (Number.isFinite(Number(v)) ? Number(v) : 0);
    const clip = (s, n) => { s = String(s == null ? '' : s).replace(/\s+/g, ' ').trim(); return s.length > n ? s.slice(0, n) + '…' : s; };

    function pad2(n) { return String(n).padStart(2, '0'); }
    function nextLabel(ms) {
        if (!(ms > 0)) return null;
        const d = new Date(ms);
        if (Number.isNaN(d.getTime())) return null;
        const hm = `${pad2(d.getHours())}:${pad2(d.getMinutes())}`;
        const now = new Date();
        const startOfDay = (x) => new Date(x.getFullYear(), x.getMonth(), x.getDate()).getTime();
        const diffDays = Math.round((startOfDay(d) - startOfDay(now)) / 86400000);
        if (diffDays === 0) return `今天 ${hm}`;
        if (diffDays === 1) return `明天 ${hm}`;
        if (diffDays > 1 && diffDays < 7) return fmt.time(ms);
        return fmt.time(ms);
    }

    /** every Ns / 5 段 cron → 人话；认不出来如实说「自定义计划」，不猜语义 */
    function describeSchedule(raw) {
        const s = String(raw == null ? '' : raw).trim();
        if (!s) return { text: '未设置计划', raw: '' };
        const every = s.match(/^every\s+(\d+)\s*s$/i);
        if (every) {
            const sec = Number(every[1]);
            const t = sec && sec % 86400 === 0 ? `${sec / 86400} 天` : sec && sec % 3600 === 0 ? `${sec / 3600} 小时` : sec && sec % 60 === 0 ? `${sec / 60} 分钟` : `${sec} 秒`;
            return { text: `每 ${t}`, raw: s };
        }
        const at = s.match(/^at\s+(\d+)$/i);
        if (at) {
            const lbl = nextLabel(Number(at[1]));
            return { text: lbl ? `一次性（${lbl}）` : '一次性', raw: s };
        }
        const f = s.split(/\s+/);
        if (f.length !== 5) return { text: '自定义计划', raw: s };
        const [mi, hr, dom, mon, dow] = f;
        const step = mi.match(/^\*\/(\d+)$/);
        if (step && hr === '*' && dom === '*' && mon === '*' && dow === '*') return { text: `每 ${step[1]} 分钟`, raw: s };
        if (/^\d+$/.test(mi) && hr === '*' && dom === '*' && mon === '*' && dow === '*') return { text: `每小时第 ${mi} 分`, raw: s };
        const time = /^\d+$/.test(mi) && /^\d+$/.test(hr) ? `${pad2(hr)}:${pad2(mi)}` : null;
        if (time && dom === '*' && mon === '*' && dow === '*') return { text: `每天 ${time}`, raw: s };
        if (time && dom === '*' && mon === '*' && /^[0-7](,[0-7])*$/.test(dow)) {
            const names = ['周日', '周一', '周二', '周三', '周四', '周五', '周六', '周日'];
            return { text: `每${[...new Set(dow.split(',').map((d) => names[Number(d) % 7]))].join('、')} ${time}`, raw: s };
        }
        if (time && /^\d+$/.test(dom) && mon === '*' && dow === '*') return { text: `每月 ${dom} 日 ${time}`, raw: s };
        return { text: '自定义计划', raw: s };
    }

    function statusOf(job) {
        if (job.enabled === false) return { dot: '', text: '已停用', tone: 'muted', cls: 'is-off' };
        if (job.lastStatus === 'RUNNING') return { dot: 'busy', text: '运行中', tone: 'busy', cls: 'is-running' };
        if (job.lastStatus === 'error' || job.lastStatus === 'timeout') return { dot: 'error', text: '上次失败', tone: 'error', cls: 'is-error' };
        return { dot: 'success', text: '正常', tone: 'success', cls: '' };
    }

    function colOf(job) {
        if (job.enabled === false) return 'off';
        if (job.lastStatus === 'error' || job.lastStatus === 'timeout') return 'attention';
        return 'active';
    }

    function permLabel(job) {
        const p = (job && job.permission) || {};
        return PERM_LABEL[p.effectiveMode] || PERM_LABEL[p.requestedMode] || '自动';
    }

    function permBadge(job) {
        const p = (job && job.permission) || {};
        const eff = p.effectiveMode;
        const req = p.requestedMode;
        const label = PERM_LABEL[eff] || '自动';
        const tone = eff === 'FULL_AUTO' ? 'primary' : eff === 'MANUAL' ? 'warning' : '';
        // E1（完成定义第 30 项）：迁移任务必须与新建任务区分，迁移是放宽方向。
        const migrated = p.migratedFromSmart === true && eff === 'AUTO';
        const shown = migrated ? `${label}（曾智能）` : label;
        const title = `申请档位：${PERM_LABEL[req] || req || '继承全局'}；生效档位：${label}`
            + (migrated ? '；该任务由旧「智能」档迁移而来，行为已放宽为「自动」，可编辑权限改回「需确认」' : '');
        return h('span.badge', { class: tone, title }, shown);
    }

    // ---------------------------------------------------------------- 数据
    async function load() {
        if (S.inflight) return S.inflight;
        S.inflight = (async () => {
            try {
                const list = await Desk.api.get('/api/cron');
                S.jobs = (Array.isArray(list) ? list : []).filter((j) => j && j.id);
                S.error = '';
                S.loaded = true;
            } catch (err) {
                S.error = (err && err.message) || '加载失败';
            }
        })().finally(() => { S.inflight = null; });
        return S.inflight;
    }

    function sortJobs(jobs) {
        const prioRank = (j) => (PRIO[j.priority] || PRIO.medium).rank;
        return [...jobs].sort((a, b) => {
            const pr = prioRank(a) - prioRank(b);
            if (pr !== 0) return pr;
            const order = num(a.sortOrder) - num(b.sortOrder);
            if (order !== 0) return order;
            return num(a.nextRunAtMs) - num(b.nextRunAtMs);
        });
    }

    // ---------------------------------------------------------------- 操作
    async function doRun(job) {
        try {
            if (job.enabled === false) {
                const ok = await Desk.ui.confirm({
                    title: '启用并运行',
                    message: `「${job.name}」当前是停用状态。是否启用该任务并立即运行一次？`,
                    confirmLabel: '启用并运行', cancelLabel: '取消',
                });
                if (!ok) return;
                await Desk.api.put(`/api/cron/${enc(job.id)}/enable`, { enabled: true, revision: job.revision || 0 });
            }
            await Desk.api.post(`/api/cron/${enc(job.id)}/run`);
            Desk.ui.toast(`「${job.name}」已提交执行`, 'success');
        } catch (err) {
            Desk.ui.toast(`运行失败：${(err && err.message) || '未知错误'}`, 'error', 5000);
        } finally {
            await load();
            render();
        }
    }

    async function doToggle(job) {
        try {
            const enabled = job.enabled === false;
            await Desk.api.put(`/api/cron/${enc(job.id)}/enable`, { enabled, revision: job.revision || 0 });
            Desk.ui.toast(enabled ? '任务已启用' : '任务已暂停', 'success');
        } catch (err) {
            Desk.ui.toast(`操作失败：${(err && err.message) || '未知错误'}`, 'error', 5000);
        } finally {
            await load();
            render();
        }
    }

    async function doDelete(job) {
        try {
            const ok = await Desk.ui.confirm({
                title: '删除定时任务',
                message: `确定删除「${job.name}」？删除后不再按计划运行，且无法恢复。`,
                confirmLabel: '删除', danger: true,
            });
            if (!ok) return;
            await Desk.api.del(`/api/cron/${enc(job.id)}`);
            Desk.ui.toast('任务已删除', 'success');
        } catch (err) {
            Desk.ui.toast(`删除失败：${(err && err.message) || '未知错误'}`, 'error', 5000);
        } finally {
            await load();
            render();
        }
    }

    async function doPriority(job, priority) {
        try {
            await Desk.api.put(`/api/cron/${enc(job.id)}/priority`, { priority, revision: job.revision || 0 });
            Desk.ui.toast(`优先级已改为「${PRIO[priority].label}」`, 'success');
        } catch (err) {
            Desk.ui.toast(`调整优先级失败：${(err && err.message) || '未知错误'}`, 'error', 5000);
        } finally {
            await load();
            render();
        }
    }

    function openPrioMenu(anchor, job) {
        const items = ['high', 'medium', 'low'].map((p) => ({
            label: `优先级 ${PRIO[p].label}`,
            checked: (job.priority || 'high') === p,
            onClick: () => doPriority(job, p),
        }));
        Desk.ui.menu(anchor, items);
    }

    // ---------------------------------------------------------------- 卡片
    function prioBadge(p) {
        const def = PRIO[p] || PRIO.medium;
        return h('span.badge.cron-prio', { class: def.tone, title: `优先级：${def.label}` }, def.label);
    }

    function buildCard(job) {
        const st = statusOf(job);
        const sched = describeSchedule(job.schedule);
        const next = num(job.nextRunAtMs);
        const nextText = job.enabled === false ? '已停用，不会运行' : (next > 0 ? `下次 ${nextLabel(next)}` : '等待调度');

        const card = h('div.cron-card', { class: st.cls, dataset: { id: job.id }, draggable: 'true' },

            // 标题行：状态点 + 任务名（单行截断）+ 优先级徽章
            h('div.cron-card-top',
                h('span.dot', { class: st.tone }),
                h('span.cron-name.ellipsis', { title: job.name }, job.name || '未命名任务'),
                h('span.cron-spacer'),
                prioBadge(job.priority)),

            // 描述：任务内容，最多 2 行截断
            job.message ? h('div.cron-msg', { title: job.message }, job.message) : null,

            // 元信息：下次执行 · 权限 · 调度表达式
            h('div.cron-meta',
                h('span', nextText),
                h('span.cron-sep', '·'),
                h('span.cron-perm', permBadge(job)),
                h('span.cron-sep', '·'),
                h('code.mono', { title: sched.raw }, sched.text)),

            // 操作条：运行/编辑/优先级（左）；启停/删除（右）
            h('div.cron-actions',
                h('button.btn.btn-sm', { type: 'button', title: '立即运行', onclick: (e) => { e.stopPropagation(); doRun(job); } },
                    h('span', { html: Desk.icon('play') }), '运行'),
                h('button.btn.btn-sm', { type: 'button', title: '编辑任务', onclick: (e) => { e.stopPropagation(); openEdit(job); } },
                    h('span', { html: Desk.icon('edit') }), '编辑'),
                h('button.btn.btn-sm', { type: 'button', title: '调整优先级', onclick: (e) => { e.stopPropagation(); openPrioMenu(e.currentTarget, job); } },
                    h('span', { html: Desk.icon('grip-vertical') }), '优先级'),
                h('span.cron-spacer'),
                h('button.btn.btn-sm.btn-ghost.btn-icon', { type: 'button', title: job.enabled === false ? '启用任务' : '暂停任务', onclick: (e) => { e.stopPropagation(); doToggle(job); } },
                    h('span', { html: Desk.icon(job.enabled === false ? 'play' : 'pause') })),
                h('button.btn.btn-sm.btn-danger.btn-icon', { type: 'button', title: '删除任务', onclick: (e) => { e.stopPropagation(); doDelete(job); } },
                    h('span', { html: Desk.icon('trash') })),
            ));

        // 拖拽：列内重排（写回优先级无跨列语义，需求 §6.6.2 的拖拽排序持久化为 priority 顺序；
        // 跨列拖动即改启停状态 —— 这里实现为跨列释放即切换 enabled）。
        card.addEventListener('dragstart', (e) => {
            S.draggingId = job.id;
            card.classList.add('is-dragging');
            e.dataTransfer.effectAllowed = 'move';
            try { e.dataTransfer.setData('text/plain', job.id); } catch (_) { /* 某些环境禁用 */ }
        });
        card.addEventListener('dragend', () => {
            S.draggingId = null;
            document.querySelectorAll('.cron-card').forEach((n) => n.classList.remove('is-dragging', 'is-drop-target'));
        });
        return card;
    }

    // ---------------------------------------------------------------- 渲染
    function renderColumn(col, jobs) {
        const list = col.list;
        const sorted = sortJobs(jobs);
        col.count.textContent = String(sorted.length);
        col.root.classList.toggle('is-empty', sorted.length === 0);
        col.emptyEl.hidden = sorted.length !== 0;
        replace(list, ...sorted.map((job) => buildCard(job)));
    }

    function render() {
        if (!ui) return;
        const unavailable = !S.loaded || !!S.error;
        const byCol = { active: [], attention: [], off: [] };
        S.jobs.forEach((j) => byCol[colOf(j)].push(j));
        COLS.forEach((c) => renderColumn(ui.cols[c.id], byCol[c.id]));

        ui.loading.hidden = S.loaded || !!S.error;
        ui.empty.hidden = !(S.loaded && !S.error && S.jobs.length === 0);
        ui.board.hidden = unavailable;
        if (S.error) {
            ui.errors.replaceChildren(Desk.ui.errorBox(`定时任务加载失败：${S.error}`),
                h('button.btn.btn-sm', { type: 'button', onclick: async () => { await load(); render(); } }, '重试'));
            ui.errors.hidden = false;
        } else {
            ui.errors.hidden = true;
            ui.errors.replaceChildren();
        }
        ui.refreshBtn.classList.toggle('is-spinning', !!S.inflight);
    }

    // ---------------------------------------------------------------- 新建/编辑弹层
    function openEdit(job) {
        const editing = !!job;
        const perm = (job && job.permission) || {};

        // 调度配置回填
        let kind = 'cron';
        let cronExpr = '0 9 * * *';
        let everyMinutes = 60;
        let atMs = '';
        if (job && job.schedule) {
            if (job.scheduleKind === 'EVERY' || /^every\s/.test(job.schedule || '')) {
                kind = 'every';
                const m = String(job.schedule || '').match(/^every\s+(\d+)\s*s$/i);
                everyMinutes = m ? Math.round(Number(m[1]) / 60) : 60;
            } else if (job.scheduleKind === 'AT' || /^at\s/.test(job.schedule || '')) {
                kind = 'at';
                const m = String(job.schedule || '').match(/^at\s+(\d+)$/i);
                if (m) atMs = String(m[1]);
            } else {
                cronExpr = job.schedule || '0 9 * * *';
            }
        }

        const nameInput = h('input.input', { type: 'text', value: job ? job.name : '', placeholder: '例如：每日行业资讯汇总', maxlength: '60' });
        const msgInput = h('textarea.textarea', { rows: '4', placeholder: '用自然语言描述任务，写清范围、输出格式和停止条件。' }, job ? (job.message || '') : '');
        const kindCards = ['cron', 'every', 'at'].map((k) => {
            const meta = { cron: ['重复', 'Cron 表达式'], every: ['间隔', '每 N 分钟'], at: ['一次性', '指定时刻'] }[k];
            return h('div.radio-card', { class: kind === k ? 'is-on' : '', dataset: { kind: k }, onclick: () => switchKind(k) },
                h('b', meta[0]), h('span', meta[1]));
        });
        const cronInput = h('input.input.mono', { type: 'text', value: cronExpr, placeholder: '分 时 日 月 周' });
        const everyInput = h('input.input', { type: 'number', value: String(everyMinutes), min: '1' });
        const atInput = h('input.input', { type: 'datetime-local' });
        const cronField = h('div.field', h('label', 'Cron 表达式'), cronInput, h('div.field-hint', '默认时区 Asia/Shanghai，可按任务单独指定。'));
        const everyField = h('div.field', h('label', '间隔（分钟）'), everyInput);
        const atField = h('div.field', h('label', '执行时刻'), atInput);

        const prioCards = ['high', 'medium', 'low'].map((p) => {
            const cur = job ? (job.priority || 'high') : 'high';
            const meta = { high: ['高', '同时到期时优先'], medium: ['中', '常规'], low: ['低', '有空再跑'] }[p];
            return h('div.radio-card', { class: cur === p ? 'is-on' : '', dataset: { prio: p }, onclick: () => selectPrio(p) },
                h('b', meta[0]), h('span', meta[1]));
        });
        let selPrio = job ? (job.priority || 'high') : 'high';

        // 权限下拉：继承全局 / 需确认 / 自动 / 全自动（只能比全局更严格）
        const permSelect = h('select.select', {},
            h('option', { value: 'inherit', selected: !perm.requestedMode || perm.requestedMode === 'inherit' }, '继承全局'),
            h('option', { value: 'MANUAL', selected: perm.requestedMode === 'MANUAL' }, '需确认'),
            h('option', { value: 'AUTO', selected: perm.requestedMode === 'AUTO' }, '自动（工作区内自治）'),
            h('option', { value: 'FULL_AUTO', selected: perm.requestedMode === 'FULL_AUTO' }, '全自动'));

        // 上下文：每次新会话 / 沿用会话
        const threadFresh = h('div.radio-card', { class: !job || (job.threadMode || 'fresh') === 'fresh' ? 'is-on' : '', dataset: { thread: 'fresh' }, onclick: () => selectThread('fresh') }, h('b', '每次新会话'), h('span', '不累积历史'));
        const threadPersist = h('div.radio-card', { class: job && job.threadMode === 'persist' ? 'is-on' : '', dataset: { thread: 'persist' }, onclick: () => selectThread('persist') }, h('b', '沿用会话'), h('span', '保留上下文'));
        let selThread = job ? (job.threadMode || 'fresh') : 'fresh';

        function switchKind(k) {
            kind = k;
            kindCards.forEach((c) => c.classList.toggle('is-on', c.dataset.kind === k));
            cronField.hidden = k !== 'cron';
            everyField.hidden = k !== 'every';
            atField.hidden = k !== 'at';
        }
        function selectPrio(p) {
            selPrio = p;
            prioCards.forEach((c) => c.classList.toggle('is-on', c.dataset.prio === p));
        }
        function selectThread(t) {
            selThread = t;
            threadFresh.classList.toggle('is-on', t === 'fresh');
            threadPersist.classList.toggle('is-on', t === 'persist');
        }

        const body = h('div',
            h('div.field', h('label', '任务名称'), nameInput),
            h('div.field', h('label', '要做什么'), msgInput),
            h('div.field', h('label', '触发方式'), h('div.radio-cards', kindCards)),
            cronField, everyField, atField,
            h('div.field', h('label', '优先级'), h('div.radio-cards', prioCards)),
            h('div.field', h('label', '权限'), permSelect, h('div.field-hint', '任务权限只能比全局更严格，不能借此提权。')),
            h('div.field', h('label', '上下文'), h('div.radio-cards', threadFresh, threadPersist)),
            h('div.notice', { style: { marginTop: '8px' } }, '沙箱仅限制写入范围，不限制读取。'),
        );

        switchKind(kind);
        if (kind === 'at' && atMs) { /* datetime-local 需本地时间格式化 */ const d = new Date(Number(atMs)); if (!Number.isNaN(d.getTime())) atInput.value = localDateTimeStr(d); }

        function buildPayload() {
            const name = nameInput.value.trim();
            const message = msgInput.value.trim();
            if (!name) { Desk.ui.toast('请填写任务名称', 'warning'); return null; }
            if (!message) { Desk.ui.toast('请填写「要做什么」', 'warning'); return null; }
            const payload = { name, message, threadMode: selThread, priority: selPrio };
            if (kind === 'cron') {
                const expr = cronInput.value.trim();
                if (!expr) { Desk.ui.toast('请填写 Cron 表达式', 'warning'); return null; }
                payload.cron = expr;
            } else if (kind === 'every') {
                const mins = Number(everyInput.value);
                if (!(mins >= 1)) { Desk.ui.toast('间隔分钟数需 ≥ 1', 'warning'); return null; }
                payload.everySeconds = Math.round(mins * 60);
            } else if (kind === 'at') {
                const ts = Date.parse(atInput.value);
                if (!Number.isFinite(ts)) { Desk.ui.toast('请选择执行时刻', 'warning'); return null; }
                payload.atMs = ts;
            }
            return payload;
        }

        // 权限提交：非继承 → PUT /permission；继承 → 编辑时 DELETE /permission（创建时无需）。
        async function submitPermission(jobId) {
            const chosen = permSelect.value;
            if (chosen === 'inherit') {
                if (editing) await Desk.api.del(`/api/cron/${enc(jobId)}/permission`, { revision: perm.revision || 0 });
                return;
            }
            const rev = editing ? (perm.revision || 0) : 0;
            await Desk.api.put(`/api/cron/${enc(jobId)}/permission`, { mode: chosen, revision: rev });
        }

        const m = Desk.ui.modal({
            title: editing ? '编辑任务' : '新建定时任务',
            body,
            wide: true,
            actions: [
                { label: '取消' },
                { label: editing ? '保存' : '创建', kind: 'primary', onClick: async (close) => {
                    const payload = buildPayload();
                    if (!payload) return;
                    try {
                        if (editing) {
                            payload.revision = job.revision || 0;
                            await Desk.api.put(`/api/cron/${enc(job.id)}`, payload);
                            await submitPermission(job.id);
                            Desk.ui.toast('任务已更新', 'success');
                        } else {
                            const created = await Desk.api.post('/api/cron', payload);
                            const newId = created && (created.id || created.jobId);
                            if (newId) await submitPermission(newId);
                            Desk.ui.toast('任务已创建', 'success');
                        }
                        close();
                    } catch (err) {
                        Desk.ui.toast(`${editing ? '保存' : '创建'}失败：${(err && err.message) || '未知错误'}`, 'error', 5000);
                    } finally {
                        await load();
                        render();
                    }
                } },
            ],
        });
    }

    function localDateTimeStr(d) {
        const pad = (n) => String(n).padStart(2, '0');
        return `${d.getFullYear()}-${pad(d.getMonth() + 1)}-${pad(d.getDate())}T${pad(d.getHours())}:${pad(d.getMinutes())}`;
    }

    // ---------------------------------------------------------------- 挂载
    let ui = null;

    function mount(root) {
        ui = { cols: {}, root };

        ui.refreshBtn = h('button.btn.btn-icon', { type: 'button', title: '刷新', 'aria-label': '刷新', html: Desk.icon('refresh') });
        ui.refreshBtn.addEventListener('click', async () => { await load(); render(); });
        ui.newBtn = h('button.btn.btn-primary', { type: 'button', onclick: () => openEdit(null) },
            h('span', { html: Desk.icon('plus') }), '新建任务');

        ui.errors = h('div', { hidden: true });
        ui.loading = h('div.tasks-loading', Desk.ui.loading('正在加载定时任务…'));
        ui.empty = h('div.tasks-empty', { hidden: true });

        const board = h('div.cron-board');
        ui.board = board;
        COLS.forEach((c) => {
            const count = h('span.cron-col-count.num', '0');
            const list = h('div.cron-col-list');
            const emptyEl = h('div.cron-col-empty', { hidden: true }, c.empty);
            const colRoot = h('section.cron-col', { dataset: { col: c.id } },
                h('div.cron-col-head',
                    c.dot ? h('span.dot', { class: c.dot }) : h('span.dot'),
                    h('span.cron-col-title', c.title),
                    count),
                list, emptyEl);
            colRoot.addEventListener('dragover', (e) => {
                if (!S.draggingId) return;
                e.preventDefault();
                e.dataTransfer.dropEffect = 'move';
            });
            colRoot.addEventListener('drop', async (e) => {
                e.preventDefault();
                const dragId = S.draggingId;
                if (!dragId) return;
                const job = S.jobs.find((j) => j.id === dragId);
                if (!job) return;
                // 跨列拖动 = 改变启停状态（§6.6.4 拖拽排序）
                const targetEnabled = c.id !== 'off';
                if ((job.enabled === false) === targetEnabled) {
                    const target = e.target.closest && e.target.closest('.cron-card');
                    if (target && target.dataset.id && target.dataset.id !== job.id) {
                        const visible = sortJobs(S.jobs.filter((j) => colOf(j) === c.id));
                        const index = Math.max(0, visible.findIndex((j) => j.id === target.dataset.id));
                        S.draggingId = null;
                        try {
                            await Desk.api.put(`/api/cron/${enc(job.id)}/order`, { order: index, revision: job.revision || 0 });
                            await load();
                            render();
                        } catch (err) {
                            Desk.ui.toast(`调整顺序失败：${(err && err.message) || '未知错误'}`, 'error');
                        }
                    } else {
                        S.draggingId = null;
                    }
                    return;
                }
                S.draggingId = null;
                doToggle(job);
            });
            ui.cols[c.id] = { root: colRoot, list, count, emptyEl };
            board.appendChild(colRoot);
        });

        const scroller = h('div.page-body.tasks-body', ui.errors, ui.loading, ui.empty, board);
        const titleEl = h('h1', '定时任务');
        // 定时任务页是 beta.10 之后新增的一级页面，标题上打 BETA 标记。
        Desk.ui.markBeta(titleEl, { title: '「定时任务」为测试版功能' });
        root.append(h('div.page.cron-page',
            h('div.page-header', titleEl, h('div.toolbar', ui.refreshBtn, ui.newBtn)),
            scroller));
        render();
    }

    Desk.registerPage('cron', {
        mount,
        onShow() {
            S.visible = true;
            load().finally(() => render());
        },
        onHide() {
            S.visible = false;
        },
    });
})();
