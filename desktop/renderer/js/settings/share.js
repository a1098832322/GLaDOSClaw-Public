// 与 2.6.x 共用后端加密分享协议；口令和分享文本只保留在弹窗内存，关闭时清除。
(function () {
    const Desk = window.Desk;
    const { h, replace } = Desk.ui;
    const K = Desk.setk;

    function download(text, filename) {
        const url = URL.createObjectURL(new Blob([text], { type: 'application/json;charset=utf-8' }));
        const a = h('a', { href: url, download: (filename || 'glados-share.gladoss').replace(/[^a-zA-Z0-9._-]/g, '_') });
        document.body.appendChild(a); a.click(); a.remove();
        setTimeout(() => URL.revokeObjectURL(url), 1000);
    }

    function dialog(title) {
        const content = h('div.feature-stack');
        let disposed = false;
        const secrets = new Set();
        const clear = () => {
            disposed = true;
            content.querySelectorAll('input,textarea').forEach((el) => { el.value = ''; });
            secrets.forEach((value) => Object.keys(value).forEach((key) => { value[key] = null; }));
            secrets.clear(); replace(content, );
        };
        const modal = Desk.ui.modal({ title, body: content, wide: true, actions: [{ label: '关闭' }], onClose: clear });
        return { content, modal, alive: () => !disposed, retain: (value) => { secrets.add(value); return value; } };
    }

    function check(label, value, selected = false) {
        const input = h('input.check', { type: 'checkbox', value }); input.checked = selected;
        return { input, node: h('label.feature-check', input, h('span', label)) };
    }

    async function exportConfig(preset = {}) {
        const d = dialog('加密导出配置');
        d.content.appendChild(Desk.ui.loading());
        try {
            const providers = await Desk.api.get('/api/providers');
            if (!d.alive()) return;
            const choices = (providers || []).map((p) => check(p.displayName || p.name, p.name, (preset.providers || []).includes(p.name)));
            const store = check('向量库连接配置', 'store', !!preset.knowledgeBase);
            const embedding = check('向量化模型配置', 'embedding', !!preset.knowledgeBase);
            const environment = check('环境配置（压缩、主动检查、安全审计、更新源等）', 'environment', !!preset.environment);
            const includeSecrets = check('包含 API Key 等敏感凭据', 'secrets');
            const label = h('input.input', { maxlength: '200', placeholder: '例如：我的开发环境', 'aria-label': '导出配置名称' });
            const password = h('input.input', { type: 'password', autocomplete: 'new-password', placeholder: '留空则自动生成口令', minlength: '16', maxlength: '1024', 'aria-label': '导出口令' });
            const passwordHint = h('p.form-hint', { role: 'status', 'aria-live': 'polite' }, '留空自动生成；自定义口令至少 16 个字符（当前 0/16）');
            const error = h('div.error-box', { role: 'alert', hidden: true });
            const all = h('input.check', { type: 'checkbox', 'aria-label': '全选所有配置项' });
            const go = K.btn('加密并导出', submit, 'btn-primary');
            const progress = h('p.notice', { 'data-role': 'share-export-progress', role: 'status', 'aria-live': 'polite', hidden: true });
            const allChoices = [ ...choices.map((c) => c.input), store.input, embedding.input, environment.input ];
            const syncAll = () => { all.checked = allChoices.length > 0 && allChoices.every((input) => input.checked); };
            all.addEventListener('change', () => { allChoices.forEach((input) => { input.checked = all.checked; }); });
            allChoices.forEach((input) => input.addEventListener('change', syncAll));
            password.addEventListener('input', () => {
                const count = Array.from(password.value).length;
                passwordHint.textContent = password.value
                    ? `自定义口令至少 16 个字符（当前 ${count}/16）`
                    : '留空自动生成；自定义口令至少 16 个字符（当前 0/16）';
                passwordHint.classList.toggle('form-hint-error', !!password.value && count < 16);
            });
            syncAll();
            replace(d.content,
                h('p.muted.small', '兼容 2.6.x 加密配置文件。选择提供商时会包含其模型；知识库仅导出连接配置，不包含文档。'),
                K.field('配置名称（可选）', label),
                h('section.feature-stack', h('h3', '导出内容'), h('label.feature-check', all, h('span', '全选所有配置项')),
                    h('section.feature-stack', h('h3', '模型配置'), choices.length ? choices.map((c) => c.node) : h('p.muted.small', '暂无模型提供商')),
                    h('section.feature-stack', h('h3', '向量库配置'), store.node, embedding.node),
                    h('section.feature-stack', h('h3', '环境配置'), environment.node)),
                includeSecrets.node,
                h('p.notice.warning', '包含凭据的文件也会加密。请将口令和文件分开发送，勿交给不可信的人。'),
                K.field('加密口令', password, passwordHint),
                progress, error, h('div.feature-actions', go));
            async function submit() {
                error.hidden = true;
                if (password.value && Array.from(password.value).length < 16) { error.textContent = '自定义口令至少需要 16 个字符'; error.hidden = false; password.focus(); return; }
                const selection = { providers: choices.filter((c) => c.input.checked).map((c) => c.input.value), models: [], knowledgeBase: [store, embedding].filter((c) => c.input.checked).map((c) => c.input.value), environment: environment.input.checked };
                if (!selection.providers.length && !selection.knowledgeBase.length && !selection.environment) { error.textContent = '请至少选择一项配置'; error.hidden = false; return; }
                go.disabled = true;
                progress.textContent = '正在加密配置，请稍候…';
                progress.hidden = false;
                const request = d.retain({ password: password.value || null });
                const controller = new AbortController();
                const timeout = setTimeout(() => controller.abort(), 90_000);
                try {
                    const result = await Desk.api.json('/api/config/share/export', {
                        method: 'POST',
                        body: { confirm: true, selection, includesSecrets: includeSecrets.input.checked, label: label.value.trim() || null, password: request.password },
                        signal: controller.signal,
                    });
                    request.password = null; password.value = '';
                    if (!d.alive()) return;
                    const secret = d.retain({ shareText: result.text, password: result.password });
                    // 不保留响应里的另一份口令引用。
                    result.password = null; result.text = null;
                    const text = h('textarea.input.feature-text', { readonly: true, 'aria-label': '加密配置文本' }); text.value = secret.shareText || '';
                    if (!secret.shareText) throw new Error('后端未返回加密配置文本');
                    const passwordInput = h('input.input.mono', { readonly: true, 'aria-label': '自动生成的口令' }); passwordInput.value = secret.password || '';
                    replace(d.content, h('p.notice', '配置已加密。请先保存文件与口令，再关闭弹窗。'),
                        secret.password ? K.field('自动生成的口令（仅显示一次）', passwordInput) : h('p.muted.small', '请使用刚才填写的口令解密。'),
                        K.field('加密配置', text), (result.warnings || []).map((warning) => h('p.notice.warning', warning)), h('div.feature-actions',
                            K.btn('下载 .gladoss 文件', () => download(secret.shareText, result.filename)),
                            K.btn('复制加密文本', async () => { try { await Desk.clipboard.writeText(secret.shareText); Desk.ui.toast('已复制加密文本', 'success'); } catch (_) { text.select(); Desk.ui.toast('无法自动复制，请复制已选中的文本', 'warning'); } }),
                            secret.password ? K.btn('复制口令', async () => { try { await Desk.clipboard.writeText(secret.password); Desk.ui.toast('已复制口令', 'success'); } catch (_) { passwordInput.select(); } }) : null));
                } catch (err) {
                    if (d.alive()) {
                        error.textContent = err && err.name === 'AbortError'
                            ? '导出请求超时，请检查后端服务后重试'
                            : K.errMsg(err, '导出失败');
                        error.hidden = false;
                    }
                } finally {
                    clearTimeout(timeout);
                    request.password = null;
                    if (d.alive()) { progress.hidden = true; go.disabled = false; }
                }
            }
        } catch (err) {
            if (d.alive()) replace(d.content, Desk.ui.errorBox(K.errMsg(err, '无法加载可导出的配置')));
        }
    }

    function importConfig(preset = {}) {
        const d = dialog('导入加密配置');
        const request = d.retain({ shareText: '', password: '' });
        const text = h('textarea.input.feature-text', { placeholder: '粘贴 .gladoss 文件中的加密文本', 'aria-label': '待导入的加密配置文本' });
        const password = h('input.input', { type: 'password', autocomplete: 'off', 'aria-label': '解密口令' });
        const filePicker = K.filePicker({ label: '选择配置文件', accept: '.gladoss,.json,.txt', ariaLabel: '选择加密配置文件' });
        const file = filePicker.input;
        const error = h('div.error-box', { role: 'alert', hidden: true });
        const preview = K.btn('解密并预览', inspect, 'btn-primary');
        file.addEventListener('change', async () => {
            const selected = file.files[0]; if (!selected) return;
            try {
                if (selected.size > 2 * 1024 * 1024) throw new Error('配置文件不能超过 2 MB');
                const value = await selected.text(); if (d.alive()) text.value = value;
            } catch (err) { if (d.alive()) { error.textContent = err.message; error.hidden = false; } }
        });
        if (preset.shareText) text.value = String(preset.shareText);
        d.content.append(h('p.muted.small', preset.filename ? `已识别拖入的配置文件：${preset.filename}。输入解密口令后继续预览。` : '支持 2.6.x 导出的 .gladoss 文件。解密预览不会修改本机配置。'),
            K.field('选择文件', filePicker.node), K.field('或粘贴加密文本', text), K.field('解密口令', password), error, h('div.feature-actions', preview));
        async function inspect() {
            error.hidden = true;
            if (!text.value.trim()) { error.textContent = '请选择文件或粘贴加密配置文本'; error.hidden = false; return; }
            request.shareText = text.value.trim(); request.password = password.value;
            preview.disabled = true;
            try {
                const result = await Desk.api.post('/api/config/share/inspect', request);
                if (!d.alive()) return;
                text.value = ''; password.value = ''; file.value = '';
                drawPreview(result);
            } catch (err) { if (d.alive()) { error.textContent = K.errMsg(err, '解密失败'); error.hidden = false; } }
            finally { preview.disabled = false; }
        }
        function drawPreview(result) {
            const decisions = [];
            const table = h('table.table.feature-table', h('thead', h('tr', h('th', '配置项'), h('th', '状态'), h('th', '导入方式'))));
            const rows = h('tbody'); table.appendChild(rows);
            function item(key, name, status, canRename) {
                const select = h('select.select', { 'aria-label': name + '的导入方式' }, h('option', { value: 'skip' }, '跳过（保留本机）'), h('option', { value: 'overwrite' }, '覆盖本机'), canRename ? h('option', { value: 'rename' }, '改名导入') : null);
                const rename = h('input.input', { hidden: true, placeholder: '填写新名称', 'aria-label': name + '的新名称' });
                select.addEventListener('change', () => { rename.hidden = select.value !== 'rename'; });
                if (status === 'new' || status === 'invalid') {
                    replace(select, h('option', { value: 'skip' }, status === 'new' ? '新增（本机尚无此项）' : '无法导入（自动跳过）'));
                    select.disabled = true;
                }
                decisions.push({ key, select, rename });
                rows.appendChild(h('tr', h('td', name), h('td', { class: status === 'invalid' ? 'feature-error' : '' }, ({ new: '新增', conflict: '与本机冲突', invalid: '无法导入' })[status] || status || '—'), h('td', h('div.feature-stack', select, rename))));
            }
            (result.providers || []).forEach((p) => item('provider:' + p.name, p.name, p.status, true));
            (result.models || []).forEach((m) => item('model:' + m.id, m.id || m.name, m.status, true));
            const kb = result.knowledgeBase || {};
            if (kb.store) item('kb.store', '向量库连接', kb.store.status, false);
            if (kb.embedding) item('kb.embedding', '向量化模型', kb.embedding.status, false);
            if (result.environment) item('environment', '环境配置（压缩、主动检查、安全审计、更新源等）', result.environment.status, false);
            const bulk = h('select.select', { 'aria-label': '批量设置导入方式' },
                h('option', { value: '' }, '批量操作…'),
                h('option', { value: 'skip' }, '全部跳过'),
                h('option', { value: 'overwrite' }, '全部覆盖'));
            const setBulkDecision = (decision) => {
                decisions.forEach((entry) => {
                    if (!entry.select.disabled) {
                        entry.select.value = decision;
                        entry.select.dispatchEvent(new Event('change'));
                    }
                });
                bulk.value = '';
            };
            bulk.addEventListener('change', () => { if (bulk.value) setBulkDecision(bulk.value); });
            const apply = K.btn('确认导入', async () => {
                error.hidden = true;
                const values = {};
                for (const item of decisions) {
                    if (item.select.value === 'rename' && !item.rename.value.trim()) { error.textContent = '请填写改名导入的新名称'; error.hidden = false; item.rename.focus(); return; }
                    values[item.key] = item.select.value === 'rename' ? 'rename:' + item.rename.value.trim() : item.select.value;
                }
                apply.disabled = true;
                try {
                    const imported = await Desk.api.post('/api/config/share/import', { shareText: request.shareText, password: request.password, expectedConfigRevision: result.configRevision, decisions: values, confirm: true });
                    if (!d.alive()) return;
                    request.password = ''; request.shareText = '';
                    const summary = imported.summary || {};
                    replace(d.content, h('p.notice', '配置导入完成'), h('p', `提供商：新增 ${summary.providersAdded || 0}，更新 ${summary.providersUpdated || 0}；模型：新增 ${summary.modelsAdded || 0}，更新 ${summary.modelsUpdated || 0}。`),
                        summary.environmentApplied ? h('p', '环境配置已应用') : null,
                        summary.storeApplied ? h('p', '向量库连接已应用') : null, summary.embeddingApplied ? h('p', '向量化模型已应用') : null,
                        (summary.notes || []).map((note) => h('p.notice.warning', note)));
                    Desk.bus.emit('config:imported'); Desk.ui.toast('配置导入完成', 'success');
                } catch (err) {
                    if (d.alive()) { error.textContent = K.errMsg(err, '导入失败') + (err.status === 409 ? '。本机配置可能已变化，请关闭后重新预览。' : ''); error.hidden = false; }
                } finally { apply.disabled = false; }
            }, 'btn-primary');
            replace(d.content, h('p', result.label || '未命名配置'), h('p.notice', '冲突项默认跳过。新增项会按服务端规则新增；覆盖或改名需要在下方明确选择。'),
                h('div.feature-actions',
                    K.btn('一键覆盖本机', () => setBulkDecision('overwrite'), 'btn-primary'),
                    K.btn('一键保留本机', () => setBulkDecision('skip'), 'btn-ghost'),
                    bulk), table, (result.warnings || []).map((warning) => h('p.notice.warning', warning)), error, h('div.feature-actions', K.btn('重新预览', async () => {
                    error.hidden = true;
                    try { const latest = await Desk.api.post('/api/config/share/inspect', request); if (d.alive()) drawPreview(latest); }
                    catch (err) { if (d.alive()) { error.textContent = K.errMsg(err); error.hidden = false; } }
                }), apply));
        }
    }

    Desk.share = { exportConfig, importConfig };
    Desk.settings.register({
        id: 'share', title: '配置导入与导出', icon: 'download', order: 65,
        render(box) {
            box.append(K.title('配置导入与导出', '使用与 2.6.x 兼容的加密文件，迁移模型、环境和知识库连接配置；导入导出是一次性操作。', 'manual'),
                h('div.set-stack', K.group(K.row({ title: '加密导出', desc: '选择提供商、模型关联配置、环境配置和知识库连接；可选择是否包含敏感凭据。', control: K.btn('加密导出', () => exportConfig(), 'btn-primary') }),
                    K.row({ title: '导入配置', desc: '打开加密文件，解密预览后处理冲突并导入。', control: K.btn('导入配置', importConfig) })),
                    h('p.notice', '此功能迁移模型、环境和知识库连接配置，不包含会话、知识库文档或本地文件。')));
        },
    });
})();
