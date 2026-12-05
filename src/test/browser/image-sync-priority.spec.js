const { test, expect } = require('@playwright/test');
const { installApiFixtures } = require('./support/console-api-fixtures');

/**
 * 生图执行模式与同步优先方案（需求文档 2026-09-29）前端部分。
 *
 * 覆盖：
 * - §6.1 异步执行方式的醒目提示（仅选中异步时可见，文案照抄需求）；
 * - §6.2 复制异步模型时的显式提示，切回同步提交 imageExecution: null；
 * - FR-02 仅生图模型（type=image）不进对话模型下拉，异常配置给出可读提示。
 *
 * 已移除（需求 §14 取代 §6.3）：聊天链路内的生图占位卡用例（TOOL_START(generate_image)
 * / IMAGE_PROGRESS / IMAGE）——generate_image 不再注册、聊天链路不再发出这些事件。
 * 生图与修图的端到端用例改由 image-mode.spec.js 覆盖（POST /api/image/generate）。
 *
 * 后端契约（照抄，不改后端）：
 * - POST /api/models 的 imageExecution 字段：null = 清空回同步，缺失 = 保持现状。
 */

const CCTQ_ASYNC_TASK = {
    protocol: 'rest_json_task',
    submit: { method: 'POST', path: '/v1/images/generations', add_json_fields: { async: true } },
    response: { task_id_path: '$.id', poll_url_path: '$.poll_url', pending_status_path: '$.status' },
    poll: {
        method: 'GET', path_template: '/v1/images/tasks/{task_id}', poll_base_url: '',
        interval_ms: 3000, timeout_ms: 300000, max_attempts: 100,
        pending_statuses: ['queued', 'in_progress'],
        success_statuses: ['completed'], failure_statuses: ['failed']
    },
    result: {
        images_path: '$.result.data', image_url_path: '$.url', b64_path: '$.b64_json',
        mime_type_path: '', expires_at_path: '$.expires_at', error_path: '$.error.message'
    },
    extra_allowed_hosts: [], allow_insecure_http: false
};

const MODELS = [
    {
        name: 'qwen3-max', provider: 'aliyun', model: 'qwen3-max', authorized: true,
        type: 'text', imageCapabilities: [], maxContextSize: 128000
    },
    {
        name: 'gpt-4o', provider: 'openai', model: 'gpt-4o', authorized: true,
        supportsVision: true, type: 'multimodal', imageCapabilities: [], maxContextSize: 128000
    },
    {
        // 仅生图模型：FR-02 要求它不出现在任何对话模型下拉里
        name: 'seedream-5.0', provider: 'volcengine', model: 'doubao-seedream-5-0', authorized: true,
        type: 'image', imageCapabilities: ['t2i'], imageProtocol: 'volc_seedream', costPerImage: 0.02
    },
    {
        // 已配置异步执行的生图模型：复制弹窗必须给出显式提示
        name: 'gpt-image-1', provider: 'openai', model: 'gpt-image-1', authorized: true,
        supportsVision: true, type: 'multimodal', imageCapabilities: ['t2i', 'i2i'],
        imageProtocol: 'openai_images', costPerImage: 0.04,
        imageExecution: { mode: 'async', async_task: CCTQ_ASYNC_TASK }
    }
];

const PROVIDERS = [
    { name: 'aliyun', displayName: 'Aliyun', authorized: true, apiBase: 'https://dashscope.aliyuncs.com/compatible-mode/v1' },
    { name: 'openai', displayName: 'OpenAI', authorized: true, apiBase: 'https://api.openai.com/v1' },
    { name: 'volcengine', displayName: 'Volcengine', authorized: true, apiBase: 'https://ark.cn-beijing.volces.com/api/v3' }
];

const BASE_CONFIG = { provider: 'aliyun', model: 'qwen3-max', visionModel: '' };

const FIXTURES = {
    '/api/providers': PROVIDERS,
    '/api/models': MODELS,
    '/api/config/model': BASE_CONFIG
};

/** 打开模型管理页。 */
async function bootModelsPage(page, overrides = {}) {
    await installApiFixtures(page, Object.assign({}, FIXTURES, overrides));
    await page.goto('/');
    await page.evaluate(() => { window.location.hash = '#model-management'; });
    await expect(page.locator('#modelsMgmtTableBody')).toBeVisible();
}

/** 记录模型写请求（POST/PUT/DELETE）与请求体。 */
async function recordModelWrites(page) {
    const writes = [];
    await page.route(/\/api\/models(\/|\?|$)/, async route => {
        const method = route.request().method();
        if (method !== 'GET') {
            writes.push({
                method,
                url: new URL(route.request().url()).pathname,
                body: route.request().postDataJSON()
            });
        }
        return route.fallback();
    });
    return writes;
}

test.describe('生图执行模式与同步优先（需求 §6.1/§6.2/§6.3、FR-02）', () => {

    test('d. 复制异步模型：弹窗给出异步配置提示，切回同步后提交 imageExecution: null', async ({ page }) => {
        await bootModelsPage(page);
        const writes = await recordModelWrites(page);

        // 异步来源模型：弹窗必须明说异步配置被一起复制了
        await page.locator('#modelTabImage').click();
        await page.locator('#modelsImageTableBody tr', { hasText: 'gpt-image-1' })
            .locator('button', { hasText: '复制' }).click();
        await expect(page.locator('#modal')).toHaveClass(/active/);
        await expect(page.locator('#modalExecAsync')).toBeChecked();
        const copyNotice = page.locator('#modalCopyAsyncNotice');
        await expect(copyNotice).toBeVisible();
        await expect(copyNotice).toContainText('已复制原模型');
        await expect(copyNotice).toContainText('异步执行配置');

        // 切回同步：提示消失，保存时显式清空异步配置
        await page.locator('#modalExecSync').check();
        await expect(copyNotice).toBeHidden();
        await expect(page.locator('#modalAsyncConfig')).toBeHidden();
        await page.locator('#modalConfirm').click();
        await expect(page.locator('#modal')).not.toHaveClass(/active/);
        await expect.poll(() => writes.length).toBe(1);
        expect(writes[0].method).toBe('POST');
        expect(Object.prototype.hasOwnProperty.call(writes[0].body, 'imageExecution')).toBe(true);
        expect(writes[0].body.imageExecution).toBeNull();
    });

    test('d2. 复制同步模型：不出现异步配置提示', async ({ page }) => {
        await bootModelsPage(page);
        await page.locator('#modelTabImage').click();
        await page.locator('#modelsImageTableBody tr', { hasText: 'seedream-5.0' })
            .locator('button', { hasText: '复制' }).click();
        await expect(page.locator('#modal')).toHaveClass(/active/);
        await expect(page.locator('#modalExecSync')).toBeChecked();
        await expect(page.locator('#modalCopyAsyncNotice')).toHaveCount(0);
    });

    test('e. 异步警示：选中异步时可见（文案照抄需求），同步时不显示', async ({ page }) => {
        await bootModelsPage(page);
        await page.locator('#modelTabImage').click();
        await page.locator('#modelsImageTableBody tr', { hasText: 'seedream-5.0' })
            .locator('button', { hasText: '编辑' }).click();
        await expect(page.locator('#modal')).toHaveClass(/active/);

        const warning = page.locator('#modalEditAsyncWarning');
        await expect(page.locator('#modalEditExecSync')).toBeChecked();
        await expect(warning).toBeHidden();

        await page.locator('#modalEditExecAsync').check();
        await expect(warning).toBeVisible();
        await expect(warning).toContainText(
            '异步是供应商/模型特定的可选协议，不是所有图片模型的通用默认。请确认该模型的异步提交、轮询和结果接口真实可用。');
        // 醒目提示不能只是灰色小字：走 warning 令牌的独立提示块
        await expect(warning).toHaveClass(/image-exec-warning/);
        await expect(page.locator('#modalEditAsyncConfig')).toBeVisible();

        await page.locator('#modalEditExecSync').check();
        await expect(warning).toBeHidden();
    });

    test('f. 对话模型下拉排除 type=image 的仅生图模型，multimodal 保留', async ({ page }) => {
        await installApiFixtures(page, FIXTURES);
        await page.goto('/');
        await expect(page.locator('#chatInput')).toBeVisible();

        await page.locator('#chatModelTrigger').click();
        const popover = page.locator('#chatModelPopover');
        await expect(popover).toBeVisible();

        // 仅生图模型不在对话模型选项里；text 与 multimodal 都在
        await expect(popover.locator('input[name="chatModelChoice"][value="seedream-5.0"]')).toHaveCount(0);
        await expect(popover.locator('input[name="chatModelChoice"][value="qwen3-max"]')).toHaveCount(1);
        await expect(popover.locator('input[name="chatModelChoice"][value="gpt-4o"]')).toHaveCount(1);
        await expect(popover.locator('#chatModelImageOnlyWarning')).toBeHidden();
        // FR-09.4：对话模型弹层里不再有"点名生图模型"的 Tab 与角标
        await expect(page.locator('#chatModelTabImage')).toHaveCount(0);
        await expect(page.locator('#chatModelTriggerImage')).toHaveCount(0);
        await expect(popover.locator('input[name="chatImageModelChoice"]')).toHaveCount(0);
    });

    test('f2. 环境默认模型是仅生图模型（异常配置）时给出可读提示而不是静默显示', async ({ page }) => {
        await installApiFixtures(page, Object.assign({}, FIXTURES, {
            '/api/config/model': { provider: 'volcengine', model: 'seedream-5.0', visionModel: '' }
        }));
        await page.goto('/');
        await expect(page.locator('#chatInput')).toBeVisible();

        await expect(page.locator('#chatModelTriggerText'))
            .toHaveText('模型：seedream-5.0（仅生图模型，不能用于对话）');
        await page.locator('#chatModelTrigger').click();
        const warning = page.locator('#chatModelPopover #chatModelImageOnlyWarning');
        await expect(warning).toBeVisible();
        await expect(warning).toContainText('仅生图模型');
        await expect(warning).toContainText('不能用于对话');
    });

    test('g. 设置页主模型与子代理模型下拉同样排除仅生图模型', async ({ page }) => {
        await installApiFixtures(page, FIXTURES);
        await page.goto('/');
        await page.evaluate(() => { window.location.hash = '#models'; });
        await expect(page.locator('#modelSelect')).toBeVisible();

        const modelOptions = page.locator('#modelSelect option');
        await expect(modelOptions.filter({ hasText: 'Qwen3 Max' })).toHaveCount(1);
        expect(await page.locator('#modelSelect option').evaluateAll(
            els => els.map(el => el.value))).toEqual(['', 'qwen3-max']);

        // 子代理下拉：先选提供商，模型项里也不能有仅生图模型
        await page.locator('#subagentProviderSelect').selectOption('volcengine');
        const subagentOptions = page.locator('#subagentModelSelect option');
        await expect(subagentOptions).toHaveCount(1); // 只剩「选择模型」占位项
        expect(await page.locator('#subagentModelSelect option').evaluateAll(
            els => els.map(el => el.value))).toEqual(['']);
    });

});
