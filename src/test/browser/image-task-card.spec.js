const { test, expect } = require('@playwright/test');
const { installApiFixtures } = require('./support/console-api-fixtures');

/**
 * 统一图片占位卡生命周期（需求 2026-09-29 §5/§6/§7/§10）。
 *
 * 覆盖：
 * - §5.2：占位卡先于结果出现，事件驱动阶段推进；
 * - §5.3：百分比只在 STRUCTURED_PROVIDER 且 0..100 时显示，非法/缺失退回不定进度；
 * - §6.3：IMAGE_RESULT 原位替换占位卡，多图逐张追加；
 * - §6.4：IMAGE_FAILURE 失败态 + 重试创建新任务；
 * - §7.3：刷新后从未终态任务恢复占位卡（不重复提交）；事件流中断退回轮询详情；
 * - §10.3：卡片 role=status + aria-live=polite，reduced-motion 下无动画依赖；
 * - §11.5：历史里的失败/取消条目渲染失败卡与统一错误码。
 */

const TINY_PNG = Buffer.from(
    'iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mP8z8BQDwAEhQGAhKmMIQAAAABJRU5ErkJggg==',
    'base64');

const REFERENCE = 'uploads/generated-images/taskcard01.png';
const SESSION_KEY = 'web:1757000000002:image-task-user';

const PROVIDERS = [
    { name: 'volcengine', displayName: 'Volcengine', authorized: true, apiBase: 'https://ark.cn-beijing.volces.com/api/v3' }
];

const MODELS = [
    { name: 'qwen3-max', provider: 'aliyun', model: 'qwen3-max', authorized: true, type: 'text', imageCapabilities: [] },
    {
        name: 'seedream-5.0', provider: 'volcengine', model: 'doubao-seedream-5-0', authorized: true,
        type: 'image', imageCapabilities: ['t2i', 'i2i'], imageProtocol: 'volc_seedream', costPerImage: 0.02
    }
];

const BASE_CONFIG = { provider: 'volcengine', model: 'qwen3-max', visionModel: '' };

/** 构造一条 IMAGE_PHASE 事件行。 */
function phase(taskId, phaseName, label, progress = null, source = 'INDETERMINATE') {
    return `data: ${JSON.stringify({ type: 'IMAGE_PHASE', taskId, phase: phaseName, label, progress, progressSource: source })}`;
}

function result(taskId, index = 0, count = 1, reference = REFERENCE) {
    return `data: ${JSON.stringify({
        type: 'IMAGE_RESULT', taskId, imageReference: reference, mimeType: 'image/png',
        sizeBytes: 70, model: 'seedream-5.0', cost: 0.02, index, count
    })}`;
}

/** 生图任务用例统一启动：POST /api/image/tasks 返回 createResponse，事件流由 eventsBody 驱动。 */
async function bootTaskConsole(page, options = {}) {
    const history = options.history || [];
    const createResponse = options.createResponse !== undefined
        ? options.createResponse
        : { status: 200, body: { taskId: options.taskId || 'img-tc-1', sessionKey: SESSION_KEY,
            operation: 'T2I', executionMode: 'SYNC', status: 'CREATED', phase: 'CREATED',
            progressSource: 'INDETERMINATE', imageCount: 1, createdAt: Date.now() } };
    const eventsBody = options.eventsBody !== undefined ? options.eventsBody : '';
    const activeTasks = options.activeTasks || [];
    const taskDetail = options.taskDetail || null;
    const cancelResponse = options.cancelResponse || { accepted: true, status: 'CANCELLING' };
    const confirmResponse = options.confirmResponse || { accepted: true, status: 'SUBMITTING' };
    const retryConfirmResponse = options.retryConfirmResponse || { confirmationRequired: true };

    await page.addInitScript(key => {
        localStorage.setItem('glados_chat_session', key);
        localStorage.removeItem('glados_chat_mode');
    }, SESSION_KEY);
    await installApiFixtures(page, {
        '/api/providers': PROVIDERS,
        '/api/models': MODELS,
        '/api/config/model': BASE_CONFIG
    });
    await page.route('**/api/sessions/**', route => {
        const pathname = decodeURIComponent(new URL(route.request().url()).pathname);
        if (pathname !== `/api/sessions/${SESSION_KEY}`) return route.fallback();
        return route.fulfill({
            status: 200, contentType: 'application/json', body: JSON.stringify(history)
        });
    });
    await page.route('**/api/files/**', route => route.fulfill({
        status: 200, contentType: 'image/png', body: TINY_PNG
    }));
    // 任务 API 统一分发（Playwright 逆序匹配，后注册者优先；这里只注册一个任务路由，
    // 内部按 method + pathname 分发：创建 / 列表 / 详情 / 取消 / 事件流）。
    const cancelCalls = { count: 0 };
    const confirmCalls = [];
    const retryConfirmCalls = [];
    const createdTasks = [];
    // Playwright glob 里 '*' 不跨 '/'：三个模式覆盖 精确路径、带查询、子路径
    const dispatchTaskApi = async route => {
        const url = new URL(route.request().url());
        const pathname = url.pathname.replace(/\/$/, '');
        const method = route.request().method();
        const rest = pathname.replace(/^.*\/api\/image\/tasks/, '');
        if (method === 'POST' && rest === '') {
            const body = route.request().postDataJSON();
            createdTasks.push(body);
            const task = (typeof createResponse === 'function')
                ? createResponse(body, createdTasks.length) : createResponse;
            return route.fulfill({ status: task.status || 200, contentType: 'application/json',
                body: JSON.stringify(task.body || task) });
        }
        if (method === 'GET' && rest === '') {
            // GET /api/image/tasks?sessionId=...：活动任务列表（刷新恢复）
            return route.fulfill({
                status: 200, contentType: 'application/json',
                body: JSON.stringify({ success: true, tasks: activeTasks })
            });
        }
        if (method === 'GET' && /^\/[^/]+$/.test(rest)) {
            if (!taskDetail) return route.fallback();
            return route.fulfill({ status: 200, contentType: 'application/json',
                body: JSON.stringify(taskDetail) });
        }
        if (method === 'POST' && /^\/[^/]+\/cancel$/.test(rest)) {
            cancelCalls.count += 1;
            return route.fulfill({ status: 200, contentType: 'application/json',
                body: JSON.stringify({ success: true, accepted: cancelResponse.accepted,
                    status: cancelResponse.status, message: cancelResponse.message || '' }) });
        }
        // 费用未知的确认入口：只在用户显式点击后才会真正提交上游请求。
        if (method === 'POST' && /^\/[^/]+\/confirm$/.test(rest)) {
            const body = route.request().postDataJSON() || {};
            confirmCalls.push(body);
            const task = typeof confirmResponse === 'function'
                ? confirmResponse(body, confirmCalls.length) : confirmResponse;
            return route.fulfill({ status: task.status || 200, contentType: 'application/json',
                body: JSON.stringify(task.body || task) });
        }
        // 结果未知后的两段式重试：confirm=false 只取快照，confirm=true 才新建任务。
        if (method === 'POST' && /^\/[^/]+\/retry-confirm$/.test(rest)) {
            const body = route.request().postDataJSON() || {};
            retryConfirmCalls.push(body);
            const task = typeof retryConfirmResponse === 'function'
                ? retryConfirmResponse(body, retryConfirmCalls.length) : retryConfirmResponse;
            return route.fulfill({ status: task.status || 200, contentType: 'application/json',
                body: JSON.stringify(task.body || task) });
        }
        if (method === 'GET' && /^\/[^/]+\/events$/.test(rest)) {
            const body = typeof eventsBody === 'function' ? await eventsBody() : eventsBody;
            return route.fulfill({ status: 200, contentType: 'text/event-stream', body });
        }
        return route.fallback();
    };
    await page.route('**/api/image/tasks', dispatchTaskApi);
    await page.route('**/api/image/tasks/**', dispatchTaskApi);
    await page.route('**/api/image/tasks?*', dispatchTaskApi);
    await page.goto('/');
    await expect(page.locator('#chatInput')).toBeVisible();
    return { createdTasks, cancelCalls, confirmCalls, retryConfirmCalls };
}

async function enterImageMode(page) {
    await page.locator('#chatModeImageBtn').click();
    await expect(page.locator('#chatToolsImage')).toBeVisible();
}

async function submitPrompt(page, prompt = '画一只戴墨镜的橘猫') {
    await page.locator('#chatInput').fill(prompt);
    await page.locator('#sendBtn').click();
}

test.describe('统一图片占位卡（需求 §5/§6/§7/§10）', () => {

    test('1. 提交即建占位卡（role=status/aria-live），阶段事件推进文案，结果原位替换', async ({ page }) => {
        // 1a：只推阶段不推结果 → 观察运行态卡片结构
        const { createdTasks } = await bootTaskConsole(page, {
            taskId: 'img-tc-life',
            createResponse: (body, index) => ({
                status: 200,
                body: { taskId: 'img-tc-life-' + index, sessionKey: SESSION_KEY, operation: 'T2I',
                    executionMode: 'SYNC', status: 'CREATED', phase: 'CREATED',
                    progressSource: 'INDETERMINATE', imageCount: 1, createdAt: Date.now() }
            }),
            eventsBody: async () => {
                // 按当前已创建的任务返回：第一次只有阶段，第二次带结果
                const current = createdTasks.length;
                const taskId = 'img-tc-life-' + current;
                if (current === 1) {
                    return [
                        `data: ${JSON.stringify({ type: 'IMAGE_TASK_CREATED', taskId, operation: 'T2I', executionMode: 'SYNC', count: 1 })}`,
                        phase(taskId, 'SUBMITTING', '正在提交生图请求', null, 'LOCAL_PHASE'),
                        phase(taskId, 'GENERATING', '正在生成图片'),
                        'data: [DONE]'
                    ].join('\n\n') + '\n\n';
                }
                return [result(taskId), 'data: [DONE]'].join('\n\n') + '\n\n';
            }
        });
        await enterImageMode(page);
        await submitPrompt(page);

        expect(createdTasks).toHaveLength(1);
        // 占位卡结构：role=status + aria-live=polite（§10.3），标题与提示语齐全
        const wrap = page.locator('#chatMessages .image-task-message');
        await expect(wrap).toBeVisible();
        const card = wrap.locator('.image-task-card');
        await expect(card).toHaveAttribute('role', 'status');
        await expect(card).toHaveAttribute('aria-live', 'polite');
        await expect(card).toContainText('图片生成完成后会显示在这里');
        await expect(card.locator('.image-task-shimmer')).toBeAttached();
        await expect(card).toContainText('正在生成图片');

        // 1b：重新提交（新任务）→ 结果事件原位替换占位卡，提示词/徽标保留在同一容器
        await submitPrompt(page);
        await expect.poll(() => createdTasks.length).toBe(2);
        const done = page.locator('#chatMessages .image-task-message').last();
        await expect(done.locator('.generated-image-card')).toHaveCount(1);
        await expect(done.locator('img')).toHaveAttribute('src', '/api/files/' + REFERENCE);
        await expect(done.locator('.image-task-card')).toHaveCount(0);
        await expect(done.locator('.message-image-prompt')).toContainText('画一只戴墨镜的橘猫');
    });

    test('2. 多图结果逐张追加；占位比例容器不产生页面横向溢出', async ({ page }) => {
        await bootTaskConsole(page, {
            taskId: 'img-tc-multi',
            createResponse: { status: 200, body: { taskId: 'img-tc-multi', sessionKey: SESSION_KEY,
                operation: 'T2I', executionMode: 'SYNC', status: 'CREATED', phase: 'CREATED',
                progressSource: 'INDETERMINATE', imageCount: 2, createdAt: Date.now() } },
            eventsBody: [
                result('img-tc-multi', 0, 2),
                result('img-tc-multi', 1, 2, 'uploads/generated-images/taskcard02.png'),
                'data: [DONE]'
            ].join('\n\n') + '\n\n'
        });
        await enterImageMode(page);
        await submitPrompt(page);

        const wrap = page.locator('#chatMessages .image-task-message');
        await expect(wrap.locator('.generated-image-card')).toHaveCount(2);
        // 卡片宽度收在容器内，不横向溢出（§10.3 移动端要求在本宽度下等价成立）
        const box = await wrap.boundingBox();
        expect(box.width).toBeLessThanOrEqual((await page.locator('#chatMessages').boundingBox()).width);
    });

    test('3. 百分比只在 STRUCTURED_PROVIDER 且 0..100 时显示', async ({ page }) => {
        // 3a：合法结构化进度显示百分比（事件流在结构化阶段后结束，卡片保留可断言）
        await bootTaskConsole(page, {
            taskId: 'img-tc-progress',
            eventsBody: [
                phase('img-tc-progress', 'GENERATING', '正在生成图片', 42, 'STRUCTURED_PROVIDER'),
                'data: [DONE]'
            ].join('\n\n') + '\n\n'
        });
        await enterImageMode(page);
        await submitPrompt(page);
        const card = page.locator('#chatMessages .image-task-card');
        await expect(card.locator('.image-task-progress')).toHaveText('供应商结构化进度：42%');
        await expect(card.locator('.image-task-progress')).toBeVisible();

        // 3b：非法进度（>100）与非结构化进度退回不定进度，不显示错误数字
        await page.addInitScript(key => {
            localStorage.setItem('glados_chat_session', key);
        }, SESSION_KEY);
        await bootTaskConsole(page, {
            taskId: 'img-tc-progress-bad',
            eventsBody: [
                phase('img-tc-progress-bad', 'GENERATING', '正在生成图片', 999, 'STRUCTURED_PROVIDER'),
                phase('img-tc-progress-bad', 'DOWNLOADING', '正在取回图片'),
                'data: [DONE]'
            ].join('\n\n') + '\n\n'
        });
        await enterImageMode(page);
        await submitPrompt(page, '画一朵云');
        const badCard = page.locator('#chatMessages .image-task-card').last();
        await expect(badCard).toContainText('正在取回图片');
        expect(await badCard.locator('.image-task-progress').textContent()).toBe('');
        expect(await page.locator('#chatMessages').innerText()).not.toMatch(/\d\s*%/);
    });

    test('4. IMAGE_FAILURE 转失败态；重试创建全新任务（新请求体）', async ({ page }) => {
        const { createdTasks } = await bootTaskConsole(page, {
            taskId: 'img-tc-fail',
            eventsBody: [
                phase('img-tc-fail', 'GENERATING', '正在生成图片'),
                `data: ${JSON.stringify({ type: 'IMAGE_FAILURE', taskId: 'img-tc-fail', phase: 'POLL', code: 'PROVIDER_INCOMPLETE', retryable: true, message: '供应商提前关闭连接，未取得可校验图片。' })}`,
                'data: [DONE]'
            ].join('\n\n') + '\n\n'
        });
        await enterImageMode(page);
        await submitPrompt(page);

        const card = page.locator('#chatMessages .image-task-card.is-failed');
        await expect(card).toBeVisible();
        await expect(card).toContainText('供应商提前关闭连接');
        await expect(card).toContainText('错误码：PROVIDER_INCOMPLETE');
        await expect(page.locator('#chatMessages .generated-image-card')).toHaveCount(0);

        // 重试：同参数创建新任务（新的 taskId 由服务端生成；这里断言发生了第二次 POST）
        await card.locator('[data-image-task-action="retry"]').click();
        await expect.poll(() => createdTasks.length).toBe(2);
        expect(createdTasks[1].prompt).toBe(createdTasks[0].prompt);
        expect(createdTasks[1]).not.toBe(createdTasks[0]);
    });

    test('5. 取消按钮发出 cancel 请求；IMAGE_CANCELLED 把占位卡转取消态', async ({ page }) => {
        const { cancelCalls } = await bootTaskConsole(page, {
            taskId: 'img-tc-cancel',
            cancelResponse: { accepted: true, status: 'CANCELLING', message: '取消请求已发出' },
            // 事件流延迟到取消请求发出后再推终态，验证按钮真实走了 cancel 端点
            eventsBody: async () => {
                await new Promise(resolve => setTimeout(resolve, 900));
                return [
                    `data: ${JSON.stringify({ type: 'IMAGE_CANCELLED', taskId: 'img-tc-cancel' })}`,
                    'data: [DONE]'
                ].join('\n\n') + '\n\n';
            }
        });
        await enterImageMode(page);
        await submitPrompt(page);

        const card = page.locator('#chatMessages .image-task-card');
        await expect(card).toBeVisible();
        await card.locator('[data-image-task-action="cancel"]').click();
        await expect(card).toHaveClass(/is-cancelled/, { timeout: 15_000 });
        await expect(card).toContainText('生图已取消');
        await expect.poll(() => cancelCalls.count).toBeGreaterThanOrEqual(1);
        await expect(page.locator('#chatMessages .generated-image-card')).toHaveCount(0);
    });

    test('6. 刷新恢复：未终态任务重建占位卡并重新订阅，不重复 POST 创建', async ({ page }) => {
        const { createdTasks } = await bootTaskConsole(page, {
            history: [],
            activeTasks: [{
                taskId: 'img-tc-restore', sessionKey: SESSION_KEY, operation: 'T2I',
                executionMode: 'SYNC', status: 'RUNNING', phase: 'GENERATING',
                phaseLabel: '正在生成图片', progressSource: 'INDETERMINATE',
                imageCount: 1, prompt: '画一只戴墨镜的橘猫', model: 'seedream-5.0',
                createdAt: Date.now(), updatedAt: Date.now()
            }],
            eventsBody: [
                result('img-tc-restore'),
                'data: [DONE]'
            ].join('\n\n') + '\n\n'
        });
        // 页面加载即恢复：事件流把恢复的任务推进到结果态（未发生任何新的创建 POST）
        const wrap = page.locator('#chatMessages .image-task-message');
        await expect(wrap).toBeVisible();
        await expect(wrap.locator('.message-image-prompt')).toContainText('画一只戴墨镜的橘猫');
        await expect(wrap.locator('.generated-image-card')).toHaveCount(1);
        expect(createdTasks).toHaveLength(0);
    });

    test('7. 事件流中断后退回轮询详情恢复成功，不重复提交', async ({ page }) => {
        await bootTaskConsole(page, {
            taskId: 'img-tc-poll',
            // 事件流立即断开（无任何事件）
            eventsBody: '',
            taskDetail: {
                taskId: 'img-tc-poll', status: 'SUCCEEDED', phase: 'SUCCEEDED', model: 'seedream-5.0',
                images: [{ reference: REFERENCE, mimeType: 'image/png', sizeBytes: 70 }]
            }
        });
        await enterImageMode(page);
        await submitPrompt(page);

        // 流中断 → 轮询详情 → 原位替换为图片
        const wrap = page.locator('#chatMessages .image-task-message');
        await expect(wrap.locator('.generated-image-card')).toHaveCount(1, { timeout: 15_000 });
    });

    test('8. 服务重启丢任务：详情 404 时占位卡如实失败且可重试', async ({ page }) => {
        await bootTaskConsole(page, {
            taskId: 'img-tc-lost',
            eventsBody: '',
            taskDetail: { taskId: 'img-tc-lost', status: 'RUNNING', phase: 'GENERATING' },
            activeTasks: []
        });
        // 详情路由在第一次成功后返回 404：模拟服务重启丢任务
        await page.route('**/api/image/tasks/img-tc-lost', route => route.fulfill({
            status: 404, contentType: 'application/json',
            body: JSON.stringify({ error: '任务不存在或已过期（可能因服务重启丢失）' })
        }));
        await enterImageMode(page);
        await submitPrompt(page);

        const card = page.locator('#chatMessages .image-task-card.is-failed');
        await expect(card).toBeVisible({ timeout: 15_000 });
        await expect(card).toContainText('任务状态已失效');
        await expect(card.locator('[data-image-task-action="retry"]')).toBeVisible();
    });

    test('9. 历史失败/取消条目渲染失败卡与统一错误码；与成功条目不互相吞并', async ({ page }) => {
        const history = [
            {
                role: 'assistant', content: '生图已取消', mode: 'image',
                imagePrompt: '画一只猫', imagePromptOriginal: '画一只猫',
                imageStatus: 'cancelled', createdAt: 1757000000010
            },
            {
                role: 'assistant', content: '生图描述（prompt）不能为空', mode: 'image',
                imagePrompt: '画一只猫', imagePromptOriginal: '画一只猫',
                imageStatus: 'failed', imageErrorCode: 'INVALID_REQUEST', createdAt: 1757000000020
            },
            {
                role: 'assistant', content: '画一只猫', mode: 'image',
                imagePrompt: '画一只猫', imagePromptOriginal: '画一只猫',
                imageStatus: 'succeeded', images: [REFERENCE],
                imageMetas: [{ model: 'seedream-5.0', cost: 0.02 }], createdAt: 1757000000030
            }
        ];
        await bootTaskConsole(page, { history, activeTasks: [] });

        const cancelled = page.locator('#chatMessages .image-task-card.is-cancelled');
        const failed = page.locator('#chatMessages .image-task-card.is-failed');
        await expect(cancelled).toHaveCount(1);
        await expect(failed).toHaveCount(1);
        await expect(failed).toContainText('错误码：INVALID_REQUEST');
        await expect(page.locator('#chatMessages .generated-image-card')).toHaveCount(1);
    });

    test('10. 费用未知：卡片停等待确认态，点击确认才提交（带计划指纹），随后正常出图', async ({ page }) => {
        let confirmed = false;
        const { createdTasks, confirmCalls } = await bootTaskConsole(page, {
            taskId: 'img-tc-cost',
            createResponse: {
                status: 200,
                body: {
                    taskId: 'img-tc-cost', sessionKey: SESSION_KEY, operation: 'T2I',
                    executionMode: 'SYNC', status: 'CREATED', phase: 'AWAITING_AUTHORIZATION',
                    progressSource: 'INDETERMINATE', imageCount: 1, prompt: '画一只戴墨镜的橘猫',
                    model: 'seedream-5.0', planHash: 'plan-cost-1',
                    cost: { kind: 'UNKNOWN', amount: null, currency: 'CNY', display: '费用未知（模型未配置单价）' },
                    createdAt: Date.now()
                }
            },
            confirmResponse: body => {
                confirmed = true;
                return { status: 200, body: { success: true, accepted: true,
                    status: 'SUBMITTING', planHash: body.planHash } };
            },
            // 事件流挂起到用户确认后才推结果：证明「确认前不发上游请求」
            eventsBody: async () => {
                for (let i = 0; i < 100 && !confirmed; i += 1) {
                    await new Promise(resolve => setTimeout(resolve, 100));
                }
                return [
                    phase('img-tc-cost', 'SUBMITTING', '正在提交生图请求', null, 'LOCAL_PHASE'),
                    result('img-tc-cost'),
                    'data: [DONE]'
                ].join('\n\n') + '\n\n';
            }
        });
        await enterImageMode(page);
        await submitPrompt(page);

        // 卡片停在等待确认：文案明说「费用未知 ≠ 免费」，且尚未有图片
        const card = page.locator('#chatMessages .image-task-card.is-awaiting');
        await expect(card).toBeVisible();
        await expect(card).toContainText('等待确认费用');
        await expect(card).toContainText('费用未知（模型未配置单价）');
        await expect(card).toContainText('实际支出无法预估');
        await expect(page.locator('#chatMessages .generated-image-card')).toHaveCount(0);
        expect(confirmCalls).toHaveLength(0);

        // 显式确认：带上计划指纹（计划变了服务端会拒绝）
        await card.locator('[data-image-task-action="confirm-go"]').click();
        await expect.poll(() => confirmCalls.length).toBe(1);
        expect(confirmCalls[0].planHash).toBe('plan-cost-1');
        expect(createdTasks).toHaveLength(1); // 确认不重复创建任务

        // 确认后才开始执行，结果原位替换
        await expect(page.locator('#chatMessages .generated-image-card')).toHaveCount(1, { timeout: 15_000 });
        await expect(page.locator('#chatMessages .image-task-card')).toHaveCount(0);
    });

    test('11. 结果未知：不给一键重试，先取回计划与费用快照，显式确认后才新建任务', async ({ page }) => {
        const retryState = { confirmed: false };
        const retryTaskId = 'img-tc-unknown-retry';
        const { createdTasks, retryConfirmCalls } = await bootTaskConsole(page, {
            taskId: 'img-tc-unknown',
            // 事件流按任务 id 分流：原任务推「结果未知」，确认重试后的新任务推结果
            eventsBody: async () => (retryState.confirmed
                ? [phase(retryTaskId, 'SUBMITTING', '正在提交生图请求', null, 'LOCAL_PHASE'),
                    result(retryTaskId), 'data: [DONE]'].join('\n\n') + '\n\n'
                : [phase('img-tc-unknown', 'GENERATING', '正在生成图片'),
                    `data: ${JSON.stringify({
                        type: 'IMAGE_UNKNOWN', taskId: 'img-tc-unknown', phase: 'GENERATING',
                        code: 'PROVIDER_RESULT_UNKNOWN', retryable: false, planHash: 'plan-unknown-1',
                        message: '生图任务已提交，但结果无法确认（可能已经出图并产生费用）：轮询超时',
                        cost: '费用未知（模型未配置单价）'
                    })}`,
                    'data: [DONE]'].join('\n\n') + '\n\n'),
            retryConfirmResponse: body => (body.confirm
                ? (retryState.confirmed = true, {
                    success: true, started: true, confirmationRequired: false, planHash: 'plan-unknown-1',
                    plan: '模型 seedream-5.0 / T2I / 1 张', cost: '费用未知（模型未配置单价）',
                    task: { taskId: retryTaskId, sessionKey: SESSION_KEY, operation: 'T2I',
                        executionMode: 'SYNC', status: 'CREATED', phase: 'CREATED', imageCount: 1,
                        prompt: '画一只戴墨镜的橘猫', model: 'seedream-5.0', createdAt: Date.now() } })
                : { success: true, started: false, confirmationRequired: true, planHash: 'plan-unknown-1',
                    plan: '模型 seedream-5.0 / T2I / 1 张', cost: '费用未知（模型未配置单价）' })
        });
        await enterImageMode(page);
        await submitPrompt(page);

        // 未知态 ≠ 失败态：没有一键重试，只有「确认后重试」
        const card = page.locator('#chatMessages .image-task-card.is-unknown');
        await expect(card).toBeVisible();
        await expect(card).toContainText('图片结果未知');
        await expect(card).toContainText('结果无法确认');
        await expect(card).toContainText('可能已产生费用');
        await expect(card).toContainText('错误码：PROVIDER_RESULT_UNKNOWN');
        await expect(card.locator('[data-image-task-action="retry"]')).toBeHidden();

        // 第一步只读：取回将要执行的计划与费用快照，不创建任何任务
        await card.locator('[data-image-task-action="retry-confirm"]').click();
        await expect.poll(() => retryConfirmCalls.length).toBe(1);
        expect(retryConfirmCalls[0].confirm).toBe(false);
        await expect(card.locator('.image-task-retry-text')).toContainText('模型 seedream-5.0 / T2I / 1 张');
        await expect(card.locator('.image-task-retry-text')).toContainText('可能再次计费');
        expect(createdTasks).toHaveLength(1);

        // 第二步显式确认：创建全新任务（新 taskId），原未知卡保持不动
        await card.locator('[data-image-task-action="retry-go"]').click();
        await expect.poll(() => retryConfirmCalls.length).toBe(2);
        expect(retryConfirmCalls[1].confirm).toBe(true);
        await expect(page.locator('#chatMessages .image-task-message')).toHaveCount(2);
        await expect(card).toBeVisible();
        // 新任务独立出图，未知卡保留原样（不被新结果吞并）
        await expect(page.locator('#chatMessages .generated-image-card')).toHaveCount(1, { timeout: 15_000 });
        expect(createdTasks).toHaveLength(1); // 重试走 retry-confirm，不重复走创建接口
    });
});
