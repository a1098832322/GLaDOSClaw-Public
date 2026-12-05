// 任务页（聚合视图，DSK-31 / DSK-36）。
//
// D12：前端聚合——并发调用现有 API，在客户端拼装统一任务模型，不依赖任何新增后端接口：
//   定时任务  GET /api/cron                     启停 PUT /api/cron/{id}/enable   删除 DELETE /api/cron/{id}
//   子代理    GET /api/subagents[/{id}]         取消 POST .../cancel             重试 POST .../retry
//   团队任务  GET /api/teams → GET /api/teams/{id}/tasks（看板）   操作 POST /api/teams/{id}/tasks/{taskId}
//   自动化    GET /api/collaboration/list[/{id}]（协同/工作流任务）  审批 POST .../{approve|reject|start}
//
// 任务 id 约定（深链 glados://task/<id>、?task=<id>）：
//   cron:<jobId>   subagent:<taskId>   team:<teamId>:<boardTaskId>   automation:<collabId>
//
// 文件结构：① 常量与状态 ② 各数据源适配（后端 → 统一任务模型）③ 聚合/轮询/计数/通知
//          ④ Desk.tasks 对外接口与后台计数 ⑤ 页面视图（列表、详情抽屉、操作）。
// ①–④ 在脚本加载时即生效：即使任务页从未被打开，顶栏「任务 N」胶囊也有数据。
(function () {
    const Desk = window.Desk;
    const { h, fmt } = Desk.ui;
    const enc = encodeURIComponent;

    // ---------------------------------------------------------------- ① 常量与状态
    const TYPES = {
        cron: { label: '定时', full: '定时任务', icon: 'clock' },
        subagent: { label: '子代理', full: '子代理', icon: 'bot' },
        team: { label: '团队', full: '团队任务', icon: 'users' },
        automation: { label: '自动化', full: '自动化', icon: 'cpu' },
    };
    const TYPE_KEYS = Object.keys(TYPES);
    const GROUPS = [
        { id: 'running', title: '运行中' },
        { id: 'queued', title: '排队' },
        { id: 'scheduled', title: '已计划' },
        { id: 'done', title: '已完成' },
    ];
    const STATUS_FILTERS = [
        ['all', '全部状态'], ['running', '运行中'], ['queued', '排队'], ['scheduled', '已计划'],
        ['done', '已完成'], ['problem', '失败 / 异常'],
    ];
    const ACTIONS = {
        cancel: '取消', pause: '暂停', resume: '恢复', retry: '重试', redo: '重新执行',
        start: '开始', approve: '批准', reject: '拒绝', delete: '删除',
    };
    const MAX_TEAMS = 24;          // 团队看板是 N+1 请求，限制扇出
    const DONE_PAGE = 30;          // 「已完成」分组一次最多展示条数
    const PARAM_RE = /^[A-Za-z0-9][A-Za-z0-9._:-]{0,127}$/; // 与主进程深链接参数白名单一致

    const CFG = { active: 3000, idle: 8000, background: 10000 }; // 轮询间隔（毫秒）；测试可调

    const S = {
        items: new Map(),        // id → 统一任务
        errors: {},              // 数据源 → 错误文案
        rounds: 0,               // 已完成的聚合轮数
        seeded: {},              // 数据源 → 已有一次成功快照（用于避免历史任务触发通知）
        prevGroup: new Map(),    // id → 上一轮分组
        notified: new Set(),
        counts: { running: 0, queued: 0, total: 0 },
        filter: { type: 'all', status: 'all' },
        visible: false,          // 任务页是否正显示
        enabled: false,          // 轮询循环是否在跑
        timer: null,
        inflight: null,
        inflightFull: false,
        listeners: new Set(),    // 视图订阅
        lastFullAt: 0,
    };

    // ---------------------------------------------------------------- ② 数据源适配
    const num = (v) => (Number.isFinite(Number(v)) ? Number(v) : 0);
    const clip = (s, n) => { s = String(s == null ? '' : s).replace(/\s+/g, ' ').trim(); return s.length > n ? s.slice(0, n) + '…' : s; };

    function pad2(n) { return String(n).padStart(2, '0'); }
    function clockSec(ts) { const d = new Date(ts); return Number.isNaN(d.getTime()) ? '—' : `${pad2(d.getHours())}:${pad2(d.getMinutes())}:${pad2(d.getSeconds())}`; }
    function sameDay(a, b) { return a.getFullYear() === b.getFullYear() && a.getMonth() === b.getMonth() && a.getDate() === b.getDate(); }
    /** 下次运行时间：今天/明天只显示时分，其余带日期 */
    function nextLabel(ms) {
        if (!(ms > 0)) return null;
        const d = new Date(ms);
        const now = new Date();
        const tomorrow = new Date(now.getTime() + 86400000);
        const hm = `${pad2(d.getHours())}:${pad2(d.getMinutes())}`;
        if (sameDay(d, now)) return `今天 ${hm}`;
        if (sameDay(d, tomorrow)) return `明天 ${hm}`;
        return fmt.time(d);
    }

    /** every Ns / 5 段 cron → 人话；认不出来就如实说「自定义计划」，不猜 */
    function describeSchedule(schedule) {
        const raw = String(schedule == null ? '' : schedule).trim();
        if (!raw) return { text: '未设置计划', raw: '', cron: false };
        const every = raw.match(/^every\s+(\d+)\s*s$/i);
        if (every) {
            const s = Number(every[1]);
            const t = s && s % 86400 === 0 ? `${s / 86400} 天` : s && s % 3600 === 0 ? `${s / 3600} 小时` : s && s % 60 === 0 ? `${s / 60} 分钟` : `${s} 秒`;
            return { text: `每 ${t}`, raw, cron: false };
        }
        const f = raw.split(/\s+/);
        if (f.length !== 5) return { text: '自定义计划', raw, cron: true };
        const [mi, hr, dom, mon, dow] = f;
        const step = mi.match(/^\*\/(\d+)$/);
        if (step && hr === '*' && dom === '*' && mon === '*' && dow === '*') return { text: `每 ${step[1]} 分钟`, raw, cron: true };
        if (/^\d+$/.test(mi) && hr === '*' && dom === '*' && mon === '*' && dow === '*') return { text: `每小时第 ${mi} 分`, raw, cron: true };
        const time = /^\d+$/.test(mi) && /^\d+$/.test(hr) ? `${pad2(hr)}:${pad2(mi)}` : null;
        if (time && dom === '*' && mon === '*' && dow === '*') return { text: `每天 ${time}`, raw, cron: true };
        if (time && dom === '*' && mon === '*' && /^[0-7](,[0-7])*$/.test(dow)) {
            const names = ['周日', '周一', '周二', '周三', '周四', '周五', '周六', '周日'];
            return { text: `每${[...new Set(dow.split(',').map((d) => names[Number(d) % 7]))].join('、')} ${time}`, raw, cron: true };
        }
        if (time && /^\d+$/.test(dom) && mon === '*' && dow === '*') return { text: `每月 ${dom} 日 ${time}`, raw, cron: true };
        return { text: '自定义计划', raw, cron: true };
    }

    const PHASE = {
        queued: '排队中', starting: '启动中', executing: '执行中', model_request: '等待模型响应', model_response: '模型已响应',
        tool_start: '调用工具', tool_end: '工具已返回', cancelling: '取消中', cancelled: '已取消', completed: '已完成', failed: '失败',
        execution_timeout: '执行超时', execution_timeout_stopping: '超时停止中', queue_timeout: '排队超时', budget_exceeded: '超出预算',
        quota_rejected: '配额不足', rejected: '已拒绝', recovery_required: '待人工确认', heartbeat: '运行中',
    };

    // 子代理状态机：QUEUED → STARTING → RUNNING → {SUCCEEDED | FAILED | CANCELLING → CANCELLED | TIMING_OUT → TIMED_OUT}
    //   TIMING_OUT / CANCELLING 是「已发停止信号、线程尚未停」的中间态，不是终态，仍归「运行中」。
    //   RECOVERY_REQUIRED 是终态（服务重启时未确认），需要人工核查后才能重试。
    const SUBAGENT_STATE = {
        QUEUED: ['queued', 'queued', '排队中', 'muted'],
        STARTING: ['running', 'running', '启动中', 'busy'],
        RUNNING: ['running', 'running', '运行中', 'busy'],
        CANCELLING: ['running', 'cancelling', '取消中', 'warning'],
        TIMING_OUT: ['running', 'timing_out', '超时停止中', 'warning'],
        SUCCEEDED: ['done', 'succeeded', '已完成', 'success'],
        FAILED: ['done', 'failed', '失败', 'error'],
        CANCELLED: ['done', 'cancelled', '已取消', 'muted'],
        TIMED_OUT: ['done', 'timedout', '已超时', 'error'],
        REJECTED: ['done', 'rejected', '已拒绝', 'error'],
        RECOVERY_REQUIRED: ['done', 'recovery', '待人工确认', 'warning'],
    };
    const SUBAGENT_RETRYABLE = new Set(['FAILED', 'CANCELLED', 'TIMED_OUT', 'REJECTED', 'RECOVERY_REQUIRED']);

    // 团队看板：PENDING/READY 排队；IN_PROGRESS/VERIFYING 运行；BLOCKED 需关注（归排队）；DONE/CANCELLED/FAILED 终态
    const TEAM_STATE = {
        PENDING: ['queued', 'queued', '待开始', 'muted'],
        READY: ['queued', 'queued', '待开始', 'muted'],
        BLOCKED: ['queued', 'blocked', '已阻塞', 'warning'],
        IN_PROGRESS: ['running', 'running', '进行中', 'busy'],
        VERIFYING: ['running', 'verifying', '验证中', 'busy'],
        DONE: ['done', 'succeeded', '已完成', 'success'],
        CANCELLED: ['done', 'cancelled', '已取消', 'muted'],
        FAILED: ['done', 'failed', '失败', 'error'],
    };

    // 协同任务（自动化）：DRAFT 草稿 → PLAN_PENDING 待审批 → APPROVED → QUEUED → RUNNING/VERIFYING → DONE/FAILED/CANCELLED；REJECTED
    const AUTO_STATE = {
        DRAFT: ['scheduled', 'draft', '草稿', 'muted'],
        PLAN_PENDING: ['queued', 'waiting', '待审批', 'warning'],
        APPROVED: ['queued', 'approved', '已批准，待启动', 'primary'],
        QUEUED: ['queued', 'queued', '排队中', 'muted'],
        BLOCKED: ['queued', 'blocked', '已阻塞', 'warning'],
        RUNNING: ['running', 'running', '运行中', 'busy'],
        VERIFYING: ['running', 'verifying', '验证中', 'busy'],
        DONE: ['done', 'succeeded', '已完成', 'success'],
        FAILED: ['done', 'failed', '失败', 'error'],
        REJECTED: ['done', 'rejected', '已拒绝', 'error'],
        CANCELLED: ['done', 'cancelled', '已取消', 'muted'],
    };
    const AUTO_MODE = { DISCUSS: '讨论', TASKS: '任务', WORKFLOW: '工作流' };

    function unwrap(map, key, fallbackLabel) {
        const v = map[key];
        return v ? { group: v[0], status: v[1], label: v[2], tone: v[3] } : { group: 'done', status: 'unknown', label: fallbackLabel || '未知状态', tone: 'muted' };
    }

    const SOURCES = {
        async cron() {
            const list = await Desk.api.get('/api/cron');
            return (Array.isArray(list) ? list : []).filter((j) => j && j.id).map((j) => {
                const sched = describeSchedule(j.schedule);
                const enabled = j.enabled !== false;
                const next = num(j.nextRun);
                return {
                    id: 'cron:' + j.id, type: 'cron', rawId: String(j.id), name: String(j.name || '未命名任务'),
                    group: 'scheduled', status: enabled ? 'scheduled' : 'paused', label: enabled ? '已计划' : '已暂停', tone: enabled ? 'primary' : 'muted',
                    sortTs: enabled && next > 0 ? -next : 0, // 已启用的按下次运行时间由近到远
                    meta: [sched.text, sched.cron && sched.raw && sched.text !== '自定义计划' ? { mono: sched.raw } : null,
                        enabled ? (next > 0 ? `下次 ${nextLabel(next)}` : '等待调度') : '已暂停，不会运行',
                        sched.text === '自定义计划' && sched.raw ? { mono: sched.raw } : null],
                    note: clip(j.message, 90),
                    actions: [enabled ? 'pause' : 'resume'], detailActions: ['delete'],
                    raw: { ...j, scheduleText: sched.text, enabled },
                };
            });
        },

        async subagent() {
            const list = await Desk.api.get('/api/subagents');
            const arr = Array.isArray(list) ? list : [];
            const retried = new Set(arr.map((t) => t.retryOf).filter(Boolean));
            return arr.filter((t) => t && t.taskId).map((t) => {
                const st = unwrap(SUBAGENT_STATE, t.state, t.state);
                const started = num(t.startedAt);
                const queued = num(t.queuedAt) || num(t.createdAt);
                const ended = num(t.endedAt);
                const created = num(t.createdAt) || queued;
                const actions = [];
                if (['QUEUED', 'STARTING', 'RUNNING'].includes(t.state)) actions.push('cancel');
                if (SUBAGENT_RETRYABLE.has(t.state) && !retried.has(t.taskId)) actions.push('retry');
                const meta = [];
                if (st.group === 'running') {
                    meta.push(PHASE[t.phase] && t.phase !== 'heartbeat' && PHASE[t.phase] !== st.label ? PHASE[t.phase] : null);
                    meta.push({ live: started > 0 ? started : queued, prefix: '已运行 ' });
                } else if (st.group === 'queued') {
                    meta.push({ live: queued, prefix: '已排队 ' });
                } else if (started > 0) {
                    meta.push(`耗时 ${fmt.duration(num(t.executionDurationMs))}`);
                }
                if (st.group === 'done' && ended > 0) meta.push(fmt.relative(ended));
                else meta.push(`创建于 ${fmt.time(created)}`);
                if (num(t.attempt) > 1) meta.push(`第 ${t.attempt} 次尝试`);
                if (retried.has(t.taskId) && SUBAGENT_RETRYABLE.has(t.state)) meta.push('已重试');
                if (t.teamId) meta.push('团队子代理');
                return {
                    id: 'subagent:' + t.taskId, type: 'subagent', rawId: String(t.taskId), name: String(t.label || '').trim() || `子代理任务 ${t.taskId}`,
                    ...st, sortTs: st.group === 'done' ? (ended || created) : (started || created),
                    startedAt: started, endedAt: ended, createdAt: created, meta,
                    retryAt: num(t.retryAfterMs) > 0 ? Date.now() + num(t.retryAfterMs) : 0, // 后端退避期内重试会被 409 拒绝
                    note: st.tone === 'error' || st.tone === 'warning' ? clip(t.failureDetail || '', 110) : '',
                    actions, detailActions: [], raw: t,
                };
            });
        },

        async team(prevItems) {
            const res = await Desk.api.get('/api/teams');
            const teams = (res && Array.isArray(res.teams) ? res.teams : []).filter((t) => t && t.id).slice(0, MAX_TEAMS);
            const boards = await Promise.all(teams.map((tm) => Desk.api.get(`/api/teams/${enc(tm.id)}/tasks`).then((b) => ({ tm, b }), (err) => ({ tm, err }))));
            const items = [];
            const failed = [];
            boards.forEach(({ tm, b, err }) => {
                if (err) {
                    failed.push(tm.name || tm.id);
                    (prevItems || []).filter((p) => p.raw && p.raw.teamId === tm.id).forEach((p) => items.push(p)); // 单团队失败：保留上次快照
                    return;
                }
                (b && Array.isArray(b.tasks) ? b.tasks : []).filter((t) => t && t.id).forEach((t) => {
                    const st = unwrap(TEAM_STATE, t.status, t.status);
                    const last = num(t.lastActivityAt) || num(t.createdAt);
                    const actions = [];
                    if (['PENDING', 'READY'].includes(t.status)) actions.push('start');
                    if (['PENDING', 'READY', 'IN_PROGRESS', 'VERIFYING', 'BLOCKED'].includes(t.status)) actions.push('cancel');
                    if (t.status === 'CANCELLED') actions.push('redo');
                    const subs = Array.isArray(t.subagents) ? t.subagents : [];
                    const meta = [tm.name || tm.id];
                    if (t.assignedName) meta.push(`负责 ${t.assignedName}`);
                    if (t.status === 'BLOCKED' && t.waitingName) meta.push(`等待 ${t.waitingName}`);
                    if (subs.length) meta.push(`${subs.length} 个子代理`);
                    if (last > 0) meta.push(st.group === 'done' ? fmt.relative(last) : `活跃于 ${fmt.relative(last)}`);
                    items.push({
                        id: `team:${tm.id}:${t.id}`, type: 'team', rawId: String(t.id), name: String(t.title || '').trim() || `团队任务 ${t.id}`,
                        ...st, sortTs: last, startedAt: num(t.createdAt), endedAt: st.group === 'done' ? last : 0, createdAt: num(t.createdAt),
                        meta, note: '', actions, detailActions: [], raw: { ...t, teamId: tm.id, teamName: tm.name || tm.id },
                    });
                });
            });
            return { items, warn: failed.length ? `${failed.length}/${teams.length} 个团队看板加载失败（${failed.slice(0, 3).join('、')}${failed.length > 3 ? '…' : ''}）` : '' };
        },

        async automation() {
            const res = await Desk.api.get('/api/collaboration/list');
            return (res && Array.isArray(res.records) ? res.records : []).filter((r) => r && r.id).map((r) => {
                const st = unwrap(AUTO_STATE, r.status, r.status);
                const created = num(r.createdAt);
                const actions = [];
                if (r.status === 'PLAN_PENDING') actions.push('approve', 'reject');
                if (r.status === 'APPROVED') actions.push('start');
                const detailActions = ['DRAFT', 'REJECTED', 'DONE', 'FAILED', 'CANCELLED'].includes(r.status) ? ['delete'] : [];
                return {
                    id: 'automation:' + r.id, type: 'automation', rawId: String(r.id), name: clip(r.goal, 48) || '协同任务',
                    ...st, sortTs: created, startedAt: created, endedAt: 0, createdAt: created,
                    meta: [AUTO_MODE[r.mode] || r.mode || null, created > 0 ? `创建于 ${fmt.time(created)}` : null],
                    note: '', actions, detailActions, raw: r,
                };
            });
        },
    };

    // ---------------------------------------------------------------- ③ 聚合 / 轮询 / 计数 / 通知
    function errText(err) { return (err && err.message) || '请求失败'; }

    function recount() {
        let running = 0, queued = 0;
        S.items.forEach((it) => { if (it.group === 'running') running++; else if (it.group === 'queued') queued++; });
        S.counts = { running, queued, total: S.items.size };
    }

    function deeplinkFor(id) { return PARAM_RE.test(id) ? `glados://task/${enc(id)}` : 'glados://open/tasks'; }

    function notifyTransitions(type, fresh) {
        fresh.forEach((it) => {
            const prev = S.prevGroup.get(it.id);
            if (prev === 'running' && it.group === 'done' && ['succeeded', 'failed', 'timedout', 'rejected'].includes(it.status)
                && !S.notified.has(it.id)) {
                S.notified.add(it.id);
                if (Desk.state.focused === false) {
                    Desk.notify('taskDone', it.status === 'succeeded' ? '任务已完成' : '任务失败', it.name, deeplinkFor(it.id));
                }
            }
        });
    }

    async function run(full) {
        const keys = full ? TYPE_KEYS : TYPE_KEYS.filter((k) => k !== 'cron'); // 后台仅统计：定时任务不会产生运行/排队计数
        const results = await Promise.all(keys.map((k) => {
            const prev = k === 'team' ? [...S.items.values()].filter((i) => i.type === 'team') : undefined;
            return SOURCES[k](prev).then((r) => ({ k, r }), (err) => ({ k, err }));
        }));
        results.forEach(({ k, r, err }) => {
            if (err) { S.errors[k] = errText(err); return; } // 失败只影响本类型：保留上次数据，显示局部错误条
            const items = Array.isArray(r) ? r : r.items;
            S.errors[k] = Array.isArray(r) ? '' : (r.warn || '');
            if (S.seeded[k]) notifyTransitions(k, items);
            S.seeded[k] = true;
            [...S.items.keys()].forEach((id) => { if (S.items.get(id).type === k) S.items.delete(id); });
            items.forEach((it) => S.items.set(it.id, it));
            items.forEach((it) => S.prevGroup.set(it.id, it.group));
        });
        S.rounds++;
        if (full) S.lastFullAt = Date.now();
        recount();
        Desk.bus.emit('tasks:count', { running: S.counts.running, queued: S.counts.queued, total: S.counts.total });
        S.listeners.forEach((fn) => { try { fn(); } catch (e) { console.error('[tasks] render', e); } });
    }

    function refresh({ full = true } = {}) {
        if (S.inflight) {
            if (!full || S.inflightFull) return S.inflight;
            return S.inflight.catch(() => {}).then(() => refresh({ full }));
        }
        S.inflightFull = full;
        S.inflight = run(full).finally(() => { S.inflight = null; });
        return S.inflight;
    }

    function nextDelay() {
        if (!S.visible) return CFG.background;
        const active = S.counts.running > 0 || S.counts.queued > 0;
        return active ? CFG.active : CFG.idle;
    }

    function schedule() {
        clearTimeout(S.timer);
        S.timer = null;
        if (!S.enabled) return;
        S.timer = setTimeout(async () => {
            S.timer = null;
            try { await refresh({ full: S.visible }); } catch (e) { console.warn('[tasks] poll', e); }
            schedule();
        }, nextDelay());
    }

    function startLoop() {
        S.enabled = true;
        refresh({ full: S.visible }).catch(() => {}).finally(schedule);
    }

    function stopLoop() {
        S.enabled = false;
        clearTimeout(S.timer);
        S.timer = null;
    }

    function backgroundReady() {
        const b = Desk.state.backend;
        const a = Desk.state.auth;
        return !!(b && b.state === 'running' && (!a || a.loggedIn || a.authEnabled === false));
    }

    /** 页面未显示时的后台计数轮询：仅 backend running 且已登录后才跑 */
    function syncBackground() {
        if (S.visible) return;
        if (backgroundReady()) { if (!S.enabled) startLoop(); } else stopLoop();
    }

    // ---------------------------------------------------------------- ④ 对外接口
    Desk.tasks = {
        /** 立即聚合一次；页面显示时为完整聚合，否则只统计计数 */
        refresh: () => refresh({ full: S.visible }),
        counts: () => ({ ...S.counts }),
        /** 当前聚合出的任务快照（只读） */
        list: () => [...S.items.values()].map((it) => ({ id: it.id, type: it.type, name: it.name, group: it.group, status: it.status })),
        open: (id) => Desk.nav('tasks', { task: id }),
        pollInfo: () => ({ mode: !S.enabled ? 'off' : S.visible ? 'full' : 'count', intervalMs: S.enabled ? nextDelay() : 0, inflight: !!S.inflight, rounds: S.rounds }),
        _cfg: CFG,
    };
    Desk.bus.on('ready', syncBackground);
    Desk.bus.on('backend', syncBackground);
    Desk.bus.on('auth', syncBackground);

    // ---------------------------------------------------------------- ⑤ 页面视图
    let ui = null; // mount 之后才有

    function parseTaskId(id) {
        const i = String(id || '').indexOf(':');
        return i < 0 ? { type: '', rest: '' } : { type: id.slice(0, i), rest: id.slice(i + 1) };
    }

    function liveText(el) {
        const since = Number(el.dataset.since);
        el.textContent = (el.dataset.prefix || '') + fmt.duration(Date.now() - since);
    }

    function metaNode(part) {
        if (part == null || part === '') return null;
        if (typeof part === 'string') return h('span', part);
        if (part.live) {
            const el = h('span.tasks-live.num', { dataset: { since: part.live, prefix: part.prefix || '' } });
            liveText(el);
            return el;
        }
        if (part.mono) return h('code.tasks-mono', part.mono);
        return null;
    }

    function metaRow(it, withStatus = true) {
        const row = h('div.tasks-meta');
        if (withStatus) row.append(h('span.tasks-status', h('span.dot', { class: it.tone === 'muted' ? '' : it.tone }), it.label));
        (it.meta || []).forEach((p) => {
            const n = metaNode(p);
            if (n) row.append(h('span.tasks-sep', '·'), n);
        });
        return row;
    }

    function sigOf(it) {
        const metaSig = (it.meta || []).map((p) => (p && typeof p === 'object' ? (p.mono || 'live') : (p || ''))).join('|');
        return [it.status, it.label, it.name, it.note, metaSig, (it.actions || []).join(','), it.retryAt > Date.now() ? 'wait' : '', ui.openId === it.id ? 'o' : ''].join('\u0001');
    }

    function visibleItems() {
        const { type, status } = S.filter;
        return [...S.items.values()].filter((it) => {
            if (type !== 'all' && it.type !== type) return false;
            if (status === 'all') return true;
            if (status === 'problem') return it.group === 'done' && (it.tone === 'error' || it.tone === 'warning');
            return it.group === status;
        });
    }

    function buildCard(it) {
        const def = TYPES[it.type];
        const card = h('div.tasks-card', { dataset: { id: it.id, type: it.type, group: it.group, status: it.status }, role: 'button', tabindex: '0', 'aria-label': `${def.full}：${it.name}，${it.label}` },
            h('div.tasks-card-main',
                h('div.tasks-card-head',
                    h('span.badge.tasks-type', { html: Desk.icon(def.icon) }, def.label),
                    h('span.tasks-card-name.ellipsis', { title: it.name }, it.name)),
                metaRow(it),
                it.note ? h('div.tasks-note.ellipsis', { title: it.note }, it.note) : null),
            h('div.tasks-card-actions',
                h('button.btn.btn-sm.btn-ghost', { type: 'button', dataset: { action: 'view' }, onclick: (e) => { e.stopPropagation(); openDetail(it.id); } }, '查看'),
                ...(it.actions || []).map((a) => actionButton(it, a))));
        card.addEventListener('click', () => openDetail(it.id));
        card.addEventListener('keydown', (e) => {
            if ((e.key === 'Enter' || e.key === ' ') && e.target === card) { e.preventDefault(); openDetail(it.id); }
        });
        return card;
    }

    function actionButton(it, action) {
        const danger = action === 'cancel' || action === 'reject' || action === 'delete';
        const waitMs = action === 'retry' && it.retryAt ? it.retryAt - Date.now() : 0;
        const btn = h('button.btn.btn-sm', {
            type: 'button', class: danger ? 'tasks-btn-warn' : '', dataset: { action },
            disabled: waitMs > 0, title: waitMs > 0 ? `后端退避中，约 ${Math.ceil(waitMs / 1000)} 秒后可重试` : null,
        }, ACTIONS[action]);
        btn.addEventListener('click', (e) => { e.stopPropagation(); Desk.ui.busy(btn, () => perform(it, action)); });
        return btn;
    }

    // ----- 操作
    async function perform(it, action) {
        const id = encodeURIComponent(it.rawId);
        try {
            let msg = '';
            if (it.type === 'cron') {
                if (action === 'delete') {
                    if (!await Desk.ui.confirm({ title: '删除定时任务', message: `确定删除「${it.name}」？删除后不再按计划运行，且无法恢复。`, confirmLabel: '删除', danger: true })) return;
                    await Desk.api.del(`/api/cron/${id}`);
                    msg = '定时任务已删除';
                } else {
                    const enabled = action === 'resume';
                    await Desk.api.put(`/api/cron/${id}/enable`, { enabled });
                    msg = enabled ? '定时任务已恢复' : '定时任务已暂停';
                }
            } else if (it.type === 'subagent') {
                if (action === 'cancel') {
                    if (!await Desk.ui.confirm({ title: '取消子代理', message: `确定取消「${it.name}」？正在执行的工作会被中止。`, confirmLabel: '取消任务', cancelLabel: '再想想', danger: true })) return;
                    const r = await Desk.api.post(`/api/subagents/${id}/cancel`);
                    msg = r && r.accepted === false ? '任务已结束，无需取消' : '已发出取消请求';
                } else if (action === 'retry') {
                    const recovery = it.raw.state === 'RECOVERY_REQUIRED';
                    if (recovery && !await Desk.ui.confirm({
                        title: '确认恢复任务', confirmLabel: '确认后重试',
                        message: '该任务在服务重启时未确认终态。请先核查它是否已经产生外部副作用，并确认本次重试安全、可重复执行。',
                    })) return;
                    const key = (window.crypto && crypto.randomUUID) ? crypto.randomUUID() : `${Date.now()}-${Math.random()}`;
                    await Desk.api.post(`/api/subagents/${id}/retry`, { idempotencyKey: key, recoveryConfirmed: recovery });
                    msg = '已创建重试任务';
                }
            } else if (it.type === 'team') {
                if (action === 'cancel' && !await Desk.ui.confirm({ title: '取消团队任务', message: `确定取消「${it.name}」？其下的子代理也会一并取消。`, confirmLabel: '取消任务', cancelLabel: '再想想', danger: true })) return;
                const r = await Desk.api.post(`/api/teams/${enc(it.raw.teamId)}/tasks/${id}`, { action });
                msg = (r && r.message) || '操作已完成';
            } else if (it.type === 'automation') {
                if (action === 'delete') {
                    if (!await Desk.ui.confirm({ title: '删除协同任务', message: '确定删除这条协同任务记录？', confirmLabel: '删除', danger: true })) return;
                    await Desk.api.del(`/api/collaboration/${id}`);
                    msg = '已删除';
                } else {
                    if (action === 'reject' && !await Desk.ui.confirm({ title: '拒绝计划', message: '确定拒绝这份协同计划？', confirmLabel: '拒绝', danger: true })) return;
                    await Desk.api.post(`/api/collaboration/${id}/${action}`);
                    msg = action === 'approve' ? '已批准' : action === 'reject' ? '已拒绝' : '已启动';
                }
            }
            Desk.ui.toast(msg, 'success');
            if (action === 'delete' && ui.openId === it.id) closeDetail();
            await refresh({ full: true });
        } catch (err) {
            Desk.ui.toast(`${ACTIONS[action] || '操作'}失败：${errText(err)}`, 'error', 5000);
        }
    }

    // ----- 列表渲染（按 id 做增量更新，避免 3 秒一次的全量重绘打断悬停/焦点）
    function render() {
        if (!ui) return;
        const hasData = S.rounds > 0;
        const items = visibleItems();
        renderErrors();
        ui.refreshBtn.classList.toggle('is-spinning', !!S.inflight && S.inflightFull);

        const all = S.items.size;
        const showEmpty = hasData && items.length === 0;
        ui.loading.hidden = hasData;
        ui.empty.hidden = !showEmpty;
        if (showEmpty) renderEmpty(all > 0);

        const byGroup = {};
        GROUPS.forEach((g) => { byGroup[g.id] = []; });
        items.forEach((it) => byGroup[it.group].push(it));
        GROUPS.forEach((g) => {
            const list = byGroup[g.id].sort((a, b) => b.sortTs - a.sortTs);
            const sec = ui.groups[g.id];
            sec.root.hidden = list.length === 0;
            sec.count.textContent = String(list.length);
            let shown = list;
            let hiddenCount = 0;
            if (g.id === 'done' && list.length > ui.doneLimit) { shown = list.slice(0, ui.doneLimit); hiddenCount = list.length - shown.length; }
            sec.more.hidden = hiddenCount === 0;
            sec.more.textContent = `显示更多（还有 ${hiddenCount} 项）`;
            syncCards(sec, shown);
        });
        if (ui.openId) refreshDrawerHeader();
    }

    function syncCards(sec, shown) {
        const keep = new Set(shown.map((i) => i.id));
        [...sec.cards.keys()].forEach((id) => {
            if (!keep.has(id)) { sec.cards.get(id).el.remove(); sec.cards.delete(id); }
        });
        shown.forEach((it, idx) => {
            const sig = sigOf(it);
            let rec = sec.cards.get(it.id);
            if (!rec || rec.sig !== sig) {
                const el = buildCard(it);
                if (ui.openId === it.id) el.classList.add('is-open');
                if (rec) { if (rec.el.classList.contains('is-flash')) el.classList.add('is-flash'); rec.el.replaceWith(el); }
                rec = { el, sig };
                sec.cards.set(it.id, rec);
            }
            const at = sec.list.children[idx];
            if (at !== rec.el) sec.list.insertBefore(rec.el, at || null);
        });
    }

    function renderErrors() {
        const entries = TYPE_KEYS.filter((k) => S.errors[k]);
        const sig = entries.map((k) => k + S.errors[k]).join('\u0001');
        if (sig === ui.errSig) return;
        ui.errSig = sig;
        ui.errors.replaceChildren(...entries.map((k) => h('div.error-box.tasks-srcerr', { role: 'alert', dataset: { source: k } },
            h('span.tasks-srcerr-text', `${TYPES[k].full}加载失败：${S.errors[k]}`),
            h('button.btn.btn-sm', { type: 'button', onclick: () => refresh({ full: true }) }, '重试'))));
    }

    function renderEmpty(filtered) {
        ui.empty.replaceChildren(filtered
            ? Desk.ui.empty({
                icon: 'search', title: '没有符合筛选条件的任务', desc: '换个类型或状态试试。',
                action: h('button.btn.btn-sm', { type: 'button', onclick: () => { S.filter = { type: 'all', status: 'all' }; syncFilterControls(); render(); } }, '清除筛选'),
            })
            : Desk.ui.empty({
                icon: 'tasks', title: '还没有任务',
                desc: '在对话里让 GLaDOS 创建定时任务、派生子代理，或发起团队协作，它们会自动出现在这里。',
                action: h('button.btn.btn-sm', { type: 'button', onclick: () => Desk.nav('chat') }, '去对话'),
            }));
    }

    function syncFilterControls() {
        if (!ui) return;
        ui.typeSelect.value = S.filter.type;
        ui.statusSelect.value = S.filter.status;
    }

    // ----- 详情抽屉
    function openDetail(id) {
        const it = S.items.get(id);
        if (!it) return;
        ui.openId = id;
        ui.drawerToken++;
        ui.detail = null;
        ui.drawer.hidden = false;
        ui.root.classList.add('tasks-has-drawer');
        markOpen();
        renderDrawer(it, null, true);
        loadDetail(it);
        ui.closeBtn.focus({ preventScroll: true });
    }

    function closeDetail() {
        if (!ui || !ui.openId) return;
        ui.openId = null;
        ui.drawerToken++;
        ui.drawer.hidden = true;
        ui.root.classList.remove('tasks-has-drawer');
        markOpen();
    }

    function markOpen() {
        GROUPS.forEach((g) => ui.groups[g.id].cards.forEach((rec, id) => {
            rec.el.classList.toggle('is-open', id === ui.openId);
        }));
        // sig 含 open 标记，用于强制下次重绘不必要；这里直接改 class 即可
    }

    async function loadDetail(it) {
        const token = ui.drawerToken;
        try {
            let detail = null;
            if (it.type === 'subagent') detail = await Desk.api.get(`/api/subagents/${enc(it.rawId)}`);
            else if (it.type === 'automation') detail = await Desk.api.get(`/api/collaboration/${enc(it.rawId)}`);
            if (token !== ui.drawerToken) return;
            ui.detail = detail;
            ui.detailError = '';
        } catch (err) {
            if (token !== ui.drawerToken) return;
            ui.detail = null;
            ui.detailError = errText(err);
        }
        const cur = S.items.get(it.id) || it;
        renderDrawer(cur, ui.detail, false);
    }

    /** 轮询后：运行中任务的详情（事件/输出）随之刷新 */
    function refreshDrawerHeader() {
        const it = S.items.get(ui.openId);
        if (!it) { ui.drawerBody.dataset.gone = '1'; return; }
        const live = it.group === 'running' || it.group === 'queued';
        const sig = sigOf(it);
        if (sig === ui.drawerSig && !live) return;
        if (live && (it.type === 'subagent' || it.type === 'automation')) loadDetail(it);
        else renderDrawer(it, ui.detail, false);
    }

    function kv(rows) {
        const dl = h('dl.tasks-kv');
        rows.filter((r) => r && r[1] !== null && r[1] !== undefined && r[1] !== '').forEach(([k, v]) => {
            dl.append(h('dt', k), h('dd', v instanceof Node ? v : String(v)));
        });
        return dl;
    }

    function section(title, ...children) {
        return h('section.tasks-dsec', h('div.section-title', title), ...children);
    }

    function textBlock(text) { return h('pre.tasks-pre', text); }

    function mdBlock(text) {
        const el = h('div.md.tasks-md');
        Desk.md.mount(el, String(text || ''));
        return el;
    }

    function detailSections(it, d) {
        const r = it.raw || {};
        const out = [];
        if (it.type === 'cron') {
            out.push(kv([
                ['状态', it.label], ['计划', r.scheduleText], ['表达式', r.schedule ? h('code.tasks-mono', r.schedule) : ''],
                ['下次运行', num(r.nextRun) > 0 ? fmt.time(r.nextRun) : (r.enabled ? '等待调度' : '已暂停')],
            ]));
            out.push(section('发送给智能体的消息', textBlock(r.message || '（空）')));
            out.push(h('div.notice.small', '定时任务每次运行的历史与输出，后端暂未提供查询接口；如需查看，请到对应对话/通道的会话记录中查找。'));
        } else if (it.type === 'subagent') {
            const t = Object.assign({}, r, d || {});
            out.push(kv([
                ['状态', it.label], ['阶段', PHASE[t.phase] || t.phase], ['创建于', num(t.createdAt) ? fmt.time(t.createdAt) : ''],
                ['开始', num(t.startedAt) ? fmt.time(t.startedAt) : ''], ['结束', num(t.endedAt) ? fmt.time(t.endedAt) : ''],
                ['耗时', num(t.startedAt) ? fmt.duration(it.group === 'running' ? Date.now() - num(t.startedAt) : num(t.executionDurationMs)) : ''],
                ['尝试次数', num(t.attempt) > 1 ? `第 ${t.attempt} 次` : ''], ['重试自', t.retryOf || ''],
                ['所属团队', t.teamId || ''], ['Token', num(t.tokenUsage) ? fmt.number(num(t.tokenUsage)) : ''],
            ]));
            if (t.failureDetail) out.push(Desk.ui.errorBox(t.failureDetail));
            if (it.status === 'timing_out') out.push(h('div.notice.small', '已超过允许的执行时长，正在等待执行线程停止；停止后会进入「已超时」。'));
            const events = Array.isArray(t.events) ? t.events : [];
            if (events.length) {
                out.push(section(`执行轨迹（${events.length}）`, h('ol.tasks-events', events.slice(-200).map((e) => h('li',
                    h('span.tasks-ev-time.num', clockSec(e.timestamp)),
                    h('span.tasks-ev-state', PHASE[e.phase] || e.state || ''),
                    h('span.tasks-ev-sum', e.summary || ''))))));
            }
            if (t.result) {
                out.push(section('输出', mdBlock(t.result),
                    t.resultTruncated ? h('div.small.faint', `输出已截断，共 ${fmt.number(num(t.resultTotalChars))} 字符。`) : null));
            } else if (it.group !== 'done' && !events.length) {
                out.push(h('div.small.muted', '任务尚无输出，完成后会显示在这里。'));
            }
        } else if (it.type === 'team') {
            const subs = Array.isArray(r.subagents) ? r.subagents : [];
            out.push(kv([
                ['状态', it.label], ['团队', r.teamName], ['负责人', r.assignedName], ['等待', r.waitingName],
                ['创建于', num(r.createdAt) ? fmt.time(r.createdAt) : ''], ['最近活动', num(r.lastActivityAt) ? fmt.time(r.lastActivityAt) : ''],
                ['依赖', (r.dependsOn || []).join('、')],
            ]));
            if ((r.acceptanceCriteria || []).length) out.push(section('验收标准', h('ul.tasks-list', r.acceptanceCriteria.map((c) => h('li', String(c))))));
            if ((r.expectedArtifacts || []).length) out.push(section('预期产物', h('ul.tasks-list', r.expectedArtifacts.map((c) => h('li', String(c))))));
            const ev = Object.entries(r.evidence || {});
            if (ev.length) out.push(section('验证证据', kv(ev.map(([k, v]) => [k, String(v)]))));
            if (subs.length) {
                out.push(section(`关联子代理（${subs.length}）`, h('div.tasks-links', subs.map((s) => {
                    const sid = 'subagent:' + s.taskId;
                    return h('button.btn.btn-sm.btn-ghost', { type: 'button', disabled: !S.items.has(sid), onclick: () => openDetail(sid) },
                        `${s.label || s.taskId} · ${(SUBAGENT_STATE[s.state] || [])[2] || s.state}`);
                }))));
            }
        } else if (it.type === 'automation') {
            const t = Object.assign({}, r, d || {});
            out.push(kv([
                ['状态', it.label], ['标题', t.title], ['模式', AUTO_MODE[t.mode] || t.mode], ['创建于', num(t.createdAt) ? fmt.time(t.createdAt) : ''],
                ['参与者', Array.isArray(t.participants) ? t.participants.join('、') : ''], ['团队', t.teamId || ''],
            ]));
            out.push(section('目标', textBlock(t.goal || '（空）')));
            if (t.result) out.push(section('结果', mdBlock(t.result)));
            const msgs = Array.isArray(t.messages) ? t.messages : [];
            if (msgs.length) {
                out.push(section(`讨论记录（${msgs.length}）`, h('ol.tasks-events', msgs.slice(-100).map((m) => h('li',
                    h('span.tasks-ev-state', String(m.agentName || m.agentId || m.role || m.from || '')),
                    h('span.tasks-ev-sum', clip(m.content || m.text || m.message || '', 400)))))));
            }
        }
        return out;
    }

    function renderDrawer(it, detail, loading) {
        ui.drawerSig = sigOf(it);
        const def = TYPES[it.type];
        const scroll = ui.drawerBody.scrollTop;
        ui.drawerTitle.replaceChildren(h('span.badge.tasks-type', { html: Desk.icon(def.icon) }, def.label),
            h('span.tasks-drawer-name', { title: it.name }, it.name));
        ui.drawerStatus.replaceChildren(metaRow({ ...it, meta: [] }));
        const body = [];
        if (loading) body.push(h('div.tasks-dloading', h('span.spinner'), h('span.small.muted', '加载详情…')));
        else if (ui.detailError && (it.type === 'subagent' || it.type === 'automation')) body.push(Desk.ui.errorBox(`详情加载失败：${ui.detailError}`));
        body.push(...detailSections(it, detail));
        ui.drawerBody.replaceChildren(...body);
        ui.drawerBody.scrollTop = scroll;
        ui.drawerBody.dataset.gone = S.items.has(it.id) ? '' : '1';
        ui.drawerFoot.replaceChildren(...[...(it.actions || []), ...(it.detailActions || [])].map((a) => actionButton(it, a)));
    }

    // ----- 深链接定位
    async function focusTask(raw) {
        let id = String(raw || '');
        try { id = decodeURIComponent(id); } catch (_) { /* 保持原样 */ }
        if (!id) return;
        if (!S.items.has(id)) await refresh({ full: true }).catch(() => {});
        const it = S.items.get(id);
        if (!it) { Desk.ui.toast('未找到该任务，它可能已被清理', 'warning'); return; }
        // 被筛选挡住或排在「显示更多」之后：自动放开，不让用户自己去找
        const hidden = !visibleItems().some((x) => x.id === id);
        if (hidden) { S.filter = { type: 'all', status: 'all' }; syncFilterControls(); }
        const doneIdx = [...S.items.values()].filter((x) => x.group === 'done').sort((a, b) => b.sortTs - a.sortTs).findIndex((x) => x.id === id);
        if (doneIdx >= ui.doneLimit) ui.doneLimit = doneIdx + 1;
        render();
        openDetail(id);
        const rec = ui.groups[it.group] && ui.groups[it.group].cards.get(id);
        if (rec) {
            rec.el.scrollIntoView({ block: 'center' });
            rec.el.classList.add('is-flash');
            setTimeout(() => rec.el.classList.remove('is-flash'), 2400);
        }
    }

    // ----- 挂载
    function mount(root) {
        ui = { root, openId: null, drawerToken: 0, detail: null, detailError: '', drawerSig: '', errSig: '', doneLimit: DONE_PAGE, groups: {}, ticker: null };

        ui.typeSelect = h('select.select.tasks-select', { 'aria-label': '按类型筛选', dataset: { filter: 'type' } },
            h('option', { value: 'all' }, '全部类型'), ...TYPE_KEYS.map((k) => h('option', { value: k }, TYPES[k].full)));
        ui.statusSelect = h('select.select.tasks-select', { 'aria-label': '按状态筛选', dataset: { filter: 'status' } },
            STATUS_FILTERS.map(([v, l]) => h('option', { value: v }, l)));
        ui.typeSelect.addEventListener('change', () => { S.filter.type = ui.typeSelect.value; render(); });
        ui.statusSelect.addEventListener('change', () => { S.filter.status = ui.statusSelect.value; render(); });
        ui.refreshBtn = h('button.btn.btn-icon.tasks-refresh', { type: 'button', title: '刷新', 'aria-label': '刷新', html: Desk.icon('refresh'), dataset: { action: 'refresh' } });
        ui.refreshBtn.addEventListener('click', async () => { await refresh({ full: true }).catch(() => {}); render(); });

        ui.errors = h('div.tasks-errors');
        ui.loading = h('div.tasks-loading', Desk.ui.loading('正在汇总任务…'));
        ui.empty = h('div.tasks-empty', { hidden: true });
        const groupEls = GROUPS.map((g) => {
            const count = h('span.tasks-group-count.num', '0');
            const list = h('div.list.tasks-list-col');
            const more = h('button.btn.btn-sm.btn-ghost.tasks-more', { type: 'button', hidden: true, onclick: () => { ui.doneLimit += DONE_PAGE; render(); } });
            const rootEl = h('section.tasks-group', { dataset: { group: g.id }, hidden: true },
                h('div.section-title.tasks-group-title', h('span', g.title), count), list, more);
            ui.groups[g.id] = { root: rootEl, list, count, more, cards: new Map() };
            return rootEl;
        });

        ui.drawerTitle = h('div.tasks-drawer-title');
        ui.drawerStatus = h('div.tasks-drawer-status');
        ui.closeBtn = h('button.btn.btn-ghost.btn-icon.btn-sm', { type: 'button', title: '关闭（Esc）', 'aria-label': '关闭详情', html: Desk.icon('x'), onclick: closeDetail });
        ui.drawerBody = h('div.tasks-drawer-body');
        ui.drawerFoot = h('div.tasks-drawer-foot');
        ui.drawer = h('aside.tasks-drawer', { hidden: true, role: 'complementary', 'aria-label': '任务详情' },
            h('div.tasks-drawer-head', h('div.tasks-drawer-headmain', ui.drawerTitle, ui.drawerStatus), ui.closeBtn),
            ui.drawerBody, ui.drawerFoot);

        ui.scroller = h('div.page-body.tasks-body', ui.errors, ui.loading, ui.empty, ...groupEls);
        root.append(h('div.page.tasks-page',
            h('div.page-header', h('h1', '任务'),
                h('div.toolbar.tasks-toolbar', ui.typeSelect, ui.statusSelect, ui.refreshBtn)),
            ui.scroller, ui.drawer));
        root.addEventListener('keydown', (e) => { if (e.key === 'Escape' && ui.openId && !document.querySelector('.modal-backdrop')) closeDetail(); });
        S.listeners.add(render);
        render();
    }

    function startTicker() {
        stopTicker();
        ui.ticker = setInterval(() => {
            ui.root.querySelectorAll('.tasks-live').forEach(liveText);
        }, 1000);
    }
    function stopTicker() { if (ui && ui.ticker) { clearInterval(ui.ticker); ui.ticker = null; } }

    Desk.registerPage('tasks', {
        mount,
        onShow(params) {
            S.visible = true;
            S.enabled = true;
            syncFilterControls();
            render();
            startTicker();
            refresh({ full: true }).catch(() => {}).finally(() => { render(); schedule(); });
            if (params && params.task) focusTask(params.task);
        },
        onHide() {
            S.visible = false;
            stopTicker();
            // 回到后台计数模式（完整聚合的轮询随之停止）
            clearTimeout(S.timer);
            S.timer = null;
            S.enabled = false;
            syncBackground();
        },
        onDeepLink(link) {
            if (link && link.kind === 'task' && link.param) focusTask(link.param);
        },
    });
})();
