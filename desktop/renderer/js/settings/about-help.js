// 设置 · 关于 · 帮助：用户手册（应用内渲染 /docs/user_guide.md）与问题反馈。
(function () {
    const Desk = window.Desk;
    const { h, toast, modal } = Desk.ui;
    const K = Desk.setk;

    async function openGuide() {
        const body = h('div.md.set-guide', Desk.ui.loading());
        const controller = new AbortController();
        modal({ title: '用户手册', body, wide: true, actions: [{ label: '关闭' }], onClose: () => controller.abort() });
        try {
            const res = await Desk.api.fetch('/docs/user_guide.md', { signal: controller.signal });
            if (!res.ok) throw new Error(`HTTP ${res.status}`);
            const text = await res.text();
            if (controller.signal.aborted) return;
            body.replaceChildren();
            if (Desk.md && Desk.md.mount) Desk.md.mount(body, text, { guideImages: true, signal: controller.signal }); else body.textContent = text;
        } catch (e) {
            if (controller.signal.aborted) return;
            body.replaceChildren(Desk.ui.errorBox('用户手册加载失败：' + K.errMsg(e)));
        }
    }

    async function openFontLicense() {
        const body = h('div', Desk.ui.loading());
        const controller = new AbortController();
        modal({ title: 'HarmonyOS Sans 字体许可', body, wide: true, actions: [{ label: '关闭' }], onClose: () => controller.abort() });
        try {
            const res = await fetch(new URL('assets/fonts/harmonyos-sans-sc/LICENSE.txt', document.baseURI), { signal: controller.signal });
            if (!res.ok) throw new Error(`HTTP ${res.status}`);
            const text = await res.text();
            if (!controller.signal.aborted) body.replaceChildren(h('div.set-font-license', text.replace(/\0+$/g, '')));
        } catch (error) {
            if (!controller.signal.aborted) body.replaceChildren(Desk.ui.errorBox('字体许可读取失败：' + K.errMsg(error)));
        }
    }

    function helpBlock() {
        const title = h('input.input', { type: 'text', placeholder: '一句话概括问题或建议', maxlength: '120', dataset: { role: 'fb-title' } });
        const content = h('textarea.textarea', { rows: 6, placeholder: '请描述发生了什么、你期望的结果、复现步骤…', dataset: { role: 'fb-content' } });
        const pub = K.sw(false, null, { 'aria-label': '公开反馈' });
        const err = h('div.set-inline-err', { hidden: true, role: 'alert' });
        const publicList = h('div.set-feedback-list', { dataset: { role: 'fb-public-list' } });
        const myList = h('div.set-feedback-list', { dataset: { role: 'fb-my-list' } });
        let alive = true;
        let feedbackRemote = false;
        let configReady;

        function listFrom(result) {
            const list = Array.isArray(result) ? result : (result && (result.list || result.data));
            return Array.isArray(list) ? list : [];
        }

        function statusLabel(status) {
            if (status === 'completed') return '已完成';
            if (status === 'replied') return '已回复';
            if (status === 'deleted') return '已删除';
            return '处理中';
        }

        function formatTime(timestamp) {
            if (!timestamp) return '时间未知';
            const date = new Date(timestamp);
            return Number.isNaN(date.getTime()) ? '时间未知' : Desk.ui.fmt.dateTime(date);
        }

        function renderState(container, message, kind = 'muted') {
            container.replaceChildren(h('p.set-feedback-state', { class: kind }, message));
        }

        function renderList(container, list, emptyMessage) {
            container.replaceChildren();
            if (!list.length) {
                renderState(container, emptyMessage);
                return;
            }
            list.slice().sort((a, b) => (b.createdAt || 0) - (a.createdAt || 0)).forEach((feedback) => {
                const status = statusLabel(feedback.status);
                container.appendChild(h('button.set-feedback-item', {
                    type: 'button',
                    'aria-label': `查看反馈 ${feedback.title || '未命名反馈'}`,
                    onclick: () => showDetail(feedback.id),
                },
                h('span.set-feedback-item-title', feedback.title || '未命名反馈'),
                h('span.set-feedback-item-meta', `${feedback.reporter || '未知反馈人'} · ${formatTime(feedback.createdAt)}`),
                h('span.set-feedback-item-status', { 'data-status': feedback.status || 'open' }, `${status}${feedback.replies?.length ? ` · ${feedback.replies.length} 条回复` : ''}`)));
            });
        }

        function feedbackPath(size) {
            return feedbackRemote ? `/api/feedback/all?page=1&size=${size}` : '/api/feedback';
        }

        async function configureFeedback() {
            try {
                const config = await Desk.api.get('/api/config/agent');
                const url = String(config?.feedbackServerUrl || '').trim().replace(/\/+$/, '');
                feedbackRemote = Boolean(url && !/^https?:\/\/(?:localhost|127\.0\.0\.1|\[?::1\]?)(?:[:/]|$)/i.test(url));
            } catch (_) {
                feedbackRemote = false;
            }
        }

        async function loadList(container, scope) {
            if (!alive) return;
            renderState(container, '正在加载反馈…');
            try {
                await configReady;
                const result = await Desk.api.get(feedbackPath(scope === 'public' ? 100 : 500));
                if (!alive) return;
                let list = listFrom(result);
                if (scope === 'public') list = list.filter((item) => item.isPublic !== false);
                else {
                    const reporter = (Desk.state.auth?.username || 'desktop-user').trim();
                    list = list.filter((item) => item.reporter === reporter);
                }
                renderList(container, list, scope === 'public' ? '暂无公开反馈' : '暂无反馈记录');
            } catch (e) {
                if (alive) {
                    container.replaceChildren(h('div.set-feedback-error',
                        h('span', K.errMsg(e, '反馈加载失败')),
                        K.btn('重试', () => loadList(container, scope), 'btn-sm')));
                }
            }
        }

        async function loadFeedbackLists() {
            await Promise.all([loadList(publicList, 'public'), loadList(myList, 'mine')]);
        }

        async function showDetail(id) {
            const body = h('div.set-feedback-detail', Desk.ui.loading());
            const dialog = modal({ title: '反馈详情', body, wide: true, actions: [{ label: '关闭' }] });
            try {
                const feedback = await Desk.api.get('/api/feedback/' + encodeURIComponent(id));
                if (!body.isConnected) return;
                const replies = Array.isArray(feedback.replies) ? feedback.replies : [];
                body.replaceChildren(
                    h('div.set-feedback-detail-meta', `${feedback.reporter || '未知反馈人'} · ${formatTime(feedback.createdAt)} · ${feedback.version || '版本未知'}`),
                    h('p.set-feedback-detail-status', `状态：${statusLabel(feedback.status)}`),
                    h('pre.set-feedback-detail-content', feedback.content || ''),
                    replies.length ? h('div.set-feedback-replies',
                        h('strong', '回复'),
                        replies.map((reply) => h('div.set-feedback-reply',
                            h('div.set-feedback-detail-meta', `${reply.author || '管理员'} · ${formatTime(reply.createdAt)}`),
                            h('p', reply.content || '')))) : null,
                );
            } catch (e) {
                if (body.isConnected) body.replaceChildren(Desk.ui.errorBox('反馈详情加载失败：' + K.errMsg(e)));
            }
            return dialog;
        }

        const submit = K.btn('提交反馈', async () => {
            err.hidden = true;
            if (!title.value.trim() || !content.value.trim()) { err.textContent = '请填写标题和内容'; err.hidden = false; return; }
            submit.disabled = true;
            try {
                let version = 'unknown';
                try { version = (await window.glaDOS.getAppInfo()).version; } catch (_) { /* 忽略 */ }
                const auth = Desk.state.auth || {};
                const r = await Desk.api.post('/api/feedback', {
                    title: title.value.trim(), content: content.value.trim(),
                    version: 'desktop ' + version, reporter: auth.username || 'desktop-user', isPublic: pub.querySelector('input').checked,
                });
                toast('反馈已提交' + (r && r.id ? '（编号 ' + r.id + '）' : '') + '，感谢你的建议', 'success', 4000);
                title.value = ''; content.value = '';
                await loadFeedbackLists();
            } catch (e) { err.textContent = '提交失败：' + K.errMsg(e); err.hidden = false; }
            finally { submit.disabled = false; }
        }, 'btn-primary', { dataset: { role: 'fb-submit' } });

        const node = h('div.set-stack',
            K.groupTitle('用户手册'),
            K.group(K.row({ title: '阅读用户手册', desc: '功能介绍、常见问题与使用技巧。', control: K.btn('打开', openGuide, 'btn-sm', { dataset: { role: 'open-guide' } }) })),
            K.group(K.row({ title: '使用助手', desc: '打开助手对话框，了解操作步骤和设置入口。', control: K.btn('打开', () => Desk.assistant.enableAndOpen(), 'btn-sm', { dataset: { role: 'open-assistant' } }) })),
            K.group(K.row({ title: '首次使用引导', desc: '重新打开“登录 → 检测后端 → 配置模型”的三步引导。', control: K.btn('重新打开', () => {
                if (Desk.onboarding && Desk.onboarding.start) Desk.onboarding.start();
            }, 'btn-sm', { dataset: { role: 'restart-onboarding' } }) })),
            K.groupTitle('问题反馈'),
            h('div.card.set-form', K.field('标题', title), K.field('内容', content),
                K.row({ title: '公开展示', desc: '默认仅自己与管理员可见。', control: pub }),
                err, h('div.field-row', submit, h('span.small.muted', '将附带客户端版本号，不会上传日志或对话内容。'))),
            h('div.set-feedback-heading', h('span', '我的反馈'), K.btn('刷新', () => loadList(myList, 'mine'), 'btn-sm', { dataset: { role: 'fb-my-refresh' } })),
            h('div.set-feedback-panel', myList),
            h('div.set-feedback-heading', h('span', '公开反馈'), K.btn('刷新', () => loadList(publicList, 'public'), 'btn-sm', { dataset: { role: 'fb-public-refresh' } })),
            h('div.set-feedback-panel', publicList),
            K.groupTitle('字体许可'),
            K.group(K.row({ title: 'HarmonyOS Sans SC', desc: 'Copyright 2021 Huawei Device Co., Ltd. · 桌面界面随包使用该字体。',
                control: K.btn('查看许可', openFontLicense, 'btn-sm', { dataset: { role: 'font-license' } }) })));
        configReady = configureFeedback();
        loadFeedbackLists();
        return { node, dispose() { alive = false; } };
    }

    Desk.settingsAbout = Object.assign(Desk.settingsAbout || {}, { helpBlock, openGuide });
})();
