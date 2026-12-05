'use strict';
// TS-08 视觉复现：390×844 下三主题（亮/暗/极简）团队安全弹层的截图。
// 每个主题用独立 context + 单次 addInitScript，确保主题真正生效。
const { chromium } = require('playwright');

const BASE = 'http://127.0.0.1:4173';
const TEAM = { id: 'team-sec', name: 'Security Team 安全团队', memberCount: 2, memberIds: ['leader'], leaderId: 'leader' };

async function stubBackend(page) {
    await page.route(/\/api\//, route => route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify({}) }));
    await page.route('**/api/auth/check', route => route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify({ authenticated: true, authEnabled: true }) }));
    await page.route('**/api/teams', route => route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify({ teams: [TEAM] }) }));
    await page.route('**/api/teams/team-sec', route => route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify(TEAM) }));
    await page.route('**/api/teams/team-sec/chat', route => route.fulfill({
        status: 200, contentType: 'application/json',
        body: JSON.stringify({
            teamId: 'team-sec', teamName: TEAM.name, runStatus: 'RUNNING', runGeneration: 1,
            queueCount: 0, activeTaskCount: 0, scoreRound: { status: 'NONE' },
            members: [
                { id: 'leader', name: '队长', isLeader: true, status: 'idle', configValid: true, queueSize: 0, pendingCount: 0, teamScore: 8.5, model: '', provider: '' },
                { id: 'worker', name: '任务分解师', isLeader: false, status: 'busy', configValid: true, queueSize: 2, pendingCount: 2, teamScore: 7.2, model: '', provider: '' }
            ],
            history: [
                { messageId: 'm1', version: 1, agentId: 'user', agentName: '我', content: '请帮我把这份需求文档整理成任务清单，并分配给合适的成员处理。', timestamp: Date.now() - 60000, direction: 'user' },
                { messageId: 'm2', version: 1, agentId: 'leader', agentName: '队长', content: '收到，我会拆解成任务并分派给团队成员。', timestamp: Date.now() - 30000, direction: 'agent' }
            ]
        })
    }));
    await page.route('**/api/config/agent', route => route.fulfill({
        status: 200, contentType: 'application/json',
        body: JSON.stringify({ security: { approvalMode: 'SMART', fileAccess: 'WORKSPACE_ONLY', auditAi: { enabled: true, model: 'gpt-audit' } } })
    }));
    await page.route('**/api/security/approvals', route => route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify({ approvals: [], auditing: [] }) }));
    await page.route('**/api/security/approvals/grants', route => route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify({ grants: [] }) }));
}

async function main() {
    const browser = await chromium.launch();
    const themes = [
        ['light', 'light', false, 'standard'],
        ['dark', 'dark', false, 'standard'],
        ['minimal', 'light', true, 'standard']
    ];
    for (const [name, scheme, minimal, luxury] of themes) {
        const context = await browser.newContext({ viewport: { width: 390, height: 844 }, colorScheme: scheme });
        await context.addInitScript(([s, m, l]) => {
            localStorage.setItem('glados_appearance', JSON.stringify({ version: 2, colorScheme: s, minimalAppearance: m, luxuryLevel: l }));
            localStorage.removeItem('glados_theme');
        }, [scheme, minimal, luxury]);
        const page = await context.newPage();
        await stubBackend(page);
        await page.goto(BASE + '/#teams');
        await page.waitForSelector('#page-teams');
        await page.locator('[data-team-id="team-sec"]').click();
        await page.waitForSelector('#teamChatMessages .team-msg', { timeout: 5000 }).catch(() => {});
        await page.locator('#teamSecurityTrigger').click();
        await page.waitForSelector('#teamSecurityPopover:not([hidden])', { timeout: 5000 }).catch(() => {});
        await page.waitForTimeout(450);
        const schemeAttr = await page.evaluate(() => document.documentElement.getAttribute('data-color-scheme'));
        const bodyClass = await page.evaluate(() => document.body.className);
        console.log(`[${name}] data-color-scheme=${schemeAttr} body.class=${bodyClass}`);
        await page.screenshot({ path: `test-results/ts08-${name}.png` });
        console.log('saved test-results/ts08-' + name + '.png');
        await context.close();
    }
    await browser.close();
}

main().catch(err => { console.error(err); process.exit(1); });
