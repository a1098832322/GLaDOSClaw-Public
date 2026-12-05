// GLaDOS Web Console - Foundation Module

// 前后端附件白名单的前端镜像：具体 MIME 仍由后端最终校验。
GLaDOSConsole.prototype.isSupportedAttachment = function (fileOrName) {
    const name = typeof fileOrName === 'string' ? fileOrName : (fileOrName && fileOrName.name) || '';
    const ext = name.toLowerCase().split('.').pop();
    const allowed = ['jpg', 'jpeg', 'png', 'gif', 'webp',
        'txt', 'md', 'markdown', 'json', 'pdf', 'doc', 'docx', 'xls', 'xlsx', 'ppt', 'pptx',
        'mp4', 'm4v', 'webm', 'mov', 'avi', 'mkv', 'mpeg', 'mpg', '3gp',
        'mp3', 'm4a', 'aac', 'wav', 'ogg', 'oga', 'opus', 'flac'];
    if (allowed.includes(ext)) return true;
    const type = typeof fileOrName === 'string' ? '' : ((fileOrName && fileOrName.type) || '');
    return ['image/jpeg', 'image/png', 'image/gif', 'image/webp',
        'text/markdown', 'text/x-markdown'].includes(type);
};

    /**
     * 显示 Toast 通知
     * @param {string} message - 消息内容
     * @param {string} type - 类型：success, error, warning, info
     * @param {number} duration - 显示时长（毫秒），默认3000ms
     * @param {object} options - 可选：actionLabel + onAction 挂一个可点击的后续动作入口
     *   （例如"请先配置提供商"直接给出"前往提供商配置"），避免用户看到警告后无从下手，
     *   也避免把"没有反应"误当成按钮坏了。
     */
GLaDOSConsole.prototype.showToast = function (message, type = 'info', duration = 3000, options = {}) {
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
            ${options.actionLabel ? `<button class="toast-action" type="button">${this.escapeHtml(options.actionLabel)}</button>` : ''}
            <button class="toast-close" type="button" aria-label="Close notification">&times;</button>
        `;

        container.appendChild(toast);

        const dismissToast = () => {
            if (toast._isDismissing) return;
            toast._isDismissing = true;

            const shouldAnimate = !document.body.classList.contains('dark-theme') &&
                !document.body.classList.contains('low-power') &&
                !window.matchMedia('(prefers-reduced-motion: reduce)').matches;
            if (!shouldAnimate) {
                toast.remove();
                return;
            }

            toast.classList.add('toast-hide');
            setTimeout(() => toast.remove(), 190);
        };

        toast.querySelector('.toast-close').addEventListener('click', dismissToast);
        const actionButton = toast.querySelector('.toast-action');
        if (actionButton && typeof options.onAction === 'function') {
            actionButton.addEventListener('click', () => {
                dismissToast();
                options.onAction();
            });
        }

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
    el.setAttribute('aria-invalid', 'true');
    const err = document.createElement('div');
    err.className = 'input-error-msg';
    err.id = `${el.id || 'input'}-error`;
    err.textContent = message;
    el.insertAdjacentElement('afterend', err);
    const describedBy = (el.getAttribute('aria-describedby') || '').split(/\s+/).filter(Boolean);
    if (!describedBy.includes(err.id)) describedBy.push(err.id);
    el.setAttribute('aria-describedby', describedBy.join(' '));
};

/**
 * 清除输入框的错误提示和高亮。
 */
GLaDOSConsole.prototype.clearInputError = function (el) {
    if (!el) return;
    el.classList.remove('input-invalid');
    el.removeAttribute('aria-invalid');
    const next = el.nextElementSibling;
    if (next && next.classList && next.classList.contains('input-error-msg')) {
        const errorId = next.id;
        next.remove();
        const describedBy = (el.getAttribute('aria-describedby') || '').split(/\s+/)
            .filter((id) => id && id !== errorId);
        if (describedBy.length) el.setAttribute('aria-describedby', describedBy.join(' '));
        else el.removeAttribute('aria-describedby');
    }
};

/**
 * Render a consistent, recoverable state for list and dashboard regions.
 * HTTP failures remain distinct from an empty successful response.
 */
GLaDOSConsole.prototype.renderDataState = function (target, state, options = {}) {
    if (!target) return;
    // 非“有数据的终态”时清除标记，避免下一次刷新失败把空态标注成“上次数据”。
    if (target.dataset && state !== 'stale') delete target.dataset.dataLoaded;
    const states = {
        loading: { title: '正在加载', detail: options.detail || '正在读取最新数据。' },
        empty: { title: options.emptyTitle || '暂无数据', detail: options.emptyDetail || '当前还没有可显示的内容。' },
        filtered: { title: '没有符合条件的记录', detail: options.filteredDetail || '请调整筛选条件后再试。' },
        unauthorized: { title: '登录已失效', detail: '请重新登录后再继续。' },
        forbidden: { title: '暂无访问权限', detail: '当前账号没有查看这部分内容的权限。' },
        stale: { title: '刷新失败，当前为上次数据', detail: options.detail || '无法读取最新数据，显示内容可能已过期。' },
        error: { title: options.errorTitle || '加载失败', detail: options.detail || '暂时无法读取数据，请稍后重试。' }
    };
    const copy = states[state] || states.error;
    const retry = typeof options.onRetry === 'function'
        ? '<button class="btn btn-secondary data-state-retry" type="button">重试</button>' : '';
    // 筛选空态必须提供“清除筛选”，否则用户只能手动逐项还原条件。
    const clearFilter = state === 'filtered' && typeof options.onClearFilter === 'function'
        ? '<button class="btn btn-secondary data-state-clear-filter" type="button">清除筛选</button>' : '';
    // 初始空态给出创建入口，避免只有说明没有下一步。
    const action = options.actionLabel
        ? `<button class="btn btn-primary data-state-action" type="button">${this.escapeHtml(options.actionLabel)}</button>` : '';
    target.innerHTML = `<div class="data-state data-state-${this.escapeHtml(state)}" role="${state === 'error' || state === 'unauthorized' || state === 'forbidden' || state === 'stale' ? 'alert' : 'status'}" aria-live="polite">
        <strong>${this.escapeHtml(copy.title)}</strong>
        <p>${this.escapeHtml(copy.detail)}</p>
        ${retry}
        ${clearFilter}
        ${action}
    </div>`;
    this.bindDataStateControls(target, options);
};

/**
 * 给状态块内的按钮挂上回调。
 *
 * <p>必须单独抽出来：`renderTableState` 是先在游离的 wrapper 上渲染、再把
 * `wrapper.innerHTML` 拷进 `tbody` 的，而 `onclick` 是 DOM 属性、不会被
 * `innerHTML` 序列化。若绑定只做在 wrapper 上，拷贝进表格后按钮就是死的——
 * “生图模型空状态的添加按钮点了没反应”正是这个原因（真实缺陷）。</p>
 */
GLaDOSConsole.prototype.bindDataStateControls = function (target, options = {}) {
    if (!target) return;
    const retryButton = target.querySelector('.data-state-retry');
    if (retryButton) retryButton.onclick = options.onRetry;
    const clearButton = target.querySelector('.data-state-clear-filter');
    if (clearButton) clearButton.onclick = options.onClearFilter;
    const actionButton = target.querySelector('.data-state-action');
    if (actionButton) actionButton.onclick = options.onAction;
};

/**
 * 刷新失败但已有上一次数据时，保留列表并就地标注，不把旧数据冒充成最新。
 * 表格主体（tbody）用额外一行承载提示，其余容器直接前置提示块。
 */
GLaDOSConsole.prototype.renderStaleNotice = function (target, options = {}) {
    if (!target) return;
    this.clearStaleNotice(target);
    const detail = options.detail || '无法读取最新数据，显示内容可能已过期。';
    const canRetry = typeof options.onRetry === 'function';
    const isTableBody = String(target.tagName || '').toUpperCase() === 'TBODY';
    let node;
    if (isTableBody) {
        const row = document.createElement('tr');
        row.className = 'stale-notice-row';
        const cell = document.createElement('td');
        cell.colSpan = Number(options.colspan) || 1;
        node = cell;
        row.appendChild(cell);
        target.insertBefore(row, target.firstChild);
    } else {
        node = document.createElement('div');
        node.className = 'data-state data-state-stale stale-notice';
        node.setAttribute('role', 'alert');
        target.insertBefore(node, target.firstChild);
    }
    node.classList.add('stale-notice');
    node.innerHTML = `<strong>刷新失败，当前为上次数据</strong><p>${this.escapeHtml(detail)}</p>`;
    if (canRetry) {
        const retry = document.createElement('button');
        retry.type = 'button';
        retry.className = 'btn btn-secondary data-state-retry';
        retry.textContent = '重试';
        retry.onclick = options.onRetry;
        node.appendChild(retry);
    }
};

GLaDOSConsole.prototype.clearStaleNotice = function (target) {
    if (!target) return;
    target.querySelectorAll(':scope > .stale-notice-row').forEach(node => node.remove());
    target.querySelectorAll(':scope > .stale-notice').forEach(node => node.remove());
};

/** 首次加载才显示整块“正在加载”，刷新时保留已有列表，避免闪空。 */
GLaDOSConsole.prototype.renderListLoading = function (target, options = {}) {
    if (!target) return;
    if (target.dataset && target.dataset.dataLoaded === 'true') return;
    this.renderDataState(target, 'loading', options);
};

/** 记录该区域已经渲染过真实数据，后续刷新失败时才有“上次数据”可保留。 */
GLaDOSConsole.prototype.markListDataLoaded = function (target) {
    if (!target || !target.dataset) return;
    target.dataset.dataLoaded = 'true';
    this.clearStaleNotice(target);
};

/**
 * 列表加载失败的统一出口：有上次数据就保留并标注，否则才整块替换成错误态。
 */
GLaDOSConsole.prototype.handleListLoadFailure = function (target, state, options = {}) {
    if (!target) return;
    if (target.dataset && target.dataset.dataLoaded === 'true') {
        this.renderStaleNotice(target, { detail: options.detail, onRetry: options.onRetry, colspan: options.colspan });
        return;
    }
    if (String(target.tagName || '').toUpperCase() === 'TBODY') {
        this.renderTableState(target, state, options.colspan, options);
        return;
    }
    this.renderDataState(target, state, options);
};

/**
 * 本机时区标签，例如 Asia/Shanghai（UTC+08:00）。
 * 放在 foundation 而不是页面模块：定时任务页与 Token 用量页都要用，
 * 而页面模块是按需加载的，跨页复用会漏加载。
 */
GLaDOSConsole.prototype.getLocalTimezoneLabel = function (date) {
    const sample = date instanceof Date && !Number.isNaN(date.getTime()) ? date : new Date();
    const offsetMinutes = -sample.getTimezoneOffset();
    const sign = offsetMinutes >= 0 ? '+' : '-';
    const abs = Math.abs(offsetMinutes);
    const hours = String(Math.floor(abs / 60)).padStart(2, '0');
    const minutes = String(abs % 60).padStart(2, '0');
    let name = '';
    try {
        name = Intl.DateTimeFormat().resolvedOptions().timeZone || '';
    } catch (_) { /* 旧浏览器没有 timeZone 时只用偏移量 */ }
    return name ? `${name}（UTC${sign}${hours}:${minutes}）` : `UTC${sign}${hours}:${minutes}`;
};

/**
 * 为容器内所有 [data-copy-value] 控件绑定复制行为。
 * 值放在属性里而不是 textContent，避免复制到被省略号截断后的可见文本。
 */
GLaDOSConsole.prototype.bindCopyButtons = function (root) {
    if (!root) return;
    root.querySelectorAll('[data-copy-value]').forEach(button => {
        if (button.dataset.copyBound === 'true') return;
        button.dataset.copyBound = 'true';
        button.addEventListener('click', () => {
            this.copyText(button.getAttribute('data-copy-value'), button.getAttribute('data-copy-label'));
        });
    });
};

/** 复制完整值到剪贴板；失败时给出可手动复制的提示，不静默失败。 */
GLaDOSConsole.prototype.copyText = async function (text, label) {
    const value = String(text == null ? '' : text);
    if (!value) {
        this.showToast('没有可复制的内容', 'warning');
        return false;
    }
    try {
        if (navigator.clipboard && window.isSecureContext) {
            await navigator.clipboard.writeText(value);
        } else {
            const helper = document.createElement('textarea');
            helper.value = value;
            helper.setAttribute('readonly', '');
            helper.style.position = 'fixed';
            helper.style.opacity = '0';
            document.body.appendChild(helper);
            helper.select();
            document.execCommand('copy');
            helper.remove();
        }
        this.showToast((label || '内容') + '已复制', 'success');
        return true;
    } catch (error) {
        GLaDOSLogger.warn('Copy to clipboard failed:', error.message);
        this.showToast('复制失败，请手动选择内容复制', 'warning');
        return false;
    }
};

GLaDOSConsole.prototype.renderTableState = function (tbody, state, colspan, options = {}) {
    if (!tbody) return;
    if (tbody.dataset && state !== 'stale') delete tbody.dataset.dataLoaded;
    const wrapper = document.createElement('div');
    this.renderDataState(wrapper, state, options);
    tbody.innerHTML = `<tr><td colspan="${Number(colspan) || 1}">${wrapper.innerHTML}</td></tr>`;
    // innerHTML 拷贝不会带上 onclick（DOM 属性不参与序列化），必须拷完再绑一次，
    // 否则表格里的空态/错误态按钮点了没反应。
    this.bindDataStateControls(tbody, options);
};

GLaDOSConsole.prototype.getHttpState = function (response) {
    if (response && response.status === 401) return 'unauthorized';
    if (response && response.status === 403) return 'forbidden';
    return 'error';
};

/**
 * 带超时的 fetch：请求迟迟不结束（慢网、后端挂起）时以可重试的错误结束，
 * 避免加载遮罩永久停留在已加载内容之上。只用于列表/市场这类可以重试的请求。
 */
GLaDOSConsole.prototype.fetchWithTimeout = function (url, options = {}, timeoutMs = 20000) {
    const controller = new AbortController();
    const timer = setTimeout(() => controller.abort(), timeoutMs);
    const clearTimer = () => clearTimeout(timer);
    return fetch(url, Object.assign({}, options, { signal: controller.signal }))
        .then(response => { clearTimer(); return response; })
        .catch(error => {
            clearTimer();
            if (error && error.name === 'AbortError') {
                throw new Error(`请求超时（超过 ${Math.round(timeoutMs / 1000)} 秒未响应）`);
            }
            throw error;
        });
};

GLaDOSConsole.prototype.getResponseErrorMessage = async function (response, fallback) {
    try {
        const data = await response.json();
        return data.error || data.message || fallback;
    } catch (_) {
        return fallback;
    }
};

/**
 * 读取后端错误文案（只认 {@code error} 字段）。
 *
 * <p>放在常驻模块里，而不是某个页面模块：页面模块是按需加载的，
 * 一旦别的页面也调用它，切页顺序不同就会出现“方法不存在”。
 * 此前它在 app-channels.js，环境配置页的 BOT 通道安全面板只能写一份
 * 本地回退来兜底，两份解析逻辑长期并存。</p>
 */
GLaDOSConsole.prototype.readApiError = async function (response, fallback) {
    try {
        const data = await response.json();
        return data.error || fallback;
    } catch (_) { return fallback; }
};

/**
 * 按 key 串行化的页面请求（ARC-02）。
 *
 * <p>同一个 key 上只保留最新一次请求：发起新请求时取消上一个，旧响应返回后
 * 因为序号已过期而被丢弃，因此慢响应无法覆盖新数据。取消与过期都返回
 * {@code null}，调用方用 {@code if (!result) return;} 提前退出，既不更新 DOM
 * 也不弹错误提示——用户切换页面或连续点击时，旧请求失败不是需要用户处理的错误。</p>
 *
 * <p>内部仍走 {@link GLaDOSConsole#authFetch}，因此 CSRF、401 与超时语义不变。</p>
 *
 * @param {string} key 请求归属键，通常为 `页面:资源`，例如 `workspace:file`
 * @param {string} url 请求地址
 * @param {object} options authFetch 选项，另支持 timeoutMs
 * @returns {Promise<Response|null>} 最新请求的响应；被取消或已过期时返回 null
 */
GLaDOSConsole.prototype.guardedRequest = async function (key, url, options = {}) {
    if (!this._requestGuards) this._requestGuards = new Map();
    const previous = this._requestGuards.get(key);
    if (previous && previous.controller) {
        // 主动取消旧请求：它的结果已经没有人要了。
        previous.controller.abort();
    }
    const controller = new AbortController();
    const seq = (previous ? previous.seq : 0) + 1;
    this._requestGuards.set(key, { controller, seq });
    try {
        const response = await this.authFetch(url, { ...options, signal: controller.signal });
        const current = this._requestGuards.get(key);
        if (!current || current.seq !== seq) return null;
        return response;
    } catch (error) {
        if (GLaDOSConsole.isCancellation(error)) return null;
        const current = this._requestGuards.get(key);
        if (!current || current.seq !== seq) return null;
        throw error;
    }
};

/** 取消某个 key 上的在途请求（离开页面时调用），并释放该 key。 */
GLaDOSConsole.prototype.cancelGuardedRequest = function (key) {
    if (!this._requestGuards) return;
    const entry = this._requestGuards.get(key);
    if (entry && entry.controller) entry.controller.abort();
    this._requestGuards.delete(key);
};

/** 取消一组 key 上的在途请求，key 可用 `prefix*` 通配。 */
GLaDOSConsole.prototype.cancelGuardedRequests = function (keys) {
    if (!this._requestGuards) return;
    for (const pattern of keys) {
        if (pattern.endsWith('*')) {
            const prefix = pattern.slice(0, -1);
            for (const key of Array.from(this._requestGuards.keys())) {
                if (key.startsWith(prefix)) this.cancelGuardedRequest(key);
            }
        } else {
            this.cancelGuardedRequest(pattern);
        }
    }
};

/**
 * 页面 → 页面级资源表（V-07）。
 *
 * <p>一份表驱动三件事：离页取消在途请求（keys）、离页停轮询（stops）、
 * 登出时全停（stopAllPollers）。把两者放在一起是因为它们必须同时成立——
 * 只停轮询不取消请求，迟到的响应仍会写进已离开的页面；只取消请求不停轮询，
 * 定时器下一拍又会发起新请求。</p>
 *
 * <p>只列"随页面存在、页面一离开就应停止"的轮询。全局角标、在线状态、
 * 协同执行计时器跨页有效，单独在登出清理里停，不放进这张表。</p>
 */
GLaDOSConsole.prototype.pageLifecycle = function () {
    return {
        chat: {
            keys: ['chat:*'],
            stops: ['stopSecurityApprovalPolling', 'stopUserQuestionPolling',
                'stopBotHistoryRefresh', 'stopTurnStatusRefresh']
        },
        channels: { keys: ['channels:*'] },
        sessions: { keys: ['sessions:*'] },
        cron: { keys: ['cron:*'] },
        workspace: { keys: ['workspace:*'] },
        skills: { keys: ['skills:*'] },
        'skill-marketplace': { keys: ['marketplace:*'] },
        mcp: { keys: ['mcp:*'] },
        collaboration: { keys: ['collaboration:*'] },
        agents: { keys: ['agents:*'] },
        teams: {
            keys: ['teams:*'],
            stops: ['stopTeamChatPolling', 'stopTeamTurnStatusRefresh', 'stopTeamTaskBoardPolling', 'stopSecurityApprovalPolling']
        },
        'team-deployment': { keys: ['team-deployment:*'] },
        'evolution-review': { keys: ['evolution:*'] },
        feedback: { keys: ['feedback:*'] },
        models: { keys: ['models:*'] },
        'model-management': { keys: ['model-management:*'] },
        'token-usage': { keys: ['token-usage:*'] },
        'security-audit': { keys: ['security-audit:*'] },
        'web-tools': { keys: ['web-tools:*'] },
        dreams: { keys: ['dreams:*'] },
        environments: { keys: ['environments:*'] },
        update: { keys: ['update:*'], stops: ['stopUpdateProgress'] },
        plugins: { keys: ['plugins:*'] },
        // 知识库页用了 kb:* 前缀（app-knowledge-base.js 未在 pageLifecycle 登记）
        'knowledge-base': { keys: ['kb:*'] }
    };
};

/** 页面所属的请求 key 前缀。离开页面时按这里的前缀取消在途请求。 */
GLaDOSConsole.prototype.pageRequestKeys = function (page) {
    const entry = this.pageLifecycle()[page];
    return entry ? entry.keys : [];
};

/** 页面独有的轮询定时器停止方法名。 */
GLaDOSConsole.prototype.pagePollerStops = function (page) {
    const entry = this.pageLifecycle()[page];
    if (!entry || !entry.stops) return [];
    return entry.stops.filter(name => typeof this[name] === 'function');
};

/**
 * 离开页面时的统一收尾：取消该页在途请求 + 停掉该页轮询。
 *
 * @param {string} page 即将离开的页面
 */
GLaDOSConsole.prototype.teardownPage = function (page) {
    if (!page) return;
    this.pagePollerStops(page).forEach(name => this[name]());
    this.cancelGuardedRequests(this.pageRequestKeys(page));
};

/**
 * 停掉所有已知轮询（V-03 登出清理用）。
 *
 * <p>页面级轮询从 pageLifecycle 汇总，跨页常驻的在这里补齐。
 * 不调用它就直接登出，会让未登录的页面对着受保护端点继续轮询。</p>
 */
GLaDOSConsole.prototype.stopAllPollers = function () {
    const stops = new Set();
    const lifecycle = this.pageLifecycle();
    Object.keys(lifecycle).forEach(page => {
        this.pagePollerStops(page).forEach(name => stops.add(name));
    });
    // 跨页常驻：在线状态、角标、协同执行计时、团队回合状态、问询倒计时。
    ['stopPresence', 'stopEvolutionReviewBadgeRefresh', '_stopCollabTimer',
        'stopTeamTurnStatusRefresh', 'stopTeamChatPolling', 'stopTeamTaskBoardPolling',
        'stopUpdateProgress', 'clearUserQuestionCountdown'].forEach(name => {
        if (typeof this[name] === 'function') stops.add(name);
    });
    stops.forEach(name => {
        try { this[name](); } catch (error) {
            GLaDOSLogger.warn(`Failed to stop poller ${name}:`, error && error.message);
        }
    });
};

/** 取消全部在途的受守卫请求（含聊天流），用于登出时断开连接。 */
GLaDOSConsole.prototype.cancelAllRequests = function () {
    if (this._requestGuards) {
        for (const key of Array.from(this._requestGuards.keys())) {
            this.cancelGuardedRequest(key);
        }
    }
    // 聊天流不走 guardedRequest，单独断开：只断开浏览器侧连接，
    // 不调用 /api/chat/abort——登出不应该顺带取消用户正在跑的任务。
    if (this.currentAbortController) {
        try { this.currentAbortController.abort(); } catch (_) { /* 已结束 */ }
        this.currentAbortController = null;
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
        this.bindUnsavedChangesGuard();
        this.loadThemePreference();
        this.initAutoHideScrollbars();
        this.initPerformanceBaseline();
        this.checkAuthAndInit();
        this.checkAutoUpdate();
};

/**
 * 采集浏览器端的轻量性能基线，便于在低性能设备上比较整改前后效果。
 * 仅输出到控制台，不引入后端接口，也不采集用户内容。
 */
GLaDOSConsole.prototype.initPerformanceBaseline = function () {
    if (window.__gladosPerformanceBaselineInitialized) return;
    window.__gladosPerformanceBaselineInitialized = true;

    const navigation = performance.getEntriesByType('navigation')[0];
    const startedAt = performance.now();
    const report = (interactiveAt) => {
        const resources = performance.getEntriesByType('resource');
        const scriptBytes = resources
            .filter(entry => entry.initiatorType === 'script')
            .reduce((total, entry) => total + (entry.transferSize || 0), 0);
        const stylesheetBytes = resources
            .filter(entry => entry.initiatorType === 'link' || entry.initiatorType === 'css')
            .reduce((total, entry) => total + (entry.transferSize || 0), 0);
        const metrics = {
            domContentLoadedMs: navigation && navigation.domContentLoadedEventEnd > 0
                ? Math.round(navigation.domContentLoadedEventEnd - navigation.startTime) : null,
            firstInteractiveMs: Math.round(interactiveAt - startedAt),
            scriptTransferBytes: scriptBytes,
            stylesheetTransferBytes: stylesheetBytes,
            domNodes: document.getElementsByTagName('*').length,
            lowPower: document.body.classList.contains('low-power')
        };
        // FR-UI-R06：记录可比较的上下文（设备/缓存状态/主题），仅本地留存、无 PII
        metrics.deviceMemoryGb = typeof navigator !== 'undefined' && navigator.deviceMemory
            ? navigator.deviceMemory : null;
        metrics.hardwareConcurrency = typeof navigator !== 'undefined' && navigator.hardwareConcurrency
            ? navigator.hardwareConcurrency : null;
        metrics.cacheState = navigation && navigation.transferSize === 0 ? 'cache' : 'network';
        metrics.theme = document.body.classList.contains('minimal-mode') ? 'minimal'
            : (document.body.classList.contains('dark-theme') ? 'dark' : 'light');
        metrics.performanceMode = document.body.classList.contains('low-power') ? 'low-power' : 'full-effects';

        if (typeof GLaDOSLogger !== 'undefined') {
            GLaDOSLogger.info('Web performance baseline', metrics);
        } else {
            console.info('[glados] Web performance baseline', metrics);
        }
        this.persistPerformanceBaseline(metrics);
    };

    requestAnimationFrame(() => requestAnimationFrame(() => {
        window.setTimeout(() => report(performance.now()), 0);
    }));

    if (typeof PerformanceObserver !== 'undefined') {
        try {
            const longTasks = [];
            const observer = new PerformanceObserver((list) => {
                list.getEntries().forEach(entry => longTasks.push(Math.round(entry.duration)));
            });
            observer.observe({ type: 'longtask', buffered: true });
            window.setTimeout(() => {
                observer.disconnect();
                if (longTasks.length && typeof GLaDOSLogger !== 'undefined') {
                    GLaDOSLogger.info('Web long-task baseline', {
                        count: longTasks.length,
                        maxDurationMs: Math.max(...longTasks),
                        totalDurationMs: longTasks.reduce((sum, value) => sum + value, 0)
                    });
                }
            }, 5000);
        } catch (error) {
            // PerformanceObserver is optional and unsupported in some browsers.
        }
    }
};

/**
 * FR-UI-R06：把本次基线写入本地（有界保留最近 10 次），并与上一次比较输出趋势。
 * 仅存指标与设备上下文，不采集任何用户内容；不引入后端上报接口。
 */
GLaDOSConsole.prototype.persistPerformanceBaseline = function (metrics) {
    try {
        const key = 'glados_perf_baseline_v1';
        const existing = JSON.parse(localStorage.getItem(key) || '[]');
        const previous = existing.length ? existing[existing.length - 1] : null;
        const versionBadge = document.querySelector('.version-badge');
        const snapshot = Object.assign({}, metrics, {
            recordedAt: new Date().toISOString(),
            version: versionBadge ? versionBadge.textContent.trim() : ''
        });
        existing.push(snapshot);
        localStorage.setItem(key, JSON.stringify(existing.slice(-10)));
        if (previous && typeof GLaDOSLogger !== 'undefined') {
            GLaDOSLogger.info('Web performance baseline trend', {
                scriptTransferDeltaBytes: (metrics.scriptTransferBytes || 0) - (previous.scriptTransferBytes || 0),
                domNodesDelta: (metrics.domNodes || 0) - (previous.domNodes || 0),
                previousAt: previous.recordedAt || null,
                previousTheme: previous.theme || null,
                currentTheme: metrics.theme || null
            });
        }
    } catch (error) {
        // localStorage 不可用（隐私模式）时静默跳过，不影响页面
    }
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
            case 'close-mcp-tools': {
                const tools = document.getElementById(control.dataset.appTarget);
                if (tools) tools.style.display = 'none';
                break;
            }
            case 'scroll-session-bottom': {
                const container = document.getElementById(control.dataset.appTarget);
                if (container) container.scrollTop = container.scrollHeight;
                break;
            }
            case 'toggle-task-group': {
                const body = document.getElementById(control.dataset.appTarget);
                const arrow = control.querySelector('.task-arrow');
                if (body && arrow) {
                    const collapsed = body.style.display === 'none';
                    body.style.display = collapsed ? 'block' : 'none';
                    arrow.textContent = collapsed ? '▼' : '▶';
                }
                break;
            }
            case 'toggle-parent-class':
                control.parentElement?.classList.toggle(control.dataset.appTarget);
                break;
            case 'open-url':
                window.open(args[0], '_blank', 'noopener');
                break;
            // 声明式点击转发：把内联 onclick 收进统一分发（SAFE-01 要求页面不得出现内联事件属性）
            case 'click-element': {
                document.getElementById(control.dataset.appTarget)?.click();
                break;
            }
            case 'copy-message':
                this.copyMessage(control);
                break;
            // 流式中断卡的「继续生成」：接着已输出内容往下写（需求 §11.4）。
            // 卡片与按钮都是历史/流式两条路径动态渲染的，必须走统一委托而不是内联 onclick。
            case 'continue-partial-stream':
                this.continuePartialStream(control);
                break;
            case 'edit-last-user-message':
                this.editLastUserMessage();
                break;
            case 'restart-partial-stream':
                if (window.confirm('本轮工具可能已经执行，重新发送可能重复修改文件或执行命令。确认已核对工具状态后，将原问题放入输入框供你编辑。')) this.editLastUserMessage();
                break;
            // 模型能力读取失败时的重试入口：不能让"状态未知"被当成"已关闭"。
            case 'retry-chat-reasoning':
                this.loadChatReasoningControls();
                break;
            // 本轮执行状态栏（主对话与团队模式共用同一组件）
            case 'toggle-turn-status':
                this.toggleTurnStatus();
                break;
            case 'toggle-turn-status-others':
                this.toggleTurnStatusOtherTurns();
                break;
            case 'turn-status-toggle-detail':
                this.toggleTurnStatusItem(control.dataset.taskId);
                break;
            case 'turn-status-cancel':
                this.handleTurnStatusAction('cancel', control.dataset.taskId);
                break;
            case 'turn-status-retry':
                this.handleTurnStatusAction('retry', control.dataset.taskId);
                break;
            case 'turn-status-copy-id':
                this.handleTurnStatusAction('copy-id', control.dataset.taskId);
                break;
            case 'refresh-turn-status':
                this.refreshTurnStatus();
                break;
            case 'refresh-team-turn-status':
                this.refreshTeamTurnStatus();
                break;
            case 'open-team-board':
                this.openTeamTaskBoard(control.dataset.teamId);
                break;
            case 'reload-page':
                window.location.reload();
                break;
            case 'retry-page':
                this.navigateTo(control.dataset.appPage || this.currentPage || 'chat', false);
                break;
            case 'open-model-management':
                this.modelMgmtProviderContext = args[0] || '';
                this.navigateTo('model-management');
                break;
            case 'navigate-to-models':
                this.navigateTo('models');
                break;
            case 'toggle-provider-more':
                // N-13：提供商卡片"更多"菜单（危险管理入口）。
                this.toggleProviderMoreMenu(args[0] || '', control);
                break;
            case 'navigate-to-model-management':
                this.navigateTo('model-management');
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
            case 'toggle-audit-ai':
                this.updateAuditAiUIBinding();
                break;
            case 'toggle-mcp-type':
                this.toggleMcpTypeFields();
                break;
            case 'toggle-edit-mcp-type':
                this.toggleEditMcpTypeFields();
                break;
            case 'filter-models-by-provider':
                this.filterModelsByProvider();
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

    document.addEventListener('dblclick', (event) => {
        const control = event.target.closest('[data-app-dblclick-action]');
        if (!control) return;
        const action = control.dataset.appDblclickAction;
        const args = this.parseActionArguments(control.dataset.appDblclickArgs);
        if (this.invokeAllowedAction(action, args, event)) event.preventDefault();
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
        'editChannel', 'openPairingManager', 'viewSkill', 'editSkill', 'deleteSkill', 'viewCollabDetail',
        'deleteCollab', 'installSkill', 'updateSkill', 'editProvider', 'deleteProvider',
        'editModel', 'deleteModel', 'copyModel', 'viewModelDetail', 'probeModel', 'testImageExecution', 'viewSessionDetail', 'deleteSession', 'loadFile',
        'viewAgentDetail', 'openAgentWorkspace', 'showAgentFormModal', 'sendAgentMessageModal',
        'openExpertChat',
        'deleteAgent', 'loadPrivateMessages', 'openInExplorer', 'approveProposal',
        'viewProposalDetail', 'rejectProposal', 'applyProposal', 'viewPromptDetail', 'applyPromptVariant',
        'rejectPromptVariant', 'selectTeam', 'showTeamFormModal', 'deleteTeam',
        'applyEvolutionPromptVariant', 'rejectEvolutionPromptVariant',
        'showImageOverlay', 'removeTeamFile', 'stopAgent', 'showMemberContextMenu', 'onSessionContextMenu',
        'showTaskActions', 'doTaskAction', 'testMcpServer', 'showEditMcpServerModal',
        'deleteMcpServer', 'toggleMcpTypeFields', 'toggleEditMcpTypeFields',
        'showFeedbackDetail', 'removePendingFile', 'toggleStarSession', 'deleteChatSession',
        'cancelQueuedMessage', 'copyMessage', 'retryTask', 'installClawHubPlugin',
        'togglePlugin', 'reloadPlugin', 'deleteLocalPlugin', 'filterModelsByProvider',
        // 配置加密分享：从提供商卡片的"更多"菜单直接分享单项
        'shareProvider',
        'wsGoUp', 'wsRenderExplorer', 'wsCreateFolder', 'wsCreateFile', 'openInExplorer',
        'wsClearSelection', 'wsOpenWsItem', 'wsSelectWsCell', 'wsShowFileMenu', 'wsShowEmptyMenu',
        'copy-path',
        // AI 回复本地文件链接：页面内在线预览
        'openWorkspaceLink', 'openWorkspaceDirectory',
        // 需求 §7 / §8：记忆库与活动与决策的用户动作
        'confirmLibraryEntry', 'editLibraryEntry', 'ignoreLibraryEntry',
        'removeLibraryEntry', 'restoreArchivedEntry', 'showEntrySources',
        // 需求 §5.7：撤销晋升，把条目退回短期观察区
        'unpromoteLibraryEntry',
        'confirmReviewMemory', 'editReviewMemory', 'ignoreReviewMemory',
        'viewPromptVariant', 'viewRepairProposal',
        'approveRepairProposal', 'applyRepairProposal', 'rejectRepairProposal',
        'openDiarySource', 'excludeDiarySession', 'restoreDiarySession',
        'confirmReflection', 'ignoreReflection',
        // 需求 §5.5：概览的决策卡跳到活动与决策
        'openDreamsDecisions',
        // 验收 §1 P1：历史共享日记的显式认领
        'claimLegacyDiary',
        // 2.6.x 本地知识库与向量库对接（§6.6 修订设计）：知识库卡片行内动作
        'showIngestToKnowledgeBaseModal', 'showSearchKnowledgeBaseModal', 'deleteKnowledgeBase',
        // 向量库通用接入抽象（§4.12）：从向量库导入已有知识库
        'adoptKnowledgeBaseDiscoverCandidate'
    ]);
    if (!allowedActions.has(action) || (action !== 'copy-path' && typeof this[action] !== 'function')) return false;
        if (action === 'showMemberContextMenu' || action === 'onSessionContextMenu'
            || action === 'wsShowFileMenu' || action === 'wsShowEmptyMenu') {
            this[action](event, ...args);
        } else if (action === 'wsSelectWsCell') {
            this[action](event.target.closest('[data-app-action="wsSelectWsCell"]'));
        } else if (action === 'copy-path') {
            navigator.clipboard.writeText(args[0] || '').then(() => this.showToast('路径已复制', 'success'));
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
    if (!html) return '';
    // 无法净化时转义而不是原样返回：DOMParser 缺失（受限环境/旧运行时）时
    // 原样返回等于把模型生成的原始 HTML 直接注入 innerHTML，降级路径必须更保守。
    if (typeof DOMParser === 'undefined') return this.escapeHtml(String(html));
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
            || /^\/api\/local-file\?path=/i.test(url)
            || /^\/?docs\/guide-images\/[A-Za-z0-9_-]+\.png$/i.test(url)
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
// FR-UI-R01：页面 -> JS/CSS 资产映射。
// 核心模块（app-core/logger/alert/foundation/auth/chat/mermaid/tokens/
// collaboration/models/presence/bootstrap/theme-bootstrap）仍在 index.html 常驻；
// 其余页面模块在首次进入对应页面时经 ensurePageAssets 动态加载并缓存。
GLaDOSConsole.prototype.pageAssetManifest = {
    channels: { js: ['app-channels.js'], css: ['channels.css'] },
    sessions: { js: ['app-sessions.js'] },
    cron: { js: ['app-cron.js'] },
    workspace: { js: ['app-workspace.js'] },
    skills: { js: ['app-skills.js'] },
    'skill-marketplace': { js: ['app-marketplace.js', 'app-skills.js'] },
    mcp: { js: ['app-mcp.js'] },
    collaboration: { js: ['app-collaboration.js'] },
    agents: { js: ['app-agents.js'] },
    teams: { js: ['app-teams.js', 'app-agents.js', 'app-turn-status.js'], css: ['turn-status.css'] },
    'team-deployment': { js: ['app-team-deployment.js'], css: ['team-deployment.css'] },
    'evolution-review': { js: ['app-evolution.js'] },
    feedback: { js: ['app-feedback.js'] },
    // 配置加密分享的入口在模型页与知识库页，两页都必须加载 app-share-config.js
    // 导入成功后要刷新两张页面，两个模块在任一处都必须都可用
    models: { js: ['app-knowledge-base.js', 'app-share-config.js'],
              css: ['knowledge-base.css', 'share-config.css'] },
    'model-management': { js: ['app-knowledge-base.js', 'app-share-config.js'],
                          css: ['knowledge-base.css', 'share-config.css'] },
    environments: { js: ['app-bot-security.js'] },
    'token-usage': { js: [] },
    'security-audit': { js: ['app-security-audit.js'], css: ['security-audit.css'] },
    update: { js: ['app-update.js', 'app-workspace.js'] },
    plugins: { js: ['app-plugins.js'] },
    'knowledge-base': { js: ['app-knowledge-base.js', 'app-share-config.js'],
                        css: ['knowledge-base.css', 'share-config.css'] },
    'web-tools': { js: ['app-web-tools.js'], css: ['web-tools.css'] },
    guide: { js: ['app-guide.js'] },
    dreams: { js: ['app-dreams.js'] },
    chat: { js: ['app-turn-status.js'], css: ['turn-status.css'] }
};

GLaDOSConsole.prototype.ensurePageAssets = function (page) {
    const manifest = this.pageAssetManifest && this.pageAssetManifest[page];
    const scripts = (manifest && manifest.js) || [];
    const styles = (manifest && manifest.css) || [];
    const mappingPromise = this._assetBuildMappingPromise =
        this._assetBuildMappingPromise || loadBuildMapping();
    let chain = mappingPromise;
    styles.forEach(href => {
        chain = chain
            .then(mapping => this._loadStylesheetOnce('css:' + href, resolveAsset(mapping, href)))
            .then(() => mappingPromise);
    });
    scripts.forEach(src => {
        chain = chain
            .then(mapping => this._loadScriptOnce('js:' + src, resolveAsset(mapping, src)))
            .then(() => mappingPromise);
    });
    return chain;
};

/**
 * FR-UI-R02：生产构建的内容 hash 文件名映射（asset-build-manifest.json）。
 * 开发模式（无构建产物）返回空映射，按源路径加载。
 */
function loadBuildMapping() {
    if (typeof fetch !== 'function') return Promise.resolve({});
    return fetch('asset-build-manifest.json')
        .then(response => (response.ok ? response.json() : {}))
        .then(data => data.mapping || {})
        .catch(() => ({}));
}

function resolveAsset(mapping, name) {
    const assets = mapping || {};
    const hashed = assets[name] || assets['js/' + name] || assets['css/' + name];
    if (hashed) return hashed;
    if (name.startsWith('css/')) return name;
    if (name.endsWith('.css')) return 'css/' + name;
    return 'js/' + name;
}

/** 幂等加载单个脚本；失败时清除缓存以允许重试（快速切页不残留失败状态）。 */
GLaDOSConsole.prototype._loadScriptOnce = function (key, src) {
    if (!this._assetPromises) this._assetPromises = {};
    if (this._assetPromises[key]) return this._assetPromises[key];
    const self = this;
    const promise = new Promise((resolve, reject) => {
        const script = document.createElement('script');
        script.src = src;
        script.async = false;
        script.onload = () => resolve();
        script.onerror = () => {
            delete self._assetPromises[key];
            reject(new Error('Failed to load ' + src.replace(/^js\//, '')));
        };
        (document.body || document.head || document.documentElement).appendChild(script);
    });
    this._assetPromises[key] = promise;
    return promise;
};

/** 幂等加载单个样式表。 */
GLaDOSConsole.prototype._loadStylesheetOnce = function (key, href) {
    if (!this._assetPromises) this._assetPromises = {};
    if (this._assetPromises[key]) return this._assetPromises[key];
    const promise = new Promise(resolve => {
        const link = document.createElement('link');
        link.rel = 'stylesheet';
        link.href = href;
        link.onload = () => resolve();
        link.onerror = () => resolve(); // 样式缺失不阻塞页面
        (document.head || document.documentElement).appendChild(link);
    });
    this._assetPromises[key] = promise;
    return promise;
};

GLaDOSConsole.prototype.loadPageHTML = async function (page, navigationVersion) {
        if (navigationVersion == null) navigationVersion = this._navigationVersion;
        const container = document.getElementById('dynamic-pages-container');
        if (!container) return false;

        const isCurrentNavigation = () => navigationVersion === this._navigationVersion;
        if (!isCurrentNavigation()) return false;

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
            'team-deployment': 'team-deployment.html',
            'evolution-review': 'evolution-review.html',
            'feedback': 'feedback.html',
            'models': 'settings-pages.html',
            'model-management': 'settings-pages.html',
            'token-usage': 'settings-pages.html',
            'security-audit': 'security-audit.html',
            'dreams': 'settings-pages.html',
            'environments': 'settings-pages.html',
            'update': 'update-page.html',
            'plugins': 'plugins.html',
            'knowledge-base': 'knowledge-base.html',
            'web-tools': 'web-tools.html',
            'guide': 'guide.html'
        };

        const fileName = pageMap[page];
        if (!fileName) {
            GLaDOSLogger.warn(`No HTML file mapped for page: ${page}`);
            return;
        }

        try {
            const routeStartedAt = performance.now();
            // 显示加载状态
            container.innerHTML = '<div class="page-state page-state-loading" role="status" aria-live="polite"><p>正在加载页面...</p></div>';

            // 从 partials 文件夹加载 HTML
            const response = await fetch(`partials/${fileName}`);
            if (!response.ok) {
                throw new Error(`Failed to load page: ${page}`);
            }

            const html = await response.text();

            if (!isCurrentNavigation()) return false;

            // 检查是否需要添加额外的包装（例如 settings-pages.html 可能需要 section 包装）
            let content = html;

            // 将内容插入容器
            container.innerHTML = content;

            // 页面加载完成后，重新绑定事件
            this.rebindPageEvents(page);

            // FR-UI-R01：先确保页面模块就绪，再调用其 loadPageData
            await this.ensurePageAssets(page);

            if (!isCurrentNavigation()) return false;

            // 加载页面数据（如果需要）
            this.loadPageData(page);
            this.recordRouteLoadMetric(page, performance.now() - routeStartedAt);

            // 为新加载的页面添加 active 类，使其显示
            // 移除其他页面的 active 类
            container.querySelectorAll('.page').forEach(p => {
                p.classList.remove('active');
            });
            const activePage = container.querySelector(`#page-${page}`);
            if (activePage) {
                activePage.classList.add('active');
            }

            if (typeof this.refreshEmbeddedGuide === 'function') {
                this.refreshEmbeddedGuide(page);
            }
            if (typeof this.refreshPageGuide === 'function') {
                this.refreshPageGuide(page);
            }

            return true;

        } catch (error) {
            if (!isCurrentNavigation()) return false;
            GLaDOSLogger.error(`Error loading page ${page}:`, error);
            container.innerHTML = `
                <div class="page-state page-state-error" role="alert">
                    <h2>页面暂时无法加载</h2>
                    <p>未能加载“${this.escapeHtml(this.getPageTitle(page))}”。已有其他页面数据未更改。</p>
                    <p class="page-state-detail">${this.escapeHtml(error.message || '请稍后重试')}</p>
                    <button class="btn btn-primary" type="button" data-app-action="retry-page" data-app-page="${this.escapeHtml(page)}">重试</button>
                </div>
            `;
            return false;
        }
};

GLaDOSConsole.prototype.recordRouteLoadMetric = function (page, durationMs) {
    const metric = {
        page,
        durationMs: Math.round(durationMs),
        theme: document.body.classList.contains('minimal-mode') ? 'minimal'
            : (document.body.classList.contains('dark-theme') ? 'dark' : 'light')
    };
    if (typeof GLaDOSLogger !== 'undefined') GLaDOSLogger.info('Web route load baseline', metric);
    try {
        const key = 'glados_route_baseline_v1';
        const entries = JSON.parse(localStorage.getItem(key) || '[]');
        entries.push(Object.assign({ recordedAt: new Date().toISOString() }, metric));
        localStorage.setItem(key, JSON.stringify(entries.slice(-30)));
    } catch (_) { /* localStorage 不可用时不影响导航 */ }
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
        const sidebar = document.getElementById('mainSidebar');
        const navToggle = document.getElementById('navToggle');
        const navBackdrop = document.getElementById('navDrawerBackdrop');
        const hideBtn = document.getElementById('sidebarHideBtn');
        const root = document.documentElement;
        const desktopQuery = window.matchMedia('(min-width: 1024px)');
        const COLLAPSE_KEY = 'glados_sidebar_collapsed';

        const isDesktop = () => desktopQuery.matches;
        const isCollapsed = () => root.classList.contains('sidebar-collapsed');
        const isDrawerOpen = () => Boolean(sidebar && sidebar.classList.contains('is-open'));

        /**
         * 导航可见性与按钮语义同源：桌面端收起后导航整体移出视野，
         * 必须同时移除 Tab 可达性（inert + aria-hidden），否则键盘焦点会走进屏幕外。
         * 窄屏仍是覆盖式抽屉，不改变既有可达性。
         */
        const syncSidebarA11y = () => {
            const hiddenAway = isDesktop() && isCollapsed();
            if (sidebar) {
                // 可见时不写 aria-hidden="false"：只在真正隐藏时标注，
                // 避免读屏器沿祖先链读到一堆无意义的显式 false。
                if (hiddenAway) {
                    sidebar.setAttribute('aria-hidden', 'true');
                    sidebar.setAttribute('inert', '');
                } else {
                    sidebar.removeAttribute('aria-hidden');
                    sidebar.removeAttribute('inert');
                }
            }
            if (hideBtn) {
                const collapsed = isCollapsed();
                hideBtn.setAttribute('aria-expanded', String(!collapsed));
                hideBtn.setAttribute('aria-label', collapsed ? '展开导航' : '隐藏导航');
                hideBtn.title = collapsed ? '展开导航' : '隐藏导航';
            }
            if (navToggle) {
                // 桌面端 ☰ 是「收起/展开」常驻开关；窄屏是抽屉开关。
                const expanded = isDesktop() ? !isCollapsed() : isDrawerOpen();
                navToggle.setAttribute('aria-expanded', String(expanded));
                navToggle.setAttribute('aria-label', expanded ? '隐藏导航' : '打开导航');
            }
        };

        const closeNavigationDrawer = () => {
            sidebar?.classList.remove('is-open');
            if (navBackdrop) navBackdrop.hidden = true;
            syncSidebarA11y();
        };
        const openNavigationDrawer = () => {
            if (!sidebar) return;
            sidebar.classList.add('is-open');
            if (navBackdrop) navBackdrop.hidden = false;
            syncSidebarA11y();
        };

        /**
         * 收起/展开导航。收起只清掉内容区的预留宽度（--sidebar-gutter），
         * 导航自身宽度不变，避免把菜单压成一列图标；桌面端收起后用页头 ☰ 唤回，
         * 不引入覆盖层，页面仍保持单栏阅读宽度。
         * 偏好写入 localStorage，首屏由 app-theme-bootstrap.js 提前应用，防止闪动。
         */
        const applySidebarCollapsed = (collapsed, options = {}) => {
            root.classList.toggle('sidebar-collapsed', collapsed);
            if (sidebar) sidebar.classList.remove('is-open');
            if (navBackdrop) navBackdrop.hidden = true;
            if (options.persist !== false) {
                try { localStorage.setItem(COLLAPSE_KEY, collapsed ? '1' : '0'); } catch (_) { /* 忽略 */ }
            }
            syncSidebarA11y();
            if (options.focusTarget && typeof options.focusTarget.focus === 'function') {
                options.focusTarget.focus();
            }
        };

        navToggle?.addEventListener('click', () => {
            if (isDesktop()) {
                // 桌面端 ☰ 只在收起态出现，点击即展开：焦点从即将消失的 ☰
                // 交给侧栏里的 «，否则焦点会掉回 body。
                applySidebarCollapsed(!isCollapsed(), { focusTarget: hideBtn });
                return;
            }
            if (isDrawerOpen()) closeNavigationDrawer();
            else openNavigationDrawer();
        });
        navBackdrop?.addEventListener('click', closeNavigationDrawer);
        hideBtn?.addEventListener('click', () => {
            // 侧栏内的 « 只负责收起；展开入口固定在页头，收起后依然可达。
            applySidebarCollapsed(true, { focusTarget: navToggle });
        });

        // 跨断点时不把桌面收起态误当成窄屏抽屉：窄屏一律先关掉残留抽屉。
        const onDesktopChange = () => {
            if (!isDesktop()) {
                if (sidebar) sidebar.classList.remove('is-open');
                if (navBackdrop) navBackdrop.hidden = true;
            }
            syncSidebarA11y();
        };
        if (desktopQuery.addEventListener) desktopQuery.addEventListener('change', onDesktopChange);
        else if (desktopQuery.addListener) desktopQuery.addListener(onDesktopChange);
        syncSidebarA11y();

        // Nav items
        document.querySelectorAll('.nav-item').forEach(item => {
            item.addEventListener('click', (e) => {
                e.preventDefault();
                const page = item.dataset.page;
                this.navigateTo(page);
                // 只关闭窄屏抽屉；桌面端的收起偏好保持不变，不因跳页被反向展开。
                closeNavigationDrawer();
            });
        });

        document.addEventListener('keydown', (event) => {
            if (event.key === 'Escape' && sidebar?.classList.contains('is-open')) {
                closeNavigationDrawer();
                navToggle?.focus();
            }
        });

        // Nav group collapse
        document.querySelectorAll('.nav-group-header').forEach(header => {
            header.addEventListener('click', () => {
                const group = header.parentElement;
                const collapsed = group.classList.toggle('collapsed');
                header.setAttribute('aria-expanded', String(!collapsed));
            });
        });

        document.addEventListener('keydown', (event) => {
            const modal = document.getElementById('modal');
            if (!modal || !modal.classList.contains('active')) return;
            if (event.key === 'Escape') {
                event.preventDefault();
                this.hideModal();
                return;
            }
            if (event.key !== 'Tab') return;
            const focusable = Array.from(modal.querySelectorAll(
                'button:not([disabled]), input:not([disabled]), select:not([disabled]), textarea:not([disabled]), a[href], [tabindex]:not([tabindex="-1"])'
            )).filter(element => element.offsetParent !== null);
            if (!focusable.length) return;
            const first = focusable[0];
            const last = focusable[focusable.length - 1];
            if (event.shiftKey && document.activeElement === first) {
                event.preventDefault();
                last.focus();
            } else if (!event.shiftKey && document.activeElement === last) {
                event.preventDefault();
                first.focus();
            }
        });

        // Hash change
        window.addEventListener('hashchange', () => {
            const page = (window.location.hash.slice(1).split('?')[0] || 'chat');
            const loading = this.navigateTo(page, false);
            if (page === 'chat' && window.location.hash.includes('?')) {
                Promise.resolve(loading).then(() => this.applyChatHashParams());
            }
        });
};

/**
 * 专家团 → 主对话跳转协议（需求 §12.5）：#chat?session=<key>&expert=<id>。
 * 服务端重新校验 session 与 expert 的关系（走 /api/expert-sessions）；
 * 参数失效时显示错误且不打开错误会话；完成后清理临时参数。
 */
GLaDOSConsole.prototype.applyChatHashParams = async function () {
    const raw = window.location.hash.slice(1);
    const qIndex = raw.indexOf('?');
    if (qIndex < 0 || raw.slice(0, qIndex) !== 'chat') return;
    const params = new URLSearchParams(raw.slice(qIndex + 1));
    const expert = params.get('expert');
    const session = params.get('session');
    if (!expert && !session) return;
    try {
        let sessionKey = session;
        if (expert) {
            const resp = await this.authFetch('/api/expert-sessions', {
                method: 'POST',
                headers: { 'Content-Type': 'application/json' },
                body: JSON.stringify({ expertId: expert, resume: true, source: 'expert_card' })
            });
            if (!resp.ok) {
                const data = await resp.json().catch(() => ({}));
                this.showToast('专家会话打开失败：' + (data.error || ('HTTP ' + resp.status)), 'error');
                return;
            }
            const data = await resp.json();
            sessionKey = data.sessionKey;
            this.showToast('已进入与「' + data.expertName + '」的对话', 'success');
        }
        if (sessionKey) {
            localStorage.setItem('glados_chat_session', sessionKey);
            await Promise.resolve(this.switchChatSession(sessionKey));
        }
    } catch (error) {
        GLaDOSLogger.error('Failed to apply chat hash params:', error);
    } finally {
        // 跳转完成后清理临时参数（不触发 hashchange）
        if (window.location.hash !== '#chat') {
            window.history.replaceState(null, '', '#chat');
        }
    }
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
                if (document.body.classList.contains('dark-theme') ||
                    document.body.classList.contains('low-power') ||
                    reduceMotion.matches) {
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
        // Keep these keys aligned with data-group in index.html. The previous
        // aliases were from the old navigation model, so only child icons
        // were rendered in the current template.
        const groupIcons = {
            workbench: 'chat',
            'ai-capabilities': 'agent',
            configuration: 'settings',
            operations: 'control',
            help: 'help'
        };
        const pageIcons = {
            chat: 'chat', channels: 'channels', sessions: 'sessions', cron: 'cron',
            'evolution-review': 'evolution', workspace: 'workspace', plugins: 'plugins',
            skills: 'skills', 'skill-marketplace': 'marketplace', mcp: 'mcp', 'knowledge-base': 'knowledge-base', 'web-tools': 'globe', agents: 'agents',
            teams: 'team', 'team-deployment': 'team-deployment', models: 'models', 'model-management': 'model-management',
            environments: 'environments', 'token-usage': 'token-usage', dreams: 'dreams',
            update: 'update', feedback: 'feedback', guide: 'guide', 'security-audit': 'security-audit'
        };
        const iconShapes = {
            chat: '<path d="M4 5.5A3.5 3.5 0 0 1 7.5 2h9A3.5 3.5 0 0 1 20 5.5v5A3.5 3.5 0 0 1 16.5 14H11l-4.5 4v-4.7A3.5 3.5 0 0 1 4 10.5z" fill="#7c3aed"/><path d="M8 7.5h8M8 10.5h5" stroke="#fff" stroke-width="1.5" stroke-linecap="round"/>',
            control: '<circle cx="12" cy="12" r="5.5" fill="#10b981"/><path d="M12 3v4m0 10v4M3 12h4m10 0h4" stroke="#7c3aed" stroke-width="2.4" stroke-linecap="round"/><circle cx="12" cy="12" r="1.5" fill="#fff"/>',
            agent: '<rect x="4.5" y="7.5" width="15" height="12" rx="3.5" fill="#06b6d4"/><path d="M12 7.5V4m-2 0h4" stroke="#f97316" stroke-width="1.6" stroke-linecap="round"/><circle cx="9" cy="13" r="1.2" fill="#fff"/><circle cx="15" cy="13" r="1.2" fill="#fff"/>',
            team: '<circle cx="9" cy="9" r="3.2" fill="#fb7185"/><circle cx="16.5" cy="10" r="2.5" fill="#7c3aed"/><path d="M3.5 19c.5-3 2.3-4.5 5.5-4.5s5 1.5 5.5 4.5M14 15c3.5-.8 5.8.7 6.5 4" fill="none" stroke="#06b6d4" stroke-width="2" stroke-linecap="round"/>',
            'team-deployment': '<circle cx="9" cy="8.5" r="3" fill="#fb7185"/><path d="M3.5 19c.6-3.7 2.4-5.4 5.5-5.4s4.9 1.7 5.5 5.4" fill="none" stroke="#06b6d4" stroke-width="2" stroke-linecap="round"/><path d="M16 4v6m-3-3h6M16 14v6m-3-3h6" stroke="#7c3aed" stroke-width="1.7" stroke-linecap="round"/>',
            settings: '<path d="m9.8 3.5.7-1h3l.7 1 .2 1.5 1.4.8 1.4-.5 1.5 1.5-.5 1.4.8 1.4 1.5.2v3l-1.5.7-.8 1.4.5 1.4-1.5 1.5-1.4-.5-1.4.8-.2 1.5h-3l-.7-1.5-1.4-.8-1.4.5-1.5-1.5.5-1.4-.8-1.4-1.5-.7v-3l1.5-.2.8-1.4-.5-1.4L6.5 5.3l1.4.5 1.4-.8z" fill="#7c3aed"/><circle cx="12" cy="11.5" r="3" fill="none" stroke="#fff" stroke-width="1.4"/>',
            help: '<defs><linearGradient id="help-icon-gradient" x1="4" y1="4" x2="20" y2="20" gradientUnits="userSpaceOnUse"><stop stop-color="#8f7be8"/><stop offset=".56" stop-color="#778ee3"/><stop offset="1" stop-color="#64b6d4"/></linearGradient><filter id="help-icon-blur" x="-45%" y="-45%" width="190%" height="190%"><feGaussianBlur stdDeviation="1.25"/></filter></defs><circle cx="12" cy="12" r="8.6" fill="url(#help-icon-gradient)" opacity=".24" filter="url(#help-icon-blur)"/><path d="M12 3.8a8.2 8.2 0 1 0 0 16.4 8.2 8.2 0 0 0 0-16.4Z" fill="url(#help-icon-gradient)"/><path d="M9.55 9.2a2.5 2.5 0 0 1 4.82.94c0 1.72-1.83 2.03-2.25 3.3" fill="none" stroke="#fff" stroke-width="1.65" stroke-linecap="round"/><circle cx="12.1" cy="16.4" r="1.02" fill="#fff"/>',
            guide: '<defs><linearGradient id="guide-icon-gradient" x1="4" y1="4" x2="20" y2="20" gradientUnits="userSpaceOnUse"><stop stop-color="#54b8a7"/><stop offset=".52" stop-color="#649ed8"/><stop offset="1" stop-color="#8578dc"/></linearGradient><filter id="guide-icon-blur" x="-45%" y="-45%" width="190%" height="190%"><feGaussianBlur stdDeviation="1.15"/></filter></defs><path d="M4.1 6.2c3.05-1.72 5.5-1.2 7.9.55 2.4-1.75 4.85-2.27 7.9-.55v11.75c-3.05-1.72-5.5-1.2-7.9.55-2.4-1.75-4.85-2.27-7.9-.55Z" fill="url(#guide-icon-gradient)" opacity=".22" filter="url(#guide-icon-blur)"/><path d="M4.5 5.45c2.95-1.55 5.4-1.05 7.5.78 2.1-1.83 4.55-2.33 7.5-.78v11.8c-2.95-1.55-5.4-1.05-7.5.78-2.1-1.83-4.55-2.33-7.5-.78Z" fill="url(#guide-icon-gradient)"/><path d="M12 6.25v11.75M7.25 8.7h2.35M7.25 11.3h2.35M14.4 8.7h2.35M14.4 11.3h2.35" fill="none" stroke="#fff" stroke-width="1.2" stroke-linecap="round" opacity=".94"/>',
            channels: '<path d="M5 9a10 10 0 0 0 0 6M8 6a14 14 0 0 0 0 12M12 4v16" fill="none" stroke="#06b6d4" stroke-width="2" stroke-linecap="round"/><circle cx="12" cy="12" r="2.2" fill="#f97316"/>',
            sessions: '<circle cx="12" cy="8" r="3.2" fill="#fb7185"/><path d="M5.5 20c.7-4 2.8-6 6.5-6s5.8 2 6.5 6" fill="#7c3aed"/>',
            cron: '<circle cx="12" cy="12" r="8" fill="#10b981"/><path d="M12 7v5l3 2" fill="none" stroke="#fff" stroke-width="1.7" stroke-linecap="round"/><path d="M12 2v2M22 12h-2" stroke="#f97316" stroke-width="1.6" stroke-linecap="round"/>',
            evolution: '<path d="M7 3c7 2 7 16 0 18M17 3c-7 2-7 16 0 18M7 7h10M7 12h10M7 17h10" fill="none" stroke="#fb7185" stroke-width="1.8" stroke-linecap="round"/><circle cx="7" cy="3" r="1.2" fill="#7c3aed"/><circle cx="17" cy="21" r="1.2" fill="#06b6d4"/>',
            dreams: '<path d="M9.2 4.2a3.4 3.4 0 0 0-3.3 4.3A3.5 3.5 0 0 0 7 15.2v1a3.7 3.7 0 0 0 3.7 3.7h1.8V4.9a3.4 3.4 0 0 0-3.3-.7Z" fill="#7c3aed"/><path d="M14.8 4.2a3.4 3.4 0 0 1 3.3 4.3A3.5 3.5 0 0 1 17 15.2v1a3.7 3.7 0 0 1-3.7 3.7h-1.8V4.9a3.4 3.4 0 0 1 3.3-.7Z" fill="#06b6d4"/><path d="M9.2 8.2h1.1M8.5 12h1.8M14.8 8.2h-1.1M15.5 12h-1.8M12 5v14" fill="none" stroke="#fff" stroke-width="1.2" stroke-linecap="round"/>',
            workspace: '<path d="M3.5 6.5h6l2 2H20.5v10a2 2 0 0 1-2 2h-13a2 2 0 0 1-2-2z" fill="#10b981"/><path d="M4 10h16" stroke="#fff" stroke-width="1.2"/>',
            plugins: '<path d="M9 3v5H6a3 3 0 0 0 0 6h3v7h5v-5h3a3 3 0 0 0 0-6h-3V3z" fill="#7c3aed"/>',
            skills: '<path d="M7 3h4v4h4V3h4v4h2v4h-4v4h4v4h-4v2h-4v-4H9v4H5v-4H3v-4h4V9H3V5h4z" fill="#fb7185"/>',
            marketplace: '<path d="M4 9h16l-1.5 11h-13z" fill="#f97316"/><path d="M6 9 8 4h8l2 5M9 13v2M15 13v2" fill="none" stroke="#fff" stroke-width="1.4" stroke-linecap="round"/>',
            mcp: '<circle cx="6" cy="12" r="3" fill="#7c3aed"/><circle cx="18" cy="6" r="3" fill="#fb7185"/><circle cx="18" cy="18" r="3" fill="#10b981"/><path d="m8.5 10.8 6.8-3.4M8.5 13.2l6.8 3.4" stroke="#06b6d4" stroke-width="1.6"/>',
            'knowledge-base': '<path d="M4 5.5A2.5 2.5 0 0 1 6.5 3H11v18H6.5A2.5 2.5 0 0 1 4 18.5z" fill="#10b981"/><path d="M20 5.5A2.5 2.5 0 0 0 17.5 3H13v18h4.5a2.5 2.5 0 0 0 2.5-2.5z" fill="#06b6d4"/><path d="M7 7h2M7 10h2M15 7h2M15 10h2" stroke="#fff" stroke-width="1.2" stroke-linecap="round"/>',
            globe: '<circle cx="12" cy="12" r="8.4" fill="#06b6d4"/><path d="M3.6 12h16.8M12 3.6c2.7 2.3 3.9 5 3.9 8.4s-1.2 6.1-3.9 8.4c-2.7-2.3-3.9-5-3.9-8.4S9.3 5.9 12 3.6z" fill="none" stroke="#fff" stroke-width="1.15"/><path d="M6.4 6.4c3 2 8.2 2 11.2 0M6.4 17.6c3-2 8.2-2 11.2 0" fill="none" stroke="#fff" stroke-width="1" opacity=".8"/>',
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
            sessions: '#d96b99', cron: '#9d7adb', evolution: '#d96b99', 'team-deployment': '#d96b99',
            workspace: '#748bc8', plugins: '#9d7adb', skills: '#d96b99',
            marketplace: '#d96b99', mcp: '#748bc8', 'knowledge-base': '#9d7adb', 'web-tools': '#748bc8', agents: '#9d7adb',
            models: '#9d7adb', 'model-management': '#748bc8',
            environments: '#9d7adb', 'token-usage': '#d96b99', dreams: '#9d7adb',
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
        if (page !== this.currentPage && !this._navigationBypass && this.hasUnsavedChanges()) {
            const currentPage = this.currentPage;
            if (window.location.hash.slice(1) !== currentPage) {
                window.history.replaceState(null, '', '#' + currentPage);
            }
            const canSave = this.hasSaveActionForPage(currentPage);
            this.showConfirm({
                title: '有未保存修改',
                body: '<p>当前页面有未保存修改。离开后这些修改将丢失。</p>',
                confirmText: '放弃并离开',
                cancelText: '继续编辑',
                saveText: canSave ? '保存并离开' : '',
                confirmClass: 'btn-danger',
                onConfirm: () => {
                    this.discardUnsavedChanges();
                    this._navigationBypass = true;
                    // 守卫已把 URL 恢复为旧页 hash；离开前同步为目标页，
                    // 否则 hashchange 路径（updateHash=false）下 URL 与页面
                    // 不一致，用户再次设置相同 hash 不会触发导航。
                    if (window.location.hash.slice(1).split('?')[0] !== page) {
                        window.history.replaceState(null, '', '#' + page);
                    }
                    this.navigateTo(page, updateHash);
                    this._navigationBypass = false;
                },
                onSave: canSave ? async () => {
                    // 只保存当前确有改动的范围；全部真实成功才离开，失败留在原页不丢输入。
                    const saved = await this.saveCurrentPageBeforeLeave();
                    if (!saved) return;
                    this._navigationBypass = true;
                    if (window.location.hash.slice(1).split('?')[0] !== page) {
                        window.history.replaceState(null, '', '#' + page);
                    }
                    this.navigateTo(page, updateHash);
                    this._navigationBypass = false;
                } : undefined
            });
            return Promise.resolve(false);
        }
        const navigationVersion = (this._navigationVersion || 0) + 1;
        this._navigationVersion = navigationVersion;
        // V-07 / ARC-02：离开页面时取消该页在途请求并停掉该页轮询。旧响应即使
        // 晚到也会因序号过期被丢弃，不会更新已经不在屏幕上的页面，也不会弹错误。
        if (this.currentPage && this.currentPage !== page) {
            this.teardownPage(this.currentPage);
        }
        // Update nav
        document.querySelectorAll('.nav-item').forEach(item => {
            item.classList.toggle('active', item.dataset.page === page);
        });
        const activeNavItem = Array.from(document.querySelectorAll('.nav-item'))
            .find((item) => item.dataset.page === page);
        const activeGroup = activeNavItem?.closest('.nav-group');
        if (activeGroup) {
            activeGroup.classList.remove('collapsed');
            activeGroup.querySelector('.nav-group-header')?.setAttribute('aria-expanded', 'true');
        }

        // Update page
        document.querySelectorAll('.page').forEach(p => {
            p.classList.toggle('active', p.id === `page-${page}`);
        });

        // Update title
        document.getElementById('pageTitle').textContent = this.getPageTitle(page);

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

        // 动态加载页面 HTML（返回 Promise 供调用方等待导航完成）
        this.currentPage = page;
        const loading = this.loadPageHTML(page, navigationVersion);

        if (updateHash) {
            window.location.hash = page;
        }

        return loading;
};

GLaDOSConsole.prototype.hasUnsavedChanges = function () {
    return Boolean(this._modelConfigDirty
        || (this._environmentDirtyPanels && this._environmentDirtyPanels.size)
        || this._teamDeploymentDirty
        || this._workspaceDirty);
};

GLaDOSConsole.prototype.discardUnsavedChanges = function () {
    this._modelConfigDirty = false;
    if (this._environmentDirtyPanels) this._environmentDirtyPanels.clear();
    if (typeof this.discardTeamDeploymentChanges === 'function') this.discardTeamDeploymentChanges();
    if (typeof this.discardWorkspaceChanges === 'function') this.discardWorkspaceChanges();
};

/**
 * 当前页是否真的存在可保存的改动。决定“保存并离开”按钮是否出现，
 * 避免在没有任何可保存内容时给出无效动作。
 */
GLaDOSConsole.prototype.hasSaveActionForPage = function (page) {
    switch (page) {
        case 'workspace': return Boolean(this.currentEditingFile && this._workspaceDirty);
        case 'team-deployment': return Boolean(this._teamDeploymentDirty);
        case 'models': return Boolean(this._modelConfigDirty);
        case 'environments': return Boolean(this._environmentDirtyPanels && this._environmentDirtyPanels.size);
        default: return false;
    }
};

/**
 * “保存并离开”：只保存当前页确有改动的内容（当前原范围），全部真实成功才返回 true。
 * 任一面板失败都返回 false，调用方应留在原页，输入不丢；绝不伪造成功。
 */
GLaDOSConsole.prototype.saveCurrentPageBeforeLeave = async function () {
    const page = this.currentPage;
    if (page === 'workspace') {
        if (this.currentEditingFile && this._workspaceDirty) {
            await this.saveCurrentFile();
            return !this._workspaceDirty;
        }
        return true;
    }
    if (page === 'team-deployment') {
        if (!this._teamDeploymentDirty) return true;
        return await this.saveTeamDeploymentConfig();
    }
    if (page === 'models') {
        if (!this._modelConfigDirty) return true;
        return await this.saveCurrentModelConfig();
    }
    if (page === 'environments') {
        if (!this._environmentDirtyPanels || !this._environmentDirtyPanels.size) return true;
        for (const panelName of Array.from(this._environmentDirtyPanels)) {
            const ok = await this.saveEnvironmentPanel(panelName);
            if (!ok) return false;
        }
        return true;
    }
    return true;
};

GLaDOSConsole.prototype.bindUnsavedChangesGuard = function () {
    if (this._unsavedChangesGuardBound) return;
    this._unsavedChangesGuardBound = true;
    window.addEventListener('beforeunload', (event) => {
        // 批量入库进行中时刷新会丢掉逐文件结果：同样拦一次（FR-B02「页面刷新前提示未完成任务」）。
        // 这里读队列的实时状态而不是缓存的布尔值，弹窗关掉后不会留下永久拦截。
        const ingestQueue = this._kbIngestQueue;
        if (!this.hasUnsavedChanges() && !(ingestQueue && ingestQueue.isRunning())) return;
        event.preventDefault();
        event.returnValue = '';
    });
};

GLaDOSConsole.prototype.getPageTitle = function (page) {
        const titles = {
            chat: '对话', channels: '通道', sessions: '会话', cron: '定时任务',
            workspace: '工作空间', skills: '技能', 'skill-marketplace': '技能市场',
            mcp: '外部工具（MCP）', models: '提供商配置', 'model-management': '模型管理',
            environments: '环境配置', 'token-usage': 'Token 用量', 'security-audit': '安全审计记录', dreams: '记忆与梦境',
            collaboration: '团队协作', agents: '专家团', teams: '团队协作',
            'team-deployment': '成员与权限', update: '在线更新',
            'evolution-review': 'AI 进化审核', plugins: '插件管理', feedback: '问题反馈', guide: '用户手册',
            'knowledge-base': '本地知识库', 'web-tools': '网络工具'
        };
        return titles[page] || page || '当前页面';
};

/** Refresh the evolution review count independently of the lazy review page. */
/**
 * 刷新待处理数量徽标（需求 §8.1：入口合并后，数量挂在「记忆与梦境」上）。
 *
 * 三个 id 共享同一份计数：运行维护分组头、兼容用的进化审核入口，以及合并后的
 * 记忆与梦境导航项。合并只合并入口与数量，不合并底层审批。
 */
GLaDOSConsole.prototype.updateEvolutionReviewBadge = function (counts) {
        this.evolutionReviewCounts = Object.assign(
            { proposals: 0, prompts: 0, memory: 0 }, this.evolutionReviewCounts, counts);
        const total = Math.max(0, Number(this.evolutionReviewCounts.proposals) || 0)
            + Math.max(0, Number(this.evolutionReviewCounts.prompts) || 0)
            + Math.max(0, Number(this.evolutionReviewCounts.memory) || 0);
        const text = total > 99 ? '99+' : String(total);
        // §5.6：徽标只数"需要用户作决策"的未解决事项，且只挂在一个入口上。
        // 此前同一个总数被写到运行维护分组头与记忆与梦境导航项两处，属于重复显示；
        // 日记、运行次数、短期候选、已自动晋升条目一律不进这个数。
        ['dreamsReviewBadge'].forEach(id => {
            const badge = document.getElementById(id);
            if (!badge) return;
            badge.textContent = text;
            badge.hidden = total === 0;
            badge.setAttribute('aria-label', '待决策 ' + total + ' 条');
        });
};

GLaDOSConsole.prototype.loadEvolutionReviewBadge = async function () {
        // 需求 §12.3：优先走聚合接口，一次拿到三类待处理数量（含记忆确认）
        const aggregate = this.authFetch('/api/memory/review-summary')
            .then(response => response.ok ? response.json() : Promise.reject(new Error('HTTP ' + response.status)))
            .then(data => {
                // 只有真的拿到 counts 才算数：200 但没有 counts（旧服务端或代理兜底页）
                // 不能被当成"待处理数量为 0"，否则徽标显示 0 并跳过下面的回退查询。
                if (!data || !data.counts) return false;
                const counts = data.counts;
                this.updateEvolutionReviewBadge({
                    proposals: counts.tool,
                    prompts: counts.prompt,
                    memory: counts.memory
                });
                return true;
            })
            .catch(() => false);
        if (await aggregate) return;

        // 聚合接口不可用（旧服务端/记忆服务未就绪）时退回原有两条独立请求
        const countPendingProposals = data => {
            const list = Array.isArray(data) ? data : (data && Array.isArray(data.proposals) ? data.proposals : []);
            return list.filter(item => {
                const status = String(item && item.status || '').toLowerCase();
                return status === 'pending' || status === 'proposed';
            }).length;
        };
        const requests = [
            this.authFetch('/api/reflection/proposals')
                .then(response => response.ok ? response.json() : Promise.reject(new Error('HTTP ' + response.status)))
                .then(data => this.updateEvolutionReviewBadge({ proposals: countPendingProposals(data) })),
            this.authFetch('/api/reflection/prompt-variants')
                .then(response => response.ok ? response.json() : Promise.reject(new Error('HTTP ' + response.status)))
                .then(data => this.updateEvolutionReviewBadge({ prompts: Array.isArray(data) ? data.length : 0 }))
        ];
        await Promise.all(requests.map(request => request.catch(() => undefined)));
};

GLaDOSConsole.prototype.startEvolutionReviewBadgeRefresh = function () {
        if (this._evolutionReviewBadgeTimer) return;
        const refresh = () => {
            if (document.hidden || this._evolutionReviewBadgeRequest) return;
            this._evolutionReviewBadgeRequest = Promise.resolve(this.loadEvolutionReviewBadge())
                .finally(() => { this._evolutionReviewBadgeRequest = null; });
        };
        this._evolutionReviewBadgeVisibilityHandler = () => {
            if (!document.hidden) refresh();
        };
        document.addEventListener('visibilitychange', this._evolutionReviewBadgeVisibilityHandler);
        refresh();
        this._evolutionReviewBadgeTimer = window.setInterval(refresh, 30 * 1000);
};

/**
 * 停止角标轮询并摘掉可见性监听（V-03）。
 * 登出后这个定时器若继续跑，会在未登录状态下反复请求受保护端点。
 */
GLaDOSConsole.prototype.stopEvolutionReviewBadgeRefresh = function () {
        if (this._evolutionReviewBadgeTimer) {
            window.clearInterval(this._evolutionReviewBadgeTimer);
            this._evolutionReviewBadgeTimer = null;
        }
        if (this._evolutionReviewBadgeVisibilityHandler) {
            document.removeEventListener('visibilitychange', this._evolutionReviewBadgeVisibilityHandler);
            this._evolutionReviewBadgeVisibilityHandler = null;
        }
        this._evolutionReviewBadgeRequest = null;
};

GLaDOSConsole.prototype.loadInitialPage = function () {
        const page = (window.location.hash.slice(1).split('?')[0] || 'chat');
        const loading = this.navigateTo(page, false);
        // 深链 #chat?session=&expert= 兼容跳转（§12.5）
        if (page === 'chat' && window.location.hash.includes('?')) {
            Promise.resolve(loading).then(() => this.applyChatHashParams());
        }
        if (typeof this.initEmbeddedGuide === 'function') {
            Promise.resolve(loading).then(() => this.initEmbeddedGuide());
        }
        if (typeof this.initPageGuide === 'function') {
            Promise.resolve(loading).then(() => this.initPageGuide());
        }
        this.startEvolutionReviewBadgeRefresh();
        return loading;
};

GLaDOSConsole.prototype.loadPageData = function (page) {
        switch (page) {
            case 'chat': this.loadChatHistory(); this.loadChatSessions(); this.startTurnStatusRefresh(); break;
            case 'channels': this.loadChannels(); break;
            case 'sessions': this.loadSessions(); break;
            case 'cron': this.loadCronJobs(); break;
            case 'workspace': this.loadWorkspaceFiles(); break;
            case 'skills': this.loadSkills(); break;
            case 'skill-marketplace': this.loadSkillMarketplace(); break;
            case 'mcp': this.loadMcpServers(); break;
            case 'knowledge-base': this.loadKnowledgeBasePage(); break;
            case 'web-tools': this.loadWebToolsPage(); break;
            case 'models': this.loadProviders().then(() => this.loadCurrentModel()); break;
            case 'model-management': this.loadModelManagement(); break;
            case 'environments': this.loadAgentConfig(); break;
            case 'token-usage': this.loadTokenUsage(); break;
            case 'security-audit': this.loadSecurityAuditPage(); break;
            case 'dreams': this.loadDreamsPage(); break;
            case 'collaboration': this.loadCollaborations(); break;
            case 'agents': this.loadAgents(); break;
            case 'teams': this.loadTeams(); break;
            case 'team-deployment': this.loadTeamDeployment(); break;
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
        // 上一个弹窗可能注册过关闭守卫（如知识库批量入库队列）。#modal 是单例，
        // 守卫若不在这里清掉，就会拦住下一个弹窗的 X / 遮罩关闭，用户被永久困住。
        this._modalCloseGuard = null;
        document.getElementById('modalTitle').textContent = title;
        const modalBody = document.getElementById('modalBody');
        const modalConfirm = document.getElementById('modalConfirm');
        const modalCancel = document.getElementById('modalCancel');
        modalBody.className = 'modal-body';
        modalBody.innerHTML = content;
        modalConfirm.className = 'btn btn-primary';
        modalCancel.className = 'btn btn-secondary';
        // 单例 #modal：复位上一个弹窗可能留下的置灰状态（如校验未通过时被取消关闭）。
        modalConfirm.disabled = false;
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

        this._lastFocusedElement = document.activeElement;
        clearTimeout(this._modalCloseTimer);
        modal.classList.remove('is-closing');
        modal.classList.add('active');
        modal.setAttribute('aria-hidden', 'false');
        const firstField = modal.querySelector('input:not([disabled]), select:not([disabled]), textarea:not([disabled])');
        (firstField || document.getElementById('modalClose') || document.getElementById('modalCancel'))?.focus();
};

/**
 * 关闭弹窗。
 *
 * @param {boolean} [force] 传 true 表示强制关闭，跳过 _modalCloseGuard。只有"用户已经
 *        明确同意离开"的路径（如批量入库里的「停止并关闭」）才应传 true。
 *
 * 关闭守卫（_modalCloseGuard）存在的理由：#modal 是单例，X / 遮罩点击 / 取消按钮都直接
 * 走 hideModal。当弹窗里有一个正在跑的串行任务（例如知识库批量入库队列）时，一次误点遮罩
 * 就会把弹窗内容换成下一个弹窗、销毁列表 DOM，而任务仍在后台继续写向量库——结果既看不到
 * 也无法核对。守卫让弹窗有机会说"现在不能关，请先停止"。
 *
 * 守卫契约：注册的函数无参数；返回严格等于 true 才允许关闭，其它返回值（含 undefined）
 * 一律视为拒绝关闭，hideModal 立即返回、不做任何清理。守卫抛异常时不把用户困住：记录日志
 * 后按"允许关闭"处理。守卫在 showModal 与每次成功关闭后都会被清空，不会泄漏到下一个弹窗。
 */
GLaDOSConsole.prototype.hideModal = function (force) {
        const modal = document.getElementById('modal');
        if (!modal || !modal.classList.contains('active')) return;

        if (force !== true) {
            const guard = this._modalCloseGuard;
            if (guard) {
                let allowed = false;
                try {
                    allowed = (guard() === true);
                } catch (error) {
                    GLaDOSLogger.warn('Modal close guard failed:', error);
                    allowed = true;
                }
                if (!allowed) return;
            }
        }
        this._modalCloseGuard = null;

        // 业务弹窗可注册关闭钩子。问询弹窗用它把 X、遮罩和 Escape
        // 关闭转换成后端取消，避免 Agent 在用户离开后继续执行。
        const modalDismissHandler = this._modalDismissHandler;
        this._modalDismissHandler = null;
        if (modalDismissHandler) {
            try { modalDismissHandler(); } catch (error) {
                GLaDOSLogger.warn('Modal dismiss handler failed:', error);
            }
        }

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
            modal.setAttribute('aria-hidden', 'true');
            modal.dataset.modalKind = '';
            var mc = modal.querySelector('.modal-content');
            if (mc) mc.classList.remove('modal-lg');
            if (this._lastFocusedElement && typeof this._lastFocusedElement.focus === 'function') {
                this._lastFocusedElement.focus();
            }
            this._lastFocusedElement = null;
        };

        const shouldAnimate = !document.body.classList.contains('dark-theme') &&
            !document.body.classList.contains('low-power') &&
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
    // 可选第三个按钮：用于“保存并离开”这类需要先落盘再执行目标动作的路径。
    const saveText = opts.saveText || '';

    overlay.innerHTML =
        '<div class="modal-content" style="max-width:480px;">' +
        '  <div class="modal-header">' +
        '    <h3>' + (opts.title || '确认') + '</h3>' +
        '    <button class="modal-close">&times;</button>' +
        '  </div>' +
        '  <div class="modal-body">' + (opts.body || '') + '</div>' +
        '  <div class="modal-footer">' +
        '    <button class="btn btn-secondary" id="confirmCancel">' + cancelText + '</button>' +
        (saveText ? '    <button class="btn btn-primary" id="confirmSave">' + saveText + '</button>' : '') +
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
            !document.body.classList.contains('low-power') &&
            !window.matchMedia('(prefers-reduced-motion: reduce)').matches;
        if (shouldAnimate) {
            overlay.classList.add('is-closing');
            setTimeout(() => overlay.remove(), 190);
        } else {
            overlay.remove();
        }
        if (result === 'save' && opts.onSave) opts.onSave();
        else if (result && opts.onConfirm) opts.onConfirm();
        else if (!result && opts.onCancel) opts.onCancel();
    }

    overlay.querySelector('.modal-close').onclick = function () { close(null); };
    overlay.querySelector('#confirmCancel').onclick = function () { close(null); };
    const saveButton = overlay.querySelector('#confirmSave');
    if (saveButton) saveButton.onclick = function () { close('save'); };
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
    let result = text.replace(/file:\/\/\/(?:(?:\.\.\/)*)?(uploads\/[^\s)"'<>]+)/g, '/api/files/$1');
    // 图片语法必须先于行内链接处理：否则 `[alt](file:///…)` 会先被下面那条规则吃掉，
    // 只留下孤立的 `!`，图片语法被破坏后退化成「字面感叹号 + 普通链接」。
    // 工作空间 uploads 下的文件仍走 /api/files 白名单；其余本地图片走 /api/local-file。
    result = result.replace(/!\[([^\]]*)\]\(file:\/\/(\/[^\s)"'<>]+)\)/g, (match, alt, absPath) => {
        const escapedAlt = this.escapeHtml(alt);
        let path;
        try {
            path = decodeURIComponent(new URL('file://' + absPath).pathname);
            if (/^\/[A-Za-z]:\//.test(path) && /Win/i.test(navigator.platform)) path = path.slice(1);
        } catch (_) { return match; }
        const apiFiles = /\.svg$/i.test(path) ? '' : this.getFileUrl(path);
        const src = apiFiles || ('/api/local-file?path=' + encodeURIComponent(path));
        return '<img alt="' + escapedAlt + '" src="' + src + '" class="inline-file-image" '
            + 'style="max-width:100%;border-radius:8px;margin:8px 0;">';
    });
    // AI 回复里的本地文件 markdown 链接（[文字](file:///绝对路径)）→
    // 先转成 sanitize 允许的 # 锚点，由 renderLocalFileLinks 在渲染后再换成可点击元素。
    // 点击时 openWorkspaceLink 会对工作空间外路径提示不可访问（残留 file:// 处理）。
    // 不再跳过含 /uploads/ 的绝对路径：它同样是工作空间内文件，跳过只会留下被 sanitize
    // 删掉 href 的死链。
    result = result.replace(/\[([^\]]*)\]\(file:\/\/(\/[^\s)"'<>]+)\)/g, (match, label, absPath) =>
        '<a href="#open-ws:' + encodeURIComponent(absPath) + '">' + this.escapeHtml(label) + '</a>');
    // 裸文本 file:///...（既非 uploads 附件也非 markdown 链接）统一改写为不可访问提示，
    // 避免渲染成死链或不可点的裸路径。
    result = result.replace(/file:\/\/\/[^\s)"'<>]+/g, '⚠️ 本地文件不可直接访问');
    return result;
};

/** 标记渲染后将 /api/files/ 图片 markdown 语法转为可点击放大的 <img> 标签 */
GLaDOSConsole.prototype.renderFileImages = function (html) {
    if (!html) return html;
    const withImages = html.replace(/!\[([^\]]*)\]\(\/api\/files\/([^)]+)\)/g, (match, alt, path) => {
        const safePath = String(path).split('/').map(encodeURIComponent).join('/');
        const fileUrl = '/api/files/' + safePath;
        return '<img src="' + fileUrl + '" alt="' + this.escapeHtml(alt) + '" class="inline-file-image" '
            + this.actionAttributes('showImageOverlay', [fileUrl]) + ' '
            + 'style="max-width:100%;border-radius:8px;margin:8px 0;cursor:pointer;">';
    });
    return this.renderLocalFileLinks(withImages);
};

/**
 * 渲染后处理：把 rewriteLocalUrls 生成的 `#open-ws:<编码绝对路径>` 锚点
 * 换成可点击元素（data-app-action），交给统一声明式动作委托。
 *
 * <p>必须在 marked.parse + sanitize 之后调用：sanitize 只允许 <a> 保留 href，
 * data-app-action 等属性会被删掉，所以不能提前生成，只能事后替换。</p>
 */
GLaDOSConsole.prototype.renderLocalFileLinks = function (html) {
    if (!html || html.indexOf('open-ws:') === -1) return html;
    return html.replace(/<a href="#open-ws:([^"]+)"[^>]*>([\s\S]*?)<\/a>/g, (match, encoded, label) => {
        let absPath = encoded;
        try { absPath = decodeURIComponent(encoded); } catch (e) { /* 保留原值 */ }
        return '<a href="#" data-app-action="openWorkspaceLink" data-app-args="'
            + this.actionArgsValue([absPath]) + '">' + label + '</a>';
    });
};

/**
 * 把知识库回答正文中的数字引用 [n] 渲染为右上角标。
 *
 * <p>仅当正文含「参考来源」或「本次检索命中的来源」段落时启用，
 * 避免普通回答里自带的 [1] 之类的数组/脚注编号被误判为引用。
 * 代码块、行内代码、链接与已有上标内的编号保持原文。</p>
 */
GLaDOSConsole.prototype.renderKnowledgeCitationRefs = function (html) {
    if (!html) return html;
    if (html.indexOf('参考来源') === -1 && html.indexOf('本次检索命中的来源') === -1) return html;

    const template = document.createElement('template');
    template.innerHTML = html;
    const walker = document.createTreeWalker(template.content, NodeFilter.SHOW_TEXT, {
        acceptNode: (node) => {
            if (!/\[\d{1,2}\]/.test(node.nodeValue || '')) return NodeFilter.FILTER_REJECT;
            const parent = node.parentElement;
            if (parent && parent.closest('code, pre, a, sup, script, style, textarea')) {
                return NodeFilter.FILTER_REJECT;
            }
            return NodeFilter.FILTER_ACCEPT;
        }
    });

    const textNodes = [];
    while (walker.nextNode()) textNodes.push(walker.currentNode);

    textNodes.forEach((node) => {
        const text = node.nodeValue || '';
        const fragment = document.createDocumentFragment();
        const pattern = /\[(\d{1,2})\]/g;
        let lastIndex = 0;
        let match;
        while ((match = pattern.exec(text)) !== null) {
            if (match.index > lastIndex) {
                fragment.appendChild(document.createTextNode(text.slice(lastIndex, match.index)));
            }
            const sup = document.createElement('sup');
            sup.className = 'kb-citation-ref';
            sup.textContent = '[' + match[1] + ']';
            fragment.appendChild(sup);
            lastIndex = match.index + match[0].length;
        }
        if (lastIndex < text.length) {
            fragment.appendChild(document.createTextNode(text.slice(lastIndex)));
        }
        if (node.parentNode) node.parentNode.replaceChild(fragment, node);
    });

    return template.innerHTML;
};

/** 助手正文统一的 Markdown 渲染入口（假定调用方已判断 marked 可用）。 */
GLaDOSConsole.prototype.renderChatMarkdown = function (text, sessionKey = this.chatSessionId) {
    const html = this.renderKnowledgeCitationRefs(
        this.renderFileImages(marked.parse(this.rewriteLocalUrls(text || '')))
    );
    if (!sessionKey || !html.includes('/api/local-file?')) return html;
    const template = document.createElement('template');
    template.innerHTML = html;
    template.content.querySelectorAll('img[src^="/api/local-file?"]').forEach((img) => {
        const url = new URL(img.getAttribute('src'), location.origin);
        url.searchParams.set('sessionKey', sessionKey);
        img.setAttribute('src', url.pathname + url.search);
    });
    return template.innerHTML;
};

/** 获取工作空间根目录绝对路径（带缓存；失败不缓存，允许重试）。 */
GLaDOSConsole.prototype.getWorkspaceRootPath = async function () {
    if (this._workspaceRootPath) return this._workspaceRootPath;
    if (this._workspaceRootPathPromise) return this._workspaceRootPathPromise;
    this._workspaceRootPathPromise = (async () => {
        try {
            const resp = await this.authFetch('/api/config/agent', { cache: 'no-store' });
            if (!resp.ok) return '';
            const config = await resp.json();
            const root = String(config.workspace || config.workspacePath || '').trim();
            if (root) this._workspaceRootPath = root;
            return root;
        } catch (e) {
            this._workspaceRootPathPromise = null; // 失败不缓存，允许下次重试
            GLaDOSLogger.warn('Workspace root path unavailable:', e.message);
            return '';
        }
    })();
    return this._workspaceRootPathPromise;
};

/** 判断绝对路径是否在工作空间内，是则返回相对路径，否则返回 null。 */
GLaDOSConsole.prototype.relativePathWithinWorkspace = function (absPath, root) {
    if (!absPath || !root) return null;
    const p = String(absPath).replace(/\\/g, '/').replace(/^file:\/\/+/i, '').replace(/\/+$/, '');
    const r = String(root).replace(/\\/g, '/').replace(/^file:\/\/+/i, '').replace(/\/+$/, '');
    if (p === r) return '';
    if (p.startsWith(r + '/')) return p.slice(r.length + 1);
    return null;
};

/** 取文件所在目录的绝对路径（用于「在资源管理器中打开」）。 */
GLaDOSConsole.prototype.workspaceParentAbsolute = function (absPath) {
    const norm = String(absPath || '').replace(/\\/g, '/');
    const idx = norm.lastIndexOf('/');
    if (idx <= 0) return '/';
    return norm.slice(0, idx);
};

/** 生成图片/PDF 原始字节预览地址（复用 /api/workspace/raw 白名单路由）。 */
GLaDOSConsole.prototype.workspaceRawUrl = function (absPath) {
    return '/api/workspace/raw?path=' + encodeURIComponent(absPath);
};

/** 在系统资源管理器中打开目录（A 方案：只打开所在目录，不定位、不执行文件）。 */
GLaDOSConsole.prototype.openWorkspaceDirectory = async function (absoluteDirPath) {
    try {
        const resp = await this.authFetch('/api/workspace/open', {
            method: 'POST',
            headers: { 'Content-Type': 'application/json' },
            body: JSON.stringify({ path: absoluteDirPath })
        });
        if (resp.ok) {
            this.showToast('已在资源管理器中打开', 'success');
        } else {
            const d = await resp.json().catch(() => ({}));
            this.showToast('打开失败：' + (d.error || '未知错误'), 'error');
        }
    } catch (e) {
        this.showToast('打开失败：' + e.message, 'error');
    }
};

/**
 * 主对话内的文件预览弹窗（独立于团队产出资源管理器，二者互不耦合）。
 *
 * <p>格式策略：图片/PDF 内联；Markdown 渲染；纯文本 <pre> 转义展示；
 * HTML/SVG 出于安全原因不预览；压缩包/Office/其他二进制给「不支持」提示。
 * 所有文件都保留「📂 在资源管理器中打开」兜底（打开所在目录）。</p>
 */
GLaDOSConsole.prototype.renderWorkspacePreview = function (data, absPath) {
    const isText = data.isText !== false;
    const content = data.content || '';
    const name = data.name || '';
    const ext = (name.split('.').pop() || '').toLowerCase();
    const isMd = ext === 'md' || ext === 'markdown';
    const isImage = ['jpg', 'jpeg', 'png', 'gif', 'webp', 'ico', 'bmp'].indexOf(ext) >= 0;
    const isPdf = ext === 'pdf';
    const isHtmlSvg = ext === 'html' || ext === 'htm' || ext === 'svg';
    const isArchive = ['zip', 'tar', 'gz', 'rar', '7z'].indexOf(ext) >= 0;
    const isOffice = ['doc', 'docx', 'xls', 'xlsx', 'ppt', 'pptx'].indexOf(ext) >= 0;

    const noteStyle = 'padding:40px;text-align:center;color:var(--text-secondary);';
    let previewHtml;
    if (isHtmlSvg) {
        previewHtml = '<p style="' + noteStyle + '">⚠️ 出于安全原因，该格式不支持在线预览。</p>';
    } else if (isImage) {
        previewHtml = '<div class="ws-preview-media">'
            + '<img class="ws-preview-image" src="' + this.escapeHtml(this.workspaceRawUrl(absPath)) + '"'
            + ' alt="' + this.escapeHtml(name) + '"></div>';
    } else if (isPdf) {
        previewHtml = '<iframe class="ws-preview-pdf" src="' + this.escapeHtml(this.workspaceRawUrl(absPath)) + '"'
            + ' title="' + this.escapeHtml(name) + '"></iframe>';
    } else if (!isText) {
        const reason = isArchive ? '压缩包不支持在线预览'
            : (isOffice ? 'Office 文档不支持在线预览' : '该格式不支持在线预览');
        previewHtml = '<p style="' + noteStyle + '">⚠️ ' + reason + '。</p>';
    } else if (isMd && typeof marked !== 'undefined') {
        previewHtml = '<div class="markdown-body" style="max-height:55vh;overflow:auto;padding:12px;'
            + 'background:var(--bg);border:1px solid var(--border);border-radius:6px;">'
            + marked.parse(content) + '</div>';
    } else {
        previewHtml = '<pre style="max-height:55vh;overflow:auto;white-space:pre-wrap;word-break:break-all;'
            + 'font-size:12px;padding:12px;background:var(--bg);border:1px solid var(--border);'
            + 'border-radius:6px;">' + this.escapeHtml(content) + '</pre>';
    }

    const openBtn = '<button class="btn btn-secondary btn-sm" '
        + this.actionAttributes('openWorkspaceDirectory', [this.workspaceParentAbsolute(absPath)])
        + '>📂 在资源管理器中打开</button>';

    const html = '<div>'
        + '<div style="display:flex;justify-content:space-between;align-items:center;margin-bottom:10px;">'
        + '<strong>' + this.escapeHtml(name) + '</strong>'
        + '<div>' + openBtn + '</div></div>'
        + previewHtml + '</div>';

    this.showModal('👁️ ' + this.escapeHtml(name), html, null, '保存', '关闭');
};

/** 读取工作空间文件内容并打开主对话预览弹窗。 */
GLaDOSConsole.prototype.previewWorkspaceFile = async function (absPath) {
    try {
        const resp = await this.authFetch('/api/workspace/content?path=' + encodeURIComponent(absPath));
        const data = await resp.json().catch(() => ({}));
        if (!resp.ok) {
            this.showToast('读取失败：' + (data.error || ''), 'error');
            return;
        }
        this.renderWorkspacePreview(data, absPath);
    } catch (e) {
        this.showToast('读取失败：' + e.message, 'error');
    }
};

/** AI 回复里工作空间内本地文件链接的点击入口。 */
GLaDOSConsole.prototype.openWorkspaceLink = async function (absPath) {
    if (!absPath) return;
    const root = await this.getWorkspaceRootPath();
    if (!root) {
        this.showToast('无法获取工作空间路径，暂时无法打开', 'warning');
        return;
    }
    if (this.relativePathWithinWorkspace(absPath, root) === null) {
        this.showToast('该文件不在工作空间内，无法直接打开', 'warning');
        return;
    }
    await this.previewWorkspaceFile(absPath);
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
        // 问询对话框会整块替换 #modal 的内容，前一个业务弹窗的关闭守卫已无意义；
        // 留着它会让 customConfirm/customPrompt 解析完 Promise 却关不掉弹窗。
        this._modalCloseGuard = null;
        modalTitle.textContent = title;
        modalBody.className = `modal-body app-dialog-body app-dialog-${safeType}`;
        modal.dataset.dialogType = safeType;
        modalConfirm.className = `btn ${safeType === 'warning' || safeType === 'error' ? 'btn-danger' : 'btn-primary'}`;
        modalCancel.className = 'btn btn-secondary';
        // 单例 #modal：上一个业务弹窗可能把确认按钮置灰后被取消关闭，这里复位，避免确认框点不动。
        modalConfirm.disabled = false;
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
 * 全自动模式的风险确认：模式选择时确认，或已启用模式下本轮首次发起任务时确认。
 * 关闭/取消均视为未确认，避免输入已经提交后才阻止任务。
 */
GLaDOSConsole.prototype.showFullAutoRiskDisclosure = function (context = 'selection') {
        const modal = document.getElementById('modal');
        const modalTitle = document.getElementById('modalTitle');
        const modalBody = document.getElementById('modalBody');
        const modalConfirm = document.getElementById('modalConfirm');
        const modalCancel = document.getElementById('modalCancel');
        if (!modal || !modalTitle || !modalBody || !modalConfirm || !modalCancel) return Promise.resolve(false);

        modalTitle.textContent = context === 'turn' ? '开始本轮全自动任务？' : '启用全自动模式前请确认';
        modalBody.className = 'modal-body full-auto-risk-body';
        modal.dataset.modalKind = 'full-auto-risk';
        modal.dataset.dialogType = 'warning';
        modalBody.innerHTML = `
            <div class="full-auto-risk-hero">
                <span class="full-auto-risk-icon" aria-hidden="true">!</span>
                <div><strong>高风险授权模式</strong><p>您已处于全自动模式。</p></div>
            </div>
            <p class="full-auto-risk-lead">AI 及子 Agent 发起的可授权请求将自动放行，不再逐项弹出授权窗口。</p>
            <ul class="full-auto-risk-list">
                <li>可能修改、删除或覆盖文件，造成数据丢失。</li>
                <li>可能执行高影响命令，改变系统或项目状态。</li>
                <li>可能访问网络或向外部服务发送内容，带来隐私和费用风险。</li>
            </ul>
            <p class="full-auto-risk-note">身份校验、完整性及系统级硬闸门仍然生效。请只在你明确承担上述风险时继续。</p>`;
        modalConfirm.className = 'btn btn-danger';
        modalConfirm.textContent = context === 'turn' ? '确认并开始任务' : '确认启用全自动';
        modalCancel.className = 'btn btn-secondary';
        modalCancel.textContent = '取消';
        modalConfirm.style.display = 'block';
        modalCancel.style.display = 'block';

        return new Promise((resolve) => {
            let settled = false;
            const onKeydown = (event) => {
                if (event.key === 'Escape') finish(false);
            };
            const cleanup = () => {
                modalConfirm.onclick = null;
                modalCancel.onclick = null;
                document.removeEventListener('keydown', onKeydown);
            };
            const finish = (value) => {
                if (settled) return;
                settled = true;
                if (this._activeDialog) this._activeDialog = null;
                cleanup();
                resolve(value);
                this.hideModal();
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

// ==================== 生成图卡片与预览（图像生成能力，2.6.x） ====================

/**
 * 判断一条消息图片是否属于"生成图"（需要角标卡片，而不是普通图片）。
 *
 * 判定顺序：有 imageMetas 条目 = 生成图（新旧记录都满足）；否则看路径是否落在
 * 生成图目录；再否则兼容旧记录里没有元数据的内联 data URL。
 * 普通上传图片与文档附件不满足任何一条，不会被误判成生成图。
 */
GLaDOSConsole.prototype.isGeneratedImageReference = function (reference, meta) {
    if (meta) return true;
    const value = String(reference || '');
    if (value.startsWith('data:image')) return true;
    return value.replace(/\\/g, '/').toLowerCase().includes('/uploads/generated-images/');
};

/**
 * 生成图引用 → 可直接放进 src/href 的地址。
 *
 * data URL（旧记录）原样返回；工作空间相对引用交给 getFileUrl 解析为
 * /api/files/...，绝不把 uploads/... 相对路径当作浏览器 URL 使用。
 */
GLaDOSConsole.prototype.generatedImageSrc = function (reference) {
    const value = String(reference || '');
    if (!value) return '';
    if (value.startsWith('data:') || value.startsWith('blob:')) return value;
    return this.getFileUrl(value);
};

/**
 * 构建生成图卡片：图片 + 生成模型角标 + 预估成本 + 预览/下载操作。
 *
 * @param {string} src 已解析的可用地址（data: URL 或 /api/files/...）
 * @param {Object} meta {model, cost}（cost 为 null/undefined 时不展示成本）
 * @param {string} reference 工作空间相对引用，用于推导下载文件名（旧记录可省略）
 * @returns {HTMLElement} 卡片元素（调用方自行挂载）
 */
GLaDOSConsole.prototype.buildGeneratedImageCard = function (src, meta, reference) {
    const card = document.createElement('figure');
    card.className = 'generated-image-card';

    const img = document.createElement('img');
    img.className = 'generated-image';
    img.src = src;
    img.alt = 'AI 生成图片';
    img.loading = 'lazy';
    img.addEventListener('click', () => this.showImagePreview(src));
    card.appendChild(img);

    const bar = document.createElement('figcaption');
    bar.className = 'generated-image-bar';
    const badge = document.createElement('span');
    badge.className = 'generated-image-badge';
    badge.textContent = '🖼 ' + ((meta && meta.model) || 'AI 生成');
    bar.appendChild(badge);
    if (meta && typeof meta.cost === 'number' && meta.cost > 0) {
        const cost = document.createElement('span');
        cost.className = 'generated-image-cost';
        cost.textContent = '预估 ¥' + meta.cost;
        bar.appendChild(cost);
    }
    const actions = document.createElement('span');
    actions.className = 'generated-image-actions';

    const previewBtn = document.createElement('button');
    previewBtn.type = 'button';
    previewBtn.className = 'generated-image-btn';
    previewBtn.textContent = '🔍 预览';
    previewBtn.addEventListener('click', () => this.showImagePreview(src));
    actions.appendChild(previewBtn);

    const downloadLink = document.createElement('a');
    downloadLink.className = 'generated-image-btn';
    downloadLink.textContent = '⬇ 下载';
    downloadLink.href = src;
    downloadLink.download = this.generatedImageFileName(meta, reference);
    actions.appendChild(downloadLink);

    bar.appendChild(actions);
    card.appendChild(bar);
    return card;
};

/**
 * 下载文件名：generated-<模型>-<日期时间>.<扩展名>
 *
 * 扩展名优先取引用文件名（服务端落盘时已按白名单确定），旧 data URL 记录回退到
 * MIME。只使用文件名，不把工作空间路径暴露给用户。
 */
GLaDOSConsole.prototype.generatedImageFileName = function (meta, reference) {
    const value = String(reference || '');
    let ext = '';
    const name = value.split('/').pop() || '';
    const dot = name.lastIndexOf('.');
    if (dot > 0) ext = name.substring(dot + 1).toLowerCase();
    if (!ext) {
        const match = /^data:image\/([a-z0-9.+-]+);/i.exec(value);
        if (match) ext = match[1] === 'jpeg' ? 'jpg' : match[1];
    }
    if (!/^[a-z0-9]+$/.test(ext)) ext = 'png';
    const model = (meta && meta.model) ? String(meta.model).replace(/[^a-zA-Z0-9._-]+/g, '-') : 'image';
    const stamp = new Date().toISOString().replace(/[:T]/g, '-').slice(0, 19);
    return `generated-${model}-${stamp}.${ext}`;
};

/**
 * 图片预览遮罩：放大 / 缩小 / 旋转 / 下载，点击遮罩或 ESC 关闭。
 *
 * @param {string} src 图片地址（data: URL 或 HTTP URL）
 */
GLaDOSConsole.prototype.showImagePreview = function (src) {
    const overlay = document.createElement('div');
    overlay.className = 'image-preview-overlay';

    const toolbar = document.createElement('div');
    toolbar.className = 'image-preview-toolbar';

    const img = document.createElement('img');
    img.className = 'image-preview-img';
    img.src = src;
    img.alt = '图片预览';

    let scale = 1;
    let rotation = 0;
    const applyTransform = () => {
        img.style.transform = `scale(${scale}) rotate(${rotation}deg)`;
    };

    const makeButton = (label, title, handler) => {
        const btn = document.createElement('button');
        btn.type = 'button';
        btn.className = 'image-preview-btn';
        btn.textContent = label;
        btn.title = title;
        btn.addEventListener('click', (event) => {
            event.stopPropagation();
            handler();
        });
        return btn;
    };

    toolbar.appendChild(makeButton('＋', '放大', () => { scale = Math.min(8, scale * 1.25); applyTransform(); }));
    toolbar.appendChild(makeButton('－', '缩小', () => { scale = Math.max(0.2, scale / 1.25); applyTransform(); }));
    toolbar.appendChild(makeButton('⟳', '旋转', () => { rotation = (rotation + 90) % 360; applyTransform(); }));

    const downloadLink = document.createElement('a');
    downloadLink.className = 'image-preview-btn';
    downloadLink.textContent = '⬇';
    downloadLink.title = '下载';
    downloadLink.href = src;
    downloadLink.download = this.generatedImageFileName(src, {});
    downloadLink.addEventListener('click', (event) => event.stopPropagation());
    toolbar.appendChild(downloadLink);

    toolbar.appendChild(makeButton('✕', '关闭', () => {
        document.removeEventListener('keydown', escHandler);
        overlay.remove();
    }));

    const escHandler = (event) => {
        if (event.key === 'Escape') {
            document.removeEventListener('keydown', escHandler);
            overlay.remove();
        }
    };

    overlay.addEventListener('click', () => {
        document.removeEventListener('keydown', escHandler);
        overlay.remove();
    });
    overlay.addEventListener('wheel', (event) => {
        event.preventDefault();
        if (event.deltaY < 0) scale = Math.min(8, scale * 1.15);
        else scale = Math.max(0.2, scale / 1.15);
        applyTransform();
    }, { passive: false });
    overlay.addEventListener('dblclick', (event) => {
        event.stopPropagation();
        scale = 1;
        rotation = 0;
        applyTransform();
    });

    document.addEventListener('keydown', escHandler);
    overlay.appendChild(toolbar);
    overlay.appendChild(img);
    document.body.appendChild(overlay);
};
