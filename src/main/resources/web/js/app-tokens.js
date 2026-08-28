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

        try {
            const response = await this.authFetch(
                `/api/token-stats?startDate=${startDate}&endDate=${endDate}`
            );
            if (!response.ok) {
                GLaDOSLogger.error('Failed to fetch token stats:', response.status);
                return;
            }
            const data = await response.json();
            this.renderTokenStats(data);
        } catch (error) {
            GLaDOSLogger.error('Token stats fetch error:', error);
        }
};

    /**
     * 将 Token 统计数据渲染到页面上。
     *
     * @param {Object} data - 后端返回的统计数据
     */
GLaDOSConsole.prototype.renderTokenStats = function (data) {
        // 渲染总量汇总
        document.getElementById('tokenTotalPrompt').textContent =
            this.formatTokenCount(data.totalPromptTokens || 0);
        document.getElementById('tokenTotalCompletion').textContent =
            this.formatTokenCount(data.totalCompletionTokens || 0);

        // 渲染按模型分组表格
        const byModelBody = document.getElementById('tokenByModelBody');
        const byModel = data.byModel || [];
        if (byModel.length === 0) {
            byModelBody.innerHTML = '<tr><td colspan="5" class="empty-state">暂无数据</td></tr>';
        } else {
            byModelBody.innerHTML = byModel.map(row => `
                <tr>
                    <td><strong>${this.escapeHtml(row.provider)}</strong></td>
                    <td>${this.escapeHtml(row.model)}</td>
                    <td>${this.formatTokenCount(row.promptTokens)}</td>
                    <td>${this.formatTokenCount(row.completionTokens)}</td>
                    <td>${row.callCount}</td>
                </tr>
            `).join('');
        }

        // 渲染按日期分组表格
        const byDateBody = document.getElementById('tokenByDateBody');
        const byDate = data.byDate || [];
        if (byDate.length === 0) {
            byDateBody.innerHTML = '<tr><td colspan="4" class="empty-state">暂无数据</td></tr>';
        } else {
            byDateBody.innerHTML = byDate.map(row => `
                <tr>
                    <td><strong>${this.escapeHtml(row.date)}</strong></td>
                    <td>${this.formatTokenCount(row.promptTokens)}</td>
                    <td>${this.formatTokenCount(row.completionTokens)}</td>
                    <td>${row.callCount}</td>
                </tr>
            `).join('');
        }
};

    /**
     * 将 token 数量格式化为易读形式（如 19700 → 19.7K）。
     *
     * @param {number} count - token 数量
     * @returns {string} 格式化后的字符串
     */
GLaDOSConsole.prototype.formatTokenCount = function (count) {
        if (count >= 1_000_000) {
            return (count / 1_000_000).toFixed(1).replace(/\.0$/, '') + 'M';
        }
        if (count >= 1_000) {
            return (count / 1_000).toFixed(1).replace(/\.0$/, '') + 'K';
        }
        return String(count);
};
