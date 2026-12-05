const { test, expect } = require('@playwright/test');
const { installApiFixtures } = require('./support/console-api-fixtures');

/**
 * 异步生图执行配置 UI（需求文档 2026-09-29「异步生图通用配置与模型模式切换」）。
 *
 * 覆盖：执行方式单选（同步默认）、异步受控配置区、CCTQ/RightAPI 预设、
 * 客户端校验（镜像服务端）、提交体 imageExecution 结构、编辑回填、
 * 切回同步的显式清空、列表/详情展示，以及"测试配置"必须由用户点击才发起。
 *
 * 后端契约（照抄，不改后端）：
 * - POST /api/models 与 PUT /api/models/{name} 的可选字段 imageExecution，
 *   外层 camelCase、内层全部 snake_case（与 config.json 一致）；
 * - imageExecution: null = 清空回同步；字段缺失 = 保持现状；
 * - GET /api/models 仅在已配置时回显 imageExecution；
 * - POST /api/models/{name}/test-image 真实提交一次任务并轮询，返回
 *   {ok, category, message, elapsedMs}，会计费，因此必须先确认。
 */

/** CCTQ 样例：提交注入 async:true，轮询地址由提交响应的 $.poll_url 给出。 */
const CCTQ_ASYNC_TASK = {
    protocol: 'rest_json_task',
    submit: {
        method: 'POST',
        path: '/v1/images/generations',
        add_json_fields: { async: true }
    },
    response: {
        task_id_path: '$.id',
        poll_url_path: '$.poll_url',
        pending_status_path: '$.status'
    },
    poll: {
        method: 'GET',
        path_template: '/v1/images/tasks/{task_id}',
        poll_base_url: '',
        interval_ms: 3000,
        timeout_ms: 300000,
        max_attempts: 100,
        pending_statuses: ['queued', 'in_progress'],
        success_statuses: ['completed'],
        failure_statuses: ['failed']
    },
    result: {
        images_path: '$.result.data',
        image_url_path: '$.url',
        b64_path: '$.b64_json',
        mime_type_path: '',
        expires_at_path: '$.expires_at',
        error_path: '$.error.message'
    },
    extra_allowed_hosts: [],
    allow_insecure_http: false
};

const MODELS = [
    {
        name: 'qwen3-max', provider: 'aliyun', model: 'qwen3-max', authorized: true,
        type: 'text', imageCapabilities: [], maxContextSize: 128000
    },
    {
        name: 'seedream-5.0', provider: 'volcengine', model: 'doubao-seedream-5-0', authorized: true,
        type: 'image', imageCapabilities: ['t2i'], imageProtocol: 'volc_seedream', costPerImage: 0.02
    },
    {
        // 已配置异步执行：编辑弹窗必须按 imageExecution 回填，列表/详情显示异步徽标与摘要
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

const BASE_CONFIG = { provider: 'openai', model: 'qwen3-max', visionModel: '' };

const FIXTURES = {
    '/api/providers': PROVIDERS,
    '/api/models': MODELS,
    '/api/config/model': BASE_CONFIG
};

async function bootModelsPage(page, overrides = {}) {
    await installApiFixtures(page, Object.assign({}, FIXTURES, overrides));
    await page.goto('/');
    await page.evaluate(() => { window.location.hash = '#model-management'; });
    await expect(page.locator('#modelsMgmtTableBody')).toBeVisible();
}

/**
 * 记录模型写请求（POST/PUT/DELETE）与请求体，用于证明"走的同一个接口"以及
 * "校验失败时一个请求都没发出去"。与 model-management.optimization.spec.js 同口径。
 */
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

/** 打开生图 Tab 下某个模型的编辑弹窗。 */
async function openImageModelEdit(page, modelName) {
    await page.locator('#modelTabImage').click();
    await page.locator('#modelsImageTableBody tr', { hasText: modelName })
        .locator('button', { hasText: '编辑' }).click();
    await expect(page.locator('#modal')).toHaveClass(/active/);
}

test.describe('异步生图执行配置 UI（需求 §6 / §7.2）', () => {
    test('a. 默认同步：生图模型编辑弹窗选中「同步」，异步配置区隐藏', async ({ page }) => {
        await bootModelsPage(page);
        await openImageModelEdit(page, 'seedream-5.0');

        await expect(page.locator('#modalEditExecSync')).toBeChecked();
        await expect(page.locator('#modalEditExecAsync')).not.toBeChecked();
        // 未选异步时受控配置区整体不可见（不是"看得见但灰掉"）
        await expect(page.locator('#modalEditAsyncConfig')).toBeHidden();
        await expect(page.locator('#modalEditExecTaskIdPath')).toBeHidden();
    });

    test('b. 切到异步：配置区展开；必填缺失时前端拦截且不发任何写请求', async ({ page }) => {
        await bootModelsPage(page);
        const writes = await recordModelWrites(page);

        await page.locator('#modelTabImage').click();
        await page.locator('#addModelMgmtBtn').click();
        await page.locator('#modalModelName').fill('async-missing');
        await page.locator('#modalModelProvider').selectOption('openai');
        await page.locator('#modalActualModel').fill('gpt-image-x');
        await page.locator('#modalCapT2I').check();
        await page.locator('#modalImageProtocol').selectOption('openai_images');
        await expect(page.locator('#modalAsyncConfig')).toBeHidden();

        await page.locator('#modalExecAsync').check();
        await expect(page.locator('#modalAsyncConfig')).toBeVisible();
        await expect(page.locator('#modalExecTaskProtocol')).toHaveValue('rest_json_task');
        await expect(page.locator('#modalExecIntervalMs')).toHaveValue('3000');
        await expect(page.locator('#modalExecMaxAttempts')).toHaveValue('100');

        // 提交路径为空 → 拦下，且不产生 POST
        await page.locator('#modalConfirm').click();
        await expect(page.locator('#toastContainer')).toContainText('异步配置缺少提交路径');
        await expect(page.locator('#modal')).toHaveClass(/active/);
        expect(writes).toHaveLength(0);

        // 补上提交路径、任务 ID 路径仍为空 → 继续拦下
        await page.locator('#modalExecSubmitPath').fill('/v1/images/generations');
        await page.locator('#modalConfirm').click();
        await expect(page.locator('#toastContainer')).toContainText('任务 ID 字段路径');
        expect(writes).toHaveLength(0);

        // 字段路径用了数组下标（后端会拒绝的注入原语）→ 前端先拦
        await page.locator('#modalExecTaskIdPath').fill('$.data[0].id');
        await page.locator('#modalConfirm').click();
        await expect(page.locator('#toastContainer')).toContainText('不支持 [0] 下标与 * 通配符');
        expect(writes).toHaveLength(0);

        // 状态集合重叠 → 拦下
        await page.locator('#modalExecTaskIdPath').fill('$.id');
        await page.locator('#modalExecPollUrlPath').fill('$.poll_url');
        await page.locator('#modalExecPathTemplate').fill('/v1/images/tasks/{task_id}');
        await page.locator('#modalExecImagesPath').fill('$.result.data');
        await page.locator('#modalExecPendingStatuses').fill('queued, completed');
        await page.locator('#modalExecSuccessStatuses').fill('completed');
        await page.locator('#modalExecFailureStatuses').fill('failed');
        await page.locator('#modalConfirm').click();
        await expect(page.locator('#toastContainer')).toContainText('状态集合不得重叠');
        expect(writes).toHaveLength(0);

        // 模板占位符不在白名单 → 拦下
        await page.locator('#modalExecPendingStatuses').fill('queued, in_progress');
        await page.locator('#modalExecPathTemplate').fill('/v1/tasks/{job_id}');
        await page.locator('#modalConfirm').click();
        await expect(page.locator('#toastContainer')).toContainText('只允许占位符');
        expect(writes).toHaveLength(0);

        // 全部补齐后可以提交（POST 走的是同一个 /api/models）
        await page.locator('#modalExecPathTemplate').fill('/v1/images/tasks/{task_id}');
        await page.locator('#modalConfirm').click();
        await expect(page.locator('#modal')).not.toHaveClass(/active/);
        expect(writes).toHaveLength(1);
        expect(writes[0].method).toBe('POST');
        expect(writes[0].body.imageExecution.mode).toBe('async');
    });

    test('c. CCTQ 预设回填后提交，请求体携带完整 imageExecution 结构', async ({ page }) => {
        await bootModelsPage(page);
        const writes = await recordModelWrites(page);

        await page.locator('#modelTabImage').click();
        await page.locator('#addModelMgmtBtn').click();
        await page.locator('#modalModelName').fill('cctq-async');
        await page.locator('#modalModelProvider').selectOption('openai');
        await page.locator('#modalActualModel').fill('cctq-image');
        await page.locator('#modalCapT2I').check();
        await page.locator('#modalImageProtocol').selectOption('openai_images');
        await page.locator('#modalExecAsync').check();
        await page.locator('#modalPresetCctq').click();

        // 预设回填的是可见表单字段（不是塞一段隐藏 JSON），保存后仍是结构化配置
        await expect(page.locator('#modalExecTaskIdPath')).toHaveValue('$.id');
        await expect(page.locator('#modalExecPollUrlPath')).toHaveValue('$.poll_url');
        await expect(page.locator('#modalExecPathTemplate')).toHaveValue('/v1/images/tasks/{task_id}');
        await expect(page.locator('#modalExecPendingStatuses')).toHaveValue('queued, in_progress');
        await expect(page.locator('#modalExecSuccessStatuses')).toHaveValue('completed');
        await expect(page.locator('#modalExecFailureStatuses')).toHaveValue('failed');
        await expect(page.locator('#modalExecImagesPath')).toHaveValue('$.result.data');
        await expect(page.locator('#modalExecAddAsync')).toBeChecked();
        await expect(page.locator('#modalExecInsecureHttp')).not.toBeChecked();

        await page.locator('#modalConfirm').click();
        await expect(page.locator('#modal')).not.toHaveClass(/active/);

        expect(writes).toHaveLength(1);
        expect(writes[0].method).toBe('POST');
        expect(writes[0].url).toBe('/api/models');
        expect(writes[0].body.type).toBe('image');
        expect(writes[0].body.imageProtocol).toBe('openai_images');

        const exec = writes[0].body.imageExecution;
        expect(exec.mode).toBe('async');
        expect(exec.async_task.protocol).toBe('rest_json_task');
        expect(exec.async_task.submit).toEqual({
            method: 'POST',
            path: '/v1/images/generations',
            add_json_fields: { async: true }
        });
        expect(exec.async_task.response.task_id_path).toBe('$.id');
        expect(exec.async_task.response.poll_url_path).toBe('$.poll_url');
        expect(exec.async_task.poll.method).toBe('GET');
        expect(exec.async_task.poll.path_template).toBe('/v1/images/tasks/{task_id}');
        expect(exec.async_task.poll.interval_ms).toBe(3000);
        expect(exec.async_task.poll.timeout_ms).toBe(300000);
        expect(exec.async_task.poll.max_attempts).toBe(100);
        expect(exec.async_task.poll.pending_statuses).toEqual(['queued', 'in_progress']);
        expect(exec.async_task.poll.success_statuses).toEqual(['completed']);
        expect(exec.async_task.poll.failure_statuses).toEqual(['failed']);
        expect(exec.async_task.result.images_path).toBe('$.result.data');
        expect(exec.async_task.result.image_url_path).toBe('$.url');
        expect(exec.async_task.result.expires_at_path).toBe('$.expires_at');
        expect(exec.async_task.result.error_path).toBe('$.error.message');
        expect(exec.async_task.extra_allowed_hosts).toEqual([]);
        expect(exec.async_task.allow_insecure_http).toBe(false);
    });

    test('c2. RightAPI 预设：轮询基址取站点根（不含 /draw），MIME 留空', async ({ page }) => {
        await bootModelsPage(page, {
            '/api/providers': [
                { name: 'rightapi', displayName: 'RightAPI', authorized: true, apiBase: 'https://api.rightapi.example.com/draw' },
                ...PROVIDERS
            ]
        });

        await page.locator('#modelTabImage').click();
        await page.locator('#addModelMgmtBtn').click();
        await page.locator('#modalModelProvider').selectOption('rightapi');
        await page.locator('#modalCapT2I').check();
        await page.locator('#modalImageProtocol').selectOption('openai_images');
        await page.locator('#modalExecAsync').check();
        await page.locator('#modalPresetRightApi').click();

        await expect(page.locator('#modalExecTaskIdPath')).toHaveValue('$.task_id');
        await expect(page.locator('#modalExecPollBaseUrl')).toHaveValue('https://api.rightapi.example.com');
        await expect(page.locator('#modalExecPathTemplate')).toHaveValue('/v1/tasks/{task_id}');
        await expect(page.locator('#modalExecPendingStatuses')).toHaveValue('queued, in_progress, processing');
        await expect(page.locator('#modalExecImagesPath')).toHaveValue('$.data');
        await expect(page.locator('#modalExecMimeTypePath')).toHaveValue('');
    });

    test('d. 编辑回填：带 imageExecution 的模型正确回填执行方式与全部字段', async ({ page }) => {
        await bootModelsPage(page);
        await openImageModelEdit(page, 'gpt-image-1');

        await expect(page.locator('#modalEditExecAsync')).toBeChecked();
        await expect(page.locator('#modalEditExecSync')).not.toBeChecked();
        await expect(page.locator('#modalEditAsyncConfig')).toBeVisible();
        await expect(page.locator('#modalEditExecTaskProtocol')).toHaveValue('rest_json_task');
        await expect(page.locator('#modalEditExecSubmitPath')).toHaveValue('/v1/images/generations');
        await expect(page.locator('#modalEditExecAddAsync')).toBeChecked();
        await expect(page.locator('#modalEditExecTaskIdPath')).toHaveValue('$.id');
        await expect(page.locator('#modalEditExecPollUrlPath')).toHaveValue('$.poll_url');
        await expect(page.locator('#modalEditExecPathTemplate')).toHaveValue('/v1/images/tasks/{task_id}');
        await expect(page.locator('#modalEditExecPollBaseUrl')).toHaveValue('');
        await expect(page.locator('#modalEditExecIntervalMs')).toHaveValue('3000');
        await expect(page.locator('#modalEditExecTimeoutMs')).toHaveValue('300000');
        await expect(page.locator('#modalEditExecMaxAttempts')).toHaveValue('100');
        await expect(page.locator('#modalEditExecPendingStatuses')).toHaveValue('queued, in_progress');
        await expect(page.locator('#modalEditExecSuccessStatuses')).toHaveValue('completed');
        await expect(page.locator('#modalEditExecFailureStatuses')).toHaveValue('failed');
        await expect(page.locator('#modalEditExecImagesPath')).toHaveValue('$.result.data');
        await expect(page.locator('#modalEditExecImageUrlPath')).toHaveValue('$.url');
        await expect(page.locator('#modalEditExecExpiresAtPath')).toHaveValue('$.expires_at');
        await expect(page.locator('#modalEditExecErrorPath')).toHaveValue('$.error.message');
        await expect(page.locator('#modalEditExecInsecureHttp')).not.toBeChecked();
        // i2i + async 组合：面板给出首期限制提示
        await expect(page.locator('#modalEditAsyncI2IHint')).toBeVisible();
    });

    test('e. 同步模型提交时请求体不带 async_task（显式 null，兼容回归）', async ({ page }) => {
        await bootModelsPage(page);
        const writes = await recordModelWrites(page);

        await openImageModelEdit(page, 'seedream-5.0');
        await expect(page.locator('#modalEditExecSync')).toBeChecked();
        await page.locator('#modalEditDescription').fill('同步生图模型');
        await page.locator('#modalConfirm').click();
        await expect(page.locator('#modal')).not.toHaveClass(/active/);

        expect(writes).toHaveLength(1);
        expect(writes[0].method).toBe('PUT');
        expect(writes[0].url).toBe('/api/models/seedream-5.0');
        // 同步 = 显式 null（后端契约：null 清空回同步；缺字段=保持现状）
        expect(writes[0].body.imageExecution).toBeNull();
        expect(JSON.stringify(writes[0].body)).not.toContain('async_task');
    });

    test('e2. 已有异步模型切回同步：提交 imageExecution:null 真正清空旧配置', async ({ page }) => {
        await bootModelsPage(page);
        const writes = await recordModelWrites(page);

        await openImageModelEdit(page, 'gpt-image-1');
        await expect(page.locator('#modalEditExecAsync')).toBeChecked();

        await page.locator('#modalEditExecSync').check();
        await expect(page.locator('#modalEditAsyncConfig')).toBeHidden();
        await page.locator('#modalConfirm').click();
        await expect(page.locator('#modal')).not.toHaveClass(/active/);

        expect(writes).toHaveLength(1);
        expect(writes[0].method).toBe('PUT');
        expect(writes[0].body.imageExecution).toBeNull();
        expect(JSON.stringify(writes[0].body)).not.toContain('async_task');
    });

    test('f. 测试配置：未点击不发请求，确认后恰好一次，结果按 category 展示', async ({ page }) => {
        const testImageRequests = [];
        let testImageResult = {
            status: 200,
            body: { ok: true, category: 'COMPLETED', message: '任务完成，返回 1 张图片', elapsedMs: 1234 }
        };
        // 先装夹具与探针路由再导航：页面加载期间的任何 /test-image 都会被记录到
        await installApiFixtures(page, FIXTURES);
        await page.route('**/api/models/*/test-image', route => {
            testImageRequests.push({
                method: route.request().method(),
                url: new URL(route.request().url()).pathname
            });
            return route.fulfill({
                status: testImageResult.status,
                contentType: 'application/json',
                body: JSON.stringify(testImageResult.body)
            });
        });
        await page.goto('/');
        await page.evaluate(() => { window.location.hash = '#model-management'; });
        await expect(page.locator('#modelsMgmtTableBody')).toBeVisible();
        await page.locator('#modelTabImage').click();
        await expect(page.locator('#modelsImageTableBody tr', { hasText: 'gpt-image-1' })).toBeVisible();

        // 页面加载 + 切 Tab 都不触发真实任务
        expect(testImageRequests).toHaveLength(0);

        // 保存模型也不触发
        await openImageModelEdit(page, 'gpt-image-1');
        await page.locator('#modalEditDescription').fill('保存不应触发测试');
        await page.locator('#modalConfirm').click();
        await expect(page.locator('#modal')).not.toHaveClass(/active/);
        expect(testImageRequests).toHaveLength(0);

        // 同步模型没有"测试配置"入口（没有异步配置可测）
        await expect(page.locator('#modelsImageTableBody [data-model-test-image="seedream-5.0"]')).toHaveCount(0);

        // 点击 → 先确认（明确提示可能计费）
        await page.locator('#modelsImageTableBody [data-model-test-image="gpt-image-1"]').click();
        await expect(page.locator('#modalBody')).toContainText('可能按该提供商的计费规则产生费用');
        expect(testImageRequests).toHaveLength(0);

        // 取消 → 一个请求都不发
        await page.locator('#modalCancel').click();
        await expect(page.locator('#modal')).not.toHaveClass(/active/);
        expect(testImageRequests).toHaveLength(0);

        // 确认 → 恰好一次，成功分类 + message + 耗时
        await page.locator('#modelsImageTableBody [data-model-test-image="gpt-image-1"]').click();
        await page.locator('#modalConfirm').click();
        await expect(page.locator('#toastContainer')).toContainText('测试配置通过');
        await expect(page.locator('#toastContainer')).toContainText('任务完成，配置可用');
        await expect(page.locator('#toastContainer')).toContainText('1234 ms');
        expect(testImageRequests).toHaveLength(1);
        expect(testImageRequests[0].method).toBe('POST');
        expect(testImageRequests[0].url).toBe('/api/models/gpt-image-1/test-image');
        // 结果也留在行内，刷新列表不会丢
        await expect(page.locator('#modelsImageTableBody')).toContainText('任务完成，配置可用');

        // 失败分类：按 category 给中文说明 + 供应商 message + 耗时
        testImageResult = {
            status: 200,
            body: { ok: false, category: 'TIMEOUT', message: '轮询超时，任务未在 300000 ms 内完成', elapsedMs: 300000 }
        };
        await page.locator('#modelsImageTableBody [data-model-test-image="gpt-image-1"]').click();
        await page.locator('#modalConfirm').click();
        await expect(page.locator('#toastContainer')).toContainText('测试配置未通过');
        await expect(page.locator('#toastContainer')).toContainText('轮询超时');
        expect(testImageRequests).toHaveLength(2);

        // 非异步配置（后端 400）：如实说明未执行，而不是报成功
        testImageResult = { status: 400, body: { error: '模型未配置异步执行（image_execution）' } };
        await page.locator('#modelsImageTableBody [data-model-test-image="gpt-image-1"]').click();
        await page.locator('#modalConfirm').click();
        await expect(page.locator('#toastContainer')).toContainText('测试配置未执行');
        await expect(page.locator('#toastContainer')).toContainText('模型未配置异步执行');
        expect(testImageRequests).toHaveLength(3);
    });

    test('g. 列表徽标与详情摘要展示执行方式，且不回显任何 Key', async ({ page }) => {
        await bootModelsPage(page);
        await page.locator('#modelTabImage').click();

        const asyncRow = page.locator('#modelsImageTableBody tr', { hasText: 'gpt-image-1' });
        await expect(asyncRow.locator('.col-exec-mode')).toHaveText('异步');
        const syncRow = page.locator('#modelsImageTableBody tr', { hasText: 'seedream-5.0' });
        await expect(syncRow.locator('.col-exec-mode')).toHaveText('同步');

        await asyncRow.locator('button', { hasText: '详情' }).click();
        const body = page.locator('#modalBody');
        await expect(body).toContainText('生图执行方式');
        await expect(body).toContainText('提交路径');
        await expect(body).toContainText('/v1/images/generations');
        await expect(body).toContainText('轮询模板');
        await expect(body).toContainText('/v1/images/tasks/{task_id}');
        await expect(body).toContainText('处理中状态');
        await expect(body).toContainText('queued, in_progress');
        await expect(body).toContainText('最大轮询次数');
        // 夹具里的 apiKey 值不得出现在详情里
        await expect(body).not.toContainText('sk-');
    });

    test('h. 生图 Tab 空态与错误态的 colspan 跟随新增的「执行方式」列', async ({ page }) => {
        await bootModelsPage(page, { '/api/models': MODELS.filter(m => m.type === 'text') });
        await page.locator('#modelTabImage').click();
        const emptyCell = page.locator('#modelsImageTableBody td[colspan]').first();
        await expect(emptyCell).toHaveAttribute('colspan', '12');
        await expect(page.locator('#modelsImageTableBody')).toContainText('还没有登记生图模型');
    });
});
