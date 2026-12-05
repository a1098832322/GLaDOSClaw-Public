const test = require('node:test');
const assert = require('node:assert/strict');
const h = require('../support/harness');

test('桌面端可确认重启自有后端并恢复工作界面', { timeout: 120000 }, async () => {
    const env = await h.createEnv();
    let ctx;
    const errors = [];
    try {
        ctx = await h.launch(env);
        const win = ctx.window;
        win.on('pageerror', error => errors.push(error.message));
        await h.waitForView(win, 'login.html');
        await h.login(win, env);
        await win.waitForSelector('#cap2Onboarding');
        await win.click('#cap2Onboarding .cap2ob-foot .btn');
        await win.waitForSelector('#cap2Onboarding', { state: 'detached' });
        await win.locator('[data-cap2="busy"]').click();
        const manager = win.getByRole('dialog').filter({ hasText: '服务状态：运行中' });
        await manager.getByRole('button', { name: '重启后台服务' }).click();
        const confirm = win.getByRole('dialog').filter({ hasText: '重启会中断正在进行的对话和任务' });
        await confirm.getByRole('button', { name: '重启后台服务', exact: true }).click();
        await win.waitForFunction(async () => (await window.glaDOS.getBackendStatus()).state === 'running', null, { timeout: 60000 });
        await manager.waitFor({ state: 'detached', timeout: 60000 });
        await win.locator('#backendOverlay').waitFor({ state: 'hidden', timeout: 15000 });
        const status = await win.evaluate(() => window.glaDOS.getBackendStatus());
        assert.equal(status.ownsProcess, true);
        assert.equal(await h.apiCheck(env), 401);
        await h.waitForView(win, 'login.html');
        await h.login(win, env);
        assert.ok(Array.isArray(await win.evaluate(() => window.Desk.api.get('/api/sessions'))));
        assert.deepEqual(errors, []);
    } finally {
        if (ctx) await h.quit(ctx.app);
        await h.cleanup(env);
    }
});
