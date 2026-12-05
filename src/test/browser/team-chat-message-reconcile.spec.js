const { test, expect } = require('@playwright/test');

const TEAM = { id: 'team-chat-reconcile', name: 'Chat Reconcile Team', memberCount: 1, memberIds: ['leader'], leaderId: 'leader' };

async function openTeamChat(page, options = {}) {
    const history = [];
    const broadcasts = [];
    let serverMessageNo = 0;
    let failBroadcast = !!options.failBroadcast;

    await page.route(/\/api\//, route => route.fulfill({
        status: 200,
        contentType: 'application/json',
        body: JSON.stringify({})
    }));
    await page.route('**/api/auth/check', route => route.fulfill({
        status: 200, contentType: 'application/json',
        body: JSON.stringify({ authenticated: true, authEnabled: true, username: 'alice' })
    }));
    await page.route('**/api/teams', route => route.fulfill({
        status: 200, contentType: 'application/json',
        body: JSON.stringify({ teams: [TEAM] })
    }));
    await page.route('**/api/teams/team-chat-reconcile', route => route.fulfill({
        status: 200, contentType: 'application/json', body: JSON.stringify(TEAM)
    }));
    await page.route('**/api/teams/team-chat-reconcile/chat', route => route.fulfill({
        status: 200, contentType: 'application/json',
        body: JSON.stringify({ history, members: [], scoreRound: { status: 'NONE' } })
    }));
    await page.route('**/api/config/agent', route => route.fulfill({
        status: 200, contentType: 'application/json',
        body: JSON.stringify({ security: { approvalMode: 'AUTO', fileAccess: 'WORKSPACE_ONLY', auditAi: { enabled: false, model: '' } } })
    }));
    await page.route('**/api/security/approvals', route => route.fulfill({
        status: 200, contentType: 'application/json', body: JSON.stringify({ approvals: [], auditing: [] })
    }));
    await page.route('**/api/security/approvals/grants', route => route.fulfill({
        status: 200, contentType: 'application/json', body: JSON.stringify({ grants: [] })
    }));
    await page.route('**/api/teams/team-chat-reconcile/broadcast', async route => {
        const body = JSON.parse(route.request().postData() || '{}');
        broadcasts.push(body);
        if (failBroadcast) {
            await route.fulfill({ status: 500, contentType: 'application/json', body: JSON.stringify({ error: 'fixture failure' }) });
            return;
        }
        history.push({
            messageId: 'server-' + (++serverMessageNo),
            version: 1,
            direction: 'user',
            agentId: 'user',
            agentName: '我',
            content: body.message,
            timestamp: Date.now()
        });
        await route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify({ success: true }) });
    });

    await page.goto('/#teams');
    await expect(page.locator('#page-teams')).toBeVisible();
    // 回归前显式关闭首次配置引导，避免它遮挡团队安全/审计弹层。
    const firstRunGuide = page.locator('#embeddedGuideWelcome');
    try {
        await firstRunGuide.waitFor({ state: 'visible', timeout: 1000 });
        await page.locator('#embeddedGuideWelcomeClose').click();
        await expect(firstRunGuide).toBeHidden();
    } catch (_) {
        // 已有引导状态的 context 不会显示首次引导。
    }
    await page.locator('[data-team-id="team-chat-reconcile"]').click();
    await expect(page.locator('#teamChatInput')).toBeVisible();
    return { history, broadcasts, setFail: value => { failBroadcast = value; } };
}

test('团队用户消息只渲染服务端正式记录，不重复显示', async ({ page }) => {
    const state = await openTeamChat(page);
    await page.locator('#teamChatInput').fill('同一条消息');
    await page.locator('#teamChatSendBtn').click();
    await expect.poll(() => page.locator('#teamChatMessages .team-msg.outgoing').count()).toBe(1);
    await expect(page.locator('#teamChatMessages .team-msg.outgoing .team-msg-copy')).toHaveCount(1);
    expect(state.broadcasts).toHaveLength(1);
    await expect(page.locator('#teamChatMessages [data-optimistic="true"]')).toHaveCount(0);
});

test('连续发送两条相同文本仍保留两条独立消息', async ({ page }) => {
    const state = await openTeamChat(page);
    const input = page.locator('#teamChatInput');
    await input.fill('重复文本');
    await page.locator('#teamChatSendBtn').click();
    await expect.poll(() => page.locator('#teamChatMessages .team-msg.outgoing').count()).toBe(1);
    await input.fill('重复文本');
    await page.locator('#teamChatSendBtn').click();
    await expect.poll(() => page.locator('#teamChatMessages .team-msg.outgoing').count()).toBe(2);
    expect(state.broadcasts).toHaveLength(2);
    await page.evaluate(() => window.app.refreshTeamChat('team-chat-reconcile'));
    await expect(page.locator('#teamChatMessages .team-msg.outgoing')).toHaveCount(2);
    await expect(page.locator('#teamChatMessages [data-optimistic="true"]')).toHaveCount(0);
});

test('团队消息发送失败不残留假消息', async ({ page }) => {
    const state = await openTeamChat(page, { failBroadcast: true });
    await page.locator('#teamChatInput').fill('发送失败消息');
    await page.locator('#teamChatSendBtn').click();
    await expect.poll(() => state.broadcasts.length).toBe(1);
    await expect(page.locator('#teamChatMessages [data-optimistic="true"]')).toHaveCount(0);
    await expect(page.locator('#teamChatMessages .team-msg.outgoing')).toHaveCount(0);
});
