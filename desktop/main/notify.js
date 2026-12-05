// GLaDOS Desktop - 系统通知（DSK-11/36）
//
// 渲染进程发现「审批请求 / 任务完成 / Agent 忙闲变化」后调用 glaDOS.notify(...)，
// 由主进程统一决定是否弹出：尊重偏好开关；窗口正被用户聚焦时不打扰（force 除外）。
// 点击通知通过深链接直达对应会话/审批（D7）。

const { Notification } = require('electron');
const { parseDeepLink } = require('./deeplink');

const KINDS = new Set(['approval', 'question', 'taskDone', 'busyIdle']);
const live = new Set(); // 持有引用，避免通知对象被 GC 后点击回调丢失

function clip(value, max) {
    return String(value == null ? '' : value).slice(0, max);
}

/**
 * @param {{ kind: string, title: string, body?: string, deeplink?: string, force?: boolean }} payload
 * @param {{ prefs: import('./prefs').PrefsStore, isWindowFocused: () => boolean,
 *           onActivate: (parsed: object|null) => void }} ctx
 * @returns {{ shown: boolean, reason?: string }}
 */
function showNotification(payload, ctx) {
    if (!payload || !KINDS.has(payload.kind)) return { shown: false, reason: 'invalid-kind' };
    if (!Notification.isSupported()) return { shown: false, reason: 'unsupported' };
    if (!ctx.prefs.get().notifications[payload.kind]) return { shown: false, reason: 'disabled' };
    if (!payload.force && ctx.isWindowFocused()) return { shown: false, reason: 'focused' };

    const parsed = payload.deeplink ? parseDeepLink(payload.deeplink) : null;
    const notification = new Notification({
        title: clip(payload.title, 80) || 'GLaDOS',
        body: clip(payload.body, 200),
        silent: payload.kind === 'busyIdle',
    });
    live.add(notification);
    const release = () => live.delete(notification);
    notification.on('click', () => {
        release();
        ctx.onActivate(parsed);
    });
    notification.on('close', release);
    notification.on('failed', release);
    notification.show();
    return { shown: true };
}

module.exports = { showNotification };
