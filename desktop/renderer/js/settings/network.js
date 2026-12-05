// 设置 · 网络：方案 C 的轻量入口，代理详情在弹窗中配置。
(function () {
    const Desk = window.Desk;
    const { h, toast, modal } = Desk.ui;
    const K = Desk.setk;
    const bridge = window.glaDOS;

    const TYPE_LABEL = { http: 'HTTP 代理', socks5: 'SOCKS5 代理' };

    function currentProxy() {
        const p = Desk.prefs.get() || {};
        return p.proxy || { enabled: false, type: 'http', host: '', port: 7890, username: '', passwordSet: false, noProxy: 'localhost,127.0.0.1,::1' };
    }

    function summaryText(proxy) {
        if (!proxy.enabled) return { title: '未使用代理', desc: 'Java 后端直接访问外部服务。' };
        if (!proxy.host || !proxy.port) return { title: '代理配置不完整', desc: '请补充代理主机和端口。' };
        return {
            title: `已启用 · ${TYPE_LABEL[proxy.type] || '代理'} ${proxy.host}:${proxy.port}`,
            desc: 'Java 后端的外部请求将在重启后通过此代理发送。',
        };
    }

    function render(box, context) {
        const holder = h('div.set-stack');
        const webTools = h('div.set-stack', { dataset: { role: 'network-web-tools' } });
        box.append(K.title('网络', '管理代理、联网搜索和网页抓取；代理变更需要保存并重启，联网工具配置需要点击保存。', 'manual'), h('h3', '代理'), holder, webTools);

        function draw() {
            const proxy = currentProxy();
            const summary = summaryText(proxy);
            holder.replaceChildren(
                h('div.set-group',
                    h('div.set-row', { dataset: { role: 'proxy-summary' } },
                        h('div.set-row-main',
                            h('div.set-row-title',
                                h('span.dot' + (proxy.enabled && proxy.host ? '.success' : ''), { style: { marginRight: '8px' } }),
                                summary.title),
                            h('div.set-row-desc', summary.desc)),
                        h('div.row-actions',
                            K.btn('配置代理', openEditor, 'btn-sm btn-primary', { dataset: { role: 'configure-proxy' } }))),
                    h('div.set-row.set-row-sub',
                        h('div.set-row-main',
                            h('div.set-row-title', '本机服务默认直连'),
                            h('div.set-row-desc', 'localhost、127.0.0.1 和 ::1 不会经过代理。')))),
                h('p.muted.small', '代理密码使用系统安全存储；不会写入偏好文件或后端启动日志。'));
        }

        function openEditor() {
            const saved = currentProxy();
            const mode = h('select.select', { 'aria-label': '代理方式', dataset: { role: 'proxy-mode' } },
                h('option', { value: 'direct' }, '不使用代理'),
                h('option', { value: 'http' }, 'HTTP 代理'),
                h('option', { value: 'socks5' }, 'SOCKS5 代理'));
            mode.value = saved.enabled ? (saved.type || 'http') : 'direct';
            const host = h('input.input', { type: 'text', placeholder: '例如 127.0.0.1', spellcheck: 'false', value: saved.host || '', 'aria-label': '代理主机', dataset: { role: 'proxy-host' } });
            const port = h('input.input', { type: 'number', min: '1', max: '65535', placeholder: '7890', value: String(saved.port || 7890), 'aria-label': '代理端口', dataset: { role: 'proxy-port' } });
            const username = h('input.input', { type: 'text', autocomplete: 'username', value: saved.username || '', 'aria-label': '代理用户名', dataset: { role: 'proxy-username' } });
            const password = h('input.input', { type: 'password', autocomplete: 'new-password', placeholder: saved.passwordSet ? '已保存，留空则保持不变' : '', 'aria-label': '代理密码', dataset: { role: 'proxy-password' } });
            const noProxy = h('input.input', { type: 'text', spellcheck: 'false', value: saved.noProxy || 'localhost,127.0.0.1,::1', 'aria-label': '绕过代理地址', dataset: { role: 'proxy-no-proxy' } });
            const auth = K.sw(Boolean(saved.username || saved.passwordSet), (checked) => {
                authFields.hidden = !checked;
                if (!checked) { username.value = ''; password.value = ''; }
            }, { 'aria-label': '代理需要认证', dataset: { role: 'proxy-auth' } });
            const authFields = h('div.proxy-auth-fields', { hidden: !(saved.username || saved.passwordSet) },
                K.field('用户名', username), K.field('密码', password));
            const error = h('div.set-inline-err', { hidden: true, role: 'alert', dataset: { role: 'proxy-error' } });
            const testState = h('div.proxy-test-state.muted.small', { dataset: { role: 'proxy-test-state' } });
            const body = h('div.set-form.proxy-form',
                K.field('代理方式', mode, '选择“不使用代理”即可恢复直连。'),
                h('div.field-row', K.field('主机', host), K.field('端口', port)),
                K.row({ title: '代理需要认证', desc: '支持 HTTP / SOCKS5 用户名密码认证。', control: auth }),
                authFields,
                K.details('高级：绕过代理', K.field('绕过地址', noProxy, '多个地址用逗号分隔，默认绕过本机服务。')),
                testState, error);
            const m = modal({
                title: '配置代理', body, wide: false,
                actions: [
                    { label: '取消' },
                    { label: '测试连接', onClick: async () => {
                        testState.textContent = '正在测试当前已生效的代理…';
                        try {
                            const result = await Desk.api.post('/api/config/proxy/test', {});
                            testState.textContent = result.message || '代理连接成功';
                            testState.className = 'proxy-test-state set-ok small';
                        } catch (e) {
                            testState.textContent = K.errMsg(e, '代理连接失败');
                            testState.className = 'proxy-test-state set-bad small';
                        }
                    }, keepOpen: true },
                    { label: '保存并重启', kind: 'primary', onClick: async (close) => {
                        error.hidden = true;
                        const selected = mode.value;
                        const hostValue = host.value.trim();
                        const portValue = Number(port.value);
                        if (selected !== 'direct' && (!hostValue || !Number.isInteger(portValue) || portValue < 1 || portValue > 65535)) {
                            error.textContent = '请输入有效的代理主机和端口（1 至 65535）。';
                            error.hidden = false;
                            return;
                        }
                        const authEnabled = auth.querySelector('input').checked;
                        if (authEnabled && username.value.includes('\n')) {
                            error.textContent = '代理用户名不能包含换行。';
                            error.hidden = false;
                            return;
                        }
                        const patch = {
                            enabled: selected !== 'direct',
                            type: selected === 'socks5' ? 'socks5' : 'http',
                            host: hostValue,
                            port: Number.isInteger(portValue) && portValue > 0 ? portValue : 7890,
                            username: authEnabled ? username.value : '',
                            noProxy: noProxy.value.trim() || 'localhost,127.0.0.1,::1',
                        };
                        if (authEnabled && password.value) patch.password = password.value;
                        if (!authEnabled && saved.passwordSet) patch.clearPassword = true;
                        try {
                            const savedResult = await Desk.prefs.set({ proxy: patch });
                            if (savedResult.ok === false) throw new Error((savedResult.errors && savedResult.errors.proxy) || '代理配置保存失败');
                            toast('代理配置已保存，正在重启后端…', 'info', 3000);
                            const restarted = await bridge.restartBackend();
                            if (!restarted || restarted.ok === false) throw new Error(restarted && restarted.error || '后端重启失败');
                            close();
                            toast('代理配置已生效', 'success', 2200);
                            draw();
                        } catch (e) {
                            error.textContent = e.message || '保存失败';
                            error.hidden = false;
                        }
                    } },
                ],
            });
            return m;
        }

        draw();
        const off = Desk.bus.on('prefs', draw);
        const stopWebTools = Desk.renderWebToolsSettings(webTools);
        if (context?.params?.focus === 'web-tools') webTools.scrollIntoView({ block: 'start' });
        return () => { off(); if (stopWebTools) stopWebTools(); };
    }

    Desk.settings.register({ id: 'network', title: '网络', icon: 'globe', order: 25, render });
})();
