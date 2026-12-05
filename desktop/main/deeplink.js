// GLaDOS Desktop - 深链接协议（DSK-13/26，D7）
//
// 支持：
//   glados://approval/<id>   审批请求直达
//   glados://session/<id>    会话直达
//   glados://task/<id>       任务直达（任务页）
//   glados://open/<page>     打开某个一级页面（chat|tasks|workspace|capabilities|settings）
//   glados://file/<file>     通过桌面壳打开本机 file:// 文件地址
//
// 关键点：
//   - 协议事件必须在 app ready 之前就监听，否则 macOS 冷启动时的 open-url 会丢；
//     因此 initDeepLink() 在主进程模块顶层调用，链接先入队，等渲染进程 ready 后 flush。
//   - 任何网页都能构造 glados:// 链接，所以只转发「格式合法」的链接，参数限定安全字符集。

const { app } = require('electron');

const PROTOCOL = 'glados';
const KINDS = new Set(['approval', 'session', 'task', 'open', 'file']);
const PAGES = new Set(['chat', 'tasks', 'workspace', 'capabilities', 'settings']);
const PARAM_RE = /^[A-Za-z0-9][A-Za-z0-9._:\-]{0,127}$/;

/**
 * 解析并校验 glados://<kind>/<param>。非法返回 null。
 * 例：glados://approval/abc-123 → { kind: 'approval', param: 'abc-123', url: 'glados://approval/abc-123' }
 */
function parseDeepLink(url) {
    if (typeof url !== 'string' || url.length > 8192) return null;
    const match = /^glados:\/\/([a-z]+)\/([^/?#]+)\/?(?:[?#].*)?$/.exec(url.trim());
    if (!match) return null;
    const kind = match[1];
    let param;
    try {
        param = decodeURIComponent(match[2]);
    } catch (_) {
        return null;
    }
    if (!KINDS.has(kind)) return null;
    if (kind === 'file') {
        try {
            const fileUrl = new URL(param);
            if (fileUrl.protocol !== 'file:' || (fileUrl.hostname && fileUrl.hostname !== 'localhost')) return null;
        } catch (_) {
            return null;
        }
    } else {
        if (!PARAM_RE.test(param)) return null;
        if (kind === 'open' && !PAGES.has(param)) return null;
    }
    return { kind, param, url: `${PROTOCOL}://${kind}/${encodeURIComponent(param)}` };
}

function findDeepLink(argv) {
    return (argv || []).find((a) => typeof a === 'string' && a.startsWith(`${PROTOCOL}://`)) || null;
}

let pending = [];
let ready = false;
let deliver = null;

function enqueueOrDeliver(url) {
    const parsed = parseDeepLink(url);
    if (!parsed) {
        console.warn('[deeplink] 忽略非法链接:', String(url).slice(0, 120));
        return;
    }
    if (ready && deliver) deliver(parsed);
    else pending.push(parsed);
}

/**
 * 在主进程顶层调用（app ready 之前）。
 * Windows/Linux 冷启动时链接在 process.argv 里；macOS 走 open-url。
 */
function initDeepLink() {
    if (process.defaultApp && process.argv.length >= 2) {
        // 开发模式（electron .）：协议处理器需带上入口脚本路径
        app.setAsDefaultProtocolClient(PROTOCOL, process.execPath, [require('path').resolve(process.argv[1])]);
    } else {
        app.setAsDefaultProtocolClient(PROTOCOL);
    }
    app.on('open-url', (event, url) => {
        event.preventDefault();
        enqueueOrDeliver(url);
    });
    const cold = findDeepLink(process.argv);
    if (cold) enqueueOrDeliver(cold);
}

/** 渲染进程就绪后设置投递函数并冲刷积压的链接 */
function setDeepLinkReady(deliverFn) {
    deliver = deliverFn;
    ready = true;
    const queued = pending;
    pending = [];
    queued.forEach((p) => deliverFn(p));
}

/** 渲染进程被销毁/切换到登录页时回到排队模式 */
function setDeepLinkNotReady() {
    ready = false;
}

module.exports = {
    initDeepLink, setDeepLinkReady, setDeepLinkNotReady, enqueueOrDeliver, parseDeepLink, findDeepLink, PROTOCOL,
};
