const { test, expect } = require('@playwright/test');
const { installApiFixtures } = require('./support/console-api-fixtures');

/**
 * 工作空间并发读取与版本冲突（ARC-02 / UX-03 / SAFE-04）。
 *
 * 对应需求文档「可直接定位的重点问题」中 app-workspace.js:loadFile 一行：
 * 先点 A 再点 B 时 A 晚返回会覆盖 B。以及 UX-03 的保存冲突闭环：
 * 服务端 409 时必须保留草稿，且不能显示“已保存”。
 */

async function bootWorkspace(page, overrides = {}) {
    await page.addInitScript(() => {
        try { localStorage.setItem('glados_theme', 'light'); } catch (_) { /* 忽略 */ }
    });
    await installApiFixtures(page, overrides);
    await page.goto('/');
    await expect(page.locator('#themeToggle')).toBeVisible();
    await page.evaluate(() => window.app.navigateTo('workspace'));
    await expect(page.locator('#workspaceFiles .file-card').first()).toBeVisible();
}

const FILE_VERSIONS = {
    'A.md': 'version-a',
    'B.md': 'version-b'
};

/** 让 A 慢、B 快，用来验证晚到的旧响应不会覆盖新选择。 */
async function routeWithDelays(page, delays) {
    await page.route('**/api/workspace/files/*', async route => {
        const request = route.request();
        const name = decodeURIComponent(new URL(request.url()).pathname.split('/').pop());
        if (request.method() === 'PUT') {
            return route.fulfill({
                status: 200,
                contentType: 'application/json',
                body: JSON.stringify({ success: true, message: '已保存', version: 'new-version' })
            });
        }
        const delay = delays[name] || 0;
        if (delay) await new Promise(resolve => setTimeout(resolve, delay));
        return route.fulfill({
            status: 200,
            contentType: 'application/json',
            body: JSON.stringify({ name, content: `# ${name} 的内容`, version: FILE_VERSIONS[name] || 'v' })
        });
    });
}

test.describe('工作空间并发读取', () => {
    test('先点 A 再点 B 时，晚到的 A 响应不得覆盖 B', async ({ page }) => {
        await bootWorkspace(page, {
            '/api/workspace/files': [
                { name: 'A.md', size: 10, lastModified: Date.now() - 1000 },
                { name: 'B.md', size: 10, lastModified: Date.now() - 2000 }
            ]
        });
        // A 慢 500ms、B 快 50ms
        await routeWithDelays(page, { 'A.md': 500, 'B.md': 50 });

        await page.evaluate(() => { window.app.loadFile('A.md'); });
        await page.waitForTimeout(20);
        await page.evaluate(() => { window.app.loadFile('B.md'); });

        // 等 A 的晚到响应确实回来
        await page.waitForTimeout(700);

        await expect(page.locator('#editorFileName')).toHaveText('B.md');
        await expect(page.locator('#editorContent')).toHaveValue('# B.md 的内容');
        expect(await page.evaluate(() => window.app.currentEditingFile)).toBe('B.md');
        // 高亮与内容必须指向同一个文件，不能出现“高亮在 B、内容是 A”
        await expect(page.locator('.file-card.active')).toHaveAttribute('data-file', 'B.md');
    });

    test('切换页面后旧响应不更新已离开的页面，也不弹错误', async ({ page }) => {
        await bootWorkspace(page, {
            '/api/workspace/files': [{ name: 'A.md', size: 10, lastModified: Date.now() - 1000 }]
        });
        await routeWithDelays(page, { 'A.md': 800 });

        await page.evaluate(() => { window.app.loadFile('A.md'); });
        await page.waitForTimeout(20);
        await page.evaluate(() => window.app.navigateTo('cron'));
        await expect(page.locator('#page-cron')).toHaveClass(/active/);

        await page.waitForTimeout(1000);

        // 取消不是错误：不应出现“文件读取失败”这类提示
        await expect(page.locator('#toastContainer')).not.toContainText('文件读取失败');
    });
});

test.describe('保存版本冲突', () => {
    test('409 时保留草稿且不显示已保存，提供采用服务器版本与保留本地两条路径', async ({ page }) => {
        let putBodies = [];
        await bootWorkspace(page, {
            '/api/workspace/files': [{ name: 'A.md', size: 10, lastModified: Date.now() - 1000 }]
        });
        await page.route('**/api/workspace/files/A.md', async route => {
            const request = route.request();
            if (request.method() === 'PUT') {
                putBodies.push(JSON.parse(request.postData() || '{}'));
                return route.fulfill({
                    status: 409,
                    contentType: 'application/json',
                    body: JSON.stringify({
                        error: '文件已被其他会话修改，本地内容未保存',
                        conflict: true,
                        currentVersion: 'server-version'
                    })
                });
            }
            return route.fulfill({
                status: 200,
                contentType: 'application/json',
                body: JSON.stringify({ name: 'A.md', content: '# A.md 的内容', version: 'version-a' })
            });
        });

        await page.locator('.file-card').first().click();
        await expect(page.locator('#editorContent')).toHaveValue('# A.md 的内容');
        await page.locator('#editorContent').fill('本地草稿内容');
        await page.locator('#saveFileBtn').click();

        // 冲突对话框出现，且第一次请求确实带了读取时拿到的 baseVersion
        const dialog = page.locator('.modal.active', { hasText: '文件已被其他会话修改' });
        await expect(dialog).toBeVisible();
        expect(putBodies[0].baseVersion).toBe('version-a');

        // 关掉对话框（走“保留本地并覆盖”以外的分支）后草稿仍在
        await page.keyboard.press('Escape');
        await expect(page.locator('#editorContent')).toHaveValue('本地草稿内容');
        await expect(page.locator('#workspaceSaveStatus')).not.toHaveText('已保存');
        expect(await page.evaluate(() => window.app.hasUnsavedChanges())).toBeTruthy();
    });

    test('采用服务器版本会重新读取并放弃本地草稿', async ({ page }) => {
        await bootWorkspace(page, {
            '/api/workspace/files': [{ name: 'A.md', size: 10, lastModified: Date.now() - 1000 }]
        });
        let reads = 0;
        await page.route('**/api/workspace/files/A.md', async route => {
            const request = route.request();
            if (request.method() === 'PUT') {
                return route.fulfill({
                    status: 409,
                    contentType: 'application/json',
                    body: JSON.stringify({ error: '冲突', conflict: true, currentVersion: 'server-version' })
                });
            }
            reads += 1;
            const content = reads === 1 ? '# A.md 的内容' : '# 服务器上的新内容';
            return route.fulfill({
                status: 200,
                contentType: 'application/json',
                body: JSON.stringify({ name: 'A.md', content, version: 'version-' + reads })
            });
        });

        await page.locator('.file-card').first().click();
        await page.locator('#editorContent').fill('本地草稿内容');
        await page.locator('#saveFileBtn').click();

        const dialog = page.locator('.modal.active', { hasText: '文件已被其他会话修改' });
        await expect(dialog).toBeVisible();
        await dialog.locator('#modalConfirm').click();

        await expect(page.locator('#editorContent')).toHaveValue('# 服务器上的新内容');
        expect(await page.evaluate(() => window.app.hasUnsavedChanges())).toBeFalsy();
    });

    test('保留本地并覆盖时不带 baseVersion 重发', async ({ page }) => {
        let putBodies = [];
        await bootWorkspace(page, {
            '/api/workspace/files': [{ name: 'A.md', size: 10, lastModified: Date.now() - 1000 }]
        });
        await page.route('**/api/workspace/files/A.md', async route => {
            const request = route.request();
            if (request.method() === 'PUT') {
                const body = JSON.parse(request.postData() || '{}');
                putBodies.push(body);
                if (putBodies.length === 1) {
                    return route.fulfill({
                        status: 409,
                        contentType: 'application/json',
                        body: JSON.stringify({ error: '冲突', conflict: true, currentVersion: 'server-version' })
                    });
                }
                return route.fulfill({
                    status: 200,
                    contentType: 'application/json',
                    body: JSON.stringify({ success: true, message: '已保存', version: 'forced-version' })
                });
            }
            return route.fulfill({
                status: 200,
                contentType: 'application/json',
                body: JSON.stringify({ name: 'A.md', content: '# A.md 的内容', version: 'version-a' })
            });
        });

        await page.locator('.file-card').first().click();
        await page.locator('#editorContent').fill('本地草稿内容');
        await page.locator('#saveFileBtn').click();

        const dialog = page.locator('.modal.active', { hasText: '文件已被其他会话修改' });
        await expect(dialog).toBeVisible();
        await dialog.locator('#modalCancel').click();

        await expect.poll(() => putBodies.length).toBe(2);
        // 第一次带版本、第二次是用户知情的强制覆盖
        expect(putBodies[0].baseVersion).toBe('version-a');
        expect(putBodies[1].baseVersion).toBeUndefined();
        expect(putBodies[1].content).toBe('本地草稿内容');
        expect(await page.evaluate(() => window.app.hasUnsavedChanges())).toBeFalsy();
    });
});
