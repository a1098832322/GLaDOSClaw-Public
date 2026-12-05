// Read-only security approval audit page. It never resolves approvals or retries tools.
(function () {
    const PAGE_KEY = 'security-audit:events';
    const GROUPS_PER_PAGE = 25;
    const DETAIL_EVENTS_PER_PAGE = 25;

    function localDateTime(ms) {
        const date = new Date(ms);
        const pad = value => String(value).padStart(2, '0');
        return `${date.getFullYear()}-${pad(date.getMonth() + 1)}-${pad(date.getDate())}T${pad(date.getHours())}:${pad(date.getMinutes())}`;
    }

    function queryTime(value, fallback) {
        const parsed = value ? Date.parse(value) : NaN;
        return Number.isFinite(parsed) ? parsed : fallback;
    }

    const auditFilterChoices = [
        { id: 'securityAuditTool', key: 'toolId', empty: '全部工具', select: true },
        { id: 'securityAuditRule', key: 'matchedRule', empty: '全部规则', select: true },
        { id: 'securityAuditModel', key: 'preset', empty: '全部审计模型', select: true },
        { id: 'securityAuditSession', key: 'sessionKey', list: 'securityAuditSessionChoices' },
        { id: 'securityAuditOperation', key: 'operationIds', list: 'securityAuditOperationChoices' },
        { id: 'securityAuditActor', key: 'actor', list: 'securityAuditActorChoices' }
    ];

    function eventValues(event, key) {
        if (key === 'operationIds') return [event.operationId, event.approvalId];
        return [event[key]];
    }

    function uniqueSorted(values) {
        return Array.from(new Set(values.map(value => String(value || '').trim()).filter(Boolean)))
            .sort((a, b) => a.localeCompare(b, 'zh-CN'));
    }

    GLaDOSConsole.prototype.loadSecurityAuditPage = function () {
        const form = document.getElementById('securityAuditFilters');
        const from = document.getElementById('securityAuditFrom');
        const to = document.getElementById('securityAuditTo');
        if (!form || !from || !to) return;
        if (!form.dataset.bound) {
            form.dataset.bound = '1';
            const now = Date.now();
            from.value = localDateTime(now - 24 * 60 * 60 * 1000);
            to.value = localDateTime(now);
            form.addEventListener('submit', event => {
                event.preventDefault();
                this.loadSecurityAuditRecords();
            });
            document.getElementById('securityAuditRefreshBtn')?.addEventListener('click', () => this.loadSecurityAuditRecords());
            document.getElementById('securityAuditResetBtn')?.addEventListener('click', () => {
                const current = Date.now();
                from.value = localDateTime(current - 24 * 60 * 60 * 1000);
                to.value = localDateTime(current);
                ['Decision', 'ApprovalType', 'Tool', 'Rule', 'Session', 'Operation', 'Model', 'Actor'].forEach(name => {
                    const field = document.getElementById('securityAudit' + name);
                    if (field) field.value = '';
                });
                this.loadSecurityAuditRecords();
            });
            document.getElementById('securityAuditDetailClose')?.addEventListener('click', () => this.closeSecurityAuditDetail());
            document.getElementById('securityAuditDetailDialog')?.addEventListener('cancel', event => {
                event.preventDefault();
                this.closeSecurityAuditDetail();
            });
            document.getElementById('securityAuditDetailDialog')?.addEventListener('keydown', event => {
                if (event.key !== 'Escape') return;
                event.preventDefault();
                this.closeSecurityAuditDetail();
            });
        }
        this.loadSecurityAuditRecords();
    };

    GLaDOSConsole.prototype.securityAuditParams = function (operationOnly) {
        const params = new URLSearchParams();
        const now = Date.now();
        if (!operationOnly) {
            params.set('from', String(queryTime(document.getElementById('securityAuditFrom')?.value,
                now - 24 * 60 * 60 * 1000)));
            params.set('to', String(queryTime(document.getElementById('securityAuditTo')?.value, now)));
            const fields = [
                ['decision', 'securityAuditDecision'], ['approvalType', 'securityAuditApprovalType'],
                ['toolId', 'securityAuditTool'],
                ['rule', 'securityAuditRule'], ['sessionKey', 'securityAuditSession'],
                ['operationId', 'securityAuditOperation'], ['model', 'securityAuditModel'],
                ['actor', 'securityAuditActor']
            ];
            fields.forEach(([key, id]) => {
                const value = document.getElementById(id)?.value.trim().slice(0, 200);
                if (value) params.set(key, value);
            });
        }
        // 团队深链：从团队审计入口进入时按当前团队过滤，不混入其他团队。
        if (this._securityAuditTeamId) params.set('teamId', this._securityAuditTeamId);
        return params;
    };

    GLaDOSConsole.prototype.loadSecurityAuditRecords = async function () {
        const groups = document.getElementById('securityAuditGroups');
        const notice = document.getElementById('securityAuditNotice');
        if (!groups) return;
        const fromMs = queryTime(document.getElementById('securityAuditFrom')?.value, NaN);
        const toMs = queryTime(document.getElementById('securityAuditTo')?.value, NaN);
        if (Number.isFinite(fromMs) && Number.isFinite(toMs) && fromMs > toMs) {
            this.renderSecurityAuditNotice('开始时间不能晚于结束时间。');
            return;
        }
        const hasData = groups.dataset.dataLoaded === 'true';
        if (!hasData) this.renderSecurityAuditState('loading');
        if (notice) notice.textContent = '';
        try {
            const query = this.securityAuditParams(false).toString();
            const response = await this.guardedRequest(PAGE_KEY,
                '/api/security/approvals/audit?' + query, { cache: 'no-store' });
            if (!response) return;
            const payload = await response.json().catch(() => ({}));
            if (!response.ok) {
                if (groups.dataset.dataLoaded === 'true') {
                    this.renderSecurityAuditNotice(`刷新失败（HTTP ${response.status}），当前显示上次返回的数据。`);
                } else {
                    this.renderSecurityAuditState(response.status === 401 ? 'unauthorized' : response.status === 403 ? 'forbidden' : 'error',
                        payload.error || `无法读取审计记录（HTTP ${response.status}）`);
                }
                return;
            }
            const events = Array.isArray(payload.events) ? payload.events : [];
            this.renderSecurityAuditScope(payload.scope);
            this.updateSecurityAuditFilterChoices(events);
            this.renderSecurityAuditGroups(events);
            groups.dataset.dataLoaded = 'true';
            const retention = payload.retentionDays == null ? '未提供' : `${payload.retentionDays} 天`;
            const meta = document.getElementById('securityAuditMeta');
            if (meta) meta.textContent = `本次返回 ${events.length} 条事件 · 涉及 ${this.securityAuditGroupCount(events)} 次操作 · 在线保留 ${retention} · 刷新于 ${new Date().toLocaleTimeString('zh-CN', { hour12: false })}`;
            groups.dataset.lastSuccessAt = String(Date.now());
        } catch (error) {
            if (GLaDOSConsole.isCancellation(error)) return;
            if (groups.dataset.dataLoaded === 'true') {
                this.renderSecurityAuditNotice('刷新失败，当前显示上次返回的数据。');
            } else {
                this.renderSecurityAuditState('error', error.message || '暂时无法读取审计记录');
            }
        }
    };

    GLaDOSConsole.prototype.updateSecurityAuditFilterChoices = function (events) {
        const records = Array.isArray(events) ? events : [];
        auditFilterChoices.forEach(choice => {
            const field = document.getElementById(choice.id);
            if (!field) return;
            const current = String(field.value || '').trim();
            const values = uniqueSorted(records.flatMap(event => eventValues(event, choice.key)));
            if (current && !values.includes(current)) values.unshift(current);
            if (choice.select) {
                field.innerHTML = '';
                const empty = document.createElement('option');
                empty.value = '';
                empty.textContent = choice.empty;
                field.appendChild(empty);
                values.forEach(value => {
                    const option = document.createElement('option');
                    option.value = value;
                    option.textContent = value;
                    field.appendChild(option);
                });
                field.value = current;
                return;
            }
            const list = document.getElementById(choice.list);
            if (!list) return;
            list.replaceChildren(...values.map(value => {
                const option = document.createElement('option');
                option.value = value;
                return option;
            }));
        });
    };

    GLaDOSConsole.prototype.renderSecurityAuditScope = function (scope) {
        const label = document.getElementById('securityAuditScope');
        const actorGroup = document.getElementById('securityAuditActorGroup');
        const global = scope === 'operator.audit';
        if (label) label.textContent = scope ? `查看范围：${global ? '全局' : '本人'}` : '查看范围：范围未知';
        if (actorGroup) actorGroup.hidden = !global;
    };

    GLaDOSConsole.prototype.renderSecurityAuditState = function (state, detail) {
        const groups = document.getElementById('securityAuditGroups');
        if (!groups) return;
        groups.innerHTML = '';
        const title = state === 'loading' ? '正在读取审计记录' : state === 'unauthorized' ? '登录已失效'
            : state === 'forbidden' ? '暂无访问权限' : '加载失败';
        const box = document.createElement('div');
        box.className = `security-audit-state security-audit-state-${state}`;
        const strong = document.createElement('strong');
        strong.textContent = title;
        const p = document.createElement('p');
        p.textContent = detail || (state === 'loading' ? '正在读取最近 24 小时的记录。' : '请稍后重试。');
        box.append(strong, p);
        if (state !== 'loading') {
            const retry = document.createElement('button');
            retry.type = 'button';
            retry.className = 'btn btn-secondary';
            retry.textContent = '重试';
            retry.addEventListener('click', () => this.loadSecurityAuditRecords());
            box.appendChild(retry);
        }
        groups.appendChild(box);
    };

    GLaDOSConsole.prototype.renderSecurityAuditNotice = function (message) {
        const notice = document.getElementById('securityAuditNotice');
        if (notice) notice.textContent = message;
    };

    GLaDOSConsole.prototype.renderSecurityAuditGroups = function (events) {
        const groups = document.getElementById('securityAuditGroups');
        if (!groups) return;
        groups.innerHTML = '';
        if (!events.length) {
            const empty = document.createElement('div');
            empty.className = 'security-audit-state security-audit-state-empty';
            const title = document.createElement('strong');
            title.textContent = '该筛选范围内没有记录';
            const detail = document.createElement('p');
            detail.textContent = '可以调整筛选条件，或重置为最近 24 小时。';
            const reset = document.createElement('button');
            reset.type = 'button';
            reset.className = 'btn btn-secondary';
            reset.textContent = '重置筛选';
            reset.addEventListener('click', () => document.getElementById('securityAuditResetBtn')?.click());
            empty.append(title, detail, reset);
            groups.appendChild(empty);
            return;
        }
        const sortedGroups = this.groupSecurityAuditEvents(events);
        this._securityAuditGroupedGroups = sortedGroups;
        this.renderSecurityAuditGroupPage(1);
    };

    GLaDOSConsole.prototype.groupSecurityAuditEvents = function (events) {
        const grouped = new Map();
        events.forEach((event, index) => {
            const operation = String(event.operationId || '').trim();
            const approval = String(event.approvalId || '').trim();
            const key = operation ? `operation:${operation}` : approval ? `approval:${approval}` : `event:${index}`;
            if (!grouped.has(key)) grouped.set(key, []);
            grouped.get(key).push(event);
        });
        const sortedGroups = Array.from(grouped.values()).map(group => group.slice().sort((a, b) =>
            Number(a.timestamp || 0) - Number(b.timestamp || 0)));
        sortedGroups.sort((a, b) => Number(b[b.length - 1]?.timestamp || 0) - Number(a[a.length - 1]?.timestamp || 0));
        return sortedGroups;
    };

    GLaDOSConsole.prototype.renderSecurityAuditGroupPage = function (page) {
        const groups = document.getElementById('securityAuditGroups');
        const allGroups = this._securityAuditGroupedGroups || [];
        if (!groups || !allGroups.length) return;
        const totalPages = Math.ceil(allGroups.length / GROUPS_PER_PAGE);
        const currentPage = Math.max(1, Math.min(page, totalPages));
        this._securityAuditGroupPage = currentPage;
        groups.innerHTML = '';
        allGroups.slice((currentPage - 1) * GROUPS_PER_PAGE, currentPage * GROUPS_PER_PAGE).forEach(group => {
            const card = document.createElement('article');
            card.className = 'security-audit-group';
            const first = group[0] || {};
            const heading = document.createElement('div');
            heading.className = 'security-audit-group-heading';
            const title = document.createElement('strong');
            title.textContent = first.operationId ? `操作 ${first.operationId}`
                : first.approvalId ? `审批 ${first.approvalId}` : '未关联标识的事件';
            const count = document.createElement('span');
            count.textContent = `${group.length} 条事件`;
            heading.append(title, count);
            const summary = document.createElement('p');
            summary.className = 'security-audit-group-summary';
            summary.textContent = this.securityAuditSummary(group);
            const tool = document.createElement('span');
            tool.className = 'security-audit-group-tool';
            tool.textContent = `工具：${first.toolId || '未知'}`;
            const button = document.createElement('button');
            button.type = 'button';
            button.className = 'btn btn-secondary';
            button.textContent = '查看详情';
            button.addEventListener('click', () => this.loadSecurityAuditDetail(first.operationId || first.approvalId, group));
            card.append(heading, tool, summary, button);
            groups.appendChild(card);
        });
        if (totalPages > 1) {
            const pagination = document.createElement('nav');
            pagination.className = 'security-audit-pagination';
            pagination.setAttribute('aria-label', '审计记录分页');
            const previous = document.createElement('button');
            previous.type = 'button';
            previous.className = 'btn btn-secondary';
            previous.textContent = '上一页';
            previous.disabled = currentPage === 1;
            previous.addEventListener('click', () => this.renderSecurityAuditGroupPage(currentPage - 1));
            const status = document.createElement('span');
            status.textContent = `第 ${currentPage} / ${totalPages} 页，共 ${allGroups.length} 次操作`;
            const next = document.createElement('button');
            next.type = 'button';
            next.className = 'btn btn-secondary';
            next.textContent = '下一页';
            next.disabled = currentPage === totalPages;
            next.addEventListener('click', () => this.renderSecurityAuditGroupPage(currentPage + 1));
            pagination.append(previous, status, next);
            groups.appendChild(pagination);
        }
    };

    GLaDOSConsole.prototype.securityAuditGroupCount = function (events) {
        const keys = new Set();
        (events || []).forEach((event, index) => {
            const operation = String(event.operationId || '').trim();
            const approval = String(event.approvalId || '').trim();
            keys.add(operation ? `operation:${operation}` : approval ? `approval:${approval}` : `event:${index}`);
        });
        return keys.size;
    };

    GLaDOSConsole.prototype.securityAuditIsExecutionEvent = function (event) {
        const type = String(event?.eventType || '').toLowerCase();
        return type.startsWith('execution_') || type === 'post_approval_failure';
    };

    GLaDOSConsole.prototype.securityAuditSummary = function (events) {
        const authorization = events.filter(event => !this.securityAuditIsExecutionEvent(event));
        const execution = events.filter(event => this.securityAuditIsExecutionEvent(event));
        const authText = authorization.length ? `授权：${this.securityAuditAuthorizationLabel(authorization[authorization.length - 1])}` : '授权：未见记录';
        let executionText = '执行：结果未知/未见执行记录';
        const finished = execution.find(event => event.eventType === 'execution_finished');
        if (finished) executionText = `执行：${this.securityAuditExecutionResultLabel(finished.decision)}`;
        else if (execution.some(event => event.eventType === 'execution_blocked')) executionText = '执行：已阻断';
        else if (execution.some(event => event.eventType === 'execution_started')) executionText = '执行：进行中';
        return `${authText} · ${executionText}`;
    };

    GLaDOSConsole.prototype.securityAuditExecutionResultLabel = function (decision) {
        const normalized = String(decision || '').toUpperCase();
        if (normalized === 'SUCCEEDED') return '成功';
        if (normalized === 'FAILED') return '失败';
        if (normalized === 'CANCELLED' || normalized === 'CANCELED') return '已取消';
        if (normalized === 'TIMEOUT' || normalized === 'TIMED_OUT') return '已超时';
        return normalized ? `结果未知（${decision}）` : '结果未知';
    };

    GLaDOSConsole.prototype.securityAuditAuthorizationLabel = function (event) {
        const type = String(event?.eventType || '').toLowerCase();
        if (type === 'ai_approved') return 'AI允许';
        if (type === 'full_auto_allowed') return '全自动允许';
        if (type === 'auto_allowed' || type === 'maintenance_auto_allowed') return '自动允许';
        if (type === 'approved' || type === 'grant_reused' || type === 'execution_revalidated') return '人工/既有授权';
        return this.securityAuditDecisionLabel(event?.decision);
    };

    GLaDOSConsole.prototype.securityAuditEventLabel = function (eventType) {
        const labels = {
            requested: '请求授权', approved: '人工批准', denied: '人工拒绝', ai_approved: 'AI审查允许',
            full_auto_allowed: '全自动允许', auto_allowed: '自动允许', execution_started: '开始执行',
            execution_finished: '执行结束', execution_blocked: '执行阻断', post_approval_failure: '批准后执行失败',
            expired: '授权超时', cancelled: '已取消', audit_requires_human: '转人工审批'
        };
        return labels[eventType] || `未知事件（${eventType || 'unknown'}）`;
    };

    GLaDOSConsole.prototype.securityAuditDecisionLabel = function (decision) {
        const labels = { ALLOWED: '已允许', APPROVED: '已批准', DENIED: '已拒绝', FAILED: '执行失败',
            SUCCEEDED: '执行成功', BLOCKED: '执行阻断', PENDING: '待处理', EXPIRED: '已超时' };
        return labels[decision] || (decision ? `未知（${decision}）` : '未知');
    };

    GLaDOSConsole.prototype.loadSecurityAuditDetail = async function (id, fallbackEvents) {
        if (!id) {
            this.openSecurityAuditDetail(fallbackEvents);
            return;
        }
        try {
            // 详情查询只带 operationId/approvalId，不继承列表的决策和工具筛选，
            // 以免完整时间线被当前筛选条件截断。
            const query = new URLSearchParams({ operationId: id });
            const response = await this.guardedRequest(PAGE_KEY + ':detail',
                '/api/security/approvals/audit?' + query.toString(), { cache: 'no-store' });
            if (!response) return;
            const payload = await response.json().catch(() => ({}));
            if (!response.ok) {
                this.renderSecurityAuditNotice(`详情读取失败（HTTP ${response.status}）。`);
                return;
            }
            const detailEvents = Array.isArray(payload.events) ? payload.events : fallbackEvents;
            this.openSecurityAuditDetail(detailEvents);
        } catch (error) {
            if (!GLaDOSConsole.isCancellation(error)) this.renderSecurityAuditNotice('详情读取失败，请稍后重试。');
        }
    };

    GLaDOSConsole.prototype.openSecurityAuditDetail = function (events) {
        const dialog = document.getElementById('securityAuditDetailDialog');
        const body = document.getElementById('securityAuditDetailBody');
        if (!dialog || !body) return;
        this._securityAuditLastFocus = document.activeElement;
        const list = Array.isArray(events) ? events.slice().sort((a, b) => Number(a.timestamp || 0) - Number(b.timestamp || 0)) : [];
        this._securityAuditDetailEvents = list;
        this._securityAuditDetailPage = 1;
        this.renderSecurityAuditDetailPage();
        if (!dialog.open) dialog.showModal();
        document.getElementById('securityAuditDetailClose')?.focus();
    };

    GLaDOSConsole.prototype.renderSecurityAuditDetailPage = function () {
        const body = document.getElementById('securityAuditDetailBody');
        if (!body) return;
        const list = this._securityAuditDetailEvents || [];
        const totalPages = Math.max(1, Math.ceil(list.length / DETAIL_EVENTS_PER_PAGE));
        const currentPage = Math.max(1, Math.min(this._securityAuditDetailPage || 1, totalPages));
        this._securityAuditDetailPage = currentPage;
        body.innerHTML = '';
        if (!list.length) {
            const empty = document.createElement('p');
            empty.className = 'security-audit-detail-empty';
            empty.textContent = '该操作没有可显示的时间线记录。';
            body.appendChild(empty);
            return;
        }
        const shown = list.slice((currentPage - 1) * DETAIL_EVENTS_PER_PAGE, currentPage * DETAIL_EVENTS_PER_PAGE);
        shown.forEach(event => {
            const item = document.createElement('article');
            item.className = 'security-audit-detail-event';
            const title = document.createElement('strong');
            title.textContent = `${this.securityAuditEventLabel(event.eventType)} · ${this.securityAuditDecisionLabel(event.decision)}`;
            const time = document.createElement('time');
            time.textContent = event.timestamp ? new Date(event.timestamp).toLocaleString('zh-CN', { hour12: false }) : '时间未知';
            const copy = document.createElement('p');
            const parts = [];
            if (event.toolId) parts.push(`工具：${event.toolId}`);
            if (event.scope) parts.push(`范围：${event.scope}`);
            if (event.preset) parts.push(`模式/模型：${event.preset}`);
            if (event.matchedRule) parts.push(`原因：${event.matchedRule}`);
            if (event.exitCode != null) parts.push(`退出码：${event.exitCode}`);
            if (event.durationMs) parts.push(`耗时：${event.durationMs} ms`);
            if (event.resultSummary) parts.push(`结果摘要：${event.resultSummary}`);
            copy.textContent = parts.join(' · ') || '没有可显示的附加信息';
            item.append(title, time, copy);
            const technical = document.createElement('details');
            const technicalSummary = document.createElement('summary');
            technicalSummary.textContent = '技术详情';
            const technicalBody = document.createElement('p');
            technicalBody.textContent = [
                event.eventType ? `事件码：${event.eventType}` : '',
                event.operationId ? `操作 ID：${event.operationId}` : '',
                event.approvalId ? `审批 ID：${event.approvalId}` : '',
                event.policyVersion ? `策略版本：${event.policyVersion}` : '',
                event.actor ? `主体：${event.actor}` : '',
                event.sessionKey ? `会话：${event.sessionKey}` : ''
            ].filter(Boolean).join(' · ') || '没有可显示的技术信息';
            technical.append(technicalSummary, technicalBody);
            item.appendChild(technical);
            body.appendChild(item);
        });
        if (totalPages > 1) {
            const pagination = document.createElement('nav');
            pagination.className = 'security-audit-pagination security-audit-detail-pagination';
            pagination.setAttribute('aria-label', '操作时间线分页');
            const previous = document.createElement('button');
            previous.type = 'button';
            previous.className = 'btn btn-secondary';
            previous.textContent = '上一页';
            previous.disabled = currentPage === 1;
            previous.addEventListener('click', () => {
                this._securityAuditDetailPage = currentPage - 1;
                this.renderSecurityAuditDetailPage();
            });
            const status = document.createElement('span');
            status.textContent = `第 ${currentPage} / ${totalPages} 页，共 ${list.length} 条事件`;
            const next = document.createElement('button');
            next.type = 'button';
            next.className = 'btn btn-secondary';
            next.textContent = '下一页';
            next.disabled = currentPage === totalPages;
            next.addEventListener('click', () => {
                this._securityAuditDetailPage = currentPage + 1;
                this.renderSecurityAuditDetailPage();
            });
            pagination.append(previous, status, next);
            body.appendChild(pagination);
        }
    };

    GLaDOSConsole.prototype.closeSecurityAuditDetail = function () {
        const dialog = document.getElementById('securityAuditDetailDialog');
        if (dialog?.open) dialog.close();
        if (this._securityAuditLastFocus && document.contains(this._securityAuditLastFocus)) {
            this._securityAuditLastFocus.focus();
        }
    };
})();
