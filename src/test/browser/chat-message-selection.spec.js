const { test, expect } = require('@playwright/test');
const fs = require('node:fs/promises');
const { installApiFixtures } = require('./support/console-api-fixtures');

const SESSION_KEY = 'web:message-selection-test';
const INITIAL_HISTORY = [
    { role: 'user', messageId: 'user-1', createdAt: 1761450000000, content: '第一个问题：请检查这段方案。' },
    { role: 'assistant', messageId: 'assistant-1', createdAt: 1761450001000, content: '我先检查一下。' },
    { role: 'tool', messageId: 'tool-1', createdAt: 1761450002000, content: '内部工具执行结果' },
    { role: 'assistant', messageId: 'assistant-2', createdAt: 1761450003000, content: '检查完成，方案可以继续。' },
    { role: 'user', messageId: 'user-2', createdAt: 1761450004000, content: '后续问题：如何分享选中的内容？' }
];

async function installMessageSelectionFixture(page, history, deleteRequests = [], beforeNavigate = async () => {}) {
    await page.context().addInitScript(key => {
        try {
            localStorage.setItem('glados_chat_session', key);
            localStorage.setItem('glados_theme', 'light');
            localStorage.setItem('glados_embedded_guide_v1', JSON.stringify({
                owner: { enabled: false, dismissed: true, hasChoice: true }
            }));
        } catch (_) { /* test fixture */ }
        window.__printCalled = false;
        window.print = () => { window.__printCalled = true; };
    }, SESSION_KEY);
    await installApiFixtures(page, {
        '/api/sessions': [{
            key: SESSION_KEY, firstMessage: '第一个问题', messageCount: history.length,
            starred: false, pinned: false, preferenceConfigured: true,
            metadata: { title: '消息选择测试' }
        }]
    });
    await page.route('**/api/sessions/**', async route => {
        const method = route.request().method();
        const path = decodeURIComponent(new URL(route.request().url()).pathname);
        const prefix = '/api/sessions/';
        if (!path.startsWith(prefix)) return route.fallback();
        const rest = path.slice(prefix.length);
        if (method === 'GET' && rest === SESSION_KEY) {
            return route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify(history) });
        }
        if (method === 'DELETE' && rest === SESSION_KEY + '/messages') {
            const body = JSON.parse(route.request().postData() || '{}');
            deleteRequests.push(body.messageIds || []);
            const deleted = new Set(body.messageIds || []);
            for (let index = history.length - 1; index >= 0; index -= 1) {
                if (deleted.has(history[index].messageId)) history.splice(index, 1);
            }
            return route.fulfill({
                status: 200,
                contentType: 'application/json',
                body: JSON.stringify({ message: '消息已删除', deletedMessages: deleted.size })
            });
        }
        return route.fallback();
    });

    await beforeNavigate();
    await page.goto('/');
    await expect(page.locator('#chatInput')).toBeVisible();
}

test('主对话按单条消息气泡选择、删除，并可导出 PNG 与 PDF', async ({ page }) => {
    const history = INITIAL_HISTORY.map(message => ({ ...message }));
    const deleteRequests = [];
    await installMessageSelectionFixture(page, history, deleteRequests);
    await expect(page.locator('#chatMessages .message')).toHaveCount(3);
    await page.locator('#chatMessageSelectModeBtn').click();
    await expect(page.locator('#chatMessages .message-select-control input')).toHaveCount(3);
    await expect(page.locator('#chatMessageSelectModeBtn')).toBeHidden();
    await expect(page.locator('#chatMessageSelectionCount')).toBeVisible();
    const toolbarAppearance = await page.locator('#chatMessageSelectionToolbar').evaluate(toolbar => {
        const styles = getComputedStyle(toolbar);
        const shareStyles = getComputedStyle(document.getElementById('chatMessageShareSelectedBtn'));
        return {
            backgroundColor: styles.backgroundColor,
            toolbarBackgroundImage: styles.backgroundImage,
            shareBackgroundImage: shareStyles.backgroundImage
        };
    });
    expect(toolbarAppearance.backgroundColor).not.toBe('rgba(0, 0, 0, 0)');
    expect(toolbarAppearance.toolbarBackgroundImage).toBe('none');
    expect(toolbarAppearance.shareBackgroundImage).toBe('none');

    await page.setViewportSize({ width: 375, height: 812 });
    const mobileToolbarBounds = await page.locator('#chatMessageSelectionToolbar').evaluate(toolbar => {
        const rect = toolbar.getBoundingClientRect();
        const controls = [...toolbar.querySelectorAll('button:not([hidden])')].map(button => button.getBoundingClientRect());
        return {
            width: rect.width,
            scrollWidth: toolbar.scrollWidth,
            controlsFit: controls.every(control => control.left >= rect.left - 1 && control.right <= rect.right + 1)
        };
    });
    expect(mobileToolbarBounds.scrollWidth).toBeLessThanOrEqual(mobileToolbarBounds.width + 1);
    expect(mobileToolbarBounds.controlsFit).toBe(true);
    await page.setViewportSize({ width: 1280, height: 800 });

    const checks = page.locator('#chatMessages .message-select-control input');
    await checks.nth(0).check();
    await checks.nth(1).check();
    await expect(page.locator('#chatMessageSelectionCount')).toHaveText('已选 2 条');

    await page.locator('#chatMessageDeleteSelectedBtn').click();
    await expect(page.locator('#modal')).toHaveClass(/active/);
    await page.locator('#modalConfirm').click();
    await expect.poll(() => deleteRequests.length).toBe(1);
    expect(deleteRequests[0]).toEqual(['user-1', 'assistant-1', 'tool-1', 'assistant-2']);
    await expect(page.locator('#chatMessages .message')).toHaveCount(1);
    await expect(page.locator('#chatMessages .message')).toContainText('后续问题');

    await page.locator('#chatMessageSelectAllBtn').click();
    await page.locator('#chatMessageShareSelectedBtn').click();
    const downloadPromise = page.waitForEvent('download');
    await page.locator('#chatExportSelectedMessagesPng').click();
    const download = await downloadPromise;
    expect(download.suggestedFilename()).toMatch(/\.png$/);
    const downloadPath = await download.path();
    const png = await fs.readFile(downloadPath);
    expect(png.subarray(0, 8)).toEqual(Buffer.from([137, 80, 78, 71, 13, 10, 26, 10]));

    await page.locator('#chatMessageShareSelectedBtn').click();
    const popupPromise = page.waitForEvent('popup');
    await page.locator('#chatExportSelectedMessagesPdf').click();
    const popup = await popupPromise;
    await expect(popup.locator('body')).toContainText('后续问题');
    await expect.poll(() => popup.evaluate(() => window.__printCalled)).toBe(true);
});


test('独立选择列不遮挡长文本、代码和图片，退出后恢复原布局', async ({ page }, testInfo) => {
    const history = [
        { role: 'user', messageId: 'layout-user-1', content: '请检查消息选择的排版，代码和图片也不能被遮挡。' },
        { role: 'assistant', messageId: 'layout-ai-1', content:
            '选择控件位于独立左列，内容区域保持完整。\n\n'
            + '```javascript\nconst longValue = "' + 'long-unbroken-value-'.repeat(30) + '";\nconsole.log(longValue);\n```\n\n'
            + '长文本应在气泡内换行，不挤占选择列。'.repeat(8) },
        { role: 'user', messageId: 'layout-user-2', content: '这张图片也需要完整显示。', images: ['uploads/selection-layout.png'] },
        { role: 'assistant', messageId: 'layout-ai-2', content: '已检查，图片和消息使用同一个轻量选中边界。' }
    ];
    await installMessageSelectionFixture(page, history, [], () => page.route('**/api/files/uploads/selection-layout.png', route => route.fulfill({
        status: 200, contentType: 'image/svg+xml',
        body: '<svg xmlns="http://www.w3.org/2000/svg" width="320" height="180" viewBox="0 0 320 180">'
            + '<rect width="320" height="180" rx="12" fill="#e8eef5"/>'
            + '<rect x="24" y="28" width="272" height="20" rx="6" fill="#9eafc2"/>'
            + '<rect x="24" y="66" width="180" height="88" rx="8" fill="#c4d2e2"/>'
            + '<rect x="220" y="66" width="76" height="88" rx="8" fill="#d5dfeb"/></svg>'
    })));
    await expect(page.locator('#chatMessages .message')).toHaveCount(4);
    await page.locator('#chatMessageSelectModeBtn').click();
    await expect(page.locator('.message-selection-row')).toHaveCount(4);
    await expect(page.locator('#chatMessages pre')).toHaveCount(1);
    await expect(page.locator('#chatMessages img')).toHaveCount(1);
    await expect.poll(() => page.locator('#chatMessages img').evaluate(img => img.complete && img.naturalWidth > 0)).toBe(true);

    for (const theme of ['light', 'dark', 'minimal']) {
        await page.evaluate(theme => {
            document.body.classList.toggle('dark-theme', theme === 'dark');
            document.body.classList.toggle('minimal-mode', theme === 'minimal');
        }, theme);
        for (const width of [1440, 375]) {
            await page.setViewportSize({ width, height: 1000 });
            await page.locator('#chatMessageSelectAllBtn').click();
            await expect(page.locator('#chatMessageSelectionCount')).toHaveText('已选 4 条');
            const geometry = await page.locator('#chatMessages').evaluate(container => {
                const box = element => {
                    const rect = element.getBoundingClientRect();
                    return { left: rect.left, right: rect.right, width: rect.width };
                };
                return {
                    clientWidth: container.clientWidth, scrollWidth: container.scrollWidth,
                    rows: [...container.querySelectorAll('.message-selection-row')].map(row => {
                        const message = row.querySelector('.message');
                        const control = row.querySelector('.message-select-control');
                        return {
                            row: box(row), message: box(message), control: box(control),
                            user: message.classList.contains('user'),
                            controlInsideMessage: message.contains(control),
                            checked: control.querySelector('input').checked,
                            outline: getComputedStyle(message).outlineStyle,
                            contents: [...message.querySelectorAll('.message-content, pre, img')].map(box)
                        };
                    })
                };
            });
            expect(geometry.scrollWidth).toBeLessThanOrEqual(geometry.clientWidth + 1);
            const firstControlX = geometry.rows[0].control.left;
            for (const item of geometry.rows) {
                expect(item.control.left).toBeCloseTo(firstControlX, 1);
                expect(item.control.right + 7).toBeLessThanOrEqual(item.message.left);
                expect(item.controlInsideMessage).toBe(false);
                expect(item.checked).toBe(true);
                expect(item.outline).toBe('solid');
                expect(item.message.right).toBeLessThanOrEqual(item.row.right + 1);
                if (item.user) expect(item.message.right).toBeCloseTo(item.row.right, 1);
                else expect(item.message.left).toBeCloseTo(item.control.right + (width <= 480 ? 8 : 12), 1);
                for (const content of item.contents) {
                    expect(content.left).toBeGreaterThanOrEqual(item.control.right + 7);
                    expect(content.right).toBeLessThanOrEqual(item.row.right + 1);
                }
            }
            if (theme === 'light') {
                await page.locator('#chatMessages').evaluate(container => { container.scrollTop = 0; });
                await page.screenshot({ path: testInfo.outputPath(`selection-column-${width}.png`) });
            }
            await page.locator('#chatMessageSelectAllBtn').click();
            await expect(page.locator('.message-select-control input:checked')).toHaveCount(0);
        }
    }

    // 键盘仍可切换单条消息，且文字、链接等内容不会被整行点击拦截。
    const firstCheckbox = page.locator('.message-select-control input').first();
    await firstCheckbox.focus();
    await page.keyboard.press('Space');
    await expect(page.locator('#chatMessageSelectionCount')).toHaveText('已选 1 条');
    await page.locator('#chatMessageSelectionCancelBtn').click();
    await expect(page.locator('.message-selection-row, .message-select-control, .message.is-selected')).toHaveCount(0);
    await expect(page.locator('#chatMessages > .message')).toHaveCount(4);
    await page.locator('#chatMessageSelectModeBtn').click();
    await expect(page.locator('.message-selection-row')).toHaveCount(4);
    await expect(page.locator('.message-selection-row .message-selection-row')).toHaveCount(0);
    await expect(page.locator('.message-select-control input:checked')).toHaveCount(0);
    await page.locator('#chatMessageSelectAllBtn').click();
    await page.locator('#chatMessageShareSelectedBtn').click();
    const popupPromise = page.waitForEvent('popup');
    await page.locator('#chatExportSelectedMessagesPdf').click();
    const popup = await popupPromise;
    await expect(popup.locator('.message-selection-row, .message-select-control')).toHaveCount(0);
    await expect(popup.locator('pre')).toHaveCount(1);
    await expect(popup.locator('img')).toHaveCount(1);
});
