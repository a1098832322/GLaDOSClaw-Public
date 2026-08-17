// GLaDOS Web Console - Plugin Management Module

/**
 * 加载插件管理页面。
 */
GLaDOSConsole.prototype.loadPluginsPage = async function () {
    try {
        const response = await this.authFetch('/api/plugins');
        if (!response.ok) throw new Error('Failed to fetch plugins');
        const data = await response.json();
        this.plugins = data.plugins || [];
        this.renderPluginsTable();

        // Node.js 环境检查
        this.showNodeWarning(data.nodeAvailable);

        const scanBtn = document.getElementById('scanPluginsBtn');
        if (scanBtn) {
            scanBtn.onclick = () => this.scanPlugins();
        }
    } catch (error) {
        console.error('Failed to load plugins:', error);
        const tbody = document.getElementById('pluginsTableBody');
        if (tbody) tbody.innerHTML = '<tr><td colspan="5" class="empty-state">加载失败</td></tr>';
    }
};

GLaDOSConsole.prototype.showNodeWarning = function (nodeAvailable) {
    const section = document.querySelector('#page-plugins .section');
    // 移除旧提示
    const old = document.getElementById('nodeWarning');
    if (old) old.remove();

    if (!nodeAvailable) {
        const banner = document.createElement('div');
        banner.id = 'nodeWarning';
        banner.style.cssText = 'background:rgba(245,158,11,0.1);border:1px solid rgba(245,158,11,0.4);border-radius:8px;padding:12px 16px;margin-bottom:16px;color:#b45309;font-size:14px;';
        banner.innerHTML = '<strong>⚠️ Node.js 未安装或不在 PATH 中</strong><br>' +
            '<span style="color:var(--text-secondary);">插件功能依赖 Node.js 运行 OpenClaw 插件。请安装 Node.js ≥ 22，并确保 <code>node</code> 命令可用。</span>';
        section.insertBefore(banner, section.firstChild);
    }
};

/**
 * 渲染插件表格。
 */
GLaDOSConsole.prototype.renderPluginsTable = function () {
    const tbody = document.getElementById('pluginsTableBody');
    if (!tbody) return;

    const plugins = this.plugins || [];

    if (plugins.length === 0) {
        tbody.innerHTML = '<tr><td colspan="5" class="empty-state">暂无插件，请将插件放入 workspace/plugins/ 目录后点击"扫描插件"</td></tr>';
        return;
    }

    tbody.innerHTML = plugins.map(p => {
        const stateClass = this.getPluginStateClass(p.state);
        const stateLabel = this.getPluginStateLabel(p.state);
        const typeLabel = p.type || 'utility';

        let actionHtml = '';
        if (p.active) {
            actionHtml = `<button class="btn-sm-toggle active" onclick="app.togglePlugin('${this.escapeJsString(p.id)}', false)">禁用</button>
                          <button class="btn-sm-toggle" onclick="app.reloadPlugin('${this.escapeJsString(p.id)}')">重载</button>`;
        } else if (p.state === 'error') {
            actionHtml = `<button class="btn-sm-toggle" onclick="app.togglePlugin('${this.escapeJsString(p.id)}', true)">启用</button>
                          <button class="btn-sm-toggle" onclick="app.reloadPlugin('${this.escapeJsString(p.id)}')">重试</button>`;
        } else {
            actionHtml = `<button class="btn-sm-toggle" onclick="app.togglePlugin('${this.escapeJsString(p.id)}', true)">启用</button>`;
        }

        return `
            <tr>
                <td>
                    <strong>${this.escapeHtml(p.name)}</strong>
                    ${p.bridged ? '<span class="badge-type" style="margin-left:6px;">Node.js</span>' : ''}
                    ${p.description ? '<br><small style="color:var(--text-secondary);">' + this.escapeHtml(p.description.substring(0, 80)) + '</small>' : ''}
                </td>
                <td class="col-version"><code>${this.escapeHtml(p.version)}</code></td>
                <td class="col-type"><span class="badge-type">${this.escapeHtml(typeLabel)}</span></td>
                <td class="col-status"><span class="badge-state ${stateClass}">${stateLabel}</span></td>
                <td>
                    <div class="plugin-actions">${actionHtml}</div>
                </td>
            </tr>`;
    }).join('');
};

/** 启用/禁用切换 */
GLaDOSConsole.prototype.togglePlugin = async function (id, enable) {
    try {
        const action = enable ? 'enable' : 'disable';
        const response = await this.authFetch(`/api/plugins/${encodeURIComponent(id)}/${action}`, { method: 'POST' });
        const result = await response.json();
        if (response.ok) {
            this.showToast(result.message || '操作成功', 'success');
            this.loadPluginsPage();
        } else {
            this.showToast(result.error || '操作失败', 'error');
        }
    } catch (error) {
        this.showToast('操作失败: ' + error.message, 'error');
    }
};

/** 重载插件 */
GLaDOSConsole.prototype.reloadPlugin = async function (id) {
    try {
        const response = await this.authFetch(`/api/plugins/${encodeURIComponent(id)}/reload`, { method: 'POST' });
        const result = await response.json();
        if (response.ok) {
            this.showToast(result.message || '重载成功', 'success');
            this.loadPluginsPage();
        } else {
            this.showToast(result.error || '重载失败', 'error');
        }
    } catch (error) {
        this.showToast('重载失败: ' + error.message, 'error');
    }
};

/** 重新扫描插件目录 */
GLaDOSConsole.prototype.scanPlugins = async function () {
    try {
        const response = await this.authFetch('/api/plugins/scan', { method: 'POST' });
        const result = await response.json();
        if (response.ok) {
            this.showToast(`扫描完成：发现 ${result.newCount} 个新插件`, 'success');
            this.loadPluginsPage();
        } else {
            this.showToast('扫描失败', 'error');
        }
    } catch (error) {
        this.showToast('扫描失败: ' + error.message, 'error');
    }
};

/** 状态到 CSS class 映射 */
GLaDOSConsole.prototype.getPluginStateClass = function (state) {
    switch (state) {
        case 'enabled': return 'badge-enabled';
        case 'disabled': return 'badge-disabled';
        case 'error': return 'badge-error';
        default: return 'badge-loaded';
    }
};

/** 状态到中文标签映射 */
GLaDOSConsole.prototype.getPluginStateLabel = function (state) {
    switch (state) {
        case 'enabled': return '已启用';
        case 'disabled': return '已禁用';
        case 'error': return '错误';
        case 'loaded': return '已加载';
        case 'validated': return '已校验';
        default: return '已发现';
    }
};
