const { test, expect } = require('@playwright/test');

test('审批窗口安全显示详情、按范围提交，并支持查看完整变更', async ({ page }) => {
    await page.addInitScript(() => {
        window.approvalCalls = [];
        const approval = { id: 'a', sessionKey: 'pet-alice', policyVersion: 'v1', operationKind: 'PROCESS_EXECUTION',
            risk: 'HIGH', command: '<img src=x onerror=alert(1)>', canonicalPaths: ['/workspace/a'],
            sessionScopeAllowed: false, turnScopeAllowed: true, inlineDiff: '- old\n+ new', fullDiffAvailable: true };
        window.petApproval = {
            state: async () => ({ approvals: [approval] }), onState() {},
            resolve: async (payload) => { window.approvalCalls.push(payload); return { ok: false, error: { message: '审批状态已变化' } }; },
            diff: async () => ({ ok: true, content: '完整变更内容' }),
        };
    });
    await page.goto('/pet-shell/approval.html');
    await expect(page.getByText('<img src=x onerror=alert(1)>')).toBeVisible();
    await expect(page.locator('main img')).toHaveCount(0);
    await expect(page.getByText('高风险')).toBeVisible();
    await expect(page.getByRole('button', { name: '允许当前会话' })).toHaveCount(0);
    await page.getByRole('button', { name: '查看完整变更' }).click();
    await expect(page.getByText('完整变更内容')).toBeVisible();
    await page.getByRole('button', { name: '本轮允许' }).click();
    await expect(page.getByRole('alert')).toHaveText('审批状态已变化');
    expect(await page.evaluate(() => window.approvalCalls)).toEqual([{ id: 'a', approved: true, scope: 'TURN_DELEGATED', policyVersion: 'v1' }]);
});
