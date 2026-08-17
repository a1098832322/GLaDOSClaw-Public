// GLaDOS Web Console - Channels Module

GLaDOSConsole.prototype.loadChannels = async function () {
        try {
            const response = await this.authFetch('/api/channels');
            const channels = await response.json();
            
            const grid = document.getElementById('channelsGrid');
            grid.innerHTML = channels.map(ch => `
                <div class="card" data-channel="${ch.name}">
                    <div class="card-header">
                        <span class="badge ${ch.enabled ? 'badge-success' : 'badge-disabled'}">
                            ${ch.enabled ? '已启用' : '已禁用'}
                        </span>
                        <span class="card-title">${this.capitalize(ch.name)}</span>
                    </div>
                    <div class="card-body">
                        <p>Bot Prefix: Not set</p>
                        <p>Click card to edit</p>
                    </div>
                    <div class="card-footer">
                        <button class="btn btn-text" onclick="app.editChannel('${ch.name}')">⚙️ Settings</button>
                    </div>
                </div>
            `).join('');
        } catch (error) {
            console.error('Failed to load channels:', error);
        }
};

GLaDOSConsole.prototype.editChannel = async function (name) {
        try {
            const response = await this.authFetch(`/api/channels/${encodeURIComponent(name)}`);
            const channel = await response.json();

            this.showModal(`编辑 ${this.capitalize(name)}`, `
                <div class="form-group">
                    <label>启用状态</label>
                    <select class="form-control" id="modalEnabled">
                        <option value="true" ${channel.enabled ? 'selected' : ''}>是</option>
                        <option value="false" ${!channel.enabled ? 'selected' : ''}>否</option>
                    </select>
                </div>
                ${this.getChannelFields(name, channel)}
            `, async () => {
                const data = { enabled: document.getElementById('modalEnabled').value === 'true' };
                this.collectChannelData(name, data);
                
                await this.authFetch(`/api/channels/${encodeURIComponent(name)}`, {
                    method: 'POST',
                    headers: { 'Content-Type': 'application/json' },
                    body: JSON.stringify(data)
                });
                this.loadChannels();
            });
        } catch (error) {
            console.error('Failed to load channel:', error);
        }
};

GLaDOSConsole.prototype.getChannelFields = function (name, ch) {
        switch (name) {
            case 'telegram':
            case 'discord':
                return `<div class="form-group"><label>Token</label><input class="form-control" id="modalToken" value="${ch.token || ''}"></div>`;
            case 'feishu':
                return `
                    <div class="form-group"><label>App ID</label><input class="form-control" id="modalAppId" value="${ch.appId || ''}"></div>
                    <div class="form-group"><label>App Secret</label><input class="form-control" id="modalAppSecret" value="${ch.appSecret || ''}"></div>
                `;
            case 'dingtalk':
                const allowFromArray = ch.allowFrom || [];
                const allowFromStr = Array.isArray(allowFromArray) ? allowFromArray.join('\n') : (allowFromArray || '');
                return `
                    <div class="form-group"><label>Client ID</label><input class="form-control" id="modalClientId" value="${ch.clientId || ''}"></div>
                    <div class="form-group"><label>Client Secret</label><input class="form-control" id="modalClientSecret" value="${ch.clientSecret || ''}"></div>
                    <div class="form-group">
                        <label>允许来源（每行一个用户 ID）</label>
                        <textarea class="form-control" id="modalAllowFrom" rows="3" placeholder="例如：\nuser123\nadmin456">${this.escapeHtml(allowFromStr)}</textarea>
                    </div>
                `;
            case 'qq':
                return `
                    <div class="form-group"><label>App ID</label><input class="form-control" id="modalAppId" value="${ch.appId || ''}"></div>
                    <div class="form-group"><label>App Secret</label><input class="form-control" id="modalAppSecret" value="${ch.appSecret || ''}"></div>
                `;
            default:
                return '';
        }
};

GLaDOSConsole.prototype.collectChannelData = function (name, data) {
        switch (name) {
            case 'telegram':
            case 'discord':
                data.token = document.getElementById('modalToken').value;
                break;
            case 'feishu':
                data.appId = document.getElementById('modalAppId').value;
                data.appSecret = document.getElementById('modalAppSecret').value;
                break;
            case 'dingtalk':
                data.clientId = document.getElementById('modalClientId').value;
                data.clientSecret = document.getElementById('modalClientSecret').value;
                const allowFromText = document.getElementById('modalAllowFrom').value;
                if (allowFromText.trim()) {
                    data.allowFrom = allowFromText.split('\n').map(line => line.trim()).filter(line => line);
                } else {
                    data.allowFrom = [];
                }
                break;
            case 'qq':
                data.appId = document.getElementById('modalAppId').value;
                data.appSecret = document.getElementById('modalAppSecret').value;
                break;
        }
};

