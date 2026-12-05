const { test, expect } = require('@playwright/test');
const { installApiFixtures } = require('./support/console-api-fixtures');

async function bootChat(page, appearance = { version: 2, colorScheme: 'light', minimalAppearance: false }, overrides = {}) {
    await page.addInitScript(value => {
        localStorage.setItem('glados_appearance', JSON.stringify(value));
        localStorage.removeItem('glados_theme');
    }, appearance);
    await installApiFixtures(page, overrides);
    await page.goto('/');
    await expect(page.locator('#chatInput')).toBeVisible();
}

async function markTaskRunning(page) {
    await page.evaluate(() => {
        window.app.activeChatSessionId = window.app.chatSessionId;
        window.app.currentAbortController = new AbortController();
        window.app.updateSendButtonMode();
    });
}

test('聊天附件选择器接受音视频文件', async ({ page }) => {
    await bootChat(page);
    await page.locator('#imageUpload').setInputFiles('src/test/resources/media/sample.wav');
    await expect.poll(() => page.evaluate(() => window.app.pendingFiles.map(file => file.name)))
        .toContain('sample.wav');
    await expect(page.locator('#imageUpload')).toHaveAttribute('accept', /\.webm/);
});

test.describe('主对话发送与停止按钮', () => {
    test('模型支持思考时，思考触发器给出档位弹层而不是一排小控件', async ({ page }) => {
        await bootChat(page, undefined, {
            '/api/models': [{
                name: 'reasoning-model', provider: 'openai', model: 'reasoning-model', authorized: true,
                supportsThinking: true, thinkingProtocol: 'reasoning_effort',
                thinkingLevels: ['low', 'high'], thinkingDefaultLevel: 'high',
                thinkingCanDisable: true, thinkingDisableValue: 'none'
            }],
            '/api/config/model': {
                provider: 'openai', model: 'reasoning-model', thinkingEnabled: false, thinkingLevel: 'high'
            }
        });

        // 机器可读状态载体保持原语义：支持思考 → 开关可用、档位随开关启停。
        await expect(page.locator('#chatThinkingEnabled')).toBeEnabled();
        await expect(page.locator('#chatThinkingLevel')).toBeDisabled();
        await expect(page.locator('#chatThinkingLevel option')).toHaveText(['low', 'high']);

        // 可见交互是单个触发器 + 弹层。
        const trigger = page.locator('#chatReasoningTrigger');
        await expect(trigger).toBeVisible();
        await expect(trigger).toHaveAttribute('aria-expanded', 'false');
        await expect(page.locator('#chatReasoningTriggerText')).toHaveText('思考：不请求');

        await trigger.click();
        await expect(trigger).toHaveAttribute('aria-expanded', 'true');
        await expect(page.locator('#chatReasoningPopover')).toBeVisible();
        await expect(page.locator('#chatReasoningOptions input[name="chatReasoningMode"]'))
            .toHaveCount(3); // 不请求 + low + high
        // 档位以服务端声明为准，不固定所有模型都有 low/medium/high。
        await expect(page.locator('#chatReasoningOptions')).toContainText('轻量 low');
        await expect(page.locator('#chatReasoningOptions')).toContainText('深度 high');

        // 选择档位后立即更新本轮偏好并关闭弹层。
        await page.locator('#chatReasoningOptions input[value="high"]').check();
        await expect(page.locator('#chatReasoningPopover')).toBeHidden();
        await expect(page.locator('#chatThinkingEnabled')).toBeChecked();
        await expect(page.locator('#chatThinkingLevel')).toBeEnabled();
        await expect(page.locator('#chatReasoningTriggerText')).toHaveText('思考：深度 high');

        // 关闭本轮思考。
        await trigger.click();
        await page.locator('#chatReasoningOptions input[value="off"]').check();
        await expect(page.locator('#chatThinkingEnabled')).not.toBeChecked();
        await expect(page.locator('#chatThinkingLevel')).toBeDisabled();
        await expect(page.locator('#chatReasoningTriggerText')).toHaveText('思考：不请求');
    });

    test('弹层支持 Esc 关闭并把焦点还给触发器', async ({ page }) => {
        await bootChat(page, undefined, {
            '/api/models': [{
                name: 'reasoning-model', provider: 'openai', model: 'reasoning-model', authorized: true,
                supportsThinking: true, thinkingProtocol: 'reasoning_effort',
                thinkingLevels: ['low', 'high'], thinkingDefaultLevel: 'high'
            }],
            '/api/config/model': {
                provider: 'openai', model: 'reasoning-model', thinkingEnabled: false, thinkingLevel: 'high'
            }
        });

        await page.locator('#chatReasoningTrigger').click();
        await expect(page.locator('#chatReasoningPopover')).toBeVisible();
        await page.keyboard.press('Escape');
        await expect(page.locator('#chatReasoningPopover')).toBeHidden();
        await expect(page.locator('#chatReasoningTrigger')).toBeFocused();

        // 点击弹层外部同样关闭。
        await page.locator('#chatReasoningTrigger').click();
        await expect(page.locator('#chatReasoningPopover')).toBeVisible();
        await page.locator('#chatInput').click();
        await expect(page.locator('#chatReasoningPopover')).toBeHidden();
    });

    test('模型未声明思考能力时，输入区说明原因而不是显示空白控件', async ({ page }) => {
        await bootChat(page);

        await expect(page.locator('#chatThinkingEnabled')).toBeDisabled();
        await expect(page.locator('#chatThinkingLevel')).toBeDisabled();
        await expect(page.locator('#chatReasoningTriggerText')).toHaveText('思考：不支持');
        await expect(page.locator('#chatReasoningStatus')).toHaveText('当前模型未声明思考能力，本轮不发送思考参数');
    });

    test('能力读取失败时显示状态未知并可重试，绝不伪装成已关闭', async ({ page }) => {
        let modelsFail = true;
        await bootChat(page, undefined, {
            '/api/models': route => (modelsFail
                ? route.fulfill({ status: 500, contentType: 'application/json', body: '{}' })
                : route.fulfill({
                    status: 200,
                    contentType: 'application/json',
                    body: JSON.stringify([{
                        name: 'gpt-4o', provider: 'openai', model: 'gpt-4o', authorized: true,
                        supportsThinking: true, thinkingProtocol: 'reasoning_effort',
                        thinkingLevels: ['low', 'medium', 'high']
                    }])
                }))
        });

        await expect(page.locator('#chatReasoningTriggerText')).toHaveText('思考：状态未知');
        await expect(page.locator('#chatReasoningStatus')).toContainText('沿用服务端默认');
        await expect(page.locator('#chatReasoningTrigger')).toHaveClass(/is-unavailable/);

        await page.locator('#chatReasoningTrigger').click();
        await expect(page.locator('#chatReasoningPopover')).toContainText('发送时将沿用服务端默认思考设置');
        const retry = page.locator('#chatReasoningRetry');
        await expect(retry).toBeVisible();

        modelsFail = false;
        await retry.click();
        await expect(page.locator('#chatReasoningTriggerText')).toHaveText('思考：不请求');
        await expect(page.locator('#chatReasoningOptions input[name="chatReasoningMode"]'))
            .toHaveCount(4); // 不请求 + low + medium + high
    });

    test('固定思考模型不展示不可兑现的关闭选项', async ({ page }) => {
        await bootChat(page, undefined, {
            '/api/models': [{
                name: 'always-thinking', provider: 'openai', model: 'always-thinking', authorized: true,
                supportsThinking: true, thinkingProtocol: 'thinking_object',
                thinkingLevels: ['default'], thinkingCanDisable: false, thinkingDisableValue: ''
            }],
            '/api/config/model': {
                provider: 'openai', model: 'always-thinking', thinkingEnabled: false, thinkingLevel: 'default'
            }
        });

        await page.locator('#chatReasoningTrigger').click();
        const offOption = page.locator('#chatReasoningOptions input[value="off"]');
        await expect(offOption).toBeDisabled();
        await expect(page.locator('#chatReasoningOptions'))
            .toContainText('不请求思考参数，遵循模型默认');
    });

    test('空闲时只有一个发送按钮，运行中切换为停止按钮', async ({ page }) => {
        await bootChat(page);
        await expect(page.locator('#sendBtn')).toHaveCount(1);
        await expect(page.locator('#stopTaskBtn')).toHaveCount(0);
        await expect(page.locator('.chat-input-actions')).toHaveCount(0);
        await expect(page.locator('#sendBtn')).toBeDisabled();
        await expect(page.locator('#sendBtn')).toHaveAttribute('aria-label', '发送消息');
        await expect(page.locator('#sendBtn')).toHaveCSS('border-radius', '50%');

        await markTaskRunning(page);
        await expect(page.locator('#sendBtn')).toBeEnabled();
        await expect(page.locator('#sendBtn')).toHaveAttribute('aria-label', '停止当前任务');
        await expect(page.locator('#sendBtn')).toHaveClass(/stop-mode/);
        const buttonBox = await page.locator('#sendBtn').boundingBox();
        expect(buttonBox.width).toBeGreaterThanOrEqual(44);
        expect(buttonBox.height).toBeGreaterThanOrEqual(44);
    });

    test('生成中保留排队发送语义，停止请求只提交一次', async ({ page }) => {
        await bootChat(page);
        let abortRequests = 0;
        await page.route('**/api/chat/abort', route => {
            abortRequests += 1;
            return route.fulfill({ status: 200, contentType: 'application/json', body: '{}' });
        });
        await markTaskRunning(page);
        await page.locator('#chatInput').fill('下一条消息');
        await expect(page.locator('#sendBtn')).toHaveAttribute('aria-label', '加入待发送队列');
        await expect(page.locator('#sendBtn')).toBeEnabled();
        await page.locator('#sendBtn').click();
        await expect(page.locator('.queued-message')).toBeVisible();
        await expect(page.locator('#sendBtn')).toHaveAttribute('aria-label', '停止当前任务');
        await expect(page.locator('#sendBtn')).toBeEnabled();

        await Promise.all([
            page.waitForRequest('**/api/chat/abort'),
            page.locator('#sendBtn').click()
        ]);
        await expect.poll(() => abortRequests).toBe(1);
        expect(await page.evaluate(() => window.app.currentAbortController.signal.aborted)).toBeTruthy();
    });

    test('停止失败后恢复重试，不伪造已停止状态', async ({ page }) => {
        await bootChat(page);
        await page.route('**/api/chat/abort', route => route.fulfill({
            status: 503, contentType: 'application/json', body: JSON.stringify({ error: '暂时不可用' })
        }));
        await markTaskRunning(page);
        await page.locator('#sendBtn').click();
        await expect(page.locator('#sendBtn')).toBeEnabled();
        await expect(page.locator('#sendBtn')).toHaveAttribute('aria-label', '停止当前任务');
        expect(await page.evaluate(() => window.app.currentAbortController.signal.aborted)).toBeFalsy();
        await expect(page.locator('#toastContainer')).toContainText('停止请求失败');
    });

    test('恢复任务必须人工确认后才能重试', async ({ page }) => {
        let retryRequests = 0;
        let retryBody = null;
        await bootChat(page);
        await page.route('**/api/subagents**', async route => {
            const request = route.request();
            const pathname = new URL(request.url()).pathname;
            if (request.method() === 'GET' && pathname === '/api/subagents') {
                return route.fulfill({
                    status: 200,
                    contentType: 'application/json',
                    body: JSON.stringify([{ taskId: 'task-recovery', state: 'RECOVERY_REQUIRED', label: '只读恢复任务', phase: 'recovery_required', rootExecutionId: 'turn-root-fixture' }])
                });
            }
            if (request.method() === 'GET' && pathname.endsWith('/events')) {
                return route.fulfill({ status: 200, contentType: 'application/json', body: '[]' });
            }
            if (request.method() === 'GET' && pathname.endsWith('/task-recovery')) {
                return route.fulfill({
                    status: 200,
                    contentType: 'application/json',
                    body: JSON.stringify({ taskId: 'task-recovery', state: 'RECOVERY_REQUIRED', label: '只读恢复任务', phase: 'recovery_required', events: [] })
                });
            }
            if (request.method() === 'POST' && pathname.endsWith('/retry')) {
                return route.fulfill({ status: 202, contentType: 'application/json', body: JSON.stringify({ taskId: 'task-retry', state: 'QUEUED' }) });
            }
            return route.continue();
        });
        // 任务必须在当前轮次归属内（status bar 只展示当前轮次的执行对象）。
        await page.route('**/api/turns/current**', route => route.fulfill({
            status: 200,
            contentType: 'application/json',
            body: JSON.stringify({
                hasTurn: true, turnId: 't-fixture', rootExecutionId: 'turn-root-fixture', state: 'RUNNING'
            })
        }));
        await page.evaluate(() => window.app.refreshTurnStatus());
        page.on('request', request => {
            if (request.method() === 'POST' && request.url().endsWith('/api/subagents/task-recovery/retry')) {
                retryRequests += 1;
                retryBody = JSON.parse(request.postData() || '{}');
            }
        });

        const statusBar = page.locator('#turnStatus');
        await expect(statusBar).toBeVisible();
        await statusBar.locator('#turnStatusToggle').click();
        const retryButton = statusBar.locator('[data-app-action="turn-status-retry"]');
        await expect(retryButton).toContainText('确认后重试');

        await retryButton.click();
        await expect(page.locator('#modal')).toHaveClass(/active/);
        await expect(page.locator('#modalBody')).toContainText('普通只读任务同样需要完成这一步人工确认');
        await page.locator('#modalCancel').click();
        await expect.poll(() => retryRequests).toBe(0);

        await retryButton.click();
        const retryRequest = page.waitForRequest(request => request.url().endsWith('/api/subagents/task-recovery/retry'));
        await page.locator('#modalConfirm').click();
        await retryRequest;
        await expect.poll(() => retryRequests).toBe(1);
        expect(retryBody.recoveryConfirmed).toBe(true);
        expect(typeof retryBody.idempotencyKey).toBe('string');
        expect(retryBody.idempotencyKey.length).toBeGreaterThan(0);
    });
});

test('团队对话不展示本轮思考设置', async ({ page }) => {
    await page.addInitScript(() => {
        localStorage.setItem('glados_appearance', JSON.stringify({
            version: 2, colorScheme: 'light', minimalAppearance: false
        }));
    });
    await installApiFixtures(page, {
        '/api/models': [{
            name: 'reasoning-model', provider: 'openai', model: 'reasoning-model', authorized: true,
            supportsThinking: true, thinkingProtocol: 'reasoning_effort',
            thinkingLevels: ['low', 'high'], thinkingDefaultLevel: 'high'
        }],
        '/api/teams': [{ id: 'team-1', name: '测试团队', memberCount: 1, leaderId: 'agent-1' }],
        '/api/teams/team-1': {
            id: 'team-1', name: '测试团队', memberCount: 1, leaderId: 'agent-1',
            memberIds: ['agent-1'],
            members: [{
                id: 'agent-1', name: '队长', isLeader: true, model: 'reasoning-model',
                thinkingLevels: ['low', 'high'], thinkingDefaultLevel: 'high'
            }]
        },
        '/api/teams/team-1/chat': { history: [], members: [] }
    });
    await page.goto('/#teams');
    await expect(page.locator('.team-list-item[data-team-id="team-1"]')).toBeVisible();
    await page.locator('.team-list-item[data-team-id="team-1"]').click();
    await expect(page.locator('#teamReasoningControls')).toHaveCount(0);
    await expect(page.locator('#teamThinkingEnabled')).toHaveCount(0);
    await expect(page.locator('#teamThinkingLevel')).toHaveCount(0);
    await expect(page.locator('#teamReasoningStatus')).toHaveCount(0);
});

test.describe('团队对话输入区对齐', () => {
    async function bootTeamChat(page) {
        await page.addInitScript(() => {
            localStorage.setItem('glados_appearance', JSON.stringify({
                version: 2, colorScheme: 'light', minimalAppearance: false
            }));
        });
        await installApiFixtures(page, {
            '/api/models': [{
                name: 'reasoning-model', provider: 'openai', model: 'reasoning-model', authorized: true,
                supportsThinking: true, thinkingProtocol: 'reasoning_effort',
                thinkingLevels: ['low', 'high'], thinkingDefaultLevel: 'high'
            }],
            '/api/teams': [{ id: 'team-1', name: '测试团队', memberCount: 1, leaderId: 'agent-1' }],
            '/api/teams/team-1': {
                id: 'team-1', name: '测试团队', memberCount: 1, leaderId: 'agent-1',
                memberIds: ['agent-1'],
                members: [{
                    id: 'agent-1', name: '队长', isLeader: true, model: 'reasoning-model',
                    thinkingLevels: ['low', 'high'], thinkingDefaultLevel: 'high'
                }]
            },
            '/api/teams/team-1/chat': { history: [], members: [] }
        });
        await page.goto('/#teams');
        await expect(page.locator('.team-list-item[data-team-id="team-1"]')).toBeVisible();
        await page.locator('.team-list-item[data-team-id="team-1"]').click();
        await expect(page.locator('#teamChatInput')).toBeVisible();
    }

    test('附件与发送控件使用 SVG、可读热区和快捷键说明', async ({ page }) => {
        await bootTeamChat(page);

        const upload = page.locator('#teamUploadBtn');
        await expect(upload).toHaveClass(/btn-upload/);
        await expect(upload.locator('svg')).toHaveCount(1);
        await expect(upload).toHaveAttribute('aria-label', '上传文件');
        expect(await upload.textContent()).not.toContain('📎');
        const uploadBox = await upload.boundingBox();
        expect(uploadBox.width).toBeGreaterThanOrEqual(44);
        expect(uploadBox.height).toBeGreaterThanOrEqual(44);

        const send = page.locator('#teamChatSendBtn');
        await expect(send).toHaveClass(/btn-send/);
        await expect(send.locator('svg')).toHaveCount(1);
        await expect(send).toContainText('发送');
        await expect(send).toHaveAttribute('title', '发送消息（Enter 发送，Shift+Enter 换行）');
        await expect(send).toHaveAttribute('aria-label', '发送消息');
        await expect(send).toHaveCSS('border-radius', '14px');
        const sendBox = await send.boundingBox();
        expect(sendBox.width).toBeGreaterThanOrEqual(108);
        expect(sendBox.height).toBeGreaterThanOrEqual(52);

        const input = page.locator('#teamChatInput');
        await expect(input).toHaveClass(/chat-input/);
        await expect(input).toHaveAttribute('rows', '1');
        await expect(input).toHaveAttribute('placeholder', '输入消息... 支持 @agent @所有人');
        await input.fill('第一行\n第二行\n第三行');
        await expect.poll(() => input.evaluate(element => parseFloat(getComputedStyle(element).height)))
            .toBeGreaterThan(52);
    });

    test('中文输入法合成回车不发送，普通 Enter 仍发送', async ({ page }) => {
        await bootTeamChat(page);
        let broadcastRequests = 0;
        let broadcastPayload = null;
        page.on('request', request => {
            if (request.method() === 'POST' && new URL(request.url()).pathname === '/api/teams/team-1/broadcast') {
                broadcastRequests += 1;
                broadcastPayload = JSON.parse(request.postData() || '{}');
            }
        });

        await page.evaluate(() => {
            const input = document.getElementById('teamChatInput');
            input.value = '中文选词中';
            input.dispatchEvent(new Event('input', { bubbles: true }));
            const event = new KeyboardEvent('keydown', {
                key: 'Enter', code: 'Enter', bubbles: true, cancelable: true
            });
            Object.defineProperty(event, 'isComposing', { value: true });
            Object.defineProperty(event, 'keyCode', { value: 229 });
            input.dispatchEvent(event);
        });
        await expect.poll(() => broadcastRequests).toBe(0);

        const normalSend = page.waitForRequest(request =>
            request.method() === 'POST' && new URL(request.url()).pathname === '/api/teams/team-1/broadcast');
        await page.evaluate(() => {
            const input = document.getElementById('teamChatInput');
            input.value = '正常发送';
            input.dispatchEvent(new Event('input', { bubbles: true }));
            input.dispatchEvent(new KeyboardEvent('keydown', {
                key: 'Enter', code: 'Enter', bubbles: true, cancelable: true
            }));
        });
        await normalSend;
        await expect.poll(() => broadcastRequests).toBe(1);
        expect(broadcastPayload).not.toHaveProperty('thinkingEnabled');
        expect(broadcastPayload).not.toHaveProperty('thinkingLevel');
    });

    test('窄屏下发送图标保持完整且不越出输入面板', async ({ page }) => {
        await page.setViewportSize({ width: 375, height: 800 });
        await bootTeamChat(page);

        const area = page.locator('.team-chat-input-area');
        const send = page.locator('#teamChatSendBtn');
        const areaBox = await area.boundingBox();
        const sendBox = await send.boundingBox();
        expect(sendBox.width).toBeGreaterThanOrEqual(108);
        expect(sendBox.height).toBeGreaterThanOrEqual(52);
        expect(sendBox.x + sendBox.width).toBeLessThanOrEqual(areaBox.x + areaBox.width + 1);
        await expect(send).toContainText('发送');
    });
});
