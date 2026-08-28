// GLaDOS Web Console - Teams Module (List + Group Chat)

GLaDOSConsole.prototype.loadTeams = async function () {
    var self = this;

    // 预加载智能体列表到 @提及缓存
    this.preloadAtMentionCache();

    // 绑定按钮
    var createBtn = document.getElementById('createTeamBtn');
    if (createBtn) createBtn.onclick = function () { self.showTeamFormModal(null); };

    await this.refreshTeamList();

    // 如果之前选中过团队，恢复选中
    if (this._selectedTeamId) {
        this.selectTeam(this._selectedTeamId, true);
    }
};

/**
 * 折叠/展开左侧团队列表。
 */
GLaDOSConsole.prototype.toggleTeamSidebar = function () {
    var sidebar = document.getElementById('teamSidebar');
    if (!sidebar) return;
    sidebar.classList.toggle('collapsed');
};

/**
 * 刷新左侧团队列表。
 */
GLaDOSConsole.prototype.refreshTeamList = async function () {
    var self = this;
    try {
        var resp = await this.authFetch('/api/teams');
        var data = await resp.json();
        if (!resp.ok || !data.teams) return;

        var list = document.getElementById('teamList');
        if (!list) return;

        if (data.teams.length === 0) {
            list.innerHTML = '<p class="empty-state" style="padding:20px;">暂无团队，点击"+ 创建"开始</p>';
            // 清空右侧
            if (this._selectedTeamId) {
                this._selectedTeamId = null;
                this.showChatPlaceholder();
            }
            return;
        }

        list.innerHTML = data.teams.map(function (t) {
            var sel = self._selectedTeamId === t.id ? ' selected' : '';
            var safeTeamId = self.escapeJsString(t.id || '');
            var pendingBadge = (t._pendingCount > 0)
                ? '<span class="team-item-badge pending">' + t._pendingCount + '</span>'
                : '';
            return '<div class="team-list-item' + sel + '" data-team-id="' + self.escapeHtml(t.id) + '" onclick="app.selectTeam(\'' + safeTeamId + '\')">' +
                '<div class="team-item-name">' + self.escapeHtml(t.name) + pendingBadge + '</div>' +
                '<div class="team-item-meta">' + (t.memberCount || 0) + ' 名成员' +
                (t.leaderId ? ' · 队长: ' + self.escapeHtml(t.leaderId) : '') + '</div>' +
                '<div class="team-item-actions">' +
                '<button class="btn-icon" title="编辑" onclick="event.stopPropagation();app.showTeamFormModal(\'' + safeTeamId + '\')">✏️</button>' +
                '<button class="btn-icon" title="解散" onclick="event.stopPropagation();app.deleteTeam(\'' + safeTeamId + '\')">🗑️</button>' +
                '</div>' +
                '</div>';
        }).join('');

        // 底部操作按钮
        var actions = document.getElementById('teamListActions');
        if (!actions) {
            actions = document.createElement('div');
            actions.id = 'teamListActions';
            actions.className = 'team-list-actions';
            list.parentElement.appendChild(actions);
        }
        actions.innerHTML = '';
    } catch (e) {
        GLaDOSLogger.error('Failed to load teams:', e);
    }
};

/**
 * 选中一个团队，加载其群聊。
 */
GLaDOSConsole.prototype.selectTeam = async function (teamId, silent) {
    var self = this;
    this._selectedTeamId = teamId;

    // 停止旧定时器，清除旧状态
    if (this._teamChatTimer) { clearInterval(this._teamChatTimer); this._teamChatTimer = null; }
    this._teamChatMsgCount = 0;
    this.hideUnreadBadge();

    // 高亮左侧
    document.querySelectorAll('.team-list-item').forEach(function (it) {
        it.classList.toggle('selected', it.dataset.teamId === teamId);
    });

    // 加载团队信息
    try {
        var resp = await this.authFetch('/api/teams/' + encodeURIComponent(teamId));
        if (!resp.ok) { this.showToast('加载团队失败', 'error'); return; }
        var team = await resp.json();

        // 存储当前团队成员 ID，供 @提及 过滤使用
        this._teamMemberIds = team.memberIds || [];

        // 隐藏 placeholder，显示聊天面板
        var placeholder = document.getElementById('teamChatPlaceholder');
        var active = document.getElementById('teamChatActive');
        if (placeholder) placeholder.style.display = 'none';
        if (active) active.style.display = 'flex';

        document.getElementById('teamChatTitle').textContent = team.name + ' (' + (team.memberCount || 0) + '人)';

        // 团队产出按钮
        var wsBtn = document.getElementById('teamWorkspaceBtn');
        if (wsBtn) {
            wsBtn.style.display = 'inline-block';
            wsBtn.onclick = function () { self.openTeamWorkspace(teamId); };
        }

        // 任务看板按钮
        var tasksBtn = document.getElementById('teamTasksBtn');
        if (tasksBtn) {
            tasksBtn.style.display = 'inline-block';
            tasksBtn.onclick = function () {
                var panel = document.getElementById('teamTaskPanel');
                if (!panel) return;
                var show = panel.style.display === 'none';
                panel.style.display = show ? 'flex' : 'none';
                if (show) self.loadTaskBoard(teamId);
            };
        }

        // 上下文压缩按钮
        var compressBtn = document.getElementById('teamCompressBtn');
        if (compressBtn) {
            compressBtn.style.display = 'inline-block';
            var sep = document.getElementById('teamToolSep');
            if (sep) sep.style.display = 'inline-block';
            compressBtn.onclick = function () { self.compressTeam(teamId); };
        }

        ['teamPauseBtn', 'teamResumeBtn', 'teamCancelRunBtn'].forEach(function (id) {
            var btn = document.getElementById(id);
            if (btn) btn.style.display = 'inline-block';
        });
        var runActions = document.getElementById('teamRunActions');
        if (runActions) runActions.style.display = 'flex';
        var pauseBtn = document.getElementById('teamPauseBtn');
        var resumeBtn = document.getElementById('teamResumeBtn');
        var cancelRunBtn = document.getElementById('teamCancelRunBtn');
        if (pauseBtn) pauseBtn.onclick = function () { self.teamRunAction(teamId, 'pause'); };
        if (resumeBtn) resumeBtn.onclick = function () { self.teamRunAction(teamId, 'resume'); };
        if (cancelRunBtn) cancelRunBtn.onclick = function () { self.teamRunAction(teamId, 'cancel'); };

        // 用户评分按钮（对团队整体和队长表现打分）
        var rateBtn = document.getElementById('teamRateBtn');
        if (rateBtn) {
            rateBtn.style.display = 'inline-block';
            rateBtn.onclick = function () { self.showUserRatingModal(teamId); };
        }

        // 加载消息
        await this.refreshTeamChat(teamId);

        // 缓存当前团队信息，供 refreshTeamChat 渲染成员列表
        this._currentTeam = team;

        // 群成员按钮（放在 refreshTeamChat 后面，首次数据已就绪）
        var membersBtn = document.getElementById('teamMembersBtn');
        if (membersBtn) {
            membersBtn.style.display = 'inline-block';
            membersBtn.onclick = function () {
                var panel = document.getElementById('teamMemberPanel');
                if (!panel) return;
                var show = panel.style.display === 'none';
                panel.style.display = show ? 'flex' : 'none';
                // 展开时立即渲染一次，不等待下次轮询
                if (show) self.renderTeamMembers(self._teamChatMembers || [], self._currentTeam);
            };
        }

        // 启动自动刷新
        this._teamChatTimer = setInterval(function () { self.refreshTeamChat(teamId); }, 3000);

        // 监听滚动：到底时自动消除未读提示
        var msgs = document.getElementById('teamChatMessages');
        if (msgs) {
            msgs.onscroll = function () {
                var atBottom = (msgs.scrollHeight - msgs.scrollTop - msgs.clientHeight) < 30;
                if (atBottom) self.hideUnreadBadge();
            };
        }

        // 绑定发送
        var sendBtn = document.getElementById('teamChatSendBtn');
        var input = document.getElementById('teamChatInput');
        if (sendBtn) {
            sendBtn.onclick = function () { self.sendTeamChat(teamId); };
        }

        // 绑定文件上传
        var uploadBtn = document.getElementById('teamUploadBtn');
        var fileInput = document.getElementById('teamFileInput');
        if (uploadBtn && fileInput) {
            uploadBtn.onclick = function () { fileInput.click(); };
            fileInput.onchange = function () {
                self.handleTeamFileSelect(fileInput.files);
                fileInput.value = ''; // 允许重复选择同一文件
            };
        }
        if (input) {
            // 切换团队时清空输入框
            input.value = '';
            input.onkeydown = function (e) {
                if (e.key === 'Enter' && !e.shiftKey) {
                    // @提及弹窗可见时，交给弹窗处理（选中/插入），不发送
                    if (self._atMentionVisible) return;
                    e.preventDefault();
                    self.sendTeamChat(teamId);
                }
            };
            // 移除旧的 @提及监听器，防止切换团队时重复绑定
            if (self._teamInputListener) {
                input.removeEventListener('input', self._teamInputListener);
            }
            if (self._teamKeydownListener) {
                input.removeEventListener('keydown', self._teamKeydownListener);
            }
            self._teamInputListener = function () { self.handleAtMention(input); };
            self._teamKeydownListener = function (e) {
                if (self.handleAtMentionKeydown(e)) { e.preventDefault(); e.stopPropagation(); }
            };
            input.addEventListener('input', self._teamInputListener);
            input.addEventListener('keydown', self._teamKeydownListener);

            // 粘贴图片/文件（剪贴板）
            var pasteHandler = function (e) {
                var items = e.clipboardData && e.clipboardData.items;
                if (!items) return;
                var files = [];
                for (var i = 0; i < items.length; i++) {
                    if (items[i].type && items[i].type.startsWith('image/')) {
                        var f = items[i].getAsFile();
                        if (f) files.push(f);
                    }
                }
                if (files.length > 0) {
                    e.preventDefault();
                    self.handleTeamFileSelect(files);
                }
            };
            // 移除旧粘贴监听，防止切换团队重复绑定
            if (self._teamPasteListener) input.removeEventListener('paste', self._teamPasteListener);
            self._teamPasteListener = pasteHandler;
            input.addEventListener('paste', pasteHandler);

            // 拖拽文件到输入框/消息区
            var dropHandler = function (e) {
                e.preventDefault();
                e.stopPropagation();
                var dt = e.dataTransfer;
                if (!dt || !dt.files || dt.files.length === 0) return;
                self.handleTeamFileSelect(dt.files);
            };
            var dragoverHandler = function (e) { e.preventDefault(); };
            if (self._teamDropListener) input.removeEventListener('drop', self._teamDropListener);
            if (self._teamDragOverListener) input.removeEventListener('dragover', self._teamDragOverListener);
            self._teamDropListener = dropHandler;
            self._teamDragOverListener = dragoverHandler;
            input.addEventListener('drop', dropHandler);
            input.addEventListener('dragover', dragoverHandler);
            input.focus();
        }
    } catch (e) {
        GLaDOSLogger.error('Failed to select team:', e);
    }
};

/**
 * 刷新团队聊天消息。
 */
GLaDOSConsole.prototype.refreshTeamChat = async function (teamId) {
    var self = this;
    try {
        var resp = await this.authFetch('/api/teams/' + encodeURIComponent(teamId) + '/chat');
        if (!resp.ok) return;
        var data = await resp.json();

        // 防止竞态：如果用户在等待期间切换了团队，丢弃过期数据
        if (self._selectedTeamId !== teamId) return;

        // 同步团队成员 ID，确保 @提及 弹窗与最新成员列表一致
        if (data.members) {
            self._teamMemberIds = data.members.map(function (m) { return m.id; });
        }

        // 更新状态栏
        var status = document.getElementById('teamChatStatus');
        if (status) {
            status.textContent = '● 实时 · ' + new Date().toLocaleTimeString('zh-CN');
            status.style.color = 'var(--success)';
        }
        self.updateTeamRunControls(data);

        // 更新左侧未读数
        var totalPending = 0;
        (data.members || []).forEach(function (m) { totalPending += (m.pendingCount || 0); });
        var item = document.querySelector('.team-list-item[data-team-id="' + teamId + '"]');
        if (item) {
            var badge = item.querySelector('.team-item-badge');
            if (totalPending > 0) {
                if (badge) badge.textContent = totalPending;
                else {
                    var nameEl = item.querySelector('.team-item-name');
                    if (nameEl) nameEl.innerHTML += '<span class="team-item-badge pending">' + totalPending + '</span>';
                }
            } else if (badge) {
                badge.remove();
            }
        }

        // 更新群成员侧边栏（缓存数据供点击时立即渲染）
        self._teamChatMembers = data.members || [];
        self.renderTeamMembers(self._teamChatMembers, self._currentTeam);

        // 渲染消息
        var msgs = document.getElementById('teamChatMessages');
        if (!msgs) return;

        var history = data.history || [];
        if (history.length === 0) {
            msgs.innerHTML = '<p class="empty-state">暂无消息，在下方输入框发送第一条群消息吧</p>';
            return;
        }

        // 记录刷新前的消息数和滚动位置
        var prevCount = self._teamChatMsgCount || 0;
        var wasAtBottom = (msgs.scrollHeight - msgs.scrollTop - msgs.clientHeight) < 60;

        // 兜底过滤：移除以 [SKIP]/[跳过] 开头或结尾的消息（后端已过滤，此层为防御性编程）
        history = history.filter(function (h) {
            var c = (h.content || '').trim();
            var cu = c.toUpperCase();
            return !(cu.startsWith('[SKIP]') || cu.endsWith('[SKIP]')
                  || c.startsWith('[跳过]') || c.endsWith('[跳过]'));
        });

        msgs.innerHTML = history.map(function (h) {
            var isUser = (h.direction === 'user');
            var isSystem = (h.direction === 'system');
            var isStreaming = !!h.streamingId;
            var time = new Date(h.timestamp).toLocaleTimeString('zh-CN');

            // 系统消息：居中灰色小字
            if (isSystem) {
                return '<div class="team-msg system-msg">' +
                    '<span class="system-msg-text">' + self.escapeHtml(h.content || '') + '</span>' +
                    '<span class="system-msg-time">' + time + '</span>' +
                    '</div>';
            }

            var cls = isUser ? 'outgoing' : 'incoming';
            if (isStreaming) cls += ' streaming';
            var senderIcon = isUser ? '💬' : '🤖';
            var senderName = isUser ? '我' : h.agentName;

            var renderedContent;
            if (typeof marked !== 'undefined') {
                renderedContent = marked.parse(h.content || '');
            } else {
                renderedContent = self.escapeHtml(h.content || '');
            }

            // 渲染用户消息附带的图片
            var imagesHtml = '';
            if (h.images && h.images.length > 0) {
                imagesHtml = '<div class="team-msg-images">' + h.images.map(function (p) {
                    var src = self.getFileUrl(p);
                    if (!src) return '';
                    return '<img src="' + src + '" loading="lazy" ' +
                        'onclick="app.showImageOverlay(\'' + src + '\')" title="点击查看大图">';
                }).join('') + '</div>';
            }

            return '<div class="team-msg ' + cls + '">' +
                '<div class="msg-sender">' + senderIcon + ' ' + self.escapeHtml(senderName) +
                    (isStreaming ? ' <span class="streaming-dot">●</span>' : '') + '</div>' +
                '<div class="msg-content markdown-body">' + renderedContent + '</div>' +
                imagesHtml +
                '<div class="msg-time">' + time + '</div>' +
                '</div>';
        }).join('');

        self._teamChatMsgCount = history.length;

        // 自动滚动：仅当用户本来就在底部时才滚到底部
        if (wasAtBottom || prevCount === 0) {
            msgs.scrollTop = msgs.scrollHeight;
            self.hideUnreadBadge();
        } else if (history.length > prevCount) {
            // 有新消息但用户不在底部 → 显示未读提示
            self.showUnreadBadge(history.length - prevCount);
        }
    } catch (e) {
        GLaDOSLogger.error('Failed to refresh team chat:', e);
    }
};

/**
 * 发送群聊消息（广播给团队所有成员）。
 */
GLaDOSConsole.prototype.updateTeamRunControls = function (data) {
    var state = String(data.runStatus || 'RUNNING').toUpperCase();
    var busyCount = (data.members || []).filter(function (m) { return m.status === 'busy'; }).length;
    var queueCount = Number(data.queueCount || 0);
    var activeTaskCount = Number(data.activeTaskCount || 0);
    var labels = {
        RUNNING: '● 运行中',
        PAUSED: 'Ⅱ 已暂停',
        CANCELLED: '■ 已取消',
        RECOVERY_REQUIRED: '⚠ 待恢复'
    };
    var status = document.getElementById('teamChatStatus');
    if (status) {
        var detail = state === 'RUNNING'
            ? (' · 任务 ' + activeTaskCount + ' · ' + busyCount + ' 个 Agent 处理中 · 队列 ' + queueCount)
            : (' · 任务 ' + activeTaskCount + ' · 队列 ' + queueCount);
        status.textContent = (labels[state] || state) + detail;
        status.style.color = state === 'RUNNING' ? 'var(--success)'
            : (state === 'RECOVERY_REQUIRED' ? 'var(--warning)' : 'var(--text-secondary)');
        status.title = '运行代际：' + (data.runGeneration || 1);
    }

    var pause = document.getElementById('teamPauseBtn');
    var resume = document.getElementById('teamResumeBtn');
    var cancel = document.getElementById('teamCancelRunBtn');
    if (pause) pause.disabled = state !== 'RUNNING';
    if (resume) resume.disabled = state === 'RUNNING';
    if (cancel) cancel.disabled = state === 'CANCELLED';
};

GLaDOSConsole.prototype.sendTeamChat = async function (teamId) {
    var input = document.getElementById('teamChatInput');
    if (!input) return;
    var content = input.value.trim();
    var pendingFiles = this._teamPendingFiles || [];
    if (!content && pendingFiles.length === 0) return;

    var self = this;

    // 乐观清空输入框：点击发送立即清空，避免等待后端（如团队模式自动调整）时输入框卡住
    input.value = '';
    input.style.height = 'auto';

    // 乐观渲染：立即把用户消息显示到群聊窗口，做到"跟手"。
    // 后端随后 refreshTeamChat 会整段重绘，本消息由服务端同一条记录（handleBroadcast
    // 预记录）无缝取代，不会重复。
    var msgs = document.getElementById('teamChatMessages');
    if (msgs && (content || pendingFiles.length > 0)) {
        var rendered = (typeof marked !== 'undefined') ? marked.parse(content) : self.escapeHtml(content);
        var now = new Date().toLocaleTimeString('zh-CN');
        var optimisticImages = '';
        if (pendingFiles.length > 0) {
            optimisticImages = '<div class="team-msg-images">' + pendingFiles.map(function (f) {
                if (f.type && f.type.startsWith('image/')) {
                    return '<img src="' + f.data + '">';
                }
                return '<span>📄 ' + self.escapeHtml(f.name) + '</span>';
            }).join('') + '</div>';
        }
        // 空状态提示需要先移除，否则消息会排在"暂无消息"下方
        if (msgs.querySelector('.empty-state')) msgs.innerHTML = '';
        msgs.innerHTML += '<div class="team-msg outgoing">' +
            '<div class="msg-sender">💬 我</div>' +
            '<div class="msg-content markdown-body">' + rendered + '</div>' +
            optimisticImages +
            '<div class="msg-time">' + now + '</div></div>';
        msgs.scrollTop = msgs.scrollHeight;
        self.hideUnreadBadge();
    }

    try {
        // 上传待发送文件
        var filePaths = [];
        if (pendingFiles.length > 0) {
            var uploadResp = await this.authFetch('/api/upload', {
                method: 'POST',
                headers: { 'Content-Type': 'application/json' },
                body: JSON.stringify({ images: pendingFiles })
            });
            if (uploadResp.ok) {
                var uploadResult = await uploadResp.json();
                filePaths = uploadResult.files || [];
                // 上传成功即清空待发送附件（避免残留到 broadcast 完成）
                this._teamPendingFiles = [];
                this.renderTeamFilePreview();
            } else {
                this.showToast('文件上传失败', 'error');
            }
        }

        var payload = { message: content };
        if (filePaths.length > 0) payload.images = filePaths;

        var resp = await this.authFetch('/api/teams/' + encodeURIComponent(teamId) + '/broadcast', {
            method: 'POST',
            headers: { 'Content-Type': 'application/json' },
            body: JSON.stringify(payload)
        });
        if (resp.ok) {
            await this.refreshTeamChat(teamId);
        } else {
            this.showToast('发送失败', 'error');
        }
    } catch (e) {
        GLaDOSLogger.error('Failed to send team chat:', e);
        this.showToast('发送失败：' + e.message, 'error');
    }
};

/**
 * 处理团队文件选择：图片压缩、文档读 base64，存入待发送列表。
 */
GLaDOSConsole.prototype.handleTeamFileSelect = async function (files) {
    var self = this;
    this._teamPendingFiles = this._teamPendingFiles || [];
    for (const file of files) {
        if (!this.isSupportedAttachment(file)) {
            this.showToast('不支持的附件类型：' + file.name, 'warning');
            continue;
        }
        if (file.size > 10 * 1024 * 1024) {
            this.showToast('文件 ' + file.name + ' 超过 10MB 限制', 'warning');
            continue;
        }
        try {
            let base64;
            if (file.type && file.type.startsWith('image/')) {
                base64 = await this.compressImage(file);
            } else {
                base64 = await this.readFileAsBase64(file);
            }
            this._teamPendingFiles.push({
                data: base64,
                name: file.name,
                type: file.type || this.getFileTypeFromName(file.name)
            });
        } catch (err) {
            GLaDOSLogger.error('Failed to read file:', err);
        }
    }
    this.renderTeamFilePreview();
};

/** 渲染待发送文件预览 */
GLaDOSConsole.prototype.renderTeamFilePreview = function () {
    var container = document.getElementById('teamFilePreview');
    if (!container) return;
    var self = this;
    var files = this._teamPendingFiles || [];
    if (files.length === 0) {
        container.style.display = 'none';
        container.innerHTML = '';
        return;
    }
    container.style.display = 'flex';
    container.innerHTML = files.map(function (f, idx) {
        var isImage = f.type && f.type.startsWith('image/');
        var thumb = isImage
            ? '<img src="' + f.data + '">'
            : '<span>📄</span>';
        return '<div class="team-file-item">' + thumb +
            '<span>' + self.escapeHtml(f.name) + '</span>' +
            '<span class="team-file-remove" onclick="app.removeTeamFile(' + idx + ')">✕</span>' +
            '</div>';
    }).join('');
};

/** 移除待发送文件 */
GLaDOSConsole.prototype.removeTeamFile = function (idx) {
    if (!this._teamPendingFiles) return;
    this._teamPendingFiles.splice(idx, 1);
    this.renderTeamFilePreview();
};

/**
 * 在群聊右下角显示未读消息提示气泡。
 */
GLaDOSConsole.prototype.showUnreadBadge = function (count) {
    var msgs = document.getElementById('teamChatMessages');
    if (!msgs) return;

    var badge = document.getElementById('teamUnreadBadge');
    if (!badge) {
        badge = document.createElement('div');
        badge.id = 'teamUnreadBadge';
        badge.className = 'team-unread-badge';
        badge.onclick = function () {
            var m = document.getElementById('teamChatMessages');
            if (m) { m.scrollTop = m.scrollHeight; }
            var b = document.getElementById('teamUnreadBadge');
            if (b) b.remove();
        };
        msgs.parentElement.appendChild(badge);
    }
    badge.textContent = count + ' 条新消息 ↓';
    badge.style.display = 'block';
};

GLaDOSConsole.prototype.hideUnreadBadge = function () {
    var badge = document.getElementById('teamUnreadBadge');
    if (badge) badge.remove();
};

/**
 * 隐藏聊天面板，显示 placeholder。
 */
/**
 * 渲染群成员侧边栏。
 */
GLaDOSConsole.prototype.renderTeamMembers = function (members, team) {
    var list = document.getElementById('teamMemberList');
    if (!list) return;

    var self = this;
    var leaderId = team ? (team.leaderId || '') : '';
    list.innerHTML = members.map(function (m) {
        var isLeader = m.id === leaderId;
        var isConfigValid = m.configValid !== false;
        var isOffline = m.status === 'offline';
        var isBusy = m.status === 'busy';
        var statusClass = !isConfigValid ? 'offline' : (isOffline ? 'offline' : (isBusy ? 'busy' : 'idle'));
        var statusTitle = !isConfigValid ? '🚫 配置无效，暂不可用' : (isOffline ? '🔴 离线' : (isBusy ? '🟡 忙碌' : '⚫ 空闲'));
        var queueBadge = (m.queueSize || 0) > 0
            ? '<span class="member-badge">' + m.queueSize + '</span>' : '';

        var stopBtn = isBusy
            ? '<button class="btn-icon member-stop-btn" title="中止执行" onclick="event.stopPropagation();app.stopAgent(\'' + self.escapeJsString(m.id) + '\')" style="margin-left:auto;color:#ef4444;font-size:14px;">⏹️</button>'
            : '';

        var invalidBadge = !isConfigValid
            ? ' <span title="未配置模型或提供商" style="color:#ef4444;font-size:11px;">⚠️</span>' : '';
        var offlineBadge = isOffline
            ? ' <span title="已离线" style="color:#f59e0b;font-size:11px;">⚡</span>' : '';
        var teamScore = (typeof m.teamScore === 'number') ? m.teamScore.toFixed(1) : '--';
        var scoreColor = teamScore === '--' ? 'var(--text-secondary)' :
            (parseFloat(teamScore) >= 8 ? '#22c55e' : (parseFloat(teamScore) >= 6 ? '#f59e0b' : '#ef4444'));

        return '<div class="team-member-item' + (!isConfigValid ? ' member-invalid' : '') + (isOffline ? ' member-offline' : '') + '" ' +
            'onclick="app.viewAgentDetail(\'' + self.escapeJsString(m.id) + '\')" ' +
            'oncontextmenu="app.showMemberContextMenu(event,\'' + self.escapeJsString(m.id) + '\',\'' + self.escapeJsString(m.name) + '\',' + isOffline + ',' + isConfigValid + ')" ' +
            'title="左键查看详情 | 右键菜单">' +
            '<span class="member-status-dot ' + statusClass + '" title="' + statusTitle + '"></span>' +
            '<div class="member-info">' +
            '<div class="member-name">' +
                self.escapeHtml(m.name) +
                (isLeader ? ' <span title="队长">👑</span>' : '') +
                invalidBadge +
                offlineBadge +
                queueBadge +
                ' <span style="font-size:11px;color:' + scoreColor + ';margin-left:2px;" title="队内评分">' + teamScore + '</span>' +
            '</div>' +
            '<div class="member-role">' + statusTitle + '</div>' +
            '</div>' +
            stopBtn +
            '</div>';
    }).join('');
};

/**
 * 显示成员右键菜单（上线/离线）
 */
GLaDOSConsole.prototype.showMemberContextMenu = function (e, agentId, agentName, isOffline, isConfigValid) {
    e.preventDefault();
    // 移除已有菜单
    var existing = document.getElementById('memberContextMenu');
    if (existing) existing.remove();

    if (!isConfigValid) return; // 配置无效的 agent 不显示菜单

    var menu = document.createElement('div');
    menu.id = 'memberContextMenu';
    menu.style.cssText = 'position:fixed;z-index:9999;background:var(--card);border:1px solid var(--border);' +
        'border-radius:8px;box-shadow:0 4px 16px rgba(0,0,0,0.15);padding:4px 0;min-width:140px;' +
        'left:' + e.clientX + 'px;top:' + e.clientY + 'px;';
    menu.innerHTML = isOffline
        ? '<div class="ctx-menu-item" data-action="online" style="padding:8px 16px;cursor:pointer;font-size:13px;' +
            'transition:background 0.1s;" onmouseover="this.style.background=\'var(--bg-dark)\'" ' +
            'onmouseout="this.style.background=\'none\'">🟢 上线</div>'
        : '<div class="ctx-menu-item" data-action="offline" style="padding:8px 16px;cursor:pointer;font-size:13px;' +
            'transition:background 0.1s;" onmouseover="this.style.background=\'var(--bg-dark)\'" ' +
            'onmouseout="this.style.background=\'none\'">🔴 离线</div>';

    var self = this;
    menu.querySelector('.ctx-menu-item').onclick = function () {
        menu.remove();
        self.setAgentOnlineStatus(agentId, agentName, isOffline);
    };
    document.body.appendChild(menu);

    // 点击其他地方关闭菜单
    var closeMenu = function (ev) {
        if (!menu.contains(ev.target)) {
            menu.remove();
            document.removeEventListener('click', closeMenu);
        }
    };
    setTimeout(function () {
        document.addEventListener('click', closeMenu);
    }, 0);
};

/**
 * 切换 agent 在线/离线状态
 */
GLaDOSConsole.prototype.setAgentOnlineStatus = async function (agentId, agentName, isOffline) {
    var self = this;
    var action = isOffline ? 'online' : 'offline';
    try {
        var resp = await this.authFetch('/api/agents/' + encodeURIComponent(agentId) + '/' + action, { method: 'PUT' });
        if (resp.ok) {
            self.showToast(agentName + (isOffline ? ' 已上线' : ' 已离线'), 'success');
        } else {
            var d = await resp.json();
            self.showToast('操作失败：' + (d.error || '未知错误'), 'error');
        }
    } catch (ex) {
        self.showToast('操作失败：' + ex.message, 'error');
    }
};

/**
 * 星级评分控件初始化：悬停预览、点击选定（0.5 步进，0-10 分）。
 */
function initStarRating(ratingId, fillId, scoreId, hiddenId, initial) {
    var rating = document.getElementById(ratingId);
    var fill = document.getElementById(fillId);
    var scoreEl = document.getElementById(scoreId);
    var hidden = document.getElementById(hiddenId);
    if (!rating || !fill || !scoreEl || !hidden) return;

    var roundScore = function (s) {
        return Math.max(0, Math.min(10, Math.round(s * 2) / 2));
    };
    var render = function (s) {
        fill.style.width = (s * 10) + '%';
        scoreEl.textContent = (s % 1 === 0 ? s.toFixed(0) : s.toFixed(1)) + ' 分';
    };
    var scoreFromEvent = function (e) {
        var rect = rating.getBoundingClientRect();
        return roundScore(((e.clientX - rect.left) / rect.width) * 10);
    };
    rating.onmousemove = function (e) { render(scoreFromEvent(e)); };
    rating.onmouseleave = function () { render(parseFloat(hidden.value)); };
    rating.onclick = function (e) {
        var s = scoreFromEvent(e);
        hidden.value = s;
        render(s);
    };
    render(initial);
}

/**
 * 显示用户评分弹窗（团队 + 队长评分，星级点选）
 */
GLaDOSConsole.prototype.showUserRatingModal = function (teamId) {
    var self = this;
    var body = '<div class="team-rating-modal">' +
        '<p style="margin-bottom:14px;">请对本次团队任务完成情况评分，点击星星即可：</p>' +

        '<div class="rating-section">' +
        '<label style="font-weight:600;">团队整体评分</label>' +
        '<div style="margin:6px 0 0;display:flex;align-items:center;gap:12px;">' +
        '<div class="star-rating" id="teamStarRating"><span class="star-bg">★★★★★</span>' +
        '<span class="star-fill" id="teamStarFill">★★★★★</span></div>' +
        '<span class="star-score" id="teamStarScore"></span>' +
        '<input type="hidden" id="userTeamScore" value="7">' +
        '</div>' +
        '<div class="star-hint"><span>很差</span><span>较差</span><span>一般</span><span>良好</span><span>优秀</span></div>' +
        '</div>' +

        '<div class="rating-section">' +
        '<label style="font-weight:600;">队长表现评分</label>' +
        '<div style="margin:6px 0 0;display:flex;align-items:center;gap:12px;">' +
        '<div class="star-rating" id="capStarRating"><span class="star-bg">★★★★★</span>' +
        '<span class="star-fill" id="capStarFill">★★★★★</span></div>' +
        '<span class="star-score" id="capStarScore"></span>' +
        '<input type="hidden" id="userCapScore" value="7">' +
        '</div>' +
        '<div class="star-hint"><span>很差</span><span>较差</span><span>一般</span><span>良好</span><span>优秀</span></div>' +
        '</div>' +

        '<div><label style="font-weight:600;">意见或建议（可选）</label><br>' +
        '<textarea id="userFeedback" rows="3" placeholder="对团队的意见或建议..."></textarea></div>' +
        '</div>';
    this.customDialog({
        title: '📊 用户评分',
        content: body, showConfirm: true, showCancel: true,
        confirmText: '提交评分', cancelText: '取消',
        onConfirm: async function () {
            var teamScore = parseFloat(document.getElementById('userTeamScore').value);
            var capScore = parseFloat(document.getElementById('userCapScore').value);
            var feedback = document.getElementById('userFeedback').value.trim();
            try {
                var r = await self.authFetch('/api/teams/' + encodeURIComponent(teamId) + '/ratings/user', {
                    method: 'POST', headers: { 'Content-Type': 'application/json' },
                    body: JSON.stringify({ teamScore: teamScore, captainScore: capScore, feedback: feedback })
                });
                if (r.ok) self.showToast('评分已提交', 'success');
                else { var d = await r.json(); self.showToast('提交失败：' + (d.error || '未知错误'), 'error'); }
            } catch (ex) { self.showToast('提交失败', 'error'); }
        }
    });
    // 弹窗渲染后初始化星级控件
    setTimeout(function () {
        initStarRating('teamStarRating', 'teamStarFill', 'teamStarScore', 'userTeamScore', 7);
        initStarRating('capStarRating', 'capStarFill', 'capStarScore', 'userCapScore', 7);
    }, 0);
};

/**
 * 显示队长选举结果弹窗
 */
GLaDOSConsole.prototype.showElectionModal = function (teamId) {
    var self = this;
    this.authFetch('/api/teams/' + encodeURIComponent(teamId) + '/elect/status')
        .then(r => r.json()).then(function (data) {
            if (!data.inProgress) return;
            var results = data.results || {};
            var html = '<div style="line-height:1.8;">' +
                '<p style="margin-bottom:12px;font-weight:600;">🗳️ 队长选举投票结果</p>';
            var entries = Object.entries(results);
            if (entries.length === 0) {
                html += '<p style="color:var(--text-secondary);">暂无投票，等待中...</p>';
            } else {
                entries.sort(function (a, b) { return b[1] - a[1]; });
                entries.forEach(function (e) {
                    html += '<div style="padding:8px;margin-bottom:4px;background:var(--bg-dark);border-radius:6px;">' +
                        '<span style="font-weight:600;">' + self.escapeHtml(e[0]) + '</span>' +
                        '<span style="float:right;color:var(--primary);font-weight:600;">' + e[1] + ' 票</span></div>';
                });
            }
            html += '<div style="margin-top:16px;display:flex;gap:8px;justify-content:flex-end;">' +
                '<button class="btn btn-primary btn-sm" id="electConfirmBtn">✅ 确认更换</button>' +
                '<button class="btn btn-secondary btn-sm" id="electRejectBtn">❌ 否决</button></div></div>';
            self.customDialog({
                title: '🗳️ 队长选举',
                content: html, showConfirm: false, showCancel: true, cancelText: '关闭',
                onCancel: function () { self.hideModal(); }
            });
            // 绑定按钮事件
            setTimeout(function () {
                var cfm = document.getElementById('electConfirmBtn');
                var rej = document.getElementById('electRejectBtn');
                if (cfm) cfm.onclick = async function () {
                    await self.authFetch('/api/teams/' + encodeURIComponent(teamId) + '/elect/confirm', { method: 'POST' });
                    self.showToast('队长已更换', 'success'); self.hideModal();
                };
                if (rej) rej.onclick = async function () {
                    await self.authFetch('/api/teams/' + encodeURIComponent(teamId) + '/elect/reject', { method: 'POST' });
                    self.showToast('已否决更换', 'success'); self.hideModal();
                };
            }, 200);
        }).catch(function () {});
};

GLaDOSConsole.prototype.showChatPlaceholder = function () {
    var p = document.getElementById('teamChatPlaceholder');
    var a = document.getElementById('teamChatActive');
    if (p) p.style.display = 'flex';
    if (a) a.style.display = 'none';
    var wb = document.getElementById('teamWorkspaceBtn');
    if (wb) wb.style.display = 'none';
    var cb = document.getElementById('teamCompressBtn');
    if (cb) cb.style.display = 'none';
    ['teamPauseBtn', 'teamResumeBtn', 'teamCancelRunBtn'].forEach(function (id) {
        var btn = document.getElementById(id);
        if (btn) btn.style.display = 'none';
    });
    var runActions = document.getElementById('teamRunActions');
    if (runActions) runActions.style.display = 'none';
    var sep = document.getElementById('teamToolSep');
    if (sep) sep.style.display = 'none';
    var mb = document.getElementById('teamMembersBtn');
    if (mb) mb.style.display = 'none';
    var mp = document.getElementById('teamMemberPanel');
    if (mp) mp.style.display = 'none';
    var tp = document.getElementById('teamTaskPanel');
    if (tp) tp.style.display = 'none';
    var tb = document.getElementById('teamTasksBtn');
    if (tb) tb.style.display = 'none';
    var rb = document.getElementById('teamRateBtn');
    if (rb) rb.style.display = 'none';
    if (this._teamChatTimer) { clearInterval(this._teamChatTimer); this._teamChatTimer = null; }
};

GLaDOSConsole.prototype.teamRunAction = async function (teamId, action) {
    if (action === 'cancel' && !window.confirm('确定取消当前团队运行并清理排队消息吗？')) return;
    try {
        var resp = await this.authFetch('/api/teams/' + encodeURIComponent(teamId) + '/run/' + action,
            { method: 'POST' });
        var data = await resp.json();
        if (!resp.ok) throw new Error(data.error || '团队运行操作失败');
        this.showToast('团队运行状态：' + data.status, 'success');
        await this.refreshTeamChat(teamId);
    } catch (e) {
        this.showToast(e.message || '团队运行操作失败', 'error');
    }
};

// ============================================================
// 团队 CRUD（模态框）
// ============================================================

GLaDOSConsole.prototype.showTeamFormModal = async function (teamId) {
    var isEdit = !!teamId;
    var team = null;
    var allAgents = [];
    var self = this;

    try {
        var resp = await this.authFetch('/api/agents');
        if (resp.ok) { var d = await resp.json(); allAgents = d.agents || []; }
    } catch (e) { /* ignore */ }

    if (isEdit) {
        try {
            var r = await this.authFetch('/api/teams/' + encodeURIComponent(teamId));
            if (r.ok) team = await r.json(); else { this.showToast('获取团队信息失败', 'error'); return; }
        } catch (e) { this.showToast('加载失败', 'error'); return; }
    }

    // 检查 agent 配置是否有效
    var isValidAgent = function (a) {
        return !!(a.model && a.provider);
    };

    var memberIds = team ? (team.memberIds || []) : [];
    var validCount = 0;
    var memberCbs = allAgents.map(function (a) {
        var valid = isValidAgent(a);
        if (valid) validCount++;
        var ck = memberIds.indexOf(a.id) >= 0 ? ' checked' : '';
        var disabled = valid ? '' : ' disabled';
        var warnLabel = valid ? '' : ' <span style="color:#ef4444;font-size:11px;">⚠️ 配置无效</span>';
        return '<label class="member-checkbox-item' + (valid ? '' : ' member-disabled') + '">' +
            '<input type="checkbox" value="' + self.escapeHtml(a.id) + '"' + ck + disabled + '>' +
            '<span>' + self.escapeHtml(a.name) + warnLabel + '</span></label>';
    }).join('') || '<p style="font-size:12px;color:var(--text-secondary);padding:8px;">暂无可用智能体，请先创建</p>';

    var ldOpts = allAgents.map(function (a) {
        var valid = isValidAgent(a);
        var sel = (team && team.leaderId === a.id) ? ' selected' : '';
        var warnLabel = valid ? '' : ' ⚠️ 配置无效';
        return '<option value="' + self.escapeHtml(a.id) + '"' + sel + (valid ? '' : ' disabled') + '>' +
            self.escapeHtml(a.name) + warnLabel + '</option>';
    }).join('');

    var savedMicrokernelWorkers = team ? Math.max(0, Number(team.microkernelWorkerPoolSize) || 0) : 0;
    var savedMicrokernelBudget = team ? Math.max(0, Number(team.microkernelBudgetTokens) || 0) : 0;

    var updateMicrokernelSettingsVisibility = function () {
        var mode = document.getElementById('teamFormHarnessMode');
        var panel = document.getElementById('teamFormMicrokernelSettings');
        if (panel) panel.style.display = mode && mode.value === 'MICROKERNEL' ? '' : 'none';
    };

    var body = '<div class="team-form">' +
        '<div class="team-form-row"><div><label>名称 <span class="optional">*必填</span></label>' +
        '<input type="text" id="teamFormName" value="' + self.escapeHtml(team ? team.name : '') + '" placeholder="例如：开发团队"></div>' +
        '<div><label>队长 <span class="optional">*必填</span></label><select id="teamFormLeader">' + ldOpts + '</select></div></div>' +
        '<div class="team-form-row full"><div><label>描述</label>' +
        '<input type="text" id="teamFormDesc" value="' + self.escapeHtml(team ? (team.description || '') : '') + '" placeholder="一句话描述"></div></div>' +
        '<div class="team-form-row full"><div><label>协同模式</label>' +
        '<select id="teamFormHarnessMode">' +
        '<option value="FOLLOW_SYSTEM"' + (!team || !team.harnessMode || team.harnessMode === 'FOLLOW_SYSTEM' ? ' selected' : '') + '>跟随系统（环境配置）</option>' +
        '<option value="LOOP">循环驱动</option><option value="GRAPH">图执行</option>' +
        '<option value="MICROKERNEL">微内核</option><option value="MULTI_AGENT">多 Agent</option></select></div></div>' +
        '<div class="team-harness-mode-guide" aria-label="协同模式说明">' +
        '<div><strong>跟随系统</strong><span>使用环境配置中的动态选型或固定模式</span></div>' +
        '<div><strong>循环驱动</strong><span>单 Agent 循环处理简单任务</span></div>' +
        '<div><strong>图执行</strong><span>按固定步骤执行确定流程</span></div>' +
        '<div><strong>微内核</strong><span>Worker、审批和预算可控</span></div>' +
        '<div><strong>多 Agent</strong><span>多个专业 Agent 分工协作</span></div>' +
        '</div>' +
        '<div class="team-form-row full team-microkernel-settings" id="teamFormMicrokernelSettings"><div>' +
        '<label>微内核执行参数 <span class="optional">0 表示跟随环境配置</span></label>' +
        '<div class="team-form-row team-microkernel-fields">' +
        '<div><label>Worker 数量</label><input type="number" id="teamFormMicrokernelWorkers" min="0" step="1" value="' + savedMicrokernelWorkers + '" placeholder="0：跟随系统"></div>' +
        '<div><label>Token 限制</label><input type="number" id="teamFormMicrokernelBudget" min="0" step="1" value="' + savedMicrokernelBudget + '" placeholder="0：跟随系统"></div>' +
        '</div></div></div>' +
        '<div class="team-form-row full"><div><label>团队成员</label><div class="member-checkbox-list" id="teamFormMembers">' + memberCbs + '</div></div></div>' +
        '</div>';

    this.customDialog({
        title: isEdit ? '编辑团队' : '创建团队',
        content: body, showConfirm: true, showCancel: true,
        confirmText: isEdit ? '保存' : '创建', cancelText: '取消',
        onConfirm: async function () {
            var sel = [];
            document.querySelectorAll('#teamFormMembers input:checked').forEach(function (c) { sel.push(c.value); });
            var fd = {
                name: document.getElementById('teamFormName').value.trim(),
                description: document.getElementById('teamFormDesc').value.trim(),
                leaderId: document.getElementById('teamFormLeader').value.trim(),
                memberIds: sel,
                harnessMode: document.getElementById('teamFormHarnessMode').value,
                microkernelWorkerPoolSize: Math.max(0, parseInt(document.getElementById('teamFormMicrokernelWorkers').value, 10) || 0),
                microkernelBudgetTokens: Math.max(0, parseInt(document.getElementById('teamFormMicrokernelBudget').value, 10) || 0)
            };
            if (!fd.name) { self.showToast('名称不能为空', 'error'); return; }
            if (!fd.leaderId) { self.showToast('请选择队长', 'error'); return; }
            try {
                var url = teamId ? '/api/teams/' + encodeURIComponent(teamId) : '/api/teams';
                var method = teamId ? 'PUT' : 'POST';
                var r = await self.authFetch(url, { method: method, headers: { 'Content-Type': 'application/json' }, body: JSON.stringify(fd) });
                if (r.ok) {
                    self.showToast(teamId ? '团队已更新' : '团队创建成功', 'success');
                    await self.refreshTeamList();
                    self.hideModal();
                } else {
                    var d = await r.json();
                    self.showToast('保存失败：' + (d.error || '未知错误'), 'error');
                }
            } catch (e) { self.showToast('保存失败：' + e.message, 'error'); }
        }
    });
    setTimeout(function () {
        updateMicrokernelSettingsVisibility();
        document.getElementById('teamFormHarnessMode').addEventListener('change', updateMicrokernelSettingsVisibility);
    }, 0);
};

GLaDOSConsole.prototype.deleteTeam = async function (teamId) {
    var self = this;
    this.showConfirm({
        title: '解散团队',
        body: '<div style="line-height:1.6;">' +
            '<p style="color:var(--text-warning);font-weight:600;">⚠️ 此操作不可逆！</p>' +
            '<p>解散后将<strong>永久删除</strong>以下内容：</p>' +
            '<ul style="padding-left:16px;margin:8px 0;">' +
            '<li>团队群聊的所有历史消息</li>' +
            '<li>团队共享产出目录及其所有文件</li>' +
            '</ul>' +
            '<p>智能体本身不会被删除，仍可在其他团队中使用。</p>' +
            '</div>',
        confirmText: '确认解散', cancelText: '取消', confirmClass: 'btn-danger',
        onConfirm: async function () {
            try {
                var r = await self.authFetch('/api/teams/' + encodeURIComponent(teamId), { method: 'DELETE' });
                if (r.ok) {
                    self.showToast('团队已解散', 'success');
                    if (self._selectedTeamId === teamId) { self._selectedTeamId = null; self.showChatPlaceholder(); }
                    await self.refreshTeamList();
                } else self.showToast('解散失败', 'error');
            } catch (e) { self.showToast('解散失败：' + e.message, 'error'); }
        }
    });
};

// ============================================================
// 团队产出 · 浏览器资源管理器
// ============================================================

/**
 * 打开团队共享产出目录（浏览器资源管理器）。
 */
GLaDOSConsole.prototype.openTeamWorkspace = async function (teamId) {
    var self = this;
    this._wsTeamId = teamId;
    this._wsTeamName = teamId;
    this._wsRoot = '~/.glados/workspace/teams/' + teamId;
    this._wsPath = this._wsRoot;

    // 尝试获取团队名称
    try {
        var resp = await this.authFetch('/api/teams/' + encodeURIComponent(teamId));
        if (resp.ok) {
            var team = await resp.json();
            this._wsTeamName = team.name || teamId;
        }
    } catch (e) { /* ignore */ }

    this.showModal('📁 ' + this.escapeHtml(this._wsTeamName) + ' · 团队产出',
        '<p style="padding:24px;text-align:center;color:var(--text-secondary);">加载中...</p>', null);
    this.setModalLarge(true); // 大弹窗（~86% 屏），关闭时自动还原
    this._modalBlockOutsideClose = true; // 资源管理器仅可点 X 关闭，点击空白不关闭
    this.wsRenderExplorer(this._wsPath);
};

/** 拼接团队路径（统一使用 / 分隔，前端拼接、后端展开） */
GLaDOSConsole.prototype.joinWsPath = function (parent, name) {
    return (parent.replace(/\/+$/, '') + '/' + name).replace(/\/{2,}/g, '/');
};

/** 渲染资源管理器（导航到指定目录） */
GLaDOSConsole.prototype.wsRenderExplorer = async function (targetPath) {
    var self = this;
    this._wsPath = targetPath;
    var body = document.getElementById('modalBody');
    if (!body) return;
    body.innerHTML = '<p style="padding:24px;text-align:center;color:var(--text-secondary);">加载中...</p>';
    try {
        var resp = await self.authFetch('/api/workspace/files?path=' + encodeURIComponent(targetPath));
        var data = await resp.json();
        if (!resp.ok) { body.innerHTML = '<p style="padding:24px;color:var(--text-warning);">加载失败</p>'; return; }
        var files = data.files || [];
        var exists = data.exists !== false;
        body.innerHTML = self.wsBuildExplorerHtml(targetPath, files, exists);
    } catch (e) {
        body.innerHTML = '<p style="padding:24px;color:var(--text-warning);">无法读取：' + self.escapeHtml(e.message) + '</p>';
    }
};

/** 构建资源管理器 HTML（Windows 风格图标网格 + 精简工具栏） */
GLaDOSConsole.prototype.wsBuildExplorerHtml = function (path, files, exists) {
    var self = this;
    var isRoot = (path === this._wsRoot);

    var toolbar =
        '<div class="ws-toolbar">' +
        '<button class="btn btn-sm btn-secondary" onclick="app.wsGoUp()"' + (isRoot ? ' disabled' : '') + '>🔼 上级</button>' +
        '<button class="btn btn-sm btn-secondary" onclick="app.wsRenderExplorer(app._wsPath)">🔄 刷新</button>' +
        '<button class="btn btn-sm btn-secondary" onclick="app.wsCreateFolder()">➕ 新建文件夹</button>' +
        '<button class="btn btn-sm btn-secondary" onclick="app.wsCreateFile()">➕ 新建文件</button>' +
        '<span style="flex:1;"></span>' +
        '<button class="btn btn-sm btn-secondary" onclick="app.openInExplorer(app._wsPath)" title="在系统文件资源管理器中打开当前目录">📂 在资源管理器中打开</button>' +
        '</div>' +
        '<div class="ws-pathbar">📍 ' + self.wsBuildBreadcrumb(path) + '</div>';

    var grid;
    if (!exists) {
        grid = '<p style="font-size:13px;color:var(--text-warning);padding:48px 0;text-align:center;">⚠️ 目录尚未创建，团队产出物将保存在此。</p>';
    } else if (files.length === 0) {
        grid = '<p style="font-size:13px;color:var(--text-secondary);padding:48px 0;text-align:center;">目录为空 — 右键空白处可新建文件夹/文件</p>';
    } else {
        grid = '<div class="ws-grid" oncontextmenu="app.wsShowEmptyMenu(event)" onclick="if(event.target.classList.contains(\'ws-grid\'))app.wsClearSelection()">';
        files.forEach(function (f) {
            var isDir = f.type === 'directory';
            var icon = self.wsFileIcon(f.name, isDir);
            var nm = self.escapeJsString(f.name);
            var meta = isDir ? '' : ' · ' + self.wsFormatSize(f.size) + ' · ' + (f.lastModified ? self.wsFormatTime(f.lastModified) : '');
            grid += '<div class="ws-cell" title="' + self.escapeHtml(f.name + meta) + '" ' +
                'ondblclick="app.wsOpenWsItem(\'' + nm + '\',' + isDir + ')" ' +
                'oncontextmenu="app.wsShowFileMenu(event,{name:\'' + nm + '\',isDir:' + isDir + '})" ' +
                'onclick="app.wsSelectWsCell(this);event.stopPropagation()">' +
                '<div class="ws-cell-icon">' + icon + '</div>' +
                '<div class="ws-cell-name">' + self.escapeHtml(f.name) + '</div>' +
                '</div>';
        });
        grid += '</div>';
    }

    var status = '<div class="ws-statusbar">' + (exists ? files.length + ' 项' : '') +
        ' · 双击打开 · 右键操作</div>';

    return toolbar + grid + status;
};

/** 双击打开（文件夹进入 / 文件预览） */
GLaDOSConsole.prototype.wsOpenWsItem = function (name, isDir) {
    if (isDir) this.wsRenderExplorer(this.joinWsPath(this._wsPath, name));
    else this.wsOpenFile(this._wsPath, name);
};

/** 单击选中单元格 */
GLaDOSConsole.prototype.wsSelectWsCell = function (el) {
    var cells = document.querySelectorAll('.ws-grid .ws-cell.selected');
    cells.forEach(function (c) { c.classList.remove('selected'); });
    el.classList.add('selected');
};

/** 清空选中（点击网格空白处） */
GLaDOSConsole.prototype.wsClearSelection = function () {
    document.querySelectorAll('.ws-grid .ws-cell.selected').forEach(function (c) { c.classList.remove('selected'); });
};

/** 关闭右键菜单的全局监听（点击/右键外部时关闭） */
GLaDOSConsole.prototype.wsCloseCtxOnOutside = function (menu) {
    var close = function (ev) {
        if (!menu.contains(ev.target)) {
            menu.remove();
            document.removeEventListener('mousedown', close);
            document.removeEventListener('contextmenu', close);
        }
    };
    setTimeout(function () {
        document.addEventListener('mousedown', close);
        document.addEventListener('contextmenu', close);
    }, 0);
};

/** 文件/文件夹右键菜单 */
GLaDOSConsole.prototype.wsShowFileMenu = function (e, item) {
    e.preventDefault();
    e.stopPropagation();
    var existing = document.getElementById('wsCtxMenu');
    if (existing) existing.remove();
    var menu = document.createElement('div');
    menu.id = 'wsCtxMenu';
    menu.className = 'ws-ctx-menu';
    menu.style.left = Math.min(e.clientX, window.innerWidth - 170) + 'px';
    menu.style.top = Math.min(e.clientY, window.innerHeight - 220) + 'px';
    var items = item.isDir
        ? [{ label: '📂 打开', act: 'open' }, { label: '✏️ 重命名', act: 'rename' }, { label: '🗑️ 删除', act: 'delete', danger: true }]
        : [{ label: '👁️ 预览', act: 'open' }, { label: '✏️ 编辑', act: 'edit' }, { label: '📝 重命名', act: 'rename' }, { label: '🗑️ 删除', act: 'delete', danger: true }];
    menu.innerHTML = items.map(function (it) {
        return '<div class="ws-ctx-item' + (it.danger ? ' danger' : '') + '" data-act="' + it.act + '">' + it.label + '</div>';
    }).join('');
    document.body.appendChild(menu);
    var self = this;
    menu.querySelectorAll('.ws-ctx-item').forEach(function (el) {
        el.onclick = function () {
            menu.remove();
            var a = el.dataset.act;
            if (a === 'open') self.wsOpenWsItem(item.name, item.isDir);
            else if (a === 'edit') self.wsEditFile(self._wsPath, item.name);
            else if (a === 'rename') self.wsRename(self._wsPath, item.name);
            else if (a === 'delete') self.wsDelete(self._wsPath, item.name, item.isDir);
        };
    });
    self.wsCloseCtxOnOutside(menu);
};

/** 空白处右键菜单（新建/刷新/系统打开/复制路径） */
GLaDOSConsole.prototype.wsShowEmptyMenu = function (e) {
    e.preventDefault();
    var existing = document.getElementById('wsCtxMenu');
    if (existing) existing.remove();
    var menu = document.createElement('div');
    menu.id = 'wsCtxMenu';
    menu.className = 'ws-ctx-menu';
    menu.style.left = Math.min(e.clientX, window.innerWidth - 170) + 'px';
    menu.style.top = Math.min(e.clientY, window.innerHeight - 200) + 'px';
    menu.innerHTML =
        '<div class="ws-ctx-item" data-act="newfolder">📁 新建文件夹</div>' +
        '<div class="ws-ctx-item" data-act="newfile">📄 新建文件</div>' +
        '<div class="ws-ctx-sep"></div>' +
        '<div class="ws-ctx-item" data-act="refresh">🔄 刷新</div>' +
        '<div class="ws-ctx-item" data-act="systemopen">📂 系统打开</div>' +
        '<div class="ws-ctx-item" data-act="copypath">📋 复制路径</div>';
    document.body.appendChild(menu);
    var self = this;
    menu.querySelectorAll('.ws-ctx-item').forEach(function (el) {
        el.onclick = function () {
            menu.remove();
            var a = el.dataset.act;
            if (a === 'newfolder') self.wsCreateFolder();
            else if (a === 'newfile') self.wsCreateFile();
            else if (a === 'refresh') self.wsRenderExplorer(self._wsPath);
            else if (a === 'systemopen') self.openInExplorer(self._wsPath);
            else if (a === 'copypath') {
                navigator.clipboard.writeText(self._wsPath).then(function () { self.showToast('路径已复制', 'success'); });
            }
        };
    });
    self.wsCloseCtxOnOutside(menu);
};

/** 面包屑导航（仅团队根目录及以下可点击） */
GLaDOSConsole.prototype.wsBuildBreadcrumb = function (path) {
    var self = this;
    var parts = path.split('/').filter(function (s) { return s !== ''; });
    var out = '<span style="color:var(--text-secondary);">📍</span> ';
    var acc = '';
    for (var i = 0; i < parts.length; i++) {
        acc = acc === '' ? parts[i] : acc + '/' + parts[i];
        var full = acc.indexOf('~') === 0 ? acc : '~/' + acc;
        var fromRoot = full.startsWith(this._wsRoot);
        if (i < parts.length - 1) {
            if (fromRoot) {
                out += '<a href="javascript:void(0)" onclick="app.wsRenderExplorer(\'' + self.escapeJsString(full) + '\')" style="color:var(--primary);">' + self.escapeHtml(parts[i]) + '</a>';
            } else {
                out += '<span style="color:var(--text-secondary);">' + self.escapeHtml(parts[i]) + '</span>';
            }
            out += '<span style="color:var(--text-secondary);margin:0 3px;">/</span>';
        } else {
            out += '<span style="color:var(--text);font-weight:600;">' + self.escapeHtml(parts[i]) + '</span>';
        }
    }
    return out;
};

/** 上级目录（不高于团队根目录） */
GLaDOSConsole.prototype.wsGoUp = function () {
    var p = this._wsPath.replace(/\/+$/, '');
    var idx = p.lastIndexOf('/');
    if (idx <= 0) return;
    var up = p.substring(0, idx);
    if (up.length < this._wsRoot.length) up = this._wsRoot;
    this.wsRenderExplorer(up);
};

/** 文件图标 */
GLaDOSConsole.prototype.wsFileIcon = function (name, isDir) {
    if (isDir) return '📁';
    var ext = (name.split('.').pop() || '').toLowerCase();
    if (['md', 'markdown'].indexOf(ext) >= 0) return '📝';
    if (['png', 'jpg', 'jpeg', 'gif', 'svg', 'webp', 'ico'].indexOf(ext) >= 0) return '🖼️';
    if (['zip', 'tar', 'gz', 'rar', '7z'].indexOf(ext) >= 0) return '🗜️';
    return '📄';
};

/** 格式化文件大小 */
GLaDOSConsole.prototype.wsFormatSize = function (size) {
    if (!size) return '0 B';
    if (size < 1024) return size + ' B';
    if (size < 1048576) return (size / 1024).toFixed(1) + ' KB';
    if (size < 1073741824) return (size / 1048576).toFixed(1) + ' MB';
    return (size / 1073741824).toFixed(1) + ' GB';
};

/** 格式化修改时间 */
GLaDOSConsole.prototype.wsFormatTime = function (ts) {
    var d = new Date(ts);
    var pad = function (n) { return (n < 10 ? '0' : '') + n; };
    return (d.getMonth() + 1) + '-' + pad(d.getDate()) + ' ' + pad(d.getHours()) + ':' + pad(d.getMinutes());
};

/** 打开文件预览 */
GLaDOSConsole.prototype.wsOpenFile = async function (parent, name) {
    var self = this;
    var path = self.joinWsPath(parent, name);
    try {
        var resp = await self.authFetch('/api/workspace/content?path=' + encodeURIComponent(path));
        var data = await resp.json();
        if (!resp.ok) { self.showToast('读取失败：' + (data.error || ''), 'error'); return; }
        self.wsShowPreview(data, path);
    } catch (e) { self.showToast('读取失败：' + e.message, 'error'); }
};

/** 渲染文件预览（MD 渲染，其他文本 <pre>，二进制提示） */
GLaDOSConsole.prototype.wsShowPreview = function (data, path) {
    var self = this;
    var isText = data.isText !== false;
    var content = data.content || '';
    var name = data.name || '';
    var ext = (name.split('.').pop() || '').toLowerCase();
    var isMd = ['md', 'markdown'].indexOf(ext) >= 0;

    var previewHtml;
    if (!isText) {
        previewHtml = '<p style="padding:40px;text-align:center;color:var(--text-secondary);">⚠️ 二进制文件无法预览</p>';
    } else if (isMd && typeof marked !== 'undefined') {
        previewHtml = '<div class="markdown-body" style="max-height:55vh;overflow:auto;padding:12px;background:var(--bg);border:1px solid var(--border);border-radius:6px;">' + marked.parse(content) + '</div>';
    } else {
        previewHtml = '<pre style="max-height:55vh;overflow:auto;white-space:pre-wrap;word-break:break-all;font-size:12px;padding:12px;background:var(--bg);border:1px solid var(--border);border-radius:6px;">' + self.escapeHtml(content) + '</pre>';
    }

    var html = '<div>' +
        '<div style="display:flex;justify-content:space-between;align-items:center;margin-bottom:10px;">' +
        '<strong>' + self.escapeHtml(name) + '</strong>' +
        '<div>' +
        (isText ? '<button class="btn btn-primary btn-sm" id="wsEditBtn">✏️ 编辑</button> ' : '') +
        '<button class="btn btn-secondary btn-sm" onclick="app.wsRenderExplorer(app._wsPath)">⬅ 返回</button>' +
        '</div></div>' +
        previewHtml + '</div>';

    this.showModal('👁️ ' + this.escapeHtml(name), html, null);
    if (isText) {
        setTimeout(function () {
            var eb = document.getElementById('wsEditBtn');
            if (eb) eb.onclick = function () { self.wsEditContent(path, data); };
        }, 0);
    }
};

/** 打开文件编辑器 */
GLaDOSConsole.prototype.wsEditContent = function (path, data) {
    var self = this;
    var name = data.name || '';
    var initial = data.content || '';
    var html = '<div>' +
        '<div style="display:flex;justify-content:space-between;align-items:center;margin-bottom:8px;">' +
        '<strong>' + self.escapeHtml(name) + '</strong>' +
        '<span style="font-size:11px;color:var(--text-secondary);word-break:break-all;">' + self.escapeHtml(path) + '</span></div>' +
        '<textarea id="wsEditorContent" rows="20" spellcheck="false" style="width:100%;font-family:Consolas,Menlo,monospace;font-size:13px;padding:10px;background:var(--bg);border:1px solid var(--border);border-radius:6px;color:var(--text);resize:vertical;box-sizing:border-box;">' +
        self.escapeHtml(initial) + '</textarea>' +
        '</div>';
    this.showModal('✏️ 编辑 · ' + this.escapeHtml(name), html, async function () {
        var content = document.getElementById('wsEditorContent').value;
        try {
            var r = await self.authFetch('/api/workspace/content', {
                method: 'PUT', headers: { 'Content-Type': 'application/json' },
                body: JSON.stringify({ path: path, content: content })
            });
            if (r.ok) self.showToast('已保存', 'success');
            else { var d = await r.json(); self.showToast('保存失败：' + (d.error || ''), 'error'); }
        } catch (e) { self.showToast('保存失败：' + e.message, 'error'); }
    });
};

/** 快捷编辑文件 */
GLaDOSConsole.prototype.wsEditFile = async function (parent, name) {
    var self = this;
    var path = self.joinWsPath(parent, name);
    try {
        var resp = await self.authFetch('/api/workspace/content?path=' + encodeURIComponent(path));
        var data = await resp.json();
        if (!resp.ok) { self.showToast('读取失败：' + (data.error || ''), 'error'); return; }
        self.wsEditContent(path, data);
    } catch (e) { self.showToast('读取失败：' + e.message, 'error'); }
};

/** 名称输入对话框（独立悬浮层，不影响下方的资源管理器内容） */
GLaDOSConsole.prototype.wsPromptName = function (title, placeholder, onOk) {
    var self = this;
    var overlay = document.createElement('div');
    overlay.style.cssText = 'position:fixed;inset:0;z-index:100000;background:rgba(0,0,0,0.4);display:flex;align-items:center;justify-content:center;';
    overlay.innerHTML =
        '<div style="background:var(--card);border-radius:10px;padding:20px;width:340px;box-shadow:0 8px 32px rgba(0,0,0,0.2);">' +
        '<div style="font-weight:600;margin-bottom:12px;">' + self.escapeHtml(title) + '</div>' +
        '<input id="wsNameInput2" class="form-control" placeholder="' + self.escapeHtml(placeholder) + '" style="width:100%;box-sizing:border-box;">' +
        '<div style="margin-top:14px;display:flex;justify-content:flex-end;gap:8px;">' +
        '<button class="btn btn-secondary btn-sm" id="wsNameCancel">取消</button>' +
        '<button class="btn btn-primary btn-sm" id="wsNameOk">确定</button></div></div>';
    document.body.appendChild(overlay);
    var input = overlay.querySelector('#wsNameInput2');
    input.focus();
    input.select();
    var done = function (ok) {
        var v = ok ? input.value.trim() : '';
        overlay.remove();
        if (v) onOk(v);
    };
    overlay.querySelector('#wsNameOk').onclick = function () { done(true); };
    overlay.querySelector('#wsNameCancel').onclick = function () { done(false); };
    overlay.onclick = function (e) { if (e.target === overlay) done(false); };
    input.onkeydown = function (e) { if (e.key === 'Enter') done(true); if (e.key === 'Escape') done(false); };
};

/** 新建文件夹 */
GLaDOSConsole.prototype.wsCreateFolder = function () {
    var self = this;
    self.wsPromptName('新建文件夹', '文件夹名称', function (name) {
        var path = self.joinWsPath(self._wsPath, name);
        self.authFetch('/api/workspace/mkdir', {
            method: 'POST', headers: { 'Content-Type': 'application/json' },
            body: JSON.stringify({ path: path })
        }).then(function (r) {
            if (r.ok) { self.showToast('已创建', 'success'); self.wsRenderExplorer(self._wsPath); }
            else { r.json().then(function (d) { self.showToast('创建失败：' + (d.error || ''), 'error'); }); }
        });
    });
};

/** 新建文件（空文件并打开编辑器） */
GLaDOSConsole.prototype.wsCreateFile = function () {
    var self = this;
    self.wsPromptName('新建文件', '文件名（如 README.md）', function (name) {
        var path = self.joinWsPath(self._wsPath, name);
        self.authFetch('/api/workspace/content', {
            method: 'PUT', headers: { 'Content-Type': 'application/json' },
            body: JSON.stringify({ path: path, content: '' })
        }).then(function (r) {
            if (r.ok) {
                self.showToast('已创建', 'success');
                self.wsEditContent(path, { name: name, content: '' });
            } else { r.json().then(function (d) { self.showToast('创建失败：' + (d.error || ''), 'error'); }); }
        });
    });
};

/** 重命名 */
GLaDOSConsole.prototype.wsRename = function (parent, name) {
    var self = this;
    var path = self.joinWsPath(parent, name);
    self.wsPromptName('重命名', name, function (newName) {
        if (newName === name) return;
        self.authFetch('/api/workspace/rename', {
            method: 'PUT', headers: { 'Content-Type': 'application/json' },
            body: JSON.stringify({ path: path, newName: newName })
        }).then(function (r) {
            if (r.ok) { self.showToast('已重命名', 'success'); self.wsRenderExplorer(self._wsPath); }
            else { r.json().then(function (d) { self.showToast('重命名失败：' + (d.error || ''), 'error'); }); }
        });
    });
};

/** 删除 */
GLaDOSConsole.prototype.wsDelete = function (parent, name, isDir) {
    var self = this;
    var path = self.joinWsPath(parent, name);
    var msg = isDir
        ? '<p style="color:var(--text-warning);font-weight:600;">⚠️ 将<strong>递归删除</strong>整个文件夹及其内容，不可恢复！</p>'
        : '<p style="color:var(--text-warning);font-weight:600;">⚠️ 将永久删除该文件，不可恢复！</p>';
    this.showConfirm({
        title: '删除 ' + name,
        body: msg,
        confirmText: '确认删除', cancelText: '取消', confirmClass: 'btn-danger',
        onConfirm: function () {
            self.authFetch('/api/workspace/delete', {
                method: 'DELETE', headers: { 'Content-Type': 'application/json' },
                body: JSON.stringify({ path: path })
            }).then(function (r) {
                if (r.ok) { self.showToast('已删除', 'success'); self.wsRenderExplorer(self._wsPath); }
                else { r.json().then(function (d) { self.showToast('删除失败：' + (d.error || ''), 'error'); }); }
            });
        }
    });
};

/**
 * 中止指定 Agent 正在执行的任务。
 */
GLaDOSConsole.prototype.stopAgent = async function (agentId) {
    try {
        var resp = await this.authFetch('/api/agents/' + encodeURIComponent(agentId) + '/abort', { method: 'POST' });
        if (resp.ok) {
            this.showToast('已中止', 'success');
        } else {
            this.showToast('中止失败', 'error');
        }
    } catch (e) {
        this.showToast('中止失败：' + e.message, 'error');
    }
};

/**
 * 加载任务看板。
 */
GLaDOSConsole.prototype.checkAndRefreshTaskBoard = async function (teamId) {
    var self = this;
    try {
        var lastTs = self._taskBoardLastTs || 0;
        var resp = await self.authFetch('/api/teams/' + encodeURIComponent(teamId) +
            '/tasks/since?ts=' + lastTs);
        if (resp.ok) {
            var data = await resp.json();
            if (data.changed) {
                self._taskBoardLastTs = data.lastUpdate;
                self.loadTaskBoard(teamId);
            }
        }
    } catch (e) { /* ignore polling errors */ }
};

GLaDOSConsole.prototype.loadTaskBoard = async function (teamId) {
    var self = this;
    var list = document.getElementById('teamTaskList');
    if (!list) return;
    try {
        var resp = await this.authFetch('/api/teams/' + encodeURIComponent(teamId) + '/tasks');
        if (!resp.ok) { list.innerHTML = '<p style="font-size:12px;color:var(--text-secondary);">加载失败</p>'; return; }
        var data = await resp.json();
        self._taskBoardLastTs = Date.now();
        var tasks = data.tasks || [];
        if (tasks.length === 0) {
            list.innerHTML = '<p style="font-size:12px;color:var(--text-secondary);text-align:center;padding:20px;">暂无任务</p>';
            return;
        }
        var html = '';
        // 分组：进行中 > 等待中 > 已完成
        var active = tasks.filter(function (t) { return t.status === 'IN_PROGRESS'; });
        var pending = tasks.filter(function (t) { return t.status === 'PENDING'; });
        var blocked = tasks.filter(function (t) { return t.status === 'BLOCKED'; });
        // 按时间倒序排列，全部保留（不再截断）
        var cancelled = tasks.filter(function (t) { return t.status === 'CANCELLED'; })
            .sort(function (a, b) { return b.lastActivityAt - a.lastActivityAt; });
        var done = tasks.filter(function (t) { return t.status === 'DONE'; })
            .sort(function (a, b) { return b.lastActivityAt - a.lastActivityAt; });

        var groupId = 0;
        function renderGroup(title, items, icon, collapsed) {
            if (items.length === 0) return '';
            var gid = 'taskGroup' + (groupId++);
            var arrow = collapsed ? '▶' : '▼';
            var bodyStyle = collapsed ? 'display:none;' : '';
            var h = '<div style="margin-bottom:10px;">' +
                '<div style="font-size:11px;font-weight:600;color:var(--text-secondary);margin-bottom:4px;cursor:pointer;" ' +
                'onclick="var b=document.getElementById(\'' + gid + '\');var a=this.querySelector(\'.task-arrow\');if(b.style.display===\'none\'){b.style.display=\'block\';a.textContent=\'▼\'}else{b.style.display=\'none\';a.textContent=\'▶\'}">' +
                '<span class="task-arrow">' + arrow + '</span> ' + icon + ' ' + title + ' (' + items.length + ')</div>' +
                '<div id="' + gid + '" style="' + bodyStyle + '">';
            items.forEach(function (t) {
                // 已完成/已取消的任务是终态，不展示相对时间；仅进行中/等待/阻塞展示"X分钟前"
                var isClosed = (t.status === 'DONE' || t.status === 'CANCELLED');
                var timePart = '';
                if (!isClosed) {
                    var mins = t.lastActivityAt ? Math.floor((Date.now() - t.lastActivityAt) / 60000) : 0;
                    timePart = ' · ' + (mins < 1 ? '刚刚' : mins + ' 分钟前');
                }
                var cardCls = t.status === 'IN_PROGRESS' ? 'task-card-active' : t.status === 'PENDING' ? 'task-card-pending' : t.status === 'BLOCKED' ? 'task-card-blocked' : t.status === 'CANCELLED' ? 'task-card-cancelled' : 'task-card-done';
                var borderColor = t.status === 'IN_PROGRESS' ? 'var(--primary)' : t.status === 'PENDING' ? 'var(--warning)' : t.status === 'BLOCKED' ? '#ef4444' : t.status === 'CANCELLED' ? '#9ca3af' : 'var(--text-secondary)';
                var safeTaskId = self.escapeJsString(t.id || '');
                var safeTeamId = self.escapeJsString(teamId || '');
                h += '<div class="' + cardCls + '" style="padding:6px 8px;margin-bottom:4px;border-radius:4px;font-size:12px;border-left:3px solid ' + borderColor +
                    ';cursor:pointer;" onclick="app.showTaskActions(\'' + safeTeamId + '\',\'' + safeTaskId + '\',\'' + self.escapeJsString(t.status) + '\',\'' + self.escapeJsString(t.title) + '\')">' +
                    '<div style="font-weight:500;">' + self.escapeHtml(t.title.substring(0, 40)) + '</div>' +
                    '<div style="color:var(--text-secondary);margin-top:2px;">' +
                    (t.status === 'IN_PROGRESS' ? '🔄 ' : t.status === 'PENDING' ? '⏳ ' : t.status === 'BLOCKED' ? '🚫 ' : t.status === 'CANCELLED' ? '❌ ' : '✅ ') +
                    self.escapeHtml(t.waitingName || t.assignedName || '') + timePart +
                    '</div></div>';
            });
            h += '</div></div>';
            return h;
        }
        html += renderGroup('进行中', active, '🔄', false);
        html += renderGroup('等待中', pending, '⏳', false);
        html += renderGroup('已阻塞', blocked, '🚫', false);   // 默认展开，需关注
        html += renderGroup('已完成', done, '✅', true);
        html += renderGroup('已取消', cancelled, '❌', true);
        list.innerHTML = html;

        // 打开状态下每 10 秒检查变更并按需刷新
        if (self._taskBoardTimer) clearInterval(self._taskBoardTimer);
        self._taskBoardTimer = setInterval(function () {
            var p = document.getElementById('teamTaskPanel');
            if (p && p.style.display !== 'none') {
                self.checkAndRefreshTaskBoard(teamId);
            } else {
                clearInterval(self._taskBoardTimer);
                self._taskBoardTimer = null;
            }
        }, 10000);
    } catch (e) {
        list.innerHTML = '<p style="font-size:12px;color:var(--text-secondary);">加载失败</p>';
    }
};

/**
 * 显示任务操作菜单。
 */
GLaDOSConsole.prototype.showTaskActions = function (teamId, taskId, status, title) {
    var self = this;
    var buttons = [];
    if (status === 'PENDING') {
        buttons.push({ text: '▶️ 立即执行', action: 'start', cls: 'btn-primary' });
        buttons.push({ text: '❌ 取消任务', action: 'cancel', cls: 'btn-danger' });
    } else if (status === 'IN_PROGRESS') {
        buttons.push({ text: '✅ 标记完成', action: 'done', cls: 'btn-primary' });
        buttons.push({ text: '🚫 标记阻塞', action: 'block', cls: 'btn-warning' });
        buttons.push({ text: '❌ 取消任务', action: 'cancel', cls: 'btn-danger' });
    } else if (status === 'BLOCKED') {
        buttons.push({ text: '▶️ 继续执行', action: 'start', cls: 'btn-primary' });
        buttons.push({ text: '❌ 取消任务', action: 'cancel', cls: 'btn-danger' });
    } else {
        // DONE or CANCELLED
        buttons.push({ text: '🔄 重新执行', action: 'redo', cls: 'btn-primary' });
    }
    var html = '<div style="font-weight:500;margin-bottom:12px;">' + this.escapeHtml(title) + '</div>';
    buttons.forEach(function (b) {
        html += '<button class="btn btn-sm ' + b.cls + '" style="margin:4px;width:100%;" ' +
            'onclick="app.doTaskAction(\'' + self.escapeJsString(teamId) + '\',\'' + self.escapeJsString(taskId) + '\',\'' + self.escapeJsString(b.action) + '\')">' + b.text + '</button>';
    });
    this.showModal('任务操作', html, null);
};

/**
 * 执行任务操作。
 */
GLaDOSConsole.prototype.doTaskAction = async function (teamId, taskId, action) {
    this.hideModal();
    try {
        var resp = await this.authFetch('/api/teams/' + encodeURIComponent(teamId) + '/tasks/' + encodeURIComponent(taskId), {
            method: 'POST',
            headers: { 'Content-Type': 'application/json' },
            body: JSON.stringify({ action: action })
        });
        var data = await resp.json();
        if (resp.ok) {
            this.showToast(data.message || '操作成功', 'success');
            this.loadTaskBoard(teamId);
        } else {
            this.showToast(data.error || '操作失败', 'error');
        }
    } catch (e) {
        this.showToast('操作失败：' + e.message, 'error');
    }
};

/**
 * 手动压缩团队所有成员的上下文。
 */
GLaDOSConsole.prototype.compressTeam = async function (teamId) {
    try {
        var resp = await this.authFetch('/api/teams/' + encodeURIComponent(teamId) + '/compress', { method: 'POST' });
        if (resp.ok) {
            this.showToast('压缩任务已触发', 'success');
        } else {
            this.showToast('压缩失败', 'error');
        }
    } catch (e) {
        this.showToast('压缩失败：' + e.message, 'error');
    }
};
