// mergeTokenUsage 最小单元测试（纯函数，无 DOM 依赖，Node assert）
// 运行方式：node src/test/js/mergeTokenUsage.test.js
//
// 覆盖整改方案 9.5 的用例 A / B / C：
//   A. 三次单次 usage 合并为一轮累计
//   B. 旧历史字段缺失（无 requestPromptTokens / contextSource）
//   C. 中间没有 usage 的 assistant 片段
'use strict';

const assert = require('assert');
const path = require('path');

// ---- 加载真实前端原型代码（仅取原型，不触发 DOM）----
global.GLaDOSConsole = function GLaDOSConsole() {};
global.document = {
    createElement: () => ({ className: '', innerHTML: '', style: {}, children: [], appendChild() {}, querySelector() { return null; }, querySelectorAll() { return []; } }),
    querySelector: () => null,
};
require(path.join(__dirname, '..', '..', 'main', 'resources', 'web', 'js', 'app-chat.js'));

const mergeTokenUsage = GLaDOSConsole.prototype.mergeTokenUsage;
assert.strictEqual(typeof mergeTokenUsage, 'function', 'mergeTokenUsage 应从 app-chat.js 暴露');

// ============================================================
// 用例 A：三次单次 usage 合并为一轮累计
// ============================================================
{
    const inputs = [
        { promptTokens: 20000, completionTokens: 300, totalTokens: 20300,
          requestPromptTokens: 20000, modelContextWindow: 1000000, contextSource: 'provider_actual' },
        { promptTokens: 45000, completionTokens: 200, totalTokens: 45200,
          requestPromptTokens: 45000, modelContextWindow: 1000000, contextSource: 'provider_actual' },
        { promptTokens: 60000, completionTokens: 150, totalTokens: 60150,
          requestPromptTokens: 60000, modelContextWindow: 1000000, contextSource: 'provider_actual' },
    ];
    const expected = {
        cumulativePromptTokens: 125000,
        cumulativeCompletionTokens: 650,
        cumulativeTotalTokens: 125650,
        llmCallCount: 3,
        requestPromptTokens: 60000,
        modelContextWindow: 1000000,
        contextSource: 'provider_actual',
        contextWindowSource: 'fallback',
    };

    let turn = null;
    for (const u of inputs) turn = mergeTokenUsage(turn, u);
    assert.deepStrictEqual(turn, expected, '用例 A：三次 usage 应聚合为整轮累计');
}

// ============================================================
// 用例 B：旧历史字段缺失（无 requestPromptTokens / contextSource）
// ============================================================
{
    const b1 = mergeTokenUsage(null, { promptTokens: 1000, completionTokens: 100, totalTokens: 1100 });
    assert.strictEqual(b1.requestPromptTokens, 1000, '用例 B：requestPromptTokens 应回退为 promptTokens');
    assert.strictEqual(b1.contextSource, 'unknown', '用例 B：contextSource 缺失应降级 unknown');
    assert.strictEqual(b1.contextWindowSource, 'fallback', '用例 B：窗口来源缺失应降级 fallback');
    assert.strictEqual(b1.llmCallCount, 1, '用例 B：首条算一次调用');
    assert.strictEqual(b1.cumulativePromptTokens, 1000);

    // 缺失字段的后续 usage 不抛异常、不破坏累计
    const b2 = mergeTokenUsage(b1, { promptTokens: 500, completionTokens: 50, totalTokens: 550 });
    assert.strictEqual(b2.llmCallCount, 2, '用例 B：累计调用次数');
    assert.strictEqual(b2.cumulativePromptTokens, 1500, '用例 B：累计输入正确');
    assert.strictEqual(b2.requestPromptTokens, 500, '用例 B：当前请求上下文取最后一次');
    assert.doesNotThrow(() => JSON.stringify(b2), '用例 B：可正常序列化，无异常');
}

// ============================================================
// 用例 C：中间没有 usage 的 assistant 片段（tokenUsage = null）
// ============================================================
{
    const c1 = mergeTokenUsage(null, {
        promptTokens: 20000, completionTokens: 300, totalTokens: 20300,
        requestPromptTokens: 20000, modelContextWindow: 1000000, contextSource: 'provider_actual',
    });
    const cAfterNull = mergeTokenUsage(c1, null);
    assert.strictEqual(cAfterNull.llmCallCount, 1, '用例 C：null usage 不增加调用次数');
    assert.strictEqual(cAfterNull.cumulativePromptTokens, 20000, '用例 C：null usage 不清空累计输入');
    assert.strictEqual(cAfterNull.requestPromptTokens, 20000, '用例 C：null usage 不清空前一次当前请求上下文');

    const c2 = mergeTokenUsage(cAfterNull, {
        promptTokens: 45000, completionTokens: 200, totalTokens: 45200,
        requestPromptTokens: 45000, modelContextWindow: 1000000, contextSource: 'provider_actual',
    });
    assert.strictEqual(c2.llmCallCount, 2, '用例 C：null 之后的有效 usage 继续累计调用次数');
    assert.strictEqual(c2.cumulativePromptTokens, 65000, '用例 C：累计输入继续累加');
    assert.strictEqual(c2.requestPromptTokens, 45000, '用例 C：当前请求上下文取最后一次有效 usage');
}

// ============================================================
// 用例 D：上下文窗口来源透传（配置值优先于旧回退值）
// ============================================================
{
    const d1 = mergeTokenUsage(null, {
        promptTokens: 100, completionTokens: 10, totalTokens: 110,
        contextWindowSource: 'configured',
    });
    const d2 = mergeTokenUsage(d1, {
        promptTokens: 120, completionTokens: 20, totalTokens: 140,
    });
    assert.strictEqual(d2.contextWindowSource, 'configured', '用例 D：缺失字段不可覆盖已知窗口来源');
}

console.log('ALL PASS: 用例 A（三次合并）/ B（旧历史缺字段）/ C（中间 null usage）/ D（窗口来源）');
