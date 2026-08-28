// GLaDOS Web Console - Agents Module

/**
 * 加载智能体列表
 */
GLaDOSConsole.prototype.loadAgents = async function (keepPage) {
    const createBtn = document.getElementById('createAgentBtn');
    const refreshBtn = document.getElementById('refreshAgentsBtn');

    if (createBtn) createBtn.onclick = () => this.showAgentFormModal(null);
    if (refreshBtn) refreshBtn.onclick = () => this.loadAgents();

    try {
        const response = await this.authFetch('/api/agents');
        const data = await response.json();

        if (response.ok && data.agents) {
            this.allAgents = data.agents;
            if (!keepPage || !this.agentsPageState) {
                this.agentsPageState = {
                    currentPage: 1,
                    pageSize: 10,
                    totalItems: 0,
                    totalPages: 0
                };
            }
            this.renderAgentCards();
        } else {
            this.showToast('加载智能体列表失败', 'error');
        }
    } catch (error) {
        GLaDOSLogger.error('Failed to load agents:', error);
        this.showToast('加载失败：' + error.message, 'error');
    }
};

/**
 * 搜索过滤（重置到第一页）
 */
GLaDOSConsole.prototype.filterAgents = function () {
    if (this.agentsPageState) {
        this.agentsPageState.currentPage = 1;
    }
    this.renderAgentCards();
};

/**
 * 上一页
 */
GLaDOSConsole.prototype.prevAgentsPage = function () {
    if (this.agentsPageState && this.agentsPageState.currentPage > 1) {
        this.agentsPageState.currentPage--;
        this.renderAgentCards();
    }
};

/**
 * 下一页
 */
GLaDOSConsole.prototype.nextAgentsPage = function () {
    if (this.agentsPageState && this.agentsPageState.currentPage < this.agentsPageState.totalPages) {
        this.agentsPageState.currentPage++;
        this.renderAgentCards();
    }
};

/**
 * 更新分页 UI 状态
 */
GLaDOSConsole.prototype.updateAgentsPaginationUI = function () {
    var s = this.agentsPageState;
    var totalEl = document.getElementById('totalAgents');
    var currentEl = document.getElementById('currentAgentsPage');
    var totalPageEl = document.getElementById('totalAgentsPages');
    var prevBtn = document.getElementById('prevAgentsPage');
    var nextBtn = document.getElementById('nextAgentsPage');
    if (totalEl) totalEl.textContent = s.totalItems;
    if (currentEl) currentEl.textContent = s.currentPage;
    if (totalPageEl) totalPageEl.textContent = s.totalPages;
    if (prevBtn) prevBtn.disabled = s.currentPage <= 1;
    if (nextBtn) nextBtn.disabled = s.currentPage >= s.totalPages;
};

/**
 * 渲染智能体卡片（支持搜索过滤 + 分页）
 */
GLaDOSConsole.prototype.renderAgentCards = function () {
    var grid = document.getElementById('agentsGrid');
    if (!grid) return;

    var agents = this.allAgents || [];
    var s = this.agentsPageState;
    if (!s) {
        // fallback: 无分页时直接全量渲染
        if (!agents || agents.length === 0) {
            grid.innerHTML = '<p class="empty-state">暂无智能体，点击"创建智能体"开始</p>';
        } else {
            grid.innerHTML = agents.map(a => this.buildAgentCard(a)).join('');
        }
        var countEl = document.getElementById('agentCount');
        if (countEl) countEl.textContent = '共 ' + agents.length + ' 个智能体';
        return;
    }

    // 搜索过滤
    var searchTerm = (document.getElementById('agentsSearchInput')?.value || '').toLowerCase().trim();
    if (searchTerm) {
        agents = agents.filter(function (a) {
            return (a.name || '').toLowerCase().includes(searchTerm)
                || (a.description || '').toLowerCase().includes(searchTerm);
        });
    }

    // 分页
    s.totalItems = agents.length;
    s.totalPages = Math.ceil(agents.length / s.pageSize) || 1;
    if (s.currentPage > s.totalPages) s.currentPage = s.totalPages;
    if (s.currentPage < 1) s.currentPage = 1;
    var start = (s.currentPage - 1) * s.pageSize;
    var pageAgents = agents.slice(start, start + s.pageSize);

    var countEl = document.getElementById('agentCount');
    if (countEl) countEl.textContent = '共 ' + agents.length + ' 个智能体' + (searchTerm ? '（已筛选）' : '');

    if (pageAgents.length === 0) {
        grid.innerHTML = '<p class="empty-state">' + (searchTerm ? '没有匹配的智能体' : '暂无智能体，点击"创建智能体"开始') + '</p>';
    } else {
        grid.innerHTML = pageAgents.map(a => this.buildAgentCard(a)).join('');
    }

    // 绑定分页控件
    var pageSizeSel = document.getElementById('agentsPageSize');
    if (pageSizeSel) {
        pageSizeSel.value = s.pageSize;
        pageSizeSel.onchange = function (e) {
            s.pageSize = parseInt(e.target.value);
            s.currentPage = 1;
            this.renderAgentCards();
        }.bind(this);
    }
    var prevBtn = document.getElementById('prevAgentsPage');
    var nextBtn = document.getElementById('nextAgentsPage');
    if (prevBtn) prevBtn.onclick = this.prevAgentsPage.bind(this);
    if (nextBtn) nextBtn.onclick = this.nextAgentsPage.bind(this);

    this.updateAgentsPaginationUI();
};

/**
 * 构建单个智能体卡片 HTML
 */
GLaDOSConsole.prototype.buildAgentCard = function (agent) {
    const statusClass = agent.status === 'active' ? 'active' :
                       agent.status === 'busy' ? 'busy' :
                       agent.status === 'offline' ? 'offline' : 'idle';
    const statusLabel = agent.status === 'active' ? '🟢 活跃' :
                       agent.status === 'busy' ? '🟡 忙碌' :
                       agent.status === 'offline' ? '⚫ 离线' : '⚫ 空闲';
    const toolCount = agent.allowedTools && agent.allowedTools.length > 0
        ? agent.allowedTools.length : '全部';
    const model = agent.model || '未设置';
    const provider = agent.provider || '未设置';
    const hasModel = !!agent.model;
    const hasProvider = !!agent.provider;
    const warnBadge = (!hasModel || !hasProvider)
        ? '<span class="agent-warn-icon" title="' + (!hasModel ? '未配置模型' : '') + (!hasModel && !hasProvider ? ' / ' : '') + (!hasProvider ? '未配置提供商' : '') + '">⚠️</span>'
        : '';
    const desc = agent.description || (agent.systemPrompt ? agent.systemPrompt.substring(0, 100) : '暂无描述');
    const queueBadge = agent.queueSize > 0
        ? '<span class="agent-meta-badge" style="color:var(--warning);">📬 ' + agent.queueSize + ' 条消息</span>'
        : '';

    return `
        <div class="agent-card">
            <div class="agent-card-header">
                <span class="agent-status-dot ${statusClass}" title="${statusLabel}"></span>
                <span class="agent-card-name">${this.escapeHtml(agent.name)}</span>
                ${warnBadge}
                <span style="font-size:11px;color:var(--text-secondary);margin-left:4px;">${statusLabel}</span>
                ${(typeof agent.averageScore === 'number')
                    ? '<span style="font-size:10px;color:' + (agent.averageScore >= 8 ? '#22c55e' : (agent.averageScore >= 6 ? '#f59e0b' : '#ef4444')) + ';margin-left:6px;font-weight:600;">⭐' + agent.averageScore.toFixed(1) + '</span>'
                    : ''}
            </div>
            <div class="agent-card-body">
                <div class="agent-card-desc">${this.escapeHtml(desc)}</div>
                <div class="agent-card-meta">
                    <span class="agent-meta-badge provider">🤖 ${this.escapeHtml(model)}</span>
                    <span class="agent-meta-badge provider">📡 ${this.escapeHtml(provider)}</span>
                    <span class="agent-meta-badge">🔧 ${toolCount} 工具</span>
                    ${queueBadge}
                </div>
            </div>
            <div class="agent-card-actions">
                <button class="btn btn-sm btn-secondary" ${this.actionAttributes('viewAgentDetail', [agent.id])}>详情</button>
                <button class="btn btn-sm btn-secondary" ${this.actionAttributes('openAgentWorkspace', [agent.id])}>📁 产出</button>
                <button class="btn btn-sm btn-secondary" ${this.actionAttributes('showAgentFormModal', [agent.id])}>编辑</button>
                <button class="btn btn-sm btn-secondary" ${this.actionAttributes('sendAgentMessageModal', [agent.id])}>消息</button>
                <button class="btn btn-sm btn-danger" ${this.actionAttributes('deleteAgent', [agent.id])}>删除</button>
            </div>
        </div>
    `;
};

/**
 * 显示智能体创建/编辑模态框
 */
GLaDOSConsole.prototype.showAgentFormModal = async function (agentId) {
    const self = this;
    const isEdit = !!agentId;
    let agent = null;
    let models = [];
    let providers = [];

    // 并行获取智能体详情、模型列表和提供商列表
    const fetches = [];
    if (isEdit) {
        fetches.push(this.authFetch('/api/agents/' + encodeURIComponent(agentId)));
    }
    fetches.push(this.authFetch('/api/models'));
    fetches.push(this.authFetch('/api/providers'));

    const results = await Promise.all(fetches);

    if (isEdit) {
        const resp = results[0];
        if (resp.ok) {
            agent = await resp.json();
        } else {
            this.showToast('获取智能体信息失败', 'error');
            return;
        }
    }

    const offset = isEdit ? 1 : 0;
    const modelsResp = results[offset];
    if (modelsResp && modelsResp.ok) {
        models = await modelsResp.json();
    }
    const provResp = results[offset + 1];
    if (provResp && provResp.ok) {
        const provData = await provResp.json();
        providers = Array.isArray(provData) ? provData : (provData.providers || []);
    }

    const title = isEdit ? '编辑智能体' : '创建智能体';

    // 缓存模型数据供 provider 变更时过滤
    this._allModels = models;
    const allModels = models;
    const selectedModel = agent ? (agent.model || '') : '';
    const selectedProvider = agent ? (agent.provider || '') : '';

    // 构建提供商下拉选项
    const providerOptions = [];
    providers.forEach(function(p) {
        const sel = p.name === selectedProvider ? ' selected' : '';
        const label = p.authorized ? '✅ ' : '⚠️ ';
        providerOptions.push('<option value="' + self.escapeHtml(p.name) + '"' + sel + '>' + label + self.escapeHtml(p.name) + '</option>');
    });

    // 根据选中的提供商过滤模型
    function buildModelOptions(providerName) {
        var opts = ['<option value="">-- 请选择模型 --</option>'];
        allModels.forEach(function(m) {
            if (providerName && m.provider !== providerName) return;
            var sel = m.name === selectedModel ? ' selected' : '';
            opts.push('<option value="' + self.escapeHtml(m.name) + '"' + sel + '>' + self.escapeHtml(m.name) + '</option>');
        });
        return opts.join('');
    }

    const body = `
        <div class="agent-form">
            <div class="agent-form-row">
                <div>
                    <label>名称 <span class="optional">*必填</span></label>
                    <input type="text" id="agentFormName" value="${this.escapeHtml(agent ? agent.name : '')}" placeholder="例如：CodeReviewer">
                    <small style="color:#888;display:block;margin-top:4px;">只能包含中英文和数字，不能包含空格或特殊字符</small>
                </div>
                <div>
                    <label>提供商 <span class="optional">必选</span></label>
                    <select id="agentFormProvider" onchange="app.filterModelsByProvider()">
                        ${providerOptions.join('')}
                    </select>
                </div>
            </div>
            <div class="agent-form-row">
                <div>
                    <label>模型 <span class="optional">必选</span></label>
                    <select id="agentFormModel">${buildModelOptions(selectedProvider)}</select>
                </div>
            </div>
            <div class="agent-form-row full">
                <div>
                    <label>描述 <span class="optional">可选</span></label>
                    <input type="text" id="agentFormDesc" value="${this.escapeHtml(agent ? (agent.description || '') : '')}" placeholder="一句话描述智能体的职责">
                </div>
            </div>
            <div class="agent-form-row full">
                <div>
                    <label>系统提示词 (SOUL) <span class="optional">*必填</span></label>
                    <textarea id="agentFormPrompt" placeholder="定义智能体的行为、专业领域和沟通风格...">${this.escapeHtml(agent ? (agent.systemPrompt || '') : '')}</textarea>
                </div>
            </div>
        </div>
    `;

    this.customDialog({
        title: title,
        content: body,
        showConfirm: true,
        showCancel: true,
        confirmText: isEdit ? '保存' : '创建',
        cancelText: '取消',
        onConfirm: async function () {
            const formData = {
                name: document.getElementById('agentFormName').value.trim(),
                description: document.getElementById('agentFormDesc').value.trim(),
                model: document.getElementById('agentFormModel').value.trim(),
                provider: document.getElementById('agentFormProvider').value.trim(),
                systemPrompt: document.getElementById('agentFormPrompt').value.trim()
            };

            if (!formData.name) {
                self.showToast('名称不能为空', 'error');
                return false;
            }
            // 名称格式校验：只允许中英文和数字，不能包含空格或特殊字符
            if (!/^[一-龥A-Za-z0-9]+$/.test(formData.name)) {
                self.showToast('名称只能包含中英文和数字，不能包含空格或特殊字符', 'error');
                return false;
            }
            if (!formData.model) {
                self.showToast('请选择一个模型', 'error');
                return false;
            }
            if (!formData.provider) {
                self.showToast('请选择一个提供商', 'error');
                return false;
            }
            if (!formData.systemPrompt) {
                self.showToast('系统提示词不能为空', 'error');
                return false;
            }

            // 保存失败时返回 false，保持弹窗打开，避免已填内容丢失
            return await self.saveAgent(formData, agentId);
        }
    });

    // 失焦时即时校验名称格式：只允许中英文和数字，不能包含空格或特殊字符
    this.bindBlurValidation('agentFormName', function (value) {
        var v = value.trim();
        if (!v) return '名称不能为空';
        if (!/^[一-龥A-Za-z0-9]+$/.test(v)) {
            return '名称只能包含中英文和数字，不能包含空格或特殊字符';
        }
        return null;
    });
};

/**
 * 保存智能体。成功返回 true，失败返回 false（供调用方决定是否保持弹窗打开）。
 */
GLaDOSConsole.prototype.saveAgent = async function (formData, agentId) {
    try {
        const url = agentId ? '/api/agents/' + encodeURIComponent(agentId) : '/api/agents';
        const method = agentId ? 'PUT' : 'POST';

        const response = await this.authFetch(url, {
            method: method,
            headers: { 'Content-Type': 'application/json' },
            body: JSON.stringify(formData)
        });

        if (response.ok) {
            this.showToast(agentId ? '智能体已更新' : '智能体创建成功', 'success');
            await this.loadAgents();
            return true;
        } else {
            const data = await response.json();
            this.showToast('保存失败：' + (data.error || '未知错误'), 'error');
            return false;
        }
    } catch (error) {
        GLaDOSLogger.error('Failed to save agent:', error);
        this.showToast('保存失败：' + error.message, 'error');
        return false;
    }
};

/**
 * 删除智能体
 */
GLaDOSConsole.prototype.deleteAgent = async function (agentId) {
    const self = this;
    this.showConfirm({
        title: '确认删除',
        body: '<p>确定要删除这个智能体吗？此操作不可恢复。</p>',
        confirmText: '删除',
        cancelText: '取消',
        confirmClass: 'btn-danger',
        onConfirm: async function () {
            try {
                const response = await self.authFetch('/api/agents/' + encodeURIComponent(agentId), {
                    method: 'DELETE'
                });
                if (response.ok) {
                    self.showToast('智能体已删除', 'success');
                    await self.loadAgents();
                } else {
                    self.showToast('删除失败', 'error');
                }
            } catch (error) {
                GLaDOSLogger.error('Failed to delete agent:', error);
                self.showToast('删除失败：' + error.message, 'error');
            }
        }
    });
};

/**
 * 查看智能体详情
 */
GLaDOSConsole.prototype.viewAgentDetail = async function (agentId) {
    try {
        const response = await this.authFetch('/api/agents/' + encodeURIComponent(agentId));
        if (!response.ok) {
            this.showToast('获取详情失败', 'error');
            return;
        }

        const agent = await response.json();
        const statusText = agent.status === 'active' ? '🟢 活跃' :
                          agent.status === 'busy' ? '🟡 忙碌' : '⚫ 空闲';
        const toolsDisplay = agent.allowedTools && agent.allowedTools.length > 0
            ? agent.allowedTools.join(', ')
            : '全部工具';
        const createdAt = new Date(agent.createdAt).toLocaleString('zh-CN');

        const html = `
            <div class="agent-detail">
                <div class="agent-detail-header">
                    <div class="agent-detail-info">
                        <h3>${this.escapeHtml(agent.name)}</h3>
                        <p class="agent-detail-desc">${this.escapeHtml(agent.description || '暂无描述')}</p>
                    </div>
                    <span>${statusText}</span>
                </div>
                <div class="agent-detail-section">
                    <h4>基本信息</h4>
                    <p style="margin:2px 0;font-size:13px;"><strong>ID:</strong> <code>${this.escapeHtml(agent.id)}</code></p>
                    <p style="margin:2px 0;font-size:13px;"><strong>模型:</strong> ${this.escapeHtml(agent.model || '未设置')}</p>
                    <p style="margin:2px 0;font-size:13px;"><strong>工具:</strong> ${toolsDisplay}</p>
                    <p style="margin:2px 0;font-size:13px;"><strong>待处理消息:</strong> ${agent.queueSize || 0}</p>
                    <p style="margin:2px 0;font-size:13px;"><strong>创建时间:</strong> ${createdAt}</p>
                    <p style="margin:2px 0;font-size:13px;"><strong>平均得分:</strong> <span id="agentAvgScore" style="color:var(--text-secondary);">加载中...</span></p>
                    <p style="margin:2px 0;font-size:13px;"><strong>历史团队:</strong> <span id="agentTeamCount">--</span></p>
                    <p style="margin:2px 0;font-size:13px;"><strong>当前队内评分:</strong> <span id="agentTeamScore">--</span></p>
                </div>
                <div class="agent-detail-section">
                    <h4>系统提示词</h4>
                    <pre>${this.escapeHtml(agent.systemPrompt || '未设置')}</pre>
                </div>
                <div class="agent-detail-section" id="agentPrivateChats">
                    <h4>📨 私聊记录</h4>
                    <p style="font-size:12px;color:var(--text-secondary);">正在加载...</p>
                </div>
            </div>
        `;

        this.showModal('🤖 ' + this.escapeHtml(agent.name), html, null);

        // 异步加载私聊记录
        this.loadPrivateChats(agentId);
        // 异步加载评分数据
        this.loadAgentScores(agentId);
    } catch (error) {
        GLaDOSLogger.error('Failed to view agent detail:', error);
        this.showToast('加载失败：' + error.message, 'error');
    }
};

/**
 * 加载某 Agent 的私聊记录列表。
 */
/**
 * 异步加载 agent 评分数据并更新详情弹窗。
 */
GLaDOSConsole.prototype.loadAgentScores = async function (agentId) {
    try {
        var resp = await this.authFetch('/api/agents/' + encodeURIComponent(agentId) + '/scores');
        if (!resp.ok) return;
        var data = await resp.json();
        var avgEl = document.getElementById('agentAvgScore');
        var tcEl = document.getElementById('agentTeamCount');
        var tsEl = document.getElementById('agentTeamScore');
        if (avgEl) {
            var avg = (typeof data.averageScore === 'number') ? data.averageScore.toFixed(2) : '--';
            var color = avg === '--' ? 'var(--text-secondary)' :
                (parseFloat(avg) >= 8 ? '#22c55e' : (parseFloat(avg) >= 6 ? '#f59e0b' : '#ef4444'));
            avgEl.textContent = avg;
            avgEl.style.color = color;
        }
        if (tcEl) tcEl.textContent = data.teamCount || 0;
        if (tsEl) {
            var cts = data.currentTeamScore;
            tsEl.textContent = (typeof cts === 'number') ? cts.toFixed(2) : '--';
        }
    } catch (e) { /* ignore */ }
};

GLaDOSConsole.prototype.loadPrivateChats = async function (agentId) {
    var self = this;
    var section = document.getElementById('agentPrivateChats');
    if (!section) return;
    var teamId = this._selectedTeamId;
    if (!teamId) {
        section.innerHTML = '<h4>📨 私聊记录</h4><p style="font-size:12px;color:var(--text-secondary);">仅在团队群聊中可用</p>';
        return;
    }
    try {
        var resp = await this.authFetch('/api/teams/' + encodeURIComponent(teamId) + '/member/' + encodeURIComponent(agentId) + '/chats');
        if (!resp.ok) { section.innerHTML = ''; return; }
        var data = await resp.json();
        var partners = data.partners || [];
        if (partners.length === 0) {
            section.innerHTML = '<h4>📨 私聊记录</h4><p style="font-size:12px;color:var(--text-secondary);">暂无</p>';
            return;
        }
        var html = '<h4>📨 私聊记录</h4>';
        partners.forEach(function (p) {
            html += '<div style="padding:6px 0;border-bottom:1px solid var(--border);cursor:pointer;font-size:13px;" ' +
                'onclick="app.loadPrivateMessages(\'' + self.escapeJsString(agentId) + '\',\'' + self.escapeJsString(p.agentId) + '\',\'' + self.escapeJsString(p.agentName) + '\')">' +
                '🤖 ' + self.escapeHtml(p.agentName) + ' <span style="color:var(--primary);float:right;">查看 →</span></div>';
        });
        section.innerHTML = html;
    } catch (e) {
        section.innerHTML = '<h4>📨 私聊记录</h4><p style="font-size:12px;color:var(--text-secondary);">加载失败</p>';
    }
};

/**
 * 加载两个 Agent 之间的私聊消息并弹窗展示。
 */
GLaDOSConsole.prototype.loadPrivateMessages = async function (agentId, otherId, otherName) {
    var self = this;
    var teamId = this._selectedTeamId;
    if (!teamId) return;
    try {
        var resp = await this.authFetch('/api/teams/' + encodeURIComponent(teamId) +
            '/member/' + encodeURIComponent(agentId) + '/chat/' + encodeURIComponent(otherId));
        if (!resp.ok) { this.showToast('加载失败', 'error'); return; }
        var data = await resp.json();
        var msgs = data.messages || [];
        var html = '<div style="margin-bottom:10px;"><button onclick="app.viewAgentDetail(\'' +
            self.escapeJsString(agentId) + '\')" ' +
            'style="background:none;border:1px solid var(--border);border-radius:4px;padding:4px 12px;cursor:pointer;font-size:13px;color:var(--text-secondary);">' +
            '← 返回</button></div>' +
            '<div style="max-height:400px;overflow-y:auto;">';
        if (msgs.length === 0) {
            html += '<p style="font-size:13px;color:var(--text-secondary);padding:20px;text-align:center;">暂无消息</p>';
        } else {
            msgs.forEach(function (m) {
                var isSelf = m.agentId === agentId;
                var time = new Date(m.timestamp).toLocaleTimeString('zh-CN');
                html += '<div style="margin-bottom:8px;padding:8px;border-radius:6px;' +
                    (isSelf ? 'background:rgba(34,211,238,0.08);margin-left:20px;' : 'background:var(--bg-dark);margin-right:20px;') + '">' +
                    '<div style="font-size:11px;color:var(--text-secondary);margin-bottom:2px;">' +
                    (isSelf ? '我' : self.escapeHtml(m.agentName)) + ' · ' + time + '</div>' +
                    '<div style="font-size:13px;">' + (typeof marked !== 'undefined' ? marked.parse(m.content) : self.escapeHtml(m.content)) + '</div>' +
                    '</div>';
            });
        }
        html += '</div>';
        this.showModal('📨 私聊记录：' + this.escapeHtml(otherName), html, null);
    } catch (e) {
        this.showToast('加载失败：' + e.message, 'error');
    }
};

/**
 * 查看智能体的工作空间产出物。
 */
GLaDOSConsole.prototype.openAgentWorkspace = async function (agentId) {
    try {
        const resp = await this.authFetch('/api/agents/' + encodeURIComponent(agentId));
        if (!resp.ok) {
            this.showToast('获取智能体信息失败', 'error');
            return;
        }
        const agent = await resp.json();
        var wsPath = agent.workspacePath || ('~/.glados/agents/' + agentId);
        var self = this;

        // 尝试读取工作空间文件列表
        var filesHtml = '<p style="font-size:13px;color:var(--text-secondary);">正在加载文件列表...</p>';
        var actualPath = wsPath;
        try {
            var filesResp = await this.authFetch('/api/workspace/files?path=' + encodeURIComponent(wsPath));
            if (filesResp.ok) {
                var filesData = await filesResp.json();
                var files = filesData.files || [];
                actualPath = filesData.path || wsPath;
                if (!filesData.exists) {
                    filesHtml = '<p style="font-size:13px;color:var(--text-warning);">⚠️ 目录不存在：<code>' +
                        self.escapeHtml(actualPath) + '</code></p>';
                } else if (files.length > 0) {
                    filesHtml = '<div style="max-height:300px;overflow-y:auto;">';
                    files.forEach(function(f) {
                        var icon = f.type === 'directory' ? '📁' : '📄';
                        var size = f.size ? ' (' + (f.size < 1024 ? f.size + ' B' :
                            (f.size > 1048576 ? (f.size / 1048576).toFixed(1) + ' MB' :
                            (f.size / 1024).toFixed(1) + ' KB')) + ')' : '';
                        filesHtml += '<div style="padding:4px 0;font-size:13px;border-bottom:1px solid var(--border);">' +
                            icon + ' ' + self.escapeHtml(f.name) +
                            '<span style="color:var(--text-secondary);float:right;">' + size + '</span>' +
                            '</div>';
                    });
                    filesHtml += '</div>';
                } else {
                    filesHtml = '<p style="font-size:13px;color:var(--text-secondary);">目录为空，智能体尚未产生文件。</p>';
                }
            } else {
                filesHtml = '<p style="font-size:13px;color:var(--text-secondary);">无法读取文件列表（状态码: ' + filesResp.status + '）。</p>';
            }
        } catch (e) {
            filesHtml = '<p style="font-size:13px;color:var(--text-secondary);">无法读取文件列表：' + self.escapeHtml(e.message) + '</p>';
        }

        var html =
            '<div>' +
            '<div class="agent-detail-section">' +
            '<h4>工作空间路径</h4>' +
            '<code style="font-size:12px;word-break:break-all;">' + self.escapeHtml(actualPath) + '</code>' +
            '</div>' +
            '<div class="agent-detail-section">' +
            '<h4>文件列表</h4>' +
            filesHtml +
            '</div>' +
            '<div style="margin-top:12px;display:flex;gap:8px;">' +
            '<button class="btn btn-primary btn-sm" onclick="app.openInExplorer(\'' +
                self.escapeJsString(actualPath) + '\')">📂 在资源管理器中打开</button>' +
            '<button class="btn btn-secondary btn-sm" onclick="navigator.clipboard.writeText(\'' +
                self.escapeJsString(actualPath) + '\').then(function(){app.showToast(\'路径已复制\',\'success\')})">📋 复制路径</button>' +
            '</div>' +
            '</div>';

        this.showModal('📁 ' + self.escapeHtml(agent.name) + ' 的产出', html, null);
    } catch (error) {
        GLaDOSLogger.error('Failed to open agent workspace:', error);
        this.showToast('加载失败：' + error.message, 'error');
    }
};

/**
 * 在系统资源管理器中打开指定文件夹。
 */
GLaDOSConsole.prototype.openInExplorer = async function (folderPath) {
    try {
        var resp = await this.authFetch('/api/workspace/open', {
            method: 'POST',
            headers: { 'Content-Type': 'application/json' },
            body: JSON.stringify({ path: folderPath })
        });
        if (resp.ok) {
            this.showToast('已在资源管理器中打开', 'success');
        } else {
            var d = await resp.json();
            this.showToast('打开失败：' + (d.error || '未知错误'), 'error');
        }
    } catch (e) {
        this.showToast('打开失败：' + e.message, 'error');
    }
};

/**
 * 发送消息给智能体
 */
GLaDOSConsole.prototype.sendAgentMessageModal = async function (agentId) {
    let agentName = agentId;
    let history = [];
    try {
        // 并行获取智能体信息和对话历史
        const [agentResp, convResp] = await Promise.all([
            this.authFetch('/api/agents/' + encodeURIComponent(agentId)),
            this.authFetch('/api/agents/' + encodeURIComponent(agentId) + '/conversation')
        ]);
        if (agentResp.ok) {
            const agent = await agentResp.json();
            agentName = agent.name || agentId;
        }
        if (convResp.ok) {
            const conv = await convResp.json();
            history = conv.history || [];
        }
    } catch (e) { /* ignore */ }

    // 对话历史
    var self = this;
    var historyHtml = '';
    if (history.length > 0) {
        historyHtml = '<div style="max-height:200px;overflow-y:auto;margin-bottom:12px;border:1px solid var(--border);border-radius:6px;padding:8px;">';
        for (var i = Math.min(history.length - 1, 20); i >= 0; i--) {
            var h = history[i];
            var dirIcon = h.direction === 'in' ? '📥' : '📤';
            var time = new Date(h.timestamp).toLocaleTimeString('zh-CN');
            var preview = h.content.length > 120 ? h.content.substring(0, 120) + '...' : h.content;
            historyHtml += '<div style="padding:4px 0;border-bottom:1px solid var(--border);font-size:12px;">' +
                '<span style="color:var(--primary);">' + dirIcon + '</span> ' +
                '<span style="color:var(--text-secondary);">' + time + '</span> ' +
                '<span style="color:var(--text);">' + self.escapeHtml(preview) + '</span>' +
                '</div>';
        }
        historyHtml += '</div>';
    }

    // 待处理消息
    try {
        var qResp = await this.authFetch('/api/agents/' + encodeURIComponent(agentId) + '/queue');
        if (qResp.ok) {
            var qData = await qResp.json();
            var pending = qData.messages || [];
            if (pending.length > 0) {
                historyHtml += '<div style="margin-bottom:12px;"><strong style="font-size:12px;color:var(--warning);">📬 ' + pending.length + ' 条待处理消息</strong></div>';
            }
        }
    } catch (e) { /* ignore */ }

    const body = `
        <div class="agent-form">
            ${historyHtml}
            <p style="margin:0 0 6px;font-size:13px;color:var(--text-secondary);">
                向 <strong>${this.escapeHtml(agentName)}</strong> 发送新消息。
            </p>
            <textarea id="agentMessageContent" placeholder="输入消息内容... 支持 @提及" style="min-height:80px;width:100%;padding:8px;background:var(--bg);border:1px solid var(--border);border-radius:6px;color:var(--text);font-family:inherit;font-size:13px;"></textarea>
        </div>
    `;

    this.customDialog({
        title: '💬 ' + self.escapeHtml(agentName) + ' 的对话',
        content: body,
        showConfirm: true,
        showCancel: true,
        confirmText: '发送',
        cancelText: '关闭',
        onConfirm: async function () {
            const content = document.getElementById('agentMessageContent').value.trim();
            if (!content) {
                self.showToast('消息内容不能为空', 'error');
                return false;
            }
            try {
                const response = await self.authFetch('/api/agents/' + encodeURIComponent(agentId) + '/message', {
                    method: 'POST',
                    headers: { 'Content-Type': 'application/json' },
                    body: JSON.stringify({ message: content })
                });
                if (response.ok) {
                    self.showToast('消息已发送', 'success');
                    return true;
                } else {
                    self.showToast('发送失败', 'error');
                    return false;
                }
            } catch (error) {
                GLaDOSLogger.error('Failed to send message:', error);
                self.showToast('发送失败：' + error.message, 'error');
                return false;
            }
        }
    });

    // 绑定 @提及
    var self2 = this;
    setTimeout(function () {
        var ta = document.getElementById('agentMessageContent');
        if (ta) {
            ta.addEventListener('input', function () { self2.handleAtMention(ta); });
            ta.addEventListener('keydown', function (e) {
                if (self2.handleAtMentionKeydown(e)) { e.preventDefault(); e.stopPropagation(); }
            });
        }
    }, 150);
};

/**
 * 提供商变更时过滤模型下拉列表。
 */
GLaDOSConsole.prototype.filterModelsByProvider = function () {
    var self = this;
    var providerSelect = document.getElementById('agentFormProvider');
    var modelSelect = document.getElementById('agentFormModel');
    if (!providerSelect || !modelSelect) return;
    var providerName = providerSelect.value;
    var currentModel = modelSelect.value;
    var opts = ['<option value="">-- 请选择模型 --</option>'];
    var hasCurrent = false;
    (this._allModels || []).forEach(function (m) {
        if (providerName && m.provider !== providerName) return;
        var sel = m.name === currentModel ? ' selected' : '';
        if (m.name === currentModel) hasCurrent = true;
        opts.push('<option value="' + self.escapeHtml(m.name) + '"' + sel + '>' + self.escapeHtml(m.name) + '</option>');
    });
    modelSelect.innerHTML = opts.join('');
    if (!hasCurrent && providerName) {
        this.showToast('请为该提供商选择模型', 'info');
    }
};
