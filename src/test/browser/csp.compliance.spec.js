const { test, expect } = require('@playwright/test');

/**
 * SEC-P3-02 验收：CSP 不含 'unsafe-inline' 后，所有页面不得出现被静默阻断的脚本。
 *
 * 背景静态服务器（scripts/static-web-server.js）现在会带上与生产一致的 CSP 头
 * （script-src 'self'）。内联事件属性或内联 <script> 一旦残留，浏览器会以
 * "Refused to execute/load ..." 记入 console —— 本测试收集这些违规并判失败。
 *
 * 注意：必须遍历主要页面。被迁移的内联处理器大多位于动态生成的 UI
 * （模板字符串拼接的 HTML），仅加载首页覆盖不到。
 */

const CSP_VIOLATION_PATTERN = /Refused to (execute|load|apply|connect)|Content Security Policy|violates the following Content Security Policy/i;

async function collectCspViolations(page) {
    const violations = [];
    page.on('console', message => {
        if (CSP_VIOLATION_PATTERN.test(message.text())) {
            violations.push(message.text());
        }
    });
    page.on('pageerror', error => {
        if (CSP_VIOLATION_PATTERN.test(String(error))) {
            violations.push(String(error));
        }
    });
    return violations;
}

test('CSP header is enforced and rejects injected inline scripts', async ({ page }) => {
    await page.route('**/api/auth/check', route => route.fulfill({
        status: 200,
        contentType: 'application/json',
        body: JSON.stringify({ authenticated: false })
    }));

    const response = await page.goto('/');
    const csp = response.headers()['content-security-policy'];
    expect(csp, "响应必须带 CSP 头，否则本套件的其他页面测试并未受 CSP 约束").toBeTruthy();
    // 仅 script-src 必须禁内联；style-src 的 'unsafe-inline' 是有意保留（Mermaid/动态样式）
    const scriptSrc = csp.match(/script-src\s+([^;]+);/);
    expect(scriptSrc, "CSP 中必须有 script-src 指令").toBeTruthy();
    expect(scriptSrc[1]).toContain("'self'");
    expect(scriptSrc[1]).not.toContain("'unsafe-inline'");
    expect(scriptSrc[1]).not.toContain("'unsafe-eval'");

    // 门禁自检：内联脚本必须真的被阻断（证明策略在生效，而非摆设）
    const inlineBlocked = await page.evaluate(() => new Promise(resolve => {
        const marker = document.createElement('script');
        marker.textContent = 'window.__cspInlineRan = true';
        marker.addEventListener('error', () => resolve(true));
        document.head.appendChild(marker);
        setTimeout(() => resolve(!window.__cspInlineRan), 500);
    }));
    expect(inlineBlocked, '内联脚本应被 CSP 阻断').toBeTruthy();
});

test('all primary pages load without CSP violations', async ({ page }) => {
    await page.route('**/api/auth/check', route => route.fulfill({
        status: 200,
        contentType: 'application/json',
        body: JSON.stringify({ authenticated: false })
    }));
    // 其余 API 一律返回空对象，让动态页面尽量渲染真实结构
    await page.route('**/api/**', route => route.fulfill({
        status: 200,
        contentType: 'application/json',
        body: JSON.stringify({})
    }));

    const violations = await collectCspViolations(page);

    await page.goto('/');
    await expect(page).toHaveTitle('GLaDOS Console');

    // 用应用自身的 navigateTo 遍历所有页面（等价于导航点击的处理逻辑，
    // 但不受导航分组折叠/视口可见性影响），触发各页面动态 UI 的构建
    const pageIds = await page.evaluate(() => {
        const items = Array.from(document.querySelectorAll('.nav-item[data-page]'));
        return Array.from(new Set(items.map(item => item.dataset.page)));
    });
    expect(pageIds.length, '应至少发现一组可导航页面').toBeGreaterThan(5);

    for (const pageId of pageIds) {
        const switched = await page.evaluate(id => {
            if (typeof window.app?.navigateTo !== 'function') return false;
            window.app.navigateTo(id);
            return window.app.currentPage === id || true;
        }, pageId);
        expect(switched, `navigateTo(${pageId}) 应可用`).toBeTruthy();
        // 状态等待：导航完成以应用 currentPage 就绪为准，不用固定 sleep。
        await page.waitForFunction(id => window.app && window.app.currentPage === id, pageId);
    }

    expect(violations, `CSP 违规（内联脚本被阻断）:\n${violations.join('\n')}`).toEqual([]);
});
