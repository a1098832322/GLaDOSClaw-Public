// Token 信息分母（当前请求上下文：Z / Window）跟随本轮实际模型的单元测试
// 运行方式：node --test src/test/js/token-window-denominator.test.js
//
// 背景（与 N-08 思考档位跟随本轮模型同一思路）：
//   分母此前优先取环境激活模型的窗口缓存（/api/config/model），当本轮在聊天框
//   覆盖了模型（或环境缓存过期）时，分子（本轮实际请求的输入）与分母不是同一个
//   模型，占比会失真。整改后分母优先用事件/消息里记录的 modelContextWindow
//   （后端按本轮实际模型解析），仅旧数据缺窗口时按本轮生效模型回退解析。
'use strict';

const assert = require('assert');
const path = require('path');

// ---- 加载真实前端代码（仅取原型，不触发 DOM）----
global.GLaDOSConsole = function GLaDOSConsole() {};
global.document = {
    createElement: () => ({ className: '', innerHTML: '', style: {}, children: [], appendChild() {}, querySelector() { return null; }, querySelectorAll() { return []; } }),
    querySelector: () => null,
};
require(path.join(__dirname, '..', '..', 'main', 'resources', 'web', 'js', 'app-chat.js'));
require(path.join(__dirname, '..', '..', 'main', 'resources', 'web', 'js', 'app-tokens.js'));

const appendTokenInfo = GLaDOSConsole.prototype.appendTokenInfo;
const resolveChatModelContextWindow = GLaDOSConsole.prototype.resolveChatModelContextWindow;
assert.strictEqual(typeof appendTokenInfo, 'function', 'appendTokenInfo 应从 app-chat.js 暴露');
assert.strictEqual(typeof resolveChatModelContextWindow, 'function', 'resolveChatModelContextWindow 应从 app-chat.js 暴露');
assert.strictEqual(typeof GLaDOSConsole.prototype.formatTokenCount, 'function', 'formatTokenCount 应从 app-tokens.js 暴露');

/** 渲染一条消息的 Token 信息，返回生成的 innerHTML，便于对展示口径做断言。 */
function renderTokenInfo(tokenUsage, state) {
    const created = [];
    global.document.createElement = () => {
        const el = { className: '', innerHTML: '', style: {}, children: [], appendChild() {}, querySelector() { return null; }, querySelectorAll() { return []; } };
        created.push(el);
        return el;
    };
    const messageEl = {
        className: 'message',
        appendChild() {},
        querySelector: () => null,
        querySelectorAll: () => [],
        getAttribute: () => null,
    };
    const console = Object.create(GLaDOSConsole.prototype);
    Object.assign(console, state || {});
    appendTokenInfo.call(console, messageEl, tokenUsage);
    return created.length ? created[created.length - 1].innerHTML : '';
}

const catalog = [
    { name: 'Qwen3.8-27B', maxContextSize: 256000 },
    { name: 'DeepSeek-V4.1-Flash', maxContextSize: 1024000 },
];

// ============================================================
// 用例 1：本轮覆盖模型请求（记录窗口 1M）优先于环境缓存（256K）
// 复现 2.5.x 验收中发现的失真场景：分母曾取环境缓存 256K，把 180.5K
// 的请求显示成 70.53%；按本轮实际模型应为 1M → 17.63%。
// ============================================================
{
    const turnUsage = {
        cumulativePromptTokens: 3386571,
        cumulativeCompletionTokens: 19683,
        cumulativeTotalTokens: 3406254,
        llmCallCount: 20,
        requestPromptTokens: 180546,
        modelContextWindow: 1024000,
        contextSource: 'provider_actual',
        contextWindowSource: 'configured',
    };
    const html = renderTokenInfo(turnUsage, { _activeModelContextWindow: 256000 });
    assert.ok(html.includes('调用 20 次'), '用例 1：应保留调用次数');
    assert.ok(html.includes('180.5K/1M'), '用例 1：分母应跟随本轮记录窗口 1M');
    assert.ok(html.includes('17.63%'), '用例 1：占比应按 1M 计算');
    assert.ok(!html.includes('256K'), '用例 1：不得再用环境缓存的 256K 当分母');
    assert.ok(!html.includes('70.53%'), '用例 1：失真占比不得再出现');
}

// ============================================================
// 用例 2：历史单条消息形态（非 turn 状态）同样跟随记录窗口
// ============================================================
{
    const messageUsage = {
        promptTokens: 180546,
        completionTokens: 1018,
        totalTokens: 181564,
        requestPromptTokens: 180546,
        modelContextWindow: 1024000,
        contextSource: 'provider_actual',
        contextWindowSource: 'configured',
    };
    const html = renderTokenInfo(messageUsage, { _activeModelContextWindow: 256000 });
    assert.ok(html.includes('180.5K/1M'), '用例 2：历史消息分母应跟随该消息记录的窗口');
    assert.ok(html.includes('17.63%'), '用例 2：占比应按记录窗口计算');
}

// ============================================================
// 用例 3：旧数据缺窗口 → 按本轮覆盖模型从模型列表解析（N-08 思路）
// ============================================================
{
    const legacyUsage = {
        cumulativePromptTokens: 120000,
        cumulativeCompletionTokens: 900,
        cumulativeTotalTokens: 120900,
        llmCallCount: 3,
        requestPromptTokens: 50000,
        modelContextWindow: 0,
        contextSource: 'unknown',
        contextWindowSource: 'fallback',
    };
    const state = {
        _chatModelSelection: { model: 'Qwen3.8-27B' },
        currentActiveModel: 'DeepSeek-V4.1-Flash',
        _chatModelCatalog: catalog,
        _activeModelContextWindow: 0,
    };
    const html = renderTokenInfo(legacyUsage, state);
    assert.ok(html.includes('50K/256K'), '用例 3：分母应取本轮覆盖模型的配置窗口');
    assert.ok(html.includes('19.53%'), '用例 3：占比应按覆盖模型窗口计算');
    assert.strictEqual(resolveChatModelContextWindow.call(Object.assign(Object.create(GLaDOSConsole.prototype), state)), 256000,
        '用例 3：解析函数应返回覆盖模型窗口');
}

// ============================================================
// 用例 4：旧数据缺窗口、无覆盖 → 环境默认模型窗口优先于过期缓存
// ============================================================
{
    const legacyUsage = {
        cumulativePromptTokens: 120000,
        cumulativeCompletionTokens: 900,
        cumulativeTotalTokens: 120900,
        llmCallCount: 3,
        requestPromptTokens: 50000,
        modelContextWindow: 0,
    };
    const state = {
        _chatModelSelection: null,
        currentActiveModel: 'DeepSeek-V4.1-Flash',
        _chatModelCatalog: catalog,
        _activeModelContextWindow: 256000,
    };
    const html = renderTokenInfo(legacyUsage, state);
    assert.ok(html.includes('50K/1M'), '用例 4：无覆盖时分母应取环境默认模型的配置窗口');
    assert.ok(!html.includes('256K'), '用例 4：过期的环境缓存不得抢在模型列表之前');
}

// ============================================================
// 用例 5：模型列表解析不到 → 回退环境激活模型缓存
// ============================================================
{
    const state = {
        _chatModelSelection: { model: 'Ghost-Model' },
        currentActiveModel: 'Ghost-Model',
        _chatModelCatalog: catalog,
        _activeModelContextWindow: 200000,
    };
    assert.strictEqual(resolveChatModelContextWindow.call(Object.assign(Object.create(GLaDOSConsole.prototype), state)),
        200000, '用例 5：目录缺失时应回退环境激活模型缓存');
}

// ============================================================
// 用例 6：完全解析不到窗口 → 明确显示"暂无 Provider 统计"，不伪造占比
// ============================================================
{
    const legacyUsage = {
        cumulativePromptTokens: 120000,
        cumulativeCompletionTokens: 900,
        cumulativeTotalTokens: 120900,
        llmCallCount: 3,
        requestPromptTokens: 50000,
        modelContextWindow: 0,
    };
    const html = renderTokenInfo(legacyUsage, {
        _chatModelCatalog: [],
        _activeModelContextWindow: 0,
    });
    assert.ok(html.includes('当前请求上下文：暂无 Provider 统计'), '用例 6：解析不到窗口应显示占位文案');
    assert.ok(!html.includes('%'), '用例 6：不得伪造 0% 占比');
}

console.log('token-window-denominator: 6 用例全部通过');
