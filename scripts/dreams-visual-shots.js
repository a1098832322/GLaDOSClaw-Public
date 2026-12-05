/**
 * 视觉证据采集：记忆与梦境页面，三主题 × 两视口 × 四视图（MX-12 看图验收）。
 *
 * <p>用途是给有视觉的模型/人工审视提供统一目录下的截图，不做断言、不进回归套件。
 * 输出目录默认 {@code /tmp/dreams-visual-20261009}，可用 {@code SHOT_DIR} 覆盖。</p>
 *
 * <p>用法：本脚本自行拉起静态服务器，直接执行 {@code node scripts/dreams-visual-shots.js}。</p>
 */
const { chromium } = require('@playwright/test');
const { spawn } = require('child_process');
const fs = require('fs');
const path = require('path');

const PORT = 4187;
const BASE = `http://127.0.0.1:${PORT}`;
const OUT = process.env.SHOT_DIR || '/tmp/dreams-visual-20261009';

const THEMES = [
    { key: 'light', appearance: { version: 2, colorScheme: 'light', minimalAppearance: false } },
    { key: 'dark', appearance: { version: 2, colorScheme: 'dark', minimalAppearance: false } },
    { key: 'minimal', appearance: { version: 2, colorScheme: 'light', minimalAppearance: true } }
];
const VIEWPORTS = [
    { key: '1440', width: 1440, height: 900 },
    { key: '390', width: 390, height: 844 }
];
const VIEWS = [
    { key: 'overview', tab: '#dreamsTabOverview' },
    { key: 'library', tab: '#dreamsTabLibrary' },
    { key: 'activity', tab: '#dreamsTabActivity' },
    { key: 'settings', tab: '#dreamsTabSettings' }
];

// 预置「引导已看过/已跳过」标记，避免首次引导浮层遮挡正文。
const GUIDE_DISMISS = {
    'glados_embedded_guide_v1': {
        owner: { version: '2026-09-13.v1', enabled: true, hasChoice: true, started: true, dismissed: true, currentTask: 'provider', completed: ['provider', 'model', 'activate', 'chat', 'security-audit'] }
    },
    'glados_page_guide_v1': { owner: { seen: { dreams: true } } }
};

function memoryStatus() {
    return {
        stats: { structured_entries: 12, topics_count: 2, promotion_candidates: 1 },
        dreaming: {
            lastRunStatus: 'completed', lastRunMessage: '',
            diaryFile: '/tmp/workspace/DREAMS.md',
            metrics: { opsApplied: 3, rewriteRejections: 1, promotions: 2, appendFallbackEntries: 0, phaseLightMs: 12, phaseRemMs: 8, phaseDeepMs: 640 }
        },
        schedule: {
            enabled: true, frequency: '0 3 * * *', nextRunAtMs: 1789000000000,
            lastRunAtMs: 1788900000000, lastRunStatus: 'completed', lastRunMessage: '',
            sweepInFlight: false, schedulingState: 'scheduled', phase: { deep: 'completed' }
        },
        excludedSessions: { 'web:secret': 'forgotten' },
        capabilities: { backfill: true, reset: true, clearGrounded: true },
        optimization: {
            enabled: true, autoApplyOptimization: false, pendingSuggestions: 1, activeOptimization: false,
            note: '未启用自动采用：系统会生成优化建议，等待你确认后才生效。'
        },
        diary: '# Dream Diary\n## Deep Sleep - 2026-09-14T05:52:29.920467Z\n\n- Outcome: completed\n',
        timezone: 'Asia/Shanghai'
    };
}

const FIXTURES = {
    '/api/auth/check': { authenticated: true, authEnabled: false },
    '/api/memory': memoryStatus(),
    '/api/memory/automation': {
        mode: 'shadow', tier: 'conservative', shadowEnabled: true, writesMemory: false,
        strategyVersion: '3ff6852f3083',
        thresholds: { minScore: 0.75, minRecallCount: 3, minUniqueQueries: 2, minStabilityDays: 3, maxPromotionsPerRun: 5, maxPromotionsPerDay: 20, maxContentChars: 500 },
        availableTiers: ['conservative', 'balanced', 'eager'],
        summary: { total: 1, wouldPromote: 1, keepObserving: 0, needsConfirmation: 0, blocked: 0 },
        recentDecisions: [{
            entryId: 'm-9', decision: 'WOULD_PROMOTE', reason: 'meets_automation_policy',
            score: 0.83, contentPreview: '用户偏好：先看重点', contentChars: 12,
            recordedAt: '2026-09-27T21:00:00Z', operator: 'auto:shadow', strategyVersion: '3ff6852f3083', rollbackStatus: 'not_applicable'
        }]
    },
    '/api/memory/library': {
        type: 'short_term', counts: { short_term: 2, long_term: 26, archived: 40 },
        page: 1, pageSize: 20, totalMatched: 2, totalPages: 1,
        items: [
            { id: 'm-1', content: '用户偏好：需求文档先看重点', importance: 0.9, score: 0.82, recallCount: 2, uniqueQueries: 1, origin: 'AGENT', source: 'session_summary', promoted: false, userConfirmed: false, rejected: false, createdAt: '2026-09-25T10:00:00Z', lastRecalledAt: '2026-09-25T12:00:00Z', tags: [] },
            { id: 'm-2', content: '第二条候选', importance: 0.6, score: 0.5, recallCount: 0, uniqueQueries: 0, origin: 'AGENT', source: 'session_summary', promoted: false, userConfirmed: false, rejected: false, tags: [] }
        ]
    },
    '/api/memory/review-summary': { counts: { memory: 2, prompt: 1, tool: 3, toolApproved: 2, total: 6 } },
    '/api/memory/review-items': {
        type: 'all', counts: { memory: 2, prompt: 1, tool: 3, toolApproved: 2, total: 6 },
        items: [
            { id: 'm-1', type: 'memory', title: '用户偏好待确认', status: 'pending', origin: 'AGENT', recallCount: 2, score: 0.7 },
            { id: 'p-1', type: 'prompt', title: '优化工具调用失败时的参数说明', status: 'pending', strategy: 'self-reflection' },
            { id: 't-1', type: 'tool', title: 'workspace.read_file 参数边界不清', status: 'pending', toolName: 'workspace.read_file', evidenceCount: 3, impactScore: 0.2, decisionRequired: true }
        ]
    },
    '/api/memory/diary/today': {
        date: '2026-09-25',
        diary: {
            date: '2026-09-25', status: 'COMPLETED', timezone: 'Asia/Shanghai', version: 2,
            generatedAt: '2026-09-25T15:10:00Z', sourceScope: 'WEB_MAIN_CHAT_ONLY',
            coveredSessionCount: 6, excludedSessionCount: 1, message: '',
            topics: [{ content: '专家团菜单与专家身份 Prompt', sourceSessionKey: 'web:a', sourceTitle: '专家团需求会话', sourceTurn: 12 }],
            decisions: [{ content: '专家团是菜单容器，专家是可选择的预置身份。', sourceSessionKey: 'web:a', sourceTitle: '专家团需求会话', sourceTurn: 12 }],
            preferences: [],
            reflections: [{ type: 'user_correction', content: '已纠正概念混淆。', sourceSessionKey: 'web:a', sourceTitle: '专家团需求会话', sourceTurn: 8 }],
            followUps: [],
            sources: [{ sessionKey: 'web:a', titleSnapshot: '专家团需求会话', turnCount: 12, excluded: false }],
            sourceAvailability: { 'web:a': true }, exclusions: {}
        }
    },
    '/api/memory/reflections': {
        counts: { pending: 1, confirmed: 0, ignored: 0 },
        items: [{ id: 'r-1', type: 'user_correction', content: '已纠正概念混淆。', status: 'pending', sourceSessionKey: 'web:a', sourceTitle: '专家团需求会话', sourceTurn: 8, evidenceLevel: '用户明确纠正', sourceAvailable: true }]
    },
    '/api/memory/backfill/preview': { operation: 'backfill-preview', affected: 0, archivedTotal: 5, wouldWrite: 3, skipped: 2, note: '回填操作不直接修改 MEMORY.md' }
};

async function main() {
    fs.mkdirSync(OUT, { recursive: true });
    const server = spawn('node', ['scripts/static-web-server.js'], {
        cwd: path.join(__dirname, '..'),
        env: { ...process.env, GLADOS_WEB_TEST_PORT: String(PORT) },
        stdio: 'ignore'
    });
    await new Promise(resolve => setTimeout(resolve, 800));

    const browser = await chromium.launch();

    for (const theme of THEMES) {
        // 每个主题用全新 context：主题标记不跨主题串扰（addInitScript 会累积覆盖）
        const context = await browser.newContext({ deviceScaleFactor: 1 });
        const page = await context.newPage();
        await page.addInitScript(({ appearance, guides }) => {
            localStorage.setItem('glados_appearance', JSON.stringify(appearance));
            localStorage.removeItem('glados_theme');
            for (const [key, value] of Object.entries(guides)) {
                localStorage.setItem(key, JSON.stringify(value));
            }
        }, { appearance: theme.appearance, guides: GUIDE_DISMISS });

        await page.route('**/api/**', async route => {
            const pathname = new URL(route.request().url()).pathname;
            const body = FIXTURES[pathname];
            await route.fulfill({
                status: body === undefined ? 404 : 200,
                contentType: 'application/json',
                body: JSON.stringify(body === undefined ? {} : body)
            });
        });

        for (const vp of VIEWPORTS) {
            await page.setViewportSize({ width: vp.width, height: vp.height });
            for (const view of VIEWS) {
                await page.goto(BASE + '/#dreams', { waitUntil: 'domcontentloaded' });
                await page.evaluate(() => window.app && window.app.loadDreamsPage && window.app.loadDreamsPage());
                await page.waitForTimeout(500);
                // 显式切到目标视图（含概览），避免上次停留的 glados_dreams_view 串档
                await page.locator(view.tab).click().catch(() => {});
                await page.waitForTimeout(500);
                const file = path.join(OUT, `${theme.key}-${vp.key}-${view.key}.png`);
                await page.screenshot({ path: file, fullPage: false });
                console.log('wrote', file);
            }
        }
        await context.close();
    }

    await browser.close();
    server.kill();
}

main().catch(err => {
    console.error(err);
    process.exit(1);
});
