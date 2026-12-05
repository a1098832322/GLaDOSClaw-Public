// GLaDOS Desktop - 全局快捷键（DSK-12/27，D8）
//
// 默认 CommandOrControl+Shift+G（macOS 自动映射为 Command+Shift+G），设置页可改，存界面偏好。
// 改键采用「先注册新键、成功后再注销旧键」，失败时旧键保持可用，用户不会因为改错而失去快捷键。

const { globalShortcut } = require('electron');

const DEFAULT_ACCELERATOR = 'CommandOrControl+Shift+G';

let current = null;
let toggleFn = null;

function tryRegister(accelerator) {
    try {
        return globalShortcut.register(accelerator, () => toggleFn && toggleFn());
    } catch (_) {
        return false; // accelerator 非法
    }
}

/**
 * 注册全局快捷键，切换窗口显示/隐藏。
 * @param {string} accelerator 来自偏好；非法或被占用时回退到默认值
 * @param {() => void} toggle 切换回调
 * @returns {{ ok: boolean, accelerator: string|null }}
 */
function registerShortcut(accelerator, toggle) {
    toggleFn = toggle;
    for (const candidate of [accelerator, DEFAULT_ACCELERATOR]) {
        if (candidate && tryRegister(candidate)) {
            current = candidate;
            return { ok: true, accelerator: candidate };
        }
        console.warn('[shortcuts] 全局快捷键注册失败（可能被其他应用占用）:', candidate);
    }
    current = null;
    return { ok: false, accelerator: null };
}

/** 更换快捷键。失败则保持旧键并返回 ok=false */
function changeShortcut(accelerator) {
    if (accelerator === current) return { ok: true, accelerator };
    if (!tryRegister(accelerator)) {
        return { ok: false, accelerator: current, error: '该快捷键无效或已被其他应用占用' };
    }
    if (current) globalShortcut.unregister(current);
    current = accelerator;
    return { ok: true, accelerator };
}

function currentShortcut() {
    return current;
}

/** 注销全部快捷键（退出时调用，避免残留） */
function unregisterAll() {
    globalShortcut.unregisterAll();
    current = null;
}

module.exports = { registerShortcut, changeShortcut, currentShortcut, unregisterAll, DEFAULT_ACCELERATOR };
