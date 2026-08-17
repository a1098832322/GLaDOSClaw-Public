// GLaDOS Web Console - Models Module

GLaDOSConsole.prototype.loadProviders = async function () {
        try {
            // 加载 providers
            const providersResponse = await this.authFetch('/api/providers');
            const providers = await providersResponse.json();
            this.providers = providers;

            // 加载 models
            const modelsResponse = await this.authFetch('/api/models');
            const models = await modelsResponse.json();
            this.models = models;

            // 绑定"添加提供商"按钮
            const addBtn = document.getElementById('addProviderBtn');
            if (addBtn) {
                addBtn.onclick = () => this.showAddProviderModal();
            }

            // 渲染 Provider 卡片
            const grid = document.getElementById('providersGrid');
            const isLastProvider = providers.length <= 1;
            grid.innerHTML = providers.map(p => {
                const apiKeyDisplay = p.apiKey
                    ? `<span class="provider-field-value masked">${this.maskApiKey(p.apiKey)}</span>`
                    : `<span class="provider-field-value not-set">未设置</span>`;
                const baseUrlDisplay = p.apiBase
                    ? `<span class="provider-field-value" title="${p.apiBase}">${this.truncateUrl(p.apiBase)}</span>`
                    : `<span class="provider-field-value not-set">未设置</span>`;

                const displayTitle = (p.displayName && p.displayName.trim()) ? p.displayName.trim() : this.capitalize(p.name);

                return `
                <div class="provider-card" data-provider="${p.name}">
                    <div class="provider-card-header">
                        <span class="provider-card-title">${this.escapeHtml(displayTitle)}</span>
                        <span class="badge ${p.authorized ? 'badge-success' : 'badge-disabled'}">
                            ${p.authorized ? '已授权' : '未授权'}
                        </span>
                    </div>
                    <div class="provider-card-body">
                        <div class="provider-field">
                            <span class="provider-field-label">基础 URL：</span>
                            ${baseUrlDisplay}
                        </div>
                        <div class="provider-field">
                            <span class="provider-field-label">API 密钥：</span>
                            ${apiKeyDisplay}
                        </div>
                    </div>
                    <div class="provider-card-footer">
                        <button class="btn btn-text" onclick="app.editProvider('${this.escapeJsString(p.name)}')">✏️ 设置</button>
                        <button class="btn btn-text btn-danger-text" onclick="app.deleteProvider('${this.escapeJsString(p.name)}')"
                            ${isLastProvider ? 'disabled title="至少需要保留一个提供商"' : ''}
                            style="${isLastProvider ? 'opacity:0.4;cursor:not-allowed;' : ''}">🗑️ 删除</button>
                    </div>
                </div>
                `;
            }).join('');

            // 更新 Provider 下拉框
            this.updateProviderSelect(providers);
        } catch (error) {
            console.error('Failed to load providers:', error);
        }
};

    /**
     * 加载模型管理页面（带分页、筛选、模糊查询）
     */
GLaDOSConsole.prototype.loadModelManagement = async function () {
        // 初始化分页状态
        if (!this.modelMgmtState) {
            this.modelMgmtState = {
                currentPage: 1,
                pageSize: 10,
                totalItems: 0,
                totalPages: 0
            };
        }

        try {
            // 加载 providers 和 models
            const providersResponse = await this.authFetch('/api/providers');
            this.providers = await providersResponse.json();

            const modelsResponse = await this.authFetch('/api/models');
            this.models = await modelsResponse.json();

            // 初始化筛选下拉框
            this.initModelFilters();

            // 恢复 page size 选择器的值
            const pageSizeSelect = document.getElementById('modelPageSize');
            if (pageSizeSelect) {
                pageSizeSelect.value = this.modelMgmtState.pageSize;
            }

            // 渲染模型管理表格（带分页和筛选）
            this.renderModelManagementTable();

            // 绑定添加模型按钮
            const addBtn = document.getElementById('addModelMgmtBtn');
            if (addBtn) {
                addBtn.onclick = () => this.showAddModelModal();
            }

            // 绑定分页按钮和筛选事件
            this.bindModelPagination();
            this.bindModelFilterEvents();
        } catch (error) {
            console.error('Failed to load model management:', error);
        }
};

    /**
     * 渲染模型管理表格（带分页、筛选、模糊查询）
     */
GLaDOSConsole.prototype.renderModelManagementTable = function () {
        const tbody = document.getElementById('modelsMgmtTableBody');
        if (!tbody) return;

        const allModels = this.models || [];

        // --- 读取筛选条件 ---
        const providerFilter = document.getElementById('filterModelProvider')?.value || '';
        const nameFilter = document.getElementById('filterModelName')?.value.toLowerCase().trim() || '';

        // --- 读取 page size ---
        const pageSizeSelect = document.getElementById('modelPageSize');
        if (pageSizeSelect) {
            this.modelMgmtState.pageSize = parseInt(pageSizeSelect.value) || 10;
        }

        // --- 应用筛选 ---
        let filteredModels = allModels;
        if (providerFilter) {
            filteredModels = filteredModels.filter(m => m.provider === providerFilter);
        }
        if (nameFilter) {
            filteredModels = filteredModels.filter(m =>
                (m.name || '').toLowerCase().includes(nameFilter)
            );
        }

        // --- 分页计算 ---
        this.modelMgmtState.totalItems = filteredModels.length;
        this.modelMgmtState.totalPages = Math.ceil(filteredModels.length / this.modelMgmtState.pageSize) || 1;

        // 确保当前页码有效
        if (this.modelMgmtState.currentPage > this.modelMgmtState.totalPages) {
            this.modelMgmtState.currentPage = this.modelMgmtState.totalPages;
        }
        if (this.modelMgmtState.currentPage < 1) {
            this.modelMgmtState.currentPage = 1;
        }

        // 计算分页切片
        const startIndex = (this.modelMgmtState.currentPage - 1) * this.modelMgmtState.pageSize;
        const endIndex = startIndex + this.modelMgmtState.pageSize;
        const pageModels = filteredModels.slice(startIndex, endIndex);
        
        if (pageModels.length === 0) {
            tbody.innerHTML = '<tr><td colspan="8" class="empty-state">暂无模型配置</td></tr>';
        } else {
            // 获取当前激活的模型
            const currentModel = this.currentActiveModel || '';

            tbody.innerHTML = pageModels.map(model => {
                const providerName = model.provider || '';
                const isCurrentActive = model.name === currentModel;
                const statusBadge = isCurrentActive
                    ? '<span class="badge badge-success">使用中</span>'
                    : (model.authorized
                        ? '<span class="badge badge-active">已授权</span>'
                        : '<span class="badge badge-disabled">未授权</span>');
                const thinkingBadge = model.supportsThinking
                    ? '<span class="badge badge-thinking">支持</span>'
                    : '<span class="badge" style="opacity:0.4">-</span>';
                const visionBadge = model.supportsVision
                    ? '<span class="badge badge-thinking" style="background:rgba(16,185,129,0.1);color:#10b981;">👁 视觉</span>'
                    : '<span class="badge" style="opacity:0.4">-</span>';

                const description = model.description || '-';

                return `
                    <tr>
                        <td><strong>${this.escapeHtml(model.name)}</strong></td>
                        <td>${this.escapeHtml(this.capitalize(providerName))}</td>
                        <td><code>${this.escapeHtml(model.model)}</code></td>
                        <td style="text-align: right;">${model.maxContextSize ? this.formatNumber(model.maxContextSize) : '-'}</td>
                        <td class="model-description-cell" title="${this.escapeHtml(description)}">${this.escapeHtml(description)}</td>
                        <td style="text-align: center;">${statusBadge}</td>
                        <td style="text-align: center;">${thinkingBadge}</td>
                        <td style="text-align: center;">${visionBadge}</td>
                        <td>
                            <div class="model-actions">
                                <button class="btn btn-sm btn-edit" onclick="app.editModel('${this.escapeJsString(model.name)}')">编辑</button>
                                <button class="btn btn-sm btn-delete" onclick="app.deleteModel('${this.escapeJsString(model.name)}')">删除</button>
                            </div>
                        </td>
                    </tr>
                `;
            }).join('');
        }
        
        // 更新分页信息
        this.updateModelPaginationUI();
};

    /**
     * 更新分页 UI
     */
GLaDOSConsole.prototype.updateModelPaginationUI = function () {
        const totalEl = document.getElementById('totalModels');
        const currentEl = document.getElementById('currentModelPage');
        const totalPageEl = document.getElementById('totalModelPages');
        const prevBtn = document.getElementById('prevModelPage');
        const nextBtn = document.getElementById('nextModelPage');
        
        if (totalEl) totalEl.textContent = this.modelMgmtState.totalItems;
        if (currentEl) currentEl.textContent = this.modelMgmtState.currentPage;
        if (totalPageEl) totalPageEl.textContent = this.modelMgmtState.totalPages;
        
        if (prevBtn) prevBtn.disabled = this.modelMgmtState.currentPage <= 1;
        if (nextBtn) nextBtn.disabled = this.modelMgmtState.currentPage >= this.modelMgmtState.totalPages;
};

    /**
     * 绑定分页按钮事件（含每页条数选择器）
     */
GLaDOSConsole.prototype.bindModelPagination = function () {
        const prevBtn = document.getElementById('prevModelPage');
        const nextBtn = document.getElementById('nextModelPage');

        if (prevBtn) {
            prevBtn.onclick = () => {
                if (this.modelMgmtState.currentPage > 1) {
                    this.modelMgmtState.currentPage--;
                    this.renderModelManagementTable();
                }
            };
        }

        if (nextBtn) {
            nextBtn.onclick = () => {
                if (this.modelMgmtState.currentPage < this.modelMgmtState.totalPages) {
                    this.modelMgmtState.currentPage++;
                    this.renderModelManagementTable();
                }
            };
        }

        // 每页显示条数选择器
        const pageSizeSelect = document.getElementById('modelPageSize');
        if (pageSizeSelect) {
            pageSizeSelect.addEventListener('change', () => {
                this.modelMgmtState.pageSize = parseInt(pageSizeSelect.value) || 10;
                this.modelMgmtState.currentPage = 1;  // 切换页大小时回到第一页
                this.renderModelManagementTable();
            });
        }
};

    /**
     * 初始化模型管理页面的筛选下拉框（按提供商）。
     */
GLaDOSConsole.prototype.initModelFilters = function () {
        const providerSelect = document.getElementById('filterModelProvider');
        if (!providerSelect) return;

        // 从已加载的 providers 数据中提取提供商列表
        const providerNames = [...new Set((this.models || []).map(m => m.provider).filter(Boolean))].sort();
        providerSelect.innerHTML = '<option value="">按提供商筛选</option>' +
            providerNames.map(p => `<option value="${this.escapeHtml(p)}">${this.escapeHtml(this.capitalize(p))}</option>`).join('');
};

    /**
     * 绑定筛选和模糊查询事件。
     */
GLaDOSConsole.prototype.bindModelFilterEvents = function () {
        const providerSelect = document.getElementById('filterModelProvider');
        const nameInput = document.getElementById('filterModelName');

        if (providerSelect) {
            providerSelect.addEventListener('change', () => {
                this.modelMgmtState.currentPage = 1;  // 筛选条件变化时回到第一页
                this.renderModelManagementTable();
            });
        }

        if (nameInput) {
            nameInput.addEventListener('input', () => {
                this.modelMgmtState.currentPage = 1;  // 输入搜索词时回到第一页
                this.renderModelManagementTable();
            });
        }
};

    /**
     * 格式化数字（添加千位分隔符）
     */
GLaDOSConsole.prototype.formatNumber = function (num) {
        return num.toString().replace(/\B(?=(\d{3})+(?!\d))/g, ',');
};

    /**
     * 显示添加模型对话框
     */
GLaDOSConsole.prototype.showAddModelModal = function () {
        const providers = this.providers || [];
        const authorizedProviders = providers.filter(p => p.authorized);
        
        if (authorizedProviders.length === 0) {
            this.showToast('请先配置并授权至少一个提供商', 'warning');
            return;
        }
        
        const providerOptions = authorizedProviders.map(p => 
            `<option value="${p.name}">${this.capitalize(p.name)}</option>`
        ).join('');
        
        this.showModal('添加新模型', `
            <div class="form-group">
                <label>模型名称 *</label>
                <input class="form-control" id="modalModelName" placeholder="例如: my-custom-model" required>
                <small style="color: #888; display: block; margin-top: 4px;">唯一标识符，可以包含字母、数字、连字符、下划线和点号</small>
            </div>
            <div class="form-group">
                <label>提供商 *</label>
                <select class="form-control" id="modalModelProvider" required>
                    <option value="">选择提供商</option>
                    ${providerOptions}
                </select>
            </div>
            <div class="form-group">
                <label>实际模型名称 *</label>
                <input class="form-control" id="modalActualModel" placeholder="提供商的实际模型ID" required>
            </div>
            <div class="form-group">
                <label>最大上下文长度（Token）</label>
                <input type="number" class="form-control" id="modalMaxContextSize" placeholder="例如: 128000">
            </div>
            <div class="form-group">
                <label>描述（可选）</label>
                <input class="form-control" id="modalModelDescription" placeholder="模型描述">
            </div>
            <div class="form-group">
                <label>
                    <input type="checkbox" id="modalSupportsThinking" style="margin-right: 8px;">
                    支持思考过程（DeepSeek R1、Qwen3-thinking 等模型可开启）
                </label>
            </div>
            <div class="form-group">
                <label>
                    <input type="checkbox" id="modalSupportsVision" style="margin-right: 8px;">
                    支持多模态（识图等，如 qwen-vl、gpt-4o）
                </label>
            </div>
        `, async () => {
            const name = document.getElementById('modalModelName').value.trim();
            const provider = document.getElementById('modalModelProvider').value;
            const model = document.getElementById('modalActualModel').value.trim();
            const maxContextSize = document.getElementById('modalMaxContextSize').value;
            const description = document.getElementById('modalModelDescription').value.trim();
            const supportsThinking = document.getElementById('modalSupportsThinking').checked;
            const supportsVision = document.getElementById('modalSupportsVision').checked;

            if (!name || !provider || !model) {
                this.showToast('请填写必填字段', 'warning');
                return false;
            }

            // 验证模型名称格式（允许字母、数字、连字符、下划线和点号）
            if (!/^[a-zA-Z0-9._-]+$/.test(name)) {
                this.showToast('模型名称只能包含字母、数字、连字符、下划线和点号', 'warning');
                return false;
            }

            const data = {
                name,
                provider,
                model,
                description: description || '',
                supportsThinking,
                supportsVision
            };

            if (maxContextSize) {
                data.maxContextSize = parseInt(maxContextSize);
            }
            
            try {
                const response = await this.authFetch('/api/models', {
                    method: 'POST',
                    headers: { 'Content-Type': 'application/json' },
                    body: JSON.stringify(data)
                });

                const result = await response.json();
                if (response.ok) {
                    // 如果当前在模型管理页面，刷新它
                    if (this.currentPage === 'model-management') {
                        await this.loadModelManagement();
                    } else {
                        await this.loadProviders();
                        await this.loadCurrentModel();
                    }
                    return true;
                } else {
                    this.showToast('添加失败: ' + (result.error || '未知错误'), 'error');
                    return false;
                }
            } catch (error) {
                this.showToast('添加失败：' + error.message, 'error');
                return false;
            }
        });

    // 失焦时即时校验模型名称格式：只允许字母、数字、连字符、下划线和点号
    this.bindBlurValidation('modalModelName', function (value) {
        var v = value.trim();
        if (!v) return '模型名称不能为空';
        if (!/^[a-zA-Z0-9._-]+$/.test(v)) {
            return '模型名称只能包含字母、数字、连字符、下划线和点号';
        }
        return null;
    });
};

    /**
     * 编辑模型
     */
GLaDOSConsole.prototype.editModel = function (modelName) {
        const model = this.models?.find(m => m.name === modelName);
        if (!model) {
            this.showToast('模型不存在', 'error');
            return;
        }
        
        const providers = this.providers || [];
        const authorizedProviders = providers.filter(p => p.authorized);
        
        const providerOptions = authorizedProviders.map(p => 
            `<option value="${p.name}" ${p.name === model.provider ? 'selected' : ''}>${this.capitalize(p.name)}</option>`
        ).join('');
        
        this.showModal(`编辑模型: ${modelName}`, `
            <div class="form-group">
                <label>模型名称</label>
                <input class="form-control" value="${this.escapeHtml(modelName)}" disabled>
                <small style="color: #888; display: block; margin-top: 4px;">模型名称不可修改</small>
            </div>
            <div class="form-group">
                <label>提供商 *</label>
                <select class="form-control" id="modalEditProvider" required>
                    ${providerOptions}
                </select>
            </div>
            <div class="form-group">
                <label>实际模型名称 *</label>
                <input class="form-control" id="modalEditActualModel" value="${this.escapeHtml(model.model)}" required>
            </div>
            <div class="form-group">
                <label>最大上下文长度（Token）</label>
                <input type="number" class="form-control" id="modalEditMaxContextSize" value="${model.maxContextSize || ''}">
            </div>
            <div class="form-group">
                <label>描述</label>
                <input class="form-control" id="modalEditDescription" value="${this.escapeHtml(model.description || '')}">
            </div>
            <div class="form-group">
                <label>
                    <input type="checkbox" id="modalEditSupportsThinking" ${model.supportsThinking ? 'checked' : ''} style="margin-right: 8px;">
                    支持思考过程（DeepSeek R1、Qwen3-thinking 等模型可开启）
                </label>
            </div>
            <div class="form-group">
                <label>
                    <input type="checkbox" id="modalEditSupportsVision" ${model.supportsVision ? 'checked' : ''} style="margin-right: 8px;">
                    支持多模态（识图等，如 qwen-vl、gpt-4o）
                </label>
            </div>
        `, async () => {
            const provider = document.getElementById('modalEditProvider').value;
            const actualModel = document.getElementById('modalEditActualModel').value.trim();
            const maxContextSize = document.getElementById('modalEditMaxContextSize').value;
            const description = document.getElementById('modalEditDescription').value.trim();
            const supportsThinking = document.getElementById('modalEditSupportsThinking').checked;
            const supportsVision = document.getElementById('modalEditSupportsVision').checked;

            if (!provider || !actualModel) {
                this.showToast('请填写必填字段', 'warning');
                return false;
            }

            const data = {
                provider,
                model: actualModel,
                description: description || '',
                supportsThinking,
                supportsVision
            };

            if (maxContextSize) {
                data.maxContextSize = parseInt(maxContextSize);
            }

            try {
                const response = await this.authFetch(`/api/models/${encodeURIComponent(modelName)}`, {
                    method: 'POST',
                    headers: { 'Content-Type': 'application/json' },
                    body: JSON.stringify(data)
                });

                const result = await response.json();
                if (response.ok) {
                    // 如果当前在模型管理页面，刷新它
                    if (this.currentPage === 'model-management') {
                        await this.loadModelManagement();
                    } else {
                        await this.loadProviders();
                        await this.loadCurrentModel();
                    }
                    return true;
                } else {
                    this.showToast('更新失败: ' + (result.error || '未知错误'), 'error');
                    return false;
                }
            } catch (error) {
                this.showToast('更新失败：' + error.message, 'error');
                return false;
            }
        });
};

    /**
     * 删除模型
     */
GLaDOSConsole.prototype.deleteModel = async function (modelName) {
        if (!confirm(`确定要删除模型 "${modelName}" 吗？此操作不可恢复。`)) {
            return;
        }
        
        try {
            const response = await this.authFetch(`/api/models/${encodeURIComponent(modelName)}`, {
                method: 'DELETE'
            });
            
            const result = await response.json();
            if (response.ok) {
                // 如果当前在模型管理页面，刷新它
                if (this.currentPage === 'model-management') {
                    await this.loadModelManagement();
                } else {
                    await this.loadProviders();
                    await this.loadCurrentModel();
                }
            } else {
                this.showToast('删除失败: ' + (result.error || '未知错误'), 'error');
            }
        } catch (error) {
            this.showToast('删除失败：' + error.message, 'error');
        }
};

GLaDOSConsole.prototype.maskApiKey = function (apiKey) {
        if (!apiKey || apiKey.length < 8) return '****';
        // 显示前4个字符，后面用星号代替
        const prefix = apiKey.substring(0, 4);
        return prefix + '*'.repeat(Math.min(12, apiKey.length - 4)) + (apiKey.length > 16 ? '...' : '');
};

GLaDOSConsole.prototype.truncateUrl = function (url) {
        if (!url) return '';
        if (url.length > 25) {
            return url.substring(0, 25) + '...';
        }
        return url;
};

GLaDOSConsole.prototype.updateProviderSelect = function (providers) {
        const select = document.getElementById('providerSelect');
        const authorizedProviders = providers.filter(p => p.authorized);

        select.innerHTML = '<option value="">选择提供商</option>' +
            authorizedProviders.map(p => {
                const display = (p.displayName && p.displayName.trim()) ? p.displayName.trim() : this.capitalize(p.name);
                return `<option value="${p.name}">${this.escapeHtml(display)}</option>`;
            }).join('');
};

GLaDOSConsole.prototype.updateModelSelect = function (providerName) {
        var select = document.getElementById('modelSelect');
        var visionSelect = document.getElementById('visionModelSelect');

        if (!providerName) {
            select.innerHTML = '<option value="">选择模型</option>';
            if (visionSelect) visionSelect.innerHTML = '<option value="">不启用识图</option>';
            return;
        }

        var providerModels = (this.models || []).filter(function(m) { return m.provider === providerName; });

        select.innerHTML = '<option value="">选择模型</option>' +
            providerModels.map(function(m) {
                var displayName = app.formatModelName(m.name);
                var description = m.description || '';
                var titleAttr = description ? ' title="' + app.escapeHtml(description) + '"' : '';
                return '<option value="' + m.name + '"' + titleAttr + '>' + displayName + '</option>';
            }).join('');

        if (visionSelect) {
            var saved = app._savedVisionModel || '';
            // 跨提供商：列出所有标记为多模态的模型
            var allModels = app.models || [];
            var visionModels = allModels.filter(function(m) { return m.supportsVision === true; });
            var opts = '<option value="">不启用识图</option>';
            visionModels.forEach(function(m) {
                opts += '<option value="' + m.name + '"' + (m.name === saved ? ' selected' : '') + '>'
                    + app.formatModelName(m.name) + ' (' + (m.provider || '') + ')</option>';
            });
            visionSelect.innerHTML = opts;
            if (saved) visionSelect.value = saved;
        }
};
GLaDOSConsole.prototype.formatModelName = function (name) {
        // 将模型名格式化为更可读的形式
        return name.split('-').map(part => 
            part.charAt(0).toUpperCase() + part.slice(1)
        ).join(' ');
};

GLaDOSConsole.prototype.editProvider = function (providerName) {
        const provider = this.providers?.find(p => p.name === providerName) || {};
        const currentDisplayName = provider.displayName || '';

        this.showModal(`编辑 ${this.capitalize(providerName)}`, `
            <div class="form-group">
                <label>显示名称</label>
                <input class="form-control" id="modalDisplayName" type="text" placeholder="输入中文显示名（可选），如"阿里云 DashScope"" value="${this.escapeHtml(currentDisplayName)}">
                <small style="color: #888; display: block; margin-top: 4px;">仅用于前端展示，不影响内部标识</small>
            </div>
            <div class="form-group">
                <label>API 密钥</label>
                <input class="form-control" id="modalApiKey" type="password" placeholder="请输入 API 密钥" value="">
                <small style="color: #888; display: block; margin-top: 4px;">留空表示不修改，输入新值以更新</small>
            </div>
            <div class="form-group">
                <label>API 基础 URL（可选）</label>
                <input class="form-control" id="modalApiBase" placeholder="留空使用默认值" value="${provider.apiBase || ''}">
            </div>
        `, async () => {
            const data = {};
            const apiKey = document.getElementById('modalApiKey').value.trim();
            const apiBase = document.getElementById('modalApiBase').value.trim();
            const displayName = document.getElementById('modalDisplayName').value.trim();

            // 只有当用户输入了新的 API Key 时才发送
            if (apiKey && apiKey.length > 0) {
                data.apiKey = apiKey;
            }

            // apiBase 总是发送（可以是空字符串）
            data.apiBase = apiBase;

            // displayName 总是发送
            data.displayName = displayName;
            
            const response = await this.authFetch(`/api/providers/${providerName}`, {
                method: 'POST',
                headers: { 'Content-Type': 'application/json' },
                body: JSON.stringify(data)
            });
            
            const result = await response.json();
            if (response.ok) {
                // 重新加载数据以刷新缓存
                await this.loadProviders();
                await this.loadCurrentModel();
                return true;
            } else {
                this.showToast('保存失败: ' + (result.error || '未知错误'), 'error');
                return false;
            }
        });
};

    /**
     * 显示"添加提供商"弹窗，包含预置模板选择。
     */
GLaDOSConsole.prototype.showAddProviderModal = function () {
        // 预置提供商模板
        const presetTemplates = [
            { name: '', label: '-- 选择模板或手动填写 --', apiBase: '' },
            { name: 'openai', label: 'OpenAI', apiBase: 'https://api.openai.com/v1' },
            { name: 'anthropic', label: 'Anthropic', apiBase: 'https://api.anthropic.com/v1' },
            { name: 'deepseek', label: 'DeepSeek', apiBase: 'https://api.deepseek.com' },
            { name: 'zhipu', label: '智谱 GLM', apiBase: 'https://open.bigmodel.cn/api/paas/v4' },
            { name: 'gemini', label: 'Google Gemini', apiBase: 'https://generativelanguage.googleapis.com/v1beta/openai' },
            { name: 'groq', label: 'Groq', apiBase: 'https://api.groq.com/openai/v1' },
            { name: 'ollama', label: 'Ollama (本地)', apiBase: 'http://localhost:11434/v1' },
            { name: 'dashscope', label: '阿里云 DashScope', apiBase: 'https://dashscope.aliyuncs.com/compatible-mode/v1' },
            { name: 'custom', label: '🖊️ 自定义（手动填写）', apiBase: '' }
        ];

        const presetOptions = presetTemplates.map(p => {
            const displayLabel = (p.name && p.name !== 'custom' && p.name !== '') ? p.label : '';
            return `<option value="${p.name}" data-apibase="${this.escapeHtml(p.apiBase)}" data-displayname="${displayLabel}">${p.label}</option>`;
        }).join('');

        this.showModal('添加提供商', `
            <div class="form-group">
                <label>预置模板</label>
                <select class="form-control" id="modalProviderPreset">
                    ${presetOptions}
                </select>
                <small style="color: #888; display: block; margin-top: 4px;">选择模板自动填充名称和 API 地址，也可选择"自定义"手动填写</small>
            </div>
            <div class="form-group">
                <label>提供商名称 <span style="color: #ef4444;">*</span></label>
                <input class="form-control" id="modalProviderName" placeholder="例如：openai、ollama、zhipu" required>
                <small style="color: #888; display: block; margin-top: 4px;">只能包含字母、数字、连字符和下划线</small>
            </div>
            <div class="form-group">
                <label>显示名称</label>
                <input class="form-control" id="modalProviderDisplayName" type="text" placeholder="输入中文显示名（可选），如"阿里云 DashScope"">
                <small style="color: #888; display: block; margin-top: 4px;">仅用于前端展示，可包含中文。留空则默认显示提供商名称</small>
            </div>
            <div class="form-group">
                <label>API 基础 URL（可选）</label>
                <input class="form-control" id="modalProviderApiBase" placeholder="留空使用默认值 https://api.openai.com/v1">
            </div>
            <div class="form-group">
                <label>API 密钥（可选，可稍后设置）</label>
                <input class="form-control" id="modalProviderApiKey" type="password" placeholder="请输入 API 密钥">
            </div>
        `, async () => {
            const name = document.getElementById('modalProviderName').value.trim();
            const apiBase = document.getElementById('modalProviderApiBase').value.trim();
            const apiKey = document.getElementById('modalProviderApiKey').value.trim();
            const displayName = document.getElementById('modalProviderDisplayName').value.trim();

            if (!name) {
                this.showToast('请输入提供商名称', 'error');
                return false;
            }

            // 前端名称校验
            if (!/^[a-zA-Z0-9_-]+$/.test(name)) {
                this.showToast('提供商名称只能包含字母、数字、连字符和下划线', 'error');
                return false;
            }

            const data = { name };
            if (displayName) data.displayName = displayName;
            if (apiBase) data.apiBase = apiBase;
            if (apiKey) data.apiKey = apiKey;

            const response = await this.authFetch('/api/providers', {
                method: 'POST',
                headers: { 'Content-Type': 'application/json' },
                body: JSON.stringify(data)
            });

            const result = await response.json();
            if (response.ok) {
                this.showToast(result.message || '提供商添加成功', 'success');
                await this.loadProviders();
                await this.loadCurrentModel();
                if (this.modelMgmtState) {
                    await this.loadModelManagement();
                }
                return true;
            } else {
                this.showToast('添加失败: ' + (result.error || '未知错误'), 'error');
                return false;
            }
        });

    // 失焦时即时校验提供商名称格式：只允许字母、数字、连字符和下划线
    this.bindBlurValidation('modalProviderName', function (value) {
        var v = value.trim();
        if (!v) return '提供商名称不能为空';
        if (!/^[a-zA-Z0-9_-]+$/.test(v)) {
            return '提供商名称只能包含字母、数字、连字符和下划线';
        }
        return null;
    });

        // 绑定预置模板选择事件（在弹窗显示后绑定）
        setTimeout(() => {
            const presetSelect = document.getElementById('modalProviderPreset');
            const nameInput = document.getElementById('modalProviderName');
            const apiBaseInput = document.getElementById('modalProviderApiBase');
            const displayNameInput = document.getElementById('modalProviderDisplayName');

            if (presetSelect && nameInput && apiBaseInput) {
                presetSelect.addEventListener('change', () => {
                    const selectedOption = presetSelect.selectedOptions[0];
                    if (!selectedOption) return;

                    const presetName = selectedOption.value;
                    const presetApiBase = selectedOption.getAttribute('data-apibase') || '';
                    const presetDisplayName = selectedOption.getAttribute('data-displayname') || '';

                    if (presetName === 'custom') {
                        // 自定义模式：清空字段让用户手动填写
                        nameInput.value = '';
                        apiBaseInput.value = '';
                        if (displayNameInput) displayNameInput.value = '';
                        nameInput.focus();
                    } else if (presetName) {
                        // 预置模板：自动填充
                        nameInput.value = presetName;
                        apiBaseInput.value = presetApiBase;
                        if (displayNameInput && presetDisplayName) displayNameInput.value = presetDisplayName;
                    }
                });
            }
        }, 100);
    };

    /**
     * 删除提供商及其关联的模型
     * @param {string} providerName - 提供商名称
     */
GLaDOSConsole.prototype.deleteProvider = function (providerName) {
        // 计算关联的模型
        const associatedModels = (this.models || []).filter(m => m.provider === providerName);
        const modelNames = associatedModels.map(m => m.name);

        // 使用显示名（如有），回退到 capitalize(name)
        const provider = this.providers?.find(p => p.name === providerName);
        const providerDisplay = (provider && provider.displayName && provider.displayName.trim())
                ? provider.displayName.trim() : this.capitalize(providerName);

        let warningMsg = `<p>确定要删除提供商 <strong>${this.escapeHtml(providerDisplay)}</strong> 吗？</p>`;

        if (modelNames.length > 0) {
            warningMsg += `<div style="margin-top: 12px; padding: 12px; background: rgba(239, 68, 68, 0.1); border-left: 3px solid #ef4444; border-radius: 4px;">`;
            warningMsg += `<p style="color: #ef4444; margin: 0 0 8px 0; font-weight: 600;">⚠️ 警告：以下 ${modelNames.length} 个关联模型也将被删除：</p>`;
            warningMsg += `<ul style="margin: 0; padding-left: 20px; color: #fca5a5;">`;
            modelNames.forEach(name => {
                warningMsg += `<li>${this.escapeHtml(name)}</li>`;
            });
            warningMsg += `</ul></div>`;
        }

        warningMsg += `<p style="margin-top: 12px; color: #888;">此操作不可撤销，请确认。</p>`;

        this.showModal('删除提供商', warningMsg, async () => {
            const response = await this.authFetch(`/api/providers/${encodeURIComponent(providerName)}`, {
                method: 'DELETE'
            });

            const result = await response.json();
            if (response.ok) {
                this.showToast(result.message || '提供商已删除', 'success');
                await this.loadProviders();
                await this.loadCurrentModel();
                // 也刷新模型管理页面
                if (this.modelMgmtState) {
                    await this.loadModelManagement();
                }
            } else {
                this.showToast('删除失败: ' + (result.error || '未知错误'), 'error');
            }
        });
    };

GLaDOSConsole.prototype.loadCurrentModel = async function () {
        try {
            const response = await this.authFetch('/api/config/model');
            const data = await response.json();
            const model = data.model || '';
            const provider = data.provider || '';
            
            // 保存当前激活的模型，用于表格渲染
            this.currentActiveModel = model;
            
            document.getElementById('providerSelect').value = provider;
            // 先保存识图模型值（updateModelSelect 中需要用到）
            this._savedVisionModel = data.visionModel || "";
            // 更新 Model 下拉框选项
            this.updateModelSelect(provider);
            // 再设置当前值
            document.getElementById('modelSelect').value = model;
            // 主模型为多模态时，识图模型自动禁用
            this._checkVisionModelConflict(model);
            
            // 更新激活状态徽章
            if (provider && model) {
                document.getElementById('activeModelBadge').textContent = `当前：${provider} / ${model}`;
            } else if (model) {
                document.getElementById('activeModelBadge').textContent = `当前：${model}`;
            } else {
                document.getElementById('activeModelBadge').textContent = '当前：无';
            }
            
            // 标记当前选中的 Provider 卡片
            this.highlightSelectedProvider(provider);
        } catch (error) {
            console.error('Failed to load model:', error);
        }

        // 绑定事件
        this.bindModelConfigEvents();
};

GLaDOSConsole.prototype.highlightSelectedProvider = function (providerName) {
        document.querySelectorAll('.provider-card').forEach(card => {
            card.classList.toggle('selected', card.dataset.provider === providerName);
        });
};

GLaDOSConsole.prototype.bindModelConfigEvents = function () {
        const providerSelect = document.getElementById('providerSelect');
        const modelSelect = document.getElementById('modelSelect');
        const saveBtn = document.getElementById('saveModelBtn');
        
        var visionSelectEl = document.getElementById('visionModelSelect');
        let originalProvider = providerSelect.value;
        let originalModel = modelSelect.value;
        let originalVision = visionSelectEl ? visionSelectEl.value : '';

        const checkChanges = () => {
            var visionVal = visionSelectEl ? visionSelectEl.value : '';
            const hasChanges = providerSelect.value !== originalProvider ||
                              modelSelect.value !== originalModel ||
                              visionVal !== originalVision;
            if (hasChanges) {
                saveBtn.disabled = false;
                saveBtn.classList.remove('btn-success');
                saveBtn.classList.add('btn-primary');
                saveBtn.innerHTML = '保存';
            } else {
                saveBtn.disabled = true;
                saveBtn.classList.remove('btn-primary');
                saveBtn.classList.add('btn-success');
                saveBtn.innerHTML = '<span class="btn-icon">✓</span> 已保存';
            }
        };
        
        providerSelect.onchange = () => {
            // 当 Provider 改变时，更新 Model 下拉框和识图模型下拉框
            this.updateModelSelect(providerSelect.value);
            // 恢复已保存的识图模型选择
            var visionSelect = document.getElementById('visionModelSelect');
            if (visionSelect && this._savedVisionModel) visionSelect.value = this._savedVisionModel;
            checkChanges();
            this.highlightSelectedProvider(providerSelect.value);
        };
        modelSelect.onchange = checkChanges;
        // 主模型为多模态时，自动禁用识图模型选择
        modelSelect.addEventListener("change", function() { app._checkVisionModelConflict(modelSelect.value); });
        // 识图模型变更也触发检查
        var visionSelect = document.getElementById('visionModelSelect');
        if (visionSelect) visionSelect.onchange = checkChanges;
        
        saveBtn.onclick = async () => {
            const provider = providerSelect.value;
            const model = modelSelect.value;
            
            try {
                const visionModel = document.getElementById('visionModelSelect').value;
                const response = await this.authFetch('/api/config/model', {
                    method: 'POST',
                    headers: { 'Content-Type': 'application/json' },
                    body: JSON.stringify({ model, provider, visionModel })
                });
                
                if (response.ok) {
                    // 保存成功后，重新加载模型配置以确保显示的是后端实际保存的值
                    await this.loadCurrentModel();
                } else {
                    console.error('Failed to save model:', response.status);
                    this.showToast('保存失败，请重试', 'error');
                }
            } catch (error) {
                console.error('Save model error:', error);
                this.showToast('保存出错：' + error.message, 'error');
            }
        };
        
        // 初始化按钮状态
        checkChanges();
};

GLaDOSConsole.prototype.loadAgentConfig = async function () {
        try {
            const response = await this.authFetch('/api/config/agent');
            const config = await response.json();
            
            document.getElementById('cfgMaxTokens').value = config.maxTokens;
            document.getElementById('cfgTemperature').value = config.temperature;
            document.getElementById('cfgMaxToolIterations').value = config.maxToolIterations;
            document.getElementById('cfgReadTimeoutSeconds').value = config.readTimeoutSeconds || 300;
            document.getElementById('cfgExecTimeoutSeconds').value = config.execTimeoutSeconds || 60;
            document.getElementById('cfgHookTimeoutSeconds').value = config.hookTimeoutSeconds || 30;
            document.getElementById('cfgPluginBridgeTimeoutSeconds').value = config.pluginBridgeTimeoutSeconds || 30;
            document.getElementById('cfgCompressRetainCount').value = config.compressRetainCount || 40;
            // 进化与反思
            document.getElementById('cfgFeedbackEnabled').checked = config.feedbackEnabled === true;
            document.getElementById('cfgPromptOptimizationEnabled').checked = config.promptOptimizationEnabled === true;
            document.getElementById('cfgReflectionEnabled').checked = config.reflectionEnabled === true;
            document.getElementById('cfgHeartbeatEnabled').checked = config.heartbeatEnabled === true;
            document.getElementById('cfgHeartbeatInterval').value = config.heartbeatIntervalMinutes || 30;
            document.getElementById('cfgRestrictToWorkspace').checked = config.restrictToWorkspace === true;
            document.getElementById('cfgCompressionEnabled').checked = config.compressionEnabled !== false;
            document.getElementById('cfgTeamEconomyMode').checked = config.teamEconomyMode !== false;
            document.getElementById('cfgThinkingEnabled').checked = config.thinkingEnabled === true;
            // Harness 框架
            document.getElementById('cfgHarnessEnabled').checked = config.harnessEnabled !== false;
            document.getElementById('cfgHarnessAutoRouteEnabled').checked = config.harnessAutoRouteEnabled === true;
            document.getElementById('cfgHarnessAutoRouteThreshold').value = config.harnessAutoRouteConfidenceThreshold != null
                ? config.harnessAutoRouteConfidenceThreshold : 0.6;
            document.getElementById('cfgHarnessDefaultArchitecture').value = config.harnessDefaultArchitecture || '';
            document.getElementById('cfgHarnessWorkerPoolSize').value = config.harnessWorkerPoolSize || 4;
            document.getElementById('cfgHarnessBudgetTokens').value = config.harnessBudgetTokens || 0;
            // 联动子配置项显示
            this.toggleSubItem('heartbeat');
            this.toggleSubItem('compress');
            // 命令黑名单
            const blacklist = config.commandBlacklist || [];
            document.getElementById('cfgCommandBlacklist').value = blacklist.join('\n');
            const enabled = config.commandBlacklistEnabled !== undefined ? config.commandBlacklistEnabled : true;
            document.getElementById('cfgCommandBlacklistEnabled').checked = enabled;
            this.updateBlacklistUIBinding(enabled);
        } catch (error) {
            console.error('Failed to load agent config:', error);
        }

        document.getElementById('saveAgentConfigBtn').onclick = async () => {
            try {
                const blacklistText = document.getElementById('cfgCommandBlacklist').value.trim();
                const commandBlacklist = blacklistText
                    ? blacklistText.split('\n').map(line => line.trim()).filter(line => line.length > 0)
                    : [];

                const data = {
                    maxTokens: parseInt(document.getElementById('cfgMaxTokens').value),
                    temperature: parseFloat(document.getElementById('cfgTemperature').value),
                    maxToolIterations: parseInt(document.getElementById('cfgMaxToolIterations').value),
                    readTimeoutSeconds: parseInt(document.getElementById('cfgReadTimeoutSeconds').value) || 300,
                    execTimeoutSeconds: parseInt(document.getElementById('cfgExecTimeoutSeconds').value) || 60,
                    hookTimeoutSeconds: parseInt(document.getElementById('cfgHookTimeoutSeconds').value) || 30,
                    pluginBridgeTimeoutSeconds: parseInt(document.getElementById('cfgPluginBridgeTimeoutSeconds').value) || 30,
                    compressRetainCount: parseInt(document.getElementById('cfgCompressRetainCount').value) || 40,
                    feedbackEnabled: document.getElementById('cfgFeedbackEnabled').checked,
                    promptOptimizationEnabled: document.getElementById('cfgPromptOptimizationEnabled').checked,
                    reflectionEnabled: document.getElementById('cfgReflectionEnabled').checked,
                    heartbeatEnabled: document.getElementById('cfgHeartbeatEnabled').checked,
                    heartbeatIntervalMinutes: parseInt(document.getElementById('cfgHeartbeatInterval').value) || 30,
                    restrictToWorkspace: document.getElementById('cfgRestrictToWorkspace').checked,
                    compressionEnabled: document.getElementById('cfgCompressionEnabled').checked,
                    teamEconomyMode: document.getElementById('cfgTeamEconomyMode').checked,
                    thinkingEnabled: document.getElementById('cfgThinkingEnabled').checked,
                    commandBlacklist: commandBlacklist,
                    commandBlacklistEnabled: document.getElementById('cfgCommandBlacklistEnabled').checked,
                    harnessEnabled: document.getElementById('cfgHarnessEnabled').checked,
                    harnessAutoRouteEnabled: document.getElementById('cfgHarnessAutoRouteEnabled').checked,
                    harnessAutoRouteConfidenceThreshold: parseFloat(document.getElementById('cfgHarnessAutoRouteThreshold').value) || 0.6,
                    harnessDefaultArchitecture: document.getElementById('cfgHarnessDefaultArchitecture').value,
                    harnessWorkerPoolSize: parseInt(document.getElementById('cfgHarnessWorkerPoolSize').value) || 4,
                    harnessBudgetTokens: parseInt(document.getElementById('cfgHarnessBudgetTokens').value) || 0
                };
                
                const response = await this.authFetch('/api/config/agent', {
                    method: 'POST',
                    headers: { 'Content-Type': 'application/json' },
                    body: JSON.stringify(data)
                });
                
                if (!response.ok) {
                    throw new Error(`HTTP error! status: ${response.status}`);
                }
                
                const result = await response.json();
                this.showToast(result.message || '配置保存成功！', 'success');
            } catch (error) {
                console.error('Failed to save agent config:', error);
                this.showToast('保存失败：' + error.message, 'error');
            }
        };
};

// ---- 命令黑名单开关 ----

GLaDOSConsole.prototype.toggleBlacklistEnabled = function () {
    const el = document.getElementById('cfgCommandBlacklistEnabled');
    if (!el.checked) {
        this.showConfirm({
            title: '⚠️ 风险警告',
            body: '关闭命令黑名单后，AI 将可以执行任何命令，包括：' +
                  '<ul style="margin:8px 0;padding-left:20px;color:var(--text-secondary);">' +
                  '<li>rm -rf / rm -r（强制删除文件）</li>' +
                  '<li>del /f /s /q（Windows 强制删除）</li>' +
                  '<li>format / mkfs（格式化磁盘）</li>' +
                  '<li>shutdown / reboot（关机/重启系统）</li>' +
                  '<li>sudo / su（提权操作）</li>' +
                  '<li>fork bomb（系统资源耗尽）</li>' +
                  '<li>任意文件写入和系统修改</li>' +
                  '</ul>' +
                  '此操作可能导致<strong>数据丢失、系统损坏</strong>。强烈建议保持开启。',
            confirmText: '确认关闭',
            confirmClass: 'btn-danger',
            onConfirm: () => this.updateBlacklistUIBinding(false),
            onCancel: () => { el.checked = true; }
        });
        return;
    }
    this.updateBlacklistUIBinding(true);
};

/** 开关联动：显示/隐藏开关下方的子配置项 */
GLaDOSConsole.prototype.toggleSubItem = function (name) {
    var el = document.getElementById('sub-' + name);
    var toggleId = name === 'heartbeat' ? 'cfgHeartbeatEnabled'
                 : name === 'economy' ? 'cfgTeamEconomyMode'
                 : 'cfgCompressionEnabled';
    var toggle = document.getElementById(toggleId);
    if (el && toggle) {
        if (toggle.checked) {
            el.classList.add('show');
        } else {
            el.classList.remove('show');
        }
    }
};

GLaDOSConsole.prototype.updateBlacklistUIBinding = function (enabled) {
    const container = document.getElementById('blacklistTextareaContainer');
    const textarea = document.getElementById('cfgCommandBlacklist');
    const hint = document.getElementById('blacklistHint');
    const label = document.getElementById('blacklistTextareaLabel');
    if (container && textarea) {
        container.style.display = enabled ? '' : 'none';
        textarea.disabled = !enabled;
    }
    if (hint) hint.style.display = enabled ? 'none' : '';
    if (label) label.style.display = enabled ? '' : 'none';
};


/**
 * 如果主对话模型本身支持多模态（识图），则禁用识图模型选择。
 */
GLaDOSConsole.prototype._checkVisionModelConflict = function (modelName) {
    var vs = document.getElementById('visionModelSelect');
    if (!vs) return;
    var model = (this.models || []).find(function(m) { return m.name === modelName; });
    if (model && model.supportsVision) {
        vs.value = '';
        vs.disabled = true;
        vs.style.opacity = '0.5';
    } else {
        vs.disabled = false;
        vs.style.opacity = '';
        if (this._savedVisionModel) vs.value = this._savedVisionModel;
    }
};
