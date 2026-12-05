const { test, expect } = require('@playwright/test');

async function openBoot(page, status, options = {}) {
    page.desktopErrors = [];
    page.on('pageerror', (error) => page.desktopErrors.push(error.message));
    await page.addInitScript(({ initial, options }) => {
        window.setupCalls = [];
        window.bootCompletions = [];
        window.glaDOS = {
            getBackendStatus: () => options.holdStatus ? new Promise((resolve) => { window.finishStatus = resolve; }) : Promise.resolve(initial),
            getPrefs: async () => ({ prefs: { theme: options.theme || 'dark' } }),
            completeBootAnimation: async (id) => { window.bootCompletions.push(id); return { ok: true }; },
            onBackendStateChange: (fn) => { window.backendState = fn; },
            initializeBackend: (credentials) => {
                window.setupCalls.push({ ...credentials });
                return new Promise((resolve) => { window.finishSetup = resolve; });
            },
            restartBackend: async () => ({ ok: true }),
            revealLog: () => { window.openedLog = true; },
        };
    }, { initial: status, options });
    await page.goto('/boot.html');
}

test.afterEach(async ({ page }) => expect(page.desktopErrors || []).toEqual([]));

test('clean installation displays account setup and validates password confirmation', async ({ page }) => {
    await openBoot(page, { state: 'stopped', reason: 'setup-required', message: '首次使用需要创建本机访问账号，并初始化配置和工作空间。' });
    await expect(page.getByRole('heading', { name: '欢迎使用 GLaDOS' })).toBeVisible();
    await expect(page.locator('#setupForm')).toBeVisible();
    await expect(page.locator('#setupUsername')).toHaveValue('admin');
    await expect(page.locator('#retryBtn')).toBeHidden();
    await page.locator('#setupPassword').fill('test-password-123');
    await page.locator('#setupConfirm').fill('different-password');
    await page.getByRole('button', { name: '初始化并进入应用' }).click();
    await expect(page.getByRole('alert')).toHaveText('两次输入的密码不一致。');
    expect(await page.evaluate(() => window.setupCalls.length)).toBe(0);
});

test('submission shows initialization progress, clears passwords, and offers retry after failure', async ({ page }) => {
    await openBoot(page, { state: 'stopped', reason: 'setup-required' });
    await page.locator('#setupPassword').fill('test-password-123');
    await page.locator('#setupConfirm').fill('test-password-123');
    await page.getByRole('button', { name: '初始化并进入应用' }).click();
    await expect(page.locator('#setupForm')).toBeHidden();
    await expect(page.locator('#bootDesc')).toContainText('正在初始化配置');
    await expect(page.locator('#setupPassword')).toHaveValue('');
    await expect(page.locator('#setupConfirm')).toHaveValue('');
    expect(await page.evaluate(() => window.setupCalls)).toEqual([{ username: 'admin', password: 'test-password-123' }]);
    await page.evaluate(() => window.finishSetup({ ok: false, reason: 'onboard-failed', error: '目录不可写，请检查权限后重试。' }));
    await expect(page.locator('#setupForm')).toBeVisible();
    await expect(page.locator('#bootDesc')).toHaveText('目录不可写，请检查权限后重试。');
    await expect(page.locator('#setupBtn')).toBeEnabled();
    await page.locator('#setupPassword').fill('new-password-456');
    await page.locator('#setupConfirm').fill('new-password-456');
    await page.locator('#setupBtn').click();
    expect(await page.evaluate(() => window.setupCalls.length)).toBe(2);
});

test('existing installation keeps normal startup and failure controls', async ({ page }) => {
    await openBoot(page, { state: 'starting', message: '正在启动 GLaDOS 后端服务…' });
    await expect(page.locator('#setupForm')).toBeHidden();
    await expect(page.locator('#bootIcon')).toBeVisible();
    await page.evaluate(() => window.backendState({ state: 'stopped', reason: 'no-java', message: '请安装 Java 17。' }));
    await expect(page.locator('#bootTitle')).toHaveText('未找到 Java 运行环境');
    await expect(page.locator('#retryBtn')).toBeVisible();
    await expect(page.locator('#setupForm')).toBeHidden();
    await page.getByRole('button', { name: '查看后端日志' }).click();
    expect(await page.evaluate(() => window.openedLog)).toBe(true);
});

test('setup fits minimum desktop window without clipping the submit button', async ({ page }) => {
    await page.setViewportSize({ width: 900, height: 600 });
    await openBoot(page, { state: 'stopped', reason: 'setup-required', message: '首次使用需要创建本机访问账号，并初始化配置和工作空间。' });
    await expect(page.locator('#setupBtn')).toBeInViewport();
    expect(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth)).toBe(true);
});


test('backend readiness finishes the logo before notifying navigation, including a fast reused backend', async ({ page }) => {
    await page.clock.install();
    await openBoot(page, { state: 'starting', startupId: 'boot-1' });
    const mark = page.locator('#bootIcon');
    await expect(mark).toHaveAttribute('data-state', 'loading');
    await page.clock.pauseAt(await page.evaluate(() => Date.now() + 1000));
    const firstAngle = await page.locator('.startup-ring').evaluate((el) => parseFloat(el.style.transform.slice(7)));
    await page.clock.runFor(800);
    const nextAngle = await page.locator('.startup-ring').evaluate((el) => parseFloat(el.style.transform.slice(7)));
    expect(nextAngle - firstAngle).toBeGreaterThan(340);
    expect(nextAngle - firstAngle).toBeLessThan(380);
    expect(await page.evaluate(() => window.bootCompletions)).toEqual([]);
    await page.evaluate(() => window.backendState({ state: 'running', startupId: 'boot-1' }));
    await expect(mark).toHaveAttribute('data-state', 'success');
    await expect(page.locator('#bootTitle')).toHaveText('后台服务已启动');
    await page.clock.runFor(340);
    expect(await page.locator('.startup-ring-scale').evaluate((el) => Number(el.style.transform.slice(6, -1)))).toBeGreaterThan(1.12);
    expect(Number(await page.locator('.startup-core-dark').evaluate((el) => el.style.opacity))).toBeLessThan(.01);
    await page.clock.runFor(500);
    const opacity = Number(await page.locator('.startup-core-dark').evaluate((el) => el.style.opacity));
    expect(opacity).toBeGreaterThan(0);
    expect(opacity).toBeLessThan(1);
    expect(await page.evaluate(() => window.bootCompletions)).toEqual([]);
    await page.clock.runFor(400);
    await expect(mark).toHaveAttribute('data-state', 'success');
    await expect(page.locator('.startup-core-dark')).toHaveCSS('opacity', '1');
    await expect(page.locator('.startup-eye')).toHaveCSS('opacity', '0');
    expect(await page.evaluate(() => window.bootCompletions)).toEqual([]);
    await page.clock.runFor(220);
    const opening = await page.locator('.startup-eye').evaluate((el) => Number(el.style.transform.slice(7, -1)));
    expect(opening).toBeGreaterThan(0);
    expect(opening).toBeLessThan(1);
    await expect(mark).toHaveAttribute('data-state', 'success');
    expect(await page.evaluate(() => window.bootCompletions)).toEqual([]);
    await page.clock.runFor(220);
    await expect(mark).toHaveAttribute('data-state', 'ready');
    await expect(page.locator('#bootTitle')).toHaveText('GLaDOS 已就绪');
    await expect(page.locator('.startup-core-dark')).toHaveCSS('opacity', '1');
    await expect(page.locator('.startup-eye')).toHaveCSS('opacity', '1');
    expect(await page.locator('.startup-eye').evaluate((el) => el.style.transform)).toBe('scaleY(1)');
    await page.clock.runFor(400);
    expect(await page.evaluate(() => window.bootCompletions)).toEqual(['boot-1']);
    const finalRotation = await page.locator('.startup-ring').evaluate((el) => el.style.transform);
    await page.clock.runFor(1500);
    expect(await page.locator('.startup-ring').evaluate((el) => el.style.transform)).toBe(finalRotation);
    await page.evaluate(() => window.backendState({ state: 'running', startupId: 'boot-1' }));
    expect(await page.evaluate(() => window.bootCompletions)).toEqual(['boot-1']);

    await page.goto('about:blank');
    await openBoot(page, { state: 'running', startupId: 'already-running' });
    await page.clock.runFor(2100);
    expect(await page.evaluate(() => window.bootCompletions)).toEqual(['already-running']);
});

test('failure during eye opening cancels success handoff, drops shards, and keeps the final alert above the title', async ({ page }) => {
    await page.clock.install();
    await openBoot(page, { state: 'starting', startupId: 'old' });
    await page.evaluate(() => window.backendState({ state: 'running', startupId: 'old' }));
    await page.clock.runFor(1450);
    await expect(page.locator('.startup-eye')).toHaveCSS('opacity', '1');
    await page.evaluate(() => window.backendState({ state: 'stopped', reason: 'crashed', message: '服务意外退出。', startupId: 'failed' }));
    await page.clock.runFor(2200);
    await expect(page.locator('#bootIcon')).toHaveAttribute('data-state', 'failed');
    await expect(page.locator('#bootTitle')).toHaveText('后端进程已退出');
    await expect(page.locator('.startup-failure-fragment')).toHaveCount(16);
    // 只检查失败动画结束后的稳定状态，不依赖中间帧的固定时序。
    await expect(page.locator('.startup-failure-badge')).toHaveCSS('visibility', 'visible');
    await expect(page.locator('.startup-failure-badge')).toHaveCSS('opacity', '1');
    await expect(page.locator('.startup-eye')).toHaveCSS('opacity', '0');
    await expect(page.locator('#retryBtn')).toBeVisible();
    expect(await page.evaluate(() => window.bootCompletions)).toEqual([]);
    const titleTop = await page.locator('#bootTitle').evaluate((el) => el.getBoundingClientRect().top);
    await page.clock.runFor(400);
    await expect(page.locator('.startup-failure-badge')).toHaveCSS('visibility', 'visible');
    expect(await page.locator('#bootTitle').evaluate((el) => el.getBoundingClientRect().top)).toBe(titleTop);
    await page.locator('#retryBtn').click();
    await expect(page.locator('#bootIcon')).toHaveAttribute('data-state', 'loading');
    await page.evaluate(() => window.backendState({ state: 'running', startupId: 'new' }));
    await expect(page.locator('.startup-eye')).toHaveCSS('opacity', '0');
    await page.clock.runFor(2100);
    expect(await page.evaluate(() => window.bootCompletions)).toEqual(['new']);
});

test('timeout grows a web, decelerates in stages, and retains retry and logs in the light theme', async ({ page }) => {
    await page.clock.install();
    await openBoot(page, { state: 'starting', startupId: 'waiting' }, { theme: 'light' });
    await page.clock.runFor(200);
    await page.evaluate(() => window.backendState({ state: 'stopped', reason: 'timeout', message: '后台服务未在 45 秒内就绪。', startupId: 'timeout' }));
    await page.clock.runFor(800);
    await expect(page.locator('#bootIcon')).toHaveAttribute('data-state', 'timeout');
    await expect(page.locator('.startup-web')).toHaveCSS('opacity', '1');
    await expect(page.locator('.startup-timeout-symbol')).toHaveCount(0);
    await expect(page.locator('.startup-failed-symbol')).toHaveCount(0);
    await expect(page.locator('#bootTitle')).toHaveText('后端启动超时');
    await expect(page.locator('#retryBtn')).toBeVisible();
    await expect(page.locator('#logBtn')).toBeVisible();
    expect(await page.evaluate(() => window.bootCompletions)).toEqual([]);
    const earlyRotation = await page.locator('.startup-ring').evaluate((el) => el.style.transform);
    await page.clock.runFor(800);
    const lateRotation = await page.locator('.startup-ring').evaluate((el) => el.style.transform);
    expect(lateRotation).not.toBe(earlyRotation);
    await page.clock.runFor(1000);
    const settledRotation = await page.locator('.startup-ring').evaluate((el) => el.style.transform);
    await page.clock.runFor(1000);
    expect(await page.locator('.startup-ring').evaluate((el) => el.style.transform)).toBe(settledRotation);
});

test('a late initial status cannot overwrite a newer backend event', async ({ page }) => {
    await openBoot(page, { state: 'starting' }, { holdStatus: true });
    await page.evaluate(() => window.backendState({ state: 'stopped', reason: 'no-java' }));
    await page.evaluate(() => window.finishStatus({ state: 'starting' }));
    await expect(page.locator('#bootTitle')).toHaveText('未找到 Java 运行环境');
    await expect(page.locator('#retryBtn')).toBeVisible();
});

test('reduced motion keeps readiness handoff without rotation or pulsing', async ({ page }) => {
    await page.emulateMedia({ reducedMotion: 'reduce' });
    await page.clock.install();
    await openBoot(page, { state: 'starting', startupId: 'reduced' });
    await page.clock.runFor(800);
    expect(await page.locator('.startup-ring').evaluate((el) => el.style.transform)).toBe('rotate(0deg)');
    await page.evaluate(() => window.backendState({ state: 'running', startupId: 'reduced' }));
    await expect(page.locator('#bootIcon')).toHaveAttribute('data-state', 'ready');
    expect(await page.locator('.startup-ring-scale').evaluate((el) => el.style.transform)).toBe('scale(1)');
    expect(await page.locator('.startup-eye').evaluate((el) => el.style.transform)).toBe('scaleY(1)');
    await expect(page.locator('.startup-eye')).toHaveCSS('opacity', '1');
    await page.clock.runFor(400);
    expect(await page.evaluate(() => window.bootCompletions)).toEqual(['reduced']);
});
