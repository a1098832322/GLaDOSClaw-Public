// GLaDOS Web Console - dynamically discovered OpenClaw channels
GLaDOSConsole.prototype.loadChannels = async function () {
    const grid = document.getElementById('channelsGrid');
    try {
        const response = await this.authFetch('/api/channels');
        const channels = await response.json();
        if (!Array.isArray(channels) || channels.length === 0) {
            grid.innerHTML = '<div class="empty-state">暂无通道。请先在插件页面安装并启用提供 channel 的 OpenClaw 插件。</div>';
            return;
        }
        grid.innerHTML = channels.map(ch => {
            const name = ch.name || '';
            const title = (ch.meta && (ch.meta.label || ch.meta.name)) || name;
            return `<div class="card" data-channel="${this.escapeHtml(name)}">
                <div class="card-header"><span class="badge ${ch.enabled ? 'badge-success' : 'badge-disabled'}">${ch.enabled ? '已启用' : '已禁用'}</span>
                    <span class="card-title">${this.escapeHtml(title)}</span></div>
                <div class="card-body"><p>插件：${this.escapeHtml(ch.pluginId || 'unknown')}</p>
                    <p>运行状态：${ch.running ? '运行中' : '未运行'}</p></div>
                <div class="card-footer"><button class="btn btn-text" ${this.actionAttributes('editChannel', [name])}>配置通道</button></div>
            </div>`;
        }).join('');
    } catch (error) {
        grid.innerHTML = '<div class="empty-state">通道列表加载失败</div>';
        GLaDOSLogger.error('Failed to load channels:', error);
    }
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
