// GLaDOS Web Console - Mcp Module

GLaDOSConsole.prototype.loadMcpServers = async function () {
        const grid = document.getElementById('mcpServersGrid');
        this.renderListLoading(grid);
        try {
            // ARC-02：列表请求按页面 key 串行化，重复进入/刷新时旧响应作废。
            const response = await this.guardedRequest('mcp:list', '/api/mcp');
            if (!response) return;
            if (!response.ok) {
                const state = this.getHttpState(response);
                this.handleListLoadFailure(grid, state, { detail: await this.getResponseErrorMessage(response, 'MCP 服务器加载失败'), onRetry: () => this.loadMcpServers() });
                return;
            }
            const data = await response.json();

            // 设置全局开关状态：文案、checked、aria-checked 与开关样式
            // 全部由同一个真实状态源驱动，避免“文案说启用、开关却关闭”的分裂。
            this.setMcpEnabledState(data.enabled === true, false);
            const toggle = document.getElementById('mcpEnabledToggle');
            if (toggle) toggle.onchange = () => this.toggleMcpEnabled(toggle.checked);

            // 绑定添加按钮
            document.getElementById('addMcpServerBtn').onclick = () => this.showAddMcpServerModal();

            const grid = document.getElementById('mcpServersGrid');
            const servers = data.servers || [];

            if (servers.length === 0) {
                this.markListDataLoaded(grid);
                this.renderDataState(grid, 'empty', { emptyTitle: '未配置外部工具', emptyDetail: '添加 MCP 服务器后，外部工具会显示在这里。' });
                return;
            }

            grid.innerHTML = servers.map(s => {
                const statusBadge = s.enabled
                    ? '<span class="badge badge-success">已启用</span>'
                    : '<span class="badge badge-disabled">已禁用</span>';
                const serverType = (s.type || 'sse').toUpperCase();
                const isStdio = (s.type || 'sse') === 'stdio';

                let connectionInfo = '';
                if (isStdio) {
                    const cmdDisplay = s.command || '未设置';
                    const argsDisplay = s.args && s.args.length > 0 ? s.args.join(' ') : '';
                    connectionInfo = `
                        <div class="provider-field">
                            <span class="provider-field-label">命令：</span>
                            <span>${this.escapeHtml(cmdDisplay + (argsDisplay ? ' ' + argsDisplay : ''))}</span>
                        </div>`;
                } else {
                    const endpointDisplay = s.endpoint
                        ? `<span title="${this.escapeHtml(s.endpoint)}">${this.truncateUrl(s.endpoint)}</span>`
                        : '<span class="not-set">未设置</span>';
                    const apiKeyDisplay = s.apiKey
                        ? `<span class="masked">${this.escapeHtml(s.apiKey)}</span>`
                        : '<span class="not-set">未设置</span>';
                    connectionInfo = `
                        <div class="provider-field">
                            <span class="provider-field-label">Endpoint:</span>
                            ${endpointDisplay}
                        </div>
                        <div class="provider-field">
                            <span class="provider-field-label">API Key:</span>
                            ${apiKeyDisplay}
                        </div>`;
                }

                return `
                    <div class="card">
                        <div class="card-header">
                            <span class="card-title">${this.escapeHtml(s.name)}</span>
                            <span class="badge">${serverType}</span>
                            ${statusBadge}
                        </div>
                        <div class="card-body">
                            <p>${this.escapeHtml(s.description) || '暂无描述'}</p>
                            ${connectionInfo}
                            <div class="provider-field">
                                <span class="provider-field-label">超时时间：</span>
                                <span>${s.timeout}ms</span>
                            </div>
                        </div>
                        <div id="mcpTools-${this.escapeHtml(s.name)}" class="mcp-tools-section" style="display:none"></div>
                        <div class="card-footer">
                            <button class="btn btn-text" ${this.actionAttributes('testMcpServer', [s.name])}>🔌 测试</button>
                            <button class="btn btn-text" ${this.actionAttributes('showEditMcpServerModal', [s.name])}>编辑</button>
                            <button class="btn btn-text btn-danger" ${this.actionAttributes('deleteMcpServer', [s.name])}>删除</button>
                        </div>
                    </div>
                `;
            }).join('');
            this.markListDataLoaded(grid);
        } catch (error) {
            GLaDOSLogger.error('Failed to load MCP servers:', error);
            this.handleListLoadFailure(grid, 'error', { detail: error.message, onRetry: () => this.loadMcpServers() });
        }
};

/**
 * 统一渲染 MCP 全局开关：一个状态源同时驱动文案、checked、aria-checked、
 * disabled 与开关样式。pending 表示请求进行中，期间禁用交互并显示进行中文案。
 */
GLaDOSConsole.prototype.setMcpEnabledState = function (enabled, pending) {
        const toggle = document.getElementById('mcpEnabledToggle');
        if (toggle) {
            toggle.checked = enabled;
            toggle.disabled = Boolean(pending);
            toggle.setAttribute('aria-checked', String(enabled));
        }
        const label = toggle ? toggle.closest('.toggle-label') : null;
        if (label) {
            const span = label.querySelector('span:first-child');
            if (span) {
                if (pending) {
                    span.textContent = enabled ? 'MCP 已启用，正在保存…' : 'MCP 已禁用，正在保存…';
                } else {
                    span.textContent = enabled ? 'MCP 已启用' : 'MCP 已禁用';
                }
            }
        }
};

GLaDOSConsole.prototype.toggleMcpEnabled = async function (enabled) {
        // 提交前的已确认状态：请求失败时回到这个值，不展示虚假成功。
        const previous = !enabled;
        this.setMcpEnabledState(enabled, true);
        try {
            // PUT /api/mcp 是「更新全局开关」；POST 是「添加服务器」，
            // 两者共用同一路径，用错方法会被后端按添加校验拒绝（400 Server name is required）。
            const response = await this.authFetch('/api/mcp', {
                method: 'PUT',
                headers: { 'Content-Type': 'application/json' },
                body: JSON.stringify({ enabled })
            });
            if (!response.ok) {
                const detail = await this.getResponseErrorMessage(response, '更新 MCP 状态失败');
                GLaDOSLogger.error('Failed to toggle MCP:', response.status, detail);
                this.setMcpEnabledState(previous, false);
                this.showToast(detail, 'error');
                return;
            }
            this.setMcpEnabledState(enabled, false);
            // 开关只改配置：已注册的 MCP 工具不会在本次运行里热增删（避免工具集在回合中途变化）。
            this.showMcpRestartHint(enabled);
            this.showToast(enabled ? 'MCP 已启用' : 'MCP 已禁用', 'success');
        } catch (error) {
            GLaDOSLogger.error('Failed to toggle MCP:', error);
            this.setMcpEnabledState(previous, false);
            this.showToast('更新 MCP 状态失败：' + error.message, 'error');
        }
};

/**
 * 总开关的作用范围提示：如实说明「已保存但需重启生效」，不假装运行时已热加载。
 * 提示放在工具栏下方常驻，避免只靠会消失的 toast。
 */
GLaDOSConsole.prototype.showMcpRestartHint = function (enabled) {
        const hint = document.getElementById('mcpEnabledRestartHint');
        if (!hint) return;
        hint.textContent = enabled
            ? '配置已保存：MCP 工具的注册状态在重启 GLaDOS 后与开关一致。'
            : '配置已保存：当前已注册的 MCP 工具会继续可用，直到重启 GLaDOS。';
        hint.hidden = false;
};

GLaDOSConsole.prototype.showAddMcpServerModal = function () {
        this.showModal('添加 MCP 服务器', `
            <div class="form-group">
                <label>名称 <span style="color:red">*</span></label>
                <input class="form-control" id="mcpServerName" placeholder="例如：my-mcp-server">
            </div>
            <div class="form-group">
                <label>描述</label>
                <input class="form-control" id="mcpServerDesc" placeholder="服务器描述">
            </div>
            <div class="form-group">
                <label>传输类型</label>
                <select class="form-control" id="mcpServerType" data-app-change-action="toggle-mcp-type">
                    <option value="sse">SSE (HTTP)</option>
                    <option value="streamable-http">Streamable HTTP</option>
                    <option value="stdio">Stdio（本地进程）</option>
                </select>
            </div>
            <div id="mcpSseFields">
                <div class="form-group">
                    <label>端点 <span style="color:red">*</span></label>
                    <input class="form-control" id="mcpServerEndpoint" placeholder="https://example.com/mcp/sse">
                </div>
                <div class="form-group">
                    <label>API 密钥</label>
                    <input class="form-control" id="mcpServerApiKey" placeholder="可选的 API 密钥">
                </div>
            </div>
            <div id="mcpStdioFields" style="display:none">
                <div class="form-group">
                    <label>命令 <span style="color:red">*</span></label>
                    <input class="form-control" id="mcpServerCommand" placeholder="例如：npx, python3, node">
                </div>
                <div class="form-group">
                    <label>参数（每行一个）</label>
                    <textarea class="form-control" id="mcpServerArgs" rows="3" placeholder="例如：\n-y\n@modelcontextprotocol/server-filesystem\n/path/to/dir"></textarea>
                </div>
            </div>
            <div class="form-row">
                <div class="form-group">
                    <label>超时时间（毫秒）</label>
                    <input type="number" class="form-control" id="mcpServerTimeout" value="30000">
                </div>
                <div class="form-group">
                    <label>启用</label>
                    <select class="form-control" id="mcpServerEnabled">
                        <option value="true">是</option>
                        <option value="false">否</option>
                    </select>
                </div>
            </div>
        `, async () => {
            const name = document.getElementById('mcpServerName').value.trim();
            const type = document.getElementById('mcpServerType').value;
            const isStdio = type === 'stdio';

            if (!name) { this.showToast('服务器名称为必填项', 'warning'); return; }

            const payload = {
                name,
                type,
                description: document.getElementById('mcpServerDesc').value.trim(),
                timeout: parseInt(document.getElementById('mcpServerTimeout').value) || 30000,
                enabled: document.getElementById('mcpServerEnabled').value === 'true'
            };

            if (type === 'stdio') {
                const command = document.getElementById('mcpServerCommand').value.trim();
                if (!command) { this.showToast('Stdio 类型必须填写命令', 'warning'); return; }
                payload.command = command;
                const argsText = document.getElementById('mcpServerArgs').value.trim();
                if (argsText) {
                    payload.args = argsText.split('\n').map(a => a.trim()).filter(a => a);
                }
            } else {
                const endpoint = document.getElementById('mcpServerEndpoint').value.trim();
                if (!endpoint) { this.showToast('端点为必填项', 'warning'); return; }
                payload.endpoint = endpoint;
                payload.apiKey = document.getElementById('mcpServerApiKey').value.trim();
            }

            try {
                const response = await this.authFetch('/api/mcp', {
                    method: 'POST',
                    headers: { 'Content-Type': 'application/json' },
                    body: JSON.stringify(payload)
                });

                if (!response.ok) {
                    const err = await response.json();
                    this.showToast(err.error || '添加服务器失败', 'error');
                    return;
                }
                this.loadMcpServers();
            } catch (error) {
                this.showToast('添加服务器失败：' + error.message, 'error');
            }
        });
};

GLaDOSConsole.prototype.toggleMcpTypeFields = function () {
        const type = document.getElementById('mcpServerType').value;
        const isHttpType = type === 'sse' || type === 'streamable-http';
        document.getElementById('mcpSseFields').style.display = isHttpType ? '' : 'none';
        document.getElementById('mcpStdioFields').style.display = type === 'stdio' ? '' : 'none';
};

GLaDOSConsole.prototype.showEditMcpServerModal = async function (serverName) {
        try {
            const response = await this.authFetch('/api/mcp');
            const data = await response.json();
            const server = (data.servers || []).find(s => s.name === serverName);
            if (!server) { this.showToast('未找到服务器', 'error'); return; }

            const serverType = server.type || 'sse';
            const isStdio = serverType === 'stdio';
            const isHttpType = serverType === 'sse' || serverType === 'streamable-http';
            const argsText = server.args ? server.args.join('\n') : '';

            this.showModal(`编辑：${serverName}`, `
                <div class="form-group">
                    <label>描述</label>
                    <input class="form-control" id="editMcpDesc" value="${this.escapeHtml(server.description || '')}">
                </div>
                <div class="form-group">
                    <label>传输类型</label>
                    <select class="form-control" id="editMcpType" data-app-change-action="toggle-edit-mcp-type">
                        <option value="sse" ${serverType === 'sse' ? 'selected' : ''}>SSE (HTTP)</option>
                        <option value="streamable-http" ${serverType === 'streamable-http' ? 'selected' : ''}>Streamable HTTP</option>
                        <option value="stdio" ${isStdio ? 'selected' : ''}>Stdio（本地进程）</option>
                    </select>
                </div>
                <div id="editMcpSseFields" style="${isHttpType ? '' : 'display:none'}">
                    <div class="form-group">
                        <label>端点</label>
                        <input class="form-control" id="editMcpEndpoint" value="${this.escapeHtml(server.endpoint || '')}">
                    </div>
                    <div class="form-group">
                        <label>API 密钥</label>
                        <input class="form-control" id="editMcpApiKey" value="${this.escapeHtml(server.apiKey || '')}" placeholder="留空则保持不变">
                    </div>
                </div>
                <div id="editMcpStdioFields" style="${isStdio ? '' : 'display:none'}">
                    <div class="form-group">
                        <label>命令</label>
                        <input class="form-control" id="editMcpCommand" value="${this.escapeHtml(server.command || '')}">
                    </div>
                    <div class="form-group">
                        <label>参数（每行一个）</label>
                        <textarea class="form-control" id="editMcpArgs" rows="3">${this.escapeHtml(argsText)}</textarea>
                    </div>
                </div>
                <div class="form-row">
                    <div class="form-group">
                        <label>超时时间（毫秒）</label>
                        <input type="number" class="form-control" id="editMcpTimeout" value="${server.timeout}">
                    </div>
                    <div class="form-group">
                        <label>启用</label>
                        <select class="form-control" id="editMcpEnabled">
                            <option value="true" ${server.enabled ? 'selected' : ''}>是</option>
                            <option value="false" ${!server.enabled ? 'selected' : ''}>否</option>
                        </select>
                    </div>
                </div>
            `, async () => {
                const type = document.getElementById('editMcpType').value;
                const payload = {
                    type,
                    description: document.getElementById('editMcpDesc').value.trim(),
                    timeout: parseInt(document.getElementById('editMcpTimeout').value) || 30000,
                    enabled: document.getElementById('editMcpEnabled').value === 'true'
                };

                if (type === 'stdio') {
                    payload.command = document.getElementById('editMcpCommand').value.trim();
                    const argsVal = document.getElementById('editMcpArgs').value.trim();
                    if (argsVal) {
                        payload.args = argsVal.split('\n').map(a => a.trim()).filter(a => a);
                    }
                } else {
                    payload.endpoint = document.getElementById('editMcpEndpoint').value.trim();
                    payload.apiKey = document.getElementById('editMcpApiKey').value.trim();
                }

                try {
                    const updateResponse = await this.authFetch(`/api/mcp/${encodeURIComponent(serverName)}`, {
                        method: 'PUT',
                        headers: { 'Content-Type': 'application/json' },
                        body: JSON.stringify(payload)
                    });

                    if (!updateResponse.ok) {
                        const err = await updateResponse.json();
                        this.showToast(err.error || '更新服务器失败', 'error');
                        return;
                    }
                    this.loadMcpServers();
                } catch (error) {
                    this.showToast('更新服务器失败：' + error.message, 'error');
                }
            });
        } catch (error) {
            GLaDOSLogger.error('Failed to load server for editing:', error);
        }
};

GLaDOSConsole.prototype.toggleEditMcpTypeFields = function () {
        const type = document.getElementById('editMcpType').value;
        const isHttpType = type === 'sse' || type === 'streamable-http';
        document.getElementById('editMcpSseFields').style.display = isHttpType ? '' : 'none';
        document.getElementById('editMcpStdioFields').style.display = type === 'stdio' ? '' : 'none';
};

GLaDOSConsole.prototype.testMcpServer = async function (serverName) {
        const toolsSection = document.getElementById(`mcpTools-${serverName}`);
        if (!toolsSection) return;

        // 显示加载状态
        toolsSection.style.display = '';
        toolsSection.innerHTML = '<div class="mcp-tools-loading">🔄 正在测试连接...</div>';

        try {
            const response = await this.authFetch(`/api/mcp/${encodeURIComponent(serverName)}/test`, {
                method: 'POST'
            });
            const data = await response.json();

            if (!data.success) {
                toolsSection.innerHTML = `
                    <div class="mcp-tools-error">
                        <span class="mcp-status-icon">❌</span>
                        <strong>连接失败</strong>
                        <p>${this.escapeHtml(data.error || '未知错误')}</p>
                    </div>`;
                return;
            }

            // 构建服务器信息
            let serverInfoHtml = '';
            if (data.serverInfo) {
                const parts = [];
                if (data.serverInfo.name) parts.push(data.serverInfo.name);
                if (data.serverInfo.version) parts.push(`v${data.serverInfo.version}`);
                if (data.serverInfo.protocolVersion) parts.push(`protocol ${data.serverInfo.protocolVersion}`);
                if (parts.length > 0) {
                    serverInfoHtml = `<div class="mcp-server-info">${this.escapeHtml(parts.join(' · '))}</div>`;
                }
            }

            // 构建工具列表
            const tools = data.tools || [];
            let toolsHtml = '';
            if (tools.length === 0) {
                toolsHtml = '<p class="mcp-no-tools">暂无可用工具</p>';
            } else {
                toolsHtml = tools.map(tool => {
                    const params = (tool.parameters || []).map(p => {
                        const required = (tool.required || []).includes(p.name);
                        const typeLabel = p.type ? `<span class="mcp-param-type">${this.escapeHtml(p.type)}</span>` : '';
                        const requiredLabel = required ? '<span class="mcp-param-required">*</span>' : '';
                        return `<span class="mcp-param">${this.escapeHtml(p.name)}${requiredLabel}${typeLabel}</span>`;
                    }).join('');

                    return `
                        <div class="mcp-tool-item">
                            <div class="mcp-tool-name">🔧 ${this.escapeHtml(tool.name)}</div>
                            <div class="mcp-tool-desc">${this.escapeHtml(tool.description || '')}</div>
                            ${params ? `<div class="mcp-tool-params">${params}</div>` : ''}
                        </div>`;
                }).join('');
            }

            toolsSection.innerHTML = `
                <div class="mcp-tools-result">
                    <div class="mcp-tools-header">
                        <span class="mcp-status-icon">✅</span>
                        <strong>已连接</strong> — ${tools.length} 个可用工具
                        <button class="btn btn-text btn-sm" data-app-action="close-mcp-tools" data-app-target="mcpTools-${this.escapeHtml(serverName)}" style="float:right">✕</button>
                    </div>
                    ${serverInfoHtml}
                    <div class="mcp-tools-list">${toolsHtml}</div>
                </div>`;

        } catch (error) {
            toolsSection.innerHTML = `
                <div class="mcp-tools-error">
                    <span class="mcp-status-icon">❌</span>
                    <strong>错误</strong>
                    <p>${this.escapeHtml(error.message)}</p>
                </div>`;
        }
};

GLaDOSConsole.prototype.deleteMcpServer = async function (serverName) {
        if (!await this.customConfirm(`确定要删除 MCP 服务器 "${serverName}" 吗？`, '删除 MCP 服务器', '删除', '取消')) return;

        try {
            const response = await this.authFetch(`/api/mcp/${encodeURIComponent(serverName)}`, {
                method: 'DELETE'
            });

            if (!response.ok) {
                const err = await response.json();
                this.showToast(err.error || '删除服务器失败', 'error');
                return;
            }
            this.loadMcpServers();
        } catch (error) {
            this.showToast('删除服务器失败：' + error.message, 'error');
        }
};
