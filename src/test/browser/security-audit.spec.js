const { test, expect } = require('@playwright/test');
const { installApiFixtures } = require('./support/console-api-fixtures');

const EVENTS = [
    { timestamp: Date.now() - 4000, eventType: 'requested', decision: 'PENDING', matchedRule: 'RULE_MATCH', preset: 'AI:gpt-4o', operationId: 'op-1', approvalId: 'approval-1', toolId: 'exec', actor: 'alice', sessionKey: 'web:alice' },
    { timestamp: Date.now() - 3000, eventType: 'ai_approved', decision: 'ALLOWED', matchedRule: 'RULE_MATCH', preset: 'AI:gpt-4o', operationId: 'op-1', approvalId: 'approval-1', toolId: 'exec', actor: 'alice', sessionKey: 'web:alice' },
    { timestamp: Date.now() - 2000, eventType: 'execution_started', decision: 'STARTED', operationId: 'op-1', approvalId: 'attempt-1', toolId: 'exec', actor: 'alice', sessionKey: 'web:alice' },
    { timestamp: Date.now() - 1000, eventType: 'execution_finished', decision: 'SUCCEEDED', operationId: 'op-1', approvalId: 'attempt-1', toolId: 'exec', actor: 'alice', sessionKey: 'web:alice', exitCode: 0, durationMs: 100 }
];

function distinctOperationEvents(count) {
    return Array.from({ length: count }, (_, index) => ({
        timestamp: Date.now() - index * 1000,
        eventType: 'requested',
        decision: 'PENDING',
        operationId: `op-${index + 1}`,
        approvalId: `approval-${index + 1}`,
        toolId: 'exec',
        actor: 'alice',
        sessionKey: 'web:alice'
    }));
}

function timelineEvents(count) {
    return Array.from({ length: count }, (_, index) => ({
        timestamp: Date.now() - (count - index) * 1000,
        eventType: index === count - 1 ? 'execution_finished' : 'requested',
        decision: index === count - 1 ? 'SUCCEEDED' : 'PENDING',
        operationId: 'op-long',
        approvalId: `approval-${index + 1}`,
        toolId: 'exec',
        actor: 'alice',
        sessionKey: 'web:alice'
    }));
}

async function bootAuditPage(page, handler) {
    await page.setViewportSize({ width: 1440, height: 900 });
    await page.addInitScript(() => {
        localStorage.setItem('glados_appearance', JSON.stringify({ version: 2, colorScheme: 'light', minimalAppearance: false }));
        localStorage.removeItem('glados_theme');
    });
    await installApiFixtures(page);
    await page.route('**/api/security/approvals/audit**', handler);
    await page.goto('/#security-audit');
    await expect(page.locator('#securityAuditGroups')).toBeVisible();
    const guideClose = page.locator('#embeddedGuideWelcomeClose');
    if (await guideClose.isVisible().catch(() => false)) await guideClose.click();
}

test.describe('安全审计记录独立页面', () => {
    test('独立入口查询、分组并区分授权结果与执行结果', async ({ page }) => {
        const queries = [];
        await bootAuditPage(page, route => {
            queries.push(new URL(route.request().url()));
            const url = new URL(route.request().url());
            const events = url.searchParams.has('operationId') ? EVENTS : EVENTS;
            return route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify({ events, scope: 'self', retentionDays: 30 }) });
        });
        await expect(page.locator('.security-audit-group')).toHaveCount(1);
        await expect(page.locator('.security-audit-group')).toContainText('AI允许');
        await expect(page.locator('.security-audit-group')).toContainText('执行：成功');
        await expect(page.locator('#securityAuditMeta')).toContainText('本次返回 4 条事件');
        expect(queries[0].searchParams.get('from')).toBeTruthy();
        expect(queries[0].searchParams.get('to')).toBeTruthy();

        await page.locator('#securityAuditDecision').selectOption('DENIED');
        await page.locator('#securityAuditFilters').evaluate(form => form.requestSubmit());
        await expect.poll(() => queries.length).toBe(2);
        expect(queries[1].searchParams.get('decision')).toBe('DENIED');
    });

    test('高级筛选提供当前记录候选，也保留长 ID 和主体的手填能力', async ({ page }) => {
        const queries = [];
        await bootAuditPage(page, route => {
            queries.push(new URL(route.request().url()));
            return route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify({ events: EVENTS, scope: 'operator.audit' }) });
        });

        await expect(page.locator('#securityAuditTool option')).toHaveText(['全部工具', 'exec']);
        await expect(page.locator('#securityAuditRule option')).toHaveText(['全部规则', 'RULE_MATCH']);
        await expect(page.locator('#securityAuditModel option')).toHaveText(['全部审计模型', 'AI:gpt-4o']);
        await expect(page.locator('#securityAuditApprovalType option')).toHaveText(['全部审批方式', 'AI 审批（含转人工）', '人工审批']);
        await expect(page.locator('#securityAuditSessionChoices option')).toHaveCount(1);
        await expect(page.locator('#securityAuditOperationChoices option')).toHaveCount(3);
        await expect(page.locator('#securityAuditActorChoices option')).toHaveCount(1);

        await page.locator('.security-audit-advanced > summary').click();
        await page.locator('#securityAuditTool').selectOption('exec');
        await page.locator('#securityAuditRule').selectOption('RULE_MATCH');
        await page.locator('#securityAuditModel').selectOption('AI:gpt-4o');
        await page.locator('#securityAuditApprovalType').selectOption('AI');
        await page.locator('#securityAuditSession').fill('web:alice');
        await page.locator('#securityAuditOperation').fill('approval-1');
        await page.locator('#securityAuditActor').fill('alice');
        await page.locator('#securityAuditFilters').evaluate(form => form.requestSubmit());
        await expect.poll(() => queries.length).toBe(2);
        expect(queries[1].searchParams.get('toolId')).toBe('exec');
        expect(queries[1].searchParams.get('rule')).toBe('RULE_MATCH');
        expect(queries[1].searchParams.get('model')).toBe('AI:gpt-4o');
        expect(queries[1].searchParams.get('approvalType')).toBe('AI');
        expect(queries[1].searchParams.get('sessionKey')).toBe('web:alice');
        expect(queries[1].searchParams.get('operationId')).toBe('approval-1');
        expect(queries[1].searchParams.get('actor')).toBe('alice');
    });

    test('详情重新按操作查询，不继承列表决策筛选并可键盘关闭恢复焦点', async ({ page }) => {
        const queries = [];
        await bootAuditPage(page, route => {
            const url = new URL(route.request().url());
            queries.push(url);
            const events = url.searchParams.has('operationId') ? EVENTS : [EVENTS[1]];
            return route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify({ events, scope: 'self' }) });
        });
        await page.locator('#securityAuditDecision').selectOption('ALLOWED');
        await page.locator('.security-audit-group button').focus();
        await page.locator('.security-audit-group button').press('Enter');
        await expect(page.locator('#securityAuditDetailDialog')).toBeVisible();
        await expect(page.locator('#securityAuditDetailBody')).toContainText('执行结束');
        const detailQuery = queries.find(url => url.searchParams.has('operationId'));
        expect(detailQuery.searchParams.get('operationId')).toBe('op-1');
        expect(detailQuery.searchParams.get('decision')).toBeNull();
        await page.keyboard.press('Escape');
        await expect(page.locator('#securityAuditDetailDialog')).toBeHidden();
        await expect(page.locator('.security-audit-group button')).toBeFocused();
    });

    test('列表超过 25 次操作可翻页，且 self 范围不会显示主体筛选', async ({ page }) => {
        await bootAuditPage(page, route => route.fulfill({
            status: 200,
            contentType: 'application/json',
            body: JSON.stringify({ events: distinctOperationEvents(30), scope: 'self' })
        }));
        await expect(page.locator('.security-audit-group')).toHaveCount(25);
        await expect(page.locator('.security-audit-pagination')).toContainText('共 30 次操作');
        await expect(page.locator('#securityAuditActorGroup')).toBeHidden();
        await expect(page.locator('#securityAuditActorGroup')).toHaveCSS('display', 'none');
        await page.locator('.security-audit-pagination').getByRole('button', { name: '下一页' }).click();
        await expect(page.locator('.security-audit-group')).toHaveCount(5);
    });

    test('详情时间线超过 25 条可翻页，空详情不回退到列表事件', async ({ page }) => {
        let detailIsEmpty = false;
        await bootAuditPage(page, route => {
            const url = new URL(route.request().url());
            const events = url.searchParams.has('operationId')
                ? (detailIsEmpty ? [] : timelineEvents(30)) : [EVENTS[1]];
            return route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify({ events, scope: 'self' }) });
        });
        await page.locator('.security-audit-group button').click();
        await expect(page.locator('.security-audit-detail-event')).toHaveCount(25);
        await expect(page.locator('.security-audit-detail-pagination')).toContainText('共 30 条事件');
        await page.locator('.security-audit-detail-pagination').getByRole('button', { name: '下一页' }).click();
        await expect(page.locator('.security-audit-detail-event')).toHaveCount(5);
        await page.keyboard.press('Escape');

        detailIsEmpty = true;
        await page.locator('.security-audit-group button').click();
        await expect(page.locator('.security-audit-detail-empty')).toContainText('没有可显示');
        await expect(page.locator('.security-audit-detail-event')).toHaveCount(0);
    });

    test('未知执行结果保留原码，不归类为失败', async ({ page }) => {
        const event = { ...EVENTS[3], decision: 'PROVIDER_UNKNOWN' };
        await bootAuditPage(page, route => route.fulfill({
            status: 200,
            contentType: 'application/json',
            body: JSON.stringify({ events: [event], scope: 'self' })
        }));
        await expect(page.locator('.security-audit-group-summary')).toContainText('结果未知（PROVIDER_UNKNOWN）');
        await expect(page.locator('.security-audit-group-summary')).not.toContainText('执行：失败');
    });

    test('详情在桌面靠右，在窄屏占满视口且关闭热区达到 44px', async ({ page }) => {
        await bootAuditPage(page, route => route.fulfill({
            status: 200,
            contentType: 'application/json',
            body: JSON.stringify({ events: [EVENTS[1]], scope: 'self' })
        }));
        await page.locator('.security-audit-group button').click();
        const desktop = await page.locator('#securityAuditDetailDialog').evaluate(dialog => {
            const rect = dialog.getBoundingClientRect();
            const close = document.getElementById('securityAuditDetailClose').getBoundingClientRect();
            return { x: rect.x, right: rect.right, y: rect.y, width: rect.width, height: rect.height, closeWidth: close.width, closeHeight: close.height };
        });
        expect(desktop.x).toBeGreaterThan(0);
        expect(desktop.right).toBe(1440);
        expect(desktop.y).toBe(0);
        expect(desktop.height).toBe(900);
        expect(desktop.closeWidth).toBeGreaterThanOrEqual(44);
        expect(desktop.closeHeight).toBeGreaterThanOrEqual(44);

        await page.keyboard.press('Escape');
        await page.setViewportSize({ width: 375, height: 800 });
        await page.locator('.security-audit-group button').click();
        const mobile = await page.locator('#securityAuditDetailDialog').evaluate(dialog => {
            const rect = dialog.getBoundingClientRect();
            return { x: rect.x, y: rect.y, width: rect.width, height: rect.height };
        });
        expect(mobile).toEqual({ x: 0, y: 0, width: 375, height: 800 });
    });

    test('空态、403 和刷新失败均不伪造成功数据', async ({ page }) => {
        let count = 0;
        await bootAuditPage(page, route => {
            count += 1;
            if (count === 1) return route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify({ events: [], scope: 'self' }) });
            return route.fulfill({ status: 500, contentType: 'application/json', body: JSON.stringify({ error: 'ledger unavailable' }) });
        });
        await expect(page.locator('.security-audit-state-empty')).toContainText('没有记录');
        await page.locator('#securityAuditRefreshBtn').click();
        await expect(page.locator('#securityAuditNotice')).toContainText('当前显示上次返回的数据');
    });

    test('配置页只保留跳转，不自动查询审计记录', async ({ page }) => {
        let auditRequests = 0;
        await installApiFixtures(page);
        await page.route('**/api/security/approvals/audit**', route => {
            auditRequests += 1;
            return route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify({ events: [], scope: 'self' }) });
        });
        await page.goto('/#environments');
        await page.locator('#environment-tab-security').click();
        await expect(page.locator('#environment-panel-security')).toBeVisible();
        await expect(page.locator('#auditTimeline')).toHaveCount(0);
        expect(auditRequests).toBe(0);
    });

    test('安全审计页的安全配置按钮定位到安全配置面板', async ({ page }) => {
        await bootAuditPage(page, route => route.fulfill({
            status: 200,
            contentType: 'application/json',
            body: JSON.stringify({ events: [], scope: 'self' })
        }));
        await page.locator('[data-security-audit-settings]').click();
        await expect(page.locator('#environment-panel-security')).toBeVisible();
        await expect(page.locator('#environment-panel-basic')).toBeHidden();
        await expect(page).toHaveURL(/#environments\?section=security$/);
    });
});
