// GLaDOS Web Console - 共享会话 presence 客户端（FR-TM-R08）
//
// 设计约束：
// - 轮询 self-contained：定时检查当前激活会话（chatSessionId），切换会话时自动迁移
// - 输入状态心跳按 3 秒节流；草稿内容绝不进入心跳或任何请求体（草稿不进模型/记录）
// - presence 属于临时协作元数据：仅在团队模式下有后端支持，失败静默降级
(function () {
    const POLL_INTERVAL_MS = 6000;
    const TYPING_THROTTLE_MS = 3000;

    GLaDOSConsole.prototype.startPresence = function () {
        const self = this;
        if (this._presenceTimer) return;
        this._presenceLastTypingAt = 0;
        this._presenceSessionKey = null;

        // 输入状态心跳：只在包含文字输入时发送 typing，节流防止请求风暴
        const input = document.getElementById('chatInput');
        if (input && !input.dataset.presenceHooked) {
            input.dataset.presenceHooked = '1';
            input.addEventListener('input', () => {
                const now = Date.now();
                if (now - self._presenceLastTypingAt < TYPING_THROTTLE_MS) return;
                self._presenceLastTypingAt = now;
                self.postPresence({ typing: true });
            });
        }

        // tick 暴露为原型方法（_presenceTick），便于测试与外部驱动
        this._presenceTimer = setInterval(() => self._presenceTick(), POLL_INTERVAL_MS);
    };

    /** 单次 presence 轮询：拉取当前会话参与者并渲染。 */
    GLaDOSConsole.prototype._presenceTick = async function () {
        const sessionKey = this.chatSessionId;
        if (!sessionKey) return;
        this._presenceSessionKey = sessionKey;
        try {
            const response = await this.authFetch(
                `/api/sessions/${encodeURIComponent(sessionKey)}/presence`, { method: 'GET' });
            if (!response.ok) return;
            const data = await response.json();
            this.renderPresence(data.participants || []);
        } catch (error) {
            GLaDOSLogger.debug('presence poll skipped', error);
        }
    };

    GLaDOSConsole.prototype.stopPresence = function () {
        if (this._presenceTimer) {
            clearInterval(this._presenceTimer);
            this._presenceTimer = null;
        }
    };

    GLaDOSConsole.prototype.postPresence = async function (payload) {
        const sessionKey = this.chatSessionId;
        if (!sessionKey) return;
        try {
            await this.authFetch(`/api/sessions/${encodeURIComponent(sessionKey)}/presence`, {
                method: 'POST',
                headers: { 'Content-Type': 'application/json' },
                body: JSON.stringify(payload)
            });
        } catch (error) {
            GLaDOSLogger.debug('presence heartbeat skipped', error);
        }
    };

    /** 渲染在线参与者（懒创建指示器；只显示用户名与"输入中"状态）。 */
    GLaDOSConsole.prototype.renderPresence = function (participants) {
        let indicator = document.getElementById('presenceIndicator');
        if (!indicator) {
            const header = document.querySelector('.chat-container-header, .chat-header, #chatMessages');
            indicator = document.createElement('div');
            indicator.id = 'presenceIndicator';
            indicator.className = 'presence-indicator';
            indicator.setAttribute('aria-live', 'polite');
            if (header && header.parentNode) header.parentNode.insertBefore(indicator, header.nextSibling);
            else document.body.appendChild(indicator);
        }
        const viewers = participants.filter(p => p.viewing);
        const typingNames = viewers.filter(p => p.typing).map(p => p.username);
        const names = viewers.map(p => p.username).join('、');
        indicator.textContent = viewers.length <= 0
            ? ''
            : `${viewers.length} 人在线：${names}${typingNames.length ? '（' + typingNames.join('、') + ' 正在输入）' : ''}`;
        indicator.hidden = viewers.length <= 0;
    };

    // 自启动：window.app 由 app-bootstrap 创建；未就绪时由 startPresence 的
    // 调用方（或重试）兜底。团队模式未启用时后端返回错误，模块静默降级。
    function bootPresence() {
        if (window.app && typeof window.app.startPresence === 'function') {
            window.app.startPresence();
            return true;
        }
        return false;
    }
    document.addEventListener('DOMContentLoaded', () => {
        if (!bootPresence()) setTimeout(bootPresence, 1500);
    });
})();
