(function () {
    const pet = window.pet;
    const params = new URLSearchParams(location.search);
    const role = pet?.role || params.get('role') || 'pet';
    const root = document.getElementById('petRoot');
    root.dataset.role = role;
    const statusBadge = document.getElementById('statusBadge');
    const missingEngine = document.getElementById('missingEngine');
    const panel = document.getElementById('chatPanel');
    const history = document.getElementById('history');
    const form = document.getElementById('composer');
    const message = document.getElementById('message');
    const stop = document.getElementById('stop');
    const error = document.getElementById('error');
    const canvas = document.getElementById('spriteCanvas');
    const ctx = canvas.getContext('2d');
    let state = null;
    let currentRequest = '';
    let dragMoved = false;
    let pointerDown = false;
    let replyNode = null;
    let engineMounted = false;
    let engineContentSignature = '';
    let lastOpenAt = 0;
    let historySignature = '';
    let completionTimer = null;
    const uuid = () => (globalThis.crypto && typeof globalThis.crypto.randomUUID === 'function') ? globalThis.crypto.randomUUID() : `${Date.now()}-${Math.random().toString(16).slice(2)}`;

    const labels = { idle: '空闲', running: '正在处理', waiting: '等待处理', review: '已完成', failed: '任务失败', disconnected: '连接中断', locked: '请先登录' };
    const activityLabels = { thinking: '思考中', tool: '执行工具中', collaborating: '协作中', responding: '回复中', media: '生成媒体中', retrying: '重试中', interrupted: '响应已中断', approval: '等待你的审批', question: '等待你的回答', dragged: '拖动中' };
    function renderState(next) {
        state = next || state;
        if (!state) return;
        const snap = state.snapshot || {};
        const label = activityLabels[snap.actionSemantic] || snap.label || labels[snap.presentation] || '桌宠';
        statusBadge.textContent = label;
        if (completionTimer) clearTimeout(completionTimer);
        completionTimer = null;
        const completion = role === 'pet' && snap.presentation === 'review' && (!snap.actionSemantic || snap.actionSemantic === 'review');
        const remaining = completion ? 10000 - Math.max(0, Date.now() - (snap.reviewStartedAt || Date.now())) : 0;
        statusBadge.hidden = role !== 'pet' || (completion && remaining <= 0);
        if (completion && remaining > 0) completionTimer = setTimeout(() => { statusBadge.hidden = true; completionTimer = null; }, remaining);
        statusBadge.classList.toggle('actionable', role === 'pet' && snap.attentionKind === 'approval');
        statusBadge.tabIndex = role === 'pet' && snap.attentionKind === 'approval' ? 0 : -1;
        statusBadge.title = snap.attentionKind === 'approval' ? '点击查看审批' : label;
        missingEngine.hidden = Boolean(state.installed?.active?.engine && state.installed?.active?.skin);
        panel.hidden = role !== 'chat';
        if (snap.taskState === 'running') stop.hidden = false;
        else stop.hidden = true;
        if (role === 'pet') root.title = label;
        if (role === 'chat') {
            const active = state.activeRequest;
            const items = [...(state.projection || [])];
            if (active) {
                items.push({ role: 'user', text: active.text });
                items.push({ role: 'assistant', text: active.content || '' });
            }
            const signature = JSON.stringify([items, active?.requestId]);
            if (signature !== historySignature) {
                historySignature = signature;
                history.replaceChildren();
                replyNode = null;
                items.forEach((item, index) => {
                    const node = addMessage(item.role === 'user' ? 'user' : 'assistant', item.text);
                    if (active && index === items.length - 1) replyNode = node;
                });
            }
            currentRequest = active?.requestId || '';
            error.textContent = state.historyError || '';
        }
        if (window.petEngine && typeof window.petEngine.mount === 'function' && state.installed?.active?.skin) {
            const skin = (state.installed.skins || []).find((item) => item.id === state.installed.active.skin && item.version === state.installed.active.skinVersion);
            const runtime = state.runtimeSkin;
            const signature = JSON.stringify([skin?.id, skin?.version, runtime]);
            if (skin?.manifest && runtime?.manifest && (!engineMounted || signature !== engineContentSignature)) {
                try {
                    if (engineMounted) window.petEngine.unmount();
                    window.petEngine.mount(document.getElementById('spriteViewport'), {
                        request: (relative) => {
                            const asset = runtime.assets[relative] || { kind: 'skin', id: skin.id, version: skin.version, file: relative };
                            return `glados-pet://asset/${asset.kind}/${encodeURIComponent(asset.id)}/${encodeURIComponent(asset.version)}/${String(asset.file).split('/').map(encodeURIComponent).join('/')}`;
                        },
                    }, { role, skin: runtime.manifest });
                    engineMounted = true;
                    engineContentSignature = signature;
                } catch (_) { /* 引擎故障由状态壳承接 */ }
            }
        }
        if (window.petEngine && typeof window.petEngine.setPresentation === 'function') {
            const semantic = snap.actionSemantic;
            const mapped = semantic && state.runtimeSkin?.manifest?.mappings?.[semantic] ? semantic : snap.presentation;
            window.petEngine.setPresentation({ snapshot: { ...snap, presentation: mapped }, scale: state.preferences?.scale || 1, reduceMotion: state.preferences?.reduceMotion || 'system' });
        }
    }
    function addMessage(kind, text) {
        const el = document.createElement('div'); el.className = `msg ${kind}`; el.textContent = String(text || ''); history.appendChild(el); history.scrollTop = history.scrollHeight; return el;
    }
    function sendDragMove() { if (pointerDown) pet.dragMove().catch(() => {}); }
    statusBadge.addEventListener('click', () => { if (state?.snapshot?.attentionKind === 'approval') pet.openApproval().catch(() => {}); });
    statusBadge.addEventListener('keydown', (event) => { if (event.key === 'Enter' || event.key === ' ') { event.preventDefault(); statusBadge.click(); } });
    function openChatFromPet() {
        const now = Date.now();
        if (now - lastOpenAt < 250) return;
        lastOpenAt = now;
        Promise.resolve(pet.openChat()).then((result) => {
            if (result?.ok === false) statusBadge.textContent = result.error?.message || '桌宠对话暂时不可用';
        }).catch((error) => { statusBadge.textContent = error?.message || '桌宠对话暂时不可用'; });
    }

    document.getElementById('spriteViewport').addEventListener('pointerdown', (event) => {
        if (role !== 'pet' || event.button !== 0) return;
        event.preventDefault();
        pointerDown = true; dragMoved = false; event.currentTarget.setPointerCapture?.(event.pointerId); pet.dragStart().catch(() => {});
    });
    document.getElementById('spriteViewport').addEventListener('pointermove', (event) => {
        if (!pointerDown || role !== 'pet') return;
        if (Math.abs(event.movementX) + Math.abs(event.movementY) >= 1) dragMoved = true;
        sendDragMove();
    });
    document.getElementById('spriteViewport').addEventListener('pointerup', (event) => {
        if (!pointerDown || role !== 'pet') return;
        event.preventDefault();
        pointerDown = false; pet.dragEnd().catch(() => {});
        if (!dragMoved) openChatFromPet();
        event.currentTarget.releasePointerCapture?.(event.pointerId);
    });
    document.getElementById('spriteViewport').addEventListener('click', (event) => {
        if (role !== 'pet' || event.button !== 0 || dragMoved) return;
        event.preventDefault();
        openChatFromPet();
    });
    document.getElementById('spriteViewport').addEventListener('pointercancel', () => { pointerDown = false; pet.dragEnd().catch(() => {}); });
    document.getElementById('spriteViewport').addEventListener('contextmenu', (event) => { event.preventDefault(); pet.openChat().catch(() => {}); });
    document.getElementById('closeChat').addEventListener('click', () => { if (role === 'chat') window.close(); });
    document.getElementById('openMain').addEventListener('click', () => pet.openMain().catch(() => {}));
    form.addEventListener('submit', async (event) => {
        event.preventDefault();
        const text = message.value;
        if (!text.trim() || currentRequest) return;
        const nonce = uuid();
        message.value = ''; error.textContent = '';
        const result = await pet.submit({ clientNonce: nonce, text });
        if (!result?.ok) { message.value = text; error.textContent = result?.error?.message || '发送失败'; return; }
        renderState(await pet.state());
    });
    stop.addEventListener('click', async () => { if (!currentRequest) return; const result = await pet.cancel({ requestId: currentRequest }); if (!result?.ok) error.textContent = result?.error?.message || '停止失败'; currentRequest = ''; stop.hidden = true; });
    message.addEventListener('keydown', (event) => { if (event.isComposing) return; if (event.key === 'Enter' && !event.shiftKey) { event.preventDefault(); form.requestSubmit(); } });

    pet.onState(renderState);
    pet.onReply((reply) => { if (reply && role === 'chat') { if (!replyNode) replyNode = addMessage('assistant', ''); replyNode.textContent = reply.content || ''; history.scrollTop = history.scrollHeight; } });
    if (pet.onPlay) pet.onPlay(({ actionKey }) => window.petEngine?.play?.(actionKey));
    window.addEventListener('pet-engine-ready', () => renderState(state));
    pet.state().then(renderState).catch(() => { statusBadge.textContent = '桌宠状态不可用'; });
    if (role === 'chat') { panel.hidden = false; document.getElementById('spriteViewport').hidden = true; document.getElementById('statusBadge').hidden = true; }
})();
