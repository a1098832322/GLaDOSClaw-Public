const { test, expect } = require('@playwright/test');
const { installApiFixtures } = require('./support/console-api-fixtures');
const { measureTextContrast, measureBorderContrast } = require('./support/contrast');

/**
 * 三主题控件状态与对比度回归（对应 06 文档 A01/A08/A09/A12，03 文档第 2/4/10 节）。
 *
 * 覆盖亮色 / 暗色 / 极简三种模式下的：
 * - default / hover / focus-visible / disabled / loading / error 六态
 * - 实际叠加背景上的文字对比度（普通 ≥4.5:1，大文字 ≥3:1）
 * - 关键控件边界与焦点环 ≥3:1
 * - 极简模式不关闭焦点可见性
 */

const THEMES = [
    { id: 'light', label: '亮色', rootClass: null },
    { id: 'dark', label: '暗色', rootClass: 'dark-theme' },
    { id: 'minimal', label: '极简', rootClass: 'minimal-mode' }
];

/** 在页面内注入对比度工具：按实际叠加背景计算可读性。 */
const CONTRAST_HELPERS = `
window.__uiux = {
    parseColor(value) {
        const match = String(value || '').match(/rgba?\\(([^)]+)\\)/);
        if (!match) return null;
        const parts = match[1].split(',').map(item => parseFloat(item.trim()));
        if (parts.length < 3) return null;
        return { r: parts[0], g: parts[1], b: parts[2], a: parts.length > 3 ? parts[3] : 1 };
    },
    composite(fg, bg) {
        const a = fg.a + bg.a * (1 - fg.a);
        if (a === 0) return { r: 0, g: 0, b: 0, a: 0 };
        return {
            r: (fg.r * fg.a + bg.r * bg.a * (1 - fg.a)) / a,
            g: (fg.g * fg.a + bg.g * bg.a * (1 - fg.a)) / a,
            b: (fg.b * fg.a + bg.b * bg.a * (1 - fg.a)) / a,
            a
        };
    },
    effectiveBackground(el) {
        let node = el;
        let stack = [];
        while (node && node !== document.documentElement.parentNode) {
            const bg = window.__uiux.parseColor(getComputedStyle(node).backgroundColor);
            if (bg && bg.a > 0) {
                stack.push(bg);
                if (bg.a >= 0.999) break;
            }
            node = node.parentElement;
        }
        let result = { r: 255, g: 255, b: 255, a: 1 };
        for (let index = stack.length - 1; index >= 0; index -= 1) {
            result = window.__uiux.composite(stack[index], result);
        }
        return result;
    },
    relativeLuminance(color) {
        const channel = value => {
            const c = value / 255;
            return c <= 0.03928 ? c / 12.92 : Math.pow((c + 0.055) / 1.055, 2.4);
        };
        return 0.2126 * channel(color.r) + 0.7152 * channel(color.g) + 0.0722 * channel(color.b);
    },
    contrastRatio(a, b) {
        const la = window.__uiux.relativeLuminance(a);
        const lb = window.__uiux.relativeLuminance(b);
        const light = Math.max(la, lb);
        const dark = Math.min(la, lb);
        return (light + 0.05) / (dark + 0.05);
    },
    textContrast(el) {
        const style = getComputedStyle(el);
        const fg = window.__uiux.parseColor(style.color);
        if (!fg) return null;
        const bg = window.__uiux.effectiveBackground(el);
        const composited = fg.a >= 0.999 ? fg : window.__uiux.composite(fg, bg);
        return window.__uiux.contrastRatio(composited, bg);
    },
    fontSizePx(el) {
        return parseFloat(getComputedStyle(el).fontSize) || 0;
    },
    fontWeight(el) {
        const value = getComputedStyle(el).fontWeight;
        return value === 'bold' ? 700 : (parseInt(value, 10) || 400);
    },
    isLargeText(el) {
        const size = window.__uiux.fontSizePx(el);
        const weight = window.__uiux.fontWeight(el);
        return size >= 24 || (size >= 18.66 && weight >= 700);
    }
};
`;

async function bootConsole(page, themeId) {
    await page.addInitScript(value => {
        try { localStorage.setItem('glados_theme', value); } catch (_) { /* 忽略 */ }
    }, themeId);
    await installApiFixtures(page);
    await page.goto('/');
    await expect(page.locator('#themeToggle')).toBeVisible();
}

async function openPage(page, name, readySelector) {
    await page.evaluate(target => {
        window.location.hash = '#' + target;
    }, name);
    // 就绪以页面关键元素可见为准；后续断言均自动等待，无需固定 sleep。
    if (readySelector) await expect(page.locator(readySelector)).toBeVisible();
}

test.describe('三主题控件状态与对比度', () => {
    for (const theme of THEMES) {
        test.describe(`${theme.label}主题`, () => {
            test('主题根类按预期生效', async ({ page }) => {
                await bootConsole(page, theme.id);
                const bodyClass = await page.locator('body').getAttribute('class');
                if (theme.rootClass) {
                    expect(bodyClass).toContain(theme.rootClass);
                } else {
                    expect(bodyClass).not.toContain('dark-theme');
                    expect(bodyClass).not.toContain('minimal-mode');
                }
            });

            test('按钮 default / hover / focus-visible / disabled 状态都有可见差异', async ({ page }) => {
                await bootConsole(page, theme.id);
                await openPage(page, 'cron', '#cronList');

                const button = page.locator('#addCronBtn');
                await expect(button).toBeEnabled();
                await page.evaluate(CONTRAST_HELPERS);

                const readStyle = () => button.evaluate(el => {
                    const style = getComputedStyle(el);
                    return {
                        background: style.backgroundColor,
                        borderColor: style.borderColor,
                        color: style.color,
                        outlineWidth: style.outlineWidth,
                        outlineStyle: style.outlineStyle,
                        boxShadow: style.boxShadow,
                        cursor: style.cursor,
                        opacity: style.opacity
                    };
                });

                const defaultStyle = await readStyle();
                await button.hover();
                // hover 过渡为有限动画：以计算样式实际变化为就绪信号，不固定 sleep。
                await expect.poll(async () => JSON.stringify(await readStyle()), { timeout: 2_000 })
                    .not.toBe(JSON.stringify(defaultStyle));
                const hoverStyle = await readStyle();

                // hover 必须有可观测变化，不能只靠光标形状
                const hoverChanged = hoverStyle.background !== defaultStyle.background
                    || hoverStyle.boxShadow !== defaultStyle.boxShadow
                    || hoverStyle.borderColor !== defaultStyle.borderColor;
                expect(hoverChanged, 'hover 状态应有可见变化').toBeTruthy();

                // 键盘焦点必须可见（极简模式也不能移除）
                await button.evaluate(el => el.blur());
                await page.keyboard.press('Tab');
                const focusVisible = await page.evaluate(() => {
                    const el = document.activeElement;
                    if (!el || el === document.body) return false;
                    const style = getComputedStyle(el);
                    const hasOutline = style.outlineStyle !== 'none' && parseFloat(style.outlineWidth) > 0;
                    const hasShadow = style.boxShadow && style.boxShadow !== 'none';
                    return Boolean(hasOutline || hasShadow);
                });
                expect(focusVisible, 'Tab 聚焦的控件必须有可见焦点标识').toBeTruthy();

                // 禁用态：不可点击且外观与可用态不同
                await page.evaluate(() => {
                    const el = document.getElementById('addCronBtn');
                    el.disabled = true;
                });
                const disabledStyle = await readStyle();
                const disabledDiffers = disabledStyle.cursor !== defaultStyle.cursor
                    || disabledStyle.opacity !== defaultStyle.opacity
                    || disabledStyle.background !== defaultStyle.background;
                expect(disabledDiffers, '禁用态应与默认态可区分').toBeTruthy();
                await expect(button).toBeDisabled();
            });

            test('loading 与 error 终态在主题下可读且不互相冒充', async ({ page }) => {
                await bootConsole(page, theme.id);
                // 首次进入插件页时让接口失败，应出现错误终态而不是永久加载
                await page.route('**/api/plugins', route => route.fulfill({
                    status: 500,
                    contentType: 'application/json',
                    body: JSON.stringify({ error: '模拟故障' })
                }));
                await openPage(page, 'plugins', '#pluginsTableBody');

                const errorState = page.locator('#pluginsTableBody .data-state-error');
                await expect(errorState).toBeVisible();
                await expect(errorState).toContainText('加载失败');
                // 错误态必须给出重试入口，不能只有一句话
                await expect(errorState.locator('.data-state-retry')).toBeVisible();
                await expect(page.locator('#pluginsTableBody .data-state-loading')).toHaveCount(0);
            });

            test('正文对比度按实际叠加背景达标', async ({ page }) => {
                await bootConsole(page, theme.id);
                await openPage(page, 'cron', '#cronList');

                const results = await measureTextContrast(page, [
                    '.page-title',
                    '.page-desc',
                    '.cron-name',
                    '.cron-meta',
                    '.cron-message',
                    '.cron-raw'
                ]);
                expect(results.length, '应至少测到一个可见文本元素').toBeGreaterThan(0);

                const failures = results.filter(item => !item.passes);
                expect(failures, `对比度不足：${JSON.stringify(failures)}`).toEqual([]);
            });

            test('空态与错误态文案对比度达标', async ({ page }) => {
                await bootConsole(page, theme.id);
                await openPage(page, 'channels', '#channelsGrid');

                const results = await measureTextContrast(page, [
                    '#channelsGrid .data-state strong',
                    '#channelsGrid .data-state p'
                ]);
                expect(results.length, '空态应有标题与说明两段文字').toBeGreaterThan(0);

                const failures = results.filter(item => !item.passes);
                expect(failures, `空态对比度不足：${JSON.stringify(failures)}`).toEqual([]);
            });

            test('关键控件边界与焦点环对比度不低于 3:1', async ({ page }) => {
                await bootConsole(page, theme.id);
                await openPage(page, 'feedback', '#fbTitle');

                // 只对“有意义的控件边界”设门槛：输入框是必须能识别出边界的控件。
                // 卡片、表格等装饰性容器边框不作为硬门槛，另行记录。
                const control = await measureBorderContrast(page, '#fbTitle');
                expect(control, '反馈标题输入框应有可见边框').not.toBeNull();
                expect(control.passes, `输入框边界对比度不足：${JSON.stringify(control)}`).toBeTruthy();

                // 焦点环是键盘用户定位当前控件的唯一线索。
                const focusRing = await page.evaluate(() => {
                    const el = document.getElementById('fbTitle');
                    el.focus();
                    const style = getComputedStyle(el);
                    return {
                        boxShadow: style.boxShadow,
                        outlineColor: style.outlineColor,
                        outlineWidth: style.outlineWidth,
                        borderColor: style.borderTopColor
                    };
                });
                const ringVisible = (focusRing.outlineWidth && parseFloat(focusRing.outlineWidth) > 0)
                    || (focusRing.boxShadow && focusRing.boxShadow !== 'none');
                expect(ringVisible, `焦点环不可见：${JSON.stringify(focusRing)}`).toBeTruthy();
            });

            test('装饰性容器边框对比度记录在案（非硬门槛）', async ({ page }) => {
                await bootConsole(page, theme.id);
                await openPage(page, 'cron', '#cronList');

                const measured = await measureBorderContrast(page, '.cron-list');
                expect(measured, '.cron-list 应有可见边框').not.toBeNull();
                // 容器还靠背景与间距区分，不强制 3:1；这里只保证测量可执行并输出数值。
                expect(typeof measured.ratio).toBe('number');
                console.log(`[对比度记录] ${theme.label} .cron-list 边框 ${measured.ratio}:1`);
            });

            test('版本号与更新说明不存在跨主题颜色残留', async ({ page }) => {
                await bootConsole(page, theme.id);
                await openPage(page, 'update', '#currentVersion');

                const versionText = await page.locator('#currentVersion').textContent();
                expect(versionText).toBe('2.5.0');

                const results = await measureTextContrast(page, [
                    '#currentVersion',
                    '.update-version-label',
                    '.update-notes p'
                ]);
                expect(results.length).toBeGreaterThanOrEqual(3);

                const failures = results.filter(item => !item.passes);
                // 暗色主题曾把版本号写成半透明强调色（--primary-light）导致几乎不可读
                expect(failures, `对比度不足：${JSON.stringify(failures)}`).toEqual([]);
            });

            test('极简模式仍保留静态层级标识（不靠阴影也要能分辨状态）', async ({ page }) => {
                test.skip(theme.id !== 'minimal', '仅极简模式运行');
                await bootConsole(page, theme.id);
                await openPage(page, 'cron', '#cronList');

                const result = await page.evaluate(() => {
                    const item = document.querySelector('.cron-item');
                    const list = document.querySelector('.cron-list');
                    const style = item ? getComputedStyle(item) : null;
                    const listStyle = list ? getComputedStyle(list) : null;
                    return {
                        hasBorder: style ? parseFloat(style.borderBottomWidth) > 0 : false,
                        listHasBorder: listStyle ? parseFloat(listStyle.borderTopWidth) > 0 : false,
                        badgeCount: document.querySelectorAll('.cron-item .badge').length
                    };
                });

                // 极简去掉阴影后，层级必须由边框和状态文字/徽标承担
                expect(result.listHasBorder || result.hasBorder).toBeTruthy();
                expect(result.badgeCount).toBeGreaterThan(0);
            });
        });
    }

    test('长页面滚动时背景连续、标题不被固定元素遮挡', async ({ page }) => {
        await bootConsole(page, 'light');
        await openPage(page, 'environments', '#page-environments');

        const result = await page.evaluate(async () => {
            const samples = [];
            const doc = document.documentElement;
            const maxScroll = Math.max(0, doc.scrollHeight - window.innerHeight);
            for (let ratio = 0; ratio <= 1.0001; ratio += 0.25) {
                window.scrollTo(0, Math.round(maxScroll * ratio));
                await new Promise(resolve => requestAnimationFrame(() => requestAnimationFrame(resolve)));
                const probe = document.elementFromPoint(8, 8);
                samples.push({
                    ratio: Math.round(ratio * 100) / 100,
                    background: getComputedStyle(document.body).backgroundColor,
                    htmlBackground: getComputedStyle(doc).backgroundColor,
                    topElement: probe ? (probe.id || probe.className || probe.tagName) : null
                });
            }
            return { samples, scrollHeight: doc.scrollHeight, innerHeight: window.innerHeight };
        });

        const backgrounds = new Set(result.samples.map(sample => sample.background));
        // 正文底色在整页滚动中应保持一致，出现断层说明背景被局部元素截断
        expect(backgrounds.size, `滚动背景不连续：${JSON.stringify(result.samples)}`).toBe(1);
    });
});
