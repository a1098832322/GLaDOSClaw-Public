const { test, expect } = require('@playwright/test');

// 需求 §5.2 L2 / §5.3 / §8.3.4 / §11：记忆自动化的可见性、档位选择与影子模式说明。
// 覆盖：影子模式必须明说"不写入"、档位切换只发档位名、按需评估、撤销晋升入口、
// 键盘可达与"状态不只依赖颜色"。

function memoryStatus(overrides = {}) {
    return Object.assign({
        stats: { structured_entries: 12, topics_count: 2, promotion_candidates: 1 },
        dreaming: {
            lastRunStatus: 'completed', lastRunMessage: '',
            diaryFile: '/tmp/workspace/DREAMS.md',
            metrics: { opsApplied: 3, rewriteRejections: 1, promotions: 2, appendFallbackEntries: 0 }
        },
        schedule: {
            enabled: true, frequency: '0 3 * * *', nextRunAtMs: 1789000000000,
            lastRunAtMs: 1788900000000, lastRunStatus: 'completed', lastRunMessage: '',
            sweepInFlight: false, schedulingState: 'scheduled', phase: { deep: 'completed' }
        },
        excludedSessions: {}, capabilities: { backfill: true, reset: true, clearGrounded: true },
        optimization: { enabled: true, autoApplyOptimization: false, pendingSuggestions: 0, activeOptimization: false, note: '' }
    }, overrides);
}

function automationPayload(overrides = {}) {
    return Object.assign({
        mode: 'shadow',
        tier: 'conservative',
        shadowEnabled: true,
        writesMemory: false,
        strategyVersion: '3ff6852f3083',
        thresholds: {
            minScore: 0.75, minRecallCount: 3, minUniqueQueries: 2, minStabilityDays: 3,
            maxPromotionsPerRun: 5, maxPromotionsPerDay: 20, maxContentChars: 500
        },
        availableTiers: ['conservative', 'balanced', 'eager'],
        summary: { total: 1, wouldPromote: 1, keepObserving: 0, needsConfirmation: 0, blocked: 0 },
        recentDecisions: [{
            entryId: 'm-9', decision: 'WOULD_PROMOTE', reason: 'meets_automation_policy',
            score: 0.83, contentPreview: '用户偏好：需求文档先看重点', contentChars: 12,
            recordedAt: '2026-09-27T21:00:00Z', operator: 'auto:shadow',
            strategyVersion: '3ff6852f3083', rollbackStatus: 'not_applicable'
        }]
    }, overrides);
}

function libraryPayload(overrides = {}) {
    return Object.assign({
        type: 'long_term',
        counts: { short_term: 1, long_term: 2, archived: 0 },
        items: [
            {
                id: 'm-long-1', content: '用户偏好：需求文档先看重点', importance: 0.9, score: 0.82,
                recallCount: 5, uniqueQueries: 3, origin: 'AGENT', source: 'session_summary',
                promoted: true, userConfirmed: false, rejected: false,
                createdAt: '2026-09-25T10:00:00Z', lastRecalledAt: '2026-09-25T12:00:00Z', tags: []
            }
        ]
    }, overrides);
}

function mockBackend(overrides = {}) {
    const memory = overrides.memory || memoryStatus();
    const automation = overrides.automation || automationPayload();
    const library = overrides.library || libraryPayload();
    return [
        {
            pattern: '**/api/auth/check',
            handler: route => route.fulfill({
                status: 200, contentType: 'application/json',
                body: JSON.stringify({ authenticated: true, authEnabled: false })
            })
        },
        {
            pattern: '**/api/memory/automation/shadow/evaluate',
            handler: route => route.fulfill({
                status: 200, contentType: 'application/json',
                body: JSON.stringify(Object.assign({}, automation, {
                    summary: { evaluated: 4, wouldPromote: 1, keepObserving: 2, needsConfirmation: 1, blocked: 0 }
                }))
            })
        },
        {
            pattern: '**/api/memory/automation/tier',
            handler: route => route.fulfill({
                status: 200, contentType: 'application/json',
                body: JSON.stringify(Object.assign({}, automation, { tier: 'balanced' }))
            })
        },
        {
            pattern: '**/api/memory/automation**',
            handler: route => route.fulfill({
                status: 200, contentType: 'application/json', body: JSON.stringify(automation)
            })
        },
        {
            pattern: '**/api/memory/library**',
            handler: route => route.fulfill({
                status: 200, contentType: 'application/json', body: JSON.stringify(library)
            })
        },
        {
            pattern: '**/api/memory/review-summary',
            handler: route => route.fulfill({
                status: 200, contentType: 'application/json',
                body: JSON.stringify({ counts: { memory: 2, prompt: 1, tool: 3, toolApproved: 2, total: 6 } })
            })
        },
        {
            pattern: '**/api/memory/review-items**',
            handler: route => route.fulfill({
                status: 200, contentType: 'application/json',
                body: JSON.stringify({ type: 'all', counts: { memory: 2, prompt: 1, tool: 3, toolApproved: 2, total: 6 }, items: [] })
            })
        },
        {
            pattern: '**/api/memory/diary/today',
            handler: route => route.fulfill({
                status: 200, contentType: 'application/json',
                body: JSON.stringify({ date: '2026-09-27', diary: { date: '2026-09-27', status: 'NOT_GENERATED' } })
            })
        },
        {
            pattern: '**/api/memory/reflections**',
            handler: route => route.fulfill({
                status: 200, contentType: 'application/json',
                body: JSON.stringify({ counts: { pending: 0 }, items: [] })
            })
        },
        {
            pattern: '**/api/memory',
            handler: route => route.fulfill({
                status: 200, contentType: 'application/json', body: JSON.stringify(memory)
            })
        }
    ];
}

async function openDreamsPage(page, mocks, hash = '#dreams') {
    for (const mock of mocks) await page.route(mock.pattern, mock.handler);
    await page.goto('/' + hash);
    await expect.poll(() => page.evaluate(() =>
        Boolean(window.app && typeof window.app.loadDreamsPage === 'function')),
        { timeout: 10_000 }).toBe(true);
    await page.evaluate(() => window.app.loadDreamsPage());
    await expect(page.locator('#dreamsSummaryState')).not.toHaveText('读取中…');
}

// ==================== 影子模式必须可解释 ====================

test('概览明确说明影子模式只评估不写入', async ({ page }) => {
    await openDreamsPage(page, mockBackend());

    await expect(page.locator('#dreamsOverviewRecentNote')).toContainText('尚未保存');
    const recent = page.locator('#dreamsOverviewRecent');
    await expect(recent).toContainText('用户偏好：需求文档先看重点');
    // 预览判定必须写明"尚未保存"，不能让人以为已经改了长期记忆
    await expect(recent).toContainText('仅评估，尚未保存');
    await expect(recent).toContainText('满足当前档位的全部条件');
});

test('设置页显示当前档位、影响范围与策略版本', async ({ page }) => {
    await openDreamsPage(page, mockBackend());
    await page.locator('#dreamsTabSettings').click();

    await expect(page.locator('#dreamsAutomationMode')).toContainText('仅预览');
    await expect(page.locator('#dreamsAutomationMode')).toContainText('不自动保存');
    await expect(page.locator('#dreamsAutomationTier')).toHaveValue('conservative');
    const thresholds = page.locator('#dreamsAutomationThresholds');
    await expect(thresholds).toContainText('最低评分');
    await expect(thresholds).toContainText('0.75');
    await expect(thresholds).toContainText('每日上限');
    await expect(thresholds).toContainText('策略版本');
});

test('切换档位只发送档位名，不发送阈值', async ({ page }) => {
    await openDreamsPage(page, mockBackend());
    await page.locator('#dreamsTabSettings').click();

    let sentBody = null;
    await page.route('**/api/memory/automation/tier', async route => {
        sentBody = route.request().postDataJSON();
        await route.fulfill({
            status: 200, contentType: 'application/json',
            body: JSON.stringify(automationPayload({ tier: 'balanced' }))
        });
    });

    await page.locator('#dreamsAutomationTier').selectOption('balanced');

    await expect(page.locator('#dreamsAutomationHint')).toContainText('档位已保存');
    // §5.3：界面只允许预设档位，阈值一律由服务端推导
    expect(sentBody).toEqual({ tier: 'balanced' });
});

test('档位保存失败时不留假状态并说明原因', async ({ page }) => {
    await openDreamsPage(page, mockBackend());
    await page.locator('#dreamsTabSettings').click();

    await page.route('**/api/memory/automation/tier', route => route.fulfill({
        status: 500, contentType: 'application/json',
        body: JSON.stringify({ error: '保存自动化档位失败' })
    }));

    await page.locator('#dreamsAutomationTier').selectOption('eager');

    await expect(page.locator('#dreamsAutomationHint')).toContainText('保存自动化档位失败');
    // 控件必须退回真实档位，不能显示成已生效
    await expect(page.locator('#dreamsAutomationTier')).toHaveValue('conservative');
});

test('立即评估一次会说明结果并重申没有写入', async ({ page }) => {
    await openDreamsPage(page, mockBackend());
    await page.locator('#dreamsTabSettings').click();

    await page.locator('#dreamsAutomationEvaluateBtn').click();

    const hint = page.locator('#dreamsAutomationHint');
    await expect(hint).toContainText('评估完成');
    await expect(hint).toContainText('本次没有写入长期记忆');
});

// ==================== 撤销晋升（§5.7） ====================

test('长期记忆提供撤销晋升入口并说明影响', async ({ page }) => {
    await openDreamsPage(page, mockBackend());
    await page.locator('#dreamsTabLibrary').click();

    const card = page.locator('#dreamsLibraryBody .dreams-library-card').first();
    await expect(card).toContainText('改回短期观察');

    let called = false;
    await page.route('**/api/memory/entries/**/unpromote', async route => {
        called = true;
        await route.fulfill({
            status: 200, contentType: 'application/json',
            body: JSON.stringify({ status: 'APPLIED', count: 1, message: '已改回短期观察，条目回到短期观察区' })
        });
    });

    await card.getByRole('button', { name: '改回短期观察' }).click();
    // 确认弹窗必须说明"回到短期观察"与截断限制
    await expect(page.locator('.modal, .confirm-dialog').first()).toContainText('短期观察');
    await page.getByRole('button', { name: '改回短期观察' }).last().click();

    await expect.poll(() => called).toBe(true);
    await expect(page.locator('#dreamsLibraryHint')).toContainText('已改回短期观察');
});

// ==================== 可访问性 ====================

test('档位选择与决策卡可键盘操作，状态不只依赖颜色', async ({ page }) => {
    await openDreamsPage(page, mockBackend());

    // 决策卡是可聚焦的按钮，且有文字标签（不只靠颜色表达）
    const card = page.locator('#dreamsOverviewDecisions .dreams-review-count').first();
    await expect(card).toHaveAttribute('type', 'button');
    await expect(card.locator('.dreams-review-count-label, .dreams-review-count-title')).toHaveCount(1);

    await card.focus();
    await page.keyboard.press('Enter');
    await expect(page.locator('#dreamsViewActivity')).toBeVisible();

    await page.locator('#dreamsTabSettings').click();
    await page.locator('#dreamsAutomationTier').focus();
    await expect(page.locator('#dreamsAutomationTier')).toBeFocused();
    // 档位选择通过 <label for> 关联出可访问名，屏幕阅读器可读出用途
    await expect(page.locator('#dreamsAutomationTier')).toHaveAccessibleName('自动化档位');
});

test('窄屏下自动化设置与决策卡不产生横向溢出', async ({ page }) => {
    await page.setViewportSize({ width: 375, height: 812 });
    await openDreamsPage(page, mockBackend());

    for (const view of ['overview', 'settings', 'activity', 'library']) {
        await page.locator(`#dreamsTab${view.charAt(0).toUpperCase() + view.slice(1)}`).click();
        const overflow = await page.evaluate(() =>
            document.documentElement.scrollWidth - document.documentElement.clientWidth);
        expect(overflow, `${view} 移动端横向溢出`).toBeLessThanOrEqual(1);
    }
});
