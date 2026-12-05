const { test, expect } = require('@playwright/test');

async function start(page, { expert = false } = {}) {
    const state = { calls: [], errors: [], routeEnabled: false, routeConfig: null, models: [
        { name: 'GPT 主力', model: 'gpt-4o', provider: 'alpha', authorized: true, supportsVision: true },
        { name: '推理模型', model: 'deepseek-r1', provider: 'beta', authorized: true, supportsThinking: true },
        { name: '生图', model: 'image-v2', provider: 'alpha', authorized: true, type: 'image' },
        { name: '未授权模型', model: 'gpt-4o-mini', provider: 'locked', authorized: false },
    ] };
    if (expert) state.models.push({ name: '专家模型', model: 'expert-llm', provider: 'beta', authorized: true, supportsThinking: true });
    page.on('pageerror', (error) => state.errors.push(error.message));
    await page.addInitScript(() => {
        localStorage.setItem('deskApiBase', location.origin);
        window.glaDOS = {
            platform: 'darwin', getPrefs: async () => ({ prefs: { theme: 'dark', onboardingDone: true, notifications: {} } }),
            getAuthStatus: async () => ({ authenticated: true, authEnabled: false }), getBackendStatus: async () => ({ state: 'running' }),
            onPrefsChanged() {}, onBackendStateChange() {}, onWindowFocus() {}, onDeepLink() {}, rendererReady() {},
        };
    });
    await page.route('**/api/**', (route) => {
        const req = route.request(), uri = decodeURIComponent(new URL(req.url()).pathname);
        state.calls.push({ uri, method: req.method(), body: req.postData() ? req.postDataJSON() : null });
        let data = {
            '/api/models': state.models, '/api/config/model': { model: 'GPT 主力', ...(state.routeEnabled ? { desktopModelRouting: state.routeConfig || { enabled: true, fallbackModels: ['推理模型', '__AUTO__'], maxAttempts: 3, perModelTimeoutSeconds: 30, totalTimeoutSeconds: 180 } } : {}) }, '/api/config/agent': {},
            '/api/providers': [
                { name: 'alpha', displayName: 'Alpha Cloud', apiBase: 'https://alpha.test/v1', authorized: true },
                { name: 'beta', displayName: 'Beta', authorized: true },
                { name: 'locked', displayName: '未配置', authorized: false },
            ], '/api/sessions': expert ? [{ key: 'web:expert', metadata: { title: '专家对话', expertId: 'security', expertNameSnapshot: '安全专家' } }] : [],
            '/api/subagents': [], '/api/security/approvals': [], '/api/agents': { agents: expert ? [{ id: 'security', name: '安全专家', model: '专家模型', provider: 'beta', availableForIdentityChat: true }] : [] },
        }[uri] || {};
        if (expert && uri === '/api/sessions/web:expert') data = [];
        if (req.method() === 'PUT') {
            if (uri === '/api/config/model' && req.postDataJSON()?.desktopModelRouting) {
                state.routeEnabled = true;
                state.routeConfig = req.postDataJSON().desktopModelRouting;
            }
            data = { success: true };
        } else if (uri === '/api/config/model' && state.routeConfig) {
            data = { model: 'GPT 主力', desktopModelRouting: state.routeConfig };
        }
        return route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify(data) });
    });
    await page.goto(expert ? '/#chat?session=web%3Aexpert' : '/#chat');
    await expect(page.locator('[data-tool="model"] .chat-tool-label')).toHaveText(expert ? '专家 · 专家模型' : 'GPT 主力');
    page.searchState = state;
    return state;
}
test.afterEach(async ({ page }) => expect(page.searchState?.errors || []).toEqual([]));

test('composer and top model menus search fuzzy model IDs and providers, retaining per-turn/global semantics', async ({ page }) => {
    const state = await start(page);
    await page.locator('[data-tool="model"]').click();
    const search = page.getByRole('searchbox', { name: '搜索模型或提供商' });
    await expect(search).toBeFocused();
    await search.fill('dskr1');
    await expect(page.locator('.menu-item')).toHaveCount(1);
    await expect(page.locator('.menu-item')).toContainText('推理模型');
    await expect(page.locator('.menu-item')).toContainText('Beta');
    await search.press('Enter');
    await expect(page.locator('[data-tool="model"] .chat-tool-label')).toHaveText('覆盖 · 推理模型');
    expect(state.calls.filter((call) => call.method === 'PUT')).toHaveLength(0);
    await page.locator('[data-tool="model"]').click();
    await page.getByRole('searchbox', { name: '搜索模型或提供商' }).fill('gpt4o');
    await expect(page.getByRole('menuitemradio', { name: /GPT 主力/ })).toContainText('Alpha Cloud');
    await page.keyboard.press('Escape');
    await page.locator('[data-cap2="model"]').click();
    await search.fill('ALPH GPT4O');
    await expect(page.getByRole('menuitemradio', { name: /GPT 主力/ })).toContainText('Alpha Cloud');
    await expect(page.getByRole('menuitemradio', { name: /推理模型/ })).toHaveCount(0);
    await expect(page.getByRole('menuitemradio', { name: /管理模型/ })).toBeVisible();
    await search.press('ArrowUp');
    await expect(page.getByRole('menuitemradio', { name: /管理模型/ })).toBeFocused();
    await search.fill('zzzzzz');
    await expect(page.locator('.popover')).toContainText('没有匹配的模型');
    await expect(page.getByRole('menuitemradio', { name: /管理模型/ })).toBeVisible();
    await search.fill('mini');
    await expect(page.getByRole('menuitemradio', { name: /未授权模型/ })).toBeDisabled();
    await search.fill('deep r1');
    await search.press('ArrowDown');
    await page.keyboard.press('Enter');
    expect(state.calls.filter((call) => call.method === 'PUT').at(-1).body).toEqual({ model: '推理模型' });
});

test('expert conversations show the expert model source and make per-turn overrides explicit', async ({ page }) => {
    await start(page, { expert: true });
    const model = page.locator('[data-tool="model"]');
    await expect(model).toHaveAttribute('title', '跟随专家配置：专家模型（Beta）');
    await model.click();
    await expect(page.getByRole('menuitemradio', { name: '跟随专家配置' })).toContainText('专家模型 · Beta');
    await expect(page.getByRole('menuitemradio', { name: '跟随专家配置' })).toHaveAttribute('aria-checked', 'true');
    await page.getByRole('menuitemradio', { name: '推理模型' }).click();
    await expect(model.locator('.chat-tool-label')).toHaveText('覆盖 · 推理模型');
    await expect(model).toHaveAttribute('title', '本轮覆盖：推理模型（Beta）');
    await model.click();
    await page.getByRole('menuitemradio', { name: '恢复专家配置' }).click();
    await expect(model.locator('.chat-tool-label')).toHaveText('专家 · 专家模型');
});

test('settings default, vision and sub-agent model pickers support fuzzy search', async ({ page }) => {
    await start(page);
    await page.evaluate(() => Desk.nav('settings', { tab: 'model' }));
    await expect(page.getByRole('button', { name: '默认模型', exact: true })).toBeVisible();
    await page.getByRole('button', { name: '默认模型', exact: true }).click();
    const search = page.getByRole('searchbox', { name: '搜索模型、提供商或模型 ID' });
    await search.fill('dskr1');
    await expect(page.getByRole('menuitemradio', { name: /推理模型/ })).toBeVisible();
    await expect(page.getByRole('menuitemradio', { name: /GPT 主力/ })).toHaveCount(0);
    await page.keyboard.press('Escape');
    await page.getByText('其他模型配置', { exact: true }).click();
    await page.getByRole('button', { name: '识图模型', exact: true }).click();
    await expect(page.getByRole('searchbox', { name: '搜索模型、提供商或模型 ID' })).toBeVisible();
    await page.keyboard.press('Escape');
    await page.getByRole('button', { name: '子代理模型', exact: true }).click();
    await expect(page.getByRole('searchbox', { name: '搜索模型、提供商或模型 ID' })).toBeVisible();
});

test('desktop model routing keeps automatic selection and saves ordered fallback settings', async ({ page }) => {
    const state = await start(page);
    state.routeEnabled = true;
    await page.evaluate(() => Desk.nav('settings', { tab: 'model' }));
    await expect(page.getByText('对话模型自动路由', { exact: true })).toBeVisible();
    const routeDetails = page.locator('.set-details').filter({ hasText: '对话模型自动路由' });
    await page.getByText('对话模型自动路由', { exact: true }).click();
    await expect(routeDetails).toHaveAttribute('open', '');
    await expect(routeDetails).not.toContainText('首选路由模型');
    // 候选数只由备选列表决定：不能再出现"单轮最多尝试"这类会截断列表的上限。
    await expect(routeDetails).not.toContainText('单轮最多尝试');
    await expect(routeDetails).toContainText('最多 20 个');
    await expect(page.getByText('自动选择', { exact: true })).toBeVisible();
    const toggle = page.locator('.set-details').filter({ hasText: '对话模型自动路由' }).locator('input[type="checkbox"]');
    await expect(toggle).toBeChecked();
    const fallback = page.locator('.set-route-fallback-row').first().getByRole('button', { name: '路由模型' });
    await fallback.click();
    await page.getByRole('menuitemradio', { name: /GPT 主力/ }).click();
    await expect(routeDetails).toHaveAttribute('open', '');
    await expect(page.locator('.set-route-fallback-row').first().getByRole('button', { name: '路由模型' })).toContainText('GPT 主力');
    await page.locator('.set-route-fallback-row').nth(1).getByRole('button', { name: '路由模型' }).click();
    await page.getByRole('menuitemradio', { name: '自动选择', exact: true }).click();
    await expect(routeDetails).toHaveAttribute('open', '');
    const saved = state.calls.filter((call) => call.method === 'PUT').at(-1);
    expect(saved.body.desktopModelRouting.fallbackModels).toEqual(['GPT 主力', '__AUTO__']);
    expect(saved.body.desktopModelRouting).not.toHaveProperty('primaryModel');
    expect(saved.body.desktopModelRouting).not.toHaveProperty('maxAttempts');
});

test('fallback models can be reordered by dragging or keyboard and persist on reload', async ({ page }) => {
    const state = await start(page);
    state.routeEnabled = true;
    state.routeConfig = { enabled: true, fallbackModels: ['推理模型', '__AUTO__', 'GPT 主力'], maxAttempts: 3, perModelTimeoutSeconds: 30, totalTimeoutSeconds: 180 };
    await page.evaluate(() => Desk.nav('settings', { tab: 'model' }));
    await page.getByText('对话模型自动路由', { exact: true }).click();
    const rows = page.locator('.set-route-fallback-row');
    await expect(rows).toHaveCount(3);
    await rows.nth(0).locator('.set-route-drag').dragTo(rows.nth(2));
    await expect.poll(() => state.routeConfig.fallbackModels).toEqual(['__AUTO__', 'GPT 主力', '推理模型']);
    await expect(rows.nth(2).getByRole('button', { name: '路由模型' })).toContainText('推理模型');
    await rows.nth(2).locator('.set-route-drag').focus();
    await page.keyboard.press('ArrowUp');
    await expect.poll(() => state.routeConfig.fallbackModels).toEqual(['__AUTO__', '推理模型', 'GPT 主力']);
    await expect(rows.nth(1).locator('.set-route-drag')).toBeFocused();
    await page.reload();
    await page.evaluate(() => Desk.nav('settings', { tab: 'model' }));
    const details = page.locator('.set-details').filter({ hasText: '对话模型自动路由' });
    if (await details.getAttribute('open') === null) await page.getByText('对话模型自动路由', { exact: true }).click();
    await expect(rows.nth(0).getByRole('button', { name: '路由模型' })).toHaveText('自动选择');
    await expect(rows.nth(1).getByRole('button', { name: '路由模型' })).toContainText('推理模型');
    await expect(rows.nth(2).getByRole('button', { name: '路由模型' })).toContainText('GPT 主力');
});

test('legacy preferred model can be removed from the visible route list', async ({ page }) => {
    const state = await start(page);
    state.routeEnabled = true;
    // The backend exposes a legacy preferred model as an entry in fallbackModels.
    state.routeConfig = { enabled: true, primaryModel: '推理模型', fallbackModels: ['推理模型', 'GPT 主力'], maxAttempts: 3, perModelTimeoutSeconds: 30, totalTimeoutSeconds: 180 };
    await page.evaluate(() => Desk.nav('settings', { tab: 'model' }));
    await page.getByText('对话模型自动路由', { exact: true }).click();
    await page.getByRole('button', { name: '移除第 1 个备选模型' }).click();
    await expect.poll(() => state.routeConfig.fallbackModels).toEqual(['GPT 主力']);
    expect(state.routeConfig).not.toHaveProperty('primaryModel');
    await expect(page.locator('.set-route-fallback-row')).toHaveCount(1);
});

test('desktop model routing shows and enforces the twenty-model fallback limit', async ({ page }) => {
    const state = await start(page);
    state.routeEnabled = true;
    state.routeConfig = {
        enabled: true,
        fallbackModels: Array.from({ length: 20 }, (_, index) => `model-${index}`),
        maxAttempts: 3,
        perModelTimeoutSeconds: 30,
        totalTimeoutSeconds: 180,
    };
    await page.reload();
    await page.evaluate(() => Desk.nav('settings', { tab: 'model' }));
    const routeDetails = page.locator('.set-details').filter({ hasText: '对话模型自动路由' });
    await page.getByText('对话模型自动路由', { exact: true }).click();
    await expect(routeDetails).toContainText('最多 20 个');
    await expect(routeDetails).toContainText('已添加 20/20');
    await expect(routeDetails.getByRole('button', { name: '添加备选模型' })).toBeDisabled();
});

test('management combines fuzzy searches with provider, capability and authorization filters without changing defaults', async ({ page }) => {
    const state = await start(page);
    await page.evaluate(() => Desk.nav('settings', { tab: 'model' }));
    const search = page.getByRole('searchbox', { name: '搜索提供商与模型' });
    await expect(page.locator('.set-model-row')).toHaveCount(4);
    await search.fill('gpt4o');
    await expect(page.locator('.set-model-row')).toHaveCount(2);
    await page.getByRole('combobox', { name: '筛选提供商授权状态' }).selectOption('yes');
    await expect(page.locator('.set-model-row')).toHaveCount(1);
    await expect(page.locator('.set-model-row')).toHaveAttribute('data-model', 'GPT 主力');
    await search.fill('a cloud');
    await expect(page.locator('.set-model-row')).toHaveCount(2);
    await page.getByRole('combobox', { name: '筛选模型能力' }).selectOption('image');
    await expect(page.locator('.set-model-row')).toHaveCount(1);
    await expect(page.locator('.set-model-row')).toHaveAttribute('data-model', '生图');
    await page.getByRole('combobox', { name: '筛选提供商', exact: true }).selectOption('beta');
    await expect(page.locator('.set-prov')).toHaveCount(0);
    await expect(page.locator('.settings-section')).toContainText('没有匹配的提供商或模型');
    await page.getByRole('combobox', { name: '筛选提供商', exact: true }).selectOption('');
    await search.fill('');
    await page.getByRole('combobox', { name: '筛选模型能力' }).selectOption('thinking');
    await expect(page.locator('.set-model-row')).toHaveCount(1);
    await expect(page.locator('.set-model-row')).toHaveAttribute('data-model', '推理模型');
    await expect(page.getByRole('button', { name: '默认模型', exact: true })).toHaveText(/GPT 主力/);
    expect(state.calls.filter((call) => call.method !== 'GET')).toHaveLength(0);
    await page.locator('.set-prov-head').getByRole('button', { name: '编辑', exact: true }).click();
    await expect(page.getByRole('dialog')).toContainText('编辑提供商：beta');
    await page.getByRole('dialog').getByRole('button', { name: '取消', exact: true }).click();
    await page.screenshot({ path: 'test-results/model-management-search-dark.png' });
});
