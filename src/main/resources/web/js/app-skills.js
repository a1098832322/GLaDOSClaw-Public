// GLaDOS Web Console - Skills Module

GLaDOSConsole.prototype.loadSkills = async function (keepPage) {
        try {
            const response = await this.authFetch('/api/skills');
            const skills = await response.json();

            console.log('Loaded skills:', skills.length, 'skills');

            // 存储全量数据用于搜索过滤
            this.allSkills = skills;

            // 初始化分页状态
            if (!this.skillsPageState) {
                this.skillsPageState = {
                    currentPage: 1,
                    pageSize: 10,
                    totalItems: 0,
                    totalPages: 0
                };
            }

            this.renderSkills();
        } catch (error) {
            console.error('Failed to load skills:', error);
        }
};

GLaDOSConsole.prototype.filterSkills = function () {
    this.skillsPageState.currentPage = 1;
    this.renderSkills();
};

GLaDOSConsole.prototype.renderSkills = function () {
        var skills = this.allSkills || [];
        var searchTerm = (document.getElementById('skillsSearchInput')?.value || '').toLowerCase().trim();

        // 模糊搜索过滤
        if (searchTerm) {
            skills = skills.filter(function (s) {
                return (s.name || '').toLowerCase().includes(searchTerm)
                    || (s.description || '').toLowerCase().includes(searchTerm);
            });
        }

        this.skillsPageState.totalItems = skills.length;
        this.skillsPageState.totalPages = Math.ceil(skills.length / this.skillsPageState.pageSize) || 1;

        if (this.skillsPageState.currentPage > this.skillsPageState.totalPages) {
            this.skillsPageState.currentPage = this.skillsPageState.totalPages;
        }
        if (this.skillsPageState.currentPage < 1) {
            this.skillsPageState.currentPage = 1;
        }

        var startIndex = (this.skillsPageState.currentPage - 1) * this.skillsPageState.pageSize;
        var endIndex = startIndex + this.skillsPageState.pageSize;
        var pageSkills = skills.slice(startIndex, endIndex);

        var grid = document.getElementById('skillsGrid');
        if (pageSkills.length === 0) {
            grid.innerHTML = '<p class="empty-state">' + (searchTerm ? '未找到匹配的技能' : '未安装技能') + '</p>';
            this.updateSkillsPaginationUI();
            return;
        }

        var self = this;
        grid.innerHTML = pageSkills.map(function (s) {
                const skillEncodedName = encodeURIComponent(s.name);
                return `
                <div class="card">
                    <div class="card-header">
                        <span class="card-title">${s.name}</span>
                        <span class="badge badge-outline">${s.source}</span>
                    </div>
                    <div class="card-body">
                        <p>${s.description || '暂无描述'}</p>
                    </div>
                    <div class="card-footer">
                        <button class="btn btn-text" onclick="app.viewSkill('${skillEncodedName}')">查看</button>
                        ${s.source === 'workspace' ? `
                        <button class="btn btn-text" onclick="app.editSkill('${skillEncodedName}')">编辑</button>
                        <button class="btn btn-text btn-danger" onclick="app.deleteSkill('${skillEncodedName}')">删除</button>
                        ` : ''}
                    </div>
                </div>
            `;
            }).join('');
            
            // 更新分页 UI
            this.updateSkillsPaginationUI();
            
            // 绑定 pageSize 选择器
            const pageSizeSelect = document.getElementById('skillsPageSize');
            if (pageSizeSelect) {
                pageSizeSelect.value = this.skillsPageState.pageSize;
                pageSizeSelect.addEventListener('change', (e) => {
                    this.skillsPageState.pageSize = parseInt(e.target.value);
                    this.skillsPageState.currentPage = 1;
                    this.loadSkills();
                });
            }
            
            // 绑定分页按钮
            const prevBtn = document.getElementById('prevSkillsPage');
            const nextBtn = document.getElementById('nextSkillsPage');
            if (prevBtn) prevBtn.onclick = () => this.prevSkillsPage();
            if (nextBtn) nextBtn.onclick = () => this.nextSkillsPage();
};

    /**
     * 更新技能分页 UI
     */
GLaDOSConsole.prototype.updateSkillsPaginationUI = function () {
        const totalEl = document.getElementById('totalSkills');
        const currentEl = document.getElementById('currentSkillsPage');
        const totalPageEl = document.getElementById('totalSkillsPages');
        const prevBtn = document.getElementById('prevSkillsPage');
        const nextBtn = document.getElementById('nextSkillsPage');
        
        if (totalEl) totalEl.textContent = this.skillsPageState.totalItems;
        if (currentEl) currentEl.textContent = this.skillsPageState.currentPage;
        if (totalPageEl) totalPageEl.textContent = this.skillsPageState.totalPages;
        
        if (prevBtn) prevBtn.disabled = this.skillsPageState.currentPage <= 1;
        if (nextBtn) nextBtn.disabled = this.skillsPageState.currentPage >= this.skillsPageState.totalPages;
};

    /**
     * 上一页
     */
GLaDOSConsole.prototype.prevSkillsPage = function () {
        if (this.skillsPageState.currentPage > 1) {
            this.skillsPageState.currentPage--;
            this.loadSkills();
        }
};

    /**
     * 下一页
     */
GLaDOSConsole.prototype.nextSkillsPage = function () {
        if (this.skillsPageState.currentPage < this.skillsPageState.totalPages) {
            this.skillsPageState.currentPage++;
            this.loadSkills();
        }
};

GLaDOSConsole.prototype.viewSkill = async function (encodedSkillName) {
        const skillName = decodeURIComponent(encodedSkillName);
        try {
            const response = await this.authFetch(`/api/skills/${encodeURIComponent(skillName)}`);
            const skill = await response.json();
            
            this.showModal(`技能：${skillName}`, `
                <pre style="white-space: pre-wrap; font-size: 13px; background: var(--bg); padding: 16px; border-radius: 8px; max-height: 400px; overflow: auto;">${this.escapeHtml(skill.content)}</pre>
            `, null);
            document.getElementById('modalConfirm').style.display = 'none';
        } catch (error) {
            console.error('Failed to load skill:', error);
        }
};

GLaDOSConsole.prototype.editSkill = async function (encodedSkillName) {
        const skillName = decodeURIComponent(encodedSkillName);
        try {
            const response = await this.authFetch(`/api/skills/${encodeURIComponent(skillName)}`);
            const skill = await response.json();

            this.showModal(`编辑技能：${skillName}`, `
                <textarea id="editSkillContent" style="width:100%; height:400px; font-family:monospace; font-size:13px; padding:12px; border:1px solid var(--border); border-radius:8px; background:var(--bg); resize:vertical;">${this.escapeHtml(skill.content)}</textarea>
            `, async () => {
                const content = document.getElementById('editSkillContent').value;
                const saveResp = await this.authFetch(`/api/skills/${encodeURIComponent(skillName)}`, {
                    method: 'POST',
                    headers: { 'Content-Type': 'application/json' },
                    body: JSON.stringify({ content })
                });
                if (saveResp.ok) {
                    await this.loadSkills(true);
                } else {
                    const err = await saveResp.json();
                    this.showToast('保存技能失败：' + (err.error || saveResp.status), 'error');
                }
            });
            document.getElementById('modalConfirm').textContent = '保存';
            document.getElementById('modalConfirm').style.display = 'block';
        } catch (error) {
            console.error('Failed to edit skill:', error);
        }
};

GLaDOSConsole.prototype.deleteSkill = async function (encodedSkillName) {
        const skillName = decodeURIComponent(encodedSkillName);
        if (!confirm(`确定要删除工作空间技能 "${skillName}" 吗？此操作不可恢复。`)) return;
        try {
            const response = await this.authFetch(`/api/skills/${encodeURIComponent(skillName)}`, {
                method: 'POST'
            });
            if (response.ok) {
                await this.loadSkills();
            } else {
                const err = await response.json();
                this.showToast('删除技能失败：' + (err.error || response.status), 'error');
            }
        } catch (error) {
            console.error('Failed to delete skill:', error);
        }
};

