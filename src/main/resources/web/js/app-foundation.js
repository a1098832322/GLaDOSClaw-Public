// GLaDOS Web Console - Foundation Module

    /**
     * 显示 Toast 通知
     * @param {string} message - 消息内容
     * @param {string} type - 类型：success, error, warning, info
     * @param {number} duration - 显示时长（毫秒），默认3000ms
     */
GLaDOSConsole.prototype.showToast = function (message, type = 'info', duration = 3000) {
        const container = document.getElementById('toastContainer');
        if (!container) return;

        // 创建 toast 元素
        const toast = document.createElement('div');
        toast.className = `toast toast-${type}`;
        
        // 设置图标
        let icon = '';
        switch (type) {
            case 'success':
                icon = '✓';
                break;
            case 'error':
                icon = '✕';
                break;
            case 'warning':
                icon = '⚠';
                break;
            case 'info':
            default:
                icon = 'ℹ';
                break;
        }
        
        toast.innerHTML = `
            <span class="toast-icon">${icon}</span>
            <span class="toast-content">${this.escapeHtml(message)}</span>
            <button class="toast-close" onclick="this.parentElement.remove()">&times;</button>
        `;
        
        container.appendChild(toast);
        
        // 自动移除
        if (duration > 0) {
            setTimeout(() => {
                toast.classList.add('toast-hide');
                setTimeout(() => {
                    if (toast.parentElement) {
                        toast.remove();
                    }
                }, 300);
            }, duration);
        }
};

/**
 * 绑定输入框失焦校验：validateFn(value) 返回错误文案（''/null 表示通过）。
 * 校验失败时在输入框下方就地显示错误提示，输入时自动清除。
 */
GLaDOSConsole.prototype.bindBlurValidation = function (inputId, validateFn) {
    const el = document.getElementById(inputId);
    if (!el || typeof validateFn !== 'function') return;
    const self = this;

    el.addEventListener('blur', function () {
        const error = validateFn(el.value);
        if (error) {
            self.showInputError(el, error);
        } else {
            self.clearInputError(el);
        }
    });

    // 输入过程中清除错误提示，避免持续报红
    el.addEventListener('input', function () {
        self.clearInputError(el);
    });
};

/**
 * 在输入框下方就地显示错误提示，并高亮输入框。
 */
GLaDOSConsole.prototype.showInputError = function (el, message) {
    this.clearInputError(el);
    el.classList.add('input-invalid');
    const err = document.createElement('div');
    err.className = 'input-error-msg';
    err.textContent = message;
    el.insertAdjacentElement('afterend', err);
};

/**
 * 清除输入框的错误提示和高亮。
 */
GLaDOSConsole.prototype.clearInputError = function (el) {
    if (!el) return;
    el.classList.remove('input-invalid');
    const next = el.nextElementSibling;
    if (next && next.classList && next.classList.contains('input-error-msg')) {
        next.remove();
    }
};

GLaDOSConsole.prototype.init = function () {
        // 配置 Markdown 渲染：不开启 breaks，避免列表等块级元素产生多余 <br> 间距
        // 流式渲染阶段用 CSS white-space: pre-wrap 处理换行，finalizeCurrentText 后由 marked 正确渲染
        if (typeof marked !== 'undefined') {
            marked.setOptions({
                breaks: false,
                highlight: function(code, lang, info) {
                    const language = lang || '';
                    if (language === 'mermaid' || language === 'mermaidjs') {
                        return `<pre class="mermaid-code-block" data-lang="mermaid"><code class="language-mermaid">${code}</code></pre>`;
                    }
                    return null;
                }
            });
        }
        
        // 初始化 Mermaid
        this.initMermaid();
        
        this.bindNavigation();
        // 注意：bindChat 等不再在这里调用，而是在页面加载时动态调用
        this.bindModal();
        this.bindLogin();
        this.bindThemeToggle();
        this.loadThemePreference();
        this.checkAuthAndInit();
        this.checkAutoUpdate();
};

    /**
     * 动态加载页面 HTML 文件
     * @param {string} page - 页面名称
     */
GLaDOSConsole.prototype.loadPageHTML = async function (page) {
        const container = document.getElementById('dynamic-pages-container');
        if (!container) return;

        // 映射页面名称到 HTML 文件名
        const pageMap = {
            'chat': 'chat.html',
            'channels': 'control-pages.html',
            'sessions': 'control-pages.html',
            'cron': 'control-pages.html',
            'workspace': 'agent-pages.html',
            'skills': 'agent-pages.html',
            'skill-marketplace': 'marketplace-collab.html',
            'mcp': 'agent-pages.html',
            'collaboration': 'marketplace-collab.html',
            'agents': 'agent-pages.html',
            'teams': 'agent-pages.html',
            'evolution-review': 'evolution-review.html',
            'feedback': 'feedback.html',
            'models': 'settings-pages.html',
            'model-management': 'settings-pages.html',
            'token-usage': 'settings-pages.html',
            'environments': 'settings-pages.html',
            'update': 'update-page.html',
            'plugins': 'plugins.html'
        };

        const fileName = pageMap[page];
        if (!fileName) {
            console.warn(`No HTML file mapped for page: ${page}`);
            return;
        }

        try {
            // 显示加载状态
            container.innerHTML = '<div class="empty-state">加载中...</div>';

            // 从 partials 文件夹加载 HTML
            const response = await fetch(`partials/${fileName}`);
            if (!response.ok) {
                throw new Error(`Failed to load page: ${page}`);
            }

            const html = await response.text();
            
            // 检查是否需要添加额外的包装（例如 settings-pages.html 可能需要 section 包装）
            let content = html;
            
            // 将内容插入容器
            container.innerHTML = content;

            // 页面加载完成后，重新绑定事件
            this.rebindPageEvents(page);
            
            // 加载页面数据（如果需要）
            this.loadPageData(page);
            
            // 为新加载的页面添加 active 类，使其显示
            // 移除其他页面的 active 类
            container.querySelectorAll('.page').forEach(p => {
                p.classList.remove('active');
            });
            const activePage = container.querySelector(`#page-${page}`);
            if (activePage) {
                activePage.classList.add('active');
            }

        } catch (error) {
            console.error(`Error loading page ${page}:`, error);
            container.innerHTML = `
                <div class="empty-state">
                    <p>加载页面失败：${error.message}</p>
                    <button class="btn btn-primary" onclick="location.reload()">刷新页面</button>
                </div>
            `;
        }
};

    /**
     * 重新绑定页面事件
     * @param {string} page - 页面名称
     */
GLaDOSConsole.prototype.rebindPageEvents = function (page) {
        // 根据页面重新绑定对应的事件
        switch (page) {
            case 'chat':
                this.bindChat();
                break;
            // 其他页面可以在这里添加对应的事件绑定
            // 注意：目前大部分功能是通过 loadPageData() 方法加载数据的
            // 事件绑定会在数据加载完成后自动处理
        }
};

GLaDOSConsole.prototype.bindNavigation = function () {
        // Nav items
        document.querySelectorAll('.nav-item').forEach(item => {
            item.addEventListener('click', (e) => {
                e.preventDefault();
                const page = item.dataset.page;
                this.navigateTo(page);
            });
        });

        // Nav group collapse
        document.querySelectorAll('.nav-group-header').forEach(header => {
            header.addEventListener('click', () => {
                const group = header.parentElement;
                group.classList.toggle('collapsed');
            });
        });

        // Hash change
        window.addEventListener('hashchange', () => {
            const page = window.location.hash.slice(1) || 'chat';
            this.navigateTo(page, false);
        });
};

GLaDOSConsole.prototype.navigateTo = function (page, updateHash = true) {
        // Update nav
        document.querySelectorAll('.nav-item').forEach(item => {
            item.classList.toggle('active', item.dataset.page === page);
        });

        // Update page
        document.querySelectorAll('.page').forEach(p => {
            p.classList.toggle('active', p.id === `page-${page}`);
        });

        // Update title
        const titles = {
            chat: '对话',
            channels: '通道',
            sessions: '会话',
            cron: '定时任务',
            workspace: '工作空间',
            skills: '技能',
            'skill-marketplace': 'Skill 市场',
            mcp: 'MCP 服务器',
            models: '提供商配置',
            'model-management': '模型管理',
            environments: '环境配置',
            'token-usage': 'Token 用量',
            collaboration: '多Agent协同',
            agents: '智能体管理',
            teams: '团队管理',
            update: '在线更新',
            'evolution-review': 'AI进化审核',
            plugins: '插件管理',
            feedback: '问题反馈'
        };
        document.getElementById('pageTitle').textContent = titles[page] || page;

        // 控制搜索图标的显示/隐藏（在页面描述右侧）
        const searchToggle = document.getElementById('marketplaceSearchToggle');
        const searchBox = document.getElementById('marketplaceSearchBox');
        if (searchToggle) {
            if (page === 'skill-marketplace') {
                searchToggle.style.visibility = 'visible';
            } else {
                searchToggle.style.visibility = 'hidden';
                // 离开页面时收起搜索框
                if (searchBox) {
                    searchBox.classList.remove('active');
                }
            }
        }

        // 动态加载页面 HTML
        this.loadPageHTML(page);

        // 特定页面每次导航都刷新数据
        if (page === 'plugins' || page === 'sessions') {
            this.loadPageData(page);
        }

        if (updateHash) {
            window.location.hash = page;
        }

        this.currentPage = page;
};

GLaDOSConsole.prototype.loadInitialPage = function () {
        const page = window.location.hash.slice(1) || 'chat';
        this.navigateTo(page, false);
};

GLaDOSConsole.prototype.loadPageData = function (page) {
        switch (page) {
            case 'chat': this.loadChatHistory(); this.loadChatSessions(); break;
            case 'channels': this.loadChannels(); break;
            case 'sessions': this.loadSessions(); break;
            case 'cron': this.loadCronJobs(); break;
            case 'workspace': this.loadWorkspaceFiles(); break;
            case 'skills': this.loadSkills(); break;
            case 'skill-marketplace': this.loadSkillMarketplace(); break;
            case 'mcp': this.loadMcpServers(); break;
            case 'models': this.loadProviders().then(() => this.loadCurrentModel()); break;
            case 'model-management': this.loadModelManagement(); break;
            case 'environments': this.loadAgentConfig(); break;
            case 'token-usage': this.loadTokenUsage(); break;
            case 'collaboration': this.loadCollaborations(); break;
            case 'agents': this.loadAgents(); break;
            case 'teams': this.loadTeams(); break;
            case 'update': this.loadUpdatePage(); break;
            case 'evolution-review': this.loadEvolutionPage(); break;
            case 'plugins': this.loadPluginsPage(); break;
            case 'feedback': this.loadFeedbackPage(); break;
        }
};

GLaDOSConsole.prototype.bindModal = function () {
        document.getElementById('modalClose').onclick = () => this.hideModal();
        document.getElementById('modalCancel').onclick = () => this.hideModal();
        document.getElementById('modal').onclick = (e) => {
            // _modalBlockOutsideClose 为 true 时（如团队资源管理器），点击空白不关闭，仅可点 X 关闭
            if (e.target.id === 'modal' && !this._modalBlockOutsideClose) this.hideModal();
        };
};

GLaDOSConsole.prototype.showModal = function (title, content, onConfirm) {
        document.getElementById('modalTitle').textContent = title;
        document.getElementById('modalBody').innerHTML = content;
        document.getElementById('modalConfirm').style.display = onConfirm ? 'block' : 'none';
        document.getElementById('modalConfirm').onclick = async () => {
            if (onConfirm) {
                // onConfirm 返回 false 时保持弹窗不关闭（用于校验失败等场景）
                const result = await onConfirm();
                if (result !== false) this.hideModal();
            } else {
                this.hideModal();
            }
        };
        document.getElementById('modal').classList.add('active');
};

GLaDOSConsole.prototype.hideModal = function () {
        document.getElementById('modal').classList.remove('active');
        // 关闭时还原大弹窗类（团队资源管理器使用）
        var mc = document.getElementById('modal').querySelector('.modal-content');
        if (mc) mc.classList.remove('modal-lg');
        this._modalBlockOutsideClose = false;
};

/** 切换大模态框（~86% 屏），供团队资源管理器使用 */
GLaDOSConsole.prototype.setModalLarge = function (large) {
        var mc = document.getElementById('modal').querySelector('.modal-content');
        if (mc) mc.classList.toggle('modal-lg', !!large);
};

GLaDOSConsole.prototype.capitalize = function (str) {
        return str.charAt(0).toUpperCase() + str.slice(1);
};

GLaDOSConsole.prototype.escapeHtml = function (text) {
        const div = document.createElement('div');
        div.textContent = text;
        return div.innerHTML;
};

/**
 * 自定义确认弹窗，代替浏览器原生 confirm()，支持亮色/暗色主题。
 * opts: { title, body (HTML), confirmText, cancelText, confirmClass, onConfirm, onCancel }
 */
GLaDOSConsole.prototype.showConfirm = function (opts) {
    const overlay = document.createElement('div');
    overlay.className = 'modal active';
    overlay.onclick = function (e) { if (e.target === overlay) close(null); };

    const btnClass = opts.confirmClass || 'btn-primary';
    const confirmText = opts.confirmText || '确认';
    const cancelText = opts.cancelText || '取消';

    overlay.innerHTML =
        '<div class="modal-content" style="max-width:480px;">' +
        '  <div class="modal-header">' +
        '    <h3>' + (opts.title || '确认') + '</h3>' +
        '    <button class="modal-close">&times;</button>' +
        '  </div>' +
        '  <div class="modal-body">' + (opts.body || '') + '</div>' +
        '  <div class="modal-footer">' +
        '    <button class="btn btn-secondary" id="confirmCancel">' + cancelText + '</button>' +
        '    <button class="btn ' + btnClass + '" id="confirmOk">' + confirmText + '</button>' +
        '  </div>' +
        '</div>';

    document.body.appendChild(overlay);

    function close(result) {
        overlay.remove();
        if (result && opts.onConfirm) opts.onConfirm();
        if (!result && opts.onCancel) opts.onCancel();
    }

    overlay.querySelector('.modal-close').onclick = function () { close(null); };
    overlay.querySelector('#confirmCancel').onclick = function () { close(null); };
    overlay.querySelector('#confirmOk').onclick = function () { close(true); };

    // ESC 关闭
    function onEsc(e) { if (e.key === 'Escape') { document.removeEventListener('keydown', onEsc); close(null); } }
    document.addEventListener('keydown', onEsc);
};

/**
 * 自定义右键菜单
 * items: [{ label, icon, onClick }]
 */
GLaDOSConsole.prototype.showContextMenu = function (e, items) {
    e.preventDefault();
    // 移除已有菜单
    const existing = document.querySelector('.context-menu');
    if (existing) existing.remove();

    const menu = document.createElement('div');
    menu.className = 'context-menu active';
    menu.style.left = e.clientX + 'px';
    menu.style.top = e.clientY + 'px';

    items.forEach(item => {
        const el = document.createElement('div');
        el.className = 'context-menu-item';
        el.innerHTML = (item.icon || '') + ' ' + (item.label || '');
        el.onclick = () => {
            menu.remove();
            document.removeEventListener('click', closeMenu);
            item.onClick();
        };
        menu.appendChild(el);
    });

    // 防止超出视口
    document.body.appendChild(menu);
    const rect = menu.getBoundingClientRect();
    if (rect.right > window.innerWidth) menu.style.left = (e.clientX - rect.width) + 'px';
    if (rect.bottom > window.innerHeight) menu.style.top = (e.clientY - rect.height) + 'px';

    function closeMenu() {
        menu.remove();
        document.removeEventListener('click', closeMenu);
    }
    setTimeout(() => document.addEventListener('click', closeMenu), 0);
};

/**
 * 启动时自动检查更新（若用户在更新页面勾选了自动检查）。
 */
GLaDOSConsole.prototype.checkAutoUpdate = async function () {
    try {
        var resp = await this.authFetch('/api/update/config');
        if (!resp.ok) return;
        var cfg = await resp.json();
        if (!cfg.autoCheckEnabled) return;

        // 检查是否有更新
        var statusResp = await this.authFetch('/api/update/check');
        if (!statusResp.ok) return;
        var data = await statusResp.json();
        if (!data.hasUpdate || !data.update) return;

        // 弹出更新提示
        var self = this;
        this.showUpdateAvailableModal(data.update);
    } catch (e) {
        // 静默失败，不打扰用户
    }
};

GLaDOSConsole.prototype.showUpdateAvailableModal = function (updateInfo) {
    var bodyHtml = '<p>检测到新版本 <strong>' + this.escapeHtml(updateInfo.version || '') + '</strong></p>';
    if (updateInfo.changelog) {
        bodyHtml += '<div style="max-height:200px;overflow-y:auto;margin-top:8px;padding:10px;background:var(--bg);border-radius:6px;font-size:13px;white-space:pre-wrap;">'
                 + this.escapeHtml(updateInfo.changelog) + '</div>';
    }
    this.showConfirm({
        title: '🔄 发现新版本',
        body: bodyHtml,
        confirmText: '前往更新页面',
        confirmClass: 'btn-primary',
        onConfirm: function () { app.navigateTo('update', true); }
    });
};

    /**
     * 转义 JavaScript 字符串中的特殊字符，用于 onclick 等事件处理器
     */
/** 将 AI 回复中的 file:/// 本地路径转为 /api/files/ HTTP 路径 */
GLaDOSConsole.prototype.rewriteLocalUrls = function (text) {
    if (!text) return text;
    return text.replace(/file:\/\/\/([^\s)"'<>]+)/g, '/api/files/$1');
};

/** 标记渲染后将 /api/files/ 图片 markdown 语法转为可点击放大的 <img> 标签 */
GLaDOSConsole.prototype.renderFileImages = function (html) {
    if (!html) return html;
    return html.replace(/!\[([^\]]*)\]\(\/api\/files\/([^)]+)\)/g,
        '<img src="/api/files/$2" alt="$1" class="inline-file-image" ' +
        'onclick="app.showImageOverlay(\'/api/files/$2\')" ' +
        'style="max-width:100%;border-radius:8px;margin:8px 0;cursor:pointer;">');
};

/** 全屏遮罩查看图片（类似 mermaid 预览） */
GLaDOSConsole.prototype.showImageOverlay = function (src) {
    var overlay = document.createElement('div');
    overlay.className = 'image-overlay';
    overlay.style.cssText = 'position:fixed;top:0;left:0;width:100%;height:100%;' +
        'background:rgba(0,0,0,0.9);z-index:99999;display:flex;align-items:center;justify-content:center;cursor:pointer;';
    overlay.onclick = function() { overlay.remove(); };

    var img = document.createElement('img');
    img.src = src;
    img.style.cssText = 'max-width:95vw;max-height:95vh;object-fit:contain;';
    overlay.appendChild(img);
    document.body.appendChild(overlay);

    // ESC 关闭
    function escHandler(e) { if (e.key === 'Escape') { overlay.remove(); document.removeEventListener('keydown', escHandler); } }
    document.addEventListener('keydown', escHandler);
};

GLaDOSConsole.prototype.escapeJsString = function (str) {
        if (!str) return '';
        return str
            .replace(/\\/g, '\\\\')
            .replace(/'/g, "\\'")
            .replace(/"/g, '\\"')
            .replace(/\n/g, '\\n')
            .replace(/\r/g, '\\r')
            .replace(/\t/g, '\\t');
};

    /**
     * 显示自定义确认对话框（替代原生 confirm）
     * @param {string} message - 确认消息
     * @param {string} title - 对话框标题，默认"确认操作"
     * @param {string} confirmText - 确认按钮文字，默认"确认"
     * @param {string} cancelText - 取消按钮文字，默认"取消"
     * @returns {Promise<boolean>} 用户是否确认
     */
GLaDOSConsole.prototype.customConfirm = async function (message, title = '确认操作', confirmText = '确认', cancelText = '取消') {
        const modal = document.getElementById('modal');
        const modalTitle = document.getElementById('modalTitle');
        const modalBody = document.getElementById('modalBody');
        const modalConfirm = document.getElementById('modalConfirm');
        const modalCancel = document.getElementById('modalCancel');

        // 设置标题和内容
        modalTitle.textContent = title;
        modalBody.innerHTML = `<p>${this.escapeHtml(message)}</p>`;

        // 设置按钮文字
        modalConfirm.textContent = confirmText;
        modalCancel.textContent = cancelText;

        // 显示确认按钮
        modalConfirm.style.display = 'block';

        // 创建 Promise 来等待用户响应
        return new Promise((resolve) => {
            const handleConfirm = async () => {
                resolve(true);
                this.hideModal();
                modalConfirm.onclick = null;
                modalCancel.onclick = null;
            };

            const handleCancel = () => {
                resolve(false);
                this.hideModal();
                modalConfirm.onclick = null;
                modalCancel.onclick = null;
            };

            modalConfirm.onclick = handleConfirm;
            modalCancel.onclick = handleCancel;

            // 显示模态框
            modal.classList.add('active');
        });
};

    /**
     * 显示自定义信息对话框（替代原生 alert）
     * @param {string} message - 消息内容
     * @param {string} title - 对话框标题，默认"提示"
     * @param {string} okText - 确定按钮文字，默认"确定"
     * @param {string} type - 消息类型：info, success, warning, error
     */
GLaDOSConsole.prototype.customAlert = function (message, title = '提示', okText = '确定', type = 'info') {
        const modal = document.getElementById('modal');
        const modalTitle = document.getElementById('modalTitle');
        const modalBody = document.getElementById('modalBody');
        const modalConfirm = document.getElementById('modalConfirm');
        const modalCancel = document.getElementById('modalCancel');

        // 设置标题和内容
        modalTitle.textContent = title;
        modalBody.innerHTML = `<p>${this.escapeHtml(message)}</p>`;

        // 隐藏确认按钮，只显示取消按钮
        modalConfirm.style.display = 'none';
        modalCancel.style.display = 'block';
        modalCancel.textContent = okText;

        // 根据类型设置图标
        let icon = 'ℹ';
        switch (type) {
            case 'success':
                icon = '✓';
                break;
            case 'error':
                icon = '✕';
                break;
            case 'warning':
                icon = '⚠';
                break;
            case 'info':
            default:
                icon = 'ℹ';
                break;
        }

        // 显示自定义图标
        modalBody.innerHTML = `
            <div style="display: flex; align-items: center; gap: 12px; margin-bottom: 16px;">
                <span style="font-size: 32px; color: var(--${type === 'info' ? 'primary' : type});">${icon}</span>
                <p style="margin: 0; flex: 1;">${this.escapeHtml(message)}</p>
            </div>
        `;

        // 绑定确定按钮事件
        modalCancel.onclick = () => {
            this.hideModal();
            modalCancel.onclick = null;
        };

        // 显示模态框
        modal.classList.add('active');
};

    /**
     * 显示自定义输入对话框（替代原生 prompt）
     * @param {string} message - 输入提示消息
     * @param {string} defaultValue - 默认值
     * @param {string} title - 对话框标题，默认"输入"
     * @param {string} confirmText - 确认按钮文字，默认"确认"
     * @param {string} cancelText - 取消按钮文字，默认"取消"
     * @returns {Promise<string|null>} 用户输入的内容，取消则返回 null
     */
GLaDOSConsole.prototype.customPrompt = async function (message, defaultValue = '', title = '输入', confirmText = '确认', cancelText = '取消') {
        const modal = document.getElementById('modal');
        const modalTitle = document.getElementById('modalTitle');
        const modalBody = document.getElementById('modalBody');
        const modalConfirm = document.getElementById('modalConfirm');
        const modalCancel = document.getElementById('modalCancel');

        // 设置标题和内容
        modalTitle.textContent = title;

        // 创建输入框
        const inputId = 'customPromptInput_' + Date.now();
        modalBody.innerHTML = `
            <p>${this.escapeHtml(message)}</p>
            <div class="form-group">
                <input type="text" id="${inputId}" class="form-control" value="${this.escapeHtml(defaultValue)}" placeholder="请输入内容" autofocus>
            </div>
        `;

        // 显示确认和取消按钮
        modalConfirm.style.display = 'block';
        modalCancel.style.display = 'block';
        modalConfirm.textContent = confirmText;
        modalCancel.textContent = cancelText;

        // 获取输入框元素
        const inputElement = document.getElementById(inputId);
        setTimeout(() => inputElement.focus(), 100);

        // 创建 Promise 来等待用户响应
        return new Promise((resolve) => {
            const handleConfirm = () => {
                resolve(inputElement.value);
                this.hideModal();
                modalConfirm.onclick = null;
                modalCancel.onclick = null;
            };

            const handleCancel = () => {
                resolve(null);
                this.hideModal();
                modalConfirm.onclick = null;
                modalCancel.onclick = null;
            };

            modalConfirm.onclick = handleConfirm;
            modalCancel.onclick = handleCancel;

            // 监听回车键
            const handleKeyPress = (e) => {
                if (e.key === 'Enter') {
                    handleConfirm();
                } else if (e.key === 'Escape') {
                    handleCancel();
                }
            };

            inputElement.addEventListener('keypress', handleKeyPress);

            // 清理函数
            const cleanup = () => {
                inputElement.removeEventListener('keypress', handleKeyPress);
                modalConfirm.onclick = null;
                modalCancel.onclick = null;
            };

            // 绑定关闭事件时的清理
            const originalHideModal = this.hideModal.bind(this);
            this.hideModal = () => {
                cleanup();
                originalHideModal();
            };

            // 显示模态框
            modal.classList.add('active');
        });
};

    /**
     * 显示自定义对话框（通用方法）
     * @param {Object} options - 配置选项
     * @param {string} options.title - 对话框标题
     * @param {string} options.content - 对话框内容（HTML 或文本）
     * @param {boolean} options.showConfirm - 是否显示确认按钮，默认 false
     * @param {boolean} options.showCancel - 是否显示取消按钮，默认 true
     * @param {string} options.confirmText - 确认按钮文字
     * @param {string} options.cancelText - 取消按钮文字
     * @param {Function} options.onConfirm - 确认回调函数
     * @param {Function} options.onCancel - 取消回调函数
     */
GLaDOSConsole.prototype.customDialog = function (options) {
        const modal = document.getElementById('modal');
        const modalTitle = document.getElementById('modalTitle');
        const modalBody = document.getElementById('modalBody');
        const modalConfirm = document.getElementById('modalConfirm');
        const modalCancel = document.getElementById('modalCancel');

        // 设置标题
        modalTitle.textContent = options.title || '对话框';

        // 设置内容
        if (typeof options.content === 'string') {
            if (options.content.includes('<')) {
                // 如果是 HTML，直接插入
                modalBody.innerHTML = options.content;
            } else {
                // 如果是文本，转义后插入
                modalBody.innerHTML = `<p>${this.escapeHtml(options.content)}</p>`;
            }
        }

        // 控制按钮显示
        modalConfirm.style.display = options.showConfirm ? 'block' : 'none';
        modalCancel.style.display = options.showCancel ? 'block' : 'none';

        // 设置按钮文字
        if (options.confirmText) modalConfirm.textContent = options.confirmText;
        if (options.cancelText) modalCancel.textContent = options.cancelText;

        // 绑定事件
        if (options.onConfirm) {
            modalConfirm.onclick = async () => {
                // onConfirm 返回 false 时保持弹窗不关闭（用于校验失败等场景）
                const result = await options.onConfirm();
                if (result !== false) this.hideModal();
            };
        } else {
            modalConfirm.onclick = () => {
                this.hideModal();
            };
        }

        if (options.onCancel) {
            modalCancel.onclick = async () => {
                await options.onCancel();
                this.hideModal();
            };
        } else {
            modalCancel.onclick = () => {
                this.hideModal();
            };
        }

        // 显示模态框
        modal.classList.add('active');
};

