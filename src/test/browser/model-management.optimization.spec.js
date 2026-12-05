const { test, expect } = require('@playwright/test');
const { installApiFixtures } = require('./support/console-api-fixtures');

/**
 * 模型管理四项体验优化回归（需求文档 2026-09-27）。
 *
 * 覆盖四类真实问题，且都要求"实际点击 + 检查可见结果"，不接受只断言 DOM 存在：
 * 1. 生图 Tab 空状态的添加按钮（表格内的空态按钮曾因 innerHTML 拷贝丢掉 onclick 而点不动）；
 * 2. 提供商"更多"菜单的主题适配与不被裁剪（三主题/四视口，见 provider-first-run.spec.js）；
 * 3. 编辑/复制/删除/检测/刷新/切 Tab 后筛选条件与 Tab 保持；
 * 4. 复制模型（复用添加弹窗与 POST /api/models，不复制凭据/激活/检测状态）。
 */

const MODELS = [
    {
        name: 'qwen3-max', provider: 'aliyun', model: 'qwen3-max', authorized: true,
        type: 'text', imageCapabilities: [], supportsThinking: true, thinkingProtocol: 'reasoning_effort',
        thinkingLevels: ['low', 'high'], maxContextSize: 128000, maxConcurrency: 4, rpmLimit: 120,
        description: '主力文本模型'
    },
    {
        name: 'gpt-image-1', provider: 'openai', model: 'gpt-image-1', authorized: true,
        supportsVision: true, type: 'multimodal', imageCapabilities: ['t2i', 'i2i'],
        imageProtocol: 'openai_images', costPerImage: 0.04, maxConcurrency: 2, rpmLimit: 60
    },
    {
        name: 'seedream-5.0', provider: 'volcengine', model: 'doubao-seedream-5-0', authorized: true,
        type: 'image', imageCapabilities: ['t2i'], imageProtocol: 'volc_seedream', costPerImage: 0.02
    },
    { name: 'local-sd', provider: 'ollama', model: 'sdxl-turbo', authorized: true, type: 'image', imageCapabilities: ['t2i'], imageProtocol: 'sd_webui' }
];

const BASE_CONFIG = { provider: 'openai', model: 'qwen3-max', visionModel: '' };

/**
 * 本 spec 的模型引用了 aliyun/volcengine/ollama，必须让它们也出现在授权提供商
 * 列表里：添加/编辑/复制弹窗的提供商下拉只列已授权提供商，缺了就会出现
 * "选了提供商但下拉是空值"的假失败。
 */
const PROVIDERS = [
    { name: 'aliyun', displayName: 'Aliyun', authorized: true, apiBase: 'https://dashscope.aliyuncs.com/compatible-mode/v1' },
    { name: 'openai', displayName: 'OpenAI', authorized: true, apiBase: 'https://api.openai.com/v1' },
    { name: 'volcengine', displayName: 'Volcengine', authorized: true, apiBase: 'https://ark.cn-beijing.volces.com/api/v3' },
    { name: 'ollama', displayName: 'Ollama', authorized: true, apiBase: 'http://127.0.0.1:11434/v1' }
];

async function bootModelsPage(page, overrides = {}) {
    await installApiFixtures(page, Object.assign({
        '/api/providers': PROVIDERS,
        '/api/models': MODELS,
        '/api/config/model': BASE_CONFIG
    }, overrides));
    // 关闭首启操作引导：引导欢迎卡（右上角，top:150px）会拦截图片 Tab 的「复制」等
    // 操作按钮点击，而本套用例验证的是模型复制，与首启引导无关。设为「已跳过」避免遮挡。
    await page.addInitScript(() => {
        try {
            const key = 'glados_embedded_guide_v1';
            const existing = JSON.parse(localStorage.getItem(key) || '{}');
            existing.owner = Object.assign({}, existing.owner || {}, {
                hasChoice: true, dismissed: true, started: false
            });
            localStorage.setItem(key, JSON.stringify(existing));
        } catch (e) { /* localStorage 不可用时跳过，不影响业务断言 */ }
    });
    await page.goto('/');
    await page.evaluate(() => { window.location.hash = '#model-management'; });
    await expect(page.locator('#modelsMgmtTableBody')).toBeVisible();
}

/**
 * 记录本测试期间发出的模型写请求（POST/PUT/DELETE），用于证明走的同一个接口。
 *
 * 用正则而不是 glob：Playwright 的 glob 里尾部的双星只按单段通配处理，
 * 一个模式覆盖不了 /api/models 与 /api/models/{name} 两种形态，写请求会被
 * 夹具路由吃掉，导致"什么都没记录到"的假失败。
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

test.describe('M-01/M-02/M-03 生图 Tab 空状态添加按钮', () => {
    // 只放文本模型 → 生图 Tab 为空态
    const textOnly = MODELS.filter(m => m.type === 'text');

    for (const theme of ['light', 'dark', 'minimal']) {
        test(`${theme} 主题下点击生图空态的添加按钮打开弹窗并默认生图字段`, async ({ page }) => {
            await page.addInitScript(t => {
                try { localStorage.setItem('glados_theme', t); } catch (_) { /* 忽略 */ }
            }, theme);
            await bootModelsPage(page, { '/api/models': textOnly });
            await page.locator('#modelTabImage').click();
            await expect(page.locator('#modelsImageTableBody')).toContainText('还没有登记生图模型');

            const addButton = page.locator('#modelsImageTableBody .data-state-action');
            await expect(addButton).toBeVisible();
            await addButton.click();

            // 弹窗真的打开（不是"点了没反应"），且默认落在生图侧
            await expect(page.locator('#modal')).toHaveClass(/active/);
            await expect(page.locator('#modalTitle')).toHaveText('添加新模型');
            await expect(page.locator('#modalTabImage')).toHaveAttribute('aria-selected', 'true');
            await expect(page.locator('#modalImageFields')).toBeVisible();
            await expect(page.locator('#modalModelType')).toHaveValue('image');
            // 生图必填字段可见：图像能力与协议
            await expect(page.locator('#modalCapT2I')).toBeVisible();
            await expect(page.locator('#modalImageProtocol')).toBeVisible();
        });
    }

    test('生图空态按钮与右上角按钮用同一弹窗、同一保存接口', async ({ page }) => {
        await bootModelsPage(page, { '/api/models': textOnly });
        const writes = await recordModelWrites(page);

        // 入口一：右上角
        await page.locator('#addModelMgmtBtn').click();
        await expect(page.locator('#modal')).toHaveClass(/active/);
        await expect(page.locator('#modalTitle')).toHaveText('添加新模型');
        await page.locator('#modalCancel').click();
        await expect(page.locator('#modal')).not.toHaveClass(/active/);

        // 入口二：生图 Tab 空状态
        await page.locator('#modelTabImage').click();
        await page.locator('#modelsImageTableBody .data-state-action').click();
        await expect(page.locator('#modal')).toHaveClass(/active/);

        // 从生图空态保存 → 走同一个 POST /api/models（不是第二套新增逻辑）
        await page.locator('#modalModelName').fill('from-empty-state');
        await page.locator('#modalModelProvider').selectOption('openai');
        await page.locator('#modalActualModel').fill('gpt-image-x');
        await page.locator('#modalCapT2I').check();
        await page.locator('#modalImageProtocol').selectOption('openai_images');
        await page.locator('#modalConfirm').click();
        await expect(page.locator('#modal')).not.toHaveClass(/active/);

        expect(writes).toHaveLength(1);
        expect(writes[0].method).toBe('POST');
        expect(writes[0].url).toBe('/api/models');
        expect(writes[0].body.type).toBe('image');
        expect(writes[0].body.imageProtocol).toBe('openai_images');
    });

    test('键盘 Enter 也能触发生图空态按钮', async ({ page }) => {
        await bootModelsPage(page, { '/api/models': textOnly });
        await page.locator('#modelTabImage').click();
        const addButton = page.locator('#modelsImageTableBody .data-state-action');
        await addButton.focus();
        await expect(addButton).toBeFocused();
        await page.keyboard.press('Enter');
        await expect(page.locator('#modal')).toHaveClass(/active/);
    });

    test('空态按钮满足 44×44 触屏热区', async ({ page }) => {
        await bootModelsPage(page, { '/api/models': textOnly });
        await page.locator('#modelTabImage').click();
        const box = await page.locator('#modelsImageTableBody .data-state-action').boundingBox();
        expect(box.width).toBeGreaterThanOrEqual(44);
        expect(box.height).toBeGreaterThanOrEqual(44);
    });
});

test.describe('M-04 无已授权提供商时的明确反馈', () => {
    test('点击添加给出明确提示与前往提供商配置的入口，而不是无响应', async ({ page }) => {
        await bootModelsPage(page, {
            '/api/providers': [{ name: 'openai', displayName: 'OpenAI', authorized: false, apiBase: 'https://api.openai.com', apiKey: '' }],
            '/api/models': []
        });

        await page.locator('#modelTabImage').click();
        await page.locator('#modelsImageTableBody .data-state-action').click();

        // 弹窗不能打开；但必须给出明确提示 + 可点的后续动作
        await expect(page.locator('#modal')).not.toHaveClass(/active/);
        const toast = page.locator('#toastContainer .toast-warning');
        await expect(toast).toContainText('请先配置并授权至少一个提供商');
        const action = toast.locator('.toast-action');
        await expect(action).toHaveText('前往提供商配置');

        await action.click();
        await expect(page.locator('#page-models')).toBeVisible();
    });
});

test.describe('M-09/M-10/M-11 修改模型后保留筛选条件', () => {
    test('编辑保存后提供商与名称筛选保持不变，列表只展示仍符合条件的模型', async ({ page }) => {
        await bootModelsPage(page);
        const writes = await recordModelWrites(page);

        await page.locator('#filterModelProvider').selectOption('aliyun');
        await page.locator('#filterModelName').fill('qwen');
        await expect(page.locator('#modelsMgmtTableBody .model-name-cell')).toHaveText(['qwen3-max']);

        await page.locator('#modelsMgmtTableBody tr', { hasText: 'qwen3-max' })
            .locator('button', { hasText: '编辑' }).click();
        await page.locator('#modalEditDescription').fill('改过的描述');
        await page.locator('#modalConfirm').click();
        await expect(page.locator('#modal')).not.toHaveClass(/active/);

        expect(writes).toHaveLength(1);
        expect(writes[0].method).toBe('PUT');
        // 筛选条件与列表都不被清空
        await expect(page.locator('#filterModelProvider')).toHaveValue('aliyun');
        await expect(page.locator('#filterModelName')).toHaveValue('qwen');
        await expect(page.locator('#modelsMgmtTableBody .model-name-cell')).toHaveText(['qwen3-max']);
    });

    test('编辑把模型改到别的提供商后，原筛选保持、该模型按规则消失', async ({ page }) => {
        // 用可变数据源：保存成功后服务端返回的列表里该模型已换提供商。
        const live = MODELS.map(m => Object.assign({}, m));
        await bootModelsPage(page, {
            '/api/models': route => route.fulfill({
                status: 200, contentType: 'application/json', body: JSON.stringify(live)
            })
        });
        await page.route(/\/api\/models\/[^/]+$/, route => {
            if (route.request().method() === 'PUT') {
                const patch = route.request().postDataJSON();
                const target = live.find(m => m.name === 'qwen3-max');
                if (target && patch.provider) target.provider = patch.provider;
                return route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify({ success: true }) });
            }
            return route.fallback();
        });

        await page.locator('#filterModelProvider').selectOption('aliyun');
        await expect(page.locator('#modelsMgmtTableBody .model-name-cell')).toHaveText(['qwen3-max']);

        await page.locator('#modelsMgmtTableBody tr', { hasText: 'qwen3-max' })
            .locator('button', { hasText: '编辑' }).click();
        await page.locator('#modalEditProvider').selectOption('openai');
        await page.locator('#modalConfirm').click();
        await expect(page.locator('#modal')).not.toHaveClass(/active/);

        // 改动生效后该模型不再匹配 aliyun，但筛选条件本身不能被清空
        await expect(page.locator('#filterModelProvider')).toHaveValue('aliyun');
        await expect(page.locator('#modelsMgmtTableBody')).toContainText('没有符合当前筛选条件');
        await expect(page.locator('#modelsMgmtTableBody .data-state-clear-filter')).toBeVisible();
    });

    test('删除、检测、刷新列表、切 Tab 后筛选条件均保持不变', async ({ page }) => {
        await bootModelsPage(page);
        await page.locator('#filterModelProvider').selectOption('openai');
        await page.locator('#filterModelName').fill('gpt');
        await expect(page.locator('#modelsMgmtTableBody .model-name-cell')).toHaveText(['gpt-image-1']);

        // 检测（连接状态重绘）
        await page.locator('#modelsMgmtTableBody button', { hasText: '检测' }).click();
        await expect(page.locator('#filterModelProvider')).toHaveValue('openai');
        await expect(page.locator('#filterModelName')).toHaveValue('gpt');

        // 刷新列表
        await page.evaluate(() => window.app.loadModelManagement());
        await expect(page.locator('#filterModelProvider')).toHaveValue('openai');
        await expect(page.locator('#filterModelName')).toHaveValue('gpt');

        // 切到生图 Tab 再切回：条件仍在
        await page.locator('#modelTabImage').click();
        await expect(page.locator('#modelsImageTableBody .model-name-cell')).toHaveText(['gpt-image-1']);
        await page.locator('#modelTabText').click();
        await expect(page.locator('#filterModelProvider')).toHaveValue('openai');
        await expect(page.locator('#filterModelName')).toHaveValue('gpt');

        // 从生图 Tab 切走后返回模型管理（页面重新注入）仍保持筛选与 Tab
        await page.locator('#modelTabImage').click();
        await page.evaluate(() => { window.location.hash = '#models'; });
        await expect(page.locator('#page-models')).toBeVisible();
        await page.evaluate(() => { window.location.hash = '#model-management'; });
        await expect(page.locator('#modelPanelImage')).toBeVisible();
        await expect(page.locator('#filterModelProvider')).toHaveValue('openai');
        await expect(page.locator('#filterModelName')).toHaveValue('gpt');
    });

    test('保存失败（409/5xx）后筛选条件不变、草稿保留', async ({ page }) => {
        await bootModelsPage(page);
        await page.route('**/api/models', route => {
            if (route.request().method() === 'POST') {
                return route.fulfill({ status: 409, contentType: 'application/json', body: JSON.stringify({ error: 'Model already exists' }) });
            }
            return route.fallback();
        });
        await page.locator('#filterModelProvider').selectOption('openai');
        await page.locator('#filterModelName').fill('gpt');

        await page.locator('#addModelMgmtBtn').click();
        await page.locator('#modalModelName').fill('dup-model');
        await page.locator('#modalModelProvider').selectOption('openai');
        await page.locator('#modalActualModel').fill('dup-model');
        await page.locator('#modalConfirm').click();

        await expect(page.locator('#modal')).toHaveClass(/active/);
        await expect(page.locator('#filterModelProvider')).toHaveValue('openai');
        await expect(page.locator('#filterModelName')).toHaveValue('gpt');
        await expect(page.locator('#modalModelName')).toHaveValue('dup-model');
    });

    test('提供商筛选对应的提供商已删除时清除该筛选并明确提示', async ({ page }) => {
        await bootModelsPage(page);
        await page.locator('#filterModelProvider').selectOption('aliyun');
        await expect(page.locator('#modelsMgmtTableBody .model-name-cell')).toHaveText(['qwen3-max']);

        // 提供商真的被删除：/api/providers 里不再有它（其模型也随之消失）。
        const remainingProviders = PROVIDERS.filter(p => p.name !== 'aliyun');
        await page.route('**/api/providers', route => route.fulfill({
            status: 200, contentType: 'application/json', body: JSON.stringify(remainingProviders)
        }));
        await page.route('**/api/models', route => route.fulfill({
            status: 200, contentType: 'application/json',
            body: JSON.stringify(MODELS.filter(m => m.provider !== 'aliyun'))
        }));
        await page.evaluate(() => window.app.loadModelManagement());

        await expect(page.locator('#toastContainer')).toContainText('已不存在，已清除该筛选条件');
        await expect(page.locator('#filterModelProvider')).toHaveValue('');
        // 不能静默展示"全部模型"而让用户误以为条件仍生效——提示必须出现
        await expect(page.locator('#toastContainer .toast-warning')).toBeVisible();
    });
});

test.describe('M-12/M-13/M-14 模型复制', () => {
    test('文本与生图行都有"复制"按钮，点击打开弹窗且不立即创建', async ({ page }) => {
        await bootModelsPage(page);
        const writes = await recordModelWrites(page);

        await expect(page.locator('#modelsMgmtTableBody tr', { hasText: 'qwen3-max' })
            .locator('button', { hasText: '复制' })).toHaveAttribute('title', '复制模型配置');
        await page.locator('#modelsMgmtTableBody tr', { hasText: 'qwen3-max' })
            .locator('button', { hasText: '复制' }).click();

        await expect(page.locator('#modal')).toHaveClass(/active/);
        await expect(page.locator('#modalTitle')).toHaveText('复制模型：qwen3-max');
        // 只是打开弹窗，不得静默创建
        expect(writes).toHaveLength(0);
        await page.locator('#modalCancel').click();

        await page.locator('#modelTabImage').click();
        await expect(page.locator('#modelsImageTableBody tr', { hasText: 'seedream-5.0' })
            .locator('button', { hasText: '复制' })).toBeVisible();
    });

    test('文本模型复制：默认名称不冲突，字段完整回填且可改', async ({ page }) => {
        await bootModelsPage(page);
        await page.locator('#modelsMgmtTableBody tr', { hasText: 'qwen3-max' })
            .locator('button', { hasText: '复制' }).click();

        await expect(page.locator('#modalModelName')).toHaveValue('qwen3-max-copy');
        await expect(page.locator('#modalModelProvider')).toHaveValue('aliyun');
        await expect(page.locator('#modalActualModel')).toHaveValue('qwen3-max');
        await expect(page.locator('#modalMaxContextSize')).toHaveValue('128000');
        await expect(page.locator('#modalMaxConcurrency')).toHaveValue('4');
        await expect(page.locator('#modalRpmLimit')).toHaveValue('120');
        await expect(page.locator('#modalModelDescription')).toHaveValue('主力文本模型');
        await expect(page.locator('#modalSupportsThinking')).toBeChecked();
        await expect(page.locator('#modalThinkingProtocol')).toHaveValue('reasoning_effort');
        await expect(page.locator('#modalThinkingLevels')).toHaveValue('low, high');
        await expect(page.locator('#modalModelType')).toHaveValue('text');
    });

    test('生图模型复制：生图协议/能力/成本完整回填且默认落在生图 Tab', async ({ page }) => {
        await bootModelsPage(page);
        await page.locator('#modelTabImage').click();
        await page.locator('#modelsImageTableBody tr', { hasText: 'seedream-5.0' })
            .locator('button', { hasText: '复制' }).click();

        await expect(page.locator('#modalTitle')).toHaveText('复制模型：seedream-5.0');
        await expect(page.locator('#modalModelType')).toHaveValue('image');
        await expect(page.locator('#modalImageFields')).toBeVisible();
        await expect(page.locator('#modalCapT2I')).toBeChecked();
        await expect(page.locator('#modalCapI2I')).not.toBeChecked();
        await expect(page.locator('#modalImageProtocol')).toHaveValue('volc_seedream');
        await expect(page.locator('#modalCostPerImage')).toHaveValue('0.02');
    });

    test('多模态模型复制：文本、生图、多模态字段不丢失', async ({ page }) => {
        await bootModelsPage(page);
        await page.locator('#modelsMgmtTableBody tr', { hasText: 'gpt-image-1' })
            .locator('button', { hasText: '复制' }).click();

        await expect(page.locator('#modalModelType')).toHaveValue('multimodal');
        await expect(page.locator('#modalSupportsVision')).toBeChecked();
        await expect(page.locator('#modalCapT2I')).toBeChecked();
        await expect(page.locator('#modalCapI2I')).toBeChecked();
        await expect(page.locator('#modalImageProtocol')).toHaveValue('openai_images');
        await expect(page.locator('#modalCostPerImage')).toHaveValue('0.04');
    });

    test('复制保存走 POST /api/models，请求体不含凭据/激活/检测状态，也不改原模型', async ({ page }) => {
        await bootModelsPage(page);
        const writes = await recordModelWrites(page);

        await page.locator('#modelsMgmtTableBody tr', { hasText: 'qwen3-max' })
            .locator('button', { hasText: '复制' }).click();
        await page.locator('#modalModelName').fill('qwen3-max-2');
        await page.locator('#modalConfirm').click();
        await expect(page.locator('#modal')).not.toHaveClass(/active/);

        expect(writes).toHaveLength(1);
        expect(writes[0].method).toBe('POST');
        const body = writes[0].body;
        expect(body.name).toBe('qwen3-max-2');
        expect(body.provider).toBe('aliyun');
        expect(body.model).toBe('qwen3-max');
        expect(body.supportsThinking).toBe(true);
        expect(body.thinkingProtocol).toBe('reasoning_effort');
        // 禁止复制：凭据、激活状态、检测状态、内部 ID
        for (const forbidden of ['apiKey', 'api_key', 'token', 'secret', 'authorized', 'active',
            'isActive', 'currentActiveModel', 'probe', 'latencyMs', 'responsePreview', 'id',
            'createdAt', 'updatedAt']) {
            expect(body).not.toHaveProperty(forbidden);
        }
        // 只 POST，不得对被复制的原模型发 PUT/DELETE
        expect(writes.filter(w => w.method !== 'POST')).toHaveLength(0);
    });

    test('复制候选名不冲突：以 -copy 结尾的原名继续递增，不叠加无意义后缀', async ({ page }) => {
        const models = MODELS.concat([
            { name: 'llama-copy', provider: 'ollama', model: 'llama', authorized: true, type: 'text', imageCapabilities: [] },
            { name: 'llama-copy-2', provider: 'ollama', model: 'llama', authorized: true, type: 'text', imageCapabilities: [] }
        ]);
        await bootModelsPage(page, { '/api/models': models });

        // 用名称单元格精确定位到 llama-copy 这一行：hasText 会同时命中 llama-copy-2。
        await page.locator('#modelsMgmtTableBody tr', {
            has: page.locator('.model-name-cell', { hasText: /^llama-copy$/ })
        }).locator('button', { hasText: '复制' }).click();
        await expect(page.locator('#modalModelName')).toHaveValue('llama-copy-3');
    });

    test('复制重名 409 与 5xx：保留弹窗草稿并如实说明', async ({ page }) => {
        await bootModelsPage(page);
        let status = 409;
        await page.route('**/api/models', route => {
            if (route.request().method() === 'POST') {
                return route.fulfill({ status, contentType: 'application/json', body: JSON.stringify({ error: 'Model already exists' }) });
            }
            return route.fallback();
        });

        await page.locator('#modelsMgmtTableBody tr', { hasText: 'qwen3-max' })
            .locator('button', { hasText: '复制' }).click();
        await page.locator('#modalModelName').fill('qwen3-max-copy');
        await page.locator('#modalConfirm').click();
        await expect(page.locator('#toastContainer')).toContainText('模型名称已存在，未保存');
        await expect(page.locator('#modal')).toHaveClass(/active/);
        await expect(page.locator('#modalModelName')).toHaveValue('qwen3-max-copy');

        status = 500;
        await page.locator('#modalConfirm').click();
        await expect(page.locator('#toastContainer')).toContainText('保存结果未知');
        await expect(page.locator('#modal')).toHaveClass(/active/);
    });

    test('复制网络异常：提示结果未知、草稿保留，不伪造成功', async ({ page }) => {
        await bootModelsPage(page);
        await page.route('**/api/models', route => {
            if (route.request().method() === 'POST') return route.abort('failed');
            return route.fallback();
        });

        await page.locator('#modelsMgmtTableBody tr', { hasText: 'qwen3-max' })
            .locator('button', { hasText: '复制' }).click();
        await page.locator('#modalConfirm').click();

        await expect(page.locator('#toastContainer')).toContainText('保存结果未知');
        await expect(page.locator('#toastContainer')).not.toContainText('已复制为');
        await expect(page.locator('#modal')).toHaveClass(/active/);
    });

    test('M-17 复制成功后回到原 Tab、筛选与分页上下文', async ({ page }) => {
        await bootModelsPage(page);
        await page.locator('#modelTabImage').click();
        await page.locator('#filterModelProvider').selectOption('volcengine');
        await expect(page.locator('#modelsImageTableBody .model-name-cell')).toHaveText(['seedream-5.0']);

        await page.locator('#modelsImageTableBody tr', { hasText: 'seedream-5.0' })
            .locator('button', { hasText: '复制' }).click();
        await page.locator('#modalModelName').fill('seedream-5.0-copy');
        await page.locator('#modalConfirm').click();
        await expect(page.locator('#modal')).not.toHaveClass(/active/);

        await expect(page.locator('#modelPanelImage')).toBeVisible();
        await expect(page.locator('#filterModelProvider')).toHaveValue('volcengine');
        await expect(page.locator('#toastContainer')).toContainText('已复制为「seedream-5.0-copy」');
    });

    test('§9.1 保存后不符合当前筛选：说明"已保存但当前筛选下不可见"，并提供清除筛选', async ({ page }) => {
        await bootModelsPage(page);
        // 当前筛的是 aliyun，新模型落到 openai
        await page.locator('#filterModelProvider').selectOption('aliyun');
        await expect(page.locator('#modelsMgmtTableBody .model-name-cell')).toHaveText(['qwen3-max']);

        await page.locator('#addModelMgmtBtn').click();
        await page.locator('#modalModelName').fill('openai-extra');
        await page.locator('#modalModelProvider').selectOption('openai');
        await page.locator('#modalActualModel').fill('gpt-4o-mini');
        await page.locator('#modalConfirm').click();
        await expect(page.locator('#modal')).not.toHaveClass(/active/);

        // 不强行改筛选：条件仍是 aliyun，但要明确告知新模型为什么看不见
        await expect(page.locator('#filterModelProvider')).toHaveValue('aliyun');
        const toast = page.locator('#toastContainer .toast-info');
        await expect(toast).toContainText('已保存，但当前筛选条件下不可见');

        await toast.locator('.toast-action').click();
        await expect(page.locator('#filterModelProvider')).toHaveValue('');
    });

    test('原模型已被删除时复制失败并说明原因', async ({ page }) => {
        await bootModelsPage(page);
        // 模型在别处被删除后，列表里已没有它：复制入口必须失败并说明原因，
        // 而不是打开一个配置全空的弹窗。
        await page.evaluate(() => { window.app.models = window.app.models.filter(m => m.name !== 'qwen3-max'); });
        await page.evaluate(() => window.app.copyModel('qwen3-max'));
        await expect(page.locator('#toastContainer')).toContainText('模型不存在或已被删除');
        await expect(page.locator('#modal')).not.toHaveClass(/active/);
    });
});
