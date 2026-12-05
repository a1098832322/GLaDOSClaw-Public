const { test, expect } = require('@playwright/test');
const { installApiFixtures } = require('./support/console-api-fixtures');

/**
 * N-13：提供商首次配置路径——空配置首屏给三步引导与添加入口，
 * 激活区收起为前置说明；已有配置恢复手动保存并可撤销；
 * 危险管理（删除）收进"更多"菜单并说明引用影响。
 */

async function openModels(page, overrides) {
    await page.addInitScript(() => {
        localStorage.setItem('glados_appearance', JSON.stringify({ version: 2, colorScheme: 'light', minimalAppearance: false }));
        localStorage.removeItem('glados_theme');
    });
    await installApiFixtures(page, overrides);
    await page.goto('/');
    await page.evaluate(() => { window.location.hash = '#models'; });
    await expect(page.locator('#page-models')).toHaveClass(/active/);
}

const MODEL_CONFIG = {
    provider: 'openai', model: 'gpt-4o', visionModel: '', subagentModel: '',
    thinkingEnabled: false, thinkingLevel: ''
};

test('空配置首屏展示三步引导与添加入口，激活区收起为前置说明', async ({ page }) => {
    await openModels(page, {
        '/api/providers': [],
        '/api/models': [],
        '/api/config/model': { provider: '', model: '', visionModel: '', subagentModel: '' }
    });

    const guide = page.locator('#providerSetupGuide');
    await expect(guide).toBeVisible();
    await expect(guide).toContainText('三步完成模型配置');
    await expect(guide).toContainText('添加提供商');
    await expect(guide).toContainText('登记模型');
    await expect(guide).toContainText('激活模型');
    await expect(guide.locator('button')).toBeVisible();

    // 激活区被锁定：模型选择与保存按钮不可见，前置说明可见。
    const section = page.locator('#activeModelSection');
    await expect(section).toHaveClass(/is-locked/);
    await expect(page.locator('#saveModelBtn')).toBeHidden();
    await expect(section.locator('.model-activate-prerequisite')).toBeVisible();
});

test('已有配置时隐藏引导、恢复手动保存并可撤销修改', async ({ page }) => {
    await openModels(page, {
        '/api/providers': [
            { name: 'openai', displayName: 'OpenAI', authorized: true, apiBase: 'https://api.openai.com' },
            { name: 'deepseek', displayName: 'DeepSeek', authorized: true, apiBase: 'https://api.deepseek.com' }
        ],
        '/api/models': [
            { name: 'gpt-4o', provider: 'openai', model: 'gpt-4o', supportsThinking: false },
            { name: 'deepseek-chat', provider: 'deepseek', model: 'deepseek-chat', supportsThinking: false }
        ],
        '/api/config/model': MODEL_CONFIG
    });

    await expect(page.locator('#providerSetupGuide')).toBeHidden();
    const section = page.locator('#activeModelSection');
    await expect(section).not.toHaveClass(/is-locked/);
    await expect(page.locator('#saveModelBtn')).toBeVisible();
    await expect(page.locator('#saveModelBtn')).toBeDisabled();
    await expect(page.locator('#revertModelBtn')).toBeDisabled();
    await expect(page.locator('#modelConfigStatus')).toContainText('当前配置已保存');

    // 改一个字段 → 进入未保存态，撤销按钮可用（用可见的提供商下拉，避免依赖思考控件的可用性）。
    await page.locator('#providerSelect').selectOption('deepseek');
    await expect(page.locator('#modelConfigStatus')).toContainText('有未保存修改');
    await expect(page.locator('#revertModelBtn')).toBeEnabled();
    await expect(page.locator('#saveModelBtn')).toBeEnabled();

    // 撤销：不发写请求，回到服务端生效值。
    // 用请求监听计数，避免覆盖 fixtures 已注册的 GET 路由。
    let writes = 0;
    page.on('request', request => {
        if (request.url().includes('/api/config/model') && request.method() !== 'GET') writes += 1;
    });
    await page.locator('#revertModelBtn').click();
    await expect(page.locator('#modelConfigStatus')).toContainText('当前配置已保存');
    await expect(page.locator('#providerSelect')).toHaveValue('openai');
    expect(writes).toBe(0);
});

test('危险管理收进更多菜单并说明引用影响，默认折叠', async ({ page }) => {
    await openModels(page, {
        '/api/providers': [
            { name: 'openai', displayName: 'OpenAI', authorized: true, apiBase: 'https://api.openai.com' },
            { name: 'deepseek', displayName: 'DeepSeek', authorized: true, apiBase: 'https://api.deepseek.com' }
        ],
        '/api/models': [{ name: 'gpt-4o', provider: 'openai', model: 'gpt-4o', supportsThinking: false }],
        '/api/config/model': MODEL_CONFIG
    });

    const card = page.locator('.provider-card[data-provider="openai"]');
    // 删除默认不在常驻位置，必须先从"更多"展开。
    await expect(card.locator('.provider-more-menu')).toBeHidden();
    await card.locator('.provider-more > button').click();
    const menu = card.locator('.provider-more-menu');
    await expect(menu).toBeVisible();
    await expect(menu).toContainText('删除提供商');
    await expect(menu).toContainText('主对话、子代理与识图模型会一并失效');

    // 点击页面其它位置收起菜单。
    await page.locator('#page-models h2').first().click();
    await expect(menu).toBeHidden();
});

/**
 * M-05～M-08：三主题 × 四视口下"更多"菜单的完整性与主题适配。
 *
 * 亮色华丽档的卡片带 overflow: hidden（高光扫过装饰），会把绝对定位的菜单整块
 * 裁掉；暗色/极简则曾因 background 回退到 #fff 而出现白底菜单。这里对每个组合
 * 断言：菜单完整可见、背景不是白底（暗色/极简）、不超出视口边界。
 */
const MENU_THEMES = [
    { id: 'light', label: '亮色', dark: false, minimal: false },
    { id: 'dark', label: '暗色', dark: true, minimal: false },
    { id: 'minimal', label: '极简', dark: false, minimal: true },
    { id: 'minimal-dark', label: '极简暗色', dark: true, minimal: true }
];
const MENU_VIEWPORTS = [
    { width: 1440, height: 900 },
    { width: 1024, height: 800 },
    { width: 768, height: 900 },
    { width: 375, height: 812 }
];

async function openProviderMenu(page, theme, viewport) {
    await page.addInitScript(cfg => {
        localStorage.setItem('glados_appearance', JSON.stringify({
            version: 2, colorScheme: cfg.dark ? 'dark' : 'light',
            minimalAppearance: cfg.minimal, luxuryLevel: 'standard'
        }));
        localStorage.setItem('glados_theme', cfg.dark ? 'dark' : 'light');
    }, { dark: theme.dark, minimal: theme.minimal });
    await page.setViewportSize(viewport);
    await installApiFixtures(page, {
        '/api/providers': [
            { name: 'openai', displayName: 'OpenAI', authorized: true, apiBase: 'https://api.openai.com' },
            { name: 'deepseek', displayName: 'DeepSeek', authorized: true, apiBase: 'https://api.deepseek.com' }
        ],
        '/api/models': [{ name: 'gpt-4o', provider: 'openai', model: 'gpt-4o', supportsThinking: false }],
        '/api/config/model': MODEL_CONFIG
    });
    await page.goto('/');
    await page.evaluate(() => { window.location.hash = '#models'; });
    const card = page.locator('.provider-card[data-provider="openai"]');
    await expect(card).toBeVisible();
    await card.locator('.provider-more > button').click();
    return card;
}

for (const theme of MENU_THEMES) {
    for (const viewport of MENU_VIEWPORTS) {
        test(`M-05~M-08 ${theme.label} @ ${viewport.width}px：菜单完整、主题正确、不越界`, async ({ page }) => {
            const card = await openProviderMenu(page, theme, viewport);
            const menu = card.locator('.provider-more-menu');
            await expect(menu).toBeVisible();
            await expect(menu).toContainText('删除提供商');
            await expect(menu).toContainText('主对话、子代理与识图模型会一并失效');

            const geometry = await page.evaluate(() => {
                const card = document.querySelector('.provider-card[data-provider="openai"]');
                const menu = card.querySelector('.provider-more-menu');
                const note = card.querySelector('.provider-more-note');
                const del = menu.querySelector('.btn-danger');
                const cs = getComputedStyle(menu);
                const parse = value => {
                    const m = String(value).match(/rgba?\(([^)]+)\)/);
                    if (!m) return null;
                    const parts = m[1].split(',').map(v => parseFloat(v.trim()));
                    return { r: parts[0], g: parts[1], b: parts[2], a: parts.length > 3 ? parts[3] : 1 };
                };
                const menuRect = menu.getBoundingClientRect();
                const cardRect = card.getBoundingClientRect();
                const noteRect = note.getBoundingClientRect();
                const delRect = del.getBoundingClientRect();
                return {
                    bodyClass: document.body.className,
                    bg: parse(cs.backgroundColor),
                    backdrop: cs.backdropFilter || cs.webkitBackdropFilter || 'none',
                    menu: { top: menuRect.top, left: menuRect.left, right: menuRect.right,
                        bottom: menuRect.bottom, width: menuRect.width, height: menuRect.height },
                    cardBottom: cardRect.bottom,
                    // 说明文字必须完整落在菜单内（被卡片裁掉时这两个值会明显为负）
                    noteInsideMenu: noteRect.bottom <= menuRect.bottom + 1,
                    deleteInsideMenu: delRect.bottom <= menuRect.bottom + 1,
                    deleteVisible: delRect.width > 0 && delRect.height > 0,
                    viewport: { w: window.innerWidth, h: window.innerHeight },
                    menuScrollable: menu.scrollHeight > menu.clientHeight + 1
                };
            });

            // 菜单不能被卡片边界裁掉：说明与删除按钮都必须完整可见
            expect(geometry.noteInsideMenu).toBe(true);
            expect(geometry.deleteInsideMenu).toBe(true);
            expect(geometry.deleteVisible).toBe(true);

            // 不超出视口左右边界；底部越界时允许菜单内部滚动（需求 6.1）
            expect(geometry.menu.left).toBeGreaterThanOrEqual(0);
            expect(geometry.menu.right).toBeLessThanOrEqual(geometry.viewport.w + 1);
            if (geometry.menu.bottom > geometry.viewport.h + 1) {
                expect(geometry.menuScrollable).toBe(true);
            }

            if (theme.dark) {
                // 暗色（含极简暗色）不得出现白底菜单。极简亮色本来就是白色扁平外观，
                // 白底是主题本身的要求，不在禁止之列。
                const bg = geometry.bg;
                expect(bg).not.toBeNull();
                const isWhiteOpaque = bg.r >= 250 && bg.g >= 250 && bg.b >= 250 && bg.a >= 0.9;
                expect(isWhiteOpaque, `暗色下菜单背景不应是白底：${JSON.stringify(bg)}`).toBe(false);
            }
        });
    }
}

test('M-08 键盘：Escape 关闭菜单并把焦点还给"更多"按钮', async ({ page }) => {
    await openProviderMenu(page, MENU_THEMES[1], MENU_VIEWPORTS[0]);
    const card = page.locator('.provider-card[data-provider="openai"]');
    const menu = card.locator('.provider-more-menu');
    const trigger = card.locator('.provider-more > button');
    await expect(menu).toBeVisible();
    await expect(trigger).toHaveAttribute('aria-expanded', 'true');

    await page.keyboard.press('Escape');
    await expect(menu).toBeHidden();
    await expect(trigger).toHaveAttribute('aria-expanded', 'false');
    await expect(trigger).toBeFocused();
});

test('同一时间只允许一个提供商菜单打开', async ({ page }) => {
    await openProviderMenu(page, MENU_THEMES[0], MENU_VIEWPORTS[0]);
    const openai = page.locator('.provider-card[data-provider="openai"]');
    const deepseek = page.locator('.provider-card[data-provider="deepseek"]');

    await deepseek.locator('.provider-more > button').click();
    await expect(deepseek.locator('.provider-more-menu')).toBeVisible();
    await expect(openai.locator('.provider-more-menu')).toBeHidden();

    // 再次点击同一按钮应收起
    await deepseek.locator('.provider-more > button').click();
    await expect(deepseek.locator('.provider-more-menu')).toBeHidden();
});

test('M-06 贴近视口底部时菜单向上展开，而不是被裁掉', async ({ page }) => {
    // 矮视口 + 滚到底：卡片贴近底部，向下展开必然越界。
    await openProviderMenu(page, MENU_THEMES[0], { width: 1024, height: 420 });
    await page.evaluate(() => window.scrollTo(0, document.body.scrollHeight));
    await page.waitForTimeout(150);

    const card = page.locator('.provider-card[data-provider="deepseek"]');
    await card.locator('.provider-more > button').click();
    const menu = card.locator('.provider-more-menu');
    await expect(menu).toBeVisible();

    const info = await page.evaluate(() => {
        const card = document.querySelector('.provider-card[data-provider="deepseek"]');
        const menu = card.querySelector('.provider-more-menu');
        const trigger = card.querySelector('.provider-more > button');
        const menuRect = menu.getBoundingClientRect();
        const triggerRect = trigger.getBoundingClientRect();
        return {
            opensUp: menu.classList.contains('opens-up'),
            menuBottom: menuRect.bottom,
            menuTop: menuRect.top,
            triggerTop: triggerRect.top,
            viewportHeight: window.innerHeight,
            fullyInside: menuRect.top >= -1 && menuRect.bottom <= window.innerHeight + 1
        };
    });

    // 要么向上展开，要么至少完整落在视口内（内部滚动兜底）
    expect(info.opensUp || info.fullyInside).toBe(true);
    expect(info.menuTop).toBeGreaterThanOrEqual(-1);
    expect(info.menuBottom).toBeLessThanOrEqual(info.viewportHeight + 1);
});
