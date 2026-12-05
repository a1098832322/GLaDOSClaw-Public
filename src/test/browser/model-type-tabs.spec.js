const { test, expect } = require('@playwright/test');
const { installApiFixtures } = require('./support/console-api-fixtures');

/**
 * OPT-IMG-001 / OPT-IMG-002：模型管理页与主对话模型选择器的类型 Tab 化。
 *
 * OPT-IMG-001（配置视角）：模型管理页拆「文本模型 / 生图模型」两个 Tab，
 * 共用同一套 CRUD 与同一份 ModelDefinition；双能力模型在两个 Tab 都出现但只有一份定义。
 * OPT-IMG-002（使用视角）：对话模型选择器组内按 Provider 折叠；需求 §14 FR-09.4 之后
 * 对话模型下拉只保留文本口径——生图模型选择迁到输入框下方的 AI 生图模式
 * （见 image-mode.spec.js），聊天请求不再携带 imageModel。
 */

const MODELS = [
    {
        name: 'qwen3-max', provider: 'aliyun', model: 'qwen3-max', authorized: true,
        supportsThinking: true, thinkingProtocol: 'reasoning_effort', thinkingLevels: ['low', 'high'],
        maxContextSize: 128000, type: 'text', imageCapabilities: []
    },
    {
        name: 'gpt-4o', provider: 'openai', model: 'gpt-4o', authorized: true,
        supportsThinking: false, supportsVision: true, maxContextSize: 128000,
        type: 'text', imageCapabilities: []
    },
    {
        name: 'seedream-5.0', provider: 'volcengine', model: 'doubao-seedream-5-0', authorized: true,
        type: 'image', imageCapabilities: ['t2i', 'i2i'], imageProtocol: 'volc_seedream', costPerImage: 0.02
    },
    {
        name: 'local-sd', provider: 'ollama', model: 'sdxl-turbo', authorized: true,
        type: 'image', imageCapabilities: ['t2i'], imageProtocol: 'sd_webui'
    },
    {
        // 双能力模型：识图（文本 Tab）+ 生图（生图 Tab），只有一份定义
        name: 'gpt-image-1', provider: 'openai', model: 'gpt-image-1', authorized: true,
        supportsVision: true, type: 'multimodal', imageCapabilities: ['t2i', 'i2i'],
        imageProtocol: 'openai_images', costPerImage: 0.04
    }
];

const BASE_CONFIG = { provider: 'openai', model: 'qwen3-max', visionModel: '' };

/**
 * 本 spec 的模型引用了 aliyun/volcengine/ollama，必须让它们也出现在授权提供商
 * 列表里：编辑弹窗的提供商下拉只列已授权提供商，来源 Provider 不在里面时
 * 编辑会被"来源 Provider 失权"防护阻断（与 model-management.optimization.spec.js
 * 的夹具口径一致），否则就是靠旧缺陷（下拉空值照样保存）才通过的假夹具。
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
    await page.goto('/');
    await page.evaluate(() => { window.location.hash = '#model-management'; });
    await expect(page.locator('#modelsMgmtTableBody')).toBeVisible();
}

async function bootChat(page, overrides = {}) {
    await installApiFixtures(page, Object.assign({
        '/api/models': MODELS,
        '/api/config/model': BASE_CONFIG
    }, overrides));
    await page.goto('/');
    await expect(page.locator('#chatInput')).toBeVisible();
}

/** 确保模型弹层处于展开状态（触发器是开/关切换，重复点击会把它关掉）。 */
async function openModelPopover(page) {
    const popover = page.locator('#chatModelPopover');
    if (!(await popover.isVisible())) {
        await page.locator('#chatModelTrigger').click();
    }
    await expect(popover).toBeVisible();
    return popover;
}

test.describe('OPT-IMG-001 模型管理页类型 Tab', () => {
    test('文本/生图 Tab 各自筛选，列不再混杂，双能力模型两处都在且只有一份定义', async ({ page }) => {
        await bootModelsPage(page);

        // 文本 Tab：文本 + 多模态（识图入口不丢），不含纯图像模型
        const textNames = await page.locator('#modelsMgmtTableBody .model-name-cell').allTextContents();
        expect(textNames).toEqual(['qwen3-max', 'gpt-4o', 'gpt-image-1']);
        expect(textNames).not.toContain('seedream-5.0');
        // 文本 Tab 的列里没有生图字段
        await expect(page.locator('#modelPanelText')).not.toContainText('生图协议');

        // 生图 Tab：只列 image/multimodal
        await page.locator('#modelTabImage').click();
        const imageNames = await page.locator('#modelsImageTableBody .model-name-cell').allTextContents();
        expect(imageNames).toEqual(['seedream-5.0', 'local-sd', 'gpt-image-1']);
        expect(imageNames).not.toContain('qwen3-max');
        // 生图 Tab 的列里没有思考/多模态列，但有图像能力与成本
        await expect(page.locator('#modelPanelImage')).toContainText('生图协议');
        await expect(page.locator('#modelPanelImage')).not.toContainText('上下文长度');

        // 双能力模型在两个 Tab 各出现一次，不是两份定义
        await expect(page.locator('#modelsImageTableBody tr', { hasText: 'gpt-image-1' })).toHaveCount(1);
        await page.locator('#modelTabText').click();
        await expect(page.locator('#modelsMgmtTableBody tr', { hasText: 'gpt-image-1' })).toHaveCount(1);
        // 分页计数按当前 Tab 口径
        await expect(page.locator('#totalModels')).toHaveText('3');
        await expect(page.locator('#modelTotalUnit')).toHaveText('个文本模型');
        await page.locator('#modelTabImage').click();
        await expect(page.locator('#totalModels')).toHaveText('3');
        await expect(page.locator('#modelTotalUnit')).toHaveText('个生图模型');
    });

    test('Tab 支持键盘操作且 ARIA 状态与面板一致', async ({ page }) => {
        await bootModelsPage(page);
        const textTab = page.locator('#modelTabText');
        const imageTab = page.locator('#modelTabImage');

        await expect(textTab).toHaveAttribute('aria-selected', 'true');
        await expect(textTab).toHaveAttribute('tabindex', '0');
        await expect(imageTab).toHaveAttribute('tabindex', '-1');
        await expect(page.locator('#modelPanelImage')).toBeHidden();

        // ←/→ 在 Tab 间移动并把焦点交给新 Tab
        await textTab.focus();
        await page.keyboard.press('ArrowRight');
        await expect(imageTab).toHaveAttribute('aria-selected', 'true');
        await expect(imageTab).toBeFocused();
        await expect(page.locator('#modelPanelImage')).toBeVisible();
        await expect(page.locator('#modelPanelText')).toBeHidden();

        await page.keyboard.press('Home');
        await expect(textTab).toHaveAttribute('aria-selected', 'true');
        await expect(page.locator('#modelPanelText')).toBeVisible();
    });

    test('从生图 Tab 新增：弹窗内默认生图 Tab，能力与协议必填', async ({ page }) => {
        let postBody;
        await bootModelsPage(page);
        await page.route('**/api/models', route => {
            if (route.request().method() !== 'POST') return route.fallback();
            postBody = route.request().postDataJSON();
            return route.fulfill({ status: 201, contentType: 'application/json', body: '{"success":true}' });
        });
        await page.locator('#modelTabImage').click();
        await page.locator('#addModelMgmtBtn').click();

        // 弹窗内部 Tab：从生图页签进入时默认落在生图 Tab
        await expect(page.locator('#modalTabImage')).toHaveAttribute('aria-selected', 'true');
        await expect(page.locator('#modalModelType')).toHaveValue('image');
        await expect(page.locator('#modalImageFields')).toBeVisible();
        await expect(page.locator('#modalTextFields')).toBeHidden();
        await expect(page.locator('#modalInputCost')).toBeHidden();
        await page.locator('#modalInputCost').evaluate(el => { el.value = ''; });
        // 协议未选（占位项）→ 直接保存被拦下并提示
        await page.locator('#modalModelName').fill('new-image-model');
        await page.locator('#modalModelProvider').selectOption('openai');
        await page.locator('#modalActualModel').fill('some-image-model');
        await page.locator('#modalConfirm').click();
        await expect(page.locator('#toastContainer')).toContainText('图像模型必须至少选择一项图像能力');

        // 补上能力与协议后可以提交
        await page.locator('#modalCapT2I').check();
        await page.locator('#modalImageProtocol').selectOption('openai_images');
        await page.locator('#modalConfirm').click();
        await expect(page.locator('#modal')).not.toHaveClass(/active/);
        expect(postBody.inputCostPerMillion).toBeUndefined();
        expect(postBody.cachedInputCostPerMillion).toBeUndefined();
        expect(postBody.outputCostPerMillion).toBeUndefined();
    });

    test('弹窗内部 Tab 切换不丢草稿：文本侧已填内容在切回后原样保留', async ({ page }) => {
        await bootModelsPage(page);
        await page.locator('#addModelMgmtBtn').click();

        // 文本 Tab 默认选中；填入文本侧草稿
        await expect(page.locator('#modalTabText')).toHaveAttribute('aria-selected', 'true');
        await page.locator('#modalModelName').fill('draft-keep');
        await page.locator('#modalMaxContextSize').fill('64000');
        await page.locator('#modalThinkingLevels').fill('low, high');
        await page.locator('#modalInputCost').fill('2.5');

        // 切到生图 Tab：文本面板隐藏但数据仍在；类型跟随变为 image
        await page.locator('#modalTabImage').click();
        await expect(page.locator('#modalImageFields')).toBeVisible();
        await expect(page.locator('#modalModelType')).toHaveValue('image');

        // 切回文本 Tab：草稿原样保留，类型回到 text
        await page.locator('#modalTabText').click();
        await expect(page.locator('#modalMaxContextSize')).toHaveValue('64000');
        await expect(page.locator('#modalThinkingLevels')).toHaveValue('low, high');
        await expect(page.locator('#modalInputCost')).toHaveValue('2.5');
        await expect(page.locator('#modalModelType')).toHaveValue('text');
    });

    test('弹窗内勾选多模态：类型变 multimodal 且提交体携带完整图像字段', async ({ page }) => {
        let postBody = null;
        await bootModelsPage(page);
        await page.route('**/api/models', route => {
            if (route.request().method() === 'POST') {
                postBody = route.request().postDataJSON();
                return route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify({ success: true }) });
            }
            return route.fallback();
        });
        await page.locator('#modelTabImage').click();
        await page.locator('#addModelMgmtBtn').click();
        await page.locator('#modalModelName').fill('dual-model');
        await page.locator('#modalModelProvider').selectOption('openai');
        await page.locator('#modalActualModel').fill('gpt-image-x');
        await page.locator('#modalCapT2I').check();
        await page.locator('#modalCapI2I').check();
        await page.locator('#modalImageProtocol').selectOption('openai_images');
        await page.locator('#modalCostPerImage').fill('0.04');
        // 双能力：勾选「同时保留文本对话与识图能力」
        await page.locator('#modalDualText').check();
        await expect(page.locator('#modalModelType')).toHaveValue('multimodal');

        // 文本 Tab 上给出多模态提示，且文本侧字段仍可填写（一份定义两个场景）
        await page.locator('#modalTabText').click();
        await expect(page.locator('#modalTextKindHint')).toBeVisible();
        await expect(page.locator('#modalModelType')).toHaveValue('multimodal');
        await page.locator('#modalSupportsVision').check();
        await page.locator('#modalInputCost').fill('2.5');

        await page.locator('#modalConfirm').click();
        await expect(page.locator('#modal')).not.toHaveClass(/active/);
        expect(postBody.inputCostPerMillion).toBe(2.5);
        expect(postBody.type).toBe('multimodal');
        expect(postBody.imageCapabilities).toEqual(['t2i', 'i2i']);
        expect(postBody.imageProtocol).toBe('openai_images');
        expect(postBody.costPerImage).toBe(0.04);
        expect(postBody.supportsVision).toBe(true);
    });

    test('弹窗内部 Tab 支持键盘操作且 ARIA 状态一致', async ({ page }) => {
        await bootModelsPage(page);
        await page.locator('#addModelMgmtBtn').click();
        const tabText = page.locator('#modalTabText');
        const tabImage = page.locator('#modalTabImage');

        await expect(tabText).toHaveAttribute('tabindex', '0');
        await expect(tabImage).toHaveAttribute('tabindex', '-1');

        await tabText.focus();
        await page.keyboard.press('ArrowRight');
        await expect(tabImage).toHaveAttribute('aria-selected', 'true');
        await expect(tabImage).toBeFocused();
        await expect(page.locator('#modalImageFields')).toBeVisible();
        await expect(page.locator('#modalTextFields')).toBeHidden();

        await page.keyboard.press('Home');
        await expect(tabText).toHaveAttribute('aria-selected', 'true');
        await expect(page.locator('#modalTextFields')).toBeVisible();
    });

    test('保存失败保留草稿：409 说明未保存，5xx/超时说结果未知', async ({ page }) => {
        let respond = (route) => route.fulfill({ status: 409, contentType: 'application/json', body: JSON.stringify({ error: 'Model already exists' }) });
        await bootModelsPage(page);
        await page.route('**/api/models', route => {
            if (route.request().method() === 'POST') return respond(route);
            return route.fallback();
        });

        await page.locator('#modelTabImage').click();
        await page.locator('#addModelMgmtBtn').click();
        await page.locator('#modalModelName').fill('dup-model');
        await page.locator('#modalModelProvider').selectOption('openai');
        await page.locator('#modalActualModel').fill('dup-model');
        await page.locator('#modalCapT2I').check();
        await page.locator('#modalImageProtocol').selectOption('sd_webui');
        await page.locator('#modalConfirm').click();

        await expect(page.locator('#toastContainer')).toContainText('模型名称已存在，未保存');
        // 草稿保留：弹窗仍打开且输入未被清空
        await expect(page.locator('#modal')).toHaveClass(/active/);
        await expect(page.locator('#modalModelName')).toHaveValue('dup-model');
        await expect(page.locator('#modalImageProtocol')).toHaveValue('sd_webui');

        // 服务端 5xx：结果未知（不能笼统说失败）
        respond = (route) => route.fulfill({ status: 500, contentType: 'application/json', body: JSON.stringify({ error: 'boom' }) });
        await page.locator('#modalConfirm').click();
        await expect(page.locator('#toastContainer')).toContainText('保存结果未知');
        await expect(page.locator('#modal')).toHaveClass(/active/);
    });

    test('编辑回填图像字段；从文本 Tab 编辑双能力模型不丢生图配置', async ({ page }) => {
        let putBody = null;
        await bootModelsPage(page);
        await page.route('**/api/models/**', route => {
            if (route.request().method() === 'PUT') {
                putBody = route.request().postDataJSON();
                return route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify({ success: true }) });
            }
            return route.fallback();
        });

        // 生图 Tab 打开编辑：类型/能力/协议/成本都回填
        await page.locator('#modelTabImage').click();
        await page.locator('#modelsImageTableBody tr', { hasText: 'seedream-5.0' })
            .locator('button', { hasText: '编辑' }).click();
        await expect(page.locator('#modalEditModelType')).toHaveValue('image');
        await expect(page.locator('#modalEditCapT2I')).toBeChecked();
        await expect(page.locator('#modalEditCapI2I')).toBeChecked();
        await expect(page.locator('#modalEditImageProtocol')).toHaveValue('volc_seedream');
        await expect(page.locator('#modalEditCostPerImage')).toHaveValue('0.02');
        await page.locator('#modalEditCostPerImage').fill('0.03');
        await page.locator('#modalConfirm').click();
        await expect(page.locator('#modal')).not.toHaveClass(/active/);
        expect(putBody.costPerImage).toBe(0.03);
        expect(putBody.imageCapabilities).toEqual(['t2i', 'i2i']);
        expect(putBody.imageProtocol).toBe('volc_seedream');

        // 双能力模型从文本 Tab 编辑：不能把生图字段丢掉
        putBody = null;
        await page.locator('#modelTabText').click();
        await page.locator('#modelsMgmtTableBody tr', { hasText: 'gpt-image-1' })
            .locator('button', { hasText: '编辑' }).click();
        await expect(page.locator('#modalEditModelType')).toHaveValue('multimodal');
        await expect(page.locator('#modalEditImageProtocol')).toHaveValue('openai_images');
        await page.locator('#modalEditDescription').fill('双能力模型');
        await page.locator('#modalConfirm').click();
        await expect(page.locator('#modal')).not.toHaveClass(/active/);
        expect(putBody.type).toBe('multimodal');
        expect(putBody.imageCapabilities).toEqual(['t2i', 'i2i']);
        expect(putBody.imageProtocol).toBe('openai_images');
        expect(putBody.costPerImage).toBe(0.04);
    });

    test('生图 Tab 空列表有明确提示（指向生图登记口径）', async ({ page }) => {
        await bootModelsPage(page, {
            '/api/models': MODELS.filter((model) => model.type === 'text')
        });
        await page.locator('#modelTabImage').click();
        await expect(page.locator('#modelsImageTableBody')).toContainText('还没有登记生图模型');
        await expect(page.locator('#modelsImageTableBody')).toContainText('生图协议');
    });

    test('首次加载失败渲染错误态而不是空列表，两个 Tab 都不伪装成"没有模型"', async ({ page }) => {
        await installApiFixtures(page, {
            '/api/models': route => route.fulfill({
                status: 500, contentType: 'application/json', body: JSON.stringify({ error: 'boom' })
            }),
            '/api/config/model': BASE_CONFIG
        });
        await page.goto('/');
        await page.evaluate(() => { window.location.hash = '#model-management'; });

        await expect(page.locator('#modelsMgmtTableBody')).toContainText('加载失败');
        await expect(page.locator('#modelsMgmtTableBody')).not.toContainText('还没有登记');
        await page.locator('#modelTabImage').click();
        await expect(page.locator('#modelsImageTableBody')).toContainText('加载失败');
        await expect(page.locator('#modelsImageTableBody')).not.toContainText('还没有登记生图模型');
    });

    test('刷新失败时保留上次数据并提示，不丢列表也不伪装成空', async ({ page }) => {
        await bootModelsPage(page);
        await expect(page.locator('#modelsMgmtTableBody .model-name-cell').first()).toBeVisible();

        await page.route('**/api/models', route => route.fulfill({
            status: 500, contentType: 'application/json', body: JSON.stringify({ error: 'boom' })
        }));
        await page.evaluate(() => window.app.loadModelManagement());

        // 旧数据仍在（没有被清空），并明确告知这是上次数据
        await expect(page.locator('#modelsMgmtTableBody')).toContainText('刷新失败，当前为上次数据');
        await expect(page.locator('#modelsMgmtTableBody tr', { hasText: 'qwen3-max' })).toBeVisible();
        await page.locator('#modelTabImage').click();
        await expect(page.locator('#modelsImageTableBody')).toContainText('刷新失败，当前为上次数据');
        await expect(page.locator('#modelsImageTableBody tr', { hasText: 'seedream-5.0' })).toBeVisible();
    });

    test('权限拒绝（403）如实说明未保存', async ({ page }) => {
        await bootModelsPage(page);
        await page.route('**/api/models', route => {
            if (route.request().method() === 'POST') {
                return route.fulfill({ status: 403, contentType: 'application/json', body: JSON.stringify({ error: 'forbidden' }) });
            }
            return route.fallback();
        });

        await page.locator('#addModelMgmtBtn').click();
        await page.locator('#modalModelName').fill('no-perm');
        await page.locator('#modalModelProvider').selectOption('openai');
        await page.locator('#modalActualModel').fill('no-perm');
        await page.locator('#modalConfirm').click();
        await expect(page.locator('#toastContainer')).toContainText('没有权限，未保存');
        await expect(page.locator('#modal')).toHaveClass(/active/);
    });

    test('移动视口（375px）下 Tab 可用且不产生整页横向溢出', async ({ page }) => {
        await page.setViewportSize({ width: 375, height: 812 });
        await bootModelsPage(page);

        await expect(page.locator('#modelTabImage')).toBeVisible();
        await page.locator('#modelTabImage').click();
        await expect(page.locator('#modelPanelImage')).toBeVisible();

        const overflow = await page.evaluate(() => document.documentElement.scrollWidth - document.documentElement.clientWidth);
        expect(overflow).toBeLessThanOrEqual(1);
    });
});

test.describe('对话模型选择器（文本口径，OPT-IMG-002 收敛后）', () => {
    test('只列文本与多模态模型，纯图像模型不出现在对话选择里', async ({ page }) => {
        await bootChat(page);
        const popover = await openModelPopover(page);

        const textValues = await popover.locator('#chatModelOptions input[name="chatModelChoice"]').evaluateAll(
            (nodes) => nodes.map((node) => node.value));
        expect(textValues).toContain('qwen3-max');
        expect(textValues).toContain('gpt-image-1');
        expect(textValues).not.toContain('seedream-5.0');
        expect(textValues).not.toContain('local-sd');
        // 双能力模型在对话选择里标出可生图（生图模型选择本身已迁到 AI 生图模式）
        await expect(popover.locator('.model-option', { hasText: 'gpt-image-1' })).toContainText('✦可生图');
        // 弹层不再有生图 Tab / 生图单选项
        await expect(page.locator('#chatModelTabImage')).toHaveCount(0);
        await expect(popover.locator('input[name="chatImageModelChoice"]')).toHaveCount(0);
    });

    test('Provider 分组显示数量、可折叠且折叠状态保持；aria-expanded 与实际一致', async ({ page }) => {
        await bootChat(page);
        const popover = await openModelPopover(page);

        const aliGroup = popover.locator('.model-group-toggle', { hasText: 'aliyun' });
        await expect(aliGroup).toHaveAttribute('aria-expanded', 'true');
        await expect(aliGroup.locator('.model-group-count')).toHaveText('1');
        await expect(popover.locator('input[name="chatModelChoice"][value="qwen3-max"]')).toBeVisible();

        // 折叠后组内选项不可见（也就无法误选）
        await aliGroup.click();
        await expect(aliGroup).toHaveAttribute('aria-expanded', 'false');
        await expect(popover.locator('input[name="chatModelChoice"][value="qwen3-max"]')).toBeHidden();

        // 关闭再打开弹层：手动折叠不应被无故展开
        await page.keyboard.press('Escape');
        await expect(popover).toBeHidden();
        await openModelPopover(page);
        await expect(popover.locator('.model-group-toggle', { hasText: 'aliyun' }))
            .toHaveAttribute('aria-expanded', 'false');

        // 键盘可达：聚焦分组标题后用 Enter 展开
        await popover.locator('.model-group-toggle', { hasText: 'aliyun' }).focus();
        await page.keyboard.press('Enter');
        await expect(popover.locator('input[name="chatModelChoice"][value="qwen3-max"]')).toBeVisible();
    });

    test('文本模型选择随聊天请求发送，且请求体不含任何生图模型字段', async ({ page }) => {
        let capturedBody = null;
        await bootChat(page);
        await page.route('**/api/chat/stream', route => {
            capturedBody = route.request().postDataJSON();
            route.fulfill({
                status: 200,
                contentType: 'text/event-stream',
                body: 'data: {"type":"CONTENT","content":"好"}\n\ndata: [DONE]\n\n'
            });
        });

        const popover = await openModelPopover(page);
        await popover.locator('input[name="chatModelChoice"][value="gpt-4o"]').check();

        await page.locator('#chatInput').fill('画一只猫');
        await page.locator('#chatInput').press('Enter');
        await page.waitForTimeout(300);
        expect(capturedBody.modelSelection).toEqual({ model: 'gpt-4o' });
        expect(capturedBody.modelSelection.imageModel).toBeUndefined();

        // 选回"跟随环境默认"：清除本轮覆盖
        await openModelPopover(page);
        await popover.locator('input[name="chatModelChoice"][value=""]').check();
        await page.locator('#chatInput').fill('再画一张');
        await page.locator('#chatInput').press('Enter');
        await page.waitForTimeout(300);
        expect(capturedBody.modelSelection).toBeUndefined();
    });

    test('会话级持久化：刷新后文本模型选择恢复', async ({ page }) => {
        const sessionKey = 'web:1757000000999:model-tab-user';
        await page.addInitScript(key => {
            localStorage.setItem('glados_chat_session', key);
        }, sessionKey);
        await bootChat(page);

        const popover = await openModelPopover(page);
        await popover.locator('input[name="chatModelChoice"][value="gpt-4o"]').check();

        // 刷新（同一会话）后从 localStorage 恢复
        await page.reload();
        await expect(page.locator('#chatInput')).toBeVisible();
        await expect(page.locator('#chatModelTriggerText')).toHaveText('模型：gpt-4o');

        await openModelPopover(page);
        await expect(page.locator('#chatModelOptions input[name="chatModelChoice"][value="gpt-4o"]')).toBeChecked();
    });

    test('模型列表加载失败时弹层给出失败提示，而不是伪装成空列表', async ({ page }) => {
        await bootChat(page);
        await page.route('**/api/models', route => route.fulfill({
            status: 500, contentType: 'application/json', body: JSON.stringify({ error: 'boom' })
        }));
        await page.evaluate(() => window.app.loadChatModelControls());

        await openModelPopover(page);
        await expect(page.locator('#chatModelOptions .model-options-empty')).toContainText('模型列表加载失败');
    });

    test('移动视口（375px）下分组可用且弹层不溢出', async ({ page }) => {
        await page.setViewportSize({ width: 375, height: 812 });
        await bootChat(page);

        const popover = await openModelPopover(page);
        await expect(popover).toBeVisible();
        await expect(popover.locator('.model-group-toggle').first()).toBeVisible();

        const box = await popover.boundingBox();
        expect(box.width).toBeLessThanOrEqual(375);
        const overflow = await page.evaluate(() => document.documentElement.scrollWidth - document.documentElement.clientWidth);
        expect(overflow).toBeLessThanOrEqual(1);
    });
});
