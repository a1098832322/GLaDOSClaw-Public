// GLaDOS Web Console - Foundation Module

// 前后端附件白名单的前端镜像：具体 MIME 仍由后端最终校验。
GLaDOSConsole.prototype.isSupportedAttachment = function (fileOrName) {
    const name = typeof fileOrName === 'string' ? fileOrName : (fileOrName && fileOrName.name) || '';
    const ext = name.toLowerCase().split('.').pop();
    const allowed = ['jpg', 'jpeg', 'png', 'gif', 'webp',
        'txt', 'json', 'pdf', 'doc', 'docx', 'xls', 'xlsx', 'ppt', 'pptx'];
    if (allowed.includes(ext)) return true;
    const type = typeof fileOrName === 'string' ? '' : ((fileOrName && fileOrName.type) || '');
    return ['image/jpeg', 'image/png', 'image/gif', 'image/webp'].includes(type);
};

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
            <button class="toast-close" type="button" aria-label="Close notification">&times;</button>
        `;
        
        container.appendChild(toast);

        const dismissToast = () => {
            if (toast._isDismissing) return;
            toast._isDismissing = true;

            const shouldAnimate = !document.body.classList.contains('dark-theme') &&
                !window.matchMedia('(prefers-reduced-motion: reduce)').matches;
            if (!shouldAnimate) {
                toast.remove();
                return;
            }

            toast.classList.add('toast-hide');
            setTimeout(() => toast.remove(), 190);
        };

        toast.querySelector('.toast-close').addEventListener('click', dismissToast);
        
        // 自动移除
        if (duration > 0) {
            setTimeout(dismissToast, duration);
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
            const originalMarkedParse = marked.parse.bind(marked);
            marked.parse = (source, options) => this.sanitizeRenderedHtml(originalMarkedParse(source, options));
        }
        
        // 初始化 Mermaid
        this.initMermaid();
        
        this.bindNavigation();
        this.initLightMenuIcons();
        this.initLightLogoAnimations();
        // 注意：bindChat 等不再在这里调用，而是在页面加载时动态调用
        this.bindModal();
        this.bindLogin();
        this.bindLogout();
        this.bindThemeToggle();
        this.bindLoginThemeToggle();
        this.bindDeclarativeActions();
        this.loadThemePreference();
        this.initAutoHideScrollbars();
        this.checkAuthAndInit();
        this.checkAutoUpdate();
};

/**
 * Handles declarative controls rendered in partials. Keeping this allowlist
 * explicit prevents server-rendered markup from becoming an arbitrary method
 * invocation surface and removes the need for inline event attributes.
 */
GLaDOSConsole.prototype.bindDeclarativeActions = function () {
    if (document.documentElement.dataset.declarativeActionsBound === 'true') return;
    document.documentElement.dataset.declarativeActionsBound = 'true';

    document.addEventListener('click', (event) => {
        const control = event.target.closest('[data-app-action]');
        if (!control) return;

        const args = this.parseActionArguments(control.dataset.appArgs);
        const stopPropagation = control.dataset.appStopPropagation === 'true';
        switch (control.dataset.appAction) {
            case 'toggle-team-sidebar':
                this.toggleTeamSidebar();
                break;
            case 'close-modal': {
                const modal = document.getElementById(control.dataset.appTarget);
                if (modal) modal.classList.remove('active');
                break;
            }
            case 'close-team-panel': {
                const panel = document.getElementById(control.dataset.appTarget);
                if (panel) panel.style.display = 'none';
                break;
            }
            case 'toggle-parent-class':
                control.parentElement?.classList.toggle(control.dataset.appTarget);
                break;
            case 'open-url':
                window.open(args[0], '_blank', 'noopener');
                break;
            case 'copy-message':
                this.copyMessage(control);
                break;
            case 'reload-page':
                window.location.reload();
                break;
            case 'load-evolution-page':
                this.loadEvolutionPage();
                break;
            case 'scroll-evolution-section':
                this.scrollToEvolutionSection(control.dataset.appTarget);
                break;
            case 'load-reflection-proposals':
                this.loadReflectionProposals();
                break;
            case 'load-tool-health':
                this.loadToolHealth();
                break;
            case 'load-prompt-variants':
                this.loadPromptVariants();
                break;
            case 'load-my-feedback':
                this.loadMyFeedback();
                break;
            case 'load-public-feedback':
                this.loadPublicFeedback();
                break;
            default:
                if (!this.invokeAllowedAction(control.dataset.appAction, args, event)) return;
        }
        if (stopPropagation) event.stopPropagation();
        event.preventDefault();
    });

    document.addEventListener('input', (event) => {
        switch (event.target.dataset.appInputAction) {
            case 'filter-skills':
                this.filterSkills();
                break;
            case 'filter-agents':
                this.filterAgents();
                break;
            default:
                return;
        }
    });

    document.addEventListener('change', (event) => {
        switch (event.target.dataset.appChangeAction) {
            case 'toggle-sub-item':
                this.toggleSubItem(event.target.dataset.appTarget);
                break;
            case 'toggle-blacklist':
                this.toggleBlacklistEnabled();
                break;
            default:
                return;
        }
    });

    document.addEventListener('contextmenu', (event) => {
        const control = event.target.closest('[data-app-context-action]');
        if (!control || !this.invokeAllowedAction(
            control.dataset.appContextAction,
            this.parseActionArguments(control.dataset.appContextArgs),
            event
        )) return;
        event.preventDefault();
    });
};

GLaDOSConsole.prototype.actionAttributes = function (action, args = [], options = {}) {
    const attributes = [
        `data-app-action="${this.escapeHtml(action)}"`,
        `data-app-args="${this.actionArgsValue(args)}"`
    ];
    if (options.stopPropagation) attributes.push('data-app-stop-propagation="true"');
    return attributes.join(' ');
};

GLaDOSConsole.prototype.contextActionAttributes = function (action, args = []) {
    return `data-app-context-action="${this.escapeHtml(action)}" data-app-context-args="${this.actionArgsValue(args)}"`;
};

/**
 * 将声明式操作参数序列化为可安全内嵌在 HTML 属性值中的 JSON。
 *
 * <p>注意：escapeHtml 基于 innerHTML 序列化，不会转义双引号；而 JSON 序列化必然
 * 产生引号，直接拼进 data-app-args="..." 会把属性值截断，导致 parseActionArguments
 * 解析失败（"Ignoring malformed declarative action arguments"），按钮参数静默丢失。
 * 因此这里额外把 " 转义为 &quot;，浏览器读取 dataset 时自动还原为原始 JSON。</p>
 */
GLaDOSConsole.prototype.actionArgsValue = function (args) {
    return this.escapeHtml(JSON.stringify(args)).replace(/"/g, '&quot;');
};

GLaDOSConsole.prototype.parseActionArguments = function (serializedArgs) {
    if (!serializedArgs) return [];
    try {
        const args = JSON.parse(serializedArgs);
        return Array.isArray(args) ? args : [];
    } catch (error) {
        GLaDOSLogger.warn('Ignoring malformed declarative action arguments');
        return [];
    }
};

GLaDOSConsole.prototype.invokeAllowedAction = function (action, args, event) {
    const allowedActions = new Set([
        'editChannel', 'viewSkill', 'editSkill', 'deleteSkill', 'viewCollabDetail',
        'deleteCollab', 'installSkill', 'updateSkill', 'editProvider', 'deleteProvider',
        'editModel', 'deleteModel', 'viewSessionDetail', 'deleteSession', 'loadFile',
        'viewAgentDetail', 'openAgentWorkspace', 'showAgentFormModal', 'sendAgentMessageModal',
        'deleteAgent', 'loadPrivateMessages', 'openInExplorer', 'approveProposal',
        'rejectProposal', 'applyProposal', 'viewPromptDetail', 'applyPromptVariant',
        'rejectPromptVariant', 'selectTeam', 'showTeamFormModal', 'deleteTeam',
        'showImageOverlay', 'removeTeamFile', 'stopAgent', 'showMemberContextMenu',
        'showTaskActions', 'doTaskAction', 'testMcpServer', 'showEditMcpServerModal',
        'deleteMcpServer', 'toggleMcpTypeFields', 'toggleEditMcpTypeFields',
        'showFeedbackDetail', 'removePendingFile', 'toggleStarSession', 'deleteChatSession',
        'cancelQueuedMessage', 'copyMessage', 'retryTask', 'installClawHubPlugin',
        'togglePlugin', 'reloadPlugin', 'deleteLocalPlugin', 'filterModelsByProvider'
    ]);
    if (!allowedActions.has(action) || typeof this[action] !== 'function') return false;
    if (action === 'showMemberContextMenu') {
        this[action](event, ...args);
    } else {
        this[action](...args);
    }
    return true;
};

/**
 * Removes executable markup from Markdown output before it reaches innerHTML.
 * Markdown is generated by models and may contain raw HTML, so escaping only
 * the original prompt is insufficient.
 */
GLaDOSConsole.prototype.sanitizeRenderedHtml = function (html) {
    if (!html || typeof DOMParser === 'undefined') return html || '';
    const allowedTags = new Set([
        'a', 'abbr', 'b', 'blockquote', 'br', 'code', 'del', 'details', 'div', 'em',
        'h1', 'h2', 'h3', 'h4', 'h5', 'h6', 'hr', 'i', 'img', 'input', 'li', 'ol',
        'p', 'pre', 's', 'span', 'strong', 'summary', 'table', 'tbody', 'td', 'th',
        'thead', 'tr', 'ul'
    ]);
    const globalAttributes = new Set(['class', 'title', 'align', 'aria-label']);
    const tagAttributes = {
        a: new Set(['href']),
        img: new Set(['src', 'alt', 'width', 'height']),
        input: new Set(['type', 'checked', 'disabled'])
    };
    const documentNode = new DOMParser().parseFromString(String(html), 'text/html');
    const elements = Array.from(documentNode.body.querySelectorAll('*'));
    for (const element of elements) {
        const tag = element.tagName.toLowerCase();
        if (!allowedTags.has(tag)) {
            element.remove();
            continue;
        }
        for (const attribute of Array.from(element.attributes)) {
            const name = attribute.name.toLowerCase();
            const allowed = globalAttributes.has(name) || (tagAttributes[tag] && tagAttributes[tag].has(name));
            if (!allowed || name.startsWith('on') || !this.isSafeRenderedUrl(tag, name, attribute.value)) {
                element.removeAttribute(attribute.name);
            }
        }
    }
    return documentNode.body.innerHTML;
};

GLaDOSConsole.prototype.isSafeRenderedUrl = function (tag, attribute, value) {
    if ((tag !== 'a' || attribute !== 'href') && (tag !== 'img' || attribute !== 'src')) return true;
    const url = String(value || '').trim();
    if (!url) return false;
    if (tag === 'img') {
        return /^\/api\/files\/uploads\//i.test(url)
            || /^data:image\/(png|jpeg|gif|webp);base64,/i.test(url);
    }
    return /^(https?:|mailto:|#)/i.test(url);
};

GLaDOSConsole.prototype.initAutoHideScrollbars = function () {
        const visibleDuration = 900;
        const hideTimers = new WeakMap();

        const hasOverflow = (element) =>
            element.scrollHeight > element.clientHeight + 1 ||
            element.scrollWidth > element.clientWidth + 1;

        const findScrollableHost = (target, includeDocumentScroller = true) => {
            let element = target instanceof Element ? target : null;
            while (element && element !== document.body) {
                const style = window.getComputedStyle(element);
                const allowsScroll = /auto|scroll|overlay/.test(style.overflowY) ||
                    /auto|scroll|overlay/.test(style.overflowX);
                if (allowsScroll && hasOverflow(element)) return element;
                element = element.parentElement;
            }

            if (!includeDocumentScroller) return null;
            const documentScroller = document.scrollingElement || document.documentElement;
            return hasOverflow(documentScroller) ? documentScroller : null;
        };

        const showScrollbar = (element) => {
            if (!element || !hasOverflow(element)) return;
            const existingTimer = hideTimers.get(element);
            if (existingTimer) window.clearTimeout(existingTimer);
            element.classList.add('scrollbar-active');
        };

        const hideScrollbar = (element) => {
            if (!element) return;
            const existingTimer = hideTimers.get(element);
            if (existingTimer) window.clearTimeout(existingTimer);
            const timer = window.setTimeout(() => {
                element.classList.remove('scrollbar-active');
                hideTimers.delete(element);
            }, visibleDuration);
            hideTimers.set(element, timer);
        };

        document.addEventListener('scroll', (event) => {
            const target = event.target === document
                ? (document.scrollingElement || document.documentElement)
                : event.target;
            showScrollbar(target);
            hideScrollbar(target);
        }, true);

        document.addEventListener('pointerover', (event) => {
            showScrollbar(findScrollableHost(event.target, false));
        });

        document.addEventListener('pointerout', (event) => {
            const host = findScrollableHost(event.target, false);
            if (host && !host.contains(event.relatedTarget)) hideScrollbar(host);
        });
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
            'plugins': 'plugins.html',
            'guide': 'guide.html'
        };

        const fileName = pageMap[page];
        if (!fileName) {
            GLaDOSLogger.warn(`No HTML file mapped for page: ${page}`);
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
            GLaDOSLogger.error(`Error loading page ${page}:`, error);
            container.innerHTML = `
                <div class="empty-state">
                    <p>加载页面失败：${error.message}</p>
                    <button class="btn btn-primary" data-app-action="reload-page">刷新页面</button>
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

GLaDOSConsole.prototype.initLightLogoAnimations = function () {
        const logo = document.querySelector('.logo > .brand-logo');
        const reduceMotion = window.matchMedia('(prefers-reduced-motion: reduce)');
        if (!logo || reduceMotion.matches || logo.dataset.motionReady === 'true') return;

        logo.dataset.motionReady = 'true';
        const motions = [
            'logo-motion-hop', 'logo-motion-wiggle', 'logo-motion-twirl', 'logo-motion-pop'
        ];
        let previousMotion = -1;

        const scheduleNext = () => {
            const delay = 5000 + Math.floor(Math.random() * 6001);
            window.setTimeout(() => {
                if (!document.body.contains(logo)) return;
                if (document.body.classList.contains('dark-theme') || reduceMotion.matches) {
                    scheduleNext();
                    return;
                }

                let motion = Math.floor(Math.random() * motions.length);
                if (motions.length > 1 && motion === previousMotion) {
                    motion = (motion + 1 + Math.floor(Math.random() * (motions.length - 1))) % motions.length;
                }
                previousMotion = motion;
                const className = motions[motion];

                logo.classList.remove(...motions);
                void logo.offsetWidth;
                logo.classList.add(className);
                window.setTimeout(() => {
                    logo.classList.remove(className);
                    scheduleNext();
                }, 1250);
            }, delay);
        };

        scheduleNext();
};

/* Keep the existing emoji fallback for dark mode, but give light mode a
   dedicated, saturated SVG icon set that follows each menu function. The
   individual paths are cloned into each icon because this webview does not
   reliably render either external or in-document <use>/<symbol> references. */
GLaDOSConsole.prototype.initLightMenuIcons = function () {
        const groupIcons = {
            chat: 'chat', control: 'control', agent: 'agent', team: 'team', settings: 'settings', help: 'help'
        };
        const pageIcons = {
            chat: 'chat', channels: 'channels', sessions: 'sessions', cron: 'cron',
            'evolution-review': 'evolution', workspace: 'workspace', plugins: 'plugins',
            skills: 'skills', 'skill-marketplace': 'marketplace', mcp: 'mcp', agents: 'agents',
            teams: 'team', models: 'models', 'model-management': 'model-management',
            environments: 'environments', 'token-usage': 'token-usage', update: 'update', feedback: 'feedback', guide: 'guide'
        };
        const iconShapes = {
            chat: '<path d="M4 5.5A3.5 3.5 0 0 1 7.5 2h9A3.5 3.5 0 0 1 20 5.5v5A3.5 3.5 0 0 1 16.5 14H11l-4.5 4v-4.7A3.5 3.5 0 0 1 4 10.5z" fill="#7c3aed"/><path d="M8 7.5h8M8 10.5h5" stroke="#fff" stroke-width="1.5" stroke-linecap="round"/>',
            control: '<circle cx="12" cy="12" r="5.5" fill="#10b981"/><path d="M12 3v4m0 10v4M3 12h4m10 0h4" stroke="#7c3aed" stroke-width="2.4" stroke-linecap="round"/><circle cx="12" cy="12" r="1.5" fill="#fff"/>',
            agent: '<rect x="4.5" y="7.5" width="15" height="12" rx="3.5" fill="#06b6d4"/><path d="M12 7.5V4m-2 0h4" stroke="#f97316" stroke-width="1.6" stroke-linecap="round"/><circle cx="9" cy="13" r="1.2" fill="#fff"/><circle cx="15" cy="13" r="1.2" fill="#fff"/>',
            team: '<circle cx="9" cy="9" r="3.2" fill="#fb7185"/><circle cx="16.5" cy="10" r="2.5" fill="#7c3aed"/><path d="M3.5 19c.5-3 2.3-4.5 5.5-4.5s5 1.5 5.5 4.5M14 15c3.5-.8 5.8.7 6.5 4" fill="none" stroke="#06b6d4" stroke-width="2" stroke-linecap="round"/>',
            settings: '<path d="m9.8 3.5.7-1h3l.7 1 .2 1.5 1.4.8 1.4-.5 1.5 1.5-.5 1.4.8 1.4 1.5.2v3l-1.5.7-.8 1.4.5 1.4-1.5 1.5-1.4-.5-1.4.8-.2 1.5h-3l-.7-1.5-1.4-.8-1.4.5-1.5-1.5.5-1.4-.8-1.4-1.5-.7v-3l1.5-.2.8-1.4-.5-1.4L6.5 5.3l1.4.5 1.4-.8z" fill="#7c3aed"/><circle cx="12" cy="11.5" r="3" fill="none" stroke="#fff" stroke-width="1.4"/>',
            help: '<defs><linearGradient id="help-icon-gradient" x1="4" y1="4" x2="20" y2="20" gradientUnits="userSpaceOnUse"><stop stop-color="#8f7be8"/><stop offset=".56" stop-color="#778ee3"/><stop offset="1" stop-color="#64b6d4"/></linearGradient><filter id="help-icon-blur" x="-45%" y="-45%" width="190%" height="190%"><feGaussianBlur stdDeviation="1.25"/></filter></defs><circle cx="12" cy="12" r="8.6" fill="url(#help-icon-gradient)" opacity=".24" filter="url(#help-icon-blur)"/><path d="M12 3.8a8.2 8.2 0 1 0 0 16.4 8.2 8.2 0 0 0 0-16.4Z" fill="url(#help-icon-gradient)"/><path d="M9.55 9.2a2.5 2.5 0 0 1 4.82.94c0 1.72-1.83 2.03-2.25 3.3" fill="none" stroke="#fff" stroke-width="1.65" stroke-linecap="round"/><circle cx="12.1" cy="16.4" r="1.02" fill="#fff"/>',
            guide: '<defs><linearGradient id="guide-icon-gradient" x1="4" y1="4" x2="20" y2="20" gradientUnits="userSpaceOnUse"><stop stop-color="#54b8a7"/><stop offset=".52" stop-color="#649ed8"/><stop offset="1" stop-color="#8578dc"/></linearGradient><filter id="guide-icon-blur" x="-45%" y="-45%" width="190%" height="190%"><feGaussianBlur stdDeviation="1.15"/></filter></defs><path d="M4.1 6.2c3.05-1.72 5.5-1.2 7.9.55 2.4-1.75 4.85-2.27 7.9-.55v11.75c-3.05-1.72-5.5-1.2-7.9.55-2.4-1.75-4.85-2.27-7.9-.55Z" fill="url(#guide-icon-gradient)" opacity=".22" filter="url(#guide-icon-blur)"/><path d="M4.5 5.45c2.95-1.55 5.4-1.05 7.5.78 2.1-1.83 4.55-2.33 7.5-.78v11.8c-2.95-1.55-5.4-1.05-7.5.78-2.1-1.83-4.55-2.33-7.5-.78Z" fill="url(#guide-icon-gradient)"/><path d="M12 6.25v11.75M7.25 8.7h2.35M7.25 11.3h2.35M14.4 8.7h2.35M14.4 11.3h2.35" fill="none" stroke="#fff" stroke-width="1.2" stroke-linecap="round" opacity=".94"/>',
            channels: '<path d="M5 9a10 10 0 0 0 0 6M8 6a14 14 0 0 0 0 12M12 4v16" fill="none" stroke="#06b6d4" stroke-width="2" stroke-linecap="round"/><circle cx="12" cy="12" r="2.2" fill="#f97316"/>',
            sessions: '<circle cx="12" cy="8" r="3.2" fill="#fb7185"/><path d="M5.5 20c.7-4 2.8-6 6.5-6s5.8 2 6.5 6" fill="#7c3aed"/>',
            cron: '<circle cx="12" cy="12" r="8" fill="#10b981"/><path d="M12 7v5l3 2" fill="none" stroke="#fff" stroke-width="1.7" stroke-linecap="round"/><path d="M12 2v2M22 12h-2" stroke="#f97316" stroke-width="1.6" stroke-linecap="round"/>',
            evolution: '<path d="M7 3c7 2 7 16 0 18M17 3c-7 2-7 16 0 18M7 7h10M7 12h10M7 17h10" fill="none" stroke="#fb7185" stroke-width="1.8" stroke-linecap="round"/><circle cx="7" cy="3" r="1.2" fill="#7c3aed"/><circle cx="17" cy="21" r="1.2" fill="#06b6d4"/>',
            workspace: '<path d="M3.5 6.5h6l2 2H20.5v10a2 2 0 0 1-2 2h-13a2 2 0 0 1-2-2z" fill="#10b981"/><path d="M4 10h16" stroke="#fff" stroke-width="1.2"/>',
            plugins: '<path d="M9 3v5H6a3 3 0 0 0 0 6h3v7h5v-5h3a3 3 0 0 0 0-6h-3V3z" fill="#7c3aed"/>',
            skills: '<path d="M7 3h4v4h4V3h4v4h2v4h-4v4h4v4h-4v2h-4v-4H9v4H5v-4H3v-4h4V9H3V5h4z" fill="#fb7185"/>',
            marketplace: '<path d="M4 9h16l-1.5 11h-13z" fill="#f97316"/><path d="M6 9 8 4h8l2 5M9 13v2M15 13v2" fill="none" stroke="#fff" stroke-width="1.4" stroke-linecap="round"/>',
            mcp: '<circle cx="6" cy="12" r="3" fill="#7c3aed"/><circle cx="18" cy="6" r="3" fill="#fb7185"/><circle cx="18" cy="18" r="3" fill="#10b981"/><path d="m8.5 10.8 6.8-3.4M8.5 13.2l6.8 3.4" stroke="#06b6d4" stroke-width="1.6"/>',
            agents: '<rect x="4" y="7" width="16" height="12" rx="3" fill="#06b6d4"/><circle cx="9" cy="13" r="1.2" fill="#fff"/><circle cx="15" cy="13" r="1.2" fill="#fff"/><path d="M8 4h8M12 4v3M9 21v-2M15 21v-2" stroke="#f97316" stroke-width="1.5" stroke-linecap="round"/>',
            models: '<circle cx="8" cy="10" r="4" fill="#fb7185"/><path d="M11 13 20 22M15 17l2-2M17 19l2-2" stroke="#7c3aed" stroke-width="2" stroke-linecap="round"/>',
            'model-management': '<path d="M6 3h12v18H6z" fill="#10b981"/><path d="M9 8h6M9 12h6M9 16h4" stroke="#fff" stroke-width="1.5" stroke-linecap="round"/>',
            environments: '<circle cx="12" cy="12" r="8.5" fill="#10b981"/><path d="M3.8 12h16.4M12 3.5c2.6 2.3 3.7 5.1 3.7 8.5s-1.1 6.2-3.7 8.5c-2.6-2.3-3.7-5.1-3.7-8.5S9.4 5.8 12 3.5z" fill="none" stroke="#fff" stroke-width="1.1"/>',
            'token-usage': '<path d="M4 19V5M4 19h16" stroke="#7c3aed" stroke-width="1.5" stroke-linecap="round"/><path d="m7 16 3-4 3 2 5-7" fill="none" stroke="#fb7185" stroke-width="2.3" stroke-linecap="round" stroke-linejoin="round"/>',
            update: '<path d="M5 8a8 8 0 0 1 13-2l2 2M19 16a8 8 0 0 1-13 2l-2-2" fill="none" stroke="#7c3aed" stroke-width="2" stroke-linecap="round"/><path d="M20 4v4h-4M4 20v-4h4" fill="none" stroke="#f97316" stroke-width="1.7" stroke-linecap="round"/>',
            feedback: '<path d="M4 5.5A3.5 3.5 0 0 1 7.5 2h9A3.5 3.5 0 0 1 20 5.5v6a3.5 3.5 0 0 1-3.5 3.5H11l-4.5 4v-4.7A3.5 3.5 0 0 1 4 11.5z" fill="#fb7185"/><path d="M8 7.5h8M8 10.5h5" stroke="#fff" stroke-width="1.4" stroke-linecap="round"/>'
        };
        // Stable single-color assignments sampled from the light shell keep
        // adjacent icons distinct without changing colors on every refresh.
        const iconColors = {
            chat: '#9d7adb', control: '#748bc8', agent: '#9d7adb',
            team: '#d96b99', settings: '#748bc8', channels: '#748bc8',
            sessions: '#d96b99', cron: '#9d7adb', evolution: '#d96b99',
            workspace: '#748bc8', plugins: '#9d7adb', skills: '#d96b99',
            marketplace: '#d96b99', mcp: '#748bc8', agents: '#9d7adb',
            models: '#9d7adb', 'model-management': '#748bc8',
            environments: '#9d7adb', 'token-usage': '#d96b99',
            update: '#748bc8', feedback: '#d96b99', help: '#788ce2', guide: '#619bd6'
        };
        const createIcon = name => {
            const svg = document.createElementNS('http://www.w3.org/2000/svg', 'svg');
            svg.setAttribute('class', 'menu-icon-svg');
            svg.setAttribute('aria-hidden', 'true');
            svg.setAttribute('viewBox', '0 0 24 24');
            const color = iconColors[name] || iconColors.chat;
            const shape = (iconShapes[name] || iconShapes.chat)
                .replace(/(fill|stroke)="#(?:7c3aed|06b6d4|10b981|fb7185|f97316)"/g, `$1="${color}"`);
            svg.style.setProperty('--menu-icon-shadow', `${color}55`);
            svg.innerHTML = shape;
            return svg;
        };

        const addIcons = () => {
            document.querySelectorAll('.nav-group-header .nav-icon').forEach(icon => {
                const group = icon.closest('.nav-group')?.dataset.group;
                if (groupIcons[group] && !icon.querySelector('.menu-icon-svg')) {
                    icon.appendChild(createIcon(groupIcons[group]));
                }
            });
            document.querySelectorAll('.nav-item .nav-icon').forEach(icon => {
                const page = icon.closest('.nav-item')?.dataset.page;
                if (pageIcons[page] && !icon.querySelector('.menu-icon-svg')) {
                    icon.appendChild(createIcon(pageIcons[page]));
                }
            });
            document.body.classList.add('light-menu-icons-ready');
        };
        addIcons();
};

GLaDOSConsole.prototype.navigateTo = function (page, updateHash = true) {
        if (this.currentPage === 'chat' && page !== 'chat' && this.stopSecurityApprovalPolling) {
            this.stopSecurityApprovalPolling();
        }
        // Update nav
        document.querySelectorAll('.nav-item').forEach(item => {
            item.classList.toggle('active', item.dataset.page === page);
        });
        const activeNavItem = Array.from(document.querySelectorAll('.nav-item'))
            .find((item) => item.dataset.page === page);
        activeNavItem?.closest('.nav-group')?.classList.remove('collapsed');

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
            feedback: '问题反馈',
            guide: '用户手册'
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

        if (updateHash) {
            window.location.hash = page;
        }

        this.currentPage = page;
};

GLaDOSConsole.prototype.loadInitialPage = function () {
        const page = window.location.hash.slice(1) || 'chat';
        this.navigateTo(page, false);
        if (typeof this.loadEvolutionReviewBadge === 'function') {
            this.loadEvolutionReviewBadge();
        }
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
            case 'guide': this.loadGuidePage(); break;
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

GLaDOSConsole.prototype.showModal = function (title, content, onConfirm, confirmText = '保存', cancelText = '取消') {
        document.getElementById('modalTitle').textContent = title;
        const modalBody = document.getElementById('modalBody');
        const modalConfirm = document.getElementById('modalConfirm');
        const modalCancel = document.getElementById('modalCancel');
        modalBody.className = 'modal-body';
        modalBody.innerHTML = content;
        modalConfirm.className = 'btn btn-primary';
        modalCancel.className = 'btn btn-secondary';
        modalConfirm.textContent = confirmText;
        modalCancel.textContent = cancelText;
        modalConfirm.style.display = onConfirm ? 'block' : 'none';
        modalCancel.style.display = 'block';
        // 每次打开通用弹窗都重新绑定取消按钮，避免初始化时的绑定被其他
        // 对话框（如 confirm/prompt）清理或覆盖后，业务弹窗无法关闭。
        modalCancel.onclick = () => this.hideModal();
        document.getElementById('modalConfirm').onclick = async () => {
            if (onConfirm) {
                // onConfirm 返回 false 时保持弹窗不关闭（用于校验失败等场景）
                const result = await onConfirm();
                if (result !== false) this.hideModal();
            } else {
                this.hideModal();
            }
        };
        this.presentModal();
};

GLaDOSConsole.prototype.presentModal = function () {
        const modal = document.getElementById('modal');
        if (!modal) return;

        clearTimeout(this._modalCloseTimer);
        modal.classList.remove('is-closing');
        modal.classList.add('active');
};

GLaDOSConsole.prototype.hideModal = function () {
        const modal = document.getElementById('modal');
        if (!modal || !modal.classList.contains('active')) return;

        // Closing through X, backdrop click, or Escape must also settle a
        // pending confirm/prompt instead of leaving its Promise unresolved.
        if (this._activeDialog) {
            const activeDialog = this._activeDialog;
            this._activeDialog = null;
            activeDialog.cleanup();
            activeDialog.resolve(activeDialog.cancelValue);
        }
        // 关闭时还原大弹窗类（团队资源管理器使用）
        this._modalBlockOutsideClose = false;

        const finishClose = () => {
            modal.classList.remove('active', 'is-closing');
            var mc = modal.querySelector('.modal-content');
            if (mc) mc.classList.remove('modal-lg');
        };

        const shouldAnimate = !document.body.classList.contains('dark-theme') &&
            !window.matchMedia('(prefers-reduced-motion: reduce)').matches;
        if (!shouldAnimate) {
            finishClose();
            return;
        }

        modal.classList.add('is-closing');
        this._modalCloseTimer = setTimeout(finishClose, 190);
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
        // 追加 " → &quot;：innerHTML 序列化不转义双引号，若输出被放进引号包裹的
        // HTML 属性值（value/title/data-*/onclick 等），属性会在第一个 " 处截断，
        // 导致参数丢失或属性损坏。&quot; 在文本与属性上下文中渲染效果与 " 一致。
        return div.innerHTML.replace(/"/g, '&quot;');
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

    let closed = false;
    function close(result) {
        if (closed) return;
        closed = true;
        document.removeEventListener('keydown', onEsc);

        const shouldAnimate = !document.body.classList.contains('dark-theme') &&
            !window.matchMedia('(prefers-reduced-motion: reduce)').matches;
        if (shouldAnimate) {
            overlay.classList.add('is-closing');
            setTimeout(() => overlay.remove(), 190);
        } else {
            overlay.remove();
        }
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
/**
 * 将 AI 回复中的 file:/// 本地路径转为可访问的 HTTP 路径。
 *
 * 安全说明（P0-SEC-01 整改）：/api/files 已收紧为仅服务 workspace/uploads 下的媒体文件，
 * 不再接受任意绝对路径。因此 file:/// 绝对本地路径不再映射到 /api/files，
 * 避免暴露服务端任意文件；仅保留 uploads/ 相对路径（如 file:///…uploads/x.png 的尾部）的映射。
 */
/** 将 uploads 下的新旧路径统一转换为安全的相对文件 URL。 */
GLaDOSConsole.prototype.getFileUrl = function (filePath) {
    if (!filePath) return '';
    const value = String(filePath);
    if (value.startsWith('data:') || value.startsWith('blob:')) return value;
    const normalized = value.replace(/\\/g, '/');
    const marker = normalized.toLowerCase().lastIndexOf('/uploads/');
    const relative = marker >= 0 ? normalized.substring(marker + 1) : normalized.replace(/^\/+/, '');
    if (!/^uploads\//i.test(relative)) return '';
    return '/api/files/' + relative.split('/').map(encodeURIComponent).join('/');
};

GLaDOSConsole.prototype.rewriteLocalUrls = function (text) {
    if (!text) return text;
    // 仅将指向 uploads 目录的相对路径映射到 /api/files（安全文件服务白名单内）
    return text.replace(/file:\/\/\/(?:(?:\.\.\/)*)?(uploads\/[^\s)"'<>]+)/g, '/api/files/$1');
};

/** 标记渲染后将 /api/files/ 图片 markdown 语法转为可点击放大的 <img> 标签 */
GLaDOSConsole.prototype.renderFileImages = function (html) {
    if (!html) return html;
    return html.replace(/!\[([^\]]*)\]\(\/api\/files\/([^)]+)\)/g, (match, alt, path) => {
        const safePath = String(path).split('/').map(encodeURIComponent).join('/');
        const fileUrl = '/api/files/' + safePath;
        return '<img src="' + fileUrl + '" alt="' + this.escapeHtml(alt) + '" class="inline-file-image" '
            + this.actionAttributes('showImageOverlay', [fileUrl]) + ' '
            + 'style="max-width:100%;border-radius:8px;margin:8px 0;cursor:pointer;">';
    });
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

GLaDOSConsole.prototype.prepareModalDialog = function (title, type = 'info') {
        const modal = document.getElementById('modal');
        const modalTitle = document.getElementById('modalTitle');
        const modalBody = document.getElementById('modalBody');
        const modalConfirm = document.getElementById('modalConfirm');
        const modalCancel = document.getElementById('modalCancel');
        if (!modal || !modalTitle || !modalBody || !modalConfirm || !modalCancel) return false;

        const safeType = ['info', 'success', 'warning', 'error'].includes(type) ? type : 'info';
        modalTitle.textContent = title;
        modalBody.className = `modal-body app-dialog-body app-dialog-${safeType}`;
        modal.dataset.dialogType = safeType;
        modalConfirm.className = `btn ${safeType === 'warning' || safeType === 'error' ? 'btn-danger' : 'btn-primary'}`;
        modalCancel.className = 'btn btn-secondary';
        modalConfirm.onclick = null;
        modalCancel.onclick = null;
        return true;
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
        if (!modal) return false;

        this.prepareModalDialog(title, 'warning');
        modalBody.innerHTML = `
            <div class="app-dialog-message app-dialog-warning">
                <span class="app-dialog-icon" aria-hidden="true">!</span>
                <p>${this.escapeHtml(message)}</p>
            </div>`;
        modalConfirm.textContent = confirmText;
        modalCancel.textContent = cancelText;
        modalConfirm.style.display = 'block';
        modalCancel.style.display = 'block';

        return new Promise((resolve) => {
            let settled = false;
            const finish = (value) => {
                if (settled) return;
                settled = true;
                if (this._activeDialog) this._activeDialog = null;
                cleanup();
                resolve(value);
                this.hideModal();
            };
            const onKeydown = (event) => {
                if (event.key === 'Escape') finish(false);
            };
            const cleanup = () => {
                modalConfirm.onclick = null;
                modalCancel.onclick = null;
                document.removeEventListener('keydown', onKeydown);
            };
            this._activeDialog = { resolve, cleanup, cancelValue: false };
            modalConfirm.onclick = () => finish(true);
            modalCancel.onclick = () => finish(false);
            document.addEventListener('keydown', onKeydown);
            this.presentModal();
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

        if (!modal) return;
        const safeType = ['info', 'success', 'warning', 'error'].includes(type) ? type : 'info';
        this.prepareModalDialog(title, safeType);
        // 信息弹窗只有一个明确的关闭按钮，避免出现“取消”语义。
        modalConfirm.style.display = 'none';
        modalCancel.style.display = 'block';
        modalCancel.textContent = okText;

        // 根据类型设置图标
        let icon = 'ℹ';
        switch (safeType) {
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

        modalBody.innerHTML = `
            <div class="app-dialog-message app-dialog-${safeType}">
                <span class="app-dialog-icon" aria-hidden="true">${icon}</span>
                <p>${this.escapeHtml(message)}</p>
            </div>
        `;

        // 绑定确定按钮事件
        modalCancel.onclick = () => {
            this.hideModal();
            modalCancel.onclick = null;
        };

        // 显示模态框
        this.presentModal();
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

        if (!modal) return null;
        this.prepareModalDialog(title, 'info');

        // 创建输入框
        const inputId = 'customPromptInput_' + Date.now();
        modalBody.innerHTML = `
            <p>${this.escapeHtml(message)}</p>
            <div class="form-group">
                <input type="text" id="${inputId}" class="form-control" value="${this.escapeHtml(defaultValue)}" placeholder="请输入内容" autofocus>
            </div>
        `;

        modalConfirm.style.display = 'block';
        modalCancel.style.display = 'block';
        modalConfirm.textContent = confirmText;
        modalCancel.textContent = cancelText;

        const inputElement = document.getElementById(inputId);
        return new Promise((resolve) => {
            let settled = false;
            const handleConfirm = () => {
                if (settled) return;
                settled = true;
                this._activeDialog = null;
                cleanup();
                resolve(inputElement.value);
                this.hideModal();
            };

            const handleCancel = () => {
                if (settled) return;
                settled = true;
                this._activeDialog = null;
                cleanup();
                resolve(null);
                this.hideModal();
            };

            modalConfirm.onclick = handleConfirm;
            modalCancel.onclick = handleCancel;

            const handleKeyPress = (e) => {
                if (e.key === 'Enter') {
                    handleConfirm();
                } else if (e.key === 'Escape') {
                    handleCancel();
                }
            };

            inputElement.addEventListener('keypress', handleKeyPress);

            const cleanup = () => {
                inputElement.removeEventListener('keypress', handleKeyPress);
                modalConfirm.onclick = null;
                modalCancel.onclick = null;
            };
            this._activeDialog = { resolve, cleanup, cancelValue: null };
            this.presentModal();
            setTimeout(() => inputElement.focus(), 100);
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
        this.presentModal();
};
