const { test, expect } = require('@playwright/test');

// 需求 §15.3：记忆与梦境页面（对话日记 / 记忆库 / 复盘与改进 / 梦境设置）。
// 覆盖默认视图、四视图切换、日记状态与来源、记忆库动作、三类审批隔离、
// 用户化阶段说明、XSS 防护与多视口无横向溢出。

const XSS_PAYLOAD = '<img src=x onerror="window.__dreamsXss = true">';

function memoryStatus(overrides = {}) {
    return Object.assign({
        stats: { structured_entries: 12, topics_count: 2, promotion_candidates: 1 },
        dreaming: {
            lastRunStatus: 'completed',
            lastRunMessage: '',
            diaryFile: '/tmp/workspace/DREAMS.md',
            metrics: {
                opsApplied: 3, rewriteRejections: 1, promotions: 2, appendFallbackEntries: 0,
                phaseLightMs: 12, phaseRemMs: 8, phaseDeepMs: 640
            }
        },
        schedule: {
            enabled: true,
            frequency: '0 3 * * *',
            nextRunAtMs: 1789000000000,
            lastRunAtMs: 1788900000000,
            lastRunStatus: 'completed',
            lastRunMessage: '',
            sweepInFlight: false,
            schedulingState: 'scheduled',
            phase: { deep: 'completed' }
        },
        excludedSessions: { 'web:secret': 'forgotten' },
        capabilities: { backfill: true, reset: true, clearGrounded: true },
        optimization: {
            enabled: true,
            autoApplyOptimization: false,
            pendingSuggestions: 1,
            activeOptimization: false,
            note: '未启用自动采用：系统会生成优化建议，等待你确认后才生效（这是配置行为，不是运行失败）。'
        },
        diary: '# Dream Diary\n## Deep Sleep - 2026-09-14T05:52:29.920467Z\n\n- Outcome: completed\n'
            + XSS_PAYLOAD
    }, overrides);
}

function diaryPayload(overrides = {}) {
    return Object.assign({
        date: '2026-09-25',
        diary: {
            date: '2026-09-25',
            status: 'COMPLETED',
            timezone: 'Asia/Shanghai',
            version: 2,
            generatedAt: '2026-09-25T15:10:00Z',
            sourceScope: 'WEB_MAIN_CHAT_ONLY',
            coveredSessionCount: 6,
            excludedSessionCount: 1,
            message: '',
            topics: [{ content: '专家团菜单与专家身份 Prompt ' + XSS_PAYLOAD, sourceSessionKey: 'web:a', sourceTitle: '专家团需求会话', sourceTurn: 12 }],
            decisions: [{ content: '专家团是菜单容器，专家是可选择的预置身份。', sourceSessionKey: 'web:a', sourceTitle: '专家团需求会话', sourceTurn: 12 }],
            preferences: [],
            reflections: [{ type: 'user_correction', content: '已纠正“Agent 私聊”和“用户与专家对话”的概念混淆。', sourceSessionKey: 'web:a', sourceTitle: '专家团需求会话', sourceTurn: 8 }],
            followUps: [{ content: '还需要补一份迁移说明', sourceSessionKey: '', sourceTitle: '', sourceTurn: null }],
            sources: [
                { sessionKey: 'web:a', titleSnapshot: '专家团需求会话', turnCount: 12, excluded: false },
                { sessionKey: 'web:secret', titleSnapshot: '私密会话', turnCount: 3, excluded: true, exclusionReason: 'user_excluded' }
            ],
            sourceAvailability: { 'web:a': true },
            exclusions: { 'web:secret': 'user_excluded' }
        }
    }, overrides);
}

function libraryPayload(overrides = {}) {
    return Object.assign({
        type: 'short_term',
        counts: { short_term: 2, long_term: 26, archived: 40 },
        items: [
            {
                id: 'm-1', content: '用户偏好：需求文档先看重点 ' + XSS_PAYLOAD, importance: 0.9, score: 0.82,
                recallCount: 2, uniqueQueries: 1, origin: 'AGENT', source: 'session_summary',
                promoted: false, userConfirmed: false, rejected: false,
                createdAt: '2026-09-25T10:00:00Z', lastRecalledAt: '2026-09-25T12:00:00Z', tags: []
            },
            {
                id: 'm-2', content: '第二条候选', importance: 0.6, score: 0.5,
                recallCount: 0, uniqueQueries: 0, origin: 'AGENT', source: 'session_summary',
                promoted: false, userConfirmed: false, rejected: false, tags: []
            }
        ]
    }, overrides);
}

function reviewPayload(overrides = {}) {
    return Object.assign({
        type: 'all',
        // §8.1.5：tool 只数待决策的提案；已批准待应用的走 toolApproved，不进 total
        counts: { memory: 2, prompt: 1, tool: 3, toolApproved: 2, total: 6 },
        items: [
            { id: 'm-1', type: 'memory', title: '用户偏好待确认', status: 'pending', origin: 'AGENT', recallCount: 2, score: 0.7 },
            { id: 'p-1', type: 'prompt', title: '优化工具调用失败时的参数说明', status: 'pending', strategy: 'self-reflection' },
            { id: 't-1', type: 'tool', title: 'workspace.read_file 参数边界不清', status: 'pending', toolName: 'workspace.read_file', evidenceCount: 3, impactScore: 0.2, decisionRequired: true }
        ]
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
            score: 0.83, contentPreview: '用户偏好：先看重点', contentChars: 12,
            recordedAt: '2026-09-27T21:00:00Z', operator: 'auto:shadow',
            strategyVersion: '3ff6852f3083', rollbackStatus: 'not_applicable'
        }]
    }, overrides);
}

function reflectionsPayload(overrides = {}) {
    return Object.assign({
        counts: { pending: 1, confirmed: 0, ignored: 0 },
        items: [{
            id: 'r-1',
            type: 'user_correction',
            content: '已纠正“Agent 私聊”和“用户与专家对话”的概念混淆。',
            status: 'pending',
            sourceSessionKey: 'web:a',
            sourceTitle: '专家团需求会话',
            sourceTurn: 8,
            evidenceLevel: '用户明确纠正',
            sourceAvailable: true
        }]
    }, overrides);
}

function mockBackend(overrides = {}) {
    const memory = overrides.memory || memoryStatus();
    const diary = overrides.diary || diaryPayload();
    const library = overrides.library || libraryPayload();
    const review = overrides.review || reviewPayload();
    const reflections = overrides.reflections || reflectionsPayload();
    const automation = overrides.automation || automationPayload();
    return [
        {
            pattern: '**/api/auth/check',
            handler: route => route.fulfill({
                status: 200, contentType: 'application/json',
                body: JSON.stringify({ authenticated: true, authEnabled: false })
            })
        },
        {
            pattern: '**/api/memory/automation**',
            handler: route => route.fulfill({
                status: 200, contentType: 'application/json', body: JSON.stringify(automation)
            })
        },
        {
            pattern: '**/api/memory/diary/today',
            handler: route => route.fulfill({
                status: 200, contentType: 'application/json', body: JSON.stringify(diary)
            })
        },
        {
            pattern: '**/api/memory/reflections**',
            handler: route => route.fulfill({
                status: 200, contentType: 'application/json', body: JSON.stringify(reflections)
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
                body: JSON.stringify({ counts: review.counts })
            })
        },
        {
            pattern: '**/api/memory/review-items**',
            handler: route => route.fulfill({
                status: 200, contentType: 'application/json', body: JSON.stringify(review)
            })
        },
        {
            pattern: '**/api/memory/backfill/preview',
            handler: route => route.fulfill({
                status: 200, contentType: 'application/json',
                body: JSON.stringify(overrides.preview || {
                    operation: 'backfill-preview', affected: 0,
                    archivedTotal: 5, wouldWrite: 3, skipped: 2,
                    note: '回填操作不直接修改 MEMORY.md'
                })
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

async function openDreamsPage(page, mocks, appearance, registerRoutes = true, hash = '#dreams') {
    if (appearance) {
        await page.addInitScript(value => {
            localStorage.setItem('glados_appearance', JSON.stringify(value));
            localStorage.removeItem('glados_theme');
        }, appearance);
    }
    if (registerRoutes) {
        for (const mock of mocks) await page.route(mock.pattern, mock.handler);
    }
    await page.goto('/' + hash);
    await expect.poll(() => page.evaluate(() =>
        Boolean(window.app && typeof window.app.loadDreamsPage === 'function')),
        { timeout: 10_000 }).toBe(true);
    await page.evaluate(() => window.app.loadDreamsPage());
    await expect(page.locator('#dreamsSummaryState')).not.toHaveText('读取中…');
}

/**
 * 切到「活动与决策 → 活动记录」。
 *
 * <p>§5.5 重构后对话日记不再是一级视图，默认落在「概览」；断言日记内容的用例
 * 必须先导航到这里。</p>
 */
async function openDreamsActivity(page) {
    await page.locator('#dreamsTabActivity').click();
    await expect(page.locator('#dreamsActivityJournal')).toBeVisible();
}

// ==================== 页面结构与默认视图 ====================

test('页面改名为记忆与梦境，首屏显示梦境状态与记忆计数', async ({ page }) => {
    await openDreamsPage(page, mockBackend());

    await expect(page.locator('#page-dreams .page-desc'))
        .toContainText('AI 会回顾主对话、整理重要信息');
    // MX-03：启停状态与上次结果拆开，不再拼成「正常运行 · 已完成」
    await expect(page.locator('#dreamsSummaryState')).toContainText('自动整理：已启用');
    await expect(page.locator('#dreamsSummaryResult')).toContainText('已完成');
    await expect(page.locator('#dreamsSummaryResult')).not.toContainText('completed');
    await expect(page.locator('#dreamsSummaryLast')).not.toHaveText('—');
    await expect(page.locator('#dreamsSummaryNext')).not.toHaveText('—');
    // 短期/长期/待确认计数来自记忆库与复盘聚合
    await expect(page.locator('#dreamsSummaryShort')).toHaveText('2');
    await expect(page.locator('#dreamsSummaryLong')).toHaveText('26');
    await expect(page.locator('#dreamsSummaryPending')).toHaveText('2');

    // 首屏不出现 Cron 原文、runId、内部枚举
    const summary = await page.locator('#dreamsSummary').innerText();
    expect(summary).not.toContain('0 3 * * *');
    expect(summary).not.toContain('appendFallbackEntries');
    expect(summary).not.toContain('snapshotHash');
});

test('默认打开概览，四个视图可切换', async ({ page }) => {
    await openDreamsPage(page, mockBackend());

    await expect(page.locator('#dreamsViewOverview')).toBeVisible();
    await expect(page.locator('#dreamsViewLibrary')).toBeHidden();
    await expect(page.locator('#dreamsTabOverview')).toHaveAttribute('aria-selected', 'true');

    await page.locator('#dreamsTabLibrary').click();
    await expect(page.locator('#dreamsViewLibrary')).toBeVisible();
    await expect(page.locator('#dreamsViewOverview')).toBeHidden();

    // 活动与决策默认落在"活动记录"（只读回顾）
    await page.locator('#dreamsTabActivity').click();
    await expect(page.locator('#dreamsViewActivity')).toBeVisible();
    await expect(page.locator('#dreamsActivityJournal')).toBeVisible();
    await expect(page.locator('#dreamsActivityDecisions')).toBeHidden();

    await page.locator('#dreamsTabSettings').click();
    await expect(page.locator('#dreamsViewSettings')).toBeVisible();
    await expect(page.locator('#dreamsPhaseLight')).toContainText('已完成');
});

test('活动与决策分区：活动记录只读，需要你决策才列待办', async ({ page }) => {
    await openDreamsPage(page, mockBackend());
    await page.locator('#dreamsTabActivity').click();

    // 活动记录面板里有日记，没有决策计数
    await expect(page.locator('#dreamsActivityJournal')).toBeVisible();
    await expect(page.locator('#dreamsDiaryTitle')).toBeVisible();
    await expect(page.locator('#dreamsActivityDecisions')).toBeHidden();

    await page.locator('[data-dreams-activity="decisions"]').click();
    await expect(page.locator('#dreamsActivityDecisions')).toBeVisible();
    await expect(page.locator('#dreamsActivityJournal')).toBeHidden();
    await expect(page.locator('#dreamsReviewCounts')).toBeVisible();
});

test('概览的决策卡跳到活动与决策并带上筛选', async ({ page }) => {
    await openDreamsPage(page, mockBackend());
    await expect(page.locator('#dreamsViewOverview')).toBeVisible();

    // 概览的「需要你决策」只展示记忆候选
    const cards = page.locator('#dreamsOverviewDecisions .dreams-review-count');
    await expect(cards).toHaveCount(1);
    await expect(cards.first()).toContainText('记忆');

    await cards.first().click();
    await expect(page.locator('#dreamsViewActivity')).toBeVisible();
    await expect(page.locator('#dreamsActivityDecisions')).toBeVisible();
});

test('阶段卡片显示真实的短期候选与反思产出', async ({ page }) => {
    const memory = memoryStatus();
    memory.dreaming.shortTermCandidatesExtracted = 8;
    memory.dreaming.reflectionCandidatesRecorded = 2;
    memory.dreaming.pendingReflections = 1;
    await openDreamsPage(page, mockBackend({ memory }));
    await page.locator('#dreamsTabSettings').click();

    await expect(page.locator('#dreamsPhaseLight')).toContainText('收集 8 条短期记忆');
    await expect(page.locator('#dreamsPhaseRem')).toContainText('发现 2 条反思');
    await expect(page.locator('#dreamsPhaseDeep')).toContainText('更新 2 条长期记忆');
    await expect(page.locator('#dreamsPhasesResult')).toContainText('1 条反思待复核');
});

// ==================== 对话日记 ====================

test('对话日记展示主题、决定、纠错与来源，并标注只复盘 Web 主对话', async ({ page }) => {
    await openDreamsPage(page, mockBackend());
    await openDreamsActivity(page);

    const body = page.locator('#dreamsDiaryBody');
    await expect(body).toContainText('今天聊了什么');
    await expect(body).toContainText('重要决定');
    await expect(body).toContainText('专家团是菜单容器');
    await expect(body).toContainText('纠错与反思');
    await expect(body).toContainText('用户纠正');
    await expect(body).toContainText('来源对话');
    await expect(page.locator('#dreamsDiaryMeta')).toContainText('范围：仅 Web 主对话');
    await expect(page.locator('#dreamsDiaryMeta')).toContainText('已覆盖 6 个会话');
    await expect(page.locator('#dreamsDiaryMeta')).toContainText('已排除 1 个');

    // XSS：注入内容只作为文本
    await expect(body).toContainText('onerror');
    expect(await body.locator('img').count()).toBe(0);
    expect(await page.evaluate(() => window.__dreamsXss === true)).toBe(false);
});

test('日记条目可跳转来源，被排除会话提供恢复入口', async ({ page }) => {
    await openDreamsPage(page, mockBackend());
    await openDreamsActivity(page);

    // 先核对排除状态：点击「查看来源」会离开本页跳转到主对话
    await expect(page.locator('#dreamsDiaryBody')).toContainText('已排除：user_excluded');
    await expect(page.locator('#dreamsDiaryBody button', { hasText: '恢复纳入日记' })).toBeVisible();
    await expect(page.locator('#dreamsDiaryBody button', { hasText: '不纳入今日日记' })).toBeVisible();

    // 记录 hash 变化：聊天深链会被消费后清理成 #chat，所以要抓变化瞬间而不是终值
    await page.evaluate(() => {
        window.__hashLog = [];
        window.addEventListener('hashchange', () => window.__hashLog.push(window.location.hash));
    });
    const viewSource = page.locator('#dreamsDiaryBody button', { hasText: '查看来源' }).first();
    await expect(viewSource).toBeVisible();
    await viewSource.click();
    await expect.poll(() => page.evaluate(() => (window.__hashLog || []).join('|')))
        .toContain('session=web%3Aa');
    // 来源跳转打开的是 Web 主对话，不是 BOT 或系统会话
    await expect(page.locator('#page-chat')).toHaveClass(/active/);
});

test('反思候选可保留为长期记忆或忽略，且各自调用独立接口', async ({ page }) => {
    await openDreamsPage(page, mockBackend());
    await openDreamsActivity(page);

    const body = page.locator('#dreamsDiaryBody');
    await expect(body).toContainText('待确认是否沉淀为长期记忆');
    await expect(body).toContainText('用户明确纠正');

    const calls = [];
    await page.route('**/api/memory/reflections/**', async route => {
        calls.push(route.request().url());
        await route.fulfill({
            status: 200, contentType: 'application/json',
            body: JSON.stringify({ status: 'APPLIED', applied: true, entryId: 'e-1' })
        });
    });

    await body.locator('button', { hasText: '保留为长期记忆' }).first().click();
    await expect(page.locator('#dreamsDiaryHint')).toContainText('已保留为长期记忆');
    expect(calls.some(url => url.endsWith('/r-1/confirm'))).toBe(true);
    expect(calls.some(url => url.endsWith('/apply') || url.includes('prompt-variants'))).toBe(false);
});

test('忽略反思后不再出现在队列里', async ({ page }) => {
    await openDreamsPage(page, mockBackend());
    await openDreamsActivity(page);
    await page.route('**/api/memory/reflections/**', route => route.fulfill({
        status: 200, contentType: 'application/json', body: JSON.stringify({ status: 'IGNORED' })
    }));

    await page.locator('#dreamsDiaryBody button', { hasText: '忽略' }).first().click();
    await expect(page.locator('#dreamsDiaryHint')).toContainText('已忽略该反思');
});

test('来源不可用时明确说明，不渲染伪链接', async ({ page }) => {
    const diary = diaryPayload();
    diary.diary.sourceAvailability = { 'web:a': false };
    const reflections = reflectionsPayload();
    reflections.items[0].sourceAvailable = false;
    await openDreamsPage(page, mockBackend({ diary, reflections }));
    await openDreamsActivity(page);

    const body = page.locator('#dreamsDiaryBody');
    await expect(body).toContainText('来源会话不可用，仅保留日记摘要');
    expect(await body.locator('button', { hasText: '查看来源' }).count()).toBe(0);
});

test('无日记时显示未生成状态并保留整理入口', async ({ page }) => {
    const diary = diaryPayload({
        diary: {
            date: '2026-09-25', status: 'NOT_GENERATED', coveredSessionCount: 0,
            excludedSessionCount: 0, topics: [], decisions: [], preferences: [],
            reflections: [], followUps: [], sources: [], sourceAvailability: {}
        }
    });
    await openDreamsPage(page, mockBackend({ diary }));
    await openDreamsActivity(page);

    await expect(page.locator('#dreamsDiaryBody')).toContainText('今天还没有对话日记');
    await expect(page.locator('#dreamsGenerateDiaryBtn')).toBeEnabled();
});

test('日记生成失败时显示原因并可重试', async ({ page }) => {
    const diary = diaryPayload({
        diary: {
            date: '2026-09-25', status: 'FAILED', message: '模型暂不可用，稍后可在梦境设置中重试',
            coveredSessionCount: 0, excludedSessionCount: 0, topics: [], decisions: [],
            preferences: [], reflections: [], followUps: [], sources: [], sourceAvailability: {}
        }
    });
    await openDreamsPage(page, mockBackend({ diary }));
    await openDreamsActivity(page);

    const body = page.locator('#dreamsDiaryBody');
    await expect(body).toContainText('日记生成失败');
    await expect(body).toContainText('模型暂不可用');
});

test('整理今天只提交 Web 主对话范围，并反馈真实状态', async ({ page }) => {
    await openDreamsPage(page, mockBackend());
    await openDreamsActivity(page);
    let body = null;
    await page.route('**/api/memory/diary/generate', async route => {
        body = route.request().postDataJSON();
        await route.fulfill({
            status: 200, contentType: 'application/json',
            body: JSON.stringify({ status: 'COMPLETED', applied: true, message: '', scope: 'WEB_MAIN_CHAT_ONLY' })
        });
    });

    await page.locator('#dreamsGenerateDiaryBtn').click();
    await expect(page.locator('#dreamsDiaryHint')).toContainText('日记已更新');
    expect(body.scope).toBe('WEB_MAIN_CHAT_ONLY');
});

test('整理进行中返回 409 时提示稍后重试而不是报成功', async ({ page }) => {
    await openDreamsPage(page, mockBackend());
    await openDreamsActivity(page);
    await page.route('**/api/memory/diary/generate', route => route.fulfill({
        status: 409, contentType: 'application/json',
        body: JSON.stringify({ status: 'SKIPPED_BUSY', message: '记忆整理正在进行中，请稍后再试' })
    }));

    await page.locator('#dreamsGenerateDiaryBtn').click();
    await expect(page.locator('#dreamsDiaryHint')).toContainText('记忆整理正在进行中');
    await expect(page.locator('#dreamsDiaryHint')).not.toContainText('日记已更新');
});

test('DREAMS.md 写入失败时显示部分完成而不是完全成功', async ({ page }) => {
    await openDreamsPage(page, mockBackend());
    await openDreamsActivity(page);
    await page.route('**/api/memory/diary/generate', route => route.fulfill({
        status: 200, contentType: 'application/json',
        body: JSON.stringify({
            status: 'COMPLETED', applied: true, message: '', scope: 'WEB_MAIN_CHAT_ONLY',
            dreamSectionWritten: false,
            warning: '结构化日记已保存，但 DREAMS.md 未能更新：Unable to write Dream Diary。可稍后重试同步。'
        })
    }));

    await page.locator('#dreamsGenerateDiaryBtn').click();

    const hint = page.locator('#dreamsDiaryHint');
    await expect(hint).toContainText('日记已更新');
    await expect(hint).toContainText('DREAMS.md 未能更新');
});

test('DREAMS.md 分区写入失败时日记视图给出重试入口并可幂等重试', async ({ page }) => {
    const diary = diaryPayload();
    diary.diary.dreamSectionStatus = 'FAILED';
    diary.diary.dreamSectionError = 'Unable to write Dream Diary';
    await openDreamsPage(page, mockBackend({ diary }));
    await openDreamsActivity(page);

    const warning = page.locator('#dreamsDiaryBody .dreams-diary-warning');
    await expect(warning).toContainText('DREAMS.md 未能更新');
    await expect(warning).toContainText('Unable to write Dream Diary');

    let retried = 0;
    await page.route('**/api/memory/diary/dreams-section/retry', async route => {
        retried++;
        await route.fulfill({
            status: 200, contentType: 'application/json',
            body: JSON.stringify({ status: 'SYNCED', dreamSectionWritten: true, message: 'DREAMS.md 日记分区已同步' })
        });
    });
    // 重试成功后视图回到正常状态（不再有警告）
    await page.route('**/api/memory/diary/today', route => route.fulfill({
        status: 200, contentType: 'application/json',
        body: JSON.stringify({ date: diary.date, diary: diaryPayload().diary })
    }));

    await page.locator('#dreamsDiaryRetrySection').click();

    await expect(page.locator('#dreamsDiaryHint')).toContainText('DREAMS.md 日记分区已同步');
    expect(retried).toBe(1);
    await expect(page.locator('#dreamsDiaryBody .dreams-diary-warning')).toHaveCount(0);
});

test('成功写入 DREAMS.md 时不显示部分完成提示', async ({ page }) => {
    const diary = diaryPayload();
    diary.diary.dreamSectionStatus = 'WRITTEN';
    await openDreamsPage(page, mockBackend({ diary }));

    await expect(page.locator('#dreamsDiaryBody .dreams-diary-warning')).toHaveCount(0);
    await expect(page.locator('#dreamsDiaryRetrySection')).toHaveCount(0);
});

test('历史共享日记只提示未归属日期并由管理员显式认领', async ({ page }) => {
    await openDreamsPage(page, mockBackend());
    await openDreamsActivity(page);
    let claimed = null;
    await page.route('**/api/memory/diary/legacy-sections', route => route.fulfill({
        status: 200, contentType: 'application/json',
        body: JSON.stringify({ count: 2, dates: ['2026-09-20', '2026-09-21'], canClaim: true })
    }));
    await page.route('**/api/memory/diary/legacy-sections/claim', async route => {
        claimed = route.request().postDataJSON();
        await route.fulfill({
            status: 200, contentType: 'application/json',
            body: JSON.stringify({ status: 'CLAIMED', date: claimed.date, assignedTo: claimed.target || 'owner', message: '历史日记已归属到你的账号' })
        });
    });

    await page.evaluate(() => window.app.loadDreamsDiary());

    const hint = page.locator('#dreamsDiaryHint');
    await expect(hint).toContainText('启用用户隔离前的共享日记');
    await expect(hint).toContainText('2026-09-20');

    // 认领是不可逆的归属动作，必须先确认：点一下不应直接改归属
    await hint.getByRole('button', { name: '认领 2026-09-20' }).click();
    await expect(page.locator('#modalConfirm')).toBeVisible();
    expect(claimed, '确认之前不得发出认领请求').toBeNull();

    await page.locator('#modalConfirm').click();
    await expect(hint).toContainText('已归属到你的账号');
    expect(claimed.date).toBe('2026-09-20');
    // 决策（2026-10-11）：管理员预分配会回填 target（留空 = 归属当前账号）。
    expect(typeof claimed.target).toBe('string');
});

test('非管理员只看到未归属提示，看不到认领入口', async ({ page }) => {
    await openDreamsPage(page, mockBackend());
    await openDreamsActivity(page);
    await page.route('**/api/memory/diary/legacy-sections', route => route.fulfill({
        status: 200, contentType: 'application/json',
        body: JSON.stringify({ count: 2, dates: ['2026-09-20', '2026-09-21'], canClaim: false })
    }));

    await page.evaluate(() => window.app.loadDreamsDiary());

    const hint = page.locator('#dreamsDiaryHint');
    await expect(hint).toContainText('只有管理员可以认领');
    await expect(hint.getByRole('button')).toHaveCount(0);
});

test('没有历史共享日记时不显示认领提示', async ({ page }) => {
    await openDreamsPage(page, mockBackend());
    await page.route('**/api/memory/diary/legacy-sections', route => route.fulfill({
        status: 200, contentType: 'application/json',
        body: JSON.stringify({ count: 0, dates: [] })
    }));

    await page.evaluate(() => window.app.loadDreamsDiary());
    await expect(page.locator('#dreamsDiaryHint')).toBeHidden();
});

// ==================== 记忆库 ====================

test('记忆库可切换短期、长期与已归档并显示计数', async ({ page }) => {
    await openDreamsPage(page, mockBackend());
    await page.locator('#dreamsTabLibrary').click();

    await expect(page.locator('#dreamsLibraryBody')).toContainText('用户偏好：需求文档先看重点');
    await expect(page.locator('#dreamsLibraryBody')).toContainText('AI 观察中');
    await expect(page.locator('#dreamsLibraryBody')).toContainText('被使用 2 次');
    await expect(page.locator('[data-dreams-library="long_term"]')).toContainText('长期记忆 26');
    await expect(page.locator('[data-dreams-library="archived"]')).toContainText('已归档 40');

    // 注入内容被转义
    expect(await page.locator('#dreamsLibraryBody img').count()).toBe(0);
    expect(await page.evaluate(() => window.__dreamsXss === true)).toBe(false);
});

test('短期记忆可确认保留，走类型化的记忆确认接口', async ({ page }) => {
    await openDreamsPage(page, mockBackend());
    await page.locator('#dreamsTabLibrary').click();

    let confirmUrl = null;
    await page.route('**/api/memory/candidates/*/confirm', async route => {
        confirmUrl = route.request().url();
        await route.fulfill({
            status: 200, contentType: 'application/json',
            body: JSON.stringify({ status: 'APPLIED', applied: true, count: 1, items: [] })
        });
    });

    await page.locator('#dreamsLibraryBody button', { hasText: '记住这条' }).first().click();
    await expect(page.locator('#dreamsLibraryHint')).toContainText('已加入长期记忆');
    expect(confirmUrl).toContain('/api/memory/candidates/m-1/confirm');
});

test('确认保留不会误触发 Prompt 或工具应用', async ({ page }) => {
    await openDreamsPage(page, mockBackend());
    await page.locator('#dreamsTabLibrary').click();

    const forbidden = [];
    await page.route('**/api/reflection/**', route => {
        forbidden.push(route.request().url());
        return route.fulfill({ status: 200, contentType: 'application/json', body: '{}' });
    });
    await page.route('**/api/memory/candidates/*/confirm', route => route.fulfill({
        status: 200, contentType: 'application/json',
        body: JSON.stringify({ status: 'APPLIED', applied: true, count: 1, items: [] })
    }));

    await page.locator('#dreamsLibraryBody button', { hasText: '记住这条' }).first().click();
    await expect(page.locator('#dreamsLibraryHint')).toContainText('已加入长期记忆');
    expect(forbidden.filter(url => url.includes('/apply') || url.includes('/approve'))).toEqual([]);
});

test('忽略候选后不再出现在列表', async ({ page }) => {
    await openDreamsPage(page, mockBackend());
    await page.locator('#dreamsTabLibrary').click();

    await page.route('**/api/memory/candidates/*/ignore', route => route.fulfill({
        status: 200, contentType: 'application/json',
        body: JSON.stringify({ status: 'IGNORED' })
    }));
    // 忽略后再次拉取返回空列表
    await page.route('**/api/memory/library**', route => route.fulfill({
        status: 200, contentType: 'application/json',
        body: JSON.stringify({ type: 'short_term', counts: { short_term: 0, long_term: 26, archived: 40 }, items: [] })
    }));

    await page.locator('#dreamsLibraryBody button', { hasText: '忽略' }).first().click();
    await expect(page.locator('#dreamsLibraryHint')).toContainText('已忽略该候选');
    await expect(page.locator('#dreamsLibraryBody')).toContainText('暂无短期记忆');
});

test('已归档条目提供恢复入口', async ({ page }) => {
    await openDreamsPage(page, mockBackend());
    await page.locator('#dreamsTabLibrary').click();
    await page.route('**/api/memory/library**', route => route.fulfill({
        status: 200, contentType: 'application/json',
        body: JSON.stringify({
            type: 'archived',
            counts: { short_term: 2, long_term: 26, archived: 1 },
            items: [{ id: 'a-1', content: '归档的旧约定', importance: 0.5, origin: 'AGENT', source: 'legacy' }]
        })
    }));

    await page.locator('[data-dreams-library="archived"]').click();
    await expect(page.locator('#dreamsLibraryBody')).toContainText('历史归档');
    await expect(page.locator('#dreamsLibraryBody button', { hasText: '恢复到记忆库' })).toBeVisible();
});

// ==================== 复盘与改进 ====================

test('复盘与改进只保留记忆决策，回答方式和工具修复不再进入页面', async ({ page }) => {
    await openDreamsPage(page, mockBackend());
    await page.locator('#dreamsTabActivity').click();
    await page.locator('[data-dreams-activity="decisions"]').click();

    const counts = page.locator('#dreamsReviewCounts');
    await expect(counts).toContainText('记忆（待决策）');
    await expect(counts).not.toContainText('回答方式改进');
    await expect(counts).not.toContainText('工具修复提案');
    await expect(page.locator('[data-dreams-review="all"]')).toContainText('全部 2');
    await expect(page.locator('[data-dreams-review="prompt"]')).toHaveCount(0);
    await expect(page.locator('[data-dreams-review="tool"]')).toHaveCount(0);

    const items = page.locator('#dreamsReviewBody');
    await expect(items).toContainText('记忆');
    await expect(items).not.toContainText('回答方式改进');
    await expect(items).not.toContainText('工具修复提案');
});

test('回答方式改进和工具修复达到阈值后自动应用，不显示人工审批入口', async ({ page }) => {
    await openDreamsPage(page, mockBackend());
    await page.locator('#dreamsTabActivity').click();
    await page.locator('[data-dreams-activity="decisions"]').click();

    await expect(page.locator('[data-dreams-review="prompt"], [data-dreams-review="tool"]')).toHaveCount(0);
    await expect(page.locator('#dreamsReviewBody button', { hasText: '批准' })).toHaveCount(0);
    await expect(page.locator('#dreamsReviewBody button', { hasText: '应用' })).toHaveCount(0);
    await expect(page.locator('#dreamsActivityDecisions')).toContainText('达到安全阈值后会自动应用');
});

// ==================== 梦境设置 ====================

test('梦境设置用用户化说明解释三个阶段', async ({ page }) => {
    await openDreamsPage(page, mockBackend());
    await page.locator('#dreamsTabSettings').click();

    const phases = page.locator('#dreamsPhases');
    await expect(phases).toContainText('浅睡');
    await expect(phases).toContainText('收集最近主对话中可能有用的信息');
    await expect(phases).toContainText('快速眼动期');
    await expect(phases).toContainText('回顾今天的纠错、失败和重要决定');
    await expect(phases).toContainText('深睡');
    await expect(phases).toContainText('合并稳定、重复出现或经过确认的信息');
    await expect(phases).not.toContainText('Light Sleep');
});

test('运行记录与高级设置默认折叠，展开后显示真实状态', async ({ page }) => {
    await openDreamsPage(page, mockBackend());
    await page.locator('#dreamsTabSettings').click();

    await expect(page.locator('#dreamsCounters')).not.toBeVisible();
    await page.locator('#dreamsRunDetails > summary').click();
    await expect(page.locator('#dreamsCounters')).toBeVisible();
    await expect(page.locator('#dreamsCounters')).toContainText('长期记忆条目');
    await expect(page.locator('#dreamsCounters')).toContainText('本次加入长期记忆');
    await expect(page.locator('#dreamsExclusions')).toContainText('web:secret');

    // Cron 原文只在高级设置里
    await expect(page.locator('#dreamsAdvancedParams')).not.toBeVisible();
    await page.locator('#dreamsAdvancedSettings > summary').click();
    await expect(page.locator('#dreamsAdvancedParams')).toContainText('0 3 * * *');
});

test('整理记录按纯文本渲染并把相位标题本地化', async ({ page }) => {
    await openDreamsPage(page, mockBackend());
    await page.locator('#dreamsTabSettings').click();
    await page.locator('#dreamsRunDetails > summary').click();

    const diary = page.locator('#dreamsDiary');
    await expect(diary).toContainText('深睡');
    await expect(diary).toContainText('onerror');
    expect(await diary.locator('img').count()).toBe(0);
    await expect(page.locator('#dreamsDiaryTimezone')).toContainText('本地时区');
});

test('配置了工作空间时区时按该时区显示并标注', async ({ page }) => {
    await openDreamsPage(page, mockBackend({ memory: memoryStatus({ timezone: 'Asia/Shanghai' }) }));
    await page.locator('#dreamsTabSettings').click();
    await page.locator('#dreamsRunDetails > summary').click();

    await expect(page.locator('#dreamsDiaryTimezone')).toContainText('Asia/Shanghai');
    // 2026-09-14T05:52:29Z → Asia/Shanghai 13:52
    await expect(page.locator('#dreamsDiary')).toContainText('2026-09-14 13:52');
});

test('打开 DREAMS.md 跳转工作空间并带上文件深链', async ({ page }) => {
    await openDreamsPage(page, mockBackend());
    await page.locator('#dreamsTabSettings').click();

    await page.locator('#dreamsOpenFileBtn').click();
    expect(await page.evaluate(() => window.location.hash)).toBe('#workspace?file=DREAMS.md');
});

test('高级维护默认折叠，先预览再确认并显示真实计数', async ({ page }) => {
    await openDreamsPage(page, mockBackend());
    await page.locator('#dreamsTabSettings').click();

    const advanced = page.locator('#dreamsAdvanced');
    await expect(page.locator('#dreamsBackfillBtn')).not.toBeVisible();
    await advanced.locator('summary').click();
    await expect(page.locator('#dreamsBackfillBtn')).toBeVisible();
    await expect(page.locator('#dreamsBackfillBtn')).toBeEnabled();
    await expect(advanced).toContainText('不会扫描原始聊天');

    await page.route('**/api/memory/backfill', route => route.fulfill({
        status: 200, contentType: 'application/json',
        body: JSON.stringify({ operation: 'backfill', affected: 3, staged: 0, totalArchived: 5 })
    }));
    await page.locator('#dreamsBackfillBtn').click();
    const confirm = page.locator('#modal');
    await expect(confirm).toBeVisible();
    await expect(confirm).toContainText('预计新增');
    await page.locator('#modalConfirm').click();
    await expect(page.locator('#dreamsSummaryHint')).toContainText('新增 3 条摘录');
});

test('梦境未完成时摘要给出原因与重试入口', async ({ page }) => {
    const memory = memoryStatus({
        schedule: Object.assign(memoryStatus().schedule, {
            lastRunStatus: 'failed', lastRunMessage: '模型暂不可用'
        })
    });
    await openDreamsPage(page, mockBackend({ memory }));

    // MX-03：失败态下「自动整理：已启用」与「上次结果：未完成」分开，且异常动作可见
    await expect(page.locator('#dreamsSummaryState')).toContainText('自动整理：已启用');
    await expect(page.locator('#dreamsSummaryResult')).toContainText('上次整理未完成');
    await expect(page.locator('#dreamsSummaryHint')).toContainText('模型暂不可用');
    await expect(page.locator('#dreamsSummaryActions')).toBeVisible();
    await expect(page.locator('#dreamsSummaryRetryBtn')).toBeVisible();
});

test('停用后摘要显示已停用且下次整理为占位', async ({ page }) => {
    const memory = memoryStatus({
        schedule: Object.assign(memoryStatus().schedule, { enabled: false })
    });
    await openDreamsPage(page, mockBackend({ memory }));

    await expect(page.locator('#dreamsSummaryState')).toContainText('已停用');
    await expect(page.locator('#dreamsSummaryNext')).toHaveText('—');
    await expect(page.locator('#dreamsSummaryHint')).toContainText('梦境整理已停用');
});

// ==================== 布局与错误处理 ====================

// 逐视口一个用例：七视口 × 三主题 × 四视图放在同一个用例里会超出单用例超时，
// 拆分后既能稳定通过，失败时也能直接看出是哪个视口。
const OVERFLOW_VIEWPORTS = [
    { width: 1440, height: 900 }, { width: 1024, height: 768 },
    { width: 768, height: 900 }, { width: 375, height: 812 },
    { width: 1920, height: 1080 }, { width: 2560, height: 1440 },
    { width: 3840, height: 2160 }
];

for (const viewport of OVERFLOW_VIEWPORTS) {
    test(`记忆与梦境页面在 ${viewport.width}px 三主题下无横向溢出`, async ({ page }) => {
        const themes = ['light', 'dark', 'minimal'];
        const mocks = mockBackend();
        let registerRoutes = true;
        for (const theme of themes) {
            await page.setViewportSize(viewport);
            const appearance = theme === 'minimal'
                ? { version: 2, colorScheme: 'light', minimalAppearance: true }
                : { version: 2, colorScheme: theme, minimalAppearance: false };
            await openDreamsPage(page, mocks, appearance, registerRoutes);
            registerRoutes = false;
            for (const view of ['overview', 'library', 'activity', 'settings']) {
                await page.locator(`#dreamsTab${view.charAt(0).toUpperCase() + view.slice(1)}`).click();
                const metrics = await page.evaluate(() => ({
                    pageOverflow: document.documentElement.scrollWidth - document.documentElement.clientWidth,
                    bodyOverflow: document.querySelector('#page-dreams').scrollWidth
                        - document.querySelector('#page-dreams').clientWidth
                }));
                expect(metrics.pageOverflow, `${view} ${theme}@${viewport.width} page overflow`)
                    .toBeLessThanOrEqual(1);
                expect(metrics.bodyOverflow, `${view} ${theme}@${viewport.width} body overflow`)
                    .toBeLessThanOrEqual(1);
            }
        }
    });
}

test('移动端概览可读，四个视图切换不产生横向滚动', async ({ page }) => {
    await page.setViewportSize({ width: 375, height: 812 });
    await openDreamsPage(page, mockBackend());

    await expect(page.locator('#dreamsViewOverview')).toBeVisible();
    await expect(page.locator('#dreamsOverviewDecisions')).toBeVisible();
    for (const view of ['library', 'activity', 'settings', 'overview']) {
        await page.locator(`#dreamsTab${view.charAt(0).toUpperCase() + view.slice(1)}`).click();
        const overflow = await page.evaluate(() =>
            document.documentElement.scrollWidth - document.documentElement.clientWidth);
        expect(overflow, `${view} 移动端横向溢出`).toBeLessThanOrEqual(1);
    }
});

test('状态加载失败时显示失败原因而非空白', async ({ page }) => {
    const mocks = mockBackend();
    mocks[mocks.length - 1] = {
        pattern: '**/api/memory',
        handler: route => route.fulfill({
            status: 500, contentType: 'application/json',
            body: JSON.stringify({ error: 'memory service unavailable' })
        })
    };
    for (const mock of mocks) await page.route(mock.pattern, mock.handler);
    await page.goto('/#dreams');
    await expect.poll(() => page.evaluate(() =>
        Boolean(window.app && typeof window.app.loadDreamsPage === 'function')),
        { timeout: 10_000 }).toBe(true);
    await page.evaluate(() => window.app.loadDreamsPage());
    await expect(page.locator('#dreamsSummaryState')).toContainText('状态读取失败');
    await expect(page.locator('#dreamsSummaryHint')).toContainText('memory service unavailable');
});

// ==================== MX-01～MX-04：状态真实性（需求 §5） ====================

test('MX-01 正常态隐藏错误恢复动作，失败恢复后不再残留', async ({ page }) => {
    let memory = memoryStatus({
        schedule: Object.assign(memoryStatus().schedule, {
            lastRunStatus: 'failed', lastRunMessage: '模型暂不可用'
        })
    });
    const mocks = mockBackend({ memory });
    const idx = mocks.findIndex(m => m.pattern === '**/api/memory');
    mocks[idx] = {
        pattern: '**/api/memory',
        handler: route => route.fulfill({
            status: 200, contentType: 'application/json', body: JSON.stringify(memory)
        })
    };
    await openDreamsPage(page, mocks);

    // 失败态：错误恢复动作可见
    await expect(page.locator('#dreamsSummaryActions')).toBeVisible();
    await expect(page.locator('#dreamsSummaryRetryBtn')).toBeVisible();

    // 恢复为 completed 后重新读取，动作必须真正隐藏（不只 hidden 属性，计算样式也要 none）
    memory = memoryStatus();
    await page.locator('#dreamsSummaryRetryBtn').click();
    await expect(page.locator('#dreamsSummaryState')).toContainText('自动整理：已启用');
    await expect(page.locator('#dreamsSummaryActions')).toBeHidden();
    const display = await page.evaluate(() =>
        getComputedStyle(document.getElementById('dreamsSummaryActions')).display);
    expect(display).toBe('none');
});

test('MX-01 正常态错误恢复动作隐藏（计算样式）', async ({ page }) => {
    await openDreamsPage(page, mockBackend());
    await expect(page.locator('#dreamsSummaryActions')).toBeHidden();
    const display = await page.evaluate(() =>
        getComputedStyle(document.getElementById('dreamsSummaryActions')).display);
    expect(display).toBe('none');
});

test('MX-02 待决策数量读取失败不显示零待办', async ({ page }) => {
    const mocks = mockBackend();
    const idx = mocks.findIndex(m => m.pattern === '**/api/memory/review-summary');
    mocks[idx] = {
        pattern: '**/api/memory/review-summary',
        handler: route => route.fulfill({
            status: 500, contentType: 'application/json',
            body: JSON.stringify({ error: 'review unavailable' })
        })
    };
    await openDreamsPage(page, mocks);

    await expect(page.locator('#dreamsSummaryPending')).toHaveText('无法读取');
    await expect(page.locator('#dreamsOverviewDecisions')).toContainText('无法读取');
    await expect(page.locator('#dreamsOverviewDecisions'))
        .not.toContainText('当前没有需要你决策的事项');
    await expect(page.locator('#dreamsOverviewDecisions .data-state-retry')).toBeVisible();
    // 记忆计数走独立接口，不受待决策读取失败影响
    await expect(page.locator('#dreamsSummaryShort')).toHaveText('2');
    await expect(page.locator('#dreamsSummaryLong')).toHaveText('26');
});

test('MX-02 待决策数量失败后恢复能重新显示', async ({ page }) => {
    let failing = true;
    const mocks = mockBackend();
    const idx = mocks.findIndex(m => m.pattern === '**/api/memory/review-summary');
    mocks[idx] = {
        pattern: '**/api/memory/review-summary',
        handler: route => route.fulfill({
            status: failing ? 500 : 200,
            contentType: 'application/json',
            body: JSON.stringify(failing
                ? { error: 'review unavailable' }
                : { counts: { memory: 2, prompt: 1, tool: 3, toolApproved: 2, total: 6 } })
        })
    };
    await openDreamsPage(page, mocks);
    await expect(page.locator('#dreamsSummaryPending')).toHaveText('无法读取');

    failing = false;
    await page.locator('#dreamsOverviewDecisions .data-state-retry').click();
    await expect(page.locator('#dreamsSummaryPending')).toHaveText('2');
    await expect(page.locator('#dreamsOverviewDecisionsHint')).toContainText('共 2 条记忆需要你决策');
    await expect(page.locator('#dreamsOverviewDecisions .dreams-review-count')).toHaveCount(1);
});

test('MX-03 停用但上次成功 / 尚未运行 / 正在整理如实区分', async ({ page }) => {
    // 停用但上次成功：启停与结果分开
    const disabled = memoryStatus({
        schedule: Object.assign(memoryStatus().schedule, { enabled: false })
    });
    await openDreamsPage(page, mockBackend({ memory: disabled }));
    await expect(page.locator('#dreamsSummaryState')).toContainText('自动整理：已停用');
    await expect(page.locator('#dreamsSummaryResult')).toContainText('已完成');
});

test('MX-03 正在整理时上次结果如实显示为进行中', async ({ page }) => {
    const memory = memoryStatus({
        schedule: Object.assign(memoryStatus().schedule, {
            lastRunStatus: 'never_run', sweepInFlight: true
        })
    });
    await openDreamsPage(page, mockBackend({ memory }));
    await expect(page.locator('#dreamsSummaryResult')).toHaveText('正在整理…');
});

test('MX-03 尚未运行显示尚未整理而非推断健康', async ({ page }) => {
    const memory = memoryStatus({
        schedule: Object.assign(memoryStatus().schedule, {
            lastRunStatus: 'never_run', sweepInFlight: false
        })
    });
    await openDreamsPage(page, mockBackend({ memory }));
    await expect(page.locator('#dreamsSummaryResult')).toHaveText('尚未运行');
});

test('MX-03 未下发 enabled：不猜「已启用」，概览与设置页同源', async ({ page }) => {
    // 旧接口/部分响应可能根本不给 enabled。此前 `enabled !== false` 会把它当成已启用，
    // 连 nextRunAtMs 一起当成"确实排了下次整理"的证据。
    const schedule = {
        frequency: '0 3 * * *',
        nextRunAtMs: 1789000000000,
        lastRunAtMs: 1788900000000,
        lastRunStatus: 'completed',
        lastRunMessage: '',
        sweepInFlight: false
    };
    await openDreamsPage(page, mockBackend({ memory: memoryStatus({ schedule }) }));

    await expect(page.locator('#dreamsSummaryState')).toHaveText('自动整理：状态未知');
    // 未知要显眼（与"已停用"同级告警），不能看起来一切正常。
    expect(await page.evaluate(() =>
        document.getElementById('dreamsSummaryState').classList.contains('is-warning'))).toBe(true);
    // 不得拿 nextRunAtMs 冒充已知。
    await expect(page.locator('#dreamsSummaryNext')).toHaveText('未知');
    // 开关无从反映真实状态：置灰，且不得擅自改动用户眼前的勾选状态。
    await expect(page.locator('#dreamsEnabledToggle')).toBeDisabled();
    expect(await page.evaluate(() => {
        document.getElementById('dreamsEnabledToggle').checked = true;
        // 再渲染一次：未知状态不得把用户看到的"开"翻成"关"。
        window.app.renderDreamsSummary({ schedule: {}, dreaming: {}, stats: {} });
        return document.getElementById('dreamsEnabledToggle').checked;
    })).toBe(true);

    // 设置页必须与概览同源，不能一边"状态未知"一边"已启用"。
    await page.locator('#dreamsTabSettings').click();
    const scheduleKv = page.locator('#dreamsSchedule');
    await expect(scheduleKv).toContainText('状态未知');
    await expect(scheduleKv).not.toContainText('已启用');
    await expect(scheduleKv).toContainText('未读取到启停状态');
});

test('MX-02 已有计数后再次读取失败：保留数值并标注上次读取', async ({ page }) => {
    let failing = false;
    const mocks = mockBackend();
    for (const pattern of ['**/api/memory/review-summary', '**/api/memory/library**']) {
        const idx = mocks.findIndex(m => m.pattern === pattern);
        const ok = mocks[idx].handler;
        mocks[idx] = {
            pattern,
            handler: route => (failing
                ? route.fulfill({ status: 500, contentType: 'application/json', body: JSON.stringify({ error: 'boom' }) })
                : ok(route))
        };
    }
    await openDreamsPage(page, mocks);
    await expect(page.locator('#dreamsSummaryPending')).toHaveText('2');
    await expect(page.locator('#dreamsSummaryShort')).toHaveText('2');

    // 首屏成功过 → 后续失败必须保留数值，但注明是"上次读取"，不能让陈旧计数冒充当前值。
    failing = true;
    await page.evaluate(() => window.app.loadDreamsCounts());
    await expect(page.locator('#dreamsSummaryPending')).toContainText('2（上次读取');
    await expect(page.locator('#dreamsSummaryShort')).toContainText('2（上次读取');
    // 从未成功过的另一路不受影响。
    await expect(page.locator('#dreamsSummaryPending')).not.toHaveText('无法读取');

    // 日记底部同样不能因为读取失败就断言"也没有待确认内容"。
    await page.locator('#dreamsTabActivity').click();
    const footer = page.locator('#dreamsDiaryFooter');
    await expect(footer).toContainText('需要确认的内容：2 条（上次读取');
    await expect(footer).not.toContainText('也没有待确认内容');
});

test('MX-04 自动策略区展示模式、档位与调整设置入口', async ({ page }) => {
    await openDreamsPage(page, mockBackend());
    await expect(page.locator('#dreamsOverviewPolicy')).toContainText('仅预览，不保存');
    await expect(page.locator('#dreamsOverviewPolicy')).toContainText('保守');
    await expect(page.locator('#dreamsOverviewPolicy')).toContainText('活动与决策');

    await page.locator('#dreamsOverviewPolicySettingsBtn').click();
    await expect(page.locator('#dreamsViewSettings')).toBeVisible();
});

test('MX-04 自动策略读取失败时不留下空标题', async ({ page }) => {
    const mocks = mockBackend();
    const idx = mocks.findIndex(m => m.pattern === '**/api/memory/automation**');
    mocks[idx] = {
        pattern: '**/api/memory/automation**',
        handler: route => route.fulfill({
            status: 500, contentType: 'application/json',
            body: JSON.stringify({ error: 'automation unavailable' })
        })
    };
    await openDreamsPage(page, mocks);
    await expect(page.locator('#dreamsOverviewPolicy')).toContainText('加载失败');
});

test('MX-06 概览展示已保存的长期记忆并可进入记忆库', async ({ page }) => {
    const longTerm = libraryPayload({
        type: 'long_term',
        counts: { short_term: 2, long_term: 26, archived: 40 },
        items: [
            {
                id: 'lt-1', content: '用户偏好：先看重点', importance: 0.9, score: 0.8,
                recallCount: 3, uniqueQueries: 2, origin: 'OWNER', source: 'session_summary',
                promoted: true, userConfirmed: true, rejected: false,
                createdAt: '2026-09-25T10:00:00Z', lastRecalledAt: '2026-09-25T12:00:00Z', tags: []
            },
            {
                id: 'lt-2', content: '长期记忆第二条', importance: 0.6, score: 0.5,
                recallCount: 1, uniqueQueries: 1, origin: 'AGENT', source: 'session_summary',
                promoted: true, userConfirmed: false, rejected: false,
                createdAt: '2026-09-24T10:00:00Z', lastRecalledAt: '2026-09-24T12:00:00Z', tags: []
            }
        ]
    });
    await openDreamsPage(page, mockBackend({ library: longTerm }));

    await expect(page.locator('#dreamsOverviewSaved')).toContainText('用户偏好：先看重点');
    await expect(page.locator('#dreamsOverviewSaved')).toContainText('长期记忆第二条');
    await expect(page.locator('#dreamsOverviewSaved')).toContainText('用户确认');
    await expect(page.locator('#dreamsOverviewSaved')).toContainText('记录于');

    await page.locator('#dreamsOverviewSavedAllBtn').click();
    await expect(page.locator('#dreamsViewLibrary')).toBeVisible();
    await expect(page.locator('[data-dreams-library="long_term"]')).toHaveClass(/active/);
});

test('MX-09 记忆库提供搜索、排序与分页控件', async ({ page }) => {
    const lib = libraryPayload({
        type: 'short_term',
        page: 1, pageSize: 20, totalMatched: 2, totalPages: 1
    });
    await openDreamsPage(page, mockBackend({ library: lib }));
    await page.locator('#dreamsTabLibrary').click();

    await expect(page.locator('#dreamsLibrarySearch')).toBeVisible();
    await expect(page.locator('#dreamsLibrarySort')).toHaveValue('created_desc');
    await expect(page.locator('#dreamsLibraryTotal')).toContainText('共 2 条');
    // 只有一页时隐藏分页条
    await expect(page.locator('#dreamsLibraryPagination')).toBeHidden();
});

test('MX-09 搜索过滤记忆并显示命中总数，无匹配时给出清除筛选', async ({ page }) => {
    const all = libraryPayload({
        type: 'short_term',
        page: 1, pageSize: 20, totalMatched: 2, totalPages: 1,
        items: [
            { id: 'm-1', content: '喜欢喝咖啡', importance: 0.7, score: 0.5, recallCount: 1, uniqueQueries: 1, origin: 'AGENT', source: 'session_summary', promoted: false, userConfirmed: false, rejected: false, createdAt: '2026-09-25T10:00:00Z', tags: [] },
            { id: 'm-2', content: '喜欢喝茶', importance: 0.6, score: 0.4, recallCount: 0, uniqueQueries: 0, origin: 'AGENT', source: 'session_summary', promoted: false, userConfirmed: false, rejected: false, tags: [] }
        ]
    });
    const mocks = mockBackend({ library: all });
    const idx = mocks.findIndex(m => m.pattern === '**/api/memory/library**');
    mocks[idx] = {
        pattern: '**/api/memory/library**',
        handler: route => {
            const url = new URL(route.request().url());
            const q = url.searchParams.get('q') || '';
            const items = all.items.filter(i => !q || i.content.includes(q));
            return route.fulfill({
                status: 200, contentType: 'application/json',
                body: JSON.stringify({ ...all, items, totalMatched: items.length, totalPages: 1 })
            });
        }
    };
    await openDreamsPage(page, mocks);
    await page.locator('#dreamsTabLibrary').click();

    await page.locator('#dreamsLibrarySearch').fill('咖啡');
    await expect(page.locator('#dreamsLibraryTotal')).toContainText('共 1 条');
    await expect(page.locator('#dreamsLibraryBody')).toContainText('喜欢喝咖啡');
    await expect(page.locator('#dreamsLibraryBody')).not.toContainText('喜欢喝茶');

    // 无匹配：显示「没有符合条件的记录」+ 清除筛选，而不是「暂无短期记忆」
    await page.locator('#dreamsLibrarySearch').fill('不存在的词');
    await expect(page.locator('#dreamsLibraryBody')).toContainText('没有符合条件的记录');
    await page.locator('#dreamsLibraryBody .data-state-clear-filter').click();
    await expect(page.locator('#dreamsLibraryTotal')).toContainText('共 2 条');
    await expect(page.locator('#dreamsLibraryBody')).toContainText('喜欢喝茶');
});

test('MX-09 翻页切换上一页/下一页', async ({ page }) => {
    const mk = (id, content) => ({
        id, content, importance: 0.5, score: 0.5, recallCount: 0, uniqueQueries: 0,
        origin: 'AGENT', source: 'session_summary', promoted: false, userConfirmed: false,
        rejected: false, createdAt: '2026-09-25T10:00:00Z', tags: []
    });
    const mocks = mockBackend();
    const idx = mocks.findIndex(m => m.pattern === '**/api/memory/library**');
    mocks[idx] = {
        pattern: '**/api/memory/library**',
        handler: route => {
            const url = new URL(route.request().url());
            const page = Number(url.searchParams.get('page') || '1');
            const pageSize = Number(url.searchParams.get('pageSize') || '20');
            const allItems = Array.from({ length: 25 }, (_, i) => mk(`m-${i + 1}`, `条目 ${i + 1}`));
            const from = (page - 1) * pageSize;
            const items = allItems.slice(from, from + pageSize);
            return route.fulfill({
                status: 200, contentType: 'application/json',
                body: JSON.stringify({
                    type: 'short_term', counts: { short_term: 25, long_term: 26, archived: 40 },
                    items, page, pageSize, totalMatched: 25, totalPages: 2
                })
            });
        }
    };
    await openDreamsPage(page, mocks);
    await page.locator('#dreamsTabLibrary').click();

    await expect(page.locator('#dreamsLibraryTotal')).toContainText('共 25 条');
    await expect(page.locator('#dreamsLibraryPageInfo')).toContainText('第 1 / 2 页');
    await expect(page.locator('#dreamsLibraryBody')).toContainText('条目 1');
    await expect(page.locator('#dreamsLibraryPrev')).toBeDisabled();

    await page.locator('#dreamsLibraryNext').click();
    await expect(page.locator('#dreamsLibraryPageInfo')).toContainText('第 2 / 2 页');
    await expect(page.locator('#dreamsLibraryBody')).toContainText('条目 21');
    await expect(page.locator('#dreamsLibraryNext')).toBeDisabled();
});

test('MX-10 设置页可修改整理时间与时区', async ({ page }) => {
    await openDreamsPage(page, mockBackend());
    await page.locator('#dreamsTabSettings').click();
    await expect(page.locator('#dreamsScheduleEditBtn')).toBeVisible();

    let sentBody = null;
    await page.route('**/api/memory/dreaming/schedule', async route => {
        sentBody = route.request().postDataJSON();
        await route.fulfill({
            status: 200, contentType: 'application/json',
            body: JSON.stringify({ frequency: '0 4 * * *', timezone: 'Asia/Shanghai', enabled: true, message: '整理计划已保存' })
        });
    });

    await page.locator('#dreamsScheduleEditBtn').click();
    await expect(page.locator('#modal')).toBeVisible();
    await page.locator('#dreamsScheduleTime').fill('04:00');
    await page.locator('#dreamsScheduleTimezone').selectOption('Asia/Shanghai');
    await page.locator('#modalConfirm').click();

    await expect.poll(() => sentBody).toEqual({ frequency: '04:00', timezone: 'Asia/Shanghai' });
    await expect(page.locator('.toast')).toContainText('整理计划已保存');
});

test('MX-10 自定义计划打开编辑器不覆盖并说明', async ({ page }) => {
    const memory = memoryStatus({
        schedule: Object.assign(memoryStatus().schedule, { frequency: '15 4 * * 1-5' })
    });
    await openDreamsPage(page, mockBackend({ memory }));
    await page.locator('#dreamsTabSettings').click();
    await page.locator('#dreamsScheduleEditBtn').click();

    await expect(page.locator('#modalBody')).toContainText('自定义计划');
    await expect(page.locator('#dreamsScheduleTime')).toHaveValue('');
    await page.locator('#modalCancel').click();
});

test('MX-11 设置页常用设置优先，阶段说明后置且可折叠', async ({ page }) => {
    await openDreamsPage(page, mockBackend());
    await page.locator('#dreamsTabSettings').click();

    // 启停开关在阶段说明之前（常用设置优先）
    const enabledBeforePhases = await page.evaluate(() => {
        const enabled = document.getElementById('dreamsEnabledToggle');
        const phases = document.getElementById('dreamsPhasesDetails');
        return (enabled.compareDocumentPosition(phases) & Node.DOCUMENT_POSITION_FOLLOWING) !== 0;
    });
    expect(enabledBeforePhases).toBe(true);
    // 阶段说明是 details（可折叠）且默认展开
    await expect(page.locator('#dreamsPhasesDetails')).toBeVisible();
    await expect(page.locator('#dreamsPhases')).toBeVisible();
});

test('MX-11 记忆库与决策子标签维护 aria-selected', async ({ page }) => {
    await openDreamsPage(page, mockBackend());
    await page.locator('#dreamsTabLibrary').click();
    await expect(page.locator('[data-dreams-library="short_term"]')).toHaveAttribute('aria-selected', 'true');
    await expect(page.locator('[data-dreams-library="long_term"]')).toHaveAttribute('aria-selected', 'false');

    await page.locator('#dreamsTabActivity').click();
    await page.locator('[data-dreams-activity="decisions"]').click();
    await expect(page.locator('[data-dreams-review="all"]')).toHaveAttribute('aria-selected', 'true');
});

test('MX-11 一级标签支持方向键/Home/End 与 roving tabindex', async ({ page }) => {
    await openDreamsPage(page, mockBackend());

    // roving tabindex：整组只留一个"站"，其余靠方向键走。
    await expect(page.locator('#dreamsTabOverview')).toHaveAttribute('tabindex', '0');
    await expect(page.locator('#dreamsTabLibrary')).toHaveAttribute('tabindex', '-1');

    await page.locator('#dreamsTabOverview').focus();
    await page.keyboard.press('ArrowRight');
    await expect(page.locator('#dreamsTabLibrary')).toBeFocused();
    await expect(page.locator('#dreamsTabLibrary')).toHaveAttribute('aria-selected', 'true');
    await expect(page.locator('#dreamsTabLibrary')).toHaveAttribute('tabindex', '0');
    await expect(page.locator('#dreamsTabOverview')).toHaveAttribute('tabindex', '-1');

    // 循环：末位 → 首位
    await page.keyboard.press('ArrowLeft');
    await expect(page.locator('#dreamsTabOverview')).toBeFocused();

    await page.keyboard.press('End');
    await expect(page.locator('#dreamsTabSettings')).toBeFocused();
    await expect(page.locator('#dreamsViewSettings')).toBeVisible();
    await page.keyboard.press('Home');
    await expect(page.locator('#dreamsTabOverview')).toBeFocused();
});

test('MX-11 方向键不抢搜索框按键，二级标签同样可达', async ({ page }) => {
    await openDreamsPage(page, mockBackend());
    await page.locator('#dreamsTabLibrary').click();

    // 监听挂在 tablist 上而非 document：搜索框里的方向键必须还是光标移动。
    await page.locator('#dreamsLibrarySearch').fill('偏好');
    await page.locator('#dreamsLibrarySearch').focus();
    await page.keyboard.press('ArrowLeft');
    await expect(page.locator('#dreamsLibrarySearch')).toBeFocused();

    await page.locator('#dreamsTabActivity').click();
    await expect(page.locator('#dreamsActivityTabJournal')).toHaveAttribute('aria-selected', 'true');
    await page.locator('#dreamsActivityTabJournal').focus();
    await page.keyboard.press('ArrowRight');
    await expect(page.locator('#dreamsActivityTabDecisions')).toBeFocused();
    await expect(page.locator('#dreamsActivityDecisions')).toBeVisible();
    // 面板与标签互相指认（读屏要能把"活动记录"和它的面板对上）。
    await expect(page.locator('#dreamsActivityJournal'))
        .toHaveAttribute('aria-labelledby', 'dreamsActivityTabJournal');
    await expect(page.locator('#dreamsActivityTabDecisions'))
        .toHaveAttribute('aria-controls', 'dreamsActivityDecisions');
});

test('MX-11 窄屏触屏把可点控件抬到 44px 热区', async ({ page }) => {
    await page.setViewportSize({ width: 390, height: 844 });
    await openDreamsPage(page, mockBackend());

    // 只量可见控件：隐藏视图里的元素高度是 0，量了没有意义。
    const heightsOf = (selectors) => page.evaluate((pairs) => {
        const out = {};
        for (const [name, selector] of pairs) {
            const el = Array.from(document.querySelectorAll(selector))
                .find(node => node.getBoundingClientRect().height > 0);
            out[name] = el ? el.getBoundingClientRect().height : null;
        }
        return out;
    }, selectors);

    const assertAll = (heights) => {
        for (const [name, height] of Object.entries(heights)) {
            expect(height, `${name} 热区不足 44px`).toBeGreaterThanOrEqual(44);
        }
    };

    assertAll(await heightsOf([
        ['overviewSmallBtn', '#page-dreams .btn-sm'],
        ['overviewTextBtn', '#page-dreams .btn-text']
    ]));

    // 记忆库工具行（搜索框 / 排序下拉）同样要够大。
    await page.locator('#dreamsTabLibrary').click();
    assertAll(await heightsOf([
        ['librarySearch', '#dreamsLibrarySearch'],
        ['librarySelect', '#dreamsLibrarySort']
    ]));

    // 抬热区不得把整页撑出横向滚动。
    const overflow = await page.evaluate(() =>
        document.documentElement.scrollWidth - document.documentElement.clientWidth);
    expect(overflow).toBeLessThanOrEqual(1);
});
