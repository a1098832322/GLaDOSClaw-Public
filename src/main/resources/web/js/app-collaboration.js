// GLaDOS Web Console - Collaboration Module

    /**
     * 加载协同任务列表
     */
GLaDOSConsole.prototype.loadCollaborations = async function () {
        // 绑定按钮事件
        const newCollabBtn = document.getElementById('newCollabBtn');
        const refreshCollabBtn = document.getElementById('refreshCollabBtn');
        
        if (newCollabBtn) {
            newCollabBtn.onclick = () => this.showNewCollabModal();
        }
        
        if (refreshCollabBtn) {
            refreshCollabBtn.onclick = () => this.loadCollaborations();
        }
        
        try {
            const response = await this.authFetch('/api/collaboration/list');
            const data = await response.json();
            
            if (response.ok && data.records) {
                this.renderCollabTable(data.records);
                document.getElementById('totalCollabs').textContent = data.records.length;
            } else {
                this.showToast('加载协同任务失败', 'error');
            }
        } catch (error) {
            GLaDOSLogger.error('Failed to load collaborations:', error);
            this.showToast('加载失败：' + error.message, 'error');
        }
};

    /**
     * 渲染协同任务表格
     */
GLaDOSConsole.prototype.renderCollabTable = function (records) {
        const tbody = document.getElementById('collabTableBody');
        
        if (!records || records.length === 0) {
            tbody.innerHTML = '<tr><td colspan="6" class="empty-state">暂无协同任务</td></tr>';
            return;
        }

        tbody.innerHTML = records.map(record => {
            const statusClass = record.status === 'COMPLETED' ? 'badge-active' : 
                               record.status === 'FAILED' ? 'badge-error' : 'badge-warning';
            const statusText = record.status === 'COMPLETED' ? '✅ 完成' : 
                              record.status === 'FAILED' ? '❌ 失败' : '⏳ 进行中';
            
            return `
                <tr>
                    <td>${this.escapeHtml(record.id || '')}</td>
                    <td>${this.escapeHtml(record.goal || '')}</td>
                    <td>${this.escapeHtml(record.mode || '')}</td>
                    <td><span class="badge ${statusClass}">${statusText}</span></td>
                    <td>${record.createdAt ? new Date(record.createdAt).toLocaleString('zh-CN') : '-'}</td>
                    <td>
                        <button class="btn btn-sm btn-secondary" ${this.actionAttributes('viewCollabDetail', [record.id])}>查看</button>
                        <button class="btn btn-sm btn-danger" ${this.actionAttributes('deleteCollab', [record.id])}>删除</button>
                    </td>
                </tr>
            `;
        }).join('');
};

    /**
     * 查看协同详情
     */
GLaDOSConsole.prototype.viewCollabDetail = async function (collabId) {
        try {
            const response = await this.authFetch(`/api/collaboration/${encodeURIComponent(collabId)}`);
            const data = await response.json();
            
            if (response.ok) {
                this.showCollabDetailModal(data);
            } else {
                this.showToast('加载详情失败', 'error');
            }
        } catch (error) {
            GLaDOSLogger.error('Failed to load collaboration detail:', error);
            this.showToast('加载失败：' + error.message, 'error');
        }
};

    /**
     * 显示协同详情模态框
     */
GLaDOSConsole.prototype.showCollabDetailModal = function (detail) {
        const modalTitle = document.getElementById('modalTitle');
        const modalBody = document.getElementById('modalBody');
        
        modalTitle.textContent = '协同任务详情';
        
        let html = `
            <div style="margin-bottom: 16px;">
                <strong>任务目标：</strong>${this.escapeHtml(detail.goal || '')}<br>
                <strong>协同模式：</strong>${this.escapeHtml(detail.mode || '')}<br>
                <strong>状态：</strong>${detail.status || ''}<br>
                <strong>创建时间：</strong>${detail.createdAt ? new Date(detail.createdAt).toLocaleString('zh-CN') : '-'}<br>
            </div>
        `;
        
        if (detail.messages && detail.messages.length > 0) {
            html += '<h4 style="margin-top: 20px;">对话历史</h4>';
            html += '<div style="max-height: 400px; overflow-y: auto;">';
            detail.messages.forEach(msg => {
                html += `
                    <div style="padding: 8px; margin: 8px 0; background: var(--bg); border-radius: 4px;">
                        <strong>${this.escapeHtml(msg.agentRole || msg.agentId || 'Unknown')}</strong>
                        <div style="margin-top: 4px; white-space: pre-wrap;">${this.escapeHtml(msg.content || '')}</div>
                    </div>
                `;
            });
            html += '</div>';
        }
        
        if (detail.result) {
            html += '<h4 style="margin-top: 20px;">最终结果</h4>';
            html += `<div style="padding: 12px; background: var(--bg); border-radius: 4px; white-space: pre-wrap;">${this.escapeHtml(detail.result)}</div>`;
        }
        
        // 使用标准的 showModal 方法，传入 null 表示不需要确认按钮
        this.showModal('协同任务详情', html, null);
};

    /**
     * 删除协同任务
     */
GLaDOSConsole.prototype.deleteCollab = async function (collabId) {
        if (!await this.customConfirm('确定要删除这个协同任务吗？', '删除协同任务', '删除', '取消')) {
            return;
        }
        
        try {
            const response = await this.authFetch(`/api/collaboration/${encodeURIComponent(collabId)}`, {
                method: 'DELETE'
            });
            
            if (response.ok) {
                this.showToast('删除成功', 'success');
                await this.loadCollaborations();
            } else {
                this.showToast('删除失败', 'error');
            }
        } catch (error) {
            GLaDOSLogger.error('Failed to delete collaboration:', error);
            this.showToast('删除失败：' + error.message, 'error');
        }
};

    /**
     * 显示新建协同任务模态框
     */
GLaDOSConsole.prototype.showNewCollabModal = function () {
        // TODO: 实现创建新协同任务的界面
        // 目前协同任务是由 Agent 通过 collaborate 工具自动创建的
        this.showToast('协同任务由 Agent 自动创建，请使用 collaborate 工具启动多Agent协同', 'info');
};

    /**
     * 启动协同计时器
     */
GLaDOSConsole.prototype._startCollabTimer = function () {
        if (this._collabTimer) {
            clearInterval(this._collabTimer);
        }
        this._collabTimer = setInterval(() => {
            if (this._collabStartTime) {
                const elapsed = Math.floor((Date.now() - this._collabStartTime) / 1000);
                const timeInfo = document.getElementById('collabTimeInfo');
                if (timeInfo) {
                    timeInfo.textContent = `已用时: ${elapsed}s`;
                }
            }
        }, 1000);
};

    /**
     * 停止协同计时器
     */
GLaDOSConsole.prototype._stopCollabTimer = function () {
        if (this._collabTimer) {
            clearInterval(this._collabTimer);
            this._collabTimer = null;
        }
};

    /**
     * 更新协同进度
     */
GLaDOSConsole.prototype._updateCollabProgress = function () {
        const progressBar = document.getElementById('collabProgressBar');
        const roundInfo = document.getElementById('collabRoundInfo');
        
        if (progressBar && this._collabMaxRounds > 0) {
            const progress = (this._collabCurrentRound / this._collabMaxRounds) * 100;
            progressBar.style.width = `${Math.min(progress, 100)}%`;
        }
        
        if (roundInfo) {
            if (this._collabMaxRounds > 0) {
                roundInfo.textContent = `轮次: ${this._collabCurrentRound}/${this._collabMaxRounds}`;
            } else {
                roundInfo.textContent = `当前轮次: ${this._collabCurrentRound}`;
            }
        }
};
