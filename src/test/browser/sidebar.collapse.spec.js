const { test, expect } = require('@playwright/test');
const { installApiFixtures } = require('./support/console-api-fixtures');

/**
 * 桌面端导航「隐藏 / 展开」的回归测试。
 *
 * 需求：gateway 模式下左侧菜单树不应常驻占用屏幕宽度。
 * 契约：
 * - 桌面端（≥1024px）侧栏 logo 行有 « 收起入口，收起后侧栏移出视野、
 *   内容区不再为导航让位（--sidebar-gutter 归零）；
 * - 展开入口是页头 ☰，收起态才显示，保证默认页头几何不变；
 * - 收起偏好写入 localStorage，重载后首屏即为收起态；
 * - 窄屏（≤1023px）仍是覆盖式抽屉，收起按钮隐藏，抽屉行为不变。
 */

async function bootConsole(page, initStorage = {}) {
    await page.addInitScript(storage => {
        for (const [key, value] of Object.entries(storage)) {
            try { localStorage.setItem(key, value); } catch (_) { /* 忽略 */ }
        }
    }, Object.assign({ glados_theme: 'light' }, initStorage));
    await installApiFixtures(page);
    await page.goto('/');
    await expect(page.locator('#mainSidebar')).toBeAttached();
}

/** 内容区左边界（即导航为正文预留的宽度）。过渡期间取不到稳定值，用轮询等它停稳。 */
async function contentOffset(page) {
    return page.evaluate(() => parseFloat(getComputedStyle(document.querySelector('.main-content')).marginLeft));
}

async function sidebarRight(page) {
    return page.evaluate(() => {
        const rect = document.getElementById('mainSidebar').getBoundingClientRect();
        return rect.right;
    });
}

test.describe('桌面端导航隐藏/展开', () => {
    test.use({ viewport: { width: 1280, height: 900 } });

    test('收起后内容区不再让位，页头 ☰ 可原地展开', async ({ page }) => {
        await bootConsole(page);
        await expect(page.locator('#sidebarHideBtn')).toBeVisible();
        // 默认展开：导航常驻在视口内，内容区让出导航宽度。
        expect(await contentOffset(page)).toBeCloseTo(260, 0);
        expect(await sidebarRight(page)).toBeGreaterThan(0);
        // 展开态页头 ☰ 不出现，默认页头几何与既有布局一致。
        await expect(page.locator('#navToggle')).toBeHidden();

        await page.locator('#sidebarHideBtn').click();

        await expect(page.locator('html')).toHaveClass(/sidebar-collapsed/);
        await expect.poll(() => contentOffset(page)).toBe(0);
        // 侧栏整体移出视野（不是压成 0 宽），并退出 Tab 序列。
        await expect.poll(() => sidebarRight(page)).toBeLessThanOrEqual(0);
        await expect(page.locator('#mainSidebar')).toHaveAttribute('aria-hidden', 'true');
        await expect(page.locator('#mainSidebar')).toHaveAttribute('inert', '');
        // 收起后 « 随之不可见，展开入口只剩页头 ☰。
        await expect(page.locator('#navToggle')).toBeVisible();
        await expect(page.locator('#navToggle')).toHaveAttribute('aria-expanded', 'false');

        await page.locator('#navToggle').click();

        await expect(page.locator('html')).not.toHaveClass(/sidebar-collapsed/);
        await expect.poll(() => contentOffset(page)).toBeCloseTo(260, 0);
        await expect(page.locator('#mainSidebar')).not.toHaveAttribute('inert', '');
        await expect(page.locator('#mainSidebar')).not.toHaveAttribute('aria-hidden', 'true');
        await expect(page.locator('#navToggle')).toBeHidden();
        // 展开后 ☰ 自身消失，焦点应落到侧栏内仍然可见的 «，不掉回 body。
        expect(await page.evaluate(() => document.activeElement && document.activeElement.id))
            .toBe('sidebarHideBtn');
    });

    test('收起偏好重载后保持，内容区首屏即不让位', async ({ page }) => {
        await bootConsole(page);
        await page.locator('#sidebarHideBtn').click();
        await expect(page.locator('html')).toHaveClass(/sidebar-collapsed/);
        expect(await page.evaluate(() => localStorage.getItem('glados_sidebar_collapsed'))).toBe('1');

        await page.reload();

        await expect(page.locator('html')).toHaveClass(/sidebar-collapsed/);
        // 展开入口在重载后仍然可达，不会把导航锁死在屏幕外。
        await expect(page.locator('#navToggle')).toBeVisible();
        expect(await contentOffset(page)).toBe(0);

        await page.locator('#navToggle').click();
        await expect(page.locator('html')).not.toHaveClass(/sidebar-collapsed/);
        expect(await page.evaluate(() => localStorage.getItem('glados_sidebar_collapsed'))).toBe('0');
    });

    test('收起态下点击导航项仍能切页，且不反向展开导航', async ({ page }) => {
        await bootConsole(page);
        await page.locator('#sidebarHideBtn').click();
        await expect(page.locator('html')).toHaveClass(/sidebar-collapsed/);

        // 收起后导航不可见，等价于用户从地址栏/页头进入；导航项点击语义不变。
        await page.evaluate(() => {
            const item = document.querySelector('.nav-item[data-page="cron"]');
            item.click();
        });
        await expect(page.locator('#page-cron')).toHaveClass(/active/);
        await expect(page.locator('html')).toHaveClass(/sidebar-collapsed/);
    });
});

test.describe('窄屏导航抽屉不受收起功能影响', () => {
    test.use({ viewport: { width: 375, height: 812 } });

    test('收起按钮隐藏，页头 ☰ 仍打开覆盖式抽屉', async ({ page }) => {
        await bootConsole(page);
        await expect(page.locator('#sidebarHideBtn')).toBeHidden();
        await expect(page.locator('#navToggle')).toBeVisible();

        await page.locator('#navToggle').click();
        await expect(page.locator('#mainSidebar')).toHaveClass(/is-open/);
        await expect(page.locator('#navDrawerBackdrop')).not.toHaveAttribute('hidden');
        // 窄屏不改变布局让位：内容区始终贴左。
        expect(await contentOffset(page)).toBe(0);

        await page.locator('#navDrawerBackdrop').click({ position: { x: 350, y: 400 } });
        await expect(page.locator('#mainSidebar')).not.toHaveClass(/is-open/);
        await expect(page.locator('#navDrawerBackdrop')).toHaveAttribute('hidden', '');
    });
});
