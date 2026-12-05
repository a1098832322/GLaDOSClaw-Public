// 本轮执行状态栏的状态转换测试。
// 重点：任务去重、终态优先、轮次归属筛选、空集合与请求失败的区别。
'use strict';

const assert = require('assert');
const fs = require('fs');
const path = require('path');
const vm = require('vm');

const jsRoot = path.resolve(__dirname, '..', '..', 'main', 'resources', 'web', 'js');

const TERMINAL = ['SUCCEEDED', 'FAILED', 'CANCELLED', 'TIMED_OUT', 'REJECTED', 'RECOVERY_REQUIRED'];

/** 在干净的 VM 里加载 app-chat.js（状态映射）与 app-turn-status.js（状态栏）。 */
function loadTurnStatus() {
    const context = vm.createContext({
        console,
        GLaDOSConsole: function GLaDOSConsole() {},
        GLaDOSLogger: { warn() {}, debug() {}, error() {} },
        document: { querySelector: () => null, querySelectorAll: () => [], getElementById: () => null },
        window: { addEventListener() {} },
        localStorage: null,
        navigator: {},
        setTimeout,
        clearTimeout,
        setInterval,
        clearInterval,
        Promise
    });
    vm.runInContext(fs.readFileSync(path.join(jsRoot, 'app-chat.js'), 'utf8'), context, { filename: 'app-chat.js' });
    vm.runInContext(fs.readFileSync(path.join(jsRoot, 'app-turn-status.js'), 'utf8'), context,
        { filename: 'app-turn-status.js' });
    const app = Object.create(context.GLaDOSConsole.prototype);
    app.chatSessionId = 'web:test';
    // localStorage 在测试环境不可用，折叠偏好退回默认值即可。
    app.showToast = () => {};
    return app;
}

function task(overrides) {
    return Object.assign({
        taskId: 'subagent-1',
        label: '任务',
        state: 'RUNNING',
        effectiveMode: 'background',
        rootExecutionId: 'turn-root-1',
        attribution: 'known',
        planId: '',
        planVersion: 0
    }, overrides);
}

async function main() {
    // ==================== 去重与终态优先 ====================

    {
        const app = loadTurnStatus();
        app.mergeTurnStatusTask(task({ taskId: 'a', label: '第一次' }));
        app.mergeTurnStatusTask(task({ taskId: 'a', label: '第二次' }));

        const items = Array.from(app.ensureTurnStatusState().items.values());
        assert.strictEqual(items.length, 1, '同一 taskId 只能聚合成一条');
        assert.strictEqual(items[0].label, '第二次');
    }

    {
        const app = loadTurnStatus();
        app.mergeTurnStatusTask(task({ taskId: 'a', state: 'SUCCEEDED' }));
        app.mergeTurnStatusTask(task({ taskId: 'a', state: 'RUNNING' }));

        const item = app.ensureTurnStatusState().items.get('a');
        assert.strictEqual(item.state, 'SUCCEEDED', '终态一旦产生不得被刷新改回运行中');
    }

    {
        const app = loadTurnStatus();
        app.mergeTurnStatusTask(task({ taskId: 'a', state: 'FAILED' }));
        app.mergeTurnStatusTask(task({ taskId: 'a', state: 'CANCELLED' }));

        assert.strictEqual(app.ensureTurnStatusState().items.get('a').state, 'FAILED',
            '先到的终态优先，不能被后续终态覆盖');
    }

    // ==================== 轮次归属筛选 ====================

    {
        const app = loadTurnStatus();
        app.applyTurnStatusTurn({ hasTurn: true, turnId: 't-1', rootExecutionId: 'turn-root-1', state: 'RUNNING' });
        app.applyTurnStatusTaskSnapshot([
            task({ taskId: 'current', rootExecutionId: 'turn-root-1' }),
            task({ taskId: 'previous', state: 'SUCCEEDED', rootExecutionId: 'turn-root-0' }),
            task({ taskId: 'legacy', rootExecutionId: '', attribution: 'unknown' })
        ]);

        const partition = app.partitionTurnStatusTasks();
        assert.deepStrictEqual(Array.from(partition.current, item => item.taskId), ['current'],
            '只有当前轮次的任务进入本轮列表');
        assert.deepStrictEqual(Array.from(partition.others, item => item.taskId).sort(), ['legacy', 'previous'],
            '其他轮次与归属未知任务不能静默归入当前轮次');
        assert.strictEqual(app.countRunningOutsideTurnStatus(), 1,
            '其他轮次仍在运行的任务只计入“仍在运行”提示');
    }

    {
        const app = loadTurnStatus();
        app.applyTurnStatusTurn({ hasTurn: true, turnId: 't-1', rootExecutionId: 'turn-root-1', state: 'RUNNING' });
        app.mergeTurnStatusTask(task({ taskId: 'current' }));
        app.applyTurnStatusTurn({ hasTurn: true, turnId: 't-2', rootExecutionId: 'turn-root-2', state: 'RUNNING' });

        assert.strictEqual(app.ensureTurnStatusState().items.size, 0, '切换到新轮次时必须清空上一轮展示');
        assert.strictEqual(app.ensureTurnStatusState().turn.turnId, 't-2');
    }

    // ==================== 新轮次：后端尚未开始时不回退显示上一轮 ====================

    {
        const app = loadTurnStatus();
        app.applyTurnStatusTurn({ hasTurn: true, turnId: 't-1', rootExecutionId: 'turn-root-1', state: 'RUNNING' });
        app.mergeTurnStatusTask(task({ taskId: 'current' }));
        app.beginTurnStatusTurn('web:test');

        // 后端还在收尾上一轮：轮询结果仍是旧的 root，不能把上一轮重新显示出来。
        app.applyTurnStatusTurn({ hasTurn: true, turnId: 't-1', rootExecutionId: 'turn-root-1', state: 'RUNNING' });
        assert.strictEqual(app.ensureTurnStatusState().items.size, 0);
        assert.strictEqual(app.ensureTurnStatusState().turn, null);

        // 后端开始新轮次后才接管展示。
        app.applyTurnStatusTurn({ hasTurn: true, turnId: 't-2', rootExecutionId: 'turn-root-2', state: 'RUNNING' });
        assert.strictEqual(app.ensureTurnStatusState().turn.rootExecutionId, 'turn-root-2');
    }

    // ==================== 其他会话的任务不混入 ====================

    {
        const app = loadTurnStatus();
        app.applyTurnStatusTurn({ hasTurn: true, turnId: 't-1', rootExecutionId: 'turn-root-1', state: 'RUNNING' });
        app.applyTurnStatusTaskSnapshot([
            Object.assign(task({ taskId: 'mine', sessionId: 'web:test' }), {}),
            Object.assign(task({ taskId: 'cli', sessionId: 'cli:direct' }), {}),
            Object.assign(task({ taskId: 'other-web', sessionId: 'web:other' }), {})
        ]);

        const state = app.ensureTurnStatusState();
        assert.deepStrictEqual(Array.from(state.allTasks, item => item.taskId), ['mine'],
            '其他会话的任务不得进入当前会话的状态栏');
    }

    // ==================== 终态不可回到运行中 ====================

    {
        const app = loadTurnStatus();
        app.applyTurnStatusTurn({ hasTurn: true, turnId: 't-1', rootExecutionId: 'turn-root-1', state: 'CANCELLED' });
        app.applyTurnStatusTurn({ hasTurn: true, turnId: 't-1', rootExecutionId: 'turn-root-1', state: 'RUNNING' });

        assert.strictEqual(app.ensureTurnStatusState().turn.state, 'CANCELLED');
    }

    // ==================== 空集合与请求失败 ====================

    {
        const app = loadTurnStatus();
        app.applyTurnStatusTurn({ hasTurn: false, state: 'NONE' });
        app.applyTurnStatusTaskSnapshot([]);

        const state = app.ensureTurnStatusState();
        assert.strictEqual(state.items.size, 0);
        assert.strictEqual(state.turn, null, '没有轮次时返回空集合，不是错误');
        assert.strictEqual(state.error, null);
    }

    {
        const app = loadTurnStatus();
        app.applyTurnStatusTurn({ hasTurn: true, turnId: 't-1', rootExecutionId: 'turn-root-1', state: 'RUNNING' });
        app.applyTurnStatusTaskSnapshot([task({ taskId: 'a' })]);

        // 查询失败：保留已知稳定状态，只标记“暂时无法刷新”。
        app.authFetch = async () => ({ ok: false, status: 503, json: async () => ({ error: '服务不可用' }) });
        app.getResponseErrorMessage = async (response, fallback) => fallback;
        await app.refreshTurnStatus();

        const state = app.ensureTurnStatusState();
        assert.strictEqual(state.items.size, 1, '查询失败不能清除已知状态');
        assert.ok(state.error, '查询失败必须与空集合区分');
    }

    {
        const app = loadTurnStatus();
        app.applyTurnStatusTurn({ hasTurn: true, turnId: 't-1', rootExecutionId: 'turn-root-1', state: 'RUNNING' });
        app.applyTurnStatusTaskSnapshot([task({ taskId: 'a' })]);

        app.authFetch = async () => ({ ok: true, status: 200, json: async () => ({ hasTurn: true, turnId: 't-1', rootExecutionId: 'turn-root-1', state: 'RUNNING' }) });
        app.refreshSubagentTasks = async () => {};
        await app.refreshTurnStatus();

        assert.strictEqual(app.ensureTurnStatusState().error, null, '成功刷新后清除刷新异常');
    }

    {
        const app = loadTurnStatus();
        app.applyTurnStatusTurn({ hasTurn: true, turnId: 't-1', rootExecutionId: 'turn-root-1', state: 'RUNNING' });
        app.applyTurnStatusTaskSnapshot([task({ taskId: 'a' })]);

        let call = 0;
        app.authFetch = async () => {
            call += 1;
            if (call === 1) {
                return { ok: true, status: 200, json: async () => ({
                    hasTurn: true, turnId: 't-1', rootExecutionId: 'turn-root-1', state: 'RUNNING'
                }) };
            }
            throw new Error('subagent service unavailable');
        };
        await app.refreshTurnStatus();

        const state = app.ensureTurnStatusState();
        assert.strictEqual(state.items.size, 1, '子代理查询失败不能清除已知状态');
        assert.strictEqual(state.error, '后台任务暂时无法刷新', '子代理查询失败必须进入统一错误态');
    }

    // ==================== 计划进度与分组 ====================

    {
        const app = loadTurnStatus();
        const items = [
            task({ taskId: 'p1-1', state: 'SUCCEEDED', planId: 'plan-a', planVersion: 2 }),
            task({ taskId: 'p1-2', state: 'RUNNING', planId: 'plan-a', planVersion: 2 }),
            task({ taskId: 'p1-3', state: 'FAILED', planId: 'plan-a', planVersion: 2, failureDetail: '依赖不可用' }),
            task({ taskId: 'p2-1', state: 'RUNNING', planId: 'plan-b', planVersion: 1 })
        ];
        const plans = app.buildTurnStatusPlans(items);
        const planA = plans.find(plan => plan.planId === 'plan-a');
        assert.strictEqual(planA.total, 3);
        assert.strictEqual(planA.done, 1);
        assert.strictEqual(planA.blocked, 1, '失败步骤计为阻塞');
        assert.deepStrictEqual(Array.from(planA.blockers), ['依赖不可用']);
        assert.strictEqual(plans.length, 2);
    }

    // ==================== 状态语义映射（非颜色表达） ====================

    // ==================== SSE 与轮询状态一致性 ====================

    {
        const app = loadTurnStatus();
        app.applyTurnStatusTurn({ hasTurn: true, turnId: 't-1', rootExecutionId: 'turn-root-1', state: 'RUNNING' });
        const start = {
            type: 'SUBAGENT_START', taskId: 'stream-1', label: '实时子代理', task: '检查代码',
            rootExecutionId: 'turn-root-1', parentExecutionId: 'root', sessionId: 'subagent:stream-1',
            sequence: 1, eventId: 'event-1', timestamp: 10, state: 'RUNNING', phase: 'starting'
        };
        app.mergeTurnStatusStreamEvent(start);
        app.mergeTurnStatusStreamEvent(Object.assign({}, start));
        app.mergeTurnStatusStreamEvent({
            type: 'SUBAGENT_END', taskId: 'stream-1', result: '完成', success: true,
            rootExecutionId: 'turn-root-1', parentExecutionId: 'root', sessionId: 'subagent:stream-1',
            sequence: 2, eventId: 'event-2', timestamp: 20, state: 'SUCCEEDED', phase: 'completed'
        });

        const item = app.ensureTurnStatusState().items.get('stream-1');
        assert.strictEqual(item.state, 'SUCCEEDED', 'SSE 终态必须进入统一状态存储');
        assert.strictEqual(item.events.length, 2, '重复 SSE 事件不能重复时间线');
        app.mergeTurnStatusStreamEvent({
            type: 'SUBAGENT_CONTENT', taskId: 'stream-1', content: '迟到的运行中事件',
            rootExecutionId: 'turn-root-1', sequence: 3, eventId: 'event-3', state: 'RUNNING', phase: 'model_request'
        });
        assert.strictEqual(app.ensureTurnStatusState().items.get('stream-1').state, 'SUCCEEDED',
            '轮询/SSE 乱序时终态不得回退为运行中');
    }

    {
        const app = loadTurnStatus();
        app.applyTurnStatusTurn({ hasTurn: true, turnId: 't-1', rootExecutionId: 'turn-root-1', state: 'RUNNING' });
        app.mergeTurnStatusStreamEvent({
            type: 'SUBAGENT_START', taskId: 'foreign-stream', label: '其他轮次',
            rootExecutionId: 'turn-root-other', sequence: 1, eventId: 'foreign-1', state: 'RUNNING'
        });
        assert.strictEqual(app.ensureTurnStatusState().items.has('foreign-stream'), false,
            'SSE 事件 root 不匹配时不得混入当前轮次');
    }

    {
        const app = loadTurnStatus();
        TERMINAL.forEach(state => {
            const meta = app.subagentStateMeta(state);
            assert.ok(meta.label && meta.label !== state, `${state} 必须有中文状态文案`);
            assert.ok(meta.icon, `${state} 必须有非颜色图标`);
            assert.strictEqual(meta.terminal, true, `${state} 必须被识别为终态`);
        });
        assert.strictEqual(app.subagentStateMeta('RUNNING').terminal, false);
        assert.strictEqual(app.subagentStateMeta('RECOVERY_REQUIRED').label, '待人工确认');
        assert.strictEqual(app.subagentStateMeta('RECOVERY_REQUIRED').retryable, true,
            '恢复待确认必须走“确认后重试”而非直接重试');
        assert.strictEqual(app.subagentStateMeta('UNKNOWN').label, '状态未知',
            '未知状态不能把原始英文码抛给用户');
    }

    // ==================== 阶段（phase）与状态文案统一 ====================

    {
        const app = loadTurnStatus();
        // 阶段与状态必须同源，同一阶段在主对话卡片与状态栏不能一处中文一处英文。
        for (const phase of ['starting', 'model_request', 'model_response', 'tool_start', 'tool_end', 'completed', 'failed']) {
            const label = app.subagentPhaseLabel(phase);
            assert.ok(label && label !== phase, `${phase} 必须有中文阶段文案，不得回退为原始英文码`);
        }
        // 阶段与状态同义时不重复展示：SUCCEEDED + completed 只显示“已完成”。
        assert.strictEqual(app.subagentStatePhaseText('SUCCEEDED', 'completed'), '已完成');
        // 阶段提供额外信息时合并展示：RUNNING + model_response → “执行中 · 模型已响应”。
        assert.strictEqual(app.subagentStatePhaseText('RUNNING', 'model_response'), '执行中 · 模型已响应');
        // 未知状态也不得拼出英文码。
        assert.strictEqual(app.subagentStatePhaseText('UNKNOWN', ''), '状态未知');
    }


    console.log('ALL PASS: turn status store (dedup, terminal-first, turn attribution, empty vs error)');
}

main().catch(error => {
    console.error(error);
    process.exit(1);
});
