// GLaDOS Web Console - Auth Module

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
                    // 认证未启用，直接进入
                    this.hideLoginOverlay();
                    this.loadInitialPage();
                    return;
                }
                // token 有效
                this.hideLoginOverlay();
                this.loadInitialPage();
            } else {
                // 需要登录
                this.showLoginOverlay();
            }
        } catch (error) {
            // 网络错误等，尝试直接加载
            this.hideLoginOverlay();
            this.loadInitialPage();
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
                body: JSON.stringify({ username, password })
            });
            
            const data = await response.json();
            
            if (response.ok && data.success) {
                this.authToken = data.token;
                localStorage.setItem('glados_token', data.token);
                errorDiv.style.display = 'none';
                this.hideLoginOverlay();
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
        document.getElementById('loginOverlay').classList.add('active');
        setTimeout(() => document.getElementById('loginUsername').focus(), 100);
};

GLaDOSConsole.prototype.hideLoginOverlay = function () {
        document.getElementById('loginOverlay').classList.remove('active');
};

GLaDOSConsole.prototype.bindThemeToggle = function () {
        const themeToggle = document.getElementById('themeToggle');
        themeToggle.addEventListener('click', () => this.toggleTheme());
};

GLaDOSConsole.prototype.toggleTheme = function () {
        const body = document.body;
        const isDark = body.classList.toggle('dark-theme');
        const toggleBtn = document.getElementById('themeToggle');
        
        // 更新按钮图标
        toggleBtn.textContent = isDark ? '☀️' : '🌙';
        
        // 保存偏好到 localStorage
        localStorage.setItem('glados_theme', isDark ? 'dark' : 'light');
        
        // 更新 Mermaid 主题
        if (typeof app !== 'undefined' && app.updateMermaidTheme) {
            app.updateMermaidTheme();
        }
};

GLaDOSConsole.prototype.loadThemePreference = function () {
        var savedTheme = localStorage.getItem('glados_theme');
        // 默认深色皮肤：只有用户明确选择浅色时才用浅色
        var isDark = savedTheme !== 'light';
        if (isDark) {
            document.body.classList.add('dark-theme');
            document.getElementById('themeToggle').textContent = '☀️';
        } else {
            document.getElementById('themeToggle').textContent = '🌙';
        }
};

    /**
     * 带认证的 fetch 封装。自动附加 Authorization 头，
     * 收到 401 时弹出登录弹窗。
     */
GLaDOSConsole.prototype.authFetch = async function (url, options = {}) {
        if (this.authToken) {
            options.headers = options.headers || {};
            options.headers['Authorization'] = 'Basic ' + this.authToken;
        }
        const response = await fetch(url, options);
        if (response.status === 401) {
            this.authToken = null;
            localStorage.removeItem('glados_token');
            this.showLoginOverlay();
        }
        return response;
};

