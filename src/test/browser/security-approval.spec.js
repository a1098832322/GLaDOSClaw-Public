const { test, expect } = require('@playwright/test');
const { installApiFixtures } = require('./support/console-api-fixtures');

async function bootWithApproval(page, width, options = {}) {
    const desktopHeights = { 1920: 1080, 2560: 1440, 3840: 2160 };
    await page.setViewportSize({
        width,
        height: options.height || (width < 500 ? 812 : (desktopHeights[width] || 900))
    });
    await page.addInitScript(() => {
        localStorage.setItem('glados_appearance', JSON.stringify({ version: 2, colorScheme: 'light', minimalAppearance: false }));
        localStorage.removeItem('glados_theme');
    });
    await installApiFixtures(page, {
        '/api/security/approvals': {
            approvals: [{
                id: 'approval-long-1',
                permission: 'OPERATION',
                sessionKey: 'web:alice:' + 'session-'.repeat(30),
                justification: '修改项目配置以完成当前任务，不包含网络访问。',
                command: 'node -e ' + 'x'.repeat(1800),
                operationKind: 'FILE_EDIT',
                canonicalPaths: ['/workspace/' + 'deep/'.repeat(20) + 'settings.json'],
                requiredCapabilities: ['read', 'write'],
                risk: 'NORMAL',
                expiresAt: Date.now() + 600000,
                policyVersion: 'approval-policy-v3',
                sandboxAvailable: true,
                reasonDetail: '命中命令审批规则：系统提权需审批',
                matchedRules: [{ ruleId: 'rule-system-elevation', ruleName: '系统提权需审批', matchedText: 'sudo reboot' }],
                auditAi: {
                    decision: 'REQUIRE_HUMAN',
                    riskLevel: 'HIGH',
                    summary: '命令会重启系统，需要人工确认',
                    model: 'audit-model-1',
                    errorCode: 'AUDIT_UNAVAILABLE',
                    reasonCodes: ['RULE_MATCH'],
                    matchedRisks: ['系统重启'],
                    uncertainties: []
                },
                wouldNotGrant: ['宿主完整访问', '其他项目或未列明路径'],
                inlineDiff: '+ ' + '内容'.repeat(800),
                diffFileCount: 1,
                diffAddedLines: 4,
                diffRemovedLines: 2,
                diffSha256: 'a'.repeat(64),
                fullDiffAvailable: true,
                turnScopeAllowed: options.includeDelegated === true
            }]
        }
    });
    await page.goto('/');
    await expect(page.locator('#chatInput')).toBeVisible();
    await expect(page.locator('#modal[data-modal-kind="security-approval"]')).toBeVisible();
}

test.describe('授权审批卡', () => {
    test('多个待审批卡片按内容取高、互不重叠，超出时由列表滚动', async ({ page }) => {
        // 回归：flex 压缩（min-height:0 / flex-basis 0）曾让每张卡被压到不足内容高度，
        // 内容溢出并叠到相邻卡上（截图表现为文字互相覆盖）。
        const makeApproval = (index) => ({
            id: 'approval-multi-' + index,
            permission: 'OPERATION',
            sessionKey: 'subagent:subagent-20260920-' + index,
            justification: '修改项目配置以完成当前任务。',
            command: 'node -e ' + 'y'.repeat(400),
            operationKind: 'PROCESS_EXECUTION',
            canonicalPaths: ['/workspace/project-' + index + '/settings.json'],
            requiredCapabilities: ['read', 'execute'],
            risk: 'NORMAL',
            expiresAt: Date.now() + 600000,
            policyVersion: 'approval-policy-v3',
            sandboxAvailable: true,
            reasonDetail: '命中命令审批规则：系统提权需审批（卡片 ' + index + '）',
            approvalPaused: index > 0,
            matchedRules: [{ ruleId: 'rule-system-elevation', ruleName: '系统提权需审批', matchedText: 'sudo reboot' }],
            wouldNotGrant: ['宿主完整访问', '其他项目或未列明路径'],
            inlineDiff: '+ 变更行'.repeat(400),
            diffFileCount: 2,
            diffAddedLines: 8,
            diffRemovedLines: 1,
            diffSha256: 'b'.repeat(64),
            fullDiffAvailable: true
        });
        await installApiFixtures(page, {
            '/api/security/approvals': { approvals: [1, 2, 3].map(makeApproval) }
        });
        await page.setViewportSize({ width: 1440, height: 900 });
        await page.addInitScript(() => {
            localStorage.setItem('glados_appearance', JSON.stringify({ version: 2, colorScheme: 'light', minimalAppearance: false }));
            localStorage.removeItem('glados_theme');
        });
        await page.goto('/');
        await expect(page.locator('#modal[data-modal-kind="security-approval"]')).toBeVisible();
        await expect(page.locator('.security-approval-modal-list .security-approval-item')).toHaveCount(3);

        const metrics = await page.evaluate(() => {
            const items = [...document.querySelectorAll('.security-approval-modal-list .security-approval-item')];
            const boxes = items.map(item => item.getBoundingClientRect());
            // 区间相交：两张卡的纵向区间不允许有重叠（堆叠顺序正确时前一张的 bottom <= 后一张的 top）。
            const overlaps = boxes.some((box, index) => boxes.some((other, otherIndex) => {
                if (otherIndex <= index) return false;
                return box.top < other.bottom - 1 && other.top < box.bottom - 1;
            }));
            const list = document.querySelector('.security-approval-modal-list');
            return {
                // 每张卡的内容都完整装在自己的盒子里（没有被压缩导致内部溢出）。
                compressedCards: items.filter(item => item.scrollHeight > item.clientHeight + 1).length,
                cardBoxesOverlap: overlaps,
                listScrolls: list.scrollHeight > list.clientHeight
            };
        });
        expect(metrics.compressedCards).toBe(0);
        expect(metrics.cardBoxesOverlap).toBe(false);
        expect(metrics.listScrolls).toBe(true);

        // 最后一张卡的操作按钮必须可达：滚动列表到底部后按钮在弹窗可视区内。
        await page.locator('.security-approval-modal-list .security-approval-item').last()
            .locator('[data-approval-action="reject"]').scrollIntoViewIfNeeded();
        const lastVisible = await page.evaluate(() => {
            const list = document.querySelector('.security-approval-modal-list');
            const reject = [...list.querySelectorAll('.security-approval-item')].pop()
                .querySelector('[data-approval-action="reject"]');
            const listBox = list.getBoundingClientRect();
            const buttonBox = reject.getBoundingClientRect();
            return buttonBox.top >= listBox.top - 1 && buttonBox.bottom <= listBox.bottom + 1;
        });
        expect(lastVisible).toBe(true);
    });

    test('摘要优先，技术详情折叠且理由与操作文本安全转义', async ({ page }) => {
        await bootWithApproval(page, 1440);
        const panel = page.locator('#modal[data-modal-kind="security-approval"]');
        await expect(panel.locator('.security-approval-reason')).toContainText('命中命令审批规则');
        await expect(panel.locator('.security-approval-audit')).toContainText('无法确定，需人工判断');
        await expect(panel.locator('.security-approval-audit')).toContainText('已转人工审批');
        await expect(panel.locator('.security-approval-audit')).toContainText('模型不可用');
        await expect(panel.locator('.security-approval-scope-note').first()).toContainText('系统提权需审批');
        await expect(panel.locator('.security-approval-details')).not.toHaveAttribute('open', '');
        await expect(panel.locator('.security-approval-actions button')).toHaveCount(3);
        const metrics = await page.evaluate(() => ({
            pageOverflow: document.documentElement.scrollWidth - document.documentElement.clientWidth,
            panelOverflow: document.querySelector('#modal[data-modal-kind="security-approval"] .modal-content').scrollWidth - document.querySelector('#modal[data-modal-kind="security-approval"] .modal-content').clientWidth,
            commandVisible: getComputedStyle(document.querySelector('.security-approval-command')).display
        }));
        expect(metrics.pageOverflow).toBeLessThanOrEqual(1);
        expect(metrics.panelOverflow).toBeLessThanOrEqual(1);
        expect(metrics.commandVisible).toBe('block');
        await panel.locator('.security-approval-details > summary').click();
        await expect(panel.locator('.security-approval-diff')).toBeVisible();
        await expect(panel.locator('.security-approval-command code')).toContainText('node -e');
    });

    test('沙箱提示只用于进程操作，并按范围验证状态匹配审批模式', async ({ page }) => {
        await page.setViewportSize({ width: 1440, height: 900 });
        await page.addInitScript(() => {
            localStorage.setItem('glados_appearance', JSON.stringify({ version: 2, colorScheme: 'light', minimalAppearance: false }));
            localStorage.removeItem('glados_theme');
        });
        const makeApproval = (id, operationKind, overrides = {}) => ({
            id,
            permission: 'OPERATION',
            sessionKey: 'web:security-' + id,
            justification: '验证审批卡的操作范围提示。',
            command: operationKind === 'PROCESS_EXECUTION' ? 'echo ' + id : '',
            operationKind,
            canonicalPaths: ['/workspace/' + id + '.txt'],
            requiredCapabilities: operationKind === 'PROCESS_EXECUTION' ? ['execute'] : ['write'],
            risk: 'NORMAL',
            expiresAt: Date.now() + 600000,
            policyVersion: 'approval-policy-v3',
            sandboxAvailable: false,
            scopeUnverifiable: false,
            reasonDetail: '当前审批模式需要确认。',
            ...overrides
        });
        await installApiFixtures(page, {
            '/api/security/approvals': {
                approvals: [
                    makeApproval('file-edit', 'FILE_EDIT'),
                    makeApproval('process-safe-scope', 'PROCESS_EXECUTION'),
                    makeApproval('process-unknown-scope', 'PROCESS_EXECUTION', { scopeUnverifiable: true }),
                    makeApproval('process-sandboxed', 'PROCESS_EXECUTION', { sandboxAvailable: true })
                ]
            }
        });
        await page.goto('/');
        await expect(page.locator('#modal[data-modal-kind="security-approval"]')).toBeVisible();

        const fileCard = page.locator('[data-approval-id="file-edit"]');
        const safeProcessCard = page.locator('[data-approval-id="process-safe-scope"]');
        const unknownProcessCard = page.locator('[data-approval-id="process-unknown-scope"]');
        const sandboxedProcessCard = page.locator('[data-approval-id="process-sandboxed"]');
        await expect(fileCard.locator('.security-approval-technical'))
            .toHaveText('策略approval-policy-v3');
        await expect(safeProcessCard.locator('.security-approval-technical'))
            .toHaveText('策略approval-policy-v3');
        await expect(unknownProcessCard.locator('.security-approval-technical'))
            .toContainText('命令影响范围需按当前审批模式确认');
        await expect(sandboxedProcessCard.locator('.security-approval-technical'))
            .toHaveText('策略approval-policy-v3');
        await expect(page.locator('body')).not.toContainText('系统沙箱');
        await expect(page.locator('body')).not.toContainText('未使用系统沙箱');
        await expect(page.locator('body')).not.toContainText('沙箱不可用，命令不会自动放行');
    });

    test('主对话输入框上方展示安全审计 AI 状态并反映正在审核', async ({ page }) => {
        await page.setViewportSize({ width: 1440, height: 900 });
        await page.addInitScript(() => {
            localStorage.setItem('glados_appearance', JSON.stringify({ version: 2, colorScheme: 'light', minimalAppearance: false }));
            localStorage.removeItem('glados_theme');
        });
        await installApiFixtures(page, {
            '/api/config/agent': {
                workspace: '/workspace',
                security: {
                    approvalMode: 'AUTO',
                    fileAccess: 'WORKSPACE_ONLY',
                    auditAi: { enabled: true, model: 'gpt-4o' }
                }
            },
            '/api/security/approvals': {
                approvals: [],
                auditing: [{ toolId: 'exec', command: 'npm test', startedAt: Date.now() }]
            }
        });
        await page.goto('/');
        const status = page.locator('#securityAuditStatus');
        await expect(status).toBeVisible();
        await expect(status).toContainText('正在审核');
        // 横幅展示正在审核的真实命令（来自 /api/security/approvals 的 auditing 列表）。
        await expect(status).toContainText('npm test');
        // 稳态说明收进工具栏"审计"入口，横幅只承载审核动态。
        await expect(page.locator('#chatAuditTriggerText')).toContainText('审计：审核中');
        const geometry = await page.evaluate(() => {
            const statusBox = document.getElementById('securityAuditStatus').getBoundingClientRect();
            const inputBox = document.getElementById('chatInput').getBoundingClientRect();
            return { statusBottom: statusBox.bottom, inputTop: inputBox.top };
        });
        expect(geometry.statusBottom).toBeLessThanOrEqual(geometry.inputTop + 1);
    });

    test('授权顶部提示与下方审批容器保持同宽', async ({ page }) => {
        for (const viewport of [
            { width: 1440, height: 1000 },
            { width: 375, height: 812 }
        ]) {
            await bootWithApproval(page, viewport.width, { height: viewport.height });
            const metrics = await page.evaluate(() => {
                const modal = document.querySelector('#modal[data-modal-kind="security-approval"] .security-approval-modal-content');
                const intro = modal?.querySelector('.security-approval-modal-intro');
                const list = modal?.querySelector('.security-approval-modal-list');
                const modalBox = modal?.getBoundingClientRect();
                const introBox = intro?.getBoundingClientRect();
                const listBox = list?.getBoundingClientRect();
                return {
                    introLeft: introBox?.left,
                    introRight: introBox?.right,
                    listLeft: listBox?.left,
                    listRight: listBox?.right,
                    modalWidth: modalBox?.width,
                    pageOverflow: document.documentElement.scrollWidth - document.documentElement.clientWidth,
                    modalRight: modalBox?.right
                };
            });
            expect(Math.abs(metrics.introLeft - metrics.listLeft)).toBeLessThanOrEqual(1);
            expect(Math.abs(metrics.introRight - metrics.listRight)).toBeLessThanOrEqual(1);
            if (viewport.width >= 769) {
                expect(metrics.modalWidth).toBeGreaterThanOrEqual(900);
                expect(metrics.modalWidth).toBeLessThanOrEqual(960);
            }
            expect(metrics.pageOverflow).toBeLessThanOrEqual(1);
            expect(metrics.modalRight).toBeLessThanOrEqual(viewport.width + 1);
        }
    });

    test('375px下审批卡不撑宽页面，操作按钮可触达', async ({ page }) => {
        await bootWithApproval(page, 375);
        const metrics = await page.evaluate(() => {
            const panel = document.querySelector('#modal[data-modal-kind="security-approval"] .modal-content');
            const buttons = [...panel.querySelectorAll('.security-approval-actions .btn')];
            return {
                pageOverflow: document.documentElement.scrollWidth - document.documentElement.clientWidth,
                panelRight: panel.getBoundingClientRect().right,
                viewport: window.innerWidth,
                minButtonHeight: Math.min(...buttons.map(button => button.getBoundingClientRect().height)),
                detailWidth: panel.querySelector('.security-approval-details').getBoundingClientRect().width,
                buttonTextOverflow: buttons.some(button => button.scrollWidth > button.clientWidth || button.scrollHeight > button.clientHeight)
            };
        });
        expect(metrics.pageOverflow).toBeLessThanOrEqual(1);
        expect(metrics.panelRight).toBeLessThanOrEqual(metrics.viewport + 1);
        expect(metrics.minButtonHeight).toBeGreaterThanOrEqual(44);
        expect(metrics.detailWidth).toBeLessThanOrEqual(metrics.viewport - 20);
        expect(metrics.buttonTextOverflow).toBe(false);
    });

    test('移动端展开长详情只在卡片内滚动，光标不越界且审批按钮可滚动触达', async ({ page }) => {
        await bootWithApproval(page, 375);
        const details = page.locator('.security-approval-details').first();
        await details.locator('> summary').click();
        await expect(details).toHaveAttribute('open', '');

        const metrics = await page.evaluate(() => {
            const panel = document.querySelector('#modal[data-modal-kind="security-approval"] .modal-content');
            const list = panel.querySelector('.security-approval-modal-list');
            const item = panel.querySelector('.security-approval-item');
            const details = panel.querySelector('.security-approval-details');
            const before = details.scrollTop;
            details.scrollTop = details.scrollHeight;
            return {
                scrollable: details.scrollHeight > details.clientHeight,
                scrolled: details.scrollTop > before,
                // 卡片内容不得溢出自身盒子：放开收缩后由列表滚动，而不是让按钮压在卡片边框外。
                itemOverflow: item.scrollHeight - item.clientHeight,
                listScrolls: list.scrollHeight > list.clientHeight
            };
        });
        expect(metrics.scrollable).toBe(true);
        expect(metrics.scrolled).toBe(true);
        expect(metrics.itemOverflow).toBeLessThanOrEqual(1);
        expect(metrics.listScrolls).toBe(true);

        // 决策按钮始终可达：滚到列表底部后按钮完整落在弹窗可视区内。
        await page.locator('.security-approval-actions .security-approval-reject').scrollIntoViewIfNeeded();
        const reachable = await page.evaluate(() => {
            const panel = document.querySelector('#modal[data-modal-kind="security-approval"] .modal-content');
            const actions = panel.querySelector('.security-approval-actions');
            const panelBox = panel.getBoundingClientRect();
            const actionsBox = actions.getBoundingClientRect();
            return actionsBox.top >= panelBox.top - 1 && actionsBox.bottom <= panelBox.bottom + 1
                && actionsBox.bottom <= window.innerHeight + 1;
        });
        expect(reachable).toBe(true);
    });

    test('展开的技术详情在轮询重建后保持展开且焦点不丢', async ({ page }) => {
        await bootWithApproval(page, 1440);
        const details = page.locator('.security-approval-details').first();
        await details.locator('> summary').click();
        await expect(details).toHaveAttribute('open', '');

        // 轮询周期 1.5s：跨过两个以上周期后展开状态与焦点必须保留，
        // 否则表现为"点开又被自动收回去"。
        await page.waitForTimeout(3600);
        await expect(details).toHaveAttribute('open', '');
        const focusedOnSummary = await page.evaluate(() =>
            document.activeElement instanceof HTMLElement
            && document.activeElement.tagName === 'SUMMARY');
        expect(focusedOnSummary).toBe(true);
    });

    test('1920/2K/4K桌面分辨率下最长审批按钮文案不溢出', async ({ page }, testInfo) => {
        const viewports = [
            { label: '1080p', width: 1920, height: 1080 },
            { label: '2k', width: 2560, height: 1440 },
            { label: '4k', width: 3840, height: 2160 }
        ];

        for (const viewport of viewports) {
            await bootWithApproval(page, viewport.width, {
                height: viewport.height,
                includeDelegated: true
            });
            await page.waitForTimeout(100);
            const metrics = await page.evaluate(() => {
                const modal = document.querySelector('#modal[data-modal-kind="security-approval"] .modal-content');
                const actions = modal && modal.querySelector('.security-approval-actions');
                const buttons = actions ? [...actions.querySelectorAll('.btn')] : [];
                const modalBox = modal && modal.getBoundingClientRect();
                const actionBox = actions && actions.getBoundingClientRect();
                return {
                    pageOverflow: document.documentElement.scrollWidth - document.documentElement.clientWidth,
                    modalRight: modalBox && modalBox.right,
                    viewport: window.innerWidth,
                    actionWidth: actionBox && actionBox.width,
                    buttonCount: buttons.length,
                    buttonTextOverflow: buttons.some(button =>
                        button.scrollWidth > button.clientWidth + 1
                        || button.scrollHeight > button.clientHeight + 1),
                    buttonOutsideActions: buttons.some(button => {
                        const box = button.getBoundingClientRect();
                        return box.left < actionBox.left - 1 || box.right > actionBox.right + 1
                            || box.top < actionBox.top - 1 || box.bottom > actionBox.bottom + 1;
                    })
                };
            });
            expect(metrics.pageOverflow, `${viewport.label} 页面不应横向溢出`).toBeLessThanOrEqual(1);
            expect(metrics.modalRight, `${viewport.label} 弹窗不应超出视口`).toBeLessThanOrEqual(metrics.viewport + 1);
            expect(metrics.buttonCount, `${viewport.label} 应显示最长的四个审批选项`).toBe(4);
            expect(metrics.buttonTextOverflow, `${viewport.label} 审批按钮文字不应溢出`).toBe(false);
            expect(metrics.buttonOutsideActions, `${viewport.label} 审批按钮应位于操作区内`).toBe(false);
            await page.screenshot({
                path: testInfo.outputPath(`security-approval-${viewport.label}.png`),
                fullPage: false
            });
        }
    });
});
