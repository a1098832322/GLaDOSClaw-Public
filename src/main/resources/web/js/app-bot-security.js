// GLaDOS Web Console - BOT channel security policy (FR-BOT-S07)
//
// 每个插件 BOT 通道单独一份远程安全策略，存储位置为
// channels.<channelId>.settings.security。本面板只读写该通道的策略，
// 不触碰全局审批模式——界面上也必须把这一点讲清楚。

/**
 * 读取后端错误文案。
 *
 * <p>readApiError 已从 app-channels.js 移到常驻的 app-foundation.js（2.5.x 第四轮），
 * 因此直接调用即可；同时保留软依赖守卫与本地回退，避免静态分析把
 * {@code this.readApiError} 误判为对按需加载模块的硬依赖。</p>
 */
GLaDOSConsole.prototype.botSecurityReadError = async function (response, fallback) {
    // 软依赖：先取引用再调用（readApiError 已常驻 app-foundation.js，但保留守卫更稳妥）。
    const sharedReadError = this.readApiError;
    if (typeof sharedReadError === 'function') {
        try { return await sharedReadError(response, fallback); } catch (_) { /* 回退到本地解析 */ }
    }
    try {
        const data = await response.json();
        return (data && (data.error || data.message)) || fallback;
    } catch (_) {
        return fallback;
    }
};

GLaDOSConsole.prototype.botSecurityDefaults = {
    mode: 'INHERIT',
    approvalFallback: 'DENY',
    fileAccess: 'WORKSPACE_ONLY',
    processPolicy: 'ALLOWLIST',
    networkPolicy: 'INHERIT',
    mediaOutbound: 'IMAGES_ONLY',
    maxExecutionSeconds: 300,
    maxPendingApprovals: 0,
    allowedTools: [],
    deniedTools: ['gateway', 'cron', 'sessions_spawn', 'sessions_send'],
    allowedExecutables: [],
    networkAllowlist: []
};

/** 进入环境配置页时加载：填充通道下拉并读取当前通道策略。 */
GLaDOSConsole.prototype.loadBotChannelSecurity = async function () {
    const select = document.getElementById('botSecurityChannel');
    if (!select) return;
    this.bindBotSecurityControls();
    if (select.options.length === 0) {
        try {
            const response = await this.authFetch('/api/channels', { cache: 'no-store' });
            if (!response.ok) throw new Error(await this.botSecurityReadError(response, '通道列表加载失败'));
            const channels = await response.json();
            const usable = (Array.isArray(channels) ? channels : []).filter(ch => ch && ch.name);
            if (!usable.length) {
                this.setBotSecurityHint('暂无可配置的 BOT 通道：请先安装并启用提供 channel 的 OpenClaw 插件。', true);
                select.disabled = true;
                return;
            }
            select.innerHTML = usable.map(ch => {
                const title = (ch.meta && (ch.meta.label || ch.meta.name)) || ch.name;
                const caps = ch.capabilities || {};
                const media = caps.image ? (caps.file ? '文本/图片/文件' : '文本/图片') : '仅文本';
                return `<option value="${this.escapeHtml(ch.name)}">${this.escapeHtml(title)}（${this.escapeHtml(media)}）</option>`;
            }).join('');
            this._botSecurityChannels = usable;
        } catch (error) {
            this.setBotSecurityHint(error.message || '通道列表加载失败', true);
            return;
        }
    }
    await this.loadSelectedBotChannelSecurity();
};

/** 读取当前选中通道的策略并回填表单。 */
GLaDOSConsole.prototype.loadSelectedBotChannelSecurity = async function () {
    const select = document.getElementById('botSecurityChannel');
    const channel = select && select.value;
    if (!channel) return;
    try {
        const response = await this.authFetch(
            `/api/channels/${encodeURIComponent(channel)}/security`, { cache: 'no-store' });
        if (!response.ok) throw new Error(await this.botSecurityReadError(response, '无法读取该通道的安全策略'));
        const data = await response.json();
        this._botSecurityGlobalMode = data.globalApprovalMode || 'AUTO';
        this.applyBotSecurityForm(data.security || this.botSecurityDefaults);
        this.renderBotSecurityChannelHint(data);
        this.setBotSecurityHint('');
    } catch (error) {
        this.setBotSecurityHint(error.message || '策略加载失败', true);
    }
};

GLaDOSConsole.prototype.applyBotSecurityForm = function (policy) {
    const value = (id, next) => { const el = document.getElementById(id); if (el) el.value = next; };
    value('botSecurityMode', policy.mode || 'INHERIT');
    value('botSecurityApprovalFallback', policy.approvalFallback || 'DENY');
    value('botSecurityFileAccess', policy.fileAccess || 'WORKSPACE_ONLY');
    value('botSecurityProcessPolicy', policy.processPolicy || 'ALLOWLIST');
    value('botSecurityNetworkPolicy', policy.networkPolicy || 'INHERIT');
    value('botSecurityMediaOutbound', policy.mediaOutbound || 'IMAGES_ONLY');
    value('botSecurityMaxExecutionSeconds', policy.maxExecutionSeconds || 300);
    value('botSecurityMaxPendingApprovals', policy.maxPendingApprovals || 0);
    value('botSecurityAllowedTools', (policy.allowedTools || []).join('\n'));
    value('botSecurityDeniedTools', (policy.deniedTools || []).join('\n'));
    value('botSecurityAllowedExecutables', (policy.allowedExecutables || []).join('\n'));
    value('botSecurityNetworkAllowlist', (policy.networkAllowlist || []).join('\n'));
    this.syncBotSecurityDependentFields();
};

/** 读取表单为策略对象（与后端 ChannelSecurityPolicy 字段一一对应）。 */
GLaDOSConsole.prototype.collectBotSecurityForm = function () {
    const text = (id) => (document.getElementById(id)?.value || '')
        .split('\n').map(item => item.trim()).filter(Boolean);
    const number = (id, fallback) => {
        const parsed = Number(document.getElementById(id)?.value);
        return Number.isFinite(parsed) ? parsed : fallback;
    };
    return {
        mode: document.getElementById('botSecurityMode')?.value || 'INHERIT',
        approvalFallback: document.getElementById('botSecurityApprovalFallback')?.value || 'DENY',
        fileAccess: document.getElementById('botSecurityFileAccess')?.value || 'WORKSPACE_ONLY',
        processPolicy: document.getElementById('botSecurityProcessPolicy')?.value || 'ALLOWLIST',
        networkPolicy: document.getElementById('botSecurityNetworkPolicy')?.value || 'INHERIT',
        mediaOutbound: document.getElementById('botSecurityMediaOutbound')?.value || 'IMAGES_ONLY',
        maxExecutionSeconds: number('botSecurityMaxExecutionSeconds', 300),
        maxPendingApprovals: number('botSecurityMaxPendingApprovals', 0),
        allowedTools: text('botSecurityAllowedTools'),
        deniedTools: text('botSecurityDeniedTools'),
        allowedExecutables: text('botSecurityAllowedExecutables'),
        networkAllowlist: text('botSecurityNetworkAllowlist')
    };
};

/**
 * 联动：回退为“立即拒绝”时待审批上限必须为 0（后端同样强制），
 * 继承全局时禁用远程专有字段，避免用户以为改了这里会影响全局。
 */
GLaDOSConsole.prototype.syncBotSecurityDependentFields = function () {
    const mode = document.getElementById('botSecurityMode')?.value || 'INHERIT';
    const fallback = document.getElementById('botSecurityApprovalFallback')?.value || 'DENY';
    const inheriting = mode === 'INHERIT';
    ['botSecurityFileAccess', 'botSecurityProcessPolicy', 'botSecurityNetworkPolicy',
        'botSecurityMediaOutbound', 'botSecurityApprovalFallback'].forEach(id => {
        const el = document.getElementById(id);
        if (el) el.disabled = inheriting;
    });
    const pending = document.getElementById('botSecurityMaxPendingApprovals');
    if (pending) {
        if (fallback === 'DENY') pending.value = 0;
        pending.disabled = inheriting || fallback === 'DENY';
    }
    this.updateBotSecuritySummary();
};

GLaDOSConsole.prototype.updateBotSecuritySummary = function () {
    const summary = document.getElementById('botChannelSecuritySummary');
    if (!summary) return;
    const mode = document.getElementById('botSecurityMode')?.value || 'INHERIT';
    if (mode === 'INHERIT') { summary.textContent = '继承全局'; return; }
    const fallback = document.getElementById('botSecurityApprovalFallback')?.value || 'DENY';
    const fallbackText = { DENY: '需确认即拒绝', INHERIT: '继承全局', REMOTE_APPROVAL: '远程审批' }[fallback] || fallback;
    const modeText = { REMOTE_SAFE: '远程安全', REMOTE_CUSTOM: '远程自定义',
        INHERIT_NO_UI_WAIT: '继承但不等待桌面' }[mode] || mode;
    summary.textContent = `${modeText} · ${fallbackText}`;
};

GLaDOSConsole.prototype.bindBotSecurityControls = function () {
    if (this._botSecurityBound) return;
    this._botSecurityBound = true;
    const select = document.getElementById('botSecurityChannel');
    if (select) select.addEventListener('change', () => this.loadSelectedBotChannelSecurity());
    ['botSecurityMode', 'botSecurityApprovalFallback'].forEach(id => {
        document.getElementById(id)?.addEventListener('change', () => this.syncBotSecurityDependentFields());
    });
    document.getElementById('botSecuritySaveBtn')?.addEventListener('click', () => this.saveBotChannelSecurity());
    document.getElementById('botSecurityTestBtn')?.addEventListener('click', () => this.testBotChannelSecurity());
};

/** 保存前先预览影响范围；高风险组合要求二次确认。 */
GLaDOSConsole.prototype.saveBotChannelSecurity = async function () {
    const channel = document.getElementById('botSecurityChannel')?.value;
    if (!channel) { this.setBotSecurityHint('请先选择通道', true); return; }
    const policy = this.collectBotSecurityForm();
    const confirmed = await this.confirmBotSecurityRisk(channel, policy);
    if (!confirmed) return;
    const button = document.getElementById('botSecuritySaveBtn');
    if (button) button.disabled = true;
    try {
        const response = await this.authFetch(
            `/api/channels/${encodeURIComponent(channel)}/security`, {
                method: 'PUT',
                headers: { 'Content-Type': 'application/json' },
                body: JSON.stringify({ security: policy })
            });
        if (response.status === 401 || response.status === 403) {
            this.setBotSecurityHint(await this.botSecurityReadError(response, '没有权限修改该通道的安全策略'), true);
            return;
        }
        if (response.status === 409) {
            this.setBotSecurityHint(await this.botSecurityReadError(response, '配置已变化，请刷新后重试'), true);
            return;
        }
        if (!response.ok) {
            this.setBotSecurityHint(await this.botSecurityReadError(response, '保存失败，配置保持原样'), true);
            return;
        }
        this.setBotSecurityHint('已保存。该策略只影响此通道，全局审批模式未改变。');
        this.showToast('BOT 通道安全策略已保存', 'success');
    } catch (error) {
        this.setBotSecurityHint('保存失败：' + (error.message || '网络异常') + '（配置保持原样）', true);
    } finally {
        if (button) button.disabled = false;
    }
};

/** dry-run 预览：不落盘、不改状态。 */
GLaDOSConsole.prototype.testBotChannelSecurity = async function () {
    const channel = document.getElementById('botSecurityChannel')?.value;
    if (!channel) { this.setBotSecurityHint('请先选择通道', true); return; }
    try {
        const response = await this.authFetch(
            `/api/channels/${encodeURIComponent(channel)}/security/test`, {
                method: 'POST',
                headers: { 'Content-Type': 'application/json' },
                body: JSON.stringify({ security: this.collectBotSecurityForm() })
            });
        if (!response.ok) {
            this.setBotSecurityHint(await this.botSecurityReadError(response, '预览失败'), true);
            return;
        }
        const data = await response.json();
        const impacts = data.impacts || {};
        const lines = [
            `只影响该通道：${impacts['只影响该通道'] ? '是' : '否'}`,
            `修改全局审批模式：${impacts['修改全局审批模式'] ? '是' : '否'}`,
            `等待桌面授权窗口：${data.waitsForDesktopApproval ? '是（可能挂起）' : '否'}`,
            `进程执行：${impacts['进程执行'] || '-'}｜网络：${impacts['网络访问'] || '-'}`,
            `文件范围：${impacts['文件范围'] || '-'}｜媒体外发：${impacts['媒体外发'] || '-'}`
        ];
        this.setBotSecurityHint('预览（未保存）：' + lines.join(' · '));
    } catch (error) {
        this.setBotSecurityHint('预览失败：' + (error.message || '网络异常'), true);
    }
};

/**
 * 高风险组合的二次确认：影响范围以人话列出，避免误改后才发现 BOT 会等待桌面弹窗。
 */
GLaDOSConsole.prototype.confirmBotSecurityRisk = async function (channel, policy) {
    const risky = policy.mode !== 'INHERIT' && policy.approvalFallback === 'INHERIT';
    const permissive = policy.fileAccess === 'HOST_ACCESSIBLE' || policy.mediaOutbound === 'IMAGES_AND_FILES';
    if (!risky && !permissive) return true;
    const lines = [`通道：${channel}`];
    if (risky) lines.push('审批回退为“继承全局”：命中审批的操作会等待桌面授权窗口，BOT 请求可能长时间挂起。');
    if (policy.fileAccess === 'HOST_ACCESSIBLE') lines.push('文件范围放开到工作空间外：范围受全局策略上限约束，敏感目录仍被拒绝。');
    if (policy.mediaOutbound === 'IMAGES_AND_FILES') lines.push('允许外发普通文件：敏感目录与可执行文件仍被拒绝，但会扩大可外发内容范围。');
    lines.push('该策略只影响此通道，不会修改全局审批模式。');
    if (typeof window.showConfirm === 'function') {
        return await window.showConfirm(lines.join('\n'), '确认修改该通道策略？', '确认保存', '取消');
    }
    return window.confirm('确认修改该通道策略？\n\n' + lines.join('\n'));
};

GLaDOSConsole.prototype.renderBotSecurityChannelHint = function (data) {
    const hint = document.getElementById('botSecurityChannelHint');
    if (!hint) return;
    const owner = data.ownerSummary || {};
    const owners = [owner.ownerId].concat(owner.ownerIds || []).filter(Boolean);
    const pairings = (data.pairings || []).filter(item => item.status === 'approved').length;
    const parts = [
        `全局审批模式：${data.globalApprovalMode || '未知'}（本页不修改它）`,
        owners.length ? `owner：${owners.length} 个` : 'owner：未配置',
        `已配对：${pairings} 个`,
        `待远程审批：${data.pendingRemoteApprovals || 0}`
    ];
    hint.textContent = parts.join(' · ');
};

GLaDOSConsole.prototype.setBotSecurityHint = function (message, isError) {
    const hint = document.getElementById('botSecurityHint');
    if (!hint) return;
    hint.textContent = message || '';
    hint.hidden = !message;
    hint.className = isError ? 'form-hint runtime-check-warning' : 'dreams-hint';
};
