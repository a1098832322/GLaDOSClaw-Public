// 对话页 · Agent 活动面板（右栏）：本轮工具调用时间线 / 文件变更 + diff 预览 / 子代理状态。
// 数据源：聊天 SSE 流的 TOOL_START / TOOL_END / SUBAGENT_* 事件（历史会话回放用 executionEvents）。
// 注意：流里的工具参数每个值被后端截断为 500 字符，因此 diff 预览可能不完整（会标注「已截断」）。
(function () {
    const Desk = window.Desk;
    const { h, fmt } = Desk.ui;
    const parts = (Desk.chatParts = Desk.chatParts || {});

    const FILE_TOOLS = { write_file: 'write', edit_file: 'edit' };
    const TRUNC_MARK = '…（内容过长已截断）';
    const MAX_RESULT = 4000;
    const TOOL_COLLAPSE_LIMIT = 5;
    const FILE_COLLAPSE_LIMIT = 5;
    const WORKSPACE_COLLAPSED_KEY = 'glados.desktop.chat.workspaceCollapsed';
    const ACTIVITY_SECTIONS = ['tools', 'files', 'subagents'];

    function newModel() {
        return {
            tools: [], files: [], subagents: [], turnStartedAt: Date.now(), toolsExpanded: false, filesExpanded: false,
            sectionState: Object.fromEntries(ACTIVITY_SECTIONS.map((key) => [key, { expanded: true, manual: false }])),
            sectionActivity: Object.fromEntries(ACTIVITY_SECTIONS.map((key) => [key, 0])),
            activitySequence: 0, latestSection: 'tools',
        };
    }

    function ensureModelState(model) {
        if (!model.sectionState) model.sectionState = {};
        if (!model.sectionActivity) model.sectionActivity = {};
        ACTIVITY_SECTIONS.forEach((key) => {
            if (!model.sectionState[key]) model.sectionState[key] = { expanded: true, manual: false };
            if (!Number.isFinite(model.sectionActivity[key])) model.sectionActivity[key] = 0;
        });
        if (!Number.isFinite(model.activitySequence)) model.activitySequence = 0;
        if (!model.latestSection) model.latestSection = 'tools';
        return model;
    }

    function touchSection(model, key) {
        ensureModelState(model);
        model.activitySequence += 1;
        model.sectionActivity[key] = model.activitySequence;
        model.latestSection = key;
        return model.activitySequence;
    }

    function parseArgs(args) {
        if (!args) return {};
        if (typeof args === 'string') { try { return JSON.parse(args); } catch (_) { return {}; } }
        return args;
    }

    function stripTrunc(text) {
        const s = String(text == null ? '' : text);
        return s.endsWith(TRUNC_MARK) ? { text: s.slice(0, -TRUNC_MARK.length), truncated: true } : { text: s, truncated: false };
    }

    function applyDeletions(model, tool, data, sequence) {
        if (!data || !Array.isArray(data.deletedPaths)) return;
        tool.workspaceDeletions = data;
        data.deletedPaths.forEach((path, index) => {
            if (typeof path !== 'string' || !path) return;
            const id = `${tool.id}:deleted:${index}`;
            if (!model.files.some((file) => file.id === id)) model.files.push({
                id, path, op: 'delete', status: 'ok', updatedAt: sequence,
            });
        });
    }

    /** 把一个流事件合并进活动模型；返回是否有变化。 */
    function applyEvent(model, ev) {
        if (!model || !ev) return false;
        ensureModelState(model);
        switch (ev.type) {
            case 'TOOL_START': {
                const id = ev.activityId || `${ev.tool}-${model.tools.length}`;
                if (model.tools.some((t) => t.id === id)) return false;
                const args = parseArgs(ev.args);
                const sequence = touchSection(model, FILE_TOOLS[ev.tool] && args.path ? 'files' : 'tools');
                const tool = { id, name: ev.tool || 'unknown', args, status: 'running', start: ev.timestamp || Date.now(), end: 0, result: '', updatedAt: sequence };
                model.tools.push(tool);
                const op = FILE_TOOLS[tool.name];
                if (op && args.path) {
                    const after = stripTrunc(op === 'edit' ? args.new_text : args.content);
                    const before = stripTrunc(op === 'edit' ? args.old_text : '');
                    model.files.push({
                        id, path: String(args.path), op, status: 'running',
                        before: before.text, after: after.text, truncated: before.truncated || after.truncated,
                        updatedAt: sequence,
                    });
                }
                return true;
            }
            case 'TOOL_END': {
                const id = ev.activityId;
                const tool = (id && model.tools.find((t) => t.id === id))
                    || model.tools.find((t) => t.name === ev.tool && t.status === 'running');
                if (!tool) return false;
                const file = model.files.find((f) => f.id === tool.id);
                const sequence = touchSection(model, file ? 'files' : 'tools');
                tool.status = ev.success === false ? 'fail' : 'ok';
                tool.end = ev.timestamp || Date.now();
                tool.result = String(ev.result || '').slice(0, MAX_RESULT);
                tool.updatedAt = sequence;
                if (file) { file.status = tool.status; file.updatedAt = sequence; }
                applyDeletions(model, tool, ev.workspaceDeletions, sequence);
                return true;
            }
            case 'SUBAGENT_START': {
                const taskId = ev.taskId || '';
                if (!taskId || model.subagents.some((s) => s.taskId === taskId)) return false;
                const sequence = touchSection(model, 'subagents');
                model.subagents.push({
                    taskId, label: ev.label || String(ev.task || '').slice(0, 40) || '子代理',
                    state: 'RUNNING', phase: ev.phase || '', model: [ev.providerName, ev.actualModel].filter(Boolean).join(' / '),
                    updatedAt: sequence,
                });
                return true;
            }
            case 'SUBAGENT_CONTENT': {
                const sub = model.subagents.find((s) => s.taskId === ev.taskId);
                if (!sub) return false;
                sub.updatedAt = touchSection(model, 'subagents');
                sub.phase = ev.phase || sub.phase;
                return true;
            }
            case 'SUBAGENT_END': {
                const sub = model.subagents.find((s) => s.taskId === ev.taskId);
                if (!sub) return false;
                sub.updatedAt = touchSection(model, 'subagents');
                sub.state = ev.success === false ? 'FAILED' : 'SUCCEEDED';
                sub.phase = ev.phase || sub.phase;
                return true;
            }
            default:
                return false;
        }
    }

    /** 用 /api/subagents 的快照校正已见子代理的状态。 */
    function mergeSubagentSnapshot(model, tasks) {
        ensureModelState(model);
        let changed = false;
        (tasks || []).forEach((t) => {
            const sub = model.subagents.find((s) => s.taskId === t.taskId);
            if (sub && t.state && sub.state !== t.state) {
                sub.updatedAt = touchSection(model, 'subagents');
                sub.state = t.state; sub.phase = t.phase || sub.phase; changed = true;
            }
        });
        return changed;
    }

    /** 从最后一条用户消息恢复最近一轮；开始/结束事件按 activityId 合并。 */
    function fromHistory(model, messages) {
        ensureModelState(model);
        let lastUser = -1;
        messages.forEach((m, i) => { if (m.role === 'user') lastUser = i; });
        messages.slice(lastUser + 1).forEach((m) => {
            (m.executionEvents || []).forEach((e) => {
                const status = /fail|error|cancel|timed/i.test(e.status || '') ? 'fail'
                    : /success|succeed|complete/i.test(e.status || '') ? 'ok' : 'unknown';
                const id = e.activityId || e.eventId || `h-${model.tools.length}`;
                if (e.kind === 'subagent') {
                    const sequence = touchSection(model, 'subagents');
                    let sub = model.subagents.find((s) => s.taskId === id);
                    if (!sub) { sub = { taskId: id, label: e.label || '子代理' }; model.subagents.push(sub); }
                    sub.state = status === 'fail' ? 'FAILED' : status === 'ok' ? 'SUCCEEDED' : 'UNKNOWN';
                    sub.phase = e.phase || ''; sub.updatedAt = sequence;
                    return;
                }
                if (e.kind && e.kind !== 'tool' && e.kind !== 'skill') return;
                const sequence = touchSection(model, e.fileChange && e.fileChange.path ? 'files' : 'tools');
                let tool = model.tools.find((t) => t.id === id);
                if (!tool) { tool = { id, name: e.label || 'tool', args: {}, start: e.startedAt || e.timestamp || 0 }; model.tools.push(tool); }
                Object.assign(tool, { argsText: e.argsSummary || tool.argsText || '', status, end: e.endedAt || 0,
                    result: String(e.resultSummary || tool.result || '').slice(0, MAX_RESULT), updatedAt: sequence });
                applyDeletions(model, tool, e.workspaceDeletions, sequence);
                if (e.fileChange && e.fileChange.path) {
                    let file = model.files.find((f) => f.id === id);
                    if (!file) { file = { id }; model.files.push(file); }
                    Object.assign(file, e.fileChange, { status, updatedAt: sequence });
                } else {
                    const file = model.files.find((f) => f.id === id);
                    if (file) { file.status = status; file.updatedAt = sequence; }
                }
            });
        });
        return model;
    }

    // ---------------- 渲染 ----------------
    function statusIcon(status) {
        if (status === 'running') return h('span.spinner.chat-act-spin', { title: '执行中' });
        if (status === 'unknown') return h('span.chat-act-ico', { html: Desk.icon('alert'), title: '结果待确认' });
        if (status === 'fail') return h('span.chat-act-ico.fail', { html: Desk.icon('x'), title: '失败' });
        return h('span.chat-act-ico.ok', { html: Desk.icon('check'), title: '完成' });
    }

    function toolDuration(t) {
        if (t.status === 'running') return '运行中…';
        if (t.status === 'unknown') return '结果待确认';
        if (t.start && t.end && t.end >= t.start) return fmt.duration(t.end - t.start);
        return '';
    }

    function activityTime(ts) {
        const value = fmt.dateTime(ts);
        return value === '—' ? value : value.slice(-8);
    }

    function toolTitle(tool) {
        return ({
            read_file: '读取文件', write_file: '写入文件', edit_file: '编辑文件',
            list_dir: '扫描工作空间', search: '搜索文件', grep: '搜索文件内容',
            exec: '执行命令', run_command: '执行命令',
        }[tool.name] || tool.name || '执行工具');
    }

    function toolContext(tool) {
        const args = tool.args || {};
        return String(args.path || args.command || args.cmd || tool.argsText || '').replace(/\s+/g, ' ').trim();
    }

    function activityStatus(status) {
        return status === 'running' ? '进行中' : status === 'fail' ? '失败' : status === 'unknown' ? '待确认' : '已完成';
    }

    function activityStatusClass(status) {
        return status === 'running' ? 'running' : status === 'fail' ? 'fail' : status === 'unknown' ? 'unknown' : 'ok';
    }

    function diffLines(f) {
        const lines = [];
        if (f.op === 'edit') {
            String(f.before).split('\n').forEach((l) => lines.push(['del', l]));
            String(f.after).split('\n').forEach((l) => lines.push(['add', l]));
        } else {
            String(f.after).split('\n').forEach((l) => lines.push(['add', l]));
        }
        return lines;
    }

    function diffStats(f) {
        const del = f.op === 'edit' && f.before ? String(f.before).split('\n').length : 0;
        const add = f.after ? String(f.after).split('\n').length : 0;
        return { add, del };
    }

    function createPanel({ onToggle } = {}) {
        const body = h('div.chat-act-body');
        const title = h('div.chat-act-title', h('span', 'Agent 活动'), h('span.chat-act-sub.faint.small', ''));
        const closeBtn = h('button.btn.btn-ghost.btn-icon.btn-sm', {
            type: 'button', title: '收起活动面板', 'aria-label': '收起活动面板', html: Desk.icon('chevron-right'),
            onclick: () => onToggle && onToggle(),
        });
        const el = h('aside.chat-act', { 'aria-label': 'Agent 活动面板' }, h('div.chat-act-head', title, closeBtn), body);
        let current = null;
        let busy = false;
        let raf = 0;
        let fitRaf = 0;
        let workspaceKey = '';
        let workspaceState = 'idle';
        let workspaceSummary = null;
        let workspaceError = '';
        let workspaceRequest = 0;
        let defaultWorkspacePaths = [];
        let defaultWorkspaceState = 'idle';
        let defaultWorkspaceRequest = 0;
        // 首次进入活动面板时默认收起，用户手动切换后的选择仍由 localStorage 保留。
        let workspaceCollapsed = true;
        try {
            const saved = localStorage.getItem(WORKSPACE_COLLAPSED_KEY);
            if (saved !== null) workspaceCollapsed = saved === 'true';
        } catch (_) { /* 使用默认折叠状态 */ }

        function activitySection(model, key, label, count, content, footer) {
            const state = ensureModelState(model).sectionState[key];
            const body = h('div.chat-act-sec-body', { hidden: !state.expanded }, content, footer);
            const toggle = h('button.chat-act-sec-head.chat-act-sec-toggle', {
                type: 'button', 'aria-expanded': String(state.expanded), dataset: { activitySectionToggle: key },
                onclick: () => {
                    state.expanded = !state.expanded;
                    state.manual = true;
                    renderNow(model, { busy });
                },
            }, h('span', label), count ? h('span.badge', String(count)) : null,
                h('span.chat-act-sec-toggle-icon', { html: Desk.icon(state.expanded ? 'chevron-down' : 'chevron-right') }));
            return h('section.chat-act-sec.chat-act-activity-sec', { dataset: { activitySection: key } }, toggle, body);
        }

        function workspaceApi(path) {
            return workspaceKey ? path + (path.includes('?') ? '&' : '?') + 'sessionKey=' + encodeURIComponent(workspaceKey) : path;
        }

        function workspaceName(path) {
            const value = String(path || '').replace(/[\\/]+$/, '');
            return value.split(/[\\/]/).pop() || value || '工作空间';
        }

        function configuredDefaultWorkspacePath() {
            const prefs = Desk.prefs && typeof Desk.prefs.get === 'function' ? Desk.prefs.get() : Desk.state && Desk.state.prefs;
            return String((prefs && prefs.defaultWorkspacePath) || '').trim();
        }

        async function loadDefaultWorkspacePaths() {
            const configured = configuredDefaultWorkspacePath();
            if (defaultWorkspaceState === 'ready') return [...new Set([configured, ...defaultWorkspacePaths].filter(Boolean))];
            if (defaultWorkspaceState === 'loading') return defaultWorkspaceRequest;
            defaultWorkspaceState = 'loading';
            const request = Desk.api.get('/api/config/agent')
                .then((config) => {
                    const backendPath = String((config && (config.workspace || config.workspacePath)) || '').trim();
                    defaultWorkspacePaths = [...new Set([configured, backendPath].filter(Boolean))];
                    defaultWorkspaceState = 'ready';
                    return defaultWorkspacePaths;
                })
                .catch(() => {
                    defaultWorkspacePaths = configured ? [configured] : [];
                    defaultWorkspaceState = 'ready';
                    return defaultWorkspacePaths;
                });
            defaultWorkspaceRequest = request;
            return request;
        }

        async function previewWorkspaceFile(filePath) {
            if (Desk.workspace && typeof Desk.workspace.previewPath === 'function') {
                try {
                    const currentRoot = workspaceSummary && workspaceSummary.workspacePath;
                    const fallbackRoots = await loadDefaultWorkspacePaths();
                    const alternateRoots = fallbackRoots
                        .filter((path) => path !== currentRoot)
                        .map((path) => ({ path, sessionKey: '' }));
                    return await Desk.workspace.previewPath(filePath, workspaceKey, currentRoot, alternateRoots);
                } catch (err) {
                    Desk.ui.toast(err && err.message ? err.message : '文件预览失败', 'error');
                    throw err;
                }
            }
            Desk.nav('workspace', { path: filePath });
            return Promise.resolve();
        }

        /**
         * 读文件正文交给知识库：与预览走同一套根目录解析，否则同一条记录在
         * "会话隔离工作区"与"默认工作区"里会指向两个不同的文件。
         */
        async function readActivityText(filePath) {
            if (!Desk.workspace || typeof Desk.workspace.readText !== 'function') throw new Error('当前版本不支持读取工作区文件');
            const currentRoot = workspaceSummary && workspaceSummary.workspacePath;
            const fallbackRoots = await loadDefaultWorkspacePaths();
            const alternateRoots = fallbackRoots.filter((path) => path !== currentRoot).map((path) => ({ path, sessionKey: '' }));
            return Desk.workspace.readText(filePath, workspaceKey, currentRoot, alternateRoots);
        }

        /** 文件行的"更多操作"：知识库清单直接列出库名，不做二级菜单。 */
        async function openFileMenu(file, anchor) {
            await Desk.kb.warm();
            Desk.ui.menu(anchor, Desk.kb.items({ path: file.path, read: () => readActivityText(file.path) }), { align: 'left', minWidth: 248 });
        }

        function setWorkspaceCollapsed(collapsed) {
            workspaceCollapsed = collapsed === true;
            try {
                localStorage.setItem(WORKSPACE_COLLAPSED_KEY, String(workspaceCollapsed));
            } catch (_) { /* 不影响当前面板操作 */ }
            renderNow(current, { busy });
        }

        function workspaceSection(count, content) {
            const expanded = !workspaceCollapsed;
            const toggle = h('button.chat-act-sec-head.chat-act-collapse.chat-workspace-toggle', {
                type: 'button',
                'aria-expanded': String(expanded),
                'aria-controls': 'chatWorkspaceActivityBody',
                title: expanded ? '收起工作空间' : '展开工作空间',
                onclick: () => setWorkspaceCollapsed(expanded),
            }, h('span', '工作空间'), count ? h('span.badge', String(count)) : null,
                h('span.chat-workspace-toggle-icon', { html: Desk.icon('chevron-down') }));
            return h('section.chat-act-sec.chat-workspace-sec', toggle, content);
        }

        function workspaceSummaryCard() {
            if (workspaceState === 'loading') {
                return workspaceSection(0, h('div.chat-workspace-card.chat-workspace-loading',
                    h('span.spinner'), h('span.small.muted', '正在扫描工作空间…')));
            }
            if (workspaceState === 'error') {
                return workspaceSection(0, h('div.chat-workspace-card.chat-workspace-error',
                    h('div.small.muted', workspaceError || '无法读取工作空间统计'),
                    h('button.btn.btn-sm', { type: 'button', onclick: () => loadWorkspaceSummary(true) }, '重试')));
            }
            const summary = workspaceSummary;
            if (!summary) return null;
            if (summary.exists === false) {
                return workspaceSection(0, h('div.chat-workspace-card',
                    h('div.chat-workspace-summary-empty', h('span', { html: Desk.icon('folder') }),
                        h('span.small.muted', '工作空间目录不存在或尚未创建'))));
            }
            const recent = Array.isArray(summary.recentFiles) ? summary.recentFiles : [];
            const list = recent.length
                ? h('div.chat-workspace-recent-list', recent.map((file) => h('button.chat-workspace-file', {
                    type: 'button', title: `${file.path} · 预览`, onclick: () => previewWorkspaceFile(file.path),
                }, h('span.chat-workspace-file-icon', { html: Desk.icon('file') }),
                    h('span.chat-workspace-file-main', h('span.chat-workspace-file-path.ellipsis', file.path),
                        h('span.chat-workspace-file-meta', `${fmt.dateTime(file.lastModified)} · ${fmt.bytes(file.size)}`)))) )
                : h('div.small.muted.chat-workspace-none', '暂无可显示的文件');
            return workspaceSection(summary.fileCount, h('div.chat-workspace-card',
                h('div.chat-workspace-head',
                    h('span.chat-workspace-icon', { html: Desk.icon('folder') }),
                    h('span.chat-workspace-title', h('strong', workspaceName(summary.workspacePath)),
                        h('span.chat-workspace-path.ellipsis', { title: summary.workspacePath }, summary.workspacePath)),
                    h('button.btn.btn-ghost.btn-sm.chat-workspace-open', {
                        type: 'button', title: '打开工作空间页面', onclick: () => Desk.nav('workspace'),
                    }, '查看工作空间')),
                h('div.chat-workspace-metrics',
                    h('div.chat-workspace-metric', h('span', '文件数'), h('strong', String(summary.fileCount))),
                    h('div.chat-workspace-metric', h('span', '总容量'), h('strong', fmt.bytes(summary.totalBytes)))),
                h('div#chatWorkspaceActivityBody.chat-workspace-collapse-body', { hidden: workspaceCollapsed },
                    h('div.chat-workspace-scan',
                        h('span', summary.truncated ? '已扫描部分目录' : '已扫描全部可见目录'),
                        h('span', summary.scannedAt ? '最近扫描 · ' + fmt.dateTime(summary.scannedAt) : '')),
                    h('div.chat-workspace-recent-head', h('span', '最近修改'), h('span.badge', String(recent.length))),
                    list)));
        }

        async function loadWorkspaceSummary(force = false) {
            if (!workspaceKey || (!force && ['loading', 'ready'].includes(workspaceState))) return;
            const key = workspaceKey;
            const request = ++workspaceRequest;
            workspaceState = 'loading';
            workspaceSummary = null;
            workspaceError = '';
            renderNow(current, { busy });
            try {
                const data = await Desk.api.get(workspaceApi('/api/workspace/summary'));
                if (request !== workspaceRequest || key !== workspaceKey) return;
                workspaceSummary = data || null;
                workspaceState = 'ready';
            } catch (err) {
                if (request !== workspaceRequest || key !== workspaceKey) return;
                workspaceState = 'error';
                workspaceError = err && err.status === 404 ? '当前后端未提供工作空间统计接口，请更新后端并重启应用。' : '工作空间统计读取失败，请稍后重试。';
            }
            if (request === workspaceRequest && key === workspaceKey) renderNow(current, { busy });
        }

        function refreshWorkspace() {
            if (workspaceKey) loadWorkspaceSummary(true);
        }

        function setWorkspaceContext(key, forceRefresh = false) {
            const next = String(key || '');
            if (next === workspaceKey && !forceRefresh) return;
            workspaceKey = next;
            workspaceState = next ? 'idle' : 'idle';
            workspaceSummary = null;
            workspaceError = '';
            ++workspaceRequest;
            if (next) loadWorkspaceSummary();
        }

        function toolRow(t) {
            const detail = h('div.chat-act-detail', { hidden: !t.open });
            const argText = t.argsText || (Object.keys(t.args || {}).length ? JSON.stringify(t.args, null, 2) : '');
            if (argText) detail.appendChild(h('div.chat-act-kv', h('span.faint', '参数'), h('pre.chat-act-pre', argText)));
            if (t.result) detail.appendChild(h('div.chat-act-kv', h('span.faint', '结果'), h('pre.chat-act-pre', { class: t.status === 'fail' ? 'err' : '' }, t.result.length > 2000 ? t.result.slice(0, 2000) + '\n…（已截断）' : t.result)));
            if (t.workspaceDeletions) {
                const changes = t.workspaceDeletions;
                const text = changes.deletedPaths.length ? `执行期间检测到删除 ${changes.deletedPaths.length} 项：\n${changes.deletedPaths.join('\n')}` : changes.incomplete ? '检测不完整，无法确认是否有删除。' : '未检测到删除。';
                detail.appendChild(h('div.chat-act-kv', h('span.faint', '工作空间检测'), h('pre.chat-act-pre', text)));
                detail.appendChild(h('div.faint.small', '仅检测工作空间内的最终变化；并发修改无法准确归因。'));
            }
            if (!argText && !t.result) detail.appendChild(h('div.faint.small', t.status === 'running' ? '执行中，尚无结果' : '无详情'));
            const context = toolContext(t);
            const statusClass = activityStatusClass(t.status);
            const head = h('button.chat-timeline-event', {
                type: 'button', 'aria-expanded': t.open ? 'true' : 'false',
                dataset: { toolStatus: t.status, toolName: t.name },
                onclick: () => { t.open = !t.open; detail.hidden = !t.open; head.setAttribute('aria-expanded', t.open ? 'true' : 'false'); },
            }, h('span.chat-timeline-time.faint.num', activityTime(t.start)),
                h('strong.chat-timeline-title', toolTitle(t)),
                context ? h('span.chat-timeline-context.mono.ellipsis', { title: context }, context) : null,
                t.workspaceDeletions ? h('span.chat-timeline-status', { title: '仅检测工作空间内的最终变化，不包含工作空间外的文件' }, '仅工作空间') : null,
                t.workspaceDeletions?.incomplete ? h('span.chat-timeline-status', '删除检测不完整') : null,
                t.workspaceDeletions?.deletedPaths?.length ? h('span.chat-timeline-status', `检测到删除 ${t.workspaceDeletions.deletedPaths.length} 项`) : null,
                h('span.chat-timeline-status', { class: statusClass }, activityStatus(t.status)));
            return h('div.chat-act-item.chat-timeline-item', { class: `is-${statusClass}` },
                h('span.chat-timeline-dot', { class: statusClass, title: activityStatus(t.status) }),
                h('div.chat-timeline-content', head, detail));
        }

        function toolList(model) {
            const many = model.tools.length > TOOL_COLLAPSE_LIMIT;
            const collapsed = many && model.toolsExpanded !== true;
            const visible = collapsed ? model.tools.slice(-1) : model.tools;
            const list = h('div.chat-timeline.chat-act-list', { dataset: { role: 'tools' } }, visible.map(toolRow));
            if (!many) return list;
            const hiddenCount = model.tools.length - 1;
            const toggle = h('button.chat-act-collapse', {
                type: 'button',
                'aria-expanded': String(!collapsed),
                onclick: () => {
                    model.toolsExpanded = collapsed;
                    renderNow(model, { busy });
                },
            }, h('span', collapsed ? `已折叠 ${hiddenCount} 条较早记录` : '显示全部执行记录'),
                h('span.chat-act-collapse-action', collapsed ? '展开全部' : '收起较早记录'),
                h('span.chat-act-collapse-icon', { html: Desk.icon(collapsed ? 'chevron-down' : 'chevron-up') }));
            return h('div.chat-act-tools', toggle, list);
        }

        // 文件变更同样超过阈值就折叠，只留最新一条；列表由 SSE 事件驱动重渲染，因此折叠态下也会自动刷新。
        function fileList(model) {
            const many = model.files.length > FILE_COLLAPSE_LIMIT;
            const collapsed = many && model.filesExpanded !== true;
            const visible = collapsed ? model.files.slice(-1) : model.files;
            const list = h('div.chat-act-list', { dataset: { role: 'files' } }, visible.map(fileRow));
            if (!many) return list;
            const hiddenCount = model.files.length - 1;
            const toggle = h('button.chat-act-collapse', {
                type: 'button',
                'aria-expanded': String(!collapsed),
                onclick: () => {
                    model.filesExpanded = collapsed;
                    renderNow(model, { busy });
                },
            }, h('span', collapsed ? `已折叠 ${hiddenCount} 条较早变更` : '显示全部文件变更'),
                h('span.chat-act-collapse-action', collapsed ? '展开全部' : '收起较早变更'),
                h('span.chat-act-collapse-icon', { html: Desk.icon(collapsed ? 'chevron-down' : 'chevron-up') }));
            return h('div.chat-act-files', toggle, list);
        }

        function fileRow(f) {
            const st = diffStats(f);
            const detail = h('div.chat-act-detail', { hidden: !f.open });
            const lines = diffLines(f);
            if (!lines.length || (!f.after && !f.before)) {
                detail.appendChild(h('div.faint.small', '没有可预览的内容'));
            } else {
                const pre = h('div.chat-diff.mono');
                lines.slice(0, 200).forEach(([kind, text]) => pre.appendChild(h('div.chat-diff-line', { class: kind }, h('span.chat-diff-sign', kind === 'add' ? '+' : '−'), h('span.chat-diff-text', text || ' '))));
                if (lines.length > 200) pre.appendChild(h('div.chat-diff-more.faint', `… 另有 ${lines.length - 200} 行`));
                detail.appendChild(pre);
                if (f.truncated) detail.appendChild(h('div.faint.micro', '内容过长，此处为部分变更预览。'));
            }
            const head = h('button.chat-act-row', {
                type: 'button', 'aria-expanded': f.open ? 'true' : 'false', dataset: { filePath: f.path },
                onclick: () => { f.open = !f.open; detail.hidden = !f.open; head.setAttribute('aria-expanded', f.open ? 'true' : 'false'); },
            }, statusIcon(f.status),
                h('span.badge', { class: f.op === 'write' ? 'success' : 'primary' }, f.op === 'delete' ? '检测到删除' : f.op === 'write' ? '写入' : '编辑'),
                h('span.chat-act-name.ellipsis', { title: f.path }, f.path.split(/[\\/]/).pop()),
                h('span.chat-act-time.faint.num', f.after || f.before ? `+${st.add}${st.del ? ' −' + st.del : ''}` : ''));
            const more = h('button.btn.btn-sm.btn-ghost.btn-icon', {
                type: 'button', title: '更多操作', 'aria-label': `更多操作：${f.path}`,
            }, h('span', { html: Desk.icon('more') }));
            more.addEventListener('click', () => openFileMenu(f, more));
            const actions = f.op === 'delete' ? h('div.faint.small', '执行期间检测到删除；并发修改无法准确归因。') : h('div.chat-act-file-actions',
                h('button.btn.btn-sm', {
                    type: 'button', title: '在 Electron 窗口中预览当前文件',
                    onclick: () => previewWorkspaceFile(f.path),
                }, h('span', { html: Desk.icon('external-link') }), '预览'),
                h('button.btn.btn-sm.btn-ghost', {
                    type: 'button', title: '查看修改前后对比',
                    onclick: () => { f.open = true; detail.hidden = false; head.setAttribute('aria-expanded', 'true'); },
                }, h('span', { html: Desk.icon('git-diff') }), '修改对比'),
                more);
            return h('div.chat-act-item', head, actions, detail, h('div.chat-act-path.faint.micro.ellipsis', { title: f.path }, f.path));
        }

        function subRow(s) {
            const done = s.state === 'SUCCEEDED';
            const fail = /FAIL|CANCEL|TIMED|ERROR/.test(s.state || '');
            const text = done ? '已完成' : fail ? '失败' : s.state === 'UNKNOWN' ? '结果待确认' : '运行中';
            return h('div.chat-act-item', h('div.chat-act-row.static', { dataset: { subState: s.state } },
                h('span.dot', { class: done ? 'success' : fail ? 'error' : 'busy' }),
                h('span.chat-act-name.ellipsis', { title: s.label }, s.label),
                h('span.chat-act-time.faint', text)));
        }

        function visibleActivitySections(model) {
            return ACTIVITY_SECTIONS.filter((key) => key === 'tools' || model[key].length > 0);
        }

        function scheduleActivityFit() {
            if (fitRaf || !current || typeof requestAnimationFrame !== 'function') return;
            fitRaf = requestAnimationFrame(() => {
                fitRaf = 0;
                fitActivitySections();
            });
        }

        function fitActivitySections() {
            const model = current;
            if (!model || body.clientHeight <= 0) return;
            const keys = visibleActivitySections(model);
            if (keys.length < ACTIVITY_SECTIONS.length) return;
            const latest = keys.includes(model.latestSection)
                ? model.latestSection
                : keys.reduce((best, key) => model.sectionActivity[key] > model.sectionActivity[best] ? key : best, keys[0]);
            const latestState = model.sectionState[latest];
            const overflowing = body.scrollHeight > body.clientHeight + 1;
            if (!overflowing && latestState.expanded) return;
            if (!latestState.manual && !latestState.expanded) {
                latestState.expanded = true;
                renderNow(model, { busy });
                return;
            }
            if (!overflowing) return;
            const candidates = keys.filter((key) => key !== latest && !model.sectionState[key].manual && model.sectionState[key].expanded);
            if (!candidates.length) return;
            candidates.forEach((key) => { model.sectionState[key].expanded = false; });
            renderNow(model, { busy });
        }

        function doRender() {
            raf = 0;
            body.textContent = '';
            const m = current;
            const total = (m ? m.tools.length + m.files.length + m.subagents.length : 0)
                + (workspaceKey ? 1 : 0);
            title.querySelector('.chat-act-sub').textContent = busy ? '· 运行中' : '';
            if (!m && !workspaceKey || !total) {
                body.appendChild(Desk.ui.empty({ icon: 'cpu', title: busy ? '等待工具调用…' : '暂无活动', desc: '工具调用、文件变更与子代理会在这里实时出现。' }));
                return;
            }
            if (workspaceKey) body.appendChild(workspaceSummaryCard());
            if (!m) return;
            const running = m.tools.filter((t) => t.status === 'running').length;
            body.appendChild(activitySection(m, 'tools', '本轮执行', m.tools.length,
                m.tools.length ? toolList(m) : h('div.faint.small.chat-act-none', '本轮没有工具调用'),
                running ? h('div.faint.micro', `${running} 个正在运行`) : null));
            if (m.files.length) body.appendChild(activitySection(m, 'files', '文件变更', m.files.length, fileList(m)));
            if (m.subagents.length) body.appendChild(activitySection(m, 'subagents', '子代理', m.subagents.length, h('div.chat-act-list', { dataset: { role: 'subagents' } }, m.subagents.map(subRow))));
            scheduleActivityFit();
        }

        function render(model, opts) {
            current = model;
            busy = !!(opts && opts.busy);
            if (!raf) raf = requestAnimationFrame(doRender);
        }
        function renderNow(model, opts) { current = model; busy = !!(opts && opts.busy); if (raf) cancelAnimationFrame(raf); doRender(); }
        function focusLatest() {
            const items = body.querySelectorAll('.chat-act-item');
            const latest = items[items.length - 1];
            if (!latest) return;
            latest.scrollIntoView({ block: 'nearest' });
            const target = latest.querySelector('button.chat-timeline-event, button.chat-act-row');
            if (target && typeof target.focus === 'function') target.focus({ preventScroll: true });
        }
        if (typeof ResizeObserver === 'function') new ResizeObserver(scheduleActivityFit).observe(el);
        render(null);
        return { el, render, renderNow, focusLatest, closeBtn, setWorkspaceContext, refreshWorkspace };
    }

    parts.activity = { newModel, applyEvent, mergeSubagentSnapshot, fromHistory, createPanel };
})();
