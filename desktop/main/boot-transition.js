// 主进程等待启动页播放收尾动画；旧启动尝试的通知不能放行新的启动。
const { randomUUID } = require('node:crypto');

class BootTransition {
    constructor({ timeoutMs = 4000, onTimeout = () => {} } = {}) {
        this.timeoutMs = timeoutMs;
        this.onTimeout = onTimeout;
        this.current = null;
    }

    get id() { return this.current ? this.current.id : null; }

    begin() {
        this.cancel();
        const entry = { id: randomUUID(), done: false, timer: null };
        entry.promise = new Promise((resolve) => { entry.resolve = resolve; });
        this.current = entry;
        return entry.id;
    }

    complete(id) {
        const entry = this.current;
        if (!entry || entry.id !== id) return false;
        clearTimeout(entry.timer);
        entry.done = true;
        entry.resolve(true);
        return true;
    }

    wait(id) {
        const entry = this.current;
        if (!entry || entry.id !== id) return Promise.resolve(false);
        if (!entry.done && !entry.timer) {
            entry.timer = setTimeout(() => {
                this.onTimeout();
                this.complete(id);
            }, this.timeoutMs);
        }
        return entry.promise;
    }

    cancel() {
        if (!this.current) return;
        clearTimeout(this.current.timer);
        this.current.resolve(false);
        this.current = null;
    }
}
module.exports = { BootTransition };
