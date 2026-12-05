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
        
        const tbody = document.getElementById('collabTableBody');
        if (tbody && !tbody.dataset.dataLoaded) this.renderTableState(tbody, 'loading', 6);
        try {
            // ARC-02：列表请求按页面 key 串行化，重复进入/刷新时旧响应作废。
            const response = await this.guardedRequest('collaboration:list', '/api/collaboration/list');
            if (!response) return;
            if (!response.ok) {
                this.handleListLoadFailure(tbody, this.getHttpState(response), {
                    colspan: 6,
                    detail: await this.getResponseErrorMessage(response, '协同任务加载失败'),
                    onRetry: () => this.loadCollaborations()
                });
                return;
            }
            const data = await response.json();
            if (Array.isArray(data.records)) {
                this.renderCollabTable(data.records);
                if (tbody && data.records.length) this.markListDataLoaded(tbody);
                document.getElementById('totalCollabs').textContent = data.records.length;
            } else {
                this.renderTableState(tbody, 'error', 6, {
                    detail: '协同任务返回的数据格式无效。',
                    onRetry: () => this.loadCollaborations()
                });
            }
        } catch (error) {
            GLaDOSLogger.error('Failed to load collaborations:', error);
            this.handleListLoadFailure(tbody, 'error', {
                colspan: 6,
                detail: error.message || '协同任务加载失败',
                onRetry: () => this.loadCollaborations()
            });
        }
};

    /**
     * 渲染协同任务表格
     */
GLaDOSConsole.prototype.renderCollabTable = function (records) {
        const tbody = document.getElementById('collabTableBody');
        
        if (!records || records.length === 0) {
            this.renderTableState(tbody, 'empty', 6, {
                emptyTitle: '暂无协同任务',
                emptyDetail: '创建任务后会显示在这里。'
            });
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
                        <strong>${this.escapeHtml(msg.agentRole || msg.agentId || '未命名智能体')}</strong>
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
        const html = `<form id="newCollabForm" class="form-grid" style="display:grid;gap:12px">
            <label>任务标题<input class="form-control" name="title" maxlength="120" required></label>
            <label>任务目标<textarea class="form-control" name="goal" rows="4" maxlength="10000" required></textarea></label>
            <label>协作模式<select class="form-control" name="mode"><option value="DISCUSS">讨论</option><option value="TASKS">工程任务</option><option value="WORKFLOW">工作流</option></select></label>
            <label>团队 ID<input class="form-control" name="teamId" maxlength="120" placeholder="team-id" required></label>
            <label>参与 Agent ID（逗号分隔）<input class="form-control" name="participants" placeholder="agent-a,agent-b" required></label>
            <label class="checkbox-label"><input type="checkbox" name="startAfterCreate"> 创建后进入审批流程</label>
        </form>`;
        this.showModal('新建协同任务', html, async () => {
            const form = document.getElementById('newCollabForm');
            const data = new FormData(form);
            const participants = String(data.get('participants') || '').split(',').map(v => v.trim()).filter(Boolean);
            const response = await this.authFetch('/api/collaboration', {
                method: 'POST',
                headers: {'Content-Type': 'application/json'},
                body: JSON.stringify({
                    title: String(data.get('title') || '').trim(),
                    goal: String(data.get('goal') || '').trim(),
                    mode: data.get('mode'),
                    teamId: String(data.get('teamId') || '').trim(),
                    participants,
                    startAfterCreate: data.get('startAfterCreate') === 'on',
                    idempotencyKey: 'web-' + Date.now() + '-' + Math.random().toString(36).slice(2)
                })
            });
            if (!response.ok) throw new Error(await this.getResponseErrorMessage(response, '创建失败'));
            this.showToast('协同任务已创建', 'success');
            await this.loadCollaborations();
        }, '创建');
};

    /**
     * 启动协同计时器
     */
GLaDOSConsole.prototype._startCollabTimer = function () {
        if (this._collabTimer) {
            clearInterval(this._collabTimer);
        }
        // 协作进度现在渲染在执行段的协作行内（this._collabRoundInfoEl），
        // 计时器只负责刷新该行内的一行文本，不再操作独立卡片上的进度条。
        this._collabTimer = setInterval(() => {
            if (this._collabStartTime) {
                this._collabElapsedSec = Math.floor((Date.now() - this._collabStartTime) / 1000);
                this._updateCollabProgress();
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
        const roundInfo = this._collabRoundInfoEl;
        if (!roundInfo) return;

        const parts = [];
        if (this._collabMaxRounds > 0) {
            parts.push(`轮次: ${this._collabCurrentRound}/${this._collabMaxRounds}`);
        } else if (this._collabCurrentRound > 0) {
            parts.push(`当前轮次: ${this._collabCurrentRound}`);
        }
        if (this._collabElapsedSec !== undefined) {
            parts.push(`已用时: ${this._collabElapsedSec}s`);
        }
        roundInfo.textContent = parts.length > 0 ? parts.join(' · ') : '准备中…';
};
