// 设置 → 安全与权限（也是顶栏「审计」胶囊的落点：#/settings?tab=security）
//
// 数据来源（均为后端真实接口）：
//   GET/PUT /api/config/agent            security.{approvalMode,fileAccess,commandRules,auditAi}
//   GET     /api/security/approvals      待审批 / 审计中 / 待核实
//   POST    /api/security/approvals/{id} { approved, scope, policyVersion }
//   GET     /api/security/approvals/grants · POST .../grants/{id}/revoke
//   GET     /api/security/approvals/audit?from&to&decision   审计事件
//   POST    /api/security/rules/preview · GET /api/config/security/export · POST /api/config/security/rollback
//
// 对外：Desk.security = { pendingApprovals(): Promise<number> }（无人调用就不请求，不轮询）
(function () {
    const Desk = window.Desk;
    const { h, fmt } = Desk.ui;

    // 三档（E1）：原「智能」档已删除，语义并入「自动」（范围内自治）。
    // E6：档位说明必须如实说明默认会遮蔽敏感路径，allowReadAll 才会放开读取。
    const MODES = [
        { id: 'MANUAL', label: '手动', desc: '涉及修改文件、执行命令等受限操作时，每一项都问你。最稳妥。' },
        { id: 'AUTO', label: '自动', desc: '工作空间内的常规操作自动放行；越界、敏感目录与高影响操作仍会询问。沙箱默认遮蔽敏感路径。' },
        { id: 'FULL_AUTO', label: '全自动', desc: '不再弹出授权询问，AI 与子代理的请求全部自动放行。身份校验、敏感路径和系统级硬闸门仍然生效。', danger: true },
    ];
    const MODE_LABEL = Object.fromEntries(MODES.map((m) => [m.id, m.label]));

    const DECISIONS = {
        ALLOWED: ['已允许', 'success'], APPROVED: ['已批准', 'success'], SUCCEEDED: ['执行成功', 'success'],
        DENIED: ['已拒绝', 'error'], FAILED: ['执行失败', 'error'], BLOCKED: ['已阻断', 'error'],
        EXPIRED: ['已超时', 'warning'], PENDING: ['待处理', 'warning'], CANCELLED: ['已取消', ''], CANCELED: ['已取消', ''],
    };
    const EVENT_LABEL = {
        requested: '请求授权', approved: '人工批准', denied: '人工拒绝', ai_approved: 'AI 审查允许',
        full_auto_allowed: '全自动放行', auto_allowed: '自动放行', maintenance_auto_allowed: '自动放行',
        grant_reused: '沿用授权', execution_revalidated: '执行前复核', execution_started: '开始执行',
        execution_finished: '执行结束', execution_blocked: '执行被阻断', post_approval_failure: '批准后执行失败',
        expired: '授权超时', cancelled: '已取消', audit_requires_human: '转人工审批',
    };
    const RANGES = [['1h', '最近 1 小时', 3600e3], ['24h', '最近 24 小时', 86400e3], ['7d', '最近 7 天', 7 * 86400e3], ['30d', '最近 30 天', 30 * 86400e3]];
    const PAGE_SIZE = 15;

    // ---------- 对外 API ----------
    async function pendingApprovals() {
        const data = await Desk.api.get('/api/security/approvals');
        return Array.isArray(data && data.approvals) ? data.approvals.length : 0;
    }
    Desk.security = Object.assign(Desk.security || {}, { pendingApprovals });

    function friendly(err, what) {
        if (err && err.status === 403) return `当前账号没有权限${what || '执行该操作'}，请联系管理员。`;
        if (err && err.status === 401) return '登录已失效，请重新登录。';
        if (err && err.network) return '无法连接后端服务，请稍后重试。';
        return (err && err.message) || '操作失败，请稍后重试。';
    }

    function csvCell(v) { return '"' + String(v == null ? '' : v).replace(/"/g, '""') + '"'; }

    function download(name, text, type) {
        const url = URL.createObjectURL(new Blob([text], { type }));
        const a = h('a', { href: url, download: name });
        document.body.appendChild(a);
        a.click();
        a.remove();
        setTimeout(() => URL.revokeObjectURL(url), 2000);
    }

    function eventSummary(e) {
        const parts = [];
        if (e.resultSummary) parts.push(e.resultSummary);
        else if (e.matchedRule) parts.push(e.matchedRule);
        if (e.exitCode != null && e.exitCode !== 0) parts.push(`退出码 ${e.exitCode}`);
        if (e.durationMs) parts.push(fmt.duration(e.durationMs));
        return parts.join(' · ') || '—';
    }

    function render(container, ctx) {
        const state = {
            alive: true, mode: null, security: null, policyVersion: null, sandboxDiagnostic: '',
            approvals: [], auditing: [], verifications: [], grants: [], approvalsError: '',
            events: [], eventsError: '', eventsLoaded: false,
            range: '24h', decision: '', keyword: '', page: 1,
            models: [],
        };
        const offs = [];

        const statusBar = h('div.sec-status', { role: 'status' });
        const modeBox = h('div.sec-modes', { role: 'radiogroup', 'aria-label': '审批模式' });
        const modeNote = h('div.sec-note', { hidden: true });
        // E1：旧「智能」迁移提示（一次性，可一键切回 MANUAL）
        const migrationBanner = h('div.sec-migrate', { hidden: true, role: 'status' });
        // E6：沙箱能力与「仅限制写入」诚实性文案
        const sandboxBox = h('div.set-group.sec-sandbox');
        const policyBox = h('div.set-group.sec-policy');
        const advBody = h('div.sec-adv-body');
        const pendingBox = h('div.sec-pending');
        const grantsBox = h('div.sec-grants');
        const auditFilters = h('div.sec-filters');
        const auditBox = h('div.sec-audit');
        const auditPager = h('div.sec-pager');

        container.appendChild(h('h2', '安全与权限'));
        container.appendChild(statusBar);
        // 账号与密码：入口统一收在左下头像菜单（Desk.account），这里保留同一条路径，
        // 方便从设置搜索直达；不再重复实现一套表单。
        const accountBox = h('div.set-group.set-account');
        container.appendChild(section({ text: '账号与密码', beta: true }, '修改用户名、显示名和登录密码；忘记密码时用恢复码重置。', accountBox));
        const changePasswordBtn = h('button.btn.btn-sm', { type: 'button', id: 'secChangePassword', onclick: () => openAccount('changePassword') }, '修改密码');
        accountBox.append(
            row('登录账号', '修改用户名或显示名；改用户名后需要用新用户名重新登录。',
                h('button.btn.btn-sm', { type: 'button', id: 'secChangeAccount', onclick: () => openAccount('changeAccount') }, '修改账号')),
            row('登录密码', '修改后当前会话与其他设备上的登录都会失效，需用新密码重新登录。', changePasswordBtn),
            row('密码找回', '忘记密码时用一次性恢复码重置密码，重置成功后所有登录会话失效。',
                h('button.btn.btn-sm', { type: 'button', id: 'secResetPassword', onclick: () => openAccount('resetPassword') }, '重置密码')),
            row('恢复码', '恢复码只保存哈希、只展示一次；重新生成会让旧恢复码立即失效。',
                h('button.btn.btn-sm', { type: 'button', id: 'secManageRecovery', onclick: () => openAccount('manageRecovery') }, '管理恢复码')));
        // 搜索直达具体项：password → 修改密码；reset → 重置密码；recovery → 恢复码。
        const focus = ctx?.params?.focus;
        const accountDialog = { password: 'changePassword', reset: 'resetPassword', recovery: 'manageRecovery' }[focus];
        if (accountDialog) setTimeout(() => { if (state.alive) openAccount(accountDialog); }, 0);
        container.appendChild(section('审批模式', 'AI 要做修改文件、执行命令等操作时，要不要先问你。', migrationBanner, modeBox, modeNote));
        container.appendChild(section('安全策略', null, policyBox));
        container.appendChild(section({ text: '沙箱能力', beta: true }, '当前平台实际生效的隔离能力，如实展示。', sandboxBox));
        container.appendChild(h('details.sec-adv', { id: 'secAdvanced' },
            h('summary', '高级：命令规则、导出与回滚'), advBody));
        container.appendChild(section('待处理审批', '这里的请求正在等你决定；也可以在对话页直接处理。',
            h('div.sec-head-actions', h('button.btn.btn-sm.btn-ghost', { type: 'button', id: 'secRefreshPending', onclick: () => loadApprovals() }, h('span', { html: Desk.icon('refresh') }), '刷新')),
            pendingBox, grantsBox));
        container.appendChild(section('安全审计记录', '谁、什么时候、做了什么、结果如何。授权通过不代表执行成功。',
            h('div.sec-head-actions',
                h('button.btn.btn-sm.btn-ghost', { type: 'button', id: 'secExport', onclick: exportCsv }, h('span', { html: Desk.icon('download') }), '导出'),
                h('button.btn.btn-sm.btn-ghost', { type: 'button', id: 'secRefreshAudit', onclick: () => loadEvents() }, h('span', { html: Desk.icon('refresh') }), '刷新')),
            auditFilters, auditBox, auditPager));

        function section(title, desc, ...body) {
            const actions = body.filter((b) => b && b.classList && b.classList.contains('sec-head-actions'));
            const rest = body.filter((b) => !actions.includes(b));
            // title 可以传字符串，也可以传 { text, beta }：beta.10 之后新增的区块打 BETA 标记。
            const head = typeof title === 'string' ? { text: title } : title;
            const titleEl = h('h3', head.text);
            if (head.beta) Desk.ui.markBeta(titleEl, { title: `「${head.text}」为测试版功能` });
            return h('section.sec-section',
                h('div.sec-section-head', h('div', titleEl,
                    desc ? h('div.small.muted', desc) : null), actions),
                rest);
        }

        // ---------- 状态条 ----------
        /** 账号相关操作全部由左下头像菜单的账号模块承载，这里只负责调起同一个弹窗。 */
        function openAccount(action) {
            const account = Desk.account;
            if (!account || typeof account[action] !== 'function') {
                Desk.ui.toast('当前环境不支持账号设置，请从界面左下角头像打开。', 'error');
                return;
            }
            account[action]();
        }

        function renderStatus() {
            const sec = state.security;
            const auditOn = !!(sec && sec.auditAi && sec.auditAi.enabled);
            const pending = state.approvals.length;
            statusBar.innerHTML = '';
            statusBar.append(
                chip(auditOn ? 'success' : '', `安全审计 ${auditOn ? '已开启' : '未开启'}`, 'secStatusAudit'),
                chip(pending ? 'warning' : '', pending ? `待审批 ${pending}` : '无待审批', 'secStatusPending'),
                chip('', `审批模式 ${MODE_LABEL[state.mode] || '—'}`, 'secStatusMode'));
        }
        function chip(kind, text, id) {
            return h('span.sec-chip', { id }, h('span.dot', { class: kind }), text);
        }

        // ---------- 审批模式 ----------
        function renderModes() {
            modeBox.innerHTML = '';
            MODES.forEach((m) => {
                const on = state.mode === m.id;
                modeBox.appendChild(h('button.sec-mode', {
                    type: 'button', role: 'radio', 'aria-checked': on ? 'true' : 'false',
                    class: (on ? 'active ' : '') + (m.danger ? 'danger' : ''), dataset: { mode: m.id },
                    disabled: state.mode === null,
                    onclick: () => setMode(m.id),
                },
                h('span.sec-radio'),
                h('span.sec-mode-main', h('span.sec-mode-title', m.label, m.danger ? h('span.badge.error', '高风险') : null), h('span.sec-mode-desc', m.desc))));
            });
            const full = state.mode === 'FULL_AUTO';
            modeNote.hidden = !full;
            modeNote.textContent = full ? '当前为全自动：AI 的授权请求不再询问你，请确认你信任正在运行的任务。' : '';
            renderMigrationNotice();
        }

        /**
         * E1（完成定义第 13 项）：老配置首启有一次性提示，且提示含一键切回 MANUAL 入口。
         * 标记由后端在反序列化旧 SMART 时写入，用户显式选择档位或点「知道了」后清除。
         */
        function renderMigrationNotice() {
            const migrated = !!(state.security && state.security.approvalModeMigratedFromSmart);
            migrationBanner.hidden = !migrated;
            migrationBanner.replaceChildren();
            if (!migrated) return;
            migrationBanner.append(
                h('div.sec-migrate-text',
                    h('strong', '审批模式已从「智能」迁移为「自动」'),
                    h('div.small', '「智能」档已下线。原行为改为「自动」：工作空间内的常规操作自动放行，越界与高影响操作仍会询问；沙箱默认遮蔽敏感路径。迁移是放宽方向，你可以切回更严格的「手动」。')),
                h('div.sec-migrate-actions',
                    h('button.btn.btn-sm.btn-primary', { type: 'button', onclick: () => setMode('MANUAL') }, '一键切回手动'),
                    h('button.btn.btn-sm.btn-ghost', { type: 'button', onclick: dismissMigrationNotice }, '知道了')));
        }

        async function dismissMigrationNotice() {
            try {
                // 后端在 approvalMode 出现时会清除迁移标记（用户已确认新语义）。
                await Desk.api.put('/api/config/agent', { security: { approvalMode: state.mode } });
                if (state.security) state.security.approvalModeMigratedFromSmart = false;
                renderModes();
            } catch (err) {
                Desk.ui.toast(friendly(err, '保存迁移确认'), 'error');
            }
        }

        /** E6：沙箱诊断页必须如实展示敏感路径读隔离和逃生开关。 */
        function renderSandbox() {
            const sec = state.security;
            sandboxBox.replaceChildren();
            const diag = state.sandboxDiagnostic;
            sandboxBox.append(
                h('div.set-row',
                    h('div',
                        h('div.set-row-title', '系统级进程沙箱'),
                        h('div.set-row-desc', diag || '未获取到沙箱诊断信息。'))),
                h('div.sec-note', sec && sec.sandboxAllowReadAll
                    ? '当前已开启读取逃生开关：沙箱只限制写入，不限制读取。'
                    : '默认会遮蔽 ~/.ssh、云凭据和应用密钥等敏感路径；其余读取能力取决于平台后端。'));
        }

        async function setMode(mode) {
            if (mode === state.mode) return;
            if (mode === 'FULL_AUTO') {
                const ok = await Desk.ui.confirm({
                    title: '切换到「全自动」？',
                    message: '全自动会自动放行 AI 与子代理的所有授权请求，不再逐项询问。身份校验和系统级硬闸门仍然生效，但误操作可能直接修改你的文件或执行命令。确定要开启吗？',
                    confirmLabel: '我了解风险，开启', danger: true,
                });
                if (!ok) return;
            }
            const previous = state.mode;
            try {
                const lock = Desk.approvalModeScopeLock(mode);
                const patch = { approvalMode: mode };
                // 全自动/自动的范围跟随模式强制写回，不能让后端配置停留在旧值
                // 而只在 UI 上显示锁定——否则实际生效范围和界面显示的锁定值不一致。
                if (lock) patch.fileAccess = lock.forced;
                await Desk.api.put('/api/config/agent', { security: patch });
                state.mode = mode;
                if (state.security) {
                    state.security.approvalMode = mode;
                    // 显式选择档位后迁移提示不再出现（后端同时清除持久化标记）。
                    state.security.approvalModeMigratedFromSmart = false;
                    if (lock) state.security.fileAccess = lock.forced;
                }
                Desk.bus.emit('approval:changed', { mode });
                Desk.ui.toast(`审批模式已切换为「${MODE_LABEL[mode]}」`, 'success');
            } catch (err) {
                state.mode = previous;
                Desk.ui.toast(friendly(err, '修改审批模式'), 'error');
            }
            renderModes();
            renderStatus();
            renderPolicy();
        }

        // 其它入口（顶栏胶囊）改了模式：只同步展示，不回写
        offs.push(Desk.bus.on('approval:changed', (e) => {
            if (!state.alive || !e || !e.mode || e.mode === state.mode) return;
            state.mode = e.mode;
            if (state.security) state.security.approvalMode = e.mode;
            renderModes();
            renderStatus();
            renderPolicy();
        }));

        // ---------- 安全策略 ----------
        async function saveSecurity(patch, okMsg) {
            try {
                await Desk.api.put('/api/config/agent', { security: patch });
                if (okMsg) Desk.ui.toast(okMsg, 'success');
                return true;
            } catch (err) {
                Desk.ui.toast(friendly(err, '修改安全策略'), 'error');
                return false;
            }
        }

        function renderPolicy() {
            const sec = state.security;
            policyBox.innerHTML = '';
            if (!sec) { policyBox.appendChild(Desk.ui.loading()); return; }
            const lock = Desk.approvalModeScopeLock(state.mode);
            const outside = lock ? lock.forced === 'HOST_ACCESSIBLE' : sec.fileAccess === 'HOST_ACCESSIBLE';
            const accessSwitch = switchEl(outside, async (checked, input) => {
                if (checked) {
                    const ok = await Desk.ui.confirm({
                        title: '允许访问工作空间以外的目录？',
                        message: 'AI 将可以读取工作空间之外的文件。敏感路径和系统级硬闸门仍然会拒绝。',
                        confirmLabel: '允许', danger: true,
                    });
                    if (!ok) { input.checked = false; return; }
                }
                const done = await saveSecurity({ fileAccess: checked ? 'HOST_ACCESSIBLE' : 'WORKSPACE_ONLY' });
                if (done) sec.fileAccess = checked ? 'HOST_ACCESSIBLE' : 'WORKSPACE_ONLY'; else input.checked = !checked;
            }, 'secFileAccess');
            if (lock) {
                accessSwitch.querySelector('input').disabled = true;
                accessSwitch.title = lock.hint;
            }

            const allowReadAll = switchEl(!!sec.sandboxAllowReadAll, async (checked, input) => {
                if (checked) {
                    const ok = await Desk.ui.confirm({
                        title: '关闭敏感路径读隔离？',
                        message: '关闭后沙箱只限制写入，不限制读取；命令可能读取工作空间外的凭据与配置。',
                        confirmLabel: '关闭读隔离', danger: true,
                    });
                    if (!ok) { input.checked = false; return; }
                }
                const done = await saveSecurity({ sandboxAllowReadAll: checked }, checked ? '已关闭读隔离' : '已开启敏感路径读隔离');
                if (done) sec.sandboxAllowReadAll = checked; else input.checked = !checked;
            }, 'secSandboxAllowReadAll');

            // 定时任务权限上限：管理员可以把无人值守任务统一收紧；任务自身
            // 申请的档位永远不能超过这里的上限，后端会再次按全局策略取更严格值。
            const ceiling = ['MANUAL', 'AUTO', 'FULL_AUTO'];
            const ceilingSelect = h('select.select', { id: 'secCronPermissionCeiling', 'aria-label': '定时任务权限上限' },
                ceiling.map((mode) => h('option', {
                    value: mode,
                    selected: mode === (sec.cronPermissionCeiling || 'FULL_AUTO'),
                }, mode === 'MANUAL' ? '需确认' : mode === 'AUTO' ? '自动' : '全自动')));
            ceilingSelect.addEventListener('change', async () => {
                const next = ceilingSelect.value;
                const done = await saveSecurity({ cronPermissionCeiling: next }, '定时任务权限上限已更新');
                if (done) sec.cronPermissionCeiling = next; else ceilingSelect.value = sec.cronPermissionCeiling || 'FULL_AUTO';
            });

            const rules = sec.commandRules || [];
            const enabledRules = rules.filter((r) => r.enabled).length;
            const auditAi = sec.auditAi || {};
            const chatModels = state.models.filter((m) => !['image', 'video'].includes(m.type || 'text'));
            const invalidAuditModel = auditAi.model && !chatModels.some((m) => m.name === auditAi.model);
            const modelSel = h('select.select.sec-model', { id: 'secAuditModel', 'aria-label': '审计模型' },
                h('option', { value: '' }, '选择审计模型'),
                invalidAuditModel ? h('option', { value: auditAi.model, selected: true, disabled: true }, auditAi.model + '（不适用或未登记）') : null,
                chatModels.map((m) => h('option', { value: m.name, selected: m.name === auditAi.model, disabled: m.authorized === false }, m.name + (m.authorized === false ? '（未授权）' : ''))));
            const auditSwitch = switchEl(!!auditAi.enabled, async (checked, input) => {
                const selected = chatModels.find((m) => m.name === modelSel.value && m.authorized !== false);
                if (checked && invalidAuditModel && !selected) { input.checked = false; Desk.ui.toast('当前审计模型不适用，请先选择对话模型。', 'warning'); return; }
                const model = checked ? (selected?.name || (chatModels.find((m) => m.authorized !== false) || {}).name || '') : (auditAi.model || '');
                if (checked && !model) { input.checked = false; Desk.ui.toast('请先选择一个审计模型。', 'warning'); return; }
                const done = await saveSecurity({ auditAi: { enabled: checked, model } }, checked ? '安全审计 AI 已开启' : '安全审计 AI 已关闭');
                if (done) { sec.auditAi = { enabled: checked, model }; modelSel.value = model; renderStatus(); } else input.checked = !checked;
            }, 'secAuditAi');
            modelSel.addEventListener('change', async () => {
                if (!sec.auditAi || !sec.auditAi.enabled) return;
                if (!modelSel.value) { modelSel.value = sec.auditAi.model; return; }
                const done = await saveSecurity({ auditAi: { enabled: true, model: modelSel.value } }, '审计模型已更新');
                if (done) sec.auditAi.model = modelSel.value; else modelSel.value = sec.auditAi.model;
            });

            policyBox.append(
                row('允许访问工作空间以外的目录', lock ? lock.hint : outside ? '已允许：敏感路径和系统硬闸门仍会拒绝。' : '默认只能读写工作空间内的文件，更安全。', accessSwitch),
                row('允许沙箱读取所有路径', sec.sandboxAllowReadAll ? '已关闭敏感路径读隔离，仅限制写入。' : '默认遮蔽 ~/.ssh、云凭据和应用密钥等敏感路径。', allowReadAll, true),
                row('定时任务权限上限', '无人值守任务的最高审批档位；实际生效值还会受全局模式限制。',
                    h('div.set-row-control', ceilingSelect), true),
                row('命令安全规则', rules.length ? `已启用 ${enabledRules} / ${rules.length} 条，命中时会先询问你（可在「高级」中调整）。` : '尚未配置规则。',
                    h('span.badge', { id: 'secRulesBadge' }, `${enabledRules} 条启用`)),
                row('安全审计 AI', auditAi.enabled ? `已开启，使用模型 ${auditAi.model || '—'} 在你决定前先审一遍。` : '开启后，由一个 AI 先审查高风险请求，再决定放行或转给你。',
                    h('div.sec-inline', modelSel, auditSwitch)));
        }

        function row(title, desc, control, beta) {
            const titleEl = h('div.set-row-title', title);
            if (beta) Desk.ui.markBeta(titleEl, { title: `「${title}」为测试版功能` });
            return h('div.set-row', h('div.set-row-main', titleEl, h('div.set-row-desc', desc)), control);
        }
        function switchEl(checked, onChange, id) {
            const input = h('input', { type: 'checkbox', id, role: 'switch', 'aria-label': id });
            input.checked = checked;
            input.addEventListener('change', () => onChange(input.checked, input));
            return h('label.switch', input, h('span.track'));
        }

        // ---------- 高级 ----------
        function renderAdvanced() {
            advBody.innerHTML = '';
            const sec = state.security;
            if (!sec) return;
            const rules = sec.commandRules || [];
            const list = h('div.sec-rules');
            rules.forEach((r) => {
                const sw = switchEl(!!r.enabled, async (checked, input) => {
                    const next = rules.map((x) => (x.id === r.id ? Object.assign({}, x, { enabled: checked }) : x));
                    const done = await saveSecurity({ commandRules: next });
                    if (done) { r.enabled = checked; renderPolicy(); } else input.checked = !checked;
                }, 'secRule-' + r.id);
                list.appendChild(h('div.set-row', h('div.set-row-main', h('div.set-row-title', r.name || r.id), h('div.set-row-desc.mono', `${r.pattern}${r.description ? '  ·  ' + r.description : ''}`)), sw));
            });
            const cmd = h('input.input', { type: 'text', id: 'secPreviewInput', placeholder: '输入一条命令，测试会命中哪些规则（不会执行）' });
            const out = h('div.small.muted.sec-preview-out', { id: 'secPreviewOut' });
            const runPreview = async () => {
                if (!cmd.value.trim()) return;
                try {
                    const res = await Desk.api.post('/api/security/rules/preview', { command: cmd.value, rules });
                    const hits = (res.matchedRules || []).map((x) => x.ruleName || x.ruleId);
                    out.textContent = hits.length ? `命中规则：${hits.join('、')}（风险分类 ${res.classification}）` : `未命中任何规则（风险分类 ${res.classification}）`;
                } catch (err) { out.textContent = err && err.status === 404 ? '当前后端版本暂不支持规则测试。' : friendly(err, '测试规则'); }
            };
            cmd.addEventListener('keydown', (e) => { if (e.key === 'Enter') runPreview(); });
            advBody.append(
                h('div.sec-sub', '命令规则'),
                h('div.set-group', list.children.length ? list : h('div.set-row.muted', '没有规则')),
                h('div.field-row.sec-preview', cmd, h('button.btn', { type: 'button', onclick: runPreview }, '测试')), out,
                h('div.sec-sub', '策略快照'),
                h('div.sec-adv-actions',
                    h('button.btn', { type: 'button', id: 'secExportPolicy', onclick: exportPolicy }, h('span', { html: Desk.icon('download') }), '导出安全策略'),
                    h('button.btn.btn-danger', { type: 'button', id: 'secRollback', onclick: rollbackPolicy }, '回滚到上次备份')),
                h('div.small.faint', '回滚会采用保守设置，并使已有的授权失效。'));
        }

        async function exportPolicy() {
            try {
                const data = await Desk.api.get('/api/config/security/export');
                download('glados-security-policy.json', JSON.stringify(data, null, 2), 'application/json');
                Desk.ui.toast('已导出安全策略', 'success');
            } catch (err) { Desk.ui.toast(friendly(err, '导出策略'), 'error'); }
        }
        async function rollbackPolicy() {
            const ok = await Desk.ui.confirm({ title: '回滚安全策略？', message: '将恢复到上一次备份中的安全设置，并使当前所有授权失效。', confirmLabel: '回滚', danger: true });
            if (!ok) return;
            try {
                const res = await Desk.api.post('/api/config/security/rollback', { confirm: true });
                Desk.ui.toast(res.message || '安全策略已回滚', 'success');
                await loadConfig();
                Desk.bus.emit('approval:changed', { mode: state.mode });
            } catch (err) { Desk.ui.toast(err && err.status === 404 ? '没有可用的备份。' : friendly(err, '回滚策略'), 'error'); }
        }

        // ---------- 待处理审批 ----------
        function renderApprovals() {
            pendingBox.innerHTML = '';
            grantsBox.innerHTML = '';
            if (state.approvalsError) { pendingBox.appendChild(Desk.ui.errorBox(state.approvalsError)); }
            else if (!state.approvals.length && !state.auditing.length && !state.verifications.length) {
                pendingBox.appendChild(Desk.ui.empty({ icon: 'shield', title: '没有待处理的审批', desc: 'AI 需要你确认时，请求会出现在这里。' }));
            }
            state.approvals.forEach((a) => pendingBox.appendChild(approvalCard(a)));
            state.auditing.forEach((a) => pendingBox.appendChild(h('div.sec-card', h('div.sec-card-main', h('div.row-title.ellipsis', a.command || a.toolId || '操作'), h('div.row-sub', '正在进行安全审计…')), h('span.spinner'))));
            state.verifications.forEach((v) => pendingBox.appendChild(h('div.sec-card', { dataset: { verification: v.id } },
                h('div.sec-card-main', h('div.row-title.ellipsis', v.command || v.toolId || '操作'), h('div.row-sub', '应用重启时这项操作正在执行，结果待你核实。')),
                h('button.btn.btn-sm', { type: 'button', onclick: () => ackVerification(v) }, '我知道了'))));

            const grants = state.grants.filter((g) => !g.revoked && !g.expired);
            if (grants.length) {
                grantsBox.append(h('div.sec-sub', `有效授权（${grants.length}）`));
                const group = h('div.set-group');
                grants.forEach((g) => group.appendChild(h('div.set-row', { dataset: { grant: g.grantId } },
                    h('div.set-row-main', h('div.set-row-title.ellipsis', g.resource || (g.actions || []).join('、') || '授权'),
                        h('div.set-row-desc', `${(g.actions || []).join('、') || '—'} · ${g.scope || ''} · ${g.expiresAt ? '到期 ' + fmt.time(g.expiresAt) : ''}`)),
                    h('button.btn.btn-sm.btn-danger', { type: 'button', onclick: () => revoke(g) }, '撤销授权'))));
                grantsBox.append(group);
            }
        }

        function approvalCard(a) {
            const risk = { LOW: '低风险', MEDIUM: '中风险', HIGH: '高风险', CRITICAL: '极高风险' }[a.risk];
            const desc = a.reasonDetail || a.justification || '请求执行受限操作。';
            return h('div.sec-card', { dataset: { approval: a.id } },
                h('div.sec-card-main',
                    h('div.row-title.ellipsis', a.command || a.action || a.permission || '受限操作'),
                    h('div.row-sub', desc),
                    h('div.sec-card-meta', risk ? h('span.badge', { class: a.risk === 'LOW' ? '' : 'warning' }, risk) : null,
                        h('span.small.faint', `${fmt.relative(a.createdAt)} · 会话 ${a.sessionKey || '—'}`))),
                h('div.row-actions',
                    h('button.btn.btn-sm', { type: 'button', dataset: { act: 'deny' }, onclick: (e) => resolve(a, false, e.currentTarget) }, '拒绝'),
                    h('button.btn.btn-sm.btn-primary', { type: 'button', dataset: { act: 'approve' }, onclick: (e) => resolve(a, true, e.currentTarget) }, '批准一次')));
        }

        async function resolve(a, approved, btn) {
            await Desk.ui.busy(btn, async () => {
                try {
                    await Desk.api.post('/api/security/approvals/' + encodeURIComponent(a.id),
                        { approved, scope: 'ONCE', policyVersion: a.policyVersion || state.policyVersion || undefined });
                    Desk.ui.toast(approved ? '已批准' : '已拒绝', 'success');
                } catch (err) {
                    Desk.ui.toast(err && err.status === 409 ? '该审批已被处理或策略已变化，列表已刷新。' : friendly(err, '处理审批'), 'error');
                }
                await loadApprovals();
                loadEvents();
            });
        }
        async function revoke(g) {
            const ok = await Desk.ui.confirm({ title: '撤销这项授权？', message: '撤销后，同类操作会重新询问你。', confirmLabel: '撤销', danger: true });
            if (!ok) return;
            try {
                await Desk.api.post('/api/security/approvals/grants/' + encodeURIComponent(g.grantId) + '/revoke', {});
                Desk.ui.toast('授权已撤销', 'success');
            } catch (err) { Desk.ui.toast(friendly(err, '撤销授权'), 'error'); }
            await loadApprovals();
        }
        async function ackVerification(v) {
            try { await Desk.api.post('/api/security/approvals/verifications/' + encodeURIComponent(v.id), {}); } catch (err) { Desk.ui.toast(friendly(err, '确认'), 'error'); }
            await loadApprovals();
        }

        // ---------- 审计记录 ----------
        function renderFilters() {
            if (auditFilters.dataset.ready) return;
            auditFilters.dataset.ready = '1';
            const range = h('select.select', { id: 'secRange', 'aria-label': '时间范围', onchange: (e) => { state.range = e.target.value; loadEvents(); } },
                RANGES.map(([v, l]) => h('option', { value: v, selected: v === state.range }, l)));
            const dec = h('select.select', { id: 'secDecision', 'aria-label': '结果', onchange: (e) => { state.decision = e.target.value; loadEvents(); } },
                h('option', { value: '' }, '全部结果'),
                ['ALLOWED', 'APPROVED', 'DENIED', 'SUCCEEDED', 'FAILED', 'BLOCKED', 'EXPIRED'].map((d) => h('option', { value: d }, DECISIONS[d][0])));
            const kw = h('input.input', { id: 'secKeyword', type: 'search', placeholder: '搜索操作或摘要', 'aria-label': '搜索' });
            kw.addEventListener('input', Desk.ui.debounce(() => { state.keyword = kw.value.trim().toLowerCase(); state.page = 1; renderEvents(); }, 150));
            auditFilters.append(range, dec, kw);
        }

        function filtered() {
            const k = state.keyword;
            const list = state.events.slice().sort((a, b) => (b.timestamp || 0) - (a.timestamp || 0));
            if (!k) return list;
            return list.filter((e) => [e.toolId, e.eventType, EVENT_LABEL[e.eventType], e.resultSummary, e.matchedRule, e.sessionKey, e.actor]
                .some((v) => v && String(v).toLowerCase().includes(k)));
        }

        function renderEvents() {
            auditBox.innerHTML = '';
            auditPager.innerHTML = '';
            if (state.eventsError) { auditBox.appendChild(Desk.ui.errorBox(state.eventsError)); return; }
            if (!state.eventsLoaded) { auditBox.appendChild(Desk.ui.loading()); return; }
            const list = filtered();
            if (!list.length) {
                auditBox.appendChild(Desk.ui.empty({ icon: 'list', title: state.events.length ? '没有符合条件的记录' : '这段时间没有审计记录', desc: state.events.length ? '换个关键词试试。' : '有操作经过安全检查后会记录在这里。' }));
                return;
            }
            const pages = Math.max(1, Math.ceil(list.length / PAGE_SIZE));
            state.page = Math.min(state.page, pages);
            const slice = list.slice((state.page - 1) * PAGE_SIZE, state.page * PAGE_SIZE);
            const table = h('table.table.sec-table', h('thead', h('tr', ['时间', '操作', '结果', '摘要'].map((t) => h('th', t)))),
                h('tbody', slice.map((e) => {
                    const [label, kind] = DECISIONS[String(e.decision || '').toUpperCase()] || [e.decision || '—', ''];
                    return h('tr.sec-event', { dataset: { type: e.eventType || '' } },
                        h('td.nowrap.muted', fmt.time(e.timestamp)),
                        h('td', h('div.sec-op', e.toolId || '—'), h('div.small.faint', EVENT_LABEL[e.eventType] || e.eventType || '')),
                        h('td', h('span.badge', { class: kind }, label)),
                        h('td.muted.sec-sum', eventSummary(e)));
                })));
            auditBox.appendChild(h('div.card.flat', table));
            auditPager.append(
                h('span.small.muted', `共 ${list.length} 条`),
                h('span.spacer'),
                h('button.btn.btn-sm', { type: 'button', id: 'secPrev', disabled: state.page <= 1, onclick: () => { state.page--; renderEvents(); } }, '上一页'),
                h('span.small.muted.num', `${state.page} / ${pages}`),
                h('button.btn.btn-sm', { type: 'button', id: 'secNext', disabled: state.page >= pages, onclick: () => { state.page++; renderEvents(); } }, '下一页'));
        }

        function exportCsv() {
            const list = filtered();
            if (!list.length) { Desk.ui.toast('当前没有可导出的记录。', 'warning'); return; }
            const rows = [['时间', '工具', '事件', '结果', '摘要', '会话']].concat(list.map((e) => [
                new Date(e.timestamp).toISOString(), e.toolId, EVENT_LABEL[e.eventType] || e.eventType,
                (DECISIONS[String(e.decision || '').toUpperCase()] || [e.decision])[0], eventSummary(e), e.sessionKey]));
            download('glados-audit.csv', '﻿' + rows.map((r) => r.map(csvCell).join(',')).join('\n'), 'text/csv;charset=utf-8');
            Desk.ui.toast(`已导出 ${list.length} 条记录`, 'success');
        }

        // ---------- 加载 ----------
        async function loadConfig() {
            try {
                const [cfg, models] = await Promise.all([Desk.api.get('/api/config/agent'), Desk.api.get('/api/models').catch(() => [])]);
                if (!state.alive) return;
                state.security = cfg.security || {};
                // E1：SMART 已删除，缺省/未知值统一回落 AUTO（不再出现「智能」）。
                state.mode = state.security.approvalMode || 'AUTO';
                state.policyVersion = state.security.approvalPolicyVersion;
                state.sandboxDiagnostic = cfg.processSandboxDiagnostic || '';
                state.models = Array.isArray(models) ? models : [];
                renderStatus(); renderModes(); renderPolicy(); renderSandbox(); renderAdvanced();
            } catch (err) {
                if (!state.alive) return;
                const msg = friendly(err, '查看安全设置');
                modeBox.innerHTML = '';
                modeBox.appendChild(Desk.ui.errorBox(msg));
                policyBox.innerHTML = '';
                policyBox.appendChild(h('div.set-row.muted', msg));
            }
        }

        async function loadApprovals() {
            try {
                const [data, grants] = await Promise.all([
                    Desk.api.get('/api/security/approvals'),
                    Desk.api.get('/api/security/approvals/grants').catch(() => ({ grants: [] })),
                ]);
                if (!state.alive) return;
                state.approvals = data.approvals || [];
                state.auditing = data.auditing || [];
                state.verifications = data.pendingVerifications || [];
                state.grants = (grants && grants.grants) || [];
                state.approvalsError = '';
            } catch (err) {
                if (!state.alive) return;
                state.approvalsError = friendly(err, '查看审批');
            }
            renderApprovals();
            renderStatus();
        }

        async function loadEvents() {
            const span = (RANGES.find((r) => r[0] === state.range) || RANGES[1])[2];
            const q = new URLSearchParams({ from: String(Date.now() - span), to: String(Date.now() + 60e3) });
            if (state.decision) q.set('decision', state.decision);
            try {
                const data = await Desk.api.get('/api/security/approvals/audit?' + q);
                if (!state.alive) return;
                state.events = data.events || [];
                state.eventsError = '';
            } catch (err) {
                if (!state.alive) return;
                state.eventsError = friendly(err, '查看审计记录');
            }
            state.eventsLoaded = true;
            state.page = 1;
            renderEvents();
        }

        renderStatus(); renderModes(); renderPolicy(); renderFilters(); renderEvents(); renderApprovals();
        const auditSection = auditBox.closest('.sec-section');
        auditSection.dataset.securitySection = 'audit';
        auditSection.tabIndex = -1;
        const pendingSection = pendingBox.closest('.sec-section');
        pendingSection.dataset.securitySection = 'pending';
        pendingSection.tabIndex = -1;
        Promise.allSettled([loadConfig(), loadApprovals(), loadEvents()]).then(() => {
            const target = ctx && ctx.params.focus === 'audit' ? auditSection : ctx && ctx.params.focus === 'pending' ? pendingSection : null;
            if (state.alive && target) {
                target.scrollIntoView({ block: 'start' });
                target.focus({ preventScroll: true });
            }
        });

        return () => { state.alive = false; offs.forEach((off) => off()); };
    }

    Desk.settings.register({ id: 'security', title: '安全与权限', icon: 'shield', order: 30, render });
})();
