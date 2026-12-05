const { test, expect } = require('@playwright/test');
const { installApiFixtures } = require('./support/console-api-fixtures');
const { parseCssColor, contrastRatio, composite } = require('./support/png');

/** 计算前景/背景对比度；前景半透明时先与背景合成。 */
function colorContrast(foreground, background) {
    const fg = parseCssColor(foreground);
    const bg = parseCssColor(background);
    if (!fg || !bg || bg.a === 0) return 0;
    return contrastRatio(fg.a >= 0.999 ? fg : composite(fg, bg), bg);
}

const REASONING_MODEL = {
    name: 'reasoning-model', provider: 'openai', model: 'reasoning-model', authorized: true,
    supportsThinking: true, thinkingProtocol: 'reasoning_effort',
    thinkingLevels: ['low', 'medium', 'high'], thinkingDefaultLevel: 'medium',
    thinkingCanDisable: true, thinkingDisableValue: 'none'
};

const CONFIG = {
    provider: 'openai', model: 'reasoning-model', thinkingEnabled: false, thinkingLevel: 'medium'
};

/** 成功但无内容的 SSE 流：足以让 sendMessage 走完发送路径。 */
function emptySse() {
    return 'data: {"type":"CONTENT","content":"ok"}\n\ndata: [DONE]\n\n';
}

async function bootChat(page, overrides = {}) {
    await page.addInitScript(() => {
        localStorage.setItem('glados_appearance', JSON.stringify({
            version: 2, colorScheme: 'light', minimalAppearance: false
        }));
        localStorage.removeItem('glados_theme');
    });
    await installApiFixtures(page, Object.assign({
        '/api/models': [REASONING_MODEL],
        '/api/config/model': CONFIG
    }, overrides));
    await page.goto('/');
    await expect(page.locator('#chatInput')).toBeVisible();
    await expect(page.locator('#chatReasoningTriggerText')).not.toHaveText('思考：读取中');
    // 等亮色页面入场动画（640ms，含 0.995→1 微缩放）播完，几何断言才取终态。
    // 页面 CSP 禁止 unsafe-eval，waitForFunction 不可用，用 evaluate + rAF 轮询。
    await page.evaluate(() => new Promise(resolve => {
        const startedAt = performance.now();
        const check = () => {
            const active = document.querySelector('.page.active');
            const settled = !active || getComputedStyle(active).transform === 'none';
            if (settled || performance.now() - startedAt > 3000) resolve();
            else requestAnimationFrame(check);
        };
        check();
    }));
}

/**
 * 让会话历史返回给定消息。
 *
 * 单独注册路由而不是走 fixtures 的精确路径匹配：历史请求里的会话 key 会被
 * encodeURIComponent 编码（web%3Adefault），按 pathname 精确查表匹配不到。
 */
async function stubHistory(page, messages) {
    await page.route('**/api/sessions/**', route => {
        if (route.request().method() !== 'GET') return route.continue();
        return route.fulfill({
            status: 200,
            contentType: 'application/json',
            body: JSON.stringify(messages)
        });
    });
}

/** 捕获发送到 /api/chat/stream 的请求体。 */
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

async function send(page, text) {
    await page.locator('#chatInput').fill(text);
    await page.locator('#sendBtn').click();
    await expect.poll(() => page.locator('#sendBtn').getAttribute('aria-label')).toBe('发送消息');
}

test.describe('主对话思考控件：请求字段与状态契约', () => {
    test('选择档位后发送，请求体带上用户选择；关闭后发送显式关闭', async ({ page }) => {
        await bootChat(page);
        const captured = await captureChatStream(page);

        await page.locator('#chatReasoningTrigger').click();
        await page.locator('#chatReasoningOptions input[value="high"]').check();
        await send(page, '第一问');

        expect(captured.length).toBe(1);
        expect(captured[0].thinkingEnabled).toBe(true);
        expect(captured[0].thinkingLevel).toBe('high');

        await page.locator('#chatReasoningTrigger').click();
        await page.locator('#chatReasoningOptions input[value="off"]').check();
        await send(page, '第二问');

        expect(captured.length).toBe(2);
        expect(captured[1].thinkingEnabled).toBe(false);
        expect(captured[1].thinkingLevel).toBe('');
    });

    test('发送中改控件只影响下一条，不修改在途请求', async ({ page }) => {
        await bootChat(page);
        const captured = [];
        let release;
        const gate = new Promise(resolve => { release = resolve; });
        await page.route('**/api/chat/stream', async route => {
            captured.push(JSON.parse(route.request().postData() || '{}'));
            await gate;
            await route.fulfill({
                status: 200,
                headers: { 'Content-Type': 'text/event-stream' },
                body: emptySse()
            });
        });

        await page.locator('#chatReasoningTrigger').click();
        await page.locator('#chatReasoningOptions input[value="low"]').check();
        await page.locator('#chatInput').fill('在途问题');
        await page.locator('#sendBtn').click();

        // 生成中把档位改到 high：本轮请求必须仍是 low。
        await page.locator('#chatReasoningTrigger').click();
        await page.locator('#chatReasoningOptions input[value="high"]').check();
        release();

        await expect.poll(() => captured.length).toBe(1);
        expect(captured[0].thinkingLevel).toBe('low');
    });

    test('能力读取失败时不发送思考字段，也不伪造关闭成功', async ({ page }) => {
        await bootChat(page, {
            '/api/models': route => route.fulfill({
                status: 500, contentType: 'application/json', body: '{}'
            })
        });
        const captured = await captureChatStream(page);

        await expect(page.locator('#chatReasoningTriggerText')).toHaveText('思考：状态未知');
        await send(page, '能力未知时发送');

        expect(captured.length).toBe(1);
        expect(captured[0]).not.toHaveProperty('thinkingEnabled');
        expect(captured[0]).not.toHaveProperty('thinkingLevel');
    });

    test('二值协议不展示虚假多档', async ({ page }) => {
        await bootChat(page, {
            '/api/models': [{
                name: 'binary-model', provider: 'openai', model: 'binary-model', authorized: true,
                supportsThinking: true, thinkingProtocol: 'enable_thinking',
                thinkingLevels: ['default'], thinkingDefaultLevel: 'default'
            }],
            '/api/config/model': {
                provider: 'openai', model: 'binary-model', thinkingEnabled: false, thinkingLevel: 'default'
            }
        });

        await page.locator('#chatReasoningTrigger').click();
        const options = page.locator('#chatReasoningOptions input[name="chatReasoningMode"]');
        await expect(options).toHaveCount(2); // 不请求 + 协议默认，不生成 low/medium/high
        await expect(page.locator('#chatReasoningOptions')).toContainText('不请求思考');
        await expect(page.locator('#chatReasoningOptions')).toContainText('default');
    });

    test('降级回报在回答旁说明本轮未使用所选档位', async ({ page }) => {
        await bootChat(page);
        await page.route('**/api/chat/stream', async route => {
            await route.fulfill({
                status: 200,
                headers: { 'Content-Type': 'text/event-stream' },
                body: 'data: {"type":"CONTENT","content":"ok"}\n\n'
                    + 'data: {"type":"REASONING_INFO","reasoningEnabled":true,"requestedLevel":"high",'
                    + '"effectiveLevel":"medium","protocol":"reasoning_effort","status":"degraded"}\n\n'
                    + 'data: [DONE]\n\n'
            });
        });

        await page.locator('#chatReasoningTrigger').click();
        await page.locator('#chatReasoningOptions input[value="high"]').check();
        await send(page, '触发降级');

        await expect(page.locator('.message-reasoning-info').last())
            .toHaveText('本轮未使用所选档位：high → medium');
    });

    test('刷新后历史消息仍能解释降级，且档位不退化', async ({ page }) => {
        // 后端把本轮思考结果随消息持久化，历史接口必须原样回传 requested/effective；
        // 只回一句可读文本会让前端退化成"本轮未使用所选档位：默认"。
        await bootChat(page);
        await stubHistory(page, [
            { role: 'user', content: '之前的问题', createdAt: 1757000000000 },
            {
                role: 'assistant', content: '之前的回答', createdAt: 1757000000001,
                reasoningStatus: 'degraded',
                reasoningDetail: '本轮未使用所选档位：high → medium',
                reasoning: {
                    requestedLevel: 'high', effectiveLevel: 'medium',
                    protocol: 'reasoning_effort', status: 'degraded'
                }
            }
        ]);
        await page.evaluate(() => window.app.loadChatHistory());

        await expect(page.locator('.message-reasoning-info').last())
            .toHaveText('本轮未使用所选档位：high → medium');
    });

    test('暗色极简模式下审批入口与弹层保持可读，并与思考弹层互斥', async ({ page }) => {
        await bootChat(page, {
            '/api/config/agent': {
                workspace: '/tmp/workspace',
                security: { approvalMode: 'AUTO', fileAccess: 'WORKSPACE_ONLY' }
            }
        });

        await page.evaluate(() => {
            window.app.applyAppearance({ version: 2, colorScheme: 'dark', minimalAppearance: true });
        });

        const securityTrigger = page.locator('#chatSecurityTrigger');
        const reasoningTrigger = page.locator('#chatReasoningTrigger');
        const securityPopover = page.locator('#chatSecurityPopover');
        const reasoningPopover = page.locator('#chatReasoningPopover');

        await securityTrigger.click();
        await expect(securityPopover).toBeVisible();
        const securityColors = await securityTrigger.evaluate((el) => {
            const style = getComputedStyle(el);
            const popover = document.getElementById('chatSecurityPopover');
            const popoverStyle = getComputedStyle(popover);
            // 触发器自身背景透明，需向上取第一个非透明祖先作为实际底色。
            let effectiveBackground = style.backgroundColor;
            for (let node = el.parentElement; node; node = node.parentElement) {
                const bg = getComputedStyle(node).backgroundColor;
                if (bg && bg !== 'rgba(0, 0, 0, 0)' && bg !== 'transparent') {
                    effectiveBackground = bg;
                    break;
                }
            }
            return {
                triggerBackground: effectiveBackground,
                triggerColor: style.color,
                popoverBackground: popoverStyle.backgroundColor,
                popoverColor: popoverStyle.color
            };
        });
        // 暗色极简必须使用深色表面与亮色文字：旧实现的白底浅字会让下面两个
        // 对比度断言失败（前景≈背景，比值接近 1）。
        const triggerContrast = colorContrast(securityColors.triggerColor, securityColors.triggerBackground);
        expect(triggerContrast, `审批触发器对比度不足：${JSON.stringify(securityColors)}`).toBeGreaterThanOrEqual(4.5);
        const popoverContrast = colorContrast(securityColors.popoverColor, securityColors.popoverBackground);
        expect(popoverContrast, `审批弹层对比度不足：${JSON.stringify(securityColors)}`).toBeGreaterThanOrEqual(4.5);

        await reasoningTrigger.click();
        await expect(reasoningPopover).toBeVisible();
        await expect(securityPopover).toBeHidden();
        await expect(reasoningTrigger).toHaveAttribute('aria-expanded', 'true');
        await expect(securityTrigger).toHaveAttribute('aria-expanded', 'false');

        await securityTrigger.click();
        await expect(securityPopover).toBeVisible();
        await expect(reasoningPopover).toBeHidden();
        await expect(securityTrigger).toHaveAttribute('aria-expanded', 'true');
        await expect(reasoningTrigger).toHaveAttribute('aria-expanded', 'false');
    });

    test('模型入口支持按提供商选择并只影响本轮请求，不修改环境配置', async ({ page }) => {
        await bootChat(page, {
            '/api/models': [
                REASONING_MODEL,
                { name: 'plain-model', provider: 'deepseek', model: 'plain-model', authorized: true,
                  supportsThinking: false, supportsVision: false, maxContextSize: 64000 },
                { name: 'locked-model', provider: 'anthropic', model: 'locked-model', authorized: false,
                  supportsThinking: false, supportsVision: false, maxContextSize: 128000 }
            ]
        });
        const captured = await captureChatStream(page);

        // 默认跟随环境模型，未选择时不发送 modelSelection。
        await expect(page.locator('#chatModelTriggerText')).toHaveText('模型：reasoning-model');
        await send(page, '默认模型');
        expect(captured[0]).not.toHaveProperty('modelSelection');

        // 选择其他提供商的模型后，请求体带上 modelSelection。
        await page.locator('#chatModelTrigger').click();
        await expect(page.locator('#chatModelPopover')).toBeVisible();
        await expect(page.locator('.model-group-title')).toHaveCount(3);
        // 未授权模型保留可见但不可选。
        await expect(page.locator('.model-option.is-unavailable input')).toBeDisabled();
        await page.locator('#chatModelOptions input[value="plain-model"]').check();
        await expect(page.locator('#chatModelTriggerText')).toHaveText('模型：plain-model');
        await send(page, '换模型');
        expect(captured[1].modelSelection).toEqual({ model: 'plain-model' });

        // 切回跟随默认后，请求体不再携带覆盖。
        await page.locator('#chatModelTrigger').click();
        await page.locator('#chatModelOptions input[name="chatModelChoice"][value=""]').check();
        await send(page, '恢复默认');
        expect(captured[2]).not.toHaveProperty('modelSelection');
    });

    test('思考档位跟随本轮模型而非环境激活模型', async ({ page }) => {
        await bootChat(page, {
            '/api/models': [
                REASONING_MODEL,
                { name: 'plain-model', provider: 'deepseek', model: 'plain-model', authorized: true,
                  supportsThinking: false, supportsVision: false, maxContextSize: 64000 }
            ]
        });

        // 环境激活模型支持思考：档位可用。
        await page.locator('#chatReasoningTrigger').click();
        await expect(page.locator('#chatReasoningOptions input[value="medium"]')).toBeVisible();
        await page.keyboard.press('Escape');

        // 本轮切到不支持思考的模型：档位必须立即按新模型判定，而不是锚定环境模型。
        await page.locator('#chatModelTrigger').click();
        await page.locator('#chatModelOptions input[value="plain-model"]').check();
        await expect(page.locator('#chatReasoningTriggerText')).toHaveText('思考：不支持');
        // 不支持时触发器 aria-disabled 阻断常规点击（文档要求不得 force 绕过）：
        // 弹层内容仍在 DOM 中，用键盘展开验证其确实按本轮模型生成。
        await expect(page.locator('#chatReasoningModelName')).toContainText('plain-model');
        await expect(page.locator('#chatReasoningNote')).toContainText('未声明思考协议');
        await page.locator('#chatReasoningTrigger').focus();
        await page.keyboard.press('Enter');
        await expect(page.locator('#chatReasoningPopover')).toBeVisible();
        await page.keyboard.press('Escape');

        // 切回环境默认：档位恢复可用。
        await page.locator('#chatModelTrigger').click();
        await page.locator('#chatModelOptions input[name="chatModelChoice"][value=""]').check();
        await expect(page.locator('#chatReasoningTriggerText')).toContainText('思考：');
        await expect(page.locator('#chatReasoningTriggerText')).not.toHaveText('思考：不支持');
    });

    test('模型搜索只过滤本地列表，且三个入口弹层互斥', async ({ page }) => {
        await bootChat(page, {
            '/api/models': [
                REASONING_MODEL,
                { name: 'plain-model', provider: 'deepseek', model: 'plain-model', authorized: true }
            ]
        });
        const searchRequests = [];
        await page.route('**/api/models*', async (route) => {
            searchRequests.push(route.request().url());
            await route.continue();
        });

        await page.locator('#chatModelTrigger').click();
        await page.locator('#chatModelSearch').fill('deepseek');
        await expect(page.locator('#chatModelOptions input[value="plain-model"]')).toHaveCount(1);
        await expect(page.locator('#chatModelOptions input[value="reasoning-model"]')).toHaveCount(0);
        expect(searchRequests.length, '搜索不应产生额外模型请求').toBeLessThanOrEqual(1);

        // 打开思考弹层时，模型弹层应自动收起；反向亦然。
        await page.locator('#chatReasoningTrigger').click();
        await expect(page.locator('#chatReasoningPopover')).toBeVisible();
        await expect(page.locator('#chatModelPopover')).toBeHidden();

        await page.locator('#chatModelTrigger').click();
        await expect(page.locator('#chatModelPopover')).toBeVisible();
        await expect(page.locator('#chatReasoningPopover')).toBeHidden();
    });

    test('暗色极简下模型入口与弹层可读', async ({ page }) => {
        await bootChat(page, {
            '/api/models': [REASONING_MODEL,
                { name: 'plain-model', provider: 'deepseek', model: 'plain-model', authorized: true }]
        });
        await page.evaluate(() => {
            window.app.applyAppearance({ version: 2, colorScheme: 'dark', minimalAppearance: true });
        });

        await page.locator('#chatModelTrigger').click();
        await expect(page.locator('#chatModelPopover')).toBeVisible();
        const colors = await page.locator('#chatModelTrigger').evaluate((el) => {
            const popover = document.getElementById('chatModelPopover');
            let background = getComputedStyle(el).backgroundColor;
            for (let node = el.parentElement; node; node = node.parentElement) {
                const bg = getComputedStyle(node).backgroundColor;
                if (bg && bg !== 'rgba(0, 0, 0, 0)' && bg !== 'transparent') { background = bg; break; }
            }
            return {
                triggerColor: getComputedStyle(el).color,
                triggerBackground: background,
                popoverColor: getComputedStyle(popover).color,
                popoverBackground: getComputedStyle(popover).backgroundColor
            };
        });
        expect(colorContrast(colors.triggerColor, colors.triggerBackground),
            `模型触发器对比度不足：${JSON.stringify(colors)}`).toBeGreaterThanOrEqual(4.5);
        expect(colorContrast(colors.popoverColor, colors.popoverBackground),
            `模型弹层对比度不足：${JSON.stringify(colors)}`).toBeGreaterThanOrEqual(4.5);
    });

    test('审批入口直接显示工作空间范围，并按宽度三级降级', async ({ page }) => {
        await bootChat(page, {
            '/api/config/agent': {
                workspace: '/tmp/workspace',
                security: { approvalMode: 'AUTO', fileAccess: 'WORKSPACE_ONLY' }
            }
        });
        const trigger = page.locator('#chatSecurityTrigger');

        // 宽屏：完整范围；范围与环境默认一致时不加覆盖提示。
        await expect(page.locator('#chatSecurityTriggerText')).toHaveText('审批：自动 · 仅工作空间');
        await expect(trigger).not.toHaveClass(/is-overridden/);

        // 中等屏：短形。
        await page.setViewportSize({ width: 900, height: 800 });
        await expect(page.locator('#chatSecurityTriggerText')).toHaveText('审批：自动 · 仅内');

        // 窄屏：只留模式，完整语义保留在 title/aria-label。
        await page.setViewportSize({ width: 375, height: 720 });
        await expect(page.locator('#chatSecurityTriggerText')).toHaveText('审批：自动');
        await expect(trigger).toHaveAttribute('title', /审批：自动 · 仅工作空间/);
        await expect(trigger).toHaveAttribute('aria-label', /审批：自动 · 仅工作空间/);
    });

    test('本轮范围与环境默认不同时审批入口显示覆盖提示', async ({ page }) => {
        await bootChat(page, {
            '/api/config/agent': {
                workspace: '/tmp/workspace',
                security: { approvalMode: 'AUTO', fileAccess: 'WORKSPACE_ONLY' }
            }
        });
        const trigger = page.locator('#chatSecurityTrigger');
        await expect(page.locator('#chatSecurityTriggerText')).toHaveText('审批：自动 · 仅工作空间');

        await trigger.click();
        await page.locator('#chatSecurityOutsideAccess').check();
        await page.keyboard.press('Escape');
        await expect(page.locator('#chatSecurityTriggerText')).toHaveText('审批：自动 · 允许外部');
        await expect(trigger).toHaveClass(/is-overridden/);

        // 恢复环境默认后提示消失。
        await trigger.click();
        await page.locator('#chatSecurityReset').click();
        await expect(page.locator('#chatSecurityTriggerText')).toHaveText('审批：自动 · 仅工作空间');
        await expect(trigger).not.toHaveClass(/is-overridden/);
    });

    test('本轮安全选择跟随环境默认值并只写入当前请求', async ({ page }) => {
        await bootChat(page, {
            '/api/config/agent': {
                workspace: '/tmp/workspace',
                security: { approvalMode: 'AUTO', fileAccess: 'WORKSPACE_ONLY' }
            }
        });
        const captured = await captureChatStream(page);

        await expect(page.locator('#chatSecurityTriggerText')).toHaveText('审批：自动 · 仅工作空间');
        await page.locator('#chatSecurityTrigger').click();
        await expect(page.locator('#chatSecurityModeOptions input')).toHaveCount(3);
        await page.locator('#chatSecurityModeOptions input[value="MANUAL"]').check();
        await page.locator('#chatSecurityOutsideAccess').check();
        await send(page, '只影响本轮');

        expect(captured[0].securitySelection).toEqual({
            approvalMode: 'MANUAL', fileAccess: 'HOST_ACCESSIBLE'
        });

        await page.locator('#chatSecurityTrigger').click();
        await page.locator('#chatSecurityReset').click();
        await send(page, '恢复环境默认');
        expect(captured[1]).not.toHaveProperty('securitySelection');
    });

    test('主对话选择全自动先展示风险揭示，取消不改变本轮模式', async ({ page }) => {
        await bootChat(page, {
            '/api/config/agent': {
                workspace: '/tmp/workspace',
                security: { approvalMode: 'AUTO', fileAccess: 'WORKSPACE_ONLY' }
            }
        });

        await page.locator('#chatSecurityTrigger').click();
        await page.locator('#chatSecurityModeOptions input[value="FULL_AUTO"]').check();
        const riskModal = page.locator('#modal[data-modal-kind="full-auto-risk"]');
        await expect(riskModal).toBeVisible();
        await expect(riskModal).toContainText('AI 及子 Agent');
        await riskModal.locator('#modalCancel').click();
        await expect(page.locator('#chatSecurityTriggerText')).toHaveText('审批：自动 · 仅工作空间');
    });
});

test.describe('主对话输入区布局', () => {
    const SIZES = [
        { width: 1440, height: 900 },
        { width: 1024, height: 800 },
        { width: 768, height: 800 },
        { width: 375, height: 720 }
    ];

    for (const size of SIZES) {
        test(`${size.width}px 下不溢出、控件不遮挡、热区达标`, async ({ page }) => {
            await page.setViewportSize(size);
            await bootChat(page);

            const overflow = await page.evaluate(
                () => document.documentElement.scrollWidth - document.documentElement.clientWidth);
            expect(overflow, '页面不得横向溢出').toBeLessThanOrEqual(1);

            const sendBox = await page.locator('#sendBtn').boundingBox();
            const triggerBox = await page.locator('#chatReasoningTrigger').boundingBox();
            expect(sendBox.width, '发送按钮热区').toBeGreaterThanOrEqual(44);
            expect(sendBox.height, '发送按钮热区').toBeGreaterThanOrEqual(44);
            expect(triggerBox.height, '思考触发器热区').toBeGreaterThanOrEqual(44);

            // 发送按钮与思考触发器不得重叠。
            const overlapX = Math.min(sendBox.x + sendBox.width, triggerBox.x + triggerBox.width)
                - Math.max(sendBox.x, triggerBox.x);
            const overlapY = Math.min(sendBox.y + sendBox.height, triggerBox.y + triggerBox.height)
                - Math.max(sendBox.y, triggerBox.y);
            expect(overlapX <= 0 || overlapY <= 0, '发送按钮与思考触发器重叠').toBeTruthy();

            // 弹层展开后仍不撑宽页面，且不覆盖输入框。
            await page.locator('#chatReasoningTrigger').click();
            await expect(page.locator('#chatReasoningPopover')).toBeVisible();
            const openOverflow = await page.evaluate(
                () => document.documentElement.scrollWidth - document.documentElement.clientWidth);
            expect(openOverflow, '弹层不得撑宽页面').toBeLessThanOrEqual(1);

            const inputBox = await page.locator('#chatInput').boundingBox();
            const popoverBox = await page.locator('#chatReasoningPopover').boundingBox();
            const coversInput = popoverBox.y < inputBox.y + inputBox.height
                && popoverBox.y + popoverBox.height > inputBox.y;
            expect(coversInput, '弹层不得覆盖正文输入框').toBeFalsy();
        });
    }

    test('三主题下触发器与弹层使用主题令牌且可辨', async ({ page }) => {
        for (const appearance of [
            { version: 2, colorScheme: 'light', minimalAppearance: false },
            { version: 2, colorScheme: 'dark', minimalAppearance: false },
            { version: 2, colorScheme: 'light', minimalAppearance: true }
        ]) {
            await page.addInitScript(value => {
                localStorage.setItem('glados_appearance', JSON.stringify(value));
            }, appearance);
            await installApiFixtures(page, { '/api/models': [REASONING_MODEL], '/api/config/model': CONFIG });
            await page.goto('/');
            await expect(page.locator('#chatReasoningTrigger')).toBeVisible();

            await page.locator('#chatReasoningTrigger').click();
            const popover = page.locator('#chatReasoningPopover');
            await expect(popover).toBeVisible();
            // 弹层背景必须是不透明可读的表面，不能透出底层正文。
            const background = await popover.evaluate(el => getComputedStyle(el).backgroundColor);
            expect(background).not.toBe('rgba(0, 0, 0, 0)');
            await page.keyboard.press('Escape');
        }
    });
});

// N-08：配置无效（激活模型在定义中不存在）必须与"真实不支持"分态，
// 并给出修复入口；不得误报"不支持"或继续发送思考参数。
test('激活模型不在定义中时显示配置无效并给出修复入口', async ({ page }) => {
    await bootChat(page, {
        '/api/config/model': {
            provider: 'openai', model: 'ghost-model', thinkingEnabled: true, thinkingLevel: 'high'
        }
    });
    const captured = await captureChatStream(page);

    await expect(page.locator('#chatReasoningTriggerText')).toHaveText('思考：配置无效');
    await expect(page.locator('#chatReasoningTrigger')).toHaveAttribute('aria-disabled', 'true');
    // 触发器 aria-disabled=true 会阻断 Playwright 的常规点击（文档要求不得 force 绕过）。
    // 解释改为辅助技术可达：role=status + aria-describedby 已挂完整语义文本。
    const trigger = page.locator('#chatReasoningTrigger');
    await expect(trigger).toHaveAttribute('aria-describedby', 'chatReasoningStatus');
    await expect(page.locator('#chatReasoningStatus'))
        .toContainText('激活的模型在模型定义中不存在，本轮不发送思考参数');
    // 弹层内容在 DOM 中即已生成（真实键盘仍可展开），断言其文案与修复入口。
    await expect(page.locator('#chatReasoningNote')).toContainText('在模型定义中不存在');
    await expect(page.locator('#chatReasoningNote')).toContainText('ghost-model');
    await expect(page.locator('#chatReasoningNote button')).toHaveText('前往模型管理修正');
    await expect(page.locator('#chatReasoningModelName')).toContainText('ghost-model');
    // 键盘可达性：触发器不是原生 disabled，聚焦后按 Enter 仍能展开弹层。
    await trigger.focus();
    await page.keyboard.press('Enter');
    await expect(page.locator('#chatReasoningPopover')).toBeVisible();
    await expect(page.locator('#chatReasoningNote button')).toBeVisible();

    await send(page, '配置无效时发送');
    expect(captured.length).toBe(1);
    expect(captured[0]).not.toHaveProperty('thinkingEnabled');
    expect(captured[0]).not.toHaveProperty('thinkingLevel');
});

test('命中模型定义时弹层附带提供商辅助信息', async ({ page }) => {
    await bootChat(page);
    await page.locator('#chatReasoningTrigger').click();
    await expect(page.locator('#chatReasoningModelName')).toContainText('当前模型：reasoning-model');
    await expect(page.locator('#chatReasoningModelName')).toContainText('提供商：openai');
});
