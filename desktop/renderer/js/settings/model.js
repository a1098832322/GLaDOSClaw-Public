// 设置 · 模型：提供商与模型管理合并。
// 后端：GET/POST /api/providers，PUT/DELETE /api/providers/{name}；GET/POST /api/models，PUT/DELETE /api/models/{name}，
//       POST /api/models/{name}/probe（连通性测试）；GET/PUT /api/config/model（默认模型）。
// API Key 只写不读：后端返回的是掩码，界面只显示「已配置/未配置」，编辑时留空 = 保持原值。
(function () {
    const Desk = window.Desk;
    const { h, toast, modal, confirm } = Desk.ui;
    const K = Desk.setk;
    const MAX_ROUTE_FALLBACK_MODELS = 20;

    const PRESETS = [
        { id: 'openai', label: 'OpenAI', apiBase: 'https://api.openai.com/v1' },
        { id: 'anthropic', label: 'Anthropic', apiBase: 'https://api.anthropic.com/v1' },
        { id: 'deepseek', label: 'DeepSeek', apiBase: 'https://api.deepseek.com' },
        { id: 'zhipu', label: '智谱 GLM', apiBase: 'https://open.bigmodel.cn/api/paas/v4' },
        { id: 'gemini', label: 'Google Gemini', apiBase: 'https://generativelanguage.googleapis.com/v1beta/openai' },
        { id: 'groq', label: 'Groq', apiBase: 'https://api.groq.com/openai/v1' },
        { id: 'ollama', label: 'Ollama（本地）', apiBase: 'http://localhost:11434/v1' },
        { id: 'dashscope', label: '阿里云 DashScope', apiBase: 'https://dashscope.aliyuncs.com/compatible-mode/v1' },
        { id: 'custom', label: '自定义', apiBase: '' },
    ];

    function providerLabel(p) { return (p.displayName && p.displayName.trim()) || p.name; }
    function safeName(s) { return String(s || '').replace(/[^a-zA-Z0-9._-]+/g, '-').replace(/^-+|-+$/g, ''); }

    /** 复制条目时建议一个未被占用的新名称：原名-copy、原名-copy-2 …
     *  先剥掉已有的 -copy / -copy-N 后缀，避免复制副本时得到 a-copy-copy。（服务端 409 仍会兜底） */
    function suggestCopyName(base, taken) {
        const stem = String(base || '').replace(/-copy(?:-\d+)?$/, '');
        for (let i = 1; i < 1000; i += 1) {
            const candidate = i === 1 ? `${stem}-copy` : `${stem}-copy-${i}`;
            if (!taken.has(candidate)) return candidate;
        }
        return `${stem}-copy`;
    }

    function providerRecoveryForm(provider) {
        const mode = h('select.select', h('option', { value: 'disabled' }, '关闭自动恢复'), h('option', { value: 'safe' }, '安全恢复（首段输出前）'), h('option', { value: 'continuation' }, '允许续写'));
        const transport = h('select.select', h('option', { value: 'auto' }, '自动选择'), h('option', { value: 'http1' }, '强制 HTTP/1.1'), h('option', { value: 'http2' }, '强制 HTTP/2'));
        const fields = [
            ['streamMaxRetries', '流式最大重试次数', 0, 5, '0～5，默认 5；仅首段输出前自动重试。'],
            ['networkMaxRetries', '网络错误重试次数', 0, 20, '独立于流式重试次数，默认 5。'],
            ['networkRetryBaseDelayMs', '网络退避基准（毫秒）', 100, 60000, '默认 5000，逐次指数退避。'],
            ['networkRetryMaxDelayMs', '网络退避上限（毫秒）', 500, 60000, '默认 60000。'],
            ['streamRetryBaseDelayMs', '流式退避基准（毫秒）', 100, 10000, '默认 500。'],
            ['streamRetryMaxDelayMs', '流式退避上限（毫秒）', 500, 30000, '默认 10000。'],
            ['streamRecoveryMaxDurationMs', '恢复总时限（毫秒）', 1000, 300000, '默认 60000，超过后直接失败。'],
            ['streamIdleTimeoutMs', '空闲超时（毫秒）', 1000, 3600000, '默认 300000。'],
            ['continuationMaxAttempts', '续写次数上限', 0, 2, '0～2，默认 1.'],
        ];
        const inputs = Object.fromEntries(fields.map(([name, , min, max]) => [name, h('input.input', { type: 'number', min: String(min), max: String(max), step: '1' })]));
        const jitter = K.sw(provider ? provider.streamRetryJitter !== false : true);
        const continuation = K.sw(!!(provider && provider.allowTextContinuation));
        if (provider) {
            mode.value = provider.streamRecoveryMode || 'safe';
            transport.value = provider.streamTransport || 'auto';
            fields.forEach(([name]) => { inputs[name].value = provider[name] ?? ''; });
        }
        const details = K.details('流式恢复与网络重试',
            K.field('恢复模式', mode), K.field('传输方式', transport),
            ...fields.map(([name, label, , , hint]) => K.field(label, inputs[name], hint)),
            K.row({ title: '启用随机退避', control: jitter }),
            K.row({ title: '允许纯文本自动续写', desc: '断流后接着生成，可能造成重复或改变结论。', control: continuation }));
        return {
            details,
            values() {
                const values = { streamRecoveryMode: mode.value, streamTransport: transport.value, streamRetryJitter: jitter.querySelector('input').checked, allowTextContinuation: continuation.querySelector('input').checked };
                fields.forEach(([name]) => { if (inputs[name].value !== '') values[name] = Math.max(0, Number(inputs[name].value) || 0); });
                return values;
            },
        };
    }

    function render(box) {
        let state = { providers: [], models: [], active: {}, security: null, thinkingPresets: [] };
        let query = '', providerFilter = '', capability = '', authorization = '';
        let routingOpen = false;
        let modelTip = null;
        function hideModelTip() {
            if (modelTip) modelTip.remove();
            modelTip = null;
            window.removeEventListener('scroll', hideModelTip, true);
            window.removeEventListener('resize', hideModelTip);
        }
        const holder = h('div.set-stack');
        box.append(K.title('模型', '管理模型提供商与模型，并选择对话使用的默认模型。模型和提供商编辑需要点击保存；默认模型等偏好会自动保存。', 'mixed'),
            h('div.feature-actions', K.btn('加密导出', () => Desk.share.exportConfig()), K.btn('导入配置', () => Desk.share.importConfig()), K.btn('导入适配包', () => adapterImportForm()), K.btn('管理适配包', () => adapterManager())), holder);
        holder.appendChild(Desk.ui.loading());

        async function load() {
            try {
                const [providers, models, active, agent, adapters, presets] = await Promise.all([
                    Desk.api.get('/api/providers'), Desk.api.get('/api/models'), Desk.api.get('/api/config/model'),
                    Desk.api.get('/api/config/agent').catch(() => null),
                    Desk.api.get('/api/models/media-adapters').catch(() => null),
                    Desk.api.get('/api/models/thinking-presets').catch(() => null),
                ]);
                state = { providers: providers || [], models: models || [], active: active || {}, security: agent?.security || null, adapters: Array.isArray(adapters?.packages) ? adapters.packages : [], adaptersAvailable: Array.isArray(adapters?.packages), thinkingPresets: Array.isArray(presets?.presets) ? presets.presets : [] };
                if (!state.providers.some((p) => p.name === providerFilter)) providerFilter = '';
                draw();
            } catch (err) {
                holder.innerHTML = '';
                holder.appendChild(Desk.ui.errorBox('加载失败：' + K.errMsg(err)));
                holder.appendChild(K.btn('重试', () => { holder.innerHTML = ''; holder.appendChild(Desk.ui.loading()); load(); }));
            }
        }

        function chatModels() {
            return state.models.filter((m) => !['image', 'video'].includes(m.type || 'text'));
        }

        function routeConfig() {
            const current = state.active.desktopModelRouting || {};
            return {
                enabled: current.enabled === true,
                fallbackModels: Array.isArray(current.fallbackModels) ? current.fallbackModels.slice() : [],
                perModelTimeoutSeconds: Math.max(5, Number(current.perModelTimeoutSeconds) || 30),
                totalTimeoutSeconds: Math.max(10, Number(current.totalTimeoutSeconds) || 180),
            };
        }

        function routePicker({ value, onSelect }) {
            const button = h('button.select', { type: 'button', 'aria-label': '路由模型' });
            const label = () => {
                const selected = value();
                if (selected === '__AUTO__') return '自动选择';
                if (!selected) return '自动选择';
                const model = chatModels().find((m) => m.name === selected);
                if (!model) return `${selected}（未登记）`;
                const provider = state.providers.find((p) => p.name === model.provider);
                return `${model.name}（${provider ? providerLabel(provider) : model.provider}）`;
            };
            const refresh = () => { button.textContent = label(); };
            button.addEventListener('click', () => {
                const items = [{ label: '自动选择', checked: value() === '__AUTO__', onClick: () => onSelect('__AUTO__') }];
                chatModels().forEach((m) => {
                    const provider = state.providers.find((p) => p.name === m.provider);
                    items.push({ label: m.name, sub: provider ? providerLabel(provider) : m.provider,
                        searchText: [m.name, m.model, m.provider, provider?.displayName].filter(Boolean).join(' '),
                        checked: value() === m.name, disabled: m.authorized === false,
                        onClick: () => onSelect(m.name) });
                });
                Desk.ui.menu(button, items, { align: 'right', minWidth: 320, search: '搜索模型、提供商或模型 ID' });
            });
            refresh();
            return { button, refresh };
        }

        function modelPicker({ label, value, models, followLabel, onSelect }) {
            const button = h('button.select', { type: 'button', 'aria-label': label, dataset: label === '默认模型' ? { role: 'default-model' } : {} });
            const selectedLabel = () => {
                if (!value()) return followLabel;
                const model = models.find((m) => m.name === value());
                if (!model) return `${value()}（不适用或未登记）`;
                const provider = state.providers.find((p) => p.name === model.provider);
                return `${model.name}（${provider ? providerLabel(provider) : model.provider}）`;
            };
            const refresh = () => { button.textContent = selectedLabel(); };
            button.addEventListener('click', () => {
                const items = [{ label: followLabel, checked: !value(), onClick: () => onSelect('') }];
                models.forEach((m) => {
                    const provider = state.providers.find((p) => p.name === m.provider);
                    items.push({
                        label: m.name,
                        sub: provider ? providerLabel(provider) : m.provider,
                        searchText: [m.name, m.model, m.provider, provider?.displayName].filter(Boolean).join(' '),
                        checked: value() === m.name,
                        disabled: m.authorized === false,
                        onClick: () => onSelect(m.name),
                    });
                });
                Desk.ui.menu(button, items, { align: 'right', minWidth: 320, search: '搜索模型、提供商或模型 ID' });
            });
            refresh();
            return { button, refresh };
        }

        async function setActive(patch, okMsg) {
            try {
                await Desk.api.put('/api/config/model', patch);
                toast(okMsg || '已保存', 'success');
                await load();
            } catch (err) {
                toast('保存失败：' + K.errMsg(err), 'error', 5000);
                await load();
            }
        }

        function draw() {
            hideModelTip();
            holder.innerHTML = '';
            const { providers, models, active } = state;
            if (!providers.length) {
                holder.appendChild(Desk.ui.empty({
                    icon: 'cpu', title: '还没有模型提供商', desc: '先添加一个提供商并填入 API Key，才能开始对话。',
                    action: K.btn('添加提供商', () => providerForm(null), 'btn-primary'),
                }));
                return;
            }

            // ---- 默认模型 ----
            const defaultPicker = modelPicker({ label: '默认模型', value: () => active.model, models: chatModels(), followLabel: '尚未选择', onSelect: (model) => setActive({ model }, '默认模型已切换') });
            const visionPicker = modelPicker({ label: '识图模型', value: () => active.visionModel, models: chatModels().filter((m) => m.supportsVision), followLabel: '跟随默认模型 / 自动', onSelect: (visionModel) => setActive({ visionModel }, '识图模型已保存') });
            const subPicker = modelPicker({ label: '子代理模型', value: () => active.subagentModel, models: chatModels(), followLabel: '跟随默认模型', onSelect: (subagentModel) => setActive({ subagentModel }, '子代理模型已保存') });
            const thinkingModel = chatModels().find((m) => m.name === active.model);
            const thinkingLevels = Array.isArray(thinkingModel?.thinkingLevels) && thinkingModel.thinkingLevels.length
                ? thinkingModel.thinkingLevels : ['default'];
            const thinking = K.sw(active.thinkingEnabled === true, (checked) => setActive({ thinkingEnabled: checked, thinkingLevel: checked ? (active.thinkingLevel || thinkingLevels[0]) : '' }, '主模型思考默认值已保存'), { 'aria-label': '启用主模型思考' });
            const thinkingLevel = h('select.select', { 'aria-label': '主模型思考强度' }, ...thinkingLevels.map((level) => h('option', { value: level }, Desk.thinkingLevels.option(level))));
            thinkingLevel.value = thinkingLevels.includes(active.thinkingLevel) ? active.thinkingLevel : thinkingLevels[0];
            thinkingLevel.disabled = !active.thinkingEnabled || thinkingModel?.supportsThinking === false;
            thinkingLevel.addEventListener('change', () => setActive({ thinkingLevel: thinkingLevel.value }, '主模型思考强度已保存'));
            const subagentModel = chatModels().find((m) => m.name === (active.subagentModel || active.model));
            const subagentLevels = Array.isArray(subagentModel?.thinkingLevels) && subagentModel.thinkingLevels.length
                ? subagentModel.thinkingLevels : ['default'];
            const subagentThinking = K.sw(active.subagentThinkingEnabled === true, (checked) => setActive({ subagentThinkingEnabled: checked, subagentThinkingLevel: checked ? (active.subagentThinkingLevel || subagentLevels[0]) : '' }, '子代理思考默认值已保存'), { 'aria-label': '启用子代理思考' });
            const subagentThinkingLevel = h('select.select', { 'aria-label': '子代理思考强度' }, ...subagentLevels.map((level) => h('option', { value: level }, Desk.thinkingLevels.option(level))));
            subagentThinkingLevel.value = subagentLevels.includes(active.subagentThinkingLevel) ? active.subagentThinkingLevel : subagentLevels[0];
            subagentThinkingLevel.disabled = !active.subagentThinkingEnabled || subagentModel?.supportsThinking === false;
            subagentThinkingLevel.addEventListener('change', () => setActive({ subagentThinkingLevel: subagentThinkingLevel.value }, '子代理思考强度已保存'));
            const audit = state.security?.auditAi;
            const auditPicker = audit ? modelPicker({ label: '安全审计模型', value: () => audit.model, models: chatModels(), followLabel: '尚未选择', onSelect: async (model) => {
                if (!model && audit.enabled) { toast('请先关闭安全审计 AI，再清除审计模型', 'warning'); return; }
                try {
                    await Desk.api.put('/api/config/agent', { security: { auditAi: { model } } });
                    toast('安全审计模型已保存', 'success');
                } catch (err) { toast('保存失败：' + K.errMsg(err), 'error', 5000); }
                await load();
            } }) : null;

            const routing = routeConfig();
            const routingToggle = K.sw(routing.enabled, (checked) => saveRouting({ enabled: checked }));
            const fallbackRows = h('div.set-route-fallbacks');
            const fallbackCount = h('span.muted.small', `${routing.fallbackModels.length}/${MAX_ROUTE_FALLBACK_MODELS}`);
            let draggingIndex = null;
            let reordering = false;
            const moveFallback = async (from, to, keyboard = false) => {
                if (reordering || from === to || to < 0 || to >= routing.fallbackModels.length) return;
                reordering = true;
                const next = routing.fallbackModels.slice();
                next.splice(to, 0, next.splice(from, 1)[0]);
                routeDetails.inert = true;
                try {
                    await saveRouting({ fallbackModels: next });
                    if (keyboard) holder.querySelectorAll('.set-route-drag')[to]?.focus();
                } finally {
                    routeDetails.inert = false;
                    reordering = false;
                }
            };
            const renderFallbacks = () => {
                fallbackRows.innerHTML = '';
                if (!routing.fallbackModels.length) {
                    fallbackRows.appendChild(h('div.muted.small', '尚未添加备选模型。'));
                    return;
                }
                routing.fallbackModels.forEach((modelName, index) => {
                    const picker = routePicker({ value: () => routing.fallbackModels[index], onSelect: (value) => {
                        routing.fallbackModels[index] = value;
                        saveRouting({ fallbackModels: routing.fallbackModels });
                    } });
                    const handle = h('button.btn.btn-ghost.btn-icon.btn-sm.set-route-drag', {
                        type: 'button', draggable: 'true', title: '拖动排序，或使用上下方向键',
                        'aria-label': `调整第 ${index + 1} 个备选模型顺序`, html: Desk.icon('grip-vertical'),
                    });
                    const row = h('div.set-route-fallback-row',
                        handle, h('span.set-route-index', String(index + 1)), picker.button,
                        K.btn('移除', () => {
                            routing.fallbackModels.splice(index, 1);
                            saveRouting({ fallbackModels: routing.fallbackModels });
                        }, 'btn-sm btn-ghost', { 'aria-label': `移除第 ${index + 1} 个备选模型` }));
                    handle.addEventListener('keydown', (event) => {
                        if (event.key !== 'ArrowUp' && event.key !== 'ArrowDown') return;
                        event.preventDefault();
                        moveFallback(index, index + (event.key === 'ArrowUp' ? -1 : 1), true);
                    });
                    handle.addEventListener('dragstart', (event) => {
                        if (reordering) { event.preventDefault(); return; }
                        draggingIndex = index;
                        event.dataTransfer.effectAllowed = 'move';
                        event.dataTransfer.setData('text/plain', String(index));
                        row.classList.add('is-dragging');
                    });
                    handle.addEventListener('dragend', () => {
                        draggingIndex = null;
                        fallbackRows.querySelectorAll('.is-dragging, .is-drop-target').forEach((el) => el.classList.remove('is-dragging', 'is-drop-target'));
                    });
                    row.addEventListener('dragover', (event) => {
                        if (draggingIndex === null || draggingIndex === index) return;
                        event.preventDefault();
                        event.dataTransfer.dropEffect = 'move';
                        fallbackRows.querySelectorAll('.is-drop-target').forEach((el) => el.classList.remove('is-drop-target'));
                        row.classList.add('is-drop-target');
                    });
                    row.addEventListener('dragleave', () => row.classList.remove('is-drop-target'));
                    row.addEventListener('drop', (event) => {
                        if (draggingIndex === null) return;
                        event.preventDefault();
                        row.classList.remove('is-drop-target');
                        const from = draggingIndex;
                        draggingIndex = null;
                        moveFallback(from, index);
                    });
                    fallbackRows.appendChild(row);
                });
            };
            renderFallbacks();
            const addFallback = K.btn('添加备选模型', () => {
                if (routing.fallbackModels.length >= MAX_ROUTE_FALLBACK_MODELS) {
                    toast(`备选模型最多支持 ${MAX_ROUTE_FALLBACK_MODELS} 个`, 'warning');
                    return;
                }
                routing.fallbackModels.push('__AUTO__');
                saveRouting({ fallbackModels: routing.fallbackModels });
            }, 'btn-sm btn-ghost');
            const refreshFallbackLimit = () => {
                const count = routing.fallbackModels.length;
                fallbackCount.textContent = `${count}/${MAX_ROUTE_FALLBACK_MODELS}`;
                addFallback.disabled = count >= MAX_ROUTE_FALLBACK_MODELS;
                addFallback.title = count >= MAX_ROUTE_FALLBACK_MODELS
                    ? `已达到上限（${MAX_ROUTE_FALLBACK_MODELS} 个）`
                    : '添加备选模型';
            };
            refreshFallbackLimit();
            const perTimeout = h('input.input', { type: 'number', min: '5', max: '3600', step: '5', value: String(routing.perModelTimeoutSeconds) });
            const totalTimeout = h('input.input', { type: 'number', min: '10', max: '7200', step: '10', value: String(routing.totalTimeoutSeconds) });
            perTimeout.addEventListener('change', () => saveRouting({ perModelTimeoutSeconds: Number(perTimeout.value) || 30 }));
            totalTimeout.addEventListener('change', () => saveRouting({ totalTimeoutSeconds: Number(totalTimeout.value) || 180 }));
            function saveRouting(patch) {
                const next = Object.assign({}, routing, patch, { fallbackModels: (patch.fallbackModels || routing.fallbackModels).filter(Boolean) });
                return setActive({ desktopModelRouting: next }, '自动路由配置已保存');
            }
            const routeDetails = K.details('对话模型自动路由',
                K.row({ title: '启用自动路由', desc: '当前对话模型遇到可切换的网络、超时、限流或服务端错误时，按顺序尝试备选模型。', control: routingToggle }),
                h('div.set-route-section', h('div.set-route-label', '备选模型（按顺序尝试，最多 20 个）'),
                    h('div.set-route-limit', h('span.muted.small', '已添加 '), fallbackCount), fallbackRows, addFallback),
                K.field('单模型超时（秒）', perTimeout, '用于记录路由策略；上游连接超时仍以提供商配置为准。'),
                K.field('整轮总超时（秒）', totalTimeout, '超过后不再切换模型；跳过的备选在下一轮才可能被使用。'));
            routeDetails.addEventListener('toggle', () => { routingOpen = routeDetails.open; });
            routeDetails.open = routingOpen;

            holder.appendChild(K.group(
                K.row({ title: '默认模型', desc: active.model ? `当前：${active.provider || ''} / ${active.model}` : '尚未选择，请先添加模型', control: defaultPicker.button }),
                h('div.set-row.set-row-flush', K.details('其他模型配置',
                    K.row({ title: '识图模型', desc: '主模型不支持图片时使用', control: visionPicker.button }),
                    K.row({ title: '子代理模型', desc: '子代理默认跟随主模型', control: subPicker.button }),
                    K.row({ title: '主模型思考', desc: thinkingModel?.supportsThinking === false ? '当前模型未声明思考能力' : '新消息默认使用模型声明的思考协议。', control: thinking }),
                    K.field('主模型思考强度', thinkingLevel),
                    K.row({ title: '子代理思考', desc: subagentModel?.supportsThinking === false ? '当前子代理模型未声明思考能力' : '新建子代理默认使用模型声明的思考协议。', control: subagentThinking }),
                    K.field('子代理思考强度', subagentThinkingLevel),
                    K.row({ title: '安全审计模型', desc: audit ? (audit.enabled ? '安全审计 AI 已开启' : '安全审计 AI 已关闭') : '安全配置不可用',
                        control: auditPicker ? auditPicker.button : K.btn('安全设置', () => Desk.nav('settings', { tab: 'security', focus: 'audit' })) }),
                    K.row({ id: 'embedding-model', title: '向量化模型', desc: '知识库使用独立的向量化服务与维度配置', control: K.btn('配置', () => Desk.nav('knowledge', { focus: 'embedding' })) }),
                    K.row({ id: 'expert-model', title: '专家模型', desc: '每位专家单独配置模型', control: K.btn('配置', () => Desk.nav('experts')) })),
                h('div.set-row.set-row-flush', routeDetails)),
            ));

            // ---- 提供商 + 模型 ----
            holder.appendChild(K.groupTitle('提供商与模型', K.btn('添加提供商', () => providerForm(null), 'btn-sm')));
            const search = h('input.input', { type: 'search', value: query, placeholder: '搜索提供商、模型名称或模型 ID', 'aria-label': '搜索提供商与模型' });
            const providerSelect = h('select.select', { 'aria-label': '筛选提供商' }, h('option', { value: '' }, '全部提供商'),
                providers.map((p) => h('option', { value: p.name, selected: providerFilter === p.name }, providerLabel(p))));
            const typeSelect = h('select.select', { 'aria-label': '筛选模型能力' },
                [['', '全部模型'], ['text', '对话模型'], ['image', '生图模型'], ['video', '视频模型'], ['vision', '支持视觉'], ['thinking', '支持思考']].map(([value, label]) => h('option', { value, selected: capability === value }, label)));
            const authSelect = h('select.select', { 'aria-label': '筛选提供商授权状态' },
                [['', '全部授权状态'], ['yes', '已授权'], ['no', '未授权']].map(([value, label]) => h('option', { value, selected: authorization === value }, label)));
            const count = h('div.small.muted', { role: 'status' });
            const cards = h('div.set-stack');
            const clear = K.btn('清除筛选', () => {
                query = providerFilter = capability = authorization = '';
                search.value = providerSelect.value = typeSelect.value = authSelect.value = '';
                filterCards(); search.focus();
            }, 'btn-sm btn-ghost');
            holder.append(h('div.set-model-filters', search, providerSelect, typeSelect, authSelect, clear), count, cards);
            function filterCards() {
                hideModelTip();
                cards.replaceChildren();
                let providerCount = 0, modelCount = 0;
                providers.forEach((p) => {
                    if (providerFilter && p.name !== providerFilter) return;
                    if (authorization && !!p.authorized !== (authorization === 'yes')) return;
                    const matchesProvider = Desk.ui.fuzzyMatch(query, p.name, p.displayName, p.apiBase);
                    const mine = models.filter((m) => m.provider === p.name &&
                        (!capability || (capability === 'vision' ? m.supportsVision : capability === 'thinking' ? m.supportsThinking : (m.type || 'text') === capability)) &&
                        (matchesProvider || Desk.ui.fuzzyMatch(query, m.name, m.model, m.provider)));
                    if (!mine.length && (capability || !matchesProvider)) return;
                    providerCount++; modelCount += mine.length;
                    cards.appendChild(providerCard(p, mine));
                });
                count.textContent = `${providerCount} 个提供商 · ${modelCount} 个模型`;
                if (!providerCount) cards.appendChild(Desk.ui.empty({ icon: 'search', title: '没有匹配的提供商或模型', desc: '尝试其他关键词，或清除筛选条件。' }));
            }
            search.addEventListener('input', () => { query = search.value; filterCards(); });
            providerSelect.addEventListener('change', () => { providerFilter = providerSelect.value; filterCards(); });
            typeSelect.addEventListener('change', () => { capability = typeSelect.value; filterCards(); });
            authSelect.addEventListener('change', () => { authorization = authSelect.value; filterCards(); });
            filterCards();
        }

        function providerCard(p, mine = state.models.filter((m) => m.provider === p.name)) {
            const head = h('div.set-prov-head',
                h('div.set-prov-title',
                    h('span.set-prov-name', providerLabel(p)),
                    p.displayName && p.displayName !== p.name ? h('span.faint.small', p.name) : null,
                    h('span.badge' + (p.authorized ? '.success' : '.warning'), p.authorized ? '密钥已配置' : '未配置密钥')),
                h('div.set-prov-url.muted.small.mono.ellipsis', { title: p.apiBase }, p.apiBase || ''),
                h('div.row-actions',
                    K.btn('添加模型', () => modelForm(null, p.name), 'btn-sm'),
                    K.btn('接入生图', () => modelForm(null, p.name, null, 'image'), 'btn-sm'),
                    K.btn('接入视频', () => modelForm(null, p.name, null, 'video'), 'btn-sm'),
                    K.btn('复制', () => providerForm(null, p), 'btn-sm btn-ghost', { 'aria-label': '复制提供商 ' + p.name }),
                    K.btn('编辑', () => providerForm(p), 'btn-sm btn-ghost'),
                    K.btn('删除', () => delProvider(p), 'btn-sm btn-ghost', { 'aria-label': '删除提供商 ' + p.name })));
            const body = mine.length
                ? mine.map((m) => modelRow(m))
                : [h('div.set-row.muted.small', '该提供商下还没有模型。')];
            return h('div.set-group.set-prov', { dataset: { provider: p.name } }, head, ...body);
        }

        function modelRow(m) {
            const isDefault = m.name === state.active.model;
            const tags = [];
            if (isDefault) tags.push(h('span.badge.primary', '默认'));
            if (m.name === state.active.visionModel) tags.push(h('span.badge', '识图'));
            if (m.supportsThinking) tags.push(h('span.badge', '思考'));
            if (m.supportsVision && m.name !== state.active.visionModel) tags.push(h('span.badge', '视觉'));
            if ((m.type || 'text') === 'image') tags.push(h('span.badge.orange', '生图'));
            const probeOut = h('span.small.muted.set-probe');
            const setProbeResult = (message, className) => {
                const text = String(message || '');
                probeOut.textContent = text;
                probeOut.title = text;
                probeOut.setAttribute('aria-label', text);
                probeOut.className = className;
            };
            const probeBtn = K.btn(m.mediaAdapter ? '检查配置' : '测试', async () => {
                probeBtn.disabled = true; setProbeResult('测试中…', 'small muted set-probe');
                try {
                    const r = await Desk.api.post(`/api/models/${encodeURIComponent(m.name)}/probe`);
                    const message = r.ok ? (r.checkMode ? r.message : `连通正常 · ${r.latencyMs}ms`) : `失败：${r.message || r.errorCode || '未知错误'}`;
                    setProbeResult(message, 'small set-probe ' + (r.ok ? 'ok' : 'bad'));
                } catch (err) {
                    setProbeResult('失败：' + K.errMsg(err), 'small set-probe bad');
                } finally { probeBtn.disabled = false; }
            }, 'btn-sm btn-ghost');
            const info = h('div.set-row-main.set-model-info', { tabindex: '0', 'aria-describedby': 'model-detail-tip' },
                    h('div.set-row-title.set-model-title', h('span.set-model-name', m.name),
                        tags.length ? h('span.set-model-tags', ...tags) : null),
                    h('div.set-row-desc.mono.set-model-sub', m.model + (m.maxContextSize ? ` · ${Math.round(m.maxContextSize / 1000)}K 上下文` : '')));
            const showTip = () => {
                hideModelTip();
                const type = m.type || 'text';
                const provider = state.providers.find((p) => p.name === m.provider);
                const rows = [
                    ['提供商', provider ? providerLabel(provider) : m.provider], ['模型 ID', m.model],
                    ['类型', ({ text: '文本模型', multimodal: '多模态模型', image: '生图模型', video: '视频模型' })[type] || type],
                ];
                if (m.maxContextSize) rows.push(['上下文', Number(m.maxContextSize).toLocaleString('zh-CN') + ' Token']);
                if (type === 'text' || type === 'multimodal') {
                    rows.push(['能力', [m.supportsVision && '识图', m.supportsThinking && '思考'].filter(Boolean).join('、') || '文本对话']);
                    if ([m.inputCostPerMillion, m.cachedInputCostPerMillion, m.outputCostPerMillion].every((v) => v != null)) {
                        rows.push(['成本 / 百万 Token', `输入 ¥${m.inputCostPerMillion} · 缓存 ¥${m.cachedInputCostPerMillion} · 输出 ¥${m.outputCostPerMillion}`]);
                    }
                }
                if ((type === 'image' || type === 'multimodal') && m.costPerImage != null) rows.push(['生图成本', `¥${m.costPerImage} / 张`]);
                if (type === 'video' && m.costPerSecond != null) rows.push(['视频成本', `¥${m.costPerSecond} / 秒`]);
                if (m.description) rows.push(['描述', m.description]);
                modelTip = h('div.set-model-tip', { id: 'model-detail-tip', role: 'tooltip' },
                    h('div.set-model-tip-title', m.name),
                    ...rows.map(([label, value]) => h('div.set-model-tip-row', h('span', label), h('span', String(value ?? '—')))));
                document.body.appendChild(modelTip);
                const r = info.getBoundingClientRect();
                const width = modelTip.offsetWidth, height = modelTip.offsetHeight;
                modelTip.style.left = Math.max(8, Math.min(r.left, window.innerWidth - width - 8)) + 'px';
                modelTip.style.top = Math.max(8, Math.min(r.bottom + 6 + height <= window.innerHeight - 8 ? r.bottom + 6 : r.top - height - 6, window.innerHeight - height - 8)) + 'px';
                window.addEventListener('scroll', hideModelTip, true);
                window.addEventListener('resize', hideModelTip);
            };
            info.addEventListener('mouseenter', showTip);
            info.addEventListener('mouseleave', hideModelTip);
            info.addEventListener('focus', showTip);
            info.addEventListener('blur', hideModelTip);
            info.addEventListener('keydown', (event) => { if (event.key === 'Escape') hideModelTip(); });
            return h('div.set-row.set-model-row', { dataset: { model: m.name } },
                info,
                probeOut,
                h('div.row-actions',
                    isDefault || ['image', 'video'].includes(m.type) ? null : K.btn('设为默认', () => setActive({ model: m.name }, `默认模型已切换为 ${m.name}`), 'btn-sm btn-ghost'),
                    probeBtn,
                    K.btn('复制', () => modelForm(null, m.provider, m), 'btn-sm btn-ghost', { 'aria-label': '复制模型 ' + m.name }),
                    K.btn('编辑', () => modelForm(m, m.provider), 'btn-sm btn-ghost'),
                    K.btn('删除', () => delModel(m), 'btn-sm btn-ghost', { 'aria-label': '删除模型 ' + m.name })));
        }

        function adapterSummary(pack) {
            return `${pack.name} · ${pack.version} · ${({ builtin: '内置', http: '接口', workflow: '工作流', plugin: '代码插件' })[pack.kind] || pack.kind}`;
        }

        function adapterImportForm(onImported) {
            const source = h('textarea.input.feature-text', { rows: 16, 'aria-label': '适配包内容', placeholder: '粘贴适配包 JSON，或选择本地 JSON 文件' });
            const filePicker = K.filePicker({ label: '选择适配包文件', accept: '.json,application/json', ariaLabel: '选择适配包文件' });
            const file = filePicker.input;
            const status = h('div.muted.small', { role: 'status' });
            let checked = null;
            const check = async () => {
                const candidate = JSON.parse(source.value);
                const result = await Desk.api.post('/api/models/media-adapters/validate', candidate);
                checked = result.package;
                status.textContent = '结构检查通过：' + adapterSummary(checked) + '；操作：' + Object.values(checked.operations).map(op => op.name || op.mediaType).join('、') + '。未发送生成请求。';
            };
            file.addEventListener('change', async () => {
                try {
                    if (!file.files[0]) return;
                    if (file.files[0].size > 1024 * 1024) throw new Error('适配包文件不能超过 1MB');
                    source.value = await file.files[0].text(); checked = null; status.textContent = '';
                } catch (e) { status.textContent = K.errMsg(e); }
            });
            source.addEventListener('input', () => { checked = null; status.textContent = ''; });
            modal({ title: '导入媒体适配包', body: h('div.set-form',
                h('p.muted.small', '支持接口、工作流和代码插件适配包。导入后在供应商或模型中选择；API Key 在供应商连接中单独填写。'),
                K.field('本地文件', filePicker.node), K.field('适配包 JSON', source), status),
                actions: [{ label: '取消' }, { label: '检查配置', keepOpen: true, onClick: async () => { try { await check(); } catch (e) { status.textContent = '检查失败：' + K.errMsg(e); } } },
                    { label: '导入', kind: 'primary', keepOpen: true, onClick: async close => {
                        try {
                            await check(); await Desk.api.post('/api/models/media-adapters', checked);
                            const result = await Desk.api.get('/api/models/media-adapters');
                            state.adapters = result.packages || []; state.adaptersAvailable = true;
                            close(); toast('适配包已导入，请在模型中选择使用', 'success');
                            if (onImported) onImported(checked); else await load();
                        } catch (e) { status.textContent = '导入失败：' + K.errMsg(e); }
                    } }],
            });
        }

        function adapterManager() {
            const rows = h('div.set-stack');
            const drawPackages = () => {
                rows.replaceChildren();
                if (!state.adaptersAvailable) { rows.append(h('p', '后端尚未提供媒体适配接口，请更新并重启后端。')); return; }
                for (const pack of state.adapters) {
                    rows.append(K.row({ title: pack.name, desc: adapterSummary(pack), control: h('div.row-actions',
                        K.btn('导出', async () => {
                            try {
                                const data = await Desk.api.get('/api/models/media-adapters/' + encodeURIComponent(pack.id));
                                const url = URL.createObjectURL(new Blob([JSON.stringify(data, null, 2)], { type: 'application/json' }));
                                const link = h('a', { href: url, download: pack.id + '.json' }); document.body.append(link); link.click(); link.remove(); setTimeout(() => URL.revokeObjectURL(url), 1000);
                            } catch (e) { toast(K.errMsg(e), 'error'); }
                        }, 'btn-sm'),
                        pack.kind === 'builtin' ? null : K.btn('删除', async () => {
                            try {
                                if (!await Desk.ui.confirm({ title: '删除适配包', message: `删除「${pack.name}」？被模型或供应商引用的适配包需要先解除绑定。` })) return;
                                await Desk.api.del('/api/models/media-adapters/' + encodeURIComponent(pack.id));
                                state.adapters = state.adapters.filter(item => item.id !== pack.id); drawPackages();
                            } catch (e) { toast(K.errMsg(e), 'error'); }
                        }, 'btn-sm btn-ghost')) }));
                }
            };
            drawPackages(); modal({ title: '媒体适配包', body: rows, actions: [{ label: '关闭' }, { label: '导入适配包', onClick: () => adapterImportForm() }] });
        }

        // ---------- 提供商表单 ----------
        function providerForm(p, copyOf) {
            const editing = !!p;
            const seed = p || copyOf || null;
            const preset = h('select.select', h('option', { value: '' }, '选择常用模板（可选）'),
                ...PRESETS.map((x) => h('option', { value: x.id }, x.label)));
            const name = h('input.input', { type: 'text', placeholder: '例如 openai（字母、数字、- _）', autocomplete: 'off', spellcheck: 'false', disabled: editing });
            const display = h('input.input', { type: 'text', placeholder: '可选，用于界面显示' });
            const base = h('input.input', { type: 'text', placeholder: '留空使用默认地址', spellcheck: 'false' });
            const key = h('input.input', { type: 'password', autocomplete: 'new-password', placeholder: editing ? (p.authorized ? '已配置，留空保持不变' : '尚未配置') : '可稍后设置', 'aria-label': 'API Key' });
            if (seed) { display.value = seed.displayName || ''; base.value = seed.apiBase || ''; }
            if (editing) name.value = p.name;
            else if (copyOf) name.value = suggestCopyName(copyOf.name, new Set(state.providers.map((x) => x.name)));
            preset.addEventListener('change', () => {
                const x = PRESETS.find((i) => i.id === preset.value);
                if (!x) return;
                if (!editing) name.value = x.id;
                display.value = x.label.replace(/（.*）/, '');
                base.value = x.apiBase;
            });
            const mediaDefault = h('select.select', { 'aria-label': '默认媒体适配包' }, h('option', { value: '' }, '添加模型时选择'),
                ...(state.adapters || []).map(pack => h('option', { value: pack.id }, adapterSummary(pack))));
            if (seed?.mediaAdapterId) mediaDefault.value = seed.mediaAdapterId;
            const recovery = providerRecoveryForm(seed);
            const err = h('div.set-inline-err', { hidden: true, role: 'alert' });
            const body = h('div.set-form',
                editing ? null : K.field('常用模板', preset),
                K.field('提供商标识', name, editing ? '标识创建后不可修改' : (copyOf ? '已按原名生成，可修改' : null)),
                K.field('默认媒体适配包', mediaDefault, '为此供应商添加生图或视频模型时自动选用；也可以逐模型覆盖。'),
                K.field('API Key', key, copyOf ? '复制不会带入原密钥，请重新填写。' : '仅保存在本机配置中，不会回显。'),
                K.field('API 地址', base, '填写适配包接口所用的根地址；对话兼容地址与生图/视频地址可能不同。'),
                K.details('高级', K.field('显示名称', display)),
                recovery.details,
                err);
            const m = modal({
                title: editing ? `编辑提供商：${p.name}` : (copyOf ? `复制提供商：${copyOf.name}` : '添加提供商'), body,
                actions: [
                    { label: '取消' },
                    { label: '保存', kind: 'primary', keepOpen: true, onClick: async (close) => {
                        err.hidden = true;
                        try {
                            const data = { mediaAdapterId: mediaDefault.value };
                            if (!editing) {
                                const n = name.value.trim();
                                if (!/^[a-zA-Z0-9_-]+$/.test(n)) throw new Error('提供商标识只能包含字母、数字、连字符和下划线');
                                data.name = n;
                            }
                            if (display.value.trim() || editing) data.displayName = display.value.trim();
                            if (base.value.trim()) data.apiBase = base.value.trim();
                            if (key.value.trim()) data.apiKey = key.value.trim();
                            Object.assign(data, recovery.values());
                            if (editing) await Desk.api.put('/api/providers/' + encodeURIComponent(p.name), data);
                            else await Desk.api.post('/api/providers', data);
                            key.value = '';
                            close();
                            toast(editing ? '提供商已更新' : '提供商已添加', 'success');
                            await load();
                        } catch (e) { err.textContent = K.errMsg(e); err.hidden = false; }
                    } },
                ],
            });
            return m;
        }

        async function delProvider(p) {
            const n = state.models.filter((m) => m.provider === p.name).length;
            const ok = await confirm({ title: '删除提供商', danger: true, confirmLabel: '删除',
                message: `确定删除提供商「${providerLabel(p)}」吗？${n ? `其下 ${n} 个模型会一并删除。` : ''}` });
            if (!ok) return;
            try {
                await Desk.api.del('/api/providers/' + encodeURIComponent(p.name));
                toast('提供商已删除', 'success');
                await load();
            } catch (e) { toast(K.errMsg(e), 'error', 6000); }
        }

        // ---------- 模型表单 ----------
        function modelForm(m, providerName, copyOf, initialType) {
            const editing = !!m;
            const seed = m || copyOf || null;
            const modelId = h('input.input', { type: 'text', placeholder: '服务商的模型 ID，如 gpt-4o', spellcheck: 'false' });
            const name = h('input.input', { type: 'text', placeholder: '默认取模型 ID', spellcheck: 'false', disabled: editing });
            const prov = h('select.select', ...state.providers.map((p) => h('option', { value: p.name, selected: p.name === providerName }, providerLabel(p))));
            const type = h('select.select',
                h('option', { value: 'text' }, '文本模型'),
                h('option', { value: 'image' }, '生图模型'),
                h('option', { value: 'multimodal' }, '多模态模型'),
                h('option', { value: 'video' }, '视频模型'));
            const capT2I = h('input', { type: 'checkbox' });
            const capI2I = h('input', { type: 'checkbox' });
            const imageCaps = h('div.model-capabilities',
                h('label.checkbox-option', capT2I, '文生图（t2i）'),
                h('label.checkbox-option', capI2I, '图生图（i2i）'));
            const imageProtocol = h('select.select',
                h('option', { value: 'none' }, '不使用生图协议'),
                h('option', { value: 'openai_images' }, 'OpenAI Images'),
                h('option', { value: 'volc_seedream' }, '火山方舟 Seedream'),
                h('option', { value: 'dashscope' }, '阿里云百炼（旧版 Wanx）'),
                h('option', { value: 'dashscope_mm' }, '阿里云百炼多模态'),
                h('option', { value: 'google_generate_content' }, 'Google Gemini'),
                h('option', { value: 'sd_webui' }, 'Stable Diffusion WebUI'),
                h('option', { value: 'comfyui' }, 'ComfyUI'));
            const imageCost = h('input.input', { type: 'number', min: '0', max: '1000', step: '0.0001', placeholder: '可选，单位：元/次' });
            const imageExecution = h('textarea.input.feature-text', { 'aria-label': '图片异步执行配置 JSON', placeholder: '留空表示同步执行' });
            const schemaMode = h('select.select',
                h('option', { value: 'preserve' }, '保持现有声明 / 按旧字段派生'),
                h('option', { value: 'explicit' }, '保存下面的显式 JSON 声明'),
                h('option', { value: 'clear' }, '清除显式声明，回到派生'));
            const imageParameterSchema = h('textarea.input.feature-text', { 'aria-label': '图像参数声明 JSON', placeholder: '{"protocol":"openai_images","capabilities":{...},"parameters":{...}}' });
            const videoCaps = ['t2v', 'i2v', 'r2v', 'video_edit', 'extend'].map((id) => ({ id, input: h('input', { type: 'checkbox' }) }));
            const videoCapabilities = h('div.model-capabilities', ...videoCaps.map(({ id, input }) => h('label.checkbox-option', input, id)));
            const videoProtocol = h('select.select',
                h('option', { value: 'none' }, '不使用生视频协议'),
                h('option', { value: 'dashscope_video' }, '阿里云百炼视频合成（dashscope_video）'));
            const videoCost = h('input.input', { type: 'number', min: '0', max: '1000', step: '0.0001', 'aria-label': '视频每秒成本' });
            const videoExecution = h('textarea.input.feature-text', { 'aria-label': '视频异步执行配置 JSON' });
            const videoPreset = { mode: 'async', async_task: { protocol: 'rest_json_task', submit: { method: 'POST', path: '/api/v1/services/aigc/video-generation/video-synthesis', add_headers: { 'X-DashScope-Async': 'enable' }, add_json_fields: {} }, response: { task_id_path: '$.output.task_id', pending_status_path: '$.output.task_status' }, poll: { method: 'GET', path_template: '/api/v1/tasks/{task_id}', interval_ms: 3000, timeout_ms: 600000, max_attempts: 200, pending_statuses: ['PENDING', 'RUNNING'], success_statuses: ['SUCCEEDED'], failure_statuses: ['FAILED', 'CANCELED'] }, result: { images_path: '$.output.video_url' }, extra_allowed_hosts: ['*.aliyuncs.com'], allow_insecure_http: false } };
            videoExecution.value = JSON.stringify(seed?.videoExecution || videoPreset, null, 2);
            if (seed?.imageExecution) imageExecution.value = JSON.stringify(seed.imageExecution, null, 2);
            videoCaps.forEach(({ id, input }) => { input.checked = (seed?.videoCapabilities || []).includes(id); });
            videoProtocol.value = seed?.videoProtocol || (seed?.type === 'video' ? 'dashscope_video' : 'none');
            videoCost.value = seed?.costPerSecond ?? '';
            if (seed?.imageParameterSchema && seed.imageParameterSchemaSource !== 'derived') {
                schemaMode.value = 'explicit';
                imageParameterSchema.value = JSON.stringify(seed.imageParameterSchema, null, 2);
            }
            const inputCost = h('input.input', { type: 'number', min: '0', step: 'any', value: String(seed?.inputCostPerMillion ?? 0) });
            const cachedInputCost = h('input.input', { type: 'number', min: '0', step: 'any', value: String(seed?.cachedInputCostPerMillion ?? 0) });
            const outputCost = h('input.input', { type: 'number', min: '0', step: 'any', value: String(seed?.outputCostPerMillion ?? 0) });
            const ctx = h('input.input', { type: 'number', min: '1', placeholder: '留空使用默认', dataset: { role: 'model-context' } });
            const maxOutput = h('input.input', { type: 'number', min: '1', max: '1000000', step: '1', placeholder: '留空使用系统兼容默认值', dataset: { role: 'model-max-output' } });
            const maxConcurrency = h('input.input', { type: 'number', min: '0', step: '1', placeholder: '0 表示不限制' });
            const rpmLimit = h('input.input', { type: 'number', min: '0', step: '1', placeholder: '0 表示不限制' });
            const think = K.sw(seed && seed.supportsThinking, null, { dataset: { role: 'model-thinking' } });
            const vision = K.sw(seed && seed.supportsVision, null, { dataset: { role: 'model-vision' } });
            const protocol = h('select.select',
                h('option', { value: 'CHAT_COMPLETIONS' }, 'Chat Completions（默认）'),
                h('option', { value: 'RESPONSES' }, 'Responses'));
            protocol.value = (seed && seed.chatProtocol) || 'CHAT_COMPLETIONS';
            const stateful = K.sw(!!(seed && seed.responsesStateful));
            const statefulRow = K.row({ title: '保存 Responses 响应并串联上下文', desc: '仅 Responses 协议生效，默认关闭', control: stateful });
            const syncStateful = () => { statefulRow.hidden = protocol.value !== 'RESPONSES'; };
            protocol.addEventListener('change', syncStateful);
            syncStateful();
            const unsupported = h('input.input', { type: 'text', placeholder: '例如 temperature, reasoning_effort' });
            const thinkingProtocol = h('select.select',
                h('option', { value: 'none' }, '不发送思考参数'),
                h('option', { value: 'reasoning_effort' }, 'reasoning_effort'),
                h('option', { value: 'enable_thinking' }, 'enable_thinking'),
                h('option', { value: 'thinking_object' }, 'thinking: { type: enabled }'));
            const thinkingLevels = h('input.input', { type: 'text', placeholder: '例如 low, medium, high' });
            const thinkingDefault = h('input.input', { type: 'text', placeholder: '留空使用第一个支持的档位' });
            const thinkingDisable = h('input.input', { type: 'text', placeholder: '例如 none 或 disabled' });
            // 参数模板：预置「协议 + 档位 + 默认档位 + 关闭值」整组值，避免从零手填。
            // 模板来自后端内置表（与 AI 推荐兜底同源），下拉只负责填充，不做联动绑定。
            const thinkingPresets = Array.isArray(state.thinkingPresets) ? state.thinkingPresets : [];
            const thinkingPreset = h('select.select', { 'aria-label': '思考参数模板' },
                h('option', { value: '' }, '自定义（手动填写）'),
                ...thinkingPresets.map((preset) => h('option', { value: preset.id }, preset.label)));
            const presetHint = h('div.model-preset-hint', { role: 'status', hidden: true });
            // 记录「最大输出 Token」当前值是不是模板填的：模板没有核实值时要把它清掉，
            // 免得把上一组模板的厂商上限留在表单里一起保存；用户手填的值不动。
            let presetFilledOutput = false;
            const applyPreset = (id) => {
                const preset = thinkingPresets.find((item) => item.id === id);
                if (!preset) { presetHint.replaceChildren(); presetHint.hidden = true; return; }
                think.querySelector('input').checked = preset.supportsThinking !== false;
                thinkingProtocol.value = preset.protocol || 'none';
                thinkingLevels.value = (preset.levels || []).join(', ');
                thinkingDefault.value = preset.defaultLevel || '';
                thinkingDisable.value = preset.disableValue || '';
                // 模板连输出上限一起填：否则套完思考参数还得单独去「上下文与输出」翻文档。
                const outputKnown = Number.isInteger(preset.maxOutputTokens) && preset.maxOutputTokens > 0;
                if (outputKnown) { maxOutput.value = String(preset.maxOutputTokens); presetFilledOutput = true; }
                else if (presetFilledOutput) { maxOutput.value = ''; presetFilledOutput = false; }
                const lines = [`已套用模板${preset.certain === false ? '（参数需按接入点确认）' : ''}，可继续手动调整。`];
                if (Array.isArray(preset.examples) && preset.examples.length) lines.push('适用模型：' + preset.examples.join('、'));
                lines.push(outputKnown
                    ? `已在「上下文与输出」填好最大输出 Token：${preset.maxOutputTokens.toLocaleString()}。`
                    : '该模板未收录最大输出 Token，请按接入点文档在「上下文与输出」手填。');
                if (preset.note) lines.push(preset.note);
                presetHint.replaceChildren(...lines.map((line) => h('div', line)));
                presetHint.hidden = false;
            };
            thinkingPreset.addEventListener('change', () => applyPreset(thinkingPreset.value));
            maxOutput.addEventListener('input', () => { presetFilledOutput = false; });
            const desc = h('input.input', { type: 'text', placeholder: '可选' });
            if (seed) {
                modelId.value = seed.model; type.value = seed.type || 'text'; ctx.value = seed.maxContextSize || ''; maxOutput.value = seed.maxOutputTokens || ''; desc.value = seed.description || '';
                capT2I.checked = (seed.imageCapabilities || []).includes('t2i');
                capI2I.checked = (seed.imageCapabilities || []).includes('i2i');
                imageProtocol.value = seed.imageProtocol || 'none'; imageCost.value = seed.costPerImage ?? '';
                maxConcurrency.value = seed.maxConcurrency || 0; rpmLimit.value = seed.rpmLimit || 0;
                unsupported.value = (seed.unsupportedParams || []).join(', ');
                thinkingProtocol.value = seed.thinkingProtocol || 'none';
                thinkingLevels.value = (seed.thinkingLevels || []).join(', ');
                thinkingDefault.value = seed.thinkingDefaultLevel || '';
                thinkingDisable.value = seed.thinkingDisableValue || '';
            }
            if (!seed && initialType) type.value = initialType;
            const adapterSelect = h('select.select', { 'aria-label': '媒体适配包' });
            const operationSelect = h('select.select', { 'aria-label': '适配包操作' });
            const adapterHint = h('div.muted.small', { role: 'status' });
            let selectedPack = null;
            let refreshAdapter = false;
            let firstAdapterRender = true;
            const updateOperations = (wanted) => {
                selectedPack = editing && !refreshAdapter && seed?.mediaAdapter?.id === adapterSelect.value ? seed.mediaAdapter.snapshot : (state.adapters || []).find(pack => pack.id === adapterSelect.value) || (seed?.mediaAdapter?.snapshot?.id === adapterSelect.value ? seed.mediaAdapter.snapshot : null);
                operationSelect.replaceChildren();
                for (const [id, op] of Object.entries(selectedPack?.operations || {})) {
                    if (op.mediaType === (type.value === 'video' ? 'video' : 'image')) operationSelect.append(h('option', { value: id }, op.name || id));
                }
                if (wanted && [...operationSelect.options].some(option => option.value === wanted)) operationSelect.value = wanted;
                operationSelect.hidden = !selectedPack || operationSelect.options.length < 2;
                const op = selectedPack?.operations?.[operationSelect.value];
                adapterHint.textContent = selectedPack ? `${adapterSummary(selectedPack)}；支持：${(op?.tasks || []).join('、')}。请求流程和素材限制由适配包管理。` : '保留旧版字段配置；新模型建议选择适配包。';
            };
            const updateAdapters = (preferred) => {
                const previous = preferred || adapterSelect.value;
                const target = type.value === 'video' ? 'video' : 'image';
                adapterSelect.replaceChildren(h('option', { value: '' }, '旧版配置（兼容已有模型）'));
                const packs = [...(state.adapters || [])];
                if (seed?.mediaAdapter?.snapshot && !packs.some(pack => pack.id === seed.mediaAdapter.id)) packs.push(seed.mediaAdapter.snapshot);
                packs.filter(pack => Object.values(pack.operations || {}).some(op => op.mediaType === target))
                    .forEach(pack => adapterSelect.append(h('option', { value: pack.id }, adapterSummary(pack))));
                const available = id => [...adapterSelect.options].some(option => option.value === id);
                const providerDefault = state.providers.find(provider => provider.name === prov.value)?.mediaAdapterId;
                if (previous && available(previous)) adapterSelect.value = previous;
                else if (!seed || !firstAdapterRender) adapterSelect.value = providerDefault && available(providerDefault) ? providerDefault : adapterSelect.options[1]?.value || '';
                firstAdapterRender = false;
                updateOperations(seed?.mediaAdapter?.operation);
            };
            const adapterFields = h('div.set-form', K.field('媒体适配包', adapterSelect), operationSelect,
                adapterHint, K.btn('更新绑定到已安装版本', () => { refreshAdapter = true; updateOperations(operationSelect.value); }, 'btn-sm'), K.btn('导入适配包', () => adapterImportForm(pack => { updateAdapters(pack.id); syncMediaFields(); }), 'btn-sm'));
            updateAdapters(seed?.mediaAdapter?.id);
            if (editing) name.value = m.name;
            else if (copyOf) name.value = suggestCopyName(copyOf.name, new Set(state.models.map((x) => x.name)));
            const err = h('div.set-inline-err', { hidden: true, role: 'alert' });
            let recommendation = null;
            let requestVersion = 0;
            const recommendationText = h('div', { role: 'status' });
            const recommendationSources = h('div.model-recommend-sources');
            const recommendButton = h('button.btn', { type: 'button', dataset: { role: 'model-recommend' } }, 'AI 推荐');
            const applyButton = h('button.btn', { type: 'button', hidden: true, dataset: { role: 'model-recommend-apply' } }, '应用推荐');
            const invalidateRecommendation = () => {
                requestVersion++;
                recommendation = null;
                applyButton.hidden = true;
                recommendationText.textContent = '';
                recommendationSources.replaceChildren();
                recommendButton.disabled = false;
            };
            modelId.addEventListener('input', invalidateRecommendation);
            recommendButton.addEventListener('click', async () => {
                invalidateRecommendation();
                if (!modelId.value.trim()) { recommendationText.textContent = '请先填写模型 ID。'; return; }
                const version = requestVersion;
                recommendButton.disabled = true;
                recommendationText.textContent = '正在联网搜索并生成推荐...';
                try {
                    const result = await Desk.api.post('/api/models/thinking-recommend', {
                        model: modelId.value.trim(),
                    });
                    if (version !== requestVersion) return;
                    const sources = Array.isArray(result.sources) ? result.sources : [];
                    if (result.source === 'builtin') {
                        recommendationSources.appendChild(h('div.model-recommend-origin',
                            `参数来源：内置配置表${result.matchedProfile ? `（匹配 ${result.matchedProfile}）` : ''}。点击「应用推荐」前请核对服务商接口兼容性。`));
                    } else if (result.source === 'none') {
                        recommendationSources.appendChild(h('div.model-recommend-origin',
                            '参数来源：未匹配到内置配置，也没有可用的联网推荐。'));
                    }
                    if (sources.length) {
                        recommendationSources.appendChild(h('div', '搜索来源（请核实内容与模型版本）：'));
                        sources.forEach((source) => {
                            try {
                                const url = new URL(source.url);
                                if (!['http:', 'https:'].includes(url.protocol) || url.username || url.password) return;
                                recommendationSources.appendChild(h('div', h('a', {
                                    href: url.href, target: '_blank', rel: 'noopener noreferrer',
                                    onclick: (event) => { if (window.glaDOS?.openExternal) { event.preventDefault(); window.glaDOS.openExternal(url.href); } },
                                }, source.title || url.hostname)));
                            } catch (_) { /* Ignore invalid source links. */ }
                        });
                    }
                    if (result.unknown) {
                        const suggestions = Array.isArray(result.suggestions) ? result.suggestions.filter(Boolean) : [];
                        recommendationText.textContent = (result.explanation || '内置配置表中查不到该模型信息，请手动输入参数。')
                            + (suggestions.length ? ` 内置表里有：${suggestions.join('、')}。` : '');
                        return;
                    }
                    const contextKnown = Number.isInteger(result.maxContextSize) && result.maxContextSize > 0;
                    const outputKnown = Number.isInteger(result.maxOutputTokens) && result.maxOutputTokens > 0;
                    const visionKnown = typeof result.supportsVision === 'boolean';
                    const thinking = result.certain
                        ? `${result.supportsThinking ? '支持思考' : '不支持思考'}，协议 ${result.thinkingProtocol}，档位 ${result.thinkingLevels.join(', ') || '无'}，默认 ${result.thinkingDefaultLevel || '无'}，关闭值 ${result.thinkingDisableValue || '未确定'}`
                        : '无法确定';
                    const origin = result.source === 'builtin' ? '（来自内置配置表）' : '';
                    recommendationText.textContent = `${origin}思考：${thinking}；上下文：${contextKnown ? result.maxContextSize.toLocaleString() + ' tokens' : '无法确定'}；最大输出：${outputKnown ? result.maxOutputTokens.toLocaleString() + ' tokens' : '无法确定'}；识图：${visionKnown ? (result.supportsVision ? '支持' : '不支持') : '无法确定'}。${result.explanation || ''} 请核实服务商接口兼容性。`;
                    if (result.certain || contextKnown || outputKnown || visionKnown) {
                        recommendation = result;
                        applyButton.hidden = false;
                    }
                } catch (e) {
                    if (version === requestVersion) recommendationText.textContent = '推荐失败：' + K.errMsg(e) + '。可手动配置。';
                } finally {
                    if (version === requestVersion) recommendButton.disabled = false;
                }
            });
            applyButton.addEventListener('click', () => {
                if (!recommendation) return;
                if (recommendation.certain) {
                    think.querySelector('input').checked = recommendation.supportsThinking;
                    thinkingProtocol.value = recommendation.thinkingProtocol;
                    thinkingLevels.value = recommendation.thinkingLevels.join(', ');
                    thinkingDefault.value = recommendation.thinkingDefaultLevel;
                    thinkingDisable.value = recommendation.thinkingDisableValue;
                }
                if (Number.isInteger(recommendation.maxContextSize) && recommendation.maxContextSize > 0) ctx.value = String(recommendation.maxContextSize);
                if (Number.isInteger(recommendation.maxOutputTokens) && recommendation.maxOutputTokens > 0) {
                    maxOutput.value = String(recommendation.maxOutputTokens);
                    presetFilledOutput = true;
                }
                if (typeof recommendation.supportsVision === 'boolean') vision.querySelector('input').checked = recommendation.supportsVision;
                recommendationText.textContent = '推荐已应用到当前表单，保存后生效。请核实服务商接口兼容性。';
                recommendation = null;
                applyButton.hidden = true;
            });
            const tokenCosts = h('div.set-form',
                K.field('输入成本（元 / 百万 Token）', inputCost),
                K.field('缓存命中成本（元 / 百万 Token）', cachedInputCost),
                K.field('输出成本（元 / 百万 Token）', outputCost));
            const hasTextCapability = () => type.value === 'text' || type.value === 'multimodal';
            const syncTokenCosts = () => { tokenCosts.hidden = !hasTextCapability(); };
            type.addEventListener('change', syncTokenCosts);
            syncTokenCosts();
            const body = h('div.set-form',
                h('section.model-form-section', h('h3.model-form-section-title', '模型身份'),
                    K.field('模型 ID', modelId),
                    h('div.model-recommend', { dataset: { role: 'chat-only' } }, h('div', recommendButton, ' ', applyButton),
                        h('div.muted.small', '联网搜索使用已配置的搜索服务和对话模型，可能产生费用；AI 推荐不可用时自动回退到内置模型参数表，查不到会明确提示手动填写。'), recommendationText, recommendationSources),
                    K.field('名称标识', name, '在界面与配置中引用该模型的名称；留空自动取模型 ID。'),
                    K.field('模型类型', type), K.field('所属提供商', prov), K.field('描述', desc)),
                h('section.model-form-section', { dataset: { role: 'chat-only' } }, h('h3.model-form-section-title', '对话接口'),
                    K.field('聊天协议', protocol), statefulRow,
                    K.field('屏蔽参数（逗号分隔）', unsupported)),
                h('section.model-form-section', { dataset: { role: 'chat-only' } }, h('h3.model-form-section-title', '模型能力'),
                    K.row({ title: '支持识图', control: vision }),
                    K.details('思考参数',
                        thinkingPresets.length ? K.field('参数模板', thinkingPreset,
                            '选中后自动填好协议、档位、默认档位与关闭值，可再手动微调；模板数据由后端内置表提供。') : null,
                        thinkingPresets.length ? presetHint : null,
                        K.row({ title: '支持思考', control: think }),
                        K.field('思考请求协议', thinkingProtocol), K.field('思考档位', thinkingLevels),
                        K.field('默认思考档位', thinkingDefault), K.field('关闭思考时发送的值', thinkingDisable))),
                h('section.model-form-section', { dataset: { role: 'chat-only' } }, h('h3.model-form-section-title', '上下文与输出'),
                    K.field('上下文长度（token）', ctx),
                    K.field('最大输出 Token', maxOutput, '单次请求允许该模型生成的最大 Token；AI 推荐与参数模板会自动填好已核实的上限，填不出来时请按接入点文档手填。留空兼容旧的系统默认值。')),
                h('section.model-form-section', { dataset: { role: 'chat-only' } }, h('h3.model-form-section-title', '计费与限流'),
                    tokenCosts, K.field('最大并发数', maxConcurrency), K.field('RPM 限制', rpmLimit)),
                h('section.model-form-section', { dataset: { role: 'media' } }, h('h3.model-form-section-title', '媒体能力与适配'), adapterFields,
                    h('div', { dataset: { role: 'legacy-image' } }, K.details('图像能力', K.field('图像能力', imageCaps), K.field('生图协议', imageProtocol),
                        K.field('单张成本（元/次）', imageCost, '可选；用于展示成本统计。'), K.field('图片异步执行配置 JSON', imageExecution),
                        K.field('能力与参数声明', schemaMode), K.field('图像参数声明 JSON', imageParameterSchema, '可选；用于声明批量、参考图和参数能力。留空时由旧字段派生。'))),
                    h('div', { dataset: { role: 'legacy-video' } }, K.details('视频能力', K.field('视频能力', videoCapabilities), K.field('视频协议', videoProtocol),
                        K.field('视频每秒成本', videoCost), K.field('视频异步执行配置 JSON', videoExecution))),
                    h('div', { dataset: { role: 'adapter-cost' } }, K.field('单张成本（元/次）', h('input.input', { type: 'number', min: '0', step: 'any', value: String(seed?.costPerImage ?? ''), 'aria-label': '适配模型图片成本', oninput: event => { imageCost.value = event.target.value; } })),
                        K.field('视频每秒成本', h('input.input', { type: 'number', min: '0', step: 'any', value: String(seed?.costPerSecond ?? ''), 'aria-label': '适配模型视频成本', oninput: event => { videoCost.value = event.target.value; } })))),
                err);
            const syncMediaFields = () => {
                const media = ['image', 'multimodal', 'video'].includes(type.value);
                adapterFields.hidden = !media;
                body.querySelector('[data-role="media"]').hidden = !media;
                body.querySelectorAll('[data-role="chat-only"]').forEach(element => { element.hidden = !hasTextCapability(); });
                body.querySelector('[data-role="legacy-image"]').hidden = !['image', 'multimodal'].includes(type.value) || !!adapterSelect.value;
                body.querySelector('[data-role="legacy-video"]').hidden = type.value !== 'video' || !!adapterSelect.value;
                body.querySelector('[data-role="adapter-cost"]').hidden = !media || !adapterSelect.value;
            };
            type.addEventListener('change', () => { updateAdapters(); syncMediaFields(); });
            prov.addEventListener('change', () => { updateAdapters(state.providers.find(provider => provider.name === prov.value)?.mediaAdapterId); syncMediaFields(); });
            adapterSelect.addEventListener('change', () => { refreshAdapter = false; updateOperations(); syncMediaFields(); });
            operationSelect.addEventListener('change', () => { const value = operationSelect.value; updateOperations(value); });
            operationSelect.addEventListener('change', () => { updateOperations(operationSelect.value); });
            syncMediaFields();
            modal({
                title: editing ? `编辑模型：${m.name}` : (copyOf ? `复制模型：${copyOf.name}` : '添加模型'), body,
                actions: [
                    { label: '取消' },
                    { label: '保存', kind: 'primary', keepOpen: true, onClick: async (close) => {
                        err.hidden = true;
                        try {
                            const mid = modelId.value.trim();
                            if (!mid) throw new Error('请填写模型 ID');
                            if (hasTextCapability() && [inputCost, cachedInputCost, outputCost].some((el) => el.value === '' || !Number.isFinite(Number(el.value)) || Number(el.value) < 0)) throw new Error('Token 单价必须为非负数字');
                            const selectedType = type.value;
                            const capabilities = [];
                            if (capT2I.checked) capabilities.push('t2i');
                            if (capI2I.checked) capabilities.push('i2i');
                            if (!adapterSelect.value && (selectedType === 'image' || selectedType === 'multimodal') && (!capabilities.length || imageProtocol.value === 'none')) {
                                throw new Error('生图模型至少选择一项图像能力，并选择生图协议');
                            }
                            const data = {
                                model: mid, provider: prov.value, description: desc.value.trim(),
                                type: selectedType,
                                imageCapabilities: selectedType === 'video' ? [] : capabilities,
                                imageProtocol: ['text', 'video'].includes(selectedType) ? 'none' : imageProtocol.value,
                                supportsThinking: think.querySelector('input').checked,
                                supportsVision: vision.querySelector('input').checked,
                                chatProtocol: protocol.value,
                                responsesStateful: protocol.value === 'RESPONSES' && stateful.querySelector('input').checked,
                                unsupportedParams: unsupported.value.split(',').map((value) => value.trim()).filter(Boolean),
                                thinkingProtocol: thinkingProtocol.value,
                                thinkingLevels: thinkingLevels.value.split(',').map((value) => value.trim()).filter(Boolean),
                                thinkingDefaultLevel: thinkingDefault.value.trim(),
                                thinkingDisableValue: thinkingDisable.value.trim(),
                                maxConcurrency: Math.max(0, Number(maxConcurrency.value) || 0),
                                rpmLimit: Math.max(0, Number(rpmLimit.value) || 0),
                            };
                            const parseExecution = (input, label) => {
                                try { const value = JSON.parse(input.value); if (!value || Array.isArray(value) || typeof value !== 'object') throw new Error(); return value; }
                                catch (_) { throw new Error(label + '必须是有效的 JSON 对象'); }
                            };
                            if (!adapterSelect.value && ['image', 'multimodal'].includes(selectedType)) data.imageExecution = imageExecution.value.trim() ? parseExecution(imageExecution, '图片异步执行配置') : null;
                            if (!adapterSelect.value && ['image', 'multimodal'].includes(selectedType)) {
                                if (schemaMode.value === 'clear') data.imageParameterSchema = null;
                                else if (schemaMode.value === 'explicit') {
                                    if (!imageParameterSchema.value.trim()) throw new Error('图像参数声明 JSON 不能为空');
                                    data.imageParameterSchema = parseExecution(imageParameterSchema, '图像参数声明');
                                }
                            }
                            if (selectedType === 'video' && !adapterSelect.value) {
                                data.videoCapabilities = videoCaps.filter(({ input }) => input.checked).map(({ id }) => id);
                                if (!data.videoCapabilities.length) throw new Error('请至少选择一项视频能力');
                                if (videoProtocol.value === 'none') throw new Error('请选择生视频协议');
                                data.videoProtocol = videoProtocol.value;
                                data.videoExecution = parseExecution(videoExecution, '视频异步执行配置');
                                if (videoCost.value !== '') {
                                    const cost = Number(videoCost.value);
                                    if (!Number.isFinite(cost) || cost < 0 || cost > 1000) throw new Error('视频每秒成本必须在 0 到 1000 之间');
                                    data.costPerSecond = cost;
                                }
                            }
                            if (['image', 'multimodal', 'video'].includes(selectedType) && adapterSelect.value) {
                                data.mediaAdapter = { id: adapterSelect.value, operation: operationSelect.value };
                                if (refreshAdapter) data.refreshMediaAdapter = true;
                                if (selectedType === 'video' && videoCost.value !== '') data.costPerSecond = Number(videoCost.value);
                            } else if (seed?.mediaAdapter) data.mediaAdapter = null;
                            if (hasTextCapability()) Object.assign(data, {
                                inputCostPerMillion: Number(inputCost.value), cachedInputCostPerMillion: Number(cachedInputCost.value), outputCostPerMillion: Number(outputCost.value),
                            });
                            if (imageCost.value !== '') data.costPerImage = Math.max(0, Math.min(1000, Number(imageCost.value) || 0));
                            if (ctx.value) data.maxContextSize = Number(ctx.value);
                            data.maxOutputTokens = maxOutput.value ? Number(maxOutput.value) : null;
                            if (editing) await Desk.api.put('/api/models/' + encodeURIComponent(m.name), data);
                            else {
                                data.name = name.value.trim() || safeName(mid);
                                if (!/^[a-zA-Z0-9._-]+$/.test(data.name)) throw new Error('名称标识只能包含字母、数字、连字符、下划线和点号');
                                await Desk.api.post('/api/models', data);
                            }
                            if (hasTextCapability()) {
                                let saved;
                                try {
                                    const models = await Desk.api.get('/api/models');
                                    saved = Array.isArray(models) && models.find((item) => item.name === (editing ? m.name : data.name));
                                } catch (_) {
                                    throw new Error('请求已提交，但无法核对模型成本是否保存；请刷新后检查。');
                                }
                                if (!saved || ['inputCostPerMillion', 'cachedInputCostPerMillion', 'outputCostPerMillion']
                                    .some((key) => saved[key] == null || Number(saved[key]) !== data[key])) {
                                    throw new Error('模型成本未能确认保存。后端可能版本过旧或尚未重启，请更新并重启后端后重试。');
                                }
                            }
                            close();
                            toast(editing ? '模型已更新' : '模型已添加', 'success');
                            await load();
                        } catch (e) { err.textContent = K.errMsg(e); err.hidden = false; }
                    } },
                ],
            });
        }

        async function delModel(m) {
            const ok = await confirm({ title: '删除模型', danger: true, confirmLabel: '删除', message: `确定删除模型「${m.name}」吗？` });
            if (!ok) return;
            try {
                await Desk.api.del('/api/models/' + encodeURIComponent(m.name));
                toast('模型已删除', 'success');
                await load();
            } catch (e) {
                const data = e && e.data;
                if (!data || data.requiresConfirmation !== true) {
                    toast(K.errMsg(e), 'error', 6000);
                    return;
                }
                const references = Array.isArray(data.references) ? data.references : [];
                const usage = references.map((item) => `${item.label || '配置项'}：${item.modelName || m.name}`).join('\n');
                const cleanupMessage = [
                    `模型「${m.name}」仍被以下位置引用：`,
                    usage || '配置引用',
                    '',
                    data.cleanupPlan || '确认后将清理这些引用并删除模型。',
                    '',
                    '此操作无法撤销，是否继续？',
                ].join('\n');
                const cleanupConfirmed = await confirm({
                    title: '确认清理引用并删除',
                    message: cleanupMessage,
                    confirmLabel: '清理并删除',
                    cancelLabel: '取消',
                    danger: true,
                });
                if (!cleanupConfirmed) return;
                try {
                    const query = '?confirm=true';
                    const result = await Desk.api.del('/api/models/' + encodeURIComponent(m.name) + query);
                    const replacement = result && result.mainModelReplacement;
                    toast(replacement
                        ? `模型已删除，主对话模型已切换为「${replacement}」`
                        : '模型已删除，引用已清理', 'success');
                    await load();
                } catch (retryError) {
                    toast(K.errMsg(retryError), 'error', 6000);
                }
            }
        }

        const offImport = Desk.bus.on('config:imported', load);
        load();
        return () => { hideModelTip(); offImport(); };
    }

    Desk.settings.register({ id: 'model', title: '模型', icon: 'cpu', order: 10, render });
})();
