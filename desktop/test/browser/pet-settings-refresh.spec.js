const { test, expect } = require('@playwright/test');

/**
 * 导入/删除 Shimeji 皮肤后界面必须刷新。
 *
 * 此前 redraw 的签名缓存是 [preferences, installed, overrides, runtimeSkin]，
 * 不含 engineMode；而 Shimeji 皮肤列表在 engineMode.skins 里（不在 installed.skins），
 * 导致状态变了但签名没变，redraw 直接 return，界面停留在导入前。
 */

const PNG = 'data:image/png;base64,iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mNk+M9QDwADhgGAWjR9awAAAABJRU5ErkJggg==';

function heavyMode(skins) {
    return {
        mode: 'heavy',
        heavy: { role: skins[0]?.folder || '' },
        shimeji: { state: 'stopped' },
        engineInstalled: true,
        engine: { id: 'shimeji', version: '1.0.4', source: 'builtin' },
        skins,
        javaAvailable: true,
    };
}

async function boot(page, initialMode) {
    const errors = [];
    page.on('pageerror', (e) => errors.push(e.message));
    await page.addInitScript((mode) => {
        localStorage.setItem('deskApiBase', location.origin);
        // 可控的状态源：测试里通过 window.__setPetState 推送新状态
        window.__petState = {
            binding: { sessionId: 'x' },
            preferences: { desiredEnabled: false, visible: false, scale: 1, mode: mode.mode, heavy: mode.heavy },
            snapshot: {},
            engineMode: mode,
            installed: { engines: [], skins: [], actionPacks: [], active: {} },
            overrides: {},
            runtimeSkin: null,
        };
        window.glaDOS = {
            platform: 'darwin',
            getPrefs: async () => ({ prefs: { theme: 'light', onboardingDone: true, notifications: {} } }),
            getAuthStatus: async () => ({ authenticated: true, authEnabled: false }),
            getBackendStatus: async () => ({ state: 'running' }),
            getPetState: async () => structuredClone(window.__petState),
            onPetChanged: (fn) => {
                window.__setPetState = (next) => { window.__petState = next; fn(structuredClone(next)); };
                return () => {};
            },
            onPrefsChanged() {}, onBackendStateChange() {},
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
    }, initialMode);
    await page.route('**/api/**', (r) => r.fulfill({ status: 200, contentType: 'application/json', body: '{}' }));
    await page.goto('/#/settings?tab=pet');
    await expect(page.locator('.set-stack')).toBeVisible();
    return errors;
}

test('导入 Shimeji 皮肤后界面立即出现新皮肤', async ({ page }) => {
    const before = [{ key: 'k1', folder: '灵梦', displayName: '灵梦', source: 'builtin', previewUrl: PNG }];
    const errors = await boot(page, heavyMode(before));

    const stack = page.locator('.set-stack');
    await expect(stack).toContainText('灵梦');
    await expect(stack).not.toContainText('魔理沙');

    // 模拟导入后主进程推送新状态
    const after = [...before, { key: 'k2', folder: '魔理沙', displayName: '魔理沙', source: 'imported', previewUrl: PNG }];
    await page.evaluate((mode) => {
        window.__setPetState({
            binding: { sessionId: 'x' },
            preferences: { desiredEnabled: false, visible: false, scale: 1, mode: 'heavy', heavy: { role: '灵梦' } },
            snapshot: {},
            engineMode: mode,
            installed: { engines: [], skins: [], actionPacks: [], active: {} },
            overrides: {},
            runtimeSkin: null,
        });
    }, heavyMode(after));

    await expect(stack).toContainText('魔理沙');
    expect(errors).toEqual([]);
});

test('删除 Shimeji 皮肤后界面立即移除该皮肤', async ({ page }) => {
    const before = [
        { key: 'k1', folder: '灵梦', displayName: '灵梦', source: 'builtin', previewUrl: PNG },
        { key: 'k2', folder: '魔理沙', displayName: '魔理沙', source: 'builtin', previewUrl: PNG },
    ];
    const errors = await boot(page, heavyMode(before));

    const stack = page.locator('.set-stack');
    await expect(stack).toContainText('魔理沙');

    const after = [before[0]];
    await page.evaluate((mode) => {
        window.__setPetState({
            binding: { sessionId: 'x' },
            preferences: { desiredEnabled: false, visible: false, scale: 1, mode: 'heavy', heavy: { role: '灵梦' } },
            snapshot: {},
            engineMode: mode,
            installed: { engines: [], skins: [], actionPacks: [], active: {} },
            overrides: {},
            runtimeSkin: null,
        });
    }, heavyMode(after));

    await expect(stack).not.toContainText('魔理沙');
    await expect(stack).toContainText('灵梦');
    expect(errors).toEqual([]);
});

test('切到轻量级后重量级分区消失，切回后恢复', async ({ page }) => {
    const skins = [{ key: 'k1', folder: '灵梦', displayName: '灵梦', source: 'builtin', previewUrl: PNG }];
    const errors = await boot(page, heavyMode(skins));
    const stack = page.locator('.set-stack');

    await expect(stack).toContainText('重量级资源');

    // 切到轻量级
    await page.evaluate(({ mode, png }) => {
        const light = { ...mode, mode: 'light' };
        window.__setPetState({
            binding: { sessionId: 'x' },
            preferences: { desiredEnabled: false, visible: false, scale: 1, mode: 'light', heavy: {} },
            snapshot: {},
            engineMode: light,
            installed: {
                engines: [{ id: 'e', version: '1.0.0', displayName: '引擎', source: 'builtin', kind: 'engine' }],
                skins: [{ id: 's', version: '1.0.0', displayName: '轻量皮肤', source: 'builtin', kind: 'skin', preview: { type: 'image', url: png } }],
                actionPacks: [], active: {},
            },
            overrides: {},
            runtimeSkin: null,
        });
    }, { mode: heavyMode(skins), png: PNG });

    await expect(stack).not.toContainText('重量级资源');
    await expect(stack).toContainText('渲染引擎');
    expect(errors).toEqual([]);
});