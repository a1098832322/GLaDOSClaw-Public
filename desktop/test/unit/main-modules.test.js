// 主进程纯逻辑单测（不依赖 Electron 运行时）：偏好校验、深链接解析、API 代理 URL 白名单、网关端口语义。
const test = require('node:test');
const assert = require('node:assert/strict');
const fs = require('fs');
const os = require('os');
const path = require('path');

function withEnv(env, fn) {
    const saved = {};
    for (const k of Object.keys(env)) { saved[k] = process.env[k]; process.env[k] = env[k]; }
    try { return fn(); } finally {
        for (const k of Object.keys(env)) { if (saved[k] === undefined) delete process.env[k]; else process.env[k] = saved[k]; }
    }
}

test('parseDeepLink：只接受合法类型与参数', () => {
    const { parseDeepLink } = require('../../main/deeplink');
    assert.deepEqual(parseDeepLink('glados://approval/abc-123'), { kind: 'approval', param: 'abc-123', url: 'glados://approval/abc-123' });
    assert.equal(parseDeepLink('glados://session/web%3Aabc').param, 'web:abc');
    assert.equal(parseDeepLink('glados://open/tasks').param, 'tasks');
    const file = parseDeepLink('glados://file/' + encodeURIComponent('file:///tmp/answer%20page.html'));
    assert.equal(file.kind, 'file');
    assert.equal(file.param, 'file:///tmp/answer%20page.html');
    assert.equal(parseDeepLink('glados://file/' + encodeURIComponent('https://example.com/a.html')), null, '文件协议只允许本机 file URL');
    assert.equal(parseDeepLink('glados://open/evil'), null, '未知页面');
    assert.equal(parseDeepLink('glados://shell/rm'), null, '未知类型');
    assert.equal(parseDeepLink('glados://approval/../../etc'), null, '路径穿越');
    assert.equal(parseDeepLink('glados://approval/'), null);
    assert.equal(parseDeepLink('https://example.com/approval/1'), null);
    assert.equal(parseDeepLink('glados://approval/' + 'a'.repeat(200)), null, '过长参数');
    assert.equal(parseDeepLink('glados://approval/a b'), null, '空白字符');
    assert.equal(parseDeepLink(null), null);
});

test('findDeepLink：从 argv 里找协议链接', () => {
    const { findDeepLink } = require('../../main/deeplink');
    assert.equal(findDeepLink(['electron', '.', 'glados://task/1']), 'glados://task/1');
    assert.equal(findDeepLink(['electron', '.']), null);
});

test('resolveGatewayUrl：拒绝一切非网关路径（含 @/协议相对/反斜杠绕过）', () => {
    withEnv({ GLADOS_GATEWAY_PORT: '10086', GLADOS_DESKTOP_HOME: fs.mkdtempSync(path.join(os.tmpdir(), 'gw-')) }, () => {
        const { resolveGatewayUrl } = require('../../main/api-proxy');
        assert.equal(resolveGatewayUrl('/api/models').href, 'http://127.0.0.1:10087/api/models');
        assert.equal(resolveGatewayUrl('/api/chat?a=1&b=2').search, '?a=1&b=2');
        for (const bad of ['http://127.0.0.1:10087/api', '//evil.com/x', '/\\evil.com', 'api/models', '@evil.com', '', null, undefined, 42, '/..//..//x@evil.com']) {
            const r = resolveGatewayUrl(bad);
            if (r) assert.equal(r.origin, 'http://127.0.0.1:10087', `意外放行 ${bad}`);
            else assert.equal(r, null);
        }
        assert.equal(resolveGatewayUrl('http://127.0.0.1:10087@evil.com/'), null);
    });
});

test('getGateway：API 端口 = gateway.port + 1；环境变量 > config.json > 默认', () => {
    const home = fs.mkdtempSync(path.join(os.tmpdir(), 'gw-'));
    fs.mkdirSync(path.join(home, '.glados'));
    withEnv({ GLADOS_DESKTOP_HOME: home }, () => {
        delete process.env.GLADOS_GATEWAY_PORT;
        const { getGateway } = require('../../main/gateway');
        assert.equal(getGateway().port, 10087, '无配置走默认');
        fs.writeFileSync(path.join(home, '.glados', 'config.json'), JSON.stringify({ gateway: { port: 20000, host: '0.0.0.0' } }));
        const g = getGateway();
        assert.equal(g.port, 20001);
        assert.equal(g.webhookPort, 20000);
        assert.equal(g.host, '127.0.0.1', '监听地址 0.0.0.0 时仍连回环');
        process.env.GLADOS_GATEWAY_PORT = '30000';
        assert.equal(getGateway().port, 30001);
        fs.writeFileSync(path.join(home, '.glados', 'config.json'), '{坏json');
        delete process.env.GLADOS_GATEWAY_PORT;
        assert.equal(getGateway().port, 10087, '配置损坏回退默认');
    });
});

test('PrefsStore：默认值、非法字段被忽略、持久化与重载', () => {
    const { PrefsStore, DEFAULTS, isAccelerator } = require('../../main/prefs');
    const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'prefs-'));
    const p = new PrefsStore(dir);
    assert.equal(p.get().closeToTray, true);
    assert.equal(p.get().shortcut, DEFAULTS.shortcut);
    assert.equal(p.get().autoCheckUpdates, false);
    assert.deepEqual(p.get().proxy, DEFAULTS.proxy);
    assert.equal(p.get().defaultWorkspacePath, '');
    p.set({ defaultWorkspacePath: '/tmp/default-workspace' });
    p.set({ theme: 'dark', closeToTray: false, shortcut: 'Alt+Shift+K', autoCheckUpdates: true, notifications: { taskDone: false } });
    p.set({ theme: 'neon', shortcut: 'not an accelerator', autoLaunch: 'yes', evil: 1, updateServerUrl: 'javascript:alert(1)' });
    const cur = p.get();
    assert.equal(cur.theme, 'dark');
    assert.equal(cur.closeToTray, false);
    assert.equal(cur.shortcut, 'Alt+Shift+K');
    assert.equal(cur.autoLaunch, false);
    assert.equal(cur.autoCheckUpdates, true);
    assert.equal(cur.updateServerUrl, '');
    assert.equal(cur.defaultWorkspacePath, '/tmp/default-workspace');
    assert.equal(cur.proxy.host, '');
    assert.equal(cur.evil, undefined);
    assert.deepEqual(cur.notifications, { approval: true, question: true, taskDone: false, busyIdle: true });
    const again = new PrefsStore(dir).get();
    assert.equal(again.theme, 'dark');
    assert.equal(again.notifications.taskDone, false);
    p.set({ notifications: { busyIdle: false, question: false } });
    assert.equal(new PrefsStore(dir).get().notifications.busyIdle, false);
    assert.equal(new PrefsStore(dir).get().notifications.question, false);
    fs.writeFileSync(path.join(dir, 'preferences.json'), '{坏');
    assert.equal(new PrefsStore(dir).get().theme, 'system', '损坏文件回退默认');
    assert.ok(isAccelerator('CommandOrControl+Shift+G'));
    assert.ok(!isAccelerator('G'));
    assert.ok(!isAccelerator('Ctrl+'));
});

test('PrefsStore：代理配置只保留非敏感字段并支持局部合并', () => {
    const { PrefsStore } = require('../../main/prefs');
    const p = new PrefsStore(fs.mkdtempSync(path.join(os.tmpdir(), 'prefs-proxy-')));
    p.set({ proxy: { enabled: true, type: 'socks5', host: '127.0.0.1', port: 1080, passwordSet: true } });
    const proxy = p.get().proxy;
    assert.deepEqual(proxy, {
        enabled: true, type: 'socks5', host: '127.0.0.1', port: 1080,
        username: '', passwordSet: true, noProxy: 'localhost,127.0.0.1,::1',
    });
    assert.equal(Object.prototype.hasOwnProperty.call(proxy, 'password'), false, '不应保存密码原文');
    p.set({ proxy: { noProxy: 'localhost,example.com' } });
    assert.equal(p.get().proxy.host, '127.0.0.1');
    assert.equal(p.get().proxy.noProxy, 'localhost,example.com');
});

test('PrefsStore：updateServerUrl 仅接受 http(s)', () => {
    const { PrefsStore } = require('../../main/prefs');
    const p = new PrefsStore(fs.mkdtempSync(path.join(os.tmpdir(), 'prefs-')));
    p.set({ updateServerUrl: 'https://updates.example.com/glados' });
    assert.equal(p.get().updateServerUrl, 'https://updates.example.com/glados');
    p.set({ updateServerUrl: '' });
    assert.equal(p.get().updateServerUrl, '');
});

test('Desktop 文件预览按类型选择 Electron 内预览或系统打开', () => {
    const { isHtmlFile, previewKind } = require('../../main/file-preview');
    assert.equal(isHtmlFile('/tmp/项目概览.html'), true);
    assert.equal(isHtmlFile('/tmp/项目概览.HTM'), true);
    assert.equal(previewKind('/tmp/项目概览.pdf'), 'pdf');
    assert.equal(previewKind('/tmp/截图.WebP'), 'image');
    assert.equal(previewKind('/tmp/报告.MD'), 'markdown');
    assert.equal(previewKind('/tmp/日志.jsonl'), 'text');
    assert.equal(previewKind('/tmp/压缩包.zip'), 'system');
    assert.equal(previewKind('/tmp/项目概览'), 'system');
});

test('Desktop 文件预览：macOS 全屏主窗口使用独立标准标题栏', () => {
    const { previewWindowOptions } = require('../../main/preview-window');
    const owner = {
        isDestroyed: () => false,
        isFullScreen: () => true,
    };
    const result = previewWindowOptions({
        ownerWindow: owner,
        platform: 'darwin',
        icon: '/tmp/icon.png',
        title: 'GLaDOS · test.pdf',
        backgroundColor: '#f4f5f7',
        webPreferences: {},
    });
    assert.equal(result.ownerIsFullScreen, true);
    assert.equal(result.options.parent, undefined);
    assert.equal(result.options.titleBarStyle, 'default');
    assert.equal(result.options.frame, true);
    assert.equal(result.options.minimizable, true);
    assert.equal(result.options.closable, true);
    assert.equal(result.options.fullscreenable, false);
});

test('Desktop 文件预览：预览关闭后恢复主窗口可见并聚焦', () => {
    const { restoreOwnerWindow } = require('../../main/preview-window');
    const sent = [];
    let invalidated = false;
    const owner = {
        isDestroyed: () => false,
        isMinimized: () => false,
        isVisible: () => false,
        showCalled: false,
        focusCalled: false,
        show() { this.showCalled = true; },
        focus() { this.focusCalled = true; },
        webContents: {
            isDestroyed: () => false,
            invalidate() { invalidated = true; },
            send(...args) { sent.push(args); },
        },
    };
    restoreOwnerWindow(owner, { visible: true, fullScreen: true });
    assert.equal(owner.showCalled, true);
    assert.equal(owner.focusCalled, true);
    assert.equal(invalidated, true);
    assert.deepEqual(sent, [['window:focus', true]]);
});

test('Desktop 文件预览：全屏预览关闭前清理跨工作区状态', () => {
    const { releasePreviewWindow } = require('../../main/preview-window');
    const calls = [];
    const preview = {
        isDestroyed: () => false,
        setVisibleOnAllWorkspaces(...args) { calls.push(args); },
    };
    releasePreviewWindow(preview, { platform: 'darwin', ownerIsFullScreen: true });
    assert.deepEqual(calls, [[false, { skipTransformProcessType: true }]]);
});

test('客户端日志时间使用本地 yyyy-MM-dd HH:mm:ss 格式', () => {
    const { formatTimestamp } = require('../../main/logger');
    assert.equal(formatTimestamp(new Date(2026, 0, 2, 3, 4, 5)), '2026-01-02 03:04:05');
});

test('日志读取兼容 UTF-8、Windows 历史 GBK/GB18030 及混合日志', () => {
    const { decodeLogBuffer, readTail } = require('../../main/logger');
    const gbk = Buffer.from([0xba, 0xf3, 0xb6, 0xcb, 0xc6, 0xf4, 0xb6, 0xaf, 0xb3, 0xc9, 0xb9, 0xa6]);
    const oldGbkPrefix = Buffer.from([0xbe, 0xc9, 0xc8, 0xd5, 0xd6, 0xbe, 0xa3, 0xba]);
    assert.equal(decodeLogBuffer(Buffer.from('后端启动成功', 'utf8')), '后端启动成功');
    assert.equal(decodeLogBuffer(gbk), '后端启动成功');
    assert.equal(decodeLogBuffer(Buffer.concat([
        oldGbkPrefix, Buffer.from('\n新日志：UTF-8', 'utf8'),
    ])), '旧日志：\n新日志：UTF-8');

    const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'glados-log-'));
    const file = path.join(dir, 'backend.log');
    try {
        fs.writeFileSync(file, Buffer.concat([Buffer.from('历史：\n', 'utf8'), gbk]));
        assert.equal(readTail(file).text, '历史：\n后端启动成功');
    } finally {
        fs.rmSync(dir, { recursive: true, force: true });
    }
});
