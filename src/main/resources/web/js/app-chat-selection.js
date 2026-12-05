// GLaDOS Web Console - per-message selection, deletion and sharing for the main chat.

GLaDOSConsole.prototype.bindChatMessageSelectionControls = function () {
    this._chatMessageSelectionMode = false;
    this._chatMessageSelectionBusy = false;
    this._chatMessageSelectionSessionId = null;
    this._selectedChatMessageBubbles = new Set();

    const selectBtn = document.getElementById('chatMessageSelectModeBtn');
    const selectAllBtn = document.getElementById('chatMessageSelectAllBtn');
    const deleteBtn = document.getElementById('chatMessageDeleteSelectedBtn');
    const shareBtn = document.getElementById('chatMessageShareSelectedBtn');
    const cancelBtn = document.getElementById('chatMessageSelectionCancelBtn');
    if (!selectBtn || !selectAllBtn || !deleteBtn || !shareBtn || !cancelBtn) return;

    selectBtn.onclick = () => this.enterChatMessageSelectionMode();
    selectAllBtn.onclick = () => this.toggleAllChatMessagesSelected();
    deleteBtn.onclick = () => this.deleteSelectedChatMessages();
    shareBtn.onclick = () => this.showSelectedChatMessageExportOptions();
    cancelBtn.onclick = () => this.exitChatMessageSelectionMode();
    this.updateChatMessageSelectionToolbar();
};

GLaDOSConsole.prototype.enterChatMessageSelectionMode = async function () {
    if (this._chatMessageSelectionBusy || this._chatMessageSelectionMode) return;
    if (this.isCurrentSessionTaskRunning() || this._imageModeInFlight) {
        this.showToast('当前对话仍在生成中，请完成后再选择消息', 'warning');
        return;
    }

    const sessionId = this.chatSessionId;
    const messagesDiv = document.getElementById('chatMessages');
    const scrollTop = messagesDiv ? messagesDiv.scrollTop : 0;
    this._chatMessageSelectionBusy = true;
    this.updateChatMessageSelectionToolbar();
    try {
        // 刷新历史以获取服务端的稳定 messageId；实时流气泡本身不携带持久化 ID。
        const response = await this.authFetch(`/api/sessions/${encodeURIComponent(sessionId)}`, {
            cache: 'no-store'
        });
        if (!response.ok) throw new Error(await this.getResponseErrorMessage(response, '读取对话消息失败'));
        const messages = await response.json();
        if (!Array.isArray(messages)) throw new Error('对话历史格式无效');
        if (sessionId !== this.chatSessionId) return;

        this._chatMessageSelectionMode = true;
        this._chatMessageSelectionSessionId = sessionId;
        this._selectedChatMessageBubbles.clear();
        await this.loadChatHistory(messages);
        if (messagesDiv && sessionId === this.chatSessionId) messagesDiv.scrollTop = scrollTop;
    } catch (error) {
        if (!GLaDOSConsole.isCancellation(error)) {
            GLaDOSLogger.error('Failed to enter message selection mode:', error);
            this.showToast('无法选择消息：' + (error.message || '读取对话失败'), 'error');
        }
    } finally {
        this._chatMessageSelectionBusy = false;
        this.updateChatMessageSelectionToolbar();
    }
};

GLaDOSConsole.prototype.exitChatMessageSelectionMode = function () {
    this._chatMessageSelectionMode = false;
    this._chatMessageSelectionSessionId = null;
    if (this._selectedChatMessageBubbles) this._selectedChatMessageBubbles.clear();
    const messagesDiv = document.getElementById('chatMessages');
    if (messagesDiv) {
        messagesDiv.classList.remove('message-selection-active');
        messagesDiv.querySelectorAll('.message-selection-row').forEach(row => {
            const message = row.querySelector('.message');
            if (message) row.replaceWith(message);
            else row.remove();
        });
        messagesDiv.querySelectorAll('.message-select-control').forEach(control => control.remove());
        messagesDiv.querySelectorAll('.message-selectable, .is-selected').forEach(message => {
            message.classList.remove('message-selectable', 'is-selected');
        });
    }
    this.updateChatMessageSelectionToolbar();
};

GLaDOSConsole.prototype.chatMessageSourceIds = function (messageElement) {
    if (!messageElement || !messageElement.dataset.messageIds) return [];
    try {
        const ids = JSON.parse(messageElement.dataset.messageIds);
        return Array.isArray(ids) ? [...new Set(ids.map(id => String(id || '').trim()).filter(Boolean))] : [];
    } catch (_) {
        return [];
    }
};

GLaDOSConsole.prototype.chatMessageBubbleKey = function (messageElement) {
    return JSON.stringify(this.chatMessageSourceIds(messageElement));
};

GLaDOSConsole.prototype.attachChatMessageSelectionControl = function (messageElement, sourceIds) {
    if (!messageElement || !Array.isArray(sourceIds) || sourceIds.length === 0) return;
    if (!this._chatMessageSelectionMode) return;

    const ids = [...new Set(sourceIds.map(id => String(id || '').trim()).filter(Boolean))];
    if (ids.length === 0) return;
    messageElement.dataset.messageIds = JSON.stringify(ids);
    messageElement.classList.add('message-selectable');
    const messagesDiv = messageElement.closest('#chatMessages');
    messagesDiv?.classList.add('message-selection-active');
    if (messageElement.parentElement?.classList.contains('message-selection-row')) return;

    const bubbleKey = JSON.stringify(ids);
    const label = document.createElement('label');
    label.className = 'message-select-control';
    const roleLabel = messageElement.classList.contains('user') ? '用户消息' : 'AI 回复';
    label.title = '选择' + roleLabel;
    const checkbox = document.createElement('input');
    checkbox.type = 'checkbox';
    checkbox.checked = this._selectedChatMessageBubbles.has(bubbleKey);
    checkbox.setAttribute('aria-label', '选择' + roleLabel);
    checkbox.addEventListener('click', event => event.stopPropagation());
    checkbox.addEventListener('change', () => this.setChatMessageBubbleSelected(messageElement, checkbox.checked));
    const indicator = document.createElement('span');
    indicator.className = 'message-select-indicator';
    indicator.setAttribute('aria-hidden', 'true');
    label.append(checkbox, indicator);

    // 独立选择列与消息列分开布局，长文本、代码和图片都不会被控件覆盖。
    const row = document.createElement('div');
    row.className = 'message-selection-row';
    messageElement.before(row);
    row.append(label, messageElement);
    messageElement.classList.toggle('is-selected', checkbox.checked);
};

GLaDOSConsole.prototype.setChatMessageBubbleSelected = function (messageElement, selected) {
    if (!this._selectedChatMessageBubbles) this._selectedChatMessageBubbles = new Set();
    const key = this.chatMessageBubbleKey(messageElement);
    if (!key || key === '[]') return;
    if (selected) this._selectedChatMessageBubbles.add(key);
    else this._selectedChatMessageBubbles.delete(key);
    messageElement.classList.toggle('is-selected', selected);
    const checkbox = messageElement.parentElement?.querySelector('.message-select-control input');
    if (checkbox) checkbox.checked = selected;
    this.updateChatMessageSelectionToolbar();
};

GLaDOSConsole.prototype.getSelectedChatMessageElements = function () {
    if (!this._chatMessageSelectionMode) return [];
    return [...document.querySelectorAll('#chatMessages .message[data-message-ids]')]
        .filter(message => this._selectedChatMessageBubbles.has(this.chatMessageBubbleKey(message)));
};

GLaDOSConsole.prototype.getSelectedChatMessageIds = function () {
    const ids = new Set();
    this.getSelectedChatMessageElements().forEach(message => {
        this.chatMessageSourceIds(message).forEach(id => ids.add(id));
    });
    return [...ids];
};

GLaDOSConsole.prototype.updateChatMessageSelectionToolbar = function () {
    const selectBtn = document.getElementById('chatMessageSelectModeBtn');
    const count = document.getElementById('chatMessageSelectionCount');
    const selectAllBtn = document.getElementById('chatMessageSelectAllBtn');
    const deleteBtn = document.getElementById('chatMessageDeleteSelectedBtn');
    const shareBtn = document.getElementById('chatMessageShareSelectedBtn');
    const cancelBtn = document.getElementById('chatMessageSelectionCancelBtn');
    const toolbar = document.getElementById('chatMessageSelectionToolbar');
    if (!selectBtn || !count || !selectAllBtn || !deleteBtn || !shareBtn || !cancelBtn || !toolbar) return;

    const selecting = this._chatMessageSelectionMode === true;
    const selected = this.getSelectedChatMessageElements().length;
    const allMessages = selecting
        ? [...document.querySelectorAll('#chatMessages .message[data-message-ids]')]
        : [];
    const allSelected = allMessages.length > 0 && allMessages.every(message =>
        this._selectedChatMessageBubbles.has(this.chatMessageBubbleKey(message)));

    toolbar.classList.toggle('is-selecting', selecting);
    selectBtn.hidden = selecting;
    count.hidden = !selecting;
    selectAllBtn.hidden = !selecting;
    deleteBtn.hidden = !selecting;
    shareBtn.hidden = !selecting;
    cancelBtn.hidden = !selecting;
    count.textContent = `已选 ${selected} 条`;
    selectAllBtn.textContent = allSelected ? '取消全选' : '全选';
    selectBtn.disabled = this._chatMessageSelectionBusy === true;
    selectAllBtn.disabled = this._chatMessageSelectionBusy === true || allMessages.length === 0;
    deleteBtn.disabled = this._chatMessageSelectionBusy === true || selected === 0;
    shareBtn.disabled = this._chatMessageSelectionBusy === true || selected === 0;
    cancelBtn.disabled = this._chatMessageSelectionBusy === true;
};

GLaDOSConsole.prototype.toggleAllChatMessagesSelected = function () {
    if (!this._chatMessageSelectionMode || this._chatMessageSelectionBusy) return;
    const messages = [...document.querySelectorAll('#chatMessages .message[data-message-ids]')];
    const allSelected = messages.length > 0 && messages.every(message =>
        this._selectedChatMessageBubbles.has(this.chatMessageBubbleKey(message)));
    messages.forEach(message => {
        const checkbox = message.parentElement?.querySelector('.message-select-control input[type="checkbox"]');
        if (!checkbox) return;
        checkbox.checked = !allSelected;
        this.setChatMessageBubbleSelected(message, !allSelected);
    });
    this.updateChatMessageSelectionToolbar();
};

GLaDOSConsole.prototype.deleteSelectedChatMessages = async function () {
    const selectedBubbles = this.getSelectedChatMessageElements();
    const messageIds = this.getSelectedChatMessageIds();
    if (!selectedBubbles.length || !messageIds.length || this._chatMessageSelectionBusy) return;
    if (this._chatMessageSelectionSessionId !== this.chatSessionId) {
        this.exitChatMessageSelectionMode();
        this.showToast('当前会话已切换，请重新选择消息', 'warning');
        return;
    }
    const confirmed = await this.customConfirm(
        `确定删除选中的 ${selectedBubbles.length} 条消息吗？此操作不可撤销。`,
        '删除选中消息', '删除', '取消');
    if (!confirmed) return;

    const sessionId = this.chatSessionId;
    this._chatMessageSelectionBusy = true;
    this.updateChatMessageSelectionToolbar();
    try {
        const response = await this.authFetch(`/api/sessions/${encodeURIComponent(sessionId)}/messages`, {
            method: 'DELETE',
            headers: { 'Content-Type': 'application/json' },
            body: JSON.stringify({ messageIds })
        });
        const result = await response.json().catch(() => ({}));
        if (!response.ok) throw new Error(result.error || `删除失败（HTTP ${response.status}）`);
        if (sessionId !== this.chatSessionId) return;

        this._selectedChatMessageBubbles.clear();
        await this.loadChatHistory();
        this.showToast(`已删除选中的 ${selectedBubbles.length} 条消息`, 'success');
    } catch (error) {
        GLaDOSLogger.error('Failed to delete selected chat messages:', error);
        this.showToast('删除消息失败：' + (error.message || ''), 'error');
    } finally {
        this._chatMessageSelectionBusy = false;
        this.updateChatMessageSelectionToolbar();
    }
};

GLaDOSConsole.prototype.showSelectedChatMessageExportOptions = function () {
    const selected = this.getSelectedChatMessageElements();
    if (selected.length === 0) return;
    const html = `
        <div class="chat-message-export-options">
            <p>将按聊天顺序导出选中的 ${selected.length} 条消息。</p>
            <div class="chat-message-export-option-buttons">
                <button class="btn btn-secondary" id="chatExportSelectedMessagesPng" type="button">导出长图（PNG）</button>
                <button class="btn btn-primary" id="chatExportSelectedMessagesPdf" type="button">导出 PDF</button>
            </div>
        </div>`;
    this.showModal('分享选中消息', html, null, '', '关闭');
    document.getElementById('chatExportSelectedMessagesPng').onclick = () => {
        this.hideModal();
        this.exportSelectedChatMessagesAsPng();
    };
    document.getElementById('chatExportSelectedMessagesPdf').onclick = () => {
        // 必须在用户手势同步阶段打开窗口，避免浏览器拦截后续 PDF 打印页。
        const popup = window.open('', '_blank');
        if (!popup) {
            this.showToast('浏览器拦截了导出窗口，请允许此站点打开弹窗后重试', 'warning');
            return;
        }
        this.hideModal();
        this.exportSelectedChatMessagesAsPdf(popup);
    };
};

GLaDOSConsole.prototype.copyChatShareComputedStyles = function (source, clone) {
    const properties = [
        'display', 'box-sizing', 'width', 'max-width', 'min-width', 'height', 'max-height',
        'flex', 'flex-basis', 'flex-direction', 'align-items', 'justify-content', 'gap',
        'margin', 'padding', 'position', 'top', 'right', 'bottom', 'left', 'z-index',
        'color', 'background', 'background-color', 'border', 'border-color', 'border-width',
        'border-style', 'border-radius', 'box-shadow', 'font-family', 'font-size', 'font-weight',
        'font-style', 'line-height', 'letter-spacing', 'text-align', 'text-decoration',
        'white-space', 'overflow', 'overflow-wrap', 'word-break', 'vertical-align',
        'list-style', 'list-style-type', 'object-fit', 'opacity'
    ];
    const computed = window.getComputedStyle(source);
    properties.forEach(property => {
        const value = computed.getPropertyValue(property);
        if (value) clone.style.setProperty(property, value);
    });
    const sourceChildren = source.children || [];
    const cloneChildren = clone.children || [];
    for (let index = 0; index < Math.min(sourceChildren.length, cloneChildren.length); index++) {
        this.copyChatShareComputedStyles(sourceChildren[index], cloneChildren[index]);
    }
};

GLaDOSConsole.prototype.inlineChatShareImages = async function (source, clone) {
    const sourceImages = [...source.querySelectorAll('img')];
    const cloneImages = [...clone.querySelectorAll('img')];
    for (let index = 0; index < Math.min(sourceImages.length, cloneImages.length); index++) {
        const sourceImage = sourceImages[index];
        const cloneImage = cloneImages[index];
        const imageUrl = sourceImage.currentSrc || sourceImage.src;
        if (!imageUrl) continue;
        if (imageUrl.startsWith('data:')) {
            cloneImage.src = imageUrl;
            continue;
        }
        try {
            const response = await this.authFetch(imageUrl, { cache: 'force-cache', timeoutMs: 20000 });
            if (!response.ok) throw new Error(`图片读取失败（HTTP ${response.status}）`);
            const blob = await response.blob();
            const dataUrl = await new Promise((resolve, reject) => {
                const reader = new FileReader();
                reader.onload = () => resolve(reader.result);
                reader.onerror = () => reject(reader.error || new Error('图片转换失败'));
                reader.readAsDataURL(blob);
            });
            cloneImage.src = String(dataUrl);
        } catch (error) {
            const fallback = document.createElement('span');
            fallback.className = 'chat-share-image-unavailable';
            fallback.textContent = sourceImage.alt || '（图片未能嵌入导出文件）';
            cloneImage.replaceWith(fallback);
            GLaDOSLogger.warn('A chat share image could not be embedded', { error: error.message });
        }
    }
    await Promise.all([...clone.querySelectorAll('img')].map(image => {
        if (image.complete) return Promise.resolve();
        return new Promise(resolve => {
            image.addEventListener('load', resolve, { once: true });
            image.addEventListener('error', resolve, { once: true });
        });
    }));
};

GLaDOSConsole.prototype.createSelectedChatShareRoot = async function () {
    const selected = this.getSelectedChatMessageElements();
    if (selected.length === 0) throw new Error('请先选择要分享的消息');

    const root = document.createElement('main');
    root.className = 'chat-share-export-root';
    root.setAttribute('aria-hidden', 'true');
    root.style.cssText = [
        'position:fixed', 'left:-20000px', 'top:0', 'z-index:-1', 'width:960px',
        'box-sizing:border-box', 'padding:48px', 'background:#ffffff', 'color:#1f2937',
        'font-family:-apple-system,BlinkMacSystemFont,"PingFang SC","Microsoft YaHei",sans-serif',
        'font-size:16px', 'line-height:1.6', 'overflow:visible'
    ].join(';');

    const header = document.createElement('header');
    header.style.cssText = 'display:flex;flex-direction:column;gap:4px;margin:0 0 28px;padding:0 0 18px;border-bottom:1px solid #e5e7eb;color:#1f2937';
    const title = document.createElement('strong');
    title.textContent = this.getSessionTitle(this.chatSessionId, '') || '对话分享';
    title.style.cssText = 'font-size:22px;font-weight:700;line-height:1.35';
    const subtitle = document.createElement('span');
    subtitle.textContent = `${selected.length} 条消息 · ${new Date().toLocaleString()}`;
    subtitle.style.cssText = 'font-size:12px;color:#64748b';
    header.append(title, subtitle);
    root.appendChild(header);

    for (const message of selected) {
        const wrapper = document.createElement('article');
        wrapper.className = 'chat-share-export-message';
        wrapper.style.cssText = 'display:block;margin:0 0 22px;padding:16px 18px;border:1px solid #e5e7eb;border-radius:14px;background:#ffffff;box-sizing:border-box;page-break-inside:avoid;break-inside:avoid';
        const meta = document.createElement('div');
        meta.style.cssText = 'display:flex;justify-content:space-between;gap:12px;margin:0 0 10px;color:#64748b;font-size:12px;font-weight:600';
        const role = document.createElement('span');
        role.textContent = message.classList.contains('user') ? '用户' : 'AI 助手';
        const createdAt = Number(message.dataset.createdAt || 0);
        const time = document.createElement('time');
        time.textContent = createdAt > 0 ? this.formatChatTime(createdAt) : '';
        meta.append(role, time);
        wrapper.appendChild(meta);

        const clone = message.cloneNode(true);
        this.copyChatShareComputedStyles(message, clone);
        clone.querySelectorAll('.message-select-control, .message-copy-btn, .message-retry-btn, .message-time, .code-copy-btn')
            .forEach(control => control.remove());
        clone.classList.remove('message-selectable', 'is-selected');
        clone.className = 'message chat-share-message ' + (message.classList.contains('user') ? 'user' : 'assistant');
        clone.style.cssText = 'display:block;position:relative;left:auto;right:auto;top:auto;bottom:auto;width:auto;max-width:100%;min-width:0;margin:0;overflow:visible;box-sizing:border-box';
        wrapper.appendChild(clone);
        root.appendChild(wrapper);
        await this.inlineChatShareImages(message, clone);
    }

    document.body.appendChild(root);
    // 强制布局，保证后续 PNG 渲染拿到完整的长图尺寸。
    void root.offsetHeight;
    return root;
};

GLaDOSConsole.prototype.removeSelectedChatShareRoot = function (root) {
    if (root && root.parentNode) root.parentNode.removeChild(root);
};

GLaDOSConsole.prototype.downloadChatShareBlob = function (blob, filename) {
    const url = URL.createObjectURL(blob);
    const anchor = document.createElement('a');
    anchor.href = url;
    anchor.download = filename;
    anchor.style.display = 'none';
    document.body.appendChild(anchor);
    anchor.click();
    anchor.remove();
    setTimeout(() => URL.revokeObjectURL(url), 60_000);
};

GLaDOSConsole.prototype.wrapChatShareCanvasText = function (context, text, maxWidth) {
    const lines = [];
    const paragraphs = String(text || '').replace(/\r/g, '').split('\n');
    paragraphs.forEach(paragraph => {
        if (!paragraph) {
            lines.push('');
            return;
        }
        let line = '';
        for (const character of Array.from(paragraph)) {
            const next = line + character;
            if (line && context.measureText(next).width > maxWidth) {
                lines.push(line);
                line = character;
            } else {
                line = next;
            }
        }
        lines.push(line);
    });
    return lines.length ? lines : [''];
};

GLaDOSConsole.prototype.loadChatShareCanvasImage = function (source) {
    return new Promise(resolve => {
        const image = new Image();
        image.onload = () => resolve(image);
        image.onerror = () => resolve(null);
        image.src = source;
    });
};

GLaDOSConsole.prototype.exportSelectedChatMessagesAsPng = async function () {
    if (this._chatMessageSelectionBusy) return;
    this._chatMessageSelectionBusy = true;
    this.updateChatMessageSelectionToolbar();
    let root = null;
    try {
        this.showToast('正在生成 PNG 长图…', 'info');
        root = await this.createSelectedChatShareRoot();

        const canvasWidth = 1200;
        const padding = 72;
        const cardPadding = 26;
        const bodyWidth = canvasWidth - padding * 2 - cardPadding * 2;
        const fontFamily = '-apple-system, BlinkMacSystemFont, "PingFang SC", "Microsoft YaHei", sans-serif';
        const measurementCanvas = document.createElement('canvas');
        const measurement = measurementCanvas.getContext('2d');
        if (!measurement) throw new Error('图片导出上下文不可用');

        const cards = [];
        const cardElements = [...root.querySelectorAll('.chat-share-export-message')];
        for (const card of cardElements) {
            const message = card.querySelector('.chat-share-message');
            if (!message) continue;
            measurement.font = `17px ${fontFamily}`;
            const text = (message.innerText || message.textContent || '').trim();
            const lines = this.wrapChatShareCanvasText(measurement, text, bodyWidth);
            const images = await Promise.all([...message.querySelectorAll('img')]
                .map(image => this.loadChatShareCanvasImage(image.currentSrc || image.src)));
            const imageItems = images.filter(Boolean).map(image => {
                const maxWidth = Math.min(bodyWidth, 820);
                const maxHeight = 620;
                const ratio = Math.min(1, maxWidth / image.naturalWidth, maxHeight / image.naturalHeight);
                return { image, width: Math.max(1, image.naturalWidth * ratio), height: Math.max(1, image.naturalHeight * ratio) };
            });
            const textHeight = lines.length * 28;
            const imagesHeight = imageItems.reduce((sum, item) => sum + item.height + 18, 0);
            cards.push({
                role: card.firstElementChild?.querySelector('span')?.textContent || '消息',
                time: card.firstElementChild?.querySelector('time')?.textContent || '',
                lines, imageItems,
                height: 26 + 22 + 12 + textHeight + (imageItems.length ? 8 + imagesHeight : 0) + 24
            });
        }
        if (cards.length === 0) throw new Error('没有可导出的消息内容');

        const headerHeight = 156;
        const cardGap = 22;
        const canvasHeight = padding + headerHeight
            + cards.reduce((sum, card) => sum + card.height, 0)
            + cardGap * Math.max(0, cards.length - 1) + padding;
        const pixelBudget = 28_000_000;
        const scale = Math.min(1.8, Math.sqrt(pixelBudget / (canvasWidth * canvasHeight)),
            32760 / canvasWidth, 32760 / canvasHeight);
        if (scale < 0.45) throw new Error('所选消息过长，请减少选择数量后导出图片，或改用 PDF');

        const canvas = document.createElement('canvas');
        canvas.width = Math.ceil(canvasWidth * scale);
        canvas.height = Math.ceil(canvasHeight * scale);
        const context = canvas.getContext('2d');
        if (!context) throw new Error('图片导出上下文不可用');
        context.scale(scale, scale);
        context.fillStyle = '#f5f7fb';
        context.fillRect(0, 0, canvasWidth, canvasHeight);

        context.fillStyle = '#172033';
        context.font = `700 28px ${fontFamily}`;
        context.fillText(this.getSessionTitle(this.chatSessionId, '') || '对话分享', padding, padding + 32);
        context.fillStyle = '#64748b';
        context.font = `14px ${fontFamily}`;
        context.fillText(`${cards.length} 条消息 · ${new Date().toLocaleString()}`, padding, padding + 62);
        context.strokeStyle = '#dbe2ec';
        context.lineWidth = 1;
        context.beginPath();
        context.moveTo(padding, padding + 88);
        context.lineTo(canvasWidth - padding, padding + 88);
        context.stroke();

        let y = padding + headerHeight;
        cards.forEach(card => {
            context.beginPath();
            if (typeof context.roundRect === 'function') context.roundRect(padding, y, canvasWidth - padding * 2, card.height, 16);
            else context.rect(padding, y, canvasWidth - padding * 2, card.height);
            context.fillStyle = '#ffffff';
            context.fill();
            context.strokeStyle = '#e2e8f0';
            context.lineWidth = 1;
            context.stroke();

            let textY = y + cardPadding;
            context.fillStyle = '#64748b';
            context.font = `600 13px ${fontFamily}`;
            context.fillText(card.role, padding + cardPadding, textY);
            if (card.time) {
                const timeWidth = context.measureText(card.time).width;
                context.fillText(card.time, canvasWidth - padding - cardPadding - timeWidth, textY);
            }
            textY += 34;
            context.fillStyle = '#1f2937';
            context.font = `17px ${fontFamily}`;
            card.lines.forEach(line => {
                context.fillText(line, padding + cardPadding, textY);
                textY += 28;
            });
            if (card.imageItems.length) {
                textY += 8;
                card.imageItems.forEach(item => {
                    context.drawImage(item.image, padding + cardPadding, textY, item.width, item.height);
                    textY += item.height + 18;
                });
            }
            y += card.height + cardGap;
        });

        const png = await new Promise(resolve => canvas.toBlob(resolve, 'image/png'));
        if (!png) throw new Error('PNG 编码失败，请改用 PDF 导出');
        this.downloadChatShareBlob(png, `对话分享-${Date.now()}.png`);
        this.showToast('PNG 长图已导出', 'success');
    } catch (error) {
        GLaDOSLogger.error('Failed to export chat messages as PNG:', error);
        this.showToast('图片导出失败：' + (error.message || '未知错误'), 'error');
    } finally {
        this.removeSelectedChatShareRoot(root);
        this._chatMessageSelectionBusy = false;
        this.updateChatMessageSelectionToolbar();
    }
};

GLaDOSConsole.prototype.exportSelectedChatMessagesAsPdf = async function (popup) {
    let root = null;
    try {
        root = await this.createSelectedChatShareRoot();
        if (!popup || popup.closed) throw new Error('PDF 导出窗口已关闭');
        const doc = popup.document;
        doc.open();
        doc.write(`<!doctype html><html lang="zh-CN"><head><meta charset="utf-8"><title>对话分享</title>
            <style>
                * { box-sizing: border-box; }
                html, body { margin: 0; padding: 0; background: #eef2f7; color: #1f2937; }
                body { padding: 24px; font-family: -apple-system, BlinkMacSystemFont, "PingFang SC", "Microsoft YaHei", sans-serif; }
                .chat-share-export-root { margin: 0 auto !important; position: static !important; left: auto !important; top: auto !important; z-index: auto !important; width: 960px !important; }
                .chat-share-export-message { page-break-inside: avoid; break-inside: avoid; }
                .chat-share-image-unavailable { display: inline-block; padding: 12px; color: #64748b; background: #f1f5f9; }
                @page { size: A4; margin: 14mm; }
                @media print {
                    html, body { background: #fff; }
                    body { padding: 0; }
                    .chat-share-export-root { width: 100% !important; padding: 0 !important; }
                }
            </style></head><body></body></html>`);
        doc.close();
        const exportRoot = doc.importNode(root, true);
        exportRoot.removeAttribute('aria-hidden');
        doc.body.appendChild(exportRoot);
        const images = [...doc.querySelectorAll('img')];
        await Promise.all(images.map(image => {
            if (image.complete) return Promise.resolve();
            return new Promise(resolve => {
                image.addEventListener('load', resolve, { once: true });
                image.addEventListener('error', resolve, { once: true });
            });
        }));
        if (popup.closed) return;
        popup.focus();
        popup.print();
    } catch (error) {
        GLaDOSLogger.error('Failed to export chat messages as PDF:', error);
        this.showToast('PDF 导出失败：' + (error.message || '未知错误'), 'error');
        if (popup && !popup.closed) popup.close();
    } finally {
        this.removeSelectedChatShareRoot(root);
    }
};
