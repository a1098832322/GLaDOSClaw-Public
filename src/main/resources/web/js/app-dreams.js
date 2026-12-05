// GLaDOS Web Console - 记忆与梦境页面（需求 §4-§9 / §12）
//
// 四个一级视图：对话日记 / 记忆库 / 复盘与改进 / 梦境设置。
// 数据来源：
//   GET  /api/memory                        （stats / dreaming / schedule / diary / optimization）
//   GET  /api/memory/diary/today            （结构化对话日记）
//   POST /api/memory/diary/generate         （整理今天）
//   PUT|DELETE /api/memory/diary/exclusions/{sessionKey}
//   GET  /api/memory/library?type=          （短期 / 长期 / 已归档）
//   POST /api/memory/candidates/{id}/confirm|ignore，PUT /api/memory/candidates/{id}
//   POST /api/memory/entries/{id}/remove|restore，GET /api/memory/entries/{id}/sources
//   GET  /api/memory/review-summary，GET /api/memory/review-items?type=
//   POST /api/reflection/proposals/{id}/approve|reject|apply
//   POST /api/reflection/prompt-variants/{id}/apply|reject，POST .../rollback
// 安全：所有动态内容经 escapeHtml 转义，整理记录按纯文本渲染，不用 innerHTML 拼接
// 未经转义的服务端数据（防 XSS）。审批动作按类型分别调用各自 API，不做通用 approve。
(function () {

    // 运行结果状态 → 面向普通用户的中文说明
    const RUN_STATUS_LABELS = {
        completed: '已完成',
        success: '已完成',
        no_changes: '无变化（自上次整理以来没有新增可整理内容）',
        skipped_cooldown: '已跳过（冷却或退避中）',
        skipped_busy: '已跳过（上一次整理仍在进行）',
        no_candidates: '无可用候选（没有内容达到加入长期记忆的条件）',
        partial_failure: '部分完成（个别环节未成功，见运行记录）',
        failed: '上次整理未完成',
        degraded: '本次未完成全部整理',
        no_provider: '未运行（尚未配置可用的模型）',
        disabled: '已停用',
        idle: '空闲（未达到整理条件）',
        never_run: '尚未运行',
        scheduled: '已排程',
        stopped: '已停止'
    };

    // 相位标题 → 中文（整理记录里的历史标题）
    const PHASE_TITLE_LABELS = {
        'Light Sleep': '浅睡',
        'REM Sleep': '快速眼动期',
        'Deep Sleep': '深睡',
        'Deep Sleep (degraded)': '深睡（未完成）',
        'Grounded Backfill': '归档记忆摘录',
        'Manual Promotion': '手动加入长期记忆',
        'Consolidation': '整合',
        'Daily Diary': '对话日记'
    };

    // 候选取舍原因 → 面向普通用户的解释
    const CANDIDATE_REASON_LABELS = {
        untrusted_or_system_origin: '来源待确认（来自系统或未经确认的来源）',
        non_interactive_session: '非交互会话（如定时任务、主动检查、子代理）',
        recalled_content: '由召回内容派生，不能自我强化为可信证据',
        recall_count_below_threshold: '使用证据不足（尚未在对话中被有效使用）',
        unique_queries_below_threshold: '使用证据不足（缺少不同场景的使用记录）',
        score_below_threshold: '评分不足',
        missing_candidate: '候选数据缺失',
        user_rejected: '你已忽略'
    };

    // 日记状态 → 用户文案（需求 §5.8）
    const DIARY_STATUS_LABELS = {
        NOT_GENERATED: '今天还没有对话日记',
        GENERATING: '正在回顾今天的主对话',
        COMPLETED: '日记已更新',
        PARTIAL: '部分会话未能整理',
        NO_CONTENT: '今天还没有可归档的主对话',
        FAILED: '日记生成失败，可重试',
        EXCLUDED: '用户已排除此会话'
    };

    // 记忆来源徽标（需求 §7.5）：必须有文字，不只靠颜色；措辞不用"待确认"以免显得紧急
    const MEMORY_SOURCE_LABELS = {
        user_confirmed: '用户确认',
        repeated_use: '重复使用',
        ai_pending: 'AI 观察中',
        tool_reflection: '工具反思',
        archived: '历史归档'
    };

    const REVIEW_TYPE_LABELS = { memory: '记忆' };

    // 反思类型 → 用户文案（需求 §6.3）
    const REFLECTION_TYPE_LABELS = {
        user_correction: '用户纠正',
        ai_error: 'AI 问题',
        tool_failure: '工具失败',
        decision: '决定复核'
    };

    const VIEW_STORAGE_KEY = 'glados_dreams_view';
    // §5.5：四个任务导向视图
    const VIEWS = ['overview', 'library', 'activity', 'settings'];
    // 旧版本存过的视图名 → 新视图：避免升级后落到一个不存在的视图
    const VIEW_ALIASES = { diary: 'activity', review: 'activity' };
    const ACTIVITY_PANELS = ['journal', 'decisions'];

    // ==================== 页面入口 ====================

    GLaDOSConsole.prototype.loadDreamsPage = async function () {
        this.bindDreamsTabs();
        this.bindDreamsActions();

        const view = this.currentDreamsView();
        this.switchDreamsView(view, { silent: true });
        this.switchDreamsActivity(this.currentDreamsActivity(), { silent: true });

        await this.loadDreamsSummary();
        await this.loadDreamsView(view);
    };

    GLaDOSConsole.prototype.bindDreamsTabs = function () {
        const tabs = Array.from(document.querySelectorAll('#page-dreams [data-dreams-view]'));
        tabs.forEach(tab => {
            if (tab.dataset.bound === '1') return;
            tab.dataset.bound = '1';
            tab.addEventListener('click', () => this.switchDreamsView(tab.dataset.dreamsView));
        });
        const libraryTabs = Array.from(document.querySelectorAll('#page-dreams [data-dreams-library]'));
        libraryTabs.forEach(tab => {
            if (tab.dataset.bound === '1') return;
            tab.dataset.bound = '1';
            tab.addEventListener('click', () => {
                const type = tab.dataset.dreamsLibrary;
                // MX-09：切换分类时页码回 1，避免上一分类的页码带入导致假空分类。
                if (this._dreamsLibraryType !== type) this._dreamsLibraryPage = 1;
                this._dreamsLibraryType = type;
                this.loadDreamsLibrary(type);
            });
        });
        const reviewTabs = Array.from(document.querySelectorAll('#page-dreams [data-dreams-review]'));
        reviewTabs.forEach(tab => {
            if (tab.dataset.bound === '1') return;
            tab.dataset.bound = '1';
            tab.addEventListener('click', () => {
                this._dreamsReviewType = tab.dataset.dreamsReview;
                this.loadDreamsReview(tab.dataset.dreamsReview);
            });
        });
        // 活动与决策二级筛选：活动记录（只读）与需要你决策
        const activityTabs = Array.from(document.querySelectorAll('#page-dreams [data-dreams-activity]'));
        activityTabs.forEach(tab => {
            if (tab.dataset.bound === '1') return;
            tab.dataset.bound = '1';
            tab.addEventListener('click', () => this.switchDreamsActivity(tab.dataset.dreamsActivity));
        });
        // MX-11：键盘可达。监听挂在 tablist 元素上而不是 document，避免抢走
        // textarea / 搜索框里的方向键。partial 每次导航重注入时父元素也是新节点，
        // 因此这里的 dataset 守卫与元素级绑定同生命周期。
        this.bindDreamsTabKeys(tabs[0] && tabs[0].parentElement, () => tabs,
            next => this.switchDreamsView(next.dataset.dreamsView, { focus: true }));
        this.bindDreamsTabKeys(activityTabs[0] && activityTabs[0].parentElement, () => activityTabs,
            next => this.switchDreamsActivity(next.dataset.dreamsActivity, { focus: true }));
    };

    /**
     * tablist 的 roving tabindex 键盘导航（←/→/Home/End），与 modelTab 一致。
     *
     * <p>只处理焦点在组内成员上的按键：Tab 顺序里整组只有一个"站"，方向键在组内移动。</p>
     */
    GLaDOSConsole.prototype.bindDreamsTabKeys = function (tablist, getTabs, onSelect) {
        if (!tablist || tablist.dataset.tabKeysBound === '1') return;
        tablist.dataset.tabKeysBound = '1';
        tablist.addEventListener('keydown', event => {
            const tabs = (getTabs() || []).filter(Boolean);
            const index = tabs.indexOf(document.activeElement);
            if (index === -1) return;
            let next = null;
            if (event.key === 'ArrowRight' || event.key === 'ArrowDown') next = tabs[(index + 1) % tabs.length];
            else if (event.key === 'ArrowLeft' || event.key === 'ArrowUp') next = tabs[(index - 1 + tabs.length) % tabs.length];
            else if (event.key === 'Home') next = tabs[0];
            else if (event.key === 'End') next = tabs[tabs.length - 1];
            if (!next) return;
            event.preventDefault();
            onSelect(next);
        });
    };

    GLaDOSConsole.prototype.bindDreamsActions = function () {
        const bind = (id, handler) => {
            const element = document.getElementById(id);
            if (!element || element.dataset.bound === '1') return;
            element.dataset.bound = '1';
            element.addEventListener('click', handler);
        };
        bind('dreamsRefreshBtn', () => this.loadDreamsPage());
        bind('dreamsOverviewRefreshBtn', () => this.loadDreamsOverview());
        bind('dreamsLibraryRefreshBtn', () => this.loadDreamsLibrary(this.currentLibraryType()));
        bind('dreamsActivityRefreshBtn', () => this.loadDreamsView('activity'));
        bind('dreamsGenerateDiaryBtn', () => this.generateDreamsDiary());
        bind('dreamsSummaryRetryBtn', () => this.loadDreamsPage());
        bind('dreamsSummaryRunLogBtn', () => {
            this.switchDreamsView('settings');
            const details = document.getElementById('dreamsRunDetails');
            if (details) details.open = true;
        });
        bind('dreamsOpenFileBtn', () => this.openDreamsFile());
        bind('dreamsAutomationEvaluateBtn', () => this.evaluateShadowNow());
        bind('dreamsScheduleEditBtn', () => this.openDreamsScheduleEditor());
        bind('dreamsOverviewPolicySettingsBtn', () => {
            this.switchDreamsView('settings');
            const anchor = document.getElementById('dreamsAutomationTier');
            if (anchor) anchor.scrollIntoView({ behavior: 'smooth', block: 'center' });
        });
        bind('dreamsOverviewSavedAllBtn', () => {
            // MX-09：从概览跳转到“长期记忆”也属于切换分类，页码回 1。
            if (this._dreamsLibraryType !== 'long_term') this._dreamsLibraryPage = 1;
            this._dreamsLibraryType = 'long_term';
            this.switchDreamsView('library');
        });

        const includeDiary = document.getElementById('dreamsIncludeDiary');
        if (includeDiary && includeDiary.dataset.bound !== '1') {
            includeDiary.dataset.bound = '1';
            includeDiary.addEventListener('change', () => this.renderDreamsRunLog());
        }
        const enabledToggle = document.getElementById('dreamsEnabledToggle');
        if (enabledToggle && enabledToggle.dataset.bound !== '1') {
            enabledToggle.dataset.bound = '1';
            enabledToggle.addEventListener('change', () => this.setDreamsEnabled(enabledToggle.checked));
        }
        const tierSelect = document.getElementById('dreamsAutomationTier');
        if (tierSelect && tierSelect.dataset.bound !== '1') {
            tierSelect.dataset.bound = '1';
            tierSelect.addEventListener('change', () => this.setDreamsAutomationTier(tierSelect.value));
        }

        // MX-09：记忆库搜索（防抖）、排序与分页
        const librarySearch = document.getElementById('dreamsLibrarySearch');
        if (librarySearch && librarySearch.dataset.bound !== '1') {
            librarySearch.dataset.bound = '1';
            librarySearch.addEventListener('input', () => {
                clearTimeout(this._dreamsLibrarySearchTimer);
                this._dreamsLibrarySearchTimer = setTimeout(() => {
                    this._dreamsLibraryQ = librarySearch.value || '';
                    this._dreamsLibraryPage = 1;
                    this.loadDreamsLibrary(this.currentLibraryType());
                }, 300);
            });
        }
        const librarySort = document.getElementById('dreamsLibrarySort');
        if (librarySort && librarySort.dataset.bound !== '1') {
            librarySort.dataset.bound = '1';
            librarySort.addEventListener('change', () => {
                this._dreamsLibrarySort = librarySort.value;
                this._dreamsLibraryPage = 1;
                this.loadDreamsLibrary(this.currentLibraryType());
            });
        }
        bind('dreamsLibraryPrev', () => {
            this._dreamsLibraryPage = Math.max(1, (this._dreamsLibraryPage || 1) - 1);
            this.loadDreamsLibrary(this.currentLibraryType());
        });
        bind('dreamsLibraryNext', () => {
            this._dreamsLibraryPage = (this._dreamsLibraryPage || 1) + 1;
            this.loadDreamsLibrary(this.currentLibraryType());
        });
    };

    /** 上次停留的视图；首次使用默认「概览」（需求 §5.5）。旧值按别名迁移。 */
    GLaDOSConsole.prototype.currentDreamsView = function () {
        let stored = null;
        try {
            stored = localStorage.getItem(VIEW_STORAGE_KEY);
        } catch (error) {
            stored = null;
        }
        return this.normalizeDreamsView(stored);
    };

    /** 视图名归一化：旧版 diary/review 映射到活动与决策，未知值回到概览。 */
    GLaDOSConsole.prototype.normalizeDreamsView = function (view) {
        if (VIEW_ALIASES[view]) return VIEW_ALIASES[view];
        return VIEWS.includes(view) ? view : 'overview';
    };

    GLaDOSConsole.prototype.switchDreamsView = function (view, options = {}) {
        const target = this.normalizeDreamsView(view);
        this._dreamsView = target;
        try {
            localStorage.setItem(VIEW_STORAGE_KEY, target);
        } catch (error) {
            /* 隐私模式下写入失败不影响使用 */
        }
        VIEWS.forEach(name => {
            const panel = document.getElementById('dreamsView' + this.dreamsViewSuffix(name));
            if (panel) panel.hidden = name !== target;
            const tab = document.getElementById('dreamsTab' + this.dreamsViewSuffix(name));
            if (tab) {
                tab.classList.toggle('active', name === target);
                tab.setAttribute('aria-selected', name === target ? 'true' : 'false');
                // MX-11：roving tabindex，Tab 键整组只停一次，组内靠方向键走。
                tab.tabIndex = name === target ? 0 : -1;
                if (options.focus && name === target) tab.focus();
            }
        });
        if (!options.silent) this.loadDreamsView(target);
    };

    GLaDOSConsole.prototype.dreamsViewSuffix = function (view) {
        return view.charAt(0).toUpperCase() + view.slice(1);
    };

    GLaDOSConsole.prototype.currentDreamsActivity = function () {
        return ACTIVITY_PANELS.includes(this._dreamsActivity) ? this._dreamsActivity : 'journal';
    };

    /** 活动与决策的二级筛选：journal（活动记录）/ decisions（需要你决策）。 */
    GLaDOSConsole.prototype.switchDreamsActivity = function (panel, options = {}) {
        const target = ACTIVITY_PANELS.includes(panel) ? panel : 'journal';
        this._dreamsActivity = target;
        ACTIVITY_PANELS.forEach(name => {
            const element = document.getElementById(
                'dreamsActivity' + this.dreamsViewSuffix(name));
            if (element) element.hidden = name !== target;
            const tab = document.querySelector(
                `#page-dreams [data-dreams-activity="${name}"]`);
            if (tab) {
                tab.classList.toggle('active', name === target);
                tab.setAttribute('aria-selected', name === target ? 'true' : 'false');
                tab.tabIndex = name === target ? 0 : -1;
                if (options.focus && name === target) tab.focus();
            }
        });
        if (options.silent) return;
        return target === 'decisions'
            ? this.loadDreamsReview(this.currentReviewType())
            : this.loadDreamsDiary();
    };

    GLaDOSConsole.prototype.loadDreamsView = function (view) {
        switch (view) {
            case 'library': return this.loadDreamsLibrary(this.currentLibraryType());
            case 'activity': return this.switchDreamsActivity(this.currentDreamsActivity());
            case 'settings': return this.loadDreamsSettings();
            case 'overview':
            default: return this.loadDreamsOverview();
        }
    };

    GLaDOSConsole.prototype.currentLibraryType = function () {
        return ['short_term', 'long_term', 'archived'].includes(this._dreamsLibraryType)
            ? this._dreamsLibraryType : 'short_term';
    };

    GLaDOSConsole.prototype.currentReviewType = function () {
        return ['all', 'memory'].includes(this._dreamsReviewType)
            ? this._dreamsReviewType : 'all';
    };

    // ==================== 顶部运行摘要（§4.3） ====================

    GLaDOSConsole.prototype.loadDreamsSummary = async function () {
        const scheduleEl = document.getElementById('dreamsSchedule');
        this.renderDataState(scheduleEl, 'loading');
        try {
            // ARC-02：状态请求按页面 key 串行化，重复进入/刷新时旧响应作废。
            const response = await this.guardedRequest('dreams:status', '/api/memory');
            if (!response) return;
            const data = await response.json();
            if (!response.ok) {
                const state = this.getHttpState(response);
                const detail = data.error || `记忆与梦境状态加载失败（HTTP ${response.status}）`;
                this.renderDataState(scheduleEl, state, { detail, onRetry: () => this.loadDreamsPage() });
                this.renderDreamsSummaryFailure(detail);
                return;
            }
            this._dreamsData = data;
            this.renderDreamsSummary(data);
            await this.loadDreamsCounts();
        } catch (error) {
            GLaDOSLogger.error('Failed to load dreams status:', error);
            this.renderDataState(scheduleEl, 'error', { detail: error.message, onRetry: () => this.loadDreamsPage() });
            this.renderDreamsSummaryFailure(error.message);
        }
    };

    /** 待确认数量：优先用聚合接口；读取失败绝不当作 0，也不清空已有成功值。 */
    GLaDOSConsole.prototype.loadDreamsCounts = async function () {
        // MX-02：计数必须分 loading/ready/error。首次失败显示「无法读取」+ 重试；
        // 已有成功值可保留，但下次渲染会标注「上次读取」语义（不再伪装成最新 0）。
        this._dreamsReviewCountsState = this._dreamsReviewCountsState || 'loading';
        this._dreamsLibraryCountsState = this._dreamsLibraryCountsState || 'loading';

        let counts = null;
        try {
            const response = await this.authFetch('/api/memory/review-summary');
            if (response.ok) counts = (await response.json()).counts || null;
        } catch (error) {
            GLaDOSLogger.warn('Review summary unavailable:', error.message);
        }
        const validReview = counts && typeof counts.total === 'number';
        this._dreamsReviewCountsState = validReview ? 'ready' : 'error';
        if (validReview) {
            this._dreamsReviewCounts = counts;
            // MX-02：记下成功时间。失败时数值仍可展示，但必须注明是"上次读取"的，
            // 不能让用户把陈旧计数当成当前状态。
            this._dreamsReviewCountsAt = Date.now();
        }

        let libraryCounts = null;
        try {
            const response = await this.authFetch('/api/memory/library?type=short_term&countsOnly=true');
            if (response.ok) libraryCounts = (await response.json()).counts || null;
        } catch (error) {
            GLaDOSLogger.warn('Memory library counts unavailable:', error.message);
        }
        const validLibrary = libraryCounts && typeof libraryCounts.short_term === 'number'
            && typeof libraryCounts.long_term === 'number';
        this._dreamsLibraryCountsState = validLibrary ? 'ready' : 'error';
        if (validLibrary) {
            this._dreamsLibraryCounts = libraryCounts;
            this._dreamsLibraryCountsAt = Date.now();
        }

        const shortEl = document.getElementById('dreamsSummaryShort');
        const longEl = document.getElementById('dreamsSummaryLong');
        const pendingEl = document.getElementById('dreamsSummaryPending');
        // MX-02：陈旧值要自报家门。有缓存但要注明"上次读取 <时间>"，
        // 从未成功过才说"无法读取"——两者混同会让失败看起来像"确实没有"。
        const staleNote = at => (at ? `（上次读取 ${this.formatDreamsTime(at)}）` : '（上次读取时间未知）');
        const libraryValue = key => {
            if (this._dreamsLibraryCounts) {
                const value = String(this._dreamsLibraryCounts[key] ?? 0);
                return this._dreamsLibraryCountsState === 'error'
                    ? value + staleNote(this._dreamsLibraryCountsAt) : value;
            }
            return this._dreamsLibraryCountsState === 'error' ? '无法读取' : '…';
        };
        const pendingValue = () => {
            if (this._dreamsReviewCounts) {
                const value = String(this._dreamsReviewCounts.memory ?? 0);
                return this._dreamsReviewCountsState === 'error'
                    ? value + staleNote(this._dreamsReviewCountsAt) : value;
            }
            return this._dreamsReviewCountsState === 'error' ? '无法读取' : '…';
        };
        if (shortEl) shortEl.textContent = libraryValue('short_term');
        if (longEl) longEl.textContent = libraryValue('long_term');
        if (pendingEl) pendingEl.textContent = pendingValue();
        if (this._dreamsReviewCounts) {
            // §5.6：徽标只数需决策项。这里一次把三类都喂进去，避免只更新 memory
            // 时徽标要等 30s 周期刷新才补齐；counts.tool 已是"待决策"口径，
            // 已批准待应用走 toolApproved，不进徽标。
            this.updateEvolutionReviewBadge({
                memory: this._dreamsReviewCounts.memory,
                prompts: 0,
                proposals: 0
            });
        }
        this.renderDreamsLibrarySubtabs();
        this.renderDreamsReviewCounts();
        this.renderDreamsOverviewDecisions();
    };

    /**
     * MX-03：`schedule.enabled` 缺失或非布尔时，不能把「不是 false」当成已启用——
     * 那会把「未读到状态」渲染成「已启用 / 下次整理 有具体时间」，用户据此以为服务在跑。
     * 这里统一收口判定，摘要、设置页、复选框三处同源。
     */
    GLaDOSConsole.prototype.dreamsEnabledState = function (schedule) {
        const known = !!schedule && typeof schedule.enabled === 'boolean';
        return { known: known, enabled: known ? schedule.enabled === true : null };
    };

    /** 与 dreamsEnabledState 配对的文案，未知时不得写成「已停用」（那是另一个断言）。 */
    GLaDOSConsole.prototype.dreamsEnabledLabel = function (state) {
        if (!state || !state.known) return '状态未知';
        return state.enabled ? '已启用' : '已停用';
    };

    GLaDOSConsole.prototype.renderDreamsSummary = function (data) {
        const dreaming = data.dreaming || {};
        const schedule = data.schedule || {};
        const stats = data.stats || {};
        const enabledState = this.dreamsEnabledState(schedule);
        const enabledKnown = enabledState.known;
        const enabled = enabledKnown && enabledState.enabled === true;
        const enabledToggle = document.getElementById('dreamsEnabledToggle');
        if (enabledToggle) {
            // 未知时不改勾选：把用户眼前已是「开」的开关翻成「关」比留着旧值更误导。
            if (enabledKnown) enabledToggle.checked = enabled;
            enabledToggle.disabled = !enabledKnown;
        }

        const lastStatus = schedule.lastRunStatus || dreaming.lastRunStatus || 'never_run';
        const statusLabel = this.dreamsStatusLabel(lastStatus);
        const reason = schedule.lastRunMessage || dreaming.lastRunMessage || '';
        const running = Boolean(schedule.sweepInFlight);

        const summaryState = document.getElementById('dreamsSummaryState');
        const summaryResult = document.getElementById('dreamsSummaryResult');
        const summaryLast = document.getElementById('dreamsSummaryLast');
        const summaryNext = document.getElementById('dreamsSummaryNext');
        const summaryHint = document.getElementById('dreamsSummaryHint');
        const summaryActions = document.getElementById('dreamsSummaryActions');
        // MX-03：启停状态与上次结果拆开，不凭 enabled 推断服务健康，也不把两者拼成一句话
        const failing = /failed|degraded|partial|no_provider/.test(lastStatus);

        if (summaryState) {
            summaryState.textContent = `自动整理：${this.dreamsEnabledLabel(enabledState)}`;
            // 未知同样报警：无法确认在跑，不该看起来一切正常。
            summaryState.classList.toggle('is-warning', !enabledKnown || !enabled || failing);
        }
        if (summaryResult) {
            summaryResult.textContent = running ? '正在整理…' : statusLabel;
            summaryResult.classList.toggle('is-warning', failing);
        }
        if (summaryLast) summaryLast.textContent = this.formatDreamsTime(schedule.lastRunAtMs);
        if (summaryNext) {
            // 未知时不能拿 nextRunAtMs 当证据：那个字段可能来自旧快照。
            summaryNext.textContent = !enabledKnown
                ? '未知'
                : (enabled ? this.formatDreamsTime(schedule.nextRunAtMs) : '—');
        }

        const pendingCandidates = Number(stats.promotion_candidates || 0);
        if (summaryHint) {
            // §8.3.1：普通候选不使用"紧急/必须处理"语义，只说可以怎么处理
            // MX-03：只有确知已停用才说「已停用」；未知时给的是"重新读取状态"这条可行动作。
            const nextStep = (enabledKnown && !enabled)
                ? '梦境整理已停用：在「设置」里可以重新启用。'
                : (failing
                    ? `上次整理未完成${reason ? `：${reason}` : ''}。可重新读取状态，或查看运行记录。`
                    : (pendingCandidates > 0
                        ? `有 ${pendingCandidates} 条记忆符合加入条件，可在「活动与决策」中逐条确认。`
                        : '当前没有需要你决策的内容；新内容会在后续整理中自动评估。'));
            summaryHint.hidden = false;
            summaryHint.textContent = nextStep;
        }
        // 仅在"确知已停用"时收起重读入口；未知也要能点，否则用户无从把状态读出来。
        if (summaryActions) {
            summaryActions.hidden = !(failing && (!enabledKnown || enabled));
        }

        // 原始参数只出现在「梦境设置 → 高级设置」，首屏不展示 Cron / runId / 内部枚举
        this._dreamsSchedule = schedule;
        this._dreamsDreaming = dreaming;
        this._dreamsStats = stats;
    };

    GLaDOSConsole.prototype.renderDreamsSummaryFailure = function (detail) {
        const summaryState = document.getElementById('dreamsSummaryState');
        if (summaryState) {
            summaryState.textContent = '状态读取失败';
            summaryState.classList.add('is-warning');
        }
        const summaryResult = document.getElementById('dreamsSummaryResult');
        if (summaryResult) {
            summaryResult.textContent = '暂时无法读取';
            summaryResult.classList.add('is-warning');
        }
        const hint = document.getElementById('dreamsSummaryHint');
        if (hint) {
            hint.hidden = false;
            hint.textContent = detail;
        }
        const actions = document.getElementById('dreamsSummaryActions');
        if (actions) actions.hidden = false;
    };

    // ==================== 视图一：概览（§5.5） ====================

    GLaDOSConsole.prototype.loadDreamsOverview = async function () {
        await Promise.all([
            this.loadDreamsCounts(),
            this.loadDreamsAutomation(),
            this.loadDreamsOverviewSaved()
        ]);
        this.renderDreamsOverviewDecisions();
        this.renderDreamsOverviewRecent();
        this.renderDreamsOverviewPolicy();
    };

    /** 自动化状态（需求 §5.3 / §5.6）：影子评估、档位与最近决策。 */
    GLaDOSConsole.prototype.loadDreamsAutomation = async function () {
        const recent = document.getElementById('dreamsOverviewRecent');
        try {
            const response = await this.authFetch('/api/memory/automation');
            if (!response.ok) throw new Error('HTTP ' + response.status);
            this._dreamsAutomation = await response.json();
        } catch (error) {
            GLaDOSLogger.warn('Dreams automation unavailable:', error.message);
            this._dreamsAutomation = null;
        }
        this.renderDreamsAutomationSettings();
        return this._dreamsAutomation;
    };

    /** 概览「需要你决策」：只有这里的分项才计入导航徽标。 */
    GLaDOSConsole.prototype.renderDreamsOverviewDecisions = function () {
        const target = document.getElementById('dreamsOverviewDecisions');
        const hint = document.getElementById('dreamsOverviewDecisionsHint');
        if (!target) return;
        const state = this._dreamsReviewCountsState || 'loading';
        if (state !== 'ready') {
            this.renderDataState(target, state === 'error' ? 'error' : 'loading', {
                detail: state === 'error' ? '待决策数量暂时无法读取。' : undefined,
                onRetry: state === 'error' ? () => this.loadDreamsCounts() : undefined
            });
            if (hint) hint.textContent = '';
            return;
        }
        const counts = this._dreamsReviewCounts || {};
        const memory = Number(counts.memory || 0);
        // Prompt/工具改进已自动应用，不再计入记忆页面的人工决策总数。
        const total = memory;

        target.innerHTML = this.dreamsDecisionCard('记忆', memory, 'memory');
        if (hint) {
            hint.textContent = total === 0
                ? '当前没有需要你决策的记忆事项。回答方式改进和工具修复达到安全阈值后会自动应用。'
                : `共 ${total} 条记忆需要你决策。回答方式改进和工具修复达到安全阈值后会自动应用。`;
        }
    };

    GLaDOSConsole.prototype.dreamsDecisionCard = function (label, count, type) {
        return `<button class="dreams-review-count${count === 0 ? ' is-zero' : ''}" type="button"
                        data-app-action="openDreamsDecisions" data-app-args="${this.actionArgsValue([type])}">
                    <span class="dreams-review-count-value">${count}</span>
                    <span class="dreams-review-count-title">${this.escapeHtml(label)}</span>
                    <span class="dreams-review-count-desc">在「活动与决策」中处理</span>
                </button>`;
    };

    /** 跳到「活动与决策 → 需要你决策」并按类型筛选。 */
    GLaDOSConsole.prototype.openDreamsDecisions = function (type) {
        const wanted = ['all', 'memory'].includes(type) ? type : 'all';
        this._dreamsReviewType = wanted;
        this.switchDreamsView('activity', { silent: true });
        this.switchDreamsActivity('decisions', { silent: true });
        return this.loadDreamsReview(wanted);
    };

    /** 概览「最近自动变更」：影子决策 + 已发生的晋升（可撤销）。 */
    GLaDOSConsole.prototype.renderDreamsOverviewRecent = function () {
        const target = document.getElementById('dreamsOverviewRecent');
        const note = document.getElementById('dreamsOverviewRecentNote');
        if (!target) return;
        const automation = this._dreamsAutomation;
        if (!automation) {
            this.renderDataState(target, 'error', {
                detail: '自动策略状态加载失败', onRetry: () => this.loadDreamsAutomation()
            });
            if (note) note.textContent = '';
            return;
        }
        const records = Array.isArray(automation.recentDecisions) ? automation.recentDecisions : [];
        if (note) {
            note.textContent = automation.shadowEnabled
                ? '仅评估，尚未保存'
                : '预览已关闭';
        }
        const wouldPromote = records.filter(r => r.decision === 'WOULD_PROMOTE');
        if (wouldPromote.length === 0) {
            this.renderDataState(target, 'empty', {
                emptyTitle: '暂无自动整理预览',
                emptyDetail: automation.shadowEnabled
                    ? '还没有候选满足当前档位的自动晋升条件；满足后会在这里列出原因。'
                    : '预览已关闭，不会产生评估记录。'
            });
            return;
        }
        target.innerHTML = wouldPromote.slice(0, 10).map(record => `
            <article class="dreams-review-item">
                <div class="dreams-review-item-head">
                    <span class="dreams-review-item-title">${this.escapeHtml(record.contentPreview || '（无预览）')}</span>
                    <span class="dreams-review-status">${automation.shadowEnabled ? '仅评估，尚未保存' : '已评估'}</span>
                </div>
                <p class="dreams-review-item-meta">${this.escapeHtml(this.dreamsShadowReason(record.reason))} · 评分 ${Number(record.score || 0).toFixed(2)}</p>
            </article>`).join('');
    };

    /** 影子决策理由 → 用户能看懂的说法。 */
    GLaDOSConsole.prototype.dreamsShadowReason = function (reason) {
        const labels = {
            meets_automation_policy: '满足当前档位的全部条件',
            user_requested: '你明确要求记住',
            score_below_threshold: '评分未达档位门槛',
            insufficient_stability_evidence: '稳定性证据不足，继续观察',
            sensitive_content: '疑似敏感内容，需要你确认',
            conflict_with_long_term: '与已有长期记忆冲突，需要你决定',
            content_too_long: '内容超出长度上限',
            run_promotion_cap_reached: '达到单次上限，下轮再评估',
            daily_promotion_cap_reached: '达到当日上限，明天再评估'
        };
        return labels[reason] || reason || '未说明';
    };

    /** 概览「自动策略」：填充最需要知道的三件事 + 调整设置入口（MX-04）。 */
    GLaDOSConsole.prototype.renderDreamsOverviewPolicy = function () {
        const target = document.getElementById('dreamsOverviewPolicy');
        const note = document.getElementById('dreamsOverviewPolicyNote');
        if (!target) return;
        const automation = this._dreamsAutomation;
        if (!automation) {
            this.renderDataState(target, 'error', {
                detail: '自动策略状态加载失败。', onRetry: () => this.loadDreamsAutomation()
            });
            if (note) note.textContent = '';
            return;
        }
        const modeOff = String(automation.mode) === 'off' || automation.shadowEnabled === false;
        const rows = [
            ['当前自动化', modeOff ? '关闭' : '仅预览，不保存'],
            ['自动化档位', this.dreamsAutomationTierLabel(automation.tier)],
            ['需要你做什么', modeOff
                ? '自动化评估已关闭，不会产生新的评估记录。'
                : '满足条件的候选只会被评估并记录原因，不会写入长期记忆；真正需要你确认的会出现在「活动与决策」。'],
            ['撤销', modeOff
                ? '无需撤销：当前没有自动写入。'
                : '当前仅预览、尚未写入，无需撤销；未来若开放自动写入，会提供对应撤销入口。']
        ];
        this.renderDreamsKv(target, rows);
        if (note) note.textContent = modeOff ? '已关闭' : '仅预览，不写入长期记忆';
    };

    /** 概览「已保存的长期记忆」：只用真实长期记忆成员集合，按记录时间排序取最近 3 条（MX-06）。 */
    GLaDOSConsole.prototype.loadDreamsOverviewSaved = async function () {
        const target = document.getElementById('dreamsOverviewSaved');
        if (!target) return;
        this.renderDataState(target, 'loading');
        try {
            const response = await this.authFetch(
                '/api/memory/library?type=long_term&sort=created_desc&page=1&pageSize=3');
            const payload = await response.json();
            if (!response.ok) {
                this.renderDataState(target, this.getHttpState(response), {
                    detail: payload.error || '已保存的长期记忆读取失败',
                    onRetry: () => this.loadDreamsOverviewSaved()
                });
                return;
            }
            this.renderDreamsOverviewSaved(payload);
        } catch (error) {
            GLaDOSLogger.warn('Overview saved memories unavailable:', error.message);
            this.renderDataState(target, 'error', {
                detail: error.message, onRetry: () => this.loadDreamsOverviewSaved()
            });
        }
    };

    GLaDOSConsole.prototype.renderDreamsOverviewSaved = function (payload) {
        const target = document.getElementById('dreamsOverviewSaved');
        if (!target) return;
        const items = (Array.isArray(payload.items) ? payload.items : [])
            .slice()
            .sort((a, b) => {
                const at = a.createdAt ? Date.parse(a.createdAt) : 0;
                const bt = b.createdAt ? Date.parse(b.createdAt) : 0;
                if (at !== bt) return bt - at;
                return String(a.id || '').localeCompare(String(b.id || ''));
            })
            .slice(0, 3);
        if (items.length === 0) {
            this.renderDataState(target, 'empty', {
                emptyTitle: '还没有已保存的长期记忆',
                emptyDetail: '在「记忆库」记住这条、或满足门槛被整理进长期记忆后，会出现在这里。'
            });
            return;
        }
        target.innerHTML = items.map(item => `
            <article class="dreams-review-item">
                <div class="dreams-review-item-head">
                    <span class="dreams-review-type">${this.escapeHtml(this.dreamsMemorySourceBadge(item, 'long_term'))}</span>
                    <span class="dreams-review-status">${item.createdAt
                        ? '记录于 ' + this.escapeHtml(this.formatDreamsInstant(item.createdAt))
                        : '记录时间未知'}</span>
                </div>
                <div class="dreams-review-title">${this.escapeHtml(item.content || '')}</div>
            </article>`).join('');
    };

    // ==================== 视图二：对话日记（§5） ====================

    GLaDOSConsole.prototype.loadDreamsDiary = async function () {
        const body = document.getElementById('dreamsDiaryBody');
        if (!body) return;
        this.renderListLoading(body);
        try {
            const response = await this.authFetch('/api/memory/diary/today');
            const payload = await response.json();
            if (!response.ok) {
                this.handleListLoadFailure(body, this.getHttpState(response), {
                    detail: payload.error || '对话日记加载失败',
                    onRetry: () => this.loadDreamsDiary()
                });
                return;
            }
            this._dreamsReflections = await this.loadDreamsReflections();
            this.renderDreamsDiary(payload.diary || {}, payload.date || '');
            // 历史共享日记（隔离启用前生成、尚未归属）：只提示存在与认领入口，
            // 不猜测归属（验收 §1 P1）
            await this.renderLegacyDiaryNotice();
        } catch (error) {
            GLaDOSLogger.error('Failed to load daily diary:', error);
            this.handleListLoadFailure(body, 'error', {
                detail: error.message, onRetry: () => this.loadDreamsDiary()
            });
        }
    };

    /** 待复核的反思候选（需求 §6.3）：失败时返回空列表，不影响日记本身可读。 */
    GLaDOSConsole.prototype.loadDreamsReflections = async function () {
        try {
            const response = await this.authFetch('/api/memory/reflections?status=pending');
            if (!response.ok) return [];
            const payload = await response.json();
            return Array.isArray(payload.items) ? payload.items : [];
        } catch (error) {
            GLaDOSLogger.warn('Reflection queue unavailable:', error.message);
            return [];
        }
    };

    GLaDOSConsole.prototype.renderDreamsDiary = function (diary, date) {
        const body = document.getElementById('dreamsDiaryBody');
        const title = document.getElementById('dreamsDiaryTitle');
        const meta = document.getElementById('dreamsDiaryMeta');
        const footer = document.getElementById('dreamsDiaryFooter');
        const hint = document.getElementById('dreamsDiaryHint');
        if (!body) return;

        this._dreamsDiary = diary;
        const displayDate = this.formatDreamsDate(diary.date || date);
        if (title) title.textContent = `对话日记 · ${displayDate}`;
        if (hint) hint.hidden = true;

        const status = String(diary.status || 'NOT_GENERATED').toUpperCase();
        if (meta) {
            const parts = ['范围：仅 Web 主对话'];
            if (diary.coveredSessionCount) parts.push(`已覆盖 ${diary.coveredSessionCount} 个会话`);
            if (diary.excludedSessionCount) parts.push(`已排除 ${diary.excludedSessionCount} 个`);
            if (diary.generatedAt) parts.push(`更新于 ${this.formatDreamsInstant(diary.generatedAt)}`);
            meta.textContent = parts.join(' · ');
        }

        if (status === 'NOT_GENERATED' || status === 'NO_CONTENT' || status === 'FAILED') {
            this.markListDataLoaded(body);
            const failed = status === 'FAILED';
            // 日记失败不是"接口加载失败"：状态与原因来自服务端记录，重试入口要能真的重跑整理
            this.renderDataState(body, failed ? 'error' : 'empty', {
                errorTitle: DIARY_STATUS_LABELS[status],
                emptyTitle: DIARY_STATUS_LABELS[status],
                detail: diary.message || '可以点击「重试整理」再试一次。',
                emptyDetail: diary.message || '今天的主对话会在整理后出现在这里。',
                actionLabel: failed ? '重试整理' : null,
                onAction: failed ? () => this.generateDreamsDiary() : null
            });
            if (footer) footer.hidden = true;
            return;
        }

        const blocks = [];
        blocks.push(this.renderDiaryItems('今天聊了什么', diary.topics, diary));
        blocks.push(this.renderDiaryItems('重要决定', diary.decisions, diary));
        blocks.push(this.renderDiaryItems('用户偏好与长期线索', diary.preferences, diary));
        blocks.push(this.renderDiaryReflections(diary));
        blocks.push(this.renderDiaryItems('后续事项', diary.followUps, diary));
        blocks.push(this.renderDiarySources(diary));

        const content = blocks.filter(Boolean).join('');
        if (!content) {
            this.markListDataLoaded(body);
            this.renderDataState(body, 'empty', {
                emptyTitle: DIARY_STATUS_LABELS.NO_CONTENT,
                emptyDetail: '今天的主对话没有可总结的要点。'
            });
            return;
        }
        body.innerHTML = `<div class="dreams-diary-status">${this.escapeHtml(
            DIARY_STATUS_LABELS[status] || status)}${diary.message
            ? ' · ' + this.escapeHtml(diary.message) : ''}</div>`
            + this.renderDreamSectionWarning(diary) + content;
        this.markListDataLoaded(body);
        this.bindDreamSectionRetry(diary);

        if (footer) {
            const countsState = this._dreamsReviewCountsState || 'loading';
            const pending = this._dreamsReviewCounts ? Number(this._dreamsReviewCounts.memory || 0) : 0;
            footer.hidden = false;
            if (this._dreamsReviewCounts) {
                // 有成功过的数值：可以用，但读取失败时要标明是上次读取的。
                const stale = countsState === 'error'
                    ? `（上次读取 ${this.escapeHtml(this.formatDreamsTime(this._dreamsReviewCountsAt))}）` : '';
                footer.innerHTML = pending > 0
                    ? `今天没有自动写入长期记忆。需要确认的内容：${this.escapeHtml(String(pending))} 条${stale} `
                        + '<button class="btn btn-text btn-sm" id="dreamsDiaryGoReview" type="button">去确认</button>'
                    : `今天没有自动写入长期记忆，也没有待确认内容。${stale}`;
                const goReview = document.getElementById('dreamsDiaryGoReview');
                if (goReview) goReview.onclick = () => this.switchDreamsView('review');
            } else if (countsState === 'error') {
                // MX-02：读取失败绝不能写成"也没有待确认内容"——那是在替后端断言 0。
                footer.innerHTML = '今天没有自动写入长期记忆。待确认内容：无法读取 '
                    + '<button class="btn btn-text btn-sm" id="dreamsDiaryRetryCounts" type="button">重试</button>';
                const retry = document.getElementById('dreamsDiaryRetryCounts');
                if (retry) retry.onclick = () => this.loadDreamsCounts();
            } else {
                footer.textContent = '今天没有自动写入长期记忆。待确认内容：读取中…';
            }
        }
    };

    /**
     * DREAMS.md 分区写入失败的可见提示（验收 §3 P1）。
     *
     * <p>结构化日记已保存但文件区段未更新时，页面必须显示"部分完成"与重试入口，
     * 不能把只写成功一半的整理渲染成完全成功。</p>
     */
    GLaDOSConsole.prototype.renderDreamSectionWarning = function (diary) {
        if (!diary || String(diary.dreamSectionStatus || '').toUpperCase() !== 'FAILED') return '';
        const detail = diary.dreamSectionError ? `：${diary.dreamSectionError}` : '';
        return `<div class="dreams-diary-warning">结构化日记已保存，但 DREAMS.md 未能更新${this.escapeHtml(detail)}。
            <button class="btn btn-text btn-sm" id="dreamsDiaryRetrySection" type="button">重试写入 DREAMS.md</button></div>`;
    };

    GLaDOSConsole.prototype.bindDreamSectionRetry = function (diary) {
        const button = document.getElementById('dreamsDiaryRetrySection');
        if (!button) return;
        button.onclick = () => this.retryDreamSectionWrite(diary && diary.date);
    };

    /** 重试同步 DREAMS.md 日记分区：不重新调用模型，按日期幂等替换。 */
    GLaDOSConsole.prototype.retryDreamSectionWrite = async function (date) {
        const hint = document.getElementById('dreamsDiaryHint');
        const button = document.getElementById('dreamsDiaryRetrySection');
        if (button) button.disabled = true;
        try {
            const response = await this.authFetch('/api/memory/diary/dreams-section/retry', {
                method: 'POST',
                headers: { 'Content-Type': 'application/json' },
                body: JSON.stringify({ date: date || '' })
            });
            const result = await response.json().catch(() => ({}));
            if (!response.ok) throw new Error(result.error || `同步失败（HTTP ${response.status}）`);
            if (hint) {
                hint.hidden = false;
                hint.textContent = result.dreamSectionWritten
                    ? 'DREAMS.md 日记分区已同步。'
                    : `仍未写入：${result.message || '请稍后重试'}`;
            }
            await this.loadDreamsDiary();
        } catch (error) {
            GLaDOSLogger.error('Dream section retry failed:', error);
            if (hint) {
                hint.hidden = false;
                hint.textContent = `同步失败：${error.message}`;
            }
        } finally {
            if (button) button.disabled = false;
        }
    };

    /**
     * 历史共享日记提示（验收 §1 P1）。
     *
     * <p>隔离启用前生成的日记没有归属，隔离后对任何用户都不可见。页面只列出这些日期
     * 并提供"认领到我的账号"入口，不根据会话或文件名推测归属。</p>
     */
    GLaDOSConsole.prototype.renderLegacyDiaryNotice = async function () {
        const hint = document.getElementById('dreamsDiaryHint');
        if (!hint) return;
        try {
            const response = await this.authFetch('/api/memory/diary/legacy-sections');
            if (!response.ok) return;
            const payload = await response.json();
            this._dreamsLegacyNotice = this._dreamsLegacyMessage || '';
            if (!payload.count) {
                // 认领结果本身仍然要显示：列表空了不等于这次操作没有发生
                if (this._dreamsLegacyNotice) {
                    hint.hidden = false;
                    hint.textContent = this._dreamsLegacyNotice;
                }
                return;
            }
            const dates = Array.isArray(payload.dates) ? payload.dates : [];
            const canClaim = payload.canClaim === true;
            hint.hidden = false;
            const summary = `${this.escapeHtml(this._dreamsLegacyNotice)}`
                + `发现 ${this.escapeHtml(String(payload.count))} 份启用用户隔离前的共享日记尚未归属`;
            if (canClaim) {
                // 决策（2026-10-11）：仅管理员可见认领入口；认领时支持预分配到指定用户。
                hint.innerHTML = summary + '：'
                    + dates.map(date => `<button class="btn btn-text btn-sm" type="button"
                            ${this.actionAttributes('claimLegacyDiary', [date])}>认领 ${this.escapeHtml(date)}</button>`)
                        .join(' ');
            } else {
                hint.textContent = summary + '。只有管理员可以认领这些历史日记。';
            }
        } catch (error) {
            GLaDOSLogger.warn('Legacy diary sections unavailable:', error.message);
        }
    };

    /**
     * 把某天的历史共享日记显式归属到当前账号（幂等；归属失败不丢原文件）。
     *
     * <p>认领是不可逆的归属动作（认领后该日期分区归当前账号，且没有反认领入口），
     * 因此必须先让用户确认，而不是点一下就直接改归属。</p>
     */
    GLaDOSConsole.prototype.claimLegacyDiary = async function (date) {
        const hint = document.getElementById('dreamsDiaryHint');
        // 决策（2026-10-11）：管理员认领可预分配——留空归属到当前账号，填用户名则归属该用户。
        const target = await this.customPrompt(
            `把 ${date} 这一天的历史共享日记归属给哪个用户？留空则归属到你的账号`
            + `（${this.currentUsername || '当前账号'}）。该操作没有撤销入口。`,
            this.currentUsername || '', '认领历史日记', '确认认领', '取消');
        if (target === null) return;
        try {
            const response = await this.authFetch('/api/memory/diary/legacy-sections/claim', {
                method: 'POST',
                headers: { 'Content-Type': 'application/json' },
                body: JSON.stringify({ date, target: (target || '').trim() })
            });
            const result = await response.json().catch(() => ({}));
            if (!response.ok) throw new Error(result.error || `认领失败（HTTP ${response.status}）`);
            // 认领结果要在随后的列表刷新之后仍然可见，因此先记下来再刷新
            this._dreamsLegacyMessage = result.message || `历史日记已归属到 ${result.assignedTo || '指定账号'}。`;
            await this.loadDreamsDiary();
        } catch (error) {
            GLaDOSLogger.error('Legacy diary claim failed:', error);
            this._dreamsLegacyMessage = '';
            if (hint) {
                hint.hidden = false;
                hint.textContent = `认领失败：${error.message}`;
            }
        }
    };

    GLaDOSConsole.prototype.renderDiaryItems = function (heading, items, diary) {        if (!Array.isArray(items) || items.length === 0) return '';
        const rows = items.map(item => `
            <li class="dreams-diary-item">
                <span class="dreams-diary-text">${this.escapeHtml(item.content || '')}</span>
                ${this.renderDiarySourceLine(item, diary)}
            </li>`).join('');
        return `<section class="dreams-diary-block"><h4>${this.escapeHtml(heading)}</h4><ul>${rows}</ul></section>`;
    };

    /**
     * 纠错与反思（需求 §6.3 / §5.9）。
     *
     * 优先展示反思队列（可保留、可忽略）；队列为空时退回日记里的反思摘要，
     * 只读展示——没有队列就不给出"点了也没用"的按钮。
     */
    GLaDOSConsole.prototype.renderDiaryReflections = function (diary) {
        const queue = Array.isArray(this._dreamsReflections) ? this._dreamsReflections : [];
        if (queue.length > 0) {
            const rows = queue.map(item => {
                const type = REFLECTION_TYPE_LABELS[item.type] || item.type || '反思';
                const source = this.reflectionSourceLine(item);
                return `
                <li class="dreams-diary-item">
                    <span class="dreams-diary-type">${this.escapeHtml(type)}</span>
                    <span class="dreams-diary-text">${this.escapeHtml(item.content || '')}</span>
                    ${source}
                    <span class="dreams-diary-actions">
                        <span class="dreams-diary-state">待确认是否沉淀为长期记忆</span>
                        <button class="btn btn-primary btn-sm" type="button"
                                ${this.actionAttributes('confirmReflection', [item.id])}>保留为长期记忆</button>
                        <button class="btn btn-text btn-sm" type="button"
                                ${this.actionAttributes('ignoreReflection', [item.id])}>忽略</button>
                    </span>
                </li>`;
            }).join('');
            return `<section class="dreams-diary-block"><h4>纠错与反思</h4>
                <p class="dreams-diary-note">这些是待复核的观察，只有你保留后才会成为长期记忆。</p>
                <ul>${rows}</ul></section>`;
        }

        const reflections = Array.isArray(diary.reflections) ? diary.reflections : [];
        if (reflections.length === 0) return '';
        const rows = reflections.map(item => {
            const type = REFLECTION_TYPE_LABELS[item.type] || item.type || '反思';
            return `
            <li class="dreams-diary-item">
                <span class="dreams-diary-type">${this.escapeHtml(type)}</span>
                <span class="dreams-diary-text">${this.escapeHtml(item.content || '')}</span>
                ${this.renderDiarySourceLine(item, diary)}
            </li>`;
        }).join('');
        return `<section class="dreams-diary-block"><h4>纠错与反思</h4>
            <p class="dreams-diary-note">这些是日记里的观察摘要；反思队列为空时只作展示，不提供操作。</p>
            <ul>${rows}</ul></section>`;
    };

    /** 反思条目的来源行：只跳转 Web 主对话，来源不可用时明确说明。 */
    GLaDOSConsole.prototype.reflectionSourceLine = function (item) {
        const key = item.sourceSessionKey;
        if (!key) return '<span class="dreams-diary-source">来源会话不可用，仅保留摘要</span>';
        const label = item.sourceTitle || key;
        const turn = item.sourceTurn ? ` · 第 ${item.sourceTurn} 轮` : '';
        const evidence = item.evidenceLevel ? ` · ${item.evidenceLevel}` : '';
        if (item.sourceAvailable === false) {
            return `<span class="dreams-diary-source">来源：${this.escapeHtml(label)}`
                + `${this.escapeHtml(turn)}${this.escapeHtml(evidence)}`
                + ' · 来源会话不可用，仅保留摘要</span>';
        }
        return `<span class="dreams-diary-source">来源：${this.escapeHtml(label)}${this.escapeHtml(turn)}`
            + `${this.escapeHtml(evidence)}
            <button class="btn btn-text btn-sm" type="button"
                    ${this.actionAttributes('openDiarySource', [key])}>查看来源</button></span>`;
    };

    /** 保留反思为长期记忆：写入用户确认的记忆并完成晋升（需求 §6.3 / §13.3）。 */
    GLaDOSConsole.prototype.confirmReflection = async function (id) {
        const hint = document.getElementById('dreamsDiaryHint');
        try {
            const response = await this.authFetch(
                `/api/memory/reflections/${encodeURIComponent(id)}/confirm`, { method: 'POST' });
            const result = await response.json().catch(() => ({}));
            if (!response.ok) throw new Error(result.error || `操作失败（HTTP ${response.status}）`);
            if (hint) {
                hint.hidden = false;
                hint.textContent = result.applied
                    ? '已保留为长期记忆。'
                    : '已记录你的确认，但未写入长期记忆索引，可在记忆库中查看。';
            }
            await this.loadDreamsDiary();
            await this.loadDreamsCounts();
        } catch (error) {
            GLaDOSLogger.error('Reflection confirm failed:', error);
            if (hint) {
                hint.hidden = false;
                hint.textContent = `操作失败：${error.message}`;
            }
        }
    };

    GLaDOSConsole.prototype.ignoreReflection = async function (id) {
        const hint = document.getElementById('dreamsDiaryHint');
        try {
            const response = await this.authFetch(
                `/api/memory/reflections/${encodeURIComponent(id)}/ignore`, { method: 'POST' });
            const result = await response.json().catch(() => ({}));
            if (!response.ok) throw new Error(result.error || `操作失败（HTTP ${response.status}）`);
            if (hint) {
                hint.hidden = false;
                hint.textContent = '已忽略该反思。';
            }
            await this.loadDreamsDiary();
        } catch (error) {
            GLaDOSLogger.error('Reflection ignore failed:', error);
            if (hint) {
                hint.hidden = false;
                hint.textContent = `操作失败：${error.message}`;
            }
        }
    };

    /**
     * 来源行（§5.5）：来源已被删除时明确写"不可用"，绝不渲染一个必然打不开的链接。
     */
    GLaDOSConsole.prototype.renderDiarySourceLine = function (item, diary) {
        const key = item.sourceSessionKey;
        if (!key) return '<span class="dreams-diary-source">来源会话不可用，仅保留日记摘要</span>';
        const availability = (diary && diary.sourceAvailability) || {};
        const available = availability[key] !== false;
        const label = item.sourceTitle || key;
        const turn = item.sourceTurn ? ` · 第 ${item.sourceTurn} 轮` : '';
        if (!available) {
            return `<span class="dreams-diary-source">来源：${this.escapeHtml(label)}${this.escapeHtml(turn)}`
                + ' · 来源会话不可用，仅保留日记摘要</span>';
        }
        return `<span class="dreams-diary-source">来源：${this.escapeHtml(label)}${this.escapeHtml(turn)}
            <button class="btn btn-text btn-sm" type="button"
                    ${this.actionAttributes('openDiarySource', [key])}>查看来源</button></span>`;
    };

    GLaDOSConsole.prototype.renderDiarySources = function (diary) {
        const sources = Array.isArray(diary.sources) ? diary.sources : [];
        if (sources.length === 0) return '';
        const rows = sources.map(source => `
            <li class="dreams-diary-item">
                <span class="dreams-diary-text">${this.escapeHtml(source.titleSnapshot || source.sessionKey)}</span>
                <span class="dreams-diary-source">${this.escapeHtml(String(source.turnCount || 0))} 轮</span>
                ${source.excluded
                    ? `<span class="dreams-diary-source">已排除：${this.escapeHtml(source.exclusionReason || '')}</span>
                       <button class="btn btn-text btn-sm" type="button"
                               ${this.actionAttributes('restoreDiarySession', [source.sessionKey])}>恢复纳入日记</button>`
                    : `<button class="btn btn-text btn-sm" type="button"
                               ${this.actionAttributes('excludeDiarySession', [source.sessionKey])}>不纳入今日日记</button>`}
            </li>`).join('');
        return `<section class="dreams-diary-block"><h4>来源对话</h4><ul>${rows}</ul></section>`;
    };

    /** 「整理今天」：幂等更新当天日记，不因此自动晋升长期记忆（§5.6）。 */
    GLaDOSConsole.prototype.generateDreamsDiary = async function () {
        const button = document.getElementById('dreamsGenerateDiaryBtn');
        const hint = document.getElementById('dreamsDiaryHint');
        if (this._dreamsDiaryGenerating) return;
        this._dreamsDiaryGenerating = true;
        if (button) button.disabled = true;
        if (hint) {
            hint.hidden = false;
            hint.textContent = '正在回顾今天的主对话…';
        }
        try {
            const response = await this.authFetch('/api/memory/diary/generate', {
                method: 'POST',
                headers: { 'Content-Type': 'application/json' },
                // 范围由服务端固定为 Web 主对话，这里传的 scope 只用于审计留痕
                body: JSON.stringify({ scope: 'WEB_MAIN_CHAT_ONLY', mode: 'update' })
            });
            const result = await response.json().catch(() => ({}));
            if (response.status === 409) {
                if (hint) hint.textContent = result.message || '记忆整理正在进行中，请稍后再试。';
                return;
            }
            if (!response.ok) throw new Error(result.error || `整理失败（HTTP ${response.status}）`);
            if (hint) hint.textContent = this.dreamsDiaryOutcomeText(result);
            await this.loadDreamsDiary();
            await this.loadDreamsCounts();
        } catch (error) {
            GLaDOSLogger.error('Daily diary generation failed:', error);
            if (hint) hint.textContent = `整理失败：${error.message}`;
        } finally {
            this._dreamsDiaryGenerating = false;
            if (button) button.disabled = false;
        }
    };

    GLaDOSConsole.prototype.dreamsDiaryOutcomeText = function (result) {
        // 验收 §3 P1：结构化日记与 DREAMS.md 分区分别反馈，文件区段失败必须说出来
        const warning = result.dreamSectionWritten === false
            ? (result.warning || '结构化日记已保存，但 DREAMS.md 未能更新，可稍后重试同步。')
            : '';
        const base = (() => {
            switch (String(result.status || '')) {
                case 'COMPLETED': return '日记已更新。';
                case 'PARTIAL': return '部分会话未能整理，日记已按可用内容更新。';
                case 'NO_CONTENT': return '今天还没有可归档的主对话。';
                case 'SKIPPED_BUSY': return result.message || '记忆整理正在进行中，请稍后再试。';
                case 'FAILED': return result.message || '日记生成失败，可重试。';
                default: return '整理完成。';
            }
        })();
        return warning ? `${base} ${warning}` : base;
    };

    GLaDOSConsole.prototype.excludeDiarySession = async function (sessionKey) {
        await this.setDiaryExclusion(sessionKey, true);
    };

    GLaDOSConsole.prototype.restoreDiarySession = async function (sessionKey) {
        await this.setDiaryExclusion(sessionKey, false);
    };

    GLaDOSConsole.prototype.setDiaryExclusion = async function (sessionKey, exclude) {
        const hint = document.getElementById('dreamsDiaryHint');
        try {
            const response = await this.authFetch(
                `/api/memory/diary/exclusions/${encodeURIComponent(sessionKey)}`, {
                    method: exclude ? 'PUT' : 'DELETE',
                    headers: { 'Content-Type': 'application/json' },
                    body: exclude ? JSON.stringify({ reason: 'user_excluded' }) : undefined
                });
            const result = await response.json().catch(() => ({}));
            if (!response.ok) throw new Error(result.error || `操作失败（HTTP ${response.status}）`);
            if (hint) {
                hint.hidden = false;
                hint.textContent = exclude ? '该会话不再纳入今日日记。' : '该会话已恢复纳入日记。';
            }
            await this.loadDreamsDiary();
        } catch (error) {
            GLaDOSLogger.error('Diary exclusion update failed:', error);
            if (hint) hint.textContent = `操作失败：${error.message}`;
        }
    };

    /** 打开来源会话：只跳转 Web 主对话（§5.5）。 */
    GLaDOSConsole.prototype.openDiarySource = function (sessionKey) {
        if (!sessionKey) return;
        window.location.hash = `#chat?session=${encodeURIComponent(sessionKey)}`;
    };

    // ==================== 视图二：记忆库（§7） ====================

    GLaDOSConsole.prototype.loadDreamsLibrary = async function (type) {
        const body = document.getElementById('dreamsLibraryBody');
        if (!body) return;
        const target = type || this.currentLibraryType();
        // MX-09：切分类页码回 1 由切换入口负责（tab 点击 / 概览“查看全部”），
        // 此处不再判断——调用方会先写 _dreamsLibraryType，守卫恒为假。
        this._dreamsLibraryType = target;
        this.renderDreamsLibrarySubtabs();

        // MX-09：旧搜索/翻页响应不覆盖新结果（按序号丢弃迟到响应）
        const seq = (this._dreamsLibrarySeq || 0) + 1;
        this._dreamsLibrarySeq = seq;
        const q = (this._dreamsLibraryQ || '').trim();
        const sort = this._dreamsLibrarySort || 'created_desc';
        const page = this._dreamsLibraryPage || 1;
        const params = new URLSearchParams({ type: target, sort });
        if (q) params.set('q', q);
        params.set('page', String(page));
        params.set('pageSize', '20');

        this.renderListLoading(body);
        try {
            const response = await this.authFetch(`/api/memory/library?${params.toString()}`);
            const payload = await response.json();
            if (seq !== this._dreamsLibrarySeq) return;
            if (!response.ok) {
                this.handleListLoadFailure(body, this.getHttpState(response), {
                    detail: payload.error || '记忆库加载失败',
                    onRetry: () => this.loadDreamsLibrary(target)
                });
                return;
            }
            this._dreamsLibraryCounts = payload.counts || this._dreamsLibraryCounts;
            if (payload.page !== undefined) this._dreamsLibraryPage = payload.page;
            this._dreamsLibraryTotalMatched = payload.totalMatched;
            this._dreamsLibraryTotalPages = payload.totalPages;
            // MX-09：末页删除/移除最后一条后，请求页可能越界；回退到合法末页，
            // 避免「暂无长期记忆」/「第 3 / 1 页」等假空分类。
            if (payload.totalPages > 0 && payload.page > payload.totalPages) {
                this._dreamsLibraryPage = payload.totalPages;
                return this.loadDreamsLibrary(target);
            }
            this.renderDreamsLibrarySubtabs();
            this.renderDreamsLibraryPagination();
            this.renderDreamsLibrary(payload);
        } catch (error) {
            if (seq !== this._dreamsLibrarySeq) return;
            GLaDOSLogger.error('Failed to load memory library:', error);
            this.handleListLoadFailure(body, 'error', {
                detail: error.message, onRetry: () => this.loadDreamsLibrary(target)
            });
        }
    };

    GLaDOSConsole.prototype.renderDreamsLibrarySubtabs = function () {
        const counts = this._dreamsLibraryCounts || {};
        document.querySelectorAll('#page-dreams [data-dreams-library]').forEach(tab => {
            const type = tab.dataset.dreamsLibrary;
            const count = counts[type];
            const label = { short_term: '短期记忆', long_term: '长期记忆', archived: '已归档' }[type] || type;
            tab.textContent = count === undefined ? label : `${label} ${count}`;
            tab.classList.toggle('active', type === this.currentLibraryType());
            tab.setAttribute('aria-selected', type === this.currentLibraryType() ? 'true' : 'false');
        });
    };

    GLaDOSConsole.prototype.renderDreamsLibrary = function (payload) {
        const body = document.getElementById('dreamsLibraryBody');
        if (!body) return;
        const items = Array.isArray(payload.items) ? payload.items : [];
        const type = payload.type || this.currentLibraryType();
        if (items.length === 0) {
            this.markListDataLoaded(body);
            if (this._dreamsLibraryQ && this._dreamsLibraryQ.trim()) {
                this.renderDataState(body, 'filtered', {
                    filteredDetail: '没有匹配的搜索内容，试试别的关键词。',
                    onClearFilter: () => this.clearDreamsLibrarySearch()
                });
            } else {
                this.renderDataState(body, 'empty', {
                    emptyTitle: { short_term: '暂无短期记忆', long_term: '暂无长期记忆', archived: '暂无已归档内容' }[type]
                        || '暂无内容',
                    emptyDetail: type === 'short_term'
                        ? '新的候选会在梦境整理后出现在这里。'
                        : '这里的内容来自整理与你的确认。'
                });
            }
            return;
        }
        body.innerHTML = items.map(item => this.renderLibraryCard(item, type)).join('');
        this.markListDataLoaded(body);
    };

    /** MX-09：分页条与结果总数。 */
    GLaDOSConsole.prototype.renderDreamsLibraryPagination = function () {
        const pagination = document.getElementById('dreamsLibraryPagination');
        const pageInfo = document.getElementById('dreamsLibraryPageInfo');
        const prev = document.getElementById('dreamsLibraryPrev');
        const next = document.getElementById('dreamsLibraryNext');
        const total = document.getElementById('dreamsLibraryTotal');
        if (total) {
            total.textContent = this._dreamsLibraryTotalMatched !== undefined
                ? `共 ${this._dreamsLibraryTotalMatched} 条` : '';
        }
        const totalPages = this._dreamsLibraryTotalPages || 0;
        const page = this._dreamsLibraryPage || 1;
        if (pagination) pagination.hidden = totalPages <= 1;
        if (pageInfo) pageInfo.textContent = totalPages > 0 ? `第 ${page} / ${totalPages} 页` : '';
        if (prev) prev.disabled = page <= 1;
        if (next) next.disabled = page >= totalPages;
    };

    GLaDOSConsole.prototype.clearDreamsLibrarySearch = function () {
        this._dreamsLibraryQ = '';
        const input = document.getElementById('dreamsLibrarySearch');
        if (input) input.value = '';
        this._dreamsLibraryPage = 1;
        this.loadDreamsLibrary(this.currentLibraryType());
    };

    GLaDOSConsole.prototype.renderLibraryCard = function (item, type) {
        const badge = this.dreamsMemorySourceBadge(item, type);
        const meta = [
            `来源 ${this.dreamsOriginLabel(item.origin)}`,
            `重要性 ${this.escapeHtml(String(item.importance ?? ''))}`,
            `被使用 ${this.escapeHtml(String(item.recallCount ?? 0))} 次`,
            `不同场景 ${this.escapeHtml(String(item.uniqueQueries ?? 0))}`
        ];
        if (item.createdAt) meta.push(`首次记录 ${this.escapeHtml(this.formatDreamsInstant(item.createdAt))}`);
        if (item.lastRecalledAt) meta.push(`最近使用 ${this.escapeHtml(this.formatDreamsInstant(item.lastRecalledAt))}`);

        let actions;
        if (type === 'archived') {
            actions = `<button class="btn btn-secondary btn-sm" type="button"
                        ${this.actionAttributes('restoreArchivedEntry', [item.id])}>恢复到记忆库</button>`;
        } else if (type === 'long_term') {
            // §5.7：自动/手动晋升都可改回短期观察，改回后回到短期观察区
            actions = `<button class="btn btn-text btn-sm" type="button"
                        ${this.actionAttributes('editLibraryEntry', [item.id])}>修改</button>
                       <button class="btn btn-text btn-sm" type="button"
                        ${this.actionAttributes('unpromoteLibraryEntry', [item.id])}>改回短期观察</button>
                       <button class="btn btn-text btn-sm" type="button"
                        ${this.actionAttributes('removeLibraryEntry', [item.id])}>移除</button>`;
        } else {
            actions = `<button class="btn btn-primary btn-sm" type="button"
                        ${this.actionAttributes('confirmLibraryEntry', [item.id])}>记住这条</button>
                       <button class="btn btn-secondary btn-sm" type="button"
                        ${this.actionAttributes('editLibraryEntry', [item.id])}>修改</button>
                       <button class="btn btn-text btn-sm" type="button"
                        ${this.actionAttributes('ignoreLibraryEntry', [item.id])}>忽略</button>`;
        }
        return `
            <div class="dreams-library-card" data-entry-id="${this.escapeHtml(item.id || '')}">
                <div class="dreams-library-content">${this.escapeHtml(item.content || '')}</div>
                <div class="dreams-library-meta">
                    <span class="dreams-source-badge">${this.escapeHtml(badge)}</span>
                    ${meta.map(part => `<span>${part}</span>`).join('')}
                </div>
                <div class="dreams-library-actions">
                    ${actions}
                    <button class="btn btn-text btn-sm" type="button"
                            ${this.actionAttributes('showEntrySources', [item.id])}>查看来源</button>
                </div>
            </div>`;
    };

    /** 来源徽标（§7.5）：必须有文字，不同来源不只靠颜色区分。 */
    GLaDOSConsole.prototype.dreamsMemorySourceBadge = function (item, type) {
        if (type === 'archived') return MEMORY_SOURCE_LABELS.archived;
        if (item.userConfirmed) return MEMORY_SOURCE_LABELS.user_confirmed;
        if ((item.recallCount || 0) > 1) return MEMORY_SOURCE_LABELS.repeated_use;
        if (String(item.source || '').includes('reflection')) return MEMORY_SOURCE_LABELS.tool_reflection;
        return MEMORY_SOURCE_LABELS.ai_pending;
    };

    GLaDOSConsole.prototype.confirmLibraryEntry = async function (id) {
        await this.runLibraryAction(id, '记住这条', async entry => {
            const response = await this.authFetch(
                `/api/memory/candidates/${encodeURIComponent(id)}/confirm`, {
                    method: 'POST',
                    headers: { 'Content-Type': 'application/json' },
                    // N-06 版本锁：带上当前候选指纹，候选集变化时不写入
                    body: JSON.stringify({ expectedFingerprint: this.dreamsCandidateFingerprint(entry) })
                });
            const result = await response.json().catch(() => ({}));
            if (!response.ok) throw new Error(result.error || `确认失败（HTTP ${response.status}）`);
            return result.applied ? '已加入长期记忆。' : this.dreamsConfirmFallbackText(result.status);
        });
    };

    GLaDOSConsole.prototype.dreamsConfirmFallbackText = function (status) {
        switch (String(status || '')) {
            case 'CANDIDATES_CHANGED': return '候选内容在确认前发生变化，未写入任何内容，请重新查看。';
            case 'SKIPPED_BUSY': return '记忆整理进行中，本次未写入，请稍后重试。';
            case 'NO_CANDIDATES': return '该内容未通过长期记忆门槛，未写入。';
            default: return '确认已记录。';
        }
    };

    GLaDOSConsole.prototype.ignoreLibraryEntry = async function (id) {
        await this.runLibraryAction(id, '忽略', async () => {
            const response = await this.authFetch(
                `/api/memory/candidates/${encodeURIComponent(id)}/ignore`, {
                    method: 'POST',
                    headers: { 'Content-Type': 'application/json' },
                    body: JSON.stringify({ reason: 'user_ignored' })
                });
            const result = await response.json().catch(() => ({}));
            if (!response.ok) throw new Error(result.error || `操作失败（HTTP ${response.status}）`);
            return '已忽略该候选。';
        });
    };

    GLaDOSConsole.prototype.removeLibraryEntry = async function (id) {
        const confirmed = await this.customConfirm(
            '移除后这条记忆不再参与对话注入，但会保留在「已归档」中，随时可以恢复。',
            '移出长期记忆', '移除', '取消');
        if (!confirmed) return;
        await this.runLibraryAction(id, '移除', async () => {
            const response = await this.authFetch(
                `/api/memory/entries/${encodeURIComponent(id)}/remove`, { method: 'POST' });
            const result = await response.json().catch(() => ({}));
            if (!response.ok) throw new Error(result.error || `操作失败（HTTP ${response.status}）`);
            return '已移出长期记忆，可在「已归档」中恢复。';
        });
    };

    GLaDOSConsole.prototype.restoreArchivedEntry = async function (id) {
        await this.runLibraryAction(id, '恢复', async () => {
            const response = await this.authFetch(
                `/api/memory/entries/${encodeURIComponent(id)}/restore`, { method: 'POST' });
            const result = await response.json().catch(() => ({}));
            if (!response.ok) throw new Error(result.error || `操作失败（HTTP ${response.status}）`);
            return '已恢复到记忆库。';
        });
    };

    /**
     * 撤销晋升（§5.7 / §8.2.5）：条目回到短期观察区。
     *
     * <p>如实说明限制：撤销恢复的是晋升状态与索引归属；晋升时若内容被 token 上限
     * 截断过，截断的原文不会恢复（没有逐条 pre-image）。</p>
     */
    GLaDOSConsole.prototype.unpromoteLibraryEntry = async function (id) {
        const confirmed = await this.customConfirm(
            '改回后这条记忆回到短期观察区，不再作为长期记忆注入对话。'
            + '若晋升时内容被截断过，截断部分不会恢复。',
            '改回短期观察', '改回短期观察', '取消');
        if (!confirmed) return;
        await this.runLibraryAction(id, '改回短期观察', async () => {
            const response = await this.authFetch(
                `/api/memory/entries/${encodeURIComponent(id)}/unpromote`, { method: 'POST' });
            const result = await response.json().catch(() => ({}));
            if (!response.ok) throw new Error(result.error || `操作失败（HTTP ${response.status}）`);
            return result.message || '已改回短期观察，条目回到短期观察区。';
        });
    };

    /** 编辑后保留（§8.3）：写入用户编辑后的内容并标记为用户确认。 */
    GLaDOSConsole.prototype.editLibraryEntry = async function (id) {
        const item = this.findLibraryEntry(id);
        if (!item) return;
        const content = await this.promptForDreamsText(
            '修改后保留', '确认后这条内容会以你修改后的版本进入长期记忆晋升流程。', item.content || '');
        if (content === null) return;
        if (!content.trim()) {
            this.showToast('内容不能为空', 'warning');
            return;
        }
        await this.runLibraryAction(id, '保存修改', async () => {
            const response = await this.authFetch(
                `/api/memory/candidates/${encodeURIComponent(id)}`, {
                    method: 'PUT',
                    headers: { 'Content-Type': 'application/json' },
                    body: JSON.stringify({ content: content.trim() })
                });
            const result = await response.json().catch(() => ({}));
            if (!response.ok) throw new Error(result.error || `保存失败（HTTP ${response.status}）`);
            return '已保存你的修改，并标记为用户确认。';
        });
    };

    GLaDOSConsole.prototype.findLibraryEntry = function (id) {
        const cards = Array.from(document.querySelectorAll('#dreamsLibraryBody .dreams-library-card'));
        const card = cards.find(element => element.dataset.entryId === id);
        if (!card) return null;
        const content = card.querySelector('.dreams-library-content');
        return { id, content: content ? content.textContent : '' };
    };

    /** 统一的记忆库动作执行：确认 → 调接口 → 刷新并反馈。 */
    GLaDOSConsole.prototype.runLibraryAction = async function (id, actionName, action) {
        const hint = document.getElementById('dreamsLibraryHint');
        const card = document.querySelector(`#dreamsLibraryBody .dreams-library-card[data-entry-id="${CSS.escape(id)}"]`);
        const buttons = card ? Array.from(card.querySelectorAll('button')) : [];
        buttons.forEach(button => { button.disabled = true; });
        if (hint) {
            hint.hidden = false;
            hint.textContent = `正在${actionName}…`;
        }
        try {
            const message = await action();
            if (hint) hint.textContent = message;
            await this.loadDreamsLibrary(this.currentLibraryType());
            await this.loadDreamsCounts();
        } catch (error) {
            GLaDOSLogger.error('Memory library action failed:', error);
            if (hint) hint.textContent = `操作失败：${error.message}`;
        } finally {
            buttons.forEach(button => { button.disabled = false; });
        }
    };

    GLaDOSConsole.prototype.showEntrySources = async function (id) {
        const hint = document.getElementById('dreamsLibraryHint');
        try {
            const response = await this.authFetch(
                `/api/memory/entries/${encodeURIComponent(id)}/sources`);
            const data = await response.json().catch(() => ({}));
            if (!response.ok) throw new Error(data.error || `来源读取失败（HTTP ${response.status}）`);
            const rows = [
                ['来源', data.source || '未记录'],
                ['可信度', this.dreamsOriginLabel(data.origin)],
                ['会话类别', data.sessionKind || '未知'],
                ['首次记录', data.createdAt ? this.formatDreamsInstant(data.createdAt) : '未记录'],
                ['最近使用', data.lastRecalledAt ? this.formatDreamsInstant(data.lastRecalledAt) : '尚未被使用'],
                ['使用次数', String(data.recallCount ?? 0)],
                ['不同场景', String(data.uniqueQueries ?? 0)],
                ['用户确认', data.userConfirmed ? '是' : '否'],
                ['来源会话', Array.isArray(data.sessionKeys) && data.sessionKeys.length
                    ? data.sessionKeys.join('、') : '未记录']
            ];
            this.showModal('记忆来源', `<div class="dreams-kv">${rows.map(([key, value]) =>
                `<div class="dreams-kv-row"><span class="dreams-kv-key">${this.escapeHtml(String(key))}</span>`
                + `<span class="dreams-kv-value">${this.escapeHtml(String(value))}</span></div>`).join('')}</div>`
                + '<p class="dreams-hint">未记录的字段一律显示为未记录，系统不会补造来源。</p>');
        } catch (error) {
            GLaDOSLogger.error('Failed to load entry sources:', error);
            if (hint) {
                hint.hidden = false;
                hint.textContent = `来源读取失败：${error.message}`;
            }
        }
    };

    // ==================== 视图三：复盘与改进（§8） ====================

    GLaDOSConsole.prototype.renderDreamsReviewCounts = function () {
        const container = document.getElementById('dreamsReviewCounts');
        if (!container) return;
        const state = this._dreamsReviewCountsState || 'loading';
        const counts = this._dreamsReviewCounts;
        if (state !== 'ready') {
            // MX-02：读取失败不能渲染三个 0 卡。未知就显示未知 + 重试，不假报「没有待办」。
            this.renderDataState(container, state === 'error' ? 'error' : 'loading', {
                detail: state === 'error' ? '待决策数量暂时无法读取。' : undefined,
                onRetry: state === 'error' ? () => this.loadDreamsCounts() : undefined
            });
            this.renderDreamsReviewSubtabs(null);
            return;
        }
        const memory = Number(counts.memory || 0);
        const total = memory;
        const rows = [
            ['memory', '记忆（待决策）', '决定是否保留为长期记忆']
        ];
        container.innerHTML = rows.map(([key, title, desc]) => `
            <button class="dreams-review-count" type="button" data-review-jump="${key}">
                <span class="dreams-review-count-value">${this.escapeHtml(String(counts[key] ?? 0))}</span>
                <span class="dreams-review-count-title">${this.escapeHtml(title)}</span>
                <span class="dreams-review-count-desc">${this.escapeHtml(desc)}</span>
            </button>`).join('');
        container.querySelectorAll('[data-review-jump]').forEach(button => {
            button.addEventListener('click', () => {
                this._dreamsReviewType = button.dataset.reviewJump;
                this.loadDreamsReview(button.dataset.reviewJump);
            });
        });
        this.renderDreamsReviewSubtabs({ memory, total });
    };

    GLaDOSConsole.prototype.renderDreamsReviewSubtabs = function (counts) {
        const subtabs = document.querySelectorAll('#page-dreams [data-dreams-review]');
        subtabs.forEach(tab => {
            const type = tab.dataset.dreamsReview;
            const label = { all: '全部', memory: '记忆' }[type] || type;
            const count = counts ? (type === 'all' ? counts.total : counts[type]) : undefined;
            tab.textContent = count === undefined ? label : `${label} ${count ?? 0}`;
            tab.classList.toggle('active', type === this.currentReviewType());
            tab.setAttribute('aria-selected', type === this.currentReviewType() ? 'true' : 'false');
        });
    };

    GLaDOSConsole.prototype.loadDreamsReview = async function (type) {
        const body = document.getElementById('dreamsReviewBody');
        if (!body) return;
        const target = type || this.currentReviewType();
        this._dreamsReviewType = target;
        this.renderDreamsReviewCounts();
        this.renderListLoading(body);
        try {
            const response = await this.authFetch(
                `/api/memory/review-items?type=${encodeURIComponent(target)}`);
            const payload = await response.json();
            if (!response.ok) {
                this.handleListLoadFailure(body, this.getHttpState(response), {
                    detail: payload.error || '待处理内容加载失败',
                    onRetry: () => this.loadDreamsReview(target)
                });
                return;
            }
            this._dreamsReviewItems = Array.isArray(payload.items)
                ? payload.items.filter(item => String(item && item.type || '') === 'memory')
                : [];
            this._dreamsReviewCounts = payload.counts || this._dreamsReviewCounts;
            this.renderDreamsReviewCounts();
            this.renderDreamsReviewItems();
        } catch (error) {
            GLaDOSLogger.error('Failed to load review items:', error);
            this.handleListLoadFailure(body, 'error', {
                detail: error.message, onRetry: () => this.loadDreamsReview(target)
            });
        }
    };

    GLaDOSConsole.prototype.renderDreamsReviewItems = function () {
        const body = document.getElementById('dreamsReviewBody');
        if (!body) return;
        const items = this._dreamsReviewItems || [];
        if (items.length === 0) {
            this.markListDataLoaded(body);
            this.renderDataState(body, 'empty', {
                emptyTitle: '没有需要你决策的内容',
                emptyDetail: 'AI 观察到的普通内容会留在短期记忆里继续积累，只有真正需要判断的事项才会出现在这里。'
            });
            return;
        }
        body.innerHTML = items.map(item => this.renderReviewItem(item)).join('');
        this.markListDataLoaded(body);
    };

    GLaDOSConsole.prototype.renderReviewItem = function (item) {
        const type = String(item.type || '');
        const title = REVIEW_TYPE_LABELS[type] || type;
        const status = String(item.status || 'pending');
        // §8.1.5：批准与应用是两个动作，措辞上必须区分"待决策"与"待应用"
        const statusLabel = status === 'approved' ? '已批准，待应用' : '待决策';
        const meta = [];
        if (type === 'memory') {
            meta.push(`来源 ${this.dreamsOriginLabel(item.origin)}`);
            meta.push(`已出现 ${this.escapeHtml(String(item.recallCount ?? 0))} 次`);
            if (item.score !== undefined) meta.push(`评分 ${this.escapeHtml(String(item.score))}`);
        } else if (type === 'prompt') {
            meta.push(`影响：${this.escapeHtml(String(item.strategy || '未知'))}`);
            meta.push(`当前状态：${this.escapeHtml(statusLabel)}`);
            meta.push('改的是回答方式（提示词），不是记忆');
        } else if (type === 'tool') {
            meta.push(`工具：${this.escapeHtml(String(item.toolName || '未知'))}`);
            meta.push(`失败样本：${this.escapeHtml(String(item.evidenceCount ?? 0))} 次`);
            meta.push('这是工具行为修复提案，不是用户记忆');
        }

        let actions;
        if (type === 'memory') {
            actions = `<button class="btn btn-primary btn-sm" type="button"
                        ${this.actionAttributes('confirmReviewMemory', [item.id])}>记住这条</button>
                       <button class="btn btn-text btn-sm" type="button"
                        ${this.actionAttributes('editReviewMemory', [item.id])}>修改</button>
                       <button class="btn btn-text btn-sm" type="button"
                        ${this.actionAttributes('ignoreReviewMemory', [item.id])}>忽略</button>`;
        } else if (type === 'prompt') {
            actions = `<button class="btn btn-secondary btn-sm" type="button"
                        ${this.actionAttributes('viewPromptVariant', [item.id])}>查看差异</button>
                       <button class="btn btn-primary btn-sm" type="button"
                        ${this.actionAttributes('applyPromptVariant', [item.id])}>应用</button>
                       <button class="btn btn-text btn-sm" type="button"
                        ${this.actionAttributes('rejectPromptVariant', [item.id])}>拒绝</button>`;
        } else if (type === 'tool') {
            actions = `<button class="btn btn-secondary btn-sm" type="button"
                        ${this.actionAttributes('viewRepairProposal', [item.id])}>查看失败证据</button>`
                + (status === 'approved'
                    ? `<button class="btn btn-primary btn-sm" type="button"
                        ${this.actionAttributes('applyRepairProposal', [item.id])}>应用</button>`
                    : `<button class="btn btn-primary btn-sm" type="button"
                        ${this.actionAttributes('approveRepairProposal', [item.id])}>批准</button>`)
                + `<button class="btn btn-text btn-sm" type="button"
                        ${this.actionAttributes('rejectRepairProposal', [item.id])}>拒绝</button>`;
        } else {
            actions = '';
        }

        return `
            <div class="dreams-review-item" data-review-id="${this.escapeHtml(String(item.id || ''))}">
                <div class="dreams-review-item-head">
                    <span class="dreams-review-type">${this.escapeHtml(title)}</span>
                    <span class="dreams-review-status">${this.escapeHtml(statusLabel)}</span>
                </div>
                <div class="dreams-review-title">${this.escapeHtml(item.title || '')}</div>
                <div class="dreams-review-meta">${meta.map(part => `<span>${part}</span>`).join('')}</div>
                <div class="dreams-review-actions">${actions}</div>
            </div>`;
    };

    GLaDOSConsole.prototype.reviewHint = function (text) {
        const hint = document.getElementById('dreamsReviewHint');
        if (!hint) return;
        hint.hidden = !text;
        hint.textContent = text || '';
    };

    GLaDOSConsole.prototype.confirmReviewMemory = async function (id) {
        const item = (this._dreamsReviewItems || []).find(entry => entry.id === id);
        try {
            const response = await this.authFetch(
                `/api/memory/candidates/${encodeURIComponent(id)}/confirm`, {
                    method: 'POST',
                    headers: { 'Content-Type': 'application/json' },
                    body: JSON.stringify({
                        expectedFingerprint: this.dreamsCandidateFingerprint(
                            (this._dreamsReviewItems || []).filter(entry => entry.type === 'memory'))
                    })
                });
            const result = await response.json().catch(() => ({}));
            if (!response.ok) throw new Error(result.error || `确认失败（HTTP ${response.status}）`);
            this.reviewHint(result.applied ? '已加入长期记忆。' : this.dreamsConfirmFallbackText(result.status));
            await this.loadDreamsReview('memory');
            await this.loadDreamsCounts();
        } catch (error) {
            GLaDOSLogger.error('Review memory confirm failed:', error);
            this.reviewHint(`确认失败：${error.message}`);
            void item;
        }
    };

    GLaDOSConsole.prototype.editReviewMemory = async function (id) {
        const item = (this._dreamsReviewItems || []).find(entry => entry.id === id);
        if (!item) return;
        const content = await this.promptForDreamsText(
            '修改后保留', '确认后这条内容会以你修改后的版本进入长期记忆晋升流程。', item.title || '');
        if (content === null || !content.trim()) return;
        try {
            const response = await this.authFetch(`/api/memory/candidates/${encodeURIComponent(id)}`, {
                method: 'PUT',
                headers: { 'Content-Type': 'application/json' },
                body: JSON.stringify({ content: content.trim() })
            });
            const result = await response.json().catch(() => ({}));
            if (!response.ok) throw new Error(result.error || `保存失败（HTTP ${response.status}）`);
            this.reviewHint('已保存你的修改，可在「记忆库」记住这条。');
            await this.loadDreamsReview('memory');
            await this.loadDreamsCounts();
        } catch (error) {
            GLaDOSLogger.error('Review memory edit failed:', error);
            this.reviewHint(`保存失败：${error.message}`);
        }
    };

    GLaDOSConsole.prototype.ignoreReviewMemory = async function (id) {
        try {
            const response = await this.authFetch(
                `/api/memory/candidates/${encodeURIComponent(id)}/ignore`, {
                    method: 'POST',
                    headers: { 'Content-Type': 'application/json' },
                    body: JSON.stringify({ reason: 'user_ignored' })
                });
            const result = await response.json().catch(() => ({}));
            if (!response.ok) throw new Error(result.error || `操作失败（HTTP ${response.status}）`);
            this.reviewHint('已忽略该候选。');
            await this.loadDreamsReview('memory');
            await this.loadDreamsCounts();
        } catch (error) {
            GLaDOSLogger.error('Review memory ignore failed:', error);
            this.reviewHint(`操作失败：${error.message}`);
        }
    };

    GLaDOSConsole.prototype.viewPromptVariant = async function (id) {
        try {
            const response = await this.authFetch(
                `/api/reflection/prompt-variants/${encodeURIComponent(id)}`);
            const data = await response.json().catch(() => ({}));
            if (!response.ok) throw new Error(data.error || `读取失败（HTTP ${response.status}）`);
            const prompt = data.prompt || '';
            this.showModal('回答方式改进建议', `
                <p class="dreams-hint">这是回答方式（提示词）的候选内容。应用后只影响回答方式，
                不会改变你的记忆；确认后可在「完整审核页」回滚。</p>
                <pre class="dreams-diff">${this.escapeHtml(prompt)}</pre>`);
        } catch (error) {
            GLaDOSLogger.error('Prompt variant read failed:', error);
            this.reviewHint(`读取失败：${error.message}`);
        }
    };

    GLaDOSConsole.prototype.applyPromptVariant = async function (id) {
        if (!await this.customConfirm(
            '应用后会启用这个回答方式（提示词）版本。它只影响回答方式，不会修改你的记忆。',
            '应用回答方式改进', '应用', '取消')) {
            return;
        }
        await this.runReviewAction(`/api/reflection/prompt-variants/${encodeURIComponent(id)}/apply`,
            '回答方式改进已应用。');
    };

    GLaDOSConsole.prototype.rejectPromptVariant = async function (id) {
        await this.runReviewAction(`/api/reflection/prompt-variants/${encodeURIComponent(id)}/reject`,
            '已拒绝该回答方式改进。');
    };

    GLaDOSConsole.prototype.viewRepairProposal = function (id) {
        const item = (this._dreamsReviewItems || []).find(entry => entry.id === id);
        if (!item) return;
        const rows = [
            ['工具', item.toolName || '未知'],
            ['修复类型', item.type || ''],
            ['失败样本', String(item.evidenceCount ?? 0)],
            ['影响度', String(item.impactScore ?? '')],
            ['当前状态', item.status || 'pending']
        ];
        this.showModal('工具修复提案', `<div class="dreams-kv">${rows.map(([key, value]) =>
            `<div class="dreams-kv-row"><span class="dreams-kv-key">${this.escapeHtml(String(key))}</span>`
            + `<span class="dreams-kv-value">${this.escapeHtml(String(value))}</span></div>`).join('')}</div>`
            + '<p class="dreams-hint">这是工具行为修复提案，不是用户记忆。批准只是通过审核，'
            + '还需要单独「应用」才会生效。</p>');
    };

    GLaDOSConsole.prototype.approveRepairProposal = async function (id) {
        await this.runReviewAction(
            `/api/reflection/proposals/${encodeURIComponent(id)}/approve`, '方案已通过。');
    };

    GLaDOSConsole.prototype.applyRepairProposal = async function (id) {
        if (!await this.customConfirm(
            '应用后会改变这个工具的行为配置。这是工具修复，不是记忆更新。',
            '应用工具修复提案', '应用', '取消')) {
            return;
        }
        await this.runReviewAction(
            `/api/reflection/proposals/${encodeURIComponent(id)}/apply`, '方案已应用。');
    };

    GLaDOSConsole.prototype.rejectRepairProposal = async function (id) {
        await this.runReviewAction(
            `/api/reflection/proposals/${encodeURIComponent(id)}/reject`, '方案已拒绝。');
    };

    /**
     * 执行一次复盘动作。
     *
     * <p>只走"调用方给定 URL"这一条路：不同类别的审批各自有自己的端点，这里不做
     * 按类型分派的通用 approve（需求 §8.6 / §13.4）。</p>
     */
    GLaDOSConsole.prototype.runReviewAction = async function (url, successText) {
        // MX-08：单条提交期间防重复点击，成功后再刷新分类计数与概览
        if (this._reviewActionInFlight) return;
        this._reviewActionInFlight = true;
        try {
            const response = await this.authFetch(url, { method: 'POST' });
            const result = await response.json().catch(() => ({}));
            if (!response.ok) throw new Error(result.error || `操作失败（HTTP ${response.status}）`);
            this.reviewHint(successText);
            await this.loadDreamsReview(this.currentReviewType());
            await this.loadDreamsCounts();
        } catch (error) {
            GLaDOSLogger.error('Review action failed:', error);
            this.reviewHint(`操作失败：${error.message}`);
        } finally {
            this._reviewActionInFlight = false;
        }
    };

    // ==================== 视图四：梦境设置与运行记录（§9） ====================

    GLaDOSConsole.prototype.loadDreamsSettings = function () {
        const data = this._dreamsData;
        if (!data) return;
        const schedule = data.schedule || {};
        const dreaming = data.dreaming || {};
        const enabledState = this.dreamsEnabledState(schedule);
        const lastStatus = schedule.lastRunStatus || dreaming.lastRunStatus || 'never_run';
        const reason = schedule.lastRunMessage || dreaming.lastRunMessage || '';

        this.renderDreamsPhases(schedule, dreaming, lastStatus, reason);
        this.renderDreamsSchedule(schedule, enabledState, lastStatus, reason);
        this.renderDreamsAdvancedParams(data);
        this.renderDreamsRunLog();
        this.renderDreamsOptimization(data.optimization);
        this.bindDreamsBackfillActions(data.capabilities || {});
        // 设置视图也展示自动化档位：未加载过就先取一次
        if (!this._dreamsAutomation) {
            this.loadDreamsAutomation();
        } else {
            this.renderDreamsAutomationSettings();
        }
    };

    /** 自动化档位与当前策略说明（需求 §5.3 / §8.3.4）。 */
    GLaDOSConsole.prototype.renderDreamsAutomationSettings = function () {
        const automation = this._dreamsAutomation;
        const modeEl = document.getElementById('dreamsAutomationMode');
        const tierSelect = document.getElementById('dreamsAutomationTier');
        const thresholds = document.getElementById('dreamsAutomationThresholds');
        if (!automation) {
            if (modeEl) modeEl.textContent = '状态读取失败';
            return;
        }
        if (modeEl) {
            modeEl.textContent = automation.shadowEnabled
                ? '仅预览，不自动保存'
                : '预览已关闭';
        }
        if (tierSelect && tierSelect.value !== automation.tier) {
            tierSelect.value = automation.tier;
        }
        if (thresholds) {
            const values = automation.thresholds || {};
            this.renderDreamsKv(thresholds, [
                ['模式', automation.shadowEnabled ? '仅预览（不写入）' : '关闭'],
                ['档位', this.dreamsAutomationTierLabel(automation.tier)],
                ['最低评分', String(values.minScore ?? '—')],
                ['最低召回次数', String(values.minRecallCount ?? '—')],
                ['最低不同场景数', String(values.minUniqueQueries ?? '—')],
                ['稳定性跨度', `${values.minStabilityDays ?? '—'} 天`],
                ['单次上限', `${values.maxPromotionsPerRun ?? '—'} 条`],
                ['每日上限', `${values.maxPromotionsPerDay ?? '—'} 条`],
                ['策略版本', automation.strategyVersion || '—']
            ]);
        }
    };

    GLaDOSConsole.prototype.dreamsAutomationTierLabel = function (tier) {
        const labels = { conservative: '保守（默认）', balanced: '均衡', eager: '积极' };
        return labels[tier] || tier || '—';
    };

    /** 切换档位：只发送档位名，阈值由服务端推导（§5.3）。 */
    GLaDOSConsole.prototype.setDreamsAutomationTier = async function (tier) {
        const hint = document.getElementById('dreamsAutomationHint');
        const showHint = (text, isError) => {
            if (!hint) return;
            hint.hidden = !text;
            hint.textContent = text || '';
            hint.classList.toggle('is-error', Boolean(isError));
        };
        showHint('正在保存档位…', false);
        try {
            const response = await this.authFetch('/api/memory/automation/tier', {
                method: 'POST',
                headers: { 'Content-Type': 'application/json' },
                body: JSON.stringify({ tier })
            });
            const payload = await response.json().catch(() => ({}));
            if (!response.ok) {
                // 服务端拒绝时不留假状态：把选择退回真实档位并说明原因
                if (this._dreamsAutomation) this.renderDreamsAutomationSettings();
                showHint(payload.error || '保存自动化档位失败', true);
                return;
            }
            this._dreamsAutomation = payload;
            this.renderDreamsAutomationSettings();
            this.renderDreamsOverviewRecent();
            showHint('档位已保存。预览会按新档位重新判断。', false);
        } catch (error) {
            if (this._dreamsAutomation) this.renderDreamsAutomationSettings();
            showHint(`保存失败：${error.message}`, true);
        }
    };

    /** 立即评估一次（有界、只读记忆、只写审计）。 */
    GLaDOSConsole.prototype.evaluateShadowNow = async function () {
        const hint = document.getElementById('dreamsAutomationHint');
        const button = document.getElementById('dreamsAutomationEvaluateBtn');
        if (button) button.disabled = true;
        if (hint) {
            hint.hidden = false;
            hint.textContent = '正在按当前档位评估…';
        }
        try {
            const response = await this.authFetch('/api/memory/automation/shadow/evaluate', {
                method: 'POST',
                headers: { 'Content-Type': 'application/json' },
                body: '{}'
            });
            const payload = await response.json().catch(() => ({}));
            if (!response.ok) {
                if (hint) hint.textContent = payload.error || '评估失败';
                return;
            }
            this._dreamsAutomation = payload;
            this.renderDreamsAutomationSettings();
            this.renderDreamsOverviewRecent();
            const summary = payload.summary || {};
            if (hint) {
                hint.textContent = `评估完成：${summary.evaluated || 0} 条候选，`
                    + `${summary.wouldPromote || 0} 条满足自动晋升条件，`
                    + `${summary.needsConfirmation || 0} 条需要你确认。本次没有写入长期记忆。`;
            }
        } catch (error) {
            if (hint) hint.textContent = `评估失败：${error.message}`;
        } finally {
            if (button) button.disabled = false;
        }
    };

    /** §6.5：三个阶段的状态卡片，用用户能懂的说法 + 真实产出计数。 */
    GLaDOSConsole.prototype.renderDreamsPhases = function (schedule, dreaming, lastStatus, reason) {
        const metrics = dreaming.metrics || {};
        const hasResult = lastStatus === 'completed' || lastStatus === 'success'
            || lastStatus === 'partial_failure';
        const promoted = hasResult ? Number(metrics.promotions || 0) : null;
        const shortTerm = dreaming.shortTermCandidatesExtracted;
        const reflections = dreaming.reflectionCandidatesRecorded;
        const pendingReflections = Number(dreaming.pendingReflections || 0);

        const light = document.getElementById('dreamsPhaseLight');
        const rem = document.getElementById('dreamsPhaseRem');
        const deep = document.getElementById('dreamsPhaseDeep');
        const note = document.getElementById('dreamsPhasesNote');
        const result = document.getElementById('dreamsPhasesResult');

        if (light) {
            light.textContent = !hasResult ? this.dreamsStatusLabel(lastStatus)
                : (shortTerm === null || shortTerm === undefined
                    ? '已完成' : `收集 ${shortTerm} 条短期记忆`);
        }
        if (rem) {
            rem.textContent = !hasResult ? this.dreamsStatusLabel(lastStatus)
                : (reflections === null || reflections === undefined
                    ? '已完成' : `发现 ${reflections} 条反思`);
        }
        if (deep) {
            deep.textContent = !hasResult ? this.dreamsStatusLabel(lastStatus)
                : (promoted === null ? '已完成' : `更新 ${promoted} 条长期记忆`);
        }
        if (note) {
            note.textContent = schedule.sweepInFlight ? '正在运行' : '';
        }
        if (result) {
            const pending = pendingReflections > 0 ? ` · ${pendingReflections} 条反思待复核` : '';
            result.textContent = hasResult
                ? `最后结果：${this.dreamsStatusLabel(lastStatus)}${pending}`
                : (reason ? `最后结果：${this.dreamsStatusLabel(lastStatus)} · ${reason}` : '');
        }
    };

    /** §9.1 普通设置：只展示用户真正需要改的东西，不出现 Cron 原文。 */
    GLaDOSConsole.prototype.renderDreamsSchedule = function (schedule, enabledState, lastStatus, reason) {
        const timezone = this._dreamsData.timezone || '';
        const known = !!(enabledState && enabledState.known);
        const enabled = known && enabledState.enabled === true;
        const rows = [
            // MX-03：与概览摘要同源，未知不写成「已停用」、也不拿 nextRunAtMs 当证据。
            ['状态', this.dreamsEnabledLabel(enabledState)],
            ['整理时间', this.describeDreamsFrequency(schedule.frequency)],
            ['工作空间时区', timezone || '未设置（按系统时区）'],
            ['上次整理', this.formatDreamsTime(schedule.lastRunAtMs)],
            ['上次结果', this.dreamsStatusLabel(lastStatus)],
            ['下次整理', !known ? '未知' : (enabled ? this.formatDreamsTime(schedule.nextRunAtMs) : '—')]
        ];
        if (reason) rows.push(['说明', reason]);
        else if (!known) rows.push(['说明', '未读取到启停状态，暂时无法判断自动整理是否开启。']);
        this.renderDreamsKv(document.getElementById('dreamsSchedule'), rows);
    };

    /** Cron 表达式 → 常见形态的中文说法；不常见时明确说是自定义计划，不硬猜。 */
    GLaDOSConsole.prototype.describeDreamsFrequency = function (frequency) {
        if (!frequency) return '未设置';
        const normalized = String(frequency).trim();
        const daily = /^(\d+)\s+(\d+)\s+\*\s+\*\s+\*$/.exec(normalized);
        if (daily) {
            const minute = String(Number(daily[1])).padStart(2, '0');
            const hour = String(Number(daily[2])).padStart(2, '0');
            return `每天 ${hour}:${minute}`;
        }
        if (normalized === '0 3 * * *') return '每天 03:00';
        return '自定义计划（原始表达式见「高级设置」）';
    };

    /** MX-10：整理时间与时区的可用设置入口（每天 HH:mm + IANA 时区 / 跟随系统）。 */
    GLaDOSConsole.prototype.openDreamsScheduleEditor = function () {
        const schedule = this._dreamsSchedule || {};
        const timezone = this._dreamsData ? (this._dreamsData.timezone || '') : '';
        const frequency = schedule.frequency || '';
        const daily = /^(\d+)\s+(\d+)\s+\*\s+\*\s+\*$/.exec(String(frequency).trim());
        const currentTime = daily
            ? `${String(Number(daily[2])).padStart(2, '0')}:${String(Number(daily[1])).padStart(2, '0')}`
            : '';
        const nextRun = schedule.nextRunAtMs ? this.formatDreamsTime(schedule.nextRunAtMs) : '未知';

        const tzOptions = [
            { value: '', label: '跟随系统时区' },
            { value: 'Asia/Shanghai', label: 'Asia/Shanghai（中国标准时间）' },
            { value: 'UTC', label: 'UTC' },
            { value: 'America/New_York', label: 'America/New_York' },
            { value: 'Europe/London', label: 'Europe/London' }
        ];
        if (timezone && !tzOptions.some(o => o.value === timezone)) {
            tzOptions.push({ value: timezone, label: timezone });
        }
        const customNote = daily
            ? ''
            : '<p class="dreams-section-note">当前是自定义计划（原始 Cron 见「高级设置」）。'
                + '选择一个时间可改为每天整理，不选择则保持自定义计划。</p>';

        this.showModal('修改整理时间', `
            <p class="dreams-hint">这是全局设置，会影响所有用户。保存不会改变「启用梦境整理」开关或自动化档位。</p>
            ${customNote}
            <label class="dreams-field-label" for="dreamsScheduleTime">每天整理时间</label>
            <input type="time" class="form-control" id="dreamsScheduleTime" value="${this.escapeHtml(currentTime)}">
            <label class="dreams-field-label" for="dreamsScheduleTimezone">时区</label>
            <select class="dreams-select" id="dreamsScheduleTimezone">
                ${tzOptions.map(o => `<option value="${this.escapeHtml(o.value)}"${o.value === timezone ? ' selected' : ''}>${this.escapeHtml(o.label)}</option>`).join('')}
            </select>
            <p class="dreams-section-note">当前计划：${this.escapeHtml(this.describeDreamsFrequency(frequency))} · 生效后下一次：${this.escapeHtml(nextRun)}</p>`,
            async () => {
                const timeEl = document.getElementById('dreamsScheduleTime');
                const tzEl = document.getElementById('dreamsScheduleTimezone');
                const time = timeEl ? timeEl.value : '';
                const tz = tzEl ? tzEl.value : '';
                return await this.saveDreamsSchedule(time, tz) ? true : false;
            },
            '保存', '取消');
    };

    GLaDOSConsole.prototype.saveDreamsSchedule = async function (time, timezone) {
        try {
            const response = await this.authFetch('/api/memory/dreaming/schedule', {
                method: 'POST',
                headers: { 'Content-Type': 'application/json' },
                body: JSON.stringify({ frequency: time || '', timezone: timezone || '' })
            });
            const result = await response.json().catch(() => ({}));
            if (!response.ok) {
                this.showToast(result.error || '保存整理计划失败', 'error');
                return false;
            }
            await this.loadDreamsSummary();
            this.loadDreamsSettings();
            this.showToast(result.message || '整理计划已保存', 'success');
            return true;
        } catch (error) {
            GLaDOSLogger.error('Failed to save dreaming schedule:', error);
            this.showToast(`保存失败：${error.message}`, 'error');
            return false;
        }
    };

    /** §9.2 高级设置：原始参数，折叠展示。 */
    GLaDOSConsole.prototype.renderDreamsAdvancedParams = function (data) {
        const schedule = data.schedule || {};
        const dreaming = data.dreaming || {};
        const rows = [
            ['原始 Cron 表达式', schedule.frequency || '未设置'],
            ['调度状态', schedule.schedulingState || '未知'],
            ['记忆条目数', String((data.stats || {}).structured_entries ?? '—')],
            ['主题文件数', String((data.stats || {}).topics_count ?? '—')],
            ['记忆晋升阈值', '见 PromotionGate（评分 / 召回 / 场景数）'],
            ['日记文件', dreaming.diaryFile || 'DREAMS.md']
        ];
        const metrics = dreaming.metrics || {};
        rows.push(['深睡已应用操作', String(metrics.opsApplied ?? '—')]);
        rows.push(['重写被拒次数', String(metrics.rewriteRejections ?? '—')]);
        rows.push(['仅追加保留条目', String(metrics.appendFallbackEntries ?? '—')]);
        rows.push(['各阶段耗时(ms)', `浅睡 ${metrics.phaseLightMs ?? '—'} · 快速眼动期 ${metrics.phaseRemMs ?? '—'} · 深睡 ${metrics.phaseDeepMs ?? '—'}`]);
        this.renderDreamsKv(document.getElementById('dreamsAdvancedParams'), rows);
    };

    /** §9.3 运行记录：技术计数保留，但状态已用户化。 */
    GLaDOSConsole.prototype.renderDreamsRunLog = function () {
        const data = this._dreamsData || {};
        const dreaming = data.dreaming || {};
        const schedule = data.schedule || {};
        const stats = data.stats || {};
        const lastStatus = schedule.lastRunStatus || dreaming.lastRunStatus || 'never_run';
        const reason = schedule.lastRunMessage || dreaming.lastRunMessage || '';
        const metrics = dreaming.metrics || {};
        const hasResult = lastStatus === 'completed' || lastStatus === 'success'
            || lastStatus === 'partial_failure';

        const counterRows = [
            ['长期记忆条目', String(stats.structured_entries ?? '—')],
            ['主题文件', String(stats.topics_count ?? '—')],
            ['待加入长期记忆', String(stats.promotion_candidates ?? '—')],
            ['本次更新主题', hasResult ? String(metrics.opsApplied ?? 0) : '—'],
            ['本次加入长期记忆', hasResult ? String(metrics.promotions ?? 0) : '—'],
            ['本次只追加未覆盖', hasResult ? String(metrics.appendFallbackEntries ?? 0) : '—'],
            ['各阶段耗时', hasResult
                ? `浅睡 ${metrics.phaseLightMs ?? 0}ms · 快速眼动期 ${metrics.phaseRemMs ?? 0}ms · 深睡 ${metrics.phaseDeepMs ?? 0}ms`
                : '—']
        ];
        if (!hasResult) {
            counterRows.push(['本次是否整理', '本次未产生新的长期记忆' + (reason ? '：' + reason : '')]);
        }
        this.renderDreamsKv(document.getElementById('dreamsCounters'), counterRows);

        const excluded = data.excludedSessions || {};
        const excludedRows = Object.keys(excluded).map(key => [key, excluded[key]]);
        this.renderDreamsKv(document.getElementById('dreamsExclusions'),
            excludedRows.length ? excludedRows : [['—', '无']]);

        const diaryEl = document.getElementById('dreamsDiary');
        const showDiary = !document.getElementById('dreamsIncludeDiary')
            || document.getElementById('dreamsIncludeDiary').checked;
        if (diaryEl) {
            diaryEl.textContent = showDiary
                ? (data.diary && data.diary.trim()
                    ? this.formatDreamsDiary(data.diary) : '（暂无整理记录）')
                : '（已隐藏）';
        }
        const configuredTimezone = data.timezone || '';
        this._dreamsTimezone = configuredTimezone;
        const tzNote = document.getElementById('dreamsDiaryTimezone');
        if (tzNote) {
            tzNote.textContent = configuredTimezone
                ? `时间按工作空间时区显示（${configuredTimezone}）`
                : '时间按你的本地时区显示' + this.dreamsTimezoneSuffix();
        }
    };

    /** §9.4：跳转工作空间并选中 DREAMS.md，不重复做第二个编辑器。 */
    GLaDOSConsole.prototype.openDreamsFile = function () {
        window.location.hash = '#workspace?file=' + encodeURIComponent('DREAMS.md');
    };

    /** §9.1：运行情况开关——保存后由后端热更新调度器。 */
    GLaDOSConsole.prototype.setDreamsEnabled = async function (enabled) {
        const hint = document.getElementById('dreamsSummaryHint');
        try {
            const response = await this.authFetch('/api/memory/dreaming/enabled', {
                method: 'POST',
                headers: { 'Content-Type': 'application/json' },
                body: JSON.stringify({ enabled })
            });
            const result = await response.json().catch(() => ({}));
            if (!response.ok) throw new Error(result.error || `操作失败（HTTP ${response.status}）`);
            if (hint) {
                hint.hidden = false;
                hint.textContent = enabled ? '已启用梦境整理。' : '已停用梦境整理。';
            }
            await this.loadDreamsSummary();
            this.loadDreamsSettings();
        } catch (error) {
            GLaDOSLogger.error('Failed to toggle dreaming:', error);
            const toggle = document.getElementById('dreamsEnabledToggle');
            if (toggle) toggle.checked = !enabled;
            if (hint) {
                hint.hidden = false;
                hint.textContent = `操作失败：${error.message}`;
            }
        }
    };

    /** §8.4：系统进化（Prompt 优化）单独统计，不与"记忆整理完成"混用。 */
    GLaDOSConsole.prototype.renderDreamsOptimization = function (optimization) {
        const section = document.getElementById('dreamsOptimizationSection');
        const el = document.getElementById('dreamsOptimization');
        if (!section || !el) return;
        if (!optimization) {
            section.hidden = true;
            return;
        }
        section.hidden = false;
        const rows = [
            ['功能', optimization.enabled ? '已启用' : '未启用'],
            ['自动采用', optimization.autoApplyOptimization ? '已开启' : '未开启'],
            ['待确认建议', String(optimization.pendingSuggestions ?? 0)],
            ['已生效优化', optimization.activeOptimization ? '有' : '无']
        ];
        if (optimization.note) rows.push(['说明', optimization.note]);
        this.renderDreamsKv(el, rows);
    };

    /**
     * §9 高级维护：三个操作——先预览、再确认、后执行，并显示真实计数。
     * 按后端 capabilities 启用；失败显示原因。
     */
    GLaDOSConsole.prototype.bindDreamsBackfillActions = function (capabilities) {
        const actions = [
            { id: 'dreamsBackfillBtn', operation: 'backfill', allowed: capabilities.backfill !== false,
              endpoint: '/api/memory/backfill', body: { stageShortTerm: false },
              title: '将归档记忆摘录到日记' },
            { id: 'dreamsResetBtn', operation: 'reset', allowed: capabilities.reset !== false,
              endpoint: '/api/memory/backfill/reset', body: {},
              title: '移除回填内容' },
            { id: 'dreamsClearGroundedBtn', operation: 'clear-grounded', allowed: capabilities.clearGrounded !== false,
              endpoint: '/api/memory/clear-grounded', body: {},
              title: '清理未使用的回填暂存记忆' }
        ];
        for (const action of actions) {
            const button = document.getElementById(action.id);
            if (!button) continue;
            button.disabled = !action.allowed;
            if (button.dataset.bound) continue;
            button.dataset.bound = '1';
            button.textContent = action.allowed ? '预览并执行' : '不可用';
            button.onclick = async () => {
                try {
                    const preview = await this.authFetch('/api/memory/backfill/preview', {
                        method: 'POST',
                        headers: { 'Content-Type': 'application/json' },
                        body: JSON.stringify({ operation: action.operation })
                    });
                    const previewBody = await preview.json();
                    if (!preview.ok) throw new Error(previewBody.error || `预览失败（HTTP ${preview.status}）`);
                    const summary = this.dreamsPreviewSummary(action.operation, previewBody);
                    if (!await this.customConfirm(summary, action.title, '执行', '取消')) return;

                    const response = await this.authFetch(action.endpoint, {
                        method: 'POST',
                        headers: { 'Content-Type': 'application/json' },
                        body: JSON.stringify(action.body)
                    });
                    const result = await response.json();
                    if (!response.ok) throw new Error(result.error || `操作失败（HTTP ${response.status}）`);
                    // 先刷新摘要再写结果：刷新会重写同一处提示，顺序反了会把结果吞掉
                    await this.loadDreamsSummary();
                    this.loadDreamsSettings();
                    const hint = document.getElementById('dreamsSummaryHint');
                    if (hint) {
                        hint.hidden = false;
                        hint.textContent = `${action.title}：${this.dreamsResultSummary(action.operation, result)}`;
                    }
                } catch (error) {
                    GLaDOSLogger.error('Dreams maintenance action failed:', error);
                    const hint = document.getElementById('dreamsSummaryHint');
                    if (hint) {
                        hint.hidden = false;
                        hint.textContent = `操作失败：${error.message}`;
                    }
                }
            };
        }
    };

    /** 预览结果 → 可读摘要。 */
    GLaDOSConsole.prototype.dreamsPreviewSummary = function (operation, preview) {
        const detail = preview || {};
        if (operation === 'backfill') {
            if (detail.reason) return `将归档记忆摘录到日记：${detail.reason}。是否继续？`;
            return `将归档记忆摘录到日记：\n- 归档总数：${detail.archivedTotal ?? 0}\n- 预计新增：${detail.wouldWrite ?? 0}\n- 跳过（已回填）：${detail.skipped ?? 0}\n是否继续？`;
        }
        if (operation === 'reset') {
            if (detail.reason) return `移除回填内容：${detail.reason}。是否继续？`;
            return `移除回填内容：\n- 整理记录中待移除：${detail.diaryEntriesToRemove ?? 0} 条\n- 暂存条目转归档：${detail.stagedToArchive ?? 0} 条\n- 清除回填记录：${detail.markersToClear ?? 0} 项\n执行后相同内容可以重新回填。是否继续？`;
        }
        if (operation === 'clear-grounded') {
            if (detail.reason) return `清理未使用的回填暂存记忆：${detail.reason}。是否继续？`;
            return `清理未使用的回填暂存记忆：预计归档 ${detail.wouldArchive ?? 0} 条。是否继续？`;
        }
        return '是否继续？';
    };

    /** 执行结果 → 可读摘要。 */
    GLaDOSConsole.prototype.dreamsResultSummary = function (operation, result) {
        const detail = result || {};
        if (operation === 'backfill') {
            const written = detail.affected ?? 0;
            const total = detail.totalArchived ?? 0;
            if (written === 0 && total === 0) return '未发现可读取的归档记忆（无变化）。';
            if (written === 0) return `无变化：${total} 条归档均已回填（可先移除回填内容）。`;
            return `新增 ${written} 条摘录（归档共 ${total} 条）。`;
        }
        if (operation === 'reset') {
            return `移除 ${detail.affected ?? 0} 条记录，归档暂存 ${detail.stagedRemoved ?? 0} 条，清除回填记录 ${detail.markersCleared ?? 0} 项。`;
        }
        if (operation === 'clear-grounded') {
            const n = detail.affected ?? 0;
            return n === 0 ? '没有未使用的回填暂存条目（无变化）。' : `已归档 ${n} 条未使用的回填暂存条目。`;
        }
        return '完成。';
    };

    // ==================== 文案与时区辅助 ====================

    GLaDOSConsole.prototype.dreamsStatusLabel = function (status) {
        if (!status) return '尚未运行';
        const key = String(status).toLowerCase();
        return RUN_STATUS_LABELS[key] || status;
    };

    GLaDOSConsole.prototype.dreamsOriginLabel = function (origin) {
        const key = String(origin || '').toUpperCase();
        if (key === 'OWNER') return '用户确认';
        if (key === 'AGENT') return 'AI 整理';
        if (key === 'UNTRUSTED') return '来源待确认';
        if (key === 'SYSTEM') return '系统生成';
        return key ? key : '未知';
    };

    GLaDOSConsole.prototype.dreamsCandidateReasonLabel = function (reason) {
        return CANDIDATE_REASON_LABELS[reason] || reason;
    };

    /** 本地时区后缀，如 "（UTC+08:00）"；无偏移信息时返回空串。 */
    GLaDOSConsole.prototype.dreamsTimezoneSuffix = function () {
        try {
            const zone = Intl.DateTimeFormat().resolvedOptions().timeZone || '';
            const offsetMinutes = -new Date().getTimezoneOffset();
            const sign = offsetMinutes >= 0 ? '+' : '-';
            const abs = Math.abs(offsetMinutes);
            const hh = String(Math.floor(abs / 60)).padStart(2, '0');
            const mm = String(abs % 60).padStart(2, '0');
            const offset = `UTC${sign}${hh}:${mm}`;
            return zone ? `（${offset}，${zone}）` : `（${offset}）`;
        } catch (error) {
            return '';
        }
    };

    /**
     * 整理记录中的 UTC 时间按浏览器时区转换展示，并把相位标题本地化。
     * 只转换展示文本，不改写历史文件（历史 UTC 记录保留原始时刻）。
     */
    GLaDOSConsole.prototype.formatDreamsDiary = function (text) {
        if (!text) return '';
        return text.split('\n').map(line => {
            const match = /^##\s+(.+?)\s+-\s+(\d{4}-\d{2}-\d{2}T[0-9:.]+Z?)\s*$/.exec(line);
            if (!match) return line;
            const title = PHASE_TITLE_LABELS[match[1].trim()] || match[1].trim();
            return `## ${title} · ${this.formatDreamsInstant(match[2])}`;
        }).join('\n');
    };

    /**
     * ISO 时刻 → 易读本地时间 + 偏移，如 "2026-09-14 15:05（UTC+08:00）"。
     * 若配置了工作空间时区则按该时区转换，否则按浏览器本地时区。
     */
    GLaDOSConsole.prototype.formatDreamsInstant = function (iso) {
        const date = new Date(iso);
        if (isNaN(date.getTime())) return iso;
        const zone = this._dreamsTimezone || undefined;
        try {
            const formatter = new Intl.DateTimeFormat('zh-CN', {
                timeZone: zone, year: 'numeric', month: '2-digit', day: '2-digit',
                hour: '2-digit', minute: '2-digit', hour12: false
            });
            const parts = {};
            formatter.formatToParts(date).forEach(part => { parts[part.type] = part.value; });
            const local = `${parts.year}-${parts.month}-${parts.day} ${parts.hour}:${parts.minute}`;
            return `${local}${this.dreamsOffsetLabel(date, zone)}`;
        } catch (error) {
            return date.toLocaleString('zh-CN');
        }
    };

    /** 时区偏移标签，如 "（UTC+08:00，Asia/Shanghai）"；取不到时返回空串。 */
    GLaDOSConsole.prototype.dreamsOffsetLabel = function (date, zone) {
        try {
            const formatter = new Intl.DateTimeFormat('en-US', { timeZone: zone, timeZoneName: 'longOffset' });
            const namePart = formatter.formatToParts(date).find(part => part.type === 'timeZoneName');
            const match = /GMT([+-]\d{2}:\d{2})?/.exec(namePart ? namePart.value : '');
            const offset = match && match[1] ? `UTC${match[1]}` : 'UTC';
            return `（${offset}${zone ? '，' + zone : ''}）`;
        } catch (error) {
            return '';
        }
    };

    /** ISO 日期 → "2026年9月25日"；无法解析时原样返回。 */
    GLaDOSConsole.prototype.formatDreamsDate = function (iso) {
        const match = /^(\d{4})-(\d{2})-(\d{2})$/.exec(String(iso || ''));
        if (!match) return iso || '今天';
        return `${match[1]}年${Number(match[2])}月${Number(match[3])}日`;
    };

    /** 键值列表渲染：全部经 escapeHtml，避免服务端内容注入。 */
    GLaDOSConsole.prototype.renderDreamsKv = function (element, rows) {
        if (!element) return;
        element.innerHTML = rows.map(([key, value]) =>
            `<div class="dreams-kv-row"><span class="dreams-kv-key">${this.escapeHtml(String(key))}</span>` +
            `<span class="dreams-kv-value">${this.escapeHtml(String(value))}</span></div>`
        ).join('');
    };

    GLaDOSConsole.prototype.formatDreamsTime = function (millis) {
        if (!millis) return '—';
        try {
            return new Date(Number(millis)).toLocaleString('zh-CN');
        } catch (error) {
            return String(millis);
        }
    };

    // N-06：候选指纹只用稳定字段（id/content/importance），与后端
    // MemoryEvolver.candidateFingerprint 同一算法。不得纳入 score——后端
    // computeScore 含时间衰减，两次计算必然漂移，指纹将永远失配。
    GLaDOSConsole.prototype.dreamsCandidateFingerprint = function (items) {
        return (Array.isArray(items) ? items : []).map(item => [
            item.id || '', item.content || item.title || '', item.importance ?? ''
        ].join('\u001f')).sort().join('\u001e');
    };

    /**
     * 轻量文本输入弹窗（记忆「修改后保留」用）。
     *
     * <p>确认返回输入内容，取消返回 null。不用浏览器 prompt：样式与主题不一致，
     * 且在移动端不可控。</p>
     */
    GLaDOSConsole.prototype.promptForDreamsText = function (title, description, initial) {
        const modal = document.getElementById('modal');
        const modalBody = document.getElementById('modalBody');
        const modalConfirm = document.getElementById('modalConfirm');
        const modalCancel = document.getElementById('modalCancel');
        if (!modal || !modalBody || !modalConfirm || !modalCancel) return Promise.resolve(null);

        this.prepareModalDialog(title, 'info');
        modalBody.innerHTML = `
            <p class="dreams-hint">${this.escapeHtml(description || '')}</p>
            <textarea class="form-control dreams-edit-input" id="dreamsEditInput" rows="6"></textarea>`;
        modalConfirm.textContent = '保存';
        modalCancel.textContent = '取消';
        modalConfirm.style.display = 'block';
        modalCancel.style.display = 'block';
        const input = document.getElementById('dreamsEditInput');
        if (input) input.value = initial || '';

        return new Promise(resolve => {
            let settled = false;
            const finish = value => {
                if (settled) return;
                settled = true;
                if (this._activeDialog) this._activeDialog = null;
                cleanup();
                resolve(value);
                this.hideModal();
            };
            const onKeydown = event => {
                if (event.key === 'Escape') finish(null);
            };
            const cleanup = () => {
                modalConfirm.onclick = null;
                modalCancel.onclick = null;
                document.removeEventListener('keydown', onKeydown);
            };
            this._activeDialog = { resolve, cleanup, cancelValue: null };
            modalConfirm.onclick = () => {
                const field = document.getElementById('dreamsEditInput');
                finish(field ? field.value : null);
            };
            modalCancel.onclick = () => finish(null);
            document.addEventListener('keydown', onKeydown);
            this.presentModal();
        });
    };
})();
