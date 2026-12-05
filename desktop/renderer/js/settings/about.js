// 设置 · 关于：版本信息、应用整体更新、日志、帮助与反馈。
(function () {
    const Desk = window.Desk;
    const { h } = Desk.ui;
    const K = Desk.setk;
    const bridge = window.glaDOS;
    const PLATFORM = { darwin: 'mac', win32: 'win', linux: 'linux' };

    function render(box, context = {}) {
        const A = Desk.settingsAbout;
        const content = h('div.set-stack');
        let current = null;
        let tab = ['update', 'logs', 'help'].includes(context?.params?.subtab) ? context.params.subtab : 'update';

        function show(id) {
            tab = id;
            if (current && current.dispose) current.dispose();
            content.replaceChildren();
            const parts = [];
            if (id === 'update') {
                const version = h('span.num.mono.set-app-version', { dataset: { k: 'version' } }, '读取中…');
                const mode = h('span', { dataset: { k: 'mode' } }, '读取中…');
                const versionRow = K.row({ title: '应用版本', control: version });
                versionRow.classList.add('set-app-version-row');
                const info = K.group(versionRow, K.row({ title: '运行方式', control: mode }));
                info.dataset.role = 'app-info';
                Promise.allSettled([bridge.getAppInfo(), Desk.api.get('/api/feedback/version')]).then(([app, backend]) => {
                    if (app.status !== 'fulfilled') { version.textContent = '无法读取应用信息'; mode.textContent = '未知'; return; }
                    const i = app.value;
                    mode.textContent = i.packaged ? '安装版' : '开发模式';
                    if (backend.status !== 'fulfilled' || !backend.value || !backend.value.version) {
                        version.textContent = '无法读取后端版本'; return;
                    }
                    const backendVersion = String(backend.value.version).replace(/^v/i, '');
                    version.textContent = `v${backendVersion}_build_${i.electron}/${i.chrome}_${PLATFORM[i.platform] || i.platform}_${i.arch}`;
                });
                const update = A.appBlock();
                parts.push(update);
                content.append(info, update.node);
                current = { dispose: () => parts.forEach((p) => p.dispose && p.dispose()) };
            } else if (id === 'logs') {
                const b = A.logsBlock(); content.append(b.node); current = b;
            } else {
                const b = A.helpBlock(); content.append(b.node); current = b;
            }
        }

        const seg = K.segmented([{ value: 'update', label: '版本与更新' }, { value: 'logs', label: '日志' }, { value: 'help', label: '帮助与反馈' }],
            tab, show, { 'aria-label': '关于子页', dataset: { role: 'about-tabs' } });
        box.append(K.title('关于', 'GLaDOS 桌面客户端；更新检查开关自动保存，更新地址需要点击保存。', 'mixed'), h('div.toolbar', seg), content);
        show(tab);
        return () => { if (current && current.dispose) current.dispose(); };
    }

    Desk.settings.register({ id: 'about', title: '关于', icon: 'info', order: 90, render });
})();
