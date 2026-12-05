// GLaDOS Web Console - Marketplace Module

    /**
     * 加载 Skill Marketplace 页面
     */
GLaDOSConsole.prototype.loadSkillMarketplace = async function () {
        this.marketplacePendingActions = this.marketplacePendingActions || new Set();
        // 加载市场配置
        await this.loadMarketplaceConfig();

        // 绑定事件
        this.bindSkillMarketplaceEvents();

        // 页面切换会重新插入 partial，但 app 实例仍然存在。默认首屏有过
        // 一次成功结果时，直接恢复内存缓存，避免每次切回来都重新请求 ClawHub。
        if (this.restoreMarketplaceFirstScreen()) return;

        // 加载技能列表（使用 mock 数据）
        await this.loadMarketplaceSkills();
};

GLaDOSConsole.prototype.restoreMarketplaceFirstScreen = function () {
        const cache = this.marketplaceFirstScreenCache;
        const searchInput = document.getElementById('skillSearchInput');
        const grid = document.getElementById('skillMarketGrid');
        if (!cache || cache.source !== this.marketplaceSource || (searchInput && searchInput.value.trim()) || !grid) {
            return false;
        }

        this.marketplaceSkills = cache.skills.map(skill => ({
            ...skill,
            tags: Array.isArray(skill.tags) ? [...skill.tags] : []
        }));
        this.marketplaceCurrentPage = 1;
        this.marketplacePageSize = this.marketplacePageSize || 10;
        this.marketplaceFilteredSkills = [...this.marketplaceSkills];
        this.renderMarketplaceSkills();
        this.markListDataLoaded(grid);
        this.setMarketplaceLoading(false);
        return true;
};

GLaDOSConsole.prototype.setMarketplaceLoading = function (loading, message, options = {}) {
        const status = document.getElementById('marketplaceLoadingStatus');
        const text = document.getElementById('marketplaceLoadingText');
        const grid = document.getElementById('skillMarketGrid');
        const contentArea = document.querySelector('.marketplace-content-area');
        if (text && message) text.textContent = message;
        // options.overlay === false：已有数据时只标记 busy，不再整块遮罩挡住已加载内容
        const showOverlay = options.overlay !== false;
        if (status) status.hidden = !loading || !showOverlay;
        if (contentArea) contentArea.setAttribute('aria-busy', loading ? 'true' : 'false');
        if (grid) {
            grid.setAttribute('aria-busy', loading ? 'true' : 'false');
            grid.classList.toggle('is-loading', loading);
        }
};

GLaDOSConsole.prototype.setMarketplaceButtonLoading = function (button, loading, loadingText) {
        if (!button) return;
        if (loading) {
            button.dataset.marketplaceOriginalHtml = button.innerHTML;
            button.disabled = true;
            button.classList.add('is-loading');
            button.innerHTML = `<span class="marketplace-action-spinner" aria-hidden="true"></span>${loadingText}`;
        } else {
            button.disabled = false;
            button.classList.remove('is-loading');
            if (button.dataset.marketplaceOriginalHtml) {
                button.innerHTML = button.dataset.marketplaceOriginalHtml;
                delete button.dataset.marketplaceOriginalHtml;
            }
        }
};

    /**
     * 加载市场配置
     */
GLaDOSConsole.prototype.loadMarketplaceConfig = async function () {
        try {
            // ARC-02：市场配置按页面 key 串行化，重复进入时旧响应作废。
            const response = await this.guardedRequest('marketplace:config',
                '/api/skill-marketplace/config', { timeoutMs: 15000 });
            if (!response) return;
            const config = await response.json();
            this.marketplaceSource = config.source === 'clawhub' ? 'clawhub' : 'custom';
            this.applyMarketplaceMode(this.marketplaceSource);
        } catch (error) {
            this.marketplaceSource = 'custom';
            GLaDOSLogger.warn('Failed to load marketplace source:', error);
        }
};

    /**
     * 绑定 Skill Marketplace 事件
     */
GLaDOSConsole.prototype.bindSkillMarketplaceEvents = function () {
        // 保存市场 URL
        const saveBtn = document.getElementById('saveMarketplaceUrlBtn');
        if (saveBtn) {
            saveBtn.onclick = () => this.saveMarketplaceConfig();
        }

        // 刷新技能列表
        const refreshBtn = document.getElementById('refreshMarketplaceBtn');
        if (refreshBtn) {
            refreshBtn.onclick = () => this.refreshMarketplaceSkills();
        }

        // 搜索框 - 按Enter键搜索
        const searchInput = document.getElementById('skillSearchInput');
        if (searchInput) {
            searchInput.onkeydown = (e) => {
                if (e.key === 'Enter') {
                    e.preventDefault();
                    this.filterMarketplaceSkills();
                }
            };

            // 输入时实时搜索（防抖）
            let searchTimeout;
            searchInput.oninput = () => {
                clearTimeout(searchTimeout);
                const clearBtn = document.getElementById('skillSearchClearBtn');
                if (clearBtn) clearBtn.style.display = searchInput.value ? 'flex' : 'none';
                searchTimeout = setTimeout(() => {
                    this.filterMarketplaceSkills();
                }, 300);
            };
        }

        // 分页按钮
        const prevBtn = document.getElementById('prevMarketPage');
        const nextBtn = document.getElementById('nextMarketPage');
        if (prevBtn) prevBtn.onclick = () => this.prevMarketPage();
        if (nextBtn) nextBtn.onclick = () => this.nextMarketPage();

        const pageSizeSelect = document.getElementById('marketplacePageSize');
        if (pageSizeSelect) {
            pageSizeSelect.value = this.marketplacePageSize || 10;
            pageSizeSelect.onchange = (e) => {
                this.marketplacePageSize = parseInt(e.target.value, 10);
                this.marketplaceCurrentPage = 1;
                this.renderMarketplaceSkills();
            };
        }

        const clearBtn = document.getElementById('skillSearchClearBtn');
        if (clearBtn) clearBtn.onclick = () => this.clearMarketplaceSearch();

        const searchToggle = document.getElementById('marketplaceSearchToggle');
        if (searchToggle) {
            searchToggle.onclick = () => {
                // 搜索框常驻可见，图标按钮只负责聚焦输入框。
                if (searchInput) searchInput.focus();
            };
        }
};

    /**
     * 从注册表数据中提取技能数组
     * @param {any} registryData - 从市场URL获取的JSON数据
     * @returns {Array|null} 技能数组，如果无法提取则返回null
     */
GLaDOSConsole.prototype.extractSkillsFromRegistry = function (registryData) {
        // 情况1: 数据本身就是数组
        if (Array.isArray(registryData)) {
            GLaDOSLogger.debug(`Registry data is a direct array with ${registryData.length} skills`);
            return registryData;
        }

        // 情况2: 数据是对象，包含skills字段且是数组
        if (registryData && typeof registryData === 'object' && registryData.skills && Array.isArray(registryData.skills)) {
            GLaDOSLogger.debug(`Fetched ${registryData.skills.length} skills from registry.skills`);
            return registryData.skills;
        }

        // 情况3: 数据是对象，但没有skills字段或不是数组
        GLaDOSLogger.warn('Registry data does not contain a valid skills array');
        GLaDOSLogger.warn('Data type:', typeof registryData);
        if (registryData && typeof registryData === 'object') {
            GLaDOSLogger.warn('Available keys:', Object.keys(registryData));
        }
        return null;
};

    /**
     * 保存市场配置
     */
GLaDOSConsole.prototype.saveMarketplaceConfig = async function () {
        const url = document.getElementById('marketplaceUrl').value.trim();
        if (!url) {
            this.showToast('请输入市场 URL', 'warning');
            return;
        }

        const saveBtn = document.getElementById('saveMarketplaceUrlBtn');
        this.setMarketplaceButtonLoading(saveBtn, true, '保存中…');
        this.setMarketplaceLoading(true, '正在保存市场配置…');
        try {
            // 1. 保存配置到后端
            await this.authFetch('/api/skill-marketplace/config', {
                method: 'PUT',
                headers: { 'Content-Type': 'application/json' },
                body: JSON.stringify({ url })
            });

            // 2. 从 registry 接口同步数据（支持本地路径和完整URL）
            GLaDOSLogger.debug('Syncing from marketplace URL:', url);
            let syncSuccess = false;
            try {
                let registryResponse;

                // 如果是本地路径（以/开头），使用 authFetch
                if (url.startsWith('/')) {
                    registryResponse = await this.authFetch(url, { timeoutMs: 60000 });
                } else {
                    // 如果是完整URL，直接fetch（跨域需要CORS支持）；带超时避免挂起
                    registryResponse = await this.fetchWithTimeout(url, {}, 60000);
                }

                GLaDOSLogger.debug('Registry response status:', registryResponse.status);
                const registryData = await registryResponse.json();
                GLaDOSLogger.debug('Registry data keys:', Object.keys(registryData));
                GLaDOSLogger.debug('Registry data:', registryData);

                // 从注册表数据中提取技能数组（支持两种格式）
                const skillsArray = this.extractSkillsFromRegistry(registryData);

                if (skillsArray) {
                    GLaDOSLogger.debug(`Extracted ${skillsArray.length} skills from registry`);

                    // 3. 将注册表数据发送到后端进行同步
                    const syncResponse = await this.authFetch('/api/skill-marketplace/sync', {
                        method: 'POST',
                        headers: { 'Content-Type': 'application/json' },
                        body: JSON.stringify({ skills: skillsArray })
                    });

                    const syncResult = await syncResponse.json();
                    GLaDOSLogger.debug('Skills synced to backend:', syncResult.syncedCount, 'skills');
                    syncSuccess = true;
                }
            } catch (syncError) {
                GLaDOSLogger.error('Failed to sync from registry:', syncError);
                GLaDOSLogger.error('Error details:', syncError.message, syncError.stack);
                // 继续执行，不影响基本功能
            }

            // 4. 重新加载技能列表（无论同步是否成功）
            await this.loadMarketplaceSkills();

            if (syncSuccess) {
                this.showToast('配置保存成功！技能列表已更新。', 'success');
            } else {
                this.showToast('配置保存成功！但无法从市场URL获取技能数据。', 'warning');
            }

        } catch (error) {
            GLaDOSLogger.error('Failed to save marketplace config:', error);
            this.showToast('保存失败：' + error.message, 'error');
        } finally {
            this.setMarketplaceButtonLoading(saveBtn, false);
            this.setMarketplaceLoading(false);
        }
};

    /**
     * 刷新技能市场列表
     */
GLaDOSConsole.prototype.refreshMarketplaceSkills = async function () {
        const refreshBtn = document.getElementById('refreshMarketplaceBtn');
        this.setMarketplaceButtonLoading(refreshBtn, true, '刷新中…');
        // 市场来源与 URL 现已统一在“设置 → 技能市场”中配置，页面上的 URL
        // 输入框（#marketplaceUrl）已移除。这里每次刷新都重新读取配置接口，
        // 获取最新的来源与 URL，避免读取已被移除的 DOM 元素。
        let url = '';
        try {
            const cfgResponse = await this.authFetch('/api/skill-marketplace/config');
            const cfg = await cfgResponse.json();
            this.marketplaceSource = cfg.source === 'clawhub' ? 'clawhub' : 'custom';
            url = (cfg.url || '').trim();
        } catch (cfgError) {
            GLaDOSLogger.warn('Failed to reload marketplace config:', cfgError);
        }
        if (this.marketplaceSource === 'clawhub') {
            try {
                await this.loadMarketplaceSkills(null, '正在刷新 ClawHub 技能…');
                this.showToast('ClawHub 技能列表已刷新', 'success');
            } catch (error) {
                this.showToast('刷新失败：' + error.message, 'error');
            } finally {
                this.setMarketplaceButtonLoading(refreshBtn, false);
            }
            return;
        }
        if (!url) {
            this.setMarketplaceButtonLoading(refreshBtn, false);
            this.showToast('请先在「设置 → 技能市场」中配置市场 URL', 'warning');
            return;
        }

        try {
            this.setMarketplaceLoading(true, '正在从市场同步技能…');

            // 1. 从 registry 接口同步数据（支持本地路径和完整URL）
            GLaDOSLogger.debug('Refreshing skills from marketplace URL:', url);
            let syncSuccess = false;
            try {
                if (url.startsWith('/')) {
                    // 本地路径：同源请求，浏览器 CSP 允许，直接拉取 registry 并同步
                    const registryResponse = await this.authFetch(url);
                    GLaDOSLogger.debug('Registry response status:', registryResponse.status);
                    const registryData = await registryResponse.json();
                    GLaDOSLogger.debug('Registry data keys:', Object.keys(registryData));
                    GLaDOSLogger.debug('Registry data:', registryData);

                    // 从注册表数据中提取技能数组（支持两种格式）
                    const skillsArray = this.extractSkillsFromRegistry(registryData);

                    if (skillsArray) {
                        GLaDOSLogger.debug(`Extracted ${skillsArray.length} skills from registry`);

                        // 将注册表数据发送到后端进行同步
                        const syncResponse = await this.authFetch('/api/skill-marketplace/sync', {
                            method: 'POST',
                            headers: { 'Content-Type': 'application/json' },
                            body: JSON.stringify({ skills: skillsArray })
                        });

                        const syncResult = await syncResponse.json();
                        GLaDOSLogger.debug('Skills synced to backend:', syncResult.syncedCount, 'skills');
                        syncSuccess = true;
                    }
                } else {
                    // 远程 URL：浏览器 CSP (connect-src 'self') 禁止跨域请求，
                    // 交由后端（POST /api/skill-marketplace/refresh）拉取并同步
                    const syncResponse = await this.authFetch('/api/skill-marketplace/refresh', { method: 'POST' });
                    const syncResult = await syncResponse.json();
                    if (!syncResponse.ok) {
                        throw new Error(syncResult.error || '同步失败');
                    }
                    GLaDOSLogger.debug('Skills refreshed from marketplace:', syncResult.syncedCount, 'skills');
                    syncSuccess = true;
                }
            } catch (syncError) {
                GLaDOSLogger.error('Failed to sync from registry:', syncError);
                GLaDOSLogger.error('Error details:', syncError.message, syncError.stack);
            }

            // 3. 重新加载技能列表
            await this.loadMarketplaceSkills();

            if (syncSuccess) {
                this.showToast('技能列表已刷新！', 'success');
            } else {
                this.showToast('刷新失败：无法从市场URL获取技能数据。', 'warning');
            }

        } catch (error) {
            GLaDOSLogger.error('Failed to refresh marketplace skills:', error);
            this.showToast('刷新失败：' + error.message, 'error');
        } finally {
            this.setMarketplaceButtonLoading(refreshBtn, false);
            this.setMarketplaceLoading(false);
        }
};

    /**
     * 加载技能市场列表（从 API 获取真实数据）
     */
GLaDOSConsole.prototype.loadMarketplaceSkills = async function (remoteQuery = null, loadingText = '正在加载技能市场…') {
        const grid = document.getElementById('skillMarketGrid');
        const hasData = grid ? grid.dataset.dataLoaded === 'true' : false;
        // 已有数据时保留旧列表，只标 busy，不整块遮罩挡住已加载内容。
        this.setMarketplaceLoading(true, loadingText, { overlay: !hasData });
        try {
            // 从 API 获取技能列表
            let endpoint = '/api/skill-marketplace/skills';
            if (this.marketplaceSource === 'clawhub') {
                const query = remoteQuery === null
                    ? (document.getElementById('skillSearchInput')?.value || '').trim()
                    : remoteQuery.trim();
                if (query) endpoint += '?q=' + encodeURIComponent(query);
            }
            // 搜索/切换来源会连续发起请求：按页面 key 串行化，只有最新一次的结果
            // 能落地，慢响应不会覆盖用户刚输入的关键词结果。
            const response = await this.guardedRequest('marketplace:skills', endpoint, { timeoutMs: 60000 });
            if (!response) return;
            if (!response.ok) {
                const state = this.getHttpState(response);
                const message = await this.getResponseErrorMessage(response, `市场请求失败（${response.status}）`);
                this.handleListLoadFailure(document.getElementById('skillMarketGrid'), state, {
                    detail: message,
                    onRetry: () => this.loadMarketplaceSkills(remoteQuery, loadingText)
                });
                throw new Error(message);
            }
            const skills = await response.json();
            if (!Array.isArray(skills)) throw new Error('市场返回的数据格式无效');

            // 直接使用后端返回的数据（已包含安装状态和版本对比）。
            // 市场接口偶尔会返回重复结果；安装状态按 id 维护，因此必须
            // 先去重，否则同一个 pending id 会让多张卡片同时显示进度条。
            const seenSkillKeys = new Set();
            const normalizedSkills = skills.map(skill => ({
                id: skill.id || skill.name,
                name: skill.name || skill.id,
                version: skill.version,
                description: skill.description || '',
                author: skill.author || '',
                uploadTime: skill.uploadTime || '',
                updateTime: skill.updateTime || '',
                downloadUrl: skill.downloadUrl || '',
                tags: skill.tags || [],
                localVersion: skill.localVersion || '',
                status: skill.status || 'not_installed',  // not_installed / installed / updatable
                source: skill.source || 'clawhub',
                external: !!skill.external               // 第三方托管（如 skills.sh），不提供打包下载
            })).filter(skill => {
                const key = this.getMarketplaceSkillKey(skill);
                if (!key || seenSkillKeys.has(key)) return false;
                seenSkillKeys.add(key);
                return true;
            });
            this.marketplaceSkills = normalizedSkills;

            const requestedQuery = remoteQuery === null
                ? (document.getElementById('skillSearchInput')?.value || '').trim()
                : remoteQuery.trim();
            if (remoteQuery === null && !requestedQuery) {
                this.marketplaceFirstScreenCache = normalizedSkills.length > 0 ? {
                    source: this.marketplaceSource,
                    skills: normalizedSkills.map(skill => ({
                        ...skill,
                        tags: Array.isArray(skill.tags) ? [...skill.tags] : []
                    }))
                } : null;
            }

            // 初始化分页
            this.marketplaceCurrentPage = 1;
            this.marketplacePageSize = this.marketplacePageSize || 10;
            this.marketplaceFilteredSkills = [...this.marketplaceSkills];

            // 渲染
            this.renderMarketplaceSkills();
            this.markListDataLoaded(document.getElementById('skillMarketGrid'));
            this.setMarketplaceLoading(false);
            return true;
        } catch (error) {
            GLaDOSLogger.error('Failed to load marketplace skills:', error);
            const grid = document.getElementById('skillMarketGrid');
            if (grid && !grid.querySelector('.data-state') && !grid.querySelector('.stale-notice')) {
                this.handleListLoadFailure(grid, 'error', { detail: error.message, onRetry: () => this.loadMarketplaceSkills(remoteQuery, loadingText) });
            }
            this.setMarketplaceLoading(false);
            throw error;
        }
};

    /**
     * 过滤技能列表
     */
GLaDOSConsole.prototype.filterMarketplaceSkills = async function () {
        const searchTerm = document.getElementById('skillSearchInput').value.toLowerCase().trim();

        if (this.marketplaceSource === 'clawhub') {
            try {
                await this.loadMarketplaceSkills(searchTerm, '正在搜索技能…');
            } catch (error) {
                GLaDOSLogger.error('ClawHub search failed:', error);
                this.showToast('ClawHub 搜索失败：' + error.message, 'error');
            }
            return;
        }

        this.setMarketplaceLoading(true, '正在筛选技能…');
        await new Promise(resolve => setTimeout(resolve, 0));
        try {
            if (!searchTerm) {
                this.marketplaceFilteredSkills = [...this.marketplaceSkills];
            } else {
                this.marketplaceFilteredSkills = this.marketplaceSkills.filter(skill => {
                    return (skill.name || '').toLowerCase().includes(searchTerm) ||
                           (skill.description || '').toLowerCase().includes(searchTerm) ||
                           (skill.tags && skill.tags.some(tag => String(tag).toLowerCase().includes(searchTerm)));
                });
            }

            // 重置到第一页
            this.marketplaceCurrentPage = 1;
            this.renderMarketplaceSkills();
        } finally {
            this.setMarketplaceLoading(false);
        }
};

    /**
     * 清空搜索框
     */
GLaDOSConsole.prototype.clearMarketplaceSearch = function () {
        const searchInput = document.getElementById('skillSearchInput');
        const clearBtn = document.getElementById('skillSearchClearBtn');

        if (searchInput) {
            searchInput.value = '';
            searchInput.focus();
        }

        if (clearBtn) {
            clearBtn.style.display = 'none';
        }

        // 重新过滤（显示所有技能）
        this.filterMarketplaceSkills();
};

    /**
     * 渲染技能列表
     */
GLaDOSConsole.prototype.renderMarketplaceSkills = function () {
        const grid = document.getElementById('skillMarketGrid');
        const totalSkills = this.marketplaceFilteredSkills.length;
        const totalPages = Math.ceil(totalSkills / this.marketplacePageSize);

        // 更新分页信息
        document.getElementById('totalMarketSkills').textContent = totalSkills;
        document.getElementById('currentMarketPage').textContent = this.marketplaceCurrentPage;
        document.getElementById('totalMarketPages').textContent = totalPages || 1;

        // 计算当前页的数据
        const startIndex = (this.marketplaceCurrentPage - 1) * this.marketplacePageSize;
        const endIndex = startIndex + this.marketplacePageSize;
        const pageSkills = this.marketplaceFilteredSkills.slice(startIndex, endIndex);

        if (pageSkills.length === 0) {
            // 区分是完全没有技能，还是搜索结果为空
            if (this.marketplaceSkills.length === 0) {
                this.renderDataState(grid, 'empty', { emptyTitle: '暂无可用技能', emptyDetail: '请在上方配置市场 URL 并保存。' });
            } else {
                this.renderDataState(grid, 'filtered', {
                    filteredDetail: '没有符合当前搜索条件的技能。',
                    onClearFilter: () => this.clearMarketplaceSearch()
                });
            }
            return;
        }

        // 渲染技能卡片
        grid.innerHTML = pageSkills.map(skill => {
            const skillKey = this.getMarketplaceSkillKey(skill);
            const isInstalling = this.marketplacePendingActions &&
                this.marketplacePendingActions.has(skillKey);
            let buttonHtml;
            if (isInstalling) {
                buttonHtml = `<button class="btn-install is-loading" disabled aria-busy="true"><span class="marketplace-action-spinner" aria-hidden="true"></span>${skill.status === 'updatable' ? '更新中…' : '安装中…'}</button>`;
            } else if (skill.external && skill.status === 'not_installed') {
                // 第三方托管条目（skills.sh 等）市场不提供打包下载，禁用安装。
                buttonHtml = `<button class="btn-install" disabled title="该技能由 ${this.escapeHtml(skill.source)} 托管，当前市场不提供打包下载，暂不支持安装">外部来源</button>`;
            } else if (skill.status === 'not_installed') {
                buttonHtml = `<button class="btn-install" ${this.actionAttributes('installSkill', [skillKey, skill.downloadUrl || ''])}>安装</button>`;
            } else if (skill.status === 'updatable') {
                buttonHtml = `<button class="btn-update" ${this.actionAttributes('updateSkill', [skillKey, skill.downloadUrl || ''])}>更新</button>`;
            } else {
                buttonHtml = `<button class="btn-installed" disabled>已安装</button>`;
            }

            const tagsHtml = skill.tags ? skill.tags.map(tag =>
                `<span class="skill-tag">${this.escapeHtml(tag)}</span>`
            ).join('') : '';

            const progressHtml = isInstalling ? `
                        <div class="skill-install-progress" role="status" aria-live="polite">
                            <div class="skill-install-progress-row"><span class="marketplace-spinner" aria-hidden="true"></span><span>正在下载并安装技能包…</span></div>
                            <div class="skill-progress-track" role="progressbar" aria-label="技能安装进度"><div class="skill-progress-fill"></div></div>
                        </div>` : '';

            return `
                <div class="card skill-card${isInstalling ? ' is-installing' : ''}" aria-busy="${isInstalling}">
                    <div class="skill-card-header">
                        <span class="skill-name">${this.escapeHtml(skill.name)}</span>
                        ${skill.external
                            ? `<span class="skill-version" title="第三方来源 ${this.escapeHtml(skill.source)}">外部来源</span>`
                            : `<span class="skill-version">v${skill.version}</span>`}
                    </div>
                    <div class="skill-description" style="white-space: pre-line;">${this.escapeHtml(skill.description)}</div>
                    <div class="skill-tags">${tagsHtml}</div>
                    ${progressHtml}
                    <div class="skill-card-footer">
                        <span class="skill-author">by ${this.escapeHtml(skill.author)}</span>
                        ${buttonHtml}
                    </div>
                </div>
            `;
        }).join('');

        // 更新分页按钮状态
        document.getElementById('prevMarketPage').disabled = this.marketplaceCurrentPage <= 1;
        document.getElementById('nextMarketPage').disabled = this.marketplaceCurrentPage >= totalPages;
};

    /**
     * 上一页
     */
GLaDOSConsole.prototype.prevMarketPage = function () {
        if (this.marketplaceCurrentPage > 1) {
            this.marketplaceCurrentPage--;
            this.renderMarketplaceSkills();
        }
};

    /**
     * 下一页
     */
GLaDOSConsole.prototype.nextMarketPage = function () {
        const totalPages = Math.ceil(this.marketplaceFilteredSkills.length / this.marketplacePageSize);
        if (this.marketplaceCurrentPage < totalPages) {
            this.marketplaceCurrentPage++;
            this.renderMarketplaceSkills();
        }
};

    /**
     * 安装/更新技能。后端会在一次请求中完成下载和解压，因此这里使用
     * 不定长进度条，并在卡片上持续显示“下载并安装中”，避免用户重复点击。
     */
GLaDOSConsole.prototype.runMarketplaceSkillAction = async function (skillName, downloadUrl, action) {
        const isUpdate = action === 'update';
        const actionText = isUpdate ? '更新' : '安装';
        if (!await this.customConfirm(`确定要${actionText}技能 "${skillName}" 吗？`, `${actionText}技能`, actionText, '取消')) return;

        const pendingKey = this.getMarketplaceSkillKey(skillName);
        this.marketplacePendingActions = this.marketplacePendingActions || new Set();
        if (!pendingKey || this.marketplacePendingActions.has(pendingKey)) return;
        this.marketplacePendingActions.add(pendingKey);
        this.renderMarketplaceSkills();

        try {
            const response = await this.authFetch(`/api/skill-marketplace/install/${encodeURIComponent(skillName)}`, {
                method: 'POST',
                headers: { 'Content-Type': 'application/json' },
                body: JSON.stringify({ downloadUrl })
            });
            const result = await response.json();

            if (!response.ok) {
                throw new Error(result.error || '未知错误');
            }

            this.showToast(result.message || `${actionText}成功！`, 'success');
            await this.loadMarketplaceSkills();
            await this.loadSkills();
            GLaDOSLogger.debug(`Skill ${action} succeeded, skills list refreshed`);
        } catch (error) {
            GLaDOSLogger.error(`Failed to ${action} skill:`, error);
            this.showToast(`${actionText}失败：` + error.message, 'error');
        } finally {
            this.marketplacePendingActions.delete(pendingKey);
            this.renderMarketplaceSkills();
        }
};

// 安装状态和市场条目统一使用这个稳定键，避免 id/name 在不同渲染路径中不一致。
GLaDOSConsole.prototype.getMarketplaceSkillKey = function (skill) {
        if (skill === null || skill === undefined) return '';
        const value = typeof skill === 'string' ? skill : (skill.id || skill.name || '');
        return String(value).trim();
};

GLaDOSConsole.prototype.installSkill = function (skillName, downloadUrl) {
        return this.runMarketplaceSkillAction(skillName, downloadUrl, 'install');
};

GLaDOSConsole.prototype.updateSkill = function (skillName, downloadUrl) {
        return this.runMarketplaceSkillAction(skillName, downloadUrl, 'update');
};
