/**
 * 重新读取服务端配置会覆盖当前表单。存在未保存修改时先确认，
 * 避免成员/角色增删后的自动刷新静默丢弃用户已经改好的设置。
 */
GLaDOSConsole.prototype.confirmTeamDeploymentReload = function () {
    return new Promise(resolve => {
        this.showConfirm({
            title: '有未保存修改',
            body: '<p>当前页面的部署设置或角色修改还没有保存。重新读取配置会丢弃这些修改。</p>',
            confirmText: '放弃并重新读取',
            cancelText: '继续编辑',
            confirmClass: 'btn-danger',
            onConfirm: () => resolve(true),
            onCancel: () => resolve(false)
        });
    });
};

GLaDOSConsole.prototype.loadTeamDeployment = async function (options) {
    const reload = options || {};
    if (this._teamDeploymentDirty && !reload.force) {
        if (!await this.confirmTeamDeploymentReload()) return;
        this._teamDeploymentDirty = false;
        this._teamDeploymentSaveState = 'saved';
        this.updateTeamDeploymentSaveStatus();
    }
    const page = document.getElementById('page-team-deployment');
    const stateEl = document.getElementById('teamDeploymentState');
    const content = document.getElementById('teamDeploymentContent');
    if (stateEl) {
        stateEl.hidden = false;
        this.renderDataState(stateEl, 'loading');
    }
    if (content) content.hidden = true;
    this._teamDeploymentSaveState = 'loading';
    try {
        // ARC-02：配置读取按页面 key 串行化，重复进入/刷新时旧响应作废。
        const response = await this.guardedRequest('team-deployment:config', '/api/team/config', { cache: 'no-store' });
        if (!response) return;
        if (!response.ok) {
            const state = this.getHttpState(response);
            const detail = await this.getResponseErrorMessage(response, '人类团队配置加载失败');
            if (stateEl) this.renderDataState(stateEl, state, { detail, onRetry: () => this.loadTeamDeployment() });
            return;
        }
        this.teamDeploymentState = await response.json();
        this.renderTeamDeployment();
        this.bindTeamDeploymentEvents();
        this.captureTeamDeploymentSnapshot();
        if (stateEl) stateEl.hidden = true;
        if (content) content.hidden = false;
    } catch (error) {
        GLaDOSLogger.error('Failed to load human team config:', error);
        if (stateEl) this.renderDataState(stateEl, 'error', { detail: error.message || '配置加载失败', onRetry: () => this.loadTeamDeployment() });
        else if (page) this.renderDataState(page, 'error', { detail: error.message || '配置加载失败', onRetry: () => this.loadTeamDeployment() });
    }
};

GLaDOSConsole.prototype.readTeamApiError = async function (response, fallback) {
    try { const data = await response.json(); return data.error || fallback; }
    catch (_) { return fallback; }
};

GLaDOSConsole.prototype.renderTeamDeployment = function () {
    const state = this.teamDeploymentState || { roles: {}, users: [], coAuthor: {} };
    const roles = state.roles || {};
    const defaultRole = document.getElementById('teamDefaultRole');
    if (!defaultRole) return;
    defaultRole.innerHTML = Object.keys(roles).map(name =>
        `<option value="${this.escapeHtml(name)}" ${name === state.defaultRole ? 'selected' : ''}>${this.escapeHtml(name)}</option>`
    ).join('');
    document.getElementById('teamDeploymentEnabled').checked = state.enabled === true;
    document.getElementById('teamProviderFallback').checked = state.providerAccountFallback !== false;
    document.getElementById('teamCoAuthorEnabled').checked = state.coAuthor?.enabled === true;
    document.getElementById('teamCoAuthorDomain').value = state.coAuthor?.emailDomain || '';
    this.renderTeamUsers(state.users || [], roles);
    this.renderTeamRoles(roles, state.defaultRole);
};

GLaDOSConsole.prototype.bindTeamDeploymentEvents = function () {
    const save = document.getElementById('teamDeploymentSave');
    const addUser = document.getElementById('teamAddUser');
    const addRole = document.getElementById('teamAddRole');
    if (save) save.onclick = () => this.saveTeamDeploymentConfig();
    if (addUser) addUser.onclick = () => this.openTeamUserForm(null);
    if (addRole) addRole.onclick = () => this.openTeamRoleForm(null);
    const page = document.getElementById('page-team-deployment');
    if (page && page.dataset.dirtyBound !== 'true') {
        page.dataset.dirtyBound = 'true';
        const markDirty = () => this.updateTeamDeploymentDirtyState();
        page.addEventListener('input', markDirty);
        page.addEventListener('change', markDirty);
    }
};

GLaDOSConsole.prototype.getTeamDeploymentSnapshot = function () {
    const roles = this.teamDeploymentState?.roles || {};
    return JSON.stringify({
        enabled: document.getElementById('teamDeploymentEnabled')?.checked === true,
        defaultRole: document.getElementById('teamDefaultRole')?.value || '',
        providerAccountFallback: document.getElementById('teamProviderFallback')?.checked === true,
        coAuthor: {
            enabled: document.getElementById('teamCoAuthorEnabled')?.checked === true,
            emailDomain: document.getElementById('teamCoAuthorDomain')?.value.trim() || ''
        },
        roles
    });
};

GLaDOSConsole.prototype.captureTeamDeploymentSnapshot = function () {
    const state = this.teamDeploymentState || {};
    // 同时保留一份基线数据，让“放弃修改”能真正还原表单而不是只清脏标记。
    this._teamDeploymentBaseline = {
        enabled: state.enabled === true,
        defaultRole: state.defaultRole || '',
        providerAccountFallback: state.providerAccountFallback !== false,
        coAuthor: {
            enabled: state.coAuthor?.enabled === true,
            emailDomain: state.coAuthor?.emailDomain || ''
        },
        roles: JSON.parse(JSON.stringify(state.roles || {}))
    };
    this._teamDeploymentSnapshot = this.getTeamDeploymentSnapshot();
    this._teamDeploymentDirty = false;
    this._teamDeploymentSaveState = 'saved';
    this.updateTeamDeploymentSaveStatus();
};

GLaDOSConsole.prototype.updateTeamDeploymentDirtyState = function () {
    if (!this._teamDeploymentSnapshot || this._teamDeploymentSaveState === 'saving') return;
    this._teamDeploymentDirty = this.getTeamDeploymentSnapshot() !== this._teamDeploymentSnapshot;
    // 回到基线即清除失败态，避免“显示保存失败但按钮不可点”的死角。
    if (!this._teamDeploymentDirty) this._teamDeploymentSaveState = 'saved';
    else if (this._teamDeploymentSaveState !== 'error') this._teamDeploymentSaveState = 'dirty';
    this.updateTeamDeploymentSaveStatus();
};

GLaDOSConsole.prototype.updateTeamDeploymentSaveStatus = function () {
    const status = document.getElementById('teamDeploymentSaveStatus');
    const button = document.getElementById('teamDeploymentSave');
    if (!status || !button) return;
    status.className = 'team-deployment-save-status';
    const state = this._teamDeploymentSaveState || 'loading';
    const labels = {
        loading: '正在读取配置…', dirty: '有未保存修改', saving: '正在保存…', saved: '配置已保存', error: '保存失败，修改仍保留'
    };
    status.textContent = labels[state] || labels.loading;
    status.classList.add(`is-${state}`);
    button.disabled = state === 'loading' || state === 'saving' || !this._teamDeploymentDirty;
};

/**
 * 放弃修改：从基线还原配置与表单，而不是只把脏标记改回 false。
 * 成员/角色增删是立即写入服务端的，基线里保存的是最近一次成功读取的结果。
 */
GLaDOSConsole.prototype.discardTeamDeploymentChanges = function () {
    const baseline = this._teamDeploymentBaseline;
    if (baseline && this.teamDeploymentState) {
        this.teamDeploymentState = Object.assign({}, this.teamDeploymentState, {
            enabled: baseline.enabled,
            defaultRole: baseline.defaultRole,
            providerAccountFallback: baseline.providerAccountFallback,
            coAuthor: { enabled: baseline.coAuthor.enabled, emailDomain: baseline.coAuthor.emailDomain },
            roles: JSON.parse(JSON.stringify(baseline.roles))
        });
        this.renderTeamDeployment();
    }
    this._teamDeploymentDirty = false;
    if (this._teamDeploymentSaveState !== 'loading') this._teamDeploymentSaveState = 'saved';
    this.updateTeamDeploymentSaveStatus();
};

/**
 * 对比基线与待保存配置，列出会影响身份/权限的改动。
 * 只描述可从现有数据确定的差异，不推断服务端将如何处理。
 */
GLaDOSConsole.prototype.describeTeamDeploymentImpact = function (next) {
    const base = this._teamDeploymentBaseline;
    if (!base) return [];
    const impact = [];
    if (base.enabled !== next.enabled) {
        impact.push(next.enabled
            ? '启用人类团队模式：成员将按角色权限访问 Gateway。'
            : '关闭人类团队模式：团队成员将不再按此配置登录 Gateway。');
    }
    if (base.defaultRole !== next.defaultRole) {
        impact.push(`新成员默认角色由“${base.defaultRole || '未设置'}”改为“${next.defaultRole}”。`);
    }
    if (base.providerAccountFallback !== next.providerAccountFallback) {
        impact.push(next.providerAccountFallback
            ? '开启提供商账号回退：未绑定个人账号的成员可使用全局提供商账号。'
            : '关闭提供商账号回退：未绑定个人账号的成员将无法使用全局提供商账号。');
    }
    const baseCoAuthor = base.coAuthor || {};
    const nextCoAuthor = next.coAuthor || {};
    if (baseCoAuthor.enabled !== nextCoAuthor.enabled) {
        impact.push(nextCoAuthor.enabled ? '启用 Git 协作署名。' : '关闭 Git 协作署名。');
    } else if (nextCoAuthor.enabled && baseCoAuthor.emailDomain !== nextCoAuthor.emailDomain) {
        impact.push(`协作署名邮箱域由“${baseCoAuthor.emailDomain || '空'}”改为“${nextCoAuthor.emailDomain || '空'}”。`);
    }
    const baseRoles = base.roles || {};
    const nextRoles = next.roles || {};
    const removed = Object.keys(baseRoles).filter(name => !(name in nextRoles));
    const added = Object.keys(nextRoles).filter(name => !(name in baseRoles));
    if (removed.length) impact.push(`删除角色：${removed.join('、')}。已分配该角色的成员会失去对应权限。`);
    if (added.length) impact.push(`新增角色：${added.join('、')}。`);
    const changed = Object.keys(nextRoles).filter(name =>
        name in baseRoles && JSON.stringify(baseRoles[name]) !== JSON.stringify(nextRoles[name]));
    if (changed.length) impact.push(`修改角色权限：${changed.join('、')}。`);
    return impact;
};

GLaDOSConsole.prototype.renderTeamUsers = function (users, roles) {
    const body = document.getElementById('teamUsersBody');
    if (!body) return;
    if (!users.length) {
        this.renderTableState(body, 'empty', 5, {
            emptyTitle: '暂无成员',
            emptyDetail: '请先添加一个所有者或其他角色成员。'
        });
        return;
    }
    body.innerHTML = users.map(user => {
        // owner 是后端内置角色，这里只做标识，不代替后端的“最后一个 owner”校验。
        const ownerBadge = user.role === 'owner'
            ? ' <span class="badge badge-active">所有者</span>' : '';
        return `<tr>
        <td><div class="team-user-name"><strong>${this.escapeHtml(user.displayName || user.username)}</strong><small>${this.escapeHtml(user.username)}</small></div></td>
        <td>${this.escapeHtml(user.role || '-')}${ownerBadge}</td>
        <td>${this.escapeHtml(this.teamIdentityLabel(user.identitySource))}${user.providerAccountBound ? ' · 提供商账号已绑定' : ''}</td>
        <td><span class="badge ${user.enabled ? 'badge-success' : 'badge-disabled'}">${user.enabled ? '已启用' : '已禁用'}</span></td>
        <td><button class="btn btn-text team-user-edit" data-username="${this.escapeHtml(user.username)}">编辑</button><button class="btn btn-text btn-danger team-user-delete" data-username="${this.escapeHtml(user.username)}">删除</button></td>
    </tr>`;
    }).join('');
    body.querySelectorAll('.team-user-edit').forEach(button => {
        button.onclick = () => this.openTeamUserForm(button.dataset.username);
    });
    body.querySelectorAll('.team-user-delete').forEach(button => {
        button.onclick = () => this.deleteTeamUser(button.dataset.username);
    });
};

GLaDOSConsole.prototype.renderTeamRoles = function (roles, defaultRole) {
    const grid = document.getElementById('teamRolesGrid');
    if (!grid) return;
    const users = this.teamDeploymentState?.users || [];
    if (!Object.keys(roles).length) {
        this.renderDataState(grid, 'empty', {
            emptyTitle: '暂无角色',
            emptyDetail: '请先添加一个角色，再为成员分配权限。'
        });
        return;
    }
    grid.innerHTML = Object.entries(roles).map(([name, role]) => {
        const assigned = users.filter(user => user.role === name).length;
        const scopes = Array.isArray(role.scopes) && role.scopes.length ? role.scopes.join(', ') : '不限制智能体范围';
        const agents = Array.isArray(role.agents) && role.agents.length ? role.agents.join(', ') : '全部智能体';
        const deleteButton = name === defaultRole || assigned > 0 ? '' : `<button class="btn btn-text btn-danger team-role-delete" data-role="${this.escapeHtml(name)}">删除</button>`;
        return `<article class="team-role-card"><header><div><h3>${this.escapeHtml(name)}</h3><small>${name === defaultRole ? '默认角色 · ' : ''}${assigned} 名成员</small></div><span><button class="btn btn-text team-role-edit" data-role="${this.escapeHtml(name)}">编辑</button>${deleteButton}</span></header>
            <div class="team-role-meta"><span>会话权限：<code title="view=只读，write=可写，none=不可见">${this.escapeHtml(role.sessionsOthers || 'view')}</code><small>（${this.escapeHtml(this.getTeamSessionLabel(role.sessionsOthers))}）</small></span><span>沙盒：<code title="inherit=继承，required=强制，disabled=关闭">${this.escapeHtml(role.sandbox || 'inherit')}</code><small>（${this.escapeHtml(this.getTeamSandboxLabel(role.sandbox))}）</small></span><span>权限范围：<code>${this.escapeHtml(scopes)}</code></span><span>允许的智能体：<code>${this.escapeHtml(agents)}</code></span></div></article>`;
    }).join('');
    grid.querySelectorAll('.team-role-edit').forEach(button => {
        button.onclick = () => this.openTeamRoleForm(button.dataset.role);
    });
    grid.querySelectorAll('.team-role-delete').forEach(button => {
        button.onclick = () => {
            delete this.teamDeploymentState.roles[button.dataset.role];
            this.renderTeamDeployment();
            this.updateTeamDeploymentDirtyState();
            this.showToast('角色已移除，请点击”保存全部配置”', 'info');
        };
    });
};

/** 角色会话权限的中文释义，原值保留供排障。 */
GLaDOSConsole.prototype.getTeamSessionLabel = function (value) {
    switch (value) {
        case 'write': return '可写';
        case 'none': return '不可见';
        case 'view':
        default: return '只读';
    }
};

/** 角色沙盒策略的中文释义，原值保留供排障。 */
GLaDOSConsole.prototype.getTeamSandboxLabel = function (value) {
    switch (value) {
        case 'required': return '强制';
        case 'disabled': return '关闭';
        case 'inherit':
        default: return '继承';
    }
};

GLaDOSConsole.prototype.teamIdentityLabel = function (source) {
    return { password: '密码', 'trusted-proxy': '受信代理', oidc: 'OIDC（单点登录）' }[source] || source || '未指定';
};

GLaDOSConsole.prototype.saveTeamDeploymentConfig = async function () {
    const state = this.teamDeploymentState;
    if (!state) return false;
    const roles = state.roles || {};
    const defaultRole = document.getElementById('teamDefaultRole').value;
    if (!defaultRole || !roles[defaultRole]) { this.showToast('请先配置默认角色', 'warning'); return false; }
    // 影响范围先讲清楚再写入：只有确实会影响身份或权限的改动才打断，
    // 普通字段调整保持一键保存，不为“少打扰”隐藏风险，也不为提示而提示。
    const impact = this.describeTeamDeploymentImpact({
        enabled: document.getElementById('teamDeploymentEnabled').checked,
        defaultRole,
        providerAccountFallback: document.getElementById('teamProviderFallback').checked,
        coAuthor: {
            enabled: document.getElementById('teamCoAuthorEnabled').checked,
            emailDomain: document.getElementById('teamCoAuthorDomain').value.trim()
        },
        roles
    });
    if (impact.length) {
        const confirmed = await new Promise(resolve => {
            this.showConfirm({
                title: '确认保存这些影响',
                body: `<p>本次保存会改变以下身份或权限设置：</p><ul>${impact.map(item => `<li>${this.escapeHtml(item)}</li>`).join('')}</ul>
                    <p>“最后一个 owner”等硬性约束由服务端校验，前端提示不能替代校验结果。</p>`,
                confirmText: '确认保存',
                cancelText: '返回检查',
                onConfirm: () => resolve(true),
                onCancel: () => resolve(false)
            });
        });
        if (!confirmed) {
            this.updateTeamDeploymentSaveStatus();
            return false;
        }
    }
    this._teamDeploymentSaveState = 'saving';
    this.updateTeamDeploymentSaveStatus();
    try {
        const response = await this.authFetch('/api/team/config', {
            method: 'PUT', headers: { 'Content-Type': 'application/json' },
            body: JSON.stringify({
                enabled: document.getElementById('teamDeploymentEnabled').checked,
                defaultRole,
                providerAccountFallback: document.getElementById('teamProviderFallback').checked,
                coAuthor: {
                    enabled: document.getElementById('teamCoAuthorEnabled').checked,
                    emailDomain: document.getElementById('teamCoAuthorDomain').value.trim()
                },
                roles
            })
        });
        if (!response.ok) {
            this._teamDeploymentSaveState = 'error';
            this._teamDeploymentDirty = true;
            this.updateTeamDeploymentSaveStatus();
            this.showToast(await this.getResponseErrorMessage(response, '保存失败，修改仍保留'), 'error');
            return false;
        }
        this.teamDeploymentState = await response.json();
        this.renderTeamDeployment();
        this.captureTeamDeploymentSnapshot();
        this.showToast('人类团队配置已保存', 'success');
        return true;
    } catch (error) {
        this._teamDeploymentSaveState = 'error';
        this._teamDeploymentDirty = true;
        this.updateTeamDeploymentSaveStatus();
        this.showToast('保存失败，修改仍保留：' + error.message, 'error');
        return false;
    }
};

GLaDOSConsole.prototype.openTeamUserForm = function (username) {
    const existing = (this.teamDeploymentState?.users || []).find(user => user.username === username);
    const roles = this.teamDeploymentState?.roles || {};
    const roleOptions = Object.keys(roles).map(role => `<option value="${this.escapeHtml(role)}" ${role === (existing?.role || this.teamDeploymentState.defaultRole) ? 'selected' : ''}>${this.escapeHtml(role)}</option>`).join('');
    const title = existing ? `编辑成员：${this.escapeHtml(username)}` : '添加成员';
    const html = `<div class="team-modal-grid">
        <div class="form-group"><label>用户名</label><input class="form-control" id="teamUserUsername" value="${this.escapeHtml(existing?.username || '')}" ${existing ? 'disabled' : ''} placeholder="例如 alice"></div>
        <div class="form-group"><label>显示名称</label><input class="form-control" id="teamUserDisplayName" value="${this.escapeHtml(existing?.displayName || '')}" placeholder="例如 Alice"></div>
        <div class="form-group"><label>${existing ? '新密码（留空保持不变）' : '密码'}</label><input type="password" class="form-control" id="teamUserPassword" autocomplete="new-password" placeholder="至少 8 位"></div>
        <div class="form-group"><label>角色</label><select class="form-control" id="teamUserRole">${roleOptions}</select></div>
        <div class="form-group"><label>身份来源</label><select class="form-control" id="teamUserIdentity"><option value="password" ${existing?.identitySource === 'password' || !existing ? 'selected' : ''}>密码</option><option value="trusted-proxy" ${existing?.identitySource === 'trusted-proxy' ? 'selected' : ''}>受信代理</option><option value="oidc" ${existing?.identitySource === 'oidc' ? 'selected' : ''}>OIDC</option></select></div>
        <div class="form-group"><label>头像地址（可选）</label><input class="form-control" id="teamUserAvatar" value="${this.escapeHtml(existing?.avatar || '')}" placeholder="https://..."></div>
        <label class="team-check-row form-group-full"><input type="checkbox" id="teamUserEnabled" ${existing?.enabled !== false ? 'checked' : ''}><span><strong>启用成员</strong><small>禁用后无法登录 Gateway。</small></span></label>
        <p class="team-form-note form-group-full">用户名用于登录和配置索引，创建后不能修改。</p>
    </div>`;
    this.showModal(title, html, async () => {
        const data = {
            displayName: document.getElementById('teamUserDisplayName').value.trim(),
            role: document.getElementById('teamUserRole').value,
            identitySource: document.getElementById('teamUserIdentity').value,
            avatar: document.getElementById('teamUserAvatar').value.trim(),
            enabled: document.getElementById('teamUserEnabled').checked
        };
        const password = document.getElementById('teamUserPassword').value;
        if (!existing) { data.username = document.getElementById('teamUserUsername').value.trim(); data.password = password; }
        else if (password) data.password = password;
        if (!data.displayName) data.displayName = existing?.username || data.username;
        const path = existing ? `/api/team/users/${encodeURIComponent(username)}` : '/api/team/users';
        const response = await this.authFetch(path, { method: existing ? 'PUT' : 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify(data) });
        if (!response.ok) { this.showToast(await this.readTeamApiError(response, '成员保存失败'), 'error'); return false; }
        await this.loadTeamDeployment();
        this.showToast(existing ? '成员已更新' : '成员已添加', 'success');
    });
};

GLaDOSConsole.prototype.deleteTeamUser = function (username) {
    this.showConfirm({ title: '删除成员', body: `<p>确定删除成员 <code>${this.escapeHtml(username)}</code> 吗？该操作会移除其 Gateway 登录身份。</p>`, confirmText: '删除', confirmClass: 'btn-danger', onConfirm: async () => {
        const response = await this.authFetch(`/api/team/users/${encodeURIComponent(username)}`, { method: 'DELETE' });
        if (!response.ok) { this.showToast(await this.readTeamApiError(response, '删除失败'), 'error'); return; }
        await this.loadTeamDeployment();
        this.showToast('成员已删除', 'success');
    }});
};

GLaDOSConsole.prototype.openTeamRoleForm = function (roleName) {
    const existing = roleName ? this.teamDeploymentState.roles[roleName] : null;
    const html = `<div class="team-modal-grid">
        <div class="form-group"><label>角色名称</label><input class="form-control" id="teamRoleName" value="${this.escapeHtml(roleName || '')}" ${roleName ? 'disabled' : ''} placeholder="例如 reviewer"></div>
        <div class="form-group"><label>可查看其他会话</label><select class="form-control" id="teamRoleSessions"><option value="none" ${existing?.sessionsOthers === 'none' ? 'selected' : ''}>不可见</option><option value="view" ${!existing || existing.sessionsOthers === 'view' ? 'selected' : ''}>只读</option><option value="write" ${existing?.sessionsOthers === 'write' ? 'selected' : ''}>可写</option></select></div>
        <div class="form-group"><label>沙盒策略</label><select class="form-control" id="teamRoleSandbox"><option value="inherit" ${!existing || existing.sandbox === 'inherit' ? 'selected' : ''}>继承</option><option value="required" ${existing?.sandbox === 'required' ? 'selected' : ''}>强制</option><option value="disabled" ${existing?.sandbox === 'disabled' ? 'selected' : ''}>关闭</option></select></div>
        <div class="form-group form-group-full"><label>权限范围（Scopes，用逗号分隔）</label><input class="form-control" id="teamRoleScopes" value="${this.escapeHtml((existing?.scopes || []).join(', '))}" placeholder="operator.read, operator.write"></div>
        <div class="form-group form-group-full"><label>允许的智能体（用逗号分隔，留空表示全部）</label><input class="form-control" id="teamRoleAgents" value="${this.escapeHtml((existing?.agents || []).join(', '))}" placeholder="留空表示全部智能体"></div>
    </div>`;
    this.showModal(roleName ? `编辑角色：${this.escapeHtml(roleName)}` : '添加角色', html, async () => {
        const name = document.getElementById('teamRoleName').value.trim();
        if (!name || !/^[A-Za-z0-9._-]{1,32}$/.test(name)) { this.showToast('角色名称只能包含字母、数字、点、下划线和短横线', 'warning'); return false; }
        const split = id => document.getElementById(id).value.split(',').map(item => item.trim()).filter(Boolean);
        const next = { sessionsOthers: document.getElementById('teamRoleSessions').value, sandbox: document.getElementById('teamRoleSandbox').value, scopes: split('teamRoleScopes'), agents: split('teamRoleAgents') };
        const roles = { ...(this.teamDeploymentState.roles || {}) };
        if (!roleName && roles[name]) { this.showToast('角色已存在', 'warning'); return false; }
        roles[name] = next;
        this.teamDeploymentState.roles = roles;
        this.renderTeamDeployment();
        this.showToast('角色已更新，请点击页面上的“保存全部配置”', 'info');
    });
};
