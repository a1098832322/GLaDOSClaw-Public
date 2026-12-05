// 知识库：双轨（本地索引为默认、向量库为高级），复用 2.6.x 的向量库描述符、
// 稳定文档身份与检索/同步检查 API。两条轨在界面上分成两个 Tab，各自新建、各自检索；
// 本地轨不需要任何外部配置，因此不与向量配置共用同一个入口。
(function () {
    const Desk = window.Desk;
    const { h, replace, toast, fmt } = Desk.ui;
    const K = Desk.setk;
    const API = '/api/knowledge-base';
    const TABS = [
        { id: 'local', title: '本地知识库', hint: '零配置，按关键词匹配，断网也能用' },
        { id: 'vector', title: '向量知识库', hint: '需配置向量库与向量化模型，按语义相似度召回' },
    ];
    let host, headerTools, dropOverlay, state = {}, generation = 0, focusEmbedding = false, activeTab = 'local';
    // 当前详情区的本地导入函数：拖放和页头「导入文件」都落到这里，不再开一层弹窗。
    let localIngest = null;
    // 两轨各有自己的选中项：切 Tab 时不该让另一轨的库名留在详情区。
    const selected = { local: '', vector: '' };
    function button(label, action, cls, attrs) {
        return K.btn(label, async (event) => {
            const btn = event.currentTarget; btn.disabled = true;
            try { await action(); } catch (err) { toast(K.errMsg(err), 'error', 6000); }
            finally { btn.disabled = false; }
        }, cls, attrs);
    }
    function input(label, value, attrs = {}) {
        const el = h('input.input', Object.assign({ 'aria-label': label }, attrs)); el.value = value == null ? '' : String(value); return el;
    }
    function basePath(id) { return API + '/bases/' + encodeURIComponent(id); }
    function requireValid(container) {
        const fields = [...container.querySelectorAll('input,select,textarea')];
        const bad = fields.find((field) => !field.checkValidity());
        if (bad) { bad.reportValidity(); return false; }
        return true;
    }
    function formModal(title, build) {
        let closed = false, cleanup = () => {};
        const body = h('div.feature-stack');
        const error = h('div.error-box', { role: 'alert', hidden: true });
        const modal = Desk.ui.modal({ title, body, wide: true, actions: [{ label: '关闭' }], onClose: () => { closed = true; body.querySelectorAll('textarea,input').forEach((el) => { el.value = ''; }); cleanup(); } });
        const handle = { body, error, close: modal.close, onClose: (fn) => { cleanup = fn; }, alive: () => !closed, fail(err) { if (!closed) { error.textContent = K.errMsg(err); error.hidden = false; } } };
        build(handle); return handle;
    }
    /**
     * 拖入的文件。Electron 里拖文件夹时 dataTransfer.files 只给出目录空壳，必须走
     * webkitGetAsEntry 逐层读；读到的文件补一条相对路径，入库时按目录结构区分同名文件。
     */
    async function droppedFiles(transfer) {
        const entries = Array.from(transfer.items || [])
            .map((item) => (item.kind === 'file' && item.webkitGetAsEntry ? item.webkitGetAsEntry() : null))
            .filter(Boolean);
        if (!entries.length) return Array.from(transfer.files || []);
        const readBatch = (reader) => new Promise((resolve, reject) => reader.readEntries(resolve, reject));
        const out = [];
        async function walk(entry, prefix) {
            if (entry.isFile) {
                const file = await new Promise((resolve, reject) => entry.file(resolve, reject));
                const path = prefix + file.name;
                if (path !== file.name) {
                    try { Object.defineProperty(file, 'webkitRelativePath', { value: path }); } catch (err) { /* 只读时退回文件名 */ }
                }
                out.push(file);
                return;
            }
            const reader = entry.createReader();
            for (;;) {
                const batch = await readBatch(reader);
                if (!batch.length) return;
                for (const child of batch) await walk(child, prefix + entry.name + '/');
            }
        }
        for (const entry of entries) {
            try { await walk(entry, ''); } catch (err) { /* 单个条目读不到就跳过，不让整次拖放失败 */ }
        }
        return out;
    }
    /** 粘贴文本入库：一次请求，失败信息直接抛给调用方决定怎么展示。 */
    async function submitText(id, title, text) {
        if (!text.trim()) throw new Error('请粘贴文档正文');
        const payload = { title: title.trim(), text };
        if (new TextEncoder().encode(JSON.stringify(payload)).length > 1024 * 1024) throw new Error('正文过长，请拆分后入库');
        const result = await Desk.api.post(basePath(id) + '/ingest', payload);
        if (result.success === false || result.status === 'partial') throw new Error(result.message || '部分入库失败，请运行一致性检查');
        return result;
    }
    /** 拖放与「导入文件」「导入文件夹」共用：只认文本，其余给一句提示而不是静默丢弃。 */
    function docFiles(files) {
        return (files || []).filter((file) => /\.(md|markdown|txt)$/i.test((file && file.name) || ''));
    }
    function pickDocFiles({ directory = false, onPick }) {
        const input = h('input', { type: 'file', multiple: true, webkitdirectory: directory || null, accept: directory ? null : '.md,.markdown,.txt' });
        const done = () => input.remove();
        input.addEventListener('change', () => { const files = Array.from(input.files || []); done(); onPick(files); });
        input.addEventListener('cancel', done);
        document.body.appendChild(input); input.click();
    }
    /**
     * 本地轨的默认来源范围：复用已有的，没有就自动发一个。
     * 复用是必需的——scopeId 参与 documentId，每次换新的会让同一文件重复入库、丢掉"内容未变化"。
     */
    /** 默认来源范围与工作空间、Agent 活动的导入菜单共用同一套约定（见 core/kb-menu.js）。 */
    function defaultScope(id) { return Desk.kb.scopeFor(id); }
    /** 拖文件夹进来时用顶层目录名做知识库默认名，能省掉唯一一次输入。 */
    function folderNameOf(files) {
        const path = (files[0] && files[0].webkitRelativePath) || '';
        const parts = path.split('/');
        return parts.length > 1 ? parts[0] : '';
    }
    /** 拖放与「导入文件」共用一条路径：本地轨落到当前知识库，还没有知识库就先新建。 */
    function acceptFiles(files) {
        if (!state.status || !state.status.usable) return;
        const list = docFiles(files);
        if (!list.length) { toast('只支持 .md、.markdown、.txt 文件', 'warning'); return; }
        if (!selected.local) { createBase('local', list, folderNameOf(list)); return; }
        if (localIngest) { localIngest(list); return; }
        ingest(selected.local, 'local', list);
    }
    function bindDrop(root) {
        dropOverlay = h('div.kb-drop', { hidden: true }, h('span', { html: Desk.icon('upload') }), h('div.kb-drop-text', '松开以导入文档'));
        const dropText = dropOverlay.lastChild;
        const canDrop = () => activeTab === 'local' && !!state.status && state.status.usable;
        const hasFiles = (event) => event.dataTransfer && Array.from(event.dataTransfer.types || []).includes('Files');
        let depth = 0;
        root.addEventListener('dragenter', (event) => {
            if (!hasFiles(event)) return;
            // 无论哪条轨都拦下默认行为：掉到窗口里的文件不该把页面导航走。
            event.preventDefault();
            if (!canDrop()) return;
            depth++;
            dropText.textContent = selected.local ? `松开以导入到「${selected.local}」` : '松开以新建本地知识库并导入';
            dropOverlay.hidden = false;
        });
        root.addEventListener('dragover', (event) => {
            if (!hasFiles(event)) return;
            event.preventDefault(); event.dataTransfer.dropEffect = canDrop() ? 'copy' : 'none';
        });
        root.addEventListener('dragleave', (event) => {
            if (!hasFiles(event) || !canDrop()) return;
            depth = Math.max(0, depth - 1); if (!depth) dropOverlay.hidden = true;
        });
        root.addEventListener('drop', async (event) => {
            if (!hasFiles(event)) return;
            event.preventDefault(); event.stopPropagation(); depth = 0; dropOverlay.hidden = true;
            if (!canDrop()) {
                // 向量轨入库要先算向量、有 token 成本，不接裸拖放；说清楚而不是静默吞掉。
                if (activeTab === 'vector') toast('拖放导入只支持本地知识库', 'info');
                return;
            }
            const files = await droppedFiles(event.dataTransfer);
            if (files.length) acceptFiles(files); else toast('没有读到可导入的文件', 'warning');
        });
    }
    /** 某条轨上的知识库；旧条目没有 backend 字段时按 vector 处理，与后端缺省一致。 */
    function basesOf(backend) {
        return (state.bases || []).filter((base) => (base.backend === 'vector' ? 'vector' : 'local') === backend);
    }
    async function load() {
        if (!host) return;
        const current = ++generation;
        replace(host, Desk.ui.loading('正在加载知识库…'));
        try {
            const [status, types, store, embedding, sync] = await Promise.all([
                Desk.api.get(API + '/status'), Desk.api.get(API + '/store/types'), Desk.api.get(API + '/store'), Desk.api.get(API + '/embedding'), Desk.api.get(API + '/sync-check'),
            ]);
            let bases = [], basesError = null;
            if (status.usable) { try { bases = await Desk.api.get(API + '/bases'); } catch (err) { basesError = err; } }
            if (current !== generation) return;
            state = { status, types, store, embedding, sync, bases, basesError };
            TABS.forEach((tab) => {
                const list = basesOf(tab.id);
                if (!list.some((base) => base.kbId === selected[tab.id])) selected[tab.id] = list[0] ? list[0].kbId : '';
            });
            draw();
        } catch (err) {
            if (current !== generation) return;
            replace(host, Desk.ui.errorBox(K.errMsg(err, '知识库加载失败')), button('重试', load));
        }
    }
    /**
     * 左栏的「N 个文件」来自列表快照。导入、粘贴、删文档都不会重画整页——重画会把进度面板
     * 和滚动位置一起丢掉——所以单独拉一次 /bases 把数字贴回 DOM。
     * 少了这一步，用户导完 14 个文件看到左栏还写着「1 个文件」，会以为没成功。
     */
    async function refreshCounts() {
        try {
            const bases = await Desk.api.get(API + '/bases');
            if (!Array.isArray(bases) || !host) return;
            const counts = new Map(bases.map((base) => [base.kbId, base.documentCount]));
            // 同步回快照：下次切 Tab / 重绘时不能又退回旧数字。
            (state.bases || []).forEach((base) => {
                if (counts.has(base.kbId)) base.documentCount = counts.get(base.kbId);
            });
            host.querySelectorAll('[data-kb-count]').forEach((el) => {
                const value = counts.get(el.dataset.kbCount);
                if (value != null) el.textContent = `${value} 个文件`;
            });
        } catch (err) { /* 计数只是便利信息：取不到就留旧值，下次进页面会自动纠正 */ }
    }
    function draw() {
        const ready = state.status;
        const bases = basesOf(activeTab);
        // Tab 本身就是这一屏的区块标题，不再另起一个同字号 h2（否则与详情标题同级）。
        const canCreate = activeTab === 'local' || ready.vectorReady;
        const create = canCreate && bases.length
            ? button('新建知识库', () => createBase(activeTab), 'btn-primary')
            : null;
        // 连接凭据的加密导出/导入只对向量轨有意义；本地索引没有任何外部连接可迁移。
        // 本地轨的导入入口在知识库详情里（页头再放一个就重复了；空态另说）。
        const tools = [];
        if (ready.usable && activeTab === 'vector') {
            tools.push(button('加密导出连接', () => Desk.share.exportConfig({ knowledgeBase: true })), button('导入配置', () => Desk.share.importConfig()));
        }
        if (create) tools.push(create);
        replace(headerTools, ...tools);
        const tabsEl = h('div.tabs', { role: 'tablist', 'aria-label': '知识库类型' },
            ...TABS.map((tab) => {
                const btn = h('button.tab', {
                    type: 'button', role: 'tab', dataset: { tab: tab.id },
                    'aria-selected': String(activeTab === tab.id),
                    onclick: () => { if (activeTab !== tab.id) { activeTab = tab.id; draw(); } },
                }, h('span.kb-tab-title', tab.title), h('span.kb-tab-count', String(basesOf(tab.id).length)));
                // 本地 / 向量双轨是 beta.10 之后新增的菜单，Tab 标题上挂 BETA 标记。
                Desk.ui.markBeta(btn.querySelector('.kb-tab-title'), { title: `「${tab.title}」双轨为测试版功能` });
                return btn;
            }));
        const hint = (TABS.find((tab) => tab.id === activeTab) || TABS[0]).hint;
        const pane = h('div.kb-pane');
        replace(host, h('div.kb-tabbar', tabsEl, h('p.small.muted.kb-tab-hint', hint)), pane);
        if (!ready.usable) {
            replace(pane, h('p.notice.warning', '知识库功能已在配置中关闭，开启后才能使用本地索引与向量检索。'));
            return;
        }
        if (activeTab === 'local') renderLocalPane(pane); else renderVectorPane(pane);
    }
    function renderLocalPane(pane) {
        const errorBox = state.basesError ? Desk.ui.errorBox(K.errMsg(state.basesError, '无法加载知识库列表')) : null;
        if (!basesOf('local').length) {
            // 空态整行铺开，不留下一个空左栏；主按钮只在空态里出现一次。
            replace(pane, errorBox, Desk.ui.empty({
                icon: 'folder', title: '还没有本地知识库',
                desc: '把 Markdown 或 TXT 文件拖到这里，会新建一个知识库并直接建索引；整份文件夹也可以。全程不需要联网。',
                action: h('div.feature-actions.kb-empty-actions',
                    button('新建本地知识库', () => createBase('local'), 'btn-primary'),
                    button('导入文件', () => pickDocFiles({ onPick: acceptFiles }))),
            }));
            return;
        }
        const list = h('div.kb-bases', { 'aria-label': '本地知识库列表' });
        const content = h('div.kb-panel.feature-stack');
        replace(pane, errorBox, h('div.kb-layout', list, content));
        fillBaseList(list, content, 'local');
    }
    function renderVectorPane(pane) {
        const ready = state.status;
        const status = h('div.kb-status', { role: 'status' },
            h('span.kb-status-item', { class: ready.storeConfigured ? 'ready' : '' },
                '向量库：' + (ready.storeConfigured ? '已配置' : '未配置')),
            h('span.kb-status-item', { class: ready.embeddingConfigured ? 'ready' : '' },
                '向量化模型：' + (ready.embeddingConfigured ? '已配置' : '未配置')));
        // 认领已有集合属于"连接层"的操作，和连接配置放在一起，不占用列表区首屏。
        const discover = button('发现已有集合', discoverBases, '', { disabled: !ready.storeConfigured || !descriptor().capabilities?.discover });
        const config = h('details.kb-panel.kb-config', h('summary', '连接与向量化配置'),
            h('div.kb-config-grid', storeForm(!ready.vectorReady), embeddingForm()),
            h('div.kb-config-footer', h('p.muted.small', '向量库里已有的集合可以直接认领为知识库，不会复制其中的文档。'), discover));
        config.open = !ready.vectorReady || focusEmbedding;
        const errorBox = state.basesError ? Desk.ui.errorBox(K.errMsg(state.basesError, '无法加载知识库列表')) : null;
        if (!ready.vectorReady) {
            // 未就绪时不列空列表：先让用户看清缺什么、在这里配完，语义检索才谈得上可用。
            replace(pane, status,
                h('p.notice', '语义检索尚未启用：需要连接一个向量库，并配置向量化模型（OpenAI 兼容接口）。'
                    + '完成后即可新建向量知识库；本地知识库不受影响。'),
                config);
            focusVectorConfig(config);
            return;
        }
        if (!basesOf('vector').length) {
            replace(pane, status, config, errorBox, Desk.ui.empty({
                icon: 'folder', title: '还没有向量知识库',
                desc: '新建后导入文档会调用向量化模型生成向量，检索时按语义相似度召回。',
                action: button('新建向量知识库', () => createBase('vector'), 'btn-primary'),
            }), syncPanel());
            focusVectorConfig(config);
            return;
        }
        const list = h('div.kb-bases', { 'aria-label': '向量知识库列表' });
        const content = h('div.kb-panel.feature-stack');
        replace(pane, status, config, errorBox, h('div.kb-layout', list, content), syncPanel());
        fillBaseList(list, content, 'vector');
        focusVectorConfig(config);
    }
    function focusVectorConfig(config) {
        if (!focusEmbedding) return;
        focusEmbedding = false;
        const model = config.querySelector('[aria-label="向量化模型名称"]');
        if (model) { model.scrollIntoView({ block: 'center' }); model.focus({ preventScroll: true }); }
    }
    /** 填充左栏列表与右栏详情；调用方已保证该轨至少有一个知识库。 */
    function fillBaseList(listEl, contentEl, backend) {
        const bases = basesOf(backend);
        if (!bases.length) return;
        if (!bases.some((base) => base.kbId === selected[backend])) selected[backend] = bases[0].kbId;
        bases.forEach((base) => {
            listEl.appendChild(h('button.kb-base', {
                type: 'button', dataset: { kb: base.kbId },
                'aria-pressed': String(selected[backend] === base.kbId),
                onclick: () => {
                    selected[backend] = base.kbId;
                    listEl.querySelectorAll('.kb-base').forEach((el) => el.setAttribute('aria-pressed', String(el.dataset.kb === base.kbId)));
                    showBase(contentEl, base.kbId, backend);
                },
            }, h('span', base.kbId),
                h('span.small.muted', { dataset: { kbCount: base.kbId } }, `${base.documentCount ?? '—'} 个文件`)));
        });
        showBase(contentEl, selected[backend], backend);
    }
    function descriptor(type = state.store.type) { return state.types.find((item) => item.type === type) || { fields: [], capabilities: {} }; }
    /**
     * 向量库连接表单。{@code primary} 只在未就绪时给「保存向量库」加主按钮样式：
     * 那一屏没有别的主动作（新建按钮被隐藏），保存配置就是用户该做的事。
     * 已就绪时主按钮留给 Tab 行的「新建知识库」，避免同屏出现多个实心按钮。
     */
    function storeForm(primary = false) {
        const form = h('section.feature-stack');
        const type = h('select.select', { 'aria-label': '向量库类型' }, state.types.map((item) => h('option', { value: item.type }, item.displayName || item.type))); type.value = state.store.type;
        const fields = h('div.feature-stack'); let controls = [];
        const result = h('p.small', { role: 'status' });
        function renderFields() {
            const desc = descriptor(type.value);
            controls = desc.fields.map((field) => {
                const current = type.value === state.store.type ? (field.key.startsWith('options.') ? (state.store.options || {})[field.key.slice(8)] : state.store[field.key]) : undefined;
                const value = current ?? field.defaultValue ?? '';
                let el;
                if (field.kind === 'SELECT') {
                    el = h('select.select', { 'aria-label': field.label, required: !!field.required }, (field.choices || []).map((choice) => h('option', { value: choice }, choice))); el.value = value;
                } else el = input(field.label, value, { type: field.kind === 'SECRET' ? 'password' : field.kind === 'URL' ? 'url' : field.kind === 'NUMBER' ? 'number' : 'text', required: !!field.required, autocomplete: 'off' });
                return { key: field.key, el, node: K.field(field.label + (field.required ? ' *' : ''), el, field.help) };
            });
            replace(fields, ...controls.map((c) => c.node), desc.capabilities.readAfterWrite === false ? h('p.notice', '此服务写入后可能需要等待一段时间才能检索到文档。') : null);
        }
        type.addEventListener('change', renderFields); renderFields();
        function values() {
            const draft = { type: type.value, options: {} };
            controls.forEach(({ key, el }) => { if (key.startsWith('options.')) draft.options[key.slice(8)] = el.value; else draft[key] = el.value; });
            return draft;
        }
        form.append(h('h3', '向量库连接'), K.field('类型', type), fields,
            h('div.feature-actions', button('测试连接', async () => {
                if (!requireValid(form)) return;
                const probe = await Desk.api.post(API + '/store/test', values());
                result.textContent = probe.success ? `连接成功（${probe.elapsedMs ?? 0} ms）` : '连接失败：' + (probe.error || '请检查配置'); result.className = probe.success ? 'small' : 'small feature-error';
            }), button('保存向量库', async () => {
                if (!requireValid(form)) return;
                const draft = values();
                if (state.store.configured && (draft.type !== state.store.type || draft.url !== state.store.url)) {
                    if (!await Desk.ui.confirm({ title: '切换向量库连接', message: '切换后会重新加载该连接对应的知识库。原连接中的文档会保留。', confirmLabel: '切换并保存' })) return;
                }
                const saved = await Desk.api.put(API + '/store', draft);
                toast(saved.usable === false ? '连接已保存，但服务未就绪，请测试连接' : '向量库连接已保存', saved.usable === false ? 'warning' : 'success'); await load();
            }, primary ? 'btn-primary' : '')), result);
        return form;
    }
    function embeddingForm() {
        const value = state.embedding;
        const baseUrl = input('向量化服务地址', value.baseUrl, { type: 'url', required: true });
        const key = input('向量化 API Key', value.apiKey, { type: 'password', autocomplete: 'off' });
        const model = input('向量化模型名称', value.model, { required: true });
        const dimension = input('向量维度', value.dimension || '', { type: 'number', min: '1', step: '1', required: true });
        const form = h('section.feature-stack', h('h3', '向量化模型'),
            K.field('服务地址（OpenAI 兼容）', baseUrl), K.field('API Key', key, '已保存的密钥仅显示掩码；原样保存会保留旧密钥。'), K.field('模型名称', model), K.field('向量维度', dimension));
        const result = h('p.small', { role: 'status' });
        async function save(test) {
            if (!requireValid(form)) return;
            const draft = { protocol: 'openai-compatible', baseUrl: baseUrl.value.trim(), apiKey: key.value, model: model.value.trim(), dimension: Number(dimension.value) };
            if (state.bases.length && (draft.model !== value.model || draft.dimension !== value.dimension || draft.baseUrl !== value.baseUrl)) {
                if (!await Desk.ui.confirm({ title: '修改向量化模型', message: '已有文档的向量不会自动重新生成。更换模型或维度后，可能需要重新入库，并确保集合维度匹配。', confirmLabel: '确认保存' })) return;
            }
            await Desk.api.put(API + '/embedding', draft);
            if (test) {
                const probe = await Desk.api.post(API + '/embedding/test', {});
                if (probe.success === false) throw new Error(probe.error || '向量化模型测试失败');
                toast(`向量化测试成功，实际维度 ${probe.dimension ?? '—'}`, 'success');
            } else toast('向量化模型已保存', 'success');
            await load();
        }
        form.append(h('div.feature-actions', button('保存并测试', () => save(true)), button('保存向量化模型', () => save(false))), result);
        return form;
    }
    /**
     * 在某个 Tab 下新建知识库。存储方式由入口决定，不再让用户在弹窗里选一次：
     * 在「本地知识库」里点新建就是要本地索引，不需要理解向量库是什么。
     * pending 是拖进来 / 选进来的文件：建完直接把入库弹窗带出来，省一次点击。
     * suggestedName 是拖入文件夹时用目录名预填的库名。
     */
    function createBase(backend, pending = [], suggestedName = '') {
        const local = backend === 'local';
        formModal(local ? '新建本地知识库' : '新建向量知识库', (d) => {
            const name = input('知识库名称', suggestedName, { required: true, maxlength: '64' });
            const alias = local ? null : input('物理集合别名', '', { placeholder: '可选，留空自动生成' });
            const preview = h('p.small.muted', { role: 'status' }); let revision = 0;
            const payload = () => ({ name: name.value.trim(), alias: alias ? alias.value.trim() : '', backend });
            const update = Desk.ui.debounce(async () => {
                const current = ++revision;
                if (!name.value.trim()) { preview.textContent = ''; return; }
                try {
                    const result = await Desk.api.post(API + '/bases/name-preview', payload());
                    if (current === revision && d.alive()) preview.textContent = '实际存储名：' + result.physicalName;
                } catch (err) { if (current === revision && d.alive()) preview.textContent = K.errMsg(err); }
            });
            // 本地索引按名称直接建目录，"实际存储名"是内部细节，不摆给普通用户看。
            if (!local) { name.addEventListener('input', update); if (suggestedName) update(); }
            const fields = [K.field('知识库名称', name, local
                ? '支持中文名称；本地索引直接按名称存放，不需要额外配置。'
                : '支持中文名称；存储名由后端按规则生成。')];
            if (alias) { alias.addEventListener('input', update); fields.push(K.field('物理集合别名', alias)); }
            d.body.append(...fields, ...(local ? [] : [preview]), d.error,
                button('创建知识库', async () => {
                    if (!requireValid(d.body)) return;
                    const kbId = name.value.trim();
                    try {
                        await Desk.api.post(API + '/bases', payload());
                        selected[backend] = kbId; d.close(); await load();
                        // 本地轨直接走内联导入；向量轨仍要用户确认向量化开销。
                        if (pending.length) { if (backend === 'local' && localIngest) localIngest(pending); else ingest(kbId, backend, pending); }
                    } catch (err) { d.fail(err); }
                }, 'btn-primary'));
        });
    }
    /**
     * 本地轨的「粘贴文本」：只有标题和正文两个字段。
     * 它替代的是原来那个弹窗里的整套入库表单——来源范围、队列、暂停都不该出现在
     * "我想把剪贴板里的东西存进来"这条路径上。
     */
    function pasteText(id, after) {
        formModal('粘贴文本 · ' + id, (d) => {
            const title = input('文档标题', '', { placeholder: '可选，留空取正文首行' });
            // 不挂 required：原生校验气泡在桌面壳里一闪而过，不如弹窗内联一行红字清楚。
            const text = h('textarea.input.feature-text', { 'aria-label': '文档正文', placeholder: '把要入库的内容粘贴到这里（Markdown 或纯文本）' });
            d.body.append(K.field('标题', title), K.field('正文', text), d.error,
                button('存入知识库', async () => {
                    try {
                        await submitText(id, title.value, text.value);
                        d.close(); toast('已存入知识库', 'success'); if (after) after(); refreshCounts();
                    } catch (err) { d.fail(err); }
                }, 'btn-primary'));
            setTimeout(() => text.focus(), 0);
        });
    }
    function discoverBases() {
        formModal('发现已有集合', async (d) => {
            d.body.appendChild(Desk.ui.loading());
            try {
                const candidates = await Desk.api.get(API + '/store/discover'); if (!d.alive()) return;
                replace(d.body, h('p.muted.small', '认领会将现有集合登记为知识库，不会复制其中的文档。'), d.error);
                if (!candidates.length) d.body.appendChild(h('p', '没有发现未登记的集合'));
                candidates.forEach((candidate) => {
                    const name = input('认领后的知识库名称', candidate.suggestedKbId || '');
                    d.body.appendChild(h('section.kb-panel.feature-stack', h('p.mono', candidate.physicalName), h('p.small.muted', `维度 ${candidate.dimension} · ${candidate.hasSentinel ? '已识别 GLaDOS 标记' : '未识别 GLaDOS 标记'}`),
                        K.field('知识库名称（可选）', name), button('认领集合', async () => {
                            try { const result = await Desk.api.post(API + '/bases/adopt', { physicalName: candidate.physicalName, kbId: name.value.trim() }); selected.vector = result.kbId; d.close(); await load(); } catch (err) { d.fail(err); }
                        })));
                });
            } catch (err) { if (d.alive()) replace(d.body, Desk.ui.errorBox(K.errMsg(err))); }
        });
    }
    function showBase(content, id, backend) {
        let request = 0, offset = 0, queue = null, panel = null;
        const local = backend === 'local';
        const docs = h('div');
        const progress = h('div');
        const query = input('搜索文档标题或路径', '', { placeholder: '搜索文档标题或路径' }); query.classList.add('kb-doc-search');
        const scopes = h('select.select', { 'aria-label': '筛选文档来源' }, h('option', { value: '' }, '全部来源'));
        // 本地库只有一个自动来源范围，筛选没有意义，不占工具栏的位置。
        scopes.hidden = local;
        const footer = h('div.feature-actions');
        const deleteBase = button('删除知识库', async () => {
            const message = backend === 'local'
                ? `将删除「${id}」及其全部文档与本地索引文件，无法撤销。`
                : `将删除「${id}」及其全部文档，无法撤销。`;
            if (!await Desk.ui.confirm({ title: '删除知识库', message, confirmLabel: '删除知识库', danger: true })) return;
            await Desk.api.del(basePath(id)); await load();
        }, 'btn-danger');
        // 本地轨只留"把内容放进来"这几个动作；向量轨才需要入库前确认向量化开销。
        // 「粘贴文本」用 ghost 样式收在行尾：它是最轻的补充路径，不该和导入文件抢位置。
        // 「粘贴文本」是 beta.10 之后新增的轻量入口，打 BETA 标记。
        const pasteBtn = button('粘贴文本', () => pasteText(id, documents), 'btn-ghost');
        Desk.ui.markBeta(pasteBtn, { title: '「粘贴文本」为测试版功能' });
        const heading = local
            ? h('div.kb-heading', h('h2', id),
                button('导入文件', () => pickDocFiles({ onPick: ingestFiles })),
                button('导入文件夹', () => pickDocFiles({ directory: true, onPick: ingestFiles })),
                button('检索测试', () => search(id)),
                pasteBtn)
            : h('div.kb-heading', h('h2', id), button('入库文档', () => ingest(id, backend)), button('检索测试', () => search(id)));
        replace(content, heading, h('div.feature-actions.kb-doc-toolbar', query, scopes, button('刷新文档', () => documents())), progress, docs, footer,
            h('div.kb-danger-zone', deleteBase));
        if (local) localIngest = ingestFiles; else localIngest = null;
        const changed = () => { offset = 0; documents(); };
        query.addEventListener('input', Desk.ui.debounce(changed)); scopes.addEventListener('change', changed);
        if (!local) {
            Desk.api.get(basePath(id) + '/scopes').then((data) => { if (!content.isConnected || selected[backend] !== id) return; (data.scopes || []).forEach((scope) => scopes.appendChild(h('option', { value: scope.scopeId }, scope.name || scope.scopeId))); }).catch((err) => toast(K.errMsg(err, '来源列表加载失败'), 'warning'));
        }
        /**
         * 本地轨导入：不问来源范围、不选文件类型、不开弹窗，文件进来就排队开始。
         * 冲突或失败都在面板里就地处理，用户不需要理解"队列""范围"这些词。
         */
        async function ingestFiles(files) {
            const list = docFiles(files);
            if (!list.length) { toast('只支持 .md、.markdown、.txt 文件', 'warning'); return; }
            if (queue && queue.running()) { toast('还有文件在导入，完成后再试', 'info'); return; }
            if (!queue) {
                let scopeId;
                try { scopeId = await defaultScope(id); } catch (err) { toast(K.errMsg(err, '导入失败'), 'error'); return; }
                if (!content.isConnected || selected[backend] !== id) return;
                queue = Desk.kbIngest.create({ kbId: id, scopeId: () => scopeId, notify: renderProgress });
                panel = h('div.kb-panel.kb-progress');
                replace(progress, panel);
            }
            queue.add(list);
            renderProgress();
            try { await queue.run(); } finally { renderProgress(); if (selected[backend] === id) documents(); refreshCounts(); }
        }
        function renderProgress() {
            if (!panel || !queue) return;
            const items = queue.items;
            const done = items.filter((item) => ['created', 'skipped_unchanged'].includes(item.status)).length;
            const failed = items.filter((item) => item.status === 'failed').length;
            const conflicts = items.filter((item) => item.status === 'conflict').length;
            const waiting = items.filter((item) => item.status === 'waiting').length;
            const busy = queue.running();
            const title = busy ? `正在导入 ${done + failed + conflicts}/${items.length}`
                : (failed || conflicts) ? `导入结束：成功 ${done} · 失败 ${failed} · 待确认 ${conflicts}`
                    : `已导入 ${done} 个文件`;
            const resume = async () => { try { await queue.run(); } finally { renderProgress(); if (selected[backend] === id) documents(); refreshCounts(); } };
            replace(panel, h('div.kb-heading', h('strong', { role: 'status' }, title), h('div.feature-actions',
                busy ? button('停止', () => queue.stop()) : null,
                !busy && waiting ? button('继续导入', resume) : null,
                busy ? null : button('关闭', () => { queue.dispose(); queue = null; panel = null; replace(progress, ); }))),
            h('div.kb-progress-list', ...items.map((item) => h('div.kb-queue-item',
                h('div.kb-queue-name', h('p', item.path), item.message ? h('p.small.muted', item.message) : null),
                h('span.kb-queue-state', Desk.kbIngest.labels[item.status] || item.status),
                item.status === 'conflict' ? button('替换', async () => { queue.replace(item); await resume(); }) : null))));
        }
        async function documents() {
            const current = ++request;
            replace(docs, Desk.ui.loading());
            try {
                const params = new URLSearchParams({ offset: String(offset), limit: '20', q: query.value.trim(), scopeId: scopes.value });
                const page = await Desk.api.get(basePath(id) + '/documents?' + params);
                if (current !== request || selected[backend] !== id || !docs.isConnected) return;
                replace(docs, );
                const list = page.documents || [];
                if (!list.length) docs.appendChild(query.value.trim()
                    ? Desk.ui.empty({ icon: 'file', title: '没有匹配的文档', desc: '换个关键词，或清空搜索框查看全部文档。' })
                    : Desk.ui.empty({ icon: 'file', title: '还没有文档', desc: local ? '把 Markdown 或 TXT 文件拖进这个页面，也可以用「导入文件」「导入文件夹」。' : '导入 Markdown 或文本文件，也可以直接粘贴正文。' }));
                list.forEach((doc) => {
                    const key = doc.documentId || doc.sourceKey;
                    docs.appendChild(h('div.kb-document', h('div.kb-document-main', h('p', doc.title || doc.relativePath || '未命名文档'), h('p.small.muted', `${doc.relativePath || '粘贴文本'} · ${fmt.time(doc.ingestedAt)}`)),
                        h('div.feature-actions', button('检索此文档', () => search(id, doc), '', { disabled: !doc.documentId }), button('删除', async () => {
                            if (!await Desk.ui.confirm({ title: '删除文档', message: `将删除「${doc.title || doc.relativePath}」，无法撤销。`, danger: true, confirmLabel: '删除文档' })) return;
                            await Desk.api.del(basePath(id) + '/documents?' + new URLSearchParams({ key, confirm: 'true' })); await documents(); refreshCounts();
                        }, 'btn-danger', { disabled: !key })), !doc.documentId ? h('span.small.muted', '旧文档需重新入库才能按文档检索') : null));
                });
                replace(footer, h('span.small.muted', `共 ${page.total || 0} 篇文档`), h('span.spacer'),
                    button('上一页', () => { offset = Math.max(0, offset - 20); return documents(); }, '', { disabled: offset === 0 }),
                    button('下一页', () => { offset += 20; return documents(); }, '', { disabled: offset + list.length >= page.total }));
            } catch (err) { if (current === request && docs.isConnected) replace(docs, Desk.ui.errorBox(K.errMsg(err)), button('重试', documents)); }
        }
        documents();
    }
    function search(id, document) {
        formModal('检索测试 · ' + id, (d) => {
            const query = h('textarea.input.feature-text', { required: true, 'aria-label': '检索问题', placeholder: '输入想从知识库中查找的问题' });
            const topK = input('返回条数', '5', { type: 'number', min: '1', max: String(descriptor().capabilities.maxTopK || 100), step: '1', required: true });
            const results = h('div.feature-stack', { 'aria-live': 'polite' });
            replace(d.body, document ? h('p.notice', '仅检索文档：' + (document.title || document.documentId)) : null, K.field('检索问题', query), K.field('最多返回条数', topK), d.error,
                button('开始检索', async () => {
                    if (!requireValid(d.body)) return;
                    d.error.hidden = true; replace(results, Desk.ui.loading());
                    try {
                        const hits = await Desk.api.post(basePath(id) + '/search', { query: query.value.trim(), topK: Number(topK.value), ...(document ? { documentId: document.documentId } : {}) });
                        if (!d.alive()) return;
                        replace(results, h('p.small.muted', `找到 ${hits.length} 个相关分段`));
                        hits.forEach((hit) => {
                            const meta = hit.metadata || {};
                            results.appendChild(h('article.kb-search-hit', h('div.kb-heading', h('strong', meta.title || meta.source || hit.docId), h('span.small.muted', `相关度 ${Math.round(Number(hit.score) * 100)}%${meta.chunkIndex != null ? ' · 分段 ' + (Number(meta.chunkIndex) + 1) : ''}`)), h('div.feature-result', hit.text || '')));
                        });
                    } catch (err) { replace(results, ); d.fail(err); }
                }, 'btn-primary'), results);
        });
    }
    function ingest(id, backend, pending = []) {
        formModal('入库文档 · ' + id, (d) => {
            const scope = h('select.select', { 'aria-label': '文档来源范围' }, h('option', { value: '' }, '选择来源范围'));
            const scopeName = input('新来源名称', '', { placeholder: '例如：项目文档' });
            const filesPicker = K.filePicker({ label: '选择文档文件', multiple: true, accept: '.md,.markdown,.txt', ariaLabel: '选择入库文件' });
            const folderPicker = K.filePicker({ label: '选择文件夹', multiple: true, directory: true, ariaLabel: '选择入库文件夹' });
            const files = filesPicker.input;
            const folder = folderPicker.input;
            // 弹窗里也能拖：文件直接进队列，不用先关掉再拖到页面上。
            const dropzone = h('div.kb-dropzone', h('span', { html: Desk.icon('upload') }), h('p.small.muted', '把 Markdown / TXT 文件或文件夹拖到这里'));
            const list = h('div.kb-queue');
            const summary = h('p.small.muted', { role: 'status' });
            let scopesLoading = true;
            const queue = Desk.kbIngest.create({ kbId: id, scopeId: () => scope.value, notify: renderQueue });
            const start = K.btn('开始入库', async () => { d.error.hidden = true; try { await queue.run(); } catch (err) { d.fail(err); } finally { renderQueue(); } }, 'btn-primary');
            const pause = K.btn('暂停', () => queue.pause());
            const stop = K.btn('停止', () => queue.stop());
            const retry = K.btn('重试失败项', () => queue.retry());
            const createScope = button('创建来源范围', async () => {
                if (!scopeName.value.trim()) { d.fail(new Error('请填写来源名称')); return; }
                try {
                    const created = await Desk.api.post(basePath(id) + '/scopes', { name: scopeName.value.trim() });
                    if (!d.alive()) return;
                    scope.appendChild(h('option', { value: created.scopeId }, created.name || created.scopeId)); scope.value = created.scopeId; scopeName.value = ''; d.error.hidden = true; renderQueue();
                } catch (err) { d.fail(err); }
            });
            d.onClose(() => { queue.dispose(); if (selected[backend] === id) load(); });
            scope.addEventListener('change', renderQueue);
            files.addEventListener('change', () => { queue.add([...files.files]); files.value = ''; });
            folder.addEventListener('change', () => { queue.add([...folder.files]); folder.value = ''; });
            dropzone.addEventListener('dragover', (event) => {
                if (!event.dataTransfer || !Array.from(event.dataTransfer.types || []).includes('Files')) return;
                event.preventDefault(); event.dataTransfer.dropEffect = 'copy'; dropzone.classList.add('is-over');
            });
            dropzone.addEventListener('dragleave', () => dropzone.classList.remove('is-over'));
            dropzone.addEventListener('drop', async (event) => {
                if (!event.dataTransfer) return;
                event.preventDefault(); event.stopPropagation(); dropzone.classList.remove('is-over');
                queue.add(await droppedFiles(event.dataTransfer));
            });
            const title = input('粘贴文档标题', '', { placeholder: '可选，留空取正文首行' });
            const text = h('textarea.input.feature-text', { 'aria-label': '粘贴文档正文', placeholder: '粘贴要入库的正文' });
            d.body.append(h('p.notice', backend === 'local'
                ? '支持 UTF-8 的 Markdown、TXT 文件或文件夹，每个文件最多 900 KB。入库只在本机建索引，不会上传内容。暂停或停止会在当前文件完成后生效。'
                : '支持 UTF-8 的 Markdown、TXT 文件或文件夹，每个文件最多 900 KB。入库会调用向量化模型，逐个文件生成向量。暂停或停止会在当前文件完成后生效。'),
                K.field('来源范围', scope), h('div.feature-actions', scopeName, createScope),
                dropzone, K.field('选择文件', filesPicker.node), K.field('或选择文件夹', folderPicker.node),
                h('div.feature-actions', start, pause, stop, retry), summary, list, d.error,
            K.details('直接粘贴文本', K.field('标题', title), K.field('正文', text), button('入库粘贴文本', async () => {
                    try {
                        const result = await submitText(id, title.value, text.value);
                        if (!d.alive()) return;
                        toast(`文本已入库，共 ${result.chunks || 0} 个分段`, 'success'); text.value = ''; title.value = ''; d.error.hidden = true; refreshCounts();
                    } catch (err) { d.fail(err); }
                }, 'btn-primary')));
            function renderQueue() {
                if (!d.alive()) return;
                const busy = queue.running();
                const scopeLocked = busy || queue.items.some((item) => item.scopeId);
                scope.disabled = scopeLocked; files.disabled = busy; folder.disabled = busy;
                filesPicker.button.disabled = busy; folderPicker.button.disabled = busy;
                createScope.disabled = scopeLocked || scopesLoading;
                const waiting = queue.items.filter((i) => i.status === 'waiting').length;
                start.disabled = busy || !scope.value || !waiting; start.textContent = queue.paused() ? '继续入库' : '开始入库';
                pause.disabled = !busy || queue.paused(); stop.disabled = !busy;
                retry.disabled = busy || !queue.items.some((i) => i.status === 'failed');
                summary.textContent = `共 ${queue.items.length} 个文件 · 已完成 ${queue.items.filter((i) => ['created', 'skipped_unchanged'].includes(i.status)).length} · 等待 ${waiting} · 失败 ${queue.items.filter((i) => i.status === 'failed').length} · 冲突 ${queue.items.filter((i) => i.status === 'conflict').length}`;
                replace(list, ...queue.items.map((item) => h('div.kb-queue-item', h('div.kb-queue-name', h('p', item.path), item.message ? h('p.small.muted', item.message) : null),
                    h('span.kb-queue-state', Desk.kbIngest.labels[item.status] || item.status), item.status === 'conflict' ? button('替换此文档', async () => {
                        if (busy) return;
                        if (await Desk.ui.confirm({ title: '替换已有文档', message: `将替换当前来源范围中「${item.path}」的已入库内容。`, confirmLabel: '确认替换', danger: true })) queue.replace(item);
                    }, 'btn-danger', { disabled: busy }) : null)));
            }
            renderQueue();
            if (pending.length) queue.add(pending);
            Desk.api.get(basePath(id) + '/scopes').then((result) => {
                if (!d.alive()) return;
                (result.scopes || []).forEach((entry) => scope.appendChild(h('option', { value: entry.scopeId }, entry.name || entry.scopeId)));
                if (result.scopes?.length) scope.value = result.scopes[0].scopeId;
                scopesLoading = false; renderQueue();
            }).catch((err) => { scopesLoading = false; d.fail(err); renderQueue(); });
        });
    }
    /** 一致性检查只对向量库有意义：本地索引没有"向量库/目录/索引三处对账"的问题。 */
    function syncPanel() {
        const sync = state.sync;
        const enabled = K.sw(sync.enabled, null, { 'aria-label': '定时一致性检查' });
        const alerts = K.sw(sync.alertOnMismatch, null, { 'aria-label': '发现不一致时提醒' });
        const autoFix = K.sw(sync.autoFix, null, { 'aria-label': '自动修复不一致' });
        const interval = input('检查间隔', sync.intervalValue || '1', { type: 'number', min: '1', step: '1', required: true });
        const unit = h('select.select', { 'aria-label': '检查间隔单位' }, h('option', { value: 'HOURS' }, '小时'), h('option', { value: 'MINUTES' }, '分钟')); unit.value = sync.intervalUnit || 'HOURS';
        const results = h('div.feature-stack', { 'aria-live': 'polite' });
        const panel = h('details.kb-panel.kb-config', h('summary', '向量索引一致性检查'),
            h('div.feature-stack', h('p.muted.small', '对照向量库、文档目录与本地索引，检查入库中断或手动修改造成的不一致。'),
                K.row({ title: '定时检查', control: enabled }), h('div.feature-actions', K.field('检查间隔', interval), K.field('单位', unit)),
                K.row({ title: '发现不一致时提醒', control: alerts }), K.row({ title: '自动修复', desc: '仅在明确启用后由服务端尝试修复。', control: autoFix }),
                sync.lastRunAt ? h('p.small.muted', `最近检查：${fmt.time(sync.lastRunAt)} · ${sync.lastHealthy ? '正常' : (sync.lastIssueCount || 0) + ' 项不一致'}`) : null,
                h('div.feature-actions', button('保存检查设置', async () => {
                    if (!requireValid(panel)) return;
                    const checked = (node) => node.querySelector('input').checked;
                    await Desk.api.put(API + '/sync-check', { enabled: checked(enabled), intervalValue: Number(interval.value), intervalUnit: unit.value, alertOnMismatch: checked(alerts), autoFix: checked(autoFix) });
                    toast('一致性检查设置已保存', 'success'); await load();
                }), button('立即检查', async () => {
                    replace(results, Desk.ui.loading('正在检查…'));
                    try {
                        const result = await Desk.api.post(API + '/sync-check/run', {});
                        replace(results, h('p.notice', result.healthy ? '检查完成，数据一致' : `检查完成，发现 ${result.issueCount || 0} 项不一致`),
                            (result.stats || []).map((entry) => h('p.small', `${entry.kbId}：向量 ${entry.storePoints}，文档 ${entry.catalogDocuments}，索引 ${entry.indexRecords}`)),
                            (result.issues || []).map((issue) => h('p.notice.warning', `${issue.kbId || ''} ${issue.detail || issue.type}`)));
                    } catch (err) { replace(results, Desk.ui.errorBox(K.errMsg(err))); }
                }, '', { disabled: !state.status.usable })), results));
        return panel;
    }
    Desk.registerPage('knowledge', {
        mount(el) {
            el.classList.add('kb-page'); host = h('div.page-body.kb-body');
            // 页头动作按 Tab 变：本地轨只留「导入文件」，向量轨才出现连接配置的导入/导出。
            headerTools = h('div.feature-actions');
            const page = h('div.page', h('div.page-header', h('h1', '知识库'), headerTools, button('刷新', load)), host);
            el.appendChild(page);
            bindDrop(el); page.appendChild(dropOverlay);
            Desk.bus.on('config:imported', () => { if (Desk.currentPage === 'knowledge') load(); });
        },
        onShow(params) {
            // 设置页「去配置」跳过来时直接落到向量轨，并展开配置区。
            if (params?.focus === 'embedding') { activeTab = 'vector'; focusEmbedding = true; }
            load();
        },
    });
})();
