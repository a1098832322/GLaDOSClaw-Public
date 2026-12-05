const { test, expect } = require('@playwright/test');

/** 打开设置 → 桌宠页，mock 桌面端桥接返回的重量级状态。 */
async function openPetSettings(page, engineMode) {
    const errors = [];
    page.on('pageerror', (error) => errors.push(error.message));
    await page.addInitScript((mode) => {
        localStorage.setItem('deskApiBase', location.origin);
        const petState = {
            binding: { sessionId: 'pet-test' },
            preferences: { desiredEnabled: false, visible: false, mode: mode.mode, heavy: mode.heavy },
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
            getPetState: async () => structuredClone(petState),
            onPetChanged() {}, onPrefsChanged() {}, onBackendStateChange() {},
            onWindowFocus() {}, onDeepLink() {}, rendererReady() {},
            setPetPreferences: async (patch) => {
                if (patch.mode) petState.preferences.mode = patch.mode;
                if (patch.heavy) Object.assign(petState.preferences.heavy, patch.heavy);
                return { ok: true, engineMode: petState.engineMode };
            },
            importShimejiEngine: async () => ({ ok: true }),
            removeShimejiEngine: async () => ({ ok: true }),
            importShimejiSkin: async () => ({ ok: true, skins: ['新皮肤'] }),
            removeShimejiSkin: async () => ({ ok: true }),
            restartHeavyPet: async () => ({ ok: true }),
        };
    }, engineMode);
    await page.route('**/api/**', (route) => route.fulfill({ status: 200, contentType: 'application/json', body: '{}' }));
    await page.goto('/#/settings?tab=pet');
    await expect(page.locator('.set-stack')).toBeVisible();
    return errors;
}

test('重量级资源：引擎与皮肤分段展示，内置引擎显示为已就绪', async ({ page }) => {
    const errors = await openPetSettings(page, {
        mode: 'heavy',
        heavy: { role: '灵梦' },
        shimeji: { state: 'stopped' },
        engineInstalled: true,
        engine: { id: 'shimeji', version: '1.0.4', source: 'builtin' },
        skins: [
            { key: '灵梦@1.0.0', folder: '灵梦', displayName: '灵梦', source: 'builtin' },
            { key: '魔理沙@1.0.0', folder: '魔理沙', displayName: '魔理沙', source: 'builtin' },
        ],
        javaAvailable: true,
    });
    const stack = page.locator('.set-stack');
    await expect(stack).toContainText('重量级资源');
    // 引擎段：显示版本与内置来源，提供更新/卸载
    await expect(stack).toContainText('Shimeji 1.0.4');
    await expect(stack).toContainText('内置');
    await expect(stack.getByRole('button', { name: '更新', exact: true })).toBeVisible();
    await expect(page.getByRole('button', { name: '卸载引擎' })).toBeVisible();
    // 皮肤段：列出全部皮肤，当前使用的高亮
    await expect(stack).toContainText('重量级皮肤');
    await expect(stack).toContainText('灵梦');
    await expect(stack).toContainText('魔理沙');
    await expect(stack).toContainText('使用中');
    expect(errors).toEqual([]);
});

test('重量级资源：引擎未安装时提供导入入口', async ({ page }) => {
    const errors = await openPetSettings(page, {
        mode: 'heavy',
        heavy: {},
        shimeji: { state: 'stopped' },
        engineInstalled: false,
        engine: null,
        skins: [],
        javaAvailable: true,
    });
    const stack = page.locator('.set-stack');
    await expect(stack).toContainText('引擎未安装');
    await expect(stack.getByRole('button', { name: '导入', exact: true }).first()).toBeVisible();
    await expect(stack).toContainText('重量级皮肤');
    expect(errors).toEqual([]);
});

test('档位隔离：轻量级档不显示重量级资源分区', async ({ page }) => {
    const errors = await openPetSettings(page, {
        mode: 'light',
        heavy: {},
        shimeji: { state: 'stopped' },
        engineInstalled: true,
        engine: { id: 'shimeji', version: '1.0.4', source: 'builtin' },
        skins: [{ key: 'k1', folder: '灵梦', displayName: '灵梦', source: 'builtin' }],
        javaAvailable: true,
    });
    const stack = page.locator('.set-stack');
    // 轻量级档：应显示轻量级组件，不显示 Shimeji 的任何配置
    await expect(stack).toContainText('渲染引擎');
    await expect(stack).toContainText('皮肤包');
    await expect(stack).not.toContainText('重量级资源');
    await expect(stack).not.toContainText('重量级皮肤');
    await expect(stack).not.toContainText('行为模式');
    expect(errors).toEqual([]);
});

test('档位隔离：重量级档不显示轻量级组件分区', async ({ page }) => {
    const errors = await openPetSettings(page, {
        mode: 'heavy',
        heavy: { role: '灵梦' },
        shimeji: { state: 'stopped' },
        engineInstalled: true,
        engine: { id: 'shimeji', version: '1.0.4', source: 'builtin' },
        skins: [{ key: 'k1', folder: '灵梦', displayName: '灵梦', source: 'builtin' }],
        javaAvailable: true,
    });
    const stack = page.locator('.set-stack');
    await expect(stack).toContainText('重量级资源');
    await expect(stack).toContainText('行为模式');
    // 轻量级的引擎/皮肤/动作包分区不应出现
    await expect(stack).not.toContainText('渲染引擎');
    await expect(stack).not.toContainText('动作包');
    expect(errors).toEqual([]);
});

test('重量级资源：缺少 Java 时给出提示', async ({ page }) => {
    const errors = await openPetSettings(page, {
        mode: 'heavy',
        heavy: { role: '灵梦' },
        shimeji: { state: 'stopped' },
        engineInstalled: true,
        engine: { id: 'shimeji', version: '1.0.4', source: 'builtin' },
        skins: [{ key: '灵梦@1.0.0', folder: '灵梦', displayName: '灵梦', source: 'builtin' }],
        javaAvailable: false,
    });
    await expect(page.locator('.set-stack')).toContainText('缺少 Java 运行时');
    expect(errors).toEqual([]);
});

test('重量级资源：切到重量级时若缺皮肤则提示且不切换', async ({ page }) => {
    const errors = await openPetSettings(page, {
        mode: 'light',
        heavy: {},
        shimeji: { state: 'stopped' },
        engineInstalled: true,
        engine: { id: 'shimeji', version: '1.0.4', source: 'builtin' },
        skins: [],
        javaAvailable: true,
    });
    // 点「重量级」分段：缺皮肤时应提示，且偏好不应被改成 heavy
    await page.locator('.tabs .tab[data-value="heavy"]').click();
    await expect(page.locator('.toast-host .toast').filter({ hasText: /引擎与至少一个皮肤/ })).toBeVisible();
    // 断言仍在轻量级（通过分段选中态判断，避免依赖内部状态）
    await expect(page.locator('.tabs .tab[data-value="light"]')).toHaveAttribute('aria-selected', 'true');
    expect(errors).toEqual([]);
});
/**
 * 档位隔离：轻量级专属项在重量级下必须隐藏。
 *
 * 判定依据是代码归属：缩放在 renderer/pet-shell/pet.js 的 pixelEngine，
 * 减少动态效果只传给轻量级渲染层——这两项在重量级下改了也没效果。
 * 回复气泡例外：重量级下已实现（bubblePosition 用桥上报的角色坐标定位），
 * 所以重档也显示。
 * 「置顶」例外：重量级下仍作用于 GLaDOS 自己的对话窗与审批窗，保留但换文案。
 */
test('重量级下隐藏轻量级专属项：缩放/减少动态效果', async ({ page }) => {
    const errors = await openPetSettings(page, {
        mode: 'heavy',
        heavy: { role: '灵梦' },
        shimeji: { state: 'running' },
        engineInstalled: true,
        engine: { id: 'shimeji', version: '1.1.0', source: 'builtin' },
        skins: [{ key: '灵梦@1.0.0', folder: '灵梦', displayName: '灵梦', source: 'builtin' }],
        javaAvailable: true,
    });
    const stack = page.locator('.set-stack');
    // 交互区仍在
    await expect(stack).toContainText('交互');
    // 这两项必须消失
    await expect(stack).not.toContainText('桌宠缩放');
    await expect(stack).not.toContainText('减少动态效果');
    await expect(page.locator('.set-scale-control')).toHaveCount(0);
    // 回复气泡重量级有效（桥上报角色坐标定位），应显示
    await expect(stack).toContainText('回复气泡');
    // 上一轮已隔离的「动作」区同样不应出现
    await expect(stack).not.toContainText('事件动作映射');
    expect(errors).toEqual([]);
});

test('重量级下保留置顶，且文案说明实际作用于对话窗', async ({ page }) => {
    const errors = await openPetSettings(page, {
        mode: 'heavy',
        heavy: { role: '灵梦' },
        shimeji: { state: 'running' },
        engineInstalled: true,
        engine: { id: 'shimeji', version: '1.1.0', source: 'builtin' },
        skins: [{ key: '灵梦@1.0.0', folder: '灵梦', displayName: '灵梦', source: 'builtin' }],
        javaAvailable: true,
    });
    const stack = page.locator('.set-stack');
    await expect(stack).toContainText('置顶');
    // Shimeji 角色窗口在 Mascot.java 里硬编码置顶，此项控制的是对话窗，
    // 文案必须说清楚，否则用户会以为能关掉角色置顶。
    await expect(stack).toContainText('角色窗口由 Shimeji 自身固定置顶');
    await expect(stack).not.toContainText('角色窗口默认置顶，但不主动抢焦点');
    expect(errors).toEqual([]);
});

test('轻量级下四项交互设置齐全', async ({ page }) => {
    const errors = await openPetSettings(page, {
        mode: 'light',
        heavy: {},
        shimeji: { state: 'stopped' },
        engineInstalled: false,
        engine: null,
        skins: [],
        javaAvailable: true,
    });
    const stack = page.locator('.set-stack');
    await expect(stack).toContainText('桌宠缩放');
    await expect(stack).toContainText('置顶');
    await expect(stack).toContainText('回复气泡');
    await expect(stack).toContainText('减少动态效果');
    expect(errors).toEqual([]);
});
