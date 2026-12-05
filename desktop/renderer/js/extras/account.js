// 账号菜单（左下头像）：把修改账号、修改密码、重置密码、恢复码收在一处。
//
// 后端接口：
//   GET  /api/auth/account             本人资料（用户名、显示名、角色、是否有恢复码）
//   PUT  /api/auth/account             改用户名/显示名（改用户名要验证当前密码，成功后旧会话全部失效）
//   POST /api/auth/password            改密码（要验证当前密码）
//   GET  /api/auth/recovery            恢复码能力与本人状态
//   POST /api/auth/password/recovery   用恢复码重置密码（免登录，桌面登录页也走这条）
//   POST /api/auth/recovery-code       生成/轮换恢复码（要验证当前密码，明文只返回一次）
//
// 安全约定：恢复码明文只在生成弹窗里出现一次，不写 localStorage、不进日志；
// 任何改密码/改用户名的成功路径都会让当前会话失效，界面统一切回登录页。
// 交互约定：每个弹窗只做一件事（重置 vs 生成恢复码），校验错误就近显示在对应字段下方，
// 关闭后焦点回到打开它的按钮（头像或设置行）。
(function () {
    const Desk = window.Desk;
    const { h, modal, toast, popover, confirm } = Desk.ui;

    const PASSWORD_MIN = 8;
    const PASSWORD_MAX = 256;
    const ROLE_LABEL = { owner: '所有者', admin: '管理员', maintainer: '维护者', member: '成员', guest: '访客' };

    let profile = null;
    let pending = null;
    let closeMenu = null;
    let menuAnchor = null;
    let menuOnResize = null;

    // ---------- 基础 ----------

    function friendly(err, what) {
        if (err && err.status === 401) return '登录已失效，请重新登录。';
        if (err && err.status === 403) return '当前账号没有权限' + (what || '执行该操作') + '。';
        if (err && err.network) return '无法连接后端服务，请稍后重试。';
        return (err && err.message) || (what || '操作') + '失败，请稍后重试。';
    }

    function logoutToLogin() {
        const bridge = window.glaDOS;
        if (bridge && typeof bridge.logout === 'function') bridge.logout();
    }

    function loadProfile(force) {
        if (!force && profile) return Promise.resolve(profile);
        if (!pending) {
            pending = Desk.api.get('/api/auth/account')
                .then((data) => { profile = data || {}; })
                .catch(() => { profile = profile || {}; })
                .finally(() => { pending = null; })
                .then(() => profile);
        }
        return pending;
    }

    let fieldSeq = 0;

    /** 字段块：标签 + 控件 + 可选说明 + 字段级错误（规范 FB-07：错误就近显示，AC-06：label 关联控件）。 */
    function field(label, control, hint) {
        const err = h('div.field-err', { hidden: true, role: 'alert' });
        if (!control.id) control.id = 'acctField' + (++fieldSeq);
        const row = h('div.field', h('label', { for: control.id }, label), control,
            hint ? h('div.field-hint', hint) : null, err);
        return { row, err };
    }

    function setFieldError(item, message) {
        item.err.textContent = message;
        item.err.hidden = false;
    }

    function clearErrors(items) {
        items.forEach((item) => { item.err.textContent = ''; item.err.hidden = true; });
    }

    function passwordInput(autocomplete, placeholder) {
        return h('input.input', { type: 'password', autocomplete, placeholder: placeholder || '' });
    }

    /** 固定 YYYY-MM-DD HH:mm，避免跟随系统 locale 出现 11/15/2026, 2:31:16 PM 这种混排。 */
    function formatTime(ts) {
        const d = new Date(ts);
        if (isNaN(d.getTime())) return '';
        const pad = (n) => String(n).padStart(2, '0');
        return d.getFullYear() + '-' + pad(d.getMonth() + 1) + '-' + pad(d.getDate())
            + ' ' + pad(d.getHours()) + ':' + pad(d.getMinutes());
    }

    /** 打开弹窗并记录触发元素，关闭后把焦点还回去（规范 AC-03）。 */
    function openModal(options) {
        const { trigger: explicitTrigger, onClose, ...rest } = options;
        const trigger = explicitTrigger || document.activeElement;
        return modal(Object.assign({}, rest, {
            onClose: (result) => {
                if (typeof onClose === 'function') onClose(result);
                if (trigger && trigger.isConnected && typeof trigger.focus === 'function') {
                    trigger.focus({ preventScroll: true });
                }
            },
        }));
    }

    // ---------- 头像菜单 ----------

    function toggleMenu(anchor, options) {
        if (closeMenu) { closeMenu(); return; }
        const keyboard = !!(options && options.keyboard);
        menuAnchor = anchor;
        const card = h('div.account-menu', { dataset: { keyboard: keyboard ? '1' : '0' } });
        // 先把内容画出来再定位：popover 依据内容高度决定向上还是向下弹，
        // 空容器会让它量到 0 高度、把菜单弹出屏幕下方。
        paintMenu(card);
        closeMenu = popover(anchor, card, {
            align: 'left', offset: 8, className: 'account-pop',
            onClose: () => {
                closeMenu = null;
                anchor.setAttribute('aria-expanded', 'false');
                if (menuOnResize) { window.removeEventListener('resize', menuOnResize); menuOnResize = null; }
            },
        });
        anchor.setAttribute('aria-expanded', 'true');
        placeAbove(anchor, card);
        // 窗口尺寸变化时跟着走，避免菜单停留在旧位置（规范 LY-09）。
        menuOnResize = () => placeAbove(anchor, card);
        window.addEventListener('resize', menuOnResize);
        loadProfile(true).then(() => {
            if (!card.isConnected) return;
            paintMenu(card);
            placeAbove(anchor, card);
        });
    }

    /** 头像在窗口底部，菜单固定向上展开；内容高度变化后重新贴到头像上方。 */
    function placeAbove(anchor, card) {
        const pop = card.parentElement;
        if (!pop || !pop.classList.contains('popover')) return;
        const rect = anchor.getBoundingClientRect();
        const width = pop.offsetWidth;
        const height = pop.offsetHeight;
        const left = Math.max(8, Math.min(rect.left, window.innerWidth - width - 8));
        let top = rect.top - height - 8;
        if (top < 8) top = Math.max(8, Math.min(rect.bottom + 8, window.innerHeight - height - 8));
        pop.style.left = left + 'px';
        pop.style.top = top + 'px';
    }

    function paintMenu(card) {
        const close = () => { if (closeMenu) closeMenu(); };
        const keyboard = card.dataset.keyboard === '1';
        const p = profile || {};
        const loading = !profile;
        const authEnabled = p.authEnabled !== false;
        // 外部身份（受信代理 / OIDC）没有本地密码，改账号与改密码都必须隐藏入口而不是点了报错。
        const localAccount = p.localAccount !== false;
        const fullName = p.displayName || p.username || '';

        const head = h('div.account-head',
            h('span.account-avatar', { html: Desk.icon('user') }),
            h('div.account-id',
                h('div.account-name', { title: loading ? '' : fullName }, loading ? '正在读取账号…' : (fullName || '本机账号')),
                h('div.account-meta', {
                    title: loading ? '' : [p.username ? '@' + p.username : '', ROLE_LABEL[p.role] || p.role || ''].filter(Boolean).join(' · '),
                }, loading ? '' : [
                    p.username ? '@' + p.username : '',
                    ROLE_LABEL[p.role] || p.role || '',
                ].filter(Boolean).join(' · ') || (authEnabled ? '密码登录' : '未启用登录认证'))));

        const item = (icon, label, hint, onClick, opts = {}) => {
            const btn = h('button.menu-item.account-item', {
                type: 'button', role: 'menuitem', tabindex: '-1', disabled: opts.disabled || loading,
                title: opts.title || '',
            },
            h('span.account-item-icon', { html: Desk.icon(icon) }),
            h('span.account-item-label', label),
            hint ? h('span.menu-sub', hint) : null);
            // beta.10 之后新增的账号能力（修改账号 / 修改密码 / 重置密码 / 恢复码）打 BETA 标记。
            if (opts.beta) Desk.ui.markBeta(btn, { title: `「${label}」为测试版功能` });
            btn.addEventListener('click', () => { close(); onClick(); });
            return btn;
        };

        const list = h('div.account-menu-list', { role: 'menu', 'aria-label': '账号操作', tabindex: '-1' },
            item('edit', '修改账号', localAccount ? '' : '外部身份', () => changeAccount(menuAnchor),
                { disabled: !localAccount || !authEnabled, beta: true }),
            item('lock', '修改密码', '', () => changePassword(menuAnchor), { disabled: !authEnabled || !localAccount, beta: true }),
            item('rotate', '重置密码', '用恢复码', () => resetPassword(menuAnchor), { disabled: !authEnabled || !localAccount, beta: true }),
            item('key', '恢复码', p.hasRecoveryCode ? '已生成' : '未生成', () => manageRecovery(menuAnchor),
                { disabled: !authEnabled || !localAccount, beta: true }),
            h('div.menu-sep', { role: 'separator' }),
            item('logout', '退出登录', '', () => logout(menuAnchor), { disabled: !authEnabled }));

        // 方向键在菜单内移动焦点（role=menu 的键盘约定）。
        list.addEventListener('keydown', (event) => {
            const items = [...list.querySelectorAll('.account-item:not(:disabled)')];
            if (!items.length) return;
            const current = items.indexOf(document.activeElement);
            if (event.key === 'ArrowDown') { event.preventDefault(); items[(current + 1) % items.length].focus(); }
            else if (event.key === 'ArrowUp') { event.preventDefault(); items[(current - 1 + items.length) % items.length].focus(); }
            else if (event.key === 'Home') { event.preventDefault(); items[0].focus(); }
            else if (event.key === 'End') { event.preventDefault(); items[items.length - 1].focus(); }
        });

        card.replaceChildren(head, h('div.menu-sep'), list);
        if (!loading) {
            // 键盘打开时焦点落在第一项；鼠标打开时只把焦点放进菜单容器，
            // 这样方向键仍然可用，又不会在刚点开时就亮出一圈焦点环。
            const first = list.querySelector('.account-item:not(:disabled)');
            setTimeout(() => {
                if (!card.isConnected || list.contains(document.activeElement)) return;
                if (keyboard && first) first.focus();
                else list.focus({ preventScroll: true });
            }, 0);
        }
    }

    async function logout(trigger) {
        const ok = await confirm({ title: '退出登录', message: '退出后需要重新登录；已勾选「记住我」的凭据也会被清除。', confirmLabel: '退出登录' });
        if (ok) { logoutToLogin(); return; }
        if (trigger && trigger.isConnected) trigger.focus({ preventScroll: true });
    }

    // ---------- 修改账号 ----------

    function changeAccount(trigger) {
        loadProfile().then((p) => {
            const username = h('input.input', { type: 'text', autocomplete: 'username', value: p.username || '' });
            const displayName = h('input.input', { type: 'text', autocomplete: 'nickname', value: p.displayName || '', placeholder: '留空则显示用户名' });
            const current = passwordInput('current-password', '修改用户名时需要验证');
            const un = field('用户名', username, '1-64 位字母、数字或 . _ -；修改后需要用新用户名重新登录。');
            const dn = field('显示名', displayName, '只影响界面展示，不改变登录用户名。');
            const pw = field('当前密码', current, '只修改显示名时可以不填。');
            const formErr = h('div.field-err', { hidden: true, role: 'alert' });
            const body = h('div.set-form', un.row, dn.row, pw.row, formErr);

            openModal({
                title: '修改账号',
                trigger,
                body,
                actions: [{ label: '取消' }, {
                    label: '保存', kind: 'primary', busyLabel: '保存中…', keepOpen: true,
                    onClick: async (close) => {
                        clearErrors([un, dn, pw]);
                        formErr.hidden = true;
                        const nextUsername = username.value.trim();
                        const nextDisplayName = displayName.value.trim();
                        const renaming = nextUsername && nextUsername !== (p.username || '');
                        if (!nextUsername) { setFieldError(un, '用户名不能为空'); return; }
                        if (renaming && !/^[A-Za-z0-9._-]{1,64}$/.test(nextUsername)) {
                            setFieldError(un, '用户名只能是 1-64 位字母、数字或 . _ -');
                            return;
                        }
                        if (!renaming && nextDisplayName === (p.displayName || '')) {
                            formErr.textContent = '没有需要保存的修改';
                            formErr.hidden = false;
                            return;
                        }
                        if (renaming && !current.value) {
                            setFieldError(pw, '修改用户名需要输入当前密码');
                            current.focus();
                            return;
                        }
                        const payload = { displayName: nextDisplayName };
                        if (renaming) payload.username = nextUsername;
                        if (current.value) payload.currentPassword = current.value;
                        try {
                            const res = await Desk.api.put('/api/auth/account', payload);
                            profile = null;
                            if (res && res.requiresLogin) {
                                toast('账号已更新，请用新的用户名重新登录', 'success', 5000);
                                logoutToLogin();
                            } else {
                                toast('账号已更新', 'success');
                                close();
                                // 显示名变了，头像菜单和标题里的名字要跟着刷新。
                                refresh();
                            }
                        } catch (e2) {
                            if (e2 && e2.status === 409) setFieldError(un, friendly(e2, '保存账号'));
                            else if (e2 && e2.status === 400) setFieldError(un, friendly(e2, '保存账号'));
                            else if (e2 && e2.status === 403) setFieldError(pw, friendly(e2, '保存账号'));
                            else { formErr.textContent = friendly(e2, '保存账号'); formErr.hidden = false; }
                        }
                    },
                }],
            });
        });
    }

    // ---------- 修改密码 ----------

    function changePassword(trigger) {
        const current = passwordInput('current-password', '当前使用的密码');
        const next = passwordInput('new-password', '至少 ' + PASSWORD_MIN + ' 位');
        const repeat = passwordInput('new-password', '再输入一次');
        const cur = field('当前密码', current);
        const nw = field('新密码', next, '长度 ' + PASSWORD_MIN + '-' + PASSWORD_MAX + ' 位。');
        const rp = field('确认新密码', repeat);
        const formErr = h('div.field-err', { hidden: true, role: 'alert' });
        const body = h('div.set-form',
            cur.row, nw.row, rp.row,
            h('p.small.muted', '修改成功后当前会话和其他设备上的登录都会失效，需要用新密码重新登录。'),
            formErr);

        openModal({
            title: '修改密码',
            trigger,
            body,
            actions: [{ label: '取消' }, {
                label: '修改密码', kind: 'primary', busyLabel: '修改中…', keepOpen: true,
                onClick: async (close) => {
                    clearErrors([cur, nw, rp]);
                    formErr.hidden = true;
                    if (!current.value) { setFieldError(cur, '请输入当前密码'); current.focus(); return; }
                    if (!next.value) { setFieldError(nw, '请输入新密码'); next.focus(); return; }
                    if (next.value.length < PASSWORD_MIN || next.value.length > PASSWORD_MAX) {
                        setFieldError(nw, '新密码长度必须为 ' + PASSWORD_MIN + '-' + PASSWORD_MAX + ' 位');
                        next.focus();
                        return;
                    }
                    if (next.value !== repeat.value) {
                        setFieldError(rp, '两次输入的新密码不一致');
                        repeat.focus();
                        return;
                    }
                    try {
                        await Desk.api.post('/api/auth/password', { currentPassword: current.value, newPassword: next.value });
                        close();
                        toast('密码已修改，请使用新密码重新登录', 'success', 5000);
                        logoutToLogin();
                    } catch (e2) {
                        if (e2 && e2.status === 400) { setFieldError(cur, friendly(e2, '修改密码')); current.focus(); }
                        else { formErr.textContent = friendly(e2, '修改密码'); formErr.hidden = false; }
                    }
                },
            }],
        });
    }

    // ---------- 重置密码（恢复码） ----------

    function resetPassword(trigger) {
        loadProfile().then((p) => {
            const username = h('input.input', { type: 'text', value: p.username || '', readonly: true });
            const code = h('input.input', { type: 'text', placeholder: 'XXXX-XXXX-XXXX-XXXX', autocomplete: 'off', spellcheck: 'false' });
            const next = passwordInput('new-password', '新的登录密码');
            const repeat = passwordInput('new-password', '再输入一次');
            const un = field('用户名', username);
            const cd = field('恢复码', code, p.hasRecoveryCode
                ? '输入登录后生成的一次性恢复码，字母不区分大小写。'
                : '当前还没有恢复码：先在头像菜单 →「恢复码」里生成一个。');
            const nw = field('新密码', next, '长度 ' + PASSWORD_MIN + '-' + PASSWORD_MAX + ' 位。');
            const rp = field('确认新密码', repeat);
            const formErr = h('div.field-err', { hidden: true, role: 'alert' });
            const body = h('div.set-form', un.row, cd.row, nw.row, rp.row, formErr);

            const dialog = openModal({
                title: '重置密码',
                trigger,
                body,
                actions: [{ label: '取消' }, {
                    label: '重置并重新登录', kind: 'primary', busyLabel: '重置中…', keepOpen: true,
                    onClick: async (close) => {
                        clearErrors([un, cd, nw, rp]);
                        formErr.hidden = true;
                        if (!code.value.trim()) { setFieldError(cd, '请输入恢复码'); code.focus(); return; }
                        if (!next.value) { setFieldError(nw, '请输入新密码'); next.focus(); return; }
                        if (next.value.length < PASSWORD_MIN || next.value.length > PASSWORD_MAX) {
                            setFieldError(nw, '新密码长度必须为 ' + PASSWORD_MIN + '-' + PASSWORD_MAX + ' 位');
                            next.focus();
                            return;
                        }
                        if (next.value !== repeat.value) {
                            setFieldError(rp, '两次输入的新密码不一致');
                            repeat.focus();
                            return;
                        }
                        try {
                            await Desk.api.post('/api/auth/password/recovery', {
                                username: p.username, recoveryCode: code.value.trim(), newPassword: next.value,
                            });
                            close();
                            toast('密码已重置，请使用新密码重新登录', 'success', 5000);
                            logoutToLogin();
                        } catch (e) {
                            if (e && (e.status === 400 || e.status === 401)) {
                                setFieldError(cd, friendly(e, '重置密码'));
                                code.focus();
                            } else {
                                formErr.textContent = friendly(e, '重置密码');
                                formErr.hidden = false;
                            }
                        }
                    },
                }],
            });
            // 用户名只读，光标直接落到恢复码输入框。
            setTimeout(() => { if (dialog.el.isConnected) code.focus(); }, 0);
        });
    }

    // ---------- 恢复码（生成/轮换） ----------

    function manageRecovery(trigger) {
        loadProfile().then((p) => {
            const status = h('p.small.muted');
            const codeRow = h('div.account-code-row');
            const currentPw = passwordInput('current-password', '验证后生成新恢复码');
            const pw = field('当前密码', currentPw);
            const formErr = h('div.field-err', { hidden: true, role: 'alert' });

            function paintStatus(info) {
                if (!info) { status.textContent = ''; return; }
                status.textContent = info.hasRecoveryCode
                    ? '当前已有恢复码' + (info.recoveryCodeCreatedAt ? '（生成于 ' + formatTime(info.recoveryCodeCreatedAt) + '）' : '') + '。重新生成会让旧恢复码立即失效。'
                    : '当前还没有恢复码。生成后请立刻保存到密码管理器，忘记密码时用它重置。';
            }
            paintStatus(p);

            openModal({
                title: '恢复码',
                trigger,
                body: h('div.set-form', status, codeRow, pw.row, formErr,
                    h('p.small.faint', '恢复码只在你本人验证密码后生成，服务端只保存哈希，无法再次查看明文。')),
                actions: [{ label: '关闭' }, {
                    label: p.hasRecoveryCode ? '重新生成' : '生成恢复码', kind: 'primary', busyLabel: '生成中…', keepOpen: true,
                    onClick: async () => {
                        clearErrors([pw]);
                        formErr.hidden = true;
                        if (!currentPw.value) { setFieldError(pw, '请输入当前密码'); currentPw.focus(); return; }
                        try {
                            const result = await Desk.api.post('/api/auth/recovery-code', { currentPassword: currentPw.value });
                            currentPw.value = '';
                            showIssuedCode(result || {});
                            toast('已生成新的恢复码，旧恢复码立即失效', 'success', 5000);
                        } catch (e) {
                            if (e && (e.status === 400 || e.status === 403)) { setFieldError(pw, friendly(e, '生成恢复码')); currentPw.focus(); }
                            else { formErr.textContent = friendly(e, '生成恢复码'); formErr.hidden = false; }
                        }
                    },
                }],
            });

            // 生成成功后：明文只留在弹窗里，提供复制，不做自动填充或持久化。
            function showIssuedCode(result) {
                codeRow.replaceChildren();
                const value = h('code.account-code-value', result.recoveryCode || '');
                const copy = h('button.btn.btn-sm', { type: 'button', html: Desk.icon('copy') }, '复制');
                copy.addEventListener('click', async () => {
                    try {
                        await Desk.clipboard.writeText(result.recoveryCode || '');
                        toast('恢复码已复制', 'success');
                    } catch (_) { toast('复制失败，请手动选中复制', 'error'); }
                });
                codeRow.append(h('div.account-code-box', value, copy),
                    h('div.field-hint', '只显示这一次，关闭后无法再查看；请现在保存到密码管理器。'));
                if (profile) { profile.hasRecoveryCode = true; profile.recoveryCodeCreatedAt = result.createdAt; }
                paintStatus({ hasRecoveryCode: true, recoveryCodeCreatedAt: result.createdAt });
            }
        });
    }

    /** 账号资料变化后强制重读（设置页改完账号回来时用）。 */
    function refresh() {
        profile = null;
        return loadProfile(true);
    }

    Desk.account = { toggleMenu, changePassword, changeAccount, resetPassword, manageRecovery, refresh, profile: () => profile };
})();
