// GLaDOS Web Console - Skills Module

GLaDOSConsole.prototype.loadSkills = async function (keepPage) {
        const grid = document.getElementById('skillsGrid');
        this.renderListLoading(grid);
        try {
            // ARC-02：列表请求按页面 key 串行化，重复进入/刷新时旧响应作废。
            const response = await this.guardedRequest('skills:list', '/api/skills');
            if (!response) return;
            if (!response.ok) {
                const state = this.getHttpState(response);
                this.handleListLoadFailure(grid, state, { detail: await this.getResponseErrorMessage(response, '技能列表加载失败'), onRetry: () => this.loadSkills() });
                return;
            }
            const skills = await response.json();

            GLaDOSLogger.debug('Loaded skills:', skills.length, 'skills');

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
            this.markListDataLoaded(grid);
        } catch (error) {
            GLaDOSLogger.error('Failed to load skills:', error);
            this.handleListLoadFailure(grid, 'error', { detail: error.message, onRetry: () => this.loadSkills() });
        }
};

GLaDOSConsole.prototype.filterSkills = function () {
    this.skillsPageState.currentPage = 1;
    this.renderSkills();
};

/** 清除技能搜索关键词，只还原搜索框。 */
GLaDOSConsole.prototype.clearSkillSearch = function () {
    const input = document.getElementById('skillsSearchInput');
    if (input) input.value = '';
    this.filterSkills();
};

/**
 * 描述超过 4 行时才显示“展开完整描述”，展开后按钮变为“收起描述”。
 * 用现场测量代替按字符数猜测，避免误判中英文混排长度。
 */
GLaDOSConsole.prototype.bindSkillDescriptionToggles = function (grid) {
    if (!grid) return;
    grid.querySelectorAll('.card-description').forEach(description => {
        if (description.dataset.toggleBound === 'true') return;
        const toggle = description.parentElement?.querySelector('.card-description-toggle');
        if (!toggle) return;
        description.dataset.toggleBound = 'true';
        const truncated = description.scrollHeight > description.clientHeight + 2;
        toggle.hidden = !truncated;
        toggle.onclick = () => {
            const expanded = description.dataset.clamped !== 'true';
            description.dataset.clamped = String(expanded);
            toggle.textContent = expanded ? '展开完整描述' : '收起描述';
            toggle.setAttribute('aria-expanded', String(!expanded));
        };
    });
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
            this.renderDataState(grid, searchTerm ? 'filtered' : 'empty', {
                emptyTitle: '还没有安装技能',
                emptyDetail: '安装技能后，它们会显示在这里。',
                onClearFilter: () => this.clearSkillSearch()
            });
            this.updateSkillsPaginationUI();
            return;
        }

        var self = this;
        grid.innerHTML = pageSkills.map(function (s) {
                const skillName = s.name || '';
                return `
                <div class="card">
                    <div class="card-header">
                        <span class="card-title">${self.escapeHtml(skillName)}</span>
                        <span class="badge badge-outline">${self.escapeHtml(s.source || '')}</span>
                    </div>
                    <div class="card-body">
                        <p class="card-description" data-clamped="true">${self.escapeHtml(s.description || '暂无描述')}</p>
                        <button class="btn btn-text card-description-toggle" type="button" hidden aria-expanded="false">展开完整描述</button>
                    </div>
                    <div class="card-footer">
                        <button class="btn btn-text" ${self.actionAttributes('viewSkill', [skillName])}>查看详情</button>
                        ${s.source === 'workspace' ? `
                        <button class="btn btn-text" ${self.actionAttributes('editSkill', [skillName])}>编辑</button>
                        <button class="btn btn-text btn-danger" ${self.actionAttributes('deleteSkill', [skillName])}>删除</button>
                        ` : ''}
                    </div>
                </div>
            `;
            }).join('');
            
            // 描述默认 4 行；只有被截断的描述才提供展开入口
            this.bindSkillDescriptionToggles(grid);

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

GLaDOSConsole.prototype.viewSkill = async function (skillName) {
        try {
            // ARC-02：详情请求独立 key，快速连点不同技能时旧响应不会覆盖新详情。
            const response = await this.guardedRequest('skills:detail',
                `/api/skills/${encodeURIComponent(skillName)}`);
            if (!response) return;
            const skill = await response.json();

            // 详情里同时给出完整描述与原文：列表摘要被折叠时，完整信息仍可查。
            const description = String(skill.description || '').trim();
            const descriptionBlock = description
                ? `<section class="skill-detail-section">
                        <div class="skill-detail-header"><h4>用途描述</h4>
                            <button class="btn btn-text" type="button" data-copy-label="技能描述" data-copy-value="${this.escapeHtml(description)}">复制描述</button>
                        </div>
                        <p class="skill-detail-description">${this.escapeHtml(description)}</p>
                    </section>`
                : '';
            this.showModal(`技能：${skillName}`, `
                ${descriptionBlock}
                <section class="skill-detail-section">
                    <div class="skill-detail-header"><h4>SKILL.md 原文</h4>
                        <button class="btn btn-text" type="button" data-copy-label="技能原文" data-copy-value="${this.escapeHtml(String(skill.content || ''))}">复制原文</button>
                    </div>
                    <pre class="skill-detail-content">${this.escapeHtml(String(skill.content || ''))}</pre>
                </section>
            `, null);
            document.getElementById('modalConfirm').style.display = 'none';
            this.bindCopyButtons(document.getElementById('modalBody'));
        } catch (error) {
            GLaDOSLogger.error('Failed to load skill:', error);
            this.showToast('技能详情加载失败：' + (error.message || '请稍后重试'), 'error');
        }
};

GLaDOSConsole.prototype.editSkill = async function (skillName) {
        try {
            const response = await this.authFetch(`/api/skills/${encodeURIComponent(skillName)}`);
            const skill = await response.json();

            this.showModal(`编辑技能：${skillName}`, `
                <textarea id="editSkillContent" style="width:100%; height:400px; font-family:monospace; font-size:13px; padding:12px; border:1px solid var(--border); border-radius:8px; background:var(--bg); resize:vertical;">${this.escapeHtml(skill.content)}</textarea>
            `, async () => {
                const content = document.getElementById('editSkillContent').value;
                const saveResp = await this.authFetch(`/api/skills/${encodeURIComponent(skillName)}`, {
                    method: 'PUT',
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
            GLaDOSLogger.error('Failed to edit skill:', error);
        }
};

GLaDOSConsole.prototype.deleteSkill = async function (skillName) {
        if (!await this.customConfirm(`确定要删除工作空间技能 "${skillName}" 吗？此操作不可恢复。`, '删除技能', '删除', '取消')) return;
        try {
            const response = await this.authFetch(`/api/skills/${encodeURIComponent(skillName)}`, {
                method: 'DELETE'
            });
            if (response.ok) {
                await this.loadSkills();
            } else {
                const err = await response.json();
                this.showToast('删除技能失败：' + (err.error || response.status), 'error');
            }
        } catch (error) {
            GLaDOSLogger.error('Failed to delete skill:', error);
        }
};
