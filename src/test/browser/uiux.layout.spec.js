const { test, expect } = require('@playwright/test');
const { installApiFixtures, buildLongConversation } = require('./support/console-api-fixtures');

/**
 * 页面几何与信息展示回归（对应 06 文档 UX-R03/R04、§8.2/§8.3/§9，02 文档逐页线框）。
 *
 * 这些断言把“激活区域前置”“搜索固定、列表独立滚动”“路径可见”
 * “人类可读时间”“描述可展开”等要求锁成可执行用例，
 * 避免后续改版把已经做好的部分改回去。
 */

async function bootConsole(page, themeId = 'light', overrides = {}) {
    await page.addInitScript(value => {
        try { localStorage.setItem('glados_theme', value); } catch (_) { /* 忽略 */ }
    }, themeId);
    await installApiFixtures(page, overrides);
    await page.goto('/');
    await expect(page.locator('#themeToggle')).toBeVisible();
}

async function openPage(page, name, readySelector) {
    await page.evaluate(target => { window.location.hash = '#' + target; }, name);
    if (readySelector) await expect(page.locator(readySelector)).toBeVisible();
    // 等待一次浏览器绘制周期，确保页面切换后的几何读取不落在中间态。
    await page.evaluate(() => new Promise(resolve => requestAnimationFrame(() => requestAnimationFrame(resolve))));
}

const DESKTOP_VIEWPORTS = [
    { label: '1080p', width: 1920, height: 1080 },
    { label: '2K', width: 2560, height: 1440 },
    { label: '4K', width: 3840, height: 2160 }
];

test.describe('页面几何与信息展示', () => {
    test('提供商页：当前激活模型位于提供商列表之前且在首屏可见', async ({ page }) => {
        for (const viewport of DESKTOP_VIEWPORTS) {
            await page.setViewportSize(viewport);
            await bootConsole(page);
            await openPage(page, 'models', '#providersGrid');

            const geometry = await page.evaluate(() => {
                const section = document.querySelector('#page-models .section');
                const grid = document.getElementById('providersGrid');
                const save = document.getElementById('saveModelBtn');
                return {
                    activeSectionTop: section ? section.getBoundingClientRect().top : null,
                    providerGridTop: grid ? grid.getBoundingClientRect().top : null,
                    saveButtonTop: save ? save.getBoundingClientRect().top : null,
                    viewportHeight: window.innerHeight
                };
            });

            expect(geometry.activeSectionTop, `${viewport.label} 应能找到激活模型区块`).not.toBeNull();
            expect(
                geometry.activeSectionTop < geometry.providerGridTop,
                `${viewport.label} 激活区块(${geometry.activeSectionTop}) 应在提供商列表(${geometry.providerGridTop}) 之前`
            ).toBeTruthy();
            expect(
                geometry.saveButtonTop <= geometry.viewportHeight,
                `${viewport.label} 首屏应看到切换/保存入口，实际 y=${geometry.saveButtonTop}`
            ).toBeTruthy();
        }
    });

    test('提供商页：登记模型不自动激活，激活状态来自服务端', async ({ page }) => {
        await bootConsole(page);
        await openPage(page, 'models', '#providersGrid');

        const badge = await page.locator('#activeModelBadge').textContent();
        expect(badge).toContain('openai / gpt-4o');
        await expect(page.locator('#providerSelect')).toHaveValue('openai');
        await expect(page.locator('#modelSelect')).toHaveValue('gpt-4o');
    });

    test('提供商页：主对话组与子代理组并排，组内字段对齐、保存区在两组下方', async ({ page }) => {
        for (const viewport of DESKTOP_VIEWPORTS) {
            await page.setViewportSize(viewport);
            await bootConsole(page);
            await openPage(page, 'models', '#providersGrid');

            const geometry = await page.evaluate(() => {
                const rect = el => {
                    const box = el.getBoundingClientRect();
                    return { left: box.left, right: box.right, top: box.top, bottom: box.bottom };
                };
                const byId = id => rect(document.getElementById(id));
                const groups = Array.from(document.querySelectorAll('#page-models .model-group'));
                const actions = document.querySelector('#page-models .model-config-actions');
                return {
                    groupCount: groups.length,
                    groupLeft: groups[0] ? rect(groups[0]) : null,
                    groupRight: groups[1] ? rect(groups[1]) : null,
                    provider: byId('providerSelect'),
                    model: byId('modelSelect'),
                    vision: byId('visionModelSelect'),
                    mainLevel: byId('cfgThinkingLevel'),
                    subagent: byId('subagentModelSelect'),
                    subagentLevel: byId('cfgSubagentThinkingLevel'),
                    save: byId('saveModelBtn'),
                    status: byId('modelConfigStatus'),
                    actions: actions ? rect(actions) : null,
                    overflow: document.documentElement.scrollWidth - document.documentElement.clientWidth
                };
            });

            expect(geometry.groupCount, `${viewport.label} 应有主对话与子代理两组`).toBe(2);
            // 分组顺序：主对话组在左，子代理组在右，两组不重叠
            expect(geometry.groupRight.left, `${viewport.label} 子代理组应在主对话组右侧`)
                .toBeGreaterThanOrEqual(geometry.groupLeft.right - 1);

            // 组内字段左右边界一致：字段宽度由组宽决定，不再依赖跨行的列轨道
            for (const [label, a, b] of [
                ['主对话组', geometry.provider, geometry.mainLevel],
                ['子代理组', geometry.subagent, geometry.subagentLevel]
            ]) {
                expect(Math.abs(a.left - b.left), `${viewport.label} ${label}字段左边界`).toBeLessThanOrEqual(2);
                expect(Math.abs(a.right - b.right), `${viewport.label} ${label}字段右边界`).toBeLessThanOrEqual(2);
            }
            // 两组等宽
            expect(
                Math.abs((geometry.groupLeft.right - geometry.groupLeft.left)
                    - (geometry.groupRight.right - geometry.groupRight.left)),
                `${viewport.label} 两组宽度`
            ).toBeLessThanOrEqual(2);

            // 保存区在两组下方，状态文本在左、保存按钮右对齐
            const groupsBottom = Math.max(geometry.groupLeft.bottom, geometry.groupRight.bottom);
            expect(geometry.actions.top, `${viewport.label} 保存区应在两组下方`)
                .toBeGreaterThanOrEqual(groupsBottom - 1);
            expect(Math.abs(geometry.save.right - geometry.actions.right), `${viewport.label} 保存按钮右对齐`)
                .toBeLessThanOrEqual(2);
            expect(geometry.status.left, `${viewport.label} 状态文本应在按钮左侧`)
                .toBeLessThan(geometry.save.left);
            expect(geometry.overflow, `${viewport.label} 页面溢出`).toBeLessThanOrEqual(1);
        }
    });

    test('提供商页：375px 下模型选择退化为单列且按钮全宽', async ({ page }) => {
        await page.setViewportSize({ width: 375, height: 812 });
        await bootConsole(page);
        await openPage(page, 'models', '#providersGrid');

        const metrics = await page.evaluate(() => {
            const rect = id => document.getElementById(id).getBoundingClientRect();
            const provider = rect('providerSelect'), vision = rect('visionModelSelect');
            const save = rect('saveModelBtn');
            return {
                leftDelta: Math.abs(provider.left - vision.left),
                saveWidth: save.width,
                overflow: document.documentElement.scrollWidth - document.documentElement.clientWidth
            };
        });
        expect(metrics.leftDelta).toBeLessThanOrEqual(2);
        expect(metrics.saveWidth).toBeGreaterThan(200);
        expect(metrics.overflow).toBeLessThanOrEqual(1);
    });

    test('聊天页：新建与搜索在历史列表之前，列表独立滚动', async ({ page }) => {
        await bootConsole(page);
        await openPage(page, 'chat', '#chatSidebar');

        const structure = await page.evaluate(() => {
            const sidebar = document.getElementById('chatSidebar');
            const controls = document.getElementById('chatHistoryControls');
            const search = document.getElementById('chatHistorySearch');
            const list = document.getElementById('chatHistory');
            if (!sidebar || !search || !list) return null;
            const listStyle = getComputedStyle(list);
            const controlsStyle = controls ? getComputedStyle(controls) : null;
            return {
                searchInsideControls: controls ? controls.contains(search) : false,
                controlsBeforeList: controls
                    ? controls.compareDocumentPosition(list) === Node.DOCUMENT_POSITION_FOLLOWING
                    : search.compareDocumentPosition(list) === Node.DOCUMENT_POSITION_FOLLOWING,
                listScrolls: listStyle.overflowY === 'auto' || listStyle.overflowY === 'scroll',
                controlsPinned: controlsStyle ? controlsStyle.flexGrow === '0' : null,
                listFlexes: listStyle.flexGrow !== '0'
            };
        });

        expect(structure, '聊天历史侧栏结构应完整').not.toBeNull();
        expect(structure.searchInsideControls, '搜索框应在固定的控制区内').toBeTruthy();
        expect(structure.controlsBeforeList, '控制区应在历史列表之前').toBeTruthy();
        expect(structure.listScrolls, '历史列表应自身滚动').toBeTruthy();
        expect(structure.listFlexes, '历史列表应占满剩余高度').toBeTruthy();
    });

    test('聊天页：日期分组使用中文，不出现 Today/Yesterday', async ({ page }) => {
        await bootConsole(page);
        await openPage(page, 'chat', '#chatSidebar');
        const bodyText = await page.locator('#chatSidebar').innerText();
        expect(bodyText).not.toMatch(/\b(Today|Yesterday)\b/);
    });

    test('定时任务：人类可读时间、时区与下次执行信息齐备', async ({ page }) => {
        await bootConsole(page);
        await openPage(page, 'cron', '#cronList');

        const items = await page.locator('.cron-item').allInnerTexts();
        expect(items.length).toBe(5);

        const joined = items.join('\n');
        // every Ns 与 5 段 cron 都应转成人类可读描述
        expect(joined).toContain('每天 09:00');
        expect(joined).toContain('每 15 分钟');
        expect(joined).toContain('每周五 18:30');
        expect(joined).toContain('每月 1 日 03:15');

        // 未识别的表达式保留原式用于排障，不猜测语义
        expect(joined).toContain('自定义计划');
        expect(joined).toContain('原计划：*/5 9-17 * * 1-5');

        // 下次执行与渲染时区
        expect(joined).toContain('下次执行：');
        expect(joined).toMatch(/UTC[+-]\d{2}:\d{2}/);
        // 被禁用的任务不能编造下次执行时间
        expect(joined).toContain('下次执行：任务已禁用');

        // 不再按字符数硬截断 + 无意义省略号
        expect(joined).not.toContain('...');
        expect(joined).toContain('汇总昨天的会话并生成简报');
    });

    test('工作空间：显示根目录与当前文件，可复制路径', async ({ page }) => {
        await bootConsole(page);
        await openPage(page, 'workspace', '#workspaceFiles');

        await expect(page.locator('#workspacePath')).toHaveText('/app/working');
        await expect(page.locator('#workspaceBreadcrumb')).toContainText('工作空间');
        await expect(page.locator('#workspaceBreadcrumbFile')).toHaveText('未选择文件');

        await page.locator('.file-card').first().click();
        await expect(page.locator('#editorFileName')).toHaveText('SOUL.md');
        await expect(page.locator('#workspaceBreadcrumbFile')).toHaveText('SOUL.md');

        const copyValue = await page.locator('#workspacePathCopyBtn').getAttribute('data-copy-value');
        expect(copyValue).toBe('/app/working');
    });

    test('工作空间：放弃修改会还原编辑器内容，而不是只清脏标记', async ({ page }) => {
        await bootConsole(page);
        await openPage(page, 'workspace', '#workspaceFiles');
        await page.locator('.file-card').first().click();
        await expect(page.locator('#editorContent')).toBeVisible();

        await page.locator('#editorContent').fill('被修改但未保存的内容');
        await expect(page.locator('#workspaceSaveStatus')).toHaveText('有未保存修改');

        await page.evaluate(() => window.app.discardWorkspaceChanges());

        await expect(page.locator('#editorContent')).toHaveValue(/# SOUL/);
        await expect(page.locator('#workspaceSaveStatus')).toHaveText('已保存');
        expect(await page.evaluate(() => window.app.hasUnsavedChanges())).toBeFalsy();
    });

    test('技能：长描述默认折叠并可按需展开完整内容', async ({ page }) => {
        await bootConsole(page);
        await openPage(page, 'skills', '#skillsGrid');

        // 假数据里第 1 张是短描述，第 2 张是长描述
        const shortCard = page.locator('#skillsGrid .card').nth(0);
        const longCard = page.locator('#skillsGrid .card').nth(1);

        // 短描述不占用展开入口
        await expect(shortCard.locator('.card-description-toggle')).toBeHidden();
        await expect(shortCard.locator('.card-description')).toHaveAttribute('data-clamped', 'true');

        const toggle = longCard.locator('.card-description-toggle');
        const description = longCard.locator('.card-description');
        await expect(toggle).toBeVisible();
        await expect(toggle).toHaveText('展开完整描述');
        await expect(description).toHaveAttribute('data-clamped', 'true');

        await toggle.click();
        await expect(toggle).toHaveText('收起描述');
        await expect(description).toHaveAttribute('data-clamped', 'false');
        await expect(toggle).toHaveAttribute('aria-expanded', 'true');

        await toggle.click();
        await expect(toggle).toHaveText('展开完整描述');
        await expect(description).toHaveAttribute('data-clamped', 'true');
        await expect(toggle).toHaveAttribute('aria-expanded', 'false');
    });

    test('团队协作：菜单标题一致，无团队时显示空态', async ({ page }) => {
        await bootConsole(page);
        await openPage(page, 'teams', '#teamList');

        await expect(page.locator('#pageTitle')).toHaveText('团队协作');
        await expect(page.locator('#teamList .data-state-empty')).toBeVisible();
        await expect(page.locator('#teamList .data-state-empty strong')).toHaveText('暂无团队');
        await expect(page.locator('#teamList .data-state-error')).toHaveCount(0);
        await expect(page.locator('#teamList .data-state-retry')).toHaveCount(0);
    });

    test('反馈：表单说明敏感日志与公开范围，失败保留正文', async ({ page }) => {
        await bootConsole(page);
        await openPage(page, 'feedback', '#fbContent');

        const formText = await page.locator('#page-feedback .config-form').innerText();
        expect(formText).toContain('不会自动附带日志');
        expect(formText).toContain('删除 API 密钥');
        expect(formText).toContain('仅管理员可见');
        // 公开开关独立成行，不与版本号/反馈人挤在同一行
        await expect(page.locator('.feedback-public-row')).toBeVisible();
    });

    test('在线更新：版本、校验与安装影响说明齐备', async ({ page }) => {
        await bootConsole(page);
        await openPage(page, 'update', '#currentVersion');

        const notes = await page.locator('.update-notes').innerText();
        expect(notes).toContain('当前版本');
        expect(notes).toContain('SHA-256');
        expect(notes).toContain('接口暂未返回该字段');
        expect(notes).toContain('重启');
        // 不承诺不存在的用户侧回滚
        expect(notes).toContain('没有提供手动或一键回滚入口');
    });

    test('Token 用量：时区常显，空值不显示为 0 或 undefined', async ({ page }) => {
        await bootConsole(page, 'light', {
            '/api/token-stats': {
                totalPromptTokens: null,
                byModel: [{ provider: 'openai', model: 'gpt-4o', promptTokens: null, completionTokens: 12, callCount: null }],
                byDate: []
            }
        });
        await openPage(page, 'token-usage', '#tokenByModelBody');

        await expect(page.locator('#tokenTimezoneHint')).toContainText('本机时区');
        await expect(page.locator('#tokenTotalPrompt')).toHaveText('—');

        const rows = await page.locator('#tokenByModelBody').innerText();
        expect(rows).not.toContain('undefined');
        expect(rows).toContain('—');
    });

    test('Token 用量：缓存隐藏协议和最近状态并保留未知值', async ({ page }) => {
        await bootConsole(page, 'light', {
            '/api/token-stats': {
                totalPromptTokens: 100, totalCompletionTokens: 2, byModel: [], byDate: [],
                cacheByRoute: [{ provider: 'mock', model: 'm', protocol: 'RESPONSES', lastCacheStatus: 'UNKNOWN',
                    cacheHitRate: null, cachedInputTokens: null, cacheCreationInputTokens: null, unknownCalls: 1 }]
            }
        });
        await openPage(page, 'token-usage', '#tokenCacheBody');
        const row = page.locator('#tokenCacheBody tr').first();
        await expect(row).not.toContainText('RESPONSES');
        await expect(row.locator('td')).toHaveCount(6);
        await expect(page.locator('#tokenCacheBody').locator('..').locator('th')).toHaveCount(6);
        await expect(row).toContainText('—');
        await expect(row).not.toContainText('0.00%');
        await page.evaluate(() => window.app.renderTokenStats({ byModel: [], byDate: [], cacheByRoute: [] }));
        await expect(page.locator('#tokenCacheBody td')).toHaveAttribute('colspan', '6');
    });

    test('Token 用量：模型表合并图片和视频并区分未知费用', async ({ page }) => {
        await bootConsole(page, 'light', {
            '/api/token-stats': {
                byModel: [{ provider: 'mock', model: 'same', promptTokens: 5, completionTokens: 1, callCount: 1, estimatedCost: 0.1 }],
                media: [{ type: 'image', provider: 'mock', model: 'same', callCount: 2, unknownCostCalls: 1, estimatedCost: 0.25 },
                    { type: 'video', provider: '<mock>', model: 'vid', callCount: 1, unknownCostCalls: 1, estimatedCost: 0 }], byDate: []
            }
        });
        await openPage(page, 'token-usage', '#tokenByModelBody');
        const rows = page.locator('#tokenByModelBody tr');
        await expect(rows).toHaveCount(3);
        await expect(rows.nth(0)).toContainText('文本');
        await expect(rows.nth(1)).toContainText('图片');
        await expect(rows.nth(1)).toContainText('¥0.25');
        const info = rows.nth(1).locator('.help-tip');
        await expect(info).toHaveAttribute('aria-label', /未配置单价/);
        await info.focus();
        await expect(info).toBeFocused();
        await expect(info).toHaveAttribute('data-tooltip', /仅包含可估算/);
        await expect(rows.nth(0).locator('.help-tip')).toHaveCount(0);
        await expect(rows.nth(1).locator('td').nth(3)).toHaveText('—');
        await expect(rows.nth(2)).toContainText('<mock>');
        await expect(rows.nth(2)).toContainText('无法估算');
        await page.evaluate(() => window.app.renderTokenStats({ byModel: [], media: [{ type: 'video', model: 'only', callCount: 1, unknownCostCalls: 0, estimatedCost: 1 }], byDate: [] }));
        await expect(rows).toHaveCount(1);
        await expect(rows.first()).toContainText('视频');
        await page.evaluate(() => window.app.renderTokenStats({ byModel: [], media: [], byDate: [] }));
        await expect(page.locator('#tokenByModelBody')).toContainText('暂无模型用量');
        await expect(page.locator('#tokenByModelBody td')).toHaveAttribute('colspan', '8');
    });

    test('刷新失败但已有数据时保留列表并标注为上次数据', async ({ page }) => {
        let failed = false;
        await bootConsole(page, 'light', {
            '/api/cron': route => failed
                ? route.fulfill({
                    status: 500,
                    contentType: 'application/json',
                    body: JSON.stringify({ error: '模拟刷新失败' })
                })
                : route.fulfill({
                    status: 200,
                    contentType: 'application/json',
                    body: JSON.stringify([
                        { id: 'job-1', name: '每日汇总', enabled: true, schedule: '0 9 * * *', message: '汇总昨天' }
                    ])
                })
        });

        await openPage(page, 'cron', '#cronList');
        await expect(page.locator('.cron-item')).toHaveCount(1);

        failed = true;
        await page.evaluate(() => window.app.loadCronJobs());

        // 旧数据保留，并在原位标注为“上次数据”，不能冒充最新
        await expect(page.locator('.cron-item')).toHaveCount(1);
        await expect(page.locator('#cronList .stale-notice')).toBeVisible();
        await expect(page.locator('#cronList .stale-notice')).toContainText('刷新失败，当前为上次数据');
        await expect(page.locator('#cronList .data-state-error')).toHaveCount(0);
    });

    test('筛选无结果时提供清除筛选入口', async ({ page }) => {
        await bootConsole(page);
        await openPage(page, 'skills', '#skillsGrid');
        await expect(page.locator('#skillsGrid .card').first()).toBeVisible();

        await page.locator('#skillsSearchInput').fill('不存在的技能名称');

        const clearButton = page.locator('#skillsGrid .data-state-clear-filter');
        await expect(clearButton).toBeVisible();
        await expect(page.locator('#skillsGrid .data-state')).toContainText('没有符合条件的记录');

        await clearButton.click();
        await expect(page.locator('#skillsSearchInput')).toHaveValue('');
        await expect(page.locator('#skillsGrid .card').first()).toBeVisible();
    });
});

test.describe('复盘与改进', () => {
    test('待决策数只挂在记忆与梦境导航项上，不重复显示', async ({ page }) => {
        await bootConsole(page, 'light', {
            '/api/reflection/proposals': { proposals: [
                { proposalId: 'badge-p-1', toolName: 'read_file', status: 'PENDING' }
            ] },
            '/api/reflection/prompt-variants': [{ id: 'badge-v-1', prompt: 'candidate' }]
        });

        await expect(page.locator('[data-group="operations"]')).not.toHaveClass(/collapsed/);
        // 需求 §5.6：合并入口可以保留分类计数，但不得把同一总数重复显示成多个徽标
        await expect(page.locator('#dreamsReviewBadge')).toHaveText('2');
        await expect(page.locator('#dreamsReviewBadge')).toBeVisible();
        await expect(page.locator('#operationsReviewBadge')).toHaveCount(0);
    });

    test('问题/方案摘要保持正常横向排版，已应用与已拒绝条目不进表格', async ({ page }) => {
        await bootConsole(page, 'light', {
            // 状态值使用后端 RepairProposal.Status 的大写枚举名，与真实 payload 一致
            '/api/reflection/proposals': { totalCount: 5, proposals: [
                { proposalId: 'p-1', toolName: 'read_file', status: 'PENDING', impactScore: 0.85,
                  rootCauseAnalysis: '当前扫描读取工具的失败原因时缺少上下文，导致判断不够准确。'.repeat(3),
                  proposedContent: '在读取失败时把文件路径、错误码与重试次数一并写入记忆，供下次判断使用。' },
                { proposalId: 'p-2', toolName: 'read_file', status: 'APPLIED', impactScore: 0.95,
                  rootCauseAnalysis: '工具缺少分页参数，为保障读取效率已应用默认分页方案。',
                  proposedContent: '默认分页读取，按需加载后续内容。' },
                { proposalId: 'p-3', toolName: 'read_file', status: 'REJECTED', impactScore: 0.7,
                  rootCauseAnalysis: 'LLM 用户要求的路径越界，已拒绝该方案。',
                  proposedContent: '放宽路径校验。' },
                { proposalId: 'p-4', toolName: 'write_file', status: 'APPROVED', impactScore: 0.4,
                  rootCauseAnalysis: '写入前缺少编码确认，可能产生乱码文件。',
                  proposedContent: '写入前检查目标文件编码。' },
                { proposalId: 'p-5', toolName: 'list_dir', status: 'EXPIRED', impactScore: 0.2,
                  rootCauseAnalysis: '超过观察窗口未审批，已自动过期。',
                  proposedContent: '忽略目录扫描失败。' }
            ] }
        });
        await openPage(page, 'evolution-review', '#proposalsTableBody');

        // 只剩待审核、已通过（还有“应用”动作）与已过期的条目
        const rows = page.locator('#proposalsTableBody tr');
        await expect(rows).toHaveCount(3);
        const tableText = await page.locator('#proposalsTableBody').innerText();
        expect(tableText).toContain('待审核');
        expect(tableText).toContain('已通过');
        expect(tableText).toContain('已过期');
        expect(tableText).not.toContain('已应用');
        expect(tableText).not.toContain('已拒绝');
        // 已应用/已拒绝方案的摘要内容不应出现
        expect(tableText).not.toContain('默认分页读取');
        expect(tableText).not.toContain('放宽路径校验');

        // 摘要列不能再出现逐字竖排：两行列宽应远大于单字宽度
        const columnWidth = await page.evaluate(() => {
            const cell = document.querySelector('#proposalsTableBody td.evolution-copy');
            if (!cell) return null;
            return { cellWidth: cell.getBoundingClientRect().width, fontSize: parseFloat(getComputedStyle(cell).fontSize) };
        });
        expect(columnWidth).not.toBeNull();
        expect(
            columnWidth.cellWidth,
            `摘要列宽 ${columnWidth.cellWidth}px 过窄，文字会逐字竖排`
        ).toBeGreaterThan(columnWidth.fontSize * 8);
    });

    test('全部方案处理完毕时显示待办空态而不是报错', async ({ page }) => {
        await bootConsole(page, 'light', {
            '/api/reflection/proposals': { totalCount: 1, proposals: [
                { proposalId: 'p-9', toolName: 'read_file', status: 'APPLIED', impactScore: 0.9,
                  rootCauseAnalysis: 'x', proposedContent: 'y' }
            ] }
        });
        await openPage(page, 'evolution-review', '#proposalsTableBody');

        const state = page.locator('#proposalsTableBody .data-state');
        await expect(state).toContainText('没有待处理的修复方案');
        await expect(state).toContainText('已应用或已拒绝的方案不再显示');
    });
});

test.describe('未保存修改保护', () => {
    test('工作空间：编辑后离开页面需要确认', async ({ page }) => {
        await bootConsole(page);
        await openPage(page, 'workspace', '#workspaceFiles');
        await page.locator('.file-card').first().click();
        await expect(page.locator('#editorContent')).toBeVisible();

        await page.locator('#editorContent').fill('未保存的修改');
        expect(await page.evaluate(() => window.app.hasUnsavedChanges())).toBeTruthy();

        // 切换页面应先确认，不能静默丢弃
        await page.evaluate(() => window.app.navigateTo('cron'));
        const dialog = page.locator('.modal.active', { hasText: '有未保存修改' });
        await expect(dialog).toBeVisible();

        await dialog.locator('#confirmCancel').click();
        await expect(page.locator('#page-workspace')).toHaveClass(/active/);
        await expect(page.locator('#editorContent')).toHaveValue('未保存的修改');

        // 确认离开后才放弃修改（上一次的确认框可能还在退场动画中，取最后一个）
        await page.evaluate(() => window.app.navigateTo('cron'));
        await page.locator('.modal.active', { hasText: '有未保存修改' }).last().locator('#confirmOk').click();
        await expect(page.locator('#page-cron')).toHaveClass(/active/);
        expect(await page.evaluate(() => window.app.hasUnsavedChanges())).toBeFalsy();
    });

    test('成员与权限：保存状态区分未修改/有修改/已保存，放弃修改还原表单', async ({ page }) => {
        await bootConsole(page);
        await openPage(page, 'team-deployment', '#teamDeploymentContent');
        await expect(page.locator('#teamDeploymentSaveStatus')).toHaveText('配置已保存');
        await expect(page.locator('#teamDeploymentSave')).toBeDisabled();

        // 修改部署开关 → 出现未保存状态，保存按钮可用
        await page.locator('#teamDeploymentEnabled').click();
        await expect(page.locator('#teamDeploymentSaveStatus')).toHaveText('有未保存修改');
        await expect(page.locator('#teamDeploymentSave')).toBeEnabled();
        expect(await page.evaluate(() => window.app.hasUnsavedChanges())).toBeTruthy();

        // 放弃修改必须还原控件，而不是只清脏标记
        await page.evaluate(() => window.app.discardTeamDeploymentChanges());
        await expect(page.locator('#teamDeploymentEnabled')).toBeChecked();
        await expect(page.locator('#teamDeploymentSaveStatus')).toHaveText('配置已保存');
        expect(await page.evaluate(() => window.app.hasUnsavedChanges())).toBeFalsy();
    });

    test('成员与权限：保存前展示影响范围，取消则不提交', async ({ page }) => {
        let putCount = 0;
        await bootConsole(page);
        await page.route('**/api/team/config', route => {
            if (route.request().method() === 'PUT') {
                putCount += 1;
                return route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify({}) });
            }
            return route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify({
                enabled: true, defaultRole: 'member', providerAccountFallback: true,
                coAuthor: { enabled: false, emailDomain: '' }, users: [],
                roles: { member: { sessionsOthers: 'view', sandbox: 'inherit', scopes: [], agents: [] } }
            }) });
        });

        await openPage(page, 'team-deployment', '#teamDeploymentContent');
        await page.locator('#teamDeploymentSave').evaluate(el => el.disabled = false);
        await page.locator('#teamDeploymentEnabled').click();
        await page.locator('#teamDeploymentSave').click();

        const dialog = page.locator('.modal.active', { hasText: '确认保存这些影响' });
        await expect(dialog).toBeVisible();
        await expect(dialog).toContainText('关闭人类团队模式');

        await dialog.locator('#confirmCancel').click();
        expect(putCount, '取消后不应提交保存请求').toBe(0);
        await expect(page.locator('#teamDeploymentSaveStatus')).toHaveText('有未保存修改');
    });
});

test.describe('视口矩阵与截图', () => {
    const VIEWPORTS = [
        { label: '320', width: 320, height: 640 },
        { label: '375', width: 375, height: 812 },
        { label: '768', width: 768, height: 1024 },
        { label: '1024', width: 1024, height: 768 },
        { label: '1440', width: 1440, height: 900 },
        { label: '1920', width: 1920, height: 1080 },
        { label: '2k', width: 2560, height: 1440 },
        { label: '4k', width: 3840, height: 2160 }
    ];
    const PAGES = ['chat', 'models', 'cron', 'workspace', 'token-usage', 'settings'];

    test('各视口不产生整页横向溢出，并输出截图', async ({ page }, testInfo) => {
        test.setTimeout(120_000);
        const problems = [];
        for (const viewport of VIEWPORTS) {
            await page.setViewportSize({ width: viewport.width, height: viewport.height });
            await bootConsole(page);
            for (const target of PAGES) {
                const pageName = target === 'settings' ? 'environments' : target;
                await openPage(page, pageName);
                const overflow = await page.evaluate(() => {
                    const doc = document.documentElement;
                    return {
                        scrollWidth: doc.scrollWidth,
                        clientWidth: doc.clientWidth,
                        // 允许表格/代码块在自身容器内横滚，但不允许整页横移
                        overflowPx: doc.scrollWidth - doc.clientWidth
                    };
                });
                await page.screenshot({
                    path: testInfo.outputPath(`uiux-${pageName}-${viewport.label}px.png`),
                    fullPage: true
                });
                if (overflow.overflowPx > 1) {
                    problems.push({ viewport: viewport.label, page: pageName, ...overflow });
                }
            }
        }
        expect(problems, `存在整页横向溢出：${JSON.stringify(problems)}`).toEqual([]);
    });

    test('200% 缩放等效视口下不出现整页横向溢出', async ({ page }) => {
        // 1440×900 窗口按 200% 缩放 ≈ 720×450 CSS 视口
        await page.setViewportSize({ width: 720, height: 450 });
        await bootConsole(page);
        for (const target of ['chat', 'models', 'cron', 'workspace']) {
            await openPage(page, target);
            const overflow = await page.evaluate(() => document.documentElement.scrollWidth - document.documentElement.clientWidth);
            expect(overflow, `${target} 在 200% 缩放下出现横向溢出 ${overflow}px`).toBeLessThanOrEqual(1);
        }
    });
});

test.describe('长对话骨架', () => {
    test('长会话可渲染并保持滚动容器可用', async ({ page }) => {
        const sessionKey = 'web:1757000000000:user-a';
        const messages = buildLongConversation(100);
        const unexpectedLegacyRequests = [];
        await page.addInitScript(key => {
            localStorage.setItem('glados_chat_session', key);
        }, sessionKey);
        await installApiFixtures(page);
        await page.route('**/api/sessions/**', route => {
            const pathname = new URL(route.request().url()).pathname;
            if (decodeURIComponent(pathname) !== `/api/sessions/${sessionKey}`) {
                return route.fallback();
            }
            return route.fulfill({
                status: 200,
                contentType: 'application/json',
                body: JSON.stringify(messages)
            });
        });
        await page.on('request', request => {
            if (request.url().includes('/api/chat/history')) unexpectedLegacyRequests.push(request.url());
        });
        await page.goto('/');
        await openPage(page, 'chat', '#chatSidebar');

        const container = page.locator('#chatMessages');
        await expect(container.locator('.message')).toHaveCount(messages.length);
        await expect(container.locator('.message').first()).toContainText('第 1 个问题');
        await expect(container.locator('.message').last()).toContainText('"turn": 100');

        const scrollInfo = await container.evaluate(element => {
            const style = getComputedStyle(element);
            return {
                overflowY: style.overflowY,
                scrollHeight: element.scrollHeight,
                clientHeight: element.clientHeight,
                firstText: element.firstElementChild?.textContent || '',
                lastText: element.lastElementChild?.textContent || ''
            };
        });
        expect(['auto', 'scroll']).toContain(scrollInfo.overflowY);
        expect(scrollInfo.scrollHeight).toBeGreaterThan(scrollInfo.clientHeight);
        expect(scrollInfo.firstText).toContain('第 1 个问题');
        expect(scrollInfo.lastText).toContain('"turn": 100');

        const lastMessage = container.locator('.message').last();
        await container.evaluate(element => element.scrollTo({ top: element.scrollHeight, behavior: 'auto' }));
        // 滚动到底后，最后一条消息的结尾必须落在可视区内。消息本身可能比
        // 视口高（输入区高度、字体渲染都会改变剩余空间），完整可见无法保证；
        // 这里断言的是"能滚到底 + 消息结尾可见"这两个稳定不变量。
        await expect.poll(() => container.evaluate(element =>
            element.scrollTop + element.clientHeight >= element.scrollHeight - 1)).toBe(true);
        await expect.poll(() => lastMessage.evaluate(element => {
            const box = element.getBoundingClientRect();
            const viewport = document.getElementById('chatMessages').getBoundingClientRect();
            return box.bottom <= viewport.bottom + 1 && box.bottom > viewport.top + 1;
        })).toBe(true);
        expect(unexpectedLegacyRequests, '长会话不应请求已废弃的 history 接口').toEqual([]);
    });
});
