// GLaDOS Web Console - Evolution Review Module

GLaDOSConsole.prototype.setEvolutionMetric = function (id, value) {
    var element = document.getElementById(id);
    if (element) element.textContent = value;
};

GLaDOSConsole.prototype.normalizeEvolutionProposals = function (data) {
    if (Array.isArray(data)) return data;
    return data && Array.isArray(data.proposals) ? data.proposals : [];
};

GLaDOSConsole.prototype.getEvolutionProposalStatus = function (proposal) {
    return String(proposal && proposal.status || '').toLowerCase();
};

GLaDOSConsole.prototype.scrollToEvolutionSection = function (sectionId) {
    var section = document.getElementById(sectionId);
    if (!section) return;
    section.scrollIntoView({ behavior: document.body.classList.contains('low-power') ? 'auto' : 'smooth', block: 'start' });
    var heading = section.querySelector('h3');
    if (heading) {
        heading.setAttribute('tabindex', '-1');
        window.setTimeout(function () { heading.focus({ preventScroll: true }); }, 350);
    }
};

GLaDOSConsole.prototype.loadEvolutionPage = async function () {
    this.loadReflectionProposals();
    this.loadToolHealth();
    this.loadPromptStats();
};

GLaDOSConsole.prototype.loadReflectionProposals = async function () {
    var tbody = document.getElementById('proposalsTableBody');
    if (!tbody?.dataset.dataLoaded) this.renderTableState(tbody, 'loading', 6);
    try {
        var r = await this.guardedRequest('evolution:proposals', '/api/reflection/proposals');
        if (!r) return;
        if (!r.ok) {
            this.handleListLoadFailure(tbody, this.getHttpState(r), { colspan: 6, detail: await this.getResponseErrorMessage(r, '修复方案加载失败'), onRetry: () => this.loadReflectionProposals() });
            return;
        }
        var list = this.normalizeEvolutionProposals(await r.json());
        if (!Array.isArray(list) || list.length === 0) {
            this.setEvolutionMetric('reviewPendingCount', '0');
            this.updateEvolutionReviewBadge({ proposals: 0 });
            this.markListDataLoaded(tbody);
            this.renderTableState(tbody, 'empty', 6, { emptyTitle: '暂无修复方案', emptyDetail: '新的工具修复建议会显示在这里。' });
            return;
        }
        // 与 Prompt 审核保持一致：表格只保留待处理条目，
        // 已应用/已拒绝的方案决策已完成，留在表里只会干扰待办。
        var visibleList = list.filter(function(p) {
            var status = this.getEvolutionProposalStatus(p);
            return status !== 'applied' && status !== 'rejected';
        }, this);
        var pendingCount = list.filter(function(p) {
            var status = this.getEvolutionProposalStatus(p);
            return status === 'pending' || status === 'proposed';
        }, this).length;
        this.setEvolutionMetric('reviewPendingCount', pendingCount);
        this.updateEvolutionReviewBadge({ proposals: pendingCount });
        if (visibleList.length === 0) {
            // 能走到这里说明接口返回了数据，只是全部已应用/已拒绝
            this.markListDataLoaded(tbody);
            this.renderTableState(tbody, 'empty', 6, {
                emptyTitle: '没有待处理的修复方案',
                emptyDetail: '已应用或已拒绝的方案不再显示，新的工具修复建议会出现在这里。'
            });
            return;
        }
        tbody.innerHTML = visibleList.map(function(p) {
            var status = this.getEvolutionProposalStatus(p);
            var isPending = status === 'pending' || status === 'proposed';
            var isExpired = status === 'expired';
            var statusClass = status === 'approved' ? 'approved'
                : status === 'applied' ? 'applied'
                : status === 'rejected' ? 'rejected'
                : isExpired ? 'rejected' : 'pending';
            var statusText = status === 'approved' ? '已通过'
                : status === 'applied' ? '已应用'
                : status === 'rejected' ? '已拒绝'
                : isExpired ? '已过期' : '待审核';
            var impactValue = Number(p.impact != null ? p.impact : p.impactScore) || 0;
            var impact = impactValue.toFixed(2);
            var impactClass = impactValue > 0.5 ? 'high' : impactValue > 0.3 ? 'medium' : 'low';
            var proposalId = p.id || p.proposalId || '';
            var problem = p.problem || p.rootCauseAnalysis || '';
            var suggestion = p.suggestion || p.proposedContent || p.summary || '';
            var actions = '';
            // 详情先于决策：先看完整变更与影响，再执行通过/拒绝
            actions += '<button class="evolution-action evolution-action-view" type="button" ' + this.actionAttributes('viewProposalDetail', [proposalId]) + '>详情</button>';
            if (isPending) {
                actions += '<button class="evolution-action evolution-action-approve" type="button" ' + this.actionAttributes('approveProposal', [proposalId]) + '>通过</button>';
                actions += '<button class="evolution-action evolution-action-reject" type="button" ' + this.actionAttributes('rejectProposal', [proposalId]) + '>拒绝</button>';
            }
            if (status === 'approved') {
                actions += '<button class="evolution-action evolution-action-apply" type="button" ' + this.actionAttributes('applyProposal', [proposalId]) + '>应用</button>';
            }
            return '<tr><td><code>' + this.escapeHtml(p.toolName || '-') + '</code></td>'
                + '<td class="evolution-copy" title="' + this.escapeHtml(problem) + '"><div class="evolution-copy-text">' + this.escapeHtml(problem) + '</div></td>'
                + '<td class="evolution-copy" title="' + this.escapeHtml(suggestion) + '"><div class="evolution-copy-text">' + this.escapeHtml(suggestion) + '</div></td>'
                + '<td class="evolution-impact-column"><span class="evolution-impact evolution-impact-' + impactClass + '">' + impact + '</span></td>'
                + '<td class="evolution-status-column"><span class="evolution-status evolution-status-' + statusClass + '">' + statusText + '</span></td>'
                + '<td class="evolution-action-column"><div class="evolution-actions">' + actions + '</div></td></tr>';
        }, this).join('');
        this.evolutionProposals = visibleList;
        this.markListDataLoaded(tbody);
    } catch (e) {
        this.setEvolutionMetric('reviewPendingCount', '--');
        this.handleListLoadFailure(tbody, 'error', { colspan: 6, detail: e.message || '修复方案加载失败', onRetry: () => this.loadReflectionProposals() });
    }
};

GLaDOSConsole.prototype.loadToolHealth = async function () {
    var tbody = document.getElementById('healthTableBody');
    if (!tbody?.dataset.dataLoaded) this.renderTableState(tbody, 'loading', 4);
    try {
        var r = await this.guardedRequest('evolution:health', '/api/reflection/health');
        if (!r) return;
        if (!r.ok) {
            this.handleListLoadFailure(tbody, this.getHttpState(r), { colspan: 4, detail: await this.getResponseErrorMessage(r, '工具健康度加载失败'), onRetry: () => this.loadToolHealth() });
            return;
        }
        var list = await r.json();
        if (!Array.isArray(list) || list.length === 0) {
            this.setEvolutionMetric('reviewHealthyCount', '0');
            this.markListDataLoaded(tbody);
            this.renderTableState(tbody, 'empty', 4, { emptyTitle: '暂无健康度数据', emptyDetail: '工具产生调用记录后会显示在这里。' });
            return;
        }
        var healthyCount = list.filter(function(h) { return h.healthy; }).length;
        this.setEvolutionMetric('reviewHealthyCount', healthyCount + '/' + list.length);
        tbody.innerHTML = list.map(function(h) {
            var rate = (h.successRate || 0) * 100;
            var rateClass = rate >= 90 ? 'low' : rate >= 70 ? 'medium' : 'high';
            return '<tr><td class="evolution-health-tool-column"><code>' + app.escapeHtml(h.toolName || '-') + '</code></td>'
                + '<td class="evolution-health-calls-column">' + (h.totalCalls || 0) + '</td>'
                + '<td class="evolution-health-rate-column"><span class="evolution-impact evolution-impact-' + rateClass + '">' + rate.toFixed(1) + '%</span></td>'
                + '<td class="evolution-health-status-column"><span class="evolution-status evolution-status-' + (h.healthy ? 'approved' : 'pending') + '">' + (h.healthy ? '正常' : '需关注') + '</span></td></tr>';
        }).join('');
        this.markListDataLoaded(tbody);
    } catch (e) {
        this.setEvolutionMetric('reviewHealthyCount', '--');
        this.handleListLoadFailure(tbody, 'error', { colspan: 4, detail: e.message || '工具健康度加载失败', onRetry: () => this.loadToolHealth() });
    }
};

/**
 * 方案详情：先完整展示问题、建议与影响，再给出可执行决策。
 * 决策按钮只在详情内、且只在待审核状态下出现，避免误点与重复提交。
 */
GLaDOSConsole.prototype.viewProposalDetail = function (id) {
    var list = this.evolutionProposals || [];
    var p = list.find(function(item) {
        return String(item.id || item.proposalId || '') === String(id);
    });
    if (!p) {
        this.showToast('未能找到该方案的详情，请刷新后重试', 'warning');
        return;
    }
    var status = this.getEvolutionProposalStatus(p);
    var isPending = status === 'pending' || status === 'proposed';
    var problem = p.problem || p.rootCauseAnalysis || '';
    var suggestion = p.suggestion || p.proposedContent || p.summary || '';
    var impactValue = Number(p.impact != null ? p.impact : p.impactScore) || 0;
    var section = function(title, value, label) {
        return '<section class="evolution-detail-section">'
            + '<div class="evolution-detail-header"><h4>' + title + '</h4>'
            + '<button class="btn btn-text" type="button" data-copy-label="' + label + '" data-copy-value="' + app.escapeHtml(value || '') + '">复制</button></div>'
            + '<pre class="evolution-detail-body">' + app.escapeHtml(value || '未提供') + '</pre></section>';
    };
    var body = '<div class="evolution-detail-meta">'
        + '<span>状态：' + app.escapeHtml(isPending ? '待审核' : status || '未知') + '</span>'
        + '<span>影响度：' + impactValue.toFixed(2) + '</span>'
        + '<span>工具：' + app.escapeHtml(p.toolName || '-') + '</span>'
        + '<span>方案 ID：<code>' + app.escapeHtml(String(p.id || p.proposalId || '-')) + '</code></span>'
        + '</div>'
        + section('问题与根因', problem, '问题与根因')
        + section('建议变更', suggestion, '建议变更');
    if (isPending) {
        body += '<div class="evolution-detail-actions">'
            + '<button class="btn btn-danger" type="button" data-app-action="rejectProposal" data-app-args="' + app.escapeHtml(JSON.stringify([id])) + '">拒绝此方案</button>'
            + '<button class="btn btn-primary" type="button" data-app-action="approveProposal" data-app-args="' + app.escapeHtml(JSON.stringify([id])) + '">通过此方案</button>'
            + '<small>通过后仍需单独执行“应用”，不会自动改写运行中的配置。</small>'
            + '</div>';
    }
    this.showModal('进化方案详情', body, null, '关闭');
    this.bindCopyButtons(document.getElementById('modalBody'));
};

GLaDOSConsole.prototype.approveProposal = async function (id) {
    try {
        var r = await this.authFetch('/api/reflection/proposals/' + encodeURIComponent(id) + '/approve', { method: 'POST' });
        if (r.ok) { this.showToast('已通过', 'success'); this.loadReflectionProposals(); }
        else { var d = await r.json(); this.showToast(d.error || '失败', 'error'); }
    } catch (e) { this.showToast('操作失败', 'error'); }
};

GLaDOSConsole.prototype.rejectProposal = async function (id) {
    try {
        var r = await this.authFetch('/api/reflection/proposals/' + encodeURIComponent(id) + '/reject', { method: 'POST' });
        if (r.ok) { this.showToast('已拒绝', 'success'); this.loadReflectionProposals(); }
        else { var d = await r.json(); this.showToast(d.error || '失败', 'error'); }
    } catch (e) { this.showToast('操作失败', 'error'); }
};

GLaDOSConsole.prototype.applyProposal = async function (id) {
    try {
        var r = await this.authFetch('/api/reflection/proposals/' + encodeURIComponent(id) + '/apply', { method: 'POST' });
        if (r.ok) { this.showToast('方案已应用！', 'success'); this.loadReflectionProposals(); }
        else { var d = await r.json(); this.showToast(d.error || '失败', 'error'); }
    } catch (e) { this.showToast('操作失败', 'error'); }
};

GLaDOSConsole.prototype.loadPromptStats = async function () {
    var card = document.getElementById('promptStatsCard');
    try {
        var r = await this.authFetch('/api/feedback');
        if (!r.ok) throw new Error('HTTP ' + r.status);
        var data = await r.json();
        this.loadPromptVariants();
    } catch (e) {
        card.textContent = '进化功能未启用';
    }
};

GLaDOSConsole.prototype.loadPromptVariants = async function () {
    var tbody = document.getElementById('promptVariantsBody');
    if (!tbody) return;
    if (!tbody.dataset.dataLoaded) this.renderTableState(tbody, 'loading', 5);
    try {
        var r = await this.authFetch('/api/reflection/prompt-variants');
        if (!r.ok) {
            this.handleListLoadFailure(tbody, this.getHttpState(r), { colspan: 5, detail: await this.getResponseErrorMessage(r, 'Prompt 优化方案加载失败'), onRetry: () => this.loadPromptVariants() });
            return;
        }
        var list = await r.json();
        if (!Array.isArray(list) || list.length === 0) {
            this.setEvolutionMetric('reviewPromptCount', '0');
            this.updateEvolutionReviewBadge({ prompts: 0 });
            this.markListDataLoaded(tbody);
            this.renderTableState(tbody, 'empty', 5, { emptyTitle: '暂无 Prompt 优化方案', emptyDetail: '开启反馈收集和 Prompt 优化后，系统会在自动进化周期中生成候选方案。' });
            return;
        }
        this.setEvolutionMetric('reviewPromptCount', list.length);
        this.updateEvolutionReviewBadge({ prompts: list.length });
        tbody.innerHTML = list.map(function(v) {
            var score = Number(v.score) || 0;
            var scoreClass = score > 0.7 ? 'low' : score > 0.5 ? 'medium' : 'high';
            var variantId = v.id || '';
            return '<tr><td class="evolution-prompt-id-column"><code>' + app.escapeHtml((v.id || '').substring(0, 12)) + '</code></td>'
                + '<td class="evolution-copy evolution-prompt-preview-column" title="' + app.escapeHtml(v.prompt || '') + '">' + app.escapeHtml((v.prompt || '').substring(0, 100)) + '</td>'
                + '<td class="evolution-prompt-score-column"><span class="evolution-impact evolution-impact-' + scoreClass + '">' + score.toFixed(2) + '</span></td>'
                + '<td class="evolution-prompt-strategy-column">' + app.escapeHtml(v.strategy||'') + '</td>'
                + '<td class="evolution-action-column evolution-prompt-action-column"><div class="evolution-actions"><button class="evolution-action evolution-action-view" type="button" ' + app.actionAttributes('viewPromptDetail', [variantId]) + '>查看</button>'
                + '<button class="evolution-action evolution-action-apply" type="button" ' + app.actionAttributes('applyEvolutionPromptVariant', [variantId]) + '>应用</button>'
                + '<button class="evolution-action evolution-action-reject" type="button" ' + app.actionAttributes('rejectEvolutionPromptVariant', [variantId]) + '>拒绝</button></div></td></tr>';
        }).join('');
        document.getElementById('promptStatsCard').textContent = '当前有 ' + list.length + ' 个候选方案可供评估';
        this.markListDataLoaded(tbody);
    } catch (e) {
        this.setEvolutionMetric('reviewPromptCount', '--');
        this.handleListLoadFailure(tbody, 'error', { colspan: 5, detail: e.message || 'Prompt 优化方案加载失败', onRetry: () => this.loadPromptVariants() });
        document.getElementById('promptStatsCard').textContent = 'Prompt 优化数据加载失败';
    }
};

GLaDOSConsole.prototype.applyEvolutionPromptVariant = async function (id) {
    try {
        var r = await this.authFetch('/api/reflection/prompt-variants/' + encodeURIComponent(id) + '/apply', { method: 'POST' });
        if (r.ok) { this.showToast('Prompt 变体已应用！', 'success'); this.loadPromptVariants(); this.loadEvolutionReviewBadge(); }
        else { var d = await r.json(); this.showToast(d.error || '失败', 'error'); }
    } catch (e) { this.showToast('操作失败', 'error'); }
};

GLaDOSConsole.prototype.rollbackPromptOptimization = async function () {
    if (!window.confirm('确认回滚最近采用的 Prompt 版本吗？')) return;
    try {
        var r = await this.authFetch('/api/reflection/prompt-variants/rollback', { method: 'POST' });
        if (r.ok) {
            this.showToast('Prompt 已回滚', 'success');
            this.loadPromptVariants();
            this.loadEvolutionReviewBadge();
        } else {
            var d = await r.json();
            this.showToast(d.error || '回滚失败', 'error');
        }
    } catch (e) { this.showToast('回滚操作失败', 'error'); }
};

GLaDOSConsole.prototype.viewPromptDetail = async function (id) {
    try {
        var r = await this.authFetch('/api/reflection/prompt-variants/' + encodeURIComponent(id));
        if (!r.ok) { this.showToast('加载失败', 'error'); return; }
        var v = await r.json();
        document.getElementById('promptDetailTitle').textContent = 'Prompt 详情 #' + id.substring(0, 12);
        document.getElementById('promptDetailContent').textContent = v.prompt || '';
        var copyBtn = document.getElementById('promptDetailCopyBtn');
        if (copyBtn) copyBtn.setAttribute('data-copy-value', v.prompt || '');
        document.getElementById('promptDetailModal').classList.add('active');
        this.bindCopyButtons(document.getElementById('promptDetailModal'));
    } catch (e) { this.showToast('Prompt 详情加载失败：' + (e.message || '请稍后重试'), 'error'); }
};

GLaDOSConsole.prototype.rejectEvolutionPromptVariant = async function (id) {
    try {
        var r = await this.authFetch('/api/reflection/prompt-variants/' + encodeURIComponent(id) + '/reject', { method: 'POST' });
        if (r.ok) { this.showToast('已拒绝', 'success'); this.loadPromptVariants(); this.loadEvolutionReviewBadge(); }
        else { var d = await r.json(); this.showToast(d.error || '失败', 'error'); }
    } catch (e) { this.showToast('操作失败', 'error'); }
};
