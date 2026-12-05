const { test, expect } = require('@playwright/test');
const { installApiFixtures } = require('./support/console-api-fixtures');

const THEMES = [
    { id: 'light', label: 'light' },
    { id: 'dark', label: 'dark' },
    { id: 'minimal', label: 'minimal' }
];

const PAGES = [
    ['models', '#providersGrid'],
    ['model-management', '#modelsMgmtTableBody'],
    ['sessions', '#sessionsTableBody'],
    ['plugins', '#pluginsTableBody'],
    ['skill-marketplace', '#skillMarketGrid'],
    ['collaboration', '#collabTableBody'],
    ['workspace', '#workspaceFiles'],
    ['teams', '#teamList'],
    ['token-usage', '#tokenByModelBody'],
    ['cron', '#cronList'],
    ['mcp', '#mcpServersGrid'],
    ['channels', '#channelsGrid']
];

// sessions.css 只对这些带操作列的宽表固定右侧操作列；集合变化必须显式评审。
const EXPECTED_STICKY_ACTION_PAGES = new Set(['model-management', 'sessions', 'collaboration']);

const VIEWPORTS = [
    { label: '1080p', width: 1920, height: 1080 },
    { label: '2K', width: 2560, height: 1440 },
    { label: '4K', width: 3840, height: 2160 }
];

async function boot(page, theme) {
    await page.addInitScript(value => localStorage.setItem('glados_theme', value), theme);
    await installApiFixtures(page);
    await page.goto('/');
    await expect(page.locator('#themeToggle')).toBeVisible();
}

async function openPage(page, name, readySelector) {
    await page.evaluate(target => { window.location.hash = '#' + target; }, name);
    await expect(page.locator(readySelector)).toBeVisible();
    if (name === 'skill-marketplace') {
        await expect(page.locator('#skillMarketGrid .skill-card')).toHaveCount(1);
    }
    await page.evaluate(() => new Promise(resolve => requestAnimationFrame(() => requestAnimationFrame(resolve))));
}

test.describe('跨页面主题材质一致性', () => {
    for (const theme of THEMES) {
        test(`${theme.label} 主要页面无硬编码白色表格断层`, async ({ page }) => {
            test.setTimeout(120_000);
            const report = [];

            for (const viewport of VIEWPORTS) {
                await page.setViewportSize({ width: viewport.width, height: viewport.height });
                await boot(page, theme.id);
                for (const [name, readySelector] of PAGES) {
                    await openPage(page, name, readySelector);
                    const result = await page.evaluate(({ pageName, viewportLabel }) => {
                        const page = document.querySelector('#page-' + pageName);
                        const table = page && page.querySelector('.sessions-table, table');
                        const container = page && page.querySelector('.provider-card, .skill-card, .sessions-table-container, .plugin-table-shell, .card, .card-grid, .workspace-section, .team-layout, .token-section, .cron-list');
                        if (!page || !container) return { pageName, viewportLabel, missing: true };
                        const styleOf = el => {
                            if (!el) return null;
                            const style = getComputedStyle(el);
                            return {
                                backgroundColor: style.backgroundColor,
                                backgroundImage: style.backgroundImage,
                                borderColor: style.borderColor,
                                boxShadow: style.boxShadow
                            };
                        };
                        const head = table && table.querySelector('thead');
                        const tableBody = table && table.querySelector('tbody');
                        const row = table && table.querySelector('tbody tr:not(.data-state)');
                        const firstCell = table && table.querySelector('tbody tr:not(.data-state) td:first-child');
                        const actionHeader = table && table.querySelector('th.col-action, th:last-child');
                        const action = table && table.querySelector('td.col-action, tbody tr td:last-child');
                        const dataCells = table
                            ? Array.from(table.querySelectorAll('tbody tr:not(.data-state) td'))
                            : [];
                        const cellStyles = dataCells.map(cell => {
                            const style = getComputedStyle(cell);
                            return {
                                backgroundColor: style.backgroundColor,
                                backgroundImage: style.backgroundImage
                            };
                        });
                        return {
                            pageName,
                            viewportLabel,
                            missing: false,
                            container: styleOf(container),
                            head: styleOf(head),
                            tableBody: styleOf(tableBody),
                            row: styleOf(row),
                            firstCell: styleOf(firstCell),
                            actionHeader: styleOf(actionHeader),
                            action: styleOf(action),
                            actionPosition: action && getComputedStyle(action).position,
                            hasTable: Boolean(table),
                            dataCellStyles: cellStyles
                        };
                    }, { pageName: name, viewportLabel: viewport.label });
                    report.push(result);
                }
            }
            console.log('[visual-consistency]', theme.label, JSON.stringify(report));
            expect(report.filter(item => item.missing), '主要页面应有可检查的内容容器').toEqual([]);
            const actualStickyPages = new Set(report
                .filter(item => item.actionPosition === 'sticky')
                .map(item => item.pageName));
            expect(actualStickyPages, `${theme.label} sticky 操作列页面集合`).toEqual(EXPECTED_STICKY_ACTION_PAGES);

            for (const item of report) {
                const label = `${item.viewportLabel}/${item.pageName}`;
                if (!item.hasTable) {
                    const hasMaterial = item.container.backgroundColor !== 'rgba(0, 0, 0, 0)'
                        || item.container.backgroundImage !== 'none'
                        || item.container.boxShadow !== 'none'
                        || item.container.borderColor !== 'rgba(0, 0, 0, 0)';
                    expect(hasMaterial, `${label} 卡片容器应有可见材质`).toBe(true);
                    continue;
                }

                // 所有表格都检查表体材质；这覆盖没有 sticky 操作列的表格，避免条件过滤静默跳过。
                expect(item.tableBody, `${label} 应有表体`).not.toBeNull();
                const hasBodyMaterial = item.tableBody.backgroundColor !== 'rgba(0, 0, 0, 0)'
                    || item.tableBody.backgroundImage !== 'none';
                expect(hasBodyMaterial, `${label} 表体应有可见材质`).toBe(true);
                if (item.firstCell && item.dataCellStyles.length > 0) {
                    expect(item.firstCell.backgroundColor, `${label} 首个表体单元格应使用表体材质`).toBe(item.tableBody.backgroundColor);
                    expect(item.firstCell.backgroundImage, `${label} 首个表体单元格不应独立绘制渐变`).toBe(item.tableBody.backgroundImage);
                    expect(new Set(item.dataCellStyles.map(cell => cell.backgroundColor)), `${label} 表体单元格不应出现分段底色`).toEqual(new Set([item.firstCell.backgroundColor]));
                    expect(new Set(item.dataCellStyles.map(cell => cell.backgroundImage)), `${label} 表体单元格不应出现独立渐变`).toEqual(new Set([item.firstCell.backgroundImage]));
                }

                if (EXPECTED_STICKY_ACTION_PAGES.has(item.pageName)) {
                    expect(item.head, `${label} 应有表头`).not.toBeNull();
                    expect(item.actionHeader, `${label} 应有 sticky 操作列表头`).not.toBeNull();
                    expect(item.action, `${label} 应有 sticky 操作列`).not.toBeNull();
                    expect(item.actionPosition, `${label} 操作列应固定在右侧`).toBe('sticky');
                    expect(item.actionHeader.backgroundColor, `${label} 操作列表头应与其他表头一致`).toBe(item.head.backgroundColor);
                    expect(item.action.backgroundColor, `${label} 操作列应与普通表体单元格一致`).toBe(item.firstCell.backgroundColor);
                    expect(item.action.backgroundImage, `${label} 操作列应与普通表体单元格一致`).toBe(item.firstCell.backgroundImage);
                    expect(item.action.backgroundColor, `${label} 操作列应与表体使用相同材质`).toBe(item.tableBody.backgroundColor);
                    expect(item.action.backgroundImage, `${label} 操作列不应重新绘制独立渐变`).toBe(item.tableBody.backgroundImage);
                }
            }
        });
    }
});
