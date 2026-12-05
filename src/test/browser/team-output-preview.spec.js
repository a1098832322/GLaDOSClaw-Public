const { test, expect } = require('@playwright/test');
const { installApiFixtures } = require('./support/console-api-fixtures');

/**
 * 团队产出预览：图片与 PDF（§8.4 团队产出弹窗）。
 *
 * 这条路由此前完全没有浏览器覆盖。后端侧的类型/隔离闸门由
 * WorkspaceRawPreviewTest 压住，这里只管前端：预览分支选得对不对、
 * 返回时标题有没有留在上一屏、放不下的类型有没有给出可读的说明。
 */

const TEAM_ID = 'team-1';
const REPORTS = '~/.glados/workspace/teams/team-1/portal-audio-player/reports';

/** 1x1 透明 PNG：足够让 <img> 真的解码成功（naturalWidth 为 1）。 */
const PNG_BYTES = Buffer.from(
    'iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mP8z8BQDwAEhQGAhKmMIQAAAABJRU5ErkJggg==',
    'base64');
const PDF_BYTES = Buffer.from('%PDF-1.7\n1 0 obj\n<<>>\nendobj\ntrailer\n<<>>\n%%EOF\n', 'utf8');

const LISTING = {
    exists: true,
    path: REPORTS,
    files: [
        { name: 'ind_resize_720x480.png', type: 'file', size: 2048, lastModified: 1759132800000 },
        { name: 'self_test_full.png', type: 'file', size: 4096, lastModified: 1759132800000 },
        { name: 'report.pdf', type: 'file', size: 8192, lastModified: 1759132800000 },
        { name: 'bundle.zip', type: 'file', size: 1024, lastModified: 1759132800000 }
    ]
};

/**
 * content 路由的夹具：二进制与后端一样只回元信息、不带 content 字段
 * （WorkspaceHandler 在 isText 为假时不落 content），前端据此判断走预览分支。
 */
function contentRoute(route) {
    const path = new URL(route.request().url()).searchParams.get('path') || '';
    const name = path.split('/').pop();
    const isText = /\.(md|txt)$/.test(name);
    return route.fulfill({
        status: 200, contentType: 'application/json',
        body: JSON.stringify(isText
            ? { name, isText: true, content: '# 文本内容' }
            : { name, isText: false, size: 2048 })
    });
}

/** 按扩展名回字节：与后端白名单同构，列表外的类型回 415。 */
function rawRoute(route) {
    const path = new URL(route.request().url()).searchParams.get('path') || '';
    if (path.endsWith('.png')) {
        return route.fulfill({ status: 200, contentType: 'image/png', body: PNG_BYTES });
    }
    if (path.endsWith('.pdf')) {
        return route.fulfill({ status: 200, contentType: 'application/pdf', body: PDF_BYTES });
    }
    return route.fulfill({
        status: 415, contentType: 'application/json',
        body: JSON.stringify({ error: '该类型不支持预览：仅支持图片与 PDF。' })
    });
}

async function openExplorer(page) {
    await installApiFixtures(page, {
        '/api/teams': { teams: [{ id: TEAM_ID, name: '测试小队', memberCount: 1 }] },
        '/api/teams/team-1': { id: TEAM_ID, name: '测试小队', memberCount: 1, members: [] },
        '/api/workspace/files': LISTING,
        '/api/workspace/content': contentRoute,
        '/api/workspace/raw': rawRoute
    });
    await page.goto('/');
    await expect(page.locator('#themeToggle')).toBeVisible();
    // app-teams.js 是按页面懒加载的模块：没进过团队页时 openTeamWorkspace 还不存在。
    await page.evaluate(() => window.app.navigateTo('teams'));
    await page.waitForFunction(() => typeof window.app.openTeamWorkspace === 'function');
    await page.evaluate(teamId => window.app.openTeamWorkspace(teamId), TEAM_ID);
    await expect(page.locator('.ws-grid')).toBeVisible();
}

const cell = (page, name) => page.locator('.ws-cell', { hasText: name });

test('双击 PNG 走图片预览：<img> 真的解码成功，且不再显示"二进制文件无法预览"', async ({ page }) => {
    await openExplorer(page);

    await cell(page, 'ind_resize_720x480.png').dblclick();

    const image = page.locator('img.ws-preview-image');
    await expect(image).toBeVisible();
    await expect(page.locator('#modalTitle')).toHaveText('👁️ ind_resize_720x480.png');

    // src 指向 raw 路由，并带上完整路径
    const src = await image.getAttribute('src');
    expect(src).toContain('/api/workspace/raw?path=');
    expect(decodeURIComponent(src)).toContain('ind_resize_720x480.png');

    // 真的解码出像素，才说明字节是有效图片而不是被当文本处理过
    await expect.poll(() => image.evaluate(el => el.naturalWidth)).toBe(1);

    await expect(page.locator('#modalBody')).not.toContainText('二进制文件无法预览');
    // 图片不是文本，不该出现文本编辑器入口
    await expect(page.locator('#wsEditBtn')).toHaveCount(0);
});

test('双击 PDF 走 iframe 预览，标题为文件名', async ({ page }) => {
    await openExplorer(page);

    await cell(page, 'report.pdf').dblclick();

    const frame = page.locator('iframe.ws-preview-pdf');
    await expect(frame).toBeVisible();
    await expect(frame).toHaveAttribute('title', 'report.pdf');
    expect(await frame.getAttribute('src')).toContain('/api/workspace/raw?path=');
    await expect(page.locator('#modalTitle')).toHaveText('👁️ report.pdf');
});

test('不支持预览的类型仍给出可读说明，且不误报成图片', async ({ page }) => {
    await openExplorer(page);

    await cell(page, 'bundle.zip').dblclick();

    await expect(page.locator('#modalBody')).toContainText('二进制文件无法预览');
    await expect(page.locator('img.ws-preview-image')).toHaveCount(0);
    await expect(page.locator('iframe.ws-preview-pdf')).toHaveCount(0);
});

test('从预览点"返回"回到浏览器时，标题一并还原（不留上一屏的文件名）', async ({ page }) => {
    await openExplorer(page);
    await expect(page.locator('#modalTitle')).toHaveText('📁 测试小队 · 团队产出');

    await cell(page, 'ind_resize_720x480.png').dblclick();
    await expect(page.locator('#modalTitle')).toHaveText('👁️ ind_resize_720x480.png');

    await page.locator('button', { hasText: '返回' }).first().click();

    await expect(page.locator('.ws-grid')).toBeVisible();
    // 回归：返回后标题此前停留在"👁️ 文件名"，与浏览器内容对不上
    await expect(page.locator('#modalTitle')).toHaveText('📁 测试小队 · 团队产出');
});

test('预览不得撑出整页横向滚动', async ({ page }) => {
    await openExplorer(page);
    await cell(page, 'ind_resize_720x480.png').dblclick();
    await expect(page.locator('img.ws-preview-image')).toBeVisible();

    const overflow = await page.evaluate(
        () => document.documentElement.scrollWidth - document.documentElement.clientWidth);
    expect(overflow).toBeLessThanOrEqual(1);
});
