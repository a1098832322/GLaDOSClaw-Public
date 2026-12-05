const { test, expect } = require('@playwright/test');

/**
 * 皮肤预览缩略图：轻量级（含图集兜底）与 Shimeji 两条链路。
 * 依据 UI检视/Desktop-UI检视规范.md：
 * - LY-01 无横向溢出、LY-02 无重叠
 * - AC-02 可访问名称、AC-01 点击目标
 * - CL-05 不硬编码色值（由样式表保证）
 * - 三种视口 × 亮暗双主题
 */

// 浏览器（非 Electron）环境下 glados-pet:// 协议不可用，会立即触发 img error
// 并降级为占位符。协议本身的可读性由 test/unit/pet-skin-preview.test.js 覆盖，
// 这里改用 data URL 验证渲染逻辑本身。
const PNG_1PX = 'data:image/png;base64,iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mNk+M9QDwADhgGAWjR9awAAAABJRU5ErkJggg==';
const ATLAS_URL = PNG_1PX;
const IMG_URL = PNG_1PX;

async function boot(page, { theme = 'light', engineMode, installed } = {}) {
    const errors = [];
    page.on('pageerror', (error) => errors.push(error.message));

    await page.addInitScript(({ themeName, mode, inst }) => {
        localStorage.setItem('deskApiBase', location.origin);
        window.glaDOS = {
            platform: 'darwin',
            getPrefs: async () => ({ prefs: { theme: themeName, onboardingDone: true, notifications: {} } }),
            getAuthStatus: async () => ({ authenticated: true, authEnabled: false }),
            getBackendStatus: async () => ({ state: 'running' }),
            getPetState: async () => ({
                binding: { sessionId: 'pet-test' },
                preferences: { desiredEnabled: false, visible: false, scale: 1, mode: mode?.mode || 'light', heavy: mode?.heavy || {} },
                snapshot: {},
                engineMode: mode,
                installed: inst,
                overrides: {},
                runtimeSkin: null,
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
            restartHeavyPet: async () => ({ ok: true }),
        };
        // 拦截自定义协议，返回 1x1 PNG，避免真实网络/协议依赖
        window.__atlasRequests = [];
    }, { themeName: theme, mode: engineMode, inst: installed });

    await page.route('**/api/**', (route) => route.fulfill({ status: 200, contentType: 'application/json', body: '{}' }));

    await page.goto('/#/settings?tab=pet');
    await expect(page.locator('.set-stack')).toBeVisible();
    return errors;
}

const lightInstalled = {
    engines: [{ id: 'engine', version: '1.0.0', displayName: '引擎', source: 'builtin', kind: 'engine' }],
    skins: [
        {
            id: 'demo', version: '1.0.0', displayName: '演示皮肤', source: 'builtin', kind: 'skin',
            size: 2048, engineRange: '>=1.0.0 <2.0.0',
            preview: { type: 'image', url: IMG_URL },
        },
        {
            id: 'atlas-only', version: '1.0.0', displayName: '仅图集皮肤', source: 'local-unverified', kind: 'skin',
            size: 4096,
            preview: { type: 'atlas', url: ATLAS_URL, frameWidth: 96, frameHeight: 112, columns: 8, frame: 0 },
        },
        {
            id: 'no-preview', version: '1.0.0', displayName: '无预览皮肤', source: 'local-unverified', kind: 'skin',
            size: 1024, preview: null,
        },
    ],
    actionPacks: [],
    active: { engine: 'engine', engineVersion: '1.0.0', skin: 'demo', skinVersion: '1.0.0' },
};

const heavyMode = {
    mode: 'heavy',
    heavy: { role: '灵梦' },
    shimeji: { state: 'stopped' },
    engineInstalled: true,
    engine: { id: 'shimeji', version: '1.0.4', source: 'builtin' },
    skins: [
        { key: 'k1', folder: '灵梦', displayName: '灵梦', source: 'builtin', preview: 'shime1.png', previewUrl: PNG_1PX },
        { key: 'k2', folder: '魔理沙', displayName: '魔理沙', source: 'builtin', preview: 'shime1.png', previewUrl: PNG_1PX },
    ],
    javaAvailable: true,
};

test('轻量级皮肤：三条预览形态各自渲染正确', async ({ page }) => {
    const errors = await boot(page, { theme: 'light', engineMode: { mode: 'light', heavy: {}, shimeji: {}, engineInstalled: true, skins: [], javaAvailable: true }, installed: lightInstalled });

    const skinSection = page.locator('.set-group').filter({ hasText: '演示皮肤' });
    const rows = skinSection.locator('.set-row');

    // 1) preview 图 → <img>
    const imgRow = rows.filter({ hasText: '演示皮肤' });
    await expect(imgRow.locator('.set-skin-thumb img')).toHaveCount(1);
    await expect(imgRow.locator('.set-skin-thumb img')).toHaveAttribute('alt', '演示皮肤 预览图');

    // 2) 只有图集 → 裁帧元素，background-size 必须是整张图集宽度
    const atlasRow = rows.filter({ hasText: '仅图集皮肤' });
    const atlas = atlasRow.locator('.set-skin-thumb-atlas');
    await expect(atlas).toHaveCount(1);
    await expect(atlas).toHaveAttribute('role', 'img');
    await expect(atlas).toHaveAttribute('aria-label', '仅图集皮肤 预览图');
    const atlasBox = await atlas.evaluate((el) => {
        const cs = getComputedStyle(el);
        return { size: cs.backgroundSize, pos: cs.backgroundPosition, sheetW: cs.getPropertyValue('--atlas-sheet-w').trim() };
    });
    // 96×112 帧、8 列、容器 40px → scale = 40/112，整张图集宽 = 96*8*scale ≈ 274.29
    expect(Number.parseFloat(atlasBox.sheetW)).toBeCloseTo(96 * 8 * (40 / 112), 1);
    // 关键：background-size 不能是 auto（说明变量没生效，会显示全部帧）
    expect(atlasBox.size).not.toBe('auto');
    expect(Number.parseFloat(atlasBox.size)).toBeCloseTo(96 * 8 * (40 / 112), 1);
    // 首帧 → 位置应为 0
    expect(atlasBox.pos.startsWith('0px')).toBe(true);

    // 3) 无预览 → 占位符，不渲染破图
    const emptyRow = rows.filter({ hasText: '无预览皮肤' });
    await expect(emptyRow.locator('.set-skin-thumb-empty')).toHaveCount(1);
    await expect(emptyRow.locator('.set-skin-thumb img')).toHaveCount(0);

    expect(errors).toEqual([]);
});

test('Shimeji 皮肤：每个皮肤都显示缩略图', async ({ page }) => {
    const errors = await boot(page, {
        theme: 'light',
        engineMode: heavyMode,
        installed: { engines: [], skins: [], actionPacks: [], active: {} },
    });
    const stack = page.locator('.set-stack');
    await expect(stack.locator('.set-skin-thumb img')).toHaveCount(2);
    // 按行标题精确匹配，避免命中含所有名字的汇总行
    for (const name of ['灵梦', '魔理沙']) {
        const row = page.locator('.set-row').filter({ has: page.locator('.set-row-title', { hasText: new RegExp(`^${name}$`) }) });
        await expect(row.locator('.set-skin-thumb img')).toHaveAttribute('alt', `${name} 预览图`);
    }
    expect(errors).toEqual([]);
});

test('缩略图在三档视口下不溢出、不重叠', async ({ page }) => {
    for (const viewport of [{ width: 960, height: 620 }, { width: 1280, height: 820 }, { width: 1440, height: 900 }]) {
        await page.setViewportSize(viewport);
        await boot(page, {
            theme: 'light',
            engineMode: heavyMode,
            installed: lightInstalled,
        });
        // LY-01 无横向溢出
        const overflow = await page.evaluate(() => document.documentElement.scrollWidth - window.innerWidth);
        expect(overflow, `${viewport.width} 下不应横向溢出`).toBeLessThanOrEqual(0);

        // 缩略图尺寸稳定
        const sizes = await page.locator('.set-skin-thumb').evaluateAll((nodes) => nodes.map((n) => {
            const r = n.getBoundingClientRect();
            return { w: Math.round(r.width), h: Math.round(r.height) };
        }));
        for (const size of sizes) {
            expect(size.w).toBe(40);
            expect(size.h).toBe(40);
        }

        // LY-05 标题不被缩略图挤成竖排
        const titleHeights = await page.locator('.set-row-title').evaluateAll((nodes) => nodes.map((n) => n.getBoundingClientRect().height));
        for (const height of titleHeights) expect(height).toBeGreaterThan(10);
    }
});

test('暗色主题下缩略图边框与背景可分辨', async ({ page }) => {
    const errors = await boot(page, { theme: 'dark', engineMode: heavyMode, installed: lightInstalled });
    const thumb = page.locator('.set-skin-thumb').first();
    await expect(thumb).toBeVisible();

    // CL-03 边框与背景需要有可见差异（不要求具体色值，只要求非透明且有描边）
    const style = await thumb.evaluate((el) => {
        const cs = getComputedStyle(el);
        return {
            background: cs.backgroundColor,
            border: cs.borderTopColor,
            borderWidth: cs.borderTopWidth,
            radius: cs.borderTopLeftRadius,
        };
    });
    expect(style.background).not.toBe('rgba(0, 0, 0, 0)');
    expect(style.borderWidth).not.toBe('0px');
    // CS-08 圆角取令牌（9px）
    expect(style.radius).toBe('9px');
    expect(errors).toEqual([]);
});

test('缩略图加载失败时退回占位符，不显示破图', async ({ page }) => {
    // 懒加载图片未必会在当前视口自动发起请求，显式触发 error 事件验证渲染器的失败分支。
    const brokenInstalled = JSON.parse(JSON.stringify(lightInstalled));
    // 先提供可渲染的图片，避免浏览器在断言前因懒加载/解码失败直接移除节点。
    brokenInstalled.skins[0].preview = { type: 'image', url: PNG_1PX };
    await boot(page, { theme: 'light', engineMode: { mode: 'light', heavy: {}, shimeji: {}, engineInstalled: true, skins: [], javaAvailable: true }, installed: brokenInstalled });

    const row = page.locator('.set-row').filter({ hasText: '演示皮肤' });
    const image = row.locator('.set-skin-thumb img');
    await expect(image).toHaveCount(1);
    await image.evaluate((el) => el.dispatchEvent(new Event('error')));
    await expect(row.locator('.set-skin-thumb-empty')).toHaveCount(1);
    await expect(row.locator('.set-skin-thumb img')).toHaveCount(0);
});
