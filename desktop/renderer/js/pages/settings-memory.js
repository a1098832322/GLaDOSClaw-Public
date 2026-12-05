// 设置 → 记忆与成长（需求 §7.6.1：大幅简化）
//
// 用户只能做三件事：开/关总开关、勾选删除某条、一键清空。
// 这里不出现任何配置项，也不展示记忆索引 / 主题 / 梦境 / 复盘 / 进化等内部概念。
//
// 后端映射：
//   总开关   GET /api/memory → schedule.enabled；POST /api/memory/dreaming/enabled {enabled}
//            （对应 config.json 的 dreaming.enabled，全局设置，仅可写角色可改，403 时友好提示）
//   记住的   GET /api/memory/library?type=long_term|short_term（按 actor 隔离）
//   删除     POST /api/memory/entries/{id}/remove（后端实现为移入归档，不再参与召回）
//   清空     对当前可见的每条记忆逐条 remove（后端没有批量清空接口，且这样天然遵守 actor 隔离）
//   学习记录 GET /api/memory/reflections（只读）+ 长期记忆里由后台整理产生的条目
(function () {
    const Desk = window.Desk;
    const { h, fmt } = Desk.ui;

    const CATEGORY_RULES = [
        ['偏好', /偏好|prefer|style|风格|喜欢|timezone|时区/i],
        ['项目', /项目|project|repo|代码|code|java|python|框架|stack/i],
        ['习惯', /习惯|habit|workflow|常用|tool|工具|经常/i],
    ];

    function categoryOf(entry) {
        const tags = (entry.tags || []).filter((t) => !/^session_key:/.test(t));
        // 标签优先（后端写入时的归类），其次才看内容里的关键词
        for (const [name, re] of CATEGORY_RULES) if (re.test(tags.join(' '))) return name;
        for (const [name, re] of CATEGORY_RULES) if (re.test(entry.content || '')) return name;
        if (entry.source === 'user_explicit') return '偏好';
        return '其他';
    }

    function friendly(err, what) {
        if (err && err.status === 403) return `当前账号没有权限${what}，请联系管理员。`;
        if (err && err.status === 401) return '登录已失效，请重新登录。';
        if (err && err.network) return '无法连接后端服务，请稍后重试。';
        return (err && err.message) || '操作失败，请稍后重试。';
    }

    function clip(text, n) {
        const s = String(text || '').replace(/\s+/g, ' ').trim();
        return s.length > n ? s.slice(0, n) + '…' : s;
    }

    function render(container) {
        const state = { alive: true, enabled: null, entries: [], learning: [], selected: new Set(), loaded: false, error: '', busy: false, automation: null, automationBusy: false };

        const toggleInput = h('input', { type: 'checkbox', id: 'memToggle', role: 'switch', 'aria-label': '自动记忆与持续学习' });
        const toggleText = h('span.small.muted', { id: 'memToggleText' }, '');
        toggleInput.disabled = true;
        toggleInput.addEventListener('change', () => setEnabled(toggleInput.checked));

        const listBox = h('div.mem-list');
        const automationTier = h('select.select',
            h('option', { value: 'conservative' }, '保守（默认）'),
            h('option', { value: 'balanced' }, '均衡'),
            h('option', { value: 'eager' }, '积极'));
        const automationThresholds = h('div.mem-automation-stats.small.muted');
        const automationHint = h('div.small.muted');
        const automationEvaluate = h('button.btn.btn-sm', { type: 'button', onclick: evaluateAutomation }, '立即评估');
        automationTier.addEventListener('change', () => setAutomationTier(automationTier.value));
        const learnBox = h('div.mem-learn');
        const countText = h('span.small.muted', { id: 'memCount' });
        const deleteBtn = h('button.btn.btn-sm.btn-danger', { type: 'button', id: 'memDelete', disabled: true, onclick: deleteSelected },
            h('span', { html: Desk.icon('trash') }), '删除选中');
        const selectAll = h('input.check', { type: 'checkbox', id: 'memSelectAll', 'aria-label': '全选' });
        selectAll.addEventListener('change', () => {
            state.selected = selectAll.checked ? new Set(state.entries.map((e) => e.id)) : new Set();
            renderList();
        });
        const clearBtn = h('button.btn.btn-danger', { type: 'button', id: 'memClear', onclick: clearAll }, '清空全部记忆');

        container.append(
            Desk.setk.title('记忆与成长', '记忆开关、自动应用和学习记录；开关修改后立即保存，删除操作需要单独确认。', 'mixed'),
            h('div.set-group.mem-top',
                h('div.set-row',
                    h('div.set-row-main', h('div.set-row-title', 'AI 自动记忆你的偏好，并在后台持续学习'),
                        h('div.set-row-desc', '记忆只保存在你自己的空间里；关闭后，AI 不再新增记忆和学习。')),
                    toggleText,
                    h('label.switch', toggleInput, h('span.track')))),
            h('section.mem-section.mem-automation',
                h('div.mem-head', h('h3', 'Dreams 自动应用'), h('span.spacer'), automationEvaluate),
                h('div.set-row',
                    h('div.set-row-main', h('div.set-row-title', '自动应用档位'), h('div.set-row-desc', '只会将达到服务端安全阈值的候选记忆应用到长期记忆。')),
                    h('div.set-row-control', automationTier)),
                automationThresholds, automationHint),
            h('section.mem-section',
                h('div.mem-head', h('h3', '它记住了什么'), countText, h('span.spacer'), selectAll, deleteBtn),
                listBox),
            h('section.mem-section',
                h('div.mem-head', h('h3', '最近的学习')),
                learnBox),
            h('div.mem-foot', clearBtn, h('span.small.faint', '清空后无法在这里恢复，请谨慎操作。')));

        function renderToggle() {
            toggleInput.disabled = state.enabled === null;
            toggleInput.checked = state.enabled !== false;
            toggleText.textContent = state.enabled === null ? '' : (state.enabled ? '已开启' : '已关闭');
        }

        function renderAutomation() {
            const a = state.automation;
            automationEvaluate.disabled = state.automationBusy || !a;
            if (!a) {
                automationThresholds.textContent = '自动应用状态暂不可用';
                return;
            }
            automationTier.value = a.tier || 'conservative';
            const values = a.thresholds || {};
            automationThresholds.textContent = `当前档位：${automationTier.options[automationTier.selectedIndex].text} · 最低评分 ${values.minScore ?? '—'} · 每次上限 ${values.maxPromotionsPerRun ?? '—'} 条 · 每日上限 ${values.maxPromotionsPerDay ?? '—'}`;
            if (a.summary) {
                automationHint.textContent = `最近评估：候选 ${a.summary.evaluated || 0} 条，满足自动应用 ${a.summary.wouldPromote || 0} 条，需确认 ${a.summary.needsConfirmation || 0} 条。评估不会直接写入长期记忆。`;
            }
        }

        async function setAutomationTier(tier) {
            if (state.automationBusy) return;
            state.automationBusy = true; renderAutomation();
            try {
                state.automation = await Desk.api.post('/api/memory/automation/tier', { tier });
                Desk.ui.toast('自动应用档位已保存', 'success');
            } catch (err) {
                Desk.ui.toast(friendly(err, '保存自动应用档位失败'), 'error');
            } finally { state.automationBusy = false; renderAutomation(); }
        }

        async function evaluateAutomation() {
            if (state.automationBusy) return;
            state.automationBusy = true; renderAutomation();
            try {
                state.automation = await Desk.api.post('/api/memory/automation/shadow/evaluate', {});
                renderAutomation();
                Desk.ui.toast('Dreams 评估完成；本次未写入长期记忆', 'success', 5000);
            } catch (err) {
                automationHint.textContent = friendly(err, 'Dreams 评估失败');
            } finally { state.automationBusy = false; renderAutomation(); }
        }

        function renderList() {
            listBox.innerHTML = '';
            const total = state.entries.length;
            countText.textContent = state.loaded && !state.error ? `${total} 条` : '';
            deleteBtn.disabled = state.busy || !state.selected.size;
            deleteBtn.lastChild.textContent = state.selected.size ? `删除选中（${state.selected.size}）` : '删除选中';
            clearBtn.disabled = state.busy || !total;
            selectAll.hidden = !total;
            selectAll.checked = total > 0 && state.selected.size === total;
            if (state.error) { listBox.appendChild(Desk.ui.errorBox(state.error)); return; }
            if (!state.loaded) { listBox.appendChild(Desk.ui.loading()); return; }
            if (!total) {
                listBox.appendChild(Desk.ui.empty({ icon: 'brain', title: '还没有记住任何内容', desc: '和 AI 多聊聊，它会逐渐记住你的偏好和习惯。' }));
                return;
            }
            const group = h('div.set-group');
            state.entries.forEach((e) => {
                const cb = h('input.check', { type: 'checkbox', 'aria-label': '选择这条记忆' });
                cb.checked = state.selected.has(e.id);
                cb.addEventListener('change', () => {
                    if (cb.checked) state.selected.add(e.id); else state.selected.delete(e.id);
                    renderList();
                });
                group.appendChild(h('label.set-row.mem-item', { dataset: { id: e.id } },
                    cb, h('span.badge.mem-cat', categoryOf(e)),
                    h('span.mem-text', clip(e.content, 160))));
            });
            listBox.appendChild(group);
        }

        function renderLearning() {
            learnBox.innerHTML = '';
            if (state.error) return;
            if (!state.loaded) return;
            if (!state.learning.length) {
                learnBox.appendChild(Desk.ui.empty({ icon: 'info', title: '暂时还没有新的学习', desc: 'AI 在后台学到新东西时，会在这里告诉你。' }));
                return;
            }
            const group = h('div.set-group');
            state.learning.forEach((l) => group.appendChild(h('div.set-row.mem-learn-row',
                h('span.mem-date.num', fmt.time(l.at).slice(0, 5)),
                h('span.mem-text', `学会了「${clip(l.text, 60)}」`))));
            learnBox.appendChild(group);
        }

        async function setEnabled(on) {
            const prev = state.enabled;
            toggleInput.disabled = true;
            try {
                await Desk.api.post('/api/memory/dreaming/enabled', { enabled: on });
                state.enabled = on;
                Desk.ui.toast(on ? '已开启自动记忆与学习' : '已关闭自动记忆与学习', 'success');
            } catch (err) {
                state.enabled = prev;
                Desk.ui.toast(err && err.status === 403 ? '这是全局设置，当前账号无权修改，请联系管理员。' : friendly(err, '修改该设置'), 'error');
            }
            renderToggle();
        }

        async function removeIds(ids) {
            let ok = 0;
            let denied = false;
            let failed = 0;
            for (const id of ids) {
                try {
                    await Desk.api.post('/api/memory/entries/' + encodeURIComponent(id) + '/remove', {});
                    ok++;
                } catch (err) {
                    if (err && err.status === 403) { denied = true; break; }
                    if (err && err.status === 404) ok++; // 已不存在，目的已达到
                    else failed++;
                }
            }
            return { ok, failed, denied };
        }

        async function deleteSelected() {
            const ids = [...state.selected];
            if (!ids.length || state.busy) return;
            state.busy = true; renderList();
            const r = await removeIds(ids);
            state.busy = false;
            report(r, '删除');
            await load();
        }

        async function clearAll() {
            if (!state.entries.length || state.busy) return;
            const ok = await Desk.ui.confirm({
                title: '清空全部记忆？',
                message: `将删除 AI 记住的全部 ${state.entries.length} 条内容。AI 会忘记你的偏好和习惯，需要重新积累。此操作不可撤销。`,
                confirmLabel: '清空全部', danger: true,
            });
            if (!ok) return;
            state.busy = true; renderList();
            const r = await removeIds(state.entries.map((e) => e.id));
            state.busy = false;
            report(r, '清空');
            await load();
        }

        function report(r, verb) {
            if (r.denied) Desk.ui.toast(`当前账号没有权限${verb}记忆，请联系管理员。`, 'error');
            else if (r.failed) Desk.ui.toast(`${verb}未全部完成：成功 ${r.ok} 条，失败 ${r.failed} 条，请稍后重试。`, 'error');
            else Desk.ui.toast(verb === '清空' ? '已清空全部记忆' : `已删除 ${r.ok} 条记忆`, 'success');
        }

        async function load() {
            try {
                const [mem, longTerm, shortTerm, refl, automation] = await Promise.all([
                    Desk.api.get('/api/memory'),
                    Desk.api.get('/api/memory/library?type=long_term'),
                    Desk.api.get('/api/memory/library?type=short_term'),
                    Desk.api.get('/api/memory/reflections').catch(() => ({ items: [] })),
                    Desk.api.get('/api/memory/automation').catch(() => null),
                ]);
                if (!state.alive) return;
                state.enabled = !(mem && mem.schedule && mem.schedule.enabled === false);
                state.automation = automation;
                const seen = new Set();
                state.entries = [...(longTerm.items || []), ...(shortTerm.items || [])].filter((e) => {
                    if (!e.id || seen.has(e.id) || e.rejected) return false;
                    seen.add(e.id);
                    return true;
                });
                state.selected = new Set([...state.selected].filter((id) => seen.has(id)));
                const learned = (longTerm.items || [])
                    .filter((e) => /evolution|dream|reflect|consolidat|agent/i.test(e.source || ''))
                    .map((e) => ({ at: e.createdAt, text: e.content }));
                const reflections = ((refl && refl.items) || [])
                    .filter((r) => r.status !== 'ignored')
                    .map((r) => ({ at: r.createdAt, text: r.content }));
                state.learning = [...reflections, ...learned]
                    .filter((l) => l.text)
                    .sort((a, b) => (Date.parse(b.at) || 0) - (Date.parse(a.at) || 0))
                    .slice(0, 8);
                state.error = '';
            } catch (err) {
                if (!state.alive) return;
                state.error = friendly(err, '查看记忆');
            }
            state.loaded = true;
            renderToggle(); renderList(); renderLearning(); renderAutomation();
        }

        renderToggle(); renderList(); renderLearning(); renderAutomation();
        load();
        return () => { state.alive = false; };
    }

    Desk.settings.register({ id: 'memory', title: '记忆与成长', icon: 'brain', order: 60, render });
})();
