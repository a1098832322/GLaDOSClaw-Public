const { test, expect } = require('@playwright/test');
const { installApiFixtures } = require('./support/console-api-fixtures');

/**
 * VGI-01（配置视角）：模型管理页与添加/编辑弹窗的「视频模型」类型入口。
 *
 * 视频模型 = type 'video' + videoCapabilities + videoProtocol(dashscope_video) +
 * costPerSecond + videoExecution（只走异步，结果提取固定 $.output.video_url）。
 * 页面三 Tab / 弹窗三 Tab 与 OPT-IMG-001 的文本/生图口径一致：共用同一份
 * ModelDefinition 与 CRUD，视频模型不出现在文本 Tab。
 */

const PROVIDERS = [
    { name: 'dashscope-video', displayName: 'Dashscope-Video', authorized: true, apiBase: 'https://dashscope.aliyuncs.com' },
    { name: 'openai', displayName: 'OpenAI', authorized: true, apiBase: 'https://api.openai.com/v1' }
];

const VIDEO_EXECUTION = {
    mode: 'async',
    async_task: {
        protocol: 'rest_json_task',
        submit: {
            method: 'POST',
            path: '/api/v1/services/aigc/video-generation/video-synthesis',
            add_headers: { 'X-DashScope-Async': 'enable' },
            add_json_fields: {}
        },
        response: { task_id_path: '$.output.task_id', pending_status_path: '$.output.task_status' },
        poll: {
            method: 'GET',
            path_template: '/api/v1/tasks/{task_id}',
            interval_ms: 3000,
            timeout_ms: 600000,
            max_attempts: 200,
            pending_statuses: ['PENDING', 'RUNNING'],
            success_statuses: ['SUCCEEDED'],
            failure_statuses: ['FAILED', 'CANCELED']
        },
        result: { images_path: '$.output.video_url' },
        extra_allowed_hosts: [],
        allow_insecure_http: false
    }
};

const MODELS = [
    {
        name: 'qwen3-max', provider: 'openai', model: 'qwen3-max', authorized: true,
        type: 'text', imageCapabilities: []
    },
    {
        name: 'wan3-video-plus', provider: 'dashscope-video', model: 'wan3.0-video-plus', authorized: true,
        type: 'video', videoCapabilities: ['t2v', 'i2v'], videoProtocol: 'dashscope_video',
        costPerSecond: 0.5, videoExecution: VIDEO_EXECUTION
    }
];

const BASE_CONFIG = { provider: 'openai', model: 'qwen3-max', visionModel: '' };

async function bootModelsPage(page, overrides = {}) {
    await installApiFixtures(page, Object.assign({
        '/api/providers': PROVIDERS,
        '/api/models': MODELS,
        '/api/config/model': BASE_CONFIG
    }, overrides));
    await page.goto('/');
    await page.evaluate(() => { window.location.hash = '#model-management'; });
    await expect(page.locator('#modelsMgmtTableBody')).toBeVisible();
}

test.describe('视频模型 Tab 与列表（VGI-01）', () => {
    test('模型管理页出现「视频模型」Tab，视频模型只落在视频 Tab', async ({ page }) => {
        await bootModelsPage(page);

        await expect(page.locator('#modelTabVideo')).toBeVisible();
        await page.locator('#modelTabVideo').click();

        const videoRows = page.locator('#modelsVideoTableBody tr');
        await expect(videoRows.first()).toContainText('wan3-video-plus');
        await expect(videoRows.first()).toContainText('wan3.0-video-plus');
        await expect(videoRows.first()).toContainText('文生视频');
        await expect(videoRows.first()).toContainText('dashscope_video');
        await expect(videoRows.first()).toContainText('¥0.5/秒');

        // 视频模型不得混进文本 Tab（文本口径 = 既非生图也非视频）
        await page.locator('#modelTabText').click();
        await expect(page.locator('#modelsMgmtTableBody tr').first()).toContainText('qwen3-max');
        await expect(page.locator('#modelsMgmtTableBody')).not.toContainText('wan3-video-plus');

        // 计数口径跟随当前 Tab
        await page.locator('#modelTabVideo').click();
        await expect(page.locator('#modelTotalUnit')).toHaveText('个视频模型');
        await expect(page.locator('#totalModels')).toHaveText('1');
    });

    test('视频模型详情弹窗回显视频字段与执行配置', async ({ page }) => {
        await bootModelsPage(page);
        await page.locator('#modelTabVideo').click();
        await page.locator('#modelsVideoTableBody tr', { hasText: 'wan3-video-plus' })
            .locator('[data-app-action="viewModelDetail"]').click();

        await expect(page.locator('#modalBody')).toContainText('视频执行方式');
        await expect(page.locator('#modalBody')).toContainText('t2v, i2v');
        await expect(page.locator('#modalBody')).toContainText('$.output.task_id');
        await expect(page.locator('#modalBody')).toContainText('$.output.video_url');
    });
});

test.describe('添加视频模型弹窗（VGI-01）', () => {
    test('弹窗第三个 Tab 为视频模型，预设按钮填入阿里云百炼样例', async ({ page }) => {
        await bootModelsPage(page);
        await page.locator('#addModelMgmtBtn').click();

        // 默认落在文本 Tab；切到视频 Tab
        await expect(page.locator('#modalModelType')).toHaveValue('text');
        await page.locator('#modalTabVideo').click();
        await expect(page.locator('#modalInputCost')).toBeHidden();
        await expect(page.locator('#modalModelType')).toHaveValue('video');
        await expect(page.locator('#modalVideoFields')).toBeVisible();
        // 文本/生图面板仍在 DOM 中（切回不丢草稿），但不可见
        await expect(page.locator('#modalTextFields')).toBeHidden();

        await page.locator('#modalVCapT2V').check();
        await page.locator('#modalVPresetDashscope').click();

        await expect(page.locator('#modalVExecSubmitPath'))
            .toHaveValue('/api/v1/services/aigc/video-generation/video-synthesis');
        await expect(page.locator('#modalVExecAddHeaders'))
            .toHaveValue('{"X-DashScope-Async":"enable"}');
        await expect(page.locator('#modalVExecTaskIdPath')).toHaveValue('$.output.task_id');
        await expect(page.locator('#modalVExecPathTemplate')).toHaveValue('/api/v1/tasks/{task_id}');
        await expect(page.locator('#modalVExecPendingStatuses')).toHaveValue('PENDING, RUNNING');
        await expect(page.locator('#modalVExecExtraHosts')).toHaveValue('*.aliyuncs.com');
    });

    test('未勾选能力时提交被拦截，并把能力一栏摆到用户眼前', async ({ page }) => {
        await bootModelsPage(page);
        await page.locator('#addModelMgmtBtn').click();
        await page.locator('#modalTabVideo').click();

        await page.locator('#modalModelName').fill('wan3-video-test');
        await page.locator('#modalModelProvider').selectOption('dashscope-video');
        await page.locator('#modalActualModel').fill('wan3.0-video-test');
        await page.locator('#modalVPresetDashscope').click();
        await page.locator('#modalConfirm').click();

        await expect(page.locator('.toast.toast-warning')).toContainText('视频模型必须至少选择一项视频能力');
        // 校验失败弹窗保持打开
        await expect(page.locator('#modalVideoFields')).toBeVisible();
        // 勾选状态只有 DOM 说了算：报错必须让用户直接看到那五个复选框（页签在前台、能力一栏可见并高亮）
        await expect(page.locator('#modalTabVideo')).toHaveAttribute('aria-selected', 'true');
        await expect(page.locator('#modalVideoCapabilityGroup')).toBeVisible();
        await expect(page.locator('#modalVideoCapabilityGroup')).toHaveClass(/deep-link-highlight/);
        await expect(page.locator('#modalVCapT2V')).not.toBeChecked();
        await expect(page.locator('#modalVCapExtend')).not.toBeChecked();
    });

    test('完整填写后 POST 携带 video 字段与异步执行配置', async ({ page }) => {
        let addPayload = null;
        await bootModelsPage(page, {
            '/api/models': (route) => {
                if (route.request().method() === 'POST') {
                    addPayload = route.request().postDataJSON();
                    return route.fulfill({ status: 201, contentType: 'application/json', body: '{"success":true}' });
                }
                return route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify(MODELS) });
            }
        });
        await page.locator('#addModelMgmtBtn').click();
        await page.locator('#modalTabVideo').click();

        await page.locator('#modalModelName').fill('wan3-video-test');
        await page.locator('#modalModelProvider').selectOption('dashscope-video');
        await page.locator('#modalActualModel').fill('wan3.0-video-test');
        await page.locator('#modalVCapT2V').check();
        await page.locator('#modalVCapI2V').check();
        await page.locator('#modalCostPerSecond').fill('0.3');
        await page.locator('#modalVPresetDashscope').click();
        await page.locator('#modalConfirm').click();

        await expect.poll(() => addPayload).not.toBeNull();
        expect(addPayload.type).toBe('video');
        expect(addPayload.videoCapabilities).toEqual(['t2v', 'i2v']);
        expect(addPayload.videoProtocol).toBe('dashscope_video');
        expect(addPayload.costPerSecond).toBe(0.3);
        expect(addPayload.videoExecution.mode).toBe('async');
        expect(addPayload.videoExecution.async_task.submit.path)
            .toBe('/api/v1/services/aigc/video-generation/video-synthesis');
        expect(addPayload.videoExecution.async_task.submit.add_headers)
            .toEqual({ 'X-DashScope-Async': 'enable' });
        expect(addPayload.videoExecution.async_task.response.task_id_path).toBe('$.output.task_id');
        expect(addPayload.videoExecution.async_task.poll.pending_statuses).toEqual(['PENDING', 'RUNNING']);
        expect(addPayload.videoExecution.async_task.result.images_path).toBe('$.output.video_url');
        // 视频不携带生图/文本专属字段
        expect(addPayload.imageCapabilities).toBeUndefined();
        expect(addPayload.imageExecution).toBeUndefined();
        expect(addPayload.inputCostPerMillion).toBeUndefined();
        expect(addPayload.cachedInputCostPerMillion).toBeUndefined();
        expect(addPayload.outputCostPerMillion).toBeUndefined();
    });
});

test.describe('编辑视频模型（VGI-01）', () => {
    test('编辑弹窗回填视频字段，保存走 PUT 且保留视频字段', async ({ page }) => {
        let putPayload = null;
        await bootModelsPage(page);
        // 夹具按精确 pathname 匹配，PUT /api/models/{name} 在这里单独拦截
        await page.route('**/api/models/*', (route) => {
            if (route.request().method() !== 'PUT') return route.fallback();
            putPayload = route.request().postDataJSON();
            return route.fulfill({ status: 200, contentType: 'application/json', body: '{"success":true}' });
        });
        await page.locator('#modelTabVideo').click();
        await page.locator('#modelsVideoTableBody tr', { hasText: 'wan3-video-plus' })
            .locator('[data-app-action="editModel"]').click();

        // 弹窗直接落在视频 Tab 且回填既有配置
        await expect(page.locator('#modalEditModelType')).toHaveValue('video');
        await expect(page.locator('#modalEditVideoFields')).toBeVisible();
        await expect(page.locator('#modalEditInputCost')).toBeHidden();
        await expect(page.locator('#modalEditVCapT2V')).toBeChecked();
        await expect(page.locator('#modalEditVExecSubmitPath'))
            .toHaveValue('/api/v1/services/aigc/video-generation/video-synthesis');
        await expect(page.locator('#modalEditCostPerSecond')).toHaveValue('0.5');

        await page.locator('#modalEditCostPerSecond').fill('0.8');
        await page.locator('#modalConfirm').click();

        await expect.poll(() => putPayload).not.toBeNull();
        expect(putPayload.type).toBe('video');
        expect(putPayload.videoCapabilities).toEqual(['t2v', 'i2v']);
        expect(putPayload.costPerSecond).toBe(0.8);
        expect(putPayload.videoExecution.async_task.result.images_path).toBe('$.output.video_url');
    });
});
