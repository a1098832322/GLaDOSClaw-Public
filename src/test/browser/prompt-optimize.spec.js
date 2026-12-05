const { test, expect } = require('@playwright/test');
const { installApiFixtures } = require('./support/console-api-fixtures');

/**
 * AI 优化描述（PPO）的浏览器端契约：确认 / 取消 / 迟到响应 / 失败兜底 / 历史回放。
 *
 * 后端 {@code PromptOptimizeService}/{@code PromptOptimizeHandler} 的行为由 Java 单测覆盖；
 * 这里只验前端的绑定与状态机——尤其是 PPO-05/06 的「会话 + 草稿 + epoch」三重绑定：
 * 迟到响应不得把别的会话的优化结果盖到当前输入框上。
 */

const ORIGINAL = '帮我写个登录接口';
const OPTIMIZED = '请实现一个用户登录接口，要求：\n1. 校验账号密码\n2. 返回 JWT 令牌';

/** 成功但无内容的 SSE 流：足以让 sendMessage 走完发送路径。 */
function emptySse() {
    return 'data: {"type":"CONTENT","content":"ok"}\n\n'
        + 'data: {"type":"DONE"}\n\ndata: [DONE]\n\n';
}

/**
 * 首次引导是独立的首访浮层，与 PPO 无关；先标记已看过，避免其浮层遮住输入区。
 */
async function quietFirstRunGuide(page) {
    await page.addInitScript(() => {
        localStorage.setItem('glados_embedded_guide_v1', JSON.stringify({
            owner: {
                version: '2026-09-13.v1', enabled: true, hasChoice: true, started: true,
                dismissed: true, currentTask: 'provider',
                completed: ['provider', 'model', 'activate', 'chat', 'security-audit']
            }
        }));
        localStorage.setItem('glados_page_guide_v1', JSON.stringify({ owner: { seen: { chat: true } } }));
    });
}

/** 打开聊天页并等待「优化入口」完成能力探测。 */
async function bootChat(page, overrides = {}) {
    await page.addInitScript(() => {
        localStorage.setItem('glados_appearance', JSON.stringify({
            version: 2, colorScheme: 'light', minimalAppearance: false
        }));
        localStorage.removeItem('glados_theme');
    });
    await quietFirstRunGuide(page);
    await installApiFixtures(page, Object.assign({
        '/api/prompt/optimize/status': { available: true, model: 'opt-model' },
        '/api/prompt/optimize': { optimizedText: OPTIMIZED }
    }, overrides));
    // 历史请求按会话 key 精确匹配，覆盖历史内容时另注册路由。
    await page.route('**/api/sessions/**', route => route.fulfill({
        status: 200, contentType: 'application/json', body: JSON.stringify([])
    }));
    await page.goto('/');
    await expect(page.locator('#chatInput')).toBeVisible();
    await expect(page.locator('#chatOptimizeBtn')).toBeVisible();
}

/** 捕获发往 /api/chat/stream 的请求体。 */
async function captureChatStream(page) {
    const captured = [];
    await page.route('**/api/chat/stream', async route => {
        captured.push(JSON.parse(route.request().postData() || '{}'));
        await route.fulfill({
            status: 200,
            headers: { 'Content-Type': 'text/event-stream' },
            body: emptySse()
        });
    });
    return captured;
}

/** 填入原文并点开对比模态。 */
async function openCompare(page, text = ORIGINAL) {
    await page.locator('#chatInput').fill(text);
    await page.locator('#chatOptimizeBtn').click();
    await expect(page.locator('#modal')).toHaveClass(/active/);
    await expect(page.locator('#modalBody .prompt-compare')).toBeVisible();
}

test.describe('AI 优化描述：确认 / 取消 / 迟到 / 失败 / 回放', () => {
    test('确认后输入框换成优化文案，发送时携带原文与优化标记', async ({ page }) => {
        await bootChat(page);
        const captured = await captureChatStream(page);

        await openCompare(page);
        await expect(page.locator('#modalBody .prompt-compare')).toContainText(ORIGINAL);
        await expect(page.locator('#modalBody .prompt-compare')).toContainText('返回 JWT 令牌');
        await expect(page.locator('#modalConfirm')).toHaveText('使用优化后文案');

        await page.locator('#modalConfirm').click();
        await expect(page.locator('#modal')).not.toHaveClass(/active/);
        await expect(page.locator('#chatInput')).toHaveValue(OPTIMIZED);

        await page.locator('#sendBtn').click();

        await expect.poll(() => captured.length).toBe(1);
        expect(captured[0].message).toBe(OPTIMIZED);
        expect(captured[0].promptOptimized).toBe(true);
        expect(captured[0].promptOriginal).toBe(ORIGINAL);
    });

    test('取消保留原文，且发送时不带优化标记', async ({ page }) => {
        await bootChat(page);
        const captured = await captureChatStream(page);

        await openCompare(page);
        await expect(page.locator('#modalCancel')).toHaveText('保留原文');
        await page.locator('#modalCancel').click();

        await expect(page.locator('#modal')).not.toHaveClass(/active/);
        await expect(page.locator('#chatInput')).toHaveValue(ORIGINAL);
        // 取消后不得阻塞发送：原文可正常提交。
        await expect(page.locator('#sendBtn')).toBeEnabled();

        await page.locator('#sendBtn').click();
        await expect.poll(() => captured.length).toBe(1);
        expect(captured[0].message).toBe(ORIGINAL);
        expect(captured[0].promptOptimized).toBeUndefined();
        expect(captured[0].promptOriginal).toBeUndefined();
    });

    test('中途切会话：迟到响应被丢弃，不弹对比模态且新会话可发送', async ({ page }) => {
        // 卡住优化响应，模拟「用户等不及，先切走了会话」。
        const state = { done: false };
        let release;
        const gate = new Promise(resolve => { release = resolve; });

        await bootChat(page, {
            '/api/prompt/optimize': async route => {
                await gate;
                await route.fulfill({
                    status: 200, contentType: 'application/json',
                    body: JSON.stringify({ optimizedText: '上个会话的迟到文案' })
                });
                state.done = true;
            }
        });

        await page.locator('#chatInput').fill(ORIGINAL);
        await page.locator('#chatOptimizeBtn').click();
        // 在途期间属于当前会话：发送被拦住，入口进入 loading。
        await expect(page.locator('#sendBtn')).toBeDisabled();
        await expect(page.locator('#chatOptimizeBtn')).toHaveClass(/loading/);

        // 切走会话：在途优化随之作废。
        await page.evaluate(() => window.app.switchChatSession('web:other'));
        // 在途优化已作废：入口退出 loading，发送不再被别的会话的优化卡住。
        await expect(page.locator('#chatOptimizeBtn')).not.toHaveClass(/loading/);
        await expect(page.locator('#sendBtn')).toBeEnabled();

        state.released = true;
        release();
        await expect.poll(() => state.done).toBe(true);
        // 响应已回到浏览器，等状态机消费完（陈旧分支不改动任何界面）。
        await page.waitForTimeout(200);

        // 迟到响应既不能弹模态，也不能覆盖输入框。
        await expect(page.locator('#modal')).not.toHaveClass(/active/);
        await expect(page.locator('#modalBody .prompt-compare')).toHaveCount(0);
        await expect(page.locator('#chatInput')).toHaveValue(ORIGINAL);

        // 新会话不被上个会话的优化卡住：可以正常发送。
        await page.locator('#chatInput').fill('新会话的消息');
        await expect(page.locator('#sendBtn')).toBeEnabled();
    });

    test('优化失败：提示失败并保留原文，可直接发送', async ({ page }) => {
        await bootChat(page, {
            '/api/prompt/optimize': route => route.fulfill({
                status: 500, contentType: 'application/json',
                body: JSON.stringify({ error: '模型暂时不可用' })
            })
        });
        const captured = await captureChatStream(page);

        await page.locator('#chatInput').fill(ORIGINAL);
        await page.locator('#chatOptimizeBtn').click();

        const toast = page.locator('#toastContainer .toast-error');
        await expect(toast).toContainText('AI 优化失败');
        await expect(toast).toContainText('模型暂时不可用');
        await expect(toast).toContainText('已保留原文');
        await expect(page.locator('#modal')).not.toHaveClass(/active/);
        await expect(page.locator('#chatInput')).toHaveValue(ORIGINAL);
        await expect(page.locator('#sendBtn')).toBeEnabled();

        await page.locator('#sendBtn').click();
        await expect.poll(() => captured.length).toBe(1);
        expect(captured[0].message).toBe(ORIGINAL);
        expect(captured[0].promptOptimized).toBeUndefined();
    });

    test('刷新后历史里的已优化消息带「已优化」徽标与原话 title', async ({ page }) => {
        await bootChat(page);
        // 覆盖会话历史：一条确认过优化的用户消息 + 一条普通消息。
        await page.unroute('**/api/sessions/**');
        await page.route('**/api/sessions/**', route => {
            if (route.request().method() !== 'GET') return route.continue();
            return route.fulfill({
                status: 200, contentType: 'application/json',
                body: JSON.stringify([
                    {
                        role: 'user', content: OPTIMIZED,
                        promptOptimized: true, promptOriginal: ORIGINAL
                    },
                    { role: 'assistant', content: '好的，已完成。' }
                ])
            });
        });
        await page.reload();

        const badges = page.locator('#chatMessages .message-image-prompt-tag');
        await expect(badges).toHaveCount(1);
        await expect(badges).toHaveText('已优化');
        await expect(badges).toHaveAttribute('title', '原始输入：' + ORIGINAL);
        // 徽标长在用户消息气泡里，不是别的角色。
        await expect(page.locator('#chatMessages .message.user .message-image-prompt-tag')).toHaveCount(1);
    });

    test('未优化过的历史消息不带徽标', async ({ page }) => {
        await bootChat(page);
        await page.unroute('**/api/sessions/**');
        await page.route('**/api/sessions/**', route => {
            if (route.request().method() !== 'GET') return route.continue();
            return route.fulfill({
                status: 200, contentType: 'application/json',
                body: JSON.stringify([
                    { role: 'user', content: '这是一条普通消息' },
                    { role: 'assistant', content: '收到。' }
                ])
            });
        });
        await page.reload();

        await expect(page.locator('#chatMessages .message.user')).toContainText('这是一条普通消息');
        await expect(page.locator('#chatMessages .message-image-prompt-tag')).toHaveCount(0);
    });
});
