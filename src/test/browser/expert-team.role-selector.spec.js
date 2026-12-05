const { test, expect } = require('@playwright/test');
const { installApiFixtures } = require('./support/console-api-fixtures');

// 专家团 / 角色选择回归（需求 §17.2-4/5/6/14、§18-P0-3/4）。
// 服务端契约：GET/PUT/DELETE /api/sessions/{key}/expert-identity。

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
        },
        {
            id: 'noprompt-expert', name: '无Prompt专家', description: '',
            status: 'idle', model: '', provider: '', allowedTools: [],
            promptConfigured: false, availableForIdentityChat: false, configVersion: '1'
        }
    ]
};

/**
 * 安装 expert-identity 动态夹具：内存态绑定，支持 GET/PUT/DELETE。
 * 必须在 installApiFixtures 之后注册（后注册的路由优先）。
 */
async function installExpertIdentityFixture(page, bindings, puts, deletes) {
    await page.route('**/api/sessions/*/expert-identity', async route => {
        const method = route.request().method();
        const pathname = new URL(route.request().url()).pathname;
        const key = decodeURIComponent(pathname.split('/')[3]);
        if (method === 'GET') {
            const expertId = bindings[key];
            return route.fulfill({
                status: 200, contentType: 'application/json',
                body: JSON.stringify(expertId
                    ? { key, identityBound: true, expertId, expertNameSnapshot: '安全专家', expertConfigVersion: '1', conversationGroup: 'expert_team', available: true }
                    : { key, identityBound: false, conversationGroup: 'normal' })
            });
        }
        if (method === 'PUT') {
            const body = JSON.parse(route.request().postData() || '{}');
            bindings[key] = body.expertId;
            puts.push({ key: key, body: body });
            return route.fulfill({
                status: 200, contentType: 'application/json',
                body: JSON.stringify({ key, expertId: body.expertId, expertName: '安全专家', conversationGroup: 'expert_team', identityBound: true, configVersion: '1' })
            });
        }
        if (method === 'DELETE') {
            delete bindings[key];
            deletes.push(key);
            return route.fulfill({
                status: 200, contentType: 'application/json',
                body: JSON.stringify({ key, identityBound: false, conversationGroup: 'normal' })
            });
        }
        return route.fallback();
    });
}

test('主对话角色选择：默认 GLaDOS，可选专家、搜索、状态标识与切换回退', async ({ page }) => {
    const bindings = {};
    const puts = [];
    const deletes = [];
    await installApiFixtures(page, { '/api/agents': EXPERTS });
    await installExpertIdentityFixture(page, bindings, puts, deletes);

    await page.goto('/');

    // 阶段一改名：左侧菜单"智能体"→"专家团"
    await expect(page.locator('a[data-page="agents"]')).toContainText('专家团');
    await expect(page.locator('a[data-page="agents"]')).not.toContainText('智能体');

    // 角色触发器默认 GLaDOS
    await expect(page.locator('#chatRoleTriggerText')).toHaveText('角色：GLaDOS');

    // 打开弹层：GLaDOS + 专家团分组 + 不可用状态标识
    await page.locator('#chatRoleTrigger').click();
    await expect(page.locator('#chatRolePopover')).toBeVisible();
    await expect(page.locator('#chatRoleTrigger')).toHaveAttribute('aria-expanded', 'true');
    await expect(page.locator('#chatRoleOptions')).toContainText('GLaDOS');
    await expect(page.locator('#chatRoleOptions')).toContainText('专家团');
    await expect(page.locator('[data-role-expert-id="security-expert"]')).toContainText('身份 Prompt：已配置');
    await expect(page.locator('[data-role-expert-id="stopped-expert"]')).toContainText('已停用');
    await expect(page.locator('[data-role-expert-id="noprompt-expert"]')).toContainText('未配置身份 Prompt');

    // 搜索过滤
    await page.locator('#chatRoleSearch').fill('架构');
    await expect(page.locator('#chatRoleOptions')).toContainText('架构师');
    await expect(page.locator('#chatRoleOptions')).not.toContainText('安全专家');
    await page.locator('#chatRoleSearch').fill('');

    // 选择专家 → PUT 绑定 + 触发器显示专家名称
    await page.locator('[data-role-expert-id="security-expert"]').click();
    await expect(page.locator('#chatRoleTriggerText')).toHaveText('角色：安全专家');
    await expect.poll(() => puts.length).toBe(1);
    expect(puts[0].body.expertId).toBe('security-expert');
    expect(puts[0].body.createdFrom).toBe('role_selector');

    // Esc 关闭并回焦按钮（§15.2）
    await page.locator('#chatRoleTrigger').click();
    await expect(page.locator('#chatRolePopover')).toBeVisible();
    await page.keyboard.press('Escape');
    await expect(page.locator('#chatRolePopover')).toBeHidden();
    await expect(page.locator('#chatRoleTrigger')).toBeFocused();

    // 切回 GLaDOS → DELETE 解除绑定
    await page.locator('#chatRoleTrigger').click();
    await page.locator('#chatRoleOptions .model-option[data-role-expert-id=""]').first().click();
    await expect(page.locator('#chatRoleTriggerText')).toHaveText('角色：GLaDOS');
    await expect.poll(() => deletes.length).toBe(1);
});

/** 专家多、简介长：角色弹层的选项必须各自占住内容高度，不得互相压盖。 */
const MANY_LONG_EXPERTS = {
    agents: Array.from({ length: 8 }, (_, index) => ({
        id: 'expert-' + (index + 1),
        name: '专家' + (index + 1) + '号（长简介）',
        description: '一名资深系统架构师 / 解释类架构专家，已配置长程业务目标与 do 需求约定，'
            + '擅长把模糊、复杂、庞大的目标拆解成清晰可执行可验证的任务树。',
        status: 'idle', model: 'gpt-4o', provider: 'openai', allowedTools: [],
        promptConfigured: true, availableForIdentityChat: true, configVersion: '1'
    }))
};

test('专家多且简介长时，角色弹层选项不出现文字重叠', async ({ page }) => {
    await installApiFixtures(page, { '/api/agents': MANY_LONG_EXPERTS });
    await installExpertIdentityFixture(page, {}, [], []);

    await page.goto('/');
    await page.locator('#chatRoleTrigger').click();
    await expect(page.locator('#chatRolePopover')).toBeVisible();

    // 每一行都要装得下自己的内容：被 flex 压缩过的行 scrollHeight 会大于其渲染高度。
    const squeezed = await page.evaluate(() => Array.from(
        document.querySelectorAll('#chatRoleOptions .model-option'))
        .map(el => {
            const box = el.getBoundingClientRect();
            const body = el.querySelector('.model-option-body') || el;
            return {
                name: (el.querySelector('.model-option-name') || {}).textContent || '?',
                box: Math.round(box.height),
                content: Math.round(body.scrollHeight)
            };
        })
        .filter(row => row.content > row.box + 1));

    expect(squeezed, '选项行被压到低于内容高度，文字必然溢出压盖').toEqual([]);

    // 相邻两行不得在纵向上互相侵入
    const overlaps = await page.evaluate(() => {
        const boxes = Array.from(document.querySelectorAll('#chatRoleOptions .model-option'))
            .map(el => el.getBoundingClientRect());
        const bad = [];
        for (let i = 1; i < boxes.length; i += 1) {
            if (boxes[i].top < boxes[i - 1].bottom - 1) bad.push(i);
        }
        return bad;
    });
    expect(overlaps, '相邻选项行出现重叠').toEqual([]);
});

test('停用/未配置 Prompt 的专家不能被选择', async ({ page }) => {
    const bindings = {};
    const puts = [];
    const deletes = [];
    await installApiFixtures(page, { '/api/agents': EXPERTS });
    await installExpertIdentityFixture(page, bindings, puts, deletes);

    await page.goto('/');
    await page.locator('#chatRoleTrigger').click();
    // aria-disabled="true" 会阻止常规点击语义，这里验证的正是"点了也没有绑定请求"
    await page.locator('[data-role-expert-id="stopped-expert"]').click({ force: true });
    // 未发起绑定请求，弹层保持打开，出现警告提示
    await expect.poll(() => puts.length).toBe(0);
    await expect(page.locator('#chatRolePopover')).toBeVisible();
});

test('刷新后从服务端恢复专家身份（§18-P0-8）', async ({ page }) => {
    const bindings = { 'web:default': 'security-expert' };
    const puts = [];
    const deletes = [];
    await installApiFixtures(page, { '/api/agents': EXPERTS });
    await installExpertIdentityFixture(page, bindings, puts, deletes);

    await page.goto('/');
    await expect(page.locator('#chatRoleTriggerText')).toHaveText('角色：安全专家');
    // 状态行提示模型跟随专家（§11.1：专家指定模型时 UI 可见）
    await expect(page.locator('#chatRoleStatus')).toContainText('模型跟随专家');
});
