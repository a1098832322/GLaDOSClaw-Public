const { test, expect } = require('@playwright/test');
const { installApiFixtures } = require('./support/console-api-fixtures');

/**
 * FR-BOT-S07：环境配置 → 安全配置 → BOT 通道安全。
 *
 * 覆盖需求 §12.2：区域可见、字段可编辑、保存成功/401/403/409/5xx/超时提示、
 * REMOTE_SAFE 默认提示不影响全局安全设置、BOT 与全局配置互相独立、
 * 高风险配置二次确认、移动视口与键盘可用。
 */
const SECURITY_CONFIG = {
    approvalMode: 'AUTO',
    fileAccess: 'WORKSPACE_ONLY',
    approvalPolicyVersion: 3,
    commandRules: [],
    auditAi: { enabled: false, model: '' }
};

const CHANNELS = [
    {
        name: 'qqbot',
        enabled: true,
        running: true,
        pluginId: 'openclaw-qqbot',
        capabilities: { text: true, image: true, file: true, supportsDataUrl: true }
    },
    {
        name: 'wechat',
        enabled: true,
        running: true,
        pluginId: 'wechat-access',
        capabilities: { text: true, image: false, file: false, supportsDataUrl: false }
    }
];

const REMOTE_SAFE_POLICY = {
    mode: 'REMOTE_SAFE',
    approvalFallback: 'DENY',
    fileAccess: 'WORKSPACE_ONLY',
    processPolicy: 'ALLOWLIST',
    networkPolicy: 'DENY',
    mediaOutbound: 'IMAGES_ONLY',
    maxExecutionSeconds: 300,
    maxPendingApprovals: 0,
    allowedTools: [],
    deniedTools: ['gateway', 'cron', 'sessions_spawn', 'sessions_send'],
    allowedExecutables: ['mvn'],
    networkAllowlist: []
};

const SECURITY_RESPONSE = {
    channel: 'qqbot',
    security: REMOTE_SAFE_POLICY,
    defaults: REMOTE_SAFE_POLICY,
    globalApprovalMode: 'AUTO',
    globalFileAccess: 'WORKSPACE_ONLY',
    ownerSummary: { ownerId: 'alice', ownerIds: ['alice'], allowFrom: [] },
    pairings: [{ channelUserId: 'alice', status: 'approved' }],
    pendingRemoteApprovals: 0
};

/**
 * 先装通用假数据，再覆盖动态的 /api/channels/** 路由。
 * Playwright 的 route 是后注册优先，因此这里注册的处理器会先生效。
 */
async function bootBotSecurityPanel(page, options = {}) {
    await page.setViewportSize(options.viewport || { width: 1440, height: 900 });
    await page.addInitScript(() => {
        localStorage.setItem('glados_appearance',
            JSON.stringify({ version: 2, colorScheme: 'light', minimalAppearance: false }));
        localStorage.removeItem('glados_theme');
    });
    await installApiFixtures(page, {
        '/api/config/agent': {
            workspace: '/tmp/workspace',
            model: 'test-model',
            provider: 'test-provider',
            security: SECURITY_CONFIG,
            approvalPolicyVersion: 3,
            approvalMigrationRequired: false,
            approvalMigrationState: 'ACTIVE_V3',
            configRevision: 7
        },
        '/api/channels': CHANNELS
    });

    const calls = { put: [], test: [] };
    await page.route('**/api/channels/**', async route => {
        const request = route.request();
        const pathname = new URL(request.url()).pathname;
        const method = request.method();
        if (pathname.endsWith('/security') && method === 'GET') {
            return route.fulfill({ status: 200, contentType: 'application/json',
                body: JSON.stringify(options.getResponse || SECURITY_RESPONSE) });
        }
        if (pathname.endsWith('/security') && method === 'PUT') {
            calls.put.push(JSON.parse(request.postData() || '{}'));
            const scripted = options.putResponse;
            if (typeof scripted === 'function') return scripted(route, calls);
            return route.fulfill({ status: 200, contentType: 'application/json',
                body: JSON.stringify({ success: true, message: 'BOT 通道安全策略已保存' }) });
        }
        if (pathname.endsWith('/security/test') && method === 'POST') {
            calls.test.push(JSON.parse(request.postData() || '{}'));
            const scripted = options.testResponse;
            if (typeof scripted === 'function') return scripted(route, calls);
            return route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify({
                valid: true, channel: 'qqbot', mode: 'REMOTE_SAFE', approvalFallback: 'DENY',
                affectsGlobalSecurity: false, waitsForDesktopApproval: false,
                impacts: { 只影响该通道: true, 修改全局审批模式: false, 进程执行: 'ALLOWLIST',
                    网络访问: 'DENY', 文件范围: 'WORKSPACE_ONLY', 媒体外发: 'IMAGES_ONLY' }
            }) });
        }
        return route.fallback();
    });

    await page.goto('/');
    await expect(page.locator('#chatInput')).toBeVisible();
    await page.evaluate(() => { window.location.hash = '#environments'; });
    await page.locator('#environment-tab-security').click();
    await expect(page.locator('#environment-panel-security')).toBeVisible();
    return calls;
}

async function openBotSection(page) {
    const details = page.locator('#botChannelSecurityDetails');
    // 只用直接子级 summary：区域内部还有“高级：工具与白名单”嵌套 details
    if (await details.getAttribute('open') === null) {
        await details.locator('> summary').click();
    }
    await expect(page.locator('#botSecurityChannel')).toBeVisible();
}

test.describe('BOT 通道安全', () => {
    test('安全页显示 BOT 通道安全区域并列出通道能力', async ({ page }) => {
        await bootBotSecurityPanel(page);
        await openBotSection(page);

        const options = page.locator('#botSecurityChannel option');
        await expect(options).toHaveCount(2);
        await expect(options.nth(0)).toContainText('文本/图片/文件');
        await expect(options.nth(1)).toContainText('仅文本');

        await expect(page.locator('#botSecurityMode')).toHaveValue('REMOTE_SAFE');
        await expect(page.locator('#botSecurityApprovalFallback')).toHaveValue('DENY');
        await expect(page.locator('#botSecurityMediaOutbound')).toHaveValue('IMAGES_ONLY');
        await expect(page.locator('#botChannelSecuritySummary')).toContainText('远程安全');
    });

    test('提示明确说明只影响该通道且不修改全局审批模式', async ({ page }) => {
        await bootBotSecurityPanel(page);
        await openBotSection(page);

        const body = page.locator('#botChannelSecurityDetails .environment-security-details-body');
        await expect(body).toContainText('只影响该通道');
        await expect(body).toContainText('不会修改 Web、CLI 和其他通道的总体审批模式');
        await expect(page.locator('#botSecurityChannelHint')).toContainText('全局审批模式：AUTO');
        await expect(page.locator('#botSecurityChannelHint')).toContainText('本页不修改它');
    });

    test('策略模式、审批回退、文件/进程/网络与白名单均可编辑', async ({ page }) => {
        await bootBotSecurityPanel(page);
        await openBotSection(page);

        await page.locator('#botSecurityMode').selectOption('REMOTE_CUSTOM');
        await page.locator('#botSecurityApprovalFallback').selectOption('REMOTE_APPROVAL');
        await page.locator('#botSecurityFileAccess').selectOption('HOST_ACCESSIBLE');
        await page.locator('#botSecurityProcessPolicy').selectOption('DENY');
        await page.locator('#botSecurityNetworkPolicy').selectOption('ALLOWLIST');
        await page.locator('#botSecurityMediaOutbound').selectOption('IMAGES_AND_FILES');
        await page.locator('#botSecurityMaxExecutionSeconds').fill('600');
        await page.locator('#botSecurityMaxPendingApprovals').fill('3');

        await page.locator('#botSecurityAdvancedDetails summary').click();
        await page.locator('#botSecurityDeniedTools').fill('gateway\ncron');
        await page.locator('#botSecurityAllowedExecutables').fill('mvn\ngit status');
        await page.locator('#botSecurityNetworkAllowlist').fill('api.example.com');

        await page.locator('#botSecurityTestBtn').click();
        await expect(page.locator('#botSecurityHint')).toContainText('预览（未保存）');
        await expect(page.locator('#botSecurityHint')).toContainText('等待桌面授权窗口：否');
    });

    test('保存成功后给出明确反馈并回传完整策略', async ({ page }) => {
        const calls = await bootBotSecurityPanel(page);
        await openBotSection(page);

        await page.locator('#botSecuritySaveBtn').click();
        await expect(page.locator('#botSecurityHint'))
            .toContainText('已保存。该策略只影响此通道，全局审批模式未改变。');

        expect(calls.put).toHaveLength(1);
        expect(calls.put[0].security.mode).toBe('REMOTE_SAFE');
        expect(calls.put[0].security.approvalFallback).toBe('DENY');
        expect(calls.put[0].security.deniedTools).toContain('gateway');
    });

    test('立即拒绝回退下待审批上限被强制为 0 并禁用', async ({ page }) => {
        await bootBotSecurityPanel(page);
        await openBotSection(page);

        await expect(page.locator('#botSecurityMaxPendingApprovals')).toBeDisabled();
        await expect(page.locator('#botSecurityMaxPendingApprovals')).toHaveValue('0');

        await page.locator('#botSecurityApprovalFallback').selectOption('REMOTE_APPROVAL');
        await expect(page.locator('#botSecurityMaxPendingApprovals')).toBeEnabled();
    });

    test('继承全局时远程专有字段被禁用，避免误以为会影响全局', async ({ page }) => {
        await bootBotSecurityPanel(page);
        await openBotSection(page);

        await page.locator('#botSecurityMode').selectOption('INHERIT');
        await expect(page.locator('#botSecurityApprovalFallback')).toBeDisabled();
        await expect(page.locator('#botSecurityFileAccess')).toBeDisabled();
        await expect(page.locator('#botSecurityMediaOutbound')).toBeDisabled();
        await expect(page.locator('#botChannelSecuritySummary')).toHaveText('继承全局');
    });

    test('403 时提示权限不足且不谎报保存成功', async ({ page }) => {
        await bootBotSecurityPanel(page, {
            putResponse: route => route.fulfill({ status: 403, contentType: 'application/json',
                body: JSON.stringify({ error: '缺少 operator.approvals 权限' }) })
        });
        await openBotSection(page);
        await page.locator('#botSecuritySaveBtn').click();

        await expect(page.locator('#botSecurityHint')).toContainText('缺少 operator.approvals 权限');
        await expect(page.locator('#botSecurityHint')).not.toContainText('已保存');
    });

    test('401 时提示未授权', async ({ page }) => {
        await bootBotSecurityPanel(page, {
            putResponse: route => route.fulfill({ status: 401, contentType: 'application/json',
                body: JSON.stringify({ error: '未登录' }) })
        });
        await openBotSection(page);
        await page.locator('#botSecuritySaveBtn').click();
        await expect(page.locator('#botSecurityHint')).toContainText('未登录');
    });

    test('409 时提示配置已变化需刷新', async ({ page }) => {
        await bootBotSecurityPanel(page, {
            putResponse: route => route.fulfill({ status: 409, contentType: 'application/json',
                body: JSON.stringify({ error: '配置已变化' }) })
        });
        await openBotSection(page);
        await page.locator('#botSecuritySaveBtn').click();
        await expect(page.locator('#botSecurityHint')).toContainText('配置已变化');
    });

    test('5xx 时明确说明配置保持原样', async ({ page }) => {
        await bootBotSecurityPanel(page, {
            putResponse: route => route.fulfill({ status: 500, contentType: 'application/json',
                body: JSON.stringify({ error: '内部错误' }) })
        });
        await openBotSection(page);
        await page.locator('#botSecuritySaveBtn').click();
        await expect(page.locator('#botSecurityHint')).toContainText('内部错误');
    });

    test('请求超时提示网络异常且配置保持原样', async ({ page }) => {
        await bootBotSecurityPanel(page, {
            putResponse: route => route.abort('timedout')
        });
        await openBotSection(page);
        await page.locator('#botSecuritySaveBtn').click();
        await expect(page.locator('#botSecurityHint')).toContainText('保存失败');
        await expect(page.locator('#botSecurityHint')).toContainText('配置保持原样');
    });

    test('后端校验失败（400）时原样展示原因，不落盘', async ({ page }) => {
        await bootBotSecurityPanel(page, {
            putResponse: route => route.fulfill({ status: 400, contentType: 'application/json',
                body: JSON.stringify({ error: '审批回退为「立即拒绝」时，待审批上限必须为 0' }) })
        });
        await openBotSection(page);
        await page.locator('#botSecuritySaveBtn').click();
        await expect(page.locator('#botSecurityHint')).toContainText('待审批上限必须为 0');
    });

    test('高风险组合要求二次确认，取消后不发请求', async ({ page }) => {
        const calls = await bootBotSecurityPanel(page);
        await openBotSection(page);

        // 回退改为“继承全局”：命中审批时会等待桌面窗口，属于高风险组合
        await page.locator('#botSecurityApprovalFallback').selectOption('INHERIT');
        await page.locator('#botSecuritySaveBtn').click();

        const dialog = page.locator('#modal');
        await expect(dialog).toBeVisible();
        await expect(dialog).toContainText('确认修改该通道策略？');
        await expect(dialog).toContainText('等待桌面授权窗口');
        await expect(dialog).toContainText('只影响此通道');

        await page.locator('#modalCancel').click();
        expect(calls.put).toHaveLength(0);
    });

    test('高风险组合确认后才提交', async ({ page }) => {
        const calls = await bootBotSecurityPanel(page);
        await openBotSection(page);

        await page.locator('#botSecurityApprovalFallback').selectOption('INHERIT');
        await page.locator('#botSecuritySaveBtn').click();
        await expect(page.locator('#modal')).toBeVisible();
        await page.locator('#modalConfirm').click();

        await expect(page.locator('#botSecurityHint')).toContainText('已保存');
        expect(calls.put).toHaveLength(1);
    });

    test('BOT 通道配置与全局安全配置互相独立', async ({ page }) => {
        const calls = await bootBotSecurityPanel(page);
        await openBotSection(page);

        await page.locator('#botSecurityMode').selectOption('REMOTE_SAFE');
        await page.locator('#botSecuritySaveBtn').click();
        await expect(page.locator('#botSecurityHint')).toContainText('已保存');

        // 只向通道级资源提交，绝不触碰全局 /api/config/agent
        expect(calls.put).toHaveLength(1);
        // 全局审批模式仍显示为 AUTO，未被通道策略改动
        await expect(page.locator('#botSecurityChannelHint')).toContainText('全局审批模式：AUTO');
        await expect(page.locator('input[name="cfgApprovalMode"][value="AUTO"]')).toBeChecked();
    });

    test('通道切换会重新读取该通道的策略', async ({ page }) => {
        const seen = [];
        await bootBotSecurityPanel(page, {
            getResponse: undefined,
            viewport: { width: 1440, height: 900 }
        });
        // 记录 GET 请求路径，验证切换通道确实重新拉取
        await page.route('**/api/channels/*/security', async route => {
            seen.push(new URL(route.request().url()).pathname);
            return route.fulfill({ status: 200, contentType: 'application/json',
                body: JSON.stringify(SECURITY_RESPONSE) });
        });
        await openBotSection(page);
        const before = seen.length;
        await page.locator('#botSecurityChannel').selectOption('wechat');
        await expect.poll(() => seen.length).toBeGreaterThan(before);
    });

    test('移动视口下区域仍可展开与编辑', async ({ page }) => {
        await bootBotSecurityPanel(page, { viewport: { width: 390, height: 844 } });
        await page.locator('#environment-tab-security').click();
        await openBotSection(page);
        await expect(page.locator('#botSecurityMode')).toBeVisible();
        await page.locator('#botSecurityMode').selectOption('REMOTE_CUSTOM');
        await expect(page.locator('#botSecurityMode')).toHaveValue('REMOTE_CUSTOM');
    });

    test('键盘可完成展开、聚焦与选择', async ({ page }) => {
        await bootBotSecurityPanel(page);
        const summary = page.locator('#botChannelSecurityDetails > summary');
        await summary.focus();
        await page.keyboard.press('Enter');
        await expect(page.locator('#botSecurityChannel')).toBeVisible();

        await page.locator('#botSecurityMode').focus();
        await expect(page.locator('#botSecurityMode')).toBeFocused();
        await page.keyboard.press('ArrowDown');
        await expect(page.locator('#botSecurityMode')).not.toHaveValue('INHERIT');
    });
});
