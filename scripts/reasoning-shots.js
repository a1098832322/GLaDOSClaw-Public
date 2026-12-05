/**
 * 视觉证据采集：三主题 × 四尺寸，主对话输入区（UI-06 §H 六个状态）。
 *
 * <p>用途是给人工审视提供统一目录下的截图，不做断言、不进回归套件。
 * 输出目录默认 {@code docs/screenshots/reasoning-2.5.x/h}（§H 整改轮），
 * 可用 {@code SHOT_DIR} 覆盖。</p>
 *
 * <p>状态：{@code idle}（静止）/ {@code hover}（悬停附件入口）/
 * {@code focus}（键盘焦点在思考触发器）/ {@code multiline}（多行输入撑高）/
 * {@code open}（弹层展开）/ {@code popover-zoom}（弹层局部放大）。</p>
 *
 * <p>用法：先启动静态服务器（{@code node scripts/static-web-server.js}），
 * 再执行 {@code node scripts/reasoning-shots.js}。</p>
 */
const { chromium } = require('@playwright/test');
const fs = require('fs');
const path = require('path');

const OUT = process.env.SHOT_DIR || path.join(__dirname, '..', 'docs', 'screenshots', 'reasoning-2.5.x', 'h');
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
    { key: '768', width: 768, height: 800 },
    { key: '375', width: 375, height: 720 }
];

/**
 * 复杂背景会话。
 *
 * 设计文档 §G 要求菜单必须在密集聊天文字、深色代码块、彩色图片和强明暗反差内容
 * 背后展开：空白会话看不出"背景文字是否透出干扰选项"，所以这里预置一段真实感内容。
 *
 * 说明：这里用文字与代码块制造高密度、强反差背景；"彩色图片"场景需要真实附件，
 * 静态夹具无法诚实模拟，因此不伪造一张图冒充已覆盖。
 */
const BACKGROUND_MESSAGES = [
    { role: 'user', content: '帮我检查这段配置的作用范围，顺便说明会不会影响在跑的任务。'.repeat(3) },
    {
        role: 'assistant',
        content: '先给结论：只影响新建任务，在跑的轮次沿用旧配置。\n\n'
            + '```java\n'
            + 'if (generation != capturedGeneration) {\n'
            + '    throw new IllegalStateException("snapshot mismatch");\n'
            + '}\n'
            + '```\n\n'
            + '```json\n'
            + '{"thinking_protocol": "reasoning_effort", "thinking_levels": ["low", "medium", "high"]}\n'
            + '```\n\n'
            + '再补一段长说明，用来制造密集文字背景：' + '这段文字用于压满弹层背后的可读区域。'.repeat(30)
    },
    { role: 'user', content: '那我把档位调到 high 会立刻生效吗？' },
    {
        role: 'assistant',
        content: '本轮生效，历史消息保留各自的设置快照。' + '背景文字继续铺满。'.repeat(40)
    },
    { role: 'user', content: '再确认一遍边界情况。' },
    {
        role: 'assistant',
        content: '```text\n' + '背景代码块，用于验证深色底与菜单的对比。\n'.repeat(20) + '```\n'
            + '最后一段密集说明。'.repeat(30)
    }
];

const FIXTURES = {
    '/api/auth/check': { authenticated: true, authEnabled: false },
    '/api/providers': [{ name: 'openai', authorized: true }],
    '/api/models': MODELS,
    '/api/config/model': {
        provider: 'openai', model: 'reasoning-model', thinkingEnabled: false, thinkingLevel: 'medium'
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
                localStorage.setItem('glados_appearance', JSON.stringify(value));
                localStorage.removeItem('glados_theme');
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
            // 会话历史单独匹配：请求里的会话 key 会被 encodeURIComponent 编码。
            await page.route('**/api/sessions/**', route => route.fulfill({
                status: 200,
                contentType: 'application/json',
                body: JSON.stringify(BACKGROUND_MESSAGES)
            }));
            await page.goto(BASE);
            await page.locator('#chatInput').waitFor({ state: 'visible' });
            // 等历史渲染完成，确保弹层背后确有密集文字与代码块。
            await page.locator('.message-reasoning-info, .chat-message, .message').first()
                .waitFor({ state: 'visible', timeout: 5000 }).catch(() => {});
            await page.waitForTimeout(400);

            const prefix = path.join(OUT, `${theme.key}-${size.key}`);
            await page.screenshot({ path: `${prefix}-idle.png`, fullPage: false });

            // hover：悬停附件入口，确认"极轻局部底色"确实出现且不重新长出边框。
            await page.locator('#uploadBtn').hover();
            await page.waitForTimeout(150);
            await page.screenshot({ path: `${prefix}-hover.png`, fullPage: false });

            // 键盘焦点：焦点环必须可辨，不能用全局 outline:none 抹掉。
            await page.locator('#chatReasoningTrigger').focus();
            await page.waitForTimeout(150);
            await page.screenshot({ path: `${prefix}-focus.png`, fullPage: false });

            // 多行输入：面板撑高后工具栏仍在、不溢出。
            await page.locator('#chatInput').fill(
                '第一行：帮我梳理这次改动的影响面\n第二行：列出所有受影响的调用方\n第三行：给出回滚步骤');
            await page.waitForTimeout(150);
            await page.screenshot({ path: `${prefix}-multiline.png`, fullPage: false });

            // 弹层展开：菜单仍是高遮蔽前景。
            await page.locator('#chatReasoningTrigger').click();
            await page.waitForTimeout(250);
            await page.screenshot({ path: `${prefix}-open.png`, fullPage: false });

            const overflow = await page.evaluate(
                () => document.documentElement.scrollWidth - document.documentElement.clientWidth);

            // 把菜单背后的一小块放大截图，供"背景文字是否透出干扰选项"逐张审视。
            const popoverBox = await page.locator('#chatReasoningPopover').boundingBox();
            if (popoverBox) {
                const clip = {
                    x: Math.max(0, Math.floor(popoverBox.x) - 24),
                    y: Math.max(0, Math.floor(popoverBox.y) - 24),
                    width: Math.min(size.width, Math.ceil(popoverBox.width) + 48),
                    height: Math.min(size.height, Math.ceil(popoverBox.height) + 48)
                };
                await page.screenshot({ path: `${prefix}-popover-zoom.png`, clip, animations: 'disabled' });
            }

            console.log(`${theme.key}/${size.key} overflow=${overflow}`);
            await context.close();
        }
    }
    await browser.close();
    console.log('shots ->', OUT);
})();
