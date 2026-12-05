// 对话页 · 输入区：多行输入 + 附件（选择/拖放/粘贴）+ 工具行 [附件][角色][能力包][模型][思考][审批][审计]。
//
// 后端语义（已对照现有 Web 实现确认）：
//   模型  本轮覆盖 modelSelection.model，不写回配置（顶栏胶囊才改全局默认）。
//   思考  请求体 thinkingEnabled / thinkingLevel，仅所选模型声明支持时才显示与发送。
//   审批  本轮覆盖 securitySelection.approvalMode（MANUAL/AUTO/FULL_AUTO）。
//   角色  会话级：PUT/DELETE /api/sessions/{key}/expert-identity，仅 web: 会话；无可用专家则隐藏。
//   审计  后端没有「按会话/按轮次」的审计开关，审计 AI 是全局配置（security.auditAi），此处只读展示并跳转设置。
//
// 待发送队列：上一轮回复未结束时按 Enter/发送不会丢消息，而是暂存到会话队列（chat.js 的 sess.queue），
// 回复正常结束后按队列顺序自动发出。队列卡片支持拖动/Alt+↑↓ 排序、编辑回填、取消发送，
// 以及空闲时手动「发送下一条」。队列属于会话，切换会话只显示各自队列。
(function () {
    const Desk = window.Desk;
    const { h, fmt } = Desk.ui;
    const parts = (Desk.chatParts = Desk.chatParts || {});

    const MODES = Desk.approvalModes;
    // 思考强度档位的中文适配统一走 core/thinking-levels.js（xhigh/max/ultra 等）。
    const levelLabel = (value) => Desk.thinkingLevels.label(value);
    const levelOption = (value) => Desk.thinkingLevels.option(value);
    const IMAGE_EXT = /\.(png|jpe?g|gif|webp)$/i;
    const VIDEO_EXT = /\.(mp4|m4v|webm|mov|avi|mkv|mpe?g|3gp)$/i;
    const ALLOWED_EXT = /\.(png|jpe?g|gif|webp|txt|md|markdown|json|pdf|docx?|xlsx?|pptx?|mp4|m4v|webm|mov|avi|mkv|mpe?g|3gp|mp3|m4a|aac|wav|ogg|oga|opus|flac)$/i;
    const MAX_FILE = 10 * 1024 * 1024;
    const MAX_FILES = 20;

    function mimeOf(name) {
        const ext = (name.split('.').pop() || '').toLowerCase();
        return ({ png: 'image/png', jpg: 'image/jpeg', jpeg: 'image/jpeg', gif: 'image/gif', webp: 'image/webp', mp4: 'video/mp4', m4v: 'video/x-m4v', webm: 'video/webm', mov: 'video/quicktime', avi: 'video/x-msvideo', mkv: 'video/x-matroska', mpg: 'video/mpeg', mpeg: 'video/mpeg', '3gp': 'video/3gpp', mp3: 'audio/mpeg', m4a: 'audio/mp4', aac: 'audio/aac', wav: 'audio/wav', ogg: 'audio/ogg', oga: 'audio/ogg', opus: 'audio/opus', flac: 'audio/flac', txt: 'text/plain', md: 'text/markdown', markdown: 'text/markdown', json: 'application/json', pdf: 'application/pdf' })[ext] || 'application/octet-stream';
    }

    function toDataUrl(blob) {
        return new Promise((resolve, reject) => {
            const fr = new FileReader();
            fr.onload = () => resolve(fr.result);
            fr.onerror = () => reject(fr.error || new Error('读取文件失败'));
            fr.readAsDataURL(blob);
        });
    }

    function create(ctx) {
        let metaRequest = 0;
        let activeMenu = null;
        let packMenuRefresh = null;
        const st = {
            models: [], providers: [], defaults: { model: '', thinkingEnabled: false, thinkingLevel: '', desktopModelRouting: null },
            security: { approvalMode: 'AUTO', fileAccess: 'WORKSPACE_ONLY', auditAi: { enabled: false, model: '' }, state: 'loading' },
            sel: { model: null, approvalMode: null, fileAccess: null, thinking: null },
            mode: 'chat', mediaModels: { image: '', video: '' },
            imageOptions: { operation: 'image', size: '', count: 1, negativePrompt: '', mask: null },
            videoOptions: { duration: '', resolution: '' },
            experts: null, // null = 未加载/失败；[] = 无
            attachments: [],
            running: false,
            auditing: 0,
            optimizeAvailable: false, optimizing: false, optimizeEpoch: 0, optimizeDialog: null,
            packs: null, packDefaults: [], packEpoch: 0, packBusy: false,
            recommendation: null, recommendationEpoch: 0, recommendationTimer: null,
            recommendationSession: null, ignoredRecommendations: new Set(), recommending: false,
            thinkingSuggestion: null, thinkingSuggestionIgnored: false, thinkingEpoch: 0,
        };

        // ---------- DOM ----------
        const textarea = h('textarea.chat-input', {
            rows: 1, placeholder: '输入消息，Enter 发送，Shift+Enter 换行', 'aria-label': '消息输入框', spellcheck: 'false',
        });
        const strip = h('div.chat-attach-strip', { hidden: true });
        const sendBtn = h('button.btn.btn-primary.chat-send', { type: 'button', title: '发送（Enter）', 'aria-label': '发送', html: Desk.icon('send') });
        const optimizeBtn = h('button.btn.btn-ghost.btn-icon.chat-optimize', { type: 'button', title: 'AI 优化描述', 'aria-label': 'AI 优化描述', hidden: true, html: Desk.icon('sparkles') });
        const stopBtn = h('button.btn.chat-stop', { type: 'button', title: '停止生成', 'aria-label': '停止生成', hidden: true, html: Desk.icon('stop') + '<span>停止</span>' });
        const taskStatus = h('div.chat-task-status.faint.micro', { hidden: true, role: 'status', 'aria-live': 'polite' });
        const hint = h('div.chat-composer-hint.faint.micro', '');

        const tool = (id, iconName, extraCls) => {
            const label = h('span.chat-tool-label', '');
            const badge = id === 'pack' ? h('span.chat-tool-badge', { hidden: true, 'aria-label': '有推荐能力包' }) : null;
            const btn = h('button.chat-tool', { type: 'button', dataset: { tool: id }, class: extraCls || '', 'aria-haspopup': 'menu' },
                iconName ? h('span.chat-tool-ico', { html: Desk.icon(iconName) }) : null, label, badge);
            return { btn, label, badge };
        };
        const tAttach = tool('attach', 'plus'); tAttach.label.textContent = '附件';
        const tRole = tool('role', 'bot');
        const tPack = tool('pack', 'puzzle');
        // 能力包是 beta.10 之后新增的会话能力，工具按钮上打 BETA 标记。
        Desk.ui.markBeta(tPack.btn, { title: '「能力包」为测试版功能' });
        const tModel = tool('model', 'cpu');
        const tThink = tool('think', 'brain');
        const tApproval = tool('approval', 'shield');
        const tAudit = tool('audit', 'eye');
        tRole.btn.hidden = true;
        tPack.btn.hidden = true;
        tThink.btn.hidden = true;

        const modeButtons = {};
        const modeSwitch = h('div.chat-mode-switch', { role: 'group', 'aria-label': '对话模式' },
            ...[['chat', '聊天'], ['image', '生图'], ['video', '视频']].map(([id, label]) => {
                const button = h('button.chat-mode-option', { type: 'button', 'aria-pressed': id === 'chat' ? 'true' : 'false', onclick: () => setMode(id) }, label);
                modeButtons[id] = button;
                return button;
            }));

        const select = (label, entries, onChange) => {
            const el = h('select.chat-param-select', { 'aria-label': label, title: label }, ...entries.map(([value, text]) => h('option', { value }, text)));
            el.addEventListener('change', () => onChange(el.value));
            return el;
        };
        const imageOps = {};
        const imageOperation = h('div.chat-mode-switch', { role: 'group', 'aria-label': '生图操作' },
            ...[['image', '创意生图'], ['edit', '智能修图']].map(([id, label]) => {
                const button = h('button.chat-mode-option', { type: 'button', 'aria-pressed': String(id === 'image'), onclick: () => {
                    st.imageOptions.operation = id;
                    const available = mediaModels('image').filter((m) => m.authorized !== false);
                    if (!available.some((m) => m.name === st.mediaModels.image)) st.mediaModels.image = available[0]?.name || '';
                    renderTools();
                } }, label);
                imageOps[id] = button;
                return button;
            }));
        const imageSize = select('图片画幅', [['', '默认画幅'], ['1024x1024', '1:1 · 1024×1024'], ['1280x720', '16:9 · 1280×720'], ['720x1280', '9:16 · 720×1280'], ['768x1024', '3:4 · 768×1024']], (v) => { st.imageOptions.size = v; });
        const imageCount = select('生成数量', [['1', '1 张'], ['2', '2 张'], ['3', '3 张'], ['4', '4 张']], (v) => { st.imageOptions.count = Number(v); });
        const negativePrompt = h('input.chat-param-input', { type: 'text', maxlength: 500, placeholder: '负面提示词', 'aria-label': '负面提示词' });
        negativePrompt.addEventListener('input', () => { st.imageOptions.negativePrompt = negativePrompt.value; });
        const maskInput = h('input', { type: 'file', accept: 'image/png,image/jpeg,image/webp', hidden: true });
        const maskButton = h('button.chat-tool', { type: 'button', title: '选择遮罩图片', 'aria-label': '选择遮罩图片', onclick: () => maskInput.click() }, h('span.chat-tool-ico', { html: Desk.icon('image') }), h('span', '遮罩'));
        const maskName = h('span.chat-mask-name.small.muted');
        const maskClear = h('button.chat-tool', { type: 'button', title: '移除遮罩', 'aria-label': '移除遮罩', hidden: true, html: Desk.icon('x'), onclick: () => { st.imageOptions.mask = null; updateSend(); } });
        maskInput.addEventListener('change', async () => {
            const file = maskInput.files && maskInput.files[0];
            maskInput.value = '';
            if (!file) return;
            if (!['image/png', 'image/jpeg', 'image/webp'].includes(file.type) || file.size > MAX_FILE) { Desk.ui.toast('遮罩须为不超过 10MB 的 PNG、JPEG 或 WebP 图片', 'warning'); return; }
            try { st.imageOptions.mask = { name: file.name, type: file.type, data: await toDataUrl(file) }; updateSend(); }
            catch (err) { Desk.ui.toast('读取遮罩失败：' + err.message, 'error'); }
        });
        const maskControls = h('div.chat-media-parameters', { role: 'group', 'aria-label': '遮罩素材', hidden: true }, maskButton, maskName, maskClear, maskInput);
        const imageParameters = h('div.chat-media-parameters', { role: 'group', 'aria-label': '生图参数', hidden: true }, imageOperation, imageSize, imageCount, negativePrompt);
        const videoDuration = select('视频时长', [['', '默认时长'], ...[2, 3, 5, 8, 10, 15, 30].map((v) => [String(v), `${v} 秒`])], (v) => { st.videoOptions.duration = v; });
        const videoResolution = select('视频分辨率', [['', '默认分辨率'], ...['1080P', '720P', '480P', '768P', '2K'].map((v) => [v, v])], (v) => { st.videoOptions.resolution = v; });
        const videoParameters = h('div.chat-media-parameters', { role: 'group', 'aria-label': '视频参数', hidden: true }, videoDuration, videoResolution);

        const adapterParameters = h('div.chat-media-parameters', { role: 'group', 'aria-label': '模型适配参数', hidden: true });
        let adapterParameterKey = '', adapterValues = {}, adapterControls = [], adapterImageRole = '';
        function syncAdapterParameters() {
            const model = st.mode === 'chat' ? null : modelByName(st.mediaModels[st.mode]);
            const binding = model?.mediaAdapter;
            const op = binding?.snapshot?.operations?.[binding.operation];
            const key = op ? [st.mode, model.name, binding.snapshot.version, binding.operation].join(':') : '';
            adapterParameters.hidden = !op;
            if (key !== adapterParameterKey) {
                st.imageOptions.mask = null;
                adapterParameterKey = key; adapterValues = {}; adapterControls = []; adapterImageRole = '';
                adapterParameters.replaceChildren();
                if (op) {
                    const advanced = h('details.chat-adapter-advanced', h('summary', '更多参数'));
                    let advancedCount = 0;
                    Object.entries(op.parameters || {}).forEach(([name, spec]) => {
                        if (name === 'prompt') return;
                        const title = spec.title || name;
                        const value = spec.defaultValue;
                        let control;
                        if (spec.type === 'enum' || spec.type === 'boolean') {
                            const choices = spec.type === 'boolean' ? [true, false] : spec.values || [];
                            control = h('select.chat-select', { 'aria-label': title }, h('option', { value: '' }, '默认'),
                                ...choices.map((option, index) => h('option', { value: String(index) }, spec.type === 'boolean' ? (option ? '开启' : '关闭') : String(option))));
                            if (value !== undefined && value !== null) { control.value = String(choices.findIndex(option => option === value)); adapterValues[name] = value; }
                            control.addEventListener('change', () => { if (control.value === '') delete adapterValues[name]; else adapterValues[name] = choices[Number(control.value)]; });
                        } else {
                            const numeric = ['number', 'integer'].includes(spec.type);
                            control = h('input.input', { type: numeric ? 'number' : 'text', 'aria-label': title,
                                placeholder: title, step: spec.type === 'integer' ? '1' : 'any' });
                            if (spec.min != null) control.min = spec.min;
                            if (spec.max != null) control.max = spec.max;
                            if (spec.maxLength != null) control.maxLength = spec.maxLength;
                            if (value !== undefined && value !== null) { control.value = String(value); adapterValues[name] = value; }
                            control.addEventListener('input', () => { if (control.value === '') delete adapterValues[name]; else adapterValues[name] = numeric ? Number(control.value) : control.value; });
                        }
                        control.required = !!spec.required;
                        control.dataset.adapterParameter = name;
                        adapterControls.push(control);
                        const field = h('label.chat-adapter-field', h('span.muted.micro', title), control);
                        if (spec.advanced) { advanced.append(field); advancedCount++; } else adapterParameters.append(field);
                    });
                    if (advancedCount) adapterParameters.append(advanced);
                    if (st.mode === 'video') {
                        const roles = ['firstFrame', 'lastFrame', 'referenceImages'].filter(role => op.inputs?.[role]?.max > 0);
                        adapterImageRole = roles[0] || '';
                        if (roles.length > 1) {
                            const roleSelect = h('select.chat-select', { 'aria-label': '图片素材用途' }, ...roles.map(role => h('option', { value: role }, ({ firstFrame: '首帧', lastFrame: '尾帧', referenceImages: '参考图' })[role])));
                            roleSelect.addEventListener('change', () => { adapterImageRole = roleSelect.value; });
                            adapterParameters.append(roleSelect); adapterControls.push(roleSelect);
                        }
                    }
                }
            }
            adapterControls.forEach(control => { control.disabled = st.running || st.optimizing; });
            return !!op;
        }

        const toolsStrip = h('div.chat-tools-strip', tRole.btn, tPack.btn, tModel.btn, imageParameters, videoParameters, adapterParameters, maskControls, tThink.btn, tApproval.btn, tAudit.btn);
        const pageTools = (direction) => {
            const max = Math.max(0, toolsStrip.scrollWidth - toolsStrip.clientWidth);
            const target = toolsStrip.scrollLeft + direction * Math.max(80, toolsStrip.clientWidth);
            toolsStrip.scrollLeft = target <= 1 ? 0 : target >= max - 1 ? max : target;
            syncToolsNav();
        };
        const prevTools = h('button.chat-tools-nav.prev', { type: 'button', title: '显示前面的选项', 'aria-label': '显示前面的选项', hidden: true, html: Desk.icon('chevron-right'), onclick: () => pageTools(-1) });
        const nextTools = h('button.chat-tools-nav', { type: 'button', title: '显示后面的选项', 'aria-label': '显示后面的选项', hidden: true, html: Desk.icon('chevron-right'), onclick: () => pageTools(1) });
        function syncToolsNav() {
            const max = toolsStrip.scrollWidth - toolsStrip.clientWidth;
            prevTools.hidden = max <= 1 || toolsStrip.scrollLeft <= 1;
            nextTools.hidden = max <= 1 || toolsStrip.scrollLeft >= max - 1;
        }
        const toolbar = h('fieldset.chat-toolbar', { role: 'toolbar', 'aria-label': '对话选项' },
            tAttach.btn, modeSwitch, h('span.spacer'), prevTools, toolsStrip, nextTools, hint);
        toolsStrip.addEventListener('scroll', syncToolsNav, { passive: true });
        if (window.ResizeObserver) new ResizeObserver(syncToolsNav).observe(toolbar);
        const box = h('div.chat-input-box', textarea, h('div.chat-input-actions', optimizeBtn, stopBtn, sendBtn));
        const recommendationEl = h('section.chat-pack-recommendation', { hidden: true, 'aria-label': '能力包推荐', 'aria-live': 'polite' });
        // ---------- 待发送队列 ----------
        const queueCount = h('span.chat-queue-count', '');
        const queueHint = h('span.chat-queue-hint.faint.micro', '');
        const queueSendNext = h('button.btn.btn-sm.chat-queue-send', { type: 'button', hidden: true, onclick: () => ctx.onQueueSendNext?.() }, '发送下一条');
        const queueList = h('ol.chat-queue-list', { 'aria-label': '待发送消息' });
        const queueEl = h('section.chat-queue', { hidden: true, 'aria-label': '待发送消息队列' },
            h('div.chat-queue-head',
                h('span.chat-queue-title', { html: Desk.icon('clock') + '<span>待发送</span>' }),
                queueCount, queueHint, queueSendNext),
            queueList);
        let queueSignature = '', draggingId = '';
        const el = h('div.chat-composer', queueEl, strip, taskStatus, recommendationEl, box, toolbar);
        const fileInput = h('input', { type: 'file', multiple: true, hidden: true, accept: '.png,.jpg,.jpeg,.gif,.webp,.txt,.md,.markdown,.json,.pdf,.doc,.docx,.xls,.xlsx,.ppt,.pptx,.mp4,.m4v,.webm,.mov,.avi,.mkv,.mpeg,.mpg,.3gp,.mp3,.m4a,.aac,.wav,.ogg,.oga,.opus,.flac' });
        el.appendChild(fileInput);

        // ---------- 辅助 ----------
        const modelByName = (name) => st.models.find((m) => m.name === name) || null;
        const providerByName = (name) => st.providers.find((p) => p.name === name) || null;
        const providerLabel = (provider) => (provider && provider.displayName && provider.displayName.trim()) || (provider && provider.name) || '';
        const modelProviderLabel = (model) => providerLabel(providerByName(model && model.provider)) || (model && model.provider) || '未知提供商';
        const currentExpert = () => {
            const sess = ctx.getSession();
            if (!sess || !sess.expert) return null;
            return (st.experts || []).find((expert) => expert.id === sess.expert.expertId) || null;
        };
        const expertModelName = () => {
            const expert = currentExpert();
            return expert && typeof expert.model === 'string' ? expert.model.trim() : '';
        };
        const expertProviderLabel = () => {
            const expert = currentExpert();
            return providerLabel(providerByName(expert && expert.provider)) || (expert && expert.provider) || '';
        };
        const mediaModels = (kind) => st.models.filter((m) => {
            if (kind === 'image') return ['image', 'multimodal'].includes(m.type) && m.imageProtocol && m.imageProtocol !== 'none'
                && (m.imageCapabilities || []).includes(st.imageOptions.operation === 'edit' ? 'i2i' : 't2i');
            return m.type === 'video' && m.videoProtocol && m.videoProtocol !== 'none';
        });
        const modelSource = () => {
            if (st.mode !== 'chat') return 'media';
            if (st.sel.model) return 'override';
            if (currentExpert() && expertModelName()) return 'expert';
            return 'default';
        };
        const effectiveModelName = () => st.mode === 'chat'
            ? (st.sel.model || expertModelName() || st.defaults.model || '')
            : (st.mediaModels[st.mode] || '');
        const effectiveMode = () => st.sel.approvalMode || st.security.approvalMode || 'AUTO';
        const effectiveAccess = () => st.sel.fileAccess || st.security.fileAccess || 'WORKSPACE_ONLY';
        const chatModels = () => st.models.filter((m) => !['image', 'video'].includes(m.type));
        const packUtils = () => Desk.capabilityPackUtils;
        const currentPacks = () => packUtils().sessionPackBindings(ctx.getSession());
        const packName = (binding) => (st.packs || []).find((p) => p.id === binding.id)?.name || binding.id;
        const roleLabel = (sess) => {
            const expert = sess && sess.expert;
            if (expert) return `角色 ${expert.expertNameSnapshot || expert.expertName || expert.expertId}`;
            return 'GLaDOS';
        };
        const webSession = () => {
            const sess = ctx.getSession();
            return sess && String(sess.id).startsWith('web:') ? sess : null;
        };
        const packIsAvailable = (pack) => pack && (!pack.availability || pack.availability.available !== false);
        const packIsEnabled = (id) => currentPacks().some((p) => p.id === id);

        function setMode(mode) {
            if (st.running || st.optimizing) return;
            st.mode = mode;
            ++st.recommendationEpoch;
            clearTimeout(st.recommendationTimer);
            ++st.thinkingEpoch;
            toolsStrip.scrollLeft = 0;
            if (mode !== 'chat' && !st.mediaModels[mode]) {
                st.mediaModels[mode] = mediaModels(mode).find((m) => m.authorized !== false)?.name || '';
            }
            renderTools();
            renderRecommendation();
            scheduleRecommendation();
            if (mode === 'chat') { scheduleRecommendation(); loadThinkingSuggestion(); }
        }

        function levelsFor(model) {
            if (!model || model.supportsThinking !== true || !model.thinkingProtocol || model.thinkingProtocol === 'none') return [];
            if (Array.isArray(model.thinkingLevels) && model.thinkingLevels.length) return model.thinkingLevels.slice();
            return model.thinkingProtocol === 'reasoning_effort' ? ['low', 'medium', 'high'] : ['default'];
        }
        function thinkingState() {
            const model = modelByName(effectiveModelName());
            const levels = levelsFor(model);
            if (!levels.length) return null;
            const canDisable = !model || model.thinkingCanDisable !== false;
            const modelDefault = levels.includes(model.thinkingDefaultLevel) ? model.thinkingDefaultLevel : levels[0];
            const defaults = { ...st.defaults, thinkingLevel: levels.includes(st.defaults.thinkingLevel) ? st.defaults.thinkingLevel : modelDefault };
            const resolved = packUtils().resolveThinkingPreference(st.sel.thinking, st.thinkingSuggestionIgnored ? null : st.thinkingSuggestion, defaults, levels, canDisable);
            return { ...resolved, levels, canDisable };
        }

        // ---------- 工具行渲染 ----------
        function renderTools() {
            const model = modelByName(effectiveModelName());
            const modelName = effectiveModelName();
            const prefix = st.mode === 'chat' ? '' : st.mode === 'image' ? '图像 · ' : '视频 · ';
            const source = modelSource();
            const sourceLabel = st.mode === 'chat' && source === 'expert' ? '专家 · ' : st.mode === 'chat' && source === 'override' ? '覆盖 · ' : '';
            const provider = model ? modelProviderLabel(model) : (source === 'expert' ? expertProviderLabel() : '');
            const shownName = modelName ? (modelName.length > 18 ? modelName.slice(0, 17) + '…' : modelName) : (st.mode === 'chat' ? '模型' : '无可用模型');
            tModel.label.textContent = prefix + sourceLabel + shownName;
            const titleName = modelName || (st.mode === 'chat' ? '服务端默认' : '无可用模型');
            const sourceText = source === 'expert' ? '跟随专家配置' : source === 'override' ? '本轮覆盖' : '';
            tModel.btn.title = `${sourceText ? sourceText + '：' : '本轮模型：'}${titleName}${provider ? '（' + provider + '）' : ''}${model && model.description ? '\n' + model.description : ''}`;
            tModel.btn.classList.toggle('on', st.mode === 'chat' ? !!st.sel.model : !!modelName);
            Object.entries(modeButtons).forEach(([id, button]) => { button.setAttribute('aria-pressed', String(id === st.mode)); });
            textarea.placeholder = placeholderText();

            const th = thinkingState();
            tThink.btn.hidden = st.mode !== 'chat' || !th;
            if (th) {
                tThink.label.textContent = th.enabled ? `思考 ${levelLabel(th.level)}` : '思考 关';
                tThink.btn.classList.toggle('on', th.enabled);
                const thinkingSource = st.thinkingSuggestionIgnored ? '已忽略能力包建议，跟随全局设置' : th.source === 'manual' ? '本轮手动覆盖' : th.source === 'pack' ? `能力包建议${th.packSource ? '：' + th.packSource : ''}（仅显示，不随请求覆盖）` : '跟随全局设置';
                tThink.btn.title = `本轮思考强度（${thinkingSource}），仅当前模型支持时显示`;
            }

            const mode = MODES.find((m) => m.id === effectiveMode()) || MODES[1];
            const outside = effectiveAccess() === 'HOST_ACCESSIBLE';
            tApproval.label.textContent = `审批 ${mode.label}${outside ? ' · 允许外部' : ''}`;
            tApproval.btn.title = `审批模式：${mode.label}（${mode.sub}） · ${outside ? '允许读取工作空间外目录' : '仅工作空间'}`;
            tApproval.btn.classList.toggle('danger', mode.id === 'FULL_AUTO');
            tApproval.btn.classList.toggle('on', !!st.sel.approvalMode || !!st.sel.fileAccess);

            const a = st.security.auditAi;
            let auditText = '审计 …';
            if (st.security.state === 'error') auditText = '审计 未知';
            else if (st.security.state === 'ok') auditText = st.auditing > 0 ? `审计 审核中` : (a.enabled ? '审计 开' : '审计 关');
            tAudit.label.textContent = auditText;
            tAudit.btn.classList.toggle('busy', st.auditing > 0);
            tAudit.btn.title = a.enabled ? `安全审计 AI 已开启${a.model ? '：' + a.model : ''}（全局设置，点击前往设置）` : '安全审计 AI 未开启（全局设置，点击前往设置）';

            const sess = ctx.getSession();
            const web = sess && String(sess.id).startsWith('web:');
            tRole.btn.hidden = st.mode !== 'chat' || !web;
            tPack.btn.hidden = st.mode !== 'chat' || !web;
            tApproval.btn.hidden = st.mode !== 'chat';
            tAudit.btn.hidden = st.mode !== 'chat';
            tRole.label.textContent = roleLabel(sess);
            tRole.btn.title = '本会话角色：选择专家或 GLaDOS';
            tRole.btn.classList.toggle('on', !!(sess && sess.expert));
            const packs = currentPacks();
            const recommendation = st.recommendation && st.mode === 'chat' && ctx.getSession() === st.recommendation.session
                && String(st.recommendation.session?.id || '').startsWith('web:') ? st.recommendation : null;
            tPack.label.textContent = packs.length ? `能力包 ${packs.length}` : '能力包';
            tPack.badge.hidden = !recommendation;
            const packTitles = [packs.length ? `已选：${packs.map(packName).join('、')}（${packs.length}/3）` : '本会话尚未选择能力包（最多 3 个）'];
            if (recommendation) packTitles.push(`推荐：${recommendation.item.name || recommendation.item.id}（${recommendation.item.reason || recommendation.item.description || '与当前任务相关'}）`);
            if (st.thinkingSuggestion) {
                const suggestion = `思考建议：${st.thinkingSuggestion.enabled === false ? '关闭' : levelLabel(st.thinkingSuggestion.level)}${st.thinkingSuggestion.source ? `（${st.thinkingSuggestion.source}）` : ''}`;
                packTitles.push(st.thinkingSuggestionIgnored ? `${suggestion}，已忽略，跟随全局设置` : st.sel.thinking ? `${suggestion}，本轮已手动覆盖` : suggestion);
            } else packTitles.push('当前没有包思考建议');
            tPack.btn.title = packTitles.join('\n');
            tPack.btn.classList.toggle('on', packs.length > 0);
            tPack.btn.classList.toggle('has-recommendation', !!recommendation);
            Desk.bus.emit('chat:workspace-access', { value: effectiveAccess(), override: st.sel.fileAccess, effectiveMode: effectiveMode() });
            requestAnimationFrame(syncToolsNav);
            updateSend();
        }

        function renderStrip() {
            strip.textContent = '';
            strip.hidden = !st.attachments.length;
            st.attachments.forEach((a, i) => {
                const isImg = a.type.startsWith('image/');
                const kind = parts.mediaKind(a.name, a.type);
                const preview = kind ? h('button.chat-chip-preview', { type: 'button', title: '预览 ' + a.name, 'aria-label': '预览 ' + a.name,
                    onclick: () => parts.previewMedia({ src: a.data, kind, name: a.name }) },
                    isImg ? h('img.chat-chip-thumb', { src: a.data, alt: '' }) : h('span.chat-chip-ico', { html: Desk.icon('file') }),
                    h('span.chat-chip-name.ellipsis', { title: a.name }, a.name)) : null;
                strip.appendChild(h('div.chat-chip', { dataset: { attachName: a.name } },
                    preview || h('span.chat-chip-ico', { html: Desk.icon('file') }),
                    preview ? null : h('span.chat-chip-name.ellipsis', { title: a.name }, a.name),
                    h('span.faint.micro', fmt.bytes(a.size)),
                    h('button.btn.btn-ghost.btn-icon.btn-sm', { type: 'button', title: '移除', 'aria-label': `移除 ${a.name}`, html: Desk.icon('x'), onclick: () => { st.attachments.splice(i, 1); renderStrip(); updateSend(); scheduleRecommendation(); } })));
            });
        }

        function clearDropMarks() {
            queueList.querySelectorAll('.chat-queue-item').forEach((node) => node.classList.remove('is-drop-before', 'is-drop-after', 'is-dragging'));
        }

        function queueItemEl(item, index, running) {
            const files = item.files || [];
            const tags = [];
            if (item.mode === 'image') tags.push('生图');
            else if (item.mode === 'video') tags.push('视频');
            if (files.length) tags.push(`${files.length} 个附件`);
            const text = String(item.text || '').trim() || (files.length ? '仅附件' : '空消息');
            const row = h('li.chat-queue-item', {
                draggable: 'true', tabindex: '0', dataset: { queueId: item.id },
                title: `${text}\n拖动或 Alt+↑/↓ 调整顺序`,
                'aria-label': `第 ${index + 1} 条待发送消息：${text}`,
            },
                h('span.chat-queue-index', String(index + 1)),
                h('span.chat-queue-drag', { 'aria-hidden': 'true', html: Desk.icon('grip-vertical') }),
                h('span.chat-queue-text', text),
                tags.length ? h('span.chat-queue-tags', ...tags.map((tag) => h('span.chat-queue-tag', tag))) : null,
                h('div.chat-queue-actions',
                    running ? null : h('button.btn.btn-ghost.btn-icon.btn-sm', { type: 'button', title: '立即发送', 'aria-label': `立即发送第 ${index + 1} 条`, html: Desk.icon('send'), onclick: (event) => { event.stopPropagation(); ctx.onQueueSend?.(item.id); } }),
                    h('button.btn.btn-ghost.btn-icon.btn-sm', { type: 'button', title: '编辑后重新发送', 'aria-label': `编辑第 ${index + 1} 条待发送消息`, html: Desk.icon('edit'), onclick: (event) => { event.stopPropagation(); editQueued(item.id); } }),
                    h('button.btn.btn-ghost.btn-icon.btn-sm', { type: 'button', title: '取消发送', 'aria-label': `取消第 ${index + 1} 条待发送消息`, html: Desk.icon('trash'), onclick: (event) => { event.stopPropagation(); ctx.onQueueRemove?.(item.id); } })));
            row.addEventListener('dragstart', (event) => {
                draggingId = item.id;
                row.classList.add('is-dragging');
                if (event.dataTransfer) {
                    event.dataTransfer.effectAllowed = 'move';
                    try { event.dataTransfer.setData('text/plain', item.id); } catch (_) { /* 部分环境为只读 dataTransfer */ }
                }
            });
            row.addEventListener('dragover', (event) => {
                if (!draggingId || draggingId === item.id) return;
                event.preventDefault();
                if (event.dataTransfer) event.dataTransfer.dropEffect = 'move';
                const rect = row.getBoundingClientRect();
                const after = event.clientY > rect.top + rect.height / 2;
                row.classList.toggle('is-drop-before', !after);
                row.classList.toggle('is-drop-after', after);
            });
            row.addEventListener('dragleave', () => { row.classList.remove('is-drop-before', 'is-drop-after'); });
            row.addEventListener('drop', (event) => {
                if (!draggingId || draggingId === item.id) return;
                event.preventDefault();
                const rect = row.getBoundingClientRect();
                const after = event.clientY > rect.top + rect.height / 2;
                const id = draggingId;
                clearDropMarks();
                ctx.onQueueReorder?.(id, item.id, after);
            });
            row.addEventListener('dragend', () => { draggingId = ''; clearDropMarks(); });
            row.addEventListener('keydown', (event) => {
                if (!event.altKey || (event.key !== 'ArrowUp' && event.key !== 'ArrowDown')) return;
                event.preventDefault();
                ctx.onQueueMove?.(item.id, event.key === 'ArrowUp' ? -1 : 1);
            });
            return row;
        }

        // 队列来自会话对象（chat.js 维护），输入区只负责呈现与交互，不持有发送逻辑。
        function renderQueue(force) {
            const sess = ctx.getSession();
            const items = sess && Array.isArray(sess.queue) ? sess.queue : [];
            const running = !!st.running;
            const paused = !!(sess && sess.queuePaused);
            const signature = items.map((item) => item.id).join(',') + '|' + (running ? 'r' : 'i') + '|' + (paused ? 'p' : 'a');
            if (!force && signature === queueSignature) return;
            queueSignature = signature;
            queueEl.hidden = !items.length;
            if (!items.length) { queueList.replaceChildren(); queueCount.textContent = ''; return; }
            queueCount.textContent = `${items.length} 条`;
            queueHint.textContent = running ? '回复结束后自动按顺序发送 · 可拖动调整'
                : paused ? '上一轮未正常结束，确认后继续发送' : '可调整顺序、编辑或取消';
            queueSendNext.hidden = running;
            queueSendNext.textContent = paused ? '继续发送' : '发送下一条';
            queueList.replaceChildren(...items.map((item, index) => queueItemEl(item, index, running)));
        }

        function editQueued(id) {
            const item = ctx.onQueueTake?.(id);
            if (!item) return;
            // 生图/视频消息回到对应模式，避免提示词被当成普通聊天发出。
            if ((item.mode === 'image' || item.mode === 'video') && item.mode !== st.mode && !st.running && !st.optimizing) setMode(item.mode);
            invalidateOptimize();
            const current = textarea.value;
            const text = String(item.text || '');
            textarea.value = current.trim() && text ? text + '\n' + current : (text || current);
            st.attachments = (item.files || []).concat(st.attachments);
            autoGrow(); renderStrip(); updateSend();
            textarea.focus();
        }

        function placeholderText() {
            const disabled = ctx.inputDisabledReason?.() || '';
            if (disabled) return disabled;
            if (st.running) return '回复生成中，Enter 加入待发送队列';
            if (st.mode === 'image') return '描述想要生成的图片';
            if (st.mode === 'video') return '描述想要生成的视频';
            return '输入消息，Enter 发送，Shift+Enter 换行';
        }

        function updateSend() {
            const disabledReason = ctx.inputDisabledReason?.() || '';
            toolbar.disabled = !!disabledReason;
            if (disabledReason && activeMenu) { activeMenu(); activeMenu = null; }
            strip.querySelectorAll('button').forEach((button) => { button.disabled = !!disabledReason; });
            textarea.disabled = !!disabledReason;
            textarea.placeholder = placeholderText();
            tAttach.btn.disabled = !!disabledReason;
            fileInput.disabled = !!disabledReason;
            const hasPayload = textarea.value.trim().length > 0 || st.attachments.length > 0;
            // 与 Web 控制台一致：生成中没有输入时主按钮是「停止」，有输入时是「加入待发送队列」。
            // Desktop 把停止按钮独立成带文字的按钮，因此两者可以同时出现，不牺牲停止能力。
            sendBtn.hidden = st.running && !hasPayload;
            sendBtn.disabled = !!disabledReason || st.optimizing || !hasPayload || (st.mode !== 'chat' && !effectiveModelName());
            sendBtn.title = st.running ? '加入待发送队列（Enter）' : '发送（Enter）';
            sendBtn.setAttribute('aria-label', st.running ? '加入待发送队列' : '发送');
            Object.values(modeButtons).forEach((button) => { button.disabled = st.running || st.optimizing; });
            const boundAdapter = syncAdapterParameters();
            imageParameters.hidden = st.mode !== 'image' || boundAdapter;
            videoParameters.hidden = st.mode !== 'video' || boundAdapter;
            Object.entries(imageOps).forEach(([id, button]) => { button.setAttribute('aria-pressed', String(id === st.imageOptions.operation)); button.disabled = st.running || st.optimizing; });
            const imageModel = modelByName(st.mediaModels.image);
            const protocol = String(imageModel?.imageProtocol || '').toLowerCase();
            negativePrompt.disabled = st.running || !['dashscope', 'sd_webui', 'comfyui'].includes(protocol);
            negativePrompt.title = negativePrompt.disabled ? '当前模型协议不支持负面提示词' : '负面提示词';
            const maskLimit = imageModel?.mediaAdapter?.snapshot?.operations?.[imageModel.mediaAdapter.operation]?.inputs?.mask;
            maskControls.hidden = st.mode !== 'image' || (boundAdapter && !(maskLimit?.max > 0));
            maskButton.disabled = st.running || st.optimizing || (boundAdapter ? !(maskLimit?.max > 0) : st.imageOptions.operation !== 'edit' || protocol !== 'openai_images' || st.attachments.filter((f) => f.type.startsWith('image/')).length !== 1);
            maskButton.title = maskButton.disabled ? '遮罩需要 OpenAI Images 修图模型和一张参考图片' : '选择遮罩图片';
            maskName.textContent = st.imageOptions.mask?.name || '';
            maskClear.hidden = !st.imageOptions.mask;
            requestAnimationFrame(syncToolsNav);
            [imageSize, imageCount, videoDuration, videoResolution, maskClear].forEach((control) => { control.disabled = st.running || st.optimizing; });
            optimizeBtn.hidden = !st.optimizeAvailable;
            optimizeBtn.disabled = !!disabledReason || st.running || st.optimizing || !textarea.value.trim();
            stopBtn.hidden = !st.running;
            const sess = ctx.getSession();
            const channel = sess && sess.server && sess.server.protected === true && !String(sess.id).startsWith('web:');
            const queued = sess && Array.isArray(sess.queue) ? sess.queue.length : 0;
            taskStatus.hidden = !st.running;
            taskStatus.textContent = st.running
                ? `正在生成回复…${queued ? ` · 已暂存 ${queued} 条` : ''}${hasPayload ? ' · Enter 加入待发送队列' : ''}`
                : '';
            // 排队中的「回复结束后按顺序自动发送」不再占位：队列条数与「Enter 加入待发送队列」已在状态行给出。
            hint.textContent = disabledReason || (channel ? '回复将同步发送至渠道' : '');
            hint.hidden = !hint.textContent;
            renderQueue();
        }

        function autoGrow() {
            const maxHeight = 300;
            textarea.style.height = 'auto';
            const contentHeight = textarea.scrollHeight;
            textarea.style.height = Math.min(contentHeight, maxHeight) + 'px';
            textarea.style.overflowY = contentHeight > maxHeight ? 'auto' : 'hidden';
        }

        // ---------- 附件 ----------
        async function addFiles(files) {
            if (ctx.inputDisabledReason?.()) return;
            const list = Array.from(files || []);
            for (const f of list) {
                if (st.attachments.length >= MAX_FILES) { Desk.ui.toast(`最多一次添加 ${MAX_FILES} 个附件`, 'warning'); break; }
                const name = f.name || `粘贴的图片-${Date.now()}.png`;
                if (!ALLOWED_EXT.test(name)) { Desk.ui.toast(`不支持的附件类型：${name}`, 'warning'); continue; }
                if (st.mode === 'video' && VIDEO_EXT.test(name)) {
                    if (!['edit', 'reference'].includes(modelByName(effectiveModelName())?.videoInputMode)) { Desk.ui.toast('所选视频模型不支持视频附件', 'warning'); continue; }
                    if (!/\.mp4$/i.test(name)) { Desk.ui.toast('视频附件仅支持 MP4 格式', 'warning'); continue; }
                    if (st.attachments.some((item) => VIDEO_EXT.test(item.name))) { Desk.ui.toast('每次只能上传一个视频附件', 'warning'); continue; }
                }
                const size = f.size != null ? f.size : (f.bytes ? f.bytes.length : 0);
                if (size > MAX_FILE) { Desk.ui.toast(`${name} 超过 10MB 限制`, 'warning'); continue; }
                if (f.error) { Desk.ui.toast(`${name}：${f.error}`, 'warning'); continue; }
                try {
                    const type = f.type && f.type !== 'application/octet-stream' ? f.type : mimeOf(name);
                    const blob = f instanceof Blob ? f.slice(0, f.size, type) : new Blob([f.bytes], { type });
                    const data = await toDataUrl(blob);
                    if (ctx.inputDisabledReason?.()) break;
                    st.attachments.push({ name, type: (IMAGE_EXT.test(name) && !type.startsWith('image/')) || (/\.mp4$/i.test(name) && type !== 'video/mp4') ? mimeOf(name) : type, size, data: /\.mp4$/i.test(name) ? data.replace(/^data:[^;,]*/, 'data:video/mp4') : data });
                } catch (err) {
                    Desk.ui.toast(`读取 ${name} 失败：${err.message}`, 'error');
                }
            }
            renderStrip();
            updateSend();
            scheduleRecommendation();
        }

        async function pickFiles() {
            if (window.glaDOS && window.glaDOS.pickFiles) {
                try {
                    const r = await window.glaDOS.pickFiles({ filters: [{ name: '支持的附件', extensions: ['png', 'jpg', 'jpeg', 'gif', 'webp', 'txt', 'md', 'markdown', 'json', 'pdf', 'doc', 'docx', 'xls', 'xlsx', 'ppt', 'pptx', 'mp4', 'm4v', 'webm', 'mov', 'avi', 'mkv', 'mpeg', 'mpg', '3gp', 'mp3', 'm4a', 'aac', 'wav', 'ogg', 'oga', 'opus', 'flac'] }] });
                    if (r && r.files && r.files.length) await addFiles(r.files);
                } catch (err) { Desk.ui.toast('选择文件失败：' + err.message, 'error'); }
            } else {
                fileInput.click();
            }
        }
        fileInput.addEventListener('change', () => { addFiles(fileInput.files); fileInput.value = ''; });

        // ---------- 工具菜单 ----------
        function openModelMenu() {
            const models = st.mode === 'chat' ? chatModels() : mediaModels(st.mode);
            const expert = st.mode === 'chat' ? currentExpert() : null;
            const source = modelSource();
            const items = [{ head: expert ? '专家聊天模型' : st.mode === 'chat' ? '本轮使用的聊天模型' : st.mode === 'image' ? '生图模型' : '视频模型' }];
            if (expert) {
                const name = expertModelName();
                const provider = expertProviderLabel();
                items.push({
                    label: '跟随专家配置',
                    checked: source === 'expert' || (!name && source === 'default'),
                    sub: name ? [name, provider].filter(Boolean).join(' · ') : '专家未指定模型，使用全局默认',
                    onClick: () => selectModel(null),
                }, { sep: true }, { head: '本轮覆盖模型' });
            }
            if (!models.length) items.push({ label: '模型列表读取失败或为空', disabled: true });
            models.forEach((m) => {
                const provider = modelProviderLabel(m);
                const status = m.authorized === false ? '未授权' : (st.mode === 'chat' && !expert && m.name === st.defaults.model ? '默认' : '');
                items.push({
                    label: m.name, searchText: [m.name, m.provider, provider, m.model].filter(Boolean).join(' '), checked: effectiveModelName() === m.name, disabled: m.authorized === false,
                    sub: [provider, status].filter(Boolean).join(' · '),
                    onClick: () => selectModel(m.name),
                });
            });
            if (st.mode === 'chat' && st.sel.model) {
                items.push({ sep: true }, { label: expert ? '恢复专家配置' : '恢复默认模型', searchable: false, onClick: () => selectModel(null) });
            }
            activeMenu = Desk.ui.menu(tModel.btn, items, { minWidth: 300, search: '搜索模型或提供商' });
        }
        function selectModel(name) {
            if (st.mode === 'chat') st.sel.model = name;
            else st.mediaModels[st.mode] = name || '';
            renderTools();
            loadThinkingSuggestion();
        }

        function openThinkMenu() {
            const th = thinkingState();
            if (!th) return;
            const selectThinking = (thinking) => {
                st.thinkingSuggestionIgnored = false;
                st.sel.thinking = thinking;
                renderTools();
            };
            const items = [{ head: '本轮思考强度' }];
            if (th.canDisable) items.push({ label: '关闭', checked: !th.enabled, onClick: () => selectThinking({ enabled: false, level: th.level }) });
            th.levels.forEach((lv) => items.push({
                label: levelOption(lv), checked: th.enabled && th.level === lv,
                onClick: () => selectThinking({ enabled: true, level: lv }),
            }));
            if (st.sel.thinking) items.push({ sep: true }, { label: '跟随全局思考设置', onClick: () => { st.sel.thinking = null; renderTools(); } });
            activeMenu = Desk.ui.menu(tThink.btn, items, { minWidth: 180 });
        }

        async function selectMode(id) {
            if (id === 'FULL_AUTO' && effectiveMode() !== 'FULL_AUTO') {
                const ok = await Desk.ui.confirm({
                    title: '切换到全自动', danger: true, confirmLabel: '我了解风险，切换',
                    message: '全自动模式下，AI 与子 Agent 的授权请求将全部自动放行（身份与完整性硬闸门仍生效）。仅在你完全信任当前任务时使用。',
                });
                if (!ok) return;
            }
            st.sel.approvalMode = id;
            // 全自动/自动的范围跟随模式锁定（见 approval-modes.js），本轮覆盖也不能
            // 让用户单独选出 AUTO+外部 / FULL_AUTO+仅工作空间 这种组合。
            const lock = Desk.approvalModeScopeLock(id);
            if (lock) st.sel.fileAccess = lock.forced;
            renderTools();
        }
        function openApprovalMenu() {
            const lock = Desk.approvalModeScopeLock(effectiveMode());
            const items = [{ head: '本轮审批模式' }, ...MODES.map((m) => ({ label: m.label, sub: m.sub, checked: effectiveMode() === m.id, onClick: () => selectMode(m.id) }))];
            items.push({ sep: true }, { head: '本轮工作空间访问范围' },
                { label: '仅工作空间', checked: effectiveAccess() === 'WORKSPACE_ONLY', disabled: !!lock, onClick: () => setAccess('WORKSPACE_ONLY') },
                { label: '允许读取工作空间外目录', sub: lock ? lock.hint : '仅本轮读取与目录查看', checked: effectiveAccess() === 'HOST_ACCESSIBLE', disabled: !!lock, onClick: () => setAccess('HOST_ACCESSIBLE') });
            if (st.sel.approvalMode || st.sel.fileAccess) items.push({ sep: true }, { label: '跟随全局审批设置', onClick: () => { st.sel.approvalMode = null; st.sel.fileAccess = null; renderTools(); } });
            activeMenu = Desk.ui.menu(tApproval.btn, items, { minWidth: 280 });
        }

        function setAccess(value) {
            if (Desk.approvalModeScopeLock(effectiveMode())) return;
            st.sel.fileAccess = value;
            renderTools();
        }
        Desk.bus.on('chat:set-workspace-access', (value) => {
            if (value === null || value === 'WORKSPACE_ONLY' || value === 'HOST_ACCESSIBLE') setAccess(value);
        });

        function invalidateOptimize() {
            st.optimizeEpoch++;
            st.optimizing = false;
            if (st.optimizeDialog) { const dialog = st.optimizeDialog; st.optimizeDialog = null; dialog.close(); }
            updateSend();
        }
        async function optimizePrompt() {
            const sess = ctx.getSession();
            const original = textarea.value;
            if (!sess || !original.trim() || st.running || st.optimizing || !st.optimizeAvailable) return;
            const epoch = ++st.optimizeEpoch;
            st.optimizing = true; updateSend();
            const controller = new AbortController();
            const timer = setTimeout(() => controller.abort(), 60000);
            try {
                const data = await Desk.api.json('/api/prompt/optimize', { method: 'POST', body: { text: original }, signal: controller.signal });
                if (epoch !== st.optimizeEpoch || ctx.getSession() !== sess || textarea.value !== original) return;
                const optimized = data && data.optimizedText;
                if (typeof optimized !== 'string' || !optimized.trim()) throw new Error('优化模型未返回文案');
                const body = h('div.chat-prompt-compare',
                    h('section', h('strong', '原文'), h('pre', original)),
                    h('section', h('strong', '优化后'), h('pre', optimized)));
                st.optimizeDialog = Desk.ui.modal({ title: '确认 AI 优化描述', body, wide: true,
                    actions: [{ label: '保留原文' }, { label: '使用优化后文案', kind: 'primary', onClick: () => {
                        if (epoch !== st.optimizeEpoch || ctx.getSession() !== sess || textarea.value !== original) return;
                        sess.promptOptimization = { original, optimized };
                        textarea.value = optimized; autoGrow();
                    } }],
                    onClose: () => { if (epoch === st.optimizeEpoch) { st.optimizeDialog = null; st.optimizing = false; updateSend(); } },
                });
            } catch (error) {
                if (epoch === st.optimizeEpoch) Desk.ui.toast('优化描述失败：' + (error.name === 'AbortError' ? '请求超时' : error.message), 'error');
                if (epoch === st.optimizeEpoch) { st.optimizing = false; updateSend(); }
            } finally { clearTimeout(timer); }
        }

        function openRoleMenu() {
            const sess = webSession();
            if (!sess) return;
            const roleList = h('div.menu-list.chat-role-menu', h('div.menu-head', '本会话角色'));
            const roleItem = ({ label, sub, checked, disabled, onClick }) => {
                const button = h('button.menu-item', { type: 'button', role: 'menuitemradio', 'aria-checked': String(!!checked), disabled: !!disabled },
                    checked ? h('span', { html: Desk.icon('check') }) : h('span', { style: { width: '16px' } }),
                    h('span', label), sub ? h('span.menu-sub', sub) : null);
                button.addEventListener('click', onClick);
                return button;
            };
            let close = () => {};
            roleList.appendChild(roleItem({ label: 'GLaDOS（默认）', checked: !sess.expert, onClick: () => { close(); selectRole(null); } }));
            (st.experts || []).forEach((e) => {
                const ok = e.availableForIdentityChat === true;
                roleList.appendChild(roleItem({
                    label: e.name || e.id, checked: !!(sess.expert && sess.expert.expertId === e.id), disabled: !ok,
                    sub: ok ? (e.model || '') : (e.promptConfigured === false ? '未配身份' : '已停用'),
                    onClick: () => { if (ok) { close(); selectRole(e); } },
                }));
            });
            close = Desk.ui.popover(tRole.btn, roleList, { minWidth: 280, className: 'chat-role-menu-popover' });
            activeMenu = close;
        }

        async function openPackMenu() {
            const sess = webSession();
            if (!sess) return;
            const epoch = st.packEpoch;
            if (st.packs === null && !st.packBusy) {
                st.packBusy = true;
                try {
                    const r = await Desk.api.get('/api/capability-packs');
                    if (epoch !== st.packEpoch || ctx.getSession() !== sess) return;
                    st.packs = (r && r.packs) || [];
                    st.packDefaults = (r && r.defaults) || [];
                } catch (e) { Desk.ui.toast('读取能力包失败：' + e.message, 'error'); return; }
                finally { st.packBusy = false; }
            }
            if (ctx.getSession() !== sess || epoch !== st.packEpoch) return;
            const packList = h('div.menu-list.chat-pack-menu-list');
            const thinkingList = h('div.menu-list.chat-pack-thinking-menu', h('div.menu-head', '思考建议'));
            const content = h('div.chat-pack-menu', packList, h('div.menu-sep'), thinkingList);
            const packItem = ({ label, sub, checked, disabled, state, unavailable, onClick }) => {
                const button = h('button.menu-item', { type: 'button', role: 'menuitemcheckbox', 'aria-checked': String(!!checked), disabled: !!disabled, class: checked ? 'is-selected' : '' },
                    h('span.chat-pack-checkbox', { 'aria-hidden': 'true', html: checked ? Desk.icon('check') : '' }),
                    h('span.chat-pack-item-label', { title: label }, label),
                    h('span.chat-pack-item-state', state || (checked ? '已选' : '可选')),
                    h('span.menu-sub', sub || ''));
                button.addEventListener('click', onClick);
                return h('div.chat-pack-item', button,
                    unavailable ? h('button.chat-pack-configure', { type: 'button', title: '前往模型与服务配置缺失依赖', onclick: (event) => {
                        event.stopPropagation();
                        activeMenu?.();
                        Desk.nav('settings', { tab: 'model' });
                    } }, '去配置') : null);
            };
            const drawPacks = () => {
                const selected = currentPacks();
                packList.replaceChildren(
                    h('div.menu-head', `本会话能力包（${selected.length}/3）`),
                    h('div.chat-pack-selected-summary', { 'aria-live': 'polite', 'aria-atomic': 'true' },
                        selected.length ? `已选：${selected.map(packName).join('、')}` : '尚未选择能力包',
                        st.packBusy ? h('span.chat-pack-save-status', '保存中…') : null));
                const packs = st.packs || [];
                if (!packs.length) packList.appendChild(h('div.menu-head', '暂无可用能力包'));
                packs.forEach((p) => {
                    const enabled = packIsEnabled(p.id);
                    const unavailable = !packIsAvailable(p);
                    const full = selected.length >= packUtils().MAX_CAPABILITY_PACKS && !enabled;
                    const sub = [p.description, p.thinkingLevel ? `思考建议：${{ high: '深度', medium: '中等', low: '轻量' }[p.thinkingLevel] || p.thinkingLevel}` : '',
                        unavailable ? `缺少依赖：${(p.availability?.missing || []).join('；')}` : '', full ? '最多选择 3 个' : ''].filter(Boolean).join(' · ');
                    packList.appendChild(packItem({ label: p.name || p.id, sub, checked: enabled,
                        disabled: unavailable || full || st.packBusy,
                        state: unavailable ? '缺依赖' : full ? '已满' : '', unavailable,
                        onClick: () => toggleSessionPack(p, !enabled) }));
                });
            };
            const drawThinking = () => {
                const suggestion = st.thinkingSuggestion;
                thinkingList.replaceChildren(h('div.menu-head', '思考建议'));
                if (!suggestion) {
                    thinkingList.appendChild(h('div.chat-pack-menu-empty', '当前没有包思考建议'));
                    return;
                }
                const th = thinkingState();
                const level = suggestion.enabled === false ? '关闭' : levelLabel(suggestion.level);
                const status = st.thinkingSuggestionIgnored ? '已忽略，跟随全局设置'
                    : st.sel.thinking || th?.source === 'manual' ? '本轮已手动覆盖，包建议仍保留' : `本轮思考强度：${level}${suggestion.source ? `（来自${suggestion.source}）` : ''}`;
                thinkingList.appendChild(h('div.chat-pack-thinking-summary',
                    h('span.chat-pack-thinking-status', status)));
                const action = h('button.btn.btn-sm', { type: 'button' }, st.thinkingSuggestionIgnored ? '恢复包建议' : '忽略包建议，跟随全局设置');
                action.addEventListener('click', (event) => {
                    event.stopPropagation();
                    st.thinkingSuggestionIgnored = !st.thinkingSuggestionIgnored;
                    if (st.thinkingSuggestionIgnored) st.sel.thinking = null;
                    renderTools(); drawThinking();
                });
                thinkingList.appendChild(h('div.chat-pack-thinking-actions', action));
            };
            const draw = () => { drawPacks(); drawThinking(); };
            draw();
            const close = Desk.ui.popover(tPack.btn, content, { minWidth: 360, className: 'chat-pack-menu-popover' });
            activeMenu = close;
            packMenuRefresh = () => {
                if (!content.isConnected) { packMenuRefresh = null; if (activeMenu === close) activeMenu = null; return; }
                draw();
            };
            async function toggleSessionPack(pack, enabled) {
                if (st.packBusy || ctx.getSession() !== sess) return;
                const change = packUtils().togglePackBinding(currentPacks(), { ...pack, enabledBy: 'user' }, enabled);
                if (!change.ok) { Desk.ui.toast('每个会话最多启用 3 个能力包', 'warning'); return; }
                st.packBusy = true; drawPacks();
                try {
                    await ctx.ensureServerSession(sess);
                    const result = await Desk.api.put(`/api/sessions/${encodeURIComponent(sess.id)}/capability-packs`, { packs: change.packs });
                    if (ctx.getSession() !== sess) return;
                    packUtils().syncSessionPackBindings(sess, result.capabilityPacks || change.packs);
                    st.recommendationSession = null;
                    renderTools(); drawPacks(); loadThinkingSuggestion();
                    if (enabled) await confirmPackMcp(pack, result.capabilityPacks || []);
                    if (st.recommendation?.item.id === pack.id) clearRecommendation();
                    ctx.onSessionsChanged();
                } catch (e) { Desk.ui.toast('更新会话能力包失败：' + e.message, 'error'); }
                finally { st.packBusy = false; if (content.isConnected) drawPacks(); }
            }
        }
        async function confirmPackMcp(pack, bindings) {
            const binding = (bindings || currentPacks()).find((item) => item.id === pack.id);
            const consents = binding?.mcpConsents || {};
            if (!Array.isArray(pack.mcpServers) || !pack.mcpServers.length) return;
            for (const server of pack.mcpServers) {
                if (consents[server.name] === true || server.consented) continue;
                const ok = await Desk.ui.confirm({ title: `允许能力包连接 MCP：${server.name}`,
                    message: `「${pack.name || pack.id}」声明了外部 MCP 服务 ${server.name}（${server.endpoint || '地址未提供'}）。\n这是一项独立的网络权限；确认后下一轮连接并展示其工具。不会自动启用其他 MCP 服务。`,
                    confirmLabel: '允许此服务', danger: false });
                if (!ok) continue;
                const result = await Desk.api.post(`/api/capability-packs/${encodeURIComponent(pack.id)}/mcp-consent`,
                    { sessionKey: webSession().id, server: server.name, confirmed: true });
                server.consented = result.consented === true;
                Desk.ui.toast(`MCP「${server.name}」已同意，下一轮生效`, 'success');
            }
        }
        async function selectRole(expert) {
            const sess = ctx.getSession();
            if (!sess) return;
            try {
                await ctx.ensureServerSession(sess);
                const base = `/api/sessions/${encodeURIComponent(sess.id)}/expert-identity`;
                if (!expert) {
                    await Desk.api.del(base);
                    sess.expert = null;
                    Desk.ui.toast('已切回 GLaDOS，后续消息不再注入专家身份', 'success');
                } else {
                    const r = await Desk.api.put(base, { expertId: expert.id, createdFrom: 'role_selector' });
                    sess.expert = { expertId: r.expertId, expertNameSnapshot: r.expertName };
                    Desk.ui.toast(`即将使用「${r.expertName}」的预置身份，已有消息不会被改写`, 'success');
                }
                st.sel.model = null;
                st.sel.thinking = null;
                st.thinkingSuggestionIgnored = false;
                renderTools();
                loadThinkingSuggestion();
                ctx.onSessionsChanged();
            } catch (err) {
                Desk.ui.toast('角色切换失败：' + err.message, 'error');
            }
        }

        tAttach.btn.addEventListener('click', pickFiles);
        tRole.btn.addEventListener('click', openRoleMenu);
        tPack.btn.addEventListener('click', openPackMenu);
        tModel.btn.addEventListener('click', openModelMenu);
        tThink.btn.addEventListener('click', openThinkMenu);
        tApproval.btn.addEventListener('click', openApprovalMenu);
        tAudit.btn.addEventListener('click', () => Desk.nav('settings', { tab: 'security', focus: 'audit' }));

        // ---------- 能力包推荐 / 思考预选 ----------
        function clearRecommendation() {
            st.recommendation = null;
            renderRecommendation();
        }
        function hideRecommendation() {
            clearRecommendation();
        }
        function renderRecommendation() {
            const recommendation = st.recommendation;
            const show = !!recommendation && st.mode === 'chat' && ctx.getSession() === recommendation.session
                && String(recommendation.session?.id || '').startsWith('web:');
            recommendationEl.hidden = !show;
            recommendationEl.replaceChildren();
            if (!show) {
                renderTools();
                packMenuRefresh?.();
                return;
            }
            const item = recommendation.item;
            const busy = recommendation.busy === true;
            recommendationEl.append(
                h('span.chat-pack-recommendation-icon', { html: Desk.icon('sparkles') }),
                h('div.chat-pack-recommendation-main',
                    h('div.chat-pack-recommendation-title', `推荐能力包：${item.name || item.id}`),
                    h('div.chat-pack-recommendation-desc', { title: item.description || '' }, item.reason || item.description || '与当前任务相关')),
                h('div.chat-pack-recommendation-actions',
                    h('button.btn.btn-sm', { type: 'button', disabled: busy, onclick: () => enableRecommendation(recommendation) }, busy ? '启用中…' : '启用'),
                    h('button.btn.btn-sm', { type: 'button', disabled: busy, title: '本次忽略此能力包推荐', onclick: () => ignoreRecommendation(recommendation, false) }, '忽略'),
                    h('select.select.chat-pack-recommendation-more', { disabled: busy, 'aria-label': '更多推荐选项', onchange: (event) => {
                        if (event.target.value === 'dismiss') ignoreRecommendation(recommendation, true);
                        event.target.value = '';
                    } }, h('option', { value: '' }, '更多'), h('option', { value: 'dismiss' }, '不再推荐此包'))));
            renderTools();
            packMenuRefresh?.();
        }
        function scheduleRecommendation() {
            clearTimeout(st.recommendationTimer);
            const sess = webSession();
            const text = textarea.value.trim();
            if (!sess || st.mode !== 'chat' || (!text && !st.attachments.length)) return;
            const sessionKey = sess.id;
            const attachments = st.attachments.map((a) => ({ name: a.name, type: a.type }));
            st.recommendationTimer = setTimeout(async () => {
                const epoch = ++st.recommendationEpoch;
                st.recommending = true;
                try {
                    const result = await Desk.api.post('/api/capability-packs/recommend', { text, attachments, sessionKey });
                    if (epoch !== st.recommendationEpoch || ctx.getSession() !== sess || sess.id !== sessionKey || st.mode !== 'chat') return;
                    const item = (result && result.recommendations || []).find((r) => r && r.id && !packIsEnabled(r.id)
                        && (!st.ignoredRecommendations.has(r.id) || st.recommendationSessionIgnored === r.id));
                    if (!item) return; // 保留当前尚未处理的推荐，不被空结果或重复输入冲掉。
                    if (st.recommendation?.item.id === item.id) return;
                    st.recommendation = { item, session: sess, busy: false };
                    renderRecommendation();
                } catch (_) {
                    // 推荐是辅助信息：网络/后端错误不阻塞输入，也不清掉尚未处理的卡片。
                } finally { if (epoch === st.recommendationEpoch) st.recommending = false; }
            }, 400);
        }
        async function enableRecommendation(recommendation) {
            const sess = recommendation.session;
            const item = recommendation.item;
            if (recommendation.busy || ctx.getSession() !== sess) return;
            recommendation.busy = true; renderRecommendation();
            try {
                await ctx.ensureServerSession(sess);
                const pack = (st.packs || []).find((p) => p.id === item.id) || { id: item.id };
                const change = packUtils().togglePackBinding(currentPacks(), { ...pack, enabledBy: 'recommendation' }, true);
                if (!change.ok) { Desk.ui.toast('每个会话最多启用 3 个能力包，请先在能力包菜单中移除一个', 'warning', 4500); return; }
                const result = await Desk.api.put(`/api/sessions/${encodeURIComponent(sess.id)}/capability-packs`, { packs: change.packs });
                if (ctx.getSession() !== sess) return;
                packUtils().syncSessionPackBindings(sess, result.capabilityPacks || change.packs);
                st.recommendationSession = null;
                if (st.recommendation === recommendation) clearRecommendation();
                renderTools(); loadThinkingSuggestion(); ctx.onSessionsChanged();
                Desk.ui.toast(`已启用「${item.name || item.id}」，当前发送及后续消息生效`, 'success');
            } catch (e) { Desk.ui.toast('启用能力包失败：' + e.message, 'error'); }
            finally { recommendation.busy = false; if (st.recommendation === recommendation) renderRecommendation(); }
        }
        async function ignoreRecommendation(recommendation, permanent) {
            if (recommendation.busy || ctx.getSession() !== recommendation.session) return;
            const id = recommendation.item.id;
            if (permanent) {
                st.ignoredRecommendations.add(id);
                recommendation.busy = true; renderRecommendation();
                try {
                    await Desk.api.post(`/api/capability-packs/${encodeURIComponent(id)}/dismiss`,
                        { sessionKey: recommendation.session.id, permanent: true });
                    if (st.recommendation === recommendation) clearRecommendation();
                    Desk.ui.toast(`已忽略「${recommendation.item.name || id}」，不再推荐此包`, 'success');
                } catch (e) { Desk.ui.toast('保存推荐偏好失败：' + e.message, 'error'); }
                finally { recommendation.busy = false; if (st.recommendation === recommendation) renderRecommendation(); }
                return;
            }
            if (st.ignoredRecommendations.has(id)) {
                recommendation.busy = true; renderRecommendation();
            }
            try {
                if (st.ignoredRecommendations.has(id)) {
                    await Desk.api.post(`/api/capability-packs/${encodeURIComponent(id)}/dismiss`,
                        { sessionKey: recommendation.session.id, permanent: false });
                } else {
                    st.ignoredRecommendations.add(id);
                    st.recommendationSessionIgnored = id;
                }
                if (ctx.getSession() === recommendation.session && st.recommendation === recommendation) clearRecommendation();
                Desk.ui.toast(`已忽略「${recommendation.item.name || id}」的本次推荐`, 'success');
            } catch (e) { Desk.ui.toast('忽略推荐失败：' + e.message, 'error'); }
            finally { recommendation.busy = false; if (st.recommendation === recommendation) renderRecommendation(); }
        }
        async function loadThinkingSuggestion() {
            const epoch = ++st.thinkingEpoch;
            const sess = webSession();
            const model = effectiveModelName();
            if (!sess || st.mode !== 'chat' || !model) {
                st.thinkingSuggestion = null; renderTools(); return;
            }
            try {
                const result = await Desk.api.get(`/api/capability-packs/reasoning?sessionKey=${encodeURIComponent(sess.id)}&model=${encodeURIComponent(model)}`);
                if (epoch !== st.thinkingEpoch || ctx.getSession() !== sess || effectiveModelName() !== model || st.mode !== 'chat') return;
                st.thinkingSuggestion = result && result.suggestion && typeof result.suggestion.level === 'string' ? result.suggestion : null;
            } catch (_) {
                if (epoch !== st.thinkingEpoch) return;
                st.thinkingSuggestion = null;
            }
            renderTools();
        }
        async function refreshForSession() {
            const sess = ctx.getSession();
            if (sess && sess === st.recommendationSession && st.packs !== null) { renderTools(); scheduleRecommendation(); return; }
            st.recommendationSession = sess || null;
            const epoch = ++st.packEpoch;
            clearTimeout(st.recommendationTimer);
            ++st.recommendationEpoch;
            ++st.thinkingEpoch;
            st.ignoredRecommendations.clear();
            st.recommendationSessionIgnored = null;
            clearRecommendation();
            st.packs = null;
            st.thinkingSuggestion = null;
            st.thinkingSuggestionIgnored = false;
            renderTools();
            if (!webSession()) return;
            const reasoning = loadThinkingSuggestion();
            st.packBusy = true;
            try {
                const r = await Desk.api.get(`/api/capability-packs?sessionKey=${encodeURIComponent(sess.id)}`);
                if (epoch !== st.packEpoch || ctx.getSession() !== sess) return;
                st.packs = (r && r.packs) || [];
                st.packDefaults = (r && r.defaults) || [];
                renderTools();
                scheduleRecommendation();
            } catch (_) { if (epoch === st.packEpoch && ctx.getSession() === sess) st.packs = []; }
            finally { if (epoch === st.packEpoch) st.packBusy = false; }
            await reasoning;
        }

        // ---------- 输入 ----------
        optimizeBtn.addEventListener('click', optimizePrompt);
        textarea.addEventListener('input', () => {
            const sess = ctx.getSession();
            if (sess) sess.promptOptimization = null;
            if (st.optimizing) invalidateOptimize();
            autoGrow(); updateSend();
            scheduleRecommendation();
        });
        textarea.addEventListener('keydown', (e) => {
            if (e.key !== 'Enter' || e.shiftKey || e.altKey) return;
            // 输入法组合态（拼音选词等）下的 Enter 只用于确认候选词，绝不发送
            if (e.isComposing || e.keyCode === 229) return;
            e.preventDefault();
            submit();
        });
        textarea.addEventListener('paste', (e) => {
            const files = Array.from((e.clipboardData && e.clipboardData.files) || []).filter((f) => f.type.startsWith('image/'));
            if (files.length) { e.preventDefault(); addFiles(files); }
        });
        sendBtn.addEventListener('click', submit);
        stopBtn.addEventListener('click', () => ctx.onStop());

        function submit() {
            if (ctx.inputDisabledReason?.()) return;
            // 只有「AI 优化描述」需要等待；回复生成中允许暂存，不再丢弃用户输入。
            if (st.optimizing) { Desk.ui.toast('正在优化描述，请稍候再发送', 'info', 2500); return; }
            if (st.mode !== 'chat' && !effectiveModelName()) { Desk.ui.toast('请先配置可用的' + (st.mode === 'image' ? '生图' : '视频') + '模型', 'warning'); return; }
            const text = textarea.value.trim();
            if (!text && !st.attachments.length) return;
            const files = st.attachments.slice();
            if (!adapterParameterKey && st.mode === 'image' && st.imageOptions.operation === 'edit' && !files.some((f) => f.type.startsWith('image/'))) { Desk.ui.toast('智能修图需要至少一张参考图片', 'warning'); return; }
            if (!adapterParameterKey && st.mode === 'image' && st.imageOptions.mask && maskButton.disabled) { Desk.ui.toast('遮罩需要 OpenAI Images 修图模型和一张参考图片，请调整设置或移除遮罩', 'warning'); return; }
            if (adapterParameterKey && adapterControls.some(control => !control.checkValidity())) { Desk.ui.toast('请检查模型参数的必填项、范围和格式', 'warning'); return; }
            if (adapterParameterKey) {
                const model = modelByName(st.mediaModels[st.mode]);
                const op = model.mediaAdapter.snapshot.operations[model.mediaAdapter.operation];
                const grouped = {};
                if (st.mode === 'image' && st.imageOptions.mask) grouped.mask = [st.imageOptions.mask];
                for (const file of files) {
                    const role = file.type.startsWith('image/') ? (st.mode === 'video' ? adapterImageRole : 'referenceImages')
                        : file.type.startsWith('video/') ? (op.inputs?.video ? 'video' : 'referenceVideo') : '';
                    if (!role || !op.inputs?.[role]) { Desk.ui.toast('所选模型不支持该素材类型', 'warning'); return; }
                    (grouped[role] ||= []).push(file);
                }
                const labels = { referenceImages: '参考图', firstFrame: '首帧', lastFrame: '尾帧', video: '源视频', referenceVideo: '参考视频', referenceAudio: '参考音频', mask: '遮罩', file: '文件', link: '链接' };
                for (const [role, limit] of Object.entries(op.inputs || {})) {
                    const values = grouped[role] || [];
                    if (values.length < (limit.min || 0) || values.length > (limit.max ?? 1)) {
                        Desk.ui.toast(`${labels[role] || role}需要 ${limit.min || 0}~${limit.max ?? 1} 个`, 'warning'); return;
                    }
                    if (values.some(file => (limit.mimeTypes?.length && !limit.mimeTypes.includes(file.type))
                        || (limit.maxBytes && file.data && file.data.length * 3 / 4 > limit.maxBytes + 128))) {
                        Desk.ui.toast(`${labels[role] || role}的格式或大小不符合模型限制`, 'warning'); return;
                    }
                }
                for (const group of op.exclusiveInputs || []) {
                    if (group.filter(role => grouped[role]?.length).length > 1) { Desk.ui.toast('这些素材不可同时使用：' + group.map(role => labels[role] || role).join('、'), 'warning'); return; }
                }
            }
            const mediaOptions = adapterParameterKey ? { adapterParams: { ...adapterValues }, imageRole: adapterImageRole, ...(st.mode === 'image' && st.imageOptions.mask ? { mask: st.imageOptions.mask } : {}), operation: files.some(file => file.type.startsWith('image/')) ? 'edit' : 'image' } : st.mode === 'image' ? { ...st.imageOptions, negativePrompt: negativePrompt.disabled ? '' : st.imageOptions.negativePrompt.trim() } : st.mode === 'video' ? { ...st.videoOptions } : null;
            const sess = ctx.getSession();
            const optimized = sess && sess.promptOptimization && sess.promptOptimization.optimized.trim() === text ? sess.promptOptimization : null;
            const payload = { text, files, mediaOptions, mode: st.mode, promptOriginal: optimized ? optimized.original : undefined };
            const queued = st.running && ctx.onEnqueue ? ctx.onEnqueue(payload) : false;
            if (st.running && !queued) { Desk.ui.toast('当前任务尚未结束，消息未能暂存，请稍后重试', 'warning'); return; }
            if (sess) sess.promptOptimization = null;
            textarea.value = '';
            st.attachments = [];
            ++st.recommendationEpoch;
            clearTimeout(st.recommendationTimer);
            autoGrow(); renderStrip(); updateSend();
            if (queued) { Desk.ui.toast('已暂存，当前回复结束后按顺序自动发送', 'info', 2600); return; }
            ctx.onSend(payload);
        }

        // ---------- 初始化 / 数据 ----------
        async function loadMeta() {
            const request = ++metaRequest;
            const controller = new AbortController();
            const timer = setTimeout(() => controller.abort(), 10000);
            Desk.api.json('/api/prompt/optimize/status', { signal: controller.signal })
                .then((result) => { if (request === metaRequest) st.optimizeAvailable = !!(result && result.available === true); })
                .catch(() => { if (request === metaRequest) st.optimizeAvailable = false; })
                .finally(() => { clearTimeout(timer); if (request === metaRequest) updateSend(); });
            const [models, providers, model, agent, agents] = await Promise.allSettled([
                Desk.api.get('/api/models'), Desk.api.get('/api/providers'), Desk.api.get('/api/config/model'), Desk.api.get('/api/config/agent'), Desk.api.get('/api/agents'),
            ]);
            if (request !== metaRequest) return;
            const previousModel = effectiveModelName();
            if (models.status === 'fulfilled' && Array.isArray(models.value)) {
                st.models = models.value;
                if (st.sel.model && !chatModels().some((m) => m.name === st.sel.model && m.authorized !== false)) {
                    st.sel.model = null;
                }
                ['image', 'video'].forEach((kind) => {
                    if (!mediaModels(kind).some((m) => m.name === st.mediaModels[kind] && m.authorized !== false)) {
                        st.mediaModels[kind] = mediaModels(kind).find((m) => m.authorized !== false)?.name || '';
                    }
                });
            }
            if (providers.status === 'fulfilled' && Array.isArray(providers.value)) st.providers = providers.value;
            if (model.status === 'fulfilled' && model.value) {
                st.defaults = { model: model.value.model || '', thinkingEnabled: model.value.thinkingEnabled === true, thinkingLevel: model.value.thinkingLevel || '', desktopModelRouting: model.value.desktopModelRouting || null };
            }
            if (agent.status === 'fulfilled' && agent.value) {
                const sec = agent.value.security || {};
                st.security = { approvalMode: sec.approvalMode || 'AUTO', fileAccess: sec.fileAccess || 'WORKSPACE_ONLY', auditAi: { enabled: !!(sec.auditAi && sec.auditAi.enabled), model: (sec.auditAi && sec.auditAi.model) || '' }, state: 'ok' };
            } else st.security.state = 'error';
            if (previousModel !== effectiveModelName()) st.sel.thinking = null;
            st.experts = agents.status === 'fulfilled' && agents.value ? (agents.value.agents || []) : null;
            renderTools();
            loadThinkingSuggestion();
        }

        // Persisted defaults refresh separately from explicit per-turn overrides.
        Desk.bus.on('config:changed', ({ scopes }) => {
            if (scopes.includes('model') || scopes.includes('security')) loadMeta();
        });
        Desk.bus.on('focus', (focused) => { if (focused) loadMeta(); });
        // 主会话可直接调用 refreshForSession；旧版主会话没有该调用时，以会话 DOM 切换兜底。
        // 不读取或改写 chat.js，避免能力包投影在页面切换后沿用上一个会话。
        const sessionObserver = new MutationObserver(() => {
            const sess = ctx.getSession();
            if (!sess || sess === observedSession) return;
            observedSession = sess;
            refreshForSession();
        });
        let observedSession = ctx.getSession();
        sessionObserver.observe(el.parentNode || document.body, { subtree: true, attributes: true, attributeFilter: ['hidden'] });

        renderTools(); renderStrip(); updateSend();

        return {
            el, textarea,
            loadMeta,
            resetForNewChat() {
                st.mode = 'chat';
                st.sel.model = null;
                st.sel.thinking = null;
                st.thinkingSuggestionIgnored = false;
                ++st.recommendationEpoch;
                clearTimeout(st.recommendationTimer);
                clearRecommendation();
                st.ignoredRecommendations.clear();
                renderTools();
                refreshForSession();
            },
            refreshForSession,
            addFiles,
            focus: () => textarea.focus(),
            getText: () => textarea.value,
            setText(v) { invalidateOptimize(); textarea.value = v || ''; autoGrow(); updateSend(); },
            restore(text, files) { invalidateOptimize(); textarea.value = text || ''; st.attachments = (files || []).concat(st.attachments); autoGrow(); renderStrip(); updateSend(); },
            setRunning(v) { st.running = !!v; updateSend(); },
            refreshInputState() {
                updateSend();
                refreshForSession(); // chat.js 在会话列表加载后调用；用序号去重迟到响应。
            },
            refreshQueue: () => renderQueue(true),
            setAuditing(n) { st.auditing = n; renderTools(); },
            refreshTools() { renderTools(); refreshForSession(); },
            /** 本轮请求中需要附带的模型/思考/审批覆盖。 */
            requestExtras() {
                const extras = {};
                if (st.sel.model) extras.modelSelection = { model: st.sel.model };
                const routing = st.defaults.desktopModelRouting;
                if (routing && routing.enabled === true) {
                    // 候选数由「主模型 + fallbackModels」决定，这里不再传"单轮最多尝试 N 次"
                    // （旧字段 maxAttempts 会把 20 个备选截成 3 个，服务端已移除该上限）。
                    extras.desktopRouting = {
                        enabled: true,
                        fallbackModels: Array.isArray(routing.fallbackModels) ? routing.fallbackModels.slice() : [],
                        perModelTimeoutSeconds: Number(routing.perModelTimeoutSeconds) || 30,
                        totalTimeoutSeconds: Number(routing.totalTimeoutSeconds) || 180,
                    };
                }
                const th = thinkingState();
                if (th && (st.sel.thinking || th.source !== 'pack')) { extras.thinkingEnabled = th.enabled; extras.thinkingLevel = th.enabled ? th.level : ''; }
                if (st.sel.approvalMode || st.sel.fileAccess) extras.securitySelection = {
                    ...(st.sel.approvalMode ? { approvalMode: st.sel.approvalMode } : {}),
                    ...(st.sel.fileAccess ? { fileAccess: st.sel.fileAccess } : {}),
                };
                return extras;
            },
            effectiveModelName,
            selectedModel: () => {
                const model = modelByName(effectiveModelName());
                return model && st.mode !== 'chat' ? { ...model, type: st.mode } : model;
            },
            selectMediaModel(kind, preferred, operation) {
                if (kind === 'image') st.imageOptions.operation = operation === 'edit' ? 'edit' : 'image';
                const available = mediaModels(kind).filter((m) => m.authorized !== false);
                const model = available.find((m) => m.name === preferred) || available[0];
                if (!model) return false;
                st.mode = kind;
                selectModel(model.name);
                return true;
            },
            state: st,
        };
    }

    parts.composer = { create };
})();
