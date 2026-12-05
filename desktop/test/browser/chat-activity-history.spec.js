const { test, expect } = require('@playwright/test');

const event = (phase, status) => ({ activityId: 'file1', kind: 'tool', label: 'write_file', phase, status, timestamp: 1000,
    fileChange: { path: 'src/login.js', op: 'write', before: '', after: 'export const login = true;', truncated: false } });

async function start(page, options = {}) {
    const state = { errors: [], reportRequests: 0, messages: options.empty ? [] : [
        { role: 'user', content: '添加登录功能', messageId: 'u1' },
        { role: 'assistant', content: '已添加登录页。', messageId: 'a1', executionEvents: [event('start', 'RUNNING'), event('end', 'SUCCEEDED')] },
    ] };
    page.on('pageerror', (error) => state.errors.push(error.message));
    await page.addInitScript((theme) => {
        localStorage.setItem('deskApiBase', location.origin);
        window.glaDOS = {
            platform: 'darwin', getPrefs: async () => ({ prefs: { theme, onboardingDone: true, notifications: {} } }),
            getAuthStatus: async () => ({ authenticated: true, authEnabled: false }), getBackendStatus: async () => ({ state: 'running' }),
            onPrefsChanged() {}, onBackendStateChange() {}, onWindowFocus() {}, onDeepLink() {}, rendererReady() {},
        };
    }, options.theme || 'dark');
    await page.route('**/api/**', async (route) => {
        const uri = decodeURIComponent(new URL(route.request().url()).pathname);
        if (uri.endsWith('/operation-report')) state.reportRequests++;
        const data = {
            '/api/sessions': [{ key: 'web:main', metadata: { title: '登录功能' } }], '/api/sessions/web:main': state.messages,
            '/api/models': [{ name: 'demo', authorized: true }], '/api/config/model': { model: 'demo' }, '/api/config/agent': {},
            '/api/subagents': [], '/api/security/approvals': [], '/api/agents': { agents: [] },
        }[uri] || {};
        return route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify(data) });
    });
    await page.goto('/#chat?session=web%3Amain');
    await expect(page.locator('.chat-sess')).toHaveCount(1);
    page.activityState = state;
    return state;
}
test.afterEach(async ({ page }) => expect(page.activityState?.errors || []).toEqual([]));
const panel = (page) => page.getByRole('complementary', { name: 'Agent 活动面板', includeHidden: true });

test('history shows observed deletions and incomplete scans without previewing deleted files', async ({ page }) => {
    const state = await start(page);
    state.messages[1].executionEvents = [
        { activityId: 'exec1', kind: 'tool', label: 'exec', phase: 'start', status: 'RUNNING' },
        { activityId: 'exec1', kind: 'tool', label: 'exec', phase: 'end', status: 'FAILED', workspaceDeletions: { deletedPaths: ['old.txt', 'nested/old.txt'], incomplete: true } },
    ];
    await page.reload();
    await expect(panel(page).locator('[data-file-path="old.txt"]')).toContainText('检测到删除');
    await expect(panel(page).locator('[data-file-path="nested/old.txt"]')).toBeVisible();
    await expect(panel(page).locator('[data-tool-name="exec"]')).toContainText('删除检测不完整');
    await panel(page).locator('[data-tool-name="exec"]').click();
    await expect(panel(page)).toContainText('并发修改无法准确归因');
    await expect(panel(page).locator('[data-file-path="old.txt"]').locator('..').getByRole('button', { name: '预览' })).toHaveCount(0);
});

test('incomplete history keeps file results unknown rather than claiming successful writes', async ({ page }) => {
    const state = await start(page, { theme: 'light' });
    state.messages[1].executionEvents = [event('start', 'RUNNING')];
    await page.reload();
    await expect(panel(page).locator('[data-tool-name="write_file"]')).toHaveAttribute('data-tool-status', 'unknown');
    await expect(panel(page).locator('[data-file-path="src/login.js"] [title="结果待确认"]')).toBeVisible();
});

test('agent activity no longer shows a user-facing session summary or calls the old endpoint', async ({ page }) => {
    const state = await start(page);
    await expect(panel(page)).not.toContainText('会话摘要');
    await expect(panel(page).locator('[data-role="operation-report"]')).toHaveCount(0);
    expect(state.reportRequests).toBe(0);
});
