// ask_user：输入框上方的可收起抽屉。题目导航只改本地草稿，确认后一次提交全部答案。
(function () {
    const Desk = window.Desk;
    const { h, toast } = Desk.ui;
    const parts = Desk.chatParts = Desk.chatParts || {};
    const API = '/api/agent/questions';
    const LS_COLLAPSED = 'desk.chat.questionsCollapsed';

    function create({ el, getSession, isVisible, shouldCollapse = () => false, onChange, onNewQuestion = () => {} }) {
        let pending = [], active = null, timer = 0, countdown = 0, busy = false, inflight = false, stopped = true, epoch = 0, signature = '';
        let deadline = null, error = null, progress = null, queueCount = null;
        const resolved = new Set(), notified = new Set(), drafts = new Map();
        const originOf = (item) => item.originSessionKey || item.sessionKey || '';
        const valid = (item) => item && item.id && Array.isArray(item.questions) && item.questions.length
            && (!item.expiresAt || Number(item.expiresAt) > Date.now()) && !resolved.has(item.id);
        const answerOf = (draft) => ({ selected: draft.selected.slice(), other: draft.useOther ? draft.other.trim() : '' });
        const answered = (draft) => draft.selected.length > 0 || (draft.useOther && !!draft.other.trim());
        const savedCollapse = () => { try { return localStorage.getItem(LS_COLLAPSED) === '1'; } catch (_) { return false; } };

        function hide() { el.hidden = true; }
        function publish() {
            const sig = pending.map((item) => item.id).join('|');
            if (sig !== signature) { signature = sig; onChange(pending.slice()); }
        }
        function remove(id) {
            resolved.add(id);
            while (resolved.size > 40) resolved.delete(resolved.values().next().value);
            drafts.delete(id);
            pending = pending.filter((item) => item.id !== id);
            if (active && active.item.id === id) { active = null; clearInterval(countdown); hide(); el.replaceChildren(); }
            publish();
        }
        function next(manual = false) {
            if (stopped || !isVisible()) { hide(); return; }
            if (active) {
                el.hidden = false;
                updateProgress();
                if (manual) collapse(false);
                return;
            }
            if (busy) return;
            const current = getSession();
            const available = pending.filter(valid);
            const item = available.find((entry) => originOf(entry) === current || entry.sessionKey === current) || available[0];
            if (!item) { hide(); return; }
            if (!drafts.has(item.id)) drafts.set(item.id, {
                index: Math.max(0, Math.min(Number.isInteger(item.currentIndex) ? item.currentIndex : 0, item.questions.length - 1)),
                answers: item.questions.map(() => ({ selected: [], other: '', useOther: false })),
            });
            active = { item, draft: drafts.get(item.id), collapsed: !manual && (savedCollapse() || shouldCollapse()) };
            render();
            countdown = setInterval(tick, 1000); tick();
        }
        function collapse(value) {
            if (!active || busy) return;
            active.collapsed = value;
            try { localStorage.setItem(LS_COLLAPSED, value ? '1' : '0'); } catch (_) { /* 无存储 */ }
            render();
            el.querySelector('.chat-question-toggle').focus({ preventScroll: true });
        }
        function tick() {
            if (!active || !deadline) return;
            if (!active.item.expiresAt) { deadline.textContent = ''; return; }
            const remaining = Math.ceil((Number(active.item.expiresAt) - Date.now()) / 1000);
            if (remaining <= 0) {
                remove(active.item.id); toast('问询已超时，请重新发起任务。', 'warning'); next();
            } else deadline.textContent = `剩余 ${Math.floor(remaining / 60)}:${String(remaining % 60).padStart(2, '0')}`;
        }
        function updateProgress() {
            if (active && progress) progress.textContent = `第 ${active.draft.index + 1} / ${active.item.questions.length} 题 · 已答 ${active.draft.answers.filter(answered).length} 题`;
            if (queueCount) { queueCount.hidden = pending.length < 2; queueCount.textContent = `另有 ${pending.length - 1} 项问询`; }
        }
        function changed() {
            if (error) error.hidden = true;
            updateProgress();
        }
        function move(offset) {
            if (!active || busy) return;
            active.draft.index = Math.max(0, Math.min(active.draft.index + offset, active.item.questions.length - 1));
            render();
            el.querySelector('.chat-question-title').focus({ preventScroll: true });
        }
        function render(message = '') {
            if (!active) return;
            const { item, draft: form, collapsed } = active;
            const index = form.index, question = item.questions[index], draft = form.answers[index];
            el.hidden = !isVisible();
            el.classList.toggle('is-collapsed', collapsed);
            el.setAttribute('aria-expanded', String(!collapsed));
            el.dataset.questionId = item.id;
            el.dataset.questionIndex = index;
            deadline = h('span.small.muted.chat-question-countdown', { role: 'timer' });
            progress = h('span.small.muted.chat-question-progress');
            queueCount = h('span.small.muted');
            updateProgress();
            const toggle = h('button.btn.btn-ghost.btn-sm.chat-question-toggle', {
                type: 'button', 'aria-expanded': String(!collapsed), 'aria-controls': 'chat-question-panel',
                onclick: () => collapse(!active.collapsed),
            }, collapsed ? '展开问题' : '收起');
            const header = h('div.chat-question-header',
                h('span.chat-question-icon', { html: Desk.icon('chat') }), h('strong', '需要你的回答'), progress, deadline,
                queueCount, toggle);
            error = h('div.error-box', { role: 'alert', hidden: !message }, message);
            const body = h('div.chat-question-body',
                h('div.chat-question-context.small.muted',
                    h('span', item.askedBy ? '提问者：' + item.askedBy : 'Agent 需要你作出选择', item.delegated ? ' · 来自委派任务' : ''),
                    originOf(item) ? h('button.btn.btn-ghost.btn-sm', { type: 'button', onclick: () => Desk.nav('chat', { session: originOf(item) }) }, '查看来源会话') : null),
                h('h3.chat-question-title', { tabindex: '-1' }, question.header || '请确认'),
                h('p.chat-question-prompt', question.question || '请选择下一步'),
                h('p.small.muted', question.multiSelect ? '可选择多项，也可以补充其他答案。' : '请选择一项，或填写其他答案。'));
            const options = h('fieldset.chat-question-options', { 'aria-label': question.question || '答案选项' });
            const inputs = [];
            (question.options || []).forEach((option) => {
                const input = h('input', { type: question.multiSelect ? 'checkbox' : 'radio', name: 'question-' + item.id, value: option.label, checked: draft.selected.includes(option.label) });
                inputs.push(input);
                input.addEventListener('change', () => {
                    draft.selected = inputs.filter((entry) => entry.checked).map((entry) => entry.value);
                    if (!question.multiSelect) { draft.useOther = false; otherToggle.checked = false; other.hidden = true; }
                    changed();
                });
                options.appendChild(h('label.chat-question-option', input,
                    h('span', h('strong', option.label), option.description ? h('span.small.muted', option.description) : null)));
            });
            const other = h('textarea.textarea', { rows: 2, maxlength: 10000, hidden: !draft.useOther, 'aria-label': '其他答案', placeholder: '填写你的选择或补充说明' });
            other.value = draft.other;
            other.addEventListener('input', () => { draft.other = other.value; changed(); });
            const otherToggle = h('input', { type: question.multiSelect ? 'checkbox' : 'radio', name: 'question-' + item.id, checked: draft.useOther });
            otherToggle.addEventListener('change', () => {
                draft.useOther = otherToggle.checked; other.hidden = !draft.useOther;
                if (!question.multiSelect && draft.useOther) { inputs.forEach((input) => { input.checked = false; }); draft.selected = []; }
                changed(); if (draft.useOther) other.focus();
            });
            options.append(h('label.chat-question-option', otherToggle, h('span', h('strong', '其他'), h('span.small.muted', '使用自己的答案'))), other);
            body.append(options, error);
            const footer = h('div.chat-question-footer',
                h('button.btn.btn-ghost.btn-sm.chat-question-cancel', { type: 'button', onclick: () => submit(true) }, '取消并停止'),
                h('span.small.muted.chat-question-help', '可来回修改，确认后统一提交'),
                h('div.chat-question-nav',
                    h('button.btn.btn-sm', { type: 'button', disabled: index === 0, onclick: () => move(-1) }, '上一题'),
                    h('button.btn.btn-sm', { type: 'button', disabled: index === item.questions.length - 1, onclick: () => move(1) }, '下一题'),
                    h('button.btn.btn-primary.btn-sm', { type: 'button', onclick: () => submit(false) }, '提交答案')));
            el.replaceChildren(header, h('div.chat-question-panel', { id: 'chat-question-panel', hidden: collapsed }, body, footer));
            if (busy) el.querySelectorAll('button,input,textarea').forEach((control) => { control.disabled = true; });
            tick();
        }
        async function submit(cancel) {
            if (busy || !active) return;
            const { item, draft } = active;
            if (!cancel) {
                const missing = draft.answers.findIndex((answer) => !answered(answer));
                if (missing >= 0) {
                    draft.index = missing;
                    render(`第 ${missing + 1} 题尚未作答，请选择或填写答案。`);
                    el.querySelector('.chat-question-title').focus({ preventScroll: true });
                    return;
                }
            }
            busy = true; epoch++;
            el.querySelectorAll('button,input,textarea').forEach((control) => { control.disabled = true; });
            error.hidden = true;
            let failure = '';
            try {
                const result = await Desk.api.post(API + '/' + encodeURIComponent(item.id), cancel ? {} : { answers: draft.answers.map(answerOf) });
                if (result && result.accepted === false) throw new Error('答案未被接受，请刷新问询后重试。');
                remove(item.id);
            } catch (err) {
                if (err.status === 404 || err.status === 409) {
                    remove(item.id); toast('问询已失效或已在其他窗口处理，正在刷新。', 'warning');
                } else failure = '提交失败：' + (err.message || '请重试');
            } finally {
                busy = false; epoch++;
                if (active) render(failure);
                await refresh(); next();
            }
        }
        async function refresh() {
            if (inflight || busy || stopped) return;
            inflight = true;
            const version = epoch;
            try {
                const data = await Desk.api.get(API);
                if (stopped || version !== epoch) return;
                pending = (Array.isArray(data && data.questions) ? data.questions : []).filter(valid);
                for (const item of pending) {
                    if (notified.has(item.id)) continue;
                    notified.add(item.id);
                    while (notified.size > 500) notified.delete(notified.values().next().value);
                    onNewQuestion(item);
                }
                const ids = new Set(pending.map((item) => item.id));
                for (const id of drafts.keys()) if (!ids.has(id)) drafts.delete(id);
                if (active && !ids.has(active.item.id)) remove(active.item.id);
                publish(); next();
            } catch (err) {
                if ([401, 403, 404].includes(err.status)) { stop(); pending = []; publish(); }
                // 短暂断网时保留当前作答，下一轮重试。
            } finally { inflight = false; }
        }
        function start() { if (!stopped) return; stopped = false; epoch++; refresh(); timer = setInterval(refresh, 1500); }
        function stop() { stopped = true; epoch++; clearInterval(timer); clearInterval(countdown); active = null; hide(); }
        return { start, stop, refresh, hide, open: () => next(true), pending: () => pending.slice() };
    }
    parts.questions = { create };
})();
