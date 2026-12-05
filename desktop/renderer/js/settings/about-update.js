// 设置 · 关于 · 更新：桌面客户端及内置 Java 后端、运行时统一通过应用安装包更新。
(function () {
    const Desk = window.Desk;
    const { h, toast, confirm } = Desk.ui;
    const K = Desk.setk;
    const bridge = window.glaDOS;
    const CUSTOM_UPDATE_URL = '__custom__';
    const UPDATE_URL_PRESETS = [
        { label: '使用安装包内置地址', value: '' },
        { label: '测试环境', value: 'http://172.253.67.194/glados/' },
        { label: '生产环境', value: 'https://wishes-blog.cn/shimeji/glados/' },
        { label: '自定义地址', value: CUSTOM_UPDATE_URL },
    ];

    const APP_STATUS = {
        idle: '尚未检查更新', checking: '正在检查更新…', 'not-available': '已是最新版本', available: '发现新版本',
        downloading: '正在下载', downloaded: '下载完成，重启即可安装', error: '更新出错', unavailable: '当前环境无法安装应用更新',
    };

    function progress(pct) {
        return h('div.set-progress', { role: 'progressbar', 'aria-valuenow': String(pct), 'aria-valuemin': '0', 'aria-valuemax': '100' },
            h('div.set-progress-bar', { style: { width: Math.max(0, Math.min(100, pct)) + '%' } }));
    }

    // ---------------- 应用整体更新 ----------------
    function appBlock() {
        const stateBox = h('div.set-row-main');
        const actions = h('div.row-actions');
        const progWrap = h('div.set-row.set-row-sub', { hidden: true });
        const releaseNotesBody = h('div.set-changelog');
        const releaseNotesRow = h('div.set-row.set-row-col', { hidden: true, dataset: { role: 'update-release-notes' } },
            h('div.set-row-title', '版本更新内容'), releaseNotesBody);
        let off = null, alive = true;
        let preset, url, saveUrl, autoCheckRow;

        function paint(st) {
            if (!alive) return;
            st = st || { status: 'idle' };
            stateBox.replaceChildren(
                h('div.set-row-title', { dataset: { role: 'shell-update-status' }, 'data-status': st.status },
                    APP_STATUS[st.status] || st.status, st.version ? h('span.muted', { style: { marginLeft: '6px' } }, 'v' + st.version) : null),
                h('div.set-row-desc', st.status === 'unavailable' || st.status === 'error'
                    ? (st.message || '') : `当前版本 v${st.current || ''}`));
            const showNotes = ['available', 'downloaded'].includes(st.status);
            releaseNotesRow.hidden = !showNotes;
            if (showNotes) releaseNotesBody.replaceChildren(st.releaseNotes || '该版本未提供更新说明');
            actions.replaceChildren();
            const busyNow = ['checking', 'downloading', 'downloaded'].includes(st.status);
            if (preset) preset.disabled = busyNow;
            if (url) url.disabled = busyNow;
            if (saveUrl) saveUrl.disabled = busyNow;
            if (st.status !== 'unavailable') actions.appendChild(K.btn('检查更新', async () => { await bridge.checkForUpdates(); }, 'btn-sm', { disabled: busyNow || undefined, dataset: { role: 'shell-check' } }));
            else actions.appendChild(K.btn('重新检测', async () => { paint(await bridge.checkForUpdates()); }, 'btn-sm btn-ghost'));
            if (st.status === 'available') actions.appendChild(K.btn('下载更新', () => bridge.downloadUpdate(), 'btn-sm btn-primary'));
            if (st.status === 'downloaded') actions.appendChild(K.btn('重启并安装', async () => {
                if (await confirm({ title: '重启并安装', confirmLabel: '重启并安装', message: '应用将关闭并更新桌面程序、内置 Java 后端和随包运行时，然后重新启动。正在执行的对话和任务会中断，请先完成或停止任务。' })) {
                    const r = await bridge.installUpdate();
                    if (r && r.ok === false) toast(r.error || '安装失败', 'error');
                }
            }, 'btn-sm btn-primary'));
            progWrap.hidden = st.status !== 'downloading';
            if (st.status === 'downloading') progWrap.replaceChildren(h('div.set-row-main', progress(st.progress || 0), h('div.small.muted.num', `${st.progress || 0}%`)));
        }

        bridge.getUpdaterState().then(async (st) => {
            paint(st);
            // 开发模式没有可更新的安装包：直接探测一次（不联网），立即给出「不支持」的明确说明
            if (st.status === 'idle') {
                const info = await bridge.getAppInfo().catch(() => null);
                if (info && !info.packaged) paint(await bridge.checkForUpdates());
            }
        }).catch(() => paint({ status: 'unavailable', message: '无法读取更新状态' }));
        off = bridge.onUpdaterState(paint);

        const savedUrl = (Desk.prefs.get() || {}).updateServerUrl || '';
        const matchingPreset = UPDATE_URL_PRESETS.find((item) => item.value !== CUSTOM_UPDATE_URL && item.value === savedUrl);
        preset = h('select.select', { 'aria-label': '预置更新地址', dataset: { role: 'update-url-preset' } },
            ...UPDATE_URL_PRESETS.map((item) => h('option', { value: item.value }, item.label)));
        preset.value = matchingPreset ? matchingPreset.value : CUSTOM_UPDATE_URL;
        url = h('input.input', { type: 'text', placeholder: '输入更新服务器目录地址', spellcheck: 'false', value: savedUrl, 'aria-label': '更新服务器地址', dataset: { role: 'update-url' } });
        preset.addEventListener('change', () => {
            if (preset.value !== CUSTOM_UPDATE_URL) url.value = preset.value;
            else url.focus();
        });
        url.addEventListener('input', () => {
            const value = url.value.trim();
            if (!UPDATE_URL_PRESETS.some((item) => item.value !== CUSTOM_UPDATE_URL && item.value === value)) preset.value = CUSTOM_UPDATE_URL;
        });
        const urlErr = h('div.set-inline-err', { hidden: true, role: 'alert' });
        saveUrl = K.btn('保存', async () => {
            urlErr.hidden = true;
            const v = url.value.trim();
            if (v && !/^https?:\/\/[^\s]+$/i.test(v)) { urlErr.textContent = '地址需以 http:// 或 https:// 开头'; urlErr.hidden = false; return; }
            try {
                const r = await Desk.prefs.set({ updateServerUrl: v });
                if ((r.prefs.updateServerUrl || '') !== v) { urlErr.textContent = '地址无效，未保存'; urlErr.hidden = false; return; }
                toast(v ? '更新服务器地址已保存' : '已恢复使用内置更新地址', 'success');
            } catch (e) { urlErr.textContent = K.errMsg(e); urlErr.hidden = false; }
        }, 'btn-sm', { dataset: { role: 'update-url-save' } });

        const isDesktop = !!(bridge && bridge.platform && bridge.platform !== 'web');
        if (isDesktop) {
            const savedPrefs = Desk.prefs.get() || {};
            const autoCheck = K.sw(Boolean(savedPrefs.autoCheckUpdates), async (value, input) => {
                try {
                    const result = await Desk.prefs.set({ autoCheckUpdates: value });
                    if (result && result.ok === false) throw new Error('保存失败');
                    toast(value ? '已开启启动时自动检查更新' : '已关闭启动时自动检查更新', 'success', 1800);
                } catch (e) {
                    input.checked = !value;
                    toast('保存失败：' + K.errMsg(e), 'error', 5000);
                }
            }, { 'aria-label': '程序启动时自动检查更新', dataset: { role: 'auto-check-updates' } });
            autoCheckRow = K.row({ id: 'autoCheckUpdates', title: '程序启动时自动检查更新',
                desc: '打开桌面程序后自动检查新版本，不会自动下载或安装。', control: autoCheck });
        }

        const node = h('div.set-stack',
            K.groupTitle('应用更新'),
            h('p.muted.small', '桌面程序、内置 Java 后端与随包运行时作为一个版本统一更新，下载后点击「重启并安装」生效。'),
            K.group(
                h('div.set-row', stateBox, actions),
                progWrap,
                releaseNotesRow,
                h('div.set-row.set-row-col',
                    h('div.set-row-title', '更新服务器地址'),
                    h('div.field-row.set-update-url-controls', preset, url, saveUrl), urlErr,
                    h('div.set-row-desc', '可选择预置更新源，也可以切换到自定义地址；留空使用安装包内置地址。此更新源统一提供桌面程序及内置组件的完整应用更新。')),
                autoCheckRow));
        return { node, dispose: () => { alive = false; if (off) off(); } };
    }

    Desk.settingsAbout = Object.assign(Desk.settingsAbout || {}, { appBlock, progress });
})();
