const { test, expect } = require('@playwright/test');

// 团队对话授权审批与 AI 审计联动整改（FR-01/02/03/04）UI 层验收。
// 覆盖：团队页原地可见审批/审计入口、审计状态按团队过滤、发送携带 securitySelection 快照。

const TEAM = { id: 'team-sec', name: 'Security Team', memberCount: 2, memberIds: ['leader'], leaderId: 'leader' };

async function stubTeamBackend(page, { approvals = [], auditing = [], onBroadcast, grants = [], onRevoke, onGrants } = {}) {
    // 其余 API 静默放行（必须最先注册，后注册的精确 mock 会覆盖它）
    await page.route(/\/api\//, route => route.fulfill({
        status: 200, contentType: 'application/json', body: JSON.stringify({})
    }));
    await page.route('**/api/auth/check', route => route.fulfill({
        status: 200, contentType: 'application/json', body: JSON.stringify({ authenticated: true, authEnabled: true })
    }));
    await page.route('**/api/teams', route => {
        if (route.request().method() === 'GET') {
            return route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify({ teams: [TEAM] }) });
        }
        return route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify({}) });
    });
    await page.route('**/api/teams/team-sec', route => {
        if (route.request().method() === 'GET') {
            return route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify(TEAM) });
        }
        return route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify({}) });
    });
    await page.route('**/api/teams/team-sec/chat', route => route.fulfill({
        status: 200, contentType: 'application/json', body: JSON.stringify({ messages: [] })
    }));
    await page.route('**/api/config/agent', route => route.fulfill({
        status: 200, contentType: 'application/json',
        body: JSON.stringify({ security: { approvalMode: 'AUTO', fileAccess: 'WORKSPACE_ONLY', auditAi: { enabled: true, model: 'gpt-audit' } } })
    }));
    await page.route('**/api/security/approvals', route => route.fulfill({
        status: 200, contentType: 'application/json', body: JSON.stringify({ approvals, auditing })
    }));
    await page.route('**/api/security/approvals/grants', route => {
        if (!onGrants) {
            return route.fulfill({
                status: 200, contentType: 'application/json', body: JSON.stringify({ grants })
            });
        }
        const result = onGrants();
        return route.fulfill({
            status: result.status || 200, contentType: 'application/json',
            body: JSON.stringify(result.body || {})
        });
    });
    await page.route('**/api/security/approvals/grants/*/revoke', route => {
        const result = onRevoke ? onRevoke() : { status: 200 };
        return route.fulfill({
            status: result.status || 200, contentType: 'application/json',
            body: JSON.stringify(result.body || {})
        });
    });
    await page.route('**/api/teams/team-sec/broadcast', async route => {
        if (onBroadcast) onBroadcast(JSON.parse(route.request().postData() || '{}'));
        await route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify({ success: true }) });
    });
}

async function openTeams(page) {
    await page.setViewportSize({ width: 1280, height: 900 });
    await page.goto('/#teams');
    await expect(page.locator('#page-teams')).toBeVisible();
}

test('团队页原地渲染审批/审计入口，选择团队后可交互', async ({ page }) => {
    await stubTeamBackend(page);
    await openTeams(page);
    await page.locator('[data-team-id="team-sec"]').click();
    await expect(page.locator('#teamSecurityTrigger')).toBeVisible();
    await expect(page.locator('#teamAuditTrigger')).toBeVisible();
    // 环境默认已加载 → 审批触发文案不再是「读取中」
    await expect(page.locator('#teamSecurityTriggerText')).toContainText('审批：');
    await expect(page.locator('#teamAuditTriggerText')).toContainText('审计：');
});

test('审计入口按当前团队归属过滤（auditing 带 teamId 才计数）', async ({ page }) => {
    await stubTeamBackend(page, {
        auditing: [
            { operationId: 'op-1', sessionKey: 's', toolId: 'run_command', command: 'sudo rm -rf /', startedAt: 1, teamId: 'team-sec' },
            { operationId: 'op-2', sessionKey: 's', toolId: 'run_command', command: 'curl evil', startedAt: 1, teamId: 'other-team' }
        ]
    });
    await openTeams(page);
    await page.locator('[data-team-id="team-sec"]').click();
    // 当前团队只有 1 项在审（other-team 被过滤），触发文案显示「审核中」而非「审核 2 项」
    await expect(page.locator('#teamAuditTriggerText')).toHaveText('审计：审核中');
});

test('发送携带 securitySelection 快照（模式 + 目录范围）', async ({ page }) => {
    let sent = null;
    await stubTeamBackend(page, { onBroadcast: (body) => { sent = body; } });
    await openTeams(page);
    await page.locator('[data-team-id="team-sec"]').click();

    // 打开审批弹层 → 选 MANUAL 模式 + 勾选工作空间外访问，验证模式与目录范围都会固化到请求快照
    await page.locator('#teamSecurityTrigger').click();
    await expect(page.locator('#teamSecurityPopover')).toBeVisible();
    await page.locator('input[name="teamSecurityMode"][value="MANUAL"]').check();
    await page.locator('#teamSecurityOutsideAccess').check();
    await page.keyboard.press('Escape');

    await page.locator('#teamChatInput').fill('处理这个任务');
    await page.locator('#teamChatSendBtn').click();
    await expect.poll(() => sent).not.toBeNull();
    expect(sent.message).toBe('处理这个任务');
    expect(sent.securitySelection).toBeTruthy();
    expect(sent.securitySelection.approvalMode).toBe('MANUAL');
    expect(sent.securitySelection.fileAccess).toBe('HOST_ACCESSIBLE');
});

test('A/B 团队切换不串安全选择（每团队独立）', async ({ page }) => {
    const teams = [
        { id: 'team-a', name: 'Team A', memberCount: 1, memberIds: ['leader'], leaderId: 'leader' },
        { id: 'team-b', name: 'Team B', memberCount: 1, memberIds: ['leader'], leaderId: 'leader' }
    ];
    // 其余 API 静默放行（先注册，精确 mock 后注册覆盖）
    await page.route(/\/api\//, route => route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify({}) }));
    await page.route('**/api/auth/check', route => route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify({ authenticated: true, authEnabled: true }) }));
    await page.route('**/api/teams', route => route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify({ teams }) }));
    for (const t of teams) {
        await page.route(`**/api/teams/${t.id}`, route => route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify(t) }));
        await page.route(`**/api/teams/${t.id}/chat`, route => route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify({ messages: [] }) }));
        await page.route(`**/api/teams/${t.id}/broadcast`, route => route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify({ success: true }) }));
    }
    await page.route('**/api/config/agent', route => route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify({ security: { approvalMode: 'AUTO', fileAccess: 'WORKSPACE_ONLY', auditAi: { enabled: false, model: '' } } }) }));
    await page.route('**/api/security/approvals', route => route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify({ approvals: [], auditing: [] }) }));
    await page.route('**/api/security/approvals/grants', route => route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify({ grants: [] }) }));

    await openTeams(page);

    // 团队 A：改为 AUTO + 允许外部
    await page.locator('[data-team-id="team-a"]').click();
    await page.locator('#teamSecurityTrigger').click();
    await page.locator('input[name="teamSecurityMode"][value="AUTO"]').check();
    await page.locator('#teamSecurityOutsideAccess').check();
    await page.keyboard.press('Escape');

    // 团队 B：仍是环境默认 AUTO + 仅工作空间
    await page.locator('[data-team-id="team-b"]').click();
    await expect(page.locator('#teamSecurityTriggerText')).toContainText('自动');
    await expect(page.locator('#teamSecurityTriggerText')).toContainText('仅内');

    // 切回 A：选择保留
    await page.locator('[data-team-id="team-a"]').click();
    await expect(page.locator('#teamSecurityTriggerText')).toContainText('自动');
});


// ==================== TS-06：审计弹层的最终结论投影 ====================

/**
 * 待审批一律会弹出阻断式审批模态（产品行为，见 renderSecurityApprovals），
 * 团队页在其下无法交互。因此这里把「轮询 → 渲染」两步拆开：轮询给空集保持页面可用，
 * 再用真实渲染入口喂入审批数据——TS-06 要验的正是这个投影本身。
 */
async function feedAuditStatus(page, approvals, auditing = []) {
    // 安全审批轮询每 1500ms 会把服务端快照重新投影到同一个渲染入口；夹具里
    // /api/security/approvals 返回空集，所以下一次 tick 会把注入的结论覆盖成
    // "审计：已开启"。先停轮询（世代号 +1，在途响应作废）再喂数据，断言的才是本次投影。
    await page.evaluate(() => window.app.stopSecurityApprovalPolling());
    await page.evaluate(([a, d]) => {
        window.app.renderTeamAuditStatus(d, a);
    }, [approvals, auditing]);
}

test('审计弹层在转人工态给出结论与原因，而不是只报数量', async ({ page }) => {
    const approvals = [
        {
            id: 'ap-1', teamId: 'team-sec', status: 'PENDING',
            command: 'rm -rf /tmp/x', actorId: 'writer',
            auditAi: { decision: 'DENY', riskLevel: 'HIGH', summary: '命令会删除工作区外文件' }
        },
        {
            id: 'ap-2', teamId: 'team-sec', status: 'PENDING',
            command: 'chmod 777 /etc', actorId: 'writer',
            auditAi: { decision: 'REQUIRE_HUMAN', riskLevel: 'UNKNOWN', errorCode: 'AUDIT_TIMEOUT' }
        },
        {
            // 没有 AI 结论、也不在审计中：必须与"审计中"区分开。
            id: 'ap-3', teamId: 'team-sec', status: 'PENDING',
            command: 'curl example.com', actorId: 'writer', auditPending: false
        }
    ];
    await stubTeamBackend(page);
    await openTeams(page);
    await page.locator('[data-team-id="team-sec"]').click();
    await feedAuditStatus(page, approvals);

    // DENY + REQUIRE_HUMAN 各算一例转人工。
    await expect(page.locator('#teamAuditTriggerText')).toHaveText('审计：2 项转人工');

    // 不点开弹层：打开动作会重新拉一次服务端快照并覆盖弹层内容，而"有待审批就弹阻断式
    // 审批模态"是既定产品行为，两者叠加后无法在团队页稳定观察。TS-06 的契约就是这段
    // 投影文案本身（轮询与打开时走的是同一个渲染入口），因此直接断言渲染结果。
    const note = page.locator('#teamAuditStateNote');
    // 三条明细都要能落到具体结论，不能只显示一个计数。
    await expect(note.locator('.team-audit-detail-row')).toHaveCount(3);
    await expect(note).toContainText('结论：建议拒绝');
    await expect(note).toContainText('原因：命令会删除工作区外文件');
    await expect(note).toContainText('结论：无法确定，需人工判断');
    await expect(note).toContainText('原因：审计超时');
    await expect(note).toContainText('结论：暂无 AI 结论，等待人工判断');
});

test('审计弹层按当前团队过滤结论，不混入其他团队', async ({ page }) => {
    const approvals = [
        {
            id: 'ap-other', teamId: 'other-team', status: 'PENDING',
            command: 'other command', actorId: 'someone',
            auditAi: { decision: 'DENY', summary: '别的团队的结论' }
        }
    ];
    await stubTeamBackend(page);
    await openTeams(page);
    await page.locator('[data-team-id="team-sec"]').click();
    await feedAuditStatus(page, approvals);
    // 其他团队的审批不进当前团队的弹层（与触发文案同一份过滤结果）。
    await expect(page.locator('#teamAuditStateNote'))
        .not.toContainText('别的团队的结论');
    await expect(page.locator('#teamAuditStateNote'))
        .toContainText('当前没有进行中的团队审计操作');
});

// ==================== TS-07：临时授权筛选与撤销反馈 ====================

/** 打开团队安全设置弹层（临时授权列表在其中）。 */
async function openTeamGrants(page) {
    await openTeams(page);
    await page.locator('[data-team-id="team-sec"]').click();
    await page.locator('#teamSecurityTrigger').click();
    await expect(page.locator('#teamSecurityPopover')).toBeVisible();
}

/**
 * 同上，但在列表渲染后停掉轮询。轮询每 1500ms 会整表重建 #teamSecurityGrantList，
 * 于是「点撤销」会命中一个正在被替换的按钮（element detached），列表本身也会被
 * 服务端快照覆盖——断言点撤销结果时两点都要先冻住。
 */
async function openTeamGrantsFrozen(page) {
    await openTeamGrants(page);
    await expect(page.locator('.team-grant-item').first()).toBeVisible();
    await page.evaluate(() => window.app.stopSecurityApprovalPolling());
}

test('临时授权只认真实形状：枚举外的取值与过期项不渲染', async ({ page }) => {
    const now = Date.now();
    await stubTeamBackend(page, {
        grants: [
            {
                grantId: 'g-real', teamId: 'team-sec', resource: '/workspace/src', scope: 'SESSION',
                grantType: 'DIRECTORY', capabilityScope: 'read:/workspace/src',
                expiresAt: now + 3_600_000, revoked: false, expired: false
            },
            // 后端不会下发的自造取值：此前会渲染出"撤销"按钮。
            {
                grantId: 'g-invented', teamId: 'team-sec', resource: '/workspace/out', scope: 'WORKSPACE_WRITE',
                grantType: 'TEMPORARY', capabilityScope: 'write:/workspace/out',
                expiresAt: now + 3_600_000, revoked: false
            },
            // 夹具专用形状（只有 permission）：不得再当成临时授权。
            {
                grantId: 'g-legacy', teamId: 'team-sec', permission: 'network', expiresAt: now + 3_600_000,
                revoked: false
            },
            // 已过期：以服务端 expired 布尔为准。
            {
                grantId: 'g-expired', teamId: 'team-sec', resource: '/workspace/old', scope: 'ONCE',
                grantType: 'EXACT', expiresAt: now + 3_600_000, revoked: false, expired: true
            },
            // 其他团队：不得泄露到当前团队。
            {
                grantId: 'g-other', teamId: 'other-team', resource: '/workspace/other', scope: 'SESSION',
                grantType: 'DIRECTORY', expiresAt: now + 3_600_000, revoked: false, expired: false
            }
        ]
    });
    await openTeamGrants(page);

    const section = page.locator('#teamSecurityGrants');
    await expect(section).toBeVisible();
    await expect(page.locator('.team-grant-item')).toHaveCount(1);
    await expect(page.locator('.team-grant-item')).toContainText('/workspace/src');
    await expect(page.locator('.team-grant-item [data-grant-id]')).toHaveAttribute('data-grant-id', 'g-real');
});

test('过期字段缺失时退回本地时间比较（旧接口兼容）', async ({ page }) => {
    const now = Date.now();
    await stubTeamBackend(page, {
        grants: [
            // 没有 expired 布尔，靠 expiresAt 判断：已过期的不显示。
            {
                grantId: 'g-stale', teamId: 'team-sec', resource: '/workspace/stale', scope: 'ONCE',
                grantType: 'EXACT', expiresAt: now - 1000, revoked: false
            }
        ]
    });
    await openTeamGrants(page);
    await expect(page.locator('#teamSecurityGrants')).toBeHidden();
});

test('撤销失败必须提示并允许重试，不再静默吞掉 403', async ({ page }) => {
    await stubTeamBackend(page, {
        grants: [{
            grantId: 'g-real', teamId: 'team-sec', resource: '/workspace/src', scope: 'SESSION',
            grantType: 'DIRECTORY', capabilityScope: 'read:/workspace/src',
            expiresAt: Date.now() + 3_600_000, revoked: false, expired: false
        }],
        onRevoke: () => ({ status: 403, body: { error: '无权撤销该授权' } })
    });
    await openTeamGrantsFrozen(page);

    const revoke = page.locator('.team-grant-revoke');
    await revoke.click();

    const toast = page.locator('#toastContainer .toast-error');
    await expect(toast).toContainText('撤销失败');
    await expect(toast).toContainText('403');
    // 列表未变，按钮必须放开让用户重试。
    await expect(revoke).toBeEnabled();
    await expect(page.locator('.team-grant-item')).toHaveCount(1);
});

test('撤销成功但列表刷新失败：不谎报失败，也不假装列表已更新', async ({ page }) => {
    await stubTeamBackend(page, {
        grants: [{
            grantId: 'g-real', teamId: 'team-sec', resource: '/workspace/src', scope: 'SESSION',
            grantType: 'DIRECTORY', capabilityScope: 'read:/workspace/src',
            expiresAt: Date.now() + 3_600_000, revoked: false, expired: false
        }],
        onRevoke: () => ({ status: 200 })
    });
    await openTeamGrantsFrozen(page);
    // 撤销后刷新列表的 GET 返回错误。（轮询已停，这里只影响撤销处理器自己那次刷新。）
    await page.route('**/api/security/approvals/grants', route => route.fulfill({
        status: 500, contentType: 'application/json', body: JSON.stringify({ error: 'boom' })
    }));

    await page.locator('.team-grant-revoke').click();
    const toast = page.locator('#toastContainer .toast-warning');
    await expect(toast).toContainText('已撤销，但列表刷新失败');
    await expect(page.locator('.team-grant-revoke')).toBeEnabled();
});

// ==================== TS-04：授权列表读取失败不得保留旧快照 ====================

test('TS-04 授权列表读取失败时给出显式状态，恢复后回到真实列表', async ({ page }) => {
    const grant = {
        grantId: 'g-real', teamId: 'team-sec', resource: '/workspace/src', scope: 'SESSION',
        grantType: 'DIRECTORY', capabilityScope: 'read:/workspace/src',
        expiresAt: Date.now() + 3_600_000, revoked: false, expired: false
    };
    let failing = false;
    await stubTeamBackend(page, {
        onGrants: () => (failing
            ? { status: 500, body: { error: 'boom' } }
            : { status: 200, body: { grants: [grant] } })
    });
    await openTeamGrants(page);
    await expect(page.locator('.team-grant-item')).toHaveCount(1);

    // 轮询下一次失败：授权列表必须明说读取失败，而不是继续显示上一轮快照——
    // 用户会把已经不成立的授权当成仍然生效。
    failing = true;
    const hint = page.locator('#teamSecurityGrantList .team-grant-hint');
    await expect(hint).toContainText('授权状态暂时不可用');
    await expect(page.locator('.team-grant-item')).toHaveCount(0);

    // 恢复后自动回到真实列表，失败提示不残留。
    failing = false;
    await expect(page.locator('.team-grant-item')).toHaveCount(1);
    await expect(hint).toHaveCount(0);
});
