const { test, expect } = require('@playwright/test');
const { installApiFixtures } = require('./support/console-api-fixtures');

async function boot(page, appearance = 'light', overrides = {}) {
    await page.addInitScript(value => localStorage.setItem('glados_theme', value), appearance);
    await installApiFixtures(page, overrides);
    await page.goto('/');
    await expect(page.locator('#themeToggle')).toBeVisible();
    await expect(page.locator('#embeddedGuide')).toBeVisible();
}

test.describe('嵌入式操作指引', () => {
    test('首次进入显示欢迎卡，完成状态由真实页面内容推进', async ({ page }) => {
        await boot(page);
        await expect(page.locator('#embeddedGuideWelcome')).toBeVisible();
        await expect(page.locator('#embeddedGuideTaskList li')).toHaveCount(5);

        await page.locator('#embeddedGuideStartBtn').click();
        await expect(page.locator('#embeddedGuideStep')).toBeVisible();
        await page.locator('#embeddedGuideNextBtn').click();
        await expect(page.locator('#page-models')).toHaveClass(/active/);
        await expect(page.locator('#embeddedGuideStepStatus')).toContainText('已观察到');

        await page.locator('#embeddedGuideNextBtn').click();
        await page.locator('#embeddedGuideNextBtn').click();
        await expect(page.locator('#page-model-management')).toHaveClass(/active/);
        await expect(page.locator('#embeddedGuideStepStatus')).toContainText('已观察到');
        await page.locator('#embeddedGuideNextBtn').click();
        await page.locator('#embeddedGuideNextBtn').click();
        await expect(page.locator('#page-models')).toHaveClass(/active/);
        await page.locator('#embeddedGuideNextBtn').click();
        await page.locator('#embeddedGuideNextBtn').click();
        await expect(page.locator('#page-chat')).toHaveClass(/active/);
        await page.locator('#embeddedGuideNextBtn').click();
        await page.locator('#embeddedGuideNextBtn').click();
        await expect(page.locator('#page-security-audit')).toHaveClass(/active/);
        await expect(page.locator('#embeddedGuideStepStatus')).toContainText('已观察到');
        await page.locator('#embeddedGuideNextBtn').click();
        await expect(page.locator('#embeddedGuide')).toBeHidden();
        const state = await page.evaluate(() => JSON.parse(localStorage.getItem('glados_embedded_guide_v1')).owner);
        expect(state.completed).toEqual(['provider', 'model', 'activate', 'chat', 'security-audit']);
    });

    test('跳过后刷新保持关闭，页头入口可重新打开', async ({ page }) => {
        await boot(page);
        await page.locator('#embeddedGuideSkipBtn').click();
        await expect(page.locator('#embeddedGuide')).toBeHidden();
        await page.reload();
        await expect(page.locator('#embeddedGuide')).toBeHidden();
        await page.locator('#guideLaunchBtn').click();
        await expect(page.locator('#embeddedGuideWelcome')).toBeVisible();
    });

    test('步骤模式显示遮罩聚光灯，提示卡贴近目标且不遮挡控件', async ({ page }) => {
        await boot(page);
        await page.locator('#embeddedGuideStartBtn').click();
        await expect(page.locator('#embeddedGuideStep')).toBeVisible();
        await page.locator('#embeddedGuideNextBtn').click();
        await expect(page.locator('#page-models')).toHaveClass(/active/);
        await expect(page.locator('#embeddedGuideStepStatus')).toContainText('已观察到');
        await expect(page.locator('#embeddedGuideOverlay')).toBeVisible();

        const boxes = await page.evaluate(() => {
            const target = document.querySelector('#page-models #providersGrid, #page-models #addProviderBtn');
            const spot = document.getElementById('embeddedGuideSpotlight').getBoundingClientRect();
            const card = document.getElementById('embeddedGuideStep').getBoundingClientRect();
            const targetRect = target.getBoundingClientRect();
            const overlay = document.getElementById('embeddedGuideOverlay');
            return {
                spot, card, targetRect,
                overlayClickableThrough: getComputedStyle(overlay).pointerEvents === 'none',
                spotCoversTarget: spot.left <= targetRect.left && spot.right >= targetRect.right
                    && spot.top <= targetRect.top && spot.bottom >= targetRect.bottom,
                cardOverlapsTarget: !(card.right < targetRect.left || card.left > targetRect.right
                    || card.bottom < targetRect.top || card.top > targetRect.bottom),
                animation: getComputedStyle(document.getElementById('embeddedGuideSpotlight'), '::after').animationName
            };
        });
        expect(boxes.spotCoversTarget).toBe(true);
        expect(boxes.overlayClickableThrough).toBe(true);
        expect(boxes.cardOverlapsTarget).toBe(false);
        expect(boxes.animation).not.toBe('none');
    });

    test('高分辨率下步骤聚光灯与提示卡仍不重叠', async ({ page }) => {
        test.setTimeout(60_000);
        await page.setViewportSize({ width: 1920, height: 1080 });
        await boot(page);
        for (const viewport of [
            { label: '1080p', width: 1920, height: 1080 },
            { label: '2K', width: 2560, height: 1440 },
            { label: '4K', width: 3840, height: 2160 }
        ]) {
            await page.setViewportSize(viewport);
            if (viewport.width !== 1920) {
                await page.evaluate(() => localStorage.removeItem('glados_embedded_guide_v1'));
                await page.goto('/');
            }
            await expect(page.locator('#embeddedGuideWelcome')).toBeVisible();
            await page.locator('#embeddedGuideStartBtn').click();
            await page.locator('#embeddedGuideNextBtn').click();
            await expect(page.locator('#embeddedGuideOverlay')).toBeVisible();
            const boxes = await page.evaluate(() => {
                const target = document.querySelector('#page-models #providersGrid, #page-models #addProviderBtn');
                const spot = document.getElementById('embeddedGuideSpotlight').getBoundingClientRect();
                const card = document.getElementById('embeddedGuideStep').getBoundingClientRect();
                const targetRect = target.getBoundingClientRect();
                return {
                    pageOverflow: document.documentElement.scrollWidth - document.documentElement.clientWidth,
                    spotCoversTarget: spot.left <= targetRect.left && spot.right >= targetRect.right
                        && spot.top <= targetRect.top && spot.bottom >= targetRect.bottom,
                    cardOverlapsTarget: !(card.right < targetRect.left || card.left > targetRect.right
                        || card.bottom < targetRect.top || card.top > targetRect.bottom)
                };
            });
            expect(boxes.pageOverflow, `${viewport.label} 页面不应横向溢出`).toBeLessThanOrEqual(1);
            expect(boxes.spotCoversTarget, `${viewport.label} 聚光灯应覆盖目标`).toBe(true);
            expect(boxes.cardOverlapsTarget, `${viewport.label} 提示卡不应遮挡目标`).toBe(false);
        }
    });

    test('无目标时提示卡回退到角落且不显示遮罩', async ({ page }) => {
        await boot(page);
        await page.locator('#embeddedGuideStartBtn').click();
        await page.evaluate(() => { window.location.hash = '#teams'; });
        await expect(page.locator('#embeddedGuideStepStatus')).toContainText('指引已暂停');
        await expect(page.locator('#embeddedGuideOverlay')).toBeHidden();
        const card = await page.evaluate(() => {
            const step = document.getElementById('embeddedGuideStep');
            const rect = step.getBoundingClientRect();
            return { left: rect.left, top: rect.top, inlineLeft: step.style.left };
        });
        expect(card.inlineLeft).toBe('');
        expect(card.left).toBeGreaterThan(0);
        expect(card.top).toBeGreaterThanOrEqual(0);
    });

    test('环境配置页不自动弹欢迎卡与页面提示，页头手动入口打开页面提示', async ({ page }) => {
        await installApiFixtures(page);
        await page.goto('/');
        await page.evaluate(() => { window.location.hash = '#environments'; });
        await expect(page.locator('#page-environments')).toHaveClass(/active/);
        await expect(page.locator('#embeddedGuide')).toBeHidden();
        // 环境配置是持续编辑页：页面级提示不自动弹，仅页头「?」手动打开。
        await expect(page.locator('#pageGuideCard')).toBeHidden();
        await page.locator('#guideLaunchBtn').click();
        await expect(page.locator('#pageGuideCard')).toBeVisible();
        await expect(page.locator('#pageGuideTitle')).toHaveText('环境配置 · 页面指引');
        await expect(page.locator('#embeddedGuide')).toBeHidden();
    });

    test('三主题下指引卡片背景接近不透明', async ({ page }) => {
        for (const appearance of ['light', 'dark', 'minimal']) {
            await page.addInitScript(value => localStorage.setItem('glados_theme', value), appearance);
            await installApiFixtures(page);
            await page.goto('/');
            await expect(page.locator('#embeddedGuideWelcome')).toBeVisible();
            const alpha = await page.evaluate(() => {
                const bg = getComputedStyle(document.getElementById('embeddedGuideWelcome')).backgroundColor;
                const match = bg.match(/rgba?\(([^)]+)\)/);
                const parts = match[1].split(',').map(part => parseFloat(part));
                return parts.length === 4 ? parts[3] : 1;
            });
            expect(alpha, `${appearance} 卡片背景 alpha`).toBeGreaterThanOrEqual(0.94);
        }
    });

    test('375px 指引卡片不超过 40vh 且内部可滚动', async ({ page }) => {
        await page.setViewportSize({ width: 375, height: 667 });
        await boot(page);
        const metrics = await page.evaluate(() => {
            const card = document.getElementById('embeddedGuideWelcome');
            const rect = card.getBoundingClientRect();
            return { height: rect.height, vh: window.innerHeight, overflowY: getComputedStyle(card).overflowY };
        });
        expect(metrics.height).toBeLessThanOrEqual(metrics.vh * 0.4 + 2);
        expect(metrics.overflowY).toBe('auto');
    });

    test('目标滚出视口后聚光灯隐藏，目标可见后恢复', async ({ page }) => {
        await page.setViewportSize({ width: 1280, height: 900 });
        await boot(page);
        await page.locator('#embeddedGuideStartBtn').click();
        await page.locator('#embeddedGuideNextBtn').click();
        await expect(page.locator('#page-models')).toHaveClass(/active/);
        await expect(page.locator('#embeddedGuideOverlay')).toBeVisible();
        // 用 style 变更（非 childList，不触发指引自动回位）把目标推到视口外，
        // 再用真实滚轮产生 scroll 事件：聚光灯应隐藏。
        await page.evaluate(() => {
            document.querySelector('#page-models').firstElementChild.style.marginBottom = '2000px';
        });
        await page.mouse.move(800, 400);
        await page.mouse.wheel(0, 120);
        // 断言自动轮询滚动监听的异步生效，无需固定 sleep。
        await expect(page.locator('#embeddedGuideOverlay')).toBeHidden();
        // 目标回到视口内后聚光灯恢复
        await page.evaluate(() => {
            document.querySelector('#page-models').firstElementChild.style.marginBottom = '';
        });
        await page.mouse.wheel(0, -120);
        await expect(page.locator('#embeddedGuideOverlay')).toBeVisible();
    });

    test('Esc 关闭当前卡片并恢复打开入口焦点', async ({ page }) => {
        await boot(page);
        const launch = page.locator('#guideLaunchBtn');
        await launch.focus();
        await launch.press('Enter');
        await expect(page.locator('#embeddedGuideWelcome')).toBeVisible();
        await page.keyboard.press('Escape');
        await expect(page.locator('#embeddedGuide')).toBeHidden();
        await expect(launch).toBeFocused();
    });

    test('375px 下指引面板不产生横向溢出', async ({ page }) => {
        await page.setViewportSize({ width: 375, height: 812 });
        await boot(page);
        const metrics = await page.evaluate(() => {
            const card = document.querySelector('#embeddedGuideWelcome');
            const rect = card.getBoundingClientRect();
            return {
                documentWidth: document.documentElement.scrollWidth,
                viewportWidth: window.innerWidth,
                panelWidth: rect.width,
                bottom: rect.bottom
            };
        });
        expect(metrics.documentWidth).toBeLessThanOrEqual(metrics.viewportWidth);
        expect(metrics.panelWidth).toBeLessThanOrEqual(metrics.viewportWidth - 16);
        expect(metrics.bottom).toBeLessThanOrEqual(812);
    });

    test('目标状态未满足时不会误标记步骤完成', async ({ page }) => {
        await boot(page, 'light', { '/api/providers': [] });
        await page.locator('#embeddedGuideStartBtn').click();
        await page.locator('#embeddedGuideNextBtn').click();
        await expect(page.locator('#page-models')).toHaveClass(/active/);
        await expect(page.locator('#embeddedGuideStepStatus')).toContainText('完成页面中的操作');
        const state = await page.evaluate(() => JSON.parse(localStorage.getItem('glados_embedded_guide_v1')).owner);
        expect(state.completed).toEqual([]);
    });

    test('团队空列表显示空态且页头标题与菜单一致', async ({ page }) => {
        await boot(page);
        await page.evaluate(() => { window.location.hash = '#teams'; });
        await expect(page.locator('#pageTitle')).toHaveText('团队协作');
        await expect(page.locator('.nav-item[data-page="teams"]')).toContainText('团队协作');
        await expect(page.locator('#teamList')).toContainText('暂无团队');
        await expect(page.locator('#teamList')).not.toContainText('团队列表加载失败');
    });

    test('设置页可关闭指引且不把个人设置提交到 Gateway 配置', async ({ page }) => {
        let putCount = 0;
        await page.route('**/api/config/agent', async route => {
            if (route.request().method() === 'PUT') putCount++;
            await route.continue();
        });
        await boot(page);
        await page.evaluate(() => { window.location.hash = '#environments'; });
        await page.locator('#environment-tab-interface').click();
        await expect(page.locator('#environment-panel-interface .environment-toggle-row .toggle-slider')).toBeVisible();
        await page.locator('#environment-panel-interface .environment-toggle-row .toggle-slider').click();
        await expect(page.locator('#guideSettingToggle')).not.toBeChecked();
        await expect(page.locator('#embeddedGuide')).toBeHidden();
        await expect(page.locator('#guideSettingStatus')).toHaveCount(0);
        expect(putCount).toBe(0);
    });

    for (const appearance of ['light', 'dark', 'minimal']) {
        test(`${appearance}主题下提示卡和模型表体有稳定材质`, async ({ page }) => {
            await boot(page, appearance);
            await page.locator('#embeddedGuideWelcomeClose').click();
            await page.evaluate(() => { window.location.hash = '#model-management'; });
            await expect(page.locator('#modelsMgmtTableBody .model-name-cell').first()).toBeVisible();
            const result = await page.evaluate(() => {
                const table = document.querySelector('#page-model-management .model-management-table');
                const cells = Array.from(table.querySelectorAll('tbody tr:first-child td'));
                const guide = document.getElementById('embeddedGuide');
                return {
                    body: cells.map(cell => getComputedStyle(cell).backgroundColor),
                    card: getComputedStyle(guide).color,
                    overflow: document.documentElement.scrollWidth > window.innerWidth
                };
            });
            expect(new Set(result.body).size).toBe(1);
            expect(result.overflow).toBe(false);
            expect(result.card).not.toBe('rgba(0, 0, 0, 0)');
        });
    }
});

test.describe('页面级首次指引', () => {
    async function skipWelcome(page) {
        await boot(page);
        await page.locator('#embeddedGuideSkipBtn').click();
        await expect(page.locator('#embeddedGuide')).toBeHidden();
    }

    // 聚光灯定位要等页面进入动画结束（防追旧位置）且可能因列表异步渲染重排，
    // 因此统一用轮询断言。聚光灯按设计覆盖目标与其 overflow 祖先、视口逐层
    // 求交后的可见部分（app-page-guide.js getVisibleRect 同款算法），断言对
    // 同一可见矩形做比较。
    function expectSpotlightCovers(page, selector, message) {
        return expect.poll(() => page.evaluate(sel => {
            const target = document.querySelector(sel);
            if (!target || target.getClientRects().length === 0) return false;
            const spot = document.getElementById('pageGuideSpotlight').getBoundingClientRect();
            if (spot.width <= 0) return false;
            let rect = target.getBoundingClientRect();
            let node = target.parentElement;
            while (node && node !== document.documentElement) {
                const style = getComputedStyle(node);
                if (/(auto|scroll|hidden|clip)/.test(style.overflow + style.overflowX + style.overflowY)) {
                    const box = node.getBoundingClientRect();
                    rect = {
                        left: Math.max(rect.left, box.left), top: Math.max(rect.top, box.top),
                        right: Math.min(rect.right, box.right), bottom: Math.min(rect.bottom, box.bottom)
                    };
                }
                node = node.parentElement;
            }
            const left = Math.max(rect.left, 0);
            const top = Math.max(rect.top, 0);
            const right = Math.min(rect.right, window.innerWidth);
            const bottom = Math.min(rect.bottom, window.innerHeight);
            if (right - left <= 4 || bottom - top <= 4) return false;
            // 聚光灯钳制在视口内 4px（贴边目标允许 8px 容差）
            return spot.width > 0 && spot.left <= left + 8 && spot.right >= right - 8
                && spot.top <= top + 8 && spot.bottom >= bottom - 8;
        }, selector), { timeout: 5000, message }).toBe(true);
    }

    test('首次进入未读页自动弹出，点「知道了」后不再自动弹', async ({ page }) => {
        await skipWelcome(page);
        await page.evaluate(() => { window.location.hash = '#channels'; });
        await expect(page.locator('#page-channels')).toHaveClass(/active/);
        await expect(page.locator('#pageGuideCard')).toBeVisible();
        await expect(page.locator('#pageGuideTitle')).toHaveText('通道 · 页面指引');
        await expect(page.locator('#pageGuideOverview')).toContainText('消息通道');
        await expect(page.locator('.page-guide-item')).toHaveCount(3);

        await page.locator('#pageGuideOkBtn').click();
        await expect(page.locator('#pageGuideCard')).toBeHidden();
        const state = await page.evaluate(() => JSON.parse(localStorage.getItem('glados_page_guide_v1')).owner);
        expect(state.seen.channels).toBe(true);

        await page.reload();
        await expect(page.locator('#embeddedGuide')).toBeHidden();
        await page.evaluate(() => { window.location.hash = '#channels'; });
        await expect(page.locator('#page-channels')).toHaveClass(/active/);
        await expect(page.locator('#pageGuideCard')).toBeHidden();
    });

    test('已读页可通过页头 ? 重播当前页提示', async ({ page }) => {
        await skipWelcome(page);
        await page.evaluate(() => { window.location.hash = '#cron'; });
        await expect(page.locator('#pageGuideCard')).toBeVisible();
        await page.locator('#pageGuideOkBtn').click();
        await expect(page.locator('#pageGuideCard')).toBeHidden();

        await page.locator('#guideLaunchBtn').click();
        await expect(page.locator('#pageGuideCard')).toBeVisible();
        // 重播聚焦第一项并高亮聚光灯
        await expect(page.locator('#pageGuideOverlay')).toBeVisible();
        await page.locator('#pageGuideClose').click();
        await expect(page.locator('#pageGuideCard')).toBeHidden();
    });

    test('悬停说明项时聚光灯高亮对应控件，遮罩可点击穿透', async ({ page }) => {
        await skipWelcome(page);
        await page.evaluate(() => { window.location.hash = '#sessions'; });
        await expect(page.locator('#pageGuideCard')).toBeVisible();
        await page.locator('.page-guide-item').first().hover();
        await expect(page.locator('#pageGuideOverlay')).toBeVisible();

        const boxes = await page.evaluate(() => {
            const target = document.querySelector('#page-sessions #filterUserId');
            const spot = document.getElementById('pageGuideSpotlight').getBoundingClientRect();
            const targetRect = target.getBoundingClientRect();
            const overlay = document.getElementById('pageGuideOverlay');
            return {
                spotCoversTarget: spot.left <= targetRect.left && spot.right >= targetRect.right
                    && spot.top <= targetRect.top && spot.bottom >= targetRect.bottom,
                overlayClickableThrough: getComputedStyle(overlay).pointerEvents === 'none'
            };
        });
        expect(boxes.spotCoversTarget).toBe(true);
        expect(boxes.overlayClickableThrough).toBe(true);
    });

    test('任务流展示中页面级提示不叠加，任务流关闭后可用', async ({ page }) => {
        await boot(page);
        await page.locator('#embeddedGuideStartBtn').click();
        await expect(page.locator('#embeddedGuideStep')).toBeVisible();
        await page.evaluate(() => { window.location.hash = '#channels'; });
        await expect(page.locator('#page-channels')).toHaveClass(/active/);
        await expect(page.locator('#pageGuideCard')).toBeHidden();

        await page.keyboard.press('Escape');
        await expect(page.locator('#embeddedGuide')).toBeHidden();
        await page.locator('#guideLaunchBtn').click();
        await expect(page.locator('#pageGuideCard')).toBeVisible();
    });

    test('重置指引进度同时清空页面级已读状态', async ({ page }) => {
        await skipWelcome(page);
        await page.evaluate(() => { window.location.hash = '#channels'; });
        await expect(page.locator('#pageGuideCard')).toBeVisible();
        await page.locator('#pageGuideOkBtn').click();

        await page.evaluate(() => { window.location.hash = '#environments'; });
        await expect(page.locator('#page-environments')).toHaveClass(/active/);
        await page.locator('#environment-tab-interface').click();
        page.on('dialog', dialog => dialog.accept());
        await page.locator('#guideResetProgressBtn').click();
        await expect(page.locator('#embeddedGuideWelcome')).toBeVisible();
        await page.locator('#embeddedGuideSkipBtn').click();

        await page.evaluate(() => { window.location.hash = '#channels'; });
        await expect(page.locator('#pageGuideCard')).toBeVisible();
    });

    test('全局指引开关关闭时不弹页面级提示', async ({ page }) => {
        await skipWelcome(page);
        await page.evaluate(() => { window.location.hash = '#environments'; });
        await page.locator('#environment-tab-interface').click();
        await page.locator('#environment-panel-interface .environment-toggle-row .toggle-slider').click();
        await expect(page.locator('#guideSettingToggle')).not.toBeChecked();

        await page.evaluate(() => { window.location.hash = '#cron'; });
        await expect(page.locator('#page-cron')).toHaveClass(/active/);
        await expect(page.locator('#pageGuideCard')).toBeHidden();
    });

    test('按住标题栏可临时挪开且钳制在视口内，关闭后位置不记忆', async ({ page }) => {
        await skipWelcome(page);
        await page.evaluate(() => { window.location.hash = '#cron'; });
        await expect(page.locator('#pageGuideCard')).toBeVisible();

        const handle = await page.locator('#pageGuideDragHandle').boundingBox();
        await page.mouse.move(handle.x + handle.width / 2, handle.y + handle.height / 2);
        await page.mouse.down();
        await page.mouse.move(handle.x - 220, handle.y + 260, { steps: 8 });
        await page.mouse.up();

        const dragged = await page.evaluate(() => {
            const card = document.getElementById('pageGuideCard');
            const rect = card.getBoundingClientRect();
            return {
                left: rect.left, top: rect.top,
                inlineLeft: card.style.left,
                viewportWidth: window.innerWidth, viewportHeight: window.innerHeight
            };
        });
        expect(dragged.inlineLeft).not.toBe('');
        expect(dragged.left).toBeGreaterThanOrEqual(8);
        expect(dragged.top).toBeGreaterThanOrEqual(8);
        expect(dragged.left).toBeLessThanOrEqual(dragged.viewportWidth - 8);
        expect(dragged.top).toBeLessThanOrEqual(dragged.viewportHeight - 8);

        await page.locator('#pageGuideOkBtn').click();
        await expect(page.locator('#pageGuideCard')).toBeHidden();
        // 重播回到默认右上角：内联定位被清空
        await page.locator('#guideLaunchBtn').click();
        await expect(page.locator('#pageGuideCard')).toBeVisible();
        const reopened = await page.evaluate(() => {
            const card = document.getElementById('pageGuideCard');
            return { inlineLeft: card.style.left, inlineTop: card.style.top };
        });
        expect(reopened.inlineLeft).toBe('');
        expect(reopened.inlineTop).toBe('');
    });

    test('无页面级提示的页面（chat）页头 ? 仍打开任务流', async ({ page }) => {
        await skipWelcome(page);
        await page.locator('#guideLaunchBtn').click();
        await expect(page.locator('#embeddedGuideWelcome')).toBeVisible();
        await expect(page.locator('#pageGuideCard')).toBeHidden();
    });

    test('任务流进行中（含「稍后」暂时隐藏）页面级提示不自动弹，? 仍可手动重播', async ({ page }) => {
        await boot(page);
        await page.locator('#embeddedGuideStartBtn').click();
        await expect(page.locator('#embeddedGuideStep')).toBeVisible();
        // 「稍后」只隐藏卡片：started=true、dismissed=false，任务流仍算引导中
        await page.locator('#embeddedGuideLaterBtn').click();
        await expect(page.locator('#embeddedGuide')).toBeHidden();

        await page.evaluate(() => { window.location.hash = '#channels'; });
        await expect(page.locator('#page-channels')).toHaveClass(/active/);
        await expect(page.locator('#pageGuideCard')).toBeHidden();

        // 显式 ? 请求仍允许（无叠加：任务流卡片当前不可见）
        await page.locator('#guideLaunchBtn').click();
        await expect(page.locator('#pageGuideCard')).toBeVisible();
        await page.locator('#pageGuideOkBtn').click();
        await expect(page.locator('#pageGuideCard')).toBeHidden();
    });

    // 逐页逐项：每个说明项悬停/聚焦时必须高亮一个可见控件
    // （主目标隐藏/条件未满足时回退到页面内始终可见的入口）。
    for (const guidePage of [
        'channels', 'sessions', 'cron', 'workspace', 'skills', 'skill-marketplace',
        'mcp', 'token-usage', 'dreams', 'collaboration', 'agents', 'teams',
        'team-deployment', 'update', 'evolution-review', 'plugins', 'feedback', 'environments'
    ]) {
        test(`${guidePage} 页每个说明项都能高亮可见控件`, async ({ page }) => {
            const overrides = guidePage === 'channels'
                ? { '/api/channels': [{ name: 'telegram', pluginId: 'telegram', enabled: true, running: true }] }
                : {};
            await boot(page, 'light', overrides);
            await page.locator('#embeddedGuideSkipBtn').click();
            await page.evaluate(hash => { window.location.hash = `#${hash}`; }, guidePage);
            await expect(page.locator(`#page-${guidePage}`)).toHaveClass(/active/);
            if (guidePage === 'environments') {
                // 持续编辑页不自动弹，仅 ? 手动打开
                await expect(page.locator('#pageGuideCard')).toBeHidden();
                await page.locator('#guideLaunchBtn').click();
            }
            await expect(page.locator('#pageGuideCard')).toBeVisible();

            const count = await page.locator('.page-guide-item').count();
            expect(count, `${guidePage} 配置的说明项数量`).toBeGreaterThan(0);
            for (let index = 0; index < count; index += 1) {
                const label = await page.locator('.page-guide-item').nth(index).locator('.page-guide-item-label').textContent();
                await page.locator('.page-guide-item').nth(index).hover();
                // 聚光灯要等页面进入动画结束才定位（防追旧位置），用轮询容忍该延迟
                await expect.poll(() => page.evaluate(itemIndex => {
                    const visibleRect = el => {
                        let rect = el.getBoundingClientRect();
                        let node = el.parentElement;
                        while (node && node !== document.documentElement) {
                            const style = getComputedStyle(node);
                            if (/(auto|scroll|hidden|clip)/.test(style.overflow + style.overflowX + style.overflowY)) {
                                const box = node.getBoundingClientRect();
                                rect = {
                                    left: Math.max(rect.left, box.left), top: Math.max(rect.top, box.top),
                                    right: Math.min(rect.right, box.right), bottom: Math.min(rect.bottom, box.bottom)
                                };
                            }
                            node = node.parentElement;
                        }
                        const left = Math.max(rect.left, 0);
                        const top = Math.max(rect.top, 0);
                        const right = Math.min(rect.right, window.innerWidth);
                        const bottom = Math.min(rect.bottom, window.innerHeight);
                        return right - left > 4 && bottom - top > 4 ? { left, top, right, bottom } : null;
                    };
                    const item = document.querySelectorAll('.page-guide-item')[itemIndex];
                    for (const selector of [item.dataset.selector, item.dataset.fallback]) {
                        if (!selector) continue;
                        const target = document.querySelector(selector);
                        if (!target || target.getClientRects().length === 0) continue;
                        const visible = visibleRect(target);
                        if (!visible) continue;
                        const spot = document.getElementById('pageGuideSpotlight').getBoundingClientRect();
                        // 聚光灯钳制在视口内 4px（贴边目标允许 8px 容差）
                        return spot.width > 0 && spot.left <= visible.left + 8 && spot.right >= visible.right - 8
                            && spot.top <= visible.top + 8 && spot.bottom >= visible.bottom - 8;
                    }
                    return false;
                }, index), { timeout: 5000, message: `${guidePage} 第 ${index + 1} 项「${label}」应高亮可见控件` }).toBe(true);
            }
        });
    }

    test('选中会话后批量删除聚光灯定位到真实按钮', async ({ page }) => {
        await skipWelcome(page);
        await page.evaluate(() => { window.location.hash = '#sessions'; });
        await expect(page.locator('#pageGuideCard')).toBeVisible();
        // 未选中时回退到全选框（始终可见），主目标 #batchActions 隐藏
        await page.locator('.page-guide-item').nth(2).hover();
        await expect(page.locator('#pageGuideOverlay')).toBeVisible();

        await page.locator('#selectAllSessions').check();
        await expect(page.locator('#batchActions')).toBeVisible();
        await page.locator('.page-guide-item').nth(2).hover();
        await expectSpotlightCovers(page, '#page-sessions #batchActions', '选中后应高亮批量删除区');
    });

    test('打开工作空间文件后保存聚光灯定位到保存按钮', async ({ page }) => {
        await skipWelcome(page);
        await page.evaluate(() => { window.location.hash = '#workspace'; });
        await expect(page.locator('#pageGuideCard')).toBeVisible();
        await page.locator('#page-workspace .file-card[data-file="SOUL.md"]').click();
        await expect(page.locator('#page-workspace #saveFileBtn')).toBeVisible();
        await page.locator('.page-guide-item').nth(3).hover();
        await expectSpotlightCovers(page, '#page-workspace #saveFileBtn', '打开文件后应高亮保存按钮');
    });

    test('进入团队后成员面板与运行控制聚光灯定位到真实按钮', async ({ page }) => {
        const team = { id: 't-1', name: '研发团队', memberCount: 3, memberIds: ['alice'], status: 'RUNNING' };
        await boot(page, 'light', {
            '/api/teams': { teams: [team] },
            '/api/teams/t-1': team
        });
        await page.locator('#embeddedGuideSkipBtn').click();
        await page.evaluate(() => { window.location.hash = '#teams'; });
        await expect(page.locator('#pageGuideCard')).toBeVisible();
        await page.locator('#page-teams .team-list-item').first().click();
        await expect(page.locator('#page-teams #teamMembersBtn')).toBeVisible();

        await page.locator('.page-guide-item').nth(2).hover();
        await expectSpotlightCovers(page, '#page-teams #teamMembersBtn', '进入团队后应高亮群成员面板按钮');

        await page.locator('.page-guide-item').nth(4).hover();
        await expectSpotlightCovers(page, '#page-teams #teamPauseBtn', '进入团队后应高亮运行控制按钮');
    });

    test('检测到可用更新后下载/安装聚光灯定位到真实按钮', async ({ page }) => {
        await boot(page, 'light', {
            '/api/update/status': {
                currentVersion: '2.5.0', updateVersion: '2.6.0',
                updateAvailable: true, downloaded: true, downloading: false
            }
        });
        await page.locator('#embeddedGuideSkipBtn').click();
        await page.evaluate(() => { window.location.hash = '#update'; });
        await expect(page.locator('#pageGuideCard')).toBeVisible();
        await expect(page.locator('#page-update #downloadUpdateBtn')).toBeVisible();
        await expect(page.locator('#page-update #applyUpdateBtn')).toBeVisible();

        await page.locator('.page-guide-item').nth(1).hover();
        await expectSpotlightCovers(page, '#page-update #downloadUpdateBtn', '有更新时应高亮下载按钮');

        await page.locator('.page-guide-item').nth(2).hover();
        await expectSpotlightCovers(page, '#page-update #applyUpdateBtn', '已下载时应高亮安装按钮');
    });

    test('打开 Prompt 详情弹窗后复制详情聚光灯定位到弹窗内按钮', async ({ page }) => {
        await boot(page, 'light', {
            '/api/reflection/prompt-variants': [{
                id: 'pv-1', prompt: '示例 Prompt 内容', score: 0.6, strategy: 'refine'
            }],
            '/api/reflection/prompt-variants/pv-1': { id: 'pv-1', prompt: '示例 Prompt 内容' }
        });
        await page.locator('#embeddedGuideSkipBtn').click();
        await page.evaluate(() => { window.location.hash = '#evolution-review'; });
        await expect(page.locator('#pageGuideCard')).toBeVisible();
        await page.locator('#page-evolution-review .evolution-action-view').first().click();
        await expect(page.locator('#promptDetailModal')).toHaveClass(/active/);
        await page.locator('.page-guide-item').nth(3).hover();
        await expectSpotlightCovers(page, '#page-evolution-review #promptDetailCopyBtn', '打开详情后应高亮复制按钮');
    });

    // 回归：CSS 兜底规则曾写成 `.modal.active .embedded-guide`，无差别隐藏了
    // #embeddedGuide 与 #pageGuide 两者；普通弹窗（如上例的 Prompt 详情）下
    // 页面指引必须继续可见，只有安全审批/全自动确认这类阻塞性弹层才收起它。
    test('安全审批弹层打开时页面指引由 CSS 收起', async ({ page }) => {
        // 预置首访指引为已完成：避免它的欢迎卡与安全弹层争抢可点击性，
        // 让本用例只考察 #pageGuide 在安全弹层下的可见性。
        await page.addInitScript(() => {
            localStorage.setItem('glados_embedded_guide_v1', JSON.stringify({
                owner: { version: '2026-09-13.v1', enabled: true, hasChoice: true, started: true,
                    dismissed: true, currentTask: 'provider',
                    completed: ['provider', 'model', 'activate', 'chat', 'security-audit'] }
            }));
        });
        await installApiFixtures(page, {
            '/api/security/approvals': {
                approvals: [{
                    id: 'approval-guide-1', permission: 'OPERATION', sessionKey: 'web:alice:guide',
                    justification: '需要人工审批', risk: 'NORMAL', expiresAt: Date.now() + 600000
                }]
            }
        });
        await page.goto('/');
        await expect(page.locator('#themeToggle')).toBeVisible();

        // 安全审批弹层自动弹出（首访指引也应随之由 CSS 收起）
        await expect(page.locator('#modal[data-modal-kind="security-approval"]')).toBeVisible();
        await expect(page.locator('#embeddedGuide')).toBeHidden();

        // 导航到带页面指引的页面：指引被激活（#pageGuide 不再带 hidden），
        // 但因安全弹层处于打开态而被 CSS 收起 —— 断言的是「激活但不可见」，
        // 而不是「压根没激活」。
        await page.evaluate(() => { window.location.hash = '#evolution-review'; });
        await expect.poll(() => page.evaluate(() =>
            !document.getElementById('pageGuide').hasAttribute('hidden'))).toBe(true);
        const visibility = await page.evaluate(() =>
            getComputedStyle(document.getElementById('pageGuide')).visibility);
        expect(visibility).toBe('hidden');
    });

    test('触屏 pointer 不触发标题栏拖拽', async ({ page }) => {
        await skipWelcome(page);
        await page.evaluate(() => { window.location.hash = '#cron'; });
        await expect(page.locator('#pageGuideCard')).toBeVisible();
        const moved = await page.evaluate(() => {
            const card = document.getElementById('pageGuideCard');
            const handle = document.getElementById('pageGuideDragHandle');
            const rect = card.getBoundingClientRect();
            const base = {
                bubbles: true, cancelable: true, pointerId: 7, pointerType: 'touch', isPrimary: true,
                clientX: rect.left + 40, clientY: rect.top + 10
            };
            handle.dispatchEvent(new PointerEvent('pointerdown', base));
            for (let step = 1; step <= 5; step += 1) {
                handle.dispatchEvent(new PointerEvent('pointermove', {
                    ...base, clientX: base.clientX - step * 30, clientY: base.clientY + step * 30
                }));
            }
            handle.dispatchEvent(new PointerEvent('pointerup', {
                ...base, clientX: base.clientX - 150, clientY: base.clientY + 150
            }));
            const after = card.getBoundingClientRect();
            return { beforeLeft: rect.left, beforeTop: rect.top, afterLeft: after.left, afterTop: after.top, inlineLeft: card.style.left };
        });
        expect(moved.inlineLeft).toBe('');
        expect(moved.afterLeft).toBe(moved.beforeLeft);
        expect(moved.afterTop).toBe(moved.beforeTop);
    });
});
