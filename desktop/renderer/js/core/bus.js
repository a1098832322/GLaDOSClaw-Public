// GLaDOS Desktop 渲染进程公共命名空间 + 事件总线。
// 所有页面共享 window.Desk；页面之间只通过 Desk.bus 与 Desk.state 通信，不直接互相引用。
(function () {
    const listeners = new Map();
    const Desk = window.Desk || (window.Desk = {});
    Desk.state = { prefs: null, auth: null, backend: null, focused: true, platform: (window.glaDOS && window.glaDOS.platform) || 'web' };
    Desk.bus = {
        on(event, fn) {
            if (!listeners.has(event)) listeners.set(event, new Set());
            listeners.get(event).add(fn);
            return () => listeners.get(event).delete(fn);
        },
        emit(event, payload) {
            const set = listeners.get(event);
            if (!set) return;
            [...set].forEach((fn) => {
                try { fn(payload); } catch (err) { console.error('[bus]', event, err); }
            });
        },
    };
})();
