// 设置 · 成员与权限：人类团队的成员与角色（只读展示角色，成员可增删改）。
// 后端：GET/PUT /api/team/config（read/write scope），POST /api/team/users，PUT/DELETE /api/team/users/{id}。
// 团队模式默认关闭；关闭时后端按「单所有者」放行全部操作。写操作是否可用以 /api/team/config 的角色 scopes 判断，最终以后端 403 为准。
(function () {
    const Desk = window.Desk;
    const { h, toast, modal, confirm } = Desk.ui;
    const K = Desk.setk;

    const SESSION = { none: '不可见', view: '只读', write: '可写' };
    const SANDBOX = { inherit: '继承', required: '强制', disabled: '关闭' };
    const SCOPE_LABEL = {
        'operator.read': '查看', 'operator.write': '修改', 'operator.approvals': '审批', 'operator.audit': '审计',
        'operator.channels': '通道', 'operator.admin': '管理',
    };
    const IDENTITY = { password: '密码登录', 'trusted-proxy': '受信代理', oidc: 'OIDC 登录' };
    const ROLE_LABEL = { owner: '所有者', member: '成员', admin: '管理员' };

    function render(box) {
        const holder = h('div.set-stack');
        box.append(K.title('成员与权限', '管理可以登录 GLaDOS 的成员及其角色；团队开关立即保存，成员资料在弹窗中点击保存。', 'mixed'), holder);
        holder.appendChild(Desk.ui.loading());
        let cfg = null;
        let canWrite = false;

        async function load() {
            try {
                const p = await K.perms();
                if (!p.readable || !p.config) {
                    holder.innerHTML = '';
                    holder.appendChild(h('div.notice', '当前账号没有查看成员与权限的权限，请联系管理员。'));
                    return;
                }
                cfg = p.config;
                canWrite = p.has('operator.write');
                draw();
            } catch (err) {
                holder.innerHTML = '';
                holder.appendChild(Desk.ui.errorBox('加载失败：' + K.errMsg(err)));
                holder.appendChild(K.btn('重试', load));
            }
        }

        async function saveConfig(patch, okMsg) {
            try {
                await Desk.api.put('/api/team/config', patch);
                toast(okMsg, 'success');
            } catch (e) { toast('保存失败：' + K.errMsg(e), 'error', 6000); }
            await load();
        }

        function draw() {
            holder.innerHTML = '';
            const users = cfg.users || [];
            const roles = cfg.roles || {};
            if (!canWrite) holder.appendChild(h('div.notice', '当前账号没有修改成员的权限，仅可查看。'));

            // ---- 团队模式 ----
            const teamOn = !!cfg.enabled;
            const toggle = K.sw(teamOn, async (checked, input) => {
                input.disabled = true;
                if (checked && !users.length) {
                    toast('请先添加至少一名成员（建议先添加所有者），再启用团队模式', 'warning', 5000);
                    input.checked = false; input.disabled = false; return;
                }
                const ok = await confirm({
                    title: checked ? '启用团队模式' : '关闭团队模式', confirmLabel: checked ? '启用' : '关闭', danger: !checked,
                    message: checked ? '启用后，登录将按成员账号与角色权限校验。请确认已有所有者账号可用。' : '关闭后所有已登录用户将回到单所有者模式，不再按角色限制权限。',
                });
                if (!ok) { input.checked = !checked; input.disabled = false; return; }
                await saveConfig({ enabled: checked }, checked ? '团队模式已启用' : '团队模式已关闭');
            }, { disabled: !canWrite || undefined, 'aria-label': '团队模式' });
            holder.appendChild(K.group(K.row({
                title: '团队模式', control: toggle,
                desc: teamOn ? '已启用：成员按角色权限访问。' : '未启用：当前为单人使用，所有操作不受角色限制。需要多人共用时再启用。',
            })));

            // ---- 成员 ----
            holder.appendChild(K.groupTitle(`成员（${users.length}）`, canWrite ? K.btn('添加成员', () => userForm(null), 'btn-sm') : null));
            if (!users.length) {
                holder.appendChild(K.group(h('div.set-row.muted.small', '还没有成员。当前使用网关登录账号；添加成员后可启用团队模式。')));
            } else {
                const rows = users.map((u) => h('div.set-row', { dataset: { user: u.username } },
                    h('div.set-row-main',
                        h('div.set-row-title', u.displayName || u.username,
                            u.displayName && u.displayName !== u.username ? h('span.faint.small', { style: { marginLeft: '6px' } }, u.username) : null),
                        h('div.set-row-desc', `${IDENTITY[u.identitySource] || '密码'}${u.providerAccountBound ? ' · 已绑定提供商账号' : ''}`)),
                    h('span.badge' + (u.role === 'owner' ? '.primary' : ''), ROLE_LABEL[u.role] || u.role),
                    u.enabled ? null : h('span.badge.warning', '已禁用'),
                    canWrite ? h('div.row-actions',
                        K.btn('编辑', () => userForm(u), 'btn-sm btn-ghost'),
                        K.btn('删除', () => delUser(u), 'btn-sm btn-ghost', { 'aria-label': '删除成员 ' + u.username })) : null));
                holder.appendChild(h('div.set-group', ...rows));
            }

            // ---- 角色（只读） ----
            holder.appendChild(K.groupTitle('角色'));
            holder.appendChild(h('div.set-group', ...Object.entries(roles).map(([name, r]) => h('div.set-row', { dataset: { role: name } },
                h('div.set-row-main',
                    h('div.set-row-title', name, name === cfg.defaultRole ? h('span.badge', { style: { marginLeft: '6px' } }, '默认') : null),
                    h('div.set-row-desc', `权限：${(r.scopes || []).map((s) => SCOPE_LABEL[s] || s).join('、') || '无'} · 他人会话：${SESSION[r.sessionsOthers] || r.sessionsOthers} · 沙盒：${SANDBOX[r.sandbox] || r.sandbox}`
                        + ((r.agents || []).length ? ` · 智能体：${r.agents.join('、')}` : ''))),
                h('span.badge', `${users.filter((u) => u.role === name).length} 人`)))));
            holder.appendChild(h('p.muted.small', '角色定义为只读展示；如需自定义角色，请在 GLaDOS 配置文件的 team.roles 中调整。'));
        }

        function userForm(u) {
            const editing = !!u;
            const roles = Object.keys(cfg.roles || {});
            const username = h('input.input', { type: 'text', placeholder: '登录用户名（字母、数字、._-）', disabled: editing, autocomplete: 'off' });
            const pw = h('input.input', { type: 'password', autocomplete: 'new-password', placeholder: editing ? '留空保持不变' : '至少 8 位', 'aria-label': '密码' });
            const role = h('select.select', ...roles.map((r) => h('option', { value: r, selected: r === (editing ? u.role : cfg.defaultRole) }, r)));
            const display = h('input.input', { type: 'text', placeholder: '默认同用户名' });
            const enabled = K.sw(editing ? u.enabled : true);
            if (editing) { username.value = u.username; display.value = u.displayName || ''; }
            const err = h('div.set-inline-err', { hidden: true, role: 'alert' });
            const body = h('div.set-form',
                K.field('用户名', username), K.field(editing ? '新密码' : '密码', pw), K.field('角色', role),
                K.details('高级', K.field('显示名称', display), K.row({ title: '启用该成员', desc: '禁用后无法登录', control: enabled })),
                err);
            modal({
                title: editing ? `编辑成员：${u.username}` : '添加成员', body,
                actions: [{ label: '取消' }, { label: '保存', kind: 'primary', keepOpen: true, onClick: async (close) => {
                    err.hidden = true;
                    try {
                        const data = { role: role.value, enabled: enabled.querySelector('input').checked };
                        if (display.value.trim() || editing) data.displayName = display.value.trim() || (editing ? u.username : username.value.trim());
                        if (editing) {
                            if (pw.value) data.password = pw.value;
                            await Desk.api.put('/api/team/users/' + encodeURIComponent(u.username), data);
                        } else {
                            data.username = username.value.trim();
                            if (!/^[A-Za-z0-9._-]{1,64}$/.test(data.username)) throw new Error('用户名必须为 1-64 位字母、数字或 . _ -');
                            if (pw.value.length < 8) throw new Error('密码至少 8 位');
                            data.password = pw.value;
                            data.identitySource = 'password';
                            if (!data.displayName) data.displayName = data.username;
                            await Desk.api.post('/api/team/users', data);
                        }
                        pw.value = '';
                        close(); toast(editing ? '成员已更新' : '成员已添加', 'success'); await load();
                    } catch (e) { err.textContent = K.errMsg(e); err.hidden = false; }
                } }],
            });
        }

        async function delUser(u) {
            if (!await confirm({ title: '删除成员', danger: true, confirmLabel: '删除', message: `确定删除成员「${u.username}」吗？该账号将无法再登录。` })) return;
            try { await Desk.api.del('/api/team/users/' + encodeURIComponent(u.username)); toast('成员已删除', 'success'); }
            catch (e) { toast(K.errMsg(e), 'error', 6000); }
            await load();
        }

        load();
    }

    Desk.settings.register({ id: 'members', title: '成员与权限', icon: 'users', order: 40, render });
})();
