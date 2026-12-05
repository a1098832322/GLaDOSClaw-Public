const { test, expect } = require('@playwright/test');
const { installApiFixtures } = require('./support/console-api-fixtures');

/**
 * 针对 UIUX-剩余需求与验收清单 R01–R08 整改项的回归测试。
 *
 * 覆盖：
 * - R03a 坏 JSON 外观配置回退旧值
 * - R03b MCP 开关文案/状态同源
 * - R08  工作空间根目录读取真实后端字段 workspace
 * - R02  本地插件遮罩不被市场请求拖住
 * - R01  会话/模型表格表头不竖排、长 ID 截断、表格可横滚
 * - R06  技能市场搜索框常驻可见、梦境术语有中文释义
 * - R07  未保存离开的“保存并离开”路径只在真实成功时导航
 */

async function bootConsole(page, initStorage = {}) {
    await page.addInitScript(storage => {
        for (const [key, value] of Object.entries(storage)) {
            try { localStorage.setItem(key, value); } catch (_) { /* 忽略 */ }
        }
    }, Object.assign({ glados_theme: 'light' }, initStorage));
    await installApiFixtures(page);
    await page.goto('/');
    await expect(page.locator('#themeToggle')).toBeVisible();
}

async function openPage(page, name, readySelector) {
    await page.evaluate(target => { window.location.hash = '#' + target; }, name);
    // 就绪以关键元素挂载为准（partial 重注入完成）；部分选择器是视觉隐藏的
    // 开关 input，用 toBeAttached 而非 toBeVisible；后续断言均自动等待。
    if (readySelector) await expect(page.locator(readySelector)).toBeAttached();
}

test.describe('R03a 外观损坏配置回退', () => {
    test('坏 JSON 的新格式回退到有效旧主题，而不是默认 system', async ({ page }) => {
        // glados_appearance 是坏 JSON，glados_theme 是 dark：首屏应解析为暗色。
        await bootConsole(page, {
            glados_theme: 'dark',
            glados_appearance: '{broken json!!'
        });
        const resolved = await page.evaluate(() => ({
            dark: document.documentElement.classList.contains('dark-theme'),
            scheme: document.documentElement.dataset.colorScheme
        }));
        expect(resolved.dark, '坏 JSON 后应回退到旧 dark 主题').toBe(true);
        expect(resolved.scheme).toBe('dark');
    });

    test('坏 JSON 的新格式回退到旧 minimal 偏好', async ({ page }) => {
        await bootConsole(page, {
            glados_theme: 'minimal',
            glados_appearance: 'not-json'
        });
        const resolved = await page.evaluate(() => ({
            minimal: document.documentElement.classList.contains('minimal-mode'),
            scheme: document.documentElement.dataset.colorScheme
        }));
        expect(resolved.minimal, '坏 JSON 后应回退到旧 minimal 偏好').toBe(true);
        expect(resolved.scheme).toBe('light');
    });
});

test.describe('R03b MCP 开关状态同源', () => {
    test('启用状态时开关文案与 checked 一致', async ({ page }) => {
        await bootConsole(page);
        await openPage(page, 'mcp', '#mcpEnabledToggle');
        await expect(page.locator('#mcpEnabledToggle')).toBeChecked();
        await expect(page.locator('#mcpEnabledToggle')).toHaveAttribute('aria-checked', 'true');
        await expect(page.locator('#mcpEnabledToggleText')).toHaveText('MCP 已启用');
    });

    test('禁用状态时文案同步为已禁用', async ({ page }) => {
        await bootConsole(page, { glados_theme: 'light' });
        await page.route('**/api/mcp', route => route.fulfill({
            status: 200,
            contentType: 'application/json',
            body: JSON.stringify({ enabled: false, servers: [] })
        }));
        await openPage(page, 'mcp', '#mcpEnabledToggle');
        await expect(page.locator('#mcpEnabledToggle')).not.toBeChecked();
        await expect(page.locator('#mcpEnabledToggleText')).toHaveText('MCP 已禁用');
    });

    test('切换失败回滚到已确认状态，不展示虚假成功', async ({ page }) => {
        let failPut = true;
        await bootConsole(page);
        await page.route('**/api/mcp', route => {
            // 总开关走 PUT；POST 是「添加服务器」，这里绝不能接受，
            // 否则方法用错也会被测试放过（历史缺陷正是这样被掩盖的）。
            if (route.request().method() === 'PUT' && failPut) {
                return route.fulfill({ status: 500, contentType: 'application/json', body: JSON.stringify({ error: '模拟失败' }) });
            }
            return route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify({ enabled: true, servers: [] }) });
        });
        await openPage(page, 'mcp', '#mcpEnabledToggle');

        await page.locator('#mcpEnabledToggle').evaluate(el => el.click());
        // 失败后应回到之前“已启用”的已确认状态
        await expect(page.locator('#mcpEnabledToggle')).toBeChecked();
        await expect(page.locator('#mcpEnabledToggleText')).toHaveText('MCP 已启用');
        await expect(page.locator('#mcpEnabledRestartHint')).toBeHidden();
    });

    test('总开关用 PUT 保存，并在重载后保持关闭', async ({ page }) => {
        let enabled = true;
        const writes = [];
        await bootConsole(page);
        await page.route('**/api/mcp', route => {
            const method = route.request().method();
            if (method === 'PUT') {
                writes.push(route.request().postDataJSON());
                enabled = route.request().postDataJSON().enabled;
                return route.fulfill({
                    status: 200, contentType: 'application/json',
                    body: JSON.stringify({ success: true, message: 'MCP 配置已保存' })
                });
            }
            if (method === 'POST') {
                // 添加服务器的路由：总开关请求打到这里就是缺陷复现。
                return route.fulfill({
                    status: 400, contentType: 'application/json',
                    body: JSON.stringify({ error: 'Server name is required' })
                });
            }
            return route.fulfill({
                status: 200, contentType: 'application/json',
                body: JSON.stringify({ enabled, servers: [] })
            });
        });
        await openPage(page, 'mcp', '#mcpEnabledToggle');
        await expect(page.locator('#mcpEnabledToggleText')).toHaveText('MCP 已启用');

        await page.locator('#mcpEnabledToggle').evaluate(el => el.click());

        await expect(page.locator('#mcpEnabledToggleText')).toHaveText('MCP 已禁用');
        expect(writes).toEqual([{ enabled: false }]);
        // 如实说明生效时机：配置已保存，工具集的注册状态在重启后与开关一致。
        await expect(page.locator('#mcpEnabledRestartHint')).toBeVisible();
        await expect(page.locator('#mcpEnabledRestartHint')).toContainText('重启');

        await page.reload();
        await expect(page.locator('#mcpEnabledToggle')).not.toBeChecked();
        await expect(page.locator('#mcpEnabledToggleText')).toHaveText('MCP 已禁用');
        expect(writes).toEqual([{ enabled: false }]);
    });
});

test.describe('R08 工作空间根目录', () => {
    test('读取真实后端字段 workspace 显示根目录', async ({ page }) => {
        // 测试桩已按后端 GET /api/config/agent 返回 { workspace: ... }。
        await bootConsole(page);
        await openPage(page, 'workspace', '#workspaceFiles');
        await expect(page.locator('#workspacePath')).toHaveText('/app/working');
        const copyValue = await page.locator('#workspacePathCopyBtn').getAttribute('data-copy-value');
        expect(copyValue).toBe('/app/working');
    });

    test('接口未返回时诚实显示未知，不猜测路径', async ({ page }) => {
        await bootConsole(page);
        await page.route('**/api/config/agent', route => route.fulfill({
            status: 200,
            contentType: 'application/json',
            body: JSON.stringify({ workspace: '', feedbackServerUrl: '' })
        }));
        await openPage(page, 'workspace', '#workspaceFiles');
        await expect(page.locator('#workspacePath')).toHaveText('未知（未能读取工作空间配置）');
    });
});

test.describe('R02 插件加载遮罩生命周期', () => {
    test('本地列表渲染完成即收起本地遮罩，不被市场慢请求拖住', async ({ page }) => {
        await bootConsole(page, { glados_theme: 'light' });
        // 本地插件有数据；市场请求被挂起（模拟慢请求）。
        let releaseMarket;
        const gate = new Promise(resolve => { releaseMarket = resolve; });
        await page.route('**/api/plugins', route => route.fulfill({
            status: 200,
            contentType: 'application/json',
            body: JSON.stringify({ plugins: [
                { id: 'qq-bot', name: 'QQ Bot', version: '1.0.0', state: 'enabled', active: true, type: 'bridge' }
            ], nodeAvailable: true })
        }));
        await page.route('**/api/plugins/marketplace', route => gate.then(() => route.fulfill({
            status: 200,
            contentType: 'application/json',
            body: JSON.stringify([])
        })));
        await openPage(page, 'plugins', '#pluginsTableBody');

        // 本地表格已显示数据，且本地遮罩已隐藏（没有被市场请求拖住）。
        await expect(page.locator('#pluginsTableBody')).toContainText('QQ Bot');
        await expect(page.locator('#pluginsLoadingOverlay')).toBeHidden();
        releaseMarket();
    });
});

test.describe('R01 会话/模型表格可读布局', () => {
    test('会话表长 ID 截断展示，完整值在 title 中可查', async ({ page }) => {
        await bootConsole(page);
        await page.route('**/api/sessions', route => route.fulfill({
            status: 200,
            contentType: 'application/json',
            body: JSON.stringify([
                { key: 'web:1757000000000:' + 'x'.repeat(60), messageCount: 5, protected: false }
            ])
        }));
        await openPage(page, 'sessions', '#sessionsTableBody');

        const cell = page.locator('#sessionsTableBody td.col-session-id').first();
        const text = await cell.innerText();
        expect(text.length).toBeLessThan(52);
        expect(text.endsWith('…')).toBe(true);
        const title = await cell.getAttribute('title');
        expect(title.length).toBeGreaterThan(60);
    });

    test('窄屏下表格在容器内横滚，表头不逐字竖排', async ({ page }) => {
        await page.setViewportSize({ width: 375, height: 812 });
        await bootConsole(page);
        await openPage(page, 'sessions', '#sessionsTableBody');

        const geometry = await page.evaluate(() => {
            const container = document.querySelector('.sessions-table-container');
            const th = document.querySelector('.sessions-table thead th.col-message-count');
            if (!container || !th) return null;
            return {
                containerOverflowX: getComputedStyle(container).overflowX,
                tableWidth: document.querySelector('.sessions-table').getBoundingClientRect().width,
                containerWidth: container.getBoundingClientRect().width,
                thWidth: th.getBoundingClientRect().width,
                thFontSize: parseFloat(getComputedStyle(th).fontSize),
                thWhiteSpace: getComputedStyle(th).whiteSpace
            };
        });
        expect(geometry, '应能找到表格容器').not.toBeNull();
        expect(['auto', 'scroll']).toContain(geometry.containerOverflowX);
        expect(geometry.tableWidth, '窄屏表格应宽于容器以允许横滚').toBeGreaterThan(geometry.containerWidth);
        expect(geometry.thWidth, '表头列宽应大于单字宽度，避免逐字竖排').toBeGreaterThan(geometry.thFontSize * 2);
        expect(geometry.thWhiteSpace, '表头不应允许逐字断行').toBe('nowrap');
    });

    test('模型管理表操作列在横向滚动时吸底右侧可达', async ({ page }) => {
        for (const viewport of [
            { label: '1080p', width: 1920, height: 1080 },
            { label: '2K', width: 2560, height: 1440 },
            { label: '4K', width: 3840, height: 2160 }
        ]) {
            await page.setViewportSize(viewport);
            await bootConsole(page);
            await openPage(page, 'model-management', '#modelsMgmtTableBody');

            const sticky = await page.evaluate(() => {
                const actionCell = document.querySelector('#page-model-management .sessions-table td:last-child');
                if (!actionCell) return null;
                return getComputedStyle(actionCell).position;
            });
            expect(sticky, `${viewport.label} 操作列应为 sticky，横向滚动时保持可达`).toBe('sticky');
        }
    });
});

test.describe('R06 技能市场搜索与术语释义', () => {
    test('技能市场搜索框默认可见，无需点击图标', async ({ page }) => {
        await bootConsole(page);
        await openPage(page, 'skill-marketplace', '#skillSearchInput');
        const visible = await page.evaluate(() => {
            const box = document.getElementById('marketplaceSearchBox');
            return box ? { width: box.getBoundingClientRect().width, opacity: getComputedStyle(box).opacity } : null;
        });
        expect(visible).not.toBeNull();
        expect(visible.width).toBeGreaterThan(100);
        expect(Number(visible.opacity)).toBeGreaterThan(0.9);
    });

    test('技能市场首屏成功结果在切屏返回时直接复用，不重复请求', async ({ page }) => {
        let marketCalls = 0;
        await bootConsole(page);
        await page.route('**/api/skill-marketplace/config', route => route.fulfill({
            status: 200,
            contentType: 'application/json',
            body: JSON.stringify({ source: 'clawhub' })
        }));
        await page.route('**/api/skill-marketplace/skills*', route => {
            marketCalls += 1;
            return route.fulfill({
                status: 200,
                contentType: 'application/json',
                body: JSON.stringify([
                    { id: 'cached-skill-a', name: '缓存技能 A', version: '1.0.0', description: '首屏缓存用例', author: 'test', tags: [], status: 'not_installed' },
                    { id: 'cached-skill-b', name: '缓存技能 B', version: '1.0.0', description: '首屏缓存用例', author: 'test', tags: [], status: 'not_installed' }
                ])
            });
        });

        await openPage(page, 'skill-marketplace', '#skillMarketGrid');
        await expect(page.locator('#skillMarketGrid .skill-card')).toHaveCount(2);
        expect(marketCalls).toBe(1);

        await openPage(page, 'workspace', '#workspaceFiles');
        await openPage(page, 'skill-marketplace', '#skillMarketGrid');
        await expect(page.locator('#skillMarketGrid .skill-card')).toHaveCount(2);
        await expect(page.locator('#skillMarketGrid')).toContainText('缓存技能 A');
        expect(marketCalls).toBe(1);
    });

    test('记忆与梦境页面用普通用户文案替代技术术语（DR-12）', async ({ page }) => {
        await bootConsole(page);
        await page.route('**/api/memory', route => route.fulfill({
            status: 200,
            contentType: 'application/json',
            body: JSON.stringify({
                stats: { structured_entries: 1, topics_count: 1, promotion_candidates: 0 },
                dreaming: { metrics: {} },
                schedule: { sweepInFlight: false, phase: {}, enabled: true, lastRunStatus: 'no_candidates' },
                excludedSessions: {}, capabilities: { backfill: true, reset: true, clearGrounded: true },
                diary: '## Deep Sleep - 2026-09-14T05:52:29.920467Z\n- Outcome: degraded\n'
            })
        }));
        await openPage(page, 'dreams', '#dreamsSummaryState');

        // 首屏摘要用普通用户文案，不出现内部状态枚举与原始参数
        // MX-03：启停状态与上次结果已拆分——状态位显示「自动整理：已启用」，
        // 上次结果（no_candidates）应翻译为中文，不裸露内部枚举。
        await expect(page.locator('#dreamsSummaryState')).toContainText('自动整理：已启用');
        await expect(page.locator('#dreamsSummaryResult')).toContainText('无可用候选');
        await expect(page.locator('#dreamsSummaryResult')).not.toContainText('no_candidates');
        const summaryText = await page.locator('#page-dreams').innerText();
        expect(summaryText).not.toContain('晋升候选');
        expect(summaryText).not.toContain('appendFallbackEntries');
        expect(summaryText).not.toContain('snapshotHash');
        expect(summaryText).not.toContain('0 3 * * *');
        // §5.5 重构后默认落在概览：文案仍是普通用户能懂的说法
        expect(summaryText).toContain('需要你决策');
        expect(summaryText).toContain('自动策略');

        // 技术细节折叠在「梦境设置」里，展开后才出现回填/清理操作
        await page.locator('#dreamsTabSettings').click();
        const advanced = page.locator('#dreamsAdvanced');
        await expect(page.locator('#dreamsBackfillBtn')).not.toBeVisible();
        await advanced.locator('summary').click();
        const advancedText = await advanced.innerText();
        expect(advancedText).toContain('将归档记忆摘录到日记');
        expect(advancedText).toContain('移除回填内容');
        expect(advancedText).toContain('清理未使用的回填暂存记忆');

        // 整理记录里的英文相位标题已本地化
        await page.locator('#dreamsRunDetails > summary').click();
        await expect(page.locator('#dreamsDiary')).toContainText('深睡');
    });
});

test.describe('R07 保存并离开', () => {
    test('工作空间脏状态时提供“保存并离开”，真实保存成功才导航', async ({ page }) => {
        let putCount = 0;
        await bootConsole(page);
        await page.route('**/api/workspace/files/SOUL.md', route => {
            if (route.request().method() === 'PUT') {
                putCount += 1;
                return route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify({}) });
            }
            return route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify({ content: '# SOUL\n\n示例内容\n' }) });
        });
        await openPage(page, 'workspace', '#workspaceFiles');
        await page.locator('.file-card').first().click();
        await page.locator('#editorContent').fill('未保存的修改内容');

        await page.evaluate(() => window.app.navigateTo('cron'));
        const dialog = page.locator('.modal.active', { hasText: '有未保存修改' });
        await expect(dialog).toBeVisible();
        await expect(dialog.locator('#confirmSave')).toBeVisible();

        await dialog.locator('#confirmSave').click();
        await expect(page.locator('#page-cron')).toHaveClass(/active/);
        expect(putCount, '保存并离开应触发真实保存请求').toBe(1);
    });

    test('保存失败时留在原页，输入不丢', async ({ page }) => {
        await bootConsole(page);
        await page.route('**/api/workspace/files/SOUL.md', route => {
            if (route.request().method() === 'PUT') {
                return route.fulfill({ status: 500, contentType: 'application/json', body: JSON.stringify({ error: '模拟保存失败' }) });
            }
            return route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify({ content: '# SOUL\n\n示例内容\n' }) });
        });
        await openPage(page, 'workspace', '#workspaceFiles');
        await page.locator('.file-card').first().click();
        await page.locator('#editorContent').fill('不丢的输入');

        await page.evaluate(() => window.app.navigateTo('cron'));
        const dialog = page.locator('.modal.active', { hasText: '有未保存修改' });
        await dialog.locator('#confirmSave').click();

        // 保存失败：仍留在工作空间，编辑器内容与脏状态保留
        await expect(page.locator('#page-workspace')).toHaveClass(/active/);
        await expect(page.locator('#editorContent')).toHaveValue('不丢的输入');
        expect(await page.evaluate(() => window.app.hasUnsavedChanges())).toBeTruthy();
    });
});
