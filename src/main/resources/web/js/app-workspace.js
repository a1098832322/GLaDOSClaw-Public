// GLaDOS Web Console - Workspace Module

GLaDOSConsole.prototype.loadWorkspaceFiles = async function () {
        try {
            // 获取 workspace 路径
            const configResponse = await this.authFetch('/api/config/agent');
            const config = await configResponse.json();
            // workspace 路径可能在配置中，这里暂时显示默认路径
            
            const response = await this.authFetch('/api/workspace/files');
            const files = await response.json();
            
            const list = document.getElementById('workspaceFiles');
            if (files.length === 0) {
                list.innerHTML = '<div class="empty-state">未找到文件</div>';
                return;
            }
            
            list.innerHTML = files.map(f => {
                const sizeText = f.size ? this.formatFileSize(f.size) : '-';
                const timeText = f.lastModified ? this.formatTimeAgo(f.lastModified) : '-';
                const fileName = this.escapeHtml(f.name || '');
                
                return `
                    <div class="file-card" data-file="${fileName}" ${this.actionAttributes('loadFile', [f.name || ''])}>
                        <div class="file-card-info">
                            <div class="file-card-name">${fileName}</div>
                            <div class="file-card-meta">${sizeText} · ${timeText}</div>
                        </div>
                        <div class="file-card-arrow">▶</div>
                    </div>
                `;
            }).join('');
        } catch (error) {
            GLaDOSLogger.error('Failed to load workspace files:', error);
        }

        // 绑定事件
        document.getElementById('saveFileBtn').onclick = () => this.saveCurrentFile();
        document.getElementById('refreshFilesBtn').onclick = () => this.loadWorkspaceFiles();
};

GLaDOSConsole.prototype.formatFileSize = function (bytes) {
        if (bytes < 1024) return bytes + ' B';
        if (bytes < 1024 * 1024) return (bytes / 1024).toFixed(1) + ' KB';
        return (bytes / (1024 * 1024)).toFixed(1) + ' MB';
};

GLaDOSConsole.prototype.formatTimeAgo = function (timestamp) {
        const now = Date.now();
        const diff = now - timestamp;
        const minutes = Math.floor(diff / 60000);
        const hours = Math.floor(diff / 3600000);
        const days = Math.floor(diff / 86400000);
        
        if (days > 0) return days + 'd ago';
        if (hours > 0) return hours + 'h ago';
        if (minutes > 0) return minutes + 'm ago';
        return 'just now';
};

GLaDOSConsole.prototype.loadFile = async function (name) {
        document.querySelectorAll('.file-card').forEach(item => {
            item.classList.toggle('active', item.dataset.file === name);
        });

        try {
            const response = await this.authFetch(`/api/workspace/files/${encodeURIComponent(name)}`);
            const data = await response.json();
            
            // 显示编辑器，隐藏占位符
            document.getElementById('editorPlaceholder').style.display = 'none';
            document.getElementById('editorContainer').style.display = 'flex';
            
            document.getElementById('editorFileName').textContent = name;
            document.getElementById('editorContent').value = data.content;
            this.currentEditingFile = name;
        } catch (error) {
            GLaDOSLogger.error('Failed to load file:', error);
        }
};

GLaDOSConsole.prototype.saveCurrentFile = async function () {
        if (!this.currentEditingFile) return;
        
        const content = document.getElementById('editorContent').value;
        try {
            await this.authFetch(`/api/workspace/files/${encodeURIComponent(this.currentEditingFile)}`, {
                method: 'PUT',
                headers: { 'Content-Type': 'application/json' },
                body: JSON.stringify({ content })
            });
            
            // 临时改变按钮文本
            const btn = document.getElementById('saveFileBtn');
            const originalText = btn.textContent;
            btn.textContent = '已保存！';
            setTimeout(() => {
                btn.textContent = originalText;
            }, 1500);
            
            // 刷新文件列表以更新修改时间
            this.loadWorkspaceFiles();
        } catch (error) {
            GLaDOSLogger.error('Failed to save file:', error);
            this.showToast('保存失败：' + error.message, 'error');
        }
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
