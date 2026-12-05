// 设置 · Token 用量：GET /api/token-stats?startDate&endDate（yyyy-MM-dd，按服务器本地日期归档）。
(function () {
    const Desk = window.Desk;
    const { h, fmt } = Desk.ui;
    const K = Desk.setk;

    const RANGES = [{ value: '1', label: '今天' }, { value: '7', label: '近 7 天' }, { value: '30', label: '近 30 天' }];
    const pad = (n) => String(n).padStart(2, '0');
    const dkey = (d) => `${d.getFullYear()}-${pad(d.getMonth() + 1)}-${pad(d.getDate())}`;
    const tok = (n) => {
        if (n === null || n === undefined || !Number.isFinite(Number(n))) return '—';
        n = Number(n);
        if (n >= 1e6) return (n / 1e6).toFixed(2).replace(/\.?0+$/, '') + 'M';
        if (n >= 1e4) return (n / 1e3).toFixed(1).replace(/\.0$/, '') + 'K';
        return n.toLocaleString('zh-CN');
    };
    const num = (n) => (Number.isFinite(Number(n)) ? Number(n).toLocaleString('zh-CN') : '—');
    const money = (value) => value > 0 && value < 0.000001 ? '< ¥0.000001' : '¥' + value.toFixed(6).replace(/\.?0+$/, '');
    const cacheTip = '部分请求未返回缓存用量，当前数值仅包含已知部分。';
    const costCacheTip = '部分请求的缓存用量未知，费用按普通输入单价估算。';
    const costUsageTip = '部分请求的用量未知，当前费用仅根据已知用量估算。';
    const mediaTip = '部分生成记录未配置单价，当前费用仅包含可估算的部分。';
    const sourceLabel = (source) => ({
        conversation: '普通对话', channel: '渠道', subagent: '子代理', heartbeat: '主动检查', scheduled: '定时任务',
        skill: '技能调用', tool: '工具调用', media: '媒体生成', summary: '会话摘要', prompt_optimize: '提示词优化',
        memory: '记忆处理', reflection: '反思', vision: '视觉识别', workflow: '工作流',
        model_probe: '模型探测', security_audit: '安全审计', harness: '任务规划', evolution: '进化处理',
        multiagent: '多智能体', integration: '集成分析', system: '系统', unknown: '未分类'
    }[String(source || '').toLowerCase()] || String(source || '未分类'));
    const cost = (r) => {
        if (r.estimatedCost == null || !Number.isFinite(Number(r.estimatedCost))) return { value: r.costStatus === 'ambiguous' ? '价格冲突' : '无法估算' };
        return { value: money(Number(r.estimatedCost)), tip: r.costStatus === 'cache_incomplete' ? costCacheTip : r.costStatus === 'usage_incomplete' ? costUsageTip : '' };
    };
    function totalCost(models, media) {
        if (!Array.isArray(models)) return { value: '—', label: '预估总成本' };
        const known = models.filter((r) => r.estimatedCost != null && Number.isFinite(Number(r.estimatedCost)) && Number(r.estimatedCost) >= 0);
        media = Array.isArray(media) ? media : [];
        const missing = known.length < models.length || known.some((r) => r.costStatus === 'usage_incomplete')
            || media.some((r) => Number(r.unknownCostCalls) > 0);
        const cacheUnknown = known.some((r) => r.costStatus === 'cache_incomplete');
        const tip = [missing ? '部分费用无法估算，总成本仅包含可估算的部分。' : '', cacheUnknown ? costCacheTip : ''].filter(Boolean).join('');
        const knownMedia = media.filter((r) => Number(r.callCount) > Number(r.unknownCostCalls));
        if ((models.length || media.length) && !known.length && !knownMedia.length) return { value: '—', label: '预估总成本', tip: '无法估算总成本。' };
        const total = known.reduce((sum, row) => sum + Number(row.estimatedCost), 0)
            + media.reduce((sum, row) => sum + (Number(row.estimatedCost) || 0), 0);
        return { value: Number.isFinite(total) ? money(total) : '—', label: '预估总成本', tip };
    }

    function cacheTotal(d) {
        const routes = Array.isArray(d.cacheByRoute) ? d.cacheByRoute : null;
        const rows = routes || (Array.isArray(d.byModel) ? d.byModel : []);
        const field = routes ? 'cachedInputTokens' : 'cachedTokens';
        const unknownField = routes ? 'unknownCalls' : 'unknownCacheCalls';
        const known = rows.filter((r) => r[field] != null && Number.isFinite(Number(r[field]))
            && (routes || !(Number(r.callCount) > 0 && Number(r[unknownField]) >= Number(r.callCount))));
        if (!known.length) return { value: '—' };
        const unknown = known.length < rows.length || rows.some((r) => Number(r[unknownField]) > 0);
        return { value: tok(known.reduce((sum, r) => sum + Number(r[field]), 0)), tip: unknown ? cacheTip : '' };
    }

    function render(box) {
        const body = h('div.set-stack');
        let days = '7';
        let seq = 0;
        let activeTip = null;
        function hideTip() {
            if (activeTip) activeTip.remove();
            activeTip = null;
            window.removeEventListener('scroll', hideTip, true);
            window.removeEventListener('resize', hideTip);
        }
        function indicator(message) {
            if (!message) return null;
            const icon = h('span.token-info', { tabindex: '0', 'aria-label': message, 'aria-describedby': 'token-status-tip' }, 'i');
            const show = () => {
                hideTip();
                activeTip = h('div.token-status-tip', { id: 'token-status-tip', role: 'tooltip' }, message);
                document.body.appendChild(activeTip);
                const rect = icon.getBoundingClientRect();
                const width = activeTip.offsetWidth, height = activeTip.offsetHeight;
                activeTip.style.left = Math.max(8, Math.min(rect.left, window.innerWidth - width - 8)) + 'px';
                activeTip.style.top = Math.max(8, Math.min(rect.top - height - 6 >= 8 ? rect.top - height - 6 : rect.bottom + 6, window.innerHeight - height - 8)) + 'px';
                window.addEventListener('scroll', hideTip, true);
                window.addEventListener('resize', hideTip);
            };
            icon.addEventListener('mouseenter', show);
            icon.addEventListener('mouseleave', hideTip);
            icon.addEventListener('focus', show);
            icon.addEventListener('blur', hideTip);
            icon.addEventListener('keydown', (event) => { if (event.key === 'Escape') hideTip(); });
            return icon;
        }
        function valueWithTip(value, tip) {
            return h('span.token-value', h('span', value), indicator(tip));
        }
        const startDate = h('input.input.token-date', { type: 'date', 'aria-label': '开始日期' });
        const endDate = h('input.input.token-date', { type: 'date', 'aria-label': '结束日期' });
        const dateError = h('div.token-date-error.small', { role: 'alert', hidden: true });
        function setPresetRange() {
            const end = new Date();
            const start = new Date(end);
            start.setDate(end.getDate() - (Number(days) - 1));
            startDate.value = dkey(start);
            endDate.value = dkey(end);
        }
        function validateRange() {
            const message = !startDate.value || !endDate.value ? '请选择开始和结束日期。'
                : startDate.value > endDate.value ? '开始日期不能晚于结束日期。' : '';
            dateError.textContent = message;
            dateError.hidden = !message;
            startDate.setAttribute('aria-invalid', message ? 'true' : 'false');
            endDate.setAttribute('aria-invalid', message ? 'true' : 'false');
            return !message;
        }
        const seg = K.segmented(RANGES, days, (v) => { days = v; setPresetRange(); load(); }, { 'aria-label': '时间范围' });
        for (const input of [startDate, endDate]) input.addEventListener('change', () => {
            days = null;
            seg.setValue(null);
            if (validateRange()) load();
            else { seq++; hideTip(); }
        });
        setPresetRange();
        box.append(K.title('Token 用量', '统计模型 token 消耗及图片、视频生成费用。'),
            h('div.token-toolbar', seg, h('div.token-date-range', startDate, h('span.muted', '至'), endDate),
                h('span.spacer'), K.btn('刷新', () => { if (days) setPresetRange(); load(); }, 'btn-sm btn-ghost')),
            dateError, body);

        async function load() {
            if (!validateRange()) return;
            const my = ++seq;
            hideTip();
            body.innerHTML = '';
            body.appendChild(Desk.ui.loading());
            try {
                const d = await Desk.api.get(`/api/token-stats?startDate=${startDate.value}&endDate=${endDate.value}`);
                if (my !== seq) return;
                draw(d || {});
            } catch (err) {
                if (my !== seq) return;
                body.innerHTML = '';
                body.appendChild(Desk.ui.errorBox('加载失败：' + K.errMsg(err)));
            }
        }

        function stat(label, value, id, tip) {
            return h('div.set-stat', { dataset: { stat: id } }, h('div.set-stat-label.muted.small', label), h('div.set-stat-value.num', valueWithTip(value, tip)));
        }

        function draw(d) {
            body.innerHTML = '';
            const total = totalCost(d.byModel, d.media);
            const cached = cacheTotal(d);
            body.appendChild(h('div.token-stats',
                stat('总计 token', tok(d.totalTokens), 'total'), stat('输入', tok(d.totalPromptTokens), 'prompt'),
                stat('缓存命中（输入内）', cached.value, 'cached', cached.tip),
                stat('输出', tok(d.totalCompletionTokens), 'completion'), stat('调用次数', num(d.totalCalls), 'calls'),
                stat(total.label, total.value, 'estimated-cost', total.tip)));

            const byModel = (d.byModel || []).slice().sort((a, b) => b.totalTokens - a.totalTokens);
            const media = d.media || [];
            body.appendChild(K.groupTitle('按模型'));
            body.appendChild(h('div.muted.small', '按当前单价估算，缓存命中包含在输入中；缓存未知的输入按普通输入价计算。图片和视频按生成时单价估算，仅包含成功记录；均非实际账单。'));
            body.appendChild(byModel.length || media.length
                ? h('div.set-group', h('table.table', { dataset: { table: 'by-model' } },
                    h('thead', h('tr', h('th', '类型'), h('th', '提供商'), h('th', '模型'), h('th.set-num', '输入'), h('th.set-num', '缓存命中'), h('th.set-num', '输出'), h('th.set-num', '调用'), h('th.set-num', '预估成本'))),
                    h('tbody', ...byModel.map((r) => {
                        const estimate = cost(r);
                        return h('tr', h('td', '文本'), h('td', r.provider), h('td', r.model), h('td.set-num', tok(r.promptTokens)), h('td.set-num', valueWithTip(tok(r.cachedTokens), r.cachedTokens != null && (r.unknownCacheCalls || r.unknownUsageCalls) ? cacheTip : '')), h('td.set-num', tok(r.completionTokens)), h('td.set-num', num(r.callCount)), h('td.set-num', valueWithTip(estimate.value, estimate.tip)));
                    }), ...media.map((r) => {
                        const unavailable = r.estimatedCost == null || !Number.isFinite(Number(r.estimatedCost)) || Number(r.unknownCostCalls) >= Number(r.callCount);
                        return h('tr', h('td', r.type === 'video' ? '视频' : '图片'), h('td', r.provider), h('td', r.model), h('td.set-num', '—'), h('td.set-num', '—'), h('td.set-num', '—'), h('td.set-num', num(r.callCount)),
                            h('td.set-num', valueWithTip(unavailable ? '无法估算' : money(Number(r.estimatedCost)), !unavailable && Number(r.unknownCostCalls) > 0 ? mediaTip : '')));
                    }))))
                : h('div.set-group', h('div.set-row.muted.small', '所选时间范围内没有调用记录。')));

            const cacheRows = d.cacheByRoute || [];
            body.appendChild(K.groupTitle('缓存用量'));
            body.appendChild(h('div.muted.small', '命中率仅统计有明确缓存数据的输入；未知请求不计入命中或未命中。'));
            body.appendChild(cacheRows.length
                ? h('div.set-group', h('table.table', { dataset: { table: 'cache-by-route' } },
                    h('thead', h('tr', h('th', '提供商'), h('th', '模型'), h('th.set-num', '命中率'), h('th.set-num', '命中 Token'), h('th.set-num', '创建 Token'), h('th.set-num', '未知次数'))),
                    h('tbody', ...cacheRows.map((r) => h('tr', h('td', r.provider), h('td', r.model),
                        h('td.set-num', r.cacheHitRate == null ? '—' : (r.cacheHitRate * 100).toFixed(2) + '%'), h('td.set-num', tok(r.cachedInputTokens)),
                        h('td.set-num', tok(r.cacheCreationInputTokens)), h('td.set-num', num(r.unknownCalls)))))))
                : h('div.set-group', h('div.set-row.muted.small', '所选时间范围内没有缓存记录。')));

            const byDate = (d.byDate || []).slice().reverse();
            body.appendChild(K.groupTitle('按日期'));
            body.appendChild(byDate.length
                ? h('div.set-group', h('table.table', { dataset: { table: 'by-date' } },
                    h('thead', h('tr', h('th', '日期'), h('th.set-num', '输入'), h('th.set-num', '输出'), h('th.set-num', '调用'))),
                    h('tbody', ...byDate.map((r) => h('tr', h('td', r.date), h('td.set-num', tok(r.promptTokens)), h('td.set-num', tok(r.completionTokens)), h('td.set-num', num(r.callCount)))))))
                : h('div.set-group', h('div.set-row.muted.small', '所选时间范围内没有调用记录。')));

            const details = h('details.token-call-details',
                h('summary', '调用次数明细'),
                h('div.set-group.token-call-details-body', h('div.set-row.muted.small', '展开后读取逐次调用记录。')));
            details.addEventListener('toggle', async () => {
                if (!details.open || details.dataset.loaded || details.dataset.loading) return;
                details.dataset.loading = '1';
                const holder = details.querySelector('.token-call-details-body');
                holder.replaceChildren(Desk.ui.loading('正在读取调用明细…'));
                try {
                    const callsData = await Desk.api.get(`/api/token-stats?startDate=${startDate.value}&endDate=${endDate.value}&includeCalls=1`);
                    const calls = Array.isArray(callsData.callDetails) ? callsData.callDetails : [];
                    const callRows = calls.map((r) => h('tr',
                        h('td', fmt.dateTime(r.timestamp)),
                        h('td', r.type === 'video' ? '视频' : r.type === 'image' ? '图片' : '文本'),
                        h('td', sourceLabel(r.source)),
                        h('td', r.provider || '—'), h('td', r.model || '—'),
                        h('td.set-num', r.type === 'llm' ? tok(r.promptTokens) : '—'),
                        h('td.set-num', r.type === 'llm' ? tok(r.completionTokens) : '—'),
                        h('td.set-num', r.type === 'llm' ? tok(r.totalTokens) : '—'),
                        h('td.set-num', r.type === 'llm' && r.usageAvailable === false ? '未知' : r.type === 'llm' ? '已记录' : r.estimatedCost == null ? '无法估算' : money(Number(r.estimatedCost)))));
                    holder.replaceChildren(calls.length
                        ? h('table.table', { dataset: { table: 'call-details' } },
                            h('thead', h('tr', h('th', '时间'), h('th', '类型'), h('th', '来源'), h('th', '提供商'), h('th', '模型'),
                                h('th.set-num', '输入'), h('th.set-num', '输出'), h('th.set-num', '合计'), h('th', '状态'))),
                            h('tbody', ...callRows), callsData.callDetailsTruncated ? h('caption', '仅显示最近 5000 次调用') : null)
                        : h('div.set-row.muted.small', '所选时间范围内没有调用记录。'));
                    details.querySelector('summary').textContent = `调用次数明细（${num(calls.length)}${callsData.callDetailsTruncated ? '，仅显示最近 5000 次' : ''}）`;
                    details.dataset.loaded = '1';
                } catch (err) {
                    holder.replaceChildren(Desk.ui.errorBox('加载调用明细失败：' + K.errMsg(err)));
                } finally { delete details.dataset.loading; }
            });
            body.appendChild(details);
        }

        load();
        return () => { seq++; hideTip(); };
    }

    Desk.settings.register({ id: 'token', title: 'Token 用量', icon: 'list', order: 50, render });
})();
