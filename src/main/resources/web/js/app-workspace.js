// GLaDOS Web Console - Workspace Module

/**
 * 核心文件的用途说明（需求 §10.2）。
 *
 * 只声明已知文件的说明；未知文件不显示副标题，避免用猜测的文案冒充真实用途。
 */
const WORKSPACE_FILE_DESCRIPTIONS = {
    'AGENTS.md': '智能体行为指南',
    'SOUL.md': '人格与语气设定',
    'USER.md': '用户信息',
    'IDENTITY.md': '身份定义',
    'PROFILE.md': '画像与偏好',
    'DREAMS.md': '梦境日记与整理记录',
    'MEMORY.md': '长期记忆索引',
    'HEARTBEAT.md': 'AI 主动检查任务说明'
};

/** 由梦境整理自动维护的文件：打开时给出编辑说明（需求 §10.3）。 */
const AUTO_MAINTAINED_FILES = {
    'DREAMS.md': '这是梦境日记文件。系统会在梦境整理和对话日记生成时更新它。'
        + '手动修改会保留，但自动整理可能在后续版本中追加或更新内容。'
        + '标记区内（run-log / diary:日期 / manual-notes）的内容由系统维护。'
};

GLaDOSConsole.prototype.workspaceFileDescription = function (name) {
    return WORKSPACE_FILE_DESCRIPTIONS[name] || '';
};

GLaDOSConsole.prototype.loadWorkspaceFiles = async function () {
        const list = document.getElementById('workspaceFiles');
        this.renderListLoading(list);
        try {
            // 根目录读取失败不阻断文件列表，只是路径显示为未知，避免整页不可用。
            try {
                const configResponse = await this.guardedRequest('workspace:config', '/api/config/agent');
                if (!configResponse) return;
                if (configResponse.ok) {
                    const config = await configResponse.json();
                    // 后端 GET /api/config/agent 返回 workspace 字段；旧前端与
                    // 测试桩使用 workspacePath。两处都读，兼容真实网关与历史桩数据。
                    this.workspaceRootPath = String(config.workspace || config.workspacePath || '').trim();
                } else {
                    this.workspaceRootPath = '';
                }
            } catch (configError) {
                if (GLaDOSConsole.isCancellation(configError)) return;
                GLaDOSLogger.warn('Workspace root path unavailable:', configError.message);
                this.workspaceRootPath = '';
            }
            this.renderWorkspacePath();

            const response = await this.guardedRequest('workspace:list', '/api/workspace/files');
            if (!response) return;
            if (!response.ok) {
                this.handleListLoadFailure(list, this.getHttpState(response), { detail: await this.getResponseErrorMessage(response, '文件列表加载失败'), onRetry: () => this.loadWorkspaceFiles() });
                return;
            }
            const files = await response.json();
            if (files.length === 0) {
                this.markListDataLoaded(list);
                this.renderDataState(list, 'empty', { emptyTitle: '工作空间暂无文件', emptyDetail: '当前目录还没有可读取的文件。' });
                return;
            }

            list.innerHTML = files.map(f => {
                const sizeText = f.size ? this.formatFileSize(f.size) : '-';
                const timeText = f.lastModified ? this.formatTimeAgo(f.lastModified) : '-';
                const fileName = this.escapeHtml(f.name || '');
                const description = this.workspaceFileDescription(f.name);
                const descriptionHtml = description
                    ? `<div class="file-card-desc">${this.escapeHtml(description)}</div>`
                    : '';

                return `
                    <div class="file-card" data-file="${fileName}" ${this.actionAttributes('loadFile', [f.name || ''])}>
                        <div class="file-card-info">
                            <div class="file-card-name">${fileName}</div>
                            ${descriptionHtml}
                            <div class="file-card-meta">${sizeText} · ${timeText}</div>
                        </div>
                        <div class="file-card-arrow">▶</div>
                    </div>
                `;
            }).join('');
            this.markListDataLoaded(list);
            this.applyWorkspaceDeepLink(files);
        } catch (error) {
            if (GLaDOSConsole.isCancellation(error)) return;
            GLaDOSLogger.error('Failed to load workspace files:', error);
            this.handleListLoadFailure(list, 'error', { detail: error.message, onRetry: () => this.loadWorkspaceFiles() });
        }

        // 绑定事件（元素可能因页面重载而缺失，逐个判空避免抛错中断整页）
        const saveBtn = document.getElementById('saveFileBtn');
        if (saveBtn) saveBtn.onclick = () => this.saveCurrentFile();
        const refreshBtn = document.getElementById('refreshFilesBtn');
        if (refreshBtn) refreshBtn.onclick = () => this.loadWorkspaceFiles();
        const pathCopyBtn = document.getElementById('workspacePathCopyBtn');
        if (pathCopyBtn) this.bindCopyButtons(pathCopyBtn.parentElement);
        const editor = document.getElementById('editorContent');
        if (editor && editor.dataset.dirtyBound !== 'true') {
            editor.dataset.dirtyBound = 'true';
            editor.addEventListener('input', () => this.updateWorkspaceSaveState());
        }
};

/**
 * 渲染当前路径：根目录 + 当前打开文件。
 * 路径未知时明确写“未知”，不用 HTML 里的占位默认值冒充真实配置。
 */
GLaDOSConsole.prototype.renderWorkspacePath = function () {
        const root = this.workspaceRootPath || '';
        const pathElement = document.getElementById('workspacePath');
        if (pathElement) pathElement.textContent = root || '未知（未能读取工作空间配置）';
        const copyBtn = document.getElementById('workspacePathCopyBtn');
        if (copyBtn) {
            if (root) copyBtn.setAttribute('data-copy-value', root);
            else copyBtn.removeAttribute('data-copy-value');
        }
        const crumbFile = document.getElementById('workspaceBreadcrumbFile');
        if (crumbFile) crumbFile.textContent = this.currentEditingFile || '未选择文件';
};

/**
 * 深链：`#workspace?file=DREAMS.md` 自动选中并打开文件（需求 §14.4）。
 *
 * 只在文件名确实出现在当前列表里时选中；否则给出提示并保持"未选择文件"，
 * 不把一个打不开的文件名留在地址栏里反复重放。
 */
GLaDOSConsole.prototype.applyWorkspaceDeepLink = function (files) {
    const match = /[?&]file=([^&]+)/.exec(window.location.hash || '');
    if (!match) return;
    let requested = match[1];
    try {
        requested = decodeURIComponent(requested);
    } catch (error) {
        requested = match[1];
    }
    // hash 只消费一次：无论是否命中都清理，刷新时不再重放
    try {
        history.replaceState(null, '', '#workspace');
    } catch (error) {
        window.location.hash = '#workspace';
    }
    const names = (files || []).map(file => file.name);
    if (!names.includes(requested)) {
        this.showToast(`工作空间中找不到 ${requested}`, 'warning');
        return;
    }
    this.loadFile(requested);
};

/**
 * 渲染编辑器上方的文件说明（需求 §10.3）。
 *
 * 由系统自动维护的文件必须明确告知"手动修改会保留，但自动整理可能追加或更新"，
 * 否则用户会以为自己的修改会被后台悄悄覆盖，或者反过来以为改了就永久生效。
 */
GLaDOSConsole.prototype.renderWorkspaceFileNote = function (name) {
    const note = document.getElementById('workspaceFileNote');
    if (!note) return;
    const text = AUTO_MAINTAINED_FILES[name];
    note.hidden = !text;
    note.textContent = text || '';
};

GLaDOSConsole.prototype.formatFileSize = function (bytes) {        if (bytes < 1024) return bytes + ' B';
        if (bytes < 1024 * 1024) return (bytes / 1024).toFixed(1) + ' KB';
        return (bytes / (1024 * 1024)).toFixed(1) + ' MB';
};

GLaDOSConsole.prototype.formatTimeAgo = function (timestamp) {
        const now = Date.now();
        const diff = now - timestamp;
        const minutes = Math.floor(diff / 60000);
        const hours = Math.floor(diff / 3600000);
        const days = Math.floor(diff / 86400000);
        
        if (days > 0) return days + ' 天前';
        if (hours > 0) return hours + ' 小时前';
        if (minutes > 0) return minutes + ' 分钟前';
        return '刚刚';
};

GLaDOSConsole.prototype.loadFile = async function (name) {
        if (this._workspaceDirty && this.currentEditingFile && this.currentEditingFile !== name) {
            this.showConfirm({
                title: '有未保存修改',
                body: `<p><code>${this.escapeHtml(this.currentEditingFile)}</code> 还有未保存内容。切换文件会丢失这些修改。</p>`,
                confirmText: '放弃并切换',
                cancelText: '继续编辑',
                confirmClass: 'btn-danger',
                onConfirm: () => {
                    this.discardWorkspaceChanges();
                    this.loadFile(name);
                }
            });
            return;
        }

        // 读取序号：先点 A 再点 B 时，A 的晚到响应必须被丢弃，
        // 否则选中项、标题、内容与保存目标会退回到 A。
        const seq = (this._workspaceLoadSeq || 0) + 1;
        this._workspaceLoadSeq = seq;

        try {
            const response = await this.guardedRequest('workspace:file', `/api/workspace/files/${encodeURIComponent(name)}`);
            if (!response) return;
            if (seq !== this._workspaceLoadSeq) return;
            if (!response.ok) throw new Error(await this.getResponseErrorMessage(response, '文件读取失败'));
            const data = await response.json();
            if (seq !== this._workspaceLoadSeq) return;

            // 选中态与编辑内容在同一处更新，避免出现“高亮在 B、内容是 A”的中间态。
            document.querySelectorAll('.file-card').forEach(item => {
                item.classList.toggle('active', item.dataset.file === name);
            });

            // 显示编辑器，隐藏占位符
            document.getElementById('editorPlaceholder').style.display = 'none';
            document.getElementById('editorContainer').style.display = 'flex';

            document.getElementById('editorFileName').textContent = name;
            document.getElementById('editorContent').value = data.content;
            this.currentEditingFile = name;
            this.renderWorkspaceFileNote(name);
            this._workspaceOriginalContent = data.content;
            // UX-03：记住读取到的版本，保存时作为 baseVersion 发回，服务端据此检测冲突
            this._workspaceOriginalVersion = typeof data.version === 'string' ? data.version : null;
            this._workspaceDirty = false;
            this._workspaceSaveState = 'saved';
            this.renderWorkspacePath();
            this.updateWorkspaceSaveState();
        } catch (error) {
            if (GLaDOSConsole.isCancellation(error) || seq !== this._workspaceLoadSeq) return;
            GLaDOSLogger.error('Failed to load file:', error);
            this.showToast('文件读取失败：' + (error.message || '请稍后重试'), 'error');
        }
};

GLaDOSConsole.prototype.saveCurrentFile = async function () {
        if (!this.currentEditingFile) return;

        const targetFile = this.currentEditingFile;
        const content = document.getElementById('editorContent').value;
        this._workspaceSaveState = 'saving';
        this.updateWorkspaceSaveState();
        try {
            const payload = { content };
            // 只有拿到过版本号才做冲突检测；拿不到（旧服务端/二进制）时保持旧行为。
            if (this._workspaceOriginalVersion) payload.baseVersion = this._workspaceOriginalVersion;
            const response = await this.authFetch(`/api/workspace/files/${encodeURIComponent(targetFile)}`, {
                method: 'PUT',
                headers: { 'Content-Type': 'application/json' },
                body: JSON.stringify(payload)
            });
            if (response.status === 409) {
                await this.handleWorkspaceConflict(targetFile, content);
                return;
            }
            if (!response.ok) throw new Error(await this.getResponseErrorMessage(response, '文件保存失败'));
            const result = await response.json().catch(() => ({}));
            if (typeof result.version === 'string') this._workspaceOriginalVersion = result.version;
            this._workspaceOriginalContent = content;
            this._workspaceDirty = false;
            this._workspaceSaveState = 'saved';
            this.updateWorkspaceSaveState();

            // 刷新文件列表以更新修改时间
            this.loadWorkspaceFiles();
        } catch (error) {
            if (GLaDOSConsole.isCancellation(error)) return;
            GLaDOSLogger.error('Failed to save file:', error);
            this._workspaceSaveState = 'error';
            this._workspaceDirty = true;
            this.updateWorkspaceSaveState();
            this.showToast('保存失败：' + error.message, 'error');
        }
};

/**
 * 保存冲突（409）：服务端上的内容已被其他会话改过。
 *
 * 这里绝不把本地草稿标记为已保存，也不直接覆盖服务端——那正是要避免的静默覆盖。
 * 用户得到两个明确选择：采用服务器版本（丢弃本地）或保留本地强制保存（不带 baseVersion 重发）。
 */
GLaDOSConsole.prototype.handleWorkspaceConflict = async function (fileName, localContent) {
    this._workspaceSaveState = 'conflict';
    this._workspaceDirty = true;
    this.updateWorkspaceSaveState();

    // DREAMS.md 的冲突另有原因：后台梦境整理会更新同一个文件（需求 §10.4）。
    // 说清楚是"梦境整理写的"，用户才知道重新读取一次就能继续，而不是以为别的窗口在抢。
    const isDreamDiary = fileName === 'DREAMS.md';
    const body = isDreamDiary
        ? `DREAMS.md 已被梦境整理更新，本地内容尚未保存。`
            + '选择"采用服务器版本"会加载最新的日记内容并丢弃本地修改；'
            + '选择"保留本地并覆盖"会把本地内容写回服务端。'
        : `文件“${fileName}”已被其他会话修改，本地内容尚未保存。`
            + '选择“采用服务器版本”会丢弃本地修改；选择“保留本地并覆盖”会把本地内容写回服务端。';
    const adopt = await this.customConfirm(
        body,
        isDreamDiary ? 'DREAMS.md 已被梦境整理更新' : '文件已被其他会话修改',
        '采用服务器版本',
        '保留本地并覆盖'
    );

    if (adopt) {
        // 重新读取：服务端内容成为新的基准，草稿被放弃。
        this._workspaceDirty = false;
        this._workspaceSaveState = 'saved';
        await this.loadFile(fileName);
        return;
    }

    try {
        const response = await this.authFetch(`/api/workspace/files/${encodeURIComponent(fileName)}`, {
            method: 'PUT',
            headers: { 'Content-Type': 'application/json' },
            // 显式不带 baseVersion：这是一次有意的覆盖，用户已经知情。
            body: JSON.stringify({ content: localContent })
        });
        if (!response.ok) throw new Error(await this.getResponseErrorMessage(response, '文件保存失败'));
        const result = await response.json().catch(() => ({}));
        if (typeof result.version === 'string') this._workspaceOriginalVersion = result.version;
        this._workspaceOriginalContent = localContent;
        this._workspaceDirty = false;
        this._workspaceSaveState = 'saved';
        this.updateWorkspaceSaveState();
        this.showToast('已用本地内容覆盖服务器版本', 'success');
        this.loadWorkspaceFiles();
    } catch (error) {
        if (GLaDOSConsole.isCancellation(error)) return;
        this._workspaceSaveState = 'error';
        this._workspaceDirty = true;
        this.updateWorkspaceSaveState();
        this.showToast('覆盖保存失败：' + error.message, 'error');
    }
};

GLaDOSConsole.prototype.updateWorkspaceSaveState = function () {
    const editor = document.getElementById('editorContent');
    const status = document.getElementById('workspaceSaveStatus');
    const button = document.getElementById('saveFileBtn');
    if (!editor || !status || !button) return;
    if (this.currentEditingFile && this._workspaceSaveState !== 'saving') {
        this._workspaceDirty = editor.value !== (this._workspaceOriginalContent ?? '');
        // 保留“保存失败/冲突”提示，直到内容真的变化；一旦内容回到已保存值就清除，
        // 避免出现“显示保存失败但按钮不可点”的死角。
        if (!this._workspaceDirty) this._workspaceSaveState = 'saved';
        else if (this._workspaceSaveState !== 'error' && this._workspaceSaveState !== 'conflict') this._workspaceSaveState = 'dirty';
    }
    const state = this._workspaceSaveState || 'saved';
    const labels = { dirty: '有未保存修改', saving: '正在保存…', saved: '已保存', error: '保存失败，内容仍保留', conflict: '服务器版本已变化，本地内容未保存' };
    status.className = 'workspace-save-status';
    status.textContent = labels[state] || '未选择文件';
    if (state) status.classList.add(`is-${state}`);
    button.disabled = state === 'saving' || !this._workspaceDirty;
};

/**
 * 放弃修改：把编辑器恢复到最后成功读取/保存的内容，而不只是清掉脏标记。
 * 这样“放弃”之后界面与实际内容一致，离开保护也不会误报。
 */
GLaDOSConsole.prototype.discardWorkspaceChanges = function () {
    const editor = document.getElementById('editorContent');
    if (editor && this.currentEditingFile && typeof this._workspaceOriginalContent === 'string'
        && editor.value !== this._workspaceOriginalContent) {
        editor.value = this._workspaceOriginalContent;
    }
    this._workspaceDirty = false;
    if (this._workspaceSaveState !== 'saving') this._workspaceSaveState = 'saved';
    this.updateWorkspaceSaveState();
};

GLaDOSConsole.prototype.showUploadModal = function () {
        this.showModal('上传文件', `
            <div class="form-group">
                <label>文件名</label>
                <input class="form-control" id="uploadFileName" placeholder="例如：CUSTOM.md">
            </div>
            <div class="form-group">
                <label>内容</label>
                <textarea class="form-control" id="uploadFileContent" rows="10" placeholder="文件内容..."></textarea>
            </div>
        `, async () => {
            const name = document.getElementById('uploadFileName').value.trim();
            const content = document.getElementById('uploadFileContent').value;
            
            if (!name) {
                this.showToast('请输入文件名', 'warning');
                return;
            }
            
            try {
                await this.authFetch(`/api/workspace/files/${encodeURIComponent(name)}`, {
                    method: 'PUT',
                    headers: { 'Content-Type': 'application/json' },
                    body: JSON.stringify({ content })
                });
                this.loadWorkspaceFiles();
            } catch (error) {
                this.showToast('上传失败：' + error.message, 'error');
            }
        });
};

GLaDOSConsole.prototype.downloadCurrentFile = async function () {
        if (!this.currentEditingFile) {
            this.showToast('请先选择一个文件', 'warning');
            return;
        }
        
        const content = document.getElementById('editorContent').value;
        const blob = new Blob([content], { type: 'text/plain' });
        const url = URL.createObjectURL(blob);
        const a = document.createElement('a');
        a.href = url;
        a.download = this.currentEditingFile;
        a.click();
        URL.revokeObjectURL(url);
};
