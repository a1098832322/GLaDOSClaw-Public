// 设置 · 外观与行为：主题、关闭窗口行为、开机自启、系统通知。偏好存 userData（D4），由主进程同步 nativeTheme / 自启项。
(function () {
    const Desk = window.Desk;
    const { h, toast } = Desk.ui;
    const K = Desk.setk;

    /** 顶层条目超过该数量时，打开系统对话框前先提示可改用应用内浏览（需求 §4.4）。 */
    const LARGE_DIR_ENTRIES = 50000;

    function render(box) {
        const holder = h('div.set-stack');
        box.append(K.title('外观', '主题、窗口行为与系统通知；开关和选择器修改后立即生效。', 'auto'), holder);

        function draw() {
            holder.innerHTML = '';
            const p = Desk.prefs.get() || {};
            const n = p.notifications || {};
            const isDesktop = !!(window.glaDOS && window.glaDOS.platform && window.glaDOS.platform !== 'web');

            async function save(patch, okMsg, rollback) {
                try {
                    const r = await Desk.prefs.set(patch);
                    if (r.ok === false && r.errors && Object.keys(r.errors).length) {
                        toast(Object.values(r.errors)[0], 'error', 5000);
                    } else if (okMsg) toast(okMsg, 'success', 1800);
                } catch (e) {
                    toast('保存失败：' + K.errMsg(e), 'error', 5000);
                    if (rollback) rollback();
                }
                draw();
            }

            // 默认工作空间：系统对话框 + 应用内浏览 + 手动输入 + 清除（需求 §7.2）。
            // Windows 的系统文件夹对话框在巨型目录/OneDrive 上会卡很久，所以主路径虽然是
            // 原生对话框，但必须给「浏览」和「粘贴路径」两条不依赖 shell 的退路。
            function drawDefaultWorkspace() {
                const saved = String(p.defaultWorkspacePath || '').trim();
                const isWindows = (window.glaDOS.platform || '') === 'win32';
                const input = h('input.input.set-workspace-input', {
                    type: 'text', value: saved, spellcheck: 'false', 'aria-label': '默认工作空间路径',
                    placeholder: '未设置（使用后端默认工作空间），可直接粘贴路径',
                });
                const err = h('div.set-inline-err', { dataset: { role: 'workspace-err' }, role: 'alert', hidden: true });
                const control = h('div.set-workspace-control');

                const showError = (message) => { err.textContent = message; err.hidden = false; };
                const clearError = () => { err.hidden = true; err.textContent = ''; };
                let committed = false;

                const report = (method, path, startedAt, fallback) => {
                    if (!window.glaDOS.reportDirectoryPick) return;
                    try {
                        window.glaDOS.reportDirectoryPick({ method, path, elapsedMs: Date.now() - startedAt, fallback: !!fallback });
                    } catch (_) { /* 审计失败不影响选择 */ }
                };

                // 手动输入：回车或失焦时校验（存在 / 是目录 / 在可浏览范围内），不合法不写回。
                async function commitInput() {
                    if (committed) return; // 保存后 draw() 会重建 DOM，旧节点上的 blur 不应重复提交
                    const value = input.value.trim();
                    if (value === saved) { clearError(); committed = true; return; }
                    if (!value) { committed = true; await save({ defaultWorkspacePath: '' }, '已恢复使用后端默认工作空间'); return; }
                    const startedAt = Date.now();
                    try {
                        const result = await Desk.DirPicker.validatePath(value);
                        committed = true;
                        clearError();
                        report('manual', result.path || value, startedAt);
                        await save({ defaultWorkspacePath: result.path || value }, '默认工作空间已设置');
                    } catch (e) {
                        showError(e && e.message ? e.message : '该路径不可用');
                    }
                }

                async function browse() {
                    const startedAt = Date.now();
                    const picked = await Desk.DirPicker.open({
                        initialPath: input.value.trim() || saved || p.workspacePickerPath || '',
                        title: '选择默认工作空间',
                    });
                    if (!picked) return;
                    clearError();
                    report('browse', picked, startedAt);
                    await save({ defaultWorkspacePath: picked }, '默认工作空间已设置');
                }

                // 大目录预警（需求 §4.4）：选项数超过阈值时先问一句，别让用户白等几分钟。
                async function largeDirectory(target) {
                    try {
                        const stat = await Desk.api.get('/api/fs/stat?path=' + encodeURIComponent(target) + '&count=1');
                        if (stat.entryCountTruncated || stat.entryCount > LARGE_DIR_ENTRIES) return stat.entryCount;
                    } catch (_) { /* 探测失败不拦路，照常打开对话框 */ }
                    return 0;
                }

                const choose = K.btn('选择文件夹', async () => {
                    if (!window.glaDOS.pickDirectory) { toast('当前环境不支持系统文件夹选择器', 'warning'); return; }
                    const target = input.value.trim() || saved || p.workspacePickerPath || '';
                    const startedAt = Date.now();
                    choose.disabled = true;
                    try {
                        let fallback = false;
                        const count = target ? await largeDirectory(target) : 0;
                        if (count) {
                            const size = count >= LARGE_DIR_ENTRIES ? '超过 5 万个' : count + ' 个';
                            const useBrowse = await Desk.ui.confirm({
                                title: '该目录较大',
                                message: `该目录顶层有${size}条目，系统对话框可能长时间无响应。是否改用应用内浏览？`,
                                confirmLabel: '改用应用内浏览',
                                cancelLabel: '继续用系统对话框',
                            });
                            if (useBrowse) { choose.disabled = false; await browse(); return; }
                            fallback = true;
                        }
                        const result = await window.glaDOS.pickDirectory(target || undefined);
                        if (!result || !result.ok || !result.path) return;
                        report('native', result.path, startedAt, fallback);
                        await save({ defaultWorkspacePath: result.path }, '默认工作空间已设置');
                    } catch (e) { toast('设置默认工作空间失败：' + K.errMsg(e), 'error', 5000); }
                    finally { choose.disabled = false; }
                }, 'btn-primary');

                // 应用内目录浏览器是 beta.10 之后新增的兜底入口，打 BETA 标记。
                const browseBtn = isWindows ? K.btn('浏览', browse, '', { title: '用应用内选择器浏览（大目录不会卡）' }) : null;
                if (browseBtn) Desk.ui.markBeta(browseBtn, { title: '「应用内目录浏览」为测试版功能' });
                const clear = h('button.btn.btn-ghost.btn-icon', {
                    type: 'button', title: '清除默认工作空间', 'aria-label': '清除默认工作空间',
                    disabled: !saved, html: Desk.icon('x'),
                    onclick: () => save({ defaultWorkspacePath: '' }, '已恢复使用后端默认工作空间'),
                });

                input.addEventListener('keydown', (e) => {
                    if (e.key === 'Enter') { e.preventDefault(); commitInput(); }
                    if (e.key === 'Escape') { input.value = saved; clearError(); input.blur(); }
                });
                // 只在焦点真正离开这组控件时校验：点「选择文件夹 / 浏览 / 清除」会先触发 blur，
                // 若此时校验失败并重绘，用户那一次点击就被吞掉了。
                input.addEventListener('blur', (e) => {
                    if (control.contains(e.relatedTarget)) return;
                    if (input.value.trim() !== saved) commitInput();
                });

                holder.appendChild(K.groupTitle('桌面新对话'));
                holder.appendChild(K.group(K.row({
                    id: 'defaultWorkspace',
                    title: '默认工作空间',
                    desc: '下次创建新对话时自动使用；只影响桌面端前端创建默认值，已有会话不变。',
                    control,
                })));
                control.append(input, err, h('div.set-actions', choose, browseBtn, clear));
            }

            const theme = K.segmented([{ value: 'system', label: '跟随系统' }, { value: 'light', label: '亮色' }, { value: 'dark', label: '暗色' }],
                p.theme || 'system', (v) => { Desk.theme.apply(v); save({ theme: v }, '主题已切换'); }, { 'aria-label': '主题', dataset: { role: 'theme' } });

            holder.appendChild(K.group(K.row({ title: '主题', desc: '默认跟随系统明暗；也可固定为亮色或暗色。', control: theme })));

            holder.appendChild(K.groupTitle('窗口'));
            const autoErr = h('div.set-inline-err', { dataset: { role: 'autolaunch-err' }, hidden: true, role: 'alert' });
            const autoRow = K.row({ id: 'autoLaunch', title: '开机自启', desc: '登录系统后自动在托盘中启动。',
                control: K.sw(p.autoLaunch, async (v, input) => {
                    const r = await Desk.prefs.set({ autoLaunch: v }).catch((e) => ({ errors: { autoLaunch: K.errMsg(e) } }));
                    if (r.errors && r.errors.autoLaunch) {
                        input.checked = !v;
                        autoErr.textContent = r.errors.autoLaunch; autoErr.hidden = false;
                        toast(r.errors.autoLaunch, 'warning', 5000);
                    } else { autoErr.hidden = true; toast(v ? '已开启开机自启' : '已关闭开机自启', 'success', 1800); }
                }, { 'aria-label': '开机自启' }) });
            autoRow.querySelector('.set-row-main').appendChild(autoErr);
            holder.appendChild(K.group(
                K.row({ id: 'closeToTray', title: '关闭窗口时最小化到托盘', desc: p.closeToTray ? '点 × 后应用在后台继续运行，可从托盘退出。' : '点 × 将完全退出应用并停止后端。',
                    control: K.sw(p.closeToTray, (v) => save({ closeToTray: v }, v ? '关闭窗口将最小化到托盘' : '关闭窗口将完全退出'), { 'aria-label': '关闭窗口时最小化到托盘' }) }),
                autoRow));

            if (isDesktop) {
                drawDefaultWorkspace();
            }

            holder.appendChild(K.groupTitle('系统通知'));
            const notif = (key, title, desc) => K.row({ id: 'notif-' + key, title, desc, control: K.sw(n[key], (v) => save({ notifications: { [key]: v } }, null), { 'aria-label': title }) });
            holder.appendChild(K.group(
                notif('approval', '审批请求', '有操作需要你批准时通知，点击通知直达该会话。'),
                notif('question', 'AI 提问', 'AI 等待你回答问题时通知，点击通知打开来源会话。'),
                notif('taskDone', '任务完成', '定时任务、子代理等长任务完成时通知。'),
                notif('busyIdle', '对话回复完成', '对话回复完成时通知，点击通知打开对应会话。')));
            holder.appendChild(h('p.muted.small', '应用在前台时不会弹出通知。'));
        }

        draw();
        const off = Desk.bus.on('prefs', () => { /* 外部变更（例如托盘）时刷新开关状态 */
            if (!holder.contains(document.activeElement) || document.activeElement === document.body) draw();
        });
        // 原生对话框 30s 未返回时提示改用「浏览」。主进程只发提示，不改变 pickDirectory 的等待与返回值。
        const offSlow = (window.glaDOS && window.glaDOS.platform === 'win32' && window.glaDOS.onPickDirectorySlow)
            ? window.glaDOS.onPickDirectorySlow(() => toast('系统文件夹对话框已等待 30 秒，可关闭它并改用「浏览」。', 'warning', 8000))
            : null;
        return () => { off(); if (offSlow) offSlow(); };
    }

    Desk.settings.register({ id: 'appearance', title: '外观', icon: 'sun', order: 70, render });
})();
