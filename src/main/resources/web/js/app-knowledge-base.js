// GLaDOS Web Console - Knowledge Base Module (2.6.x 本地知识库与向量库对接，§6.6 修订设计)

GLaDOSConsole.prototype.loadKnowledgeBasePage = async function () {
    this.bindKnowledgeBaseStaticControls();
    // 类型描述符要先于表单渲染拿到，否则字段渲染无从下手；store 配置依赖它渲染动态字段。
    await this.loadKnowledgeBaseStoreTypes();
    await this.loadKnowledgeBaseStoreConfig();
    // 必须等 embedding 配置落地，否则折叠判定会把“已配置”误读成“未配置”。
    await this.loadKnowledgeBaseEmbeddingConfig();
    // 知识库列表是否可创建/可用依赖 status 接口返回的 _kbUsable，必须等它落地后再加载列表，
    // 否则并发请求下 _kbUsable 还是 undefined，列表会被误判为"尚未就绪"。
    await this.loadKnowledgeBaseStatus();
    // 折叠状态要等两份配置都落地后再定：未配置完成必须展开（配置是前置条件）。
    this.applyKnowledgeBaseConfigCollapse(this.resolveKnowledgeBaseConfigCollapse());
    await this.loadKnowledgeBaseList();
    // 同步检查配置与列表无依赖，放最后加载，避免拖慢首屏
    await this.loadKnowledgeBaseSyncCheck();
};

// partial 每次导航都会重新注入 DOM，元素级绑定必须每次重挂，不依赖一次性标记。
GLaDOSConsole.prototype.bindKnowledgeBaseStaticControls = function () {
    const bind = (id, handler) => {
        const el = document.getElementById(id);
        if (el) el.onclick = handler;
    };
    bind('kbStoreSaveBtn', () => this.saveKnowledgeBaseStoreConfig());
    bind('kbStoreTestBtn', () => this.testOrSaveAndTestKnowledgeBaseStore());
    bind('kbEmbeddingSaveBtn', () => this.saveKnowledgeBaseEmbeddingConfig());
    bind('kbEmbeddingTestBtn', () => this.testOrSaveAndTestKnowledgeBaseEmbedding());
    bind('kbEmbeddingApiKeyToggle', () => this.toggleKnowledgeBaseSecretVisibility('kbEmbeddingApiKey'));
    bind('kbCreateBaseBtn', () => this.showCreateKnowledgeBaseModal());
    bind('kbRefreshBtn', () => this.loadKnowledgeBaseList());
    bind('kbConfigToggle', () => this.toggleKnowledgeBaseConfig());
    bind('kbSyncSaveBtn', () => this.saveKnowledgeBaseSyncCheck());
    bind('kbSyncRunBtn', () => this.runKnowledgeBaseSyncCheck());
    // 配置加密分享入口（模块独立加载，方法存在性由 app-share-config.js 保证）
    if (typeof this.bindShareConfigControls === 'function') this.bindShareConfigControls();

    const typeSelect = document.getElementById('kbStoreType');
    if (typeSelect) typeSelect.onchange = () => this.onKnowledgeBaseStoreTypeChange();
    bind('kbStoreSwitchGo', () => this.confirmKnowledgeBaseStoreTypeSwitch());
    bind('kbStoreSwitchCancel', () => this.cancelKnowledgeBaseStoreTypeSwitch());

    // 字段变化时标记"有未保存修改"，驱动测试按钮文案在 保存并测试/测试连接 间切换。
    const markDirty = (ids, flagName) => {
        ids.forEach((id) => {
            const el = document.getElementById(id);
            if (el) el.oninput = () => { this[flagName] = true; this.refreshKnowledgeBaseTestButtonLabels(); };
        });
    };
    markDirty(['kbEmbeddingBaseUrl', 'kbEmbeddingApiKey', 'kbEmbeddingModel', 'kbEmbeddingDimension'], '_kbEmbeddingDirty');
};

GLaDOSConsole.prototype.toggleKnowledgeBaseSecretVisibility = function (inputId) {
    const input = document.getElementById(inputId);
    if (!input) return;
    input.type = input.type === 'password' ? 'text' : 'password';
};

GLaDOSConsole.prototype.refreshKnowledgeBaseTestButtonLabels = function () {
    const storeBtn = document.getElementById('kbStoreTestBtn');
    if (storeBtn) storeBtn.textContent = this._kbStoreDirty ? '保存并测试' : '测试连接';
    const embeddingBtn = document.getElementById('kbEmbeddingTestBtn');
    if (embeddingBtn) embeddingBtn.textContent = this._kbEmbeddingDirty ? '保存并测试' : '测试连接';
};

// ==================== 就绪状态条 §6.6.4 ====================

GLaDOSConsole.prototype.loadKnowledgeBaseStatus = async function () {
    try {
        const response = await this.guardedRequest('kb:status', '/api/knowledge-base/status');
        if (!response || !response.ok) return;
        const data = await response.json();
        this.renderKnowledgeBaseReadiness(data);
    } catch (error) {
        GLaDOSLogger.error('Failed to load knowledge base status:', error);
    }
};

// state: 'ready' 绿点 / 'error' 红点 / 'idle' 灰点（未配置、未启用不是错误，§6.6.4）。
// gotoInputId 非空时追加「去配置」，滚动到对应配置卡并聚焦首个输入框。
GLaDOSConsole.prototype.setKnowledgeBaseReadinessItem = function (id, state, text, detail, gotoInputId) {
    const el = document.getElementById(id);
    if (!el) return;
    el.classList.remove('is-ready', 'is-error');
    if (state === 'ready') el.classList.add('is-ready');
    if (state === 'error') el.classList.add('is-error');
    const textEl = el.querySelector('.kb-readiness-text');
    if (textEl) textEl.textContent = text;
    el.title = detail || '';
    el.querySelector('.kb-readiness-link')?.remove();
    if (gotoInputId) {
        const link = document.createElement('button');
        link.type = 'button';
        link.className = 'kb-readiness-link';
        link.textContent = '去配置';
        link.onclick = () => {
            const input = document.getElementById(gotoInputId);
            if (!input) return;
            // 折叠时先展开再聚焦，否则 hidden 面板里的输入框拿不到焦点。
            const wasCollapsed = this._kbConfigCollapsed === true;
            if (wasCollapsed) this.applyKnowledgeBaseConfigCollapse(false);
            const focusTarget = () => {
                input.scrollIntoView({ behavior: 'smooth', block: 'center' });
                input.focus({ preventScroll: true });
            };
            if (wasCollapsed) {
                window.setTimeout(focusTarget, 0);
            } else {
                focusTarget();
            }
        };
        el.appendChild(link);
    }
};

GLaDOSConsole.prototype.renderKnowledgeBaseReadiness = function (data) {
    const describe = (configured, test, readyText, gotoInputId) => {
        if (!configured) return ['idle', '未配置', '', gotoInputId];
        if (test && !test.ok) return ['error', '连接失败', test.error, null];
        if (test && test.ok) return ['ready', readyText(test), '', null];
        return ['ready', '已配置', '', null];
    };
    // 第一项是默认能力本身：只要知识库功能启用就是绿的，与有没有配置向量库无关。
    const localCount = Number.isInteger(data.localBaseCount) ? data.localBaseCount : null;
    this.setKnowledgeBaseReadinessItem('kbReadinessLocal',
        data.usable ? 'ready' : 'idle',
        data.usable
            ? (localCount && localCount > 0 ? `已启用 · ${localCount} 个库` : '已启用')
            : '已关闭',
        data.usable ? '不调用任何模型，按关键词精确匹配' : '知识库功能未启用');
    this.setKnowledgeBaseReadinessItem('kbReadinessStore',
        ...describe(data.storeConfigured, this._kbStoreTest, () => '已连接', this.knowledgeBaseStoreUrlFieldDomId()));
    this.setKnowledgeBaseReadinessItem('kbReadinessEmbedding',
        ...describe(data.embeddingConfigured, this._kbEmbeddingTest,
            (t) => (t.dimension ? `已就绪 · ${t.dimension} 维` : '已就绪'), 'kbEmbeddingBaseUrl'));
    this.setKnowledgeBaseReadinessItem('kbReadinessAgentTool',
        data.agentToolRegistered ? 'ready' : 'idle',
        data.agentToolRegistered ? '已启用' : (data.usable ? '知识库已启用，重启 GLaDOS 后工具生效' : '知识库未启用'),
        data.agentToolRegistered ? '对话中可调用 knowledge_base_search / read / list' : '');
    this._kbUsable = !!data.usable;
    this._kbVectorReady = !!data.vectorReady;
    this.refreshKnowledgeBaseCreateButtonState();
};

GLaDOSConsole.prototype.refreshKnowledgeBaseCreateButtonState = function () {
    const btn = document.getElementById('kbCreateBaseBtn');
    if (!btn) return;
    // 建库不再依赖向量配置：默认的本地索引零配置可用（3.0.x），只有选「向量库」时才需要。
    btn.disabled = false;
    btn.title = this._kbVectorReady ? '' : '默认创建本地索引库；需要语义检索时可在连接配置里启用向量库';
};

// ==================== 连接配置折叠 §6.6.7 ====================
// 连接配置是低频操作，配置完成后默认折叠成一行摘要；未配置完成时必须展开。
// 用户手动展开/收起会被记住；保存成功后若两项都齐备，自动收起。

GLaDOSConsole.KB_CONFIG_COLLAPSE_KEY = 'glados_kb_config_collapsed';

GLaDOSConsole.prototype.knowledgeBaseConfigReady = function () {
    const storeReady = !!(this._kbStoreConfig && this._kbStoreConfig.configured);
    const embeddingReady = !!(this._kbEmbeddingConfig && this._kbEmbeddingConfig.configured);
    return storeReady && embeddingReady;
};

/**
 * 决定进入页面时是否折叠：连接配置是**可选的高级能力**（本地索引零配置可用），
 * 因此默认折叠——首屏应该让给知识库列表，而不是一进来就看到空白的向量库配置卡。
 * 只有用户上次手动展开过（saved === '0'）才保持展开。
 */
GLaDOSConsole.prototype.resolveKnowledgeBaseConfigCollapse = function () {
    try {
        const saved = window.localStorage.getItem(GLaDOSConsole.KB_CONFIG_COLLAPSE_KEY);
        if (saved === '0') return false;
    } catch (error) {
        // 隐私模式/禁用 localStorage 时退回默认折叠即可，不影响功能。
    }
    return true;
};

/**
 * 应用折叠状态。persist 只在用户显式操作时为 true，页面自动判定不写存储。
 */
GLaDOSConsole.prototype.applyKnowledgeBaseConfigCollapse = function (collapsed, options) {
    const toggle = document.getElementById('kbConfigToggle');
    const panel = document.getElementById('kbConfigPanel');
    if (!toggle || !panel) return;
    const nextCollapsed = !!collapsed;
    this._kbConfigCollapsed = nextCollapsed;
    toggle.setAttribute('aria-expanded', String(!nextCollapsed));
    toggle.classList.toggle('is-open', !nextCollapsed);
    panel.hidden = nextCollapsed;
    this.renderKnowledgeBaseConfigSummary();
    if (options && options.persist) {
        try {
            window.localStorage.setItem(GLaDOSConsole.KB_CONFIG_COLLAPSE_KEY, nextCollapsed ? '1' : '0');
        } catch (error) {
            // 忽略存储失败：折叠状态仍在本次会话内生效。
        }
    }
};

GLaDOSConsole.prototype.toggleKnowledgeBaseConfig = function () {
    this.applyKnowledgeBaseConfigCollapse(!this._kbConfigCollapsed, { persist: true });
};

/**
 * 保存成功后：两项配置都齐备才自动收起，避免用户刚配完一半就被藏起来。
 */
GLaDOSConsole.prototype.collapseKnowledgeBaseConfigAfterSave = function () {
    if (this.knowledgeBaseConfigReady()) {
        this.applyKnowledgeBaseConfigCollapse(true);
    }
};

/**
 * 折叠状态下也要能看出配的是什么：类型 + 主机 / 模型 + 维度。
 * 只读已加载的配置，不额外发请求。
 */
GLaDOSConsole.prototype.renderKnowledgeBaseConfigSummary = function () {
    const summary = document.getElementById('kbConfigSummary');
    if (!summary) return;
    const parts = [];

    const store = this._kbStoreConfig;
    if (store && store.configured) {
        const typeName = this.knowledgeBaseStoreDisplayName(store.type);
        let host = '';
        try {
            host = new URL(store.url).host;
        } catch (error) {
            host = store.url || '';
        }
        parts.push(host ? `${typeName} · ${host}` : typeName);
    } else {
        parts.push('向量库未配置');
    }

    const embedding = this._kbEmbeddingConfig;
    if (embedding && embedding.configured) {
        const dimension = embedding.dimension > 0 ? ` · ${embedding.dimension} 维` : '';
        parts.push(`${embedding.model || '向量化模型'}${dimension}`);
    } else {
        parts.push('向量化模型未配置');
    }

    summary.textContent = parts.join('　|　');
};

// ==================== 向量库配置 §6.6.5 ====================

// 分组枚举名（StoreGroup.java）→ optgroup 中文标签。
GLaDOSConsole.KB_STORE_GROUP_LABELS = {
    SELF_HOSTED: '开源自建',
    CLOUD: '云托管',
    SEARCH_ENGINE: '搜索引擎'
};

/** 字段 key（如 "options.database"）转可用作 DOM id 的后缀："options.database" → "options_database"。 */
GLaDOSConsole.prototype.knowledgeBaseFieldDomKey = function (key) {
    return String(key).replace(/[^A-Za-z0-9]/g, '_');
};

GLaDOSConsole.prototype.findKnowledgeBaseStoreDescriptor = function (type) {
    return (this._kbStoreTypes || []).find((t) => t.type === type) || null;
};

GLaDOSConsole.prototype.knowledgeBaseStoreDisplayName = function (type) {
    const descriptor = this.findKnowledgeBaseStoreDescriptor(type);
    return descriptor ? descriptor.displayName : (type || '向量库');
};

// 就绪状态条「去配置」要落到当前类型描述符里 key 为 "url" 的动态字段；没有则退回类型下拉本身。
GLaDOSConsole.prototype.knowledgeBaseStoreUrlFieldDomId = function () {
    const type = (this._kbStoreConfig && this._kbStoreConfig.type) || 'qdrant';
    const descriptor = this.findKnowledgeBaseStoreDescriptor(type);
    const urlField = descriptor ? (descriptor.fields || []).find((f) => f.key === 'url') : null;
    return urlField ? ('kbStoreField_' + this.knowledgeBaseFieldDomKey(urlField.key)) : 'kbStoreType';
};

/** 拉取全部已注册向量库类型描述符，渲染类型下拉（按 group 分 optgroup）。 */
GLaDOSConsole.prototype.loadKnowledgeBaseStoreTypes = async function () {
    try {
        const response = await this.guardedRequest('kb:store-types', '/api/knowledge-base/store/types');
        if (!response || !response.ok) return;
        this._kbStoreTypes = await response.json();
        this.renderKnowledgeBaseStoreTypeOptions();
    } catch (error) {
        GLaDOSLogger.error('Failed to load knowledge base store types:', error);
    }
};

GLaDOSConsole.prototype.renderKnowledgeBaseStoreTypeOptions = function () {
    const select = document.getElementById('kbStoreType');
    if (!select) return;
    const types = this._kbStoreTypes || [];
    const groups = new Map();
    types.forEach((t) => {
        if (!groups.has(t.group)) groups.set(t.group, []);
        groups.get(t.group).push(t);
    });
    select.innerHTML = Array.from(groups.entries()).map(([group, items]) => {
        const label = GLaDOSConsole.KB_STORE_GROUP_LABELS[group] || group;
        const options = items.map((t) =>
            `<option value="${this.escapeHtml(t.type)}">${this.escapeHtml(t.displayName)}</option>`).join('');
        return `<optgroup label="${this.escapeHtml(label)}">${options}</optgroup>`;
    }).join('');
};

GLaDOSConsole.prototype.loadKnowledgeBaseStoreConfig = async function () {
    try {
        const response = await this.guardedRequest('kb:store', '/api/knowledge-base/store');
        if (!response || !response.ok) return;
        const data = await response.json();
        this._kbStoreConfig = data;
        this._kbDisplayedStoreType = data.type || 'qdrant';
        const select = document.getElementById('kbStoreType');
        if (select) select.value = data.type || 'qdrant';
        this.renderKnowledgeBaseStoreFields(data.type, data);
        this.renderKnowledgeBaseCapabilityHints(data.type);
        const badge = document.getElementById('kbStoreStatusBadge');
        badge.textContent = data.configured ? '已配置' : '未配置';
        badge.className = 'badge ' + (data.configured ? 'badge-success' : 'badge-disabled');
        this._kbStoreDirty = false;
        this.refreshKnowledgeBaseTestButtonLabels();
        this.renderKnowledgeBaseConfigSummary();
    } catch (error) {
        GLaDOSLogger.error('Failed to load knowledge base store config:', error);
    }
};

/**
 * 按描述符 fields 动态渲染配置字段（§4.12）：TEXT/URL → input，SECRET → password
 * + 已保存掩码占位，SELECT → select，NUMBER → number input，help → form-hint。
 * HTML 里不再写死任何类型的字段。
 */
GLaDOSConsole.prototype.renderKnowledgeBaseStoreFields = function (type, values) {
    const container = document.getElementById('kbStoreFields');
    if (!container) return;
    const descriptor = this.findKnowledgeBaseStoreDescriptor(type);
    const fields = descriptor ? descriptor.fields : [];
    const currentValues = values || {};

    container.innerHTML = fields.map((field) => {
        const domKey = this.knowledgeBaseFieldDomKey(field.key);
        const id = 'kbStoreField_' + domKey;
        const value = this.knowledgeBaseResolveFieldValue(field.key, currentValues);
        const requiredMark = field.required ? ' *' : '';
        const help = field.help ? `<span class="form-hint">${this.escapeHtml(field.help)}</span>` : '';
        const labelHtml = `<label for="${id}">${this.escapeHtml(field.label)}${requiredMark}</label>`;

        if (field.kind === 'SECRET') {
            const placeholder = value ? '已保存，留空保持不变' : '留空保持不变';
            return `
                <div class="form-group" data-kb-field-key="${this.escapeHtml(field.key)}">
                    ${labelHtml}
                    <div class="kb-secret-row">
                        <input type="password" class="form-control" id="${id}" placeholder="${this.escapeHtml(placeholder)}" />
                        <button type="button" class="btn btn-secondary btn-sm kb-secret-toggle" data-kb-secret-toggle="${id}" aria-label="显示/隐藏${this.escapeHtml(field.label)}">👁</button>
                    </div>
                    ${help}
                </div>`;
        }
        if (field.kind === 'SELECT') {
            const choices = field.choices || [];
            const selectedValue = value || field.defaultValue || '';
            const options = choices.map((choice) =>
                `<option value="${this.escapeHtml(choice)}"${choice === selectedValue ? ' selected' : ''}>${this.escapeHtml(choice)}</option>`).join('');
            return `
                <div class="form-group" data-kb-field-key="${this.escapeHtml(field.key)}">
                    ${labelHtml}
                    <select class="form-control" id="${id}">${options}</select>
                    ${help}
                </div>`;
        }
        if (field.kind === 'NUMBER') {
            return `
                <div class="form-group" data-kb-field-key="${this.escapeHtml(field.key)}">
                    ${labelHtml}
                    <input type="number" class="form-control" id="${id}" value="${this.escapeHtml(value || field.defaultValue || '')}" min="1" />
                    ${help}
                </div>`;
        }
        // TEXT / URL
        const inputType = field.kind === 'URL' ? 'url' : 'text';
        return `
            <div class="form-group" data-kb-field-key="${this.escapeHtml(field.key)}">
                ${labelHtml}
                <input type="${inputType}" class="form-control" id="${id}" value="${this.escapeHtml(value || field.defaultValue || '')}" />
                ${help}
            </div>`;
    }).join('');

    // 新渲染出的字段：挂上"标记为未保存"与密钥显隐切换（partial 重注入坑同理，动态字段每次渲染都要重挂）。
    fields.forEach((field) => {
        const domKey = this.knowledgeBaseFieldDomKey(field.key);
        const id = 'kbStoreField_' + domKey;
        const input = document.getElementById(id);
        if (input) input.oninput = () => { this._kbStoreDirty = true; this.refreshKnowledgeBaseTestButtonLabels(); };
    });
    container.querySelectorAll('[data-kb-secret-toggle]').forEach((btn) => {
        btn.onclick = () => this.toggleKnowledgeBaseSecretVisibility(btn.dataset.kbSecretToggle);
    });
};

/** 字段 key 可能是顶层键（url/apiKey/collectionPrefix）或 "options.xxx"。 */
GLaDOSConsole.prototype.knowledgeBaseResolveFieldValue = function (key, source) {
    if (key.startsWith('options.')) {
        const optionKey = key.substring('options.'.length);
        return source.options ? source.options[optionKey] : undefined;
    }
    return source[key];
};

/** 能力提示行（§4.12，只读小字）：readAfterWrite=false / scroll=false / maxTopK<100。 */
GLaDOSConsole.prototype.renderKnowledgeBaseCapabilityHints = function (type) {
    const container = document.getElementById('kbStoreCapabilityHints');
    if (!container) return;
    const descriptor = this.findKnowledgeBaseStoreDescriptor(type);
    if (!descriptor) { container.innerHTML = ''; return; }
    const caps = descriptor.capabilities || {};
    const hints = [];
    if (caps.readAfterWrite === false) hints.push('写入后约数秒可检索');
    if (caps.scroll === false) hints.push('关键词索引仅存本地');
    if (typeof caps.maxTopK === 'number' && caps.maxTopK < 100) hints.push(`单次最多返回 ${caps.maxTopK} 条`);
    container.innerHTML = hints.map((text) =>
        `<span class="kb-capability-hint">· ${this.escapeHtml(text)}</span>`).join('');
};

/**
 * 切换类型（§4.12）：卡片内就地确认条，绝不用 customConfirm——它复用唯一的 #modal
 * 并会 hideModal，从弹窗里调用会抹掉当前表单（项目约束）。知识库数量为 0 时无影响，
 * 直接切换不弹确认。取消则下拉回滚到原类型。
 */
GLaDOSConsole.prototype.onKnowledgeBaseStoreTypeChange = function () {
    const select = document.getElementById('kbStoreType');
    if (!select) return;
    const newType = select.value;
    // 对比"当前渲染的类型"而非"已保存类型"：A→B 再切回 A 时两者不相等（当前渲染的是 B），
    // 必须继续走下去重渲染字段，否则会误判为无变化而提前 return，留着 B 的空字段不还原。
    const displayedType = this._kbDisplayedStoreType || (this._kbStoreConfig && this._kbStoreConfig.type) || 'qdrant';
    if (newType === displayedType) return;

    const kbCount = Array.isArray(this._kbBasesCache) ? this._kbBasesCache.length : 0;
    if (kbCount <= 0) {
        this.applyKnowledgeBaseStoreTypeChange(newType);
        return;
    }

    this._kbPendingStoreType = newType;
    const bar = document.getElementById('kbStoreSwitchConfirm');
    const text = document.getElementById('kbStoreSwitchConfirmText');
    if (text) {
        text.textContent = `切换后当前 ${kbCount} 个知识库将不可见，数据保留在原库，切回即恢复。`;
    }
    if (bar) bar.hidden = false;
};

GLaDOSConsole.prototype.confirmKnowledgeBaseStoreTypeSwitch = function () {
    const newType = this._kbPendingStoreType;
    this.hideKnowledgeBaseStoreSwitchConfirm();
    if (newType) this.applyKnowledgeBaseStoreTypeChange(newType);
};

GLaDOSConsole.prototype.cancelKnowledgeBaseStoreTypeSwitch = function () {
    const select = document.getElementById('kbStoreType');
    const prevType = (this._kbStoreConfig && this._kbStoreConfig.type) || 'qdrant';
    if (select) select.value = prevType;
    this.hideKnowledgeBaseStoreSwitchConfirm();
};

GLaDOSConsole.prototype.hideKnowledgeBaseStoreSwitchConfirm = function () {
    this._kbPendingStoreType = null;
    const bar = document.getElementById('kbStoreSwitchConfirm');
    if (bar) bar.hidden = true;
};

/**
 * 切换到新类型：重渲染字段与能力提示。若切回的正是已保存的类型（比如 A→B 又切回 A），
 * 要用 this._kbStoreConfig 回填已保存值，否则 url/前缀/密钥占位全部被清空——
 * 这不是"新类型待填写"，而是已保存配置的原样展示。
 */
GLaDOSConsole.prototype.applyKnowledgeBaseStoreTypeChange = function (newType) {
    const savedType = this._kbStoreConfig && this._kbStoreConfig.type;
    const values = (newType === savedType) ? this._kbStoreConfig : {};
    this.renderKnowledgeBaseStoreFields(newType, values);
    this.renderKnowledgeBaseCapabilityHints(newType);
    this._kbDisplayedStoreType = newType;
    this._kbStoreDirty = (newType !== savedType);
    this.refreshKnowledgeBaseTestButtonLabels();
};

/** 读取当前表单草稿，组装为后端契约 {type,url,apiKey,collectionPrefix,options}。 */
GLaDOSConsole.prototype.collectKnowledgeBaseStorePayload = function () {
    const select = document.getElementById('kbStoreType');
    const type = select ? select.value : 'qdrant';
    const descriptor = this.findKnowledgeBaseStoreDescriptor(type);
    const fields = descriptor ? descriptor.fields : [];
    const data = { type, options: {} };
    fields.forEach((field) => {
        const domKey = this.knowledgeBaseFieldDomKey(field.key);
        const input = document.getElementById('kbStoreField_' + domKey);
        if (!input) return;
        const rawValue = input.value;
        const value = field.kind === 'NUMBER' ? rawValue : (typeof rawValue === 'string' ? rawValue.trim() : rawValue);
        if (field.kind === 'SECRET' && !value) return; // 留空保持不变
        if (field.key.startsWith('options.')) {
            data.options[field.key.substring('options.'.length)] = String(value);
        } else {
            data[field.key] = value;
        }
    });
    return data;
};

GLaDOSConsole.prototype.saveKnowledgeBaseStoreConfig = async function () {
    const result = document.getElementById('kbStoreTestResult');
    const saveBtn = document.getElementById('kbStoreSaveBtn');
    const data = this.collectKnowledgeBaseStorePayload();
    if (saveBtn) { saveBtn.disabled = true; saveBtn.textContent = '保存中…'; }
    try {
        const response = await this.authFetch('/api/knowledge-base/store', {
            method: 'PUT',
            headers: { 'Content-Type': 'application/json' },
            body: JSON.stringify(data)
        });
        if (response.ok) {
            this.showToast('向量库配置已保存', 'success');
            this._kbStoreTest = null; // 配置已变，上次测试结果作废
            await this.loadKnowledgeBaseStoreConfig();
            await this.loadKnowledgeBaseStatus();
            // 两项都配齐后自动收起，正是“配置完成后折叠”的落点。
            this.collapseKnowledgeBaseConfigAfterSave();
            return true;
        }
        const err = await response.json();
        this.showToast('保存失败：' + (err.error || response.status), 'error');
        if (result) { result.textContent = '✗ ' + (err.error || '保存失败'); result.className = 'form-hint kb-test-result is-error'; }
        return false;
    } catch (error) {
        GLaDOSLogger.error('Failed to save knowledge base store config:', error);
        this.showToast('保存失败：' + (error.message || '请稍后重试'), 'error');
        return false;
    } finally {
        if (saveBtn) { saveBtn.disabled = false; saveBtn.textContent = '保存'; }
    }
};

GLaDOSConsole.prototype.testOrSaveAndTestKnowledgeBaseStore = async function () {
    await this.testKnowledgeBaseStoreConnection();
};

/** 测试连接发送当前表单草稿（§4.11 POST /store/test 支持未保存草稿），不要求先保存。 */
GLaDOSConsole.prototype.testKnowledgeBaseStoreConnection = async function () {
    const result = document.getElementById('kbStoreTestResult');
    const btn = document.getElementById('kbStoreTestBtn');
    if (btn) { btn.disabled = true; btn.textContent = '测试中…'; }
    if (result) { result.textContent = ''; result.className = 'form-hint kb-test-result'; }
    try {
        const draft = this.collectKnowledgeBaseStorePayload();
        const response = await this.authFetch('/api/knowledge-base/store/test', {
            method: 'POST',
            headers: { 'Content-Type': 'application/json' },
            body: JSON.stringify(draft)
        });
        const data = await response.json();
        this._kbStoreTest = { ok: !!data.success, error: data.error || '' };
        if (data.success) {
            if (result) { result.textContent = `✓ 连接成功 · ${data.elapsedMs}ms`; result.className = 'form-hint kb-test-result is-success'; }
        } else if (result) {
            result.textContent = '✗ ' + (data.error || '连接失败');
            result.className = 'form-hint kb-test-result is-error';
        }
        await this.loadKnowledgeBaseStatus();
    } catch (error) {
        if (result) { result.textContent = '✗ ' + (error.message || '请稍后重试'); result.className = 'form-hint kb-test-result is-error'; }
    } finally {
        if (btn) { btn.disabled = false; btn.textContent = '测试连接'; }
    }
};

// ==================== Embedding 配置 §6.6.5 ====================

GLaDOSConsole.prototype.loadKnowledgeBaseEmbeddingConfig = async function () {
    try {
        const response = await this.guardedRequest('kb:embedding', '/api/knowledge-base/embedding');
        if (!response || !response.ok) return;
        const data = await response.json();
        this._kbEmbeddingConfig = data;
        document.getElementById('kbEmbeddingBaseUrl').value = data.baseUrl || '';
        document.getElementById('kbEmbeddingModel').value = data.model || '';
        document.getElementById('kbEmbeddingDimension').value = data.dimension > 0 ? data.dimension : '';
        document.getElementById('kbEmbeddingApiKey').value = '';
        document.getElementById('kbEmbeddingApiKey').placeholder = data.apiKey ? '已保存，留空保持不变' : '留空保持不变';
        document.getElementById('kbEmbeddingApiKeyCurrent').textContent = '';
        const badge = document.getElementById('kbEmbeddingStatusBadge');
        badge.textContent = data.configured ? '已配置' : '未配置';
        badge.className = 'badge ' + (data.configured ? 'badge-success' : 'badge-disabled');
        this._kbEmbeddingDirty = false;
        this.refreshKnowledgeBaseTestButtonLabels();
        this.renderKnowledgeBaseConfigSummary();
    } catch (error) {
        GLaDOSLogger.error('Failed to load knowledge base embedding config:', error);
    }
};

GLaDOSConsole.prototype.collectKnowledgeBaseEmbeddingPayload = function () {
    const baseUrl = document.getElementById('kbEmbeddingBaseUrl').value.trim();
    const apiKey = document.getElementById('kbEmbeddingApiKey').value.trim();
    const model = document.getElementById('kbEmbeddingModel').value.trim();
    const dimensionRaw = document.getElementById('kbEmbeddingDimension').value.trim();
    const data = { protocol: 'openai-compatible', baseUrl, model };
    if (apiKey) data.apiKey = apiKey;
    if (dimensionRaw) data.dimension = parseInt(dimensionRaw, 10);
    return data;
};

GLaDOSConsole.prototype.saveKnowledgeBaseEmbeddingConfig = async function () {
    const result = document.getElementById('kbEmbeddingTestResult');
    const saveBtn = document.getElementById('kbEmbeddingSaveBtn');
    const data = this.collectKnowledgeBaseEmbeddingPayload();
    if (saveBtn) { saveBtn.disabled = true; saveBtn.textContent = '保存中…'; }
    try {
        const response = await this.authFetch('/api/knowledge-base/embedding', {
            method: 'PUT',
            headers: { 'Content-Type': 'application/json' },
            body: JSON.stringify(data)
        });
        if (response.ok) {
            this.showToast('Embedding 配置已保存', 'success');
            this._kbEmbeddingTest = null; // 配置已变，上次测试结果作废
            await this.loadKnowledgeBaseEmbeddingConfig();
            await this.loadKnowledgeBaseStatus();
            this.collapseKnowledgeBaseConfigAfterSave();
            return true;
        }
        const err = await response.json();
        this.showToast('保存失败：' + (err.error || response.status), 'error');
        if (result) { result.textContent = '✗ ' + (err.error || '保存失败'); result.className = 'form-hint kb-test-result is-error'; }
        return false;
    } catch (error) {
        GLaDOSLogger.error('Failed to save knowledge base embedding config:', error);
        this.showToast('保存失败：' + (error.message || '请稍后重试'), 'error');
        return false;
    } finally {
        if (saveBtn) { saveBtn.disabled = false; saveBtn.textContent = '保存'; }
    }
};

GLaDOSConsole.prototype.testOrSaveAndTestKnowledgeBaseEmbedding = async function () {
    if (this._kbEmbeddingDirty) {
        const saved = await this.saveKnowledgeBaseEmbeddingConfig();
        if (!saved) return;
    }
    await this.testKnowledgeBaseEmbeddingConnection();
};

GLaDOSConsole.prototype.testKnowledgeBaseEmbeddingConnection = async function () {
    const result = document.getElementById('kbEmbeddingTestResult');
    const btn = document.getElementById('kbEmbeddingTestBtn');
    if (btn) { btn.disabled = true; btn.textContent = '测试中…'; }
    if (result) { result.textContent = ''; result.className = 'form-hint kb-test-result'; }
    try {
        const response = await this.authFetch('/api/knowledge-base/embedding/test', { method: 'POST' });
        const data = await response.json();
        this._kbEmbeddingTest = { ok: !!data.success, dimension: data.dimension, error: data.error || '' };
        if (data.success) {
            if (result) { result.textContent = `✓ 连接成功 · ${data.elapsedMs}ms · ${data.dimension} 维`; result.className = 'form-hint kb-test-result is-success'; }
        } else if (result) {
            result.textContent = '✗ ' + (data.error || '连接失败');
            result.className = 'form-hint kb-test-result is-error';
        }
        await this.loadKnowledgeBaseStatus();
    } catch (error) {
        if (result) { result.textContent = '✗ ' + (error.message || '请稍后重试'); result.className = 'form-hint kb-test-result is-error'; }
    } finally {
        if (btn) btn.disabled = false;
        this.refreshKnowledgeBaseTestButtonLabels();
    }
};

// ==================== 知识库管理区 §6.6.6 ====================

GLaDOSConsole.prototype.loadKnowledgeBaseList = async function () {
    const container = document.getElementById('kbBasesList');
    if (!this._kbUsable) {
        // usable 只表示"知识库功能是否启用"（3.0.x 起与向量库配置无关）。
        this.renderDataState(container, 'empty', {
            emptyTitle: '知识库未启用',
            emptyDetail: '知识库功能当前处于关闭状态，启用后即可建库并导入文档。'
        });
        return;
    }
    this.renderListLoading(container);
    try {
        const response = await this.guardedRequest('kb:bases', '/api/knowledge-base/bases');
        if (!response) return;
        if (!response.ok) {
            this.handleListLoadFailure(container, this.getHttpState(response), {
                detail: await this.getResponseErrorMessage(response, '知识库列表加载失败'),
                onRetry: () => this.loadKnowledgeBaseList()
            });
            return;
        }
        const bases = await response.json();
        this.renderKnowledgeBaseList(bases);
        this.markListDataLoaded(container);
    } catch (error) {
        GLaDOSLogger.error('Failed to load knowledge base list:', error);
        this.handleListLoadFailure(container, 'error', {
            detail: error.message,
            onRetry: () => this.loadKnowledgeBaseList()
        });
    }
};

GLaDOSConsole.prototype.renderKnowledgeBaseList = function (bases) {
    const container = document.getElementById('kbBasesList');
    const countBadge = document.getElementById('kbCountBadge');
    this._kbBasesCache = bases || [];
    if (countBadge) countBadge.textContent = bases && bases.length ? bases.length + ' 个' : '';
    if (!bases || bases.length === 0) {
        const type = (this._kbStoreConfig && this._kbStoreConfig.type) || 'qdrant';
        const descriptor = this.findKnowledgeBaseStoreDescriptor(type);
        const canDiscover = !!(descriptor && descriptor.capabilities && descriptor.capabilities.discover);
        // 空态文案按当前存储方式区分：已配置向量库时提一句集合建在哪（类型名走描述符，不写死），
        // 未配置时只说本地索引——否则新用户会以为必须先配向量库才能建库。
        const storeConfigured = !!(this._kbStoreConfig && this._kbStoreConfig.configured);
        const emptyDetail = storeConfigured
            ? `默认使用本地索引：导入文档即可检索，不调用任何模型。也可以在新建时选择「向量库」，`
                + `集合会建在 ${this.knowledgeBaseStoreDisplayName(type)} 中。`
            : '默认使用本地索引：导入文档即可检索，不调用任何模型、不需要额外配置。'
                + '需要同义/近义召回时，可在新建时选择「向量库」。';
        this.renderDataState(container, 'empty', {
            emptyTitle: '还没有知识库',
            emptyDetail,
            actionLabel: canDiscover ? '从向量库导入已有知识库' : null,
            onAction: canDiscover ? () => this.showKnowledgeBaseDiscoverImport() : null
        });
        if (canDiscover) {
            const importHost = document.createElement('div');
            importHost.className = 'kb-discover-import';
            importHost.id = 'kbDiscoverImport';
            importHost.hidden = true;
            container.appendChild(importHost);
        }
        return;
    }

    const self = this;
    container.innerHTML = bases.map(function (b) {
        const failed = b.count < 0;
        const hasDocs = typeof b.documentCount === 'number' && b.documentCount >= 0;
        const hasChunks = typeof b.chunkCount === 'number' && b.chunkCount >= 0;
        // 文档数与分段数分别显示（FR-C01）；后端没给新字段时退回旧的 count 口径。
        const countText = failed
            ? '读取失败'
            : ((hasDocs && hasChunks) ? `${b.documentCount} 篇文档 · ${b.chunkCount} 个分段` : (b.count + ' 个分段'));
        // physicalName 为 null 表示服务端尚未解析出映射，绝不能前端推算一个冒充实际值（FR-N01-4）。
        const physical = b.physicalName ? String(b.physicalName) : '';
        const physicalHtml = physical
            ? `<code class="kb-physical-name" title="${self.escapeHtml(physical)}">${self.escapeHtml(physical)}</code>
               <button type="button" class="btn btn-text btn-sm kb-copy-btn kb-base-copy-btn"
                       data-kb-physical-name="${self.escapeHtml(physical)}">复制</button>`
            : '<span class="kb-base-physical-missing">尚未获取</span>';
        const storeTypeHtml = b.storeType
            ? `<span class="kb-base-store-type">${self.escapeHtml(self.knowledgeBaseStoreDisplayName(b.storeType))}</span>`
            : '<span class="kb-base-store-type kb-base-physical-missing">未知</span>';
        // 实现轨徽标：本地索引库没有物理集合名，也没有向量库类型，那两行对它没有意义。
        const isLocal = b.backend === 'local';
        const backendBadge = isLocal
            ? '<span class="badge badge-success kb-base-backend" title="本地关键词索引，不调用任何模型">本地</span>'
            : '<span class="badge kb-base-backend" title="向量库 + 向量化模型，语义检索">语义</span>';
        const backendDetailHtml = isLocal
            ? `<div class="kb-base-meta">
                        <span class="kb-base-meta-label">存储方式</span>
                        <span class="kb-base-store-type">本地索引 · 不调用模型</span>
                    </div>`
            : `<div class="kb-base-meta">
                        <span class="kb-base-meta-label">物理集合名</span>
                        ${physicalHtml}
                    </div>
                    <div class="kb-base-meta">
                        <span class="kb-base-meta-label">向量库</span>
                        ${storeTypeHtml}
                    </div>`;
        return `
            <div class="card kb-base-card">
                <div class="card-header">
                    <span class="card-title" title="${self.escapeHtml(b.kbId)}">${self.escapeHtml(b.kbId)}</span>
                    ${backendBadge}
                </div>
                <div class="card-body">
                    ${backendDetailHtml}
                    <span class="kb-base-count${failed ? ' is-error' : ''}">${countText}${failed ? ' ⚠' : ''}</span>
                </div>
                <div class="card-footer">
                    <button class="btn btn-text" ${self.actionAttributes('showIngestToKnowledgeBaseModal', [b.kbId])}>入库</button>
                    <button class="btn btn-text kb-base-docs-btn" type="button"
                            data-kb-docs-id="${self.escapeHtml(b.kbId)}">文档</button>
                    <button class="btn btn-text" ${self.actionAttributes('showSearchKnowledgeBaseModal', [b.kbId])}>检索</button>
                    <button class="btn btn-text btn-danger" ${self.actionAttributes('deleteKnowledgeBase', [b.kbId, b.count])}>删除</button>
                </div>
            </div>
        `;
    }).join('');

    // 卡片是整块重建的 HTML，声明式动作白名单里没有"文档"这一项（不改全局白名单），
    // 因此每次渲染后重新挂载监听；同理物理名复制按钮需要带上按钮自己的值。
    container.querySelectorAll('.kb-base-docs-btn').forEach((btn) => {
        btn.onclick = () => this.showKnowledgeBaseDocumentsModal(btn.dataset.kbDocsId);
    });
    container.querySelectorAll('.kb-base-copy-btn').forEach((btn) => {
        btn.onclick = () => this.copyTextToClipboard(btn.dataset.kbPhysicalName || '', '物理集合名已复制');
    });
};

// ==================== 文档清单与按身份删除（FR-C01 / FR-R03）====================

/** 文档清单页大小：与服务端 MAX_PAGE_LIMIT 一致，不多拉也足够一屏。 */
GLaDOSConsole.KB_DOCUMENTS_PAGE_SIZE = 50;

/**
 * 打开某知识库的文档清单。
 *
 * 清单只读本地 Catalog 登记（服务端 {@code GET /bases/{kb}/documents}），不会触达向量库，
 * 因此打开这个弹窗绝不会顺手创建集合。旧登记没有 documentId 时用 {@code hasIdentity=false}
 * 如实标注"未带身份"，绝不用标题冒充身份——按标题删除会误删同名文档。
 */
GLaDOSConsole.prototype.showKnowledgeBaseDocumentsModal = function (kbId) {
    this._kbDocsState = {
        kbId: kbId,
        offset: 0,
        limit: GLaDOSConsole.KB_DOCUMENTS_PAGE_SIZE,
        q: '',
        scopeId: '',
        total: 0
    };
    this.showModal(`文档清单 · ${kbId}`, `
        <div class="kb-docs-panel">
            <div class="kb-docs-toolbar">
                <input type="search" class="form-control kb-docs-search" id="kbDocsSearch"
                       placeholder="按标题或相对路径筛选">
                <span class="kb-docs-total" id="kbDocsTotal"></span>
            </div>
            <div class="kb-docs-list" id="kbDocsList"><p class="form-hint">正在加载…</p></div>
            <div class="kb-docs-pager" id="kbDocsPager" hidden>
                <button type="button" class="btn btn-secondary btn-sm" id="kbDocsPrev">上一页</button>
                <span class="kb-docs-page-label" id="kbDocsPageLabel"></span>
                <button type="button" class="btn btn-secondary btn-sm" id="kbDocsNext">下一页</button>
            </div>
        </div>
    `, null, '关闭');

    const reload = () => this.refreshKnowledgeBaseDocumentsModal();
    const searchInput = document.getElementById('kbDocsSearch');
    if (searchInput) {
        let timer = null;
        searchInput.addEventListener('input', () => {
            clearTimeout(timer);
            timer = setTimeout(() => {
                const state = this._kbDocsState;
                if (!state) return;
                state.q = searchInput.value.trim();
                state.offset = 0;
                reload();
            }, 250);
        });
    }
    const prev = document.getElementById('kbDocsPrev');
    if (prev) prev.addEventListener('click', () => this.shiftKnowledgeBaseDocsPage(-1));
    const next = document.getElementById('kbDocsNext');
    if (next) next.addEventListener('click', () => this.shiftKnowledgeBaseDocsPage(1));

    reload();
};

GLaDOSConsole.prototype.shiftKnowledgeBaseDocsPage = function (delta) {
    const state = this._kbDocsState;
    if (!state) return;
    const maxOffset = Math.max(0, Math.floor((Math.max(0, state.total - 1)) / state.limit) * state.limit);
    const offset = state.offset + delta * state.limit;
    if (offset < 0 || offset > maxOffset) return;
    state.offset = offset;
    this.refreshKnowledgeBaseDocumentsModal();
};

/** 重新拉取当前页；弹窗已关闭（或已切换到别的库）时静默跳过。 */
GLaDOSConsole.prototype.refreshKnowledgeBaseDocumentsModal = async function () {
    const state = this._kbDocsState;
    const listEl = document.getElementById('kbDocsList');
    if (!state || !listEl || !listEl.isConnected) return;
    const self = this;
    const params = new URLSearchParams();
    params.set('offset', String(state.offset));
    params.set('limit', String(state.limit));
    if (state.q) params.set('q', state.q);
    if (state.scopeId) params.set('scopeId', state.scopeId);

    try {
        const response = await this.authFetch('/api/knowledge-base/bases/'
            + encodeURIComponent(state.kbId) + '/documents?' + params.toString());
        if (!response.ok) {
            const message = await this.getResponseErrorMessage(response, '加载文档清单失败');
            listEl.innerHTML = `<p class="form-hint is-error">✗ ${self.escapeHtml(message)}</p>`;
            return;
        }
        const data = await response.json();
        // 请求期间用户可能已翻页/改筛选：只渲染与当前状态一致的那一次响应。
        if (this._kbDocsState !== state) return;
        state.total = Number(data.total) || 0;
        this.renderKnowledgeBaseDocumentsPage(Array.isArray(data.documents) ? data.documents : []);
    } catch (error) {
        listEl.innerHTML = `<p class="form-hint is-error">✗ ${self.escapeHtml(error.message || '加载失败')}</p>`;
    }
};

GLaDOSConsole.prototype.renderKnowledgeBaseDocumentsPage = function (documents) {
    const state = this._kbDocsState;
    const listEl = document.getElementById('kbDocsList');
    if (!state || !listEl) return;
    const self = this;
    const totalEl = document.getElementById('kbDocsTotal');
    if (totalEl) totalEl.textContent = state.total > 0 ? `共 ${state.total} 篇` : '';
    this.bindKnowledgeBaseDocsList(listEl);

    if (!documents.length) {
        const filtered = Boolean(state.q || state.scopeId);
        listEl.innerHTML = `<p class="form-hint">${filtered ? '没有匹配的文档。' : '该知识库还没有登记任何文档。'}</p>`;
        const pager = document.getElementById('kbDocsPager');
        if (pager) pager.hidden = true;
        return;
    }

    listEl.innerHTML = documents.map(function (doc) {
        const title = doc.title || doc.relativePath || doc.documentId || '（未命名）';
        const path = doc.relativePath && doc.relativePath !== title
            ? `<div class="kb-doc-path" title="${self.escapeHtml(doc.relativePath)}">${self.escapeHtml(doc.relativePath)}</div>`
            : '';
        // 旧登记没有稳定身份：如实说明，并说明哪些操作因此不可用（FR-N03 的兼容边界）。
        const identityNote = doc.hasIdentity
            ? ''
            : '<span class="kb-doc-badge kb-doc-badge-legacy" title="该文档是旧版登记，没有稳定身份；需重新入库后才能按文档过滤/精确删除">未带身份</span>';
        // 只有带稳定身份的登记才能精确删除；旧登记即使有标题也不能当身份用，
        // 否则"按标题删除"会连带删掉同名的其他文档（FR-R03）。
        const key = doc.hasIdentity ? (doc.documentId || '') : '';
        const deleteBtn = key
            ? `<button type="button" class="btn btn-text btn-danger kb-doc-delete"
                       data-kb-doc-key="${self.escapeHtml(key)}"
                       data-kb-doc-title="${self.escapeHtml(title)}"
                       data-kb-doc-chunks="${doc.chunks}">删除</button>`
            : '<span class="form-hint">无身份，无法精确删除</span>';
        const ingestedAt = doc.ingestedAt ? self.formatKnowledgeBaseTimestamp(doc.ingestedAt) : '';
        return `<div class="kb-doc-row" data-kb-doc-key="${self.escapeHtml(key)}">
            <div class="kb-doc-main">
                <div class="kb-doc-title">${self.escapeHtml(title)}${identityNote}</div>
                ${path}
                <div class="kb-doc-meta">
                    <span>${doc.chunks} 个分段</span>
                    ${ingestedAt ? `<span>${self.escapeHtml(ingestedAt)}</span>` : ''}
                </div>
            </div>
            <div class="kb-doc-actions">${deleteBtn}</div>
        </div>`;
    }).join('');

    const pageIndex = Math.floor(state.offset / state.limit) + 1;
    const pageCount = Math.max(1, Math.ceil(state.total / state.limit));
    const pager = document.getElementById('kbDocsPager');
    if (pager) pager.hidden = pageCount <= 1;
    const label = document.getElementById('kbDocsPageLabel');
    if (label) label.textContent = `第 ${pageIndex} / ${pageCount} 页`;
    const prev = document.getElementById('kbDocsPrev');
    if (prev) prev.disabled = state.offset <= 0;
    const next = document.getElementById('kbDocsNext');
    if (next) next.disabled = state.offset + state.limit >= state.total;
};

/**
 * 行内删除确认：自定义确认条而不是 customConfirm。
 *
 * {@code customConfirm} 复用单例 #modal，会把当前文档清单弹窗整个替换掉——用户点"取消"后
 * 回不到清单，之前翻到的页也丢了。所以这里就地展开一条确认条。
 */
GLaDOSConsole.prototype.bindKnowledgeBaseDocsList = function (listEl) {
    const self = this;
    if (listEl.dataset.bound === '1') return;
    listEl.dataset.bound = '1';
    listEl.addEventListener('click', async (event) => {
        const target = event.target;
        if (!target || !target.closest) return;
        const confirmBtn = target.closest('button[data-kb-doc-confirm]');
        if (confirmBtn) {
            await self.deleteKnowledgeBaseDocumentById(confirmBtn.dataset.kbDocConfirm);
            return;
        }
        const cancelBtn = target.closest('button[data-kb-doc-cancel]');
        if (cancelBtn) {
            const row = cancelBtn.closest('.kb-doc-row');
            if (row) {
                const strip = row.querySelector('.kb-doc-confirm');
                if (strip) strip.remove();
                row.classList.remove('is-confirming');
            }
            return;
        }
        const deleteBtn = target.closest('button[data-kb-doc-key]');
        if (!deleteBtn) return;
        const row = deleteBtn.closest('.kb-doc-row');
        if (!row) return;
        const existing = row.querySelector('.kb-doc-confirm');
        if (existing) {
            existing.remove();
            row.classList.remove('is-confirming');
            return;
        }
        const confirm = document.createElement('div');
        confirm.className = 'kb-doc-confirm';
        confirm.innerHTML = `将删除「${self.escapeHtml(deleteBtn.dataset.kbDocTitle || '')}」的 `
            + `${Number(deleteBtn.dataset.kbDocChunks) || 0} 个分段，不可撤销。`
            + '<span class="kb-doc-confirm-actions">'
            + '<button type="button" class="btn btn-secondary btn-sm" data-kb-doc-cancel>取消</button>'
            + `<button type="button" class="btn btn-danger btn-sm" data-kb-doc-confirm="${self.escapeHtml(deleteBtn.dataset.kbDocKey)}">确认删除</button>`
            + '</span>';
        row.appendChild(confirm);
        row.classList.add('is-confirming');
    });
};

GLaDOSConsole.prototype.deleteKnowledgeBaseDocumentById = async function (key) {
    const state = this._kbDocsState;
    if (!state || !key) return;
    try {
        const response = await this.authFetch('/api/knowledge-base/bases/'
            + encodeURIComponent(state.kbId) + '/documents?confirm=true&key='
            + encodeURIComponent(key), { method: 'DELETE' });
        const data = await response.json().catch(() => ({}));
        if (!response.ok) {
            if (response.status === 409 || (data && data.code === 'document_ambiguous')) {
                this.showToast('该标识对应多篇文档，已拒绝删除；请刷新清单后按精确身份重试', 'error');
            } else {
                this.showToast((data && (data.error || data.message)) || '删除失败', 'error');
            }
            return;
        }
        this.showToast('已删除文档', 'success');
        // 删掉本页最后一条时回退一页，避免停在一个空页上。
        const remaining = Math.max(0, state.total - 1);
        if (state.offset > 0 && state.offset >= remaining) {
            state.offset = Math.max(0, Math.floor(Math.max(0, remaining - 1) / state.limit) * state.limit);
        }
        await this.refreshKnowledgeBaseDocumentsModal();
        await this.loadKnowledgeBaseList();
    } catch (error) {
        this.showToast('删除失败：' + (error.message || '请稍后重试'), 'error');
    }
};

// ==================== 从向量库导入已有知识库 §4.12 ====================

GLaDOSConsole.prototype.showKnowledgeBaseDiscoverImport = async function () {
    const host = document.getElementById('kbDiscoverImport');
    if (!host) return;
    host.hidden = false;
    host.innerHTML = '<p class="form-hint">正在扫描向量库中的集合…</p>';
    try {
        const response = await this.authFetch('/api/knowledge-base/store/discover');
        if (!response.ok) {
            const message = await this.getResponseErrorMessage(response, '扫描失败');
            host.innerHTML = `<p class="form-hint kb-test-result is-error">✗ ${this.escapeHtml(message)}</p>`;
            return;
        }
        const candidates = await response.json();
        this.renderKnowledgeBaseDiscoverList(candidates);
    } catch (error) {
        GLaDOSLogger.error('Failed to discover knowledge base collections:', error);
        host.innerHTML = `<p class="form-hint kb-test-result is-error">✗ ${this.escapeHtml(error.message || '请稍后重试')}</p>`;
    }
};

GLaDOSConsole.prototype.renderKnowledgeBaseDiscoverList = function (candidates) {
    const host = document.getElementById('kbDiscoverImport');
    if (!host) return;
    if (!candidates || candidates.length === 0) {
        host.innerHTML = '<p class="form-hint">没有可导入的集合。</p>';
        return;
    }
    const self = this;
    host.innerHTML = '<div class="kb-discover-list">' + candidates.map(function (c, index) {
        const inputId = 'kbDiscoverKbId_' + index;
        // dimension=0 是后端约定的"未知"，不是真实维度，不能显示成"0 维"。
        const dimensionText = (typeof c.dimension === 'number' && c.dimension > 0) ? `${c.dimension} 维` : '维度未知';
        const sentinelText = c.hasSentinel ? '' : ' · 无元信息标记';
        return `
            <div class="kb-discover-row" data-physical-name="${self.escapeHtml(c.physicalName)}">
                <div class="kb-discover-row-info">
                    <span class="kb-discover-physical-name" title="${self.escapeHtml(c.physicalName)}">${self.escapeHtml(c.physicalName)}</span>
                    <span class="kb-discover-dimension">${self.escapeHtml(dimensionText)}${self.escapeHtml(sentinelText)}</span>
                </div>
                <label class="kb-visually-hidden" for="${inputId}">知识库名称</label>
                <input type="text" class="form-control kb-discover-kbid-input" id="${inputId}"
                       value="${self.escapeHtml(c.suggestedKbId || '')}" placeholder="知识库名称" />
                <button type="button" class="btn btn-primary btn-sm" ${self.actionAttributes('adoptKnowledgeBaseDiscoverCandidate', [c.physicalName, inputId])}>导入</button>
            </div>`;
    }).join('') + '</div>';
};

GLaDOSConsole.prototype.adoptKnowledgeBaseDiscoverCandidate = async function (physicalName, inputId) {
    const input = document.getElementById(inputId);
    const kbId = input ? input.value.trim() : '';
    try {
        const response = await this.authFetch('/api/knowledge-base/bases/adopt', {
            method: 'POST',
            headers: { 'Content-Type': 'application/json' },
            body: JSON.stringify(kbId ? { physicalName, kbId } : { physicalName })
        });
        const data = await response.json();
        if (response.ok) {
            this.showToast('已导入知识库' + (data.kbId ? `「${data.kbId}」` : ''), 'success');
            await this.loadKnowledgeBaseList();
            await this.loadKnowledgeBaseStatus();
            return;
        }
        this.showToast('导入失败：' + (data.error || response.status), 'error');
    } catch (error) {
        GLaDOSLogger.error('Failed to adopt knowledge base candidate:', error);
        this.showToast('导入失败：' + (error.message || '请稍后重试'), 'error');
    }
};

// ==================== 新建知识库弹窗 §6.6.7 ====================

GLaDOSConsole.KB_NAME_PATTERN = /^[A-Za-z0-9_\-一-鿿]{1,128}$/;
// 与后端 alias 校验一致：非法别名服务端会 400，前端先拦一道避免无谓请求。
GLaDOSConsole.KB_ALIAS_PATTERN = /^[A-Za-z0-9_-]{1,64}$/;
// 物理名预览的输入防抖：用户连续敲字时只发最后一次（FR-N02）。
GLaDOSConsole.KB_NAME_PREVIEW_DEBOUNCE_MS = 250;

GLaDOSConsole.prototype.showCreateKnowledgeBaseModal = function () {
    // 3.0.x：默认走本地索引，不依赖向量库/向量化模型，因此不再以"配置齐全"为前置条件。
    // 需要语义检索时在弹窗里显式选「向量库」，未配置就只给提示、由后端返回 503。
    const namePattern = GLaDOSConsole.KB_NAME_PATTERN;
    const aliasPattern = GLaDOSConsole.KB_ALIAS_PATTERN;
    const vectorReady = !!this._kbVectorReady;
    this.showModal('新建知识库', `
        <div class="form-group">
            <label for="kbNewBackend">存储方式</label>
            <select class="form-control" id="kbNewBackend">
                <option value="local">本地索引（推荐，零配置）</option>
                <option value="vector"${vectorReady ? '' : ' disabled'}>向量库（语义检索）${vectorReady ? '' : ' · 需先在连接配置里配置'}</option>
            </select>
            <span class="form-hint">本地索引不调用任何模型，按关键词精确匹配；向量库需要额外的向量化模型，按量计费。</span>
        </div>
        <div class="form-group">
            <label for="kbNewName">知识库名称</label>
            <input type="text" class="form-control" id="kbNewName" maxlength="128" autofocus />
            <span class="form-hint">1–128 个字符，可用中文、字母、数字、下划线、短横线。</span>
            <span class="form-hint is-error" id="kbNewNameError" role="alert" hidden></span>
        </div>
        <div class="form-group">
            <label for="kbNewAlias">底层集合名称（别名，可选）</label>
            <input type="text" class="form-control" id="kbNewAlias" maxlength="64" placeholder="例如：work_notes" />
            <span class="form-hint">用于让向量库控制台里的物理集合名可辨认；只允许英文字母、数字、下划线和短横线（1–64 位）。留空则使用系统生成的名称。</span>
            <span class="form-hint is-error" id="kbNewAliasError" role="alert" hidden></span>
            <div class="kb-name-preview" id="kbNewNamePreview" hidden>
                <span class="kb-name-preview-label">物理集合名</span>
                <code class="kb-physical-name" id="kbNewPhysicalName"></code>
                <button type="button" class="btn btn-text btn-sm kb-copy-btn" id="kbNewPhysicalNameCopy">复制</button>
            </div>
            <div class="kb-name-preview-hints" id="kbNewNamePreviewHints"></div>
        </div>
    `, async () => {
        const name = document.getElementById('kbNewName').value.trim();
        if (!namePattern.test(name)) {
            this.showKnowledgeBaseNameError('名称不合法：1–128 个字符，可用中文、字母、数字、下划线、短横线。');
            return false;
        }
        const alias = document.getElementById('kbNewAlias').value.trim();
        if (alias && !aliasPattern.test(alias)) {
            this.showKnowledgeBaseAliasError('别名不合法：只允许英文字母、数字、下划线和短横线（1–64 位）。');
            return false;
        }
        const backendEl = document.getElementById('kbNewBackend');
        const backend = backendEl && backendEl.value === 'vector' ? 'vector' : 'local';
        try {
            // 预览接口只读；真正的库只在这里创建一次（FR-N02）。
            const response = await this.authFetch('/api/knowledge-base/bases', {
                method: 'POST',
                headers: { 'Content-Type': 'application/json' },
                body: JSON.stringify(alias ? { name, alias, backend } : { name, backend })
            });
            if (response.ok) {
                this.showToast('知识库已创建', 'success');
                await this.loadKnowledgeBaseList();
                await this.loadKnowledgeBaseStatus();
                return true;
            }
            const err = await response.json().catch(() => ({}));
            if (response.status === 502 && err.code === 'physical_name_conflict') {
                // 物理名被占用是"换个别名就能解决"的错误，指到别名输入框上。
                const message = `底层集合名「${alias}」已被占用，请换一个别名后重试。`;
                if (alias) this.showKnowledgeBaseAliasError(message);
                else this.showKnowledgeBaseNameError(message);
                return false;
            }
            const message = response.status === 503
                ? '向量库或向量化模型未配置，无法创建「向量库」类型的知识库；可改用本地索引，或先完成连接配置。'
                : (response.status === 409 ? '已存在同名知识库' : (err.error || ('请求失败：' + response.status)));
            this.showKnowledgeBaseNameError(message);
            return false;
        } catch (error) {
            GLaDOSLogger.error('Failed to create knowledge base:', error);
            this.showKnowledgeBaseNameError(error.message || '请稍后重试');
            return false;
        }
    }, '创建', '取消');

    const nameInput = document.getElementById('kbNewName');
    const aliasInput = document.getElementById('kbNewAlias');
    const confirmBtn = document.getElementById('modalConfirm');

    const refreshConfirmState = () => {
        const name = nameInput ? nameInput.value.trim() : '';
        const alias = aliasInput ? aliasInput.value.trim() : '';
        if (confirmBtn) confirmBtn.disabled = !(namePattern.test(name) && (!alias || aliasPattern.test(alias)));
    };

    let previewTimer = null;
    let previewSeq = 0;
    const schedulePreview = () => {
        window.clearTimeout(previewTimer);
        previewTimer = window.setTimeout(() => { runPreview(); }, GLaDOSConsole.KB_NAME_PREVIEW_DEBOUNCE_MS);
    };

    const runPreview = async () => {
        const box = document.getElementById('kbNewNamePreview');
        // 弹窗已关闭/已被替换时安静退出，不碰失效节点。
        if (!box || !box.isConnected) return;
        const name = nameInput ? nameInput.value.trim() : '';
        const alias = aliasInput ? aliasInput.value.trim() : '';
        const code = document.getElementById('kbNewPhysicalName');
        if (!name || (alias && !aliasPattern.test(alias))) {
            box.hidden = true;
            if (code) code.textContent = '';
            this.renderKnowledgeBaseNamePreviewHints([]);
            return;
        }
        const seq = ++previewSeq;
        let data = null;
        try {
            const backendEl = document.getElementById('kbNewBackend');
            const backend = backendEl && backendEl.value === 'vector' ? 'vector' : 'local';
            const response = await this.authFetch('/api/knowledge-base/bases/name-preview', {
                method: 'POST',
                headers: { 'Content-Type': 'application/json' },
                body: JSON.stringify(alias ? { name, alias, backend } : { name, backend })
            });
            if (!response.ok) throw new Error('HTTP ' + response.status);
            data = await response.json();
        } catch (error) {
            if (seq !== previewSeq) return;
            // 预览失败只是提示，绝不阻塞创建按钮、也不抛出（FR-N02）。
            box.hidden = true;
            if (code) code.textContent = '';
            this.renderKnowledgeBaseNamePreviewHints(['暂时无法预览物理集合名，不影响创建。']);
            return;
        }
        if (seq !== previewSeq) return;
        if (code) code.textContent = (data && data.physicalName) ? data.physicalName : '';
        box.hidden = !(data && data.physicalName);
        const hints = (data && Array.isArray(data.warnings)) ? data.warnings.slice() : [];
        if (data && data.readable === false) {
            hints.push('当前是系统生成的哈希标识；填写英文/数字别名可以让它在向量库控制台里可辨认。');
        }
        this.renderKnowledgeBaseNamePreviewHints(hints);
    };

    if (nameInput) {
        nameInput.addEventListener('input', () => {
            const value = nameInput.value.trim();
            const valid = namePattern.test(value);
            // 空输入只置灰不报错；有内容但不合法时就地说明原因（§6.6.7）。
            if (valid || value === '') {
                this.hideKnowledgeBaseNameError();
            } else {
                this.showKnowledgeBaseNameError('含不支持的字符：只能用中文、字母、数字、下划线、短横线。');
            }
            refreshConfirmState();
            schedulePreview();
        });
    }
    if (aliasInput) {
        aliasInput.addEventListener('input', () => {
            const value = aliasInput.value.trim();
            if (value === '' || aliasPattern.test(value)) {
                this.hideKnowledgeBaseAliasError();
            } else {
                this.showKnowledgeBaseAliasError('别名含不支持的字符：只能用英文字母、数字、下划线、短横线。');
            }
            refreshConfirmState();
            schedulePreview();
        });
    }
    refreshConfirmState();

    const copyBtn = document.getElementById('kbNewPhysicalNameCopy');
    if (copyBtn) {
        copyBtn.addEventListener('click', () => {
            const code = document.getElementById('kbNewPhysicalName');
            this.copyTextToClipboard(code ? code.textContent : '', '物理集合名已复制');
        });
    }
};

/** 物理名预览下方的提示行（warnings / 预览失败）。 */
GLaDOSConsole.prototype.renderKnowledgeBaseNamePreviewHints = function (hints) {
    const el = document.getElementById('kbNewNamePreviewHints');
    if (!el) return;
    const items = (hints || []).filter((hint) => hint != null && String(hint) !== '');
    el.innerHTML = items.map((hint) =>
        `<span class="form-hint kb-name-preview-hint">${this.escapeHtml(hint)}</span>`).join('');
};

GLaDOSConsole.prototype.showKnowledgeBaseNameError = function (message) {
    const errorEl = document.getElementById('kbNewNameError');
    if (errorEl) { errorEl.textContent = message; errorEl.hidden = false; }
};

GLaDOSConsole.prototype.hideKnowledgeBaseNameError = function () {
    const errorEl = document.getElementById('kbNewNameError');
    if (errorEl) { errorEl.hidden = true; errorEl.textContent = ''; }
};

// 别名错误与名称错误是两套独立元素：两者同时出现时不能让后写的覆盖前一条。
GLaDOSConsole.prototype.showKnowledgeBaseAliasError = function (message) {
    const errorEl = document.getElementById('kbNewAliasError');
    if (errorEl) { errorEl.textContent = message; errorEl.hidden = false; }
};

GLaDOSConsole.prototype.hideKnowledgeBaseAliasError = function () {
    const errorEl = document.getElementById('kbNewAliasError');
    if (errorEl) { errorEl.hidden = true; errorEl.textContent = ''; }
};

/**
 * 复制纯文本到剪贴板。navigator.clipboard 在非安全上下文/无权限时会拒绝，
 * 退回 execCommand 的隐藏 textarea 方案，两条路径都要给用户明确反馈。
 */
GLaDOSConsole.prototype.copyTextToClipboard = function (text, successMessage) {
    const value = String(text == null ? '' : text);
    if (!value) return;
    const fallback = () => {
        try {
            const host = document.createElement('textarea');
            host.value = value;
            host.setAttribute('readonly', '');
            host.className = 'kb-visually-hidden';
            document.body.appendChild(host);
            host.select();
            const ok = document.execCommand('copy');
            host.remove();
            if (ok) {
                if (successMessage) this.showToast(successMessage, 'success');
            } else {
                this.showToast('复制失败，请手动选择文本', 'error');
            }
        } catch (error) {
            GLaDOSLogger.error('Clipboard fallback failed:', error);
            this.showToast('复制失败，请手动选择文本', 'error');
        }
    };
    if (navigator.clipboard && typeof navigator.clipboard.writeText === 'function') {
        navigator.clipboard.writeText(value).then(() => {
            if (successMessage) this.showToast(successMessage, 'success');
        }).catch(fallback);
        return;
    }
    fallback();
};

// ==================== 删除知识库 §6.6.7 ====================

GLaDOSConsole.prototype.deleteKnowledgeBase = async function (kbId, count) {
    const countText = (typeof count === 'number' && count >= 0) ? count : '未知数量的';
    const type = (this._kbStoreConfig && this._kbStoreConfig.type) || 'qdrant';
    const displayName = this.knowledgeBaseStoreDisplayName(type);
    if (!await this.customConfirm(
        `删除知识库 "${kbId}"？对应 ${displayName} 集合及其中 ${countText} 个分段会被永久删除，无法恢复。`,
        '删除知识库', '删除', '取消')) return;
    try {
        const response = await this.authFetch(`/api/knowledge-base/bases/${encodeURIComponent(kbId)}`, {
            method: 'DELETE'
        });
        if (response.ok) {
            this.showToast('知识库已删除', 'success');
            await this.loadKnowledgeBaseList();
            await this.loadKnowledgeBaseStatus();
        } else {
            const err = await response.json();
            this.showToast('删除失败：' + (err.error || response.status), 'error');
        }
    } catch (error) {
        GLaDOSLogger.error('Failed to delete knowledge base:', error);
        this.showToast('删除失败：' + (error.message || '请稍后重试'), 'error');
    }
};

// ==================== 入库弹窗 §6.6.7（2.6.x：批量队列 / 相对路径 / 来源范围） ====================

// 后端请求体上限 1MiB；JSON 转义会使正文长度膨胀，900KiB 作为单文件预检阈值。
GLaDOSConsole.KB_INGEST_MAX_FILE_BYTES = 900 * 1024;
// 与服务端通用请求体上限一致：发送前按 UTF-8 序列化字节数复验，不擅自提高服务端上限。
GLaDOSConsole.KB_INGEST_MAX_BODY_BYTES = 1024 * 1024;
// 大列表只渲染有界窗口：1000 个文件时一次状态变化不会重绘全部行（FR-B02/FR-C01）。
GLaDOSConsole.KB_INGEST_WINDOW_ROWS = 50;
GLaDOSConsole.KB_INGEST_ALLOWED_EXT = /\.(md|markdown|txt)$/i;
// 429/503 的有界退避：最多 3 次尝试，单次等待不超过 5 秒，优先遵守 Retry-After。
GLaDOSConsole.KB_INGEST_MAX_ATTEMPTS = 3;
GLaDOSConsole.KB_INGEST_BACKOFF_BASE_MS = 400;
GLaDOSConsole.KB_INGEST_BACKOFF_MAX_MS = 5000;

// 队列状态 → 展示样式与文案。状态互斥，统计口径统一由 queue.stats() 给出。
GLaDOSConsole.KB_INGEST_STATUS_META = {
    pending: { cls: 'is-pending', text: '待入库' },
    reading: { cls: 'is-ingesting', text: '读取中…' },
    ingesting: { cls: 'is-ingesting', text: '入库中…' },
    success: { cls: 'is-success', text: '成功' },
    skipped: { cls: 'is-skipped', text: '内容未变化' },
    conflict: { cls: 'is-conflict', text: '冲突待确认' },
    failed: { cls: 'is-failed', text: '失败' },
    unknown: { cls: 'is-unknown', text: '结果待核对' },
    partial: { cls: 'is-partial', text: '部分完成' }
};

/** 登记时间（epoch 毫秒）→ 本地可读时间；无效值返回空串，由调用方决定是否展示。 */
GLaDOSConsole.prototype.formatKnowledgeBaseTimestamp = function (millis) {
    const value = Number(millis) || 0;
    if (value <= 0) return '';
    const date = new Date(value);
    if (Number.isNaN(date.getTime())) return '';
    const pad = (n) => String(n).padStart(2, '0');
    return date.getFullYear() + '-' + pad(date.getMonth() + 1) + '-' + pad(date.getDate())
        + ' ' + pad(date.getHours()) + ':' + pad(date.getMinutes());
};

GLaDOSConsole.prototype.formatKnowledgeBaseBytes = function (bytes) {
    const value = Number(bytes) || 0;
    if (value >= 1024 * 1024) return (value / (1024 * 1024)).toFixed(1) + ' MB';
    if (value >= 1024) return (value / 1024).toFixed(1) + ' KB';
    return value + ' B';
};

/**
 * 严格 UTF-8 解码（FR-B03）：非法字节序列直接抛错，绝不用 U+FFFD 替换字符把坏字节写进知识库。
 * 顺手剥掉 UTF-8 BOM，否则 BOM 会作为正文首字符进入第一个分段。
 */
GLaDOSConsole.prototype.decodeKnowledgeBaseFileBytes = function (buffer) {
    const bytes = new Uint8Array(buffer);
    let offset = 0;
    if (bytes.length >= 3 && bytes[0] === 0xEF && bytes[1] === 0xBB && bytes[2] === 0xBF) offset = 3;
    const decoder = new TextDecoder('utf-8', { fatal: true });
    return { text: decoder.decode(bytes.subarray(offset)), hadBom: offset === 3 };
};

/** 上次用过的来源范围（按 kbId 记忆）：重复导入复用同一个 scopeId 才能命中幂等跳过。 */
GLaDOSConsole.prototype.knowledgeBaseLastScopeId = function (kbId) {
    if (!this._kbLastScopeId) this._kbLastScopeId = {};
    return this._kbLastScopeId[kbId] || '';
};

GLaDOSConsole.prototype.rememberKnowledgeBaseScopeId = function (kbId, scopeId) {
    if (!this._kbLastScopeId) this._kbLastScopeId = {};
    if (scopeId) this._kbLastScopeId[kbId] = scopeId;
};

/**
 * 知识库批量入库队列（FR-B01/B02/B03）。
 *
 * 多选与文件夹两个入口共用这一份实现，避免两处预检/去重/状态机各自漂移：
 * - 串行并发 1，绝不 Promise.all；按需读取当前文件，保留 File 引用而不预载全部正文。
 * - 状态机 pending → reading → ingesting → success | skipped | conflict | failed | unknown | partial。
 * - 确定性失败（扩展名/超限/空文件/编码/参数）不自动重试；只有 429/503 做有界退避。
 * - 请求已发出但没拿到响应 → unknown（结果待核对），必须用户显式核对后才可能重发。
 * - 没有 20 份上限：不截断、不静默丢文件，超大选择只提示资源占用。
 *
 * config: { kbId, isAlive(), resolveScopeId() → Promise<string>, onChange(), onScopeError(error) }
 */
GLaDOSConsole.prototype.createKnowledgeBaseIngestQueue = function (config) {
    const self = this;
    const kbId = config.kbId;
    const maxBytes = GLaDOSConsole.KB_INGEST_MAX_FILE_BYTES;
    const maxBodyBytes = GLaDOSConsole.KB_INGEST_MAX_BODY_BYTES;
    const windowSize = GLaDOSConsole.KB_INGEST_WINDOW_ROWS;
    const items = [];
    const renderedRows = new Map();
    let nextId = 1;
    let running = false;
    let paused = false;
    let stopped = false;
    let activeId = null;
    let windowStart = 0;
    let followActive = true;

    const isAlive = () => (typeof config.isAlive === 'function' ? config.isAlive() : true);
    const notify = () => { if (typeof config.onChange === 'function') config.onChange(); };
    const sleep = (ms) => new Promise((resolve) => window.setTimeout(resolve, ms));
    const itemById = (id) => items.find((entry) => entry.id === id) || null;

    /** 闭合统计：completed + pending + inProgress 必须恒等于 total（FR-B02）。 */
    const stats = () => {
        const by = {
            pending: 0, reading: 0, ingesting: 0, success: 0,
            skipped: 0, conflict: 0, failed: 0, unknown: 0, partial: 0
        };
        items.forEach((item) => {
            if (by[item.status] !== undefined) by[item.status] += 1;
        });
        const inProgress = by.reading + by.ingesting;
        const completed = by.success + by.skipped + by.conflict + by.failed + by.unknown + by.partial;
        return {
            total: items.length,
            pending: by.pending,
            inProgress,
            completed,
            success: by.success,
            skipped: by.skipped,
            conflict: by.conflict,
            failed: by.failed,
            unknown: by.unknown,
            partial: by.partial,
            closedSum: completed + by.pending + inProgress
        };
    };

    /** 可重试项：非确定性失败 + 待确认冲突；成功/内容未变化/待核对一律不在其中（FR-B03）。 */
    const retryTargets = () => items.filter((item) =>
        (item.status === 'failed' && !item.deterministic) || item.status === 'conflict');

    const defaultTargets = () => {
        const pending = items.filter((item) => item.status === 'pending');
        return pending.length ? pending : retryTargets();
    };

    const summaryText = () => {
        const s = stats();
        const parts = [
            `共 ${s.total} 个文件`,
            `已完成 ${s.completed}`,
            `成功 ${s.success}`,
            `未变化 ${s.skipped}`,
            `冲突 ${s.conflict}`,
            `失败 ${s.failed}`,
            `待核对 ${s.unknown}`
        ];
        if (s.partial > 0) parts.push(`部分完成 ${s.partial}`);
        parts.push(`未开始 ${s.pending}`);
        parts.push(`进行中 ${s.inProgress}`);
        let text = parts.join(' · ');
        const active = activeId == null ? null : itemById(activeId);
        if (active) text += `　当前：${active.relativePath || active.name}`;
        return text;
    };

    const rowSignature = (item) => [
        item.status, item.message, item.chunks, item.attempts,
        item.confirmReplace ? '1' : '0', item.relativePath, item.deterministic ? '1' : '0'
    ].join('\u0000');

    const rowInnerHtml = (item) => {
        const meta = GLaDOSConsole.KB_INGEST_STATUS_META[item.status] || { cls: 'is-pending', text: item.status };
        let statusText = meta.text;
        if (item.status === 'success') {
            statusText = `成功 · ${item.chunks || 0} 个分段`;
        } else if (item.message && item.status !== 'reading' && item.status !== 'ingesting' && item.status !== 'pending') {
            statusText = `${meta.text}：${item.message}`;
        }
        const pathLine = (item.relativePath && item.relativePath !== item.name)
            ? `<span class="kb-ingest-batch-path" title="${self.escapeHtml(item.relativePath)}">${self.escapeHtml(item.relativePath)}</span>`
            : '';
        const buttons = [];
        if (item.status === 'conflict') {
            buttons.push(`<button type="button" class="btn btn-text btn-sm kb-ingest-row-action" data-batch-action="replace" data-batch-id="${item.id}">替换</button>`);
        }
        if (item.status === 'failed' && !item.deterministic) {
            buttons.push(`<button type="button" class="btn btn-text btn-sm kb-ingest-row-action" data-batch-action="retry" data-batch-id="${item.id}">重试</button>`);
        }
        if (item.status === 'unknown') {
            buttons.push(`<button type="button" class="btn btn-text btn-sm kb-ingest-row-action" data-batch-action="verify" data-batch-id="${item.id}">核对</button>`);
        }
        // 替换必须就地二次确认：customConfirm 会复用单例 #modal 并 hideModal，抹掉当前表单。
        const confirmStrip = item.confirmReplace
            ? `<div class="kb-ingest-row-confirm">
                   <span class="kb-ingest-row-confirm-text">替换会先写入新分段再清理旧分段，确认替换该文档？</span>
                   <button type="button" class="btn btn-danger btn-sm" data-batch-action="replace-confirm" data-batch-id="${item.id}">确认替换</button>
                   <button type="button" class="btn btn-secondary btn-sm" data-batch-action="replace-cancel" data-batch-id="${item.id}">取消</button>
               </div>`
            : '';
        return `
            <div class="kb-ingest-batch-main">
                <span class="kb-ingest-batch-name" title="${self.escapeHtml(item.name)}">${self.escapeHtml(item.name)}</span>
                ${pathLine}
                <span class="kb-ingest-batch-meta">
                    <span class="kb-ingest-batch-size">${self.formatKnowledgeBaseBytes(item.size)}</span>
                    <span class="kb-ingest-batch-status ${meta.cls}">${self.escapeHtml(statusText)}</span>
                </span>
            </div>
            ${buttons.join('')}
            ${confirmStrip}
        `;
    };

    /**
     * 只重建内容发生变化的那一行：状态没变的行保留原 DOM 节点，
     * 大列表（1000 项）滑动窗口时不会整屏重绘（FR-B02/FR-C01）。
     */
    const syncRows = (listEl, slice) => {
        const keep = new Set();
        slice.forEach((item, index) => {
            keep.add(item.id);
            const signature = rowSignature(item);
            const cached = renderedRows.get(item.id);
            const anchor = listEl.children[index] || null;
            if (cached && cached.signature === signature && cached.el.isConnected) {
                if (cached.el !== anchor) listEl.insertBefore(cached.el, anchor);
                return;
            }
            const el = document.createElement('div');
            el.className = 'kb-ingest-batch-row';
            el.dataset.batchId = String(item.id);
            el.innerHTML = rowInnerHtml(item);
            if (cached && cached.el.parentNode) cached.el.replaceWith(el);
            else listEl.insertBefore(el, anchor);
            renderedRows.set(item.id, { el, signature });
        });
        Array.from(listEl.children).forEach((child) => {
            const id = Number(child.dataset.batchId);
            if (!keep.has(id)) {
                child.remove();
                renderedRows.delete(id);
            }
        });
    };

    const render = () => {
        if (!isAlive()) return;
        const listEl = document.getElementById('kbIngestBatchList');
        if (!listEl) return;
        const total = items.length;
        const maxStart = Math.max(0, total - windowSize);
        if (followActive) {
            const activeIndex = activeId == null ? -1 : items.findIndex((entry) => entry.id === activeId);
            windowStart = activeIndex >= 0
                ? Math.min(Math.max(activeIndex - Math.floor(windowSize / 3), 0), maxStart)
                : Math.min(windowStart, maxStart);
        }
        if (windowStart < 0) windowStart = 0;
        const end = Math.min(total, windowStart + windowSize);
        syncRows(listEl, items.slice(windowStart, end));

        const summaryEl = document.getElementById('kbIngestBatchSummary');
        if (summaryEl) summaryEl.textContent = summaryText();
        const windowEl = document.getElementById('kbIngestBatchWindow');
        const hintEl = document.getElementById('kbIngestBatchWindowHint');
        if (windowEl) windowEl.hidden = total <= windowSize;
        if (hintEl) hintEl.textContent = `显示第 ${windowStart + 1}–${end} 项，共 ${total} 项`;
        const prevBtn = document.getElementById('kbIngestBatchPrev');
        const nextBtn = document.getElementById('kbIngestBatchNext');
        if (prevBtn) prevBtn.disabled = windowStart <= 0;
        if (nextBtn) nextBtn.disabled = end >= total;
    };

    /**
     * 入队并做第一层预检（扩展名 / 单文件大小）。预检失败的条目留在列表里并写明原因，
     * 其余文件继续处理——绝不静默丢文件（FR-B01/B03）。
     * options.preservePath=true 用 webkitRelativePath 作为相对路径（文件夹入口）；
     * options.filterExtension=true 时非目标扩展名不计入队列，只回传数量供提示（文件夹入口）。
     */
    const addFiles = (files, options) => {
        const opts = options || {};
        const preservePath = opts.preservePath === true;
        const filterExtension = opts.filterExtension === true;
        const result = { added: 0, ignoredExtension: 0, failed: 0, skippedDuplicate: 0 };
        const seen = new Set(items.map((item) =>
            item.name + '\u0000' + item.size + '\u0000' + item.relativePath));
        Array.from(files || []).forEach((file) => {
            if (!file) return;
            // 普通多选拿不到目录信息：只用文件名，绝不伪造路径（FR-D01）。
            const relativePath = (preservePath && file.webkitRelativePath) ? file.webkitRelativePath : file.name;
            if (!GLaDOSConsole.KB_INGEST_ALLOWED_EXT.test(file.name)) {
                if (filterExtension) { result.ignoredExtension += 1; return; }
                result.failed += 1;
                items.push({
                    id: nextId++, file, name: file.name, relativePath, size: file.size,
                    title: file.name.replace(/\.[^.]+$/, ''), status: 'failed', chunks: 0,
                    message: '不支持的扩展名（仅支持 .md / .markdown / .txt）',
                    attempts: 0, deterministic: true, oversize: false, confirmReplace: false, hadBom: false
                });
                return;
            }
            const dedupeKey = file.name + '\u0000' + file.size + '\u0000' + relativePath;
            if (seen.has(dedupeKey)) { result.skippedDuplicate += 1; return; }
            seen.add(dedupeKey);
            const oversize = file.size > maxBytes;
            if (oversize) result.failed += 1; else result.added += 1;
            items.push({
                id: nextId++, file, name: file.name, relativePath, size: file.size,
                title: file.name.replace(/\.[^.]+$/, ''),
                status: oversize ? 'failed' : 'pending',
                chunks: 0,
                message: oversize ? `超过 900KB 上限（${self.formatKnowledgeBaseBytes(file.size)}）` : '',
                attempts: 0, deterministic: oversize, oversize, confirmReplace: false, hadBom: false
            });
        });
        followActive = true;
        windowStart = 0;
        render();
        notify();
        return result;
    };

    const clear = () => {
        items.length = 0;
        renderedRows.clear();
        activeId = null;
        windowStart = 0;
        followActive = true;
        const listEl = document.getElementById('kbIngestBatchList');
        if (listEl) listEl.innerHTML = '';
        render();
        notify();
    };

    const setFailed = (item, message, deterministic) => {
        item.status = 'failed';
        item.message = message;
        item.deterministic = deterministic === true;
        item.confirmReplace = false;
    };

    const parseRetryAfterMs = (response) => {
        const raw = (response && response.headers && typeof response.headers.get === 'function')
            ? response.headers.get('Retry-After') : null;
        if (!raw) return null;
        const seconds = Number(raw);
        if (Number.isFinite(seconds) && seconds >= 0) {
            return Math.min(seconds * 1000, GLaDOSConsole.KB_INGEST_BACKOFF_MAX_MS);
        }
        const when = Date.parse(raw);
        if (Number.isFinite(when)) {
            return Math.min(Math.max(when - Date.now(), 0), GLaDOSConsole.KB_INGEST_BACKOFF_MAX_MS);
        }
        return null;
    };

    /** 读取阶段预检：严格解码 + BOM 剥离 + 空内容判定，全部发生在发请求之前。 */
    const readItemText = async (item) => {
        const buffer = await item.file.arrayBuffer();
        const decoded = self.decodeKnowledgeBaseFileBytes(buffer);
        item.hadBom = decoded.hadBom;
        if (!decoded.text.trim()) {
            const error = new Error('文件内容为空或只有空白字符');
            error.kbDeterministic = true;
            throw error;
        }
        return decoded.text;
    };

    const buildBody = (item, text, mode, scopeId) => JSON.stringify({
        title: item.title,
        text,
        // 一文件一独立文档：相对路径 + 服务端签发的来源范围共同决定文档身份（FR-D02）。
        source: { kind: 'browser_file', scopeId, relativePath: item.relativePath },
        mode: mode || 'append'
    });

    const applyResponse = (item, data) => {
        const payload = data || {};
        const status = payload.status || (payload.success === false ? 'partial' : 'created');
        item.chunks = (typeof payload.chunks === 'number') ? payload.chunks : 0;
        item.deterministic = false;
        item.confirmReplace = false;
        if (status === 'skipped_unchanged') {
            item.status = 'skipped';
            item.message = '';
            return;
        }
        if (status === 'conflict') {
            item.status = 'conflict';
            item.message = '内容与已登记版本不同';
            return;
        }
        if (status === 'partial') {
            item.status = 'partial';
            item.message = payload.message || '已写入分段，但索引或登记未完成，请核对后再重试';
            return;
        }
        if (status === 'failed') {
            setFailed(item, payload.message || '入库失败', false);
            return;
        }
        item.status = 'success';
        item.message = '';
    };

    const classifyHttpFailure = (item, response, data) => {
        const payload = data || {};
        const serverMessage = payload.error || payload.message || '';
        if (response.status === 409 && payload.code === 'content_conflict') {
            item.status = 'conflict';
            item.message = '内容与已登记版本不同';
            item.deterministic = false;
            return;
        }
        // 只有 429/503 属于"过一会儿再来就行"的暂时性失败，才做有界退避（FR-B03）。
        if (response.status === 429 || response.status === 503) {
            item.status = 'failed';
            item.deterministic = false;
            item.autoRetry = true;
            item.retryAfterMs = parseRetryAfterMs(response);
            item.message = serverMessage || `服务暂时不可用（HTTP ${response.status}）`;
            return;
        }
        if (response.status >= 500) {
            item.status = 'failed';
            item.deterministic = false;
            item.message = serverMessage || `服务端错误（HTTP ${response.status}）`;
            return;
        }
        // 4xx：参数/格式/大小等确定性错误，自动重试只会重复失败。
        setFailed(item, serverMessage || `请求被拒绝（HTTP ${response.status}）`, true);
    };

    const processItem = async (item, scopeId, mode) => {
        activeId = item.id;
        item.attempts = 0;
        item.confirmReplace = false;
        for (;;) {
            item.attempts += 1;
            item.status = 'reading';
            item.message = '';
            item.chunks = 0;
            item.autoRetry = false;
            item.retryAfterMs = null;
            render();
            let text;
            try {
                text = await readItemText(item);
            } catch (error) {
                setFailed(item, '读取失败：' + (error.message || '无法解码为 UTF-8 文本'), error.kbDeterministic === true);
                render();
                return;
            }
            if (stopped || !isAlive()) { render(); return; }

            item.status = 'ingesting';
            render();
            const body = buildBody(item, text, mode, scopeId);
            // 服务端按 UTF-8 解码后的 JSON 请求体算 1MiB；正文里的转义字符会让体积膨胀，
            // 发送前按真实字节数复验，宁可这一项失败也不让服务端 413 后误报成功（FR-B03）。
            if (new TextEncoder().encode(body).length > maxBodyBytes) {
                setFailed(item, '序列化后请求体超过 1MiB 限制，请拆分该文件后重试', true);
                render();
                return;
            }
            let response;
            try {
                response = await self.authFetch(`/api/knowledge-base/bases/${encodeURIComponent(kbId)}/ingest`, {
                    method: 'POST',
                    headers: { 'Content-Type': 'application/json' },
                    body
                });
            } catch (error) {
                // 请求已经发出但没拿到结果：可能是写入成功也可能是失败，
                // 标"结果待核对"，绝不自动重发（FR-B03）。
                item.status = 'unknown';
                item.deterministic = false;
                item.message = '请求结果未知（' + (error.message || '网络错误') + '），请先核对文档列表';
                render();
                return;
            }
            const data = await response.json().catch(() => ({}));
            if (response.ok) {
                applyResponse(item, data);
                render();
                return;
            }
            classifyHttpFailure(item, response, data);
            const canRetry = item.autoRetry === true
                && item.attempts < GLaDOSConsole.KB_INGEST_MAX_ATTEMPTS;
            if (!canRetry) {
                render();
                return;
            }
            const waitMs = item.retryAfterMs != null
                ? item.retryAfterMs
                : Math.min(GLaDOSConsole.KB_INGEST_BACKOFF_BASE_MS * Math.pow(2, item.attempts - 1),
                    GLaDOSConsole.KB_INGEST_BACKOFF_MAX_MS);
            item.message = `${item.message}（第 ${item.attempts}/${GLaDOSConsole.KB_INGEST_MAX_ATTEMPTS} 次，${Math.round(waitMs / 1000)} 秒后重试）`;
            render();
            await sleep(waitMs);
            if (stopped || !isAlive()) { render(); return; }
        }
    };

    /** 启动一轮串行调度。返回 false 表示没有可处理项或已在运行。 */
    const start = async (targets, mode) => {
        if (running) return false;
        const list = (Array.isArray(targets) ? targets : defaultTargets())
            .filter((item) => item && (item.status === 'pending' || item.status === 'failed' || item.status === 'conflict'));
        if (!list.length) return false;
        running = true;
        paused = false;
        stopped = false;
        activeId = null;
        followActive = true;
        notify();
        let scopeId;
        try {
            scopeId = await config.resolveScopeId();
        } catch (error) {
            running = false;
            notify();
            if (typeof config.onScopeError === 'function') config.onScopeError(error);
            return false;
        }
        try {
            for (const item of list) {
                if (stopped || !isAlive()) break;
                while (paused && !stopped) await sleep(120);
                if (stopped || !isAlive()) break;
                await processItem(item, scopeId, mode || 'append');
            }
        } finally {
            running = false;
            paused = false;
            activeId = null;
            render();
            notify();
        }
        return true;
    };

    const waitForIdle = () => new Promise((resolve) => {
        const check = () => { if (!running) resolve(); else window.setTimeout(check, 60); };
        check();
    });

    /** 核对"结果待核对"项：先查文档列表，确认落库才改判，绝不直接重发（FR-B03）。 */
    const verifyItem = async (item) => {
        if (running || !item || item.status !== 'unknown') return false;
        running = true;
        notify();
        try {
            item.status = 'reading';
            item.message = '正在核对文档列表…';
            render();
            const query = new URLSearchParams({ offset: '0', limit: '20', q: item.title });
            const response = await self.authFetch(
                `/api/knowledge-base/bases/${encodeURIComponent(kbId)}/documents?${query.toString()}`);
            if (!response.ok) throw new Error('HTTP ' + response.status);
            const data = await response.json();
            const docs = (data && Array.isArray(data.documents)) ? data.documents : [];
            const found = docs.find((doc) => doc && doc.relativePath === item.relativePath);
            if (found) {
                item.status = 'success';
                item.chunks = (typeof found.chunks === 'number') ? found.chunks : 0;
                item.message = '';
            } else {
                setFailed(item, '核对后仍未在库中找到该文档，可重试', false);
            }
        } catch (error) {
            setFailed(item, '核对失败：' + (error.message || '请稍后重试'), false);
        } finally {
            running = false;
            activeId = null;
            render();
            notify();
        }
        return true;
    };

    /** 导出逐文件结果清单：只有文件名/路径/状态/分段数/原因，不含正文与凭证（FR-B03）。 */
    const exportText = () => {
        const header = ['文件名', '相对路径', '状态', '分段数', '原因'].join('\t');
        const lines = items.map((item) => {
            const meta = GLaDOSConsole.KB_INGEST_STATUS_META[item.status] || { text: item.status };
            const cells = [item.name, item.relativePath, meta.text, String(item.chunks || 0), item.message || ''];
            return cells.map((cell) => String(cell).replace(/[\t\r\n]+/g, ' ')).join('\t');
        });
        return [header].concat(lines).join('\n');
    };

    return {
        items,
        addFiles,
        clear,
        start,
        stats,
        retryTargets,
        itemById,
        isRunning: () => running,
        isPaused: () => paused,
        pause: () => { if (running) { paused = true; notify(); } },
        resume: () => { if (running) { paused = false; notify(); } },
        stop: () => { stopped = true; paused = false; notify(); },
        waitForIdle,
        verifyItem,
        exportText,
        render,
        shiftWindow: (delta) => {
            const maxStart = Math.max(0, items.length - windowSize);
            followActive = false;
            windowStart = Math.min(Math.max(windowStart + delta * windowSize, 0), maxStart);
            render();
        }
    };
};

GLaDOSConsole.prototype.showIngestToKnowledgeBaseModal = function (kbId) {
    const self = this;
    const maxBytes = GLaDOSConsole.KB_INGEST_MAX_FILE_BYTES;
    // 单文件读入正文时记住它的来源身份：正文未被改动就按同一身份规则入库（FR-D01）。
    let pendingSingle = null;
    let scopes = [];
    let currentScopeId = '';

    // #modal 是单例，关闭时只是移除 active 类；同时检查 isConnected，
    // 保证弹窗已被关闭/替换时后台任务安静退出，不触碰失效元素。
    const isModalAlive = () => {
        const modal = document.getElementById('modal');
        const batchEl = document.getElementById('kbIngestBatch');
        return Boolean(modal && modal.classList.contains('active') && batchEl && batchEl.isConnected);
    };

    const queue = this.createKnowledgeBaseIngestQueue({
        kbId,
        isAlive: isModalAlive,
        resolveScopeId: () => ensureScopeId(),
        onChange: () => syncChrome(),
        onScopeError: (error) => self.showToast('无法准备来源范围：' + (error.message || '请稍后重试'), 'error')
    });
    // beforeunload 守卫读这个引用判断"是否有在途入库"（FR-B02）；弹窗关闭后清空。
    this._kbIngestQueue = queue;

    // ---------- 来源范围（FR-D02）：scopeId 一律由服务端签发 ----------

    const renderScopeOptions = (preferredId) => {
        const select = document.getElementById('kbIngestScope');
        if (!select) return;
        const last = preferredId || self.knowledgeBaseLastScopeId(kbId);
        const options = scopes.map((scope) =>
            `<option value="${self.escapeHtml(scope.scopeId)}">${self.escapeHtml(scope.name || scope.scopeId)}</option>`);
        if (!options.length) options.push('<option value="">（暂无，首次入库时自动创建）</option>');
        select.innerHTML = options.join('');
        if (last && scopes.some((scope) => scope.scopeId === last)) select.value = last;
        else if (scopes.length) select.value = scopes[0].scopeId;
        currentScopeId = select.value || '';
    };

    const loadScopes = async () => {
        try {
            const response = await self.authFetch(`/api/knowledge-base/bases/${encodeURIComponent(kbId)}/scopes`);
            if (!response.ok) throw new Error('HTTP ' + response.status);
            const data = await response.json();
            scopes = (data && Array.isArray(data.scopes)) ? data.scopes.slice() : [];
        } catch (error) {
            // 读取失败不阻塞入库：首次上传前会再取一次，必要时懒创建。
            scopes = [];
        }
        renderScopeOptions();
        return scopes;
    };

    const createScope = async (name) => {
        const response = await self.authFetch(`/api/knowledge-base/bases/${encodeURIComponent(kbId)}/scopes`, {
            method: 'POST',
            headers: { 'Content-Type': 'application/json' },
            body: JSON.stringify({ name })
        });
        const data = await response.json().catch(() => ({}));
        if (!response.ok || !data.scopeId) {
            throw new Error(data.error || ('创建来源范围失败（HTTP ' + response.status + '）'));
        }
        scopes.push({
            scopeId: data.scopeId,
            name: data.name || name,
            createdAt: data.createdAt,
            lastUsedAt: data.lastUsedAt
        });
        currentScopeId = data.scopeId;
        // 新建后立刻切到新范围：不传 preferredId 时 renderScopeOptions 会沿用"上次用过的"，
        // 用户点了"创建"却还停在旧范围，下一次入库就会进错范围。
        self.rememberKnowledgeBaseScopeId(kbId, data.scopeId);
        renderScopeOptions(data.scopeId);
        return data;
    };

    /**
     * 入库前解析本次使用的来源范围：优先复用上次用过的（这样同一路径同内容才能
     * 命中 skipped_unchanged），没有就懒创建一个。绝不客户端编造 scopeId。
     */
    const ensureScopeId = async () => {
        const select = document.getElementById('kbIngestScope');
        let scopeId = (select && select.value) || currentScopeId || '';
        if (scopeId) {
            self.rememberKnowledgeBaseScopeId(kbId, scopeId);
            return scopeId;
        }
        await loadScopes();
        scopeId = currentScopeId || '';
        if (scopeId) {
            self.rememberKnowledgeBaseScopeId(kbId, scopeId);
            return scopeId;
        }
        const created = await createScope('默认来源范围');
        return created.scopeId;
    };

    // ---------- 弹窗控件与队列联动 ----------

    const setBatchVisible = (visible) => {
        const batchEl = document.getElementById('kbIngestBatch');
        if (batchEl) batchEl.hidden = !visible;
        queue.render();
    };

    const hideCloseConfirmStrip = () => {
        const strip = document.getElementById('kbIngestCloseConfirm');
        if (strip) strip.hidden = true;
    };

    const showCloseConfirmStrip = () => {
        const strip = document.getElementById('kbIngestCloseConfirm');
        if (strip) strip.hidden = false;
    };

    /** 统计与按钮文案都从队列状态推导，保证"显示的"和"正在跑的"是同一份状态。 */
    const syncChrome = () => {
        const confirmBtn = document.getElementById('modalConfirm');
        const cancelBtn = document.getElementById('modalCancel');
        const pauseBtn = document.getElementById('kbIngestPauseBtn');
        const stopBtn = document.getElementById('kbIngestStopBtn');
        const running = queue.isRunning();
        const s = queue.stats();
        const retriable = queue.retryTargets().length;
        if (confirmBtn && confirmBtn.isConnected) {
            if (running) {
                confirmBtn.disabled = true;
                confirmBtn.textContent = `入库中…（${s.completed}/${s.total}）`;
            } else {
                confirmBtn.disabled = false;
                confirmBtn.textContent = retriable > 0 ? '重试失败项' : '入库';
            }
        }
        if (cancelBtn && cancelBtn.isConnected) cancelBtn.disabled = running;
        if (pauseBtn) {
            pauseBtn.hidden = !running;
            pauseBtn.textContent = queue.isPaused() ? '继续' : '暂停';
        }
        if (stopBtn) stopBtn.hidden = !running;
        if (!running) hideCloseConfirmStrip();
    };

    /**
     * 关闭守卫（FR-B02）：队列在跑时 X / 遮罩 / 取消都不能直接关掉弹窗，
     * 改为就地提示"停止并关闭 / 继续入库"，避免在途结果跟着被销毁的 DOM 一起消失。
     */
    const guardClose = () => {
        if (!queue.isRunning()) return true;
        showCloseConfirmStrip();
        return false;
    };

    /** 关闭弹窗时摘掉队列引用与守卫：否则 beforeunload 会一直读到"有任务在跑"。 */
    const releaseQueue = () => {
        self._modalCloseGuard = null;
        if (self._kbIngestQueue === queue) self._kbIngestQueue = null;
    };

    const handleRunSettled = async () => {
        if (!isModalAlive()) return;
        const s = queue.stats();
        if (s.total > 0 && (s.success + s.skipped) === s.total) {
            // 全部成功或内容未变化：与旧行为一致，刷新列表后关闭弹窗。
            // skipped 是幂等跳过，不算"新入库"，因此成功数只报 success。
            const skippedNote = s.skipped > 0 ? `，${s.skipped} 个内容未变化` : '';
            self.showToast(`${s.success} 个文件已入库${skippedNote}`, 'success');
            await self.loadKnowledgeBaseList();
            self.refreshKnowledgeBaseDocumentsModal();
            releaseQueue();
            self.hideModal(true);
            return;
        }
        if (s.success > 0 || s.skipped > 0 || s.partial > 0) await self.loadKnowledgeBaseList();
        self.refreshKnowledgeBaseDocumentsModal();
        syncChrome();
        const parts = [];
        if (s.success > 0) parts.push(`${s.success} 个成功`);
        if (s.skipped > 0) parts.push(`${s.skipped} 个内容未变化`);
        if (s.conflict > 0) parts.push(`${s.conflict} 个冲突待确认`);
        if (s.failed > 0) parts.push(`${s.failed} 个失败`);
        if (s.unknown > 0) parts.push(`${s.unknown} 个结果待核对`);
        if (s.partial > 0) parts.push(`${s.partial} 个部分完成`);
        if (!parts.length) return;
        const retryHint = queue.retryTargets().length > 0 ? '，可重试失败项' : '';
        self.showToast(parts.join('，') + retryHint, 'error');
    };

    const startQueueRun = async (targets, mode) => {
        if (queue.isRunning()) return false;
        self._modalCloseGuard = guardClose;
        hideCloseConfirmStrip();
        const started = await queue.start(targets, mode);
        if (self._modalCloseGuard === guardClose) self._modalCloseGuard = null;
        if (!started) return false;
        await handleRunSettled();
        return true;
    };

    this.showModal(`入库到 ${kbId}`, `
        <div class="form-group kb-ingest-scope-group">
            <label for="kbIngestScope">来源范围</label>
            <div class="kb-ingest-scope-row">
                <select class="form-control" id="kbIngestScope"></select>
                <button type="button" class="btn btn-secondary btn-sm" id="kbIngestScopeNew">新建来源范围</button>
            </div>
            <span class="form-hint">同一来源范围 + 相同相对路径 + 相同内容会安全跳过，不重复入库；不同来源范围之间互不覆盖。</span>
            <div class="kb-ingest-scope-new" id="kbIngestScopeNewRow" hidden>
                <input type="text" class="form-control" id="kbIngestScopeName" maxlength="64" placeholder="来源范围名称，例如：团队文档库" />
                <button type="button" class="btn btn-primary btn-sm" id="kbIngestScopeCreate">创建</button>
                <button type="button" class="btn btn-secondary btn-sm" id="kbIngestScopeCancel">取消</button>
            </div>
        </div>
        <div class="form-group">
            <label for="kbIngestTitle">来源标题（可选）</label>
            <input type="text" class="form-control" id="kbIngestTitle" placeholder="例如：产品手册第一章" />
        </div>
        <div class="kb-ingest-file-row">
            <input type="file" multiple class="kb-visually-hidden" id="kbIngestFile" accept=".md,.txt,.markdown,text/plain,text/markdown" />
            <label class="btn btn-secondary btn-sm" for="kbIngestFile">选择文件</label>
            <input type="file" multiple webkitdirectory class="kb-visually-hidden" id="kbIngestFolder" />
            <label class="btn btn-secondary btn-sm" for="kbIngestFolder">选择文件夹</label>
            <span class="kb-ingest-file-name" id="kbIngestFileName">支持 .md / .markdown / .txt，可多选，不限文件数量；单文件 ≤ 900KB</span>
        </div>
        <div class="kb-ingest-batch" id="kbIngestBatch" hidden>
            <div class="kb-ingest-batch-header">
                <span class="kb-ingest-batch-summary" id="kbIngestBatchSummary">已选择 0 个文件</span>
                <div class="kb-ingest-batch-header-actions">
                    <button type="button" class="btn btn-text btn-sm" id="kbIngestPauseBtn" hidden>暂停</button>
                    <button type="button" class="btn btn-text btn-sm" id="kbIngestStopBtn" hidden>停止</button>
                    <button type="button" class="btn btn-text btn-sm" id="kbIngestBatchCopy">复制结果清单</button>
                    <button type="button" class="btn btn-text btn-sm" id="kbIngestBatchClear">清空</button>
                </div>
            </div>
            <div class="kb-ingest-batch-window" id="kbIngestBatchWindow" hidden>
                <button type="button" class="btn btn-text btn-sm" id="kbIngestBatchPrev">上一页</button>
                <span class="kb-ingest-batch-window-hint" id="kbIngestBatchWindowHint"></span>
                <button type="button" class="btn btn-text btn-sm" id="kbIngestBatchNext">下一页</button>
            </div>
            <div class="kb-ingest-batch-list" id="kbIngestBatchList" aria-live="polite"></div>
        </div>
        <div class="kb-ingest-close-confirm" id="kbIngestCloseConfirm" hidden>
            <span class="kb-ingest-close-confirm-text">入库正在进行：已成功的内容会保留，当前文件可能继续完成。</span>
            <div class="kb-ingest-close-confirm-actions">
                <button type="button" class="btn btn-secondary btn-sm" id="kbIngestCloseResume">继续入库</button>
                <button type="button" class="btn btn-danger btn-sm" id="kbIngestCloseStop">停止并关闭</button>
            </div>
        </div>
        <div class="form-group">
            <label for="kbIngestText">正文内容</label>
            <textarea class="form-control" id="kbIngestText" rows="10"></textarea>
            <span class="kb-ingest-char-count" id="kbIngestCharCount">0 字</span>
            <span class="form-hint" id="kbIngestManualHint">手动输入正文走兼容接口：没有稳定文档身份，不支持重复导入跳过、内容冲突检测与按文档删除。需要这些能力请选择文件或文件夹入库。</span>
        </div>
    `, async () => {
        // 队列里有文件时一律走队列：多选、文件夹、以及单文件按身份入库（FR-D01/D02）。
        if (queue.items.length > 0) {
            if (queue.isRunning()) return false;
            if (!queue.stats().pending && !queue.retryTargets().length) {
                self.showToast('没有待入库的文件', 'info');
                return false;
            }
            setBatchVisible(true);
            await startQueueRun();
            // 队列自己决定何时关闭（全部完成才关），这里始终不触发通用关闭。
            return false;
        }

        // 单文件读入正文时记住了来源身份；正文未被改动就按同一身份规则入库，
        // 不再因为"只选到 1 个文件"丢掉 relativePath / scopeId（FR-D01）。
        if (pendingSingle && textarea && textarea.value === pendingSingle.text) {
            queue.addFiles([pendingSingle.file], { preservePath: true });
            setBatchVisible(true);
            syncChrome();
            await startQueueRun();
            return false;
        }

        const title = document.getElementById('kbIngestTitle').value.trim();
        const text = document.getElementById('kbIngestText').value.trim();
        if (!text) {
            self.showToast('正文内容不能为空', 'error');
            return false;
        }
        const confirmBtn = document.getElementById('modalConfirm');
        if (confirmBtn) {
            const kbMeta = (self._kbBasesCache || []).find((item) => item && item.kbId === kbId);
            const localKb = !!(kbMeta && kbMeta.backend === 'local');
            confirmBtn.disabled = true;
            confirmBtn.textContent = localKb ? '入库中…（建立本地索引）' : '入库中…（正在向量化）';
        }
        try {
            const response = await self.authFetch(`/api/knowledge-base/bases/${encodeURIComponent(kbId)}/ingest`, {
                method: 'POST',
                headers: { 'Content-Type': 'application/json' },
                body: JSON.stringify({ title, text })
            });
            if (response.ok) {
                const data = await response.json();
                self.showToast(`已入库 ${data.chunks} 个分段`, 'success');
                await self.loadKnowledgeBaseList();
                return true;
            }
            const err = await response.json();
            self.showToast('入库失败：' + (err.error || response.status), 'error');
            return false;
        } catch (error) {
            GLaDOSLogger.error('Failed to ingest to knowledge base:', error);
            self.showToast('入库失败：' + (error.message || '请稍后重试'), 'error');
            return false;
        } finally {
            if (confirmBtn) { confirmBtn.disabled = false; confirmBtn.textContent = '入库'; }
        }
    }, '入库', '取消');

    const textarea = document.getElementById('kbIngestText');
    const charCount = document.getElementById('kbIngestCharCount');
    const updateCharCount = () => { if (charCount) charCount.textContent = (textarea.value || '').length + ' 字'; };
    if (textarea) textarea.addEventListener('input', updateCharCount);

    const readSingleFile = (file) => {
        if (!file) return;
        const reader = new FileReader();
        reader.onload = () => {
            if (!textarea) return;
            textarea.value = reader.result || '';
            updateCharCount();
            // 记住这份文件的来源身份：正文没被改动就按同一身份规则入库，
            // 不能因为"只选到 1 个文件"就丢掉 relativePath / scopeId（FR-D01）。
            pendingSingle = { file, text: textarea.value };
            const fileNameEl = document.getElementById('kbIngestFileName');
            if (fileNameEl) fileNameEl.textContent = file.name;
            const titleInput = document.getElementById('kbIngestTitle');
            if (titleInput && !titleInput.value.trim()) {
                titleInput.value = file.name.replace(/\.[^.]+$/, '');
            }
        };
        reader.readAsText(file);
    };

    /** 把一次选择的预检结果说清楚：新增多少、预检失败多少、忽略/跳过多少（FR-B03）。 */
    const announceAddResult = (result, sourceLabel) => {
        const parts = [];
        if (result.added > 0) parts.push(`${result.added} 个待入库`);
        if (result.failed > 0) parts.push(`${result.failed} 个预检未通过`);
        if (result.skippedDuplicate > 0) parts.push(`跳过 ${result.skippedDuplicate} 个重复文件`);
        if (result.ignoredExtension > 0) parts.push(`忽略 ${result.ignoredExtension} 个非 .md/.markdown/.txt 文件`);
        if (!parts.length) {
            self.showToast(`没有可入库的文件（${sourceLabel}）`, 'info');
            return;
        }
        self.showToast(parts.join('，'), result.added > 0 ? 'success' : 'error');
    };

    // 单文件仍读入正文供预览/编辑；多文件直接进队列，不做任何数量截断（FR-B01）。
    const fileInput = document.getElementById('kbIngestFile');
    if (fileInput) {
        fileInput.addEventListener('change', () => {
            const selected = Array.from(fileInput.files || []);
            fileInput.value = '';
            if (!selected.length) return;

            if (selected.length === 1) {
                pendingSingle = null;
                queue.clear();
                setBatchVisible(false);
                const single = selected[0];
                if (single.size > maxBytes) {
                    self.showToast(`单个文件超过 900KB 上限（${self.formatKnowledgeBaseBytes(single.size)}），请拆分后分批入库`, 'error');
                    return;
                }
                if (!GLaDOSConsole.KB_INGEST_ALLOWED_EXT.test(single.name)) {
                    self.showToast('不支持的扩展名：仅支持 .md / .markdown / .txt', 'error');
                    return;
                }
                readSingleFile(single);
                return;
            }

            pendingSingle = null;
            // 普通多选拿不到目录信息：只用文件名，绝不伪造路径（FR-D01）。
            const result = queue.addFiles(selected, { preservePath: false });
            setBatchVisible(true);
            syncChrome();
            announceAddResult(result, '选择文件');
        });
    }

    // 「选择文件夹」：webkitdirectory 递归带入目录内全部文件，用 webkitRelativePath 作为
    // 相对路径（同名文件靠路径区分）；非目标扩展名只统计数量并说明原因。
    const folderInput = document.getElementById('kbIngestFolder');
    if (folderInput) {
        folderInput.addEventListener('change', () => {
            const selected = Array.from(folderInput.files || []);
            folderInput.value = '';
            if (!selected.length) return;

            if (selected.length === 1) {
                pendingSingle = null;
                queue.clear();
                setBatchVisible(false);
                const single = selected[0];
                if (!GLaDOSConsole.KB_INGEST_ALLOWED_EXT.test(single.name)) {
                    self.showToast('文件夹中没有支持入库的文档（仅支持 .md / .markdown / .txt）', 'info');
                    return;
                }
                if (single.size > maxBytes) {
                    self.showToast(`单个文件超过 900KB 上限（${self.formatKnowledgeBaseBytes(single.size)}），请拆分后分批入库`, 'error');
                    return;
                }
                readSingleFile(single);
                return;
            }

            pendingSingle = null;
            const result = queue.addFiles(selected, { preservePath: true, filterExtension: true });
            setBatchVisible(result.added > 0 || result.failed > 0 || queue.items.length > 0);
            syncChrome();
            announceAddResult(result, '选择文件夹');
        });
    }

    const clearBtn = document.getElementById('kbIngestBatchClear');
    if (clearBtn) {
        clearBtn.addEventListener('click', () => {
            if (queue.isRunning()) {
                self.showToast('入库进行中，请先暂停或停止后再清空', 'info');
                return;
            }
            queue.clear();
            setBatchVisible(false);
            pendingSingle = null;
            const titleInput = document.getElementById('kbIngestTitle');
            if (titleInput) titleInput.value = '';
            syncChrome();
        });
    }

    // 行内动作：替换（就地二次确认）/ 重试 / 核对。全部按 item.id 定位，
    // 不依赖 DOM 下标——大列表只渲染窗口，下标会随窗口移动。
    const batchListEl = document.getElementById('kbIngestBatchList');
    if (batchListEl) {
        batchListEl.addEventListener('click', async (event) => {
            const btn = event.target && event.target.closest
                ? event.target.closest('button[data-batch-action]')
                : null;
            if (!btn) return;
            const item = queue.itemById(Number(btn.dataset.batchId));
            if (!item) return;
            const action = btn.dataset.batchAction;
            if (action === 'replace') {
                item.confirmReplace = true;
                queue.render();
                return;
            }
            if (action === 'replace-cancel') {
                item.confirmReplace = false;
                queue.render();
                return;
            }
            if (action === 'retry') {
                await startQueueRun([item]);
                return;
            }
            if (action === 'verify') {
                await queue.verifyItem(item);
                return;
            }
            if (action === 'replace-confirm') {
                item.confirmReplace = false;
                await startQueueRun([item], 'replace');
            }
        });
    }

    const pauseBtn = document.getElementById('kbIngestPauseBtn');
    if (pauseBtn) {
        pauseBtn.addEventListener('click', () => {
            if (queue.isPaused()) queue.resume(); else queue.pause();
            syncChrome();
            self.showToast(queue.isPaused() ? '已暂停：当前文件会继续完成，之后不再启动新文件' : '已继续', 'info');
        });
    }

    const stopBtn = document.getElementById('kbIngestStopBtn');
    if (stopBtn) {
        stopBtn.addEventListener('click', () => {
            queue.stop();
            syncChrome();
            self.showToast('已停止调度：已成功的内容会保留，当前文件可能继续完成', 'info');
        });
    }

    const copyBtn = document.getElementById('kbIngestBatchCopy');
    if (copyBtn) {
        copyBtn.addEventListener('click', () => {
            self.copyTextToClipboard(queue.exportText(), '结果清单已复制');
        });
    }

    const prevBtn = document.getElementById('kbIngestBatchPrev');
    if (prevBtn) prevBtn.addEventListener('click', () => queue.shiftWindow(-1));
    const nextBtn = document.getElementById('kbIngestBatchNext');
    if (nextBtn) nextBtn.addEventListener('click', () => queue.shiftWindow(1));

    const closeResumeBtn = document.getElementById('kbIngestCloseResume');
    if (closeResumeBtn) closeResumeBtn.addEventListener('click', () => hideCloseConfirmStrip());

    const closeStopBtn = document.getElementById('kbIngestCloseStop');
    if (closeStopBtn) {
        closeStopBtn.addEventListener('click', async () => {
            closeStopBtn.disabled = true;
            queue.stop();
            // 先等在途文件落定再关闭：结果必须写进队列状态，不能跟着 DOM 一起消失。
            await queue.waitForIdle();
            releaseQueue();
            self.hideModal(true);
            await self.loadKnowledgeBaseList();
        });
    }

    // ---------- 来源范围控件 ----------

    const scopeSelect = document.getElementById('kbIngestScope');
    if (scopeSelect) {
        scopeSelect.addEventListener('change', () => {
            currentScopeId = scopeSelect.value || '';
            self.rememberKnowledgeBaseScopeId(kbId, currentScopeId);
        });
    }
    const scopeNewRow = document.getElementById('kbIngestScopeNewRow');
    const scopeNewBtn = document.getElementById('kbIngestScopeNew');
    if (scopeNewBtn) scopeNewBtn.addEventListener('click', () => { if (scopeNewRow) scopeNewRow.hidden = false; });
    const scopeCancelBtn = document.getElementById('kbIngestScopeCancel');
    if (scopeCancelBtn) scopeCancelBtn.addEventListener('click', () => { if (scopeNewRow) scopeNewRow.hidden = true; });
    const scopeCreateBtn = document.getElementById('kbIngestScopeCreate');
    if (scopeCreateBtn) {
        scopeCreateBtn.addEventListener('click', async () => {
            const input = document.getElementById('kbIngestScopeName');
            scopeCreateBtn.disabled = true;
            try {
                await createScope(input ? input.value.trim() : '');
                if (scopeNewRow) scopeNewRow.hidden = true;
                if (input) input.value = '';
                self.showToast('来源范围已创建', 'success');
            } catch (error) {
                self.showToast('创建来源范围失败：' + (error.message || '请稍后重试'), 'error');
            } finally {
                scopeCreateBtn.disabled = false;
            }
        });
    }

    loadScopes();
};

// ==================== 检索弹窗 §6.6.7 ====================

GLaDOSConsole.prototype.showSearchKnowledgeBaseModal = function (kbId) {
    this.showModal(`检索 ${kbId}`, `
        <div class="kb-search-toolbar">
            <div class="form-group">
                <label for="kbSearchQuery">查询词</label>
                <input type="text" class="form-control" id="kbSearchQuery" placeholder="输入要检索的内容" />
            </div>
            <div class="form-group kb-search-topk-group">
                <label for="kbSearchTopK">TopK</label>
                <select class="form-control kb-search-topk" id="kbSearchTopK">
                    <option value="3">3</option>
                    <option value="5" selected>5</option>
                    <option value="10">10</option>
                </select>
            </div>
            <button class="btn btn-primary btn-sm" id="kbSearchRunBtn" type="button">检索</button>
        </div>
        <div class="kb-search-results" id="kbSearchResults"></div>
    `, null, '', '关闭');

    const resultsEl = document.getElementById('kbSearchResults');
    const self = this;
    const runSearch = async () => {
        const query = document.getElementById('kbSearchQuery').value.trim();
        const topK = parseInt(document.getElementById('kbSearchTopK').value, 10) || 5;
        if (!query) {
            resultsEl.innerHTML = '';
            return;
        }
        resultsEl.textContent = '检索中…';
        try {
            const response = await self.authFetch(`/api/knowledge-base/bases/${encodeURIComponent(kbId)}/search`, {
                method: 'POST',
                headers: { 'Content-Type': 'application/json' },
                body: JSON.stringify({ query, topK })
            });
            const hits = await response.json();
            if (!response.ok) {
                resultsEl.textContent = '检索失败：' + (hits.error || response.status);
                return;
            }
            if (!hits.length) {
                resultsEl.textContent = '没有找到相关内容，可换个说法或降低阈值';
                return;
            }
            resultsEl.innerHTML = hits.map(function (h, idx) {
                const title = (h.metadata && h.metadata.title) ? self.escapeHtml(h.metadata.title) : '未命名';
                const chunkIndex = (h.metadata && h.metadata.chunkIndex !== undefined) ? h.metadata.chunkIndex : idx;
                const percent = Math.round((h.score || 0) * 100);
                return `
                    <div class="kb-search-result-card">
                        <div class="kb-search-result-header">
                            <span>${title} · 第 ${Number(chunkIndex) + 1} 段</span>
                            <span class="kb-search-result-score">${percent}%</span>
                        </div>
                        <div class="kb-search-result-text">${self.escapeHtml(h.text)}</div>
                        <button class="kb-search-result-expand" type="button">展开</button>
                    </div>
                `;
            }).join('');
            resultsEl.querySelectorAll('.kb-search-result-expand').forEach((btn) => {
                const textEl = btn.previousElementSibling;
                // 原文没超出 6 行折叠高度时不需要“展开”。
                if (!textEl || textEl.scrollHeight <= textEl.clientHeight + 1) {
                    btn.hidden = true;
                    return;
                }
                btn.onclick = () => {
                    const expanded = textEl.classList.toggle('is-expanded');
                    btn.textContent = expanded ? '收起' : '展开';
                };
            });
        } catch (error) {
            resultsEl.textContent = '检索失败：' + (error.message || '请稍后重试');
        }
    };

    const input = document.getElementById('kbSearchQuery');
    if (input) {
        input.addEventListener('keydown', (e) => {
            if (e.key === 'Enter') runSearch();
        });
    }
    const runBtn = document.getElementById('kbSearchRunBtn');
    if (runBtn) runBtn.onclick = runSearch;
};

// ==================== 索引同步检查 ====================

/** 加载同步检查配置并回填表单。 */
GLaDOSConsole.prototype.loadKnowledgeBaseSyncCheck = async function () {
    try {
        const response = await this.guardedRequest('kb:sync-check', '/api/knowledge-base/sync-check');
        if (!response || !response.ok) return;
        const cfg = await response.json();
        const enabled = document.getElementById('kbSyncEnabled');
        const value = document.getElementById('kbSyncIntervalValue');
        const unit = document.getElementById('kbSyncIntervalUnit');
        const alert = document.getElementById('kbSyncAlert');
        if (enabled) enabled.checked = !!cfg.enabled;
        if (value) value.value = cfg.intervalValue != null ? cfg.intervalValue : 24;
        if (unit) unit.value = cfg.intervalUnit || 'HOURS';
        if (alert) alert.checked = !!cfg.alertOnMismatch;
        this.renderKnowledgeBaseSyncStatus(cfg);
    } catch (error) {
        const statusEl = document.getElementById('kbSyncStatus');
        if (statusEl) statusEl.textContent = '读取配置失败：' + (error.message || '请稍后重试');
    }
};

/** 展示上次检查时间与结论。 */
GLaDOSConsole.prototype.renderKnowledgeBaseSyncStatus = function (cfg) {
    const statusEl = document.getElementById('kbSyncStatus');
    if (!statusEl) return;
    if (!cfg || !cfg.lastRunAt) {
        statusEl.textContent = '尚未执行过检查。';
        return;
    }
    const when = new Date(cfg.lastRunAt).toLocaleString('zh-CN');
    const label = cfg.lastHealthy
        ? '上次检查：' + when + '　三方一致'
        : '上次检查：' + when + '　发现 ' + (cfg.lastIssueCount || 0) + ' 项不一致';
    statusEl.textContent = label + '　当前间隔：' + (cfg.intervalLabel || '');
};

/** 保存同步检查配置。 */
GLaDOSConsole.prototype.saveKnowledgeBaseSyncCheck = async function () {
    const statusEl = document.getElementById('kbSyncStatus');
    const btn = document.getElementById('kbSyncSaveBtn');
    const payload = {
        enabled: document.getElementById('kbSyncEnabled')?.checked ?? true,
        intervalValue: parseInt(document.getElementById('kbSyncIntervalValue')?.value, 10) || 0,
        intervalUnit: document.getElementById('kbSyncIntervalUnit')?.value || 'HOURS',
        alertOnMismatch: document.getElementById('kbSyncAlert')?.checked ?? true
    };
    if (payload.intervalValue < 0) {
        if (statusEl) statusEl.textContent = '间隔不能为负数。';
        return;
    }
    if (btn) btn.disabled = true;
    try {
        const response = await this.authFetch('/api/knowledge-base/sync-check', {
            method: 'PUT',
            headers: { 'Content-Type': 'application/json' },
            body: JSON.stringify(payload)
        });
        if (!response.ok) throw new Error('保存失败（HTTP ' + response.status + '）');
        const data = await response.json();
        if (statusEl) statusEl.textContent = '已保存。当前间隔：' + (data.intervalLabel || '');
    } catch (error) {
        if (statusEl) statusEl.textContent = '保存失败：' + (error.message || '请稍后重试');
    } finally {
        if (btn) btn.disabled = false;
    }
};

/** 立即执行一次检查并渲染结果。 */
GLaDOSConsole.prototype.runKnowledgeBaseSyncCheck = async function () {
    const btn = document.getElementById('kbSyncRunBtn');
    const resultEl = document.getElementById('kbSyncResult');
    if (btn) { btn.disabled = true; btn.textContent = '检查中…'; }
    try {
        const response = await this.authFetch('/api/knowledge-base/sync-check/run', { method: 'POST' });
        if (!response.ok) throw new Error('检查失败（HTTP ' + response.status + '）');
        const data = await response.json();
        this.renderKnowledgeBaseSyncResult(data);
        const statusEl = document.getElementById('kbSyncStatus');
        if (statusEl) {
            const when = new Date(data.finishedAt || Date.now()).toLocaleString('zh-CN');
            statusEl.textContent = '上次检查：' + when + '　' +
                (data.healthy ? '三方一致' : '发现 ' + (data.issueCount || 0) + ' 项不一致');
        }
    } catch (error) {
        if (resultEl) {
            resultEl.hidden = false;
            resultEl.textContent = '检查失败：' + (error.message || '请稍后重试');
        }
    } finally {
        if (btn) { btn.disabled = false; btn.textContent = '立即检查'; }
    }
};

/** 渲染检查结果表格。 */
GLaDOSConsole.prototype.renderKnowledgeBaseSyncResult = function (data) {
    const el = document.getElementById('kbSyncResult');
    if (!el) return;
    el.hidden = false;

    const issues = Array.isArray(data.issues) ? data.issues : [];
    const stats = Array.isArray(data.stats) ? data.stats : [];
    const esc = (s) => String(s == null ? '' : s)
        .replace(/&/g, '&amp;').replace(/</g, '&lt;').replace(/>/g, '&gt;');

    const summaryClass = data.healthy ? 'is-ok' : 'is-bad';
    const summaryText = data.healthy
        ? '✓ 三方一致，未发现问题'
        : '⚠ 发现 ' + (data.issueCount || 0) + ' 项不一致';

    let html = '<div class="kb-sync-summary ' + summaryClass + '"><strong>' + summaryText + '</strong>' +
        '<span>检查范围：' + stats.length + ' 个知识库</span></div>';

    if (stats.length) {
        html += '<table class="kb-sync-table"><thead><tr>' +
            '<th>知识库</th><th>向量库分段</th><th>登记文档</th><th>关键词索引</th>' +
            '</tr></thead><tbody>';
        stats.forEach((s) => {
            const idx = (s.indexRecords == null || s.indexRecords < 0) ? '—' : s.indexRecords;
            html += '<tr><td>' + esc(s.kbId) + '</td><td>' + s.storePoints +
                '</td><td>' + s.catalogDocuments + '</td><td>' + idx + '</td></tr>';
        });
        html += '</tbody></table>';
    }

    if (issues.length) {
        html += '<table class="kb-sync-table kb-sync-issues"><thead><tr>' +
            '<th class="kb-sync-col-type">类型</th><th class="kb-sync-col-kb">知识库</th><th>详情</th>' +
            '</tr></thead><tbody>';
        issues.forEach((i) => {
            html += '<tr><td><span class="kb-sync-issue-type" data-type="' + esc(i.type) + '">' +
                esc(i.type) + '</span></td><td>' + esc(i.kbId) + '</td><td>' + esc(i.detail) + '</td></tr>';
        });
        html += '</tbody></table>';
        html += '<p class="form-hint kb-sync-hint">' +
            '「未登记」类问题通常是绕过知识库工具直接写入向量库造成的，建议用知识库的导入功能重新灌入，' +
            '这样会同时补齐登记与索引。</p>';
    }

    el.innerHTML = html;
};
