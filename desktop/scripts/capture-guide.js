// Capture the real Electron UI using the isolated E2E backend and mock model.
const path = require('path');
const h = require('../test/support/harness');

const output = path.resolve(__dirname, '../../docs/guide-images');

async function main() {
    const env = await h.createEnv({ mockLlm: true });
    let app;
    try {
        const ctx = await h.launch(env);
        app = ctx.app;
        const win = ctx.window;
        await win.setViewportSize({ width: 1440, height: 900 });
        const shot = async (name) => {
            if (process.argv.includes('--settings-only') && !name.startsWith('settings-') && name !== 'onboarding') return;
            await win.waitForTimeout(1200);
            await win.screenshot({ path: path.join(output, `desktop-${name}.png`) });
            console.log(name);
        };
        await h.waitForView(win, 'login.html');
        await shot('login');
        await h.login(win, env);
        await win.waitForSelector('#cap2Onboarding');
        await win.waitForTimeout(2500);
        await shot('onboarding');
        await win.click('#cap2Onboarding .cap2ob-foot .btn');
        await win.waitForSelector('#cap2Onboarding', { state: 'detached' });
        await shot('chat');
        for (const page of ['workspace', 'capabilities', 'experts', 'knowledge']) {
            await win.evaluate((id) => Desk.nav(id), page);
            await win.waitForSelector(`.view[data-page="${page}"]:not([hidden])`);
            await shot(page);
        }
        await win.evaluate(() => Desk.nav('settings', { tab: 'home' }));
        await win.waitForSelector('.settings-task-grid');
        await shot('settings-home');
        for (const tab of ['model', 'channel', 'network', 'environment', 'security', 'members', 'token', 'memory', 'compression', 'appearance', 'shortcuts', 'about']) {
            await win.evaluate((id) => Desk.nav('settings', { tab: id }), tab);
            await win.waitForSelector(`.settings-nav-item.active[data-section="${tab}"]`, { timeout: 10000 });
            await win.waitForSelector('.settings-section');
            await shot(`settings-${tab}`);
        }
    } finally {
        if (app) await h.quit(app);
        await h.cleanup(env);
    }
}

main().catch((error) => { console.error(error); process.exitCode = 1; });
