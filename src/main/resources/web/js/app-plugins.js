// GLaDOS Web Console - Plugin Management Module

/**
 * 加载插件管理页面。
 */
GLaDOSConsole.prototype.loadPluginsPage = async function () {
    this.setPluginLoading('pluginsLoadingOverlay', true);
    try {
        const response = await this.guardedRequest('plugins:list', '/api/plugins', { timeoutMs: 20000 });
        if (!response) return;
        if (!response.ok) {
            const tbody = document.getElementById('pluginsTableBody');
            this.handleListLoadFailure(tbody, this.getHttpState(response), {
                colspan: 5,
                detail: await this.getResponseErrorMessage(response, '插件列表加载失败'),
                onRetry: () => this.loadPluginsPage()
            });
            return;
        }
        const data = await response.json();
        this.plugins = data.plugins || [];
        this.renderPluginsTable();
        this.markListDataLoaded(document.getElementById('pluginsTableBody'));

        // Node.js 环境检查
        this.showNodeWarning(data.nodeAvailable);

        const scanBtn = document.getElementById('scanPluginsBtn');
        if (scanBtn) {
            scanBtn.onclick = () => this.scanPlugins();
        }
    } catch (error) {
        if (GLaDOSConsole.isCancellation(error)) return;
        GLaDOSLogger.error('Failed to load plugins:', error);
        const tbody = document.getElementById('pluginsTableBody');
        this.handleListLoadFailure(tbody, 'error', { colspan: 5, detail: error.message, onRetry: () => this.loadPluginsPage() });
    } finally {
        // 本地列表渲染完成即收起本地遮罩，不被 ClawHub 市场的慢请求拖住。
        this.setPluginLoading('pluginsLoadingOverlay', false);
    }
    // ClawHub 市场独立加载：慢/失败只影响市场区块，不阻塞已加载的本地列表。
    try {
        await this.loadClawHubPluginMarket();
    } catch (error) {
        GLaDOSLogger.error('Failed to load ClawHub plugin market:', error);
    }
};

/**
 * 插件副作用操作锁（UX-01 / SAFE-03）。
 *
 * <p>同一插件的启用/禁用/重载/删除必须串行：并发发起的相反操作会让
 * “最后一次点击”与“后端最终状态”不一致。拿不到锁说明该插件已有操作在跑，
 * 直接忽略这次点击（不是排队——排队只会让用户以为操作被接受了）。</p>
 */
GLaDOSConsole.prototype.beginPluginOperation = function (id) {
    if (!this._pluginOps) this._pluginOps = new Set();
    if (this._pluginOps.has(id)) return false;
    this._pluginOps.add(id);
    this.setPluginRowBusy(id, true);
    return true;
};

GLaDOSConsole.prototype.endPluginOperation = function (id) {
    if (this._pluginOps) this._pluginOps.delete(id);
    this.setPluginRowBusy(id, false);
};

/** 操作期间把该行按钮置为忙碌且不可点，给出可见反馈而不只是拒绝点击。 */
GLaDOSConsole.prototype.setPluginRowBusy = function (id, busy) {
    document.querySelectorAll(`[data-plugin-row="${CSS.escape(id)}"] button`).forEach(button => {
        button.disabled = busy;
        if (busy) button.setAttribute('aria-busy', 'true');
        else button.removeAttribute('aria-busy');
    });
};

/**
 * 插件副作用请求的统一出口。
 *
 * <p>网络中断/超时时结果是“未知”，不是失败也不是成功：此时不显示成功提示，
 * 而是提示结果未知并立即重新查询，以服务端返回的真实状态为准。</p>
 *
 * @returns {Promise<{ok: boolean, result: object|null, unknown: boolean, conflict: boolean}>}
 */
GLaDOSConsole.prototype.runPluginOperation = async function (id, url, options, successFallback) {
    try {
        const response = await this.authFetch(url, options);
        const result = await response.json().catch(() => ({}));
        if (response.status === 409) {
            this.showToast(result.error || '该插件有操作正在进行，请稍后重试', 'warning');
            await this.loadPluginsPage();
            return { ok: false, result, unknown: false, conflict: true };
        }
        if (!response.ok) {
            this.showToast(result.error || successFallback.failure, 'error');
            return { ok: false, result, unknown: false, conflict: false };
        }
        this.showToast(result.message || successFallback.success, 'success');
        await this.loadPluginsPage();
        return { ok: true, result, unknown: false, conflict: false };
    } catch (error) {
        if (GLaDOSConsole.isCancellation(error)) {
            return { ok: false, result: null, unknown: false, conflict: false };
        }
        // 结果未知：不能宣称成功，也不能断言失败。查询真实状态后再说话。
        this.showToast('操作结果未知，正在重新查询插件状态', 'warning');
        try {
            await this.loadPluginsPage();
        } catch (_) { /* 查询本身失败时保留上面的“结果未知”提示 */ }
        return { ok: false, result: null, unknown: true, conflict: false };
    }
};

GLaDOSConsole.prototype.setPluginLoading = function (overlayId, loading, message) {
    const overlay = document.getElementById(overlayId);
    if (!overlay) return;
    if (message) {
        const text = overlay.querySelector('span:last-child');
        if (text) text.textContent = message;
    }
    overlay.hidden = !loading;
};

GLaDOSConsole.prototype.setPluginButtonLoading = function (button, loading, text) {
    if (!button) return;
    if (loading) {
        button.dataset.pluginOriginalHtml = button.innerHTML;
        button.disabled = true;
        button.classList.add('is-loading');
        button.innerHTML = `<span class="plugin-loading-spinner plugin-button-spinner" aria-hidden="true"></span><span>${text}</span>`;
    } else {
        button.disabled = false;
        button.classList.remove('is-loading');
        if (button.dataset.pluginOriginalHtml) {
            button.innerHTML = button.dataset.pluginOriginalHtml;
            delete button.dataset.pluginOriginalHtml;
        }
    }
};

GLaDOSConsole.prototype.loadClawHubPluginMarket = async function () {
    const section = document.getElementById('clawHubPluginMarket');
    if (!section) return;
    let source = 'custom';
    try {
        const response = await this.authFetch('/api/skill-marketplace/config', { timeoutMs: 15000 });
        const config = await response.json();
        source = config.source === 'clawhub' ? 'clawhub' : 'custom';
    } catch (error) {
        GLaDOSLogger.warn('Failed to load marketplace source:', error);
    }
    section.hidden = source !== 'clawhub';
    if (source !== 'clawhub') return;

    let searchTimer;
    // loadPageHTML also triggers loadPageData. Keep one sequence on the
    // console instance so an older page load cannot overwrite a newer search.
    this.pluginMarketplaceRequestSequence = (this.pluginMarketplaceRequestSequence || 0) + 1;
    const load = async () => {
        const requestId = ++this.pluginMarketplaceRequestSequence;
        const tbody = document.getElementById('clawHubPluginsTableBody');
        // 已有数据时遮罩不再覆盖已加载内容：搜索/刷新保留旧列表直到新结果到达，
        // 只有首次加载（尚无数据）才显示整块遮罩，避免“数据已显示仍被罩住”。
        const hasData = tbody?.dataset.dataLoaded === 'true';
        this.setPluginLoading('clawHubPluginsLoadingOverlay', !hasData, '正在加载 ClawHub 插件…');
        const query = document.getElementById('clawHubPluginSearch')?.value?.trim() || '';
        if (!hasData) this.renderTableState(tbody, 'loading', 4);
        try {
            const response = await this.authFetch('/api/plugins/marketplace' +
                (query ? '?q=' + encodeURIComponent(query) : ''), { timeoutMs: 20000 });
            const items = await response.json();
            if (requestId !== this.pluginMarketplaceRequestSequence) return;
            if (!response.ok) {
                this.handleListLoadFailure(tbody, this.getHttpState(response), { colspan: 4, detail: await this.getResponseErrorMessage(response, 'ClawHub 插件市场加载失败'), onRetry: () => load() });
                return;
            }
            // Backend also filters results, but keep a client-side guard for
            // stale/legacy registry responses that ignore q/search entirely.
            const normalizedQuery = query.toLocaleLowerCase();
            const filteredItems = (Array.isArray(items) ? items : []).filter(item => {
                if (!normalizedQuery) return true;
                const fields = [item.id, item.name, item.description, item.author]
                    .concat(Array.isArray(item.tags) ? item.tags : []);
                return fields.some(value => String(value || '').toLocaleLowerCase().includes(normalizedQuery));
            });
            if (!filteredItems.length) {
                this.markListDataLoaded(tbody);
                this.renderTableState(tbody, 'filtered', 4, {
                    filteredDetail: query ? '没有符合当前搜索关键词的插件。' : '当前市场没有可显示的插件。',
                    onClearFilter: query ? () => {
                        const input = document.getElementById('clawHubPluginSearch');
                        if (input) input.value = '';
                        load();
                    } : undefined
                });
                return;
            }
            tbody.innerHTML = filteredItems.map(item => `
                <tr>
                  <td><strong>${this.escapeHtml(item.name || item.id)}</strong>${item.description ? '<br><small>' + this.escapeHtml(item.description.substring(0, 80)) + '</small>' : ''}${item.installed && item.localName && item.localName !== item.name ? '<br><small>本地：' + this.escapeHtml(item.localName) + '</small>' : ''}</td>
                  <td><code>${this.escapeHtml(item.version || '')}</code>${item.installed ? '<br><small class="plugin-local-version">本地：' + this.escapeHtml(item.localVersion || '未知') + '</small>' : ''}</td>
                  <td>${this.escapeHtml(item.author || '社区')}</td>
                  <td class="plugin-market-action-column"><div class="plugin-actions plugin-market-actions">${item.installed
                      ? (item.localVersion === item.version
                          ? '<span class="badge-state badge-enabled">已安装</span>'
                          : '<span class="badge-state badge-warning">本地版本不同</span>')
                      : (item.external
                          ? '<button class="btn-sm-toggle plugin-market-install" disabled title="该插件由第三方来源 ' + this.escapeHtml(item.source || '') + ' 托管，当前市场不提供打包下载，暂不支持安装">外部来源</button>'
                          : '<button class="btn-sm-toggle plugin-market-install" ' + this.actionAttributes('installClawHubPlugin', [item.id]) + '>安装</button>')}</div></td>
                </tr>`).join('');
            this.markListDataLoaded(tbody);
        } catch (error) {
            this.handleListLoadFailure(tbody, 'error', { colspan: 4, detail: error.message || 'ClawHub 插件市场加载失败', onRetry: () => load() });
            throw error;
        } finally {
            if (requestId === this.pluginMarketplaceRequestSequence) {
                this.setPluginLoading('clawHubPluginsLoadingOverlay', false);
            }
        }
    };
    const refresh = document.getElementById('refreshClawHubPluginsBtn');
    if (refresh) refresh.onclick = async () => {
        this.setPluginButtonLoading(refresh, true, '刷新中…');
        try {
            await load();
        } catch (error) {
            this.showToast(error.message, 'error');
        } finally {
            this.setPluginButtonLoading(refresh, false);
        }
    };
    const search = document.getElementById('clawHubPluginSearch');
    if (search) {
        search.onkeydown = event => {
            if (event.key === 'Enter') {
                clearTimeout(searchTimer);
                event.preventDefault();
                load().catch(error => this.showToast(error.message, 'error'));
            }
        };
        search.oninput = () => {
            clearTimeout(searchTimer);
            searchTimer = setTimeout(() => {
                load().catch(error => this.showToast(error.message, 'error'));
            }, 300);
        };
    }
    await load();
};

GLaDOSConsole.prototype.installClawHubPlugin = async function (id) {
    if (!await this.customConfirm('确定要安装插件 "' + id + '" 吗？插件安装后不会自动启用。', '安装插件', '安装', '取消')) return;
    this.pluginMarketplacePendingActions = this.pluginMarketplacePendingActions || new Set();
    if (this.pluginMarketplacePendingActions.has(id)) return;
    this.pluginMarketplacePendingActions.add(id);
    this.setClawHubInstallProgress(true, 0, '准备安装插件…');
    try {
        const response = await this.authFetch('/api/plugins/marketplace/install-stream/' + encodeURIComponent(id), { method: 'POST' });
        if (!response.ok) throw new Error(`安装请求失败（HTTP ${response.status}）`);
        if (!response.body) throw new Error('安装服务未返回进度流');
        const reader = response.body.getReader();
        const decoder = new TextDecoder();
        let buffer = '';
        let completed = false;
        const consume = (line) => {
            if (!line.startsWith('data: ')) return;
            const data = line.slice(6);
            if (data === '[DONE]') return;
            let event;
            try { event = JSON.parse(data); } catch (error) { return; }
            if (event.type === 'error') throw new Error(event.message || '安装失败');
            if (event.type === 'progress' || event.type === 'complete') {
                this.setClawHubInstallProgress(true, event.progress || 0, event.message || '正在安装插件…');
            }
            if (event.type === 'complete') completed = true;
        };
        while (true) {
            const { done, value } = await reader.read();
            if (done) break;
            buffer += decoder.decode(value, { stream: true });
            const lines = buffer.split('\n');
            buffer = lines.pop() || '';
            lines.forEach(consume);
        }
        if (!completed) throw new Error('安装进度流未正常结束');
        this.showToast('插件安装成功，请在插件列表中启用', 'success');
        await this.loadPluginsPage();
    } catch (error) {
        this.showToast('插件安装失败：' + error.message, 'error');
    } finally {
        this.pluginMarketplacePendingActions.delete(id);
        this.setClawHubInstallProgress(false, 0, '');
    }
};

GLaDOSConsole.prototype.setClawHubInstallProgress = function (visible, progress, message) {
    const panel = document.getElementById('clawHubPluginInstallProgress');
    if (!panel) return;
    panel.hidden = !visible;
    const text = document.getElementById('clawHubPluginInstallProgressText');
    const fill = document.getElementById('clawHubPluginInstallProgressFill');
    if (text) text.textContent = message || '';
    if (fill) fill.style.width = `${Math.max(0, Math.min(100, progress || 0))}%`;
    panel.setAttribute('aria-valuenow', String(Math.max(0, Math.min(100, progress || 0))));
};

GLaDOSConsole.prototype.showNodeWarning = function (nodeAvailable) {
    const section = document.querySelector('#page-plugins .plugin-local-section');
    // 移除旧提示
    const old = document.getElementById('nodeWarning');
    if (old) old.remove();

    if (!nodeAvailable) {
        const banner = document.createElement('div');
        banner.id = 'nodeWarning';
        banner.className = 'plugin-node-warning';
        banner.innerHTML = '<span class="plugin-warning-icon" aria-hidden="true">!</span><div><strong>Node.js 未安装或不在 PATH 中</strong>' +
            '<span>插件功能依赖 Node.js 运行 OpenClaw 插件。请安装 Node.js ≥ 22，并确保 <code>node</code> 命令可用。</span></div>';
        if (section) section.insertBefore(banner, section.firstChild);
    }
};

/**
 * 渲染插件表格。
 */
GLaDOSConsole.prototype.renderPluginsTable = function () {
    const tbody = document.getElementById('pluginsTableBody');
    if (!tbody) return;

    const plugins = this.plugins || [];
    const totalEl = document.getElementById('pluginTotalCount');
    const enabledEl = document.getElementById('pluginEnabledCount');
    if (totalEl) totalEl.textContent = plugins.length;
    if (enabledEl) enabledEl.textContent = plugins.filter(plugin => plugin.active).length;

    if (plugins.length === 0) {
        this.renderTableState(tbody, 'empty', 5, {
            emptyTitle: '暂无本地插件',
            emptyDetail: '将插件放入 workspace/plugins/ 目录后点击“扫描插件”。'
        });
        return;
    }

    tbody.innerHTML = plugins.map(p => {
        const stateClass = this.getPluginStateClass(p.state);
        const stateLabel = this.getPluginStateLabel(p.state);
        const typeLabel = p.type || 'utility';

        let actionHtml = '';
        if (p.active) {
            actionHtml = `<button class="btn-sm-toggle active" ${this.actionAttributes('togglePlugin', [p.id, false])}>禁用</button>
                          <button class="btn-sm-toggle" ${this.actionAttributes('reloadPlugin', [p.id])}>重载</button>`;
        } else if (p.state === 'error') {
            actionHtml = `<button class="btn-sm-toggle" ${this.actionAttributes('togglePlugin', [p.id, true])}>启用</button>
                          <button class="btn-sm-toggle" ${this.actionAttributes('reloadPlugin', [p.id])}>重试</button>`;
        } else {
            actionHtml = `<button class="btn-sm-toggle" ${this.actionAttributes('togglePlugin', [p.id, true])}>启用</button>`;
        }
        actionHtml += `
                          <button class="btn-sm-toggle btn-danger" ${this.actionAttributes('deleteLocalPlugin', [p.id])}>删除</button>`;

        return `
            <tr data-plugin-row="${this.escapeHtml(p.id)}">
                <td>
                    <strong>${this.escapeHtml(p.name)}</strong>
                    ${p.bridged ? '<span class="badge-type plugin-runtime-badge">Node.js</span>' : ''}
                    ${p.description ? '<br><small>' + this.escapeHtml(p.description.substring(0, 80)) + '</small>' : ''}
                    ${p.error ? '<br><small class="plugin-error-detail">' + this.escapeHtml(p.error.substring(0, 180)) + '</small>' : ''}
                </td>
                <td><code>${this.escapeHtml(p.version)}</code></td>
                <td class="plugin-type-column"><span class="badge-type">${this.escapeHtml(typeLabel)}</span></td>
                <td class="plugin-status-column"><span class="badge-state ${stateClass}">${stateLabel}</span></td>
                <td class="plugin-action-column">
                    <div class="plugin-actions">${actionHtml}</div>
                </td>
            </tr>`;
    }).join('');
    // 渲染完成后恢复仍被持有操作锁的行（渲染会重建按钮，忙碌态必须重新施加）。
    if (this._pluginOps) {
        this._pluginOps.forEach(id => this.setPluginRowBusy(id, true));
    }
};

/** 启用/禁用切换 */
GLaDOSConsole.prototype.togglePlugin = async function (id, enable) {
    if (!this.beginPluginOperation(id)) return;
    try {
        const action = enable ? 'enable' : 'disable';
        await this.runPluginOperation(id, `/api/plugins/${encodeURIComponent(id)}/${action}`,
            { method: 'PUT' },
            { success: '操作成功', failure: '操作失败' });
    } finally {
        this.endPluginOperation(id);
    }
};

/** 重载插件 */
GLaDOSConsole.prototype.reloadPlugin = async function (id) {
    if (!this.beginPluginOperation(id)) return;
    try {
        await this.runPluginOperation(id, `/api/plugins/${encodeURIComponent(id)}/reload`,
            { method: 'POST' },
            { success: '重载成功', failure: '重载失败' });
    } finally {
        this.endPluginOperation(id);
    }
};

/** 删除本地插件目录及其依赖。 */
GLaDOSConsole.prototype.deleteLocalPlugin = async function (id) {
    if (!this.beginPluginOperation(id)) return;
    try {
        const plugin = (this.plugins || []).find(item => item.id === id);
        const name = plugin && plugin.name ? plugin.name : id;
        const confirmed = await this.customConfirm(
            `确定要删除本地插件“${name}”吗？这将停止插件并删除整个插件目录（包括 node_modules），操作不可恢复。`,
            '删除本地插件', '删除', '取消'
        );
        if (!confirmed) return;
        await this.runPluginOperation(id, `/api/plugins/${encodeURIComponent(id)}`,
            { method: 'DELETE' },
            { success: '插件已删除', failure: '删除插件失败' });
    } finally {
        this.endPluginOperation(id);
    }
};

/** 重新扫描插件目录 */
GLaDOSConsole.prototype.scanPlugins = async function () {
    const scanBtn = document.getElementById('scanPluginsBtn');
    this.setPluginButtonLoading(scanBtn, true, '扫描中…');
    try {
        const response = await this.authFetch('/api/plugins/scan', { method: 'POST' });
        const result = await response.json();
        if (response.ok) {
            this.showToast(`扫描完成：发现 ${result.newCount} 个新插件`, 'success');
            await this.loadPluginsPage();
        } else {
            this.showToast('扫描失败', 'error');
        }
    } catch (error) {
        this.showToast('扫描失败: ' + error.message, 'error');
    } finally {
        this.setPluginButtonLoading(scanBtn, false);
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
