// 实际 Java ask_user 阻塞 → 桌面抽屉 → 自由切题并统一回传 → Agent 继续执行；不调用真实模型。
const test = require('node:test');
const assert = require('node:assert/strict');
const h = require('../support/harness');

test('ask_user：真实 Electron 中回答后工具恢复，取消问询会停止任务', { timeout: 120000 }, async () => {
    const env = await h.createEnv({ mockLlm: true });
    let ctx;
    const errors = [];
    try {
        ctx = await h.launch(env);
        const win = ctx.window;
        win.on('pageerror', (error) => errors.push(error.message));
        await h.waitForView(win, 'login.html');
        await h.login(win, env);
        await win.waitForSelector('#cap2Onboarding');
        await win.click('#cap2Onboarding .cap2ob-foot .btn');
        await win.waitForSelector('#cap2Onboarding', { state: 'detached' });
        await win.fill('.chat-input', '先询问用户再继续 [tool:ask_user]');
        await win.press('.chat-input', 'Enter');
        let drawer = win.getByRole('region', { name: 'AI 问询', exact: true });
        await drawer.getByRole('radio', { name: /^快速处理/ }).check({ timeout: 30000 });
        await drawer.getByRole('button', { name: '下一题', exact: true }).click();
        await drawer.getByRole('checkbox', { name: '稳定性', exact: true }).check();
        await drawer.getByRole('checkbox', { name: /^其他/ }).check();
        await drawer.getByRole('textbox', { name: '其他答案' }).fill('兼容旧配置');
        await drawer.getByRole('button', { name: '上一题', exact: true }).click();
        await drawer.getByRole('radio', { name: /^完整检查/ }).check();
        assert.equal((await win.evaluate(() => Desk.api.get('/api/agent/questions'))).questions[0].currentIndex, 0, '切题和修改草稿不会提前提交');
        await drawer.getByRole('button', { name: '下一题', exact: true }).click();
        assert.equal(await drawer.getByRole('textbox', { name: '其他答案' }).inputValue(), '兼容旧配置');
        await win.screenshot({ path: '/tmp/glados-desktop-ask-user-drawer.png' });
        await drawer.getByRole('button', { name: '提交答案', exact: true }).click();
        await win.waitForSelector('.chat-send:not([hidden])', { timeout: 30000 });
        await win.getByText('Mock 工具已执行完成。', { exact: false }).first().waitFor();
        const toolResult = env.mock.requests.flatMap((request) => request.messages || []).find((message) => message.role === 'tool' && String(message.content).includes('用户已回答'));
        assert.ok(toolResult, '模型拿到真实 ask_user 工具的作答结果');
        assert.match(toolResult.content, /完整检查/);
        assert.doesNotMatch(toolResult.content, /快速处理/);
        assert.match(toolResult.content, /稳定性/);
        assert.match(toolResult.content, /兼容旧配置/);
        assert.deepEqual((await win.evaluate(() => Desk.api.get('/api/agent/questions'))).questions, []);
        await win.click('.chat-new');
        await win.fill('.chat-input', '再次询问用户 [tool:ask_user]');
        await win.press('.chat-input', 'Enter');
        drawer = win.getByRole('region', { name: 'AI 问询', exact: true });
        await drawer.getByRole('button', { name: '取消并停止', exact: true }).click({ timeout: 30000 });
        await win.waitForSelector('.chat-send:not([hidden])', { timeout: 30000 });
        await drawer.waitFor({ state: 'hidden' });
        assert.deepEqual((await win.evaluate(() => Desk.api.get('/api/agent/questions'))).questions, []);
        assert.deepEqual(errors, []);
        console.log('Real ask_user tool resumed with selected + custom answers; cancellation cleared the pending question and stopped the run.');
    } finally {
        if (ctx) await h.quit(ctx.app);
        await h.cleanup(env);
    }
});
