const { test, expect } = require('@playwright/test');
const pendingQuestion = (overrides = {}) => ({
    id: 'question-1', sessionKey: 'web:main', originSessionKey: 'web:main', askedBy: '架构顾问',
    createdAt: Date.now(), expiresAt: Date.now() + 180000, currentIndex: 0, totalQuestions: 2,
    questions: [
        { header: '处理方向', question: '你希望先处理哪一部分？', multiSelect: false, options: [{ label: '快速处理', description: '先解决当前问题' }, { label: '完整检查', description: '同时检查相关流程' }] },
        { header: '关注重点', question: '还需要关注哪些方面？', multiSelect: true, options: [{ label: '稳定性' }, { label: '可观测性' }] },
    ], ...overrides,
});
async function start(page, options = {}) {
    const state = { questions: options.questions || [], approvals: options.approvals || [], verifications: options.verifications || [], calls: [], errors: [], reads: 0, holdRead: false, blocked: [], failAnswer: false };
    page.on('pageerror', (error) => state.errors.push(error.message));
    await page.addInitScript((theme) => {
        localStorage.setItem('deskApiBase', location.origin);
        window.glaDOS = {
            platform: 'darwin', getPrefs: async () => ({ prefs: { theme, onboardingDone: true, notifications: {} } }),
            getAuthStatus: async () => ({ authEnabled: false, authenticated: true, username: 'test' }), getBackendStatus: async () => ({ state: 'running' }),
            onPrefsChanged() {}, onBackendStateChange() {}, onWindowFocus() {}, onDeepLink() {}, rendererReady() {},
        };
    }, options.theme || 'dark');
    await page.route('**/api/**', async (route) => {
        const request = route.request(), uri = decodeURIComponent(new URL(request.url()).pathname), method = request.method();
        if (uri === '/api/local-file' || uri.startsWith('/api/files/')) {
            state.calls.push({ uri, method, query: new URL(request.url()).search });
            return route.fulfill({ status: 200, contentType: 'image/png', body: Buffer.from('iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mP8z8BQDwAEhQGAhKmMIQAAAABJRU5ErkJggg==', 'base64') });
        }
        const body = request.postData() ? request.postDataJSON() : null;
        state.calls.push({ uri, method, body });
        let data = {
            '/api/sessions': [{ key: 'web:main', metadata: { title: '当前对话' } }, { key: 'web:other', metadata: { title: '其他对话' } }],
            '/api/sessions/web:main': options.messages || [], '/api/sessions/web:other': [],
            '/api/models': [{ name: 'demo', authorized: true }], '/api/config/model': { model: 'demo' }, '/api/config/agent': { security: { auditAi: { enabled: true, model: 'demo' } } },
            '/api/security/approvals': { approvals: state.approvals, auditing: [], pendingVerifications: state.verifications },
            '/api/security/approvals/grants': { grants: [] }, '/api/security/approvals/audit': { events: [] },
            '/api/subagents': [], '/api/agents': { agents: [] },
        }[uri] || {};
        if (uri === '/api/agent/questions') {
            state.reads++;
            data = JSON.parse(JSON.stringify({ questions: state.questions }));
            if (state.holdRead) await new Promise((resolve) => state.blocked.push(resolve));
        } else if (uri.startsWith('/api/agent/questions/') && method === 'POST') {
            if (state.failAnswer) return route.fulfill({ status: 500, contentType: 'application/json', body: '{"error":"网络暂不可用"}' });
            const item = state.questions.find((question) => question.id === uri.split('/').at(-1));
            if (!item) return route.fulfill({ status: 404, contentType: 'application/json', body: '{}' });
            // 与真实后端一致：导航不提交，最终一次提交整个 answers 数组，{} 仍表示取消。
            if (body.answers && (!Array.isArray(body.answers) || body.answers.length !== item.questions.length))
                return route.fulfill({ status: 400, contentType: 'application/json', body: '{"error":"答案数量不符"}' });
            state.questions = state.questions.filter((question) => question !== item);
            data = { success: true };
        } else if (uri.startsWith('/api/security/approvals/verifications/') && method === 'POST') state.verifications = [];
        else if (uri.startsWith('/api/security/approvals/') && method === 'POST') state.approvals = [];
        return route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify(data) });
    });
    await page.goto(options.path || '/#chat?session=web%3Amain');
    await expect(page.locator('.chat-sess')).toHaveCount(2);
    page.interactionState = state;
    return state;
}
const refresh = (page) => page.evaluate(() => Desk.bus.emit('focus', true));
const answers = (state) => state.calls.filter((call) => call.method === 'POST' && call.uri.startsWith('/api/agent/questions/'));
test.afterEach(async ({ page }) => expect(page.interactionState?.errors || []).toEqual([]));

const drawerOf = (page) => page.getByRole('region', { name: 'AI 问询', exact: true });

test('long composer drafts grow to a limit and then scroll vertically', async ({ page }) => {
    await start(page);
    const input = page.getByRole('textbox', { name: '消息输入框' });
    await input.fill(Array.from({ length: 80 }, (_, index) => `第 ${index + 1} 行内容`).join('\n'));
    await expect.poll(() => input.evaluate((el) => ({ height: el.getBoundingClientRect().height, overflowY: getComputedStyle(el).overflowY, scrollable: el.scrollHeight > el.clientHeight }))).toEqual({ height: 300, overflowY: 'auto', scrollable: true });
    await input.fill('短消息');
    await expect.poll(() => input.evaluate((el) => ({ overflowY: getComputedStyle(el).overflowY, scrollable: el.scrollHeight > el.clientHeight }))).toEqual({ overflowY: 'hidden', scrollable: false });
});

test('history loads local images with the history session identity', async ({ page }) => {
    const state = await start(page, { messages: [{ role: 'assistant', content: '![历史图片](file:///tmp/历史%20图片.png)' }] });
    const image = page.locator('.chat-msg.assistant img[alt="历史图片"]');
    await expect.poll(() => image.evaluate((el) => el.naturalWidth)).toBeGreaterThan(0);
    const request = state.calls.find((call) => call.uri === '/api/local-file');
    const query = new URLSearchParams(request.query);
    expect(query.get('path')).toBe('/tmp/历史 图片.png');
    expect(query.get('sessionKey')).toBe('web:main');
});

test('history restores uploaded images from absolute and relative paths', async ({ page }) => {
    const state = await start(page, { messages: [{ role: 'user', content: '图片', images: [
        '/Users/test/.glados/workspace/uploads/历史 图片.png',
        'C:\\Users\\test\\workspace\\uploads\\windows.png',
    ], referenceImages: ['uploads/reference.png'] }] });
    const images = page.locator('.chat-msg.user .chat-att-img');
    await expect(images).toHaveCount(3);
    for (let i = 0; i < 3; i++) await expect.poll(() => images.nth(i).evaluate((el) => el.naturalWidth)).toBeGreaterThan(0);
    expect(state.calls.filter((call) => call.uri.startsWith('/api/files/')).map((call) => call.uri)).toEqual(expect.arrayContaining([
        '/api/files/uploads/历史 图片.png', '/api/files/uploads/windows.png', '/api/files/uploads/reference.png',
    ]));
    await page.getByRole('button', { name: '放大查看图片：历史 图片.png' }).click();
    await expect(page.getByRole('dialog', { name: '历史 图片.png' }).locator('.chat-preview-img')).toHaveAttribute('src', /^blob:/);
    await page.reload();
    await expect.poll(() => page.locator('.chat-msg.user .chat-att-img').first().evaluate((el) => el.naturalWidth)).toBeGreaterThan(0);
});

test('hidden window polls for new questions and sends one notification per question', async ({ page }) => {
    const state = await start(page);
    await expect.poll(() => state.reads).toBeGreaterThan(0);
    await page.evaluate(() => {
        window.__questionNotifications = [];
        Desk.notify = (...args) => { window.__questionNotifications.push(args); return Promise.resolve({ shown: true }); };
        Object.defineProperty(document, 'hidden', { configurable: true, get: () => true });
        Desk.nav('settings');
    });
    state.questions = [pendingQuestion({ sessionKey: 'agent:worker', originSessionKey: 'web:other' }),
        pendingQuestion({ id: 'expired', expiresAt: Date.now() - 1000 })];
    await expect.poll(() => page.evaluate(() => window.__questionNotifications.length)).toBe(1);
    expect(await page.evaluate(() => window.__questionNotifications[0])).toEqual([
        'question', 'AI 等待你的回答', '有一项提问等待你的回答。', 'glados://session/web%3Aother',
    ]);
    const reads = state.reads;
    await expect.poll(() => state.reads, { timeout: 5000 }).toBeGreaterThan(reads);
    expect(await page.evaluate(() => window.__questionNotifications.length)).toBe(1);
    state.questions.push(pendingQuestion({ id: 'question-2', sessionKey: '', originSessionKey: '' }));
    await expect.poll(() => page.evaluate(() => window.__questionNotifications.length)).toBe(2);
    expect(await page.evaluate(() => window.__questionNotifications[1][3])).toBe('glados://open/chat');
});

test('question polling starts when the application opens on another page', async ({ page }) => {
    const state = await start(page, { path: '/#settings' });
    await expect.poll(() => state.reads).toBeGreaterThan(0);
    await expect(page.locator('[data-page="settings"].view')).toBeVisible();
});

test('drawer supports freely revisiting questions and submits all revised answers only on confirmation', async ({ page }) => {
    const state = await start(page, { questions: [pendingQuestion()] });
    const drawer = drawerOf(page);
    await expect(drawer).toContainText('第 1 / 2 题');
    await expect(page.getByRole('dialog')).toHaveCount(0);
    await expect(drawer.getByRole('button', { name: '上一题', exact: true })).toBeDisabled();
    await drawer.getByRole('radio', { name: /^快速处理/ }).check();
    const reads = state.reads;
    await refresh(page);
    await expect.poll(() => state.reads).toBeGreaterThan(reads);
    await expect(drawer.getByRole('radio', { name: /^快速处理/ })).toBeChecked();
    await page.keyboard.press('Escape');
    await expect(drawer).toBeVisible();
    await drawer.getByRole('button', { name: '下一题', exact: true }).click();
    await expect(drawer).toContainText('第 2 / 2 题');
    await expect(drawer.getByRole('button', { name: '下一题', exact: true })).toBeDisabled();
    await drawer.getByRole('checkbox', { name: '稳定性', exact: true }).check();
    await drawer.getByRole('checkbox', { name: /^其他/ }).check();
    await drawer.getByRole('textbox', { name: '其他答案' }).fill('也要兼容旧配置');
    await drawer.getByRole('button', { name: '上一题', exact: true }).click();
    await expect(drawer.getByRole('radio', { name: /^快速处理/ })).toBeChecked();
    await drawer.getByRole('radio', { name: /^完整检查/ }).check();
    await drawer.getByRole('button', { name: '下一题', exact: true }).click();
    await expect(drawer.getByRole('checkbox', { name: '稳定性', exact: true })).toBeChecked();
    await expect(drawer.getByRole('textbox', { name: '其他答案' })).toHaveValue('也要兼容旧配置');
    await refresh(page);
    await expect(drawer).toContainText('第 2 / 2 题 · 已答 2 题');
    expect(answers(state)).toHaveLength(0);
    // 可从任意一题确认整份答案，不必再次翻到最后一题。
    await drawer.getByRole('button', { name: '上一题', exact: true }).click();
    await drawer.getByRole('button', { name: '提交答案', exact: true }).click();
    await expect(drawer).toBeHidden();
    expect(answers(state).map((call) => call.body)).toEqual([{ answers: [
        { selected: ['完整检查'], other: '' },
        { selected: ['稳定性'], other: '也要兼容旧配置' },
    ] }]);
});

test('navigation permits unanswered questions; final validation locates the first missing answer', async ({ page }) => {
    const state = await start(page, { questions: [pendingQuestion()] });
    const drawer = drawerOf(page);
    await drawer.getByRole('button', { name: '下一题', exact: true }).click();
    await expect(drawer).toContainText('第 2 / 2 题');
    await drawer.getByRole('checkbox', { name: '稳定性', exact: true }).check();
    await drawer.getByRole('button', { name: '提交答案', exact: true }).click();
    await expect(drawer).toContainText('第 1 / 2 题');
    await expect(drawer.getByRole('alert')).toContainText('第 1 题尚未作答');
    expect(answers(state)).toHaveLength(0);
    await drawer.getByRole('radio', { name: /^其他/ }).check();
    await drawer.getByRole('textbox', { name: '其他答案' }).fill('   ');
    await drawer.getByRole('button', { name: '提交答案', exact: true }).click();
    await expect(drawer.getByRole('alert')).toBeVisible();
    await drawer.getByRole('textbox', { name: '其他答案' }).fill('先补充背景');
    await expect(drawer.getByRole('alert')).toBeHidden();
    await drawer.getByRole('button', { name: '提交答案', exact: true }).click();
    await expect(drawer).toBeHidden();
    expect(answers(state)[0].body.answers).toEqual([{ selected: [], other: '先补充背景' }, { selected: ['稳定性'], other: '' }]);
});

test('collapsing, polling and page switches preserve delegated question drafts and the current question', async ({ page }) => {
    const state = await start(page, { questions: [pendingQuestion({ sessionKey: 'agent:worker', originSessionKey: 'web:other', delegated: true })] });
    const drawer = drawerOf(page);
    await expect(drawer).toContainText('来自委派任务');
    await drawer.getByRole('radio', { name: /^其他/ }).check();
    await drawer.getByRole('textbox', { name: '其他答案' }).fill('先补充背景');
    await drawer.getByRole('button', { name: '下一题', exact: true }).click();
    await drawer.getByRole('checkbox', { name: '稳定性', exact: true }).check();
    await drawer.getByRole('button', { name: '收起', exact: true }).click();
    await refresh(page);
    await expect(drawer).toHaveAttribute('aria-expanded', 'false');
    await expect(drawer.getByRole('button', { name: '提交答案', exact: true })).toBeHidden();
    expect(answers(state)).toHaveLength(0);
    await page.evaluate(() => Desk.nav('settings', { tab: 'security' }));
    await page.evaluate(() => Desk.nav('chat'));
    await expect(drawer).toBeVisible();
    await expect(drawer).toHaveAttribute('aria-expanded', 'false');
    await drawer.getByRole('button', { name: '展开问题', exact: true }).click();
    await expect(drawer).toContainText('第 2 / 2 题');
    await expect(drawer.getByRole('checkbox', { name: '稳定性', exact: true })).toBeChecked();
    await drawer.getByRole('button', { name: '上一题', exact: true }).click();
    await expect(drawer.getByRole('textbox', { name: '其他答案' })).toHaveValue('先补充背景');
    await drawer.getByRole('button', { name: '查看来源会话', exact: true }).click();
    await expect(page.locator('.chat-head-title')).toHaveText('其他对话');
    await drawer.getByRole('button', { name: '取消并停止', exact: true }).click();
    await expect(drawer).toBeHidden();
    expect(answers(state).at(-1).body).toEqual({});
});

test('collapse preference survives reload and automatic appearance preserves the composer draft and focus', async ({ page }) => {
    const state = await start(page);
    await page.locator('.chat-input').fill('正在编辑的草稿');
    state.questions = [pendingQuestion()];
    await refresh(page);
    const drawer = drawerOf(page);
    await expect(drawer).toBeVisible();
    await expect(drawer).toHaveAttribute('aria-expanded', 'false');
    await expect(page.locator('.chat-input')).toBeFocused();
    await expect(page.locator('.chat-input')).toHaveValue('正在编辑的草稿');
    await drawer.getByRole('button', { name: '展开问题', exact: true }).click();
    await drawer.getByRole('button', { name: '收起', exact: true }).click();
    await page.reload();
    await expect(drawer).toBeVisible();
    await expect(drawer).toHaveAttribute('aria-expanded', 'false');
    expect(answers(state)).toHaveLength(0);
});

test('answer submission failure keeps the question and selections available for retry', async ({ page }) => {
    const state = await start(page, { questions: [pendingQuestion({ questions: [pendingQuestion().questions[0]], totalQuestions: 1 })] });
    state.failAnswer = true;
    const drawer = drawerOf(page);
    await drawer.getByRole('radio', { name: /^完整检查/ }).check();
    await drawer.getByRole('button', { name: '提交答案', exact: true }).click();
    await expect(drawer.getByRole('alert')).toContainText('提交失败');
    await expect(drawer.getByRole('radio', { name: /^完整检查/ })).toBeChecked();
    state.failAnswer = false;
    await drawer.getByRole('button', { name: '提交答案', exact: true }).click();
    await expect(drawer).toBeHidden();
});

test('a late pre-cancel read cannot resurrect the canceled ask_user question', async ({ page }) => {
    const state = await start(page, { questions: [pendingQuestion()] });
    const drawer = drawerOf(page);
    await expect(drawer).toBeVisible();
    state.holdRead = true;
    await refresh(page);
    await expect.poll(() => state.blocked.length).toBe(1);
    await drawer.getByRole('button', { name: '取消并停止', exact: true }).click();
    await expect(drawer).toBeHidden();
    state.holdRead = false;
    state.blocked.forEach((release) => release());
    const reads = state.reads;
    await expect.poll(() => state.reads).toBeGreaterThan(reads);
    await expect(drawer).toBeHidden();
    expect(answers(state)).toHaveLength(1);
});

test('new queued questions do not replace the current draft and are shown after it is resolved', async ({ page }) => {
    const question = pendingQuestion().questions[0];
    const state = await start(page, { questions: [pendingQuestion({ questions: [question], totalQuestions: 1 })] });
    const drawer = drawerOf(page);
    await drawer.getByRole('radio', { name: /^完整检查/ }).check();
    state.questions.push(pendingQuestion({ id: 'question-2', questions: [{ ...question, header: '第二项问询' }], totalQuestions: 1 }));
    await refresh(page);
    await expect(drawer).toContainText('另有 1 项问询');
    await expect(drawer.getByRole('radio', { name: /^完整检查/ })).toBeChecked();
    await drawer.getByRole('button', { name: '提交答案', exact: true }).click();
    await expect(drawer).toContainText('第二项问询');
    await expect(drawer.getByRole('radio', { name: /^完整检查/ })).not.toBeChecked();
    await drawer.getByRole('button', { name: '取消并停止', exact: true }).click();
    await expect(drawer).toBeHidden();
    expect(answers(state).map(({ uri, body }) => ({ uri, body }))).toEqual([
        { uri: '/api/agent/questions/question-1', body: { answers: [{ selected: ['完整检查'], other: '' }] } },
        { uri: '/api/agent/questions/question-2', body: {} },
    ]);
});

test('expired questions close without submitting an answer', async ({ page }) => {
    await page.clock.install();
    const state = await start(page, { questions: [pendingQuestion({ expiresAt: Date.now() + 5000 })] });
    const drawer = drawerOf(page);
    await expect(drawer).toBeVisible();
    await page.clock.runFor(6000);
    await expect(drawer).toBeHidden();
    await refresh(page);
    expect(answers(state)).toHaveLength(0);
});

for (const theme of ['light', 'dark']) test(`${theme} drawer fits the minimum window and leaves conversation content readable and interactive`, async ({ page }) => {
    await page.setViewportSize({ width: 900, height: 640 });
    const messages = [{ messageId: 'a1', role: 'assistant', content: Array.from({ length: 20 }, (_, i) => `参考正文第 ${i + 1} 段：请结合上下文回答下方问题。`).join('\n\n'), createdAt: Date.now() }];
    await start(page, { theme, questions: [pendingQuestion()], messages });
    const drawer = drawerOf(page);
    await expect(drawer.getByRole('button', { name: '提交答案', exact: true })).toBeInViewport();
    await expect(page.getByRole('dialog')).toHaveCount(0);
    await expect(page.locator('.chat-input')).toBeInViewport();
    const geometry = await page.evaluate(() => {
        const rect = (selector) => { const { top, bottom, height } = document.querySelector(selector).getBoundingClientRect(); return { top, bottom, height }; };
        const messages = document.querySelector('.chat-msgs');
        messages.scrollTop = 0;
        const text = messages.querySelector('.chat-text');
        const range = document.createRange(); range.selectNodeContents(text);
        window.getSelection().removeAllRanges(); window.getSelection().addRange(range);
        return { messages: rect('.chat-msgs-host'), drawer: rect('.chat-question-drawer'), composer: rect('.chat-composer'), selected: String(window.getSelection()), overflow: document.documentElement.scrollWidth > innerWidth };
    });
    expect(geometry.messages.height).toBeGreaterThanOrEqual(120);
    expect(geometry.messages.bottom).toBeLessThanOrEqual(geometry.drawer.top);
    expect(geometry.drawer.bottom).toBeLessThanOrEqual(geometry.composer.top);
    expect(geometry.selected).toContain('参考正文');
    expect(geometry.overflow).toBe(false);
    await page.screenshot({ path: `test-results/ask-user-drawer-${theme}-minimum.png` });
    await page.evaluate(() => window.getSelection().removeAllRanges());
    await page.setViewportSize({ width: 1440, height: 900 });
    await page.screenshot({ path: `test-results/ask-user-drawer-${theme}.png` });
});

test('pending verification appears in the chat even if it arrives before the session list; it can be acknowledged', async ({ page }) => {
    const state = await start(page, { verifications: [{ id: 'verify-1', sessionKey: 'web:main', toolId: 'exec', command: 'git status', status: 'NEEDS_VERIFICATION' }] });
    const card = page.getByRole('group', { name: '执行结果待确认', exact: true });
    await expect(card).toContainText('git status');
    await card.getByRole('button', { name: '我已知悉', exact: true }).click();
    await expect(card).toHaveCount(0);
    expect(state.calls.find((call) => call.uri.endsWith('/verifications/verify-1') && call.method === 'POST').body).toEqual({});
});

test('other permission tools still show approval choices and submit scope with policy version', async ({ page }) => {
    const state = await start(page, { approvals: [{ id: 'approval-1', sessionKey: 'web:main', operationKind: 'FILE_WRITE', canonicalPaths: ['/tmp/example.md'], risk: 'HIGH', turnScopeAllowed: true, sessionScopeAllowed: false, policyVersion: 'v2', status: 'PENDING' }] });
    const card = page.getByRole('group', { name: '审批请求', exact: true });
    await expect(card).toContainText('写入文件');
    await expect(card.getByRole('button', { name: '允许当前会话', exact: true })).toHaveCount(0);
    await card.getByRole('button', { name: '本轮允许（含子 Agent）', exact: true }).click();
    await expect(card).toHaveCount(0);
    expect(state.calls.find((call) => call.uri.endsWith('/approvals/approval-1') && call.method === 'POST').body).toEqual({ approved: true, scope: 'TURN_DELEGATED', policyVersion: 'v2' });
});

test('both audit entries navigate to and focus the audit section, including a previously opened settings page', async ({ page }) => {
    await start(page);
    await page.locator('.chat-tool[data-tool="audit"]').click();
    await expect(page).toHaveURL(/settings\?tab=security&focus=audit/);
    await expect.poll(() => page.evaluate(() => document.activeElement?.dataset.securitySection)).toBe('audit');
    await expect(page.getByRole('heading', { name: '安全审计记录', exact: true })).toBeInViewport();
    await page.evaluate(() => Desk.nav('chat'));
    await page.locator('[data-cap2="audit"]').click();
    await expect(page).toHaveURL(/settings\?tab=security&focus=audit/);
    await expect.poll(() => page.evaluate(() => document.activeElement?.dataset.securitySection)).toBe('audit');
});
