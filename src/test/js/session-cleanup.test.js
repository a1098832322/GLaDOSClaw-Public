// 登出 / 会话失效时的浏览器侧收尾（V-03）。
//
// 覆盖三件事：轮询必须停、在途请求与聊天流必须断、会话相关缓存与本地键必须清。
// 顺序也纳入断言——先清数据后断连接的话，迟到响应会往已清空的 DOM 里回写内容。
'use strict';

const assert = require('assert');
const fs = require('fs');
const path = require('path');
const vm = require('vm');

const jsRoot = path.resolve(__dirname, '..', '..', 'main', 'resources', 'web', 'js');

/** 造一个可观测的 localStorage 替身。 */
function makeStorage(seed = {}) {
    const map = new Map(Object.entries(seed));
    return {
        get length() { return map.size; },
        key: (i) => Array.from(map.keys())[i] ?? null,
        getItem: (k) => (map.has(k) ? map.get(k) : null),
        setItem: (k, v) => { map.set(k, String(v)); },
        removeItem: (k) => { map.delete(k); },
        _dump: () => Object.fromEntries(map)
    };
}

/** 在干净的 VM 里加载 app-foundation.js + app-auth.js，取需要的 prototype 方法。 */
function loadModules({ storage, elements }) {
    const context = vm.createContext({
        console,
        GLaDOSConsole: function GLaDOSConsole() {},
        GLaDOSLogger: { warn() {}, debug() {}, error() {} },
        document: {
            body: { classList: { add() {}, remove() {}, toggle() {} } },
            getElementById: (id) => elements[id] ?? null,
            querySelector: () => null,
            querySelectorAll: () => [],
            addEventListener() {},
            removeEventListener() {},
            hidden: false
        },
        window: { setInterval, clearInterval },
        localStorage: storage,
        setTimeout,
        clearTimeout,
        setInterval,
        clearInterval
    });
    for (const file of ['app-foundation.js', 'app-auth.js']) {
        vm.runInContext(fs.readFileSync(path.join(jsRoot, file), 'utf8'), context, { filename: file });
    }
    return context.GLaDOSConsole.prototype;
}

const STORAGE_SEED = {
    glados_chat_session: 'web:user-a-session',
    glados_title_web_userA: '用户A的私密标题',
    glados_rename_web_userA: '重命名',
    glados_star_web_userA: 'true',
    glados_pin_web_userA: 'true',
    glados_appearance: '{"theme":"light"}',
    glados_theme: 'light'
};

function makeApp(overrides = {}) {
    const elements = {
        chatMessages: { innerHTML: '<div class="message">用户A的消息</div>' },
        chatSessionList: { innerHTML: '<div>会话列表</div>' },
        'dynamic-pages-container': { innerHTML: '<div>页面内容</div>' },
        // showLoginOverlay 会操作登录层与用户名输入框
        loginOverlay: { classList: { add() {}, remove() {}, toggle() {} } },
        loginUsername: { focus() {} }
    };
    const storage = makeStorage(STORAGE_SEED);
    const proto = loadModules({ storage, elements });
    const app = Object.create(proto);
    app.allSessions = [{ key: 'web:userA' }];
    app.sessionPreferences = new Map([['web:userA', { starred: true }]]);
    app._securityAuditGroupedGroups = [[{ operationId: 'op-1' }]];
    app._securityAuditDetailEvents = [{ eventType: 'approved' }];
    app.marketplaceSkills = [{ id: 'skill-1' }];
    app._selectedTeamId = 'team-1';
    app.chatSessionId = 'web:user-a-session';
    app.stopCalls = [];
    // 记录轮询停止调用，而不是真的去操作定时器
    app.stopAllPollers = function () { app.stopCalls.push('pollers'); };
    app.cancelAllRequests = function () { app.stopCalls.push('requests'); };
    Object.assign(app, overrides);
    return { app, storage, elements };
}

// ==================== clearSessionState：清理范围 ====================

{
    const { app, storage, elements } = makeApp();
    app.clearSessionState({ wipePageContent: true });

    assert.deepStrictEqual(app.stopCalls, ['pollers', 'requests'],
        '必须先停轮询、再断请求');
    // 注意：vm 里创建的数组属于另一个 realm，deepStrictEqual 会因原型不同而失败，
    // 这里统一比较长度/序列化结果。
    assert.strictEqual(app.allSessions.length, 0, '会话列表必须清空');
    assert.strictEqual(app.sessionPreferences.size, 0, '会话偏好必须清空');
    assert.strictEqual(app._securityAuditGroupedGroups, null, '审计时间线缓存必须清空');
    assert.strictEqual(app._securityAuditDetailEvents, null, '审计详情缓存必须清空');
    assert.strictEqual(app.marketplaceSkills, null, '市场缓存必须清空');
    assert.strictEqual(app._selectedTeamId, null, '选中的团队必须清空');
    assert.strictEqual(app.chatSessionId, 'web:default', '会话标识必须复位');

    for (const id of ['chatMessages', 'chatSessionList', 'dynamic-pages-container']) {
        assert.strictEqual(elements[id].innerHTML, '',
            `${id} 必须清空，否则登录层背后仍能看到上一个用户的数据`);
    }

    const left = storage._dump();
    for (const key of ['glados_chat_session', 'glados_title_web_userA', 'glados_rename_web_userA',
        'glados_star_web_userA', 'glados_pin_web_userA']) {
        assert.ok(!(key in left), `本地键 ${key} 必须清除`);
    }
    // 外观属于设备偏好，不是会话数据：登出不该把用户的主题重置掉。
    assert.strictEqual(left.glados_appearance, '{"theme":"light"}', '外观偏好必须保留');
    assert.strictEqual(left.glados_theme, 'light', '主题偏好必须保留');
}

// ==================== 401 会话失效：清数据但保留页面 DOM ====================

{
    const { app, elements } = makeApp();
    app.handleSessionExpired();

    assert.strictEqual(elements.chatMessages.innerHTML, '', '聊天记录任何情况下都要清掉');
    // 401 是"操作进行中被判定失效"：清空页面容器会连页面自己的失败提示
    // 一起抹掉，用户看不到任何反馈（EC-08 / BOT 通道安全 401 用例）。
    assert.notStrictEqual(elements['dynamic-pages-container'].innerHTML, '',
        '会话失效不得清空页面容器，否则页面无法显示未登录/保存失败状态');
    assert.notStrictEqual(elements.chatSessionList.innerHTML, '',
        '会话失效不得清空列表容器');
    assert.strictEqual(app.allSessions.length, 0, '内存缓存仍要清空');
}

// ==================== 401 会话失效：同一套收尾，且只做一次 ====================

{
    const { app } = makeApp();
    app.handleSessionExpired();
    app.handleSessionExpired();
    app.handleSessionExpired();
    assert.strictEqual(app.stopCalls.filter(c => c === 'pollers').length, 1,
        '并发 401 只应触发一次清理，避免反复遍历存储与请求表');
    assert.strictEqual(app.allSessions.length, 0, '401 也必须清掉会话数据');
}

// ==================== 重新登录后允许再次清理 ====================

{
    const { app } = makeApp();
    app.handleSessionExpired();
    app._sessionCleared = false; // doLogin 成功时会这样复位
    app.allSessions = [{ key: 'web:userB' }];
    app.handleSessionExpired();
    assert.strictEqual(app.allSessions.length, 0, '新会话再次失效时仍要清理');
}

// ==================== cancelAllRequests：断掉守卫请求与聊天流 ====================

{
    const { app } = makeApp();
    // 用真实的 cancelAllRequests（makeApp 里的记录替身只服务于清理范围那组断言）
    delete app.cancelAllRequests;
    let aborted = 0;
    app._requestGuards = new Map([
        ['chat:sessions', { controller: { abort: () => { aborted++; } }, seq: 1 }],
        ['models:list', { controller: { abort: () => { aborted++; } }, seq: 2 }]
    ]);
    app.currentAbortController = { abort: () => { aborted++; } };
    app.cancelGuardedRequest = function (key) {
        const entry = this._requestGuards.get(key);
        if (entry) entry.controller.abort();
        this._requestGuards.delete(key);
    };

    app.cancelAllRequests();

    assert.strictEqual(aborted, 3, '两个守卫请求与聊天流都必须被断开');
    assert.strictEqual(app._requestGuards.size, 0, '取消后请求表必须清空');
    assert.strictEqual(app.currentAbortController, null, '聊天流控制器必须复位');
}

// ==================== stopAllPollers：页面级与常驻轮询都要停 ====================

{
    const { app } = makeApp();
    // 用真实的 stopAllPollers 汇总逻辑
    delete app.stopAllPollers;
    const stopped = [];
    const names = ['stopSecurityApprovalPolling', 'stopUserQuestionPolling', 'stopBotHistoryRefresh',
        'stopTurnStatusRefresh', 'stopTeamChatPolling', 'stopTeamTurnStatusRefresh',
        'stopTeamTaskBoardPolling', 'stopUpdateProgress', 'stopPresence',
        'stopEvolutionReviewBadgeRefresh', '_stopCollabTimer', 'clearUserQuestionCountdown'];
    for (const name of names) app[name] = function () { stopped.push(name); };

    app.stopAllPollers();

    for (const name of names) {
        assert.ok(stopped.includes(name), `${name}() 必须在登出时停止`);
    }
    assert.ok(stopped.includes('stopPresence'), '在线状态轮询必须停止');
    assert.ok(stopped.includes('stopEvolutionReviewBadgeRefresh'), '角标轮询必须停止');
}

// ==================== 单个轮询停止失败不能中断其余清理 ====================

{
    const { app } = makeApp();
    delete app.stopAllPollers;
    app.stopUserQuestionPolling = function () { throw new Error('boom'); };
    app.stopPresence = function () { throw new Error('boom'); };
    let presenceReached = false;
    app.stopTurnStatusRefresh = function () { presenceReached = true; };

    assert.doesNotThrow(() => app.stopAllPollers(), '单个轮询停止失败不应中断整体收尾');
    assert.ok(presenceReached, '一个轮询抛错后仍要继续停其余的');
}

console.log('ALL PASS: logout and session-expiry cleanup (pollers, in-flight requests, caches)');
