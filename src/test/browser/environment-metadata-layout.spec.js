const { test, expect } = require('@playwright/test');
const { installApiFixtures } = require('./support/console-api-fixtures');
const { measureTextContrast } = require('./support/contrast');

// 与后端 GET /api/config/agent 一致：携带 metadata 时会把服务端说明注入各配置行。
const AGENT_CONFIG_WITH_METADATA = {
    workspace: '/app/working',
    feedbackServerUrl: '',
    security: {
        approvalMode: 'AUTO',
        fileAccess: 'WORKSPACE_ONLY',
        approvalPolicyVersion: 3,
        commandRules: [
            { id: 'rule-system-elevation', name: '系统提权需审批', enabled: true, matchType: 'EXECUTABLE', pattern: 'sudo', description: '系统权限变更前审查', revision: 1 },
            { id: 'rule-shutdown', name: '关闭服务需审批', enabled: false, matchType: 'EXECUTABLE', pattern: 'shutdown', description: '系统或服务关闭前审查', revision: 1 }
        ],
        auditAi: { enabled: false, model: '' }
    },
    approvalPolicyVersion: 3,
    configRevision: 3,
    metadata: [
        { id: 'memory.heartbeatEnabled', key: 'heartbeatEnabled', meaning: '按周期主动检查工作区、待办事项和潜在问题', effect: '会产生后台模型调用和资源消耗；关闭不会影响自动记忆整理，也不会删除历史', risk: '请结合影响范围调整' },
        { id: 'memory.compressionEnabled', key: 'compressionEnabled', meaning: '上下文接近阈值时自动汇总较早消息', effect: '降低 Token 消耗；可能丢失部分细节', risk: '' }
    ]
};

test.describe('环境配置元数据注入后的布局', () => {
    test('功能开关行不会被服务端帮助文本挤压', async ({ page }) => {
        await installApiFixtures(page, { '/api/config/agent': AGENT_CONFIG_WITH_METADATA });
        await page.goto('/');
        await page.evaluate(() => { window.location.hash = '#environments'; });
        await page.locator('#environment-tab-features').click();
        await expect(page.locator('#environment-panel-features')).toBeVisible();

        const row = page.locator('#environment-panel-features .environment-toggle-row').first();
        const copy = row.locator('.environment-setting-copy');
        const help = row.locator('.environment-metadata-help');
        await expect(help).toContainText('风险');

        const boxes = await page.evaluate(() => {
            const row = document.querySelector('#environment-panel-features .environment-toggle-row');
            const copy = row.querySelector('.environment-setting-copy');
            const help = row.querySelector('.environment-metadata-help');
            return { copy: copy.getBoundingClientRect(), help: help.getBoundingClientRect() };
        });
        expect(boxes.copy.width).toBeGreaterThan(300);
        expect(boxes.help.top).toBeGreaterThanOrEqual(boxes.copy.bottom - 1);
        expect(boxes.help.width).toBeGreaterThan(300);
    });

    test('安全分组标题注入帮助文本后保持上下两行', async ({ page }) => {
        await installApiFixtures(page, {
            '/api/config/agent': {
                ...AGENT_CONFIG_WITH_METADATA,
                metadata: [{ id: 'security.auditAi.enabled', key: 'auditAiEnabled', meaning: '由审计模型代审需要审批的命令', effect: '审计模型没有工具执行权限，也不能扩大目录', risk: '请确认模型可信' }]
            }
        });
        await page.goto('/');
        await page.evaluate(() => { window.location.hash = '#environments'; });
        await page.locator('#environment-tab-security').click();
        await page.locator('#auditAiDetails > summary').click();
        // 说明文本注入到承载该字段的开关行（审计 AI 开关所在的 .environment-security-heading）
        const heading = page.locator('.environment-security-heading:has(#cfgAuditAiEnabled)');
        await expect(heading.locator('.environment-metadata-help')).toBeVisible();
        const boxes = await page.evaluate(() => {
            const heading = document.querySelector('.environment-security-heading:has(#cfgAuditAiEnabled)');
            const strong = heading.querySelector('strong');
            const help = heading.querySelector('.environment-metadata-help');
            return { strong: strong.getBoundingClientRect(), help: help.getBoundingClientRect() };
        });
        expect(boxes.strong.width).toBeGreaterThan(200);
        expect(boxes.help.top).toBeGreaterThanOrEqual(boxes.strong.bottom - 1);
    });
});

async function openEnvironment(page, overrides = {}) {
    await installApiFixtures(page, { '/api/config/agent': AGENT_CONFIG_WITH_METADATA, ...overrides });
    await page.goto('/');
    await page.evaluate(() => { window.location.hash = '#environments'; });
    await expect(page.locator('#page-environments')).toHaveClass(/active/);
    await expect(page.locator('#environmentSaveStatus')).not.toContainText('正在读取');
}

test.describe('环境配置子菜单布局与状态修复（EC 系列）', () => {
    test('EC-02: 375px 子菜单横向滚动，活动项滚入可视区且不产生页面溢出', async ({ page }) => {
        await page.setViewportSize({ width: 375, height: 800 });
        await openEnvironment(page);
        await page.locator('#environment-tab-evolution').click();
        await expect(page.locator('#environment-panel-evolution')).toBeVisible();
        const metrics = await page.evaluate(() => {
            const tab = document.getElementById('environment-tab-evolution');
            const rect = tab.getBoundingClientRect();
            const nav = document.querySelector('.environment-settings-menu');
            return {
                inView: rect.left >= 0 && rect.right <= window.innerWidth,
                noPageOverflow: document.documentElement.scrollWidth <= window.innerWidth,
                navHotzone: nav ? getComputedStyle(document.querySelector('.environment-settings-nav')).minHeight : '0'
            };
        });
        expect(metrics.inView).toBe(true);
        expect(metrics.noPageOverflow).toBe(true);
        expect(parseFloat(metrics.navHotzone)).toBeGreaterThanOrEqual(44);
    });

    test('EC-09: 安全面板摘要常显、规则启停同步，deep-link 可定位到模式', async ({ page }) => {
        await openEnvironment(page);
        await page.locator('#environment-tab-security').click();
        await page.locator('#commandRulesDetails > summary').click();
        await expect(page.locator('#securitySummary')).toContainText('模式');
        await expect(page.locator('#securitySummary')).toContainText('条命令规则');
        // 停用一条规则后摘要立即同步（规则列表常显，不再有折叠黑名单）
        const before = await page.locator('#securitySummary').textContent();
        await page.locator('.command-rule-row .toggle-slider').first().click();
        await expect(page.locator('#securitySummary')).not.toHaveText(before);
        // deep-link 指向模式字段时高亮定位
        await page.evaluate(() => { window.location.hash = '#environments?section=security&field=cfgApprovalMode'; });
        await expect(page.locator('.deep-link-highlight').first()).toBeAttached();
    });

    test('EC-05/08/10: 保存按钮状态机与脏分组计数', async ({ page }) => {
        await page.setViewportSize({ width: 375, height: 800 });
        await openEnvironment(page);
        const button = page.locator('#saveAgentConfigBtn');
        // 已保存态：禁用、中性描边、不再是大块绿色
        await expect(button).toBeDisabled();
        await expect(button).toHaveClass(/is-saved-state/);
        const savedStyle = await page.evaluate(() => {
            const btn = document.getElementById('saveAgentConfigBtn');
            return { bg: getComputedStyle(btn).backgroundColor, width: btn.getBoundingClientRect().width, cls: btn.className };
        });
        expect(savedStyle.bg).not.toBe('rgb(34, 197, 94)');
        expect(savedStyle.cls).not.toContain('btn-success');
        expect(savedStyle.width).toBeLessThan(150);
        // 修改基本参数 → 脏：主色可操作
        await page.locator('#cfgTemperature').fill('0.4');
        await expect(button).toBeEnabled();
        await expect(button).toHaveClass(/btn-primary/);
        await expect(button).toContainText('保存');
        // 切到功能开关再切回：草稿保留，按钮仍为脏状态（EC-10）
        await page.locator('#environment-tab-features').click();
        await page.locator('#environment-tab-basic').click();
        await expect(page.locator('#cfgTemperature')).toHaveValue('0.4');
        await expect(button).toHaveClass(/btn-primary/);
        // 双面板脏 → 状态文本包含未保存数量
        await page.locator('#environment-tab-features').click();
        await page.locator('.toggle-label:has(#cfgHeartbeatEnabled) .toggle-slider').click();
        await page.locator('#environment-tab-basic').click();
        await expect(page.locator('#environmentSaveStatus')).toContainText('2 个分组未保存');
        // 保存成功 → 中性已保存态
        await page.locator('#saveAgentConfigBtn').click();
        await expect(button).toHaveClass(/is-saved-state/);
        await expect(button).toBeDisabled();
    });

    test('R-01: 表单控件继承中文字体栈，不再落到 Arial', async ({ page }) => {
        for (const theme of ['light', 'dark']) {
            for (const viewport of [[1440, 900], [1920, 1080], [2560, 1440], [3840, 2160], [375, 800]]) {
                await page.setViewportSize({ width: viewport[0], height: viewport[1] });
                await page.addInitScript(value => {
                    localStorage.setItem('glados_theme', value);
                    localStorage.setItem('glados_embedded_guide_v1', JSON.stringify({ owner: { enabled: false, hasChoice: true, dismissed: true, started: true, completed: [] } }));
                }, theme);
                await installApiFixtures(page, { '/api/config/agent': AGENT_CONFIG_WITH_METADATA });
                await page.goto('/');
                await page.evaluate(() => { window.location.hash = '#environments'; });
                await expect(page.locator('#environment-panel-basic')).toBeVisible();
                const fonts = await page.evaluate(() => {
                    const pick = el => getComputedStyle(el).fontFamily;
                    return {
                        input: pick(document.getElementById('cfgTemperature')),
                        select: pick(document.getElementById('cfgSandboxBackend') || document.querySelector('#environment-panel-basic select, #environment-panel-security select')),
                        button: pick(document.getElementById('saveAgentConfigBtn')),
                        label: pick(document.querySelector('#environment-panel-basic .form-group > label')),
                        hint: pick(document.querySelector('.environment-settings-panel .form-hint'))
                    };
                });
                for (const [name, family] of Object.entries(fonts)) {
                    expect(family, `${theme}@${viewport[0]} ${name}`).toContain('PingFang SC');
                    expect(family, `${theme}@${viewport[0]} ${name}`).not.toMatch(/\bArial\b/);
                }
            }
        }
    });

    test('R-02: 375px 授权模式为单列单选列表，热区不低于 44px', async ({ page }) => {
        await page.setViewportSize({ width: 375, height: 800 });
        await openEnvironment(page);
        await page.locator('#environment-tab-security').click();
        const metrics = await page.evaluate(() => {
            const grid = document.querySelector('.approval-preset-grid');
            const cards = Array.from(grid.querySelectorAll('.approval-preset-card'));
            const strong = cards[0].querySelector('strong');
            return {
                columns: getComputedStyle(grid).gridTemplateColumns.split(' ').length,
                cardWidths: cards.map(card => Math.round(card.getBoundingClientRect().width)),
                cardHeights: cards.map(card => Math.round(card.getBoundingClientRect().height)),
                titleText: strong.textContent.trim(),
                titleLines: Math.round(strong.getBoundingClientRect().height / parseFloat(getComputedStyle(strong).lineHeight || '22'))
            };
        });
        expect(metrics.columns).toBe(1);
        expect(metrics.cardWidths.every(width => width > 260)).toBe(true);
        expect(metrics.cardHeights.every(height => height >= 44)).toBe(true);
        expect(metrics.titleLines).toBeLessThanOrEqual(1);
        // 切换授权模式 → 摘要同步更新（不只靠颜色表达选中）
        await page.locator('.approval-preset-card:has(input[value="AUTO"])').click();
        await expect(page.locator('#securitySummary')).toContainText('自动模式');
    });

    test('EC-05/EC-11: 通过真实外观面板切换主题，环境配置材质随之变化', async ({ page }) => {
        await openEnvironment(page);
        await expect(page.locator('body')).not.toHaveClass(/dark-theme/);
        const lightBg = await page.evaluate(() =>
            getComputedStyle(document.getElementById('agentConfigForm')).backgroundColor);
        // 真实入口：页头外观按钮 → 配色方案选暗色
        await page.locator('#themeToggle').click();
        await expect(page.locator('#appearancePanel')).toBeVisible();
        await page.locator('[data-appearance-scheme="dark"]').click();
        await expect(page.locator('body')).toHaveClass(/dark-theme/);
        const darkBg = await page.evaluate(() =>
            getComputedStyle(document.getElementById('agentConfigForm')).backgroundColor);
        expect(darkBg).not.toBe(lightBg);
        // 极简开关真实生效（body.minimal-mode + 低装饰变量）
        await page.locator('#minimalAppearanceToggle').check();
        await expect(page.locator('body')).toHaveClass(/minimal-mode/);
        const minimalBg = await page.evaluate(() => getComputedStyle(document.body).getPropertyValue('--card-reading').trim());
        expect(minimalBg.startsWith('#')).toBe(true);
        // 切回亮色并关闭极简，恢复初始材质
        await page.locator('[data-appearance-scheme="light"]').click();
        await page.locator('#minimalAppearanceToggle').uncheck();
        await expect(page.locator('body')).not.toHaveClass(/dark-theme/);
        await expect(page.locator('body')).not.toHaveClass(/minimal-mode/);
    });

    test('EC-08: 保存失败/断网可恢复，保存中防重复提交', async ({ page }) => {
        await openEnvironment(page);
        let mode = 'ok';
        let putCount = 0;
        let releaseSlow;
        const slowGate = new Promise(resolve => { releaseSlow = resolve; });
        await page.route('**/api/config/agent', async route => {
            if (route.request().method() !== 'PUT') return route.fallback();
            putCount++;
            if (mode === '500') {
                await route.fulfill({ status: 500, contentType: 'application/json', body: JSON.stringify({ message: '模拟服务端错误' }) });
            } else if (mode === 'abort') {
                await route.abort('failed');
            } else if (mode === 'slow') {
                await slowGate;
                await route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify({ message: '已保存', configRevision: 2 }) });
            } else {
                await route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify({ message: '已保存', configRevision: 2 }) });
            }
        });
        const button = page.locator('#saveAgentConfigBtn');
        await page.locator('#cfgTemperature').fill('0.5');
        // 服务端 500：失败态可重试，草稿保留
        mode = '500';
        await button.click();
        await expect(page.locator('#environmentSaveStatus')).toContainText('保存失败');
        await expect(button).toBeEnabled();
        await expect(button).toContainText('保存');
        await expect(page.locator('#cfgTemperature')).toHaveValue('0.5');
        // 断网：同样回到失败态
        mode = 'abort';
        await button.click();
        await expect(page.locator('#environmentSaveStatus')).toContainText('保存失败');
        await expect(button).toBeEnabled();
        // 保存中按钮禁用，重复点击只发出一次请求
        mode = 'slow';
        await button.click();
        await expect(button).toBeDisabled();
        const countWhileSaving = putCount;
        await page.evaluate(() => document.getElementById('saveAgentConfigBtn').click());
        // 点击处理同步执行守卫判定：在途期间第二次保存不得发出新 PUT。
        expect(putCount).toBe(countWhileSaving);
        releaseSlow();
        await expect(button).toHaveClass(/is-saved-state/);
        await expect(page.locator('#environmentSaveStatus')).toContainText('当前分组已保存');
        // 恢复成功路径后再修一次，确保失败态完全可恢复
        mode = 'ok';
        await page.locator('#cfgTemperature').fill('0.6');
        await button.click();
        await expect(button).toHaveClass(/is-saved-state/);
    });

    test('EC-02/EC-07: 键盘方向键切换子菜单且焦点环可见', async ({ page }) => {
        await openEnvironment(page);
        await page.locator('#environment-tab-basic').click();
        await expect(page.locator('#environment-panel-basic')).toBeVisible();
        await page.keyboard.press('ArrowRight');
        await expect(page.locator('#environment-panel-features')).toBeVisible();
        const focus = await page.evaluate(() => {
            const el = document.activeElement;
            return { id: el?.id, outline: getComputedStyle(el).outlineWidth };
        });
        expect(focus.id).toBe('environment-tab-features');
        expect(parseFloat(focus.outline)).toBeGreaterThan(0);
        await page.keyboard.press('Home');
        await expect(page.locator('#environment-panel-interface')).toBeVisible();
        await page.keyboard.press('End');
        // End 必须落在最后一个可见子菜单：当前菜单末尾是「工具 → 配置分享工具」
        await expect(page.locator('#environment-panel-tools')).toBeVisible();
        await expect(page.locator('#environment-tab-tools')).toBeFocused();
    });

    test('EC-02/EC-03: 多分辨率下环境配置无横向溢出', async ({ page }) => {
        const viewports = [
            [320, 900], [390, 900], [768, 900], [1024, 900],
            [1920, 1080], [2560, 1440], [3840, 2160]
        ];
        for (const [width, height] of viewports) {
            await page.setViewportSize({ width, height });
            await openEnvironment(page);
            const metrics = await page.evaluate(() => ({
                scrollWidth: document.documentElement.scrollWidth,
                innerWidth: window.innerWidth,
                titleSize: parseFloat(getComputedStyle(document.querySelector('.page-title')).fontSize)
            }));
            expect(metrics.scrollWidth, `width=${width}`).toBeLessThanOrEqual(metrics.innerWidth);
            if (width <= 768) expect(metrics.titleSize, `width=${width}`).toBeLessThanOrEqual(21);
        }
    });

    test('EC-08: 保存 403 无权限进入失败态且可恢复', async ({ page }) => {
        await openEnvironment(page);
        let mode = 'ok';
        await page.route('**/api/config/agent', async route => {
            if (route.request().method() !== 'PUT') return route.fallback();
            if (mode === '403') {
                await route.fulfill({ status: 403, contentType: 'application/json', body: JSON.stringify({ message: '当前账号无权修改该配置' }) });
                return;
            }
            await route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify({ message: '已保存', configRevision: 3 }) });
        });
        const button = page.locator('#saveAgentConfigBtn');
        await page.locator('#cfgTemperature').fill('0.7');
        mode = '403';
        await button.click();
        await expect(page.locator('#environmentSaveStatus')).toContainText('保存失败');
        await expect(button).toBeEnabled();
        await expect(page.locator('#cfgTemperature')).toHaveValue('0.7');
        mode = 'ok';
        await button.click();
        await expect(button).toHaveClass(/is-saved-state/);
    });

    test('EC-10: 未保存离开有确认守卫，继续编辑保留草稿、放弃后恢复', async ({ page }) => {
        await openEnvironment(page);
        await page.locator('#cfgTemperature').fill('0.8');
        // 切换主页面 → 未保存确认框出现
        await page.evaluate(() => { window.location.hash = '#chat'; });
        await expect(page.locator('#confirmOk')).toBeVisible();
        // 继续编辑：留在环境配置，草稿保留
        await page.locator('#confirmCancel').click();
        await expect(page.locator('#page-environments')).toHaveClass(/active/);
        await expect(page.locator('#cfgTemperature')).toHaveValue('0.8');
        // 放弃并离开：切换成功；再回来时为服务端值
        // （再次导航会立即弹第二个确认框，用 last() 定位当前活跃弹窗）
        await page.evaluate(() => { window.location.hash = '#chat'; });
        const secondConfirm = page.locator('.modal').last();
        await expect(secondConfirm.locator('#confirmOk')).toBeVisible();
        await secondConfirm.locator('#confirmOk').click();
        await expect(page.locator('#page-chat')).toHaveClass(/active/);
        await page.evaluate(() => { window.location.hash = '#environments'; });
        await expect(page.locator('#cfgTemperature')).not.toHaveValue('0.8');
        await expect(page.locator('#saveAgentConfigBtn')).toHaveClass(/is-saved-state/);
    });

    test('EC-07: 审计 AI 未开启时模型选择不可见，开启后可选', async ({ page }) => {
        await openEnvironment(page);
        await page.locator('#environment-tab-security').click();
        const modelSelect = page.locator('#cfgAuditAiModel');
        // 默认关闭 → 模型选择隐藏
        await expect(modelSelect).toBeHidden();
        await page.locator('#auditAiDetails > summary').click();
        await page.locator('.toggle-label:has(#cfgAuditAiEnabled) .toggle-slider').click();
        await expect(modelSelect).toBeVisible();
        await expect(modelSelect).toBeEnabled();
    });

    test('EC-07: 更新源校验错误态随输入实时恢复', async ({ page }) => {
        await openEnvironment(page);
        await page.locator('#environment-tab-external-services').click();
        await page.locator('#cfgUpdateUrl').fill('http://update.example.com');
        // 强制 HTTPS 默认开启：输入 HTTP 地址立即标错并给出文字说明
        await expect(page.locator('#cfgUpdateUrl')).toHaveClass(/input-invalid/);
        await expect(page.locator('[data-update-url-security-error]')).toContainText('https://');
        // 修正为 HTTPS：错误态与错误文字随输入实时消失
        await page.locator('#cfgUpdateUrl').fill('https://update.example.com');
        await expect(page.locator('#cfgUpdateUrl')).not.toHaveClass(/input-invalid/);
        await expect(page.locator('[data-update-url-security-error]')).toHaveCount(0);
        // 强制 HTTPS 开启时提交 HTTP 地址：校验拦截，不发请求、保持脏态
        await page.locator('#cfgUpdateUrl').fill('http://update.example.com');
        await page.locator('#cfgRequireHttpsUpdates').check();
        const button = page.locator('#saveAgentConfigBtn');
        await button.click();
        await expect(button).toHaveClass(/btn-primary/);
        await expect(button).toBeEnabled();
    });

    test('EC-08: 401 登录失效弹出登录遮罩且保存进入失败态', async ({ page }) => {
        await openEnvironment(page);
        await page.route('**/api/config/agent', async route => {
            if (route.request().method() !== 'PUT') return route.fallback();
            await route.fulfill({ status: 401, contentType: 'application/json', body: JSON.stringify({ message: '登录已失效' }) });
        });
        await page.locator('#cfgTemperature').fill('0.9');
        await page.locator('#saveAgentConfigBtn').click();
        await expect(page.locator('#loginOverlay')).toHaveClass(/active/);
        await expect(page.locator('body')).toHaveClass(/auth-required/);
        // 遮罩之下保存状态机同样进入失败态，重登后可直接重试
        await expect(page.locator('#environmentSaveStatus')).toContainText('保存失败');
        await expect(page.locator('#saveAgentConfigBtn')).toBeEnabled();
    });

    test('EC-07: 键盘聚焦表单控件时焦点环可见', async ({ page }) => {
        await openEnvironment(page);
        await page.locator('#environment-tab-basic').click();
        // 从活动 tab 连续 Tab，直到焦点落入当前面板内的表单控件
        let focused = null;
        for (let i = 0; i < 60; i++) {
            await page.keyboard.press('Tab');
            focused = await page.evaluate(() => ({
                tag: document.activeElement?.tagName,
                inPanel: !!document.activeElement?.closest('.environment-settings-panel'),
                outline: getComputedStyle(document.activeElement).outlineWidth
            }));
            if (focused.tag === 'INPUT' && focused.inPanel) break;
        }
        expect(focused.tag).toBe('INPUT');
        expect(focused.inPanel).toBe(true);
        expect(parseFloat(focused.outline)).toBeGreaterThan(0);
    });
});

test.describe('EC-05: 十个子菜单语义色对比度', () => {
    const PANELS = ['interface', 'basic', 'node', 'features', 'evolution', 'harness', 'security', 'marketplace', 'external-services', 'tools'];
    const THEMES = ['light', 'dark', 'minimal'];

    for (const theme of THEMES) {
        test(`${theme}: 每页标题/说明/输入文字对比度达标`, async ({ page }) => {
            test.setTimeout(240_000);
            await page.addInitScript(value => {
                localStorage.setItem('glados_theme', value);
                localStorage.setItem('glados_embedded_guide_v1', JSON.stringify({ owner: { enabled: false, hasChoice: true, dismissed: true, started: true, completed: [] } }));
            }, theme);
            await installApiFixtures(page, { '/api/config/agent': AGENT_CONFIG_WITH_METADATA });
            await page.setViewportSize({ width: 1440, height: 900 });
            await page.goto('/');
            await page.evaluate(() => { window.location.hash = '#environments'; });
            await expect(page.locator('#page-environments')).toHaveClass(/active/);
            for (const panel of PANELS) {
                await page.locator(`#environment-tab-${panel}`).click();
                await expect(page.locator(`#environment-panel-${panel}`)).toBeVisible();
                const results = await measureTextContrast(page, [
                    `#environment-panel-${panel} .environment-panel-heading h2`,
                    `#environment-panel-${panel} .environment-panel-heading p`,
                    `#environment-panel-${panel} input[type="text"], #environment-panel-${panel} input[type="number"]`
                ]);
                const failures = results.filter(item => !item.passes);
                expect(failures, `${theme}/${panel} 对比度不足：${JSON.stringify(failures)}`).toEqual([]);
            }
        });
    }
});

test.describe('EC-04/EC-05: 十个子菜单 × 四主题布局契约', () => {
    const PANELS = ['interface', 'basic', 'node', 'features', 'evolution', 'harness', 'security', 'marketplace', 'external-services', 'tools'];
    const THEMES = [
        { id: 'light', appearance: { colorScheme: 'light', minimalAppearance: false } },
        { id: 'dark', appearance: { colorScheme: 'dark', minimalAppearance: false } },
        { id: 'minimal-light', appearance: { colorScheme: 'light', minimalAppearance: true } },
        { id: 'minimal-dark', appearance: { colorScheme: 'dark', minimalAppearance: true } }
    ];

    for (const theme of THEMES) {
        test(`${theme.id}: 每个子菜单标题/说明/控件档位与无横向溢出`, async ({ page }) => {
            test.setTimeout(180_000);
            await page.addInitScript(value => {
                localStorage.setItem('glados_appearance', JSON.stringify({ version: 2, ...value }));
                localStorage.setItem('glados_embedded_guide_v1', JSON.stringify({ owner: { enabled: false, hasChoice: true, dismissed: true, started: true, completed: [] } }));
            }, theme.appearance);
            await installApiFixtures(page, { '/api/config/agent': AGENT_CONFIG_WITH_METADATA });
            for (const viewport of [
                { label: '1080p', width: 1920, height: 1080 },
                { label: '2K', width: 2560, height: 1440 },
                { label: '4K', width: 3840, height: 2160 }
            ]) {
                await page.setViewportSize({ width: viewport.width, height: viewport.height });
                await page.goto('/');
                await page.evaluate(() => { window.location.hash = '#environments'; });
                await expect(page.locator('#page-environments')).toHaveClass(/active/);
                for (const panel of PANELS) {
                    await page.locator(`#environment-tab-${panel}`).click();
                    await expect(page.locator(`#environment-panel-${panel}`)).toBeVisible();
                    const metrics = await page.evaluate(panelId => {
                        const panel = document.getElementById(`environment-panel-${panelId}`);
                        const h2 = panel.querySelector('.environment-panel-heading h2');
                        const desc = panel.querySelector('.environment-panel-heading p');
                        const controls = Array.from(panel.querySelectorAll('input[type="text"], input[type="number"], select'))
                            .filter(el => el.offsetParent !== null);
                        return {
                            overflow: document.documentElement.scrollWidth > window.innerWidth,
                            h2Size: h2 ? parseFloat(getComputedStyle(h2).fontSize) : null,
                            descSize: desc ? parseFloat(getComputedStyle(desc).fontSize) : null,
                            controlHeights: controls.map(el => Math.round(el.getBoundingClientRect().height)),
                            fontFamily: h2 ? getComputedStyle(h2).fontFamily : ''
                        };
                    }, panel);
                    const label = `${theme.id}/${viewport.label}/${panel}`;
                    expect(metrics.overflow, `${label} 横向溢出`).toBe(false);
                    expect(metrics.h2Size, `${label} 页面标题`).toBe(20);
                    expect(metrics.descSize, `${label} 页面说明`).toBe(13);
                    if (metrics.controlHeights.length) {
                        expect(metrics.controlHeights.every(h => h === 42), `${label} 控件高 42px`).toBe(true);
                    }
                    expect(metrics.fontFamily, `${label} 字体`).toContain('PingFang SC');
                }
                // 每个主题和桌面分辨率留存一张安全页全页截图作为视觉证据。
                await page.locator('#environment-tab-security').click();
                await expect(page.locator('#environment-panel-security')).toBeVisible();
                await page.screenshot({ path: `test-results/ec-visual/${theme.id}-${viewport.label}-security.png`, fullPage: true });
            }
        });
    }
});
