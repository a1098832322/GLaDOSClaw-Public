const test = require('node:test');
const assert = require('node:assert/strict');
const fs = require('fs');
const path = require('path');
const h = require('../support/harness');

test('侧栏助手：启用、真实模型请求、导航、清空和恢复入口', async () => {
    const env = await h.createEnv({ mockLlm: true });
    fs.writeFileSync(path.join(env.userData, 'preferences.json'), JSON.stringify({ onboardingDone: true }));
    let ctx;
    try {
        ctx = await h.launch(env);
        const win = ctx.window;
        await h.waitForView(win, 'login.html');
        await h.login(win, env);
        const unauthenticated = await fetch(`${env.baseUrl}/api/desktop-assistant/ask`, {
            method: 'POST', headers: { 'content-type': 'application/json' }, body: JSON.stringify({ question: '你好' }),
        });
        assert.equal(unauthenticated.status, 401);
        await win.getByRole('button', { name: '打开使用助手' }).click();
        await win.waitForSelector('.assistant-panel');
        assert.equal(await win.locator('.assistant-launcher').count(), 0);
        assert.equal(await win.locator('[aria-label="助手使用的模型"]').count(), 0);
        await win.evaluate(() => {
            const original = Desk.api.post;
            Desk.api.post = async (path, body) => {
                if (path === '/api/desktop-assistant/ask') await new Promise(resolve => setTimeout(resolve, 250));
                return original(path, body);
            };
        });
        await win.fill('.assistant-compose textarea', '在哪里设置模型？');
        await win.click('.assistant-compose button');
        await win.locator('.assistant-message.pending[aria-label="正在思考"]').waitFor();
        assert.equal(await win.locator('.assistant-compose button').isDisabled(), true);
        await win.waitForSelector('.assistant-message.bot', { timeout: 30000 });
        assert.equal(await win.locator('.assistant-message.pending').count(), 0);
        assert.ok(env.mock.requests.some(r => r.messages.some(m => m.content === '在哪里设置模型？')));
        assert.ok(env.mock.requests.every(r => !r.tools || r.tools.length === 0));
        await win.fill('.assistant-compose textarea', '然后呢？');
        await win.click('.assistant-compose button');
        await win.locator('.assistant-message.bot').nth(1).waitFor();
        assert.ok(env.mock.requests.some(r => r.messages.some(m => m.content === '在哪里设置模型？')
            && r.messages.some(m => m.content === '然后呢？')));
        await win.getByRole('button', { name: '模型设置', exact: true }).click();
        await win.waitForURL(/tab=model/);
        await win.getByRole('button', { name: '清空对话' }).click();
        assert.equal(await win.locator('.assistant-message').count(), 0);
        await win.getByRole('button', { name: '收起助手' }).click();
        await win.waitForSelector('.assistant-panel', { state: 'hidden' });
        await win.getByRole('button', { name: '打开使用助手', exact: true }).click();
        await win.evaluate(() => Desk.theme.apply('dark'));
        await ctx.app.evaluate(({ BrowserWindow }) => BrowserWindow.getAllWindows()[0].setSize(800, 600));
        await win.screenshot({ path: '/tmp/glados-assistant-dark.png' });
        await win.reload();
        await win.getByRole('button', { name: '打开使用助手' }).click();
        await win.waitForSelector('.assistant-panel', { state: 'visible' });
        assert.equal((await win.evaluate(() => window.glaDOS.getPrefs())).prefs.assistantEnabled, true);
    } finally {
        if (ctx) await h.quit(ctx.app);
        await h.cleanup(env);
    }
});

test('首次引导完成后默认显示助手，模型检测不会重复询问启用', async () => {
    const env = await h.createEnv({ mockLlm: true });
    let ctx;
    try {
        ctx = await h.launch(env);
        const win = ctx.window;
        await h.waitForView(win, 'login.html');
        await h.login(win, env);
        await win.waitForSelector('[data-ob-step="3"][data-model="mock-model"]');
        await win.click('[data-ob="finish"]');
        await win.waitForSelector('#cap2Onboarding', { state: 'detached' });
        assert.equal(await win.locator('.modal').filter({ hasText: '启用使用助手？' }).count(), 0);
        await win.getByRole('button', { name: '打开使用助手' }).waitFor();
        await win.evaluate(() => Desk.onboarding.start());
        await win.waitForSelector('[data-ob-step="3"][data-model="mock-model"]');
        await win.click('[data-ob="probe"]');
        await win.locator('[data-ob="probe-result"]').filter({ hasText: '连接正常' }).waitFor();
        await win.click('[data-ob="finish"]');
        await win.waitForSelector('#cap2Onboarding', { state: 'detached' });
        assert.equal(await win.locator('.modal').filter({ hasText: '启用使用助手？' }).count(), 0);
        await win.getByRole('button', { name: '打开使用助手' }).click();
        await win.waitForSelector('.assistant-panel');
        assert.equal(await win.evaluate(() => Desk.state.prefs.assistantEnabled), true);
        assert.equal((await win.evaluate(() => window.glaDOS.getPrefs())).prefs.assistantEnabled, true);
    } finally {
        if (ctx) await h.quit(ctx.app);
        await h.cleanup(env);
    }
});

test('助手从其他页面查询模型状态并提示跟随主对话模型', async () => {
    const env = await h.createEnv({ mockLlm: true });
    fs.writeFileSync(path.join(env.userData, 'preferences.json'), JSON.stringify({ onboardingDone: true }));
    let ctx;
    try {
        ctx = await h.launch(env);
        const win = ctx.window;
        await h.waitForView(win, 'login.html');
        await h.login(win, env);
        await win.evaluate(() => Desk.nav('knowledge'));
        await win.getByRole('button', { name: '打开使用助手', exact: true }).click();
        await win.getByText('端内助手默认使用当前主对话模型。需要更换模型时，请前往“模型设置”。').waitFor();
        assert.equal(await win.getByRole('button', { name: '添加对话模型', exact: true }).count(), 0);
        assert.equal(await win.getByRole('button', { name: '模型设置', exact: true }).count(), 1);
        await win.getByRole('button', { name: '查看模型', exact: true }).click();
        await win.locator('.assistant-message.bot').filter({ hasText: 'mock-model' }).waitFor();
    } finally {
        if (ctx) await h.quit(ctx.app);
        await h.cleanup(env);
    }
});

test('助手分析日志前展示可编辑脱敏预览，并在确认后发送', async () => {
    const env = await h.createEnv({ mockLlm: true });
    fs.writeFileSync(path.join(env.userData, 'preferences.json'), JSON.stringify({ onboardingDone: true }));
    let ctx;
    try {
        ctx = await h.launch(env);
        const win = ctx.window;
        await h.waitForView(win, 'login.html');
        await h.login(win, env);
        await win.getByRole('button', { name: '打开使用助手', exact: true }).click();
        await win.getByRole('button', { name: '分析日志', exact: true }).click();
        const dialog = win.getByRole('dialog', { name: '' }).filter({ hasText: '分析日志并发现问题' });
        await dialog.getByLabel('脱敏日志预览').waitFor();
        await dialog.locator('[role="status"]').filter({ hasText: '请选择日志来源' }).waitFor();
        assert.equal(await dialog.getByLabel('脱敏日志预览').inputValue(), '');
        await dialog.getByRole('button', { name: '发送分析' }).click();
        await dialog.getByRole('alert').filter({ hasText: '请先读取' }).waitFor();
        await dialog.getByRole('button', { name: '读取日志' }).click();
        await dialog.locator('[role="status"]').filter({ hasText: '已读取' }).waitFor();
        await dialog.getByLabel('日志类型').selectOption('shell');
        assert.equal(await dialog.getByLabel('脱敏日志预览').inputValue(), '');
        await dialog.getByRole('button', { name: '读取日志' }).click();
        await dialog.locator('[role="status"]').filter({ hasText: '已读取' }).waitFor();
        await dialog.getByLabel('脱敏日志预览').fill('ERROR apiKey=secret-log-value user@example.com C:\\Users\\alice\\a.log\n发现问题：连接超时');
        await dialog.getByRole('button', { name: '发送分析' }).click();
        const sanitized = await dialog.getByLabel('脱敏日志预览').inputValue();
        assert.ok(!sanitized.includes('secret-log-value'));
        assert.ok(!sanitized.includes('user@example.com'));
        assert.ok(!sanitized.includes('alice'));
        await win.getByRole('button', { name: '发送分析', exact: true }).last().click();
        await win.locator('.assistant-message.bot').filter({ hasText: 'Mock 回复' }).last().waitFor();
        await win.getByRole('button', { name: '整理反馈草稿' }).click();
        const draft = win.getByRole('dialog', { name: '' }).filter({ hasText: '整理反馈草稿' });
        assert.match(await draft.getByLabel('内容').inputValue(), /助手分析：/);
        await draft.getByRole('button', { name: '关闭', exact: true }).click();
        assert.ok(!JSON.stringify(env.mock.requests).includes('secret-log-value'));
        assert.ok(!JSON.stringify(env.mock.requests).includes('user@example.com'));
        assert.ok(env.mock.requests.some(r => r.messages.some(m => m.content.includes('连接超时'))));
    } finally {
        if (ctx) await h.quit(ctx.app);
        await h.cleanup(env);
    }
});

test('助手通过独立表单配置代理并重启后端，密码不进入模型请求', async () => {
    const env = await h.createEnv({ mockLlm: true });
    fs.writeFileSync(path.join(env.userData, 'preferences.json'), JSON.stringify({ onboardingDone: true }));
    let ctx;
    try {
        ctx = await h.launch(env);
        const win = ctx.window;
        await h.waitForView(win, 'login.html');
        await h.login(win, env);
        await win.getByRole('button', { name: '打开使用助手', exact: true }).click();
        await win.getByRole('button', { name: '配置代理', exact: true }).click();
        const dialog = win.getByRole('dialog', { name: '' }).filter({ hasText: '配置网络代理' });
        await dialog.getByLabel('代理方式').selectOption('direct');
        await dialog.getByRole('button', { name: '保存并重启' }).click();
        await win.getByRole('button', { name: '确认保存', exact: true }).click();
        await dialog.waitFor({ state: 'hidden', timeout: 30000 });
        const prefs = await win.evaluate(() => window.glaDOS.getPrefs());
        assert.equal(prefs.prefs.proxy.enabled, false);
        assert.ok(!JSON.stringify(env.mock.requests).includes('代理密码'));
    } finally {
        if (ctx) await h.quit(ctx.app);
        await h.cleanup(env);
    }
});
