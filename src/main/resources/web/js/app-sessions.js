// GLaDOS Web Console - Sessions Module

GLaDOSConsole.prototype.loadSessions = async function () {
        try {
            const response = await this.authFetch('/api/sessions');
            const sessions = await response.json();
            
            this.allSessions = sessions.map((s, index) => ({
                id: this.generateSessionId(s.key),
                name: this.extractSessionName(s.key),
                sessionId: s.key,
                userId: this.extractUserId(s.key),
                messageCount: s.messageCount
            }));
            
            // 初始化分页状态
            this.currentSessionPage = 1;
            this.sessionPageSize = 10;
            
            // 初始化过滤器
            this.initSessionFilters();
            
            // 绑定分页事件
            this.bindSessionPaginationEvents();
            
            // 渲染表格
            this.renderSessionsTable();
            
            // 绑定事件
            this.bindSessionEvents();
        } catch (error) {
            console.error('Failed to load sessions:', error);
        }
};

GLaDOSConsole.prototype.generateSessionId = function (key) {
        // 从 key 中提取前 8 位作为简短 ID
        return key.replace(/[^a-zA-Z0-9]/g, '').substring(0, 24);
};

GLaDOSConsole.prototype.extractSessionName = function (key) {
        // 如果包含冒号，尝试提取可读的部分
        if (key.includes(':')) {
            const parts = key.split(':');
            return parts[parts.length - 1] || key;
        }
        return key;
};

GLaDOSConsole.prototype.extractUserId = function (key) {
        // 从 sessionId 中提取 userId（通常是 channel:userId 格式）
        if (key.includes(':')) {
            const parts = key.split(':');
            return parts.length > 1 ? parts[1] : parts[0];
        }
        return 'default';
};

GLaDOSConsole.prototype.initSessionFilters = function () {
        // 提取唯一的 channel 列表
        const channels = [...new Set(this.allSessions.map(s => {
            // 特殊处理 cron- 开头的 sessionId，提取出 cron 作为通道名
            if (s.sessionId.startsWith('cron-')) {
                return 'cron';
            }
            return s.sessionId.split(':')[0];
        }))].sort();
        const channelSelect = document.getElementById('filterChannel');
        channelSelect.innerHTML = '<option value="">按通道筛选</option>' +
            channels.map(c => `<option value="${c}">${this.capitalize(c)}</option>`).join('');
};

GLaDOSConsole.prototype.bindSessionPaginationEvents = function () {
        // 绑定 pageSize 选择器
        const pageSizeSelect = document.getElementById('sessionPageSize');
        if (pageSizeSelect) {
            pageSizeSelect.value = this.sessionPageSize;
            pageSizeSelect.addEventListener('change', (e) => {
                this.sessionPageSize = parseInt(e.target.value);
                this.currentSessionPage = 1;
                this.renderSessionsTable();
            });
        }
        
        // 上一页
        document.getElementById('prevPage').onclick = () => {
            if (this.currentSessionPage > 1) {
                this.currentSessionPage--;
                this.renderSessionsTable();
            }
        };
        
        // 下一页
        document.getElementById('nextPage').onclick = () => {
            const totalPages = Math.ceil(this.allSessions.length / this.sessionPageSize);
            if (this.currentSessionPage < totalPages) {
                this.currentSessionPage++;
                this.renderSessionsTable();
            }
        };
};

GLaDOSConsole.prototype.renderSessionsTable = function () {
        const tbody = document.getElementById('sessionsTableBody');
        
        // 应用过滤
        const userIdFilter = document.getElementById('filterUserId')?.value.toLowerCase() || '';
        const channelFilter = document.getElementById('filterChannel')?.value || '';
        
        let filteredSessions = this.allSessions;
        if (userIdFilter) {
            filteredSessions = filteredSessions.filter(s => 
                s.userId.toLowerCase().includes(userIdFilter)
            );
        }
        if (channelFilter) {
            // 特殊处理 cron 通道，因为 cron 会话的格式是 cron-xxx 而不是 cron:xxx
            if (channelFilter === 'cron') {
                filteredSessions = filteredSessions.filter(s => 
                    s.sessionId.startsWith('cron-')
                );
            } else {
                filteredSessions = filteredSessions.filter(s => 
                    s.sessionId.startsWith(channelFilter + ':')
                );
            }
        }
        
        // 分页 - 使用 this.sessionPageSize 替代硬编码的 10
        const pageSize = this.sessionPageSize || 10;
        const currentPage = this.currentSessionPage || 1;
        const totalPages = Math.ceil(filteredSessions.length / pageSize);
        const start = (currentPage - 1) * pageSize;
        const end = start + pageSize;
        const pageSessions = filteredSessions.slice(start, end);
        
        // 更新分页信息
        document.getElementById('totalSessions').textContent = filteredSessions.length;
        document.getElementById('currentPage').textContent = totalPages > 0 ? currentPage : 0;
        document.getElementById('paginationInfo').textContent = `${totalPages > 0 ? currentPage : 0} / ${totalPages}`;
        document.getElementById('totalPages').textContent = totalPages || 1;
        
        // 更新翻页按钮状态
        document.getElementById('prevPage').disabled = currentPage <= 1;
        document.getElementById('nextPage').disabled = currentPage >= totalPages;
        
        if (pageSessions.length === 0) {
            tbody.innerHTML = '<tr><td colspan="6" class="empty-state">未找到会话</td></tr>';
            return;
        }
        
        tbody.innerHTML = pageSessions.map(s => {
            // 根据会话类型设置标签
            let typeLabel = '';
            let typeClass = '';
            
            // 调试日志
            console.log('Session:', s.sessionId, 'Type check:', {
                startsWithHeartbeat: s.sessionId.startsWith('heartbeat:'),
                startsWithCron: s.sessionId.startsWith('cron-')
            });
            
            if (s.sessionId.startsWith('heartbeat:')) {
                typeLabel = '系统心跳';
                typeClass = 'type-heartbeat';
            } else if (s.sessionId.startsWith('cron-')) {
                typeLabel = '定时任务';
                typeClass = 'type-cron';
            } else {
                typeLabel = '用户会话';
                typeClass = 'type-user';
            }
            
            return `
            <tr data-session-key="${this.escapeHtml(s.sessionId)}">
                <td class="col-checkbox">
                    <input type="checkbox" class="session-checkbox" data-session-id="${this.escapeHtml(s.sessionId)}" title="选择此会话">
                </td>
                <td class="col-id">${this.escapeHtml(s.id)}</td>
                <td class="col-name">${this.escapeHtml(s.name)}</td>
                <td class="col-session-id">${this.escapeHtml(s.sessionId)}</td>
                <td class="col-user-id"><span class="badge ${typeClass}">${typeLabel}</span></td>
                <td class="col-message-count">${s.messageCount}</td>
                <td class="col-action">
                    <div class="action-buttons">
                        <button class="btn-edit" onclick="app.viewSessionDetail('${this.escapeHtml(s.sessionId)}')">查看</button>
                        ${s.sessionId.startsWith('web:') ? `<button class="btn-chat" onclick="app.jumpToChat('${this.escapeHtml(s.sessionId)}')">💬 对话</button>` : ''}
                        <button class="btn-delete" onclick="app.deleteSession('${this.escapeHtml(s.sessionId)}')">删除</button>
                    </div>
                </td>
            </tr>
        `;
        }).join('');
};

GLaDOSConsole.prototype.bindSessionEvents = function () {
        // 过滤事件
        document.getElementById('filterUserId').addEventListener('input', () => {
            this.currentSessionPage = 1;
            this.renderSessionsTable();
        });
        
        document.getElementById('filterChannel').addEventListener('change', () => {
            this.currentSessionPage = 1;
            this.renderSessionsTable();
        });
        
        // 全选/取消全选
        const selectAllCheckbox = document.getElementById('selectAllSessions');
        if (selectAllCheckbox) {
            selectAllCheckbox.addEventListener('change', (e) => {
                document.querySelectorAll('.session-checkbox').forEach(cb => {
                    cb.checked = e.target.checked;
                });
                this.updateBatchActions();
            });
        }
        
        // 单个复选框变化事件
        document.addEventListener('click', (e) => {
            if (e.target.classList.contains('session-checkbox')) {
                // 更新全选状态
                const allCheckboxes = document.querySelectorAll('.session-checkbox');
                const checkedCheckboxes = document.querySelectorAll('.session-checkbox:checked');
                if (selectAllCheckbox) {
                    selectAllCheckbox.checked = checkedCheckboxes.length === allCheckboxes.length;
                }
                this.updateBatchActions();
            }
        });
        
        // 批量删除按钮
        const deleteSelectedBtn = document.getElementById('deleteSelectedBtn');
        if (deleteSelectedBtn) {
            deleteSelectedBtn.addEventListener('click', () => this.deleteSelectedSessions());
        }
};

GLaDOSConsole.prototype.updateBatchActions = function () {
        const checkedCheckboxes = document.querySelectorAll('.session-checkbox:checked');
        const count = checkedCheckboxes.length;
        const batchActions = document.getElementById('batchActions');
        const selectedCount = document.getElementById('selectedCount');
        
        if (count > 0) {
            batchActions.style.display = 'flex';
            selectedCount.textContent = `已选择 ${count} 项`;
        } else {
            batchActions.style.display = 'none';
        }
};

GLaDOSConsole.prototype.deleteSelectedSessions = async function () {
        const checkedCheckboxes = document.querySelectorAll('.session-checkbox:checked');
        if (checkedCheckboxes.length === 0) {
            return;
        }
        
        const count = checkedCheckboxes.length;
        if (!confirm(`确定要删除选中的 ${count} 个会话吗？`)) {
            return;
        }
        
        try {
            let deletedCount = 0;
            const errors = [];
            
            for (const checkbox of checkedCheckboxes) {
                const sessionId = checkbox.getAttribute('data-session-id');
                try {
                    await this.authFetch(`/api/sessions/${encodeURIComponent(sessionId)}`, { method: 'POST' });
                    deletedCount++;
                } catch (error) {
                    console.error(`Failed to delete session ${sessionId}:`, error);
                    errors.push(sessionId);
                }
            }
            
            // 刷新会话列表
            await this.loadSessions();
            
            // 隐藏批量操作按钮
            this.updateBatchActions();
            
            if (errors.length > 0) {
                alert(`成功删除 ${deletedCount} 个会话，但 ${errors.length} 个会话删除失败。\n失败的会话：${errors.join(', ')}`);
            } else {
                alert(`成功删除 ${deletedCount} 个会话`);
            }
        } catch (error) {
            console.error('Failed to delete selected sessions:', error);
            alert('删除会话时发生错误');
        }
};

GLaDOSConsole.prototype.viewSessionDetail = async function (key) {
        try {
            const response = await this.authFetch(`/api/sessions/${encodeURIComponent(key)}`);
            const messages = await response.json();
            
            // 生成唯一的容器ID
            const containerId = 'session-messages-' + Date.now();
            const scrollBtnId = 'scroll-to-bottom-session-' + Date.now();
            
            let content = `<div style="position: relative;">
                <div id="${containerId}" style="max-height: 600px; overflow-y: auto; padding-bottom: 50px;">`;
            if (messages.length === 0) {
                content += '<p class="empty-state">No messages in this session</p>';
            } else {
                content += messages.map(m => `
                    <div class="message ${m.role}" style="margin-bottom: 16px;">
                        <div style="font-weight: 600; margin-bottom: 4px; color: var(--text-secondary);">${this.capitalize(m.role)}</div>
                        <div class="markdown-body" style="background: var(--bg); padding: 12px; border-radius: 8px;">${marked.parse(this.escapeHtml(m.content))}</div>
                    </div>
                `).join('');
            }
            content += '</div>';
            
            // 添加滚动到底部按钮
            content += `
                <button id="${scrollBtnId}" class="scroll-to-bottom-btn-session" onclick="document.getElementById('${containerId}').scrollTop = document.getElementById('${containerId}').scrollHeight" title="跳转到最下方">
                    <span class="btn-icon">↓</span>
                    <span>滑到底部</span>
                </button>
            </div>`;
            
            this.showModal(`Session: ${key}`, content, null);
            document.getElementById('modalConfirm').style.display = 'none';
            
            // 监听滚动事件，显示/隐藏按钮
            setTimeout(() => {
                const container = document.getElementById(containerId);
                const btn = document.getElementById(scrollBtnId);
                if (container && btn) {
                    const updateButtonVisibility = () => {
                        const isAtBottom = container.scrollHeight - container.scrollTop - container.clientHeight < 50;
                        if (isAtBottom) {
                            btn.classList.remove('visible');
                        } else {
                            btn.classList.add('visible');
                        }
                    };
                    
                    container.addEventListener('scroll', updateButtonVisibility);
                    // 初始检查
                    updateButtonVisibility();
                }
            }, 100);
        } catch (error) {
            console.error('Failed to load session:', error);
        }
};

GLaDOSConsole.prototype.jumpToChat = function (key) {
        localStorage.setItem('glados_chat_session', key);
        this.navigateTo('chat', true);
        // 确保聊天页面切换会话
        setTimeout(function () { app.chatSessionId = key; app.loadChatHistory(); app.loadChatSessions(); }, 300);
};

GLaDOSConsole.prototype.deleteSession = async function (key) {
        if (localStorage.getItem('glados_star_' + key) === 'true') {
            this.showToast('⭐ 已收藏的对话不能删除，请先在对话页取消收藏', 'warning');
            return;
        }
        if (!confirm('确定要删除此会话吗？')) return;
        try {
            await this.authFetch('/api/sessions/' + encodeURIComponent(key), { method: 'POST' });
            this.loadSessions();
        } catch (error) {
            console.error('Failed to delete session:', error);
        }
};

