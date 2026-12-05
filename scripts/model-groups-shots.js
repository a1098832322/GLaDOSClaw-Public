/**
 * 视觉证据采集：三主题 × 四尺寸，模型页（UI-07 分组布局）。
 *
 * <p>只做截图，不做断言、不进回归套件。输出目录
 * {@code docs/screenshots/reasoning-2.5.x/h/models}，可用 {@code SHOT_DIR} 覆盖。</p>
 *
 * <p>状态：{@code idle}（静止，含底部“当前配置已保存”与禁用的保存按钮）/
 * {@code dirty}（改档位后的“有未保存修改”与可用的保存按钮）。</p>
 */
const { chromium } = require('@playwright/test');
const fs = require('fs');
const path = require('path');

const OUT = process.env.SHOT_DIR || path.join(__dirname, '..', 'docs', 'screenshots', 'reasoning-2.5.x', 'h', 'models');
const BASE = 'http://127.0.0.1:4173';

const MODELS = [{
    name: 'reasoning-model', provider: 'openai', model: 'reasoning-model', authorized: true,
    supportsThinking: true, thinkingProtocol: 'reasoning_effort',
    thinkingLevels: ['low', 'medium', 'high'], thinkingDefaultLevel: 'medium',
    thinkingCanDisable: true, thinkingDisableValue: 'none'
}];

const THEMES = [
    { key: 'light', appearance: { version: 2, colorScheme: 'light', minimalAppearance: false } },
    { key: 'dark', appearance: { version: 2, colorScheme: 'dark', minimalAppearance: false } },
    { key: 'minimal', appearance: { version: 2, colorScheme: 'light', minimalAppearance: true } }
];

const SIZES = [
    { key: '1440', width: 1440, height: 900 },
    { key: '1024', width: 1024, height: 800 },
    { key: '720', width: 720, height: 900 },
    { key: '375', width: 375, height: 812 }
];

const FIXTURES = {
    '/api/auth/check': { authenticated: true, authEnabled: false },
    '/api/providers': [{ name: 'openai', authorized: true }],
    '/api/models': MODELS,
    '/api/config/model': {
        provider: 'openai', model: 'reasoning-model', visionModel: '', subagentModel: '',
        thinkingEnabled: true, thinkingLevel: 'high'
    },
    '/api/config/agent': { workspace: '/app/working', feedbackServerUrl: '' },
    '/api/token-stats': { totalPromptTokens: 0, totalCompletionTokens: 0, byModel: [], byDate: [] },
    '/api/team/config': { enabled: false },
    '/api/teams': { teams: [] },
    '/api/cron': [],
    '/api/sessions': [],
    '/api/skills': [],
    '/api/plugins': { plugins: [], nodeAvailable: true },
    '/api/plugins/marketplace': [],
    '/api/mcp': { enabled: true, servers: [] },
    '/api/agents': { agents: [] },
    '/api/channels': [],
    '/api/feedback': [],
    '/api/feedback/all': { list: [] },
    '/api/feedback/version': { version: '2.5.0' },
    '/api/memory': { stats: {}, dreaming: {}, schedule: {}, excludedSessions: [], capabilities: {}, diary: [] },
    '/api/memory/candidates': [],
    '/api/workspace/files': [],
    '/api/update/status': { currentVersion: '2.5.0', updateAvailable: false },
    '/api/reflection/proposals': { proposals: [] },
    '/api/reflection/health': [],
    '/api/reflection/prompt-variants': [],
    '/api/turns/current': { schemaVersion: '1', hasTurn: false, state: 'NONE' },
    '/api/subagents': [],
    '/api/collaborations': [],
    '/api/presence': {}
};

(async () => {
    fs.mkdirSync(OUT, { recursive: true });
    const browser = await chromium.launch();
    for (const theme of THEMES) {
        for (const size of SIZES) {
            const context = await browser.newContext({
                viewport: { width: size.width, height: size.height },
                deviceScaleFactor: 2
            });
            const page = await context.newPage();
            await page.addInitScript(value => {
                try { localStorage.setItem('glados_appearance', JSON.stringify(value)); } catch (_) { /* 忽略 */ }
            }, theme.appearance);
            await page.route('**/api/**', route => {
                const pathname = new URL(route.request().url()).pathname;
                const body = FIXTURES[pathname];
                return route.fulfill({
                    status: 200,
                    contentType: 'application/json',
                    body: JSON.stringify(body === undefined ? {} : body)
                });
            });
            await page.goto(BASE);
            await page.evaluate(() => { window.location.hash = '#models'; });
            await page.locator('#providersGrid').waitFor({ state: 'visible' });
            await page.waitForTimeout(400);

            const prefix = path.join(OUT, `${theme.key}-${size.key}`);
            await page.screenshot({ path: `${prefix}-idle.png`, fullPage: false });

            // 未保存态：状态文本与按钮可用性同时变化。
            await page.locator('#cfgThinkingLevel').selectOption('low');
            await page.waitForTimeout(200);
            await page.screenshot({ path: `${prefix}-dirty.png`, fullPage: false });

            const overflow = await page.evaluate(
                () => document.documentElement.scrollWidth - document.documentElement.clientWidth);
            console.log(`${theme.key}/${size.key} overflow=${overflow}`);
            await context.close();
        }
    }
    await browser.close();
    console.log('shots ->', OUT);
})();
