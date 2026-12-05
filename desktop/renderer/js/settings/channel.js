// 设置 · 通道：消息通道（OpenClaw 插件提供）的启停、配置与配对。
// 后端：GET /api/channels（operator.read），GET/PUT /api/channels/{id}（PUT 需 operator.channels），
//       GET/POST /api/channels/{id}/pairing[/approve|revoke|reject]（需 operator.approvals）。
// 配置表单由插件声明的 JSON Schema 生成：标量/枚举/布尔直接渲染，复杂结构折叠为 JSON；Secret 不回显，留空保持原值。
(function () {
    const Desk = window.Desk;
    const { h, toast, modal, confirm } = Desk.ui;
    const K = Desk.setk;

    function resolveSchema(schema, root, value) {
        let cur = schema || {};
        if (cur.$ref && cur.$ref.startsWith('#/')) {
            let r = root;
            cur.$ref.slice(2).split('/').forEach((p) => { r = r && r[p]; });
            cur = r || {};
        }
        const choices = cur.anyOf || cur.oneOf;
        if (Array.isArray(choices) && choices.length) {
            const hit = choices.find((c) => {
                if (value === undefined) return c.type === 'string' || c.type === 'object';
                if (c.type === 'object') return value && typeof value === 'object' && !Array.isArray(value);
                if (c.type === 'array') return Array.isArray(value);
                return typeof value === c.type;
            });
            cur = hit || choices[0];
            if (cur.$ref) return resolveSchema(cur, root, value);
        }
        return cur || {};
    }

    function isSecret(schema, name) {
        const s = schema || {};
        if (s.writeOnly === true || String(s.format || '').toLowerCase() === 'password') return true;
        if (typeof s.$ref === 'string' && s.$ref.toLowerCase().includes('secret')) return true;
        const ch = s.anyOf || s.oneOf;
        if (Array.isArray(ch) && ch.some((c) => isSecret(c, name))) return true;
        const n = String(name || '').toLowerCase();
        return n.includes('password') || n.includes('secret') || n === 'token' || n.endsWith('token') || n === 'apikey';
    }

    /** 由 schema 生成表单：返回 { nodes, collect(original) → settings } */
    function buildForm(schema, settings, configuredSecrets, canEdit) {
        const root = schema || {};
        const fields = [];
        const nodes = [];

        function addProp(key, propSchema, parentValue, path, container) {
            const full = path ? `${path}.${key}` : key;
            const value = parentValue && Object.prototype.hasOwnProperty.call(parentValue, key) ? parentValue[key] : undefined;
            const res = resolveSchema(propSchema, root, value);
            const label = res.title || key;
            const hint = res.description || null;
            const secret = isSecret(propSchema, key);
            const configured = secret && configuredSecrets.includes(full);
            if (res.properties) {
                const sub = h('div.set-subgroup', h('div.set-subgroup-title', label));
                Object.entries(res.properties).forEach(([k, s]) => addProp(k, s, value || {}, full, sub));
                container.appendChild(sub);
                return;
            }
            const initial = value !== undefined ? value : res.default;
            if (res.type === 'array' || res.type === 'object' || res.anyOf || res.oneOf) {
                const ta = h('textarea.textarea.mono', { rows: 4, placeholder: 'JSON', disabled: !canEdit || undefined });
                ta.value = secret || initial === undefined ? '' : JSON.stringify(initial, null, 2);
                fields.push({ path: full, kind: 'json', secret, el: ta });
                container.appendChild(K.field(label + (configured ? '（已配置）' : ''), ta, hint || '复杂结构按 JSON 编辑'));
                return;
            }
            let el;
            if (Array.isArray(res.enum)) {
                el = h('select.select', { disabled: !canEdit || undefined }, ...res.enum.map((o) => h('option', { value: String(o), selected: String(o) === String(initial) }, String(o))));
                fields.push({ path: full, kind: 'string', el });
            } else if (res.type === 'boolean') {
                const s = K.sw(initial === true, null, { disabled: !canEdit || undefined });
                fields.push({ path: full, kind: 'boolean', el: s.querySelector('input') });
                container.appendChild(K.row({ title: label, desc: hint, control: s }));
                return;
            } else {
                const num = res.type === 'number' || res.type === 'integer';
                el = h('input.input', { type: secret ? 'password' : num ? 'number' : 'text', autocomplete: secret ? 'new-password' : 'off', disabled: !canEdit || undefined,
                    placeholder: configured ? '已配置，留空保持不变' : (res.examples && res.examples[0] ? String(res.examples[0]) : '') });
                if (!secret && initial !== undefined) el.value = String(initial);
                fields.push({ path: full, kind: num ? 'number' : 'string', secret, el });
            }
            container.appendChild(K.field(label + (configured ? '（已配置）' : ''), el, hint));
        }

        const rootRes = resolveSchema(root, root, settings);
        if (rootRes.properties) {
            Object.entries(rootRes.properties).filter(([k]) => k !== 'enabled').forEach(([k, s]) => addProp(k, s, settings || {}, '', { appendChild: (n) => nodes.push(n) }));
        }

        function collect(original) {
            const out = JSON.parse(JSON.stringify(original || {}));
            const setPath = (path, v) => {
                const parts = path.split('.');
                let t = out;
                parts.forEach((p, i) => { if (i === parts.length - 1) t[p] = v; else t = t[p] && typeof t[p] === 'object' ? t[p] : (t[p] = {}); });
            };
            fields.forEach((f) => {
                let v;
                if (f.kind === 'boolean') v = f.el.checked;
                else {
                    v = f.el.value;
                    if (f.secret && !v) return;
                    if (f.kind === 'json') {
                        if (!v.trim()) return;
                        try { v = JSON.parse(v); } catch (_) { throw new Error(`「${f.path}」必须是有效 JSON`); }
                    } else if (f.kind === 'number') {
                        if (v === '') return;
                        v = Number(v);
                    }
                }
                setPath(f.path, v);
            });
            return out;
        }
        return { nodes, collect, count: fields.length };
    }

    function render(box) {
        const holder = h('div.set-stack');
        box.append(K.title('通道', '把 GLaDOS 接入外部消息通道（由插件提供）。新通道默认关闭；开关修改后立即保存，复杂配置在弹窗中点击保存。', 'mixed'), holder);
        holder.appendChild(Desk.ui.loading());
        let perms = null;

        async function load() {
            holder.innerHTML = '';
            holder.appendChild(Desk.ui.loading());
            perms = await K.perms();
            try {
                const list = await Desk.api.get('/api/channels');
                draw(Array.isArray(list) ? list : []);
            } catch (err) {
                holder.innerHTML = '';
                holder.appendChild(err.status === 403
                    ? h('div.notice', '当前账号没有查看通道的权限，请联系管理员。')
                    : Desk.ui.errorBox('加载失败：' + K.errMsg(err)));
                if (err.status !== 403) holder.appendChild(K.btn('重试', load));
            }
        }

        function draw(list) {
            holder.innerHTML = '';
            const canEdit = perms.has('operator.channels');
            if (!canEdit) holder.appendChild(h('div.notice', '当前账号没有修改通道的权限，仅可查看。'));
            if (!list.length) {
                holder.appendChild(Desk.ui.empty({ icon: 'bot', title: '暂无可用通道', desc: '在「能力 → 插件」中安装并启用提供通道的 OpenClaw 插件后，这里会出现对应通道。' }));
                return;
            }
            const g = h('div.set-group', { dataset: { role: 'channel-list' } });
            list.forEach((ch) => {
                const name = ch.name || '';
                const label = (ch.meta && (ch.meta.label || ch.meta.name)) || name;
                const toggle = K.sw(ch.enabled, async (checked, input) => {
                    input.disabled = true;
                    try {
                        await Desk.api.put('/api/channels/' + encodeURIComponent(name), { enabled: checked });
                        toast(checked ? `通道「${label}」已启用` : `通道「${label}」已停用`, 'success');
                        await load();
                    } catch (e) {
                        input.checked = !checked; input.disabled = false;
                        toast(K.errMsg(e), 'error', 5000);
                    }
                }, { disabled: !canEdit || undefined, 'aria-label': `启用通道 ${label}` });
                g.appendChild(h('div.set-row', { dataset: { channel: name } },
                    h('div.set-row-main',
                        h('div.set-row-title', label, h('span.dot' + (ch.running ? '.success' : ''), { style: { marginLeft: '8px' }, title: ch.running ? '运行中' : '未运行' })),
                        h('div.set-row-desc', `${ch.pluginId || '插件'} · ${ch.running ? '运行中' : ch.enabled ? '已启用，未运行' : '未运行'}`)),
                    h('div.row-actions',
                        K.btn('配置', () => configure(name, label, canEdit), 'btn-sm'),
                        perms.has('operator.approvals') ? K.btn('配对', () => pairing(name, label), 'btn-sm btn-ghost') : null,
                        toggle)));
            });
            holder.appendChild(g);
        }

        async function configure(name, label, canEdit) {
            let ch;
            try { ch = await Desk.api.get('/api/channels/' + encodeURIComponent(name)); }
            catch (e) { toast('读取通道配置失败：' + K.errMsg(e), 'error'); return; }
            const form = buildForm(ch.configSchema || {}, ch.settings || {}, ch.configuredSecrets || [], canEdit);
            const err = h('div.set-inline-err', { hidden: true, role: 'alert' });
            const body = h('div.set-form',
                form.count ? null : h('div.muted.small', '该通道没有可配置项。'),
                ...form.nodes, err);
            modal({
                title: `配置通道：${label}`, body, wide: false,
                actions: [{ label: canEdit ? '取消' : '关闭' }].concat(canEdit && form.count ? [{ label: '保存', kind: 'primary', keepOpen: true, onClick: async (close) => {
                    err.hidden = true;
                    try {
                        await Desk.api.put('/api/channels/' + encodeURIComponent(name), { settings: form.collect(ch.settings) });
                        close(); toast('通道配置已保存', 'success'); await load();
                    } catch (e) { err.textContent = K.errMsg(e); err.hidden = false; }
                } }] : []),
            });
        }

        async function pairing(name, label) {
            const holderEl = h('div.set-stack');
            const m = modal({ title: `配对管理：${label}`, body: holderEl, wide: true, actions: [{ label: '关闭' }] });
            const STATUS = { pending: '待批准', approved: '已批准', expired: '已过期', rejected: '已拒绝', revoked: '已撤销' };
            async function refresh() {
                holderEl.innerHTML = '';
                let data;
                try { data = await Desk.api.get(`/api/channels/${encodeURIComponent(name)}/pairing`); }
                catch (e) { holderEl.appendChild(Desk.ui.errorBox(K.errMsg(e))); return; }
                const code = h('input.input', { type: 'text', placeholder: '输入用户收到的配对码', maxlength: '32', autocomplete: 'off' });
                const msg = h('div.set-inline-err', { hidden: true });
                const approve = K.btn('批准配对', async () => {
                    if (!code.value.trim()) { msg.textContent = '请输入配对码'; msg.hidden = false; return; }
                    try {
                        await Desk.api.post(`/api/channels/${encodeURIComponent(name)}/pairing/approve`, { code: code.value.trim(), approvedBy: 'desktop' });
                        toast('配对已批准', 'success'); refresh();
                    } catch (e) { msg.textContent = K.errMsg(e); msg.hidden = false; }
                }, 'btn-primary');
                holderEl.appendChild(h('p.muted.small', '配对码由消息通道发给用户。确认来源后在此批准；不认识的请求可以拒绝。'));
                holderEl.appendChild(h('div.field-row', code, approve));
                holderEl.appendChild(msg);
                const pairings = data.pairings || [];
                if (!pairings.length) { holderEl.appendChild(h('div.muted.small', '暂无配对记录')); return; }
                const rows = pairings.map((p) => h('tr',
                    h('td.mono', p.channelUserId || '-'), h('td', STATUS[p.status] || p.status || '-'),
                    h('td.num', p.createdAt ? Desk.ui.fmt.time(p.createdAt) : '-'),
                    h('td', p.status === 'pending'
                        ? K.btn('拒绝', async () => { try { await Desk.api.post(`/api/channels/${encodeURIComponent(name)}/pairing/reject`, { userId: p.channelUserId }); refresh(); } catch (e) { toast(K.errMsg(e), 'error'); } }, 'btn-sm btn-ghost')
                        : p.status === 'approved'
                            ? K.btn('撤销', async () => {
                                if (!await confirm({ title: '撤销配对', danger: true, confirmLabel: '撤销', message: `确定撤销用户 ${p.channelUserId} 的接入权限吗？` })) return;
                                try { await Desk.api.post(`/api/channels/${encodeURIComponent(name)}/pairing/revoke`, { userId: p.channelUserId }); refresh(); } catch (e) { toast(K.errMsg(e), 'error'); }
                            }, 'btn-sm btn-ghost') : null)));
                holderEl.appendChild(h('table.table', h('thead', h('tr', h('th', '用户'), h('th', '状态'), h('th', '创建时间'), h('th', ''))), h('tbody', ...rows)));
            }
            refresh();
            return m;
        }

        load();
    }

    Desk.settings.register({ id: 'channel', title: '通道', icon: 'bot', order: 20, render });
})();
