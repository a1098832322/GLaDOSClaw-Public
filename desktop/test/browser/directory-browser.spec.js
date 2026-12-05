const { test, expect } = require('@playwright/test');

const HOME = { win32: 'C:\\Users\\test', darwin: '/Users/test' };

/**
 * 设置页「默认工作空间」的三种选择方式：
 * - 原生对话框（macOS / Windows 主路径）
 * - 应用内 DirPicker（Windows 大目录兜底）
 * - 手动输入路径（最后兜底）
 */
async function start(page, options = {}) {
    const platform = options.platform || 'win32';
    const home = HOME[platform] || HOME.darwin;
    const sep = platform === 'win32' ? '\\' : '/';
    const join = (...parts) => parts.join(sep);
    const dirs = options.dirs || {
        [home]: ['project', 'archive'],
        [join(home, 'project')]: ['src'],
        [join(home, 'project', 'src')]: [],
        [join(home, 'archive')]: [],
    };
    const failing = new Set(options.failing || []);
    const state = { calls: [], prefs: {}, reports: [], picked: [], slow: null };

    await page.addInitScript(({ platform, prefs }) => {
        localStorage.setItem('deskApiBase', location.origin);
        window.__prefs = { theme: 'dark', onboardingDone: true, notifications: {}, workspacePickerPath: '', ...prefs };
        window.glaDOS = {
            platform,
            getPrefs: async () => ({ prefs: window.__prefs }),
            setPrefs: async (patch) => { window.__prefs = { ...window.__prefs, ...patch }; return { ok: true, prefs: window.__prefs }; },
            pickDirectory: async (defaultPath) => {
                window.__picked = defaultPath || '';
                return { ok: true, path: '/picked/by/native' };
            },
            reportDirectoryPick: (entry) => { window.__reports = (window.__reports || []).concat([entry]); return { ok: true }; },
            onPickDirectorySlow: (cb) => { window.__slow = cb; return () => { window.__slow = null; }; },
            getAuthStatus: async () => ({ authEnabled: false, authenticated: true, username: 'test' }),
            getBackendStatus: async () => ({ state: 'running' }),
            onPrefsChanged() {}, onBackendStateChange() {}, onWindowFocus() {}, onDeepLink() {}, rendererReady() {},
        };
    }, { platform, prefs: { defaultWorkspacePath: options.defaultWorkspacePath || '' } });

    await page.route('**/api/**', async (route) => {
        const request = route.request();
        const url = new URL(request.url());
        const uri = url.pathname;
        const path = url.searchParams.get('path') || '';
        const reply = (data, status = 200) => route.fulfill({ status, contentType: 'application/json', body: JSON.stringify(data) });
        state.calls.push({ uri, method: request.method(), path });

        if (uri === '/api/fs/list') {
            const target = path === '~' ? home : path;
            if (failing.delete(target)) return reply({ ok: false, code: 'PATH_NOT_ACCESSIBLE', error: '目录不存在或无权访问' }, 500);
            const names = dirs[target];
            if (!names) return reply({ ok: false, code: 'PATH_NOT_ACCESSIBLE', error: '目录不存在或无权访问' }, 404);
            return reply({
                ok: true, path: target, truncated: !!options.truncated, scanned: names.length,
                entries: names.map((name) => ({ name, type: 'directory', size: 0, lastModified: 1731456000000 })),
                roots: [{ name: '主目录', path: home }],
            });
        }
        if (uri === '/api/fs/stat') {
            const target = path === '~' ? home : path;
            if (!dirs[target]) return reply({ ok: false, code: 'PATH_NOT_ACCESSIBLE', error: '目录不存在或无权访问' }, 404);
            return reply({
                ok: true, path: target, exists: true, isDirectory: true, readable: true, writable: true,
                entryCount: options.entryCount || 0, entryCountTruncated: false,
            });
        }
        if (uri === '/api/fs/mkdir') {
            const body = request.postDataJSON();
            dirs[`${body.path}${sep}${body.name}`] = [];
            return reply({ ok: true, created: `${body.path}${sep}${body.name}` });
        }
        if (uri === '/api/config/agent') return reply({ workspace: home });
        if (uri === '/api/models') return reply([]);
        return reply({});
    });

    await page.goto('/#/settings?tab=appearance');
    await expect(page.getByRole('textbox', { name: '默认工作空间路径' })).toBeVisible();
    state.dirs = dirs;
    return state;
}

const readPrefs = (page) => page.evaluate(() => window.__prefs);

test('Windows 上用应用内选择器逐层浏览并写回默认工作空间', async ({ page }) => {
    const state = await start(page, { platform: 'win32', defaultWorkspacePath: 'C:\\Users\\test' });

    await page.getByRole('button', { name: '浏览', exact: true }).click();
    const dialog = page.locator('.modal').filter({ hasText: '选择默认工作空间' });
    await expect(dialog).toBeVisible();
    await expect(dialog.locator('.dp-row[data-kind="dir"]')).toHaveCount(2);
    // 只列一层：首屏一个请求，路径就是当前工作空间
    expect(state.calls.filter((call) => call.uri === '/api/fs/list').map((call) => call.path)).toEqual(['C:\\Users\\test']);

    await dialog.locator('.dp-row', { hasText: 'project' }).click();
    await expect(dialog.locator('.dp-row[data-kind="dir"]')).toHaveCount(1);
    await expect(dialog.locator('.dp-row[data-kind="dir"]')).toContainText('src');
    expect(state.calls.filter((call) => call.uri === '/api/fs/list').map((call) => call.path))
        .toEqual(['C:\\Users\\test', 'C:\\Users\\test\\project']);

    await dialog.getByRole('button', { name: '选择此目录' }).click();
    await expect(page.locator('.modal-backdrop')).toHaveCount(0);
    await expect.poll(async () => (await readPrefs(page)).defaultWorkspacePath).toBe('C:\\Users\\test\\project');
    expect(await page.evaluate(() => window.__reports.map((entry) => entry.method))).toEqual(['browse']);
    await expect(page.getByText('默认工作空间已设置')).toBeVisible();
});

test('目录加载失败显示错误条，重试后恢复列表', async ({ page }) => {
    const state = await start(page, {
        platform: 'win32',
        defaultWorkspacePath: 'C:\\Users\\test',
        failing: ['C:\\Users\\test\\archive'],
    });

    await page.getByRole('button', { name: '浏览', exact: true }).click();
    const dialog = page.locator('.modal').filter({ hasText: '选择默认工作空间' });
    await dialog.locator('.dp-row', { hasText: 'archive' }).click();

    const error = dialog.locator('.dp-error');
    await expect(error).toBeVisible();
    await expect(error).toContainText('目录不存在或无权访问');
    await expect(dialog.getByRole('button', { name: '选择此目录' })).toBeDisabled();

    await error.getByRole('button', { name: '重试' }).click();
    await expect(dialog.locator('.dp-error')).toBeHidden();
    await expect(dialog.locator('.dp-row[data-kind="dir"]')).toHaveCount(0);
    await expect(dialog.locator('.dp-row[data-kind="up"]')).toBeVisible();
    expect(state.calls.some((call) => call.uri === '/api/fs/list' && call.path === 'C:\\Users\\test\\archive')).toBe(true);
});

test('手动输入合法路径后写回默认工作空间', async ({ page }) => {
    const state = await start(page, { platform: 'darwin' });
    await expect(page.getByRole('button', { name: '浏览', exact: true })).toHaveCount(0);

    const input = page.getByRole('textbox', { name: '默认工作空间路径' });
    await input.fill('/Users/test/project');
    await input.press('Enter');

    await expect.poll(async () => (await readPrefs(page)).defaultWorkspacePath).toBe('/Users/test/project');
    expect(state.calls.some((call) => call.uri === '/api/fs/stat' && call.path === '/Users/test/project')).toBe(true);
    expect(await page.evaluate(() => window.__reports.map((entry) => entry.method))).toEqual(['manual']);
    await expect(page.getByRole('textbox', { name: '默认工作空间路径' })).toHaveValue('/Users/test/project');
});

test('手动输入非法路径只报错不写回', async ({ page }) => {
    const state = await start(page, { platform: 'darwin' });
    const input = page.getByRole('textbox', { name: '默认工作空间路径' });
    await input.fill('/Users/test/not-exists');
    await input.press('Enter');

    await expect(page.locator('.set-inline-err[data-role="workspace-err"]')).toBeVisible();
    await expect(page.locator('.set-inline-err[data-role="workspace-err"]')).toContainText('目录不存在或无权访问');
    expect((await readPrefs(page)).defaultWorkspacePath).toBe('');
    expect(state.calls.some((call) => call.uri === '/api/fs/stat')).toBe(true);
    await expect(page.getByRole('textbox', { name: '默认工作空间路径' })).toHaveValue('/Users/test/not-exists');
});

test('大目录在打开系统对话框前提示改用应用内浏览', async ({ page }) => {
    await start(page, { platform: 'win32', defaultWorkspacePath: 'C:\\Users\\test', entryCount: 80000 });

    await page.getByRole('button', { name: '选择文件夹', exact: true }).click();
    await expect(page.locator('.modal-head')).toContainText('该目录较大');
    await expect(page.locator('.modal-body')).toContainText('超过 5 万');

    await page.getByRole('button', { name: '改用应用内浏览' }).click();
    await expect(page.locator('.modal').filter({ hasText: '选择默认工作空间' })).toBeVisible();
    expect(await page.evaluate(() => window.__picked)).toBeUndefined();
});

test('原生对话框长时间无响应时提示改用浏览', async ({ page }) => {
    await start(page, { platform: 'win32' });
    await page.evaluate(() => window.__slow && window.__slow({ elapsedMs: 30000 }));
    await expect(page.getByText('系统文件夹对话框已等待 30 秒，可关闭它并改用「浏览」。')).toBeVisible();
});
