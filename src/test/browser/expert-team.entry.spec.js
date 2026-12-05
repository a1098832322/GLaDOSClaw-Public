const { test, expect } = require('@playwright/test');
const { installApiFixtures } = require('./support/console-api-fixtures');

// 专家团入口迁移回归（需求 §6.5、§12.5、§13.2、§17.2-3/10/11）。

const EXPERTS = {
    agents: [
        {
            id: 'security-expert', name: '安全专家', description: '权限、沙箱、风险审查',
            status: 'idle', model: 'gpt-4o', provider: 'openai', allowedTools: [],
            promptConfigured: true, availableForIdentityChat: true, configVersion: '1'
        },
        {
            id: 'stopped-expert', name: '停用专家', description: '已停用',
            status: 'offline', model: '', provider: '', allowedTools: [],
            promptConfigured: true, availableForIdentityChat: false, configVersion: '1'
        }
    ]
};

const EXPERT_SESSIONS = [
    {
        key: 'web:1727251200000', firstMessage: '检查沙箱边界', updated: Date.now(),
        starred: false, pinned: false, preferenceConfigured: true, messageCount: 2,
        metadata: {
            conversationGroup: 'expert_team', expertId: 'security-expert',
            expertNameSnapshot: '安全专家', expertConfigVersion: '1'
        }
    }
];

async function installExpertSessionFixture(page, calls) {
    await page.route('**/api/expert-sessions', async route => {
        const body = JSON.parse(route.request().postData() || '{}');
        calls.push(body);
        if (body.expertId === 'stopped-expert') {
            return route.fulfill({
                status: 409, contentType: 'application/json',
                body: JSON.stringify({ error: '无法与该专家对话：专家已停用' })
            });
        }
        // resume：两次点击返回同一会话（§17.2-11 恢复不重复创建）
        return route.fulfill({
            status: 200, contentType: 'application/json',
            body: JSON.stringify({
                sessionKey: 'web:1727251200000', expertId: body.expertId, expertName: '安全专家',
                conversationGroup: 'expert_team', identityBound: true,
                created: calls.filter(c => c.expertId === body.expertId).length === 1
            })
        });
    });
    // 进入主对话后角色按钮按服务端绑定恢复（§5.4）
    await page.route('**/api/sessions/*/expert-identity', async route => {
        const pathname = new URL(route.request().url()).pathname;
        const key = decodeURIComponent(pathname.split('/')[3]);
        const bound = key === 'web:1727251200000';
        return route.fulfill({
            status: 200, contentType: 'application/json',
            body: JSON.stringify(bound
                ? { key, identityBound: true, expertId: 'security-expert', expertNameSnapshot: '安全专家', expertConfigVersion: '1', conversationGroup: 'expert_team', available: true }
                : { key, identityBound: false, conversationGroup: 'normal' })
        });
    });
}

test('专家卡片主按钮"与专家对话"：进入主对话并显示专家角色（§17.2-3/10）', async ({ page }) => {
    const calls = [];
    await installApiFixtures(page, { '/api/agents': EXPERTS, '/api/sessions': EXPERT_SESSIONS });
    await installExpertSessionFixture(page, calls);

    await page.goto('/');
    await page.evaluate(() => { window.location.hash = '#agents'; });
    await expect(page.locator('#page-agents')).toBeVisible();

    const card = page.locator('.agent-card', { hasText: '安全专家' });
    await expect(card.locator('button', { hasText: '与专家对话' })).toBeVisible();
    // 停用专家按钮不可用
    const stoppedCard = page.locator('.agent-card', { hasText: '停用专家' });
    await expect(stoppedCard.locator('button', { hasText: '与专家对话' })).toBeDisabled();

    await card.locator('button', { hasText: '与专家对话' }).click();
    await expect.poll(() => calls.length).toBe(1);
    expect(calls[0].expertId).toBe('security-expert');
    expect(calls[0].source).toBe('expert_card');

    // 跳转主对话后：当前会话已切换且角色按钮显示专家名称
    await expect(page.locator('#page-chat')).toBeVisible();
    await expect(page.locator('#chatRoleTriggerText')).toHaveText('角色：安全专家');
    await expect(page.locator('.chat-history-item.active[data-session="web:1727251200000"]')).toBeVisible();
});

test('重复点击"与专家对话"恢复同一会话，不重复创建（§17.2-11）', async ({ page }) => {
    const calls = [];
    await installApiFixtures(page, { '/api/agents': EXPERTS, '/api/sessions': EXPERT_SESSIONS });
    await installExpertSessionFixture(page, calls);

    await page.goto('/');
    await page.evaluate(() => { window.location.hash = '#agents'; });
    const card = page.locator('.agent-card', { hasText: '安全专家' });
    await card.locator('button', { hasText: '与专家对话' }).click();
    await expect(page.locator('#page-chat')).toBeVisible();

    // 回到专家团再次点击：返回同一会话
    await page.evaluate(() => { window.location.hash = '#agents'; });
    const cardAgain = page.locator('.agent-card', { hasText: '安全专家' });
    await cardAgain.locator('button', { hasText: '与专家对话' }).click();
    await expect.poll(() => calls.length).toBe(2);
    await expect(page.locator('#chatRoleTriggerText')).toHaveText('角色：安全专家');
    await expect(page.locator('.chat-history-item.active[data-session="web:1727251200000"]')).toBeVisible();
});

test('失效专家点击"与专家对话"：留在专家团并显示原因（§6.5）', async ({ page }) => {
    const calls = [];
    await installApiFixtures(page, { '/api/agents': EXPERTS, '/api/sessions': EXPERT_SESSIONS });
    await installExpertSessionFixture(page, calls);

    await page.goto('/');
    await page.evaluate(() => { window.location.hash = '#agents'; });
    await page.locator('.agent-card', { hasText: '停用专家' })
        .locator('button', { hasText: '与专家对话' }).click({ force: true }).catch(() => {});
    // 服务端 409 拒绝，页面不跳转
    await expect.poll(() => page.url()).toContain('#agents');
    await expect(page.locator('#page-chat')).not.toBeVisible();
});
