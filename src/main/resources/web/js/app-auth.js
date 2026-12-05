// GLaDOS Web Console - Auth Module

GLaDOSConsole.prototype.bindLogout = function () {
        const logoutBtn = document.getElementById('logoutBtn');
        if (logoutBtn) logoutBtn.addEventListener('click', () => this.doLogout());
        const changeBtn = document.getElementById('changePasswordBtn');
        const dialog = document.getElementById('changePasswordDialog');
        const form = document.getElementById('changePasswordForm');
        if (changeBtn && dialog && form) {
            changeBtn.addEventListener('click', () => dialog.showModal());
            document.getElementById('cancelChangePassword')?.addEventListener('click', () => dialog.close());
            form.addEventListener('submit', async (event) => {
                event.preventDefault();
                const currentPassword = document.getElementById('currentAccountPassword').value;
                const newPassword = document.getElementById('newAccountPassword').value;
                const confirmPassword = document.getElementById('confirmAccountPassword').value;
                const error = document.getElementById('changePasswordError');
                error.hidden = true;
                if (newPassword !== confirmPassword) {
                    error.textContent = '两次输入的新密码不一致'; error.hidden = false; return;
                }
                const submit = form.querySelector('[type="submit"]');
                submit.disabled = true;
                try {
                    const response = await this.authFetch('/api/auth/password', {
                        method: 'POST', headers: { 'Content-Type': 'application/json' },
                        body: JSON.stringify({ currentPassword, newPassword })
                    });
                    const data = await response.json();
                    if (!response.ok) throw new Error(data.error || '密码修改失败');
                    dialog.close();
                    form.reset();
                    this.clearSessionState({ wipePageContent: true });
                    this.showLoginOverlay();
                    const loginError = document.getElementById('loginError');
                    if (loginError) { loginError.textContent = '密码已修改，请使用新密码登录'; loginError.style.display = 'block'; }
                } catch (err) {
                    error.textContent = err.message || '密码修改失败'; error.hidden = false;
                } finally { submit.disabled = false; }
            });
        }
};

GLaDOSConsole.prototype.bindLogin = function () {
        const loginBtn = document.getElementById('loginBtn');
        const usernameInput = document.getElementById('loginUsername');
        const passwordInput = document.getElementById('loginPassword');
        
        loginBtn.addEventListener('click', () => this.doLogin());
        
        passwordInput.addEventListener('keydown', (e) => {
            if (e.key === 'Enter') this.doLogin();
        });
        usernameInput.addEventListener('keydown', (e) => {
            if (e.key === 'Enter') passwordInput.focus();
        });
};

GLaDOSConsole.prototype.checkAuthAndInit = async function () {
        try {
            const response = await this.authFetch('/api/auth/check');
            if (response.ok) {
                const data = await response.json();
                this.currentUsername = typeof data.username === 'string' && data.username.trim()
                    ? data.username.trim() : 'owner';
                if (data.authEnabled === false) {
                    // 认证未启用，直接进入；隐藏退出按钮
                    const lb = document.getElementById('logoutBtn');
                    if (lb) lb.style.display = 'none';
                    const cp = document.getElementById('changePasswordBtn'); if (cp) cp.style.display = 'none';
                    this.hideLoginOverlay();
                    await this.loadMarketplaceMode();
                    this.loadInitialPage();
                    return;
                }
                // token 有效
                const lb = document.getElementById('logoutBtn');
                if (lb) lb.style.display = '';
                const cp = document.getElementById('changePasswordBtn'); if (cp) cp.style.display = '';
                this.hideLoginOverlay();
                await this.loadMarketplaceMode();
                this.loadInitialPage();
            } else {
                // 需要登录
                this.showLoginOverlay();
            }
        } catch (error) {
            // 服务不可达时不能把未认证界面暴露为已登录状态。
            this.showLoginOverlay();
            const errorDiv = document.getElementById('loginError');
            if (errorDiv) {
                errorDiv.textContent = '无法连接到服务，请检查服务是否正在运行';
                errorDiv.style.display = 'block';
            }
        }
};

GLaDOSConsole.prototype.loadMarketplaceMode = async function () {
    try {
        const response = await this.authFetch('/api/config/agent');
        if (!response.ok) return;
        const config = await response.json();
        this.applyMarketplaceMode(config.marketSelection === 'clawhub' ? 'clawhub' : 'custom');
    } catch (error) {
        GLaDOSLogger.warn('Failed to load marketplace mode:', error);
    }
};

GLaDOSConsole.prototype.doLogin = async function () {
        const username = document.getElementById('loginUsername').value.trim();
        const password = document.getElementById('loginPassword').value;
        const errorDiv = document.getElementById('loginError');
        
        if (!username || !password) {
            errorDiv.textContent = '请输入用户名和密码';
            errorDiv.style.display = 'block';
            return;
        }
        
        try {
            const response = await fetch('/api/auth/login', {
                method: 'POST',
                headers: { 'Content-Type': 'application/json' },
                credentials: 'same-origin',
                body: JSON.stringify({ username, password })
            });
            
            const data = await response.json();
            
            if (response.ok && data.success) {
                this.currentUsername = typeof data.username === 'string' && data.username.trim()
                    ? data.username.trim() : username;
                // 新会话开始：允许下一次 401 再触发一次清理。
                this._sessionCleared = false;
                errorDiv.style.display = 'none';
                const logoutBtn = document.getElementById('logoutBtn');
                if (logoutBtn) logoutBtn.style.display = '';
                const cp = document.getElementById('changePasswordBtn'); if (cp) cp.style.display = '';
                this.hideLoginOverlay();
                await this.loadMarketplaceMode();
                this.loadInitialPage();
            } else {
                errorDiv.textContent = data.error || '用户名或密码错误';
                errorDiv.style.display = 'block';
                document.getElementById('loginPassword').value = '';
                document.getElementById('loginPassword').focus();
            }
        } catch (error) {
            errorDiv.textContent = '连接失败，请重试';
            errorDiv.style.display = 'block';
        }
};

GLaDOSConsole.prototype.showLoginOverlay = function () {
        document.body.classList.remove('auth-pending');
        document.body.classList.add('auth-required');
        const overlay = document.getElementById('loginOverlay');
        clearTimeout(this._loginOverlayCloseTimer);
        overlay.classList.remove('is-closing');
        overlay.classList.add('active');
        setTimeout(() => document.getElementById('loginUsername').focus(), 100);
};

GLaDOSConsole.prototype.hideLoginOverlay = function () {
        const overlay = document.getElementById('loginOverlay');
        const finishClose = () => {
            overlay.classList.remove('active', 'is-closing');
            document.body.classList.remove('auth-pending', 'auth-required');
        };
        const shouldAnimate = !document.body.classList.contains('dark-theme') &&
            !document.body.classList.contains('low-power') &&
            !window.matchMedia('(prefers-reduced-motion: reduce)').matches;
        if (!shouldAnimate) {
            finishClose();
            return;
        }

        overlay.classList.add('is-closing');
        this._loginOverlayCloseTimer = setTimeout(finishClose, 180);
};

GLaDOSConsole.prototype.bindThemeToggle = function () {
        const themeToggle = document.getElementById('themeToggle');
        if (!themeToggle || themeToggle.dataset.appearanceBound === 'true') return;
        themeToggle.dataset.appearanceBound = 'true';
        themeToggle.addEventListener('click', () => this.toggleAppearancePanel());

        document.getElementById('appearancePanelClose')?.addEventListener('click', () => {
            this.closeAppearancePanel(true);
        });
        document.querySelectorAll('[data-appearance-scheme]').forEach(button => {
            button.addEventListener('click', () => this.setAppearanceColorScheme(button.dataset.appearanceScheme));
        });
        // 只绑定面板内的档位按钮：html/body 也带 data-luxury-level，
        // 全局选择器会让任意点击冒泡成 setLuxuryLevel 并重置开关状态。
        document.querySelectorAll('.appearance-luxury-option[data-luxury-level]').forEach(button => {
            button.addEventListener('click', () => this.setLuxuryLevel(button.dataset.luxuryLevel));
        });
        document.getElementById('minimalAppearanceToggle')?.addEventListener('change', event => {
            this.setMinimalAppearance(event.target.checked);
        });
        document.addEventListener('click', event => {
            const panel = document.getElementById('appearancePanel');
            if (!panel || panel.hidden) return;
            const control = document.querySelector('.appearance-control');
            if (control && !control.contains(event.target)) this.closeAppearancePanel(false);
        });
        document.addEventListener('keydown', event => {
            if (event.key === 'Escape' && !document.getElementById('appearancePanel')?.hidden) {
                event.preventDefault();
                this.closeAppearancePanel(true);
            }
        });
};

GLaDOSConsole.prototype.bindLoginThemeToggle = function () {
        const loginThemeToggle = document.getElementById('loginThemeToggle');
        if (loginThemeToggle) {
            loginThemeToggle.addEventListener('click', () => this.toggleTheme());
        }
};

/**
 * 外观配置：配色方案 system/light/dark 与极简外观独立保存。
 * 旧的 glados_theme 值只用于一次性迁移，避免升级后改变已有用户的观感。
 */
GLaDOSConsole.prototype.normalizeAppearanceConfig = function (value) {
        if (!value || typeof value !== 'object') return null;
        const colorScheme = ['system', 'light', 'dark'].includes(value.colorScheme)
            ? value.colorScheme : null;
        if (!colorScheme || typeof value.minimalAppearance !== 'boolean') return null;
        // 效果强度仅作用于亮色非极简外观；旧配置缺字段按 standard 处理，无感升级。
        const luxuryLevel = ['restrained', 'standard', 'opulent'].includes(value.luxuryLevel)
            ? value.luxuryLevel : 'standard';
        return { version: 2, colorScheme, minimalAppearance: value.minimalAppearance, luxuryLevel };
};

GLaDOSConsole.prototype.getDefaultAppearanceConfig = function () {
        return { version: 2, colorScheme: 'system', minimalAppearance: false, luxuryLevel: 'standard' };
};

GLaDOSConsole.prototype.readAppearanceConfig = function () {
        // 新格式读取/解析与旧 glados_theme 迁移分步处理：新 JSON 语法错误
        // 不能吞掉有效的旧值，必须继续尝试旧值后再回退默认。
        let saved = null;
        try {
            saved = localStorage.getItem('glados_appearance');
        } catch (error) {
            GLaDOSLogger.warn('Failed to read appearance preference:', error.message);
        }
        if (saved) {
            let parsed = null;
            try {
                parsed = this.normalizeAppearanceConfig(JSON.parse(saved));
            } catch (error) {
                GLaDOSLogger.warn('Failed to parse appearance preference:', error.message);
            }
            if (parsed) return { config: parsed, migrated: false };
        }
        try {
            const legacy = localStorage.getItem('glados_theme');
            if (legacy === 'light') return { config: { version: 2, colorScheme: 'light', minimalAppearance: false }, migrated: true };
            if (legacy === 'dark') return { config: { version: 2, colorScheme: 'dark', minimalAppearance: false }, migrated: true };
            if (legacy === 'minimal') return { config: { version: 2, colorScheme: 'light', minimalAppearance: true }, migrated: true };
        } catch (error) {
            GLaDOSLogger.warn('Failed to read legacy theme preference:', error.message);
        }
        return { config: this.getDefaultAppearanceConfig(), migrated: false };
};

GLaDOSConsole.prototype.getSystemColorScheme = function () {
        try {
            return window.matchMedia && window.matchMedia('(prefers-color-scheme: dark)').matches
                ? 'dark' : 'light';
        } catch (_) {
            return 'light';
        }
};

GLaDOSConsole.prototype.resolveAppearance = function (config) {
        return config.colorScheme === 'system' ? this.getSystemColorScheme() : config.colorScheme;
};

GLaDOSConsole.prototype.persistAppearanceConfig = function (config) {
        try {
            localStorage.setItem('glados_appearance', JSON.stringify(config));
            return true;
        } catch (error) {
            GLaDOSLogger.warn('Failed to persist appearance preference:', error.message);
            return false;
        }
};

GLaDOSConsole.prototype.applyAppearance = function (value, options = {}) {
        const config = this.normalizeAppearanceConfig(value) || this.getDefaultAppearanceConfig();
        const resolved = this.resolveAppearance(config);
        const body = document.body;
        const root = document.documentElement;
        [body, root].forEach(element => {
            if (!element) return;
            element.classList.toggle('dark-theme', resolved === 'dark');
            element.classList.toggle('minimal-mode', config.minimalAppearance);
            // low-power is now an appearance choice, not an automatic dark-theme side effect.
            element.classList.toggle('low-power', config.minimalAppearance);
            element.dataset.colorScheme = resolved;
            element.dataset.minimalAppearance = String(config.minimalAppearance);
            element.dataset.luxuryLevel = config.luxuryLevel;
        });
        this._appearanceConfig = config;
        if (options.persist) {
            const persisted = this.persistAppearanceConfig(config);
            if (!persisted && typeof this.showToast === 'function') {
                this.showToast('外观已应用，但本次无法保存偏好', 'warning');
            }
        }
        this.updateThemeUI(config);
        if (typeof app !== 'undefined' && app.updateMermaidTheme) app.updateMermaidTheme();
        return resolved;
};

GLaDOSConsole.prototype.bindAppearanceSystemListener = function () {
        if (this._appearanceSystemListenerBound) return;
        this._appearanceSystemListenerBound = true;
        try {
            this._appearanceMediaQuery = window.matchMedia('(prefers-color-scheme: dark)');
            this._appearanceMediaHandler = () => {
                if (this._appearanceConfig?.colorScheme === 'system') this.applyAppearance(this._appearanceConfig);
            };
            if (this._appearanceMediaQuery.addEventListener) {
                this._appearanceMediaQuery.addEventListener('change', this._appearanceMediaHandler);
            } else if (this._appearanceMediaQuery.addListener) {
                this._appearanceMediaQuery.addListener(this._appearanceMediaHandler);
            }
        } catch (_) {
            this._appearanceMediaQuery = null;
        }
        this._appearanceStorageHandler = event => {
            if (event.key !== 'glados_appearance' || !event.newValue) return;
            try {
                const next = this.normalizeAppearanceConfig(JSON.parse(event.newValue));
                if (next) this.applyAppearance(next);
            } catch (_) { /* ignore malformed cross-tab values */ }
        };
        window.addEventListener('storage', this._appearanceStorageHandler);
        this._appearanceVisibilityHandler = () => {
            // 后台标签暂停非必要的环境动画（CSS 侧用 .tab-hidden 设 animation-play-state）。
            document.documentElement.classList.toggle('tab-hidden', document.visibilityState !== 'visible');
            if (document.visibilityState === 'visible' && this._appearanceConfig?.colorScheme === 'system') {
                this.applyAppearance(this._appearanceConfig);
            }
        };
        document.addEventListener('visibilitychange', this._appearanceVisibilityHandler);
};

GLaDOSConsole.prototype.toggleAppearancePanel = function () {
        const panel = document.getElementById('appearancePanel');
        const toggle = document.getElementById('themeToggle');
        if (!panel || !toggle) return;
        const open = panel.hidden;
        panel.hidden = !open;
        toggle.setAttribute('aria-expanded', String(open));
        if (open) {
            panel.querySelector('[data-appearance-scheme][aria-checked="true"]')?.focus();
        }
};

GLaDOSConsole.prototype.closeAppearancePanel = function (returnFocus) {
        const panel = document.getElementById('appearancePanel');
        const toggle = document.getElementById('themeToggle');
        if (!panel || panel.hidden) return;
        panel.hidden = true;
        toggle?.setAttribute('aria-expanded', 'false');
        if (returnFocus && document.activeElement?.closest('#appearancePanel')) toggle?.focus();
};

GLaDOSConsole.prototype.setAppearanceConfig = function (next) {
        const current = this._appearanceConfig || this.getDefaultAppearanceConfig();
        this.applyAppearance({ ...current, ...next, version: 2 }, { persist: true });
};

GLaDOSConsole.prototype.setAppearanceColorScheme = function (colorScheme) {
        if (!['system', 'light', 'dark'].includes(colorScheme)) return;
        this.setAppearanceConfig({ colorScheme });
};

GLaDOSConsole.prototype.setMinimalAppearance = function (enabled) {
        this.setAppearanceConfig({ minimalAppearance: Boolean(enabled) });
};

GLaDOSConsole.prototype.setLuxuryLevel = function (level) {
        if (!['restrained', 'standard', 'opulent'].includes(level)) return;
        this.setAppearanceConfig({ luxuryLevel: level });
};

// Compatibility for existing callers and old settings links.
GLaDOSConsole.prototype.getThemeMode = function () {
        if (this._appearanceConfig?.minimalAppearance) return 'minimal';
        return this.resolveAppearance(this._appearanceConfig || this.getDefaultAppearanceConfig());
};

GLaDOSConsole.prototype.applyThemeMode = function (mode) {
        // 旧入口不重置效果强度：沿用当前档位，避免切换主题时悄悄回到标准。
        const luxuryLevel = this._appearanceConfig?.luxuryLevel || 'standard';
        const config = mode === 'minimal'
            ? { version: 2, colorScheme: 'light', minimalAppearance: true, luxuryLevel }
            : { version: 2, colorScheme: mode === 'dark' ? 'dark' : 'light', minimalAppearance: false, luxuryLevel };
        this.applyAppearance(config);
};

GLaDOSConsole.prototype.setTheme = function (mode) {
        if (!['light', 'dark', 'minimal'].includes(mode)) mode = 'light';
        const luxuryLevel = this._appearanceConfig?.luxuryLevel || 'standard';
        this.applyAppearance(mode === 'minimal'
            ? { version: 2, colorScheme: 'light', minimalAppearance: true, luxuryLevel }
            : { version: 2, colorScheme: mode, minimalAppearance: false, luxuryLevel }, { persist: true });
};

GLaDOSConsole.prototype.toggleTheme = function () {
        const current = this._appearanceConfig || this.getDefaultAppearanceConfig();
        const order = ['system', 'light', 'dark'];
        const next = order[(order.indexOf(current.colorScheme) + 1) % order.length];
        this.setAppearanceColorScheme(next);
};

GLaDOSConsole.prototype.updateThemeUI = function (value) {
        const config = typeof value === 'string'
            ? (this.normalizeAppearanceConfig(value === 'minimal'
                ? { version: 2, colorScheme: 'light', minimalAppearance: true }
                : { version: 2, colorScheme: value === 'dark' ? 'dark' : 'light', minimalAppearance: false })
                || this.getDefaultAppearanceConfig())
            : (this.normalizeAppearanceConfig(value) || this.getDefaultAppearanceConfig());
        const toggleBtn = document.getElementById('themeToggle');
        const loginThemeToggle = document.getElementById('loginThemeToggle');
        const resolved = this.resolveAppearance(config);
        if (toggleBtn) {
            const icon = toggleBtn.querySelector('.appearance-toggle-icon');
            if (icon) icon.textContent = resolved === 'dark' ? '☾' : '☼';
            toggleBtn.setAttribute('aria-label', '外观设置');
            toggleBtn.title = '外观设置';
        }
        if (loginThemeToggle) loginThemeToggle.textContent = resolved === 'dark' ? '☀' : '☾';
        document.querySelectorAll('[data-appearance-scheme]').forEach(button => {
            const selected = button.dataset.appearanceScheme === config.colorScheme;
            button.setAttribute('aria-checked', String(selected));
        });
        const systemStatus = document.getElementById('appearanceSystemStatus');
        if (systemStatus) {
            systemStatus.hidden = config.colorScheme !== 'system';
            systemStatus.textContent = `当前系统：${this.getSystemColorScheme() === 'dark' ? '暗色' : '亮色'}`;
        }
        const minimalToggle = document.getElementById('minimalAppearanceToggle');
        if (minimalToggle) minimalToggle.checked = config.minimalAppearance;
        // 效果强度只在「亮色 + 非极简」时显示（实际外观为暗色或极简即整组隐藏）。
        const luxurySetting = document.getElementById('appearanceLuxurySetting');
        if (luxurySetting) {
            luxurySetting.hidden = !(resolved === 'light' && config.minimalAppearance === false);
            luxurySetting.querySelectorAll('[data-luxury-level]').forEach(button => {
                button.setAttribute('aria-checked', String(button.dataset.luxuryLevel === config.luxuryLevel));
            });
        }
        // 保留旧设置页选择器的同步能力，页面本身不再提供第二个主题入口。
        const uiModeSelect = document.getElementById('cfgUIMode');
        if (uiModeSelect) uiModeSelect.value = config.minimalAppearance ? 'minimal' : resolved;
        this.updateBrandTheme(resolved);
};

GLaDOSConsole.prototype.loadThemePreference = function () {
        const loaded = this.readAppearanceConfig();
        this.applyAppearance(loaded.config, { persist: loaded.migrated });
        this.bindAppearanceSystemListener();
};

GLaDOSConsole.prototype.updateBrandTheme = function (mode) {
        var favicon = document.getElementById('themeFavicon');
        if (favicon) {
            var faviconPath = mode === 'dark' ? '/img/glados-logo.png' : '/img/glados-logo-light.png';
            favicon.href = faviconPath + '?v=20260821a';
        }
};

    /**
     * 带认证的 fetch 封装。浏览器会话通过 HttpOnly Cookie 自动附带；
     * 修改请求携带与服务端会话绑定的 CSRF header，收到 401 时弹出登录弹窗。
     * options.timeoutMs 提供后可避免请求永久挂起，让加载遮罩能正常收尾。
     * options.signal 允许调用方主动取消；取消与超时是两回事，必须区分，
     * 否则页面切换取消在途请求时会弹出“请求超时”这种误导性提示。
     */
GLaDOSConsole.prototype.authFetch = async function (url, options = {}) {
        const requestOptions = { ...options, headers: new Headers(options.headers || {}) };
        requestOptions.credentials = options.credentials || 'same-origin';
        const method = (requestOptions.method || 'GET').toUpperCase();
        if (['POST', 'PUT', 'PATCH', 'DELETE'].includes(method)) {
            const csrfToken = this.readCookie('glados_csrf');
            if (csrfToken) {
                requestOptions.headers.set('X-CSRF-Token', csrfToken);
            }
        }
        const timeoutMs = options.timeoutMs;
        const callerSignal = options.signal || null;
        let controller = null;
        let timer = null;
        if (timeoutMs) {
            controller = new AbortController();
            timer = setTimeout(() => controller.abort(), timeoutMs);
        }
        requestOptions.signal = GLaDOSConsole.combineSignals(callerSignal, controller && controller.signal);
        try {
            const response = await fetch(url, requestOptions);
            if (controller && timer) clearTimeout(timer);
            if (response.status === 401) {
                // 会话已失效：与主动登出同样收尾，否则已失效的连接会继续
                // 收数据、轮询会继续打受保护端点，旧内容也留在登录层背后。
                this.handleSessionExpired();
            }
            return response;
        } catch (error) {
            if (controller && timer) clearTimeout(timer);
            if (error && error.name === 'AbortError') {
                // 调用方主动取消优先判定：它不该被报成超时，也不该弹任何提示。
                if (callerSignal && callerSignal.aborted) {
                    throw GLaDOSConsole.requestCancelledError();
                }
                throw new Error(`请求超时（超过 ${Math.round(timeoutMs / 1000)} 秒未响应）`);
            }
            if (!options.suppressNetworkError && this.showToast) {
                this.showToast('网络连接失败，请检查服务状态后重试', 'error');
            }
            throw error;
        }
};

/**
 * 合并多个 AbortSignal：任一触发即中止。
 * AbortSignal.any 在旧浏览器缺失时退回手动串联，语义等价。
 */
GLaDOSConsole.combineSignals = function (...signals) {
    const active = signals.filter(Boolean);
    if (active.length === 0) return undefined;
    if (active.length === 1) return active[0];
    if (typeof AbortSignal !== 'undefined' && typeof AbortSignal.any === 'function') {
        return AbortSignal.any(active);
    }
    const controller = new AbortController();
    const abort = () => controller.abort();
    for (const signal of active) {
        if (signal.aborted) { controller.abort(); break; }
        signal.addEventListener('abort', abort, { once: true });
    }
    return controller.signal;
};

/** 主动取消请求时抛出的错误；调用方据此静默处理，不当成失败展示。 */
GLaDOSConsole.requestCancelledError = function () {
    const error = new Error('请求已取消');
    error.name = 'RequestCancelledError';
    error.cancelled = true;
    return error;
};

/** 判断错误是否为调用方主动取消。 */
GLaDOSConsole.isCancellation = function (error) {
    return Boolean(error && (error.cancelled === true || error.name === 'RequestCancelledError'));
};

GLaDOSConsole.prototype.readCookie = function (name) {
        const prefix = name + '=';
        for (const cookie of document.cookie.split(';')) {
            const item = cookie.trim();
            if (item.startsWith(prefix)) return item.substring(prefix.length);
        }
        return null;
};

/**
 * 退出登录：撤销服务端会话、断开浏览器侧连接、清理会话缓存，再回到登录页。
 *
 * <p>顺序不能颠倒：先断连接再清数据。否则已经发出的响应回来时，还会往刚清空的
 * DOM 里写内容——登录页背后仍然能看到上一个用户的数据。</p>
 */
GLaDOSConsole.prototype.doLogout = async function () {
        try {
            await this.authFetch('/api/auth/logout', { method: 'DELETE', suppressNetworkError: true });
        } catch (e) {
            // 服务端不可达时仍回到登录页；服务恢复后旧会话会按服务端 TTL 失效。
        }
        this.clearSessionState({ wipePageContent: true });
        this.showLoginOverlay();
};

/**
 * 清理浏览器侧的会话状态（V-03）。
 *
 * <p>登出后这些内容都不该继续留在页面或本地存储里：轮询定时器、
 * 在途请求、聊天流、内存中的会话/审计/市场缓存，以及写入 localStorage 的
 * 会话标识、标题、重命名、星标与置顶。主题外观属于设备偏好，保留。</p>
 *
 * @param {object} [options]
 * @param {boolean} [options.wipePageContent] 是否清空当前页面 DOM。
 *        仅在用户主动登出时为 true：401 是"操作进行中被判定失效"，
 *        此时清空容器会把页面自己的失败提示一起抹掉，用户看不到任何反馈。
 */
GLaDOSConsole.prototype.clearSessionState = function (options = {}) {
        // 1) 停掉所有轮询，避免未登录状态下继续请求受保护端点
        if (typeof this.stopAllPollers === 'function') this.stopAllPollers();
        // 2) 断开在途请求与聊天流，过期连接不再继续收数据
        if (typeof this.cancelAllRequests === 'function') this.cancelAllRequests();
        // 3) 清内存缓存：会话、审计时间线、市场首屏、BOT 上下文
        this.allSessions = [];
        this.sessionPreferences = new Map();
        this.currentActiveModel = null;
        this.botChannelContext = null;
        this._securityAuditGroupedGroups = null;
        this._securityAuditDetailEvents = null;
        this.marketplaceFirstScreenCache = null;
        this.marketplaceSkills = null;
        this.marketplaceFilteredSkills = null;
        this.teamDeploymentState = null;
        this.providers = null;
        this.models = null;
        this.allAgents = null;
        this.allSkills = null;
        this._selectedTeamId = null;
        this._teamMemberIds = null;
        // 登出/切身份：清空用户级安全选择与审计状态缓存（每团队选择不跨身份残留）
        this._teamSecuritySelections = null;
        this._teamSecurityFullAutoConfirmed = false;
        this._chatSecuritySelection = null;
        this._chatSecurityFullAutoConfirmed = false;
        this._chatAuditAiConfig = null;
        // 4) 清 DOM：聊天记录属于最敏感的内容，任何情况下都要清掉。
        //    整个页面容器只在主动登出时清，否则会连页面自己的失败提示一起抹掉。
        const wipeTargets = options.wipePageContent
            ? ['chatMessages', 'chatSessionList', 'dynamic-pages-container']
            : ['chatMessages'];
        wipeTargets.forEach(id => {
            const el = document.getElementById(id);
            if (el) el.innerHTML = '';
        });
        // 5) 清本地存储中的会话相关键（保留 glados_appearance / glados_theme）
        try {
            const drop = [];
            for (let i = 0; i < localStorage.length; i++) {
                const key = localStorage.key(i);
                if (!key) continue;
                if (key === 'glados_chat_session'
                    || key.startsWith('glados_title_')
                    || key.startsWith('glados_rename_')
                    || key.startsWith('glados_star_')
                    || key.startsWith('glados_pin_')) {
                    drop.push(key);
                }
            }
            drop.forEach(key => localStorage.removeItem(key));
        } catch (error) {
            GLaDOSLogger.warn('Failed to clear session storage:', error && error.message);
        }
        this.chatSessionId = 'web:default';
        this.activeChatSessionId = null;
        this._sessionCleared = true;
};

/**
 * 会话失效（401）时的收尾。
 *
 * <p>并发请求会同时收到 401，这里只清理一次：重复清理虽然幂等，但会在
 * 一次页面加载里反复遍历 localStorage 与取消请求表。</p>
 *
 * <p>不清空页面容器——用户正在操作的那一页需要自己显示"未登录/保存失败"，
 * 抹掉容器会让登录层背后变成空白，用户得不到任何反馈。</p>
 */
GLaDOSConsole.prototype.handleSessionExpired = function () {
        if (!this._sessionCleared) this.clearSessionState();
        this.showLoginOverlay();
};
