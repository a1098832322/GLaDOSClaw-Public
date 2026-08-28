// GLaDOS Web Console - Chat Module

GLaDOSConsole.prototype.bindChat = function () {
        const input = document.getElementById('chatInput');
        const sendBtn = document.getElementById('sendBtn');
        const newChatBtn = document.getElementById('newChatBtn');
        const uploadBtn = document.getElementById('uploadBtn');
        const imageUpload = document.getElementById('imageUpload');
        const scrollToTopBtn = document.getElementById('scrollToTopBtn');
        const scrollToBottomBtn = document.getElementById('scrollToBottomBtn');
        const messagesDiv = document.getElementById('chatMessages');
        const chatMain = document.querySelector('#page-chat .chat-main');
        const turnOutline = document.getElementById('chatTurnOutline');

        // 如果元素不存在，说明 chat 页面还未加载，跳过绑定
        if (!sendBtn || !input || !newChatBtn) {
            GLaDOSLogger.debug('Chat elements not loaded yet, will bind when page is loaded');
            return;
        }

        this.startSecurityApprovalPolling();

        // 按钮点击：运行中点击 = 中断任务；空闲时点击 = 发送消息
        sendBtn.addEventListener('click', () => this.sendButtonClick());
        input.addEventListener('keydown', (e) => {
            // @提及弹窗键盘导航
            if (this.handleAtMentionKeydown(e)) return;

            // Enter 发送消息，Shift+Enter 换行
            if (e.key === 'Enter' && !e.shiftKey) {
                e.preventDefault();
                this.sendMessage();
            }
        });

        input.addEventListener('input', () => {
            input.style.height = 'auto';
            input.style.height = Math.min(input.scrollHeight, 104) + 'px';
            this.handleAtMention(input);
            this.updateSendButtonMode();
        });

        newChatBtn.addEventListener('click', () => this.createNewChatSession());

        // 图片上传按钮
        uploadBtn.addEventListener('click', () => imageUpload.click());
        imageUpload.addEventListener('change', (e) => this.handleImageSelect(e));

        // 支持拖拽上传
        input.addEventListener('dragover', (e) => {
            e.preventDefault();
            input.classList.add('drag-over');
        });
        input.addEventListener('dragleave', () => input.classList.remove('drag-over'));
        input.addEventListener('drop', (e) => {
            e.preventDefault();
            input.classList.remove('drag-over');
            this.handleImageDrop(e);
        });

        // 支持粘贴图片
        input.addEventListener('paste', (e) => this.handleImagePaste(e));

        // 滚动到顶部按钮
        scrollToTopBtn.addEventListener('click', () => {
            this.revealChatScrollControls();
            messagesDiv.scrollTo({
                top: 0,
                behavior: 'smooth'
            });
        });

        // 预加载智能体列表到 @提及缓存
        this.preloadAtMentionCache();

        // 滚动到底部按钮
        scrollToBottomBtn.addEventListener('click', () => {
            this.revealChatScrollControls();
            messagesDiv.scrollTo({
                top: messagesDiv.scrollHeight,
                behavior: 'smooth'
            });
        });

        if (turnOutline) {
            turnOutline.addEventListener('click', (event) => {
                const item = event.target.closest('[data-chat-turn-target]');
                if (item) this.jumpToChatTurn(item.dataset.chatTurnTarget);
            });
            turnOutline.addEventListener('scroll', () => this.revealChatTurnOutlineScrollbar());
            turnOutline.addEventListener('pointerenter', () => this.revealChatTurnOutlineScrollbar());
        }

        // 监听滚动事件，控制按钮显示/隐藏，并追踪用户是否"钉在底部"。
        // _chatPinnedToBottom 供流式输出期间决定是否自动跟随滚动：
        // 用户上翻阅读历史时置为 false，AI 生成内容将静默追加，不强行拉回底部。
        messagesDiv.addEventListener('scroll', () => {
            const isNearTop = messagesDiv.scrollTop < 100;
            const isNearBottom = messagesDiv.scrollHeight - messagesDiv.scrollTop - messagesDiv.clientHeight < 100;
            this._chatPinnedToBottom = isNearBottom;

            // 控制顶部按钮
            if (isNearTop) {
                scrollToTopBtn.classList.remove('visible');
            } else {
                scrollToTopBtn.classList.add('visible');
            }

            // 控制底部按钮
            if (isNearBottom) {
                scrollToBottomBtn.classList.remove('visible');
            } else {
                scrollToBottomBtn.classList.add('visible');
            }

            this.revealChatScrollControls();
            this.updateActiveChatTurn();
        });

        // Wheel/trackpad input also reveals navigation before a scroll position changes.
        messagesDiv.addEventListener('wheel', () => this.revealChatScrollControls(), { passive: true });
        [scrollToTopBtn, scrollToBottomBtn].forEach(button => {
            button.addEventListener('focus', () => this.revealChatScrollControls());
        });

        if (chatMain) {
            chatMain.addEventListener('pointermove', (event) => {
                const bounds = chatMain.getBoundingClientRect();
                if (bounds.right - event.clientX <= 88) this.revealChatScrollControls();
            });
        }

        document.addEventListener('keydown', (event) => {
            if (this.currentPage !== 'chat') return;
            if (['PageUp', 'PageDown', 'Home', 'End'].includes(event.key)) {
                this.revealChatScrollControls();
            }
        });

        // 绑定初始的快捷提示语
        this.bindQuickPrompts();
};

GLaDOSConsole.prototype.startSecurityApprovalPolling = function () {
    if (this._securityApprovalTimer) return;
    var self = this;
    var refresh = async function () {
        try {
            var response = await self.authFetch('/api/security/approvals', { cache: 'no-store' });
            if (!response.ok) return;
            var data = await response.json();
            self.renderSecurityApprovals(data.approvals || []);
        } catch (e) {
            // Approval polling must not disturb normal chat operation.
        }
    };
    refresh();
    this._securityApprovalTimer = setInterval(refresh, 1500);
};

GLaDOSConsole.prototype.stopSecurityApprovalPolling = function () {
    if (!this._securityApprovalTimer) return;
    clearInterval(this._securityApprovalTimer);
    this._securityApprovalTimer = null;
};

var GLaDOS_PERMISSION_LABELS = {
    'SENSITIVE_OPERATION': '敏感操作',
    'WORKSPACE_OUTSIDE_ACCESS': '工作空间外访问',
    'DANGER_FULL_ACCESS': '完全访问',
    'WORKSPACE_WRITE': '工作空间写入'
};

GLaDOSConsole.prototype.renderSecurityApprovals = function (approvals) {
    var self = this;
    var panel = document.getElementById('securityApprovalPanel');
    if (!approvals.length) {
        if (panel) panel.remove();
        return;
    }
    if (!panel) {
        panel = document.createElement('section');
        panel.id = 'securityApprovalPanel';
        panel.className = 'security-approval-panel';
        var messages = document.getElementById('chatMessages');
        if (messages && messages.parentNode) messages.parentNode.insertBefore(panel, messages);
        else document.body.appendChild(panel);
    }
    panel.innerHTML = '<div class="security-approval-heading">' +
        '<span class="security-approval-heading-icon" aria-hidden="true">!</span>' +
        '<div class="security-approval-heading-copy"><strong>需要你的确认</strong>' +
        '<span>AI 请求使用受限权限，确认后才会继续执行</span></div>' +
        '<span class="security-approval-count">' + approvals.length + ' 项待处理</span></div>' +
        approvals.map(function (item) {
            var safeId = self.escapeHtml(item.id);
            var rawPermission = item.permission || '';
            var permission = self.escapeHtml(GLaDOS_PERMISSION_LABELS[rawPermission] || rawPermission || '未命名权限');
            var sessionKey = self.escapeHtml(item.sessionKey || '当前对话');
            return '<div class="security-approval-item" data-approval-id="' + safeId + '">' +
                '<div class="security-approval-item-header"><div class="security-approval-permission">' +
                '<span class="security-approval-detail-label">权限请求</span><strong>' + permission + '</strong></div>' +
                '<div class="security-approval-session" title="' + sessionKey + '"><span class="security-approval-detail-label">会话</span>' +
                '<span>' + sessionKey + '</span></div></div>' +
                '<div class="security-approval-reason"><span class="security-approval-detail-label">申请理由</span>' +
                '<span>' + self.escapeHtml(item.justification || '未提供理由') + '</span></div>' +
                '<div class="security-approval-command"><span class="security-approval-detail-label">执行内容</span>' +
                '<code>' + self.escapeHtml(item.command || '未提供命令') + '</code></div>' +
                '<div class="security-approval-actions"><button class="btn btn-sm btn-primary" data-approval-action="approve-once">允许本次</button>' +
                '<button class="btn btn-sm btn-secondary" data-approval-action="approve-session">允许本轮对话</button>' +
                '<button class="btn btn-sm security-approval-reject" data-approval-action="reject">拒绝</button></div></div>';
        }).join('');
    panel.querySelectorAll('[data-approval-action]').forEach(function (button) {
        button.onclick = async function () {
            var item = button.closest('[data-approval-id]');
            var id = item && item.getAttribute('data-approval-id');
            if (!id) return;
            item.querySelectorAll('button').forEach(function (b) { b.disabled = true; });
            var action = button.getAttribute('data-approval-action');
            await self.authFetch('/api/security/approvals/' + encodeURIComponent(id), {
                method: 'POST', headers: { 'Content-Type': 'application/json' },
                body: JSON.stringify({
                    approved: action === 'approve-once' || action === 'approve-session',
                    scope: action === 'approve-session' ? 'SESSION' : 'ONCE'
                })
            });
        };
    });
};

/**
 * Keep scroll navigation available while the user is navigating, then let it fade away.
 */
GLaDOSConsole.prototype.revealChatScrollControls = function () {
        const topButton = document.getElementById('scrollToTopBtn');
        const bottomButton = document.getElementById('scrollToBottomBtn');
        if (!topButton || !bottomButton) return;

        topButton.classList.add('scroll-nav-active');
        bottomButton.classList.add('scroll-nav-active');
        clearTimeout(this._chatScrollControlsHideTimer);
        this._chatScrollControlsHideTimer = setTimeout(() => {
            topButton.classList.remove('scroll-nav-active');
            bottomButton.classList.remove('scroll-nav-active');
        }, 1500);
};

/**
 * The native scrollbar cannot animate consistently, so light mode uses a tiny synced thumb.
 */
GLaDOSConsole.prototype.revealChatTurnOutlineScrollbar = function () {
        if (document.body.classList.contains('dark-theme')) return;

        const outline = document.getElementById('chatTurnOutline');
        const indicator = document.getElementById('chatTurnOutlineScrollIndicator');
        if (!outline || !indicator || outline.hidden || outline.scrollHeight <= outline.clientHeight) return;

        const trackHeight = Math.max(0, outline.clientHeight - 16);
        const thumbHeight = Math.max(28, Math.round(trackHeight * outline.clientHeight / outline.scrollHeight));
        const maxOffset = Math.max(0, trackHeight - thumbHeight);
        const maxScroll = Math.max(1, outline.scrollHeight - outline.clientHeight);
        const offset = Math.round(maxOffset * outline.scrollTop / maxScroll);

        indicator.style.height = thumbHeight + 'px';
        indicator.style.setProperty('--outline-scroll-thumb-y', offset + 'px');
        indicator.classList.add('visible');
        clearTimeout(this._chatTurnOutlineScrollbarHideTimer);
        this._chatTurnOutlineScrollbarHideTimer = setTimeout(() => {
            indicator.classList.remove('visible');
        }, 900);
};

/**
 * Give every user message a stable, session-local target for the conversation outline.
 */
GLaDOSConsole.prototype.registerChatTurn = function (messageEl, content, images) {
        if (!messageEl || messageEl.dataset.chatTurnId) return;

        this._chatTurnSequence = (this._chatTurnSequence || 0) + 1;
        const turnId = 'chat-turn-' + this._chatTurnSequence;
        const text = String(content || '').replace(/\s+/g, ' ').trim();
        const fallback = images && images.length ? '附件' : '空消息';

        messageEl.id = turnId;
        messageEl.dataset.chatTurnId = turnId;
        messageEl.dataset.chatTurnSummary = text || fallback;
};

/**
 * Rebuild the clickable round list from user messages. Assistant output belongs to its preceding question.
 */
GLaDOSConsole.prototype.updateChatTurnOutline = function () {
        const outline = document.getElementById('chatTurnOutline');
        const items = document.getElementById('chatTurnOutlineItems');
        const messagesDiv = document.getElementById('chatMessages');
        if (!outline || !items || !messagesDiv) return;

        const turns = Array.from(messagesDiv.querySelectorAll('.message.user[data-chat-turn-id]'));
        outline.hidden = turns.length === 0;
        items.innerHTML = '';

        turns.forEach((turn, index) => {
            const button = document.createElement('button');
            button.type = 'button';
            button.className = 'chat-turn-outline-item';
            button.dataset.chatTurnTarget = turn.dataset.chatTurnId;
            button.title = turn.dataset.chatTurnSummary;

            const number = document.createElement('span');
            number.className = 'chat-turn-outline-number';
            number.textContent = '第 ' + (index + 1) + ' 轮';

            const summary = document.createElement('span');
            summary.className = 'chat-turn-outline-summary';
            summary.textContent = turn.dataset.chatTurnSummary;

            button.append(number, summary);
            items.appendChild(button);
        });
        this.updateActiveChatTurn();
        this.revealChatTurnOutlineScrollbar();
};

GLaDOSConsole.prototype.updateActiveChatTurn = function () {
        const messagesDiv = document.getElementById('chatMessages');
        const items = document.getElementById('chatTurnOutlineItems');
        if (!messagesDiv || !items) return;

        const turns = Array.from(messagesDiv.querySelectorAll('.message.user[data-chat-turn-id]'));
        if (turns.length === 0) return;

        const readingLine = messagesDiv.getBoundingClientRect().top + 52;
        let activeTurn = turns[0];
        for (const turn of turns) {
            if (turn.getBoundingClientRect().top <= readingLine) activeTurn = turn;
            else break;
        }

        items.querySelectorAll('.chat-turn-outline-item').forEach(item => {
            item.classList.toggle('active', item.dataset.chatTurnTarget === activeTurn.dataset.chatTurnId);
        });
};

GLaDOSConsole.prototype.jumpToChatTurn = function (turnId) {
        const messagesDiv = document.getElementById('chatMessages');
        const target = document.getElementById(turnId);
        if (!messagesDiv || !target) return;

        messagesDiv.scrollTo({
            top: Math.max(0, target.offsetTop - 16),
            behavior: 'smooth'
        });
        target.classList.remove('chat-turn-focus');
        void target.offsetWidth;
        target.classList.add('chat-turn-focus');
        this.updateActiveChatTurn();
};

    /**
     * 获取欢迎界面 HTML
     */
GLaDOSConsole.prototype.getWelcomeHtml = function () {
        return `
            <div class="chat-welcome">
                <div class="welcome-icon">💻</div>
                <h2>Hello, how can I help you today?</h2>
                <p>I am a helpful assistant that can help you with your questions.</p>
                <div class="quick-prompts">
                    <div class="quick-prompt" data-prompt="你有哪些技能？">
                        <span class="prompt-icon">✦</span>
                        <span class="prompt-text">你有哪些技能？</span>
                        <span class="prompt-arrow">→</span>
                    </div>
                    <div class="quick-prompt" data-prompt="今天杭州天气怎么样？">
                        <span class="prompt-icon">✦</span>
                        <span class="prompt-text">今天杭州天气怎么样？</span>
                        <span class="prompt-arrow">→</span>
                    </div>
                    <div class="quick-prompt" data-prompt="帮我创建一个每小时执行的定时任务">
                        <span class="prompt-icon">✦</span>
                        <span class="prompt-text">帮我创建一个每小时执行的定时任务</span>
                        <span class="prompt-arrow">→</span>
                    </div>
                    <div class="quick-prompt" data-prompt="读取我的工作目录有哪些文件">
                        <span class="prompt-icon">✦</span>
                        <span class="prompt-text">读取我的工作目录有哪些文件</span>
                        <span class="prompt-arrow">→</span>
                    </div>
                </div>
            </div>
        `;
};

    /**
     * 绑定快捷提示语点击事件
     */
GLaDOSConsole.prototype.bindQuickPrompts = function () {
        document.querySelectorAll('.quick-prompt').forEach(prompt => {
            prompt.addEventListener('click', () => {
                const text = prompt.dataset.prompt;
                document.getElementById('chatInput').value = text;
                this.sendMessage();
            });
        });
};

    /**
     * 新建聊天会话：生成新 sessionId，通知后端持久化，再更新 UI。
     * 确保刷新页面后新会话仍出现在历史列表中。
     */
GLaDOSConsole.prototype.createNewChatSession = async function () {
        const newSessionId = 'web:' + Date.now();
        try {
            await this.authFetch('/api/sessions', {
                method: 'POST',
                headers: { 'Content-Type': 'application/json' },
                body: JSON.stringify({ sessionKey: newSessionId })
            });
        } catch (error) {
            GLaDOSLogger.error('Failed to create session on server:', error);
        }
        this.botChannelContext = null;
        this.syncBotChannelHistoryPolling();
        this.chatSessionId = newSessionId;
        localStorage.setItem('glados_chat_session', this.chatSessionId);
        if (!this.isCurrentSessionTaskRunning()) this.resetChatSendButton();
        document.getElementById('chatMessages').innerHTML = this.getWelcomeHtml();
        this._chatTurnSequence = 0;
        this.updateChatTurnOutline();
        this.bindQuickPrompts();
        this.loadChatSessions();
        this.clearPendingImages();
};

    /**
     * 处理文件选择
     */
GLaDOSConsole.prototype.handleImageSelect = function (e) {
        const files = e.target.files;
        if (files) {
            this.processFiles(Array.from(files));
        }
        e.target.value = '';  // 清空输入，允许重复选择同一文件
};

    /**
     * 处理图片拖拽
     */
GLaDOSConsole.prototype.handleImageDrop = function (e) {
        const files = e.dataTransfer.files;
        if (files) {
            const validFiles = Array.from(files).filter(f => this.isSupportedAttachment(f));
            this.processFiles(validFiles);
        }
};

    /**
     * 处理图片粘贴
     */
GLaDOSConsole.prototype.handleImagePaste = function (e) {
        const items = e.clipboardData?.items;
        if (!items) return;

        const imageFiles = [];
        for (const item of items) {
            if (item.type.startsWith('image/')) {
                const file = item.getAsFile();
                if (file) imageFiles.push(file);
            }
        }
        if (imageFiles.length > 0) {
            e.preventDefault();
            this.processFiles(imageFiles);
        }
};

    /**
     * 处理文件，转换为 Base64 并添加到待上传列表。
     * 图片会进行压缩，文档文件直接读取。
     */
GLaDOSConsole.prototype.processFiles = async function (files) {
        for (const file of files) {
            if (!this.isSupportedAttachment(file)) {
                this.showToast(`不支持的附件类型：${file.name}`, 'warning');
                continue;
            }
            if (file.size > 10 * 1024 * 1024) {
                this.showToast(`文件 ${file.name} 超过 10MB 限制`, 'warning');
                continue;
            }

            try {
                let base64;
                // 判断是否为图片文件
                if (file.type && file.type.startsWith('image/')) {
                    base64 = await this.compressImage(file);
                } else {
                    // 文档文件直接读取为 Base64
                    base64 = await this.readFileAsBase64(file);
                }
                
                this.pendingFiles.push({
                    data: base64,
                    name: file.name,
                    type: file.type || this.getFileTypeFromName(file.name)
                });
            } catch (err) {
                GLaDOSLogger.error('Failed to read file:', err);
            }
        }
        this.updateFilePreview();
};

    /**
     * 根据文件名获取 MIME 类型
     */
GLaDOSConsole.prototype.getFileTypeFromName = function (filename) {
        const ext = filename.toLowerCase().split('.').pop();
        const mimeTypes = {
            'txt': 'text/plain',
            'json': 'application/json',
            'doc': 'application/msword',
            'docx': 'application/vnd.openxmlformats-officedocument.wordprocessingml.document',
            'xls': 'application/vnd.ms-excel',
            'xlsx': 'application/vnd.openxmlformats-officedocument.spreadsheetml.sheet',
            'ppt': 'application/vnd.ms-powerpoint',
            'pptx': 'application/vnd.openxmlformats-officedocument.presentationml.presentation',
            'pdf': 'application/pdf'
        };
        return mimeTypes[ext] || 'application/octet-stream';
};

    /**
     * 将文件读取为 Base64
     */
GLaDOSConsole.prototype.readFileAsBase64 = function (file) {
        return new Promise((resolve, reject) => {
            const reader = new FileReader();
            reader.onload = () => resolve(reader.result);
            reader.onerror = reject;
            reader.readAsDataURL(file);
        });
};

    /**
     * 使用 Canvas 压缩图片，将长边限制在 maxSidePx 以内并以 JPEG 格式输出。
     * 对于本身较小的图片（压缩后反而更大），回退到原始 Base64。
     *
     * @param {File} file - 图片文件
     * @param {number} maxSidePx - 长边最大像素，默认 1024
     * @param {number} quality - JPEG 压缩质量 0~1，默认 0.82
     * @returns {Promise<string>} Base64 Data URI
     */
GLaDOSConsole.prototype.compressImage = function (file, maxSidePx = 1024, quality = 0.82) {
        return new Promise((resolve, reject) => {
            const originalUrl = URL.createObjectURL(file);
            const img = new Image();

            img.onload = () => {
                URL.revokeObjectURL(originalUrl);

                let { width, height } = img;
                if (width > maxSidePx || height > maxSidePx) {
                    if (width >= height) {
                        height = Math.round(height * maxSidePx / width);
                        width = maxSidePx;
                    } else {
                        width = Math.round(width * maxSidePx / height);
                        height = maxSidePx;
                    }
                }

                const canvas = document.createElement('canvas');
                canvas.width = width;
                canvas.height = height;
                canvas.getContext('2d').drawImage(img, 0, 0, width, height);

                const compressedDataUrl = canvas.toDataURL('image/jpeg', quality);

                // 若压缩后反而更大（如原图已是小 PNG），回退到原始编码
                const reader = new FileReader();
                reader.onload = () => {
                    const originalDataUrl = reader.result;
                    resolve(compressedDataUrl.length <= originalDataUrl.length
                        ? compressedDataUrl
                        : originalDataUrl);
                };
                reader.onerror = reject;
                reader.readAsDataURL(file);
            };

            img.onerror = () => {
                URL.revokeObjectURL(originalUrl);
                reject(new Error('Failed to load image'));
            };

            img.src = originalUrl;
        });
};

    /**
     * 更新文件预览区域
     */
GLaDOSConsole.prototype.updateFilePreview = function () {
        const previewDiv = document.getElementById('chatImagePreview');
        if (this.pendingFiles.length === 0) {
            previewDiv.style.display = 'none';
            previewDiv.innerHTML = '';
            this.updateSendButtonMode();
            return;
        }

        previewDiv.style.display = 'flex';
        previewDiv.innerHTML = this.pendingFiles.map((file, idx) => {
            // 判断是否为图片
            if (file.type.startsWith('image/')) {
                return `
                    <div class="preview-item">
                        <img src="${file.data}" alt="Preview">
                        <button class="preview-remove" ${this.actionAttributes('removePendingFile', [idx])}>×</button>
                    </div>
                `;
            } else {
                // 文档文件显示图标
                const icon = this.getFileIcon(file.name);
                return `
                    <div class="preview-item preview-document">
                        <div class="document-icon">${icon}</div>
                        <div class="document-name">${file.name}</div>
                        <button class="preview-remove" ${this.actionAttributes('removePendingFile', [idx])}>×</button>
                    </div>
                `;
            }
        }).join('');
        this.updateSendButtonMode();
};

GLaDOSConsole.prototype.updateSendButtonMode = function () {
        const sendBtn = document.getElementById('sendBtn');
        const input = document.getElementById('chatInput');
        if (!sendBtn || !this.isCurrentSessionTaskRunning()) return;

        const hasPayload = (input && input.value.trim()) || this.pendingFiles.length > 0;
        sendBtn.classList.toggle('queue-ready', hasPayload);
        if (hasPayload) {
            sendBtn.innerHTML = '<svg width="18" height="18" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round"><line x1="22" y1="2" x2="11" y2="13"></line><polygon points="22 2 15 22 11 13 2 9 22 2"></polygon></svg>';
            sendBtn.title = '加入待发送队列';
            return;
        }

        sendBtn.innerHTML = '<svg width="18" height="18" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round"><rect x="6" y="6" width="12" height="12" rx="2"/></svg>';
        sendBtn.title = '停止生成';
};

GLaDOSConsole.prototype.isCurrentSessionTaskRunning = function () {
        return Boolean(this.currentAbortController
            && this.activeChatSessionId === this.chatSessionId);
};

GLaDOSConsole.prototype.resetChatSendButton = function () {
        const sendBtn = document.getElementById('sendBtn');
        if (!sendBtn) return;
        sendBtn.classList.remove('loading');
        sendBtn.classList.remove('queue-ready');
        sendBtn.disabled = false;
        sendBtn.innerHTML = '<svg width="18" height="18" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round"><line x1="22" y1="2" x2="11" y2="13"></line><polygon points="22 2 15 22 11 13 2 9 22 2"></polygon></svg>';
        sendBtn.title = '发送消息';
};

    /**
     * 根据文件名获取文件图标
     */
GLaDOSConsole.prototype.getFileIcon = function (filename) {
        const ext = filename.toLowerCase().split('.').pop();
        const icons = {
            'txt': '📄',
            'json': '📋',
            'doc': '📝',
            'docx': '📝',
            'xls': '📊',
            'xlsx': '📊',
            'ppt': '📽️',
            'pptx': '📽️',
            'pdf': '📕'
        };
        return icons[ext] || '📎';
};

    /**
     * 移除待上传的文件
     */
GLaDOSConsole.prototype.removePendingFile = function (index) {
        this.pendingFiles.splice(index, 1);
        this.updateFilePreview();
};

    /**
     * 清空待上传文件
     */
GLaDOSConsole.prototype.clearPendingImages = function () {
        this.pendingFiles = [];
        this.updateFilePreview();
};

    /**
     * 将"单次 LLM 调用"的 TokenUsage 聚合到"本轮累计"形态（纯函数，无 DOM 依赖）。
     *
     * 历史回放时同一轮 ReAct 回答会拆成多条连续 assistant 消息，每条携带一次单次 usage；
     * 合并为单个气泡时必须恢复整轮累计结构，与实时 `_currentTurnTokens` 保持一致：
     *
     * - 累计字段（cumulative* / llmCallCount）随每条有效 usage 累加；
     * - requestPromptTokens / modelContextWindow / contextSource 始终以最近一次有效 usage 覆盖，不得累加；
     * - `nextUsage` 为 null（该 assistant 片段无 Token 统计）时不增加调用次数，也不清空已有累计。
     *
     * @param {Object|null} turnUsage 已聚合的累计形态（可为 null 表示首条）
     * @param {Object|null} nextUsage 单次调用形态 { promptTokens, completionTokens, totalTokens, requestPromptTokens, modelContextWindow, contextSource }
     * @returns {Object|null} 累计形态；nextUsage 为 null 时原样返回 turnUsage
     */
GLaDOSConsole.prototype.mergeTokenUsage = function (turnUsage, nextUsage) {
        if (!nextUsage) return turnUsage;

        const nextPrompt = nextUsage.promptTokens || 0;
        const nextCompletion = nextUsage.completionTokens || 0;
        const nextTotal = nextUsage.totalTokens || 0;
        const nextRequest = nextUsage.requestPromptTokens !== undefined
            ? nextUsage.requestPromptTokens : nextPrompt;

        if (!turnUsage) {
            return {
                cumulativePromptTokens: nextPrompt,
                cumulativeCompletionTokens: nextCompletion,
                cumulativeTotalTokens: nextTotal,
                llmCallCount: 1,
                requestPromptTokens: nextRequest,
                modelContextWindow: nextUsage.modelContextWindow || 0,
                contextSource: nextUsage.contextSource || 'unknown',
                contextWindowSource: nextUsage.contextWindowSource || 'fallback'
            };
        }

        return {
            cumulativePromptTokens: (turnUsage.cumulativePromptTokens || 0) + nextPrompt,
            cumulativeCompletionTokens: (turnUsage.cumulativeCompletionTokens || 0) + nextCompletion,
            cumulativeTotalTokens: (turnUsage.cumulativeTotalTokens || 0) + nextTotal,
            llmCallCount: (turnUsage.llmCallCount || 0) + 1,
            // 以下四项始终覆盖为最近一次请求的值，不得累加。
            requestPromptTokens: nextRequest,
            modelContextWindow: nextUsage.modelContextWindow > 0
                ? nextUsage.modelContextWindow
                : (turnUsage.modelContextWindow || 0),
            contextSource: nextUsage.contextSource || 'unknown',
            contextWindowSource: nextUsage.contextWindowSource || turnUsage.contextWindowSource || 'fallback'
        };
    };

    /**
     * 加载当前 session 的聊天历史。
     * 连续的 assistant 消息会合并成一个气泡，避免多轮工具调用产生的碎片感。
     */
GLaDOSConsole.prototype.loadChatHistory = async function (messagesOverride) {
        const sessionId = this.chatSessionId;
        try {
            let messages;
            if (Array.isArray(messagesOverride)) {
                messages = messagesOverride;
            } else {
                const response = await this.authFetch(`/api/sessions/${encodeURIComponent(sessionId)}`, {
                    cache: 'no-store'
                });
                if (!response.ok) return;
                messages = await response.json();
            }
            // A slower response from the previously selected session must never repaint
            // the conversation that the user has switched to.
            if (sessionId !== this.chatSessionId) return;
            if (this.botChannelContext && this.botChannelContext.sessionKey === sessionId) {
                this._botHistoryRefreshSignature = JSON.stringify(messages || []);
            }
            // 过滤出有实际内容的 user/assistant 消息
            // 注意：assistant 消息即使 content 为空，只要有 toolCallRecords 也需要保留，
            // 否则工具调用卡片会因找不到对应消息而丢失
            const visibleMessages = (messages || []).filter(msg => {
                if (msg.role === 'summary') return true; // 摘要消息始终保留
                if (msg.role !== 'user' && msg.role !== 'assistant') return false;
                const hasContent = msg.content || (msg.images && msg.images.length > 0);
                const hasToolCalls = msg.role === 'assistant' && msg.toolCallRecords && msg.toolCallRecords.length > 0;
                return hasContent || hasToolCalls;
            });
            if (visibleMessages.length === 0) {
                const messagesDiv = document.getElementById('chatMessages');
                if (messagesDiv) messagesDiv.innerHTML = this.getWelcomeHtml();
                this._chatTurnSequence = 0;
                this.updateChatTurnOutline();
                this.bindQuickPrompts();
                // The user message may not be visible yet while a refreshed task is starting.
                // Still restore the task indicator and polling state in that case.
                this.checkAndRestoreRunningState(sessionId);
                return;
            }

            // 将连续的 assistant 消息合并，减少碎片气泡
            const mergedMessages = [];
            for (const msg of visibleMessages) {
                // 清洗旧格式遗留数据：过滤掉以 {"type":"TOOL_ 开头的行（改造前后端误存的 StreamEvent JSON）
                let cleanContent = msg.content;
                if (msg.role === 'assistant' && cleanContent) {
                    const cleanedLines = cleanContent
                        .split('\n')
                        .filter(line => !line.trimStart().startsWith('{"type":"TOOL_'));
                    cleanContent = cleanedLines.join('\n').trim();
                }

                const last = mergedMessages[mergedMessages.length - 1];
                // 一次 ReAct 回答会产生多条连续 assistant 记录（文字片段、工具调用、最终回答）。
                // 历史回放时将它们恢复到同一个气泡，避免刷新后被拆成碎片。
                if (msg.role === 'assistant' && last && last.role === 'assistant') {
                    last.content = [last.content, cleanContent].filter(Boolean).join('\n\n');
                    last.images = (last.images || []).concat(msg.images || []);
                    last.toolCallRecords = (last.toolCallRecords || []).concat(msg.toolCallRecords || []);
                    last.createdAt = msg.createdAt || last.createdAt;
                    // 整轮累计聚合：把同轮多次单次 usage 合并为累计形态，避免后一条覆盖前一条
                    if (msg.tokenUsage) {
                        last.tokenUsage = this.mergeTokenUsage(last.tokenUsage, msg.tokenUsage);
                    }
                    if (msg.thinkingContent) {
                        last.thinkingContent = msg.thinkingContent;
                    }
                } else {
                    // 第一条 assistant 消息同样转成累计形态，避免"首条单次、后续累计"的双形态分支
                    mergedMessages.push({
                        role: msg.role,
                        content: cleanContent,
                        images: msg.images || [],
                        toolCallRecords: msg.toolCallRecords || [],
                        tokenUsage: msg.tokenUsage ? this.mergeTokenUsage(null, msg.tokenUsage) : null,
                        thinkingContent: msg.thinkingContent || null,
                        createdAt: msg.createdAt || null
                    });
                }
            }
            
            const messagesDiv = document.getElementById('chatMessages');
            // 清除欢迎消息，渲染历史记录
            messagesDiv.innerHTML = '';
            this._chatTurnSequence = 0;
            this._suppressChatTurnOutline = true;
            for (const msg of mergedMessages) {
                // 摘要消息：渲染为折叠提示卡片，告知用户前面有内容已被压缩
                if (msg.role === 'summary') {
                    const summaryDiv = document.createElement('div');
                    summaryDiv.className = 'history-summary-banner';
                    summaryDiv.innerHTML = `
                        <span class="summary-icon">📋</span>
                        <span class="summary-label">以上内容已压缩为摘要</span>
                        <details class="summary-details">
                            <summary>查看摘要</summary>
                            <div class="summary-content">${this.escapeHtml(msg.content)}</div>
                        </details>`;
                    messagesDiv.appendChild(summaryDiv);
                    continue;
                }
                this.addMessage(msg.content, msg.role, msg.images, false, msg.tokenUsage);
                // 历史 AI 回复挂载时间戳
                if (msg.role === 'assistant' && msg.createdAt) {
                    var lastMsgEl = messagesDiv.lastElementChild;
                    if (lastMsgEl) {
                        lastMsgEl.setAttribute('data-created-at', msg.createdAt);
                        this.attachMessageTimestamp(lastMsgEl, msg.createdAt);
                    }
                }
                // 如果 assistant 消息有思考过程，渲染可折叠的思考块
                if (msg.role === 'assistant' && msg.thinkingContent) {
                    const lastMessageEl = messagesDiv.lastElementChild;
                    const contentEl = lastMessageEl ? lastMessageEl.querySelector('.message-content') : null;
                    if (contentEl) {
                        const wrapper = document.createElement('div');
                        wrapper.className = 'thinking-block collapsed';
                        wrapper.innerHTML = '<div class="thinking-header" data-app-action="toggle-parent-class" data-app-target="collapsed">💭 思考过程 <span class="thinking-toggle">▶</span></div><div class="thinking-content">' + this.escapeHtml(msg.thinkingContent) + '</div>';
                        contentEl.parentElement.insertBefore(wrapper, contentEl);
                    }
                }
                // assistant 消息后插入工具调用卡片（历史回放）
                // 卡片必须追加到消息气泡的 .message-content 内部，与流式渲染保持一致
                if (msg.role === 'assistant' && msg.toolCallRecords && msg.toolCallRecords.length > 0) {
                    const lastMessageEl = messagesDiv.lastElementChild;
                    const contentEl = lastMessageEl ? lastMessageEl.querySelector('.message-content') : null;
                    const targetContainer = contentEl || messagesDiv;
                    for (const record of msg.toolCallRecords) {
                        this.appendHistoryToolCallCard(targetContainer, record);
                    }
                }
            }
            this._suppressChatTurnOutline = false;
            this.updateChatTurnOutline();
            // 后台刷新时定位到最新消息；手动切换会话时仍从顶部开始阅读。
            messagesDiv.scrollTop = Array.isArray(messagesOverride)
                ? messagesDiv.scrollHeight : 0;
            
            // 渲染历史对话中的 Mermaid 图表
            this.renderMermaidCharts();
            
            // 检查后端是否有任务正在运行（刷新页面后恢复运行状态）
            this.checkAndRestoreRunningState(sessionId);
        } catch (error) {
            GLaDOSLogger.error('Failed to load chat history:', error);
        }
};

/** 启动/停止当前 BOT 会话的消息轮询。 */
GLaDOSConsole.prototype.syncBotChannelHistoryPolling = function () {
    const context = this.botChannelContext;
    const shouldPoll = context && context.sessionKey && context.sessionKey === this.chatSessionId;
    if (!shouldPoll) {
        if (this._botHistoryRefreshTimer) {
            clearInterval(this._botHistoryRefreshTimer);
            this._botHistoryRefreshTimer = null;
        }
        this._botHistoryRefreshKey = null;
        this._botHistoryRefreshSignature = '';
        return;
    }

    if (this._botHistoryRefreshTimer && this._botHistoryRefreshKey === this.chatSessionId) return;
    if (this._botHistoryRefreshTimer) clearInterval(this._botHistoryRefreshTimer);
    this._botHistoryRefreshKey = this.chatSessionId;
    this._botHistoryRefreshTimer = setInterval(() => this.refreshBotChannelHistory(), 2000);
    this.refreshBotChannelHistory();
};

GLaDOSConsole.prototype.refreshBotChannelHistory = async function () {
    const context = this.botChannelContext;
    const sessionKey = this.chatSessionId;
    if (!context || !context.sessionKey || context.sessionKey !== sessionKey
            || this.currentAbortController || this._botHistoryRefreshInFlight) return;

    this._botHistoryRefreshInFlight = true;
    try {
        const response = await this.authFetch(`/api/sessions/${encodeURIComponent(sessionKey)}`, {
            cache: 'no-store'
        });
        if (!response.ok) return;
        const messages = await response.json();
        if (this.chatSessionId !== sessionKey || !this.botChannelContext
                || this.botChannelContext.sessionKey !== sessionKey) return;
        const signature = JSON.stringify(messages || []);
        if (signature !== this._botHistoryRefreshSignature) {
            await this.loadChatHistory(messages);
        }
    } catch (error) {
        GLaDOSLogger.warn('Failed to refresh BOT channel history:', error);
    } finally {
        this._botHistoryRefreshInFlight = false;
    }
};

    /**
     * 检查后端是否有任务正在运行，如果有则恢复前端的运行状态指示。
     * 用于刷新页面后恢复运行状态，避免用户误以为任务已丢失。
     */
GLaDOSConsole.prototype.checkAndRestoreRunningState = async function (sessionId) {
        const requestedSessionId = sessionId || this.chatSessionId;
        try {
            const response = await this.authFetch(this.getChatStatusUrl(requestedSessionId), { cache: 'no-store' });
            if (!response.ok) return;
            const status = await response.json();
            if (status.running && status.runningSessionId === requestedSessionId) {
                // The user may have changed sessions while this status request was in flight.
                if (this.chatSessionId !== requestedSessionId) return;
                const sendBtn = document.getElementById('sendBtn');
                if (sendBtn) {
                    sendBtn.classList.add('loading');
                    sendBtn.innerHTML = '<svg width="18" height="18" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round"><rect x="6" y="6" width="12" height="12" rx="2"/></svg>';
                    sendBtn.title = '点击中断任务';
                }
                // 刷新后的页面没有原始 fetch，需要本地控制器来支持中断；
                // 同页切换再返回时保留仍在读取 SSE 的原始控制器。
                if (!this.currentAbortController || this.activeChatSessionId !== requestedSessionId) {
                    this.currentAbortController = new AbortController();
                    this.activeChatSessionId = requestedSessionId;
                }
                // 在消息区域底部添加运行中提示
                const messagesDiv = document.getElementById('chatMessages');
                if (!document.getElementById('runningTaskBanner')) {
                    const banner = document.createElement('div');
                    banner.className = 'running-task-banner';
                    banner.id = 'runningTaskBanner';
                    banner.innerHTML = `<span class="running-task-icon"><span class="tool-call-spinner"></span></span><span class="running-task-text">AI 正在后台生成回复。页面会定时同步已生成的内容，完成后将显示完整回复。点击按钮可中断任务。</span>`;
                    messagesDiv.appendChild(banner);
                }
                this.updateRunningTaskBanner(status.streamingProgress);
                this.renderStreamingResponsePreview(status.streamingContent || '');
                messagesDiv.scrollTop = messagesDiv.scrollHeight;
                // 轮询等待任务完成
                this.pollTaskCompletion(requestedSessionId);
            }
        } catch (error) {
            GLaDOSLogger.warn('Failed to check running state:', error);
        }
};

    /**
     * 轮询后端任务状态，任务完成后恢复按钮状态并刷新历史。
     */
GLaDOSConsole.prototype.pollTaskCompletion = async function (sessionId) {
        const trackedSessionId = sessionId || this.chatSessionId;
        if (this._taskCompletionPolling) return;
        this._taskCompletionPolling = true;
        const pollInterval = 2000;
        const poll = async () => {
            try {
                const response = await this.authFetch(this.getChatStatusUrl(trackedSessionId), { cache: 'no-store' });
                if (!response.ok) {
                    setTimeout(poll, pollInterval);
                    return;
                }
                const status = await response.json();
                if (!status.running || status.runningSessionId !== trackedSessionId) {
                    this._taskCompletionPolling = false;
                    if (this.activeChatSessionId === trackedSessionId) {
                        this.currentAbortController = null;
                        this.activeChatSessionId = null;
                    }
                    // 切换到其他会话后，完成事件只更新原会话，不能覆盖当前页面。
                    if (this.chatSessionId === trackedSessionId) {
                        this.resetChatSendButton();
                        this.processQueuedMessage();
                        const banner = document.getElementById('runningTaskBanner');
                        if (banner) banner.remove();
                        this.removeStreamingResponsePreview();
                        this.loadChatHistory();
                    }
                    return;
                }
                if (this.chatSessionId === trackedSessionId) {
                    this.updateRunningTaskBanner(status.streamingProgress);
                    this.renderStreamingResponsePreview(status.streamingContent || '');
                }
                // 继续轮询
                setTimeout(poll, pollInterval);
            } catch (error) {
                GLaDOSLogger.warn('Poll task status failed:', error);
                setTimeout(poll, pollInterval);
            }
        };
        setTimeout(poll, pollInterval);
};

GLaDOSConsole.prototype.getChatStatusUrl = function (sessionId) {
        return `/api/chat/status?sessionId=${encodeURIComponent(sessionId || this.chatSessionId)}`;
};

GLaDOSConsole.prototype.updateRunningTaskBanner = function (progress) {
        const text = document.querySelector('#runningTaskBanner .running-task-text');
        if (!text) return;
        const currentProgress = progress || 'AI 正在准备回复';
        text.textContent = `AI 正在后台生成回复。当前进度：${currentProgress}。已生成的内容会每 2 秒同步，点击发送按钮可中断任务。`;
};

GLaDOSConsole.prototype.placeRunningTaskBanner = function (messagesDiv) {
        const container = messagesDiv || document.getElementById('chatMessages');
        const banner = document.getElementById('runningTaskBanner');
        if (!container || !banner) return;

        const preview = document.getElementById('streamingResponsePreview');
        if (preview && preview.parentElement === container) {
            if (preview.nextSibling !== banner) {
                container.insertBefore(banner, preview.nextSibling);
            }
            return;
        }

        const assistantMessages = container.querySelectorAll('.message.assistant');
        const lastAssistantMessage = assistantMessages[assistantMessages.length - 1];
        if (lastAssistantMessage && lastAssistantMessage.nextSibling !== banner) {
            container.insertBefore(banner, lastAssistantMessage.nextSibling);
        }
};

GLaDOSConsole.prototype.renderStreamingResponsePreview = function (content) {
        const messagesDiv = document.getElementById('chatMessages');
        if (!messagesDiv) return;

        let preview = document.getElementById('streamingResponsePreview');
        if (!preview) {
            preview = document.createElement('div');
            preview.className = 'message assistant streaming-response-preview';
            preview.id = 'streamingResponsePreview';
            preview.innerHTML = '<div class="message-content"></div>';
            messagesDiv.appendChild(preview);
        }

        // The running status belongs below the active assistant response.
        this.placeRunningTaskBanner(messagesDiv);

        const value = content || '';
        if (preview.dataset.content === value) return;
        preview.dataset.content = value;
        const contentDiv = preview.querySelector('.message-content');
        if (typeof marked !== 'undefined') {
            contentDiv.classList.add('markdown-body');
            contentDiv.innerHTML = this.renderFileImages(marked.parse(this.rewriteLocalUrls(value)))
                + '<span class="streaming-cursor"></span>';
        } else {
            contentDiv.classList.remove('markdown-body');
            contentDiv.textContent = value;
            const cursor = document.createElement('span');
            cursor.className = 'streaming-cursor';
            contentDiv.appendChild(cursor);
        }
        this.addCopyButtonsToCodeBlocks(preview);
        if (this._chatPinnedToBottom !== false) {
            messagesDiv.scrollTop = messagesDiv.scrollHeight;
        }
};

GLaDOSConsole.prototype.removeStreamingResponsePreview = function () {
        document.getElementById('streamingResponsePreview')?.remove();
};

    /**
     * 在历史回放时，将一条工具调用记录渲染为卡片并追加到消息容器。
     * 复用流式渲染时的 tool-call-card 样式，保持视觉一致性。
     *
     * @param {HTMLElement} container - 消息容器（chatMessages div）
     * @param {Object} record - 工具调用记录 { toolName, argsSummary, resultSummary, success }
     */
GLaDOSConsole.prototype.appendHistoryToolCallCard = function (container, record) {
        const toolName = record.toolName || 'unknown';
        const argsSummary = record.argsSummary || '';
        const resultSummary = record.resultSummary || '';
        const success = record.success !== false;

        const card = document.createElement('div');
        card.className = 'tool-call-card';

        const argsSection = argsSummary
            ? `<div class="tool-call-section">
                 <div class="tool-call-section-label">参数</div>
                 <div class="tool-call-args">${this.escapeHtml(argsSummary)}</div>
               </div>`
            : '';

        const resultSection = resultSummary
            ? `<div class="tool-call-section">
                 <div class="tool-call-section-label">结果</div>
                 <div class="tool-call-result${success ? '' : ' error-result'}">${this.escapeHtml(resultSummary)}</div>
               </div>`
            : '';

        const statusClass = success ? 'success' : 'error';
        const statusText = success ? '✅ 完成' : '❌ 失败';

        card.innerHTML = `
            <div class="tool-call-header" data-app-action="toggle-parent-class" data-app-target="expanded">
                <span class="tool-call-icon">🔧</span>
                <span class="tool-call-name">${this.escapeHtml(toolName)}</span>
                <span class="tool-call-status ${statusClass}">${statusText}</span>
                <span class="tool-call-toggle">▼</span>
            </div>
            <div class="tool-call-body">${argsSection}${resultSection}</div>
        `;

        container.appendChild(card);

        // collaborate 工具调用：在卡片后渲染协同过程的多 Agent 对话历史
        if (toolName === 'collaborate' && record.collaborationDetail) {
            this.appendCollaborationTimeline(container, record.collaborationDetail);
        }
};

    /**
     * 渲染协同过程的多 Agent 对话时间线。
     * 在 collaborate 工具卡片下方展示各 Agent 的逐轮发言，
     * 使用不同颜色区分不同角色，支持折叠/展开。
     *
     * @param {HTMLElement} container - 消息容器
     * @param {Object} detail - 协同详情 { mode, goal, participants, agentMessages, metrics, ... }
     */
GLaDOSConsole.prototype.appendCollaborationTimeline = function (container, detail) {
        const timeline = document.createElement('div');
        timeline.className = 'collaboration-timeline';

        const agentMessages = detail.agentMessages || [];
        const participants = detail.participants || [];
        const mode = detail.mode || '';
        const totalRounds = detail.totalRounds || 0;

        // 为每个参与者分配颜色
        const roleColors = ['#6366f1', '#ec4899', '#f59e0b', '#10b981', '#8b5cf6', '#ef4444'];
        const roleColorMap = {};
        participants.forEach((name, index) => {
            roleColorMap[name] = roleColors[index % roleColors.length];
        });

        // 标题栏（可折叠）
        const headerHtml = `
            <div class="collab-timeline-header" data-app-action="toggle-parent-class" data-app-target="collapsed">
                <span class="collab-timeline-icon">🤝</span>
                <span class="collab-timeline-title">协同过程 · ${this.escapeHtml(mode)} · ${totalRounds} 轮</span>
                <span class="collab-timeline-participants">${participants.map(p =>
                    `<span class="collab-participant-tag" style="background:${roleColorMap[p] || '#6366f1'}20;color:${roleColorMap[p] || '#6366f1'}">${this.escapeHtml(p)}</span>`
                ).join('')}</span>
                <span class="collab-timeline-toggle">▼</span>
            </div>
        `;

        // 对话消息列表
        let messagesHtml = '<div class="collab-timeline-body">';
        for (const msg of agentMessages) {
            const role = msg.agentRole || msg.agentId || 'Unknown';
            const color = roleColorMap[role] || '#6366f1';
            const content = msg.content || '';
            // 使用 marked 渲染 Markdown（如果可用）
            const renderedContent = (typeof marked !== 'undefined')
                ? marked.parse(content)
                : this.escapeHtml(content).replace(/\n/g, '<br>');

            messagesHtml += `
                <div class="collab-message">
                    <div class="collab-message-role" style="color:${color}">
                        <span class="collab-role-dot" style="background:${color}"></span>
                        ${this.escapeHtml(role)}
                    </div>
                    <div class="collab-message-content">${renderedContent}</div>
                </div>
            `;
        }
        messagesHtml += '</div>';

        timeline.innerHTML = headerHtml + messagesHtml;
        container.appendChild(timeline);
};

    /**
     * 加载左侧历史聊天会话列表，按天分组折叠显示
     */
GLaDOSConsole.prototype.loadChatSessions = async function () {
        try {
            const [sessionsResponse, channelsResponse] = await Promise.all([
                this.authFetch('/api/sessions'),
                this.authFetch('/api/channels')
            ]);
            const sessions = await sessionsResponse.json();
            const channels = channelsResponse.ok ? await channelsResponse.json() : [];
            this.botChannelEntries = this.buildBotChannelEntries(sessions, channels);
            const activeBotEntry = this.botChannelEntries.find(entry => entry.sessionKey === this.chatSessionId);
            if (activeBotEntry) {
                this.botChannelContext = {
                    channel: activeBotEntry.channel,
                    target: activeBotEntry.target || '',
                    enabled: activeBotEntry.enabled === true,
                    sessionKey: activeBotEntry.sessionKey
                };
            } else if (String(this.chatSessionId || '').startsWith('web:')) {
                this.botChannelContext = null;
            }
            
            // 只显示 web: 开头的会话，按时间戳降序排列
            const webSessions = sessions
                .filter(s => s.key.startsWith('web:'))
                .sort((a, b) => {
                    const tsA = parseInt(a.key.substring(4)) || 0;
                    const tsB = parseInt(b.key.substring(4)) || 0;
                    return tsB - tsA;
                });

            // 分离置顶和非置顶
            const pinned = webSessions.filter(s => this.isSessionPinned(s.key));
            const unpinned = webSessions.filter(s => !this.isSessionPinned(s.key));
            // 置顶按时间倒排
            pinned.sort((a, b) => {
                const tsA = parseInt(a.key.substring(4)) || 0;
                const tsB = parseInt(b.key.substring(4)) || 0;
                return tsB - tsA;
            });

            const historyDiv = document.getElementById('chatHistory');
            if (webSessions.length === 0 && this.botChannelEntries.length === 0) {
                historyDiv.innerHTML = '<div class="chat-history-empty">暂无对话历史</div>';
                this.syncBotChannelHistoryPolling();
                return;
            }

            function renderSessionItem(s, app) {
                const isActive = s.key === app.chatSessionId;
                const title = app.getSessionTitle(s.key, s.firstMessage);
                const starred = app.isSessionStarred(s.key);
                const isPinned = app.isSessionPinned(s.key);
                return `
                    <div class="chat-history-item ${isActive ? 'active' : ''}" data-session="${app.escapeHtml(s.key)}"
                         ${app.contextActionAttributes('onSessionContextMenu', [s.key])}>
                        ${isPinned ? '<span class="history-pin" title="已置顶">📌</span>' : ''}
                        <button class="history-star${starred ? ' starred' : ''}" ${app.actionAttributes('toggleStarSession', [s.key], { stopPropagation: true })} title="收藏">${starred ? '⭐' : '☆'}</button>
                        <span class="history-title">${app.escapeHtml(title)}</span>
                        <button class="history-delete" ${app.actionAttributes('deleteChatSession', [s.key], { stopPropagation: true })} title="删除">×</button>
                    </div>
                `;
            }

            let html = '';

            // BOT通道是固定系统分组：永远置于普通 Web 对话之前，不能改名、收藏或删除。
            if (this.botChannelEntries.length > 0) {
                html += '<div class="chat-history-group bot-channel-group" data-group-date="BOT通道">'
                    + '<div class="chat-history-group-header bot-channel-group-header">'
                    + '<span class="group-date-label"><span class="group-icon">📡</span>BOT通道</span>'
                    + '<span class="bot-channel-fixed-label">固定</span></div>'
                    + '<div class="chat-history-group-items">'
                    + this.botChannelEntries.map(entry => this.renderBotChannelItem(entry)).join('')
                    + '</div></div>';
            }

            // 置顶分组（始终展开）
            if (pinned.length > 0) {
                html += '<div class="chat-history-group" data-group-date="📌 置顶">'
                    + '<div class="chat-history-group-header" data-app-action="toggle-parent-class" data-app-target="collapsed">'
                    + '<span class="group-date-label"><span class="group-icon">📌</span>置顶</span>'
                    + '<span class="group-arrow">▾</span></div>'
                    + '<div class="chat-history-group-items">'
                    + pinned.map(s => renderSessionItem(s, this)).join('')
                    + '</div></div>';
            }

            // 按天分组（key 格式 web:<timestamp>）
            const todayLabel = this.formatDateLabel(new Date());
            const groups = new Map();
            for (const session of unpinned) {
                const timestamp = parseInt(session.key.substring(4)) || 0;
                const dateLabel = timestamp ? this.formatDateLabel(new Date(timestamp)) : 'Unknown';
                if (!groups.has(dateLabel)) groups.set(dateLabel, []);
                groups.get(dateLabel).push(session);
            }

            for (const [dateLabel, groupSessions] of groups) {
                const isToday = dateLabel === todayLabel;
                const collapsedClass = isToday ? '' : 'collapsed';
                const icon = dateLabel === 'Today' ? '⚡' : dateLabel === 'Yesterday' ? '🌙' : '🗓';
                html += '<div class="chat-history-group ' + collapsedClass + '" data-group-date="' + this.escapeHtml(dateLabel) + '">'
                    + '<div class="chat-history-group-header" data-app-action="toggle-parent-class" data-app-target="collapsed">'
                    + '<span class="group-date-label"><span class="group-icon">' + icon + '</span>' + this.escapeHtml(dateLabel) + '</span>'
                    + '<span class="group-arrow">▾</span></div>'
                    + '<div class="chat-history-group-items">'
                    + groupSessions.map(s => renderSessionItem(s, this)).join('')
                    + '</div></div>';
            }
            // 恢复之前的折叠状态（避免切换 session 时分组被重置折叠）
            const previousCollapsedGroups = new Set(
                [...historyDiv.querySelectorAll('.chat-history-group.collapsed')]
                    .map(el => el.dataset.groupDate)
            );

            historyDiv.innerHTML = html;

            // 有历史状态时按历史状态恢复，否则保持渲染时的默认状态（今天展开，其他折叠）
            if (previousCollapsedGroups.size > 0 || historyDiv.querySelectorAll('.chat-history-group').length > 0) {
                historyDiv.querySelectorAll('.chat-history-group').forEach(groupEl => {
                    const groupDate = groupEl.dataset.groupDate;
                    if (previousCollapsedGroups.has(groupDate)) {
                        groupEl.classList.add('collapsed');
                    } else if (previousCollapsedGroups.size > 0) {
                        groupEl.classList.remove('collapsed');
                    }
                });
            }

            // 自动展开包含当前活跃会话的分组
            var activeItem = historyDiv.querySelector('.chat-history-item.active');
            if (activeItem) {
                var activeGroup = activeItem.closest('.chat-history-group');
                if (activeGroup) {
                    activeGroup.classList.remove('collapsed');
                }
                // 滚动到活跃项可见
                activeItem.scrollIntoView({ block: 'nearest' });
            }

            // 绑定点击事件
            historyDiv.querySelectorAll('.chat-history-item').forEach(item => {
                item.addEventListener('click', () => {
                    const sessionKey = item.dataset.session;
                    if (item.dataset.botChannel) {
                        this.switchBotChannel(item.dataset.botChannel, item.dataset.botTarget || '',
                            item.dataset.botEnabled === 'true', sessionKey);
                    } else {
                        this.switchChatSession(sessionKey);
                    }
                });
                if (item.dataset.botChannel) {
                    item.addEventListener('contextmenu', (event) => {
                        event.preventDefault();
                        event.stopPropagation();
                        this.onBotChannelContextMenu(event, item.dataset.botChannel);
                    });
                }
            });

            // 搜索框（避免重复创建）
            let searchBox = document.getElementById('chatHistorySearch');
            if (!searchBox) {
                searchBox = document.createElement('input');
                searchBox.id = 'chatHistorySearch';
                searchBox.className = 'chat-history-search';
                searchBox.placeholder = '🔍 搜索对话…';
                searchBox.oninput = function () { app.filterChatSessions(this.value); };
                historyDiv.parentElement.appendChild(searchBox);
            }
            this.syncBotChannelHistoryPolling();
        } catch (error) {
            GLaDOSLogger.error('Failed to load chat sessions:', error);
        }
};

GLaDOSConsole.prototype.buildBotChannelEntries = function (sessions, channels) {
    const entries = new Map();
    (Array.isArray(channels) ? channels : []).forEach(channel => {
        const name = String(channel.name || '').trim();
        if (!name) return;
        entries.set(name, {
            channel: name, enabled: channel.enabled === true,
            sessionKey: '', target: '', historical: false, updated: 0
        });
    });

    (Array.isArray(sessions) ? sessions : [])
        .filter(session => session && session.protected === true && session.channel)
        .forEach(session => {
            const name = String(session.channel);
            const current = entries.get(name);
            if (!current || Number(session.updated || 0) >= current.updated) {
                entries.set(name, {
                    channel: name,
                    enabled: current ? current.enabled : false,
                    sessionKey: session.key,
                    target: session.chatId || '',
                    historical: true,
                    updated: Number(session.updated || 0)
                });
            }
        });
    return [...entries.values()]
        .filter(entry => entry.enabled || entry.historical)
        .sort((a, b) => a.channel.localeCompare(b.channel));
};

GLaDOSConsole.prototype.renderBotChannelItem = function (entry) {
    const active = entry.sessionKey === this.chatSessionId;
    const disabled = !entry.enabled;
    const status = disabled ? '（已禁用）' : (entry.historical ? '' : '（未建立会话）');
    return `<div class="chat-history-item bot-channel-item ${active ? 'active' : ''} ${disabled ? 'bot-channel-disabled' : ''}"
                 data-session="${this.escapeHtml(entry.sessionKey)}"
                 data-bot-channel="${this.escapeHtml(entry.channel)}"
                 data-bot-target="${this.escapeHtml(entry.target || '')}"
                 data-bot-enabled="${entry.enabled ? 'true' : 'false'}"
                 title="${disabled ? '通道已禁用，历史仍保留' : '通过此通道与外部会话通信'}">
                 <span class="bot-channel-icon">${disabled ? '◌' : '◉'}</span>
                 <span class="history-title">${this.escapeHtml(entry.channel)}${status}</span>
                 <span class="bot-channel-lock" title="BOT通道会话不可删除或改名">🔒</span>
            </div>`;
};

GLaDOSConsole.prototype.switchBotChannel = async function (channel, target, enabled, sessionKey) {
    if (!sessionKey) {
        // 外部消息不会主动刷新 Web 控制台。点击旧的“未建立会话”条目时，
        // 先重新读取一次真实会话，避免把页面初始状态误认为当前状态。
        await this.loadChatSessions();
        const refreshedEntry = (this.botChannelEntries || [])
            .find(entry => entry.channel === channel && entry.sessionKey);
        if (!refreshedEntry) {
            this.showToast('该 BOT 通道尚无外部会话，请先从外部通道发起一条消息', 'warning');
            return;
        }
        target = refreshedEntry.target || '';
        enabled = refreshedEntry.enabled === true;
        sessionKey = refreshedEntry.sessionKey;
    }
    this.botChannelContext = { channel, target: target || '', enabled: enabled === true, sessionKey };
    this.chatSessionId = sessionKey;
    localStorage.setItem('glados_chat_session', this.chatSessionId);
    if (!this.isCurrentSessionTaskRunning()) {
        this.resetChatSendButton();
        document.getElementById('runningTaskBanner')?.remove();
        this.removeStreamingResponsePreview();
    }
    this.loadChatHistory();
    this.loadChatSessions();
};

GLaDOSConsole.prototype.onBotChannelContextMenu = function (event, channel) {
    this.showContextMenu(event, [
        {
            label: '🆕 开始新会话',
            icon: '',
            onClick: () => this.startNewBotChannelSession(channel)
        }
    ]);
};

GLaDOSConsole.prototype.startNewBotChannelSession = async function (channel) {
    const confirmed = await this.customConfirm(
        `开始 ${channel} 新会话？这会清空该 BOT 通道的全部历史会话，操作不可撤销。`,
        '开始新会话', '清空并开始', '取消');
    if (!confirmed) return;

    const previousContext = this.botChannelContext
        && this.botChannelContext.channel === channel
        ? { ...this.botChannelContext } : null;
    try {
        const response = await this.authFetch('/api/sessions/reset-channel', {
            method: 'POST',
            headers: { 'Content-Type': 'application/json' },
            body: JSON.stringify({ channel })
        });
        const result = await response.json();
        if (!response.ok) {
            this.showToast(result.error || 'BOT 通道新会话启动失败', 'error');
            return;
        }

        if (previousContext) {
            this.botChannelContext = previousContext;
            this.chatSessionId = previousContext.sessionKey;
            localStorage.setItem('glados_chat_session', this.chatSessionId);
        }
        this._botHistoryRefreshSignature = '';
        await this.loadChatHistory();
        await this.loadChatSessions();
        this.showToast(`${channel} 已清空历史并开始新会话`, 'success');
    } catch (error) {
        this.showToast('BOT 通道新会话启动失败：' + error.message, 'error');
    }
};

    /**
     * 将 Date 格式化为日期分组标签，今天显示 "Today"，昨天显示 "Yesterday"，其余显示 yyyy/M/d
     */
GLaDOSConsole.prototype.formatDateLabel = function (date) {
        const today = new Date();
        const todayStr = `${today.getFullYear()}/${today.getMonth() + 1}/${today.getDate()}`;
        const dateStr = `${date.getFullYear()}/${date.getMonth() + 1}/${date.getDate()}`;
        if (dateStr === todayStr) return 'Today';
        const yesterday = new Date(today);
        yesterday.setDate(today.getDate() - 1);
        const yesterdayStr = `${yesterday.getFullYear()}/${yesterday.getMonth() + 1}/${yesterday.getDate()}`;
        if (dateStr === yesterdayStr) return 'Yesterday';
        return dateStr;
};

    /**
     * 从会话 key 和 firstMessage 提取标题。
     * 优先级：localStorage 缓存的用户首条消息 > 后端返回的 firstMessage > 降级显示时间
     */
GLaDOSConsole.prototype.extractChatTitle = function (key, firstMessage) {
        // 优先读 localStorage 中缓存的首条用户消息（服务重启后后端内存丢失时的兜底）
        const cachedTitle = localStorage.getItem(`glados_title_${key}`);
        if (cachedTitle && cachedTitle.trim()) {
            return cachedTitle.trim();
        }
        if (firstMessage && firstMessage.trim()) {
            return firstMessage.trim();
        }
        // 降级：从时间戳生成友好的时间字符串
        if (key.startsWith('web:')) {
            const timestamp = key.substring(4);
            if (/^\d+$/.test(timestamp)) {
                const date = new Date(parseInt(timestamp));
                return date.toLocaleString([], {
                    month: 'numeric', day: 'numeric',
                    hour: '2-digit', minute: '2-digit'
                });
            }
            return timestamp === 'default' ? 'Default Chat' : timestamp;
        }
        return key;
};

    /**
     * 切换到指定聊天会话
     */
GLaDOSConsole.prototype.switchChatSession = function (sessionKey) {
        this.botChannelContext = null;
        this.syncBotChannelHistoryPolling();
        this.chatSessionId = sessionKey;
        localStorage.setItem('glados_chat_session', this.chatSessionId);
        if (!this.isCurrentSessionTaskRunning()) {
            this.resetChatSendButton();
            document.getElementById('runningTaskBanner')?.remove();
            this.removeStreamingResponsePreview();
        }
        this.loadChatHistory();
        this.loadChatSessions();
};

    /**
     * 删除聊天会话
     */
GLaDOSConsole.prototype.deleteChatSession = async function (key) {
    if (this.isBotChannelSession(key)) {
        this.showToast('BOT通道会话不能删除', 'warning');
        return;
    }
    if (this.isSessionStarred(key)) {
            this.showToast('⭐ 已收藏的对话不能删除，请先取消收藏', 'warning');
            return;
        }
        if (!await this.customConfirm('确定要删除此对话吗？', '删除对话', '删除', '取消')) return;
        try {
            await this.authFetch(`/api/sessions/${encodeURIComponent(key)}`, { method: 'DELETE' });
            // 清除该会话缓存的标题
            localStorage.removeItem(`glados_title_${key}`);
            // 如果删除的是当前会话，切换到新会话
            if (key === this.chatSessionId) {
                this.chatSessionId = 'web:default';
                localStorage.setItem('glados_chat_session', this.chatSessionId);
                document.getElementById('chatMessages').innerHTML = this.getWelcomeHtml();
                this.bindQuickPrompts();
            }
            this.loadChatSessions();
        } catch (error) {
            GLaDOSLogger.error('Failed to delete chat session:', error);
        }
};

GLaDOSConsole.prototype.isBotChannelSession = function (key) {
    const value = String(key || '');
    return value.startsWith('bot:') ||
        (!value.startsWith('web:') && !value.startsWith('cron-') &&
            !value.startsWith('heartbeat:') && value.includes(':'));
};

    /**
     * 发送按钮点击处理：运行中点击 = 中断任务；空闲时点击 = 发送消息。
     */
GLaDOSConsole.prototype.sendButtonClick = async function () {
        // 正在执行中：有内容时排队；空输入时才中断。
        if (this.currentAbortController) {
            if (!this.isCurrentSessionTaskRunning()) {
                this.showToast('另一个对话正在生成回复，完成后再发送新消息', 'warning');
                return;
            }
            const input = document.getElementById('chatInput');
            if ((input && input.value.trim()) || this.pendingFiles.length > 0) {
                this.sendMessage();
                return;
            }
            this.abortCurrentTask();
            return;
        }
        this.sendMessage();
    };

GLaDOSConsole.prototype.sendMessage = async function () {
        const input = document.getElementById('chatInput');
        const sendBtn = document.getElementById('sendBtn');
        const sessionId = this.chatSessionId;
        const message = input.value.trim();
        const hasFiles = this.pendingFiles.length > 0;
        const botContext = this.botChannelContext;

        if (botContext) {
            if (!botContext.enabled) {
                this.showToast('当前 BOT 通道已禁用，只能查看历史对话', 'warning');
                return;
            }
            const target = (botContext.target || '').trim();
            if (!target) {
                this.showToast('当前 BOT 会话没有可用的外部目标', 'warning');
                return;
            }
            botContext.target = target;
        }

        if (this.currentAbortController && !this.isCurrentSessionTaskRunning()) {
            this.showToast('另一个对话正在生成回复，完成后再发送新消息', 'warning');
            return;
        }

        // 如果正在执行中且用户输入了新内容或附件，将消息放入队列等待当前任务完成后自动发送
        if (this.isCurrentSessionTaskRunning() && (message || hasFiles)) {
            // 清空输入框，让用户明确知道消息已被接收
            input.value = '';
            input.style.height = 'auto';
            if (!this._pendingMessageQueue) this._pendingMessageQueue = [];
            this._pendingMessageQueue.push({ message: message, files: this.pendingFiles.slice() });
            this.clearPendingImages();
            // 在聊天窗口渲染一条带 ⏳ 状态的用户消息气泡，给用户明确反馈
            this.addQueuedMessageBubble(this._pendingMessageQueue[this._pendingMessageQueue.length - 1]);
            this.renderQueuedMessageList();
            this.updateSendButtonMode();
            return;
        }
        // 如果正在执行中且无输入内容和附件（Enter 空消息），不中断，直接忽略
        if (this.isCurrentSessionTaskRunning() && !message && !hasFiles) {
            return;
        }

        if (!message && !hasFiles) return;

        input.value = '';
        input.style.height = 'auto';

        // 记录本次请求开始时间（用于计算响应耗时）
        var requestStartTime = Date.now();

        // 进入运行状态：按钮变为停止按钮
        const taskController = new AbortController();
        this.currentAbortController = taskController;
        this.activeChatSessionId = sessionId;
        sendBtn.classList.add('loading');
        sendBtn.classList.remove('queue-ready');
        sendBtn.disabled = false;
        sendBtn.innerHTML = '<svg width="18" height="18" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round"><rect x="6" y="6" width="12" height="12" rx="2"/></svg>';
        sendBtn.title = '停止生成';

        const messagesDiv = document.getElementById('chatMessages');
        
        // Remove welcome message
        const welcome = messagesDiv.querySelector('.chat-welcome');
        if (welcome) welcome.remove();

        // 重置当前轮次的 Token 消耗累计和思考过程块
        this._currentTurnTokens = null;
        this._currentThinkingBlock = null;

        // 上传文件并获取文件路径
        let filePaths = [];
        let uploadedAttachments = [];
        if (hasFiles) {
            try {
                const pendingFiles = this.pendingFiles.slice();
                const uploadResp = await this.authFetch('/api/upload', {
                    method: 'POST',
                    headers: { 'Content-Type': 'application/json' },
                    body: JSON.stringify({ images: this.pendingFiles })
                });
                const uploadResult = await uploadResp.json();
                if (!uploadResp.ok) throw new Error(uploadResult.error || '文件上传失败');
                filePaths = uploadResult.files || [];
                uploadedAttachments = uploadResult.attachments || filePaths.map((path, index) => ({
                    path,
                    name: pendingFiles[index]?.name || path.split('/').pop(),
                    type: pendingFiles[index]?.type || ''
                }));
            } catch (err) {
                GLaDOSLogger.error('Failed to upload files:', err);
                input.value = message;
                input.style.height = 'auto';
                if (this.currentAbortController === taskController) {
                    this.currentAbortController = null;
                    this.activeChatSessionId = null;
                    this.resetChatSendButton();
                }
                this.showToast('附件上传失败，消息未发送，请检查后重试', 'error');
                input.focus();
                return;
            }
        }

        // 如果是该会话的第一条消息，缓存到 localStorage 作为会话标题
        // （后端内存会话重启后丢失，localStorage 可跨重启保持标题）
        const titleKey = `glados_title_${sessionId}`;
        if (message && !localStorage.getItem(titleKey)) {
            const titleText = message.length > 30 ? message.substring(0, 30) + '…' : message;
            localStorage.setItem(titleKey, titleText);
            // 立即刷新会话列表，让新标题在左侧显示
            this.loadChatSessions();
        }

        // Add user message (包含文件)
        this.addMessage(message, 'user', filePaths);
        this.clearPendingImages();

        // Add assistant message placeholder for streaming
        const assistantDiv = document.createElement('div');
        assistantDiv.className = 'message assistant';
        assistantDiv.innerHTML = '<div class="message-content"></div>';
        messagesDiv.appendChild(assistantDiv);
        messagesDiv.scrollTop = messagesDiv.scrollHeight;

        const contentDiv = assistantDiv.querySelector('.message-content');

        // 渲染状态：跟踪当前正在流式输出的文本内容 div 和工具调用卡片
        let currentTextContent = '';
        let currentTextDiv = null;
        // toolCardMap: toolName -> { card, statusEl, bodyEl, resultEl, spinnerEl }
        const toolCardMap = {};
        // subagentCardMap: taskId -> { card, bodyEl, statusEl, contentBuffer }
        const subagentCardMap = {};
        const textRenderState = { timer: null, render: null };
        const STREAM_RENDER_INTERVAL_MS = 100;
        const MAX_SUBAGENT_PREVIEW_CHARS = 48000;
        const MAX_STREAM_CONTENT_CHARS = 128 * 1024;
        let scrollFrame = 0;

        const appendStreamContent = (content) => {
            const next = String(content || '');
            if (currentTextContent.length + next.length > MAX_STREAM_CONTENT_CHARS) {
                throw new Error('流式响应超过客户端安全上限，已停止接收');
            }
            currentTextContent += next;
        };

        const scheduleScroll = () => {
            if (scrollFrame) return;
            scrollFrame = requestAnimationFrame(() => {
                scrollFrame = 0;
                if (this.chatSessionId !== sessionId) return;
                // 仅当用户停留在底部（或未上翻）时才自动跟随滚动；
                // 用户向上翻看历史时保持静默输出，不抢走滚动位置。
                if (this._chatPinnedToBottom !== false) {
                    messagesDiv.scrollTop = messagesDiv.scrollHeight;
                }
            });
        };

        const scheduleRender = (state, render) => {
            state.render = render;
            if (state.timer) return;
            state.timer = setTimeout(() => {
                state.timer = null;
                if (state.render) state.render();
            }, STREAM_RENDER_INTERVAL_MS);
        };

        const flushRender = state => {
            if (state.timer) {
                clearTimeout(state.timer);
                state.timer = null;
            }
            if (state.render) state.render();
        };

        const previewContent = (content, maxChars) => content.length <= maxChars
            ? content
            : content.substring(0, maxChars)
                + '\n\n> 实时预览已限制为 ' + maxChars.toLocaleString()
                + ' 个字符，任务完成后显示精简结果。';

        /**
         * 获取或创建当前文本输出区域（用于流式追加 CONTENT 事件）。
         * 每次工具调用前后都会创建新的文本区域，保持内容与卡片的视觉分离。
         */
        const getOrCreateTextDiv = () => {
            if (!currentTextDiv) {
                currentTextDiv = document.createElement('div');
                currentTextDiv.className = 'message-content-text';
                contentDiv.appendChild(currentTextDiv);
            }
            return currentTextDiv;
        };

        /**
         * 将当前文本区域用 Markdown 渲染并封闭，下次 CONTENT 事件将新建文本区域。
         */
        const finalizeCurrentText = () => {
            if (currentTextDiv && currentTextContent) {
                flushRender(textRenderState);
                // 流式阶段已经实时用 marked.parse 渲染，这里只需去掉流式光标，确保最终状态干净
                if (typeof marked !== 'undefined') {
                    currentTextDiv.classList.add('markdown-body');
                    currentTextDiv.style.whiteSpace = '';
                    currentTextDiv.innerHTML = app.renderFileImages(marked.parse(app.rewriteLocalUrls(currentTextContent)));
                } else {
                    currentTextDiv.style.whiteSpace = 'pre-wrap';
                    currentTextDiv.textContent = currentTextContent;
                }
            }
            currentTextDiv = null;
            currentTextContent = '';

            // 一段文本结束后，结束当前思考过程块（下一次 LLM 调用会创建新的）
            if (this._currentThinkingBlock) {
                this._currentThinkingBlock.parentElement?.classList.add('collapsed');
                this._currentThinkingBlock = null;
            }
            
            // 渲染 Mermaid 图表
            setTimeout(() => {
                if (typeof app !== 'undefined' && app.renderMermaidCharts) {
                    app.renderMermaidCharts();
                }
            }, 100);
        };

        /**
         * 处理 TOOL_START 事件：创建工具调用卡片，显示工具名和运行状态。
         */
        const handleToolStart = (event) => {
            finalizeCurrentText();

            const toolName = event.tool || 'unknown';
            const args = event.args || {};

            const card = document.createElement('div');
            card.className = 'tool-call-card';

            // 将参数格式化为可读文本，还原 JSON 字符串中的转义换行符
            const argsText = Object.keys(args).length > 0
                ? JSON.stringify(args, null, 2).replace(/\\n/g, '\n').replace(/\\t/g, '\t')
                : '';

            const argsSection = argsText
                ? `<div class="tool-call-section"><div class="tool-call-section-label">参数</div><div class="tool-call-args">${this.escapeHtml(argsText)}</div></div>`
                : '';
            card.innerHTML = `<div class="tool-call-header" data-app-action="toggle-parent-class" data-app-target="expanded"><span class="tool-call-icon">🔧</span><span class="tool-call-name">${this.escapeHtml(toolName)}</span><span class="tool-call-status running"><span class="tool-call-spinner"></span>运行中</span><span class="tool-call-toggle">▼</span></div><div class="tool-call-body">${argsSection}<div class="tool-call-section tool-call-result-section" style="display:none"><div class="tool-call-section-label">结果</div><div class="tool-call-result"></div></div></div>`;

            contentDiv.appendChild(card);
            toolCardMap[toolName] = {
                card,
                statusEl: card.querySelector('.tool-call-status'),
                resultSectionEl: card.querySelector('.tool-call-result-section'),
                resultEl: card.querySelector('.tool-call-result'),
            };
        };

        /**
         * 处理 TOOL_END 事件：更新工具调用卡片状态，显示结果。
         */
        const handleToolEnd = (event) => {
            const toolName = event.tool || 'unknown';
            const success = event.success !== false;
            const result = event.result || '';
            const cardInfo = toolCardMap[toolName];

            if (cardInfo) {
                const { statusEl, resultSectionEl, resultEl } = cardInfo;

                // 更新状态图标
                statusEl.className = `tool-call-status ${success ? 'success' : 'error'}`;
                statusEl.innerHTML = success ? '✅ 完成' : '❌ 失败';

                // 显示结果（截断过长内容）
                const displayResult = result.length > 2000
                    ? result.substring(0, 2000) + '\n... (内容已截断)'
                    : result;
                resultEl.textContent = displayResult;
                if (!success) resultEl.classList.add('error-result');
                resultSectionEl.style.display = '';

                delete toolCardMap[toolName];
            }

            // 工具调用结束后，下一段文本需要新建文本区域
            currentTextDiv = null;
            currentTextContent = '';
        };

        /**
         * 处理 SUBAGENT_START 事件：创建子代理卡片。
         */
        const handleSubagentStart = (event) => {
            finalizeCurrentText();

            const taskId = event.taskId || 'unknown';
            const label = event.label || '';
            const task = event.task || '';
            const displayName = label || task.substring(0, 40) || '子代理';

            const card = document.createElement('div');
            card.className = 'subagent-card';
            card.innerHTML = `<div class="subagent-header" data-app-action="toggle-parent-class" data-app-target="expanded"><span class="tool-call-icon">👤</span><span class="subagent-name">${this.escapeHtml(displayName)}</span><span class="subagent-status"><span class="tool-call-spinner"></span>执行中</span><span class="tool-call-toggle">▼</span></div><div class="subagent-body"></div>`;

            contentDiv.appendChild(card);
            subagentCardMap[taskId] = {
                card,
                bodyEl: card.querySelector('.subagent-body'),
                statusEl: card.querySelector('.subagent-status'),
                contentBuffer: '',
                contentTruncated: false,
                completed: false,
                renderState: { timer: null, render: null },
            };
            const cardInfo = subagentCardMap[taskId];
            const header = card.querySelector('.subagent-header');
            header?.removeAttribute('onclick');
            header?.addEventListener('click', () => {
                card.classList.toggle('expanded');
                if (card.classList.contains('expanded')) flushRender(cardInfo.renderState);
            });
        };

        /**
         * 处理 SUBAGENT_CONTENT 事件：将子代理输出追加到卡片内容区。
         */
        const handleSubagentContent = (event) => {
            const taskId = event.taskId || 'unknown';
            const content = event.content || '';
            const cardInfo = subagentCardMap[taskId];
            if (cardInfo) {
                if (cardInfo.contentBuffer.length < MAX_SUBAGENT_PREVIEW_CHARS) {
                    const remaining = MAX_SUBAGENT_PREVIEW_CHARS - cardInfo.contentBuffer.length;
                    cardInfo.contentBuffer += content.substring(0, remaining);
                    if (content.length > remaining) cardInfo.contentTruncated = true;
                } else {
                    cardInfo.contentTruncated = true;
                }
                const render = () => {
                    const displayContent = previewContent(cardInfo.contentBuffer, MAX_SUBAGENT_PREVIEW_CHARS);
                    if (typeof marked !== 'undefined') {
                        cardInfo.bodyEl.classList.add('markdown-body');
                        cardInfo.bodyEl.style.whiteSpace = '';
                        cardInfo.bodyEl.innerHTML = marked.parse(displayContent)
                            + (cardInfo.completed ? '' : '<span class="streaming-cursor"></span>');
                    } else {
                        cardInfo.bodyEl.style.whiteSpace = 'pre-wrap';
                        cardInfo.bodyEl.textContent = displayContent;
                        if (!cardInfo.completed) {
                            const cursor = document.createElement('span');
                            cursor.className = 'streaming-cursor';
                            cardInfo.bodyEl.appendChild(cursor);
                        }
                    }
                };
                cardInfo.renderState.render = render;
                if (cardInfo.card.classList.contains('expanded')) {
                    scheduleRender(cardInfo.renderState, render);
                }
            }
        };

        /**
         * 处理 SUBAGENT_END 事件：更新子代理卡片状态。
         */
        const handleSubagentEnd = (event) => {
            const taskId = event.taskId || 'unknown';
            const success = event.success !== false;
            const cardInfo = subagentCardMap[taskId];
            if (cardInfo) {
                if (!cardInfo.contentBuffer && event.result) {
                    cardInfo.contentBuffer = String(event.result).substring(0, MAX_SUBAGENT_PREVIEW_CHARS);
                    cardInfo.contentTruncated = String(event.result).length > MAX_SUBAGENT_PREVIEW_CHARS;
                    cardInfo.renderState.render = () => {
                        const displayContent = previewContent(cardInfo.contentBuffer, MAX_SUBAGENT_PREVIEW_CHARS);
                        if (typeof marked !== 'undefined') {
                            cardInfo.bodyEl.classList.add('markdown-body');
                            cardInfo.bodyEl.style.whiteSpace = '';
                            cardInfo.bodyEl.innerHTML = marked.parse(displayContent);
                        } else {
                            cardInfo.bodyEl.style.whiteSpace = 'pre-wrap';
                            cardInfo.bodyEl.textContent = displayContent;
                        }
                    };
                }
                cardInfo.statusEl.className = `subagent-status ${success ? 'success' : 'error'}`;
                cardInfo.statusEl.innerHTML = success ? '✅ 完成' : '❌ 失败';
                // 最终渲染 Markdown 并移除流式光标
                cardInfo.completed = true;
                if (cardInfo.card.classList.contains('expanded')) {
                    flushRender(cardInfo.renderState);
                }
                cardInfo.bodyEl.querySelectorAll('.streaming-cursor').forEach(el => el.remove());
                delete subagentCardMap[taskId];
            }
            currentTextDiv = null;
            currentTextContent = '';
        };

        /**
         * 处理单个 SSE JSON 事件，根据 type 分发到对应的渲染函数。
         */
        const handleSseEvent = (jsonStr) => {
            let event;
            try {
                event = JSON.parse(jsonStr);
            } catch {
                // 非 JSON 格式（旧版兼容）：作为普通文本追加
                const textDiv = getOrCreateTextDiv();
                appendStreamContent(jsonStr);
                textDiv.style.whiteSpace = 'pre-wrap';
                textDiv.textContent = currentTextContent;
                const legacyCursor = document.createElement('span');
                legacyCursor.className = 'streaming-cursor';
                textDiv.appendChild(legacyCursor);
                return;
            }

            switch (event.type) {
                case 'CONTENT': {
                    const textDiv = getOrCreateTextDiv();
                    appendStreamContent(event.content);
                    // 流式阶段实时用 marked.parse 渲染，保证列表等 Markdown 结构正确显示
                    scheduleRender(textRenderState, () => {
                        if (typeof marked !== 'undefined') {
                            textDiv.classList.add('markdown-body');
                            textDiv.style.whiteSpace = '';
                            textDiv.innerHTML = marked.parse(currentTextContent) + '<span class="streaming-cursor"></span>';
                        } else {
                            textDiv.style.whiteSpace = 'pre-wrap';
                            textDiv.textContent = currentTextContent;
                            const cursor = document.createElement('span');
                            cursor.className = 'streaming-cursor';
                            textDiv.appendChild(cursor);
                        }
                    });
                    break;
                }
                case 'THINKING': {
                    // 获取或创建可折叠的思考过程块
                    if (!this._currentThinkingBlock) {
                        const wrapper = document.createElement('div');
                        wrapper.className = 'thinking-block';
                        wrapper.innerHTML = '<div class="thinking-header" data-app-action="toggle-parent-class" data-app-target="collapsed">💭 思考过程 <span class="thinking-toggle">▼</span></div><div class="thinking-content"></div>';
                        contentDiv.appendChild(wrapper);
                        this._currentThinkingBlock = wrapper.querySelector('.thinking-content');
                    }
                    // 追加思考内容（保留换行）
                    const chunk = document.createElement('span');
                    chunk.textContent = event.content || '';
                    this._currentThinkingBlock.appendChild(chunk);
                    break;
                }
                case 'TOOL_START':
                    handleToolStart(event);
                    break;
                case 'TOOL_END':
                    handleToolEnd(event);
                    break;
                case 'SUBAGENT_START':
                    handleSubagentStart(event);
                    break;
                case 'SUBAGENT_CONTENT':
                    handleSubagentContent(event);
                    break;
                case 'SUBAGENT_END':
                    handleSubagentEnd(event);
                    break;
                case 'COLLABORATE_START': {
                    finalizeCurrentText();
                    // 创建协同卡片（类似子代理卡片，默认展开）
                    const collabCard = document.createElement('div');
                    collabCard.className = 'subagent-card expanded';
                    collabCard.dataset.collabCard = 'true';
                    const collabTopic = event.topic || '';
                    const collabDisplayName = collabTopic.length > 40 ? collabTopic.substring(0, 40) + '…' : collabTopic;
                    const collabMode = event.mode || 'DISCUSS';
                    
                    // 添加进度条和统计信息
                    collabCard.innerHTML = `
                        <div class="subagent-header" data-app-action="toggle-parent-class" data-app-target="expanded">
                            <span class="tool-call-icon">🤝</span>
                            <span class="subagent-name">${this.escapeHtml(collabDisplayName || '多 Agent 协同')}</span>
                            <span class="subagent-status"><span class="tool-call-spinner"></span>协同中</span>
                            <span class="tool-call-toggle">▼</span>
                        </div>
                        <div class="subagent-body" style="display:block">
                            <div class="collab-progress-info">
                                <div class="progress-bar-container">
                                    <div class="progress-bar" style="width: 0%" id="collabProgressBar"></div>
                                </div>
                                <div class="progress-stats">
                                    <span id="collabRoundInfo">准备中...</span>
                                    <span id="collabTimeInfo">已用时: 0s</span>
                                </div>
                            </div>
                        </div>
                    `;
                    contentDiv.appendChild(collabCard);
                    // 将协同卡片的 body 作为后续 Agent 发言的容器
                    currentTextDiv = null;
                    currentTextContent = '';
                    // 保存协同卡片引用，供后续事件使用
                    this._currentCollabCard = collabCard;
                    this._currentCollabBody = collabCard.querySelector('.subagent-body');
                    this._collabStartTime = Date.now();
                    this._collabCurrentRound = 0;
                    this._collabMaxRounds = 0;
                    // 启动计时器更新
                    this._startCollabTimer();
                    break;
                }
                case 'COLLABORATE_AGENT': {
                    // 完整消息（非流式模式下使用）
                    finalizeCurrentText();
                    const collabBody = this._currentCollabBody || contentDiv;
                    const agentDiv = document.createElement('div');
                    agentDiv.className = 'collab-agent-message';
                    const agentName = event.agent || 'Agent';
                    const agentContent = event.content || '';
                    const renderedContent = (typeof marked !== 'undefined')
                        ? marked.parse(agentContent)
                        : this.escapeHtml(agentContent).replace(/\n/g, '<br>');
                    agentDiv.innerHTML = `<div class="collab-agent-name">💬 ${this.escapeHtml(agentName)}</div><div class="collab-agent-content markdown-body">${renderedContent}</div>`;
                    collabBody.appendChild(agentDiv);
                    currentTextDiv = null;
                    currentTextContent = '';
                    break;
                }
                case 'COLLABORATE_AGENT_CHUNK': {
                    // 流式增量：逐 chunk 追加到当前 Agent 的发言区域
                    const chunkAgent = event.agent || 'Agent';
                    const chunkContent = event.content || '';
                    const chunkCollabBody = this._currentCollabBody || contentDiv;
                    if (!currentTextDiv || currentTextDiv.dataset.collabAgent !== chunkAgent) {
                        // 新 Agent 开始发言，创建新的发言区域
                        finalizeCurrentText();
                        const agentBlock = document.createElement('div');
                        agentBlock.className = 'collab-agent-message';
                        agentBlock.innerHTML = `<div class="collab-agent-name">💬 ${this.escapeHtml(chunkAgent)}</div><div class="collab-agent-content"></div>`;
                        chunkCollabBody.appendChild(agentBlock);
                        currentTextDiv = agentBlock.querySelector('.collab-agent-content');
                        currentTextDiv.dataset.collabAgent = chunkAgent;
                        currentTextContent = '';
                    }
                    appendStreamContent(chunkContent);
                    if (typeof marked !== 'undefined') {
                        currentTextDiv.classList.add('markdown-body');
                        currentTextDiv.innerHTML = app.renderFileImages(marked.parse(app.rewriteLocalUrls(currentTextContent))) + '<span class="streaming-cursor"></span>';
                    } else {
                        currentTextDiv.innerHTML = this.escapeHtml(currentTextContent).replace(/\n/g, '<br>') + '<span class="streaming-cursor"></span>';
                    }
                    break;
                }
                case 'COLLABORATE_ROUND': {
                    // 接收轮次更新事件
                    this._collabCurrentRound = event.currentRound || 0;
                    this._collabMaxRounds = event.maxRounds || 0;
                    this._updateCollabProgress();
                    break;
                }
                case 'COLLABORATE_END': {
                    finalizeCurrentText();
                    // 停止计时器
                    this._stopCollabTimer();
                    // 更新协同卡片状态
                    if (this._currentCollabCard) {
                        const statusEl = this._currentCollabCard.querySelector('.subagent-status');
                        if (statusEl) {
                            statusEl.className = 'subagent-status success';
                            statusEl.innerHTML = '✅ 完成';
                        }
                        // 更新进度条为100%
                        const progressBar = this._currentCollabCard.querySelector('#collabProgressBar');
                        if (progressBar) {
                            progressBar.style.width = '100%';
                        }
                        // 移除流式光标
                        this._currentCollabCard.querySelectorAll('.streaming-cursor').forEach(el => el.remove());
                        this._currentCollabCard = null;
                        this._currentCollabBody = null;
                    }
                    currentTextDiv = null;
                    break;
                }
                case 'TOKEN_USAGE': {
                    // Token 消耗事件：区分"本轮累计"与"最近一次请求上下文"两套口径，禁止混用。
                    // 累计值（cumulative* / llmCallCount）随事件累加；
                    // requestPromptTokens / modelContextWindow / contextSource 始终覆盖为最近一次请求的值，不累加。
                    const promptTokens = event.promptTokens || 0;
                    const completionTokens = event.completionTokens || 0;
                    const totalTokens = event.totalTokens || 0;
                    const requestPromptTokens = event.requestPromptTokens !== undefined
                        ? event.requestPromptTokens : promptTokens;
                    const modelContextWindow = event.modelContextWindow || 0;
                    const contextSource = event.contextSource || 'unknown';
                    const contextWindowSource = event.contextWindowSource || 'fallback';

                    if (!this._currentTurnTokens) {
                        this._currentTurnTokens = {
                            cumulativePromptTokens: 0,
                            cumulativeCompletionTokens: 0,
                            cumulativeTotalTokens: 0,
                            llmCallCount: 0,
                            requestPromptTokens: 0,
                            modelContextWindow: 0,
                            contextSource: 'unknown',
                            contextWindowSource: 'fallback'
                        };
                    }
                    const turnState = this._currentTurnTokens;
                    turnState.cumulativePromptTokens += promptTokens;
                    turnState.cumulativeCompletionTokens += completionTokens;
                    turnState.cumulativeTotalTokens += totalTokens;
                    turnState.llmCallCount += 1;
                    // 以下四项始终覆盖为最近一次请求的值，不累加。
                    turnState.requestPromptTokens = requestPromptTokens;
                    if (modelContextWindow > 0) {
                        turnState.modelContextWindow = modelContextWindow;
                    }
                    turnState.contextSource = contextSource;
                    turnState.contextWindowSource = contextWindowSource;

                    // 仅更新 assistant 消息气泡下的 Token 信息
                    this.appendTokenInfo(assistantDiv, this._currentTurnTokens);
                    break;
                }
                default: {
                    // 未知事件类型：尝试作为文本内容处理
                    const fallbackContent = event.content || event.result || '';
                    if (fallbackContent) {
                        const textDiv = getOrCreateTextDiv();
                        appendStreamContent(fallbackContent);
                        textDiv.innerHTML = this.escapeHtml(currentTextContent).replace(/\n/g, '<br>') + '<span class="streaming-cursor"></span>';
                    }
                }
            }
        };

        try {
            // 使用流式 API，包含文件路径
            const response = await this.authFetch('/api/chat/stream', {
                method: 'POST',
                headers: { 'Content-Type': 'application/json' },
                body: JSON.stringify({ 
                    message, 
                    sessionId,
                    outboundChannel: botContext ? botContext.channel : undefined,
                    outboundChatId: botContext ? botContext.target : undefined,
                    // images 保留给旧后端；新后端优先使用 attachments，携带原始文件名。
                    images: filePaths.length > 0 ? filePaths : undefined,
                    attachments: uploadedAttachments.length > 0 ? uploadedAttachments : undefined
                }),
                signal: taskController.signal
            });

            if (!response.ok) {
                let detail = '';
                try {
                    const errorBody = await response.json();
                    detail = errorBody.error || errorBody.message || '';
                } catch (ignored) {
                    // Some reverse proxies return an empty/non-JSON error body.
                }
                if (response.status === 413) {
                    throw new Error(detail || '请求内容过大，请减少附件或消息长度后重试');
                }
                throw new Error(detail || `请求失败（HTTP ${response.status}）`);
            }

            const reader = response.body.getReader();
            const decoder = new TextDecoder();
            // 用于跨 chunk 拼接不完整行（网络缓冲区可能在行中间切断）
            let lineBuffer = '';
            let streamDone = false;
            var streamDoneProperly = false;   // 是否收到 [DONE] 信号正常结束（var 提升作用域）

            while (!streamDone) {
                const { done, value } = await reader.read();
                if (done) break;

                // 将新数据追加到行缓冲区
                lineBuffer += decoder.decode(value, { stream: true });

                // 按换行符切分，最后一段可能不完整，留在 buffer 里
                const lines = lineBuffer.split('\n');
                lineBuffer = lines.pop(); // 最后一段（可能不完整）留存

                for (const line of lines) {
                    if (!line.startsWith('data:')) continue;

                    const data = line.slice(5).replace(/^ /, '');
                    if (data === '[DONE]') {
                        streamDone = true;
                        streamDoneProperly = true;
                        GLaDOSLogger.debug('[SSE] 收到 [DONE] 信号，流正常结束');
                        break;
                    } else if (this.chatSessionId !== sessionId) {
                        // 会话已切换：保持网络流读取和服务端持久化，但不再写入新会话的 DOM。
                        continue;
                    } else if (data.startsWith('[ERROR]')) {
                        const errorText = data.slice(7);
                        const textDiv = getOrCreateTextDiv();
                        appendStreamContent(errorText);
                        textDiv.innerHTML = this.escapeHtml(currentTextContent).replace(/\n/g, '<br>');
                        streamDone = true;
                        break;
                    } else {
                        // 每个 data: 行是一个完整的单行 JSON 事件，直接解析
                        handleSseEvent(data);
                    }
                    scheduleScroll();
                }
            }

            // 流结束：将最后一段文本用 Markdown 渲染
            finalizeCurrentText();
            // 移除所有残留的流式光标
            contentDiv.querySelectorAll('.streaming-cursor').forEach(el => el.remove());
            
            // 为代码块添加复制按钮
            this.addCopyButtonsToCodeBlocks(assistantDiv);
            
            // 添加消息复制按钮
            const copyBtn = document.createElement('button');
            copyBtn.className = 'message-copy-btn';
            copyBtn.textContent = '📋 复制';
            copyBtn.title = '复制';
            copyBtn.onclick = () => this.copyMessage(copyBtn);
            assistantDiv.appendChild(copyBtn);
            
            // 为所有AI回复添加重试按钮
            const retryBtn = document.createElement('button');
            retryBtn.className = 'message-retry-btn';
            retryBtn.textContent = '🔄 重试';
            retryBtn.title = '重试';
            retryBtn.onclick = () => this.retryTask();
            assistantDiv.appendChild(retryBtn);

            // 附加 AI 回复时间戳
            var replyTs = Date.now();
            assistantDiv.setAttribute('data-created-at', replyTs);
            this.attachMessageTimestamp(assistantDiv, replyTs);

            // 显示响应耗时（即使没有 Token 统计也要展示）
            var durationMs = Date.now() - requestStartTime;
            this.appendTokenInfo(assistantDiv, this._currentTurnTokens || null, durationMs);

            // 刷新左侧会话列表
            this.loadChatSessions();
        } catch (error) {
            if (error.name === 'AbortError') {
                // 用户主动中断，不显示错误
                finalizeCurrentText();
                // 为代码块添加复制按钮
                this.addCopyButtonsToCodeBlocks(assistantDiv);
                
                // 添加消息复制按钮
                const copyBtn = document.createElement('button');
                copyBtn.className = 'message-copy-btn';
                copyBtn.textContent = '📋 复制';
                copyBtn.title = '复制';
                copyBtn.onclick = () => this.copyMessage(copyBtn);
                assistantDiv.appendChild(copyBtn);
                
                // 为所有AI回复添加重试按钮
                const retryBtn = document.createElement('button');
                retryBtn.className = 'message-retry-btn';
                retryBtn.textContent = '🔄 重试';
                retryBtn.title = '重试';
                retryBtn.onclick = () => this.retryTask();
                assistantDiv.appendChild(retryBtn);

                // 显示响应耗时（中断也展示）
                var abortDurationMs = Date.now() - requestStartTime;
                this.appendTokenInfo(assistantDiv, this._currentTurnTokens || null, abortDurationMs);
            } else {
                const textDiv = getOrCreateTextDiv();
                textDiv.textContent = '错误：' + error.message;
            }
        } finally {
            // 流异常终止（未收到 [DONE]）时显示提示
            if (!streamDoneProperly && currentTextContent) {
                GLaDOSLogger.warn('[SSE] 流未收到 [DONE] 即结束，响应可能不完整');
                var warnDiv = document.createElement('div');
                warnDiv.style.cssText = 'margin-top:8px;padding:6px 12px;background:rgba(245,158,11,0.1);border:1px solid rgba(245,158,11,0.3);border-radius:6px;font-size:12px;color:#b45309;';
                warnDiv.textContent = '⚠ 响应被中断（连接提前关闭，回答可能不完整）';
                assistantDiv.appendChild(warnDiv);
            }
            // 切换会话后，旧请求仍可能在后台完成；它不能重置新会话的控件。
            if (this.currentAbortController === taskController) {
                this.currentAbortController = null;
                this.activeChatSessionId = null;
                if (this.chatSessionId === sessionId) {
                    this.resetChatSendButton();
                    this.updateSendButtonMode();
                }
            }
        }
        if (this.chatSessionId === sessionId) this.processQueuedMessage();
};

    /**
     * 中断当前正在执行的 LLM 任务。
     * 同时发送 abort 请求到后端，并取消前端的 fetch 请求。
     */
    GLaDOSConsole.prototype.processQueuedMessage = function () {
        if (this._pendingMessageQueue && this._pendingMessageQueue.length > 0) {
            var next = this._pendingMessageQueue.shift();
            if (next) {
                // 移除之前的"排队中"占位气泡
                var placeholder = document.getElementById('queuedMsg-' + next._uid);
                if (placeholder) placeholder.remove();
                this.renderQueuedMessageList();
                var input = document.getElementById('chatInput');
                if (input) input.value = next.message;
                this.pendingFiles = next.files || [];
                this.sendMessage();
            }
            if (this._pendingMessageQueue.length === 0) {
                this._pendingMessageQueue = null;
            }
        }
    };

    /**
     * 在聊天窗口渲染一条"排队中"的用户消息气泡，给用户明确的入队反馈。
     */
GLaDOSConsole.prototype.addQueuedMessageBubble = function (queuedMessage) {
        var messagesDiv = document.getElementById('chatMessages');
        if (!messagesDiv) return;
        var uid = 'q' + Date.now() + Math.floor(Math.random() * 1000);
        // 记录 uid 到队列项，发送时据此移除占位气泡
        var last = this._pendingMessageQueue[this._pendingMessageQueue.length - 1];
        if (last) last._uid = uid;

        var div = document.createElement('div');
        div.className = 'message user queued-message';
        div.id = 'queuedMsg-' + uid;
        var filesHtml = this.renderQueuedFileAttachments(queuedMessage.files || []);
        div.innerHTML =
            '<div class="queued-message-header">'
                + '<span class="queued-badge">⏳ 已排队，当前任务完成后发送</span>'
                + '<button class="queued-cancel-btn" type="button" title="取消排队" aria-label="取消排队" '
                    + this.actionAttributes('cancelQueuedMessage', [uid]) + '>×</button>'
            + '</div>'
            + filesHtml
            + '<div class="message-content">' + this.escapeHtml(queuedMessage.message) + '</div>';
        messagesDiv.appendChild(div);
        messagesDiv.scrollTop = messagesDiv.scrollHeight;
    };

    /**
     * Render files that are still held locally by a queued message. They have not been uploaded yet.
     */
GLaDOSConsole.prototype.renderQueuedFileAttachments = function (files) {
        if (!files || files.length === 0) return '';

        var html = '<div class="message-images queued-file-attachments">';
        files.forEach(file => {
            if (file.type && file.type.startsWith('image/')) {
                html += '<img src="' + file.data + '" alt="附件预览" class="message-image">';
                return;
            }
            var name = file.name || 'attachment';
            html += '<div class="message-file-attachment">'
                + '<span class="file-icon">' + this.getFileIcon(name) + '</span>'
                + '<span class="file-name">' + this.escapeHtml(name) + '</span>'
                + '</div>';
        });
        return html + '</div>';
};

    /**
     * Remove a message from the local queue before it is submitted to the model.
     */
GLaDOSConsole.prototype.cancelQueuedMessage = function (uid) {
        if (!this._pendingMessageQueue) return;

        this._pendingMessageQueue = this._pendingMessageQueue.filter(item => item._uid !== uid);
        if (this._pendingMessageQueue.length === 0) {
            this._pendingMessageQueue = null;
        }
        this.renderQueuedMessageList();

        var placeholder = document.getElementById('queuedMsg-' + uid);
        if (placeholder) placeholder.remove();
        this.renderQueuedMessageList();
};

GLaDOSConsole.prototype.renderQueuedMessageList = function () {
        var list = document.getElementById('queuedMessageList');
        if (!list) return;

        var queue = this._pendingMessageQueue || [];
        if (queue.length === 0) {
            list.innerHTML = '';
            list.style.display = 'none';
            return;
        }

        list.style.display = 'flex';
        list.innerHTML = queue.map((item, index) => {
            var text = item.message || '附件';
            var attachmentCount = (item.files || []).length;
            var attachmentText = attachmentCount > 0 ? ' · ' + attachmentCount + ' 个附件' : '';
            return '<div class="queued-message-item">'
                + '<span class="queued-message-order">' + (index + 1) + '</span>'
                + '<span class="queued-message-text">' + this.escapeHtml(text) + '</span>'
                + '<span class="queued-message-meta">等待发送' + attachmentText + '</span>'
                + '<button class="queued-cancel-btn" type="button" title="取消发送" aria-label="取消发送" '
                    + this.actionAttributes('cancelQueuedMessage', [item._uid]) + '>×</button>'
                + '</div>';
        }).join('');
};

GLaDOSConsole.prototype.abortCurrentTask = async function () {
        if (this.isCurrentSessionTaskRunning()) {
            // 先通知后端中断
            try {
                await this.authFetch('/api/chat/abort', {
                    method: 'POST',
                    headers: { 'Content-Type': 'application/json' },
                    body: JSON.stringify({ sessionId: this.chatSessionId })
                });
            } catch (e) {
                GLaDOSLogger.warn('Failed to send abort to server:', e);
            }
            // 再取消前端 fetch
            this.currentAbortController.abort();
        }
};

GLaDOSConsole.prototype.addMessage = function (content, role, images = [], scroll = true, tokenUsage = null) {
        const messagesDiv = document.getElementById('chatMessages');
        const div = document.createElement('div');
        div.className = `message ${role}`;

        let html = '';

        // 显示图片/文件（如果有）
        if (images && images.length > 0) {
            html += '<div class="message-images">';
            for (const filePath of images) {
                // 判断是图片还是文档
                if (this.isImageFile(filePath)) {
                    // 图片：直接显示
                    const imgSrc = this.getFileUrl(filePath);
                    if (!imgSrc) continue;
                    html += `<img src="${imgSrc}" alt="Image" class="message-image" ${this.actionAttributes('open-url', [imgSrc])}>`;
                } else {
                    // 文档：显示文件图标和名称
                    const fileName = filePath.split('/').pop() || filePath;
                    const icon = this.getFileIcon(fileName);
                    html += `
                        <div class="message-file-attachment">
                            <span class="file-icon">${icon}</span>
                            <span class="file-name">${this.escapeHtml(fileName)}</span>
                        </div>
                    `;
                }
            }
            html += '</div>';
        }

        // assistant 消息使用 Markdown 渲染，user 消息纯文本
        if (role === 'assistant' && typeof marked !== 'undefined') {
            html += `<div class="message-content markdown-body">${this.renderFileImages(marked.parse(this.rewriteLocalUrls(content) || ''))}</div>`;
        } else {
            html += `<div class="message-content">${this.escapeHtml(content || '')}</div>`;
        }

        // 添加复制按钮
        html += `<button class="message-copy-btn" data-app-action="copy-message" title="复制">📋 复制</button>`;

        // 为所有AI回复添加重试按钮
        if (role === 'assistant') {
            html += `<button class="message-retry-btn" ${this.actionAttributes('retryTask')} title="重试">🔄 重试</button>`;
        }

        div.innerHTML = html;
        messagesDiv.appendChild(div);

        if (role === 'user') {
            this.registerChatTurn(div, content, images);
            if (!this._suppressChatTurnOutline) this.updateChatTurnOutline();
        }

        // AI 回复消息挂载时间戳（hover 显示）
        if (role === 'assistant') {
            var ts = Date.now();
            div.setAttribute('data-created-at', ts);
            this.attachMessageTimestamp(div, ts);
        }

        // 为代码块添加复制按钮
        if (role === 'assistant') {
            this.addCopyButtonsToCodeBlocks(div);
        }

        // 显示 Token 消耗信息
        if (tokenUsage) {
            this.appendTokenInfo(div, tokenUsage);
        }

        if (scroll) {
            messagesDiv.scrollTop = messagesDiv.scrollHeight;
        }
};

    /**
     * 为代码块添加复制按钮
     */
    /**
     * 在消息气泡下方追加或更新 Token 消耗信息（仅 AI 回复）。
     *
     * 展示两套不混淆的数据口径：
     *   本轮累计消耗：输入 X · 输出 Y · 调用 N 次
     *   当前请求上下文：Z / Window（P%）[来源]
     *
     * - 累计值来自前端按 TOKEN_USAGE 事件累加（turn 状态）；历史消息则等同该消息单次请求的值；
     * - "当前请求上下文"永远指最近一次真实请求的输入 Token（requestPromptTokens），禁止用累计值冒充；
     * - 用量标签：实际统计 / 估算 / 未知；上下文上限另标明配置或估算来源。
     * - Provider 未返回 usage（llmCallCount = 0）时显示"暂无 Provider 统计"，不伪造 0 / Window (0%)；
     * - 上下文占比告警：<60% 中性 / 60-79.99% 黄 / 80-89.99% 橙 / ≥90% 红并提示压缩或新建会话。
     *
     * @param {HTMLElement} messageEl - 消息容器元素（.message div）
     * @param {Object} tokenUsage - 两种形态均可：
     *   ① 本轮状态：{ cumulativePromptTokens, cumulativeCompletionTokens, cumulativeTotalTokens, llmCallCount, requestPromptTokens, modelContextWindow, contextSource }
     *   ② 历史单条消息：{ promptTokens, completionTokens, totalTokens, requestPromptTokens, modelContextWindow, contextSource }
     *   传入 null 且 durationMs > 0 时按"本轮无 Provider 统计"渲染（配合时长展示）。
     * @param {number} [durationMs] - 响应耗时（毫秒）
     */
GLaDOSConsole.prototype.appendTokenInfo = function (messageEl, tokenUsage, durationMs) {
        if (!messageEl) return;
        const hasDuration = durationMs !== undefined && durationMs > 0;
        if (!tokenUsage && !hasDuration) return;
        let infoEl = messageEl.querySelector('.message-token-info');
        if (!infoEl) {
            infoEl = document.createElement('div');
            infoEl.className = 'message-token-info';
            messageEl.appendChild(infoEl);
        }

        let html = '';

        if (tokenUsage) {
            // 统一两种形态：turn 状态（累计）或历史单条消息（视为 1 次调用）
            const isTurnState = tokenUsage.cumulativePromptTokens !== undefined;
            const cumulativePrompt = isTurnState
                ? (tokenUsage.cumulativePromptTokens || 0) : (tokenUsage.promptTokens || 0);
            const cumulativeCompletion = isTurnState
                ? (tokenUsage.cumulativeCompletionTokens || 0) : (tokenUsage.completionTokens || 0);
            const llmCallCount = isTurnState ? (tokenUsage.llmCallCount || 0) : 1;
            const requestPrompt = tokenUsage.requestPromptTokens !== undefined
                ? tokenUsage.requestPromptTokens : cumulativePrompt;
            const modelContextWindow = tokenUsage.modelContextWindow || 0;
            const contextSource = tokenUsage.contextSource || 'unknown';
            const contextWindowSource = tokenUsage.contextWindowSource || 'fallback';

            const sourceLabels = {
                provider_actual: {
                    label: '实际统计',
                    hint: '本轮用量由模型服务返回。'
                },
                estimated: {
                    label: '估算',
                    hint: '本轮用量由本地根据内容估算。'
                },
                unknown: {
                    label: '未知',
                    hint: '模型服务未返回本轮用量。'
                }
            };
            const sourceInfo = sourceLabels[contextSource] || sourceLabels.unknown;
            const windowSourceLabels = {
                configured: {
                    label: '配置',
                    hint: '上下文上限来自当前模型配置。'
                },
                provider_confirmed: {
                    label: '已确认',
                    hint: '上下文上限由模型服务确认。'
                },
                fallback: {
                    label: '估算',
                    hint: '未配置模型上限，当前按默认值估算。'
                }
            };
            const windowInfo = windowSourceLabels[contextWindowSource] || windowSourceLabels.fallback;

            if (llmCallCount <= 0) {
                // 没有收到任何 TOKEN_USAGE 事件：Provider 未返回 usage，不得伪装成精确统计
                html += '本轮累计消耗：暂无 Provider 统计';
                html += ' &nbsp; 当前请求上下文：暂无 Provider 统计';
            } else {
                html += '本轮累计消耗：输入 <span class="token-input-arrow">▲</span> '
                    + this.formatTokenCount(cumulativePrompt)
                    + ' · 输出 <span class="token-output-arrow">▼</span> '
                    + this.formatTokenCount(cumulativeCompletion)
                    + ' · 调用 ' + llmCallCount + ' 次';

                if (modelContextWindow > 0 && requestPrompt > 0) {
                    const usedFormatted = this.formatTokenCount(requestPrompt);
                    const maxFormatted = this.formatTokenCount(modelContextWindow);
                    const pct = (requestPrompt / modelContextWindow * 100);

                    let ctxColorClass = '';
                    let ctxHint = '';
                    if (pct >= 90) {
                        ctxColorClass = 'ctx-red';
                        ctxHint = ' ⚠ 接近上下文上限，建议压缩会话或新建会话';
                    } else if (pct >= 80) {
                        ctxColorClass = 'ctx-orange';
                    } else if (pct >= 60) {
                        ctxColorClass = 'ctx-yellow';
                    }

                    html += ' &nbsp; 当前请求上下文：' + usedFormatted + '/' + maxFormatted;
                    html += ctxColorClass
                        ? ' <span class="' + ctxColorClass + '">(' + pct.toFixed(2) + '%)</span>'
                        : ' (' + pct.toFixed(2) + '%)';
                    html += ' <span class="ctx-source" title="' + sourceInfo.hint + ' ' + windowInfo.hint + '">'
                        + '用量：' + sourceInfo.label + ' · 上限：' + windowInfo.label + '</span>';
                    html += ctxHint;
                } else {
                    html += ' &nbsp; 当前请求上下文：暂无 Provider 统计';
                }
            }
        } else {
            // tokenUsage 为 null（本轮无任何 TOKEN_USAGE 事件）且需要展示时长的场景
            html += '本轮累计消耗：暂无 Provider 统计';
            html += ' &nbsp; 当前请求上下文：暂无 Provider 统计';
        }

        // 响应耗时
        if (hasDuration) {
            html += (html ? ' ' : '') + '<span class="message-duration">响应耗时: ' + this.formatDuration(durationMs) + '</span>';
        }

        if (!html) return;
        infoEl.innerHTML = html;
    };

GLaDOSConsole.prototype.addCopyButtonsToCodeBlocks = function (messageDiv) {
        const codeBlocks = messageDiv.querySelectorAll('pre');
        codeBlocks.forEach(pre => {
            // 避免重复添加
            if (pre.querySelector('.code-copy-btn')) return;
            
            const copyBtn = document.createElement('button');
            copyBtn.className = 'code-copy-btn';
            copyBtn.textContent = '📋 复制';
            copyBtn.title = '复制代码';
            copyBtn.onclick = (e) => {
                e.stopPropagation();
                const code = pre.querySelector('code');
                const text = code ? code.textContent : pre.textContent;
                this.copyToClipboard(text, copyBtn);
            };
            
            // 将按钮添加到 pre 元素的右上角
            pre.style.position = 'relative';
            pre.appendChild(copyBtn);
        });
};

    /**
     * 复制消息内容
     */
GLaDOSConsole.prototype.copyMessage = function (btn) {
        const messageDiv = btn.closest('.message');
        const contentDiv = messageDiv.querySelector('.message-content');
        if (!contentDiv) return;
        
        // 获取纯文本内容（排除代码块中的复制按钮文本）
        const clone = contentDiv.cloneNode(true);
        // 移除所有代码块复制按钮
        clone.querySelectorAll('.code-copy-btn').forEach(b => b.remove());
        const text = clone.textContent.trim();
        
        this.copyToClipboard(text, btn);
};

    /**
     * 复制到剪贴板
     */
GLaDOSConsole.prototype.copyToClipboard = function (text, btn) {
        navigator.clipboard.writeText(text).then(() => {
            const originalText = btn.textContent;
            btn.textContent = '✓ 已复制';
            btn.classList.add('copied');
            setTimeout(() => {
                btn.textContent = originalText;
                btn.classList.remove('copied');
            }, 2000);
        }).catch(err => {
            GLaDOSLogger.error('复制失败:', err);
            btn.textContent = '✗ 失败';
            setTimeout(() => {
                btn.textContent = '📋 复制';
            }, 2000);
        });
};

    /**
     * 判断文件路径是否为图片文件
     */
GLaDOSConsole.prototype.isImageFile = function (filePath) {
        if (filePath.startsWith('data:')) {
            return filePath.startsWith('data:image/');
        }
        const ext = filePath.toLowerCase().split('.').pop();
        return ['png', 'jpg', 'jpeg', 'gif', 'webp'].includes(ext);
};

    /**
     * 判断消息内容是否为失败消息
     */
GLaDOSConsole.prototype.isFailureMessage = function (content) {
        if (!content) return false;
        // 只要包含“很抱歉，经过”和“次尝试后，我仍然无法生成合适的回复”即判定为失败
        return content.includes('很抱歉，经过') && content.includes('次尝试后，我仍然无法生成合适的回复');
};

    /**
     * 重试任务
     */
GLaDOSConsole.prototype.retryTask = async function () {
        const input = document.getElementById('chatInput');
        if (!input) return;

        try {
            const response = await this.authFetch(`/api/sessions/${encodeURIComponent(this.chatSessionId)}`, {
                cache: 'no-store'
            });
            if (!response.ok) throw new Error('无法读取会话历史');
            const messages = await response.json();
            const lastUserMessage = Array.isArray(messages)
                ? [...messages].reverse().find(message => message.role === 'user' && message.content)
                : null;
            if (!lastUserMessage) {
                this.showToast('当前会话没有可重试的用户消息', 'warning');
                return;
            }
            input.value = lastUserMessage.content;
        } catch (error) {
            GLaDOSLogger.error('Failed to load message for retry:', error);
            this.showToast('读取原始消息失败，无法重试', 'error');
            return;
        }
        await this.sendMessage();
};


/**
 * 获取会话标题（优先使用自定义重命名）
 */
GLaDOSConsole.prototype.getSessionTitle = function (key, firstMessage) {
    const rename = localStorage.getItem('glados_rename_' + key);
    if (rename && rename.trim()) return rename.trim();
    return this.extractChatTitle(key, firstMessage);
};

/**
 * 检查会话是否已收藏
 */
GLaDOSConsole.prototype.isSessionStarred = function (key) {
    return localStorage.getItem('glados_star_' + key) === 'true';
};

GLaDOSConsole.prototype.isSessionPinned = function (key) {
    return localStorage.getItem('glados_pin_' + key) === 'true';
};

GLaDOSConsole.prototype.togglePinSession = function (key) {
    var pinned = !this.isSessionPinned(key);
    localStorage.setItem('glados_pin_' + key, pinned ? 'true' : 'false');
    this.loadChatSessions();
};

/**
 * 切换会话收藏状态
 */
GLaDOSConsole.prototype.toggleStarSession = function (key) {
    const starred = !this.isSessionStarred(key);
    localStorage.setItem('glados_star_' + key, starred);
    this.loadChatSessions();
};

/**
 * 右键菜单处理
 */
GLaDOSConsole.prototype.onSessionContextMenu = function (e, key) {
    if (this.isBotChannelSession(key)) {
        e.preventDefault();
        return;
    }
    const self = this;
    var pinned = this.isSessionPinned(key);
    this.showContextMenu(e, [
        {
            label: pinned ? '📌 取消置顶' : '📌 置顶',
            icon: '',
            onClick: function () { self.togglePinSession(key); }
        },
        {
            label: '✏️ 重命名',
            icon: '',
            onClick: function () { self.renameChatSession(key); }
        },
        {
            label: '🗜️ 压缩对话',
            icon: '',
            onClick: function () { self.summarizeChatSession(key); }
        }
    ]);
};

/**
 * 重命名会话（内联编辑）
 */
GLaDOSConsole.prototype.renameChatSession = function (key) {
    if (this.isBotChannelSession(key)) return;
    const item = document.querySelector('.chat-history-item[data-session="' + key.replace(/"/g, '\\"') + '"]');
    if (!item) return;
    const titleSpan = item.querySelector('.history-title');
    if (!titleSpan) return;

    const oldName = titleSpan.textContent;
    const input = document.createElement('input');
    input.className = 'history-rename-input';
    input.value = oldName;
    input.onblur = function () {
        const newName = input.value.trim();
        if (newName && newName !== oldName) {
            localStorage.setItem('glados_rename_' + key, newName);
            app.loadChatSessions();
        } else {
            titleSpan.style.display = '';
            input.remove();
        }
    };
    input.onkeydown = function (e) {
        if (e.key === 'Enter') input.blur();
        if (e.key === 'Escape') {
            input.value = oldName;
            input.blur();
        }
    };

    titleSpan.style.display = 'none';
    titleSpan.parentElement.insertBefore(input, titleSpan.nextSibling);
    input.focus();
    input.select();
};

/**
 * 模糊搜索过滤会话
 */
GLaDOSConsole.prototype.filterChatSessions = function (query) {
    const q = query.trim().toLowerCase();
    const groups = document.querySelectorAll('.chat-history-group');
    groups.forEach(function (group) {
        let hasVisible = false;
        const items = group.querySelectorAll('.chat-history-item');
        items.forEach(function (item) {
            const titleEl = item.querySelector('.history-title');
            const title = (titleEl ? titleEl.textContent : '').toLowerCase();
            if (!q || title.includes(q)) {
                item.style.display = '';
                hasVisible = true;
            } else {
                item.style.display = 'none';
            }
        });
        group.style.display = hasVisible ? '' : 'none';
    });
};

/**
 * 在 assistant 消息气泡上附加可 hover 的时间戳
 */
GLaDOSConsole.prototype.attachMessageTimestamp = function (msgEl, createdAt) {
    if (!msgEl || !createdAt) return;
    // 避免重复添加
    if (msgEl.querySelector('.message-time')) return;

    var d = new Date(parseInt(createdAt));
    var pad = function (n) { return n < 10 ? '0' + n : '' + n; };
    var timeStr = d.getFullYear() + '-' + pad(d.getMonth() + 1) + '-' + pad(d.getDate()) +
                  ' ' + pad(d.getHours()) + ':' + pad(d.getMinutes()) + ':' + pad(d.getSeconds());

    var timeEl = document.createElement('span');
    timeEl.className = 'message-time';
    timeEl.textContent = timeStr;
    msgEl.style.position = 'relative';
    msgEl.appendChild(timeEl);
};

/**
 * 格式化时间（毫秒）为可读字符串，如 "50 s" 或 "4m 50 s"
 */
GLaDOSConsole.prototype.formatDuration = function (ms) {
    var totalSec = Math.round(ms / 1000);
    if (totalSec < 60) return totalSec + ' s';
    var min = Math.floor(totalSec / 60);
    var sec = totalSec % 60;
    return min + 'm ' + sec + ' s';
};

/**
 * 手动触发对话压缩（生成摘要并截断历史）
 */
GLaDOSConsole.prototype.summarizeChatSession = async function (key) {
    try {
        var resp = await this.authFetch('/api/sessions/' + encodeURIComponent(key) + '/summarize', { method: 'POST' });
        var result = await resp.json();
        if (resp.ok) {
            this.showToast(result.message || '压缩完成', 'success');
            // 如果是当前会话，刷新历史以显示摘要
            if (key === this.chatSessionId) {
                this.loadChatHistory();
            }
        } else {
            this.showToast(result.error || '压缩失败', 'error');
        }
    } catch (error) {
        this.showToast('压缩失败: ' + error.message, 'error');
    }
};

// ============================================================
// @ 提及智能体补全
// ============================================================

/**
 * 预加载智能体列表到缓存，使 @提及弹窗首次即秒出。
 */
GLaDOSConsole.prototype.preloadAtMentionCache = function () {
    var self = this;
    this.authFetch('/api/agents').then(function (r) { return r.json(); }).then(function (data) {
        self._atMentionCache = (data.agents || []).map(function (a) {
            return { id: a.id, name: a.name };
        });
        self._atMentionCacheTime = Date.now();
    }).catch(function () { /* 静默失败，首次输入 @ 时重试 */ });
};

/**
 * 处理聊天输入框中的 @ 提及补全。
 */
GLaDOSConsole.prototype.handleAtMention = function (input) {
    var cursorPos = input.selectionStart;
    var text = input.value;
    var beforeCursor = text.substring(0, cursorPos);

    // 查找最近的 @ 符号位置（从光标往前找）
    var atIndex = beforeCursor.lastIndexOf('@');
    if (atIndex < 0) {
        this.hideAtMentionPopup();
        return;
    }

    // 排除 email 地址（@ 前是字母数字且后面还有 @ 前的字母数字，简单的 email 检测）
    if (atIndex > 0 && /[a-zA-Z0-9]/.test(beforeCursor.charAt(atIndex - 1))) {
        // @ 前面紧挨着字母数字，可能是 email，跳过
        this.hideAtMentionPopup();
        return;
    }

    // 获取 @ 后面的搜索文本
    var searchText = beforeCursor.substring(atIndex + 1);
    // 搜索文本不能含空格或特殊分隔符
    if (/[\s,\]\[]/.test(searchText)) {
        this.hideAtMentionPopup();
        return;
    }

    // 更新弹窗
    this.showAtMentionPopup(input, atIndex, searchText);
};

/**
 * 显示 @ 提及补全弹窗。
 */
GLaDOSConsole.prototype.showAtMentionPopup = function (input, atIndex, searchText) {
    var self = this;

    // 获取智能体列表（缓存 30 秒）
    var now = Date.now();
    if (!this._atMentionCache || (now - this._atMentionCacheTime) > 30000) {
        // 缓存过期/不存在：先标记弹窗可见，异步加载完成后自动渲染
        this._atMentionVisible = true;
        this._atMentionAtIdx = atIndex;
        this._atMentionInput = input;
        // 防止重复加载
        if (this._atMentionLoading) return;
        this._atMentionLoading = true;
        this.authFetch('/api/agents').then(function (r) { return r.json(); }).then(function (data) {
            self._atMentionCache = (data.agents || []).map(function (a) {
                return { id: a.id, name: a.name };
            });
            self._atMentionCacheTime = Date.now();
            self._atMentionLoading = false;
            // 如果用户仍在等待弹窗（光标还在 @ 后面），渲染
            if (self._atMentionVisible) {
                var input2 = self._atMentionInput;
                var atIdx2 = self._atMentionAtIdx;
                if (input2 && atIdx2 >= 0) {
                    var txt = input2.value;
                    var cursor = input2.selectionStart;
                    var search = txt.substring(atIdx2 + 1, cursor);
                    if (!/[\s,\]\[]/.test(search)) {
                        self.renderAtMentionPopup(input2, atIdx2, search);
                        return;
                    }
                }
                self.hideAtMentionPopup();
            }
        }).catch(function () {
            self._atMentionLoading = false;
            self.hideAtMentionPopup();
        });
        return;
    }

    if (this._atMentionCache) {
        this.renderAtMentionPopup(input, atIndex, searchText);
    }
};

/**
 * 渲染 @ 提及补全弹窗。
 */
GLaDOSConsole.prototype.renderAtMentionPopup = function (input, atIndex, searchText) {
    var agents = this._atMentionCache || [];
    var lower = searchText.toLowerCase();

    // 团队群聊场景：只显示当前团队成员
    if (this._teamMemberIds && this._teamMemberIds.length > 0) {
        var memberIds = this._teamMemberIds;
        agents = agents.filter(function (a) { return memberIds.indexOf(a.id) >= 0; });
    }

    // 过滤匹配的智能体
    var matches = agents.filter(function (a) {
        return a.name.toLowerCase().indexOf(lower) >= 0 || a.id.toLowerCase().indexOf(lower) >= 0;
    });

    // 团队场景：@所有人 选项（搜索为空或匹配关键词时显示）
    var hasAtAll = false;
    if (this._teamMemberIds && this._teamMemberIds.length > 0) {
        var allKeyword = '所有人';
        if (lower.length === 0 || allKeyword.indexOf(lower) >= 0) {
            hasAtAll = true;
        }
    }

    if (matches.length === 0 && !hasAtAll) {
        this.hideAtMentionPopup();
        return;
    }

    // 创建或更新弹窗
    var popup = document.getElementById('atMentionPopup');
    if (!popup) {
        popup = document.createElement('div');
        popup.id = 'atMentionPopup';
        popup.className = 'at-mention-popup';
        document.body.appendChild(popup);
    }

    var self = this;
    var popupHtml = '';
    // @所有人 置顶
    if (hasAtAll) {
        popupHtml += '<div class="at-mention-item at-mention-all' + (matches.length === 0 ? ' selected' : '') + '" data-agent-id="__all__">' +
            '📢 <strong>@所有人</strong>' +
            '<span style="color:var(--text-secondary);font-size:11px;margin-left:8px;">通知团队全体成员</span>' +
            '</div>';
    }
    popupHtml += matches.map(function (a, i) {
        return '<div class="at-mention-item' + (i === 0 && !hasAtAll ? ' selected' : '') +
            '" data-agent-id="' + self.escapeHtml(a.id) + '">' +
            '🤖 <strong>' + self.escapeHtml(a.name) + '</strong>' +
            '<span style="color:var(--text-secondary);font-size:11px;margin-left:8px;">' + self.escapeHtml(a.id) + '</span>' +
            '</div>';
    }).join('');
    popup.innerHTML = popupHtml;

    // 定位弹窗：始终固定在视口底部上方 80px 处，确保完整可见
    var rect = input.getBoundingClientRect();
    var vh = window.innerHeight;
    var vw = window.innerWidth;
    var popupWidth = Math.max(rect.width, 260);

    // 弹窗底部固定在输入框上方 6px，但不得超出视口顶部
    var bottom = vh - rect.top + 6;
    popup.style.bottom = bottom + 'px';
    popup.style.top = 'auto';
    popup.style.maxHeight = Math.min(260, rect.top - 10) + 'px';

    // 水平位置：对齐输入框，不超出右边界
    var left = rect.left;
    if (left + popupWidth > vw - 8) {
        left = Math.max(8, vw - popupWidth - 8);
    }
    popup.style.left = left + 'px';
    popup.style.minWidth = popupWidth + 'px';
    popup.classList.add('is-open');

    this._atMentionVisible = true;
    this._atMentionAtIdx = atIndex;
    this._atMentionInput = input;

    // 绑定点击事件
    var items = popup.querySelectorAll('.at-mention-item');
    items.forEach(function (item) {
        item.addEventListener('click', function () {
            self.insertAtMention(this.dataset.agentId);
        });
    });
};

/**
 * 隐藏 @ 提及补全弹窗。
 */
GLaDOSConsole.prototype.hideAtMentionPopup = function () {
    var popup = document.getElementById('atMentionPopup');
    if (popup) {
        popup.classList.remove('is-open');
    }
    this._atMentionVisible = false;
};

/**
 * 插入 @提及 标记到输入框。
 */
GLaDOSConsole.prototype.insertAtMention = function (agentId) {
    var input = this._atMentionInput || document.getElementById('chatInput');
    var atIndex = this._atMentionAtIdx;
    var text = input.value;
    var cursorPos = input.selectionStart;

    // @所有人：直接插入文本（不包裹在 [@...: ] 格式中）
    var insertion;
    if (agentId === '__all__') {
        insertion = '@所有人 ';
    } else {
        insertion = '[@' + agentId + ': ]';
    }
    // 替换 @搜索文本 为 insertion
    var beforeAt = text.substring(0, atIndex);
    var afterCursor = text.substring(cursorPos);
    input.value = beforeAt + insertion + afterCursor;

    // 光标定位到 ] 之后
    var newPos = atIndex + insertion.length;
    input.setSelectionRange(newPos, newPos);
    input.focus();

    this.hideAtMentionPopup();
};

/**
 * 键盘导航 @提及弹窗（在 bindChat 中绑定）。
 */
GLaDOSConsole.prototype.handleAtMentionKeydown = function (e) {
    if (!this._atMentionVisible) return false;

    var popup = document.getElementById('atMentionPopup');
    if (!popup) return false;

    var items = popup.querySelectorAll('.at-mention-item');
    if (items.length === 0) return false;

    if (e.key === 'ArrowDown' || e.key === 'ArrowUp') {
        e.preventDefault();
        e.stopPropagation();
        var selected = popup.querySelector('.at-mention-item.selected');
        var idx = Array.from(items).indexOf(selected);
        if (e.key === 'ArrowDown') idx = (idx + 1) % items.length;
        else idx = (idx - 1 + items.length) % items.length;
        items.forEach(function (it) { it.classList.remove('selected'); });
        items[idx].classList.add('selected');
        items[idx].scrollIntoView({ block: 'nearest' });
        return true;
    }

    if (e.key === 'Enter' || e.key === 'Tab') {
        var sel = popup.querySelector('.at-mention-item.selected');
        if (sel) {
            e.preventDefault();
            e.stopPropagation();
            this.insertAtMention(sel.dataset.agentId);
            return true;
        }
    }

    if (e.key === 'Escape') {
        this.hideAtMentionPopup();
        return true;
    }

    return false;
};
