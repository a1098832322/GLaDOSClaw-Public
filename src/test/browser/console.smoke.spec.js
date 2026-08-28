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
