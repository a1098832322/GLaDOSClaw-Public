// 生图/生视频费用确认卡。独立于安全权限审批卡。
(function () {
    const Desk = window.Desk;
    const { h } = Desk.ui;
    const parts = Desk.chatParts = Desk.chatParts || {};
    const arr = (v) => Array.isArray(v) ? v : [];

    function buildCard(item, onResolved) {
        const buttons = [];
        const act = (label, decision, cls) => {
            const button = h('button.btn.btn-sm', { type: 'button', class: cls || '' }, label);
            button.addEventListener('click', async () => {
                buttons.forEach((entry) => { entry.disabled = true; });
                try {
                    await Desk.api.post('/api/media-confirmations/' + encodeURIComponent(item.id), { decision });
                    if (onResolved) onResolved(item.id, true);
                } catch (err) {
                    Desk.ui.toast(err.status === 404 ? '确认已处理，正在刷新' : '费用确认失败：' + err.message,
                        err.status === 404 ? 'warning' : 'error');
                    buttons.forEach((entry) => { entry.disabled = false; });
                    if (onResolved) onResolved(item.id, false);
                }
            });
            buttons.push(button);
            return button;
        };
        const isVideo = String(item.kind || '').toUpperCase() === 'VIDEO';
        const title = isVideo ? '生视频费用确认' : '生图费用确认';
        return h('article.chat-media-card', { dataset: { mediaConfirmationId: item.id }, role: 'group', 'aria-label': title },
            h('div.chat-media-head',
                h('span.chat-media-icon', { html: Desk.icon(isVideo ? 'video' : 'image') }),
                h('strong.chat-media-title', title),
                h('span.badge', isVideo ? '视频' : '图片'), h('span.spacer')),
            item.model ? h('div.chat-media-meta', h('span.faint', '模型'), h('span', item.model)) : null,
            item.summary ? h('div.chat-media-meta', h('span.faint', '效果'), h('span', item.summary)) : null,
            h('div.chat-media-prompt', h('span.faint', '提示词'), h('pre', item.prompt || '')),
            h('div.chat-media-cost', h('span.faint', '预估成本'), h('strong', item.cost || '费用未知')),
            h('div.chat-media-actions',
                act('允许一次', 'ONCE', 'btn-primary'),
                act('本轮会话中允许', 'SESSION', 'btn'),
                act('拒绝', 'DENIED', 'btn-danger')));
    }

    function createPoller({ onChange }) {
        let timer = 0, inflight = false, stopped = true, signature = '', list = [], seen = new Set(), primed = false;
        async function refresh() {
            if (inflight || stopped) return;
            inflight = true;
            try {
                const data = await Desk.api.get('/api/media-confirmations');
                list = arr(data && data.confirmations);
                const sig = list.map((item) => `${item.id}:${item.cost}:${item.prompt}`).join('|');
                const fresh = primed ? list.filter((item) => !seen.has(item.id)) : [];
                list.forEach((item) => seen.add(item.id));
                primed = true;
                if (sig !== signature || fresh.length) { signature = sig; onChange(list, fresh); }
            } catch (_) { /* 后端短暂不可达时保留当前卡片 */ }
            finally { inflight = false; }
        }
        function start() { if (!stopped) return; stopped = false; refresh(); timer = setInterval(refresh, 1500); }
        function stop() { stopped = true; clearInterval(timer); }
        return { start, stop, refresh, list: () => list };
    }
    parts.mediaConfirmations = { buildCard, createPoller };
})();
