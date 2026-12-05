const { test, expect } = require('@playwright/test');
const { installApiFixtures } = require('./support/console-api-fixtures');

const TURN_ROOT = 'turn-root-fixture';

function subagentTask(overrides = {}) {
    return Object.assign({
        taskId: 'subagent-fixture-1',
        label: '分析项目结构',
        state: 'RUNNING',
        phase: 'executing',
        effectiveMode: 'background',
        rootExecutionId: TURN_ROOT,
        attribution: 'known'
    }, overrides);
}

async function bootChat(page, appearance = { version: 2, colorScheme: 'light', minimalAppearance: false }) {
    await page.addInitScript(value => {
        localStorage.setItem('glados_appearance', JSON.stringify(value));
        localStorage.removeItem('glados_theme');
    }, appearance);
    await installApiFixtures(page);
    await page.goto('/');
    await expect(page.locator('#chatInput')).toBeVisible();
    await expect(page.locator('#turnStatus')).toHaveCount(1);
    await page.waitForFunction(() => typeof window.app?.stopTurnStatusRefresh === 'function');
    // 关掉后台轮询：用例只验证显式刷新后的状态转换，避免轮询与断言竞争。
    await page.evaluate(() => window.app.stopTurnStatusRefresh());
}

async function stubTurn(page, body) {
    await page.route('**/api/turns/current**', route => route.fulfill({
        status: 200, contentType: 'application/json', body: JSON.stringify(body)
    }));
}

async function stubSubagents(page, tasks) {
    await page.route('**/api/subagents**', route => {
        const pathname = new URL(route.request().url()).pathname;
        if (pathname === '/api/subagents') {
            return route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify(tasks) });
        }
        if (pathname.endsWith('/events')) {
            return route.fulfill({ status: 200, contentType: 'application/json', body: '[]' });
        }
        return route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify(tasks[0] || {}) });
    });
}

async function refresh(page) {
    await page.evaluate(() => window.app.refreshTurnStatus());
}

const RUNNING_TURN = { hasTurn: true, turnId: 't-fixture', rootExecutionId: TURN_ROOT, state: 'RUNNING' };

test.describe('主对话本轮执行状态栏', () => {
    test('默认收起为一行摘要，展开后展示本轮计划、子代理与后台任务', async ({ page }) => {
        await bootChat(page);
        await stubTurn(page, RUNNING_TURN);
        await stubSubagents(page, [
            subagentTask({ taskId: 'subagent-sync-1', label: '同步复核', effectiveMode: 'sync', state: 'SUCCEEDED' }),
            subagentTask({ taskId: 'subagent-bg-1', label: '后台整理', planId: 'plan-a', planVersion: 1, state: 'RUNNING' }),
            subagentTask({ taskId: 'subagent-bg-2', label: '后台校验', planId: 'plan-a', planVersion: 1, state: 'FAILED', failureDetail: '依赖不可用' })
        ]);
        await refresh(page);

        const bar = page.locator('#turnStatus');
        await expect(bar).toBeVisible();
        const toggle = page.locator('#turnStatusToggle');
        await expect(toggle).toHaveAttribute('aria-expanded', 'false');
        await expect(toggle).toContainText('计划 0/2');
        await expect(toggle).toContainText('子代理 1');
        await expect(toggle).toContainText('后台任务 2');
        // 存在失败项时必须给出状态提示，不能只显示“执行中”。
        await expect(toggle).toContainText('1 项需处理');

        await toggle.click();
        await expect(toggle).toHaveAttribute('aria-expanded', 'true');
        const panel = page.locator('#turnStatusPanel');
        await expect(panel).toBeVisible();
        await expect(panel).toContainText('计划 0/2');
        await expect(panel).toContainText('后台整理');
        await expect(panel).toContainText('后台校验');
        await expect(panel).toContainText('依赖不可用');
        // 状态不得只靠颜色表达：图标 + 文案同时存在。
        await expect(panel.locator('.turn-status-state').first()).not.toBeEmpty();
    });

    test('状态与阶段文案统一为中文，不混入原始英文码', async ({ page }) => {
        await bootChat(page);
        await stubTurn(page, RUNNING_TURN);
        await stubSubagents(page, [
            subagentTask({ taskId: 'phase-run', label: '阶段运行中', state: 'RUNNING', phase: 'model_response' }),
            subagentTask({ taskId: 'phase-done', label: '阶段已完成', state: 'SUCCEEDED', phase: 'completed' })
        ]);
        await refresh(page);
        await page.locator('#turnStatusToggle').click();

        const panel = page.locator('#turnStatusPanel');
        await expect(panel).toContainText('阶段运行中');
        await expect(panel).toContainText('阶段已完成');
        // 状态文案必须是中文。
        await expect(panel).toContainText('执行中');
        await expect(panel).toContainText('已完成');
        // 阶段提供额外信息时展示中文细分（模型已响应），否则不重复展示。
        await expect(panel).toContainText('模型已响应');
        // 原始英文阶段/状态码不得泄漏到面板。
        await expect(panel).not.toContainText('model_response');
        await expect(panel).not.toContainText('RUNNING');
        await expect(panel).not.toContainText('SUCCEEDED');
    });

    test('同一任务只渲染一次（去重）', async ({ page }) => {
        await bootChat(page);
        await stubTurn(page, RUNNING_TURN);
        await stubSubagents(page, [subagentTask({ taskId: 'dup-1', label: '唯一任务' })]);
        await refresh(page);
        await page.locator('#turnStatusToggle').click();

        await expect(page.locator('#turnStatusPanel').getByText('唯一任务')).toHaveCount(1);
    });

    test('本轮没有任务时状态栏隐藏，不显示加载失败', async ({ page }) => {
        await bootChat(page);
        await stubTurn(page, { schemaVersion: '1', hasTurn: false, state: 'NONE' });
        await stubSubagents(page, []);
        await refresh(page);

        await expect(page.locator('#turnStatus')).toBeHidden();
        await expect(page.locator('#turnStatus')).not.toContainText('加载失败');
        // 输入区不因为空状态栏被撑高。
        await expect(page.locator('#chatInput')).toBeVisible();
    });

    test('查询失败保留已知状态并提供重试入口', async ({ page }) => {
        await bootChat(page);
        await stubTurn(page, RUNNING_TURN);
        await stubSubagents(page, [subagentTask({ taskId: 'keep-1', label: '保留的任务' })]);
        await refresh(page);
        await expect(page.locator('#turnStatus')).toBeVisible();

        // 之后轮次查询失败：已知任务不能被清空，且必须与“空集合”区分。
        await page.route('**/api/turns/current**', route => route.fulfill({
            status: 503, contentType: 'application/json', body: JSON.stringify({ error: '暂时不可用' })
        }));
        await refresh(page);

        const bar = page.locator('#turnStatus');
        await expect(bar).toContainText('刷新失败');
        await page.locator('#turnStatusToggle').click();
        await expect(page.locator('#turnStatusPanel')).toContainText('保留的任务');
        await expect(page.locator('[data-app-action="refresh-turn-status"]')).toBeVisible();
    });

    test('附件上传失败时不提前切换轮次', async ({ page }) => {
        await bootChat(page);
        await stubTurn(page, RUNNING_TURN);
        await stubSubagents(page, [subagentTask({ taskId: 'upload-fail-old', label: '上传失败前的任务' })]);
        await refresh(page);

        await page.route('**/api/upload', route => route.fulfill({
            status: 500, contentType: 'application/json', body: JSON.stringify({ error: '上传服务不可用' })
        }));
        await page.locator('#chatInput').fill('这条消息不应创建新轮次');
        await page.evaluate(() => {
            window.app.pendingFiles = [{
                name: 'failed.txt', type: 'text/plain', data: 'data:text/plain;base64,ZmFpbGVk'
            }];
            return window.app.sendMessage();
        });

        await page.locator('#turnStatusToggle').click();
        await expect(page.locator('#turnStatusPanel')).toContainText('上传失败前的任务');
        await expect(page.locator('#turnStatusPanel')).not.toContainText('本轮暂无可展示的执行项目');
    });

    test('提交新消息后状态栏切换到新轮次，上一轮任务清空', async ({ page }) => {
        await bootChat(page);
        await stubTurn(page, RUNNING_TURN);
        await stubSubagents(page, [subagentTask({ taskId: 'prev-1', label: '上一轮任务' })]);
        await refresh(page);
        await page.locator('#turnStatusToggle').click();
        await expect(page.locator('#turnStatusPanel')).toContainText('上一轮任务');

        // 新一轮以后端记录为准：本地先清空展示，轮询到新 root 后再展示新任务。
        await page.evaluate(() => window.app.beginTurnStatusTurn(window.app.chatSessionId));
        // 展开偏好跨轮次保留，但上一轮的明细不继承。
        await expect(page.locator('#turnStatusPanel')).toBeVisible();
        await expect(page.locator('#turnStatusPanel')).toContainText('本轮暂无可展示的执行项目');
        await expect(page.locator('#turnStatusToggle')).not.toContainText('上一轮任务');

        // 后端开始新轮次后，上一轮任务仍不计入本轮列表，只保留低干扰提示。
        await stubTurn(page, { hasTurn: true, turnId: 't-next', rootExecutionId: 'turn-root-next', state: 'RUNNING' });
        await refresh(page);
        await expect(page.locator('#turnStatusToggle')).not.toContainText('上一轮任务');
        await expect(page.locator('#turnStatusToggle')).not.toContainText('后台任务 1');
        await expect(page.locator('#turnStatusStaleHint')).toContainText('上一轮后台任务仍在运行 · 1');
    });

    test('上一轮仍在运行的后台任务以低干扰提示保留入口', async ({ page }) => {
        await bootChat(page);
        await stubTurn(page, RUNNING_TURN);
        await stubSubagents(page, [
            subagentTask({ taskId: 'prev-running', label: '上一轮后台任务', rootExecutionId: 'turn-root-old' })
        ]);
        await refresh(page);

        const bar = page.locator('#turnStatus');
        await expect(bar).toBeVisible();
        const hint = page.locator('#turnStatusStaleHint');
        await expect(hint).toBeVisible();
        await expect(hint).toContainText('上一轮后台任务仍在运行 · 1');
        // 提示不计入本轮列表。
        await expect(bar.locator('#turnStatusToggle')).not.toContainText('后台任务 1');
    });

    test('多个任务时面板内部滚动，输入区不被推出视口', async ({ page }) => {
        await bootChat(page);
        await stubTurn(page, RUNNING_TURN);
        const tasks = Array.from({ length: 16 }, (_, index) => subagentTask({
            taskId: 'bulk-' + index,
            label: '长任务名称 ' + index + ' ' + '占位'.repeat(12)
        }));
        await stubSubagents(page, tasks);
        await refresh(page);
        await page.locator('#turnStatusToggle').click();

        const panel = page.locator('#turnStatusPanel');
        const metrics = await panel.evaluate(el => ({ scrollHeight: el.scrollHeight, clientHeight: el.clientHeight }));
        expect(metrics.scrollHeight).toBeGreaterThan(metrics.clientHeight);
        expect(metrics.clientHeight).toBeLessThanOrEqual(await page.evaluate(() => window.innerHeight * 0.5));

        await expect(page.locator('#chatInput')).toBeVisible();
        const panelBox = await panel.boundingBox();
        const inputBox = await page.locator('#chatInput').boundingBox();
        expect(inputBox.y).toBeGreaterThanOrEqual(panelBox.y + panelBox.height - 1);
    });

    test('键盘可以展开与收起状态栏，且不因实时更新丢失焦点', async ({ page }) => {
        await bootChat(page);
        await stubTurn(page, RUNNING_TURN);
        await stubSubagents(page, [subagentTask({ taskId: 'kbd-1', label: '键盘任务' })]);
        await refresh(page);

        const toggle = page.locator('#turnStatusToggle');
        await toggle.focus();
        await page.keyboard.press('Enter');
        await expect(toggle).toHaveAttribute('aria-expanded', 'true');

        // 实时状态更新后焦点仍在状态栏控件上。
        await page.evaluate(() => {
            window.app.mergeTurnStatusTask({
                taskId: 'kbd-2', label: '新增任务', state: 'RUNNING', rootExecutionId: 'turn-root-fixture'
            });
            window.app.scheduleTurnStatusRender();
        });
        await expect(toggle).toBeFocused();

        await page.keyboard.press('Enter');
        await expect(toggle).toHaveAttribute('aria-expanded', 'false');
    });

    test('375px 视口下不横向溢出，输入框可正常聚焦', async ({ page }) => {
        await page.setViewportSize({ width: 375, height: 720 });
        await bootChat(page);
        await stubTurn(page, RUNNING_TURN);
        await stubSubagents(page, [
            subagentTask({ taskId: 'narrow-1', label: '超长任务名称' + '很长'.repeat(30), state: 'FAILED', failureDetail: '错误信息' + '很长'.repeat(30) })
        ]);
        await refresh(page);
        await page.locator('#turnStatusToggle').click();

        const overflow = await page.evaluate(() => document.documentElement.scrollWidth - window.innerWidth);
        expect(overflow).toBeLessThanOrEqual(1);

        await page.locator('#chatInput').focus();
        await expect(page.locator('#chatInput')).toBeFocused();
        const inputBox = await page.locator('#chatInput').boundingBox();
        expect(inputBox.y + inputBox.height).toBeLessThanOrEqual(720 + 1);
    });

    test('团队模式展示团队计划、成员与团队后台任务，并可跳转看板', async ({ page }) => {
        await page.addInitScript(() => {
            localStorage.setItem('glados_appearance', JSON.stringify({ version: 2, colorScheme: 'light', minimalAppearance: false }));
            localStorage.removeItem('glados_theme');
        });
        await installApiFixtures(page, {
            '/api/teams': { teams: [{ id: 'team-1', name: '回归团队', memberCount: 2 }] },
            '/api/teams/team-1': {
                id: 'team-1',
                name: '回归团队',
                memberCount: 2,
                engineeringPlan: { planId: 'team-1-plan', version: 2, stage: 'EXECUTE', status: 'APPROVED' },
                members: [
                    { id: 'agent-a', name: '架构师', isLeader: true, status: 'idle', queueSize: 0 },
                    { id: 'agent-b', name: '复核员', isLeader: false, status: 'busy', queueSize: 3 }
                ]
            },
            '/api/teams/team-1/chat': { messages: [], members: [] },
            '/api/teams/team-1/tasks': {
                plan: { planId: 'team-1-plan', version: 2, stage: 'EXECUTE', status: 'APPROVED', goal: '完成本轮改造' },
                tasks: [
                    { id: 'task-1', title: '分析现状', status: 'DONE' },
                    { id: 'task-2', title: '实施改造', status: 'IN_PROGRESS' },
                    { id: 'task-3', title: '回归验证', status: 'BLOCKED' }
                ]
            },
            '/api/subagents': [
                Object.assign(subagentTask({ taskId: 'team-sub-1', label: '团队后台任务', planVersion: 2, planId: 'team-1-plan', teamId: 'team-1' }), { sessionId: 'web:team-1' })
            ]
        });
        await page.goto('/');
        await expect(page.locator('#chatInput')).toBeVisible();
        await page.waitForFunction(() => typeof window.app?.stopTurnStatusRefresh === 'function');
        await page.evaluate(() => window.app.stopTurnStatusRefresh());

        await page.evaluate(() => window.app.navigateTo('teams'));
        await expect(page.locator('#teamTurnStatus')).toHaveCount(1);
        await page.locator('.team-list-item[data-team-id="team-1"]').click();

        const bar = page.locator('#teamTurnStatus');
        await expect(bar).toBeVisible();
        await expect(bar.locator('#teamTurnStatusToggle')).toContainText('团队计划 1/3');
        await expect(bar.locator('#teamTurnStatusToggle')).toContainText('成员 2');
        await expect(bar.locator('#teamTurnStatusToggle')).toContainText('后台任务 1');
        await expect(bar.locator('#teamTurnStatusToggle')).toContainText('1 项需处理');

        await bar.locator('#teamTurnStatusToggle').click();
        const panel = page.locator('#teamTurnStatusPanel');
        await expect(panel).toContainText('阻塞步骤');
        await expect(panel).toContainText('架构师');
        await expect(panel).toContainText('团队后台任务');

        await panel.locator('[data-app-action="open-team-board"]').click();
        // 复用既有团队任务看板：面板打开并加载到看板数据。
        await expect(page.locator('#teamTaskPanel')).toHaveCSS('display', 'flex');
        await expect(page.locator('#teamTaskList')).toContainText('实施改造');
    });

    test('团队模式不混入其他团队或其他轮次的后台任务', async ({ page }) => {
        await installApiFixtures(page, {
            '/api/teams': { teams: [{ id: 'team-1', name: '回归团队', memberCount: 1 }] },
            '/api/teams/team-1': {
                id: 'team-1', name: '回归团队', memberCount: 1,
                engineeringPlan: { planId: 'team-1-plan', version: 2, stage: 'EXECUTE', status: 'APPROVED' },
                runtime: { runGeneration: 2 },
                members: [{ id: 'agent-a', name: '架构师', isLeader: true, status: 'idle', queueSize: 0 }]
            },
            '/api/teams/team-1/chat': { messages: [], members: [] },
            '/api/teams/team-1/tasks': {
                plan: { planId: 'team-1-plan', version: 2, stage: 'EXECUTE', status: 'APPROVED', goal: '目标' },
                tasks: [{ id: 'task-1', title: '实施改造', status: 'IN_PROGRESS' }]
            },
            '/api/subagents': [
                subagentTask({ taskId: 'other-team-sub', label: '其他团队任务', teamId: 'team-2', generation: 2 }),
                subagentTask({ taskId: 'old-plan-sub', label: '历史版本任务', teamId: 'team-1', planVersion: 1, generation: 2 }),
                subagentTask({ taskId: 'old-generation-sub', label: '上一代任务', teamId: 'team-1', planVersion: 2, generation: 1 })
            ]
        });
        await page.goto('/');
        await expect(page.locator('#chatInput')).toBeVisible();
        await page.evaluate(() => window.app.stopTurnStatusRefresh());
        await page.evaluate(() => window.app.navigateTo('teams'));
        await page.locator('.team-list-item[data-team-id="team-1"]').click();

        const bar = page.locator('#teamTurnStatus');
        await expect(bar).toBeVisible();
        await expect(bar.locator('#teamTurnStatusToggle')).not.toContainText('后台任务');
        await bar.locator('#teamTurnStatusToggle').click();
        await expect(page.locator('#teamTurnStatusPanel')).not.toContainText('其他团队任务');
        await expect(page.locator('#teamTurnStatusPanel')).not.toContainText('历史版本任务');
    });

    for (const appearance of [
        { name: '亮色', value: { version: 2, colorScheme: 'light', minimalAppearance: false } },
        { name: '暗色', value: { version: 2, colorScheme: 'dark', minimalAppearance: false } },
        { name: '极简', value: { version: 2, colorScheme: 'light', minimalAppearance: true } }
    ]) {
        test(`${appearance.name}皮肤下状态栏沿用输入区的设计变量`, async ({ page }) => {
            await bootChat(page, appearance.value);
            await stubTurn(page, RUNNING_TURN);
            await stubSubagents(page, [subagentTask({ taskId: 'theme-1', label: '主题任务' })]);
            await refresh(page);

            // 状态栏颜色必须来自当前皮肤的设计变量，而不是自带一套色板。
            const comparison = await page.evaluate(() => {
                const bar = document.getElementById('turnStatus');
                const probe = document.createElement('div');
                probe.style.borderColor = 'var(--border)';
                probe.style.backgroundColor = 'var(--card-functional, var(--card))';
                probe.style.color = 'var(--text)';
                document.body.appendChild(probe);
                const actual = getComputedStyle(bar);
                const expected = getComputedStyle(probe);
                const result = {
                    border: [actual.borderTopColor, expected.borderTopColor],
                    background: [actual.backgroundColor, expected.backgroundColor],
                    color: [actual.color, expected.color]
                };
                probe.remove();
                return result;
            });
            expect(comparison.border[0]).toBe(comparison.border[1]);
            expect(comparison.background[0]).toBe(comparison.background[1]);
            expect(comparison.color[0]).toBe(comparison.color[1]);
            expect(comparison.background[0]).not.toBe('rgba(0, 0, 0, 0)');
        });
    }
});
