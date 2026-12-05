// 跨运行模式剪贴板：desktop 优先走 Electron 主进程，浏览器预览/测试回退到 Web API 或 execCommand。
(function () {
    const Desk = window.Desk || (window.Desk = {});

    function fallback(text) {
        if (navigator.clipboard && typeof navigator.clipboard.writeText === 'function') {
            return navigator.clipboard.writeText(text);
        }
        const ta = document.createElement('textarea');
        ta.value = text;
        ta.setAttribute('readonly', '');
        ta.style.cssText = 'position:fixed;left:-9999px;top:0;opacity:0;pointer-events:none;';
        document.body.appendChild(ta);
        ta.focus();
        ta.select();
        let copied = false;
        try { copied = document.execCommand('copy'); } catch (_) { /* 浏览器拒绝时由调用方提示 */ }
        ta.remove();
        if (!copied) throw new Error('剪贴板写入失败');
    }

    async function writeText(value) {
        const text = String(value == null ? '' : value);
        const bridge = window.glaDOS;
        if (bridge && typeof bridge.writeClipboardText === 'function') {
            const result = await bridge.writeClipboardText(text);
            if (result && result.ok === false) throw new Error(result.error || '剪贴板写入失败');
            return result;
        }
        return fallback(text);
    }

    Desk.clipboard = { writeText };
})();
