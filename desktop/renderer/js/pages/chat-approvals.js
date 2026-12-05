// 对话页 · 内嵌审批卡 + 轮询。后端接口：
//   GET  /api/security/approvals            → { approvals:[...], auditing:[...], pendingVerifications:[...] }
//   POST /api/security/approvals/{id}       → body { approved, scope: ONCE|SESSION|TURN_DELEGATED, policyVersion }
//   GET  /api/security/approvals/{id}/diff  → { downloadPath }，再 GET downloadPath 取完整 diff 文本
(function () {
    const Desk = window.Desk;
    const { h } = Desk.ui;
    const parts = (Desk.chatParts = Desk.chatParts || {});

    const OP_LABEL = {
        FILE_READ: '读取文件', FILE_WRITE: '写入文件', FILE_EDIT: '编辑文件', DIRECTORY_LIST: '查看目录',
        PROCESS_EXECUTION: '运行命令', NETWORK_REQUEST: '访问网络', UNKNOWN: '执行受限操作',
    };
    const RISK_LABEL = { SAFE: '低风险', NORMAL: '一般风险', HIGH: '高风险', CRITICAL: '严重风险', UNKNOWN: '风险待确认' };
    const RISK_BADGE = { SAFE: 'success', NORMAL: '', HIGH: 'orange', CRITICAL: 'error', UNKNOWN: 'warning' };

    const arr = (v) => (Array.isArray(v) ? v : []);

    function summaryOf(item) {
        const verb = OP_LABEL[item.operationKind] || item.permission || '执行受限操作';
        const n = arr(item.canonicalPaths).length;
        let s = verb + (n ? ` · ${n} 个资源` : '');
        if (item.requestCount > 1) s += ` · 已合并 ${item.requestCount} 次请求`;
        return s;
    }

    function kv(label, value) {
        return h('div.chat-ap-kv', h('span.faint', label), h('span', value));
    }

    function resourcePaths(paths) {
        const values = arr(paths);
        if (!values.length) return '未提供路径';
        const wrap = h('div.chat-ap-resources');
        values.forEach((p) => {
            const row = h('div.chat-ap-resource', h('code', p));
            if (/^(?:[A-Za-z]:[\\/]|\\\\|\/)/.test(String(p)) && Desk.files?.reveal) {
                row.appendChild(h('button.btn.btn-ghost.btn-icon.btn-sm', {
                    type: 'button', title: '在系统文件管理器中显示', 'aria-label': '在系统文件管理器中显示',
                    html: Desk.icon('folder'), onclick: () => Desk.files.reveal(p),
                }));
            }
            wrap.appendChild(row);
        });
        return wrap;
    }

    async function downloadDiff(id) {
        try {
            const meta = await Desk.api.get(`/api/security/approvals/${encodeURIComponent(id)}/diff`);
            const res = await Desk.api.fetch(meta.downloadPath);
            if (!res.ok) throw new Error(`HTTP ${res.status}`);
            const url = URL.createObjectURL(await res.blob());
            const a = h('a', { href: url, download: `approval-${id}.diff` });
            document.body.appendChild(a);
            a.click();
            a.remove();
            setTimeout(() => URL.revokeObjectURL(url), 4000);
        } catch (err) {
            Desk.ui.toast('下载 diff 失败：' + err.message, 'error');
        }
    }

    /** 构造一张审批卡。onResolved(id, ok) 在请求结束后回调（用于立即刷新）。 */
    function buildCard(item, onResolved) {
        const audit = item.auditAi;
        const buttons = [];
        const act = (label, approved, scope, cls) => {
            const btn = h('button.btn.btn-sm', { type: 'button', class: cls || '', dataset: { action: approved ? (scope || 'ONCE') : 'REJECT' } }, label);
            btn.addEventListener('click', async () => {
                buttons.forEach((b) => { b.disabled = true; });
                try {
                    await Desk.api.post(`/api/security/approvals/${encodeURIComponent(item.id)}`,
                        { approved, scope: scope || 'ONCE', policyVersion: item.policyVersion || undefined });
                    if (onResolved) onResolved(item.id, true);
                } catch (err) {
                    Desk.ui.toast(err.status === 409 ? '审批状态已变化，已刷新' : '审批处理失败：' + err.message, err.status === 409 ? 'warning' : 'error');
                    buttons.forEach((b) => { b.disabled = false; });
                    if (onResolved) onResolved(item.id, false);
                }
            });
            buttons.push(btn);
            return btn;
        };

        const detail = h('div.chat-ap-detail', { hidden: true },
            kv('风险', RISK_LABEL[item.risk] || item.risk || '风险待确认'),
            kv('资源', resourcePaths(item.canonicalPaths)),
            kv('网络目标', arr(item.networkTargets).length ? arr(item.networkTargets).join('\n') : '不包含联网'),
            kv('有效期', item.expiresAt ? '截至 ' + new Date(item.expiresAt).toLocaleString('zh-CN', { hour12: false }) : '由本次审批决定'),
            kv('不会授予', arr(item.wouldNotGrant).join('、') || '其他未列明能力'),
            arr(item.matchedRules).length ? kv('命中规则', arr(item.matchedRules).map((r) => r.ruleName || r.ruleId).join('、')) : null,
            item.approvalPaused ? kv('已暂停派发', '同一根任务的待审批请求达到上限，处理此卡后才会继续。') : null,
            item.inlineDiff ? h('div.chat-ap-diff',
                h('div.faint.small', `${item.diffFileCount || 0} 个文件 · +${item.diffAddedLines || 0} / -${item.diffRemovedLines || 0} 行`),
                h('pre.chat-act-pre', item.inlineDiff),
                item.fullDiffAvailable ? h('button.btn.btn-sm', { type: 'button', onclick: () => downloadDiff(item.id) }, '下载完整 diff') : null) : null);
        const toggle = h('button.btn.btn-ghost.btn-sm', { type: 'button', onclick: () => {
            detail.hidden = !detail.hidden;
            toggle.textContent = detail.hidden ? '查看影响范围' : '收起详情';
        } }, '查看影响范围');

        const card = h('article.chat-ap-card', { dataset: { approvalId: item.id }, role: 'group', 'aria-label': '审批请求' },
            h('div.chat-ap-head',
                h('span.chat-ap-ico', { html: Desk.icon('shield') }),
                h('span.chat-ap-title', '需要你的审批'),
                h('span.badge', { class: RISK_BADGE[item.risk] || '' }, RISK_LABEL[item.risk] || '风险待确认'),
                h('span.spacer'),
                item.status && item.status !== 'PENDING' ? h('span.badge.warning', item.status) : null),
            h('div.chat-ap-sum', summaryOf(item)),
            item.command ? h('code.chat-ap-cmd', item.command) : (arr(item.canonicalPaths).length ? h('code.chat-ap-cmd', arr(item.canonicalPaths)[0]) : null),
            h('div.chat-ap-why.muted.small', item.reasonDetail || item.justification || '请求执行受限操作，请确认后继续。'),
            audit ? h('div.chat-ap-audit.small', { class: audit.decision === 'DENY' ? 'deny' : '' },
                h('span.faint', '安全审计 AI：'), h('span', audit.summary || audit.decision || '已审计'),
                audit.riskLevel ? h('span.badge', audit.riskLevel) : null) : null,
            detail,
            h('div.chat-ap-actions',
                act('仅允许这一次', true, 'ONCE', 'btn-primary'),
                item.turnScopeAllowed === true ? act('本轮允许（含子 Agent）', true, 'TURN_DELEGATED') : null,
                item.sessionScopeAllowed === false ? null : act('允许当前会话', true, 'SESSION'),
                act('拒绝', false, 'ONCE', 'btn-danger'),
                h('span.spacer'), toggle));
        return card;
    }

    function buildVerificationCard(item, onResolved) {
        const button = h('button.btn.btn-primary.btn-sm', { type: 'button', onclick: async () => {
            button.disabled = true;
            try {
                await Desk.api.post('/api/security/approvals/verifications/' + encodeURIComponent(item.id), {});
                onResolved();
            } catch (err) {
                Desk.ui.toast('确认失败：' + err.message, 'error');
                button.disabled = false;
                if (err.status === 404 || err.status === 409) onResolved();
            }
        } }, '我已知悉');
        return h('article.chat-ap-card', { dataset: { verificationId: item.id }, role: 'group', 'aria-label': '执行结果待确认' },
            h('div.chat-ap-head', h('span', { html: Desk.icon('alert') }), h('strong', '执行结果待确认')),
            h('p.small.muted', '应用重启时此操作仍在执行，实际结果需要你核实。'),
            item.command ? h('pre.chat-act-pre', item.command) : h('p', item.toolId || item.permission || '受限操作'),
            h('div.chat-ap-actions', button));
    }

    /** 轮询控制器：list() 返回最近一次快照；onChange(list, auditing, fresh[]) 在列表变化时回调。 */
    function createPoller({ onChange }) {
        let timer = 0;
        let fast = false;
        let inflight = false;
        let signature = '';
        let seen = new Set();
        let list = [];
        let auditing = [];
        let verifications = [];
        let primed = false;
        let stopped = true;

        async function refresh() {
            if (inflight) return;
            inflight = true;
            try {
                const data = await Desk.api.get('/api/security/approvals');
                list = arr(data && data.approvals);
                auditing = arr(data && data.auditing);
                verifications = arr(data && data.pendingVerifications);
                const sig = list.map((a) => `${a.id}:${a.status}:${a.reasonDetail || ''}`).join('|') + '#' + auditing.map((a) => a.operationId).join(',') + '#' + verifications.map((a) => a.id + ':' + a.status).join(',');
                const fresh = primed ? list.filter((a) => !seen.has(a.id)) : [];
                list.forEach((a) => seen.add(a.id));
                primed = true;
                if (sig !== signature || fresh.length) { signature = sig; onChange(list, auditing, fresh, verifications); }
            } catch (_) { /* 后端暂不可达：保持上次状态，下个周期再试 */ } finally { inflight = false; }
        }
        function schedule() {
            clearTimeout(timer);
            if (stopped) return;
            timer = setTimeout(async () => {
                if (!document.hidden) await refresh();
                schedule();
            }, fast ? 1500 : 5000);
        }
        return {
            start() { if (!stopped) return; stopped = false; refresh().then(schedule); },
            stop() { stopped = true; clearTimeout(timer); },
            setFast(v) { const was = fast; fast = !!v; if (fast && !was) { schedule(); refresh(); } },
            refresh,
            list: () => list,
            auditing: () => auditing,
            verifications: () => verifications,
        };
    }

    parts.approvals = { buildCard, buildVerificationCard, createPoller, summaryOf };
})();
