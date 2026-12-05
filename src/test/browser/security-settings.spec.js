const { test, expect } = require('@playwright/test');
const { installApiFixtures } = require('./support/console-api-fixtures');

/**
 * A01：安全页面只保留四组设置，旧五项（沙箱后端、系统沙箱不可用时、
 * 网络访问策略、完全访问需要审批、高危命令需要审批）及规则列表 textarea
 * 不再出现。
 */
const SECURITY_CONFIG = {
    approvalMode: 'AUTO',
    fileAccess: 'WORKSPACE_ONLY',
    approvalPolicyVersion: 3,
    commandRules: [
        { id: 'rule-system-elevation', name: '系统提权需审批', enabled: true, matchType: 'EXECUTABLE', pattern: 'sudo', description: '系统权限变更前审查', revision: 1 },
        { id: 'rule-shutdown', name: '关闭服务需审批', enabled: false, matchType: 'EXECUTABLE', pattern: 'shutdown', description: '系统或服务关闭前审查', revision: 1 }
    ],
    auditAi: { enabled: true, model: 'gpt-4o' }
};

async function bootSecurityPanel(page, overrides = {}) {
    await page.setViewportSize({ width: 1440, height: 900 });
    await page.addInitScript(() => {
        localStorage.setItem('glados_appearance', JSON.stringify({ version: 2, colorScheme: 'light', minimalAppearance: false }));
        localStorage.removeItem('glados_theme');
    });
    await installApiFixtures(page, Object.assign({
        '/api/config/agent': {
            workspace: '/tmp/workspace',
            model: 'test-model',
            provider: 'test-provider',
            security: SECURITY_CONFIG,
            approvalPolicyVersion: 3,
            approvalMigrationRequired: false,
            approvalMigrationState: 'ACTIVE_V3',
            configRevision: 7,
            processSandboxDiagnostic: '系统沙箱不可用'
        }
    }, overrides));
    await page.goto('/');
    await expect(page.locator('#chatInput')).toBeVisible();
    await page.evaluate(() => { window.location.hash = '#environments'; });
    await page.locator('#environment-tab-security').click();
    await expect(page.locator('#environment-panel-security')).toBeVisible();
}

async function openSecurityDetails(page, id) {
    const details = page.locator('#' + id);
    if (await details.getAttribute('open') === null) await details.locator('summary').click();
}

test.describe('安全配置四组设置', () => {
    test('只显示四组设置，旧五项与规则 textarea 不再出现', async ({ page }) => {
        await bootSecurityPanel(page);
        const panel = page.locator('#environment-panel-security');

        await expect(panel.locator('input[name="cfgApprovalMode"]')).toHaveCount(3);
        await expect(panel.locator('input[name="cfgFileAccess"]')).toHaveCount(2);
        await openSecurityDetails(page, 'commandRulesDetails');
        await openSecurityDetails(page, 'auditAiDetails');
        await expect(panel.locator('#commandRulesContainer')).toBeVisible();
        await expect(panel.locator('.toggle-label:has(#cfgAuditAiEnabled)')).toBeVisible();

        for (const legacyId of ['cfgSandboxBackend', 'cfgApplicationFallback', 'cfgNetworkPolicy',
            'cfgRequireApprovalForDangerFullAccess', 'cfgRequireApprovalForSensitiveOperations',
            'cfgCommandBlacklist', 'cfgCommandBlacklistEnabled', 'processSandboxDiagnostic']) {
            await expect(page.locator('#' + legacyId)).toHaveCount(0);
        }
    });

    test('顶部人话总结反映当前模式、范围、规则数与 AI 代审状态', async ({ page }) => {
        await bootSecurityPanel(page);
        const summary = page.locator('#securitySummary');
        await expect(summary).toContainText('自动模式');
        await expect(summary).toContainText('仅工作空间');
        await expect(summary).toContainText('1 条命令规则');
        await expect(summary).toContainText('AI 代审已开启');
    });

    test('1024px 安全配置内容不超出实际面板容器', async ({ page }) => {
        await bootSecurityPanel(page);
        await page.setViewportSize({ width: 1024, height: 900 });
        await page.locator('#environment-tab-security').click();
        await expect(page.locator('#environment-panel-security')).toBeVisible();
        await openSecurityDetails(page, 'commandRulesDetails');
        await openSecurityDetails(page, 'auditAiDetails');
        const overflow = await page.evaluate(() => {
            const panel = document.querySelector('#environment-panel-security').getBoundingClientRect();
            const selectors = [
                '.environment-security-heading', '.approval-preset-fieldset',
                '.approval-preset-card', '.environment-field-grid .form-group'
            ];
            return selectors.flatMap(selector => Array.from(document.querySelectorAll(`#environment-panel-security ${selector}`)))
                .map(element => ({ selector: element.className, right: element.getBoundingClientRect().right, panelRight: panel.right }))
                .filter(item => item.right > item.panelRight + 1);
        });
        expect(overflow).toEqual([]);
    });

    test('选择全自动模式先展示风险确认，取消则恢复原模式', async ({ page }) => {
        await bootSecurityPanel(page);
        const panel = page.locator('#environment-panel-security');
        await panel.locator('input[name="cfgApprovalMode"][value="FULL_AUTO"]').check();
        const riskModal = page.locator('#modal[data-modal-kind="full-auto-risk"]');
        await expect(riskModal).toBeVisible();
        await expect(riskModal).toContainText('AI 及子 Agent');
        await expect(riskModal).toContainText('数据丢失');
        await riskModal.locator('#modalCancel').click();
        await expect(panel.locator('input[name="cfgApprovalMode"]:checked')).toHaveValue('AUTO');
        await expect(riskModal).toHaveCount(0);
    });

    test('全自动模式下发送任务不再弹窗，直接放行', async ({ page }) => {
        await page.setViewportSize({ width: 1440, height: 900 });
        await page.addInitScript(() => {
            localStorage.setItem('glados_appearance', JSON.stringify({ version: 2, colorScheme: 'light', minimalAppearance: false }));
            localStorage.removeItem('glados_theme');
            sessionStorage.clear();
        });
        await installApiFixtures(page, {
            '/api/config/agent': {
                workspace: '/tmp/workspace',
                security: Object.assign({}, SECURITY_CONFIG, { approvalMode: 'FULL_AUTO' }),
                approvalPolicyVersion: 3,
                configRevision: 7
            }
        });
        await page.goto('/');
        await expect(page.locator('#chatInput')).toBeVisible();
        await page.locator('#chatInput').fill('请执行本轮任务');
        await page.locator('#chatInput').press('Enter');
        // 全自动：风险披露只在「勾选」时确认，发送阶段不再弹风险确认、直接放行。
        await expect(page.locator('#modal[data-modal-kind="full-auto-risk"]')).toHaveCount(0);
        await expect(page.locator('#chatInput')).toHaveValue('');
    });

    test('手动模式且开启 AI 代审时提示命令可由审计 AI 代批', async ({ page }) => {
        await bootSecurityPanel(page, {
            '/api/config/agent': {
                workspace: '/tmp/workspace',
                security: Object.assign({}, SECURITY_CONFIG, { approvalMode: 'MANUAL' }),
                approvalPolicyVersion: 3,
                configRevision: 7
            }
        });
        const hint = page.locator('#manualAuditHint');
        await expect(hint).toBeVisible();
        await expect(hint).toContainText('关闭 AI 代审');
    });

    test('开启审计 AI 但未选模型时保存被拒绝并定位到模型字段', async ({ page }) => {
        const savedPayloads = [];
        await bootSecurityPanel(page, {
            '/api/config/agent': (route) => {
                if (route.request().method() === 'PUT') {
                    savedPayloads.push(route.request().postDataJSON());
                    return route.fulfill({
                        status: 200,
                        contentType: 'application/json',
                        body: JSON.stringify({ message: 'ok', configRevision: 8 })
                    });
                }
                return route.fulfill({
                    status: 200,
                    contentType: 'application/json',
                    body: JSON.stringify({
                        workspace: '/tmp/workspace',
                        security: Object.assign({}, SECURITY_CONFIG, { auditAi: { enabled: false, model: '' } }),
                        approvalPolicyVersion: 3,
                        configRevision: 7
                    })
                });
            }
        });
        await openSecurityDetails(page, 'auditAiDetails');
        await page.locator('.toggle-label:has(#cfgAuditAiEnabled) .toggle-slider').click();
        await expect(page.locator('#cfgAuditAiModel')).toBeVisible();
        // 同时改动目录范围，确保面板进入 dirty 状态、保存按钮可用。
        await page.locator('#environment-panel-security')
            .locator('input[name="cfgFileAccess"][value="HOST_ACCESSIBLE"]').check();
        await page.locator('#saveAgentConfigBtn').click();
        // 未选模型 → 前端直接拦截，不发出保存请求（A10）。
        await expect(page.locator('#cfgAuditAiModel')).toHaveClass(/input-invalid/);
        expect(savedPayloads).toHaveLength(0);

        // 选择模型后保存成功，且载荷只包含四组新字段。
        await page.locator('#cfgAuditAiModel').selectOption('gpt-4o');
        await page.locator('#saveAgentConfigBtn').click();
        await expect.poll(() => savedPayloads.length).toBe(1);
        const security = savedPayloads[0].security;
        expect(security.approvalMode).toBe('AUTO');
        expect(security.fileAccess).toBe('HOST_ACCESSIBLE');
        expect(security.auditAi).toEqual({ enabled: true, model: 'gpt-4o' });
        expect(security.approvalPreset).toBeUndefined();
        expect(security.sandboxBackend).toBeUndefined();
        expect(security.networkPolicy).toBeUndefined();
        expect(security.applicationGuard).toBeUndefined();
    });

    test('审计模型下拉复用已登记模型并回显已保存的路由', async ({ page }) => {
        await bootSecurityPanel(page);
        await openSecurityDetails(page, 'auditAiDetails');
        const select = page.locator('#cfgAuditAiModel');
        await expect(select.locator('option')).toHaveCount(3); // 占位 + 2 个已登记模型
        // 已保存的模型要在打开页面时回显，否则看起来像“没保存”。
        await expect(select).toHaveValue('gpt-4o');
    });

    test('连接测试成功与失败用颜色区分，失败展示服务端原因', async ({ page }) => {
        await bootSecurityPanel(page, {
            '/api/security/audit-ai/probe': (route) => route.fulfill({
                status: 200,
                contentType: 'application/json',
                body: JSON.stringify({ ok: true, model: 'gpt-4o', provider: 'openai', latencyMs: 230, responsePreview: '好的' })
            })
        });
        await openSecurityDetails(page, 'auditAiDetails');
        const result = page.locator('#auditAiTestResult');
        await page.locator('#testAuditAiBtn').click();
        await expect(result).toHaveText('连接正常（230 ms），模型已响应');
        await expect(result).not.toContainText('好的');
        await expect(result).toHaveClass(/audit-probe-ok/);

        await page.route('/api/security/audit-ai/probe', (route) => route.fulfill({
            // 服务端失败时返回 502 + 原因；前端必须展示原因而不是只报 HTTP 502。
            status: 502,
            contentType: 'application/json',
            body: JSON.stringify({ ok: false, model: 'gpt-4o', provider: 'openai', errorCode: 'LLM_HTTP_401', message: 'API 密钥无效或已过期' })
        }));
        await page.locator('#testAuditAiBtn').click();
        await expect(result).toContainText('连接失败');
        await expect(result).toContainText('API 密钥无效或已过期');
        await expect(result).toHaveClass(/audit-probe-fail/);
    });

    test('规则列表支持启停与测试匹配，且测试不执行命令', async ({ page }) => {
        const requests = [];
        await bootSecurityPanel(page, {
            '/api/security/rules/preview': (route) => {
                requests.push(route.request().postDataJSON());
                route.fulfill({
                    status: 200,
                    contentType: 'application/json',
                    body: JSON.stringify({
                        matchedRules: [{ ruleId: 'rule-system-elevation', ruleName: '系统提权需审批', matchedText: 'sudo reboot' }],
                        classification: 'HIGH_IMPACT',
                        inlineInterpreter: false,
                        executed: false
                    })
                });
            }
        });
        const panel = page.locator('#environment-panel-security');
        await openSecurityDetails(page, 'commandRulesDetails');
        await expect(panel.locator('.command-rule-row')).toHaveCount(2);
        // 第二条规则默认停用，切换后摘要规则数更新。
        await panel.locator('.command-rule-row').nth(1).locator('.toggle-slider').click();
        await expect(page.locator('#securitySummary')).toContainText('2 条命令规则');

        await page.locator('#ruleTestInput').fill('echo ok && sudo reboot');
        await page.locator('#testCommandRuleBtn').click();
        await expect(page.locator('#ruleTestResult')).toContainText('规则');
        expect(requests.length).toBe(1);
        expect(requests[0].command).toContain('sudo reboot');
        expect(Array.isArray(requests[0].rules)).toBe(true);
    });

    test('审计进行中的操作以轻量提示展示，不弹必须关闭的窗口', async ({ page }) => {
        // 轮询只在聊天页运行，因此这个用例停留在聊天页断言轻量提示。
        await page.setViewportSize({ width: 1440, height: 900 });
        await page.addInitScript(() => {
            localStorage.setItem('glados_appearance', JSON.stringify({ version: 2, colorScheme: 'light', minimalAppearance: false }));
        });
        await installApiFixtures(page, {
            '/api/security/approvals': {
                approvals: [],
                auditing: [{
                    operationId: 'op-audit-1', sessionKey: 'web:alice',
                    toolId: 'exec', command: 'sudo reboot', startedAt: Date.now()
                }]
            }
        });
        await page.goto('/');
        await expect(page.locator('#chatInput')).toBeVisible();
        // 不弹审批卡；进行中提示统一由输入框上方的审计横幅承载（含命令明细）。
        await expect(page.locator('#modal[data-modal-kind="security-approval"]')).toHaveCount(0);
        await expect(page.locator('#securityAuditStatus')).toContainText('正在审核');
        await expect(page.locator('#securityAuditStatus')).toContainText('sudo reboot');
    });

});
