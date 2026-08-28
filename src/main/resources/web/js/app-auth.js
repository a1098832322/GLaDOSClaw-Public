// GLaDOS Web Console - Auth Module

GLaDOSConsole.prototype.bindLogout = function () {
        const logoutBtn = document.getElementById('logoutBtn');
        if (logoutBtn) {
            logoutBtn.addEventListener('click', () => this.doLogout());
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
                if (data.authEnabled === false) {
                    // 认证未启用，直接进入；隐藏退出按钮
                    const lb = document.getElementById('logoutBtn');
                    if (lb) lb.style.display = 'none';
                    this.hideLoginOverlay();
                    await this.loadMarketplaceMode();
                    this.loadInitialPage();
                    return;
                }
                // token 有效
                const lb = document.getElementById('logoutBtn');
                if (lb) lb.style.display = '';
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
                errorDiv.style.display = 'none';
                const logoutBtn = document.getElementById('logoutBtn');
                if (logoutBtn) logoutBtn.style.display = '';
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
        themeToggle.addEventListener('click', () => this.toggleTheme());
};

GLaDOSConsole.prototype.bindLoginThemeToggle = function () {
        const loginThemeToggle = document.getElementById('loginThemeToggle');
        if (loginThemeToggle) {
            loginThemeToggle.addEventListener('click', () => this.toggleTheme());
        }
};

GLaDOSConsole.prototype.toggleTheme = function () {
        const body = document.body;
        const isDark = body.classList.toggle('dark-theme');
        document.documentElement.classList.toggle('dark-theme', isDark);
        const toggleBtn = document.getElementById('themeToggle');
        const loginThemeToggle = document.getElementById('loginThemeToggle');
        this.updateBrandTheme(isDark);
        
        // 更新按钮图标
        toggleBtn.textContent = isDark ? '☀️' : '🌙';
        if (loginThemeToggle) loginThemeToggle.textContent = isDark ? '\u2600\uFE0F' : '\uD83C\uDF19';
        
        // 保存偏好到 localStorage
        localStorage.setItem('glados_theme', isDark ? 'dark' : 'light');
        
        // 更新 Mermaid 主题
        if (typeof app !== 'undefined' && app.updateMermaidTheme) {
            app.updateMermaidTheme();
        }
};

GLaDOSConsole.prototype.loadThemePreference = function () {
        var savedTheme = localStorage.getItem('glados_theme');
        var loginThemeToggle = document.getElementById('loginThemeToggle');
        // 默认深色皮肤：只有用户明确选择浅色时才用浅色
        var isDark = savedTheme !== 'light';
        this.updateBrandTheme(isDark);
        if (isDark) {
            if (loginThemeToggle) loginThemeToggle.textContent = '\u2600\uFE0F';
            document.body.classList.add('dark-theme');
            document.documentElement.classList.add('dark-theme');
            document.getElementById('themeToggle').textContent = '☀️';
        } else {
            if (loginThemeToggle) loginThemeToggle.textContent = '\uD83C\uDF19';
            document.body.classList.remove('dark-theme');
            document.documentElement.classList.remove('dark-theme');
            document.getElementById('themeToggle').textContent = '🌙';
        }
};

GLaDOSConsole.prototype.updateBrandTheme = function (isDark) {
        var favicon = document.getElementById('themeFavicon');
        if (favicon) {
            var faviconPath = isDark ? '/img/glados-logo.png' : '/img/glados-logo-light.png';
            favicon.href = faviconPath + '?v=20260821a';
        }
};

    /**
     * 带认证的 fetch 封装。浏览器会话通过 HttpOnly Cookie 自动附带；
     * 修改请求携带与服务端会话绑定的 CSRF header，收到 401 时弹出登录弹窗。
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
        try {
            const response = await fetch(url, requestOptions);
            if (response.status === 401) {
                this.showLoginOverlay();
            }
            return response;
        } catch (error) {
            if (!options.suppressNetworkError && this.showToast) {
                this.showToast('网络连接失败，请检查服务状态后重试', 'error');
            }
            throw error;
        }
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
 * 退出登录：调用 /api/auth/logout 撤销服务端会话并清理浏览器 Cookie。
 */
GLaDOSConsole.prototype.doLogout = async function () {
        try {
            await this.authFetch('/api/auth/logout', { method: 'DELETE', suppressNetworkError: true });
        } catch (e) {
            // 服务端不可达时仍回到登录页；服务恢复后旧会话会按服务端 TTL 失效。
        }
        this.showLoginOverlay();
};
