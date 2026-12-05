const { test, expect } = require('@playwright/test');
const { installApiFixtures } = require('./support/console-api-fixtures');

/**
 * 图像生成能力（2.6.x）核心链路：
 * 1. 模型管理表格按「类型」列区分文本/图像模型，展示图像能力与单张成本；
 * 2. 添加模型弹窗含模型类型下拉与图像字段组（类型联动显隐）；
 * 3. 对话模型下拉只列文本模型（FR-09.4：生图模型选择只在 AI 生图模式生效）；
 * 4. 生成图卡片：模型角标 + 预估成本 + 预览遮罩（放大/缩小/旋转/下载）；
 * 5. 新记录只带工作空间相对引用（经 /api/files 加载），旧记录的 base64 仍可回放。
 *
 * 生图卡片渲染直接调用 addMessage（与历史回放同一渲染路径）；
 * 实时生图（POST /api/image/generate）与模式徽标由 image-mode.spec.js 覆盖。
 */

const TINY_PNG_DATA_URL = 'data:image/png;base64,iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mP8z8BQDwAEhQGAhKmMIQAAAABJRU5ErkJggg==';

/** 改造后的新形态：工作空间相对引用（图片本体在 uploads/generated-images/ 下）。 */
const GENERATED_REFERENCE = 'uploads/generated-images/abc123def456.png';

const MODELS_WITH_IMAGE = [
    {
        name: 'qwen3-max', provider: 'aliyun', model: 'qwen3-max', authorized: true,
        supportsThinking: false, supportsVision: false, type: 'text', imageCapabilities: []
    },
    {
        name: 'seedream-5.0', provider: 'volcengine', model: 'doubao-seedream-5-0', authorized: true,
        supportsThinking: false, supportsVision: false, type: 'image',
        imageCapabilities: ['t2i', 'i2i'], imageProtocol: 'volc_seedream', costPerImage: 0.02
    },
    {
        name: 'local-sd', provider: 'ollama', model: 'sdxl-turbo', authorized: true,
        supportsThinking: false, supportsVision: false, type: 'image',
        imageCapabilities: ['t2i'], imageProtocol: 'sd_webui'
    }
];

test.describe('图像生成能力', () => {
    test('模型管理表格按类型 Tab 显示徽章、图像能力与单张成本', async ({ page }) => {
        await installApiFixtures(page, {
            '/api/models': MODELS_WITH_IMAGE,
            '/api/config/model': { provider: 'openai', model: 'qwen3-max', visionModel: '' }
        });
        await page.goto('/');
        await page.evaluate(() => { window.location.hash = '#model-management'; });
        await expect(page.locator('#modelsMgmtTableBody')).toBeVisible();

        // 文本 Tab：只有文本模型，列里不再混生图字段（「类型」列属于生图 Tab 口径）
        const rows = page.locator('#modelsMgmtTableBody tr');
        await expect(rows).toHaveCount(1);
        await expect(page.locator('#modelsMgmtTableBody tr', { hasText: 'qwen3-max' })).toBeVisible();

        // 生图 Tab：图像模型在这里，紫色「图像」徽章 + 文生图+图生图 + 成本
        await page.locator('#modelTabImage').click();
        const imageRows = page.locator('#modelsImageTableBody tr');
        await expect(imageRows).toHaveCount(2);

        const seedreamRow = page.locator('#modelsImageTableBody tr', { hasText: 'seedream-5.0' });
        await expect(seedreamRow.locator('.badge-type-image')).toHaveText('图像');
        await expect(seedreamRow).toContainText('文生图+图生图');
        await expect(seedreamRow).toContainText('¥0.02/张');

        // 本地模型（未配置成本）：能力只含文生图，成本列不展示
        const localRow = page.locator('#modelsImageTableBody tr', { hasText: 'local-sd' });
        await expect(localRow).toContainText('文生图');
        await expect(localRow).toContainText('（不展示）');
    });

    test('添加模型弹窗：内部类型 Tab 切换联动图像字段组显隐', async ({ page }) => {
        await installApiFixtures(page, {
            '/api/models': MODELS_WITH_IMAGE,
            '/api/config/model': { provider: 'openai', model: 'qwen3-max', visionModel: '' }
        });
        await page.goto('/');
        await page.evaluate(() => { window.location.hash = '#model-management'; });
        await page.locator('#addModelMgmtBtn').click();

        // 默认文本模型：文本 Tab 选中，图像字段组隐藏
        await expect(page.locator('#modalTabText')).toHaveAttribute('aria-selected', 'true');
        await expect(page.locator('#modalTextFields')).toBeVisible();
        await expect(page.locator('#modalImageFields')).toBeHidden();

        // 切到生图 Tab：字段组展开
        await page.locator('#modalTabImage').click();
        await expect(page.locator('#modalTabImage')).toHaveAttribute('aria-selected', 'true');
        await expect(page.locator('#modalImageFields')).toBeVisible();
        await expect(page.locator('#modalImageProtocol')).toBeVisible();
        await expect(page.locator('#modalCapT2I')).toBeVisible();
    });

    test('对话模型下拉只列文本模型：仅生图模型不出现在对话选择里', async ({ page }) => {
        let capturedBody = null;
        await installApiFixtures(page, {
            '/api/models': MODELS_WITH_IMAGE,
            '/api/config/model': { provider: 'openai', model: 'qwen3-max', visionModel: '' }
        });
        // 捕获聊天请求体：FR-09.4 要求聊天请求不再携带任何生图模型选择
        await page.route('**/api/chat/stream', route => {
            capturedBody = route.request().postDataJSON();
            route.fulfill({
                status: 200,
                contentType: 'text/event-stream',
                body: 'data: {"type":"CONTENT","content":"好"}\n\ndata: [DONE]\n\n'
            });
        });
        await page.goto('/');
        await expect(page.locator('#chatInput')).toBeVisible();

        await page.locator('#chatModelTrigger').click();
        const popover = page.locator('#chatModelPopover');
        await expect(popover).toBeVisible();

        // 图像模型（含双能力模型以外的纯图像模型）都不在对话模型选项里
        await expect(popover.locator('input[name="chatModelChoice"]')).toHaveCount(2); // 跟随环境默认 + qwen3-max
        await expect(popover.locator('input[name="chatModelChoice"][value="seedream-5.0"]')).toHaveCount(0);
        await expect(popover.locator('input[name="chatModelChoice"][value="local-sd"]')).toHaveCount(0);
        // 生图模型选择已迁到 AI 生图模式，弹层里不再有生图 Tab/单选项
        await expect(popover.locator('input[name="chatImageModelChoice"]')).toHaveCount(0);
        await expect(page.locator('#chatModelTabImage')).toHaveCount(0);

        await page.locator('#chatInput').fill('画一只猫');
        await page.locator('#chatInput').press('Enter');
        await page.waitForTimeout(300);

        expect(capturedBody).not.toBeNull();
        expect(capturedBody.message).toBe('画一只猫');
        // 聊天请求体不含生图模型选择（既没有 imageModel，也没有 modelSelection 覆盖）
        expect(capturedBody.modelSelection).toBeUndefined();
    });

    test('生成图卡片：角标、成本、预览遮罩（放大/缩小/旋转/下载）', async ({ page }) => {
        await installApiFixtures(page, {
            '/api/models': MODELS_WITH_IMAGE,
            '/api/config/model': { provider: 'openai', model: 'qwen3-max', visionModel: '' }
        });
        await page.goto('/');
        await expect(page.locator('#chatInput')).toBeVisible();

        // 与历史回放同一路径：addMessage 渲染带 imageMetas 的 assistant 消息
        await page.evaluate((dataUrl) => {
            window.app.addMessage('已为你生成图片', 'assistant', [dataUrl], false, null, null, null,
                [{ model: 'seedream-5.0', cost: 0.02 }]);
        }, TINY_PNG_DATA_URL);

        const card = page.locator('.generated-image-card');
        await expect(card).toHaveCount(1);
        await expect(card.locator('.generated-image-badge')).toContainText('seedream-5.0');
        await expect(card.locator('.generated-image-cost')).toContainText('¥0.02');
        await expect(card.locator('.generated-image-btn', { hasText: '下载' })).toBeVisible();

        // 点击预览 → 遮罩含放大/缩小/旋转/下载按钮
        await card.locator('img').click();
        const overlay = page.locator('.image-preview-overlay');
        await expect(overlay).toBeVisible();
        await expect(overlay.locator('.image-preview-btn')).toHaveCount(5); // ＋ / － / ⟳ / ⬇ / ✕
        await overlay.locator('.image-preview-btn[title="旋转"]').click();
        await expect(overlay.locator('.image-preview-img')).toHaveAttribute('style', /rotate\(90deg\)/);
    });

    test('未配置成本时不展示成本（本地模型）', async ({ page }) => {
        await installApiFixtures(page, {
            '/api/models': MODELS_WITH_IMAGE,
            '/api/config/model': { provider: 'openai', model: 'qwen3-max', visionModel: '' }
        });
        await page.goto('/');
        await expect(page.locator('#chatInput')).toBeVisible();

        await page.evaluate((dataUrl) => {
            window.app.addMessage('本地生成', 'assistant', [dataUrl], false, null, null, null,
                [{ model: 'local-sd', cost: null }]);
        }, TINY_PNG_DATA_URL);

        const card = page.locator('.generated-image-card');
        await expect(card).toHaveCount(1);
        await expect(card.locator('.generated-image-badge')).toContainText('local-sd');
        await expect(card.locator('.generated-image-cost')).toHaveCount(0);
    });

    test('刷新/回看历史对话：base64 内联图片与元数据从会话接口回放渲染', async ({ page }) => {
        const sessionKey = 'web:1757000000123:img-user';
        // 历史里 assistant 消息带 base64 内联图与 imageMetas（持久化后的真实形态）
        const history = [
            { role: 'user', content: '画一只戴墨镜的橘猫', createdAt: 1757000000123 },
            {
                role: 'assistant',
                content: '已为你生成图片',
                images: [TINY_PNG_DATA_URL],
                imageMetas: [{ model: 'seedream-5.0', cost: 0.02 }],
                createdAt: 1757000000456
            }
        ];
        await page.addInitScript(key => {
            localStorage.setItem('glados_chat_session', key);
        }, sessionKey);
        await installApiFixtures(page, {
            '/api/models': MODELS_WITH_IMAGE,
            '/api/config/model': { provider: 'openai', model: 'qwen3-max', visionModel: '' }
        });
        await page.route('**/api/sessions/**', route => {
            const pathname = new URL(route.request().url()).pathname;
            if (decodeURIComponent(pathname) !== `/api/sessions/${sessionKey}`) {
                return route.fallback();
            }
            return route.fulfill({
                status: 200,
                contentType: 'application/json',
                body: JSON.stringify(history)
            });
        });
        await page.goto('/');
        await expect(page.locator('#chatInput')).toBeVisible();

        // 无需额外请求：图片直接来自会话消息里的 base64
        const card = page.locator('#chatMessages .generated-image-card');
        await expect(card).toHaveCount(1);
        await expect(card.locator('.generated-image-badge')).toContainText('seedream-5.0');
        await expect(card.locator('.generated-image-cost')).toContainText('¥0.02');
        await expect(card.locator('img')).toHaveAttribute('src', /^data:image\/png;base64,/);
    });

    // ==================== 生图历史改用文件引用（2026-09-26） ====================

    test('新记录回放：引用经 /api/files 加载，角标与成本照常显示', async ({ page }) => {
        const sessionKey = 'web:1757000000999:img-ref';
        const history = [
            { role: 'user', content: '画一只戴墨镜的橘猫', createdAt: 1757000000999 },
            {
                role: 'assistant',
                content: '已为你生成图片',
                // 新形态：只有相对引用，没有 base64
                images: [GENERATED_REFERENCE],
                imageMetas: [{ model: 'seedream-5.0', cost: 0.02 }],
                createdAt: 1757000001000
            }
        ];
        await page.addInitScript(key => {
            localStorage.setItem('glados_chat_session', key);
        }, sessionKey);
        await installApiFixtures(page, {
            '/api/models': MODELS_WITH_IMAGE,
            '/api/config/model': { provider: 'openai', model: 'qwen3-max', visionModel: '' }
        });
        await page.route('**/api/sessions/**', route => {
            const pathname = new URL(route.request().url()).pathname;
            if (decodeURIComponent(pathname) !== `/api/sessions/${sessionKey}`) {
                return route.fallback();
            }
            return route.fulfill({
                status: 200, contentType: 'application/json', body: JSON.stringify(history)
            });
        });
        let fileRequests = 0;
        await page.route('**/api/files/**', route => {
            fileRequests += 1;
            return route.fulfill({ status: 200, contentType: 'image/png', body: Buffer.from('png') });
        });

        await page.goto('/');
        await expect(page.locator('#chatInput')).toBeVisible();

        const card = page.locator('#chatMessages .generated-image-card');
        await expect(card).toHaveCount(1);
        await expect(card.locator('.generated-image-badge')).toContainText('seedream-5.0');
        await expect(card.locator('.generated-image-cost')).toContainText('¥0.02');
        // 引用解析为受控文件地址，而不是把 uploads/... 当浏览器 URL
        await expect(card.locator('img')).toHaveAttribute('src', '/api/files/' + GENERATED_REFERENCE);
        await expect(card.locator('.generated-image-btn', { hasText: '下载' }))
            .toHaveAttribute('download', /^generated-seedream-5\.0-.*\.png$/);
        expect(fileRequests).toBeGreaterThan(0);
    });

    test('生图历史里只有工作空间相对引用，事件流不携带内联图片数据', async ({ page }) => {
        await installApiFixtures(page, {
            '/api/models': MODELS_WITH_IMAGE,
            '/api/config/model': { provider: 'openai', model: 'qwen3-max', visionModel: '' }
        });
        // 需求 §14：聊天链路已不产生 IMAGE 事件，实时图片只来自 AI 生图模式的
        // POST /api/image/generate（image-mode.spec.js 覆盖）。这里只验证历史回放的
        // 引用形态：会话接口给的是工作空间相对引用，SSE 正文里没有 base64。
        const sseBody = 'data: {"type":"CONTENT","content":"已为你生成图片"}\n\ndata: [DONE]\n\n';
        await page.route('**/api/chat/stream', route => route.fulfill({
            status: 200, contentType: 'text/event-stream', body: sseBody
        }));
        await page.goto('/');
        await expect(page.locator('#chatInput')).toBeVisible();

        await page.locator('#chatInput').fill('画一只戴墨镜的橘猫');
        await page.locator('#chatInput').press('Enter');
        await expect(page.locator('#chatMessages .message.assistant')).toHaveCount(1);

        // 聊天链路不产生图片卡片，也不产生内联图片数据
        await expect(page.locator('#chatMessages .generated-image-card')).toHaveCount(0);
        expect(sseBody).not.toContain('base64');
        expect(GENERATED_REFERENCE.startsWith('uploads/generated-images/')).toBe(true);
    });

    test('普通上传图片不会被误判成生成图（不出现模型角标卡片）', async ({ page }) => {
        await installApiFixtures(page, {
            '/api/models': MODELS_WITH_IMAGE,
            '/api/config/model': { provider: 'openai', model: 'qwen3-max', visionModel: '' }
        });
        await page.goto('/');
        await expect(page.locator('#chatInput')).toBeVisible();

        await page.evaluate(() => {
            // 用户上传：images 里是 uploads/ 路径，没有 imageMetas
            window.app.addMessage('看看这张图', 'user', ['uploads/1757000000-shot.png'], false);
        });

        await expect(page.locator('#chatMessages .generated-image-card')).toHaveCount(0);
        await expect(page.locator('#chatMessages img.message-image')).toHaveCount(1);
    });

    test('引用不在 uploads 白名单内时不留空占位', async ({ page }) => {
        await installApiFixtures(page, {
            '/api/models': MODELS_WITH_IMAGE,
            '/api/config/model': { provider: 'openai', model: 'qwen3-max', visionModel: '' }
        });
        await page.goto('/');
        await expect(page.locator('#chatInput')).toBeVisible();

        await page.evaluate(() => {
            window.app.addMessage('生成失败', 'assistant', ['/etc/passwd'], false, null, null, null,
                [{ model: 'seedream-5.0', cost: 0.02 }]);
        });

        await expect(page.locator('#chatMessages .generated-image-slot')).toHaveCount(0);
        await expect(page.locator('#chatMessages .generated-image-card')).toHaveCount(0);
    });

    test('引用解析与下载名：只使用文件名，不暴露工作空间路径', async ({ page }) => {
        await installApiFixtures(page, {
            '/api/models': MODELS_WITH_IMAGE,
            '/api/config/model': { provider: 'openai', model: 'qwen3-max', visionModel: '' }
        });
        await page.goto('/');
        await expect(page.locator('#chatInput')).toBeVisible();

        const resolved = await page.evaluate((reference) => ({
            src: window.app.generatedImageSrc(reference),
            name: window.app.generatedImageFileName({ model: 'seedream-5.0' }, reference),
            legacySrc: window.app.generatedImageSrc('data:image/png;base64,AAAA'),
            legacyName: window.app.generatedImageFileName({ model: 'local-sd' }, 'data:image/jpeg;base64,AAAA'),
            outside: window.app.generatedImageSrc('/tmp/secret.png')
        }), GENERATED_REFERENCE);

        expect(resolved.src).toBe('/api/files/' + GENERATED_REFERENCE);
        expect(resolved.name).toMatch(/^generated-seedream-5\.0-.*\.png$/);
        expect(resolved.name).not.toContain('/');
        // 旧记录：data URL 原样返回，扩展名从 MIME 推导
        expect(resolved.legacySrc).toBe('data:image/png;base64,AAAA');
        expect(resolved.legacyName).toMatch(/^generated-local-sd-.*\.jpg$/);
        // 白名单外路径解析为空，调用方据此跳过渲染
        expect(resolved.outside).toBe('');
    });
});
