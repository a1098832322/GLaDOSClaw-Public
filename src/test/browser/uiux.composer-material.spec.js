const { test, expect } = require('@playwright/test');
const { installApiFixtures } = require('./support/console-api-fixtures');

/**
 * UI-06 §H：一体输入面板的材质断言。
 *
 * 需求原文是"只有外壳有轮廓和材质"：textarea 与工具栏必须透明、无 border、
 * 无 box-shadow、无 inset 阴影、无独立底色；附件与思考入口默认无底无框但保留
 * 44px 热区；Enter 提示不再常驻。
 *
 * 这些断言只证明"没有内部分界线"这一可计算的部分。外壳的毛玻璃质感、亮色的
 * 高光层次、暗色是否还有紫色光晕属于审美判断，由人工看图定论——本文件不作
 * 审美结论。
 */

const REASONING_MODEL = {
    name: 'reasoning-model', provider: 'openai', model: 'reasoning-model', authorized: true,
    supportsThinking: true, thinkingProtocol: 'reasoning_effort',
    thinkingLevels: ['low', 'medium', 'high'], thinkingDefaultLevel: 'medium',
    thinkingCanDisable: true, thinkingDisableValue: 'none'
};

const CONFIG = {
    provider: 'openai', model: 'reasoning-model', thinkingEnabled: false, thinkingLevel: 'medium'
};

const APPEARANCES = [
    { key: 'light', appearance: { version: 2, colorScheme: 'light', minimalAppearance: false } },
    { key: 'dark', appearance: { version: 2, colorScheme: 'dark', minimalAppearance: false } },
    { key: 'minimal', appearance: { version: 2, colorScheme: 'light', minimalAppearance: true } }
];

const SIZES = [
    { key: '1440', width: 1440, height: 900 },
    { key: '1024', width: 1024, height: 800 },
    { key: '768', width: 768, height: 800 },
    { key: '375', width: 375, height: 720 }
];

const TRANSPARENT = 'rgba(0, 0, 0, 0)';

/**
 * 44px 热区的比较容差。
 *
 * 布局值本身是 44px，但 `getBoundingClientRect()` 返回的是经过设备像素比换算的
 * 小数（实测 43.99993896484375），直接和 44 比较会变成假失败。0.5px 远小于任何
 * 真实尺寸偏差，只吸收渲染取整。
 */
const HIT_AREA_TOLERANCE = 0.5;

async function boot(page, appearance, size) {
    await page.setViewportSize({ width: size.width, height: size.height });
    await page.addInitScript(value => {
        localStorage.setItem('glados_appearance', JSON.stringify(value));
        localStorage.removeItem('glados_theme');
    }, appearance);
    await installApiFixtures(page, {
        '/api/models': [REASONING_MODEL],
        '/api/config/model': CONFIG
    });
    await page.goto('/');
    await expect(page.locator('#chatInput')).toBeVisible();
    await expect(page.locator('#chatReasoningTriggerText')).not.toHaveText('思考：读取中');
}

/** 读取某个元素的静止态盒模型与材质，一次 evaluate 取全，避免多次往返。 */
function readStyle(page, selector) {
    return page.locator(selector).evaluate(el => {
        const style = getComputedStyle(el);
        const box = el.getBoundingClientRect();
        return {
            backgroundColor: style.backgroundColor,
            backgroundImage: style.backgroundImage,
            borderTopWidth: style.borderTopWidth,
            borderRightWidth: style.borderRightWidth,
            borderBottomWidth: style.borderBottomWidth,
            borderLeftWidth: style.borderLeftWidth,
            borderTopStyle: style.borderTopStyle,
            boxShadow: style.boxShadow,
            borderRadius: style.borderRadius,
            width: box.width,
            height: box.height
        };
    });
}

/** 断言某个元素"没有独立底框"：无边框、无阴影、无背景、无渐变。 */
function expectNoOwnSurface(style, label) {
    expect(style.borderTopWidth, `${label} 不得有上边框`).toBe('0px');
    expect(style.borderBottomWidth, `${label} 不得有下边框`).toBe('0px');
    expect(style.borderLeftWidth, `${label} 不得有左边框`).toBe('0px');
    expect(style.borderRightWidth, `${label} 不得有右边框`).toBe('0px');
    expect(style.boxShadow, `${label} 不得有阴影或内阴影`).toBe('none');
    expect(style.backgroundColor, `${label} 不得有独立底色`).toBe(TRANSPARENT);
    expect(style.backgroundImage, `${label} 不得有渐变底`).toBe('none');
}

test.describe('UI-06 §H 一体输入面板材质', () => {
    for (const theme of APPEARANCES) {
        for (const size of SIZES) {
            test(`${theme.key} / ${size.key}px：外壳以内没有第二条边界`, async ({ page }) => {
                await boot(page, theme.appearance, size);

                const composer = await readStyle(page, '#chatComposer');
                // 外壳是唯一有轮廓和材质的一层：这三条是"外壳确实有材质"的正面证据。
                // 材质可以是实底色，也可以是渐变（亮色玻璃用 light-luxury 渐变令牌）；
                // 但两者至少要有其一，否则外壳就退化成透明框。
                expect(parseFloat(composer.borderTopWidth), '外壳必须有边界').toBeGreaterThan(0);
                expect(
                    composer.backgroundColor !== TRANSPARENT || composer.backgroundImage !== 'none',
                    '外壳必须有实底或渐变材质'
                ).toBe(true);
                if (theme.key === 'minimal') {
                    // 极简是"单层边界实色"：不要求投影，反而要求没有毛玻璃与投影。
                    expect(composer.boxShadow, '极简外壳不得有投影').toBe('none');
                } else {
                    expect(composer.boxShadow, '外壳必须有投影或高光层次').not.toBe('none');
                }

                for (const [selector, label] of [
                    ['#chatInput', 'textarea'],
                    ['.chat-composer-toolbar', '工具栏'],
                    ['#uploadBtn', '附件入口'],
                    ['#chatReasoningTrigger', '思考触发器']
                ]) {
                    expectNoOwnSurface(await readStyle(page, selector), `${theme.key}/${size.key} ${label}`);
                }

                // textarea 不能有圆角：有圆角就说明还把它当成独立控件在画。
                expect((await readStyle(page, '#chatInput')).borderRadius, 'textarea 不得有圆角')
                    .toBe('0px');

                // 附件与思考入口的 44px 热区（§H 第 2 条）。
                for (const selector of ['#uploadBtn', '#chatReasoningTrigger']) {
                    const box = await readStyle(page, selector);
                    expect(box.width, `${selector} 热区宽度`)
                        .toBeGreaterThanOrEqual(44 - HIT_AREA_TOLERANCE);
                    expect(box.height, `${selector} 热区高度`)
                        .toBeGreaterThanOrEqual(44 - HIT_AREA_TOLERANCE);
                }

                // 不再常驻 Enter 提示；快捷键说明移到发送按钮 title。
                await expect(page.locator('.chat-composer-hint')).toHaveCount(0);
                await expect(page.locator('#sendBtn')).toHaveAttribute('title', /Enter/);
            });
        }
    }

    test('hover 与键盘焦点才出现局部反馈，静止态保持无底', async ({ page }) => {
        await boot(page, APPEARANCES[0].appearance, SIZES[0]);

        await page.locator('#uploadBtn').hover();
        await expect.poll(() => readStyle(page, '#uploadBtn').then(s => s.backgroundColor),
            { message: 'hover 应给出极轻局部底色' }).not.toBe(TRANSPARENT);
        const hovered = await readStyle(page, '#uploadBtn');
        expect(hovered.boxShadow, 'hover 不得重新长出阴影').toBe('none');
        expect(hovered.borderTopWidth, 'hover 不得重新长出边框').toBe('0px');

        // 移开后回到完全无底。
        await page.locator('#chatInput').hover();
        await expect.poll(() => readStyle(page, '#uploadBtn').then(s => s.backgroundColor),
            { message: '移开后底色应消失' }).toBe(TRANSPARENT);

        // 键盘焦点必须可辨：不能用全局 outline:none 抹掉。
        await page.locator('#uploadBtn').focus();
        const outline = await page.locator('#uploadBtn')
            .evaluate(el => getComputedStyle(el).outlineStyle);
        expect(outline, '键盘焦点不得被抹掉').not.toBe('none');
    });

    test('暗色极简模式使用暗色输入表面并保持控件对比度', async ({ page }) => {
        await boot(page, {
            version: 2, colorScheme: 'dark', minimalAppearance: true
        }, SIZES[0]);

        const composer = await readStyle(page, '#chatComposer');
        expect(composer.backgroundColor, '暗色极简输入面板不能退回白色').not.toBe('rgb(255, 255, 255)');
        expect(composer.backgroundColor, '暗色极简输入面板必须有可见实底').not.toBe(TRANSPARENT);

        const inputColor = await page.locator('#chatInput').evaluate(el => getComputedStyle(el).color);
        const triggerColor = await page.locator('#chatReasoningTrigger').evaluate(el => getComputedStyle(el).color);
        expect(inputColor, '暗色极简输入文字必须可读').toBe('rgb(243, 244, 246)');
        expect(triggerColor, '暗色极简思考入口必须可读').toBe('rgb(196, 204, 216)');
    });

    test('正文聚焦反馈在外壳上，textarea 自身不新增边框', async ({ page }) => {
        await boot(page, APPEARANCES[0].appearance, SIZES[0]);

        await page.locator('#chatInput').focus();
        expectNoOwnSurface(await readStyle(page, '#chatInput'), '聚焦后的 textarea');

        const composer = await readStyle(page, '#chatComposer');
        expect(parseFloat(composer.borderTopWidth), '外壳在聚焦时仍保留边界').toBeGreaterThan(0);
    });

    test('弹层仍是高遮蔽前景：不透明表面、不覆盖正文输入框', async ({ page }) => {
        for (const theme of APPEARANCES) {
            await boot(page, theme.appearance, SIZES[0]);

            await page.locator('#chatReasoningTrigger').click();
            const popover = page.locator('#chatReasoningPopover');
            await expect(popover).toBeVisible();

            const style = await readStyle(page, '#chatReasoningPopover');
            expect(style.backgroundColor, `${theme.key} 弹层不得透出背后正文`)
                .not.toBe(TRANSPARENT);
            // 触发器无底，不代表弹层也透明：背景不透明度必须接近实色。
            const alpha = parseFloat((style.backgroundColor.match(/[\d.]+\)$/) || ['1)'])[0]);
            expect(alpha, `${theme.key} 弹层背景不透明度`).toBeGreaterThanOrEqual(0.9);

            const inputBox = await page.locator('#chatInput').boundingBox();
            const popoverBox = await popover.boundingBox();
            const coversInput = popoverBox.y < inputBox.y + inputBox.height
                && popoverBox.y + popoverBox.height > inputBox.y;
            expect(coversInput, `${theme.key} 弹层不得覆盖正文输入框`).toBeFalsy();

            await page.keyboard.press('Escape');
            await expect(popover).toBeHidden();
        }
    });

    test('多行输入撑高面板但不溢出，工具栏不因换行被挤掉', async ({ page }) => {
        await boot(page, APPEARANCES[0].appearance, SIZES[3]);

        await page.locator('#chatInput').fill('第一行\n第二行\n第三行\n第四行\n第五行');
        const overflow = await page.evaluate(
            () => document.documentElement.scrollWidth - document.documentElement.clientWidth);
        expect(overflow, '多行输入不得撑宽页面').toBeLessThanOrEqual(1);

        const toolbarBox = await page.locator('.chat-composer-toolbar').boundingBox();
        const sendBox = await page.locator('#sendBtn').boundingBox();
        const triggerBox = await page.locator('#chatReasoningTrigger').boundingBox();
        expect(sendBox.y + sendBox.height, '发送按钮必须留在工具栏内')
            .toBeLessThanOrEqual(toolbarBox.y + toolbarBox.height + 1);
        expect(triggerBox.y + triggerBox.height, '思考触发器必须留在工具栏内')
            .toBeLessThanOrEqual(toolbarBox.y + toolbarBox.height + 1);
    });

    test('“不支持思考”的模型下触发器仍无底无框，不恢复成深色小盒子', async ({ page }) => {
        await page.addInitScript(() => {
            localStorage.setItem('glados_appearance', JSON.stringify({
                version: 2, colorScheme: 'light', minimalAppearance: false
            }));
            localStorage.removeItem('glados_theme');
        });
        await installApiFixtures(page, {
            '/api/models': [{ name: 'plain-model', provider: 'openai', model: 'plain-model', authorized: true }],
            '/api/config/model': { provider: 'openai', model: 'plain-model', thinkingEnabled: false }
        });
        await page.goto('/');
        await expect(page.locator('#chatReasoningTrigger')).toBeVisible();

        const style = await readStyle(page, '#chatReasoningTrigger');
        expectNoOwnSurface(style, '不支持思考时的思考触发器');
        expect(style.height, '不支持状态仍需 44px 热区')
            .toBeGreaterThanOrEqual(44 - HIT_AREA_TOLERANCE);
    });
});
