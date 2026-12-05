const { test, expect } = require('@playwright/test');
const { installApiFixtures } = require('./support/console-api-fixtures');

/**
 * AI 回复本地文件链接——页面内在线预览（需求 2026-10-09）。
 *
 * 覆盖：rewriteLocalUrls 转换（不回归 uploads）、renderLocalFileLinks 锚点替换、
 * 完整渲染链路点击预览、格式策略（MD/文本/图片/HTML）、工作空间外提示、
 * 「在资源管理器中打开」兜底（A 方案：打开所在目录）。
 */

const WORKSPACE = '/home/user/.glados/workspace';

/** 1x1 透明 PNG，保证 <img> 真实解码成功。 */
const PNG_BYTES = Buffer.from(
    'iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mP8z8BQDwAEhQGAhKmMIQAAAABJRU5ErkJggg==',
    'base64');

/** 按扩展名回内容：与后端 /api/workspace/content 的 isText 语义对齐。 */
function contentRoute(route) {
    const path = new URL(route.request().url()).searchParams.get('path') || '';
    const name = path.split('/').pop();
    if (name.endsWith('.md')) {
        return route.fulfill({
            status: 200, contentType: 'application/json',
            body: JSON.stringify({ name, isText: true, content: '# 报告标题\n\n正文内容' })
        });
    }
    if (name.endsWith('.txt')) {
        return route.fulfill({
            status: 200, contentType: 'application/json',
            body: JSON.stringify({ name, isText: true, content: '纯文本 <script>alert(1)</script>' })
        });
    }
    if (name.endsWith('.html')) {
        return route.fulfill({
            status: 200, contentType: 'application/json',
            body: JSON.stringify({ name, isText: true, content: '<h1>hi</h1><script>alert(1)</script>' })
        });
    }
    if (name.endsWith('.png')) {
        return route.fulfill({
            status: 200, contentType: 'application/json',
            body: JSON.stringify({ name, isText: false, size: 2048 })
        });
    }
    return route.fulfill({
        status: 200, contentType: 'application/json',
        body: JSON.stringify({ name, isText: false, size: 1024 })
    });
}

function rawRoute(route) {
    const path = new URL(route.request().url()).searchParams.get('path') || '';
    if (path.endsWith('.png')) {
        return route.fulfill({ status: 200, contentType: 'image/png', body: PNG_BYTES });
    }
    return route.fulfill({
        status: 415, contentType: 'application/json',
        body: JSON.stringify({ error: '该类型不支持预览' })
    });
}

async function boot(page) {
    await installApiFixtures(page, {
        '/api/config/agent': { workspace: WORKSPACE },
        '/api/workspace/content': contentRoute,
        '/api/workspace/raw': rawRoute,
        '/api/local-file': route => route.fulfill({ status: 200, contentType: 'image/png', body: PNG_BYTES }),
        '/api/workspace/open': route => route.fulfill({
            status: 200, contentType: 'application/json',
            body: JSON.stringify({ success: true })
        })
    });
    await page.goto('/');
    await expect(page.locator('#themeToggle')).toBeVisible();
}

test('历史 Markdown 本地图片使用当前会话读取并正常解码', async ({ page }) => {
    await boot(page);
    await page.evaluate(() => {
        window.app.chatSessionId = 'web:other';
        const el = document.createElement('div');
        el.id = 'localImageTest';
        el.innerHTML = window.app.renderChatMarkdown('![截图](file:///home/user/my%20image.png)\n\n[链接](file:///home/user/a.md)');
        document.body.appendChild(el);
    });
    const image = page.locator('#localImageTest img');
    await expect.poll(() => image.evaluate((el) => el.naturalWidth)).toBeGreaterThan(0);
    const src = new URL(await image.getAttribute('src'), 'http://localhost');
    expect(src.searchParams.get('path')).toBe('/home/user/my image.png');
    expect(src.searchParams.get('sessionKey')).toBe('web:other');
    await expect(page.locator('#localImageTest a')).toContainText('链接');
});

test('rewriteLocalUrls：工作空间内链接转锚点，uploads 不回归', async ({ page }) => {
    await boot(page);
    const out = await page.evaluate(() => ({
        md: window.app.rewriteLocalUrls('[打开](file:///home/user/.glados/workspace/reports/a.md)'),
        uploads: window.app.rewriteLocalUrls('![](file:///uploads/p.png)'),
        absUploads: window.app.rewriteLocalUrls('[x](file:///home/user/.glados/workspace/uploads/p.png)'),
        bare: window.app.rewriteLocalUrls('file:///etc/passwd')
    }));
    expect(out.md).toContain('#open-ws:');
    expect(out.uploads).toContain('/api/files/uploads/p.png');
    // 含 /uploads/ 的绝对路径同样是工作空间内文件，统一转锚点，不再残留 file:// 死链。
    expect(out.absUploads).toContain('#open-ws:');
    expect(out.absUploads).not.toContain('file://');
    // 裸文本 file:// 改写为不可访问提示，不残留死链/裸路径。
    expect(out.bare).toContain('不可直接访问');
    expect(out.bare).not.toContain('file://');
});

test('renderLocalFileLinks：锚点换成可点击元素并还原绝对路径', async ({ page }) => {
    await boot(page);
    const out = await page.evaluate(() => {
        const html = '<a href="#open-ws:'
            + encodeURIComponent('/home/user/.glados/workspace/a.md') + '">打开</a>';
        return window.app.renderLocalFileLinks(html);
    });
    expect(out).toContain('data-app-action="openWorkspaceLink"');
    expect(out).toContain('/home/user/.glados/workspace/a.md');
    expect(out).not.toContain('#open-ws:');
});

test('完整链路：AI 回复里的 Markdown 链接点击后弹窗预览', async ({ page }) => {
    await boot(page);
    await page.evaluate(() => {
        const container = document.createElement('div');
        container.id = 'localLinkTest';
        // 固定定位并抬高 z-index，避免被侧栏导航拦截点击命中（测试容器非业务元素）。
        container.style.cssText = 'position:fixed;top:20px;left:50%;transform:translateX(-50%);z-index:999999;';
        const markdown = '[打开报告](file:///home/user/.glados/workspace/reports/a.md)';
        container.innerHTML = window.app.renderFileImages(marked.parse(window.app.rewriteLocalUrls(markdown)));
        document.body.appendChild(container);
    });
    await page.locator('#localLinkTest a[data-app-action="openWorkspaceLink"]').click();
    await expect(page.locator('#modalTitle')).toHaveText('👁️ a.md');
    await expect(page.locator('#modalBody .markdown-body')).toContainText('报告标题');
    await expect(page.locator('#modalBody button', { hasText: '在资源管理器中打开' })).toBeVisible();
});

test('工作空间外文件：给出不可访问提示，不打开', async ({ page }) => {
    await boot(page);
    await page.evaluate(() =>
        window.app.openWorkspaceLink('/home/user/.answer-me-with-html/pages/x.html'));
    await expect(page.locator('#toastContainer .toast-content', { hasText: '不在工作空间内' })).toBeVisible();
});

test('HTML 文件：出于安全原因不渲染、不显示源码', async ({ page }) => {
    await boot(page);
    await page.evaluate(() =>
        window.app.openWorkspaceLink('/home/user/.glados/workspace/page.html'));
    await expect(page.locator('#modalTitle')).toHaveText('👁️ page.html');
    await expect(page.locator('#modalBody')).toContainText('安全原因');
    await expect(page.locator('#modalBody h1')).toHaveCount(0);
    await expect(page.locator('#modalBody script')).toHaveCount(0);
});

test('图片文件：走 /api/workspace/raw 内联预览', async ({ page }) => {
    await boot(page);
    await page.evaluate(() =>
        window.app.openWorkspaceLink('/home/user/.glados/workspace/img.png'));
    await expect(page.locator('#modalTitle')).toHaveText('👁️ img.png');
    const img = page.locator('#modalBody img.ws-preview-image');
    await expect(img).toBeVisible();
    expect(await img.getAttribute('src')).toContain('/api/workspace/raw?path=');
});

test('纯文本文件：内容被转义，脚本不执行', async ({ page }) => {
    await boot(page);
    await page.evaluate(() =>
        window.app.openWorkspaceLink('/home/user/.glados/workspace/note.txt'));
    await expect(page.locator('#modalTitle')).toHaveText('👁️ note.txt');
    await expect(page.locator('#modalBody pre')).toContainText('<script>');
    await expect(page.locator('#modalBody script')).toHaveCount(0);
});

test('点击「在资源管理器中打开」调用 open 接口且传所在目录', async ({ page }) => {
    let openedPath = null;
    await installApiFixtures(page, {
        '/api/config/agent': { workspace: WORKSPACE },
        '/api/workspace/content': contentRoute,
        '/api/workspace/open': route => {
            openedPath = JSON.parse(route.request().postData() || '{}').path;
            return route.fulfill({
                status: 200, contentType: 'application/json',
                body: JSON.stringify({ success: true })
            });
        }
    });
    await page.goto('/');
    await expect(page.locator('#themeToggle')).toBeVisible();
    await page.evaluate(() =>
        window.app.openWorkspaceLink('/home/user/.glados/workspace/reports/a.md'));
    await expect(page.locator('#modalTitle')).toHaveText('👁️ a.md');
    await page.locator('#modalBody button', { hasText: '在资源管理器中打开' }).click();
    await expect.poll(() => openedPath).toBe('/home/user/.glados/workspace/reports');
});
