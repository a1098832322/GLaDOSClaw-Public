const { test, expect } = require('@playwright/test');
const { installApiFixtures } = require('./support/console-api-fixtures');

const CHANNELS = [{
    name: 'qqbot',
    pluginId: 'qqbot-plugin',
    enabled: true,
    running: true,
    meta: { label: 'QQ Bot' }
}];

const PAIRINGS = {
    channel: 'qqbot',
    pairings: [{
        channelUserId: '0FD24B3EE63E9E7AA38E4CF4C9FFE381',
        status: 'approved',
        createdAt: '2026-09-11T09:38:12Z',
        expiresAt: '2026-09-12T09:38:12Z'
    }, {
        channelUserId: 'pending-user-with-a-long-identifier-for-layout-check',
        status: 'pending',
        createdAt: '2026-09-11T10:00:00Z',
        expiresAt: '2026-09-12T10:00:00Z'
    }]
};

async function openPairingManager(page, theme = 'light') {
    await page.addInitScript(value => localStorage.setItem('glados_theme', value), theme);
    await installApiFixtures(page, {
        '/api/channels': CHANNELS,
        '/api/channels/qqbot/pairing': PAIRINGS
    });
    await page.goto('/');
    await page.evaluate(() => { window.location.hash = '#channels'; });
    await expect(page.locator('#channelsGrid')).toBeVisible();
    await page.getByRole('button', { name: '配对管理' }).click();
    await expect(page.locator('#modal')).toHaveClass(/active/);
    await expect(page.locator('.pairing-manager')).toBeVisible();
}

test('desktop pairing manager has enough room for controls and table', async ({ page }) => {
    test.setTimeout(60_000);
    for (const viewport of [
        { label: '1080p', width: 1920, height: 1080 },
        { label: '2K', width: 2560, height: 1440 },
        { label: '4K', width: 3840, height: 2160 }
    ]) {
        await page.setViewportSize(viewport);
        await openPairingManager(page, 'dark');

        const layout = await page.locator('#modal .modal-content').evaluate(content => {
            const body = content.querySelector('.pairing-modal-body');
            const tableWrap = content.querySelector('.pairing-table-wrap');
            const table = content.querySelector('.pairing-table');
            return {
                modalWidth: content.getBoundingClientRect().width,
                modalHeight: content.getBoundingClientRect().height,
                bodyWidth: body.getBoundingClientRect().width,
                tableWidth: tableWrap.getBoundingClientRect().width,
                tableRectWidth: table.getBoundingClientRect().width,
                tableScrollWidth: tableWrap.scrollWidth,
                documentScrollWidth: document.documentElement.scrollWidth
            };
        });

        expect(layout.modalWidth, `${viewport.label} 弹窗应有足够宽度`).toBeGreaterThan(900);
        expect(layout.modalHeight, `${viewport.label} 弹窗不应超出视口`).toBeLessThan(viewport.height);
        expect(layout.tableRectWidth, `${viewport.label} 表格不应超出容器`).toBeLessThanOrEqual(layout.tableWidth + 1);
        expect(layout.documentScrollWidth, `${viewport.label} 页面不应横向溢出`).toBeLessThanOrEqual(viewport.width);
    }
});

test('mobile pairing manager keeps overflow inside the table region', async ({ page }) => {
    await page.setViewportSize({ width: 390, height: 844 });
    await openPairingManager(page);

    const layout = await page.locator('#modal .modal-content').evaluate(content => {
        const body = content.querySelector('.pairing-modal-body');
        const tableWrap = content.querySelector('.pairing-table-wrap');
        return {
            modalWidth: content.getBoundingClientRect().width,
            bodyWidth: body.getBoundingClientRect().width,
            tableWidth: tableWrap.getBoundingClientRect().width,
            tableScrollWidth: tableWrap.scrollWidth,
            documentScrollWidth: document.documentElement.scrollWidth
        };
    });

    expect(layout.modalWidth).toBeLessThanOrEqual(390);
    expect(layout.bodyWidth).toBeLessThanOrEqual(390);
    expect(layout.tableScrollWidth).toBeGreaterThan(layout.tableWidth);
    expect(layout.documentScrollWidth).toBeLessThanOrEqual(390);
});
