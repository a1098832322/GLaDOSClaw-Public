const { test, expect } = require('@playwright/test');
const { installApiFixtures } = require('./support/console-api-fixtures');

/**
 * 需求 §10 / §15.3 第 13-15 条：DREAMS.md 工作空间集成。
 *
 * 覆盖：核心文件列表中出现 DREAMS.md、深链打开并选中、编辑冲突提示正确。
 */

const DREAMS_FILES = [
    { name: 'AGENTS.md', size: 120, lastModified: Date.now() - 9000 },
    { name: 'DREAMS.md', size: 640, lastModified: Date.now() - 1000 },
    { name: 'memory/MEMORY.md', size: 300, lastModified: Date.now() - 5000 }
];

const DREAMS_CONTENT = '# Dream Diary\n\n## Dreaming Run Log\n<!-- run-log:start -->\n'
    + '## Deep Sleep - 2026-09-25T03:00:00Z\n\n- Outcome: completed\n<!-- run-log:end -->\n';

async function bootWorkspace(page, overrides = {}) {
    await page.addInitScript(() => {
        try { localStorage.setItem('glados_theme', 'light'); } catch (_) { /* 忽略 */ }
    });
    await installApiFixtures(page, Object.assign({
        '/api/workspace/files': DREAMS_FILES
    }, overrides));
    await page.route('**/api/workspace/files/DREAMS.md', route => {
        if (route.request().method() === 'PUT') {
            return route.fulfill({
                status: 200, contentType: 'application/json',
                body: JSON.stringify({ success: true, message: '文件已保存', version: 'v2' })
            });
        }
        return route.fulfill({
            status: 200, contentType: 'application/json',
            body: JSON.stringify({ name: 'DREAMS.md', content: DREAMS_CONTENT, version: 'v1' })
        });
    });
    await page.goto('/');
    await expect(page.locator('#themeToggle')).toBeVisible();
    await page.evaluate(() => window.app.navigateTo('workspace'));
    await expect(page.locator('#workspaceFiles .file-card').first()).toBeVisible();
}

test('DREAMS.md 与核心 Markdown 文件并列显示，并标明用途', async ({ page }) => {
    await bootWorkspace(page);

    const card = page.locator('.file-card', { hasText: 'DREAMS.md' });
    await expect(card).toBeVisible();
    await expect(card).toContainText('梦境日记与整理记录');
    // 与人格/身份文件并列，而不是单独分区
    await expect(page.locator('.file-card', { hasText: 'AGENTS.md' })).toBeVisible();
});

test('打开 DREAMS.md 时给出自动维护说明', async ({ page }) => {
    await bootWorkspace(page);

    await page.locator('.file-card', { hasText: 'DREAMS.md' }).click();

    await expect(page.locator('#editorFileName')).toHaveText('DREAMS.md');
    const note = page.locator('#workspaceFileNote');
    await expect(note).toBeVisible();
    await expect(note).toContainText('梦境日记文件');
    await expect(note).toContainText('自动整理可能在后续版本中追加或更新内容');
});

test('普通文件不显示自动维护说明', async ({ page }) => {
    await bootWorkspace(page);
    await page.locator('.file-card', { hasText: 'AGENTS.md' }).click();
    await expect(page.locator('#editorFileName')).toHaveText('AGENTS.md');
    await expect(page.locator('#workspaceFileNote')).toBeHidden();
});

test('深链 #workspace?file=DREAMS.md 自动选中该文件并清理 hash', async ({ page }) => {
    await bootWorkspace(page);

    await page.evaluate(() => { window.location.hash = '#workspace?file=DREAMS.md'; });

    await expect(page.locator('#editorFileName')).toHaveText('DREAMS.md');
    await expect(page.locator('#editorContent')).toHaveValue(DREAMS_CONTENT);
    // 深链只消费一次，刷新不会重放
    expect(await page.evaluate(() => window.location.hash)).toBe('#workspace');
});

test('深链指向不存在的文件时提示并保持未选择状态', async ({ page }) => {
    await bootWorkspace(page);

    await page.evaluate(() => { window.location.hash = '#workspace?file=NOT-THERE.md'; });

    await expect(page.locator('#editorPlaceholder')).toBeVisible();
    expect(await page.evaluate(() => window.app.currentEditingFile || '')).toBe('');
});

test('DREAMS.md 保存冲突时提示是梦境整理更新，且不显示已保存', async ({ page }) => {
    await bootWorkspace(page);
    await page.route('**/api/workspace/files/DREAMS.md', route => {
        if (route.request().method() === 'PUT') {
            return route.fulfill({
                status: 409, contentType: 'application/json',
                body: JSON.stringify({
                    error: 'DREAMS.md 已被梦境整理更新，请重新读取最新内容后再保存。',
                    currentVersion: 'v2', conflict: true, fileName: 'DREAMS.md'
                })
            });
        }
        return route.fulfill({
            status: 200, contentType: 'application/json',
            body: JSON.stringify({ name: 'DREAMS.md', content: DREAMS_CONTENT, version: 'v1' })
        });
    });

    await page.locator('.file-card', { hasText: 'DREAMS.md' }).click();
    await page.locator('#editorContent').fill(DREAMS_CONTENT + '\n用户补充');
    await page.locator('#saveFileBtn').click();

    const modal = page.locator('#modal');
    await expect(modal).toBeVisible();
    await expect(modal).toContainText('已被梦境整理更新');
    await expect(page.locator('#workspaceSaveStatus')).not.toContainText('已保存');
    await expect(page.locator('#workspaceSaveStatus')).toContainText('未保存');
});
