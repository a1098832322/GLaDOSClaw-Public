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

GLaDOSConsole.prototype.updateEvolutionReviewBadge = function (counts) {
    var badge = document.getElementById('evolutionReviewBadge');
    if (!badge) return;
    this.evolutionReviewCounts = Object.assign({ proposals: 0, prompts: 0 }, this.evolutionReviewCounts, counts);
    var total = Math.max(0, Number(this.evolutionReviewCounts.proposals) || 0)
        + Math.max(0, Number(this.evolutionReviewCounts.prompts) || 0);
    badge.textContent = total > 99 ? '99+' : String(total);
    badge.hidden = total === 0;
    badge.setAttribute('aria-label', '待审核 ' + total + ' 条');
};

GLaDOSConsole.prototype.loadEvolutionReviewBadge = async function () {
    var self = this;
    var requests = [
        this.authFetch('/api/reflection/proposals')
            .then(function (r) { return r.ok ? r.json() : Promise.reject(new Error('HTTP ' + r.status)); })
            .then(function (data) {
                var list = self.normalizeEvolutionProposals(data);
                self.updateEvolutionReviewBadge({
                    proposals: list.filter(function (p) {
                        var status = self.getEvolutionProposalStatus(p);
                        return status === 'pending' || status === 'proposed';
                    }).length
                });
            }),
        this.authFetch('/api/reflection/prompt-variants')
            .then(function (r) { return r.ok ? r.json() : Promise.reject(new Error('HTTP ' + r.status)); })
            .then(function (data) {
                self.updateEvolutionReviewBadge({ prompts: Array.isArray(data) ? data.length : 0 });
            })
    ];
    await Promise.all(requests.map(function (request) {
        return request.catch(function () { /* 另一个数据源仍可更新徽标 */ });
    }));
};

GLaDOSConsole.prototype.scrollToEvolutionSection = function (sectionId) {
    var section = document.getElementById(sectionId);
    if (!section) return;
    section.scrollIntoView({ behavior: 'smooth', block: 'start' });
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
    try {
        var r = await this.authFetch('/api/reflection/proposals');
        if (!r.ok) throw new Error('HTTP ' + r.status);
        var list = this.normalizeEvolutionProposals(await r.json());
        if (!Array.isArray(list) || list.length === 0) {
            this.setEvolutionMetric('reviewPendingCount', '0');
            this.updateEvolutionReviewBadge({ proposals: 0 });
            tbody.innerHTML = '<tr><td colspan="6" class="empty-state">暂无修复方案</td></tr>';
            return;
        }
        var pendingCount = list.filter(function(p) {
            var status = this.getEvolutionProposalStatus(p);
            return status === 'pending' || status === 'proposed';
        }, this).length;
        this.setEvolutionMetric('reviewPendingCount', pendingCount);
        this.updateEvolutionReviewBadge({ proposals: pendingCount });
        tbody.innerHTML = list.map(function(p) {
            var status = this.getEvolutionProposalStatus(p);
            var isPending = status === 'pending' || status === 'proposed';
            var statusClass = status === 'approved' ? 'approved'
                : status === 'applied' ? 'applied'
                : status === 'rejected' ? 'rejected' : 'pending';
            var statusText = status === 'approved' ? '已通过'
                : status === 'applied' ? '已应用'
                : status === 'rejected' ? '已拒绝' : '待审核';
            var impactValue = Number(p.impact != null ? p.impact : p.impactScore) || 0;
            var impact = impactValue.toFixed(2);
            var impactClass = impactValue > 0.5 ? 'high' : impactValue > 0.3 ? 'medium' : 'low';
            var proposalId = p.id || p.proposalId || '';
            var problem = p.problem || p.rootCauseAnalysis || '';
            var suggestion = p.suggestion || p.proposedContent || p.summary || '';
            var actions = '';
            if (isPending) {
                actions += '<button class="evolution-action evolution-action-approve" type="button" ' + this.actionAttributes('approveProposal', [proposalId]) + '>通过</button>';
                actions += '<button class="evolution-action evolution-action-reject" type="button" ' + this.actionAttributes('rejectProposal', [proposalId]) + '>拒绝</button>';
            }
            if (status === 'approved') {
                actions += '<button class="evolution-action evolution-action-apply" type="button" ' + this.actionAttributes('applyProposal', [proposalId]) + '>应用</button>';
            }
            return '<tr><td><code>' + this.escapeHtml(p.toolName || '-') + '</code></td>'
                + '<td class="evolution-copy" title="' + this.escapeHtml(problem) + '">' + this.escapeHtml(problem.substring(0, 60)) + '</td>'
                + '<td class="evolution-copy" title="' + this.escapeHtml(suggestion) + '">' + this.escapeHtml(suggestion.substring(0, 60)) + '</td>'
                + '<td class="evolution-impact-column"><span class="evolution-impact evolution-impact-' + impactClass + '">' + impact + '</span></td>'
                + '<td class="evolution-status-column"><span class="evolution-status evolution-status-' + statusClass + '">' + statusText + '</span></td>'
                + '<td class="evolution-action-column"><div class="evolution-actions">' + actions + '</div></td></tr>';
        }, this).join('');
    } catch (e) {
        this.setEvolutionMetric('reviewPendingCount', '--');
        tbody.innerHTML = '<tr><td colspan="6" class="empty-state">Reflection 未就绪</td></tr>';
    }
};

GLaDOSConsole.prototype.loadToolHealth = async function () {
    var tbody = document.getElementById('healthTableBody');
    try {
        var r = await this.authFetch('/api/reflection/health');
        if (!r.ok) throw new Error('HTTP ' + r.status);
        var list = await r.json();
        if (!Array.isArray(list) || list.length === 0) {
            this.setEvolutionMetric('reviewHealthyCount', '0');
            tbody.innerHTML = '<tr><td colspan="4" class="empty-state">暂无数据</td></tr>';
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
    } catch (e) {
        this.setEvolutionMetric('reviewHealthyCount', '--');
        tbody.innerHTML = '<tr><td colspan="4" class="empty-state">Reflection 未就绪</td></tr>';
    }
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
    try {
        var r = await this.authFetch('/api/reflection/prompt-variants');
        if (!r.ok) throw new Error('HTTP ' + r.status);
        var list = await r.json();
        if (!Array.isArray(list) || list.length === 0) {
            this.setEvolutionMetric('reviewPromptCount', '0');
            this.updateEvolutionReviewBadge({ prompts: 0 });
            tbody.innerHTML = '<tr><td colspan="5" class="empty-state">暂无 Prompt 优化方案。<br><small style="color:var(--text-secondary)">需要开启反馈收集 + Prompt 优化开关，心跳执行后才会生成</small></td></tr>';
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
                + '<button class="evolution-action evolution-action-apply" type="button" ' + app.actionAttributes('applyPromptVariant', [variantId]) + '>应用</button>'
                + '<button class="evolution-action evolution-action-reject" type="button" ' + app.actionAttributes('rejectPromptVariant', [variantId]) + '>拒绝</button></div></td></tr>';
        }).join('');
        document.getElementById('promptStatsCard').textContent = '当前有 ' + list.length + ' 个候选方案可供评估';
    } catch (e) {
        this.setEvolutionMetric('reviewPromptCount', '--');
        document.getElementById('promptStatsCard').textContent = '无法加载 Prompt 优化数据';
    }
};

GLaDOSConsole.prototype.applyPromptVariant = async function (id) {
    try {
        var r = await this.authFetch('/api/reflection/prompt-variants/' + encodeURIComponent(id) + '/apply', { method: 'POST' });
        if (r.ok) { this.showToast('Prompt 变体已应用！', 'success'); this.loadPromptVariants(); }
        else { var d = await r.json(); this.showToast(d.error || '失败', 'error'); }
    } catch (e) { this.showToast('操作失败', 'error'); }
};

GLaDOSConsole.prototype.viewPromptDetail = async function (id) {
    try {
        var r = await this.authFetch('/api/reflection/prompt-variants/' + encodeURIComponent(id));
        if (!r.ok) { this.showToast('加载失败', 'error'); return; }
        var v = await r.json();
        document.getElementById('promptDetailTitle').textContent = 'Prompt 详情 #' + id.substring(0, 12);
        document.getElementById('promptDetailContent').textContent = v.prompt || '';
        document.getElementById('promptDetailModal').classList.add('active');
    } catch (e) { this.showToast('加载失败', 'error'); }
};

GLaDOSConsole.prototype.rejectPromptVariant = async function (id) {
    try {
        var r = await this.authFetch('/api/reflection/prompt-variants/' + encodeURIComponent(id) + '/reject', { method: 'POST' });
        if (r.ok) { this.showToast('已拒绝', 'success'); this.loadPromptVariants(); }
        else { var d = await r.json(); this.showToast(d.error || '失败', 'error'); }
    } catch (e) { this.showToast('操作失败', 'error'); }
};
