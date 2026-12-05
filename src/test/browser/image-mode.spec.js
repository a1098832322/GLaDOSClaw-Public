const { test, expect } = require('@playwright/test');
const { installApiFixtures } = require('./support/console-api-fixtures');

/**
 * 聊天与 AI 生图双模式严格隔离 + 任务式提交（需求 2026-09-29 §14，FR-09~FR-12 / §8.2）。
 *
 * 覆盖：
 * - FR-09：输入框下方可切换「聊天 / AI 生图」，切换不新建会话、不丢历史；
 * - FR-09.3/FR-09.5：生图模式只调用 POST /api/image/tasks，不调用 /api/chat/stream；
 * - FR-10.1：prompt 与输入框原文逐字一致，且请求体不含任何聊天上下文字段；
 * - FR-11：修图必须有参考图、数量越界前置拦截、遮罩只在 openai_images + 恰好一张参考图时可用；
 * - FR-12.1：历史里的生图消息渲染模式徽标 + 提示词 + 图片，刷新后仍在；
 * - §6.3/§8.2：任务创建失败（400/502）走可读错误卡；生图全程无百分比。
 *
 * 后端契约（照抄，不改后端）：
 * - POST /api/image/tasks 带 sessionId：立即返回 {taskId, status, phase, ...}；
 * - 事件流 GET /api/image/tasks/{id}/events 推送 IMAGE_TASK_CREATED/IMAGE_PHASE/
 *   IMAGE_RESULT/IMAGE_FAILURE/IMAGE_CANCELLED，终态后关闭；
 * - 结果由服务端写一条 mode=image|image_edit 的 assistant 消息进同一会话历史。
 */

const TINY_PNG = Buffer.from(
    'iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mP8z8BQDwAEhQGAhKmMIQAAAABJRU5ErkJggg==',
    'base64');

const GENERATED_REFERENCE = 'uploads/generated-images/imagemode01.png';

/** 图像模型夹具：可点名（volc_seedream）、可遮罩（openai_images）、无协议（不可用）。 */
const MODELS = [
    {
        name: 'qwen3-max', provider: 'aliyun', model: 'qwen3-max', authorized: true,
        type: 'text', imageCapabilities: [], maxContextSize: 128000
    },
    {
        name: 'seedream-5.0', provider: 'volcengine', model: 'doubao-seedream-5-0', authorized: true,
        type: 'image', imageCapabilities: ['t2i', 'i2i'], imageProtocol: 'volc_seedream', costPerImage: 0.02
    },
    {
        name: 'gpt-image-1', provider: 'openai', model: 'gpt-image-1', authorized: true,
        supportsVision: true, type: 'multimodal', imageCapabilities: ['t2i', 'i2i'],
        imageProtocol: 'openai_images', costPerImage: 0.04
    },
    {
        // 有图像能力但没配置生图协议：不可用于生图，不得出现在生图模式下拉里
        name: 'no-protocol-image', provider: 'openai', model: 'no-protocol', authorized: true,
        type: 'image', imageCapabilities: ['t2i'], imageProtocol: 'none'
    }
];

const PROVIDERS = [
    { name: 'aliyun', displayName: 'Aliyun', authorized: true, apiBase: 'https://dashscope.aliyuncs.com/compatible-mode/v1' },
    { name: 'openai', displayName: 'OpenAI', authorized: true, apiBase: 'https://api.openai.com/v1' },
    { name: 'volcengine', displayName: 'Volcengine', authorized: true, apiBase: 'https://ark.cn-beijing.volces.com/api/v3' }
];

const BASE_CONFIG = { provider: 'aliyun', model: 'qwen3-max', visionModel: '' };

const SESSION_KEY = 'web:1757000000001:image-mode-user';

/** 默认任务事件流：创建 → 生成中 → 结果（供"只关心请求体"的用例直接复用）。 */
function defaultEventsBody() {
    return [
        `data: ${JSON.stringify({ type: 'IMAGE_TASK_CREATED', taskId: 'img-e2e-1', operation: 'T2I', executionMode: 'SYNC', count: 1 })}`,
        `data: ${JSON.stringify({ type: 'IMAGE_PHASE', taskId: 'img-e2e-1', phase: 'GENERATING', label: '正在生成图片', progressSource: 'INDETERMINATE' })}`,
        `data: ${JSON.stringify({ type: 'IMAGE_RESULT', taskId: 'img-e2e-1', imageReference: GENERATED_REFERENCE, mimeType: 'image/png', sizeBytes: 70, model: 'seedream-5.0', cost: 0.02, index: 0, count: 1 })}`,
        'data: [DONE]'
    ].join('\n\n') + '\n\n';
}

/**
 * 页面级请求记录器：所有 /api/** 请求都记下来，便于断言"没有发生某类请求"。
 *
 * <p>必须在其他 route 之后注册：Playwright 按注册的逆序匹配，最后注册的先跑，
 * fallback() 再交给夹具处理，这样记录器能看到全部请求。</p>
 */
async function recordApiCalls(page) {
    const calls = [];
    await page.route('**/api/**', async route => {
        const request = route.request();
        calls.push({
            method: request.method(),
            path: new URL(request.url()).pathname,
            body: request.method() === 'POST' ? (request.postDataJSON() || null) : null
        });
        return route.fallback();
    });
    return calls;
}

/**
 * 生图模式用例的统一启动：
 * - 固定会话 key，避免默认 web:default 与其他夹具互相干扰；
 * - 历史由 history 数组驱动（生图成功后由用例自己追加，模拟服务端写历史）；
 * - POST /api/image/tasks 由 taskHandler 决定响应；事件流由 eventsBody 决定内容。
 */
async function bootImageMode(page, options = {}) {
    const history = options.history || [];
    const taskHandler = options.taskHandler;
    const eventsBody = options.eventsBody !== undefined ? options.eventsBody : defaultEventsBody();
    const activeTasks = options.activeTasks || [];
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
    // 任务列表（刷新恢复）：默认空
    await page.route('**/api/image/tasks?*', route => route.fulfill({
        status: 200, contentType: 'application/json',
        body: JSON.stringify({ success: true, tasks: activeTasks })
    }));
    await page.route('**/api/image/tasks', route => {
        if (route.request().method() !== 'POST') return route.fallback();
        if (!taskHandler) {
            return route.fulfill({
                status: 200, contentType: 'application/json',
                body: JSON.stringify({
                    taskId: 'img-e2e-1', sessionKey: SESSION_KEY, operation: 'T2I',
                    executionMode: 'SYNC', status: 'CREATED', phase: 'CREATED',
                    progressSource: 'INDETERMINATE', imageCount: 1, createdAt: Date.now()
                })
            });
        }
        return taskHandler(route, route.request().postDataJSON(), history);
    });
    // 事件流：按 taskId 区分
    await page.route('**/api/image/tasks/*/events', route => route.fulfill({
        status: 200, contentType: 'text/event-stream',
        body: typeof eventsBody === 'function' ? eventsBody(route) : eventsBody
    }));
    // 记录器最后注册：优先级最高，记录后 fallback 交给上面的夹具。
    const calls = await recordApiCalls(page);
    await page.goto('/');
    await expect(page.locator('#chatInput')).toBeVisible();
    // 模型目录加载完成（生图模型展开列表已渲染出可选项）
    await expect(page.locator('#chatImageModelOptions .model-option')).not.toHaveCount(0);
    return { history, calls };
}

/** 切到 AI 生图模式（生图工具组替换聊天工具组即绑定完成，§8.4.2）。 */
async function enterImageMode(page) {
    await page.locator('#chatModeImageBtn').click();
    await expect(page.locator('#chatToolsImage')).toBeVisible();
}

/**
 * 通过图标弹层选择一个生图参数（§8.4.4）：点图标打开弹层 → 选值 → Escape 关闭。
 * 参数控件不再常驻，必须经弹层操作——这本身就是对“图标 + 单一弹层”的回归。
 */
async function pickImageOption(page, triggerId, optionsId, value) {
    await page.locator('#' + triggerId).click();
    await expect(page.locator('#' + optionsId)).toBeVisible();
    await page.locator(`#${optionsId} input[type="radio"][value="${value}"]`).check();
    await page.keyboard.press('Escape');
    await expect(page.locator('#' + optionsId)).toBeHidden();
}

/** 选参考图：走真实附件选择路径（压缩后以 data URL 进入 pendingFiles）。 */
async function attachReference(page, name = 'ref.png', expectedCount = 1) {
    await page.locator('#imageUpload').setInputFiles({ name, mimeType: 'image/png', buffer: TINY_PNG });
    await expect(page.locator('#chatImagePreview .preview-item')).toHaveCount(expectedCount);
}

/** 读取按钮 ::before 的生成内容（"当前模式"的文本状态标记，不能只看颜色）。 */
function modeMarker(page, selector) {
    return page.locator(selector).evaluate(el => getComputedStyle(el, '::before').content);
}

/** 服务端写历史后的生图 assistant 消息（与 SessionsHandler 的字段口径一致）。 */
function imageModeMessage(prompt, options = {}) {
    return {
        role: 'assistant',
        content: prompt,
        mode: options.mode || 'image',
        imagePrompt: prompt,
        imagePromptOriginal: options.promptOriginal || prompt,
        imagePromptOptimized: options.promptOptimized === true,
        images: [GENERATED_REFERENCE],
        imageMetas: [{ model: options.model || 'seedream-5.0', cost: 0.02 }],
        createdAt: Date.now()
    };
}

test.describe('聊天 / AI 生图双模式（需求 §14 FR-09~FR-12）', () => {

    test('1. 默认聊天模式；切到 AI 生图后输入区进入生图状态且未新建会话、不丢历史', async ({ page }) => {
        const history = [
            { role: 'user', content: '之前聊过的话题', createdAt: 1757000000001 },
            { role: 'assistant', content: '之前的回答', createdAt: 1757000000002 }
        ];
        const calls = await recordApiCalls(page);
        await bootImageMode(page, { history });
        await expect(page.locator('#chatMessages .message.assistant')).toHaveCount(1);

        // 默认是聊天模式：面板收起、按钮与文本状态都指向聊天
        await expect(page.locator('#chatModeChatBtn')).toHaveAttribute('aria-pressed', 'true');
        await expect(page.locator('#chatModeImageBtn')).toHaveAttribute('aria-pressed', 'false');
        await expect(page.locator('#chatToolsImage')).toBeHidden();
        // FR-02：不再渲染可见的「当前：xx模式」重复提示，模式由按钮选中态表达
        await expect(page.locator('#chatModeState')).toHaveCount(0);
        // 当前模式不能只用颜色表达：激活按钮带 ✓ 前缀（CSS 生成内容）
        expect(await modeMarker(page, '#chatModeChatBtn')).toContain('✓');
        expect(await modeMarker(page, '#chatModeImageBtn')).not.toContain('✓');
        const sessionBefore = await page.evaluate(() => window.app.chatSessionId);

        await enterImageMode(page);

        // 输入区切到生图状态，且模式状态文本可辨
        await expect(page.locator('#chatModeImageBtn')).toHaveAttribute('aria-pressed', 'true');
        await expect(page.locator('#chatModeChatBtn')).toHaveAttribute('aria-pressed', 'false');
        expect(await modeMarker(page, '#chatModeImageBtn')).toContain('✓');
        expect(await modeMarker(page, '#chatModeChatBtn')).not.toContain('✓');
        await expect(page.locator('#chatModeState')).toHaveCount(0);
        await expect(page.locator('#chatImageOpCreative')).toBeVisible();
        await expect(page.locator('#chatImageOpEdit')).toBeVisible();
        // §8.4.3：模型/画幅/数量不常驻展开，只以图标入口出现
        await expect(page.locator('#chatImageModelTrigger')).toBeVisible();
        await expect(page.locator('#chatImageSizeTrigger')).toBeVisible();
        await expect(page.locator('#chatImageCountTrigger')).toBeVisible();
        await expect(page.locator('#chatImageModelOptions')).toBeHidden();
        // 生图模式下输入框提示语也随之改变，避免模式误投
        await expect(page.locator('#chatInput')).toHaveAttribute('placeholder', /生图/);

        // 切换模式不得新建会话、不得丢历史
        expect(await page.evaluate(() => window.app.chatSessionId)).toBe(sessionBefore);
        expect(calls.filter(call => call.method === 'POST'
            && call.path.replace(/\/$/, '') === '/api/sessions')).toHaveLength(0);
        await expect(page.locator('#chatMessages .message')).toHaveCount(2);
        await expect(page.locator('#chatMessages')).toContainText('之前聊过的话题');

        // 切回聊天模式：面板收起，历史仍在
        await page.locator('#chatModeChatBtn').click();
        await expect(page.locator('#chatToolsImage')).toBeHidden();
        await expect(page.locator('#chatMessages .message')).toHaveCount(2);

        // 生图下拉只列真正可生图的模型（能力 + 生图协议），无协议模型不得出现
        await enterImageMode(page);
        const options = await page.locator('#chatImageModelOptions input[name="chatImageModelChoice"]').evaluateAll(
            nodes => nodes.map(node => node.value));
        expect(options).toEqual(['', 'seedream-5.0', 'gpt-image-1']);
    });

    test('2. 生图提交：请求体带 sessionId / 逐字 prompt / 参数正确，且不产生聊天请求', async ({ page }) => {
        const history = [];
        let taskBody = null;
        const { calls } = await bootImageMode(page, {
            history,
            taskHandler: (route, body) => {
                taskBody = body;
                return route.fulfill({
                    status: 200, contentType: 'application/json',
                    body: JSON.stringify({
                        taskId: 'img-e2e-2', sessionKey: body.sessionId, operation: 'T2I',
                        executionMode: 'SYNC', status: 'CREATED', phase: 'CREATED',
                        progressSource: 'INDETERMINATE', imageCount: body.count,
                        model: body.model, createdAt: Date.now()
                    })
                });
            }
        });
        await enterImageMode(page);

        // 中文 + 换行 + 标点 + 负面约束：必须逐字符一致
        const prompt = '画一只戴墨镜的橘猫，坐在窗台上。\n要求：写实风格，不要水印！';
        await page.locator('#chatInput').fill(prompt);
        await pickImageOption(page, 'chatImageModelTrigger', 'chatImageModelOptions', 'seedream-5.0');
        await pickImageOption(page, 'chatImageSizeTrigger', 'chatImageSizeOptions', '1280x720');
        await pickImageOption(page, 'chatImageCountTrigger', 'chatImageCountOptions', '2');
        // 关闭弹层后选择结果留在图标短摘要中（§8.4.4）
        await expect(page.locator('#chatImageModelSummary')).toHaveText('seedream-5.0');
        await expect(page.locator('#chatImageSizeSummary')).toHaveText('16:9');
        await expect(page.locator('#chatImageCountSummary')).toHaveText('2 张');
        await page.locator('#sendBtn').click();

        await expect.poll(() => taskBody).not.toBeNull();
        expect(taskBody.sessionId).toBe(SESSION_KEY);
        expect(taskBody.mode).toBe('image');
        expect(taskBody.prompt).toBe(prompt);
        expect(taskBody.promptOptimized).toBe(false);
        expect(taskBody.model).toBe('seedream-5.0');
        expect(taskBody.size).toBe('1280x720');
        expect(taskBody.count).toBe(2);
        // 未选参考图/遮罩时不发送对应字段（不静默塞默认值）
        expect(taskBody.referenceImages).toBeUndefined();
        expect(taskBody.mask).toBeUndefined();
        // FR-10.4：请求体不得携带任何聊天上下文字段
        for (const key of ['message', 'images', 'attachments', 'thinkingEnabled', 'thinkingLevel',
            'securitySelection', 'modelSelection', 'history', 'systemPrompt', 'outOfBand']) {
            expect(taskBody[key], `生图请求不得携带聊天字段 ${key}`).toBeUndefined();
        }
        // FR-09.3：生图模式不调用聊天链路，也不再使用阻塞的 generate 接口
        expect(calls.filter(call => call.path === '/api/chat/stream')).toHaveLength(0);
        expect(calls.filter(call => call.path === '/api/image/generate')).toHaveLength(0);
        // 任务创建只发生一次（GET /api/image/tasks 是刷新恢复用的活动任务列表）
        expect(calls.filter(call => call.path === '/api/image/tasks'
            && call.method === 'POST')).toHaveLength(1);

        // IMAGE_RESULT 到达后占位卡原位替换为图片卡（同一消息容器内）
        const bubble = page.locator('#chatMessages .image-task-message').last();
        await expect(bubble.locator('.generated-image-card')).toHaveCount(1);
        await expect(bubble.locator('img')).toHaveAttribute('src', '/api/files/' + GENERATED_REFERENCE);
        await expect(bubble.locator('.message-mode-badge')).toContainText('创意生图');
        await expect(bubble.locator('.image-task-card')).toHaveCount(0);
    });

    test('3. 智能修图：未选参考图被拦截；选参考图后 mode=edit 且参考图以 data URL 提交', async ({ page }) => {
        let taskBody = null;
        const { calls } = await bootImageMode(page, {
            history: [],
            taskHandler: (route, body) => {
                taskBody = body;
                return route.fulfill({
                    status: 200, contentType: 'application/json',
                    body: JSON.stringify({
                        taskId: 'img-e2e-3', sessionKey: body.sessionId, operation: 'I2I',
                        executionMode: 'SYNC', status: 'CREATED', phase: 'CREATED',
                        progressSource: 'INDETERMINATE', imageCount: 1, createdAt: Date.now()
                    })
                });
            }
        });
        await enterImageMode(page);
        await page.locator('#chatImageOpEdit').click();
        await expect(page.locator('#chatImageOpEdit')).toHaveAttribute('aria-pressed', 'true');
        await expect(page.locator('#chatImageModeNote')).toContainText('至少一张参考图片');
        // 可见提醒落在参考图按钮上（不新增提示行，§8.4.2 第 3 条）
        await expect(page.locator('#chatImageRefBtn')).toHaveClass(/is-warning/);

        // 未选参考图：提交前拦截，不发请求
        await page.locator('#chatInput').fill('把背景换成雪山，人物保持不变');
        await page.locator('#sendBtn').click();
        await expect(page.locator('#toastContainer')).toContainText('智能修图需要至少一张参考图片');
        expect(taskBody).toBeNull();
        expect(calls.filter(call => call.path === '/api/image/tasks'
            && call.method === 'POST')).toHaveLength(0);

        // 选一张参考图后可以提交，且参考图以图像数据（data URL）进入协议层
        await attachReference(page);
        await expect(page.locator('#chatImageModeNote')).toContainText('已选择 1 张参考图');
        await expect(page.locator('#chatImageRefSummary')).toHaveText('参考图 1');
        await pickImageOption(page, 'chatImageModelTrigger', 'chatImageModelOptions', 'gpt-image-1');
        await page.locator('#sendBtn').click();

        await expect.poll(() => taskBody).not.toBeNull();
        expect(taskBody.mode).toBe('edit');
        expect(Array.isArray(taskBody.referenceImages)).toBe(true);
        expect(taskBody.referenceImages).toHaveLength(1);
        expect(taskBody.referenceImages[0]).toMatch(/^data:image\//);
        // 未勾选遮罩时不发送 mask
        expect(taskBody.mask).toBeUndefined();
        expect(calls.filter(call => call.path === '/api/chat/stream')).toHaveLength(0);
    });

    test('4. 遮罩入口：仅 openai_images + 恰好一张参考图可用，否则给出固定提示', async ({ page }) => {
        await bootImageMode(page, { history: [] });
        await enterImageMode(page);
        await page.locator('#chatImageOpEdit').click();
        const openMore = async () => {
            if (await page.locator('#chatImageMorePopover').isHidden()) {
                await page.locator('#chatImageMoreTrigger').click();
            }
            await expect(page.locator('#chatImageMorePopover')).toBeVisible();
        };
        await openMore();

        // 自动选型（协议未知）：不可用，提示文案照抄需求 FR-11.3
        await expect(page.locator('#chatImageMaskToggle')).toBeDisabled();
        await expect(page.locator('#chatImageMaskNote')).toHaveText(
            '当前模型/配置不支持遮罩编辑，只能按文本尽力修改，不保证主体像素级不变');

        // 选非 openai_images 协议（volc_seedream）：仍不可用
        await pickImageOption(page, 'chatImageModelTrigger', 'chatImageModelOptions', 'seedream-5.0');
        await openMore();
        await expect(page.locator('#chatImageMaskToggle')).toBeDisabled();

        // 选 openai_images 协议但还没有参考图：仍不可用（必须恰好一张）
        await pickImageOption(page, 'chatImageModelTrigger', 'chatImageModelOptions', 'gpt-image-1');
        await openMore();
        await expect(page.locator('#chatImageMaskToggle')).toBeDisabled();

        // openai_images + 恰好一张参考图：可用
        await attachReference(page);
        await openMore();
        await expect(page.locator('#chatImageMaskToggle')).toBeEnabled();
        await expect(page.locator('#chatImageMaskNote')).toContainText('支持遮罩编辑');
        await page.locator('#chatImageMaskToggle').check();
        await expect(page.locator('#chatImageMaskPick')).toBeVisible();

        // “更多”摘要标记已启用的高级项
        await expect(page.locator('#chatImageMoreSummary')).toHaveText('遮罩');

        // 再加一张参考图（变成 2 张）：遮罩回退为不可用，勾选状态被清掉
        await attachReference(page, 'ref2.png', 2);
        await openMore();
        await expect(page.locator('#chatImageMaskToggle')).toBeDisabled();
        await expect(page.locator('#chatImageMaskToggle')).not.toBeChecked();
        await expect(page.locator('#chatImageMaskNote')).toHaveText(
            '当前模型/配置不支持遮罩编辑，只能按文本尽力修改，不保证主体像素级不变');
    });

    test('5. 数量越界在提交前被拦截；任务创建 400 的可读原因原样展示', async ({ page }) => {
        let createCalls = 0;
        const { calls } = await bootImageMode(page, {
            history: [],
            taskHandler: route => {
                createCalls += 1;
                return route.fulfill({
                    status: 400, contentType: 'application/json',
                    body: JSON.stringify({ error: '生图描述（prompt）不能为空' })
                });
            }
        });
        await enterImageMode(page);
        await page.locator('#chatInput').fill('画一只猫');

        // 数量越界（下拉只有 1~4，这里直接把状态推到 5）→ 提交前拦截
        await page.evaluate(() => { window.app._chatImageModeCount = 5; });
        await page.locator('#sendBtn').click();
        await expect(page.locator('#toastContainer')).toContainText('生成数量必须在 1~4 之间，当前：5');
        expect(createCalls).toBe(0);

        // 恢复合法数量：创建端点 400 的原因原样展示，且不产生图片卡片
        await page.evaluate(() => { window.app._chatImageModeCount = 1; });
        await page.locator('#chatInput').fill('画一只猫');
        await page.locator('#sendBtn').click();
        await expect.poll(() => createCalls).toBe(1);
        const errorCard = page.locator('#chatMessages .image-mode-error');
        await expect(errorCard).toBeVisible();
        await expect(errorCard).toContainText('HTTP 400');
        await expect(errorCard).toContainText('生图描述（prompt）不能为空');
        await expect(page.locator('#chatMessages .generated-image-card')).toHaveCount(0);
        expect(calls.filter(call => call.path === '/api/chat/stream')).toHaveLength(0);
        // 创建失败时提示词还给输入框（FR-10.1：一次失败不能吞掉用户输入）
        await expect(page.locator('#chatInput')).toHaveValue('画一只猫');
    });

    test('6. 失败态：IMAGE_FAILURE 事件把占位卡转失败态，可重试，不产生图片卡片', async ({ page }) => {
        const { calls } = await bootImageMode(page, {
            history: [],
            taskHandler: route => route.fulfill({
                status: 200, contentType: 'application/json',
                body: JSON.stringify({
                    taskId: 'img-e2e-6', sessionKey: SESSION_KEY, operation: 'T2I',
                    executionMode: 'SYNC', status: 'CREATED', phase: 'CREATED',
                    progressSource: 'INDETERMINATE', imageCount: 1, createdAt: Date.now()
                })
            }),
            eventsBody: [
                `data: ${JSON.stringify({ type: 'IMAGE_PHASE', taskId: 'img-e2e-6', phase: 'GENERATING', label: '正在生成图片', progressSource: 'INDETERMINATE' })}`,
                `data: ${JSON.stringify({ type: 'IMAGE_FAILURE', taskId: 'img-e2e-6', phase: 'DOWNLOADING', code: 'IMAGE_DOWNLOAD_FAILED', retryable: true, message: '图片已生成，但下载到本地失败，请重试。' })}`,
                'data: [DONE]'
            ].join('\n\n') + '\n\n'
        });
        await enterImageMode(page);
        await page.locator('#chatInput').fill('画一只猫');
        await page.locator('#sendBtn').click();

        const failureCard = page.locator('#chatMessages .image-task-card.is-failed');
        await expect(failureCard).toBeVisible();
        await expect(failureCard).toContainText('图片生成失败');
        await expect(failureCard).toContainText('下载到本地失败');
        await expect(failureCard).toContainText('错误码：IMAGE_DOWNLOAD_FAILED');
        // 失败不得产生任何图片卡片
        await expect(page.locator('#chatMessages .generated-image-card')).toHaveCount(0);
        // 失败卡提供重试入口（重试必须创建新任务）
        await expect(failureCard.locator('[data-image-task-action="retry"]')).toBeVisible();
        expect(calls.filter(call => call.path === '/api/chat/stream')).toHaveLength(0);
    });

    test('7. 生图过程中页面不出现任何百分比；占位卡显示阶段文案', async ({ page }) => {
        await bootImageMode(page, {
            history: [],
            taskHandler: route => route.fulfill({
                status: 200, contentType: 'application/json',
                body: JSON.stringify({
                    taskId: 'img-e2e-7', sessionKey: SESSION_KEY, operation: 'T2I',
                    executionMode: 'SYNC', status: 'CREATED', phase: 'CREATED',
                    progressSource: 'INDETERMINATE', imageCount: 1, createdAt: Date.now()
                })
            }),
            eventsBody: [
                `data: ${JSON.stringify({ type: 'IMAGE_TASK_CREATED', taskId: 'img-e2e-7', operation: 'T2I', executionMode: 'SYNC', count: 1 })}`,
                `data: ${JSON.stringify({ type: 'IMAGE_PHASE', taskId: 'img-e2e-7', phase: 'SUBMITTING', label: '正在提交生图请求', progressSource: 'LOCAL_PHASE' })}`,
                `data: ${JSON.stringify({ type: 'IMAGE_PHASE', taskId: 'img-e2e-7', phase: 'GENERATING', label: '正在生成图片', progressSource: 'LOCAL_PHASE' })}`,
                'data: [DONE]'
            ].join('\n\n') + '\n\n'
        });
        await enterImageMode(page);
        await page.locator('#chatInput').fill('画一只猫');
        await page.locator('#sendBtn').click();

        // 生成过程中：占位卡只有阶段文案与不定进度，绝无百分比
        const card = page.locator('#chatMessages .image-task-card');
        await expect(card).toBeVisible();
        await expect(card).toContainText('正在生成图片');
        await expect(card).not.toContainText('%');
        expect(await page.locator('#chatMessages [role="progressbar"], #chatMessages progress').count()).toBe(0);
        expect(await page.locator('#chatMessages').innerText()).not.toMatch(/\d\s*%/);
    });

    test('8. 历史：mode=image/image_edit 渲染模式徽标 + 提示词 + 图片，刷新后仍在', async ({ page }) => {
        const history = [
            { role: 'user', content: '画一只戴墨镜的橘猫', createdAt: 1757000000010 },
            imageModeMessage('画一只戴墨镜的橘猫', { model: 'seedream-5.0' }),
            { role: 'user', content: '把背景换成雪山', createdAt: 1757000000020 },
            imageModeMessage('把背景换成雪山', {
                mode: 'image_edit', model: 'gpt-image-1',
                promptOriginal: '把背景换成雪山（原始描述）', promptOptimized: true
            })
        ];
        await bootImageMode(page, { history });

        const bubbles = page.locator('#chatMessages .message.assistant');
        await expect(bubbles).toHaveCount(2);
        // 生图与修图各有可辨识徽标；聊天消息不会被误标
        await expect(bubbles.nth(0).locator('.message-mode-badge')).toHaveText(/AI 生图|创意生图/);
        await expect(bubbles.nth(0).locator('.message-image-prompt')).toContainText('画一只戴墨镜的橘猫');
        await expect(bubbles.nth(0).locator('.generated-image-card')).toHaveCount(1);
        await expect(bubbles.nth(1).locator('.message-mode-badge')).toHaveText(/智能修图/);
        await expect(bubbles.nth(1).locator('.message-image-prompt-tag')).toHaveText('已优化');
        // 优化过时必须能在同一条历史里核对原始提示词（FR-10.3）
        await expect(bubbles.nth(1).locator('.message-image-prompt-original'))
            .toContainText('把背景换成雪山（原始描述）');
        await expect(page.locator('#chatMessages .message.user .message-mode-badge')).toHaveCount(0);

        // 刷新后类型、提示词与图片都可恢复
        await page.reload();
        await expect(page.locator('#chatMessages .message.assistant')).toHaveCount(2);
        await expect(page.locator('#chatMessages .message-mode-badge').first()).toHaveText(/AI 生图|创意生图/);
        await expect(page.locator('#chatMessages .generated-image-card')).toHaveCount(2);
        await expect(page.locator('#chatMessages .message-image-prompt-original')).toHaveCount(1);
    });

    test('9. 聊天模式发送：请求体不含 imageModel，仍走聊天链路', async ({ page }) => {
        let chatBody = null;
        const { calls } = await bootImageMode(page, { history: [] });
        await page.route('**/api/chat/stream', route => {
            chatBody = route.request().postDataJSON();
            route.fulfill({
                status: 200, contentType: 'text/event-stream',
                body: 'data: {"type":"CONTENT","content":"好"}\n\ndata: [DONE]\n\n'
            });
        });
        await page.locator('#chatInput').fill('你好');
        await page.locator('#sendBtn').click();

        await expect.poll(() => chatBody).not.toBeNull();
        expect(chatBody.message).toBe('你好');
        // FR-09.4：生图模型选择只在生图模式生效，聊天请求不再携带 imageModel
        expect(chatBody.modelSelection?.imageModel).toBeUndefined();
        expect(calls.filter(call => call.path === '/api/image/generate')).toHaveLength(0);
    });

    test('10. 任务受理成功后清除本次参考图，任务卡保留参考图摘要（需求 2026-09-30 FR-01）', async ({ page }) => {
        let submittedRefCount = 0;
        const { calls } = await bootImageMode(page, {
            history: [],
            taskHandler: (route, body) => {
                submittedRefCount = Array.isArray(body.referenceImages) ? body.referenceImages.length : 0;
                return route.fulfill({
                    status: 200, contentType: 'application/json',
                    body: JSON.stringify({
                        taskId: 'img-cleanup-1', sessionKey: SESSION_KEY, operation: 'I2I',
                        executionMode: 'SYNC', status: 'CREATED', phase: 'CREATED',
                        progressSource: 'INDETERMINATE', imageCount: 1, createdAt: Date.now()
                    })
                });
            },
            // 只推阶段不推结果：占位卡保留，便于断言其参考图摘要（不被结果事件替换）
            eventsBody: [
                `data: ${JSON.stringify({ type: 'IMAGE_PHASE', taskId: 'img-cleanup-1', phase: 'GENERATING', label: '正在生成图片', progressSource: 'INDETERMINATE' })}`,
                'data: [DONE]'
            ].join('\n\n') + '\n\n'
        });
        await enterImageMode(page);
        await attachReference(page);            // 先选参考图，避免点击修图时弹出文件选择器
        await page.locator('#chatImageOpEdit').click();
        await expect(page.locator('#chatImagePreview .preview-item')).toHaveCount(1);
        await page.locator('#chatInput').fill('把背景换成雪山');
        await page.locator('#sendBtn').click();

        // 服务端受理后：参考图从输入区消失，预览 DOM 同步清空
        await expect.poll(() => submittedRefCount).toBe(1);
        await expect(page.locator('#chatImagePreview')).toBeHidden();
        await expect(page.locator('#chatImagePreview .preview-item')).toHaveCount(0);
        // 任务卡保留参考图摘要（来自提交快照，不依赖待发送区现状）
        const wrap = page.locator('#chatMessages .image-task-message');
        await expect(wrap.locator('.image-task-subtitle')).toContainText('已附 1 张参考图');
        expect(calls.filter(call => call.path === '/api/chat/stream')).toHaveLength(0);
    });

    test('11. 任务创建失败保留参考图并恢复提示词（需求 2026-09-30 FR-01）', async ({ page }) => {
        await bootImageMode(page, {
            history: [],
            taskHandler: route => route.fulfill({
                status: 400, contentType: 'application/json',
                body: JSON.stringify({ error: '生成数量必须在 1~4 之间，当前：9' })
            })
        });
        await enterImageMode(page);
        await attachReference(page);
        await page.locator('#chatImageOpEdit').click();
        await page.locator('#chatInput').fill('把背景换成雪山');
        await page.locator('#sendBtn').click();

        // 失败：参考图保留、Prompt 恢复，可直接再次提交
        await expect(page.locator('#chatMessages .image-mode-error')).toBeVisible();
        await expect(page.locator('#chatImagePreview .preview-item')).toHaveCount(1);
        await expect(page.locator('#chatInput')).toHaveValue('把背景换成雪山');
    });

    test('12. 任务卡渲染参考图缩略图（MCH-01）：提交后即时展示，数量与「已附 N 张」一致', async ({ page }) => {
        await bootImageMode(page, {
            history: [],
            taskHandler: (route, body) => route.fulfill({
                status: 200, contentType: 'application/json',
                body: JSON.stringify({
                    taskId: 'img-ref-1', sessionKey: body.sessionId, operation: 'I2I',
                    executionMode: 'SYNC', status: 'CREATED', phase: 'CREATED',
                    progressSource: 'INDETERMINATE', imageCount: 1, createdAt: Date.now()
                })
            }),
            // 只推阶段不推结果：占位卡保留，缩略图不被结果事件替换
            eventsBody: [
                `data: ${JSON.stringify({ type: 'IMAGE_PHASE', taskId: 'img-ref-1', phase: 'GENERATING', label: '正在生成图片', progressSource: 'INDETERMINATE' })}`,
                'data: [DONE]'
            ].join('\n\n') + '\n\n'
        });
        await enterImageMode(page);
        await attachReference(page);
        await page.locator('#chatImageOpEdit').click();
        await page.locator('#chatInput').fill('把背景换成雪山');
        await page.locator('#sendBtn').click();

        const wrap = page.locator('#chatMessages .image-task-message');
        await expect(wrap.locator('.image-task-subtitle')).toContainText('已附 1 张参考图');
        // 缩略图与副标题同源：数量一致，alt 标注序号
        const thumb = wrap.locator('.image-task-refs img');
        await expect(thumb).toHaveCount(1);
        await expect(thumb.first()).toHaveAttribute('alt', '参考图 1/1');
        await expect(thumb.first()).toHaveAttribute('src', /^data:image\//);
    });

    test('13. 历史恢复参考图缩略图（MCH-01/03）：刷新后仍从历史记录回放', async ({ page }) => {
        const refReference = 'uploads/reference-images/histref01.png';
        const history = [
            { role: 'user', content: '把背景换成雪山', createdAt: 1757000000030 },
            {
                role: 'assistant', content: '图片生成失败', mode: 'image_edit',
                imagePrompt: '把背景换成雪山', imageStatus: 'failed',
                imageErrorCode: 'PROVIDER_TIMEOUT',
                images: [], imageMetas: [],
                referenceImages: [refReference],
                createdAt: 1757000000040
            }
        ];
        await bootImageMode(page, { history });

        // 失败历史条目同样保留参考图展示；受控引用解析为 /api/files/...
        const bubble = page.locator('#chatMessages .message.assistant').first();
        const thumb = bubble.locator('.image-task-refs img');
        await expect(thumb).toHaveCount(1);
        await expect(thumb.first()).toHaveAttribute('src', '/api/files/' + refReference);
        await expect(thumb.first()).toHaveAttribute('alt', '参考图 1/1');
        await expect(bubble.locator('.image-task-card')).toHaveClass(/is-failed/);

        // 刷新后仍能从历史恢复
        await page.reload();
        await expect(page.locator('#chatMessages .message.assistant .image-task-refs img')).toHaveCount(1);
    });

    test('14. 恢复任务的重试带参考图（MCH-04）：受控引用先转回 data URL 再提交', async ({ page }) => {
        const refReference = 'uploads/reference-images/restored01.png';
        const retryBodies = [];
        await bootImageMode(page, {
            history: [],
            // 刷新恢复：进行中的 I2I 任务，参考图是任务详情投影的受控引用
            activeTasks: [{
                taskId: 'img-restored-1', sessionKey: SESSION_KEY, operation: 'I2I',
                executionMode: 'SYNC', status: 'RUNNING', phase: 'GENERATING',
                phaseLabel: '正在生成图片', progressSource: 'INDETERMINATE',
                hasReferenceImage: true, referenceCount: 1, referenceImages: [refReference],
                prompt: '把背景换成雪山', imageCount: 1, createdAt: Date.now()
            }],
            eventsBody: (route) => {
                const match = route.request().url().match(/tasks\/([^/]+)\/events/);
                const taskId = match ? match[1] : '';
                if (taskId !== 'img-restored-1') return 'data: [DONE]\n\n';
                return [
                    `data: ${JSON.stringify({ type: 'IMAGE_FAILURE', taskId, code: 'PROVIDER_TIMEOUT', message: '供应商轮询超时', retryable: true })}`,
                    'data: [DONE]'
                ].join('\n\n') + '\n\n';
            },
            taskHandler: (route, body) => {
                retryBodies.push(body);
                return route.fulfill({
                    status: 200, contentType: 'application/json',
                    body: JSON.stringify({
                        taskId: 'img-retry-2', sessionKey: body.sessionId, operation: 'I2I',
                        executionMode: 'SYNC', status: 'CREATED', phase: 'CREATED',
                        progressSource: 'INDETERMINATE', imageCount: 1, createdAt: Date.now()
                    })
                });
            }
        });

        // 恢复的占位卡：缩略图来自受控引用
        const wrap = page.locator('#chatMessages .image-task-message');
        const thumb = wrap.locator('.image-task-refs img');
        await expect(thumb).toHaveCount(1);
        await expect(thumb.first()).toHaveAttribute('src', '/api/files/' + refReference);

        // 任务失败 → 点重试 → 重试请求体的参考图必须是 data URL，不能回发引用路径
        await expect(wrap.locator('.image-task-error')).toBeVisible();
        await wrap.locator('[data-image-task-action="retry"]').click();
        await expect.poll(() => retryBodies.length).toBe(1);
        expect(retryBodies[0].mode).toBe('edit');
        expect(retryBodies[0].referenceImages).toHaveLength(1);
        expect(retryBodies[0].referenceImages[0]).toMatch(/^data:image\/png;base64,/);
    });
});
