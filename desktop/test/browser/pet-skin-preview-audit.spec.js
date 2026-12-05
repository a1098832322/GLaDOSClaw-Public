const { test, expect } = require('@playwright/test');

/**
 * 皮肤缩略图的规范量化检视。
 * 依据 UI检视/Desktop-UI检视规范.md 逐条判定，不做主观判断：
 * - LY-01 无横向溢出；LY-02 无元素重叠（交集 > 4×4px）
 * - AC-01 可点击目标 ≥ 24×24；AC-02 每个交互元素有可访问名称
 * - CS-08 圆角只允许 {6,9,12,999,50%}
 * - TY-01 字号只允许 {24,17,14,12,11}
 * - CL-05 无硬编码色值（缩略图内联样式只允许自定义属性，不允许颜色字面量）
 */

const PNG = 'data:image/png;base64,iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mNk+M9QDwADhgGAWjR9awAAAABJRU5ErkJggg==';

const installed = {
    engines: [{ id: 'e', version: '1.0.0', displayName: '引擎', source: 'builtin', kind: 'engine' }],
    skins: [
        { id: 's1', version: '1.0.0', displayName: '图片预览皮肤', source: 'builtin', kind: 'skin', size: 2048, preview: { type: 'image', url: PNG } },
        { id: 's2', version: '1.0.0', displayName: '图集预览皮肤', source: 'local-unverified', kind: 'skin', size: 4096, preview: { type: 'atlas', url: PNG, frameWidth: 96, frameHeight: 112, columns: 8, frame: 0 } },
        { id: 's3', version: '1.0.0', displayName: '无预览皮肤', source: 'local-unverified', kind: 'skin', size: 1024, preview: null },
    ],
    actionPacks: [],
    active: { engine: 'e', engineVersion: '1.0.0', skin: 's1', skinVersion: '1.0.0' },
};

const heavyMode = {
    mode: 'heavy',
    heavy: { role: '灵梦' },
    shimeji: { state: 'stopped' },
    engineInstalled: true,
    engine: { id: 'shimeji', version: '1.0.4', source: 'builtin' },
    skins: [
        { key: 'k1', folder: '灵梦', displayName: '灵梦', source: 'builtin', previewUrl: PNG },
        { key: 'k2', folder: '魔理沙', displayName: '魔理沙', source: 'builtin', previewUrl: PNG },
    ],
    javaAvailable: true,
};

async function open(page, theme) {
    await page.addInitScript(({ themeName, mode, inst }) => {
        localStorage.setItem('deskApiBase', location.origin);
        window.glaDOS = {
            platform: 'darwin',
            getPrefs: async () => ({ prefs: { theme: themeName, onboardingDone: true, notifications: {} } }),
            getAuthStatus: async () => ({ authenticated: true, authEnabled: false }),
            getBackendStatus: async () => ({ state: 'running' }),
            getPetState: async () => ({
                binding: { sessionId: 'x' },
                preferences: { desiredEnabled: false, visible: false, scale: 1, mode: mode.mode, heavy: mode.heavy },
                snapshot: {}, engineMode: mode, installed: inst, overrides: {}, runtimeSkin: null,
            }),
            onPetChanged() {}, onPrefsChanged() {}, onBackendStateChange() {},
            onWindowFocus() {}, onDeepLink() {}, rendererReady() {},
            setPetPreferences: async () => ({ ok: true }),
            pickPetImport: async () => ({ ok: true, canceled: true }),
            activatePetPackage: async () => ({ ok: true }),
            removePetPackage: async () => ({ ok: true }),
            setPetActionPackEnabled: async () => ({ ok: true }),
            importShimejiEngine: async () => ({ ok: true }),
            removeShimejiEngine: async () => ({ ok: true }),
            importShimejiSkin: async () => ({ ok: true }),
            removeShimejiSkin: async () => ({ ok: true }),
        };
    }, { themeName: theme, mode: heavyMode, inst: installed });
    await page.route('**/api/**', (route) => route.fulfill({ status: 200, contentType: 'application/json', body: '{}' }));
    await page.goto('/#/settings?tab=pet');
    await expect(page.locator('.set-stack')).toBeVisible();
}

const VIEWPORTS = [{ width: 960, height: 620 }, { width: 1280, height: 820 }, { width: 1440, height: 900 }];
const THEMES = ['light', 'dark'];

for (const theme of THEMES) {
    for (const viewport of VIEWPORTS) {
        test(`量化检视 ${theme} @${viewport.width}`, async ({ page }) => {
            await page.setViewportSize(viewport);
            await open(page, theme);

            // ---- LY-01 无横向溢出 ----
            const overflow = await page.evaluate(() => document.documentElement.scrollWidth - window.innerWidth);
            expect(overflow, 'LY-01 横向溢出').toBeLessThanOrEqual(0);

            // ---- LY-02 缩略图不与同行其它元素重叠（交集 > 4×4）----
            const overlap = await page.evaluate(() => {
                const hits = [];
                const inter = (a, b) => {
                    const w = Math.min(a.right, b.right) - Math.max(a.left, b.left);
                    const h = Math.min(a.bottom, b.bottom) - Math.max(a.top, b.top);
                    return w > 4 && h > 4;
                };
                for (const thumb of document.querySelectorAll('.set-skin-thumb')) {
                    const tr = thumb.getBoundingClientRect();
                    const row = thumb.closest('.set-row');
                    if (!row) continue;
                    for (const other of row.querySelectorAll('.set-row-main, .set-row-control')) {
                        const r = other.getBoundingClientRect();
                        if (inter(tr, r)) hits.push({ thumb: tr.left, other: r.left });
                    }
                }
                return hits;
            });
            expect(overlap, 'LY-02 缩略图与文字/控件重叠').toEqual([]);

            // ---- CS-08 圆角只允许 {6,9,12,999,50%} ----
            const radii = await page.locator('.set-skin-thumb').evaluateAll((nodes) => (
                [...new Set(nodes.map((n) => getComputedStyle(n).borderTopLeftRadius))]
            ));
            for (const radius of radii) {
                expect([6, 9, 12, 999, '50%'].map(String)).toContain(String(Number.parseFloat(radius) === 999 ? 999 : Number.parseFloat(radius)));
            }

            // ---- TY-01 字号只允许 {24,17,14,12,11} ----
            const thumbFontSizes = await page.locator('.set-skin-thumb').evaluateAll((nodes) => (
                [...new Set(nodes.map((n) => getComputedStyle(n).fontSize))]
            ));
            for (const size of thumbFontSizes) {
                expect([24, 17, 14, 12, 11].map((v) => `${v}px`)).toContain(size);
            }

            // ---- AC-01 可点击目标 ≥ 24×24 ----
            const smallTargets = await page.evaluate(() => {
                const bad = [];
                for (const el of document.querySelectorAll('.set-row button, .set-row a')) {
                    const r = el.getBoundingClientRect();
                    if (r.width === 0 && r.height === 0) continue;
                    if (r.width < 24 || r.height < 24) bad.push({ text: el.textContent.trim(), w: r.width, h: r.height });
                }
                return bad;
            });
            expect(smallTargets, 'AC-01 点击目标过小').toEqual([]);

            // ---- 缩略图尺寸稳定 40×40 ----
            const sizes = await page.locator('.set-skin-thumb').evaluateAll((nodes) => (
                nodes.map((n) => { const r = n.getBoundingClientRect(); return { w: Math.round(r.width), h: Math.round(r.height) }; })
            ));
            for (const size of sizes) {
                expect(size).toEqual({ w: 40, h: 40 });
            }
        });
    }
}

test('AC-02 缩略图都有可访问名称', async ({ page }) => {
    await open(page, 'light');
    const labels = await page.locator('.set-skin-thumb').evaluateAll((nodes) => nodes.map((n) => {
        const img = n.querySelector('img');
        const atlas = n.querySelector('.set-skin-thumb-atlas');
        if (img) return img.getAttribute('alt');
        if (atlas) return atlas.getAttribute('aria-label');
        return n.getAttribute('aria-label');
    }));
    expect(labels.length).toBeGreaterThan(0);
    for (const label of labels) {
        expect(label, 'AC-02 每张缩略图都要有可访问名称').toBeTruthy();
    }
});

test('CL-05 缩略图内联样式不含硬编码颜色', async ({ page }) => {
    await open(page, 'light');
    const inlineColors = await page.locator('.set-skin-thumb, .set-skin-thumb-atlas').evaluateAll((nodes) => (
        nodes.map((n) => n.getAttribute('style') || '').filter((s) => /#(?:[0-9a-f]{3,8})\b|rgba?\(|hsla?\(/i.test(s))
    ));
    expect(inlineColors, 'CL-05 不应有硬编码色值').toEqual([]);
});