// GLaDOS Web Console - 配置加密分享（设计 §6.4 / §7.5）
//
// 关键约束：
//   * 明文 API Key 从不进入 JS：导出在本地后端完成加密，前端只拿密文与一次性口令；
//   * 分享弹层是独立 overlay，不复用 #modal —— 项目里 #modal 是单例，
//     从弹层内再打开 customConfirm 会把当前表单抹掉；
//   * 口令与分享文本只保存在闭包内存里，关闭弹层即清空，绝不写 localStorage/sessionStorage。

(function () {
    'use strict';

    const KB_KEY = 'kb';

    // ==================== 入口绑定 ====================

    /** 模型页/provider 卡片每次渲染都会重挂事件，绑定必须是幂等的。 */
    GLaDOSConsole.prototype.bindShareConfigControls = function () {
        const shareBtn = document.getElementById('shareConfigBtn');
        if (shareBtn) shareBtn.onclick = () => this.showShareExportModal({ providers: [] });
        const importBtn = document.getElementById('shareImportBtn');
        if (importBtn) importBtn.onclick = () => this.showShareImportModal();
        const kbBtn = document.getElementById('kbShareConfigBtn');
        if (kbBtn) kbBtn.onclick = () => this.showShareExportModal({ knowledgeBase: [KB_KEY] });
    };

    GLaDOSConsole.prototype.shareProvider = function (providerName) {
        this.closeProviderMoreMenus();
        this.showShareExportModal({ providers: [providerName] });
    };

    // ==================== 通用 overlay ====================

    /**
     * 创建/复用一个独立 overlay。
     *
     * @param {string} title 标题
     * @param {string} bodyHtml 正文
     * @param {string} footerHtml 底部按钮
     * @returns {{overlay: HTMLElement, body: HTMLElement, footer: HTMLElement}}
     */
    GLaDOSConsole.prototype._shareOverlay = function (title, bodyHtml, footerHtml) {
        this._closeShareOverlay();
        const overlay = document.createElement('div');
        overlay.className = 'share-overlay active';
        overlay.id = 'shareOverlay';
        overlay.innerHTML = `
            <div class="share-dialog" role="dialog" aria-modal="true" aria-labelledby="shareDialogTitle">
                <div class="share-dialog-header">
                    <h3 id="shareDialogTitle">${this.escapeHtml(title)}</h3>
                    <button type="button" class="share-dialog-close" id="shareDialogClose" aria-label="关闭">×</button>
                </div>
                <div class="share-dialog-body" id="shareDialogBody">${bodyHtml}</div>
                <div class="share-dialog-footer" id="shareDialogFooter">${footerHtml}</div>
            </div>`;
        document.body.appendChild(overlay);

        const onKeydown = (event) => {
            if (event.key !== 'Escape') return;
            event.stopPropagation();
            this._closeShareOverlay();
        };
        document.addEventListener('keydown', onKeydown, true);
        overlay.addEventListener('click', (event) => {
            if (event.target === overlay) this._closeShareOverlay();
        });
        overlay.querySelector('#shareDialogClose').onclick = () => this._closeShareOverlay();

        const state = {
            overlay,
            body: overlay.querySelector('#shareDialogBody'),
            footer: overlay.querySelector('#shareDialogFooter'),
            onKeydown
        };
        this._shareOverlayState = state;
        return state;
    };

    /** 关闭并彻底丢弃内存中的口令与分享文本。 */
    GLaDOSConsole.prototype._closeShareOverlay = function () {
        const state = this._shareOverlayState;
        if (state) {
            document.removeEventListener('keydown', state.onKeydown, true);
            state.overlay.remove();
        }
        this._shareOverlayState = null;
        this._shareSecret = null;
        this._shareText = null;
        this._shareSelection = null;
    };

    GLaDOSConsole.prototype._shareError = function (message) {
        const el = document.getElementById('shareDialogError');
        if (!el) return;
        el.textContent = message || '';
        el.hidden = !message;
    };

    GLaDOSConsole.prototype._showShareFooter = function (html) {
        const state = this._shareOverlayState;
        if (state) state.footer.innerHTML = html;
    };

    /** 后端错误码 → 附录 A 文案；SHARE_PASSWORD_WRONG 等直接显示后端消息。 */
    GLaDOSConsole.prototype._readShareError = async function (response) {
        try {
            const data = await response.json();
            if (data && data.error) return data.error;
        } catch (_) {
            // 非 JSON 响应按通用失败处理
        }
        return '请求失败（HTTP ' + response.status + '）';
    };

    // ==================== 导出 ====================

    /**
     * @param {{providers?: string[], knowledgeBase?: string[]}} preset 预选分享项
     */
    GLaDOSConsole.prototype.showShareExportModal = async function (preset) {
        const providers = Array.isArray(this.providers) ? this.providers : [];
        const presetProviders = new Set((preset && preset.providers) || []);
        const presetKb = new Set((preset && preset.knowledgeBase) || []);
        const selection = { providers: presetProviders, knowledgeBase: presetKb };

        if (!providers.length && !presetKb.size) {
            this.showToast('还没有可分享的提供商或知识库配置', 'error');
            return;
        }

        const providerRows = providers.map(p => {
            const models = (this.models || []).filter(m => m.provider === p.name).length;
            const checked = selection.providers.has(p.name) ? 'checked' : '';
            return `
                <label class="share-checkbox-row">
                    <input type="checkbox" name="shareProvider" value="${this.escapeHtml(p.name)}" ${checked}>
                    <span>${this.escapeHtml((p.displayName && p.displayName.trim()) || this.capitalize(p.name))}</span>
                    <span class="share-checkbox-meta">${models} 个模型${p.apiKey ? ' · 含密钥' : ''}</span>
                </label>`;
        }).join('');

        // 知识库模块把两份配置分别放在 _kbStoreConfig / _kbEmbeddingConfig，
        // 且只有页面加载过（按需模块）才有值；未加载时按"未配置"展示。
        const kbStoreConfigured = !!(this._kbStoreConfig && this._kbStoreConfig.configured);
        const kbEmbeddingConfigured = !!(this._kbEmbeddingConfig && this._kbEmbeddingConfig.configured);
        const kbRows = `
            <label class="share-checkbox-row">
                <input type="checkbox" name="shareKb" value="store"
                    ${selection.knowledgeBase.has('store') || selection.knowledgeBase.has(KB_KEY) ? 'checked' : ''}>
                <span>向量库连接</span>
                <span class="share-checkbox-meta">${kbStoreConfigured ? '已配置' : '未配置'}</span>
            </label>
            <label class="share-checkbox-row">
                <input type="checkbox" name="shareKb" value="embedding"
                    ${selection.knowledgeBase.has('embedding') || selection.knowledgeBase.has(KB_KEY) ? 'checked' : ''}>
                <span>向量化模型</span>
                <span class="share-checkbox-meta">${kbEmbeddingConfigured ? '已配置' : '未配置'}</span>
            </label>`;

        const state = this._shareOverlay('分享配置', `
            <div class="share-section">
                <p class="share-section-title">提供商（含其下全部模型）</p>
                <div class="share-checkbox-list">
                    ${providerRows || '<span class="share-checkbox-meta">没有可分享的提供商</span>'}
                </div>
            </div>
            <div class="share-section">
                <p class="share-section-title">知识库连接</p>
                <div class="share-checkbox-list">${kbRows}</div>
            </div>
            <div class="share-section">
                <label class="share-checkbox-row">
                    <input type="checkbox" id="shareIncludesSecrets" checked>
                    <span>包含 API Key（关闭后接收方需自行填写凭据）</span>
                </label>
                <div class="form-group">
                    <label for="shareLabel">标签（可选）</label>
                    <input class="form-control" id="shareLabel" maxlength="200"
                           placeholder="例如：给同事的 OpenAI + Qdrant">
                </div>
                <div class="form-group">
                    <label for="shareCustomPassword">自定义口令（可选）</label>
                    <input class="form-control" id="shareCustomPassword" type="password"
                           autocomplete="new-password" placeholder="留空自动生成；自定义至少 16 位">
                </div>
                <span class="share-danger-note">
                    分享内容包含完整 API Key，解密后可被任何拿到口令的人使用，且无法远程吊销。
                    请把口令和文件分开传递，不要贴在同一个聊天窗口。
                </span>
                <p class="share-error" id="shareDialogError" hidden></p>
            </div>`,
            `<button type="button" class="btn btn-secondary" id="shareExportCancel">取消</button>
             <button type="button" class="btn btn-primary" id="shareExportGo">生成分享文件</button>`);

        state.footer.querySelector('#shareExportCancel').onclick = () => this._closeShareOverlay();
        state.footer.querySelector('#shareExportGo').onclick = () => this._submitShareExport();
    };

    GLaDOSConsole.prototype._submitShareExport = async function () {
        const selectedProviders = Array.from(document.querySelectorAll('input[name="shareProvider"]:checked'))
            .map(el => el.value);
        // 知识库的 "store"/"embedding" 是两个独立 section
        const selectedKb = Array.from(document.querySelectorAll('input[name="shareKb"]:checked'))
            .map(el => el.value);
        const includesSecrets = document.getElementById('shareIncludesSecrets').checked;
        const label = document.getElementById('shareLabel').value.trim();
        const password = document.getElementById('shareCustomPassword').value;

        if (!selectedProviders.length && !selectedKb.length) {
            this._shareError('请至少勾选一项要分享的内容');
            return;
        }
        if (password && password.length < 16) {
            this._shareError('自定义口令至少需要 16 个字符');
            return;
        }

        const goBtn = document.getElementById('shareExportGo');
        if (goBtn) { goBtn.disabled = true; goBtn.textContent = '正在加密…'; }
        this._shareError('');
        try {
            const response = await this.authFetch('/api/config/share/export', {
                method: 'POST',
                headers: { 'Content-Type': 'application/json' },
                body: JSON.stringify({
                    confirm: true,
                    selection: {
                        providers: selectedProviders,
                        models: [],
                        knowledgeBase: selectedKb
                    },
                    includesSecrets,
                    label: label || null,
                    password: password || null
                })
            });
            if (!response.ok) {
                this._shareError(await this._readShareError(response));
                this._restoreShareExportButton();
                return;
            }
            const result = await response.json();
            this._renderShareResult(result, selectedProviders, selectedKb);
        } catch (error) {
            GLaDOSLogger.error('Share export failed', error);
            this._shareError('导出失败：' + (error && error.message ? error.message : '未知错误'));
            this._restoreShareExportButton();
        }
    };

    GLaDOSConsole.prototype._restoreShareExportButton = function () {
        const goBtn = document.getElementById('shareExportGo');
        if (goBtn) { goBtn.disabled = false; goBtn.textContent = '生成分享文件'; }
    };

    GLaDOSConsole.prototype._renderShareResult = function (result, providers, kb) {
        // 结果页是新的 overlay（_shareOverlay 会先 _closeShareOverlay 清空内存），
        const warnings = (result.warnings || [])
            .map(w => `<li>${this.escapeHtml(w)}</li>`).join('');
        const passwordBlock = result.passwordGenerated
            ? `<div class="share-password-box">
                   <span class="share-password-value" id="sharePasswordValue">${this.escapeHtml(result.password)}</span>
                   <button type="button" class="btn btn-secondary btn-sm" id="shareCopyPassword">复制口令</button>
               </div>
               <p class="form-hint">口令只显示这一次。请通过与应用内不同的渠道发送。</p>`
            : `<p class="form-hint">已使用你设置的当前口令；可用于离线解密。</p>`;

        this._shareOverlay('分享配置', `
            <div class="share-file-line">
                <span>文件名：</span>
                <span class="share-file-name">${this.escapeHtml(result.filename || '')}</span>
            </div>
            ${passwordBlock}
            <div class="share-section">
                <p class="share-section-title">分享内容</p>
                <ul class="share-warning-list">
                    <li>提供商：${this.escapeHtml(providers.join(', ') || '无')}</li>
                    <li>知识库：${this.escapeHtml(kb.join(', ') || '无')}</li>
                    <li>包含密钥：${result.includesSecrets ? '是' : '否'}</li>
                </ul>
            </div>
            ${warnings ? `<ul class="share-warning-list">${warnings}</ul>` : ''}
            <span class="share-danger-note">
                下载后即可离线分享。接收方可用应用内「导入配置」、CLI 或 share-decrypt.html 解密；
                已分享的 Key 无法远程吊销，建议为分享单独签发 Key。
            </span>
            <p class="share-error" id="shareDialogError" hidden></p>`,
            `<button type="button" class="btn btn-secondary" id="shareCopyText">复制分享文本</button>
             <button type="button" class="btn btn-primary" id="shareDownload">下载 .gladoss</button>`);

        // 必须放在 _shareOverlay 之后：它内部先调用 _closeShareOverlay 清空内存状态，
        // 提前赋值会让下载/复制按钮拿到 null。
        this._shareText = result.text || '';
        this._shareSecret = result.password || '';

        const copyPassword = document.getElementById('shareCopyPassword');
        if (copyPassword) {
            copyPassword.onclick = () => this._copyShareValue('sharePasswordValue', '口令已复制');
        }
        const download = document.getElementById('shareDownload');
        download.onclick = () => this._downloadShareFile(result.filename);
        document.getElementById('shareCopyText').onclick = () => this._copyShareText();
    };

    /** 统一走剪贴板并给出降级提示（file:// 或老浏览器可能没有 clipboard API）。 */
    GLaDOSConsole.prototype._copyShareValue = async function (elementId, successMessage) {
        const el = document.getElementById(elementId);
        const value = el ? el.textContent : '';
        if (!value) return;
        try {
            await navigator.clipboard.writeText(value);
            this.showToast(successMessage, 'success');
        } catch (error) {
            this.showToast('复制失败，请手动选中后复制', 'error');
        }
    };

    GLaDOSConsole.prototype._copyShareText = async function () {
        if (!this._shareText) return;
        try {
            await navigator.clipboard.writeText(this._shareText);
            this.showToast('分享文本已复制（注意剪贴板管理器可能留存）', 'success');
        } catch (error) {
            this.showToast('复制失败，请改用下载', 'error');
        }
    };

    /** 下载走 fetch + Blob：口令不在 URL 里，也不依赖额外的服务端响应分支。 */
    GLaDOSConsole.prototype._downloadShareFile = function (filename) {
        if (!this._shareText) return;
        const safeName = (filename || 'glados-share.gladoss').replace(/[^a-zA-Z0-9._-]/g, '_');
        const blob = new Blob([this._shareText], { type: 'application/json;charset=utf-8' });
        const url = URL.createObjectURL(blob);
        const link = document.createElement('a');
        link.href = url;
        link.download = safeName;
        document.body.appendChild(link);
        link.click();
        link.remove();
        // 释放 blob，避免分享文本长期留在浏览器内存里
        setTimeout(() => URL.revokeObjectURL(url), 1000);
    };

    // ==================== 导入 ====================

    GLaDOSConsole.prototype.showShareImportModal = function () {
        const state = this._shareOverlay('导入配置', `
            <div class="share-section">
                <div class="form-group">
                    <label for="shareImportFile">选择 .gladoss 文件</label>
                    <input type="file" class="form-control" id="shareImportFile"
                           accept=".gladoss,.json,application/json,text/plain">
                </div>
                <div class="form-group">
                    <label for="shareImportText">或粘贴分享文本</label>
                    <textarea class="form-control" id="shareImportText" rows="4"
                              placeholder="粘贴完整的 GLADOS-SHARE 文本"></textarea>
                </div>
                <div class="form-group">
                    <label for="shareImportPassword">口令</label>
                    <input class="form-control" id="shareImportPassword" type="password"
                           autocomplete="current-password" placeholder="分享方提供的口令">
                </div>
                <p class="form-hint">预览不会修改任何配置；导入失败时本机配置保持不变。</p>
                <p class="share-error" id="shareDialogError" hidden></p>
            </div>`,
            `<button type="button" class="btn btn-secondary" id="shareImportCancel">取消</button>
             <button type="button" class="btn btn-primary" id="shareImportPreview">解密并预览</button>`);

        state.footer.querySelector('#shareImportCancel').onclick = () => this._closeShareOverlay();
        state.footer.querySelector('#shareImportPreview').onclick = () => this._submitShareInspect();

        document.getElementById('shareImportFile').onchange = async (event) => {
            const file = event.target.files && event.target.files[0];
            if (!file) return;
            try {
                document.getElementById('shareImportText').value = await file.text();
            } catch (error) {
                this._shareError('无法读取文件：' + (error && error.message ? error.message : '未知错误'));
            }
        };
    };

    GLaDOSConsole.prototype._readShareRequestInput = function () {
        const text = (document.getElementById('shareImportText').value || '').trim();
        const password = document.getElementById('shareImportPassword').value || '';
        if (!text) {
            this._shareError('请选择文件或粘贴分享文本');
            return null;
        }
        return { shareText: text, password };
    };

    GLaDOSConsole.prototype._submitShareInspect = async function () {
        const input = this._readShareRequestInput();
        if (!input) return;
        const button = document.getElementById('shareImportPreview');
        if (button) { button.disabled = true; button.textContent = '正在解密…'; }
        this._shareError('');
        try {
            const response = await this.authFetch('/api/config/share/inspect', {
                method: 'POST',
                headers: { 'Content-Type': 'application/json' },
                body: JSON.stringify(input)
            });
            if (!response.ok) {
                this._shareError(await this._readShareError(response));
                if (button) { button.disabled = false; button.textContent = '解密并预览'; }
                return;
            }
            const preview = await response.json();
            this._shareRequest = input;
            this._sharePreview = preview;
            this._renderSharePreview(preview);
        } catch (error) {
            GLaDOSLogger.error('Share inspect failed', error);
            this._shareError('解密失败：' + (error && error.message ? error.message : '未知错误'));
            if (button) { button.disabled = false; button.textContent = '解密并预览'; }
        }
    };

    GLaDOSConsole.prototype._renderSharePreview = function (preview) {
        const statusBadge = (status) => {
            const labels = { new: '新增', conflict: '冲突', invalid: '无法导入' };
            const css = { new: 'share-status-new', conflict: 'share-status-conflict', invalid: 'share-status-invalid' };
            return `<span class="share-status ${css[status] || ''}">${labels[status] || status}</span>`;
        };

        const providerRows = (preview.providers || []).map(p => `
            <tr>
                <td>${this.escapeHtml(p.name)}<br><span class="share-checkbox-meta">${this.escapeHtml(p.apiKeyMasked || '')}</span></td>
                <td>${statusBadge(p.status)}</td>
                <td>
                    <select class="form-control share-decision" data-share-decision="provider:${this.escapeHtml(p.name)}">
                        <option value="skip">跳过（保留本机）</option>
                        <option value="overwrite">覆盖本机</option>
                        <option value="rename">换个名字导入</option>
                    </select>
                </td>
            </tr>`).join('');

        const modelRows = (preview.models || []).map(m => `
            <tr>
                <td>${this.escapeHtml(m.id)}<br><span class="share-checkbox-meta">${this.escapeHtml(m.provider || '')}</span></td>
                <td>${statusBadge(m.status)}</td>
                <td>
                    <select class="form-control share-decision" data-share-decision="model:${this.escapeHtml(m.id)}">
                        <option value="skip">跳过（保留本机）</option>
                        <option value="overwrite">覆盖本机</option>
                        <option value="rename">换个名字导入</option>
                    </select>
                </td>
            </tr>`).join('');

        const kb = preview.knowledgeBase || {};
        const kbSection = (kb.store || kb.embedding) ? `
            <p class="share-section-title">知识库</p>
            <table class="share-preview-table">
                <tbody>
                ${kb.store ? `<tr><td>向量库<br><span class="share-checkbox-meta">${this.escapeHtml(kb.store.url || '')}</span></td>
                    <td>${statusBadge(kb.store.status)}</td>
                    <td><select class="form-control share-decision" data-share-decision="kb.store">
                        <option value="skip">跳过（保留本机）</option>
                        <option value="overwrite">覆盖本机</option>
                    </select></td></tr>` : ''}
                ${kb.embedding ? `<tr><td>向量化模型<br><span class="share-checkbox-meta">${this.escapeHtml(kb.embedding.model || '')}</span></td>
                    <td>${statusBadge(kb.embedding.status)}</td>
                    <td><select class="form-control share-decision" data-share-decision="kb.embedding">
                        <option value="skip">跳过（保留本机）</option>
                        <option value="overwrite">覆盖本机</option>
                    </select></td></tr>` : ''}
                </tbody>
            </table>` : '';

        const warnings = (preview.warnings || [])
            .map(w => `<li>${this.escapeHtml(w)}</li>`).join('');
        const invalidCount = (preview.models || []).filter(m => m.status === 'invalid').length
            + (preview.providers || []).filter(p => p.status === 'invalid').length;

        this._shareOverlay('导入配置 · 预览', `
            <div class="share-file-line">
                <span>分享来源：</span>
                <span class="share-file-name">${this.escapeHtml(preview.label || '未命名')}</span>
            </div>
            <p class="form-hint">${preview.createdAt ? '创建于 ' + this.escapeHtml(preview.createdAt) + ' · ' : ''}
                包含密钥：${preview.includesSecrets ? '是' : '否'}</p>
            <p class="share-section-title">提供商</p>
            <table class="share-preview-table"><tbody>${providerRows || '<tr><td colspan="3">无</td></tr>'}</tbody></table>
            <p class="share-section-title">模型</p>
            <table class="share-preview-table"><tbody>${modelRows || '<tr><td colspan="3">无</td></tr>'}</tbody></table>
            ${kbSection}
            ${warnings ? `<ul class="share-warning-list">${warnings}</ul>` : ''}
            <span class="share-danger-note">
                导入不会发起任何网络请求；冲突项默认跳过。改名导入时，若新文件名将替换本机正在使用的模型，
                服务端会拒绝并提示先切换。
            </span>
            <p class="share-error" id="shareDialogError" ${invalidCount ? '' : 'hidden'}>
                ${invalidCount ? '有 ' + invalidCount + ' 项无法导入，将在导入时跳过。' : ''}
            </p>`,
            `<button type="button" class="btn btn-secondary" id="shareImportBack">返回</button>
             <button type="button" class="btn btn-primary" id="shareImportApply">确认导入</button>`);

        document.getElementById('shareImportBack').onclick = () => this.showShareImportModal();
        document.getElementById('shareImportApply').onclick = () => this._submitShareImport();
    };

    GLaDOSConsole.prototype._submitShareImport = async function () {
        const request = this._shareRequest;
        const preview = this._sharePreview || {};
        if (!request) return;

        const decisions = {};
        document.querySelectorAll('[data-share-decision]').forEach(select => {
            const key = select.getAttribute('data-share-decision');
            let value = select.value;
            if (value === 'rename') {
                const suggested = this._suggestShareRename(key);
                const input = window.prompt('新名称（不能与本机现有名称冲突）', suggested);
                if (!input) return;
                value = 'rename:' + input.trim();
            }
            decisions[key] = value;
        });

        const applyBtn = document.getElementById('shareImportApply');
        if (applyBtn) { applyBtn.disabled = true; applyBtn.textContent = '正在导入…'; }
        try {
            const response = await this.authFetch('/api/config/share/import', {
                method: 'POST',
                headers: { 'Content-Type': 'application/json' },
                body: JSON.stringify({
                    shareText: request.shareText,
                    password: request.password,
                    expectedConfigRevision: preview.configRevision,
                    decisions,
                    confirm: true
                })
            });
            if (!response.ok) {
                this._shareError(await this._readShareError(response));
                if (applyBtn) { applyBtn.disabled = false; applyBtn.textContent = '确认导入'; }
                return;
            }
            const result = await response.json();
            this._closeShareOverlay();
            this.showToast('分享配置已导入', 'success');
            this._shareReportResult(result.summary);
            // 刷新当前页数据，让新的 provider/model/知识库配置立即出现
            if (this.currentPage === 'knowledge-base'
                && typeof this.loadKnowledgeBasePage === 'function') {
                await this.loadKnowledgeBasePage();
            } else if (typeof this.loadProviders === 'function') {
                await this.loadProviders();
            }
        } catch (error) {
            GLaDOSLogger.error('Share import failed', error);
            this._shareError('导入失败：' + (error && error.message ? error.message : '未知错误'));
            if (applyBtn) { applyBtn.disabled = false; applyBtn.textContent = '确认导入'; }
        }
    };

    /** 给"改名导入"一个默认建议：原名 + -imported，重名时追加序号。 */
    GLaDOSConsole.prototype._suggestShareRename = function (key) {
        const base = key.startsWith('provider:') ? key.slice('provider:'.length)
            : key.startsWith('model:') ? key.slice('model:'.length) : 'imported';
        const taken = new Set();
        (this.providers || []).forEach(p => taken.add(p.name));
        (this.models || []).forEach(m => taken.add(m.name));
        let candidate = base + '-imported';
        let index = 2;
        while (taken.has(candidate)) candidate = base + '-imported-' + (index++);
        return candidate;
    };

    GLaDOSConsole.prototype._shareReportResult = function (summary) {
        if (!summary) return;
        const parts = [];
        if (summary.providersAdded || summary.providersUpdated) {
            parts.push('提供商 +' + (summary.providersAdded || 0) + '/改' + (summary.providersUpdated || 0));
        }
        if (summary.modelsAdded || summary.modelsUpdated) {
            parts.push('模型 +' + (summary.modelsAdded || 0) + '/改' + (summary.modelsUpdated || 0));
        }
        if (summary.storeApplied) parts.push('向量库已应用');
        if (summary.embeddingApplied) parts.push('向量化模型已应用');
        if (parts.length) {
            this.showToast('导入结果：' + parts.join('，'), 'info', 5000);
        }
        (summary.notes || []).forEach(note => this.showToast(note, 'warning', 6000));
    };
})();
