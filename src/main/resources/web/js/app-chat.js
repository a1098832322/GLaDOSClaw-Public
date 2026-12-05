// GLaDOS Web Console - Chat Module

GLaDOSConsole.prototype.bindChat = function () {
        const input = document.getElementById('chatInput');
        const sendBtn = document.getElementById('sendBtn');
        const newChatBtn = document.getElementById('newChatBtn');
        const uploadBtn = document.getElementById('uploadBtn');
        const imageUpload = document.getElementById('imageUpload');
        const scrollToTopBtn = document.getElementById('scrollToTopBtn');
        const scrollToBottomBtn = document.getElementById('scrollToBottomBtn');
        const messagesDiv = document.getElementById('chatMessages');
        const chatMain = document.querySelector('#page-chat .chat-main');
        const turnOutline = document.getElementById('chatTurnOutline');
        const historyToggle = document.getElementById('chatHistoryToggle');
        const outlineToggle = document.getElementById('chatOutlineToggle');
        const drawerBackdrop = document.getElementById('chatDrawerBackdrop');
        const chatSidebar = document.getElementById('chatSidebar');

        // 如果元素不存在，说明 chat 页面还未加载，跳过绑定
        if (!sendBtn || !input || !newChatBtn) {
            GLaDOSLogger.debug('Chat elements not loaded yet, will bind when page is loaded');
            return;
        }

        this.startSecurityApprovalPolling();
        this.startUserQuestionPolling();

        // 发送、排队和停止是独立语义，但共用一个状态化主按钮。
        sendBtn.addEventListener('click', () => this.sendButtonClick());
        // AI 优化描述入口（PPO-01）：聊天与生图输入共用，能力探测后再决定是否可见。
        document.getElementById('chatOptimizeBtn')
            ?.addEventListener('click', () => this.openPromptOptimize());
        input.addEventListener('keydown', (e) => {
            // @提及弹窗键盘导航
            if (this.handleAtMentionKeydown(e)) return;

            // Enter 发送消息，Shift+Enter 换行
            if (e.key === 'Enter' && !e.shiftKey && !e.isComposing && e.keyCode !== 229) {
                e.preventDefault();
                this.sendMessage();
            }
        });

        input.addEventListener('input', () => {
            // 合并同一帧内的布局读写，避免每个按键都立即触发 layout。
            if (!this._chatInputResizeFrame) {
                this._chatInputResizeFrame = requestAnimationFrame(() => {
                    this._chatInputResizeFrame = 0;
                    input.style.height = 'auto';
                    input.style.height = Math.min(input.scrollHeight, 104) + 'px';
                });
            }

            // 没有 @ 时无需扫描光标前文本；提及弹窗只在用户停止输入一小段时间后刷新。
            clearTimeout(this._atMentionInputTimer);
            if (input.value.includes('@')) {
                this._atMentionInputTimer = setTimeout(() => this.handleAtMention(input), 120);
            } else {
                this.hideAtMentionPopup();
            }
            // 用户手动改动输入框后，此前确认的「已优化」文案与在途的优化请求都已与当前
            // 内容脱钩：作废标记并递增 epoch，使迟到响应与弹窗回调整体失效（PPO-06）。
            if (this._optimizePendingOptimized || this._optimizeInProgress) {
                this.invalidatePromptOptimize({ closeModal: false });
            }
            this.updateSendButtonMode();
        });

        newChatBtn.addEventListener('click', () => this.createNewChatSession());
        this.bindChatMessageSelectionControls();

        const closeChatDrawers = () => {
            chatSidebar?.classList.remove('is-open');
            turnOutline?.classList.remove('is-mobile-open');
            if (turnOutline) turnOutline.hidden = true;
            if (historyToggle) historyToggle.setAttribute('aria-expanded', 'false');
            if (outlineToggle) outlineToggle.setAttribute('aria-expanded', 'false');
            if (drawerBackdrop) drawerBackdrop.hidden = true;
        };
        const openDrawer = (drawer, toggle) => {
            if (!drawer) return;
            const isOpen = drawer.classList.toggle('is-open');
            if (drawer === turnOutline) drawer.classList.toggle('is-mobile-open', isOpen);
            if (drawer === turnOutline) drawer.hidden = !isOpen;
            if (toggle) toggle.setAttribute('aria-expanded', String(isOpen));
            if (isOpen) {
                if (drawerBackdrop) drawerBackdrop.hidden = false;
                drawer.querySelector('button, input, [tabindex="0"]')?.focus();
            } else if (!chatSidebar?.classList.contains('is-open') && !turnOutline?.classList.contains('is-mobile-open')) {
                if (drawerBackdrop) drawerBackdrop.hidden = true;
            }
        };
        historyToggle?.addEventListener('click', () => openDrawer(chatSidebar, historyToggle));
        outlineToggle?.addEventListener('click', () => openDrawer(turnOutline, outlineToggle));
        drawerBackdrop?.addEventListener('click', closeChatDrawers);
        document.addEventListener('keydown', (event) => {
            if (event.key === 'Escape' && (chatSidebar?.classList.contains('is-open') || turnOutline?.classList.contains('is-mobile-open'))) {
                closeChatDrawers();
                historyToggle?.focus();
            }
        });

        // 图片上传按钮
        uploadBtn.addEventListener('click', () => imageUpload.click());
        imageUpload.addEventListener('change', (e) => this.handleImageSelect(e));

        // 支持拖拽上传
        input.addEventListener('dragover', (e) => {
            e.preventDefault();
            input.classList.add('drag-over');
        });
        input.addEventListener('dragleave', () => input.classList.remove('drag-over'));
        input.addEventListener('drop', (e) => {
            e.preventDefault();
            input.classList.remove('drag-over');
            this.handleImageDrop(e);
        });

        // 支持粘贴图片
        input.addEventListener('paste', (e) => this.handleImagePaste(e));

        // 滚动到顶部按钮
        scrollToTopBtn.addEventListener('click', () => {
            this.revealChatScrollControls();
            messagesDiv.scrollTo({ top: 0, behavior: this.getChatScrollBehavior() });
        });

        // 预加载智能体列表到 @提及缓存
        this.preloadAtMentionCache();

        // 滚动到底部按钮
        scrollToBottomBtn.addEventListener('click', () => {
            this.revealChatScrollControls();
            messagesDiv.scrollTo({
                top: messagesDiv.scrollHeight,
                behavior: this.getChatScrollBehavior()
            });
        });

        if (turnOutline) {
            turnOutline.addEventListener('click', (event) => {
                const item = event.target.closest('[data-chat-turn-target]');
                if (item) this.jumpToChatTurn(item.dataset.chatTurnTarget);
            });
            turnOutline.addEventListener('scroll', () => this.revealChatTurnOutlineScrollbar());
            turnOutline.addEventListener('pointerenter', () => this.revealChatTurnOutlineScrollbar());
        }

        // 监听滚动事件，控制按钮显示/隐藏，并追踪用户是否"钉在底部"。
        // _chatPinnedToBottom 供流式输出期间决定是否自动跟随滚动：
        // 用户上翻阅读历史时置为 false，AI 生成内容将静默追加，不强行拉回底部。
        messagesDiv.addEventListener('scroll', () => {
            // 滚动事件可能一帧触发多次；将布局读取和 DOM 写入合并到下一帧。
            if (this._chatScrollFrame) return;
            this._chatScrollFrame = requestAnimationFrame(() => {
                this._chatScrollFrame = 0;
                const isNearTop = messagesDiv.scrollTop < 100;
                const isNearBottom = messagesDiv.scrollHeight - messagesDiv.scrollTop - messagesDiv.clientHeight < 100;
                this._chatPinnedToBottom = isNearBottom;

                scrollToTopBtn.classList.toggle('visible', !isNearTop);
                scrollToBottomBtn.classList.toggle('visible', !isNearBottom);
                this.revealChatScrollControls();
                this.updateActiveChatTurn();
            });
        }, { passive: true });

        // Wheel/trackpad input also reveals navigation before a scroll position changes.
        messagesDiv.addEventListener('wheel', () => this.revealChatScrollControls(), { passive: true });
        [scrollToTopBtn, scrollToBottomBtn].forEach(button => {
            button.addEventListener('focus', () => this.revealChatScrollControls());
        });

        if (chatMain) {
            chatMain.addEventListener('pointermove', (event) => {
                const bounds = chatMain.getBoundingClientRect();
                if (bounds.right - event.clientX <= 88) this.revealChatScrollControls();
            });
        }

        document.addEventListener('keydown', (event) => {
            if (this.currentPage !== 'chat') return;
            if (['PageUp', 'PageDown', 'Home', 'End'].includes(event.key)) {
                this.revealChatScrollControls();
            }
        });

        // 绑定初始的快捷提示语
        this.bindQuickPrompts();
        // 产品模式切换（聊天 / AI 生图）与生图参数面板：每次页面重注入都要重挂
        this.bindChatImageMode();
        // 工具行翻页：条带与按钮同样是每次注入的新节点，绑定必须重挂
        this.bindChatToolsNav();
        this.resetChatSendButton();
        this.loadChatSetupStatus();
        this.loadChatModelControls();
        this.loadChatReasoningControls();
        this.loadChatSecurityControls();
        this.loadPromptOptimizeStatus();
        // 角色选择（专家身份）：弹层绑定 + 当前会话身份恢复
        this.bindChatRolePopover();
        this.loadChatRoleControls();
};

/**
 * 审批触发器的范围后缀文案。
 *
 * <p>三级降级：宽屏给完整范围，中等屏给短形，窄屏只留模式（完整语义由
 * title/aria-label 承担），避免四个入口在窄屏互相挤压。</p>
 *
 * @param {boolean} outside 是否允许工作空间外访问
 * @param {string} level 'full' | 'short' | 'none'
 */
GLaDOSConsole.chatScopeLabel = function (outside, level) {
    if (level === 'none') return '';
    if (level === 'short') return outside ? ' · 可外' : ' · 仅内';
    return outside ? ' · 允许外部' : ' · 仅工作空间';
};

/**
 * 按当前视口宽度选择触发器范围文案的降级级别。
 *
 * <p>断点与 responsive.css 的工具栏换行断点保持一致，避免出现
 * "CSS 已换行但 JS 仍按宽屏文案渲染"的错配。</p>
 */
GLaDOSConsole.prototype.chatSecurityTriggerLevel = function () {
    const width = (typeof window !== 'undefined' && window.innerWidth) ? window.innerWidth : 1440;
    if (width >= 1024) return 'full';
    if (width >= 769) return 'short';
    return 'none';
};

GLaDOSConsole.CHAT_SECURITY_MODES = {    MANUAL: { label: '手动', description: '涉及修改、命令等受限操作时逐项确认。' },
    AUTO: { label: '自动', description: '当前目录范围内的常规操作自动放行，规则和高影响操作仍受约束。' },
    FULL_AUTO: { label: '全自动', description: '风险确认后，AI 与子 Agent 的授权请求全部自动放行。', danger: true }
};

GLaDOSConsole.prototype.getChatSecuritySelection = function () {
    const defaults = this._chatSecurityDefaults || {
        approvalMode: 'AUTO', fileAccess: 'WORKSPACE_ONLY'
    };
    const override = this._chatSecuritySelection || {};
    return {
        approvalMode: override.approvalMode || defaults.approvalMode,
        fileAccess: override.fileAccess || defaults.fileAccess
    };
};

/** Returns only explicit per-turn overrides so a changed global config remains authoritative by default. */
GLaDOSConsole.prototype.getChatSecurityRequestSelection = function () {
    const override = this._chatSecuritySelection;
    if (!override || (!override.approvalMode && !override.fileAccess)) return null;
    return Object.assign({}, override);
};

/** Called by the environment settings page after it reads or saves the global security config. */
GLaDOSConsole.prototype.syncChatSecurityConfig = function (security) {
    const value = security || {};
    this._chatSecurityDefaults = {
        approvalMode: value.approvalMode || 'AUTO',
        fileAccess: value.fileAccess || 'WORKSPACE_ONLY'
    };
    const auditAi = value.auditAi || {};
    this._chatAuditAiConfig = {
        state: 'ready',
        enabled: auditAi.enabled === true,
        model: auditAi.model || ''
    };
    this.renderChatSecurityControls();
    this.renderChatAuditStatus();
};

/** 显示主对话页的安全审计 AI 状态：横幅只承载"正在发生"的动态，稳态收进工具栏入口。 */
GLaDOSConsole.prototype.renderChatAuditStatus = function (auditing, approvals) {
    const status = document.getElementById('securityAuditStatus');
    const body = document.getElementById('securityAuditStatusBody');
    const config = this._chatAuditAiConfig || { state: 'loading', enabled: false, model: '' };
    const activeAudits = Array.isArray(auditing) ? auditing : [];
    const pendingApprovals = Array.isArray(approvals) ? approvals : [];
    const humanReviews = pendingApprovals.filter(item => item && item.auditAi
        && (item.auditAi.decision === 'REQUIRE_HUMAN' || item.auditAi.decision === 'DENY')).length;

    let state = config.state || 'loading';
    let headline = '安全审计 AI：读取中';
    let commands = [];
    if (activeAudits.length) {
        state = 'auditing';
        commands = activeAudits.map(item => String((item && item.command) || '').trim()).filter(Boolean);
        headline = activeAudits.length > 1
            ? `安全审计 AI：正在审核 ${activeAudits.length} 个操作`
            : '安全审计 AI：正在审核';
    } else if (humanReviews > 0) {
        state = 'human';
        headline = `安全审计 AI：${humanReviews} 个操作已转人工确认`;
    } else if (pendingApprovals.length > 0) {
        state = 'pending';
        headline = `安全审计 AI：${pendingApprovals.length} 项待审批`;
    } else if (config.state === 'unavailable') {
        state = 'warning';
        headline = '安全审计 AI：状态未知 · 将按当前审批模式处理';
    } else if (config.enabled && !config.model) {
        state = 'warning';
        headline = '安全审计 AI：已开启但未配置模型 · 审批将转人工确认';
    } else if (config.enabled) {
        state = 'enabled';
        headline = '安全审计 AI：已开启';
    } else if (config.state === 'ready') {
        state = 'disabled';
        headline = '安全审计 AI：未开启';
    }
    const summary = { state: state, headline: headline, auditCount: activeAudits.length, humanCount: humanReviews };

    this.renderChatAuditTrigger(summary);
    this.renderChatAuditPopoverState(summary);
    if (!status || !body) return;
    // 稳态（读取中/已开启/未开启）不上屏：说明性文案交给触发器与弹层，
    // 横幅只在审核发生、转人工、配置告警时出现，不再常驻挤占正文高度。
    const visible = state === 'auditing' || state === 'human' || state === 'pending' || state === 'warning';
    status.hidden = !visible;
    status.dataset.state = state;
    if (!visible) return;

    body.textContent = '';
    const line = document.createElement('div');
    line.className = 'security-audit-status-line';
    const label = document.createElement('span');
    label.className = 'security-audit-status-text';
    label.textContent = headline;
    line.appendChild(label);
    // 单个操作时命令与标题同行；多个时另起列表（最多 3 行，超出聚合）。
    if (state === 'auditing' && commands.length === 1) {
        line.appendChild(this.buildAuditInflightCommand(commands[0]));
    }
    body.appendChild(line);
    if (state === 'auditing' && commands.length > 1) {
        const list = document.createElement('div');
        list.className = 'security-audit-inflight';
        commands.slice(0, 3).forEach((command) => {
            const row = document.createElement('div');
            row.className = 'security-audit-inflight-row';
            row.appendChild(this.buildAuditInflightCommand(command));
            list.appendChild(row);
        });
        if (commands.length > 3) {
            const more = document.createElement('div');
            more.className = 'security-audit-inflight-more';
            more.textContent = `…等 ${commands.length} 个操作`;
            list.appendChild(more);
        }
        body.appendChild(list);
    }
};

/** 审核中的命令胶囊：等宽字体 + 溢出省略号截断，完整命令放 title。 */
GLaDOSConsole.prototype.buildAuditInflightCommand = function (command) {
    const chip = document.createElement('span');
    chip.className = 'security-audit-inflight-command';
    chip.textContent = command;
    chip.title = command;
    return chip;
};

/** 工具栏"审计"入口：稳态文案常驻在这里，动态计数随轮询刷新。 */
GLaDOSConsole.prototype.renderChatAuditTrigger = function (summary) {
    const trigger = document.getElementById('chatAuditTrigger');
    const text = document.getElementById('chatAuditTriggerText');
    if (!trigger || !text) return;
    const config = this._chatAuditAiConfig || {};
    let label = '读取中';
    let tone = 'idle';
    if (summary.state === 'auditing') {
        label = summary.auditCount > 1 ? `审核 ${summary.auditCount} 项` : '审核中';
        tone = 'busy';
    } else if (summary.state === 'human') {
        label = `${summary.humanCount} 项转人工`;
        tone = 'warn';
    } else if (summary.state === 'pending') {
        label = '待审批';
        tone = 'warn';
    } else if (summary.state === 'warning') {
        label = config.enabled && !config.model ? '未配模型' : '状态未知';
        tone = 'warn';
    } else if (summary.state === 'enabled') {
        label = '已开启';
        tone = 'ok';
    } else if (summary.state === 'disabled') {
        label = '未开启';
        tone = 'idle';
    }
    text.textContent = '审计：' + label;
    trigger.dataset.tone = tone;
    trigger.title = summary.headline;
    trigger.setAttribute('aria-label', `安全审计 AI：${label}`);
};

/** 审计弹层里的状态行：把横幅同样的状态翻译成"状态：…"短句。 */
GLaDOSConsole.prototype.renderChatAuditPopoverState = function (summary) {
    const note = document.getElementById('chatAuditStateNote');
    if (!note) return;
    const config = this._chatAuditAiConfig || {};
    let text = '状态：读取中…';
    if (summary.state === 'auditing') {
        text = summary.auditCount > 1 ? `状态：正在审核 ${summary.auditCount} 个操作` : '状态：正在审核';
    } else if (summary.state === 'human') {
        text = `状态：${summary.humanCount} 个操作已转人工确认`;
    } else if (summary.state === 'pending') {
        text = '状态：有待审批操作';
    } else if (summary.state === 'warning') {
        text = config.enabled && !config.model ? '状态：已开启但未配置模型' : '状态：未知 · 稍后自动重试';
    } else if (summary.state === 'enabled') {
        text = config.model ? `状态：已开启 · 模型 ${config.model}` : '状态：已开启';
    } else if (summary.state === 'disabled') {
        text = '状态：未开启';
    }
    note.textContent = text;
};

GLaDOSConsole.prototype.closeChatAuditPopover = function (returnFocus) {
    const popover = document.getElementById('chatAuditPopover');
    const trigger = document.getElementById('chatAuditTrigger');
    if (!popover || popover.hidden) return;
    popover.hidden = true;
    trigger?.setAttribute('aria-expanded', 'false');
    if (returnFocus) trigger?.focus();
};

GLaDOSConsole.prototype.openChatAuditPopover = function () {
    // §8.4.4：同一片输入区同一时间最多一个浮层——生图弹层也要收起
    this.closeImageModePopovers?.(false);
    const popover = document.getElementById('chatAuditPopover');
    const trigger = document.getElementById('chatAuditTrigger');
    if (!popover || !trigger) return;
    if (!popover.hidden) {
        this.closeChatAuditPopover(true);
        return;
    }
    // 与模型/思考/审批弹层互斥：同一时间只保留一个展开，关闭对方不抢焦点。
    this.closeChatComposerPopovers('chatAuditPopover');
    popover.hidden = false;
    this.anchorPopoverAboveTrigger(popover, trigger);
    trigger.setAttribute('aria-expanded', 'true');
    document.getElementById('chatAuditSettingsBtn')?.focus();
};

GLaDOSConsole.prototype.bindChatAuditPopover = function () {
    const trigger = document.getElementById('chatAuditTrigger');
    const popover = document.getElementById('chatAuditPopover');
    const settings = document.getElementById('chatAuditSettingsBtn');
    if (!trigger || !popover) return;
    // 页面部分（chat.html）在每次导航时整体重注入：元素级绑定必须每次重挂。
    trigger.onclick = (event) => {
        event.stopPropagation();
        this.openChatAuditPopover();
    };
    // 深链直达环境配置的安全面板并定位审计 AI 开关（复用 hashchange 深链机制）。
    // updateHash 必须为 false：navigateTo 默认会用裸页面名覆盖 hash，
    // 深链的 section/field 参数会先被写上再被抹掉，最终落在默认面板。
    settings?.addEventListener('click', () => {
        this.closeChatAuditPopover(false);
        window.location.hash = '#environments?section=security&field=security.auditAi.enabled';
        this.navigateTo('environments', false);
    });
    // document 级监听只挂一次；内部按 ID 现查元素，避免持有旧 DOM 的闭包误关新弹层。
    if (this._chatAuditPopoverBound) return;
    this._chatAuditPopoverBound = true;
    document.addEventListener('click', (event) => {
        const currentTrigger = document.getElementById('chatAuditTrigger');
        const currentPopover = document.getElementById('chatAuditPopover');
        if (!currentTrigger || !currentPopover || currentPopover.hidden) return;
        const wrap = currentTrigger.closest('.audit-trigger-wrap');
        const path = event.composedPath ? event.composedPath() : [];
        if (wrap && path.includes(wrap)) return;
        if (path.includes(currentPopover)) return;
        this.closeChatAuditPopover(false);
    });
    document.addEventListener('keydown', (event) => {
        if (event.key === 'Escape') this.closeChatAuditPopover(true);
    });
};

/**
 * 本轮对话模型覆盖的读取；为空表示沿用环境默认模型。
 *
 * <p>FR-09.4：生图模型选择只在 AI 生图模式内生效，不再随聊天请求发送，
 * 因此这里只表达文本模型覆盖。</p>
 */
GLaDOSConsole.prototype.getChatModelRequestSelection = function () {
    const selection = this._chatModelSelection;
    if (!selection || !selection.model) return null;
    return { model: selection.model };
};

/**
 * 本轮实际生效的对话模型：手动覆盖优先，其次环境默认。
 *
 * <p>思考档位等"跟随本轮模型"的控件必须用这个值，而不是
 * {@link GLaDOSConsole#currentActiveModel}（后者是环境激活模型，供模型管理页
 * "使用中"徽章使用）。否则用户在主对话里换模型后，思考档位仍锚定环境模型。</p>
 */
GLaDOSConsole.prototype.effectiveChatModel = function () {
    const selected = this._chatModelSelection && this._chatModelSelection.model;
    return selected || this.currentActiveModel || '';
};

/** 模型列表读取失败时的可读文案，避免界面停在"读取中"。 */
GLaDOSConsole.prototype.renderChatModelControls = function () {
    const trigger = document.getElementById('chatModelTrigger');
    const triggerText = document.getElementById('chatModelTriggerText');
    const note = document.getElementById('chatModelDefaultNote');
    const options = document.getElementById('chatModelOptions');
    const search = document.getElementById('chatModelSearch');
    if (!trigger || !triggerText) return;

    const defaults = this._chatModelDefaults || { model: '' };
    const selected = this._chatModelSelection && this._chatModelSelection.model;
    const displayName = selected || defaults.model || '未配置';
    // FR-02：当前生效模型是仅生图模型（异常配置）时，触发器上就说清楚，不静默显示成普通模型。
    const effectiveEntry = this.chatModelCatalogEntry(selected || defaults.model);
    const imageOnly = this.isImageOnlyModel(effectiveEntry);
    triggerText.textContent = '模型：' + displayName + (imageOnly ? '（仅生图模型，不能用于对话）' : '');
    // 异常配置提示条：说明被丢弃的本轮选择与当前模型为何不可用。
    const imageOnlyWarning = document.getElementById('chatModelImageOnlyWarning');
    if (imageOnlyWarning) {
        const dropped = this._chatModelImageOnlyNotice || '';
        const messages = [];
        if (dropped) messages.push(`本轮选择的「${dropped}」是仅生图模型（type=image），不能用于对话，已回退。`);
        if (imageOnly) messages.push(`当前模型「${defaults.model}」是仅生图模型（type=image），不能用于对话；请在下方选择文本模型。`);
        imageOnlyWarning.textContent = messages.join(' ');
        imageOnlyWarning.hidden = messages.length === 0;
    }
    // 生图点名角标已随 OPT-IMG-002 Tab 一起移除（FR-09.4）：生图模型选择
    // 迁到 AI 生图模式的参数面板，不再挂在对话模型触发器上。
    // 覆盖环境默认时给出克制提示，用户能看出本轮换了模型。
    trigger.classList.toggle('is-overridden', Boolean(selected && selected !== defaults.model));
    trigger.title = selected && selected !== defaults.model
        ? `本轮使用 ${selected}（环境默认 ${defaults.model || '未配置'}）`
        : `当前模型：${displayName}`;
    if (note) {
        note.textContent = defaults.model
            ? `环境默认：${defaults.model}`
            : '环境未配置默认模型';
    }
    if (!options) return;
    // "跟随环境配置"按钮：仅在存在本轮覆盖时可点，与安全设置弹层的重置按钮同状态机。
    const modelReset = document.getElementById('chatModelReset');
    const hasOverride = Boolean(this._chatModelSelection && this._chatModelSelection.model);
    if (modelReset) modelReset.disabled = !hasOverride;
    this.renderChatModelOptions(search ? search.value : '');
};

/** 生图能力口径（OPT-IMG-001/002 统一）：图像/多模态类型，或声明了图像能力的模型。 */
GLaDOSConsole.prototype.isImageCapableModel = function (item) {
    if (!item) return false;
    if (item.type === 'image' || item.type === 'multimodal') return true;
    return Array.isArray(item.imageCapabilities) && item.imageCapabilities.length > 0;
};

/**
 * 仅生图模型（`type=image`）不能作为对话模型（需求 FR-02）。
 *
 * <p>后端在启动期校验与选择时都会拒绝这类模型，主对话/子代理的模型选择必须提前过滤。
 * `multimodal` 只是模态声明，仍然可选。</p>
 */
GLaDOSConsole.prototype.isImageOnlyModel = function (item) {
    return Boolean(item) && item.type === 'image';
};

/** 按名称在模型目录里查找（找不到返回 null）。 */
GLaDOSConsole.prototype.chatModelCatalogEntry = function (modelName) {
    const name = String(modelName || '');
    if (!name) return null;
    return (this._chatModelCatalog || []).find((item) => item && item.name === name) || null;
};

/** 弹层当前 Tab 已随 OPT-IMG-002 收敛：对话模型下拉只剩文本模型一个口径。 */

/** 按提供商分组渲染对话模型列表；未授权模型保留可见但不可选。 */
GLaDOSConsole.prototype.renderChatModelOptions = function (keyword) {
    const options = document.getElementById('chatModelOptions');
    if (!options) return;
    const models = Array.isArray(this._chatModelCatalog) ? this._chatModelCatalog : [];
    const defaults = this._chatModelDefaults || { model: '' };
    const selected = this._chatModelSelection && this._chatModelSelection.model;
    const needle = String(keyword || '').trim().toLowerCase();

    const matches = models.filter((item) => {
        if (!needle) return true;
        const name = String(item.name || '').toLowerCase();
        const provider = String(item.provider || '').toLowerCase();
        return name.includes(needle) || provider.includes(needle);
    });

    if (models.length === 0) {
        // 加载失败与“确实没有模型”必须区分：前者要重试，后者要去配置。
        options.innerHTML = this._chatModelError
            ? '<div class="model-options-empty">模型列表加载失败，请关闭后重试；发送时将使用服务端默认模型。</div>'
            : '<div class="model-options-empty">没有可用模型，请先在模型管理中添加。</div>';
        return;
    }

    const textMatches = matches.filter((item) => item.type !== 'image');
    if (textMatches.length === 0) {
        options.innerHTML = '<div class="model-options-empty">没有匹配的模型。</div>';
        return;
    }

    const renderOption = (item) => {
        const available = item.authorized !== false;
        const caps = [];
        if (item.supportsThinking) caps.push('✦思考');
        if (item.supportsVision) caps.push('✦识图');
        // 双能力模型在文本 Tab 保留识图/对话入口，同时标出可生图（OPT-IMG-002 边界 6）。
        if (this.isImageCapableModel(item)) caps.push('✦可生图');
        const contextSize = Number(item.maxContextSize) > 0
            ? `${Math.round(Number(item.maxContextSize) / 1000)}K` : '';
        caps.unshift(contextSize);
        const meta = caps.filter(Boolean)
            .map((text) => `<span class="model-capability">${this.escapeHtml(text)}</span>`).join('');
        return `
            <label class="model-option${available ? '' : ' is-unavailable'}">
                <input type="radio" name="chatModelChoice" value="${this.escapeHtml(item.name || '')}"
                       ${selected === item.name ? 'checked' : ''}${available ? '' : ' disabled'}>
                <span class="model-option-body">
                    <span class="model-option-name">${this.escapeHtml(item.name || '')}</span>
                    <span class="model-option-meta">${meta}${available ? '' : '<span class="model-capability">未授权</span>'}</span>
                </span>
            </label>`;
    };

    // Provider 分组（OPT-IMG-002）：标题可展开/折叠并显示模型数量；
    // 折叠状态记在实例上；当前选中项所在分组默认展开。
    const renderGroup = (provider, items) => {
        const key = 'text:' + provider;
        const hasSelection = items.some((item) => item.name === selected);
        const collapsedState = this._chatModelGroupCollapsed = this._chatModelGroupCollapsed || {};
        const collapsed = collapsedState[key] === true && !hasSelection;
        return `
            <button type="button" class="model-group-title model-group-toggle" data-group-key="${this.escapeHtml(key)}"
                    aria-expanded="${collapsed ? 'false' : 'true'}">
                <span class="model-group-name">${this.escapeHtml(provider)}</span>
                <span class="model-group-count">${items.length}</span>
                <span class="model-group-caret" aria-hidden="true">${collapsed ? '▸' : '▾'}</span>
            </button>
            <div class="model-group-body"${collapsed ? ' hidden' : ''}>${items.map(renderOption).join('')}</div>`;
    };

    const groupItems = (items) => {
        const groups = new Map();
        for (const item of items) {
            const provider = item.provider || '未指定提供商';
            if (!groups.has(provider)) groups.set(provider, []);
            groups.get(provider).push(item);
        }
        return groups;
    };

    const parts = [];
    // “跟随环境默认”置顶，选中即清除覆盖。
    if (!needle) {
        const defaultLabel = defaults.model || '未配置';
        parts.push(`
            <label class="model-option${defaults.model ? '' : ' is-unavailable'}">
                <input type="radio" name="chatModelChoice" value=""${!selected ? ' checked' : ''}${defaults.model ? '' : ' disabled'}>
                <span class="model-option-body">
                    <span class="model-option-name">跟随环境默认</span>
                    <span class="model-option-meta"><span>${this.escapeHtml(defaultLabel)}</span></span>
                </span>
            </label>`);
    }
    for (const [provider, items] of groupItems(textMatches)) {
        parts.push(renderGroup(provider, items));
    }
    options.innerHTML = parts.join('');
    options.querySelectorAll('input[name="chatModelChoice"]').forEach((input) => {
        input.addEventListener('change', () => this.applyChatModelChoice(input.value));
    });
    options.querySelectorAll('.model-group-toggle').forEach((button) => {
        button.addEventListener('click', () => {
            const key = button.dataset.groupKey;
            const collapsedState = this._chatModelGroupCollapsed = this._chatModelGroupCollapsed || {};
            const collapsed = collapsedState[key] !== true;
            collapsedState[key] = collapsed;
            button.setAttribute('aria-expanded', String(!collapsed));
            const body = button.nextElementSibling;
            if (body) body.hidden = collapsed;
            const caret = button.querySelector('.model-group-caret');
            if (caret) caret.textContent = collapsed ? '▸' : '▾';
        });
    });
};

/** 应用模型选择：只写请求级覆盖，不修改环境配置。 */
GLaDOSConsole.prototype.applyChatModelChoice = function (value) {
    const model = String(value || '').trim();
    this._chatModelSelection = model ? { model } : null;
    this.persistChatModelSelection();
    this.renderChatModelControls();
    // 换模型会改变思考协议与可用档位，同步刷新思考入口，避免显示上一个模型的档位。
    if (typeof this.loadChatReasoningControls === 'function') {
        this.loadChatReasoningControls();
    }
};

/** 按会话记录本轮文本模型选择；新建会话回到环境默认。 */
GLaDOSConsole.prototype.persistChatModelSelection = function () {
    try {
        const key = this.chatModelStorageKey();
        if (!key) return;
        if (this._chatModelSelection && this._chatModelSelection.model) {
            localStorage.setItem(key, this._chatModelSelection.model);
        } else {
            localStorage.removeItem(key);
        }
    } catch (error) {
        GLaDOSLogger.debug('Model selection persistence failed');
    }
};

GLaDOSConsole.prototype.chatModelStorageKey = function () {
    const sessionId = this.chatSessionId;
    return sessionId ? 'glados_chat_model_' + sessionId : '';
};

/** 切回该会话时恢复上次选择；模型已不存在则回退默认并提示。 */
GLaDOSConsole.prototype.restoreChatModelSelection = function () {
    this._chatModelSelection = null;
    this._chatModelImageOnlyNotice = '';
    try {
        const key = this.chatModelStorageKey();
        if (!key) return;
        const stored = localStorage.getItem(key);
        if (stored) {
            const entry = this.chatModelCatalogEntry(stored);
            if (!entry) {
                // 模型被删除后不能继续引用，清掉本地记录避免每轮都失败。
                localStorage.removeItem(key);
                this.showToast(`本轮模型「${stored}」已不可用，已回退环境默认`, 'warning');
            } else if (this.isImageOnlyModel(entry)) {
                // FR-02：仅生图模型不能作为对话模型（后端会以 400 拒绝）。
                // 不静默沿用，也不静默消失——清掉选择并在下拉里说明原因。
                localStorage.removeItem(key);
                this._chatModelImageOnlyNotice = stored;
                this.showToast(`本轮模型「${stored}」是仅生图模型（type=image），不能用于对话；已回退环境默认`, 'warning', 6000);
            } else {
                this._chatModelSelection = { model: stored };
            }
        }
    } catch (error) {
        GLaDOSLogger.debug('Model selection restore failed');
    }
};

GLaDOSConsole.prototype.closeChatModelPopover = function (returnFocus) {
    const popover = document.getElementById('chatModelPopover');
    const trigger = document.getElementById('chatModelTrigger');
    if (!popover || popover.hidden) return;
    popover.hidden = true;
    trigger?.setAttribute('aria-expanded', 'false');
    if (returnFocus) trigger?.focus();
};

GLaDOSConsole.prototype.openChatModelPopover = function () {
    // §8.4.4：同一片输入区同一时间最多一个浮层——生图弹层也要收起
    this.closeImageModePopovers?.(false);
    const popover = document.getElementById('chatModelPopover');
    const trigger = document.getElementById('chatModelTrigger');
    if (!popover || !trigger) return;
    if (!popover.hidden) {
        this.closeChatModelPopover(true);
        return;
    }
    // 三个入口共用同一片输入区，同一时间只保留一个展开；关闭其他弹层不抢焦点。
    this.closeChatComposerPopovers('chatModelPopover');
    this.renderChatModelOptions(document.getElementById('chatModelSearch')?.value || '');
    popover.hidden = false;
    this.anchorPopoverAboveTrigger(popover, trigger);
    trigger.setAttribute('aria-expanded', 'true');
    popover.querySelector('input[name="chatModelChoice"]:checked:not(:disabled)')?.focus();
};

GLaDOSConsole.prototype.bindChatModelPopover = function () {
    const trigger = document.getElementById('chatModelTrigger');
    const popover = document.getElementById('chatModelPopover');
    const search = document.getElementById('chatModelSearch');
    if (!trigger || !popover) return;
    // 页面部分（chat.html）在每次导航时整体重注入：元素级绑定必须每次重挂。
    trigger.onclick = (event) => {
        event.stopPropagation();
        this.openChatModelPopover();
    };
    search?.addEventListener('input', () => this.renderChatModelOptions(search.value));
    document.getElementById('chatModelReset')?.addEventListener('click', () => {
        // 传空值即清除本轮覆盖、恢复环境默认（与列表顶部"跟随环境默认"单选项同一逻辑）。
        this.applyChatModelChoice('');
        this.closeChatModelPopover(true);
    });
    // document 级监听只挂一次；内部按 ID 现查元素，避免持有旧 DOM 的闭包误关新弹层。
    if (this._chatModelPopoverBound) return;
    this._chatModelPopoverBound = true;
    document.addEventListener('click', (event) => {
        const currentTrigger = document.getElementById('chatModelTrigger');
        const currentPopover = document.getElementById('chatModelPopover');
        if (!currentTrigger || !currentPopover || currentPopover.hidden) return;
        const wrap = currentTrigger.closest('.model-trigger-wrap');
        const path = event.composedPath ? event.composedPath() : [];
        if (wrap && path.includes(wrap)) return;
        if (path.includes(currentPopover)) return;
        this.closeChatModelPopover(false);
    });
    document.addEventListener('keydown', (event) => {
        if (event.key === 'Escape') this.closeChatModelPopover(true);
    });
};

/** 读取环境默认模型与模型列表；失败时给出可读状态，不假装已生效。 */
GLaDOSConsole.prototype.loadChatModelControls = async function () {
    this.bindChatModelPopover();
    const status = document.getElementById('chatModelStatus');
    try {
        const [modelsResponse, configResponse] = await Promise.all([
            this.authFetch('/api/models', { cache: 'no-store' }),
            this.authFetch('/api/config/model', { cache: 'no-store' })
        ]);
        if (!modelsResponse.ok || !configResponse.ok) throw new Error('model controls unavailable');
        const models = await modelsResponse.json();
        const config = await configResponse.json();
        this._chatModelCatalog = Array.isArray(models) ? models : [];
        this._chatModelDefaults = { model: (config && config.model) || '' };
        this._chatModelError = false;
        if (status) status.textContent = '';
        this.restoreChatModelSelection();
    } catch (error) {
        GLaDOSLogger.debug('Model catalog lookup failed before chat task');
        this._chatModelCatalog = [];
        this._chatModelDefaults = { model: '' };
        // 失败状态要在弹层里如实呈现（错误态而不是空列表），重试与配置指向不同。
        this._chatModelError = true;
        if (status) status.textContent = '模型列表读取失败，发送时使用服务端默认模型。';
    }
    this.renderChatModelControls();
    // 图像模型列表与对话模型同源（同一次 /api/models），一次读取后同步刷新生图面板。
    this.renderChatImageModeControls();
};

/* ==================== AI 生图模式（需求 §14 FR-09~FR-12 / §8.4） ====================
   聊天与生图共用 chatSessionId 与同一条历史时间线，但调用链严格隔离：
   生图模式经 POST /api/image/tasks 走统一任务链路，不经主聊天模型、ReAct 或工具链，
   也不读取任何聊天上下文（FR-09.3 / FR-10.4）。输入区为「一个模式开关 + 一个共享
   工具栏槽位」互斥结构，生图参数经图标 + 单一弹层展开（§8.4）。
   ============================================================================ */

/** 生图面板的尺寸预设：与后端 parseSize 的"宽x高"口径一致，不猜测供应商专有比例名。 */
GLaDOSConsole.IMAGE_MODE_SIZES = [
    { value: '', label: '跟随模型默认' },
    { value: '1024x1024', label: '1:1 · 1024×1024' },
    { value: '1280x720', label: '16:9 · 1280×720' },
    { value: '720x1280', label: '9:16 · 720×1280' },
    { value: '768x1024', label: '3:4 · 768×1024' }
];

/** 单次生图数量上限（与 DirectImageModeService.MAX_COUNT 一致）。 */
GLaDOSConsole.IMAGE_MODE_MAX_COUNT = 4;

/** 遮罩编辑不支持时的固定提示（FR-11.3：不许承诺主体像素级不变）。 */
GLaDOSConsole.IMAGE_MODE_MASK_UNSUPPORTED =
    '当前模型/配置不支持遮罩编辑，只能按文本尽力修改，不保证主体像素级不变';

/** 当前产品模式：'chat'（默认）或 'image'。 */
GLaDOSConsole.prototype.chatMode = function () {
    return (this._chatMode === 'image' || this._chatMode === 'video') ? this._chatMode : 'chat';
};

/** 生图操作类型：'image'（创意生图）或 'edit'（智能修图）。 */
GLaDOSConsole.prototype.chatImageOperation = function () {
    return this._chatImageOperation === 'edit' ? 'edit' : 'image';
};

/** 生图模型选择（会话级持久化）；空值表示由服务端按能力自动选型。 */
GLaDOSConsole.prototype.chatImageModelStorageKey = function () {
    const sessionId = this.chatSessionId;
    return sessionId ? 'glados_image_mode_model_' + sessionId : '';
};

GLaDOSConsole.prototype.imageModeStorageKey = function (suffix) {
    const sessionId = this.chatSessionId;
    return sessionId ? 'glados_image_mode_' + suffix + '_' + sessionId : '';
};

/** 图像模型目录：type=image/multimodal 且配置了生图协议（NONE 不算）。 */
GLaDOSConsole.prototype.imageModeModels = function () {
    return (Array.isArray(this._chatModelCatalog) ? this._chatModelCatalog : []).filter((item) => {
        if (!item) return false;
        if (item.type !== 'image' && item.type !== 'multimodal') return false;
        const protocol = String(item.imageProtocol || '').toLowerCase();
        return protocol !== '' && protocol !== 'none';
    });
};

/** 视频模型目录（VGI-07）：type=video 且配置了视频协议（NONE 不算）。 */
GLaDOSConsole.prototype.videoModeModels = function () {
    return (Array.isArray(this._chatModelCatalog) ? this._chatModelCatalog : []).filter((item) => {
        if (!item) return false;
        if (item.type !== 'video') return false;
        const protocol = String(item.videoProtocol || '').toLowerCase();
        return protocol !== '' && protocol !== 'none';
    });
};

/** 当前选中的图像模型条目（未点名时返回 null）。 */
GLaDOSConsole.prototype.selectedImageModeEntry = function () {
    const name = this._chatImageModeModel;
    if (!name) return null;
    return this.imageModeModels().find((item) => item.name === name) || null;
};

/** 当前输入区可用的参考图（只取图片附件；文档不能作为图像协议输入）。 */
GLaDOSConsole.prototype.imageModeReferenceImages = function () {
    return this.imageModeReferenceFiles()
        .map((file) => file.data)
        .filter(Boolean);
};

/**
 * 当前输入区可用的参考图附件条目（返回文件对象引用，供提交快照按身份清理用）。
 *
 * <p>需求 2026-09-30 FR-01：清理必须按「提交时快照的附件身份」移除，不能无条件清空
 * pendingFiles，也不能删掉用户在请求发出后另行加入的新附件。</p>
 */
GLaDOSConsole.prototype.imageModeReferenceFiles = function () {
    return (this.pendingFiles || [])
        .filter((file) => String(file.type || '').startsWith('image/'));
};

/**
 * 遮罩编辑是否可用（FR-11.3）：所选模型协议必须是 openai_images，且参考图恰好一张。
 *
 * <p>两个条件都来自后端真实校验（ImageGenerationService 会以"仅 OpenAI Images
 * 图生图协议支持 mask"与"只支持恰好一张参考图"拒绝），前端提前同口径表达，
 * 避免用户选了遮罩却在提交时被 400 打回。</p>
 */
GLaDOSConsole.prototype.imageModeMaskSupported = function () {
    const entry = this.selectedImageModeEntry();
    if (!entry || String(entry.imageProtocol || '').toLowerCase() !== 'openai_images') return false;
    return this.imageModeReferenceImages().length === 1;
};

/** 生图设置弹层（§8.4.4）：同一时间最多打开一个。 */
GLaDOSConsole.IMAGE_MODE_POPOVERS = [
    'chatImageSizePopover', 'chatImageModelPopover', 'chatImageCountPopover', 'chatImageMorePopover'
];

/** 负面提示词会真正进入请求体的协议（与 ImageRequestBuilder 逐一核对，其余协议静默丢弃）。 */
GLaDOSConsole.IMAGE_MODE_NEGATIVE_PROTOCOLS = ['dashscope', 'sd_webui', 'comfyui'];

/** 当前操作类型下可用的图像模型：修图只列声明了 i2i 的模型，创意生图只列 t2i（§8.4.4 按操作过滤）。 */
GLaDOSConsole.prototype.imageModeModelsForOperation = function () {
    const capability = this.chatImageOperation() === 'edit' ? 'i2i' : 't2i';
    return this.imageModeModels().filter((item) => {
        const list = Array.isArray(item.imageCapabilities) ? item.imageCapabilities : [];
        return list.includes(capability);
    });
};

/**
 * 负面提示词是否会被当前模型真正发送。
 * 自动选型时服务端才决定落到哪个模型，前端无法保证不丢，因此同样视为不可用。
 */
GLaDOSConsole.prototype.imageModeNegativeSupported = function () {
    const entry = this.selectedImageModeEntry();
    if (!entry) return false;
    return GLaDOSConsole.IMAGE_MODE_NEGATIVE_PROTOCOLS
        .includes(String(entry.imageProtocol || '').toLowerCase());
};

/** 生图模式相关控件与状态的整体刷新（共享工具栏槽位、操作、模型列表、摘要、遮罩可用性、提示文案）。 */
GLaDOSConsole.prototype.renderChatImageModeControls = function () {
    const chatBtn = document.getElementById('chatModeChatBtn');
    const imageBtn = document.getElementById('chatModeImageBtn');
    const videoBtn = document.getElementById('chatModeVideoBtn');
    const toolbar = document.getElementById('chatComposerToolbar');
    const chatTools = document.getElementById('chatToolsChat');
    const imageTools = document.getElementById('chatToolsImage');
    const videoTools = document.getElementById('chatToolsVideo');
    const mode = this.chatMode();
    const isImage = mode === 'image';
    const isVideo = mode === 'video';

    // FR-02（需求 2026-09-30）：模式按钮本身已用「文案 + 选中态 + ✓ 前缀」三重表达当前
    // 模式，不再额外渲染可见的「当前：xx模式」重复提示。
    if (chatBtn) chatBtn.setAttribute('aria-pressed', String(mode === 'chat'));
    if (imageBtn) imageBtn.setAttribute('aria-pressed', String(isImage));
    if (videoBtn) videoBtn.setAttribute('aria-pressed', String(isVideo));
    // §8.4.2：三组工具共用同一行槽位，互斥显示——任意时刻只有一组在 DOM 布局里。
    if (toolbar) toolbar.dataset.mode = isImage ? 'image' : (isVideo ? 'video' : 'chat');
    if (chatTools) chatTools.hidden = isImage || isVideo;
    // 读屏提示随生图工具组一起显隐（它是工具组的子节点，不单独占行）
    if (imageTools) imageTools.hidden = !isImage;
    if (videoTools) videoTools.hidden = !isVideo;
    // 换组之后各组的宽度完全不同（聊天 869px / 生图 559px），翻页按钮的存废必须重算。
    // 紧随其后再取一次：字体与异步内容落位会改变 scrollWidth，首帧读数可能偏小。
    this.syncChatToolsNav();
    requestAnimationFrame(() => this.syncChatToolsNav());
    if (isImage) {
        // 聊天弹层不得跨模式残留（角色/模型/思考/审批/审计）。
        this.closeChatModelPopover?.(false);
        this.closeChatReasoningPopover?.(false);
        this.closeChatSecurityPopover?.(false);
        this.closeChatAuditPopover?.(false);
        this.closeChatRolePopover?.(false);
    } else if (isVideo) {
        // 视频模式与生图模式共用同一片输入区：聊天/生图弹层都不残留。
        this.closeChatModelPopover?.(false);
        this.closeChatReasoningPopover?.(false);
        this.closeChatSecurityPopover?.(false);
        this.closeChatAuditPopover?.(false);
        this.closeChatRolePopover?.(false);
        this.closeImageModePopovers(false);
        return;
    } else {
        this.closeImageModePopovers(false);
    }
    if (!imageTools) return;

    const creativeBtn = document.getElementById('chatImageOpCreative');
    const editBtn = document.getElementById('chatImageOpEdit');
    const edit = this.chatImageOperation() === 'edit';
    if (creativeBtn) creativeBtn.setAttribute('aria-pressed', String(!edit));
    if (editBtn) editBtn.setAttribute('aria-pressed', String(edit));

    // 图像模型 / 画幅 / 数量：展开式单选列表（§8.4.4，与聊天「模型」「思考」菜单同构）。
    const models = this.imageModeModelsForOperation();
    const currentModel = this._chatImageModeModel || '';
    if (currentModel && !models.some((item) => item.name === currentModel)) {
        // 点名模型被删除/失去生图协议/不支持当前操作：不能继续引用，回退自动选型。
        this._chatImageModeModel = '';
        try { localStorage.removeItem(this.chatImageModelStorageKey()); } catch (error) { /* 忽略 */ }
    }
    this.renderImageModelOptions();
    this.renderImageSizeOptions();
    this.renderImageCountOptions();

    // 负面提示词：只在会真正发送的协议下可用（§8.4.4：不显示"可选但提交后静默丢弃"）。
    const negativeInput = document.getElementById('chatImageNegativeInput');
    const negativeNote = document.getElementById('chatImageNegativeNote');
    const negativeSupported = this.imageModeNegativeSupported();
    if (negativeInput) {
        negativeInput.disabled = !negativeSupported;
        if (negativeInput.value !== (this._chatImageModeNegative || '')) {
            negativeInput.value = this._chatImageModeNegative || '';
        }
    }
    if (negativeNote) {
        negativeNote.textContent = negativeSupported
            ? '当前模型会按负面提示词排除内容。'
            : (this.selectedImageModeEntry()
                ? '当前模型的生图协议不支持负面提示词，已禁用（不会被静默丢弃）。'
                : '请先在“模型”中点名支持负面提示词的模型（DashScope / SD WebUI / ComfyUI 协议）。');
        negativeNote.classList.toggle('is-warning', !negativeSupported);
    }

    // 常驻图标的短摘要（§8.4.4：关闭弹层后结果留在图标旁，不增加常驻高度）
    const refs = this.imageModeReferenceImages().length;
    const refSummary = document.getElementById('chatImageRefSummary');
    const refBtn = document.getElementById('chatImageRefBtn');
    if (refSummary) refSummary.textContent = refs > 0 ? `参考图 ${refs}` : '参考图';
    if (refBtn) {
        const needsRef = edit && refs === 0;
        refBtn.classList.toggle('is-warning', needsRef);
        refBtn.setAttribute('aria-label', needsRef
            ? '添加参考图（智能修图需要至少一张参考图）'
            : refs > 0 ? `添加参考图（已选择 ${refs} 张）` : '添加参考图');
    }
    const sizeSummary = document.getElementById('chatImageSizeSummary');
    if (sizeSummary) {
        const value = this._chatImageModeSize || '';
        const preset = GLaDOSConsole.IMAGE_MODE_SIZES.find((item) => item.value === value);
        sizeSummary.textContent = value && preset ? preset.label.split(' · ')[0] : '跟随模型';
    }
    const modelSummary = document.getElementById('chatImageModelSummary');
    if (modelSummary) {
        modelSummary.textContent = models.length === 0 ? '无可用模型' : (this._chatImageModeModel || '自动选型');
    }
    const countSummary = document.getElementById('chatImageCountSummary');
    if (countSummary) countSummary.textContent = `${Number(this._chatImageModeCount) || 1} 张`;
    this.setImageToolLabel('chatImageSizeTrigger', '画幅', sizeSummary?.textContent);
    this.setImageToolLabel('chatImageModelTrigger', '图像模型', modelSummary?.textContent);
    this.setImageToolLabel('chatImageCountTrigger', '生成数量', countSummary?.textContent);

    // 遮罩可用性（FR-11.3）
    const maskToggle = document.getElementById('chatImageMaskToggle');
    const maskPick = document.getElementById('chatImageMaskPick');
    const maskName = document.getElementById('chatImageMaskName');
    const maskNote = document.getElementById('chatImageMaskNote');
    const supported = this.imageModeMaskSupported();
    if (maskToggle) {
        maskToggle.disabled = !supported;
        if (!supported && maskToggle.checked) {
            maskToggle.checked = false;
            this._chatImageModeMask = null;
        }
    }
    if (maskPick) maskPick.hidden = !(supported && maskToggle && maskToggle.checked);
    if (maskName) {
        maskName.textContent = (supported && this._chatImageModeMask)
            ? '遮罩：' + (this._chatImageModeMask.name || '已选择') : '';
    }
    if (maskNote) {
        if (supported) {
            maskNote.textContent = '当前模型支持遮罩编辑（仅对第一张参考图生效，遮罩区域将被重绘）。';
        } else if (edit) {
            maskNote.textContent = GLaDOSConsole.IMAGE_MODE_MASK_UNSUPPORTED;
        } else {
            maskNote.textContent = '遮罩编辑只在智能修图 + 单张参考图 + openai_images 协议下可用。';
        }
        maskNote.classList.toggle('is-warning', !supported);
    }

    // 模式提示：修图必须有参考图，创意生图不需要（FR-11.1/FR-11.2）
    const note = document.getElementById('chatImageModeNote');
    if (note) {
        if (edit && refs === 0) {
            note.textContent = '智能修图需要至少一张参考图片：请用“参考图”按钮选择参考图后再提交。';
            note.classList.add('is-warning');
        } else if (edit) {
            note.textContent = `智能修图：已选择 ${refs} 张参考图，提交时按图像数据发送（不是文件路径）。`;
            note.classList.remove('is-warning');
        } else {
            note.textContent = '创意生图：输入框原文逐字提交给图像模型，不改写、不拼接聊天上下文。';
            note.classList.remove('is-warning');
        }
    }

    // “更多”的短摘要：只标记实际生效的高级项，避免高级项默默开着却看不见
    const moreBits = [];
    if (negativeSupported && (this._chatImageModeNegative || '').trim()) moreBits.push('负面词');
    if (supported && maskToggle && maskToggle.checked) moreBits.push('遮罩');
    const moreSummary = document.getElementById('chatImageMoreSummary');
    if (moreSummary) moreSummary.textContent = moreBits.length ? moreBits.join('·') : '更多';
    this.setImageToolLabel('chatImageMoreTrigger', '更多生图设置',
        moreBits.length ? '已启用 ' + moreBits.join('、') : '');
};

/**
 * 视频模式控件刷新（VGI-07）：模型下拉只列 type=video 且配置了视频协议的模型。
 *
 * <p>视频按秒计费、成本高于图片，面板默认强调较短时长；没有可用视频模型时
 * 下拉置空并禁用，提交时后端会以 400 拦截并给出可读原因。</p>
 */
GLaDOSConsole.prototype.renderChatVideoModeControls = function () {
    const select = document.getElementById('chatVideoModelSelect');
    const models = this.videoModeModels();
    if (select) {
        const current = this._chatVideoModeModel || '';
        if (models.length === 0) {
            select.innerHTML = '<option value="">没有可用的视频模型</option>';
        } else {
            const options = ['<option value="">自动选型（服务端按能力选择）</option>'];
            for (const item of models) {
                const caps = [];
                const list = Array.isArray(item.videoCapabilities) ? item.videoCapabilities : [];
                if (list.includes('t2v')) caps.push('文生视频');
                if (list.includes('i2v')) caps.push('图生视频');
                if (list.includes('r2v')) caps.push('参考生视频');
                if (list.includes('video_edit')) caps.push('视频编辑');
                const suffix = caps.length ? `（${caps.join('/')}）` : '';
                options.push(`<option value="${this.escapeHtml(item.name)}"${current === item.name ? ' selected' : ''}>`
                    + `${this.escapeHtml(item.name)}${this.escapeHtml(suffix)}</option>`);
            }
            select.innerHTML = options.join('');
        }
        select.disabled = models.length === 0;
        if (current && !models.some((item) => item.name === current)) {
            this._chatVideoModeModel = '';
            select.value = '';
        }
    }
    const note = document.getElementById('chatVideoModeNote');
    if (note) {
        note.textContent = models.length === 0
            ? '未配置可用的视频模型：请在「模型管理」中添加类型为 video 的模型。'
            : '视频按秒计费、成本高于图片，请尽量选择较短时长。';
    }
};

/** 图标按钮的无障碍名称 = 功能名 + 当前值（§8.4.4：图标必须有可读名称，不能只靠符号）。 */
GLaDOSConsole.prototype.setImageToolLabel = function (id, name, value) {
    const el = document.getElementById(id);
    if (!el) return;
    const label = value ? `${name}：${value}` : name;
    el.setAttribute('aria-label', label);
    el.title = label;
};

/**
 * 图像模型展开列表（§8.4.4）：按提供商分组、可折叠，与聊天模型菜单同构。
 * 顶部置「自动选型」；每项标注文生图/图生图能力；未授权置灰不可选。
 */
GLaDOSConsole.prototype.renderImageModelOptions = function () {
    const options = document.getElementById('chatImageModelOptions');
    if (!options) return;
    const edit = this.chatImageOperation() === 'edit';
    const models = this.imageModeModelsForOperation();
    const selected = this._chatImageModeModel || '';
    if (models.length === 0) {
        options.innerHTML = '<div class="model-options-empty">'
            + `没有支持${edit ? '图生图' : '文生图'}的图像模型。</div>`;
        return;
    }
    const renderOption = (item) => {
        const available = item.authorized !== false;
        const list = Array.isArray(item.imageCapabilities) ? item.imageCapabilities : [];
        const caps = [];
        if (list.includes('t2i')) caps.push('文生图');
        if (list.includes('i2i')) caps.push('图生图');
        const meta = caps
            .map((text) => `<span class="model-capability">${this.escapeHtml(text)}</span>`).join('');
        return `
        <label class="model-option${available ? '' : ' is-unavailable'}">
            <input type="radio" name="chatImageModelChoice" value="${this.escapeHtml(item.name || '')}"
                ${selected === item.name ? 'checked' : ''}${available ? '' : ' disabled'}>
            <span class="model-option-body">
                <span class="model-option-name">${this.escapeHtml(item.name || '')}</span>
                <span class="model-option-meta">${meta}${available ? '' : '<span class="model-capability">未授权</span>'}</span>
            </span>
        </label>`;
    };
    const renderGroup = (provider, items) => {
        const key = 'image:' + provider;
        const hasSelection = items.some((item) => item.name === selected);
        const collapsedState = this._chatImageModelGroupCollapsed = this._chatImageModelGroupCollapsed || {};
        const collapsed = collapsedState[key] === true && !hasSelection;
        return `
        <button type="button" class="model-group-title model-group-toggle" data-image-model-group="${this.escapeHtml(key)}"
            aria-expanded="${collapsed ? 'false' : 'true'}">
            <span class="model-group-name">${this.escapeHtml(provider)}</span>
            <span class="model-group-count">${items.length}</span>
            <span class="model-group-caret" aria-hidden="true">${collapsed ? '▸' : '▾'}</span>
        </button>
        <div class="model-group-body"${collapsed ? ' hidden' : ''}>${items.map(renderOption).join('')}</div>`;
    };
    const groups = new Map();
    for (const item of models) {
        const provider = item.provider || '未指定提供商';
        if (!groups.has(provider)) groups.set(provider, []);
        groups.get(provider).push(item);
    }
    const parts = [`
        <label class="model-option">
            <input type="radio" name="chatImageModelChoice" value=""${selected ? '' : ' checked'}>
            <span class="model-option-body">
                <span class="model-option-name">自动选型</span>
                <span class="model-option-meta"><span>服务端按能力选择</span></span>
            </span>
        </label>`];
    for (const [provider, items] of groups) parts.push(renderGroup(provider, items));
    options.innerHTML = parts.join('');
    options.querySelectorAll('input[name="chatImageModelChoice"]').forEach((input) => {
        input.addEventListener('change', () => this.applyChatImageModelChoice(input.value));
    });
    options.querySelectorAll('.model-group-toggle').forEach((button) => {
        button.addEventListener('click', () => {
            const key = button.dataset.imageModelGroup;
            const collapsedState = this._chatImageModelGroupCollapsed = this._chatImageModelGroupCollapsed || {};
            const collapsed = collapsedState[key] !== true;
            collapsedState[key] = collapsed;
            button.setAttribute('aria-expanded', String(!collapsed));
            const body = button.nextElementSibling;
            if (body) body.hidden = collapsed;
            const caret = button.querySelector('.model-group-caret');
            if (caret) caret.textContent = collapsed ? '▸' : '▾';
        });
    });
};

/** 生图点名的落地：写入实例状态 + 会话级持久化，再整体刷新控件。 */
GLaDOSConsole.prototype.applyChatImageModelChoice = function (value) {
    const next = String(value || '').trim();
    this._chatImageModeModel = next;
    try {
        const key = this.chatImageModelStorageKey();
        if (key) {
            if (next) localStorage.setItem(key, next);
            else localStorage.removeItem(key);
        }
    } catch (error) {
        GLaDOSLogger.debug('Image model persistence failed');
    }
    this.renderChatImageModeControls();
};

/** 画幅展开列表（§8.4.4）：与聊天「思考」弹层同构的单选行。 */
GLaDOSConsole.prototype.renderImageSizeOptions = function () {
    const options = document.getElementById('chatImageSizeOptions');
    if (!options) return;
    const current = this._chatImageModeSize || '';
    options.innerHTML = GLaDOSConsole.IMAGE_MODE_SIZES.map((item) => `
        <label class="reasoning-option">
            <input type="radio" name="chatImageSizeChoice" value="${this.escapeHtml(item.value)}"${current === item.value ? ' checked' : ''}>
            <span>${this.escapeHtml(item.label)}</span>
        </label>`).join('');
    options.querySelectorAll('input[name="chatImageSizeChoice"]').forEach((input) => {
        input.addEventListener('change', () => {
            this._chatImageModeSize = input.value;
            try { localStorage.setItem('glados_image_mode_size', input.value); } catch (error) { /* 忽略 */ }
            this.renderChatImageModeControls();
        });
    });
};

/** 生成数量展开列表（§8.4.4）。 */
GLaDOSConsole.prototype.renderImageCountOptions = function () {
    const options = document.getElementById('chatImageCountOptions');
    if (!options) return;
    const current = Number(this._chatImageModeCount) || 1;
    const items = [];
    for (let i = 1; i <= GLaDOSConsole.IMAGE_MODE_MAX_COUNT; i += 1) items.push(i);
    options.innerHTML = items.map((count) => `
        <label class="reasoning-option">
            <input type="radio" name="chatImageCountChoice" value="${count}"${current === count ? ' checked' : ''}>
            <span>${count} 张</span>
        </label>`).join('');
    options.querySelectorAll('input[name="chatImageCountChoice"]').forEach((input) => {
        input.addEventListener('change', () => {
            this._chatImageModeCount = Number(input.value) || 1;
            try { localStorage.setItem('glados_image_mode_count', String(this._chatImageModeCount)); } catch (error) { /* 忽略 */ }
            this.renderChatImageModeControls();
        });
    });
};

/** 关闭全部生图弹层；returnFocus 时焦点回到刚才打开它的图标。 */
GLaDOSConsole.prototype.closeImageModePopovers = function (returnFocus) {
    let opener = null;
    for (const id of GLaDOSConsole.IMAGE_MODE_POPOVERS) {
        const popover = document.getElementById(id);
        if (!popover || popover.hidden) continue;
        popover.hidden = true;
        const trigger = document.querySelector(`[data-image-popover="${id}"]`);
        trigger?.setAttribute('aria-expanded', 'false');
        opener = opener || trigger;
    }
    if (returnFocus && opener) opener.focus();
};

/**
 * 打开/切换一个生图弹层（§8.4.4）：再次点击当前图标即关闭；打开新弹层自动关闭旧弹层；
 * 聊天侧弹层同一片输入区也一并收起，保证同一时间最多一个浮层。
 */
/**
 * 统一浮层锚定（MCH-05）：菜单默认在各自触发按钮正上方弹出，横向跟随按钮；
 * 按钮靠右、菜单会越出输入面板右缘时翻转到面板右侧 14px，绝不撑出视口。
 *
 * <p>生图菜单与角色/模型/思考/安全/审计五个聊天菜单共用同一套 left + is-flipped
 * 逻辑——此前聊天菜单只做翻转判断不设 left，观感上"全贴左侧、只有审计靠右"。
 * 必须在 popover.hidden = false 之后调用，否则 offsetWidth 量出 0。</p>
 */
GLaDOSConsole.prototype.anchorPopoverAboveTrigger = function (popover, trigger) {
    const composer = trigger.closest('.chat-composer');
    if (!composer) return;
    const triggerRect = trigger.getBoundingClientRect();
    const composerRect = composer.getBoundingClientRect();
    const left = Math.max(14, triggerRect.left - composerRect.left);
    const flipped = left + popover.offsetWidth > composerRect.width - 14;
    popover.classList.toggle('is-flipped', flipped);
    // 翻转时清掉内联 left，让 CSS 的 .is-flipped { right: 14px; left: auto; } 接管
    popover.style.left = flipped ? '' : `${left}px`;
};

/**
 * MCH-05：对「已打开」的弹层按当前几何重新锚定。
 *
 * <p>条带滚动 / 翻页按钮显隐 / 窗口缩放都会改变触发器的视口位置，而弹层只在
 * 打开瞬间锚定一次——此后几何再变，弹层会停在旧位置，小屏下表现为向左偏
 * 几十像素（打开时工具条被自动滚动、翻页按钮显形又让条带窗口再缩一档）。</p>
 *
 * <p>挂接点选 syncChatToolsNav()：它已被「条带 scroll、翻页状态重算、窗口
 * resize 去抖」三条路径调用，覆盖全部上述几何变化；同步执行保证与触发按钮
 * 永远同帧一致。弹层全隐藏时（常态）逐项跳过，无额外开销。</p>
 */
GLaDOSConsole.prototype.reanchorOpenComposerPopovers = function () {
    for (const [popoverId] of GLaDOSConsole.CHAT_COMPOSER_POPOVERS) {
        const popover = document.getElementById(popoverId);
        if (!popover || popover.hidden) continue;
        const trigger = document.querySelector(`[aria-controls="${popoverId}"]`);
        if (trigger) this.anchorPopoverAboveTrigger(popover, trigger);
    }
    for (const popoverId of GLaDOSConsole.IMAGE_MODE_POPOVERS) {
        const popover = document.getElementById(popoverId);
        if (!popover || popover.hidden) continue;
        const trigger = document.querySelector(`[data-image-popover="${popoverId}"]`);
        if (trigger) this.anchorPopoverAboveTrigger(popover, trigger);
    }
};

/**
 * 统一互斥关闭（TBR-01）：收起本输入区内除 `exceptId` 外的全部弹层——
 * 角色 / 模型 / 思考 / 安全 / 审计五个聊天弹层 + 四个生图弹层。
 *
 * <p>此前每个打开函数各自手写关闭列表，且四个聊天入口都漏了角色菜单，
 * 而触发按钮的 stopPropagation 又挡住了角色菜单的「外部点击关闭」兜底，
 * 造成「先开角色再开其他菜单，两个菜单同时展开」。统一入口消除手写清单，
 * 新增弹层时不会再漏。</p>
 *
 * <p>关闭一律传 false（不抢焦点），保持既有互斥语义；正在打开的弹层自己跳过。</p>
 */
GLaDOSConsole.CHAT_COMPOSER_POPOVERS = [
    ['chatRolePopover', 'closeChatRolePopover'],
    ['chatModelPopover', 'closeChatModelPopover'],
    ['chatReasoningPopover', 'closeChatReasoningPopover'],
    ['chatSecurityPopover', 'closeChatSecurityPopover'],
    ['chatAuditPopover', 'closeChatAuditPopover']
];

GLaDOSConsole.prototype.closeChatComposerPopovers = function (exceptId) {
    for (const [id, closer] of GLaDOSConsole.CHAT_COMPOSER_POPOVERS) {
        if (id === exceptId) continue;
        const popover = document.getElementById(id);
        if (popover && !popover.hidden) {
            this[closer]?.(false);
        }
    }
    this.closeImageModePopovers?.(false);
};

GLaDOSConsole.prototype.toggleImageModePopover = function (id) {
    const popover = document.getElementById(id);
    const trigger = document.querySelector(`[data-image-popover="${id}"]`);
    if (!popover || !trigger) return;
    if (!popover.hidden) {
        this.closeImageModePopovers(true);
        return;
    }
    // 生图弹层与五个聊天弹层共用同一片输入区：统一互斥入口，不再逐个手写关闭清单
    this.closeChatComposerPopovers(null);
    this.renderChatImageModeControls();
    popover.hidden = false;
    this.anchorPopoverAboveTrigger(popover, trigger);
    trigger.setAttribute('aria-expanded', 'true');
    popover.querySelector('input[type="radio"]:not(:disabled), input[type="text"]:not(:disabled)')?.focus();
};

/** 切换产品模式：只改输入区状态与提交链路，不新建会话、不丢历史（FR-09.1/FR-12.2）。 */
GLaDOSConsole.prototype.setChatMode = function (mode) {
    const next = (mode === 'image' || mode === 'video') ? mode : 'chat';
    this._chatMode = next;
    try {
        localStorage.setItem('glados_chat_mode', next);
    } catch (error) {
        GLaDOSLogger.debug('Chat mode persistence failed');
    }
    const input = document.getElementById('chatInput');
    if (input) {
        input.placeholder = next === 'image'
            ? '描述要生成的画面（Enter 提交生图，Shift+Enter 换行）'
            : next === 'video'
                ? '描述要生成的视频（Enter 提交，Shift+Enter 换行）'
                : '输入消息...（Enter 发送，Shift+Enter 换行）';
    }
    this.renderChatImageModeControls();
    this.renderChatVideoModeControls();
    this.updateSendButtonMode();
};

/** 恢复上次使用的产品模式（默认聊天），并恢复该会话的生图参数选择。 */
GLaDOSConsole.prototype.restoreChatImageModeSelection = function () {
    this._chatImageModeModel = '';
    this._chatImageModeMask = null;
    try {
        const storedMode = localStorage.getItem('glados_chat_mode');
        this._chatMode = (storedMode === 'image' || storedMode === 'video') ? storedMode : 'chat';
    } catch (error) {
        this._chatMode = 'chat';
    }
    try {
        const key = this.chatImageModelStorageKey();
        const stored = key ? localStorage.getItem(key) : '';
        if (stored && this.imageModeModels().some((item) => item.name === stored)) {
            this._chatImageModeModel = stored;
        } else if (stored && key) {
            localStorage.removeItem(key);
        }
    } catch (error) {
        GLaDOSLogger.debug('Image mode selection restore failed');
    }
    try {
        const videoKey = this.chatVideoModelStorageKey();
        const storedVideo = videoKey ? localStorage.getItem(videoKey) : '';
        if (storedVideo && this.videoModeModels().some((item) => item.name === storedVideo)) {
            this._chatVideoModeModel = storedVideo;
        } else {
            this._chatVideoModeModel = '';
            if (storedVideo && videoKey) localStorage.removeItem(videoKey);
        }
    } catch (error) {
        GLaDOSLogger.debug('Video mode selection restore failed');
    }
    this._chatImageModeSize = '';
    try {
        const stored = localStorage.getItem('glados_image_mode_size');
        if (stored && GLaDOSConsole.IMAGE_MODE_SIZES.some((item) => item.value === stored)) {
            this._chatImageModeSize = stored;
        }
    } catch (error) { /* 忽略本地存储不可用 */ }
    this._chatImageModeCount = 1;
    try {
        const stored = Number(localStorage.getItem('glados_image_mode_count'));
        if (stored >= 1 && stored <= GLaDOSConsole.IMAGE_MODE_MAX_COUNT) {
            this._chatImageModeCount = stored;
        }
    } catch (error) { /* 忽略本地存储不可用 */ }
    // 操作类型不跨会话记住：每次进入都从"创意生图"开始，避免上次的修图态误投。
    this._chatImageOperation = 'image';
    // 负面提示词属于单次高级项，不跨会话持久化（默认关闭，§8.4.4）
    this._chatImageModeNegative = '';
};
/** 绑定模式切换与生图参数控件（每次页面重注入都必须重挂元素级绑定）。 */
GLaDOSConsole.prototype.bindChatImageMode = function () {
    const chatBtn = document.getElementById('chatModeChatBtn');
    const imageBtn = document.getElementById('chatModeImageBtn');
    const videoBtn = document.getElementById('chatModeVideoBtn');
    if (!chatBtn || !imageBtn) return;

    chatBtn.onclick = () => this.setChatMode('chat');
    imageBtn.onclick = () => this.setChatMode('image');
    if (videoBtn) videoBtn.onclick = () => this.setChatMode('video');

    const opCreative = document.getElementById('chatImageOpCreative');
    const opEdit = document.getElementById('chatImageOpEdit');
    // 防御：元素缺失时只告警并跳过，绝不能因一个元素缺失抛异常，
    // 导致后面的「画幅/模型/数量/更多」弹层触发器全部漏绑（底部菜单点不动）。
    if (!opCreative || !opEdit) {
        GLaDOSLogger.warn('Image mode operation buttons missing; skipping op binding',
            { opCreative: !!opCreative, opEdit: !!opEdit });
    } else {
        opCreative.onclick = () => { this._chatImageOperation = 'image'; this.renderChatImageModeControls(); };
        opEdit.onclick = () => {
            this._chatImageOperation = 'edit';
            this.renderChatImageModeControls();
            this.updateSendButtonMode();
            // §8.4.3：未选参考图时点击修图应引导上传，而不是静默切换后在提交时失败
            if (this.imageModeReferenceImages().length === 0) {
                this.showToast('智能修图需要参考图：请选择一张要编辑的图片', 'info');
                document.getElementById('imageUpload')?.click();
            }
        };
    }
    const refBtn = document.getElementById('chatImageRefBtn');
    if (refBtn) refBtn.onclick = () => document.getElementById('imageUpload')?.click();

    // 生图设置图标：每个图标打开自己的弹层（元素级绑定每次重注入都重挂）
    document.querySelectorAll('#chatToolsImage [data-image-popover]').forEach((trigger) => {
        trigger.onclick = (event) => {
            event.stopPropagation();
            this.toggleImageModePopover(trigger.dataset.imagePopover);
        };
    });
    const negativeInput = document.getElementById('chatImageNegativeInput');
    if (negativeInput) {
        negativeInput.oninput = () => {
            this._chatImageModeNegative = negativeInput.value;
            const moreSummary = document.getElementById('chatImageMoreSummary');
            if (moreSummary) this.renderChatImageModeControls();
        };
    }
    // document 级监听只挂一次；内部按 ID 现查元素（partial 重注入后旧闭包不能误关新弹层）
    if (!this._imageModePopoverBound) {
        this._imageModePopoverBound = true;
        document.addEventListener('click', (event) => {
            const path = event.composedPath ? event.composedPath() : [];
            const open = GLaDOSConsole.IMAGE_MODE_POPOVERS
                .map((id) => document.getElementById(id))
                .filter((popover) => popover && !popover.hidden);
            if (open.length === 0) return;
            if (open.some((popover) => path.includes(popover))) return;
            if (path.some((node) => node && node.dataset && node.dataset.imagePopover)) return;
            this.closeImageModePopovers(false);
        });
        document.addEventListener('keydown', (event) => {
            if (event.key === 'Escape') this.closeImageModePopovers(true);
        });
    }

    // 模型 / 画幅 / 数量的选择与持久化绑定已移入各 render*Options（元素随 innerHTML 重建，
    // 必须在每次渲染后重挂），这里不再逐个绑定。

    const maskToggle = document.getElementById('chatImageMaskToggle');
    const maskUpload = document.getElementById('chatImageMaskUpload');
    const maskPick = document.getElementById('chatImageMaskPick');
    if (maskToggle && maskUpload && maskPick) {
        maskToggle.onchange = () => {
            if (!maskToggle.checked) this._chatImageModeMask = null;
            this.renderChatImageModeControls();
        };
        maskPick.onclick = () => maskUpload.click();
        maskUpload.onchange = async () => {
            const file = maskUpload.files && maskUpload.files[0];
            maskUpload.value = '';
            if (!file) return;
            if (!String(file.type || '').startsWith('image/')) {
                this.showToast('遮罩必须是图片文件', 'warning');
                return;
            }
            try {
                const data = await this.readFileAsBase64(file);
                const comma = String(data).indexOf(',');
                this._chatImageModeMask = {
                    name: file.name,
                    mimeType: String(file.type || 'image/png'),
                    base64Data: comma > 0 ? String(data).substring(comma + 1) : ''
                };
            } catch (error) {
                GLaDOSLogger.error('Failed to read mask image:', error);
                this.showToast('遮罩图片读取失败，请重试', 'error');
                return;
            }
            this.renderChatImageModeControls();
        };
    }

    // 参考图增删会改变遮罩可用性（恰好一张才可用），预览区刷新后必须重算一次。
    this.restoreChatImageModeSelection();
    this.renderChatImageModeControls();

    // 视频模式控件（VGI-07）：模型/时长/分辨率三个下拉 + 会话级模型选择持久化。
    const videoModelSelect = document.getElementById('chatVideoModelSelect');
    if (videoModelSelect) {
        videoModelSelect.onchange = () => {
            const value = String(videoModelSelect.value || '').trim();
            this._chatVideoModeModel = value;
            try {
                const key = this.chatVideoModelStorageKey();
                if (key) {
                    if (value) localStorage.setItem(key, value);
                    else localStorage.removeItem(key);
                }
            } catch (error) {
                GLaDOSLogger.debug('Video model persistence failed');
            }
            this.renderChatVideoModeControls();
        };
    }
    this.renderChatVideoModeControls();
};

/** 视频模型选择（会话级持久化）存储键。 */
GLaDOSConsole.prototype.chatVideoModelStorageKey = function () {
    const sessionId = this.chatSessionId;
    return sessionId ? 'glados_video_mode_model_' + sessionId : '';
};

/**
 * 当前在布局里的工具组条带（§8.4.2：两组互斥显示，同一时间只有一组可见）。
 *
 * @returns {HTMLElement|null}
 */
GLaDOSConsole.prototype.visibleChatToolsStrip = function () {
    return document.querySelector('#chatToolsSlot > .chat-composer-tools:not([hidden])');
};

/**
 * 重算工具行翻页按钮的存废（§8.4）。
 *
 * <p>判据只有一条：该方向是否确实还有看不见的控件。两侧都不够长时
 * 两个按钮都隐藏，条带拿回满宽——所以宽屏下这个特性是彻底零占位的。</p>
 */
GLaDOSConsole.prototype.syncChatToolsNav = function () {
    const strip = this.visibleChatToolsStrip();
    const prev = document.getElementById('chatToolsPrevBtn');
    const next = document.getElementById('chatToolsNextBtn');
    if (strip && prev && next) {
        // 1px 容差：亚像素布局下 scrollLeft 会停在 0.5 这类位置上。
        const max = strip.scrollWidth - strip.clientWidth;
        prev.hidden = max <= 1 || strip.scrollLeft <= 1;
        next.hidden = max <= 1 || strip.scrollLeft >= max - 1;
    }
    // MCH-05：翻页按钮显隐会改变条带窗口宽度、进而移动触发按钮；与 scroll/resize
    // 同属「打开后几何变化」，打开中的弹层必须重锚（见 reanchorOpenComposerPopovers）。
    this.reanchorOpenComposerPopovers?.();
};

/**
 * 工具行整屏翻页（§8.4）：点一次，条带平移一屏，左侧控件移出、右侧控件移入。
 *
 * @param {'prev'|'next'} direction
 */
GLaDOSConsole.prototype.pageChatTools = function (direction) {
    const strip = this.visibleChatToolsStrip();
    if (!strip) return;
    const max = Math.max(0, strip.scrollWidth - strip.clientWidth);
    const step = Math.max(80, strip.clientWidth);
    let target = direction === 'prev' ? strip.scrollLeft - step : strip.scrollLeft + step;
    // 贴着边界时直接归位：整屏步长很容易在末端留下几十像素的尾巴，
    // 那样"回到开头"要点两次，看起来像第一次没生效。
    const EDGE_SNAP = 80;
    if (target <= EDGE_SNAP) target = 0;
    else if (target >= max - EDGE_SNAP) target = max;
    strip.scrollLeft = Math.max(0, Math.min(max, target));
    // 瞬时跳转（暗色/极简）下 scrollLeft 已立即生效，直接同步一次省掉一帧延迟；
    // 亮色华丽的平滑滚动会持续派发 scroll 事件，按钮状态由事件继续收敛。
    this.syncChatToolsNav();
};

/**
 * 绑定工具行翻页（§8.4）：每次页面重注入都必须重挂。
 *
 * <p>用 onscroll/onclick 属性赋值而非 addEventListener——条带与按钮都是每次
 * 注入的新节点，属性赋值天然幂等，同一节点重复绑定也不会叠加监听。</p>
 */
GLaDOSConsole.prototype.bindChatToolsNav = function () {
    const prev = document.getElementById('chatToolsPrevBtn');
    const next = document.getElementById('chatToolsNextBtn');
    if (!prev || !next) return;
    prev.onclick = () => this.pageChatTools('prev');
    next.onclick = () => this.pageChatTools('next');

    // 两个条带都要挂：切模式换的是可见的那一个。键盘 Tab 聚焦也会触发滚动，
    // 按钮状态必须跟着走，否则会出现"箭头还在，但其实已经到头了"。
    ['chatToolsChat', 'chatToolsImage', 'chatToolsVideo'].forEach((id) => {
        const strip = document.getElementById(id);
        if (strip) strip.onscroll = () => this.syncChatToolsNav();
    });
    this.syncChatToolsNav();

    // 视口变化会改变可见宽度，按钮存废要重算。窗口级监听只挂一次，
    // 内部按 ID 现查元素，避免持有旧 DOM 的闭包操作已重注入的节点。
    if (this._chatToolsNavResizeBound) return;
    this._chatToolsNavResizeBound = true;
    let resizeTimer = null;
    window.addEventListener('resize', () => {
        if (resizeTimer) clearTimeout(resizeTimer);
        resizeTimer = setTimeout(() => this.syncChatToolsNav(), 120);
    });
};

/**
 * 生图模式提交：直接请求图像服务，不经主聊天模型（FR-09.3/FR-09.5）。
 *
 * <p>参数全部来自用户显式选择；数量越界、修图无参考图、遮罩不可用等
 * 在提交前拦截并给出可读原因（FR-11.1）。</p>
 */
GLaDOSConsole.prototype.sendImageModeMessage = async function () {
    const input = document.getElementById('chatInput');
    const sendBtn = document.getElementById('sendBtn');
    const sessionId = this.chatSessionId;
    const prompt = input ? input.value : '';
    // FR-10.1：提示词逐字提交——不做 trim 之外的任何改写、不拼接聊天上下文。
    if (!String(prompt || '').trim()) {
        this.showToast('请输入生图描述后再提交', 'warning');
        return;
    }
    if (this._imageModeInFlight) {
        this.showToast('上一张图片还在生成中，请稍候', 'warning');
        return;
    }
    if (this.isCurrentSessionTaskRunning()) {
        this.showToast('当前对话任务正在执行，完成后再提交生图请求', 'warning');
        return;
    }
    if (this.botChannelContext) {
        this.showToast('BOT 通道会话不支持 AI 生图模式', 'warning');
        return;
    }

    const edit = this.chatImageOperation() === 'edit';
    // FR-01：先快照本次要提交的参考图附件对象（供受理成功后按身份清理），再据此构造请求。
    const submittedRefFiles = this.imageModeReferenceFiles();
    const references = submittedRefFiles.map((file) => file.data).filter(Boolean);
    if (edit && references.length === 0) {
        this.showToast('智能修图需要至少一张参考图片：请用 ＋ 选择参考图后再提交', 'warning');
        return;
    }
    const count = Number(this._chatImageModeCount) || 1;
    if (count < 1 || count > GLaDOSConsole.IMAGE_MODE_MAX_COUNT) {
        this.showToast(`生成数量必须在 1~${GLaDOSConsole.IMAGE_MODE_MAX_COUNT} 之间，当前：${count}`, 'warning');
        return;
    }
    const maskToggle = document.getElementById('chatImageMaskToggle');
    let mask = null;
    if (maskToggle && maskToggle.checked) {
        if (!this.imageModeMaskSupported()) {
            this.showToast(GLaDOSConsole.IMAGE_MODE_MASK_UNSUPPORTED, 'warning');
            return;
        }
        if (!this._chatImageModeMask || !this._chatImageModeMask.base64Data) {
            this.showToast('已开启遮罩编辑，请先选择遮罩图片或取消勾选', 'warning');
            return;
        }
        mask = { mimeType: this._chatImageModeMask.mimeType, base64Data: this._chatImageModeMask.base64Data };
    }

    // PPO-07：用户确认过优化文案时，prompt 提交原文、finalPrompt 提交优化后文案并打标；
    // 未优化时保持逐字提交（finalPrompt 缺省 = 原文，由后端 FR-10.1 兜底）。
    const promptOptimized = this._optimizePendingOptimized === true;
    const originalPrompt = promptOptimized ? (this._optimizePendingOriginal || prompt) : prompt;
    const payload = {
        sessionId,
        mode: edit ? 'edit' : 'image',
        prompt: originalPrompt,
        promptOptimized,
        model: this._chatImageModeModel || '',
        size: this._chatImageModeSize || '',
        count,
        // 只有会被真正发送的协议才提交负面提示词；不支持时控件已禁用，这里再兜底为空
        negativePrompt: this.imageModeNegativeSupported()
            ? String(this._chatImageModeNegative || '').trim() : ''
    };
    if (promptOptimized) payload.finalPrompt = prompt;
    if (references.length > 0) payload.referenceImages = references;
    if (mask) payload.mask = mask;
    // 优化标记已固化进 payload（重试复用同一请求体），本地状态即时作废，避免污染下一次输入。
    this._optimizePendingOptimized = false;
    this._optimizePendingOriginal = null;

    // 提示词已随 payload 提交：清空输入框（失败时会由 restorePrompt 还原）
    if (input) {
        input.value = '';
        input.style.height = 'auto';
    }
    // 需求 §8.2 任务式提交：立即创建任务 → 占位卡 → 结构化 IMAGE_* 事件流推进；
    // 不再使用阻塞的 /api/image/generate（生图面板没有任何聊天流参与，FR-09.3 不变）。
    // FR-01：只有服务端明确受理（返回有效 taskId）后才消费本次已提交的参考图。
    await this.submitImageTaskRequest(payload, { restorePrompt: prompt, clearSubmittedRefs: submittedRefFiles });
};

/**
 * 提交一次生图任务并接管其占位卡生命周期（sendImageModeMessage 与"失败重试"共用）。
 *
 * @param {object} payload 任务创建请求体（与 /api/image/generate 同构，含 sessionId）
 * @param {object} [options] restorePrompt：创建失败时把提示词还给输入框
 */
/**
 * 把受控 uploads/reference-images/ 引用取回并转成 data URL（MCH-04 重试链路）。
 *
 * <p>刷新恢复的任务卡重试时，payload 里可能是任务详情投影的受控引用；
 * 重试请求体必须回到 data URL 协议（parseImageInput 会把非 data: 文本当 URL 处理）。
 * 取回失败返回空串，由调用方决定是否继续。</p>
 */
GLaDOSConsole.prototype.fetchReferenceAsDataUrl = async function (reference) {
    const url = this.getFileUrl(reference);
    if (!url) return '';
    try {
        const response = await this.authFetch(url);
        if (!response.ok) return '';
        const blob = await response.blob();
        return await new Promise((resolve) => {
            const reader = new FileReader();
            reader.onload = () => resolve(String(reader.result || ''));
            reader.onerror = () => resolve('');
            reader.readAsDataURL(blob);
        });
    } catch (error) {
        return '';
    }
};

GLaDOSConsole.prototype.submitImageTaskRequest = async function (payload, options = {}) {
    const sendBtn = document.getElementById('sendBtn');
    this._imageModeInFlight = true;
    if (sendBtn) {
        sendBtn.classList.add('loading');
        sendBtn.disabled = true;
        sendBtn.title = '正在生成图片…';
        sendBtn.setAttribute('aria-label', '正在生成图片');
    }
    let task = null;
    try {
        // MCH-04：提交路径的参考图本就是 data URL（逐个放行）；恢复任务重试时把
        // 受控引用转回 data URL。全部失效则直接中止——智能修图缺参考图必被 400 拦截，
        // 提前给出可读原因比打一次注定失败的请求更诚实。
        if (Array.isArray(payload.referenceImages) && payload.referenceImages.length > 0) {
            const resolved = [];
            for (const ref of payload.referenceImages) {
                resolved.push(String(ref || '').startsWith('data:')
                    ? ref : await this.fetchReferenceAsDataUrl(ref));
            }
            if (resolved.every((ref) => !ref)) {
                this.showToast('参考图已失效，无法重试：请重新上传参考图后再提交', 'warning');
                this.releaseImageTaskInFlight();
                return;
            }
            payload.referenceImages = resolved.filter(Boolean);
        }
        const response = await this.authFetch('/api/image/tasks', {
            method: 'POST',
            headers: { 'Content-Type': 'application/json' },
            body: JSON.stringify(payload)
        });
        let body = null;
        try {
            body = await response.json();
        } catch (ignored) {
            body = null;
        }
        if (!response.ok || !body || !body.taskId) {
            this.appendImageModeError(response.status,
                (body && (body.error || body.message)) || '');
            if (options.restorePrompt) this.restoreImageModePrompt(options.restorePrompt);
            this.releaseImageTaskInFlight();
            return;
        }
        task = body;
    } catch (error) {
        this.appendImageModeError(0, error && error.message ? error.message : '网络请求失败');
        if (options.restorePrompt) this.restoreImageModePrompt(options.restorePrompt);
        this.releaseImageTaskInFlight();
        return;
    }
    // FR-01：服务端已受理（taskId 有效）——从待发送区移除本次已提交的参考图，并刷新预览。
    // 按提交时快照的附件身份移除，不误删请求期间新增的附件；失败/重试路径不触发清理。
    if (options.clearSubmittedRefs && options.clearSubmittedRefs.length > 0) {
        this.pendingFiles = (this.pendingFiles || [])
            .filter((file) => !options.clearSubmittedRefs.includes(file));
        this.updateFilePreview();
    }
    // 任务创建成功：先建占位卡再订阅事件流（§5.2 占位卡先于任何上游结果出现）
    const wrap = this.createImageTaskCard(task, payload);
    this.trackImageTask(task, wrap, payload);
};

/** 统一生图任务阶段 → 卡片主文案（§6.2/§7.2；无结构化进度时始终是文字 + 不定进度）。 */
GLaDOSConsole.IMAGE_TASK_PHASE_LABELS = {
    CREATED: '任务已创建',
    AWAITING_AUTHORIZATION: '等待确认费用',
    SUBMITTING: '正在提交生图请求',
    SUBMITTED: '已提交，等待受理',
    QUEUED: '排队中',
    GENERATING: '正在生成图片',
    IN_PROGRESS: '正在生成图片',
    DOWNLOADING: '正在取回图片',
    VALIDATING: '正在校验图片',
    UNKNOWN: '结果未知'
};

/**
 * 创建同步/异步共用的图片占位卡（需求 §6/§10）。
 *
 * <p>卡片带 role=status + aria-live=polite；不定进度用动态光带表达，
 * 只有 progressSource=STRUCTURED_PROVIDER 且数值合法时才显示百分比（§5.3）；
 * 占位区保持固定比例容器，成功后就地替换，避免页面跳动（§10.3）。</p>
 *
 * @param {object} task 任务对象（POST /api/image/tasks 响应或任务详情）
 * @param {object} payload 提交请求体（保存用于失败重试——重试必须创建新任务；
 *   referenceImages 提交路径是 data URL，恢复路径是受控 uploads 引用）
 * @returns {Element} .image-task-message 消息容器（占位卡替换后容器保持稳定）
 */
GLaDOSConsole.prototype.createImageTaskCard = function (task, payload) {
    const messagesDiv = document.getElementById('chatMessages');
    if (!messagesDiv) return null;
    messagesDiv.querySelector('.chat-welcome')?.remove();
    const wrap = document.createElement('div');
    wrap.className = 'message assistant image-task-message';
    wrap.dataset.taskId = (task && task.taskId) || '';
    const isEdit = (task && task.operation === 'I2I')
        || (payload && payload.mode === 'edit');
    const refCount = payload && Array.isArray(payload.referenceImages)
        ? payload.referenceImages.length : 0;
    const subtitleBits = [];
    if (task && task.model) subtitleBits.push(task.model);
    if (refCount > 0) subtitleBits.push(`已附 ${refCount} 张参考图`);
    if (task && task.executionMode === 'ASYNC') subtitleBits.push('异步任务');
    const wrapHtml = `
        <div class="message-mode-badge${isEdit ? ' is-edit' : ''}"><span>${isEdit ? '智能修图' : '创意生图'}</span></div>
        <div class="image-task-card" role="status" aria-live="polite" data-phase="${(task && task.phase) || 'CREATED'}" data-task-id="${(task && task.taskId) || ''}">
            <div class="image-task-visual" aria-hidden="true"><div class="image-task-shimmer"></div></div>
            <div class="image-task-info">
                <div class="image-task-title">正在生成图片</div>
                <div class="image-task-subtitle">${this.escapeHtml(subtitleBits.join(' · '))}</div>
                <div class="image-task-hint">图片生成完成后会显示在这里</div>
                <div class="image-task-progress" hidden></div>
            </div>
            <div class="image-task-actions">
                <button type="button" class="image-task-btn" data-image-task-action="cancel">取消</button>
            </div>
            <div class="image-task-confirm" role="alert" hidden>
                <div class="image-task-confirm-title">费用未知，需确认后才会开始生成</div>
                <div class="image-task-confirm-text"></div>
                <div class="image-task-confirm-actions">
                    <button type="button" class="image-task-btn" data-image-task-action="confirm-cancel">暂不生成</button>
                    <button type="button" class="image-task-btn is-primary" data-image-task-action="confirm-go">确认生成</button>
                </div>
            </div>
            <div class="image-task-error" role="alert" hidden>
                <div class="image-task-error-title">图片生成失败</div>
                <div class="image-task-error-message"></div>
                <div class="image-task-error-code"></div>
                <div class="image-task-error-actions">
                    <button type="button" class="image-task-btn" data-image-task-action="retry">重试</button>
                </div>
            </div>
            <div class="image-task-unknown" role="alert" hidden>
                <div class="image-task-unknown-title">图片结果未知</div>
                <div class="image-task-unknown-message"></div>
                <div class="image-task-unknown-cost"></div>
                <div class="image-task-unknown-code"></div>
                <div class="image-task-unknown-actions">
                    <button type="button" class="image-task-btn" data-image-task-action="retry-confirm">确认后重试</button>
                </div>
                <div class="image-task-retry-confirm" hidden>
                    <div class="image-task-retry-text"></div>
                    <div class="image-task-retry-actions">
                        <button type="button" class="image-task-btn" data-image-task-action="retry-cancel">先不重试</button>
                        <button type="button" class="image-task-btn is-primary" data-image-task-action="retry-go">确认重试</button>
                    </div>
                </div>
            </div>
        </div>`;
    wrap.innerHTML = wrapHtml;
    if (payload && payload.prompt) {
        const promptEl = document.createElement('div');
        promptEl.className = 'message-image-prompt';
        promptEl.textContent = payload.prompt;
        wrap.insertBefore(promptEl, wrap.querySelector('.image-task-card'));
    }
    this.insertImageTaskRefThumbnails(wrap, payload?.referenceImages);
    const card = wrap.querySelector('.image-task-card');
    const cancelBtn = card.querySelector('[data-image-task-action="cancel"]');
    if (cancelBtn) {
        cancelBtn.onclick = () => this.cancelImageTask((task && task.taskId) || '');
    }
    const retryBtn = card.querySelector('[data-image-task-action="retry"]');
    if (retryBtn) {
        retryBtn.hidden = true;
        retryBtn.onclick = () => this.submitImageTaskRequest(payload);
    }
    const confirmGo = card.querySelector('[data-image-task-action="confirm-go"]');
    if (confirmGo) confirmGo.onclick = () => this.confirmImageTaskCost(wrap);
    const confirmCancel = card.querySelector('[data-image-task-action="confirm-cancel"]');
    if (confirmCancel) confirmCancel.onclick = () => this.cancelImageTask((task && task.taskId) || '');
    const retryConfirmBtn = card.querySelector('[data-image-task-action="retry-confirm"]');
    if (retryConfirmBtn) retryConfirmBtn.onclick = () => this.requestImageTaskRetry(wrap);
    const retryCancelBtn = card.querySelector('[data-image-task-action="retry-cancel"]');
    if (retryCancelBtn) {
        retryCancelBtn.onclick = () => {
            const block = card.querySelector('.image-task-retry-confirm');
            if (block) block.hidden = true;
        };
    }
    const retryGoBtn = card.querySelector('[data-image-task-action="retry-go"]');
    if (retryGoBtn) retryGoBtn.onclick = () => this.confirmImageTaskRetry(wrap, payload);
    // 费用未知的计划停在等待授权：卡片当场给出确认入口，不发起任何生图请求（§8.4）
    if (task && task.phase === 'AWAITING_AUTHORIZATION') {
        this.showImageTaskCostConfirm(wrap, task);
    }
    messagesDiv.appendChild(wrap);
    messagesDiv.scrollTop = messagesDiv.scrollHeight;
    return wrap;
};

/**
 * 在任务卡里渲染参考图缩略图（MCH-01）：提交路径传 payload.referenceImages
 * （data URL，getFileUrl 原样放行），刷新恢复路径传任务详情投影里的
 * 受控 uploads/reference-images/ 引用（解析成 /api/files/...）。
 * 成功/失败/取消各态都保留；数量与副标题「已附 N 张参考图」一致。
 */
GLaDOSConsole.prototype.insertImageTaskRefThumbnails = function (wrap, referenceImages) {
    if (!wrap) return;
    const refs = Array.isArray(referenceImages) ? referenceImages : [];
    if (refs.length === 0) return;
    const strip = document.createElement('div');
    strip.className = 'image-task-refs';
    let rendered = 0;
    refs.forEach((ref, index) => {
        const src = this.getFileUrl(ref);
        if (!src) return;
        const img = document.createElement('img');
        img.className = 'image-task-ref';
        img.src = src;
        img.alt = `参考图 ${index + 1}/${refs.length}`;
        img.loading = 'lazy';
        strip.appendChild(img);
        rendered += 1;
    });
    if (rendered > 0) wrap.insertBefore(strip, wrap.querySelector('.image-task-card'));
};

/** 释放"单次生图进行中"状态并恢复发送按钮。 */
GLaDOSConsole.prototype.releaseImageTaskInFlight = function () {
    this._imageModeInFlight = false;
    const sendBtn = document.getElementById('sendBtn');
    if (sendBtn) {
        sendBtn.classList.remove('loading');
        sendBtn.disabled = false;
    }
    this.updateSendButtonMode();
};

/** 取消按钮：请求服务端取消，最终状态以事件流/详情为准（不伪造成功，§8.2）。 */
GLaDOSConsole.prototype.cancelImageTask = async function (taskId) {
    if (!taskId) return;
    try {
        const response = await this.authFetch(
            '/api/image/tasks/' + encodeURIComponent(taskId) + '/cancel', { method: 'POST' });
        const body = await response.json().catch(() => null);
        if (!response.ok || !body || body.accepted === false) {
            this.showToast((body && body.message) || '任务已结束，无法取消', 'warning');
        }
    } catch (error) {
        this.showToast('取消请求失败：' + (error && error.message ? error.message : '网络错误'), 'warning');
    }
};

/**
 * 订阅任务事件流并驱动占位卡（§5/§7）。
 *
 * <p>断开连接不会取消任务：流意外结束后退回轮询任务详情恢复状态（§7.3）；
 * 同一任务同时只有一个活动订阅者（重复恢复时跳过）。</p>
 */
GLaDOSConsole.prototype.trackImageTask = async function (task, card, payload) {
    const taskId = (task && task.taskId) || '';
    if (!taskId) return;
    if (!this._imageTaskTracking) this._imageTaskTracking = new Set();
    if (this._imageTaskTracking.has(taskId)) return;
    this._imageTaskTracking.add(taskId);
    const state = { finished: false };
    try {
        const response = await this.authFetch(
            '/api/image/tasks/' + encodeURIComponent(taskId) + '/events');
        if (response.ok && response.body) {
            const reader = response.body.getReader();
            const decoder = new TextDecoder();
            let lineBuffer = '';
            let streamDone = false;
            while (!streamDone) {
                const { done, value } = await reader.read();
                if (done) break;
                lineBuffer += decoder.decode(value, { stream: true });
                const lines = lineBuffer.split('\n');
                lineBuffer = lines.pop();
                for (const line of lines) {
                    if (!line.startsWith('data:')) continue;
                    const data = line.slice(5).replace(/^ /, '');
                    if (data === '[DONE]') {
                        streamDone = true;
                        state.finished = true;
                        break;
                    }
                    let event = null;
                    try {
                        event = JSON.parse(data);
                    } catch (ignored) {
                        continue;
                    }
                    this.applyImageTaskEvent(card, payload, event, state);
                }
            }
        }
    } catch (error) {
        // 网络断开/超时：不在这里判失败，交给下方轮询恢复
    } finally {
        this._imageTaskTracking.delete(taskId);
    }
    if (state.finished) {
        // 终态事件已把卡片置为成功/失败/取消；成功时服务端已写历史
        this.releaseImageTaskInFlight();
        this.loadChatSessions();
        return;
    }
    // 流结束但未确认终态（服务重启/连接中断）：轮询详情恢复，不重复提交
    await this.pollImageTaskUntilTerminal(taskId, card);
    this.releaseImageTaskInFlight();
    this.loadChatSessions();
};

/** 事件分发：IMAGE_TASK_CREATED / IMAGE_PHASE / IMAGE_RESULT / IMAGE_FAILURE / IMAGE_CANCELLED。 */
GLaDOSConsole.prototype.applyImageTaskEvent = function (wrap, payload, event, state) {
    if (!event || !event.type) return;
    switch (event.type) {
        case 'IMAGE_TASK_CREATED':
            this.setImageTaskPhase(wrap, 'CREATED', '任务已创建', null, 'INDETERMINATE');
            break;
        case 'IMAGE_PHASE': {
            const label = event.label
                || GLaDOSConsole.IMAGE_TASK_PHASE_LABELS[event.phase] || '正在生成图片';
            this.setImageTaskPhase(wrap, event.phase, label, event.progress, event.progressSource);
            break;
        }
        case 'IMAGE_RESULT':
            this.applyImageTaskResult(wrap, event);
            break;
        case 'IMAGE_FAILURE':
            this.failImageTaskCard(wrap, event.code, event.message, event.retryable !== false);
            if (state) state.finished = true;
            break;
        case 'IMAGE_UNKNOWN':
            this.unknownImageTaskCard(wrap, {
                code: event.code, message: event.message, planHash: event.planHash,
                cost: { display: event.cost }
            });
            if (state) state.finished = true;
            break;
        case 'IMAGE_CANCELLED':
            this.cancelImageTaskCard(wrap);
            if (state) state.finished = true;
            break;
        default:
            break;
    }
};

/** 更新占位卡阶段文案；百分比只在供应商结构化进度（0..100）时显示（§5.3/§7.2）。 */
GLaDOSConsole.prototype.setImageTaskPhase = function (wrap, phase, label, progress, source) {
    const card = wrap && wrap.querySelector('.image-task-card');
    if (!card) return;
    if (phase) card.dataset.phase = phase;
    const title = card.querySelector('.image-task-title');
    if (title && label) title.textContent = label;
    const progressEl = card.querySelector('.image-task-progress');
    if (!progressEl) return;
    const structured = source === 'STRUCTURED_PROVIDER'
        && typeof progress === 'number' && progress >= 0 && progress <= 100;
    if (structured) {
        progressEl.hidden = false;
        progressEl.textContent = `供应商结构化进度：${progress}%`;
    } else {
        progressEl.hidden = true;
        progressEl.textContent = '';
    }
};

/**
 * IMAGE_RESULT：占位卡原位替换为图片卡（§6.3）。
 * 多图结果按事件顺序逐张追加进同一容器；占位比例容器被图片容器替换后，
 * 后续事件只追加，不再碰占位卡。
 */
GLaDOSConsole.prototype.applyImageTaskResult = function (wrap, event) {
    if (!wrap || !event || !event.imageReference) return;
    const src = this.generatedImageSrc(event.imageReference);
    if (!src) return;
    const meta = { model: event.model || '', cost: event.cost || null };
    const imageCard = this.buildGeneratedImageCard(src, meta, event.imageReference);
    let container = wrap.querySelector('.message-images');
    if (!container) {
        container = document.createElement('div');
        container.className = 'message-images';
        const card = wrap.querySelector('.image-task-card');
        if (card) card.replaceWith(container);
    }
    container.appendChild(imageCard);
    const messagesDiv = document.getElementById('chatMessages');
    if (messagesDiv) messagesDiv.scrollTop = messagesDiv.scrollHeight;
};

/** IMAGE_FAILURE：占位卡转失败态——人话错误 + 错误码 + 可重试（新任务），不堆原始响应（§6.4）。 */
GLaDOSConsole.prototype.failImageTaskCard = function (wrap, code, message, retryable) {
    const card = wrap && wrap.querySelector('.image-task-card');
    if (!card) return;
    card.dataset.phase = 'FAILED';
    card.classList.add('is-failed');
    card.classList.remove('is-cancelled');
    card.querySelector('.image-task-visual')?.remove();
    const info = card.querySelector('.image-task-info');
    if (info) info.hidden = true;
    const actions = card.querySelector('.image-task-actions');
    if (actions) actions.hidden = true;
    const error = card.querySelector('.image-task-error');
    if (!error) return;
    error.hidden = false;
    const messageEl = card.querySelector('.image-task-error-message');
    if (messageEl) messageEl.textContent = message || '图片生成失败';
    const codeEl = card.querySelector('.image-task-error-code');
    if (codeEl) codeEl.textContent = code ? `错误码：${code}` : '';
    const retryBtn = card.querySelector('[data-image-task-action="retry"]');
    if (retryBtn) retryBtn.hidden = retryable === false;
};

/**
 * 费用未知：卡片停在等待授权态并给出确认入口（需求 §8.4）。
 *
 * 「费用未知」不是「免费」——服务端为此不发任何上游请求，直到用户显式确认。
 * 只对停在 AWAITING_AUTHORIZATION 的任务生效；确认时带上计划指纹，计划变了会被拒。
 */
GLaDOSConsole.prototype.showImageTaskCostConfirm = function (wrap, task) {
    const card = wrap && wrap.querySelector('.image-task-card');
    if (!card) return;
    card.dataset.phase = 'AWAITING_AUTHORIZATION';
    if (task && task.planHash) card.dataset.planHash = task.planHash;
    card.classList.add('is-awaiting');
    const title = card.querySelector('.image-task-title');
    if (title) title.textContent = '等待确认费用';
    const hint = card.querySelector('.image-task-hint');
    if (hint) hint.textContent = '尚未发起生图请求，确认后才会生成';
    const block = card.querySelector('.image-task-confirm');
    if (!block) return;
    const cost = (task && task.cost) || {};
    const text = card.querySelector('.image-task-confirm-text');
    if (text) {
        const display = cost.display || '费用未知';
        text.textContent = `${display}。本次模型未配置单价，实际支出无法预估，确认后才会提交生图任务。`;
    }
    block.hidden = false;
};

/** 确认费用未知的计划：服务端记授权凭据后才开始执行，不伪造已经开始。 */
GLaDOSConsole.prototype.confirmImageTaskCost = async function (wrap) {
    const card = wrap && wrap.querySelector('.image-task-card');
    if (!card) return;
    const taskId = card.dataset.taskId || '';
    if (!taskId) return;
    const goBtn = card.querySelector('[data-image-task-action="confirm-go"]');
    if (goBtn) goBtn.disabled = true;
    let detail = null;
    try {
        const response = await this.authFetch(
            '/api/image/tasks/' + encodeURIComponent(taskId) + '/confirm', {
                method: 'POST',
                headers: { 'Content-Type': 'application/json' },
                body: JSON.stringify({ planHash: card.dataset.planHash || '' })
            });
        detail = await response.json().catch(() => null);
        if (!response.ok || !detail || !detail.accepted) {
            // 计划已变化或状态已推进：如实说明，不假装已开始
            const text = card.querySelector('.image-task-confirm-text');
            if (text) {
                text.textContent = (detail && detail.message) || '确认失败，请重新提交生图';
            }
            if (goBtn) goBtn.disabled = false;
            return;
        }
    } catch (error) {
        if (goBtn) goBtn.disabled = false;
        this.showToast('确认请求失败，请重试', 'warning');
        return;
    }
    card.classList.remove('is-awaiting');
    const block = card.querySelector('.image-task-confirm');
    if (block) block.hidden = true;
    const hint = card.querySelector('.image-task-hint');
    if (hint) hint.textContent = '图片生成完成后会显示在这里';
    this.setImageTaskPhase(wrap, 'SUBMITTING', '正在提交生图请求', null, 'LOCAL_PHASE');
};

/**
 * IMAGE_UNKNOWN：结果不可判定（需求 §4.2）。
 *
 * 与失败态<b>刻意不同</b>：任务已提交，供应商侧可能已出图并计费，所以不给「一键重试」，
 * 只给「确认后重试」——先取回将要执行的计划与费用快照，用户看过再决定。
 */
GLaDOSConsole.prototype.unknownImageTaskCard = function (wrap, detail) {
    const card = wrap && wrap.querySelector('.image-task-card');
    if (!card) return;
    card.dataset.phase = 'UNKNOWN';
    card.classList.add('is-unknown');
    card.classList.remove('is-awaiting');
    card.querySelector('.image-task-visual')?.remove();
    const info = card.querySelector('.image-task-info');
    if (info) info.hidden = true;
    const actions = card.querySelector('.image-task-actions');
    if (actions) actions.hidden = true;
    const confirmBlock = card.querySelector('.image-task-confirm');
    if (confirmBlock) confirmBlock.hidden = true;
    const errorBlock = card.querySelector('.image-task-error');
    if (errorBlock) errorBlock.hidden = true;
    const block = card.querySelector('.image-task-unknown');
    if (!block) return;
    block.hidden = false;
    const messageEl = card.querySelector('.image-task-unknown-message');
    if (messageEl) {
        messageEl.textContent = (detail && detail.message)
            || '任务已提交，但结果无法确认；请确认后再决定是否重新生成。';
    }
    const costEl = card.querySelector('.image-task-unknown-cost');
    if (costEl) {
        const cost = (detail && detail.cost) || {};
        const display = cost.display || (typeof detail?.cost === 'string' ? detail.cost : '');
        costEl.textContent = display
            ? `${display}：任务已提交，可能已产生费用，重新生成会再计费一次。`
            : '任务已提交，可能已产生费用，重新生成会再计费一次。';
    }
    const codeEl = card.querySelector('.image-task-unknown-code');
    if (codeEl) codeEl.textContent = detail && detail.code ? `错误码：${detail.code}` : '';
    if (detail && detail.planHash) card.dataset.planHash = detail.planHash;
};

/**
 * 重试第一步：取回计划与费用快照（不创建任务）。
 *
 * 服务端在确认前不会提交任何请求，所以这一步只读；用户点「确认重试」才创建新任务。
 */
GLaDOSConsole.prototype.requestImageTaskRetry = async function (wrap) {
    const card = wrap && wrap.querySelector('.image-task-card');
    if (!card) return;
    const taskId = card.dataset.taskId || '';
    if (!taskId) return;
    const btn = card.querySelector('[data-image-task-action="retry-confirm"]');
    if (btn) btn.disabled = true;
    let detail = null;
    try {
        const response = await this.authFetch(
            '/api/image/tasks/' + encodeURIComponent(taskId) + '/retry-confirm', {
                method: 'POST',
                headers: { 'Content-Type': 'application/json' },
                body: JSON.stringify({ confirm: false })
            });
        detail = await response.json().catch(() => null);
    } catch (error) {
        detail = null;
    }
    if (btn) btn.disabled = false;
    if (!detail || !detail.confirmationRequired) {
        this.showToast((detail && detail.message) || '无法重试：请重新提交生图', 'warning');
        return;
    }
    const block = card.querySelector('.image-task-retry-confirm');
    if (!block) return;
    const text = card.querySelector('.image-task-retry-text');
    if (text) {
        const bits = [detail.plan || '', detail.cost ? `费用：${detail.cost}` : '']
            .filter(Boolean).join('；');
        text.textContent = bits
            ? `${bits}。确认后将新建一个任务重新生成（可能再次计费）。`
            : '确认后将新建一个任务重新生成（可能再次计费）。';
    }
    block.hidden = false;
};

/** 重试第二步：显式确认后创建全新任务（不复用已提交的供应商任务）。 */
GLaDOSConsole.prototype.confirmImageTaskRetry = async function (wrap, payload) {
    const card = wrap && wrap.querySelector('.image-task-card');
    if (!card) return;
    const taskId = card.dataset.taskId || '';
    if (!taskId) return;
    const goBtn = card.querySelector('[data-image-task-action="retry-go"]');
    if (goBtn) goBtn.disabled = true;
    let detail = null;
    try {
        const response = await this.authFetch(
            '/api/image/tasks/' + encodeURIComponent(taskId) + '/retry-confirm', {
                method: 'POST',
                headers: { 'Content-Type': 'application/json' },
                body: JSON.stringify({ confirm: true })
            });
        detail = await response.json().catch(() => null);
    } catch (error) {
        detail = null;
    }
    if (goBtn) goBtn.disabled = false;
    if (!detail || !detail.started || !detail.task) {
        this.showToast((detail && detail.message) || '重试失败：请重新提交生图', 'warning');
        return;
    }
    this._imageModeInFlight = true;
    const retried = detail.task;
    const retriedPayload = {
        sessionId: retried.sessionKey || (payload && payload.sessionId) || '',
        mode: retried.operation === 'I2I' ? 'edit' : 'image',
        prompt: (payload && payload.prompt) || '',
        model: retried.model || '',
        referenceImages: Array.isArray(retried.referenceImages) ? retried.referenceImages : []
    };
    const newWrap = this.createImageTaskCard(retried, retriedPayload);
    this.trackImageTask(retried, newWrap, retriedPayload);
};

/** IMAGE_CANCELLED：占位卡转取消态（可重新提交新任务）。 */
GLaDOSConsole.prototype.cancelImageTaskCard = function (wrap) {    const card = wrap && wrap.querySelector('.image-task-card');
    if (!card) return;
    card.dataset.phase = 'CANCELLED';
    card.classList.add('is-cancelled');
    card.classList.remove('is-failed');
    card.querySelector('.image-task-visual')?.remove();
    const info = card.querySelector('.image-task-info');
    if (info) info.hidden = true;
    const actions = card.querySelector('.image-task-actions');
    if (actions) actions.hidden = true;
    const error = card.querySelector('.image-task-error');
    if (!error) return;
    error.hidden = false;
    const titleEl = card.querySelector('.image-task-error-title');
    if (titleEl) titleEl.textContent = '生图已取消';
    const messageEl = card.querySelector('.image-task-error-message');
    if (messageEl) messageEl.textContent = '你已取消这次生图，未产生图片结果。';
    const codeEl = card.querySelector('.image-task-error-code');
    if (codeEl) codeEl.textContent = '';
    const retryBtn = card.querySelector('[data-image-task-action="retry"]');
    if (retryBtn) retryBtn.hidden = false;
};

/**
 * 事件流中断后的恢复：轮询任务详情直到终态或超时（§7.3）。
 * 404 = 服务端已无该任务（重启丢失）→ 如实失败并允许重试，绝不重新提交原任务。
 */
GLaDOSConsole.prototype.pollImageTaskUntilTerminal = async function (taskId, wrap) {
    const deadline = Date.now() + 10 * 60_000;
    while (Date.now() < deadline) {
        await new Promise(resolve => setTimeout(resolve, 3000));
        let detail = null;
        let notFound = false;
        try {
            const response = await this.authFetch(
                '/api/image/tasks/' + encodeURIComponent(taskId));
            if (response.status === 404) {
                notFound = true;
            } else if (response.ok) {
                detail = await response.json();
            }
        } catch (error) {
            continue;
        }
        if (notFound) {
            this.failImageTaskCard(wrap, 'TASK_LOST', '任务状态已失效（可能因服务重启丢失），请重试。', true);
            return;
        }
        if (!detail) continue;
        if (detail.status === 'SUCCEEDED') {
            const images = Array.isArray(detail.images) ? detail.images : [];
            images.forEach((image, index) => {
                this.applyImageTaskResult(wrap, {
                    imageReference: image.reference,
                    mimeType: image.mimeType,
                    sizeBytes: image.sizeBytes,
                    model: detail.model,
                    cost: (typeof image.cost === 'number' && image.cost > 0) ? image.cost : null,
                    index, count: images.length
                });
            });
            if (wrap) {
                const card = wrap.querySelector('.image-task-card');
                if (card) card.dataset.phase = 'SUCCEEDED';
            }
            return;
        }
        if (detail.status === 'FAILED') {
            this.failImageTaskCard(wrap, detail.code, detail.message, detail.retryable !== false);
            return;
        }
        if (detail.status === 'UNKNOWN') {
            // 结果不可判定与失败分开渲染：可能已计费，重试必须先确认（§4.2/§8.4）
            this.unknownImageTaskCard(wrap, detail);
            return;
        }
        if (detail.status === 'CANCELLED') {
            this.cancelImageTaskCard(wrap);
            return;
        }
        if (detail.phase) {
            this.setImageTaskPhase(wrap, detail.phase, detail.phaseLabel
                || GLaDOSConsole.IMAGE_TASK_PHASE_LABELS[detail.phase],
                detail.progress, detail.progressSource);
        }
    }
    this.failImageTaskCard(wrap, 'PROVIDER_TIMEOUT', '等待图片结果的超时上限已到，请重试。', true);
};

/**
 * 刷新/切回会话后恢复未终态任务的占位卡（§7.3）：
 * 服务端按 sessionId 列出活动任务，前端重建卡片并重新订阅；恢复轮询绝不重新提交。
 */
GLaDOSConsole.prototype.restoreActiveImageTasks = async function (sessionId) {
    if (!sessionId || this.botChannelContext) return;
    try {
        const response = await this.authFetch(
            '/api/image/tasks?sessionId=' + encodeURIComponent(sessionId));
        if (!response.ok) return;
        const body = await response.json().catch(() => null);
        const tasks = (body && Array.isArray(body.tasks)) ? body.tasks : [];
        let restored = 0;
        for (const task of tasks) {
            if (task.status !== 'CREATED' && task.status !== 'RUNNING') continue;
            const payload = {
                sessionId,
                mode: task.operation === 'I2I' ? 'edit' : 'image',
                prompt: task.prompt || '',
                model: task.model || '',
                // MCH-03/04：任务详情投影携带落盘后的受控参考图引用——任务卡据此重建
                // 缩略图；重试时 submitImageTaskRequest 会先把引用转回 data URL 再提交
                referenceImages: Array.isArray(task.referenceImages) ? task.referenceImages : []
            };
            const wrap = this.createImageTaskCard(task, payload);
            if (wrap && task.phase) {
                this.setImageTaskPhase(wrap, task.phase,
                    task.phaseLabel || GLaDOSConsole.IMAGE_TASK_PHASE_LABELS[task.phase],
                    task.progress, task.progressSource);
            }
            this.trackImageTask(task, wrap, payload);
            restored += 1;
        }
        if (restored > 0) this._imageModeInFlight = true;
    } catch (error) {
        // 恢复失败不影响历史浏览：事件流/详情接口异常时保持现状
    }
};

/* ==================== AI 视频模式（需求 VGI-06/07） ====================
   视频模式经 POST /api/video/tasks 走统一任务链路：创建任务 → 占位卡 →
   VIDEO_* 事件流推进 → 成功播放 / 失败重试。与生图任务卡同构，差异只在
   结果是 <video> 播放器而非图片，且视频按秒计费、成本更高。
   ===================================================================== */

/** 统一视频任务阶段 → 卡片主文案。 */
GLaDOSConsole.VIDEO_TASK_PHASE_LABELS = {
    CREATED: '任务已创建',
    SUBMITTING: '正在提交视频请求',
    SUBMITTED: '已提交，等待受理',
    QUEUED: '排队中',
    GENERATING: '正在生成视频',
    IN_PROGRESS: '正在生成视频',
    DOWNLOADING: '正在取回视频',
    VALIDATING: '正在校验视频'
};

/** 视频模式提交：直接请求视频服务，不经主聊天模型（VGI-07）。 */
GLaDOSConsole.prototype.sendVideoModeMessage = async function () {
    const input = document.getElementById('chatInput');
    const sessionId = this.chatSessionId;
    const prompt = input ? input.value : '';
    if (!sessionId) {
        this.showToast('会话未就绪，无法生成视频', 'warning');
        return;
    }
    if (!prompt || !prompt.trim()) {
        this.showToast('请输入视频描述（prompt）', 'warning');
        return;
    }
    const duration = this.videoModeDuration();
    const pendingFiles = Array.isArray(this.pendingFiles) ? this.pendingFiles.slice() : [];
    const referenceImages = [];
    for (const file of pendingFiles) {
        const data = file && typeof file.data === 'string' ? file.data : '';
        const type = String((file && file.type) || '').toLowerCase();
        if (!type.startsWith('image/') || !data.startsWith('data:image/')) {
            this.showToast('视频模式只支持图片作为参考图', 'warning');
            return;
        }
        referenceImages.push(data);
    }
    const payload = {
        sessionId,
        prompt: prompt,
        model: this._chatVideoModeModel || '',
        resolution: (document.getElementById('chatVideoResolutionSelect')?.value) || ''
    };
    if (duration) payload.duration = duration;
    if (referenceImages.length > 0) payload.referenceImages = referenceImages;
    // 提示词已随 payload 提交：清空输入框（失败时会由 restorePrompt 还原）
    if (input) {
        input.value = '';
        input.style.height = 'auto';
    }
    this.pendingFiles = [];
    await this.submitVideoTaskRequest(payload, { restorePrompt: prompt, restoreFiles: pendingFiles });
};

/** 当前时长下拉的值；未选择时返回 undefined（走模型默认）。 */
GLaDOSConsole.prototype.videoModeDuration = function () {
    const value = Number(document.getElementById('chatVideoDurationSelect')?.value) || 0;
    return value > 0 ? value : undefined;
};

/** 提交一次视频任务并接管其占位卡生命周期（sendVideoModeMessage 与"失败重试"共用）。 */
GLaDOSConsole.prototype.submitVideoTaskRequest = async function (payload, options = {}) {
    const sendBtn = document.getElementById('sendBtn');
    this._videoModeInFlight = true;
    if (sendBtn) {
        sendBtn.classList.add('loading');
        sendBtn.disabled = true;
        sendBtn.title = '正在生成视频…';
        sendBtn.setAttribute('aria-label', '正在生成视频');
    }
    let task = null;
    try {
        const response = await this.authFetch('/api/video/tasks', {
            method: 'POST',
            headers: { 'Content-Type': 'application/json' },
            body: JSON.stringify(payload)
        });
        let body = null;
        try {
            body = await response.json();
        } catch (ignored) {
            body = null;
        }
        if (!response.ok || !body || !body.taskId) {
            this.appendVideoModeError(response.status,
                (body && (body.error || body.message)) || '');
            if (options.restorePrompt) this.restoreImageModePrompt(options.restorePrompt);
            if (options.restoreFiles && this.pendingFiles.length === 0) this.pendingFiles = options.restoreFiles;
            this.releaseVideoTaskInFlight();
            return;
        }
        task = body;
    } catch (error) {
        this.appendVideoModeError(0, error && error.message ? error.message : '网络请求失败');
        if (options.restorePrompt) this.restoreImageModePrompt(options.restorePrompt);
        if (options.restoreFiles && this.pendingFiles.length === 0) this.pendingFiles = options.restoreFiles;
        this.releaseVideoTaskInFlight();
        return;
    }
    // 任务创建成功：先建占位卡再订阅事件流（占位卡先于任何上游结果出现）
    const wrap = this.createVideoTaskCard(task, payload);
    this.trackVideoTask(task, wrap, payload);
};

/**
 * 创建视频占位卡（VGI-07）：复用生图任务卡的 CSS 骨架，差异在
 * 结果态是 <video> 播放器。卡片带 role=status + aria-live=polite。
 */
GLaDOSConsole.prototype.createVideoTaskCard = function (task, payload) {
    const messagesDiv = document.getElementById('chatMessages');
    if (!messagesDiv) return null;
    messagesDiv.querySelector('.chat-welcome')?.remove();
    const wrap = document.createElement('div');
    wrap.className = 'message assistant video-task-message';
    wrap.dataset.taskId = (task && task.taskId) || '';
    const subtitleBits = [];
    if (task && task.model) subtitleBits.push(task.model);
    if (task && task.operation && task.operation !== 't2v') subtitleBits.push(task.operation);
    if (task && task.duration) subtitleBits.push(task.duration + ' 秒');
    const wrapHtml = `
        <div class="message-mode-badge"><span>视频生成</span></div>
        <div class="image-task-card" role="status" aria-live="polite" data-phase="${(task && task.phase) || 'CREATED'}">
            <div class="image-task-visual" aria-hidden="true"><div class="image-task-shimmer"></div></div>
            <div class="image-task-info">
                <div class="image-task-title">正在生成视频</div>
                <div class="image-task-subtitle">${this.escapeHtml(subtitleBits.join(' · '))}</div>
                <div class="image-task-hint">视频生成完成后会显示在这里（按秒计费，请耐心等待）</div>
                <div class="image-task-progress" hidden></div>
            </div>
            <div class="image-task-actions">
                <button type="button" class="image-task-btn" data-video-task-action="cancel">取消</button>
            </div>
            <div class="image-task-error" role="alert" hidden>
                <div class="image-task-error-title">视频生成失败</div>
                <div class="image-task-error-message"></div>
                <div class="image-task-error-code"></div>
                <div class="image-task-error-actions">
                    <button type="button" class="image-task-btn" data-video-task-action="retry">重试</button>
                </div>
            </div>
        </div>`;
    wrap.innerHTML = wrapHtml;
    if (payload && payload.prompt) {
        const promptEl = document.createElement('div');
        promptEl.className = 'message-image-prompt';
        promptEl.textContent = payload.prompt;
        wrap.insertBefore(promptEl, wrap.querySelector('.image-task-card'));
    }
    const card = wrap.querySelector('.image-task-card');
    const cancelBtn = card.querySelector('[data-video-task-action="cancel"]');
    if (cancelBtn) cancelBtn.onclick = () => this.cancelVideoTask((task && task.taskId) || '');
    const retryBtn = card.querySelector('[data-video-task-action="retry"]');
    if (retryBtn) {
        const recoverable = Boolean(task && task.recoverable && task.status === 'FAILED');
        retryBtn.hidden = !recoverable;
        if (recoverable) {
            retryBtn.textContent = '重新查询并下载';
            retryBtn.onclick = () => this.recoverVideoTask((task && task.taskId) || '', wrap);
        } else {
            retryBtn.onclick = () => this.submitVideoTaskRequest(payload);
        }
    }
    messagesDiv.appendChild(wrap);
    messagesDiv.scrollTop = messagesDiv.scrollHeight;
    return wrap;
};

/** Re-query a provider task after a local download failure; never submits a new generation. */
GLaDOSConsole.prototype.recoverVideoTask = async function (taskId, wrap) {
    if (!taskId) return;
    try {
        const response = await this.authFetch(
            '/api/video/tasks/' + encodeURIComponent(taskId) + '/recover', { method: 'POST' });
        const body = await response.json().catch(() => null);
        if (!response.ok || !body || body.accepted === false) {
            this.showToast((body && body.message) || '视频任务当前不可恢复', 'warning');
            return;
        }
        await this.pollVideoTaskUntilTerminal(taskId, wrap);
    } catch (error) {
        this.showToast('恢复视频任务失败：' + (error && error.message ? error.message : '网络错误'), 'warning');
    }
};

/** 释放"单次视频生成进行中"状态并恢复发送按钮。 */
GLaDOSConsole.prototype.releaseVideoTaskInFlight = function () {
    this._videoModeInFlight = false;
    const sendBtn = document.getElementById('sendBtn');
    if (sendBtn) {
        sendBtn.classList.remove('loading');
        sendBtn.disabled = false;
    }
    this.updateSendButtonMode();
};

/** 取消按钮：请求服务端取消，最终状态以事件流/详情为准（不伪造成功）。 */
GLaDOSConsole.prototype.cancelVideoTask = async function (taskId) {
    if (!taskId) return;
    try {
        const response = await this.authFetch(
            '/api/video/tasks/' + encodeURIComponent(taskId) + '/cancel', { method: 'POST' });
        const body = await response.json().catch(() => null);
        if (!response.ok || !body || body.accepted === false) {
            this.showToast((body && body.message) || '任务已结束，无法取消', 'warning');
        }
    } catch (error) {
        this.showToast('取消请求失败：' + (error && error.message ? error.message : '网络错误'), 'warning');
    }
};

/** 订阅视频任务事件流并驱动占位卡；断开不取消任务，退回轮询恢复。 */
GLaDOSConsole.prototype.trackVideoTask = async function (task, card, payload) {
    const taskId = (task && task.taskId) || '';
    if (!taskId) return;
    if (!this._videoTaskTracking) this._videoTaskTracking = new Set();
    if (this._videoTaskTracking.has(taskId)) return;
    this._videoTaskTracking.add(taskId);
    const state = { finished: false };
    try {
        const response = await this.authFetch(
            '/api/video/tasks/' + encodeURIComponent(taskId) + '/events');
        if (response.ok && response.body) {
            const reader = response.body.getReader();
            const decoder = new TextDecoder();
            let lineBuffer = '';
            let streamDone = false;
            while (!streamDone) {
                const { done, value } = await reader.read();
                if (done) break;
                lineBuffer += decoder.decode(value, { stream: true });
                const lines = lineBuffer.split('\n');
                lineBuffer = lines.pop();
                for (const line of lines) {
                    if (!line.startsWith('data:')) continue;
                    const data = line.slice(5).replace(/^ /, '');
                    if (data === '[DONE]') {
                        streamDone = true;
                        state.finished = true;
                        break;
                    }
                    let event = null;
                    try {
                        event = JSON.parse(data);
                    } catch (ignored) {
                        continue;
                    }
                    this.applyVideoTaskEvent(card, payload, event, state);
                }
            }
        }
    } catch (error) {
        // 网络断开/超时：不在这里判失败，交给下方轮询恢复
    } finally {
        this._videoTaskTracking.delete(taskId);
    }
    if (state.finished) {
        this.releaseVideoTaskInFlight();
        this.loadChatSessions();
        return;
    }
    await this.pollVideoTaskUntilTerminal(taskId, card);
    this.releaseVideoTaskInFlight();
    this.loadChatSessions();
};

/** 事件分发：VIDEO_TASK_CREATED / VIDEO_PHASE / VIDEO_RESULT / VIDEO_FAILURE / VIDEO_CANCELLED。 */
GLaDOSConsole.prototype.applyVideoTaskEvent = function (wrap, payload, event, state) {
    if (!event || !event.type) return;
    switch (event.type) {
        case 'VIDEO_TASK_CREATED':
            this.setVideoTaskPhase(wrap, 'CREATED', '任务已创建', null, 'INDETERMINATE');
            break;
        case 'VIDEO_PHASE': {
            const label = event.label
                || GLaDOSConsole.VIDEO_TASK_PHASE_LABELS[event.phase] || '正在生成视频';
            this.setVideoTaskPhase(wrap, event.phase, label, event.progress, event.progressSource);
            break;
        }
        case 'VIDEO_RESULT':
            this.applyVideoTaskResult(wrap, event);
            break;
        case 'VIDEO_FAILURE':
            this.failVideoTaskCard(wrap, event.code, event.message, event.retryable !== false);
            if (state) state.finished = true;
            break;
        case 'VIDEO_CANCELLED':
            this.cancelVideoTaskCard(wrap);
            if (state) state.finished = true;
            break;
        default:
            break;
    }
};

/** 更新占位卡阶段文案；百分比只在供应商结构化进度（0..100）时显示。 */
GLaDOSConsole.prototype.setVideoTaskPhase = function (wrap, phase, label, progress, source) {
    const card = wrap && wrap.querySelector('.image-task-card');
    if (!card) return;
    if (phase) card.dataset.phase = phase;
    const title = card.querySelector('.image-task-title');
    if (title && label) title.textContent = label;
    const progressEl = card.querySelector('.image-task-progress');
    if (!progressEl) return;
    const structured = source === 'STRUCTURED_PROVIDER'
        && typeof progress === 'number' && progress >= 0 && progress <= 100;
    if (structured) {
        progressEl.hidden = false;
        progressEl.textContent = `供应商结构化进度：${progress}%`;
    } else {
        progressEl.hidden = true;
        progressEl.textContent = '';
    }
};

/** 视频引用 → 可直接放进 <video src> 的地址（视频只落盘，绝不内联 base64）。 */
GLaDOSConsole.prototype.generatedVideoSrc = function (reference) {
    return this.getFileUrl(reference);
};

/**
 * VIDEO_RESULT：占位卡原位替换为视频播放器卡（VGI-07）。
 * 单段视频：播放器 + 模型角标 + 预估成本 + 下载。
 */
GLaDOSConsole.prototype.applyVideoTaskResult = function (wrap, event) {
    if (!wrap || !event || !event.videoReference) return;
    const src = this.generatedVideoSrc(event.videoReference);
    if (!src) return;
    const meta = { model: event.model || '', cost: event.cost || null };
    const videoCard = this.buildGeneratedVideoCard(src, meta, event.videoReference);
    const card = wrap.querySelector('.image-task-card');
    if (card) card.replaceWith(videoCard);
    const messagesDiv = document.getElementById('chatMessages');
    if (messagesDiv) messagesDiv.scrollTop = messagesDiv.scrollHeight;
};

/** 构建视频播放器卡：<video controls> + 模型角标 + 预估成本 + 下载。 */
GLaDOSConsole.prototype.buildGeneratedVideoCard = function (src, meta, reference) {
    const card = document.createElement('figure');
    card.className = 'generated-video-card';

    const video = document.createElement('video');
    video.className = 'generated-video';
    video.src = src;
    video.controls = true;
    video.preload = 'metadata';
    video.playsInline = true;
    card.appendChild(video);

    const bar = document.createElement('figcaption');
    bar.className = 'generated-image-bar';
    const badge = document.createElement('span');
    badge.className = 'generated-image-badge';
    badge.textContent = '🎬 ' + ((meta && meta.model) || 'AI 生成视频');
    bar.appendChild(badge);
    if (meta && typeof meta.cost === 'number' && meta.cost > 0) {
        const cost = document.createElement('span');
        cost.className = 'generated-image-cost';
        cost.textContent = '预估 ¥' + meta.cost;
        bar.appendChild(cost);
    }
    const actions = document.createElement('span');
    actions.className = 'generated-image-actions';
    const downloadLink = document.createElement('a');
    downloadLink.className = 'generated-image-btn';
    downloadLink.textContent = '⬇ 下载';
    downloadLink.href = src;
    downloadLink.download = this.generatedVideoFileName(meta, reference);
    actions.appendChild(downloadLink);
    bar.appendChild(actions);
    card.appendChild(bar);
    return card;
};

/** 视频下载文件名：generated-<模型>-<日期时间>.mp4。 */
GLaDOSConsole.prototype.generatedVideoFileName = function (meta, reference) {
    const value = String(reference || '');
    let ext = 'mp4';
    const name = value.split('/').pop() || '';
    const dot = name.lastIndexOf('.');
    if (dot > 0) ext = name.substring(dot + 1).toLowerCase() || 'mp4';
    const model = (meta && meta.model) ? String(meta.model).replace(/[^\w.-]+/g, '-') : 'video';
    const stamp = new Date().toISOString().replace(/[:.]/g, '-');
    return 'generated-' + model + '-' + stamp + '.' + ext;
};

/** VIDEO_FAILURE：占位卡转失败态——人话错误 + 错误码 + 可重试（新任务）。 */
GLaDOSConsole.prototype.failVideoTaskCard = function (wrap, code, message, retryable) {
    const card = wrap && wrap.querySelector('.image-task-card');
    if (!card) return;
    card.dataset.phase = 'FAILED';
    card.classList.add('is-failed');
    card.classList.remove('is-cancelled');
    card.querySelector('.image-task-visual')?.remove();
    const info = card.querySelector('.image-task-info');
    if (info) info.hidden = true;
    const actions = card.querySelector('.image-task-actions');
    if (actions) actions.hidden = true;
    const error = card.querySelector('.image-task-error');
    if (!error) return;
    error.hidden = false;
    const messageEl = card.querySelector('.image-task-error-message');
    if (messageEl) messageEl.textContent = message || '视频生成失败';
    const codeEl = card.querySelector('.image-task-error-code');
    if (codeEl) codeEl.textContent = code ? `错误码：${code}` : '';
    const retryBtn = card.querySelector('[data-video-task-action="retry"]');
    if (retryBtn) {
        const canRecover = code === 'VIDEO_DOWNLOAD_FAILED';
        retryBtn.hidden = canRecover ? false : retryable === false;
        if (canRecover) {
            retryBtn.textContent = '重新查询并下载';
            retryBtn.onclick = () => this.recoverVideoTask(wrap.dataset.taskId, wrap);
        }
    }
};

/** VIDEO_CANCELLED：占位卡转取消态（可重新提交新任务）。 */
GLaDOSConsole.prototype.cancelVideoTaskCard = function (wrap) {
    const card = wrap && wrap.querySelector('.image-task-card');
    if (!card) return;
    card.dataset.phase = 'CANCELLED';
    card.classList.add('is-cancelled');
    card.classList.remove('is-failed');
    card.querySelector('.image-task-visual')?.remove();
    const info = card.querySelector('.image-task-info');
    if (info) info.hidden = true;
    const actions = card.querySelector('.image-task-actions');
    if (actions) actions.hidden = true;
    const error = card.querySelector('.image-task-error');
    if (!error) return;
    error.hidden = false;
    const titleEl = card.querySelector('.image-task-error-title');
    if (titleEl) titleEl.textContent = '视频生成已取消';
    const messageEl = card.querySelector('.image-task-error-message');
    if (messageEl) messageEl.textContent = '你已取消这次视频生成，未产生视频结果。';
    const codeEl = card.querySelector('.image-task-error-code');
    if (codeEl) codeEl.textContent = '';
    const retryBtn = card.querySelector('[data-video-task-action="retry"]');
    if (retryBtn) retryBtn.hidden = false;
};

/** 事件流中断后的恢复：轮询任务详情直到终态或超时（VGI-06 恢复）。 */
GLaDOSConsole.prototype.pollVideoTaskUntilTerminal = async function (taskId, wrap) {
    const deadline = Date.now() + 10 * 60_000;
    while (Date.now() < deadline) {
        await new Promise(resolve => setTimeout(resolve, 3000));
        let detail = null;
        let notFound = false;
        try {
            const response = await this.authFetch(
                '/api/video/tasks/' + encodeURIComponent(taskId));
            if (response.status === 404) {
                notFound = true;
            } else if (response.ok) {
                detail = await response.json();
            }
        } catch (error) {
            continue;
        }
        if (notFound) {
            this.failVideoTaskCard(wrap, 'TASK_LOST', '任务状态已失效（可能因服务重启丢失），请重试。', true);
            return;
        }
        if (!detail) continue;
        if (detail.status === 'SUCCEEDED' && detail.video && detail.video.reference) {
            this.applyVideoTaskResult(wrap, {
                videoReference: detail.video.reference,
                mimeType: detail.video.mimeType,
                sizeBytes: detail.video.sizeBytes,
                durationSeconds: detail.video.durationSeconds,
                fps: detail.video.fps,
                model: detail.model,
                cost: (typeof detail.video.cost === 'number' && detail.video.cost > 0) ? detail.video.cost : null
            });
            return;
        }
        if (detail.status === 'FAILED') {
            this.failVideoTaskCard(wrap, detail.code, detail.message, detail.retryable !== false);
            return;
        }
        if (detail.status === 'CANCELLED') {
            this.cancelVideoTaskCard(wrap);
            return;
        }
        if (detail.phase) {
            this.setVideoTaskPhase(wrap, detail.phase, detail.phaseLabel
                || GLaDOSConsole.VIDEO_TASK_PHASE_LABELS[detail.phase],
                detail.progress, detail.progressSource);
        }
    }
    this.failVideoTaskCard(wrap, 'PROVIDER_TIMEOUT', '等待视频结果的超时上限已到，请重试。', true);
};

/** 刷新/切回会话后恢复未终态视频任务的占位卡（VGI-06）。 */
GLaDOSConsole.prototype.restoreActiveVideoTasks = async function (sessionId) {
    if (!sessionId || this.botChannelContext) return;
    try {
        const response = await this.authFetch(
            '/api/video/tasks?sessionId=' + encodeURIComponent(sessionId));
        if (!response.ok) return;
        const body = await response.json().catch(() => null);
        const tasks = (body && Array.isArray(body.tasks)) ? body.tasks : [];
        let restored = 0;
        for (const task of tasks) {
            if (task.status !== 'CREATED' && task.status !== 'RUNNING' &&
                !(task.status === 'FAILED' && task.recoverable)) continue;
            const payload = {
                sessionId,
                prompt: task.prompt || '',
                model: task.model || '',
                duration: task.duration || undefined,
                resolution: task.resolution || ''
            };
            const wrap = this.createVideoTaskCard(task, payload);
            if (task.status === 'FAILED' && wrap) {
                this.failVideoTaskCard(wrap, task.code || task.errorCode,
                    task.message || '视频已生成，但本地下载失败，可重新查询并下载。', false);
                const retry = wrap.querySelector('[data-video-task-action="retry"]');
                if (retry) {
                    retry.hidden = false;
                    retry.textContent = '重新查询并下载';
                    retry.onclick = () => this.recoverVideoTask(task.taskId, wrap);
                }
            }
            if (wrap && task.phase) {
                this.setVideoTaskPhase(wrap, task.phase,
                    task.phaseLabel || GLaDOSConsole.VIDEO_TASK_PHASE_LABELS[task.phase],
                    task.progress, task.progressSource);
            }
            this.trackVideoTask(task, wrap, payload);
            restored += 1;
        }
        if (restored > 0) this._videoModeInFlight = true;
    } catch (error) {
        // 恢复失败不影响历史浏览
    }
};

/** 视频失败态：按 HTTP 状态给出可读原因，不产生任何视频卡片。 */
GLaDOSConsole.prototype.appendVideoModeError = function (status, detail) {
    const messagesDiv = document.getElementById('chatMessages');
    if (!messagesDiv) return;
    const hints = {
        400: '请求参数被拒绝（提示词为空、时长非法、分辨率非法，或没有可用的视频模型）',
        403: '当前身份无权在该会话中生成视频',
        502: '上游视频服务调用失败，未生成可展示的视频',
        503: '服务端未启用视频模式'
    };
    const text = String(detail || '').trim();
    const reason = text || hints[status] || `请求失败（HTTP ${status || '未知'}）`;
    const el = document.createElement('div');
    el.className = 'image-mode-error';
    el.id = 'videoModeError';
    el.setAttribute('role', 'alert');
    el.innerHTML = '<span class="image-mode-error-title">视频生成失败'
        + (status ? `（HTTP ${status}）` : '') + '</span>'
        + this.escapeHtml(reason);
    messagesDiv.appendChild(el);
    messagesDiv.scrollTop = messagesDiv.scrollHeight;
};

/** 失败态：按 HTTP 状态给出可读原因，不产生任何图片卡片（FR-12.5 的诚实失败）。 */
/**
 * 生图失败时把原始提示词还给用户（需求 FR-10.1：提示词是用户的输入，不能因一次失败丢失）。
 *
 * <p>用户已经在输入框里写了新内容时不覆盖，避免把新输入冲掉。</p>
 */
GLaDOSConsole.prototype.restoreImageModePrompt = function (prompt) {
    const input = document.getElementById('chatInput');
    if (!input || !prompt) return;
    if (input.value && input.value.trim()) return;
    input.value = prompt;
    input.style.height = 'auto';
    input.style.height = Math.min(input.scrollHeight, 104) + 'px';
    input.focus();
};

GLaDOSConsole.prototype.appendImageModeError = function (status, detail) {
    const messagesDiv = document.getElementById('chatMessages');
    if (!messagesDiv) return;
    const hints = {
        400: '请求参数被拒绝（提示词为空、数量不在 1~4、尺寸非法、修图缺少参考图，或模型不可用）',
        403: '当前身份无权在该会话中生成图片',
        502: '上游图像服务调用失败，未生成可展示的图片',
        503: '服务端未启用生图模式'
    };
    const text = String(detail || '').trim();
    const reason = text || hints[status] || `请求失败（HTTP ${status || '未知'}）`;
    const el = document.createElement('div');
    el.className = 'image-mode-error';
    el.id = 'imageModeError';
    el.setAttribute('role', 'alert');
    el.innerHTML = '<span class="image-mode-error-title">图片生成失败'
        + (status ? `（HTTP ${status}）` : '') + '</span>'
        + this.escapeHtml(reason);
    messagesDiv.appendChild(el);
    messagesDiv.scrollTop = messagesDiv.scrollHeight;
};

GLaDOSConsole.prototype.renderChatSecurityControls = function () {
    const trigger = document.getElementById('chatSecurityTrigger');
    const triggerText = document.getElementById('chatSecurityTriggerText');
    const popover = document.getElementById('chatSecurityPopover');
    const options = document.getElementById('chatSecurityModeOptions');
    const access = document.getElementById('chatSecurityOutsideAccess');
    const note = document.getElementById('chatSecurityConfigNote');
    const warning = document.getElementById('chatSecurityWarning');
    const reset = document.getElementById('chatSecurityReset');
    if (!trigger || !options || !access) return;

    const selected = this.getChatSecuritySelection();
    const defaults = this._chatSecurityDefaults || { approvalMode: 'AUTO', fileAccess: 'WORKSPACE_ONLY' };
    const mode = GLaDOSConsole.CHAT_SECURITY_MODES[selected.approvalMode]
        || GLaDOSConsole.CHAT_SECURITY_MODES.AUTO;
    const defaultMode = GLaDOSConsole.CHAT_SECURITY_MODES[defaults.approvalMode]
        || GLaDOSConsole.CHAT_SECURITY_MODES.AUTO;
    const outside = selected.fileAccess === 'HOST_ACCESSIBLE';
    // 范围直接显示在触发器上，不必点开弹窗才知道；文案按可用宽度分三级降级。
    const scope = GLaDOSConsole.chatScopeLabel(outside, this.chatSecurityTriggerLevel());
    triggerText.textContent = '审批：' + mode.label + scope;
    // 悬停与读屏始终给出完整语义，窄屏省略不丢信息。
    const fullScope = outside ? '允许外部' : '仅工作空间';
    const defaultScope = defaults.fileAccess === 'HOST_ACCESSIBLE' ? '允许外部' : '仅工作空间';
    trigger.title = `审批：${mode.label} · ${fullScope}（环境默认：${defaultMode.label} · ${defaultScope}）`;
    trigger.setAttribute('aria-label', trigger.title);
    // 本轮范围与环境默认不同时给出提示色，与模型入口的覆盖提示一致。
    trigger.classList.toggle('is-overridden', selected.fileAccess !== defaults.fileAccess);
    trigger.classList.toggle('is-danger', selected.approvalMode === 'FULL_AUTO');
    access.checked = outside;
    access.setAttribute('aria-label', access.checked ? '已允许读取工作空间外目录' : '允许读取工作空间外目录');
    if (note) {
        note.textContent = `环境默认：${defaultMode.label} · ${defaults.fileAccess === 'HOST_ACCESSIBLE' ? '允许工作空间外访问' : '仅工作空间'}`;
    }

    options.innerHTML = Object.entries(GLaDOSConsole.CHAT_SECURITY_MODES).map(([value, item]) => `
        <label class="security-mode-option${item.danger ? ' is-danger' : ''}">
            <input type="radio" name="chatSecurityMode" value="${value}"${selected.approvalMode === value ? ' checked' : ''}>
            <span><strong>${item.label}${item.danger ? ' · 高风险' : ''}</strong><small>${item.description}</small></span>
        </label>`).join('');
    options.querySelectorAll('input[name="chatSecurityMode"]').forEach((input) => {
        input.addEventListener('change', () => this.applyChatSecurityMode(input.value));
    });

    const warnings = [];
    if (selected.approvalMode === 'FULL_AUTO') {
        warnings.push('全自动会放行 AI 与子 Agent 的授权请求，不再逐项弹出授权窗口。身份校验、完整性和系统级硬闸门仍生效。');
    }
    if (selected.fileAccess === 'HOST_ACCESSIBLE') {
        warnings.push('本轮允许文件工具读取工作空间外目录；敏感路径和系统硬闸门仍会拒绝。');
    }
    if (warning) {
        warning.textContent = warnings.join(' ');
        warning.classList.toggle('is-visible', warnings.length > 0);
    }
    if (reset) reset.disabled = !this._chatSecuritySelection;
    if (popover && popover.hidden) trigger.setAttribute('aria-expanded', 'false');
};

GLaDOSConsole.prototype.applyChatSecurityMode = async function (value) {
    const previous = this.getChatSecuritySelection().approvalMode;
    if (value !== 'FULL_AUTO') this._chatSecurityFullAutoConfirmed = false;
    if (value === 'FULL_AUTO' && previous !== 'FULL_AUTO') {
        const confirmed = await this.showFullAutoRiskDisclosure('selection');
        if (!confirmed) {
            this.renderChatSecurityControls();
            return;
        }
        this._chatSecurityFullAutoConfirmed = true;
    }
    this._chatSecuritySelection = Object.assign({}, this._chatSecuritySelection || {}, {
        approvalMode: value
    });
    this.renderChatSecurityControls();
};

GLaDOSConsole.prototype.applyChatSecurityOutsideAccess = function (enabled) {
    this._chatSecuritySelection = Object.assign({}, this._chatSecuritySelection || {}, {
        fileAccess: enabled ? 'HOST_ACCESSIBLE' : 'WORKSPACE_ONLY'
    });
    this.renderChatSecurityControls();
};

GLaDOSConsole.prototype.resetChatSecuritySelection = function () {
    this._chatSecuritySelection = null;
    this._chatSecurityFullAutoConfirmed = false;
    this.renderChatSecurityControls();
};

GLaDOSConsole.prototype.closeChatSecurityPopover = function (returnFocus) {
    const popover = document.getElementById('chatSecurityPopover');
    const trigger = document.getElementById('chatSecurityTrigger');
    if (!popover || popover.hidden) return;
    popover.hidden = true;
    trigger?.setAttribute('aria-expanded', 'false');
    if (returnFocus) trigger?.focus();
};

GLaDOSConsole.prototype.openChatSecurityPopover = function () {
    // §8.4.4：同一片输入区同一时间最多一个浮层——生图弹层也要收起
    this.closeImageModePopovers?.(false);
    const popover = document.getElementById('chatSecurityPopover');
    const trigger = document.getElementById('chatSecurityTrigger');
    if (!popover || !trigger) return;
    if (!popover.hidden) {
        this.closeChatSecurityPopover(true);
        return;
    }
    // 思考与安全设置是同一组输入区弹层，同一时间只保留一个展开。
    // 关闭对方时不抢焦点，避免焦点跳回触发器后再次打开弹层。
    this.closeChatComposerPopovers('chatSecurityPopover');
    popover.hidden = false;
    this.anchorPopoverAboveTrigger(popover, trigger);
    trigger.setAttribute('aria-expanded', 'true');
    popover.querySelector('input[name="chatSecurityMode"]:checked')?.focus();
};

GLaDOSConsole.prototype.bindChatSecurityPopover = function () {
    const trigger = document.getElementById('chatSecurityTrigger');
    const popover = document.getElementById('chatSecurityPopover');
    const access = document.getElementById('chatSecurityOutsideAccess');
    const reset = document.getElementById('chatSecurityReset');
    if (!trigger || !popover) return;
    // 页面部分（chat.html）在每次导航时整体重注入：元素级绑定必须每次重挂。
    trigger.onclick = (event) => {
        event.stopPropagation();
        this.openChatSecurityPopover();
    };
    access?.addEventListener('change', () => this.applyChatSecurityOutsideAccess(access.checked));
    reset?.addEventListener('click', () => {
        this.resetChatSecuritySelection();
        this.closeChatSecurityPopover(true);
    });
    // document 级监听只挂一次；内部按 ID 现查元素，避免持有旧 DOM 的闭包误关新弹层。
    if (this._chatSecurityPopoverBound) return;
    this._chatSecurityPopoverBound = true;
    document.addEventListener('click', (event) => {
        const currentTrigger = document.getElementById('chatSecurityTrigger');
        const currentPopover = document.getElementById('chatSecurityPopover');
        if (!currentTrigger || !currentPopover || currentPopover.hidden) return;
        const wrap = currentTrigger.closest('.security-trigger-wrap');
        const path = event.composedPath ? event.composedPath() : [];
        if (wrap && path.includes(wrap)) return;
        if (path.includes(currentPopover)) return;
        this.closeChatSecurityPopover(false);
    });
    document.addEventListener('keydown', (event) => {
        if (event.key === 'Escape') this.closeChatSecurityPopover(true);
    });
    // 范围文案按视口宽度分级；窗口尺寸变化后需要重算，否则会停留在旧级别。
    let resizeTimer = null;
    window.addEventListener('resize', () => {
        if (resizeTimer) clearTimeout(resizeTimer);
        resizeTimer = setTimeout(() => this.renderChatSecurityControls(), 120);
    });
};

/** Load environment defaults without turning a transient chat choice into global configuration. */
GLaDOSConsole.prototype.loadChatSecurityControls = async function () {
    this.bindChatSecurityPopover();
    this.bindChatAuditPopover();
    this._chatAuditAiConfig = { state: 'loading', enabled: false, model: '' };
    this.renderChatSecurityControls();
    this.renderChatAuditStatus();
    try {
        const response = await this.authFetch('/api/config/agent', { cache: 'no-store' });
        if (!response.ok) throw new Error(`HTTP ${response.status}`);
        const config = await response.json();
        this.syncChatSecurityConfig(config.security);
    } catch (error) {
        GLaDOSLogger.debug('Security mode lookup failed before chat task');
        this._chatAuditAiConfig = { state: 'unavailable', enabled: false, model: '' };
        this.renderChatAuditStatus();
        const status = document.getElementById('chatSecurityStatus');
        if (status) status.textContent = '安全配置读取失败，发送时使用服务端默认策略。';
    }
};

/**
 * 本轮思考偏好的展示名；未知自定义档位保留原文，不臆测强度。
 */
GLaDOSConsole.CHAT_REASONING_LABELS = { low: '轻量', medium: '标准', high: '深度' };

/**
 * 思考能力读取的超时预算。
 *
 * 超时后进入"状态未知"态并给出重试入口，而不是无限停留在"读取中"。
 */
GLaDOSConsole.REASONING_CONTROLS_TIMEOUT_MS = 8000;

/** 该模型路由是否声明了可用的显式关闭值（固定思考模型为 false）。 */
GLaDOSConsole.prototype.chatReasoningCanDisable = function (modelName) {
    const model = this.findReasoningModel(modelName);
    // 能力未知时按服务端语义展示"遵循模型默认"，不承诺一次可能被忽略的关闭。
    if (!model) return false;
    if (model.thinkingCanDisable === false) return false;
    return true;
};

GLaDOSConsole.prototype.chatReasoningLevelLabel = function (level) {
    const labels = GLaDOSConsole.CHAT_REASONING_LABELS || {};
    return labels[level] ? `${labels[level]} ${level}` : String(level || '');
};

/**
 * 把机器可读状态（checkbox/select/status）同步到可见触发器与弹层。
 *
 * 状态机区分五态，避免把"读取失败"显示成"已关闭"：
 * loading / unsupported / unavailable / off / on:<level>
 */
GLaDOSConsole.prototype.renderChatReasoningControls = function () {
    const trigger = document.getElementById('chatReasoningTrigger');
    const triggerText = document.getElementById('chatReasoningTriggerText');
    const popover = document.getElementById('chatReasoningPopover');
    const optionsEl = document.getElementById('chatReasoningOptions');
    const modelEl = document.getElementById('chatReasoningModelName');
    const noteEl = document.getElementById('chatReasoningNote');
    const retryBtn = document.getElementById('chatReasoningRetry');
    const status = document.getElementById('chatReasoningStatus');
    const toggle = document.getElementById('chatThinkingEnabled');
    const level = document.getElementById('chatThinkingLevel');
    if (!trigger || !optionsEl) return;

    const state = this._chatReasoningState || { name: 'loading' };
    // 展示本轮生效模型（与触发器上的"模型：xxx"一致），而非环境激活模型。
    const model = this.effectiveChatModel() || state.model || '';
    const levels = state.levels || [];
    const canDisable = state.canDisable !== false;

    const summary = (() => {
        switch (state.name) {
            case 'loading': return '思考：读取中';
            case 'unavailable': return '思考：状态未知';
            case 'unsupported': return '思考：不支持';
            case 'config-invalid': return '思考：配置无效';
            case 'on': return `思考：${this.chatReasoningLevelLabel(level && level.value)}`;
            default: return canDisable ? '思考：不请求' : '思考：模型默认';
        }
    })();

    if (triggerText) triggerText.textContent = summary;
    trigger.classList.toggle('is-off', state.name === 'off' || state.name === 'loading');
    trigger.classList.toggle('is-unavailable',
        state.name === 'unavailable' || state.name === 'unsupported' || state.name === 'config-invalid');
    trigger.setAttribute('aria-disabled',
        state.name === 'unsupported' || state.name === 'config-invalid' ? 'true' : 'false');

    if (status) {
        // 读屏用完整语义：摘要之外还要说明发送时的实际行为。
        status.textContent = state.name === 'unavailable'
            ? '模型能力读取失败，发送时将沿用服务端默认思考设置'
            : (state.name === 'config-invalid'
                ? '激活的模型在模型定义中不存在，本轮不发送思考参数'
                : (state.name === 'unsupported' ? '当前模型未声明思考能力，本轮不发送思考参数' : summary));
    }
    if (modelEl) {
        // N-08：命中定义时附带 Provider 辅助信息，便于区分"配置无效"与"真实模型"。
        const known = model ? this.findReasoningModel(model) : null;
        modelEl.textContent = !model ? '尚未配置模型'
            : (known && known.provider ? `当前模型：${model}（提供商：${known.provider}）` : `当前模型：${model}`);
    }

    const checked = state.name === 'on' ? String(level && level.value) : 'off';
    const entries = [];
    if (canDisable) {
        entries.push({ value: 'off', label: '不请求思考' });
    } else {
        entries.push({
            value: 'off',
            label: '不请求思考参数，遵循模型默认',
            disabled: true,
            hint: '当前模型为固定思考模型，无法关闭'
        });
    }
    levels.forEach(item => entries.push({ value: item, label: this.chatReasoningLevelLabel(item) }));

    optionsEl.innerHTML = entries.map(entry => {
        const disabled = entry.disabled === true || state.name === 'unsupported' || state.name === 'unavailable';
        const isChecked = entry.value === checked;
        const valueHint = entry.value === 'off'
            ? '<span class="reasoning-option-value">关闭</span>'
            : `<span class="reasoning-option-value">${this.escapeHtml(entry.value)}</span>`;
        return `<label class="reasoning-option${disabled ? ' is-disabled' : ''}">`
            + `<input type="radio" name="chatReasoningMode" value="${this.escapeHtml(entry.value)}"`
            + `${isChecked ? ' checked' : ''}${disabled ? ' disabled' : ''}>`
            + `<span>${this.escapeHtml(entry.label)}</span>${valueHint}</label>`;
    }).join('');

    optionsEl.querySelectorAll('input[name="chatReasoningMode"]').forEach(input => {
        input.onchange = () => this.applyChatReasoningMode(input.value);
    });

    if (noteEl) {
        const notes = {
            loading: '正在读取模型能力…',
            unavailable: '无法读取模型能力；发送时将沿用服务端默认思考设置。',
            unsupported: '当前模型未声明思考协议或档位，本轮不会发送思考参数。'
        };
        if (state.name === 'config-invalid') {
            // N-08：配置无效给出修复入口；用 innerHTML 携带声明式动作按钮。
            noteEl.innerHTML = '激活的模型“' + this.escapeHtml(model || '') + '”在模型定义中不存在'
                + '（可能已被删除或改键）。本轮不会发送思考参数。'
                + `<button class="btn btn-secondary btn-sm" ${this.actionAttributes('navigate-to-models')}>前往模型管理修正</button>`;
            noteEl.classList.add('is-warning');
        } else {
            noteEl.textContent = notes[state.name] || '仅影响下一次发送，不修改全局。';
            noteEl.classList.toggle('is-warning',
                state.name === 'unavailable' || state.name === 'unsupported');
        }
    }
    if (retryBtn) retryBtn.hidden = state.name !== 'unavailable';
    if (popover && popover.hidden) trigger.setAttribute('aria-expanded', 'false');
    // 弹层在窄屏向上展开，可能覆盖输入框；只在其可见且确实遮挡时收起键盘焦点路径。
    if (popover && !popover.hidden) {
        popover.scrollTop = 0;
    }
};

/** 把弹层里的选择写回机器可读状态，并立即更新本轮偏好。 */
GLaDOSConsole.prototype.applyChatReasoningMode = function (value) {
    const toggle = document.getElementById('chatThinkingEnabled');
    const level = document.getElementById('chatThinkingLevel');
    if (!toggle || !level) return;
    if (value === 'off') {
        toggle.checked = false;
        this._chatReasoningState = Object.assign({}, this._chatReasoningState, { name: 'off' });
    } else {
        toggle.checked = true;
        level.value = value;
        this._chatReasoningState = Object.assign({}, this._chatReasoningState, { name: 'on' });
    }
    this.updateChatReasoningLevelState();
    this.renderChatReasoningControls();
    this.closeChatReasoningPopover(true);
};

GLaDOSConsole.prototype.closeChatReasoningPopover = function (returnFocus) {
    const popover = document.getElementById('chatReasoningPopover');
    const trigger = document.getElementById('chatReasoningTrigger');
    if (!popover || popover.hidden) return;
    popover.hidden = true;
    trigger?.setAttribute('aria-expanded', 'false');
    if (returnFocus) trigger?.focus();
};

GLaDOSConsole.prototype.openChatReasoningPopover = function () {
    // §8.4.4：同一片输入区同一时间最多一个浮层——生图弹层也要收起
    this.closeImageModePopovers?.(false);
    const popover = document.getElementById('chatReasoningPopover');
    const trigger = document.getElementById('chatReasoningTrigger');
    if (!popover || !trigger) return;
    if (!popover.hidden) {
        this.closeChatReasoningPopover(true);
        return;
    }
    // 思考与安全设置互斥，避免两个菜单同时占据输入区。
    // 关闭对方时不返回焦点，当前触发器随后接管焦点。
    this.closeChatComposerPopovers('chatReasoningPopover');
    popover.hidden = false;
    this.anchorPopoverAboveTrigger(popover, trigger);
    trigger.setAttribute('aria-expanded', 'true');
    const checked = popover.querySelector('input[name="chatReasoningMode"]:checked:not(:disabled)');
    (checked || popover.querySelector('input[name="chatReasoningMode"]:not(:disabled)'))?.focus();
};

/** 弹层的外部点击/Esc 收敛：元素级绑定每次重挂，document 级只挂一次。 */
GLaDOSConsole.prototype.bindChatReasoningPopover = function () {
    const trigger = document.getElementById('chatReasoningTrigger');
    const popover = document.getElementById('chatReasoningPopover');
    if (!trigger || !popover) return;
    // 页面部分（chat.html）在每次导航时整体重注入：元素级绑定必须每次重挂。
    trigger.onclick = (event) => {
        event.stopPropagation();
        this.openChatReasoningPopover();
    };
    if (this._chatReasoningPopoverBound) return;
    this._chatReasoningPopoverBound = true;
    // 用 composedPath 判定"点击是否落在触发器/弹层内"，而不是 stopPropagation——
    // 后者会一并阻断 document 上的声明式动作分发（如弹层里的"重新读取"按钮）。
    // 内部按 ID 现查元素，避免持有旧 DOM 的闭包误关新弹层。
    document.addEventListener('click', (event) => {
        const currentTrigger = document.getElementById('chatReasoningTrigger');
        if (!currentTrigger) return;
        const wrap = currentTrigger.closest('.reasoning-trigger-wrap');
        const path = event.composedPath ? event.composedPath() : [];
        if (wrap && path.includes(wrap)) return;
        this.closeChatReasoningPopover(false);
    });
    document.addEventListener('keydown', (event) => {
        if (event.key === 'Escape') this.closeChatReasoningPopover(true);
    });
};

/** Load the active model's request-level reasoning controls for the chat composer. */
GLaDOSConsole.prototype.loadChatReasoningControls = async function () {
    const toggle = document.getElementById('chatThinkingEnabled');
    const level = document.getElementById('chatThinkingLevel');
    const status = document.getElementById('chatReasoningStatus');
    if (!toggle || !level) return;
    // N-08：序号防旧响应覆盖——模型切换会并发触发本方法，晚到的旧响应不得覆盖新状态。
    const seq = (this._chatReasoningLoadSeq = (this._chatReasoningLoadSeq || 0) + 1);
    this._chatReasoningReady = false;
    this._chatReasoningState = { name: 'loading', levels: [] };
    this.bindChatReasoningPopover();
    this.renderChatReasoningControls();
    try {
        // 能力读取必须有超时：否则服务端挂起时界面会永远停在"读取中"，
        // 用户既看不到失败、也拿不到重试入口，还以为思考设置是生效的。
        const [modelsResponse, configResponse] = await Promise.all([
            this.authFetch('/api/models',
                { suppressNetworkError: true, timeoutMs: GLaDOSConsole.REASONING_CONTROLS_TIMEOUT_MS }),
            this.authFetch('/api/config/model',
                { suppressNetworkError: true, timeoutMs: GLaDOSConsole.REASONING_CONTROLS_TIMEOUT_MS })
        ]);
        if (seq !== this._chatReasoningLoadSeq) return; // 已有更新的加载在途/完成
        if (!modelsResponse.ok || !configResponse.ok) throw new Error('reasoning controls unavailable');
        const models = await modelsResponse.json();
        const config = await configResponse.json();
        if (seq !== this._chatReasoningLoadSeq) return;
        this.models = Array.isArray(models) ? models : [];
        this.currentActiveModel = config.model || '';
        // 思考档位跟随"本轮生效模型"：用户在主对话里手动换模型后，
        // 档位必须基于新模型的能力，而不是环境激活模型（否则锚定错误）。
        const effectiveModel = this.effectiveChatModel();
        // N-08：配置无效 ≠ 模型不支持——激活的模型 key 在模型定义中不存在时，
        // 必须明确说"配置无效"并给修复入口，而不是误报"不支持"。
        const modelKnown = !effectiveModel
            || Boolean(this.findReasoningModel(effectiveModel));
        const levels = modelKnown ? this.reasoningLevelsForModel(effectiveModel) : [];
        const configInvalid = !modelKnown;
        const supported = levels.length > 0;
        toggle.disabled = !supported;
        toggle.checked = supported && config.thinkingEnabled === true;
        toggle.onchange = () => {
            this._chatReasoningState = Object.assign({}, this._chatReasoningState,
                { name: toggle.checked ? 'on' : 'off' });
            this.updateChatReasoningLevelState();
            this.renderChatReasoningControls();
        };
        if (configInvalid) {
            toggle.disabled = true;
            toggle.checked = false;
            level.disabled = true;
            level.innerHTML = '<option value="">配置无效</option>';
        } else {
            this.populateReasoningLevelSelect(level, effectiveModel, config.thinkingLevel || '');
        }
        this._chatReasoningState = {
            name: configInvalid ? 'config-invalid' : (!supported ? 'unsupported' : (toggle.checked ? 'on' : 'off')),
            levels,
            model: effectiveModel,
            canDisable: modelKnown ? this.chatReasoningCanDisable(effectiveModel) : true
        };
        this.updateChatReasoningLevelState();
        if (status) {
            status.title = configInvalid
                ? '激活的模型在模型定义中不存在，请在模型管理中修正'
                : (supported ? '' : '请在模型管理中为当前模型配置思考协议和支持档位');
        }
        this._chatReasoningReady = true;
        this.renderChatReasoningControls();
    } catch (error) {
        if (seq !== this._chatReasoningLoadSeq) return;
        toggle.disabled = true;
        toggle.checked = false;
        level.disabled = true;
        level.innerHTML = '<option value="">不可用</option>';
        this._chatReasoningState = { name: 'unavailable', levels: [] };
        this.updateChatReasoningLevelState();
        this.renderChatReasoningControls();
        GLaDOSLogger.debug('Unable to load chat reasoning controls:', error);
    }
};

GLaDOSConsole.prototype.updateChatReasoningLevelState = function () {
    const toggle = document.getElementById('chatThinkingEnabled');
    const level = document.getElementById('chatThinkingLevel');
    if (!toggle || !level) return;
    level.disabled = toggle.disabled || !toggle.checked;
};

GLaDOSConsole.prototype.getChatReasoningSelection = function () {
    if (!this._chatReasoningReady) return null;
    // N-08：配置无效时不能发送"关闭思考"这种虚假结论——与能力读取失败一致，
    // 直接不携带思考字段，交由服务端默认处理。
    if ((this._chatReasoningState || {}).name === 'config-invalid') return null;
    const toggle = document.getElementById('chatThinkingEnabled');
    const level = document.getElementById('chatThinkingLevel');
    if (!toggle || toggle.disabled || !toggle.checked || !level || level.disabled) return {
        thinkingEnabled: false,
        thinkingLevel: ''
    };
    return {
        thinkingEnabled: toggle.checked === true,
        thinkingLevel: level.value || ''
    };
};

/**
 * Give first-use guidance without making a test request to the provider.
 * These three reads expose only configuration state already owned by the console.
 */
GLaDOSConsole.prototype.loadChatSetupStatus = async function () {
    const statusEl = document.getElementById('chatSetupStatus');
    if (!statusEl) return;
    const setStatus = (kind, text, action, actionText) => {
        const actionHtml = action ? `<button class="btn btn-secondary btn-sm" ${this.actionAttributes(action)}>${this.escapeHtml(actionText)}</button>` : '';
        statusEl.className = `chat-setup-status chat-setup-${kind}`;
        statusEl.innerHTML = `<span class="chat-setup-status-dot" aria-hidden="true"></span><span>${this.escapeHtml(text)}</span>${actionHtml}`;
    };
    try {
        const [providersResponse, modelsResponse, activeResponse] = await Promise.all([
            this.authFetch('/api/providers', { suppressNetworkError: true }),
            this.authFetch('/api/models', { suppressNetworkError: true }),
            this.authFetch('/api/config/model', { suppressNetworkError: true })
        ]);
        if (!providersResponse.ok || !modelsResponse.ok || !activeResponse.ok) {
            setStatus('unknown', '暂时无法确认模型配置', null, '');
            return;
        }
        const [providers, models, active] = await Promise.all([
            providersResponse.json(), modelsResponse.json(), activeResponse.json()
        ]);
        const hasProvider = Array.isArray(providers) && providers.some(provider => provider.authorized === true);
        const hasModel = Array.isArray(models) && models.length > 0;
        const isActive = Boolean(active && active.model);
        if (!hasProvider) {
            setStatus('warning', '还没有配置可用的提供商', 'navigate-to-models', '配置提供商');
        } else if (!hasModel) {
            setStatus('warning', '提供商已配置，还需要登记模型', 'navigate-to-model-management', '登记模型');
        } else if (!isActive) {
            setStatus('warning', '模型已登记，还没有激活模型', 'navigate-to-models', '激活模型');
        } else {
            setStatus('ready', `当前使用：${active.provider ? active.provider + ' / ' : ''}${active.model}`, null, '');
        }
    } catch (error) {
        GLaDOSLogger.warn('Unable to read chat setup status:', error);
        setStatus('unknown', '暂时无法确认模型配置', null, '');
    }
};

/**
 * PPO-09：探测「Prompt 优化」能力。可用时显示 ✨ 入口；不可用（未配置可优化的
 * 对话模型）时隐藏，不报错、不阻塞正常发送。
 */
GLaDOSConsole.prototype.loadPromptOptimizeStatus = async function () {
    this._promptOptimizeAvailable = false;
    this.updatePromptOptimizeButton();
    try {
        const response = await this.authFetch('/api/prompt/optimize/status',
            { suppressNetworkError: true, timeoutMs: GLaDOSConsole.REASONING_CONTROLS_TIMEOUT_MS });
        if (!response.ok) return;
        const data = await response.json().catch(() => null);
        this._promptOptimizeAvailable = Boolean(data && data.available === true);
    } catch (error) {
        this._promptOptimizeAvailable = false;
        GLaDOSLogger.debug('Unable to read prompt optimize status:', error);
    }
    this.updatePromptOptimizeButton();
};

/** 根据能力与输入框状态刷新优化入口的可见/可用性。 */
GLaDOSConsole.prototype.updatePromptOptimizeButton = function () {
    const btn = document.getElementById('chatOptimizeBtn');
    if (!btn) return;
    const available = this._promptOptimizeAvailable === true;
    btn.hidden = !available;
    if (!available) return;
    const input = document.getElementById('chatInput');
    const hasText = Boolean(input && String(input.value || '').trim());
    // 任务运行中同样禁用：优化需独占输入区状态，且要避免与排队链路/状态机交错。
    const running = this.isCurrentSessionTaskRunning();
    const blocked = this.promptOptimizeBlocksCurrentSession();
    btn.disabled = !hasText || blocked || running;
    btn.classList.toggle('loading', blocked);
};

/** PPO-05：只有当优化属于当前会话时才阻塞发送，无关会话照常可用。 */
GLaDOSConsole.prototype.promptOptimizeBlocksCurrentSession = function () {
    return this._optimizeInProgress === true
        && this._optimizeInProgressSession === this.chatSessionId;
};

/** 在途响应是否已过期：会话被切走，或 epoch 已被递增（草稿改动/切会话/新请求）。 */
GLaDOSConsole.prototype.isStalePromptOptimize = function (epoch, sessionId) {
    return epoch !== this._optimizeEpoch || sessionId !== this.chatSessionId;
};

/**
 * 仅当本次请求仍是在途状态时才复位，避免陈旧回调误清掉新请求的状态。
 */
GLaDOSConsole.prototype.resetPromptOptimizeInFlight = function (epoch) {
    if (this._optimizeInProgress !== true || this._optimizeInProgressEpoch !== epoch) return;
    this._optimizeInProgress = false;
    this._optimizeInProgressEpoch = null;
    this._optimizeInProgressSession = null;
    this.updateSendButtonMode();
    this.updatePromptOptimizeButton();
};

/**
 * PPO-03/05/06：让任何在途或待确认的优化整体失效。
 *
 * <p>切会话、切 BOT 通道、新建会话、手动改动草稿都走这里：先递增 epoch，使在途响应
 * 与模态回调（确认/取消/X）全部判定为陈旧，再清空状态并收起对比模态。epoch 必须先
 * 递增、hideModal 后调用——这样 hideModal 触发的 dismiss 回调看到的是过期 epoch，
 * 不会二次清理，也不会把「已过期」误当成「用户取消」。</p>
 */
GLaDOSConsole.prototype.invalidatePromptOptimize = function (options) {
    this._optimizeEpoch = (this._optimizeEpoch || 0) + 1;
    this._optimizeInProgress = false;
    this._optimizeInProgressEpoch = null;
    this._optimizeInProgressSession = null;
    this._optimizePendingOriginal = null;
    this._optimizePendingOptimized = false;
    const opts = options || {};
    if (opts.closeModal !== false) {
        const modal = document.getElementById('modal');
        if (modal && modal.dataset.modalKind === 'prompt-optimize'
                && modal.classList.contains('active')) {
            this.hideModal();
        }
    }
    if (opts.refresh !== false) {
        this.updateSendButtonMode();
        this.updatePromptOptimizeButton();
    }
};

/**
 * PPO-01~PPO-05：优化 → 对比 → 确认/取消 状态机。
 *
 * <p>触发后进入「进行中」状态并禁用发送；只有用户显式确认（使用优化后文案）或取消
 * （保留原文）后才解除。失败时保留原文并提示，可正常发送原文（PPO-04）。</p>
 */
GLaDOSConsole.prototype.openPromptOptimize = async function () {
    if (this._promptOptimizeAvailable !== true || this._optimizeInProgress) return;
    if (this.isCurrentSessionTaskRunning()) {
        this.showToast('当前任务执行中，完成后才能优化描述', 'warning');
        return;
    }
    const input = document.getElementById('chatInput');
    const original = input ? input.value : '';
    if (!String(original || '').trim()) {
        this.showToast('请先输入需要优化的内容', 'warning');
        return;
    }
    // PPO-06：把「本次请求」绑定到发起时的会话与 epoch。响应回来时若二者任一变化，
    // 说明用户已切走会话或改过草稿，结果不得再影响当前界面。
    const sessionId = this.chatSessionId;
    const epoch = (this._optimizeEpoch || 0) + 1;
    this._optimizeEpoch = epoch;
    this._optimizeInProgress = true;
    this._optimizeInProgressEpoch = epoch;
    this._optimizeInProgressSession = sessionId;
    this.updateSendButtonMode();
    this.updatePromptOptimizeButton();
    let optimized = null;
    try {
        const response = await this.authFetch('/api/prompt/optimize', {
            method: 'POST',
            headers: { 'Content-Type': 'application/json' },
            body: JSON.stringify({ text: original }),
            timeoutMs: 60000
        });
        const data = await response.json().catch(() => null);
        if (this.isStalePromptOptimize(epoch, sessionId)) {
            this.resetPromptOptimizeInFlight(epoch);
            return;
        }
        if (!response.ok) {
            throw new Error((data && (data.error || data.message))
                || `优化失败（HTTP ${response.status}）`);
        }
        optimized = data && data.optimizedText;
        if (!String(optimized || '').trim()) {
            throw new Error('优化模型未返回文案');
        }
    } catch (error) {
        if (this.isStalePromptOptimize(epoch, sessionId)) {
            this.resetPromptOptimizeInFlight(epoch);
            return;
        }
        this._optimizeInProgress = false;
        this._optimizeInProgressEpoch = null;
        this._optimizeInProgressSession = null;
        this.updateSendButtonMode();
        this.updatePromptOptimizeButton();
        this.showToast('AI 优化失败：' + (error && error.message ? error.message : '网络错误')
            + '，已保留原文，可直接发送', 'error');
        return;
    }
    if (this.isStalePromptOptimize(epoch, sessionId)) {
        this.resetPromptOptimizeInFlight(epoch);
        return;
    }

    // PPO-08：模型输出一律转义后再渲染，绝不 innerHTML 注入。
    const content =
        '<div class="prompt-compare">'
        + '<div class="prompt-compare-block"><div class="prompt-compare-label">原文</div>'
        + '<div class="prompt-compare-body">' + this.escapeHtml(original).replace(/\n/g, '<br>') + '</div></div>'
        + '<div class="prompt-compare-block"><div class="prompt-compare-label">优化后</div>'
        + '<div class="prompt-compare-body">' + this.escapeHtml(optimized).replace(/\n/g, '<br>') + '</div></div>'
        + '</div>';

    // 任何途径关闭（取消按钮 / X / 遮罩 / Escape）都回到「保留原文」的可发送状态。
    // epoch 已被递增时不在此处清理：那说明状态早就被 invalidatePromptOptimize 收走了。
    this._modalDismissHandler = () => {
        if (this._optimizeEpoch === epoch) {
            this._optimizeInProgress = false;
            this._optimizeInProgressEpoch = null;
            this._optimizeInProgressSession = null;
            this.updateSendButtonMode();
            this.updatePromptOptimizeButton();
        }
    };
    this.setModalLarge(true);
    this.customDialog({
        title: '确认 AI 优化描述',
        content,
        showConfirm: true,
        showCancel: true,
        confirmText: '使用优化后文案',
        cancelText: '保留原文',
        onConfirm: () => {
            // 确认时再校验一次：会话或草稿在弹窗打开后被改动过，就不能拿旧结果覆盖输入框。
            if (this.isStalePromptOptimize(epoch, sessionId)) {
                this.showToast('草稿或会话已变化，已取消本次优化', 'warning');
                return;
            }
            if (input) {
                input.value = optimized;
                input.style.height = 'auto';
            }
            this._optimizePendingOriginal = original;
            this._optimizePendingOptimized = true;
            this._optimizeInProgress = false;
            this._optimizeInProgressEpoch = null;
            this._optimizeInProgressSession = null;
            this.updateSendButtonMode();
            this.updatePromptOptimizeButton();
        },
        onCancel: () => {
            if (this.isStalePromptOptimize(epoch, sessionId)) return;
            this._optimizeInProgress = false;
            this._optimizeInProgressEpoch = null;
            this._optimizeInProgressSession = null;
            this.updateSendButtonMode();
            this.updatePromptOptimizeButton();
        }
    });
    // 给对比模态打上类型标签：切会话/改草稿时据此判断该不该收起它，
    // 避免误关掉同屏的其它模态（如安全审批）。
    const modal = document.getElementById('modal');
    if (modal) modal.dataset.modalKind = 'prompt-optimize';
};

GLaDOSConsole.prototype.startSecurityApprovalPolling = function () {
    if (this._securityApprovalTimer) return;
    var self = this;
    var refresh = async function () {
        if (self._securityApprovalInFlight) return; // TS-04：在途去重，不叠加并发 GET。
        self._securityApprovalInFlight = true;
        var myEpoch = self._securityApprovalEpoch || 0;
        try {
            var response = await self.authFetch('/api/security/approvals', { cache: 'no-store' });
            if (myEpoch !== (self._securityApprovalEpoch || 0)) return; // 已停止/切页，迟到响应作废。
            if (response.ok) {
                var data = await response.json();
                // 审计进行中的操作也要展示（"正在安全审计"），但不需要人工操作。
                self.renderSecurityApprovals({
                    approvals: data.approvals || [],
                    auditing: data.auditing || []
                });
                self.renderChatAuditStatus(data.auditing || [], data.approvals || []);
                // 团队页审计状态：按当前团队归属过滤（懒加载模块未就绪/元素缺失时安全 no-op）。
                if (typeof self.renderTeamAuditStatus === 'function') {
                    self.renderTeamAuditStatus(data.auditing || [], data.approvals || []);
                }
            } else if (response.status === 401 || response.status === 403) {
                self.renderSecurityApprovalError('无权查看审批状态');
            } else {
                self.renderSecurityApprovalError('审批状态暂时不可用（HTTP ' + response.status + '）');
            }
            var grantsResponse = await self.authFetch('/api/security/approvals/grants', { cache: 'no-store' });
            if (myEpoch !== (self._securityApprovalEpoch || 0)) return;
            if (grantsResponse.ok) {
                var grants = (await grantsResponse.json()).grants || [];
                self.renderSecurityGrants(grants);
                // TS-07：团队页本轮临时授权列表（按 teamId 过滤，独立于主对话 DOM）。
                if (typeof self.renderTeamSecurityGrants === 'function') {
                    self.renderTeamSecurityGrants(grants);
                }
            } else {
                // TS-04：此前只处理成功分支——401/403/5xx 时两条授权列表静默保留旧快照，
                // 用户会把已经失效的本轮授权当成仍然生效，甚至据此继续危险操作。
                self.renderSecurityGrantsUnavailable(
                    '授权状态暂时不可用（HTTP ' + grantsResponse.status + '）');
            }
        } catch (e) {
            // 网络错误：显示未知状态，不静默保留旧"审核中"（TS-04）。
            if (myEpoch === (self._securityApprovalEpoch || 0)) {
                self.renderSecurityApprovalError('审批状态未知（网络不可用）');
            }
        } finally {
            self._securityApprovalInFlight = false;
        }
    };
    refresh();
    this._securityApprovalTimer = setInterval(refresh, 1500);
};

/** 401/403/断网时的不可确认状态：收起旧"审核中"，触发器显示未知/无权限。 */
GLaDOSConsole.prototype.renderSecurityApprovalError = function (message) {
    var summary = { state: 'error', headline: message, auditCount: 0, humanCount: 0 };
    if (typeof this.renderTeamAuditTrigger === 'function') this.renderTeamAuditTrigger(summary);
    if (typeof this.renderTeamAuditPopoverState === 'function') this.renderTeamAuditPopoverState(summary);
    if (typeof this.renderChatAuditTrigger === 'function') this.renderChatAuditTrigger(summary);
    var status = document.getElementById('securityAuditStatus');
    if (status) {
        status.hidden = true;
        status.dataset.state = 'error';
    }
};

GLaDOSConsole.prototype.renderSecurityGrants = function (grants) {
    var status = document.getElementById('securityGrantStatus');
    if (!status) return;
    // 授权状态栏的显隐由授权行决定，但不影响审计进行中的轻量提示（§11.1）。

    var now = Date.now();
    var active = (Array.isArray(grants) ? grants : []).filter(function (grant) {
        return grant && grant.scope === 'TURN_DELEGATED' && grant.revoked !== true
            && Number(grant.expiresAt || 0) > now && (grant.grantType === 'DIRECTORY' || grant.grantType === 'COMMAND');
    });
    if (!active.length) {
        status.hidden = true;
        status.textContent = '';
        return;
    }
    var self = this;
    var markup = active.map(function (grant) {
        var type = grant.grantType === 'DIRECTORY' ? '本轮目录授权' : '本轮受限命令授权';
        var resource = grant.resource || '当前工作区';
        var scope = grant.capabilityScope || (Array.isArray(grant.actions) ? grant.actions.join('、') : '');
        return '<span class="security-grant-status-copy"><strong>' + self.escapeHtml(type) + '</strong> · ' +
            self.escapeHtml(resource) + ' · ' + self.escapeHtml(scope) + '</span>' +
            '<button type="button" class="btn btn-sm btn-secondary security-grant-revoke" data-grant-id="' +
            self.escapeHtml(grant.grantId || '') + '">撤销</button>';
    }).join('');
    // Never leave a visible empty frame when a malformed/stale grant response
    // is returned during polling. The status bar is meaningful only with a
    // complete grant row and must otherwise behave like a hidden node.
    if (!markup.trim()) {
        status.hidden = true;
        status.textContent = '';
        return;
    }
    status.innerHTML = markup;
    status.hidden = false;
    status.querySelectorAll('[data-grant-id]').forEach(function (button) {
        button.onclick = async function () {
            button.disabled = true;
            try {
                await self.authFetch('/api/security/approvals/grants/' + encodeURIComponent(button.dataset.grantId) + '/revoke', { method: 'POST' });
            } finally {
                var refresh = await self.authFetch('/api/security/approvals/grants', { cache: 'no-store' });
                if (refresh.ok) self.renderSecurityGrants((await refresh.json()).grants || []);
            }
        };
    });
};

/**
 * TS-04：授权列表读取失败时的显式状态。
 *
 * <p>授权状态条此前只在拿到授权时更新，失败时既不隐藏也不改写，等于把上一次的
 * 快照当成当前事实。无法确认就明说，并撤掉"撤销"入口——那些按钮背后的授权可能
 * 早已失效，留着只会诱导用户点一个不存在的动作。</p>
 */
GLaDOSConsole.prototype.renderSecurityGrantsUnavailable = function (reason) {
    var status = document.getElementById('securityGrantStatus');
    if (status) {
        status.innerHTML = '<span class="security-grant-status-copy">' +
            this.escapeHtml(reason || '授权状态暂时不可用') + '</span>';
        status.hidden = false;
    }
    // 团队页列表是懒加载模块，未就绪时安全 no-op。
    if (typeof this.renderTeamSecurityGrantsUnavailable === 'function') {
        this.renderTeamSecurityGrantsUnavailable(reason);
    }
};

GLaDOSConsole.prototype.stopSecurityApprovalPolling = function () {
    if (this._securityApprovalTimer) {
        clearInterval(this._securityApprovalTimer);
        this._securityApprovalTimer = null;
    }
    // 世代号 +1：在途 GET 返回时判定为过期，不会重新弹窗/更新（TS-04）。
    this._securityApprovalEpoch = (this._securityApprovalEpoch || 0) + 1;
};

var GLaDOS_PERMISSION_LABELS = {
    'SENSITIVE_OPERATION': '敏感操作',
    'WORKSPACE_OUTSIDE_ACCESS': '工作空间外访问',
    'DANGER_FULL_ACCESS': '完全访问',
    'WORKSPACE_WRITE': '工作空间写入'
};

GLaDOSConsole.prototype.buildSecurityApprovalHtml = function (approvals) {
    var self = this;
    var operationLabels = { FILE_READ: '读取文件', FILE_WRITE: '写入文件', FILE_EDIT: '编辑文件', DIRECTORY_LIST: '查看目录', PROCESS_EXECUTION: '运行命令', NETWORK_REQUEST: '访问网络', UNKNOWN: '未分类操作' };
    var riskLabels = { SAFE: '低风险', NORMAL: '一般风险', HIGH: '高风险', CRITICAL: '严重风险', UNKNOWN: '风险待确认' };
    var actionLabels = { read: '读取', write: '写入', delete: '删除', execute: '执行', network: '联网' };
    var list = function (value) { return Array.isArray(value) ? value : []; };
    var displayList = function (value, empty) {
        var values = list(value).map(function (entry) { return self.escapeHtml(String(entry)); }).filter(Boolean);
        return values.length ? values.join('<br>') : self.escapeHtml(empty || '未提供');
    };
    var expiry = function (value) {
        if (!value) return '由本次审批决定';
        var date = new Date(value);
        return Number.isNaN(date.getTime()) ? '由本次审批决定' : '截至 ' + date.toLocaleString('zh-CN', { hour12: false });
    };
    var policySummary = function (item) {
        var policy = self.escapeHtml(item.policyVersion || '当前策略');
        // v3 不向用户暴露执行隔离实现；审批卡只说明命令影响范围是否
        // 能被自动确认，避免把内部能力字段误解成安全配置项。
        return item.operationKind === 'PROCESS_EXECUTION' && item.scopeUnverifiable === true
            ? policy + ' · 命令影响范围需按当前审批模式确认'
            : policy;
    };
    return list(approvals).map(function (item) {
        var safeId = self.escapeHtml(item.id || '');
        var rawPermission = item.permission || '';
        var permissionLabel = GLaDOS_PERMISSION_LABELS[rawPermission] || rawPermission || '未命名权限';
        var permission = self.escapeHtml(permissionLabel);
        var sessionKey = self.escapeHtml(item.sessionKey || '当前对话');
        var verb = operationLabels[item.operationKind] || '执行受限操作';
        var summary = item.operationKind ? verb + (list(item.canonicalPaths).length ? ' · ' + list(item.canonicalPaths).length + ' 个资源' : '') : permissionLabel;
        if (item.requestCount > 1) summary += ' · 已合并 ' + item.requestCount + ' 次请求';
        var canDelegate = item.turnScopeAllowed === true;
        var delegatedAction = canDelegate ? '<button class="btn btn-sm btn-secondary" data-approval-action="approve-turn">本轮允许当前任务及子 Agent</button>' : '';
        var actions = list(item.requiredCapabilities || item.capabilities).map(function (action) { return actionLabels[action] || action; });
        var details = item.operationKind
            ? '<div class="security-approval-detail-grid">' +
            '<div><span class="security-approval-detail-label">操作</span><span>' + self.escapeHtml(verb) + '</span></div>' +
            '<div><span class="security-approval-detail-label">风险</span><span>' + self.escapeHtml(riskLabels[item.risk] || item.risk || '风险待确认') + '</span></div>' +
            '<div><span class="security-approval-detail-label">动作</span><span>' + self.escapeHtml(actions.join('、') || '未提供') + '</span></div>' +
            '<div><span class="security-approval-detail-label">有效期</span><span>' + expiry(item.expiresAt) + '</span></div>' +
            '<div><span class="security-approval-detail-label">资源</span><span>' + displayList(item.canonicalPaths, '未提供路径') + '</span></div>' +
            '<div><span class="security-approval-detail-label">网络目标</span><span>' + displayList(item.networkTargets, '不包含联网') + '</span></div>' +
            '</div><div class="security-approval-scope-note"><span class="security-approval-detail-label">不会授予</span><span>' + displayList(item.wouldNotGrant, '其他未列明能力') + '</span></div>' +
            '<div class="security-approval-technical"><span class="security-approval-detail-label">策略</span><span>' + policySummary(item) + '</span></div>' +
            '<div class="security-approval-command"><span class="security-approval-detail-label">执行内容</span><code>' + self.escapeHtml(item.command || (list(item.argv).join(' ') || '未提供命令')) + '</code></div>' +
            (item.inlineDiff ? '<details class="security-approval-diff"><summary>查看变更摘要</summary><div class="security-approval-diff-summary">' + self.escapeHtml((item.diffFileCount || 0) + ' 个文件 · +' + (item.diffAddedLines || 0) + ' / -' + (item.diffRemovedLines || 0) + ' 行 · SHA-256 ' + (item.diffSha256 || '未提供') + (item.diffBinary ? ' · 二进制 ' + (item.diffBinaryType || '') : '')) + '</div><pre><code>' + self.escapeHtml(item.inlineDiff) + '</code></pre>' + (item.fullDiffAvailable ? '<button type="button" class="btn btn-sm btn-secondary security-approval-download" data-approval-download="' + safeId + '">下载完整 diff</button>' : '') + '</details>' : '')
            : '<div class="security-approval-legacy-note">此请求未提供结构化操作详情，请按最小范围审批。</div>';
        return '<article class="security-approval-item" data-approval-id="' + safeId + '">' +
            '<div class="security-approval-item-header"><div class="security-approval-permission"><span class="security-approval-detail-label">请求操作</span><strong>' + self.escapeHtml(summary) + '</strong><span class="security-approval-permission-type">' + permission + '</span></div>' +
            '<div class="security-approval-session" title="' + sessionKey + '"><span class="security-approval-detail-label">会话</span><span>' + sessionKey + '</span></div></div>' +
            (function () {
                var statusLabels = {
                    AUDITING: '正在安全审计…', WAITING_HUMAN: '等待你确认',
                    AUTHORIZED: '已授权', EXECUTING: '执行中',
                    SUCCEEDED: '已完成', FAILED: '执行失败', REVALIDATING: '策略已变化，需要重新确认'
                };
                var label = statusLabels[item.status];
                if (!label) return '';
                return '<div class="security-approval-status" data-status="' + self.escapeHtml(item.status) + '"><span class="security-approval-detail-label">状态</span><span>' + self.escapeHtml(label) + '</span></div>';
            })() +
            '<div class="security-approval-reason"><span class="security-approval-detail-label">为什么</span><span>' + self.escapeHtml(item.reasonDetail || item.justification || '请求执行受限操作；请查看变更详情。') + '</span></div>' +
            (item.approvalPaused ? '<div class="security-approval-scope-note"><span class="security-approval-detail-label">已暂停派发</span><span>同一根任务的待审批请求达到上限，处理此卡后才会继续。</span></div>' : '') +
            (function () {
                var hits = list(item.matchedRules);
                if (!hits.length) return '';
                var names = hits.map(function (hit) { return self.escapeHtml(hit.ruleName || hit.ruleId || '命令规则'); }).join('、');
                return '<div class="security-approval-scope-note"><span class="security-approval-detail-label">命中规则</span><span>' + names + '</span></div>';
            })() +
            (function () {
                var audit = item.auditAi;
                if (audit) {
                    var text = self.auditAiDecisionLabel(audit.decision);
                    var extra = audit.summary ? '：' + self.escapeHtml(audit.summary) : '';
                    var risk = audit.riskLevel && audit.riskLevel !== 'UNKNOWN' ? '（风险 ' + self.escapeHtml(audit.riskLevel) + '）' : '';
                    var diagnostics = [];
                    if (audit.decision === 'REQUIRE_HUMAN') diagnostics.push('未自动放行，已转人工审批');
                    if (audit.decision === 'DENY') diagnostics.push('AI建议拒绝，仍需你决定是否覆盖');
                    if (audit.model) diagnostics.push('模型：' + self.escapeHtml(audit.model));
                    if (audit.errorCode) diagnostics.push('原因：' + self.escapeHtml(self.auditAiErrorLabel(audit.errorCode)));
                    var diagnosticText = diagnostics.length ? '<small class="security-approval-audit-diagnostic">' + diagnostics.join(' · ') + '</small>' : '';
                    var cls = audit.decision === 'DENY' ? ' security-approval-audit-deny' : '';
                    return '<div class="security-approval-audit' + cls + '"><span class="security-approval-detail-label">安全审计 AI</span><span>' + self.escapeHtml(text) + risk + extra + diagnosticText + '</span></div>';
                }
                if (item.auditPending) {
                    return '<div class="security-approval-audit"><span class="security-approval-detail-label">安全审计 AI</span><span class="security-approval-audit-pending">正在安全审计…</span></div>';
                }
                return '';
            })() +
            '<details class="security-approval-details"><summary>查看影响范围和技术详情</summary>' + details + '</details>' +
            '<div class="security-approval-actions"><button class="btn btn-sm btn-primary" data-approval-action="approve-once">仅允许这一次</button>' + delegatedAction + (item.sessionScopeAllowed === false ? '' : '<button class="btn btn-sm btn-secondary" data-approval-action="approve-session">允许当前会话</button>') + '<button class="btn btn-sm security-approval-reject" data-approval-action="reject">拒绝</button></div></article>';
    }).join('');
};

GLaDOSConsole.prototype.downloadSecurityApprovalDiff = async function (button) {
    var item = button && button.closest('[data-approval-id]');
    var id = item && item.getAttribute('data-approval-id');
    if (!id) return;
    var original = button.textContent;
    button.disabled = true;
    button.textContent = '准备下载…';
    try {
        var metadataResponse = await this.authFetch('/api/security/approvals/' + encodeURIComponent(id) + '/diff', { cache: 'no-store' });
        if (!metadataResponse.ok) throw new Error('diff metadata unavailable');
        var metadata = await metadataResponse.json();
        var contentResponse = await this.authFetch(metadata.downloadPath, { cache: 'no-store' });
        if (!contentResponse.ok) throw new Error('diff download unavailable');
        var blob = await contentResponse.blob();
        var url = URL.createObjectURL(blob);
        var anchor = document.createElement('a');
        anchor.href = url;
        anchor.download = 'approval-' + id + '.diff';
        document.body.appendChild(anchor);
        anchor.click();
        anchor.remove();
        URL.revokeObjectURL(url);
    } catch (error) {
        if (this.showToast) this.showToast('完整 diff 下载失败，请稍后重试', 'warning');
    } finally {
        button.disabled = false;
        button.textContent = original;
    }
};

/**
 * 安全审计 AI 结论的展示文案（TS-06）。
 *
 * <p>审批卡与团队审计弹层共用同一份映射：两处各写一套的话，同一个 ALLOW 会在
 * 卡片里叫「建议放行」、在团队弹层里叫别的，用户无法对齐同一条结论。</p>
 */
GLaDOSConsole.prototype.auditAiDecisionLabel = function (decision) {
    var labels = { ALLOW: '建议放行', DENY: '建议拒绝', REQUIRE_HUMAN: '无法确定，需人工判断' };
    return labels[decision] || decision || '';
};

/** 审计失败原因码的展示文案；未知码原样回显，不吞掉信息。 */
GLaDOSConsole.prototype.auditAiErrorLabel = function (errorCode) {
    var labels = {
        AUDIT_UNAVAILABLE: '模型不可用', AUDIT_TIMEOUT: '审计超时',
        AUDIT_INVALID_RESPONSE: '模型返回格式无效', AUDIT_REDACTION_INCOMPLETE: '输入无法安全脱敏',
        AUDIT_BACKPRESSURE: '审计并发已满'
    };
    return labels[errorCode] || errorCode || '';
};

GLaDOSConsole.prototype.renderSecurityApprovals = function (payload) {
    var self = this;
    var approvals = Array.isArray(payload) ? payload : (payload && Array.isArray(payload.approvals) ? payload.approvals : []);
    var auditing = payload && Array.isArray(payload.auditing) ? payload.auditing : [];
    var modal = document.getElementById('modal');
    if (!approvals.length) {
        if (modal && modal.dataset.modalKind === 'security-approval' && modal.classList.contains('active')) {
            this.hideModal();
        }
        document.querySelectorAll('.security-approval-pending-notice').forEach(function (node) { node.remove(); });
        this._securityApprovalModalIds = null;
        // 审计进行中：不弹必须关闭的成功窗（§11.1）；进行中提示由
        // renderChatAuditStatus 的输入框上方横幅统一承载，避免双横幅重复。
        return;
    }
    // 签名包含 status/reasonDetail：同 ID 但理由/状态更新时仍要重渲染（TS-05）。
    var ids = approvals.map(function (item) {
        return String(item.id || '') + ':' + (item.status || '') + ':' + (item.reasonDetail || '');
    }).join('|');
    var modalIsApproval = modal && modal.dataset.modalKind === 'security-approval';
    if (modal && modal.classList.contains('active') && !modalIsApproval) {
        // TS-05：其他表单模态保持输入内容，同时插入不抢焦点的待审批提示。
        this.renderChatAuditStatus(auditing, approvals);
        var noticeHost = modal.querySelector('.modal-body') || modal.querySelector('.modal-content');
        if (noticeHost && approvals.length && !noticeHost.querySelector('.security-approval-pending-notice')) {
            var notice = document.createElement('div');
            notice.className = 'security-approval-pending-notice';
            notice.setAttribute('role', 'status');
            notice.textContent = '有 ' + approvals.length + ' 项安全审批待处理，请完成当前表单后处理。';
            noticeHost.insertBefore(notice, noticeHost.firstChild);
        }
        return;
    }
    if (modalIsApproval && modal.classList.contains('active') && this._securityApprovalModalIds === ids) return;

    this._securityApprovalModalIds = ids;
    this.customDialog({
        title: '需要你的确认',
        content: '<div class="security-approval-modal-intro"><span class="security-approval-heading-icon" aria-hidden="true">!</span><div><strong>AI 请求使用受限权限</strong><span>确认后才会继续执行 · ' + approvals.length + ' 项待处理</span></div></div><div class="security-approval-modal-list">' + self.buildSecurityApprovalHtml(approvals) + '</div>',
        showConfirm: false,
        showCancel: false
    });
    modal = document.getElementById('modal');
    if (!modal) return;
    modal.dataset.modalKind = 'security-approval';
    var modalContent = modal.querySelector('.modal-content');
    if (modalContent) modalContent.classList.add('security-approval-modal-content');
    var modalBody = modal.querySelector('.modal-body');
    if (!modalBody) return;

    modalBody.querySelectorAll('[data-approval-download]').forEach(function (button) {
        button.onclick = function () { return self.downloadSecurityApprovalDiff(button); };
    });
    modalBody.querySelectorAll('[data-approval-action]').forEach(function (button) {
        button.onclick = async function () {
            var item = button.closest('[data-approval-id]');
            var id = item && item.getAttribute('data-approval-id');
            if (!id) return;
            item.querySelectorAll('button').forEach(function (b) { b.disabled = true; });
            var action = button.getAttribute('data-approval-action');
            var data = approvals.find(function (entry) { return String(entry.id) === String(id); }) || {};
            try {
                var resp = await self.authFetch('/api/security/approvals/' + encodeURIComponent(id), {
                    method: 'POST', headers: { 'Content-Type': 'application/json' },
                    body: JSON.stringify({
                        approved: action === 'approve-once' || action === 'approve-session' || action === 'approve-turn',
                        scope: action === 'approve-turn' ? 'TURN_DELEGATED' : (action === 'approve-session' ? 'SESSION' : 'ONCE'),
                        policyVersion: data.policyVersion || undefined
                    })
                });
                if (!resp.ok) {
                    // 409 = 已处理/策略版本已变化；恢复按钮并提示，而不是静默禁用（TS-05）。
                    self.showToast(resp.status === 409
                        ? '审批状态已变化，已刷新列表'
                        : '审批处理失败（HTTP ' + resp.status + '）', 'error');
                    item.querySelectorAll('button').forEach(function (b) { b.disabled = false; });
                }
            } catch (e) {
                self.showToast('审批处理失败：' + (e && e.message ? e.message : '网络错误'), 'error');
                item.querySelectorAll('button').forEach(function (b) { b.disabled = false; });
            }
        };
    });
};

/* ==========================================================================
   Agent 问询弹窗（ask_user 工具）
   --------------------------------------------------------------------------
   AI 在计划/执行中需要用户拍板时，ask_user 工具会阻塞等待；这里轮询后端
   /api/agent/questions，把待作答的问题渲染成一个模态弹窗。多题问询在同一个
   弹窗中逐题展示，用户点击“下一步”后才进入下一题。

   与安全审批面板共用同一个后端节奏（1.5s 轮询），因为 `tool` 角色消息承载不了
   交互，阻塞式的问询必须由前端把答案递回去。
   ========================================================================== */

GLaDOSConsole.prototype.startUserQuestionPolling = function () {
    if (this._userQuestionTimer) return;
    var self = this;
    var refresh = function () {
        // 轮询失败绝不能打扰正常聊天（例如后端未升级、网络抖动）
        self.pollUserQuestions().catch(function () {});
    };
    refresh();
    this._userQuestionTimer = setInterval(refresh, 1500);
};

GLaDOSConsole.prototype.stopUserQuestionPolling = function () {
    if (!this._userQuestionTimer) return;
    clearInterval(this._userQuestionTimer);
    this._userQuestionTimer = null;
    this._activeQuestionId = null;
    this._userQuestionPending = null;
    this._userQuestionExpiredFor = null;
    // 世代号 +1：已经在途的那次 GET 回来时会被判定为过期，不会重新弹窗。
    this._userQuestionEpoch = (this._userQuestionEpoch || 0) + 1;
    this.clearUserQuestionCountdown();
};

/** 记录一个已取消的问询 ID，避免迟到的轮询结果把它重新弹出来。 */
GLaDOSConsole.prototype.rememberCancelledQuestion = function (questionId) {
    if (!questionId) return;
    if (!this._userQuestionCancelledIds) this._userQuestionCancelledIds = new Set();
    this._userQuestionCancelledIds.add(String(questionId));
    // 有界：只保留最近 20 个，避免长时间会话里无限增长。
    while (this._userQuestionCancelledIds.size > 20) {
        const oldest = this._userQuestionCancelledIds.values().next().value;
        this._userQuestionCancelledIds.delete(oldest);
    }
};

GLaDOSConsole.prototype.pollUserQuestions = async function () {
    if (this._userQuestionPostInFlight) return;
    // 上一轮 GET 还没回来时不再发新的：慢网下 1.5 秒间隔会叠出多个并发请求，
    // 每个都拿一份待答列表去弹窗，最后一个回来的反而覆盖了用户刚看到的题。
    if (this._userQuestionPollInFlight) return;
    this._userQuestionPollInFlight = true;
    var epoch = this._userQuestionEpoch || 0;
    try {
        var response = await this.authFetch('/api/agent/questions', { cache: 'no-store' });
        // 会话已失效：继续轮询只会一直 401/403，停下来等重新登录。
        if (response.status === 401 || response.status === 403) {
            this.stopUserQuestionPolling();
            return;
        }
        if (!response.ok) return;
        var data = await response.json();
        // 请求期间用户已取消/已作答，或已离开聊天页：这份结果不再适用。
        if (epoch !== (this._userQuestionEpoch || 0)) return;
        var questions = data.questions || [];

        // 抽屉已打开：同一问询仍在等待就不重建（保住用户当前选择与收起状态）；服务端
        // 已不再等待（超时移除、已在其它位置处理）才如实关闭，并继续看有没有新问询——
        // 否则这张死卡片会一直占着活动 id，把后续所有问询都挡在轮询之外。
        if (this._activeQuestionId) {
            var activeId = String(this._activeQuestionId);
            var stillPending = questions.some(function (item) {
                return item && String(item.id) === activeId;
            });
            if (stillPending) return;
            this.closeFinishedUserQuestion(this._userQuestionExpiredFor
                ? '问询已超时，本轮等待已结束，面板已自动关闭。'
                : '该问询已结束（超时或已在其它位置处理），面板已自动关闭。');
        }

        if (!questions.length) return;
        var next = questions[0];
        // 服务端可能还没把刚取消/刚作答的问询摘掉，不能把它重新弹出来。
        if (this._userQuestionCancelledIds
            && this._userQuestionCancelledIds.has(String(next.id))) return;
        this.showUserQuestionDrawer(next);
    } catch (error) {
        // 轮询失败绝不能打扰正常聊天（例如后端未升级、网络抖动）
    } finally {
        this._userQuestionPollInFlight = false;
    }
};

/**
 * 在持久化的弹窗容器上绑定一次委托监听：用户勾选选项或输入自由答案后，
 * 立即撤掉"未作答"的错误提示与标红，让页面反馈与真实作答状态同步。
 */
GLaDOSConsole.prototype.bindUserQuestionFeedbackClearing = function () {
    var drawer = document.getElementById('userQuestionDrawer');
    if (!drawer || this._userQuestionFeedbackBound) return;
    this._userQuestionFeedbackBound = true;
    var self = this;
    var clear = function () {
        var errorEl = document.querySelector('#userQuestionDrawer [data-role="user-question-error"]');
        if (errorEl) {
            errorEl.textContent = '';
            errorEl.classList.remove('is-visible');
        }
        document.querySelectorAll('#userQuestionDrawer .user-question-item.is-unanswered').forEach(function (el) {
            el.classList.remove('is-unanswered');
        });
    };
    var isQuestionInput = function (target) {
        return target && typeof target.matches === 'function'
            && (target.matches('input[name^="uq-"]') || target.matches('.user-question-other'));
    };
    drawer.addEventListener('change', function (event) {
        if (isQuestionInput(event.target)) clear();
    });
    drawer.addEventListener('input', function (event) {
        if (isQuestionInput(event.target)) clear();
    });
    // Esc：未过期只收起、不取消（AQD-03）；已过期则直接关闭（与服务端超时收尾对齐）。
    document.addEventListener('keydown', function (event) {
        if (event.key !== 'Escape') return;
        var modal = document.getElementById('modal');
        if (modal && modal.classList.contains('active')) return;
        var current = document.getElementById('userQuestionDrawer');
        if (current && !current.hidden && !self._userQuestionCollapsed) {
            if (self._userQuestionExpiredFor) {
                self.dismissExpiredUserQuestion();
            } else {
                self.collapseUserQuestionDrawer();
            }
        }
    });
};

/**
 * 渲染并展示 ask_user 决策抽屉（AQD-01/02/04）。
 *
 * 抽屉位于输入框上方，可收起（收起 ≠ 取消）；空闲时自动展开，输入框有草稿或
 * 存在高优先级安全状态时先收起为灯泡提示。自动展开不抢焦点、不改消息滚动。
 */
GLaDOSConsole.prototype.showUserQuestionDrawer = function (pending) {
    this._activeQuestionId = pending.id;
    this._userQuestionPending = pending;
    pending.currentIndex = Number.isInteger(pending.currentIndex) ? pending.currentIndex : 0;
    pending.totalQuestions = pending.totalQuestions || pending.questions.length;
    this._userQuestionCancelSent = false;
    this._userQuestionExpiredFor = null;
    this.clearUserQuestionCountdown();

    var input = document.getElementById('chatInput');
    var hasDraft = Boolean(input && input.value && input.value.trim().length > 0);
    // AQD：收起偏好跨刷新恢复——用户明确收起后记住，刷新不再自动展开。
    var prefersCollapsed = false;
    try { prefersCollapsed = localStorage.getItem('glados_user_question_collapsed') === '1'; } catch (e) { /* 忽略 */ }
    // AQD：阅读较长历史（已上翻离开底部）时保持低干扰——不自动展开完整内容，转为灯泡提示。
    var readingHistory = this._chatPinnedToBottom === false;
    this._userQuestionCollapsed = hasDraft || this.isSecurityApprovalPending()
        || prefersCollapsed || readingHistory;

    // AQD：首访指引浮层会遮挡抽屉提交按钮，打开问询抽屉前先收起。
    if (typeof this.dismissEmbeddedGuideForOverlay === 'function') {
        this.dismissEmbeddedGuideForOverlay();
    }

    // 问询自动展开时收起本轮执行状态栏详情，避免双重高面板挤压输入区（AQD-06）。
    if (!this._userQuestionCollapsed
            && this._turnStatus && this._turnStatus.expanded
            && typeof this.renderTurnStatus === 'function') {
        this._turnStatus.expanded = false;
        this.renderTurnStatus();
    }

    this.renderUserQuestionDrawer();
    // 用户一旦开始作答就撤掉"未作答"提示，避免误报残留。
    this.bindUserQuestionFeedbackClearing();
    this.startUserQuestionCountdown(pending);
};

/** 是否存在高优先级安全状态（审核中/转人工/待审批/告警，或其它模态弹窗打开）。 */
GLaDOSConsole.prototype.isSecurityApprovalPending = function () {
    var audit = document.getElementById('securityAuditStatus');
    if (audit && !audit.hidden) {
        var state = audit.dataset.state || '';
        if (state === 'auditing' || state === 'human' || state === 'pending' || state === 'warning') {
            return true;
        }
    }
    var modal = document.getElementById('modal');
    return Boolean(modal && modal.classList.contains('active'));
};

/** 渲染抽屉 DOM（标题/进度/倒计时/正文/底部动作/灯泡）。 */
GLaDOSConsole.prototype.renderUserQuestionDrawer = function () {
    var drawer = document.getElementById('userQuestionDrawer');
    if (!drawer) return;
    var pending = this._userQuestionPending;
    if (!pending) {
        this.hideUserQuestionDrawer();
        return;
    }
    drawer.hidden = false;

    var delegated = pending.delegated || (pending.askedBy && pending.askedBy.length);
    var title = delegated
        ? '来自团队成员 ' + this.escapeHtml(pending.askedBy)
        : 'AI 等待你的决定';
    var paged = Number.isInteger(pending.currentIndex);
    var total = pending.totalQuestions || pending.questions.length;
    var submitLabel = (paged && total > 1) ? '下一步' : '提交选择';

    drawer.innerHTML =
        '<div class="user-question-drawer-expanded">' +
            '<div class="user-question-drawer-header">' +
                '<span class="user-question-drawer-icon" aria-hidden="true">💡</span>' +
                '<span class="user-question-drawer-title">' + title + '</span>' +
                '<span class="user-question-drawer-spacer"></span>' +
                '<button class="btn btn-text btn-sm user-question-drawer-collapse" type="button" aria-label="收起问询" aria-expanded="true" aria-controls="userQuestionDrawer">收起</button>' +
                '<button class="btn btn-text btn-sm user-question-drawer-close" type="button" aria-label="收起问询">×</button>' +
            '</div>' +
            '<div class="user-question-drawer-body" id="userQuestionDrawerBody">' + this.buildUserQuestionHtml(pending) + '</div>' +
            '<div class="user-question-drawer-footer">' +
                '<button class="btn btn-secondary btn-sm user-question-drawer-cancel" type="button">取消并停止</button>' +
                '<span class="user-question-drawer-spacer"></span>' +
                '<button class="btn btn-primary btn-sm user-question-drawer-submit" type="button">' + submitLabel + '</button>' +
            '</div>' +
        '</div>' +
        '<div class="user-question-drawer-collapsed" role="status" aria-live="polite">' +
            '<span class="user-question-drawer-icon" aria-hidden="true">💡</span>' +
            '<span data-role="user-question-bar-text">待处理问询 · 1</span>' +
            '<span class="user-question-drawer-spacer"></span>' +
            '<button class="btn btn-text btn-sm user-question-drawer-open" type="button" aria-label="打开待处理问询">查看问询</button>' +
        '</div>';

    this.applyUserQuestionDrawerState();
    this.bindUserQuestionDrawerActions();
};

/** 根据收起/展开状态切换抽屉视觉。 */
GLaDOSConsole.prototype.applyUserQuestionDrawerState = function () {
    var drawer = document.getElementById('userQuestionDrawer');
    if (!drawer) return;
    var collapsed = Boolean(this._userQuestionCollapsed);
    drawer.classList.toggle('is-collapsed', collapsed);
    drawer.setAttribute('aria-expanded', collapsed ? 'false' : 'true');
};

/** 绑定抽屉内按钮动作（收起/×/查看问询/取消并停止/提交）。 */
GLaDOSConsole.prototype.bindUserQuestionDrawerActions = function () {
    var self = this;
    var drawer = document.getElementById('userQuestionDrawer');
    if (!drawer) return;
    var bind = function (selector, handler) {
        var el = drawer.querySelector(selector);
        if (el) el.onclick = handler;
    };
    bind('.user-question-drawer-collapse', function () { self.collapseUserQuestionDrawer(); });
    // × 的语义分两档：未过期 = 收起（AQD-03，不取消）；已过期 = 直接关闭——
    // 服务端超时已自行取消执行并移除问询，此时没有任何"取消"可保留，卡着只会让面板关不掉。
    bind('.user-question-drawer-close', function () {
        if (self._userQuestionExpiredFor) {
            self.dismissExpiredUserQuestion();
        } else {
            self.collapseUserQuestionDrawer();
        }
    });
    bind('.user-question-drawer-open', function () { self.expandUserQuestionDrawer(); });
    bind('.user-question-drawer-cancel', function () { self.cancelAndStopUserQuestion(); });
    bind('.user-question-drawer-submit', function () { self.submitUserQuestion(self._userQuestionPending); });
};

/** 收起问询：只隐藏正文，不取消 Agent（AQD-03）。 */
GLaDOSConsole.prototype.collapseUserQuestionDrawer = function () {
    this._userQuestionCollapsed = true;
    // AQD：显式收起写入偏好，刷新后保持收起。
    try { localStorage.setItem('glados_user_question_collapsed', '1'); } catch (e) { /* 忽略 */ }
    this.applyUserQuestionDrawerState();
    var openBtn = document.querySelector('#userQuestionDrawer .user-question-drawer-open');
    if (openBtn && typeof openBtn.focus === 'function') openBtn.focus();
};

/** 重新展开当前待处理问询。 */
GLaDOSConsole.prototype.expandUserQuestionDrawer = function () {
    this._userQuestionCollapsed = false;
    // AQD：显式展开清除偏好，刷新后恢复展开。
    try { localStorage.removeItem('glados_user_question_collapsed'); } catch (e) { /* 忽略 */ }
    this.applyUserQuestionDrawerState();
};

/** 明确的取消入口：取消问询并停止当前 Agent（AQD-03/09）。 */
GLaDOSConsole.prototype.cancelAndStopUserQuestion = function () {
    var pending = this._userQuestionPending;
    if (!pending) return;
    this.dismissUserQuestion(pending.id);
};

/** 隐藏抽屉容器（提交成功/取消成功后调用）。 */
GLaDOSConsole.prototype.hideUserQuestionDrawer = function () {
    this._userQuestionExpiredFor = null;
    var drawer = document.getElementById('userQuestionDrawer');
    if (drawer) {
        drawer.hidden = true;
        drawer.innerHTML = '';
        drawer.classList.remove('is-collapsed');
        drawer.setAttribute('aria-expanded', 'false');
    }
};

/**
 * 构建问询表单 HTML。
 *
 * 所有来自模型/后端的文本都经 escapeHtml 转义——问询内容可能间接来自
 * 被抓取的网页等不可信来源，这里必须当作不可信输入处理。
 * 选项的 value 使用下标而非文本，避免属性转义的边界问题。
 */
GLaDOSConsole.prototype.buildUserQuestionHtml = function (pending) {
    var self = this;
    var html = '<div class="user-question-body">';
    var paged = Number.isInteger(pending.currentIndex);
    var currentIndex = paged ? Math.max(0, Math.min(pending.currentIndex, pending.questions.length - 1)) : 0;
    var totalQuestions = pending.totalQuestions || pending.questions.length;

    if (paged) {
        html += '<div class="user-question-progress"><strong>问题 ' + (currentIndex + 1) +
            ' / ' + totalQuestions + '</strong><span data-role="user-question-countdown"></span></div>';
    }

    if (pending.askedBy && pending.askedBy.length) {
        html += '<div class="user-question-meta">来自团队成员 <strong>' +
            self.escapeHtml(pending.askedBy) + '</strong> 的提问</div>';
    }

    var questions = paged
        ? [{ question: pending.questions[currentIndex], index: currentIndex }]
        : pending.questions.map(function (question, index) { return { question: question, index: index }; });
    questions.forEach(function (entry) {
        var question = entry.question;
        var questionIndex = entry.index;
        html += '<div class="user-question-item" data-question-index="' + questionIndex + '">';
        html += '<div class="user-question-head">';
        if (question.header) {
            html += '<span class="user-question-chip">' + self.escapeHtml(question.header) + '</span>';
        }
        html += '<span class="user-question-mode">' + (question.multiSelect ? '多选' : '单选') + '</span>';
        html += '</div>';
        html += '<div class="user-question-text">' + self.escapeHtml(question.question) + '</div>';
        html += '<div class="user-question-options">';

        var inputType = question.multiSelect ? 'checkbox' : 'radio';
        (question.options || []).forEach(function (option, optionIndex) {
            html += '<label class="user-question-option">' +
                '<input type="' + inputType + '" name="uq-' + questionIndex + '" value="' + optionIndex + '">' +
                '<span class="user-question-option-main">' +
                '<span class="user-question-option-label">' + self.escapeHtml(option.label) + '</span>' +
                (option.description
                    ? '<span class="user-question-option-desc">' + self.escapeHtml(option.description) + '</span>'
                    : '') +
                '</span></label>';
        });

        html += '</div>';
        html += '<input class="user-question-other" type="text" data-other-index="' + questionIndex +
            '" placeholder="都不合适？在这里输入你的答案">';
        html += '</div>';
    });

    html += '<div class="user-question-hint">请先选择一个选项，或在下方的输入框填写你的答案，然后再继续。未作答无法直接跳过。</div>';
    html += '<div class="user-question-error" data-role="user-question-error"></div>';
    html += '</div>';
    return html;
};

/** 收集当前抽屉里的作答。 */
GLaDOSConsole.prototype.collectUserQuestionAnswers = function (pending) {
    var body = document.querySelector('#userQuestionDrawer .user-question-body') || document;
    var answers = [];
    pending.questions.forEach(function (question, questionIndex) {
        var selected = [];
        body.querySelectorAll('input[name="uq-' + questionIndex + '"]:checked').forEach(function (input) {
            var optionIndex = parseInt(input.value, 10);
            var option = (question.options || [])[optionIndex];
            if (option) selected.push(option.label);
        });
        var otherInput = body.querySelector('.user-question-other[data-other-index="' + questionIndex + '"]');
        answers.push({
            selected: selected,
            other: otherInput ? otherInput.value.trim() : ''
        });
    });
    return answers;
};

/** 该题是否已作答：勾选了至少一个选项，或在自由输入里填了内容（空白不算）。 */
GLaDOSConsole.prototype.userQuestionIsAnswered = function (answer) {
    return Boolean(answer)
        && (answer.selected.length > 0 || (answer.other || '').trim().length > 0);
};

/** 第一个未作答的题的下标；全部已作答时返回 null。 */
GLaDOSConsole.prototype.firstUnansweredUserQuestion = function (answers) {
    for (var i = 0; i < answers.length; i++) {
        if (!this.userQuestionIsAnswered(answers[i])) return i;
    }
    return null;
};

/** 未作答被拦截时的页面反馈：显示错误提示、标红该题并聚焦其选项。 */
GLaDOSConsole.prototype.flagUnansweredUserQuestion = function (questionIndex) {
    var errorEl = document.querySelector('[data-role="user-question-error"]');
    if (errorEl) {
        errorEl.textContent = '请先选择一个选项；如果都不合适，请在上方输入你的答案。';
        errorEl.classList.add('is-visible');
    }
    var item = document.querySelector('.user-question-item[data-question-index="' + questionIndex + '"]');
    if (item) {
        item.classList.add('is-unanswered');
        var input = item.querySelector('input[name="uq-' + questionIndex + '"], .user-question-other');
        if (input && typeof input.focus === 'function') input.focus({ preventScroll: false });
        if (typeof item.scrollIntoView === 'function') {
            item.scrollIntoView({ block: 'center', behavior: 'smooth' });
        }
    }
};

/** 提交作答；返回 false 表示提交失败、抽屉保持打开。 */
GLaDOSConsole.prototype.submitUserQuestion = async function (pending) {
    var paged = Number.isInteger(pending.currentIndex);
    var questionIndex = paged ? pending.currentIndex : null;
    var answers = this.collectUserQuestionAnswers(pending);

    // answers 按题号下标排列；分页时只有当前题在 DOM 里，取当前题的作答。
    var current = paged ? answers[pending.currentIndex] : null;
    // 未勾选任何选项也未填写自由输入时，不允许直接跳过：给出页面反馈，让用户明确作答。
    var unanswered = paged
        ? (this.userQuestionIsAnswered(current) ? null : pending.currentIndex)
        : this.firstUnansweredUserQuestion(answers);
    if (unanswered !== null) {
        this.flagUnansweredUserQuestion(unanswered);
        return false;
    }

    var posted = await this.postUserQuestionAnswers(pending.id, paged ? current : answers, questionIndex);
    if (!posted || !posted.ok || (paged && !posted.accepted)) {
        // 404 = 服务端已不再等待此问询（超时移除 / 已在其它位置处理）：如实关闭，
        // 不能留一句「请重试」把用户困在一个必然失败的动作上。
        if (posted && posted.status === 404) {
            this.closeFinishedUserQuestion(this._userQuestionExpiredFor
                ? '问询已超时，本轮等待已结束，面板已自动关闭。'
                : '该问询已结束（超时或已在其它位置处理），面板已自动关闭。');
            return false;
        }
        var errorEl = document.querySelector('#userQuestionDrawer [data-role="user-question-error"]');
        if (errorEl) {
            errorEl.textContent = '提交失败，请重试。';
            errorEl.classList.add('is-visible');
        }
        return false;
    }
    if (!paged || posted.completed) {
        // 统一走本地关闭：清活动 id、hide 抽屉，并把 id 记入取消集合，
        // 防止在途的旧轮询响应把已作答的问询重新弹出来。
        this.closeFinishedUserQuestion(null);
        return true;
    }

    pending.currentIndex = posted.currentIndex;
    this.renderUserQuestionDrawer();
    this.updateUserQuestionCountdown(pending);
    return false;
};

/** 取消问询并停止当前 Agent 执行（只由「取消并停止」路径调用，AQD-03）。 */
GLaDOSConsole.prototype.dismissUserQuestion = async function (questionId) {
    if (this._userQuestionCancelSent) return false;
    this._userQuestionCancelSent = true;
    this._activeQuestionId = null;
    this.clearUserQuestionCountdown();
    // 先记墓碑并推进世代号：取消本身是异步的，期间到达的轮询结果
    // 会把这张卡重新弹出来，用户会以为"关不掉"。
    this.rememberCancelledQuestion(questionId);
    this._userQuestionEpoch = (this._userQuestionEpoch || 0) + 1;
    var posted = await this.postUserQuestionAnswers(questionId, null);
    if (!posted || !posted.ok) {
        // AQD：404 表示问题已不存在（可能已被其它会话/渠道处理）。
        // 抽屉与状态一并清理，并给出明确反馈，避免抽屉残留可操作却无从取消。
        if (posted && posted.status === 404) {
            this._userQuestionPending = null;
            this._activeQuestionId = null;
            this.hideUserQuestionDrawer();
            this.showToast('该问题已不存在或已被处理', 'info');
            return true;
        }
        // 其它失败（网络/5xx）：保留轮询状态；抽屉保持显示，下一轮继续重试取消，避免 Agent 悬挂。
        this._activeQuestionId = questionId;
        this._userQuestionCancelSent = false;
        return false;
    }
    this._userQuestionPending = null;
    this.hideUserQuestionDrawer();
    return true;
};

/**
 * 问询已过期（客户端倒计时归零）：只切换展示与状态，不做任何取消动作。
 *
 * <p>服务端在超时时刻已自行取消本轮执行并移除问询，因此这里如实显示「已过期」，
 * 并提供两个出口：×/Esc 立即关闭，或等待轮询对账确认服务端已不再等待后自动关闭。</p>
 */
GLaDOSConsole.prototype.markUserQuestionExpired = function () {
    var pending = this._userQuestionPending;
    if (!pending) return;
    if (this._userQuestionExpiredFor === String(pending.id)) return;
    this._userQuestionExpiredFor = String(pending.id);

    var timer = document.querySelector('[data-role="user-question-countdown"]');
    if (timer) {
        timer.textContent = '已过期';
        timer.classList.add('is-expired');
    }
    var errorEl = document.querySelector('#userQuestionDrawer [data-role="user-question-error"]');
    if (errorEl) {
        errorEl.textContent = '问询已超时，本轮等待已结束，面板将自动关闭；也可点击右上角 × 立即关闭。';
        errorEl.classList.add('is-visible');
    }
    var barText = document.querySelector('#userQuestionDrawer [data-role="user-question-bar-text"]');
    if (barText) barText.textContent = '问询已过期';
};

/**
 * 服务端已不再等待该问询（超时移除 / 已在其它位置处理）：如实关闭面板并说明原因。
 *
 * <p>把 id 记入取消集合，防止在途的旧轮询响应把这张卡重新弹出来；调用方保证
 * 此时不再保留抽屉（用户作答成功后的残留响应清理也走这条本地关闭）。</p>
 */
GLaDOSConsole.prototype.closeFinishedUserQuestion = function (reason) {
    var pending = this._userQuestionPending;
    var id = pending ? pending.id : this._activeQuestionId;
    if (id) this.rememberCancelledQuestion(id);
    this._activeQuestionId = null;
    this._userQuestionPending = null;
    this.clearUserQuestionCountdown();
    this.hideUserQuestionDrawer();
    if (reason) this.showToast(reason, 'warning', 6000);
};

/**
 * 过期问询的本地关闭（× / Esc）：服务端超时已自行收尾，无需再发取消请求。
 * 未过期时不允许走这里——"收起不取消"的语义由 collapseUserQuestionDrawer 承担（AQD-03）。
 */
GLaDOSConsole.prototype.dismissExpiredUserQuestion = function () {
    this.closeFinishedUserQuestion(null);
};

/**
 * POST 作答。questionIndex 为数字时提交当前单题；answers 为 null 表示取消问询。
 *
 * @returns {Promise<boolean>} 是否成功提交
 */
GLaDOSConsole.prototype.postUserQuestionAnswers = async function (questionId, answers, questionIndex) {
    this._userQuestionPostInFlight = true;
    try {
        var body = answers === null
            ? { answers: null }
            : Number.isInteger(questionIndex)
                ? { questionIndex: questionIndex, answer: answers }
                : { answers: answers };
        var response = await this.authFetch('/api/agent/questions/' + encodeURIComponent(questionId), {
            method: 'POST',
            headers: { 'Content-Type': 'application/json' },
            body: JSON.stringify(body)
        });
        var data = {};
        try { data = await response.json(); } catch (ignored) {}
        data.ok = response.ok;
        data.status = response.status;
        return data;
    } catch (error) {
        GLaDOSLogger.warn('Failed to submit user question answers:', error);
        return { ok: false };
    } finally {
        this._userQuestionPostInFlight = false;
    }
};

GLaDOSConsole.prototype.clearUserQuestionCountdown = function () {
    if (this._userQuestionCountdownTimer) {
        clearInterval(this._userQuestionCountdownTimer);
        this._userQuestionCountdownTimer = null;
    }
};

GLaDOSConsole.prototype.updateUserQuestionCountdown = function (pending) {
    var timer = document.querySelector('[data-role="user-question-countdown"]');
    if (!timer || !pending.expiresAt) return;
    var remaining = Math.max(0, pending.expiresAt - Date.now());
    var seconds = Math.ceil(remaining / 1000);
    var minutes = Math.floor(seconds / 60);
    timer.textContent = '剩余 ' + minutes + ':' + String(seconds % 60).padStart(2, '0');
};

GLaDOSConsole.prototype.startUserQuestionCountdown = function (pending) {
    this.clearUserQuestionCountdown();
    if (!pending.expiresAt) return;
    var self = this;
    var tick = function () {
        var remaining = pending.expiresAt - Date.now();
        if (remaining <= 0) {
            self.clearUserQuestionCountdown();
            // 超时不伪造成功、也不自动取消：如实切到「已过期」，由 ×/Esc 或轮询对账收尾。
            self.markUserQuestionExpired();
            return;
        }
        self.updateUserQuestionCountdown(pending);
    };
    tick();
    this._userQuestionCountdownTimer = setInterval(tick, 1000);
};

/**
 * Keep scroll navigation available while the user is navigating, then let it fade away.
 */
GLaDOSConsole.prototype.revealChatScrollControls = function () {
        const topButton = document.getElementById('scrollToTopBtn');
        const bottomButton = document.getElementById('scrollToBottomBtn');
        if (!topButton || !bottomButton) return;

        topButton.classList.add('scroll-nav-active');
        bottomButton.classList.add('scroll-nav-active');
        clearTimeout(this._chatScrollControlsHideTimer);
        this._chatScrollControlsHideTimer = setTimeout(() => {
            topButton.classList.remove('scroll-nav-active');
            bottomButton.classList.remove('scroll-nav-active');
        }, 1500);
};

/**
 * The native scrollbar cannot animate consistently, so light mode uses a tiny synced thumb.
 */
GLaDOSConsole.prototype.revealChatTurnOutlineScrollbar = function () {
        if (document.body.classList.contains('dark-theme') ||
            document.body.classList.contains('low-power')) return;

        const outline = document.getElementById('chatTurnOutline');
        const indicator = document.getElementById('chatTurnOutlineScrollIndicator');
        if (!outline || !indicator || outline.hidden || outline.scrollHeight <= outline.clientHeight) return;

        const trackHeight = Math.max(0, outline.clientHeight - 16);
        const thumbHeight = Math.max(28, Math.round(trackHeight * outline.clientHeight / outline.scrollHeight));
        const maxOffset = Math.max(0, trackHeight - thumbHeight);
        const maxScroll = Math.max(1, outline.scrollHeight - outline.clientHeight);
        const offset = Math.round(maxOffset * outline.scrollTop / maxScroll);

        indicator.style.height = thumbHeight + 'px';
        indicator.style.setProperty('--outline-scroll-thumb-y', offset + 'px');
        indicator.classList.add('visible');
        clearTimeout(this._chatTurnOutlineScrollbarHideTimer);
        this._chatTurnOutlineScrollbarHideTimer = setTimeout(() => {
            indicator.classList.remove('visible');
        }, 900);
};

/**
 * Give every user message a stable, session-local target for the conversation outline.
 */
GLaDOSConsole.prototype.registerChatTurn = function (messageEl, content, images) {
        if (!messageEl || messageEl.dataset.chatTurnId) return;

        this._chatTurnSequence = (this._chatTurnSequence || 0) + 1;
        const turnId = 'chat-turn-' + this._chatTurnSequence;
        const text = String(content || '').replace(/\s+/g, ' ').trim();
        const fallback = images && images.length ? '附件' : '空消息';

        messageEl.id = turnId;
        messageEl.dataset.chatTurnId = turnId;
        messageEl.dataset.chatTurnSummary = text || fallback;
};

/**
 * Rebuild the clickable round list from user messages. Assistant output belongs to its preceding question.
 */
GLaDOSConsole.prototype.updateChatTurnOutline = function () {
        const outline = document.getElementById('chatTurnOutline');
        const items = document.getElementById('chatTurnOutlineItems');
        const messagesDiv = document.getElementById('chatMessages');
        if (!outline || !items || !messagesDiv) return;

        const turns = Array.from(messagesDiv.querySelectorAll('.message.user[data-chat-turn-id]'));
        outline.hidden = turns.length === 0;
        items.innerHTML = '';

        turns.forEach((turn, index) => {
            const button = document.createElement('button');
            button.type = 'button';
            button.className = 'chat-turn-outline-item';
            button.dataset.chatTurnTarget = turn.dataset.chatTurnId;
            button.title = turn.dataset.chatTurnSummary;

            const number = document.createElement('span');
            number.className = 'chat-turn-outline-number';
            number.textContent = '第 ' + (index + 1) + ' 轮';

            const summary = document.createElement('span');
            summary.className = 'chat-turn-outline-summary';
            summary.textContent = turn.dataset.chatTurnSummary;

            button.append(number, summary);
            items.appendChild(button);
        });
        this.updateActiveChatTurn();
        this.revealChatTurnOutlineScrollbar();
};

GLaDOSConsole.prototype.updateActiveChatTurn = function () {
        const messagesDiv = document.getElementById('chatMessages');
        const items = document.getElementById('chatTurnOutlineItems');
        if (!messagesDiv || !items) return;

        const turns = Array.from(messagesDiv.querySelectorAll('.message.user[data-chat-turn-id]'));
        if (turns.length === 0) return;

        const readingLine = messagesDiv.getBoundingClientRect().top + 52;
        let activeTurn = turns[0];
        for (const turn of turns) {
            if (turn.getBoundingClientRect().top <= readingLine) activeTurn = turn;
            else break;
        }

        items.querySelectorAll('.chat-turn-outline-item').forEach(item => {
            item.classList.toggle('active', item.dataset.chatTurnTarget === activeTurn.dataset.chatTurnId);
        });
};

GLaDOSConsole.prototype.jumpToChatTurn = function (turnId) {
        const messagesDiv = document.getElementById('chatMessages');
        const target = document.getElementById(turnId);
        if (!messagesDiv || !target) return;

        messagesDiv.scrollTo({
            top: Math.max(0, target.offsetTop - 16),
            behavior: this.getChatScrollBehavior()
        });
        target.classList.remove('chat-turn-focus');
        void target.offsetWidth;
        target.classList.add('chat-turn-focus');
        this.updateActiveChatTurn();
};

GLaDOSConsole.prototype.getChatScrollBehavior = function () {
        return document.body.classList.contains('low-power') ? 'auto' : 'smooth';
};

    /**
     * 获取欢迎界面 HTML
     */
GLaDOSConsole.prototype.getWelcomeHtml = function () {
        return `
            <div class="chat-welcome">
                <div class="welcome-icon">💻</div>
                <h2>你好，今天我能帮你什么？</h2>
                <p id="chatWelcomeDescription">我是一个有用的助手，可以回答你的问题。</p>
                <div class="chat-setup-status" id="chatSetupStatus" role="status" aria-live="polite">
                    <span class="chat-setup-status-dot" aria-hidden="true"></span>
                    <span>正在检查模型配置…</span>
                </div>
                <div class="quick-prompts">
                    <div class="quick-prompt" data-prompt="你有哪些可用能力？">
                        <span class="prompt-icon">✦</span>
                        <span class="prompt-text">你有哪些可用能力？</span>
                        <span class="prompt-arrow">→</span>
                    </div>
                    <div class="quick-prompt" data-prompt="总结这段文字：">
                        <span class="prompt-icon">✦</span>
                        <span class="prompt-text">总结这段文字：</span>
                        <span class="prompt-arrow">→</span>
                    </div>
                </div>
            </div>
        `;
};

    /**
     * 绑定快捷提示语点击事件
     */
GLaDOSConsole.prototype.bindQuickPrompts = function () {
        document.querySelectorAll('.quick-prompt').forEach(prompt => {
            const fillPrompt = () => {
                const text = prompt.dataset.prompt;
                const input = document.getElementById('chatInput');
                if (!input) return;
                input.value = text;
                input.focus();
                input.dispatchEvent(new Event('input', { bubbles: true }));
            };
            prompt.setAttribute('role', 'button');
            prompt.setAttribute('tabindex', '0');
            prompt.addEventListener('click', fillPrompt);
            prompt.addEventListener('keydown', (event) => {
                if (event.key === 'Enter' || event.key === ' ') {
                    event.preventDefault();
                    fillPrompt();
                }
            });
        });
};

    /**
     * 新建聊天会话：生成新 sessionId，通知后端持久化，再更新 UI。
     * 确保刷新页面后新会话仍出现在历史列表中。
     */
GLaDOSConsole.prototype.createNewChatSession = async function () {
        this.exitChatMessageSelectionMode?.();
        // PPO-06：新会话同样让在途/待确认的优化失效，避免旧结果落到空会话。
        this.invalidatePromptOptimize();
        const newSessionId = 'web:' + Date.now();
        try {
            await this.authFetch('/api/sessions', {
                method: 'POST',
                headers: { 'Content-Type': 'application/json' },
                body: JSON.stringify({ sessionKey: newSessionId })
            });
        } catch (error) {
            GLaDOSLogger.error('Failed to create session on server:', error);
        }
        this.botChannelContext = null;
        this.syncBotChannelHistoryPolling();
        this.chatSessionId = newSessionId;
        localStorage.setItem('glados_chat_session', this.chatSessionId);
        if (!this.isCurrentSessionTaskRunning()) this.resetChatSendButton();
        document.getElementById('chatMessages').innerHTML = this.getWelcomeHtml();
        this._chatTurnSequence = 0;
        this.updateChatTurnOutline();
        this.bindQuickPrompts();
        this.loadChatSessions();
        this.clearPendingImages();
        // 新会话从"普通助手"身份开始（服务端 metadata 无绑定）
        this.loadChatRoleControls();
        // 新会话的图像模型选择回到自动选型（与文本模型同一套按会话恢复语义）
        this.restoreChatImageModeSelection();
        this.renderChatImageModeControls();
};

    /**
     * 处理文件选择
     */
GLaDOSConsole.prototype.handleImageSelect = function (e) {
        const files = e.target.files;
        if (files) {
            this.processFiles(Array.from(files));
        }
        e.target.value = '';  // 清空输入，允许重复选择同一文件
};

    /**
     * 处理图片拖拽
     */
GLaDOSConsole.prototype.handleImageDrop = function (e) {
        const files = e.dataTransfer.files;
        if (files) {
            const validFiles = Array.from(files).filter(f => this.isSupportedAttachment(f));
            this.processFiles(validFiles);
        }
};

    /**
     * 处理图片粘贴
     */
GLaDOSConsole.prototype.handleImagePaste = function (e) {
        const items = e.clipboardData?.items;
        if (!items) return;

        const imageFiles = [];
        for (const item of items) {
            if (item.type.startsWith('image/')) {
                const file = item.getAsFile();
                if (file) imageFiles.push(file);
            }
        }
        if (imageFiles.length > 0) {
            e.preventDefault();
            this.processFiles(imageFiles);
        }
};

    /**
     * 处理文件，转换为 Base64 并添加到待上传列表。
     * 图片会进行压缩，文档文件直接读取。
     */
GLaDOSConsole.prototype.processFiles = async function (files) {
        for (const file of files) {
            if (!this.isSupportedAttachment(file)) {
                this.showToast(`不支持的附件类型：${file.name}`, 'warning');
                continue;
            }
            if (file.size > 10 * 1024 * 1024) {
                this.showToast(`文件 ${file.name} 超过 10MB 限制`, 'warning');
                continue;
            }
            // 生图模式的参考图必须是图像数据（FR-11.2）：文档不会被静默当成参考图丢弃。
            if (this.chatMode() === 'image' && !(file.type && file.type.startsWith('image/'))) {
                this.showToast(`生图模式的参考图只能是图片：${file.name} 已跳过`, 'warning');
                continue;
            }

            try {
                let base64;
                // 判断是否为图片文件
                if (file.type && file.type.startsWith('image/')) {
                    base64 = await this.compressImage(file);
                } else {
                    // 文档文件直接读取为 Base64
                    base64 = await this.readFileAsBase64(file);
                }
                
                this.pendingFiles.push({
                    data: base64,
                    name: file.name,
                    type: file.type || this.getFileTypeFromName(file.name)
                });
            } catch (err) {
                GLaDOSLogger.error('Failed to read file:', err);
            }
        }
        this.updateFilePreview();
};

    /**
     * 根据文件名获取 MIME 类型
     */
GLaDOSConsole.prototype.getFileTypeFromName = function (filename) {
        const ext = filename.toLowerCase().split('.').pop();
        const mimeTypes = {
            'txt': 'text/plain',
            'md': 'text/markdown',
            'markdown': 'text/markdown',
            'json': 'application/json',
            'doc': 'application/msword',
            'docx': 'application/vnd.openxmlformats-officedocument.wordprocessingml.document',
            'xls': 'application/vnd.ms-excel',
            'xlsx': 'application/vnd.openxmlformats-officedocument.spreadsheetml.sheet',
            'ppt': 'application/vnd.ms-powerpoint',
            'pptx': 'application/vnd.openxmlformats-officedocument.presentationml.presentation',
            'pdf': 'application/pdf'
        };
        return mimeTypes[ext] || 'application/octet-stream';
};

    /**
     * 将文件读取为 Base64
     */
GLaDOSConsole.prototype.readFileAsBase64 = function (file) {
        return new Promise((resolve, reject) => {
            const reader = new FileReader();
            reader.onload = () => resolve(reader.result);
            reader.onerror = reject;
            reader.readAsDataURL(file);
        });
};

    /**
     * 使用 Canvas 压缩图片，将长边限制在 maxSidePx 以内并以 JPEG 格式输出。
     * 对于本身较小的图片（压缩后反而更大），回退到原始 Base64。
     *
     * @param {File} file - 图片文件
     * @param {number} maxSidePx - 长边最大像素，默认 1024
     * @param {number} quality - JPEG 压缩质量 0~1，默认 0.82
     * @returns {Promise<string>} Base64 Data URI
     */
GLaDOSConsole.prototype.compressImage = function (file, maxSidePx = 1024, quality = 0.82) {
        return new Promise((resolve, reject) => {
            const originalUrl = URL.createObjectURL(file);
            const img = new Image();

            img.onload = () => {
                URL.revokeObjectURL(originalUrl);

                let { width, height } = img;
                if (width > maxSidePx || height > maxSidePx) {
                    if (width >= height) {
                        height = Math.round(height * maxSidePx / width);
                        width = maxSidePx;
                    } else {
                        width = Math.round(width * maxSidePx / height);
                        height = maxSidePx;
                    }
                }

                const canvas = document.createElement('canvas');
                canvas.width = width;
                canvas.height = height;
                canvas.getContext('2d').drawImage(img, 0, 0, width, height);

                const compressedDataUrl = canvas.toDataURL('image/jpeg', quality);

                // 若压缩后反而更大（如原图已是小 PNG），回退到原始编码
                const reader = new FileReader();
                reader.onload = () => {
                    const originalDataUrl = reader.result;
                    resolve(compressedDataUrl.length <= originalDataUrl.length
                        ? compressedDataUrl
                        : originalDataUrl);
                };
                reader.onerror = reject;
                reader.readAsDataURL(file);
            };

            img.onerror = () => {
                URL.revokeObjectURL(originalUrl);
                reject(new Error('Failed to load image'));
            };

            img.src = originalUrl;
        });
};

    /**
     * 更新文件预览区域
     */
GLaDOSConsole.prototype.updateFilePreview = function () {
        const previewDiv = document.getElementById('chatImagePreview');
        if (this.pendingFiles.length === 0) {
            previewDiv.style.display = 'none';
            previewDiv.innerHTML = '';
            this.updateSendButtonMode();
            this.renderChatImageModeControls();
            return;
        }

        previewDiv.style.display = 'flex';
        previewDiv.innerHTML = this.pendingFiles.map((file, idx) => {
            // 判断是否为图片
            if (file.type.startsWith('image/')) {
                return `
                    <div class="preview-item">
                        <img src="${file.data}" alt="Preview">
                        <button class="preview-remove" ${this.actionAttributes('removePendingFile', [idx])}>×</button>
                    </div>
                `;
            } else {
                // 文档文件显示图标
                const icon = this.getFileIcon(file.name);
                return `
                    <div class="preview-item preview-document">
                        <div class="document-icon">${icon}</div>
                        <div class="document-name">${file.name}</div>
                        <button class="preview-remove" ${this.actionAttributes('removePendingFile', [idx])}>×</button>
                    </div>
                `;
            }
        }).join('');
        this.updateSendButtonMode();
        // 参考图数量决定遮罩编辑是否可用（恰好一张）与修图提示文案，附件变化必须重算。
        this.renderChatImageModeControls();
};

GLaDOSConsole.prototype.updateSendButtonMode = function () {
        const sendBtn = document.getElementById('sendBtn');
        const input = document.getElementById('chatInput');
        const taskStatus = document.getElementById('chatTaskStatus');
        if (!sendBtn) return;
        const running = this.isCurrentSessionTaskRunning();
        const hasPayload = Boolean((input && input.value.trim()) || this.pendingFiles.length > 0);
        const stopRequestInFlight = Boolean(this._stopRequestInFlight);
        const imageMode = this.chatMode() === 'image';
        const videoMode = this.chatMode() === 'video';
        const imageInFlight = imageMode && Boolean(this._imageModeInFlight);
        const videoInFlight = videoMode && Boolean(this._videoModeInFlight);
        // 只有属于当前会话的优化才阻塞发送：无关会话不应被别的会话的优化卡住。
        const optimizeBlocked = this.promptOptimizeBlocksCurrentSession();
        const stopMode = running && !hasPayload;
        const queueMode = running && hasPayload;
        const buttonMode = stopMode || stopRequestInFlight ? 'stop' : 'send';
        const buttonLabel = stopRequestInFlight
            ? '正在请求停止当前任务'
            : stopMode
                ? '停止当前任务'
                : queueMode
                    ? '加入待发送队列'
                    // §8.4.3：发送按钮原位不动，无障碍名称随模式与操作变化
                    : imageMode
                        ? (this.chatImageOperation() === 'edit' ? '提交修图' : '生成图片')
                        : videoMode
                            ? '生成视频'
                            : '发送消息';
        this.setChatSendButtonIcon(sendBtn, buttonMode);
        sendBtn.classList.toggle('queue-ready', queueMode);
        sendBtn.classList.toggle('stop-mode', stopMode || stopRequestInFlight);
        // 生图/视频请求提交期间禁用按钮：没有"停止生图"的中间态可承诺，重复点击会重复计费。
        // 优化「进行中/对比未决」时同样禁用发送（PPO-05）：中间态不得被当作最终内容发送。
        sendBtn.disabled = stopRequestInFlight || imageInFlight || videoInFlight || optimizeBlocked
            || (!running && !hasPayload) || (imageMode && !hasPayload) || (videoMode && !hasPayload);
        // Enter 提示不再常驻工具栏，改由发送按钮的 title 承担快捷键说明；
        // 停止/排队态下按钮语义已经变了，再挂发送快捷键会误导，因此只在发送态附加。
        sendBtn.title = imageInFlight
            ? '正在生成图片…'
            : videoInFlight
                ? '正在生成视频…'
                : optimizeBlocked
                    ? '请先确认或取消 AI 优化'
                    : buttonMode === 'send'
                        ? buttonLabel + '（Enter 发送，Shift+Enter 换行）'
                        : buttonLabel;
        sendBtn.setAttribute('aria-label', imageInFlight ? '正在生成图片'
            : (videoInFlight ? '正在生成视频'
                : (optimizeBlocked ? '请先确认或取消 AI 优化' : buttonLabel)));
        sendBtn.setAttribute('aria-busy', String(stopRequestInFlight || imageInFlight || videoInFlight || optimizeBlocked));
        if (taskStatus && running) {
            taskStatus.hidden = false;
            taskStatus.textContent = stopRequestInFlight
                ? '正在请求停止当前任务。'
                : hasPayload
                    ? '正在生成回复。当前输入将加入待发送队列。'
                    : '正在生成回复。';
        } else if (taskStatus && !running) {
            taskStatus.hidden = true;
            taskStatus.textContent = '';
        }
        this.updatePromptOptimizeButton();
};

GLaDOSConsole.prototype.setChatSendButtonIcon = function (sendBtn, mode) {
        if (!sendBtn || sendBtn.dataset.chatButtonMode === mode) return;
        sendBtn.dataset.chatButtonMode = mode;
        sendBtn.innerHTML = mode === 'stop'
            ? '<svg aria-hidden="true" width="16" height="16" viewBox="0 0 24 24" fill="currentColor"><rect x="6" y="6" width="12" height="12" rx="2"></rect></svg>'
            : '<svg aria-hidden="true" width="20" height="20" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round"><line x1="22" y1="2" x2="11" y2="13"></line><polygon points="22 2 15 22 11 13 2 9 22 2"></polygon></svg>';
};

GLaDOSConsole.prototype.isCurrentSessionTaskRunning = function () {
        return Boolean(this.currentAbortController
            && this.activeChatSessionId === this.chatSessionId);
};

GLaDOSConsole.prototype.resetChatSendButton = function () {
        const sendBtn = document.getElementById('sendBtn');
        if (!sendBtn) return;
        this._chatSendButtonQueueReady = null;
        sendBtn.classList.remove('loading');
        sendBtn.classList.remove('queue-ready');
        this.updateSendButtonMode();
};

    /**
     * 根据文件名获取文件图标
     */
GLaDOSConsole.prototype.getFileIcon = function (filename) {
        const ext = filename.toLowerCase().split('.').pop();
        const icons = {
            'txt': '📄',
            'json': '📋',
            'doc': '📝',
            'docx': '📝',
            'xls': '📊',
            'xlsx': '📊',
            'ppt': '📽️',
            'pptx': '📽️',
            'pdf': '📕'
        };
        return icons[ext] || '📎';
};

    /**
     * 移除待上传的文件
     */
GLaDOSConsole.prototype.removePendingFile = function (index) {
        this.pendingFiles.splice(index, 1);
        this.updateFilePreview();
};

    /**
     * 清空待上传文件
     */
GLaDOSConsole.prototype.clearPendingImages = function () {
        this.pendingFiles = [];
        this.updateFilePreview();
};

    /**
     * 将"单次 LLM 调用"的 TokenUsage 聚合到"本轮累计"形态（纯函数，无 DOM 依赖）。
     *
     * 历史回放时同一轮 ReAct 回答会拆成多条连续 assistant 消息，每条携带一次单次 usage；
     * 合并为单个气泡时必须恢复整轮累计结构，与实时 `_currentTurnTokens` 保持一致：
     *
     * - 累计字段（cumulative* / llmCallCount）随每条有效 usage 累加；
     * - requestPromptTokens / modelContextWindow / contextSource 始终以最近一次有效 usage 覆盖，不得累加；
     * - `nextUsage` 为 null（该 assistant 片段无 Token 统计）时不增加调用次数，也不清空已有累计。
     *
     * @param {Object|null} turnUsage 已聚合的累计形态（可为 null 表示首条）
     * @param {Object|null} nextUsage 单次调用形态 { promptTokens, completionTokens, totalTokens, requestPromptTokens, modelContextWindow, contextSource }
     * @returns {Object|null} 累计形态；nextUsage 为 null 时原样返回 turnUsage
     */
GLaDOSConsole.prototype.mergeTokenUsage = function (turnUsage, nextUsage) {
        if (!nextUsage) return turnUsage;

        const nextPrompt = nextUsage.promptTokens || 0;
        const nextCompletion = nextUsage.completionTokens || 0;
        const nextTotal = nextUsage.totalTokens || 0;
        const nextRequest = nextUsage.requestPromptTokens !== undefined
            ? nextUsage.requestPromptTokens : nextPrompt;

        if (!turnUsage) {
            return {
                cumulativePromptTokens: nextPrompt,
                cumulativeCompletionTokens: nextCompletion,
                cumulativeTotalTokens: nextTotal,
                llmCallCount: 1,
                requestPromptTokens: nextRequest,
                modelContextWindow: nextUsage.modelContextWindow || 0,
                contextSource: nextUsage.contextSource || 'unknown',
                contextWindowSource: nextUsage.contextWindowSource || 'fallback'
            };
        }

        return {
            cumulativePromptTokens: (turnUsage.cumulativePromptTokens || 0) + nextPrompt,
            cumulativeCompletionTokens: (turnUsage.cumulativeCompletionTokens || 0) + nextCompletion,
            cumulativeTotalTokens: (turnUsage.cumulativeTotalTokens || 0) + nextTotal,
            llmCallCount: (turnUsage.llmCallCount || 0) + 1,
            // 以下四项始终覆盖为最近一次请求的值，不得累加。
            requestPromptTokens: nextRequest,
            modelContextWindow: nextUsage.modelContextWindow > 0
                ? nextUsage.modelContextWindow
                : (turnUsage.modelContextWindow || 0),
            contextSource: nextUsage.contextSource || 'unknown',
            contextWindowSource: nextUsage.contextWindowSource || turnUsage.contextWindowSource || 'fallback'
        };
    };

    /**
     * 回退用：拉取环境激活模型的上下文窗口并缓存。
     *
     * <p>正常路径下「当前请求上下文：Z / Window」的分母直接用事件/消息里记录的
     * {@code modelContextWindow}——后端按本轮实际模型解析，聊天框模型覆盖也会体现在
     * 这里（与 N-08 思考档位跟随本轮模型同一思路）。本缓存只在旧会话数据没有记录
     * 窗口、且模型列表也解析不出本轮生效模型时兜底。失败或取不到值时置 0。</p>
     */
GLaDOSConsole.prototype.refreshActiveModelContextWindow = async function () {
        try {
            const response = await this.authFetch('/api/config/model', {
                cache: 'no-store',
                suppressNetworkError: true
            });
            if (!response.ok) return;
            const data = await response.json();
            this._activeModelContextWindow = (data.contextWindow > 0) ? data.contextWindow : 0;
            this._activeModelContextWindowSource = data.contextWindowSource || 'fallback';
        } catch (error) {
            GLaDOSLogger.warn('Failed to load active model context window:', error);
            this._activeModelContextWindow = 0;
            this._activeModelContextWindowSource = 'fallback';
        }
    };

    /**
     * 解析"本轮生效模型"的上下文窗口，供 Token 信息分母在旧数据缺窗口时回退。
     *
     * <p>与 {@link #effectiveChatModel} 同一思路：聊天框本轮覆盖优先，其次环境默认模型；
     * 窗口取模型列表里的 maxContextSize，列表未加载或模型已下架时退回环境激活模型缓存
     * （{@link #refreshActiveModelContextWindow}）。都取不到时返回 0，由调用方显示
     * "暂无 Provider 统计"。</p>
     *
     * @returns {number} 上下文窗口 Token 数；解析不到时为 0
     */
GLaDOSConsole.prototype.resolveChatModelContextWindow = function () {
        const model = this.effectiveChatModel();
        if (model) {
            const entry = (this._chatModelCatalog || []).find((item) => item && item.name === model);
            const configured = entry ? Number(entry.maxContextSize) : 0;
            if (configured > 0) return configured;
        }
        return (this._activeModelContextWindow > 0) ? this._activeModelContextWindow : 0;
    };

/**
 * 把后端的结构化失败类别翻译成用户能看懂的中文原因（需求 §11.1）。
 *
 * <p>未知类别如实显示原始标识，不猜一个更好听的解释——用户需要的是可核对的信息。</p>
 */
GLaDOSConsole.prototype.describeStreamFailure = function (kind) {
    const key = String(kind || '').toUpperCase();
    const labels = {
        UPSTREAM_TRANSIENT: '上游服务暂时不可用',
        UPSTREAM_ERROR: '上游返回错误',
        INVALID_TOOL_CALLS: '工具调用格式不完整，正在重新生成',
        UPSTREAM_UNAVAILABLE: '上游服务不可达',
        NETWORK: '网络连接中断',
        NETWORK_ERROR: '网络连接中断',
        TIMEOUT: '等待响应超时',
        IDLE_TIMEOUT: '长时间没有收到新数据',
        RATE_LIMITED: '上游限流',
        RATE_LIMIT: '上游限流',
        TRANSPORT_FALLBACK: '传输协议回退重试',
        AUTH: '上游鉴权失败'
    };
    if (labels[key]) return labels[key];
    return key ? '失败类别 ' + key : '未知原因';
};

/** 中断原因类别 → 可读说明（需求 §11.3）。 */
GLaDOSConsole.prototype.describeStreamInterruptReason = function (reason) {
    const key = String(reason || '').toUpperCase();
    const labels = {
        INCOMPLETE: '连接提前关闭，回答可能不完整',
        IDLE_TIMEOUT: '长时间没有收到新数据',
        UPSTREAM_ERROR: '上游返回错误',
        INVALID_TOOL_CALLS: '模型返回的工具调用不完整，本批工具未执行',
        CANCELLED: '用户主动中断',
        TOOL_AMBIGUOUS: '工具调用状态不确定'
    };
    return labels[key] || (key ? '中断原因：' + key : '连接已中断');
};

/**
 * 构建"正在重连 x/y…"轻量状态条（需求 §11.1）。
 *
 * <p>主流程只保留一行状态，避免重试把回答区刷屏；重试次数、等待时长与
 * "可能重复计费"的提示收进可展开详情，需要时再核对。</p>
 */
GLaDOSConsole.prototype.buildStreamRetryNotice = function (event) {
    const source = event || {};
    const attempt = Number(source.attempt) || 0;
    const maxRetries = Number(source.maxRetries) || 0;
    const delayMs = Number(source.delayMs) || 0;
    const reasonText = this.describeStreamFailure(source.failureKind || source.reason);
    const toolRecovery = String(source.failureKind || '').toUpperCase() === 'INVALID_TOOL_CALLS';

    const notice = document.createElement('div');
    notice.className = 'stream-retry-notice';
    notice.dataset.streamRetryActive = 'true';
    notice.dataset.attempt = String(attempt);
    notice.dataset.maxRetries = String(maxRetries);
    notice.dataset.toolRecovery = String(toolRecovery);
    notice.setAttribute('role', 'status');
    notice.setAttribute('aria-live', 'polite');
    notice.innerHTML =
        '<span class="stream-retry-spinner tool-call-spinner" aria-hidden="true"></span>'
        + '<span class="stream-retry-text">' + (toolRecovery ? '正在恢复工具调用 ' : '正在重连 ') + attempt + '/' + maxRetries + '…</span>'
        + '<details class="stream-retry-details">'
        + '<summary>详情</summary>'
        + '<div class="stream-retry-detail-body">'
        + '<div>本次是第 ' + attempt + ' 次重试，最多重试 ' + maxRetries + ' 次。</div>'
        + '<div>等待 ' + delayMs + ' 毫秒后重试，原因：' + this.escapeHtml(reasonText) + '。</div>'
        + '<div class="stream-retry-billing">每次重试都是向上游重新发起的一次请求，可能产生重复计费。</div>'
        + '</div></details>';
    return notice;
};

/**
 * 把重试状态条标记为已恢复：保留一行结论，但不再显示"正在重试"的进行中状态。
 * 只有成功尝试的正文会被渲染（后端保证失败尝试的内容不推送）。
 */
GLaDOSConsole.prototype.markStreamRetryRecovered = function (notice) {
    if (!notice || !notice.isConnected) return;
    notice.dataset.streamRetryActive = 'false';
    notice.classList.add('is-recovered');
    const spinner = notice.querySelector('.stream-retry-spinner');
    if (spinner) spinner.remove();
    const text = notice.querySelector('.stream-retry-text');
    if (text) text.textContent = notice.dataset.toolRecovery === 'true'
        ? '工具调用已恢复（第 ' + (notice.dataset.attempt || '1') + ' 次恢复成功）'
        : '连接已恢复（第 ' + (notice.dataset.attempt || '1') + ' 次重连成功）';
};

GLaDOSConsole.prototype.markStreamRetryFailed = function (notice) {
    if (!notice || notice.classList.contains('is-recovered')) return;
    notice.dataset.streamRetryActive = 'false';
    notice.classList.remove('is-recovered'); notice.classList.add('is-failed');
    notice.querySelector('.stream-retry-spinner')?.remove();
    const text = notice.querySelector('.stream-retry-text');
    if (text) text.textContent = notice.dataset.toolRecovery === 'true'
        ? '已尝试自动恢复工具调用 ' + notice.dataset.attempt + '/' + notice.dataset.maxRetries + ' 次，仍未成功'
        : '已自动重连 ' + notice.dataset.attempt + '/' + notice.dataset.maxRetries + ' 次，仍无法连接';
    if (!notice.querySelector('.stream-retry-actions')) {
        const actions = document.createElement('div'); actions.className = 'stream-retry-actions';
        const retry = document.createElement('button'); retry.type = 'button'; retry.className = 'message-retry-btn'; retry.textContent = '重试本轮';
        retry.onclick = () => this.retryFailedTurn(retry);
        const edit = document.createElement('button'); edit.type = 'button'; edit.className = 'message-copy-btn'; edit.textContent = '编辑后重发';
        edit.onclick = () => this.editLastUserMessage();
        actions.append(retry, edit); notice.appendChild(actions);
    }
};

/**
 * 构建流式中断卡（需求 §11.3/§11.4）。
 *
 * <p>语义区分：继续生成 = 接着已输出内容往下写；重新开始 = 重发原请求。
 * 工具调用状态不确定时禁用继续，避免把"可能已执行"的操作再执行一次。</p>
 *
 * @param {object} options continuable/toolAmbiguous/reason/messageId/contentHash/emittedTextLength
 */
GLaDOSConsole.prototype.buildStreamInterruptedCard = function (options) {
    const opts = options || {};
    const toolAmbiguous = opts.toolAmbiguous === true;
    const continuable = opts.continuable === true && !toolAmbiguous;

    const card = document.createElement('div');
    card.className = 'stream-interrupted-card' + (toolAmbiguous ? ' is-tool-ambiguous' : '');
    card.setAttribute('role', 'status');
    card.setAttribute('aria-live', 'polite');
    card.dataset.partialMessageId = opts.messageId || '';
    card.dataset.contentHash = opts.contentHash || '';
    card.dataset.streamInterruptReason = opts.reason || '';
    card.dataset.continuable = continuable ? 'true' : 'false';
    card.dataset.toolAmbiguous = toolAmbiguous ? 'true' : 'false';

    const emitted = Number(opts.emittedTextLength);
    const lengthNote = Number.isFinite(emitted) && emitted > 0
        ? '已保留已生成的 ' + emitted + ' 个字符，未收到完整结束信号。'
        : '已保留已生成的内容，未收到完整结束信号。';

    let html = '<div class="stream-interrupted-header">'
        + '<span class="stream-interrupted-icon" aria-hidden="true">⚠</span>'
        + '<span class="stream-interrupted-title">' + (toolAmbiguous ? '工具执行状态未知，已停止自动重试' : opts.continuable === false ? '本轮生成失败' : '流式响应中断') + '</span>'
        + '<span class="stream-interrupted-reason">' + this.escapeHtml(this.describeStreamInterruptReason(opts.reason)) + '</span>'
        + '</div>'
        + '<p class="stream-interrupted-detail">' + this.escapeHtml(lengthNote) + '</p>';

    if (toolAmbiguous) {
        html += '<p class="stream-interrupted-warning" role="alert">'
            + '工具调用过程中连接中断。为避免重复执行操作，系统没有自动重试。请检查工具执行状态后再决定是否继续。'
            + '</p>';
    } else if (!continuable) {
        html += '<p class="stream-interrupted-detail">本轮尚未生成可续写的正文，可以重试本轮，或编辑原问题后重新发送。</p>';
    }

    html += '<div class="stream-interrupted-actions">'
        + '<button type="button" class="message-copy-btn stream-continue-btn" data-app-action="continue-partial-stream"'
        + (continuable ? '' : ' disabled aria-disabled="true" title="本次中断不可继续生成"') + '>↩ 继续生成</button>'
        + (toolAmbiguous ? '<button type="button" class="message-retry-btn stream-restart-btn" data-app-action="restart-partial-stream">重新开始（核对工具后）</button>'
            : '<button type="button" class="message-retry-btn stream-restart-btn" data-app-action="retryTask">重试本轮</button>')
        + '<button type="button" class="message-copy-btn" data-app-action="edit-last-user-message">编辑后重发</button>'
        + '</div>'
        + '<p class="stream-interrupted-status" role="status" aria-live="polite"></p>';

    card.innerHTML = html;
    return card;
};

/**
 * 在指定气泡里渲染（或就地替换）中断卡，保证同一条消息只有一张卡。
 *
 * @returns {HTMLElement|null} 新插入的卡片元素
 */
GLaDOSConsole.prototype.appendStreamInterruptedCard = function (bubbleEl, options) {
    if (!bubbleEl) return null;
    const existing = bubbleEl.querySelector('.stream-interrupted-card');
    const card = this.buildStreamInterruptedCard(options);
    if (existing) existing.replaceWith(card);
    else bubbleEl.appendChild(card);
    return card;
};

/**
 * 把 400/403/409/503 的继续生成失败翻译成可操作的中文提示（需求 §7.5）。
 * 409 直接展示后端 message——它通常已经说明了"为什么现在不能继续"。
 */
GLaDOSConsole.prototype.describeContinueFailure = function (status, detail) {
    const message = String(detail || '').trim();
    switch (Number(status)) {
        case 400:
            return '无法继续生成：' + (message || '这条部分回复已失效，请重新开始');
        case 403:
            return '没有权限继续生成这条回复：' + (message || '请确认账号权限后重试');
        case 409:
            return message || '当前状态不允许继续生成，请刷新会话后重试';
        case 503:
            return '服务繁忙（并发上限）：' + (message || '请稍后重试，或先停止其他生成任务');
        default:
            return message || ('继续生成失败（HTTP ' + status + '）');
    }
};

/**
 * 回查会话历史，取出最近一条"部分中断/工具不确定"助手消息的 messageId。
 *
 * <p>实时 SSE 的 STREAM_INTERRUPTED 不带 messageId（后端只回 contentHash），
 * 而 /api/chat/continue 必须带 partialMessageId；历史接口（需求 §10.5）带该字段，
 * 所以这里用它补齐。取不到时返回空串，由调用方给出可操作提示。</p>
 */
GLaDOSConsole.prototype.resolvePartialMessageId = async function (sessionId) {
    return (await this.resolvePartialMessage(sessionId)).messageId;
};

/** 回查历史取回部分消息的 messageId 与内容哈希（继续请求校验一致性，需求 §9.2 方案 C）。 */
GLaDOSConsole.prototype.resolvePartialMessage = async function (sessionId) {
    try {
        const response = await this.authFetch(`/api/sessions/${encodeURIComponent(sessionId)}`, {
            cache: 'no-store'
        });
        if (!response.ok) return { messageId: '', contentHash: '' };
        const messages = await response.json();
        if (!Array.isArray(messages)) return { messageId: '', contentHash: '' };
        for (let index = messages.length - 1; index >= 0; index -= 1) {
            const message = messages[index];
            if (!message || message.role !== 'assistant' || !message.messageId) continue;
            if (message.streamStatus === 'partial_interrupted' || message.streamStatus === 'tool_ambiguous') {
                return { messageId: String(message.messageId),
                    contentHash: String(message.streamContentHash || '') };
            }
        }
        return { messageId: '', contentHash: '' };
    } catch (error) {
        GLaDOSLogger.warn('Failed to resolve partial message:', error);
        return { messageId: '', contentHash: '' };
    }
};

/**
 * 点击「继续生成」：对同一条部分回复发起 POST /api/chat/continue，
 * 把续写内容追加到同一个气泡里（不新建气泡），完成后重新拉取会话历史。
 *
 * <p>进行中禁用按钮并显示进度；请求期间占用 currentAbortController，
 * 因此现有停止按钮/中断逻辑可直接取消续写。</p>
 */
GLaDOSConsole.prototype.continuePartialStream = async function (control) {
    const card = control && control.closest ? control.closest('.stream-interrupted-card') : null;
    const bubble = control && control.closest ? control.closest('.message.assistant') : null;
    if (!card || !bubble) return;

    const retryTurn = card.dataset.retryTurn === 'true';
    if (!retryTurn && (card.dataset.toolAmbiguous === 'true' || card.dataset.continuable !== 'true')) {
        this.showToast('本次中断不可继续生成，请先确认工具执行状态或重新开始', 'warning');
        return;
    }
    if (this.isCurrentSessionTaskRunning()) {
        this.showToast('当前会话正在生成，请先停止或等待完成后再继续', 'warning');
        return;
    }

    const sessionId = this.chatSessionId;
    // 实时流的中断事件不带 messageId（后端只回 contentHash），历史回放才带。
    // 因此空 ID 时回查一次会话历史取回部分消息的 messageId，避免主路径上
    // 「继续生成」形同虚设；仍然取不到才提示用户改用「重新开始」。
    let partialMessageId = card.dataset.partialMessageId || '';
    let contentHash = card.dataset.contentHash || '';
    if (!partialMessageId || (!retryTurn && !contentHash)) {
        const resolved = await this.resolvePartialMessage(sessionId);
        if (!partialMessageId) {
            partialMessageId = resolved.messageId;
            if (partialMessageId) card.dataset.partialMessageId = partialMessageId;
        }
        if (!contentHash) {
            contentHash = resolved.contentHash;
            if (contentHash) card.dataset.contentHash = contentHash;
        }
    }
    if (!partialMessageId) {
        this.showToast('这条部分回复缺少标识，无法继续生成，请使用「重新开始」', 'error');
        return;
    }

    const statusEl = card.querySelector('.stream-interrupted-status');
    const continueBtn = card.querySelector('.stream-continue-btn');
    const restartBtn = card.querySelector('.stream-restart-btn');
    const setBusy = (busy, text) => {
        if (continueBtn) continueBtn.disabled = busy;
        if (restartBtn) restartBtn.disabled = busy;
        card.classList.toggle('is-continuing', busy);
        if (statusEl) statusEl.textContent = text || '';
    };
    setBusy(true, retryTurn ? '正在重试本轮…' : '正在继续生成…');

    const requestStartedAt = Date.now();
    const taskController = new AbortController();
    this.currentAbortController = taskController;
    this.activeChatSessionId = sessionId;
    const sendBtn = document.getElementById('sendBtn');
    if (sendBtn) sendBtn.classList.add('loading');
    this.updateSendButtonMode();
    const taskStatus = document.getElementById('chatTaskStatus');
    if (taskStatus) {
        taskStatus.hidden = false;
        taskStatus.textContent = '正在继续生成回复。';
    }

    const contentDiv = bubble.querySelector('.message-content');
    let textDiv = null;
    let textBuffer = '';
    let retryNotice = null;
    let requestAccepted = false;
    let streamDone = false, streamFailed = false, streamInterrupted = false;
    let resetThinkingOnRecovery = false, historyRecovered = false, statusUnknown = false;
    const recoverTransport = async () => {
        historyRecovered = await this.recoverDisconnectedTurn(sessionId, taskController, bubble, requestStartedAt);
        statusUnknown = !historyRecovered;
    };
    const beginRecoveredOutput = () => {
        if (resetThinkingOnRecovery) {
            bubble.querySelectorAll('.thinking-block').forEach(el => el.remove());
            resetThinkingOnRecovery = false;
        }
        if (retryNotice) this.markStreamRetryRecovered(retryNotice);
    };
    const appendText = (chunk) => {
        if (!contentDiv) return;
        beginRecoveredOutput();
        if (!textDiv) {
            textDiv = document.createElement('div');
            textDiv.className = 'message-content-text';
            contentDiv.appendChild(textDiv);
        }
        textBuffer += String(chunk || '');
        if (typeof marked !== 'undefined') {
            textDiv.classList.add('markdown-body');
            textDiv.style.whiteSpace = '';
            textDiv.innerHTML = app.renderChatMarkdown(textBuffer, sessionId)
                + '<span class="streaming-cursor"></span>';
        } else {
            textDiv.style.whiteSpace = 'pre-wrap';
            textDiv.innerHTML = this.escapeHtml(textBuffer).replace(/\n/g, '<br>')
                + '<span class="streaming-cursor"></span>';
        }
        if (retryNotice) this.markStreamRetryRecovered(retryNotice);
        if (this._chatPinnedToBottom !== false) {
            const messagesDiv = document.getElementById('chatMessages');
            if (messagesDiv) messagesDiv.scrollTop = messagesDiv.scrollHeight;
        }
    };

    try {
        const response = await this.authFetch(retryTurn ? '/api/chat/retry' : '/api/chat/continue', {
            method: 'POST',
            headers: { 'Content-Type': 'application/json' },
            body: JSON.stringify({
                sessionId,
                partialMessageId: retryTurn ? undefined : partialMessageId,
                messageId: retryTurn ? partialMessageId : undefined,
                partialContentHash: retryTurn ? undefined : contentHash,
                reasoningSelection: this.getChatReasoningSelection(),
                securitySelection: this.getChatSecurityRequestSelection(),
                modelSelection: this.getChatModelRequestSelection()
            }),
            signal: taskController.signal
        });

        if (!response.ok) {
            const detail = await this.getResponseErrorMessage(response, '');
            const hint = this.describeContinueFailure(response.status, detail);
            this.showToast(hint, response.status === 409 ? 'warning' : 'error');
            setBusy(false, hint);
            return;
        }
        requestAccepted = true;
        if (retryTurn && contentDiv) {
            contentDiv.querySelectorAll('.message-content-text, .thinking-block, .stream-interrupted-card').forEach(el => el.remove());
            bubble.querySelectorAll('.thinking-block').forEach(el => el.remove());
        }

        const reader = response.body.getReader();
        const decoder = new TextDecoder();
        let lineBuffer = '';
        while (!streamDone) {
            const { done, value } = await reader.read();
            if (done) break;
            lineBuffer += decoder.decode(value, { stream: true });
            const lines = lineBuffer.split('\n');
            lineBuffer = lines.pop();
            for (const line of lines) {
                if (!line.startsWith('data:')) continue;
                const data = line.slice(5).replace(/^ /, '');
                if (data === '[DONE]') { streamDone = true; break; }
                if (this.chatSessionId !== sessionId) continue;
                if (data.startsWith('[ERROR]')) {
                    streamFailed = true;
                    const reason = data.slice(7).trim();
                    this.markStreamRetryFailed(retryNotice, reason);
                    this.showToast(reason || '生成失败，请稍后重试', 'error');
                    streamDone = true;
                    break;
                }
                let event;
                try {
                    event = JSON.parse(data);
                } catch (ignored) {
                    appendText(data);
                    continue;
                }
                switch (event.type) {
                    case 'CONTENT':
                        appendText(event.content);
                        break;
                    case 'THINKING':
                        beginRecoveredOutput();
                        if (!bubble.querySelector('.thinking-block')) {
                            const wrapper = document.createElement('div');
                            wrapper.className = 'thinking-block collapsed';
                            wrapper.innerHTML = '<div class="thinking-header" data-app-action="toggle-parent-class" data-app-target="collapsed">💭 思考过程 <span class="thinking-toggle">▶</span></div><div class="thinking-content"></div>';
                            if (contentDiv) contentDiv.parentElement.insertBefore(wrapper, contentDiv);
                        }
                        {
                            const thinkingContent = bubble.querySelector('.thinking-content');
                            if (thinkingContent) {
                                const chunk = document.createElement('span');
                                chunk.textContent = event.content || '';
                                thinkingContent.appendChild(chunk);
                            }
                        }
                        break;
                    case 'STREAM_RETRY':
                        resetThinkingOnRecovery = event.resetThinking === true;
                        if (retryNotice) retryNotice.remove();
                        retryNotice = this.buildStreamRetryNotice(event);
                        if (contentDiv) contentDiv.appendChild(retryNotice);
                        break;
                    case 'STREAM_INTERRUPTED':
                        streamInterrupted = true;
                        this.markStreamRetryFailed(retryNotice, event.reason || '生成中断');
                        this.appendStreamInterruptedCard(bubble, {
                            continuable: event.continuable === true,
                            toolAmbiguous: event.toolAmbiguous === true,
                            reason: event.reason || '',
                            messageId: event.messageId || partialMessageId,
                            contentHash: event.contentHash || '',
                            emittedTextLength: Number(event.emittedTextLength) || 0
                        });
                        break;
                    default:
                        break;
                }
            }
        }
        if (!streamDone && !streamFailed && !streamInterrupted && !taskController.signal.aborted) {
            await recoverTransport();
        }
        // 续写完成：去掉流式光标，本地卡片交给随后的历史重载重建。
        if (textDiv) textDiv.querySelectorAll('.streaming-cursor').forEach((el) => el.remove());
        setBusy(false, statusUnknown ? '无法确认后台状态，请恢复连接后刷新会话' : streamFailed || streamInterrupted ? '本轮生成中断' : '本轮已结束，正在刷新会话…');
    } catch (error) {
        if (error && error.name === 'AbortError') {
            if (textDiv) textDiv.querySelectorAll('.streaming-cursor').forEach((el) => el.remove());
            setBusy(false, '已中断续写，可再次继续生成');
        } else {
            GLaDOSLogger.warn('Continue stream failed:', error);
            await recoverTransport();
            setBusy(false, statusUnknown ? '无法确认后台状态，请检查连接后刷新会话' : '本轮已结束');
        }
    } finally {
        if (this.currentAbortController === taskController) {
            this.currentAbortController = null;
            this.activeChatSessionId = null;
            this.resetChatSendButton();
        }
    }

    // 请求已被服务端接受时以服务端持久化结果为准：重载历史，避免本地状态与后端分叉。
    if (requestAccepted && !historyRecovered && !statusUnknown && this.chatSessionId === sessionId) {
        await this.loadChatHistory();
    }
};

    /**
     * 加载当前 session 的聊天历史。
     * 连续的 assistant 消息会合并成一个气泡，避免多轮工具调用产生的碎片感。
     */
GLaDOSConsole.prototype.loadChatHistory = async function (messagesOverride) {
        const sessionId = this.chatSessionId;
        try {
            let messages;
            if (Array.isArray(messagesOverride)) {
                messages = messagesOverride;
            } else {
                // 并行拉取会话历史与当前激活模型的上下文窗口，
                // 保证切换模型返回后气泡分母能按新模型实时展示。
                const [historyResponse] = await Promise.all([
                    this.authFetch(`/api/sessions/${encodeURIComponent(sessionId)}`, {
                        cache: 'no-store'
                    }),
                    this.refreshActiveModelContextWindow()
                ]);
                if (!historyResponse.ok) return;
                messages = await historyResponse.json();
            }
            // A slower response from the previously selected session must never repaint
            // the conversation that the user has switched to.
            if (sessionId !== this.chatSessionId) return;
            if (this.botChannelContext && this.botChannelContext.sessionKey === sessionId) {
                this._botHistoryRefreshSignature = JSON.stringify(messages || []);
            }
            // 保留后端原始历史索引：一个 assistant 气泡可能合并多条 assistant 记录，
            // 中间还夹着不可见的 tool 记录；消息选择/删除必须能精确映射回这些持久化记录。
            const historyMessages = (messages || []).filter(msg => msg && msg.role !== 'summary');
            const visibleMessages = [];
            let historyIndex = 0;
            (messages || []).forEach(msg => {
                if (!msg) return;
                if (msg.role === 'summary') {
                    visibleMessages.push(msg); // 摘要提示卡不作为可删除的消息气泡
                    return;
                }
                const sourceIndex = historyIndex++;
                if (msg.role !== 'user' && msg.role !== 'assistant') return;
                const hasContent = msg.content || (msg.images && msg.images.length > 0);
                const hasToolCalls = msg.role === 'assistant' && msg.toolCallRecords && msg.toolCallRecords.length > 0;
                const hasExecution = msg.role === 'assistant' && msg.executionEvents && msg.executionEvents.length > 0;
                if (hasContent || hasToolCalls || hasExecution || msg.streamStatus) {
                    visibleMessages.push(Object.assign({}, msg, { _historyIndexes: [sourceIndex] }));
                }
            });
            if (visibleMessages.length === 0) {
                const messagesDiv = document.getElementById('chatMessages');
                if (messagesDiv) messagesDiv.innerHTML = this.getWelcomeHtml();
                this._chatTurnSequence = 0;
                this.updateChatTurnOutline();
                this.bindQuickPrompts();
                // The user message may not be visible yet while a refreshed task is starting.
                // Still restore the task indicator and polling state in that case.
                this.checkAndRestoreRunningState(sessionId);
                // 生图任务恢复（§7.3）：历史为空也可能有进行中的生图任务
                this.restoreActiveImageTasks(sessionId);
                // 视频任务恢复（VGI-06）：历史为空也可能有进行中的视频任务
                this.restoreActiveVideoTasks(sessionId);
                this.updateChatMessageSelectionToolbar();
                return;
            }

            // 将连续的 assistant 消息合并，减少碎片气泡
            const mergedMessages = [];
            for (const msg of visibleMessages) {
                // 清洗旧格式遗留数据：过滤掉以 {"type":"TOOL_ 开头的行（改造前后端误存的 StreamEvent JSON）
                let cleanContent = msg.content;
                if (msg.role === 'assistant' && cleanContent) {
                    const cleanedLines = cleanContent
                        .split('\n')
                        .filter(line => !line.trimStart().startsWith('{"type":"TOOL_'));
                    cleanContent = cleanedLines.join('\n').trim();
                }

                const last = mergedMessages[mergedMessages.length - 1];
                // 一次 ReAct 回答会产生多条连续 assistant 记录（文字片段、工具调用、最终回答）。
                // 历史回放时将它们恢复到同一个气泡，避免刷新后被拆成碎片。
                // FR-12.1：产品模式不同的消息不得合并——把生图记录并进聊天气泡（或反之）
                // 会让提示词、图片与状态元数据互相污染，也让模式徽标失去意义。
                if (msg.role === 'assistant' && last && last.role === 'assistant'
                        && (last.mode || '') === (msg.mode || '')
                        // 生图结果状态不同（成功/失败/取消）的消息不得互相吞并（§11.5）
                        && (last.imageStatus || '') === (msg.imageStatus || '')) {
                    last.content = [last.content, cleanContent].filter(Boolean).join('\n\n');
                    last._historyIndexes = (last._historyIndexes || []).concat(msg._historyIndexes || []);
                    last.images = (last.images || []).concat(msg.images || []);
                    // MCH-01：参考图随同态生图记录合并，与生成图 images 的合并同口径
                    last.referenceImages = (last.referenceImages || []).concat(msg.referenceImages || []);
                    if (msg.imageMetas && msg.imageMetas.length) {
                        last.imageMetas = (last.imageMetas || []).concat(msg.imageMetas);
                    }
                    last.toolCallRecords = (last.toolCallRecords || []).concat(msg.toolCallRecords || []);
                    last.executionEvents = (last.executionEvents || []).concat(msg.executionEvents || []);
                    last.modelInfo = msg.modelInfo || last.modelInfo || null;
                    last.createdAt = msg.createdAt || last.createdAt;
                    // 整轮累计聚合：把同轮多次单次 usage 合并为累计形态，避免后一条覆盖前一条
                    if (msg.tokenUsage) {
                        last.tokenUsage = this.mergeTokenUsage(last.tokenUsage, msg.tokenUsage);
                    }
                    if (msg.thinkingContent) {
                        last.thinkingContent = msg.thinkingContent;
                    }
                    // 思考结果的如实回报随消息持久化：刷新后仍能解释"本轮未使用所选档位"。
                    if (msg.reasoningStatus) {
                        last.reasoningStatus = msg.reasoningStatus;
                        last.reasoningDetail = msg.reasoningDetail || '';
                        last.reasoning = msg.reasoning || null;
                    }
                    // 流式状态（需求 §10.5）：合并时以最后一条为准——同轮里最后一条
                    // 才是真正决定"这轮是否完整"的记录。中断消息的 messageId 必须
                    // 跟着 streamStatus 一起取，否则「继续生成」会拿着别的消息 ID。
                    if (!last.messageId) last.messageId = msg.messageId || '';
                    if (msg.streamStatus) {
                        last.streamStatus = msg.streamStatus;
                        last.messageId = msg.messageId || last.messageId || '';
                        last.streamInterruptReason = msg.streamInterruptReason || '';
                        last.streamContentHash = msg.streamContentHash || '';
                        last.continuationAttempt = msg.continuationAttempt || 0;
                    }
                } else {
                    // 第一条 assistant 消息同样转成累计形态，避免"首条单次、后续累计"的双形态分支
                    mergedMessages.push({
                        role: msg.role,
                        content: cleanContent,
                        images: msg.images || [],
                        imageMetas: msg.imageMetas || [],
                        toolCallRecords: msg.toolCallRecords || [],
                        executionEvents: msg.executionEvents || [],
                        modelInfo: msg.modelInfo || null,
                        tokenUsage: msg.tokenUsage ? this.mergeTokenUsage(null, msg.tokenUsage) : null,
                        thinkingContent: msg.thinkingContent || null,
                        reasoningStatus: msg.reasoningStatus || null,
                        reasoningDetail: msg.reasoningDetail || '',
                        reasoning: msg.reasoning || null,
                        createdAt: msg.createdAt || null,
                        messageId: msg.messageId || '',
                        streamStatus: msg.streamStatus || '',
                        streamInterruptReason: msg.streamInterruptReason || '',
                        streamContentHash: msg.streamContentHash || '',
                        continuationAttempt: msg.continuationAttempt || 0,
                        // 产品模式与生图提示词元数据（FR-12.1）：徽标、提示词与"是否优化过"
                        // 都从这里回放，不从当前配置推断。
                        mode: msg.mode || '',
                        imagePrompt: msg.imagePrompt || '',
                        imagePromptOriginal: msg.imagePromptOriginal || '',
                        imagePromptOptimized: msg.imagePromptOptimized === true,
                        imageStatus: msg.imageStatus || '',
                        imageErrorCode: msg.imageErrorCode || '',
                        // PPO-06：聊天提示词的优化元数据（仅用户消息有）。旧记录两字段
                        // 均为空/false，据此不加徽标，无回归。
                        promptOriginal: msg.promptOriginal || '',
                        promptOptimized: msg.promptOptimized === true,
                        // MCH-01：用户参考图（受控 uploads 引用），刷新后恢复缩略图展示
                        referenceImages: msg.referenceImages || [],
                        _historyIndexes: msg._historyIndexes || []
                    });
                }
            }

            // 给每个可见气泡记录其底层消息 ID。assistant 气泡聚合了 assistant/tool
            // 历史记录，删除时把该气泡包含的记录一起提交，避免留下孤立的工具结果。
            for (const merged of mergedMessages) {
                if (merged.role === 'summary') continue;
                const indexes = merged._historyIndexes || [];
                if (merged.role === 'assistant' && indexes.length > 0) {
                    const start = Math.min(...indexes);
                    const end = Math.max(...indexes);
                    merged.sourceMessageIds = historyMessages.slice(start, end + 1)
                        .filter(source => source && (source.role === 'assistant' || source.role === 'tool'))
                        .map(source => String(source.messageId || ''))
                        .filter(Boolean);
                } else {
                    merged.sourceMessageIds = merged.messageId ? [String(merged.messageId)] : [];
                }
                merged.sourceMessageIds = [...new Set(merged.sourceMessageIds)];
            }

            const messagesDiv = document.getElementById('chatMessages');
            // 清除欢迎消息，渲染历史记录
            messagesDiv.innerHTML = '';
            this._chatTurnSequence = 0;
            this._suppressChatTurnOutline = true;
            for (const msg of mergedMessages) {
                // 摘要消息：渲染为折叠提示卡片，告知用户前面有内容已被压缩
                if (msg.role === 'summary') {
                    const summaryDiv = document.createElement('div');
                    summaryDiv.className = 'history-summary-banner';
                    summaryDiv.innerHTML = `
                        <span class="summary-icon">📋</span>
                        <span class="summary-label">以上内容已压缩为摘要</span>
                        <details class="summary-details">
                            <summary>查看摘要</summary>
                            <div class="summary-content">${this.escapeHtml(msg.content)}</div>
                        </details>`;
                    messagesDiv.appendChild(summaryDiv);
                    continue;
                }
                this.addMessage(msg.content, msg.role, msg.images, false, msg.tokenUsage,
                    msg.role === 'assistant' ? (msg.createdAt || null) : null,
                    msg.modelInfo || null, msg.imageMetas || null, msg.expert || null,
                    this.imageModeMessageInfo(msg));
                const messageElement = messagesDiv.lastElementChild;
                if (messageElement && messageElement.classList.contains('message')) {
                    if (msg.sourceMessageIds && msg.sourceMessageIds.length > 0) {
                        messageElement.dataset.messageIds = JSON.stringify(msg.sourceMessageIds);
                        messageElement.dataset.messageRole = msg.role;
                    }
                    if (msg.createdAt) messageElement.dataset.createdAt = String(msg.createdAt);
                }
                // PPO-06：确认过 AI 优化的用户消息在刷新后仍要能认出来源，
                // 复用生图提示词标签的外观；原始输入放进 title，便于逐条核对。
                if (msg.role === 'user' && msg.promptOptimized === true) {
                    const userEl = messagesDiv.lastElementChild;
                    const contentEl = userEl && userEl.querySelector('.message-content');
                    if (contentEl) {
                        const badge = document.createElement('span');
                        badge.className = 'message-image-prompt-tag';
                        badge.textContent = '已优化';
                        if (msg.promptOriginal) badge.title = '原始输入：' + msg.promptOriginal;
                        contentEl.appendChild(badge);
                    }
                }
                // 历史里的思考结果说明（如 Provider 降级）与实时流使用同一渲染。
                // 优先用持久化的结构化快照，刷新后仍能显示"high → medium"而不是退化成"默认"。
                if (msg.role === 'assistant' && msg.reasoningDetail) {
                    const reasoningEl = messagesDiv.lastElementChild;
                    if (reasoningEl) {
                        const snapshot = msg.reasoning || {};
                        this.appendReasoningInfo(reasoningEl, {
                            status: snapshot.status || msg.reasoningStatus || '',
                            requestedLevel: snapshot.requestedLevel || '',
                            effectiveLevel: snapshot.effectiveLevel || '',
                            protocol: snapshot.protocol || ''
                        });
                    }
                }
                // 历史 AI 回复挂载时间戳
                if (msg.role === 'assistant' && msg.createdAt) {
                    var lastMsgEl = messagesDiv.lastElementChild;
                    if (lastMsgEl) {
                        lastMsgEl.setAttribute('data-created-at', msg.createdAt);
                        this.attachMessageTimestamp(lastMsgEl, msg.createdAt);
                    }
                }
                // 如果 assistant 消息有思考过程，渲染可折叠的思考块
                if (msg.role === 'assistant' && msg.thinkingContent) {
                    const lastMessageEl = messagesDiv.lastElementChild;
                    const contentEl = lastMessageEl ? lastMessageEl.querySelector('.message-content') : null;
                    if (contentEl) {
                        const wrapper = document.createElement('div');
                        wrapper.className = 'thinking-block collapsed';
                        wrapper.innerHTML = '<div class="thinking-header" data-app-action="toggle-parent-class" data-app-target="collapsed">💭 思考过程 <span class="thinking-toggle">▶</span></div><div class="thinking-content">' + this.escapeHtml(msg.thinkingContent) + '</div>';
                        contentEl.parentElement.insertBefore(wrapper, contentEl);
                    }
                }
                // assistant 消息后插入统一的执行过程摘要，避免历史工具卡片堆叠。
                if (msg.role === 'assistant' && ((msg.executionEvents && msg.executionEvents.length > 0)
                        || (msg.toolCallRecords && msg.toolCallRecords.length > 0))) {
                    const lastMessageEl = messagesDiv.lastElementChild;
                    const contentEl = lastMessageEl ? lastMessageEl.querySelector('.message-content') : null;
                    const targetContainer = contentEl || messagesDiv;
                    this.appendExecutionSummary(targetContainer, msg.executionEvents,
                        msg.executionEvents && msg.executionEvents.length ? [] : msg.toolCallRecords);
                }
                // 流式状态回放（需求 §10.5）：刷新/重载历史后，部分中断的消息仍要
                // 渲染中断卡与「继续生成」；工具不确定的消息渲染警告并禁用继续。
                if (msg.role === 'assistant'
                        && (msg.streamStatus === 'partial_interrupted' || msg.streamStatus === 'tool_ambiguous' || msg.streamStatus === 'failed')) {
                    const lastMessageEl = messagesDiv.lastElementChild;
                    if (lastMessageEl) {
                        this.appendStreamInterruptedCard(lastMessageEl, {
                            continuable: msg.streamStatus === 'partial_interrupted',
                            toolAmbiguous: msg.streamStatus === 'tool_ambiguous',
                            reason: msg.streamInterruptReason || '',
                            messageId: msg.messageId || '',
                            contentHash: msg.streamContentHash || '',
                            emittedTextLength: 0
                        });
                    }
                }
                // 装饰完成后再包装选择行，避免上面的 lastElementChild 指向包装容器。
                this.attachChatMessageSelectionControl(messageElement, msg.sourceMessageIds || []);
            }
            this._suppressChatTurnOutline = false;
            this.updateChatTurnOutline();
            this.updateChatMessageSelectionToolbar();
            // 后台刷新时定位到最新消息；手动切换会话时仍从顶部开始阅读。
            messagesDiv.scrollTop = Array.isArray(messagesOverride)
                ? messagesDiv.scrollHeight : 0;
            
            // 渲染历史对话中的 Mermaid 图表
            this.renderMermaidCharts();
            
            // 检查后端是否有任务正在运行（刷新页面后恢复运行状态）
            this.checkAndRestoreRunningState(sessionId);
            // 生图任务恢复（§7.3）：刷新/切回会话后重建未终态任务的占位卡并重新订阅
            this.restoreActiveImageTasks(sessionId);
            // 视频任务恢复（VGI-06）：刷新/切回会话后重建未终态视频任务的占位卡并重新订阅
            this.restoreActiveVideoTasks(sessionId);
        } catch (error) {
            GLaDOSLogger.error('Failed to load chat history:', error);
        }
};

/** 停掉 BOT 会话消息轮询（V-07）：离开聊天页时调用，避免后台空转。 */
GLaDOSConsole.prototype.stopBotHistoryRefresh = function () {
    if (this._botHistoryRefreshTimer) {
        clearInterval(this._botHistoryRefreshTimer);
        this._botHistoryRefreshTimer = null;
    }
    this._botHistoryRefreshKey = null;
    this._botHistoryRefreshSignature = '';
};

/** 启动/停止当前 BOT 会话的消息轮询。 */
GLaDOSConsole.prototype.syncBotChannelHistoryPolling = function () {
    const context = this.botChannelContext;
    const shouldPoll = context && context.sessionKey && context.sessionKey === this.chatSessionId;
    if (!shouldPoll) {
        this.stopBotHistoryRefresh();
        return;
    }

    if (this._botHistoryRefreshTimer && this._botHistoryRefreshKey === this.chatSessionId) return;
    this.stopBotHistoryRefresh();
    this._botHistoryRefreshKey = this.chatSessionId;
    this._botHistoryRefreshTimer = setInterval(() => this.refreshBotChannelHistory(), 2000);
    this.refreshBotChannelHistory();
};

GLaDOSConsole.prototype.refreshBotChannelHistory = async function () {
    const context = this.botChannelContext;
    const sessionKey = this.chatSessionId;
    if (!context || !context.sessionKey || context.sessionKey !== sessionKey
            || this.currentAbortController || this._botHistoryRefreshInFlight) return;

    this._botHistoryRefreshInFlight = true;
    try {
        const response = await this.authFetch(`/api/sessions/${encodeURIComponent(sessionKey)}`, {
            cache: 'no-store'
        });
        if (!response.ok) return;
        const messages = await response.json();
        if (this.chatSessionId !== sessionKey || !this.botChannelContext
                || this.botChannelContext.sessionKey !== sessionKey) return;
        const signature = JSON.stringify(messages || []);
        if (signature !== this._botHistoryRefreshSignature) {
            await this.loadChatHistory(messages);
        }
    } catch (error) {
        GLaDOSLogger.warn('Failed to refresh BOT channel history:', error);
    } finally {
        this._botHistoryRefreshInFlight = false;
    }
};

    /**
     * 检查后端是否有任务正在运行，如果有则恢复前端的运行状态指示。
     * 用于刷新页面后恢复运行状态，避免用户误以为任务已丢失。
     */
GLaDOSConsole.prototype.checkAndRestoreRunningState = async function (sessionId) {
        const requestedSessionId = sessionId || this.chatSessionId;
        try {
            const response = await this.authFetch(this.getChatStatusUrl(requestedSessionId), { cache: 'no-store' });
            if (!response.ok) return;
            const status = await response.json();
            if (status.running && status.runningSessionId === requestedSessionId) {
                // The user may have changed sessions while this status request was in flight.
                if (this.chatSessionId !== requestedSessionId) return;
                const sendBtn = document.getElementById('sendBtn');
                if (sendBtn) {
                    sendBtn.classList.add('loading');
                }
                // 刷新后的页面没有原始 fetch，需要本地控制器来支持中断；
                // 同页切换再返回时保留仍在读取 SSE 的原始控制器。
                if (!this.currentAbortController || this.activeChatSessionId !== requestedSessionId) {
                    this.currentAbortController = new AbortController();
                    this.activeChatSessionId = requestedSessionId;
                }
                this.updateSendButtonMode();
                // 在消息区域底部添加运行中提示
                const messagesDiv = document.getElementById('chatMessages');
                if (!document.getElementById('runningTaskBanner')) {
                    const banner = document.createElement('div');
                    banner.className = 'running-task-banner';
                    banner.id = 'runningTaskBanner';
                    banner.innerHTML = `<span class="running-task-icon"><span class="tool-call-spinner"></span></span><span class="running-task-text">AI 正在后台生成回复。页面会定时同步已生成的内容，完成后将显示完整回复。点击按钮可中断任务。</span>`;
                    messagesDiv.appendChild(banner);
                }
                // 恢复即算静默：若任务已长时间无进展，无需再等一个静默窗口，首次渲染就直接提示。
                this.updateRunningTaskBanner(status.streamingProgress, this.computeTaskSilenceMs(status));
                this.renderStreamingResponsePreview(status.streamingContent || '');
                messagesDiv.scrollTop = messagesDiv.scrollHeight;
                // 轮询等待任务完成
                this.pollTaskCompletion(requestedSessionId);
            }
        } catch (error) {
            GLaDOSLogger.warn('Failed to check running state:', error);
        }
};

    /**
     * 轮询后端任务状态，任务完成后恢复按钮状态并刷新历史。
     */
GLaDOSConsole.prototype.pollTaskCompletion = async function (sessionId) {
        const trackedSessionId = sessionId || this.chatSessionId;
        if (this._taskCompletionPolling) return;
        this._taskCompletionPolling = true;
        const pollInterval = 2000;
        const poll = async () => {
            try {
                const response = await this.authFetch(this.getChatStatusUrl(trackedSessionId), { cache: 'no-store' });
                if (!response.ok) {
                    setTimeout(poll, pollInterval);
                    return;
                }
                const status = await response.json();
                if (!status.running || status.runningSessionId !== trackedSessionId) {
                    this._taskCompletionPolling = false;
                    // 本地兜底计时随任务结束一起清掉，避免残留到下一轮任务。
                    this._taskLastContent = null;
                    this._taskLastProgress = null;
                    this._taskLastActivityAt = null;
                    if (this.activeChatSessionId === trackedSessionId) {
                        this.currentAbortController = null;
                        this.activeChatSessionId = null;
                    }
                    // 切换到其他会话后，完成事件只更新原会话，不能覆盖当前页面。
                    if (this.chatSessionId === trackedSessionId) {
                        this.resetChatSendButton();
                        this.processQueuedMessage();
                        const banner = document.getElementById('runningTaskBanner');
                        if (banner) banner.remove();
                        this.removeStreamingResponsePreview();
                        this.loadChatHistory();
                    }
                    return;
                }
                if (this.chatSessionId === trackedSessionId) {
                    this.updateRunningTaskBanner(status.streamingProgress, this.computeTaskSilenceMs(status));
                    this.renderStreamingResponsePreview(status.streamingContent || '');
                }
                // 继续轮询
                setTimeout(poll, pollInterval);
            } catch (error) {
                GLaDOSLogger.warn('Poll task status failed:', error);
                setTimeout(poll, pollInterval);
            }
        };
        setTimeout(poll, pollInterval);
};

GLaDOSConsole.prototype.getChatStatusUrl = function (sessionId) {
        return `/api/chat/status?sessionId=${encodeURIComponent(sessionId || this.chatSessionId)}`;
};

/** 任务无任何新事件多久算"静默"，给出温和提示（可能仍在思考）。 */
GLaDOSConsole.TASK_STALL_WARN_MS = 30000;

/** 任务无任何新事件多久算"长期静默"，升级为告警（可能已卡住，引导中断/重试）。 */
GLaDOSConsole.TASK_STALL_ALERT_MS = 120000;

/**
 * 根据静默时长返回提示级别：none 无提示、warn 温和提示、alert 强烈告警。
 * 静默时长来自后端 streamingUpdatedAt（每条事件都会刷新它），非有限值一律视为正常。
 */
GLaDOSConsole.computeTaskStall = function (silenceMs) {
    if (!Number.isFinite(silenceMs) || silenceMs < GLaDOSConsole.TASK_STALL_WARN_MS) return 'none';
    if (silenceMs >= GLaDOSConsole.TASK_STALL_ALERT_MS) return 'alert';
    return 'warn';
};

/** 把静默时长格式化为用户可读的中文文案，如 "45 秒"、"2 分 15 秒"。 */
GLaDOSConsole.formatTaskStallDuration = function (silenceMs) {
    const totalSec = Math.round((Number(silenceMs) || 0) / 1000);
    if (totalSec < 60) return totalSec + ' 秒';
    return Math.floor(totalSec / 60) + ' 分 ' + (totalSec % 60) + ' 秒';
};

/**
 * 计算任务已静默多久（毫秒）。优先用后端 streamingUpdatedAt；
 * 老后端不带该字段时，退回"内容/进度连续未变"的本地计时。
 */
GLaDOSConsole.prototype.computeTaskSilenceMs = function (status) {
    const updatedAt = status && status.streamingUpdatedAt;
    if (Number.isFinite(updatedAt)) {
        return Date.now() - updatedAt;
    }
    const content = (status && status.streamingContent) || '';
    const progress = (status && status.streamingProgress) || '';
    const now = Date.now();
    if (content !== this._taskLastContent || progress !== this._taskLastProgress) {
        this._taskLastContent = content;
        this._taskLastProgress = progress;
        this._taskLastActivityAt = now;
    }
    return this._taskLastActivityAt ? now - this._taskLastActivityAt : 0;
};

/**
 * 更新后台生成横幅：基础进度行 + 状态行。
 * 静默超时后状态行从"每 2 秒同步"换成"多久没有新进展"，并给出等待/中断两条路，
 * 让用户能分辨"仍在思考"与"可能卡住"，而不是面对一条永不变化却声称在同步的文案。
 */
GLaDOSConsole.prototype.updateRunningTaskBanner = function (progress, silenceMs) {
        const banner = document.getElementById('runningTaskBanner');
        const text = banner && banner.querySelector('.running-task-text');
        if (!text) return;
        const currentProgress = progress || 'AI 正在准备回复';
        const stall = GLaDOSConsole.computeTaskStall(silenceMs);
        let note;
        if (stall === 'alert') {
            note = `已 ${GLaDOSConsole.formatTaskStallDuration(silenceMs)} 没有新进展，可能已卡住；可继续等待，或点击发送按钮中断任务后重试。`;
        } else if (stall === 'warn') {
            note = `已 ${GLaDOSConsole.formatTaskStallDuration(silenceMs)} 没有新进展，可能仍在思考；可继续等待，或点击发送按钮中断任务。`;
        } else {
            note = '已生成的内容会每 2 秒同步；点击发送按钮可中断任务。';
        }
        text.textContent = `AI 正在后台生成回复。当前进度：${currentProgress}。`;
        banner.classList.toggle('is-stalled', stall === 'warn');
        banner.classList.toggle('is-stalled-long', stall === 'alert');
        const noteEl = document.createElement('span');
        noteEl.className = 'running-task-note';
        noteEl.textContent = note;
        text.appendChild(noteEl);
};

GLaDOSConsole.prototype.placeRunningTaskBanner = function (messagesDiv) {
        const container = messagesDiv || document.getElementById('chatMessages');
        const banner = document.getElementById('runningTaskBanner');
        if (!container || !banner) return;

        const preview = document.getElementById('streamingResponsePreview');
        if (preview && preview.parentElement === container) {
            if (preview.nextSibling !== banner) {
                container.insertBefore(banner, preview.nextSibling);
            }
            return;
        }

        const assistantMessages = container.querySelectorAll('.message.assistant');
        const lastAssistantMessage = assistantMessages[assistantMessages.length - 1];
        if (lastAssistantMessage && lastAssistantMessage.nextSibling !== banner) {
            container.insertBefore(banner, lastAssistantMessage.nextSibling);
        }
};

GLaDOSConsole.prototype.renderStreamingResponsePreview = function (content) {
        const messagesDiv = document.getElementById('chatMessages');
        if (!messagesDiv) return;

        let preview = document.getElementById('streamingResponsePreview');
        if (!preview) {
            preview = document.createElement('div');
            preview.className = 'message assistant streaming-response-preview';
            preview.id = 'streamingResponsePreview';
            preview.innerHTML = '<div class="message-content"></div>';
            messagesDiv.appendChild(preview);
        }

        // The running status belongs below the active assistant response.
        this.placeRunningTaskBanner(messagesDiv);

        const value = content || '';
        if (preview.dataset.content === value) return;
        preview.dataset.content = value;
        const contentDiv = preview.querySelector('.message-content');
        if (typeof marked !== 'undefined') {
            contentDiv.classList.add('markdown-body');
            contentDiv.innerHTML = this.renderChatMarkdown(value)
                + '<span class="streaming-cursor"></span>';
        } else {
            contentDiv.classList.remove('markdown-body');
            contentDiv.textContent = value;
            const cursor = document.createElement('span');
            cursor.className = 'streaming-cursor';
            contentDiv.appendChild(cursor);
        }
        this.addCopyButtonsToCodeBlocks(preview);
        if (this._chatPinnedToBottom !== false) {
            messagesDiv.scrollTop = messagesDiv.scrollHeight;
        }
};

GLaDOSConsole.prototype.removeStreamingResponsePreview = function () {
        document.getElementById('streamingResponsePreview')?.remove();
};

    /**
     * 在历史回放时，将一条工具调用记录渲染为卡片并追加到消息容器。
     * 复用流式渲染时的 tool-call-card 样式，保持视觉一致性。
     *
     * @param {HTMLElement} container - 消息容器（chatMessages div）
     * @param {Object} record - 工具调用记录 { toolName, argsSummary, resultSummary, success }
     */
    GLaDOSConsole.prototype.appendHistoryToolCallCard = function (container, record) {
        const toolName = record.toolName || '未知工具';
        const argsSummary = record.argsSummary || '';
        const resultSummary = record.resultSummary || '';
        const success = record.success !== false;

        const card = document.createElement('div');
        card.className = 'tool-call-card';

        const argsSection = argsSummary
            ? `<div class="tool-call-section">
                 <div class="tool-call-section-label">参数</div>
                 <div class="tool-call-args">${this.escapeHtml(argsSummary)}</div>
               </div>`
            : '';

        const resultSection = resultSummary
            ? `<div class="tool-call-section">
                 <div class="tool-call-section-label">结果</div>
                 <div class="tool-call-result${success ? '' : ' error-result'}">${this.escapeHtml(resultSummary)}</div>
               </div>`
            : '';

        const statusClass = success ? 'success' : 'error';
        const statusText = success ? '✅ 完成' : '❌ 失败';

        card.innerHTML = `
            <div class="tool-call-header" data-app-action="toggle-parent-class" data-app-target="expanded">
                <span class="tool-call-icon">🔧</span>
                <span class="tool-call-name">${this.escapeHtml(toolName)}</span>
                <span class="tool-call-status ${statusClass}">${statusText}</span>
                <span class="tool-call-toggle">▼</span>
            </div>
            <div class="tool-call-body">${argsSection}${resultSection}</div>
        `;

        container.appendChild(card);

        // collaborate 工具调用：在卡片后渲染协同过程的多 Agent 对话历史
        if (toolName === 'collaborate' && record.collaborationDetail) {
            this.appendCollaborationTimeline(container, record.collaborationDetail);
        }
};

/** 中断/异常后收敛实时执行段：未达终态的行标为"已中断"，段落状态同步更新。 */
GLaDOSConsole.prototype.finalizeLiveExecutionSegment = function (segment, statusText) {
    if (!segment) return;
    segment.querySelectorAll('.execution-event-status.running').forEach(el => {
        el.className = 'execution-event-status error';
        el.textContent = statusText || '已中断';
    });
    const liveStatus = segment.querySelector('.execution-summary-status');
    if (liveStatus) {
        liveStatus.textContent = statusText || '已中断';
        liveStatus.classList.add('has-error');
    }
};

/** 展开状态本地持久化：按消息稳定标识存取，超出容量时丢弃最早的记录。 */
GLaDOSConsole.prototype.executionExpandPref = function (key, value) {
    const STORAGE_KEY = 'glados-execution-expand-prefs';
    let store = {};
    try { store = JSON.parse(localStorage.getItem(STORAGE_KEY) || '{}'); } catch (_) { store = {}; }
    if (arguments.length > 1) {
        store[key] = value ? 1 : 0;
        const keys = Object.keys(store);
        if (keys.length > 300) keys.slice(0, keys.length - 300).forEach(k => delete store[k]);
        try { localStorage.setItem(STORAGE_KEY, JSON.stringify(store)); } catch (_) { /* 隐私模式等场景忽略 */ }
        return value;
    }
    return store[key] === 1;
};

/** Render legacy and structured activities as one deterministic compact segment. */
GLaDOSConsole.prototype.appendExecutionSummary = function (container, events, legacyRecords) {
    const normalized = [];
    const byActivity = new Map();
    (Array.isArray(events) ? events : []).forEach(event => {
        const id = String(event.activityId || event.eventId || ('event-' + normalized.length));
        const existing = byActivity.get(id);
        if (!existing) {
            const copy = Object.assign({}, event);
            byActivity.set(id, copy);
            normalized.push(copy);
        } else {
            // 同一调用的 start/end 按 activityId 合并为一条，end 覆盖终态但不丢 start 的参数
            if (event.argsSummary && !existing.argsSummary) existing.argsSummary = event.argsSummary;
            if (event.resultSummary) existing.resultSummary = event.resultSummary;
            if (event.status) existing.status = event.status;
            if (event.label) existing.label = event.label;
            if (event.providerName) existing.providerName = event.providerName;
            if (event.actualModel) existing.actualModel = event.actualModel;
            if (event.attemptId) existing.attemptId = event.attemptId;
            if (event.retryOf) existing.retryOf = event.retryOf;
            if (event.semanticPhase) existing.semanticPhase = event.semanticPhase;
            existing.phase = event.phase || existing.phase;
        }
    });
    const hasStructured = normalized.length > 0;
    (Array.isArray(legacyRecords) ? legacyRecords : []).forEach((record, index) => {
        // 结构化事件已覆盖的调用（spawn/collaborate 由子代理/协作事件表达、同名工具行已存在）不再重复计入
        if (hasStructured) {
            const toolName = String(record.toolName || '');
            if (toolName === 'spawn' || toolName === 'collaborate') return;
            if (normalized.some(event => String(event.label || '') === toolName)) return;
        }
        normalized.push({
            activityId: 'legacy-' + index,
            kind: record.toolName === 'collaborate' ? 'collaboration'
                : record.toolName === 'skills' ? 'skill' : 'tool',
            label: record.toolName || '未知工具',
            phase: 'end',
            status: record.success === false ? 'FAILED' : 'SUCCEEDED',
            argsSummary: record.argsSummary || '',
            resultSummary: record.resultSummary || ''
        });
    });
    if (!normalized.length) return;

    const id = 'execution-summary-' + Date.now() + '-' + Math.floor(Math.random() * 10000);
    const kindIcons = { tool: '⚙', skill: '📖', subagent: '👤', collaboration: '🤝' };
    const kindLabels = { tool: '工具', skill: '技能', subagent: '子代理', collaboration: '协作' };
    const kindOf = event => {
        const kind = String(event.kind || '').toLowerCase();
        if (kind.includes('skill')) return 'skill';
        if (kind.includes('subagent') || kind.includes('background')) return 'subagent';
        if (kind.includes('collab')) return 'collaboration';
        return 'tool';
    };
    const counts = { tool: 0, skill: 0, subagent: 0, collaboration: 0, error: 0 };
    let hasRunning = false;
    normalized.forEach(event => {
        counts[kindOf(event)]++;
        if (['FAILED', 'REJECTED', 'CANCELLED', 'TIMED_OUT'].includes(String(event.status || '').toUpperCase())) counts.error++;
        if (String(event.status || '').toUpperCase() === 'RUNNING') hasRunning = true;
    });
    const summaryParts = [];
    Object.keys(kindLabels).forEach(kind => { if (counts[kind]) summaryParts.push(kindLabels[kind] + ' ' + counts[kind]); });
    const headerStatus = hasRunning ? '正在执行' : counts.error ? '异常 ' + counts.error : '已结束';
    const segment = document.createElement('section');
    segment.className = 'execution-summary';
    segment.innerHTML = '<button type="button" class="execution-summary-header" aria-expanded="false" aria-controls="' + id + '">' +
        '<span class="execution-summary-caret" aria-hidden="true">▸</span><strong>执行过程</strong>' +
        '<span class="execution-summary-counts">' + this.escapeHtml(summaryParts.join(' · ')) + '</span>' +
        '<span class="execution-summary-status ' + (counts.error ? 'has-error' : '') + '">' + this.escapeHtml(headerStatus) + '</span></button>' +
        '<div class="execution-summary-body" id="' + id + '" hidden>' +
        '<div class="execution-summary-toolbar"><input type="search" class="execution-summary-search" ' +
        'placeholder="搜索操作、文件、技能或任务名称……" aria-label="搜索执行过程" /></div>' +
        '<div class="execution-summary-list" role="list"></div>' +
        '<div class="execution-summary-more-zone"></div></div>';

    // 展开状态按消息稳定标识持久化，刷新后恢复用户上次的选择；
    // 缺少稳定标识（无 createdAt）时不持久化，避免不同消息共享同一状态键
    const messageEl = container.closest('.message');
    const prefKey = (messageEl && messageEl.dataset && messageEl.dataset.createdAt)
        ? 'execseg:' + messageEl.dataset.createdAt : '';
    let userToggledOpen = false;

    const body = segment.querySelector('.execution-summary-body');
    const listEl = body.querySelector('.execution-summary-list');
    const searchInput = body.querySelector('.execution-summary-search');
    const moreZone = body.querySelector('.execution-summary-more-zone');
    normalized.sort((a, b) => Number(a.sequence || a.timestamp || 0) - Number(b.sequence || b.timestamp || 0));
    const PAGE_SIZE = 10;
    let visibleCount = PAGE_SIZE;
    let openDetailRow = null;

    const closeOpenDetail = () => {
        if (openDetailRow) {
            openDetailRow.detail.hidden = true;
            openDetailRow.toggle.setAttribute('aria-expanded', 'false');
            openDetailRow.row.classList.remove('expanded');
            openDetailRow = null;
        }
    };

    const matchesFilter = (event, query) => {
        if (!query) return true;
        const haystack = [event.label, event.argsSummary, event.resultSummary, kindOf(event)]
            .concat(String(event.activityId || '')).join(' ').toLowerCase();
        return haystack.includes(query);
    };

    const buildRow = (event, index) => {
        const row = document.createElement('div');
        row.className = 'execution-event-row';
        row.setAttribute('role', 'listitem');
        const status = String(event.status || 'UNKNOWN').toUpperCase();
        const statusText = kindOf(event) === 'skill' && event.semanticPhase === 'guidance_loaded'
            ? '指引已加载'
            : (this.subagentStateMeta(status).label || '结果未记录');
        const icon = kindIcons[kindOf(event)] || '⚙';
        const model = event.providerName || event.actualModel
            ? '<div><span>实际模型</span><pre>' + this.escapeHtml([event.providerName, event.actualModel].filter(Boolean).join(' / ')) + '</pre></div>' : '';
        const attempt = event.attemptId || event.retryOf
            ? '<div><span>尝试</span><pre>' + this.escapeHtml([event.attemptId, event.retryOf ? '重试自 ' + event.retryOf : ''].filter(Boolean).join(' · ')) + '</pre></div>' : '';
        const detailId = event.activityId && !String(event.activityId).startsWith('legacy-') ? String(event.activityId) : '';
        row.innerHTML = '<button type="button" class="execution-event-toggle" aria-expanded="false"><span class="execution-event-index">' +
            String(index + 1).padStart(2, '0') + '</span><span class="execution-event-icon">' + icon + '</span><span class="execution-event-label">' +
            this.escapeHtml(event.label || '执行活动') + '</span><span class="execution-event-status ' + (status === 'SUCCEEDED' ? 'success' : status === 'RUNNING' ? 'running' : status === 'UNKNOWN' ? 'unknown' : 'error') + '">' +
            this.escapeHtml(statusText) + '</span><span class="execution-event-caret">▸</span></button>' +
            '<div class="execution-event-detail" hidden>' +
            (event.argsSummary ? '<div><span>参数</span><pre>' + this.escapeHtml(event.argsSummary) + '</pre></div>' : '') + model + attempt +
            '<div><span>结果</span><pre class="execution-event-result">' + this.escapeHtml(event.resultSummary || '结果未记录') + '</pre>' +
            (detailId && (String(event.resultSummary || '').length >= 480 || kindOf(event) === 'tool' || kindOf(event) === 'skill')
                ? '<button type="button" class="execution-event-full-output" data-activity-id="' + this.escapeHtml(detailId) + '">查看完整输出</button>' : '') +
            '</div></div>';
        const toggle = row.querySelector('.execution-event-toggle');
        const detail = row.querySelector('.execution-event-detail');
        const fullOutput = row.querySelector('.execution-event-full-output');
        if (fullOutput) {
            fullOutput.addEventListener('click', async (clickEvent) => {
                clickEvent.stopPropagation();
                const offset = Number(fullOutput.dataset.offset || 0);
                fullOutput.disabled = true;
                try {
                    const params = new URLSearchParams({ offset: String(offset), limit: '4000' });
                    const response = await this.authFetch('/api/sessions/' + encodeURIComponent(this.chatSessionId) +
                        '/execution-details/' + encodeURIComponent(detailId) + '?' + params);
                    if (!response.ok) throw new Error('详情不可用');
                    const page = await response.json();
                    const result = row.querySelector('.execution-event-result');
                    result.textContent = offset === 0 ? (page.content || '') : result.textContent + (page.content || '');
                    if (page.nextOffset >= 0) {
                        fullOutput.dataset.offset = String(page.nextOffset);
                        fullOutput.textContent = '继续加载完整输出';
                        fullOutput.disabled = false;
                    } else fullOutput.remove();
                } catch (_) {
                    fullOutput.textContent = '完整输出暂不可用';
                    fullOutput.disabled = false;
                }
            });
        }
        toggle.addEventListener('click', () => {
            const open = detail.hidden;
            if (open) {
                closeOpenDetail();
                detail.hidden = false;
                toggle.setAttribute('aria-expanded', 'true');
                row.classList.add('expanded');
                openDetailRow = { row, toggle, detail };
            } else {
                detail.hidden = true;
                toggle.setAttribute('aria-expanded', 'false');
                row.classList.remove('expanded');
                if (openDetailRow && openDetailRow.row === row) openDetailRow = null;
            }
        });
        return row;
    };

    const renderList = () => {
        const query = (searchInput.value || '').trim().toLowerCase();
        const filtered = normalized.filter(event => matchesFilter(event, query));
        closeOpenDetail();
        listEl.textContent = '';
        const slice = filtered.slice(0, visibleCount);
        slice.forEach((event, index) => listEl.appendChild(buildRow(event, index)));
        moreZone.textContent = '';
        if (filtered.length === 0) {
            const empty = document.createElement('div');
            empty.className = 'execution-summary-empty';
            empty.textContent = query ? '没有匹配的操作' : '没有可显示的执行活动';
            moreZone.appendChild(empty);
        }
        const hasMore = filtered.length > visibleCount;
        if (hasMore) {
            const more = document.createElement('button');
            more.type = 'button';
            more.className = 'execution-summary-more';
            more.textContent = '已显示 ' + visibleCount + ' 条 / 共 ' + filtered.length + ' 条 · 再显示 ' +
                Math.min(PAGE_SIZE, filtered.length - visibleCount) + ' 条';
            more.addEventListener('click', () => { visibleCount += PAGE_SIZE; renderList(); });
            moreZone.appendChild(more);
        }
    };
    searchInput.addEventListener('input', () => { visibleCount = PAGE_SIZE; renderList(); });
    renderList();

    const header = segment.querySelector('.execution-summary-header');
    const setOpen = open => {
        body.hidden = !open;
        header.setAttribute('aria-expanded', open ? 'true' : 'false');
        segment.classList.toggle('expanded', open);
        segment.querySelector('.execution-summary-caret').textContent = open ? '▾' : '▸';
        if (userToggledOpen && prefKey) this.executionExpandPref(prefKey, open);
    };
    header.addEventListener('click', () => {
        userToggledOpen = true;
        setOpen(body.hidden);
    });
    container.appendChild(segment);
    // 仅当用户此前主动展开过该段时恢复展开；首次查看默认收起
    if (prefKey && this.executionExpandPref(prefKey)) setOpen(true);
};

    /**
     * 渲染协同过程的多 Agent 对话时间线。
     * 在 collaborate 工具卡片下方展示各 Agent 的逐轮发言，
     * 使用不同颜色区分不同角色，支持折叠/展开。
     *
     * @param {HTMLElement} container - 消息容器
     * @param {Object} detail - 协同详情 { mode, goal, participants, agentMessages, metrics, ... }
     */
GLaDOSConsole.prototype.appendCollaborationTimeline = function (container, detail) {
        const timeline = document.createElement('div');
        timeline.className = 'collaboration-timeline';

        const agentMessages = detail.agentMessages || [];
        const participants = detail.participants || [];
        const mode = detail.mode || '';
        const totalRounds = detail.totalRounds || 0;

        // 为每个参与者分配颜色
        const roleColors = ['#6366f1', '#ec4899', '#f59e0b', '#10b981', '#8b5cf6', '#ef4444'];
        const roleColorMap = {};
        participants.forEach((name, index) => {
            roleColorMap[name] = roleColors[index % roleColors.length];
        });

        // 标题栏（可折叠）
        const headerHtml = `
            <div class="collab-timeline-header" data-app-action="toggle-parent-class" data-app-target="collapsed">
                <span class="collab-timeline-icon">🤝</span>
                <span class="collab-timeline-title">协同过程 · ${this.escapeHtml(mode)} · ${totalRounds} 轮</span>
                <span class="collab-timeline-participants">${participants.map(p =>
                    `<span class="collab-participant-tag" style="background:${roleColorMap[p] || '#6366f1'}20;color:${roleColorMap[p] || '#6366f1'}">${this.escapeHtml(p)}</span>`
                ).join('')}</span>
                <span class="collab-timeline-toggle">▼</span>
            </div>
        `;

        // 对话消息列表
        let messagesHtml = '<div class="collab-timeline-body">';
        for (const msg of agentMessages) {
            const role = msg.agentRole || msg.agentId || '未命名智能体';
            const color = roleColorMap[role] || '#6366f1';
            const content = msg.content || '';
            // 使用 marked 渲染 Markdown（如果可用）
            const renderedContent = (typeof marked !== 'undefined')
                ? marked.parse(content)
                : this.escapeHtml(content).replace(/\n/g, '<br>');

            messagesHtml += `
                <div class="collab-message">
                    <div class="collab-message-role" style="color:${color}">
                        <span class="collab-role-dot" style="background:${color}"></span>
                        ${this.escapeHtml(role)}
                    </div>
                    <div class="collab-message-content">${renderedContent}</div>
                </div>
            `;
        }
        messagesHtml += '</div>';

        timeline.innerHTML = headerHtml + messagesHtml;
        container.appendChild(timeline);
};

/**
 * 后台任务投影：拉取任务列表并合并执行轨迹。
 *
 * <p>只负责数据层：结果交给本轮执行状态栏统一聚合、去重与渲染，
 * 避免同一个 taskId 在状态栏和独立任务卡片里重复出现。</p>
 *
 * @param {{render?: boolean}} [options] render=false 时不主动触发渲染（由状态栏统一合并渲染）
 */
GLaDOSConsole.prototype.refreshSubagentTasks = async function (options) {
    const opts = options || {};
    const turnState = typeof this.ensureTurnStatusState === 'function'
        ? this.ensureTurnStatusState() : null;
    this._subagentEventCursors = this._subagentEventCursors || Object.create(null);
    this._subagentEventCache = this._subagentEventCache || Object.create(null);
    this._lastSubagentTasks = this._lastSubagentTasks || [];
    try {
        const response = await this.authFetch('/api/subagents', { cache: 'no-store', suppressNetworkError: true });
        if (!response.ok) throw new Error('任务状态暂时不可用');
        const summaries = await response.json();
        const tasks = Array.isArray(summaries) ? summaries : [];
        this._lastSubagentTasks = tasks;
        if (turnState) turnState.taskError = null;
        if (!tasks.length) {
            this.applyTurnStatusTaskSnapshot([]);
            if (opts.render !== false) this.scheduleTurnStatusRender();
            return;
        }

        const terminalStates = this.subagentTerminalStates();
        const details = await Promise.all(tasks.map(async summary => {
            const taskId = String(summary.taskId || '');
            let events = this._subagentEventCache[taskId] || [];
            try {
                const eventResponse = await this.authFetch('/api/subagents/' + encodeURIComponent(taskId) +
                    '/events?since=' + encodeURIComponent(this._subagentEventCursors[taskId] || 0), {
                    cache: 'no-store', suppressNetworkError: true
                });
                if (eventResponse.ok) {
                    const incoming = await eventResponse.json();
                    if (Array.isArray(incoming)) {
                        const merged = new Map(events.map(event => [Number(event.sequence || 0), event]));
                        incoming.forEach(event => merged.set(Number(event.sequence || 0), event));
                        events = Array.from(merged.values()).sort((a, b) => Number(a.sequence || 0) - Number(b.sequence || 0));
                        if (events.length) this._subagentEventCursors[taskId] = Number(events[events.length - 1].sequence || 0);
                        this._subagentEventCache[taskId] = events;
                    }
                }
                if (terminalStates.includes(summary.state)) {
                    const detailResponse = await this.authFetch('/api/subagents/' + encodeURIComponent(taskId), {
                        cache: 'no-store', suppressNetworkError: true
                    });
                    if (detailResponse.ok) {
                        const detail = await detailResponse.json();
                        if (Array.isArray(detail.events) && detail.events.length) {
                            const merged = new Map(events.map(event => [Number(event.sequence || 0), event]));
                            detail.events.forEach(event => merged.set(Number(event.sequence || 0), event));
                            events = Array.from(merged.values()).sort((a, b) => Number(a.sequence || 0) - Number(b.sequence || 0));
                            this._subagentEventCursors[taskId] = Number(events[events.length - 1].sequence || 0);
                            this._subagentEventCache[taskId] = events;
                        }
                        return Object.assign({}, summary, detail, { events });
                    }
                }
                return Object.assign({}, summary, { events });
            } catch (_) { return summary; }
        }));
        this._lastSubagentTaskDetails = details;
        this.applyTurnStatusTaskSnapshot(details);
        if (opts.render !== false) this.scheduleTurnStatusRender();
    } catch (error) {
        // 查询失败保留已知状态，状态栏只显示“暂时无法刷新”。
        GLaDOSLogger.warn('Failed to refresh subagent tasks:', error);
        if (turnState) turnState.taskError = '后台任务暂时无法刷新';
        if (opts.render !== false) this.scheduleTurnStatusRender();
    }
};

/** 子代理任务的终态集合：终态一旦产生不可被后续刷新改回运行中。 */
GLaDOSConsole.prototype.subagentTerminalStates = function () {
    return ['SUCCEEDED', 'FAILED', 'CANCELLED', 'TIMED_OUT', 'REJECTED', 'RECOVERY_REQUIRED'];
};

/**
 * 子代理执行阶段（phase，后端细分动作）到中文文案的映射。
 *
 * phase 描述任务当前执行到哪一步（请求模型、模型已响应、调用工具…），
 * 与 state 是两套维度；状态栏与消息卡片共用，避免同一阶段一处中文一处英文。
 * 未收录的阶段回退为原始值，避免丢失信息。
 */
GLaDOSConsole.prototype.subagentPhaseLabel = function (phase) {
    const phaseText = {
        queued: '排队中', starting: '启动中', executing: '执行中',
        model_request: '等待模型响应', model_response: '模型已响应',
        tool_start: '调用工具', tool_end: '工具已返回',
        cancelling: '取消中', cancelled: '已取消', completed: '已完成', failed: '失败',
        execution_timeout: '执行超时', execution_timeout_stopping: '超时停止中',
        queue_timeout: '排队超时', budget_exceeded: '超出预算',
        quota_rejected: '配额不足', rejected: '已拒绝', recovery_required: '待人工确认',
        heartbeat: '运行中', unknown: ''
    };
    const key = String(phase || '');
    return phaseText[key] || (key || '');
};

/**
 * 状态 + 阶段合并为一行展示文案：阶段与状态同义时不重复（如 SUCCEEDED/completed）。
 */
GLaDOSConsole.prototype.subagentStatePhaseText = function (state, phase) {
    const meta = this.subagentStateMeta(state);
    const phaseLabel = this.subagentPhaseLabel(phase);
    return phaseLabel && phaseLabel !== meta.label ? meta.label + ' · ' + phaseLabel : meta.label;
};

/**
 * 子代理任务状态到展示语义的唯一映射（状态栏与任务投影共用，避免同一状态两种说法）。
 *
 * @returns {{label: string, icon: string, tone: string, terminal: boolean, retryable: boolean}}
 */
GLaDOSConsole.prototype.subagentStateMeta = function (state) {
    const statusText = {
        QUEUED: '排队中', STARTING: '启动中', RUNNING: '执行中', CANCELLING: '取消中',
        TIMING_OUT: '超时停止中',
        SUCCEEDED: '已完成', FAILED: '失败', CANCELLED: '已取消', TIMED_OUT: '已超时',
        REJECTED: '已拒绝', RECOVERY_REQUIRED: '待人工确认', UNKNOWN: '状态未知'
    };
    const icons = {
        QUEUED: '○', STARTING: '◐', RUNNING: '●', CANCELLING: '◌', TIMING_OUT: '◌',
        SUCCEEDED: '✓', FAILED: '✕', CANCELLED: '⊘', TIMED_OUT: '⏱',
        REJECTED: '⛔', RECOVERY_REQUIRED: '!'
    };
    const tones = {
        QUEUED: 'queued', STARTING: 'running', RUNNING: 'running', CANCELLING: 'running',
        TIMING_OUT: 'running',
        SUCCEEDED: 'success', FAILED: 'error', CANCELLED: 'error', TIMED_OUT: 'error',
        REJECTED: 'error', RECOVERY_REQUIRED: 'warning'
    };
    const key = String(state || '');
    const terminal = this.subagentTerminalStates().includes(key);
    return {
        label: statusText[key] || (key || '未知状态'),
        icon: icons[key] || '•',
        tone: tones[key] || 'queued',
        terminal: terminal,
        retryable: ['FAILED', 'CANCELLED', 'TIMED_OUT', 'REJECTED', 'RECOVERY_REQUIRED'].includes(key)
    };
};

GLaDOSConsole.prototype.handleSubagentTaskAction = async function (action, taskId) {
    if (!taskId) return;
    try {
        let response;
        if (action === 'cancel') {
            response = await this.authFetch('/api/subagents/' + encodeURIComponent(taskId) + '/cancel', { method: 'POST' });
        } else if (action === 'retry') {
            const task = (this._lastSubagentTasks || []).find(item => String(item.taskId) === String(taskId));
            const recoveryConfirmed = task && task.state === 'RECOVERY_REQUIRED'
                ? await this.customConfirm(
                    '该任务在服务重启时未确认终态。请先核查任务是否已经产生外部副作用，并确认本次重试安全且具备幂等性。普通只读任务同样需要完成这一步人工确认。',
                    '确认恢复任务', '确认后重试', '取消')
                : false;
            if (task && task.state === 'RECOVERY_REQUIRED' && !recoveryConfirmed) return;
            const key = window.crypto && crypto.randomUUID ? crypto.randomUUID() : String(Date.now()) + '-' + Math.random();
            response = await this.authFetch('/api/subagents/' + encodeURIComponent(taskId) + '/retry', {
                method: 'POST', headers: { 'Content-Type': 'application/json' },
                body: JSON.stringify({ idempotencyKey: key, recoveryConfirmed })
            });
        }
        if (response && !response.ok) {
            const body = await response.json().catch(() => ({}));
            this.showToast(body.error || '后台任务操作失败', 'error');
        }
        this.refreshSubagentTasks();
    } catch (error) {
        this.showToast('后台任务操作失败：' + error.message, 'error');
    }
};

    /**
     * 加载左侧历史聊天会话列表，按天分组折叠显示
     */
GLaDOSConsole.prototype.loadChatSessions = async function () {
        try {
            // ARC-02：会话列表是聊天页的页面级读请求，离页/重复进入时按 key 作废。
            const [sessionsResponse, channelsResponse] = await Promise.all([
                this.guardedRequest('chat:sessions', '/api/sessions'),
                this.guardedRequest('chat:channels', '/api/channels')
            ]);
            if (!sessionsResponse) return;
            const sessions = await sessionsResponse.json();
            const legacyMigrations = [];
            this.sessionPreferences = new Map();
            sessions.forEach(session => {
                const preference = {
                    starred: session.starred === true,
                    pinned: session.pinned === true
                };
                this.sessionPreferences.set(session.key, preference);

                // Migrate the pre-server flags once per session. The server's
                // explicit preference always wins after it has been created.
                if (session.preferenceConfigured === true) {
                    localStorage.removeItem('glados_star_' + session.key);
                    localStorage.removeItem('glados_pin_' + session.key);
                    return;
                }
                const legacy = {};
                if (localStorage.getItem('glados_star_' + session.key) === 'true') legacy.starred = true;
                if (localStorage.getItem('glados_pin_' + session.key) === 'true') legacy.pinned = true;
                if (Object.keys(legacy).length > 0) {
                    legacyMigrations.push(this.updateSessionPreference(session.key, legacy)
                        .then(updated => {
                            this.sessionPreferences.set(session.key, {
                                starred: updated.starred === true,
                                pinned: updated.pinned === true
                            });
                            localStorage.removeItem('glados_star_' + session.key);
                            localStorage.removeItem('glados_pin_' + session.key);
                        }));
                }
            });
            if (legacyMigrations.length > 0) await Promise.allSettled(legacyMigrations);
            const channels = channelsResponse.ok ? await channelsResponse.json() : [];
            this.botChannelEntries = this.buildBotChannelEntries(sessions, channels);
            const activeBotEntry = this.botChannelEntries.find(entry => entry.sessionKey === this.chatSessionId);
            if (activeBotEntry) {
                this.botChannelContext = {
                    channel: activeBotEntry.channel,
                    target: activeBotEntry.target || '',
                    enabled: activeBotEntry.enabled === true,
                    sessionKey: activeBotEntry.sessionKey
                };
            } else if (String(this.chatSessionId || '').startsWith('web:')) {
                this.botChannelContext = null;
            }
            
            // 只显示 web: 开头的会话，按时间戳降序排列
            const webSessions = sessions
                .filter(s => s.key.startsWith('web:'))
                .sort((a, b) => {
                    const tsA = parseInt(a.key.substring(4)) || 0;
                    const tsB = parseInt(b.key.substring(4)) || 0;
                    return tsB - tsA;
                });
            // 会话元数据索引：专家团分组使用（§7.2）
            this._sessionMetaByKey = new Map(sessions.map(s => [s.key, s.metadata || null]));
            const isExpertSession = (s) => {
                const meta = this._sessionMetaByKey.get(s.key);
                return !!(meta && (meta.conversationGroup === 'expert_team' || meta.expertId));
            };
            // §7.2：绑定 expertId 的 Web 会话 → 专家团分组；置顶/日期分组只放普通会话
            const expertSessions = webSessions.filter(isExpertSession);
            const normalWebSessions = webSessions.filter(s => !isExpertSession(s));

            // 分离置顶和非置顶
            const pinned = normalWebSessions.filter(s => this.isSessionPinned(s.key));
            const unpinned = normalWebSessions.filter(s => !this.isSessionPinned(s.key));
            // 置顶按时间倒排
            pinned.sort((a, b) => {
                const tsA = parseInt(a.key.substring(4)) || 0;
                const tsB = parseInt(b.key.substring(4)) || 0;
                return tsB - tsA;
            });

            const historyDiv = document.getElementById('chatHistory');
            if (webSessions.length === 0 && this.botChannelEntries.length === 0) {
                historyDiv.innerHTML = '<div class="chat-history-empty">暂无对话历史</div>';
                this.syncBotChannelHistoryPolling();
                return;
            }

            function renderSessionItem(s, app, titleOverride) {
                const isActive = s.key === app.chatSessionId;
                const title = titleOverride || app.getSessionTitle(s.key, s.firstMessage);
                const starred = app.isSessionStarred(s.key);
                const isPinned = app.isSessionPinned(s.key);
                return `
                    <div class="chat-history-item ${isActive ? 'active' : ''}" data-session="${app.escapeHtml(s.key)}"
                         ${app.contextActionAttributes('onSessionContextMenu', [s.key])}>
                        ${isPinned ? '<span class="history-pin" title="已置顶">📌</span>' : ''}
                        <button class="history-star${starred ? ' starred' : ''}" ${app.actionAttributes('toggleStarSession', [s.key], { stopPropagation: true })} title="收藏">${starred ? '⭐' : '☆'}</button>
                        <span class="history-title">${app.escapeHtml(title)}</span>
                        <button class="history-delete" ${app.actionAttributes('deleteChatSession', [s.key], { stopPropagation: true })} title="删除">×</button>
                    </div>
                `;
            }

            let html = '';

            // BOT通道是固定系统分组：永远置于普通 Web 对话之前，不能改名、收藏或删除。
            if (this.botChannelEntries.length > 0) {
                html += '<div class="chat-history-group bot-channel-group" data-group-date="BOT通道">'
                    + '<div class="chat-history-group-header bot-channel-group-header">'
                    + '<span class="group-date-label"><span class="group-icon">📡</span>BOT通道</span>'
                    + '<span class="bot-channel-fixed-label">固定</span></div>'
                    + '<div class="chat-history-group-items">'
                    + this.botChannelEntries.map(entry => this.renderBotChannelItem(entry)).join('')
                    + '</div></div>';
            }

            // 专家团分组（§7）：与 BOT通道 平级，绑定专家身份的 Web 会话自动归入；
            // 为空时不强制显示（§7.3），折叠状态与普通分组共用同一恢复机制。
            if (expertSessions.length > 0) {
                html += '<div class="chat-history-group expert-team-group" data-group-date="✦ 专家团">'
                    + '<div class="chat-history-group-header" data-app-action="toggle-parent-class" data-app-target="collapsed">'
                    + '<span class="group-date-label"><span class="group-icon">✦</span>专家团</span>'
                    + '<span class="group-arrow">▾</span></div>'
                    + '<div class="chat-history-group-items">'
                    + expertSessions.map(s => {
                        const meta = this._sessionMetaByKey.get(s.key) || {};
                        const expertName = meta.expertNameSnapshot || '';
                        // 验收 §3 P1：服务端已持久化标题时直接用它，不再拼专家名前缀——
                        // 否则用户重命名过的标题会被再拼一次"专家名 · "，出现重复前缀。
                        // 没有服务端标题时按 §7.4 回退到"专家名称快照 · 首条消息摘要"
                        //（专家删除后快照仍在，历史标题不受影响）。
                        const serverTitle = meta.title ? String(meta.title).trim() : '';
                        const title = serverTitle || (expertName
                            ? expertName + ' · ' + this.getSessionTitle(s.key, s.firstMessage)
                            : this.getSessionTitle(s.key, s.firstMessage));
                        return renderSessionItem(s, this, title);
                    }).join('')
                    + '</div></div>';
            }

            // 置顶分组（始终展开）
            if (pinned.length > 0) {
                html += '<div class="chat-history-group" data-group-date="📌 置顶">'
                    + '<div class="chat-history-group-header" data-app-action="toggle-parent-class" data-app-target="collapsed">'
                    + '<span class="group-date-label"><span class="group-icon">📌</span>置顶</span>'
                    + '<span class="group-arrow">▾</span></div>'
                    + '<div class="chat-history-group-items">'
                    + pinned.map(s => renderSessionItem(s, this)).join('')
                    + '</div></div>';
            }

            // 按天分组（key 格式 web:<timestamp>）
            const todayLabel = this.formatDateLabel(new Date());
            const groups = new Map();
            for (const session of unpinned) {
                const timestamp = parseInt(session.key.substring(4)) || 0;
                const dateLabel = timestamp ? this.formatDateLabel(new Date(timestamp)) : '未知日期';
                if (!groups.has(dateLabel)) groups.set(dateLabel, []);
                groups.get(dateLabel).push(session);
            }

            for (const [dateLabel, groupSessions] of groups) {
                const isToday = dateLabel === todayLabel;
                const collapsedClass = isToday ? '' : 'collapsed';
                const icon = dateLabel === '今天' ? '⚡' : dateLabel === '昨天' ? '🌙' : '🗓';
                html += '<div class="chat-history-group ' + collapsedClass + '" data-group-date="' + this.escapeHtml(dateLabel) + '">'
                    + '<div class="chat-history-group-header" data-app-action="toggle-parent-class" data-app-target="collapsed">'
                    + '<span class="group-date-label"><span class="group-icon">' + icon + '</span>' + this.escapeHtml(dateLabel) + '</span>'
                    + '<span class="group-arrow">▾</span></div>'
                    + '<div class="chat-history-group-items">'
                    + groupSessions.map(s => renderSessionItem(s, this)).join('')
                    + '</div></div>';
            }
            // 恢复之前的折叠状态（避免切换 session 时分组被重置折叠）
            const previousCollapsedGroups = new Set(
                [...historyDiv.querySelectorAll('.chat-history-group.collapsed')]
                    .map(el => el.dataset.groupDate)
            );

            historyDiv.innerHTML = html;

            // 有历史状态时按历史状态恢复，否则保持渲染时的默认状态（今天展开，其他折叠）
            if (previousCollapsedGroups.size > 0 || historyDiv.querySelectorAll('.chat-history-group').length > 0) {
                historyDiv.querySelectorAll('.chat-history-group').forEach(groupEl => {
                    const groupDate = groupEl.dataset.groupDate;
                    if (previousCollapsedGroups.has(groupDate)) {
                        groupEl.classList.add('collapsed');
                    } else if (previousCollapsedGroups.size > 0) {
                        groupEl.classList.remove('collapsed');
                    }
                });
            }

            // 自动展开包含当前活跃会话的分组
            var activeItem = historyDiv.querySelector('.chat-history-item.active');
            if (activeItem) {
                var activeGroup = activeItem.closest('.chat-history-group');
                if (activeGroup) {
                    activeGroup.classList.remove('collapsed');
                }
                // 滚动到活跃项可见
                activeItem.scrollIntoView({ block: 'nearest' });
            }

            // 绑定点击事件
            historyDiv.querySelectorAll('.chat-history-item').forEach(item => {
                item.addEventListener('click', () => {
                    const sessionKey = item.dataset.session;
                    if (item.dataset.botChannel) {
                        this.switchBotChannel(item.dataset.botChannel, item.dataset.botTarget || '',
                            item.dataset.botEnabled === 'true', sessionKey);
                    } else {
                        this.switchChatSession(sessionKey);
                    }
                });
                if (item.dataset.botChannel) {
                    item.addEventListener('contextmenu', (event) => {
                        event.preventDefault();
                        event.stopPropagation();
                        this.onBotChannelContextMenu(event, item.dataset.botChannel);
                    });
                }
            });

            // 搜索框固定在“新建对话”下方，历史列表单独滚动
            let searchBox = document.getElementById('chatHistorySearch');
            if (!searchBox) {
                searchBox = document.createElement('input');
                searchBox.id = 'chatHistorySearch';
                searchBox.className = 'chat-history-search';
                searchBox.type = 'search';
                searchBox.placeholder = '搜索历史对话';
                searchBox.setAttribute('aria-label', '搜索历史对话');
            }
            if (searchBox.dataset.bound !== 'true') {
                searchBox.dataset.bound = 'true';
                searchBox.oninput = function () { app.filterChatSessions(this.value); };
            }
            const historyControls = document.getElementById('chatHistoryControls') || historyDiv.parentElement;
            if (searchBox.parentElement !== historyControls) historyControls.appendChild(searchBox);
            this.syncBotChannelHistoryPolling();
        } catch (error) {
            GLaDOSLogger.error('Failed to load chat sessions:', error);
        }
};

GLaDOSConsole.prototype.buildBotChannelEntries = function (sessions, channels) {
    const entries = new Map();
    (Array.isArray(channels) ? channels : []).forEach(channel => {
        const name = String(channel.name || '').trim();
        if (!name) return;
        entries.set(name, {
            channel: name, enabled: channel.enabled === true,
            sessionKey: '', target: '', historical: false, updated: 0
        });
    });

    (Array.isArray(sessions) ? sessions : [])
        .filter(session => session && session.protected === true && session.channel)
        .forEach(session => {
            const name = String(session.channel);
            const current = entries.get(name);
            if (!current || Number(session.updated || 0) >= current.updated) {
                entries.set(name, {
                    channel: name,
                    enabled: current ? current.enabled : false,
                    sessionKey: session.key,
                    target: session.chatId || '',
                    historical: true,
                    updated: Number(session.updated || 0)
                });
            }
        });
    return [...entries.values()]
        .filter(entry => entry.enabled || entry.historical)
        .sort((a, b) => a.channel.localeCompare(b.channel));
};

GLaDOSConsole.prototype.renderBotChannelItem = function (entry) {
    const active = entry.sessionKey === this.chatSessionId;
    const disabled = !entry.enabled;
    const status = disabled ? '（已禁用）' : (entry.historical ? '' : '（未建立会话）');
    // BOT通道会话不承载专家身份（§7.2 修订）：条目不再展示专家徽标。
    return `<div class="chat-history-item bot-channel-item ${active ? 'active' : ''} ${disabled ? 'bot-channel-disabled' : ''}"
                 data-session="${this.escapeHtml(entry.sessionKey)}"
                 data-bot-channel="${this.escapeHtml(entry.channel)}"
                 data-bot-target="${this.escapeHtml(entry.target || '')}"
                 data-bot-enabled="${entry.enabled ? 'true' : 'false'}"
                 title="${disabled ? '通道已禁用，历史仍保留' : '通过此通道与外部会话通信'}">
                 <span class="bot-channel-icon">${disabled ? '◌' : '◉'}</span>
                 <span class="history-title">${this.escapeHtml(entry.channel)}${status}</span>
                 <span class="bot-channel-lock" title="BOT通道会话不可删除或改名">🔒</span>
            </div>`;
};

GLaDOSConsole.prototype.switchBotChannel = async function (channel, target, enabled, sessionKey) {
    if (!sessionKey) {
        // 外部消息不会主动刷新 Web 控制台。点击旧的“未建立会话”条目时，
        // 先重新读取一次真实会话，避免把页面初始状态误认为当前状态。
        await this.loadChatSessions();
        const refreshedEntry = (this.botChannelEntries || [])
            .find(entry => entry.channel === channel && entry.sessionKey);
        if (!refreshedEntry) {
            this.showToast('该 BOT 通道尚无外部会话，请先从外部通道发起一条消息', 'warning');
            return;
        }
        target = refreshedEntry.target || '';
        enabled = refreshedEntry.enabled === true;
        sessionKey = refreshedEntry.sessionKey;
    }
    this.botChannelContext = { channel, target: target || '', enabled: enabled === true, sessionKey };
    // PPO-06：切通道等于切会话，同样作废在途/待确认的优化。
    this.invalidatePromptOptimize();
    this.chatSessionId = sessionKey;
    localStorage.setItem('glados_chat_session', this.chatSessionId);
    // BOT 通道会话不绑定专家：进入时隐藏角色入口（§7.2 修订）
    this.syncChatRoleAvailability();
    if (!this.isCurrentSessionTaskRunning()) {
        this.resetChatSendButton();
        document.getElementById('runningTaskBanner')?.remove();
        this.removeStreamingResponsePreview();
    }
    this.loadChatHistory();
    this.loadChatSessions();
};

GLaDOSConsole.prototype.onBotChannelContextMenu = function (event, channel) {
    this.showContextMenu(event, [
        {
            label: '🆕 开始新会话',
            icon: '',
            onClick: () => this.startNewBotChannelSession(channel)
        }
    ]);
};

GLaDOSConsole.prototype.startNewBotChannelSession = async function (channel) {
    const confirmed = await this.customConfirm(
        `开始 ${channel} 新会话？这会清空该 BOT 通道的全部历史会话，操作不可撤销。`,
        '开始新会话', '清空并开始', '取消');
    if (!confirmed) return;

    const previousContext = this.botChannelContext
        && this.botChannelContext.channel === channel
        ? { ...this.botChannelContext } : null;
    try {
        const response = await this.authFetch('/api/sessions/reset-channel', {
            method: 'POST',
            headers: { 'Content-Type': 'application/json' },
            body: JSON.stringify({ channel })
        });
        const result = await response.json();
        if (!response.ok) {
            this.showToast(result.error || 'BOT 通道新会话启动失败', 'error');
            return;
        }

        if (previousContext) {
            this.botChannelContext = previousContext;
            this.chatSessionId = previousContext.sessionKey;
            localStorage.setItem('glados_chat_session', this.chatSessionId);
        }
        this._botHistoryRefreshSignature = '';
        await this.loadChatHistory();
        await this.loadChatSessions();
        this.showToast(`${channel} 已清空历史并开始新会话`, 'success');
    } catch (error) {
        this.showToast('BOT 通道新会话启动失败：' + error.message, 'error');
    }
};

    /**
     * 将 Date 格式化为日期分组标签，统一使用中文日期。
     */
GLaDOSConsole.prototype.formatDateLabel = function (date) {
        if (!(date instanceof Date) || Number.isNaN(date.getTime())) return '未知日期';
        const today = new Date();
        const todayStr = `${today.getFullYear()}/${today.getMonth() + 1}/${today.getDate()}`;
        const dateStr = `${date.getFullYear()}/${date.getMonth() + 1}/${date.getDate()}`;
        if (dateStr === todayStr) return '今天';
        const yesterday = new Date(today);
        yesterday.setDate(today.getDate() - 1);
        const yesterdayStr = `${yesterday.getFullYear()}/${yesterday.getMonth() + 1}/${yesterday.getDate()}`;
        if (dateStr === yesterdayStr) return '昨天';
        return dateStr;
};

    /**
     * 从会话 key 和 firstMessage 提取标题。
     * 优先级：localStorage 缓存的用户首条消息 > 后端返回的 firstMessage > 降级显示时间
     */
GLaDOSConsole.prototype.extractChatTitle = function (key, firstMessage) {
        // 优先读 localStorage 中缓存的首条用户消息（服务重启后后端内存丢失时的兜底）
        const cachedTitle = localStorage.getItem(`glados_title_${key}`);
        if (cachedTitle && cachedTitle.trim()) {
            return cachedTitle.trim();
        }
        if (firstMessage && firstMessage.trim()) {
            return firstMessage.trim();
        }
        // 降级：从时间戳生成友好的时间字符串
        if (key.startsWith('web:')) {
            const timestamp = key.substring(4);
            if (/^\d+$/.test(timestamp)) {
                const date = new Date(parseInt(timestamp));
                return date.toLocaleString([], {
                    month: 'numeric', day: 'numeric',
                    hour: '2-digit', minute: '2-digit'
                });
            }
            return timestamp === 'default' ? 'Default Chat' : timestamp;
        }
        return key;
};

    /**
     * 切换到指定聊天会话
     */
GLaDOSConsole.prototype.switchChatSession = function (sessionKey) {
        this.exitChatMessageSelectionMode?.();
        // PPO-06：切会话必须让在途/待确认的优化失效并收起对比模态，
        // 否则迟到响应会把上个会话的优化结果盖到新会话的输入框上。
        this.invalidatePromptOptimize();
        this.botChannelContext = null;
        this.syncBotChannelHistoryPolling();
        this.chatSessionId = sessionKey;
        localStorage.setItem('glados_chat_session', this.chatSessionId);
        // 每个会话各自记住本轮模型选择；切回时恢复，新建会话回到环境默认。
        this.restoreChatModelSelection();
        this.renderChatModelControls();
        // 生图模式的产品模式与图像模型选择同样按会话恢复（模式本身是全局偏好）。
        this.restoreChatImageModeSelection();
        this.renderChatImageModeControls();
        // 恢复的模型可能与环境默认不同：思考档位必须跟随恢复后的本轮模型。
        if (typeof this.loadChatReasoningControls === 'function') {
            this.loadChatReasoningControls();
        }
        if (!this.isCurrentSessionTaskRunning()) {
            this.resetChatSendButton();
            document.getElementById('runningTaskBanner')?.remove();
            this.removeStreamingResponsePreview();
        }
        this.loadChatHistory();
        this.loadChatSessions();
        // 切换会话后恢复该会话绑定的专家身份（刷新/切回一致，§5.4）
        this.loadChatRoleControls();
};

    /**
     * 删除聊天会话
     */
GLaDOSConsole.prototype.deleteChatSession = async function (key) {
    if (this.isBotChannelSession(key)) {
        this.showToast('BOT通道会话不能删除', 'warning');
        return;
    }
    if (this.isSessionStarred(key)) {
            this.showToast('⭐ 已收藏的对话不能删除，请先取消收藏', 'warning');
            return;
        }
        if (!await this.customConfirm('确定要删除此对话吗？', '删除对话', '删除', '取消')) return;
        try {
            const response = await this.authFetch(`/api/sessions/${encodeURIComponent(key)}`, { method: 'DELETE' });
            if (!response.ok) {
                const body = await response.json().catch(() => ({}));
                throw new Error(body.error || `删除失败（HTTP ${response.status}）`);
            }
            // 清除该会话缓存的标题
            localStorage.removeItem(`glados_title_${key}`);
            // 如果删除的是当前会话，切换到新会话
            if (key === this.chatSessionId) {
                this.chatSessionId = 'web:default';
                localStorage.setItem('glados_chat_session', this.chatSessionId);
                document.getElementById('chatMessages').innerHTML = this.getWelcomeHtml();
                this.bindQuickPrompts();
            }
            await this.loadChatSessions();
        } catch (error) {
            GLaDOSLogger.error('Failed to delete chat session:', error);
            this.showToast('删除对话失败：' + error.message, 'error');
        }
};

GLaDOSConsole.prototype.isBotChannelSession = function (key) {
    const value = String(key || '');
    return value.startsWith('bot:') ||
        (!value.startsWith('web:') && !value.startsWith('cron-') &&
            !value.startsWith('heartbeat:') && value.includes(':'));
};

    /** 同一个主按钮根据当前状态执行发送、排队或停止。 */
GLaDOSConsole.prototype.sendButtonClick = async function () {
        if (this._stopRequestInFlight) return;
        const input = document.getElementById('chatInput');
        const hasPayload = Boolean((input && input.value.trim()) || this.pendingFiles.length > 0);
        if (this.isCurrentSessionTaskRunning() && !hasPayload) {
            await this.abortCurrentTask();
            return;
        }
        this.sendMessage();
};

GLaDOSConsole.prototype.sendMessage = async function (reasoningOverride, securityOverride, modelOverride, modeOverride) {
        this.exitChatMessageSelectionMode?.();
        // PPO-05：优化对比/进行中时拦截一切发送（含 Enter 直发），中间态不得被当作最终内容提交。
        // 只拦发起优化的那个会话：切换到其他会话后应能照常发送。
        if (this.promptOptimizeBlocksCurrentSession()) {
            this.showToast('请先确认或取消 AI 优化', 'warning');
            return;
        }
        // FR-09.3：AI 生图模式的提交只进入图像服务链路，绝不落到聊天链路；
        // 视频模式（VGI-07）同样只进入视频服务链路，经 /api/video/tasks 任务式提交。
        if ((modeOverride || this.chatMode()) === 'image') {
            await this.sendImageModeMessage();
            return;
        }
        if ((modeOverride || this.chatMode()) === 'video') {
            await this.sendVideoModeMessage();
            return;
        }
        const input = document.getElementById('chatInput');
        const sendBtn = document.getElementById('sendBtn');
        const sessionId = this.chatSessionId;
        const message = input.value.trim();
        const hasFiles = this.pendingFiles.length > 0;
        const botContext = this.botChannelContext;
        const reasoningSelection = reasoningOverride || this.getChatReasoningSelection();
        const securitySelection = securityOverride || this.getChatSecurityRequestSelection();
        const modelSelection = modelOverride || this.getChatModelRequestSelection();

        if (botContext) {
            if (!botContext.enabled) {
                this.showToast('当前 BOT 通道已禁用，只能查看历史对话', 'warning');
                return;
            }
            const target = (botContext.target || '').trim();
            if (!target) {
                this.showToast('当前 BOT 会话没有可用的外部目标', 'warning');
                return;
            }
            botContext.target = target;
        }

        if (this.currentAbortController && !this.isCurrentSessionTaskRunning()) {
            this.showToast('另一个对话正在生成回复，完成后再发送新消息', 'warning');
            return;
        }

        // 如果正在执行中且用户输入了新内容或附件，将消息放入队列等待当前任务完成后自动发送
        if (this.isCurrentSessionTaskRunning() && (message || hasFiles)) {
            // 清空输入框，让用户明确知道消息已被接收
            input.value = '';
            input.style.height = 'auto';
            if (!this._pendingMessageQueue) this._pendingMessageQueue = [];
            this._pendingMessageQueue.push({
                message: message,
                files: this.pendingFiles.slice(),
                reasoningSelection: reasoningSelection,
                securitySelection: securitySelection,
                modelSelection: modelSelection,
                // 排队时记住提交那一刻的产品模式：排队期间切模式不得改变已入队消息的去向。
                mode: this.chatMode(),
                // PPO-06：优化标记随排队项一起快照，出队时恢复，不因排队期间的新输入而错位。
                promptOriginal: this._optimizePendingOptimized ? this._optimizePendingOriginal : null,
                promptOptimized: this._optimizePendingOptimized === true
            });
            this._optimizePendingOptimized = false;
            this._optimizePendingOriginal = null;
            this.clearPendingImages();
            // 在聊天窗口渲染一条带 ⏳ 状态的用户消息气泡，给用户明确反馈
            this.addQueuedMessageBubble(this._pendingMessageQueue[this._pendingMessageQueue.length - 1]);
            this.renderQueuedMessageList();
            this.updateSendButtonMode();
            return;
        }
        // 如果正在执行中且无输入内容和附件（Enter 空消息），不中断，直接忽略
        if (this.isCurrentSessionTaskRunning() && !message && !hasFiles) {
            return;
        }

        if (!message && !hasFiles) return;

        // 全自动模式的风险披露在「勾选」时已确认，发送阶段不再弹窗；
        // 后端 FULL_AUTO 会直接放行可授权请求（身份/完整性硬闸门仍生效）。
        input.value = '';
        input.style.height = 'auto';

        // 记录本次请求开始时间（用于计算响应耗时）
        var requestStartTime = Date.now();
        var turnStatusStarted = false;
        const requestStartedAt = Date.now();

        // 进入运行状态：同一个按钮继续承担排队或停止动作。
        const taskController = new AbortController();
        this.currentAbortController = taskController;
        this.activeChatSessionId = sessionId;
        sendBtn.classList.add('loading');
        sendBtn.classList.remove('queue-ready');
        const taskStatus = document.getElementById('chatTaskStatus');
        if (taskStatus) {
            taskStatus.hidden = false;
            taskStatus.textContent = '正在生成回复。';
        }
        this.updateSendButtonMode();

        const messagesDiv = document.getElementById('chatMessages');
        
        // Remove welcome message
        const welcome = messagesDiv.querySelector('.chat-welcome');
        if (welcome) welcome.remove();

        // 重置当前轮次的 Token 消耗累计和思考过程块
        this._currentTurnTokens = null;
        this._currentThinkingBlock = null;

        // 上传文件并获取文件路径
        let filePaths = [];
        let uploadedAttachments = [];
        if (hasFiles) {
            try {
                const pendingFiles = this.pendingFiles.slice();
                const uploadResp = await this.authFetch('/api/upload', {
                    method: 'POST',
                    headers: { 'Content-Type': 'application/json' },
                    body: JSON.stringify({ images: this.pendingFiles })
                });
                const uploadResult = await uploadResp.json();
                if (!uploadResp.ok) throw new Error(uploadResult.error || '文件上传失败');
                filePaths = uploadResult.files || [];
                uploadedAttachments = uploadResult.attachments || filePaths.map((path, index) => ({
                    path,
                    name: pendingFiles[index]?.name || path.split('/').pop(),
                    type: pendingFiles[index]?.type || ''
                }));
            } catch (err) {
                GLaDOSLogger.error('Failed to upload files:', err);
                input.value = message;
                input.style.height = 'auto';
                if (this.currentAbortController === taskController) {
                    this.currentAbortController = null;
                    this.activeChatSessionId = null;
                    this.resetChatSendButton();
                }
                this.showToast('附件上传失败，消息未发送，请检查后重试', 'error');
                input.focus();
                return;
            }
        }

        // 如果是该会话的第一条消息，缓存到 localStorage 作为会话标题
        // （后端内存会话重启后丢失，localStorage 可跨重启保持标题）
        const titleKey = `glados_title_${sessionId}`;
        if (message && !localStorage.getItem(titleKey)) {
            const titleText = message.length > 30 ? message.substring(0, 30) + '…' : message;
            localStorage.setItem(titleKey, titleText);
            // 立即刷新会话列表，让新标题在左侧显示
            this.loadChatSessions();
        }

        // Add user message (包含文件)
        this.addMessage(message, 'user', filePaths);
        this.clearPendingImages();

        // Add assistant message placeholder for streaming
        const assistantDiv = document.createElement('div');
        assistantDiv.className = 'message assistant';
        assistantDiv.innerHTML = '<div class="message-content"></div>';
        messagesDiv.appendChild(assistantDiv);
        messagesDiv.scrollTop = messagesDiv.scrollHeight;

        const contentDiv = assistantDiv.querySelector('.message-content');

        // 渲染状态：跟踪当前正在流式输出的文本内容 div 和工具调用卡片
        let currentTextContent = '';
        let currentTextDiv = null;
        let currentModelInfo = null;
        // toolCardMap: toolName -> { card, statusEl, bodyEl, resultEl, spinnerEl }
        const toolCardMap = {};
        // subagentCardMap: taskId -> { card, bodyEl, statusEl, contentBuffer }
        const subagentCardMap = {};
        const completedSubagentIds = new Set();
        const textRenderState = { timer: null, render: null };
        const STREAM_RENDER_INTERVAL_MS = 100;
        const MAX_SUBAGENT_PREVIEW_CHARS = 48000;
        const MAX_STREAM_CONTENT_CHARS = 128 * 1024;
        let scrollFrame = 0;

        const appendStreamContent = (content) => {
            const next = String(content || '');
            if (currentTextContent.length + next.length > MAX_STREAM_CONTENT_CHARS) {
                throw new Error('流式响应超过客户端安全上限，已停止接收');
            }
            currentTextContent += next;
        };

        const scheduleScroll = () => {
            if (scrollFrame) return;
            scrollFrame = requestAnimationFrame(() => {
                scrollFrame = 0;
                if (this.chatSessionId !== sessionId) return;
                // 仅当用户停留在底部（或未上翻）时才自动跟随滚动；
                // 用户向上翻看历史时保持静默输出，不抢走滚动位置。
                if (this._chatPinnedToBottom !== false) {
                    messagesDiv.scrollTop = messagesDiv.scrollHeight;
                }
            });
        };

        const scheduleRender = (state, render) => {
            state.render = render;
            if (state.timer) return;
            state.timer = setTimeout(() => {
                state.timer = null;
                if (state.render) state.render();
            }, STREAM_RENDER_INTERVAL_MS);
        };

        const flushRender = state => {
            if (state.timer) {
                clearTimeout(state.timer);
                state.timer = null;
            }
            if (state.render) state.render();
        };

        const previewContent = (content, maxChars) => content.length <= maxChars
            ? content
            : content.substring(0, maxChars)
                + '\n\n> 实时预览已限制为 ' + maxChars.toLocaleString()
                + ' 个字符，任务完成后显示精简结果。';

        /**
         * 获取或创建当前文本输出区域（用于流式追加 CONTENT 事件）。
         * 每次工具调用前后都会创建新的文本区域，保持内容与卡片的视觉分离。
         */
        const getOrCreateTextDiv = () => {
            if (!currentTextDiv) {
                currentTextDiv = document.createElement('div');
                currentTextDiv.className = 'message-content-text';
                contentDiv.appendChild(currentTextDiv);
            }
            return currentTextDiv;
        };

        /**
         * 将当前文本区域用 Markdown 渲染并封闭，下次 CONTENT 事件将新建文本区域。
         */
        const finalizeCurrentText = () => {
            if (currentTextDiv && currentTextContent) {
                flushRender(textRenderState);
                // 流式阶段已经实时用 marked.parse 渲染，这里只需去掉流式光标，确保最终状态干净
                if (typeof marked !== 'undefined') {
                    currentTextDiv.classList.add('markdown-body');
                    currentTextDiv.style.whiteSpace = '';
                    currentTextDiv.innerHTML = app.renderChatMarkdown(currentTextContent, sessionId);
                } else {
                    currentTextDiv.style.whiteSpace = 'pre-wrap';
                    currentTextDiv.textContent = currentTextContent;
                }
            }
            currentTextDiv = null;
            currentTextContent = '';

            // 一段文本结束后，结束当前思考过程块（下一次 LLM 调用会创建新的）
            if (this._currentThinkingBlock) {
                this._currentThinkingBlock.parentElement?.classList.add('collapsed');
                this._currentThinkingBlock = null;
            }
            
            // 渲染 Mermaid 图表
            setTimeout(() => {
                if (typeof app !== 'undefined' && app.renderMermaidCharts) {
                    app.renderMermaidCharts();
                }
            }, 100);
        };

        let liveExecutionSegment = null;
        // 流式恢复（需求 §11.1/§11.3）：重试状态条与中断卡都挂在同一气泡内，
        // 前者随连接恢复标记为已恢复，后者保留到用户继续或重新开始。
        let streamRetryNoticeEl = null;
        let streamFailed = false, streamInterrupted = false;
        let resetThinkingOnRecovery = false;
        const resetRecoveredThinking = () => {
            if (!resetThinkingOnRecovery) return;
            contentDiv.querySelectorAll('.thinking-block').forEach(el => el.remove());
            this._currentThinkingBlock = null;
            resetThinkingOnRecovery = false;
        };
        const renderStreamRetryNotice = (event) => {
            resetThinkingOnRecovery = event.resetThinking === true;
            const notice = this.buildStreamRetryNotice(event);
            if (streamRetryNoticeEl && streamRetryNoticeEl.isConnected) {
                streamRetryNoticeEl.replaceWith(notice);
            } else {
                contentDiv.appendChild(notice);
            }
            streamRetryNoticeEl = notice;
            scheduleScroll();
        };
        const renderStreamInterrupted = (event) => {
            streamInterrupted = true;
            if (streamRetryNoticeEl) this.markStreamRetryFailed(streamRetryNoticeEl);
            finalizeCurrentText();
            this.appendStreamInterruptedCard(assistantDiv, {
                continuable: event.continuable === true,
                toolAmbiguous: event.toolAmbiguous === true,
                reason: event.reason || '',
                messageId: event.messageId || '',
                contentHash: event.contentHash || '',
                emittedTextLength: Number(event.emittedTextLength) || 0
            });
            scheduleScroll();
        };
        let liveExecutionCount = 0;
        const liveExecutionCounts = { tool: 0, skill: 0, subagent: 0, collaboration: 0 };
        const liveKindLabels = { tool: '工具', skill: '技能', subagent: '子代理', collaboration: '协作' };
        const liveKindIcons = { tool: '⚙', skill: '📖', subagent: '👤', collaboration: '🤝' };
        const ensureLiveExecutionSegment = () => {
            if (liveExecutionSegment) return liveExecutionSegment;
            const id = 'live-execution-' + Date.now() + '-' + Math.floor(Math.random() * 10000);
            const segment = document.createElement('section');
            segment.className = 'execution-summary';
            segment.innerHTML = '<button type="button" class="execution-summary-header" aria-expanded="false" aria-controls="' + id + '">' +
                '<span class="execution-summary-caret">▸</span><strong>执行过程</strong><span class="execution-summary-counts"></span>' +
                '<span class="execution-summary-status">正在执行</span></button><div class="execution-summary-body" id="' + id + '" hidden></div>';
            const body = segment.querySelector('.execution-summary-body');
            segment.querySelector('.execution-summary-header').addEventListener('click', () => {
                const open = body.hidden;
                body.hidden = !open;
                segment.classList.toggle('expanded', open);
                segment.querySelector('.execution-summary-header').setAttribute('aria-expanded', open ? 'true' : 'false');
                segment.querySelector('.execution-summary-caret').textContent = open ? '▾' : '▸';
            });
            contentDiv.appendChild(segment);
            liveExecutionSegment = segment;
            return segment;
        };

        const addLiveExecutionActivity = (activityId, kind, label, args) => {
            const segment = ensureLiveExecutionSegment();
            const body = segment.querySelector('.execution-summary-body');
            const row = document.createElement('div');
            const index = ++liveExecutionCount;
            row.className = 'execution-event-row';
            row.dataset.activityId = String(activityId || '');
            row.innerHTML = '<button type="button" class="execution-event-toggle" aria-expanded="false"><span class="execution-event-index">' +
                String(index).padStart(2, '0') + '</span><span class="execution-event-icon">' + (liveKindIcons[kind] || '⚙') +
                '</span><span class="execution-event-label">' + this.escapeHtml(label || '执行活动') + '</span><span class="execution-event-status running"><span class="tool-call-spinner"></span>执行中</span><span class="execution-event-caret">▸</span></button>' +
                '<div class="execution-event-detail" hidden>' + (args ? '<div><span>参数</span><pre>' + this.escapeHtml(args) + '</pre></div>' : '') +
                '<div><span>结果</span><pre class="execution-event-result">结果未记录</pre></div></div>';
            const toggle = row.querySelector('.execution-event-toggle');
            const detail = row.querySelector('.execution-event-detail');
            toggle.addEventListener('click', () => {
                const open = detail.hidden;
                detail.hidden = !open;
                toggle.setAttribute('aria-expanded', open ? 'true' : 'false');
                row.classList.toggle('expanded', open);
            });
            body.appendChild(row);
            liveExecutionCounts[kind] = (liveExecutionCounts[kind] || 0) + 1;
            segment.querySelector('.execution-summary-counts').textContent = Object.keys(liveExecutionCounts)
                .filter(key => liveExecutionCounts[key] > 0)
                .map(key => (liveKindLabels[key] || key) + ' ' + liveExecutionCounts[key])
                .join(' · ');
            return { card: row, statusEl: row.querySelector('.execution-event-status'), resultSectionEl: detail, resultEl: row.querySelector('.execution-event-result'), bodyEl: detail };
        };

        /**
         * 处理 TOOL_START 事件：创建工具调用卡片，显示工具名和运行状态。
         */
        const handleToolStart = (event) => {
            finalizeCurrentText();

            const toolName = event.tool || 'unknown';
            const activityId = event.activityId || toolName;
            const args = event.args || {};

            // spawn/collaborate 是容器型调用：过程分别由子代理行/协作行表达，不重复建行
            if (toolName === 'spawn' || toolName === 'collaborate') return;

            // 将参数格式化为可读文本，还原 JSON 字符串中的转义换行符
            const argsText = Object.keys(args).length > 0
                ? JSON.stringify(args, null, 2).replace(/\\n/g, '\n').replace(/\\t/g, '\t')
                : '';

            const kind = toolName === 'skills' ? 'skill' : 'tool';
            const activity = addLiveExecutionActivity(activityId, kind, toolName, argsText);
            toolCardMap[activityId] = activity;
        };

        /**
         * 处理 TOOL_END 事件：更新工具调用卡片状态，显示结果。
         */
        const handleToolEnd = (event) => {
            const toolName = event.tool || 'unknown';
            const success = event.success !== false;
            const result = event.result || '';
            const cardInfo = toolCardMap[event.activityId || toolName] || toolCardMap[toolName];

            if (cardInfo) {
                const { statusEl, resultSectionEl, resultEl } = cardInfo;

                // 更新状态图标（保持在统一事件行内的状态样式）
                statusEl.className = `execution-event-status ${success ? 'success' : 'error'}`;
                statusEl.innerHTML = success && event.semanticPhase === 'guidance_loaded'
                    ? '✓ 指引已加载' : (success ? '✓ 完成' : '✗ 失败');

                // 显示结果（截断过长内容）
                const displayResult = result.length > 2000
                    ? result.substring(0, 2000) + '\n... (内容已截断)'
                    : result;
                resultEl.textContent = displayResult;
            if (!success) resultEl.classList.add('error-result');
                resultSectionEl.hidden = false;
                if (liveExecutionSegment) {
                    const liveStatus = liveExecutionSegment.querySelector('.execution-summary-status');
                    if (liveStatus && !success) {
                        liveStatus.textContent = '异常';
                        liveStatus.classList.add('has-error');
                    }
                }

                delete toolCardMap[event.activityId || toolName];
            }

            // 生图占位卡已随聊天内生图能力一并移除（FR-09.3）：聊天链路不再产生
            // generate_image 工具调用，图片只由 AI 生图模式经专用 API 产生。

            // 后台 spawn 返回结构化任务确认：升级为活跃任务卡（保持在执行段之外可见）。
            // 与是否存在工具行无关——spawn 的创建过程由该活跃卡表达，不在执行段重复计一行。
            if (toolName === 'spawn') {
                try {
                    const taskInfo = JSON.parse(result);
                    if (taskInfo && taskInfo.taskId && taskInfo.effectiveMode === 'background') {
                        handleBackgroundSubagent(taskInfo);
                    }
                } catch (_) {
                    // 同步 spawn 返回普通文本，由 SUBAGENT_* 事件行表达过程。
                }
            }

            // 工具调用结束后，下一段文本需要新建文本区域
            currentTextDiv = null;
            currentTextContent = '';
        };

        /**
         * 处理 IMAGE 事件：聊天内 generate_image 工具产出的生成图实时渲染为图片卡。
         * 事件只携带工作空间相对引用（imageReference）+ 模型 + 单张成本，不携带 base64。
         */
        const handleImageGenerated = (event) => {
            finalizeCurrentText();
            const reference = event.imageReference || event.dataUrl || '';
            const src = this.generatedImageSrc(reference);
            if (!src) return;
            const meta = {
                model: event.model || '',
                cost: (typeof event.cost === 'number' && event.cost > 0) ? event.cost : null
            };
            let container = assistantDiv.querySelector('.message-images');
            if (!container) {
                container = document.createElement('div');
                container.className = 'message-images';
                contentDiv.appendChild(container);
            }
            container.appendChild(this.buildGeneratedImageCard(src, meta, reference));
            scheduleScroll();
        };

        /**
         * 处理 SUBAGENT_START 事件：创建子代理卡片。
         */
        const handleSubagentStart = (event) => {
            finalizeCurrentText();

            const taskId = event.taskId || 'unknown';
            if (completedSubagentIds.has(String(taskId))) return;
            if (subagentCardMap[taskId]) return;
            const label = event.label || '';
            const task = event.task || '';
            const displayName = label || task.substring(0, 40) || '子代理';

            const activity = addLiveExecutionActivity(taskId, 'subagent', displayName, task);
            const modelText = [event.providerName, event.actualModel].filter(Boolean).join(' / ');
            if (modelText) {
                const modelLine = document.createElement('div');
                modelLine.className = 'execution-event-model';
                modelLine.textContent = '实际模型：' + modelText;
                activity.bodyEl.prepend(modelLine);
            }
            subagentCardMap[taskId] = {
                card: activity.card,
                bodyEl: activity.bodyEl,
                statusEl: activity.statusEl,
                contentBuffer: '',
                contentTruncated: false,
                completed: false,
                renderState: { timer: null, render: null },
            };
            const cardInfo = subagentCardMap[taskId];
            activity.card.querySelector('.execution-event-toggle')?.addEventListener('click', () => {
                if (activity.card.classList.contains('expanded')) flushRender(cardInfo.renderState);
            });
        };

        /**
         * 处理 SUBAGENT_CONTENT 事件：将子代理输出追加到卡片内容区。
         */
        const handleSubagentContent = (event) => {
            const taskId = event.taskId || 'unknown';
            const content = event.content || '';
            const cardInfo = subagentCardMap[taskId];
            if (cardInfo) {
                if (cardInfo.contentBuffer.length < MAX_SUBAGENT_PREVIEW_CHARS) {
                    const remaining = MAX_SUBAGENT_PREVIEW_CHARS - cardInfo.contentBuffer.length;
                    cardInfo.contentBuffer += content.substring(0, remaining);
                    if (content.length > remaining) cardInfo.contentTruncated = true;
                } else {
                    cardInfo.contentTruncated = true;
                }
                const render = () => {
                    const displayContent = previewContent(cardInfo.contentBuffer, MAX_SUBAGENT_PREVIEW_CHARS);
                    if (typeof marked !== 'undefined') {
                        cardInfo.bodyEl.classList.add('markdown-body');
                        cardInfo.bodyEl.style.whiteSpace = '';
                        cardInfo.bodyEl.innerHTML = marked.parse(displayContent)
                            + (cardInfo.completed ? '' : '<span class="streaming-cursor"></span>');
                    } else {
                        cardInfo.bodyEl.style.whiteSpace = 'pre-wrap';
                        cardInfo.bodyEl.textContent = displayContent;
                        if (!cardInfo.completed) {
                            const cursor = document.createElement('span');
                            cursor.className = 'streaming-cursor';
                            cardInfo.bodyEl.appendChild(cursor);
                        }
                    }
                };
                cardInfo.renderState.render = render;
                if (cardInfo.card.classList.contains('expanded')) {
                    scheduleRender(cardInfo.renderState, render);
                }
            }
        };

        /**
         * 处理 SUBAGENT_END 事件：更新子代理卡片状态。
         */
        const handleSubagentEnd = (event) => {
            const taskId = event.taskId || 'unknown';
            const success = event.success !== false;
            const cardInfo = subagentCardMap[taskId];
            if (cardInfo) {
                if (!cardInfo.contentBuffer && event.result) {
                    cardInfo.contentBuffer = String(event.result).substring(0, MAX_SUBAGENT_PREVIEW_CHARS);
                    cardInfo.contentTruncated = String(event.result).length > MAX_SUBAGENT_PREVIEW_CHARS;
                    cardInfo.renderState.render = () => {
                        const displayContent = previewContent(cardInfo.contentBuffer, MAX_SUBAGENT_PREVIEW_CHARS);
                        if (typeof marked !== 'undefined') {
                            cardInfo.bodyEl.classList.add('markdown-body');
                            cardInfo.bodyEl.style.whiteSpace = '';
                            cardInfo.bodyEl.innerHTML = marked.parse(displayContent);
                        } else {
                            cardInfo.bodyEl.style.whiteSpace = 'pre-wrap';
                            cardInfo.bodyEl.textContent = displayContent;
                        }
                    };
                }
                cardInfo.statusEl.className = `execution-event-status ${success ? 'success' : 'error'}`;
                cardInfo.statusEl.innerHTML = success ? '✓ 完成' : '✗ 失败';
                // 最终渲染 Markdown 并移除流式光标
                cardInfo.completed = true;
                if (cardInfo.card.classList.contains('expanded')) {
                    flushRender(cardInfo.renderState);
                }
                cardInfo.bodyEl.querySelectorAll('.streaming-cursor').forEach(el => el.remove());
                completedSubagentIds.add(String(taskId));
                delete subagentCardMap[taskId];
            }
            currentTextDiv = null;
            currentTextContent = '';
        };

        const handleBackgroundSubagent = (taskInfo) => {
            const taskId = String(taskInfo.taskId);
            if (subagentCardMap[taskId]) return;
            finalizeCurrentText();
            const label = taskInfo.label || '后台子代理';
            const card = document.createElement('div');
            card.className = 'subagent-card subagent-background-card';
            card.innerHTML = `<div class="subagent-header" data-app-action="toggle-parent-class" data-app-target="expanded"><span class="tool-call-icon">👤</span><span class="subagent-name">${this.escapeHtml(label)}</span><span class="subagent-status"><span class="tool-call-spinner"></span>排队中</span><button type="button" class="subagent-cancel" title="取消后台任务" aria-label="取消后台任务">×</button><span class="tool-call-toggle">▼</span></div><div class="subagent-body"><div class="subagent-progress"></div></div>`;
            contentDiv.appendChild(card);
            const cardInfo = {
                card,
                bodyEl: card.querySelector('.subagent-body'),
                statusEl: card.querySelector('.subagent-status'),
                progressEl: card.querySelector('.subagent-progress'),
                contentBuffer: '',
                completed: false,
                background: true,
            };
            subagentCardMap[taskId] = cardInfo;
            card.querySelector('.subagent-header')?.addEventListener('click', event => {
                if (event.target.closest('.subagent-cancel')) return;
                card.classList.toggle('expanded');
            });
            card.querySelector('.subagent-cancel')?.addEventListener('click', async event => {
                event.stopPropagation();
                try {
                    await this.authFetch('/api/subagents/' + encodeURIComponent(taskId) + '/cancel', { method: 'POST' });
                } catch (_) {
                    cardInfo.statusEl.textContent = '取消失败';
                }
            });
            const poll = async () => {
                if (!subagentCardMap[taskId]) return;
                try {
                    const response = await this.authFetch('/api/subagents/' + encodeURIComponent(taskId));
                    if (!response.ok) throw new Error('task query failed');
                    const task = await response.json();
                    // 旧式消息卡片与状态栏共享同一份服务端任务状态，避免轮询和实时卡片各自解释状态。
                    if (typeof this.mergeTurnStatusTask === 'function') {
                        this.mergeTurnStatusTask(task);
                        this.scheduleTurnStatusRender();
                    }
                    const state = task.state || 'UNKNOWN';
                    const terminal = this.subagentStateMeta(state).terminal;
                    cardInfo.statusEl.className = 'subagent-status ' + (state === 'SUCCEEDED' ? 'success' : (terminal ? 'error' : ''));
                    cardInfo.statusEl.textContent = this.subagentStatePhaseText(state, task.phase);
                    cardInfo.progressEl.textContent = task.failureCode || (task.result || '');
                    if (task.result && terminal) {
                        cardInfo.bodyEl.classList.add('markdown-body');
                        cardInfo.bodyEl.innerHTML = typeof marked !== 'undefined'
                            ? marked.parse(this.escapeHtml(String(task.result)))
                            : this.escapeHtml(String(task.result));
                    }
                    if (terminal) {
                        cardInfo.completed = true;
                        card.querySelector('.subagent-cancel')?.remove();
                        return;
                    }
                } catch (_) {
                    cardInfo.statusEl.textContent = '查询中断';
                }
                setTimeout(poll, 1500);
            };
            poll();
        };

        /**
         * 处理单个 SSE JSON 事件，根据 type 分发到对应的渲染函数。
         */
        const handleSseEvent = (jsonStr) => {
            let event;
            try {
                event = JSON.parse(jsonStr);
            } catch {
                // 非 JSON 格式（旧版兼容）：作为普通文本追加
                const textDiv = getOrCreateTextDiv();
                appendStreamContent(jsonStr);
                textDiv.style.whiteSpace = 'pre-wrap';
                textDiv.textContent = currentTextContent;
                const legacyCursor = document.createElement('span');
                legacyCursor.className = 'streaming-cursor';
                textDiv.appendChild(legacyCursor);
                return;
            }

            // 子代理 SSE 与 /api/subagents 轮询使用同一状态存储；root 不匹配的事件由状态层丢弃。
            if (typeof this.mergeTurnStatusStreamEvent === 'function') {
                this.mergeTurnStatusStreamEvent(event);
            }

            switch (event.type) {
                case 'CONTENT': {
                    resetRecoveredThinking();
                    const textDiv = getOrCreateTextDiv();
                    appendStreamContent(event.content);
                    // 重试后重新收到正文 = 连接已恢复；只渲染成功尝试的文本（后端不重放已输出内容）。
                    if (streamRetryNoticeEl) this.markStreamRetryRecovered(streamRetryNoticeEl);
                    // 流式阶段实时用 marked.parse 渲染，保证列表等 Markdown 结构正确显示
                    scheduleRender(textRenderState, () => {
                        if (typeof marked !== 'undefined') {
                            textDiv.classList.add('markdown-body');
                            textDiv.style.whiteSpace = '';
                            // 流式与最终正文一致：先改写本地文件链接，再渲染，避免流式期间出现死链。
                            textDiv.innerHTML = app.renderChatMarkdown(currentTextContent, sessionId) + '<span class="streaming-cursor"></span>';
                        } else {
                            textDiv.style.whiteSpace = 'pre-wrap';
                            textDiv.textContent = currentTextContent;
                            const cursor = document.createElement('span');
                            cursor.className = 'streaming-cursor';
                            textDiv.appendChild(cursor);
                        }
                    });
                    break;
                }
                case 'THINKING': {
                    resetRecoveredThinking();
                    if (streamRetryNoticeEl) this.markStreamRetryRecovered(streamRetryNoticeEl);
                    // 获取或创建可折叠的思考过程块
                    if (!this._currentThinkingBlock) {
                        const wrapper = document.createElement('div');
                        wrapper.className = 'thinking-block';
                        wrapper.innerHTML = '<div class="thinking-header" data-app-action="toggle-parent-class" data-app-target="collapsed">💭 思考过程 <span class="thinking-toggle">▼</span></div><div class="thinking-content"></div>';
                        contentDiv.appendChild(wrapper);
                        this._currentThinkingBlock = wrapper.querySelector('.thinking-content');
                    }
                    // 追加思考内容（保留换行）
                    const chunk = document.createElement('span');
                    chunk.textContent = event.content || '';
                    this._currentThinkingBlock.appendChild(chunk);
                    break;
                }
                case 'MODEL_INFO':
                    currentModelInfo = {
                        providerId: event.providerId || '',
                        providerDisplayName: event.providerDisplayName || event.providerId || '',
                        requestedModel: event.requestedModel || '',
                        effectiveModelId: event.effectiveModelId || '',
                        modelDisplayName: event.modelDisplayName || event.effectiveModelId || '',
                        modelSource: event.modelSource || 'unknown',
                        routingReason: event.routingReason || '',
                        identityConfidence: event.identityConfidence || 'unknown',
                        underlyingDisclosure: event.underlyingDisclosure || 'not_disclosed',
                        generationAttemptId: event.generationAttemptId || ''
                    };
                    this.appendModelInfo(assistantDiv, currentModelInfo);
                    break;
                case 'REASONING_INFO':
                    // 页面选择 high 不等于服务端最终采用 high：如实回报本轮实际生效结果。
                    this.appendReasoningInfo(assistantDiv, {
                        requestedLevel: event.requestedLevel || '',
                        effectiveLevel: event.effectiveLevel || '',
                        protocol: event.protocol || 'none',
                        status: event.status || ''
                    });
                    break;
                case 'TOOL_START':
                    handleToolStart(event);
                    break;
                case 'STREAM_RETRY':
                    // 首输出前自动重连中（需求 §11.1）：轻量状态条，明细收进可展开详情。
                    renderStreamRetryNotice(event);
                    break;
                case 'COMPACTION': {
                    // PreTurn 同步压缩：本轮采样前的一段明确等待，不与正文混在一起。
                    // MidTurn 压缩发生在工具循环之间，用独立状态行，避免覆盖采样前的那一条。
                    const midTurn = event.stage === 'MID_TURN';
                    let note = contentDiv.querySelector(midTurn
                        ? '.compaction-note.mid-turn' : '.compaction-note:not(.mid-turn)');
                    if (!note) {
                        note = document.createElement('div');
                        note.className = midTurn ? 'compaction-note mid-turn' : 'compaction-note';
                        note.setAttribute('role', 'status');
                        contentDiv.appendChild(note);
                    }
                    note.dataset.phase = event.phase || 'STARTED';
                    note.textContent = event.label || '正在压缩上下文…';
                    break;
                }
                case 'STREAM_INTERRUPTED':
                    // 已保留部分输出（需求 §11.3/§11.4）：中断卡 + 继续/重新开始。
                    renderStreamInterrupted(event);
                    break;
                case 'TOOL_END':
                    handleToolEnd(event);
                    break;
                case 'IMAGE':
                    handleImageGenerated(event);
                    break;
                case 'SUBAGENT_START':
                    handleSubagentStart(event);
                    break;
                case 'SUBAGENT_CONTENT':
                    handleSubagentContent(event);
                    break;
                case 'SUBAGENT_END':
                    handleSubagentEnd(event);
                    break;
                case 'COLLABORATE_START': {
                    finalizeCurrentText();
                    // 协作在执行段内表现为一行可展开的汇总：默认只显示"协作 · 主题 · 协同中"，
                    // 成员发言与轮次进度进入行详情，展开才可见，避免整段轮次聊天刷屏。
                    const collabTopic = event.topic || '';
                    const collabDisplayName = collabTopic.length > 40 ? collabTopic.substring(0, 40) + '…' : collabTopic;
                    const collabActivity = addLiveExecutionActivity('collab-live', 'collaboration', collabDisplayName || '多 Agent 协同', '');
                    const roundInfo = document.createElement('div');
                    roundInfo.className = 'collab-row-progress';
                    roundInfo.textContent = '准备中…';
                    collabActivity.bodyEl.insertBefore(roundInfo, collabActivity.bodyEl.firstChild);
                    // 保存协作行引用，供后续事件使用；行详情即成员发言容器
                    this._currentCollabRow = collabActivity;
                    this._collabRoundInfoEl = roundInfo;
                    this._collabStartTime = Date.now();
                    this._collabCurrentRound = 0;
                    this._collabMaxRounds = 0;
                    // 启动计时器更新
                    this._startCollabTimer();
                    break;
                }
                case 'COLLABORATE_AGENT': {
                    // 完整消息（非流式模式下使用）
                    finalizeCurrentText();
                    const collabBody = (this._currentCollabRow && this._currentCollabRow.bodyEl) || contentDiv;
                    const agentDiv = document.createElement('div');
                    agentDiv.className = 'collab-agent-message';
                    const agentName = event.agent || 'Agent';
                    const agentContent = event.content || '';
                    const renderedContent = (typeof marked !== 'undefined')
                        ? marked.parse(agentContent)
                        : this.escapeHtml(agentContent).replace(/\n/g, '<br>');
                    agentDiv.innerHTML = `<div class="collab-agent-name">💬 ${this.escapeHtml(agentName)}</div><div class="collab-agent-content markdown-body">${renderedContent}</div>`;
                    collabBody.appendChild(agentDiv);
                    currentTextDiv = null;
                    currentTextContent = '';
                    break;
                }
                case 'COLLABORATE_AGENT_CHUNK': {
                    // 流式增量：逐 chunk 追加到当前 Agent 的发言区域
                    const chunkAgent = event.agent || 'Agent';
                    const chunkContent = event.content || '';
                    const chunkCollabBody = (this._currentCollabRow && this._currentCollabRow.bodyEl) || contentDiv;
                    if (!currentTextDiv || currentTextDiv.dataset.collabAgent !== chunkAgent) {
                        // 新 Agent 开始发言，创建新的发言区域
                        finalizeCurrentText();
                        const agentBlock = document.createElement('div');
                        agentBlock.className = 'collab-agent-message';
                        agentBlock.innerHTML = `<div class="collab-agent-name">💬 ${this.escapeHtml(chunkAgent)}</div><div class="collab-agent-content"></div>`;
                        chunkCollabBody.appendChild(agentBlock);
                        currentTextDiv = agentBlock.querySelector('.collab-agent-content');
                        currentTextDiv.dataset.collabAgent = chunkAgent;
                        currentTextContent = '';
                    }
                    appendStreamContent(chunkContent);
                    if (typeof marked !== 'undefined') {
                        currentTextDiv.classList.add('markdown-body');
                        currentTextDiv.innerHTML = app.renderChatMarkdown(currentTextContent, sessionId) + '<span class="streaming-cursor"></span>';
                    } else {
                        currentTextDiv.innerHTML = this.escapeHtml(currentTextContent).replace(/\n/g, '<br>') + '<span class="streaming-cursor"></span>';
                    }
                    break;
                }
                case 'COLLABORATE_ROUND': {
                    // 接收轮次更新事件
                    this._collabCurrentRound = event.currentRound || 0;
                    this._collabMaxRounds = event.maxRounds || 0;
                    this._updateCollabProgress();
                    break;
                }
                case 'COLLABORATE_END': {
                    finalizeCurrentText();
                    // 停止计时器
                    this._stopCollabTimer();
                    // 更新协作行终态（保持在执行段内，不再使用独立大卡片）
                    if (this._currentCollabRow) {
                        this._currentCollabRow.statusEl.className = 'execution-event-status success';
                        this._currentCollabRow.statusEl.innerHTML = '✓ 完成';
                        if (this._collabRoundInfoEl) {
                            this._collabRoundInfoEl.textContent =
                                '协作已完成' + (this._collabMaxRounds > 0 ? ' · 共 ' + this._collabMaxRounds + ' 轮' : '');
                        }
                        // 移除流式光标
                        this._currentCollabRow.bodyEl.querySelectorAll('.streaming-cursor').forEach(el => el.remove());
                        this._currentCollabRow = null;
                        this._collabRoundInfoEl = null;
                    }
                    currentTextDiv = null;
                    break;
                }
                case 'TOKEN_USAGE': {
                    // Token 消耗事件：区分"本轮累计"与"最近一次请求上下文"两套口径，禁止混用。
                    // 累计值（cumulative* / llmCallCount）随事件累加；
                    // requestPromptTokens / modelContextWindow / contextSource 始终覆盖为最近一次请求的值，不累加。
                    const promptTokens = event.promptTokens || 0;
                    const completionTokens = event.completionTokens || 0;
                    const totalTokens = event.totalTokens || 0;
                    const requestPromptTokens = event.requestPromptTokens !== undefined
                        ? event.requestPromptTokens : promptTokens;
                    const modelContextWindow = event.modelContextWindow || 0;
                    const contextSource = event.contextSource || 'unknown';
                    const contextWindowSource = event.contextWindowSource || 'fallback';

                    if (!this._currentTurnTokens) {
                        this._currentTurnTokens = {
                            cumulativePromptTokens: 0,
                            cumulativeCompletionTokens: 0,
                            cumulativeTotalTokens: 0,
                            llmCallCount: 0,
                            requestPromptTokens: 0,
                            modelContextWindow: 0,
                            contextSource: 'unknown',
                            contextWindowSource: 'fallback'
                        };
                    }
                    const turnState = this._currentTurnTokens;
                    turnState.cumulativePromptTokens += promptTokens;
                    turnState.cumulativeCompletionTokens += completionTokens;
                    turnState.cumulativeTotalTokens += totalTokens;
                    turnState.llmCallCount += 1;
                    // 以下四项始终覆盖为最近一次请求的值，不累加。
                    turnState.requestPromptTokens = requestPromptTokens;
                    if (modelContextWindow > 0) {
                        turnState.modelContextWindow = modelContextWindow;
                    }
                    turnState.contextSource = contextSource;
                    turnState.contextWindowSource = contextWindowSource;

                    // 仅更新 assistant 消息气泡下的 Token 信息
                    this.appendTokenInfo(assistantDiv, this._currentTurnTokens);
                    break;
                }
                default: {
                    // 未知事件类型：尝试作为文本内容处理
                    const fallbackContent = event.content || event.result || '';
                    if (fallbackContent) {
                        const textDiv = getOrCreateTextDiv();
                        appendStreamContent(fallbackContent);
                        textDiv.innerHTML = this.escapeHtml(currentTextContent).replace(/\n/g, '<br>') + '<span class="streaming-cursor"></span>';
                    }
                }
            }
        };

        try {
            // 使用流式 API，包含文件路径
            const requestBody = {
                message,
                sessionId,
                outboundChannel: botContext ? botContext.channel : undefined,
                outboundChatId: botContext ? botContext.target : undefined,
                // images 保留给旧后端；新后端优先使用 attachments，携带原始文件名。
                images: filePaths.length > 0 ? filePaths : undefined,
                attachments: uploadedAttachments.length > 0 ? uploadedAttachments : undefined
            };
            if (reasoningSelection) {
                requestBody.thinkingEnabled = reasoningSelection.thinkingEnabled === true;
                requestBody.thinkingLevel = reasoningSelection.thinkingLevel || '';
            }
            if (securitySelection) requestBody.securitySelection = securitySelection;
            if (modelSelection) requestBody.modelSelection = modelSelection;
            // PPO-06：用户确认过优化文案时，携带原文与优化标记进入发送链路。
            if (this._optimizePendingOptimized === true && this._optimizePendingOriginal) {
                requestBody.promptOriginal = this._optimizePendingOriginal;
                requestBody.promptOptimized = true;
            }
            this._optimizePendingOptimized = false;
            this._optimizePendingOriginal = null;
            const response = await this.authFetch('/api/chat/stream', {
                method: 'POST',
                headers: { 'Content-Type': 'application/json' },
                body: JSON.stringify(requestBody),
                signal: taskController.signal
            });

            if (!response.ok) {
                let detail = '';
                try {
                    const errorBody = await response.json();
                    detail = errorBody.error || errorBody.message || '';
                } catch (ignored) {
                    // Some reverse proxies return an empty/non-JSON error body.
                }
                if (response.status === 413) {
                    throw new Error(detail || '请求内容过大，请减少附件或消息长度后重试');
                }
                throw new Error(detail || `请求失败（HTTP ${response.status}）`);
            }

            // 只有流式请求已被服务端接受后，才切换本地轮次视图。
            // 上传失败、鉴权失败或网关拒绝不会误隐藏上一轮任务。
            this.beginTurnStatusTurn(sessionId);
            turnStatusStarted = true;

            const reader = response.body.getReader();
            const decoder = new TextDecoder();
            // 用于跨 chunk 拼接不完整行（网络缓冲区可能在行中间切断）
            let lineBuffer = '';
            let streamDone = false;
            var streamDoneProperly = false;   // 是否收到 [DONE] 信号正常结束（var 提升作用域）

            while (!streamDone) {
                const { done, value } = await reader.read();
                if (done) break;

                // 将新数据追加到行缓冲区
                lineBuffer += decoder.decode(value, { stream: true });

                // 按换行符切分，最后一段可能不完整，留在 buffer 里
                const lines = lineBuffer.split('\n');
                lineBuffer = lines.pop(); // 最后一段（可能不完整）留存

                for (const line of lines) {
                    if (!line.startsWith('data:')) continue;

                    const data = line.slice(5).replace(/^ /, '');
                    if (data === '[DONE]') {
                        streamDone = true;
                        streamDoneProperly = true;
                        GLaDOSLogger.debug('[SSE] 收到 [DONE] 信号，流正常结束');
                        break;
                    } else if (this.chatSessionId !== sessionId) {
                        // 会话已切换：保持网络流读取和服务端持久化，但不再写入新会话的 DOM。
                        continue;
                    } else if (data.startsWith('[ERROR]')) {
                        streamFailed = true;
                        if (streamRetryNoticeEl) this.markStreamRetryFailed(streamRetryNoticeEl);
                        const error = document.createElement('div'); error.className = 'stream-recovery-error'; error.setAttribute('role', 'alert');
                        error.textContent = data.slice(7); contentDiv.appendChild(error);
                        streamDone = true;
                        break;
                    } else {
                        // 每个 data: 行是一个完整的单行 JSON 事件，直接解析
                        handleSseEvent(data);
                    }
                    scheduleScroll();
                }
            }

            if (!streamDoneProperly && !streamFailed && !streamInterrupted && !taskController.signal.aborted) {
                if (await this.recoverDisconnectedTurn(sessionId, taskController, assistantDiv, requestStartedAt)) { streamDoneProperly = true; return; }
            }
            // 流结束：将最后一段文本用 Markdown 渲染
            finalizeCurrentText();
            // 移除所有残留的流式光标
            contentDiv.querySelectorAll('.streaming-cursor').forEach(el => el.remove());
            
            // 为代码块添加复制按钮
            this.addCopyButtonsToCodeBlocks(assistantDiv);
            
            // 添加消息复制按钮
            const copyBtn = document.createElement('button');
            copyBtn.className = 'message-copy-btn';
            copyBtn.textContent = '📋 复制';
            copyBtn.title = '复制';
            copyBtn.onclick = () => this.copyMessage(copyBtn);
            assistantDiv.appendChild(copyBtn);
            
            // 为所有AI回复添加重试按钮
            const retryBtn = document.createElement('button');
            retryBtn.className = 'message-retry-btn';
            retryBtn.textContent = '🔄 重试本轮';
            retryBtn.title = '重试';
            retryBtn.onclick = () => this.retryFailedTurn(retryBtn);
            assistantDiv.appendChild(retryBtn);

            // 附加 AI 回复时间戳
            var replyTs = Date.now();
            assistantDiv.setAttribute('data-created-at', replyTs);
            this.attachMessageTimestamp(assistantDiv, replyTs);
            this.appendModelInfo(assistantDiv, currentModelInfo);

            // 显示响应耗时（即使没有 Token 统计也要展示）与 AI 完成本轮回复的时间
            var durationMs = Date.now() - requestStartTime;
            this.appendTokenInfo(assistantDiv, this._currentTurnTokens || null, durationMs, replyTs);
            if (liveExecutionSegment) {
                const liveStatus = liveExecutionSegment.querySelector('.execution-summary-status');
                if (liveStatus && !liveStatus.classList.contains('has-error')) liveStatus.textContent = '已结束';
                // 未见终态的活动不伪造成功：标为"结果未记录"
                liveExecutionSegment.querySelectorAll('.execution-event-status.running').forEach(el => {
                    el.className = 'execution-event-status unknown';
                    el.textContent = '结果未记录';
                });
            }

            // 刷新左侧会话列表
            this.loadChatSessions();
        } catch (error) {
            // 请求未被服务端接受时恢复旧轮次；真正开始执行后的异常由后端终态查询收敛。
            if (!turnStatusStarted && typeof this.cancelPendingTurnStatusTurn === 'function') {
                this.cancelPendingTurnStatusTurn();
            }
            if (error.name === 'AbortError') {
                // 用户主动中断，不显示错误
                finalizeCurrentText();
                // 为代码块添加复制按钮
                this.addCopyButtonsToCodeBlocks(assistantDiv);
                
                // 添加消息复制按钮
                const copyBtn = document.createElement('button');
                copyBtn.className = 'message-copy-btn';
                copyBtn.textContent = '📋 复制';
                copyBtn.title = '复制';
                copyBtn.onclick = () => this.copyMessage(copyBtn);
                assistantDiv.appendChild(copyBtn);
                
                // 为所有AI回复添加重试按钮
                const retryBtn = document.createElement('button');
                retryBtn.className = 'message-retry-btn';
                retryBtn.textContent = '🔄 重试本轮';
                retryBtn.title = '重试';
                retryBtn.onclick = () => this.retryFailedTurn(retryBtn);
                assistantDiv.appendChild(retryBtn);

                // 显示响应耗时（中断也展示）与消息结束时间
                var abortDurationMs = Date.now() - requestStartTime;
                this.appendTokenInfo(assistantDiv, this._currentTurnTokens || null, abortDurationMs, Date.now());
                this.appendModelInfo(assistantDiv, currentModelInfo);
                this.finalizeLiveExecutionSegment(liveExecutionSegment, '已中断');
            } else {
                if (turnStatusStarted && !taskController.signal.aborted && !streamFailed && !streamInterrupted
                        && await this.recoverDisconnectedTurn(sessionId, taskController, assistantDiv, requestStartedAt)) { streamDoneProperly = true; return; }
                if (streamRetryNoticeEl) this.markStreamRetryFailed(streamRetryNoticeEl);
                const textDiv = getOrCreateTextDiv();
                const warning = document.createElement('div'); warning.setAttribute('role', 'alert'); warning.textContent = '连接中断：' + error.message; textDiv.appendChild(warning);
                this.finalizeLiveExecutionSegment(liveExecutionSegment, '已中断');
            }
        } finally {
            // 流异常终止（未收到 [DONE]）时显示提示
            if (!streamDoneProperly && currentTextContent) {
                GLaDOSLogger.warn('[SSE] 流未收到 [DONE] 即结束，响应可能不完整');
                var warnDiv = document.createElement('div');
                warnDiv.style.cssText = 'margin-top:8px;padding:6px 12px;background:rgba(245,158,11,0.1);border:1px solid rgba(245,158,11,0.3);border-radius:6px;font-size:12px;color:#b45309;';
                warnDiv.textContent = '⚠ 响应被中断（连接提前关闭，回答可能不完整）';
                assistantDiv.appendChild(warnDiv);
            }
            // 切换会话后，旧请求仍可能在后台完成；它不能重置新会话的控件。
            if (this.currentAbortController === taskController) {
                this.currentAbortController = null;
                this.activeChatSessionId = null;
                if (this.chatSessionId === sessionId) {
                    this.resetChatSendButton();
                    this.updateSendButtonMode();
                }
            }
        }
        if (this.chatSessionId === sessionId) this.processQueuedMessage();
};

    /**
     * 中断当前正在执行的 LLM 任务。
     * 同时发送 abort 请求到后端，并取消前端的 fetch 请求。
     */
    GLaDOSConsole.prototype.processQueuedMessage = function () {
        if (this._pendingMessageQueue && this._pendingMessageQueue.length > 0) {
            var next = this._pendingMessageQueue.shift();
            if (next) {
                // 移除之前的"排队中"占位气泡
                var placeholder = document.getElementById('queuedMsg-' + next._uid);
                if (placeholder) placeholder.remove();
                this.renderQueuedMessageList();
                var input = document.getElementById('chatInput');
                if (input) input.value = next.message;
                this.pendingFiles = next.files || [];
                // PPO-06：恢复排队时快照的优化标记，供 sendMessage 正确携带 promptOriginal/promptOptimized。
                this._optimizePendingOptimized = next.promptOptimized === true;
                this._optimizePendingOriginal = next.promptOriginal || null;
                this.sendMessage(next.reasoningSelection, next.securitySelection, next.modelSelection);
            }
            if (this._pendingMessageQueue.length === 0) {
                this._pendingMessageQueue = null;
            }
        }
    };

    /**
     * 在聊天窗口渲染一条"排队中"的用户消息气泡，给用户明确的入队反馈。
     */
GLaDOSConsole.prototype.addQueuedMessageBubble = function (queuedMessage) {
        var messagesDiv = document.getElementById('chatMessages');
        if (!messagesDiv) return;
        var uid = 'q' + Date.now() + Math.floor(Math.random() * 1000);
        // 记录 uid 到队列项，发送时据此移除占位气泡
        var last = this._pendingMessageQueue[this._pendingMessageQueue.length - 1];
        if (last) last._uid = uid;

        var div = document.createElement('div');
        div.className = 'message user queued-message';
        div.id = 'queuedMsg-' + uid;
        var filesHtml = this.renderQueuedFileAttachments(queuedMessage.files || []);
        div.innerHTML =
            '<div class="queued-message-header">'
                + '<span class="queued-badge">⏳ 已排队，当前任务完成后发送</span>'
                + '<button class="queued-cancel-btn" type="button" title="取消排队" aria-label="取消排队" '
                    + this.actionAttributes('cancelQueuedMessage', [uid]) + '>×</button>'
            + '</div>'
            + filesHtml
            + '<div class="message-content">' + this.escapeHtml(queuedMessage.message) + '</div>';
        messagesDiv.appendChild(div);
        messagesDiv.scrollTop = messagesDiv.scrollHeight;
    };

    /**
     * Render files that are still held locally by a queued message. They have not been uploaded yet.
     */
GLaDOSConsole.prototype.renderQueuedFileAttachments = function (files) {
        if (!files || files.length === 0) return '';

        var html = '<div class="message-images queued-file-attachments">';
        files.forEach(file => {
            if (file.type && file.type.startsWith('image/')) {
                html += '<img src="' + file.data + '" alt="附件预览" class="message-image">';
                return;
            }
            var name = file.name || 'attachment';
            html += '<div class="message-file-attachment">'
                + '<span class="file-icon">' + this.getFileIcon(name) + '</span>'
                + '<span class="file-name">' + this.escapeHtml(name) + '</span>'
                + '</div>';
        });
        return html + '</div>';
};

    /**
     * Remove a message from the local queue before it is submitted to the model.
     */
GLaDOSConsole.prototype.cancelQueuedMessage = function (uid) {
        if (!this._pendingMessageQueue) return;

        this._pendingMessageQueue = this._pendingMessageQueue.filter(item => item._uid !== uid);
        if (this._pendingMessageQueue.length === 0) {
            this._pendingMessageQueue = null;
        }
        this.renderQueuedMessageList();

        var placeholder = document.getElementById('queuedMsg-' + uid);
        if (placeholder) placeholder.remove();
        this.renderQueuedMessageList();
};

GLaDOSConsole.prototype.renderQueuedMessageList = function () {
        var list = document.getElementById('queuedMessageList');
        if (!list) return;

        var queue = this._pendingMessageQueue || [];
        if (queue.length === 0) {
            list.innerHTML = '';
            list.style.display = 'none';
            return;
        }

        list.style.display = 'flex';
        list.innerHTML = queue.map((item, index) => {
            var text = item.message || '附件';
            var attachmentCount = (item.files || []).length;
            var attachmentText = attachmentCount > 0 ? ' · ' + attachmentCount + ' 个附件' : '';
            return '<div class="queued-message-item">'
                + '<span class="queued-message-order">' + (index + 1) + '</span>'
                + '<span class="queued-message-text">' + this.escapeHtml(text) + '</span>'
                + '<span class="queued-message-meta">等待发送' + attachmentText + '</span>'
                + '<button class="queued-cancel-btn" type="button" title="取消发送" aria-label="取消发送" '
                    + this.actionAttributes('cancelQueuedMessage', [item._uid]) + '>×</button>'
                + '</div>';
        }).join('');
};

GLaDOSConsole.prototype.abortCurrentTask = async function () {
        if (!this.isCurrentSessionTaskRunning() || this._stopRequestInFlight) return;
        const sessionId = this.chatSessionId;
        const controller = this.currentAbortController;
        const sendBtn = document.getElementById('sendBtn');
        const taskStatus = document.getElementById('chatTaskStatus');
        this._stopRequestInFlight = true;
        this.updateSendButtonMode();
        if (taskStatus) {
            taskStatus.hidden = false;
            taskStatus.textContent = '正在请求停止当前任务。';
        }
        try {
            const response = await this.authFetch('/api/chat/abort', {
                method: 'POST',
                headers: { 'Content-Type': 'application/json' },
                body: JSON.stringify({ sessionId })
            });
            if (!response.ok) throw new Error(`停止请求失败（HTTP ${response.status}）`);
            if (this.currentAbortController === controller) this.currentAbortController.abort();
            if (document.activeElement === sendBtn) document.getElementById('chatInput')?.focus();
        } catch (error) {
            GLaDOSLogger.warn('Failed to send abort to server:', error);
            this.showToast('停止请求失败，任务状态未改变，请重试', 'error');
        } finally {
            this._stopRequestInFlight = false;
            if (this.isCurrentSessionTaskRunning()) this.updateSendButtonMode();
        }
};

/** 生图消息的模式徽标文案（聊天消息没有徽标）。 */
GLaDOSConsole.IMAGE_MODE_LABELS = { image: 'AI 生图', image_edit: '智能修图' };

/**
 * 从历史消息里提取生图模式的展示信息（FR-12.1）。
 *
 * <p>旧消息没有 mode 字段，返回 null——聊天消息不会因此被误标成生图。</p>
 */
GLaDOSConsole.prototype.imageModeMessageInfo = function (message) {
    const mode = String((message && message.mode) || '');
    if (mode !== 'image' && mode !== 'image_edit') return null;
    const prompt = String((message && message.imagePrompt) || '');
    return {
        mode,
        label: GLaDOSConsole.IMAGE_MODE_LABELS[mode] || 'AI 生图',
        // 提示词只从持久化字段取；缺失时退回消息正文（服务端写入的正文就是最终提示词）。
        prompt: prompt || String((message && message.content) || ''),
        promptOriginal: String((message && message.imagePromptOriginal) || ''),
        promptOptimized: message && message.imagePromptOptimized === true,
        // 生图结果状态（§11.5）：failed/cancelled 的历史条目渲染为失败/取消卡
        imageStatus: String((message && message.imageStatus) || ''),
        imageErrorCode: String((message && message.imageErrorCode) || ''),
        // MCH-01：用户参考图（受控 uploads/reference-images/ 引用），成功/失败/取消都保留
        referenceImages: Array.isArray(message && message.referenceImages)
            ? message.referenceImages : []
    };
};

GLaDOSConsole.prototype.addMessage = function (content, role, images = [], scroll = true, tokenUsage = null, completedAtMs = null, modelInfo = null, imageMetas = null, expertSnapshot = null, modeInfo = null) {
        const messagesDiv = document.getElementById('chatMessages');
        const div = document.createElement('div');
        div.className = `message ${role}`;

        let html = '';
        const generatedCardSlots = [];
        // FR-12.1：每条记录都带可辨识的模式标记；生图消息的提示词在历史里可核对。
        const productMode = modeInfo && modeInfo.mode ? String(modeInfo.mode) : '';
        if (productMode) {
            const model = (imageMetas && imageMetas[0] && imageMetas[0].model) || '';
            html += `<div class="message-mode-badge${productMode === 'image_edit' ? ' is-edit' : ''}">`
                + `<span>${this.escapeHtml(modeInfo.label || GLaDOSConsole.IMAGE_MODE_LABELS[productMode] || 'AI 生图')}</span>`
                + (model ? `<span class="message-mode-badge-model">${this.escapeHtml(model)}</span>` : '')
                + '</div>';
        }

        // 显示图片/文件（如果有）
        if (images && images.length > 0) {
            html += '<div class="message-images">';
            for (let index = 0; index < images.length; index += 1) {
                const filePath = images[index];
                const meta = (imageMetas && imageMetas[index]) || null;
                // 生成图（新记录是 uploads/generated-images/ 引用，旧记录是 data URL）：
                // 先占位，innerHTML 赋值后再挂载带角标/成本的卡片
                if (this.isGeneratedImageReference(filePath, meta)) {
                    const slot = generatedCardSlots.length;
                    generatedCardSlots.push({ reference: filePath, meta });
                    html += `<div class="generated-image-slot" data-generated-slot="${slot}"></div>`;
                    continue;
                }
                // 判断是图片还是文档
                if (this.isImageFile(filePath)) {
                    // 图片：直接显示
                    const imgSrc = this.getFileUrl(filePath);
                    if (!imgSrc) continue;
                    html += `<img src="${imgSrc}" alt="Image" class="message-image" ${this.actionAttributes('open-url', [imgSrc])}>`;
                } else {
                    // 文档：显示文件图标和名称
                    const fileName = filePath.split('/').pop() || filePath;
                    const icon = this.getFileIcon(fileName);
                    html += `
                        <div class="message-file-attachment">
                            <span class="file-icon">${icon}</span>
                            <span class="file-name">${this.escapeHtml(fileName)}</span>
                        </div>
                    `;
                }
            }
            html += '</div>';
        }

        // MCH-01：生图记录携带的用户参考图缩略图——是用户提交的输入，不是生成结果；
        // 成功/失败/取消的历史条目都保留，刷新后可核对「用户当时给了哪些参考图」。
        const historyRefImages = (modeInfo && Array.isArray(modeInfo.referenceImages))
            ? modeInfo.referenceImages : [];
        if (productMode && historyRefImages.length > 0) {
            html += '<div class="message-images image-task-refs">';
            historyRefImages.forEach((ref, index) => {
                const refSrc = this.getFileUrl(ref);
                if (!refSrc) return;
                html += `<img src="${refSrc}" alt="参考图 ${index + 1}/${historyRefImages.length}"`
                    + ' class="message-image image-task-ref" loading="lazy">';
            });
            html += '</div>';
        }

        // assistant 消息使用 Markdown 渲染，user 消息纯文本；
        // 生图消息的正文就是最终提示词，改由专用提示词块展示（不再当 Markdown 正文重复渲染）。
        if (productMode) {
            const promptText = modeInfo.prompt || content || '';
            html += '<div class="message-image-prompt">' + this.escapeHtml(promptText)
                + (modeInfo.promptOptimized ? '<span class="message-image-prompt-tag">已优化</span>' : '')
                + '</div>';
            // 用户授权优化时，原始提示词必须能在同一条历史里核对（FR-10.3）。
            if (modeInfo.promptOptimized && modeInfo.promptOriginal
                    && modeInfo.promptOriginal !== promptText) {
                html += '<div class="message-image-prompt-original">原始提示词：'
                    + this.escapeHtml(modeInfo.promptOriginal) + '</div>';
            }
            // 失败/取消的历史条目：保留状态与统一错误码，不保留敏感错误原文（§11.5）
            if (modeInfo.imageStatus === 'failed' || modeInfo.imageStatus === 'cancelled') {
                const failed = modeInfo.imageStatus === 'failed';
                html += `<div class="image-task-card ${failed ? 'is-failed' : 'is-cancelled'}"`
                    + ` role="${failed ? 'alert' : 'status'}" data-phase="${failed ? 'FAILED' : 'CANCELLED'}">`
                    + '<div class="image-task-error-title">'
                    + (failed ? '图片生成失败' : '生图已取消') + '</div>'
                    + '<div class="image-task-error-message">' + this.escapeHtml(content
                        || (failed ? '图片生成失败' : '生图已取消')) + '</div>'
                    + (failed && modeInfo.imageErrorCode
                        ? '<div class="image-task-error-code">错误码：'
                            + this.escapeHtml(modeInfo.imageErrorCode) + '</div>' : '')
                    + '</div>';
            }
        } else if (role === 'assistant' && typeof marked !== 'undefined') {
            html += `<div class="message-content markdown-body">${this.renderChatMarkdown(content)}</div>`;
        } else {
            html += `<div class="message-content">${this.escapeHtml(content || '')}</div>`;
        }

        // 逐轮专家身份快照（验收 §3 P1）：让"历史消息保留原版本"在界面上可核对，
        // 而不是只写在提示文案里。普通助手消息没有快照，不渲染这一行。
        if (role === 'assistant' && expertSnapshot && expertSnapshot.expertId) {
            const parts = ['本轮身份：' + (expertSnapshot.expertId || '')];
            if (expertSnapshot.configVersion) parts.push('配置版本 ' + expertSnapshot.configVersion);
            if (expertSnapshot.model) {
                parts.push('模型 ' + expertSnapshot.model
                    + (expertSnapshot.provider ? '（' + expertSnapshot.provider + '）' : ''));
            }
            if (Array.isArray(expertSnapshot.allowedTools) && expertSnapshot.allowedTools.length) {
                parts.push('工具 ' + expertSnapshot.allowedTools.join('/'));
            }
            html += `<div class="message-expert-snapshot">${this.escapeHtml(parts.join(' · '))}</div>`;
        }

        // 添加复制按钮
        html += `<button class="message-copy-btn" data-app-action="copy-message" title="复制">📋 复制</button>`;

        // 为所有AI回复添加重试按钮；生图消息不给重试入口——聊天重试不得重提生图任务（FR-12.5）。
        if (role === 'assistant' && !productMode) {
            html += `<button class="message-retry-btn" ${this.actionAttributes('retryTask')} title="重试本轮">🔄 重试本轮</button><button class="message-copy-btn" data-app-action="edit-last-user-message">编辑后重发</button>`;
        }

        div.innerHTML = html;
        // 生成图卡片挂载到占位槽（DOM 元素无法走 innerHTML 字符串，逐个替换）
        generatedCardSlots.forEach((item, slot) => {
            const slotEl = div.querySelector(`[data-generated-slot="${slot}"]`);
            if (!slotEl) return;
            const src = this.generatedImageSrc(item.reference);
            if (!src) {
                // 引用无法解析（不在 uploads 白名单内）：移除空槽，不留空白占位
                slotEl.remove();
                return;
            }
            slotEl.replaceWith(this.buildGeneratedImageCard(src, item.meta, item.reference));
        });
        messagesDiv.appendChild(div);

        if (role === 'user') {
            this.registerChatTurn(div, content, images);
            if (!this._suppressChatTurnOutline) this.updateChatTurnOutline();
        }

        // AI 回复消息挂载时间戳（hover 显示）
        if (role === 'assistant') {
            var ts = Date.now();
            div.setAttribute('data-created-at', ts);
            this.attachMessageTimestamp(div, ts);
        }

        // 为代码块添加复制按钮
        if (role === 'assistant') {
            this.addCopyButtonsToCodeBlocks(div);
        }

        // 显示 Token 消耗信息（completedAtMs 用于在历史消息上展示 AI 完成本轮回复的时间）
        if (tokenUsage || completedAtMs) {
            this.appendTokenInfo(div, tokenUsage, undefined, completedAtMs);
        }
        if (role === 'assistant') {
            this.appendModelInfo(div, modelInfo);
        }

        if (scroll) {
            messagesDiv.scrollTop = messagesDiv.scrollHeight;
        }
};

/** Render persisted model provenance without consulting the current settings. */
GLaDOSConsole.prototype.appendModelInfo = function (messageEl, modelInfo) {
    if (!messageEl || !messageEl.classList.contains('assistant')) return;
    let footer = messageEl.querySelector('.message-model-info');
    if (!footer) {
        footer = document.createElement('div');
        footer.className = 'message-model-info';
        messageEl.appendChild(footer);
    }
    const info = modelInfo || {};
    const provider = String(info.providerDisplayName || info.providerId || '').trim();
    const model = String(info.modelDisplayName || info.effectiveModelId || '').trim();
    footer.innerHTML = '';
    const label = document.createElement('span');
    label.textContent = provider && model ? '模型：' + provider + ' / ' + model : '模型信息未记录';
    footer.appendChild(label);
    if (info.routingReason) {
        const reason = document.createElement('span');
        reason.className = 'message-model-reason';
        reason.textContent = '（' + String(info.routingReason) + '）';
        footer.appendChild(reason);
    }
};

/**
 * 在 assistant 气泡下追加"本轮思考参数实际生效结果"。
 *
 * 只对真正需要解释的状态显示：applied 是预期结果，不打扰用户；
 * degraded / cannot_disable / unsupported 必须说明，否则页面选中状态会冒充实际效果。
 */
GLaDOSConsole.prototype.appendReasoningInfo = function (messageEl, info) {
    if (!messageEl || !messageEl.classList.contains('assistant')) return;
    const data = info || {};
    const status = String(data.status || '');
    const text = (() => {
        switch (status) {
            case 'degraded':
                return '本轮未使用所选档位：' + (data.requestedLevel || '默认')
                    + (data.effectiveLevel ? ' → ' + data.effectiveLevel : '');
            case 'cannot_disable':
                return '当前模型不支持显式关闭思考，本轮沿用模型默认行为';
            case 'unsupported':
                return '当前模型未声明思考协议，本轮未发送思考参数';
            default:
                return '';
        }
    })();
    if (!text) return;
    let footer = messageEl.querySelector('.message-reasoning-info');
    if (!footer) {
        footer = document.createElement('div');
        footer.className = 'message-reasoning-info';
        messageEl.appendChild(footer);
    }
    footer.textContent = text;
    footer.title = data.protocol ? '协议：' + data.protocol : '';
};

    /**
     * 为代码块添加复制按钮
     */
    /**
     * 在消息气泡下方追加或更新 Token 消耗信息（仅 AI 回复）。
     *
     * 展示两套不混淆的数据口径：
     *   本轮累计消耗：输入 X · 输出 Y · 调用 N 次
     *   当前请求上下文：Z / Window（P%）
     *
     * - 累计值来自前端按 TOKEN_USAGE 事件累加（turn 状态）；历史消息则等同该消息单次请求的值；
     * - "当前请求上下文"永远指最近一次真实请求的输入 Token（requestPromptTokens），禁止用累计值冒充；
     * - Window 分母跟随本轮实际模型：优先用事件/消息里记录的 modelContextWindow（后端按本轮模型
     *   解析，聊天框模型覆盖也体现在其中）；旧数据没有记录窗口时，回退到按本轮生效模型
     *   （{@link #effectiveChatModel}：覆盖 → 环境默认）从模型列表解析，再退到环境激活模型缓存；
     * - Provider 未返回 usage（llmCallCount = 0）时显示"暂无 Provider 统计"，不伪造 0 / Window (0%)；
     * - 上下文占比告警：<60% 中性 / 60-79.99% 黄 / 80-89.99% 橙 / ≥90% 红并提示压缩或新建会话。
     *
     * @param {HTMLElement} messageEl - 消息容器元素（.message div）
     * @param {Object} tokenUsage - 两种形态均可：
     *   ① 本轮状态：{ cumulativePromptTokens, cumulativeCompletionTokens, cumulativeTotalTokens, llmCallCount, requestPromptTokens, modelContextWindow, contextSource }
     *   ② 历史单条消息：{ promptTokens, completionTokens, totalTokens, requestPromptTokens, modelContextWindow, contextSource }
     *   传入 null 且 durationMs > 0 时按"本轮无 Provider 统计"渲染（配合时长展示）。
     * @param {number} [durationMs] - 响应耗时（毫秒）
     */
GLaDOSConsole.prototype.appendTokenInfo = function (messageEl, tokenUsage, durationMs, completedAtMs) {
        if (!messageEl) return;
        const hasDuration = durationMs !== undefined && durationMs > 0;
        const hasCompletedAt = completedAtMs !== undefined && completedAtMs !== null && completedAtMs > 0;
        if (!tokenUsage && !hasDuration && !hasCompletedAt) return;
        let infoEl = messageEl.querySelector('.message-token-info');
        if (!infoEl) {
            infoEl = document.createElement('div');
            infoEl.className = 'message-token-info';
            messageEl.appendChild(infoEl);
        }

        let html = '';

        if (tokenUsage) {
            // 统一两种形态：turn 状态（累计）或历史单条消息（视为 1 次调用）
            const isTurnState = tokenUsage.cumulativePromptTokens !== undefined;
            const cumulativePrompt = isTurnState
                ? (tokenUsage.cumulativePromptTokens || 0) : (tokenUsage.promptTokens || 0);
            const cumulativeCompletion = isTurnState
                ? (tokenUsage.cumulativeCompletionTokens || 0) : (tokenUsage.completionTokens || 0);
            const llmCallCount = isTurnState ? (tokenUsage.llmCallCount || 0) : 1;
            const requestPrompt = tokenUsage.requestPromptTokens !== undefined
                ? tokenUsage.requestPromptTokens : cumulativePrompt;
            // 分母跟随本轮实际模型：事件/消息里记录的窗口由后端按本轮模型解析（聊天框
            // 模型覆盖也体现在其中），优先直接使用；仅旧数据缺窗口时按本轮生效模型回退解析。
            const modelContextWindow = (tokenUsage.modelContextWindow > 0)
                ? tokenUsage.modelContextWindow
                : this.resolveChatModelContextWindow();

            if (llmCallCount <= 0) {
                // 没有收到任何 TOKEN_USAGE 事件：Provider 未返回 usage，不得伪装成精确统计
                html += '本轮累计消耗：暂无 Provider 统计';
                html += ' &nbsp; 当前请求上下文：暂无 Provider 统计';
            } else {
                html += '本轮累计消耗：输入 <span class="token-input-arrow">▲</span> '
                    + this.formatTokenCount(cumulativePrompt)
                    + ' · 输出 <span class="token-output-arrow">▼</span> '
                    + this.formatTokenCount(cumulativeCompletion)
                    + ' · 调用 ' + llmCallCount + ' 次';

                if (modelContextWindow > 0 && requestPrompt > 0) {
                    const usedFormatted = this.formatTokenCount(requestPrompt);
                    const maxFormatted = this.formatTokenCount(modelContextWindow);
                    const pct = (requestPrompt / modelContextWindow * 100);

                    let ctxColorClass = '';
                    let ctxHint = '';
                    if (pct >= 90) {
                        ctxColorClass = 'ctx-red';
                        ctxHint = ' ⚠ 接近上下文上限，建议压缩会话或新建会话';
                    } else if (pct >= 80) {
                        ctxColorClass = 'ctx-orange';
                    } else if (pct >= 60) {
                        ctxColorClass = 'ctx-yellow';
                    }

                    html += ' &nbsp; 当前请求上下文：' + usedFormatted + '/' + maxFormatted;
                    html += ctxColorClass
                        ? ' <span class="' + ctxColorClass + '">(' + pct.toFixed(2) + '%)</span>'
                        : ' (' + pct.toFixed(2) + '%)';
                    html += ctxHint;
                } else {
                    html += ' &nbsp; 当前请求上下文：暂无 Provider 统计';
                }
            }
        } else {
            // tokenUsage 为 null（本轮无任何 TOKEN_USAGE 事件）且需要展示时长的场景
            html += '本轮累计消耗：暂无 Provider 统计';
            html += ' &nbsp; 当前请求上下文：暂无 Provider 统计';
        }

        // 响应耗时
        if (hasDuration) {
            html += (html ? ' ' : '') + '<span class="message-duration">响应耗时: ' + this.formatDuration(durationMs) + '</span>';
        }

        // AI 完成本轮回复的时间：距当前 1 天内显示 HH:mm:ss，超过 1 天显示 yyyy-MM-dd HH:mm:ss
        var completedTs = hasCompletedAt ? completedAtMs : null;
        if (!completedTs) {
            var attrTs = messageEl.getAttribute('data-created-at');
            if (attrTs) completedTs = parseInt(attrTs, 10);
        }
        if (completedTs && completedTs > 0) {
            var completedLabel = this.formatChatTime(completedTs);
            if (completedLabel) {
                html += (html ? ' · ' : '') + '<span class="message-completed-time">完成于 ' + completedLabel + '</span>';
            }
        }

        if (!html) return;
        infoEl.innerHTML = html;
    };

GLaDOSConsole.prototype.addCopyButtonsToCodeBlocks = function (messageDiv) {
        const codeBlocks = messageDiv.querySelectorAll('pre');
        codeBlocks.forEach(pre => {
            // 避免重复添加
            if (pre.querySelector('.code-copy-btn')) return;
            
            const copyBtn = document.createElement('button');
            copyBtn.className = 'code-copy-btn';
            copyBtn.textContent = '📋 复制';
            copyBtn.title = '复制代码';
            copyBtn.onclick = (e) => {
                e.stopPropagation();
                const code = pre.querySelector('code');
                const text = code ? code.textContent : pre.textContent;
                this.copyToClipboard(text, copyBtn);
            };
            
            // 将按钮添加到 pre 元素的右上角
            pre.style.position = 'relative';
            pre.appendChild(copyBtn);
        });
};

    /**
     * 复制消息内容
     */
GLaDOSConsole.prototype.copyMessage = function (btn) {
        const messageDiv = btn.closest('.message');
        // 生图消息没有 markdown 正文，复制的是它的提示词块（否则按钮点了没反应）。
        const contentDiv = messageDiv.querySelector('.message-content')
            || messageDiv.querySelector('.message-image-prompt');
        if (!contentDiv) return;
        
        // 获取纯文本内容（排除代码块中的复制按钮文本）
        const clone = contentDiv.cloneNode(true);
        // 移除所有代码块复制按钮
        clone.querySelectorAll('.code-copy-btn').forEach(b => b.remove());
        const text = clone.textContent.trim();
        
        this.copyToClipboard(text, btn);
};

    /**
     * 复制到剪贴板
     */
GLaDOSConsole.prototype.copyToClipboard = function (text, btn) {
        navigator.clipboard.writeText(text).then(() => {
            const originalText = btn.textContent;
            btn.textContent = '✓ 已复制';
            btn.classList.add('copied');
            setTimeout(() => {
                btn.textContent = originalText;
                btn.classList.remove('copied');
            }, 2000);
        }).catch(err => {
            GLaDOSLogger.error('复制失败:', err);
            btn.textContent = '✗ 失败';
            setTimeout(() => {
                btn.textContent = '📋 复制';
            }, 2000);
        });
};

    /**
     * 判断文件路径是否为图片文件
     */
GLaDOSConsole.prototype.isImageFile = function (filePath) {
        if (filePath.startsWith('data:')) {
            return filePath.startsWith('data:image/');
        }
        const ext = filePath.toLowerCase().split('.').pop();
        return ['png', 'jpg', 'jpeg', 'gif', 'webp'].includes(ext);
};

    /**
     * 判断消息内容是否为失败消息
     */
GLaDOSConsole.prototype.isFailureMessage = function (content) {
        if (!content) return false;
        // 只要包含“很抱歉，经过”和“次尝试后，我仍然无法生成合适的回复”即判定为失败
        return content.includes('很抱歉，经过') && content.includes('次尝试后，我仍然无法生成合适的回复');
};

    /**
     * 重试任务
     */
GLaDOSConsole.prototype.editLastUserMessage = async function () {
        const input = document.getElementById('chatInput');
        if (!input) return;

        try {
            const response = await this.authFetch(`/api/sessions/${encodeURIComponent(this.chatSessionId)}`, {
                cache: 'no-store'
            });
            if (!response.ok) throw new Error('无法读取会话历史');
            const messages = await response.json();
            // FR-12.5：聊天重试不得重提已完成的生图任务——只挑聊天模式的 user 消息
            // （生图模式的 user 输入不落 user 消息；旧记录缺 mode 时按聊天处理）。
            const lastUserMessage = Array.isArray(messages)
                ? [...messages].reverse().find(message => message.role === 'user' && message.content
                    && (!message.mode || message.mode === 'chat'))
                : null;
            if (!lastUserMessage) {
                this.showToast('当前会话没有可重试的用户消息', 'warning');
                return;
            }
            input.value = lastUserMessage.content;
        } catch (error) {
            GLaDOSLogger.error('Failed to load message for retry:', error);
            this.showToast('读取原始消息失败，无法重试', 'error');
            return;
        }
        input.focus();
};

/** 断线只查询执行状态，绝不重发 LLM 请求。恢复成功后重载持久化消息。 */
GLaDOSConsole.prototype.recoverDisconnectedTurn = async function (sessionId, controller, bubble, requestStartedAt = 0) {
    const notice = document.createElement('div'); notice.className = 'stream-transport-notice'; notice.setAttribute('role', 'status');
    bubble.appendChild(notice);
    let failures = 0, turnId = '';
    while (!controller.signal.aborted && this.chatSessionId === sessionId) {
        try {
            const response = await this.authFetch('/api/chat/status?sessionId=' + encodeURIComponent(sessionId), { cache: 'no-store', signal: controller.signal });
            if (!response.ok) throw new Error('无法查询本轮状态');
            const status = await response.json();
            if (requestStartedAt && status.startedAt && Number(status.startedAt) < requestStartedAt - 2000) {
                throw new Error('后台尚未确认当前轮次');
            }
            if (turnId && status.turnId && turnId !== status.turnId) break;
            if (status.turnId) turnId = status.turnId;
            if (!status.running && !status.state) throw new Error('无法确认本轮状态');
            failures = 0;
            notice.textContent = status.running ? '连接已恢复，后台仍在执行，正在等待本轮结果…' : '本轮已结束，正在恢复会话…';
            if (!status.running) {
                await this.loadChatHistory();
                return true;
            }
        } catch (error) {
            if (controller.signal.aborted) break;
            failures++;
            notice.textContent = '正在重连 ' + failures + '/5 · 正在查询后台执行状态…';
            if (failures >= 5) break;
        }
        await new Promise(resolve => {
            const finish = () => { clearTimeout(timer); controller.signal.removeEventListener('abort', finish); resolve(); };
            const timer = setTimeout(finish, 1500);
            controller.signal.addEventListener('abort', finish, { once: true });
        });
    }
    notice.textContent = '无法确认后台状态，请检查连接后刷新会话；后台可能仍在执行。';
    return false;
};

GLaDOSConsole.prototype.retryTask = function (control) { return this.retryFailedTurn(control); };

GLaDOSConsole.prototype.retryFailedTurn = async function (control) {
    if (this.isCurrentSessionTaskRunning() || this._retryPreparing) { this.showToast('当前会话仍在生成，请稍候', 'warning'); return; }
    this._retryPreparing = true;
    const sessionId = this.chatSessionId;
    try {
        const response = await this.authFetch('/api/sessions/' + encodeURIComponent(sessionId), { cache: 'no-store' });
        if (!response.ok) throw new Error('无法读取会话历史');
        const messages = await response.json();
        if (this.chatSessionId !== sessionId) return;
        const last = messages[messages.length - 1];
        if (!last?.messageId) throw new Error('没有可重试的回复，请刷新会话');
        const bubble = control?.closest?.('.message.assistant') || document.querySelector('#chatMessages .message.assistant:last-child');
        if (!bubble) throw new Error('请先刷新会话后重试');
        const ids = JSON.parse(bubble.dataset.messageIds || '[]');
        if (ids.length && !ids.includes(last.messageId)) throw new Error('只能重试最新一轮');
        const card = this.appendStreamInterruptedCard(bubble, { continuable: true, messageId: last.messageId });
        card.dataset.retryTurn = 'true';
        await this.continuePartialStream(card.querySelector('.stream-continue-btn'));
    } catch (error) { this.showToast(error.message || '重试本轮失败', 'error'); }
    finally { this._retryPreparing = false; }
};

/**
 * 保存会话标题到服务端（验收 §3 P1）。
 *
 * 失败时保留本地副本并提示，不静默吞掉——用户以为改好了但换设备看不到是最糟的结果。
 */
GLaDOSConsole.prototype.saveSessionTitle = async function (key, title) {
    try {
        const response = await this.authFetch(`/api/sessions/${encodeURIComponent(key)}/title`, {
            method: 'PUT',
            headers: { 'Content-Type': 'application/json' },
            body: JSON.stringify({ title })
        });
        if (!response.ok) throw new Error(await this.getResponseErrorMessage(response, '标题保存失败'));
        localStorage.removeItem('glados_rename_' + key);
        this.loadChatSessions();
    } catch (error) {
        GLaDOSLogger.error('Failed to save session title:', error);
        localStorage.setItem('glados_rename_' + key, title);
        this.showToast('标题已保存在本机，但同步到服务端失败：' + (error.message || ''), 'warning');
        this.loadChatSessions();
    }
};

/**
 * 获取会话标题（优先使用自定义重命名）
 */
GLaDOSConsole.prototype.getSessionTitle = function (key, firstMessage) {
    // 验收 §3 P1：优先级 = 服务端持久化标题 > 本地重命名（旧数据/离线兜底）> 首条消息摘要。
    // 服务端标题才跨设备/跨浏览器一致；本地重命名只作为历史数据的兼容回退。
    const meta = this._sessionMetaByKey ? this._sessionMetaByKey.get(key) : null;
    const serverTitle = meta && meta.title ? String(meta.title).trim() : '';
    if (serverTitle) return serverTitle;
    const rename = localStorage.getItem('glados_rename_' + key);
    if (rename && rename.trim()) return rename.trim();
    return this.extractChatTitle(key, firstMessage);
};

/**
 * 检查会话是否已收藏
 */
GLaDOSConsole.prototype.isSessionStarred = function (key) {
    const preference = this.sessionPreferences && this.sessionPreferences.get(key);
    return preference ? preference.starred === true : localStorage.getItem('glados_star_' + key) === 'true';
};

GLaDOSConsole.prototype.isSessionPinned = function (key) {
    const preference = this.sessionPreferences && this.sessionPreferences.get(key);
    return preference ? preference.pinned === true : localStorage.getItem('glados_pin_' + key) === 'true';
};

GLaDOSConsole.prototype.updateSessionPreference = async function (key, changes) {
    const response = await this.authFetch('/api/sessions/' + encodeURIComponent(key) + '/preferences', {
        method: 'PUT',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify(changes)
    });
    if (!response.ok) {
        const error = await response.json().catch(() => ({}));
        throw new Error(error.error || '会话偏好保存失败');
    }
    return response.json();
};

GLaDOSConsole.prototype.togglePinSession = async function (key) {
    const pinned = !this.isSessionPinned(key);
    try {
        const updated = await this.updateSessionPreference(key, { pinned });
        this.sessionPreferences.set(key, { starred: updated.starred === true, pinned: updated.pinned === true });
        await this.loadChatSessions();
    } catch (error) {
        GLaDOSLogger.error('Failed to update pinned session:', error);
        this.showToast(error.message, 'error');
    }
};

/**
 * 切换会话收藏状态
 */
GLaDOSConsole.prototype.toggleStarSession = async function (key) {
    const starred = !this.isSessionStarred(key);
    try {
        const updated = await this.updateSessionPreference(key, { starred });
        this.sessionPreferences.set(key, { starred: updated.starred === true, pinned: updated.pinned === true });
        await this.loadChatSessions();
    } catch (error) {
        GLaDOSLogger.error('Failed to update starred session:', error);
        this.showToast(error.message, 'error');
    }
};

/**
 * 右键菜单处理
 */
GLaDOSConsole.prototype.onSessionContextMenu = function (e, key) {
    if (this.isBotChannelSession(key)) {
        e.preventDefault();
        return;
    }
    const self = this;
    var pinned = this.isSessionPinned(key);
    this.showContextMenu(e, [
        {
            label: pinned ? '📌 取消置顶' : '📌 置顶',
            icon: '',
            onClick: function () { self.togglePinSession(key); }
        },
        {
            label: '✏️ 重命名',
            icon: '',
            onClick: function () { self.renameChatSession(key); }
        },
        {
            label: '🗜️ 压缩对话',
            icon: '',
            onClick: function () { self.summarizeChatSession(key); }
        }
    ]);
};

/**
 * 重命名会话（内联编辑）
 */
GLaDOSConsole.prototype.renameChatSession = function (key) {
    if (this.isBotChannelSession(key)) return;
    const item = document.querySelector('.chat-history-item[data-session="' + key.replace(/"/g, '\\"') + '"]');
    if (!item) return;
    const titleSpan = item.querySelector('.history-title');
    if (!titleSpan) return;

    const oldName = titleSpan.textContent;
    const input = document.createElement('input');
    input.className = 'history-rename-input';
    input.value = oldName;
    input.onblur = function () {
        const newName = input.value.trim();
        if (newName && newName !== oldName) {
            // 验收 §3 P1：重命名持久化到服务端会话元数据（跨设备/刷新一致）。
            // 本地仍留一份作为离线兜底；服务端失败时明确提示而不是假装已保存。
            app.saveSessionTitle(key, newName);
        } else {
            titleSpan.style.display = '';
            input.remove();
        }
    };
    input.onkeydown = function (e) {
        if (e.key === 'Enter') input.blur();
        if (e.key === 'Escape') {
            input.value = oldName;
            input.blur();
        }
    };

    titleSpan.style.display = 'none';
    titleSpan.parentElement.insertBefore(input, titleSpan.nextSibling);
    input.focus();
    input.select();
};

/**
 * 模糊搜索过滤会话
 */
GLaDOSConsole.prototype.filterChatSessions = function (query) {
    const q = query.trim().toLowerCase();
    const groups = document.querySelectorAll('.chat-history-group');
    groups.forEach(function (group) {
        let hasVisible = false;
        const items = group.querySelectorAll('.chat-history-item');
        items.forEach(function (item) {
            const titleEl = item.querySelector('.history-title');
            const title = (titleEl ? titleEl.textContent : '').toLowerCase();
            if (!q || title.includes(q)) {
                item.style.display = '';
                hasVisible = true;
            } else {
                item.style.display = 'none';
            }
        });
        group.style.display = hasVisible ? '' : 'none';
    });
};

/**
 * 在 assistant 消息气泡上附加可 hover 的时间戳
 */
GLaDOSConsole.prototype.attachMessageTimestamp = function (msgEl, createdAt) {
    if (!msgEl || !createdAt) return;
    // 避免重复添加
    if (msgEl.querySelector('.message-time')) return;

    // 与气泡下方"完成于"保持同一规则：1 天内显示 HH:mm:ss，超过 1 天显示 yyyy-MM-dd HH:mm:ss
    var timeStr = this.formatChatTime(createdAt);

    var timeEl = document.createElement('span');
    timeEl.className = 'message-time';
    timeEl.textContent = timeStr;
    msgEl.style.position = 'relative';
    msgEl.appendChild(timeEl);
};

/**
 * 格式化时间（毫秒）为可读字符串，如 "50 s" 或 "4m 50 s"
 */
GLaDOSConsole.prototype.formatDuration = function (ms) {
    var totalSec = Math.round(ms / 1000);
    if (totalSec < 60) return totalSec + ' s';
    var min = Math.floor(totalSec / 60);
    var sec = totalSec % 60;
    return min + 'm ' + sec + ' s';
};

/**
 * 格式化消息时间：距当前 1 天内显示 HH:mm:ss，超过 1 天显示 yyyy-MM-dd HH:mm:ss。
 */
GLaDOSConsole.prototype.formatChatTime = function (ts) {
    if (!ts) return '';
    var d = new Date(parseInt(ts, 10));
    if (isNaN(d.getTime())) return '';
    var pad = function (n) { return n < 10 ? '0' + n : '' + n; };
    var timeStr = pad(d.getHours()) + ':' + pad(d.getMinutes()) + ':' + pad(d.getSeconds());
    var dayMs = 24 * 60 * 60 * 1000;
    if (Date.now() - d.getTime() > dayMs) {
        timeStr = d.getFullYear() + '-' + pad(d.getMonth() + 1) + '-' + pad(d.getDate()) + ' ' + timeStr;
    }
    return timeStr;
};

/**
 * 手动触发对话压缩（生成摘要并截断历史）
 */
GLaDOSConsole.prototype.summarizeChatSession = async function (key) {
    try {
        var resp = await this.authFetch('/api/sessions/' + encodeURIComponent(key) + '/summarize', { method: 'POST' });
        var result = await resp.json();
        if (resp.ok) {
            this.showToast(result.message || '压缩完成', 'success');
            // 如果是当前会话，刷新历史以显示摘要
            if (key === this.chatSessionId) {
                this.loadChatHistory();
            }
        } else {
            this.showToast(result.error || '压缩失败', 'error');
        }
    } catch (error) {
        this.showToast('压缩失败: ' + error.message, 'error');
    }
};

// ============================================================
// @ 提及智能体补全
// ============================================================

/**
 * 预加载智能体列表到缓存，使 @提及弹窗首次即秒出。
 */
GLaDOSConsole.prototype.preloadAtMentionCache = function () {
    var self = this;
    this.authFetch('/api/agents').then(function (r) { return r.json(); }).then(function (data) {
        self._atMentionCache = (data.agents || []).map(function (a) {
            return { id: a.id, name: a.name };
        });
        self._atMentionCacheTime = Date.now();
    }).catch(function () { /* 静默失败，首次输入 @ 时重试 */ });
};

/**
 * 处理聊天输入框中的 @ 提及补全。
 */
GLaDOSConsole.prototype.handleAtMention = function (input) {
    var cursorPos = input.selectionStart;
    var text = input.value;
    var beforeCursor = text.substring(0, cursorPos);

    // 查找最近的 @ 符号位置（从光标往前找）
    var atIndex = beforeCursor.lastIndexOf('@');
    if (atIndex < 0) {
        this.hideAtMentionPopup();
        return;
    }

    // 排除 email 地址（@ 前是字母数字且后面还有 @ 前的字母数字，简单的 email 检测）
    if (atIndex > 0 && /[a-zA-Z0-9]/.test(beforeCursor.charAt(atIndex - 1))) {
        // @ 前面紧挨着字母数字，可能是 email，跳过
        this.hideAtMentionPopup();
        return;
    }

    // 获取 @ 后面的搜索文本
    var searchText = beforeCursor.substring(atIndex + 1);
    // 搜索文本不能含空格或特殊分隔符
    if (/[\s,\]\[]/.test(searchText)) {
        this.hideAtMentionPopup();
        return;
    }

    // 更新弹窗
    this.showAtMentionPopup(input, atIndex, searchText);
};

/**
 * 显示 @ 提及补全弹窗。
 */
GLaDOSConsole.prototype.showAtMentionPopup = function (input, atIndex, searchText) {
    var self = this;

    // 获取智能体列表（缓存 30 秒）
    var now = Date.now();
    if (!this._atMentionCache || (now - this._atMentionCacheTime) > 30000) {
        // 缓存过期/不存在：先标记弹窗可见，异步加载完成后自动渲染
        this._atMentionVisible = true;
        this._atMentionAtIdx = atIndex;
        this._atMentionInput = input;
        // 防止重复加载
        if (this._atMentionLoading) return;
        this._atMentionLoading = true;
        this.authFetch('/api/agents').then(function (r) { return r.json(); }).then(function (data) {
            self._atMentionCache = (data.agents || []).map(function (a) {
                return { id: a.id, name: a.name };
            });
            self._atMentionCacheTime = Date.now();
            self._atMentionLoading = false;
            // 如果用户仍在等待弹窗（光标还在 @ 后面），渲染
            if (self._atMentionVisible) {
                var input2 = self._atMentionInput;
                var atIdx2 = self._atMentionAtIdx;
                if (input2 && atIdx2 >= 0) {
                    var txt = input2.value;
                    var cursor = input2.selectionStart;
                    var search = txt.substring(atIdx2 + 1, cursor);
                    if (!/[\s,\]\[]/.test(search)) {
                        self.renderAtMentionPopup(input2, atIdx2, search);
                        return;
                    }
                }
                self.hideAtMentionPopup();
            }
        }).catch(function () {
            self._atMentionLoading = false;
            self.hideAtMentionPopup();
        });
        return;
    }

    if (this._atMentionCache) {
        this.renderAtMentionPopup(input, atIndex, searchText);
    }
};

/**
 * 渲染 @ 提及补全弹窗。
 */
GLaDOSConsole.prototype.renderAtMentionPopup = function (input, atIndex, searchText) {
    var agents = this._atMentionCache || [];
    var lower = searchText.toLowerCase();

    // 团队群聊场景：只显示当前团队成员
    if (this._teamMemberIds && this._teamMemberIds.length > 0) {
        var memberIds = this._teamMemberIds;
        agents = agents.filter(function (a) { return memberIds.indexOf(a.id) >= 0; });
    }

    // 过滤匹配的智能体
    var matches = agents.filter(function (a) {
        return a.name.toLowerCase().indexOf(lower) >= 0 || a.id.toLowerCase().indexOf(lower) >= 0;
    });

    // 团队场景：@所有人 选项（搜索为空或匹配关键词时显示）
    var hasAtAll = false;
    if (this._teamMemberIds && this._teamMemberIds.length > 0) {
        var allKeyword = '所有人';
        if (lower.length === 0 || allKeyword.indexOf(lower) >= 0) {
            hasAtAll = true;
        }
    }

    if (matches.length === 0 && !hasAtAll) {
        this.hideAtMentionPopup();
        return;
    }

    // 创建或更新弹窗
    var popup = document.getElementById('atMentionPopup');
    if (!popup) {
        popup = document.createElement('div');
        popup.id = 'atMentionPopup';
        popup.className = 'at-mention-popup';
        document.body.appendChild(popup);
    }

    var self = this;
    var popupHtml = '';
    // @所有人 置顶
    if (hasAtAll) {
        popupHtml += '<div class="at-mention-item at-mention-all' + (matches.length === 0 ? ' selected' : '') + '" data-agent-id="__all__">' +
            '📢 <strong>@所有人</strong>' +
            '<span style="color:var(--text-secondary);font-size:11px;margin-left:8px;">通知团队全体成员</span>' +
            '</div>';
    }
    popupHtml += matches.map(function (a, i) {
        return '<div class="at-mention-item' + (i === 0 && !hasAtAll ? ' selected' : '') +
            '" data-agent-id="' + self.escapeHtml(a.id) + '">' +
            '🤖 <strong>' + self.escapeHtml(a.name) + '</strong>' +
            '<span style="color:var(--text-secondary);font-size:11px;margin-left:8px;">' + self.escapeHtml(a.id) + '</span>' +
            '</div>';
    }).join('');
    popup.innerHTML = popupHtml;

    // 定位弹窗：始终固定在视口底部上方 80px 处，确保完整可见
    var rect = input.getBoundingClientRect();
    var vh = window.innerHeight;
    var vw = window.innerWidth;
    var popupWidth = Math.max(rect.width, 260);

    // 弹窗底部固定在输入框上方 6px，但不得超出视口顶部
    var bottom = vh - rect.top + 6;
    popup.style.bottom = bottom + 'px';
    popup.style.top = 'auto';
    popup.style.maxHeight = Math.min(260, rect.top - 10) + 'px';

    // 水平位置：对齐输入框，不超出右边界
    var left = rect.left;
    if (left + popupWidth > vw - 8) {
        left = Math.max(8, vw - popupWidth - 8);
    }
    popup.style.left = left + 'px';
    popup.style.minWidth = popupWidth + 'px';
    popup.classList.add('is-open');

    this._atMentionVisible = true;
    this._atMentionAtIdx = atIndex;
    this._atMentionInput = input;

    // 绑定点击事件
    var items = popup.querySelectorAll('.at-mention-item');
    items.forEach(function (item) {
        item.addEventListener('click', function () {
            self.insertAtMention(this.dataset.agentId);
        });
    });
};

/**
 * 隐藏 @ 提及补全弹窗。
 */
GLaDOSConsole.prototype.hideAtMentionPopup = function () {
    var popup = document.getElementById('atMentionPopup');
    if (popup) {
        popup.classList.remove('is-open');
    }
    this._atMentionVisible = false;
};

/**
 * 插入 @提及 标记到输入框。
 */
GLaDOSConsole.prototype.insertAtMention = function (agentId) {
    var input = this._atMentionInput || document.getElementById('chatInput');
    var atIndex = this._atMentionAtIdx;
    var text = input.value;
    var cursorPos = input.selectionStart;

    // @所有人：直接插入文本（不包裹在 [@...: ] 格式中）
    var insertion;
    if (agentId === '__all__') {
        insertion = '@所有人 ';
    } else {
        insertion = '[@' + agentId + ': ]';
    }
    // 替换 @搜索文本 为 insertion
    var beforeAt = text.substring(0, atIndex);
    var afterCursor = text.substring(cursorPos);
    input.value = beforeAt + insertion + afterCursor;

    // 光标定位到 ] 之后
    var newPos = atIndex + insertion.length;
    input.setSelectionRange(newPos, newPos);
    input.focus();

    this.hideAtMentionPopup();
};

/**
 * 键盘导航 @提及弹窗（在 bindChat 中绑定）。
 */
GLaDOSConsole.prototype.handleAtMentionKeydown = function (e) {
    if (!this._atMentionVisible) return false;

    var popup = document.getElementById('atMentionPopup');
    if (!popup) return false;

    var items = popup.querySelectorAll('.at-mention-item');
    if (items.length === 0) return false;

    if (e.key === 'ArrowDown' || e.key === 'ArrowUp') {
        e.preventDefault();
        e.stopPropagation();
        var selected = popup.querySelector('.at-mention-item.selected');
        var idx = Array.from(items).indexOf(selected);
        if (e.key === 'ArrowDown') idx = (idx + 1) % items.length;
        else idx = (idx - 1 + items.length) % items.length;
        items.forEach(function (it) { it.classList.remove('selected'); });
        items[idx].classList.add('selected');
        items[idx].scrollIntoView({ block: 'nearest' });
        return true;
    }

    if (e.key === 'Enter' || e.key === 'Tab') {
        var sel = popup.querySelector('.at-mention-item.selected');
        if (sel) {
            e.preventDefault();
            e.stopPropagation();
            this.insertAtMention(sel.dataset.agentId);
            return true;
        }
    }

    if (e.key === 'Escape') {
        this.hideAtMentionPopup();
        return true;
    }

    return false;
};

/**
 * N-17：设置页临时授权聚合面板。
 *
 * 与聊天授权条共用 /api/security/approvals/grants 数据源与撤销端点，
 * 但聚合展示全部生效授权（不只 TURN_DELEGATED），并按只读包/执行包分列。
 */
GLaDOSConsole.prototype.bindSecurityGrantsPanel = function () {
    var details = document.getElementById('securityGrantsDetails');
    if (!details || this._securityGrantsPanelBound === details) return;
    this._securityGrantsPanelBound = details;
    var self = this;
    var refreshBtn = document.getElementById('securityGrantsRefreshBtn');
    var revokeAllBtn = document.getElementById('securityGrantsRevokeAllBtn');
    if (refreshBtn) refreshBtn.onclick = function () { self.loadSecurityGrantsPanel(); };
    if (revokeAllBtn) revokeAllBtn.onclick = function () { self.revokeAllSecurityGrants(); };
    details.addEventListener('toggle', function () {
        if (details.open) self.loadSecurityGrantsPanel();
    });
    if (details.open) this.loadSecurityGrantsPanel();
};

/** 生效授权（未撤销、未过期）。 */
GLaDOSConsole.prototype.activeSecurityGrants = function (grants) {
    var now = Date.now();
    return (Array.isArray(grants) ? grants : []).filter(function (grant) {
        return grant && grant.revoked !== true && Number(grant.expiresAt || 0) > now;
    });
};

/**
 * 只读包 = 只覆盖读取动作；执行包 = 含写入/命令执行/网络等更宽能力。
 * 判据用服务端 actions/capabilityScope 字段，不在前端猜测范围。
 */
GLaDOSConsole.prototype.securityGrantKind = function (grant) {
    var actions = Array.isArray(grant.actions) ? grant.actions : [];
    var scope = String(grant.capabilityScope || '');
    var readOnly = actions.length > 0 && actions.every(function (action) {
        return action === 'read';
    }) && !/write|exec|command|network|delete/i.test(scope);
    return readOnly ? 'read' : 'execute';
};

GLaDOSConsole.prototype.loadSecurityGrantsPanel = async function () {
    var list = document.getElementById('securityGrantsList');
    var hint = document.getElementById('securityGrantsHint');
    if (!list) return;
    try {
        var response = await this.authFetch('/api/security/approvals/grants', { cache: 'no-store' });
        if (!response.ok) throw new Error('HTTP ' + response.status);
        var grants = this.activeSecurityGrants((await response.json()).grants || []);
        this.renderSecurityGrantsPanel(grants);
        if (hint) {
            hint.hidden = false;
            hint.textContent = grants.length
                ? '当前生效授权：' + grants.length + ' 条。'
                : '当前没有生效的临时授权。';
        }
    } catch (error) {
        GLaDOSLogger.warn('Unable to load security grants:', error);
        if (hint) {
            hint.hidden = false;
            hint.textContent = '授权列表读取失败：' + error.message + '，可重试。';
        }
    }
};

GLaDOSConsole.prototype.renderSecurityGrantsPanel = function (grants) {
    var list = document.getElementById('securityGrantsList');
    if (!list) return;
    if (!grants.length) {
        list.innerHTML = '<p class="empty-state">当前没有生效的临时授权。需要审批的操作会在这里生成单次或会话授权。</p>';
        return;
    }
    var self = this;
    var groups = { read: [], execute: [] };
    grants.forEach(function (grant) {
        groups[self.securityGrantKind(grant)].push(grant);
    });
    var section = function (title, note, items) {
        if (!items.length) {
            return '<div class="security-grants-group"><h4>' + self.escapeHtml(title) + '</h4>'
                + '<p class="form-hint">' + self.escapeHtml(note) + '</p>'
                + '<p class="empty-state">无</p></div>';
        }
        var rows = items.map(function (grant) {
            var scopeLabel = grant.scope === 'ONCE' ? '单次' : (grant.scope === 'TURN_DELEGATED' ? '本轮委托' : '会话');
            var expires = Number(grant.expiresAt || 0) > 0
                ? new Date(Number(grant.expiresAt)).toLocaleString('zh-CN') : '不过期';
            var scope = grant.capabilityScope || (Array.isArray(grant.actions) ? grant.actions.join('、') : '');
            return '<div class="security-grants-row" data-grant-id="' + self.escapeHtml(grant.grantId || '') + '">'
                + '<div class="security-grants-row-main">'
                + '<strong>' + self.escapeHtml(grant.resource || '当前工作区') + '</strong>'
                + '<span class="security-grants-meta">' + self.escapeHtml(scopeLabel) + ' · '
                + self.escapeHtml(grant.grantType || '') + ' · ' + self.escapeHtml(scope) + '</span>'
                + '<span class="security-grants-meta">来源：' + self.escapeHtml(grant.sessionKey || '—')
                + ' · 到期：' + self.escapeHtml(expires) + '</span>'
                + '</div>'
                + '<button type="button" class="btn btn-sm btn-secondary" data-revoke-grant="'
                + self.escapeHtml(grant.grantId || '') + '">撤销</button>'
                + '</div>';
        }).join('');
        return '<div class="security-grants-group"><h4>' + self.escapeHtml(title) + '</h4>'
            + '<p class="form-hint">' + self.escapeHtml(note) + '</p>' + rows + '</div>';
    };
    list.innerHTML = section('只读包', '只覆盖读取动作，不包含写入、命令执行或网络访问。', groups.read)
        + section('执行包', '包含写入、命令执行、网络访问或删除等更宽能力，按授权范围生效。', groups.execute);
    list.querySelectorAll('[data-revoke-grant]').forEach(function (button) {
        button.onclick = async function () {
            button.disabled = true;
            try {
                await self.authFetch('/api/security/approvals/grants/'
                    + encodeURIComponent(button.dataset.revokeGrant) + '/revoke', { method: 'POST' });
            } finally {
                await self.loadSecurityGrantsPanel();
            }
        };
    });
};

/** 撤销当前列出的全部生效授权（逐条调用同一撤销端点）。 */
GLaDOSConsole.prototype.revokeAllSecurityGrants = async function () {
    var hint = document.getElementById('securityGrantsHint');
    var button = document.getElementById('securityGrantsRevokeAllBtn');
    if (button && button.disabled) return;
    try {
        var response = await this.authFetch('/api/security/approvals/grants', { cache: 'no-store' });
        if (!response.ok) throw new Error('HTTP ' + response.status);
        var grants = this.activeSecurityGrants((await response.json()).grants || []);
        if (!grants.length) {
            if (hint) { hint.hidden = false; hint.textContent = '当前没有生效的临时授权。'; }
            return;
        }
        if (typeof this.customConfirm === 'function'
            && !await this.customConfirm('确定撤销全部 ' + grants.length + ' 条生效授权吗？撤销后相关操作需要重新审批。',
                '撤销全部授权', '撤销', '取消')) {
            return;
        }
        if (button) button.disabled = true;
        for (var i = 0; i < grants.length; i++) {
            await this.authFetch('/api/security/approvals/grants/'
                + encodeURIComponent(grants[i].grantId) + '/revoke', { method: 'POST' });
        }
        if (hint) { hint.hidden = false; hint.textContent = '已撤销 ' + grants.length + ' 条授权。'; }
        await this.loadSecurityGrantsPanel();
    } catch (error) {
        GLaDOSLogger.warn('Unable to revoke security grants:', error);
        if (hint) { hint.hidden = false; hint.textContent = '撤销失败：' + error.message + '，可重试。'; }
    } finally {
        if (button) button.disabled = false;
    }
};

// ==================== 角色选择（专家身份） ====================
// 需求 §5：主对话输入框下方的"角色选择"绑定/解除专家身份。
// 服务端权威：身份校验、Prompt 注入、模型与工具交集全部由后端完成，
// 前端只展示状态与发起绑定请求，不传 systemPrompt/allowedTools。

/** 当前会话绑定的专家身份缓存；null = 普通助手。 */
GLaDOSConsole.prototype.chatExpertIdentity = function () {
    return this._chatExpertIdentity || null;
};

/**
 * 角色选择入口只对 Web 主对话会话开放（§7.2 修订）：
 * BOT 通道会话不绑定专家，打开时隐藏入口并清空本地身份缓存，
 * 避免把上一个 Web 会话的角色状态带进 BOT 会话。
 *
 * @return {boolean} 当前会话是否支持角色选择
 */
GLaDOSConsole.prototype.syncChatRoleAvailability = function () {
    // 与后端 ExpertIdentityService.supportsExpertIdentity 同口径：只有 web: 会话可绑定专家
    const available = String(this.chatSessionId || '').startsWith('web:');
    const wrap = document.querySelector('.role-trigger-wrap');
    if (wrap) wrap.hidden = !available;
    if (!available) {
        this._chatExpertIdentity = null;
        this.closeChatRolePopover(false);
    }
    return available;
};

/** 拉取专家列表并恢复当前会话的专家身份（会话切换/刷新后调用）。 */
GLaDOSConsole.prototype.loadChatRoleControls = async function () {
    if (!this.syncChatRoleAvailability()) return;
    const sessionKey = this.chatSessionId;
    try {
        // 专家列表失败不阻塞身份恢复；普通助手始终可用（§14）。
        const expertsResp = await this.authFetch('/api/agents');
        if (expertsResp.ok) {
            const data = await expertsResp.json();
            this._chatExperts = data.agents || [];
        } else {
            this._chatExperts = null; // null = 加载失败（区别于空列表）
        }
    } catch (error) {
        GLaDOSLogger.warn('Failed to load experts for role selector:', error);
        this._chatExperts = null;
    }
    // 会话可能已切换：只在返回后仍是同一会话时应用结果，防旧响应覆盖新状态。
    if (this.chatSessionId !== sessionKey) return;
    try {
        const resp = await this.authFetch('/api/sessions/' + encodeURIComponent(sessionKey) + '/expert-identity');
        if (resp.ok) {
            const binding = await resp.json();
            this._chatExpertIdentity = binding.identityBound ? binding : null;
        } else {
            this._chatExpertIdentity = null;
        }
    } catch (error) {
        this._chatExpertIdentity = null;
    }
    this.renderChatRoleControls();
};

/** 渲染角色触发器文案与状态（普通助手/专家/专家不可用）。 */
GLaDOSConsole.prototype.renderChatRoleControls = function () {
    const triggerText = document.getElementById('chatRoleTriggerText');
    const status = document.getElementById('chatRoleStatus');
    if (!triggerText) return;
    const identity = this.chatExpertIdentity();
    if (!identity) {
        triggerText.textContent = '角色：GLaDOS';
        triggerText.dataset.tone = 'normal';
        if (status) status.textContent = '';
        return;
    }
    const available = identity.available !== false;
    triggerText.textContent = '角色：' + (identity.expertNameSnapshot || identity.expertId);
    triggerText.dataset.tone = available ? 'expert' : 'unavailable';
    if (status) {
        if (!available) {
            status.textContent = '专家不可用：' + (identity.unavailableReason || '请重新选择角色');
        } else if (!this._chatModelSelection || !this._chatModelSelection.model) {
            status.textContent = '模型跟随专家'; // §11.1：专家指定模型时 UI 必须可见
        } else {
            status.textContent = '';
        }
    }
};

/** 渲染角色选择弹层选项（最近使用 + 普通助手 + 专家团）。 */
GLaDOSConsole.prototype.renderChatRoleOptions = function (searchTerm) {
    const options = document.getElementById('chatRoleOptions');
    if (!options) return;
    const identity = this.chatExpertIdentity();
    const currentId = identity ? identity.expertId : null;
    const term = (searchTerm || '').toLowerCase().trim();
    const experts = this._chatExperts;
    const matchExpert = (expert) => {
        const name = (expert.name || expert.id || '').toLowerCase();
        const desc = (expert.description || '').toLowerCase();
        const tags = (expert.tags || []).map(t => String(t).toLowerCase());
        return name.includes(term) || desc.includes(term) || tags.some(t => t.includes(term));
    };
    const expertRow = (expert) => {
        const name = expert.name || expert.id;
        const desc = expert.description || '';
        const available = expert.availableForIdentityChat === true;
        const reason = !available
            ? (expert.promptConfigured === false ? '未配置身份 Prompt' : '已停用')
            : '';
        const checked = currentId === expert.id;
        const tags = (expert.tags && expert.tags.length)
            ? ' · ' + expert.tags.map(t => this.escapeHtml(t)).join('/') : '';
        return '<div class="model-option' + (available ? '' : ' is-disabled') + '" role="radio"'
            + ' aria-checked="' + checked + '" aria-disabled="' + (!available) + '" tabindex="' + (available ? '0' : '-1') + '"'
            + ' data-role-expert-id="' + this.escapeHtml(expert.id) + '"'
            + (available ? '' : ' data-role-unavailable="' + reason + '"') + '>'
            + '<span class="role-option-icon" aria-hidden="true">' + (checked ? '●' : '○') + '</span>'
            + '<span class="model-option-body"><span class="model-option-name">' + this.escapeHtml(name)
            + (!available ? ' <small class="role-option-badge">' + reason + '</small>' : '') + '</span>'
            + (desc ? '<small class="role-option-desc">' + this.escapeHtml(desc) + '</small>' : '')
            + '<small class="role-option-meta">'
            + (expert.promptConfigured ? '身份 Prompt：已配置' : '身份 Prompt：未配置')
            + (expert.model ? ' · 模型：' + this.escapeHtml(expert.model) : ' · 模型：跟随默认')
            + (expert.allowedTools && expert.allowedTools.length ? ' · 工具：' + expert.allowedTools.length + ' 项' : ' · 工具：不额外收紧')
            + tags + '</small>'
            + '</span></div>';
    };

    const rows = [];
    // 普通助手（不过滤进搜索——清空选择是显式操作，保留在顶部）
    if (!term) {
        rows.push(
            '<div class="model-option" role="radio" aria-checked="' + (!currentId) + '" tabindex="0" data-role-expert-id="">',
            '  <span class="role-option-icon" aria-hidden="true">○</span>',
            '  <span class="model-option-body"><span class="model-option-name">GLaDOS</span>',
            '  <small class="role-option-desc">使用默认身份和当前主对话配置</small></span>',
            '</div>');
    }
    if (experts === null) {
        rows.push('<p class="empty-state" style="padding:12px;">专家列表加载失败。<button class="btn btn-secondary btn-sm" id="chatRoleRetry">重试</button></p>');
    } else if (!experts.length) {
        rows.push('<p class="empty-state" style="padding:12px;">专家团还没有专家。前往"专家团"页面创建专家后，即可在这里选择身份。</p>');
    } else {
        // 最近使用（P1 增强）：本地记录，最多 3 个，仍在专家列表中的才展示
        if (!term) {
            const recent = this.recentExpertIds()
                .map(id => experts.find(e => e.id === id))
                .filter(Boolean)
                .slice(0, 3);
            if (recent.length) {
                rows.push('<div class="model-group-title">最近使用</div>');
                rows.push(recent.map(expertRow).join(''));
            }
            rows.push('<div class="model-group-title">专家团</div>');
        }
        const visible = term ? experts.filter(matchExpert) : experts;
        rows.push(visible.map(expertRow).join(''));
        if (term && visible.length === 0) {
            rows.push('<p class="empty-state" style="padding:12px;">没有匹配的专家。</p>');
        }
    }
    options.innerHTML = rows.join('');
    const retry = document.getElementById('chatRoleRetry');
    if (retry) retry.onclick = () => this.loadChatRoleControls();
    // 选项点击（每次 innerHTML 重建后重挂）
    options.querySelectorAll('.model-option').forEach(option => {
        option.onclick = (event) => {
            event.stopPropagation();
            this.selectChatRole(option.dataset.roleExpertId || '', option.dataset.roleUnavailable || '');
        };
    });
    // 当前专家的配置版本与"新建专家会话"入口（§10.3 版本可见；P1 增强）
    const note = document.getElementById('chatRoleNote');
    const newSessionBtn = document.getElementById('chatRoleNewSession');
    if (newSessionBtn) {
        newSessionBtn.hidden = !(identity && identity.available !== false);
        newSessionBtn.onclick = (event) => {
            event.stopPropagation();
            this.startNewExpertSession(identity.expertId);
        };
    }
    if (note) {
        // 验收 §3 P1：说明这一轮实际会用什么模型/Provider，而不是只报一个版本号。
        const parts = [];
        if (identity && identity.effectiveModel) {
            const provider = identity.effectiveProvider ? '（' + identity.effectiveProvider + '）' : '';
            const source = identity.effectiveModelSource === 'global-default' ? '沿用全局默认' : '专家指定';
            parts.push('实际生效模型：' + identity.effectiveModel + provider + ' · ' + source);
        }
        if (identity && identity.expertConfigVersion) {
            parts.push('专家配置版本：' + identity.expertConfigVersion);
        }
        if (identity && identity.modelConfigError) {
            // 配置无效必须在发消息之前说清楚，不能让用户发出去才收到 409
            parts.push('⚠ 模型配置无效：' + identity.modelConfigError);
        }
        note.textContent = parts.length
            ? parts.join(' ｜ ')
            : '专家身份只注入预置 Prompt 与模型/工具约束，不改变安全策略与审批。';
        note.classList.toggle('is-warning', !!(identity && identity.modelConfigError));
    }
};

/** 最近使用专家的本地记录（最多 6 个，仅用于排序提示）。 */
GLaDOSConsole.prototype.recentExpertIds = function () {
    try {
        const raw = JSON.parse(localStorage.getItem('glados_recent_experts') || '[]');
        return Array.isArray(raw) ? raw.filter(id => typeof id === 'string') : [];
    } catch (error) {
        return [];
    }
};

GLaDOSConsole.prototype.rememberRecentExpert = function (expertId) {
    if (!expertId) return;
    const next = [expertId].concat(this.recentExpertIds().filter(id => id !== expertId)).slice(0, 6);
    localStorage.setItem('glados_recent_experts', JSON.stringify(next));
};

/** 为当前专家新建会话（不恢复旧会话），用于长上下文时另起一轮（P1 增强）。 */
GLaDOSConsole.prototype.startNewExpertSession = async function (expertId) {
    this.closeChatRolePopover(false);
    try {
        const resp = await this.authFetch('/api/expert-sessions', {
            method: 'POST',
            headers: { 'Content-Type': 'application/json' },
            body: JSON.stringify({ expertId: expertId, resume: false, source: 'role_selector' })
        });
        if (!resp.ok) {
            const data = await resp.json().catch(() => ({}));
            throw new Error(data.error || ('HTTP ' + resp.status));
        }
        const data = await resp.json();
        localStorage.setItem('glados_chat_session', data.sessionKey);
        this.switchChatSession(data.sessionKey);
        this.showToast('已新建与「' + data.expertName + '」的会话', 'success');
    } catch (error) {
        GLaDOSLogger.error('Failed to start new expert session:', error);
        this.showToast('新建专家会话失败：' + error.message, 'error');
    }
};

GLaDOSConsole.prototype.closeChatRolePopover = function (returnFocus) {
    const popover = document.getElementById('chatRolePopover');
    const trigger = document.getElementById('chatRoleTrigger');
    if (!popover || popover.hidden) return;
    popover.hidden = true;
    trigger?.setAttribute('aria-expanded', 'false');
    if (returnFocus) trigger?.focus();
};

GLaDOSConsole.prototype.openChatRolePopover = function () {
    // §8.4.4：同一片输入区同一时间最多一个浮层——生图弹层也要收起
    this.closeImageModePopovers?.(false);
    const popover = document.getElementById('chatRolePopover');
    const trigger = document.getElementById('chatRoleTrigger');
    if (!popover || !trigger) return;
    if (!popover.hidden) {
        this.closeChatRolePopover(true);
        return;
    }
    // 与模型/思考/审批/审计弹层互斥
    this.closeChatComposerPopovers('chatRolePopover');
    const search = document.getElementById('chatRoleSearch');
    if (search && !search.dataset.bound) {
        search.dataset.bound = '1';
        search.oninput = () => this.renderChatRoleOptions(search.value);
    }
    if (search) search.value = '';
    this.renderChatRoleOptions('');
    popover.hidden = false;
    this.anchorPopoverAboveTrigger(popover, trigger);
    trigger.setAttribute('aria-expanded', 'true');
    search?.focus();
};

GLaDOSConsole.prototype.bindChatRolePopover = function () {
    const trigger = document.getElementById('chatRoleTrigger');
    const popover = document.getElementById('chatRolePopover');
    if (!trigger || !popover) return;
    // 页面 partial 每次导航整体重注入：元素级绑定必须每次重挂（赋值式）。
    trigger.onclick = (event) => {
        event.stopPropagation();
        this.openChatRolePopover();
    };
    if (this._chatRolePopoverBound) return;
    // document 级监听只挂一次；内部按 ID 现查元素。
    this._chatRolePopoverBound = true;
    document.addEventListener('click', (event) => {
        const currentTrigger = document.getElementById('chatRoleTrigger');
        const currentPopover = document.getElementById('chatRolePopover');
        if (!currentTrigger || !currentPopover || currentPopover.hidden) return;
        const wrap = currentTrigger.closest('.role-trigger-wrap');
        const path = event.composedPath ? event.composedPath() : [];
        if (wrap && path.includes(wrap)) return;
        if (path.includes(currentPopover)) return;
        this.closeChatRolePopover(false);
    });
    document.addEventListener('keydown', (event) => {
        if (event.key === 'Escape') this.closeChatRolePopover(true);
        if (this.currentPage !== 'chat') return;
        const currentPopover = document.getElementById('chatRolePopover');
        if (!currentPopover || currentPopover.hidden) return;
        // 键盘导航：上下移动 / Enter 选择 / Home/End 定位（§15.2）
        const options = Array.from(currentPopover.querySelectorAll('.model-option[tabindex="0"]'));
        if (!options.length) return;
        const index = options.indexOf(document.activeElement);
        if (event.key === 'ArrowDown') {
            event.preventDefault();
            options[(index + 1) % options.length]?.focus();
        } else if (event.key === 'ArrowUp') {
            event.preventDefault();
            options[(index - 1 + options.length) % options.length]?.focus();
        } else if (event.key === 'Home') {
            event.preventDefault();
            options[0]?.focus();
        } else if (event.key === 'End') {
            event.preventDefault();
            options[options.length - 1]?.focus();
        } else if (event.key === 'Enter' || event.key === ' ') {
            const focused = document.activeElement;
            if (focused && focused.classList.contains('model-option')) {
                event.preventDefault();
                this.selectChatRole(focused.dataset.roleExpertId || '', focused.dataset.roleUnavailable || '');
            }
        }
    });
};

/** 选择角色：空 expertId = 普通助手。unavailableReason 非空时禁止选择。 */
GLaDOSConsole.prototype.selectChatRole = async function (expertId, unavailableReason) {
    if (unavailableReason) {
        this.showToast('该专家当前不可用（' + unavailableReason + '），不能选择', 'warning');
        return;
    }
    const sessionKey = this.chatSessionId;
    this.closeChatRolePopover(false);
    try {
        let binding;
        if (!expertId) {
            // 切回普通助手：解除绑定，会话回到普通分组（§13.3）
            const resp = await this.authFetch('/api/sessions/' + encodeURIComponent(sessionKey) + '/expert-identity',
                { method: 'DELETE' });
            if (!resp.ok) throw new Error(await this.getResponseErrorMessage(resp, '解除专家身份失败'));
            binding = await resp.json();
            this._chatExpertIdentity = null;
            if (this.chatSessionId === sessionKey) {
                this.showToast('已切回 GLaDOS，后续消息不再注入专家身份 Prompt', 'success');
            }
        } else {
            const hadMessages = this.chatExpertIdentity() === null
                && (document.getElementById('chatMessages')?.children.length || 0) > 0;
            const switching = this.chatExpertIdentity() && this.chatExpertIdentity().expertId !== expertId;
            const resp = await this.authFetch('/api/sessions/' + encodeURIComponent(sessionKey) + '/expert-identity', {
                method: 'PUT',
                headers: { 'Content-Type': 'application/json' },
                body: JSON.stringify({ expertId: expertId, createdFrom: 'role_selector' })
            });
            if (!resp.ok) {
                const body = await resp.json().catch(() => ({}));
                throw new Error(body.error || ('绑定专家身份失败（HTTP ' + resp.status + '）'));
            }
            binding = await resp.json();
            this._chatExpertIdentity = {
                identityBound: true,
                expertId: binding.expertId,
                expertNameSnapshot: binding.expertName,
                expertConfigVersion: binding.configVersion,
                conversationGroup: binding.conversationGroup,
                available: true
            };
            this.rememberRecentExpert(binding.expertId);
            if (this.chatSessionId === sessionKey) {
                // §5.5 切换提示：已有消息不改写
                this.showToast('即将使用「' + binding.expertName + '」的预置身份。已有消息不会被改写，' +
                    (switching || hadMessages ? '后续消息将使用该专家的预置身份。' : '。'), 'success');
            }
        }
        if (this.chatSessionId === sessionKey) {
            this.renderChatRoleControls();
            this.loadChatSessions(); // 会话进入/移出"专家团"分组后刷新侧栏
        }
    } catch (error) {
        GLaDOSLogger.error('Failed to change chat role:', error);
        this.showToast('角色切换失败：' + error.message, 'error');
    }
};
