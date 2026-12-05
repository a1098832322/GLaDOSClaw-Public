const { test, expect } = require('@playwright/test');
const { installApiFixtures } = require('./support/console-api-fixtures');

/**
 * 聊天/生图底部菜单互斥（需求 2026-09-29 §8.4 / 验收 §13.3.1 / P0-4.1）。
 *
 * 覆盖：
 * - 两组工具共用同一槽位：任意时刻只有一组可见，不存在上下两套菜单；
 * - 聊天模式无任何生图控件，生图模式无角色/模型/思考/审批/审计；
 * - 切换前后输入框、模式开关与发送按钮的垂直锚点稳定，工具行不新增；
 * - 图标 → 单一弹层：同一时间最多一个；外部点击 / Escape / 再次点击图标均关闭；
 * - 生图模式刷新后恢复模式与参数，仍不恢复聊天工具栏；切回聊天后弹层与生图控件不残留；
 * - 负面提示词只在会真正发送的协议下可用（不显示"可选但静默丢弃"）；
 * - 桌面 / 移动端 × 亮色 / 暗色 / 极简：互斥、弹层不遮挡输入框、无障碍名称可读。
 */

const SESSION_KEY = 'web:1757000000003:toolbar-user';

const MODELS = [
    { name: 'qwen3-max', provider: 'aliyun', model: 'qwen3-max', authorized: true, type: 'text', imageCapabilities: [] },
    {
        name: 'seedream-5.0', provider: 'volcengine', model: 'doubao-seedream-5-0', authorized: true,
        type: 'image', imageCapabilities: ['t2i', 'i2i'], imageProtocol: 'volc_seedream'
    },
    {
        name: 'wanx-t2i', provider: 'aliyun', model: 'wanx-v1', authorized: true,
        type: 'image', imageCapabilities: ['t2i'], imageProtocol: 'dashscope'
    }
];

const PROVIDERS = [
    { name: 'aliyun', displayName: 'Aliyun', authorized: true, apiBase: 'https://dashscope.aliyuncs.com/api/v1' },
    { name: 'volcengine', displayName: 'Volcengine', authorized: true, apiBase: 'https://ark.cn-beijing.volces.com/api/v3' }
];

const CHAT_CONTROLS = ['#chatRoleTrigger', '#chatModelTrigger', '#chatReasoningTrigger',
    '#chatSecurityTrigger', '#chatAuditTrigger'];
const IMAGE_CONTROLS = ['#chatImageOpCreative', '#chatImageOpEdit', '#chatImageRefBtn',
    '#chatImageSizeTrigger', '#chatImageModelTrigger', '#chatImageCountTrigger', '#chatImageMoreTrigger'];
const IMAGE_FIELDS = ['#chatImageModelOptions', '#chatImageSizeOptions', '#chatImageCountOptions',
    '#chatImageMaskToggle', '#chatImageNegativeInput'];
const IMAGE_POPOVERS = ['#chatImageSizePopover', '#chatImageModelPopover',
    '#chatImageCountPopover', '#chatImageMorePopover'];

const APPEARANCES = [
    { key: 'light', value: { version: 2, colorScheme: 'light', minimalAppearance: false } },
    { key: 'dark', value: { version: 2, colorScheme: 'dark', minimalAppearance: false } },
    { key: 'minimal', value: { version: 2, colorScheme: 'light', minimalAppearance: true } }
];

const VIEWPORTS = [
    { key: 'desktop', width: 1280, height: 860 },
    { key: 'mobile', width: 390, height: 844 }
];

async function boot(page, { appearance = APPEARANCES[0].value, mode = null } = {}) {
    await page.addInitScript(({ key, appearanceValue, initialMode }) => {
        localStorage.setItem('glados_chat_session', key);
        localStorage.setItem('glados_appearance', JSON.stringify(appearanceValue));
        localStorage.removeItem('glados_theme');
        // 只在首次注入时设置初始模式；后续刷新沿用页面自己写回的值
        if (initialMode && !sessionStorage.getItem('toolbar-spec-booted')) {
            localStorage.setItem('glados_chat_mode', initialMode);
        } else if (!initialMode && !sessionStorage.getItem('toolbar-spec-booted')) {
            localStorage.removeItem('glados_chat_mode');
        }
        sessionStorage.setItem('toolbar-spec-booted', '1');
    }, { key: SESSION_KEY, appearanceValue: appearance, initialMode: mode });
    await installApiFixtures(page, {
        '/api/providers': PROVIDERS,
        '/api/models': MODELS,
        '/api/config/model': { provider: 'aliyun', model: 'qwen3-max', visionModel: '' }
    });
    await page.route('**/api/sessions/**', route => {
        const pathname = decodeURIComponent(new URL(route.request().url()).pathname);
        if (pathname !== `/api/sessions/${SESSION_KEY}`) return route.fallback();
        return route.fulfill({ status: 200, contentType: 'application/json', body: '[]' });
    });
    await page.route('**/api/image/tasks?*', route => route.fulfill({
        status: 200, contentType: 'application/json', body: JSON.stringify({ success: true, tasks: [] })
    }));
    await page.goto('/');
    await expect(page.locator('#chatInput')).toBeVisible();
    await expect(page.locator('#chatImageModelOptions input[name="chatImageModelChoice"]')).not.toHaveCount(0);
}

async function expectChatToolbar(page) {
    await expect(page.locator('#chatToolsChat')).toBeVisible();
    await expect(page.locator('#chatToolsImage')).toBeHidden();
    for (const selector of IMAGE_CONTROLS.concat(IMAGE_FIELDS)) {
        await expect(page.locator(selector), `聊天模式不得出现生图控件 ${selector}`).toBeHidden();
    }
}

async function expectImageToolbar(page) {
    await expect(page.locator('#chatToolsImage')).toBeVisible();
    await expect(page.locator('#chatToolsChat')).toBeHidden();
    for (const selector of CHAT_CONTROLS) {
        await expect(page.locator(selector), `生图模式不得出现聊天控件 ${selector}`).toBeHidden();
    }
    for (const selector of IMAGE_CONTROLS) {
        await expect(page.locator(selector)).toBeVisible();
    }
    // §8.4.3：模型/画幅/数量/高级项不常驻展开
    for (const selector of IMAGE_FIELDS) {
        await expect(page.locator(selector), `${selector} 不得常驻展开`).toBeHidden();
    }
}

async function openPopoverCount(page) {
    return page.evaluate(selectors => selectors
        .map(selector => document.querySelector(selector))
        .filter(el => el && !el.hidden).length, IMAGE_POPOVERS);
}

/** 等输入面板位置连续两次采样不变（首屏异步内容全部落位）。 */
async function waitForStableLayout(page) {
    let previous = null;
    await expect.poll(async () => {
        const top = await page.locator('#chatComposer').evaluate(el => Math.round(el.getBoundingClientRect().top));
        const stable = previous !== null && previous === top;
        previous = top;
        return stable;
    }, { intervals: [150, 150, 250, 400], timeout: 5000 }).toBe(true);
}

/** 读当前可见工具条带的滚动位置与溢出量。 */
async function stripState(page) {
    return page.evaluate(() => {
        const strip = document.querySelector('#chatToolsSlot > .chat-composer-tools:not([hidden])');
        if (!strip) return null;
        return {
            prev: !document.getElementById('chatToolsPrevBtn').hidden,
            next: !document.getElementById('chatToolsNextBtn').hidden,
            scrollLeft: Math.round(strip.scrollLeft),
            max: Math.round(strip.scrollWidth - strip.clientWidth)
        };
    });
}

/** 等条带滚停：亮色主题下是平滑滚动，点完按钮要等它落位再断言。 */
async function waitForStripSettle(page) {
    let previous = null;
    await expect.poll(async () => {
        const { scrollLeft } = await stripState(page);
        const stable = previous !== null && previous === scrollLeft;
        previous = scrollLeft;
        return stable;
    }, { intervals: [150, 150, 250, 400], timeout: 5000 }).toBe(true);
}

/** 记录互斥切换时需要保持稳定的几何锚点。 */
async function anchors(page) {
    return page.evaluate(() => {
        const box = selector => {
            const rect = document.querySelector(selector).getBoundingClientRect();
            return { top: Math.round(rect.top), bottom: Math.round(rect.bottom), height: Math.round(rect.height) };
        };
        const toolbar = document.querySelector('#chatComposerToolbar');
        const visibleGroups = Array.from(toolbar.querySelectorAll('.chat-composer-tools'))
            .filter(el => !el.hidden && getComputedStyle(el).display !== 'none').length;
        return {
            input: box('#chatInput'),
            modeSwitch: box('#chatModeSwitch'),
            send: box('#sendBtn'),
            toolbar: box('#chatComposerToolbar'),
            visibleGroups
        };
    });
}

test.describe('聊天/生图底部菜单互斥（需求 §8.4 / §13.3.1）', () => {

    test('1. 同一槽位互斥：两组工具不同时存在，控件互不混入', async ({ page }) => {
        await boot(page);
        await expectChatToolbar(page);
        expect((await anchors(page)).visibleGroups, '聊天模式只有一组工具').toBe(1);

        await page.locator('#chatModeImageBtn').click();
        await expectImageToolbar(page);
        expect((await anchors(page)).visibleGroups, '生图模式只有一组工具').toBe(1);
        // 两组工具是同一个工具栏槽位的子节点（不是两行菜单），
        // 且该槽位本身长在工具栏里——翻页按钮与条带共处这个槽位。
        const sameSlot = await page.evaluate(() => {
            const chat = document.getElementById('chatToolsChat');
            const image = document.getElementById('chatToolsImage');
            const slot = document.getElementById('chatToolsSlot');
            return chat.parentElement === image.parentElement
                && chat.parentElement === slot
                && slot.parentElement.id === 'chatComposerToolbar';
        });
        expect(sameSlot).toBe(true);
        await expect(page.locator('#chatComposerToolbar')).toHaveAttribute('data-mode', 'image');

        await page.locator('#chatModeChatBtn').click();
        await expectChatToolbar(page);
        await expect(page.locator('#chatComposerToolbar')).toHaveAttribute('data-mode', 'chat');
    });

    test('2. 切换模式时输入框、模式开关与发送按钮锚点稳定，工具行不增高', async ({ page }) => {
        await boot(page);
        // 基线必须取在首屏布局稳定之后：输入区上方的状态条会在启动后晚到，
        // 不等稳定就量，会把启动期的位移误算成模式切换造成的跳动。
        await waitForStableLayout(page);
        const before = await anchors(page);
        await page.locator('#chatModeImageBtn').click();
        await expectImageToolbar(page);
        const inImage = await anchors(page);
        await page.locator('#chatModeChatBtn').click();
        await expectChatToolbar(page);
        const back = await anchors(page);

        for (const [label, a, b] of [['生图', before, inImage], ['切回聊天', before, back]]) {
            expect(Math.abs(a.input.top - b.input.top), `${label}：输入框顶部不跳动`).toBeLessThanOrEqual(2);
            expect(Math.abs(a.modeSwitch.top - b.modeSwitch.top), `${label}：模式开关不跳动`).toBeLessThanOrEqual(2);
            expect(Math.abs(a.send.top - b.send.top), `${label}：发送按钮锚点不跳动`).toBeLessThanOrEqual(2);
            expect(Math.abs(a.toolbar.height - b.toolbar.height), `${label}：工具行高度不变`).toBeLessThanOrEqual(2);
        }
        expect(inImage.input.height, '输入框不得被压缩到不可用高度').toBeGreaterThanOrEqual(20);
    });

    test('3. 图标 → 单一弹层：最多一个；外部点击 / Escape / 再次点击图标均关闭', async ({ page }) => {
        await boot(page);
        await page.locator('#chatModeImageBtn').click();

        await page.locator('#chatImageSizeTrigger').click();
        await expect(page.locator('#chatImageSizePopover')).toBeVisible();
        await expect(page.locator('#chatImageSizeTrigger')).toHaveAttribute('aria-expanded', 'true');
        expect(await openPopoverCount(page)).toBe(1);

        // 打开新弹层自动关闭旧弹层
        await page.locator('#chatImageModelTrigger').click();
        await expect(page.locator('#chatImageModelPopover')).toBeVisible();
        await expect(page.locator('#chatImageSizePopover')).toBeHidden();
        await expect(page.locator('#chatImageSizeTrigger')).toHaveAttribute('aria-expanded', 'false');
        expect(await openPopoverCount(page)).toBe(1);

        // 再次点击当前图标关闭
        await page.locator('#chatImageModelTrigger').click();
        expect(await openPopoverCount(page)).toBe(0);

        // Escape 关闭，焦点回到图标
        await page.locator('#chatImageCountTrigger').click();
        await expect(page.locator('#chatImageCountPopover')).toBeVisible();
        await page.keyboard.press('Escape');
        await expect(page.locator('#chatImageCountPopover')).toBeHidden();
        await expect(page.locator('#chatImageCountTrigger')).toBeFocused();

        // 外部点击关闭
        await page.locator('#chatImageMoreTrigger').click();
        await expect(page.locator('#chatImageMorePopover')).toBeVisible();
        await page.locator('#chatMessages').click({ position: { x: 20, y: 20 } });
        expect(await openPopoverCount(page)).toBe(0);

        // 弹层内部点击不关闭
        await page.locator('#chatImageMoreTrigger').click();
        await page.locator('#chatImageMorePopover .reasoning-popover-title').click();
        await expect(page.locator('#chatImageMorePopover')).toBeVisible();
    });

    test('4. 选择结果留在图标短摘要中，不增加常驻高度', async ({ page }) => {
        await boot(page);
        await page.locator('#chatModeImageBtn').click();
        const heightBefore = (await anchors(page)).toolbar.height;

        await page.locator('#chatImageSizeTrigger').click();
        await page.locator('#chatImageSizeOptions input[type="radio"][value="1024x1024"]').check();
        await page.keyboard.press('Escape');
        await page.locator('#chatImageCountTrigger').click();
        await page.locator('#chatImageCountOptions input[type="radio"][value="3"]').check();
        await page.keyboard.press('Escape');
        await page.locator('#chatImageModelTrigger').click();
        await page.locator('#chatImageModelOptions input[type="radio"][value="seedream-5.0"]').check();
        await page.keyboard.press('Escape');

        await expect(page.locator('#chatImageSizeSummary')).toHaveText('1:1');
        await expect(page.locator('#chatImageCountSummary')).toHaveText('3 张');
        await expect(page.locator('#chatImageModelSummary')).toHaveText('seedream-5.0');
        // 无障碍名称 = 功能 + 当前值（不只是符号）
        await expect(page.locator('#chatImageSizeTrigger')).toHaveAttribute('aria-label', '画幅：1:1');
        await expect(page.locator('#chatImageCountTrigger')).toHaveAttribute('aria-label', '生成数量：3 张');
        await expect(page.locator('#chatImageModelTrigger')).toHaveAttribute('aria-label', '图像模型：seedream-5.0');
        expect(Math.abs((await anchors(page)).toolbar.height - heightBefore), '摘要不增加常驻高度')
            .toBeLessThanOrEqual(2);
    });

    test('5. 弹层内容按操作类型过滤；负面提示词只在会发送的协议下可用', async ({ page }) => {
        await boot(page);
        await page.locator('#chatModeImageBtn').click();

        // 创意生图：t2i 模型都在
        await page.locator('#chatImageModelTrigger').click();
        let options = await page.locator('#chatImageModelOptions input[name="chatImageModelChoice"]').evaluateAll(n => n.map(o => o.value));
        expect(options).toEqual(['', 'seedream-5.0', 'wanx-t2i']);
        await page.keyboard.press('Escape');

        // 负面提示词：自动选型/不支持的协议禁用并说明；dashscope 可用
        await page.locator('#chatImageMoreTrigger').click();
        await expect(page.locator('#chatImageNegativeInput')).toBeDisabled();
        await expect(page.locator('#chatImageNegativeNote')).toContainText('点名');
        await page.keyboard.press('Escape');
        await page.locator('#chatImageModelTrigger').click();
        await page.locator('#chatImageModelOptions input[type="radio"][value="seedream-5.0"]').check();
        await page.keyboard.press('Escape');
        await page.locator('#chatImageMoreTrigger').click();
        await expect(page.locator('#chatImageNegativeInput')).toBeDisabled();
        await expect(page.locator('#chatImageNegativeNote')).toContainText('不支持负面提示词');
        await page.keyboard.press('Escape');
        await page.locator('#chatImageModelTrigger').click();
        await page.locator('#chatImageModelOptions input[type="radio"][value="wanx-t2i"]').check();
        await page.keyboard.press('Escape');
        await page.locator('#chatImageMoreTrigger').click();
        await expect(page.locator('#chatImageNegativeInput')).toBeEnabled();
        await page.locator('#chatImageNegativeInput').fill('水印');
        await page.keyboard.press('Escape');
        await expect(page.locator('#chatImageMoreSummary')).toHaveText('负面词');

        // 切到智能修图：只支持 t2i 的模型被过滤，点名自动回退为自动选型
        await page.locator('#chatImageOpEdit').click();
        await page.locator('#chatImageModelTrigger').click();
        options = await page.locator('#chatImageModelOptions input[name="chatImageModelChoice"]').evaluateAll(n => n.map(o => o.value));
        expect(options).toEqual(['', 'seedream-5.0']);
        await expect(page.locator('#chatImageModelSummary')).toHaveText('自动选型');
        await page.keyboard.press('Escape');
        // 负面提示词随之失效，摘要不再宣称已启用
        await expect(page.locator('#chatImageMoreSummary')).toHaveText('更多');
    });

    test('6. 负面提示词进入请求体；发送按钮名称随操作变化', async ({ page }) => {
        let taskBody = null;
        await boot(page);
        await page.route('**/api/image/tasks', route => {
            if (route.request().method() !== 'POST') return route.fallback();
            taskBody = route.request().postDataJSON();
            return route.fulfill({ status: 400, contentType: 'application/json',
                body: JSON.stringify({ error: '测试终止' }) });
        });
        await page.locator('#chatModeImageBtn').click();
        await page.locator('#chatInput').fill('一只猫');
        await expect(page.locator('#sendBtn')).toHaveAttribute('aria-label', '生成图片');

        await page.locator('#chatImageModelTrigger').click();
        await page.locator('#chatImageModelOptions input[type="radio"][value="wanx-t2i"]').check();
        await page.keyboard.press('Escape');
        await page.locator('#chatImageMoreTrigger').click();
        await page.locator('#chatImageNegativeInput').fill('  水印  ');
        await page.keyboard.press('Escape');
        await page.locator('#sendBtn').click();
        await expect.poll(() => taskBody).not.toBeNull();
        expect(taskBody.negativePrompt).toBe('水印');
        expect(taskBody.model).toBe('wanx-t2i');
    });

    test('7. 切回聊天：生图弹层自动关闭、生图控件不残留；聊天弹层也不跨模式残留', async ({ page }) => {
        await boot(page);
        // 聊天弹层开着时切到生图 → 聊天弹层必须关闭
        await page.locator('#chatModelTrigger').click();
        await expect(page.locator('#chatModelPopover')).toBeVisible();
        await page.locator('#chatModeImageBtn').click();
        await expect(page.locator('#chatModelPopover')).toBeHidden();

        // 生图弹层开着时切回聊天 → 生图弹层关闭
        await page.locator('#chatImageSizeTrigger').click();
        await expect(page.locator('#chatImageSizePopover')).toBeVisible();
        await page.locator('#chatModeChatBtn').click();
        expect(await openPopoverCount(page)).toBe(0);
        await expectChatToolbar(page);

        // 聊天弹层与生图弹层之间同样互斥：打开聊天弹层时生图弹层不得同时开着
        await page.locator('#chatModeImageBtn').click();
        await page.locator('#chatImageCountTrigger').click();
        await expect(page.locator('#chatImageCountPopover')).toBeVisible();
        await page.locator('#chatModeChatBtn').click();
        await page.locator('#chatModelTrigger').click();
        await expect(page.locator('#chatModelPopover')).toBeVisible();
        expect(await openPopoverCount(page)).toBe(0);
    });

    test('8. 生图模式刷新：恢复模式与参数，仍不恢复聊天工具栏', async ({ page }) => {
        await boot(page, { mode: 'image' });
        await expectImageToolbar(page);
        await page.locator('#chatImageCountTrigger').click();
        await page.locator('#chatImageCountOptions input[type="radio"][value="2"]').check();
        await page.keyboard.press('Escape');

        await page.reload();
        await expect(page.locator('#chatInput')).toBeVisible();
        await expectImageToolbar(page);
        await expect(page.locator('#chatModeImageBtn')).toHaveAttribute('aria-pressed', 'true');
        await expect(page.locator('#chatImageCountSummary')).toHaveText('2 张');
        expect(await openPopoverCount(page), '刷新后不得自动打开弹层').toBe(0);
    });

    test('9. 智能修图未选参考图：参考图按钮警示态 + 读屏提示，不新增提示行', async ({ page }) => {
        await boot(page);
        await page.locator('#chatModeImageBtn').click();
        const heightBefore = (await anchors(page)).toolbar.height;
        // 修图点击会引导打开文件选择；这里拦截选择器，只验证引导与状态
        const chooser = page.waitForEvent('filechooser', { timeout: 3000 }).catch(() => null);
        await page.locator('#chatImageOpEdit').click();
        expect(await chooser, '未选参考图时点击智能修图应引导上传').not.toBeNull();
        await expect(page.locator('#chatImageRefBtn')).toHaveClass(/is-warning/);
        await expect(page.locator('#chatImageRefBtn')).toHaveAttribute('aria-label', /需要至少一张参考图/);
        await expect(page.locator('#chatImageModeNote')).toContainText('至少一张参考图片');
        await expect(page.locator('#sendBtn')).toHaveAttribute('aria-label', /提交修图|加入待发送队列|发送消息/);
        expect(Math.abs((await anchors(page)).toolbar.height - heightBefore)).toBeLessThanOrEqual(2);
    });

    for (const appearance of APPEARANCES) {
        for (const viewport of VIEWPORTS) {
            test(`10. ${appearance.key} / ${viewport.key}：互斥、弹层不遮挡输入框、无横向溢出、名称可读`, async ({ page }) => {
                await page.setViewportSize({ width: viewport.width, height: viewport.height });
                await boot(page, { appearance: appearance.value });
                await expectChatToolbar(page);
                await page.locator('#chatModeImageBtn').click();
                await expectImageToolbar(page);

                for (const trigger of ['#chatImageSizeTrigger', '#chatImageModelTrigger',
                    '#chatImageCountTrigger', '#chatImageMoreTrigger', '#chatImageRefBtn']) {
                    const label = await page.locator(trigger).getAttribute('aria-label');
                    expect(label && label.trim().length, `${trigger} 必须有可读无障碍名称`).toBeGreaterThan(1);
                    const box = await page.locator(trigger).boundingBox();
                    expect(box.height, `${trigger} 触控热区高度`).toBeGreaterThanOrEqual(40);
                }

                await page.locator('#chatImageMoreTrigger').click();
                const popover = page.locator('#chatImageMorePopover');
                await expect(popover).toBeVisible();
                const popoverBox = await popover.boundingBox();
                const inputBox = await page.locator('#chatInput').boundingBox();
                expect(popoverBox.y + popoverBox.height, '弹层向上展开，不遮挡输入框')
                    .toBeLessThanOrEqual(inputBox.y + inputBox.height + 1);
                expect(popoverBox.x, '弹层不超出视口左缘').toBeGreaterThanOrEqual(0);
                expect(popoverBox.x + popoverBox.width, '弹层不超出视口右缘')
                    .toBeLessThanOrEqual(viewport.width + 1);
                // 弹层是实底前景（不透明），文字可读
                const surface = await popover.evaluate(el => getComputedStyle(el).backgroundColor);
                expect(surface).not.toBe('rgba(0, 0, 0, 0)');

                const overflow = await page.evaluate(
                    () => document.documentElement.scrollWidth - document.documentElement.clientWidth);
                expect(overflow, '不得撑出横向滚动').toBeLessThanOrEqual(1);
                await page.keyboard.press('Escape');
                await page.locator('#chatModeChatBtn').click();
                await expectChatToolbar(page);
            });
        }
    }

    test('11. 工具行超宽：溢出侧出现翻页按钮，整屏平移，到头即隐，页面不被撑破', async ({ page }) => {
        // 聊天工具组内容宽 869px，1280px 视口下条带只有约 390px——必然溢出。
        await page.setViewportSize({ width: 1280, height: 860 });
        await boot(page);

        await expect.poll(async () => (await stripState(page)).next, { message: '溢出侧出现右翻页' }).toBe(true);
        expect((await stripState(page)).prev, '未左移时不该出现左翻页').toBe(false);

        // 一路翻到末端：右按钮消失，且正好停在末尾（不留一截尾巴）
        for (let i = 0; i < 5 && (await stripState(page)).next; i += 1) {
            await page.locator('#chatToolsNextBtn').click();
            await waitForStripSettle(page);
        }
        const atEnd = await stripState(page);
        expect(atEnd.next, '到末端后右翻页消失').toBe(false);
        expect(atEnd.prev, '末端应能翻回去').toBe(true);
        expect(atEnd.scrollLeft, '停在末端').toBe(atEnd.max);

        // 一路翻回开头：左按钮消失，位置归零
        for (let i = 0; i < 5 && (await stripState(page)).prev; i += 1) {
            await page.locator('#chatToolsPrevBtn').click();
            await waitForStripSettle(page);
        }
        const atStart = await stripState(page);
        expect(atStart.prev, '回到开头后左翻页消失').toBe(false);
        expect(atStart.scrollLeft, '回到开头').toBe(0);

        // 翻页全程不得把页面撑出横向滚动
        expect(await page.evaluate(
            () => document.documentElement.scrollWidth - document.documentElement.clientWidth),
        '翻页不得撑出横向滚动').toBeLessThanOrEqual(1);

        // 宽屏下聊天工具组仍然溢出：输入面板有宽度上限，视口再宽也不会把这一行拉长。
        // 此时只有溢出侧（右）保留按钮，左翻页不该空占位。
        await page.setViewportSize({ width: 1728, height: 1000 });
        await expect.poll(async () => (await stripState(page)).max, { message: '宽屏聊天工具组仍溢出' })
            .toBeGreaterThan(1);
        expect(await stripState(page), '回到开头后只剩右翻页').toMatchObject({ prev: false, next: true });

        // 放得下的一组（生图工具 559px）必须完全不长出翻页按钮：它们的存废由溢出量决定，
        // 不是只要进了这个槽位就常驻。
        await page.locator('#chatModeImageBtn').click();
        await expectImageToolbar(page);
        await expect.poll(async () => (await stripState(page)).max, { message: '宽屏生图工具组放得下' }).toBe(0);
        expect(await stripState(page), '放得下就不该出现翻页按钮').toMatchObject({ prev: false, next: false });
    });

    test('12. 聊天菜单锚定触发按钮（MCH-05）：横向跟随按钮，靠右时翻转限位不越界', async ({ page }) => {
        await boot(page);
        await expectChatToolbar(page);
        await waitForStableLayout(page);

        // 思考档位在纯文本默认模型下禁用，其余四个菜单逐一验证同一套锚定规则
        const CASES = [
            ['chatRoleTrigger', 'chatRolePopover'],
            ['chatModelTrigger', 'chatModelPopover'],
            ['chatSecurityTrigger', 'chatSecurityPopover'],
            ['chatAuditTrigger', 'chatAuditPopover']
        ];
        for (const [triggerId, popoverId] of CASES) {
            await page.locator('#' + triggerId).click();
            const popover = page.locator('#' + popoverId);
            await expect(popover).toBeVisible();
            const state = await page.evaluate(([triggerSel, popoverSel]) => {
                const trigger = document.getElementById(triggerSel);
                const pop = document.getElementById(popoverSel);
                const composer = trigger.closest('.chat-composer');
                const composerRect = composer.getBoundingClientRect();
                const popRect = pop.getBoundingClientRect();
                return {
                    inlineLeft: pop.style.left || '',
                    flipped: pop.classList.contains('is-flipped'),
                    triggerLeft: trigger.getBoundingClientRect().left - composerRect.left,
                    popLeft: popRect.left - composerRect.left,
                    overflowRight: popRect.right - composerRect.right,
                    composerWidth: composerRect.width
                };
            }, [triggerId, popoverId]);

            const expectedLeft = Math.max(14, state.triggerLeft);
            const expectedFlipped = expectedLeft + await popover.evaluate(el => el.offsetWidth)
                > state.composerWidth - 14;
            expect(state.flipped, `${triggerId} 翻转判定应与统一锚定规则一致`).toBe(expectedFlipped);
            expect(state.overflowRight, `${triggerId} 菜单不得越出输入面板右缘`).toBeLessThanOrEqual(0.5);
            if (state.flipped) {
                expect(state.inlineLeft, `${triggerId} 翻转时内联 left 必须清空，交给 CSS right 接管`).toBe('');
                expect(state.popLeft, `${triggerId} 翻转后仍应留在面板内`).toBeGreaterThanOrEqual(0);
            } else {
                expect(Math.abs(state.popLeft - expectedLeft),
                    `${triggerId} 菜单左缘应跟随触发按钮`).toBeLessThanOrEqual(1);
            }
            await page.keyboard.press('Escape');
            await expect(popover).toBeHidden();
        }
    });

    test('13. 聊天菜单互斥含角色入口（TBR-01/02）：先开角色再开其他菜单，角色自动收起', async ({ page }) => {
        await boot(page);
        await expectChatToolbar(page);
        await waitForStableLayout(page);

        // 正向：开角色 → 逐个打开其他四个菜单，角色必须收起，且始终最多一个展开
        const OTHERS = [
            ['chatModelTrigger', 'chatModelPopover'],
            ['chatReasoningTrigger', 'chatReasoningPopover'],
            ['chatSecurityTrigger', 'chatSecurityPopover'],
            ['chatAuditTrigger', 'chatAuditPopover']
        ];
        await page.locator('#chatRoleTrigger').click();
        await expect(page.locator('#chatRolePopover')).toBeVisible();
        for (const [triggerId, popoverId] of OTHERS) {
            // 思考档位在纯文本默认模型下禁用（见用例 12），跳过不可点的入口
            if (await page.locator('#' + triggerId).isDisabled()) continue;
            await page.locator('#' + triggerId).click();
            await expect(page.locator('#' + popoverId), `${triggerId} 应展开`).toBeVisible();
            await expect(page.locator('#chatRolePopover'), `打开 ${triggerId} 后角色菜单必须收起`)
                .toBeHidden();
            const openCount = await page.evaluate(() => [
                'chatRolePopover', 'chatModelPopover', 'chatReasoningPopover',
                'chatSecurityPopover', 'chatAuditPopover'
            ].filter(id => { const el = document.getElementById(id); return el && !el.hidden; }).length);
            expect(openCount, '同一时间最多一个聊天弹层展开').toBeLessThanOrEqual(1);
            await page.keyboard.press('Escape');
            await expect(page.locator('#' + popoverId)).toBeHidden();
        }

        // 反向：先开其他菜单再开角色，前一个菜单收起
        await page.locator('#chatModelTrigger').click();
        await expect(page.locator('#chatModelPopover')).toBeVisible();
        await page.locator('#chatRoleTrigger').click();
        await expect(page.locator('#chatRolePopover')).toBeVisible();
        await expect(page.locator('#chatModelPopover'), '打开角色后模型菜单必须收起').toBeHidden();
        await page.keyboard.press('Escape');
        await expect(page.locator('#chatRolePopover')).toBeHidden();
    });

    test('14. 长模型名时模型按钮到下一按钮间距恒为 8px（TBR-03/04）', async ({ page }) => {
        await boot(page);
        await expectChatToolbar(page);
        await waitForStableLayout(page);

        // 注入长模型名（登记名远超 210px 帽值），模拟文档复现场景
        await page.evaluate(() => {
            const text = document.getElementById('chatModelTriggerText');
            text.textContent = '模型：official-deepseek-v4-pro-copy';
        });

        const gaps = await page.evaluate(() => {
            const tools = document.querySelector('#chatToolsSlot > .chat-composer-tools:not([hidden])');
            const modelWrap = document.querySelector('#chatModelTrigger').closest('.model-trigger-wrap');
            const wrapRect = modelWrap.getBoundingClientRect();
            const triggerRect = document.getElementById('chatModelTrigger').getBoundingClientRect();
            // 下一按钮：工具行内位于模型 wrap 之后的下一个直接子元素
            const items = Array.from(tools.children);
            const index = items.indexOf(modelWrap);
            let nextRect = null;
            for (let i = index + 1; i < items.length; i += 1) {
                const rect = items[i].getBoundingClientRect();
                if (rect.width > 0) { nextRect = rect; break; }
            }
            const styles = getComputedStyle(tools);
            return {
                toolGap: parseFloat(styles.columnGap || styles.gap) || 0,
                wrapWidth: wrapRect.width,
                triggerWidth: triggerRect.width,
                gapToNext: nextRect ? nextRect.left - wrapRect.right : null
            };
        });

        // wrap 占位必须与按钮实际宽度一致，不得按未截断内容宽度多占
        expect(Math.abs(gaps.wrapWidth - gaps.triggerWidth),
            '外层 wrap 占位宽度应与按钮实际宽度一致').toBeLessThanOrEqual(1);
        expect(gaps.gapToNext, '模型按钮到下一按钮的间距应等于工具行 gap')
            .toBeCloseTo(gaps.toolGap, 0);

        // 短名不回归：恢复短文本后间距仍为 gap
        await page.evaluate(() => {
            document.getElementById('chatModelTriggerText').textContent = '模型：GPT';
        });
        const shortGap = await page.evaluate(() => {
            const tools = document.querySelector('#chatToolsSlot > .chat-composer-tools:not([hidden])');
            const modelWrap = document.querySelector('#chatModelTrigger').closest('.model-trigger-wrap');
            const items = Array.from(tools.children);
            const index = items.indexOf(modelWrap);
            for (let i = index + 1; i < items.length; i += 1) {
                const rect = items[i].getBoundingClientRect();
                if (rect.width > 0) {
                    return rect.left - modelWrap.getBoundingClientRect().right;
                }
            }
            return null;
        });
        expect(shortGap, '短模型名场景间距不回归').toBeCloseTo(gaps.toolGap, 0);
    });
});
