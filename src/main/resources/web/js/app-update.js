// GLaDOS Web Console - Online Update Module

/**
 * 加载在线更新页面数据，绑定事件。
 */
GLaDOSConsole.prototype.loadUpdatePage = async function () {
    // 加载更新 URL 配置
    await this.loadUpdateConfig();
    // 加载版本状态
    await this.checkUpdateStatus();
    // 绑定事件
    this.bindUpdateEvents();
};

GLaDOSConsole.prototype.loadUpdateConfig = async function () {
    try {
        const response = await this.authFetch('/api/update/config');
        const data = await response.json();
        document.getElementById('updateUrlInput').value = data.updateUrl || '';
        document.getElementById('autoCheckToggle').checked = data.autoCheckEnabled !== false;
    } catch (error) {
        console.error('Failed to load update config:', error);
    }
};

GLaDOSConsole.prototype.checkUpdateStatus = async function () {
    const badge = document.getElementById('updateStatusBadge');
    const latestVer = document.getElementById('latestVersion');

    try {
        const response = await this.authFetch('/api/update/status');
        const data = await response.json();

        document.getElementById('currentVersion').textContent = data.currentVersion || '-';

        if (data.updateAvailable) {
            badge.textContent = '有新版本';
            badge.className = 'update-status-badge available';
            latestVer.textContent = data.updateVersion || '-';
            document.getElementById('downloadUpdateBtn').style.display = '';

            if (data.downloaded) {
                document.getElementById('applyUpdateBtn').style.display = '';
            }
        } else {
            badge.textContent = '已是最新';
            badge.className = 'update-status-badge up-to-date';
            latestVer.textContent = data.currentVersion || '-';
        }

        if (data.downloading) {
            document.getElementById('downloadSection').style.display = '';
            this.pollUpdateProgress();
        }
    } catch (error) {
        badge.textContent = '检查失败';
        badge.className = 'update-status-badge error';
        latestVer.textContent = '-';
    }
};

GLaDOSConsole.prototype.bindUpdateEvents = function () {
    var self = this;

    // 自动检查开关：勾选/取消时自动保存
    const autoCheckToggle = document.getElementById('autoCheckToggle');
    if (autoCheckToggle) {
        autoCheckToggle.addEventListener('change', async function () {
            const url = document.getElementById('updateUrlInput').value.trim();
            const enabled = this.checked;
            try {
                const response = await self.authFetch('/api/update/config', {
                    method: 'POST',
                    headers: { 'Content-Type': 'application/json' },
                    body: JSON.stringify({ updateUrl: url, autoCheckEnabled: enabled })
                });
                if (response.ok) {
                    self.showToast(enabled ? '已开启自动检查更新' : '已关闭自动检查更新', 'success');
                } else {
                    this.checked = !enabled; // 回滚
                    const r = await response.json();
                    self.showToast('保存失败: ' + (r.error || '未知错误'), 'error');
                }
            } catch (error) {
                this.checked = !enabled;
                self.showToast('保存失败', 'error');
            }
        });
    }

    // 保存更新 URL
    const saveBtn = document.getElementById('saveUpdateUrlBtn');
    if (saveBtn) {
        saveBtn.onclick = async () => {
            const url = document.getElementById('updateUrlInput').value.trim();
            const autoCheck = document.getElementById('autoCheckToggle').checked;

            try {
                const response = await self.authFetch('/api/update/config', {
                    method: 'POST',
                    headers: { 'Content-Type': 'application/json' },
                    body: JSON.stringify({ updateUrl: url, autoCheckEnabled: autoCheck })
                });
                if (response.ok) {
                    self.showToast('更新设置已保存', 'success');
                } else {
                    const r = await response.json();
                    self.showToast('保存失败: ' + (r.error || '未知错误'), 'error');
                }
            } catch (error) {
                self.showToast('保存失败', 'error');
            }
        };
    }

    // 检查更新
    const checkBtn = document.getElementById('checkUpdateBtn');
    if (checkBtn) {
        checkBtn.onclick = async () => {
            const badge = document.getElementById('updateStatusBadge');
            badge.textContent = '检查中...';
            badge.className = 'update-status-badge checking';
            checkBtn.disabled = true;

            try {
                const response = await this.authFetch('/api/update/check');
                const data = await response.json();

                document.getElementById('currentVersion').textContent = data.currentVersion || '-';
                document.getElementById('changelogSection').style.display = 'none';
                document.getElementById('downloadUpdateBtn').style.display = 'none';
                document.getElementById('applyUpdateBtn').style.display = 'none';

                if (data.hasUpdate && data.update) {
                    badge.textContent = '有新版本';
                    badge.className = 'update-status-badge available';
                    document.getElementById('latestVersion').textContent = data.update.version;
                    document.getElementById('downloadUpdateBtn').style.display = '';

                    // 显示更新日志
                    if (data.update.changelog) {
                        document.getElementById('changelogSection').style.display = '';
                        document.getElementById('changelogContent').textContent = data.update.changelog;
                        document.getElementById('releaseDate').textContent = data.update.releaseDate || '-';
                        const size = data.update.fileSize;
                        document.getElementById('updateFileSize').textContent = size
                            ? this.formatFileSize(size) : '-';
                    }
                } else {
                    badge.textContent = '已是最新';
                    badge.className = 'update-status-badge up-to-date';
                    document.getElementById('latestVersion').textContent = data.currentVersion || '-';
                    if (data.error) {
                        this.showToast('检查更新失败: ' + data.error, 'warning');
                    } else {
                        this.showToast('当前已是最新版本', 'info');
                    }
                }
            } catch (error) {
                badge.textContent = '检查失败';
                badge.className = 'update-status-badge error';
                this.showToast('检查更新失败: ' + error.message, 'error');
            } finally {
                checkBtn.disabled = false;
            }
        };
    }

    // 下载更新
    const downloadBtn = document.getElementById('downloadUpdateBtn');
    if (downloadBtn) {
        downloadBtn.onclick = async () => {
            downloadBtn.disabled = true;
            downloadBtn.textContent = '⏳ 下载中...';
            document.getElementById('downloadSection').style.display = '';

            try {
                const response = await this.authFetch('/api/update/download', { method: 'POST' });
                const data = await response.json();
                if (response.ok) {
                    this.showToast('开始下载更新...', 'info');
                    this.pollUpdateProgress();
                } else {
                    this.showToast('下载失败: ' + (data.error || '未知错误'), 'error');
                    downloadBtn.disabled = false;
                    downloadBtn.textContent = '⬇️ 下载更新';
                }
            } catch (error) {
                this.showToast('下载失败: ' + error.message, 'error');
                downloadBtn.disabled = false;
                downloadBtn.textContent = '⬇️ 下载更新';
            }
        };
    }

    // 应用更新
    const applyBtn = document.getElementById('applyUpdateBtn');
    if (applyBtn) {
        applyBtn.onclick = async () => {
            if (!confirm('确定要安装更新吗？应用将自动重启。')) return;

            applyBtn.disabled = true;
            applyBtn.textContent = '⏳ 安装中...';
            document.getElementById('applySection').style.display = '';

            try {
                const response = await this.authFetch('/api/update/apply', { method: 'POST' });
                const data = await response.json();
                if (response.ok) {
                    this.showToast('更新正在应用，应用即将重启...', 'success');
                } else {
                    this.showToast('安装失败: ' + (data.error || '未知错误'), 'error');
                    applyBtn.disabled = false;
                    applyBtn.textContent = '🚀 安装更新并重启';
                    document.getElementById('applySection').style.display = 'none';
                }
            } catch (error) {
                // 请求可能因服务器重启而失败，这是预期行为
                console.log('Apply update request completed (server may restart):', error.message);
            }
        };
    }
};

/**
 * 轮询下载进度。
 */
GLaDOSConsole.prototype.pollUpdateProgress = function () {
    if (this._updateProgressTimer) clearInterval(this._updateProgressTimer);

    this._updateProgressTimer = setInterval(async () => {
        try {
            const response = await this.authFetch('/api/update/status');
            const data = await response.json();

            const pct = Math.round((data.downloadProgress || 0) * 100);
            document.getElementById('downloadProgressBar').style.width = pct + '%';
            document.getElementById('downloadPercent').textContent = pct + '%';
            document.getElementById('downloadSize').textContent =
                this.formatFileSize(data.downloadedBytes || 0) + ' / ' +
                this.formatFileSize(data.totalBytes || 0);

            if (!data.downloading && data.downloaded) {
                clearInterval(this._updateProgressTimer);
                document.getElementById('downloadPercent').textContent = '100%';
                document.getElementById('downloadProgressBar').style.width = '100%';
                document.getElementById('downloadUpdateBtn').style.display = 'none';
                document.getElementById('applyUpdateBtn').style.display = '';
                this.showToast('下载完成，可以安装更新了', 'success');
            }

            if (data.error && !data.downloading) {
                clearInterval(this._updateProgressTimer);
                this.showToast('下载失败: ' + data.error, 'error');
                document.getElementById('downloadUpdateBtn').disabled = false;
                document.getElementById('downloadUpdateBtn').textContent = '⬇️ 下载更新';
            }
        } catch (error) {
            // 轮询可能因各种原因失败，静默处理
        }
    }, 1000);
};
