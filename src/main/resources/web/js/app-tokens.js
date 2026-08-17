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

        // 绑定刷新按钮（避免重复绑定）
        const refreshBtn = document.getElementById('tokenRefreshBtn');
        refreshBtn.onclick = () => this.fetchTokenStats();

        await this.fetchTokenStats();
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
                console.error('Failed to fetch token stats:', response.status);
                return;
            }
            const data = await response.json();
            this.renderTokenStats(data);
        } catch (error) {
            console.error('Token stats fetch error:', error);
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

