// 登录页（DSK-25）：提交后经 preload → 主进程 auth:login；成功后主进程切换到工作台。
// 忘记密码：同一页面切到恢复码表单，经主进程 auth:recover-password 调后端，
// 恢复码与新密码不经过渲染器的通用请求链路。
(function () {
    const bridge = window.glaDOS;
    const form = document.getElementById('loginForm');
    const username = document.getElementById('username');
    const password = document.getElementById('password');
    const remember = document.getElementById('remember');
    const errorEl = document.getElementById('loginError');
    const noticeEl = document.getElementById('loginNotice');
    const btn = document.getElementById('loginBtn');

    const forgotBtn = document.getElementById('forgotBtn');
    const recoverForm = document.getElementById('recoverForm');
    const recoverUsername = document.getElementById('recoverUsername');
    const recoverCode = document.getElementById('recoverCode');
    const recoverPassword = document.getElementById('recoverPassword');
    const recoverRepeat = document.getElementById('recoverRepeat');
    const recoverNotice = document.getElementById('recoverNotice');
    const recoverError = document.getElementById('recoverError');
    const recoverBtn = document.getElementById('recoverBtn');
    const recoverBack = document.getElementById('recoverBack');

    const PASSWORD_MIN = 8;
    const PASSWORD_MAX = 256;

    function setError(message) {
        errorEl.textContent = message || '登录失败';
        errorEl.hidden = false;
        btn.disabled = false;
        btn.textContent = '登录';
    }

    function showRecoverError(message) {
        recoverError.textContent = message || '重置失败';
        recoverError.hidden = false;
        recoverBtn.disabled = false;
        recoverBtn.textContent = '重置密码';
    }

    function showRecover(show) {
        form.hidden = show;
        recoverForm.hidden = !show;
        recoverError.hidden = true;
        recoverNotice.hidden = true;
        if (show) {
            if (!recoverUsername.value) recoverUsername.value = username.value.trim();
            recoverCode.value = '';
            recoverPassword.value = '';
            recoverRepeat.value = '';
            recoverUsername.focus();
        } else {
            password.value = '';
            username.focus();
        }
    }

    if (new URLSearchParams(location.search).get('expired') === '1') {
        noticeEl.textContent = '登录已过期，请重新登录。';
        noticeEl.hidden = false;
    }

    // 能力探测失败不能拖垮整页：旧版 preload 没有这个方法时仍要能登录和找回密码。
    const capabilities = typeof bridge.getAuthCapabilities === 'function' ? bridge.getAuthCapabilities() : Promise.resolve(null);
    Promise.resolve(capabilities).then((c) => {
        if (c && c.canRemember === false) {
            remember.disabled = true;
            document.getElementById('rememberRow').classList.add('disabled');
            document.getElementById('rememberText').textContent = '当前系统无法安全加密保存凭据，「记住我」不可用';
        }
    }).catch(() => {});

    form.addEventListener('submit', async (event) => {
        event.preventDefault();
        errorEl.hidden = true;
        btn.disabled = true;
        btn.textContent = '登录中…';
        try {
            const result = await bridge.login(username.value, password.value, remember.checked && !remember.disabled);
            if (!result.ok) setError(result.error);
            // 成功后主进程会加载工作台，本页随之销毁
        } catch (err) {
            setError(err && err.message ? err.message : '登录失败');
        }
    });

    const recover = typeof bridge.recoverPassword === 'function'
        ? bridge.recoverPassword
        : async () => ({ ok: false, error: '当前版本不支持密码找回，请更新客户端。' });

    forgotBtn.addEventListener('click', () => showRecover(true));
    recoverBack.addEventListener('click', () => showRecover(false));

    recoverForm.addEventListener('submit', async (event) => {
        event.preventDefault();
        recoverError.hidden = true;
        recoverNotice.hidden = true;
        if (!recoverUsername.value.trim()) { showRecoverError('请输入用户名'); return; }
        if (!recoverCode.value.trim()) { showRecoverError('请输入恢复码'); return; }
        if (recoverPassword.value.length < PASSWORD_MIN || recoverPassword.value.length > PASSWORD_MAX) {
            showRecoverError(`新密码长度必须为 ${PASSWORD_MIN}-${PASSWORD_MAX} 位`);
            return;
        }
        if (recoverPassword.value !== recoverRepeat.value) { showRecoverError('两次输入的新密码不一致'); return; }
        recoverBtn.disabled = true;
        recoverBtn.textContent = '重置中…';
        try {
            const result = await recover({
                username: recoverUsername.value.trim(),
                recoveryCode: recoverCode.value.trim(),
                newPassword: recoverPassword.value,
            });
            if (!result || result.ok !== true) { showRecoverError(result && result.error ? result.error : '重置失败'); return; }
            // 重置成功：回到登录表单并预填用户名，不自动登录、不留旧密码。
            const name = recoverUsername.value.trim();
            showRecover(false);
            username.value = name;
            noticeEl.textContent = '密码已重置，请使用新密码登录。';
            noticeEl.hidden = false;
            recoverBtn.disabled = false;
            recoverBtn.textContent = '重置密码';
        } catch (err) {
            showRecoverError(err && err.message ? err.message : '重置失败');
        }
    });

    username.focus();
})();
