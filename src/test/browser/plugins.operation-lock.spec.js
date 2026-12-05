const { test, expect } = require('@playwright/test');
const { installApiFixtures } = require('./support/console-api-fixtures');

/**
 * 插件副作用操作串行化与“结果未知”处理（SAFE-03 / UX-01）。
 *
 * 修复前 togglePlugin/reloadPlugin/deleteLocalPlugin 不像 scanPlugins 那样
 * 设置操作中禁用，重复点击与相反操作会并发打到后端；网络中断时既不断言成功
 * 也不查询真实状态。这里锁定修复后的契约。
 */

/** 已启用插件：行内按钮为「禁用 / 重载 / 删除」。 */
const PLUGIN_ENABLED = {
    id: 'demo-plugin',
    name: '示例插件',
    version: '1.0.0',
    type: 'utility',
    state: 'enabled',
    active: true,
    bridged: false,
    description: '用于测试的插件'
};

/** 已禁用插件：行内按钮为「启用 / 删除」。 */
const PLUGIN_DISABLED = Object.assign({}, PLUGIN_ENABLED, { state: 'disabled', active: false });

async function bootPlugins(page, plugin = PLUGIN_ENABLED, overrides = {}) {
    await page.addInitScript(() => {
        try { localStorage.setItem('glados_theme', 'light'); } catch (_) { /* 忽略 */ }
    });
    await installApiFixtures(page, Object.assign({
        '/api/plugins': { nodeAvailable: true, plugins: [plugin] }
    }, overrides));
    await page.goto('/');
    await expect(page.locator('#themeToggle')).toBeVisible();
    await page.evaluate(() => window.app.navigateTo('plugins'));
    await expect(page.locator('[data-plugin-row="demo-plugin"]')).toBeVisible();
}

/** 统计 /api/plugins 列表请求次数；必须在导航前挂上才不漏计。 */
function countListRequests(page) {
    const state = { count: 0 };
    page.on('request', request => {
        if (request.method() === 'GET'
            && new URL(request.url()).pathname === '/api/plugins') {
            state.count += 1;
        }
    });
    return state;
}

test.describe('插件操作串行化', () => {
    test('双击启用只发出一次请求，操作中该行按钮不可点', async ({ page }) => {
        let requests = 0;
        await bootPlugins(page, PLUGIN_DISABLED);
        await page.route('**/api/plugins/demo-plugin/enable', async route => {
            requests += 1;
            await new Promise(resolve => setTimeout(resolve, 300));
            return route.fulfill({
                status: 200,
                contentType: 'application/json',
                body: JSON.stringify({ success: true, message: '插件已启用' })
            });
        });

        const row = page.locator('[data-plugin-row="demo-plugin"]');
        const enableButton = row.getByRole('button', { name: '启用' });
        await enableButton.click();

        // 操作进行中：按钮被禁用，第二次点击不会发请求
        await expect(enableButton).toBeDisabled();
        await page.evaluate(() => window.app.togglePlugin('demo-plugin', true));
        // 状态等待首次操作完成（按钮恢复），期间锁定的第二次调用不得产生请求。
        await expect(enableButton).toBeEnabled();

        expect(requests, '重复点击不得重复提交').toBe(1);
        await expect(enableButton).toBeEnabled();
    });

    test('相反操作不会并发执行，后端不会被同时调用', async ({ page }) => {
        const order = [];
        await bootPlugins(page, PLUGIN_ENABLED);
        await page.route('**/api/plugins/demo-plugin/disable', async route => {
            order.push('disable-start');
            await new Promise(resolve => setTimeout(resolve, 250));
            order.push('disable-end');
            return route.fulfill({
                status: 200,
                contentType: 'application/json',
                body: JSON.stringify({ success: true, message: '插件已禁用' })
            });
        });
        await page.route('**/api/plugins/demo-plugin/reload', async route => {
            order.push('reload-start');
            await new Promise(resolve => setTimeout(resolve, 50));
            order.push('reload-end');
            return route.fulfill({
                status: 200,
                contentType: 'application/json',
                body: JSON.stringify({ success: true, message: '插件已重载' })
            });
        });

        await page.locator('[data-plugin-row="demo-plugin"]').getByRole('button', { name: '禁用' }).click();
        // 禁用还没回来时发起重载：应被操作锁忽略，不能出现 disable 与 reload 交错
        await page.evaluate(() => window.app.reloadPlugin('demo-plugin'));

        // 状态等待禁用操作结束；被锁忽略的重载不得出现在事件序列里。
        await expect.poll(() => order.join(','), { timeout: 3_000 })
            .toBe('disable-start,disable-end');
    });

    test('后端返回 409 时提示已有操作在进行并刷新列表', async ({ page }) => {
        const listRequests = countListRequests(page);
        await bootPlugins(page, PLUGIN_DISABLED);
        const before = listRequests.count;
        await page.route('**/api/plugins/demo-plugin/enable', route => route.fulfill({
            status: 409,
            contentType: 'application/json',
            body: JSON.stringify({ error: '该插件有操作正在进行，请稍后重试' })
        }));

        await page.locator('[data-plugin-row="demo-plugin"]').getByRole('button', { name: '启用' }).click();

        await expect(page.locator('#toastContainer')).toContainText('该插件有操作正在进行');
        // 冲突后必须重新查询真实状态，而不是停留在猜测的界面状态
        await expect.poll(() => listRequests.count, { timeout: 5000 }).toBeGreaterThan(before);
    });
});

test.describe('插件操作结果未知', () => {
    test('网络中断时不显示成功，改为提示结果未知并重新查询', async ({ page }) => {
        const listRequests = countListRequests(page);
        await bootPlugins(page, PLUGIN_DISABLED);
        const before = listRequests.count;
        await page.route('**/api/plugins/demo-plugin/enable', route => route.abort('failed'));

        await page.locator('[data-plugin-row="demo-plugin"]').getByRole('button', { name: '启用' }).click();

        const toasts = page.locator('#toastContainer');
        await expect(toasts).toContainText('结果未知');
        await expect(toasts).not.toContainText('插件已启用');
        await expect.poll(() => listRequests.count, { timeout: 5000 }).toBeGreaterThan(before);
    });

    test('操作失败时该行按钮恢复可点，不会永久卡在忙碌态', async ({ page }) => {
        await bootPlugins(page, PLUGIN_DISABLED);
        await page.route('**/api/plugins/demo-plugin/enable', route => route.fulfill({
            status: 500,
            contentType: 'application/json',
            body: JSON.stringify({ error: '启用失败' })
        }));

        const row = page.locator('[data-plugin-row="demo-plugin"]');
        const enableButton = row.getByRole('button', { name: '启用' });
        await enableButton.click();

        await expect(page.locator('#toastContainer')).toContainText('启用失败');
        await expect(enableButton).toBeEnabled();
        await expect(enableButton).not.toHaveAttribute('aria-busy', 'true');
    });
});
