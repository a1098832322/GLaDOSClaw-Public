// 真实壳与 Java 后台：动画完成后才进入登录页或工作台。
const test = require('node:test');
const assert = require('node:assert/strict');
const h = require('../support/harness');

for (const auth of [true, false]) {
    test(`startup animation precedes ${auth ? 'login' : 'workspace'} navigation`, { timeout: 120000 }, async () => {
        const env = await h.createEnv({ auth });
        let app;
        try {
            const launched = await h.launch(env);
            app = launched.app;
            const page = launched.window;
            const states = [];
            let navigatedAt = null;
            const target = auth ? 'login.html' : 'index.html';
            await page.exposeFunction('recordStartupState', (state) => states.push({ state, at: Date.now() }));
            page.on('framenavigated', (frame) => {
                if (frame === page.mainFrame() && new URL(frame.url()).pathname.endsWith('/' + target)) navigatedAt = Date.now();
            });
            await page.locator('#bootIcon').waitFor();
            await page.evaluate(() => {
                const mark = document.getElementById('bootIcon');
                const record = () => window.recordStartupState(mark.dataset.state);
                record();
                new MutationObserver(record).observe(mark, { attributes: true, attributeFilter: ['data-state'] });
            });
            await h.waitForView(page, target);
            assert.ok(states.some((s) => s.state === 'loading'), JSON.stringify(states));
            assert.ok(states.some((s) => s.state === 'success'), JSON.stringify(states));
            const ready = states.find((s) => s.state === 'ready');
            assert.ok(ready, JSON.stringify(states));
            assert.ok(navigatedAt - ready.at >= 300, `ready hold was ${navigatedAt - ready.at}ms`);
            assert.equal(await h.apiCheck(env), auth ? 401 : 200);
        } finally {
            if (app) await h.quit(app);
            await h.cleanup(env);
        }
    });
}
