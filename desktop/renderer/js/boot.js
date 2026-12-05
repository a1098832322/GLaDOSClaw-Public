// 启动页：展示后端启动中 / 失败原因 + 重试。成功后由主进程切换到登录页或工作台。
(function () {
    const bridge = window.glaDOS;
    const mark = window.Desk.createStartupMark(document.getElementById('bootIcon'));
    mark.start();
    const title = document.getElementById('bootTitle');
    const desc = document.getElementById('bootDesc');
    const actions = document.getElementById('bootActions');
    const retry = document.getElementById('retryBtn');
    const form = document.getElementById('setupForm');
    const username = document.getElementById('setupUsername');
    const password = document.getElementById('setupPassword');
    const confirm = document.getElementById('setupConfirm');
    const setupButton = document.getElementById('setupBtn');
    const setupError = document.getElementById('setupError');
    let submitting = false, lastStatus = null, notifiedId = null;
    let stateEvents = 0;
    const showReady = () => {
        if (!lastStatus || lastStatus.state !== 'running') return;
        title.textContent = 'GLaDOS 已就绪';
        desc.textContent = '一切准备就绪，即将进入工作空间。';
    };
    mark.el.addEventListener('startup-ready', showReady);
    const REASON = {
        'port-conflict': '端口被其他程序占用', 'no-java': '未找到 Java 运行环境', 'no-jar': '找不到后端程序包',
        'setup-required': '欢迎使用 GLaDOS', 'onboard-failed': '初始化未完成',
        crashed: '后端进程已退出', timeout: '后端启动超时', 'start-failed': '后端启动失败',
    };

    function render(status) {
        lastStatus = status || { state: 'starting' };
        const running = lastStatus.state === 'running';
        const failed = lastStatus.state === 'stopped' && lastStatus.reason;
        const setup = failed && ['setup-required', 'onboard-failed'].includes(lastStatus.reason);
        form.hidden = !setup || submitting;
        retry.hidden = Boolean(setup);
        actions.hidden = !failed;
        document.body.dataset.mode = setup ? 'setup' : failed ? 'failed' : 'loading';
        if (running) {
            if (mark.state === 'ready') showReady();
            else {
                title.textContent = '后台服务已启动';
                desc.textContent = '正在准备工作空间…';
            }
            const id = lastStatus.startupId;
            mark.complete().then((finished) => {
                if (!finished || lastStatus.state !== 'running' || lastStatus.startupId !== id || notifiedId === id) return;
                notifiedId = id;
                if (bridge.completeBootAnimation) bridge.completeBootAnimation(id).catch(() => {});
            });
            return;
        }
        notifiedId = null;
        if (setup && lastStatus.reason === 'setup-required') mark.stop();
        else if (failed) mark.fail(lastStatus.reason);
        else mark.start();
        title.textContent = failed ? (REASON[lastStatus.reason] || '后端启动失败') : '正在启动 GLaDOS';
        desc.textContent = lastStatus.message || (setup ? '创建本机账号，即可初始化配置和工作空间。'
            : failed ? '请重试或查看后端日志。' : '后台服务启动中，请稍候…');
    }

    form.addEventListener('submit', async (event) => {
        event.preventDefault();
        if (submitting) return;
        setupError.hidden = true;
        const credentials = { username: username.value.trim(), password: password.value.trim() };
        if (!credentials.username || credentials.password.length < 12) {
            setupError.textContent = '请输入用户名，并设置至少 12 个字符的密码。';
            setupError.hidden = false;
            return;
        }
        if (credentials.password !== confirm.value.trim()) {
            setupError.textContent = '两次输入的密码不一致。';
            setupError.hidden = false;
            return;
        }
        submitting = true;
        setupButton.disabled = true;
        render({ state: 'starting', message: '正在初始化配置、工作空间和模板文件…' });
        password.value = '';
        confirm.value = '';
        try {
            const result = await bridge.initializeBackend(credentials);
            if (result && result.ok === false) {
                submitting = false;
                render({ state: 'stopped', reason: result.reason || 'onboard-failed', message: result.error });
            }
        } catch (_) {
            submitting = false;
            render({ state: 'stopped', reason: 'onboard-failed', message: '初始化连接失败，请重试或查看后端日志。' });
        } finally {
            credentials.password = '';
            setupButton.disabled = false;
        }
    });
    window.addEventListener('pagehide', () => { password.value = ''; confirm.value = ''; mark.destroy(); });

    retry.addEventListener('click', async () => {
        retry.disabled = true;
        render({ state: 'starting' });
        const r = await bridge.restartBackend().catch((e) => ({ ok: false, error: e.message }));
        if (r && r.ok === false) render({ state: 'stopped', reason: r.reason || 'start-failed', message: r.error });
        retry.disabled = false;
    });
    document.getElementById('logBtn').addEventListener('click', () => bridge.revealLog('backend'));
    bridge.onBackendStateChange((status) => { stateEvents++; render(status); });
    const initialEvents = stateEvents;
    bridge.getBackendStatus().then((status) => { if (stateEvents === initialEvents) render(status); }).catch(() => {
        if (stateEvents === initialEvents) render({ state: 'stopped', reason: 'start-failed', message: '无法读取后端状态，请重试。' });
    });
    const applyTheme = (prefs) => {
        if (prefs.theme === 'light' || prefs.theme === 'dark') document.documentElement.dataset.theme = prefs.theme;
        else delete document.documentElement.dataset.theme;
    };
    if (bridge.getPrefs) bridge.getPrefs().then(({ prefs }) => applyTheme(prefs)).catch(() => {});
    if (bridge.onPrefsChanged) bridge.onPrefsChanged(applyTheme);
})();
