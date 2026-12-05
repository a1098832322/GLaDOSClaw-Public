const { test, expect } = require('@playwright/test');
const { installApiFixtures } = require('./support/console-api-fixtures');

/**
 * N-17：设置页临时授权聚合面板——只读包/执行包分列、单项与全部撤销，
 * 与聊天授权条共用同一撤销端点。
 */

const ACTIVE_GRANTS = [
    {
        grantId: 'grant-read-1', actor: 'alice', sessionKey: 'web:alice',
        resource: '/workspace/src', actions: ['read'], scope: 'SESSION', grantType: 'DIRECTORY',
        capabilityScope: 'read:/workspace/src', expiresAt: Date.now() + 3_600_000, revoked: false
    },
    {
        grantId: 'grant-exec-1', actor: 'alice', sessionKey: 'web:alice',
        resource: 'mvn test', actions: ['read', 'write', 'exec'], scope: 'TURN_DELEGATED',
        grantType: 'COMMAND', capabilityScope: 'exec:mvn test', expiresAt: Date.now() + 3_600_000, revoked: false
    },
    {
        // 已撤销/已过期：不得出现在生效列表，也不得被"撤销全部"重复处理。
        grantId: 'grant-stale-1', actor: 'alice', sessionKey: 'web:alice',
        resource: 'stale', actions: ['read'], scope: 'ONCE', grantType: 'DIRECTORY',
        capabilityScope: 'read:stale', expiresAt: Date.now() - 1_000, revoked: false
    },
    {
        grantId: 'grant-revoked-1', actor: 'alice', sessionKey: 'web:alice',
        resource: 'revoked', actions: ['read'], scope: 'ONCE', grantType: 'DIRECTORY',
        capabilityScope: 'read:revoked', expiresAt: Date.now() + 3_600_000, revoked: true
    }
];

async function openGrantsPanel(page, grants) {
    await page.addInitScript(() => {
        localStorage.setItem('glados_appearance', JSON.stringify({ version: 2, colorScheme: 'light', minimalAppearance: false }));
        localStorage.removeItem('glados_theme');
    });
    await installApiFixtures(page, {
        '/api/security/approvals': { approvals: [], auditing: [] },
        '/api/security/approvals/grants': { grants }
    });
    await page.goto('/');
    await page.evaluate(() => { window.location.hash = '#environments'; });
    await page.locator('#environment-tab-security').click();
    await page.locator('#securityGrantsDetails > summary').click();
    await expect(page.locator('#securityGrantsList')).toBeVisible();
}

test('设置页授权聚合按只读包与执行包分列，仅列出生效授权', async ({ page }) => {
    await openGrantsPanel(page, ACTIVE_GRANTS);

    const list = page.locator('#securityGrantsList');
    // 只读包：只有 grant-read-1（actions 全为 read）。
    const readGroup = list.locator('.security-grants-group', { hasText: '只读包' });
    await expect(readGroup.locator('[data-grant-id]')).toHaveCount(1);
    await expect(readGroup).toContainText('/workspace/src');
    await expect(readGroup).toContainText('只覆盖读取动作');

    // 执行包：grant-exec-1（含 write/exec），scope=TURN_DELEGATED → "本轮委托"。
    const execGroup = list.locator('.security-grants-group', { hasText: '执行包' });
    await expect(execGroup.locator('[data-grant-id]')).toHaveCount(1);
    await expect(execGroup).toContainText('mvn test');
    await expect(execGroup).toContainText('本轮委托');

    // 过期与已撤销授权不出现在生效列表。
    await expect(list).not.toContainText('stale');
    await expect(list).not.toContainText('revoked');
    await expect(page.locator('#securityGrantsHint')).toContainText('当前生效授权：2 条');
});

test('单项撤销调用同一撤销端点并刷新列表', async ({ page }) => {
    await openGrantsPanel(page, ACTIVE_GRANTS);
    const revoked = [];
    await page.route('**/api/security/approvals/grants/*/revoke', async route => {
        revoked.push(route.request().url());
        await route.fulfill({ status: 200, contentType: 'application/json', body: '{"success":true}' });
    });
    // 撤销后服务端返回的生效列表只剩执行包。
    await page.route('**/api/security/approvals/grants', route => route.fulfill({
        status: 200, contentType: 'application/json',
        body: JSON.stringify({ grants: ACTIVE_GRANTS })
    }));

    const readGroup = page.locator('#securityGrantsList .security-grants-group', { hasText: '只读包' });
    await readGroup.locator('[data-revoke-grant]').click();
    await expect.poll(() => revoked.length).toBe(1);
    expect(revoked[0]).toContain('grant-read-1');
});

test('撤销全部需确认，逐条调用撤销端点且跳过无效项', async ({ page }) => {
    await openGrantsPanel(page, ACTIVE_GRANTS);
    const revoked = [];
    await page.route('**/api/security/approvals/grants/*/revoke', async route => {
        revoked.push(route.request().url());
        await route.fulfill({ status: 200, contentType: 'application/json', body: '{"success":true}' });
    });

    await page.locator('#securityGrantsRevokeAllBtn').click();
    const modal = page.locator('#modal');
    await expect(modal).toBeVisible();
    await expect(modal).toContainText('撤销全部 2 条生效授权');
    await page.locator('#modalConfirm').click();

    await expect.poll(() => revoked.length).toBe(2);
    expect(revoked.join(' ')).toContain('grant-read-1');
    expect(revoked.join(' ')).toContain('grant-exec-1');
    // 过期/已撤销项不得被重复撤销。
    expect(revoked.join(' ')).not.toContain('grant-stale-1');
    expect(revoked.join(' ')).not.toContain('grant-revoked-1');
});

test('无生效授权时给出明确空状态而非空白面板', async ({ page }) => {
    await openGrantsPanel(page, [ACTIVE_GRANTS[2], ACTIVE_GRANTS[3]]);
    await expect(page.locator('#securityGrantsList')).toContainText('当前没有生效的临时授权');
    await expect(page.locator('#securityGrantsHint')).toContainText('当前没有生效的临时授权');
});
