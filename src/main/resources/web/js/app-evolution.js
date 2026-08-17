// GLaDOS Web Console - Evolution Review Module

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
        var list = await r.json();
        if (!Array.isArray(list) || list.length === 0) {
            tbody.innerHTML = '<tr><td colspan="6" class="empty-state">暂无修复方案</td></tr>';
            return;
        }
        tbody.innerHTML = list.map(function(p) {
            var statusBadge = p.status === 'approved' ? '<span class="badge-state badge-enabled">已通过</span>'
                : p.status === 'applied' ? '<span class="badge-state badge-loaded">已应用</span>'
                : p.status === 'rejected' ? '<span class="badge-state badge-disabled">已拒绝</span>'
                : '<span class="badge-state" style="background:rgba(245,158,11,0.1);color:#f59e0b;">待审核</span>';
            var impact = (p.impact || 0).toFixed(2);
            var impactColor = impact > 0.5 ? '#ef4444' : impact > 0.3 ? '#f59e0b' : '#22c55e';
            var actions = '';
            if (p.status === 'pending' || p.status === 'proposed') {
                actions += '<button class="btn-sm-toggle" onclick="app.approveProposal(\'' + p.id + '\')">✅ 通过</button> ';
                actions += '<button class="btn-sm-toggle" style="color:var(--error);border-color:var(--error);" onclick="app.rejectProposal(\'' + p.id + '\')">❌ 拒绝</button>';
            }
            if (p.status === 'approved') {
                actions += '<button class="btn-sm-toggle active" onclick="app.applyProposal(\'' + p.id + '\')">🚀 应用</button>';
            }
            return '<tr><td><code>' + app.escapeHtml(p.toolName || '-') + '</code></td>'
                + '<td>' + app.escapeHtml((p.problem || '').substring(0, 60)) + '</td>'
                + '<td>' + app.escapeHtml((p.suggestion || '').substring(0, 60)) + '</td>'
                + '<td style="color:' + impactColor + ';font-weight:600;">' + impact + '</td>'
                + '<td>' + statusBadge + '</td>'
                + '<td style="white-space:nowrap;">' + actions + '</td></tr>';
        }).join('');
    } catch (e) {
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
            tbody.innerHTML = '<tr><td colspan="4" class="empty-state">暂无数据</td></tr>';
            return;
        }
        tbody.innerHTML = list.map(function(h) {
            var rate = (h.successRate || 0) * 100;
            var color = rate >= 90 ? '#22c55e' : rate >= 70 ? '#f59e0b' : '#ef4444';
            return '<tr><td><code>' + app.escapeHtml(h.toolName || '-') + '</code></td>'
                + '<td>' + (h.totalCalls || 0) + '</td>'
                + '<td style="color:' + color + ';font-weight:600;">' + rate.toFixed(1) + '%</td>'
                + '<td>' + (h.healthy ? '✅ 正常' : '⚠️ 需关注') + '</td></tr>';
        }).join('');
    } catch (e) {
        tbody.innerHTML = '<tr><td colspan="4" class="empty-state">Reflection 未就绪</td></tr>';
    }
};

GLaDOSConsole.prototype.approveProposal = async function (id) {
    try {
        var r = await this.authFetch('/api/reflection/proposals/' + id + '/approve', { method: 'POST' });
        if (r.ok) { this.showToast('已通过', 'success'); this.loadReflectionProposals(); }
        else { var d = await r.json(); this.showToast(d.error || '失败', 'error'); }
    } catch (e) { this.showToast('操作失败', 'error'); }
};

GLaDOSConsole.prototype.rejectProposal = async function (id) {
    try {
        var r = await this.authFetch('/api/reflection/proposals/' + id + '/reject', { method: 'POST' });
        if (r.ok) { this.showToast('已拒绝', 'success'); this.loadReflectionProposals(); }
        else { var d = await r.json(); this.showToast(d.error || '失败', 'error'); }
    } catch (e) { this.showToast('操作失败', 'error'); }
};

GLaDOSConsole.prototype.applyProposal = async function (id) {
    try {
        var r = await this.authFetch('/api/reflection/proposals/' + id + '/apply', { method: 'POST' });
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
        card.innerHTML = '<p style="color:var(--text2);text-align:center;padding:20px;">进化功能未启用</p>';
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
            tbody.innerHTML = '<tr><td colspan="5" class="empty-state">暂无 Prompt 优化方案。<br><small style="color:var(--text2)">需要开启反馈收集 + Prompt 优化开关，心跳执行后才会生成</small></td></tr>';
            return;
        }
        tbody.innerHTML = list.map(function(v) {
            var scoreColor = v.score > 0.7 ? '#22c55e' : v.score > 0.5 ? '#f59e0b' : '#ef4444';
            return '<tr><td><code>' + (v.id || '').substring(0, 12) + '</code></td>'
                + '<td style="max-width:300px;overflow:hidden;text-overflow:ellipsis;white-space:nowrap;" title="' + app.escapeHtml(v.prompt||'') + '">' + app.escapeHtml((v.prompt||'').substring(0, 100)) + '</td>'
                + '<td style="color:' + scoreColor + ';font-weight:600;">' + (v.score||0).toFixed(2) + '</td>'
                + '<td>' + app.escapeHtml(v.strategy||'') + '</td>'
                + '<td style="white-space:nowrap;"><button class="btn-sm-toggle" onclick="app.viewPromptDetail(\'' + v.id + '\')">📋 查看</button> '
                + '<button class="btn-sm-toggle active" onclick="app.applyPromptVariant(\'' + v.id + '\')">🚀 应用</button> '
                + '<button class="btn-sm-toggle" style="color:var(--error);border-color:var(--error);" onclick="app.rejectPromptVariant(\'' + v.id + '\')">❌ 拒绝</button></td></tr>';
        }).join('');
        document.getElementById('promptStatsCard').innerHTML = '<p style="padding:8px;color:var(--text2);font-size:12px;">共 ' + list.length + ' 个 Prompt 优化方案</p>';
    } catch (e) {
        document.getElementById('promptStatsCard').innerHTML = '<p style="color:var(--text2);text-align:center;padding:20px;">无法加载 Prompt 优化数据</p>';
    }
};

GLaDOSConsole.prototype.applyPromptVariant = async function (id) {
    try {
        var r = await this.authFetch('/api/reflection/prompt-variants/' + id + '/apply', { method: 'POST' });
        if (r.ok) { this.showToast('Prompt 变体已应用！', 'success'); this.loadPromptVariants(); }
        else { var d = await r.json(); this.showToast(d.error || '失败', 'error'); }
    } catch (e) { this.showToast('操作失败', 'error'); }
};

GLaDOSConsole.prototype.viewPromptDetail = async function (id) {
    try {
        var r = await this.authFetch('/api/reflection/prompt-variants/' + id);
        if (!r.ok) { this.showToast('加载失败', 'error'); return; }
        var v = await r.json();
        document.getElementById('promptDetailTitle').textContent = 'Prompt 详情 #' + id.substring(0, 12);
        document.getElementById('promptDetailContent').textContent = v.prompt || '';
        document.getElementById('promptDetailModal').classList.add('active');
    } catch (e) { this.showToast('加载失败', 'error'); }
};

GLaDOSConsole.prototype.rejectPromptVariant = async function (id) {
    try {
        var r = await this.authFetch('/api/reflection/prompt-variants/' + id + '/reject', { method: 'POST' });
        if (r.ok) { this.showToast('已拒绝', 'success'); this.loadPromptVariants(); }
        else { var d = await r.json(); this.showToast(d.error || '失败', 'error'); }
    } catch (e) { this.showToast('操作失败', 'error'); }
};
