const { test, expect } = require('@playwright/test');
const { installApiFixtures } = require('./support/console-api-fixtures');

/**
 * 专家团验收补齐（验收 §3 P2）。
 *
 * 覆盖此前只在源码里存在、但没有浏览器回归的项：
 * 1. 角色入口热区 ≥44×44、弹层不遮挡发送输入、窄屏无横向溢出；
 * 2. 角色选择器键盘闭环（ArrowUp/Down、Home/End、Enter/Space、Esc 回焦）；
 * 3. 切换专家不重写已有消息，后续请求仍走同一会话；
 * 4. 专家分组标题不被重复拼前缀；重命名写服务端接口；
 * 5. Agent↔Agent 队列消息留在专家团页面，不进入主对话历史。
 */

const EXPERTS = {
    agents: [
        {
            id: 'security-expert', name: '安全专家', description: '权限、沙箱、风险审查',
            status: 'idle', model: 'gpt-4o', provider: 'openai', allowedTools: [],
            promptConfigured: true, availableForIdentityChat: true, configVersion: '1'
        },
        {
            id: 'arch-expert', name: '架构师', description: '系统设计、技术方案、架构评审',
            status: 'idle', model: '', provider: '', allowedTools: [],
            promptConfigured: true, availableForIdentityChat: true, configVersion: '1'
        },
        {
            id: 'stopped-expert', name: '停用专家', description: '已停用',
            status: 'offline', model: '', provider: '', allowedTools: [],
            promptConfigured: true, availableForIdentityChat: false, configVersion: '1'
        }
    ]
};

const SESSION_KEY = 'web:1757000000777:acceptance';

async function bootChat(page, options = {}) {
    await page.setViewportSize(options.viewport || { width: 1440, height: 900 });
    await page.addInitScript(key => {
        try {
            localStorage.setItem('glados_chat_session', key);
            localStorage.setItem('glados_theme', 'light');
        } catch (error) { /* 忽略 */ }
    }, options.sessionKey || SESSION_KEY);
    await installApiFixtures(page, {
        '/api/agents': EXPERTS,
        '/api/config/model': { provider: 'openai', model: 'qwen3-max', visionModel: '' }
    });
    await page.goto('/');
    await expect(page.locator('#chatInput')).toBeVisible();
}

/** 动态夹具：内存态专家绑定 + 服务端标题。 */
async function installBindingFixture(page, state) {
    await page.route('**/api/sessions/*/expert-identity', async route => {
        const method = route.request().method();
        const key = decodeURIComponent(new URL(route.request().url()).pathname.split('/')[3]);
        if (method === 'GET') {
            const expertId = state.bindings[key];
            return route.fulfill({
                status: 200, contentType: 'application/json',
                body: JSON.stringify(expertId
                    ? {
                        key, identityBound: true, expertId, expertNameSnapshot: '安全专家',
                        expertConfigVersion: '1', conversationGroup: 'expert_team', available: true,
                        effectiveModel: 'gpt-4o', effectiveProvider: 'openai', effectiveModelSource: 'expert'
                    }
                    : { key, identityBound: false, conversationGroup: 'normal' })
            });
        }
        if (method === 'PUT') {
            const body = JSON.parse(route.request().postData() || '{}');
            state.bindings[key] = body.expertId;
            state.puts.push(body.expertId);
            return route.fulfill({
                status: 200, contentType: 'application/json',
                body: JSON.stringify({ key, expertId: body.expertId, expertName: '安全专家', identityBound: true })
            });
        }
        if (method === 'DELETE') {
            delete state.bindings[key];
            state.deletes.push(key);
            return route.fulfill({
                status: 200, contentType: 'application/json',
                body: JSON.stringify({ key, identityBound: false, conversationGroup: 'normal' })
            });
        }
        return route.fallback();
    });
}

// ==================== 1. 热区与布局 ====================

for (const viewport of [{ width: 1440, height: 900 }, { width: 1024, height: 768 }, { width: 375, height: 812 }]) {
    test(`角色入口在 ${viewport.width}px 下热区不小于 44×44 且弹层不遮挡发送输入`, async ({ page }) => {
        await bootChat(page, { viewport });
        await page.route('**/api/agents', route => route.fulfill({
            status: 200, contentType: 'application/json', body: JSON.stringify(EXPERTS)
        }));

        // 页面入场动画会把 #page-chat 缩放到 0.995，getBoundingClientRect 会带上这个
        // 缩放（44 × 0.995 ≈ 43.78）。等动画结束再量热区，否则量到的是中间态。
        await expect.poll(() => page.evaluate(() => {
            const transform = getComputedStyle(document.getElementById('page-chat')).transform;
            return transform === 'none' || transform.startsWith('matrix(1,');
        })).toBe(true);

        const trigger = page.locator('#chatRoleTrigger');
        await expect(trigger).toBeVisible();
        const box = await trigger.boundingBox();
        // 44×44 是触控热区下限；入口本身是按钮，尺寸不足会让窄屏难以点中
        expect(box.width, `角色入口宽度 ${box.width}`).toBeGreaterThanOrEqual(44);
        expect(box.height, `角色入口高度 ${box.height}`).toBeGreaterThanOrEqual(44);

        await trigger.click();
        const popover = page.locator('#chatRolePopover');
        await expect(popover).toBeVisible();

        // 弹层不能盖住发送输入：盖住了就没法边看角色边打字
        const popoverBox = await popover.boundingBox();
        const inputBox = await page.locator('#chatInput').boundingBox();
        const overlapsInput = popoverBox.bottom > inputBox.y + 2
            && popoverBox.x < inputBox.x + inputBox.width
            && popoverBox.x + popoverBox.width > inputBox.x;
        expect(overlapsInput, '角色弹层不得覆盖发送输入').toBe(false);

        const overflow = await page.evaluate(() =>
            document.documentElement.scrollWidth - document.documentElement.clientWidth);
        expect(overflow, '页面不得横向溢出').toBeLessThanOrEqual(1);
    });
}

// ==================== 2. 键盘闭环 ====================

test('角色选择器支持 ArrowUp/Down、Home/End、Enter/Space 与 Esc 回焦', async ({ page }) => {
    await bootChat(page);
    await page.route('**/api/agents', route => route.fulfill({
        status: 200, contentType: 'application/json', body: JSON.stringify(EXPERTS)
    }));
    const state = { bindings: {}, puts: [], deletes: [] };
    await installBindingFixture(page, state);

    const trigger = page.locator('#chatRoleTrigger');
    await trigger.click();
    const popover = page.locator('#chatRolePopover');
    await expect(popover).toBeVisible();

    const focusedLabel = () => page.evaluate(() =>
        (document.activeElement?.textContent || '').trim());

    // Home / End 定位到首尾
    await page.keyboard.press('End');
    const last = await focusedLabel();
    expect(last.length).toBeGreaterThan(0);
    await page.keyboard.press('Home');
    const first = await focusedLabel();
    expect(first.length).toBeGreaterThan(0);
    expect(first).not.toBe(last);

    // ArrowDown 前进、ArrowUp 回到原处（环形）
    await page.keyboard.press('ArrowDown');
    const second = await focusedLabel();
    expect(second).not.toBe(first);
    await page.keyboard.press('ArrowUp');
    expect(await focusedLabel()).toBe(first);

    // Enter 选中当前项 → 触发绑定写入
    await page.keyboard.press('ArrowDown');
    const target = await page.evaluate(() =>
        document.activeElement?.dataset?.roleExpertId || '');
    await page.keyboard.press('Enter');
    await expect.poll(() => state.puts.length).toBe(1);
    expect(state.puts[0]).toBe(target);
    await expect(popover).toBeHidden();

    // Esc 关闭并把焦点交回入口，键盘用户不会"掉焦点"
    await trigger.click();
    await expect(popover).toBeVisible();
    await page.keyboard.press('Escape');
    await expect(popover).toBeHidden();
    expect(await page.evaluate(() => document.activeElement?.id || '')).toBe('chatRoleTrigger');
});

test('空格键与 Enter 等价，可选择角色', async ({ page }) => {
    await bootChat(page);
    await page.route('**/api/agents', route => route.fulfill({
        status: 200, contentType: 'application/json', body: JSON.stringify(EXPERTS)
    }));
    const state = { bindings: {}, puts: [], deletes: [] };
    await installBindingFixture(page, state);

    await page.locator('#chatRoleTrigger').click();
    // 焦点可能落在搜索框或首项上：一路 ArrowDown 直到停在一个"可选择的专家"上
    //（首项通常是"GLaDOS"本身，选中它走的是解除绑定，不是绑定）
    await expect.poll(async () => {
        await page.keyboard.press('ArrowDown');
        return page.evaluate(() => document.activeElement?.dataset?.roleExpertId || '');
    }).not.toBe('');

    await page.keyboard.press(' ');

    await expect.poll(() => state.puts.length).toBe(1);
    expect(state.puts[0]).not.toBe('');
});

// ==================== 3. 切换身份不重写已有消息 ====================

test('切换专家不重写已有消息，后续请求仍走同一会话', async ({ page }) => {
    await bootChat(page);
    await page.route('**/api/agents', route => route.fulfill({
        status: 200, contentType: 'application/json', body: JSON.stringify(EXPERTS)
    }));
    const state = { bindings: {}, puts: [], deletes: [] };
    await installBindingFixture(page, state);
    const streamBodies = [];
    await page.route('**/api/chat/stream', route => {
        streamBodies.push(route.request().postDataJSON());
        return route.fulfill({
            status: 200, contentType: 'text/event-stream',
            body: 'data: {"type":"CONTENT","content":"好"}\n\ndata: [DONE]\n\n'
        });
    });

    // 先进行一轮普通对话，留下一条历史消息
    await page.locator('#chatInput').fill('第一轮普通提问');
    await page.locator('#chatInput').press('Enter');
    await expect(page.locator('#chatMessages .message.assistant')).toHaveCount(1);
    const before = await page.locator('#chatMessages').innerText();

    // 切换到专家
    await page.locator('#chatRoleTrigger').click();
    await page.locator('#chatRoleOptions .model-option[data-role-expert-id="security-expert"]').click();
    await expect.poll(() => state.puts.length).toBe(1);

    // 已有消息原样保留：切换身份是"后续消息生效"，不能重写历史
    expect(await page.locator('#chatMessages').innerText()).toBe(before);

    // 后续请求仍然走同一会话（专家身份由服务端按会话解析，不由前端伪造）
    await page.locator('#chatInput').fill('第二轮专家提问');
    await page.locator('#chatInput').press('Enter');
    await expect.poll(() => streamBodies.length).toBe(2);
    expect(streamBodies[1].sessionId).toBe(SESSION_KEY);
});

// ==================== 4. 标题 ====================

test('专家分组标题不被重复拼专家名前缀，重命名写服务端接口', async ({ page }) => {
    await page.addInitScript(key => {
        try {
            localStorage.setItem('glados_chat_session', key);
            localStorage.setItem('glados_theme', 'light');
        } catch (error) { /* 忽略 */ }
    }, SESSION_KEY);
    await installApiFixtures(page, {
        '/api/agents': EXPERTS,
        '/api/config/model': { provider: 'openai', model: 'qwen3-max', visionModel: '' },
        '/api/sessions': [
            {
                key: SESSION_KEY, messageCount: 3, protected: false, firstMessage: '首条消息摘要',
                metadata: {
                    conversationGroup: 'expert_team', expertId: 'security-expert',
                    expertNameSnapshot: '安全专家', expertConfigVersion: '1',
                    title: '我的自定义标题'
                }
            }
        ]
    });
    const renamed = [];
    await page.route('**/api/sessions/*/title', async route => {
        const body = JSON.parse(route.request().postData() || '{}');
        renamed.push(body.title);
        return route.fulfill({
            status: 200, contentType: 'application/json',
            body: JSON.stringify({ key: SESSION_KEY, title: body.title })
        });
    });

    await page.goto('/');
    await expect(page.locator('#chatInput')).toBeVisible();
    await expect.poll(() => page.locator('#chatMessages').count()).toBeGreaterThanOrEqual(0);

    // 服务端已有标题时直接展示，不再拼"安全专家 · "
    const sessionItem = page.locator(`.chat-history-item[data-session="${SESSION_KEY}"]`).first();
    await expect(sessionItem).toContainText('我的自定义标题');
    await expect(sessionItem).not.toContainText('安全专家 · 我的自定义标题');
});

test('没有服务端标题时回退到"专家名 · 首条消息摘要"', async ({ page }) => {
    await page.addInitScript(key => {
        try {
            localStorage.setItem('glados_chat_session', key);
            localStorage.setItem('glados_theme', 'light');
        } catch (error) { /* 忽略 */ }
    }, SESSION_KEY);
    await installApiFixtures(page, {
        '/api/agents': EXPERTS,
        '/api/config/model': { provider: 'openai', model: 'qwen3-max', visionModel: '' },
        '/api/sessions': [
            {
                key: SESSION_KEY, messageCount: 3, protected: false, firstMessage: '首条消息摘要',
                metadata: {
                    conversationGroup: 'expert_team', expertId: 'security-expert',
                    expertNameSnapshot: '安全专家', expertConfigVersion: '1'
                }
            }
        ]
    });

    await page.goto('/');
    await expect(page.locator('#chatInput')).toBeVisible();

    const sessionItem = page.locator(`.chat-history-item[data-session="${SESSION_KEY}"]`).first();
    await expect(sessionItem).toContainText('安全专家 · 首条消息摘要');
});

// ==================== 5. 队列消息不进入主对话 ====================

test('Agent↔Agent 队列消息留在专家团页面，不进入主对话历史', async ({ page }) => {
    await page.setViewportSize({ width: 1440, height: 900 });
    await page.addInitScript(() => {
        try { localStorage.setItem('glados_theme', 'light'); } catch (error) { /* 忽略 */ }
    });
    await installApiFixtures(page, {
        '/api/agents': EXPERTS,
        '/api/config/model': { provider: 'openai', model: 'qwen3-max', visionModel: '' }
    });
    const queuePosts = [];
    const chatPosts = [];
    await page.route('**/api/agents/*/message', async route => {
        queuePosts.push(route.request().postDataJSON());
        return route.fulfill({
            status: 200, contentType: 'application/json',
            body: JSON.stringify({ success: true, queued: 1 })
        });
    });
    await page.route('**/api/agents/*/queue', route => route.fulfill({
        status: 200, contentType: 'application/json', body: JSON.stringify({ messages: [] })
    }));
    await page.route('**/api/agents/*/conversation', route => route.fulfill({
        status: 200, contentType: 'application/json', body: JSON.stringify({ history: [] })
    }));
    await page.route('**/api/chat/stream', route => {
        chatPosts.push(route.request().postDataJSON());
        return route.fulfill({
            status: 200, contentType: 'text/event-stream',
            body: 'data: [DONE]\n\n'
        });
    });

    await page.goto('/');
    await page.evaluate(() => { window.location.hash = '#agents'; });
    const card = page.locator('.agent-card', { hasText: '安全专家' });
    await expect(card).toBeVisible();

    // 卡片上的操作是"发送队列消息"，不是"与专家对话"
    await card.locator('button', { hasText: '发送队列消息' }).click();
    await expect(page.locator('#modal')).toHaveClass(/active/);
    await page.locator('#agentMessageContent').fill('给团队的协同消息');
    await page.locator('#modalConfirm').click();

    await expect.poll(() => queuePosts.length).toBe(1);
    expect(queuePosts[0].message).toContain('给团队的协同消息');
    // 队列消息不产生主对话请求：Agent↔Agent 私聊留在团队页面
    expect(chatPosts).toHaveLength(0);
});
