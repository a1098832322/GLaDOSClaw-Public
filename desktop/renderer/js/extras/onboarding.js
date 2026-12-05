// 首次启动引导（DSK-06）：① 登录 → ② 检测后端 → ③ 配置模型。
//
// 触发：Desk.onboarding.maybeStart()，仅当 prefs.onboardingDone === false 且已登录。
// 完成/「稍后再说」都会置位 onboardingDone，之后不再打扰；模型仍可在设置中配置。
//
// 后端接口（均为现有接口）：
//   GET  /api/auth/check               登录态
//   GET  /api/update/status            后端版本（可选，失败忽略）
//   POST /api/config/runtime-check     Node/Python 可用性（可选，缺失只提示，不阻塞）
//   GET  /api/models  /api/config/model  /api/providers
//   POST /api/providers | PUT /api/providers/{name}   保存提供商（含 API Key）
//   POST /api/models                   登记模型；PUT /api/config/model 设为新对话默认
//   POST /api/models/{name}/probe      测试连接
// API Key 只存在于输入框与请求体中：保存后立即清空，绝不写入日志/DOM 其他位置。
(function () {
    const Desk = window.Desk;
    const { h } = Desk.ui;
    const bridge = window.glaDOS;

    const TEMPLATES = [
        { id: 'deepseek', label: 'DeepSeek', base: 'https://api.deepseek.com', model: 'deepseek-chat' },
        { id: 'dashscope', label: '通义千问（阿里云百炼）', base: 'https://dashscope.aliyuncs.com/compatible-mode/v1', model: 'qwen-plus' },
        { id: 'zhipu', label: '智谱 GLM', base: 'https://open.bigmodel.cn/api/paas/v4', model: 'glm-4-flash' },
        { id: 'openai', label: 'OpenAI', base: 'https://api.openai.com/v1', model: 'gpt-4o-mini' },
        { id: 'openrouter', label: 'OpenRouter', base: 'https://openrouter.ai/api/v1', model: 'openai/gpt-4o-mini' },
        { id: 'gemini', label: 'Google Gemini', base: 'https://generativelanguage.googleapis.com/v1beta/openai', model: 'gemini-2.0-flash' },
        { id: 'ollama', label: 'Ollama（本地，无需 Key）', base: 'http://localhost:11434/v1', model: 'qwen2.5:7b', keyOptional: true },
        { id: 'custom', label: '自定义（OpenAI 兼容）', base: '', model: '' },
    ];

    let open = null; // 当前引导实例，避免重复打开

    const errMsg = (e) => (e && e.message ? e.message : '未知错误');
    const aliasOf = (model) => String(model).trim().replace(/[^a-zA-Z0-9._-]/g, '-').replace(/^-+|-+$/g, '') || 'model';

    function maybeStart() {
        const p = Desk.state.prefs;
        const a = Desk.state.auth;
        if (!p || p.onboardingDone !== false) return;
        if (a && a.loggedIn === false) return;
        if (open) return;
        start();
    }

    function start() {
        if (open) return;
        const steps = {};
        const state = { done: false };

        // ---------- 骨架 ----------
        function stepEl(n, title) {
            const mark = h('span.cap2ob-mark', String(n));
            const note = h('span.cap2ob-step-note');
            const body = h('div.cap2ob-step-body', { hidden: true });
            const root = h('div.cap2ob-step', { dataset: { obStep: String(n) } },
                h('div.cap2ob-step-head', mark, h('span.cap2ob-step-title', title), note), body);
            steps[n] = { root, mark, note, body };
            return root;
        }
        function setStep(n, status, noteText, noteTitle) {
            const s = steps[n];
            s.root.classList.toggle('done', status === 'done');
            s.root.classList.toggle('active', status === 'active' || status === 'fail');
            s.root.classList.toggle('fail', status === 'fail');
            s.root.dataset.status = status;
            s.mark.innerHTML = '';
            if (status === 'done') s.mark.innerHTML = Desk.icon('check');
            else if (status === 'fail') s.mark.textContent = '!';
            else if (status === 'running') s.mark.appendChild(h('span.spinner', { style: { width: '12px', height: '12px' } }));
            else s.mark.textContent = String(n);
            s.note.textContent = noteText || '';
            s.note.title = noteTitle || noteText || '';
        }
        function showBody(n, ...nodes) {
            const b = steps[n].body;
            b.innerHTML = '';
            b.hidden = nodes.length === 0;
            nodes.forEach((x) => x && b.appendChild(x));
        }

        const skipBtn = h('button.btn.btn-ghost', { type: 'button', onclick: () => skip() }, '稍后再说');
        const box = h('div.modal.cap2ob', { role: 'dialog', 'aria-modal': 'true', 'aria-labelledby': 'cap2obTitle' },
            h('div.modal-head', h('span#cap2obTitle', '欢迎使用 GLaDOS'), h('span.cap2ob-sub', '三步完成准备')),
            h('div.modal-body', h('div.cap2ob-steps', stepEl(1, '登录'), stepEl(2, '检测后端'), stepEl(3, '配置模型'))),
            h('div.cap2ob-foot', skipBtn, h('span.spacer'), h('span.small.faint', '之后可在 设置 → AI 服务 → 模型 中修改')));
        const backdrop = h('div.modal-backdrop.cap2ob-backdrop', { id: 'cap2Onboarding' }, box);
        document.body.appendChild(backdrop);
        open = { close };

        // 后端中途停止时让出界面（后端状态遮罩在引导之下），恢复运行后重新检测
        const offBackend = Desk.bus.on('backend', (st) => {
            const running = !st || st.state === 'running';
            if (!running) { backdrop.hidden = true; return; }
            if (backdrop.hidden) { backdrop.hidden = false; if (steps[2].root.dataset.status !== 'done') runCheck(); }
        });
        function close() {
            offBackend();
            backdrop.remove();
            open = null;
        }

        async function markDone() {
            if (state.done) return;
            state.done = true;
            try { await Desk.prefs.set({ onboardingDone: true }); } catch (e) {
                Desk.ui.toast('保存引导状态失败：' + errMsg(e), 'error');
            }
        }
        async function skip() {
            await markDone();
            close();
        }
        async function finish(modelName) {
            await markDone();
            close();
            if (modelName) Desk.bus.emit('model:changed', { name: modelName });
            Desk.ui.toast('准备就绪，开始使用吧', 'success');
        }

        // ---------- ① 登录 ----------
        const user = (Desk.state.auth && Desk.state.auth.username) || '';
        setStep(1, 'done', user ? `已登录 · ${user}` : '已登录');

        // ---------- ② 检测后端 ----------
        async function runCheck() {
            setStep(2, 'running', '检测中…');
            setStep(3, 'idle', '');
            showBody(2);
            showBody(3);
            let auth;
            try {
                auth = await Desk.api.get('/api/auth/check');
                if (!auth || auth.authenticated === false) throw new Error('登录状态已失效，请退出登录后重新登录');
            } catch (e) {
                return checkFailed(e);
            }
            const [ver, rt] = await Promise.all([
                Desk.api.get('/api/update/status').catch(() => null),
                Desk.api.post('/api/config/runtime-check', {}).catch(() => null),
            ]);
            const version = ver && ver.currentVersion ? String(ver.currentVersion) : '';
            const node = rt && rt.node;
            const py = rt && rt.python;
            const mark = (r) => (!r ? '—' : r.available ? '✓' : '✗');
            const note = `后端${version ? ' v' + version.replace(/^v/i, '') : '已连接'} · Node ${mark(node)} · Python ${mark(py)}`;
            const detail = [
                `后端服务已连接${version ? '（版本 ' + version + '）' : ''}`,
                node ? `Node.js：${node.available ? '可用 ' + (node.version || '') : (node.message || '未检测到')}` : '',
                py ? `Python：${py.available ? '可用 ' + (py.version || '') : (py.message || '未检测到')}` : '',
            ].filter(Boolean).join('；');
            setStep(2, 'done', note, detail);
            steps[2].root.dataset.nodeOk = String(Boolean(node && node.available));
            steps[2].root.dataset.pythonOk = String(Boolean(py && py.available));
            return loadModelStep();
        }

        function checkFailed(e) {
            setStep(2, 'fail', '检测未通过');
            const network = e && (e.network || e.status === 0);
            const tip = network
                ? '无法连接后端服务。请确认后端已启动；可尝试重启后端，或查看后端日志定位原因。'
                : `后端返回异常：${errMsg(e)}`;
            showBody(2,
                Desk.ui.errorBox(`${tip}（${errMsg(e)}）`),
                h('div.cap2ob-actions',
                    h('button.btn.btn-primary', { type: 'button', dataset: { ob: 'retry' }, onclick: () => runCheck() }, '重试'),
                    bridge && bridge.restartBackend ? h('button.btn', { type: 'button', onclick: async (ev) => {
                        ev.target.disabled = true;
                        const r = await bridge.restartBackend().catch((err) => ({ ok: false, error: errMsg(err) }));
                        ev.target.disabled = false;
                        if (r && r.ok === false) Desk.ui.toast(r.error || '重启失败', 'error', 5000);
                        else runCheck();
                    } }, '重启后端') : null,
                    bridge && bridge.revealLog ? h('button.btn.btn-ghost', { type: 'button', onclick: () => bridge.revealLog('backend') }, '查看后端日志') : null));
        }

        // ---------- ③ 配置模型 ----------
        async function loadModelStep() {
            setStep(3, 'running', '读取模型配置…');
            showBody(3);
            let models; let cfg;
            try {
                [models, cfg] = await Promise.all([Desk.api.get('/api/models'), Desk.api.get('/api/config/model')]);
            } catch (e) {
                setStep(3, 'fail', '读取失败');
                showBody(3, Desk.ui.errorBox('读取模型配置失败：' + errMsg(e)),
                    h('div.cap2ob-actions', h('button.btn.btn-primary', { type: 'button', onclick: () => loadModelStep() }, '重试')));
                return undefined;
            }
            const usable = (Array.isArray(models) ? models : []).filter((m) => m && !['image', 'video'].includes(m.type || 'text') && m.authorized !== false);
            if (usable.length) {
                const current = usable.find((m) => m.name === (cfg && cfg.model)) || usable[0];
                return showReady(current.name, !(cfg && cfg.model === current.name));
            }
            return showForm();
        }

        function showReady(name, needSetDefault, justSaved) {
            setStep(3, 'active', justSaved ? '已保存' : '已就绪');
            steps[3].root.dataset.model = name;
            const probeOut = h('span.cap2ob-result', { dataset: { ob: 'probe-result' } });
            const probeBtn = h('button.btn', { type: 'button', dataset: { ob: 'probe' }, onclick: () => Desk.ui.busy(probeBtn, async () => {
                probeOut.textContent = '测试中…';
                try {
                    const r = await Desk.api.post(`/api/models/${encodeURIComponent(name)}/probe`, {});
                    probeOut.textContent = r && r.ok ? `连接正常（${r.latencyMs} ms）` : `连接失败：${(r && r.message) || '未知原因'}`;
                } catch (e) { probeOut.textContent = '测试失败：' + errMsg(e); }
            }) }, '测试连接');
            const doneBtn = h('button.btn.btn-primary', { type: 'button', dataset: { ob: 'finish' }, onclick: () => Desk.ui.busy(doneBtn, async () => {
                if (needSetDefault) {
                    try { await Desk.api.put('/api/config/model', { model: name }); } catch (e) {
                        Desk.ui.toast('设置默认模型失败：' + errMsg(e), 'error', 5000);
                        return;
                    }
                }
                await finish(name);
            }) }, '完成');
            showBody(3,
                h('div.cap2ob-ready', h('span.dot.success'), h('span', justSaved ? `已保存并设为默认模型：${name}` : `已检测到可用模型：${name}`)),
                h('div.cap2ob-actions', doneBtn, probeBtn, probeOut));
            setTimeout(() => doneBtn.focus(), 0);
        }

        function showForm() {
            setStep(3, 'active', '需要配置一个模型');
            const sel = h('select.select#cap2ObProvider', { 'aria-label': '模型提供商' },
                TEMPLATES.map((t) => h('option', { value: t.id }, t.label)));
            const base = h('input.input#cap2ObBase', { type: 'url', placeholder: 'https://example.com/v1', autocomplete: 'off', spellcheck: 'false' });
            const baseField = h('div.field', { hidden: true }, h('label', { for: 'cap2ObBase' }, '接口地址（OpenAI 兼容）'), base);
            const key = h('input.input#cap2ObKey', { type: 'password', placeholder: '粘贴 API Key', autocomplete: 'off', spellcheck: 'false' });
            const keyHint = h('div.field-hint', '仅保存在本机配置中，不会显示或写入日志。');
            const model = h('input.input#cap2ObModel', { type: 'text', placeholder: '例如 deepseek-chat', autocomplete: 'off', spellcheck: 'false' });
            const err = h('div', { hidden: true });
            const saveBtn = h('button.btn.btn-primary', { type: 'button', dataset: { ob: 'save' } }, '保存');

            function applyTemplate() {
                const t = TEMPLATES.find((x) => x.id === sel.value) || TEMPLATES[0];
                baseField.hidden = t.id !== 'custom';
                base.value = t.base;
                model.value = t.model;
                key.placeholder = t.keyOptional ? '本地服务可留空' : '粘贴 API Key';
            }
            sel.addEventListener('change', applyTemplate);
            applyTemplate();

            function fail(msg) {
                err.hidden = false;
                err.innerHTML = '';
                err.appendChild(Desk.ui.errorBox(msg));
            }

            saveBtn.addEventListener('click', () => Desk.ui.busy(saveBtn, async () => {
                err.hidden = true;
                const t = TEMPLATES.find((x) => x.id === sel.value) || TEMPLATES[0];
                const apiBase = base.value.trim() || t.base;
                const apiKey = key.value.trim() || (t.keyOptional ? 'ollama' : '');
                const modelName = model.value.trim();
                if (!/^https?:\/\/[^\s]+$/i.test(apiBase)) return fail('请填写以 http:// 或 https:// 开头的接口地址');
                if (!apiKey) return fail('请填写 API Key');
                if (!modelName) return fail('请填写模型名');
                const alias = aliasOf(modelName);
                try {
                    const providers = await Desk.api.get('/api/providers');
                    const exists = Array.isArray(providers) && providers.some((p) => p.name === t.id);
                    if (exists) await Desk.api.put(`/api/providers/${encodeURIComponent(t.id)}`, { apiKey, apiBase });
                    else await Desk.api.post('/api/providers', { name: t.id, displayName: t.id === 'custom' ? '' : t.label.replace(/（.*$/, ''), apiKey, apiBase });
                    key.value = ''; // 立即清掉，不在页面里滞留
                    const models = await Desk.api.get('/api/models');
                    if (!(Array.isArray(models) && models.some((m) => m.name === alias))) {
                        await Desk.api.post('/api/models', { name: alias, provider: t.id, model: modelName, description: '' });
                    }
                    await Desk.api.put('/api/config/model', { model: alias });
                } catch (e) {
                    return fail('保存失败：' + errMsg(e));
                }
                Desk.bus.emit('model:changed', { name: alias });
                showReady(alias, false, true);
            }));

            showBody(3,
                h('div.cap2ob-form',
                    h('div.field', h('label', { for: 'cap2ObProvider' }, '提供商'), sel),
                    baseField,
                    h('div.field', h('label', { for: 'cap2ObKey' }, 'API Key'), key, keyHint),
                    h('div.field', h('label', { for: 'cap2ObModel' }, '模型名'), model),
                    err,
                    h('div.cap2ob-actions', saveBtn)));
            setTimeout(() => key.focus(), 0);
        }

        runCheck();
    }

    Desk.onboarding = { maybeStart, start };
})();
