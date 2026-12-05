const { test, expect } = require('@playwright/test');
const { installApiFixtures } = require('./support/console-api-fixtures');

/**
 * UI-07：当前激活模型页的分组布局与保存状态。
 *
 * 需求是把原本扁平的“提供商/模型/识图/子代理/两组思考/保存按钮”重新组织为
 * 主对话模型组与子代理模型组，共享同一张面板，保存状态与保存动作统一放在
 * 面板底部。这些用例把三件事锁死：
 *
 * 1. 分组几何：桌面端两组并排、等宽、组内字段左右对齐；窄屏退化为单列。
 * 2. 状态语义：保存态只表达在 `#modelConfigStatus` 文案上，按钮始终保持
 *    “保存”这一动作语义，不再变成绿色“✓ 已保存”。
 * 3. 既有 ID 契约：所有控件 ID 保持不变，避免其它模块与指引步骤失联。
 */

const REASONING_MODEL = {
    name: 'reasoning-model', provider: 'openai', model: 'reasoning-model', authorized: true,
    supportsThinking: true, thinkingProtocol: 'reasoning_effort',
    thinkingLevels: ['low', 'medium', 'high'], thinkingDefaultLevel: 'medium'
};

const BASE_CONFIG = {
    provider: 'openai', model: 'reasoning-model', visionModel: '', subagentModel: '',
    thinkingEnabled: true, thinkingLevel: 'high'
};

const THEMES = [
    { key: 'light', label: '亮色' },
    { key: 'dark', label: '暗色' },
    { key: 'minimal', label: '极简' }
];

const SIZES = [
    { key: '1440', width: 1440, height: 900, sideBySide: true },
    { key: '1024', width: 1024, height: 800, sideBySide: true },
    { key: '720', width: 720, height: 900, sideBySide: false },
    { key: '375', width: 375, height: 812, sideBySide: false }
];

/** 所有必须原样保留的控件 ID。 */
const REQUIRED_IDS = [
    'providerSelect', 'modelSelect', 'visionModelSelect', 'subagentModelSelect',
    'saveModelBtn', 'cfgSubagentThinkingEnabled', 'cfgSubagentThinkingLevel',
    'activeModelBadge', 'modelConfigStatus', 'providersGrid'
];

async function boot(page, themeKey, size, overrides = {}) {
    await page.setViewportSize({ width: size.width, height: size.height });
    await page.addInitScript(value => {
        try { localStorage.setItem('glados_theme', value); } catch (_) { /* 忽略 */ }
    }, themeKey);
    await installApiFixtures(page, Object.assign({
        '/api/models': [REASONING_MODEL],
        '/api/config/model': BASE_CONFIG
    }, overrides));
    await page.goto('/');
    await page.evaluate(() => { window.location.hash = '#models'; });
    await expect(page.locator('#providersGrid')).toBeVisible();
    await expect(page.locator('#modelSelect')).toHaveValue('reasoning-model');
}

test.describe('UI-07 当前激活模型分组', () => {
    for (const theme of THEMES) {
        for (const size of SIZES) {
            test(`${theme.label} / ${size.key}px：两组分组布局与底部操作区`, async ({ page }) => {
                await boot(page, theme.key, size);

                const geometry = await page.evaluate(() => {
                    const rect = el => {
                        const box = el.getBoundingClientRect();
                        return { left: box.left, right: box.right, top: box.top, bottom: box.bottom, width: box.width };
                    };
                    const groups = Array.from(document.querySelectorAll('#page-models .model-group'));
                    const actions = document.querySelector('#page-models .model-config-actions');
                    const ids = {};
                    for (const id of [
                        'providerSelect', 'modelSelect', 'visionModelSelect', 'subagentModelSelect',
                        'saveModelBtn', 'cfgSubagentThinkingEnabled', 'cfgSubagentThinkingLevel',
                        'activeModelBadge', 'modelConfigStatus', 'providersGrid'
                    ]) {
                        ids[id] = document.getElementById(id) !== null;
                    }
                    return {
                        groupCount: groups.length,
                        groups: groups.map(rect),
                        titles: groups.map(g => (g.querySelector('.model-group-title') || {}).textContent || ''),
                        actions: actions ? rect(actions) : null,
                        save: rect(document.getElementById('saveModelBtn')),
                        status: rect(document.getElementById('modelConfigStatus')),
                        provider: rect(document.getElementById('providerSelect')),
                        mainLevel: rect(document.getElementById('cfgThinkingLevel')),
                        subagent: rect(document.getElementById('subagentModelSelect')),
                        subagentLevel: rect(document.getElementById('cfgSubagentThinkingLevel')),
                        badgeInHeader: Boolean(document.querySelector(
                            '#page-models .section-header-with-action #activeModelBadge')),
                        legacyHeadingCount: Array.from(document.querySelectorAll('#page-models h3'))
                            .filter(h => h.textContent.trim() === '模型选择').length,
                        ids,
                        overflow: document.documentElement.scrollWidth - document.documentElement.clientWidth
                    };
                });

                expect(geometry.groupCount, `${theme.label}/${size.key} 分组数量`).toBe(2);
                expect(geometry.titles).toEqual(['主对话模型', '子代理模型']);
                expect(geometry.legacyHeadingCount, '重复的“模型选择”标题应已移除').toBe(0);
                expect(geometry.badgeInHeader, '激活徽章应作为页头摘要').toBeTruthy();
                for (const [id, present] of Object.entries(geometry.ids)) {
                    expect(present, `控件 ID ${id} 必须保留`).toBeTruthy();
                }

                const [left, right] = geometry.groups;
                if (size.sideBySide) {
                    expect(right.left, `${theme.label}/${size.key} 子代理组应在主对话组右侧`)
                        .toBeGreaterThanOrEqual(left.right - 1);
                    expect(Math.abs(left.width - right.width), `${theme.label}/${size.key} 两组宽度`)
                        .toBeLessThanOrEqual(2);
                } else {
                    expect(right.top, `${theme.label}/${size.key} 窄屏应退化为单列`)
                        .toBeGreaterThanOrEqual(left.bottom - 1);
                }

                // 组内字段左右边界一致：宽度由组宽决定，不再依赖跨行列轨道
                for (const [label, a, b] of [
                    ['主对话组', geometry.provider, geometry.mainLevel],
                    ['子代理组', geometry.subagent, geometry.subagentLevel]
                ]) {
                    expect(Math.abs(a.left - b.left), `${theme.label}/${size.key} ${label}左边界`)
                        .toBeLessThanOrEqual(2);
                    expect(Math.abs(a.right - b.right), `${theme.label}/${size.key} ${label}右边界`)
                        .toBeLessThanOrEqual(2);
                }

                // 保存区在两组下方，状态文本在左、按钮右对齐
                const groupsBottom = Math.max(left.bottom, right.bottom);
                expect(geometry.actions.top, `${theme.label}/${size.key} 保存区应在两组下方`)
                    .toBeGreaterThanOrEqual(groupsBottom - 1);
                expect(Math.abs(geometry.save.right - geometry.actions.right), `${theme.label}/${size.key} 按钮右对齐`)
                    .toBeLessThanOrEqual(2);
                expect(geometry.overflow, `${theme.label}/${size.key} 页面溢出`).toBeLessThanOrEqual(1);

                if (size.sideBySide) {
                    expect(geometry.status.left, `${theme.label}/${size.key} 状态文本应在按钮左侧`)
                        .toBeLessThan(geometry.save.left);
                } else {
                    // 窄屏保存区换行：状态文本独占一行，按钮全宽落在其下方
                    expect(geometry.status.bottom, `${theme.label}/${size.key} 状态文本应在按钮上方`)
                        .toBeLessThanOrEqual(geometry.save.top + 1);
                    expect(geometry.save.width, `${theme.label}/${size.key} 窄屏保存按钮应占满宽度`)
                        .toBeGreaterThan(200);
                }
            });
        }
    }

    test('保存状态：无修改禁用、有修改提示、保存后回到已保存', async ({ page }) => {
        let config = Object.assign({}, BASE_CONFIG);
        let putCount = 0;
        await page.setViewportSize({ width: 1440, height: 900 });
        await page.addInitScript(() => {
            try { localStorage.setItem('glados_theme', 'light'); } catch (_) { /* 忽略 */ }
        });
        await installApiFixtures(page, {
            '/api/models': [REASONING_MODEL],
            '/api/config/model': async route => {
                if (route.request().method() === 'PUT') {
                    putCount += 1;
                    config = Object.assign({}, config, JSON.parse(route.request().postData() || '{}'));
                }
                await route.fulfill({
                    status: 200, contentType: 'application/json', body: JSON.stringify(config)
                });
            }
        });
        await page.goto('/');
        await page.evaluate(() => { window.location.hash = '#models'; });
        await expect(page.locator('#providersGrid')).toBeVisible();
        await expect(page.locator('#modelSelect')).toHaveValue('reasoning-model');
        await page.locator('#page-models .model-group').first().locator('details > summary').click();

        const status = page.locator('#modelConfigStatus');
        const saveBtn = page.locator('#saveModelBtn');

        // 初始：已保存态，按钮禁用且保持“保存”语义
        await expect(status).toHaveText('当前配置已保存');
        await expect(status).toHaveClass(/is-saved/);
        await expect(saveBtn).toBeDisabled();
        await expect(saveBtn).toHaveText('保存');

        // 修改档位 → 未保存态，按钮可用
        await page.locator('#cfgThinkingLevel').selectOption('low');
        await expect(status).toHaveText('有未保存修改');
        await expect(status).toHaveClass(/is-dirty/);
        await expect(saveBtn).toBeEnabled();

        await saveBtn.click();
        await expect.poll(() => putCount).toBe(1);
        await expect(status).toHaveText('当前配置已保存');
        await expect(status).toHaveClass(/is-saved/);
        await expect(saveBtn).toBeDisabled();
        await expect(saveBtn).toHaveText('保存');
    });

    test('保存按钮不再退化成绿色“✓ 已保存”，失败时保留填写内容', async ({ page }) => {
        await page.setViewportSize({ width: 1440, height: 900 });
        await page.addInitScript(() => {
            try { localStorage.setItem('glados_theme', 'light'); } catch (_) { /* 忽略 */ }
        });
        await installApiFixtures(page, {
            '/api/models': [REASONING_MODEL],
            '/api/config/model': async route => {
                if (route.request().method() === 'PUT') {
                    return route.fulfill({
                        status: 500, contentType: 'application/json', body: JSON.stringify({ error: 'boom' })
                    });
                }
                return route.fulfill({
                    status: 200, contentType: 'application/json', body: JSON.stringify(BASE_CONFIG)
                });
            }
        });
        await page.goto('/');
        await page.evaluate(() => { window.location.hash = '#models'; });
        await expect(page.locator('#providersGrid')).toBeVisible();
        await page.locator('#page-models .model-group').first().locator('details > summary').click();

        const saveBtn = page.locator('#saveModelBtn');
        const status = page.locator('#modelConfigStatus');

        // 保存态不再借用按钮本身表达：任何时候都不该出现绿色成功按钮样式
        expect(await saveBtn.getAttribute('class')).not.toContain('btn-success');
        await expect(saveBtn).not.toContainText('✓');

        await page.locator('#cfgThinkingLevel').selectOption('low');
        await expect(status).toHaveText('有未保存修改');
        await saveBtn.click();

        // 保存失败：状态文本报错，且用户填写的档位不被回滚
        await expect(status).toHaveText('保存失败，填写内容仍保留');
        await expect(status).toHaveClass(/is-error/);
        await expect(page.locator('#cfgThinkingLevel')).toHaveValue('low');
        await expect(saveBtn).toBeEnabled();
        expect(await saveBtn.getAttribute('class')).not.toContain('btn-success');
    });

    test('提供商卡片网格结构不变，指引步骤的锚点仍然可用', async ({ page }) => {
        await boot(page, 'light', SIZES[0]);

        await expect(page.locator('#providersGrid')).toHaveClass(/provider-grid/);
        await expect(page.locator('#providersGrid .provider-card').first()).toBeVisible();

        // 指引“确认当前激活模型”步骤依赖徽章文本与保存按钮
        const badge = await page.locator('#activeModelBadge').textContent();
        expect(badge).toContain('openai / reasoning-model');
        await expect(page.locator('#page-models #saveModelBtn')).toBeVisible();
    });
});
