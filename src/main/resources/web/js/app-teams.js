// GLaDOS Web Console - Teams Module (List + Group Chat)

/**
 * 可内联预览的图片扩展名。
 *
 * 与后端 WorkspaceHandler.PREVIEW_IMAGE_EXTENSIONS 一一对应，改一处必须改两处：
 * 后端才是真正的闸门，这里只决定前端是否走预览分支（不一致的后果是前端请求了
 * 后端会拒的类型，用户看到 415 而不是"无法预览"）。刻意不含 svg——同源内联展示
 * 可执行 XML 等于存储型 XSS 口子。
 */
var WS_PREVIEW_IMAGE_EXTS = ['jpg', 'jpeg', 'png', 'gif', 'webp', 'ico', 'bmp'];

GLaDOSConsole.prototype.loadTeams = async function () {
    var self = this;

    // 预加载智能体列表到 @提及缓存
    this.preloadAtMentionCache();

    // 绑定按钮
    var createBtn = document.getElementById('createTeamBtn');
    if (createBtn) createBtn.onclick = function () { self.showTeamFormModal(null); };

    await this.refreshTeamList();

    // 团队页安全控件：审批/审计入口 + 安全审批轮询（原地可见，无需切主对话）
    this.loadTeamSecurityControls();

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
    var list = document.getElementById('teamList');
    if (!list) return;
    this.renderDataState(list, 'loading');
    try {
        var resp = await this.guardedRequest('teams:list', '/api/teams');
        if (!resp) return;
        var data = await resp.json();
        if (!resp.ok) {
            this.renderDataState(list, this.getHttpState(resp), { detail: await this.getResponseErrorMessage(resp, '团队列表加载失败'), onRetry: () => this.refreshTeamList() });
            return;
        }
        // 当前后端返回 { teams: [...] }；兼容旧版本直接返回数组的接口。
        var teams = Array.isArray(data) ? data : (data && Array.isArray(data.teams) ? data.teams : null);
        if (!teams) {
            this.renderDataState(list, 'error', { detail: '团队列表数据格式不正确', onRetry: () => this.refreshTeamList() });
            return;
        }

        if (teams.length === 0) {
            this.renderDataState(list, 'empty', { emptyTitle: '暂无团队', emptyDetail: '点击“创建”开始建立 AI 团队。' });
            // 清空右侧
            if (this._selectedTeamId) {
                this._selectedTeamId = null;
                this.showChatPlaceholder();
            }
            return;
        }

        list.innerHTML = teams.map(function (t) {
            var sel = self._selectedTeamId === t.id ? ' selected' : '';
            var safeTeamId = self.escapeJsString(t.id || '');
            var pendingBadge = (t._pendingCount > 0)
                ? '<span class="team-item-badge pending">' + t._pendingCount + '</span>'
                : '';
            return '<div class="team-list-item' + sel + '" data-team-id="' + self.escapeHtml(t.id) + '" ' + self.actionAttributes('selectTeam', [t.id]) + '>' +
                '<div class="team-item-name">' + self.escapeHtml(t.name) + pendingBadge + '</div>' +
                '<div class="team-item-meta">' + (t.memberCount || 0) + ' 名成员' +
                (t.leaderId ? ' · 队长: ' + self.escapeHtml(t.leaderId) : '') + '</div>' +
                '<div class="team-item-actions">' +
                '<button class="btn-icon" title="编辑" ' + self.actionAttributes('showTeamFormModal', [t.id], {stopPropagation: true}) + '>✏️</button>' +
                '<button class="btn-icon" title="解散" ' + self.actionAttributes('deleteTeam', [t.id], {stopPropagation: true}) + '>🗑️</button>' +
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
        if (GLaDOSConsole.isCancellation(e)) return;
        GLaDOSLogger.error('Failed to load teams:', e);
        this.renderDataState(list, 'error', { detail: e.message || '团队列表加载失败', onRetry: () => this.refreshTeamList() });
    }
};

/**
 * 选中一个团队，加载其群聊。
 */
GLaDOSConsole.prototype.selectTeam = async function (teamId, silent) {
    var self = this;
    this._selectedTeamId = teamId;

    // 停止旧定时器，清除旧状态
    this.stopTeamChatPolling();
    this.stopTeamTurnStatusRefresh();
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
        if (this._selectedTeamId !== teamId) return;

        // 存储当前团队成员 ID，供 @提及 过滤使用
        this._teamMemberIds = team.memberIds || [];

        // 按当前团队渲染审批/审计入口（每团队独立安全选择，切团队不串值）
        this.renderTeamSecurityControls(teamId);
        this.renderTeamAuditStatus();

        // 隐藏 placeholder，显示聊天面板
        var placeholder = document.getElementById('teamChatPlaceholder');
        var active = document.getElementById('teamChatActive');
        if (placeholder) placeholder.style.display = 'none';
        if (active) active.style.display = 'flex';

        document.getElementById('teamChatTitle').textContent = team.name + ' (' + (team.memberCount || 0) + '人)';
        var planInline = document.getElementById('teamPlanInline');
        if (planInline) {
            var plan = team.engineeringPlan;
            planInline.hidden = !plan;
            planInline.textContent = plan ? '工程计划：' + (plan.stage || 'EXPLORE') + ' · v' + (plan.version || 1) : '';
        }

        // 评分回合状态：区分「已提交 / 待结算 / 已结算」，不把旧累计分冒充最新。
        this.renderTeamScoreRoundStatus(team.scoreRound);

        // 团队产出按钮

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
        if (this._selectedTeamId !== teamId) return;

        // 缓存当前团队信息，供 refreshTeamChat 渲染成员列表
        this._currentTeam = team;

        // 团队面板已激活后再启动状态投影，避免切换团队时短暂展示旧团队数据。
        this.startTeamTurnStatusRefresh(teamId);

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

        // UX-05：选区释放后立即合并被延迟替换的流式消息（否则要等下一次 3s 轮询）。
        if (!this._teamSelectionListenerBound) {
            this._teamSelectionListenerBound = true;
            document.addEventListener('selectionchange', function () {
                if (!self._teamChatDeferredMerge) return;
                var sel = window.getSelection();
                if (!sel || sel.isCollapsed) {
                    self._teamChatDeferredMerge = false;
                    if (self._selectedTeamId) self.refreshTeamChat(self._selectedTeamId);
                }
            });
        }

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
            input.style.height = 'auto';
            input.onkeydown = function (e) {
                if (e.key === 'Enter' && !e.shiftKey && !e.isComposing && e.keyCode !== 229) {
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
            self._teamInputListener = function () {
                input.style.height = 'auto';
                input.style.height = Math.min(input.scrollHeight, 104) + 'px';
                self.handleAtMention(input);
            };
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
        // ARC-02：轮询请求也走 guardedRequest，团队切换/离页时旧响应作废，
        // 不会用上一个团队的数据覆盖当前会话。
        var resp = await this.guardedRequest('teams:chat', '/api/teams/' + encodeURIComponent(teamId) + '/chat');
        if (!resp) return;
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

        // VT-05：评分回合状态随 /chat 轮询刷新（此前只在 selectTeam 里渲染一次）。
        self.renderTeamScoreRoundStatus(data.scoreRound);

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
            self._teamChatRenderedSignature = '';
            self._teamChatMsgCount = 0;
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

        // UX-03：连续系统消息超过 3 条折叠成组（第 4 条起），展开态按组 ID 保留。
        var displayHistory = [];
        var sysRun = [];
        var flushSysRun = function () {
            if (!sysRun.length) return;
            var groupId = 'group-' + (sysRun[0].messageId || '');
            var expanded = self._teamExpandedGroups && self._teamExpandedGroups[groupId];
            if (sysRun.length <= 3) {
                displayHistory.push.apply(displayHistory, sysRun);
            } else if (expanded) {
                // 展开态：展示全部历史，末尾附「收起历史」入口（UX-03）。
                displayHistory.push.apply(displayHistory, sysRun);
                displayHistory.push({
                    messageId: 'collapse-' + groupId,
                    version: 1,
                    direction: 'system-group-collapse',
                    content: '',
                    timestamp: sysRun[sysRun.length - 1].timestamp,
                    groupId: groupId
                });
            } else {
                var latest = sysRun[sysRun.length - 1];
                displayHistory.push({
                    messageId: groupId,
                    version: sysRun.length,
                    direction: 'system-group',
                    content: latest.content,
                    timestamp: latest.timestamp,
                    groupCount: sysRun.length,
                    groupId: groupId
                });
            }
            sysRun = [];
        };
        history.forEach(function (h) {
            if (h.direction === 'system') {
                // UX-03：Agent 回复不打断同一聊天轮次的系统通知累计；
                // 用户消息才视为新轮次边界。新接口若提供 root/generation，后续可进一步按权威轮次分组。
                sysRun.push(h);
            } else if (h.direction === 'agent' || h.direction === 'assistant') {
                // 保留 Agent 消息的相对位置，但不提前 flush 系统通知组。
                displayHistory.push(h);
            } else {
                flushSysRun();
                displayHistory.push(h);
            }
        });
        flushSysRun();

        // UX-05：按稳定 messageId 增量渲染，内容未变时不整段重建，保留选区/滚动/焦点。
        var renderedSignature = displayHistory.map(function (h) {
            return (h.messageId || '') + ':' + (h.version || 0);
        }).join('|');
        if (renderedSignature !== self._teamChatRenderedSignature) {
            var existing = {};
            var existingNodes = msgs.querySelectorAll('[data-message-id]');
            for (var ni = 0; ni < existingNodes.length; ni++) {
                existing[existingNodes[ni].getAttribute('data-message-id')] = existingNodes[ni];
            }
            var seenIds = {};
            var hasOldNoId = false;
            var deferredForSelection = false;
            self._teamChatMessageContent = self._teamChatMessageContent || {};
            displayHistory.forEach(function (h) {
                var mid = h.messageId;
                if (!mid) { hasOldNoId = true; return; }
                seenIds[mid] = true;
                // 记录原始 Markdown，供复制按钮按消息 ID 取用（UX-04）。
                self._teamChatMessageContent[mid] = h.content || '';
                var version = String(h.version || 0);
                var node = existing[mid];
                if (node) {
                    if (node.getAttribute('data-message-version') !== version) {
                        // 选区保护：节点在用户选区中时延迟替换，避免清空选区（UX-05）。
                        if (self._isNodeInSelection(node)) {
                            deferredForSelection = true;
                            return;
                        }
                        // 流式/更新：原地替换该节点（保留其余节点身份）。
                        var replaceTmp = document.createElement('div');
                        replaceTmp.innerHTML = self.buildTeamMessageHtml(h);
                        var replaceNode = replaceTmp.firstChild;
                        replaceNode.setAttribute('data-message-id', mid);
                        replaceNode.setAttribute('data-message-version', version);
                        node.replaceWith(replaceNode);
                    }
                } else {
                    // 新消息：追加到末尾，不触碰既有节点。
                    var addTmp = document.createElement('div');
                    addTmp.innerHTML = self.buildTeamMessageHtml(h);
                    var addNode = addTmp.firstChild;
                    addNode.setAttribute('data-message-id', mid);
                    addNode.setAttribute('data-message-version', version);
                    msgs.appendChild(addNode);
                }
            });
            // 移除已从历史消失的节点（被 SKIP 过滤 / 后端裁剪）。
            var afterNodes = msgs.querySelectorAll('[data-message-id]');
            for (var nj = 0; nj < afterNodes.length; nj++) {
                var nid = afterNodes[nj].getAttribute('data-message-id');
                if (!seenIds[nid]) afterNodes[nj].remove();
            }
            // 兜底：出现无 ID 的旧数据（未迁移）时整段重建，保证最终一致。
            if (hasOldNoId) {
                msgs.innerHTML = displayHistory.map(function (h) { return self.buildTeamMessageHtml(h); }).join('');
            }
            // UX-05：有节点因选区被延迟替换时不推进签名，待选区释放后再合并最新版本；
            // 否则该消息会永久停留在旧正文。
            if (!deferredForSelection) {
                self._teamChatRenderedSignature = renderedSignature;
            }
            self._teamChatDeferredMerge = !!deferredForSelection;
        }

        // 复制按钮走事件委托（绑定一次，增量渲染后仍有效）。
        self.bindTeamMessageCopy();

        self._teamChatMsgCount = displayHistory.length;

        // 自动滚动：仅当用户本来就在底部时才滚到底部
        if (wasAtBottom || prevCount === 0) {
            msgs.scrollTop = msgs.scrollHeight;
            self.hideUnreadBadge();
        } else if (displayHistory.length > prevCount) {
            // 有新消息但用户不在底部 → 显示未读提示
            self.showUnreadBadge(displayHistory.length - prevCount);
        }
    } catch (e) {
        GLaDOSLogger.error('Failed to refresh team chat:', e);
    }
};

/** 生成单条团队消息 HTML（不含 data-message-id，增量渲染时由调用方补充）。 */
GLaDOSConsole.prototype.buildTeamMessageHtml = function (h) {
    var self = this;
    var isUser = (h.direction === 'user');
    var isSystem = (h.direction === 'system');
    var isStreaming = !!h.streamingId;
    var time = new Date(h.timestamp).toLocaleTimeString('zh-CN');

    if (isSystem) {
        return '<div class="team-msg system-msg">' +
            '<span class="system-msg-text">' + self.escapeHtml(h.content || '') + '</span>' +
            '<span class="system-msg-time">' + time + '</span>' +
            '</div>';
    }

    // UX-03：折叠系统通知组——只展示最新一条 + 计数与展开入口。
    if (h.direction === 'system-group') {
        var count = h.groupCount || 0;
        return '<div class="team-msg system-msg team-msg-group" data-group-id="' + self.escapeHtml(h.groupId || '') + '">' +
            '<span class="system-msg-text">' + self.escapeHtml(h.content || '') + '</span>' +
            '<button type="button" class="team-msg-group-toggle" data-expand-group title="展开历史">' +
                '系统通知 ' + count + ' 条 · 展开历史（' + Math.max(0, count - 1) + '）</button>' +
            '<span class="system-msg-time">' + time + '</span>' +
            '</div>';
    }

    // UX-03：展开态的「收起历史」入口。
    if (h.direction === 'system-group-collapse') {
        return '<div class="team-msg system-msg team-msg-group" data-group-id="' + self.escapeHtml(h.groupId || '') + '">' +
            '<button type="button" class="team-msg-group-toggle" data-collapse-group title="收起历史">收起历史</button>' +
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

    var imagesHtml = '';
    if (h.images && h.images.length > 0) {
        imagesHtml = '<div class="team-msg-images">' + h.images.map(function (p) {
            var src = self.getFileUrl(p);
            if (!src) return '';
            return '<img src="' + src + '" loading="lazy" ' +
                self.actionAttributes('showImageOverlay', [src]) + ' title="点击查看大图">';
        }).join('') + '</div>';
    }

    return '<div class="team-msg ' + cls + '">' +
        '<div class="msg-sender">' + senderIcon + ' ' + self.escapeHtml(senderName) +
            (isStreaming ? ' <span class="streaming-dot">●</span>' : '') + '</div>' +
        '<div class="msg-content markdown-body">' + renderedContent + '</div>' +
        imagesHtml +
        '<div class="msg-time">' + time + '</div>' +
        '<button type="button" class="team-msg-copy" data-copy-message title="复制" aria-label="复制消息">⧉</button>' +
        '</div>';
};

/** 绑定一次团队消息复制按钮的事件委托（UX-04）。 */
GLaDOSConsole.prototype.bindTeamMessageCopy = function () {
    if (this._teamMessageCopyBound) return;
    this._teamMessageCopyBound = true;
    var self = this;
    var msgs = document.getElementById('teamChatMessages');
    if (!msgs) return;
    msgs.addEventListener('click', function (event) {
        var target = event.target;
        if (!target || !target.closest) return;
        // UX-03：展开折叠的系统通知组。
        var expandBtn = target.closest('[data-expand-group]');
        if (expandBtn) {
            self._teamExpandedGroups = self._teamExpandedGroups || {};
            var wrap = expandBtn.closest('[data-group-id]');
            var gid = wrap && wrap.getAttribute('data-group-id');
            if (gid) {
                self._teamExpandedGroups[gid] = true;
                var teamId = self._selectedTeamId;
                if (teamId) self.refreshTeamChat(teamId);
            }
            return;
        }
        // UX-03：收起已展开的系统通知组。
        var collapseBtn = target.closest('[data-collapse-group]');
        if (collapseBtn) {
            self._teamExpandedGroups = self._teamExpandedGroups || {};
            var cwrap = collapseBtn.closest('[data-group-id]');
            var cgid = cwrap && cwrap.getAttribute('data-group-id');
            if (cgid) {
                delete self._teamExpandedGroups[cgid];
                var cteamId = self._selectedTeamId;
                if (cteamId) self.refreshTeamChat(cteamId);
            }
            return;
        }
        var btn = target.closest('[data-copy-message]');
        if (!btn) return;
        var node = btn.closest('[data-message-id]');
        var mid = node && node.getAttribute('data-message-id');
        var content = mid && self._teamChatMessageContent ? self._teamChatMessageContent[mid] : null;
        if (content == null) {
            var body = node && node.querySelector('.msg-content');
            content = body ? body.textContent : '';
        }
        self.copyTeamMessageText(content, btn);
    });
};

/** 判断节点是否与当前文本选区相交（UX-05：相交时不替换该节点，保护选区）。 */
GLaDOSConsole.prototype._isNodeInSelection = function (node) {
    var sel = window.getSelection();
    if (!sel || sel.isCollapsed || sel.rangeCount === 0) return false;
    var range = sel.getRangeAt(0);
    if (!range) return false;
    try {
        return range.intersectsNode(node);
    } catch (e) {
        return false;
    }
};

/** 复制消息原始正文；失败时选中文本便于手工复制（UX-04）。 */
GLaDOSConsole.prototype.copyTeamMessageText = async function (text, btn) {
    var ok = false;
    try {
        if (navigator.clipboard && navigator.clipboard.writeText) {
            await navigator.clipboard.writeText(text == null ? '' : text);
            ok = true;
        }
    } catch (e) {
        ok = false;
    }
    if (ok) {
        if (btn) {
            var old = btn.textContent;
            btn.textContent = '✓';
            setTimeout(function () { btn.textContent = old; }, 1200);
        }
        if (typeof this.showToast === 'function') this.showToast('已复制', 'info');
    } else {
        if (typeof this.showToast === 'function') this.showToast('复制失败，请手动选择文本复制', 'error');
        var node = btn && btn.closest('[data-message-id]');
        if (node && window.getSelection) {
            var range = document.createRange();
            range.selectNodeContents(node);
            var sel = window.getSelection();
            sel.removeAllRanges();
            sel.addRange(range);
        }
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

    // 请求级安全快照：在点击/回车时（任何 await 之前）冻结团队审批选择，
    // 上传期间修改菜单不会追溯改变本次请求（TS-03）。
    var securitySelection = this.getTeamSecurityRequestSelection(teamId);
    var clientRequestId = 'req-' + Date.now().toString(36) + '-' + Math.random().toString(36).slice(2, 10);

    // 乐观清空输入框：点击发送立即清空，避免等待后端（如团队模式自动调整）时输入框卡住
    input.value = '';
    input.style.height = 'auto';

    // 不在前端先插入临时消息卡片：服务端 handleBroadcast 会先写入历史，
    // 请求成功后 refreshTeamChat 统一渲染正式记录，避免临时卡片与正式卡片重复。
    // 输入框仍在发送前清空，保留操作的即时反馈；发送失败只提示错误，不留下假消息。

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

        var payload = { message: content, clientRequestId: clientRequestId };
        if (filePaths.length > 0) payload.images = filePaths;
        // 请求级安全快照：仅影响当前团队后续新任务及其派生执行。
        // 已在 sendTeamChat 顶部（await 之前）冻结，此处直接用快照值。
        if (securitySelection) payload.securitySelection = securitySelection;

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

// =========================================================================
// 团队安全选择 + 审计状态（复用主对话 CHAT_SECURITY_MODES 与共享 #modal）
// =========================================================================

GLaDOSConsole.prototype.getTeamSecuritySelection = function (teamId) {
    var defaults = this._chatSecurityDefaults || { approvalMode: 'AUTO', fileAccess: 'WORKSPACE_ONLY' };
    var overrides = (this._teamSecuritySelections || {})[teamId] || {};
    return {
        approvalMode: overrides.approvalMode || defaults.approvalMode,
        fileAccess: overrides.fileAccess || defaults.fileAccess
    };
};

/** 仅返回显式覆盖，让服务端在缺省时解析当时的环境默认，而非前端的旧默认值。 */
GLaDOSConsole.prototype.getTeamSecurityRequestSelection = function (teamId) {
    var overrides = (this._teamSecuritySelections || {})[teamId];
    if (!overrides || (!overrides.approvalMode && !overrides.fileAccess)) return null;
    return Object.assign({}, overrides);
};

GLaDOSConsole.prototype.renderTeamSecurityControls = function (teamId) {
    var trigger = document.getElementById('teamSecurityTrigger');
    var triggerText = document.getElementById('teamSecurityTriggerText');
    var options = document.getElementById('teamSecurityModeOptions');
    var access = document.getElementById('teamSecurityOutsideAccess');
    var note = document.getElementById('teamSecurityConfigNote');
    var warning = document.getElementById('teamSecurityWarning');
    var reset = document.getElementById('teamSecurityReset');
    if (!trigger || !options || !access) return;

    var selected = this.getTeamSecuritySelection(teamId);
    var defaults = this._chatSecurityDefaults || { approvalMode: 'AUTO', fileAccess: 'WORKSPACE_ONLY' };
    var mode = (GLaDOSConsole.CHAT_SECURITY_MODES || {})[selected.approvalMode]
        || { label: '自动' };
    var defaultMode = (GLaDOSConsole.CHAT_SECURITY_MODES || {})[defaults.approvalMode]
        || { label: '自动' };
    var outside = selected.fileAccess === 'HOST_ACCESSIBLE';
    var scope = this.chatScopeLabel ? this.chatScopeLabel(outside, 'short') : (outside ? ' · 可外' : ' · 仅内');
    triggerText.textContent = '审批：' + mode.label + scope;
    trigger.title = '审批：' + mode.label + ' · ' + (outside ? '允许外部' : '仅工作空间')
        + '（环境默认：' + defaultMode.label + '）';
    trigger.setAttribute('aria-label', trigger.title);
    trigger.classList.toggle('is-overridden', selected.fileAccess !== defaults.fileAccess);
    trigger.classList.toggle('is-danger', selected.approvalMode === 'FULL_AUTO');
    access.checked = outside;
    if (note) {
        note.textContent = '环境默认：' + defaultMode.label + ' · '
            + (defaults.fileAccess === 'HOST_ACCESSIBLE' ? '允许工作空间外访问' : '仅工作空间');
    }

    options.innerHTML = Object.entries(GLaDOSConsole.CHAT_SECURITY_MODES || {}).map(function (entry) {
        var value = entry[0], item = entry[1];
        return '<label class="security-mode-option' + (item.danger ? ' is-danger' : '') + '">'
            + '<input type="radio" name="teamSecurityMode" value="' + value + '"'
            + (selected.approvalMode === value ? ' checked' : '') + '>'
            + '<span><strong>' + item.label + (item.danger ? ' · 高风险' : '') + '</strong><small>'
            + item.description + '</small></span></label>';
    }).join('');
    var self = this;
    options.querySelectorAll('input[name="teamSecurityMode"]').forEach(function (input) {
        input.addEventListener('change', function () { self.applyTeamSecurityMode(teamId, input.value); });
    });

    var warnings = [];
    if (selected.approvalMode === 'FULL_AUTO') {
        warnings.push('全自动会放行 AI 与子 Agent 的授权请求，不再逐项弹出授权窗口。身份校验、完整性和系统级硬闸门仍生效。');
    }
    if (selected.fileAccess === 'HOST_ACCESSIBLE') {
        warnings.push('本轮允许文件工具读取工作空间外目录；敏感路径和系统硬闸门仍会拒绝。');
    }
    if (warning) {
        warning.textContent = warnings.join(' ');
        warning.classList.toggle('is-visible', warnings.length > 0);
    }
    if (reset) reset.disabled = !this.getTeamSecurityRequestSelection(teamId);
};

GLaDOSConsole.prototype.applyTeamSecurityMode = async function (teamId, value) {
    var previous = this.getTeamSecuritySelection(teamId).approvalMode;
    if (value !== 'FULL_AUTO') this._teamSecurityFullAutoConfirmed = false;
    if (value === 'FULL_AUTO' && previous !== 'FULL_AUTO') {
        var confirmed = await this.showFullAutoRiskDisclosure('selection');
        if (!confirmed) {
            this.renderTeamSecurityControls(teamId);
            return;
        }
        this._teamSecurityFullAutoConfirmed = true;
    }
    this._teamSecuritySelections = this._teamSecuritySelections || {};
    this._teamSecuritySelections[teamId] = Object.assign({}, this._teamSecuritySelections[teamId] || {}, {
        approvalMode: value
    });
    this.renderTeamSecurityControls(teamId);
};

GLaDOSConsole.prototype.applyTeamSecurityOutsideAccess = function (teamId, enabled) {
    this._teamSecuritySelections = this._teamSecuritySelections || {};
    this._teamSecuritySelections[teamId] = Object.assign({}, this._teamSecuritySelections[teamId] || {}, {
        fileAccess: enabled ? 'HOST_ACCESSIBLE' : 'WORKSPACE_ONLY'
    });
    this.renderTeamSecurityControls(teamId);
};

GLaDOSConsole.prototype.resetTeamSecuritySelection = function (teamId) {
    this._teamSecuritySelections = this._teamSecuritySelections || {};
    delete this._teamSecuritySelections[teamId];
    this._teamSecurityFullAutoConfirmed = false;
    this.renderTeamSecurityControls(teamId);
};

GLaDOSConsole.prototype.closeTeamSecurityPopover = function (returnFocus) {
    var popover = document.getElementById('teamSecurityPopover');
    var trigger = document.getElementById('teamSecurityTrigger');
    if (!popover || popover.hidden) return;
    popover.hidden = true;
    if (trigger) trigger.setAttribute('aria-expanded', 'false');
    if (returnFocus && trigger) trigger.focus();
};

GLaDOSConsole.prototype.openTeamSecurityPopover = function () {
    if (typeof this.dismissEmbeddedGuideForOverlay === 'function') this.dismissEmbeddedGuideForOverlay();
    var popover = document.getElementById('teamSecurityPopover');
    var trigger = document.getElementById('teamSecurityTrigger');
    if (!popover || !trigger) return;
    if (!popover.hidden) { this.closeTeamSecurityPopover(true); return; }
    this.closeTeamAuditPopover(false);
    popover.hidden = false;
    trigger.setAttribute('aria-expanded', 'true');
    // 打开时立即用最近一次授权快照渲染；轮询随后会更新，避免弹层首次打开为空。
    if (Array.isArray(this._teamSecurityGrants)) this.renderTeamSecurityGrants(this._teamSecurityGrants);
    var checked = popover.querySelector('input[name="teamSecurityMode"]:checked');
    if (checked) checked.focus();
};

GLaDOSConsole.prototype.bindTeamSecurityPopover = function () {
    var trigger = document.getElementById('teamSecurityTrigger');
    var popover = document.getElementById('teamSecurityPopover');
    var access = document.getElementById('teamSecurityOutsideAccess');
    var reset = document.getElementById('teamSecurityReset');
    if (!trigger || !popover) return;
    var self = this;
    trigger.onclick = function (event) {
        event.stopPropagation();
        self.openTeamSecurityPopover();
    };
    if (access) access.addEventListener('change', function () {
        var teamId = self._selectedTeamId;
        if (teamId) self.applyTeamSecurityOutsideAccess(teamId, access.checked);
    });
    if (reset) reset.addEventListener('click', function () {
        var teamId = self._selectedTeamId;
        if (teamId) self.resetTeamSecuritySelection(teamId);
        self.closeTeamSecurityPopover(true);
    });
    if (this._teamSecurityPopoverBound) return;
    this._teamSecurityPopoverBound = true;
    document.addEventListener('click', function (event) {
        var currentPopover = document.getElementById('teamSecurityPopover');
        var currentTrigger = document.getElementById('teamSecurityTrigger');
        if (!currentTrigger || !currentPopover || currentPopover.hidden) return;
        var wrap = currentTrigger.closest('.security-trigger-wrap');
        var path = event.composedPath ? event.composedPath() : [];
        if (wrap && path.includes(wrap)) return;
        if (path.includes(currentPopover)) return;
        self.closeTeamSecurityPopover(false);
    });
    document.addEventListener('keydown', function (event) {
        if (event.key === 'Escape') self.closeTeamSecurityPopover(true);
    });
};

GLaDOSConsole.prototype.closeTeamAuditPopover = function (returnFocus) {
    var popover = document.getElementById('teamAuditPopover');
    var trigger = document.getElementById('teamAuditTrigger');
    if (!popover || popover.hidden) return;
    popover.hidden = true;
    if (trigger) trigger.setAttribute('aria-expanded', 'false');
    if (returnFocus && trigger) trigger.focus();
};

GLaDOSConsole.prototype.openTeamAuditPopover = function () {
    if (typeof this.dismissEmbeddedGuideForOverlay === 'function') this.dismissEmbeddedGuideForOverlay();
    var popover = document.getElementById('teamAuditPopover');
    var trigger = document.getElementById('teamAuditTrigger');
    if (!popover || !trigger) return;
    if (!popover.hidden) { this.closeTeamAuditPopover(true); return; }
    this.closeTeamSecurityPopover(false);
    popover.hidden = false;
    trigger.setAttribute('aria-expanded', 'true');
    if (Array.isArray(this._teamActiveAudits) && this._teamActiveAudits.length) {
        this.renderTeamAuditStatus(this._teamActiveAudits, []);
    } else {
        var note = document.getElementById('teamAuditStateNote');
        if (note) {
            note.innerHTML = '<div class="team-audit-detail-loading">操作：正在加载… · 成员：正在加载… · 开始时间：正在加载…</div>';
        }
        // 主动拉取一次当前审计快照，轮询未完成时也能及时填充弹层明细。
        var self = this;
        this.authFetch('/api/security/approvals', { cache: 'no-store' }).then(function (response) {
            if (!response.ok) return null;
            return response.json();
        }).then(function (data) {
            if (!data) return;
            self.renderTeamAuditStatus(data.auditing || [], data.approvals || []);
        }).catch(function () { /* 轮询会继续重试 */ });
    }
};

GLaDOSConsole.prototype.bindTeamAuditPopover = function () {
    var trigger = document.getElementById('teamAuditTrigger');
    var popover = document.getElementById('teamAuditPopover');
    if (!trigger || !popover) return;
    var self = this;
    trigger.onclick = function (event) {
        event.stopPropagation();
        self.openTeamAuditPopover();
    };
    var recordsBtn = document.getElementById('teamAuditRecordsBtn');
    if (recordsBtn) recordsBtn.onclick = function () {
        // 深链到审计记录页，并按当前团队过滤（不混入其他团队）。
        self._securityAuditTeamId = self._selectedTeamId;
        self.closeTeamAuditPopover(false);
        if (typeof self.navigateTo === 'function') self.navigateTo('security-audit');
    };
    if (this._teamAuditPopoverBound) return;
    this._teamAuditPopoverBound = true;
    document.addEventListener('click', function (event) {
        var currentPopover = document.getElementById('teamAuditPopover');
        var currentTrigger = document.getElementById('teamAuditTrigger');
        if (!currentTrigger || !currentPopover || currentPopover.hidden) return;
        var wrap = currentTrigger.closest('.audit-trigger-wrap');
        var path = event.composedPath ? event.composedPath() : [];
        if (wrap && path.includes(wrap)) return;
        if (path.includes(currentPopover)) return;
        self.closeTeamAuditPopover(false);
    });
    document.addEventListener('keydown', function (event) {
        if (event.key === 'Escape') self.closeTeamAuditPopover(true);
    });
};

/** 团队审计状态：按当前团队归属过滤，稳态收进工具栏入口。 */
GLaDOSConsole.prototype.renderTeamAuditStatus = function (auditing, approvals) {
    var teamId = this._selectedTeamId;
    var activeAudits = (auditing || []).filter(function (item) {
        return item && (!teamId || item.teamId === teamId);
    });
    this._teamActiveAudits = activeAudits;
    var pendingApprovals = (approvals || []).filter(function (item) {
        return item && (!teamId || item.teamId === teamId);
    });
    var humanReviews = pendingApprovals.filter(function (item) {
        return item && item.auditAi && (item.auditAi.decision === 'REQUIRE_HUMAN' || item.auditAi.decision === 'DENY');
    }).length;
    var config = this._chatAuditAiConfig || { state: 'loading', enabled: false, model: '' };

    var state = config.state || 'loading';
    var headline = '安全审计 AI：读取中';
    if (activeAudits.length) {
        state = 'auditing';
        headline = activeAudits.length > 1
            ? '安全审计 AI：正在审核 ' + activeAudits.length + ' 个操作'
            : '安全审计 AI：正在审核';
    } else if (humanReviews > 0) {
        state = 'human';
        headline = '安全审计 AI：' + humanReviews + ' 个操作已转人工确认';
    } else if (pendingApprovals.length > 0) {
        // 普通人工待审批（无 AI 结论）也须可发现，不被其他弹窗遮挡而静默（TS-05）。
        state = 'pending';
        headline = '安全审计 AI：' + pendingApprovals.length + ' 项待审批';
    } else if (config.state === 'unavailable') {
        state = 'warning';
        headline = '安全审计 AI：状态未知 · 将按当前审批模式处理';
    } else if (config.enabled && !config.model) {
        state = 'warning';
        headline = '安全审计 AI：已开启但未配置模型 · 审批将转人工确认';
    } else if (config.enabled) {
        state = 'enabled';
        headline = '安全审计 AI：已开启';
    } else if (config.state === 'ready') {
        state = 'disabled';
        headline = '安全审计 AI：未开启';
    }
    var summary = { state: state, headline: headline, auditCount: activeAudits.length, humanCount: humanReviews, pendingCount: pendingApprovals.length };
    this.renderTeamAuditTrigger(summary);
    this.renderTeamAuditPopoverState(summary, activeAudits, pendingApprovals);
    this.renderTeamAuditBanner(summary, activeAudits);
};

GLaDOSConsole.prototype.renderTeamAuditTrigger = function (summary) {
    var trigger = document.getElementById('teamAuditTrigger');
    var text = document.getElementById('teamAuditTriggerText');
    if (!trigger || !text) return;
    var config = this._chatAuditAiConfig || {};
    var label = '读取中';
    var tone = 'idle';
    if (summary.state === 'auditing') {
        label = summary.auditCount > 1 ? '审核 ' + summary.auditCount + ' 项' : '审核中';
        tone = 'busy';
    } else if (summary.state === 'human') {
        label = summary.humanCount + ' 项转人工';
        tone = 'warn';
    } else if (summary.state === 'pending') {
        label = summary.pendingCount + ' 项待审批';
        tone = 'warn';
    } else if (summary.state === 'warning') {
        label = config.enabled && !config.model ? '未配模型' : '状态未知';
        tone = 'warn';
    } else if (summary.state === 'error') {
        // 401/403/断网：显示未知/无权限，不沿用旧「审核中」（TS-04）。
        label = '状态未知';
        tone = 'warn';
    } else if (summary.state === 'enabled') {
        label = '已开启';
        tone = 'ok';
    } else if (summary.state === 'disabled') {
        label = '未开启';
        tone = 'idle';
    }
    text.textContent = '审计：' + label;
    trigger.dataset.tone = tone;
    trigger.title = summary.headline;
    trigger.setAttribute('aria-label', '安全审计 AI：' + label);
};

/** UX-01：输入框上方 AI 审计动态条幅（与主对话同款式，复用其命令胶囊与样式）。 */
GLaDOSConsole.prototype.renderTeamAuditBanner = function (summary, activeAudits) {
    var status = document.getElementById('teamSecurityAuditStatus');
    var body = document.getElementById('teamSecurityAuditStatusBody');
    if (!status || !body) return;
    var state = summary.state;
    var commands = (activeAudits || []).map(function (item) {
        return String((item && item.command) || '').trim();
    }).filter(Boolean);
    var visible = state === 'auditing' || state === 'human' || state === 'warning' || state === 'error';
    status.hidden = !visible;
    status.dataset.state = state;
    if (!visible) return;

    body.textContent = '';
    var line = document.createElement('div');
    line.className = 'security-audit-status-line';
    var label = document.createElement('span');
    label.className = 'security-audit-status-text';
    label.textContent = summary.headline;
    line.appendChild(label);
    if (state === 'auditing' && commands.length === 1 && typeof this.buildAuditInflightCommand === 'function') {
        line.appendChild(this.buildAuditInflightCommand(commands[0]));
    }
    body.appendChild(line);
    if (state === 'auditing' && commands.length > 1) {
        var list = document.createElement('div');
        list.className = 'security-audit-inflight';
        commands.slice(0, 3).forEach(function (command) {
            var row = document.createElement('div');
            row.className = 'security-audit-inflight-row';
            row.appendChild(this.buildAuditInflightCommand(command));
            list.appendChild(row);
        }, this);
        if (commands.length > 3) {
            var more = document.createElement('div');
            more.className = 'security-audit-inflight-more';
            more.textContent = '…等 ' + commands.length + ' 个操作';
            list.appendChild(more);
        }
        body.appendChild(list);
    }
};

GLaDOSConsole.prototype.renderTeamAuditPopoverState = function (summary, activeAudits, pendingApprovals) {
    var note = document.getElementById('teamAuditStateNote');
    if (!note) return;
    var self = this;
    var config = this._chatAuditAiConfig || {};
    var text = '状态：读取中…';
    if (summary.state === 'auditing') {
        text = summary.auditCount > 1 ? '状态：正在审核 ' + summary.auditCount + ' 个操作' : '状态：正在审核';
    } else if (summary.state === 'human') {
        text = '状态：' + summary.humanCount + ' 个操作已转人工确认';
    } else if (summary.state === 'pending') {
        text = '状态：' + summary.pendingCount + ' 项待审批';
    } else if (summary.state === 'warning') {
        text = config.enabled && !config.model ? '状态：已开启但未配置模型' : '状态：未知 · 稍后自动重试';
    } else if (summary.state === 'error') {
        text = '状态：' + (summary.headline || '未知');
    } else if (summary.state === 'enabled') {
        text = config.model ? '状态：已开启 · 模型 ' + config.model : '状态：已开启';
    } else if (summary.state === 'disabled') {
        text = '状态：未开启';
    }
    // TS-06：弹层必须给出可核对的明细——进行中看操作/成员/开始时间，
    // 已出结论（转人工/待审批）看结论与原因。此前只有进行中有明细，
    // 转人工态只报一个数量，用户点开弹层反而看不到任何一条结论。
    var detailHtml = '';
    var audits = Array.isArray(activeAudits) ? activeAudits : [];
    var pending = Array.isArray(pendingApprovals) ? pendingApprovals : [];
    var decisionLabel = typeof self.auditAiDecisionLabel === 'function'
        ? function (d) { return self.auditAiDecisionLabel(d); } : function (d) { return d || ''; };
    var errorLabel = typeof self.auditAiErrorLabel === 'function'
        ? function (c) { return self.auditAiErrorLabel(c); } : function (c) { return c || ''; };
    if (summary.state === 'auditing' && audits.length) {
        var rows = audits.slice(0, 3).map(function (a) {
            var cmd = String((a && a.command) || (a && a.toolId) || '').trim();
            var actor = String((a && (a.actorId || a.memberId || a.agentId)) || '').trim();
            var started = (a && a.startedAt) ? new Date(a.startedAt).toLocaleTimeString('zh-CN') : '';
            var line = '<span class="team-audit-detail-label">操作：</span>' + self.escapeHtml(cmd || '未知操作');
            line += '<span class="team-audit-detail-label">成员：</span>' + self.escapeHtml(actor || '未知成员');
            line += '<span class="team-audit-detail-label">开始时间：</span>' + self.escapeHtml(started || '未知');
            return '<li class="team-audit-detail-row">' + line + '</li>';
        }).join('');
        var more = audits.length > 3
            ? '<li class="team-audit-detail-more">另有 ' + (audits.length - 3) + ' 项</li>' : '';
        detailHtml = '<ul class="team-audit-detail">' + rows + more + '</ul>';
    } else if ((summary.state === 'human' || summary.state === 'pending') && pending.length) {
        var verdictRows = pending.slice(0, 3).map(function (item) {
            var cmd = String((item && (item.command || item.toolId)) || '').trim();
            var actor = String((item && (item.actorId || item.memberId || item.agentId)) || '').trim();
            var audit = (item && item.auditAi) || null;
            // 三种"没有结论"必须区分：审计中 / 审计失败（附原因码）/ 本来就没跑过 AI 审计。
            var verdict;
            if (audit) verdict = decisionLabel(audit.decision);
            else if (item && item.auditPending) verdict = '正在安全审计…';
            else verdict = '暂无 AI 结论，等待人工判断';
            var reason = '';
            if (audit && audit.summary) reason = String(audit.summary);
            else if (audit && audit.errorCode) reason = errorLabel(audit.errorCode);
            var line = '<span class="team-audit-detail-label">操作：</span>' + self.escapeHtml(cmd || '未知操作');
            line += '<span class="team-audit-detail-label">成员：</span>' + self.escapeHtml(actor || '未知成员');
            line += '<span class="team-audit-detail-label">结论：</span>' + self.escapeHtml(verdict);
            if (reason) line += '<span class="team-audit-detail-label">原因：</span>' + self.escapeHtml(reason);
            return '<li class="team-audit-detail-row">' + line + '</li>';
        }).join('');
        var moreVerdicts = pending.length > 3
            ? '<li class="team-audit-detail-more">另有 ' + (pending.length - 3) + ' 项</li>' : '';
        detailHtml = '<ul class="team-audit-detail">' + verdictRows + moreVerdicts + '</ul>';
    } else if (summary.state === 'auditing') {
        detailHtml = '<div class="team-audit-detail-empty">正在等待审计明细刷新…</div>';
    } else {
        detailHtml = '<div class="team-audit-detail-empty">当前没有进行中的团队审计操作</div>';
    }
    note.innerHTML = self.escapeHtml(text) + detailHtml;
};

/** TS-07：团队本轮临时授权列表与撤销入口（按 teamId 过滤，不挂主对话 securityGrantStatus）。 */
/** TS-07：与后端 SecurityApprovalService 的枚举逐一对应，不接受计划外的取值。 */
var GRANT_SCOPES = { ONCE: true, SESSION: true, TURN_DELEGATED: true };
var GRANT_TYPES = { EXACT: true, DIRECTORY: true, COMMAND: true };

/**
 * TS-04：团队授权列表读取失败时的显式状态。
 *
 * <p>此前 grants 只处理成功分支：401/403/5xx 时弹层继续显示上一轮快照，
 * 用户会把已经失效的本轮授权当成仍然生效。这里清掉快照（`:941` 打开弹层
 * 时会拿它回填，留着等于下次打开又把旧值渲染回来）并给出失败原因。</p>
 */
GLaDOSConsole.prototype.renderTeamSecurityGrantsUnavailable = function (reason) {
    this._teamSecurityGrants = null;
    var section = document.getElementById('teamSecurityGrants');
    var list = document.getElementById('teamSecurityGrantList');
    if (!section || !list) return;
    section.hidden = false;
    list.innerHTML = '<p class="team-grant-hint">' +
        this.escapeHtml(reason || '授权列表暂时不可用') + '</p>';
};

GLaDOSConsole.prototype.renderTeamSecurityGrants = function (grants) {
    this._teamSecurityGrants = Array.isArray(grants) ? grants : [];
    var section = document.getElementById('teamSecurityGrants');
    var list = document.getElementById('teamSecurityGrantList');
    if (!section || !list) return;
    var teamId = this._selectedTeamId;
    var now = Date.now();
    var self = this;
    var active = (Array.isArray(grants) ? grants : []).filter(function (g) {
        // TS-07：只认真实形状。scope 与 grantType 都取后端枚举里存在的值
        // （ONCE/SESSION/TURN_DELEGATED × EXACT/DIRECTORY/COMMAND），
        // 不再为夹具专用形状（permission && !scope && !type）或自造的
        // WORKSPACE_WRITE/TEMPORARY 放行——那些值后端永远不会下发，
        // 留着只会让"撤销"按钮出现在并不存在的授权上。
        if (!g || !teamId || (g.teamId || '') !== teamId) return false;
        if (g.revoked === true) return false;
        // 过期以服务端布尔为准；字段缺失（旧接口）才退回本地时间比较。
        if (g.expired === true) return false;
        if (typeof g.expired !== 'boolean') {
            var expiresAt = Number(g.expiresAt || 0);
            if (expiresAt && expiresAt <= now) return false;
        }
        return GRANT_SCOPES[g.scope] === true && GRANT_TYPES[g.grantType] === true;
    });
    if (!active.length) {
        section.hidden = true;
        list.innerHTML = '';
        return;
    }
    section.hidden = false;
    list.innerHTML = active.map(function (g) {
        var grantType = g.grantType || g.type || '';
        var type = grantType === 'DIRECTORY' ? '目录授权' : (grantType === 'COMMAND' ? '受限命令授权' : '临时授权');
        var resource = g.resource || g.permission || '当前工作区';
        var scope = g.capabilityScope || g.permissionScope || (Array.isArray(g.actions) ? g.actions.join('、') : '');
        var grantId = g.grantId || g.id || '';
        return '<div class="team-grant-item">' +
            '<span class="team-grant-copy"><strong>' + self.escapeHtml(type) + '</strong> · ' +
                self.escapeHtml(resource) + ' · ' + self.escapeHtml(scope) + '</span>' +
            '<button type="button" class="btn btn-secondary btn-sm team-grant-revoke" data-grant-id="' +
                self.escapeHtml(grantId) + '">撤销</button></div>';
    }).join('');
    list.querySelectorAll('[data-grant-id]').forEach(function (button) {
        button.onclick = async function () {
            button.disabled = true;
            try {
                var response = await self.authFetch('/api/security/approvals/grants/'
                    + encodeURIComponent(button.dataset.grantId) + '/revoke', { method: 'POST' });
                if (!response.ok) {
                    // TS-07：403/404/5xx 此前被静默吞掉——按钮变灰、列表照旧，
                    // 用户会以为已经撤销。失败必须说出来，并把按钮放开允许重试。
                    self.showToast('撤销失败（HTTP ' + response.status + '），请重试', 'error');
                    button.disabled = false;
                    return;
                }
                var refresh = await self.authFetch('/api/security/approvals/grants', { cache: 'no-store' });
                if (refresh.ok) {
                    self.renderTeamSecurityGrants((await refresh.json()).grants || []);
                    return;
                }
                // 撤销本身成功了，只是列表没能刷新：不能说"失败"，也不能假装列表已更新。
                self.showToast('已撤销，但列表刷新失败，请稍后重试', 'warning');
                button.disabled = false;
            } catch (error) {
                self.showToast('撤销失败：' + ((error && error.message) || '网络错误'), 'error');
                button.disabled = false;
            }
        };
    });
};

/** 团队页加载安全控件并读取环境默认（复用主对话的同步逻辑）。 */
GLaDOSConsole.prototype.loadTeamSecurityControls = async function () {
    this.bindTeamSecurityPopover();
    this.bindTeamAuditPopover();
    if (!this._chatAuditAiConfig) {
        this._chatAuditAiConfig = { state: 'loading', enabled: false, model: '' };
    }
    this.renderTeamSecurityControls(this._selectedTeamId);
    this.renderTeamAuditStatus();
    this.startSecurityApprovalPolling();
    try {
        var response = await this.authFetch('/api/config/agent', { cache: 'no-store' });
        if (!response.ok) throw new Error('HTTP ' + response.status);
        var config = await response.json();
        this.syncChatSecurityConfig(config.security);
        this.renderTeamSecurityControls(this._selectedTeamId);
        this.renderTeamAuditStatus();
    } catch (error) {
        GLaDOSLogger.debug('Team security config lookup failed');
        this._chatAuditAiConfig = { state: 'unavailable', enabled: false, model: '' };
        this.renderTeamAuditStatus();
    }
};

/** 评分回合状态：区分「已提交 / 待结算 / 已结算」，不把旧累计分冒充最新。 */
GLaDOSConsole.prototype.renderTeamScoreRoundStatus = function (round) {
    var el = document.getElementById('teamScoreRoundStatus');
    if (!el) return;
    if (!round || !round.roundId || round.status === 'NONE') {
        el.hidden = true;
        el.textContent = '';
        el.title = '';
        return;
    }
    var text;
    if (round.status === 'OPEN') {
        text = '评分 ' + (round.ratedTargetCount || 0) + '/' + (round.targetCount || 0)
            + ' · 待结算';
    } else if (round.status === 'SETTLED') {
        var reasonLabels = {
            COVERAGE: '评分覆盖条件已满足',
            DEADLINE: '评分截止时间已到',
            USER_RECOMPUTE: '用户补充评分后重新计算'
        };
        var reason = reasonLabels[round.settlementReason];
        text = '评分已结算' + (reason ? '（' + reason + '）' : '');
    } else {
        text = '评分：' + round.status;
    }
    // VT-06：结算后把每成员构成挂在 title（悬停查看），不挤占状态行；
    // 缺失来源 NEUTRAL_MISSING 标「缺分」，权重 0.30/0.30/0.40 见摘要。
    if (round.status === 'SETTLED' && Array.isArray(round.breakdown) && round.breakdown.length) {
        var lines = round.breakdown.map(function (b) {
            return (b.agentName || b.agentId) + ' ' + (b.finalScore != null ? b.finalScore : '')
                + '（绩效 ' + (b.performanceScore != null ? b.performanceScore : '-')
                + ' + 互评 ' + (b.peerScore != null ? b.peerScore : '-')
                + (b.peerScoreSource === 'NEUTRAL_MISSING' ? '·缺分' : '')
                + ' + 权威 ' + (b.authorityScore != null ? b.authorityScore : '-')
                + (b.authorityScoreSource === 'NEUTRAL_MISSING' ? '·缺分' : '') + '）';
        });
        el.title = '结算构成（v' + (round.settlementVersion || 0) + '）：\n' + lines.join('\n');
    } else {
        el.title = '';
    }
    el.textContent = text;
    el.hidden = false;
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
            '<span class="team-file-remove" ' + self.actionAttributes('removeTeamFile', [idx]) + '>✕</span>' +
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
/**
 * UX-06：同一成员的状态有多个入口（侧栏轮询、团队详情、轮次面板）各自拉取，
 * 响应到达顺序不保证。按 statusVersion 择新：收到更旧的快照就退回缓存字段并标记
 * stale，避免旧响应把已经画上去的新状态盖回去（表现为状态/队列深度来回跳变）。
 *
 * <p>缓存键带 teamId：同名 agent 在不同团队是不同成员，不能互相污染。切换团队
 * 时不清缓存——清理反而会让快速来回切换时旧响应重新变成"最新"。</p>
 *
 * @returns {{member: Object, stale: boolean}} member 是择新后的视图，stale 表示本次是回落
 */
GLaDOSConsole.prototype.acceptMemberSnapshot = function (member, teamId) {
    if (!member) return { member: member, stale: false };
    if (!this._memberStatusSnapshots) this._memberStatusSnapshots = {};
    var key = String(teamId == null ? '' : teamId) + ':' + String(member.id || '');
    var version = Number(member.statusVersion);
    // 后端未带版本（旧数据/降级）时无从比较：按最新处理且不写缓存，
    // 否则会把该成员的有效状态永久冻结在旧值上。
    var comparable = isFinite(version);
    var cached = this._memberStatusSnapshots[key];
    if (cached && comparable && isFinite(cached.statusVersion) && version < cached.statusVersion) {
        return {
            member: {
                id: member.id,
                name: member.name,
                isLeader: member.isLeader,
                status: cached.status,
                configValid: cached.configValid,
                queueSize: cached.queueSize,
                pendingCount: cached.pendingCount,
                statusVersion: cached.statusVersion,
                asOf: cached.asOf,
                teamScore: member.teamScore
            },
            stale: true
        };
    }
    if (comparable) {
        this._memberStatusSnapshots[key] = {
            statusVersion: version,
            status: member.status,
            configValid: member.configValid,
            queueSize: member.queueSize,
            pendingCount: member.pendingCount,
            asOf: member.asOf
        };
    }
    return { member: member, stale: false };
};

/** UX-06：成员状态统一投影（侧栏与团队执行面板共用同一规则）。 */
GLaDOSConsole.prototype.projectMemberStatus = function (m, teamId) {
    var accepted = this.acceptMemberSnapshot(m, teamId);
    var snapshot = accepted.member || {};
    var isConfigValid = snapshot.configValid !== false;
    var status = (snapshot.status || 'idle');
    var queue = Number(snapshot.queueSize || snapshot.pendingCount || 0);
    var mainLabel;
    var tone;
    if (!isConfigValid) { mainLabel = '配置无效'; tone = 'offline'; }
    else if (status === 'offline') { mainLabel = '离线'; tone = 'offline'; }
    else if (status === 'busy') { mainLabel = '忙碌'; tone = 'busy'; }
    else { mainLabel = '空闲'; tone = 'idle'; }
    return {
        mainLabel: mainLabel, tone: tone, queueCount: queue,
        // 调用方需要原始字段（名称/评分/操作参数）时读这里，保证与状态同源。
        member: snapshot, stale: accepted.stale, asOf: snapshot.asOf
    };
};

GLaDOSConsole.prototype.renderTeamMembers = function (members, team) {
    var list = document.getElementById('teamMemberList');
    if (!list) return;

    var self = this;
    var leaderId = team ? (team.leaderId || '') : '';
    var teamKey = (team && (team.id || team.teamId)) || this._selectedTeamId || '';
    list.innerHTML = members.map(function (raw) {
        // UX-06：先按 statusVersion 择新，再统一投影；两者必须读同一份视图，
        // 否则会出现「点亮的圆点是新状态、文案还写着旧状态」。
        var proj = self.projectMemberStatus(raw, teamKey);
        var m = proj.member;
        var isLeader = m.id === leaderId;
        var isConfigValid = m.configValid !== false;
        var isOffline = m.status === 'offline';
        var isBusy = m.status === 'busy';
        var statusClass = proj.tone;
        var statusTitle = !isConfigValid ? '🚫 配置无效，暂不可用' : (isOffline ? '🔴 离线' : (isBusy ? '🟡 忙碌' : '⚫ 空闲'));
        // 之前是上次已知快照时，明确写出时间，不让用户以为这就是当下状态。
        var staleNote = proj.stale && proj.asOf
            ? ' · 上次快照 ' + new Date(proj.asOf).toLocaleTimeString() : '';
        var queueBadge = (m.queueSize || 0) > 0
            ? '<span class="member-badge">' + m.queueSize + '</span>' : '';

        var stopBtn = isBusy
            ? '<button class="btn-icon member-stop-btn" title="中止执行" ' + self.actionAttributes('stopAgent', [m.id], {stopPropagation: true}) + ' style="margin-left:auto;color:#ef4444;font-size:14px;">⏹️</button>'
            : '';

        var invalidBadge = !isConfigValid
            ? ' <span title="未配置模型或提供商" style="color:#ef4444;font-size:11px;">⚠️</span>' : '';
        var offlineBadge = isOffline
            ? ' <span title="已离线" style="color:#f59e0b;font-size:11px;">⚡</span>' : '';
        var teamScore = (typeof m.teamScore === 'number') ? m.teamScore.toFixed(1) : '--';
        var scoreColor = teamScore === '--' ? 'var(--text-secondary)' :
            (parseFloat(teamScore) >= 8 ? '#22c55e' : (parseFloat(teamScore) >= 6 ? '#f59e0b' : '#ef4444'));

        return '<div class="team-member-item' + (!isConfigValid ? ' member-invalid' : '') + (isOffline ? ' member-offline' : '') + '" ' +
            self.actionAttributes('viewAgentDetail', [m.id]) + ' ' +
            self.contextActionAttributes('showMemberContextMenu', [m.id, m.name, isOffline, isConfigValid]) + ' ' +
            'title="左键查看详情 | 右键菜单">' +
            '<span class="member-status-dot ' + statusClass + '" title="' + statusTitle + '（状态版本 ' + self.escapeHtml(String(m.statusVersion || 0)) + staleNote + '）"></span>' +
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
        ? '<div class="ctx-menu-item" data-action="online">🟢 上线</div>'
        : '<div class="ctx-menu-item" data-action="offline">🔴 离线</div>';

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
    this.stopTeamTurnStatusRefresh();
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
    this.stopTeamChatPolling();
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
                harnessMode: document.getElementById('teamFormHarnessMode').value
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

    // 标题存下来：预览弹层会把标题改成文件名，返回时必须能改回来（见 wsRenderExplorer）。
    // showModal 用的是 textContent，这里不能再转义一次，否则含 & 的团队名会显示成 &amp;。
    this._wsModalTitle = '📁 ' + this._wsTeamName + ' · 团队产出';
    this.showModal(this._wsModalTitle,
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
    // 从预览返回时标题还停在"👁️ 文件名"上，与回到浏览器的内容对不上，这里改回来。
    var titleEl = document.getElementById('modalTitle');
    if (titleEl && this._wsModalTitle) titleEl.textContent = this._wsModalTitle;
    this.renderDataState(body, 'loading');
    try {
        var resp = await self.authFetch('/api/workspace/files?path=' + encodeURIComponent(targetPath));
        var data = await resp.json();
        if (!resp.ok) {
            self.renderDataState(body, self.getHttpState(resp), { detail: await self.getResponseErrorMessage(resp, '团队产出加载失败'), onRetry: function () { self.wsRenderExplorer(targetPath); } });
            return;
        }
        var files = data.files || [];
        var exists = data.exists !== false;
        if (!files.length && exists) {
            self.renderDataState(body, 'empty', { emptyTitle: '暂无团队产出', emptyDetail: '该目录目前还没有文件。' });
        } else {
            body.innerHTML = self.wsBuildExplorerHtml(targetPath, files, exists);
        }
    } catch (e) {
        self.renderDataState(body, 'error', { detail: e.message || '团队产出加载失败', onRetry: function () { self.wsRenderExplorer(targetPath); } });
    }
};

/** 构建资源管理器 HTML（Windows 风格图标网格 + 精简工具栏） */
GLaDOSConsole.prototype.wsBuildExplorerHtml = function (path, files, exists) {
    var self = this;
    var isRoot = (path === this._wsRoot);

    var toolbar =
        '<div class="ws-toolbar">' +
        '<button class="btn btn-sm btn-secondary" ' + self.actionAttributes('wsGoUp') + (isRoot ? ' disabled' : '') + '>🔼 上级</button>' +
        '<button class="btn btn-sm btn-secondary" ' + self.actionAttributes('wsRenderExplorer', [this._wsPath]) + '>🔄 刷新</button>' +
        '<button class="btn btn-sm btn-secondary" ' + self.actionAttributes('wsCreateFolder') + '>➕ 新建文件夹</button>' +
        '<button class="btn btn-sm btn-secondary" ' + self.actionAttributes('wsCreateFile') + '>➕ 新建文件</button>' +
        '<span style="flex:1;"></span>' +
        '<button class="btn btn-sm btn-secondary" ' + self.actionAttributes('openInExplorer', [this._wsPath]) + ' title="在系统文件资源管理器中打开当前目录">📂 在资源管理器中打开</button>' +
        '</div>' +
        '<div class="ws-pathbar">📍 ' + self.wsBuildBreadcrumb(path) + '</div>';

    var grid;
    if (!exists) {
        grid = '<p style="font-size:13px;color:var(--text-warning);padding:48px 0;text-align:center;">⚠️ 目录尚未创建，团队产出物将保存在此。</p>';
    } else if (files.length === 0) {
        grid = '<p style="font-size:13px;color:var(--text-secondary);padding:48px 0;text-align:center;">目录为空 — 右键空白处可新建文件夹/文件</p>';
    } else {
        grid = '<div class="ws-grid" ' + self.contextActionAttributes('wsShowEmptyMenu') + ' ' + self.actionAttributes('wsClearSelection') + '>';
        files.forEach(function (f) {
            var isDir = f.type === 'directory';
            var icon = self.wsFileIcon(f.name, isDir);
            var nm = self.escapeJsString(f.name);
            var meta = isDir ? '' : ' · ' + self.wsFormatSize(f.size) + ' · ' + (f.lastModified ? self.wsFormatTime(f.lastModified) : '');
            grid += '<div class="ws-cell" title="' + self.escapeHtml(f.name + meta) + '" ' +
                'data-app-dblclick-action="wsOpenWsItem" data-app-dblclick-args="' + self.actionArgsValue([f.name, isDir]) + '" ' +
                self.contextActionAttributes('wsShowFileMenu', [{name: f.name, isDir: isDir}]) + ' ' +
                self.actionAttributes('wsSelectWsCell', [], {stopPropagation: true}) + '>' +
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
                out += '<a href="#" ' + self.actionAttributes('wsRenderExplorer', [full]) + ' style="color:var(--primary);">' + self.escapeHtml(parts[i]) + '</a>';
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

/**
 * 预览用的原始字节地址。
 *
 * 走 <img>/<iframe> 的 src，不能带 Authorization 头——会话是 HttpOnly Cookie，
 * 同源子资源请求会自动带上，因此这里不需要（也无法）走 authFetch。
 */
GLaDOSConsole.prototype.wsRawUrl = function (path) {
    return '/api/workspace/raw?path=' + encodeURIComponent(path);
};

/** 文件图标 */
GLaDOSConsole.prototype.wsFileIcon = function (name, isDir) {
    if (isDir) return '📁';
    var ext = (name.split('.').pop() || '').toLowerCase();
    if (['md', 'markdown'].indexOf(ext) >= 0) return '📝';
    if (WS_PREVIEW_IMAGE_EXTS.concat(['svg']).indexOf(ext) >= 0) return '🖼️';
    if (ext === 'pdf') return '📕';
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
    var isImage = WS_PREVIEW_IMAGE_EXTS.indexOf(ext) >= 0;
    var isPdf = ext === 'pdf';
    var isHtmlSvg = ['html', 'htm', 'svg'].indexOf(ext) >= 0;

    var previewHtml;
    if (isImage) {
        // 图片与 PDF 走 /api/workspace/raw：content 路由对二进制不下发字节，拿不到数据。
        previewHtml = '<div class="ws-preview-media">' +
            '<img class="ws-preview-image" src="' + self.escapeHtml(self.wsRawUrl(path)) + '"' +
            ' alt="' + self.escapeHtml(name) + '"></div>';
    } else if (isPdf) {
        previewHtml = '<iframe class="ws-preview-pdf" src="' + self.escapeHtml(self.wsRawUrl(path)) + '"' +
            ' title="' + self.escapeHtml(name) + '"></iframe>';
    } else if (!isText) {
        previewHtml = '<p style="padding:40px;text-align:center;color:var(--text-secondary);">⚠️ 二进制文件无法预览</p>';
    } else if (isHtmlSvg) {
        // HTML/SVG 出于安全原因不渲染、也不显示源码（与主对话 previewWorkspaceFile 策略一致）。
        previewHtml = '<p style="padding:40px;text-align:center;color:var(--text-secondary);">⚠️ 出于安全原因，该格式不支持在线预览。</p>';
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
        '<button class="btn btn-secondary btn-sm" ' + self.actionAttributes('wsRenderExplorer', [this._wsPath]) + '>⬅ 返回</button>' +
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
        var resp = await self.guardedRequest('teams:taskBoard',
            '/api/teams/' + encodeURIComponent(teamId) + '/tasks/since?ts=' + lastTs);
        if (!resp) return;
        if (resp.ok) {
            var data = await resp.json();
            if (data.changed) {
                self._taskBoardLastTs = data.lastUpdate;
                self.loadTaskBoard(teamId);
            }
        }
    } catch (e) { /* ignore polling errors */ }
};

/**
 * 停掉团队聊天的 3 秒轮询（V-07）。离开团队页或切换团队时调用；
 * 不停止会让已卸载页面的 DOM 查询空转，并在返回后叠加多个定时器。
 */
GLaDOSConsole.prototype.stopTeamChatPolling = function () {
    if (this._teamChatTimer) { clearInterval(this._teamChatTimer); this._teamChatTimer = null; }
};

/** 停掉任务看板的 10 秒轮询（V-07）。 */
GLaDOSConsole.prototype.stopTeamTaskBoardPolling = function () {
    if (this._taskBoardTimer) { clearInterval(this._taskBoardTimer); this._taskBoardTimer = null; }
};

/** Open the task board from the team execution status panel. */
GLaDOSConsole.prototype.openTeamTaskBoard = function (teamId) {
    if (!teamId || this._selectedTeamId !== teamId) return;
    var panel = document.getElementById('teamTaskPanel');
    if (!panel) return;
    panel.style.display = 'flex';
    this.loadTaskBoard(teamId);
};

GLaDOSConsole.prototype.loadTaskBoard = async function (teamId) {
    var self = this;
    var list = document.getElementById('teamTaskList');
    if (!list) return;
    if (self._taskBoardTeamId !== teamId) {
        self._taskBoardTeamId = teamId;
        self._taskBoardSignature = null;
        list.dataset.taskBoardLoaded = 'false';
        list.removeAttribute('title');
    }
    // Polling must preserve the last stable DOM. A loading replacement here
    // caused the visible content -> loading -> content flicker every 10s.
    var hasStableData = list.dataset.taskBoardLoaded === 'true';
    if (!hasStableData) self.renderDataState(list, 'loading');
    try {
        var resp = await this.authFetch('/api/teams/' + encodeURIComponent(teamId) + '/tasks');
        if (!resp.ok) {
            self.renderDataState(list, self.getHttpState(resp), { detail: await self.getResponseErrorMessage(resp, '任务看板加载失败'), onRetry: function () { self.loadTaskBoard(teamId); } });
            return;
        }
        var data = await resp.json();
        self._taskBoardLastTs = Date.now();
        self.renderEngineeringPlanSummary(data.plan);
        var tasks = data.tasks || [];
        var nextSignature = JSON.stringify({ plan: data.plan || null, tasks: tasks });
        if (hasStableData && self._taskBoardSignature === nextSignature) return;
        self._taskBoardSignature = nextSignature;
        var currentPlanVersion = data.plan ? Number(data.plan.version || 0) : 0;
        if (tasks.length === 0) {
            self.renderDataState(list, 'empty', { emptyTitle: '暂无任务', emptyDetail: '团队任务会显示在这里。' });
            list.dataset.taskBoardLoaded = 'true';
            return;
        }
        var html = '';
        // 分组：进行中 > 等待中 > 已完成
        var active = tasks.filter(function (t) { return t.status === 'IN_PROGRESS' || t.status === 'VERIFYING'; });
        var pending = tasks.filter(function (t) { return t.status === 'PENDING' || t.status === 'READY'; });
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
                self.actionAttributes('toggle-task-group') + ' data-app-target="' + gid + '">' +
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
                var cardCls = t.status === 'IN_PROGRESS' || t.status === 'VERIFYING' ? 'task-card-active' : t.status === 'PENDING' || t.status === 'READY' ? 'task-card-pending' : t.status === 'BLOCKED' ? 'task-card-blocked' : t.status === 'CANCELLED' ? 'task-card-cancelled' : 'task-card-done';
                var borderColor = t.status === 'IN_PROGRESS' || t.status === 'VERIFYING' ? 'var(--primary)' : t.status === 'PENDING' || t.status === 'READY' ? 'var(--warning)' : t.status === 'BLOCKED' ? '#ef4444' : t.status === 'CANCELLED' ? '#9ca3af' : 'var(--text-secondary)';
                var safeTaskId = self.escapeJsString(t.id || '');
                var safeTeamId = self.escapeJsString(teamId || '');
                var children = Array.isArray(t.subagents) ? t.subagents : [];
                var childActive = children.filter(function (child) { return ['QUEUED', 'STARTING', 'RUNNING', 'CANCELLING', 'TIMING_OUT'].indexOf(child.state) >= 0; }).length;
                var childFailed = children.filter(function (child) { return ['FAILED', 'TIMED_OUT', 'RECOVERY_REQUIRED'].indexOf(child.state) >= 0; }).length;
                var childStale = currentPlanVersion > 0 && children.some(function (child) {
                    return Number(child.planVersion || 0) !== currentPlanVersion;
                });
                var childPart = children.length ? '<div class="task-card-subagents" aria-label="子代理执行摘要">' +
                    '子代理 ' + children.length + ' 个 · ' + (childActive ? childActive + ' 个执行中' : '无执行中') +
                    (childFailed ? ' · ' + childFailed + ' 个阻塞/失败' : '') +
                    (childStale ? ' · 计划版本已过期' : '') + '</div>' : '';
                h += '<div class="' + cardCls + '" style="padding:6px 8px;margin-bottom:4px;border-radius:4px;font-size:12px;border-left:3px solid ' + borderColor +
                    ';cursor:pointer;" ' + self.actionAttributes('showTaskActions', [teamId, t.id, t.status, t.title]) + '>' +
                    '<div style="font-weight:500;">' + self.escapeHtml(t.title.substring(0, 40)) + '</div>' +
                    '<div style="color:var(--text-secondary);margin-top:2px;">' +
                    (t.status === 'IN_PROGRESS' ? '🔄 ' : t.status === 'VERIFYING' ? '🔎 ' : t.status === 'PENDING' || t.status === 'READY' ? '⏳ ' : t.status === 'BLOCKED' ? '🚫 ' : t.status === 'CANCELLED' ? '❌ ' : '✅ ') +
                    self.escapeHtml(t.waitingName || t.assignedName || '') + timePart + childPart +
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
        list.dataset.taskBoardLoaded = 'true';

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
        if (hasStableData) {
            list.dataset.taskBoardRefreshError = 'true';
            list.title = e.message || '任务看板刷新失败，正在保留上次结果';
        } else {
            self.renderDataState(list, 'error', { detail: e.message || '任务看板加载失败', onRetry: function () { self.loadTaskBoard(teamId); } });
        }
    }
};

GLaDOSConsole.prototype.renderEngineeringPlanSummary = function (plan) {
    var summary = document.getElementById('teamPlanSummary');
    if (!summary) return;
    if (!plan || !plan.goal) { summary.hidden = true; summary.innerHTML = ''; return; }
    var stages = ['EXPLORE', 'PLAN', 'EXECUTE', 'VERIFY', 'DELIVER'];
    var labels = { EXPLORE: '调研', PLAN: '计划', EXECUTE: '执行', VERIFY: '验证', DELIVER: '交付' };
    var current = stages.indexOf(String(plan.stage || 'EXPLORE').toUpperCase());
    summary.hidden = false;
    summary.innerHTML = '<strong>' + this.escapeHtml(plan.goal) + '</strong>' +
        '<span>阶段：' + stages.map(function (stage, index) {
            return '<b class="' + (index <= current ? 'is-current' : '') + '">' + labels[stage] + '</b>';
        }).join(' → ') + '</span>' +
        '<span>授权：' + this.escapeHtml(plan.approvalPreset || 'DEFAULT_APPROVAL') +
        ' · 计划 v' + Number(plan.version || 1) +
        (plan.budgetTokens ? ' · 预算 ' + Number(plan.budgetTokens).toLocaleString() + ' Token' : '') + '</span>' +
        (plan.evidence && Object.keys(plan.evidence).length
            ? '<span>验证证据：' + Object.keys(plan.evidence).length + ' 项</span>' : '');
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
    } else if (status === 'VERIFYING') {
        var evidenceId = 'verifyEvidence' + String(taskId).replace(/[^a-zA-Z0-9_-]/g, '');
        this.showModal('提交验证证据',
            '<div class="task-verification-form" id="' + evidenceId + '">' +
            '<p class="form-hint">工程任务必须记录实际验证过程，不能只提交“已完成”。</p>' +
            '<label>验证命令<input class="form-control" data-evidence="verificationCommand" placeholder="例如 mvn test -q"></label>' +
            '<label>退出码<input class="form-control" data-evidence="verificationExitCode" inputmode="numeric" value="0"></label>' +
            '<label>环境<input class="form-control" data-evidence="verificationEnvironment" placeholder="例如 macOS 14 / JDK 21"></label>' +
            '<label>Commit<input class="form-control" data-evidence="verificationCommit" placeholder="例如 abc1234"></label>' +
            '<label>测试摘要<textarea class="form-control" data-evidence="verificationSummary" rows="3"></textarea></label>' +
            '<button class="btn btn-primary" style="margin-top:10px;width:100%;" ' + self.actionAttributes('submitTaskVerification', [teamId, taskId, evidenceId]) + '>记录验证并完成</button>' +
            '</div>', null);
        return;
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
            self.actionAttributes('doTaskAction', [teamId, taskId, b.action]) + '>' + b.text + '</button>';
    });
    this.showModal('任务操作', html, null);
};

GLaDOSConsole.prototype.submitTaskVerification = async function (teamId, taskId, formId) {
    var form = document.getElementById(formId);
    if (!form) return;
    var evidence = {};
    form.querySelectorAll('[data-evidence]').forEach(function (input) {
        evidence[input.dataset.evidence] = input.value.trim();
    });
    evidence.verificationStatus = 'passed';
    try {
        var resp = await this.authFetch('/api/teams/' + encodeURIComponent(teamId) + '/tasks/' + encodeURIComponent(taskId), {
            method: 'POST', headers: { 'Content-Type': 'application/json' },
            body: JSON.stringify({ action: 'verify', evidence: evidence })
        });
        var data = await resp.json();
        if (!resp.ok) throw new Error(data.error || '验证失败');
        this.hideModal();
        this.showToast(data.message || '验证证据已记录', 'success');
        this.loadTaskBoard(teamId);
    } catch (e) {
        this.showToast('验证失败：' + e.message, 'error');
    }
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
