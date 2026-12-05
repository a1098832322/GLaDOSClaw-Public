// 真实 file:// Electron 渲染器 + 带鉴权的 Java 后端，确认手册图片不依赖浏览器相对路径。
const test = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const h = require('../support/harness');

test('用户手册：全部截图经真实桌面代理加载，可关闭后重新打开', { timeout: 120000 }, async () => {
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
        assert.ok(win.url().startsWith('file://'));
        await win.evaluate(() => { Desk.theme.apply('dark'); Desk.settingsAbout.openGuide(); });
        const text = fs.readFileSync(path.resolve(__dirname, '../../../user_guide.md'), 'utf8');
        const expected = [...text.matchAll(/!\[[^\]]*\]\(docs\/guide-images\//g)].length;
        const deadline = Date.now() + 20000;
        let loaded = 0;
        do {
            loaded = await win.locator('.set-guide img').evaluateAll((imgs) => imgs.filter((img) => img.complete && img.naturalWidth > 0 && img.src.startsWith('blob:')).length);
            if (loaded === expected) break;
            await new Promise((resolve) => setTimeout(resolve, 100));
        } while (Date.now() < deadline);
        assert.equal(loaded, expected);
        await win.locator('.set-guide img').first().scrollIntoViewIfNeeded();
        await win.getByRole('dialog').screenshot({ path: '/tmp/glados-user-guide-fixed.png' });
        await win.getByRole('dialog').getByRole('button', { name: '关闭', exact: true }).click();
        assert.equal(await win.locator('.set-guide').count(), 0);
        await win.evaluate(() => { Desk.settingsAbout.openGuide(); });
        await win.waitForSelector('.set-guide img[src^="blob:"]');
        assert.deepEqual(errors, []);
        console.log(`Verified ${loaded} manual images in authenticated file:// Electron. Screenshot: /tmp/glados-user-guide-fixed.png`);
    } finally {
        if (ctx) await h.quit(ctx.app);
        await h.cleanup(env);
    }
});
