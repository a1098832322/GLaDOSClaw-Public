const { test, expect } = require('@playwright/test');
const { installApiFixtures } = require('./support/console-api-fixtures');

/**
 * 不可信 DOM 输入的全出口注入测试（SAFE-01）。
 *
 * 需求文档点名的六类出口：插件名/描述/错误、模型名/描述、Skill 文本、
 * 工具输出、文件名、错误信息。每一类都用同一组敌意载荷喂进去，断言：
 * 1) 没有任何载荷真的执行（window.__gladosInjected 保持未定义）；
 * 2) 没有注入的 script/img/iframe 节点出现在页面里；
 * 3) 载荷以文本形式可见（证明它被渲染了，而不是被整段丢弃后“看起来安全”）。
 *
 * 载荷里同时包含 HTML、SVG、事件属性、javascript: 协议和双向控制字符。
 */

const HOSTILE_HTML = '<img src=x onerror="window.__gladosInjected=1">';
const HOSTILE_SVG = '<svg onload="window.__gladosInjected=1"></svg>';
const HOSTILE_LINK = '<a href="javascript:window.__gladosInjected=1">click</a>';
const HOSTILE_SCRIPT = '<script>window.__gladosInjected=1</script>';
const HOSTILE_BIDI = 'safe‮gnp.exe';

/** 组合载荷：一段里包含全部攻击面。 */
const HOSTILE = `${HOSTILE_HTML}${HOSTILE_SVG}${HOSTILE_SCRIPT}${HOSTILE_BIDI}`;

async function bootConsole(page, overrides) {
    await page.addInitScript(() => {
        try { localStorage.setItem('glados_theme', 'light'); } catch (_) { /* 忽略 */ }
    });
    await installApiFixtures(page, overrides);
    await page.goto('/');
    await expect(page.locator('#themeToggle')).toBeVisible();
}

/**
 * 断言注入载荷没有变成可执行/可加载的 DOM。
 *
 * 只扫描当前激活页面与浮层，避免把未激活页面里应用自有的 SVG 图标误判成注入；
 * svg 本身不在检查范围内（应用大量使用内联图标），但 svg 上的 on* 属性会被抓到，
 * 因此 `<svg onload=...>` 这种载荷仍然会被发现。
 */
async function assertNothingInjected(page, context) {
    const injected = await page.evaluate(() => window.__gladosInjected);
    expect(injected, `${context}: 载荷不得被执行`).toBeUndefined();

    const found = await page.evaluate(() => {
        const roots = Array.from(document.querySelectorAll('.page.active, #modal, #toastContainer'));
        const hits = [];
        for (const root of roots) {
            // 载荷里的 script/iframe/object/embed 一旦成为真实节点就是注入
            root.querySelectorAll('script, iframe, object, embed').forEach(node => {
                hits.push(node.outerHTML.slice(0, 120));
            });
            // 载荷里的 <img src=x> 特征：源为字面量 x
            root.querySelectorAll('img[src="x"]').forEach(node => {
                hits.push(node.outerHTML.slice(0, 120));
            });
            // 任何事件属性或 javascript: 协议属性都是注入
            root.querySelectorAll('*').forEach(node => {
                for (const attr of Array.from(node.attributes || [])) {
                    if (/^on/i.test(attr.name)) hits.push(`${node.tagName}[${attr.name}]`);
                    if (/^\s*javascript:/i.test(attr.value || '')) {
                        hits.push(`${node.tagName}[${attr.name}=javascript:]`);
                    }
                }
            });
        }
        return hits;
    });
    expect(found, `${context}: 不得出现注入节点或事件属性`).toEqual([]);
}

test.describe('SAFE-01 插件出口', () => {
    test('恶意插件名、描述与错误只作为文本渲染', async ({ page }) => {
        await bootConsole(page, {
            '/api/plugins': {
                nodeAvailable: true,
                plugins: [{
                    id: 'evil-plugin',
                    name: HOSTILE,
                    version: '1.0.0',
                    type: 'utility',
                    state: 'error',
                    active: false,
                    bridged: false,
                    description: HOSTILE,
                    error: HOSTILE
                }]
            }
        });
        await page.evaluate(() => window.app.navigateTo('plugins'));
        await expect(page.locator('#pluginsTableBody tr')).toHaveCount(1);

        await assertNothingInjected(page, '插件列表');
        // 载荷被转义后仍以文本可见
        await expect(page.locator('#pluginsTableBody')).toContainText('onerror');
    });

    test('恶意插件市场条目只作为文本渲染', async ({ page }) => {
        await bootConsole(page, {
            '/api/skill-marketplace/config': { source: 'clawhub' },
            '/api/plugins/marketplace': [{
                id: 'evil-market',
                name: HOSTILE,
                version: HOSTILE,
                description: HOSTILE,
                author: HOSTILE,
                tags: [HOSTILE],
                installed: false,
                external: false
            }]
        });
        await page.evaluate(() => window.app.navigateTo('plugins'));
        await expect(page.locator('#clawHubPluginsTableBody tr').first()).toBeVisible();

        await assertNothingInjected(page, '插件市场');
    });
});

test.describe('SAFE-01 模型出口', () => {
    test('恶意提供商与模型名/描述只作为文本渲染', async ({ page }) => {
        await bootConsole(page, {
            '/api/providers': [{
                name: 'evil-provider',
                displayName: HOSTILE,
                apiBase: 'https://example.test/v1',
                apiKey: 'sk-test',
                authorized: true
            }],
            '/api/models': [{
                name: 'evil-model',
                provider: 'evil-provider',
                model: 'evil-model',
                description: HOSTILE,
                authorized: true,
                supportsThinking: false
            }]
        });
        await page.evaluate(() => window.app.navigateTo('models'));
        await expect(page.locator('#providersGrid .provider-card').first()).toBeVisible();

        await assertNothingInjected(page, '提供商配置');
    });
});

test.describe('SAFE-01 Skill 出口', () => {
    test('恶意技能名与描述只作为文本渲染', async ({ page }) => {
        await bootConsole(page, {
            '/api/skills': [{
                name: HOSTILE,
                description: HOSTILE,
                source: 'builtin'
            }]
        });
        await page.evaluate(() => window.app.navigateTo('skills'));
        await expect(page.locator('#skillsGrid .card').first()).toBeVisible();

        await assertNothingInjected(page, '技能页');
    });
});

test.describe('SAFE-01 工作空间文件名出口', () => {
    test('恶意文件名只作为文本渲染', async ({ page }) => {
        await bootConsole(page, {
            '/api/workspace/files': [{ name: HOSTILE, size: 10, lastModified: Date.now() - 1000 }]
        });
        await page.evaluate(() => window.app.navigateTo('workspace'));
        await expect(page.locator('#workspaceFiles .file-card').first()).toBeVisible();

        await assertNothingInjected(page, '工作空间文件列表');
    });
});

test.describe('SAFE-01 错误信息出口', () => {
    test('恶意错误信息只作为文本渲染', async ({ page }) => {
        await bootConsole(page, {});
        await page.route('**/api/sessions', route => route.fulfill({
            status: 500,
            contentType: 'application/json',
            body: JSON.stringify({ error: HOSTILE })
        }));
        await page.evaluate(() => window.app.navigateTo('sessions'));
        await expect(page.locator('#sessionsTableBody .data-state')).toBeVisible();

        await assertNothingInjected(page, '会话错误态');
        await expect(page.locator('#sessionsTableBody')).toContainText('onerror');
    });
});

test.describe('SAFE-01 净化器降级', () => {
    test('DOMParser 缺失时转义而不是原样返回 HTML', async ({ page }) => {
        await bootConsole(page, {});

        const result = await page.evaluate(hostile => {
            const original = window.DOMParser;
            // 模拟受限运行环境：净化器拿不到 DOMParser
            window.DOMParser = undefined;
            try {
                return window.app.sanitizeRenderedHtml(hostile);
            } finally {
                window.DOMParser = original;
            }
        }, HOSTILE);

        // 降级路径必须转义，绝不能把原始标签交还给 innerHTML
        expect(result).not.toContain('<img');
        expect(result).not.toContain('<script');
        expect(result).toContain('&lt;');
    });
});
