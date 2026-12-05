// 对话页（DSK-14 / DSK-30 / DSK-36）：左栏会话列表 · 中栏对话流 + 输入区 · 右栏 Agent 活动面板。
//
// 设计要点：
//   - 每个会话拥有独立的消息容器（sess.el），切换会话只切换显示，因此后台会话的流式输出不会因切换而丢失；
//   - 页面本身由路由保持挂载，切到别的页再切回时流也不会中断；
//   - 流式协议：POST /api/chat/stream → SSE，每条 data 是 JSON 事件（type=CONTENT/THINKING/TOOL_START/TOOL_END/…），
//     以 [DONE] 结束，[ERROR]xxx 表示服务端错误；中止：POST /api/chat/abort {sessionId} 后再 abort 本地请求；
//   - 子模块：chat-activity.js（右栏）、chat-approvals.js（审批卡/轮询）、chat-composer.js（输入区与工具行）。
(function () {
    const Desk = window.Desk;
    const { h, fmt } = Desk.ui;
    const P = Desk.chatParts = Desk.chatParts || {};

    const LS_SESSION = 'desk.chat.session';
    const LS_ACT_OPEN = 'desk.chat.activityOpen';
    const LS_GROUPS = 'desk.chat.collapsedGroups';
    const LS_CUSTOM_GROUPS = 'desk.chat.customGroups';
    const LS_SESSION_GROUPS = 'desk.chat.sessionGroups';
    const LS_GROUP_ORDER = 'desk.chat.groupOrder';
    // 三栏（会话 248 + 活动 300 + 对话）在内容区宽度不足时收成「窄」布局：活动面板改为浮层。
    // 阈值按内容区宽度衡量（窗口宽 - 左侧图标导航 --nav-w 68px），因此要明显低于默认窗口 1280，
    // 否则默认窗口一进来就被判为窄、活动面板被强制收起。默认内容区约 1096px，取 1024 留出余量。
    const NARROW_PX = 1024;
    const MAX_STREAM_CHARS = 512 * 1024;
    const IMAGE_EXT = /\.(png|jpe?g|gif|webp)$/i;
    const MEDIA_EXT = { image: /\.(png|jpe?g|gif|webp|svg)$/i, video: /\.(mp4|m4v|webm|mov|avi|mkv|mpe?g|3gp)$/i, audio: /\.(mp3|m4a|aac|wav|ogg|oga|opus|flac)$/i, html: /\.(html?|xhtml)$/i };

    const S = {
        root: null, el: {},
        sessions: [],               // 普通/专家 Web 会话与受保护的渠道会话摘要
        byId: new Map(),            // id → Sess
        deleted: new Set(),         // 已成功删除的 id，阻止旧列表和深链接恢复会话
        listRequest: 0,
        cur: null,
        filter: '', collapsedGroups: new Set(), customGroups: [], sessionGroups: new Map(), groupOrder: [],
        listState: 'loading',       // loading | ok | error
        listError: '', petSessionId: '', petTaskState: '', petEnabled: null, petRevision: 0,
        actOpen: true, outlineOpen: false, outlineDismissBound: false, narrow: false,
        lastBusy: false,
        approvals: [], questions: [], mediaConfirmations: [], dragSessionId: '', dragGroupId: '',
        shown: false,
        handledNew: '', handledSession: '', handledApproval: '',
    };
    let comp = null, panel = null, poller = null, questionPoller = null, mediaConfirmationPoller = null, mention = null;

    // ================= 工具函数 =================
    const backendUp = () => !Desk.state.backend || Desk.state.backend.state === 'running';
    const newId = () => 'web:' + Date.now();
    const fileUrl = (p) => '/api/files/' + String(p).split('/').map(encodeURIComponent).join('/');
    const baseName = (p) => String(p || '').split(/[\\/]/).pop();
    function mediaKind(name, type) {
        const mime = String(type || '').toLowerCase();
        if (/^(image|video|audio)\//.test(mime)) return mime.split('/')[0];
        const clean = String(name || '').split(/[?#]/)[0];
        return Object.keys(MEDIA_EXT).find((kind) => MEDIA_EXT[kind].test(clean)) || '';
    }
    function mediaApiPath(reference, sessionKey) {
        const ref = String(reference || '');
        if (/^\/api\/files\//i.test(ref)) return ref;
        if (/^uploads\//i.test(ref)) return fileUrl(ref);
        if (/^(?:\/|[A-Za-z]:[\\/]|\\\\)/.test(ref)) {
            return '/api/local-file?path=' + encodeURIComponent(ref) + (sessionKey ? '&sessionKey=' + encodeURIComponent(sessionKey) : '');
        }
        if (/^file:/i.test(ref)) {
            const url = new URL(ref);
            if (url.hostname && url.hostname !== 'localhost') throw new Error('无法预览远程文件路径');
            let path = decodeURIComponent(url.pathname);
            if (window.glaDOS?.platform === 'win32' && /^\/[A-Za-z]:\//.test(path)) path = path.slice(1);
            return '/api/local-file?path=' + encodeURIComponent(path) + (sessionKey ? '&sessionKey=' + encodeURIComponent(sessionKey) : '');
        }
        throw new Error('此文件地址不能在对话中预览');
    }
    function attachmentApiPath(reference, sessionKey) {
        const ref = String(reference || '');
        const upload = ref.replace(/\\/g, '/').match(/(?:^|\/)uploads\/(.+)$/i);
        return upload ? fileUrl('uploads/' + upload[1]) : mediaApiPath(ref, sessionKey);
    }
    function localReferencePath(reference, workspace) {
        const ref = String(reference || '');
        if (/^file:/i.test(ref)) {
            const u = new URL(ref); let value = decodeURIComponent(u.pathname);
            if (window.glaDOS?.platform === 'win32' && /^\/[A-Za-z]:\//.test(value)) value = value.slice(1);
            return value;
        }
        if (/^\/api\/files\/uploads\//i.test(ref)) return workspace + '/uploads/' + ref.split('/uploads/')[1];
        if (/^(?:\/|[A-Za-z]:[\\/]|\\\\)/.test(ref)) return ref;
        if (!workspace || /^https?:/i.test(ref)) return '';
        return workspace + '/' + ref.replace(/^\.?[\\/]/, '').replace(/\\/g, '/');
    }
    function openHtmlReference(reference, sessionKey, workspace, system = false, choose = false) {
        const file = localReferencePath(reference, workspace);
        if (!file) { Desk.ui.toast('无法定位此 HTML 文件', 'warning'); return; }
        if (choose) {
            Desk.ui.modal({ title: '打开 HTML 页面', body: h('p.small.muted', '选择打开方式。端内预览会保留页面 JavaScript。'), actions: [
                { label: '端内预览', kind: 'primary', onClick: () => openHtmlReference(reference, sessionKey, workspace) },
                { label: '系统浏览器', onClick: () => openHtmlReference(reference, sessionKey, workspace, true) },
                { label: '文件管理器', onClick: () => Desk.files.reveal(file) },
                { label: '关闭' },
            ] });
            return;
        }
        Promise.resolve(system ? Desk.files.openBrowser(file) : Desk.files.previewLocal(file)).then((r) => {
            if (r && r.ok === false) Desk.ui.toast(r.error || '打开 HTML 失败', 'error');
        });
    }
    P.attachmentApiPath = attachmentApiPath;
    function previewMedia({ src, reference, kind, name, sessionKey }) {
        const title = name || ({ image: '图片', video: '视频', audio: '音频' }[kind] || '媒体');
        const status = h('div.small.muted', '正在加载媒体...');
        const media = kind === 'image' ? h('img.chat-preview-img', { alt: title })
            : h(kind + '.chat-preview-media', { controls: true, preload: 'metadata', 'aria-label': title });
        let scale = 1;
        const zoomValue = kind === 'image' ? h('span.chat-preview-zoom-value', '100%') : null;
        const zoomOut = kind === 'image' ? h('button.btn.btn-ghost.btn-icon.btn-sm', { type: 'button', title: '缩小', 'aria-label': '缩小', html: Desk.icon('zoom-out') }) : null;
        const zoomReset = kind === 'image' ? h('button.btn.btn-ghost.btn-sm', { type: 'button', title: '重置为 100%', 'aria-label': '重置为 100%' }, '100%') : null;
        const zoomIn = kind === 'image' ? h('button.btn.btn-ghost.btn-icon.btn-sm', { type: 'button', title: '放大', 'aria-label': '放大', html: Desk.icon('zoom-in') }) : null;
        const stage = kind === 'image' ? h('div.chat-preview-stage', { tabindex: '0', 'aria-label': '图片预览区域' }, media) : media;
        const updateZoom = () => {
            if (kind !== 'image') return;
            media.style.transform = `scale(${scale})`;
            zoomValue.textContent = `${Math.round(scale * 100)}%`;
            zoomOut.disabled = scale <= 0.25;
            zoomReset.disabled = scale === 1;
            zoomIn.disabled = scale >= 4;
        };
        const changeZoom = (delta) => {
            scale = Math.max(0.25, Math.min(4, Math.round((scale + delta) * 4) / 4));
            updateZoom();
        };
        if (kind === 'image') {
            zoomOut.addEventListener('click', () => changeZoom(-0.25));
            zoomReset.addEventListener('click', () => { scale = 1; updateZoom(); });
            zoomIn.addEventListener('click', () => changeZoom(0.25));
            stage.addEventListener('keydown', (event) => {
                if (event.key === '+' || event.key === '=') { event.preventDefault(); changeZoom(0.25); }
                else if (event.key === '-') { event.preventDefault(); changeZoom(-0.25); }
                else if (event.key === '0') { event.preventDefault(); scale = 1; updateZoom(); }
            });
            stage.addEventListener('wheel', (event) => {
                if (!event.ctrlKey && !event.metaKey) return;
                event.preventDefault();
                changeZoom(event.deltaY < 0 ? 0.25 : -0.25);
            }, { passive: false });
            updateZoom();
        }
        const previewBody = kind === 'image'
            ? h('div.chat-media-preview', status, h('div.chat-preview-toolbar', zoomOut, zoomValue, zoomReset, zoomIn), stage)
            : h('div.chat-media-preview', status, media);
        let ownedUrl = '', closed = false;
        const workspace = sessionKey && S.byId.get(sessionKey)?.workspacePath;
        const localFile = localReferencePath(reference, workspace);
        const modal = Desk.ui.modal({ title, wide: true, body: previewBody, actions: [
            { label: '下载', onClick: () => downloadMedia({ src: media.src || src, reference, kind, name: name || mediaDownloadName(reference, kind), sessionKey }) },
            localFile ? { label: '文件管理器', onClick: () => Desk.files.reveal(localFile) } : null,
            { label: '关闭' },
        ].filter(Boolean), onClose: () => {
            closed = true;
            if (kind !== 'image') { media.pause(); media.removeAttribute('src'); media.load(); }
            if (ownedUrl) URL.revokeObjectURL(ownedUrl);
        } });
        modal.el.setAttribute('aria-label', title);
        media.addEventListener(kind === 'image' ? 'load' : 'loadedmetadata', () => { status.textContent = ''; });
        media.addEventListener('error', () => { status.textContent = '无法预览此文件，文件可能损坏或当前环境不支持该格式。'; });
        if (src) media.src = src;
        else {
            try {
                Desk.api.blobUrl(mediaApiPath(reference, sessionKey)).then((url) => {
                    if (closed) { URL.revokeObjectURL(url); return; }
                    ownedUrl = url; media.src = url;
                }).catch(() => { if (!closed) status.textContent = '加载失败，文件可能不存在或无权访问。'; });
            } catch (err) { status.textContent = err.message; }
        }
    }
    function mediaDownloadName(reference, kind) {
        const ref = String(reference || '').split(/[?#]/)[0];
        const name = baseName(ref);
        if (name && name !== '.' && name !== '/' && !/^data:/i.test(name)) return name;
        return `generated-${kind}.${kind === 'image' ? 'png' : kind === 'video' ? 'mp4' : 'mp3'}`;
    }
    async function downloadMedia({ src, reference, kind, name, sessionKey }) {
        let url = src || '';
        let ownedUrl = false;
        try {
            if (!url || (!/^blob:|^data:/i.test(url) && !/^https?:/i.test(url))) {
                url = await Desk.api.blobUrl(mediaApiPath(reference, sessionKey));
                ownedUrl = true;
            }
            const anchor = h('a', { href: url, download: name || mediaDownloadName(reference, kind), style: { display: 'none' } });
            document.body.appendChild(anchor);
            anchor.click();
            anchor.remove();
            if (ownedUrl) setTimeout(() => URL.revokeObjectURL(url), 30000);
        } catch (err) {
            if (ownedUrl && url) URL.revokeObjectURL(url);
            Desk.ui.toast('下载媒体失败：' + (err.message || '文件加载失败'), 'error');
        }
    }
    P.previewMedia = previewMedia;
    P.mediaKind = mediaKind;
    const workspaceName = (p) => { const s = String(p || '').replace(/[\\/]+$/, ''); return s.split(/[\\/]/).pop() || s; };
    const sessionWorkspace = (server) => String((server && ((server.metadata && server.metadata.workspacePath) || server.workspacePath)) || '').trim();
    const stripSuffix = (t) => String(t || '').replace(/\n\n\[本轮上传附件\][\s\S]*$/, '').replace(/\n\n\[图片内容描述\][\s\S]*$/, '').replace(/^\[图片内容描述\][\s\S]*$/, '');
    // 工具回传的图片在会话存储里是 role=user（协议要求图片挂在 user 消息上），
    // 历史接口用 origin=tool_media 标注；旧数据/旧后端按固定文案兜底识别。
    const TOOL_MEDIA_RE = /^（([A-Za-z0-9_.\-]+) (加载的图片|生成的图片)：([\s\S]*)）$/;
    const isToolMediaMessage = (m) => {
        if (!m || m.role !== 'user') return false;
        if (m.origin === 'tool_media') return true;
        return !!((m.images || []).length) && TOOL_MEDIA_RE.test(String(m.content || '').trim());
    };
    const toolMediaInfo = (m) => {
        const match = String(m.content || '').trim().match(TOOL_MEDIA_RE);
        return {
            tool: m.toolName || (match && match[1]) || '工具',
            action: m.mediaAction || (match && match[2] === '生成的图片' ? 'generate' : 'load'),
            names: (match && match[3]) || '',
        };
    };
    const rewriteLocal = (t) => String(t || '').replace(/file:\/\/\/(?:(?:\.\.\/)*)?(uploads\/[^\s)"'<>]+)/g, '/api/files/$1');
    const clip = (t, n) => { const s = String(t || '').replace(/\s+/g, ' ').trim(); return s.length > n ? s.slice(0, n) + '…' : s; };

    const isChannelSession = (sess) => !!(sess.server && sess.server.protected === true && !sess.id.startsWith('web:'));
    const channelName = (sess) => String((sess.server && sess.server.channel) || sess.id.split(':')[0]);
    const channelLabel = (sess) => ({ qq: 'QQ', qqbot: 'QQ Bot', wechat: '微信', wecom: '企业微信', dingtalk: '钉钉', feishu: '飞书', telegram: 'Telegram', discord: 'Discord', slack: 'Slack' }[channelName(sess)] || channelName(sess));
    const isExpertSession = (sess) => !!(sess.expert || (sess.server && sess.server.metadata && sess.server.metadata.conversationGroup === 'expert_team'));
    const sessionKind = (sess) => isChannelSession(sess) ? 'channel' : isExpertSession(sess) ? 'expert' : 'standard';
    const desktopShell = () => !!(window.glaDOS && window.glaDOS.platform && window.glaDOS.platform !== 'web');
    const isPetSession = (sess) => !!(desktopShell() && sess && S.petSessionId && sess.id === S.petSessionId);
    const inputDisabledReason = (sess) => isPetSession(sess) && S.petEnabled === false ? '桌宠未启用，请在设置中显示桌宠后对话' : '';
    const SESSION_GROUPS = [
        { id: 'pinned', label: '置顶', icon: 'pin' },
        { id: 'starred', label: '收藏', icon: 'star' },
        { id: 'expert', label: '专家对话', icon: 'users' },
        { id: 'channel', label: '渠道对话', icon: 'radio' },
        { id: 'pet', label: '桌宠', icon: 'chat' },
        { id: 'standard', label: '最近对话', icon: 'chat' },
    ];
    function customGroupFor(sess) {
        if (!desktopShell() || !sess || isChannelSession(sess)) return null;
        const id = S.sessionGroups.get(sess.id);
        return S.customGroups.some((group) => group.id === id) ? id : null;
    }

    // 渠道由后端标记；桌面端允许用户分组覆盖系统自动分组，多重身份仍保留在徽标中。
    const sessionGroup = (sess) => isPetSession(sess) ? 'pet' : isChannelSession(sess) ? 'channel' : customGroupFor(sess) || (sess.pinned ? 'pinned' : sess.starred ? 'starred' : sessionKind(sess));
    function defaultGroupOrder() {
        const system = SESSION_GROUPS.filter((group) => group.id !== 'pinned' && group.id !== 'pet');
        if (desktopShell() && S.petSessionId) system.splice(system.findIndex((group) => group.id === 'standard'), 0, SESSION_GROUPS.find((group) => group.id === 'pet'));
        const standard = system.find((group) => group.id === 'standard');
        return [...system.filter((group) => group.id !== 'standard').map((group) => group.id), ...(desktopShell() ? S.customGroups.map((group) => group.id) : []), standard?.id].filter(Boolean);
    }
    function groupById(id) {
        return SESSION_GROUPS.find((group) => group.id === id) || S.customGroups.find((group) => group.id === id) || null;
    }
    function normalizeGroupOrder() {
        const defaults = defaultGroupOrder();
        const available = new Set(defaults);
        const current = Array.isArray(S.groupOrder) ? S.groupOrder : [];
        const order = [...new Set(current.filter((id) => id !== 'pinned' && available.has(id)))];
        defaults.forEach((id, index) => {
            if (order.includes(id)) return;
            const next = order.findIndex((existing) => defaults.indexOf(existing) > index);
            if (next < 0) order.push(id); else order.splice(next, 0, id);
        });
        S.groupOrder = order;
    }
    const allSessionGroups = () => desktopShell()
        ? [SESSION_GROUPS[0], ...S.groupOrder.map(groupById).filter((group) => group && (group.id !== 'pet' || S.petSessionId))]
        : SESSION_GROUPS.filter((group) => group.id !== 'pet');

    const canCreateInGroup = (groupId) => groupId === 'pinned' || groupId === 'starred'
        || groupId === 'standard' || String(groupId || '').startsWith('custom:');

    function loadCustomGroups() {
        if (!desktopShell()) return;
        try {
            const groups = JSON.parse(localStorage.getItem(LS_CUSTOM_GROUPS) || '[]');
            S.customGroups = Array.isArray(groups) ? groups.filter((group) => group && /^custom:/.test(group.id) && typeof group.label === 'string' && group.label.trim()).map((group) => ({ ...group, label: group.label.trim().slice(0, 40) })).slice(0, 50) : [];
            const memberships = JSON.parse(localStorage.getItem(LS_SESSION_GROUPS) || '{}');
            S.sessionGroups = new Map(Object.entries(memberships && typeof memberships === 'object' ? memberships : {}));
            const order = JSON.parse(localStorage.getItem(LS_GROUP_ORDER) || '[]');
            S.groupOrder = Array.isArray(order) ? order.filter((id) => typeof id === 'string') : [];
            normalizeGroupOrder();
        } catch (_) { S.customGroups = []; S.sessionGroups = new Map(); S.groupOrder = []; normalizeGroupOrder(); }
    }

    function saveCustomGroups() {
        if (!desktopShell()) return;
        try {
            localStorage.setItem(LS_CUSTOM_GROUPS, JSON.stringify(S.customGroups));
            localStorage.setItem(LS_SESSION_GROUPS, JSON.stringify(Object.fromEntries(S.sessionGroups)));
            localStorage.setItem(LS_GROUP_ORDER, JSON.stringify(S.groupOrder));
        } catch (_) { /* 本地存储不可用时仅保持当前页状态 */ }
    }

    function moveGroupBefore(groupId, targetId) {
        if (!desktopShell() || !groupId || !targetId || groupId === 'pinned' || targetId === 'pinned' || groupId === targetId) return;
        normalizeGroupOrder();
        const from = S.groupOrder.indexOf(groupId);
        if (from < 0 || S.groupOrder.indexOf(targetId) < 0) return;
        S.groupOrder.splice(from, 1);
        S.groupOrder.splice(S.groupOrder.indexOf(targetId), 0, groupId);
        S.dragGroupId = '';
        saveCustomGroups();
        renderSessions();
    }

    function sessionUpdatedAt(sess) {
        const raw = sess.server && sess.server.updated;
        const serverTime = typeof raw === 'number' ? raw : Date.parse(raw);
        return Math.max(Number.isFinite(serverTime) ? serverTime : 0, sess.localUpdatedAt || 0);
    }

    function desktopDefaultWorkspace() {
        if (!window.glaDOS || !window.glaDOS.platform || window.glaDOS.platform === 'web') return '';
        const prefs = Desk.prefs && Desk.prefs.get ? Desk.prefs.get() : Desk.state.prefs;
        return String((prefs && prefs.defaultWorkspacePath) || '').trim();
    }

    function sessionTags(sess) {
        const tag = (kind, icon, text) => h('span.chat-session-badge', { dataset: { kind }, title: text },
            h('span', { html: Desk.icon(icon) }), h('span.chat-session-badge-label', text));
        const tags = [];
        if (isPetSession(sess)) tags.push(tag('pet', 'bot', '桌宠'));
        if (isChannelSession(sess)) tags.push(tag('channel', 'radio', '渠道 · ' + channelLabel(sess)));
        else {
            if (sess.pinned) tags.push(tag('pinned', 'pin', '置顶'));
            if (sess.starred) tags.push(tag('starred', 'star', '收藏'));
            if (isExpertSession(sess)) tags.push(tag('expert', 'users', sess.expert
                ? '专家 · ' + (sess.expert.expertNameSnapshot || sess.expert.expertName || sess.expert.expertId) : '专家对话'));
        }
        return tags.length ? h('span.chat-session-tags', tags) : null;
    }

    function normalizeMessageIds(value) {
        const values = Array.isArray(value) ? value : [value];
        return [...new Set(values.map((id) => String(id || '').trim()).filter(Boolean))];
    }

    function messageIdsForElement(el) {
        if (!el) return [];
        try {
            const ids = JSON.parse(el.dataset.messageIds || '[]');
            if (Array.isArray(ids) && ids.length) return normalizeMessageIds(ids);
        } catch (_) {}
        return el.dataset.messageId ? [el.dataset.messageId] : [];
    }

    function sessionExportText(sess, selectedIds) {
        const rows = [...sess.el.querySelectorAll('.chat-msg')].filter((el) => !selectedIds || messageIdsForElement(el).some((id) => selectedIds.has(id))).map((el) => {
            const role = el.dataset.role === 'user' ? '用户' : '助手';
            const text = el.dataset.role === 'user'
                ? (el.querySelector('.chat-user-text') || el).textContent
                : (el.querySelector('.chat-bubble') || el).innerText;
            return `## ${role}\n\n${String(text || '').trim()}`;
        });
        return `# ${sessTitle(sess)}\n\n${rows.join('\n\n')}`;
    }

    async function copySession(sess) {
        try {
            await Desk.clipboard.writeText(sessionExportText(sess));
            Desk.ui.toast('会话内容已复制', 'success', 1800);
        } catch (_) { Desk.ui.toast('复制失败', 'error'); }
    }

    function selectableRows(sess) {
        return [...sess.el.querySelectorAll('.chat-msg')].filter((el) => messageIdsForElement(el).length);
    }

    function selectedRows(sess) {
        return selectableRows(sess).filter((el) => messageIdsForElement(el).some((id) => sess.selectedMessages.has(id)));
    }

    async function exportSelectedMessages(sess) {
        if (sess.exporting || sess.selectionLoading) return;
        const selected = selectedRows(sess);
        if (!selected.length) { Desk.ui.toast('请先选择消息', 'info'); return; }
        sess.exporting = true;
        renderHead();
        try {
            const originals = new Map((sess.messages || []).map((message) => [message.messageId, message]));
            const rows = selected.map((el) => {
                const messages = messageIdsForElement(el).map((id) => originals.get(id)).filter(Boolean);
                if (!messages.length) throw new Error('消息内容已更新，请重新进入导出选择。');
                return {
                    role: el.dataset.role,
                    content: messages.map((message) => el.dataset.role === 'user' ? stripSuffix(message.content) : rewriteLocal(String(message.content || ''))).filter(Boolean).join('\n\n'),
                    images: messages.flatMap((message) => [...(message.images || []), ...(el.dataset.role === 'user' ? message.referenceImages || [] : [])]),
                    createdAt: messages[0].createdAt || '',
                };
            });
            if (!window.glaDOS || !window.glaDOS.exportChat) throw new Error('请在 GLaDOS 桌面客户端中导出对话。');
            const payload = await Desk.chatExport.prepare(sessTitle(sess), rows, sess.exportFormat, sess.id);
            const result = await window.glaDOS.exportChat(payload);
            if (!result || !result.ok) throw new Error(result && result.error || '导出失败，请重试。');
            if (result.canceled) return;
            stopMessageSelection(sess);
            Desk.ui.toast('选中消息已导出', 'success', 1800);
        } catch (err) {
            Desk.ui.toast('导出失败：' + (err.message || '请重试'), 'error', 5000);
        } finally {
            sess.exporting = false;
            renderHead();
        }
    }

    async function startMessageSelection(sess, action) {
        if (!sess || sess.exporting || sess.selectionLoading) return;
        if (action === 'delete' && isChannelSession(sess)) return;
        if (sess.run) { Desk.ui.toast('请等待当前回复结束后再选择消息。', 'info'); return; }
        sess.selectMode = true;
        sess.selectAction = action || 'export';
        sess.selectedMessages.clear();
        sess.selectionLoading = true;
        updateMessageControls(sess);
        try {
            if (!sess.draft) {
                sess.loaded = false;
                await loadHistory(sess);
                if (!sess.loaded) { stopMessageSelection(sess); return; }
            }
        } finally {
            sess.selectionLoading = false;
            sess.pinnedBottom = false;
            updateMessageControls(sess);
            requestAnimationFrame(() => { sess.el.scrollTop = 0; });
        }
    }

    function stopMessageSelection(sess) {
        if (!sess) return;
        sess.selectMode = false;
        sess.selectAction = null;
        sess.selectedMessages.clear();
        updateMessageControls(sess);
    }

    async function deleteSelectedMessages(sess) {
        const ids = [...sess.selectedMessages];
        if (!ids.length) { Desk.ui.toast('请先选择消息', 'info'); return; }
        if (!await Desk.ui.confirm({ title: '删除消息', message: `确定删除选中的 ${ids.length} 条消息吗？此操作无法恢复。`, confirmLabel: '删除', danger: true })) return;
        try {
            await Desk.api.del(`/api/sessions/${encodeURIComponent(sess.id)}/messages`, { messageIds: ids });
            stopMessageSelection(sess);
            sess.loaded = false;
            await loadHistory(sess);
            Desk.ui.toast('消息已删除', 'success');
        } catch (err) { Desk.ui.toast('删除消息失败：' + (err.message || '请求失败'), 'error'); }
    }

    function messageMenu(sess, el, messageId, text) {
        const anchor = el.querySelector('.chat-msg-more');
        if (!anchor) return;
        Desk.ui.menu(anchor, [
            { label: '复制消息', onClick: () => Desk.clipboard.writeText(text || '').then(() => Desk.ui.toast('消息已复制', 'success', 1200)) },
            { label: sess.selectedMessages.has(messageId) ? '取消选择' : '选择消息', onClick: async () => {
                const selected = sess.selectedMessages.has(messageId);
                await startMessageSelection(sess, null);
                if (!sess.selectMode) return;
                if (selected) { sess.selectedMessages.delete(messageId); updateMessageControls(sess); return; }
                sess.selectedMessages.add(messageId);
                updateMessageControls(sess);
                renderHead();
            } },
            { sep: true },
            { label: '删除消息', disabled: isChannelSession(sess), onClick: async () => { await startMessageSelection(sess, 'delete'); if (!sess.selectMode) return; sess.selectedMessages.add(messageId); updateMessageControls(sess); deleteSelectedMessages(sess); } },
        ], { align: 'right' });
    }

    function selectionCheckbox(sess, el, messageId) {
        const messageIds = messageIdsForElement(el);
        if (!messageIds.length && messageId) messageIds.push(messageId);
        if (!messageIds.length) return null;
        const cb = h('input.chat-msg-select', { type: 'checkbox', class: 'check', title: '选择消息', 'aria-label': '选择消息' });
        const selectedCount = messageIds.filter((id) => sess.selectedMessages.has(id)).length;
        cb.checked = selectedCount === messageIds.length;
        cb.indeterminate = selectedCount > 0 && selectedCount < messageIds.length;
        cb.addEventListener('change', () => {
            messageIds.forEach((id) => cb.checked ? sess.selectedMessages.add(id) : sess.selectedMessages.delete(id));
            el.classList.toggle('is-selected', cb.checked);
            renderHead();
        });
        return cb;
    }

    function messageControls(sess, el, messageId, text) {
        if (!sess || !messageId || isPetSession(sess)) return null;
        const more = h('button.btn.btn-ghost.btn-icon.btn-sm.chat-msg-more', { type: 'button', title: '消息操作', 'aria-label': '消息操作', html: Desk.icon('more') });
        more.addEventListener('click', (e) => { e.stopPropagation(); messageMenu(sess, el, messageId, text); });
        return [more];
    }

    function updateMessageControls(sess) {
        if (!sess || !sess.el) return;
        sess.el.classList.toggle('selecting', sess.selectMode);
        sess.el.querySelectorAll('.chat-msg').forEach((el) => {
            el.querySelectorAll('.chat-msg-select').forEach((checkbox) => checkbox.remove());
            const ids = messageIdsForElement(el);
            const selected = ids.some((id) => sess.selectedMessages.has(id));
            el.classList.toggle('is-selected', sess.selectMode && selected);
            if (sess.selectMode && ids.length) {
                const checkbox = selectionCheckbox(sess, el, ids[ids.length - 1]);
                checkbox.disabled = sess.exporting || sess.selectionLoading;
                el.prepend(checkbox);
            }
        });
        renderHead();
    }

    function openSessionActions(sess, anchor) {
        if (isPetSession(sess)) {
            Desk.ui.menu(anchor, [
                { label: '复制分享内容', onClick: () => copySession(sess) },
                { label: '导出对话…', onClick: async () => { await openSession(sess.id); await startMessageSelection(sess, 'export'); } },
                { label: '清空历史消息', disabled: !!sess.run || !!sess.clearing, onClick: () => clearPetHistory(sess) },
            ], { align: 'left' });
            return;
        }
        const channel = isChannelSession(sess);
        const customItems = desktopShell() && !channel && !sess.draft && S.customGroups.length
            ? [{ sep: true }, { head: '移动到自定义分组' }, ...S.customGroups.map((group) => ({
                label: group.label, checked: customGroupFor(sess) === group.id,
                onClick: () => moveSessionToCustomGroup(sess, group.id),
            })), { label: customGroupFor(sess) ? '移出自定义分组' : '保持系统分组', searchable: false,
                onClick: () => moveSessionToCustomGroup(sess, null) }]
            : [];
        Desk.ui.menu(anchor, [
            ...(channel ? [{ label: '渠道会话由对应渠道管理', disabled: true }] : [
                { label: '重命名', onClick: () => renameSession(sess) },
                { label: sess.pinned ? '取消置顶' : '置顶', onClick: () => togglePreference(sess, 'pinned') },
                { label: sess.starred ? '取消收藏' : '收藏', onClick: () => togglePreference(sess, 'starred') },
            ]),
            ...customItems,
            { sep: true },
            { label: '复制分享内容', onClick: () => copySession(sess) },
            { label: '导出对话…', onClick: async () => { await openSession(sess.id); await startMessageSelection(sess, 'export'); } },
            { label: '压缩对话上下文', disabled: channel || sess.draft || !!sess.run || !!sess.compressing, onClick: () => compressSession(sess) },
            { label: '删除选中消息', disabled: channel || !sess.selectedMessages.size, onClick: () => deleteSelectedMessages(sess) },
            { sep: true },
            { label: '删除', disabled: channel, onClick: () => deleteSession(sess) },
        ], { align: 'left' });
    }

    async function moveSessionToCustomGroup(sess, groupId) {
        if (!desktopShell() || !sess || sess.draft || isChannelSession(sess) || isPetSession(sess)) return;
        if (groupId && !S.customGroups.some((group) => group.id === groupId)) return;
        if (groupId) S.sessionGroups.set(sess.id, groupId); else S.sessionGroups.delete(sess.id);
        saveCustomGroups();
        renderSessions();
        renderHead();
    }

    async function createCustomGroup() {
        if (!desktopShell()) return;
        const value = await Desk.ui.prompt({ title: '新建对话分组', label: '分组名称', placeholder: '例如：项目研发', confirmLabel: '创建' });
        const label = String(value || '').trim().slice(0, 40);
        if (!label) return;
        if (S.customGroups.some((group) => group.label === label)) { Desk.ui.toast('已有同名分组', 'info'); return; }
        const group = { id: 'custom:' + Date.now().toString(36) + Math.random().toString(36).slice(2, 7), label };
        normalizeGroupOrder();
        S.customGroups.push(group);
        const standardIndex = S.groupOrder.indexOf('standard');
        S.groupOrder.splice(standardIndex < 0 ? S.groupOrder.length : standardIndex, 0, group.id);
        saveCustomGroups();
        renderSessions();
    }

    function openCustomGroupActions(group, anchor) {
        Desk.ui.menu(anchor, [
            { label: '重命名分组', onClick: async () => {
                const value = await Desk.ui.prompt({ title: '重命名分组', label: '分组名称', value: group.label, confirmLabel: '保存' });
                const label = String(value || '').trim().slice(0, 40);
                if (!label || label === group.label) return;
                if (S.customGroups.some((item) => item.id !== group.id && item.label === label)) { Desk.ui.toast('已有同名分组', 'info'); return; }
                group.label = label; saveCustomGroups(); renderSessions();
            } },
            { label: '删除分组', onClick: async () => {
                const ok = await Desk.ui.confirm({ title: '删除对话分组', message: `确定删除「${group.label}」吗？对话不会被删除，只会恢复到系统分组。`, confirmLabel: '删除', danger: true });
                if (!ok) return;
                S.customGroups = S.customGroups.filter((item) => item.id !== group.id);
                [...S.sessionGroups.entries()].forEach(([sessionId, id]) => { if (id === group.id) S.sessionGroups.delete(sessionId); });
                S.groupOrder = S.groupOrder.filter((id) => id !== group.id);
                saveCustomGroups(); renderSessions();
            } },
        ], { align: 'left' });
    }

    // ============ 手动压缩：主对话内的系统提示文字 ============
    // 规范依据：FB-08（>1s 操作必须有进行中反馈）、FB-11 / MC-03（不暴露错误码与内部
    // 术语，文案说明对象、原因与下一步）、CL-04（状态靠文字区分，颜色只作辅助）、
    // TY-01 / TY-10（12px 令牌字号、长文本可换行）。这里是纯文字行，不做气泡、
    // 卡片、弹窗或 Toast；FB-12 的重试入口用行内纯文字「重试」提供。
    const COMPACT_PENDING = '系统提示：正在压缩对话上下文，完成后会更新对话历史…';
    const COMPACT_SLOW = '系统提示：仍在压缩对话上下文，长会话通常需要几十秒，请稍候…';

    function setCompressNote(sess, text, state, retry = false) {
        const note = sess.compressNote;
        if (!note || S.deleted.has(sess.id)) return;
        note.dataset.state = state;
        note.replaceChildren(document.createTextNode(text));
        if (retry) {
            note.appendChild(document.createTextNode(' '));
            note.appendChild(h('button.chat-sys-note-retry', {
                type: 'button', 'aria-label': '重新压缩对话上下文',
                onclick: () => compressSession(sess),
            }, '重试'));
        }
        // 压缩成功后 loadHistory 会清空正文节点；提示行必须重新插回主对话末尾。
        if (note.parentElement !== sess.el) append(sess, note);
        else stick(sess);
    }

    function compressResultNote(r) {
        if (!r || typeof r !== 'object') {
            return { text: '系统提示：压缩结果无法识别，对话历史未改动，请稍后重试', state: 'error' };
        }
        if (r.applied) {
            const before = Number(r.beforeTokens), after = Number(r.afterTokens), kept = Number(r.keptMessages);
            const size = Number.isFinite(before) && before > 0 && Number.isFinite(after) && after >= 0
                ? `，${compactTokenCount(before)} → ${compactTokenCount(after)} tokens` : '';
            const tail = Number.isFinite(kept) && kept > 0 ? `，保留 ${fmt.number(kept)} 条最近消息` : '';
            return { text: `系统提示：上下文已压缩${size}${tail}`, state: 'ok' };
        }
        const reason = String(r.reason || '');
        if (r.success !== false || ['EMPTY_HISTORY', 'NOT_NEEDED', 'TOO_SHORT'].includes(reason)) {
            return {
                text: reason === 'EMPTY_HISTORY'
                    ? '系统提示：当前还没有可压缩的对话历史，先发送几条消息再尝试'
                    : '系统提示：当前对话历史较短，无需压缩；继续对话后可再次尝试',
                state: 'ok',
            };
        }
        const detail = {
            TIMEOUT: '压缩超时，对话历史未改动，请稍后重试；若反复超时，可先缩短对话或检查模型响应速度',
            CANCELLED: '压缩已取消，对话历史未改动，需要时可重新压缩',
            SUMMARY_OVERFLOW: '摘要超出上下文窗口，压缩未完成，对话历史未改动，可删除部分较早消息后重试',
            EMPTY_SUMMARY: '模型未生成有效摘要，压缩未完成，对话历史未改动，请检查主模型配置后重试',
            REVISION_CONFLICT: '压缩期间会话被更新，结果未写入，对话历史未改动，请稍后重试',
            INTERRUPTED: '压缩被中断，对话历史未改动，请稍后重试',
            SHUTDOWN: '压缩组件已停止，对话历史未改动，请重启后端后重试',
        }[reason] || (/^PERSIST_/.test(reason)
            ? '压缩结果保存失败，对话历史未改动，请检查工作空间磁盘与权限后重试'
            : '压缩未完成，对话历史未改动，请稍后重试；若反复失败，请检查主模型配置');
        return { text: '系统提示：' + detail, state: reason === 'TIMEOUT' ? 'timeout' : 'error' };
    }

    function compressErrorNote(err, timedOut) {
        if (timedOut || (err && err.name === 'AbortError')) {
            return { text: '系统提示：压缩等待超时，对话历史未改动，请稍后重试；若反复超时，可先缩短对话或检查模型响应速度', state: 'timeout' };
        }
        if (err && err.network) {
            return { text: '系统提示：无法连接后端服务，压缩未完成，对话历史未改动，请确认后端正在运行后重试', state: 'error' };
        }
        const status = Number(err && err.status) || 0;
        if (status >= 500) return { text: '系统提示：后端处理压缩时出错，对话历史未改动，请稍后重试', state: 'error' };
        if ([400, 403, 409].includes(status)) {
            return { text: '系统提示：压缩未能开始，对话历史未改动，请在「设置 → 对话压缩」检查配置与主模型后重试', state: 'error' };
        }
        if (status) return { text: '系统提示：压缩请求失败，对话历史未改动，请稍后重试', state: 'error' };
        return { text: '系统提示：压缩过程中出现异常，对话历史未改动，请稍后重试', state: 'error' };
    }

    async function compressSession(sess) {
        if (!sess || sess.draft || sess.run || sess.compressing || isChannelSession(sess)) return;
        sess.compressing = true;
        renderSessions();
        renderHead();
        // 每次点击生成独立的提示行，保留本次操作从进行中到终态的完整记录。
        sess.compressNote = h('div.chat-sys-note.small', { role: 'status', dataset: { state: 'running' } });
        setCompressNote(sess, COMPACT_PENDING, 'running');

        // 后端压缩超时可配置；看门狗比后端多 15 秒，只处理「后端一直不回包」的异常。
        let timeoutSeconds = 120;
        try {
            const cfg = await Promise.race([
                Desk.api.get('/api/config/agent').catch(() => null),
                new Promise((resolve) => setTimeout(() => resolve(null), 1500)),
            ]);
            const configured = Number(cfg && cfg.compressionTimeoutSeconds);
            if (Number.isFinite(configured) && configured > 0) timeoutSeconds = configured;
        } catch (_) { /* 读不到配置时用后端默认 120 秒 */ }

        const ctrl = new AbortController();
        let finished = false, watchdogFired = false;
        const timers = [
            setTimeout(() => {
                if (!finished) setCompressNote(sess, COMPACT_SLOW, 'running');
            }, 8000),
        ];
        if (timeoutSeconds > 60) {
            timers.push(setTimeout(() => {
                if (!finished) setCompressNote(sess,
                    `系统提示：压缩耗时较长，仍在等待摘要生成；超过 ${timeoutSeconds} 秒会自动结束，对话历史保持不变`,
                    'running');
            }, 45000));
        }
        timers.push(setTimeout(() => { watchdogFired = true; ctrl.abort(); },
            (timeoutSeconds + 15) * 1000));

        let outcome;
        try {
            // 后端已改为同步压缩：返回时摘要已写回，只需刷新一次历史，不再猜完成时机。
            const r = await Desk.api.json(`/api/sessions/${encodeURIComponent(sess.id)}/summarize`,
                { method: 'POST', body: {}, signal: ctrl.signal });
            if (r && r.applied && !S.deleted.has(sess.id)) {
                sess.loaded = false;
                await loadHistory(sess);
            }
            outcome = compressResultNote(r);
        } catch (err) {
            outcome = compressErrorNote(err, watchdogFired);
        } finally {
            finished = true;
            timers.forEach(clearTimeout);
            sess.compressing = false;
            renderSessions();
            renderHead();
        }
        setCompressNote(sess, outcome.text, outcome.state, ['error', 'timeout'].includes(outcome.state));
    }

    function sessTitle(sess) {
        if (isPetSession(sess)) return '桌宠对话';
        if (sess.title) return sess.title;
        const s = sess.server;
        if (s) return (s.metadata && s.metadata.title) || s.firstMessage || '新对话';
        return '新对话';
    }

    function emitBusy() {
        const busy = [...S.byId.values()].some((s) => s.run);
        if (busy !== S.lastBusy) { S.lastBusy = busy; Desk.bus.emit('agent:busy', busy); }
        if (comp) comp.setRunning(!!(S.cur && S.cur.run));
        if (poller) poller.setFast(busy || S.approvals.length > 0);
        renderSessions();
        renderHead();
    }

    // ================= 会话对象 =================
    function getSess(id, server) {
        let s = S.byId.get(id);
        if (!s) {
            const slot = h('div.chat-ap-slot', { dataset: { slotFor: id } });
            const el = h('div.chat-msgs', { hidden: true, dataset: { session: id }, tabindex: '-1', role: 'log', 'aria-live': 'polite', 'aria-label': '对话内容' }, slot);
            s = {
                id, server: server || null, title: '', el, slot, loaded: false, loading: false, draft: !server,
                run: null, act: P.activity.newModel(), expert: null, pinned: false, starred: false, unread: false,
                draftText: '', lastUser: null, pinnedBottom: true, hasMessages: false, cards: new Map(), auditing: 0,
                selectedMessages: new Set(), selectMode: false, selectAction: null, messages: [], mediaCards: new Map(),
                exportFormat: 'markdown', exporting: false, selectionLoading: false,
                localUpdatedAt: 0, turnVersion: 0, turnSequence: 0, workspacePath: sessionWorkspace(server),
                compressing: false, compressNote: null, queue: [], queuePaused: false, queueSending: false,
            };
            el.addEventListener('scroll', () => {
                s.pinnedBottom = el.scrollHeight - el.scrollTop - el.clientHeight < 80;
                updateScrollControls(s);
                updateActiveTurn(s);
            }, { passive: true });
            S.el.msgsHost.appendChild(el);
            S.byId.set(id, s);
        }
        if (server) {
            s.server = server; s.draft = false; s.workspacePath = sessionWorkspace(server);
            // 列表接口把 capabilityPacks 放在会话顶层（SessionsHandler 仅在非空时输出），
            // metadata.capabilityPacks 是详情/历史接口的旧形状；两者都要认，否则刷新列表会把勾选抹成 []。
            s.capabilityPacks = (Array.isArray(server.capabilityPacks) ? server.capabilityPacks
                : server.metadata && Array.isArray(server.metadata.capabilityPacks) ? server.metadata.capabilityPacks : []).slice();
            s.pinned = server.pinned === true;
            s.starred = server.starred === true;
            if (!isChannelSession(s) && server.metadata && server.metadata.expertId) s.expert = { expertId: server.metadata.expertId, expertNameSnapshot: server.metadata.expertNameSnapshot };
            else if (!s.run || isChannelSession(s)) s.expert = null;
        }
        return s;
    }

    function stick(sess) {
        if (!sess.pinnedBottom) return;
        if (sess._stickRaf) return;
        sess._stickRaf = requestAnimationFrame(() => { sess._stickRaf = 0; sess.el.scrollTop = sess.el.scrollHeight; });
    }

    async function ensureServerSession(sess) {
        if (!sess.draft) return;
        const body = { sessionKey: sess.id };
        if (sess.workspacePath) body.workspacePath = sess.workspacePath;
        await Desk.api.post('/api/sessions', body);
        if (sess.pinned || sess.starred) {
            const preference = await Desk.api.put(`/api/sessions/${encodeURIComponent(sess.id)}/preferences`, {
                pinned: sess.pinned === true,
                starred: sess.starred === true,
            });
            sess.pinned = preference.pinned === true;
            sess.starred = preference.starred === true;
        }
        sess.draft = false;
        if (S.cur === sess) rememberSession(sess);
        renderHead();
        renderActivity();
    }

    // ================= 会话列表 =================
    async function loadSessions() {
        const request = ++S.listRequest;
        const petRevision = S.petRevision;
        try {
            const [list, petState] = await Promise.all([
                Desk.api.get('/api/sessions'),
                desktopShell() && window.glaDOS.getPetState ? window.glaDOS.getPetState().catch(() => null) : null,
            ]);
            if (request !== S.listRequest) return;
            if (petState && petRevision === S.petRevision) {
                S.petSessionId = petState.binding?.sessionId || '';
                if (typeof petState.preferences?.desiredEnabled === 'boolean') S.petEnabled = petState.preferences.desiredEnabled;
            }
            normalizeGroupOrder();
            for (const [id, sess] of S.byId) {
                if (id.startsWith('pet-') && id !== S.petSessionId) { sess.el.remove(); S.byId.delete(id); if (S.cur === sess) S.cur = null; }
            }
            S.sessions = (Array.isArray(list) ? list : []).filter((s) => !S.deleted.has(s.key) && (String(s.key).startsWith('web:') || s.key === S.petSessionId || s.protected === true));
            S.listState = 'ok';
            S.sessions.forEach((s) => getSess(s.key, s));
            if (poller) onApprovals(poller.list(), poller.auditing(), [], poller.verifications());
            if (mediaConfirmationPoller) onMediaConfirmations(mediaConfirmationPoller.list(), []);
        } catch (err) {
            if (request !== S.listRequest) return;
            S.listState = 'error';
            S.listError = err.message || '无法读取会话';
        }
        renderSessions();
        renderHead();
        if (comp) comp.refreshInputState();
    }

    function visibleSessions() {
        const q = S.filter.trim().toLowerCase();
        const all = [];
        S.byId.forEach((s) => {
            // 生图/生视频首轮走独立任务 API：会话已由 ensureServerSession 固化，
            // 但媒体任务完成前不会触发聊天流收尾刷新，因此本地摘要可能暂时为空。
            // 只要本地已有消息，就应继续显示该会话；下一次列表刷新会补齐 server 摘要。
            if (!s.draft && !s.server && !s.run && !s.hasMessages) return;
            all.push(s);
        });
        const filtered = q ? all.filter((s) => [sessTitle(s), s.server && s.server.firstMessage, s.expert && (s.expert.expertNameSnapshot || s.expert.expertId), isChannelSession(s) ? channelLabel(s) : ''].join(' ').toLowerCase().includes(q)) : all;
        return filtered.sort((a, b) => sessionUpdatedAt(b) - sessionUpdatedAt(a));
    }

    function renderSessions() {
        const box = S.el.list;
        if (!box) return;
        box.textContent = '';
        if (S.listState === 'error' && !S.byId.size) {
            box.appendChild(h('div.chat-list-state', Desk.ui.errorBox('会话列表加载失败：' + S.listError), h('button.btn.btn-sm', { type: 'button', onclick: loadSessions }, '重试')));
            return;
        }
        const items = visibleSessions();
        if (!items.length && !S.customGroups.length && !desktopShell()) {
            box.appendChild(h('div.chat-list-state.faint.small', S.filter ? '没有匹配的会话' : (S.listState === 'loading' ? '加载中…' : '还没有会话，发送第一条消息开始吧')));
            return;
        }
        const approvalIds = new Set(S.approvals.map((a) => a.sessionKey));
        const questionIds = new Set(S.questions.flatMap((item) => [item.sessionKey, item.originSessionKey]));
        let renderedGroups = 0;
        allSessionGroups().forEach((group) => {
            const members = items.filter((sess) => sessionGroup(sess) === group.id);
            if (!members.length && S.filter.trim()) return;
            if (!members.length && !desktopShell() && !group.id.startsWith('custom:')) return;
            const droppable = desktopShell() && group.id.startsWith('custom:');
            const reorderable = desktopShell() && group.id !== 'pinned';
            const expanded = !!S.filter.trim() || !S.collapsedGroups.has(group.id);
            const list = h('div.chat-session-group-list', { id: 'chat-group-' + group.id, role: 'list', 'aria-label': group.label, hidden: !expanded });
            if (!members.length) list.appendChild(h('div.chat-list-state.faint.small', droppable ? '拖入会话到此分组' : '暂无对话'));
            const toggle = h('button.chat-session-group-toggle', {
                type: 'button', 'aria-expanded': String(expanded), 'aria-controls': list.id,
                onclick: () => {
                    list.hidden = !list.hidden;
                    toggle.setAttribute('aria-expanded', String(!list.hidden));
                    if (!S.filter.trim()) {
                        if (list.hidden) S.collapsedGroups.add(group.id); else S.collapsedGroups.delete(group.id);
                        try { localStorage.setItem(LS_GROUPS, JSON.stringify([...S.collapsedGroups])); } catch (_) { /* 无存储 */ }
                    }
                },
            }, h('span.chat-group-chevron', { html: Desk.icon('chevron-right') }),
                h('strong.chat-session-group-name', group.label),
                desktopShell() ? h('span.chat-session-group-kind', {
                    title: droppable ? '可拖入自定义分组' : '系统自动分组，不接受拖入',
                    'aria-label': droppable ? '自定义分组' : '系统自动分组',
                    html: Desk.icon(droppable ? 'folder' : 'shield'),
                }) : null,
                h('span.chat-session-group-count', { 'aria-label': `${members.length} 个会话` }, String(members.length)));
            const groupActions = [];
            if (canCreateInGroup(group.id)) groupActions.push(h('button.btn.btn-ghost.btn-icon.btn-sm.chat-session-group-new', {
                type: 'button', title: `在${group.label}中新建对话`, 'aria-label': `在${group.label}中新建对话`, html: Desk.icon('plus'),
                onclick: (event) => { event.stopPropagation(); newChat({ groupId: group.id }); },
            }));
            if (group.id.startsWith('custom:')) groupActions.push(h('button.btn.btn-ghost.btn-icon.btn-sm.chat-session-group-more', {
                type: 'button', title: '分组操作', 'aria-label': `分组操作：${group.label}`, html: Desk.icon('more'),
                onclick: (event) => { event.stopPropagation(); openCustomGroupActions(group, event.currentTarget); },
            }));
            const section = h('section.chat-session-group', {
                class: droppable ? 'is-custom-group' : 'is-system-group',
                dataset: { group: group.id, dropTarget: droppable ? 'custom' : 'system' }, 'aria-label': group.label,
                ondragover: (event) => {
                    const types = Array.from(event.dataTransfer?.types || []);
                    const groupDrag = S.dragGroupId || types.includes('text/conversation-group');
                    if (groupDrag) {
                        if (!reorderable || S.dragGroupId === group.id) return;
                        event.preventDefault();
                        event.dataTransfer.dropEffect = 'move';
                        section.classList.add('is-drop-target');
                        return;
                    }
                    if (!droppable || (!S.dragSessionId && !types.includes('text/session-id') && !types.includes('text/plain'))) return;
                    event.preventDefault();
                    event.dataTransfer.dropEffect = 'move';
                    section.classList.add('is-drop-target');
                },
                ondragleave: () => { if (droppable || reorderable) section.classList.remove('is-drop-target'); },
                ondrop: (event) => {
                    const groupDrag = S.dragGroupId || Array.from(event.dataTransfer?.types || []).includes('text/conversation-group');
                    if (groupDrag) {
                        if (!reorderable) return;
                        event.preventDefault();
                        section.classList.remove('is-drop-target');
                        const groupId = S.dragGroupId || event.dataTransfer.getData('text/conversation-group');
                        moveGroupBefore(groupId, group.id);
                        return;
                    }
                    if (!droppable) return;
                    event.preventDefault();
                    section.classList.remove('is-drop-target');
                    const id = S.dragSessionId || event.dataTransfer.getData('text/session-id') || event.dataTransfer.getData('text/plain');
                    const sess = id && S.byId.get(id);
                    if (!sess || sess.draft || isChannelSession(sess) || isPetSession(sess)) return;
                    moveSessionToCustomGroup(sess, group.id);
                },
            },
                h('h3.chat-session-group-head', toggle,
                    reorderable ? h('button.btn.btn-ghost.btn-icon.btn-sm.chat-session-group-drag', {
                        type: 'button', draggable: 'true', title: '拖动分组排序', 'aria-label': `拖动分组：${group.label}`, html: Desk.icon('grip-vertical'),
                        ondragstart: (event) => {
                            event.stopPropagation();
                            S.dragGroupId = group.id;
                            event.dataTransfer.effectAllowed = 'move';
                            event.dataTransfer.setData('text/conversation-group', group.id);
                            event.currentTarget.closest('.chat-session-group')?.classList.add('is-group-dragging');
                        },
                        ondragend: (event) => {
                            event.stopPropagation();
                            S.dragGroupId = '';
                            event.currentTarget.closest('.chat-session-group')?.classList.remove('is-group-dragging');
                            box.querySelectorAll('.is-drop-target').forEach((el) => el.classList.remove('is-drop-target'));
                        },
                    }) : null, ...groupActions), list);
            members.forEach((s) => {
                const active = S.cur === s;
                const t = sessTitle(s);
                const updated = sessionUpdatedAt(s);
                const updatedDate = updated ? new Date(updated) : null;
                const updatedLabel = updated ? fmt.dateTime(updated) : '';
                const row = h('div.chat-sess', {
                    class: active ? 'active' : '',
                    draggable: desktopShell() && !s.draft && !isChannelSession(s) && !isPetSession(s) ? 'true' : 'false',
                    dataset: { sessionId: s.id, kind: sessionKind(s), pinned: String(s.pinned), starred: String(s.starred) }, role: 'listitem',
                    ondragstart: (event) => {
                        if (!desktopShell() || s.draft || isChannelSession(s) || isPetSession(s)) { event.preventDefault(); return; }
                        S.dragSessionId = s.id;
                        row.classList.add('is-dragging');
                        event.dataTransfer.effectAllowed = 'move';
                        event.dataTransfer.setData('text/session-id', s.id);
                        event.dataTransfer.setData('text/plain', s.id);
                    },
                    ondragend: () => { S.dragSessionId = ''; row.classList.remove('is-dragging'); box.querySelectorAll('.is-drop-target').forEach((el) => el.classList.remove('is-drop-target')); },
                },
                    h('button.chat-sess-main', {
                        type: 'button', 'aria-current': active ? 'true' : 'false', title: [t, s.expert && (s.expert.expertNameSnapshot || s.expert.expertId), updated ? '更新于 ' + updatedLabel : ''].filter(Boolean).join(' · '),
                        onclick: () => openSession(s.id),
                        oncontextmenu: (e) => { e.preventDefault(); openSessionActions(s, row.querySelector('.chat-sess-more')); },
                    },
                        h('span.chat-sess-label',
                            isExpertSession(s) && group.id !== 'expert' ? h('span.chat-sess-type', { html: Desk.icon('users'), title: '专家对话' }) : null,
                            s.run ? h('span.spinner.chat-mini-spin', { 'aria-label': '生成中' }) : null,
                            h('span.chat-sess-title.ellipsis', isChannelSession(s) ? channelLabel(s) + ' · ' + t : t)),
                        h('time.chat-sess-updated', updated ? { datetime: updatedDate.toISOString(), title: updatedLabel } : {},
                            updated ? '更新于 ' + fmt.dateTime(updated) : '暂无更新时间')),
                    s.starred && !isChannelSession(s) ? h('span.chat-sess-star', { html: Desk.icon('star'), title: '已收藏', 'aria-label': '已收藏' }) : null,
                    questionIds.has(s.id) ? h('span.dot.warning.chat-sess-flag', { title: '需要你的回答' }) : approvalIds.has(s.id) ? h('span.dot.warning.chat-sess-flag', { title: '有待审批操作' }) : (s.unread ? h('span.dot.primary.chat-sess-flag', { title: '有新回复' }) : null),
                    h('button.btn.btn-ghost.btn-icon.btn-sm.chat-sess-more', { type: 'button', title: '更多', 'aria-label': '更多操作', html: Desk.icon('more'), onclick: (e) => { e.stopPropagation(); openSessionActions(s, e.currentTarget); } }));
                list.appendChild(row);
            });
            box.appendChild(section);
            renderedGroups++;
        });
        if (S.filter.trim() && !renderedGroups) box.appendChild(h('div.chat-list-state.faint.small', '没有匹配的会话'));
    }

    async function renameSession(sess) {
        const name = await Desk.ui.prompt({ title: '重命名会话', label: '会话标题', value: sessTitle(sess), confirmLabel: '保存' });
        if (name === null || name === undefined) return;
        const title = name.trim();
        try {
            if (!sess.draft) await Desk.api.put(`/api/sessions/${encodeURIComponent(sess.id)}/title`, { title });
            sess.title = title;
            if (sess.server) { sess.server.metadata = Object.assign({}, sess.server.metadata, { title: title || undefined }); if (!title) sess.title = ''; }
            renderSessions(); renderHead();
        } catch (err) { Desk.ui.toast('重命名失败：' + err.message, 'error'); }
    }

    async function togglePreference(sess, field) {
        if (isChannelSession(sess)) return;
        try {
            if (sess.draft) { Desk.ui.toast('发送第一条消息后才能' + (field === 'pinned' ? '置顶' : '收藏'), 'info'); return; }
            const r = await Desk.api.put(`/api/sessions/${encodeURIComponent(sess.id)}/preferences`, { [field]: !sess[field] });
            sess.pinned = r.pinned === true;
            sess.starred = r.starred === true;
            if (sess.server) Object.assign(sess.server, { pinned: sess.pinned, starred: sess.starred });
            renderSessions(); renderHead();
        } catch (err) { Desk.ui.toast('操作失败：' + err.message, 'error'); }
    }

    async function deleteSession(sess) {
        if (sess.deleting || S.deleted.has(sess.id) || isChannelSession(sess) || isPetSession(sess)) return;
        const ok = await Desk.ui.confirm({ title: '删除会话', message: `确定删除「${clip(sessTitle(sess), 30)}」？删除后无法恢复。`, confirmLabel: '删除', danger: true });
        if (!ok || sess.deleting || S.deleted.has(sess.id)) return;
        sess.deleting = true;
        try {
            if (sess.run) await stopSession(sess);
            if (!sess.draft) await Desk.api.del(`/api/sessions/${encodeURIComponent(sess.id)}`);
        } catch (err) {
            sess.deleting = false;
            Desk.ui.toast('删除失败：' + err.message, 'error');
            return;
        }
        S.deleted.add(sess.id);
        ++S.listRequest; // 删除前发出的列表请求不可再覆盖本地状态。
        const wasCur = S.cur === sess;
        sess.el.remove();
        S.byId.delete(sess.id);
        S.sessions = S.sessions.filter((s) => s.key !== sess.id);
        if (wasCur) {
            S.cur = null;
            const next = latestSession();
            if (next) await openSession(next.id, { focus: false });
            else newChat();
        } else renderSessions();
        loadSessions();
    }

    async function clearPetHistory(sess) {
        if (!isPetSession(sess) || sess.run || sess.clearing) return;
        const ok = await Desk.ui.confirm({ title: '清空桌宠历史', message: '确定清空桌宠对话的所有历史消息和上下文摘要？此操作无法撤销。', confirmLabel: '清空', danger: true });
        if (!ok || !isPetSession(sess) || sess.run || sess.clearing) return;
        sess.clearing = true;
        try {
            await Desk.api.del(`/api/sessions/${encodeURIComponent(sess.id)}/history`);
            sess.loaded = false;
            await loadHistory(sess);
            Desk.ui.toast('桌宠历史已清空', 'info');
            loadSessions();
        } catch (err) { Desk.ui.toast('清空失败：' + (err.message || '请稍后重试'), 'error'); }
        finally { sess.clearing = false; }
    }

    // ================= 打开 / 新建 =================
    function latestSession() {
        return [...S.byId.values()].filter((sess) => !sess.draft && !S.deleted.has(sess.id))
            .sort((a, b) => sessionUpdatedAt(b) - sessionUpdatedAt(a))[0];
    }

    function rememberSession(sess) {
        const id = sess.draft ? '' : sess.id;
        try { localStorage.setItem(LS_SESSION, id); } catch (_) { /* 无存储 */ }
        // 用替换方式同步当前会话，避免 URL 仍指向已删除或先前选中的会话。
        const [page, query = ''] = location.hash.replace(/^#\/?/, '').split('?');
        if (page && page !== 'chat') return;
        const params = new URLSearchParams(query);
        if (id) params.set('session', id); else params.delete('session');
        params.delete('new');
        const suffix = params.toString();
        history.replaceState(null, '', '#/chat' + (suffix ? '?' + suffix : ''));
        S.handledSession = id;
    }

    function showSession(sess) {
        const prev = S.cur;
        if (prev) prev.draftText = comp.getText();
        S.cur = sess;
        S.byId.forEach((s) => { s.el.hidden = s !== sess; });
        sess.unread = false;
        comp.setText(sess.draftText || '');
        comp.setRunning(!!sess.run);
        comp.refreshQueue?.();
        comp.refreshTools();
        comp.refreshForSession?.();
        rememberSession(sess);
        refreshStream(sess);
        renderSessions(); renderHead(); renderActivity(); renderApprovalBanner(); renderTurnOutline(sess);
        requestAnimationFrame(() => { sess.el.scrollTop = sess.pinnedBottom ? sess.el.scrollHeight : sess.el.scrollTop; });
    }

    async function openSession(id, opts) {
        if (!id) return null;
        if (S.deleted.has(id)) {
            if (S.cur) rememberSession(S.cur);
            return null;
        }
        const known = S.byId.get(id);
        const sess = known || getSess(id, S.sessions.find((s) => s.key === id) || null);
        if (!known && !sess.server) sess.draft = false; // 外部传入的 id 视为服务端会话
        showSession(sess);
        if ((!sess.loaded || isChannelSession(sess)) && !sess.loading && !sess.run) await loadHistory(sess);
        if (opts && opts.focus !== false && S.shown) comp.focus();
        return sess;
    }

    function canChooseWorkspace(sess) {
        return !!sess && !sess.hasMessages && !sess.run
            && (sess.draft || (String(sess.id).startsWith('web:')
                && !isChannelSession(sess) && !isPetSession(sess)));
    }

    async function chooseWorkspace(sess) {
        if (!canChooseWorkspace(sess)) return;
        let defaultPath = '';
        let lastPath = '';
        try {
            const [prefs, config] = await Promise.allSettled([
                window.glaDOS && window.glaDOS.getPrefs ? window.glaDOS.getPrefs() : Promise.resolve(null),
                Desk.api.get('/api/config/agent'),
            ]);
            if (prefs.status === 'fulfilled' && prefs.value) {
                lastPath = String((prefs.value.prefs && prefs.value.prefs.workspacePickerPath) || '').trim();
            }
            if (config.status === 'fulfilled' && config.value) {
                defaultPath = String((config.value.workspace || config.value.workspacePath) || '').trim();
            }
        } catch (_) { /* 使用系统默认位置打开选择器 */ }

        if (!(window.glaDOS && window.glaDOS.pickDirectory)) {
            Desk.ui.toast('当前环境不支持系统文件夹选择器', 'warning');
            return;
        }
        try {
            const result = await window.glaDOS.pickDirectory(lastPath || defaultPath || undefined);
            if (!result || !result.ok || !result.path) return;
            const previousPath = sess.workspacePath;
            sess.workspacePath = result.path;
            if (!sess.draft) {
                // 能力包 / 角色绑定会先把空草稿固化为服务端会话；首条消息前仍可换工作空间。
                try {
                    const saved = await Desk.api.post('/api/sessions', { sessionKey: sess.id, workspacePath: result.path });
                    sess.workspacePath = saved.workspacePath || result.path;
                    if (sess.server) {
                        sess.server.workspacePath = sess.workspacePath;
                        sess.server.metadata = { ...(sess.server.metadata || {}), workspacePath: sess.workspacePath };
                    }
                } catch (err) {
                    sess.workspacePath = previousPath;
                    renderHead();
                    Desk.ui.toast('工作空间保存失败：' + (err.message || '请稍后重试'), 'error');
                    return;
                }
            }
            renderHead();
            renderActivity();
            try {
                if (window.glaDOS.setPrefs) await window.glaDOS.setPrefs({ workspacePickerPath: result.path });
            } catch (_) { /* 仅影响下次打开位置，不影响当前会话选择 */ }
        } catch (err) {
            Desk.ui.toast(err.message || '打开目录选择器失败', 'error');
        }
    }

    function newChat(options = {}) {
        const sess = getSess(newId(), null);
        sess.localUpdatedAt = Date.now();
        // 默认目录仅用于展示；用户明确选择前不得写入会话元数据。
        // 能力包 / 角色绑定会提前建会话，若在此赋值就会把默认目录提前固化。
        sess.workspacePath = '';
        const targetGroup = String(options.groupId || 'standard');
        if (targetGroup === 'pinned') sess.pinned = true;
        else if (targetGroup === 'starred') sess.starred = true;
        else if (targetGroup.startsWith('custom:') && S.customGroups.some((group) => group.id === targetGroup)) S.sessionGroups.set(sess.id, targetGroup);
        sess.draft = true; sess.loaded = true;
        saveCustomGroups();
        renderEmpty(sess);
        showSession(sess);
        sess.expert = null;
        if (comp.resetForNewChat) comp.resetForNewChat();
        else comp.refreshTools();
        if (options.choose === true) chooseWorkspace(sess);
        else comp.focus();
        return sess;
    }

    // ================= 消息渲染 =================
    function createWatermark() {
        const version = h('small.chat-watermark-version', { hidden: true });
        const bridge = window.glaDOS;
        if (bridge && typeof bridge.getAppInfo === 'function') {
            bridge.getAppInfo().then((info) => {
                if (!info || !info.version) return;
                version.textContent = 'v' + String(info.version).replace(/^v/i, '');
                version.hidden = false;
            }).catch(() => { /* 未读取到版本时保留纯图标。 */ });
        }
        return h('div.chat-watermark', { 'aria-hidden': 'true' },
            h('div.chat-watermark-brand', h('div.chat-watermark-art'), version),
            h('p.chat-watermark-caption', '给 GLaDOS 发送消息'));
    }

    function renderEmpty(sess) {
        if (sess.el.querySelector('.chat-welcome')) return;
        sess.el.insertBefore(h('div.chat-welcome', { role: 'status', 'aria-label': '给 GLaDOS 发送消息' }), sess.slot);
    }
    function hideEmpty(sess) {
        const w = sess.el.querySelector('.chat-welcome');
        if (w) w.remove();
        sess.hasMessages = true;
    }

    function append(sess, node) { sess.el.insertBefore(node, sess.slot); stick(sess); renderTurnOutline(sess); }

    function turnSummary(el) {
        return String((el.querySelector('.chat-user-text') || el.querySelector('.chat-bubble') || el).textContent || '')
            .replace(/\s+/g, ' ').trim();
    }

    function renderTurnOutline(sess) {
        if (!S.el.outlineItems || !sess) return;
        const turns = [...sess.el.querySelectorAll('.chat-msg.user[data-turn-id]')];
        S.el.outlineItems.replaceChildren();
        S.el.outline.hidden = !S.outlineOpen || !turns.length;
        if (S.el.outlineToggle) S.el.outlineToggle.disabled = !turns.length;
        turns.forEach((turn, index) => {
            const summary = turnSummary(turn) || '附件或空消息';
            const item = h('button.chat-turn-outline-item', {
                type: 'button', dataset: { target: turn.dataset.turnId },
                title: summary,
                onclick: () => jumpToTurn(sess, turn.dataset.turnId),
            }, h('span.chat-turn-outline-number', String(index + 1)), h('span.chat-turn-outline-summary', clip(summary, 42)));
            S.el.outlineItems.appendChild(item);
        });
        updateActiveTurn(sess);
        updateScrollControls(sess);
    }

    function updateActiveTurn(sess) {
        if (!S.el.outlineItems || !sess || S.cur !== sess) return;
        const turns = [...sess.el.querySelectorAll('.chat-msg.user[data-turn-id]')];
        if (!turns.length) return;
        const readingLine = sess.el.getBoundingClientRect().top + 48;
        let active = turns[0];
        turns.forEach((turn) => { if (turn.getBoundingClientRect().top <= readingLine) active = turn; });
        S.el.outlineItems.querySelectorAll('.chat-turn-outline-item').forEach((item) => {
            item.classList.toggle('active', item.dataset.target === active.dataset.turnId);
        });
    }

    function jumpToTurn(sess, turnId) {
        const target = sess && [...sess.el.querySelectorAll('[data-turn-id]')].find((el) => el.dataset.turnId === turnId);
        if (!target) return;
        sess.pinnedBottom = false;
        sess.el.scrollTo({ top: Math.max(0, target.offsetTop - 16), behavior: 'smooth' });
        target.classList.remove('chat-turn-focus');
        void target.offsetWidth;
        target.classList.add('chat-turn-focus');
        setTimeout(() => target.classList.remove('chat-turn-focus'), 900);
        if (S.narrow) setOutlineOpen(false);
    }

    function setOutlineOpen(open) {
        S.outlineOpen = !!open;
        if (S.el.outline) S.el.outline.hidden = !S.outlineOpen || !S.el.outlineItems.children.length;
        if (S.el.outlineToggle) S.el.outlineToggle.setAttribute('aria-expanded', S.outlineOpen ? 'true' : 'false');
    }

    /**
     * 大纲浮层的失焦收起：点击浮层外、按 Esc、键盘焦点移出浮层都自动隐藏，
     * 避免它长时间压住主内容区（用户反馈的遮挡问题）。
     */
    function bindOutlineDismiss() {
        if (S.outlineDismissBound) return;
        S.outlineDismissBound = true;
        document.addEventListener('pointerdown', (e) => {
            if (!S.outlineOpen || !S.el.outline) return;
            const target = e.target;
            if (S.el.outline.contains(target)) return;
            if (S.el.outlineToggle && S.el.outlineToggle.contains(target)) return;
            setOutlineOpen(false);
        }, true);
        document.addEventListener('keydown', (e) => {
            if (e.key === 'Escape' && S.outlineOpen) setOutlineOpen(false);
        });
    }

    function updateScrollControls(sess) {
        if (!sess || S.cur !== sess || !S.el.scrollTop || !S.el.scrollBottom) return;
        const nearTop = sess.el.scrollTop < 80;
        const nearBottom = sess.el.scrollHeight - sess.el.scrollTop - sess.el.clientHeight < 80;
        S.el.scrollTop.hidden = nearTop;
        S.el.scrollBottom.hidden = nearBottom;
    }

    function scrollSession(sess, top) {
        if (!sess) return;
        sess.pinnedBottom = top === 'bottom';
        sess.el.scrollTo({ top: top === 'bottom' ? sess.el.scrollHeight : 0, behavior: 'smooth' });
        updateScrollControls(sess);
    }

    function thumbFor(att, sessionKey) {
        const img = h('img.chat-att-img', { alt: att.name || '图片', dataset: { attName: att.name || '' } });
        const button = h('button.chat-att-preview', { type: 'button', title: '放大查看图片', 'aria-label': `放大查看图片：${att.name || '图片'}`,
            onclick: () => {
                if (!img.getAttribute('src')) return;
                previewMedia({ src: img.src, kind: 'image', name: att.name || '图片' });
            } }, img);
        if (att.src) img.src = att.src;
        else Promise.resolve().then(() => Desk.api.blobUrl(attachmentApiPath(att.path, sessionKey))).then((u) => { img.src = u; }).catch(() => { button.replaceWith(h('span.chat-att-file', (att.name || baseName(att.path)) + '（图片加载失败）')); });
        return button;
    }

    /** atts: [{name, path?, src?, image:boolean}] */
    function userMessage(text, atts, createdAt, messageId, owner, promptOriginal) {
        const sess = owner || S.cur;
        const turnId = messageId ? `turn-${messageId}` : `turn-local-${++sess.turnSequence}`;
        const attWrap = atts && atts.length ? h('div.chat-atts', atts.map((a) => {
            if (a.image) return thumbFor(a, sess.id);
            if (a.video) {
                const video = h('video.chat-att-video', { controls: true, preload: 'metadata', 'aria-label': a.name || '参考视频' });
                if (a.src) video.src = a.src;
                else Promise.resolve().then(() => Desk.api.blobUrl(attachmentApiPath(a.path, sess.id))).then((url) => { video.src = url; }).catch(() => { video.replaceWith(h('span.chat-att-file', (a.name || '视频') + '（加载失败）')); });
                return h('div', video, h('button.btn.btn-sm', { type: 'button', onclick: () => previewMedia({ src: video.src, reference: a.path, kind: 'video', name: a.name || '视频', sessionKey: sess.id }) }, '预览视频'));
            }
            const kind = mediaKind(a.name || a.path, a.type);
            if (kind === 'html') return h('div.chat-att-file-actions',
                h('button.btn.btn-sm', { type: 'button', 'aria-label': `预览 HTML：${a.name || baseName(a.path)}`, onclick: () => openHtmlReference(a.path, sess.id, sess.workspacePath) }, h('span', { html: Desk.icon('eye') }), '预览'),
                h('button.btn.btn-sm.btn-ghost', { type: 'button', 'aria-label': `用系统浏览器打开：${a.name || baseName(a.path)}`, onclick: () => openHtmlReference(a.path, sess.id, sess.workspacePath, true) }, h('span', { html: Desk.icon('external-link') }), '系统浏览器'),
                h('button.btn.btn-ghost.btn-icon.btn-sm', { type: 'button', title: '在系统文件管理器中显示', 'aria-label': '在系统文件管理器中显示', html: Desk.icon('folder'), onclick: () => Desk.files.reveal(localReferencePath(a.path, sess.workspacePath)) }),
            );
            if (kind) return h('button.chat-att-file.chat-att-file-preview', { type: 'button', 'aria-label': `预览${{ image: '图片', video: '视频', audio: '音频', html: 'HTML' }[kind]}：${a.name || baseName(a.path)}`,
                onclick: () => kind === 'html' ? openHtmlReference(a.path, sess.id, sess.workspacePath) : previewMedia({ src: a.src, reference: a.path, kind, name: a.name || baseName(a.path), sessionKey: sess.id }) },
                h('span', { html: Desk.icon('file') }), h('span.ellipsis', a.name || baseName(a.path)));
            return h('span.chat-att-file', h('span', { html: Desk.icon('file') }), h('span.ellipsis', a.name || baseName(a.path)));
        })) : null;
        const messageIds = messageId ? [messageId] : [];
        const el = h('div.chat-msg.user', { dataset: { role: 'user', messageId: messageId || '', messageIds: JSON.stringify(messageIds), turnId } },
            h('div.chat-bubble', attWrap, text ? h('div.chat-user-text', text) : null,
                promptOriginal !== undefined ? h('span.chat-prompt-optimized', { title: '原始输入：' + promptOriginal }, '已优化') : null),
            createdAt ? h('div.chat-msg-foot', h('span.faint.micro', fmt.clock(createdAt))) : null);
        const controls = messageControls(sess, el, messageId, text);
        if (text || controls) {
            let foot = el.querySelector('.chat-msg-foot');
            if (!foot) { foot = h('div.chat-msg-foot'); el.appendChild(foot); }
            if (text) foot.appendChild(h('button.btn.btn-ghost.btn-icon.btn-sm', {
                type: 'button', title: '复制消息', 'aria-label': '复制消息', html: Desk.icon('copy'),
                onclick: () => Desk.clipboard.writeText(text).then(() => Desk.ui.toast('消息已复制', 'success', 1200)).catch(() => Desk.ui.toast('复制失败', 'error')),
            }));
            if (controls) foot.append(...controls);
        }
        return el;
    }

    function newAsstCtx(el) {
        const body = el.querySelector('.chat-bubble');
        return { el, body, think: null, chip: null, seg: null, segs: [], foot: null, messageIds: [], tokens: 0, requestPromptTokens: 0, cachedTokens: null, cachePromptTokens: 0, modelContextWindow: 0, modelName: '', mediaKind: '', mediaCost: null, nTools: 0, status: '', reasoningNote: '', startedAt: Date.now(), interruptedEl: null, typing: null, errEl: null, retryEl: null,
            // 明细浮层要用的"最近一次请求"快照与来源标记；不参与页脚摘要本身。
            lastUsage: null, usageCount: 0, contextSource: '', contextWindowSource: '',
            contextSegments: [], contextSegmentsSource: '' };
    }

    function displayModelInfo(info) {
        if (!info) return '';
        const name = info.modelDisplayName || info.effectiveModelId || '';
        const actual = info.effectiveModelId || '';
        return name && actual && name !== actual ? `${name}（实际 ID：${actual}）` : name;
    }

    function asstMessage(withTyping) {
        const typing = withTyping ? h('div.chat-typing', { 'aria-label': '正在思考' }, h('span'), h('span'), h('span')) : null;
        const el = h('div.chat-msg.assistant', { dataset: { role: 'assistant' } }, h('div.chat-bubble', typing));
        const ctx = newAsstCtx(el);
        ctx.typing = typing;
        if (withTyping) {
            ctx.liveMeta = h('div.chat-msg-foot.chat-live-meta', { role: 'status', 'aria-live': 'polite' });
            el.appendChild(ctx.liveMeta);
            updateLiveMeta(ctx);
        }
        return ctx;
    }

    /**
     * 生成过程中的状态行：结构与页脚摘要同构（模型 / tokens / 上下文 / 缓存），
     * 但节点只建一次——用量每来一轮只改文本，按钮节点保持稳定，
     * 否则每次刷新都会把已经打开的构成面板锚点抽掉。
     */
    function ensureLiveMeta(ctx) {
        if (ctx.liveMetaMeta) return;
        ctx.liveMetaModel = h('span.chat-meta-item');
        ctx.liveMetaTokens = h('span.chat-meta-item');
        ctx.liveMetaCtx = h('button.chat-meta-item.chat-context-usage', {
            type: 'button', title: '查看上下文构成', 'aria-haspopup': 'dialog', 'aria-expanded': 'false', disabled: true,
        });
        // 上下文构成（五段）是 beta.10 之后新增的入口，按钮上打 BETA 标记。
        Desk.ui.markBeta(ctx.liveMetaCtx, { title: '「上下文构成」为测试版功能' });
        ctx.liveMetaCache = h('span.chat-meta-item', { hidden: true });
        ctx.liveMetaMeta = h('span.chat-msg-meta', ctx.liveMetaModel, ctx.liveMetaTokens, ctx.liveMetaCtx, ctx.liveMetaCache);
        ctx.liveMeta.replaceChildren(ctx.liveMetaMeta);
        // 没有数字时按钮禁用：点开一个空面板比不给入口更让人困惑。
        ctx.liveMetaCtx.addEventListener('click', () => openContextPanel(ctx, ctx.liveMetaCtx));
        // 明细卡只在「上下文」按钮上悬停/聚焦时展示，其余状态项（模型/tokens/缓存）不弹。
        const tip = () => { if (!contextPanel.el) scheduleMetaDetail(ctx.liveMetaCtx, ctx, { streaming: !ctx.foot }); };
        ctx.liveMetaCtx.addEventListener('mouseenter', tip);
        // 状态行会被正文顶下去：按指针是否离开整条消息来判断收起，而不是看 mouseleave 本身。
        ctx.liveMetaCtx.addEventListener('mouseleave', () => leaveMetaDetail(ctx.el));
        // 按钮聚焦时不再叠加悬停卡：面板与悬停卡同屏会互相遮挡。
        ctx.liveMetaCtx.addEventListener('focusin', tip);
        ctx.liveMetaCtx.addEventListener('focusout', hideMetaDetail);
    }

    function updateLiveMeta(ctx) {
        if (!ctx.liveMeta) return;
        ensureLiveMeta(ctx);
        ctx.liveMetaModel.textContent = `模型：${ctx.modelName || '等待确认'}`;
        ctx.liveMetaTokens.textContent = ctx.tokens ? `${fmt.number(ctx.tokens)} tokens` : 'Token：等待用量';
        const contextText = contextUsageText(ctx);
        ctx.liveMetaCtx.textContent = contextText || '上下文：等待用量';
        ctx.liveMetaCtx.disabled = !contextText;
        // 文案随用量变化，重打一次标记把可访问名同步到最新文案（BETA 不进名字）。
        Desk.ui.markBeta(ctx.liveMetaCtx, { title: '「上下文构成」为测试版功能' });
        if (ctx.cachedTokens !== null) {
            ctx.liveMetaCache.textContent = `缓存命中率: ${(ctx.cachedTokens / ctx.cachePromptTokens * 100).toFixed(2)}%`;
            ctx.liveMetaCache.hidden = false;
        } else {
            // 清空而不只是隐藏：读屏与文本断言都不该看到过期的命中率。
            ctx.liveMetaCache.textContent = '';
            ctx.liveMetaCache.hidden = true;
        }
        // 面板开着时同步刷新数字：预估换成实测后不能让用户还盯着旧值。
        if (contextPanel.el && contextPanel.anchor === ctx.liveMetaCtx) {
            closeContextPanel(false);
            openContextPanel(ctx, ctx.liveMetaCtx);
        }
    }

    function clearTyping(ctx) { if (ctx.typing) { ctx.typing.remove(); ctx.typing = null; } }

    function compactTokenCount(value) {
        const n = Number(value);
        if (!Number.isFinite(n) || n < 0) return '—';
        if (n >= 1000000) return `${(n / 1000000).toFixed(2).replace(/\.00$/, '').replace(/(\.\d)0$/, '$1')}M`;
        if (n >= 1000) return `${(n / 1000).toFixed(1).replace(/\.0$/, '')}K`;
        return fmt.number(Math.round(n));
    }

    function contextUsageText(ctx) {
        const used = Number(ctx.requestPromptTokens);
        const limit = Number(ctx.modelContextWindow);
        if (!Number.isFinite(used) || used <= 0 || !Number.isFinite(limit) || limit <= 0) return null;
        return `上下文 ${compactTokenCount(used)}/${compactTokenCount(limit)} · ${(used / limit * 100).toFixed(2)}%`;
    }

    // 页脚摘要在窄窗口下会被截断，悬停/聚焦时补一份完整明细：时间、模型、单次请求、上下文、缓存、
    // 耗时与数据来源。面板不接管指针（pointer-events: none），鼠标离开页脚即收起。
    const META_SOURCE_LABELS = {
        provider_actual: { text: '供应商实测', tone: 'ok' },
        estimated: { text: '本地估算', tone: 'warn' },
        unknown: { text: '来源未知', tone: 'muted' },
    };
    const META_WINDOW_SOURCE_LABELS = {
        configured: '模型定义配置',
        provider_confirmed: '供应商确认',
        fallback: '默认回退值',
    };
    let metaDetail = { el: null, timer: 0, anchor: null, raf: 0, hideTimer: 0 };
    /** 最近一次指针位置：流式期间正文变长会把状态行往下推，指针不动也会触发 mouseleave。 */
    let pointerAt = { x: -1, y: -1 };
    document.addEventListener('mousemove', (event) => {
        pointerAt = { x: event.clientX, y: event.clientY };
    }, { passive: true, capture: true });

    function buildMetaDetail(ctx, opts = {}) {
        const rows = [];
        if (ctx.createdAt) rows.push(['时间', fmt.dateTime(ctx.createdAt)]);
        if (ctx.modelName) rows.push(['模型', ctx.modelName]);
        if (ctx.mediaCost) rows.push(['生成成本', `${formatMediaCost(ctx.mediaCost)}${ctx.mediaKind === 'video' ? ' · 视频生成' : ' · 图片生成'}`]);
        if (ctx.tokens > 0) {
            rows.push(['本回复消耗', `${fmt.number(ctx.tokens)} tokens${ctx.usageCount > 1 ? `（${ctx.usageCount} 次请求累计）` : ''}`]);
        }
        const last = ctx.lastUsage;
        if (last && (last.promptTokens > 0 || last.completionTokens > 0)) {
            rows.push(['最近一次请求', `输入 ${compactTokenCount(last.promptTokens)} · 输出 ${compactTokenCount(last.completionTokens)}`]);
        }
        const used = Number(ctx.requestPromptTokens);
        const limit = Number(ctx.modelContextWindow);
        const hasContext = Number.isFinite(used) && used > 0 && Number.isFinite(limit) && limit > 0;
        if (hasContext) rows.push(['上下文占用', `${compactTokenCount(used)} / ${compactTokenCount(limit)} · ${(used / limit * 100).toFixed(2)}%`]);
        if (hasContext && ctx.contextWindowSource) rows.push(['窗口来源', META_WINDOW_SOURCE_LABELS[ctx.contextWindowSource] || ctx.contextWindowSource]);
        if (ctx.cachedTokens !== null && ctx.cachePromptTokens > 0) {
            rows.push(['缓存命中', `${(ctx.cachedTokens / ctx.cachePromptTokens * 100).toFixed(2)}% · 已缓存 ${compactTokenCount(ctx.cachedTokens)}`]);
        }
        if (opts.duration) rows.push(['本轮耗时', fmt.duration(opts.duration)]);
        if (opts.stopped) rows.push(['状态', '已停止']);
        else if (opts.streaming) rows.push(['状态', '正在生成']);
        const source = META_SOURCE_LABELS[ctx.contextSource] || null;
        const grid = h('div.chat-meta-tip-grid');
        rows.forEach(([label, value]) => grid.append(h('span.chat-meta-tip-key', label), h('span.chat-meta-tip-val', value)));
        const note = opts.streaming && ctx.contextSource === 'estimated'
            ? '生成中：输入量与构成是本地估算，本次请求返回后替换为实测值。'
            : !ctx.lastUsage ? '这条回复没有用量记录：会话可能早于用量持久化。'
            : ctx.contextSource === 'estimated' ? '数值为本地估算，不是供应商返回的实测值。'
            : ctx.contextSource === 'unknown' ? '数据来源无法确认，仅作参考。' : null;
        return h('div.chat-meta-tip', { role: 'tooltip' },
            h('div.chat-meta-tip-head',
                h('span.chat-meta-tip-title', '上下文与用量'),
                source ? h(`span.chat-meta-tip-badge.${source.tone}`, source.text) : null),
            grid,
            hasContext ? h('div.chat-meta-tip-bar', h('span', { style: { width: `${Math.min(100, used / limit * 100).toFixed(2)}%` } })) : null,
            note ? h('div.chat-meta-tip-note', note) : null);
    }

    function hideMetaDetail() {
        clearTimeout(metaDetail.timer);
        clearTimeout(metaDetail.hideTimer);
        if (metaDetail.raf) cancelAnimationFrame(metaDetail.raf);
        if (metaDetail.el) metaDetail.el.remove();
        window.removeEventListener('scroll', followMetaDetail, true);
        window.removeEventListener('resize', followMetaDetail);
        metaDetail = { el: null, timer: 0, anchor: null, raf: 0, hideTimer: 0 };
    }

    /**
     * 指针离开锚点后延时收起，并按指针坐标复核一次。
     *
     * <p>回复还在流式输出时，正文每长出一行都会把状态行往下顶，指针原地不动也会收到
     * mouseleave——直接收起会让"边生成边看详情"变成一闪而过。这里只在指针确实离开
     * 整条消息范围时才收起。</p>
     */
    function hideMetaDetailWhenPointerLeft(box) {
        clearTimeout(metaDetail.hideTimer);
        metaDetail.hideTimer = setTimeout(() => {
            metaDetail.hideTimer = 0;
            if (!metaDetail.el) return;
            const target = box && box.isConnected ? box : metaDetail.anchor;
            if (!target) { hideMetaDetail(); return; }
            const r = target.getBoundingClientRect();
            const inside = pointerAt.x >= r.left && pointerAt.x <= r.right
                && pointerAt.y >= r.top && pointerAt.y <= r.bottom;
            if (!inside) hideMetaDetail();
        }, 240);
    }

    /**
     * 指针离开「上下文」按钮：先取消尚未触发的展示——否则鼠标扫过按钮、卡会迟到 2 秒才弹出，
     * 看起来就像"别处悬停也弹卡"；已经展示的再按指针位置判断是否收起。
     */
    function leaveMetaDetail(box) {
        clearTimeout(metaDetail.timer);
        metaDetail.timer = 0;
        if (metaDetail.el) hideMetaDetailWhenPointerLeft(box);
    }

    /** 锚点是否还落在视口里：滚出视口才收起，不能因为对话在自动滚动就关掉正在看的浮层。 */
    function anchorOnScreen(anchor) {
        if (!anchor || !anchor.isConnected) return false;
        const r = anchor.getBoundingClientRect();
        return r.width > 0 && r.bottom > 0 && r.top < window.innerHeight;
    }

    /** 滚动/缩放时跟随锚点重排；回复仍在流式输出时页面会持续自动滚动，浮层必须跟着走。 */
    function followMetaDetail() {
        if (!metaDetail.el) return;
        if (!anchorOnScreen(metaDetail.anchor)) { hideMetaDetail(); return; }
        if (metaDetail.raf) return;
        metaDetail.raf = requestAnimationFrame(() => {
            metaDetail.raf = 0;
            if (!metaDetail.el) return;
            positionMetaDetail(metaDetail.el, metaDetail.anchor);
        });
    }

    function positionMetaDetail(el, anchor) {
        // 以整条页脚为锚：摘要多行时，浮层从按钮行下方开始，不盖住「复制/重试本轮」。
        const box = anchor.closest('.chat-msg-foot') || anchor;
        const r = box.getBoundingClientRect();
        const width = el.offsetWidth;
        const height = el.offsetHeight;
        let left = Math.max(8, Math.min(r.left, window.innerWidth - width - 8));
        let top = r.bottom + 6;
        if (top + height > window.innerHeight - 8) top = Math.max(8, r.top - height - 6);
        el.style.left = `${left}px`;
        el.style.top = `${top}px`;
    }

    // 悬停满 2 秒才展示明细卡，避免鼠标扫过时频繁弹窗遮挡正文。
    const META_DETAIL_HOVER_DELAY_MS = 2000;

    function scheduleMetaDetail(anchor, ctx, opts) {
        hideMetaDetail();
        metaDetail.timer = setTimeout(() => {
            metaDetail.timer = 0;
            if (!anchor.isConnected) return;
            const el = buildMetaDetail(ctx, opts);
            el.style.visibility = 'hidden';
            document.body.appendChild(el);
            positionMetaDetail(el, anchor);
            el.style.visibility = '';
            metaDetail.el = el;
            metaDetail.anchor = anchor;
            window.addEventListener('scroll', followMetaDetail, true);
            window.addEventListener('resize', followMetaDetail);
        }, META_DETAIL_HOVER_DELAY_MS);
    }

    // ==================== 上下文构成面板 ====================
    // 五类构成：系统提示词 / 工具及子智能体 / 对话消息 / MCP 与插件 / 技能。
    // 总量、上限、缓存是实测值；构成是请求期按字符量估算后按实测总量归一化的比例，
    // 因此面板必须标注来源，不能让用户拿去和账单对账。
    const CONTEXT_SEGMENT_META = {
        system: { label: '系统提示词' },
        tools: { label: '工具及子智能体' },
        messages: { label: '对话消息' },
        mcp: { label: 'MCP 与插件' },
        skills: { label: '技能' },
    };
    const CONTEXT_SEGMENT_ORDER = ['system', 'tools', 'messages', 'mcp', 'skills'];
    const CONTEXT_SOURCE_LABELS = {
        provider_actual: { text: '供应商实测', tone: 'ok' },
        estimated: { text: '本地估算', tone: 'warn' },
        unknown: { text: '来源未知', tone: 'muted' },
    };
    let contextPanel = { el: null, anchor: null, cleanup: null };

    /** 只接受已知 key 与正数；旧版本/坏数据一律丢弃，绝不把脏值画进构成条。 */
    function normalizeContextSegments(raw) {
        if (!Array.isArray(raw)) return [];
        const merged = new Map();
        raw.forEach((item) => {
            if (!item || typeof item !== 'object') return;
            const key = String(item.key || '');
            const tokens = Number(item.tokens);
            if (!CONTEXT_SEGMENT_META[key] || !Number.isFinite(tokens) || tokens <= 0) return;
            merged.set(key, (merged.get(key) || 0) + tokens);
        });
        return CONTEXT_SEGMENT_ORDER
            .filter((key) => merged.has(key))
            .map((key) => ({ key, tokens: merged.get(key) }));
    }

    function contextPercent(value, total) {
        const pct = value / total * 100;
        return `${pct.toFixed(1).replace(/\.0$/, '')}%`;
    }

    function buildContextPanel(ctx) {
        const used = Number(ctx.requestPromptTokens);
        const limit = Number(ctx.modelContextWindow);
        const hasContext = Number.isFinite(used) && used > 0 && Number.isFinite(limit) && limit > 0;
        const segments = Array.isArray(ctx.contextSegments) ? ctx.contextSegments : [];
        const source = CONTEXT_SOURCE_LABELS[ctx.contextSource] || null;

        const close = h('button.context-panel-close', {
            type: 'button', title: '关闭', 'aria-label': '关闭上下文用量',
            html: Desk.icon('x') || '×',
        });
        close.addEventListener('click', () => closeContextPanel(true));

        const head = h('div.context-panel-head',
            h('span.context-panel-title', '上下文用量'),
            source ? h(`span.context-badge.${source.tone}`, source.text) : null,
            close);

        const total = h('div.context-panel-total',
            h('span.context-panel-percent', hasContext ? `${(used / limit * 100).toFixed(2)}%` : '—'),
            h('span.context-panel-used', hasContext
                ? `已使用 ${compactTokenCount(used)} / ${compactTokenCount(limit)}`
                : '本次回复没有可用的上下文数据'));

        // 构成条：按窗口占比绘制，极小段保底 2px 可见（数值仍以图例为准）。
        const segNodes = new Map();
        const rowNodes = new Map();
        const meter = h('div.context-meter', {
            role: 'img',
            'aria-label': segments.length
                ? `上下文构成：${segments.map((s) => `${CONTEXT_SEGMENT_META[s.key].label} ${compactTokenCount(s.tokens)}`).join('，')}`
                : '上下文构成未记录',
        });
        if (hasContext) {
            if (segments.length) {
                segments.forEach((segment) => {
                    const seg = h(`span.context-meter-seg.ctx-${segment.key}`, {
                        style: { width: `${Math.min(100, segment.tokens / limit * 100).toFixed(3)}%` },
                    });
                    meter.appendChild(seg);
                    segNodes.set(segment.key, seg);
                });
            } else {
                meter.appendChild(h('span.context-meter-seg.ctx-used', {
                    style: { width: `${Math.min(100, used / limit * 100).toFixed(3)}%` },
                }));
            }
        }

        const legend = h('div.context-legend');
        if (segments.length && hasContext) {
            segments.forEach((segment) => {
                const row = h('div.context-legend-row',
                    h(`span.context-dot.ctx-${segment.key}`),
                    h('span.context-legend-label', CONTEXT_SEGMENT_META[segment.key].label),
                    h('span.context-legend-tokens', compactTokenCount(segment.tokens)),
                    h('span.context-legend-percent', contextPercent(segment.tokens, limit)));
                legend.appendChild(row);
                rowNodes.set(segment.key, row);
            });
        } else {
            legend.appendChild(h('div.context-legend-empty', hasContext
                ? '该消息没有构成明细：会话可能早于构成记录上线，仅显示总量。'
                : '该消息没有用量记录：会话可能早于用量持久化。'));
        }

        const footParts = [];
        if (hasContext) footParts.push(`${compactTokenCount(limit)} 上下文`);
        if (ctx.modelName) footParts.push(ctx.modelName);
        if (ctx.contextWindowSource) footParts.push(META_WINDOW_SOURCE_LABELS[ctx.contextWindowSource] || ctx.contextWindowSource);
        const note = !hasContext ? null
            : segments.length && ctx.contextSegmentsSource === 'estimated'
                ? '该请求没有实测总量，构成与总量均为本地估算。'
                : segments.length
                    ? '构成按本地估算归一化，总量为供应商实测。'
                    : null;

        const panel = h('div.context-panel', { role: 'dialog', 'aria-modal': 'false', 'aria-label': '上下文用量' },
            head, total, meter, legend,
            footParts.length ? h('div.context-panel-foot', footParts.join(' · ')) : null,
            note ? h('div.context-panel-note', note) : null);

        // 色块 ↔ 图例联动：悬停任一侧，同色段的另一侧一起加粗放大（.has-active / .is-active 驱动 CSS）。
        segments.forEach((segment) => {
            const seg = segNodes.get(segment.key);
            const row = rowNodes.get(segment.key);
            if (!seg || !row) return;
            const activate = () => {
                panel.classList.add('has-active');
                seg.classList.add('is-active');
                row.classList.add('is-active');
            };
            const deactivate = () => {
                panel.classList.remove('has-active');
                seg.classList.remove('is-active');
                row.classList.remove('is-active');
            };
            seg.addEventListener('mouseenter', activate);
            seg.addEventListener('mouseleave', deactivate);
            row.addEventListener('mouseenter', activate);
            row.addEventListener('mouseleave', deactivate);
        });

        return panel;
    }

    function positionFloating(el, anchor, { align = 'left', gap = 6 } = {}) {
        const r = anchor.getBoundingClientRect();
        const width = el.offsetWidth;
        const height = el.offsetHeight;
        let left = align === 'right' ? r.right - width : r.left;
        left = Math.max(8, Math.min(left, window.innerWidth - width - 8));
        let top = r.bottom + gap;
        if (top + height > window.innerHeight - 8) top = Math.max(8, r.top - height - gap);
        el.style.left = `${left}px`;
        el.style.top = `${top}px`;
    }

    function closeContextPanel(restoreFocus) {
        const current = contextPanel;
        if (!current.el) return;
        contextPanel = { el: null, anchor: null, cleanup: null };
        if (current.cleanup) current.cleanup();
        current.el.remove();
        if (current.anchor) {
            current.anchor.setAttribute('aria-expanded', 'false');
            if (restoreFocus && current.anchor.isConnected) current.anchor.focus({ preventScroll: true });
        }
    }

    function openContextPanel(ctx, anchor) {
        // 同一个按钮再次点击视为收起，符合 aria-expanded 的语义。
        if (contextPanel.el && contextPanel.anchor === anchor) {
            closeContextPanel(false);
            return;
        }
        closeContextPanel(false);
        hideMetaDetail();
        const el = buildContextPanel(ctx);
        el.style.visibility = 'hidden';
        document.body.appendChild(el);
        positionFloating(el, anchor);
        el.style.visibility = '';
        anchor.setAttribute('aria-expanded', 'true');
        const onDown = (e) => { if (!el.contains(e.target) && !anchor.contains(e.target)) closeContextPanel(false); };
        const onKey = (e) => {
            if (e.key !== 'Escape') return;
            e.stopPropagation();
            closeContextPanel(true);
        };
        // 流式输出时对话区会持续自动滚动：面板跟着锚点走，只有锚点滚出视口才收起。
        let raf = 0;
        const onReflow = () => {
            if (!anchorOnScreen(anchor)) { closeContextPanel(false); return; }
            if (raf) return;
            raf = requestAnimationFrame(() => {
                raf = 0;
                if (contextPanel.el === el) positionFloating(el, anchor);
            });
        };
        document.addEventListener('mousedown', onDown, true);
        document.addEventListener('keydown', onKey, true);
        window.addEventListener('resize', onReflow);
        window.addEventListener('scroll', onReflow, true);
        contextPanel = {
            el, anchor,
            cleanup: () => {
                if (raf) cancelAnimationFrame(raf);
                document.removeEventListener('mousedown', onDown, true);
                document.removeEventListener('keydown', onKey, true);
                window.removeEventListener('resize', onReflow);
                window.removeEventListener('scroll', onReflow, true);
            },
        };
    }

    function applyTokenUsage(ctx, usage) {
        if (!usage || typeof usage !== 'object') return;
        const totalTokens = Number(usage.totalTokens);
        if (Number.isFinite(totalTokens) && totalTokens > 0) ctx.tokens += totalTokens;
        const requestPromptTokens = Number(usage.requestPromptTokens !== undefined
            ? usage.requestPromptTokens : usage.promptTokens);
        if (Number.isFinite(requestPromptTokens) && requestPromptTokens > 0) ctx.requestPromptTokens = requestPromptTokens;
        const cachedTokens = usage.cachedTokens == null ? null : Number(usage.cachedTokens);
        const promptTokens = Number(usage.promptTokens);
        ctx.cachedTokens = cachedTokens !== null && Number.isInteger(cachedTokens) && cachedTokens >= 0
            && Number.isInteger(promptTokens) && promptTokens > 0 && cachedTokens <= promptTokens ? cachedTokens : null;
        ctx.cachePromptTokens = ctx.cachedTokens === null ? 0 : promptTokens;
        const modelContextWindow = Number(usage.modelContextWindow);
        if (Number.isFinite(modelContextWindow) && modelContextWindow > 0) ctx.modelContextWindow = modelContextWindow;
        // 明细浮层只认"最近一次请求"：合并气泡里多轮 usage 累加到 tokens，单次快照保留最后一条。
        ctx.usageCount += 1;
        ctx.lastUsage = {
            promptTokens: Number.isFinite(promptTokens) && promptTokens > 0 ? promptTokens : 0,
            completionTokens: Number.isFinite(Number(usage.completionTokens)) ? Number(usage.completionTokens) : 0,
        };
        if (usage.contextSource) ctx.contextSource = String(usage.contextSource);
        if (usage.contextWindowSource) ctx.contextWindowSource = String(usage.contextWindowSource);
        // 构成只保留最近一次请求的那份：合并气泡的多轮累计没有意义，面板口径与页脚一致。
        // 最近一次请求没有构成时必须清空，否则会显示上一轮的构成、与头部总量对不上。
        const segments = normalizeContextSegments(usage.contextSegments);
        ctx.contextSegments = segments;
        ctx.contextSegmentsSource = segments.length
            ? (usage.contextSegmentsSource === 'estimated' ? 'estimated' : 'estimated_normalized')
            : '';
    }

    /**
     * 请求发出前的构成预估：只覆盖"本请求的输入量 + 五段构成"，不碰累计 tokens、
     * 缓存命中与请求次数——那些只有实测 usage 才作数。实测到达后整体覆盖。
     */
    function applyContextEstimate(ctx, ev) {
        if (!ev || typeof ev !== 'object') return;
        const estimated = Number(ev.requestPromptTokens);
        if (Number.isFinite(estimated) && estimated > 0) ctx.requestPromptTokens = estimated;
        const modelContextWindow = Number(ev.modelContextWindow);
        if (Number.isFinite(modelContextWindow) && modelContextWindow > 0) ctx.modelContextWindow = modelContextWindow;
        if (ev.contextWindowSource) ctx.contextWindowSource = String(ev.contextWindowSource);
        ctx.contextSource = 'estimated';
        const segments = normalizeContextSegments(ev.contextSegments);
        ctx.contextSegments = segments;
        ctx.contextSegmentsSource = segments.length ? 'estimated' : '';
    }

    function formatMediaCost(cost) {
        const value = Number(cost);
        if (!Number.isFinite(value) || value <= 0) return null;
        return `¥${value.toLocaleString('zh-CN', { minimumFractionDigits: 2, maximumFractionDigits: 2 })}`;
    }

    function setMediaMeta(ctx, kind, model, cost) {
        if (!ctx) return;
        if (kind) ctx.mediaKind = kind;
        if (model) ctx.modelName = String(model);
        const value = Number(cost);
        if (Number.isFinite(value) && value > 0) ctx.mediaCost = (ctx.mediaCost || 0) + value;
    }

    function replaceMediaMeta(ctx, kind, model, entries) {
        if (!ctx) return;
        ctx.mediaKind = kind || ctx.mediaKind;
        if (model) ctx.modelName = String(model);
        ctx.mediaCost = null;
        (entries || []).forEach((entry) => setMediaMeta(ctx, kind, entry && entry.model, entry && entry.cost));
    }

    function newSeg(ctx) {
        clearTyping(ctx);
        const el = h('div.chat-text.md');
        const open = (target) => {
            const image = target.closest('img');
            if (image && el.contains(image) && image.getAttribute('src')) {
                previewMedia({ src: image.src, kind: 'image', name: image.alt || '图片' });
                return true;
            }
            const link = target.closest('a[href]');
            if (!link || !el.contains(link)) return false;
            const reference = link.getAttribute('href');
            const kind = mediaKind(reference);
            if (kind === 'html') { openHtmlReference(reference, ctx._sess?.id, ctx._sess?.workspacePath, false, true); return true; }
            if (!kind || !/^(https?:|file:|uploads\/|\/api\/files\/)/i.test(reference)) return false;
            previewMedia({ src: /^https?:/i.test(reference) ? reference : '', reference, kind, name: link.textContent.trim() || baseName(reference), sessionKey: ctx._sess?.id });
            return true;
        };
        el.addEventListener('click', (event) => { if (open(event.target)) { event.preventDefault(); event.stopPropagation(); } });
        el.addEventListener('keydown', (event) => { if (event.target.tagName === 'IMG' && (event.key === 'Enter' || event.key === ' ')) { event.preventDefault(); open(event.target); } });
        ctx.body.appendChild(el);
        ctx.seg = { el, buf: '', timer: 0, sessionKey: ctx._sess && ctx._sess.id };
        ctx.segs.push(ctx.seg);
        return ctx.seg;
    }

    function renderSeg(seg, live) {
        seg.timer = 0;
        Desk.md.mount(seg.el, rewriteLocal(seg.buf), { sessionKey: seg.sessionKey, mediaLinks: true });
        seg.el.querySelectorAll('img').forEach((image) => { image.tabIndex = 0; image.setAttribute('role', 'button'); image.setAttribute('aria-label', '预览图片：' + (image.alt || '图片')); });
        if (live) seg.el.appendChild(h('span.chat-cursor'));
    }

    function flushSeg(ctx, live) {
        if (!ctx.seg) return;
        if (ctx.seg.timer) { clearTimeout(ctx.seg.timer); ctx.seg.timer = 0; }
        renderSeg(ctx.seg, live);
    }

    function refreshStream(sess) {
        if (!sess || !sess.run) return;
        // 后台窗口可能延迟渲染定时器；切回时立即补绘已接收的正文。
        flushSeg(sess.run.asst, true);
        stick(sess);
    }

    function ensureThink(ctx) {
        clearTyping(ctx);
        if (!ctx.think) {
            const pre = h('div.chat-think-body');
            const det = h('details.chat-think', h('summary', h('span', { html: Desk.icon('brain') }), '思考过程'), pre);
            ctx.body.insertBefore(det, ctx.body.firstChild);
            ctx.think = { det, pre };
        }
        return ctx.think;
    }

    function ensureChip(ctx, sess) {
        clearTyping(ctx);
        if (!ctx.chip) {
            ctx.chip = h('button.chat-exec-chip', { type: 'button', title: '打开右侧工具详情并定位到最新调用', 'aria-label': '打开右侧工具详情并定位到最新调用', onclick: openActivityFromChip });
            if (ctx.seg) ctx.seg = null; // 工具之后的文字另起一段
            ctx.body.appendChild(ctx.chip);
        }
        return ctx.chip;
    }

    function updateChip(ctx, sess) {
        if (!ctx.chip) return;
        const tools = sess.act.tools;
        const run = tools.filter((t) => t.status === 'running').length;
        const fail = tools.filter((t) => t.status === 'fail').length;
        ctx.chip.textContent = '';
        ctx.chip.appendChild(h('span', { html: Desk.icon('wrench') }));
        ctx.chip.appendChild(h('span', `工具 ${tools.length}`));
        ctx.chip.appendChild(h('span.chat-chip-state', { class: run ? 'run' : fail ? 'fail' : 'ok' }, run ? '运行中' : fail ? `${fail} 个失败` : '已完成'));
        ctx.chip.appendChild(h('span.chat-chip-go', { html: Desk.icon('chevron-right') }));
    }

    function staticChip(ctx, n) {
        ctx.chipLabel = h('span', `工具 ${n}`);
        ctx.chip = h('button.chat-exec-chip', { type: 'button', title: '打开右侧工具详情并定位到最新调用', 'aria-label': '打开右侧工具详情并定位到最新调用', onclick: openActivityFromChip },
            h('span', { html: Desk.icon('wrench') }), ctx.chipLabel, h('span.chat-chip-go', { html: Desk.icon('chevron-right') }));
        ctx.body.appendChild(ctx.chip);
    }

    function buildFooter(ctx, { stopped, onRetry, duration }) {
        hideMetaDetail();
        // 只收起挂在这个气泡上的面板：其它消息的页脚重建不该打断正在看的面板。
        // 流式期间开着面板时，页脚会用正式按钮替换状态行，这里接力重开，避免面板莫名消失。
        const reopenPanel = !!contextPanel.el && !!contextPanel.anchor && ctx.el.contains(contextPanel.anchor);
        if (reopenPanel) closeContextPanel(false);
        if (ctx.liveMeta) { ctx.liveMeta.remove(); ctx.liveMeta = null; }
        if (ctx.foot) ctx.foot.remove();
        const text = ctx.segs.map((s) => s.buf).join('\n\n');
        const contextText = contextUsageText(ctx);
        const cacheText = ctx.cachedTokens === null ? null : `缓存命中率: ${(ctx.cachedTokens / ctx.cachePromptTokens * 100).toFixed(2)}%`;
        const metaParts = [
            { value: ctx.createdAt ? fmt.clock(ctx.createdAt) : fmt.clock(Date.now()), className: 'chat-meta-time' },
            { value: ctx.modelName || null, className: 'chat-meta-model' },
            { value: formatMediaCost(ctx.mediaCost), className: 'chat-meta-cost' },
            { value: ctx.tokens ? `${fmt.number(ctx.tokens)} tokens` : null },
            { value: contextText },
            { value: cacheText },
            { value: duration ? fmt.duration(duration) : null },
            { value: stopped ? '已停止' : null },
            { value: ctx.reasoningNote || null },
        ].filter((part) => part.value);
        // 每一项是独立的换行单元：整项一起换行，只有单项本身就宽过整行时才在内部折断；
        // 分隔点由 CSS 的 ::before 生成，避免折行后行首出现孤立的分隔符文本节点。
        const meta = h('span.chat-msg-meta.faint.micro', { tabindex: '0' });
        metaParts.forEach((part) => {
            if (part.value === contextText) {
                // 上下文文本是唯一能打开构成面板的入口；其余片段仍是纯文本，避免到处可点。
                const button = h('button.chat-meta-item.chat-context-usage', {
                    type: 'button', title: '查看上下文构成',
                    'aria-haspopup': 'dialog', 'aria-expanded': 'false',
                }, part.value);
                // 上下文构成（五段）是 beta.10 之后新增的入口，按钮上打 BETA 标记。
                Desk.ui.markBeta(button, { title: '「上下文构成」为测试版功能' });
                button.addEventListener('click', () => openContextPanel(ctx, button));
                meta.appendChild(button);
                ctx.contextButton = button;
                return;
            }
            const className = part.className || (part.value === cacheText ? 'chat-cache-usage' : '');
            meta.appendChild(className ? h(`span.chat-meta-item.${className}`, part.value) : h('span.chat-meta-item', part.value));
        });
        // 明细卡只在「上下文」按钮上悬停/聚焦时展示，其余页脚项（模型/tokens/缓存/耗时）不弹。
        if (ctx.contextButton) {
            ctx.contextButton.addEventListener('mouseenter', () => scheduleMetaDetail(ctx.contextButton, ctx, { stopped, duration }));
            ctx.contextButton.addEventListener('mouseleave', hideMetaDetail);
            ctx.contextButton.addEventListener('focus', () => scheduleMetaDetail(ctx.contextButton, ctx, { stopped, duration }));
            ctx.contextButton.addEventListener('blur', hideMetaDetail);
        }
        const copy = h('button.btn.btn-ghost.btn-sm', { type: 'button', title: '复制回复', html: Desk.icon('copy') + '<span>复制</span>' });
        copy.addEventListener('click', () => { Desk.clipboard.writeText(text).then(() => Desk.ui.toast('已复制', 'success', 1200)).catch(() => Desk.ui.toast('复制失败', 'error')); });
        // 操作按钮收进一个整体：摘要换行时按钮整组下移右对齐，不会被拆成一行一个。
        const actions = h('div.chat-msg-actions',
            text ? copy : null,
            onRetry ? h('button.btn.btn-ghost.btn-sm', { type: 'button', title: '重试本轮', dataset: { act: 'retry' }, html: Desk.icon('refresh') + '<span>重试本轮</span>', onclick: onRetry }) : null,
            onRetry ? h('button.btn.btn-ghost.btn-sm', { type: 'button', onclick: () => editAndResend(ctx._sess) }, '编辑后重发') : null);
        ctx.foot = h('div.chat-msg-foot', meta, actions);
        ctx.messageIds = normalizeMessageIds(ctx.messageIds && ctx.messageIds.length ? ctx.messageIds : ctx.messageId);
        ctx.messageId = ctx.messageIds[ctx.messageIds.length - 1] || '';
        ctx.el.dataset.messageId = ctx.messageId;
        ctx.el.dataset.messageIds = JSON.stringify(ctx.messageIds);
        const controls = messageControls(ctx._sess, ctx.el, ctx.messageId, text);
        if (controls) actions.prepend(...controls);
        ctx.el.appendChild(ctx.foot);
        // 面板原本开在状态行上：换成正式页脚按钮后重新打开，读数与锚点都跟着走。
        if (reopenPanel && ctx.contextButton && ctx.contextButton.isConnected) {
            openContextPanel(ctx, ctx.contextButton);
        }
    }

    function clearInterruptedCard(ctx) {
        if (!ctx.interruptedEl) return;
        ctx.interruptedEl.remove();
        ctx.interruptedEl = null;
    }

    function interruptedCard(sess, ctx, info) {
        clearInterruptedCard(ctx);
        if (info.messageId) { ctx.messageId = info.messageId; ctx.messageIds = [info.messageId]; }
        const ambiguous = info.toolAmbiguous === true;
        const continuable = info.continuable === true && !ambiguous;
        const status = h('div.small.muted.chat-int-status', { role: 'status' });
        const contBtn = h('button.btn.btn-sm', { type: 'button', disabled: !continuable, dataset: { act: 'continue' }, title: continuable ? '' : '本次中断不可继续生成', html: Desk.icon('play') + '<span>继续生成</span>' });
        const restartBtn = h('button.btn.btn-sm', { type: 'button', dataset: { act: 'restart' }, html: Desk.icon('refresh') + '<span>重新开始</span>' });
        const card = h('div.chat-int', { role: 'status' },
            h('div.chat-int-head', h('span', { html: Desk.icon('alert') }), h('span', ambiguous ? '工具执行状态未知，已停止自动重试' : continuable ? '回复被中断' : '本轮生成失败'), h('span.faint.small', describeReason(info.reason))),
            h('div.small.muted', ambiguous ? '工具调用过程中连接中断。为避免重复执行，系统没有自动重试，请确认工具执行状态后再决定。'
                : (continuable ? '已保留已生成的内容，可以接着写完。' : '本轮尚未生成可续写的正文，可以重试本轮，或编辑原问题后重新发送。')),
            h('div.chat-int-actions', contBtn, restartBtn), status);
        contBtn.addEventListener('click', () => continueGeneration(sess, ctx, info, card, status, contBtn, restartBtn));
        restartBtn.textContent = ambiguous ? '查看工具状态' : '重试本轮';
        restartBtn.addEventListener('click', () => ambiguous ? setActOpen(true) : retryLast(sess));
        card.querySelector('.chat-int-actions').appendChild(h('button.btn.btn-sm', { type: 'button', onclick: () => editAndResend(sess) }, '编辑后重发'));
        ctx.interruptedEl = card;
        ctx.body.appendChild(card);
    }
    function describeReason(r) {
        const m = { network: '网络中断', timeout: '响应超时', upstream_error: '模型服务异常', rate_limited: '触发限流', server_error: '服务端错误' };
        return m[r] || (r ? String(r) : '连接提前关闭');
    }

    // ================= 历史加载 =================
    async function loadHistory(sess) {
        const turnVersion = sess.turnVersion;
        sess.loading = true;
        let msgs = null;
        try {
            msgs = await Desk.api.get('/api/sessions/' + encodeURIComponent(sess.id));
        } catch (err) {
            sess.loading = false;
            if (sess.turnVersion !== turnVersion || S.deleted.has(sess.id)) return;
            if (err.status === 404) { sess.loaded = true; sess.draft = true; renderEmpty(sess); return; }
            sess.el.querySelectorAll('.chat-load-err').forEach((n) => n.remove());
            sess.el.insertBefore(h('div.chat-load-err', Desk.ui.errorBox('读取会话失败：' + (err.message || '后端不可达')),
                h('button.btn.btn-sm', { type: 'button', onclick: () => { sess.loaded = false; loadHistory(sess); } }, '重试')), sess.slot);
            return;
        }
        sess.loading = false;
        if (sess.run || sess.turnVersion !== turnVersion || S.deleted.has(sess.id)) return; // 旧轮次历史不可覆盖实时正文，包括已经结束的回复。
        sess.loaded = true;
        [...sess.el.children].forEach((c) => { if (c !== sess.slot) c.remove(); });
        sess.hasMessages = false;
        sess.act = P.activity.newModel();
        let asst = null;
        const asstCtxs = [];
        const list = Array.isArray(msgs) ? msgs : [];
        sess.messages = list;
        let previousHistoryMessage = null;
        list.forEach((m) => {
            if (m.role === 'summary') {
                append(sess, h('div.chat-summary-note.small.muted', '较早的对话已被压缩为摘要：' + clip(m.content, 160)));
                return;
            }
            if (isToolMediaMessage(m)) {
                // view_image 等"加载"型工具图片只是中间过程，不进历史正文；
                // 只有 generate_image 这类产出物才挂回助手气泡展示。
                if (toolMediaInfo(m).action !== 'generate') {
                    previousHistoryMessage = m;
                    return;
                }
                // 工具产物：挂回助手气泡，不建用户气泡、不重置 asst，也不污染 lastUser。
                hideEmpty(sess);
                if (!asst) {
                    asst = asstMessage(false);
                    asst.createdAt = m.createdAt;
                    asst._sess = sess;
                    asst.nToolEvents = 0;
                    asstCtxs.push(asst);
                    append(sess, asst.el);
                }
                renderToolMedia(asst, m, sess);
                previousHistoryMessage = m;
                return;
            }
            if (m.role === 'user') {
                const text = stripSuffix(m.content).trim();
                // 生图参考图以受控 workspace 引用保存在 referenceImages；普通聊天附件
                // 仍使用 images。两者都属于用户气泡，恢复时必须合并到同一附件列表。
                const persistedAttachments = [...(m.images || []), ...(m.referenceImages || [])];
                const atts = persistedAttachments.map((p) => (String(p).startsWith('data:')
                    ? { src: p, type: String(p).slice(5).split(';')[0], image: String(p).startsWith('data:image/'), name: '' }
                    : { path: p, image: IMAGE_EXT.test(p), name: baseName(p) }));
                (m.videos || []).forEach((p) => atts.push({ path: p, video: true, name: baseName(p) }));
                (m.audios || []).forEach((p) => atts.push({ path: p, name: baseName(p) }));
                if (!text && !atts.length) { previousHistoryMessage = m; return; }
                hideEmpty(sess);
                append(sess, userMessage(text, atts, m.createdAt, m.messageId, sess, m.promptOptimized ? (m.promptOriginal || '') : undefined));
                sess.lastUser = { text, attachments: persistedAttachments.filter((p) => !String(p).startsWith('data:')).map((p) => ({ path: p, name: baseName(p), type: '' })) };
                asst = null;
                previousHistoryMessage = m;
                return;
            }
            if (m.role !== 'assistant') { previousHistoryMessage = m; return; }
            const mediaMode = ['image', 'image_edit', 'video'].includes(m.mode);
            // Compatibility for sessions written before image requests had a persisted user
            // message: reconstruct the user turn from the assistant's prompt metadata. This
            // lets existing sessions display correctly while new writes use user → assistant.
            const mediaPrompt = String(m.imagePrompt || m.videoPrompt || '').trim();
            const hasPersistedMediaUser = mediaMode && previousHistoryMessage?.role === 'user'
                && previousHistoryMessage.mode === m.mode;
            const legacyMediaUser = mediaMode && !hasPersistedMediaUser && mediaPrompt;
            if (legacyMediaUser) {
                const references = (m.referenceImages || []).map((p) => String(p).startsWith('data:')
                    ? { src: p, type: String(p).slice(5).split(';')[0], image: String(p).startsWith('data:image/'), name: '' }
                    : { path: p, image: IMAGE_EXT.test(p), name: baseName(p) });
                hideEmpty(sess);
                append(sess, userMessage(mediaPrompt, references, m.createdAt, null, sess));
            }
            if (mediaMode) asst = null;
            if (!asst) {
                asst = asstMessage(false);
                asst.createdAt = m.createdAt;
                asst._sess = sess;
                asst.nToolEvents = 0;
                asstCtxs.push(asst);
                hideEmpty(sess);
                append(sess, asst.el);
            }
            if (m.thinkingContent && !asst.think) { ensureThink(asst).pre.textContent = m.thinkingContent; }
            const n = (m.executionEvents && m.executionEvents.length) || (m.toolCallRecords && m.toolCallRecords.length) || 0;
            if (n) { asst.nToolEvents += n; if (!asst.chip) staticChip(asst, 0); asst.chipLabel.textContent = `工具 ${asst.nToolEvents}`; }
            const legacyPromptOnly = legacyMediaUser && m.content && m.content.trim() === mediaPrompt;
            if (m.content && m.content.trim() && !legacyPromptOnly) {
                const seg = newSeg(asst); seg.buf = m.content; renderSeg(seg, false);
            }
            if (Array.isArray(m.imageMetas) && m.imageMetas.length) {
                replaceMediaMeta(asst, 'image', m.imageMetas[0]?.model, m.imageMetas);
            }
            if (Array.isArray(m.videoMetas) && m.videoMetas.length) {
                replaceMediaMeta(asst, 'video', m.videoMetas[0]?.model, m.videoMetas);
            }
            (m.images || []).forEach((ref) => renderGeneratedMedia(asst.body, ref, 'image', sess.id));
            (m.videos || []).forEach((ref) => renderGeneratedMedia(asst.body, ref, 'video', sess.id));
            (m.audios || []).forEach((ref) => renderGeneratedMedia(asst.body, ref, 'audio', sess.id));
            if (mediaMode && (m.imageStatus || m.videoStatus) && (m.imageStatus || m.videoStatus) !== 'succeeded') {
                asst.body.appendChild(h('div.small.muted', '生成状态：' + (m.imageStatus || m.videoStatus) + ' ' + (m.imageErrorCode || m.videoErrorCode || '')));
                if (['failed', 'cancelled'].includes(m.imageStatus || m.videoStatus)) {
                    const kind = m.mode === 'video' ? 'video' : 'image';
                    asst.body.appendChild(h('button.btn.btn-sm', { type: 'button', onclick: () => {
                        if (!comp.selectMediaModel(kind, (kind === 'video' ? m.videoMetas : m.imageMetas)?.[0]?.model, m.mode === 'image_edit' ? 'edit' : 'image')) {
                            Desk.ui.toast('请先配置可用的' + (kind === 'video' ? '视频' : '图片') + '模型', 'warning'); return;
                        }
                        comp.setText(m.videoPrompt || m.imagePrompt || m.content || '');
                        if (m.mode === 'image_edit') Desk.ui.toast('请重新添加参考图片后重试', 'info');
                        comp.focus();
                    } }, '编辑后重试'));
                }
            }
            if (m.modelInfo) asst.modelName = displayModelInfo(m.modelInfo) || asst.modelName;
            if (m.tokenUsage) applyTokenUsage(asst, m.tokenUsage);
            asst.mediaMode = mediaMode || asst.mediaMode;
            asst.createdAt = m.createdAt || asst.createdAt;
            asst.streamStatus = m.streamStatus || '';
            if (m.messageId) {
                if (!asst.messageIds.includes(m.messageId)) asst.messageIds.push(m.messageId);
                asst.messageId = m.messageId;
            }
            asst.contentHash = m.streamContentHash || asst.contentHash;
            if (mediaMode) { asst.mediaMode = true; asst = null; }
            previousHistoryMessage = m;
        });
        // 每条助手气泡补页脚；最后一条若是被中断的部分回复，补「继续生成」
        asstCtxs.forEach((c, i) => buildFooter(c, { stopped: false, onRetry: !c.mediaMode && i === asstCtxs.length - 1 && !c.nToolEvents && !(c.streamStatus && c.streamStatus !== 'complete' && c.streamStatus !== 'completed') ? () => retryLast(sess) : null }));
        const lastCtx = asstCtxs[asstCtxs.length - 1];
        if (lastCtx && (lastCtx.streamStatus === 'partial_interrupted' || lastCtx.streamStatus === 'tool_ambiguous' || lastCtx.streamStatus === 'failed')) {
            interruptedCard(sess, lastCtx, { continuable: lastCtx.streamStatus === 'partial_interrupted', toolAmbiguous: lastCtx.streamStatus === 'tool_ambiguous', reason: '', messageId: lastCtx.messageId, contentHash: lastCtx.contentHash });
        }
        if (!sess.hasMessages) renderEmpty(sess);
        sess.act = P.activity.fromHistory(P.activity.newModel(), list);
        sess.pinnedBottom = true;
        stick(sess);
        if (sess.selectMode) updateMessageControls(sess);
        if (S.cur === sess) renderActivity();
        restoreMediaTasks(sess, turnVersion);
    }

    // ================= 发送与流式 =================
    async function uploadFiles(files) {
        const r = await Desk.api.post('/api/upload', { images: files.map((f) => ({ data: f.data, name: f.name, type: f.type })) });
        const paths = r.files || [];
        return r.attachments || paths.map((p, i) => ({ path: p, name: files[i] ? files[i].name : baseName(p), type: files[i] ? files[i].type : '' }));
    }

    function renderGeneratedMedia(parent, reference, kind, sessionKey) {
        if (!reference) return;
        const media = kind !== 'image'
            ? h(kind + '.chat-gen-video', { controls: true, preload: 'metadata', 'aria-label': kind === 'video' ? '生成的视频' : '生成的音频' })
            : h('img.chat-gen-img', { alt: '生成的图片', loading: 'lazy' });
        const status = h('span.small.muted', '正在加载媒体...');
        const title = kind === 'image' ? '生成的图片' : kind === 'video' ? '生成的视频' : '生成的音频';
        const show = () => previewMedia({ src: media.src, reference, kind, name: mediaDownloadName(reference, kind), sessionKey });
        const actions = h('div.chat-media-actions',
            h('button.btn.btn-ghost.btn-sm', { type: 'button', title: `预览${title}`, 'aria-label': `预览${title}`, html: Desk.icon('eye') + '<span>预览</span>', onclick: show }),
            h('button.btn.btn-ghost.btn-sm', { type: 'button', title: `下载${title}`, 'aria-label': `下载${title}`, html: Desk.icon('download') + '<span>下载</span>', onclick: () => downloadMedia({ src: media.src, reference, kind, name: mediaDownloadName(reference, kind), sessionKey }) }));
        parent.append(status, media, actions);
        if (kind === 'image') {
            media.tabIndex = 0;
            media.setAttribute('role', 'button');
            media.setAttribute('aria-label', '预览生成的图片');
            media.addEventListener('click', show);
            media.addEventListener('keydown', (event) => { if (event.key === 'Enter' || event.key === ' ') { event.preventDefault(); show(); } });
        }
        const failed = () => {
            if (!status.isConnected) parent.insertBefore(status, media);
            status.replaceChildren(document.createTextNode('媒体加载失败 '), h('button.btn.btn-sm', { type: 'button', onclick: load }, '重试加载'));
        };
        media.addEventListener('error', failed);
        media.addEventListener(kind !== 'image' ? 'loadedmetadata' : 'load', () => { status.remove(); });
        let previousUrl = '', observer = null;
        const load = () => {
            if (!status.isConnected) parent.insertBefore(status, media);
            status.textContent = '正在加载媒体...';
            if (String(reference).startsWith('data:')) { media.src = reference; return; }
            // 工具产物可能是绝对路径（view_image 常返回工作空间外的文件），
            // 统一交给 mediaApiPath 决定走 /api/files 还是 /api/local-file。
            let target = '';
            try { target = mediaApiPath(reference, sessionKey); } catch (err) { failed(); return; }
            Desk.api.blobUrl(target).then((url) => {
            if (!media.isConnected) { URL.revokeObjectURL(url); return; }
            if (previousUrl) URL.revokeObjectURL(previousUrl);
            previousUrl = url;
            media.src = url;
            if (!observer) {
                observer = new MutationObserver(() => {
                    if (!media.isConnected) { observer.disconnect(); URL.revokeObjectURL(previousUrl); }
                });
                observer.observe(document.body, { childList: true, subtree: true });
            }
            }).catch(failed);
        };
        load();
    }

    /**
     * 历史里的「工具产物」：view_image 加载、generate_image 生成的图片被持久化成
     * user 消息，但用户并没有发过它们。这里把它们挂回助手气泡，标注工具名与张数，
     * 不再生成用户气泡，也不改动实时请求路径。
     */
    function renderToolMedia(asst, m, sess) {
        const info = toolMediaInfo(m);
        const refs = [...new Set((m.images || []).filter(Boolean))];
        if (!refs.length) return;
        const label = info.action === 'generate' ? '生成的图片' : '加载的图片';
        const head = h('div.chat-tool-media-head',
            h('span.chat-tool-media-tag', '工具产物'),
            h('span.chat-tool-media-tool', info.tool),
            h('span.chat-tool-media-meta', `${label} · ${refs.length} 张`));
        if (info.names) head.title = info.names.split('、').join('\n');
        const body = h('div.chat-tool-media-body');
        refs.forEach((ref) => {
            const item = h('div.chat-tool-media-item');
            body.appendChild(item);
            renderGeneratedMedia(item, ref, 'image', sess.id);
        });
        asst.body.appendChild(h('div.chat-tool-media', { dataset: { tool: info.tool } }, head, body));
    }

    async function startMediaTask(sess, kind, payload, files, onAccepted, fromQueue) {
        if (sess.run) return false;
        sess.queuePaused = false;
        const run = { media: true, kind, ctrl: new AbortController(), stopping: false };
        sess.run = run;
        sess.turnVersion++;
        emitBusy();
        if (onAccepted) onAccepted();
        try {
            await ensureServerSession(sess);
        } catch (err) {
            sess.run = null; emitBusy();
            if (S.cur === sess && !fromQueue) comp.restore(payload.finalPrompt || payload.prompt, files || []);
            Desk.ui.toast('创建会话失败：' + err.message, 'error');
            return false;
        }
        hideEmpty(sess);
        append(sess, userMessage(payload.finalPrompt || payload.prompt, (files || []).map((f) => ({ name: f.name, src: f.data, type: f.type, image: f.type.startsWith('image/'), video: f.type.startsWith('video/') })), Date.now(), null, sess));
        const ctx = asstMessage(false);
        ctx._sess = sess;
        ctx.createdAt = Date.now();
        ctx.mediaMode = true;
        ctx.mediaKind = kind;
        ctx.modelName = payload.model || '';
        append(sess, ctx.el);
        const status = h('span', '正在提交生成任务...');
        const actions = h('div.chat-media-task', status);
        ctx.body.appendChild(actions);
        sess.loaded = true;
        try {
            const task = await Desk.api.post(`/api/${kind}/tasks`, payload);
            if (!task || !task.taskId) throw new Error('服务端未返回任务标识');
            run.taskId = task.taskId;
            monitorMediaTask(sess, run, ctx, task, payload, files);
            return true;
        } catch (err) {
            const rejected = [400, 401, 403, 404, 409, 422].includes(err.status);
            status.textContent = (rejected ? '任务未受理：' : '提交结果未知，请检查会话或任务状态后再重试，避免重复计费：') + (err.message || '连接中断');
            sess.run = null; emitBusy();
            if (rejected) actions.appendChild(h('button.btn.btn-sm', { type: 'button', onclick: () => startMediaTask(sess, kind, payload, files) }, '重新生成'));
            return true;
        }
    }

    function monitorMediaTask(sess, run, ctx, initial, payload, files) {
        const kind = run.kind;
        const taskId = initial.taskId;
        const actions = ctx.body.querySelector('.chat-media-task') || h('div.chat-media-task');
        if (!actions.parentNode) ctx.body.appendChild(actions);
        let timer;
        const update = async (task) => {
            if (S.deleted.has(sess.id) || sess.run !== run) return;
            actions.replaceChildren();
            if (task.status === 'SUCCEEDED') {
                actions.appendChild(h('span.small.muted', kind === 'image' ? '图片生成完成' : '视频生成完成'));
                const entries = kind === 'image'
                    ? (task.images || []).map((image) => ({ model: task.model, cost: image.cost }))
                    : task.video ? [{ model: task.model, cost: task.video.cost }] : [];
                replaceMediaMeta(ctx, kind, task.model || ctx.modelName, entries);
                const refs = kind === 'image' ? (task.images || []).map((image) => image.reference) : [task.video && task.video.reference];
                refs.filter(Boolean).forEach((ref) => renderGeneratedMedia(ctx.body, ref, kind, sess.id));
                buildFooter(ctx, { stopped: false });
                sess.run = null; emitBusy(); stick(sess);
                drainQueue(sess);
                return;
            }
            if (['FAILED', 'CANCELLED', 'UNKNOWN'].includes(task.status)) {
                actions.appendChild(h('span', (task.status === 'UNKNOWN' ? '生成结果未知，可能已产生费用' : task.message || (task.status === 'CANCELLED' ? '任务已取消' : '生成失败'))));
                if (task.recoverable) actions.appendChild(h('button.btn.btn-sm', { type: 'button', onclick: async event => {
                    event.target.disabled = true;
                    try {
                        const recovered = await Desk.api.post(`/api/${kind}/tasks/${encodeURIComponent(taskId)}/recover`, {});
                        const recoveryRun = { media: true, kind, taskId, ctrl: new AbortController(), stopping: false };
                        sess.run = recoveryRun; emitBusy(); monitorMediaTask(sess, recoveryRun, ctx, recovered, null, files);
                    } catch (error) { event.target.disabled = false; Desk.ui.toast('恢复失败：' + error.message, 'error'); }
                } }, '查询原任务结果'));
                if (!task.recoverable && task.status !== 'UNKNOWN' && task.retryable !== false && payload) {
                    actions.appendChild(h('button.btn.btn-sm', { type: 'button', onclick: () => startMediaTask(sess, kind, payload, files) }, '重新生成'));
                }
                buildFooter(ctx, { stopped: task.status === 'CANCELLED' });
                sess.run = null; emitBusy();
                markQueuePaused(sess);
                return;
            }
            if (task.phase === 'AWAITING_AUTHORIZATION') {
                actions.appendChild(h('span', '费用未知，确认后可能产生费用。'));
                const button = h('button.btn.btn-sm', { type: 'button', onclick: async () => {
                    button.disabled = true;
                    try { await Desk.api.post(`/api/image/tasks/${encodeURIComponent(taskId)}/confirm`, { planHash: task.planHash || '' }); await poll(); }
                    catch (err) { button.disabled = false; Desk.ui.toast('确认失败：' + err.message, 'error'); }
                } }, '确认并生成');
                actions.appendChild(button);
                return;
            }
            actions.appendChild(h('span', task.phaseLabel || (kind === 'image' ? '图片生成中...' : '视频生成中...')));
            timer = setTimeout(poll, 2000);
        };
        const poll = async () => {
            clearTimeout(timer);
            try { await update(await Desk.api.get(`/api/${kind}/tasks/${encodeURIComponent(taskId)}`)); }
            catch (err) {
                if (sess.run !== run) return;
                actions.replaceChildren(h('span', '任务状态读取失败：' + (err.message || '连接中断')),
                    h('button.btn.btn-sm', { type: 'button', onclick: poll }, '重试查询'));
            }
        };
        run.refreshMedia = poll;
        update(initial);
    }

    async function restoreMediaTasks(sess, turnVersion) {
        if (sess.draft || sess.run || isChannelSession(sess)) return;
        const results = await Promise.allSettled(['image', 'video'].map((kind) => Desk.api.get(`/api/${kind}/tasks?sessionId=${encodeURIComponent(sess.id)}`)));
        if (sess.run || sess.turnVersion !== turnVersion || S.deleted.has(sess.id)) return;
        for (let i = 0; i < results.length; i++) {
            const tasks = results[i].status === 'fulfilled' && results[i].value && results[i].value.tasks;
            if (!Array.isArray(tasks) || !tasks.length) continue;
            const task = tasks[0], kind = i === 0 ? 'image' : 'video';
            const ctx = asstMessage(false);
            ctx._sess = sess;
            ctx.createdAt = task.createdAt || Date.now();
            ctx.mediaMode = true;
            ctx.mediaKind = kind;
            ctx.modelName = task.model || '';
            hideEmpty(sess); append(sess, ctx.el);
            const run = { media: true, kind, taskId: task.taskId, ctrl: new AbortController(), stopping: false };
            sess.run = run; emitBusy();
            monitorMediaTask(sess, run, ctx, task, null, null);
            break;
        }
    }

    function resetTurnActivity(sess) {
        sess.act = P.activity.newModel();
    }

    // ================= 待发送队列 =================
    // 队列挂在会话上（sess.queue），切换会话互不影响；输入区只负责呈现与排序。
    // 生成中提交消息 → 入队；本轮正常结束 → 自动按顺序发送；停止/失败/中断 → 暂停，等用户确认后再发。
    const refreshQueue = (sess) => { if (sess && S.cur === sess && comp) comp.refreshQueue?.(); };

    function enqueueMessage(payload) {
        const sess = S.cur;
        if (!sess || S.deleted.has(sess.id)) return false;
        if (!Array.isArray(sess.queue)) sess.queue = [];
        sess.queue.push({
            id: 'q-' + Date.now().toString(36) + '-' + Math.random().toString(36).slice(2, 7),
            text: payload.text || '',
            files: (payload.files || []).slice(),
            mediaOptions: payload.mediaOptions || null,
            promptOriginal: payload.promptOriginal,
            mode: payload.mode || 'chat',
            // 发送时可能已经切换了输入区状态，因此把本轮模型与覆盖参数一起固化。
            model: comp.selectedModel(),
            extras: comp.requestExtras(),
            createdAt: Date.now(),
        });
        refreshQueue(sess);
        return true;
    }

    function queueTake(id) {
        const sess = S.cur;
        if (!sess || !Array.isArray(sess.queue)) return null;
        const index = sess.queue.findIndex((item) => item.id === id);
        if (index < 0) return null;
        const [item] = sess.queue.splice(index, 1);
        refreshQueue(sess);
        return item;
    }
    function queueRemove(id) {
        if (!queueTake(id)) return;
        Desk.ui.toast('已取消这条待发送消息', 'info', 2200);
    }
    function queueMove(id, delta) {
        const sess = S.cur, queue = sess && Array.isArray(sess.queue) ? sess.queue : null;
        if (!queue) return;
        const from = queue.findIndex((item) => item.id === id);
        const to = from + delta;
        if (from < 0 || to < 0 || to >= queue.length) return;
        const [item] = queue.splice(from, 1);
        queue.splice(to, 0, item);
        refreshQueue(sess);
    }
    function queueReorder(id, targetId, after) {
        const sess = S.cur, queue = sess && Array.isArray(sess.queue) ? sess.queue : null;
        if (!queue) return;
        const from = queue.findIndex((item) => item.id === id);
        if (from < 0) return;
        const [item] = queue.splice(from, 1);
        let to = queue.findIndex((entry) => entry.id === targetId);
        if (to < 0) { queue.splice(from, 0, item); return; }
        if (after) to += 1;
        queue.splice(to, 0, item);
        refreshQueue(sess);
    }
    function queueSendNow(id) {
        const sess = S.cur;
        if (!sess) return;
        if (sess.run) { Desk.ui.toast('当前回复尚未结束，结束后会按队列顺序发送', 'info', 2600); return; }
        const item = queueTake(id);
        if (item) sendQueued(sess, item);
    }
    function queueSendNext() {
        const sess = S.cur;
        if (!sess) return;
        if (sess.run) { Desk.ui.toast('当前回复尚未结束，请稍候', 'info', 2200); return; }
        if (!drainQueue(sess)) Desk.ui.toast('没有待发送的消息', 'info', 1800);
    }
    function markQueuePaused(sess) {
        if (!sess || !Array.isArray(sess.queue) || !sess.queue.length) return;
        sess.queuePaused = true;
        refreshQueue(sess);
    }
    function drainQueue(sess) {
        // 自动续发只发生在「某个回合刚结束」时；发送锁只覆盖提交窗口、回合被受理后即释放，
        // 因此这里不检查 queueSending，否则会挡住连续多条队列消息的链式续发。
        if (!sess || sess.run || sess.retryPreparing || sess.deleting || S.deleted.has(sess.id)) return false;
        if (!Array.isArray(sess.queue) || !sess.queue.length) return false;
        const item = sess.queue.shift();
        sess.queuePaused = false;
        refreshQueue(sess);
        sendQueued(sess, item);
        return true;
    }
    async function sendQueued(sess, item) {
        const queue = sess && Array.isArray(sess.queue) ? sess.queue : null;
        if (!sess || !queue || sess.run || sess.queueSending || sess.retryPreparing || sess.deleting || S.deleted.has(sess.id)) {
            // 调用方已经把它从队列里取出，条件不满足时一律放回队首，绝不丢消息。
            if (queue) queue.unshift(item);
            refreshQueue(sess);
            return false;
        }
        const index = queue.indexOf(item);
        if (index >= 0) queue.splice(index, 1);
        // 发送锁只覆盖「提交到本轮真正开始」的窗口；一轮被受理后立即释放，回合结束时才能链式续发。
        const release = () => { sess.queueSending = false; };
        sess.queueSending = true;
        refreshQueue(sess);
        let ok = false;
        try { ok = await sendTurn(sess, item, { model: item.model, extras: item.extras, onAccepted: release, fromQueue: true }); }
        catch (_) { ok = false; }
        finally { release(); }
        if (!ok) {
            // 只有「还没进入对话」的失败才会走到这里；放回队首避免用户消息丢失。
            queue.unshift(item);
            sess.queuePaused = true;
            refreshQueue(sess);
            Desk.ui.toast('待发送消息未能发出，已保留在队列顶部', 'warning', 4000);
        }
        return ok;
    }

    /** 输入区提交：空闲时直接发送；生成中由输入区暂存到队列（见 chat-composer.submit）。 */
    async function onSend(payload) {
        const sess = S.cur;
        if (!sess) { comp.restore(payload.text, payload.files); return; }
        if (sess.run || sess.retryPreparing || sess.deleting || sess.queueSending || S.deleted.has(sess.id)) {
            // 极端竞态（点下发送后才进入生成）也不能丢消息，直接落到队列。
            if (enqueueMessage(payload)) Desk.ui.toast('已暂存，当前回复结束后按顺序自动发送', 'info', 2600);
            else comp.restore(payload.text, payload.files);
            return;
        }
        await sendTurn(sess, payload, { model: comp.selectedModel(), extras: comp.requestExtras() });
    }

    async function sendTurn(sess, payload, { model, extras, onAccepted, fromQueue }) {
        const { text, files, promptOriginal, mediaOptions } = payload;
        // 队列消息失败由 sendQueued 放回队列；回填输入区只用于用户直接发送的失败场景，避免重复。
        const restore = () => { if (S.cur === sess && !fromQueue) comp.restore(text, files); };
        if (!sess || sess.run || sess.retryPreparing || sess.deleting || S.deleted.has(sess.id)) return false;
        const disabledReason = inputDisabledReason(sess);
        if (disabledReason) { restore(); Desk.ui.toast(disabledReason, 'warning'); return false; }
        if (model && (model.type === 'image' || model.type === 'video')) {
            if (!mediaOptions) { restore(); Desk.ui.toast('请先切换到对应的图片或视频模式', 'warning'); return false; }
            const videos = files.filter((f) => String(f.type || '').startsWith('video/'));
            const images = files.filter((f) => String(f.type || '').startsWith('image/'));
            const videoAllowed = model.type === 'video' && ['edit', 'reference'].includes(model.videoInputMode);
            let error = '';
            if (videos.length && !videoAllowed) error = '所选视频模型不支持视频附件';
            else if (videos.length > 1) error = '每次只能上传一个视频附件';
            else if (videos.some((f) => f.type !== 'video/mp4')) error = '视频附件仅支持 MP4 格式';
            else if (!text || images.length + videos.length !== files.length) error = '请输入提示词，附件仅支持图片或受支持的 MP4 视频';
            if (error || isChannelSession(sess)) {
                restore();
                Desk.ui.toast(isChannelSession(sess) ? '渠道会话不支持图片或视频生成' : error, 'warning');
                return false;
            }
            let boundParameters = null;
            if (model.mediaAdapter && mediaOptions.adapterParams) {
                const values = { ...mediaOptions.adapterParams };
                const options = { ...values };
                boundParameters = { options, imageRole: mediaOptions.imageRole };
                if (model.type === 'image') {
                    boundParameters.mode = images.length ? 'edit' : 'image';
                    for (const key of ['size', 'count', 'negativePrompt']) {
                        if (values[key] !== undefined) boundParameters[key] = values[key];
                        delete options[key];
                    }
                }
            }
            return await startMediaTask(sess, model.type, { sessionId: sess.id, prompt: text, model: model.name,
                ...(boundParameters || (model.type === 'image' ? { mode: mediaOptions.operation, size: mediaOptions.size, count: mediaOptions.count,
                    negativePrompt: mediaOptions.negativePrompt, ...(mediaOptions.mask ? { mask: mediaOptions.mask.data } : {}) }
                    : { resolution: mediaOptions.resolution, ...(mediaOptions.duration ? { duration: Number(mediaOptions.duration) } : {}) })),
                ...(images.length ? { referenceImages: images.map((f) => f.data) } : {}),
                ...(boundParameters && model.type === 'image' && mediaOptions.mask ? { mask: mediaOptions.mask.data } : {}),
                ...(videos.length ? { referenceVideoData: videos[0].data } : {}),
                ...(promptOriginal !== undefined && model.type === 'image' ? { prompt: promptOriginal, finalPrompt: text, promptOptimized: true } : {}) }, files, onAccepted, fromQueue);
        }
        return doSend(sess, { text, files, uploaded: null, promptOriginal, extras }, onAccepted, fromQueue);
    }

    function editAndResend(sess) {
        if (!sess.lastUser) return;
        comp.restore(sess.lastUser.text, []);
        comp.focus();
    }

    async function retryLast(sess) {
        if (sess.run || sess.retryPreparing) { Desk.ui.toast('当前回复尚未结束', 'warning'); return; }
        sess.retryPreparing = true;
        try {
            const history = await Desk.api.get('/api/sessions/' + encodeURIComponent(sess.id));
            const last = history[history.length - 1];
            if (!last || !last.messageId) throw new Error('没有可重试的消息，请刷新会话');
            if (sess.run) return;
            const asst = asstMessage(true);
            asst._sess = sess; asst.createdAt = Date.now();
            const previous = [...sess.el.querySelectorAll('.chat-msg[data-role="assistant"]')].pop();
            if (previous) previous.replaceWith(asst.el); else append(sess, asst.el);
            const run = { ctrl: new AbortController(), stopping: false, startedAt: Date.now(), asst };
            sess.run = run;
            // 本轮已真正开始，后续由 sess.run 阻止重复重试；提前释放准备态，
            // 否则 runStream 收尾时会被 retryPreparing 挡住队列续发。
            sess.retryPreparing = false;
            sess.turnVersion++;
            resetTurnActivity(sess);
            emitBusy(); renderActivity();
            await runStream(sess, run, asst, '/api/chat/retry', Object.assign({ sessionId: sess.id, messageId: last.messageId }, comp.requestExtras()), { retryable: true });
            // 成功和失败都以持久化记录为准，失败时恢复服务端保留的原回复。
            if (!sess.run && !run.transportUnknown && !S.deleted.has(sess.id)) { sess.loaded = false; await loadHistory(sess); }
        } catch (error) { Desk.ui.toast(error.message || '重试本轮失败', 'error'); }
        finally { sess.retryPreparing = false; }
    }

    // 首轮对话后触发的工作空间文件预读：后台建索引（worker 线程 + 节流），不阻塞发送。
    // 仅当需要「首次全量建索引」时才提示用户（可能带来轻微性能影响）。
    function ensureWorkspaceIndex(sess) {
        const root = sess && String(sess.workspacePath || '').trim();
        if (!root || !window.glaDOS || !window.glaDOS.workspaceEnsure) return;
        window.glaDOS.workspaceEnsure(root).then((res) => {
            if (res && res.building) {
                Desk.ui.toast('正在后台预读工作空间文件，期间可能有轻微性能影响', 'info', 4000);
            }
        }).catch(() => { /* 索引失败不影响对话 */ });
    }

    async function doSend(sess, { text, files, uploaded, promptOriginal, extras }, onAccepted, fromQueue) {
        const restore = () => { if (S.cur === sess && !fromQueue) comp.restore(text, files); };
        if (!backendUp()) {
            Desk.ui.toast('后端服务未运行，暂时无法发送，请先重启后端', 'error', 5000);
            if (files.length || text) restore();
            return false;
        }
        // 渠道会话必须带真实外部目标，沿用 Web 控制台的发送协议。
        let channelRouting = {};
        if (isChannelSession(sess)) {
            if (sess.checkingChannel) {
                restore();
                Desk.ui.toast('正在检查渠道状态，请稍候发送', 'info');
                return false;
            }
            sess.checkingChannel = true;
            try {
                const channels = await Desk.api.get('/api/channels');
                const channel = Array.isArray(channels) && channels.find((entry) => entry.name === channelName(sess));
                if (!channel || channel.enabled !== true) throw new Error('当前渠道未启用，只能查看历史对话');
                const target = String(sess.server.chatId || '').trim();
                if (!target) throw new Error('当前渠道会话缺少外部目标，无法发送');
                channelRouting = { outboundChannel: channelName(sess), outboundChatId: target };
            } catch (err) {
                Desk.ui.toast(err.message || '无法读取渠道状态，请重试', 'warning', 5000);
                if (files.length || text) restore();
                return false;
            } finally {
                sess.checkingChannel = false;
            }
        }
        sess.queuePaused = false;
        hideEmpty(sess);
        const previews = files.length
            ? files.map((f) => ({ name: f.name, src: f.data, type: f.type, image: f.type.startsWith('image/'), video: f.type.startsWith('video/') }))
            : (uploaded || []).map((u) => ({ name: u.name, path: u.path, image: IMAGE_EXT.test(u.path || u.name || '') }));
        const userEl = userMessage(text, previews, Date.now(), null, sess, promptOriginal);
        append(sess, userEl);
        const asst = asstMessage(true);
        asst.createdAt = Date.now();
        asst._sess = sess;
        append(sess, asst.el);
        sess.pinnedBottom = true; stick(sess);

        const ctrl = new AbortController();
        const run = { ctrl, stopping: false, startedAt: Date.now(), asst };
        sess.run = run;
        sess.turnVersion++;
        sess.loaded = true;
        sess.localUpdatedAt = Date.now();
        resetTurnActivity(sess);
        sess.lastUser = { text, attachments: uploaded || [] };
        if (!sess.title && !(sess.server && sess.server.firstMessage) && text) sess.title = clip(text, 24);
        emitBusy(); renderActivity();
        if (onAccepted) onAccepted();

        let attachments = uploaded || [];
        if (files.length) {
            try { attachments = await uploadFiles(files); sess.lastUser.attachments = attachments; }
            catch (err) {
                userEl.remove(); asst.el.remove(); sess.run = null;
                if (!sess.el.querySelector('.chat-msg')) { sess.hasMessages = false; renderEmpty(sess); }
                restore();
                Desk.ui.toast('附件上传失败，消息未发送：' + err.message, 'error', 5000);
                emitBusy(); renderActivity();
                return false;
            }
        }
        // 首条消息先固化会话及其工作空间；后续对话只使用已保存的会话配置。
        if (sess.draft) {
            try { await ensureServerSession(sess); }
            catch (err) {
                userEl.remove(); asst.el.remove(); sess.run = null;
                sess.draft = true;
                if (!sess.el.querySelector('.chat-msg')) { sess.hasMessages = false; renderEmpty(sess); }
                restore();
                Desk.ui.toast('创建会话失败：' + (err.message || '无法保存工作空间'), 'error', 5000);
                emitBusy(); renderActivity();
                return false;
            }
        }
        const body = Object.assign({
            message: text, sessionId: sess.id,
            ...(promptOriginal !== undefined ? { promptOriginal, promptOptimized: true } : {}),
            images: attachments.length ? attachments.map((a) => a.path) : undefined,
            attachments: attachments.length ? attachments : undefined,
        }, extras || {}, channelRouting);
        sess.draft = false;
        if (S.cur === sess) rememberSession(sess);
        // 首轮对话开始后，后台预读该工作空间文件并建立索引（不阻塞发送）。仅在「首次建索引」时提示。
        ensureWorkspaceIndex(sess);
        await runStream(sess, run, asst, '/api/chat/stream', body, { retryable: true });
        return true;
    }

    async function continueGeneration(sess, ctx, info, card, statusEl, contBtn, restartBtn) {
        if (sess.run) { Desk.ui.toast('当前会话正在生成，请先停止或等待完成', 'warning'); return; }
        let { messageId, contentHash } = info;
        contBtn.disabled = true; restartBtn.disabled = true;
        statusEl.textContent = '正在恢复…';
        try {
            if (!messageId || !contentHash) {
                const msgs = await Desk.api.get('/api/sessions/' + encodeURIComponent(sess.id));
                for (let i = (msgs || []).length - 1; i >= 0; i--) {
                    const m = msgs[i];
                    if (m.role === 'assistant' && m.messageId && (m.streamStatus === 'partial_interrupted' || m.streamStatus === 'tool_ambiguous')) {
                        messageId = messageId || m.messageId; contentHash = contentHash || m.streamContentHash || ''; break;
                    }
                }
            }
        } catch (_) { /* 走下面的缺失提示 */ }
        if (!messageId) {
            statusEl.textContent = '这条部分回复缺少标识，无法继续，请使用「重新开始」。';
            restartBtn.disabled = false; return;
        }
        card.remove(); ctx.interruptedEl = null;
        const ctrl = new AbortController();
        const run = { ctrl, stopping: false, startedAt: Date.now(), asst: ctx };
        sess.run = run;
        sess.turnVersion++;
        sess.loaded = true;
        sess.localUpdatedAt = Date.now();
        resetTurnActivity(sess);
        ctx.seg = null; ctx.foot && ctx.foot.remove(); ctx.foot = null;
        emitBusy(); renderActivity();
        const ex = comp.requestExtras();
        const body = { sessionId: sess.id, partialMessageId: messageId, partialContentHash: contentHash || undefined, modelSelection: ex.modelSelection, securitySelection: ex.securitySelection, desktopRouting: ex.desktopRouting };
        if (ex.thinkingEnabled !== undefined) { body.thinkingEnabled = ex.thinkingEnabled; body.thinkingLevel = ex.thinkingLevel; }
        await runStream(sess, run, ctx, '/api/chat/continue', body, { retryable: false });
    }

    async function errorMessageOf(res) {
        try { const j = await res.json(); return j.error || j.message || `请求失败（HTTP ${res.status}）`; } catch (_) { return `请求失败（HTTP ${res.status}）`; }
    }

    async function runStream(sess, run, ctx, path, body, { retryable }) {
        let done = false, failed = '', gotAny = false, interrupted = false, interruption = null, accepted = false, serverError = false, transportUnknown = false;
        let receivedContent = '';
        const recoverNotice = () => {
            if (ctx.resetThinking) {
                if (ctx.think) ctx.think.det.remove();
                ctx.think = null; ctx.resetThinking = false;
            }
            if (ctx.retryEl && ctx.retryEl.dataset.state === 'reconnecting') {
                ctx.retryEl.textContent = `连接已恢复（第 ${ctx.retryAttempt} 次重连成功）`;
                ctx.retryEl.dataset.state = 'recovered';
            }
        };
        const act = () => sess.act;
        let renderPending = 0;
        const touchActivity = () => {
            updateChip(ctx, sess);
            if (S.cur === sess) renderActivity();
            if (!renderPending) { renderPending = 1; setTimeout(() => { renderPending = 0; }, 60); }
        };
        const handle = (ev) => {
            switch (ev.type) {
                case 'CONTENT': {
                    recoverNotice();
                    const seg = ctx.seg || newSeg(ctx);
                    if (seg.buf.length + (ev.content || '').length > MAX_STREAM_CHARS) throw new Error('回复超过客户端安全上限，已停止接收');
                    seg.buf += ev.content || '';
                    receivedContent += ev.content || '';
                    if (!seg.timer) seg.timer = setTimeout(() => { renderSeg(seg, true); stick(sess); }, 80);
                    break;
                }
                case 'THINKING': {
                    recoverNotice(); const t = ensureThink(ctx); t.pre.appendChild(document.createTextNode(ev.content || '')); stick(sess); break; }
                case 'MODEL_INFO': ctx.modelName = displayModelInfo(ev) || ctx.modelName; updateLiveMeta(ctx); break;
                case 'MODEL_ROUTE': {
                    interrupted = false; interruption = null; clearInterruptedCard(ctx);
                    ctx.modelName = ev.toModel || ctx.modelName;
                    ctx.requestPromptTokens = 0; ctx.modelContextWindow = 0; ctx.cachedTokens = null; ctx.cachePromptTokens = 0;
                    // 换模型后上一轮的构成作废：工具列表、窗口、摘要都可能不同，不能沿用。
                    ctx.contextSegments = []; ctx.contextSegmentsSource = '';
                    updateLiveMeta(ctx);
                    clearTyping(ctx);
                    if (!ctx.routeEl) {
                        ctx.routeEl = h('div.chat-route-note.small', { role: 'status' });
                        ctx.body.prepend(ctx.routeEl);
                    }
                    const reason = ev.reason ? `（${ev.reason}）` : '';
                    const recovery = ev.recoveryMode === 'RETRY_TOOL_CONTEXT'
                        || ev.recoveryMode === 'CONTINUE_TEXT_WITH_TOOL_REPLAY'
                        ? '；工具结果未知，必要时会重新调用工具' : '';
                    const lossy = ev.lossy ? '；本次为尽力接续，可能有少量重复' : '';
                    const from = ev.fromModel ? `模型「${ev.fromModel}」` : '当前模型';
                    ctx.routeEl.textContent = `${from}不可用，已切换到备选模型：${ev.toModel || '自动选择'}${reason}${recovery}${lossy}`;
                    break;
                }
                case 'REASONING_INFO':
                    if (['degraded', 'cannot_disable', 'unsupported'].includes(ev.status)) ctx.reasoningNote = ev.status === 'unsupported' ? '模型不支持思考' : (ev.status === 'cannot_disable' ? '该模型无法关闭思考' : `思考降级为 ${ev.effectiveLevel || '默认'}`);
                    break;
                case 'TOOL_START': case 'TOOL_END':
                case 'SUBAGENT_START': case 'SUBAGENT_CONTENT': case 'SUBAGENT_END':
                    if (ev.type === 'TOOL_START') { flushSeg(ctx, false); ctx.seg = null; if (questionPoller) questionPoller.refresh(); }
                    ensureChip(ctx, sess);
                    if (P.activity.applyEvent(act(), ev)) touchActivity();
                    break;
                case 'TOKEN_USAGE': applyTokenUsage(ctx, ev); updateLiveMeta(ctx); break;
                // 请求刚发出、还没拿到 usage：先展示本地估算，流式过程中也能展开构成。
                case 'CONTEXT_ESTIMATE': applyContextEstimate(ctx, ev); updateLiveMeta(ctx); break;
                case 'IMAGE':
                    setMediaMeta(ctx, 'image', ev.model, ev.cost);
                    if (ev.imageReference) { clearTyping(ctx); renderGeneratedMedia(ctx.body, ev.imageReference, 'image', ctx._sess?.id); }
                    break;
                case 'VIDEO':
                    setMediaMeta(ctx, 'video', ev.model, ev.cost);
                    if (ev.videoReference) { clearTyping(ctx); renderGeneratedMedia(ctx.body, ev.videoReference, 'video', ctx._sess?.id); }
                    break;
                case 'STREAM_RETRY': {
                    clearTyping(ctx);
                    ctx.retryAttempt = ev.attempt || 1; ctx.retryMax = ev.maxRetries || 5;
                    ctx.retryReason = ev.failureKind || ev.reason || '上游连接中断';
                    ctx.resetThinking = ev.resetThinking === true;
                    if (!ctx.retryEl) { ctx.retryEl = h('div.chat-retry-note.small.muted', { role: 'status' }); ctx.body.appendChild(ctx.retryEl); }
                    ctx.retryEl.textContent = `正在重连 ${ctx.retryAttempt}/${ctx.retryMax} · 上游连接中断，正在重新连接…`;
                    ctx.retryEl.dataset.state = 'reconnecting';
                    break;
                }
                case 'STREAM_INTERRUPTED':
                    interrupted = true; flushSeg(ctx, false);
                    interruption = { continuable: ev.continuable, toolAmbiguous: ev.toolAmbiguous, reason: ev.reason, messageId: ev.messageId, contentHash: ev.contentHash };
                    break;
                case 'COMPACTION': {
                    // 同步压缩是本轮采样前的等待阶段：STARTED 与终态之间不会有正文，
                    // 必须给出明确状态，否则用户会以为模型卡住。
                    if (ev.stage === 'MID_TURN') {
                        // 轮内压缩发生在工具循环之间，正文分段可能已开始：只更新独立状态行，
                        // 不清 typing、不复用 PreTurn 的 note，避免打断正在输出的内容。
                        if (!ctx.midTurnEl) {
                            ctx.midTurnEl = h('div.chat-compact-note.small.mid-turn', { role: 'status' });
                            ctx.body.appendChild(ctx.midTurnEl);
                        }
                        ctx.midTurnEl.dataset.phase = ev.phase || 'STARTED';
                        ctx.midTurnEl.textContent = ev.label || '正在压缩上下文…';
                        break;
                    }
                    clearTyping(ctx);
                    if (!ctx.compactEl) {
                        ctx.compactEl = h('div.chat-compact-note.small', { role: 'status' });
                        ctx.body.appendChild(ctx.compactEl);
                    }
                    const phase = ev.phase || 'STARTED';
                    ctx.compactEl.dataset.phase = phase;
                    ctx.compactEl.textContent = ev.label || '正在压缩上下文…';
                    clearTimeout(ctx.compactSlowTimer);
                    ctx.compactSlowTimer = null;
                    if (phase === 'STARTED') {
                        ctx.compactSlowTimer = setTimeout(() => {
                            if (ctx.compactEl && ctx.compactEl.dataset.phase === 'STARTED') {
                                ctx.compactEl.textContent = '仍在压缩上下文，请稍候…（长会话首次压缩通常需要几十秒）';
                            }
                        }, 8000);
                    }
                    break;
                }
                default: break;
            }

            gotAny = true;
        };

        try {
            const res = await Desk.api.fetch(path, { method: 'POST', body, signal: run.ctrl.signal });
            if (!res.ok) throw Object.assign(new Error(await errorMessageOf(res)), { http: res.status });
            accepted = true;
            for await (const e of Desk.api.sse(res)) {
                const data = e.data;
                if (data === '[DONE]') { done = true; break; }
                if (data.startsWith('[ERROR]')) {
                    serverError = true;
                    failed = data.slice(7).trim() || '服务器内部错误';
                    clearInterruptedCard(ctx);
                    break;
                }
                const ev = e.json();
                if (!ev) {
                    const seg = ctx.seg || newSeg(ctx); seg.buf += data; if (!seg.timer) seg.timer = setTimeout(() => renderSeg(seg, true), 80);
                    receivedContent += data;
                    gotAny = true; continue;
                }
                handle(ev);
            }
        } catch (err) {
            if (err && err.name === 'AbortError') failed = '';
            else {
                failed = err.network ? '无法连接后端服务，请检查后端是否在运行后重试' : (err.message || '请求失败');
                clearInterruptedCard(ctx);
            }
        }

        if (!done && !interrupted && accepted && !serverError && !run.ctrl.signal.aborted) {
            const restored = await recoverTransport(sess, run, ctx, receivedContent);
            if (restored) return;
            transportUnknown = !run.ctrl.signal.aborted;
            run.transportUnknown = transportUnknown;
        }
        // ----- 收尾 -----
        flushSeg(ctx, false);
        clearTyping(ctx);
        clearTimeout(ctx.compactSlowTimer);
        ctx.compactSlowTimer = null;
        if (ctx.compactEl && ctx.compactEl.dataset.phase === 'STARTED') {
            ctx.compactEl.dataset.phase = 'SKIPPED';
            ctx.compactEl.textContent = '压缩状态未确认，本轮已结束';
        }
        if (ctx.retryEl && ctx.retryEl.dataset.state === 'reconnecting' && (!done || failed || interrupted)) {
            ctx.retryEl.dataset.state = 'failed';
            ctx.retryEl.textContent = `已自动重连 ${ctx.retryAttempt}/${ctx.retryMax} 次，仍无法连接`;
            ctx.retryEl.appendChild(h('details', {}, h('summary', {}, '查看详情'),
                h('div.small', {}, `最后失败：${failed || ctx.retryReason || '响应提前结束'}。每次上游重试都是新的请求，可能重复计费。`)));
        }
        const stopped = run.stopping || (!done && !failed && !interrupted && run.ctrl.signal.aborted);
        if (interrupted && interruption && !failed && !serverError && !stopped) interruptedCard(sess, ctx, interruption);
        // 把仍在运行的工具标成未知结果，避免右栏永远转圈
        act().tools.forEach((t) => { if (t.status === 'running') t.status = stopped ? 'fail' : 'unknown'; });
        act().files.forEach((f) => { if (f.status === 'running') f.status = 'fail'; });
        updateChip(ctx, sess);
        const text = ctx.segs.map((s) => s.buf).join('\n\n');
        // 同一轮可能先收到 STREAM_INTERRUPTED，再收到带具体原因的 [ERROR]；最终只保留详细错误条幅。
        if (failed) clearInterruptedCard(ctx);
        const dropped = !done && !failed && !stopped && !interrupted && gotAny;
        if (failed || dropped) {
            const msg = failed || '响应被中断（连接提前关闭，回答可能不完整）';
            ctx.errEl = h('div.chat-err', { role: 'alert' }, h('span', { html: Desk.icon('alert') }), h('span.chat-err-text', msg),
                retryable && !transportUnknown && !act().tools.length ? h('button.btn.btn-sm', { type: 'button', dataset: { act: 'retry' }, onclick: () => retryLast(sess) }, '重试本轮') : null);
            if (transportUnknown) ctx.errEl.appendChild(h('button.btn.btn-sm', { type: 'button', onclick: async () => {
                try {
                    const status = await Desk.api.get('/api/chat/status?sessionId=' + encodeURIComponent(sess.id));
                    if (status.running) { Desk.ui.toast('后台仍在执行，请稍后恢复', 'info'); return; }
                    if (!status.state) throw new Error('暂时无法确认本轮状态');
                    sess.loaded = false; await loadHistory(sess);
                } catch (error) { Desk.ui.toast('恢复会话失败：' + (error.message || '无法连接后台服务'), 'error', 5000); }
            } }, '恢复会话'));
            ctx.errEl.appendChild(h('button.btn.btn-sm', { type: 'button', onclick: () => editAndResend(sess) }, '编辑后重发'));
            ctx.body.appendChild(ctx.errEl);
        }
        if (ctx.seg === null && !ctx.segs.length && !ctx.chip && !failed && !dropped && !ctx.think && !stopped && !interrupted && !transportUnknown) {
            const seg = newSeg(ctx); seg.buf = '（模型没有返回内容）'; renderSeg(seg, false);
        }
        buildFooter(ctx, { stopped, onRetry: retryable && !transportUnknown && !interrupted && !act().tools.length ? () => retryLast(sess) : null, duration: Date.now() - run.startedAt });
        sess.run = null;
        sess.localUpdatedAt = Date.now();
        sess.pinnedBottom = sess.pinnedBottom; stick(sess);
        if (S.cur !== sess && (done || stopped)) sess.unread = true;
        if (S.cur === sess) { panel.refreshWorkspace(); renderActivity(); }
        emitBusy();
        loadSessions();
        refreshSubagents(sess);
        if (poller) poller.refresh();
        if (done && Desk.state.focused === false) {
            Desk.notify('busyIdle', 'GLaDOS 已完成回复', clip(text, 80) || '回复已完成', 'glados://session/' + encodeURIComponent(sess.id));
        }
        // 本轮正常结束才自动续发队列；停止/失败/中断留给用户确认，避免连续失败或误发。
        if (done) drainQueue(sess);
        else markQueuePaused(sess);
    }

    async function recoverTransport(sess, run, ctx, receivedContent) {
        const notice = h('div.chat-retry-note.small.muted', { role: 'status' });
        ctx.body.appendChild(notice);
        let failures = 0, turnId = '';
        while (!run.ctrl.signal.aborted && sess.run === run && !S.deleted.has(sess.id)) {
            try {
                const status = await Desk.api.json('/api/chat/status?sessionId=' + encodeURIComponent(sess.id), { signal: run.ctrl.signal });
                if (run.ctrl.signal.aborted || sess.run !== run || S.deleted.has(sess.id)) break;
                if (status.startedAt && status.startedAt < run.startedAt - 2000) throw new Error('等待本轮状态');
                if (status.turnId && turnId && status.turnId !== turnId) break;
                if (status.turnId) turnId = status.turnId;
                if (!status.running && !status.state) throw new Error('暂时无法确认本轮状态');
                failures = 0;
                if (status.running && typeof status.streamingContent === 'string'
                    && status.streamingContent.startsWith(receivedContent)
                    && status.streamingContent.length <= MAX_STREAM_CHARS) {
                    const added = status.streamingContent.slice(receivedContent.length);
                    if (added) {
                        const seg = ctx.seg || newSeg(ctx);
                        seg.buf += added;
                        receivedContent = status.streamingContent;
                        flushSeg(ctx, true);
                        ctx.body.appendChild(notice);
                        stick(sess);
                    }
                }
                notice.textContent = status.running
                    ? `连接中断，后台仍在执行，正在同步进度${status.streamingProgress ? '：' + status.streamingProgress : '…'}`
                    : '本轮已结束，正在恢复会话…';
                if (!status.running) {
                    sess.run = null;
                    sess.loaded = false;
                    await loadHistory(sess);
                    emitBusy(); renderActivity();
                    drainQueue(sess);
                    return true;
                }
            } catch (error) {
                if (run.ctrl.signal.aborted) break;
                failures++;
                notice.textContent = `正在重连 ${failures}/5 · 正在查询后台执行状态…`;
                if (failures >= 5) break;
            }
            await new Promise((resolve) => {
                const finish = () => { clearTimeout(timer); run.ctrl.signal.removeEventListener('abort', finish); resolve(); };
                const timer = setTimeout(finish, 1500);
                run.ctrl.signal.addEventListener('abort', finish, { once: true });
            });
        }
        notice.replaceChildren(h('span', '无法确认后台执行状态。请检查后台服务；恢复连接后可尝试恢复会话。'),
            h('div.chat-recovery-actions',
                window.glaDOS && Desk.backend ? h('button.btn.btn-sm', { type: 'button', onclick: () => Desk.backend.open() }, '管理后台服务') : null,
                h('button.btn.btn-sm', { type: 'button', onclick: async (event) => {
                    const button = event.currentTarget;
                    button.disabled = true;
                    try {
                        const status = await Desk.api.get('/api/chat/status?sessionId=' + encodeURIComponent(sess.id));
                        if (status.running) { Desk.ui.toast('后台仍在执行，请稍后恢复会话。', 'info'); return; }
                        if (!status.state) throw new Error('暂时无法确认本轮状态');
                        sess.loaded = false;
                        await loadHistory(sess);
                    } catch (error) {
                        Desk.ui.toast('恢复会话失败：' + (error.message || '无法连接后台服务'), 'error', 5000);
                    } finally { button.disabled = false; }
                } }, '恢复会话')));
        return false;
    }

    async function stopSession(sess) {
        const run = sess && sess.run;
        if (!run || run.stopping) return;
        run.stopping = true;
        if (run.media) {
            if (!run.taskId) { run.stopping = false; Desk.ui.toast('任务正在提交，请稍候再停止', 'warning'); return; }
            try { await Desk.api.post(`/api/${run.kind}/tasks/${encodeURIComponent(run.taskId)}/cancel`, {}); if (run.refreshMedia) await run.refreshMedia(); }
            catch (err) { Desk.ui.toast('取消失败：' + err.message, 'error'); }
            run.stopping = false;
            return;
        }
        try { await Desk.api.post('/api/chat/abort', { sessionId: sess.id }); }
        catch (err) { Desk.ui.toast('停止请求未送达服务端：' + err.message + '；已在本地中断', 'warning', 4000); }
        run.ctrl.abort();
    }

    async function refreshSubagents(sess) {
        if (!sess.act.subagents.length) return;
        try {
            const tasks = await Desk.api.get('/api/subagents');
            if (P.activity.mergeSubagentSnapshot(sess.act, tasks) && S.cur === sess) renderActivity();
        } catch (_) { /* 非关键 */ }
    }

    // ================= 审批 =================
    /** 顶部提示条：当前会话之外还有待审批操作时显示。切会话后需要重算，故独立成函数。 */
    function renderApprovalBanner() {
        const banner = S.el.banner;
        if (!banner) return;
        const other = S.approvals.filter((a) => !S.cur || a.sessionKey !== S.cur.id);
        banner.textContent = '';
        banner.hidden = !other.length;
        if (other.length) {
            const target = other[0];
            banner.appendChild(h('span', { html: Desk.icon('shield') }));
            banner.appendChild(h('span', `另有 ${other.length} 项审批待处理（在其他会话）`));
            banner.appendChild(h('button.btn.btn-sm', { type: 'button', onclick: () => { if (S.byId.has(target.sessionKey)) openSession(target.sessionKey); else Desk.nav('settings', { tab: 'security', focus: 'pending' }); } }, '查看'));
        }
    }

    function onApprovals(list, auditing, fresh, verifications = []) {
        const all = [...list, ...verifications.map((item) => ({ ...item, verification: true }))];
        S.approvals = all;
        // 通知：窗口未聚焦时的新审批
        if (fresh && fresh.length && Desk.state.focused === false) {
            fresh.forEach((a) => Desk.notify('approval', '需要你的审批', clip(P.approvals.summaryOf(a) + (a.command ? '：' + a.command : ''), 100), 'glados://approval/' + encodeURIComponent(a.id)));
        }
        const bySess = new Map();
        const orphans = [];
        all.forEach((a) => {
            const key = a.sessionKey || '';
            if (S.byId.has(key)) { if (!bySess.has(key)) bySess.set(key, []); bySess.get(key).push(a); } else orphans.push(a);
        });
        S.byId.forEach((sess) => {
            const items = bySess.get(sess.id) || [];
            const keyOf = (item) => (item.verification ? 'verification:' : '') + item.id;
            const ids = new Set(items.map(keyOf));
            sess.cards.forEach((card, id) => { if (!ids.has(id)) { card.remove(); sess.cards.delete(id); } });
            items.forEach((a) => {
                const key = keyOf(a);
                if (sess.cards.has(key)) return;
                const card = a.verification ? P.approvals.buildVerificationCard(a, () => poller.refresh()) : P.approvals.buildCard(a, () => poller.refresh());
                sess.cards.set(key, card);
                sess.slot.appendChild(card);
                stick(sess);
            });
            const aud = auditing.filter((x) => x.sessionKey === sess.id);
            let note = sess.slot.querySelector('.chat-ap-auditing');
            if (aud.length && !note) { note = h('div.chat-ap-auditing.small.muted', h('span.spinner'), '安全审计 AI 正在审核操作…'); sess.slot.appendChild(note); stick(sess); }
            else if (!aud.length && note) note.remove();
            sess.auditing = aud.length;
        });
        if (comp) comp.setAuditing(S.cur ? S.cur.auditing : 0);
        renderApprovalBanner();
        renderSessions();
        if (poller) poller.setFast(S.lastBusy || all.length > 0);
        Desk.bus.emit('approvals:pending', all.length);
    }

    function onMediaConfirmations(list, fresh) {
        const all = Array.isArray(list) ? list : [];
        S.mediaConfirmations = all;
        if (fresh && fresh.length && Desk.state.focused === false) {
            fresh.forEach((item) => {
                const title = String(item.kind || '').toUpperCase() === 'VIDEO' ? '生视频费用确认' : '生图费用确认';
                Desk.notify('media-confirmation', title, `${item.cost || '费用未知'}：${clip(item.prompt, 90)}`, 'glados://session/' + encodeURIComponent(item.sessionKey || ''));
            });
        }
        const bySess = new Map();
        all.forEach((item) => { const key = item.sessionKey || ''; if (!bySess.has(key)) bySess.set(key, []); bySess.get(key).push(item); });
        S.byId.forEach((sess) => {
            const items = bySess.get(sess.id) || [];
            const ids = new Set(items.map((item) => item.id));
            sess.mediaCards.forEach((card, id) => { if (!ids.has(id)) { card.remove(); sess.mediaCards.delete(id); } });
            items.forEach((item) => {
                if (sess.mediaCards.has(item.id)) return;
                const card = P.mediaConfirmations.buildCard(item, () => mediaConfirmationPoller.refresh());
                sess.mediaCards.set(item.id, card);
                sess.slot.appendChild(card);
                stick(sess);
            });
        });
        renderSessions();
        if (mediaConfirmationPoller) mediaConfirmationPoller.refresh();
    }

    async function focusApproval(id) {
        await poller.refresh();
        const a = poller.list().find((x) => x.id === id);
        if (!a) { Desk.ui.toast('该审批已处理或不存在，可在设置 → 安全审计中查看记录', 'info', 4500); return; }
        if (S.byId.has(a.sessionKey)) await openSession(a.sessionKey, { focus: false });
        else { Desk.ui.toast('该审批所在会话不在对话列表中', 'info'); return; }
        const card = S.cur && S.cur.cards.get(id);
        if (card) {
            card.scrollIntoView({ block: 'center', behavior: 'smooth' });
            card.classList.add('chat-ap-flash');
            setTimeout(() => card.classList.remove('chat-ap-flash'), 2600);
        }
    }

    // ================= 头部 / 活动面板 =================
    function renderHead() {
        const head = S.el.headTitle;
        if (!head || !S.cur) return;
        head.textContent = '';
        head.appendChild(h('span.chat-head-title.ellipsis', sessTitle(S.cur)));
        const workspace = S.cur.workspacePath || (S.cur.draft ? desktopDefaultWorkspace() : '');
        const workspaceLabel = workspace ? workspaceName(workspace) : '默认工作空间';
        const workspaceAttrs = {
            title: workspace || '使用默认工作空间',
            type: 'button',
            onclick: () => chooseWorkspace(S.cur),
        };
        const workspaceIcon = h('span', { html: Desk.icon(workspace ? 'folder' : 'home') });
        if (canChooseWorkspace(S.cur)) {
            head.appendChild(h('button.chat-head-workspace', workspaceAttrs, workspaceIcon, workspaceLabel));
        } else {
            head.appendChild(h('span.chat-head-workspace', { title: workspace || '使用默认工作空间' }, workspaceIcon, workspaceLabel));
        }
        const tags = sessionTags(S.cur);
        if (tags) head.appendChild(tags);
        if (S.cur.run) head.appendChild(h('span.badge.orange', '生成中'));
        const n = S.cur.act.tools.length + S.cur.act.files.length;
        S.el.actCount.textContent = n ? String(n) : '';
        S.el.actCount.hidden = !n;
        renderMessageActions();
    }

    function renderMessageActions() {
        const box = S.el.msgActions;
        if (!box || !S.cur) return;
        const sess = S.cur;
        const count = selectedRows(sess).length;
        const busy = sess.exporting || sess.selectionLoading;
        box.replaceChildren();
        S.el.exportBar.replaceChildren();
        S.el.exportBar.hidden = !sess.selectMode;
        comp.el.hidden = sess.selectMode;
        sess.el.querySelectorAll('.chat-msg-select').forEach((checkbox) => { checkbox.disabled = busy; });
        if (sess.selectMode) {
            const all = selectableRows(sess);
            box.append(
                h('span.chat-selection-count.small', { role: 'status' }, sess.selectionLoading ? '正在读取消息…' : `已选 ${count} 条`),
                h('button.btn.btn-ghost.btn-sm', { type: 'button', disabled: busy || !all.length, onclick: () => {
                    all.forEach((el) => messageIdsForElement(el).forEach((id) => sess.selectedMessages.add(id)));
                    updateMessageControls(sess);
                } }, '全选'),
                h('button.btn.btn-ghost.btn-sm', { type: 'button', disabled: busy || !count, onclick: () => {
                    sess.selectedMessages.clear(); updateMessageControls(sess);
                } }, '清空选择'));
            const deleting = sess.selectAction === 'delete';
            if (!deleting) {
                const formats = h('fieldset.chat-export-formats', h('legend', '导出格式'));
                [['png', 'PNG 长图'], ['pdf', 'PDF'], ['markdown', 'Markdown (.md)']].forEach(([value, label]) => {
                    const radio = h('input', { type: 'radio', name: 'chat-export-format', value, checked: sess.exportFormat === value, disabled: busy });
                    radio.addEventListener('change', () => { sess.exportFormat = value; });
                    formats.appendChild(h('label', radio, label));
                });
                S.el.exportBar.appendChild(formats);
            }
            S.el.exportBar.appendChild(h('div.chat-export-actions',
                h('button.btn', { type: 'button', disabled: busy, onclick: () => stopMessageSelection(sess) }, '取消'),
                h('span.spacer'),
                h('button.btn', { type: 'button', class: deleting ? 'btn-danger' : 'btn-primary', disabled: busy || !count,
                    onclick: () => deleting ? deleteSelectedMessages(sess) : exportSelectedMessages(sess) },
                sess.exporting ? '正在导出…' : deleting ? `删除选中的 ${count} 条` : `导出选中的 ${count} 条`)));
            return;
        }
        const outlineButton = h('button.btn.btn-ghost.btn-icon.btn-sm', { type: 'button', title: '对话大纲', 'aria-label': '对话大纲', disabled: !sess.el.querySelector('.chat-msg.user[data-turn-id]'), onclick: () => setOutlineOpen(!S.outlineOpen), html: Desk.icon('list') });
        S.el.outlineToggle = outlineButton;
        box.append(
            outlineButton,
            h('button.btn.btn-ghost.btn-icon.btn-sm', { type: 'button', title: '更多对话操作', 'aria-label': '更多对话操作', onclick: (e) => openChatActions(sess, e.currentTarget), html: Desk.icon('more') }),
            h('button.btn.btn-ghost.btn-sm', { type: 'button', title: '选择消息后导出', disabled: !!sess.run, onclick: () => startMessageSelection(sess, 'export') }, h('span', { html: Desk.icon('download') }), '导出'),
            h('button.btn.btn-ghost.btn-sm', { type: 'button', title: isChannelSession(sess) ? '渠道会话的历史消息由对应渠道管理' : '选择消息后删除', disabled: !!sess.run || isChannelSession(sess), onclick: () => startMessageSelection(sess, 'delete') }, h('span', { html: Desk.icon('trash') }), '删除'));
    }

    function openChatActions(sess, anchor) {
        Desk.ui.menu(anchor, [
            { label: '压缩对话上下文', disabled: isChannelSession(sess) || sess.draft || !!sess.run || !!sess.compressing, onClick: () => compressSession(sess) },
            { label: '滚动到顶部', onClick: () => scrollSession(sess, 'top') },
            { label: '滚动到底部', onClick: () => scrollSession(sess, 'bottom') },
        ]);
    }

    function renderActivity() {
        if (!panel) return;
        // 目录更新不会改变 sessionKey，必须主动让同一 key 的缓存失效。
        panel.setWorkspaceContext(S.cur && !S.cur.draft ? S.cur.id : '', true);
        panel.render(S.cur ? S.cur.act : null, { busy: !!(S.cur && S.cur.run) });
        renderHead();
    }

    function openActivityFromChip() {
        setActOpen(true);
        const focus = () => { if (panel && typeof panel.focusLatest === 'function') panel.focusLatest(); };
        if (typeof requestAnimationFrame === 'function') requestAnimationFrame(focus);
        else setTimeout(focus, 0);
    }

    function setActOpen(open, persist = true) {
        S.actOpen = !!open;
        if (persist) { try { localStorage.setItem(LS_ACT_OPEN, S.actOpen ? '1' : '0'); } catch (_) { /* 无存储 */ } }
        applyLayout();
    }

    function applyLayout() {
        const root = S.root;
        if (!root) return;
        root.classList.toggle('narrow', S.narrow);
        root.classList.toggle('act-collapsed', !S.actOpen);
        S.el.actToggle.setAttribute('aria-pressed', S.actOpen ? 'true' : 'false');
        S.el.actToggle.title = S.actOpen ? '收起活动面板' : '展开活动面板';
    }

    // ================= 拖放 =================
    function bindDrop(root) {
        let depth = 0;
        const hasFiles = (e) => e.dataTransfer && Array.from(e.dataTransfer.types || []).includes('Files');
        const active = () => Desk.currentPage === 'chat';
        document.addEventListener('dragenter', (e) => { if (!active() || !hasFiles(e)) return; e.preventDefault(); if (inputDisabledReason(S.cur)) return; depth++; S.el.drop.hidden = false; });
        document.addEventListener('dragover', (e) => { if (!active() || !hasFiles(e)) return; e.preventDefault(); e.dataTransfer.dropEffect = inputDisabledReason(S.cur) ? 'none' : 'copy'; });
        document.addEventListener('dragleave', (e) => { if (!active() || !hasFiles(e)) return; depth = Math.max(0, depth - 1); if (!depth) S.el.drop.hidden = true; });
        document.addEventListener('drop', (e) => {
            if (!active() || !hasFiles(e)) return;
            const gladoss = Array.from(e.dataTransfer.files || []).find((file) => /\.gladoss$/i.test(file.name || ''));
            if (gladoss) {
                e.preventDefault();
                depth = 0;
                S.el.drop.hidden = true;
                return;
            }
            e.preventDefault(); depth = 0; S.el.drop.hidden = true;
            if (inputDisabledReason(S.cur)) return;
            comp.addFiles(e.dataTransfer.files);
            comp.focus();
        });
    }

    // ================= 深链接 / 路由参数 =================
    function handleParams(params, fromLink) {
        params = params || {};
        if (params.session && (fromLink || params.session !== S.handledSession)) { S.handledSession = params.session; openSession(params.session).catch(() => {}); }
        if (params.approval && (fromLink || params.approval !== S.handledApproval)) { S.handledApproval = params.approval; focusApproval(params.approval); }
        if (params.new && (fromLink || params.new !== S.handledNew)) { S.handledNew = params.new; newChat(); }
        if (!params.session) S.handledSession = '';
        if (!params.approval) S.handledApproval = '';
        if (!params.new) S.handledNew = '';
    }

    // ================= 构建与注册 =================
    function build(root) {
        root.classList.add('chat');
        loadCustomGroups();
        try {
            const saved = JSON.parse(localStorage.getItem(LS_GROUPS) || '[]');
            if (Array.isArray(saved)) S.collapsedGroups = new Set(saved.filter((id) => allSessionGroups().some((group) => group.id === id)));
        } catch (_) { /* 无存储或旧数据损坏时全部展开 */ }
        const search = h('input.input.chat-search', { type: 'search', placeholder: '搜索会话', 'aria-label': '搜索会话', oninput: (e) => { S.filter = e.target.value; renderSessions(); } });
        S.el.list = h('div.chat-list', { role: 'group', 'aria-label': '会话列表' });
        const newChatButton = h('button.btn.btn-primary.chat-new', { type: 'button', onclick: () => newChat(), html: Desk.icon('plus') + '<span>新对话</span>' });
        const groupButton = desktopShell() ? h('button.btn.btn-ghost.btn-sm.chat-new-group', {
            type: 'button', title: '新建对话分组', 'aria-label': '新建对话分组', onclick: createCustomGroup,
            html: Desk.icon('folder-plus') + '<span>新建分组</span>',
        }) : null;
        const side = h('aside.chat-side', { 'aria-label': '会话' },
            h('div.chat-side-head', newChatButton, groupButton, search),
            S.el.list);

        S.el.headTitle = h('div.chat-head-main');
        S.el.msgActions = h('div.chat-msg-actions');
        S.el.actCount = h('span.badge.chat-act-count', { hidden: true });
        S.el.actToggle = h('button.btn.btn-ghost.btn-sm.chat-act-toggle', { type: 'button', 'aria-pressed': 'true', onclick: () => setActOpen(!S.actOpen), html: Desk.icon('cpu') + '<span>活动</span>' });
        S.el.actToggle.appendChild(S.el.actCount);
        S.el.banner = h('div.chat-banner', { hidden: true, role: 'status' });
        S.el.questionDrawer = h('section.chat-question-drawer', { hidden: true, role: 'region', 'aria-label': 'AI 问询', 'aria-expanded': 'false' });
        S.el.msgsHost = h('div.chat-msgs-host', createWatermark());
        S.el.outlineItems = h('div.chat-turn-outline-items');
        S.el.outline = h('aside.chat-turn-outline', { hidden: true, 'aria-label': '对话轮次大纲' },
            h('div.chat-turn-outline-title', h('span', { html: Desk.icon('list') }), '对话轮次大纲'), S.el.outlineItems);
        S.el.scrollTop = h('button.chat-scroll-btn.chat-scroll-top', { type: 'button', hidden: true, title: '回到顶部', 'aria-label': '回到顶部', onclick: () => scrollSession(S.cur, 'top'), html: Desk.icon('chevron-up') });
        S.el.scrollBottom = h('button.chat-scroll-btn.chat-scroll-bottom', { type: 'button', hidden: true, title: '滚动到底部', 'aria-label': '滚动到底部', onclick: () => scrollSession(S.cur, 'bottom'), html: Desk.icon('chevron-down') });
        S.el.msgsHost.append(S.el.outline, S.el.scrollTop, S.el.scrollBottom);
        // 焦点移出浮层（Tab 到别处 / 点到不可聚焦区域）即收起；点击浮层内条目不算失焦。
        S.el.outline.addEventListener('focusout', (e) => {
            const next = e.relatedTarget;
            if (next && S.el.outline.contains(next)) return;
            setOutlineOpen(false);
        });
        bindOutlineDismiss();
        S.el.exportBar = h('div.chat-export-bar', { hidden: true, 'aria-label': '导出选项' });
        S.el.drop = h('div.chat-drop', { hidden: true }, h('div.chat-drop-box', h('span', { html: Desk.icon('upload') }), h('div', '松开以添加附件'), h('div.faint.small', '支持图片、PDF、Office 文档、txt、json，单个不超过 10MB')));

        comp = P.composer.create({
            getSession: () => S.cur,
            inputDisabledReason: () => inputDisabledReason(S.cur),
            ensureServerSession,
            onSessionsChanged: loadSessions,
            onSend,
            onEnqueue: enqueueMessage,
            onQueueSend: queueSendNow,
            onQueueSendNext: queueSendNext,
            onQueueTake: queueTake,
            onQueueRemove: queueRemove,
            onQueueMove: queueMove,
            onQueueReorder: queueReorder,
            onStop: () => stopSession(S.cur),
        });

        // @ 文件提及：按名字模糊匹配当前工作空间及子目录，索引在桌面主进程后台线程维护。
        if (P.mention && P.mention.attach) {
            mention = P.mention.attach({
                textarea: comp.textarea,
                getWorkspace: () => (S.cur && S.cur.workspacePath) || '',
            });
        }

        const main = h('section.chat-main', { 'aria-label': '对话' },
            h('div.chat-main-head', S.el.headTitle, S.el.msgActions, S.el.actToggle),
            S.el.banner, S.el.msgsHost, S.el.exportBar, S.el.questionDrawer, comp.el, S.el.drop);

        panel = P.activity.createPanel({ onToggle: () => setActOpen(false) });
        root.append(side, main, panel.el);

        try { const saved = localStorage.getItem(LS_ACT_OPEN); S.actOpen = saved === null ? true : saved === '1'; } catch (_) { S.actOpen = true; }
        const ro = new ResizeObserver(() => {
            const narrow = root.clientWidth > 0 && root.clientWidth < NARROW_PX;
            if (narrow !== S.narrow) {
                S.narrow = narrow;
                if (narrow) { S.actOpen = false; } else { try { S.actOpen = localStorage.getItem(LS_ACT_OPEN) !== '0'; } catch (_) { S.actOpen = true; } }
                applyLayout();
            }
        });
        ro.observe(root);
        bindDrop(root);
        applyLayout();
    }

    async function init(params) {
        poller = P.approvals.createPoller({ onChange: onApprovals });
        mediaConfirmationPoller = P.mediaConfirmations.createPoller({ onChange: onMediaConfirmations });
        poller.start();
        mediaConfirmationPoller.start();
        await Promise.all([loadSessions(), comp.loadMeta()]);
        // onShow / 用户操作可能已选定会话，异步初始化不能覆盖这一选择。
        if (!S.cur) {
            if (params && params.new) { S.handledNew = params.new; newChat(); }
            else {
                let last = ''; try { last = localStorage.getItem(LS_SESSION) || ''; } catch (_) { /* 无存储 */ }
                const saved = last && S.sessions.some((s) => s.key === last) ? last : '';
                const recent = latestSession();
                const want = (params && params.session) || saved || (recent && recent.id);
                if (want && !S.deleted.has(want)) await openSession(want, { focus: false });
                else newChat();
            }
        }
        if (params && params.approval) { S.handledApproval = params.approval; focusApproval(params.approval); }
        S.ready = true;
        questionPoller = P.questions.create({
            el: S.el.questionDrawer,
            getSession: () => S.cur && S.cur.id, isVisible: () => S.shown,
            shouldCollapse: () => (S.cur && S.cur.pinnedBottom === false) || !!comp.el.querySelector('.chat-input').value.trim()
                || S.approvals.length > 0 || !!(S.cur && S.cur.auditing),
            onChange: (list) => { S.questions = list; renderSessions(); },
            onNewQuestion: (item) => {
                const session = item.originSessionKey || item.sessionKey || '';
                const link = /^[A-Za-z0-9][A-Za-z0-9._:\-]{0,127}$/.test(session)
                    ? 'glados://session/' + encodeURIComponent(session) : 'glados://open/chat';
                Desk.notify('question', 'AI 等待你的回答', '有一项提问等待你的回答。', link);
            },
        });
        questionPoller.start();
    }

    Desk.registerPage('chat', {
        mount(root, ctx) {
            S.root = root;
            build(root);
            // 等会话列表加载后恢复上次选择，不提前创建草稿覆盖持久化的 id。
            const first = ctx && ctx.params ? ctx.params : {};
            init(first).catch((err) => console.error('[chat] init failed', err));
            Desk.bus.on('backend', (s) => { if (s && s.state === 'running') { loadSessions(); comp.loadMeta(); poller.refresh(); mediaConfirmationPoller.refresh(); if (questionPoller) { questionPoller.start(); questionPoller.refresh(); } } });
            Desk.bus.on('focus', (f) => {
                if (!f) setOutlineOpen(false);
                else { poller.refresh(); mediaConfirmationPoller.refresh(); if (questionPoller) questionPoller.refresh(); if (panel) panel.refreshWorkspace(); }
            });
            if (desktopShell() && window.glaDOS.onPetChanged) window.glaDOS.onPetChanged((state) => {
                const previousPetSessionId = S.petSessionId;
                S.petRevision++;
                if (typeof state?.preferences?.desiredEnabled === 'boolean') S.petEnabled = state.preferences.desiredEnabled;
                if (state?.binding) S.petSessionId = state.binding.sessionId || '';
                if (previousPetSessionId !== S.petSessionId) loadSessions();
                if (comp) comp.refreshInputState();
                const nextTaskState = state?.snapshot?.taskState || '';
                if (S.petTaskState === 'running' && nextTaskState !== 'running') {
                    const sess = S.byId.get(previousPetSessionId);
                    if (sess && sess.loaded && !sess.run && !sess.loading) loadHistory(sess);
                }
                S.petTaskState = nextTaskState;
            });
        },
        onShow(params) {
            S.shown = true;
            if (S.ready) { loadSessions(); comp.loadMeta(); poller.refresh(); mediaConfirmationPoller.refresh(); if (questionPoller) { questionPoller.refresh(); } }
            handleParams(params, false);
            refreshStream(S.cur);
            if (S.cur && !params.session && !params.approval) comp.focus();
        },
        onHide() { S.shown = false; setOutlineOpen(false); if (questionPoller) questionPoller.hide(); },
        onDeepLink(link) {
            if (!link) return;
            if (link.kind === 'session') handleParams({ session: link.param }, true);
            else if (link.kind === 'approval') handleParams({ approval: link.param }, true);
            else if (link.kind === 'command' && link.param === 'new-chat') handleParams({ new: String(Date.now()) }, true);
        },
    });

    Desk.chat = {
        isBusy: () => [...S.byId.values()].some((s) => s.run),
        openSession: (id) => openSession(id),
        newChat: (options) => newChat(options || {}),
        chooseWorkspace: () => chooseWorkspace(canChooseWorkspace(S.cur) ? S.cur : newChat()),
        currentSessionKey: () => S.cur && !S.cur.draft ? S.cur.id : '',
        currentWorkspaceName: () => {
            const raw = String(S.cur && S.cur.workspacePath || '').replace(/[\\/]+$/, '');
            return raw.split(/[\\/]/).filter(Boolean).pop() || '';
        },
        // 测试/调试用：与 window.glaDOS.pickFiles 相同的 {name,bytes} 输入路径
        _addFiles: (files) => comp && comp.addFiles(files),
    };
})();
