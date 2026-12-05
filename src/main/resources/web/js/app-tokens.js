// GLaDOS Web Console - Tokens Module

    /**
     * 初始化并加载 Token 消耗页面。
     * 设置默认日期范围（最近 30 天），绑定刷新按钮，然后拉取数据。
     */
GLaDOSConsole.prototype.loadTokenUsage = async function () {
        const today = new Date();
        const twoDaysAgo = new Date(today);
        twoDaysAgo.setDate(today.getDate() - 2);

        const formatDate = (date) => {
            const year = date.getFullYear();
            const month = String(date.getMonth() + 1).padStart(2, '0');
            const day = String(date.getDate()).padStart(2, '0');
            return `${year}-${month}-${day}`;
        };

        const startInput = document.getElementById('tokenStartDate');
        const endInput = document.getElementById('tokenEndDate');

        startInput.value = formatDate(twoDaysAgo);
        endInput.value = formatDate(today);
        this.bindTokenDatePickers();

        // 绑定刷新按钮（避免重复绑定）
        const refreshBtn = document.getElementById('tokenRefreshBtn');
        refreshBtn.onclick = () => this.fetchTokenStats();

        // 日期边界与统计时区可能不一致，明确说明，不用静默的推测时区。
        const hint = document.getElementById('tokenTimezoneHint');
        if (hint) {
            hint.textContent = `日期范围按本机时区选择（${this.getLocalTimezoneLabel()}）；统计按服务器时区归档，两者不同时日期边界可能相差一天。`;
        }

        await this.fetchTokenStats();
};

/**
 * Token 用量页面使用自定义日期选择器，确保日期弹层随应用主题显示。
 */
GLaDOSConsole.prototype.bindTokenDatePickers = function () {
        if (this._tokenDatePickerCleanup) this._tokenDatePickerCleanup();

        const pickers = Array.from(document.querySelectorAll('.token-date-picker'));
        if (!pickers.length) return;

        const weekdays = ['一', '二', '三', '四', '五', '六', '日'];
        const today = new Date();
        const toKey = (date) => {
            const year = date.getFullYear();
            const month = String(date.getMonth() + 1).padStart(2, '0');
            const day = String(date.getDate()).padStart(2, '0');
            return `${year}-${month}-${day}`;
        };
        const parseKey = (value) => {
            const match = /^(\d{4})-(\d{2})-(\d{2})$/.exec(value || '');
            if (!match) return null;
            const date = new Date(Number(match[1]), Number(match[2]) - 1, Number(match[3]));
            return toKey(date) === value ? date : null;
        };
        const formatDisplay = (date) => `${date.getFullYear()}/${String(date.getMonth() + 1).padStart(2, '0')}/${String(date.getDate()).padStart(2, '0')}`;
        const states = [];
        const closeAll = () => states.forEach((state) => {
            state.popover.hidden = true;
            state.trigger.setAttribute('aria-expanded', 'false');
        });

        pickers.forEach((picker) => {
            const input = picker.querySelector('input');
            const trigger = picker.querySelector('.token-date-trigger');
            const value = picker.querySelector('.token-date-value');
            const popover = picker.querySelector('.token-calendar-popover');
            const selectedDate = parseKey(input.value) || new Date();
            const state = { picker, input, trigger, value, popover, viewDate: new Date(selectedDate.getFullYear(), selectedDate.getMonth(), 1) };
            popover.addEventListener('click', (event) => event.stopPropagation());

            const updateValue = () => {
                const date = parseKey(input.value);
                value.textContent = date ? formatDisplay(date) : '选择日期';
            };
            const render = () => {
                const year = state.viewDate.getFullYear();
                const month = state.viewDate.getMonth();
                const firstDayOffset = (new Date(year, month, 1).getDay() + 6) % 7;
                const firstVisibleDate = new Date(year, month, 1 - firstDayOffset);
                const selectedKey = input.value;
                const todayKey = toKey(today);
                const firstYear = Math.min(2020, year - 10);
                const lastYear = Math.max(today.getFullYear() + 5, year + 10);
                const years = Array.from({ length: lastYear - firstYear + 1 }, (_, index) => firstYear + index);
                const days = Array.from({ length: 42 }, (_, index) => {
                    const date = new Date(firstVisibleDate.getFullYear(), firstVisibleDate.getMonth(), firstVisibleDate.getDate() + index);
                    const dateKey = toKey(date);
                    const classes = ['token-calendar-day'];
                    if (date.getMonth() !== month) classes.push('is-outside-month');
                    if (dateKey === selectedKey) classes.push('is-selected');
                    if (dateKey === todayKey) classes.push('is-today');
                    return `<button class="${classes.join(' ')}" type="button" data-date="${dateKey}" aria-label="${date.getFullYear()}年${date.getMonth() + 1}月${date.getDate()}日">${date.getDate()}</button>`;
                }).join('');
                popover.innerHTML = `
                    <div class="token-calendar-header">
                        <button class="token-calendar-nav token-calendar-prev" type="button" data-action="previous" aria-label="上个月"></button>
                        <div class="token-calendar-period">
                            <select class="token-calendar-select" data-action="year" aria-label="选择年份">${years.map((item) => `<option value="${item}"${item === year ? ' selected' : ''}>${item} 年</option>`).join('')}</select>
                            <select class="token-calendar-select token-calendar-month-select" data-action="month" aria-label="选择月份">${Array.from({ length: 12 }, (_, index) => `<option value="${index}"${index === month ? ' selected' : ''}>${index + 1} 月</option>`).join('')}</select>
                        </div>
                        <button class="token-calendar-nav token-calendar-next" type="button" data-action="next" aria-label="下个月"></button>
                    </div>
                    <div class="token-calendar-weekdays">${weekdays.map((day) => `<span>${day}</span>`).join('')}</div>
                    <div class="token-calendar-days">${days}</div>
                    <div class="token-calendar-footer"><button type="button" data-action="today">今天</button></div>`;
                popover.querySelector('[data-action="previous"]').onclick = () => {
                    state.viewDate = new Date(year, month - 1, 1);
                    render();
                };
                popover.querySelector('[data-action="next"]').onclick = () => {
                    state.viewDate = new Date(year, month + 1, 1);
                    render();
                };
                popover.querySelector('[data-action="year"]').onchange = (event) => {
                    state.viewDate = new Date(Number(event.target.value), month, 1);
                    render();
                };
                popover.querySelector('[data-action="month"]').onchange = (event) => {
                    state.viewDate = new Date(year, Number(event.target.value), 1);
                    render();
                };
                popover.querySelector('[data-action="today"]').onclick = () => chooseDate(today);
                popover.querySelectorAll('[data-date]').forEach((day) => {
                    day.onclick = () => chooseDate(parseKey(day.dataset.date));
                });
            };
            const chooseDate = (date) => {
                input.value = toKey(date);
                state.viewDate = new Date(date.getFullYear(), date.getMonth(), 1);
                updateValue();
                input.dispatchEvent(new Event('change', { bubbles: true }));
                closeAll();
            };

            updateValue();
            render();
            trigger.onclick = () => {
                const shouldOpen = popover.hidden;
                closeAll();
                if (shouldOpen) {
                    render();
                    popover.hidden = false;
                    trigger.setAttribute('aria-expanded', 'true');
                }
            };
            states.push(state);
        });

        const handleOutsideClick = (event) => {
            const eventPath = event.composedPath ? event.composedPath() : [];
            if (!eventPath.some((node) => pickers.includes(node))) closeAll();
        };
        const handleEscape = (event) => {
            if (event.key !== 'Escape') return;
            const openState = states.find((state) => !state.popover.hidden);
            if (!openState) return;
            closeAll();
            openState.trigger.focus();
        };
        document.addEventListener('click', handleOutsideClick);
        document.addEventListener('keydown', handleEscape);
        this._tokenDatePickerCleanup = () => {
            document.removeEventListener('click', handleOutsideClick);
            document.removeEventListener('keydown', handleEscape);
        };
};

    /**
     * 从后端拉取 Token 消耗统计数据并渲染页面。
     */
GLaDOSConsole.prototype.fetchTokenStats = async function () {
        const startDate = document.getElementById('tokenStartDate').value;
        const endDate = document.getElementById('tokenEndDate').value;

        if (!startDate || !endDate) return;

        const byModelBody = document.getElementById('tokenByModelBody');
        const byDateBody = document.getElementById('tokenByDateBody');
        const cacheBody = document.getElementById('tokenCacheBody');
        if (!byModelBody?.dataset.dataLoaded) this.renderTableState(byModelBody, 'loading', 8);
        if (!byDateBody?.dataset.dataLoaded) this.renderTableState(byDateBody, 'loading', 4);
        if (cacheBody && !cacheBody.dataset.dataLoaded) this.renderTableState(cacheBody, 'loading', 6);

        try {
            // ARC-02：按日期区间查询，快速连改日期时旧区间结果不会覆盖新区间。
            const response = await this.guardedRequest('token-usage:stats',
                `/api/token-stats?startDate=${startDate}&endDate=${endDate}`
            );
            if (!response) return;
            if (!response.ok) {
                GLaDOSLogger.error('Failed to fetch token stats:', response.status);
                const detail = await this.getResponseErrorMessage(response, 'Token 用量加载失败');
                const state = this.getHttpState(response);
                this.handleListLoadFailure(byModelBody, state, { colspan: 8, detail, onRetry: () => this.fetchTokenStats() });
                this.handleListLoadFailure(byDateBody, state, { colspan: 4, detail, onRetry: () => this.fetchTokenStats() });
                if (cacheBody) this.handleListLoadFailure(cacheBody, state, { colspan: 6, detail, onRetry: () => this.fetchTokenStats() });
                return;
            }
            const data = await response.json();
            this.renderTokenStats(data);
        } catch (error) {
            GLaDOSLogger.error('Token stats fetch error:', error);
            this.handleListLoadFailure(byModelBody, 'error', { colspan: 8, detail: error.message, onRetry: () => this.fetchTokenStats() });
            this.handleListLoadFailure(byDateBody, 'error', { colspan: 4, detail: error.message, onRetry: () => this.fetchTokenStats() });
            if (cacheBody) this.handleListLoadFailure(cacheBody, 'error', { colspan: 6, detail: error.message, onRetry: () => this.fetchTokenStats() });
        }
};

    /**
     * 将 Token 统计数据渲染到页面上。
     *
     * @param {Object} data - 后端返回的统计数据
     */
GLaDOSConsole.prototype.renderTokenStats = function (data) {
        const payload = data || {};
        // 渲染总量汇总：缺字段用“—”，不把未知写成 0
        document.getElementById('tokenTotalPrompt').textContent =
            this.formatTokenValue(payload.totalPromptTokens);
        document.getElementById('tokenTotalCompletion').textContent =
            this.formatTokenValue(payload.totalCompletionTokens);

        // 渲染按模型分组表格
        const byModelBody = document.getElementById('tokenByModelBody');
        const byModel = payload.byModel || [];
        const media = payload.media || [];
        const tip = message => `<span class="help-tip" title="${this.escapeHtml(message)}">i</span>`;
        const cacheTip = '部分请求未返回缓存用量，当前数值仅包含已知部分。';
        const costCacheTip = '部分请求的缓存用量未知，费用按普通输入单价估算。';
        const costUsageTip = '部分请求的用量未知，当前费用仅根据已知用量估算。';
        if (byModel.length === 0 && media.length === 0) {
            this.markListDataLoaded(byModelBody);
            this.renderTableState(byModelBody, 'empty', 8, { emptyTitle: '暂无模型用量', emptyDetail: '选定时间范围内没有可显示的调用记录。' });
        } else {
            byModelBody.innerHTML = byModel.map(row => `
                <tr>
                    <td>文本</td>
                    <td><strong>${this.escapeHtml(row.provider || '-')}</strong></td>
                    <td>${this.escapeHtml(row.model || '-')}</td>
                    <td>${this.formatTokenValue(row.promptTokens)}</td>
                    <td>${row.cachedTokens == null ? '—' : this.formatTokenValue(row.cachedTokens) + (row.unknownCacheCalls || row.unknownUsageCalls ? tip(cacheTip) : '')}</td>
                    <td>${this.formatTokenValue(row.completionTokens)}</td>
                    <td>${this.formatTokenValue(row.callCount, true)}</td>
                    <td>${row.estimatedCost == null || !Number.isFinite(Number(row.estimatedCost)) ? (row.costStatus === 'ambiguous' ? '价格冲突' : '无法估算') : (Number(row.estimatedCost) > 0 && Number(row.estimatedCost) < 0.000001 ? '&lt; ¥0.000001' : '¥' + Number(row.estimatedCost).toFixed(6).replace(/\.?0+$/, '')) + (row.costStatus === 'cache_incomplete' ? tip(costCacheTip) : row.costStatus === 'usage_incomplete' ? tip(costUsageTip) : '')}</td>
                </tr>
            `).join('') + media.map(row => {
                const amount = Number(row.estimatedCost);
                const unknown = Number(row.unknownCostCalls) || 0;
                const cost = row.estimatedCost == null || !Number.isFinite(amount) || unknown >= Number(row.callCount)
                    ? '无法估算'
                    : (amount > 0 && amount < 0.000001 ? '&lt; ¥0.000001' : '¥' + amount.toFixed(6).replace(/\.?0+$/, '')) + (unknown ? tip('部分生成记录未配置单价，当前费用仅包含可估算的部分。') : '');
                return `<tr><td>${row.type === 'video' ? '视频' : '图片'}</td>
                    <td><strong>${this.escapeHtml(row.provider || '-')}</strong></td><td>${this.escapeHtml(row.model || '-')}</td>
                    <td>—</td><td>—</td><td>—</td><td>${this.formatTokenValue(row.callCount, true)}</td><td>${cost}</td></tr>`;
            }).join('');
            this.markListDataLoaded(byModelBody);
        }

        const cacheBody = document.getElementById('tokenCacheBody');
        if (cacheBody) {
            const rows = payload.cacheByRoute || [];
            if (!rows.length) {
                this.markListDataLoaded(cacheBody);
                this.renderTableState(cacheBody, 'empty', 6, { emptyTitle: '暂无缓存用量', emptyDetail: '选定时间范围内没有可显示的调用记录。' });
            } else {
                cacheBody.innerHTML = rows.map(row => `<tr>
                    <td>${this.escapeHtml(row.provider || '-')}</td><td>${this.escapeHtml(row.model || '-')}</td>
                    <td>${row.cacheHitRate == null || !Number.isFinite(Number(row.cacheHitRate)) ? '—' : (Number(row.cacheHitRate) * 100).toFixed(2) + '%'}</td>
                    <td>${this.formatTokenValue(row.cachedInputTokens)}</td><td>${this.formatTokenValue(row.cacheCreationInputTokens)}</td>
                    <td>${this.formatTokenValue(row.unknownCalls, true)}</td></tr>`).join('');
                this.markListDataLoaded(cacheBody);
            }
        }

        // 渲染按日期分组表格
        const byDateBody = document.getElementById('tokenByDateBody');
        const byDate = payload.byDate || [];
        if (byDate.length === 0) {
            this.markListDataLoaded(byDateBody);
            this.renderTableState(byDateBody, 'empty', 4, { emptyTitle: '暂无日期用量', emptyDetail: '选定时间范围内没有可显示的调用记录。' });
        } else {
            byDateBody.innerHTML = byDate.map(row => `
                <tr>
                    <td><strong>${this.escapeHtml(row.date || '-')}</strong></td>
                    <td>${this.formatTokenValue(row.promptTokens)}</td>
                    <td>${this.formatTokenValue(row.completionTokens)}</td>
                    <td>${this.formatTokenValue(row.callCount, true)}</td>
                </tr>
            `).join('');
            this.markListDataLoaded(byDateBody);
        }
};

/**
 * 汇总值格式化：缺失/非法值明确显示“—”，与真实的 0 区分。
 * @param {*} value 服务端返回值
 * @param {boolean} plainNumber 调用次数等非 Token 量，不加 K/M 缩写
 */
GLaDOSConsole.prototype.formatTokenValue = function (value, plainNumber) {
        if (value === null || value === undefined || value === '') return '—';
        const count = Number(value);
        if (!Number.isFinite(count)) return '—';
        return plainNumber ? String(count) : this.formatTokenCount(count);
};

    /**
     * 将 token 数量格式化为易读形式（如 19700 → 19.7K）。
     *
     * @param {number} count - token 数量
     * @returns {string} 格式化后的字符串
     */
GLaDOSConsole.prototype.formatTokenCount = function (count) {
        if (count === null || count === undefined || count === '') return '—';
        if (!Number.isFinite(Number(count))) return '—';
        count = Number(count);
        if (count >= 1_000_000) {
            return (count / 1_000_000).toFixed(1).replace(/\.0$/, '') + 'M';
        }
        if (count >= 1_000) {
            return (count / 1_000).toFixed(1).replace(/\.0$/, '') + 'K';
        }
        return String(count);
};
