// GLaDOS Web Console - Web Tools Module
// 2.6.x 网络工具外部 API 接入 + AI 自动集成（§9 / §10.4 / §14）。
//
// 约定：
// - partial 每次导航都会重新注入，所有元素级绑定都在 loadWebToolsPage 里重挂。
// - 页面内确认框/向导均为页面级 DOM，不复用全局单例 #modal（会抹掉其他表单）。
// - 动态文本一律经 this.escapeHtml / webToolsText 转义。

GLaDOSConsole.WT_CATEGORY_LABELS = Object.freeze({
    SEARCH: '搜索',
    FETCH: '抓取',
    IMAGE: '生图',
    VIDEO: '视频'
});

GLaDOSConsole.WT_PROVENANCE_LABELS = Object.freeze({
    AI_ANALYZED: 'AI 分析',
    MANUAL: '手动配置',
    BUILTIN: '内置'
});

GLaDOSConsole.prototype.loadWebToolsPage = async function () {
    this._wtState = null;
    this._wtPendingDeleteId = null;
    this.discardWebToolsPrivateConfirm();
    this.resetWebToolsWizard();
    this.bindWebToolsStaticControls();
    await this.loadWebToolsState();
};

/** 转义任意值，避免 undefined/数字在模板里渲染成意外文本。 */
GLaDOSConsole.prototype.webToolsText = function (value) {
    if (value === null || value === undefined) return '';
    return this.escapeHtml(String(value));
};

GLaDOSConsole.prototype.webToolsDomKey = function (name) {
    return String(name || '').replace(/[^A-Za-z0-9_-]/g, '_');
};

GLaDOSConsole.prototype.webToolsCategoryLabel = function (category) {
    return GLaDOSConsole.WT_CATEGORY_LABELS[String(category || '').toUpperCase()] || String(category || '');
};

GLaDOSConsole.prototype.webToolsProviderInfo = function (kind, id) {
    return this.webToolsProviders(kind).find(provider => provider && provider.id === id) || null;
};

GLaDOSConsole.prototype.webToolsProviders = function (kind) {
    const state = this._wtState || {};
    const providers = state.providers && state.providers[kind];
    return Array.isArray(providers) ? providers.filter(provider => provider && provider.id) : [];
};

GLaDOSConsole.prototype.webToolsProviderOptions = function (kind, currentId) {
    const list = this.webToolsProviders(kind).slice();
    if (currentId && !list.some(provider => provider.id === currentId)) {
        list.unshift({ id: currentId, displayName: currentId });
    }
    if (!list.length) {
        list.push(kind === 'fetch'
            ? { id: 'builtin', displayName: '内置（本地抓取）' }
            : { id: 'none', displayName: '无（关闭搜索）' });
    }
    return list;
};

// ==================== 状态加载与整页渲染 ====================

GLaDOSConsole.prototype.loadWebToolsState = async function () {
    try {
        const response = await this.guardedRequest('web-tools:state', '/api/web-tools');
        if (!response) return null;
        if (!response.ok) {
            const message = await this.readApiError(response, '加载网络工具配置失败');
            this.showToast('加载失败：' + message, 'error');
            this.renderWebToolsLoadFailure(message);
            return null;
        }
        const data = await response.json();
        this.applyWebToolsState(data && typeof data === 'object' ? data : {});
        return data;
    } catch (error) {
        GLaDOSLogger.error('Failed to load web tools state:', error);
        this.showToast('加载失败：' + (error.message || '请稍后重试'), 'error');
        this.renderWebToolsLoadFailure(error.message || '请稍后重试');
        return null;
    }
};

GLaDOSConsole.prototype.renderWebToolsLoadFailure = function (detail) {
    const badge = document.getElementById('wtSearchStatusBadge');
    if (badge) {
        badge.textContent = '不可用';
        badge.className = 'badge wt-status-badge is-unavailable';
        badge.title = detail || '';
    }
    const fetchBadge = document.getElementById('wtFetchStatusBadge');
    if (fetchBadge) {
        fetchBadge.textContent = '不可用';
        fetchBadge.className = 'badge wt-status-badge is-unavailable';
        fetchBadge.title = detail || '';
    }
};

GLaDOSConsole.prototype.applyWebToolsState = function (state) {
    this._wtState = state || {};
    this.applyWebToolsAnalysisAvailability();
    this.renderWebToolsConfig('search');
    this.renderWebToolsConfig('fetch');
    this.renderWebToolsIntegrations();
    this.renderWebToolsPrivateNetwork();
    this.renderWebToolsGlobalWarnings();
};

GLaDOSConsole.prototype.renderWebToolsGlobalWarnings = function () {
    const target = document.getElementById('wtGlobalWarnings');
    if (!target) return;
    const warnings = (this._wtState && Array.isArray(this._wtState.warnings)) ? this._wtState.warnings : [];
    if (!warnings.length) {
        target.hidden = true;
        target.textContent = '';
        return;
    }
    target.hidden = false;
    target.innerHTML = warnings.map(warning =>
        `<span class="wt-warning-line">⚠ ${this.webToolsText(warning)}</span>`).join('');
};

// ==================== 搜索 / 抓取配置卡 ====================

GLaDOSConsole.prototype.renderWebToolsConfig = function (kind) {
    const isSearch = kind === 'search';
    const state = this._wtState || {};
    const config = (isSearch ? state.search : state.fetch) || {};
    const select = document.getElementById(isSearch ? 'wtSearchProvider' : 'wtFetchProvider');
    if (select) {
        const currentId = config.provider || config.effectiveProvider || '';
        const options = this.webToolsProviderOptions(kind, currentId);
        select.innerHTML = options.map(provider =>
            `<option value="${this.webToolsText(provider.id)}">${this.webToolsText(provider.displayName || provider.id)}</option>`).join('');
        select.value = currentId || (options[0] && options[0].id) || '';
        const info = this.webToolsProviderInfo(kind, select.value);
        this.renderWebToolsFields(kind, info);
        this.renderWebToolsCapabilityHints(kind, info, select.value);
        if (!isSearch) this.updateWebToolsFetchWarning(select.value);
    }

    this.renderWebToolsStatus(kind, config);

    if (isSearch) {
        const maxInput = document.getElementById('wtSearchMaxResults');
        if (maxInput) {
            const info = this.webToolsProviderInfo(kind, config.provider || config.effectiveProvider || '');
            const fallback = (info && info.defaultCount) || 5;
            maxInput.value = String(config.maxResults || fallback);
        }
    } else {
        const allow = document.getElementById('wtFetchAllowPublic');
        if (allow) allow.checked = config.allowOnlyPublicUrls !== false;
    }
};

GLaDOSConsole.prototype.renderWebToolsStatus = function (kind, config) {
    const isSearch = kind === 'search';
    const badge = document.getElementById((isSearch ? 'wtSearchStatusBadge' : 'wtFetchStatusBadge'));
    const errorEl = document.getElementById(isSearch ? 'wtSearchStatusError' : 'wtFetchStatusError');
    const available = !!(config && config.available);
    if (badge) {
        badge.textContent = available ? '可用' : '不可用';
        badge.className = 'badge wt-status-badge ' + (available ? 'is-available' : 'is-unavailable');
        badge.title = (config && config.error) || '';
    }
    if (errorEl) {
        const error = (config && config.error) || '';
        errorEl.textContent = error;
        errorEl.hidden = !error;
    }
};

GLaDOSConsole.prototype.renderWebToolsFields = function (kind, info) {
    const isSearch = kind === 'search';
    const container = document.getElementById(isSearch ? 'wtSearchFields' : 'wtFetchFields');
    if (!container) return;
    const inputPrefix = isSearch ? 'wtSearchSecret_' : 'wtFetchSecret_';
    const fields = (info && Array.isArray(info.secretFields))
        ? info.secretFields.filter(field => field && field.name)
        : [];
    if (!fields.length) {
        container.innerHTML = '';
        return;
    }
    container.innerHTML = fields.map(field => {
        const id = inputPrefix + this.webToolsDomKey(field.name);
        const placeholder = field.configured ? '已配置，留空保持不变' : '留空保持不变';
        const stateText = field.configured ? '已配置' : '未配置';
        return `
            <div class="form-group" data-wt-secret="${this.webToolsText(field.name)}">
                <label for="${id}">${this.webToolsText(field.label || field.name)}</label>
                <div class="wt-secret-row">
                    <input type="password" class="form-control" id="${id}" autocomplete="new-password"
                           placeholder="${this.webToolsText(placeholder)}" />
                    <button type="button" class="btn btn-secondary btn-sm wt-secret-toggle"
                            data-wt-secret-toggle="${id}"
                            aria-label="显示或隐藏${this.webToolsText(field.label || field.name)}">👁</button>
                </div>
                <span class="form-hint">${this.webToolsText(stateText)}</span>
            </div>`;
    }).join('');
    container.querySelectorAll('[data-wt-secret-toggle]').forEach(button => {
        button.onclick = () => {
            const input = document.getElementById(button.dataset.wtSecretToggle);
            if (!input) return;
            input.type = input.type === 'password' ? 'text' : 'password';
        };
    });
};

GLaDOSConsole.prototype.collectWebToolsSecrets = function (kind) {
    const isSearch = kind === 'search';
    const container = document.getElementById(isSearch ? 'wtSearchFields' : 'wtFetchFields');
    const secrets = {};
    if (!container) return secrets;
    container.querySelectorAll('[data-wt-secret]').forEach(group => {
        const name = group.dataset.wtSecret;
        const input = group.querySelector('input');
        if (!name || !input) return;
        const value = input.value.trim();
        if (value) secrets[name] = value;
    });
    return secrets;
};

GLaDOSConsole.prototype.renderWebToolsCapabilityHints = function (kind, info, providerId) {
    const isSearch = kind === 'search';
    const container = document.getElementById(isSearch ? 'wtSearchCapabilityHints' : 'wtFetchCapabilityHints');
    if (!container) return;
    const hints = [];
    if (providerId === 'none') {
        container.innerHTML = '<span class="wt-capability-hint">· 对话中的网络搜索工具将被关闭。</span>';
        return;
    }
    const caps = (info && info.capabilities) || {};
    if (isSearch) {
        if (caps.supportsContent) hints.push('支持返回网页正文');
        else if (info) hints.push('不返回网页正文');
        if (caps.supportsDate) hints.push('支持日期筛选');
        if (typeof caps.maxCount === 'number') hints.push(`单次最多返回 ${caps.maxCount} 条`);
        const syntax = caps.querySyntax;
        if (syntax && syntax.mode) {
            if (syntax.mode === 'PASS_THROUGH') hints.push('搜索语法原样透传给该服务');
            else if (syntax.mode === 'STRUCTURED') hints.push('搜索语法会转换为结构化参数');
            else if (syntax.mode === 'NONE') hints.push('该服务不支持搜索语法');
            (Array.isArray(syntax.operators) ? syntax.operators : []).forEach(operator => {
                if (!operator) return;
                const usage = operator.usage || operator.op || '';
                const desc = operator.desc ? ` — ${operator.desc}` : '';
                hints.push(`语法 ${usage}${desc}`);
            });
        }
    } else {
        if (caps.supportsContent) hints.push('该服务可返回网页正文');
        if (typeof caps.maxCount === 'number') hints.push(`单次最多返回 ${caps.maxCount} 条`);
    }
    container.innerHTML = hints.map(hint =>
        `<span class="wt-capability-hint">· ${this.webToolsText(hint)}</span>`).join('');
};

GLaDOSConsole.prototype.updateWebToolsFetchWarning = function (providerId) {
    const warning = document.getElementById('wtFetchThirdPartyWarning');
    if (!warning) return;
    warning.hidden = providerId === 'builtin';
};

GLaDOSConsole.prototype.onWebToolsProviderChange = function (kind) {
    const isSearch = kind === 'search';
    const select = document.getElementById(isSearch ? 'wtSearchProvider' : 'wtFetchProvider');
    if (!select) return;
    const info = this.webToolsProviderInfo(kind, select.value);
    this.renderWebToolsFields(kind, info);
    this.renderWebToolsCapabilityHints(kind, info, select.value);
    if (!isSearch) this.updateWebToolsFetchWarning(select.value);
    const result = document.getElementById(isSearch ? 'wtSearchTestResult' : 'wtFetchTestResult');
    if (result) {
        result.textContent = '';
        result.className = 'form-hint wt-result';
    }
};

GLaDOSConsole.prototype.saveWebToolsSearch = async function () {
    const select = document.getElementById('wtSearchProvider');
    const maxInput = document.getElementById('wtSearchMaxResults');
    const result = document.getElementById('wtSearchTestResult');
    const button = document.getElementById('wtSearchSaveBtn');
    const provider = select ? select.value : '';
    const parsed = parseInt(maxInput ? maxInput.value : '5', 10);
    const maxResults = Number.isFinite(parsed) ? Math.min(50, Math.max(1, parsed)) : 5;
    const body = {
        provider,
        maxResults,
        secrets: this.collectWebToolsSecrets('search'),
        clearApiKey: false
    };
    if (button) { button.disabled = true; button.textContent = '保存中…'; }
    try {
        const response = await this.authFetch('/api/web-tools/search', {
            method: 'PUT',
            headers: { 'Content-Type': 'application/json' },
            body: JSON.stringify(body)
        });
        if (!response.ok) {
            const message = await this.readApiError(response, '保存失败');
            this.showToast('保存失败：' + message, 'error');
            this.setWebToolsResult(result, message, false);
            return false;
        }
        const data = await response.json().catch(() => ({}));
        await this.applyWebToolsMutationResult(data);
        this.showToast('搜索配置已保存', 'success');
        this.setWebToolsResult(result, '已保存', true);
        return true;
    } catch (error) {
        GLaDOSLogger.error('Failed to save web search config:', error);
        this.showToast('保存失败：' + (error.message || '请稍后重试'), 'error');
        this.setWebToolsResult(result, error.message || '保存失败', false);
        return false;
    } finally {
        if (button) { button.disabled = false; button.textContent = '保存'; }
    }
};

GLaDOSConsole.prototype.saveWebToolsFetch = async function () {
    const select = document.getElementById('wtFetchProvider');
    const allow = document.getElementById('wtFetchAllowPublic');
    const result = document.getElementById('wtFetchTestResult');
    const button = document.getElementById('wtFetchSaveBtn');
    const body = {
        provider: select ? select.value : '',
        allowOnlyPublicUrls: allow ? !!allow.checked : true,
        secrets: this.collectWebToolsSecrets('fetch')
    };
    if (button) { button.disabled = true; button.textContent = '保存中…'; }
    try {
        const response = await this.authFetch('/api/web-tools/fetch', {
            method: 'PUT',
            headers: { 'Content-Type': 'application/json' },
            body: JSON.stringify(body)
        });
        if (!response.ok) {
            const message = await this.readApiError(response, '保存失败');
            this.showToast('保存失败：' + message, 'error');
            this.setWebToolsResult(result, message, false);
            return false;
        }
        const data = await response.json().catch(() => ({}));
        await this.applyWebToolsMutationResult(data);
        this.showToast('抓取配置已保存', 'success');
        this.setWebToolsResult(result, '已保存', true);
        return true;
    } catch (error) {
        GLaDOSLogger.error('Failed to save web fetch config:', error);
        this.showToast('保存失败：' + (error.message || '请稍后重试'), 'error');
        this.setWebToolsResult(result, error.message || '保存失败', false);
        return false;
    } finally {
        if (button) { button.disabled = false; button.textContent = '保存'; }
    }
};

/** PUT 的响应就是 GET state（另带 ok），能直接复用时就地刷新；否则回退重新拉取。 */
GLaDOSConsole.prototype.applyWebToolsMutationResult = async function (data) {
    if (data && (data.search || data.fetch || data.providers)) {
        this.applyWebToolsState(data);
        return;
    }
    await this.loadWebToolsState();
};

GLaDOSConsole.prototype.setWebToolsResult = function (target, message, success) {
    if (!target) return;
    target.textContent = message || '';
    target.className = 'form-hint wt-result ' + (success ? 'is-success' : 'is-error');
};

// ==================== 连接测试（含内网确认） ====================

GLaDOSConsole.prototype.testWebToolsSearch = async function () {
    const select = document.getElementById('wtSearchProvider');
    const queryInput = document.getElementById('wtSearchTestQuery');
    const maxInput = document.getElementById('wtSearchMaxResults');
    const result = document.getElementById('wtSearchTestResult');
    const button = document.getElementById('wtSearchTestBtn');
    const parsed = parseInt(maxInput ? maxInput.value : '5', 10);
    const count = Number.isFinite(parsed) ? Math.min(50, Math.max(1, parsed)) : 5;
    const body = {
        category: 'SEARCH',
        provider: select ? select.value : '',
        args: {
            query: (queryInput && queryInput.value.trim()) || 'GLaDOS',
            count
        },
        secrets: this.collectWebToolsSecrets('search')
    };
    if (button) { button.disabled = true; button.textContent = '测试中…'; }
    this.setWebToolsResult(result, '正在测试…', true);
    try {
        const response = await this.webToolsSendWithPrivateConfirmation(confirmation =>
            this.authFetch('/api/web-tools/test', {
                method: 'POST',
                headers: { 'Content-Type': 'application/json' },
                body: JSON.stringify(confirmation ? { ...body, privateConfirmation: confirmation } : body)
            }));
        if (!response) {
            this.setWebToolsResult(result, '已取消内网确认', false);
            return false;
        }
        if (!response.ok) {
            const message = await this.readApiError(response, '测试失败');
            this.setWebToolsResult(result, '✗ ' + message, false);
            return false;
        }
        const data = await response.json().catch(() => ({}));
        if (data.ok) {
            const countText = Number.isFinite(data.count) ? data.count : (Array.isArray(data.results) ? data.results.length : 0);
            this.setWebToolsResult(result, `✓ 可用 · 返回 ${countText} 条结果`, true);
            return true;
        }
        this.setWebToolsResult(result, '✗ ' + (data.error || '测试失败'), false);
        return false;
    } catch (error) {
        GLaDOSLogger.error('Failed to test web search provider:', error);
        this.setWebToolsResult(result, '✗ ' + (error.message || '请稍后重试'), false);
        return false;
    } finally {
        if (button) { button.disabled = false; button.textContent = '测试连接'; }
    }
};

GLaDOSConsole.prototype.testWebToolsFetch = async function () {
    const select = document.getElementById('wtFetchProvider');
    const urlInput = document.getElementById('wtFetchTestUrl');
    const result = document.getElementById('wtFetchTestResult');
    const button = document.getElementById('wtFetchTestBtn');
    const body = {
        category: 'FETCH',
        provider: select ? select.value : '',
        args: { url: (urlInput && urlInput.value.trim()) || 'https://example.com' },
        secrets: this.collectWebToolsSecrets('fetch')
    };
    if (button) { button.disabled = true; button.textContent = '测试中…'; }
    this.setWebToolsResult(result, '正在测试…', true);
    try {
        const response = await this.webToolsSendWithPrivateConfirmation(confirmation =>
            this.authFetch('/api/web-tools/test', {
                method: 'POST',
                headers: { 'Content-Type': 'application/json' },
                body: JSON.stringify(confirmation ? { ...body, privateConfirmation: confirmation } : body)
            }));
        if (!response) {
            this.setWebToolsResult(result, '已取消内网确认', false);
            return false;
        }
        if (!response.ok) {
            const message = await this.readApiError(response, '测试失败');
            this.setWebToolsResult(result, '✗ ' + message, false);
            return false;
        }
        const data = await response.json().catch(() => ({}));
        if (data.ok) {
            const length = Number.isFinite(data.length) ? `${data.length} 字符` : '内容已获取';
            const truncated = data.truncated ? ' · 已截断' : '';
            this.setWebToolsResult(result, `✓ 抓取成功 · HTTP ${data.status || 200} · ${length}${truncated}`, true);
            return true;
        }
        this.setWebToolsResult(result, '✗ ' + (data.error || '测试失败'), false);
        return false;
    } catch (error) {
        GLaDOSLogger.error('Failed to test web fetch provider:', error);
        this.setWebToolsResult(result, '✗ ' + (error.message || '请稍后重试'), false);
        return false;
    } finally {
        if (button) { button.disabled = false; button.textContent = '测试连接'; }
    }
};

/**
 * 通用内网确认重试：先发原请求；若返回 409 且要求内网确认，则弹页面级确认框，
 * 用户选择后带上 privateConfirmation 重发。返回 null 表示用户取消。
 */
GLaDOSConsole.prototype.webToolsSendWithPrivateConfirmation = async function (send) {
    const response = await send(null);
    if (!response || response.status !== 409) return response;
    let data = null;
    try {
        data = await response.clone().json();
    } catch (_) {
        data = null;
    }
    if (!data || !data.requiresPrivateConfirmation) return response;
    const choice = await this.showWebToolsPrivateConfirm(data);
    if (!choice) return null;
    return send(choice);
};

// ==================== 已接入接口 ====================

GLaDOSConsole.prototype.renderWebToolsIntegrations = function () {
    const container = document.getElementById('wtIntegrationsList');
    if (!container) return;
    const integrations = (this._wtState && Array.isArray(this._wtState.integrations))
        ? this._wtState.integrations.filter(item => item && item.id)
        : [];
    const count = document.getElementById('wtIntegrationsCount');
    if (count) count.textContent = integrations.length ? `${integrations.length} 个` : '';

    if (!integrations.length) {
        this.renderDataState(container, 'empty', {
            emptyTitle: '还没有接入外部接口',
            emptyDetail: '点击上方「AI 自动接入新接口」，粘贴接口文档即可生成可审核的接入配置。'
        });
        return;
    }

    container.innerHTML = integrations.map(integration => this.renderWebToolsIntegrationCard(integration)).join('');
};

GLaDOSConsole.prototype.renderWebToolsIntegrationCard = function (integration) {
    const id = this.webToolsText(integration.id);
    const displayName = this.webToolsText(integration.displayName || integration.id);
    const category = String(integration.category || '').toUpperCase();
    const categoryLabel = this.webToolsText(this.webToolsCategoryLabel(category));
    const provenance = integration.provenance || {};
    const sourceLabel = this.webToolsText(GLaDOSConsole.WT_PROVENANCE_LABELS[provenance.source] || provenance.source || '未知来源');
    const confidence = Number(provenance.confidence);
    const confidenceText = Number.isFinite(confidence) ? `${Math.round(confidence * 100)}%` : '';
    const warnings = Array.isArray(provenance.warnings) ? provenance.warnings : [];
    const activeSearch = !!integration.activeSearch;
    const activeFetch = !!integration.activeFetch;
    const pendingDelete = this._wtPendingDeleteId === integration.id;

    const tags = [];
    if (activeSearch) tags.push('<span class="wt-tag is-active">搜索生效</span>');
    if (activeFetch) tags.push('<span class="wt-tag is-active">抓取生效</span>');
    if (integration.requiresPrivateConfirmation) tags.push('<span class="wt-tag is-warning">需要内网确认</span>');
    tags.push(integration.secretsConfigured
        ? '<span class="wt-tag">密钥已配置</span>'
        : '<span class="wt-tag is-muted">密钥未配置</span>');
    if (integration.builtin) tags.push('<span class="wt-tag is-muted">内置</span>');

    const actions = [];
    if (category === 'SEARCH') {
        actions.push(activeSearch
            ? '<button class="btn btn-text" type="button" disabled>当前搜索</button>'
            : `<button class="btn btn-text" type="button" data-wt-action="activate-search" data-wt-id="${id}">设为搜索</button>`);
    }
    if (category === 'FETCH') {
        actions.push(activeFetch
            ? '<button class="btn btn-text" type="button" disabled>当前抓取</button>'
            : `<button class="btn btn-text" type="button" data-wt-action="activate-fetch" data-wt-id="${id}">设为抓取</button>`);
    }
    if (!integration.builtin) {
        actions.push(`<button class="btn btn-text btn-danger" type="button" data-wt-action="delete" data-wt-id="${id}">删除</button>`);
    }

    const deleteConfirm = pendingDelete ? `
        <div class="wt-inline-confirm" role="alert">
            <span>删除接口「${displayName}」？该操作不可撤销。</span>
            <div class="wt-actions">
                <button class="btn btn-secondary btn-sm" type="button" data-wt-action="cancel-delete" data-wt-id="${id}">取消</button>
                <button class="btn btn-danger btn-sm" type="button" data-wt-action="confirm-delete" data-wt-id="${id}">确认删除</button>
            </div>
        </div>` : '';

    return `
        <div class="wt-integration-card" data-wt-integration-id="${id}">
            <div class="wt-integration-head">
                <span class="wt-category-badge wt-category-${this.webToolsDomKey(category)}">${categoryLabel}</span>
                <div class="wt-integration-title">
                    <strong>${displayName}</strong>
                    <code>${id}</code>
                    <span class="wt-version">v${this.webToolsText(integration.version || 1)}</span>
                </div>
                <div class="wt-integration-tags">${tags.join('')}</div>
            </div>
            <div class="wt-integration-meta">
                <span>来源：${sourceLabel}</span>
                ${confidenceText ? `<span>置信度：${this.webToolsText(confidenceText)}</span>` : ''}
            </div>
            ${warnings.length ? `<ul class="wt-warning-list wt-integration-warnings">${warnings.map(warning =>
                `<li>${this.webToolsText(warning)}</li>`).join('')}</ul>` : ''}
            <div class="wt-integration-actions">${actions.join('')}</div>
            ${deleteConfirm}
        </div>`;
};

GLaDOSConsole.prototype.onWebToolsIntegrationsClick = function (event) {
    const target = event.target && event.target.closest ? event.target.closest('[data-wt-action]') : null;
    if (!target) return;
    const action = target.dataset.wtAction;
    const id = target.dataset.wtId || '';
    if (action === 'delete') {
        this._wtPendingDeleteId = id;
        this.renderWebToolsIntegrations();
    } else if (action === 'cancel-delete') {
        this._wtPendingDeleteId = null;
        this.renderWebToolsIntegrations();
    } else if (action === 'confirm-delete') {
        this.deleteWebToolsIntegration(id);
    } else if (action === 'activate-search') {
        this.setWebToolsIntegrationProvider('SEARCH', id);
    } else if (action === 'activate-fetch') {
        this.setWebToolsIntegrationProvider('FETCH', id);
    }
};

GLaDOSConsole.prototype.setWebToolsIntegrationProvider = async function (category, id) {
    if (!id) return;
    const isSearch = category === 'SEARCH';
    let body;
    if (isSearch) {
        const maxResults = (this._wtState && this._wtState.search && this._wtState.search.maxResults) || 5;
        body = { provider: id, maxResults, secrets: {}, clearApiKey: false };
    } else {
        const allowOnlyPublicUrls = this._wtState && this._wtState.fetch
            ? this._wtState.fetch.allowOnlyPublicUrls !== false : true;
        body = { provider: id, allowOnlyPublicUrls, secrets: {} };
    }
    try {
        const response = await this.authFetch(isSearch ? '/api/web-tools/search' : '/api/web-tools/fetch', {
            method: 'PUT',
            headers: { 'Content-Type': 'application/json' },
            body: JSON.stringify(body)
        });
        if (!response.ok) {
            const message = await this.readApiError(response, '切换失败');
            this.showToast('切换失败：' + message, 'error');
            return false;
        }
        const data = await response.json().catch(() => ({}));
        await this.applyWebToolsMutationResult(data);
        this.showToast(`已设为${isSearch ? '搜索' : '抓取'}提供方`, 'success');
        return true;
    } catch (error) {
        GLaDOSLogger.error('Failed to activate web tool integration:', error);
        this.showToast('切换失败：' + (error.message || '请稍后重试'), 'error');
        return false;
    }
};

GLaDOSConsole.prototype.deleteWebToolsIntegration = async function (id) {
    if (!id) return;
    this._wtPendingDeleteId = null;
    try {
        const response = await this.authFetch(`/api/web-tools/integrations/${encodeURIComponent(id)}`, {
            method: 'DELETE'
        });
        if (!response.ok) {
            const message = await this.readApiError(response, '删除失败');
            this.showToast('删除失败：' + message, 'error');
            this.renderWebToolsIntegrations();
            return false;
        }
        this.showToast('接口已删除', 'success');
        await this.loadWebToolsState();
        return true;
    } catch (error) {
        GLaDOSLogger.error('Failed to delete web tool integration:', error);
        this.showToast('删除失败：' + (error.message || '请稍后重试'), 'error');
        this.renderWebToolsIntegrations();
        return false;
    }
};

// ==================== 内网确认框（页面级，独立于全局 #modal） ====================

GLaDOSConsole.prototype.showWebToolsPrivateConfirm = function (data) {
    const modal = document.getElementById('wtPrivateModal');
    if (!modal) return Promise.resolve(null);
    const address = data.privateAddress || {};
    const model = data.model || {};
    const descriptorId = address.descriptorId || data.descriptorId || '-';
    const hostPort = address.displayAddress || address.hostPort
        || [address.host, address.port].filter(part => part !== undefined && part !== null && part !== '').join(':')
        || '-';

    const setText = (id, text) => {
        const el = document.getElementById(id);
        if (el) el.textContent = text || '';
    };
    setText('wtPrivateDescriptorId', descriptorId);
    setText('wtPrivateAddress', hostPort);
    setText('wtPrivateAddressType', address.type || '未知');
    setText('wtPrivateAddressDetail', address.detail || '该地址位于你的局域网或本机网络内部，不是公网服务。');

    const modelNote = document.getElementById('wtPrivateModelNote');
    if (modelNote) {
        const external = model.external !== false;
        modelNote.textContent = model.note
            || (external
                ? `当前主对话模型为「${model.name || '未知模型'}」（外部服务）→ 内网返回的数据将被发送到该服务商`
                : '当前模型为内网部署，数据不出网');
        modelNote.className = 'wt-private-model-note ' + (external ? 'is-external' : 'is-internal');
    }

    const aiNote = document.getElementById('wtPrivateAiNote');
    if (aiNote) aiNote.hidden = !(address.aiGenerated || data.aiGenerated);

    const linkLocal = /LINK[-_]?LOCAL|链路本地/i.test(String(address.type || ''))
        || String(address.host || '').startsWith('169.254.');
    const linkWarning = document.getElementById('wtPrivateLinkLocalWarning');
    if (linkWarning) linkWarning.hidden = !linkLocal;

    const checkbox = document.getElementById('wtPrivateConfirmChecked');
    const onceBtn = document.getElementById('wtPrivateOnceBtn');
    const alwaysBtn = document.getElementById('wtPrivateAlwaysBtn');
    if (checkbox) checkbox.checked = false;
    if (onceBtn) onceBtn.disabled = true;
    if (alwaysBtn) alwaysBtn.disabled = true;

    modal.hidden = false;
    this._wtPrivateLastFocused = document.activeElement;
    if (checkbox) checkbox.focus();

    return new Promise(resolve => {
        this._wtPrivateResolver = resolve;
    });
};

GLaDOSConsole.prototype.resolveWebToolsPrivateConfirm = function (choice) {
    const modal = document.getElementById('wtPrivateModal');
    if (modal) modal.hidden = true;
    const checkbox = document.getElementById('wtPrivateConfirmChecked');
    const onceBtn = document.getElementById('wtPrivateOnceBtn');
    const alwaysBtn = document.getElementById('wtPrivateAlwaysBtn');
    if (checkbox) checkbox.checked = false;
    if (onceBtn) onceBtn.disabled = true;
    if (alwaysBtn) alwaysBtn.disabled = true;
    const resolve = this._wtPrivateResolver;
    this._wtPrivateResolver = null;
    if (resolve) resolve(choice || null);
    const lastFocused = this._wtPrivateLastFocused;
    this._wtPrivateLastFocused = null;
    if (lastFocused && typeof lastFocused.focus === 'function' && document.contains(lastFocused)) {
        lastFocused.focus({ preventScroll: true });
    }
};

/** 导航换页时旧 partial 已被替换：无条件取消挂起的确认，避免 Promise 永久悬空。 */
GLaDOSConsole.prototype.discardWebToolsPrivateConfirm = function () {
    const resolve = this._wtPrivateResolver;
    this._wtPrivateResolver = null;
    const modal = document.getElementById('wtPrivateModal');
    if (modal) modal.hidden = true;
    if (resolve) resolve(null);
};

// ==================== 已确认的内网地址 ====================

GLaDOSConsole.prototype.renderWebToolsPrivateNetwork = function () {
    const state = this._wtState || {};
    const network = state.privateNetwork || {};
    const hosts = Array.isArray(network.hosts) ? network.hosts : [];
    const cidrs = Array.isArray(network.cidrs) ? network.cidrs : [];

    const hostsContainer = document.getElementById('wtPrivateHostsList');
    if (hostsContainer) {
        if (!hosts.length) {
            hostsContainer.innerHTML = '<p class="form-hint">还没有已确认的内网地址。</p>';
        } else {
            hostsContainer.innerHTML = hosts.map(host => `
                <div class="wt-private-host">
                    <code>${this.webToolsText(host)}</code>
                    <button class="btn btn-text btn-danger" type="button"
                            data-wt-private-action="revoke" data-wt-host="${this.webToolsText(host)}">撤销</button>
                </div>`).join('');
        }
    }

    const cidrContainer = document.getElementById('wtPrivateCidrs');
    if (cidrContainer) {
        cidrContainer.innerHTML = cidrs.length
            ? cidrs.map(cidr => `<span class="wt-cidr"><code>${this.webToolsText(cidr)}</code></span>`).join('')
            : '<span class="form-hint">未配置网段白名单。</span>';
    }

    const allow = document.getElementById('wtPrivateAllowExternal');
    if (allow) allow.checked = network.allowResponseToExternalModel !== false;
};

GLaDOSConsole.prototype.webToolsPrivateNetworkPayload = function (overrides = {}) {
    const network = (this._wtState && this._wtState.privateNetwork) || {};
    return {
        enabled: network.enabled === true,
        hosts: Array.isArray(network.hosts) ? network.hosts.slice() : [],
        cidrs: Array.isArray(network.cidrs) ? network.cidrs.slice() : [],
        allowResponseToExternalModel: network.allowResponseToExternalModel !== false,
        ...overrides
    };
};

GLaDOSConsole.prototype.saveWebToolsPrivateNetwork = async function (payload, successMessage) {
    try {
        const response = await this.authFetch('/api/web-tools/private-network', {
            method: 'PUT',
            headers: { 'Content-Type': 'application/json' },
            body: JSON.stringify(payload)
        });
        if (!response.ok) {
            const message = await this.readApiError(response, '保存失败');
            this.showToast('保存失败：' + message, 'error');
            return false;
        }
        const data = await response.json().catch(() => ({}));
        if (data && data.privateNetwork) {
            this._wtState = { ...(this._wtState || {}), privateNetwork: data.privateNetwork };
            this.renderWebToolsPrivateNetwork();
        } else {
            await this.loadWebToolsState();
        }
        this.showToast(successMessage || '内网策略已保存', 'success');
        return true;
    } catch (error) {
        GLaDOSLogger.error('Failed to save private network policy:', error);
        this.showToast('保存失败：' + (error.message || '请稍后重试'), 'error');
        return false;
    }
};

GLaDOSConsole.prototype.revokeWebToolsPrivateHost = function (host) {
    const payload = this.webToolsPrivateNetworkPayload();
    payload.hosts = payload.hosts.filter(item => item !== host);
    return this.saveWebToolsPrivateNetwork(payload, '已撤销内网地址');
};

GLaDOSConsole.prototype.saveWebToolsPrivatePolicy = function () {
    const allow = document.getElementById('wtPrivateAllowExternal');
    const payload = this.webToolsPrivateNetworkPayload({
        allowResponseToExternalModel: allow ? !!allow.checked : true
    });
    return this.saveWebToolsPrivateNetwork(payload, '内网策略已保存');
};

// ==================== 四步 AI 接入向导 ====================

GLaDOSConsole.prototype.newWebToolsWizardState = function () {
    return {
        step: 1,
        docMode: 'url',
        category: 'SEARCH',
        descriptor: null,
        secrets: {},
        testResult: null
    };
};

GLaDOSConsole.prototype.resetWebToolsWizard = function () {
    this._wtWizard = this.newWebToolsWizardState();
    const section = document.getElementById('wtWizardSection');
    if (section) section.hidden = true;
    const docUrl = document.getElementById('wtDocUrl');
    if (docUrl) docUrl.value = '';
    const docText = document.getElementById('wtDocText');
    if (docText) docText.value = '';
    const docModeUrl = document.getElementById('wtDocModeUrl');
    if (docModeUrl) docModeUrl.checked = true;
    const category = document.getElementById('wtWizardCategory');
    if (category) category.value = 'SEARCH';
    const urlGroup = document.getElementById('wtDocUrlGroup');
    if (urlGroup) urlGroup.hidden = false;
    const textGroup = document.getElementById('wtDocTextGroup');
    if (textGroup) textGroup.hidden = true;
    const step1Error = document.getElementById('wtWizardStep1Error');
    if (step1Error) { step1Error.hidden = true; step1Error.textContent = ''; }
    this.clearWebToolsDescriptorError();
    this.applyWebToolsAnalysisAvailability();
    this.setWebToolsWizardStepIndicator(1);
};

GLaDOSConsole.prototype.openWebToolsWizard = function () {
    this.resetWebToolsWizard();
    const section = document.getElementById('wtWizardSection');
    if (!section) return;
    section.hidden = false;
    this.showWebToolsWizardStep(1);
    section.scrollIntoView({ block: 'start' });
    const docUrl = document.getElementById('wtDocUrl');
    if (docUrl) docUrl.focus({ preventScroll: true });
};

GLaDOSConsole.prototype.closeWebToolsWizard = function () {
    this.resetWebToolsWizard();
};

GLaDOSConsole.prototype.showWebToolsWizardStep = function (step) {
    if (!this._wtWizard) this._wtWizard = this.newWebToolsWizardState();
    this._wtWizard.step = step;
    document.querySelectorAll('#page-web-tools [data-wt-step-panel]').forEach(panel => {
        panel.hidden = Number(panel.dataset.wtStepPanel) !== step;
    });
    this.setWebToolsWizardStepIndicator(step);
};

GLaDOSConsole.prototype.setWebToolsWizardStepIndicator = function (step) {
    document.querySelectorAll('#wtWizardSteps [data-wt-step-indicator]').forEach(indicator => {
        const current = Number(indicator.dataset.wtStepIndicator);
        indicator.classList.toggle('is-active', current === step);
        indicator.classList.toggle('is-done', current < step);
    });
};

GLaDOSConsole.prototype.onWebToolsDocModeChange = function () {
    const checked = document.querySelector('#page-web-tools input[name="wtDocMode"]:checked');
    const mode = checked ? checked.value : 'url';
    if (this._wtWizard) this._wtWizard.docMode = mode;
    const urlGroup = document.getElementById('wtDocUrlGroup');
    if (urlGroup) urlGroup.hidden = mode !== 'url';
    const textGroup = document.getElementById('wtDocTextGroup');
    if (textGroup) textGroup.hidden = mode !== 'text';
};

GLaDOSConsole.prototype.showWebToolsStep1Error = function (message) {
    const target = document.getElementById('wtWizardStep1Error');
    if (!target) return;
    target.textContent = message || '';
    target.hidden = !message;
};

/** §18 WT-07：旧 state 没有 analysisAvailable 时按可用处理。 */
GLaDOSConsole.prototype.webToolsAnalysisAvailability = function () {
    const state = this._wtState || {};
    if (state.analysisAvailable === false) {
        const reason = typeof state.analysisUnavailableReason === 'string'
            ? state.analysisUnavailableReason.trim() : '';
        return {
            available: false,
            reason: reason || 'AI 分析当前不可用，请手动填写描述符。'
        };
    }
    return { available: true, reason: '' };
};

GLaDOSConsole.prototype.applyWebToolsAnalysisAvailability = function () {
    const availability = this.webToolsAnalysisAvailability();
    const button = document.getElementById('wtAnalyzeBtn');
    if (button) {
        button.disabled = !availability.available;
        if (availability.available) button.removeAttribute('title');
        else button.title = availability.reason;
    }
    const note = document.getElementById('wtAnalysisUnavailable');
    if (note) {
        note.textContent = availability.available ? '' : availability.reason;
        note.hidden = availability.available;
    }
};

GLaDOSConsole.prototype.analyzeWebToolsDocument = async function () {
    const wizard = this._wtWizard;
    if (!wizard) return;
    const availability = this.webToolsAnalysisAvailability();
    if (!availability.available) {
        this.showWebToolsStep1Error(availability.reason);
        return;
    }
    const docUrlInput = document.getElementById('wtDocUrl');
    const docTextInput = document.getElementById('wtDocText');
    const categorySelect = document.getElementById('wtWizardCategory');
    const button = document.getElementById('wtAnalyzeBtn');
    const mode = wizard.docMode === 'text' ? 'text' : 'url';
    const docUrl = docUrlInput ? docUrlInput.value.trim() : '';
    const docText = docTextInput ? docTextInput.value.trim() : '';
    const category = categorySelect ? categorySelect.value : 'SEARCH';
    wizard.category = category;
    this.showWebToolsStep1Error('');

    if (mode === 'url' && !docUrl) {
        this.showWebToolsStep1Error('请填写接口文档地址，或改为直接粘贴文档内容。');
        return;
    }
    if (mode === 'text' && !docText) {
        this.showWebToolsStep1Error('请粘贴接口文档内容。');
        return;
    }

    const body = { category };
    if (mode === 'url') body.docUrl = docUrl;
    else body.docText = docText;

    if (button) { button.disabled = true; button.textContent = '分析中…'; }
    try {
        const response = await this.authFetch('/api/web-tools/analyze', {
            method: 'POST',
            headers: { 'Content-Type': 'application/json' },
            body: JSON.stringify(body)
        });
        const data = await response.json().catch(() => ({}));
        if (!response.ok) {
            this.showWebToolsStep1Error(this.webToolsFormatApiError(data, '分析失败，请检查文档内容或改用粘贴'));
            return;
        }
        if (!data.descriptor) {
            this.showWebToolsStep1Error('分析结果缺少描述符，请重试或改用粘贴文档内容。');
            return;
        }
        wizard.analysis = data;
        wizard.descriptor = data.descriptor;
        wizard.secrets = {};
        wizard.testResult = null;
        this.renderWebToolsWizardStep2();
        this.showWebToolsWizardStep(2);
    } catch (error) {
        GLaDOSLogger.error('Failed to analyze web tool document:', error);
        this.showWebToolsStep1Error(error.message || '分析失败，请稍后重试');
    } finally {
        if (button) {
            button.disabled = !this.webToolsAnalysisAvailability().available;
            button.textContent = '开始分析';
        }
    }
};

GLaDOSConsole.prototype.renderWebToolsWizardStep2 = function () {
    const wizard = this._wtWizard;
    if (!wizard) return;
    const analysis = wizard.analysis || {};
    const descriptor = wizard.descriptor || {};

    const nameInput = document.getElementById('wtDescriptorName');
    if (nameInput) nameInput.value = descriptor.displayName || '';
    const categorySelect = document.getElementById('wtDescriptorCategory');
    if (categorySelect) categorySelect.value = String(descriptor.category || wizard.category || 'SEARCH').toUpperCase();
    const editor = document.getElementById('wtDescriptorJson');
    if (editor) editor.value = JSON.stringify(descriptor, null, 2);

    const confidence = Number(analysis.confidence);
    const confidenceEl = document.getElementById('wtWizardConfidence');
    if (confidenceEl) {
        const pct = Number.isFinite(confidence) ? Math.round(confidence * 100) : null;
        if (pct === null) {
            confidenceEl.textContent = '置信度未知';
            confidenceEl.className = 'wt-confidence-badge is-low';
        } else if (confidence < 0.6) {
            confidenceEl.textContent = `置信度 ${pct}% · 请核对`;
            confidenceEl.className = 'wt-confidence-badge is-low';
        } else {
            confidenceEl.textContent = `置信度 ${pct}%`;
            confidenceEl.className = 'wt-confidence-badge';
        }
    }

    const docNote = document.getElementById('wtWizardDocNote');
    if (docNote) {
        const length = Number(analysis.docLength);
        docNote.textContent = analysis.docTruncated
            ? `文档较长，仅分析前 ${Number.isFinite(length) ? length : ''} 字符中的一部分`
            : (Number.isFinite(length) ? `文档长度 ${length} 字符` : '');
    }

    const banner = document.getElementById('wtWizardAnalysisBanner');
    if (banner) {
        const privateAddress = !!descriptor.requiresPrivateConfirmation
            || this.webToolsDescriptorHasPrivateAddress(descriptor);
        banner.hidden = !privateAddress;
        banner.textContent = '⚠ 此地址来自文档内容，可能被文档诱导。请确认该接口确实属于你的内网服务。';
    }

    this.renderWebToolsDescriptorSummary(descriptor, analysis);
    this.renderWebToolsEvidence(analysis.evidence);
    this.renderWebToolsWarnings(analysis.warnings);

    const error = document.getElementById('wtDescriptorJsonError');
    if (error) { error.hidden = true; error.textContent = ''; }
    const step2Preview = document.getElementById('wtStep2Preview');
    if (step2Preview) step2Preview.innerHTML = '';
};

/** §18 WT-07：证据兼容字符串/对象两种形状，并按字段归一化匹配。 */
GLaDOSConsole.prototype.webToolsEvidenceEntries = function (analysis) {
    const evidence = analysis && analysis.evidence;
    if (!evidence || typeof evidence !== 'object' || Array.isArray(evidence)) return [];
    return Object.entries(evidence).map(([key, raw]) => {
        let quote = raw;
        let confidence = null;
        if (raw && typeof raw === 'object') {
            quote = raw.quote || raw.text || raw.snippet || raw.evidence || '';
            confidence = this.webToolsParseConfidence(raw.confidence);
        }
        if (Array.isArray(quote)) {
            quote = quote.map(item => (typeof item === 'string' ? item : JSON.stringify(item))).join(' / ');
        }
        if (quote && typeof quote === 'object') quote = JSON.stringify(quote);
        return {
            key: String(key || ''),
            quote: quote === null || quote === undefined ? '' : String(quote),
            confidence
        };
    }).filter(entry => entry.key);
};

GLaDOSConsole.prototype.webToolsNormalizedEvidenceKey = function (key) {
    return String(key || '').toLowerCase().replace(/[\s"'`[\]]/g, '');
};

GLaDOSConsole.prototype.webToolsEvidenceFor = function (analysis, candidates) {
    const normalized = (candidates || [])
        .map(candidate => this.webToolsNormalizedEvidenceKey(candidate))
        .filter(Boolean);
    if (!normalized.length) return [];
    return this.webToolsEvidenceEntries(analysis).filter(entry => {
        const key = this.webToolsNormalizedEvidenceKey(entry.key);
        return normalized.some(candidate => key === candidate
            || key.endsWith('.' + candidate)
            || key.startsWith(candidate + '.'));
    });
};

/** fieldConfidence 容错 0～1 数字、"0.8" 字符串；越界/缺失返回 null。 */
GLaDOSConsole.prototype.webToolsParseConfidence = function (value) {
    if (value === null || value === undefined) return null;
    if (typeof value === 'string' && !value.trim()) return null;
    const number = Number(value);
    if (!Number.isFinite(number) || number < 0 || number > 1) return null;
    return number;
};

GLaDOSConsole.prototype.webToolsFieldConfidence = function (analysis, candidates) {
    const normalized = (candidates || [])
        .map(candidate => this.webToolsNormalizedEvidenceKey(candidate))
        .filter(Boolean);
    const map = analysis && analysis.fieldConfidence;
    if (map && typeof map === 'object' && !Array.isArray(map) && normalized.length) {
        for (const [key, value] of Object.entries(map)) {
            const normalizedKey = this.webToolsNormalizedEvidenceKey(key);
            const matched = normalized.some(candidate => normalizedKey === candidate
                || normalizedKey.endsWith('.' + candidate)
                || normalizedKey.startsWith(candidate + '.'));
            if (!matched) continue;
            const confidence = this.webToolsParseConfidence(value);
            if (confidence !== null) return confidence;
        }
    }
    // 兼容 evidence 条目自带 confidence 的返回形状。
    const entry = this.webToolsEvidenceFor(analysis, candidates).find(item => item.confidence !== null);
    return entry ? entry.confidence : null;
};

GLaDOSConsole.prototype.renderWebToolsInlineEvidence = function (analysis, evidenceCandidates, confidenceCandidates) {
    const entries = this.webToolsEvidenceFor(analysis, evidenceCandidates);
    const confidence = this.webToolsFieldConfidence(analysis, confidenceCandidates || evidenceCandidates);
    const bits = [];
    entries.forEach(entry => {
        if (!entry.quote) return;
        bits.push(`<span class="wt-field-evidence">依据：<q>${this.webToolsText(entry.quote)}</q></span>`);
    });
    if (confidence !== null) {
        const pct = Math.round(confidence * 100);
        const lowClass = confidence < 0.6 ? ' is-low' : '';
        bits.push(`<span class="wt-field-confidence${lowClass}">字段置信度 ${pct}%</span>`);
    }
    return bits.length ? `<span class="wt-inline-evidence">${bits.join('')}</span>` : '';
};

GLaDOSConsole.prototype.renderWebToolsDescriptorSummary = function (descriptor, analysis) {
    const target = document.getElementById('wtWizardSummary');
    if (!target) return;
    const wizardAnalysis = analysis || (this._wtWizard && this._wtWizard.analysis) || {};
    const request = descriptor.request || {};
    const endpoint = `${request.method || 'GET'} ${request.baseUrl || ''}${request.path || ''}`.trim();
    const args = Array.isArray(descriptor.arguments) ? descriptor.arguments : [];
    const responseMapping = descriptor.response || {};
    const fields = responseMapping.fields && typeof responseMapping.fields === 'object'
        ? Object.entries(responseMapping.fields) : [];
    const endpointEvidence = this.renderWebToolsInlineEvidence(
        wizardAnalysis,
        ['request.method', 'request.baseUrl', 'baseUrl', 'request.path', 'path', 'request.url', 'endpoint'],
        ['request.method', 'request.baseUrl', 'baseUrl', 'request.path', 'request.url', 'endpoint']
    );
    const resultsPathEvidence = this.renderWebToolsInlineEvidence(
        wizardAnalysis,
        ['response.resultsPath', 'resultsPath'],
        ['response.resultsPath', 'resultsPath']
    );

    const argsHtml = args.length
        ? args.map(arg => {
            const name = arg.name || '';
            const evidence = this.renderWebToolsInlineEvidence(
                wizardAnalysis,
                [`arguments.${name}`, `arg.${name}`, name]
            );
            return `
            <li>
                <code>${this.webToolsText(name)}</code>
                <span>${this.webToolsText(arg.type || 'string')}${arg.required ? ' · 必填' : ''}</span>
                ${arg.description ? `<span class="wt-arg-desc">${this.webToolsText(arg.description)}</span>` : ''}
                ${evidence}
            </li>`;
        }).join('')
        : '<li class="is-muted">未声明参数</li>';
    const fieldsHtml = fields.length
        ? fields.map(([field, path]) => {
            const evidence = this.renderWebToolsInlineEvidence(
                wizardAnalysis,
                [`response.fields.${field}`, `fields.${field}`, `response.${field}`, field]
            );
            return `<li><code>${this.webToolsText(field)}</code> ← <code>${this.webToolsText(path)}</code>${evidence}</li>`;
        }).join('')
        : '<li class="is-muted">未声明字段映射</li>';

    target.innerHTML = `
        <div class="wt-summary-item">
            <h4>端点</h4>
            <code class="wt-endpoint">${this.webToolsText(endpoint || '未声明')}</code>
            ${request.timeoutMs ? `<span class="form-hint">超时 ${this.webToolsText(request.timeoutMs)}ms</span>` : ''}
            ${endpointEvidence}
        </div>
        <div class="wt-summary-item">
            <h4>参数映射</h4>
            <ul class="wt-summary-list">${argsHtml}</ul>
        </div>
        <div class="wt-summary-item">
            <h4>响应映射</h4>
            <div class="form-hint">结果路径：<code>${this.webToolsText(responseMapping.resultsPath || '未声明')}</code></div>
            ${resultsPathEvidence}
            <ul class="wt-summary-list">${fieldsHtml}</ul>
        </div>`;
};

GLaDOSConsole.prototype.renderWebToolsEvidence = function (evidence) {
    const target = document.getElementById('wtWizardEvidence');
    if (!target) return;
    const entries = evidence && typeof evidence === 'object' ? Object.entries(evidence) : [];
    target.innerHTML = entries.length
        ? entries.map(([key, quote]) => `
            <li>
                <code>${this.webToolsText(key)}</code>
                <blockquote>${this.webToolsText(quote)}</blockquote>
            </li>`).join('')
        : '<li class="is-muted">文档中没有可展示的原文依据。</li>';
};

GLaDOSConsole.prototype.renderWebToolsWarnings = function (warnings) {
    const target = document.getElementById('wtWizardWarnings');
    if (!target) return;
    const list = Array.isArray(warnings) ? warnings : [];
    target.innerHTML = list.length
        ? list.map(warning => `<li>${this.webToolsText(warning)}</li>`).join('')
        : '<li class="is-muted">无额外警告</li>';
    // warnings 必须始终可见（§9.3），即使为空也保留区块。
    const block = target.closest('.wt-warning-block');
    if (block) block.hidden = false;
};

GLaDOSConsole.prototype.onWebToolsDescriptorJsonInput = function () {
    this.clearWebToolsDescriptorError();
};

GLaDOSConsole.prototype.clearWebToolsDescriptorError = function () {
    const target = document.getElementById('wtDescriptorJsonError');
    if (!target) return;
    target.hidden = true;
    target.textContent = '';
};

GLaDOSConsole.prototype.showWebToolsDescriptorError = function (message) {
    const target = document.getElementById('wtDescriptorJsonError');
    if (!target) return;
    target.textContent = message || '';
    target.hidden = !message;
};

/** 以 JSON 编辑器为唯一真源解析描述符；失败时就地显示可读错误。 */
GLaDOSConsole.prototype.parseWebToolsDescriptor = function () {
    const editor = document.getElementById('wtDescriptorJson');
    const wizard = this._wtWizard;
    const raw = editor ? editor.value : '';
    try {
        const parsed = JSON.parse(raw);
        if (!parsed || typeof parsed !== 'object' || Array.isArray(parsed)) {
            throw new Error('描述符必须是 JSON 对象');
        }
        if (wizard) wizard.descriptor = parsed;
        this.clearWebToolsDescriptorError();
        return parsed;
    } catch (error) {
        this.showWebToolsDescriptorError('JSON 解析失败：' + (error.message || '格式不正确'));
        return null;
    }
};

GLaDOSConsole.prototype.syncWebToolsDescriptorField = function (field, value) {
    const wizard = this._wtWizard;
    if (!wizard) return;
    const editor = document.getElementById('wtDescriptorJson');
    let descriptor = null;
    let parsed = false;
    try {
        descriptor = JSON.parse(editor.value);
        parsed = true;
    } catch (_) {
        // JSON 草稿当前不合法时不要覆盖它：用户可能正在手工修字段，
        // 名称/类型输入不应把整段未保存的 JSON 还原成旧描述符。
        descriptor = wizard.descriptor;
    }
    if (!descriptor || typeof descriptor !== 'object') return;
    descriptor[field] = value;
    wizard.descriptor = descriptor;
    if (parsed && editor) editor.value = JSON.stringify(descriptor, null, 2);
    this.clearWebToolsDescriptorError();
};

GLaDOSConsole.prototype.webToolsFormatApiError = function (data, fallback) {
    const base = (data && data.error) || fallback;
    const errors = data && Array.isArray(data.errors) ? data.errors : [];
    if (!errors.length) return base;
    return base + '（' + errors.map(error =>
        `${(error && error.path) || '?'}: ${(error && error.message) || ''}`).join('；') + '）';
};

GLaDOSConsole.prototype.webToolsDescriptorHasPrivateAddress = function (descriptor) {
    try {
        const request = descriptor.request || {};
        const pollRequest = (descriptor.poll && descriptor.poll.request) || {};
        const urls = [request.baseUrl, request.path, pollRequest.baseUrl, pollRequest.path]
            .filter(value => typeof value === 'string' && value)
            .join(' ');
        return /(?:localhost|127\.\d+\.\d+\.\d+|10\.\d+\.\d+\.\d+|192\.168\.\d+\.\d+|172\.(?:1[6-9]|2\d|3[01])\.\d+\.\d+|169\.254\.\d+\.\d+|\[::1\]|0\.0\.0\.0)/i.test(urls);
    } catch (_) {
        return false;
    }
};

GLaDOSConsole.prototype.buildWebToolsSampleArgs = function (descriptor) {
    const args = {};
    const defs = descriptor && Array.isArray(descriptor.arguments) ? descriptor.arguments : [];
    defs.forEach(def => {
        if (!def || !def.name) return;
        if (def.default !== undefined) args[def.name] = def.default;
        else if (def.type === 'integer' || def.type === 'number') args[def.name] = 1;
        else if (def.type === 'boolean') args[def.name] = false;
        else if (/url/i.test(def.name)) args[def.name] = 'https://example.com';
        else args[def.name] = '测试';
    });
    return args;
};

GLaDOSConsole.prototype.buildWebToolsTestArgs = function (descriptor) {
    const category = String((descriptor && descriptor.category) || (this._wtWizard && this._wtWizard.category) || 'SEARCH').toUpperCase();
    const args = this.buildWebToolsSampleArgs(descriptor);
    if (category === 'SEARCH') {
        args.query = 'GLaDOS';
        args.count = 2;
    } else if (category === 'FETCH') {
        args.url = 'https://example.com';
    } else if (!('prompt' in args)) {
        args.prompt = '测试';
    }
    return args;
};

GLaDOSConsole.prototype.runWebToolsDryRun = async function (targetId, argsOverride) {
    const descriptor = this.parseWebToolsDescriptor();
    if (!descriptor) return false;
    const target = document.getElementById(targetId);
    const args = argsOverride || this.buildWebToolsSampleArgs(descriptor);
    const secrets = this.collectWebToolsWizardSecrets();
    if (target) target.innerHTML = '<p class="form-hint">正在生成请求预览…</p>';
    try {
        const response = await this.authFetch('/api/web-tools/dry-run', {
            method: 'POST',
            headers: { 'Content-Type': 'application/json' },
            body: JSON.stringify({ descriptor, args, secrets })
        });
        const data = await response.json().catch(() => ({}));
        if (!response.ok) {
            const message = this.webToolsFormatApiError(data, '干跑失败');
            if (target) target.innerHTML = `<p class="form-hint is-error">✗ ${this.webToolsText(message)}</p>`;
            this.showWebToolsDescriptorError(message);
            return false;
        }
        this.renderWebToolsDryRun(targetId, data);
        return true;
    } catch (error) {
        GLaDOSLogger.error('Failed to dry-run web tool descriptor:', error);
        if (target) target.innerHTML = `<p class="form-hint is-error">✗ ${this.webToolsText(error.message || '请稍后重试')}</p>`;
        return false;
    }
};

GLaDOSConsole.prototype.renderWebToolsDryRunRequestCard = function (title, request) {
    const req = request && typeof request === 'object' ? request : {};
    const headers = req.headers && typeof req.headers === 'object'
        ? JSON.stringify(req.headers, null, 2)
        : this.webToolsText(req.headers || '');
    const body = req.body === undefined || req.body === null
        ? '(无)'
        : (typeof req.body === 'string' ? req.body : JSON.stringify(req.body, null, 2));
    const warnings = Array.isArray(req.warnings) ? req.warnings : [];
    return `
        <div class="wt-dryrun-card">
            <h4 class="wt-dryrun-title">${this.webToolsText(title)}</h4>
            <div class="wt-dryrun-line">
                <span class="wt-method">${this.webToolsText(req.method || 'GET')}</span>
                <code>${this.webToolsText(req.url || '')}</code>
            </div>
            <h5>Headers</h5>
            <pre class="wt-code">${this.webToolsText(headers || '(无)')}</pre>
            <h5>Body</h5>
            <pre class="wt-code">${this.webToolsText(body)}</pre>
            ${warnings.length ? `<ul class="wt-warning-list">${warnings.map(warning =>
                `<li>${this.webToolsText(warning)}</li>`).join('')}</ul>` : ''}
        </div>`;
};

GLaDOSConsole.prototype.renderWebToolsDryRun = function (targetId, data) {
    const target = document.getElementById(targetId);
    if (!target) return;
    const request = (data && data.request) || {};
    const pollRequest = data && data.pollRequest && typeof data.pollRequest === 'object'
        && Object.keys(data.pollRequest).length ? data.pollRequest : null;
    const warnings = Array.isArray(data && data.warnings) ? data.warnings : [];
    target.innerHTML = `
        <div class="wt-dryrun-stack">
            ${this.renderWebToolsDryRunRequestCard('请求', request)}
            ${pollRequest ? this.renderWebToolsDryRunRequestCard('轮询请求', pollRequest) : ''}
            ${warnings.length ? `<ul class="wt-warning-list">${warnings.map(warning =>
                `<li>${this.webToolsText(warning)}</li>`).join('')}</ul>` : ''}
        </div>`;
};

GLaDOSConsole.prototype.collectWebToolsWizardSecrets = function () {
    const container = document.getElementById('wtWizardSecretFields');
    const secrets = {};
    if (container) {
        container.querySelectorAll('[data-wt-wizard-secret]').forEach(group => {
            const name = group.dataset.wtWizardSecret;
            const input = group.querySelector('input');
            if (!name || !input) return;
            const value = input.value.trim();
            if (value) secrets[name] = value;
        });
    }
    if (!Object.keys(secrets).length && this._wtWizard && this._wtWizard.secrets) {
        Object.assign(secrets, this._wtWizard.secrets);
    }
    return secrets;
};

GLaDOSConsole.prototype.renderWebToolsWizardStep3 = function () {
    const wizard = this._wtWizard;
    if (!wizard || !wizard.descriptor) return;
    const descriptor = wizard.descriptor;
    const secretDefs = (Array.isArray(descriptor.secrets) ? descriptor.secrets : [])
        .map(entry => (typeof entry === 'string' ? { name: entry, label: entry } : entry))
        .filter(entry => entry && entry.name);
    const secretContainer = document.getElementById('wtWizardSecretFields');
    if (secretContainer) {
        if (!secretDefs.length) {
            secretContainer.innerHTML = '<p class="form-hint">该接口不需要密钥。</p>';
        } else {
            secretContainer.innerHTML = secretDefs.map(field => {
                const id = 'wtWizardSecret_' + this.webToolsDomKey(field.name);
                const value = (wizard.secrets && wizard.secrets[field.name]) || '';
                return `
                    <div class="form-group" data-wt-wizard-secret="${this.webToolsText(field.name)}">
                        <label for="${id}">${this.webToolsText(field.label || field.name)}</label>
                        <input type="password" class="form-control" id="${id}"
                               autocomplete="new-password" placeholder="留空保持不变"
                               value="${this.webToolsText(value)}" />
                    </div>`;
            }).join('');
            secretContainer.querySelectorAll('[data-wt-wizard-secret]').forEach(group => {
                const name = group.dataset.wtWizardSecret;
                const input = group.querySelector('input');
                if (!input) return;
                input.oninput = () => {
                    if (!this._wtWizard) return;
                    if (!this._wtWizard.secrets) this._wtWizard.secrets = {};
                    this._wtWizard.secrets[name] = input.value;
                };
            });
        }
    }

    this.renderWebToolsWizardTestArgs(descriptor);

    const privateHint = document.getElementById('wtWizardPrivateHint');
    if (privateHint) {
        privateHint.hidden = !(descriptor.requiresPrivateConfirmation
            || this.webToolsDescriptorHasPrivateAddress(descriptor));
    }

    const result = document.getElementById('wtStep3Result');
    if (result) {
        result.textContent = '';
        result.className = 'wt-result';
    }
    const next = document.getElementById('wtStep3NextBtn');
    if (next) next.disabled = true;
    const preview = document.getElementById('wtStep3Preview');
    if (preview) preview.innerHTML = '';
    wizard.testResult = null;
};

GLaDOSConsole.prototype.renderWebToolsWizardTestArgs = function (descriptor) {
    const container = document.getElementById('wtStep3Args');
    if (!container) return;
    const defs = Array.isArray(descriptor.arguments) ? descriptor.arguments : [];
    const args = this.buildWebToolsTestArgs(descriptor);
    const names = Object.keys(args);
    if (!names.length) {
        container.innerHTML = '<p class="form-hint">该接口没有声明参数。</p>';
        return;
    }
    container.innerHTML = names.map(name => {
        const def = defs.find(item => item && item.name === name) || {};
        const type = def.type === 'integer' || def.type === 'number'
            ? 'number' : (def.type === 'boolean' ? 'boolean' : 'text');
        const id = 'wtStep3Arg_' + this.webToolsDomKey(name);
        let control;
        if (type === 'boolean') {
            const truthy = args[name] === true;
            control = `<select class="form-control" id="${id}" data-wt-arg="${this.webToolsText(name)}" data-wt-arg-type="boolean">
                    <option value="false"${truthy ? '' : ' selected'}>false</option>
                    <option value="true"${truthy ? ' selected' : ''}>true</option>
                </select>`;
        } else {
            control = `<input class="form-control" id="${id}" type="${type === 'number' ? 'number' : 'text'}"
                   value="${this.webToolsText(args[name])}"
                   data-wt-arg="${this.webToolsText(name)}" data-wt-arg-type="${type}" />`;
        }
        return `
            <div class="form-group">
                <label for="${id}">${this.webToolsText(name)}${def.required ? ' *' : ''}</label>
                ${control}
                ${def.description ? `<span class="form-hint">${this.webToolsText(def.description)}</span>` : ''}
            </div>`;
    }).join('');
};

GLaDOSConsole.prototype.collectWebToolsWizardTestArgs = function () {
    const container = document.getElementById('wtStep3Args');
    const args = {};
    if (!container) return args;
    container.querySelectorAll('[data-wt-arg]').forEach(input => {
        const name = input.dataset.wtArg;
        if (!name) return;
        const type = input.dataset.wtArgType;
        const raw = input.value;
        if (type === 'boolean') args[name] = raw === 'true';
        else if (type === 'number') {
            const number = Number(raw);
            args[name] = Number.isFinite(number) ? number : raw;
        } else {
            args[name] = raw;
        }
    });
    return args;
};

GLaDOSConsole.prototype.testWebToolsWizardConnection = async function () {
    const wizard = this._wtWizard;
    if (!wizard || !wizard.descriptor) return false;
    const descriptor = wizard.descriptor;
    const category = String(descriptor.category || wizard.category || 'SEARCH').toUpperCase();
    const body = {
        category,
        provider: descriptor.id,
        descriptor,
        args: this.collectWebToolsWizardTestArgs(),
        secrets: this.collectWebToolsWizardSecrets(),
        aiGenerated: true
    };
    const button = document.getElementById('wtStep3TestBtn');
    const result = document.getElementById('wtStep3Result');
    const next = document.getElementById('wtStep3NextBtn');
    if (button) { button.disabled = true; button.textContent = '测试中…'; }
    if (next) next.disabled = true;
    if (result) {
        result.textContent = '正在测试…';
        result.className = 'wt-result';
    }
    try {
        const response = await this.webToolsSendWithPrivateConfirmation(confirmation =>
            this.authFetch('/api/web-tools/test', {
                method: 'POST',
                headers: { 'Content-Type': 'application/json' },
                body: JSON.stringify(confirmation ? { ...body, privateConfirmation: confirmation } : body)
            }));
        if (!response) {
            if (result) {
                result.textContent = '已取消内网确认';
                result.className = 'wt-result is-error';
            }
            return false;
        }
        if (!response.ok) {
            const message = await this.readApiError(response, '测试失败');
            if (result) {
                result.textContent = '✗ ' + message;
                result.className = 'wt-result is-error';
            }
            return false;
        }
        const data = await response.json().catch(() => ({}));
        if (!data.ok) {
            if (result) {
                result.textContent = '✗ ' + (data.error || '测试失败');
                result.className = 'wt-result is-error';
            }
            return false;
        }
        wizard.testResult = data;
        if (result) {
            result.textContent = this.webToolsTestSuccessText(data, category);
            result.className = 'wt-result is-success';
        }
        if (next) next.disabled = false;
        return true;
    } catch (error) {
        GLaDOSLogger.error('Failed to test web tool integration:', error);
        if (result) {
            result.textContent = '✗ ' + (error.message || '请稍后重试');
            result.className = 'wt-result is-error';
        }
        return false;
    } finally {
        if (button) { button.disabled = false; button.textContent = '测试连接'; }
    }
};

GLaDOSConsole.prototype.webToolsTestSuccessText = function (data, category) {
    const kind = String(category).toUpperCase();
    if (kind === 'FETCH') {
        const length = Number.isFinite(data.length) ? `${data.length} 字符` : '内容已获取';
        return `✓ 测试成功 · HTTP ${data.status || 200} · ${length}${data.truncated ? ' · 已截断' : ''}`;
    }
    if (kind === 'IMAGE' || kind === 'VIDEO') {
        const mapped = data && data.mapped && typeof data.mapped === 'object'
            && !Array.isArray(data.mapped) ? data.mapped : {};
        return `✓ 测试成功 · 已映射 ${Object.keys(mapped).length} 个响应字段`;
    }
    const count = Number.isFinite(data.count) ? data.count : (Array.isArray(data.results) ? data.results.length : 0);
    return `✓ 测试成功 · 返回 ${count} 条结果`;
};

GLaDOSConsole.prototype.renderWebToolsWizardStep4 = function () {
    const wizard = this._wtWizard;
    if (!wizard) return;
    const descriptor = wizard.descriptor || {};
    const result = wizard.testResult || {};
    const category = String(descriptor.category || wizard.category || 'SEARCH').toUpperCase();
    const target = document.getElementById('wtStep4Summary');
    if (!target) return;

    let detail = '';
    if (category === 'FETCH') {
        const preview = typeof result.preview === 'string' ? result.preview : '';
        detail = `<p>HTTP ${this.webToolsText(result.status || 200)} · ${this.webToolsText(result.length || 0)} 字符${result.truncated ? ' · 已截断' : ''}</p>`
            + (preview ? `<pre class="wt-code wt-fetch-preview">${this.webToolsText(preview)}</pre>` : '');
    } else if (category === 'IMAGE' || category === 'VIDEO') {
        // 后端预览已脱敏并截断，这里只做转义与最多 12 项展示。
        const mapped = result.mapped && typeof result.mapped === 'object'
            && !Array.isArray(result.mapped) ? result.mapped : {};
        const entries = Object.entries(mapped).slice(0, 12);
        detail = `<p>已映射 ${this.webToolsText(Object.keys(mapped).length)} 个响应字段</p>`;
        if (entries.length) {
            detail += `<ul class="wt-test-results">${entries.map(([key, value]) => {
                const text = value === null || value === undefined
                    ? '' : (typeof value === 'object' ? JSON.stringify(value) : value);
                return `
                <li>
                    <strong>${this.webToolsText(key)}</strong>
                    <code>${this.webToolsText(text)}</code>
                </li>`;
            }).join('')}</ul>`;
        }
    } else {
        const results = Array.isArray(result.results) ? result.results.slice(0, 3) : [];
        detail = `<p>返回 ${this.webToolsText(Number.isFinite(result.count) ? result.count : results.length)} 条结果</p>`;
        if (results.length) {
            detail += `<ul class="wt-test-results">${results.map(item => `
                <li>
                    <strong>${this.webToolsText(item.title || '未命名结果')}</strong>
                    <code>${this.webToolsText(item.url || '')}</code>
                </li>`).join('')}</ul>`;
        }
    }

    target.innerHTML = `
        <h4>✓ ${this.webToolsText(this.webToolsTestSuccessText(result, category).replace(/^✓\s*/, ''))}</h4>
        ${detail}
        <p>即将启用：<strong>${this.webToolsText(descriptor.displayName || descriptor.id || '')}</strong>
            <code>${this.webToolsText(descriptor.id || '')}</code>
            · ${this.webToolsText(this.webToolsCategoryLabel(category))}</p>
        <p class="form-hint">${category === 'IMAGE' || category === 'VIDEO'
            ? '保存后可在生图/视频工具模型清单中按 id 点名使用，不会自动切换默认模型。'
            : '启用后对话中的对应工具会切换到该接口。'}</p>`;
};

GLaDOSConsole.prototype.enableWebToolsIntegration = async function () {
    const wizard = this._wtWizard;
    if (!wizard || !wizard.descriptor || !wizard.testResult) return;
    const descriptor = wizard.descriptor;
    if (typeof descriptor.id !== 'string' || !descriptor.id.trim()) {
        this.showToast('描述符缺少 id，无法保存接口', 'error');
        return;
    }
    const category = String(descriptor.category || wizard.category || 'SEARCH').toUpperCase();
    const activate = category === 'SEARCH' || category === 'FETCH';
    const body = {
        descriptor,
        secrets: this.collectWebToolsWizardSecrets(),
        activate,
        aiGenerated: true
    };
    const button = document.getElementById('wtEnableBtn');
    if (button) { button.disabled = true; button.textContent = '保存中…'; }
    try {
        const response = await this.webToolsSendWithPrivateConfirmation(confirmation =>
            this.authFetch(`/api/web-tools/integrations/${encodeURIComponent(descriptor.id)}/enable`, {
                method: 'POST',
                headers: { 'Content-Type': 'application/json' },
                body: JSON.stringify(confirmation ? { ...body, privateConfirmation: confirmation } : body)
            }));
        if (!response) {
            this.showToast('已取消内网确认', 'info');
            return false;
        }
        if (!response.ok) {
            const message = await this.readApiError(response, '启用失败');
            this.showToast('启用失败：' + message, 'error');
            return false;
        }
        const data = await response.json().catch(() => ({}));
        const media = category === 'IMAGE' || category === 'VIDEO';
        this.showToast(media ? '接口已保存' : '接口已启用并保存', 'success');
        this.closeWebToolsWizard();
        await this.applyWebToolsMutationResult(data);
        // 明确重新拉取一次页面状态，确保新接口与激活标记都以服务端为准。
        await this.loadWebToolsState();
        return true;
    } catch (error) {
        GLaDOSLogger.error('Failed to enable web tool integration:', error);
        this.showToast('启用失败：' + (error.message || '请稍后重试'), 'error');
        return false;
    } finally {
        if (button) { button.disabled = false; button.textContent = '启用并保存'; }
    }
};

// ==================== 静态绑定（每次导航重挂） ====================

GLaDOSConsole.prototype.bindWebToolsStaticControls = function () {
    const bindClick = (id, handler) => {
        const element = document.getElementById(id);
        if (element) element.onclick = handler;
    };

    const searchProvider = document.getElementById('wtSearchProvider');
    if (searchProvider) searchProvider.onchange = () => this.onWebToolsProviderChange('search');
    const fetchProvider = document.getElementById('wtFetchProvider');
    if (fetchProvider) fetchProvider.onchange = () => this.onWebToolsProviderChange('fetch');

    bindClick('wtSearchTestBtn', () => this.testWebToolsSearch());
    bindClick('wtSearchSaveBtn', () => this.saveWebToolsSearch());
    bindClick('wtFetchTestBtn', () => this.testWebToolsFetch());
    bindClick('wtFetchSaveBtn', () => this.saveWebToolsFetch());

    bindClick('wtWizardOpenBtn', () => this.openWebToolsWizard());
    bindClick('wtWizardCloseBtn', () => this.closeWebToolsWizard());
    bindClick('wtAnalyzeBtn', () => this.analyzeWebToolsDocument());
    bindClick('wtStep2BackBtn', () => this.showWebToolsWizardStep(1));
    bindClick('wtStep2DryRunBtn', () => this.runWebToolsDryRun('wtStep2Preview'));
    bindClick('wtStep2NextBtn', async () => {
        const descriptor = this.parseWebToolsDescriptor();
        if (!descriptor) return;
        if (typeof descriptor.id !== 'string' || !descriptor.id.trim()) {
            this.showWebToolsDescriptorError('描述符缺少 id，无法保存为接口。');
            return;
        }
        const ok = await this.runWebToolsDryRun('wtStep2Preview');
        if (!ok) return;
        this.renderWebToolsWizardStep3();
        this.showWebToolsWizardStep(3);
        await this.runWebToolsDryRun('wtStep3Preview', this.collectWebToolsWizardTestArgs());
    });
    bindClick('wtStep3BackBtn', () => this.showWebToolsWizardStep(2));
    bindClick('wtStep3DryRunBtn', () => this.runWebToolsDryRun('wtStep3Preview', this.collectWebToolsWizardTestArgs()));
    bindClick('wtStep3TestBtn', () => this.testWebToolsWizardConnection());
    bindClick('wtStep3NextBtn', () => {
        if (!this._wtWizard || !this._wtWizard.testResult) return;
        this.renderWebToolsWizardStep4();
        this.showWebToolsWizardStep(4);
    });
    bindClick('wtStep4BackBtn', () => this.showWebToolsWizardStep(3));
    bindClick('wtEnableBtn', () => this.enableWebToolsIntegration());

    document.querySelectorAll('#page-web-tools input[name="wtDocMode"]').forEach(radio => {
        radio.onchange = () => this.onWebToolsDocModeChange();
    });

    const nameInput = document.getElementById('wtDescriptorName');
    if (nameInput) nameInput.oninput = () => this.syncWebToolsDescriptorField('displayName', nameInput.value);
    const categorySelect = document.getElementById('wtDescriptorCategory');
    if (categorySelect) categorySelect.onchange = () => this.syncWebToolsDescriptorField('category', categorySelect.value);
    const jsonEditor = document.getElementById('wtDescriptorJson');
    if (jsonEditor) jsonEditor.oninput = () => this.onWebToolsDescriptorJsonInput();

    const integrations = document.getElementById('wtIntegrationsList');
    if (integrations) integrations.onclick = event => this.onWebToolsIntegrationsClick(event);

    const privateHosts = document.getElementById('wtPrivateHostsList');
    if (privateHosts) {
        privateHosts.onclick = event => {
            const target = event.target && event.target.closest
                ? event.target.closest('[data-wt-private-action="revoke"]') : null;
            if (!target) return;
            const host = target.dataset.wtHost || '';
            if (host) this.revokeWebToolsPrivateHost(host);
        };
    }
    bindClick('wtPrivateSaveBtn', () => this.saveWebToolsPrivatePolicy());

    const confirmCheckbox = document.getElementById('wtPrivateConfirmChecked');
    if (confirmCheckbox) {
        confirmCheckbox.onchange = () => {
            const once = document.getElementById('wtPrivateOnceBtn');
            const always = document.getElementById('wtPrivateAlwaysBtn');
            if (once) once.disabled = !confirmCheckbox.checked;
            if (always) always.disabled = !confirmCheckbox.checked;
        };
    }
    bindClick('wtPrivateCancelBtn', () => this.resolveWebToolsPrivateConfirm(null));
    bindClick('wtPrivateOnceBtn', () => this.resolveWebToolsPrivateConfirm('ONCE'));
    bindClick('wtPrivateAlwaysBtn', () => this.resolveWebToolsPrivateConfirm('ALWAYS'));

    this.showWebToolsWizardStep(1);
};
