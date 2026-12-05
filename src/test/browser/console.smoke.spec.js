const { test, expect } = require('@playwright/test');

test('console loads its chat shell and attachment controls', async ({ page }) => {
    await page.route('**/api/auth/check', route => route.fulfill({
        status: 200,
        contentType: 'application/json',
        body: JSON.stringify({ authenticated: false })
    }));

    await page.goto('/');
    await expect(page).toHaveTitle('GLaDOS Console');
    await expect(page.locator('#chatInput')).toBeVisible();
    await expect(page.locator('#uploadBtn')).toBeVisible();
    await expect(page.locator('#imageUpload')).toHaveCount(1);
});

test('mobile console keeps navigation, history and outline reachable through drawers', async ({ page }) => {
    await page.setViewportSize({ width: 375, height: 800 });
    await page.route('**/api/auth/check', route => route.fulfill({
        status: 200,
        contentType: 'application/json',
        body: JSON.stringify({ authenticated: false })
    }));

    await page.goto('/');
    await expect(page.locator('#navToggle')).toBeVisible();
    await page.locator('#navToggle').click();
    await expect(page.locator('#mainSidebar')).toHaveClass(/is-open/);
    await expect(page.locator('#navDrawerBackdrop')).not.toHaveAttribute('hidden');

    await page.locator('#navDrawerBackdrop').click({ position: { x: 350, y: 400 } });
    await page.locator('#chatHistoryToggle').click();
    await expect(page.locator('#chatSidebar')).toHaveClass(/is-open/);
    await page.locator('#chatDrawerBackdrop').click({ position: { x: 350, y: 400 } });
    await page.locator('#chatOutlineToggle').click();
    await expect(page.locator('#chatTurnOutline')).toHaveClass(/is-mobile-open/);
    expect(await page.evaluate(() => document.documentElement.scrollWidth <= window.innerWidth)).toBeTruthy();
});

test('failed page load can recover with an in-page retry', async ({ page }) => {
    let attempts = 0;
    await page.route('**/api/auth/check', route => route.fulfill({
        status: 200,
        contentType: 'application/json',
        body: JSON.stringify({ authenticated: false })
    }));
    await page.route('**/partials/chat.html', route => {
        attempts += 1;
        if (attempts === 1) {
            return route.fulfill({ status: 503, body: 'temporary failure' });
        }
        return route.continue();
    });

    await page.goto('/');
    await expect(page.locator('.page-state-error')).toBeVisible();
    await page.locator('[data-app-action="retry-page"]').click();
    await expect(page.locator('#chatInput')).toBeVisible();
});
