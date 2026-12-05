const { test, expect } = require('@playwright/test');

async function boot(page, config, systemColor = 'light') {
    await page.emulateMedia({ colorScheme: systemColor });
    await page.addInitScript(value => {
        if (value) localStorage.setItem('glados_appearance', JSON.stringify(value));
        else localStorage.removeItem('glados_appearance');
        localStorage.removeItem('glados_theme');
    }, config);
    await page.route('**/api/auth/check', route => route.fulfill({
        status: 200,
        contentType: 'application/json',
        body: JSON.stringify({ authenticated: false, authEnabled: false })
    }));
    await page.goto('/');
    await expect(page).toHaveTitle('GLaDOS Console');
    await expect(page.locator('#themeToggle')).toBeVisible();
}

test.describe('外观配置模型', () => {
    test('无历史配置默认跟随系统，并在首屏解析系统颜色', async ({ page }) => {
        await boot(page, null, 'dark');
        await expect(page.locator('html')).toHaveAttribute('data-color-scheme', 'dark');
        await expect(page.locator('html')).toHaveAttribute('data-minimal-appearance', 'false');
        await expect(page.locator('body')).toHaveClass(/dark-theme/);
        await expect(page.locator('body')).not.toHaveClass(/low-power/);
    });

    test('外观面板可切换配色和极简，立即保存且不刷新页面', async ({ page }) => {
        await boot(page, { version: 2, colorScheme: 'light', minimalAppearance: false });
        const pageLoadCount = await page.evaluate(() => performance.getEntriesByType('navigation').length);
        await page.locator('#themeToggle').click();
        await expect(page.locator('#appearancePanel')).toBeVisible();

        await page.locator('[data-appearance-scheme="dark"]').click();
        await expect(page.locator('html')).toHaveAttribute('data-color-scheme', 'dark');
        await page.locator('#minimalAppearanceToggle').check();
        await expect(page.locator('html')).toHaveClass(/minimal-mode/);
        await expect(page.locator('body')).toHaveClass(/low-power/);
        expect(await page.evaluate(() => JSON.parse(localStorage.getItem('glados_appearance')))).toEqual({
            version: 2, colorScheme: 'dark', minimalAppearance: true, luxuryLevel: 'standard'
        });
        expect(await page.evaluate(() => performance.getEntriesByType('navigation').length)).toBe(pageLoadCount);
    });

    test('system 配色实时跟随系统，固定配色不跟随系统变化', async ({ page }) => {
        await boot(page, { version: 2, colorScheme: 'system', minimalAppearance: true }, 'light');
        await expect(page.locator('html')).toHaveAttribute('data-color-scheme', 'light');
        await page.emulateMedia({ colorScheme: 'dark' });
        await expect(page.locator('html')).toHaveAttribute('data-color-scheme', 'dark');
        await expect(page.locator('html')).toHaveClass(/minimal-mode/);
        await page.locator('#themeToggle').click();
        await page.locator('[data-appearance-scheme="light"]').click();
        await page.emulateMedia({ colorScheme: 'dark' });
        await expect(page.locator('html')).toHaveAttribute('data-color-scheme', 'light');
        await expect(page.locator('[data-appearance-scheme="light"]')).toHaveAttribute('aria-checked', 'true');
    });

    test('旧主题偏好按兼容映射迁移，且刷新后不覆盖新配置', async ({ page }) => {
        await page.addInitScript(() => localStorage.setItem('glados_theme', 'minimal'));
        await page.emulateMedia({ colorScheme: 'dark' });
        await page.route('**/api/auth/check', route => route.fulfill({
            status: 200, contentType: 'application/json', body: JSON.stringify({ authenticated: false })
        }));
        await page.goto('/');
        await expect(page.locator('html')).toHaveAttribute('data-color-scheme', 'light');
        await expect(page.locator('html')).toHaveClass(/minimal-mode/);
        expect(await page.evaluate(() => JSON.parse(localStorage.getItem('glados_appearance')))).toEqual({
            version: 2, colorScheme: 'light', minimalAppearance: true, luxuryLevel: 'standard'
        });

        await page.reload();
        await expect(page.locator('html')).toHaveAttribute('data-color-scheme', 'light');
        await expect(page.locator('html')).toHaveClass(/minimal-mode/);
    });

    test('面板支持 Esc、外部点击关闭并将焦点交还入口', async ({ page }) => {
        await boot(page, { version: 2, colorScheme: 'system', minimalAppearance: false });
        const toggle = page.locator('#themeToggle');
        await toggle.click();
        await expect(page.locator('#appearancePanel')).toBeVisible();
        await page.keyboard.press('Escape');
        await expect(page.locator('#appearancePanel')).toBeHidden();
        await expect(toggle).toBeFocused();
        await toggle.click();
        await page.locator('#pageTitle').click();
        await expect(page.locator('#appearancePanel')).toBeHidden();
    });

    test('极简样式文件可以访问', async ({ page }) => {
        const response = await page.request.get('/css/minimal-mode.css');
        expect(response.status()).toBe(200);
    });
});
