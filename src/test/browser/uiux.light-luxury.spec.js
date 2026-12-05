const { test, expect } = require('@playwright/test');
const { installApiFixtures } = require('./support/console-api-fixtures');

// 亮色轻奢视觉专项（2.5.x）。暗色/极简/移动端是隔离断言：关键属性必须与
// 亮色增强无关，防止增强层泄漏到其他外观。
async function boot(page, { config = null, viewport = null } = {}) {
    await page.emulateMedia({ colorScheme: 'light' });
    if (viewport) await page.setViewportSize(viewport);
    await page.addInitScript(value => {
        if (value) localStorage.setItem('glados_appearance', JSON.stringify(value));
        else localStorage.removeItem('glados_appearance');
        localStorage.removeItem('glados_theme');
    }, config);
    await installApiFixtures(page);
    await page.goto('/');
    await expect(page.locator('#themeToggle')).toBeVisible();
    // 只需让首屏样式完成一次布局；长动画的终态由各自用例显式等待。
    // 不依赖 rAF，避免并行浏览器压力下后台页暂停 rAF 导致测试悬挂。
    await page.waitForTimeout(50);
}

const computed = (page, selector, property) => page.evaluate(
    ([sel, prop]) => {
        const el = document.querySelector(sel);
        return el ? getComputedStyle(el)[prop] : null;
    },
    [selector, property]
);

// 等页面入场动画（640ms cinema 档）播完再取终态计算样式。
const awaitPageEnterSettled = page => page.waitForTimeout(800);

test.describe('亮色轻奢材质', () => {
    test('T1: 亮色下 L0/L1 玻璃容器使用 backdrop-filter 毛玻璃', async ({ page }) => {
        await boot(page);
        const headerFilter = await computed(page, '.page-header', 'backdropFilter');
        expect(headerFilter).toContain('blur');
        const cardFilter = await computed(page, '.chat-container', 'backdropFilter');
        expect(cardFilter).toContain('blur');
    });

    test('T2: 弹窗与 toast 升 L2 浮层玻璃（blur 28px 档）', async ({ page }) => {
        await boot(page);
        const modalFilter = await computed(page, '.modal-content', 'backdropFilter');
        expect(modalFilter).toContain('blur(28px)');
        const modalShadow = await computed(page, '.modal-content', 'boxShadow');
        expect(modalShadow).toContain('inset');
        await page.evaluate(() => window.app.showToast('轻奢浮层验证', 'info'));
        await expect(page.locator('.toast').first()).toBeVisible();
        const toastFilter = await computed(page, '.toast', 'backdropFilter');
        expect(toastFilter).toContain('blur(28px)');
    });

    test('T10: 页面切换终态 transform 为 none，页面内 fixed 探针不偏移', async ({ page }) => {
        await boot(page);
        await expect(page.locator('.page.active')).toBeVisible();
        await awaitPageEnterSettled(page);
        const pageTransform = await computed(page, '.page.active', 'transform');
        expect(pageTransform).toBe('none');
        // 探针：页面内注入 fixed 元素，应相对视口定位（偏移 0,0）。
        const probeOffset = await page.evaluate(() => {
            const page_ = document.querySelector('.page.active');
            const probe = document.createElement('div');
            probe.style.cssText = 'position:fixed;top:0;left:0;width:0;height:0;pointer-events:none;';
            page_.appendChild(probe);
            const rect = probe.getBoundingClientRect();
            probe.remove();
            return { x: rect.x, y: rect.y };
        });
        expect(probeOffset.x).toBe(0);
        expect(probeOffset.y).toBe(0);
    });

    test('T11: .help-tip 气泡在亮色下相对视口定位（与暗色一致）', async ({ page }) => {
        const tipRects = {};
        for (const scheme of ['light', 'dark']) {
            await page.emulateMedia({ colorScheme: scheme });
            await page.addInitScript(s => {
                localStorage.setItem('glados_appearance', JSON.stringify({
                    version: 2, colorScheme: s, minimalAppearance: false, luxuryLevel: 'standard'
                }));
            }, scheme);
            await installApiFixtures(page);
            await page.goto('/#models');
            await expect(page.locator('#themeToggle')).toBeVisible();
            // help-tip 的 ? 徽标在部分视口下会被判为不可见，这里只要求挂载完成。
            await expect(page.locator('.help-tip').first()).toBeAttached();
            await expect(page.locator('#page-models.page.active')).toBeVisible();
            await awaitPageEnterSettled(page);
            const transform = await computed(page, '.page.active', 'transform');
            expect(transform).toBe('none');
            tipRects[scheme] = await page.evaluate(() => {
                // 在 .help-tip 内注入 fixed 标记：与 ::after 气泡同包含块。
                // 标记回到视口原点 ⇔ 气泡定位不偏移。
                const tip = document.querySelector('.help-tip');
                const marker = document.createElement('div');
                marker.style.cssText = 'position:fixed;top:0;left:0;width:0;height:0;pointer-events:none;';
                tip.appendChild(marker);
                const rect = marker.getBoundingClientRect();
                marker.remove();
                return { x: rect.x, y: rect.y };
            });
        }
        // 玻璃容器的 backdrop-filter 本身就是 fixed 后代的包含块（亮暗皆然，既有行为），
        // 要防的回归是亮色 .page 的持久 transform 额外叠加页面原点偏移：
        // 修复后亮色与暗色的气泡包含块偏移必须完全一致。
        expect(tipRects.light).toEqual(tipRects.dark);
    });
});

test.describe('效果强度开关', () => {
    test('T7: 仅「亮色 + 非极简」显示，其余三态隐藏', async ({ page }) => {
        await boot(page, { config: { version: 2, colorScheme: 'light', minimalAppearance: false, luxuryLevel: 'standard' } });
        await page.locator('#themeToggle').click();
        await expect(page.locator('#appearanceLuxurySetting')).toBeVisible();

        // 切到暗色 → 隐藏
        await page.locator('[data-appearance-scheme="dark"]').click();
        await expect(page.locator('#appearanceLuxurySetting')).toBeHidden();
        // 切回亮色 + 开极简 → 隐藏
        await page.locator('[data-appearance-scheme="light"]').click();
        await page.locator('#minimalAppearanceToggle').check();
        await expect(page.locator('#appearanceLuxurySetting')).toBeHidden();
        // 关极简 → 恢复显示
        await page.locator('#minimalAppearanceToggle').uncheck();
        await expect(page.locator('#appearanceLuxurySetting')).toBeVisible();
    });

    test('T8: 三档切换立即生效（data-luxury-level）并持久化', async ({ page }) => {
        await boot(page);
        await page.locator('#themeToggle').click();
        await page.locator('.appearance-luxury-option[data-luxury-level="opulent"]').click();
        await expect(page.locator('html')).toHaveAttribute('data-luxury-level', 'opulent');
        await expect(page.locator('body')).toHaveAttribute('data-luxury-level', 'opulent');
        expect(await page.evaluate(() => JSON.parse(localStorage.getItem('glados_appearance')).luxuryLevel))
            .toBe('opulent');
        await expect(page.locator('.appearance-luxury-option[data-luxury-level="opulent"]')).toHaveAttribute('aria-checked', 'true');

        // 持久化链路：以已保存配置冷启动，首屏（bootstrap + 运行时）都应恢复 opulent。
        await page.addInitScript(() => {
            localStorage.setItem('glados_appearance', JSON.stringify({
                version: 2, colorScheme: 'light', minimalAppearance: false, luxuryLevel: 'opulent'
            }));
        });
        await page.reload();
        await expect(page.locator('html')).toHaveAttribute('data-luxury-level', 'opulent');
        await page.locator('#themeToggle').click();
        await page.locator('.appearance-luxury-option[data-luxury-level="restrained"]').click();
        await expect(page.locator('html')).toHaveAttribute('data-luxury-level', 'restrained');
    });

    test('T9: 旧配置缺 luxuryLevel 时按 standard 兼容', async ({ page }) => {
        await boot(page, { config: { version: 2, colorScheme: 'light', minimalAppearance: false } });
        await expect(page.locator('html')).toHaveAttribute('data-luxury-level', 'standard');
        // 非法值同样落到 standard，不报错
        await page.evaluate(() => {
            localStorage.setItem('glados_appearance', JSON.stringify({
                version: 2, colorScheme: 'light', minimalAppearance: false, luxuryLevel: 'bogus'
            }));
        });
        await page.reload();
        await expect(page.locator('html')).toHaveAttribute('data-luxury-level', 'standard');
    });

    test('T12: 三档的材质和节奏变量可辨且按文档值生效', async ({ page }) => {
        await boot(page, {
            config: { version: 2, colorScheme: 'light', minimalAppearance: false, luxuryLevel: 'standard' },
            viewport: { width: 1440, height: 900 }
        });

        const readLevel = () => page.evaluate(() => {
            const bodyStyle = getComputedStyle(document.body);
            const pageStyle = getComputedStyle(document.querySelector('.page.active'));
            const card = document.querySelector('.page-header, .card, .agent-card, .provider-card');
            return {
                level: document.documentElement.dataset.luxuryLevel,
                blur: bodyStyle.getPropertyValue('--light-glass-blur').trim(),
                floatBlur: bodyStyle.getPropertyValue('--light-glass-float-blur').trim(),
                saturate: bodyStyle.getPropertyValue('--light-glass-saturate').trim(),
                cinema: bodyStyle.getPropertyValue('--lux-dur-cinema').trim(),
                shimmer: bodyStyle.getPropertyValue('--lux-shimmer-duration').trim(),
                stagger: bodyStyle.getPropertyValue('--lux-stagger-step').trim(),
                pageAnimationDuration: pageStyle.animationDuration,
                cardShadow: card ? getComputedStyle(card).boxShadow : '',
                // 表面透明度：三档的肉眼可辨性主要靠它拉开（越华丽越透）
                surfaceNav: bodyStyle.getPropertyValue('--lux-surface-nav').trim(),
                surfaceCard: bodyStyle.getPropertyValue('--lux-surface-card').trim(),
                surfaceRead: bodyStyle.getPropertyValue('--lux-surface-read').trim()
            };
        });

        // 从 rgba(...) 里取 alpha，便于比较透明度大小
        const alphaOf = (rgba) => parseFloat(rgba.split(',').pop());

        const standard = await readLevel();
        expect(standard).toMatchObject({
            level: 'standard', blur: '20px', floatBlur: '28px', saturate: '1.15',
            cinema: '640ms', shimmer: '600ms', stagger: '40ms', pageAnimationDuration: '0.64s'
        });

        await page.evaluate(() => window.app.setLuxuryLevel('opulent'));
        const opulent = await readLevel();
        expect(opulent).toMatchObject({
            level: 'opulent', blur: '28px', floatBlur: '36px', saturate: '1.22',
            cinema: '800ms', shimmer: '800ms', stagger: '55ms', pageAnimationDuration: '0.8s'
        });
        expect(opulent.cardShadow).toContain('0px 0px 24px 0px inset');
        expect(opulent.cardShadow).not.toBe(standard.cardShadow);

        await page.evaluate(() => window.app.setLuxuryLevel('restrained'));
        const restrained = await readLevel();
        expect(restrained).toMatchObject({
            level: 'restrained', blur: '16px', floatBlur: '22px', saturate: '1.08',
            cinema: '480ms', shimmer: '0ms', pageAnimationDuration: '0.48s'
        });

        // 表面透明度必须单调可辨：克制（最实）> 标准 > 华丽（最透）。
        // 这是三档肉眼可辨的关键——仅靠模糊/阴影差异太小（实测 <3%）。
        const order = [
            { name: '克制', lv: restrained }, { name: '标准', lv: standard }, { name: '华丽', lv: opulent }
        ];
        for (const key of ['surfaceNav', 'surfaceCard', 'surfaceRead']) {
            const vals = order.map(o => alphaOf(o.lv[key]));
            expect(vals[0], `${key}: 克制应比标准更实`).toBeGreaterThan(vals[1]);
            expect(vals[1], `${key}: 标准应比华丽更实`).toBeGreaterThan(vals[2]);
            // 相邻档差异需足够大，否则肉眼难辨
            expect(vals[0] - vals[1], `${key}: 克制与标准差异过小`).toBeGreaterThan(0.08);
            expect(vals[1] - vals[2], `${key}: 标准与华丽差异过小`).toBeGreaterThan(0.08);
        }
    });

    test('T13: 亮色轻奢 CSS 不含彩色光效或不透明表面特例', async ({ page }) => {
        const response = await page.request.get('/css/light-luxury.css');
        expect(response.status()).toBe(200);
        const css = await response.text();
        for (const forbidden of [
            'rgba(124, 58, 237', 'rgba(192, 132, 252', 'rgba(56, 189, 248',
            'rgba(251, 146, 60', 'rgba(14, 165, 233', 'rgba(239, 246, 255',
            'rgba(224, 231, 255', 'rgba(255, 245, 250', 'rgba(255, 248, 245',
            'rgba(99, 102, 241', '#f8f9fc', 'luxury-border-flow'
        ]) {
            expect(css).not.toContain(forbidden);
        }
        expect(css).toContain('--lux-accent');
        expect(css).toContain('background: var(--lux-atmosphere-layer)');
    });
});

test.describe('轻奢增强隔离', () => {
    test('T3: 暗色下无轻奢玻璃与档位动效', async ({ page }) => {
        await page.emulateMedia({ colorScheme: 'dark' });
        await page.addInitScript(() => {
            localStorage.setItem('glados_appearance', JSON.stringify({
                version: 2, colorScheme: 'dark', minimalAppearance: false, luxuryLevel: 'opulent'
            }));
        });
        await installApiFixtures(page);
        await page.goto('/');
        await expect(page.locator('body')).toHaveClass(/dark-theme/);
        await awaitPageEnterSettled(page);
        // 轻奢专属装饰不进入暗色：流光伪元素与页面入场动画均不存在。
        const navFlowContent = await page.evaluate(() =>
            getComputedStyle(document.querySelector('.nav-item.active'), '::after').content);
        expect(navFlowContent).toBe('none');
        expect(await computed(page, '.page.active', 'transform')).toBe('none');
        expect(await computed(page, '.page.active', 'animationName')).toBe('none');
    });

    test('T4: 极简下无轻奢玻璃与档位动效', async ({ page }) => {
        await boot(page, { config: { version: 2, colorScheme: 'light', minimalAppearance: true, luxuryLevel: 'opulent' } });
        await expect(page.locator('body')).toHaveClass(/minimal-mode/);
        expect(await computed(page, '.page-header', 'backdropFilter')).toBe('none');
    });

    test('T5: 移动端（375px）亮色仅保留既有淡入，无新增浮层材质', async ({ page }) => {
        await boot(page, {
            config: { version: 2, colorScheme: 'light', minimalAppearance: false, luxuryLevel: 'standard' },
            viewport: { width: 375, height: 667 }
        });
        await expect(page.locator('.page.active')).toBeVisible();
        const pageAnimation = await computed(page, '.page.active', 'animationName');
        expect(pageAnimation).toBe('luxury-page-fade-in');
        // 新增的 L2 浮层材质（blur 28px 档）不进入移动端，浮层维持既有 blur(10px)。
        const modalFilter = await computed(page, '.modal-content', 'backdropFilter');
        expect(modalFilter).toContain('blur(10px)');
        expect(modalFilter).not.toContain('28px');
        // 既有 L1 玻璃（改动前就存在）保持不变
        expect(await computed(page, '.page-header', 'backdropFilter')).toContain('blur');
        expect(await page.evaluate(() => {
            const probe = document.createElement('div');
            probe.className = 'card';
            document.body.appendChild(probe);
            const content = getComputedStyle(probe, '::after').content;
            probe.remove();
            return content;
        })).toBe('none');
    });

    test('T6: prefers-reduced-motion 下动效全部关闭、材质保留', async ({ page }) => {
        await page.emulateMedia({ colorScheme: 'light', reducedMotion: 'reduce' });
        await page.addInitScript(() => {
            localStorage.setItem('glados_appearance', JSON.stringify({
                version: 2, colorScheme: 'light', minimalAppearance: false, luxuryLevel: 'opulent'
            }));
        });
        await installApiFixtures(page);
        await page.goto('/');
        await expect(page.locator('#themeToggle')).toBeVisible();
        await expect(page.locator('.page.active')).toBeVisible();
        expect(await computed(page, '.page.active', 'animationName')).toBe('none');
        const atmosphereAnimation = await page.evaluate(() =>
            getComputedStyle(document.body, '::before').animationName);
        expect(atmosphereAnimation).toBe('none');
        // 材质保留
        expect(await computed(page, '.page-header', 'backdropFilter')).toContain('blur');
    });
});
