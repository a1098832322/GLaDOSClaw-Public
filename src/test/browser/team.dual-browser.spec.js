const { test, expect } = require('@playwright/test');

// FR-TM-R08：多浏览器授权与协作回归（UI 层，后端 presence 路由 mock）。
// 覆盖：两个独立浏览器上下文同时打开共享会话、presence 参与者渲染、
// 输入状态（typing）心跳互见；草稿内容绝不离开输入框。

const SESSION_KEY = 'web:dual-browser-test';

function mockSharedBackend(participants) {
    return [
        // 注意：Playwright 后注册的路由优先匹配。catch-all 必须最先注册，
        // 让 auth/presence 的精确 mock 覆盖它。
        // 其余 API 请求静默放行为空对象，避免无关报错
        {
            pattern: /\/api\//,
            handler: route => route.fulfill({
                status: 200,
                contentType: 'application/json',
                body: JSON.stringify({})
            })
        },
        // 认证：两个上下文都视为已登录团队用户
        {
            pattern: '**/api/auth/check',
            handler: route => route.fulfill({
                status: 200,
                contentType: 'application/json',
                body: JSON.stringify({ authenticated: true, authEnabled: true })
            })
        },
        // presence 查询：返回共享的参与者快照
        {
            pattern: /\/api\/sessions\/[^/]+\/presence$/,
            handler: route => {
                if (route.request().method() === 'GET') {
                    return route.fulfill({
                        status: 200,
                        contentType: 'application/json',
                        body: JSON.stringify({ sessionKey: SESSION_KEY, participants })
                    });
                }
                // POST（typing/viewing 心跳）：确认但不改变快照
                return route.fulfill({
                    status: 200,
                    contentType: 'application/json',
                    body: JSON.stringify({ presence: { ok: true } })
                });
            }
        }
    ];
}

async function openConsole(browser, username, mocks) {
    const context = await browser.newContext();
    const page = await context.newPage();
    for (const mock of mocks) {
        await page.route(mock.pattern, mock.handler);
    }
    await page.addInitScript(username => { window.MOCK_USER = username; }, username);
    await page.goto('/');
    return { context, page };
}

test('two browsers share one session and observe each other via presence', async ({ browser }) => {
    // 双上下文 + 多次路由重挂在全量并发（默认 4 worker）下 CPU 争用明显，
    // 默认 30s 超时会出现资源性超时而非功能失败；放宽到 90s。
    test.setTimeout(90_000);
    const participants = [
        { username: 'alice', viewing: true, typing: false },
        { username: 'bob', viewing: true, typing: false }
    ];
    const mocks = mockSharedBackend(participants);
    const alice = await openConsole(browser, 'alice', mocks);
    const bob = await openConsole(browser, 'bob', mocks);

    for (const actor of [alice, bob]) {
        await expect(actor.page).toHaveTitle('GLaDOS Console');
        await actor.page.evaluate(key => { window.app.chatSessionId = key; }, SESSION_KEY);
        await actor.page.evaluate(() => window.app._presenceTick());
        await expect(actor.page.locator('#presenceIndicator')).toContainText('2 人在线');
        await expect(actor.page.locator('#presenceIndicator')).toContainText('alice');
        await expect(actor.page.locator('#presenceIndicator')).toContainText('bob');
    }

    // typing 互见：alice 输入后，bob 视角看到"正在输入"（通过 presence 快照传递）
    const typingMocks = mockSharedBackend([
        { username: 'alice', viewing: true, typing: true },
        { username: 'bob', viewing: true, typing: false }
    ]);
    for (const actor of [alice, bob]) {
        await actor.page.unroute(/\/api\//);
        for (const mock of typingMocks) await actor.page.route(mock.pattern, mock.handler);
        await actor.page.evaluate(() => window.app._presenceTick());
    }
    await expect(bob.page.locator('#presenceIndicator')).toContainText('正在输入');

    // 草稿不离开本机：typing 心跳只携带布尔位，绝不携带输入内容
    await alice.page.fill('#chatInput', '这是 alice 的草稿内容');
    const bodies = [];
    await alice.page.unroute(/\/api\/sessions\/[^/]+\/presence$/);
    await alice.page.route(/\/api\/sessions\/[^/]+\/presence$/, route => {
        if (route.request().method() === 'POST') bodies.push(route.request().postData());
        route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify({ presence: { ok: true } }) });
    });
    await alice.page.fill('#chatInput', '这是 alice 的第二段草稿');
    await alice.page.evaluate(() => window.app.postPresence({ typing: true }));
    // 状态等待：至少捕获一次 presence 请求后再断言其内容不含草稿。
    await expect.poll(() => bodies.length, { timeout: 3_000 }).toBeGreaterThan(0);
    for (const body of bodies) {
        expect(body).not.toContain('草稿内容');
        expect(body).not.toContain('第二段草稿');
    }

    await alice.context.close();
    await bob.context.close();
});
