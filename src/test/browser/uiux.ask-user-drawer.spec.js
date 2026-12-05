// ask_user 决策抽屉（AQD-01~05/08/09）：输入框上方可收起的问询面板。
// 覆盖：未作答拦截、分页推进、收起/× 不取消、灯泡恢复、草稿不自动展开、
// 只有「取消并停止」才取消、提交成功后关闭、多选题复选框渲染与多选回传、
// 超时后标记「已过期」且 × 可直接关闭、服务端不再等待时自动关闭并不挡新问询、
// 提交遇 404 自动收尾而不是困在重试。
const { test, expect } = require('@playwright/test');

const QUESTION = {
    id: 'q-tmp',
    sessionKey: 's', originSessionKey: 's', teamId: '', askedBy: '', delegated: false,
    createdAt: Date.now(), expiresAt: Date.now() + 300000,
    currentIndex: 0, totalQuestions: 2,
    questions: [
        { header: '方案', question: '选哪个方案？', multiSelect: false, options: [
            { label: '方案A', description: '稳妥' }, { label: '方案B', description: '激进' } ] },
        { header: '范围', question: '范围多大？', multiSelect: false, options: [
            { label: '小', description: '' }, { label: '大', description: '' } ] }
    ]
};

// 单题、多选（multiSelect:true）：用于验证复选框渲染与多选答案回传。
const MULTI_QUESTION = {
    id: 'q-multi',
    sessionKey: 's', originSessionKey: 's', teamId: '', askedBy: '', delegated: false,
    createdAt: Date.now(), expiresAt: Date.now() + 300000,
    currentIndex: 0, totalQuestions: 1,
    questions: [
        { header: '范围', question: '要包含哪些？', multiSelect: true, options: [
            { label: '日志', description: '' }, { label: '指标', description: '' }, { label: '链路', description: '' } ] }
    ]
};

// 另一条独立问询：用于验证旧卡片关闭后，新问询不会被挡住（题干可区分）。
const SECOND_QUESTION = {
    id: 'q-second',
    sessionKey: 's', originSessionKey: 's', teamId: '', askedBy: '', delegated: false,
    createdAt: Date.now(), expiresAt: Date.now() + 300000,
    currentIndex: 0, totalQuestions: 1,
    questions: [
        { header: '续跑', question: '新的一题：要继续吗？', multiSelect: false, options: [
            { label: '继续', description: '' }, { label: '停止', description: '' } ] }
    ]
};

function buildQuestionsApi(page, state, question = QUESTION,
                            isLast = (body) => Boolean(body) && body.questionIndex === 1) {
    return page.route(/\/api\/agent\/questions/, async (route) => {
        const active = state.question || question;
        if (route.request().method() === 'GET') {
            if (!state.questionReady || state.finished || state.serverHasQuestion === false) {
                return route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify({ questions: [] }) });
            }
            return route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify({ questions: [active] }) });
        }
        const body = await route.request().postDataJSON();
        state.posts.push(body);
        // 服务端已不再等待该问询（超时移除/已在别处处理）时如实返回 404。
        if (state.postStatus404 || state.serverHasQuestion === false) {
            return route.fulfill({ status: 404, contentType: 'application/json',
                body: JSON.stringify({ ok: false, error: '问询不存在或已失效' }) });
        }
        const isCancel = body && body.answers === null;
        const last = isLast(body);
        if (last || isCancel) state.finished = true;
        return route.fulfill({
            status: 200, contentType: 'application/json',
            body: JSON.stringify({
                ok: true, accepted: true, completed: last || isCancel,
                currentIndex: active.totalQuestions - 1, totalQuestions: active.totalQuestions
            })
        });
    });
}

async function openChatWithQuestions(page, state, options = {}) {
    // 首次引导是独立的首访浮层，与本需求无关；先标记已看过，避免其「开始指引」按钮
    // 在 720px 视口下遮住输入区抽屉的提交按钮。
    await page.addInitScript(() => {
        localStorage.setItem('glados_embedded_guide_v1', JSON.stringify({
            owner: { version: '2026-09-13.v1', enabled: true, hasChoice: true, started: true, dismissed: true, currentTask: 'provider', completed: ['provider', 'model', 'activate', 'chat', 'security-audit'] }
        }));
        localStorage.setItem('glados_page_guide_v1', JSON.stringify({ owner: { seen: { chat: true } } }));
    });
    await page.route('**/api/auth/check', route => route.fulfill({
        status: 200, contentType: 'application/json', body: JSON.stringify({ authenticated: false })
    }));
    await page.route('**/api/config/agent', route => route.fulfill({
        status: 200, contentType: 'application/json', body: JSON.stringify({ security: {} })
    }));
    await buildQuestionsApi(page, state, options.question, options.isLast);
    await page.goto('/');
}

test('ask_user 抽屉：未作答拦截、作答清除反馈、分页推进、提交关闭', async ({ page }) => {
    const state = { questionReady: true, finished: false, posts: [] };
    await openChatWithQuestions(page, state);

    const drawer = page.locator('#userQuestionDrawer');
    await expect(drawer).toBeVisible({ timeout: 8000 });
    // 空闲自动展开
    await expect(drawer).not.toHaveClass(/is-collapsed/);

    // 问题 1 可见，无预选值
    await expect(page.locator('.user-question-item[data-question-index="0"]')).toBeVisible();
    await expect(page.locator('.user-question-options input:checked')).toHaveCount(0);

    // 未作答点「下一步」：不发起提交、抽屉不关闭、给出页面反馈
    const before = state.posts.length;
    await page.locator('.user-question-drawer-submit').click();
    await expect(page.locator('.user-question-error.is-visible')).toBeVisible();
    await expect(page.locator('.user-question-item.is-unanswered')).toHaveCount(1);
    expect(state.posts.length).toBe(before);
    await expect(page.locator('.user-question-item[data-question-index="0"]')).toBeVisible();

    // 勾选后错误反馈消失
    await page.locator('.user-question-option', { hasText: '方案A' }).locator('input').check();
    await expect(page.locator('.user-question-error.is-visible')).toHaveCount(0);

    // 已作答点「下一步」：进入问题 2
    await page.locator('.user-question-drawer-submit').click();
    await expect(page.locator('.user-question-item[data-question-index="1"]')).toBeVisible();
    await expect(page.locator('.user-question-progress')).toContainText('问题 2 / 2');

    // 问题 2 未作答点「提交选择」：再次被拦截
    const before2 = state.posts.length;
    await page.locator('.user-question-drawer-submit').click();
    await expect(page.locator('.user-question-error.is-visible')).toBeVisible();
    expect(state.posts.length).toBe(before2);

    // 作答后提交：抽屉关闭
    await page.locator('.user-question-option', { hasText: '小' }).locator('input').check();
    await page.locator('.user-question-drawer-submit').click();
    await expect(drawer).toBeHidden();
});

test('收起与 × 只隐藏抽屉，不取消问询（AQD-03）', async ({ page }) => {
    const state = { questionReady: true, finished: false, posts: [] };
    await openChatWithQuestions(page, state);

    const drawer = page.locator('#userQuestionDrawer');
    await expect(drawer).toBeVisible({ timeout: 8000 });

    await page.locator('.user-question-drawer-collapse').click();
    await expect(drawer).toHaveClass(/is-collapsed/);
    await expect(page.locator('.user-question-drawer-collapsed')).toBeVisible();
    await expect(page.locator('.user-question-drawer-expanded')).toBeHidden();
    // 收起绝不调用取消接口
    expect(state.posts.length).toBe(0);

    // 重新展开再点 ×，同样不取消
    await page.locator('.user-question-drawer-open').click();
    await expect(drawer).not.toHaveClass(/is-collapsed/);
    await page.locator('.user-question-drawer-close').click();
    await expect(drawer).toHaveClass(/is-collapsed/);
    expect(state.posts.length).toBe(0);

    // Esc 也只收起，不取消
    await page.locator('.user-question-drawer-open').click();
    await expect(drawer).not.toHaveClass(/is-collapsed/);
    await page.keyboard.press('Escape');
    await expect(drawer).toHaveClass(/is-collapsed/);
    expect(state.posts.length).toBe(0);
});

test('灯泡「查看问询」可重新展开（AQD-04）', async ({ page }) => {
    const state = { questionReady: true, finished: false, posts: [] };
    await openChatWithQuestions(page, state);

    const drawer = page.locator('#userQuestionDrawer');
    await expect(drawer).toBeVisible({ timeout: 8000 });
    await page.locator('.user-question-drawer-collapse').click();
    await expect(drawer).toHaveClass(/is-collapsed/);

    await page.locator('.user-question-drawer-open').click();
    await expect(drawer).not.toHaveClass(/is-collapsed/);
    await expect(page.locator('.user-question-drawer-expanded')).toBeVisible();
    await expect(page.locator('.user-question-item[data-question-index="0"]')).toBeVisible();
});

test('输入框有草稿时不自动展开，只显示灯泡（AQD-04）', async ({ page }) => {
    const state = { questionReady: false, finished: false, posts: [] };
    await openChatWithQuestions(page, state);

    // 先输入草稿，再让问询到达
    await page.locator('#chatInput').fill('我已经在输入的内容');
    state.questionReady = true;

    const drawer = page.locator('#userQuestionDrawer');
    await expect(drawer).toBeVisible({ timeout: 8000 });
    await expect(drawer).toHaveClass(/is-collapsed/);
    await expect(page.locator('.user-question-drawer-collapsed')).toBeVisible();
    await expect(page.locator('.user-question-drawer-expanded')).toBeHidden();
});

test('只有「取消并停止」才发送取消（AQD-03/09）', async ({ page }) => {
    const state = { questionReady: true, finished: false, posts: [] };
    await openChatWithQuestions(page, state);

    const drawer = page.locator('#userQuestionDrawer');
    await expect(drawer).toBeVisible({ timeout: 8000 });

    await page.locator('.user-question-drawer-cancel').click();
    await expect(drawer).toBeHidden();
    expect(state.posts.length).toBe(1);
    expect(state.posts[0].answers).toBeNull();
});

test('多选题渲染为复选框、可勾选多项并全部回传', async ({ page }) => {
    const state = { questionReady: true, finished: false, posts: [] };
    await openChatWithQuestions(page, state, { question: MULTI_QUESTION, isLast: () => true });

    const drawer = page.locator('#userQuestionDrawer');
    await expect(drawer).toBeVisible({ timeout: 8000 });

    // 多选题渲染成复选框，且没有单选按钮；题干标注「多选」
    await expect(page.locator('.user-question-options input[type="checkbox"]')).toHaveCount(3);
    await expect(page.locator('.user-question-options input[type="radio"]')).toHaveCount(0);
    await expect(page.locator('.user-question-item[data-question-index="0"] .user-question-mode')).toHaveText('多选');

    // 同时勾选两项后提交
    await page.locator('.user-question-option', { hasText: '日志' }).locator('input').check();
    await page.locator('.user-question-option', { hasText: '链路' }).locator('input').check();
    await page.locator('.user-question-drawer-submit').click();
    await expect(drawer).toBeHidden();

    // 两个勾选项都随逐题提交回传，顺序与勾选一致
    expect(state.posts.length).toBe(1);
    expect(state.posts[0].questionIndex).toBe(0);
    expect(state.posts[0].answer.selected).toEqual(['日志', '链路']);
});

test('超时后倒计时标记「已过期」，× 可直接关闭且不发送取消请求', async ({ page }) => {
    const state = { questionReady: true, finished: false, posts: [] };
    const shortLived = Object.assign({}, QUESTION, { expiresAt: Date.now() + 4000 });
    await openChatWithQuestions(page, state, { question: shortLived });

    const drawer = page.locator('#userQuestionDrawer');
    await expect(drawer).toBeVisible({ timeout: 8000 });

    // 倒计时先正常运行
    await expect(page.locator('[data-role="user-question-countdown"]')).toContainText('剩余');
    // 到期后如实标记「已过期」（服务端列表仍保留它时，面板不被轮询误关）
    await expect(page.locator('[data-role="user-question-countdown"]')).toHaveText('已过期', { timeout: 10000 });
    await expect(page.locator('[data-role="user-question-countdown"]')).toHaveClass(/is-expired/);
    await expect(page.locator('#userQuestionDrawer [data-role="user-question-error"]')).toContainText('已超时');

    // × = 直接关闭（过期后没有"取消"可保留），且绝不发取消请求
    await page.locator('.user-question-drawer-close').click();
    await expect(drawer).toBeHidden();
    expect(state.posts.length).toBe(0);

    // 迟到的轮询不会把已关闭的问询重新弹出
    await page.waitForTimeout(3500);
    await expect(drawer).toBeHidden();
});

test('服务端不再等待时面板自动关闭，后续新问询仍能弹出', async ({ page }) => {
    const state = { questionReady: true, finished: false, posts: [] };
    await openChatWithQuestions(page, state);

    const drawer = page.locator('#userQuestionDrawer');
    await expect(drawer).toBeVisible({ timeout: 8000 });
    await expect(page.locator('.user-question-item[data-question-index="0"]')).toBeVisible();

    // 服务端移除该问询（超时收尾 / 已在别处处理）→ 轮询对账后自动关闭并说明
    state.serverHasQuestion = false;
    await expect(drawer).toBeHidden({ timeout: 8000 });
    await expect(page.locator('#toastContainer .toast-warning')).toContainText('自动关闭');

    // 新问询随后到达：不会被上一张死卡片挡住（此前活动 id 不清理时这里永远不弹）
    state.question = SECOND_QUESTION;
    state.serverHasQuestion = true;
    await expect(drawer).toBeVisible({ timeout: 8000 });
    await expect(page.locator('.user-question-chip')).toHaveText('续跑');
    await expect(page.locator('.user-question-item')).toContainText('要继续吗');
});

test('提交遇 404（服务端已移除）时自动关闭，而不是困在重试', async ({ page }) => {
    const state = { questionReady: true, finished: false, posts: [] };
    await openChatWithQuestions(page, state);

    const drawer = page.locator('#userQuestionDrawer');
    await expect(drawer).toBeVisible({ timeout: 8000 });

    // 用户作答时服务端已不再等待（GET 仍返回旧列表，模拟客户端不知道的服务端移除）
    state.postStatus404 = true;
    await page.locator('.user-question-option', { hasText: '方案A' }).locator('input').check();
    await page.locator('.user-question-drawer-submit').click();

    await expect(drawer).toBeHidden({ timeout: 8000 });
    await expect(page.locator('#toastContainer .toast-warning')).toContainText('自动关闭');
    expect(state.posts.length).toBe(1);
    expect(state.posts[0].questionIndex).toBe(0);
});
