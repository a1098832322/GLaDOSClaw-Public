const { test, expect } = require('@playwright/test');

// 技能包导入：选包 → 预检结构 → 选择同名策略 → 导入 → 刷新列表。
// 后端接口在本用例中被替换，重点是校验前端传了什么、把识别结果呈现成什么样。
async function start(page, options = {}) {
    const state = {
        errors: [], imports: [], skillLists: 0,
        skills: [{ name: 'alpha', source: 'workspace', description: '已有技能' }],
    };
    page.on('pageerror', (error) => state.errors.push(error.message));
    await page.addInitScript((zipBase64) => {
        localStorage.setItem('deskApiBase', location.origin);
        const bytes = Uint8Array.from(atob(zipBase64), (ch) => ch.charCodeAt(0));
        window.glaDOS = {
            platform: 'darwin',
            getPrefs: async () => ({ prefs: { theme: 'dark', onboardingDone: true, notifications: {} } }),
            getAuthStatus: async () => ({ authenticated: true, authEnabled: false }),
            getBackendStatus: async () => ({ state: 'running' }),
            onPrefsChanged() {}, onBackendStateChange() {}, onWindowFocus() {}, onDeepLink() {}, rendererReady() {},
            pickFiles: async (opts) => {
                window.__pickOptions = opts;
                return { ok: true, files: [{ name: 'bundle.zip', size: bytes.length, bytes }] };
            },
        };
    }, Buffer.from('PK\u0003\u0004fake-zip').toString('base64'));

    await page.route('**/api/**', async (route) => {
        const request = route.request();
        const path = decodeURIComponent(new URL(request.url()).pathname);
        if (path === '/api/skills/import') {
            const body = request.postDataJSON();
            state.imports.push(body);
            if (options.importError) {
                return route.fulfill({
                    status: 400, contentType: 'application/json',
                    body: JSON.stringify({ error: options.importError }),
                });
            }
            if (body.dryRun) {
                return route.fulfill({
                    status: 200, contentType: 'application/json',
                    body: JSON.stringify({
                        ok: true, dryRun: true, warnings: [],
                        skills: [
                            { name: 'alpha', source: 'bundle/alpha', description: '已有技能', files: 3, conflict: true, note: '' },
                            { name: 'beta', source: 'bundle/beta', description: '新技能', files: 2, conflict: false, note: '' },
                        ],
                    }),
                });
            }
            state.skills = [
                { name: 'alpha', source: 'workspace', description: '已有技能' },
                { name: 'alpha-2', source: 'workspace', description: '已有技能' },
                { name: 'beta', source: 'workspace', description: '新技能' },
            ];
            return route.fulfill({
                status: 200, contentType: 'application/json',
                body: JSON.stringify({
                    ok: true, dryRun: false,
                    installed: [{ name: 'alpha-2', source: 'bundle/alpha', replaced: false, files: 3 },
                        { name: 'beta', source: 'bundle/beta', replaced: false, files: 2 }],
                    skipped: [], warnings: [],
                }),
            });
        }
        if (path === '/api/skills' && request.method() === 'GET') {
            state.skillLists++;
            return route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify(state.skills) });
        }
        const fallback = { '/api/sessions': [], '/api/plugins': { plugins: [], nodeAvailable: true }, '/api/mcp': { enabled: false, servers: [] } };
        return route.fulfill({
            status: 200, contentType: 'application/json',
            body: JSON.stringify(fallback[path] ?? {}),
        });
    });
    await page.goto('/#capabilities?tab=skills');
    await expect(page.getByRole('tab', { name: '技能', exact: true })).toHaveAttribute('aria-selected', 'true');
    return state;
}

test('导入技能包：识别嵌套目录、提示同名冲突并按所选策略导入', async ({ page }) => {
    const state = await start(page);
    await expect(page.locator('.cap-card[data-name="alpha"]')).toContainText('已有技能');

    // 只有技能 Tab 有导入入口
    const importBtn = page.getByRole('button', { name: '导入技能包' });
    await expect(importBtn).toBeVisible();
    await importBtn.click();

    const modal = page.locator('.modal');
    await expect(modal.locator('.modal-head')).toHaveText('导入技能包');
    await expect(modal).toContainText('bundle.zip');
    await expect(modal).toContainText('识别到 2 个技能');
    // 包内路径与文件数是"结构被识别"的证据
    await expect(modal.locator('.cap-import-item[data-skill="alpha"]')).toContainText('包内路径 bundle/alpha');
    await expect(modal.locator('.cap-import-item[data-skill="alpha"]')).toContainText('3 个文件');
    await expect(modal.locator('.cap-import-item[data-skill="alpha"]')).toContainText('同名已存在');
    await expect(modal.locator('.cap-import-item[data-skill="beta"]')).toContainText('新增');

    // 预检请求带 dryRun，且 Base64 原样回传
    expect(state.imports[0].dryRun).toBe(true);
    expect(state.imports[0].filename).toBe('bundle.zip');
    expect(Buffer.from(state.imports[0].data, 'base64').toString()).toBe('PK\u0003\u0004fake-zip');

    await modal.getByLabel('同名技能处理方式').selectOption('overwrite');
    await modal.getByRole('button', { name: '导入', exact: true }).click();

    await expect(page.getByText('已导入 2 个技能', { exact: false })).toBeVisible();
    await expect.poll(() => state.imports.length).toBe(2);
    expect(state.imports[1]).toMatchObject({ dryRun: false, policy: 'overwrite', filename: 'bundle.zip' });

    // 导入后刷新列表，新技能可见
    await expect(page.locator('.cap-card[data-name="beta"]')).toContainText('新技能');
    await expect(page.locator('.cap-card[data-name="alpha-2"]')).toHaveCount(1);
    await expect.poll(() => state.skillLists).toBeGreaterThan(1);
    expect(state.errors).toEqual([]);
});

test('导入技能包：结构不合法时展示后端错误并保留弹窗', async ({ page }) => {
    const state = await start(page, { importError: '技能包里没有找到 SKILL.md。技能包应包含 <技能名>/SKILL.md，请检查压缩包内容。' });

    await page.getByRole('button', { name: '导入技能包' }).click();

    await expect(page.getByText('技能包里没有找到 SKILL.md', { exact: false })).toBeVisible();
    await expect(page.locator('.modal')).toHaveCount(0);
    expect(state.imports.length).toBe(1);
    expect(state.errors).toEqual([]);
});

test('导入入口只出现在技能页签', async ({ page }) => {
    const state = await start(page);
    await page.getByRole('tab', { name: 'MCP', exact: true }).click();
    await expect(page.getByRole('button', { name: '导入技能包' })).toBeHidden();
    await page.getByRole('tab', { name: '技能', exact: true }).click();
    await expect(page.getByRole('button', { name: '导入技能包' })).toBeVisible();
    expect(state.errors).toEqual([]);
});
