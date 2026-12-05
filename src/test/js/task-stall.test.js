// 后台生成任务的静默超时信号测试。
// 重点：阈值边界（30s 提示 / 2min 告警）、非有限值视为正常、
// 无 streamingUpdatedAt 时的本地兜底计时、时长格式化。
'use strict';

const assert = require('assert');
const fs = require('fs');
const path = require('path');
const vm = require('vm');

const jsRoot = path.resolve(__dirname, '..', '..', 'main', 'resources', 'web', 'js');

/** 在干净的 VM 里加载 app-chat.js，只取我们要用的构造器与 prototype 方法。 */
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
    return context.GLaDOSConsole;
}

const GLaDOSConsole = loadAppChat();

// ==================== 阈值常量 ====================

assert.strictEqual(GLaDOSConsole.TASK_STALL_WARN_MS, 30000, 'warn 阈值应为 30 秒');
assert.strictEqual(GLaDOSConsole.TASK_STALL_ALERT_MS, 120000, 'alert 阈值应为 2 分钟');

// ==================== computeTaskStall 边界 ====================

{
    assert.strictEqual(GLaDOSConsole.computeTaskStall(0), 'none', '0 毫秒 = 无静默');
    assert.strictEqual(GLaDOSConsole.computeTaskStall(29999), 'none', '29.999s 未达 warn 阈值');
    assert.strictEqual(GLaDOSConsole.computeTaskStall(30000), 'warn', '30s 正好进入 warn');
    assert.strictEqual(GLaDOSConsole.computeTaskStall(60000), 'warn', '60s 仍在 warn');
    assert.strictEqual(GLaDOSConsole.computeTaskStall(119999), 'warn', '119.999s 仍为 warn');
    assert.strictEqual(GLaDOSConsole.computeTaskStall(120000), 'alert', '2 分钟进入 alert');
    assert.strictEqual(GLaDOSConsole.computeTaskStall(300000), 'alert', '5 分钟保持 alert');
    assert.strictEqual(GLaDOSConsole.computeTaskStall(Number.NaN), 'none', 'NaN 视为正常');
    assert.strictEqual(GLaDOSConsole.computeTaskStall(undefined), 'none', 'undefined 视为正常');
    assert.strictEqual(GLaDOSConsole.computeTaskStall(-5), 'none', '负值视为正常');
}

// ==================== formatTaskStallDuration ====================

{
    assert.strictEqual(GLaDOSConsole.formatTaskStallDuration(0), '0 秒');
    assert.strictEqual(GLaDOSConsole.formatTaskStallDuration(45000), '45 秒');
    assert.strictEqual(GLaDOSConsole.formatTaskStallDuration(135000), '2 分 15 秒');
    assert.strictEqual(GLaDOSConsole.formatTaskStallDuration(undefined), '0 秒', '非有限值回退为 0');
}

// ==================== computeTaskSilenceMs ====================

{
    const proto = loadAppChat().prototype;
    const inst = Object.create(proto);

    // 后端带 streamingUpdatedAt：直接用它计算，不用本地兜底状态
    const updatedAt = Date.now() - 10000;
    const ms = inst.computeTaskSilenceMs({ streamingUpdatedAt: updatedAt });
    assert.ok(ms >= 9900 && ms <= 10200, `应基于 streamingUpdatedAt 计算，实际 ${ms}ms`);

    // 老后端不带 streamingUpdatedAt：内容/进度变化时重置计时，连续不变时累计
    const first = inst.computeTaskSilenceMs({ streamingContent: 'a', streamingProgress: 'p' });
    assert.ok(first >= 0 && first < 100, `首次无时间戳调用应返回接近 0，实际 ${first}ms`);
    // 模拟时间流逝：把本地记录的活动时间拨回 5 秒前，再查同样的状态
    inst._taskLastActivityAt = Date.now() - 5000;
    const second = inst.computeTaskSilenceMs({ streamingContent: 'a', streamingProgress: 'p' });
    assert.ok(second >= 4990 && second <= 5100, `内容/进度不变时静默时长应累计，实际 ${second}ms`);
    const third = inst.computeTaskSilenceMs({ streamingContent: 'a', streamingProgress: 'q' });
    assert.ok(third >= 0 && third < 100, '进度变化后本地计时应重置');
}

console.log('ALL PASS: task stall detection thresholds and silence computation');
