// Independent in-memory help conversation. Navigation targets are owned by the client.
(function () {
    const Desk = window.Desk;
    const { h } = Desk.ui;
    let panel, historyEl, input, send;
    let turns = [], busy = false, generation = 0;
    const targets = [
        ['模型设置', () => Desk.nav('settings', { tab: 'model' })],
        ['修改密码', () => Desk.nav('settings', { tab: 'security', focus: 'password' })],
        ['运行环境', () => Desk.nav('settings', { tab: 'environment' })],
        ['用户手册', () => Desk.settingsAbout.openGuide()],
    ];
    const LOG_LIMIT = 3600;
    function redactLog(text) {
        return String(text || '')
            .replace(/(authorization\s*[:=]\s*(?:bearer\s+)?|bearer\s+)[^\s,;]+/gi, '$1<已脱敏>')
            .replace(/((?:api[_-]?key|token|secret|password|passwd|access[_-]?token)\s*[=:]\s*["']?)[^\s,"'}]+/gi, '$1<已脱敏>')
            .replace(/\bsk-[A-Za-z0-9._-]{8,}\b/g, '<已脱敏 API Key>')
            .replace(/https?:\/\/[^\s/@:]+:[^\s/@]+@/gi, 'https://<已脱敏>@')
            .replace(/\b[A-Z0-9._%+-]+@[A-Z0-9.-]+\.[A-Z]{2,}\b/gi, '<已脱敏邮箱>')
            .replace(/(?:\/Users\/|\/home\/)[^\s/]+/g, '<本地用户目录>')
            .replace(/\b[A-Z]:\\Users\\[^\\\s]+/gi, '<本地用户目录>')
            .slice(-LOG_LIMIT);
    }
    function logAnalysis() {
        const kind = h('select.select', { 'aria-label': '日志类型' }, h('option', { value: 'backend' }, '后端日志'), h('option', { value: 'shell' }, '客户端日志'));
        const preview = h('textarea.textarea', { rows: 14, maxlength: String(LOG_LIMIT), 'aria-label': '脱敏日志预览', placeholder: '读取日志后显示脱敏内容' });
        const meta = h('p.small.muted', { role: 'status' }, '请选择日志来源，再点击读取日志。仅读取末尾内容。');
        const error = h('p.small.error', { hidden: true, role: 'alert' });
        let loaded = false, loadGeneration = 0, closed = false;
        async function load() {
            const generation = ++loadGeneration;
            const selectedKind = kind.value;
            loaded = false; preview.value = ''; meta.textContent = '正在读取日志…'; error.hidden = true;
            try {
                if (!window.glaDOS?.readLog) throw new Error('当前环境不支持读取日志');
                const result = await window.glaDOS.readLog(selectedKind);
                if (closed || generation !== loadGeneration) return;
                preview.value = redactLog(result.text || '');
                loaded = true;
                meta.textContent = result.truncated || (result.text || '').length > LOG_LIMIT
                    ? '已读取日志末尾并完成脱敏；内容已截断，请检查预览。'
                    : '已读取并完成脱敏；发送前请检查内容。';
            } catch (e) {
                if (closed || generation !== loadGeneration) return;
                meta.textContent = '日志读取失败'; error.textContent = e.message || '无法读取日志'; error.hidden = false;
            }
        }
        kind.addEventListener('change', () => {
            loadGeneration++; loaded = false; preview.value = ''; error.hidden = true;
            meta.textContent = '日志来源已更改，请点击读取日志。';
        });
        const body = h('div.assistant-log-analysis',
            h('label.assistant-field', h('span', '日志来源'), kind),
            h('p.small.muted', '日志可能包含个人信息。自动脱敏可能遗漏，请检查并删改预览。发送前将再次脱敏并显示实际内容。'),
            preview, meta, error);
        const dialog = Desk.ui.modal({ title: '分析日志并发现问题', body, wide: true, actions: [
            { label: '关闭' },
            { label: '读取日志', keepOpen: true, onClick: load },
            { label: '发送分析', kind: 'primary', keepOpen: true, onClick: async () => {
                if (!loaded || !preview.value.trim()) { error.textContent = '请先读取有内容的日志'; error.hidden = false; return; }
                preview.value = redactLog(preview.value);
                if (!preview.value.trim()) { error.textContent = '日志内容为空'; error.hidden = false; return; }
                const content = preview.value;
                const source = kind.value;
                const approved = await Desk.ui.confirm({ title: '确认发送脱敏日志', message: '日志内容将发送给当前助手模型，可能产生网络请求和费用。请确认预览中没有不希望发送的信息。', confirmLabel: '发送分析' });
                if (!approved || closed || !loaded || kind.value !== source || preview.value !== content) return;
                dialog.close();
                const sourceName = source === 'backend' ? '后端' : '客户端';
                const pending = addPending(`正在分析${sourceName}日志`);
                try {
                    const result = await Desk.api.post('/api/desktop-assistant/ask', {
                        question: `请分析以下${sourceName}日志，严格区分已观察到的事实、可能原因和推测，指出异常问题、证据、置信度和建议的人工排查步骤。不要执行任何操作。\n\n日志内容：\n${content}`,
                        history: [],
                    });
                    pending.remove();
                    const message = addMessage(result.answer, 'bot');
                    message.appendChild(h('div.assistant-links', h('button', {
                        type: 'button',
                        onclick: () => feedbackDraft(result.answer, sourceName),
                    }, '整理反馈草稿')));
                } catch (e) { pending.remove(); addMessage(e.message || '日志分析失败，请检查模型连接。', 'error'); }
            } },
        ], onClose: () => { closed = true; loadGeneration++; preview.value = ''; } });
    }
    async function showStatus(kind) {
        try {
            if (kind === 'models') {
                const [models, active] = await Promise.all([Desk.api.get('/api/models'), Desk.api.get('/api/config/model')]);
                const names = (Array.isArray(models) ? models : []).map(m => m.name).filter(Boolean);
                addMessage(`默认模型：${active.model || '未设置'}\n已配置模型：${names.length ? names.join('、') : '无'}`, 'bot');
            } else if (kind === 'network') {
                const proxy = Desk.prefs.get()?.proxy || {};
                addMessage(proxy.enabled ? `代理已启用：${proxy.type || 'http'} ${proxy.host || '未设置'}:${proxy.port || '未设置'}。配置变更需要重启后端。` : '当前未启用代理。', 'bot');
            } else {
                const state = await Desk.api.get('/api/knowledge-base/status');
                addMessage(`知识库：${state.usable ? '可用' : '尚未就绪'}\n向量库：${state.storeConfigured ? '已配置' : '未配置'}\n向量化模型：${state.embeddingConfigured ? '已配置' : '未配置'}`, 'bot');
            }
        } catch (_) { addMessage('状态获取失败，请检查后端连接后重试。', 'error'); }
    }
    function networkSetup() {
        const saved = Desk.prefs.get()?.proxy || {};
        const mode = h('select.select', { 'aria-label': '代理方式' }, h('option', { value: 'direct' }, '不使用代理'), h('option', { value: 'http' }, 'HTTP 代理'), h('option', { value: 'socks5' }, 'SOCKS5 代理'));
        mode.value = saved.enabled ? (saved.type || 'http') : 'direct';
        const host = h('input.input', { type: 'text', 'aria-label': '代理主机', value: saved.host || '', placeholder: '例如 127.0.0.1' });
        const port = h('input.input', { type: 'number', 'aria-label': '代理端口', min: '1', max: '65535', value: String(saved.port || 7890) });
        const username = h('input.input', { type: 'text', 'aria-label': '代理用户名', value: saved.username || '', autocomplete: 'username' });
        const password = h('input.input', { type: 'password', 'aria-label': '代理密码', placeholder: saved.passwordSet ? '已保存，留空保持不变' : '', autocomplete: 'new-password' });
        const auth = h('input', { type: 'checkbox', 'aria-label': '代理需要认证' });
        auth.checked = Boolean(saved.username || saved.passwordSet);
        const authFields = h('div.assistant-fields', { hidden: !auth.checked },
            h('label.assistant-field', h('span', '用户名'), username), h('label.assistant-field', h('span', '密码'), password));
        auth.addEventListener('change', () => { authFields.hidden = !auth.checked; if (!auth.checked) { username.value = ''; password.value = ''; } });
        const error = h('p.small.error', { hidden: true, role: 'alert' });
        const body = h('div.assistant-setup',
            h('label.assistant-field', h('span', '代理方式'), mode),
            h('div.field-row', h('label.assistant-field', h('span', '主机'), host), h('label.assistant-field', h('span', '端口'), port)),
            h('label.assistant-field', h('span', '代理需要认证'), auth), authFields,
            h('p.small.muted', '保存后需要重启后端才会生效。代理密码只提交给本地桌面配置，不会发送给助手模型。'), error);
        const dialog = Desk.ui.modal({ title: '配置网络代理', body, wide: false, actions: [
            { label: '关闭' },
            { label: '保存并重启', kind: 'primary', keepOpen: true, onClick: async () => {
                error.hidden = true;
                const selected = mode.value, hostValue = host.value.trim(), portValue = Number(port.value), authEnabled = auth.checked;
                if (selected !== 'direct' && (!hostValue || !Number.isInteger(portValue) || portValue < 1 || portValue > 65535)) {
                    error.textContent = '请输入有效的代理主机和端口（1 至 65535）。'; error.hidden = false; return;
                }
                if (authEnabled && username.value.includes('\n')) { error.textContent = '代理用户名不能包含换行。'; error.hidden = false; return; }
                const approved = await Desk.ui.confirm({ title: '确认修改网络代理', message: selected === 'direct' ? '将恢复直连，保存后重启后端。' : `将启用 ${selected === 'socks5' ? 'SOCKS5' : 'HTTP'} 代理 ${hostValue}:${portValue}，保存后重启后端。`, confirmLabel: '确认保存' });
                if (!approved) return;
                try {
                    const patch = { proxy: { enabled: selected !== 'direct', type: selected === 'socks5' ? 'socks5' : 'http', host: hostValue, port: Number.isInteger(portValue) && portValue > 0 ? portValue : 7890, username: authEnabled ? username.value : '' } };
                    if (authEnabled && password.value) patch.proxy.password = password.value;
                    if (!authEnabled && saved.passwordSet) patch.proxy.clearPassword = true;
                    const savedResult = await Desk.prefs.set(patch);
                    if (savedResult?.ok === false) throw new Error(savedResult.errors?.proxy || '代理配置保存失败');
                    const restarted = await window.glaDOS.restartBackend();
                    if (!restarted || restarted.ok === false) throw new Error(restarted?.error || '后端重启失败');
                    dialog.close();
                    password.value = '';
                    addMessage('网络代理已保存并完成后端重启。', 'bot');
                } catch (e) { error.textContent = e.message || '代理保存失败'; error.hidden = false; }
            } },
        ], onClose: () => { password.value = ''; } });
    }
    function welcome() {
        historyEl.replaceChildren(h('div.assistant-welcome', '你好，我可以帮你了解 GLaDOS 的使用方法，或找到设置入口。',
            h('p.small.muted', '端内助手默认使用当前主对话模型。需要更换模型时，请前往“模型设置”。'),
            h('div.assistant-links',
                h('button', { type: 'button', onclick: logAnalysis }, '分析日志'),
                h('button', { type: 'button', onclick: networkSetup }, '配置代理'),
                h('button', { type: 'button', onclick: () => showStatus('models') }, '查看模型'),
                h('button', { type: 'button', onclick: () => showStatus('network') }, '查看网络'),
                h('button', { type: 'button', onclick: () => showStatus('knowledge') }, '查看知识库'),
                h('button', { type: 'button', onclick: () => Desk.nav('knowledge') }, '知识库'),
                targets.map(([label, action]) => h('button', { type: 'button', onclick: action }, label)))));
    }
    function addMessage(text, kind) {
        const message = h('div.assistant-message', { class: kind }, text);
        historyEl.appendChild(message);
        historyEl.scrollTop = historyEl.scrollHeight;
        return message;
    }
    function addPending(label = '正在思考') {
        const message = h('div.assistant-message.pending', {
            role: 'status',
            'aria-label': label,
        }, h('span.assistant-loading-label', label), h('span.assistant-loading-dots',
            h('i'), h('i'), h('i')));
        historyEl.appendChild(message);
        historyEl.scrollTop = historyEl.scrollHeight;
        return message;
    }
    function feedbackDraft(analysis, source) {
        const title = h('input.input', { type: 'text', maxlength: '120', value: `GLaDOS ${source}日志问题` });
        const content = h('textarea.textarea', { rows: 12, maxlength: '12000' });
        content.value = `现象与日志来源：\n${source}日志\n\n助手分析：\n${analysis}\n\n复现步骤或补充信息：\n`;
        const error = h('p.small.error', { hidden: true, role: 'alert' });
        const body = h('div.assistant-feedback-draft',
            h('p.small.muted', '这是可编辑的反馈草稿。提交前请移除不希望分享的信息；不会自动附加原始日志。'),
            h('label.assistant-field', h('span', '标题'), title),
            h('label.assistant-field', h('span', '内容'), content), error);
        const dialog = Desk.ui.modal({ title: '整理反馈草稿', body, wide: true, actions: [
            { label: '关闭' },
            { label: '提交反馈', kind: 'primary', keepOpen: true, onClick: async () => {
                if (!title.value.trim() || !content.value.trim()) { error.textContent = '请填写标题和内容'; error.hidden = false; return; }
                const approved = await Desk.ui.confirm({ title: '确认提交反馈', message: '反馈将提交给当前配置的反馈服务。请确认接收方和内容。', confirmLabel: '确认提交' });
                if (!approved) return;
                try {
                    let version = 'unknown';
                    try { version = (await window.glaDOS.getAppInfo()).version; } catch (_) { /* ignore */ }
                    await Desk.api.post('/api/feedback', { title: title.value.trim(), content: content.value.trim(), version: `desktop ${version}`, reporter: Desk.state.auth?.username || 'desktop-user', isPublic: false });
                    dialog.close();
                    addMessage('反馈已提交。', 'bot');
                } catch (e) { error.textContent = e.message || '反馈提交失败'; error.hidden = false; }
            } },
        ] });
    }
    function suggestActions(question) {
        const actions = [];
        if (/(添加|新增|接入|配置|更换|切换).*(模型|供应商|提供商)|(模型|供应商|提供商).*(添加|新增|接入|配置|更换|切换)/.test(question)) {
            actions.push(['打开模型设置', () => Desk.nav('settings', { tab: 'model' })]);
        }
        if (/(查看|查询|有哪些|当前).*(模型)/.test(question)) actions.push(['查看模型', () => showStatus('models')]);
        if (/知识库/.test(question)) actions.push(['查看知识库状态', () => showStatus('knowledge')], ['打开知识库', () => Desk.nav('knowledge')]);
        if (/代理|网络/.test(question)) actions.push(['查看网络状态', () => showStatus('network')], ['配置代理', networkSetup], ['打开网络设置', () => Desk.nav('settings', { tab: 'network' })]);
        if (/日志|报错|错误|异常|问题|故障/.test(question)) actions.push(['分析日志', logAnalysis]);
        if (actions.length) historyEl.appendChild(h('div.assistant-links', actions.map(([label, action]) => h('button', { type: 'button', onclick: action }, label))));
    }
    function updateVisibility() {
        const enabled = !!Desk.state.prefs?.assistantEnabled;
        if (!enabled) panel.hidden = true;
    }
    function open() {
        if (!panel || !Desk.state.prefs?.assistantEnabled) return;
        panel.hidden = false;
        input.focus();
    }
    function close() { panel.hidden = true; }
    async function enableAndOpen() {
        try { await Desk.prefs.set({ assistantEnabled: true }); updateVisibility(); open(); }
        catch (_) { Desk.ui.toast('无法保存助手设置', 'error'); }
    }
    async function submit() {
        const question = input.value.trim();
        if (!question || busy) return;
        const epoch = generation;
        let context = turns.slice(-8);
        while (context.length && context.reduce((sum, item) => sum + item.content.length, question.length) > 12000) context.shift();
        input.value = ''; addMessage(question, 'user');
        suggestActions(question);
        busy = true; send.disabled = true; panel.setAttribute('aria-busy', 'true');
        const pending = addPending();
        try {
            const desktopContext = {
                page: Desk.currentPage || '',
                platform: window.glaDOS?.platform || '',
                theme: Desk.prefs.get()?.theme || 'system',
                workspaceName: (() => {
                    const raw = Desk.workspace?._state?.selectedWorkspace?.path || '';
                    return String(raw).replace(/[\\/]+$/, '').split(/[\\/]/).filter(Boolean).pop() || '';
                })() || Desk.chat?.currentWorkspaceName?.() || '',
            };
            try { desktopContext.appVersion = (await window.glaDOS?.getAppInfo?.())?.version || ''; } catch (_) { /* ignore */ }
            const result = await Desk.api.post('/api/desktop-assistant/ask', { question, history: context, desktopContext });
            if (epoch !== generation) return;
            pending.remove();
            addMessage(result.answer, 'bot');
            turns.push({ role: 'user', content: question }, { role: 'assistant', content: result.answer });
        } catch (error) {
            pending.remove();
            if (epoch === generation) addMessage((error && error.message) || '助手暂时不可用，请检查模型连接或打开用户手册。', 'error');
        } finally { busy = false; send.disabled = false; panel.removeAttribute('aria-busy'); }
    }
    function init() {
        if (panel) return;
        historyEl = h('div.assistant-history', { role: 'log', 'aria-live': 'polite' });
        input = h('textarea', { rows: '1', maxlength: '4000', placeholder: '输入你想做的事', 'aria-label': '向使用助手提问' });
        send = h('button.btn.btn-primary', { type: 'submit', title: '发送', 'aria-label': '发送', html: Desk.icon('send') });
        const clear = h('button.assistant-icon-button', { type: 'button', title: '清空对话', 'aria-label': '清空对话', html: Desk.icon('trash'), onclick: () => { generation++; turns = []; welcome(); } });
        panel = h('aside.assistant-panel', { hidden: true, role: 'dialog', 'aria-label': '使用助手' },
            h('div.assistant-head', h('img', { src: 'assets/logo-light.png', alt: '' }), h('div.assistant-head-title', h('strong', '使用助手'), h('span', '使用当前主模型')), clear,
                h('button.assistant-icon-button', { type: 'button', title: '收起助手', 'aria-label': '收起助手', html: Desk.icon('x'), onclick: close })),
            historyEl,
            h('div.assistant-compose', h('form', { onsubmit: e => { e.preventDefault(); submit(); } }, input, send),
                h('p', '远程模型会收到本次提问和助手对话，可能产生费用。请勿输入密码或密钥。')));
        input.addEventListener('keydown', e => { if (e.key === 'Enter' && !e.shiftKey && !e.isComposing) { e.preventDefault(); submit(); } });
        panel.addEventListener('keydown', e => { if (e.key === 'Escape') close(); });
        document.body.append(panel); welcome(); updateVisibility();
        Desk.bus.on('prefs', updateVisibility);
    }
    Desk.assistant = { init, open, enableAndOpen };
})();
