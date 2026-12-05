// 问询弹窗（ask_user）的渲染与作答收集测试。
// 重点：问询文本可能间接来自被抓取的网页等不可信来源，渲染必须转义。
'use strict';

const assert = require('assert');
const fs = require('fs');
const path = require('path');
const vm = require('vm');

const jsRoot = path.resolve(__dirname, '..', '..', 'main', 'resources', 'web', 'js');

/** 在干净的 VM 里加载 app-chat.js，只取我们用到的 prototype 方法。 */
function loadAppChat(extraGlobals = {}) {
    const source = fs.readFileSync(path.join(jsRoot, 'app-chat.js'), 'utf8');
    const context = vm.createContext({
        console,
        GLaDOSConsole: function GLaDOSConsole() {},
        GLaDOSLogger: { warn() {}, debug() {}, error() {} },
        document: { querySelector: () => null, querySelectorAll: () => [], getElementById: () => null },
        window: {},
        setTimeout,
        clearTimeout,
        setInterval,
        clearInterval,
        ...extraGlobals
    });
    vm.runInContext(source, context, { filename: 'app-chat.js' });
    const proto = context.GLaDOSConsole.prototype;
    // escapeHtml 定义在 app-core.js，这里用等价的转义实现代替，避免加载整个核心模块
    proto.escapeHtml = function (value) {
        return String(value == null ? '' : value)
            .replace(/&/g, '&amp;').replace(/</g, '&lt;').replace(/>/g, '&gt;')
            .replace(/"/g, '&quot;').replace(/'/g, '&#39;');
    };
    return proto;
}

const prototype = loadAppChat();

// ==================== 渲染：转义 ====================

{
    const pending = {
        id: 'q1',
        questions: [{
            header: '<img src=x onerror=alert(1)>',
            question: '<script>alert("xss")</script>',
            multiSelect: false,
            options: [
                { label: '<b>加粗</b>', description: '<iframe src=evil></iframe>' },
                { label: '正常选项', description: '' }
            ]
        }]
    };
    const html = prototype.buildUserQuestionHtml.call(prototype, pending);

    assert.ok(!html.includes('<script>'), '问题文本里的 script 必须被转义');
    assert.ok(!html.includes('<img src=x'), 'header 里的 img 必须被转义');
    assert.ok(!html.includes('<iframe'), '选项说明里的 iframe 必须被转义');
    assert.ok(!html.includes('<b>加粗</b>'), '选项文本里的标签必须被转义');
    assert.ok(html.includes('&lt;script&gt;'), '应以转义实体形式呈现');
}

// ==================== 渲染：结构与多选 ====================

{
    const pending = {
        id: 'q2',
        delegated: true,
        askedBy: 'Worker',
        questions: [
            { header: '看图', question: '怎么进对话？', multiSelect: false, options: [{ label: 'A', description: '甲' }, { label: 'B', description: '' }] },
            { header: '批量', question: '一次几张？', multiSelect: true, options: [{ label: 'C', description: '' }, { label: 'D', description: '' }] }
        ]
    };
    const html = prototype.buildUserQuestionHtml.call(prototype, pending);

    assert.ok(html.includes('type="radio"'), '单选题应为 radio');
    assert.ok(html.includes('type="checkbox"'), '多选题应为 checkbox');
    assert.ok(html.includes('name="uq-0"') && html.includes('name="uq-1"'), '每题应有独立分组');
    assert.ok(html.includes('来自团队成员 <strong>Worker</strong> 的提问'), '应标注提问的团队成员');
    assert.ok(html.includes('value="0"') && html.includes('value="1"'), '选项值用下标，避免属性转义边界问题');

    // 选项 value 必须是下标，不能是文本（否则引号/特殊字符会破坏属性）
    assert.ok(!/value="[^"]*[<>]/.test(html), 'value 中不得出现原始角括号');
}

// ==================== 单题分页 ====================

{
    const html = prototype.buildUserQuestionHtml.call(prototype, {
        id: 'q-paged',
        currentIndex: 1,
        totalQuestions: 3,
        questions: [
            { question: '第一题', multiSelect: false, options: [{ label: 'A' }, { label: 'B' }] },
            { question: '第二题', multiSelect: true, options: [{ label: 'C' }, { label: 'D' }] },
            { question: '第三题', multiSelect: false, options: [{ label: 'E' }, { label: 'F' }] }
        ]
    });
    assert.ok(html.includes('问题 2 / 3'), '分页弹窗应显示当前题号和总题数');
    assert.ok(html.includes('第二题'), '分页弹窗应显示当前题');
    assert.ok(!html.includes('第一题') && !html.includes('第三题'), '分页弹窗不应同时渲染其他题');
}

// ==================== 渲染：无 header / 无描述时不留空壳 ====================

{
    const html = prototype.buildUserQuestionHtml.call(prototype, {
        id: 'q3',
        questions: [{ header: '', question: '问题', multiSelect: false, options: [{ label: 'A', description: '' }, { label: 'B', description: '' }] }]
    });

    assert.ok(!html.includes('user-question-chip'), '没有 header 时不应渲染空标签');
    assert.ok(!html.includes('user-question-option-desc'), '没有描述时不应渲染空说明');
}

// ==================== 作答收集 ====================

{
    // 用一个最小的假 DOM 驱动 collectUserQuestionAnswers
    const checked = {
        'uq-0': [{ value: '1' }],
        'uq-1': [{ value: '0' }, { value: '1' }]
    };
    const otherValues = { '0': ' 补充一句 ', '1': '' };
    const fakeBody = {
        querySelectorAll(selector) {
            const match = /name="uq-(\d+)"\]/.exec(selector);
            if (match) return checked['uq-' + match[1]] || [];
            return [];
        },
        querySelector(selector) {
            const match = /data-other-index="(\d+)"/.exec(selector);
            if (match) {
                const index = match[1];
                return { value: otherValues[index] == null ? '' : otherValues[index] };
            }
            return null;
        }
    };
    const proto = loadAppChat({
        document: { querySelector: (sel) => (sel.includes('user-question-body') ? fakeBody : null) }
    });
    proto.escapeHtml = (v) => String(v == null ? '' : v);

    const pending = {
        id: 'q4',
        questions: [
            { multiSelect: false, options: [{ label: 'A' }, { label: 'B' }] },
            { multiSelect: true, options: [{ label: 'C' }, { label: 'D' }] }
        ]
    };
    const answers = proto.collectUserQuestionAnswers.call(proto, pending);

    assert.strictEqual(answers.length, 2, '应每题产出一条作答');
    assert.deepStrictEqual([...answers[0].selected], ['B'], '单选题应取勾选项');
    assert.strictEqual(answers[0].other, '补充一句', '自由输入应被 trim 后带出');
    assert.deepStrictEqual([...answers[1].selected], ['C', 'D'], '多选题应带上全部勾选项');
}

// ==================== 渲染：不得再宣传"跳过该题" ====================

{
    const html = prototype.buildUserQuestionHtml.call(prototype, {
        id: 'q-hint',
        questions: [{ question: '问题', multiSelect: false, options: [{ label: 'A' }, { label: 'B' }] }]
    });
    assert.ok(!html.includes('跳过该题'), '不再宣传"不选直接跳过"');
    assert.ok(html.includes('请先选择一个选项'), '应提示先作答再继续');
}

// ==================== 未作答判断 ====================

{
    assert.strictEqual(prototype.userQuestionIsAnswered({ selected: [], other: '' }), false, '无勾选无输入 = 未作答');
    assert.strictEqual(prototype.userQuestionIsAnswered({ selected: ['A'], other: '' }), true, '有勾选 = 已作答');
    assert.strictEqual(prototype.userQuestionIsAnswered({ selected: [], other: ' 别的不行 ' }), true, '有自由输入 = 已作答');
    assert.strictEqual(prototype.userQuestionIsAnswered({ selected: [], other: '   ' }), false, '纯空白输入不算作答');
    assert.strictEqual(prototype.firstUnansweredUserQuestion([
        { selected: ['A'], other: '' },
        { selected: [], other: '' },
        { selected: [], other: '补充' }
    ]), 1, '应返回第一个未作答的题');
    assert.strictEqual(prototype.firstUnansweredUserQuestion([
        { selected: ['A'], other: '' },
        { selected: [], other: '补充' }
    ]), null, '全部已作答时返回 null');
}

// ==================== 未作答拦截：不发起提交、给出页面反馈 ====================

(async function () {
    {
        const checked = { 'uq-0': [] };
        const otherValues = { '0': '' };
        const fakeBody = {
            querySelectorAll(selector) {
                const match = /name="uq-(\d+)"\]/.exec(selector);
                if (match) return checked['uq-' + match[1]] || [];
                return [];
            },
            querySelector(selector) {
                const match = /data-other-index="(\d+)"/.exec(selector);
                if (match) return { value: otherValues[match[1]] == null ? '' : otherValues[match[1]] };
                return null;
            }
        };
        const errorEl = { textContent: '', classList: { add() {}, remove() {} } };
        const item = { classList: { add() {}, remove() {} }, querySelector: () => null, scrollIntoView() {} };
        const proto = loadAppChat({
            document: {
                querySelector(sel) {
                    if (sel.includes('user-question-body')) return fakeBody;
                    if (sel.includes('user-question-error')) return errorEl;
                    if (sel.includes('user-question-item')) return item;
                    return null;
                },
                getElementById: () => null
            }
        });
        proto.escapeHtml = (v) => String(v == null ? '' : v);
        let posted = 0;
        proto.postUserQuestionAnswers = async () => { posted++; return { ok: true }; };

        const pending = {
            id: 'q-block', currentIndex: 0, totalQuestions: 1,
            questions: [{ multiSelect: false, options: [{ label: 'A' }, { label: 'B' }] }]
        };
        const result = await proto.submitUserQuestion.call(proto, pending);
        assert.strictEqual(result, false, '未作答时应保持弹窗打开');
        assert.strictEqual(posted, 0, '未作答时不应发起提交');
        assert.ok(errorEl.textContent.length > 0, '应给出未作答的页面反馈');
    }

    {
        // 已作答（勾选了选项）：正常发起提交
        const checked = { 'uq-0': [{ value: '0' }] };
        const fakeBody = {
            querySelectorAll(selector) {
                const match = /name="uq-(\d+)"\]/.exec(selector);
                if (match) return checked['uq-' + match[1]] || [];
                return [];
            },
            querySelector(selector) {
                const match = /data-other-index="(\d+)"/.exec(selector);
                if (match) return { value: '' };
                return null;
            }
        };
        const proto = loadAppChat({
            document: { querySelector: (sel) => (sel.includes('user-question-body') ? fakeBody : null), getElementById: () => null }
        });
        proto.escapeHtml = (v) => String(v == null ? '' : v);
        let postedBody = null;
        proto.postUserQuestionAnswers = async (id, body) => {
            postedBody = body;
            // 分页提交通常携带 accepted，与后端 UserQuestionHandler 的响应一致
            return { ok: true, accepted: true, completed: true };
        };

        const pending = {
            id: 'q-ok', currentIndex: 0, totalQuestions: 1,
            questions: [{ multiSelect: false, options: [{ label: 'A' }, { label: 'B' }] }]
        };
        const result = await proto.submitUserQuestion.call(proto, pending);
        assert.strictEqual(result, true, '已作答时应正常提交并关闭');
        assert.ok(postedBody && postedBody.selected && postedBody.selected.length === 1, '应带上勾选的选项');
    }

    {
        // 分页推进到第 2 题（currentIndex=1）：应提交当前题的作答，而不是第 1 题的
        const checked = { 'uq-1': [{ value: '0' }] };
        const fakeBody = {
            querySelectorAll(selector) {
                const match = /name="uq-(\d+)"\]/.exec(selector);
                if (match) return checked['uq-' + match[1]] || [];
                return [];
            },
            querySelector(selector) {
                const match = /data-other-index="(\d+)"/.exec(selector);
                if (match) return { value: '' };
                return null;
            }
        };
        const proto = loadAppChat({
            document: { querySelector: (sel) => (sel.includes('user-question-body') ? fakeBody : null), getElementById: () => null }
        });
        proto.escapeHtml = (v) => String(v == null ? '' : v);
        let postedBody = null;
        proto.postUserQuestionAnswers = async (id, body) => {
            postedBody = body;
            return { ok: true, accepted: true, completed: true };
        };

        const pending = {
            id: 'q-paged-adv', currentIndex: 1, totalQuestions: 2,
            questions: [
                { multiSelect: false, options: [{ label: 'Q0A' }, { label: 'Q0B' }] },
                { multiSelect: false, options: [{ label: 'Q1A' }, { label: 'Q1B' }] }
            ]
        };
        const result = await proto.submitUserQuestion.call(proto, pending);
        assert.strictEqual(result, true, '第 2 题已作答时应正常提交');
        assert.deepStrictEqual([...postedBody.selected], ['Q1A'], '应提交当前题（第 2 题）的作答，而非第 1 题');
    }

    console.log('ALL PASS: user question modal rendering, escaping, answer collection and required-answer guard');
})().catch((error) => { console.error(error); process.exit(1); });

// ==================== 越界下标不得越界访问 ====================

{
    const fakeBody = {
        querySelectorAll: () => [{ value: '99' }],
        querySelector: () => null
    };
    const proto = loadAppChat({
        document: { querySelector: (sel) => (sel.includes('user-question-body') ? fakeBody : null) }
    });
    proto.escapeHtml = (v) => String(v == null ? '' : v);

    const answers = proto.collectUserQuestionAnswers.call(proto, {
        id: 'q5',
        questions: [{ multiSelect: false, options: [{ label: 'A' }] }]
    });

    assert.deepStrictEqual([...answers[0].selected], [], '越界下标应被忽略而不是抛错');
}

// ==================== 轮询竞争与迟到响应（V-06） ====================

/**
 * 造一个只带轮询相关方法的假 console：
 * 弹窗渲染与 POST 都被替换成记录器，测试只关心"什么时候弹了哪一题"。
 */
function makePollingApp(fetchImpl) {
    const proto = loadAppChat();
    const app = Object.create(proto);
    app.shown = [];
    app.fetchCount = 0;
    app.authFetch = function (...args) {
        app.fetchCount++;
        return fetchImpl.apply(null, args);
    };
    app.showUserQuestionDrawer = function (pending) { app.shown.push(pending.id); };
    app.postUserQuestionAnswers = async function () { return { ok: true, status: 200 }; };
    app.clearUserQuestionCountdown = function () {};
    app.hideUserQuestionDrawer = function () { app.closedDrawers = (app.closedDrawers || 0) + 1; };
    app.showToast = function () { app.toasts = (app.toasts || 0) + 1; };
    return app;
}

function okResponse(questions) {
    return { ok: true, status: 200, json: async () => ({ questions }) };
}

(async () => {
    // 上一轮 GET 未回来时不再叠加并发请求：慢网下多个响应会互相覆盖，
    // 用户刚看到的题可能被更早发出、更晚返回的结果替换掉。
    {
        let release;
        const app = makePollingApp(() => new Promise((resolve) => { release = resolve; }));
        const first = app.pollUserQuestions();
        const second = app.pollUserQuestions();
        assert.strictEqual(app.fetchCount, 1, '轮询进行中不得再发第二个 GET');
        release(okResponse([]));
        await first;
        await second;
        assert.deepStrictEqual(app.shown, []);
    }

    // 取消后，取消之前发出的那次 GET 迟到返回，不能把已取消的卡重新弹出来。
    {
        let release;
        const app = makePollingApp(() => new Promise((resolve) => { release = resolve; }));
        const inflight = app.pollUserQuestions();
        app._activeQuestionId = 'q-cancel';
        await app.dismissUserQuestion('q-cancel');
        release(okResponse([{ id: 'q-cancel' }]));
        await inflight;
        assert.deepStrictEqual(app.shown, [], '迟到的轮询结果不得重新弹出已取消的问询');
    }

    // 服务端还没摘掉已取消的问询时，墓碑保证它不会被再次展示。
    {
        const app = makePollingApp(async () => okResponse([{ id: 'q-gone' }]));
        app.rememberCancelledQuestion('q-gone');
        await app.pollUserQuestions();
        assert.deepStrictEqual(app.shown, [], '已取消的问询 ID 不得再次弹窗');
    }

    // 同一轮里换了一题（新的 id）时仍要正常弹出：墓碑不能误伤新问询。
    {
        const app = makePollingApp(async () => okResponse([{ id: 'q-new' }]));
        app.rememberCancelledQuestion('q-old');
        await app.pollUserQuestions();
        assert.deepStrictEqual(app.shown, ['q-new'], '未被取消的新问询必须照常弹出');
    }

    // 401/403：会话已失效，继续轮询只会一直失败，必须停下来。
    for (const status of [401, 403]) {
        const app = makePollingApp(async () => ({ ok: false, status, json: async () => ({}) }));
        app._userQuestionTimer = 4242;
        await app.pollUserQuestions();
        assert.strictEqual(app._userQuestionTimer, null, `${status} 必须停止问询轮询`);
        assert.deepStrictEqual(app.shown, []);
    }

    // 离开聊天页（stopUserQuestionPolling）后，在途响应同样不得再弹窗。
    {
        let release;
        const app = makePollingApp(() => new Promise((resolve) => { release = resolve; }));
        app._userQuestionTimer = 4242;
        const inflight = app.pollUserQuestions();
        app.stopUserQuestionPolling();
        release(okResponse([{ id: 'q-late' }]));
        await inflight;
        assert.deepStrictEqual(app.shown, [], '离页后到达的轮询结果不得弹窗');
    }

    // 墓碑有界：长时间会话里不会无限增长。
    {
        const app = makePollingApp(async () => okResponse([]));
        for (let i = 0; i < 40; i++) app.rememberCancelledQuestion('q-' + i);
        assert.ok(app._userQuestionCancelledIds.size <= 20,
            '已取消问询的墓碑必须有界，实际 ' + app._userQuestionCancelledIds.size);
    }

    // 抽屉打开期间，同一问询仍在等待：不得重建抽屉（保住用户已选内容与收起状态）。
    {
        const app = makePollingApp(async () => okResponse([{ id: 'q-keep' }]));
        app._activeQuestionId = 'q-keep';
        app._userQuestionPending = { id: 'q-keep' };
        await app.pollUserQuestions();
        assert.deepStrictEqual(app.shown, [], '同一问询仍在等待时不得重建抽屉');
        assert.ok(!app.closedDrawers, '同一问询仍在等待时不得关闭面板');
    }

    // 抽屉打开期间，服务端不再等待该问询（超时移除 / 已在别处处理）：
    // 必须自动关闭并说明原因，且同一次响应里的新问询仍要照常弹出。
    {
        const app = makePollingApp(async () => okResponse([{ id: 'q-newer' }]));
        app._activeQuestionId = 'q-active';
        app._userQuestionPending = { id: 'q-active' };
        await app.pollUserQuestions();
        assert.strictEqual(app.closedDrawers, 1, '服务端不再等待时必须关闭面板');
        assert.strictEqual(app.toasts, 1, '自动关闭必须给出说明反馈');
        assert.deepStrictEqual(app.shown, ['q-newer'], '同一次响应里的新问询必须照常弹出');
    }

    console.log('ALL PASS: user question polling race, tombstones and expiry handling');
})().catch((error) => { console.error(error); process.exit(1); });
