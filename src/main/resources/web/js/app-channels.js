// GLaDOS Web Console - dynamically discovered OpenClaw channels
GLaDOSConsole.prototype.loadChannels = async function () {
    const grid = document.getElementById('channelsGrid');
    this.renderListLoading(grid);
    try {
        // ARC-02：通道列表按页面 key 串行化。连续进入/刷新时旧响应被取消或作废，
        // 不会用过期数据覆盖新渲染，也不会在已离开页面后弹错误。
        const response = await this.guardedRequest('channels:list', '/api/channels');
        if (!response) return;
        if (!response.ok) {
            const state = this.getHttpState(response);
            this.handleListLoadFailure(grid, state, { detail: await this.getResponseErrorMessage(response, '通道列表加载失败'), onRetry: () => this.loadChannels() });
            return;
        }
        const channels = await response.json();
        if (!Array.isArray(channels) || channels.length === 0) {
            this.markListDataLoaded(grid);
            this.renderDataState(grid, 'empty', { emptyTitle: '暂无可用通道', emptyDetail: '请先安装并启用提供 channel 的 OpenClaw 插件。' });
            return;
        }
        grid.innerHTML = channels.map(ch => {
            const name = ch.name || '';
            const title = (ch.meta && (ch.meta.label || ch.meta.name)) || name;
            return `<div class="card" data-channel="${this.escapeHtml(name)}">
                <div class="card-header"><span class="badge ${ch.enabled ? 'badge-success' : 'badge-disabled'}">${ch.enabled ? '已启用' : '已禁用'}</span>
                    <span class="card-title">${this.escapeHtml(title)}</span></div>
                <div class="card-body"><p>插件：${this.escapeHtml(ch.pluginId || '未知插件')}</p>
                    <p>运行状态：${ch.running ? '运行中' : '未运行'}</p></div>
                <div class="card-footer channel-card-actions">
                    <button class="btn btn-text" ${this.actionAttributes('editChannel', [name])}>配置通道</button>
                    <button class="btn btn-text" ${this.actionAttributes('openPairingManager', [name])}>配对管理</button>
                </div>
            </div>`;
        }).join('');
        this.markListDataLoaded(grid);
    } catch (error) {
        this.handleListLoadFailure(grid, 'error', { detail: error.message, onRetry: () => this.loadChannels() });
        GLaDOSLogger.error('Failed to load channels:', error);
    }
};

GLaDOSConsole.prototype.openPairingManager = async function (channel) {
    try {
        const response = await this.guardedRequest('channels:pairing',
            `/api/channels/${encodeURIComponent(channel)}/pairing`, { cache: 'no-store' });
        if (!response) return;
        if (!response.ok) throw new Error(await this.readApiError(response, '无法读取配对记录'));
        const data = await response.json();
        this.renderPairingManager(channel, Array.isArray(data.pairings) ? data.pairings : []);
    } catch (error) {
        this.showToast(error.message || '配对记录加载失败', 'error');
    }
};

GLaDOSConsole.prototype.renderPairingManager = function (channel, pairings) {
    const statusText = { pending: '待批准', approved: '已批准', expired: '已过期', rejected: '已拒绝', revoked: '已撤销' };
    const rows = pairings.length ? pairings.map(item => {
        const status = item.status || 'unknown';
        const statusLabel = statusText[status] || '状态未知';
        const select = status === 'pending'
            ? `<input type="checkbox" class="pairing-select" data-user-id="${this.escapeHtml(item.channelUserId || '')}" aria-label="选择用户 ${this.escapeHtml(item.channelUserId || '')}">` : '';
        const revoke = status === 'approved'
            ? `<button class="btn btn-text btn-danger pairing-revoke" data-user-id="${this.escapeHtml(item.channelUserId || '')}">撤销</button>` : '';
        return `<tr>
            <td class="pairing-user-cell">${select}<code class="pairing-user-id">${this.escapeHtml(item.channelUserId || '-')}</code></td>
            <td class="pairing-status-cell"><span class="badge pairing-status-${this.escapeHtml(status)}">${this.escapeHtml(statusLabel)}</span></td>
            <td class="pairing-time-cell">${this.escapeHtml(this.formatPairingTime(item.createdAt))}</td>
            <td class="pairing-time-cell">${this.escapeHtml(this.formatPairingTime(item.expiresAt))}</td>
            <td class="pairing-action-cell">${revoke}</td>
        </tr>`;
    }).join('') : '<tr><td colspan="5" class="empty-state">暂无配对记录</td></tr>';
    const html = `<div class="pairing-manager">
        <p class="pairing-intro">配对码由消息通道发给用户。确认用户提供的配对码后，在这里批准接入；不认识的请求可以选中后拒绝。配对码过期后不会自动授权，用户再次发消息时会生成新码。</p>
        <div class="pairing-approve-row">
            <div class="pairing-code-field">
                <label for="pairingCodeInput">配对码</label>
                <input id="pairingCodeInput" class="form-control" inputmode="text" maxlength="32" placeholder="输入配对码">
            </div>
            <div class="pairing-action-group">
                <button id="pairingApproveButton" class="btn btn-primary">批准配对</button>
                <button id="pairingRejectButton" class="btn btn-danger" disabled>拒绝选中</button>
                <button id="pairingRefreshButton" class="btn btn-secondary" title="刷新配对记录">刷新</button>
            </div>
        </div>
        <div id="pairingMessage" class="form-hint" aria-live="polite"></div>
        <div class="pairing-table-wrap"><table class="pairing-table"><colgroup>
            <col class="pairing-col-user"><col class="pairing-col-status"><col class="pairing-col-time"><col class="pairing-col-time"><col class="pairing-col-action">
        </colgroup><thead><tr>
            <th scope="col"><label class="pairing-select-all"><input id="pairingSelectAll" type="checkbox" aria-label="选择所有待批准请求"><span>用户 ID</span></label></th>
            <th scope="col">状态</th><th scope="col">创建时间</th><th scope="col">过期时间</th><th scope="col">操作</th>
        </tr></thead><tbody>${rows}</tbody></table></div>
    </div>`;
    this.showModal(`配对管理：${this.escapeHtml(channel)}`, html, null, '关闭');
    this.setModalLarge(true);
    const body = document.getElementById('modalBody');
    body.classList.add('pairing-modal-body');
    const message = body.querySelector('#pairingMessage');
    const selectAll = body.querySelector('#pairingSelectAll');
    const rejectButton = body.querySelector('#pairingRejectButton');
    const selectedUsers = () => Array.from(body.querySelectorAll('.pairing-select:checked')).map(input => input.dataset.userId);
    const updateSelectionState = () => {
        const selected = selectedUsers();
        rejectButton.disabled = selected.length === 0;
        if (selectAll) selectAll.checked = selected.length > 0 && selected.length === body.querySelectorAll('.pairing-select').length;
    };
    if (selectAll) selectAll.onchange = () => {
        body.querySelectorAll('.pairing-select').forEach(input => { input.checked = selectAll.checked; });
        updateSelectionState();
    };
    body.querySelectorAll('.pairing-select').forEach(input => { input.onchange = updateSelectionState; });
    rejectButton.onclick = () => {
        const users = selectedUsers();
        if (!users.length) return;
        this.showConfirm({
            title: '拒绝配对请求', body: `<p>确定拒绝选中的 ${users.length} 个配对请求吗？拒绝后，这些请求不会获得访问权限。</p>`,
            confirmText: '拒绝', confirmClass: 'btn-danger', onConfirm: async () => {
                const results = await Promise.all(users.map(userId => this.authFetch(`/api/channels/${encodeURIComponent(channel)}/pairing/reject`, {
                    method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify({ userId })
                })));
                const failed = results.find(response => !response.ok);
                if (failed) { message.textContent = await this.readApiError(failed, '拒绝失败'); return; }
                this.showToast('配对请求已拒绝', 'success');
                this.openPairingManager(channel);
            }
        });
    };
    body.querySelector('#pairingRefreshButton').onclick = () => this.openPairingManager(channel);
    body.querySelector('#pairingApproveButton').onclick = async () => {
        const input = body.querySelector('#pairingCodeInput');
        const code = input.value.trim();
        if (!code) { message.textContent = '请输入配对码'; return; }
        const response = await this.authFetch(`/api/channels/${encodeURIComponent(channel)}/pairing/approve`, {
            method: 'POST', headers: { 'Content-Type': 'application/json' },
            body: JSON.stringify({ code, approvedBy: 'web-console' })
        });
        if (!response.ok) { message.textContent = await this.readApiError(response, '批准失败'); return; }
        this.showToast('配对已批准', 'success');
        this.openPairingManager(channel);
    };
    body.querySelectorAll('.pairing-revoke').forEach(button => {
        button.onclick = async () => {
            const userId = button.dataset.userId;
            this.showConfirm({
                title: '撤销配对', body: `<p>确定撤销用户 <code>${this.escapeHtml(userId)}</code> 的接入权限吗？</p>`,
                confirmText: '撤销', confirmClass: 'btn-danger', onConfirm: async () => {
                    const response = await this.authFetch(`/api/channels/${encodeURIComponent(channel)}/pairing/revoke`, {
                        method: 'POST', headers: { 'Content-Type': 'application/json' },
                        body: JSON.stringify({ userId })
                    });
                    if (!response.ok) { message.textContent = await this.readApiError(response, '撤销失败'); return; }
                    this.showToast('配对已撤销', 'success');
                    this.openPairingManager(channel);
                }
            });
        };
    });
};

GLaDOSConsole.prototype.formatPairingTime = function (value) {
    if (!value) return '-';
    const date = new Date(value);
    return Number.isNaN(date.getTime()) ? String(value) : date.toLocaleString();
};

GLaDOSConsole.prototype.editChannel = async function (name) {
    try {
        const channel = await (await this.authFetch(`/api/channels/${encodeURIComponent(name)}`)).json();
        const schema = channel.configSchema || {};
        const settings = channel.settings || {};
        const form = this.buildChannelConfigForm(schema, settings, channel.configuredSecrets || []);
        this.showModal(`通道：${this.escapeHtml(name)}`, `<p>该通道由 OpenClaw 插件提供。</p>
            <p class="text-muted">配置项由插件声明的 JSON Schema 自动生成。Secret 不会回显，留空表示保持原值。</p>
            <div class="form-group"><label>启用状态</label><select class="form-control" id="modalEnabled">
                <option value="true" ${channel.enabled ? 'selected' : ''}>启用</option>
                <option value="false" ${!channel.enabled ? 'selected' : ''}>禁用</option>
            </select></div>
            ${form.html}`, async () => {
            const enabled = document.getElementById('modalEnabled').value === 'true';
            const nextSettings = this.collectChannelConfig(form.fields, settings);
            const response = await this.authFetch(`/api/channels/${encodeURIComponent(name)}`, {
                method: 'PUT', headers: { 'Content-Type': 'application/json' },
                body: JSON.stringify({ enabled, settings: nextSettings })
            });
            if (!response.ok) throw new Error('通道配置更新失败');
            this.loadChannels();
        });
    } catch (error) { GLaDOSLogger.error('Failed to load channel:', error); }
};

GLaDOSConsole.prototype.buildChannelConfigForm = function (schema, settings, configuredSecrets) {
    const fields = [];
    const root = schema || {};
    const renderObject = (objectSchema, value, path, title, depth) => {
        const resolved = this.resolveChannelSchema(objectSchema, root, value);
        const properties = resolved.properties;
        if (!properties || typeof properties !== 'object') {
            return this.renderChannelJsonField(path || '__root__', title || '通道配置', value, objectSchema, configuredSecrets, fields, depth);
        }
        const body = Object.entries(properties)
            .filter(([key]) => !(depth === 0 && key === 'enabled'))
            .map(([key, property]) => renderProperty(key, property, value || {}, path, depth))
            .join('');
        return depth === 0 ? body : `<fieldset class="channel-config-group"><legend>${this.escapeHtml(title || '配置')}</legend>${body}</fieldset>`;
    };
    const renderProperty = (key, propertySchema, parentValue, parentPath, depth) => {
        const path = parentPath ? `${parentPath}.${key}` : key;
        const value = parentValue && Object.prototype.hasOwnProperty.call(parentValue, key) ? parentValue[key] : undefined;
        const resolved = this.resolveChannelSchema(propertySchema, root, value);
        const label = resolved.title || key;
        const description = resolved.description ? `<small class="text-muted">${this.escapeHtml(resolved.description)}</small>` : '';
        const secret = this.isChannelSecret(propertySchema, key);
        const configured = secret && configuredSecrets.includes(path);
        if (resolved.properties || (resolved.type === 'object' && resolved.additionalProperties)) {
            return renderObject(propertySchema, value || {}, path, label, depth + 1);
        }
        if (resolved.type === 'array' || resolved.type === 'object' || resolved.anyOf || resolved.oneOf) {
            return this.renderChannelJsonField(path, label, value, propertySchema, configuredSecrets, fields, depth, description);
        }
        const id = `channelSetting${fields.length}`;
        const field = { id, path, kind: resolved.type || 'string', secret, configured };
        fields.push(field);
        const initial = value !== undefined ? value : resolved.default;
        if (Array.isArray(resolved.enum)) {
            const options = resolved.enum.map(option => `<option value="${this.escapeHtml(String(option))}" ${String(option) === String(initial) ? 'selected' : ''}>${this.escapeHtml(String(option))}</option>`).join('');
            return `<div class="form-group"><label>${this.escapeHtml(label)}${configured ? '（已配置）' : ''}</label><select class="form-control" id="${id}">${options}</select>${description}</div>`;
        }
        if (resolved.type === 'boolean') {
            return `<div class="form-group"><label>${this.escapeHtml(label)}</label><select class="form-control" id="${id}"><option value="true" ${initial === true ? 'selected' : ''}>是</option><option value="false" ${initial === false ? 'selected' : ''}>否</option></select>${description}</div>`;
        }
        const inputType = secret ? 'password' : (resolved.type === 'number' || resolved.type === 'integer' ? 'number' : 'text');
        const placeholder = configured ? '留空保持原值' : (resolved.examples && resolved.examples[0] ? String(resolved.examples[0]) : '');
        return `<div class="form-group"><label>${this.escapeHtml(label)}${configured ? '（已配置）' : ''}</label><input type="${inputType}" class="form-control" id="${id}" autocomplete="${secret ? 'new-password' : 'off'}" value="${secret ? '' : this.escapeHtml(initial === undefined ? '' : String(initial))}" placeholder="${this.escapeHtml(placeholder)}">${description}</div>`;
    };
    return { html: renderObject(root, settings, '', '', 0), fields };
};

GLaDOSConsole.prototype.renderChannelJsonField = function (path, label, value, schema, configuredSecrets, fields, depth, description = '') {
    const id = `channelSetting${fields.length}`;
    const secret = this.isChannelSecret(schema, path.split('.').pop());
    fields.push({ id, path, kind: 'json', secret, configured: configuredSecrets.includes(path) });
    const initial = value === undefined ? '' : JSON.stringify(value, null, 2);
    return `<div class="form-group"><label>${this.escapeHtml(label || path)}${configuredSecrets.includes(path) ? '（已配置）' : ''}</label><textarea class="form-control" id="${id}" rows="5" placeholder="JSON 配置">${secret ? '' : this.escapeHtml(initial)}</textarea>${description}<small class="text-muted">复杂对象按 JSON 编辑；Secret 留空表示保持原值。</small></div>`;
};

GLaDOSConsole.prototype.collectChannelConfig = function (fields, original) {
    const settings = JSON.parse(JSON.stringify(original || {}));
    const setPath = (path, value) => {
        const parts = path.split('.');
        let target = settings;
        parts.forEach((part, index) => {
            if (index === parts.length - 1) target[part] = value;
            else target = target[part] || (target[part] = {});
        });
    };
    fields.forEach(field => {
        const input = document.getElementById(field.id);
        if (!input) return;
        if (field.secret && !input.value) return;
        let value = input.value;
        if (field.kind === 'json') {
            if (!value.trim()) return;
            try { value = JSON.parse(value); } catch (error) { throw new Error(`${field.path} 必须是有效 JSON`); }
        } else if (field.kind === 'boolean') {
            value = value === 'true';
        } else if (field.kind === 'number' || field.kind === 'integer') {
            value = Number(value);
        }
        if (field.path === '__root__') {
            if (!value || typeof value !== 'object' || Array.isArray(value)) throw new Error('通道配置必须是 JSON 对象');
            Object.keys(settings).forEach(key => delete settings[key]);
            Object.assign(settings, value);
            return;
        }
        setPath(field.path, value);
    });
    return settings;
};

GLaDOSConsole.prototype.resolveChannelSchema = function (schema, root, value) {
    let current = schema || {};
    if (current.$ref && current.$ref.startsWith('#/')) {
        let resolved = root;
        current.$ref.substring(2).split('/').forEach(part => { resolved = resolved && resolved[part]; });
        current = resolved || {};
    }
    const choices = current.anyOf || current.oneOf;
    if (Array.isArray(choices) && choices.length) {
        const matching = choices.find(choice => {
            if (value === undefined) return choice.type === 'string' || choice.type === 'object';
            if (choice.type === 'object') return value && typeof value === 'object' && !Array.isArray(value);
            if (choice.type === 'array') return Array.isArray(value);
            return typeof value === choice.type;
        });
        current = matching || choices[0];
        if (current.$ref) return this.resolveChannelSchema(current, root, value);
    }
    return current || {};
};

GLaDOSConsole.prototype.isChannelSecret = function (schema, fieldName) {
    const raw = schema || {};
    if (raw.writeOnly === true || String(raw.format || '').toLowerCase() === 'password') return true;
    if (typeof raw.$ref === 'string' && raw.$ref.toLowerCase().includes('secret')) return true;
    const choices = raw.anyOf || raw.oneOf;
    if (Array.isArray(choices) && choices.some(choice => this.isChannelSecret(choice, fieldName))) return true;
    const name = String(fieldName || '').toLowerCase();
    return name.includes('password') || name.includes('secret') || name === 'token' || name.endsWith('token') || name === 'apikey';
};
