// GLaDOS Web Console - Online Update Module

/**
 * 加载在线更新页面数据，绑定事件。
 */
GLaDOSConsole.prototype.loadUpdatePage = async function () {
    // 加载版本状态
    await this.checkUpdateStatus();
    // 绑定事件
    this.bindUpdateEvents();
};

GLaDOSConsole.prototype.checkUpdateStatus = async function () {
    const badge = document.getElementById('updateStatusBadge');
    const latestVer = document.getElementById('latestVersion');
    const stateEl = document.getElementById('updateDataState');
    if (stateEl) {
        stateEl.hidden = false;
        this.renderDataState(stateEl, 'loading');
    }

    try {
        // ARC-02：状态读取按页面 key 串行化，重复进入/刷新时旧响应作废。
        const response = await this.guardedRequest('update:status', '/api/update/status');
        if (!response) return;
        const data = await response.json();
        if (!response.ok) {
            badge.textContent = '无法确认';
            badge.className = 'update-status-badge error';
            if (stateEl) this.renderDataState(stateEl, this.getHttpState(response), { detail: await this.getResponseErrorMessage(response, '更新状态加载失败'), onRetry: () => this.checkUpdateStatus() });
            return;
        }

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
        if (stateEl) stateEl.hidden = true;
    } catch (error) {
        badge.textContent = '检查失败';
        badge.className = 'update-status-badge error';
        latestVer.textContent = '-';
        if (stateEl) this.renderDataState(stateEl, 'error', { detail: error.message || '更新状态加载失败', onRetry: () => this.checkUpdateStatus() });
    }
};

GLaDOSConsole.prototype.bindUpdateEvents = function () {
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
                        const pkgTypeEl = document.getElementById('updatePackageType');
                        if (pkgTypeEl) {
                            pkgTypeEl.textContent = data.update.packageType === 'incr'
                                ? '增量包（仅 jar）' : '完整包（jar + lib 依赖）';
                        }
                    }
                } else if (data.error) {
                    badge.textContent = '检查失败';
                    badge.className = 'update-status-badge error';
                    document.getElementById('latestVersion').textContent = '-';
                    const securityHint = data.error.includes('必须使用 HTTPS')
                        && !data.error.includes('环境配置 > 安全配置')
                        ? ' 可在环境配置 > 安全配置中关闭“强制使用 HTTPS 更新源”。'
                        : '';
                    this.showToast('检查更新失败: ' + data.error + securityHint, 'warning');
                } else {
                    badge.textContent = '已是最新';
                    badge.className = 'update-status-badge up-to-date';
                    document.getElementById('latestVersion').textContent = data.currentVersion || '-';
                    this.showToast('当前已是最新版本', 'info');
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
            if (!await this.customConfirm('确定要安装更新吗？应用将自动重启。', '安装更新', '安装并重启', '取消')) return;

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
                GLaDOSLogger.debug('Apply update request completed (server may restart):', error.message);
            }
        };
    }
};

/**
 * 轮询下载进度。
 */
GLaDOSConsole.prototype.pollUpdateProgress = function () {
    this.stopUpdateProgress();

    this._updateProgressTimer = setInterval(async () => {
        try {
            // ARC-02：轮询走 guardedRequest；离开更新页时被取消，回调不再触碰已卸载的 DOM。
            const response = await this.guardedRequest('update:progress', '/api/update/status');
            if (!response) return;
            const data = await response.json();

            const pct = Math.round((data.downloadProgress || 0) * 100);
            document.getElementById('downloadProgressBar').style.width = pct + '%';
            document.getElementById('downloadPercent').textContent = pct + '%';
            document.getElementById('downloadSize').textContent =
                this.formatFileSize(data.downloadedBytes || 0) + ' / ' +
                this.formatFileSize(data.totalBytes || 0);

            if (!data.downloading && data.downloaded) {
                this.stopUpdateProgress();
                document.getElementById('downloadPercent').textContent = '100%';
                document.getElementById('downloadProgressBar').style.width = '100%';
                document.getElementById('downloadUpdateBtn').style.display = 'none';
                document.getElementById('applyUpdateBtn').style.display = '';
                this.showToast('下载完成，可以安装更新了', 'success');
            }

            if (data.error && !data.downloading) {
                this.stopUpdateProgress();
                this.showToast('下载失败: ' + data.error, 'error');
                document.getElementById('downloadUpdateBtn').disabled = false;
                document.getElementById('downloadUpdateBtn').textContent = '⬇️ 下载更新';
            }
        } catch (error) {
            // 轮询可能因各种原因失败，静默处理
        }
    }, 1000);
};

/**
 * 停掉更新进度轮询（V-07）。离开更新页时调用：
 * 此前该定时器只在“下载完成/失败”时自停，用户中途离页会让它一直每秒请求下去。
 */
GLaDOSConsole.prototype.stopUpdateProgress = function () {
    if (this._updateProgressTimer) {
        clearInterval(this._updateProgressTimer);
        this._updateProgressTimer = null;
    }
};
