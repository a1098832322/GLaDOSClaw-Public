// GLaDOS → Shimeji 状态桥（单向）
//
// 把桌宠任务快照翻译成 Shimeji 行为命令。
// 行为名来自 shimeji 仓库 src/main/resources/glados-behaviors.xml：
//   AIIdle / AIWorking / AIWaiting / AIReview / AIFailed / AIDisconnected
//
// 约定（与设计文档 §8 一致）：
//   - 500ms 去抖，避免任务执行期间高频推送；
//   - 相同状态不重复发送；
//   - 桥不可用时静默跳过，绝不阻塞任务链路。

const BEHAVIOR_BY_PRESENTATION = {
    idle: 'AIIdle',
    running: 'AIWorking',
    waiting: 'AIWaiting',
    review: 'AIReview',
    failed: 'AIFailed',
    disconnected: 'AIDisconnected',
};

// 审批/提问在快照里体现为 attentionKind，语义上属于"等待"，优先于 presentation。
const BEHAVIOR_BY_ATTENTION = {
    approval: 'AIWaiting',
    question: 'AIWaiting',
};

const DEBOUNCE_MS = 500;

function behaviorForSnapshot(snapshot) {
    if (!snapshot || typeof snapshot !== 'object') return null;
    const byAttention = BEHAVIOR_BY_ATTENTION[snapshot.attentionKind];
    if (byAttention) return byAttention;
    if (snapshot.taskState === 'running') return 'AIWorking';
    return BEHAVIOR_BY_PRESENTATION[snapshot.presentation] || null;
}

class ShimejiBridge {
    constructor({ manager, logger = console, debounceMs = DEBOUNCE_MS, now = () => Date.now() } = {}) {
        this.manager = manager;
        this.logger = logger;
        this.debounceMs = debounceMs;
        this.now = now;
        this.enabled = false;
        this.lastSent = null;
        this.pendingTimer = null;
        this.pendingBehavior = null;
        this.lastAttemptAt = 0;
    }

    setEnabled(enabled) {
        const next = Boolean(enabled);
        if (this.enabled === next) return;
        this.enabled = next;
        if (!next) this.reset();
    }

    reset() {
        if (this.pendingTimer) clearTimeout(this.pendingTimer);
        this.pendingTimer = null;
        this.pendingBehavior = null;
        this.lastSent = null;
    }

    /** 桥可用性：未启用 / Shimeji 未运行 / 无 manager 时不推送。 */
    available() {
        return Boolean(this.enabled && this.manager && this.manager.state === 'running' && this.manager.port);
    }

    /**
     * 接收任务快照。返回是否会（或将要）推送，便于测试断言。
     */
    onSnapshot(snapshot) {
        if (!this.available()) return false;
        const behavior = behaviorForSnapshot(snapshot);
        if (!behavior) return false;
        if (behavior === this.lastSent || behavior === this.pendingBehavior) return false;

        this.pendingBehavior = behavior;
        if (this.pendingTimer) clearTimeout(this.pendingTimer);
        this.pendingTimer = setTimeout(() => {
            this.pendingTimer = null;
            const target = this.pendingBehavior;
            this.pendingBehavior = null;
            if (target) this.flush(target);
        }, this.debounceMs);
        if (this.pendingTimer.unref) this.pendingTimer.unref();
        return true;
    }

    async flush(behavior) {
        if (!this.available()) return;
        if (this.lastSent === behavior) return;
        this.lastAttemptAt = this.now();
        try {
            const result = await this.manager.sendControl('setBehavior', { behavior });
            if (result && result.ok) {
                this.lastSent = behavior;
            } else {
                this.logger.warn('[shimeji-bridge] 行为推送失败:', result && result.error && result.error.message);
            }
        } catch (error) {
            this.logger.warn('[shimeji-bridge] 行为推送异常:', error.message);
        }
    }

    /** Shimeji 重启后需要重新推送当前状态：清掉去重记录，立即按当前快照推一次。 */
    resync(snapshot) {
        this.reset();
        if (!this.available()) return false;
        const behavior = behaviorForSnapshot(snapshot);
        if (!behavior) return false;
        this.pendingBehavior = behavior;
        if (this.pendingTimer) clearTimeout(this.pendingTimer);
        this.pendingTimer = setTimeout(() => {
            this.pendingTimer = null;
            const target = this.pendingBehavior;
            this.pendingBehavior = null;
            if (target) this.flush(target);
        }, this.debounceMs);
        if (this.pendingTimer.unref) this.pendingTimer.unref();
        return true;
    }

    dispose() {
        this.reset();
        this.enabled = false;
        this.manager = null;
    }
}

module.exports = { ShimejiBridge, behaviorForSnapshot, BEHAVIOR_BY_PRESENTATION, DEBOUNCE_MS };