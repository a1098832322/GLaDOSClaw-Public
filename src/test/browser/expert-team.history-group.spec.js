const { test, expect } = require('@playwright/test');
const { installApiFixtures } = require('./support/console-api-fixtures');

// 专家团历史分组回归（需求 §7、§17.2-7/8/17、§18-P0-6/7）。

const NOW = Date.now();

const SESSIONS = [
    {
        key: 'web:' + (NOW - 60_000), firstMessage: '检查沙箱边界', updated: NOW - 60_000,
        starred: false, pinned: false, preferenceConfigured: true, messageCount: 4,
        metadata: {
            conversationGroup: 'expert_team', expertId: 'security-expert',
            expertNameSnapshot: '安全专家', expertConfigVersion: '1', title: '安全专家 · 检查沙箱边界'
        }
    },
    {
        key: 'web:' + (NOW - 120_000), firstMessage: '设计登录模块', updated: NOW - 120_000,
        starred: false, pinned: false, preferenceConfigured: true, messageCount: 2,
        metadata: {
            conversationGroup: 'expert_team', expertId: 'arch-expert',
            expertNameSnapshot: '架构师', expertConfigVersion: '1'
        }
    },
    // 普通会话：保持在日期分组
    {
        key: 'web:' + (NOW - 180_000), firstMessage: '普通问题', updated: NOW - 180_000,
        starred: false, pinned: false, preferenceConfigured: true, messageCount: 1
    }
];

test('专家团分组与BOT通道平级展示，专家会话不重复出现在日期分组', async ({ page }) => {
    await installApiFixtures(page, { '/api/sessions': SESSIONS });
    await page.goto('/');

    // 专家团分组出现
    const expertGroup = page.locator('.chat-history-group.expert-team-group');
    await expect(expertGroup).toBeVisible();
    await expect(expertGroup).toContainText('专家团');

    // 条目标题 = 专家名称快照 · 摘要（§7.4）
    await expect(expertGroup).toContainText('安全专家 · 检查沙箱边界');
    await expect(expertGroup).toContainText('架构师 · 设计登录模块');

    // 分组不重复：普通会话仍在，专家会话没有落入日期分组（§7.2 不复制会话）
    await expect(page.locator('.chat-history-item[data-session="web:' + (NOW - 180_000) + '"]')).toBeVisible();
    await expect(page.locator('.chat-history-item[data-session="web:' + (NOW - 60_000) + '"]')).toHaveCount(1);

    // 折叠/展开（§7.3）：点击分组头切换 collapsed
    const header = expertGroup.locator('.chat-history-group-header');
    await header.click();
    await expect(expertGroup).toHaveClass(/collapsed/);
    await header.click();
    await expect(expertGroup).not.toHaveClass(/collapsed/);

    // 无专家绑定会话时不显示专家团分组（§7.3 为空不强制显示）
});

test('BOT 通道会话不承载专家身份：无徽标、不进入专家团分组、角色入口隐藏', async ({ page }) => {
    // 即使元数据残留 expertId（历史遗留），BOT 通道会话也按普通助手处理（§7.2 修订）
    const botSession = {
        key: 'bot:qq:1001', channel: 'qq', chatId: '1001', firstMessage: '外部会话',
        updated: NOW - 30_000, starred: false, pinned: false, preferenceConfigured: true, protected: true,
        metadata: { conversationGroup: 'bot_channel', expertId: 'security-expert', expertNameSnapshot: '安全专家' }
    };
    await installApiFixtures(page, {
        '/api/sessions': SESSIONS.concat([botSession]),
        '/api/channels': [{ name: 'qq', enabled: true }]
    });
    await page.goto('/');

    const expertGroup = page.locator('.chat-history-group.expert-team-group');
    // bot: 会话不归入专家团分组（分组只收 web: 会话）
    await expect(expertGroup.locator('[data-session="bot:qq:1001"]')).toHaveCount(0);
    // 专家团分组仍然只有两个专家会话
    await expect(expertGroup.locator('.chat-history-item')).toHaveCount(2);

    // BOT 通道条目不带专家徽标
    const botItem = page.locator('.bot-channel-item[data-bot-channel="qq"]');
    await expect(botItem).toBeVisible();
    await expect(botItem).not.toContainText('安全专家');
    await expect(page.locator('.bot-channel-expert-badge')).toHaveCount(0);

    // 打开 BOT 通道会话：角色选择入口隐藏
    await botItem.click();
    await expect(page.locator('.role-trigger-wrap')).toBeHidden();

    // 切回 Web 主对话：角色入口恢复
    await page.locator('.chat-history-item[data-session="web:' + (NOW - 180_000) + '"]').click();
    await expect(page.locator('.role-trigger-wrap')).toBeVisible();
});
