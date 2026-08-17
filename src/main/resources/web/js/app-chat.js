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

        // 如果元素不存在，说明 chat 页面还未加载，跳过绑定
        if (!sendBtn || !input || !newChatBtn) {
            console.log('Chat elements not loaded yet, will bind when page is loaded');
            return;
        }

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
            input.style.height = Math.min(input.scrollHeight, 120) + 'px';
            this.handleAtMention(input);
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
            messagesDiv.scrollTo({
                top: 0,
                behavior: 'smooth'
            });
        });

        // 预加载智能体列表到 @提及缓存
        this.preloadAtMentionCache();

        // 滚动到底部按钮
        scrollToBottomBtn.addEventListener('click', () => {
            messagesDiv.scrollTo({
                top: messagesDiv.scrollHeight,
                behavior: 'smooth'
            });
        });

        // 监听滚动事件，控制按钮显示/隐藏
        messagesDiv.addEventListener('scroll', () => {
            const isNearTop = messagesDiv.scrollTop < 100;
            const isNearBottom = messagesDiv.scrollHeight - messagesDiv.scrollTop - messagesDiv.clientHeight < 100;
            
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
        });

        // 绑定初始的快捷提示语
        this.bindQuickPrompts();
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
            console.error('Failed to create session on server:', error);
        }
        this.chatSessionId = newSessionId;
        localStorage.setItem('glados_chat_session', this.chatSessionId);
        document.getElementById('chatMessages').innerHTML = this.getWelcomeHtml();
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
            const validFiles = Array.from(files).filter(f => 
                f.type.startsWith('image/') || 
                ['.txt', '.json', '.docx', '.xlsx', '.pdf'].some(ext => 
                    f.name.toLowerCase().endsWith(ext)
                )
            );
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
            if (file.size > 10 * 1024 * 1024) {
                this.showToast(`文件 ${file.name} 超过 10MB 限制`, 'warning');
                continue;
            }

            try {
                let base64;
                // 判断是否为图片文件
                if (file.type.startsWith('image/')) {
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
                console.error('Failed to read file:', err);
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
            'docx': 'application/vnd.openxmlformats-officedocument.wordprocessingml.document',
            'xlsx': 'application/vnd.openxmlformats-officedocument.spreadsheetml.sheet',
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
            return;
        }

        previewDiv.style.display = 'flex';
        previewDiv.innerHTML = this.pendingFiles.map((file, idx) => {
            // 判断是否为图片
            if (file.type.startsWith('image/')) {
                return `
                    <div class="preview-item">
                        <img src="${file.data}" alt="Preview">
                        <button class="preview-remove" onclick="app.removePendingFile(${idx})">×</button>
                    </div>
                `;
            } else {
                // 文档文件显示图标
                const icon = this.getFileIcon(file.name);
                return `
                    <div class="preview-item preview-document">
                        <div class="document-icon">${icon}</div>
                        <div class="document-name">${file.name}</div>
                        <button class="preview-remove" onclick="app.removePendingFile(${idx})">×</button>
                    </div>
                `;
            }
        }).join('');
};

    /**
     * 根据文件名获取文件图标
     */
GLaDOSConsole.prototype.getFileIcon = function (filename) {
        const ext = filename.toLowerCase().split('.').pop();
        const icons = {
            'txt': '📄',
            'json': '📋',
            'docx': '📝',
            'xlsx': '📊',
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
     * 加载当前 session 的聊天历史。
     * 连续的 assistant 消息会合并成一个气泡，避免多轮工具调用产生的碎片感。
     */
GLaDOSConsole.prototype.loadChatHistory = async function () {
        try {
            const response = await this.authFetch(`/api/sessions/${encodeURIComponent(this.chatSessionId)}`);
            if (!response.ok) return;
            
            const messages = await response.json();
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
            if (visibleMessages.length === 0) return;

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
                // 有工具调用记录的 assistant 消息不合并，保持独立渲染，
                // 确保工具卡片能插入在正确位置（两段文字之间）
                const lastHasToolCalls = last && last.toolCallRecords && last.toolCallRecords.length > 0;
                if (msg.role === 'assistant' && last && last.role === 'assistant' && !lastHasToolCalls) {
                    // 合并：用双换行分隔，保持段落感；保留最后一条消息的 tokenUsage 和 thinkingContent
                    last.content = [last.content, cleanContent].filter(Boolean).join('\n\n');
                    if (msg.tokenUsage) {
                        last.tokenUsage = msg.tokenUsage;
                    }
                    if (msg.thinkingContent) {
                        last.thinkingContent = msg.thinkingContent;
                    }
                } else {
                    mergedMessages.push({
                        role: msg.role,
                        content: cleanContent,
                        images: msg.images || [],
                        toolCallRecords: msg.toolCallRecords || [],
                        tokenUsage: msg.tokenUsage || null,
                        thinkingContent: msg.thinkingContent || null
                    });
                }
            }
            
            const messagesDiv = document.getElementById('chatMessages');
            // 清除欢迎消息，渲染历史记录
            messagesDiv.innerHTML = '';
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
                        wrapper.innerHTML = '<div class="thinking-header" onclick="this.parentElement.classList.toggle(\'collapsed\')">💭 思考过程 <span class="thinking-toggle">▶</span></div><div class="thinking-content">' + this.escapeHtml(msg.thinkingContent) + '</div>';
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
            // 历史回放完成后滚到顶部，让用户从头阅读完整会话
            messagesDiv.scrollTop = 0;
            
            // 渲染历史对话中的 Mermaid 图表
            this.renderMermaidCharts();
            
            // 检查后端是否有任务正在运行（刷新页面后恢复运行状态）
            this.checkAndRestoreRunningState();
        } catch (error) {
            console.error('Failed to load chat history:', error);
        }
};

    /**
     * 检查后端是否有任务正在运行，如果有则恢复前端的运行状态指示。
     * 用于刷新页面后恢复运行状态，避免用户误以为任务已丢失。
     */
GLaDOSConsole.prototype.checkAndRestoreRunningState = async function () {
        try {
            const response = await this.authFetch('/api/chat/status');
            if (!response.ok) return;
            const status = await response.json();
            if (status.running) {
                const sendBtn = document.getElementById('sendBtn');
                if (sendBtn) {
                    sendBtn.classList.add('loading');
                    sendBtn.innerHTML = '<svg width="18" height="18" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round"><rect x="6" y="6" width="12" height="12" rx="2"/></svg>';
                    sendBtn.title = '点击中断任务';
                }
                // 创建一个 AbortController 以支持中断
                this.currentAbortController = new AbortController();
                // 在消息区域底部添加运行中提示
                const messagesDiv = document.getElementById('chatMessages');
                const banner = document.createElement('div');
                banner.className = 'running-task-banner';
                banner.id = 'runningTaskBanner';
                banner.innerHTML = `<span class="running-task-icon"><span class="tool-call-spinner"></span></span><span class="running-task-text">有任务正在后台运行中，SSE 连接已断开。点击停止按钮可中断任务。</span>`;
                messagesDiv.appendChild(banner);
                messagesDiv.scrollTop = messagesDiv.scrollHeight;
                // 轮询等待任务完成
                this.pollTaskCompletion();
            }
        } catch (error) {
            console.warn('Failed to check running state:', error);
        }
};

    /**
     * 轮询后端任务状态，任务完成后恢复按钮状态并刷新历史。
     */
GLaDOSConsole.prototype.pollTaskCompletion = async function () {
        const pollInterval = 3000;
        const poll = async () => {
            try {
                const response = await this.authFetch('/api/chat/status');
                if (!response.ok) return;
                const status = await response.json();
                if (!status.running) {
                    // 任务已完成，恢复按钮状态
                    const sendBtn = document.getElementById('sendBtn');
                    if (sendBtn) {
                        sendBtn.classList.remove('loading');
                        sendBtn.innerHTML = '<svg width="18" height="18" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round"><line x1="22" y1="2" x2="11" y2="13"></line><polygon points="22 2 15 22 11 13 2 9 22 2"></polygon></svg>';
                        sendBtn.title = '发送消息';
                    }
                    this.currentAbortController = null;
                    this.processQueuedMessage();
                    // 移除运行中提示
                    const banner = document.getElementById('runningTaskBanner');
                    if (banner) banner.remove();
                    // 重新加载历史以获取最新的完整回复
                    this.loadChatHistory();
                    return;
                }
                // 继续轮询
                setTimeout(poll, pollInterval);
            } catch (error) {
                console.warn('Poll task status failed:', error);
                setTimeout(poll, pollInterval);
            }
        };
        setTimeout(poll, pollInterval);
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
            <div class="tool-call-header" onclick="this.parentElement.classList.toggle('expanded')">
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
            <div class="collab-timeline-header" onclick="this.parentElement.classList.toggle('collapsed')">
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
            const response = await this.authFetch('/api/sessions');
            const sessions = await response.json();
            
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
            if (webSessions.length === 0) {
                historyDiv.innerHTML = '<div class="chat-history-empty">暂无对话历史</div>';
                return;
            }

            function renderSessionItem(s, app) {
                const isActive = s.key === app.chatSessionId;
                const title = app.getSessionTitle(s.key, s.firstMessage);
                const starred = app.isSessionStarred(s.key);
                const isPinned = app.isSessionPinned(s.key);
                return `
                    <div class="chat-history-item ${isActive ? 'active' : ''}" data-session="${app.escapeHtml(s.key)}"
                         oncontextmenu="app.onSessionContextMenu(event, '${app.escapeJsString(s.key)}')">
                        ${isPinned ? '<span class="history-pin" title="已置顶">📌</span>' : ''}
                        <button class="history-star${starred ? ' starred' : ''}" onclick="event.stopPropagation(); app.toggleStarSession('${app.escapeJsString(s.key)}')" title="收藏">${starred ? '⭐' : '☆'}</button>
                        <span class="history-title">${app.escapeHtml(title)}</span>
                        <button class="history-delete" onclick="event.stopPropagation(); app.deleteChatSession('${app.escapeJsString(s.key)}')" title="删除">×</button>
                    </div>
                `;
            }

            let html = '';

            // 置顶分组（始终展开）
            if (pinned.length > 0) {
                html += '<div class="chat-history-group" data-group-date="📌 置顶">'
                    + '<div class="chat-history-group-header" onclick="this.parentElement.classList.toggle(\'collapsed\')">'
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
                    + '<div class="chat-history-group-header" onclick="this.parentElement.classList.toggle(\'collapsed\')">'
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
                    this.switchChatSession(sessionKey);
                });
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
        } catch (error) {
            console.error('Failed to load chat sessions:', error);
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
        this.chatSessionId = sessionKey;
        localStorage.setItem('glados_chat_session', this.chatSessionId);
        this.loadChatHistory();
        this.loadChatSessions();
};

    /**
     * 删除聊天会话
     */
GLaDOSConsole.prototype.deleteChatSession = async function (key) {
        if (this.isSessionStarred(key)) {
            this.showToast('⭐ 已收藏的对话不能删除，请先取消收藏', 'warning');
            return;
        }
        if (!confirm('确定要删除此对话吗？')) return;
        try {
            await this.authFetch(`/api/sessions/${encodeURIComponent(key)}`, { method: 'POST' });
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
            console.error('Failed to delete chat session:', error);
        }
};

    /**
     * 发送按钮点击处理：运行中点击 = 中断任务；空闲时点击 = 发送消息。
     */
    GLaDOSConsole.prototype.sendButtonClick = async function () {
        // 正在执行中：点击按钮 = 中断任务
        if (this.currentAbortController) {
            this.abortCurrentTask();
            return;
        }
        this.sendMessage();
    };

    GLaDOSConsole.prototype.sendMessage = async function () {
        const input = document.getElementById('chatInput');
        const sendBtn = document.getElementById('sendBtn');
        const message = input.value.trim();
        const hasFiles = this.pendingFiles.length > 0;

        // 如果正在执行中且用户输入了新内容，将消息放入队列等待当前任务完成后自动发送
        if (this.currentAbortController && message) {
            // 清空输入框，让用户明确知道消息已被接收
            input.value = '';
            input.style.height = 'auto';
            if (!this._pendingMessageQueue) this._pendingMessageQueue = [];
            this._pendingMessageQueue.push({ message: message, files: this.pendingFiles.slice() });
            this.pendingFiles = [];
            this.clearFilePreview();
            // 在聊天窗口渲染一条带 ⏳ 状态的用户消息气泡，给用户明确反馈
            this.addQueuedMessageBubble(message);
            return;
        }
        // 如果正在执行中且无输入内容（Enter 空消息），不中断，直接忽略
        if (this.currentAbortController && !message) {
            return;
        }

        if (!message && !hasFiles) return;

        input.value = '';
        input.style.height = 'auto';

        // 记录本次请求开始时间（用于计算响应耗时）
        var requestStartTime = Date.now();

        // 进入运行状态：按钮变为停止按钮
        this.currentAbortController = new AbortController();
        sendBtn.classList.add('loading');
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
        if (hasFiles) {
            try {
                const uploadResp = await this.authFetch('/api/upload', {
                    method: 'POST',
                    headers: { 'Content-Type': 'application/json' },
                    body: JSON.stringify({ images: this.pendingFiles })
                });
                const uploadResult = await uploadResp.json();
                filePaths = uploadResult.files || [];
            } catch (err) {
                console.error('Failed to upload files:', err);
            }
        }

        // 如果是该会话的第一条消息，缓存到 localStorage 作为会话标题
        // （后端内存会话重启后丢失，localStorage 可跨重启保持标题）
        const titleKey = `glados_title_${this.chatSessionId}`;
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
            card.innerHTML = `<div class="tool-call-header" onclick="this.parentElement.classList.toggle('expanded')"><span class="tool-call-icon">🔧</span><span class="tool-call-name">${this.escapeHtml(toolName)}</span><span class="tool-call-status running"><span class="tool-call-spinner"></span>运行中</span><span class="tool-call-toggle">▼</span></div><div class="tool-call-body">${argsSection}<div class="tool-call-section tool-call-result-section" style="display:none"><div class="tool-call-section-label">结果</div><div class="tool-call-result"></div></div></div>`;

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
            card.className = 'subagent-card expanded';
            card.innerHTML = `<div class="subagent-header" onclick="this.parentElement.classList.toggle('expanded')"><span class="tool-call-icon">👤</span><span class="subagent-name">${this.escapeHtml(displayName)}</span><span class="subagent-status"><span class="tool-call-spinner"></span>执行中</span><span class="tool-call-toggle">▼</span></div><div class="subagent-body"></div>`;

            contentDiv.appendChild(card);
            subagentCardMap[taskId] = {
                card,
                bodyEl: card.querySelector('.subagent-body'),
                statusEl: card.querySelector('.subagent-status'),
                contentBuffer: '',
            };
        };

        /**
         * 处理 SUBAGENT_CONTENT 事件：将子代理输出追加到卡片内容区。
         */
        const handleSubagentContent = (event) => {
            const taskId = event.taskId || 'unknown';
            const content = event.content || '';
            const cardInfo = subagentCardMap[taskId];
            if (cardInfo) {
                cardInfo.contentBuffer += content;
                if (typeof marked !== 'undefined') {
                    cardInfo.bodyEl.classList.add('markdown-body');
                    cardInfo.bodyEl.style.whiteSpace = '';
                    cardInfo.bodyEl.innerHTML = marked.parse(cardInfo.contentBuffer) + '<span class="streaming-cursor"></span>';
                } else {
                    cardInfo.bodyEl.textContent = cardInfo.contentBuffer;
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
                cardInfo.statusEl.className = `subagent-status ${success ? 'success' : 'error'}`;
                cardInfo.statusEl.innerHTML = success ? '✅ 完成' : '❌ 失败';
                // 最终渲染 Markdown 并移除流式光标
                if (typeof marked !== 'undefined' && cardInfo.contentBuffer) {
                    cardInfo.bodyEl.classList.add('markdown-body');
                    cardInfo.bodyEl.style.whiteSpace = '';
                    cardInfo.bodyEl.innerHTML = marked.parse(cardInfo.contentBuffer);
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
                currentTextContent += jsonStr;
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
                    currentTextContent += event.content || '';
                    // 流式阶段实时用 marked.parse 渲染，保证列表等 Markdown 结构正确显示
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
                    break;
                }
                case 'THINKING': {
                    // 获取或创建可折叠的思考过程块
                    if (!this._currentThinkingBlock) {
                        const wrapper = document.createElement('div');
                        wrapper.className = 'thinking-block';
                        wrapper.innerHTML = '<div class="thinking-header" onclick="this.parentElement.classList.toggle(\'collapsed\')">💭 思考过程 <span class="thinking-toggle">▼</span></div><div class="thinking-content"></div>';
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
                        <div class="subagent-header" onclick="this.parentElement.classList.toggle('expanded')">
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
                    currentTextContent += chunkContent;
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
                    // Token 消耗事件：累计并显示在消息气泡下方（仅 AI 回复）
                    const promptTokens = event.promptTokens || 0;
                    const completionTokens = event.completionTokens || 0;
                    const totalTokens = event.totalTokens || 0;
                    const modelContextWindow = event.modelContextWindow || 0;

                    if (!this._currentTurnTokens) {
                        this._currentTurnTokens = { promptTokens: 0, completionTokens: 0, totalTokens: 0, modelContextWindow: modelContextWindow };
                    }
                    this._currentTurnTokens.promptTokens += promptTokens;
                    this._currentTurnTokens.completionTokens += completionTokens;
                    this._currentTurnTokens.totalTokens += totalTokens;
                    // 使用最近一次事件的 modelContextWindow（通常每次 LLM 调用返回相同值）
                    if (modelContextWindow > 0) {
                        this._currentTurnTokens.modelContextWindow = modelContextWindow;
                    }

                    // 仅更新 assistant 消息气泡下的 Token 信息
                    this.appendTokenInfo(assistantDiv, this._currentTurnTokens);
                    break;
                }
                default: {
                    // 未知事件类型：尝试作为文本内容处理
                    const fallbackContent = event.content || event.result || '';
                    if (fallbackContent) {
                        const textDiv = getOrCreateTextDiv();
                        currentTextContent += fallbackContent;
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
                    sessionId: this.chatSessionId,
                    images: filePaths.length > 0 ? filePaths : undefined
                }),
                signal: this.currentAbortController?.signal
            });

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
                    if (!line.startsWith('data: ')) continue;

                    const data = line.slice(6);
                    if (data === '[DONE]') {
                        streamDone = true;
                        streamDoneProperly = true;
                        console.debug('[SSE] 收到 [DONE] 信号，流正常结束');
                        break;
                    } else if (data.startsWith('[ERROR]')) {
                        const errorText = data.slice(7);
                        const textDiv = getOrCreateTextDiv();
                        currentTextContent += errorText;
                        textDiv.innerHTML = this.escapeHtml(currentTextContent).replace(/\n/g, '<br>');
                    } else {
                        // 每个 data: 行是一个完整的单行 JSON 事件，直接解析
                        handleSseEvent(data);
                    }
                    messagesDiv.scrollTop = messagesDiv.scrollHeight;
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
                console.warn('[SSE] 流未收到 [DONE] 即结束，响应可能不完整');
                var warnDiv = document.createElement('div');
                warnDiv.style.cssText = 'margin-top:8px;padding:6px 12px;background:rgba(245,158,11,0.1);border:1px solid rgba(245,158,11,0.3);border-radius:6px;font-size:12px;color:#b45309;';
                warnDiv.textContent = '⚠ 响应被中断（连接提前关闭，回答可能不完整）';
                assistantDiv.appendChild(warnDiv);
            }
            // 恢复按钮状态：可点击，恢复圆形
            this.currentAbortController = null;
            sendBtn.classList.remove('loading');
            sendBtn.disabled = false;
            sendBtn.innerHTML = '<svg width="18" height="18" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round"><line x1="22" y1="2" x2="11" y2="13"></line><polygon points="22 2 15 22 11 13 2 9 22 2"></polygon></svg>';
            sendBtn.title = '';
        }
            this.processQueuedMessage();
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
    GLaDOSConsole.prototype.addQueuedMessageBubble = function (message) {
        var messagesDiv = document.getElementById('chatMessages');
        if (!messagesDiv) return;
        var uid = 'q' + Date.now() + Math.floor(Math.random() * 1000);
        // 记录 uid 到队列项，发送时据此移除占位气泡
        var last = this._pendingMessageQueue[this._pendingMessageQueue.length - 1];
        if (last) last._uid = uid;

        var div = document.createElement('div');
        div.className = 'message user queued-message';
        div.id = 'queuedMsg-' + uid;
        div.innerHTML =
            '<div class="message-content">' + this.escapeHtml(message) + '</div>' +
            '<div class="queued-badge">⏳ 已排队，当前任务完成后发送</div>';
        messagesDiv.appendChild(div);
        messagesDiv.scrollTop = messagesDiv.scrollHeight;
    };

    GLaDOSConsole.prototype.abortCurrentTask = async function () {
        if (this.currentAbortController) {
            // 先通知后端中断
            try {
                await this.authFetch('/api/chat/abort', {
                    method: 'POST',
                    headers: { 'Content-Type': 'application/json' }
                });
            } catch (e) {
                console.warn('Failed to send abort to server:', e);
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
                    const imgSrc = filePath.startsWith('data:') ? filePath : `/api/files/${filePath}`;
                    html += `<img src="${imgSrc}" alt="Image" class="message-image" onclick="window.open('${imgSrc}', '_blank')">`;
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
        html += `<button class="message-copy-btn" onclick="app.copyMessage(this)" title="复制">📋 复制</button>`;

        // 为所有AI回复添加重试按钮
        if (role === 'assistant') {
            html += `<button class="message-retry-btn" onclick="app.retryTask()" title="重试">🔄 重试</button>`;
        }

        div.innerHTML = html;
        messagesDiv.appendChild(div);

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
     * 格式：已使用token: 1,234 tokens , 已使用上下文: 100K/192K (52.08%)
     * 上下文占用率颜色标记：<30% 默认灰，≥30% 绿，≥60% 黄，≥90% 红
     *
     * @param {HTMLElement} messageEl - 消息容器元素（.message div）
     * @param {Object} tokenUsage - { promptTokens, completionTokens, totalTokens, modelContextWindow }
     */
GLaDOSConsole.prototype.appendTokenInfo = function (messageEl, tokenUsage, durationMs) {
        if (!messageEl) return;
        if (!tokenUsage && (durationMs === undefined || durationMs <= 0)) return;
        let infoEl = messageEl.querySelector('.message-token-info');
        if (!infoEl) {
            infoEl = document.createElement('div');
            infoEl.className = 'message-token-info';
            messageEl.appendChild(infoEl);
        }

        let html = '';

        if (tokenUsage) {
            const modelContextWindow = tokenUsage.modelContextWindow || 0;
            const promptTokens = tokenUsage.promptTokens || 0;
            const completionTokens = tokenUsage.completionTokens || 0;

            // 输入 Token（绿色 ▲）
            html += '输入: <span class="token-input-arrow">▲</span> '
                + this.formatTokenCount(promptTokens);

            // 输出 Token（红色 ▼）
            html += ' &nbsp; 输出: <span class="token-output-arrow">▼</span> '
                + this.formatTokenCount(completionTokens);

            if (modelContextWindow > 0) {
                const usedFormatted = this.formatTokenCount(promptTokens);
                const maxFormatted = this.formatTokenCount(modelContextWindow);
                const pct = (promptTokens / modelContextWindow * 100);

                let ctxColorClass = '';
                if (pct >= 90) {
                    ctxColorClass = 'ctx-red';
                } else if (pct >= 60) {
                    ctxColorClass = 'ctx-yellow';
                } else if (pct >= 30) {
                    ctxColorClass = 'ctx-green';
                }

                html += ' &nbsp; 已使用上下文: ' + usedFormatted + '/' + maxFormatted;
                if (ctxColorClass) {
                    html += ' <span class="' + ctxColorClass + '">(' + pct.toFixed(2) + '%)</span>';
                } else {
                    html += ' (' + pct.toFixed(2) + '%)';
                }
            }
        }

        // 响应耗时
        if (durationMs !== undefined && durationMs > 0) {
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
            console.error('复制失败:', err);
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
        return ['png', 'jpg', 'jpeg', 'gif', 'webp', 'svg'].includes(ext);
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
        
        input.value = '请重试当前会话中未完成的任务';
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
    popup.style.display = 'block';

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
        popup.style.display = 'none';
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
