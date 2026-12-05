const { test, expect } = require('@playwright/test');
const { installApiFixtures } = require('./support/console-api-fixtures');

/**
 * 模型来源 Provider 失权时的编辑/复制防护（验收报告 §4.2）。
 *
 * 场景：模型的来源 Provider 已不在已授权列表（authorized=false），但其他
 * Provider 仍授权。此时编辑/复制弹窗的提供商下拉里没有来源 Provider，若照常
 * 打开，用户只能误选别的 Provider 或得到一个空的通用必填提示——可能在无感知
 * 的情况下把模型静默挂到别的凭据上。修复后两个入口都必须阻断并说明原因。
 *
 * 当来源 Provider 授权恢复时，编辑/复制必须与原行为完全一致（控制用例）。
 */

const MODELS = [
    {
        name: 'qwen3-max', provider: 'aliyun', model: 'qwen3-max', authorized: true,
        type: 'text', imageCapabilities: [], supportsThinking: false,
        maxContextSize: 128000, maxConcurrency: 4, rpmLimit: 120, description: '主力文本模型'
    },
    {
        name: 'orphan-model', provider: 'volcengine', model: 'doubao-seedream-5-0', authorized: true,
        type: 'text', imageCapabilities: [], supportsThinking: false, maxConcurrency: 2, rpmLimit: 60
    }
];

// volcengine 存在但已失权（authorized=false）；aliyun 仍授权。
const PROVIDERS_REVOKED = [
    { name: 'aliyun', displayName: 'Aliyun', authorized: true, apiBase: 'https://dashscope.aliyuncs.com/compatible-mode/v1' },
    { name: 'volcengine', displayName: 'Volcengine', authorized: false, apiBase: 'https://ark.cn-beijing.volces.com/api/v3' }
];

// 控制用例：volcengine 授权恢复。
const PROVIDERS_OK = [
    { name: 'aliyun', displayName: 'Aliyun', authorized: true, apiBase: 'https://dashscope.aliyuncs.com/compatible-mode/v1' },
    { name: 'volcengine', displayName: 'Volcengine', authorized: true, apiBase: 'https://ark.cn-beijing.volces.com/api/v3' }
];

const BASE_CONFIG = { provider: 'aliyun', model: 'qwen3-max', visionModel: '' };

async function bootModelsPage(page, overrides = {}) {
    await installApiFixtures(page, Object.assign({
        '/api/providers': PROVIDERS_REVOKED,
        '/api/models': MODELS,
        '/api/config/model': BASE_CONFIG
    }, overrides));
    await page.goto('/');
    await page.evaluate(() => { window.location.hash = '#model-management'; });
    await expect(page.locator('#modelsMgmtTableBody')).toBeVisible();
}

/**
 * 记录本测试期间发出的模型写请求（POST/PUT/DELETE），证明被阻断的路径
 * 确实没有发出任何保存请求（不会发生静默 provider 替换）。
 */
async function recordModelWrites(page) {
    const writes = [];
    await page.route(/\/api\/models(\/|\?|$)/, async route => {
        if (route.request().method() !== 'GET') {
            writes.push({ method: route.request().method(), url: new URL(route.request().url()).pathname });
        }
        return route.fallback();
    });
    return writes;
}

test.describe('来源 Provider 失权时的编辑/复制防护', () => {
    test('复制：来源 Provider 失权时阻断并提示，不打开弹窗也不发写请求', async ({ page }) => {
        await bootModelsPage(page);
        const writes = await recordModelWrites(page);

        await page.locator('#modelsMgmtTableBody tr', { hasText: 'orphan-model' })
            .locator('button', { hasText: '复制' }).click();

        // 弹窗不能打开（否则下拉缺来源 Provider，只能误选别的）
        await expect(page.locator('#modal')).not.toHaveClass(/active/);
        // 必须给出明确原因，而不是无响应或通用必填提示
        await expect(page.locator('#toastContainer .toast-warning'))
            .toContainText('来源提供商「volcengine」已失去授权，无法复制');
        // 绝不能静默把模型挂到别的 Provider 上
        expect(writes).toHaveLength(0);
    });

    test('编辑：来源 Provider 失权时阻断并提示，不打开弹窗也不发写请求', async ({ page }) => {
        await bootModelsPage(page);
        const writes = await recordModelWrites(page);

        await page.locator('#modelsMgmtTableBody tr', { hasText: 'orphan-model' })
            .locator('button', { hasText: '编辑' }).click();

        await expect(page.locator('#modal')).not.toHaveClass(/active/);
        await expect(page.locator('#toastContainer .toast-warning'))
            .toContainText('来源提供商「volcengine」已失去授权，不能直接编辑');
        expect(writes).toHaveLength(0);
    });

    test('复制：完全没有已授权 Provider 时保持既有提示不变', async ({ page }) => {
        await bootModelsPage(page, {
            '/api/providers': [
                { name: 'aliyun', displayName: 'Aliyun', authorized: false, apiBase: 'https://dashscope.aliyuncs.com/compatible-mode/v1' },
                { name: 'volcengine', displayName: 'Volcengine', authorized: false, apiBase: 'https://ark.cn-beijing.volces.com/api/v3' }
            ]
        });

        await page.locator('#modelsMgmtTableBody tr', { hasText: 'orphan-model' })
            .locator('button', { hasText: '复制' }).click();

        await expect(page.locator('#modal')).not.toHaveClass(/active/);
        // 既有口径：先提示"没有任何已授权提供商"，而不是失权文案
        await expect(page.locator('#toastContainer .toast-warning'))
            .toContainText('请先配置并授权至少一个提供商');
    });

    test('控制：来源 Provider 授权正常时编辑弹窗照常打开', async ({ page }) => {
        await bootModelsPage(page, { '/api/providers': PROVIDERS_OK });
        const writes = await recordModelWrites(page);

        await page.locator('#modelsMgmtTableBody tr', { hasText: 'orphan-model' })
            .locator('button', { hasText: '编辑' }).click();

        // 弹窗打开，来源 Provider 在下拉中且被选中（原行为不变）
        await expect(page.locator('#modal')).toHaveClass(/active/);
        await expect(page.locator('#modalEditProvider')).toHaveValue('volcengine');
        await page.locator('#modalCancel').click();
        await expect(page.locator('#modal')).not.toHaveClass(/active/);
        expect(writes).toHaveLength(0);
    });

    test('控制：来源 Provider 授权恢复后复制弹窗照常打开并回填', async ({ page }) => {
        await bootModelsPage(page, { '/api/providers': PROVIDERS_OK });

        await page.locator('#modelsMgmtTableBody tr', { hasText: 'orphan-model' })
            .locator('button', { hasText: '复制' }).click();

        await expect(page.locator('#modal')).toHaveClass(/active/);
        await expect(page.locator('#modalTitle')).toHaveText('复制模型：orphan-model');
        await expect(page.locator('#modalModelProvider')).toHaveValue('volcengine');
    });
});
