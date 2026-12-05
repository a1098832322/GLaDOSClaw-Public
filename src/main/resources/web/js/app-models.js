// GLaDOS Web Console - Models Module

/**
 * 更新“当前激活模型”面板底部的保存状态文本。
 *
 * <p>保存态只表达在状态文本上（`#modelConfigStatus`），按钮始终保持“保存”动作语义；
 * 保存失败时也走这里，保证“文案说的状态”和“按钮是否可点”不会分叉。</p>
 *
 * @param {'dirty'|'error'|'saved'} state 状态类别，对应 CSS 的 is-dirty/is-error/is-saved
 * @param {string} text 面向用户的中文状态文案
 */
function setModelConfigStatus(state, text) {
    const statusEl = document.getElementById('modelConfigStatus');
    if (!statusEl) return;
    statusEl.textContent = text;
    statusEl.classList.toggle('is-dirty', state === 'dirty');
    statusEl.classList.toggle('is-error', state === 'error');
    statusEl.classList.toggle('is-saved', state === 'saved');
}

GLaDOSConsole.prototype.loadProviders = async function () {
        this.renderListLoading(document.getElementById('providersGrid'));
        try {
            // 加载 providers
            const providersResponse = await this.guardedRequest('models:providers', '/api/providers');
            if (!providersResponse) return;
            if (!providersResponse.ok) {
                const state = this.getHttpState(providersResponse);
                this.modelSetupState = Object.assign({}, this.modelSetupState, { providers: state });
                this.renderModelSetupSummary();
                throw new Error(await this.getResponseErrorMessage(providersResponse, '提供商列表加载失败'));
            }
            const providers = await providersResponse.json();
            this.providers = providers;
            this.modelSetupState = Object.assign({}, this.modelSetupState, {
                providers: providers.length ? (providers.some(p => p.authorized) ? 'configured' : 'unconfigured') : 'unconfigured'
            });

            // 加载 models
            const modelsResponse = await this.guardedRequest('models:list', '/api/models');
            if (!modelsResponse) return;
            if (!modelsResponse.ok) {
                const state = this.getHttpState(modelsResponse);
                this.modelSetupState = Object.assign({}, this.modelSetupState, { models: state });
                this.renderModelSetupSummary();
                throw new Error(await this.getResponseErrorMessage(modelsResponse, '模型列表加载失败'));
            }
            const models = await modelsResponse.json();
            this.models = models;
            this.modelSetupState = Object.assign({}, this.modelSetupState, {
                models: models.length ? 'registered' : 'unregistered'
            });
            this.renderModelSetupSummary();

            // 绑定"添加提供商"按钮
            const addBtn = document.getElementById('addProviderBtn');
            if (addBtn) {
                addBtn.onclick = () => this.showAddProviderModal();
            }
            // 配置加密分享：卡片重渲染后入口需要重新绑定（partial 每次导航都会重注入）
            if (typeof this.bindShareConfigControls === 'function') {
                this.bindShareConfigControls();
            }
            // N-13：空配置时把"添加入口"提到首屏——激活表单需要先有提供商才有意义，
            // 此时收起激活区（折叠而非隐藏，避免布局跳变），并给出三步引导。
            this.applyProviderEmptyState(providers.length === 0);

            // 渲染 Provider 卡片
            const grid = document.getElementById('providersGrid');
            const isLastProvider = providers.length <= 1;
            if (!providers.length) {
                this.markListDataLoaded(grid);
                this.renderDataState(grid, 'empty', {
                    emptyTitle: '还没有配置提供商',
                    emptyDetail: '先添加提供商，再登记模型，最后在当前激活模型中选择要使用的一个。',
                    actionLabel: '+ 添加提供商',
                    onAction: () => this.showAddProviderModal()
                });
                this.updateProviderSelect(providers);
                return;
            }
            grid.innerHTML = providers.map(p => {
                const apiKeyDisplay = p.apiKey
                    ? `<span class="provider-field-value masked">${this.maskApiKey(p.apiKey)}</span>`
                    : `<span class="provider-field-value not-set">未设置</span>`;
                const baseUrlDisplay = p.apiBase
                    ? `<span class="provider-field-value" title="${this.escapeHtml(p.apiBase)}">${this.escapeHtml(this.truncateUrl(p.apiBase))}</span>`
                    : `<span class="provider-field-value not-set">未设置</span>`;

                const displayTitle = (p.displayName && p.displayName.trim()) ? p.displayName.trim() : this.capitalize(p.name);

                return `
                <div class="provider-card" data-provider="${this.escapeHtml(p.name)}">
                    <div class="provider-card-header">
                        <span class="provider-card-title">${this.escapeHtml(displayTitle)}</span>
                        <span class="badge ${p.authorized ? 'badge-success' : 'badge-disabled'}">
                            ${p.authorized ? '已配置凭据' : '未配置凭据'}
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
                        <button class="btn btn-text" ${this.actionAttributes('editProvider', [p.name])}>✏️ 设置</button>
                        <button class="btn btn-text" ${this.actionAttributes('open-model-management', [p.name])}>管理模型</button>
                        <div class="provider-more">
                            <button class="btn btn-text" type="button" aria-haspopup="true" aria-expanded="false"
                                ${this.actionAttributes('toggle-provider-more', [p.name])}>⋯ 更多</button>
                            <div class="provider-more-menu" hidden>
                                <button class="btn btn-text" ${this.actionAttributes('shareProvider', [p.name])}>📤 分享此提供商</button>
                                <button class="btn btn-text btn-danger" ${this.actionAttributes('deleteProvider', [p.name])}
                                    ${isLastProvider ? 'disabled title="至少需要保留一个提供商"' : ''}>🗑️ 删除提供商</button>
                                <p class="provider-more-note">删除后，引用该提供商的主对话、子代理与识图模型会一并失效；服务端会在删除前确认引用。</p>
                            </div>
                        </div>
                    </div>
                </div>
                `;
            }).join('');

            // 更新 Provider 下拉框
            this.updateProviderSelect(providers);
            this.markListDataLoaded(grid);
        } catch (error) {
            GLaDOSLogger.error('Failed to load providers:', error);
            const grid = document.getElementById('providersGrid');
            const state = this.modelSetupState?.providers;
            this.handleListLoadFailure(grid, state === 'unauthorized' || state === 'forbidden' ? state : 'error', {
                detail: error.message,
                onRetry: () => this.loadProviders()
            });
        }
};

/**
 * N-13：空配置首屏引导——无提供商时激活表单只给前置说明，把"添加提供商"
 * 提到首屏；已有配置恢复手动保存（激活区展开、危险管理收进更多菜单）。
 */
GLaDOSConsole.prototype.applyProviderEmptyState = function (empty) {
    this._providersEmpty = empty === true;
    const guide = document.getElementById('providerSetupGuide');
    if (guide) guide.hidden = !empty;
    const activateSection = document.getElementById('activeModelSection');
    if (activateSection) {
        activateSection.classList.toggle('is-locked', empty);
        const details = activateSection.querySelector('.model-activate-prerequisite');
        if (details) details.open = !empty;
    }
};

/** N-13：危险管理（删除提供商）收进"更多"菜单；支持点击外部/Escape 关闭与键盘可达。 */
GLaDOSConsole.prototype.toggleProviderMoreMenu = function (providerName, control) {
    const card = control && control.closest ? control.closest('.provider-card')
        : document.querySelector('.provider-card[data-provider="' + providerName + '"]');
    if (!card) return;
    const menu = card.querySelector('.provider-more-menu');
    if (!menu) return;
    const trigger = card.querySelector('.provider-more > button');
    const willOpen = menu.hidden;

    // 一次只开一个菜单：关闭其它卡片，并清理上一次的监听器（否则会越积越多）。
    this.closeProviderMoreMenus({ except: willOpen ? menu : null });

    if (!willOpen) {
        menu.hidden = true;
        if (trigger) {
            trigger.setAttribute('aria-expanded', 'false');
            trigger.focus();
        }
        return;
    }

    menu.hidden = false;
    if (trigger) trigger.setAttribute('aria-expanded', 'true');
    this.positionProviderMoreMenu(menu, trigger);

    const onKeydown = (event) => {
        if (event.key !== 'Escape') return;
        event.stopPropagation();
        menu.hidden = true;
        if (trigger) {
            trigger.setAttribute('aria-expanded', 'false');
            trigger.focus();
        }
        cleanup();
    };
    const onPointerDown = (event) => {
        if (menu.contains(event.target) || (trigger && trigger.contains(event.target))) return;
        menu.hidden = true;
        if (trigger) trigger.setAttribute('aria-expanded', 'false');
        cleanup();
    };
    const cleanup = () => {
        document.removeEventListener('keydown', onKeydown, true);
        document.removeEventListener('click', onPointerDown, true);
        this._providerMenuCleanup = null;
    };
    this._providerMenuCleanup = cleanup;
    // 捕获阶段：菜单里的按钮点击不受影响，点别处则先收起。
    document.addEventListener('keydown', onKeydown, true);
    document.addEventListener('click', onPointerDown, true);
    this._providerMenuTrigger = trigger;
};

/** 关闭所有提供商"更多"菜单（可保留一个正在打开的），并解绑旧监听器。 */
GLaDOSConsole.prototype.closeProviderMoreMenus = function (options = {}) {
    if (typeof this._providerMenuCleanup === 'function') this._providerMenuCleanup();
    document.querySelectorAll('.provider-more-menu').forEach(node => {
        if (node === options.except) return;
        node.hidden = true;
        node.classList.remove('opens-up');
    });
    document.querySelectorAll('.provider-more > button[aria-expanded]').forEach(node => {
        const card = node.closest('.provider-card');
        if (card && card.querySelector('.provider-more-menu') === options.except) return;
        node.setAttribute('aria-expanded', 'false');
    });
};

/**
 * 浮层定位：空间不够时向上展开，避免菜单被视口底部裁掉。
 * 只翻转方向，不用提高 z-index 掩盖裁剪问题。
 */
GLaDOSConsole.prototype.positionProviderMoreMenu = function (menu, trigger) {
    if (!trigger) return;
    menu.classList.remove('opens-up');
    const rect = trigger.getBoundingClientRect();
    const menuHeight = menu.offsetHeight || 0;
    const spaceBelow = window.innerHeight - rect.bottom;
    if (spaceBelow < menuHeight + 12 && rect.top > spaceBelow) {
        menu.classList.add('opens-up');
    }
};

GLaDOSConsole.prototype.renderModelSetupSummary = function () {    const host = document.getElementById('modelSetupSummary');
    if (!host) return;
    const state = this.modelSetupState || {};
    const labels = {
        providers: state.providers === 'configured' ? ['已配置', 'ready'] : state.providers === 'unconfigured' ? ['未配置', 'warning'] : state.providers === 'unauthorized' ? ['登录已失效', 'error'] : state.providers === 'forbidden' ? ['无权限', 'error'] : ['状态未知', 'unknown'],
        models: state.models === 'registered' ? ['已登记', 'ready'] : state.models === 'unregistered' ? ['未登记', 'warning'] : state.models === 'unauthorized' ? ['登录已失效', 'error'] : state.models === 'forbidden' ? ['无权限', 'error'] : ['状态未知', 'unknown'],
        active: state.active === 'active' ? [state.activeLabel || '已激活', 'ready'] : state.active === 'inactive' ? ['未激活', 'warning'] : state.active === 'unauthorized' ? ['登录已失效', 'error'] : state.active === 'forbidden' ? ['无权限', 'error'] : ['状态未知', 'unknown']
    };
    host.innerHTML = [['provider', '提供商', labels.providers], ['model', '模型', labels.models], ['active', '当前激活', labels.active]].map(item =>
        `<div class="model-setup-step"><span class="model-setup-step-index">${item[0] === 'provider' ? '1' : item[0] === 'model' ? '2' : '3'}</span><div><strong>${item[1]}</strong><span class="model-setup-status model-setup-status-${item[2][1]}">${this.escapeHtml(item[2][0])}</span></div></div>`
    ).join('<span class="model-setup-arrow" aria-hidden="true">→</span>');
};

    /**
     * 加载模型管理页面（带分页、筛选、模糊查询）
     */
GLaDOSConsole.prototype.loadModelManagement = async function () {
        // 初始化状态：筛选条件与 Tab 也是状态的一部分，DOM 控件只是它的展示。
        if (!this.modelMgmtState) {
            this.modelMgmtState = {
                currentPage: 1,
                pageSize: 10,
                providerFilter: '',
                nameFilter: '',
                activeTab: 'text',
                totalItems: 0,
                totalPages: 0
            };
        }
        if (typeof this.modelMgmtState.providerFilter !== 'string') this.modelMgmtState.providerFilter = '';
        if (typeof this.modelMgmtState.nameFilter !== 'string') this.modelMgmtState.nameFilter = '';

        // 文本/生图/视频三个 Tab 的失败态必须同步呈现（OPT-IMG-001）：
        // 任一请求失败时所有表格都不能伪装成"没有模型"或停留旧态而不说明。
        // 生图 Tab 多一列「执行方式」，colspan 必须跟着列数走，否则错误行会错位。
        const renderBothFailure = (state, detail) => {
            [['modelsMgmtTableBody', 11], ['modelsImageTableBody', 12], ['modelsVideoTableBody', 11]].forEach(([id, colspan]) => {
                const tbody = document.getElementById(id);
                if (tbody) this.handleListLoadFailure(tbody, state, { colspan, detail, onRetry: () => this.loadModelManagement() });
            });
        };

        try {
            // 加载 providers 和 models。model-management 用自己的 key 前缀，
            // 与「模型设置」页各自独立取消，离开哪一页只作废哪一页的请求。
            const providersResponse = await this.guardedRequest('model-management:providers', '/api/providers');
            if (!providersResponse) return;
            if (!providersResponse.ok) {
                renderBothFailure(this.getHttpState(providersResponse), '提供商列表加载失败');
                throw new Error(await this.getResponseErrorMessage(providersResponse, '提供商列表加载失败'));
            }
            this.providers = await providersResponse.json();

            const modelsResponse = await this.guardedRequest('model-management:list', '/api/models');
            if (!modelsResponse) return;
            if (!modelsResponse.ok) {
                // 有上次数据时 handleListLoadFailure 会保留列表并就地标注，不闪空。
                renderBothFailure(this.getHttpState(modelsResponse), '模型列表加载失败');
                this._modelMgmtStale = true;
                throw new Error(await this.getResponseErrorMessage(modelsResponse, '模型列表加载失败'));
            }
            this.models = await modelsResponse.json();
            this._modelMgmtStale = false;

            // 初始化筛选下拉框
            this.initModelFilters();
            if (this.modelMgmtProviderContext) {
                // 从提供商页“管理模型”跳进来：按提供商预置筛选，走同一份状态。
                this.modelMgmtState.providerFilter = this.modelMgmtProviderContext;
                this.modelMgmtState.currentPage = 1;
                this.modelMgmtProviderContext = '';
            }

            // 恢复 page size 选择器的值
            const pageSizeSelect = document.getElementById('modelPageSize');
            if (pageSizeSelect) {
                pageSizeSelect.value = this.modelMgmtState.pageSize;
            }

            // 把统一状态同步到筛选控件后再渲染：刷新列表不得清空用户正在用的筛选。
            this.syncModelFilterControls();

            // 渲染模型管理表格（带分页和筛选；各 Tab 按自己的口径渲染）
            this.renderModelManagementTable();
            this.markListDataLoaded(document.getElementById('modelsMgmtTableBody'));
            this.markListDataLoaded(document.getElementById('modelsImageTableBody'));
            this.markListDataLoaded(document.getElementById('modelsVideoTableBody'));

            // 绑定添加模型按钮
            const addBtn = document.getElementById('addModelMgmtBtn');
            if (addBtn) {
                addBtn.onclick = () => this.showAddModelModal();
            }

            // 绑定类型 Tab、分页按钮和筛选事件
            this.bindModelTypeTabs();
            this.bindModelPagination();
            this.bindModelFilterEvents();
        } catch (error) {
            if (GLaDOSConsole.isCancellation(error)) return;
            GLaDOSLogger.error('Failed to load model management:', error);
            [['modelsMgmtTableBody', 11], ['modelsImageTableBody', 12], ['modelsVideoTableBody', 11]].forEach(([id, colspan]) => {
                const tbody = document.getElementById(id);
                if (tbody && !tbody.querySelector('.data-state') && !tbody.querySelector('.stale-notice')) {
                    this.handleListLoadFailure(tbody, 'error', { colspan, detail: error.message, onRetry: () => this.loadModelManagement() });
                }
            });
        }
};

/** 清除模型管理筛选：只还原筛选控件，不改变分页大小与已选范围。 */
GLaDOSConsole.prototype.clearModelFilters = function () {
        if (this.modelMgmtState) {
            this.modelMgmtState.providerFilter = '';
            this.modelMgmtState.nameFilter = '';
            this.modelMgmtState.currentPage = 1;
        }
        this.syncModelFilterControls();
        this.renderModelManagementTable();
};

/** 把统一状态里的筛选值写回 DOM 控件（状态是数据源，控件只是展示）。 */
GLaDOSConsole.prototype.syncModelFilterControls = function () {
        if (!this.modelMgmtState) return;
        const providerFilter = document.getElementById('filterModelProvider');
        const nameFilter = document.getElementById('filterModelName');
        if (providerFilter) providerFilter.value = this.modelMgmtState.providerFilter || '';
        if (nameFilter) nameFilter.value = this.modelMgmtState.nameFilter || '';
};

/**
 * 切换模型管理页类型 Tab（OPT-IMG-001）：只改可见性与 ARIA 状态。
 * 三个 Tab 共用同一份 ModelDefinition 与 CRUD，切换不产生第二份数据；
 * 数据尚未加载（或加载失败）时不重渲染，保留既有错误态。
 */
GLaDOSConsole.prototype.switchModelTypeTab = function (tab, options = {}) {
    const normalized = tab === 'image' || tab === 'video' ? tab : 'text';
    this.modelMgmtTab = normalized;
    if (this.modelMgmtState) this.modelMgmtState.activeTab = normalized;
    const tabIds = { text: 'modelTabText', image: 'modelTabImage', video: 'modelTabVideo' };
    const panelIds = { text: 'modelPanelText', image: 'modelPanelImage', video: 'modelPanelVideo' };
    Object.entries(tabIds).forEach(([key, id]) => {
        const el = document.getElementById(id);
        if (!el) return;
        el.classList.toggle('active', key === normalized);
        el.setAttribute('aria-selected', String(key === normalized));
        el.tabIndex = key === normalized ? 0 : -1;
    });
    Object.entries(panelIds).forEach(([key, id]) => {
        const el = document.getElementById(id);
        if (el) el.hidden = key !== normalized;
    });
    if (options.focus) document.getElementById(tabIds[normalized])?.focus();
    if (Array.isArray(this.models)) {
        // 切 Tab 只换口径，不清空筛选、也不强制回到第一页：
        // 页码溢出交由 renderModelManagementTable 收敛到最后一页。
        this.renderModelManagementTable();
    }
};

/** 绑定类型 Tab 的点击与键盘操作（roving tabindex：←/→/Home/End）。 */
GLaDOSConsole.prototype.bindModelTypeTabs = function () {
    const textTab = document.getElementById('modelTabText');
    const imageTab = document.getElementById('modelTabImage');
    const videoTab = document.getElementById('modelTabVideo');
    if (!textTab || !imageTab) return;
    // 页面部分在每次导航时重注入：元素级绑定必须每次重挂；键盘监听按元素只挂一次。
    textTab.onclick = () => this.switchModelTypeTab('text');
    imageTab.onclick = () => this.switchModelTypeTab('image');
    if (videoTab) videoTab.onclick = () => this.switchModelTypeTab('video');
    // Tab 也来自状态：切换页面再返回时回到用户上次停留的 Tab。
    const activeTab = ['image', 'video'].includes(this.modelMgmtState?.activeTab) ? this.modelMgmtState.activeTab : 'text';
    if (this.modelMgmtTab !== activeTab) this.modelMgmtTab = activeTab;
    this.switchModelTypeTab(activeTab);
    const tablist = textTab.parentElement;
    if (tablist && !tablist.dataset.tabKeysBound) {
        tablist.dataset.tabKeysBound = 'true';
        tablist.addEventListener('keydown', (event) => {
            const tabs = [textTab, imageTab, videoTab].filter(Boolean);
            const index = tabs.indexOf(document.activeElement);
            if (index === -1) return;
            let next = null;
            if (event.key === 'ArrowRight' || event.key === 'ArrowDown') next = tabs[(index + 1) % tabs.length];
            else if (event.key === 'ArrowLeft' || event.key === 'ArrowUp') next = tabs[(index - 1 + tabs.length) % tabs.length];
            else if (event.key === 'Home') next = tabs[0];
            else if (event.key === 'End') next = tabs[tabs.length - 1];
            if (next) {
                event.preventDefault();
                this.switchModelTypeTab(next === imageTab ? 'image' : next === videoTab ? 'video' : 'text', { focus: true });
            }
        });
    }
};

/**
 * 模型详情：表格列被省略的长内容在这里完整展示，并可一键复制。
 * 全部字段来自已加载的模型列表，不额外请求也不显示未返回的字段。
 */
GLaDOSConsole.prototype.viewModelDetail = function (modelName) {
        const model = (this.models || []).find(item => item.name === modelName);
        if (!model) {
            this.showToast('未能找到该模型的信息，请刷新后重试', 'warning');
            return;
        }
        const row = (label, value, options = {}) => {
            const text = value === null || value === undefined || value === '' ? '未设置' : String(value);
            const copy = options.copy
                ? `<button class="btn btn-text" type="button" data-copy-label="${this.escapeHtml(label)}" data-copy-value="${this.escapeHtml(text)}">复制</button>`
                : '';
            return `<div class="model-detail-row">
                    <span class="model-detail-label">${this.escapeHtml(label)}</span>
                    <span class="model-detail-value${options.mono ? ' is-mono' : ''}">${this.escapeHtml(text)}</span>
                    ${copy}
                </div>`;
        };
        const flags = [
            ['支持思考', model.supportsThinking],
            ['多模态（可用于识图）', model.supportsVision]
        ].map(([label, on]) => `<span class="badge ${on ? 'badge-success' : 'badge-disabled'}">${label}：${on ? '是' : '否'}</span>`).join(' ');
        const active = this.currentActiveModel === model.name;
        // 异步执行摘要：只回显配置事实（路径/模板/状态/上限），不回显任何 Key。
        const asyncTask = model.imageExecution && model.imageExecution.async_task;
        const asyncSection = (model.type === 'image' || model.type === 'multimodal' || asyncTask) ? `
            <section class="model-detail-section">
                <div class="skill-detail-header"><h4>生图执行方式</h4>
                    <span class="badge ${asyncTask ? 'badge-active' : 'badge-outline'}">${asyncTask ? '异步' : '同步'}</span>
                </div>
                ${asyncTask ? `<div class="model-detail-grid">
                    ${row('任务协议', asyncTask.protocol || 'rest_json_task', { mono: true })}
                    ${row('提交路径', (asyncTask.submit || {}).path || '', { mono: true })}
                    ${row('提交注入 async', (asyncTask.submit || {}).add_json_fields?.async === true ? '是' : '否')}
                    ${row('轮询模板', (asyncTask.poll || {}).path_template || '', { mono: true })}
                    ${row('轮询基址', (asyncTask.poll || {}).poll_base_url || '跟随提供商 apiBase')}
                    ${row('状态字段路径', (asyncTask.response || {}).pending_status_path || '$.status', { mono: true })}
                    ${row('处理中状态', Array.isArray((asyncTask.poll || {}).pending_statuses) ? asyncTask.poll.pending_statuses.join(', ') : '')}
                    ${row('成功状态', Array.isArray((asyncTask.poll || {}).success_statuses) ? asyncTask.poll.success_statuses.join(', ') : '')}
                    ${row('失败状态', Array.isArray((asyncTask.poll || {}).failure_statuses) ? asyncTask.poll.failure_statuses.join(', ') : '')}
                    ${row('图片数组路径', (asyncTask.result || {}).images_path || '', { mono: true })}
                    ${row('轮询间隔', asyncTask.poll?.interval_ms != null ? asyncTask.poll.interval_ms + ' ms' : '')}
                    ${row('单张总超时', asyncTask.poll?.timeout_ms != null ? asyncTask.poll.timeout_ms + ' ms' : '')}
                    ${row('最大轮询次数', asyncTask.poll?.max_attempts != null ? asyncTask.poll.max_attempts : '')}
                    ${row('允许 HTTP', asyncTask.allow_insecure_http === true ? '是（仅限本机/受信内网）' : '否')}
                    ${row('额外允许主机', Array.isArray(asyncTask.extra_allowed_hosts) && asyncTask.extra_allowed_hosts.length ? asyncTask.extra_allowed_hosts.join(', ') : '')}
                </div>` : '<p class="skill-detail-description">该模型一次请求直接返回图片，未配置异步任务。</p>'}
            </section>` : '';
        // 视频模型（VGI-01）：能力/协议/秒成本 + 异步执行配置（视频只走异步）。
        const videoTask = model.videoExecution && model.videoExecution.async_task;
        const videoSection = model.type === 'video' ? `
            <section class="model-detail-section">
                <div class="skill-detail-header"><h4>视频执行方式</h4>
                    <span class="badge ${videoTask ? 'badge-active' : 'badge-outline'}">${videoTask ? '异步' : '未配置'}</span>
                </div>
                <div class="model-detail-grid">
                    ${row('视频能力', Array.isArray(model.videoCapabilities) ? model.videoCapabilities.join(', ') : '')}
                    ${row('视频协议', model.videoProtocol || 'none', { mono: true })}
                    ${row('每秒成本', model.costPerSecond != null && model.costPerSecond > 0 ? '¥' + model.costPerSecond + '/秒' : '')}
                    ${videoTask ? row('任务协议', videoTask.protocol || 'rest_json_task', { mono: true }) : ''}
                    ${videoTask ? row('提交路径', (videoTask.submit || {}).path || '', { mono: true }) : ''}
                    ${videoTask ? row('提交额外请求头', (videoTask.submit || {}).add_headers ? JSON.stringify(videoTask.submit.add_headers) : '') : ''}
                    ${videoTask ? row('任务 ID 路径', (videoTask.response || {}).task_id_path || '', { mono: true }) : ''}
                    ${videoTask ? row('轮询模板', (videoTask.poll || {}).path_template || '', { mono: true }) : ''}
                    ${videoTask ? row('状态字段路径', (videoTask.response || {}).pending_status_path || '$.status', { mono: true }) : ''}
                    ${videoTask ? row('处理中状态', Array.isArray((videoTask.poll || {}).pending_statuses) ? videoTask.poll.pending_statuses.join(', ') : '') : ''}
                    ${videoTask ? row('成功状态', Array.isArray((videoTask.poll || {}).success_statuses) ? videoTask.poll.success_statuses.join(', ') : '') : ''}
                    ${videoTask ? row('失败状态', Array.isArray((videoTask.poll || {}).failure_statuses) ? videoTask.poll.failure_statuses.join(', ') : '') : ''}
                    ${videoTask ? row('轮询间隔', videoTask.poll?.interval_ms != null ? videoTask.poll.interval_ms + ' ms' : '') : ''}
                    ${videoTask ? row('总超时', videoTask.poll?.timeout_ms != null ? videoTask.poll.timeout_ms + ' ms' : '') : ''}
                    ${videoTask ? row('最大轮询次数', videoTask.poll?.max_attempts != null ? videoTask.poll.max_attempts : '') : ''}
                    ${videoTask ? row('结果提取', '$.output.video_url（引擎固定）', { mono: true }) : ''}
                </div>
            </section>` : '';
        this.showModal(`模型详情：${model.name}`, `
            <div class="model-detail-flags">${flags}<span class="badge ${active ? 'badge-success' : 'badge-outline'}">${active ? '当前激活' : '未激活'}</span></div>
            <div class="model-detail-grid">
                ${row('模型名称', model.name, { copy: true })}
                ${row('提供商', this.capitalize(model.provider || ''))}
                ${row('实际模型', model.model, { copy: true, mono: true })}
                ${row('上下文长度', model.maxContextSize ? this.formatNumber(model.maxContextSize) : '')}
                ${row('最大输出 Token', model.maxOutputTokens ? this.formatNumber(model.maxOutputTokens) : '按兼容默认值')}
                ${row('聊天协议', model.chatProtocol || 'CHAT_COMPLETIONS', { mono: true })}
                ${row('上游响应存储与上下文串联', model.responsesStateful ? '已显式开启' : '关闭')}
                ${row('屏蔽参数', (model.unsupportedParams || []).join(', ') || '无', { mono: true })}
                ${row('思考请求协议', model.thinkingProtocol || 'none', { mono: true })}
                ${row('思考档位', Array.isArray(model.thinkingLevels) ? model.thinkingLevels.join(', ') : '')}
                ${row('默认思考档位', model.thinkingDefaultLevel || '')}
                ${row('最大并发', model.maxConcurrency > 0 ? this.formatNumber(model.maxConcurrency) : '')}
                ${row('RPM 限制', model.rpmLimit > 0 ? this.formatNumber(model.rpmLimit) : '')}
            </div>
            ${asyncSection}
            ${videoSection}
            <section class="model-detail-section">
                <div class="skill-detail-header"><h4>模型描述</h4>
                    ${model.description ? `<button class="btn btn-text" type="button" data-copy-label="模型描述" data-copy-value="${this.escapeHtml(model.description)}">复制描述</button>` : ''}
                </div>
                <p class="skill-detail-description">${this.escapeHtml(model.description || '未填写描述')}</p>
            </section>
        `, null, '关闭');
        this.bindCopyButtons(document.getElementById('modalBody'));
};

    /**
     * 渲染模型管理表格（带分页、筛选、模糊查询）。
     * OPT-IMG-001：文本/生图两个 Tab 共用同一份模型数据与分页状态，
     * 每次都把两个表格各按自己的列口径渲染，切换 Tab 只改可见性。
     */
GLaDOSConsole.prototype.renderModelManagementTable = function () {
        if (!Array.isArray(this.models)) return;

        const allModels = this.models;
        this.modelProbeStates = this.modelProbeStates || {};
        this.modelTestImageStates = this.modelTestImageStates || {};

        // --- 读取筛选条件：统一从状态取，DOM 只是它的展示 ---
        const providerFilter = this.modelMgmtState.providerFilter || '';
        const nameFilterRaw = this.modelMgmtState.nameFilter || '';
        const nameFilter = nameFilterRaw.toLowerCase().trim();
        const isFiltered = Boolean(providerFilter || nameFilterRaw);

        // --- 读取 page size ---
        const pageSizeSelect = document.getElementById('modelPageSize');
        if (pageSizeSelect) {
            this.modelMgmtState.pageSize = parseInt(pageSizeSelect.value) || 10;
        }

        // --- 应用筛选：先按 Tab 口径，再按用户筛选 ---
        const imageCapable = (m) => m.type === 'image' || m.type === 'multimodal'
            || (Array.isArray(m.imageCapabilities) && m.imageCapabilities.length > 0);
        const baseFiltered = allModels.filter(m => {
            if (providerFilter && m.provider !== providerFilter) return false;
            if (nameFilter && !(m.name || '').toLowerCase().includes(nameFilter)) return false;
            return true;
        });
        const textModels = baseFiltered.filter(m => m.type !== 'image' && m.type !== 'video');
        const imageModels = baseFiltered.filter(imageCapable);
        const videoModels = baseFiltered.filter(m => m.type === 'video');

        // --- 分页计算（当前 Tab 口径；当前页码溢出时收敛） ---
        const currentTab = this.modelMgmtTab === 'image' ? 'image' : this.modelMgmtTab === 'video' ? 'video' : 'text';
        const tabModels = currentTab === 'image' ? imageModels : currentTab === 'video' ? videoModels : textModels;
        this.modelMgmtState.totalItems = tabModels.length;
        this.modelMgmtState.totalPages = Math.ceil(tabModels.length / this.modelMgmtState.pageSize) || 1;
        if (this.modelMgmtState.currentPage > this.modelMgmtState.totalPages) {
            this.modelMgmtState.currentPage = this.modelMgmtState.totalPages;
        }
        if (this.modelMgmtState.currentPage < 1) {
            this.modelMgmtState.currentPage = 1;
        }
        const startIndex = (this.modelMgmtState.currentPage - 1) * this.modelMgmtState.pageSize;
        const pageModels = tabModels.slice(startIndex, startIndex + this.modelMgmtState.pageSize);

        const statusBadge = (model) => {
            const isCurrentActive = model.name === (this.currentActiveModel || '');
            return isCurrentActive
                ? '<span class="badge badge-success">使用中</span>'
                : (model.authorized
                    ? '<span class="badge badge-active">已授权</span>'
                    : '<span class="badge badge-disabled">未授权</span>');
        };
        // 复制入口是"打开复制弹窗"，不立即创建；参数用模型唯一名称而不是数组下标。
        const actionsCell = (model, { withProbe, probeState }) => {
            // "测试配置"结果只来自用户显式点击（页面加载/保存/启动都不会触发），
            // 展示分类 + 耗时，不显示任何凭据。
            const testState = this.modelTestImageStates?.[model.name];
            const testResultHtml = testState
                ? (testState.pending
                    ? '<span class="model-probe-result model-probe-pending">测试中...</span>'
                    : `<span class="model-probe-result ${testState.ok ? 'model-probe-success' : 'model-probe-error'}" title="${this.escapeHtml(testState.message || '')}">${testState.ok ? '✓' : '✕'} ${this.escapeHtml(this.imageTestCategoryText(testState.category))}${testState.elapsedMs ? ` · ${this.escapeHtml(String(testState.elapsedMs))} ms` : ''}</span>`)
                : '';
            return `
            <td>
                <div class="model-actions">
                    <button class="btn btn-sm" ${this.actionAttributes('viewModelDetail', [model.name])}>详情</button>
                    ${withProbe ? `<button class="btn btn-sm btn-probe" data-model-probe-button="${this.escapeHtml(model.name)}" ${this.actionAttributes('probeModel', [model.name])} ${probeState?.pending ? 'disabled' : ''}>${probeState?.pending ? '检测中...' : (probeState ? '重新检测' : '检测')}</button>` : ''}
                    ${this.imageExecutionModeOf(model) === 'async' ? `<button class="btn btn-sm btn-test-image" data-model-test-image="${this.escapeHtml(model.name)}" title="真实提交一次异步生图任务并轮询，可能产生费用" ${this.actionAttributes('testImageExecution', [model.name])} ${testState?.pending ? 'disabled' : ''}>${testState?.pending ? '测试中...' : '测试配置'}</button>` : ''}
                    <button class="btn btn-sm btn-copy" title="复制模型配置" ${this.actionAttributes('copyModel', [model.name])}>复制</button>
                    <button class="btn btn-sm btn-edit" ${this.actionAttributes('editModel', [model.name])}>编辑</button>
                    <button class="btn btn-sm btn-delete" ${this.actionAttributes('deleteModel', [model.name])}>删除</button>
                </div>
                ${withProbe ? (probeState
                    ? (probeState.pending
                        ? '<span class="model-probe-result model-probe-pending">检测中...</span>'
                        : probeState.ok
                            ? `<span class="model-probe-result model-probe-success" title="${this.escapeHtml(probeState.preview || '')}">✓ ${this.escapeHtml(String(probeState.latencyMs))} ms${probeState.preview ? ` · ${this.escapeHtml(probeState.preview)}` : ''}</span>`
                            : `<span class="model-probe-result model-probe-error" title="${this.escapeHtml(probeState.message || '')}">✕ ${this.escapeHtml(probeState.message || '检测失败')}${probeState.statusCode ? ` · HTTP ${this.escapeHtml(String(probeState.statusCode))}` : ''}</span>`)
                    : '') : ''}
                ${testResultHtml}
            </td>`;
        };

        const emptyStateOptions = (tab) => ({
            emptyTitle: tab === 'image' ? '还没有登记生图模型' : tab === 'video' ? '还没有登记视频模型' : '还没有登记模型',
            emptyDetail: tab === 'image'
                ? '先配置提供商，再登记图像模型（需选择图像能力与生图协议）。'
                : tab === 'video'
                    ? '先配置提供商，再登记视频模型（需选择视频能力、dashscope_video 协议与异步执行配置）。'
                    : '先配置提供商，再登记一个模型。',
            filteredDetail: `没有符合当前筛选条件的${tab === 'image' ? '生图' : tab === 'video' ? '视频' : ''}模型。`,
            onClearFilter: () => this.clearModelFilters(),
            actionLabel: isFiltered ? '' : '+ 添加模型',
            onAction: () => this.showAddModelModal()
        });

        const renderRows = (models, rowHtml) => models.map(rowHtml).join('');
        const staleOptions = (colspan) => ({ colspan, onRetry: () => this.loadModelManagement() });

        // --- 文本 Tab（原有列口径，去掉生图专属列） ---
        const textTbody = document.getElementById('modelsMgmtTableBody');
        if (textTbody) {
            if (textModels.length === 0) {
                this.renderTableState(textTbody, isFiltered ? 'filtered' : 'empty', 11, emptyStateOptions('text'));
            } else {
                const currentModel = this.currentActiveModel || '';
                textTbody.innerHTML = renderRows(textModels, model => {
                    const providerName = model.provider || '';
                    const thinkingBadge = model.supportsThinking
                        ? '<span class="badge badge-thinking">支持</span>'
                        : '<span class="badge" style="opacity:0.4">-</span>';
                    const visionBadge = model.supportsVision
                        ? '<span class="badge badge-thinking" style="background:rgba(16,185,129,0.1);color:#10b981;">👁 视觉</span>'
                        : '<span class="badge" style="opacity:0.4">-</span>';
                    const probeState = this.modelProbeStates[model.name];
                    const description = model.description || '-';
                    return `
                        <tr>
                            <td><strong class="model-name-cell" title="${this.escapeHtml(model.name)}">${this.escapeHtml(model.name)}</strong></td>
                            <td>${this.escapeHtml(this.capitalize(providerName))}</td>
                            <td><code>${this.escapeHtml(model.model)}</code></td>
                            <td class="col-context">${model.maxContextSize ? this.formatNumber(model.maxContextSize) : '-'}</td>
                            <td class="col-limit">${model.maxConcurrency > 0 ? this.formatNumber(model.maxConcurrency) : '-'}</td>
                            <td class="col-limit">${model.rpmLimit > 0 ? this.formatNumber(model.rpmLimit) : '-'}</td>
                            <td class="model-description-cell" title="${this.escapeHtml(description)}">${this.escapeHtml(description)}</td>
                            <td class="col-status">${model.name === currentModel
                                ? '<span class="badge badge-success">使用中</span>'
                                : (model.authorized ? '<span class="badge badge-active">已授权</span>' : '<span class="badge badge-disabled">未授权</span>')}</td>
                            <td class="col-think">${thinkingBadge}</td>
                            <td class="col-vision">${visionBadge}</td>
                            ${actionsCell(model, { withProbe: true, probeState })}
                        </tr>
                    `;
                });
            }
            if (this._modelMgmtStale) this.renderStaleNotice(textTbody, staleOptions(11));
        }

        // --- 生图 Tab（只保留生图相关字段 + 公共限流字段） ---
        const imageTbody = document.getElementById('modelsImageTableBody');
        if (imageTbody) {
            if (imageModels.length === 0) {
                this.renderTableState(imageTbody, isFiltered ? 'filtered' : 'empty', 12, emptyStateOptions('image'));
            } else {
                imageTbody.innerHTML = renderRows(imageModels, model => `
                    <tr>
                        <td><strong class="model-name-cell" title="${this.escapeHtml(model.name)}">${this.escapeHtml(model.name)}</strong></td>
                        <td>${this.escapeHtml(this.capitalize(model.provider || ''))}</td>
                        <td><code>${this.escapeHtml(model.model)}</code></td>
                        <td class="col-type">${this.modelTypeBadge(model)}</td>
                        <td class="col-image-cap">${this.modelImageCapabilityText(model)}</td>
                        <td class="col-image-protocol"><code>${this.escapeHtml(model.imageProtocol || '-')}</code></td>
                        <td class="col-exec-mode">${this.modelExecutionBadge(model)}</td>
                        <td class="col-cost">${this.modelCostText(model)}</td>
                        <td class="col-limit">${model.maxConcurrency > 0 ? this.formatNumber(model.maxConcurrency) : '-'}</td>
                        <td class="col-limit">${model.rpmLimit > 0 ? this.formatNumber(model.rpmLimit) : '-'}</td>
                        <td class="col-status"><div class="model-status-stack">${statusBadge(model)}${this.modelStatusBadge(model)}</div></td>
                        ${actionsCell(model, { withProbe: false })}
                    </tr>
                `);
            }
            if (this._modelMgmtStale) this.renderStaleNotice(imageTbody, staleOptions(12));
        }

        // --- 视频 Tab（视频只走异步，执行方式恒为异步；VGI-01） ---
        const videoTbody = document.getElementById('modelsVideoTableBody');
        if (videoTbody) {
            if (videoModels.length === 0) {
                this.renderTableState(videoTbody, isFiltered ? 'filtered' : 'empty', 11, emptyStateOptions('video'));
            } else {
                videoTbody.innerHTML = renderRows(videoModels, model => `
                    <tr>
                        <td><strong class="model-name-cell" title="${this.escapeHtml(model.name)}">${this.escapeHtml(model.name)}</strong></td>
                        <td>${this.escapeHtml(this.capitalize(model.provider || ''))}</td>
                        <td><code>${this.escapeHtml(model.model)}</code></td>
                        <td class="col-image-cap">${this.modelVideoCapabilityText(model)}</td>
                        <td class="col-image-protocol"><code>${this.escapeHtml(model.videoProtocol || '-')}</code></td>
                        <td class="col-exec-mode"><span class="badge badge-active" title="视频 API 仅支持异步：提交任务后轮询取回视频">异步</span></td>
                        <td class="col-cost">${this.modelVideoCostText(model)}</td>
                        <td class="col-limit">${model.maxConcurrency > 0 ? this.formatNumber(model.maxConcurrency) : '-'}</td>
                        <td class="col-limit">${model.rpmLimit > 0 ? this.formatNumber(model.rpmLimit) : '-'}</td>
                        <td class="col-status"><div class="model-status-stack">${statusBadge(model)}${this.modelStatusBadge(model)}</div></td>
                        ${actionsCell(model, { withProbe: false })}
                    </tr>
                `);
            }
            if (this._modelMgmtStale) this.renderStaleNotice(videoTbody, staleOptions(11));
        }

        // 更新分页信息
        this.updateModelPaginationUI();
};

/** Probe one configured model without changing the active model. */
GLaDOSConsole.prototype.probeModel = async function (modelName) {
        this.modelProbeStates = this.modelProbeStates || {};
        const current = this.modelProbeStates[modelName];
        if (current?.pending) return;

        this.modelProbeStates[modelName] = { pending: true };
        this.renderModelManagementTable();

        try {
            const response = await this.authFetch(`/api/models/${encodeURIComponent(modelName)}/probe`, {
                method: 'POST'
            });
            let result = {};
            try {
                result = await response.json();
            } catch (_) {
                result = {};
            }

            if (!response.ok) {
                throw new Error(result.error || result.message || `检测请求失败（HTTP ${response.status}）`);
            }

            this.modelProbeStates[modelName] = {
                pending: false,
                ok: result.ok === true,
                latencyMs: Number.isFinite(Number(result.latencyMs)) ? Number(result.latencyMs) : 0,
                preview: result.responsePreview || '',
                message: result.message || '模型检测失败',
                statusCode: result.statusCode || null
            };
            this.showToast(result.ok === true
                ? `模型 ${modelName} 连通性正常（${result.latencyMs} ms）`
                : `模型检测失败：${result.message || '请检查提供商配置'}`,
                result.ok === true ? 'success' : 'error');
        } catch (error) {
            this.modelProbeStates[modelName] = {
                pending: false,
                ok: false,
                latencyMs: 0,
                preview: '',
                message: error.message || '检测请求失败',
                statusCode: null
            };
            this.showToast('模型检测失败：' + (error.message || '网络错误'), 'error');
        }
        this.renderModelManagementTable();
};

/** 异步生图"测试配置"的结果分类（与后端 ImageTaskProbeService.Category 一一对应）。 */
GLaDOSConsole.prototype.imageTestCategoryText = function (category) {
    const map = {
        COMPLETED: '任务完成，配置可用',
        CONNECTION_AUTH_FAILED: '连接或鉴权失败',
        NO_TASK_ID: '提交响应中未取到 task ID',
        TASK_QUERY_FAILED: '轮询查询失败',
        TASK_FAILED: '任务在供应商侧失败',
        TIMEOUT: '轮询超时',
        COMPLETED_NO_IMAGES: '任务完成但未解析到图片',
        DOWNLOAD_FAILED: '图片下载失败',
        CANCELLED: '任务已取消'
    };
    return map[category] || ('未知结果（' + category + '）');
};

/**
 * 异步生图配置的真实连通测试（需求 §7.2）。
 *
 * <p>会真实提交一次生图任务并轮询到完成，可能产生费用，因此必须先确认；
 * 只在用户点击"测试配置"时调用，页面加载、保存模型、应用启动都不会触发。</p>
 */
GLaDOSConsole.prototype.testImageExecution = async function (modelName) {
    const model = (this.models || []).find(item => item.name === modelName);
    if (!model) {
        this.showToast('未能找到该模型的信息，请刷新后重试', 'warning');
        return;
    }
    if (this.imageExecutionModeOf(model) !== 'async') {
        this.showToast(`模型「${modelName}」当前是同步执行方式，没有可测试的异步配置`, 'warning');
        return;
    }

    const confirmed = await this.customConfirm(
        `将对模型「${modelName}」真实提交一次异步生图任务并轮询到完成，可能按该提供商的计费规则产生费用。`
        + '测试图片只做校验，不会保存到会话里。确定继续吗？\n'
        + '（这是旧入口，已在「编辑模型 → 配置自检」里提供分级自检：静态干跑/连通性探测/最小真实生成。）',
        '测试异步生图配置', '确认测试', '取消');
    if (!confirmed) return;

    this.modelTestImageStates = this.modelTestImageStates || {};
    this.modelTestImageStates[modelName] = { pending: true };
    this.renderModelManagementTable();

    try {
        const response = await this.authFetch(`/api/models/${encodeURIComponent(modelName)}/test-image`, {
            method: 'POST'
        });
        let result = {};
        try {
            result = await response.json();
        } catch (_) {
            result = {};
        }

        if (!response.ok) {
            const message = result.error || result.message || `HTTP ${response.status}`;
            this.modelTestImageStates[modelName] = {
                pending: false, ok: false, category: 'REQUEST_FAILED', message, elapsedMs: 0
            };
            // 旧端点已标注废弃：把替代入口一并告诉用户，否则"同步模型没有可测配置"看起来像功能坏了
            const pointer = result.deprecated
                ? `（该入口已废弃，请改用「编辑模型 → 配置自检」${result.deprecatedBy ? '：' + result.deprecatedBy : ''}）`
                : '';
            this.showToast('测试配置未执行：' + message + pointer, 'error', 8000);
        } else {
            const ok = result.ok === true;
            const category = result.category || 'UNKNOWN';
            const elapsedMs = Number.isFinite(Number(result.elapsedMs)) ? Number(result.elapsedMs) : 0;
            const message = result.message || '';
            this.modelTestImageStates[modelName] = {
                pending: false, ok, category, message, elapsedMs
            };
            this.showToast(
                `测试配置${ok ? '通过' : '未通过'}：${this.imageTestCategoryText(category)}`
                + (message ? ` · ${message}` : '') + `（${elapsedMs} ms）`,
                ok ? 'success' : 'error', 8000);
        }
    } catch (error) {
        this.modelTestImageStates[modelName] = {
            pending: false, ok: false, category: 'REQUEST_FAILED',
            message: error.message || '网络错误', elapsedMs: 0
        };
        this.showToast('测试配置请求失败：' + (error.message || '网络错误'), 'error', 6000);
    }
    this.renderModelManagementTable();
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
        // 计数口径跟随当前 Tab（OPT-IMG-001）：文本/生图/视频各自的数量。
        const unitEl = document.getElementById('modelTotalUnit');
        if (unitEl) unitEl.textContent = this.modelMgmtTab === 'image' ? '个生图模型'
            : this.modelMgmtTab === 'video' ? '个视频模型' : '个文本模型';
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
     *
     * <p>选项来自已加载的提供商列表（并集上模型里出现过的提供商名），而不是
     * 只从当前模型反推：否则某个提供商下的模型被改走或删光后，选项会消失，
     * 用户正在用的筛选就被误判成"无效"而清空——编辑换提供商时筛选必须保持。</p>
     *
     * <p>重建 <option> 会丢掉当前选中值，因此重建前先记住旧值，重建后把仍然
     * 合法的旧值放回去；提供商确实已被删除时才清除该筛选并明确提示，而不是
     * 静默展示"全部模型"让用户误以为条件仍生效。</p>
     */
GLaDOSConsole.prototype.initModelFilters = function () {
        const providerSelect = document.getElementById('filterModelProvider');
        if (!providerSelect) return;

        const fromProviders = (this.providers || []).map(p => p.name).filter(Boolean);
        const fromModels = (this.models || []).map(m => m.provider).filter(Boolean);
        const providerNames = [...new Set([...fromProviders, ...fromModels])].sort();
        const knownProviders = new Set(fromProviders);
        const previous = this.modelMgmtState?.providerFilter || '';
        providerSelect.innerHTML = '<option value="">按提供商筛选</option>' +
            providerNames.map(p => `<option value="${this.escapeHtml(p)}">${this.escapeHtml(this.capitalize(p))}</option>`).join('');

        // 提供商列表可用时以它为准判断"已删除"；拿不到列表就退回按选项判断，
        // 不能因为一次加载不全就把用户的筛选清掉。
        const stillValid = knownProviders.size > 0 ? knownProviders.has(previous) : providerNames.includes(previous);
        if (previous && !stillValid) {
            this.modelMgmtState.providerFilter = '';
            this.showToast(`提供商「${previous}」已不存在，已清除该筛选条件`, 'warning');
        } else if (previous) {
            providerSelect.value = previous;
        }
};

    /**
     * 绑定筛选和模糊查询事件。控件变更写回统一状态，再由状态驱动渲染。
     */
GLaDOSConsole.prototype.bindModelFilterEvents = function () {
        const providerSelect = document.getElementById('filterModelProvider');
        const nameInput = document.getElementById('filterModelName');

        if (providerSelect) {
            // onchange 而非 addEventListener：页面部分每次导航都重注入，
            // 元素级绑定必须可重挂、不能叠加。
            providerSelect.onchange = () => {
                this.modelMgmtState.providerFilter = providerSelect.value || '';
                this.modelMgmtState.currentPage = 1;  // 筛选条件变化时回到第一页
                this.renderModelManagementTable();
            };
        }

        if (nameInput) {
            nameInput.oninput = () => {
                this.modelMgmtState.nameFilter = nameInput.value || '';
                this.modelMgmtState.currentPage = 1;  // 输入搜索词时回到第一页
                this.renderModelManagementTable();
            };
        }
};

    /**
     * 格式化数字（添加千位分隔符）
     */
GLaDOSConsole.prototype.formatNumber = function (num) {
        return num.toString().replace(/\B(?=(\d{3})+(?!\d))/g, ',');
};

    /**
     * 显示添加模型对话框。默认类型跟随模型管理页当前 Tab：
     * 从生图 Tab 的空状态或右上角添加进来时，弹窗默认落在生图字段。
     */
GLaDOSConsole.prototype.showAddModelModal = function (options = {}) {
        this.openModelModal(options);
};

/**
 * 显示复制模型对话框。
 *
 * <p>不立即创建：先按来源模型回填完整配置供用户确认/改名。只复制模型定义
 * 字段（provider/model/思考/多模态/生图等），绝不复制 API Key 等凭据、
 * 激活状态或检测状态——凭据始终由提供商配置统一管理。</p>
 */
GLaDOSConsole.prototype.copyModel = function (modelName) {
        const model = this.models?.find(m => m.name === modelName);
        if (!model) {
            this.showToast('模型不存在或已被删除，请刷新后重试', 'error');
            return;
        }
        this.openModelModal({ mode: 'copy', source: model });
};

/**
 * 添加/复制共用的模型弹窗。
 *
 * 两种模式复用同一套字段收集、校验与保存方法（POST /api/models），
 * 差异只在标题、默认名称与来源说明，避免复制出第二套新增逻辑。
 */
GLaDOSConsole.prototype.openModelModal = function (options = {}) {
        const mode = options.mode === 'copy' ? 'copy' : 'add';
        const source = options.source || null;
        const providers = this.providers || [];
        const authorizedProviders = providers.filter(p => p.authorized);

        if (authorizedProviders.length === 0) {
            // 明确反馈 + 可点的后续动作：不能只弹一句"请先配置提供商"就结束，
            // 否则用户会以为按钮坏了（空状态添加按钮的真实投诉场景之一）。
            this.showToast('请先配置并授权至少一个提供商', 'warning', 6000, {
                actionLabel: '前往提供商配置',
                onAction: () => this.navigateTo('models')
            });
            return;
        }

        // 来源 Provider 已失权（不在已授权列表）时不能打开复制弹窗：
        // 下拉里没有它，用户要么误选别的 Provider，要么得到空的通用必填提示——
        // 都可能在无感知的情况下把模型静默挂到别的凭据上。
        if (source?.provider && !authorizedProviders.some(p => p.name === source.provider)) {
            this.showToast(
                `模型「${source.name}」的来源提供商「${source.provider}」已失去授权，无法复制；请先恢复该提供商的授权，或删除模型后重新创建`,
                'warning', 6000
            );
            return;
        }

        const selectedProvider = source?.provider || '';
        const providerOptions = authorizedProviders.map(p =>
            `<option value="${this.escapeHtml(p.name)}" ${p.name === selectedProvider ? 'selected' : ''}>${this.escapeHtml(this.capitalize(p.name))}</option>`
        ).join('');

        // 来源模型驱动的默认值：类型/字段回填与编辑一致，但名称换成不冲突的候选名。
        const defaults = source ? Object.assign({}, source, { name: this.suggestCopyModelName(source.name) }) : null;
        const defaultType = source
            ? (source.type === 'image' ? 'image'
                : source.type === 'multimodal' ? 'multimodal'
                : source.type === 'video' ? 'video' : 'text')
            : (this.modelMgmtTab === 'image' ? 'image' : this.modelMgmtTab === 'video' ? 'video' : 'text');
        const title = mode === 'copy' ? `复制模型：${source.name}` : '添加新模型';
        const notice = mode === 'copy'
            ? `<p class="model-modal-notice">已按原模型「${this.escapeHtml(source.name)}」回填可编辑配置；模型名称需改成未占用的新名称。提供商凭据、激活状态与检测结果不会被复制。</p>`
            : '';
        // §6.2 复制显式化：来源模型带异步执行配置（生图或视频）时明说配置被一起复制了，
        // 并给出"切回同步即清空"的出口。复制同步模型时不出现这段提示。
        const copyAsync = mode === 'copy'
            && (this.imageExecutionModeOf(source) === 'async' || (source?.type === 'video' && source?.videoExecution));
        const copyAsyncNotice = copyAsync
            ? `<p class="model-modal-warning" id="modalCopyAsyncNotice" role="note">
                    <span class="model-modal-warning-icon" aria-hidden="true">⚠</span>
                    <span>已复制原模型「${this.escapeHtml(source.name)}」的异步执行配置，请确认该模型的提交/轮询接口对新模型同样可用；如不需要请在对应 Tab 中调整，保存时会按面板当前状态写回。</span>
               </p>`
            : '';
        const nameValue = mode === 'copy' ? this.escapeHtml(defaults.name) : '';

        const textFieldsHtml = `
            <div class="form-group">
                <label>最大上下文长度（Token）</label>
                <input type="number" class="form-control" id="modalMaxContextSize" placeholder="例如: 128000" value="${mode === 'copy' && defaults.maxContextSize ? defaults.maxContextSize : ''}">
            </div>
            <div class="form-group">
                <label>最大输出 Token</label>
                <input type="number" class="form-control" id="modalMaxOutputTokens" min="1" max="1000000" placeholder="留空使用系统兼容默认值" value="${mode === 'copy' && defaults.maxOutputTokens ? defaults.maxOutputTokens : ''}">
                <small>单次请求允许该模型生成的最大 Token；留空仅为兼容旧配置。</small>
            </div>
            <div class="form-group">
                <label>聊天协议</label>
                <select id="modalChatProtocol" class="form-control">
                    <option value="CHAT_COMPLETIONS" ${(mode === 'copy' ? defaults : {}).chatProtocol !== 'RESPONSES' ? 'selected' : ''}>Chat Completions（默认）</option>
                    <option value="RESPONSES" ${(mode === 'copy' ? defaults : {}).chatProtocol === 'RESPONSES' ? 'selected' : ''}>Responses</option>
                </select>
                <small>需服务商支持对应协议；Responses 不支持时会报告错误。工具仍由本地审批执行。</small>
            </div>
            <div class="form-group">
                <label><input type="checkbox" id="modalResponsesStateful" ${(mode === 'copy' ? defaults : {}).responsesStateful ? 'checked' : ''}> 保存上游响应并串联上下文（仅 Responses，默认关闭）</label>
                <small>开启后发送 store=true，服务商将保存响应。仅在本地历史完全匹配且没有工具调用时串联；这不是断点续流，历史输入仍可能计费。</small>
            </div>
            <div class="form-group">
                <label>不支持的参数（逗号分隔）</label>
                <input id="modalUnsupportedParams" class="form-control" value="${this.escapeHtml(((mode === 'copy' ? defaults : {}).unsupportedParams || []).join(', '))}" placeholder="例如 temperature, reasoning_effort">
            </div>
            <div class="form-group">
                <label>
                    <input type="checkbox" id="modalSupportsThinking" style="margin-right: 8px;" ${mode === 'copy' && defaults.supportsThinking ? 'checked' : ''}>
                    支持思考过程（DeepSeek R1、Qwen3-thinking 等模型可开启）
                </label>
            </div>
            <div class="form-group">
                <label for="modalThinkingProtocol">思考请求协议</label>
                <select class="form-control" id="modalThinkingProtocol">
                    <option value="none" ${mode === 'copy' && defaults.thinkingProtocol === 'none' ? 'selected' : ''}>不发送思考参数</option>
                    <option value="reasoning_effort" ${mode === 'copy' && defaults.thinkingProtocol === 'reasoning_effort' ? 'selected' : ''}>reasoning_effort</option>
                    <option value="enable_thinking" ${mode === 'copy' && defaults.thinkingProtocol === 'enable_thinking' ? 'selected' : ''}>enable_thinking</option>
                    <option value="thinking_object" ${mode === 'copy' && defaults.thinkingProtocol === 'thinking_object' ? 'selected' : ''}>thinking: { type: enabled }</option>
                </select>
                <small style="color: #888; display: block; margin-top: 4px;">按该模型路由的 API 协议选择，不按提供商名称猜测。</small>
            </div>
            <div class="form-group">
                <label for="modalThinkingLevels">支持的思考档位</label>
                <input class="form-control" id="modalThinkingLevels" placeholder="例如：low, medium, high；留空使用协议默认档位" value="${mode === 'copy' ? this.escapeHtml(Array.isArray(defaults.thinkingLevels) ? defaults.thinkingLevels.join(', ') : '') : ''}">
            </div>
            <div class="form-group">
                <label for="modalThinkingDefaultLevel">默认思考档位</label>
                <input class="form-control" id="modalThinkingDefaultLevel" placeholder="留空使用第一个支持的档位" value="${mode === 'copy' ? this.escapeHtml(defaults.thinkingDefaultLevel || '') : ''}">
            </div>
            <div class="form-group">
                <label for="modalThinkingDisableValue">关闭思考时发送的值</label>
                <input class="form-control" id="modalThinkingDisableValue" placeholder="留空使用协议默认（reasoning_effort=none / enable_thinking=false / thinking.type=disabled）" value="${mode === 'copy' ? this.escapeHtml(defaults.thinkingDisableValue || '') : ''}">
                <small style="color: #888; display: block; margin-top: 4px;">留空 = 用协议默认关闭值；填「-」= 该模型不可关闭（固定思考），页面会如实说明而不是假装已关闭。</small>
            </div>
            <div class="form-group">
                <label>
                    <input type="checkbox" id="modalSupportsVision" style="margin-right: 8px;" ${mode === 'copy' && defaults.supportsVision ? 'checked' : ''}>
                    支持多模态（识图等，如 qwen-vl、gpt-4o）
                </label>
            </div>
        `;

        this.showModal(title, `
            ${notice}
            ${copyAsyncNotice}
            <div class="form-group">
                <label>模型名称 *</label>
                <input class="form-control" id="modalModelName" placeholder="例如: my-custom-model" required value="${nameValue}">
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
                <input class="form-control" id="modalActualModel" placeholder="提供商的实际模型ID" required value="${mode === 'copy' ? this.escapeHtml(defaults.model || '') : ''}">
            </div>
            <div class="form-group">
                <label>最大并发数</label>
                <input type="number" class="form-control" id="modalMaxConcurrency" min="0" step="1" value="${mode === 'copy' ? (defaults.maxConcurrency || 0) : 0}" placeholder="0 表示不限制">
            </div>
            <div class="form-group">
                <label>RPM（每分钟请求数）</label>
                <input type="number" class="form-control" id="modalRpmLimit" min="0" step="1" value="${mode === 'copy' ? (defaults.rpmLimit || 0) : 0}" placeholder="0 表示不限制">
            </div>
            <div class="form-group">
                <label>描述（可选）</label>
                <input class="form-control" id="modalModelDescription" placeholder="模型描述" value="${mode === 'copy' ? this.escapeHtml(defaults.description || '') : ''}">
            </div>
            ${this.imageModelFieldsHtml('modal', defaults, defaultType, textFieldsHtml)}
        `, async () => {
            const name = document.getElementById('modalModelName').value.trim();
            const provider = document.getElementById('modalModelProvider').value;
            const model = document.getElementById('modalActualModel').value.trim();
            const maxContextSize = document.getElementById('modalMaxContextSize').value;
            const maxOutputTokens = document.getElementById('modalMaxOutputTokens').value;
            const maxConcurrency = Math.max(0, parseInt(document.getElementById('modalMaxConcurrency').value, 10) || 0);
            const rpmLimit = Math.max(0, parseInt(document.getElementById('modalRpmLimit').value, 10) || 0);
            const description = document.getElementById('modalModelDescription').value.trim();
            const chatProtocol = document.getElementById('modalChatProtocol').value;
            const responsesStateful = chatProtocol === 'RESPONSES' && document.getElementById('modalResponsesStateful').checked;
            const unsupportedParams = document.getElementById('modalUnsupportedParams').value.split(',').map(v => v.trim()).filter(Boolean);
            const supportsThinking = document.getElementById('modalSupportsThinking').checked;
            const thinkingProtocol = document.getElementById('modalThinkingProtocol').value;
            const thinkingLevels = this.parseThinkingLevelsInput(document.getElementById('modalThinkingLevels').value);
            const thinkingDefaultLevel = document.getElementById('modalThinkingDefaultLevel').value.trim();
            const thinkingDisableValue = this.parseThinkingDisableValueInput(document.getElementById('modalThinkingDisableValue').value);
            const supportsVision = document.getElementById('modalSupportsVision').checked;
            const imageFields = this.collectImageModelFields('modal');
            if (imageFields === false) return false;
            const tokenCosts = this.collectTokenCosts('modal');
            if (tokenCosts === false) return false;

            if (thinkingLevels === null) return false;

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
                chatProtocol,
                responsesStateful,
                unsupportedParams,
                supportsThinking,
                thinkingProtocol,
                thinkingLevels,
                thinkingDefaultLevel,
                thinkingDisableValue,
                supportsVision,
                maxConcurrency,
                rpmLimit,
                ...tokenCosts,
                ...imageFields
            };

            if (maxContextSize) {
                data.maxContextSize = parseInt(maxContextSize);
            }
            data.maxOutputTokens = maxOutputTokens ? parseInt(maxOutputTokens, 10) : null;

            try {
                const response = await this.authFetch('/api/models', {
                    method: 'POST',
                    headers: { 'Content-Type': 'application/json' },
                    body: JSON.stringify(data)
                });

                if (response.ok) {
                    // 如果当前在模型管理页面，刷新它（筛选、Tab、分页由统一状态保持）
                    if (this.currentPage === 'model-management') {
                        await this.loadModelManagement();
                        // §9.1：新模型不符合当前筛选时不强行改筛选，但要说清楚它为什么看不见，
                        // 否则用户会以为保存失败。
                        if (!this.modelMatchesCurrentFilters(data, imageFields)) {
                            this.showToast(`模型「${name}」已保存，但当前筛选条件下不可见`, 'info', 5000, {
                                actionLabel: '清除筛选',
                                onAction: () => {
                                    this.clearModelFilters();
                                    this.switchModelTypeTab(data.type === 'video' ? 'video' : data.type === 'text' ? 'text' : 'image');
                                }
                            });
                        } else if (mode === 'copy') {
                            this.showToast(`已复制为「${name}」`, 'success');
                        }
                    } else {
                        await this.loadProviders();
                        await this.loadCurrentModel();
                        if (mode === 'copy') {
                            this.showToast(`已复制为「${name}」`, 'success');
                        }
                    }
                    return true;
                } else {
                    await this.reportModelSaveFailure(response, mode === 'copy' ? '复制失败' : '添加失败');
                    return false;
                }
            } catch (error) {
                // 网络异常/超时无法确认服务端是否已保存，不能笼统说失败。
                this.showToast(`保存结果未知：网络异常（${error.message || '请求未完成'}），请刷新模型列表确认是否已保存`, 'error');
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
    this.bindModelKindTabs('modal');
    this.bindImageExecutionFields('modal');
    this.bindVideoExecutionFields('modal');
    this.bindModelGovernanceFields('modal', null);
};

/**
 * 生成不冲突的复制候选名：原名 -> {name}-copy，再冲突则 -copy-2、-copy-3…
 *
 * <p>只用于提升效率，不替代服务端唯一性校验；名称以 {@code -copy} 或
 * {@code -copy-N} 结尾时从下一位继续，不叠加无意义后缀。前端最多试有限次，
 * 最终由服务端 409 保证一致性。</p>
 */
GLaDOSConsole.prototype.suggestCopyModelName = function (originalName) {
        const names = new Set((this.models || []).map(m => m.name));
        const base = String(originalName || '').replace(/-copy(-\d+)?$/, '');
        const first = base + '-copy';
        if (!names.has(first)) return first;
        for (let index = 2; index <= 50; index += 1) {
            const candidate = `${base}-copy-${index}`;
            if (!names.has(candidate)) return candidate;
        }
        return `${base}-copy-${Date.now()}`;
};

/**
 * 刚保存的模型是否符合当前筛选与 Tab。
 *
 * <p>用于 §9.1：不符合时给出"已保存但当前筛选下不可见"的说明，而不是强行改筛选，
 * 也不静默让用户以为保存失败。</p>
 */
GLaDOSConsole.prototype.modelMatchesCurrentFilters = function (data, imageFields) {
        if (!this.modelMgmtState) return true;
        const provider = this.modelMgmtState.providerFilter || '';
        if (provider && data.provider !== provider) return false;
        const name = (this.modelMgmtState.nameFilter || '').toLowerCase().trim();
        if (name && !String(data.name || '').toLowerCase().includes(name)) return false;
        const type = (imageFields && imageFields.type) || data.type || 'text';
        const imageCapable = type === 'image' || type === 'multimodal'
            || (Array.isArray(imageFields?.imageCapabilities) && imageFields.imageCapabilities.length > 0);
        const tab = this.modelMgmtTab === 'image' ? 'image' : this.modelMgmtTab === 'video' ? 'video' : 'text';
        // 与表格口径一致：生图 Tab 看 imageCapable，视频 Tab 看 type === 'video'，
        // 文本 Tab 看既非生图也非视频。
        return tab === 'image' ? imageCapable : tab === 'video' ? type === 'video' : (type !== 'image' && type !== 'video');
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

        // 来源 Provider 已失权（不在已授权列表）时禁止编辑：下拉里没有它，
        // 打开弹窗只会让 provider 被误改成别的提供商或提交空值。
        if (model.provider && !authorizedProviders.some(p => p.name === model.provider)) {
            this.showToast(
                `模型「${modelName}」的来源提供商「${model.provider}」已失去授权，不能直接编辑；请先恢复该提供商的授权，或删除模型后重新创建`,
                'warning', 6000
            );
            return;
        }

        const providerOptions = authorizedProviders.map(p =>
            `<option value="${this.escapeHtml(p.name)}" ${p.name === model.provider ? 'selected' : ''}>${this.escapeHtml(this.capitalize(p.name))}</option>`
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
                <label>最大并发数</label>
                <input type="number" class="form-control" id="modalEditMaxConcurrency" min="0" step="1" value="${model.maxConcurrency || 0}" placeholder="0 表示不限制">
            </div>
            <div class="form-group">
                <label>RPM（每分钟请求数）</label>
                <input type="number" class="form-control" id="modalEditRpmLimit" min="0" step="1" value="${model.rpmLimit || 0}" placeholder="0 表示不限制">
            </div>
            <div class="form-group">
                <label>描述</label>
                <input class="form-control" id="modalEditDescription" value="${this.escapeHtml(model.description || '')}">
            </div>
            ${this.imageModelFieldsHtml('modalEdit', model, null, `
            <div class="form-group">
                <label>最大上下文长度（Token）</label>
                <input type="number" class="form-control" id="modalEditMaxContextSize" value="${model.maxContextSize || ''}">
            </div>
            <div class="form-group">
                <label>最大输出 Token</label>
                <input type="number" class="form-control" id="modalEditMaxOutputTokens" min="1" max="1000000" placeholder="留空使用系统兼容默认值" value="${model.maxOutputTokens || ''}">
                <small>单次请求允许该模型生成的最大 Token；留空仅为兼容旧配置。</small>
            </div>
            <div class="form-group">
                <label>聊天协议</label>
                <select id="modalEditChatProtocol" class="form-control">
                    <option value="CHAT_COMPLETIONS" ${model.chatProtocol !== 'RESPONSES' ? 'selected' : ''}>Chat Completions（默认）</option>
                    <option value="RESPONSES" ${model.chatProtocol === 'RESPONSES' ? 'selected' : ''}>Responses</option>
                </select>
                <small>需服务商支持对应协议；Responses 不支持时会报告错误。工具仍由本地审批执行。</small>
            </div>
            <div class="form-group">
                <label><input type="checkbox" id="modalEditResponsesStateful" ${model.responsesStateful ? 'checked' : ''}> 保存上游响应并串联上下文（仅 Responses，默认关闭）</label>
                <small>开启后发送 store=true，服务商将保存响应。仅在本地历史完全匹配且没有工具调用时串联；这不是断点续流，历史输入仍可能计费。</small>
            </div>
            <div class="form-group">
                <label>不支持的参数（逗号分隔）</label>
                <input id="modalEditUnsupportedParams" class="form-control" value="${this.escapeHtml((model.unsupportedParams || []).join(', '))}" placeholder="例如 temperature, reasoning_effort">
            </div>
            <div class="form-group">
                <label>
                    <input type="checkbox" id="modalEditSupportsThinking" ${model.supportsThinking ? 'checked' : ''} style="margin-right: 8px;">
                    支持思考过程（DeepSeek R1、Qwen3-thinking 等模型可开启）
                </label>
            </div>
            <div class="form-group">
                <label for="modalEditThinkingProtocol">思考请求协议</label>
                <select class="form-control" id="modalEditThinkingProtocol">
                    <option value="none" ${model.thinkingProtocol === 'none' ? 'selected' : ''}>不发送思考参数</option>
                    <option value="reasoning_effort" ${model.thinkingProtocol === 'reasoning_effort' ? 'selected' : ''}>reasoning_effort</option>
                    <option value="enable_thinking" ${model.thinkingProtocol === 'enable_thinking' ? 'selected' : ''}>enable_thinking</option>
                    <option value="thinking_object" ${model.thinkingProtocol === 'thinking_object' ? 'selected' : ''}>thinking: { type: enabled }</option>
                </select>
                <small style="color: #888; display: block; margin-top: 4px;">按该模型路由的 API 协议选择，不按提供商名称猜测。</small>
            </div>
            <div class="form-group">
                <label for="modalEditThinkingLevels">支持的思考档位</label>
                <input class="form-control" id="modalEditThinkingLevels" value="${this.escapeHtml(Array.isArray(model.thinkingLevels) ? model.thinkingLevels.join(', ') : '')}" placeholder="例如：low, medium, high；留空使用协议默认档位">
            </div>
            <div class="form-group">
                <label for="modalEditThinkingDefaultLevel">默认思考档位</label>
                <input class="form-control" id="modalEditThinkingDefaultLevel" value="${this.escapeHtml(model.thinkingDefaultLevel || '')}" placeholder="留空使用第一个支持的档位">
            </div>
            <div class="form-group">
                <label for="modalEditThinkingDisableValue">关闭思考时发送的值</label>
                <input class="form-control" id="modalEditThinkingDisableValue" value="${this.escapeHtml(model.thinkingDisableValue || '')}" placeholder="留空使用协议默认关闭值">
                <small style="color: #888; display: block; margin-top: 4px;">留空 = 用协议默认关闭值；填「-」= 该模型不可关闭（固定思考），页面会如实说明而不是假装已关闭。</small>
            </div>
            <div class="form-group">
                <label>
                    <input type="checkbox" id="modalEditSupportsVision" ${model.supportsVision ? 'checked' : ''} style="margin-right: 8px;">
                    支持多模态（识图等，如 qwen-vl、gpt-4o）
                </label>
            </div>
            `)}
        `, async () => {
            const provider = document.getElementById('modalEditProvider').value;
            const actualModel = document.getElementById('modalEditActualModel').value.trim();
            const maxContextSize = document.getElementById('modalEditMaxContextSize').value;
            const maxOutputTokens = document.getElementById('modalEditMaxOutputTokens').value;
            const maxConcurrency = Math.max(0, parseInt(document.getElementById('modalEditMaxConcurrency').value, 10) || 0);
            const rpmLimit = Math.max(0, parseInt(document.getElementById('modalEditRpmLimit').value, 10) || 0);
            const description = document.getElementById('modalEditDescription').value.trim();
            const chatProtocol = document.getElementById('modalEditChatProtocol').value;
            const responsesStateful = chatProtocol === 'RESPONSES' && document.getElementById('modalEditResponsesStateful').checked;
            const unsupportedParams = document.getElementById('modalEditUnsupportedParams').value.split(',').map(v => v.trim()).filter(Boolean);
            const supportsThinking = document.getElementById('modalEditSupportsThinking').checked;
            const thinkingProtocol = document.getElementById('modalEditThinkingProtocol').value;
            const thinkingLevels = this.parseThinkingLevelsInput(document.getElementById('modalEditThinkingLevels').value);
            const thinkingDefaultLevel = document.getElementById('modalEditThinkingDefaultLevel').value.trim();
            const thinkingDisableValue = this.parseThinkingDisableValueInput(document.getElementById('modalEditThinkingDisableValue').value);
            const supportsVision = document.getElementById('modalEditSupportsVision').checked;
            const imageFields = this.collectImageModelFields('modalEdit');
            if (imageFields === false) return false;
            const tokenCosts = this.collectTokenCosts('modalEdit');
            if (tokenCosts === false) return false;

            if (thinkingLevels === null) return false;

            if (!provider || !actualModel) {
                this.showToast('请填写必填字段', 'warning');
                return false;
            }

            const data = {
                provider,
                model: actualModel,
                description: description || '',
                chatProtocol,
                responsesStateful,
                unsupportedParams,
                supportsThinking,
                thinkingProtocol,
                thinkingLevels,
                thinkingDefaultLevel,
                thinkingDisableValue,
                supportsVision,
                maxConcurrency,
                rpmLimit,
                ...tokenCosts,
                ...imageFields
            };

            if (maxContextSize) {
                data.maxContextSize = parseInt(maxContextSize);
            }
            data.maxOutputTokens = maxOutputTokens ? parseInt(maxOutputTokens, 10) : null;

            try {
                const response = await this.authFetch(`/api/models/${encodeURIComponent(modelName)}`, {
                    method: 'PUT',
                    headers: { 'Content-Type': 'application/json' },
                    body: JSON.stringify(data)
                });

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
                    await this.reportModelSaveFailure(response, '更新失败');
                    return false;
                }
            } catch (error) {
                this.showToast(`保存结果未知：网络异常（${error.message || '请求未完成'}），请刷新模型列表确认是否已保存`, 'error');
                return false;
            }
        });
        this.bindModelKindTabs('modalEdit');
        this.bindImageExecutionFields('modalEdit');
        this.bindVideoExecutionFields('modalEdit');
        this.bindModelGovernanceFields('modalEdit', model);
};

    /**
     * 删除模型
     */
GLaDOSConsole.prototype.deleteModel = async function (modelName) {
        if (!await this.customConfirm(`确定要删除模型 "${modelName}" 吗？此操作不可恢复。`, '删除模型', '删除', '取消')) {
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

// ==================== 图像模型扩展字段（§4.2：类型 / 图像能力 / 协议 / 单张成本） ====================

/** 模型类型徽章（模型管理表格「类型」列）。 */
GLaDOSConsole.prototype.modelTypeBadge = function (model) {
    const type = model.type || 'text';
    if (type === 'image') return '<span class="badge badge-type-image">图像</span>';
    if (type === 'multimodal') return '<span class="badge badge-type-multimodal">多模态</span>';
    if (type === 'video') return '<span class="badge badge-type-video">视频</span>';
    return '<span class="badge badge-type-text">文本</span>';
};

/** 图像能力/成本展示（非图像模型显示 -）。 */
GLaDOSConsole.prototype.modelImageCapabilityText = function (model) {
    const type = model.type || 'text';
    if (type !== 'image' && type !== 'multimodal') return '<span class="badge" style="opacity:0.4">-</span>';
    const caps = Array.isArray(model.imageCapabilities) ? model.imageCapabilities : [];
    const parts = [];
    if (caps.includes('t2i')) parts.push('文生图');
    if (caps.includes('i2i')) parts.push('图生图');
    return parts.length ? this.escapeHtml(parts.join('+')) : '<span class="badge" style="opacity:0.4">-</span>';
};

GLaDOSConsole.prototype.modelCostText = function (model) {
    const type = model.type || 'text';
    if (type !== 'image' && type !== 'multimodal') return '-';
    if (model.costPerImage == null || !(model.costPerImage > 0)) return '（不展示）';
    return '¥' + model.costPerImage + '/张';
};

// ==================== 视频模型扩展字段（VGI-01：能力 / 协议 / 秒成本） ====================

/** 视频能力/成本展示（非视频模型显示 -）。 */
GLaDOSConsole.prototype.modelVideoCapabilityText = function (model) {
    const type = model.type || 'text';
    if (type !== 'video') return '<span class="badge" style="opacity:0.4">-</span>';
    const caps = Array.isArray(model.videoCapabilities) ? model.videoCapabilities : [];
    const labels = { t2v: '文生视频', i2v: '图生视频', r2v: '参考生视频', video_edit: '视频编辑', extend: '视频延长' };
    const parts = caps.map(cap => labels[cap] || cap);
    return parts.length ? this.escapeHtml(parts.join('+')) : '<span class="badge" style="opacity:0.4">-</span>';
};

GLaDOSConsole.prototype.modelVideoCostText = function (model) {
    const type = model.type || 'text';
    if (type !== 'video') return '-';
    if (model.costPerSecond == null || !(model.costPerSecond > 0)) return '（不展示）';
    return '¥' + model.costPerSecond + '/秒';
};

// ==================== 异步生图执行配置（需求 §6 / §7.2） ====================

/** 轮询模板占位符白名单（与后端 PollUrlTemplate.ALLOWED_PLACEHOLDERS 同口径）。 */
GLaDOSConsole.prototype.imageExecAllowedPlaceholders = function () {
    return ['task_id', 'poll_url', 'model', 'request_id'];
};

/**
 * 模型的生图执行方式：只有显式 mode=async 才算异步。
 * 后端对未配置的模型不回显 imageExecution 键，缺键一律按同步显示。
 */
GLaDOSConsole.prototype.imageExecutionModeOf = function (model) {
    return model && model.imageExecution && model.imageExecution.mode === 'async' ? 'async' : 'sync';
};

/** 弹窗内执行方式单选的当前值。 */
GLaDOSConsole.prototype.readImageExecutionMode = function (prefix) {
    return document.getElementById(prefix + 'ExecAsync')?.checked ? 'async' : 'sync';
};

/** 表格/详情用的执行方式徽标。 */
GLaDOSConsole.prototype.modelExecutionBadge = function (model) {
    return this.imageExecutionModeOf(model) === 'async'
        ? '<span class="badge badge-active" title="提交任务后轮询取图">异步</span>'
        : '<span class="badge badge-outline" title="一次请求直接返回图片">同步</span>';
};

/** 生命周期状态的展示文案（与后端 ModelsConfig.ModelDefinition.STATUS_* 一一对应）。 */
GLaDOSConsole.prototype.modelStatusText = function (status) {
    return ({ draft: '草稿', verified: '已验证', enabled: '已启用', disabled: '已停用' })[status]
        || '已启用';
};

/**
 * 生命周期状态徽章：区分"谁会被自动选中"。
 *
 * <p>缺省（未显式配置）= 已启用——旧配置零迁移，不显示"未配置"这种噪声；
 * 但"启用着却从未自检过"是真实风险，用标题如实说明，不额外弹窗打扰。</p>
 */
GLaDOSConsole.prototype.modelStatusBadge = function (model) {
    const status = this.modelStatusText(model?.status) === '已启用' ? 'enabled' : (model?.status || 'enabled');
    const explicit = model?.statusExplicit === true;
    const passed = model?.selfCheckPassed === true;
    const cls = { draft: 'badge-draft', verified: 'badge-verified', enabled: 'badge-enabled', disabled: 'badge-disabled' }[status]
        || 'badge-enabled';
    const hints = {
        draft: '草稿：只能按名字点名使用，不参与自动选型',
        verified: '已验证：已通过自检，但仍需显式启用才会参与自动选型',
        enabled: '已启用：参与自动选型',
        disabled: '已停用：自动选型与点名使用都不会选中它'
    };
    let title = hints[status] || '';
    if (!explicit) title += '（未显式配置状态，按缺省生效）';
    if (status === 'enabled' && !passed) title += ' · 尚未通过自检';
    // 警示点是纯装饰（CSS ::after）：写进文本节点会让"已启用"变成"已启用•"，
    // 徽章文案会被测试与读屏一起读歪。
    const warn = (status === 'enabled' && !passed) ? ' model-status-warn' : '';
    return `<span class="badge ${cls} model-status-badge${warn}" title="${this.escapeHtml(title)}">${this.escapeHtml(this.modelStatusText(status))}</span>`;
};

/** 最近一次自检的一句话摘要（无记录返回空串）。 */
GLaDOSConsole.prototype.modelSelfCheckText = function (model) {
    const record = model?.lastSelfCheck;
    if (!record) return '';
    const mode = ({ static: '静态', connectivity: '连通性', minimal: '最小真实生成' })[record.mode] || record.mode || '';
    const when = typeof record.at === 'string' && record.at.length >= 16
        ? record.at.slice(0, 16).replace('T', ' ') : '';
    return `${mode} ${record.ok ? '通过' : '未通过'}${record.category ? '（' + record.category + '）' : ''}${when ? ' · ' + when : ''}`;
};

/**
 * 生命周期状态字段（Phase 4）：「保存」与「启用」是两件事。
 *
 * <p>回显模型当前状态；未通过自检却要启用时，显示强制确认勾选项（对应 force=true）。
 * 只回显不擅自改动——选择权始终在用户。</p>
 */
GLaDOSConsole.prototype.modelStatusFieldHtml = function (prefix, model) {
    const current = model?.status || 'enabled';
    const passed = model?.selfCheckPassed === true;
    const option = (value, label) =>
        `<option value="${value}" ${current === value ? 'selected' : ''}>${label}</option>`;
    return `
        <div class="form-group">
            <label for="${prefix}ModelStatus">生命周期状态 *</label>
            <select class="form-control" id="${prefix}ModelStatus"
                    data-initial-status="${this.escapeHtml(current)}"
                    data-self-check-passed="${passed ? 'true' : 'false'}">
                ${option('draft', '草稿（可点名试跑，不参与自动选型）')}
                ${option('verified', '已验证（已通过自检，仍需显式启用）')}
                ${option('enabled', '已启用（参与自动选型）')}
                ${option('disabled', '已停用（任何路径都不选用）')}
            </select>
            <label class="model-force-enable" id="${prefix}ForceEnableWrap" hidden>
                <input type="checkbox" id="${prefix}ForceEnable" style="margin-right:8px;">
                我确认该配置正确，强制启用（跳过自检门禁，服务端会记入审计）
            </label>
            <small class="model-status-hint" id="${prefix}ModelStatusHint"></small>
        </div>`;
};

/**
 * 绑定状态下拉：随状态变化提示后果，并决定是否要求强制确认。
 *
 * <p>"本来就启用着"的模型不要求强制确认——服务端也按同一口径（改动前已在自动选型
 * 中即放行），否则改一句描述都要先跑自检。</p>
 */
GLaDOSConsole.prototype.bindModelStatusField = function (prefix) {
    const select = document.getElementById(prefix + 'ModelStatus');
    if (!select) return;
    const hint = document.getElementById(prefix + 'ModelStatusHint');
    const wrap = document.getElementById(prefix + 'ForceEnableWrap');
    const force = document.getElementById(prefix + 'ForceEnable');
    const sync = () => {
        const value = select.value;
        const passed = select.dataset.selfCheckPassed === 'true';
        const alreadyOn = select.dataset.initialStatus === 'enabled';
        const needsForce = (value === 'enabled' || value === 'verified') && !passed && !alreadyOn;
        if (wrap) wrap.hidden = !needsForce;
        if (!needsForce && force) force.checked = false;
        if (!hint) return;
        if (value === 'draft') {
            hint.textContent = '草稿不会参与自动选型，只能被点名使用——适合先把配置存下来，再慢慢自检。';
        } else if (value === 'verified') {
            hint.textContent = '已验证只表示"证明过能用"，要参与自动选型请选择「已启用」。';
        } else if (value === 'disabled') {
            hint.textContent = '已停用：自动选型与点名使用都不会选中它（临时下线而不删除配置）。';
        } else {
            hint.textContent = needsForce
                ? '该模型尚未通过自检：直接启用会让它参与自动选型。建议先在下面跑一次静态干跑，或勾选强制确认。'
                : '已启用：将参与生图自动选型。';
        }
    };
    select.addEventListener('change', sync);
    sync();
};

/**
 * 绑定"状态 / 参数声明 / 分级自检"这三块治理面板（Phase 4）。
 *
 * <p>三者都挂在生图页签里，且都以"当前模型的已保存配置"为前提：新增时自检面板只给
 * 说明（未保存的模型没有可自检的对象），声明面板只给派生提示。</p>
 */
GLaDOSConsole.prototype.bindModelGovernanceFields = function (prefix, model) {
    this.bindModelStatusField(prefix);
    this.renderModelSchemaSummary(prefix, model);

    if (document.getElementById(prefix + 'SchemaPanel')) {
        const fill = document.getElementById(prefix + 'SchemaFillTemplate');
        if (fill) fill.onclick = () => this.fillModelSchemaFromTemplate(prefix);
        const clear = document.getElementById(prefix + 'SchemaClear');
        if (clear) clear.onclick = () => this.clearModelSchema(prefix);
        // 协议变了，派生/声明的适用性也随之变化，摘要必须跟着刷新（含不一致告警）
        const protocol = document.getElementById(prefix + 'ImageProtocol');
        if (protocol) protocol.addEventListener('change', () => this.renderModelSchemaSummary(prefix, model));
    }

    const block = document.getElementById(prefix + 'SelfCheckBlock');
    if (block) {
        block.addEventListener('click', (event) => {
            const modeButton = event.target.closest('[data-self-check-mode]');
            if (modeButton) {
                this.runModelSelfCheck(prefix, modeButton.dataset.selfCheckMode);
                return;
            }
            const confirmButton = event.target.closest('[data-self-check-confirm]');
            if (confirmButton) {
                // 只有用户点这一下才会走到第二段：令牌随确认条一起带回
                this.runModelSelfCheck(prefix, confirmButton.dataset.selfCheckConfirm,
                    { token: confirmButton.dataset.confirmToken || undefined });
                return;
            }
            const abortButton = event.target.closest('[data-self-check-abort]');
            if (abortButton) {
                const kind = document.querySelector(`#${prefix}SelfCheckResult [data-self-check-confirm]`)?.dataset.selfCheckConfirm;
                this.abortSelfCheckConfirm(prefix, kind);
            }
        });
    }
};

/** 自检结果分类 → 中文文案（与后端 SelfCheckService 常量一一对应）。 */
GLaDOSConsole.prototype.selfCheckCategoryText = function (category) {
    const map = {
        OK: '通过',
        SCHEMA_INVALID: '参数或 Schema 不合法',
        UNREACHABLE: '无法连接',
        AUTH_FAILED: '服务可达但凭证被拒绝',
        INCONCLUSIVE: '无法判定',
        GENERATION_FAILED: '生成失败',
        GENERATION_UNKNOWN: '结果无法确认（可能已计费）',
        CONFIRM_REQUIRED: '需要确认',
        TOKEN_INVALID: '确认令牌无效',
        NOT_SUPPORTED: '该协议不支持此档自检'
    };
    return map[category] || ('未知结果（' + category + '）');
};

/** 分级自检面板：三档由浅入深，各自的出网范围与费用在文案里说清楚。 */
GLaDOSConsole.prototype.modelSelfCheckPanelHtml = function (prefix, model) {
    if (!model || !model.name) {
        return `
        <div class="form-group model-self-check" id="${prefix}SelfCheckBlock">
            <label>配置自检</label>
            <p class="model-self-check-hint">保存后可在「编辑」弹窗里对本模型做分级自检：静态干跑（零外网）→ 连通性探测 → 最小真实生成。</p>
        </div>`;
    }
    const summary = this.modelSelfCheckText(model);
    return `
    <div class="form-group model-self-check" id="${prefix}SelfCheckBlock" data-model-name="${this.escapeHtml(model.name)}">
        <label>配置自检</label>
        <p class="model-self-check-hint">由浅入深：<b>静态干跑</b>不发任何网络请求；<b>连通性探测</b>只发一次只读请求（云端需先确认）；<b>最小真实生成</b>会真实出图一次并计费，测试图片不落盘。</p>
        <div class="model-self-check-actions">
            <button type="button" class="btn btn-sm" data-self-check-mode="static">静态干跑</button>
            <button type="button" class="btn btn-sm" data-self-check-mode="connectivity">连通性探测</button>
            <button type="button" class="btn btn-sm btn-self-check-minimal" data-self-check-mode="minimal">最小真实生成</button>
        </div>
        <div class="model-self-check-result" id="${prefix}SelfCheckResult"${summary ? '' : ' hidden'}>${summary ? this.escapeHtml('最近一次：' + summary) : ''}</div>
    </div>`;
};

/**
 * 能力与参数声明（Phase 4）：把"这个模型支持哪些参数"从代码里搬到配置里。
 *
 * <p>未显式声明时按旧字段派生（标 derived）——读得懂、但不假装是厂商事实；
 * 「用内置模板填充」会把模板内容作为显式声明提交，来源与证据等级随模板如实回显。</p>
 */
GLaDOSConsole.prototype.modelSchemaPanelHtml = function (prefix, model) {
    return `
    <div class="form-group model-schema-panel" id="${prefix}SchemaPanel">
        <label>能力与参数声明</label>
        <div class="model-schema-summary" id="${prefix}SchemaSummary"></div>
        <div class="model-schema-actions">
            <button type="button" class="btn btn-sm" id="${prefix}SchemaFillTemplate">用内置模板填充</button>
            <button type="button" class="btn btn-sm" id="${prefix}SchemaClear">清除显式声明（回到派生）</button>
        </div>
        <input type="hidden" id="${prefix}SchemaJson" value="">
        <input type="hidden" id="${prefix}SchemaMode" value="">
        <small class="model-schema-hint">显式声明会随模型一起保存：参数能力、批量上限、参考图数量都以它为准，前端表单与后端校验共用同一份声明。</small>
    </div>`;
};

/** 渲染声明摘要：来源 + 协议 + 能力要点 + 不支持项。 */
GLaDOSConsole.prototype.renderModelSchemaSummary = function (prefix, model) {
    const host = document.getElementById(prefix + 'SchemaSummary');
    if (!host) return;
    const pendingRaw = document.getElementById(prefix + 'SchemaJson')?.value || '';
    let pending = null;
    if (pendingRaw) {
        try { pending = JSON.parse(pendingRaw); } catch (_) { pending = null; }
    }
    const schema = pending || model?.imageParameterSchema || null;
    const source = pending ? 'explicit' : (model?.imageParameterSchemaSource || 'derived');
    if (!schema) {
        host.textContent = '尚未声明：保存后由旧字段派生（标记为"派生"，不代表厂商事实）。';
        host.className = 'model-schema-summary';
        return;
    }
    const caps = schema.capabilities || {};
    const tasks = Array.isArray(caps.tasks) ? caps.tasks.map(t => String(t).toUpperCase()).join(' / ') : '';
    const batch = caps.batch_count || {};
    const refs = caps.reference_images || {};
    const params = schema.parameters && typeof schema.parameters === 'object' ? Object.keys(schema.parameters) : [];
    const unsupported = params.filter(key => schema.parameters[key] && schema.parameters[key].supported === false);
    const evidence = caps.evidence || 'unknown';
    const evidenceText = {
        tested: '已有测试覆盖', configured: '管理员确认', derived: '按旧字段派生', vendor: '厂商文档'
    }[evidence] || evidence;
    const lines = [
        source === 'explicit' ? '来源：显式声明（保存时写入配置）' : '来源：按旧字段派生（未显式声明）',
        `协议：${schema.protocol || '-'} · 能力：${tasks || '-'}`,
        `批量：${batch.min != null ? batch.min : '?'}–${batch.max != null ? batch.max : '?'} 张 · 参考图：${refs.min != null ? refs.min : 0}–${refs.max != null ? refs.max : 0} 张 · ${caps.mask_edit ? '支持局部重绘' : '不支持局部重绘'}`,
        `参数 ${params.length} 项${unsupported.length ? `（其中不支持：${unsupported.join('、')}）` : ''} · 证据等级：${evidenceText}`
    ];
    const protocol = document.getElementById(prefix + 'ImageProtocol')?.value;
    if (pending && protocol && schema.protocol && schema.protocol !== protocol) {
        lines.push(`⚠ 声明的协议（${schema.protocol}）与当前选择的生图协议（${protocol}）不一致，保存会被拒绝；请重新填充模板或清除声明。`);
    }
    host.innerHTML = lines.map(line =>
        `<div class="${line.startsWith('⚠') ? 'model-schema-line model-schema-warn' : 'model-schema-line'}">${this.escapeHtml(line)}</div>`
    ).join('');
    host.className = 'model-schema-summary' + (source === 'derived' ? ' model-schema-derived' : '');
};

/**
 * 内置模板填充：把与当前所选协议匹配的模板作为<b>显式声明</b>带上。
 *
 * <p>模板自带证据等级与来源，回显时一并展示——"这是厂商事实"和"这是我们推导的"
 * 必须一眼能分辨。</p>
 */
GLaDOSConsole.prototype.fillModelSchemaFromTemplate = async function (prefix) {
    const protocol = document.getElementById(prefix + 'ImageProtocol')?.value;
    const model = document.getElementById(prefix + 'ActualModel')?.value.trim() || '';
    if (!protocol || protocol === 'none') {
        this.showToast('请先选择生图协议，再填充模板', 'warning');
        return;
    }
    try {
        if (!this._imageSchemaCatalog) {
            const response = await this.authFetch('/api/models/image-schema/catalog');
            if (!response.ok) throw new Error(`HTTP ${response.status}`);
            const payload = await response.json();
            this._imageSchemaCatalog = Array.isArray(payload.templates) ? payload.templates : [];
        }
        const sameProtocol = this._imageSchemaCatalog.filter(t => t.protocol === protocol);
        // 同为同协议时优先按模型名前缀匹配（qwen-image 与 wan2.6 的批量上限不同）
        const matched = sameProtocol.find(t => t.modelPrefix && model.startsWith(t.modelPrefix)) || sameProtocol[0];
        if (!matched) {
            this.showToast(`内置模板里没有 ${protocol} 的声明，请手工填写或保持派生`, 'warning');
            return;
        }
        document.getElementById(prefix + 'SchemaJson').value = JSON.stringify(matched.schema);
        document.getElementById(prefix + 'SchemaMode').value = 'explicit';
        this.renderModelSchemaSummary(prefix, this.currentEditingModelForSchema(prefix));
        this.showToast(`已填入模板「${matched.label}」（证据等级：${matched.evidence}，来源：${matched.source}）`, 'success', 6000);
    } catch (error) {
        this.showToast('模板目录加载失败：' + (error.message || '网络错误'), 'error');
    }
};

/** 清除显式声明：保存时显式写 null（回到按旧字段派生）。 */
GLaDOSConsole.prototype.clearModelSchema = function (prefix) {
    document.getElementById(prefix + 'SchemaJson').value = '';
    document.getElementById(prefix + 'SchemaMode').value = 'clear';
    this.renderModelSchemaSummary(prefix, this.currentEditingModelForSchema(prefix));
    this.showToast('已改为按旧字段派生，保存后生效', 'info');
};

/** 声明面板对应的模型对象（编辑态取列表里的那条，新增态为空）。 */
GLaDOSConsole.prototype.currentEditingModelForSchema = function (prefix) {
    const block = document.getElementById(prefix + 'SchemaPanel');
    const name = block?.dataset.modelName;
    if (!name) return null;
    return (this.models || []).find(item => item.name === name) || null;
};

/** 自检结果渲染：结果不折叠、不含任何凭证，长消息交给 title 展示。 */
GLaDOSConsole.prototype.renderSelfCheckResult = function (prefix, result, fallbackMessage) {
    const host = document.getElementById(prefix + 'SelfCheckResult');
    if (!host) return;
    this._selfCheckAwaitingConfirm = false;
    const ok = result?.ok === true;
    const category = result?.category || (ok ? 'OK' : 'REQUEST_FAILED');
    const message = result?.message || fallbackMessage || '';
    const network = result?.networkSent ? '已发出网络请求' : '未发出网络请求';
    host.hidden = false;
    host.className = 'model-self-check-result ' + (ok ? 'is-ok' : (category === 'GENERATION_UNKNOWN' ? 'is-unknown' : 'is-error'));
    host.innerHTML = `<span class="model-self-check-category">${ok ? '✓' : '✕'} ${this.escapeHtml(this.selfCheckCategoryText(category))}</span>`
        + `<span class="model-self-check-message" title="${this.escapeHtml(message)}">${this.escapeHtml(message)}</span>`
        + `<span class="model-self-check-network">${network}</span>`;
};

/**
 * 运行分级自检（Phase 4）。
 *
 * <p>三档的差异不只在深度，也在"要不要花钱"：连通性与最小真实生成必须由用户显式确认
 * 才真正出网。确认<b>就地渲染在自检面板里</b>，不用 customConfirm——后者复用同一个
 * #modal 容器并会 hideModal，从编辑弹窗里调它会把用户正在编辑的表单整块抹掉，
 * 自检结果也没地方落。</p>
 *
 * @param confirm 第二段确认凭据（用户点了确认条上的按钮）：最小真实生成带 {@code token}，
 *                连通性探测只需 {@code {}}；缺省即第一段，绝不主动出网
 */
GLaDOSConsole.prototype.runModelSelfCheck = async function (prefix, mode, confirm) {
    const block = document.getElementById(prefix + 'SelfCheckBlock');
    const modelName = block?.dataset.modelName;
    if (!modelName) {
        this.showToast('请先保存模型，再对它做自检', 'warning');
        return;
    }
    // 面板里所有按钮一起禁用：确认条上的"确认"也在这块里，否则连点两下会发两次生成请求
    const buttons = Array.from(block.querySelectorAll('button'));
    const setPending = (pending) => buttons.forEach(button => {
        if (!button.dataset.idleLabel) button.dataset.idleLabel = button.textContent;
        button.disabled = pending;
        button.textContent = pending ? '处理中...' : button.dataset.idleLabel;
    });

    this._selfCheckAwaitingConfirm = false;
    setPending(true);
    try {
        if (confirm) {
            const payload = mode === 'minimal' ? { mode, confirmToken: confirm.token } : { mode, confirm: true };
            const result = await this.selfCheckRequest(modelName, payload);
            this.renderSelfCheckResult(prefix, result);
        } else if (mode === 'minimal') {
            // 第一段：只取"将要花什么钱、往哪里发"，一个生成请求都不发
            const preview = await this.selfCheckRequest(modelName, { mode });
            // 预览体没有 ok/category，靠令牌区分"这是计划预览"还是"出错了"：
            // 把预览当失败结果渲染会让第二步永远走不到。
            if (!preview.confirmToken) {
                this.renderSelfCheckResult(prefix, preview);
            } else {
                this.renderSelfCheckConfirm(prefix, {
                    kind: 'minimal',
                    message: `将对模型「${preview.configName || modelName}」`
                        + `（${preview.model || '-'}，${preview.providerHost || preview.provider || '-'}）`
                        + `真实生成 ${preview.count || 1} 张图片（${preview.operation || 'T2I'}）并校验，`
                        + '可能按该提供商的计费规则产生费用。测试图片只做校验、不会保存到会话里。'
                        + (preview.expiresInSeconds
                            ? `（确认令牌 ${Math.round(preview.expiresInSeconds / 60)} 分钟内有效，超时需重新发起）` : ''),
                    costText: preview.costUnknown
                        ? '费用未知：该模型未配置单价，实际支出无法预估'
                        : `预估费用：${preview.cost?.display || '-'}`,
                    costUnknown: preview.costUnknown === true,
                    confirmLabel: '确认并生成一次',
                    token: preview.confirmToken
                });
            }
        } else if (mode === 'connectivity') {
            const first = await this.selfCheckRequest(modelName, { mode, confirm: false });
            if (first.category !== 'CONFIRM_REQUIRED') {
                this.renderSelfCheckResult(prefix, first);
            } else {
                this.renderSelfCheckConfirm(prefix, {
                    kind: 'connectivity',
                    message: String(first.message || '探测会向该服务发送一次带鉴权的读取请求。')
                        + '该请求不会生成图片，但部分厂商按请求计费。',
                    confirmLabel: '确认探测一次'
                });
            }
        } else {
            const result = await this.selfCheckRequest(modelName, { mode });
            this.renderSelfCheckResult(prefix, result);
        }
        // 仅在真的跑过（而非停在确认步骤）时刷新：确认期间刷新列表会让面板重绘，
        // 用户正要点的按钮凭空消失。
        if (!this._selfCheckAwaitingConfirm) {
            await this.loadModelManagement();
            this.refreshSelfCheckPanelModel(prefix);
        }
    } catch (error) {
        this.renderSelfCheckResult(prefix, { ok: false, category: 'REQUEST_FAILED' },
            error.message || '自检请求失败');
        this.showToast('自检失败：' + (error.message || '网络错误'), 'error', 6000);
    } finally {
        setPending(false);
    }
};

/** 就地确认条：把"要出网/要花钱"摊开说清，用户点头才继续。 */
GLaDOSConsole.prototype.renderSelfCheckConfirm = function (prefix, options) {
    const host = document.getElementById(prefix + 'SelfCheckResult');
    if (!host) return;
    this._selfCheckAwaitingConfirm = true;
    host.hidden = false;
    host.className = 'model-self-check-result is-confirm';
    const tokenAttr = options.token ? ` data-confirm-token="${this.escapeHtml(options.token)}"` : '';
    host.innerHTML = `<span class="model-self-check-category">需要你确认</span>`
        + `<span class="model-self-check-message">${this.escapeHtml(options.message)}</span>`
        + (options.costText
            ? `<span class="model-self-check-cost${options.costUnknown ? ' is-unknown' : ''}">${this.escapeHtml(options.costText)}</span>`
            : '')
        + `<span class="model-self-check-confirm-actions">`
        + `<button type="button" class="btn btn-sm btn-danger" data-self-check-confirm="${options.kind}"${tokenAttr}>`
        + `${this.escapeHtml(options.confirmLabel)}</button>`
        + `<button type="button" class="btn btn-sm" data-self-check-abort="1">取消</button>`
        + `</span>`;
};

/** 取消就地确认条：回到"什么都没发生"，并说明确实没出网。 */
GLaDOSConsole.prototype.abortSelfCheckConfirm = function (prefix, kind) {
    this._selfCheckAwaitingConfirm = false;
    const host = document.getElementById(prefix + 'SelfCheckResult');
    if (host) {
        host.hidden = true;
        host.className = 'model-self-check-result';
        host.textContent = '';
    }
    this.showToast(kind === 'minimal' ? '已取消最小真实生成，未发起任何生成请求' : '已取消连通性探测', 'info');
};

/** 自检请求：把 HTTP 与业务错误统一成一个结果对象，调用方只判 ok/category。 */
GLaDOSConsole.prototype.selfCheckRequest = async function (modelName, payload) {
    const response = await this.authFetch(`/api/models/${encodeURIComponent(modelName)}/self-check`, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify(payload || {})
    });
    let body = {};
    try {
        body = await response.json();
    } catch (_) {
        body = {};
    }
    if (!response.ok) {
        return { ok: false, category: 'REQUEST_FAILED', message: body.error || body.message || `HTTP ${response.status}`, networkSent: false };
    }
    return body;
};

/** 自检后刷新面板里的"最近一次"摘要（模型数据已随列表刷新）。 */
GLaDOSConsole.prototype.refreshSelfCheckPanelModel = function (prefix) {
    const block = document.getElementById(prefix + 'SelfCheckBlock');
    const modelName = block?.dataset.modelName;
    if (!modelName) return;
    const model = (this.models || []).find(item => item.name === modelName);
    if (!model) return;
    const select = document.getElementById(prefix + 'ModelStatus');
    if (select) {
        select.dataset.selfCheckPassed = model.selfCheckPassed === true ? 'true' : 'false';
        // 服务端会把"自检通过的草稿"推进到已验证：下拉必须跟着走，否则用户看到的
        // 状态和实际保存的状态不一致，再点保存又会被门禁拦一次。
        if (model.status && model.status !== select.dataset.initialStatus) {
            const option = Array.from(select.options).find(item => item.value === model.status);
            if (option) {
                select.value = model.status;
                select.dataset.initialStatus = model.status;
            }
        }
    }
};

/**
 * 受限字段路径校验（镜像后端 JsonFieldPath）：`$.a.b`，1-8 段，每段只允许
 * 字母/数字/下划线/连字符。刻意拒绝 `[0]` 下标与 `*` 通配符——它们是注入原语，
 * 后端也会拒绝；前端先拦一次是为了让错误在提交前就说清楚，而不是等 400。
 *
 * @returns {string|null} 中文错误描述，或 null（通过）
 */
GLaDOSConsole.prototype.validateImageExecFieldPath = function (raw, label, required) {
    const text = String(raw == null ? '' : raw).trim();
    if (!text) return required ? `${label} 不能为空` : null;
    if (text.length > 128) return `${label} 过长（最多 128 字符）`;
    if (text.indexOf('$.') !== 0) return `${label} 必须以 $. 开头，且不支持 [0] 下标与 * 通配符`;
    const body = text.slice(2);
    const segments = body.split('.');
    if (!body || segments.length > 8) return `${label} 段数非法（1-8 段）`;
    for (const segment of segments) {
        if (!/^[A-Za-z0-9_-]+$/.test(segment)) {
            return `${label} 每段只允许字母/数字/下划线/连字符，不支持 [0] 下标与 * 通配符`;
        }
    }
    return null;
};

/** 逗号（中英文均可）分隔的列表；空项丢弃。 */
GLaDOSConsole.prototype.parseImageExecList = function (raw) {
    return String(raw == null ? '' : raw).split(/[,，]/).map(item => item.trim()).filter(Boolean);
};

/** 额外主机白名单：精确主机，或仅允许最左侧 *. 的受控域名通配。 */
GLaDOSConsole.prototype.validateImageExecAllowedHost = function (raw) {
    const host = String(raw == null ? '' : raw).trim().toLowerCase();
    if (!host) return '额外允许的主机名不得为空';
    if (!host.includes('*')) return null;
    if (!host.startsWith('*.') || host.indexOf('*', 1) >= 0) {
        return '通配符只允许作为最左侧的 *. 前缀，例如：*.aliyuncs.com';
    }
    const suffix = host.slice(2);
    if (suffix.split('.').length < 2 || !/^[a-z0-9](?:[a-z0-9-]*[a-z0-9])?(?:\.[a-z0-9](?:[a-z0-9-]*[a-z0-9])?)+$/.test(suffix)) {
        return '通配后缀必须是至少两段的域名，例如：*.aliyuncs.com';
    }
    return null;
};

/** 状态名归一化（与后端 JsonFieldPath.normalizeStatus 一致：trim + 小写）。 */
GLaDOSConsole.prototype.normalizeImageExecStatus = function (status) {
    return String(status == null ? '' : status).trim().toLowerCase();
};

/** 轮询模板占位符校验：只允许白名单占位符。 */
GLaDOSConsole.prototype.validateImageExecPathTemplate = function (raw) {
    const text = String(raw == null ? '' : raw).trim();
    if (!text) return '轮询地址模板（path_template）不能为空';
    const allowed = this.imageExecAllowedPlaceholders();
    const unknown = [];
    for (const match of text.matchAll(/\{([^{}]*)\}/g)) {
        if (!allowed.includes(match[1])) unknown.push(match[1]);
    }
    if (unknown.length) {
        return `轮询地址模板只允许占位符 {task_id}/{poll_url}/{model}/{request_id}，发现：{${unknown[0]}}`;
    }
    return null;
};

/**
 * 收集异步执行配置提交体（生图 `imageExecution` / 视频 `videoExecution` 共用，
 * 由 options 决定输入 ID 前缀、提交键与协议白名单）。
 *
 * <p>同步模式显式提交 `{key}: null` 而不是省略字段：后端契约里
 * 「null = 清空回同步」「字段缺失 = 保持现状」。用户把已有异步模型改回同步时，
 * 只有发 null 才会真正清掉 config.json 里的 async_task；省略字段会让旧配置
 * 静默留下并继续生效。视频只走异步（VGI-01：alwaysAsync），不提供同步出口。</p>
 *
 * @param {object} options `{idsSuffix, key, allowedProtocols, alwaysAsync, fixedResult}`
 *   - idsSuffix：输入 ID 后缀组（生图 'Exec'，视频 'VExec'，与渲染侧一致）
 *   - key：提交体键名（imageExecution / videoExecution）
 *   - allowedProtocols：该协议下允许异步的协议白名单（镜像后端组合校验）
 *   - alwaysAsync：true 时不读同步/异步单选，恒按异步收集（视频）
 *   - fixedResult：视频结果提取由引擎固定（$.output.video_url），不暴露输入框，
 *     直接以该对象充当 result 块（仍满足后端结构校验）
 * @returns {object|false} 形如 `{[key]: ...}` 的对象；校验失败返回 false（已 toast）
 */
GLaDOSConsole.prototype.collectExecutionFields = function (prefix, protocol, options) {
    const ids = options.idsSuffix || 'Exec';
    const key = options.key || 'imageExecution';
    const alwaysAsync = options.alwaysAsync === true;
    const value = (suffix) => String(document.getElementById(prefix + ids + suffix)?.value || '').trim();
    const checked = (suffix) => Boolean(document.getElementById(prefix + ids + suffix)?.checked);
    const fail = (message) => {
        this.showToast(message, 'warning', 6000);
        return false;
    };

    if (!alwaysAsync && this.readImageExecutionMode(prefix) === 'sync') {
        return { [key]: null };
    }
    // 后端组合校验镜像：async 只允许白名单协议；先在这里说清楚，不让用户白等一次 400。
    if (protocol && !options.allowedProtocols.includes(protocol)) {
        return fail('异步执行（mode=async）仅支持 ' + options.allowedProtocols.join(' / ')
            + ' 协议，当前协议不支持；请改回同步或切换协议');
    }

    const submitPath = value('SubmitPath');
    if (!submitPath) return fail('异步配置缺少提交路径（submit.path）');

    let addHeaders = {};
    const addHeadersText = value('AddHeaders');
    if (addHeadersText) {
        try {
            const parsed = JSON.parse(addHeadersText);
            if (!parsed || typeof parsed !== 'object' || Array.isArray(parsed)) {
                return fail('提交额外请求头（add_headers）必须是 JSON 对象，如 {"X-DashScope-Async":"enable"}');
            }
            for (const [k, v] of Object.entries(parsed)) {
                if (typeof v !== 'string' || /\r|\n/.test(k) || /\r|\n/.test(v)) {
                    return fail('提交额外请求头（add_headers）的键与值必须是合法字符串，不得含换行');
                }
            }
            addHeaders = parsed;
        } catch (e) {
            return fail('提交额外请求头（add_headers）不是合法 JSON：' + e.message);
        }
    }

    const taskIdPath = value('TaskIdPath');
    const taskIdError = this.validateImageExecFieldPath(taskIdPath, '任务 ID 字段路径（task_id_path）', true);
    if (taskIdError) return fail(taskIdError);

    const pollUrlPath = value('PollUrlPath');
    const pollUrlError = this.validateImageExecFieldPath(pollUrlPath, '轮询地址字段路径（poll_url_path）', false);
    if (pollUrlError) return fail(pollUrlError);

    const statusPath = value('PendingStatusPath');
    const statusPathError = this.validateImageExecFieldPath(statusPath, '状态字段路径（pending_status_path）', false);
    if (statusPathError) return fail(statusPathError);

    const pathTemplate = value('PathTemplate');
    const templateError = this.validateImageExecPathTemplate(pathTemplate);
    if (templateError) return fail(templateError);

    const pendingStatuses = this.parseImageExecList(value('PendingStatuses'));
    const successStatuses = this.parseImageExecList(value('SuccessStatuses'));
    const failureStatuses = this.parseImageExecList(value('FailureStatuses'));
    if (!pendingStatuses.length) return fail('处理中状态集合（pending_statuses）不能为空，如 queued, in_progress');
    if (!successStatuses.length) return fail('成功状态集合（success_statuses）不能为空，如 completed');
    if (!failureStatuses.length) return fail('失败状态集合（failure_statuses）不能为空，如 failed');
    const normalize = (list) => new Set(list.map(item => this.normalizeImageExecStatus(item)));
    const pendingSet = normalize(pendingStatuses);
    const successSet = normalize(successStatuses);
    const failureSet = normalize(failureStatuses);
    for (const status of pendingSet) {
        if (successSet.has(status) || failureSet.has(status)) {
            return fail(`状态集合不得重叠：'${status}' 同时出现在处理中与成功/失败集合中`);
        }
    }
    for (const status of successSet) {
        if (failureSet.has(status)) return fail(`状态集合不得重叠：'${status}' 同时出现在成功与失败集合中`);
    }

    const intervalMs = Number(value('IntervalMs'));
    if (!Number.isInteger(intervalMs) || intervalMs < 200 || intervalMs > 30000) {
        return fail('轮询间隔（interval_ms）必须是 200~30000 之间的整数毫秒');
    }
    const timeoutMs = Number(value('TimeoutMs'));
    if (!Number.isInteger(timeoutMs) || timeoutMs < 5000 || timeoutMs > 600000) {
        return fail('总超时（timeout_ms）必须是 5000~600000 之间的整数毫秒');
    }
    const maxAttempts = Number(value('MaxAttempts'));
    if (!Number.isInteger(maxAttempts) || maxAttempts < 1 || maxAttempts > 1000) {
        return fail('最大轮询次数（max_attempts）必须是 1~1000 之间的整数');
    }

    let result;
    if (options.fixedResult) {
        result = Object.assign({}, options.fixedResult);
    } else {
        const imagesPath = value('ImagesPath');
        const imagesPathError = this.validateImageExecFieldPath(imagesPath, '图片数组路径（images_path）', true);
        if (imagesPathError) return fail(imagesPathError);

        const filterPath = value('FilterPath');
        if (filterPath) {
            const filterPathError = this.validateImageExecFieldPath(filterPath, '结果项过滤字段路径（filter_path）', false);
            if (filterPathError) return fail(filterPathError);
        }
        const filterValue = value('FilterValue');

        const optionalPaths = [
            ['ImageUrlPath', 'image_url_path', '图片 URL 字段路径'],
            ['B64Path', 'b64_path', 'Base64 字段路径'],
            ['MimeTypePath', 'mime_type_path', 'MIME 类型字段路径'],
            ['ExpiresAtPath', 'expires_at_path', '过期时间字段路径'],
            ['ErrorPath', 'error_path', '错误消息字段路径']
        ];
        const optionalValues = {};
        for (const [suffix, resultKey, label] of optionalPaths) {
            const raw = value(suffix);
            const error = this.validateImageExecFieldPath(raw, label, false);
            if (error) return fail(error);
            optionalValues[resultKey] = raw;
        }

        result = { images_path: imagesPath };
        if (optionalValues.image_url_path) result.image_url_path = optionalValues.image_url_path;
        if (optionalValues.b64_path) result.b64_path = optionalValues.b64_path;
        if (optionalValues.mime_type_path) result.mime_type_path = optionalValues.mime_type_path;
        if (optionalValues.expires_at_path) result.expires_at_path = optionalValues.expires_at_path;
        if (optionalValues.error_path) result.error_path = optionalValues.error_path;
        if (filterPath) result.filter_path = filterPath;
        if (filterValue) result.filter_value = filterValue;
    }

    const extraAllowedHosts = this.parseImageExecList(value('ExtraHosts'));
    for (const host of extraAllowedHosts) {
        if (/\s/.test(host)) return fail('额外允许的主机名不得包含空白字符：' + host);
        const hostError = this.validateImageExecAllowedHost(host);
        if (hostError) return fail(hostError + '：' + host);
    }

    const response = { task_id_path: taskIdPath };
    if (pollUrlPath) response.poll_url_path = pollUrlPath;
    if (statusPath) response.pending_status_path = statusPath;

    const poll = {
        method: 'GET',
        path_template: pathTemplate,
        interval_ms: intervalMs,
        timeout_ms: timeoutMs,
        max_attempts: maxAttempts,
        pending_statuses: pendingStatuses,
        success_statuses: successStatuses,
        failure_statuses: failureStatuses
    };
    const pollBaseUrl = value('PollBaseUrl');
    if (pollBaseUrl) poll.poll_base_url = pollBaseUrl;

    const submit = {
        method: 'POST',
        path: submitPath,
        add_json_fields: checked('AddAsync') ? { async: true } : {}
    };
    if (Object.keys(addHeaders).length) submit.add_headers = addHeaders;

    return {
        [key]: {
            mode: 'async',
            async_task: {
                protocol: 'rest_json_task',
                submit,
                response,
                poll,
                result,
                extra_allowed_hosts: extraAllowedHosts,
                allow_insecure_http: checked('InsecureHttp')
            }
        }
    };
};

/**
 * RightAPI 预设的轮询基址：站点根（api_base 去掉结尾的 /draw）。
 * 取不到提供商 apiBase 时留空，由用户手填。
 */
GLaDOSConsole.prototype.deriveImageExecPollBaseUrl = function (prefix) {
    const selectId = prefix === 'modal' ? 'modalModelProvider' : 'modalEditProvider';
    const providerName = document.getElementById(selectId)?.value || '';
    const provider = (this.providers || []).find(item => item.name === providerName);
    const apiBase = String(provider?.apiBase || '').trim().replace(/\/+$/, '');
    if (!apiBase) return '';
    return apiBase.replace(/\/draw$/i, '');
};

/**
 * 预设样例：只回填表单字段，保存后仍是结构化配置，不按 Provider 名称自动套用。
 * CCTQ = 提交后返回 $.poll_url，轮询模板用 {task_id}；
 * RightAPI = 绘图 api_base 指向 …/draw，轮询走站点根 /v1/tasks/{task_id}。
 */
GLaDOSConsole.prototype.applyImageExecutionPreset = function (prefix, preset) {
    const set = (suffix, value) => {
        const el = document.getElementById(prefix + suffix);
        if (el) el.value = value;
    };
    const check = (suffix, on) => {
        const el = document.getElementById(prefix + suffix);
        if (el) el.checked = !!on;
    };

    set('ExecIntervalMs', '3000');
    set('ExecTimeoutMs', '300000');
    set('ExecMaxAttempts', '100');
    check('ExecAddAsync', true);
    check('ExecInsecureHttp', false);
    set('ExecExtraHosts', '');

    if (preset === 'rightapi') {
        set('ExecSubmitPath', '/v1/images/generations');
        set('ExecTaskIdPath', '$.task_id');
        set('ExecPollUrlPath', '');
        set('ExecPendingStatusPath', '$.status');
        set('ExecPollBaseUrl', this.deriveImageExecPollBaseUrl(prefix));
        set('ExecPathTemplate', '/v1/tasks/{task_id}');
        set('ExecPendingStatuses', 'queued, in_progress, processing');
        set('ExecSuccessStatuses', 'completed');
        set('ExecFailureStatuses', 'failed');
        set('ExecImagesPath', '$.data');
        set('ExecImageUrlPath', '$.url');
        set('ExecB64Path', '');
        set('ExecMimeTypePath', '');
        set('ExecExpiresAtPath', '');
        set('ExecErrorPath', '');
        this.showToast('已填入 RightAPI 样例：轮询基址为站点根（不含 /draw），MIME 留空靠魔数嗅探；请确认后保存', 'info', 6000);
        return;
    }

    set('ExecSubmitPath', '/v1/images/generations');
    set('ExecTaskIdPath', '$.id');
    set('ExecPollUrlPath', '$.poll_url');
    set('ExecPendingStatusPath', '$.status');
    set('ExecPollBaseUrl', '');
    set('ExecPathTemplate', '/v1/images/tasks/{task_id}');
    set('ExecPendingStatuses', 'queued, in_progress');
    set('ExecSuccessStatuses', 'completed');
    set('ExecFailureStatuses', 'failed');
    set('ExecImagesPath', '$.result.data');
    set('ExecImageUrlPath', '$.url');
    set('ExecB64Path', '');
    set('ExecMimeTypePath', '');
    set('ExecExpiresAtPath', '$.expires_at');
    set('ExecErrorPath', '$.error.message');
    this.showToast('已填入 CCTQ 样例：提交注入 async:true，轮询模板使用 {task_id}；请确认后保存', 'info', 5000);
};

/** 异步 + 图生图的能力提示：后端运行时会拒绝该组合，这里提前说清楚。 */
GLaDOSConsole.prototype.syncImageExecI2IHint = function (prefix) {
    const hint = document.getElementById(prefix + 'AsyncI2IHint');
    if (!hint) return;
    const asyncMode = document.getElementById(prefix + 'ExecAsync')?.checked;
    const i2i = document.getElementById(prefix + 'CapI2I')?.checked;
    hint.hidden = !(asyncMode && i2i);
};

/** 绑定执行方式单选 / 预设按钮 / i2i 提示（弹窗打开后调用）。 */
GLaDOSConsole.prototype.bindImageExecutionFields = function (prefix) {
    const syncRadio = document.getElementById(prefix + 'ExecSync');
    const asyncRadio = document.getElementById(prefix + 'ExecAsync');
    const config = document.getElementById(prefix + 'AsyncConfig');
    if (!syncRadio || !asyncRadio || !config) return;

    const sync = () => {
        config.hidden = !asyncRadio.checked;
        // §6.2：切回同步后异步配置不再被复制，提示同步消失，避免留下"仍然带异步配置"的错觉。
        const copyNotice = document.getElementById(prefix + 'CopyAsyncNotice');
        if (copyNotice) copyNotice.hidden = !asyncRadio.checked;
        this.syncImageExecI2IHint(prefix);
    };
    syncRadio.onchange = sync;
    asyncRadio.onchange = sync;

    const cctq = document.getElementById(prefix + 'PresetCctq');
    if (cctq) cctq.onclick = () => this.applyImageExecutionPreset(prefix, 'cctq');
    const rightapi = document.getElementById(prefix + 'PresetRightApi');
    if (rightapi) rightapi.onclick = () => this.applyImageExecutionPreset(prefix, 'rightapi');

    const i2i = document.getElementById(prefix + 'CapI2I');
    if (i2i) i2i.addEventListener('change', () => this.syncImageExecI2IHint(prefix));

    sync();
};

/**
 * 阿里云百炼视频预设（VGI-01 / 调研 §2.1）：提交 /api/v1/services/aigc/video-generation/video-synthesis，
 * 请求头 X-DashScope-Async: enable，轮询 /api/v1/tasks/{task_id}，状态在 $.output.task_status。
 * 结果提取固定 $.output.video_url（引擎硬编码），不在此列出。
 */
GLaDOSConsole.prototype.applyVideoExecutionPreset = function (prefix) {
    const set = (suffix, value) => {
        const el = document.getElementById(prefix + 'VExec' + suffix);
        if (el) el.value = value;
    };
    const check = (suffix, on) => {
        const el = document.getElementById(prefix + 'VExec' + suffix);
        if (el) el.checked = !!on;
    };

    set('SubmitPath', '/api/v1/services/aigc/video-generation/video-synthesis');
    set('AddHeaders', '{"X-DashScope-Async":"enable"}');
    check('AddAsync', false);
    set('TaskIdPath', '$.output.task_id');
    set('PollUrlPath', '');
    set('PendingStatusPath', '$.output.task_status');
    set('PollBaseUrl', '');
    set('PathTemplate', '/api/v1/tasks/{task_id}');
    set('IntervalMs', '3000');
    set('TimeoutMs', '600000');
    set('MaxAttempts', '200');
    set('PendingStatuses', 'PENDING, RUNNING');
    set('SuccessStatuses', 'SUCCEEDED');
    set('FailureStatuses', 'FAILED, CANCELED');
    check('InsecureHttp', false);
    set('ExtraHosts', '*.aliyuncs.com');
    this.showToast('已填入阿里云百炼视频样例：提交路径相对提供商 apiBase（填到域名根，不含 /compatible-mode/v1）；请确认后保存', 'info', 6000);
};

/** 绑定视频执行配置（弹窗打开后调用）：目前只有预设按钮，配置恒为异步无单选。 */
GLaDOSConsole.prototype.bindVideoExecutionFields = function (prefix) {
    const preset = document.getElementById(prefix + 'VPresetDashscope');
    if (preset) preset.onclick = () => this.applyVideoExecutionPreset(prefix);
};

/**
 * 弹窗内部类型 Tab HTML（OPT-IMG-001 弹窗部分；添加/编辑共用，prefix 为 'modal' 或 'modalEdit'）。
 *
 * 结构：隐藏 input 承载当前类型（text/image/multimodal/video，与提交数据口径一致），
 * 「文本模型/生图模型/视频模型」三个 Tab 各自展示对应字段面板；公共字段在 Tab 外。
 * textFieldsHtml 为文本侧字段（上下文/思考/识图），由调用方传入以复用两套输入 ID。
 * model 为已有定义（添加时传 null）；defaultType 用于按当前外层 Tab 决定添加时的默认类型与初始视图。
 */
GLaDOSConsole.prototype.imageModelFieldsHtml = function (prefix, model, defaultType, textFieldsHtml) {
    const m = model || {};
    const type = m.type || defaultType || 'text';
    const caps = Array.isArray(m.imageCapabilities) ? m.imageCapabilities : [];
    const protocol = m.imageProtocol || 'none';
    // 执行方式：未配置（含添加/复制时来源没有）一律按同步显示，不臆造异步配置。
    const execMode = this.imageExecutionModeOf(model);
    const asyncTask = (m.imageExecution && m.imageExecution.async_task) || {};
    const submitCfg = asyncTask.submit || {};
    const responseCfg = asyncTask.response || {};
    const pollCfg = asyncTask.poll || {};
    const resultCfg = asyncTask.result || {};
    const addJsonFields = submitCfg.add_json_fields || {};
    const text = (value) => (value === null || value === undefined ? '' : String(value));
    const statusText = (list) => (Array.isArray(list) ? list.join(', ') : '');
    const numText = (value, fallback) => (value === null || value === undefined ? fallback : String(value));
    const headersText = (map) => (map && typeof map === 'object' ? JSON.stringify(map) : '');
    // 初始视图：视频/纯图像模型落在对应 Tab；添加时跟随外层 Tab；双能力编辑跟随当前外层 Tab。
    const view = model
        ? (type === 'video' ? 'video'
            : (type === 'image' || (type === 'multimodal' && this.modelMgmtTab === 'image')) ? 'image' : 'text')
        : (defaultType === 'video' ? 'video' : defaultType === 'image' ? 'image' : 'text');
    const viewImage = view === 'image';
    const viewVideo = view === 'video';
    return `
        <input type="hidden" id="${prefix}ModelType" value="${type}">
        <div class="model-kind-tabs" role="tablist" aria-label="模型类型">
            <button type="button" class="model-kind-tab${view === 'text' ? ' active' : ''}" id="${prefix}TabText" role="tab"
                    aria-selected="${view === 'text' ? 'true' : 'false'}" aria-controls="${prefix}TextFields" tabindex="${view === 'text' ? 0 : -1}">文本模型</button>
            <button type="button" class="model-kind-tab${viewImage ? ' active' : ''}" id="${prefix}TabImage" role="tab"
                    aria-selected="${viewImage ? 'true' : 'false'}" aria-controls="${prefix}ImageFields" tabindex="${viewImage ? 0 : -1}">生图模型</button>
            <button type="button" class="model-kind-tab${viewVideo ? ' active' : ''}" id="${prefix}TabVideo" role="tab"
                    aria-selected="${viewVideo ? 'true' : 'false'}" aria-controls="${prefix}VideoFields" tabindex="${viewVideo ? 0 : -1}">视频模型</button>
        </div>
        <div id="${prefix}TextFields" role="tabpanel" aria-label="文本模型字段"${view === 'text' ? '' : ' hidden'}>
            <div class="model-kind-hint" id="${prefix}TextKindHint" hidden>该模型同时支持生图（多模态）：生图能力、协议与成本在「生图模型」Tab 中，切换 Tab 不会丢失已填内容。</div>
            ${textFieldsHtml || ''}
            <div class="form-group"><label for="${prefix}InputCost">输入成本（元 / 百万 Token）</label>
                <input class="form-control" id="${prefix}InputCost" type="number" min="0" step="any" value="${numText(m.inputCostPerMillion, '0')}"></div>
            <div class="form-group"><label for="${prefix}CachedInputCost">缓存命中成本（元 / 百万 Token）</label>
                <input class="form-control" id="${prefix}CachedInputCost" type="number" min="0" step="any" value="${numText(m.cachedInputCostPerMillion, '0')}"></div>
            <div class="form-group"><label for="${prefix}OutputCost">输出成本（元 / 百万 Token）</label>
                <input class="form-control" id="${prefix}OutputCost" type="number" min="0" step="any" value="${numText(m.outputCostPerMillion, '0')}"></div>
        </div>
        <div id="${prefix}ImageFields" role="tabpanel" aria-label="生图模型字段"${viewImage ? '' : ' hidden'}>
            <div class="form-group">
                <label>图像能力 *</label>
                <label style="margin-right:16px;font-weight:normal;">
                    <input type="checkbox" id="${prefix}CapT2I" ${caps.includes('t2i') ? 'checked' : ''} style="margin-right:6px;">文生图
                </label>
                <label style="font-weight:normal;">
                    <input type="checkbox" id="${prefix}CapI2I" ${caps.includes('i2i') ? 'checked' : ''} style="margin-right:6px;">图生图
                </label>
            </div>
            <div class="form-group">
                <label for="${prefix}ImageProtocol">生图协议 *</label>
                <select class="form-control" id="${prefix}ImageProtocol">
                    <option value="openai_images" ${protocol === 'openai_images' ? 'selected' : ''}>openai_images（OpenAI 兼容 /v1/images/generations）</option>
                    <option value="volc_seedream" ${protocol === 'volc_seedream' ? 'selected' : ''}>volc_seedream（火山方舟 Seedream）</option>
                    <option value="dashscope" ${protocol === 'dashscope' ? 'selected' : ''}>dashscope（阿里云百炼旧版 wanx 文生图）</option>
                    <option value="dashscope_mm" ${protocol === 'dashscope_mm' ? 'selected' : ''}>dashscope_mm（阿里云百炼新版多模态 qwen-image / wan2.6）</option>
                    <option value="google_generate_content" ${protocol === 'google_generate_content' ? 'selected' : ''}>google_generate_content（Gemini）</option>
                    <option value="sd_webui" ${protocol === 'sd_webui' ? 'selected' : ''}>sd_webui（Stable Diffusion WebUI）</option>
                    <option value="comfyui" ${protocol === 'comfyui' ? 'selected' : ''}>comfyui（ComfyUI）</option>
                </select>
                <small style="color: #888; display: block; margin-top: 4px;">本地 SD WebUI 填 apiBase 如 http://localhost:7860/sdapi/v1，协议选 sd_webui，apiKey 留空。dashscope_mm 覆盖 qwen-image（T2I/I2I，2.1 最多 10 张参考图、3.0 最多 3 张）与 wan2.6（仅 T2I），apiBase 填到 /api/v1。</small>
            </div>
            ${this.modelSchemaPanelHtml(prefix, model)}
            <div class="form-group">
                <label for="${prefix}CostPerImage">单张成本（元/次，可选）</label>
                <input type="number" class="form-control" id="${prefix}CostPerImage" min="0" step="0.0001"
                       value="${m.costPerImage != null ? m.costPerImage : ''}" placeholder="留空则生图后不展示成本；本地模型留空即为 0">
            </div>
            <div class="form-group">
                <label>
                    <input type="checkbox" id="${prefix}DualText" ${type === 'multimodal' ? 'checked' : ''} style="margin-right: 8px;">
                    同时保留文本对话与识图能力（多模态，如 gpt-image-1）
                </label>
                <small style="color: #888; display: block; margin-top: 4px;">勾选后该模型同时出现在文本与生图两侧；取消则仅作为生图模型。</small>
            </div>
            <div class="form-group">
                <label>生图执行方式 *</label>
                <label style="margin-right:16px;font-weight:normal;">
                    <input type="radio" name="${prefix}ExecMode" id="${prefix}ExecSync" value="sync" ${execMode === 'async' ? '' : 'checked'} style="margin-right:6px;">同步生图（默认）
                </label>
                <label style="font-weight:normal;">
                    <input type="radio" name="${prefix}ExecMode" id="${prefix}ExecAsync" value="async" ${execMode === 'async' ? 'checked' : ''} style="margin-right:6px;">异步任务（高级选项）
                </label>
                <small style="color: #888; display: block; margin-top: 4px;">同步 = 一次请求直接返回图片；异步 = 先提交任务拿到 task ID，再按下面的配置轮询到完成。异步支持 openai_images 与 dashscope_mm 协议。</small>
            </div>
            <div id="${prefix}AsyncConfig"${execMode === 'async' ? '' : ' hidden'}>
                <p class="image-exec-warning" id="${prefix}AsyncWarning" role="note">
                    <span class="image-exec-warning-icon" aria-hidden="true">⚠</span>
                    <span>异步是供应商/模型特定的可选协议，不是所有图片模型的通用默认。请确认该模型的异步提交、轮询和结果接口真实可用。</span>
                </p>
                <div class="form-group">
                    <button type="button" class="btn btn-sm" id="${prefix}PresetCctq" style="margin-right:8px;">填入 CCTQ 样例</button>
                    <button type="button" class="btn btn-sm" id="${prefix}PresetRightApi">填入 RightAPI 样例</button>
                    <small style="color: #888; display: block; margin-top: 4px;">预设只回填下面的表单字段（保存后仍是结构化配置），不会按 Provider 名称自动套用。</small>
                </div>
                <div class="model-kind-hint" id="${prefix}AsyncI2IHint"${caps.includes('i2i') ? '' : ' hidden'}>异步首期不支持图生图/mask（/images/edits 为 multipart 表单），仅文生图可用。</div>
                <details class="model-advanced-details" open>
                    <summary>异步任务配置<span class="model-advanced-summary">（提交 / 轮询 / 结果提取）</span></summary>
                    <div class="model-advanced-body">
                        <div class="form-group">
                            <label for="${prefix}ExecTaskProtocol">任务协议 *</label>
                            <input class="form-control" id="${prefix}ExecTaskProtocol" value="rest_json_task" readonly>
                            <small style="color: #888; display: block; margin-top: 4px;">首期仅支持 rest_json_task（JSON 提交 + JSON 轮询），不可修改。</small>
                        </div>
                        <div class="form-group">
                            <label for="${prefix}ExecSubmitPath">提交路径（submit.path）*</label>
                            <input class="form-control" id="${prefix}ExecSubmitPath" placeholder="例如：/v1/images/generations" value="${this.escapeHtml(text(submitCfg.path))}">
                            <small style="color: #888; display: block; margin-top: 4px;">相对该提供商 apiBase 的路径，或完整 http(s) 地址；提交方法固定 POST。</small>
                        </div>
                        <div class="form-group">
                            <label for="${prefix}ExecAddHeaders">提交额外请求头（submit.add_headers，JSON 对象，可选）</label>
                            <input class="form-control" id="${prefix}ExecAddHeaders" placeholder='例如：{"X-DashScope-Async":"enable"}' value="${this.escapeHtml(headersText(submitCfg.add_headers))}">
                            <small style="color: #888; display: block; margin-top: 4px;">dashscope_mm 异步必须填 {"X-DashScope-Async":"enable"}；仅作用于提交请求，不污染轮询与下载。</small>
                        </div>
                        <div class="form-group">
                            <label>
                                <input type="checkbox" id="${prefix}ExecAddAsync" ${addJsonFields.async === true ? 'checked' : ''} style="margin-right: 8px;">
                                在提交 JSON 中注入 async: true
                            </label>
                            <small style="color: #888; display: block; margin-top: 4px;">多数异步图片 Provider（CCTQ / RightAPI）靠这个字段把请求切到异步队列；与 stream 互斥，本面板不提供 stream。</small>
                        </div>
                        <div class="form-group">
                            <label for="${prefix}ExecTaskIdPath">任务 ID 字段路径（response.task_id_path）*</label>
                            <input class="form-control" id="${prefix}ExecTaskIdPath" placeholder="例如：$.id 或 $.task_id" value="${this.escapeHtml(text(responseCfg.task_id_path))}">
                            <small style="color: #888; display: block; margin-top: 4px;">在提交响应里取 task ID 的路径；取不到按提交失败处理。</small>
                        </div>
                        <div class="form-group">
                            <label for="${prefix}ExecPollUrlPath">轮询地址字段路径（response.poll_url_path）</label>
                            <input class="form-control" id="${prefix}ExecPollUrlPath" placeholder="例如：$.poll_url（留空表示用下面的轮询模板）" value="${this.escapeHtml(text(responseCfg.poll_url_path))}">
                            <small style="color: #888; display: block; margin-top: 4px;">提交响应直接给出完整轮询地址时填（CCTQ）；留空则按轮询模板拼接。</small>
                        </div>
                        <div class="form-group">
                            <label for="${prefix}ExecPendingStatusPath">状态字段路径（response.pending_status_path）</label>
                            <input class="form-control" id="${prefix}ExecPendingStatusPath" placeholder="留空按 $.status" value="${this.escapeHtml(text(responseCfg.pending_status_path))}">
                            <small style="color: #888; display: block; margin-top: 4px;">提交响应与轮询响应共用同一个状态字段路径。</small>
                        </div>
                        <div class="form-group">
                            <label for="${prefix}ExecPollBaseUrl">轮询基址（poll.poll_base_url）</label>
                            <input class="form-control" id="${prefix}ExecPollBaseUrl" placeholder="留空跟随提供商 apiBase" value="${this.escapeHtml(text(pollCfg.poll_base_url))}">
                            <small style="color: #888; display: block; margin-top: 4px;">轮询地址与绘图地址不同源时填站点根（RightAPI 的 apiBase 指向 …/draw，这里填不含 /draw 的站点根）。</small>
                        </div>
                        <div class="form-group">
                            <label for="${prefix}ExecPathTemplate">轮询路径模板（poll.path_template）*</label>
                            <input class="form-control" id="${prefix}ExecPathTemplate" placeholder="例如：/v1/images/tasks/{task_id}" value="${this.escapeHtml(text(pollCfg.path_template))}">
                            <small style="color: #888; display: block; margin-top: 4px;">占位符白名单：{task_id} / {poll_url} / {model} / {request_id}，其他占位符会被拒绝。</small>
                        </div>
                        <div class="form-group">
                            <label for="${prefix}ExecIntervalMs">轮询间隔（interval_ms，毫秒）*</label>
                            <input type="number" class="form-control" id="${prefix}ExecIntervalMs" min="200" max="30000" step="100" value="${this.escapeHtml(numText(pollCfg.interval_ms, '3000'))}">
                            <small style="color: #888; display: block; margin-top: 4px;">200~30000；太密会被供应商限流。</small>
                        </div>
                        <div class="form-group">
                            <label for="${prefix}ExecTimeoutMs">单张总超时（timeout_ms，毫秒）*</label>
                            <input type="number" class="form-control" id="${prefix}ExecTimeoutMs" min="5000" max="600000" step="1000" value="${this.escapeHtml(numText(pollCfg.timeout_ms, '300000'))}">
                            <small style="color: #888; display: block; margin-top: 4px;">5000~600000；超过即按超时失败，不再继续轮询。</small>
                        </div>
                        <div class="form-group">
                            <label for="${prefix}ExecMaxAttempts">最大轮询次数（max_attempts）*</label>
                            <input type="number" class="form-control" id="${prefix}ExecMaxAttempts" min="1" max="1000" step="1" value="${this.escapeHtml(numText(pollCfg.max_attempts, '100'))}">
                            <small style="color: #888; display: block; margin-top: 4px;">1~1000；与总超时同时生效，先到者为准。</small>
                        </div>
                        <div class="form-group">
                            <label for="${prefix}ExecPendingStatuses">处理中状态（pending_statuses）*</label>
                            <input class="form-control" id="${prefix}ExecPendingStatuses" placeholder="例如：queued, in_progress" value="${this.escapeHtml(statusText(pollCfg.pending_statuses))}">
                            <small style="color: #888; display: block; margin-top: 4px;">逗号分隔；未列出的状态按安全失败处理，必须显式声明。</small>
                        </div>
                        <div class="form-group">
                            <label for="${prefix}ExecSuccessStatuses">成功状态（success_statuses）*</label>
                            <input class="form-control" id="${prefix}ExecSuccessStatuses" placeholder="例如：completed" value="${this.escapeHtml(statusText(pollCfg.success_statuses))}">
                            <small style="color: #888; display: block; margin-top: 4px;">逗号分隔；与处理中/失败集合不得重叠。</small>
                        </div>
                        <div class="form-group">
                            <label for="${prefix}ExecFailureStatuses">失败状态（failure_statuses）*</label>
                            <input class="form-control" id="${prefix}ExecFailureStatuses" placeholder="例如：failed" value="${this.escapeHtml(statusText(pollCfg.failure_statuses))}">
                            <small style="color: #888; display: block; margin-top: 4px;">逗号分隔；与处理中/成功集合不得重叠。</small>
                        </div>
                        <div class="form-group">
                            <label for="${prefix}ExecImagesPath">图片数组路径（result.images_path）*</label>
                            <input class="form-control" id="${prefix}ExecImagesPath" placeholder="例如：$.result.data 或 $.data" value="${this.escapeHtml(text(resultCfg.images_path))}">
                            <small style="color: #888; display: block; margin-top: 4px;">任务完成后从轮询响应里取图片数组的路径。</small>
                        </div>
                        <div class="form-group">
                            <label for="${prefix}ExecFilterPath">结果项过滤字段路径（result.filter_path，可选）</label>
                            <input class="form-control" id="${prefix}ExecFilterPath" placeholder="例如：$.type（留空不过滤）" value="${this.escapeHtml(text(resultCfg.filter_path))}">
                            <small style="color: #888; display: block; margin-top: 4px;">图片数组是混合数组时（如 dashscope_mm 的 choices[].content[]）按该字段过滤。</small>
                        </div>
                        <div class="form-group">
                            <label for="${prefix}ExecFilterValue">过滤保留取值（result.filter_value，可选）</label>
                            <input class="form-control" id="${prefix}ExecFilterValue" placeholder="例如：image（配合 filter_path 使用）" value="${this.escapeHtml(text(resultCfg.filter_value))}">
                            <small style="color: #888; display: block; margin-top: 4px;">大小写不敏感；留空则保留所有项。</small>
                        </div>
                        <div class="form-group">
                            <label for="${prefix}ExecImageUrlPath">图片 URL 字段路径（result.image_url_path）</label>
                            <input class="form-control" id="${prefix}ExecImageUrlPath" placeholder="留空按 $.url" value="${this.escapeHtml(text(resultCfg.image_url_path))}">
                            <small style="color: #888; display: block; margin-top: 4px;">数组元素内的 URL 字段；留空按 $.url。</small>
                        </div>
                        <div class="form-group">
                            <label for="${prefix}ExecB64Path">Base64 字段路径（result.b64_path）</label>
                            <input class="form-control" id="${prefix}ExecB64Path" placeholder="留空按 $.b64_json" value="${this.escapeHtml(text(resultCfg.b64_path))}">
                            <small style="color: #888; display: block; margin-top: 4px;">Provider 直接内联返回图片时填；留空按 $.b64_json。</small>
                        </div>
                        <div class="form-group">
                            <label for="${prefix}ExecMimeTypePath">MIME 类型字段路径（result.mime_type_path）</label>
                            <input class="form-control" id="${prefix}ExecMimeTypePath" placeholder="留空靠响应头与魔数嗅探" value="${this.escapeHtml(text(resultCfg.mime_type_path))}">
                            <small style="color: #888; display: block; margin-top: 4px;">留空时用响应头与文件魔数判断图片类型，一般无需填写。</small>
                        </div>
                        <div class="form-group">
                            <label for="${prefix}ExecExpiresAtPath">过期时间字段路径（result.expires_at_path）</label>
                            <input class="form-control" id="${prefix}ExecExpiresAtPath" placeholder="例如：$.expires_at（ISO-8601，可留空）" value="${this.escapeHtml(text(resultCfg.expires_at_path))}">
                            <small style="color: #888; display: block; margin-top: 4px;">部分 Provider 的图片链接会过期；填了才能在过期前提醒。</small>
                        </div>
                        <div class="form-group">
                            <label for="${prefix}ExecErrorPath">错误消息字段路径（result.error_path）</label>
                            <input class="form-control" id="${prefix}ExecErrorPath" placeholder="例如：$.error.message" value="${this.escapeHtml(text(resultCfg.error_path))}">
                            <small style="color: #888; display: block; margin-top: 4px;">任务失败时从响应里取供应商原始错误，便于定位。</small>
                        </div>
                        <div class="form-group">
                            <label for="${prefix}ExecExtraHosts">额外允许的主机（extra_allowed_hosts）</label>
                            <input class="form-control" id="${prefix}ExecExtraHosts" placeholder="例如：cdn.example.com，或 *.aliyuncs.com" value="${this.escapeHtml(Array.isArray(asyncTask.extra_allowed_hosts) ? asyncTask.extra_allowed_hosts.join(', ') : '')}">
                            <small style="color: #888; display: block; margin-top: 4px;">轮询地址与图片 CDN 不在 apiBase / 轮询基址之下时才需要填写；仅支持最左侧 *. 的域名通配，不匹配根域本身。</small>
                        </div>
                        <div class="form-group">
                            <label>
                                <input type="checkbox" id="${prefix}ExecInsecureHttp" ${asyncTask.allow_insecure_http === true ? 'checked' : ''} style="margin-right: 8px;">
                                允许 HTTP（非 TLS）轮询与图片下载
                            </label>
                            <small style="color: #888; display: block; margin-top: 4px;">仅限本机/受信内网的图片 Provider；云 Provider 不要开启，明文传输会泄露任务与图片地址。</small>
                        </div>
                    </div>
                </details>
            </div>
            ${this.modelStatusFieldHtml(prefix, model)}
            ${this.modelSelfCheckPanelHtml(prefix, model)}
        </div>
        <div id="${prefix}VideoFields" role="tabpanel" aria-label="视频模型字段"${viewVideo ? '' : ' hidden'}>
            ${this.videoModelFieldsHtml(prefix, m, { text, statusText, numText, headersText })}
        </div>
    `;
};

/**
 * 视频模型字段面板（VGI-01；添加/编辑共用）。
 *
 * <p>视频 API 只走异步（X-DashScope-Async: enable 必选），无同步/异步单选；
 * 结果提取由 VideoTaskEngine 固定为 $.output.video_url（阿里云百炼视频响应结构），
 * 不暴露输入框，保存时按固定值满足后端结构校验。输入 ID 前缀统一为
 * `${prefix}VExec*`，与 collectExecutionFields 的 idsSuffix 对应。</p>
 */
GLaDOSConsole.prototype.videoModelFieldsHtml = function (prefix, m, helpers) {
    const { text, statusText, numText, headersText } = helpers;
    const vcaps = Array.isArray(m.videoCapabilities) ? m.videoCapabilities : [];
    const vprotocol = m.videoProtocol || 'dashscope_video';
    const vExec = (m.videoExecution && m.videoExecution.async_task) || {};
    const vSubmit = vExec.submit || {};
    const vResponse = vExec.response || {};
    const vPoll = vExec.poll || {};
    const capCheckbox = (id, cap, label) => `
                <label style="margin-right:16px;font-weight:normal;">
                    <input type="checkbox" id="${prefix}${id}" ${vcaps.includes(cap) ? 'checked' : ''} style="margin-right:6px;">${label}
                </label>`;
    return `
            <div class="form-group" id="${prefix}VideoCapabilityGroup">
                <label>视频能力 *</label>
                ${capCheckbox('VCapT2V', 't2v', '文生视频')}
                ${capCheckbox('VCapI2V', 'i2v', '图生视频')}
                ${capCheckbox('VCapR2V', 'r2v', '参考生视频')}
                ${capCheckbox('VCapVideoEdit', 'video_edit', '视频编辑')}
                ${capCheckbox('VCapExtend', 'extend', '视频延长')}
            </div>
            <div class="form-group">
                <label for="${prefix}VideoProtocol">生视频协议 *</label>
                <select class="form-control" id="${prefix}VideoProtocol">
                    <option value="dashscope_video" ${vprotocol === 'dashscope_video' ? 'selected' : ''}>dashscope_video（阿里云百炼视频合成，wan3.0 / happyhorse / MiniMax）</option>
                </select>
                <small style="color: #888; display: block; margin-top: 4px;">首期仅支持 dashscope_video；请求体按模型名前缀分发（wan3.0-video* / happyhorse-*-t2v|-i2v|-r2v|-video-edit / MiniMax*），请让「实际模型名称」命中这些前缀。</small>
            </div>
            <div class="form-group">
                <label for="${prefix}CostPerSecond">每秒成本（元/秒，可选）</label>
                <input type="number" class="form-control" id="${prefix}CostPerSecond" min="0" step="0.0001"
                       value="${m.costPerSecond != null ? m.costPerSecond : ''}" placeholder="留空则生成后不展示成本；本地模型留空即为 0">
                <small style="color: #888; display: block; margin-top: 4px;">视频按秒计费，预估成本 = 秒单价 × 时长；用于成本护栏与确认弹窗。</small>
            </div>
            <div class="form-group">
                <label>视频执行方式</label>
                <input class="form-control" value="异步任务（视频 API 仅支持异步，不可更改）" readonly>
            </div>
            <details class="model-advanced-details" open>
                <summary>异步任务配置<span class="model-advanced-summary">（提交 / 轮询）</span></summary>
                <div class="model-advanced-body">
                    <div class="form-group">
                        <button type="button" class="btn btn-sm" id="${prefix}VPresetDashscope">填入阿里云百炼视频样例</button>
                        <small style="color: #888; display: block; margin-top: 4px;">预设只回填下面的表单字段（保存后仍是结构化配置）；提交路径相对提供商 apiBase，apiBase 请填到域名根（不含 /compatible-mode/v1）。</small>
                    </div>
                    <div class="form-group">
                        <label for="${prefix}VExecTaskProtocol">任务协议 *</label>
                        <input class="form-control" id="${prefix}VExecTaskProtocol" value="rest_json_task" readonly>
                        <small style="color: #888; display: block; margin-top: 4px;">首期仅支持 rest_json_task（JSON 提交 + JSON 轮询），不可修改。</small>
                    </div>
                    <div class="form-group">
                        <label for="${prefix}VExecSubmitPath">提交路径（submit.path）*</label>
                        <input class="form-control" id="${prefix}VExecSubmitPath" placeholder="例如：/api/v1/services/aigc/video-generation/video-synthesis" value="${this.escapeHtml(text(vSubmit.path))}">
                        <small style="color: #888; display: block; margin-top: 4px;">相对该提供商 apiBase 的路径，或完整 http(s) 地址；提交方法固定 POST。</small>
                    </div>
                    <div class="form-group">
                        <label for="${prefix}VExecAddHeaders">提交额外请求头（submit.add_headers，JSON 对象，可选）</label>
                        <input class="form-control" id="${prefix}VExecAddHeaders" placeholder='例如：{"X-DashScope-Async":"enable"}' value="${this.escapeHtml(headersText(vSubmit.add_headers))}">
                        <small style="color: #888; display: block; margin-top: 4px;">阿里云百炼视频异步必须填 {"X-DashScope-Async":"enable"}；仅作用于提交请求。</small>
                    </div>
                    <div class="form-group">
                        <label for="${prefix}VExecTaskIdPath">任务 ID 字段路径（response.task_id_path）*</label>
                        <input class="form-control" id="${prefix}VExecTaskIdPath" placeholder="例如：$.output.task_id" value="${this.escapeHtml(text(vResponse.task_id_path))}">
                        <small style="color: #888; display: block; margin-top: 4px;">在提交响应里取 task ID 的路径；取不到按提交失败处理。</small>
                    </div>
                    <div class="form-group">
                        <label for="${prefix}VExecPendingStatusPath">状态字段路径（response.pending_status_path）</label>
                        <input class="form-control" id="${prefix}VExecPendingStatusPath" placeholder="留空按 $.status" value="${this.escapeHtml(text(vResponse.pending_status_path))}">
                        <small style="color: #888; display: block; margin-top: 4px;">提交响应与轮询响应共用同一个状态字段路径；百炼填 $.output.task_status。</small>
                    </div>
                    <div class="form-group">
                        <label for="${prefix}VExecPollBaseUrl">轮询基址（poll.poll_base_url）</label>
                        <input class="form-control" id="${prefix}VExecPollBaseUrl" placeholder="留空跟随提供商 apiBase" value="${this.escapeHtml(text(vPoll.poll_base_url))}">
                        <small style="color: #888; display: block; margin-top: 4px;">轮询地址与提交地址不同源时才需要填写。</small>
                    </div>
                    <div class="form-group">
                        <label for="${prefix}VExecPathTemplate">轮询路径模板（poll.path_template）*</label>
                        <input class="form-control" id="${prefix}VExecPathTemplate" placeholder="例如：/api/v1/tasks/{task_id}" value="${this.escapeHtml(text(vPoll.path_template))}">
                        <small style="color: #888; display: block; margin-top: 4px;">占位符白名单：{task_id} / {poll_url} / {model} / {request_id}，其他占位符会被拒绝。</small>
                    </div>
                    <div class="form-group">
                        <label for="${prefix}VExecIntervalMs">轮询间隔（interval_ms，毫秒）*</label>
                        <input type="number" class="form-control" id="${prefix}VExecIntervalMs" min="200" max="30000" step="100" value="${this.escapeHtml(numText(vPoll.interval_ms, '3000'))}">
                        <small style="color: #888; display: block; margin-top: 4px;">200~30000；太密会被供应商限流。</small>
                    </div>
                    <div class="form-group">
                        <label for="${prefix}VExecTimeoutMs">总超时（timeout_ms，毫秒）*</label>
                        <input type="number" class="form-control" id="${prefix}VExecTimeoutMs" min="5000" max="600000" step="1000" value="${this.escapeHtml(numText(vPoll.timeout_ms, '600000'))}">
                        <small style="color: #888; display: block; margin-top: 4px;">5000~600000；视频生成较慢，建议贴近上限。</small>
                    </div>
                    <div class="form-group">
                        <label for="${prefix}VExecMaxAttempts">最大轮询次数（max_attempts）*</label>
                        <input type="number" class="form-control" id="${prefix}VExecMaxAttempts" min="1" max="1000" step="1" value="${this.escapeHtml(numText(vPoll.max_attempts, '200'))}">
                        <small style="color: #888; display: block; margin-top: 4px;">1~1000；与总超时同时生效，先到者为准。</small>
                    </div>
                    <div class="form-group">
                        <label for="${prefix}VExecPendingStatuses">处理中状态（pending_statuses）*</label>
                        <input class="form-control" id="${prefix}VExecPendingStatuses" placeholder="例如：PENDING, RUNNING" value="${this.escapeHtml(statusText(vPoll.pending_statuses))}">
                        <small style="color: #888; display: block; margin-top: 4px;">逗号分隔；未列出的状态按安全失败处理，必须显式声明。</small>
                    </div>
                    <div class="form-group">
                        <label for="${prefix}VExecSuccessStatuses">成功状态（success_statuses）*</label>
                        <input class="form-control" id="${prefix}VExecSuccessStatuses" placeholder="例如：SUCCEEDED" value="${this.escapeHtml(statusText(vPoll.success_statuses))}">
                        <small style="color: #888; display: block; margin-top: 4px;">逗号分隔；与处理中/失败集合不得重叠。</small>
                    </div>
                    <div class="form-group">
                        <label for="${prefix}VExecFailureStatuses">失败状态（failure_statuses）*</label>
                        <input class="form-control" id="${prefix}VExecFailureStatuses" placeholder="例如：FAILED, CANCELED" value="${this.escapeHtml(statusText(vPoll.failure_statuses))}">
                        <small style="color: #888; display: block; margin-top: 4px;">逗号分隔；与处理中/成功集合不得重叠。</small>
                    </div>
                    <div class="form-group">
                        <label for="${prefix}VExecExtraHosts">额外允许的主机（extra_allowed_hosts）</label>
                        <input class="form-control" id="${prefix}VExecExtraHosts" placeholder="例如：cdn.example.com，或 *.aliyuncs.com" value="${this.escapeHtml(Array.isArray(vExec.extra_allowed_hosts) ? vExec.extra_allowed_hosts.join(', ') : '')}">
                        <small style="color: #888; display: block; margin-top: 4px;">轮询地址与视频 CDN 不在 apiBase / 轮询基址之下时才需要填写；仅支持最左侧 *. 的域名通配，不匹配根域本身。</small>
                    </div>
                    <div class="form-group">
                        <label>
                            <input type="checkbox" id="${prefix}VExecInsecureHttp" ${vExec.allow_insecure_http === true ? 'checked' : ''} style="margin-right: 8px;">
                            允许 HTTP（非 TLS）轮询与视频下载
                        </label>
                        <small style="color: #888; display: block; margin-top: 4px;">仅限本机/受信内网的 Provider；云 Provider 不要开启，明文传输会泄露任务与视频地址。</small>
                    </div>
                    <div class="form-group">
                        <label>结果提取（result.images_path）</label>
                        <input class="form-control" value="$.output.video_url" readonly>
                        <small style="color: #888; display: block; margin-top: 4px;">视频结果由引擎固定从 $.output.video_url 提取并立即下载转存（链接有效期 24 小时），无需配置。</small>
                    </div>
                </div>
            </details>
    `;
};

/**
 * 绑定弹窗内部类型 Tab（弹窗打开后调用）。
 *
 * 类型（隐藏 input）与视图（Tab 面板）分离：切换 Tab 只改可见面板，
 * 已填草稿保留在 DOM 中不丢；类型仅在「文本↔生图↔视频」边界切换时改变，
 * 双能力（multimodal）由生图 Tab 的复选框决定，切 Tab 不降级、不丢生图字段。
 */
GLaDOSConsole.prototype.bindModelKindTabs = function (prefix) {
    const hidden = document.getElementById(prefix + 'ModelType');
    const tabText = document.getElementById(prefix + 'TabText');
    const tabImage = document.getElementById(prefix + 'TabImage');
    const tabVideo = document.getElementById(prefix + 'TabVideo');
    const textPanel = document.getElementById(prefix + 'TextFields');
    const imagePanel = document.getElementById(prefix + 'ImageFields');
    const videoPanel = document.getElementById(prefix + 'VideoFields');
    const dual = document.getElementById(prefix + 'DualText');
    const hint = document.getElementById(prefix + 'TextKindHint');
    if (!hidden || !tabText || !tabImage || !textPanel || !imagePanel) return;

    let view = videoPanel && !videoPanel.hidden ? 'video' : (!imagePanel.hidden ? 'image' : 'text');

    const sync = () => {
        const state = { text: !view, image: view === 'image', video: view === 'video' };
        tabText.classList.toggle('active', view === 'text');
        tabImage.classList.toggle('active', view === 'image');
        tabVideo.classList.toggle('active', view === 'video');
        tabText.setAttribute('aria-selected', String(view === 'text'));
        tabImage.setAttribute('aria-selected', String(view === 'image'));
        tabVideo.setAttribute('aria-selected', String(view === 'video'));
        tabText.tabIndex = view === 'text' ? 0 : -1;
        tabImage.tabIndex = view === 'image' ? 0 : -1;
        tabVideo.tabIndex = view === 'video' ? 0 : -1;
        textPanel.hidden = view !== 'text';
        imagePanel.hidden = view !== 'image';
        if (videoPanel) videoPanel.hidden = view !== 'video';
        if (hint) hint.hidden = hidden.value !== 'multimodal';
    };

    dual?.addEventListener('change', () => {
        if (dual.checked) {
            hidden.value = 'multimodal';
        } else if (hidden.value === 'multimodal') {
            hidden.value = 'image';
        }
        sync();
    });

    tabText.onclick = () => {
        // 生图/视频 → 文本侧：类型回到文本；双能力模型保持 multimodal，已填字段原样保留。
        if (hidden.value === 'image' || hidden.value === 'video') hidden.value = 'text';
        view = 'text';
        sync();
    };
    tabImage.onclick = () => {
        // 非生图侧 → 生图侧：类型变为生图；已填内容保留，切回即恢复。
        if (hidden.value === 'text') hidden.value = dual?.checked ? 'multimodal' : 'image';
        view = 'image';
        sync();
    };
    tabVideo.onclick = () => {
        // 非视频侧 → 视频侧：类型变为视频；其他面板已填内容保留，切回即恢复。
        if (hidden.value !== 'video') hidden.value = 'video';
        view = 'video';
        sync();
    };

    const tablist = tabText.parentElement;
    if (tablist && !tablist.dataset.kindTabKeysBound) {
        tablist.dataset.kindTabKeysBound = 'true';
        tablist.addEventListener('keydown', (event) => {
            const tabs = [tabText, tabImage, tabVideo].filter(Boolean);
            const index = tabs.indexOf(document.activeElement);
            if (index === -1) return;
            let next = null;
            if (event.key === 'ArrowRight' || event.key === 'ArrowDown') next = tabs[(index + 1) % tabs.length];
            else if (event.key === 'ArrowLeft' || event.key === 'ArrowUp') next = tabs[(index - 1 + tabs.length) % tabs.length];
            else if (event.key === 'Home') next = tabs[0];
            else if (event.key === 'End') next = tabs[tabs.length - 1];
            if (next) {
                event.preventDefault();
                next.click();
                next.focus();
            }
        });
    }
    sync();
};

/** 只在具备文本能力时提交 Token 价格，避免覆盖纯图像和视频模型的隐藏配置。 */
GLaDOSConsole.prototype.collectTokenCosts = function (prefix) {
    const type = document.getElementById(prefix + 'ModelType')?.value || 'text';
    if (type !== 'text' && type !== 'multimodal') return {};
    const inputs = ['InputCost', 'CachedInputCost', 'OutputCost'].map(suffix => document.getElementById(prefix + suffix));
    if (inputs.some(el => !el || el.value === '' || !Number.isFinite(Number(el.value)) || Number(el.value) < 0)) {
        this.showToast('Token 单价必须为非负数字', 'warning');
        return false;
    }
    return { inputCostPerMillion: Number(inputs[0].value), cachedInputCostPerMillion: Number(inputs[1].value), outputCostPerMillion: Number(inputs[2].value) };
};

/** 收集图像模型字段；校验失败返回 false。 */
GLaDOSConsole.prototype.collectImageModelFields = function (prefix) {
    const type = document.getElementById(prefix + 'ModelType')?.value || 'text';
    if (type === 'text') return { type };
    if (type === 'video') return this.collectVideoModelFields(prefix);
    const capabilities = [];
    if (document.getElementById(prefix + 'CapT2I')?.checked) capabilities.push('t2i');
    if (document.getElementById(prefix + 'CapI2I')?.checked) capabilities.push('i2i');
    const protocol = document.getElementById(prefix + 'ImageProtocol')?.value || '';
    if (capabilities.length === 0) {
        this.showToast('图像模型必须至少选择一项图像能力（文生图/图生图）', 'warning');
        return false;
    }
    if (!protocol || protocol === 'none') {
        this.showToast('图像模型必须选择生图协议', 'warning');
        return false;
    }
    const costRaw = document.getElementById(prefix + 'CostPerImage')?.value.trim();
    // 执行方式（同步/异步）与图像能力、协议同属一份图像配置：异步时结构校验在这里一次做完，
    // 避免"能力/协议都合法但异步字段半填"的请求打到服务端才被 400。
    const executionFields = this.collectExecutionFields(prefix, protocol, {
        idsSuffix: 'Exec',
        key: 'imageExecution',
        allowedProtocols: ['openai_images', 'dashscope_mm']
    });
    if (executionFields === false) return false;
    const data = { type, imageCapabilities: capabilities, imageProtocol: protocol, ...executionFields };
    if (costRaw !== '') {
        const cost = parseFloat(costRaw);
        if (isNaN(cost) || cost < 0 || cost > 1000) {
            this.showToast('单张成本必须是 0~1000 之间的数字', 'warning');
            return false;
        }
        data.costPerImage = cost;
    }
    const governance = this.collectModelGovernanceFields(prefix);
    if (governance === false) return false;
    return { ...data, ...governance };
};

/**
 * 收集生命周期状态与参数声明（Phase 4）。
 *
 * <p>状态只在<b>用户真的改过</b>时才发送：旧前端（与本弹窗的未改动路径）不传 status，
 * 服务端就按缺省 enabled 生效——把下拉框里的当前值原样回传，等于替用户做了一次
 * "显式声明"，会把"改一句描述"变成需要自检凭据的操作。同理，未勾强制启用时不发 force。</p>
 */
GLaDOSConsole.prototype.collectModelGovernanceFields = function (prefix) {
    const data = {};
    const select = document.getElementById(prefix + 'ModelStatus');
    if (select && select.value !== select.dataset.initialStatus) {
        data.status = select.value;
    }
    if (document.getElementById(prefix + 'ForceEnable')?.checked) {
        data.force = true;
    }
    const mode = document.getElementById(prefix + 'SchemaMode')?.value || '';
    if (mode === 'clear') {
        // 显式 null = 清除声明、回到派生；后端据此与"未提供"区分开
        data.imageParameterSchema = null;
    } else if (mode === 'explicit') {
        const raw = document.getElementById(prefix + 'SchemaJson')?.value.trim() || '';
        try {
            const parsed = JSON.parse(raw);
            if (!parsed || typeof parsed !== 'object' || Array.isArray(parsed)) {
                this.showToast('参数声明必须是一个 JSON 对象', 'warning');
                return false;
            }
            data.imageParameterSchema = parsed;
        } catch (error) {
            this.showToast('参数声明不是合法 JSON：' + (error.message || '解析失败'), 'warning', 6000);
            return false;
        }
    }
    return data;
};

/**
 * 视频能力校验失败时的定位：切到「视频模型」页签 → 滚动到能力一栏 → 短暂高亮。
 *
 * <p>勾选状态在 DOM 里是唯一事实来源；"我明明勾了"这类反馈只能靠让用户
 * 直接看到那五个复选框来核实——否则 toast 说没勾、用户说勾了，双方都无法确认。
 * 用 Tab 的 click 而不是直接翻 hidden/panel：页签的显隐与类型值由同一份
 * 绑定维护，绕过它会造成类型与可见面板不一致。</p>
 */
GLaDOSConsole.prototype.locateVideoCapabilities = function (prefix) {
    const tabVideo = document.getElementById(prefix + 'TabVideo');
    const group = document.getElementById(prefix + 'VideoCapabilityGroup');
    if (!group) return;
    if (tabVideo && !tabVideo.classList.contains('active')) tabVideo.click();
    group.scrollIntoView({ block: 'center' });
    group.classList.add('deep-link-highlight');
    window.setTimeout(() => group.classList.remove('deep-link-highlight'), 1900);
    const first = document.getElementById(prefix + 'VCapT2V');
    if (first && typeof first.focus === 'function') first.focus({ preventScroll: true });
};

/**
 * 收集视频模型字段（VGI-01）。
 *
 * <p>视频 API 只走异步：执行配置必填且恒为 async；结果提取由 VideoTaskEngine
 * 固定为 $.output.video_url，表单不暴露该字段，提交时按固定值满足后端结构校验。</p>
 */
GLaDOSConsole.prototype.collectVideoModelFields = function (prefix) {
    const capabilities = [];
    if (document.getElementById(prefix + 'VCapT2V')?.checked) capabilities.push('t2v');
    if (document.getElementById(prefix + 'VCapI2V')?.checked) capabilities.push('i2v');
    if (document.getElementById(prefix + 'VCapR2V')?.checked) capabilities.push('r2v');
    if (document.getElementById(prefix + 'VCapVideoEdit')?.checked) capabilities.push('video_edit');
    if (document.getElementById(prefix + 'VCapExtend')?.checked) capabilities.push('extend');
    if (capabilities.length === 0) {
        // 先把「视频能力」一栏摆到用户眼前再报错：勾选状态读的是这里，肉眼核对最快。
        this.locateVideoCapabilities(prefix);
        this.showToast('视频模型必须至少选择一项视频能力（t2v / i2v / r2v / video_edit / extend）；'
            + '已定位到「视频模型」页签的视频能力一栏，请勾选后重试', 'warning', 6000);
        return false;
    }
    const protocol = document.getElementById(prefix + 'VideoProtocol')?.value || '';
    if (!protocol || protocol === 'none') {
        this.showToast('视频模型必须选择生视频协议', 'warning');
        return false;
    }
    const executionFields = this.collectExecutionFields(prefix, protocol, {
        idsSuffix: 'VExec',
        key: 'videoExecution',
        allowedProtocols: ['dashscope_video'],
        alwaysAsync: true,
        fixedResult: { images_path: '$.output.video_url' }
    });
    if (executionFields === false) return false;
    const data = { type: 'video', videoCapabilities: capabilities, videoProtocol: protocol, ...executionFields };
    const costRaw = document.getElementById(prefix + 'CostPerSecond')?.value.trim();
    if (costRaw !== '') {
        const cost = parseFloat(costRaw);
        if (isNaN(cost) || cost < 0 || cost > 1000) {
            this.showToast('每秒成本必须是 0~1000 之间的数字', 'warning');
            return false;
        }
        data.costPerSecond = cost;
    }
    return data;
};

/**
 * 模型保存失败时的如实提示（OPT-IMG-001 边界 5）：
 * 409/403/401 明确"未保存"；5xx 与网络异常只能说"结果未知"，
 * 让用户刷新确认，而不是笼统报失败。弹窗保持打开（草稿不丢）。
 */
GLaDOSConsole.prototype.reportModelSaveFailure = async function (response, fallbackLabel) {
    let detail = '';
    try {
        const result = await response.json();
        detail = result.error || result.message || '';
    } catch (_) { /* 非 JSON 错误体：只按状态码提示 */ }
    const suffix = detail ? '：' + detail : '';
    if (response.status === 409) {
        this.showToast('模型名称已存在，未保存' + suffix, 'error');
    } else if (response.status === 403) {
        this.showToast('没有权限，未保存' + suffix, 'error');
    } else if (response.status === 401) {
        this.showToast('登录已失效，未保存' + suffix, 'error');
    } else if (response.status >= 500) {
        this.showToast(`保存结果未知：服务端错误（HTTP ${response.status}），请刷新模型列表确认是否已保存`, 'error');
    } else {
        this.showToast(fallbackLabel + '：' + (detail || `HTTP ${response.status}`), 'error');
    }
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

        const options = authorizedProviders.map(p => {
            const display = (p.displayName && p.displayName.trim()) ? p.displayName.trim() : this.capitalize(p.name);
            // 提供商名来自服务端配置，属性值上下文同样必须转义：
            // 名字里含引号会截断 value 属性并注入额外属性。
            return `<option value="${this.escapeHtml(p.name)}">${this.escapeHtml(display)}</option>`;
        }).join('');

        select.innerHTML = '<option value="">选择提供商</option>' + options;

        // 子代理组使用同一份已授权提供商列表，首项语义是"跟随主对话模型"
        const subagentProviderSelect = document.getElementById('subagentProviderSelect');
        if (subagentProviderSelect) {
            subagentProviderSelect.innerHTML = '<option value="">与主模型相同</option>' + options;
        }
};

/**
 * 仅生图模型（`type=image`）不能作为对话模型（需求 FR-02 / §9.1）。
 *
 * <p>后端启动期校验与运行期选择都会拒绝这类模型，前端下拉必须提前过滤，
 * 否则用户选到只会在发送时拿到 400。`type=multimodal` 仍可选——它只是模态声明。</p>
 */
GLaDOSConsole.prototype.isChatCapableModel = function (model) {
    return !model || model.type !== 'image';
};

/**
 * 已保存的对话模型是仅生图模型时的可读提示选项（异常配置，不静默显示）。
 *
 * <p>不把它伪装成可选模型：追加一条 disabled 选项说明原因，让用户看到"当前配置指向
 * 一个不能用于对话的模型"，而不是下拉框莫名其妙变空。</p>
 */
GLaDOSConsole.prototype.imageOnlyModelOption = function (modelName) {
    return '<option value="' + this.escapeHtml(modelName) + '" selected disabled>'
        + this.escapeHtml(modelName) + '（仅生图模型，不能用于对话）</option>';
};

GLaDOSConsole.prototype.updateModelSelect = function (providerName) {
        var select = document.getElementById('modelSelect');
        var visionSelect = document.getElementById('visionModelSelect');

        if (!providerName) {
            select.innerHTML = '<option value="">选择模型</option>';
            if (visionSelect) visionSelect.innerHTML = '<option value="">不启用识图</option>';
            return;
        }

        // FR-02：仅生图模型不进对话模型下拉；multimodal 保留。
        var providerModels = (this.models || []).filter(function(m) {
            return m.provider === providerName && app.isChatCapableModel(m);
        });

        select.innerHTML = '<option value="">选择模型</option>' +
            providerModels.map(function(m) {
                var displayName = app.formatModelName(m.name);
                var description = m.description || '';
                var titleAttr = description ? ' title="' + app.escapeHtml(description) + '"' : '';
                return '<option value="' + m.name + '"' + titleAttr + '>' + displayName + '</option>';
            }).join('');

        // 当前激活模型是仅生图模型（异常配置）：显式标注而不是静默回落到空值
        var activeName = app.currentActiveModel || '';
        if (activeName && !providerModels.some(function(m) { return m.name === activeName; })) {
            var activeInfo = (app.models || []).find(function(m) { return m.name === activeName; });
            if (activeInfo && !app.isChatCapableModel(activeInfo)) {
                select.innerHTML += app.imageOnlyModelOption(activeName);
            }
        }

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
        this.updateReasoningControls(false);
};

/**
 * 子代理模型按"提供商 → 模型"两级联动填充，与主对话组的结构保持一致。
 * 未选提供商时模型下拉禁用并显示"与主模型相同"（持久化值仍为空模型名）。
 */
GLaDOSConsole.prototype.updateSubagentModelSelect = function (providerName) {
        var select = document.getElementById('subagentModelSelect');
        if (!select) return;

        if (!providerName) {
            select.innerHTML = '<option value="">与主模型相同</option>';
            select.disabled = true;
            select.value = '';
            return;
        }

        select.disabled = false;
        // FR-02：子代理模型同样是对话模型，仅生图模型不能出现在这里。
        var providerModels = (this.models || []).filter(function(m) {
            return m.provider === providerName && app.isChatCapableModel(m);
        });
        select.innerHTML = '<option value="">选择模型</option>' +
            providerModels.map(function(m) {
                var displayName = app.formatModelName(m.name);
                if (m.authorized === false) displayName += '（未配置凭据）';
                var description = m.description || '';
                var titleAttr = description ? ' title="' + app.escapeHtml(description) + '"' : '';
                return '<option value="' + app.escapeHtml(m.name) + '"' + titleAttr
                    + (m.authorized === false ? ' disabled' : '') + '>' + app.escapeHtml(displayName) + '</option>';
            }).join('');
        // 已保存的子代理模型是仅生图模型（异常配置）：标注原因，不静默变空
        var savedSubagent = app._savedSubagentModel || '';
        if (savedSubagent && !providerModels.some(function(m) { return m.name === savedSubagent; })) {
            var savedInfo = (app.models || []).find(function(m) { return m.name === savedSubagent; });
            if (savedInfo && !app.isChatCapableModel(savedInfo)) {
                select.innerHTML += app.imageOnlyModelOption(savedSubagent);
            }
        }
};

GLaDOSConsole.prototype.findReasoningModel = function (modelName) {
        return (this.models || []).find(model => model.name === modelName) || null;
};

/**
 * 解析"关闭思考时发送的值"输入。
 *
 * 返回 undefined 表示该字段未填写（沿用协议默认关闭值）；返回 '' 表示用户填了「-」，
 * 即该模型不可关闭（固定思考），后端会省略参数并由页面如实说明。
 * 返回 null 表示格式非法，调用方应中止提交。
 */
GLaDOSConsole.prototype.parseThinkingDisableValueInput = function (raw) {
    const value = String(raw || '').trim();
    if (!value) return undefined;
    if (value === '-' || value === '不可关闭') return '';
    return /^[a-zA-Z0-9][a-zA-Z0-9_-]{0,31}$/.test(value) ? value.toLowerCase() : null;
};

GLaDOSConsole.prototype.reasoningLevelsForModel = function (modelName) {        const model = this.findReasoningModel(modelName);
        if (!model || model.supportsThinking !== true || !model.thinkingProtocol || model.thinkingProtocol === 'none') {
            return [];
        }
        if (Array.isArray(model.thinkingLevels) && model.thinkingLevels.length > 0) {
            return model.thinkingLevels.slice();
        }
        return model.thinkingProtocol === 'reasoning_effort' ? ['low', 'medium', 'high'] : ['default'];
};

GLaDOSConsole.prototype.populateReasoningLevelSelect = function (select, modelName, preferred) {
        if (!select) return [];
        const levels = this.reasoningLevelsForModel(modelName);
        const model = this.findReasoningModel(modelName);
        select.innerHTML = levels.length
            ? levels.map(level => `<option value="${this.escapeHtml(level)}">${this.escapeHtml(level)}</option>`).join('')
            : '<option value="">当前模型不支持思考</option>';
        select.disabled = levels.length === 0;
        if (levels.length) {
            const selected = levels.includes(preferred) ? preferred
                : (model && levels.includes(model.thinkingDefaultLevel) ? model.thinkingDefaultLevel : levels[0]);
            select.value = selected;
        } else {
            select.value = '';
        }
        return levels;
};

GLaDOSConsole.prototype.updateReasoningControls = function (initial) {
        const mainModel = document.getElementById('modelSelect')?.value || this.currentActiveModel || '';
        const mainToggle = document.getElementById('cfgThinkingEnabled');
        const mainLevel = document.getElementById('cfgThinkingLevel');
        if (mainLevel) {
            if (initial && mainToggle) mainToggle.checked = this._savedThinkingEnabled === true;
            const preferred = initial ? (this._savedThinkingLevel || mainLevel.value) : mainLevel.value;
            const levels = this.populateReasoningLevelSelect(mainLevel, mainModel, preferred);
            if (mainToggle) {
                // 已处于开启状态时，即使能力信息暂时缺失也必须允许用户关闭。
                mainToggle.disabled = levels.length === 0 && !mainToggle.checked;
                mainToggle.title = levels.length ? '' : '当前模型未声明可用的思考协议或档位';
            }
            // 思考关闭时强度不可调：明确禁用，避免"看似可调实则不生效"
            mainLevel.disabled = levels.length === 0 || (mainToggle ? !mainToggle.checked : false);
            mainLevel.title = !mainLevel.disabled ? ''
                : (levels.length ? '开启思考后可选择思考强度' : '当前模型未声明可用的思考协议或档位');
        }

        const subagentToggle = document.getElementById('cfgSubagentThinkingEnabled');
        const subagentLevel = document.getElementById('cfgSubagentThinkingLevel');
        if (subagentLevel || subagentToggle) {
            const subagentSelect = document.getElementById('subagentModelSelect');
            const subagentModel = subagentSelect?.value || mainModel;
            const preferred = initial ? (this._savedSubagentThinkingLevel || subagentLevel?.value || '')
                : (subagentLevel?.value || '');
            const levels = this.populateReasoningLevelSelect(subagentLevel, subagentModel, preferred);
            if (subagentToggle) {
                if (initial) {
                    subagentToggle.checked = this._savedSubagentThinkingEnabled === true
                        || this._savedSubagentThinkingEnabledEffective === true;
                }
                // 当前已经开启但模型能力列表未命中时，仍需能点击关闭并保存显式 false。
                subagentToggle.disabled = levels.length === 0 && !subagentToggle.checked;
                subagentToggle.title = levels.length ? '' : '当前子代理模型未声明可用的思考协议或档位';
            }
            if (subagentLevel) {
                subagentLevel.disabled = levels.length === 0 || (subagentToggle ? !subagentToggle.checked : false);
                subagentLevel.title = !subagentLevel.disabled ? ''
                    : (levels.length ? '开启思考后可选择思考强度' : '当前子代理模型未声明可用的思考协议或档位');
            }
        }
};
GLaDOSConsole.prototype.formatModelName = function (name) {
        // 将模型名格式化为更可读的形式
        return name.split('-').map(part => 
            part.charAt(0).toUpperCase() + part.slice(1)
        ).join(' ');
};

GLaDOSConsole.prototype.parseThinkingLevelsInput = function (value) {
        const raw = String(value || '').split(',').map(item => item.trim()).filter(Boolean);
        const levels = [];
        for (const item of raw) {
            const level = item.toLowerCase().replace(/\s+/g, '_');
            if (!/^[a-z0-9][a-z0-9_-]{0,31}$/.test(level)) {
                this.showToast('思考档位只能包含字母、数字、下划线或连字符', 'warning');
                return null;
            }
            if (!levels.includes(level)) levels.push(level);
        }
        return levels;
};

/**
 * 流式恢复字段的默认值与取值范围（与后端 ProvidersHandler/ProvidersConfig 一致）。
 *
 * <p>前端先做一次范围校验，是为了让用户在弹窗里就得到可读的提示；
 * 真正的权威校验仍在后端（非法值返回 400 中文错误）。</p>
 */
GLaDOSConsole.STREAM_RECOVERY_FIELDS = [
    { key: 'streamMaxRetries', label: '最大重试次数', type: 'number', min: 0, max: 5, step: 1,
        hint: '0~5，默认 5。仅首输出前自动重试，已输出内容不会被重放。' },
    { key: 'networkMaxRetries', label: '网络错误独立重试次数', type: 'number', min: 0, max: 20, step: 1,
        hint: '默认 5，不消耗业务重试次数；受恢复总时限约束。' },
    { key: 'networkRetryBaseDelayMs', label: '网络退避基准（毫秒）', type: 'number', min: 100, max: 60000, step: 100,
        hint: '默认 5000，逐次翻倍。' },
    { key: 'networkRetryMaxDelayMs', label: '网络退避上限（毫秒）', type: 'number', min: 500, max: 60000, step: 100,
        hint: '默认 60000，等待期间可停止。' },
    { key: 'streamRetryBaseDelayMs', label: '退避基准（毫秒）', type: 'number', min: 100, max: 10000, step: 100,
        hint: '100~10000，默认 500。每次重试的等待时间按指数退避增长。' },
    { key: 'streamRetryMaxDelayMs', label: '退避上限（毫秒）', type: 'number', min: 500, max: 30000, step: 100,
        hint: '500~30000，默认 10000。退避等待不会超过这个上限。' },
    { key: 'streamRecoveryMaxDurationMs', label: '恢复总时限（毫秒）', type: 'number', min: 1000, max: 300000, step: 1000,
        hint: '1000~300000，默认 60000。超过总时限后不再自动重试，直接暴露失败。' },
    { key: 'streamIdleTimeoutMs', label: '空闲超时（毫秒）', type: 'number', min: 1000, max: 3600000, step: 1000,
        hint: '1000~3600000，默认 300000。超过这段时间没有任何新数据即判定连接已断。' },
    { key: 'continuationMaxAttempts', label: '续写次数上限', type: 'number', min: 0, max: 2, step: 1,
        hint: '0~2，默认 1。限制同一条部分回复可以被继续生成的次数，避免无限续写。' }
];

GLaDOSConsole.prototype.streamRecoveryDefaults = function () {
    return {
        streamRecoveryMode: 'safe',
        streamMaxRetries: 5,
        networkMaxRetries: 5,
        networkRetryBaseDelayMs: 5000,
        networkRetryMaxDelayMs: 60000,
        streamRetryBaseDelayMs: 500,
        streamRetryMaxDelayMs: 10000,
        streamRetryJitter: true,
        streamRecoveryMaxDurationMs: 60000,
        streamTransport: 'auto',
        streamIdleTimeoutMs: 300000,
        allowTextContinuation: false,
        continuationMaxAttempts: 1
    };
};

/** 流式恢复字段在弹窗里的 DOM id（构建与读取共用，避免两处拼写漂移）。 */
GLaDOSConsole.prototype.streamRecoveryFieldId = function (key) {
    const name = String(key || '');
    return 'modal' + name.charAt(0).toUpperCase() + name.slice(1);
};

/** 只读统计摘要："重试 3 次 / 成功 2 / 中断 1"（后端 streamStats 可能缺省）。 */
GLaDOSConsole.prototype.formatStreamRecoveryStats = function (stats) {
    if (!stats || typeof stats !== 'object') return '';
    const sum = (prefix) => Object.keys(stats).reduce((acc, key) => {
        if (key !== prefix && !key.startsWith(prefix + '{')) return acc;
        return acc + (Number(stats[key]) || 0);
    }, 0);
    const retries = sum('llm_stream_retry_total');
    const success = sum('llm_stream_retry_success_total');
    const interrupted = sum('llm_stream_partial_interrupted_total');
    const exhausted = sum('llm_stream_retry_exhausted_total');
    const toolAmbiguous = sum('llm_stream_tool_ambiguous_total');
    const fallback = sum('llm_stream_transport_fallback_total');
    if (retries + success + interrupted + exhausted + toolAmbiguous + fallback === 0) return '';
    const parts = ['重试 ' + retries + ' 次', '成功 ' + success, '中断 ' + interrupted];
    if (exhausted > 0) parts.push('重试耗尽 ' + exhausted);
    if (toolAmbiguous > 0) parts.push('工具不确定 ' + toolAmbiguous);
    if (fallback > 0) parts.push('传输回退 ' + fallback);
    return '流式恢复统计：' + parts.join(' / ');
};

/**
 * 构建提供商弹窗里的「流式恢复」折叠区（需求 §11.1，复用 model-advanced-details 样式）。
 *
 * @param {object} provider 已有提供商配置；新增时为 undefined，按默认值回填
 */
GLaDOSConsole.prototype.buildStreamRecoverySectionHtml = function (provider) {
    const defaults = this.streamRecoveryDefaults();
    const source = provider || {};
    const value = (key) => (source[key] === undefined || source[key] === null ? defaults[key] : source[key]);
    const escape = (text) => this.escapeHtml(String(text));

    const modeOptions = [
        ['disabled', 'disabled（不自动重试）'],
        ['safe', 'safe（仅首输出前自动重试）'],
        ['continuation', 'continuation（允许续写）']
    ].map(([key, label]) => '<option value="' + key + '"'
        + (value('streamRecoveryMode') === key ? ' selected' : '') + '>' + escape(label) + '</option>').join('');

    const transportOptions = [
        ['auto', 'auto（自动选择，失败时回退）'],
        ['http1', 'http1（强制 HTTP/1.1）'],
        ['http2', 'http2（强制 HTTP/2）']
    ].map(([key, label]) => '<option value="' + key + '"'
        + (value('streamTransport') === key ? ' selected' : '') + '>' + escape(label) + '</option>').join('');

    let html = '<details class="model-advanced-details provider-stream-recovery">'
        + '<summary>流式恢复 <span class="model-advanced-summary">断连重试与续写</span></summary>'
        + '<div class="model-advanced-body">'
        + '<div class="form-group">'
        + '<label for="modalStreamRecoveryMode">恢复模式</label>'
        + '<select class="form-control" id="modalStreamRecoveryMode">' + modeOptions + '</select>'
        + '<small>safe 仅首输出前自动重试，已输出内容不会被重放；disabled 完全关闭自动恢复；continuation 额外允许中断后手动续写。</small>'
        + '</div>';

    for (const field of GLaDOSConsole.STREAM_RECOVERY_FIELDS) {
        const fieldId = this.streamRecoveryFieldId(field.key);
        html += '<div class="form-group">'
            + '<label for="' + fieldId + '">' + escape(field.label) + '</label>'
            + '<input class="form-control" type="number" id="' + fieldId + '"'
            + ' min="' + field.min + '" max="' + field.max + '" step="' + field.step + '"'
            + ' value="' + escape(value(field.key)) + '">'
            + '<small>' + escape(field.hint) + '</small>'
            + '</div>';
    }

    html += '<div class="form-group">'
        + '<label for="modalStreamRetryJitter">重试抖动</label>'
        + '<label class="toggle-label model-toggle-label provider-stream-toggle">'
        + '<span class="environment-setting-copy"><span>在退避等待上加入随机抖动，避免多会话同时重试造成尖峰。</span></span>'
        + '<input type="checkbox" class="bool-toggle" id="modalStreamRetryJitter"'
        + (value('streamRetryJitter') ? ' checked' : '') + '><span class="toggle-slider"></span></label>'
        + '</div>';

    html += '<div class="form-group">'
        + '<label for="modalStreamTransport">传输方式</label>'
        + '<select class="form-control" id="modalStreamTransport">' + transportOptions + '</select>'
        + '<small>auto 下本地 HTTP/2 失败会尝试一次 HTTP/1.1 回退；强制指定后不再回退。</small>'
        + '</div>';

    html += '<div class="form-group">'
        + '<label for="modalStreamAllowTextContinuation">允许纯文本自动续写</label>'
        + '<label class="toggle-label model-toggle-label provider-stream-toggle">'
        + '<span class="environment-setting-copy"><span>开启后断流会自动接着写，可能重复或改变结论，默认关闭。</span></span>'
        + '<input type="checkbox" class="bool-toggle" id="modalStreamAllowTextContinuation"'
        + (value('allowTextContinuation') ? ' checked' : '') + '><span class="toggle-slider"></span></label>'
        + '</div>';

    const statsText = this.formatStreamRecoveryStats(source.streamStats);
    if (statsText) {
        html += '<div class="provider-stream-stats" role="status" aria-live="polite">'
            + escape(statsText) + '</div>';
    }

    html += '</div></details>';
    return html;
};

/**
 * 读取并校验「流式恢复」折叠区的取值。
 *
 * @returns {{ok: boolean, values?: object, error?: string}}
 */
GLaDOSConsole.prototype.readStreamRecoverySection = function () {
    const readNumber = (id, field) => {
        const el = document.getElementById(id);
        if (!el) return null;
        const raw = String(el.value === undefined || el.value === null ? '' : el.value).trim();
        const parsed = Number(raw);
        if (raw === '' || !Number.isFinite(parsed)) {
            return { error: field.key + ' 必须是数字，当前：' + (raw === '' ? '空' : raw) };
        }
        if (parsed < field.min || parsed > field.max) {
            return { error: field.key + ' 必须在 ' + field.min + '~' + field.max + ' 之间，当前：' + parsed };
        }
        return { value: Math.round(parsed) };
    };

    const values = {};
    for (const field of GLaDOSConsole.STREAM_RECOVERY_FIELDS) {
        const id = this.streamRecoveryFieldId(field.key);
        const result = readNumber(id, field);
        if (result.error) return { ok: false, error: result.error };
        values[field.key] = result.value;
    }

    const modeEl = document.getElementById('modalStreamRecoveryMode');
    const mode = modeEl ? String(modeEl.value) : '';
    if (!['disabled', 'safe', 'continuation'].includes(mode)) {
        return { ok: false, error: '未知的 streamRecoveryMode：' + (mode || '空') };
    }
    values.streamRecoveryMode = mode;

    const transportEl = document.getElementById('modalStreamTransport');
    const transport = transportEl ? String(transportEl.value) : '';
    if (!['auto', 'http1', 'http2'].includes(transport)) {
        return { ok: false, error: '未知的 streamTransport：' + (transport || '空') };
    }
    values.streamTransport = transport;

    const jitterEl = document.getElementById('modalStreamRetryJitter');
    values.streamRetryJitter = Boolean(jitterEl && jitterEl.checked);
    const continuationEl = document.getElementById('modalStreamAllowTextContinuation');
    values.allowTextContinuation = Boolean(continuationEl && continuationEl.checked);

    return { ok: true, values };
};

/**
 * 校验失败时的统一提示：明确指出字段与取值范围，避免用户只看到"保存失败"。
 */
GLaDOSConsole.prototype.reportStreamRecoveryError = function (error) {
    const text = String(error || '流式恢复设置有误');
    this.showToast(text, 'error');
};

GLaDOSConsole.prototype.editProvider = function (providerName) {
        const provider = this.providers?.find(p => p.name === providerName) || {};
        const currentDisplayName = provider.displayName || '';

        this.showModal(`编辑 ${this.capitalize(providerName)}`, `
            <div class="form-group">
                <label>显示名称</label>
                <input class="form-control" id="modalDisplayName" type="text" placeholder="输入中文显示名（可选），例如：我的服务商" value="${this.escapeHtml(currentDisplayName)}">
                <small style="color: #888; display: block; margin-top: 4px;">仅用于前端展示，不影响内部标识</small>
            </div>
            <div class="form-group">
                <label>API 密钥</label>
                <input class="form-control" id="modalApiKey" type="password" placeholder="请输入 API 密钥" value="">
                <small style="color: #888; display: block; margin-top: 4px;">留空表示不修改，输入新值以更新</small>
            </div>
            <div class="form-group">
                <label>API 基础 URL（可选）</label>
                <input class="form-control" id="modalApiBase" placeholder="留空使用默认值" value="${this.escapeHtml(provider.apiBase || '')}">
            </div>
        ` + this.buildStreamRecoverySectionHtml(provider), async () => {
            const data = {};
            const apiKey = document.getElementById('modalApiKey').value.trim();
            const apiBase = document.getElementById('modalApiBase').value.trim();
            const displayName = document.getElementById('modalDisplayName').value.trim();

            // 流式恢复：前端先按后端同一套取值范围校验，非法值直接拦在弹窗里，
            // 不发出注定 400 的请求（后端仍会独立校验一次）。
            const recovery = this.readStreamRecoverySection();
            if (!recovery.ok) {
                this.reportStreamRecoveryError(recovery.error);
                return false;
            }
            Object.assign(data, recovery.values);

            // 只有当用户输入了新的 API Key 时才发送
            if (apiKey && apiKey.length > 0) {
                data.apiKey = apiKey;
            }

            // apiBase 总是发送（可以是空字符串）
            data.apiBase = apiBase;

            // displayName 总是发送
            data.displayName = displayName;
            
            const response = await this.authFetch(`/api/providers/${encodeURIComponent(providerName)}`, {
                method: 'PUT',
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
            // 预置模板是前端常量，但同一段代码将来若改为服务端下发就会变成注入点，
            // 这里保持与其它出口一致的转义约定。
            return `<option value="${this.escapeHtml(p.name)}" data-apibase="${this.escapeHtml(p.apiBase)}" data-displayname="${this.escapeHtml(displayLabel)}">${this.escapeHtml(p.label)}</option>`;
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
                <input class="form-control" id="modalProviderDisplayName" type="text" placeholder="输入中文显示名（可选），例如：我的服务商">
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
        ` + this.buildStreamRecoverySectionHtml(null), async () => {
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

            // 新增提供商同样接收流式恢复字段：非法值拦在弹窗里，不发注定 400 的请求。
            const recovery = this.readStreamRecoverySection();
            if (!recovery.ok) {
                this.reportStreamRecoveryError(recovery.error);
                return false;
            }
            Object.assign(data, recovery.values);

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
                const associated = Array.isArray(result.associatedModels) ? result.associatedModels : [];
                const detail = associated.length ? `（仍被使用：${associated.join('、')}）` : '';
                this.showToast('删除失败：' + (result.error || '未知错误') + detail, 'error');
            }
        }, '删除', '取消');
    };

GLaDOSConsole.prototype.loadCurrentModel = async function () {
        try {
            const response = await this.guardedRequest('models:active', '/api/config/model');
            if (!response) return;
            if (!response.ok) {
                this.modelSetupState = Object.assign({}, this.modelSetupState, { active: this.getHttpState(response) });
                this.renderModelSetupSummary();
                throw new Error(await this.getResponseErrorMessage(response, '当前模型加载失败'));
            }
            const data = await response.json();
            const model = data.model || '';
            const provider = data.provider || '';
            
            // 保存当前激活的模型，用于表格渲染
            this.currentActiveModel = model;
            this.modelSetupState = Object.assign({}, this.modelSetupState, {
                active: model ? 'active' : 'inactive',
                activeLabel: model ? (provider ? provider + ' / ' + model : model) : ''
            });
            this.renderModelSetupSummary();

            document.getElementById('providerSelect').value = provider;
            // 先保存识图模型值（updateModelSelect 中需要用到）
            this._savedVisionModel = data.visionModel || "";
            this._savedSubagentModel = data.subagentModel || "";
            this._savedThinkingEnabled = data.thinkingEnabled === true;
            this._savedThinkingLevel = data.thinkingLevel || '';
            this._savedSubagentThinkingEnabled = data.subagentThinkingEnabled === true;
            this._savedSubagentThinkingEnabledEffective = data.subagentThinkingEnabledEffective === true;
            this._savedSubagentThinkingLevel = data.subagentThinkingLevelEffective || data.subagentThinkingLevel || '';
            this._thinkingTouched = false;
            this._subagentThinkingTouched = false;
            // 更新 Model 下拉框选项
            this.updateModelSelect(provider);
            // 再设置当前值
            document.getElementById('modelSelect').value = model;
            // 子代理按"提供商 → 模型"恢复：持久化的只有模型名，提供商由模型列表反查
            var subagentSelect = document.getElementById('subagentModelSelect');
            var subagentProviderSelect = document.getElementById('subagentProviderSelect');
            var savedSubagentModel = this._savedSubagentModel || '';
            var savedSubagentProvider = '';
            if (savedSubagentModel) {
                var savedSubagentInfo = (this.models || []).find(function (m) { return m.name === savedSubagentModel; });
                savedSubagentProvider = savedSubagentInfo ? (savedSubagentInfo.provider || '') : '';
            }
            if (subagentProviderSelect) {
                // 已存模型属于未授权提供商时补一个选项，避免旧配置被显示成"与主模型相同"
                var hasProviderOption = Array.from(subagentProviderSelect.options)
                    .some(function (o) { return o.value === savedSubagentProvider; });
                if (savedSubagentProvider && !hasProviderOption) {
                    var providerInfo = (this.providers || []).find(function (p) { return p.name === savedSubagentProvider; });
                    var providerDisplay = providerInfo && providerInfo.displayName && providerInfo.displayName.trim()
                        ? providerInfo.displayName.trim() : this.capitalize(savedSubagentProvider);
                    var extraOption = document.createElement('option');
                    extraOption.value = savedSubagentProvider;
                    extraOption.textContent = providerDisplay + '（未配置凭据）';
                    subagentProviderSelect.appendChild(extraOption);
                }
                subagentProviderSelect.value = savedSubagentProvider;
            }
            this.updateSubagentModelSelect(savedSubagentProvider);
            if (subagentSelect && savedSubagentModel) subagentSelect.value = savedSubagentModel;
            // 主模型为多模态时，识图模型自动禁用
            this._checkVisionModelConflict(model);
            this.updateReasoningControls(true);

            // 更新激活状态徽章
            if (provider && model) {
                document.getElementById('activeModelBadge').textContent = '当前：' + provider + ' / ' + model;
            } else if (model) {
                document.getElementById('activeModelBadge').textContent = '当前：' + model;
            } else {
                document.getElementById('activeModelBadge').textContent = '当前：无';
            }
            
            // 标记当前选中的 Provider 卡片
            this.highlightSelectedProvider(provider);
        } catch (error) {
            GLaDOSLogger.error('Failed to load model:', error);
            this.renderModelSetupSummary();
        }

        // 绑定事件
        this.bindModelConfigEvents();
};

GLaDOSConsole.prototype.highlightSelectedProvider = function (providerName) {
        document.querySelectorAll('.provider-card').forEach(card => {
            card.classList.toggle('selected', card.dataset.provider === providerName);
        });
};

/**
 * 保存当前模型选择：仅当真实成功才返回 true，失败保留输入。
 * 供“保存并离开”路径与保存按钮共用同一份提交逻辑。
 */
GLaDOSConsole.prototype.saveCurrentModelConfig = async function () {
        const providerSelect = document.getElementById('providerSelect');
        const modelSelect = document.getElementById('modelSelect');
        if (!providerSelect || !modelSelect) return false;
        const provider = providerSelect.value;
        const model = modelSelect.value;
        try {
            const visionModel = document.getElementById('visionModelSelect')?.value || '';
            const subagentProvider = document.getElementById('subagentProviderSelect')?.value || '';
            const subagentModel = document.getElementById('subagentModelSelect')?.value || '';
            if (subagentProvider && !subagentModel) {
                this.showToast('请为子代理选择模型，或不选提供商以跟随主模型', 'warning');
                setModelConfigStatus('error', '子代理模型未选择');
                return false;
            }
            const subagentThinkingEnabled = document.getElementById('cfgSubagentThinkingEnabled');
            const subagentThinkingLevel = document.getElementById('cfgSubagentThinkingLevel');
            const thinkingEnabled = document.getElementById('cfgThinkingEnabled');
            const thinkingLevel = document.getElementById('cfgThinkingLevel');
            const payload = { model, provider, visionModel, subagentModel };
            if (thinkingEnabled && (!thinkingEnabled.disabled || this._thinkingTouched)) {
                payload.thinkingEnabled = thinkingEnabled.checked;
                if (!thinkingEnabled.disabled || !thinkingEnabled.checked) {
                    payload.thinkingLevel = thinkingLevel?.value || '';
                }
            }
            if (subagentThinkingEnabled && (!subagentThinkingEnabled.disabled || this._subagentThinkingTouched)) {
                payload.subagentThinkingEnabled = subagentThinkingEnabled.checked;
                if (!subagentThinkingEnabled.disabled || !subagentThinkingEnabled.checked) {
                    payload.subagentThinkingLevel = subagentThinkingLevel?.value || '';
                }
            }
            const response = await this.authFetch('/api/config/model', {
                method: 'PUT',
                headers: { 'Content-Type': 'application/json' },
                body: JSON.stringify(payload)
            });
            if (response.ok) {
                // 重新加载后 bindModelConfigEvents 会基于后端实际值重置脏标记
                await this.loadCurrentModel();
                return true;
            }
            GLaDOSLogger.error('Failed to save model:', response.status);
            this.showToast('保存失败，请重试', 'error');
            setModelConfigStatus('error', '保存失败，填写内容仍保留');
            return false;
        } catch (error) {
            GLaDOSLogger.error('Save model error:', error);
            this.showToast('保存出错：' + error.message, 'error');
            setModelConfigStatus('error', '保存失败，填写内容仍保留');
            return false;
        }
};

GLaDOSConsole.prototype.bindModelConfigEvents = function () {
        const providerSelect = document.getElementById('providerSelect');
        const modelSelect = document.getElementById('modelSelect');
        const saveBtn = document.getElementById('saveModelBtn');
        
        var visionSelectEl = document.getElementById('visionModelSelect');
        var subagentSelectEl = document.getElementById('subagentModelSelect');
        var subagentProviderEl = document.getElementById('subagentProviderSelect');
        let originalProvider = providerSelect.value;
        let originalModel = modelSelect.value;
        let originalVision = visionSelectEl ? visionSelectEl.value : '';
        let originalSubagent = subagentSelectEl ? subagentSelectEl.value : '';
        let originalSubagentProvider = subagentProviderEl ? subagentProviderEl.value : '';
        const subagentThinkingEl = document.getElementById('cfgSubagentThinkingEnabled');
        const subagentLevelEl = document.getElementById('cfgSubagentThinkingLevel');
        const thinkingEl = document.getElementById('cfgThinkingEnabled');
        const thinkingLevelEl = document.getElementById('cfgThinkingLevel');
        let originalSubagentThinking = subagentThinkingEl ? subagentThinkingEl.checked : false;
        let originalSubagentLevel = subagentLevelEl ? subagentLevelEl.value : '';
        let originalThinking = thinkingEl ? thinkingEl.checked : false;
        let originalThinkingLevel = thinkingLevelEl ? thinkingLevelEl.value : '';

        const checkChanges = () => {
            var visionVal = visionSelectEl ? visionSelectEl.value : '';
            var subagentVal = subagentSelectEl ? subagentSelectEl.value : '';
            var subagentProviderVal = subagentProviderEl ? subagentProviderEl.value : '';
            var subagentThinkingVal = subagentThinkingEl ? subagentThinkingEl.checked : false;
            var subagentLevelVal = subagentLevelEl ? subagentLevelEl.value : '';
            var thinkingVal = thinkingEl ? thinkingEl.checked : false;
            var thinkingLevelVal = thinkingLevelEl ? thinkingLevelEl.value : '';
            const hasChanges = providerSelect.value !== originalProvider ||
                              modelSelect.value !== originalModel ||
                              visionVal !== originalVision ||
                              subagentVal !== originalSubagent ||
                              subagentProviderVal !== originalSubagentProvider ||
                              subagentThinkingVal !== originalSubagentThinking ||
                              subagentLevelVal !== originalSubagentLevel ||
                              thinkingVal !== originalThinking ||
                              thinkingLevelVal !== originalThinkingLevel;
            this._modelConfigDirty = hasChanges;
            // 保存态只改状态文案与按钮可用性：不再把按钮本身染成绿色“✓ 已保存”，
            // 状态文本集中在 #modelConfigStatus，按钮始终保持“保存”这一动作语义。
            saveBtn.disabled = !hasChanges;
            // N-13：有未保存修改时提供撤销，回到服务端确认的生效值（草稿不当作已生效）。
            const revertBtn = document.getElementById('revertModelBtn');
            if (revertBtn) revertBtn.disabled = !hasChanges;
            setModelConfigStatus(hasChanges ? 'dirty' : 'saved',
                hasChanges ? '有未保存修改' : '当前配置已保存');
        };
        // N-13：撤销修改——重新从服务端拉取生效值并重建表单，不提交任何写请求。
        const revertBtn = document.getElementById('revertModelBtn');
        if (revertBtn) {
            revertBtn.onclick = async () => {
                revertBtn.disabled = true;
                await this.loadCurrentModel();
                this.bindModelConfigEvents();
                this.showToast('已撤销未保存的修改', 'info');
            };
        }
        
        providerSelect.onchange = () => {
            // 当 Provider 改变时，更新 Model 下拉框和识图模型下拉框
            this.updateModelSelect(providerSelect.value);
            // 恢复已保存的识图模型选择
            var visionSelect = document.getElementById('visionModelSelect');
            if (visionSelect && this._savedVisionModel) visionSelect.value = this._savedVisionModel;
            checkChanges();
            this.highlightSelectedProvider(providerSelect.value);
        };
        modelSelect.onchange = () => {
            this.updateReasoningControls(false);
            checkChanges();
        };
        // 主模型为多模态时，自动禁用识图模型选择
        modelSelect.addEventListener("change", function() { app._checkVisionModelConflict(modelSelect.value); });
        // 识图模型变更也触发检查
        var visionSelect = document.getElementById('visionModelSelect');
        if (visionSelect) visionSelect.onchange = checkChanges;
        if (subagentProviderEl) subagentProviderEl.onchange = () => {
            // 提供商切换后重建模型列表；模型变化同时影响思考能力档位
            this.updateSubagentModelSelect(subagentProviderEl.value);
            this.updateReasoningControls(false);
            checkChanges();
        };
        if (subagentSelectEl) subagentSelectEl.onchange = () => {
            this.updateReasoningControls(false);
            checkChanges();
        };
        if (subagentThinkingEl) subagentThinkingEl.onchange = () => {
            this._subagentThinkingTouched = true;
            // 关闭/开启思考的同时切换思考强度的可用态
            this.updateReasoningControls(false);
            checkChanges();
        };
        if (subagentLevelEl) subagentLevelEl.onchange = checkChanges;
        if (thinkingEl) thinkingEl.onchange = () => {
            this._thinkingTouched = true;
            this.updateReasoningControls(false);
            checkChanges();
        };
        if (thinkingLevelEl) thinkingLevelEl.onchange = checkChanges;

        saveBtn.onclick = async () => {
            await this.saveCurrentModelConfig();
        };

        // 初始化按钮状态
        checkChanges();
};

GLaDOSConsole.prototype.bindEnvironmentSettingsNavigation = function () {
        const form = document.getElementById('agentConfigForm');
        if (!form || form.dataset.settingsNavigationBound === 'true') return;

        const tabs = Array.from(form.querySelectorAll('.environment-settings-nav'));
        const panels = Array.from(form.querySelectorAll('.environment-settings-panel'));
        const searchInput = form.querySelector('#environmentSettingsSearch');
        const noResults = form.querySelector('#environmentSettingsNoResults');
        const saveButton = document.getElementById('saveAgentConfigBtn');
        const saveStatus = document.getElementById('environmentSaveStatus');
        if (!tabs.length || !panels.length) return;

        this._environmentPanelSnapshots = {};
        this._environmentDirtyPanels = new Set();
        this._environmentSaveState = 'loading';

        const clearSearchHighlights = () => {
            form.querySelectorAll('mark.environment-search-match').forEach((match) => {
                match.replaceWith(document.createTextNode(match.textContent));
            });
        };
        const normalizeSearchText = (value) => String(value || '').toLocaleLowerCase().replace(/\s+/g, '');
        const getPanelSearchText = (panel) => {
            const content = [panel.textContent, panel.getAttribute('aria-label') || ''];
            panel.querySelectorAll('input, textarea, select, option, .help-tip').forEach((element) => {
                ['placeholder', 'title', 'data-tooltip', 'aria-label', 'value'].forEach((attribute) => {
                    if (element.getAttribute(attribute)) content.push(element.getAttribute(attribute));
                });
            });
            return content.join(' ');
        };
        const searchTerms = (keyword) => keyword.trim().split(/\s+/).filter(Boolean);
        const updateSearchGroupVisibility = () => {
            form.querySelectorAll('.environment-settings-group-label').forEach((group) => {
                let hasVisibleTab = false;
                let sibling = group.nextElementSibling;
                while (sibling && !sibling.classList.contains('environment-settings-group-label')) {
                    if (sibling.classList.contains('environment-settings-nav') && !sibling.hidden) hasVisibleTab = true;
                    sibling = sibling.nextElementSibling;
                }
                group.hidden = !hasVisibleTab;
            });
        };
        const highlightSearchMatches = (keyword) => {
            clearSearchHighlights();
            if (!keyword) return;
            const activePanel = panels.find((panel) => !panel.hidden);
            if (!activePanel) return;
            const terms = searchTerms(keyword);
            if (!terms.length) return;
            const escapedTerms = terms
                .sort((left, right) => right.length - left.length)
                .map((term) => term.replace(/[.*+?^${}()|[\]\\]/g, '\\$&'));
            const expression = new RegExp(`(${escapedTerms.join('|')})`, 'giu');
            const textNodes = [];
            const walker = document.createTreeWalker(activePanel, NodeFilter.SHOW_TEXT, {
                acceptNode: (node) => {
                    const parent = node.parentElement;
                    if (!parent || !node.nodeValue.trim() || parent.closest('mark, script, style, textarea, option, .help-tip')) {
                        return NodeFilter.FILTER_REJECT;
                    }
                    return NodeFilter.FILTER_ACCEPT;
                }
            });
            while (walker.nextNode()) textNodes.push(walker.currentNode);
            textNodes.forEach((node) => {
                const source = node.nodeValue;
                expression.lastIndex = 0;
                if (!expression.test(source)) return;
                expression.lastIndex = 0;
                const fragment = document.createDocumentFragment();
                let lastIndex = 0;
                source.replace(expression, (matched, index) => {
                    if (index > lastIndex) fragment.append(document.createTextNode(source.slice(lastIndex, index)));
                    const mark = document.createElement('mark');
                    mark.className = 'environment-search-match';
                    mark.textContent = matched;
                    fragment.append(mark);
                    lastIndex = index + matched.length;
                    return matched;
                });
                if (lastIndex < source.length) fragment.append(document.createTextNode(source.slice(lastIndex)));
                node.replaceWith(fragment);
            });
        };
        const activatePanel = (panelName) => {
            tabs.forEach((tab) => {
                const selected = tab.dataset.settingsPanel === panelName;
                tab.classList.toggle('active', selected);
                tab.setAttribute('aria-selected', String(selected));
                tab.tabIndex = selected ? 0 : -1;
            });
            panels.forEach((panel) => {
                const selected = panel.dataset.settingsPanel === panelName;
                panel.classList.toggle('active', selected);
                panel.hidden = !selected;
            });
            const activeTab = tabs.find((tab) => tab.dataset.settingsPanel === panelName);
            // 窄屏导航是横向滚动条（config.css @max-700px），切换后把活动项滚入可视区；
            // block:'nearest' 保证桌面纵向菜单与初始化时不产生页面级滚动。
            activeTab?.scrollIntoView({ inline: 'center', block: 'nearest', behavior: 'smooth' });
            if (saveButton) {
                const label = activeTab ? activeTab.textContent.trim() : '当前页面';
                this.setEnvironmentSaveButton(panelName, label);
            }
            this.updateEnvironmentSaveStatus(panelName, saveStatus);
            highlightSearchMatches(searchInput ? searchInput.value.trim() : '');
        };

        tabs.forEach((tab, index) => {
            tab.addEventListener('click', () => activatePanel(tab.dataset.settingsPanel));
            tab.addEventListener('keydown', (event) => {
                if (!['ArrowDown', 'ArrowRight', 'ArrowUp', 'ArrowLeft', 'Home', 'End'].includes(event.key)) return;
                event.preventDefault();
                const visibleTabs = tabs.filter((item) => !item.hidden);
                const visibleIndex = visibleTabs.indexOf(tab);
                if (!visibleTabs.length || visibleIndex === -1) return;
                let nextIndex = visibleIndex;
                if (event.key === 'Home') nextIndex = 0;
                else if (event.key === 'End') nextIndex = visibleTabs.length - 1;
                else if (event.key === 'ArrowDown' || event.key === 'ArrowRight') nextIndex = (visibleIndex + 1) % visibleTabs.length;
                else nextIndex = (visibleIndex - 1 + visibleTabs.length) % visibleTabs.length;
                visibleTabs[nextIndex].focus();
                activatePanel(visibleTabs[nextIndex].dataset.settingsPanel);
            });
        });

        if (searchInput) {
            searchInput.addEventListener('input', () => {
                const keyword = searchInput.value.trim();
                const normalizedKeyword = normalizeSearchText(keyword);
                const terms = searchTerms(keyword).map(normalizeSearchText);
                const matchedTabs = tabs.filter((tab) => {
                    const panel = panels.find((item) => item.dataset.settingsPanel === tab.dataset.settingsPanel);
                    const searchText = normalizeSearchText(`${tab.textContent} ${tab.dataset.settingsSearch || ''} ${getPanelSearchText(panel)}`);
                    const matched = !normalizedKeyword || searchText.includes(normalizedKeyword) || terms.every((term) => searchText.includes(term));
                    tab.hidden = !matched;
                    return matched;
                });
                updateSearchGroupVisibility();
                if (noResults) noResults.hidden = matchedTabs.length > 0;
                const activeTab = tabs.find((tab) => tab.classList.contains('active'));
                if (matchedTabs.length && (!activeTab || activeTab.hidden)) {
                    activatePanel(matchedTabs[0].dataset.settingsPanel);
                }
                highlightSearchMatches(keyword);
            });
        }

        const markEnvironmentPanelDirty = (event) => {
            const panel = event.target.closest('.environment-settings-panel');
            if (!panel || !this._environmentPanelSnapshots) return;
            const panelName = panel.dataset.settingsPanel;
            const current = this.getEnvironmentPanelSnapshot(panel);
            if (this._environmentPanelSnapshots[panelName] !== current) {
                this._environmentDirtyPanels.add(panelName);
            } else {
                this._environmentDirtyPanels.delete(panelName);
            }
            if (event.target.name === 'cfgApprovalMode' || event.target.name === 'cfgFileAccess'
                || event.target.id === 'cfgAuditAiEnabled' || panelName === 'security') this.updateSecuritySummary();
            const activePanel = panels.find((item) => item.classList.contains('active'));
            this.updateEnvironmentSaveStatus(activePanel?.dataset.settingsPanel, saveStatus);
            activatePanel(activePanel?.dataset.settingsPanel || 'basic');
        };
        form.addEventListener('input', markEnvironmentPanelDirty);
        form.addEventListener('change', markEnvironmentPanelDirty);
        form.querySelectorAll('input[name="cfgApprovalMode"]').forEach((radio) => {
            radio.addEventListener('change', async () => {
                const nextMode = radio.value;
                if (nextMode !== 'FULL_AUTO') {
                    this._approvalModeDraft = nextMode;
                    return;
                }
                if (this._fullAutoModePromptInFlight) return;
                const previous = this._approvalModeDraft || this._approvalModeLoaded || 'AUTO';
                this._fullAutoModePromptInFlight = true;
                const confirmed = await this.showFullAutoRiskDisclosure('selection');
                this._fullAutoModePromptInFlight = false;
                if (confirmed) {
                    this._approvalModeDraft = 'FULL_AUTO';
                    return;
                }
                const fallback = form.querySelector(`input[name="cfgApprovalMode"][value="${previous}"]`)
                    || form.querySelector('input[name="cfgApprovalMode"]');
                if (fallback) fallback.checked = true;
                this._approvalModeDraft = fallback?.value || 'AUTO';
                this.updateSecuritySummary();
                const panel = radio.closest('.environment-settings-panel');
                if (panel) {
                    const current = this.getEnvironmentPanelSnapshot(panel);
                    if (this._environmentPanelSnapshots.security === current) this._environmentDirtyPanels.delete('security');
                    else this._environmentDirtyPanels.add('security');
                    this.updateEnvironmentSaveStatus('security', saveStatus);
                }
            });
        });

        form.dataset.settingsNavigationBound = 'true';
        // 保存流程（saveEnvironmentPanel）成功/失败后复用同一状态机刷新按钮。
        this._environmentActivatePanel = activatePanel;
        activatePanel('basic');
        const focusDeepLink = () => {
            const match = String(window.location.hash || '').match(/^#environments?(?:\?([^#]*))?$/i);
            if (!match) return;
            const params = new URLSearchParams(match[1] || '');
            const panelName = params.get('section') || 'basic';
            if (tabs.some((tab) => tab.dataset.settingsPanel === panelName)) activatePanel(panelName);
            const field = params.get('field');
            if (!field) return;
            // 首次导航时页面容器要等 loadPageHTML 在 loadPageData 之后才加 .active，
            // 同步 focus 会对尚不可见的元素静默失效，推迟一拍等页面真正可见。
            window.setTimeout(() => {
                const fieldId = {
                    'security.approvalMode': 'cfgApprovalMode',
                    'security.fileAccess': 'cfgFileAccess',
                    'security.auditAi.enabled': 'cfgAuditAiEnabled',
                    'memory.compressionEnabled': 'cfgCompressionEnabled',
                    'tools.execTimeoutSeconds': 'cfgExecTimeoutSeconds'
                }[field] || field;
                const target = document.getElementById(fieldId) || document.querySelector(`[name="${CSS.escape(fieldId)}"]`);
                if (!target) return;
                target.closest('details')?.setAttribute('open', '');
                target.scrollIntoView({ block: 'center' });
                target.focus({ preventScroll: true });
                target.closest('.approval-preset-card, .form-group, .environment-security-heading, .environment-security-details-body')?.classList.add('deep-link-highlight');
                window.setTimeout(() => target.closest('.approval-preset-card, .form-group, .environment-security-heading, .environment-security-details-body')?.classList.remove('deep-link-highlight'), 1800);
            }, 0);
        };
        focusDeepLink();
        window.addEventListener('hashchange', focusDeepLink);
};

GLaDOSConsole.prototype.getEnvironmentPanelSnapshot = function (panel) {
    if (!panel) return '';
    return Array.from(panel.querySelectorAll('input, select, textarea'))
        .filter((element) => element.id !== 'cfgUIMode' && element.dataset.guideControl !== 'true')
        .map((element) => {
            const value = element.type === 'checkbox' || element.type === 'radio'
                ? String(element.checked)
                : String(element.value ?? '');
            return `${element.id || element.name || element.tagName}:${value}`;
        }).join('|');
};

GLaDOSConsole.prototype.captureEnvironmentPanelSnapshots = function () {
    const form = document.getElementById('agentConfigForm');
    if (!form) return;
    this._environmentPanelSnapshots = {};
    this._environmentDirtyPanels = new Set();
    form.querySelectorAll('.environment-settings-panel').forEach((panel) => {
        this._environmentPanelSnapshots[panel.dataset.settingsPanel] = this.getEnvironmentPanelSnapshot(panel);
    });
    this._environmentSaveState = 'saved';
    const activePanel = form.querySelector('.environment-settings-panel.active');
    this.updateEnvironmentSaveStatus(activePanel?.dataset.settingsPanel, document.getElementById('environmentSaveStatus'));
};

/**
 * 保存按钮的单一状态源：只有脏/失败时才呈现可操作主按钮，
 * 已保存态为中性描边禁用样式（is-saved-state），不再使用大块绿色成功态。
 */
GLaDOSConsole.prototype.setEnvironmentSaveButton = function (panelName, label) {
    const saveButton = document.getElementById('saveAgentConfigBtn');
    if (!saveButton) return;
    const dirty = this._environmentDirtyPanels?.has(panelName);
    const saving = this._environmentSaveState === 'saving';
    const error = this._environmentSaveState === 'error';
    if (dirty) saveButton.textContent = '保存' + label;
    else saveButton.textContent = error ? '保存失败，可重试' : '已保存';
    saveButton.disabled = !dirty || saving;
    saveButton.classList.remove('btn-success');
    saveButton.classList.toggle('btn-primary', dirty || error);
    saveButton.classList.toggle('is-saved-state', !dirty && !error);
    saveButton.title = '仅保存“' + label + '”中的配置';
};

GLaDOSConsole.prototype.updateEnvironmentSaveStatus = function (panelName, statusElement) {
    const status = statusElement || document.getElementById('environmentSaveStatus');
    if (!status) return;
    const dirty = panelName && this._environmentDirtyPanels?.has(panelName);
    const dirtyCount = this._environmentDirtyPanels ? this._environmentDirtyPanels.size : 0;
    const otherDirty = Math.max(dirtyCount - (dirty ? 1 : 0), 0);
    status.className = 'environment-save-status';
    if (this._environmentSaveState === 'loading') {
        status.textContent = '正在读取配置...';
    } else if (this._environmentSaveState === 'saving') {
        status.textContent = '正在保存当前分组...';
    } else if (this._environmentSaveState === 'error') {
        status.textContent = '保存失败，填写内容仍保留';
        status.classList.add('is-error');
    } else if (dirty) {
        status.textContent = '有未保存修改 · 仅保存当前分组'
            + (dirtyCount > 1 ? `（共 ${dirtyCount} 个分组未保存）` : '');
        status.classList.add('is-dirty');
    } else if (otherDirty > 0) {
        status.textContent = `当前分组已保存 · 还有 ${otherDirty} 个分组未保存`;
        status.classList.add('is-dirty');
    } else {
        status.textContent = '当前分组已保存';
        status.classList.add('is-saved');
    }
};

/** Applies server-owned configuration explanations to the existing form. */
GLaDOSConsole.prototype.applyEnvironmentMetadata = function (metadata) {
    if (!Array.isArray(metadata)) return;
    const form = document.getElementById('agentConfigForm');
    if (!form) return;
    const fieldIds = {
        'conversation.temperature': 'cfgTemperature',
        'conversation.llmRequestIntervalMillis': 'cfgLlmRequestInterval',
        'conversation.visionModel': 'visionModelSelect',
        'tools.maxToolIterations': 'cfgMaxToolIterations',
        'tools.readTimeoutSeconds': 'cfgReadTimeoutSeconds',
        'tools.execTimeoutSeconds': 'cfgExecTimeoutSeconds',
        'tools.hookTimeoutSeconds': 'cfgHookTimeoutSeconds',
        'memory.compressionEnabled': 'cfgCompressionEnabled',
        'memory.compressRetainCount': 'cfgCompressRetainCount',
        'memory.compressIntensity': 'cfgCompressIntensity',
        'memory.compressTokenPercentage': 'cfgCompressTokenPercentage',
        'memory.heartbeatEnabled': 'cfgHeartbeatEnabled',
        'memory.heartbeatIntervalMinutes': 'cfgHeartbeatInterval',
        'memory.feedbackEnabled': 'cfgFeedbackEnabled',
        'memory.promptOptimizationEnabled': 'cfgPromptOptimizationEnabled',
        'memory.reflectionEnabled': 'cfgReflectionEnabled',
        'memory.evolutionIntervalHours': 'cfgEvolutionInterval',
        'harness.enabled': 'cfgHarnessEnabled',
        'harness.autoRouteEnabled': 'cfgHarnessAutoRouteEnabled',
        'harness.autoRouteConfidenceThreshold': 'cfgHarnessAutoRouteThreshold',
        'harness.defaultArchitecture': 'cfgHarnessDefaultArchitecture',
        'harness.workerPoolSize': 'cfgHarnessWorkerPoolSize',
        'harness.teamBudgetTokens': 'cfgHarnessBudgetTokens',
        'harness.resourceConflictPolicy': 'cfgHarnessResourceConflictPolicy',
        'security.approvalMode': 'cfgApprovalMode',
        'security.fileAccess': 'cfgFileAccess',
        'security.commandRules': 'commandRulesContainer',
        'security.auditAi.enabled': 'cfgAuditAiEnabled',
        'security.auditAi.model': 'cfgAuditAiModel',
        'integration.marketSelection': 'cfgMarketSelection',
        'integration.customMarketplaceUrl': 'cfgCustomMarketplaceUrl',
        'integration.updateUrl': 'cfgUpdateUrl',
        'integration.autoCheckEnabled': 'cfgAutoCheckEnabled',
        'integration.allowInsecureHttp': 'cfgRequireHttpsUpdates',
        'integration.allowUnsignedUpdates': 'cfgAllowUnsignedUpdates',
        'integration.feedbackServerUrl': 'cfgFeedbackServerUrl',
        'account.teamEconomyMode': 'cfgTeamEconomyMode'
    };
    form.querySelectorAll('[data-config-metadata]').forEach((element) => {
        element.removeAttribute('data-config-metadata');
        element.removeAttribute('aria-describedby');
    });
    form.querySelectorAll('.environment-metadata-help').forEach((element) => element.remove());
    metadata.forEach((item) => {
        const fieldId = fieldIds[item.id];
        const target = fieldId === 'cfgApprovalMode' || fieldId === 'cfgFileAccess'
            ? form.querySelector(`input[name="${fieldId}"]`)
            : document.getElementById(fieldId);
        if (!target) return;
        target.dataset.configMetadata = item.key || item.id;
        const help = document.createElement('span');
        help.className = 'environment-metadata-help';
        help.textContent = `${item.meaning || ''} ${item.effect || ''}${item.risk ? ` 风险：${item.risk}` : ''}`.trim();
        help.id = `config-help-${String(item.id || item.key).replace(/[^a-zA-Z0-9_-]/g, '-')}`;
        // 单选卡片（审批模式、目录范围）的说明必须挂在整组之外：挂进卡片里会把
        // 标题挤偏，也会让选项之间高度不一致。
        const group = target.closest('.form-group, .environment-security-heading, .environment-toggle-row, .environment-dependent-row, .approval-preset-fieldset');
        const cardGrid = target.type === 'radio' ? target.closest('.approval-preset-grid') : null;
        if (group) group.appendChild(help);
        else if (cardGrid) cardGrid.insertAdjacentElement('afterend', help);
        else target.insertAdjacentElement('afterend', help);
        const describedBy = target.getAttribute('aria-describedby');
        target.setAttribute('aria-describedby', describedBy ? `${describedBy} ${help.id}` : help.id);
    });
};

/**
 * 构造某个环境配置面板的提交载荷。校验失败（如强制 HTTPS 但给了 http:// 更新源）
 * 会提示并返回 null，调用方应中止保存，不得用不完整数据覆盖配置。
 */
GLaDOSConsole.prototype.buildEnvironmentPanelPayload = function (panelName) {
        const readNumber = (id) => parseInt(document.getElementById(id).value, 10);
        if (panelName === 'basic') {
            return {
                temperature: parseFloat(document.getElementById('cfgTemperature').value),
                maxToolIterations: readNumber('cfgMaxToolIterations'),
                readTimeoutSeconds: readNumber('cfgReadTimeoutSeconds'),
                execTimeoutSeconds: readNumber('cfgExecTimeoutSeconds'),
                hookTimeoutSeconds: readNumber('cfgHookTimeoutSeconds'),
                pluginBridgeTimeoutSeconds: readNumber('cfgPluginBridgeTimeoutSeconds'),
                subagentMaxExecutionMinutes: readNumber('cfgSubagentMaxExecutionMinutes'),
                imageAutoApproveCost: parseFloat(document.getElementById('cfgImageAutoApproveCost').value) || 0,
                visionContextRetentionCount: readNumber('cfgVisionContextRetentionCount')
            };
        }
        if (panelName === 'node') {
            return {
                nodeExecutablePath: document.getElementById('cfgNodeExecutablePath').value.trim(),
                pythonExecutablePath: document.getElementById('cfgPythonExecutablePath').value.trim()
            };
        }
        if (panelName === 'features') {
            const payload = {
                heartbeatEnabled: document.getElementById('cfgHeartbeatEnabled').checked,
                heartbeatIntervalMinutes: readNumber('cfgHeartbeatInterval'),
                compressionEnabled: document.getElementById('cfgCompressionEnabled').checked,
                compressRetainCount: readNumber('cfgCompressRetainCount'),
                compressIntensity: document.getElementById('cfgCompressIntensity').value,
                compressTokenPercentage: readNumber('cfgCompressTokenPercentage'),
                teamEconomyMode: document.getElementById('cfgTeamEconomyMode').checked
            };
            const thinkingToggle = document.getElementById('cfgThinkingEnabled');
            const thinkingLevel = document.getElementById('cfgThinkingLevel');
            if (thinkingToggle && !thinkingToggle.disabled) {
                payload.thinkingEnabled = thinkingToggle.checked;
                payload.thinkingLevel = thinkingLevel?.value || '';
            }
            return payload;
        }
        if (panelName === 'evolution') {
            return {
                feedbackEnabled: document.getElementById('cfgFeedbackEnabled').checked,
                promptOptimizationEnabled: document.getElementById('cfgPromptOptimizationEnabled').checked,
                reflectionEnabled: document.getElementById('cfgReflectionEnabled').checked,
                evolutionIntervalHours: readNumber('cfgEvolutionInterval')
            };
        }
        if (panelName === 'harness') {
            return {
                harnessEnabled: document.getElementById('cfgHarnessEnabled').checked,
                harnessAutoRouteEnabled: document.getElementById('cfgHarnessAutoRouteEnabled').checked,
                harnessAutoRouteConfidenceThreshold: parseFloat(document.getElementById('cfgHarnessAutoRouteThreshold').value) || 0.6,
                harnessDefaultArchitecture: document.getElementById('cfgHarnessDefaultArchitecture').value,
                harnessWorkerPoolSize: readNumber('cfgHarnessWorkerPoolSize'),
                harnessBudgetTokens: readNumber('cfgHarnessBudgetTokens'),
                harnessTeamBudgetTokens: readNumber('cfgHarnessBudgetTokens'),
                harnessResourceConflictPolicy: document.getElementById('cfgHarnessResourceConflictPolicy').value
            };
        }
        if (panelName === 'security') {
            const auditEnabled = document.getElementById('cfgAuditAiEnabled').checked;
            const auditModel = document.getElementById('cfgAuditAiModel').value;
            if (auditEnabled && !auditModel) {
                // 开启审计 AI 必须选择已配置模型（§8.1 / A10）。
                document.getElementById('cfgAuditAiModel').classList.add('input-invalid');
                document.getElementById('cfgAuditAiModel').focus();
                this.showToast('开启安全审计 AI 需要选择一个已配置且可用的模型', 'warning');
                return null;
            }
            return {
                security: {
                    approvalMode: document.querySelector('input[name="cfgApprovalMode"]:checked')?.value || 'AUTO',
                    fileAccess: document.querySelector('input[name="cfgFileAccess"]:checked')?.value || 'WORKSPACE_ONLY',
                    commandRules: this.collectCommandRules(),
                    auditAi: { enabled: auditEnabled, model: auditModel }
                }
            };
        }
        if (panelName === 'marketplace') {
            return {
                marketSelection: document.getElementById('cfgMarketSelection').value,
                customMarketplaceUrl: document.getElementById('cfgCustomMarketplaceUrl').value.trim()
            };
        }
        const updateUrl = document.getElementById('cfgUpdateUrl');
        const updateUrlValue = updateUrl.value.trim();
        const requireHttpsUpdates = document.getElementById('cfgRequireHttpsUpdates');
        if (requireHttpsUpdates.checked && /^http:\/\//i.test(updateUrlValue)) {
            updateUrl.classList.add('input-invalid');
            updateUrl.focus();
            this.showToast('已开启强制 HTTPS 更新源，请改用 HTTPS 地址或关闭该选项', 'warning');
            return null;
        }
        return {
            updateUrl: updateUrlValue,
            autoCheckEnabled: document.getElementById('cfgAutoCheckEnabled').checked,
            allowInsecureHttp: !requireHttpsUpdates.checked,
            allowUnsignedUpdates: document.getElementById('cfgAllowUnsignedUpdates').checked,
            feedbackServerUrl: document.getElementById('cfgFeedbackServerUrl').value.trim()
        };
};

/**
 * 保存单个环境配置面板：只保存当前确有改动的面板，真实成功才返回 true。
 * 供保存按钮与“保存并离开”路径共用同一份提交逻辑。
 */
GLaDOSConsole.prototype.saveEnvironmentPanel = async function (panelName) {
        const targetPanel = panelName || 'basic';
        const data = this.buildEnvironmentPanelPayload(targetPanel);
        if (data === null) return false;
        this._environmentSaveState = 'saving';
        this.updateEnvironmentSaveStatus(targetPanel, document.getElementById('environmentSaveStatus'));
        document.getElementById('saveAgentConfigBtn').disabled = true;
        try {
            const response = await this.authFetch('/api/config/agent', {
                method: 'PUT',
                headers: { 'Content-Type': 'application/json' },
                body: JSON.stringify(Object.assign({}, data, this._configRevision > 0
                    ? { expectedConfigRevision: this._configRevision } : {}))
            });
            if (!response.ok) {
                throw new Error(await this.getResponseErrorMessage(response, `HTTP error! status: ${response.status}`));
            }
            const result = await response.json();
            if (Number.isFinite(Number(result.configRevision))) this._configRevision = Number(result.configRevision);
            if (targetPanel === 'external-services') this.initialUpdateUrl = data.updateUrl;
            if (targetPanel === 'security') {
                this._securityApprovalMode = data.security?.approvalMode || this._approvalModeDraft || 'AUTO';
                this._approvalModeLoaded = this._securityApprovalMode;
                this._approvalModeDraft = this._securityApprovalMode;
                if (typeof this.syncChatSecurityConfig === 'function') {
                    this.syncChatSecurityConfig(data.security);
                }
            }
            if (targetPanel === 'marketplace') this.applyMarketplaceMode(data.marketSelection);
            const panelElement = document.querySelector(`.environment-settings-panel[data-settings-panel="${targetPanel}"]`);
            if (panelElement) {
                this._environmentPanelSnapshots[targetPanel] = this.getEnvironmentPanelSnapshot(panelElement);
            }
            this._environmentDirtyPanels.delete(targetPanel);
            this._environmentSaveState = 'saved';
            this.updateEnvironmentSaveStatus(targetPanel, document.getElementById('environmentSaveStatus'));
            this.showToast(result.message || '当前页面配置已保存', 'success');
            this._environmentActivatePanel?.(targetPanel);
            if (targetPanel === 'node') document.getElementById('checkRuntimeBtn')?.click();
            return true;
        } catch (error) {
            GLaDOSLogger.error('Failed to save agent config:', error);
            this._environmentSaveState = 'error';
            const activePanelName = document.querySelector('.environment-settings-panel.active')?.dataset.settingsPanel || targetPanel;
            this.updateEnvironmentSaveStatus(activePanelName, document.getElementById('environmentSaveStatus'));
            const activeTab = document.querySelector(`.environment-settings-nav[data-settings-panel="${activePanelName}"]`);
            this.setEnvironmentSaveButton(activePanelName, activeTab ? activeTab.textContent.trim() : '当前页面');
            this.showToast('保存失败：' + error.message, 'error');
            return false;
        }
};

GLaDOSConsole.prototype.loadAgentConfig = async function () {
        this.bindEnvironmentSettingsNavigation();
        if (typeof this.bindGuideSettings === 'function') this.bindGuideSettings();
        // N-17：临时授权聚合面板（设置页入口，与聊天授权条同一数据源与撤销语义）。
        if (typeof this.bindSecurityGrantsPanel === 'function') this.bindSecurityGrantsPanel();
        // FR-BOT-S07：BOT 通道安全区域（每个通道一份独立策略，不影响全局）
        if (typeof this.loadBotChannelSecurity === 'function') this.loadBotChannelSecurity();
        try {
            // ARC-02：环境配置读取按页面 key 串行化，重复进入/刷新时旧响应作废。
            const response = await this.guardedRequest('environments:config', '/api/config/agent');
            if (!response) return;
            const config = await response.json();
            if (config.model) this.currentActiveModel = config.model;
            if (Number.isFinite(Number(config.configRevision))) this._configRevision = Number(config.configRevision);
            this.applyEnvironmentMetadata(config.metadata);

            document.getElementById('cfgTemperature').value = config.temperature;
            document.getElementById('cfgMaxToolIterations').value = config.maxToolIterations;
            document.getElementById('cfgReadTimeoutSeconds').value = config.readTimeoutSeconds || 300;
            document.getElementById('cfgExecTimeoutSeconds').value = config.execTimeoutSeconds || 60;
            document.getElementById('cfgHookTimeoutSeconds').value = config.hookTimeoutSeconds || 30;
            document.getElementById('cfgPluginBridgeTimeoutSeconds').value = config.pluginBridgeTimeoutSeconds || 30;
            document.getElementById('cfgSubagentMaxExecutionMinutes').value = config.subagentMaxExecutionMinutes || 20;
            document.getElementById('cfgImageAutoApproveCost').value = (typeof config.imageAutoApproveCost === 'number') ? config.imageAutoApproveCost : 0;
            document.getElementById('cfgVisionContextRetentionCount').value = (typeof config.visionContextRetentionCount === 'number') ? config.visionContextRetentionCount : 3;
            document.getElementById('cfgNodeExecutablePath').value = config.nodeExecutablePath || '';
            document.getElementById('cfgPythonExecutablePath').value = config.pythonExecutablePath || '';
            document.getElementById('cfgCompressRetainCount').value = config.compressRetainCount || 40;
            document.getElementById('cfgCompressIntensity').value = config.compressIntensity || 'BALANCED';
            document.getElementById('cfgCompressTokenPercentage').value = config.compressTokenPercentage || 60;
            // 进化与反思
            document.getElementById('cfgFeedbackEnabled').checked = config.feedbackEnabled === true;
            document.getElementById('cfgPromptOptimizationEnabled').checked = config.promptOptimizationEnabled === true;
            document.getElementById('cfgReflectionEnabled').checked = config.reflectionEnabled === true;
            document.getElementById('cfgEvolutionInterval').value = config.evolutionIntervalHours || 6;
            document.getElementById('cfgHeartbeatEnabled').checked = config.heartbeatEnabled === true;
            document.getElementById('cfgHeartbeatInterval').value = config.heartbeatIntervalMinutes || 30;
            const security = config.security || {};
            this._approvalMigrationRequired = config.approvalMigrationRequired === true
                || config.approvalMigrationState === 'MIGRATION_REQUIRED'
                || config.approvalMigrationState === 'DEFERRED_LEGACY';
            this._approvalMigrationState = config.approvalMigrationState || 'ACTIVE_V3';
            const approvalMode = security.approvalMode || 'AUTO';
            if (typeof this.syncChatSecurityConfig === 'function') this.syncChatSecurityConfig(security);
            this._securityApprovalMode = approvalMode;
            this._approvalModeLoaded = approvalMode;
            this._approvalModeDraft = approvalMode;
            document.querySelectorAll('input[name="cfgApprovalMode"]').forEach((radio) => {
                radio.checked = radio.value === approvalMode;
            });
            const fileAccess = security.fileAccess || 'WORKSPACE_ONLY';
            document.querySelectorAll('input[name="cfgFileAccess"]').forEach((radio) => {
                radio.checked = radio.value === fileAccess;
            });
            this._commandRules = Array.isArray(security.commandRules) ? security.commandRules.slice() : [];
            this._editingCommandRuleId = null;
            this.renderCommandRules();
            const auditAi = security.auditAi || {};
            const auditEnabled = document.getElementById('cfgAuditAiEnabled');
            const auditModel = document.getElementById('cfgAuditAiModel');
            if (auditEnabled) auditEnabled.checked = auditAi.enabled === true;
            // 审计模型下拉复用已登记模型：列表可能还没加载（首次直接打开安全页），
            // 必须先拉取再填充，否则可选项为空、已保存的模型也无法回显。
            if (!Array.isArray(this.models) || !this.models.length) {
                try {
                    const modelsResponse = await this.authFetch('/api/models');
                    if (modelsResponse.ok) this.models = await modelsResponse.json();
                } catch (error) {
                    GLaDOSLogger.warn('Settings model list load failed', error);
                }
            }
            this.populateAuditAiModels(auditAi.model || '');
            this.updateAuditAiUIBinding();
            this.updateManualAuditHint();
            document.getElementById('cfgCompressionEnabled').checked = config.compressionEnabled !== false;
            document.getElementById('cfgTeamEconomyMode').checked = config.teamEconomyMode !== false;
            const thinkingToggle = document.getElementById('cfgThinkingEnabled');
            if (thinkingToggle) thinkingToggle.checked = config.thinkingEnabled === true;
            this._savedThinkingEnabled = config.thinkingEnabled === true;
            this._savedThinkingLevel = config.thinkingLevel || '';
            this._savedSubagentThinkingEnabled = config.subagentThinkingEnabled === true;
            this._savedSubagentThinkingEnabledEffective = config.subagentThinkingEnabledEffective === true;
            this._savedSubagentThinkingLevel = config.subagentThinkingLevelEffective || config.subagentThinkingLevel || '';
            if (!Array.isArray(this.models)) {
                const modelsResponse = await this.authFetch('/api/models');
                if (modelsResponse.ok) this.models = await modelsResponse.json();
            }
            this.updateReasoningControls(true);
            // Harness 框架
            document.getElementById('cfgHarnessEnabled').checked = config.harnessEnabled !== false;
            document.getElementById('cfgHarnessAutoRouteEnabled').checked = config.harnessAutoRouteEnabled === true;
            document.getElementById('cfgHarnessAutoRouteThreshold').value = config.harnessAutoRouteConfidenceThreshold != null
                ? config.harnessAutoRouteConfidenceThreshold : 0.6;
            document.getElementById('cfgHarnessDefaultArchitecture').value = config.harnessDefaultArchitecture || '';
            document.getElementById('cfgHarnessWorkerPoolSize').value = config.harnessWorkerPoolSize || 4;
            document.getElementById('cfgHarnessBudgetTokens').value = config.harnessTeamBudgetTokens != null
                ? config.harnessTeamBudgetTokens : (config.harnessBudgetTokens || 0);
            document.getElementById('cfgHarnessResourceConflictPolicy').value = config.harnessResourceConflictPolicy || 'REJECT';
            const marketSelection = config.marketSelection === 'clawhub' ? 'clawhub' : 'custom';
            const marketSelect = document.getElementById('cfgMarketSelection');
            const customMarketUrl = document.getElementById('cfgCustomMarketplaceUrl');
            if (marketSelect) marketSelect.value = marketSelection;
            if (customMarketUrl) customMarketUrl.value = config.customMarketplaceUrl || '';
            this.updateMarketplaceModeUI(marketSelection);
            this.applyMarketplaceMode(marketSelection);
            if (marketSelect) {
                marketSelect.onchange = () => this.updateMarketplaceModeUI(marketSelect.value);
            }
            const updateUrl = document.getElementById('cfgUpdateUrl');
            const feedbackServerUrl = document.getElementById('cfgFeedbackServerUrl');
            const autoCheckEnabled = document.getElementById('cfgAutoCheckEnabled');
            if (updateUrl) updateUrl.value = config.updateUrl || '';
            this.initialUpdateUrl = config.updateUrl || '';
            if (feedbackServerUrl) feedbackServerUrl.value = config.feedbackServerUrl || '';
            if (autoCheckEnabled) autoCheckEnabled.checked = config.autoCheckEnabled !== false;
            const requireHttpsUpdates = document.getElementById('cfgRequireHttpsUpdates');
            if (requireHttpsUpdates) requireHttpsUpdates.checked = config.allowInsecureHttp !== true;
            // 允许无签名更新开关（外部服务配置）：开启时显示风险提示
            const allowUnsignedUpdatesToggle = document.getElementById('cfgAllowUnsignedUpdates');
            const unsignedUpdatesHint = document.getElementById('unsignedUpdatesHint');
            if (allowUnsignedUpdatesToggle) {
                allowUnsignedUpdatesToggle.checked = config.allowUnsignedUpdates === true;
                allowUnsignedUpdatesToggle.addEventListener('change', () => {
                    if (unsignedUpdatesHint) unsignedUpdatesHint.style.display =
                        allowUnsignedUpdatesToggle.checked ? '' : 'none';
                });
            }
            if (unsignedUpdatesHint) unsignedUpdatesHint.style.display =
                config.allowUnsignedUpdates === true ? '' : 'none';
            const validateUpdateUrlSecurity = () => {
                if (!updateUrl || !requireHttpsUpdates) return true;
                const invalid = requireHttpsUpdates.checked && /^http:\/\//i.test(updateUrl.value.trim());
                let message = updateUrl.parentElement.querySelector('[data-update-url-security-error]');
                updateUrl.classList.toggle('input-invalid', invalid);
                if (invalid) {
                    if (!message) {
                        message = document.createElement('p');
                        message.className = 'input-error-msg';
                        message.dataset.updateUrlSecurityError = 'true';
                        updateUrl.insertAdjacentElement('afterend', message);
                    }
                    message.textContent = '已开启强制 HTTPS 更新源，请改用 https:// 地址，或关闭此选项后再使用 HTTP 地址。';
                } else if (message) {
                    message.remove();
                }
                return !invalid;
            };
            if (updateUrl) updateUrl.addEventListener('input', validateUpdateUrlSecurity);
            if (requireHttpsUpdates) requireHttpsUpdates.addEventListener('change', validateUpdateUrlSecurity);
            validateUpdateUrlSecurity();
            this.updateConfigSecurity = {
                allowInsecureHttp: config.allowInsecureHttp === true,
                allowUnsignedUpdates: config.allowUnsignedUpdates === true
            };
            // 联动子配置项显示
            this.toggleSubItem('heartbeat');
            this.toggleSubItem('compress');
            this.bindCommandRuleEvents();
            this.captureEnvironmentPanelSnapshots();
        } catch (error) {
            GLaDOSLogger.error('Failed to load agent config:', error);
            this._environmentSaveState = 'error';
            this.updateEnvironmentSaveStatus('basic', document.getElementById('environmentSaveStatus'));
        }

        document.getElementById('saveAgentConfigBtn').onclick = async () => {
            if (this._environmentSaveState === 'saving') return;
            const activePanel = document.querySelector('.environment-settings-panel.active');
            const panelName = activePanel ? activePanel.dataset.settingsPanel : 'basic';
            if (!this._environmentDirtyPanels?.has(panelName)) return;
            await this.saveEnvironmentPanel(panelName);
        };

        const checkRuntimeBtn = document.getElementById('checkRuntimeBtn');
        if (checkRuntimeBtn) {
            checkRuntimeBtn.onclick = async () => {
                const resultEl = document.getElementById('runtimeCheckResult');
                checkRuntimeBtn.disabled = true;
                if (resultEl) resultEl.textContent = '正在检测…';
                try {
                    const response = await this.authFetch('/api/config/runtime-check', {
                        method: 'POST',
                        headers: { 'Content-Type': 'application/json' },
                        body: JSON.stringify({
                            nodeExecutablePath: document.getElementById('cfgNodeExecutablePath').value.trim(),
                            pythonExecutablePath: document.getElementById('cfgPythonExecutablePath').value.trim()
                        })
                    });
                    const data = await response.json();
                    if (!response.ok) throw new Error(data.error || '检测失败');
                    const format = (name, item) => item.available
                        ? `${name}：可用（${item.version || '版本未知'}）`
                        : `${name}：不可用（${item.message || '未知原因'}）`;
                    const message = format('Node.js', data.node) + '；' + format('Python', data.python);
                    if (resultEl) {
                        resultEl.textContent = message;
                        resultEl.className = data.node.available && data.python.available
                            ? 'form-hint runtime-check-success' : 'form-hint runtime-check-warning';
                    }
                } catch (error) {
                    if (resultEl) {
                        resultEl.textContent = '检测失败：' + error.message;
                        resultEl.className = 'form-hint runtime-check-warning';
                    }
                } finally {
                    checkRuntimeBtn.disabled = false;
                }
            };
        }
};

GLaDOSConsole.prototype.updateMarketplaceModeUI = function (source) {
    const group = document.getElementById('customMarketplaceUrlGroup');
    const input = document.getElementById('cfgCustomMarketplaceUrl');
    const isCustom = source === 'custom';
    if (group) group.hidden = !isCustom;
    if (input) input.disabled = !isCustom;
};

GLaDOSConsole.prototype.applyMarketplaceMode = function (source) {
    const item = document.querySelector('.nav-item[data-page="skill-marketplace"]');
    if (!item) return;
    // Both providers use the same Skill page. The selected source controls
    // its backend provider; ClawHub must not hide the page.
    item.hidden = false;
};

// ---- 命令黑名单开关 ----

/** 开关联动：显示/隐藏开关下方的子配置项 */
GLaDOSConsole.prototype.toggleSubItem = function (name) {
    var toggleId = name === 'heartbeat' ? 'cfgHeartbeatEnabled'
                 : name === 'economy' ? 'cfgTeamEconomyMode'
                 : 'cfgCompressionEnabled';
    var toggle = document.getElementById(toggleId);
    var elements = name === 'compress'
        ? document.querySelectorAll('[id^="sub-compress"]')
        : [document.getElementById('sub-' + name)];
    if (toggle) {
        elements.forEach(function (el) {
            if (!el) return;
            el.classList.toggle('show', toggle.checked);
        });
    }
};

/** 安全面板顶部摘要：模式、目录范围、规则数与 AI 代审状态（人话总结）。 */
GLaDOSConsole.prototype.updateSecuritySummary = function () {
    const summary = document.getElementById('securitySummary');
    if (!summary) return;
    const mode = document.querySelector('input[name="cfgApprovalMode"]:checked');
    const modeText = mode?.closest('.approval-preset-card')?.querySelector('strong')?.textContent?.trim()
        || mode?.value || '未设置';
    const scope = document.querySelector('input[name="cfgFileAccess"]:checked');
    const scopeText = scope?.value === 'HOST_ACCESSIBLE'
        ? '允许工作空间外访问'
        : '仅工作空间（可申请单次外部访问）';
    const rules = Array.isArray(this._commandRules) ? this._commandRules : [];
    const enabledRules = rules.filter(rule => rule.enabled).length;
    const auditEnabled = document.getElementById('cfgAuditAiEnabled')?.checked === true;
    const parts = [modeText + '模式', scopeText, enabledRules + ' 条命令规则',
        auditEnabled ? 'AI 代审已开启' : 'AI 代审未开启'];
    if (this._approvalMigrationRequired) {
        parts.push('旧授权配置待确认：保存一次即可采用当前策略');
    }
    summary.textContent = parts.join(' · ');
};

/** 规则列表渲染（增删改启停都在本地维护，保存时一次提交）。 */
GLaDOSConsole.prototype.renderCommandRules = function () {
    const container = document.getElementById('commandRulesContainer');
    if (!container) return;
    const rules = Array.isArray(this._commandRules) ? this._commandRules : [];
    container.innerHTML = '';
    if (!rules.length) {
        const empty = document.createElement('p');
        empty.className = 'form-hint';
        empty.textContent = '当前没有命令规则。命中规则的命令必须进入审批；删除规则只去掉规则层强制审批，模式本身仍可能要求审批。';
        container.appendChild(empty);
        this.updateSecuritySummary();
        return;
    }
    rules.forEach((rule) => {
        const row = document.createElement('div');
        row.className = 'command-rule-row';
        row.dataset.ruleId = rule.id;
        const toggle = document.createElement('label');
        toggle.className = 'toggle-label';
        const checkbox = document.createElement('input');
        checkbox.type = 'checkbox';
        checkbox.checked = rule.enabled === true;
        checkbox.setAttribute('aria-label', `启用规则 ${rule.name}`);
        checkbox.addEventListener('change', () => {
            rule.enabled = checkbox.checked;
            this.updateSecuritySummary();
        });
        const slider = document.createElement('span');
        slider.className = 'toggle-slider';
        toggle.append(checkbox, slider);

        const copy = document.createElement('div');
        copy.className = 'command-rule-copy';
        const title = document.createElement('strong');
        title.textContent = rule.name || rule.id;
        const detail = document.createElement('span');
        const matchLabel = rule.matchType === 'REGEX' ? '正则' : '程序名';
        detail.textContent = `${matchLabel}：${rule.pattern}${rule.description ? ' · ' + rule.description : ''}`;
        copy.append(title, detail);

        const actions = document.createElement('div');
        actions.className = 'command-rule-actions';
        const editBtn = document.createElement('button');
        editBtn.type = 'button';
        editBtn.className = 'btn btn-secondary btn-small';
        editBtn.textContent = '编辑';
        editBtn.addEventListener('click', () => this.startEditCommandRule(rule.id));
        const deleteBtn = document.createElement('button');
        deleteBtn.type = 'button';
        deleteBtn.className = 'btn btn-secondary btn-small';
        deleteBtn.textContent = '删除';
        deleteBtn.addEventListener('click', () => {
            this._commandRules = this._commandRules.filter(item => item.id !== rule.id);
            this.renderCommandRules();
        });
        actions.append(editBtn, deleteBtn);
        row.append(toggle, copy, actions);
        container.appendChild(row);
    });
    this.updateSecuritySummary();
};

/** 收集当前规则用于保存。 */
GLaDOSConsole.prototype.collectCommandRules = function () {
    const rules = Array.isArray(this._commandRules) ? this._commandRules : [];
    return rules.map((rule, index) => ({
        id: rule.id || '',
        name: (rule.name || '').trim(),
        enabled: rule.enabled !== false,
        matchType: rule.matchType === 'REGEX' ? 'REGEX' : 'EXECUTABLE',
        pattern: (rule.pattern || '').trim(),
        description: (rule.description || '').trim(),
        revision: Number.isFinite(Number(rule.revision)) ? Number(rule.revision) : 1 + index
    })).filter(rule => rule.pattern);
};

GLaDOSConsole.prototype.readCommandRuleForm = function () {
    return {
        name: document.getElementById('ruleNameInput').value.trim(),
        matchType: document.getElementById('ruleMatchTypeInput').value,
        pattern: document.getElementById('rulePatternInput').value.trim(),
        description: document.getElementById('ruleDescriptionInput').value.trim()
    };
};

GLaDOSConsole.prototype.clearCommandRuleForm = function () {
    ['ruleNameInput', 'rulePatternInput', 'ruleDescriptionInput'].forEach((id) => {
        const el = document.getElementById(id);
        if (el) el.value = '';
    });
    document.getElementById('ruleMatchTypeInput').value = 'EXECUTABLE';
    this._editingCommandRuleId = null;
    const updateBtn = document.getElementById('updateCommandRuleBtn');
    const cancelBtn = document.getElementById('cancelCommandRuleEditBtn');
    const addBtn = document.getElementById('addCommandRuleBtn');
    if (updateBtn) updateBtn.style.display = 'none';
    if (cancelBtn) cancelBtn.style.display = 'none';
    if (addBtn) addBtn.style.display = '';
};

GLaDOSConsole.prototype.startEditCommandRule = function (ruleId) {
    const rule = (this._commandRules || []).find(item => item.id === ruleId);
    if (!rule) return;
    this._editingCommandRuleId = ruleId;
    document.getElementById('ruleNameInput').value = rule.name || '';
    document.getElementById('ruleMatchTypeInput').value = rule.matchType === 'REGEX' ? 'REGEX' : 'EXECUTABLE';
    document.getElementById('rulePatternInput').value = rule.pattern || '';
    document.getElementById('ruleDescriptionInput').value = rule.description || '';
    document.getElementById('updateCommandRuleBtn').style.display = '';
    document.getElementById('cancelCommandRuleEditBtn').style.display = '';
    document.getElementById('addCommandRuleBtn').style.display = 'none';
    document.getElementById('ruleNameInput').focus();
};

GLaDOSConsole.prototype.saveCommandRule = function () {
    const form = this.readCommandRuleForm();
    if (!form.pattern) {
        document.getElementById('rulePatternInput').classList.add('input-invalid');
        this.showToast('请填写匹配内容', 'warning');
        return;
    }
    if (form.matchType === 'REGEX' && form.pattern.length > 256) {
        this.showToast('正则匹配表达式过长（上限 256 字符）', 'warning');
        return;
    }
    if (this._editingCommandRuleId) {
        this._commandRules = (this._commandRules || []).map((rule) => rule.id === this._editingCommandRuleId
            ? Object.assign({}, rule, form, { revision: (Number(rule.revision) || 1) + 1 })
            : rule);
    } else {
        this._commandRules = (this._commandRules || []).concat([Object.assign({
            id: 'rule-' + Date.now().toString(36) + '-' + Math.random().toString(36).slice(2, 8),
            enabled: true,
            revision: 1
        }, form)]);
    }
    this.clearCommandRuleForm();
    this.renderCommandRules();
};

/** 本地测试匹配：只分析输入，不执行命令、不调用模型（§7.2）。 */
GLaDOSConsole.prototype.testCommandRuleMatch = async function () {
    const input = document.getElementById('ruleTestInput');
    const result = document.getElementById('ruleTestResult');
    if (!input || !result) return;
    const command = input.value.trim();
    if (!command) {
        result.textContent = '请先输入一条命令';
        return;
    }
    try {
        const response = await this.authFetch('/api/security/rules/preview', {
            method: 'POST',
            headers: { 'Content-Type': 'application/json' },
            body: JSON.stringify({ command, rules: this.collectCommandRules() })
        });
        if (!response.ok) throw new Error('HTTP ' + response.status);
        const data = await response.json();
        const hits = Array.isArray(data.matchedRules) ? data.matchedRules : [];
        const classification = data.classification || 'UNKNOWN';
        if (!hits.length) {
            result.textContent = `未命中规则；命令分类：${classification === 'LOW_RISK' ? '低风险' : '高影响或未知'}`;
        } else {
            const names = hits.map(hit => hit.ruleName || hit.ruleId).join('、');
            result.textContent = `命中 ${hits.length} 条规则：${names}；命令分类：${classification === 'LOW_RISK' ? '低风险' : '高影响或未知'}`;
        }
    } catch (error) {
        result.textContent = '测试匹配失败，请稍后重试';
        GLaDOSLogger.error('Rule preview failed', error);
    }
};

/** 审计模型下拉：复用已配置模型列表；selectedModel 为已保存的路由名，用于回显。 */
GLaDOSConsole.prototype.populateAuditAiModels = function (selectedModel) {
    const select = document.getElementById('cfgAuditAiModel');
    if (!select) return;
    const models = Array.isArray(this.models) ? this.models : [];
    const current = selectedModel || select.value;
    select.innerHTML = '';
    const placeholder = document.createElement('option');
    placeholder.value = '';
    placeholder.textContent = models.length ? '请选择模型' : '尚未配置可用模型，请先在“模型”页登记';
    select.appendChild(placeholder);
    models.forEach((model) => {
        const option = document.createElement('option');
        option.value = model.name || model.model || '';
        option.textContent = (model.name || model.model || '') + (model.provider ? `（${model.provider}）` : '');
        select.appendChild(option);
    });
    if (current) {
        select.value = current;
        // 已保存的模型可能已被删除：此时回到占位项，而不是显示成空白。
        if (select.selectedIndex < 0) select.value = '';
    }
};

GLaDOSConsole.prototype.updateAuditAiUIBinding = function () {
    const enabled = document.getElementById('cfgAuditAiEnabled')?.checked === true;
    const group = document.getElementById('auditAiModelGroup');
    if (group) group.style.display = enabled ? '' : 'none';
    const details = document.getElementById('auditAiDetails');
    if (details) details.open = enabled;
    const summary = document.getElementById('auditAiSummary');
    if (summary) summary.textContent = enabled
        ? `已开启${document.getElementById('cfgAuditAiModel')?.value ? ' · 已选择模型' : ' · 尚未选择模型'}`
        : '未开启';
    this.updateManualAuditHint();
    this.updateSecuritySummary();
};

/** 手动模式 + AI 代审开启时的提示（§4.1）。 */
GLaDOSConsole.prototype.updateManualAuditHint = function () {
    const hint = document.getElementById('manualAuditHint');
    if (!hint) return;
    const manual = document.querySelector('input[name="cfgApprovalMode"]:checked')?.value === 'MANUAL';
    const auditEnabled = document.getElementById('cfgAuditAiEnabled')?.checked === true;
    hint.style.display = manual && auditEnabled ? '' : 'none';
};

/** 用户主动触发的审计模型连接测试（提示会消耗 Token）。 */
GLaDOSConsole.prototype.testAuditAiConnection = async function () {
    const model = document.getElementById('cfgAuditAiModel')?.value;
    const result = document.getElementById('auditAiTestResult');
    const showResult = (text, state) => {
        if (!result) return;
        result.textContent = text;
        result.classList.remove('audit-probe-ok', 'audit-probe-fail');
        if (state) result.classList.add(state === 'ok' ? 'audit-probe-ok' : 'audit-probe-fail');
    };
    if (!model) {
        showResult('请先选择审计模型', 'fail');
        return;
    }
    showResult('正在测试审计模型连接...', null);
    try {
        const response = await this.authFetch('/api/security/audit-ai/probe', {
            method: 'POST',
            headers: { 'Content-Type': 'application/json' },
            body: JSON.stringify({ model })
        });
        const data = await response.json().catch(() => ({}));
        // 失败时服务端返回 502 + 原因，按 data.ok 判断而不是状态码，避免丢掉具体原因。
        if (data.ok) {
            // 模型正文只是探测回显，可能是“好的”等任意内容，不应冒充界面状态文案。
            showResult(`连接正常（${data.latencyMs} ms），模型已响应`, 'ok');
        } else {
            showResult(`连接失败：${data.message || data.errorCode || data.error || ('HTTP ' + response.status)}`, 'fail');
        }
    } catch (error) {
        showResult('连接测试失败：' + (error.message || '请检查模型配置'), 'fail');
    }
};

GLaDOSConsole.prototype.bindCommandRuleEvents = function () {
    const addBtn = document.getElementById('addCommandRuleBtn');
    const updateBtn = document.getElementById('updateCommandRuleBtn');
    const cancelBtn = document.getElementById('cancelCommandRuleEditBtn');
    const testBtn = document.getElementById('testCommandRuleBtn');
    const auditToggle = document.getElementById('cfgAuditAiEnabled');
    const auditTestBtn = document.getElementById('testAuditAiBtn');
    if (addBtn) addBtn.addEventListener('click', () => this.saveCommandRule());
    if (updateBtn) updateBtn.addEventListener('click', () => this.saveCommandRule());
    if (cancelBtn) cancelBtn.addEventListener('click', () => this.clearCommandRuleForm());
    if (testBtn) testBtn.addEventListener('click', () => this.testCommandRuleMatch());
    if (auditToggle) auditToggle.addEventListener('change', () => this.updateAuditAiUIBinding());
    if (auditTestBtn) auditTestBtn.addEventListener('click', () => this.testAuditAiConnection());
    document.querySelectorAll('input[name="cfgApprovalMode"]').forEach((radio) => {
        radio.addEventListener('change', () => {
            this.updateManualAuditHint();
            this.updateSecuritySummary();
        });
    });
    document.querySelectorAll('input[name="cfgFileAccess"]').forEach((radio) => {
        radio.addEventListener('change', () => this.updateSecuritySummary());
    });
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
