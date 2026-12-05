const { test, expect } = require('@playwright/test');
const { installApiFixtures } = require('./support/console-api-fixtures');

// 阶段五增强回归：最近使用、标签搜索、配置版本可见、新建专家会话。
// 对应需求 §5.3（最近使用）、§6.4（标签）、§10.3（版本可见）、§18-P1-1/P1-2。

const EXPERTS = {
    agents: [
        {
            id: 'security-expert', name: '安全专家', description: '权限与风险审查',
            status: 'idle', model: 'gpt-4o', provider: 'openai', allowedTools: ['read_file'],
            tags: ['沙箱', '审计'], promptConfigured: true, availableForIdentityChat: true, configVersion: '1727251200000'
        },
        {
            id: 'arch-expert', name: '架构师', description: '系统设计',
            status: 'idle', model: '', provider: '', allowedTools: [],
            tags: ['设计'], promptConfigured: true, availableForIdentityChat: true, configVersion: '1727251200001'
        }
    ]
};

// 新建专家会话后的侧栏条目（专家团分组）
const EXPERT_SESSIONS = [
    {
        key: 'web:1727259999999', firstMessage: '', updated: Date.now(),
        starred: false, pinned: false, preferenceConfigured: true, messageCount: 0,
        metadata: {
            conversationGroup: 'expert_team', expertId: 'security-expert',
            expertNameSnapshot: '安全专家', expertConfigVersion: '1727251200000'
        }
    }
];

async function installRoleFixture(page, calls) {
    await page.route('**/api/sessions/*/expert-identity', async route => {
        const method = route.request().method();
        const key = decodeURIComponent(new URL(route.request().url()).pathname.split('/')[3]);
        if (method === 'PUT') {
            const body = JSON.parse(route.request().postData() || '{}');
            calls.push({ method, key, body });
            return route.fulfill({
                status: 200, contentType: 'application/json',
                body: JSON.stringify({ key, expertId: body.expertId, expertName: '安全专家', conversationGroup: 'expert_team', identityBound: true, configVersion: '1727251200000' })
            });
        }
        return route.fulfill({
            status: 200, contentType: 'application/json',
            body: JSON.stringify({ key, identityBound: false, conversationGroup: 'normal' })
        });
    });
    await page.route('**/api/expert-sessions', async route => {
        const body = JSON.parse(route.request().postData() || '{}');
        calls.push({ method: 'POST', path: 'expert-sessions', body });
        return route.fulfill({
            status: 200, contentType: 'application/json',
            body: JSON.stringify({ sessionKey: 'web:1727259999999', expertId: body.expertId, expertName: '安全专家', conversationGroup: 'expert_team', identityBound: true, created: true })
        });
    });
}

test('专家标签参与选择器搜索（§6.4）', async ({ page }) => {
    await installApiFixtures(page, { '/api/agents': EXPERTS, '/api/sessions': EXPERT_SESSIONS });
    await installRoleFixture(page, []);

    await page.goto('/');
    await page.locator('#chatRoleTrigger').click();
    await page.locator('#chatRoleSearch').fill('沙箱');
    // 名称/简介都不含"沙箱"，命中来自标签
    await expect(page.locator('#chatRoleOptions')).toContainText('安全专家');
    await expect(page.locator('#chatRoleOptions')).not.toContainText('架构师');
    // 标签在选择器内可见
    await expect(page.locator('[data-role-expert-id="security-expert"]')).toContainText('沙箱');
});

test('选择专家后记录最近使用，并在弹层顶部展示（§5.3）', async ({ page }) => {
    const calls = [];
    await installApiFixtures(page, { '/api/agents': EXPERTS, '/api/sessions': EXPERT_SESSIONS });
    await installRoleFixture(page, calls);

    await page.goto('/');
    await page.locator('#chatRoleTrigger').click();
    await page.locator('[data-role-expert-id="security-expert"]').click();
    await expect(page.locator('#chatRoleTriggerText')).toHaveText('角色：安全专家');

    // 本地记录最近使用
    const recent = await page.evaluate(() => localStorage.getItem('glados_recent_experts'));
    expect(recent).toContain('security-expert');

    // 重开弹层：出现"最近使用"分组
    await page.locator('#chatRoleTrigger').click();
    await expect(page.locator('#chatRoleOptions')).toContainText('最近使用');
});

test('绑定后展示专家配置版本，并可新建专家会话（§10.3、P1-2）', async ({ page }) => {
    const calls = [];
    await installApiFixtures(page, { '/api/agents': EXPERTS, '/api/sessions': EXPERT_SESSIONS });
    await installRoleFixture(page, calls);

    await page.goto('/');
    await page.locator('#chatRoleTrigger').click();
    // 未绑定专家时没有"新建专家会话"入口
    await expect(page.locator('#chatRoleNewSession')).toBeHidden();

    await page.locator('[data-role-expert-id="security-expert"]').click();
    await page.locator('#chatRoleTrigger').click();
    // 验收 §3 P1：提示改为"实际生效模型 + 配置版本"，让用户看到这一轮真正用哪个模型
    await expect(page.locator('#chatRoleNote')).toContainText('专家配置版本：1727251200000');

    const newSessionBtn = page.locator('#chatRoleNewSession');
    await expect(newSessionBtn).toBeVisible();
    await newSessionBtn.click();
    await expect.poll(() => calls.filter(c => c.path === 'expert-sessions').length).toBe(1);
    const created = calls.find(c => c.path === 'expert-sessions');
    expect(created.body.expertId).toBe('security-expert');
    expect(created.body.resume).toBe(false);
    // 新会话已切换
    await expect(page.locator('.chat-history-item.active[data-session="web:1727259999999"]')).toBeVisible();
});
