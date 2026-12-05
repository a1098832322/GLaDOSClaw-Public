// 设置 · 关于 · 日志（DSK-09）：壳日志 / 后端日志统一入口，只读等宽视图 + 刷新 / 复制 / 在文件夹中显示。
(function () {
    const Desk = window.Desk;
    const { h, toast } = Desk.ui;
    const K = Desk.setk;
    const bridge = window.glaDOS;
    const ISO_LOG_TIMESTAMP = /^(\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}(?:\.\d{1,3})?(?:Z|[+-]\d{2}:\d{2}))(\s)/;

    function formatLogText(text, kind) {
        const source = String(text || '');
        if (kind !== 'shell') return source;
        return source.split('\n').map((line) => line.replace(ISO_LOG_TIMESTAMP, (_all, raw, separator) => {
            const date = new Date(raw);
            return Number.isNaN(date.getTime()) ? raw + separator : Desk.ui.fmt.dateTime(date) + separator;
        })).join('\n');
    }

    function logsBlock() {
        let kind = 'backend';
        const pre = h('pre.set-log', { dataset: { role: 'log-view' }, tabindex: '0', 'aria-label': '日志内容', 'aria-readonly': 'true' });
        const meta = h('div.small.muted.ellipsis', { dataset: { role: 'log-meta' } });
        let lastText = '';
        let seq = 0;

        async function refresh() {
            const my = ++seq;
            meta.textContent = '读取中…';
            try {
                const r = await bridge.readLog(kind);
                if (my !== seq) return;
                lastText = formatLogText(r.text, kind);
                pre.textContent = lastText || '（暂无日志内容）';
                pre.scrollTop = pre.scrollHeight;
                meta.textContent = (r.path || '') + (r.truncated ? ` · 仅显示末尾部分（文件共 ${Desk.ui.fmt.bytes(r.size)}）` : r.size ? ` · ${Desk.ui.fmt.bytes(r.size)}` : '');
                meta.title = r.path || '';
            } catch (e) { pre.textContent = '读取日志失败：' + K.errMsg(e); meta.textContent = ''; }
        }

        const seg = K.segmented([{ value: 'backend', label: '后端日志' }, { value: 'shell', label: '客户端日志' }], kind, (v) => { kind = v; refresh(); }, { 'aria-label': '日志类型', dataset: { role: 'log-kind' } });
        const node = h('div.set-stack',
            h('div.toolbar', seg, h('span.spacer'),
                K.btn('刷新', refresh, 'btn-sm', { dataset: { role: 'log-refresh' } }),
                K.btn('复制', async () => {
                    try { await Desk.clipboard.writeText(lastText); toast('日志已复制', 'success', 1800); }
                    catch (_) {
                        const r = document.createRange(); r.selectNodeContents(pre);
                        const s = getSelection(); s.removeAllRanges(); s.addRange(r);
                        toast(document.execCommand('copy') ? '日志已复制' : '复制失败，请手动选择文本', 'info', 2500);
                    }
                }, 'btn-sm', { dataset: { role: 'log-copy' } }),
                K.btn('在文件夹中显示', () => bridge.revealLog(kind), 'btn-sm', { dataset: { role: 'log-reveal' } })),
            pre, meta,
            h('p.muted.small', '日志只显示末尾约 64 KB；日志可能包含对话摘要之外的运行信息，反馈问题时按需分享。'));
        refresh();
        return { node, dispose: () => { seq++; } };
    }

    Desk.settingsAbout = Object.assign(Desk.settingsAbout || {}, { logsBlock, formatLogText });
})();
