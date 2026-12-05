// GLaDOS Desktop - 目录选择器
//
// 所有平台统一走 Electron 原生 dialog.showOpenDialog：
// - Windows 过去 spawn 一个隐藏的 powershell.exe 调 WinForms FolderBrowserDialog，
//   那个控件在 UI 线程同步枚举整棵目录树，OneDrive/网络盘/巨型目录下会卡数分钟，
//   而主进程又在 await 这个子进程，于是一个卡死的对话框把整个 GLaDOS 悬死
//   （需求：Windows 工作空间选择器卡死，2026-11-13）。
// - 原生 Common Item Dialog 是异步 IPC，主进程不阻塞；即使对话框自己在大目录上慢，
//   用户还能关掉它，GLaDOS 主进程不会被拖住。
// 大目录的兜底是渲染层的应用内选择器（DirPicker），这里只负责在长时间无响应时提示切换。

/** Windows 原生对话框超过该时长仍未返回时，提示改用应用内「浏览」。 */
const SLOW_HINT_MS = 30000;

const PICK_METHODS = new Set(['native', 'browse', 'manual']);

/**
 * 审计日志：每次目录选择记录方式、耗时、是否兜底（需求 §3.4，写进 shell.log，不进模型上下文）。
 * 渲染层经 IPC 上报 browse / manual，native 由本模块自己记。
 */
function logDirectoryPick(entry) {
    const method = entry && PICK_METHODS.has(entry.method) ? entry.method : 'unknown';
    const path = entry && typeof entry.path === 'string' ? entry.path.trim() : '';
    const elapsed = entry && Number.isFinite(entry.elapsedMs) ? Math.max(0, Math.round(entry.elapsedMs)) : 0;
    const fallback = entry && entry.fallback ? ' fallback=1' : '';
    console.log(`[dialog] 目录选择 method=${method} ms=${elapsed}${fallback} path=${path || '(未选择)'}`);
}

function nativeDirectoryPicker(showOpenDialog, owner, defaultPath) {
    const options = { properties: ['openDirectory'] };
    // 空字符串不能当 defaultPath 传：Electron 会把它当成"打开当前工作目录"而不是"用系统默认"。
    if (defaultPath) options.defaultPath = String(defaultPath);
    return Promise.resolve(showOpenDialog(owner, options)).then((result) => {
        if (!result || result.canceled) return { ok: true, path: '' };
        return { ok: true, path: (result.filePaths && result.filePaths[0]) || '' };
    });
}

function createDirectoryPicker({
    platform = process.platform,
    showOpenDialog,
    getOwner = () => null,
    slowHintMs = SLOW_HINT_MS,
    onSlow,
    now = Date.now,
} = {}) {
    if (typeof showOpenDialog !== 'function') throw new TypeError('showOpenDialog is required');
    return async function pickDirectory(defaultPath) {
        const started = now();
        let timer = null;
        if (platform === 'win32' && typeof onSlow === 'function' && slowHintMs > 0) {
            timer = setTimeout(() => {
                // 只提示、不改变 IPC 契约：对话框仍在等用户操作，这里不能凭空 resolve 一个空路径，
                // 否则用户之后选中目录也不会被写回。
                try { onSlow({ elapsedMs: now() - started, defaultPath: defaultPath || '' }); } catch (_) { /* 提示失败不影响选择 */ }
            }, slowHintMs);
            if (typeof timer.unref === 'function') timer.unref();
        }
        try {
            const result = await nativeDirectoryPicker(showOpenDialog, getOwner(), defaultPath);
            const elapsedMs = now() - started;
            logDirectoryPick({ method: 'native', path: result.path, elapsedMs, fallback: elapsedMs >= slowHintMs });
            return result;
        } finally {
            if (timer) clearTimeout(timer);
        }
    };
}

module.exports = { createDirectoryPicker, logDirectoryPick, nativeDirectoryPicker, SLOW_HINT_MS };
