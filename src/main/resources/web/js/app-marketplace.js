// GLaDOS Web Console - Marketplace Module

    /**
     * 加载 Skill Marketplace 页面
     */
GLaDOSConsole.prototype.loadSkillMarketplace = async function () {
        // 加载市场配置
        await this.loadMarketplaceConfig();
        
        // 绑定事件
        this.bindSkillMarketplaceEvents();
        
        // 加载技能列表（使用 mock 数据）
        await this.loadMarketplaceSkills();
};

    /**
     * 加载市场配置
     */
GLaDOSConsole.prototype.loadMarketplaceConfig = async function () {
        try {
            const response = await this.authFetch('/api/skill-marketplace/config');
            const config = await response.json();
            document.getElementById('marketplaceUrl').value = config.url || '';
        } catch (error) {
            console.error('Failed to load marketplace config:', error);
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
                searchTimeout = setTimeout(() => {
                    this.filterMarketplaceSkills();
                }, 300);
            };
            
            // 保持搜索框展开当输入框有焦点时
            searchInput.onfocus = () => {
                const searchBox = document.getElementById('marketplaceSearchBox');
                if (searchBox) {
                    searchBox.classList.add('active');
                }
            };
            
            searchInput.onblur = () => {
                const searchBox = document.getElementById('marketplaceSearchBox');
                if (searchBox && !searchInput.value) {
                    searchBox.classList.remove('active');
                }
            };
        }

        // 分页按钮
        const prevBtn = document.getElementById('prevMarketPage');
        const nextBtn = document.getElementById('nextMarketPage');
        if (prevBtn) prevBtn.onclick = () => this.prevMarketPage();
        if (nextBtn) nextBtn.onclick = () => this.nextMarketPage();
};

    /**
     * 从注册表数据中提取技能数组
     * @param {any} registryData - 从市场URL获取的JSON数据
     * @returns {Array|null} 技能数组，如果无法提取则返回null
     */
GLaDOSConsole.prototype.extractSkillsFromRegistry = function (registryData) {
        // 情况1: 数据本身就是数组
        if (Array.isArray(registryData)) {
            console.log(`Registry data is a direct array with ${registryData.length} skills`);
            return registryData;
        }
        
        // 情况2: 数据是对象，包含skills字段且是数组
        if (registryData && typeof registryData === 'object' && registryData.skills && Array.isArray(registryData.skills)) {
            console.log(`Fetched ${registryData.skills.length} skills from registry.skills`);
            return registryData.skills;
        }
        
        // 情况3: 数据是对象，但没有skills字段或不是数组
        console.warn('Registry data does not contain a valid skills array');
        console.warn('Data type:', typeof registryData);
        if (registryData && typeof registryData === 'object') {
            console.warn('Available keys:', Object.keys(registryData));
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

        try {
            // 1. 保存配置到后端
            await this.authFetch('/api/skill-marketplace/config', {
                method: 'POST',
                headers: { 'Content-Type': 'application/json' },
                body: JSON.stringify({ url })
            });
            
            // 2. 从 registry 接口同步数据（支持本地路径和完整URL）
            console.log('Syncing from marketplace URL:', url);
            let syncSuccess = false;
            try {
                let registryResponse;
                
                // 如果是本地路径（以/开头），使用 authFetch
                if (url.startsWith('/')) {
                    registryResponse = await this.authFetch(url);
                } else {
                    // 如果是完整URL，直接fetch（跨域需要CORS支持）
                    registryResponse = await fetch(url);
                }
                
                console.log('Registry response status:', registryResponse.status);
                const registryData = await registryResponse.json();
                console.log('Registry data keys:', Object.keys(registryData));
                console.log('Registry data:', registryData);
                
                // 从注册表数据中提取技能数组（支持两种格式）
                const skillsArray = this.extractSkillsFromRegistry(registryData);
                
                if (skillsArray) {
                    console.log(`Extracted ${skillsArray.length} skills from registry`);
                    
                    // 3. 将注册表数据发送到后端进行同步
                    const syncResponse = await this.authFetch('/api/skill-marketplace/sync', {
                        method: 'POST',
                        headers: { 'Content-Type': 'application/json' },
                        body: JSON.stringify({ skills: skillsArray })
                    });
                    
                    const syncResult = await syncResponse.json();
                    console.log('Skills synced to backend:', syncResult.syncedCount, 'skills');
                    syncSuccess = true;
                }
            } catch (syncError) {
                console.error('Failed to sync from registry:', syncError);
                console.error('Error details:', syncError.message, syncError.stack);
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
            console.error('Failed to save marketplace config:', error);
            this.showToast('保存失败：' + error.message, 'error');
        }
};

    /**
     * 刷新技能市场列表
     */
GLaDOSConsole.prototype.refreshMarketplaceSkills = async function () {
        const url = document.getElementById('marketplaceUrl').value.trim();
        if (!url) {
            this.showToast('请先配置市场 URL', 'warning');
            return;
        }

        try {
            // 显示加载状态
            const refreshBtn = document.getElementById('refreshMarketplaceBtn');
            const originalText = refreshBtn.textContent;
            refreshBtn.textContent = '刷新中...';
            refreshBtn.disabled = true;

            // 1. 从 registry 接口同步数据（支持本地路径和完整URL）
            console.log('Refreshing skills from marketplace URL:', url);
            let syncSuccess = false;
            try {
                let registryResponse;
                
                // 如果是本地路径（以/开头），使用 authFetch
                if (url.startsWith('/')) {
                    registryResponse = await this.authFetch(url);
                } else {
                    // 如果是完整URL，直接fetch（跨域需要CORS支持）
                    registryResponse = await fetch(url);
                }
                
                console.log('Registry response status:', registryResponse.status);
                const registryData = await registryResponse.json();
                console.log('Registry data keys:', Object.keys(registryData));
                console.log('Registry data:', registryData);
                
                // 从注册表数据中提取技能数组（支持两种格式）
                const skillsArray = this.extractSkillsFromRegistry(registryData);
                
                if (skillsArray) {
                    console.log(`Extracted ${skillsArray.length} skills from registry`);
                    
                    // 2. 将注册表数据发送到后端进行同步
                    const syncResponse = await this.authFetch('/api/skill-marketplace/sync', {
                        method: 'POST',
                        headers: { 'Content-Type': 'application/json' },
                        body: JSON.stringify({ skills: skillsArray })
                    });
                    
                    const syncResult = await syncResponse.json();
                    console.log('Skills synced to backend:', syncResult.syncedCount, 'skills');
                    syncSuccess = true;
                }
            } catch (syncError) {
                console.error('Failed to sync from registry:', syncError);
                console.error('Error details:', syncError.message, syncError.stack);
            }
            
            // 3. 重新加载技能列表
            await this.loadMarketplaceSkills();
            
            if (syncSuccess) {
                this.showToast('技能列表已刷新！', 'success');
            } else {
                this.showToast('刷新失败：无法从市场URL获取技能数据。', 'warning');
            }
            
        } catch (error) {
            console.error('Failed to refresh marketplace skills:', error);
            this.showToast('刷新失败：' + error.message, 'error');
        } finally {
            // 恢复按钮状态
            const refreshBtn = document.getElementById('refreshMarketplaceBtn');
            refreshBtn.textContent = '刷新';
            refreshBtn.disabled = false;
        }
};

    /**
     * 加载技能市场列表（从 API 获取真实数据）
     */
GLaDOSConsole.prototype.loadMarketplaceSkills = async function () {
        try {
            // 从 API 获取技能列表
            const response = await this.authFetch('/api/skill-marketplace/skills');
            const skills = await response.json();
            
            // 直接使用后端返回的数据（已包含安装状态和版本对比）
            this.marketplaceSkills = skills.map(skill => ({
                name: skill.name,
                version: skill.version,
                description: skill.description || '',
                author: skill.author || '',
                uploadTime: skill.uploadTime || '',
                updateTime: skill.updateTime || '',
                downloadUrl: skill.downloadUrl || '',
                tags: skill.tags || [],
                localVersion: skill.localVersion || '',
                status: skill.status || 'not_installed'  // not_installed / installed / updatable
            }));
            
            // 初始化分页
            this.marketplaceCurrentPage = 1;
            this.marketplacePageSize = 10;
            this.marketplaceFilteredSkills = [...this.marketplaceSkills];
            
            // 绑定 pageSize 选择器
            const pageSizeSelect = document.getElementById('marketplacePageSize');
            if (pageSizeSelect) {
                pageSizeSelect.value = this.marketplacePageSize;
                pageSizeSelect.addEventListener('change', (e) => {
                    this.marketplacePageSize = parseInt(e.target.value);
                    this.marketplaceCurrentPage = 1;
                    this.renderMarketplaceSkills();
                });
            }
            
            // 绑定搜索输入框事件
            const searchInput = document.getElementById('skillSearchInput');
            if (searchInput) {
                searchInput.addEventListener('input', () => {
                    this.filterMarketplaceSkills();
                    // 显示/隐藏清空按钮（根据输入框是否有内容）
                    const clearBtn = document.getElementById('skillSearchClearBtn');
                    if (clearBtn) {
                        clearBtn.style.display = searchInput.value.length > 0 ? 'flex' : 'none';
                    }
                });
                
                // 绑定回车键搜索
                searchInput.addEventListener('keydown', (e) => {
                    if (e.key === 'Enter') {
                        e.preventDefault();
                        this.showToast(`搜索：${searchInput.value}`, 'info', 1500);
                    }
                });
            }
            
            // 绑定清空按钮事件
            const clearBtn = document.getElementById('skillSearchClearBtn');
            if (clearBtn) {
                clearBtn.addEventListener('click', () => {
                    this.clearMarketplaceSearch();
                });
            }
            
            // 绑定搜索切换按钮
            const searchToggle = document.getElementById('marketplaceSearchToggle');
            if (searchToggle) {
                searchToggle.addEventListener('click', () => {
                    const searchBox = document.getElementById('marketplaceSearchBox');
                    if (searchBox) {
                        searchBox.classList.toggle('expanded');
                    }
                    // 聚焦到搜索输入框
                    setTimeout(() => {
                        if (searchInput) {
                            searchInput.focus();
                        }
                    }, 100);
                });
            }
            
            // 渲染
            this.renderMarketplaceSkills();
        } catch (error) {
            console.error('Failed to load marketplace skills:', error);
            document.getElementById('skillMarketGrid').innerHTML = 
                '<p class="empty-state">加载失败：' + error.message + '</p>';
        }
};

    /**
     * 过滤技能列表
     */
GLaDOSConsole.prototype.filterMarketplaceSkills = function () {
        const searchTerm = document.getElementById('skillSearchInput').value.toLowerCase().trim();
        
        if (!searchTerm) {
            this.marketplaceFilteredSkills = [...this.marketplaceSkills];
        } else {
            this.marketplaceFilteredSkills = this.marketplaceSkills.filter(skill => {
                return skill.name.toLowerCase().includes(searchTerm) ||
                       skill.description.toLowerCase().includes(searchTerm) ||
                       (skill.tags && skill.tags.some(tag => tag.toLowerCase().includes(searchTerm)));
            });
        }
        
        // 重置到第一页
        this.marketplaceCurrentPage = 1;
        this.renderMarketplaceSkills();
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
                grid.innerHTML = '<p class="empty-state">暂无可用技能<br><small>请在上方配置市场 URL 并保存</small></p>';
            } else {
                grid.innerHTML = '<p class="empty-state">没有找到匹配的技能</p>';
            }
            return;
        }
        
        // 渲染技能卡片
        grid.innerHTML = pageSkills.map(skill => {
            let buttonHtml;
            if (skill.status === 'not_installed') {
                buttonHtml = `<button class="btn-install" onclick="app.installSkill('${skill.name}', '${skill.downloadUrl}')">安装</button>`;
            } else if (skill.status === 'updatable') {
                buttonHtml = `<button class="btn-update" onclick="app.updateSkill('${skill.name}', '${skill.downloadUrl}')">更新</button>`;
            } else {
                buttonHtml = `<button class="btn-installed" disabled>已安装</button>`;
            }
            
            const tagsHtml = skill.tags ? skill.tags.map(tag => 
                `<span class="skill-tag">${this.escapeHtml(tag)}</span>`
            ).join('') : '';
            
            return `
                <div class="card skill-card">
                    <div class="skill-card-header">
                        <span class="skill-name">${this.escapeHtml(skill.name)}</span>
                        <span class="skill-version">v${skill.version}</span>
                    </div>
                    <div class="skill-description">${this.escapeHtml(skill.description)}</div>
                    <div class="skill-tags">${tagsHtml}</div>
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
     * 安装技能
     */
GLaDOSConsole.prototype.installSkill = async function (skillName, downloadUrl) {
        if (!confirm(`确定要安装技能 "${skillName}" 吗？`)) {
            return;
        }
        
        try {
            const response = await this.authFetch(`/api/skill-marketplace/install/${encodeURIComponent(skillName)}`, {
                method: 'POST',
                headers: { 'Content-Type': 'application/json' },
                body: JSON.stringify({ downloadUrl })
            });
            
            const result = await response.json();
            
            if (response.ok) {
                this.showToast(result.message || '安装成功！', 'success');
                // 刷新市场列表
                await this.loadMarketplaceSkills();
                // 刷新技能菜单数据（确保切换页面时显示最新数据）
                await this.loadSkills();
                console.log('Skill installed successfully, skills list refreshed');
            } else {
                this.showToast('安装失败：' + (result.error || '未知错误'), 'error');
            }
        } catch (error) {
            console.error('Failed to install skill:', error);
            this.showToast('安装失败：' + error.message, 'error');
        }
};

    /**
     * 更新技能
     */
GLaDOSConsole.prototype.updateSkill = async function (skillName, downloadUrl) {
        if (!confirm(`确定要更新技能 "${skillName}" 吗？`)) {
            return;
        }
        
        try {
            const response = await this.authFetch(`/api/skill-marketplace/install/${encodeURIComponent(skillName)}`, {
                method: 'POST',
                headers: { 'Content-Type': 'application/json' },
                body: JSON.stringify({ downloadUrl })
            });
            
            const result = await response.json();
            
            if (response.ok) {
                this.showToast(result.message || '更新成功！', 'success');
                // 刷新市场列表
                await this.loadMarketplaceSkills();
                // 刷新技能菜单数据（确保切换页面时显示最新数据）
                await this.loadSkills();
                console.log('Skill updated successfully, skills list refreshed');
            } else {
                this.showToast('更新失败：' + (result.error || '未知错误'), 'error');
            }
        } catch (error) {
            console.error('Failed to update skill:', error);
            this.showToast('更新失败：' + error.message, 'error');
        }
};

