const { test, expect } = require('@playwright/test');
const row = (page, id) => page.locator(`.chat-sess[data-session-id="${id}"]`);
const group = (page, id) => page.locator(`.chat-session-group[data-group="${id}"]`);
const mainTags = (page) => page.locator('.chat-head-main .chat-session-tags');

async function start(page, theme = 'dark', initialSessions) {
    const updated = Date.now();
    const session = (key, title, extra = {}) => ({ key, updated, firstMessage: title, metadata: { title }, ...extra });
    const state = {
        sessions: [
            session('web:pinned', '桌面应用发布计划', { pinned: true }),
            session('web:multi', '复杂问题专家复盘', { pinned: true, starred: true, metadata: { title: '复杂问题专家复盘', expertId: 'architect', expertNameSnapshot: '架构顾问' } }),
            session('web:starred', '产品需求与验收记录', { starred: true }),
            session('web:expert', 'Java 后端性能分析', { metadata: { title: 'Java 后端性能分析', expertId: 'engineer', expertNameSnapshot: '性能专家' } }),
            session('qqbot:account:group:team-openid', '客户问题与处理记录', { protected: true, channel: 'qqbot', chatId: 'team-openid' }),
            session('web:normal', '周末的阅读计划'),
            session('agent:internal', '内部运行会话', { channel: 'agent' }),
        ],
        failWrite: false, channelEnabled: true, calls: [], errors: [],
    };
    if (initialSessions) state.sessions = initialSessions;
    page.on('pageerror', (error) => state.errors.push(error.message));
    await page.addInitScript((theme) => {
        localStorage.setItem('deskApiBase', location.origin);
        window.glaDOS = {
            platform: 'darwin', getPrefs: async () => ({ prefs: { theme, onboardingDone: true, notifications: {} } }),
            getAuthStatus: async () => ({ authEnabled: false, authenticated: true, username: 'test' }),
            getBackendStatus: async () => ({ state: 'running' }),
            onPrefsChanged() {}, onBackendStateChange() {}, onWindowFocus() {}, onDeepLink() {}, rendererReady() {},
        };
    }, theme);
    await page.route('**/api/**', async (route) => {
        const request = route.request();
        const uri = decodeURIComponent(new URL(request.url()).pathname);
        const method = request.method();
        const body = request.postData() ? request.postDataJSON() : null;
        state.calls.push({ uri, method, body });
        const defaults = {
            '/api/sessions': state.sessions,
            '/api/models': [{ name: 'demo', authorized: true }], '/api/config/model': { model: 'demo' }, '/api/config/agent': {},
            '/api/channels': [{ name: 'qqbot', enabled: state.channelEnabled }],
            '/api/security/approvals': [], '/api/subagents': [], '/api/agents': { agents: [{ id: 'engineer', name: '性能专家', availableForIdentityChat: true }] },
        };
        let data = defaults[uri] || {};
        if (/^\/api\/sessions\/[^/]+$/.test(uri)) data = [
            { messageId: 'u1', role: 'user', content: '请帮我梳理这个问题的重点。', createdAt: updated },
            { messageId: 'a1', role: 'assistant', content: '可以先明确目标，再逐项确认现状与下一步安排。', createdAt: updated + 1 },
        ];
        if (uri.endsWith('/preferences') && method === 'PUT') {
            if (state.failWrite) return route.fulfill({ status: 500, contentType: 'application/json', body: '{"error":"保存失败"}' });
            const sess = state.sessions.find((item) => item.key === uri.slice('/api/sessions/'.length, -'/preferences'.length));
            Object.assign(sess, body);
            data = { pinned: sess.pinned === true, starred: sess.starred === true };
        }
        if (uri === '/api/chat/stream') return route.fulfill({ status: 200, contentType: 'text/event-stream', body: 'data: [DONE]\n\n' });
        return route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify(data) });
    });
    const initial = initialSessions ? initialSessions.find((item) => item.key.startsWith('web:')).key : 'web:normal';
    await page.goto('/#chat?session=' + encodeURIComponent(initial));
    await expect(page.locator('.chat-sess')).toHaveCount(state.sessions.filter((item) => item.key.startsWith('web:') || item.protected).length);
    return state;
}
async function action(page, id, name) {
    await row(page, id).hover();
    await row(page, id).getByRole('button', { name: '更多操作', exact: true }).click();
    await page.getByRole('menuitemradio', { name, exact: true }).click();
}

test('groups show explicit labels/counts, preserve overlapping identities, and keep internal sessions out', async ({ page }) => {
    const state = await start(page);
    expect(await page.locator('.chat-session-group').evaluateAll((nodes) => nodes.map((node) => node.dataset.group))).toEqual(['pinned', 'starred', 'expert', 'channel', 'standard']);
    await expect(group(page, 'pinned').locator('.chat-sess')).toHaveCount(2);
    await expect(group(page, 'pinned').locator('.chat-session-group-count')).toHaveText('2');
    await expect(row(page, 'web:multi').locator('.chat-session-badge')).toHaveCount(0);
    await expect(row(page, 'web:multi').locator('.chat-sess-star')).toHaveAttribute('title', '已收藏');
    await expect(row(page, 'web:multi').locator('.chat-sess-main')).toHaveAttribute('title', /架构顾问/);
    await expect(group(page, 'expert').locator('.chat-sess-main')).toHaveAttribute('title', /性能专家/);
    await expect(group(page, 'channel')).toContainText('QQ Bot');
    await expect(row(page, 'agent:internal')).toHaveCount(0);
    await row(page, 'web:multi').locator('.chat-sess-main').click();
    await expect(mainTags(page)).toHaveText('置顶收藏专家 · 架构顾问');
    await expect(row(page, 'web:multi')).toHaveClass(/active/);
    const weights = await page.locator('.chat-session-group-name').evaluateAll((nodes) => nodes.map((node) => Number(getComputedStyle(node).fontWeight)));
    expect(weights.every((weight) => weight === 600)).toBe(true);
    expect(await page.locator('.chat-session-group-count').evaluateAll((nodes) => nodes.every((node) => getComputedStyle(node).fontWeight === '400'))).toBe(true);
    const time = row(page, 'web:multi').locator('.chat-sess-updated');
    await expect(time).toHaveText(/^更新于 \d{4}-\d{2}-\d{2} \d{2}:\d{2}:\d{2}$/);
    await expect(time).toHaveAttribute('datetime', new Date(state.sessions.find((item) => item.key === 'web:multi').updated).toISOString());
    const titleRect = await row(page, 'web:multi').locator('.chat-sess-title').boundingBox();
    const timeRect = await time.boundingBox();
    expect(timeRect.y).toBeGreaterThanOrEqual(titleRect.y + titleRect.height);
    expect(state.errors).toEqual([]);
});

test('pin/favorite changes update badges, groups and header immediately and survive reload', async ({ page }) => {
    const state = await start(page);
    await action(page, 'web:normal', '收藏');
    await expect(group(page, 'starred').locator('[data-session-id="web:normal"]')).toHaveCount(1);
    await expect(mainTags(page)).toHaveText('收藏');
    await action(page, 'web:normal', '置顶');
    await expect(group(page, 'pinned').locator('[data-session-id="web:normal"]')).toHaveCount(1);
    await expect(mainTags(page)).toHaveText('置顶收藏');
    await action(page, 'web:normal', '取消置顶');
    await expect(group(page, 'starred').locator('[data-session-id="web:normal"]')).toHaveCount(1);
    await page.reload();
    await expect(mainTags(page)).toHaveText('收藏');
    await action(page, 'web:normal', '取消收藏');
    await expect(group(page, 'standard').locator('[data-session-id="web:normal"]')).toHaveCount(1);
    expect(state.calls.filter((call) => call.method === 'PUT').map((call) => call.body)).toEqual([{ starred: true }, { pinned: true }, { pinned: false }, { starred: false }]);
    expect(state.errors).toEqual([]);
});

test('desktop custom groups can be created and historical conversations moved between groups', async ({ page }) => {
    await start(page);
    await page.getByRole('button', { name: '新建对话分组', exact: true }).click();
    const dialog = page.getByRole('dialog');
    await dialog.locator('.field input').fill('项目研发');
    await dialog.getByRole('button', { name: '创建', exact: true }).click();
    const custom = page.locator('.chat-session-group').filter({ hasText: '项目研发' });
    await expect(custom).toBeVisible();
    await action(page, 'web:normal', '项目研发');
    await expect(custom.locator('[data-session-id="web:normal"]')).toHaveCount(1);
    await expect(group(page, 'standard').locator('[data-session-id="web:normal"]')).toHaveCount(0);
    await page.reload();
    await expect(page.locator('.chat-session-group').filter({ hasText: '项目研发' }).locator('[data-session-id="web:normal"]')).toHaveCount(1);
    expect((await page.locator('.chat-session-group').evaluateAll((nodes) => nodes.map((node) => node.dataset.group))).some((id) => id.startsWith('custom:'))).toBe(true);
});

test('desktop keeps system group order and creates new drafts in the selected group', async ({ page }) => {
    await start(page);
    await page.getByRole('button', { name: '新建对话分组', exact: true }).click();
    const dialog = page.getByRole('dialog');
    await dialog.locator('.field input').fill('项目研发');
    await dialog.getByRole('button', { name: '创建', exact: true }).click();

    expect(await page.locator('.chat-session-group').evaluateAll((nodes) => nodes.map((node) => node.dataset.group))).toEqual([
        'pinned', 'starred', 'expert', 'channel', expect.stringMatching(/^custom:/), 'standard',
    ]);
    await expect(page.getByRole('button', { name: '在专家对话中新建对话', exact: true })).toHaveCount(0);
    await expect(page.getByRole('button', { name: '在渠道对话中新建对话', exact: true })).toHaveCount(0);

    await page.getByRole('button', { name: '在置顶中新建对话', exact: true }).click();
    const pinnedDraft = page.locator('.chat-session-group[data-group="pinned"] .chat-sess.active');
    await expect(pinnedDraft).toHaveCount(1);

    await page.getByRole('button', { name: '在收藏中新建对话', exact: true }).click();
    await expect(page.locator('.chat-session-group[data-group="starred"] .chat-sess.active')).toHaveCount(1);

    await page.getByRole('button', { name: '在项目研发中新建对话', exact: true }).click();
    await expect(page.locator('.chat-session-group').filter({ hasText: '项目研发' }).locator('.chat-sess.active')).toHaveCount(1);

    await page.getByRole('button', { name: '新对话', exact: true }).click();
    await expect(page.locator('.chat-session-group[data-group="standard"] .chat-sess.active')).toHaveCount(1);
});

test('desktop customizes non-pinned group order and persists it', async ({ page }) => {
    await start(page);
    await expect(group(page, 'pinned').getByRole('button', { name: '拖动分组：置顶' })).toHaveCount(0);
    await group(page, 'channel').getByRole('button', { name: '拖动分组：渠道对话' }).dragTo(group(page, 'starred'));
    expect(await page.locator('.chat-session-group').evaluateAll((nodes) => nodes.map((node) => node.dataset.group))).toEqual([
        'pinned', 'channel', 'starred', 'expert', 'standard',
    ]);
    await page.reload();
    expect(await page.locator('.chat-session-group').evaluateAll((nodes) => nodes.map((node) => node.dataset.group))).toEqual([
        'pinned', 'channel', 'starred', 'expert', 'standard',
    ]);
});

test('desktop sessions can be dragged into a custom group and back to a system group', async ({ page }) => {
    await start(page);
    await page.getByRole('button', { name: '新建对话分组', exact: true }).click();
    const dialog = page.getByRole('dialog');
    await dialog.locator('.field input').fill('拖拽测试');
    await dialog.getByRole('button', { name: '创建', exact: true }).click();
    const custom = page.locator('.chat-session-group').filter({ hasText: '拖拽测试' });
    await row(page, 'web:normal').dragTo(custom);
    await expect(custom.locator('[data-session-id="web:normal"]')).toHaveCount(1);
    await expect(group(page, 'standard')).toHaveAttribute('data-drop-target', 'system');
    await row(page, 'web:normal').dragTo(group(page, 'standard'));
    await expect(custom.locator('[data-session-id="web:normal"]')).toHaveCount(1);
    await action(page, 'web:normal', '移出自定义分组');
    await expect(group(page, 'standard').locator('[data-session-id="web:normal"]')).toHaveCount(1);
    await expect(custom.locator('[data-session-id="web:normal"]')).toHaveCount(0);
});

test('dropping a gladoss file on chat clears the attachment overlay before opening import', async ({ page }) => {
    await start(page);
    await page.evaluate(() => {
        const dataTransfer = new DataTransfer();
        dataTransfer.items.add(new File(['GLADOS-SHARE'], 'dragged.gladoss', { type: 'application/octet-stream' }));
        document.dispatchEvent(new DragEvent('dragenter', { bubbles: true, cancelable: true, dataTransfer }));
        document.dispatchEvent(new DragEvent('drop', { bubbles: true, cancelable: true, dataTransfer }));
    });
    await expect(page.locator('.chat-drop')).toBeHidden();
    await expect(page.getByRole('dialog')).toContainText('已识别拖入的配置文件：dragged.gladoss');
});

test('failed preference writes retain the saved group and status; search matches expert/channel names', async ({ page }) => {
    const state = await start(page);
    state.failWrite = true;
    await action(page, 'web:normal', '收藏');
    await expect(page.getByRole('alert')).toContainText('错误：操作失败：保存失败');
    await expect(group(page, 'standard').locator('[data-session-id="web:normal"]')).toHaveCount(1);
    await expect(mainTags(page)).toHaveCount(0);
    await page.getByRole('searchbox', { name: '搜索会话' }).fill('架构顾问');
    await expect(page.locator('.chat-sess')).toHaveCount(1);
    await expect(group(page, 'pinned')).toContainText('复杂问题专家复盘');
    await page.getByRole('searchbox', { name: '搜索会话' }).fill('QQ Bot');
    await expect(page.locator('.chat-sess')).toHaveCount(1);
    await expect(group(page, 'channel')).toBeVisible();
    await page.getByRole('searchbox', { name: '搜索会话' }).fill('找不到这个对话');
    await expect(page.locator('.chat-session-group')).toHaveCount(0);
    await expect(page.getByText('没有匹配的会话', { exact: true })).toBeVisible();
});

test('channel conversations show their destination, preserve protected history, and route replies to that target', async ({ page }) => {
    const state = await start(page);
    const id = 'qqbot:account:group:team-openid';
    await row(page, id).locator('.chat-sess-main').click();
    await expect(mainTags(page)).toHaveText('渠道 · QQ Bot');
    await expect(page.locator('.chat-composer-hint')).toHaveText('回复将同步发送至渠道');
    await expect(page.locator('.chat-tool[data-tool="role"]')).toBeHidden();
    await expect(page.locator('.chat-msg-actions').getByRole('button', { name: '删除', exact: true })).toBeDisabled();
    await row(page, id).hover();
    await row(page, id).getByRole('button', { name: '更多操作' }).click();
    await expect(page.getByRole('menuitemradio', { name: '重命名', exact: true })).toHaveCount(0);
    await expect(page.getByRole('menuitemradio', { name: '收藏', exact: true })).toHaveCount(0);
    await expect(page.getByRole('menuitemradio', { name: '删除', exact: true })).toBeDisabled();
    await page.keyboard.press('Escape');
    state.channelEnabled = false;
    await page.getByRole('textbox', { name: '消息输入框' }).fill('回复渠道问题');
    await page.getByRole('button', { name: '发送', exact: true }).click();
    await expect(page.locator('.toast').filter({ hasText: '注意：当前渠道未启用，只能查看历史对话' })).toBeVisible();
    await expect(page.getByRole('textbox', { name: '消息输入框' })).toHaveValue('回复渠道问题');
    expect(state.calls.filter((call) => call.uri === '/api/chat/stream')).toHaveLength(0);
    state.channelEnabled = true;
    await page.getByRole('button', { name: '发送', exact: true }).click();
    await expect.poll(() => state.calls.filter((call) => call.uri === '/api/chat/stream').length).toBe(1);
    expect(state.calls.find((call) => call.uri === '/api/chat/stream').body).toMatchObject({ sessionId: id, outboundChannel: 'qqbot', outboundChatId: 'team-openid' });
    expect(state.errors).toEqual([]);
});

for (const theme of ['light', 'dark']) test(`${theme} groups remain readable and fit the minimum window`, async ({ page }) => {
    const state = await start(page, theme);
    await row(page, 'web:multi').locator('.chat-sess-main').click();
    await page.setViewportSize({ width: 1440, height: 1100 });
    await page.screenshot({ path: `test-results/chat-session-groups-${theme}.png` });
    for (const toggle of await page.locator('.chat-session-group-toggle').all()) await toggle.click();
    const headers = page.locator('.chat-session-group-head');
    const firstHeader = await headers.first().boundingBox(), lastHeader = await headers.last().boundingBox();
    const sidebar = await page.locator('.chat-side').boundingBox();
    await page.screenshot({ path: `test-results/chat-session-group-headings-${theme}.png`, clip: {
        x: sidebar.x, y: firstHeader.y - 8, width: sidebar.width, height: lastHeader.y + lastHeader.height - firstHeader.y + 16,
    } });

    const badgeColors = await mainTags(page).locator('.chat-session-badge').evaluateAll((nodes) => nodes.map((node) => getComputedStyle(node).color));
    expect(new Set(badgeColors).size).toBe(3);
    await page.setViewportSize({ width: 960, height: 620 });
    expect(await page.locator('.view.chat').evaluate((el) => el.scrollWidth <= el.clientWidth)).toBe(true);
    const fits = await page.locator('.chat-main-head').evaluate((el) => [...el.querySelectorAll('.chat-head-main, .chat-msg-actions, .chat-act-toggle')].every((child) => {
        const bounds = child.getBoundingClientRect(), head = el.getBoundingClientRect();
        return bounds.left >= head.left && bounds.right <= head.right && bounds.bottom <= head.bottom;
    }));
    expect(fits).toBe(true);
    expect(state.errors).toEqual([]);
});

test('each group sorts by latest update; receiving fresh summaries and sending messages update the order', async ({ page }) => {
    const older = Date.now() - 3600000, newer = Date.now() - 600000;
    const kinds = [
        { group: 'pinned', fields: { pinned: true } },
        { group: 'starred', fields: { starred: true } },
        { group: 'expert', fields: { metadata: { expertId: 'engineer' } } },
        { group: 'channel', fields: { protected: true, channel: 'qqbot', chatId: 'team-openid' } },
        { group: 'standard', fields: {} },
    ];
    const sessions = kinds.flatMap(({ group: name, fields }) => ['older', 'newer'].map((age) => ({
        key: (name === 'channel' ? 'qqbot:' : 'web:') + name + '-' + age,
        firstMessage: name + '-' + age, ...fields,
        updated: age === 'older' ? older : new Date(newer).toISOString(),
        // 即使渠道携带旧的 pinned 属性，组内也只按更新时间排序。
        ...(name === 'channel' && age === 'older' ? { pinned: true } : {}),
    })));
    sessions.push({ key: 'web:no-time', firstMessage: '没有更新时间的历史会话', updated: null });
    const state = await start(page, 'dark', sessions);
    for (const { group: name } of kinds) {
        const prefix = name === 'channel' ? 'qqbot:' : 'web:';
        const expected = [prefix + name + '-newer', prefix + name + '-older'];
        if (name === 'standard') expected.push('web:no-time');
        expect(await group(page, name).locator('.chat-sess').evaluateAll((nodes) => nodes.map((node) => node.dataset.sessionId))).toEqual(expected);
    }
    await expect(row(page, 'web:no-time').locator('.chat-sess-updated')).toHaveText('暂无更新时间');
    // 浏览历史本身不会把旧对话排到前面。
    await row(page, 'web:standard-older').locator('.chat-sess-main').click();
    await expect(group(page, 'standard').locator('.chat-sess').first()).toHaveAttribute('data-session-id', 'web:standard-newer');
    // 后端的新摘要立即更新日期和排序。
    const updated = Date.now() - 1000;
    state.sessions.find((item) => item.key === 'web:pinned-older').updated = updated;
    await page.evaluate(() => Desk.bus.emit('backend', { state: 'running' }));
    await expect(group(page, 'pinned').locator('.chat-sess').first()).toHaveAttribute('data-session-id', 'web:pinned-older');
    await expect(row(page, 'web:pinned-older').locator('.chat-sess-updated')).toHaveAttribute('datetime', new Date(updated).toISOString());
    // 本地发送后先更新列表，较慢的旧摘要不会把新时间覆盖掉。
    const sentAt = Date.now();
    await page.getByRole('textbox', { name: '消息输入框' }).fill('继续当前对话');
    await page.getByRole('button', { name: '发送', exact: true }).click();
    await expect(group(page, 'standard').locator('.chat-sess').first()).toHaveAttribute('data-session-id', 'web:standard-older');
    const displayed = await row(page, 'web:standard-older').locator('.chat-sess-updated').getAttribute('datetime');
    expect(Date.parse(displayed)).toBeGreaterThanOrEqual(sentAt);
    expect(state.errors).toEqual([]);
});

test('group collapse persists across refresh; search temporarily reveals matches without changing saved state', async ({ page }) => {
    await start(page);
    const toggle = group(page, 'expert').getByRole('button', { name: /^专家对话/ });
    await toggle.click();
    await expect(toggle).toHaveAttribute('aria-expanded', 'false');
    await expect(row(page, 'web:expert')).toBeHidden();
    await page.reload();
    await expect(toggle).toHaveAttribute('aria-expanded', 'false');
    await page.getByRole('searchbox', { name: '搜索会话' }).fill('性能专家');
    await expect(row(page, 'web:expert')).toBeVisible();
    await page.getByRole('searchbox', { name: '搜索会话' }).fill('');
    await expect(row(page, 'web:expert')).toBeHidden();
    await toggle.focus();
    await page.keyboard.press('Enter');
    await expect(row(page, 'web:expert')).toBeVisible();
});
