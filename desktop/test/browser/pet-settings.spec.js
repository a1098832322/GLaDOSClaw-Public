const { test, expect } = require('@playwright/test');
const path = require('path');
const { pathToFileURL } = require('url');

test('桌宠设置按类型显示组件并可独立切换和启停动作包', async ({ page }) => {
    await page.addInitScript(() => {
        const skinManifest = { engineRange: '>=1.0.0 <2.0.0', actions: { idle: { loop: true, frames: [0] } } };
        const state = window.petFixture = {
            preferences: { desiredEnabled: true, visible: true, scale: 1 }, snapshot: { label: '空闲' },
            installed: {
                engines: [{ id: 'engine', version: '1.0.0', displayName: '引擎一', source: 'builtin' }],
                skins: [{ id: 'skin', version: '1.0.0', displayName: '皮肤一', source: 'builtin', manifest: skinManifest }, { id: 'skin', version: '2.0.0', displayName: '皮肤二', source: 'local-unverified', manifest: skinManifest }],
                actionPacks: [{ id: 'pack', version: '1.0.0', displayName: '扩展动作', source: 'local-unverified', enabled: false, engineRange: '>=1.1.0 <2.0.0' }],
                active: { engine: 'engine', engineVersion: '1.0.0', skin: 'skin', skinVersion: '1.0.0' },
            }, runtimeSkin: { actions: [] }, overrides: {},
        };
        const prefs = { theme: 'light', onboardingDone: true, notifications: {} };
        window.glaDOS = {
            platform: 'darwin', getPrefs: async () => ({ prefs }), getAuthStatus: async () => ({ authEnabled: false, authenticated: true }),
            getBackendStatus: async () => ({ state: 'running' }), getPetState: async () => structuredClone(state),
            onPetChanged: () => () => {}, onPrefsChanged() {}, onBackendStateChange() {}, onWindowFocus() {}, onDeepLink() {}, rendererReady() {},
            pickPetImport: async (kind) => { window.lastPetImport = kind; return { ok: true, canceled: true }; },
            activatePetPackage: async ({ id, version }) => { state.installed.active.skin = id; state.installed.active.skinVersion = version; return { ok: true }; },
            setPetActionPackEnabled: async ({ enabled }) => { state.installed.actionPacks[0].enabled = enabled; state.runtimeSkin.actions = enabled ? [{ key: 'pack:pack@1.0.0:cheer', name: 'cheer', packName: '扩展动作', frames: 4 }] : []; return { ok: true }; },
            setPetPreferences: async ({ scale, desiredEnabled, visible }) => { if (scale !== undefined) state.preferences.scale = scale; if (desiredEnabled !== undefined) state.preferences.desiredEnabled = desiredEnabled; if (visible !== undefined) state.preferences.visible = visible; return { ok: true }; },
            setPetOverrides: async ({ patch }) => { state.overrides.semanticMappings = { ...state.overrides.semanticMappings, ...patch.semanticMappings }; return { ok: true }; },
        };
    });
    await page.route('**/api/**', (route) => route.fulfill({ status: 200, contentType: 'application/json', body: '{}' }));
    await page.goto('/#/settings?tab=pet');
    const one = page.locator('.set-row').filter({ hasText: '皮肤一' });
    const two = page.locator('.set-row').filter({ hasText: '皮肤二' });
    await expect(one).toContainText('当前使用');
    await expect(one).toContainText('适配引擎版本：>=1.0.0 <2.0.0');
    const petToggle = page.getByRole('checkbox', { name: '显示桌宠' });
    await expect(petToggle).toBeChecked();
    await petToggle.uncheck();
    await expect.poll(() => page.evaluate(() => ({ enabled: window.petFixture.preferences.desiredEnabled, visible: window.petFixture.preferences.visible }))).toEqual({ enabled: false, visible: false });
    await petToggle.check();
    await expect.poll(() => page.evaluate(() => ({ enabled: window.petFixture.preferences.desiredEnabled, visible: window.petFixture.preferences.visible }))).toEqual({ enabled: true, visible: true });
    await expect(page.getByLabel('当前桌宠缩放')).toHaveText('1.0x');
    const scale = page.getByRole('slider', { name: '桌宠缩放', exact: true });
    await scale.fill('1.7');
    await expect(page.getByLabel('当前桌宠缩放')).toHaveText('1.7x');
    await scale.dispatchEvent('change');
    await expect.poll(() => page.evaluate(() => window.petFixture.preferences.scale)).toBe(1.7);
    await expect(page.locator('.set-row').filter({ has: page.getByRole('checkbox', { name: '启用动作包 扩展动作' }) })).toContainText('适配引擎版本：>=1.1.0 <2.0.0');
    await expect(two).not.toContainText('当前使用');
    await two.getByRole('button', { name: '使用' }).click();
    await expect(two).toContainText('当前使用');
    await page.getByRole('checkbox', { name: '启用动作包 扩展动作' }).check();
    await expect(page.locator('.set-row').filter({ has: page.getByRole('button', { name: '预览', exact: true }) }).filter({ hasText: 'cheer' })).toContainText('扩展动作');
    await page.getByLabel('使用工具动作').selectOption('pack:pack@1.0.0:cheer');
    await expect.poll(() => page.evaluate(() => window.petFixture.overrides.semanticMappings.tool)).toBe('pack:pack@1.0.0:cheer');
    await page.locator('.set-row').filter({ has: page.locator('.set-row-title', { hasText: '导入皮肤' }) }).getByRole('button', { name: '导入', exact: true }).click();
    await expect.poll(() => page.evaluate(() => window.lastPetImport)).toBe('skin');
});

test('桌宠渲染器在动作包变化时重新挂载并使用动作包资源', async ({ page }) => {
    await page.setContent('<main id="petRoot"><div id="statusBadge"></div><div id="missingEngine"></div><div id="spriteViewport"><canvas id="spriteCanvas"></canvas></div><section id="chatPanel"><div id="history"></div><form id="composer"><textarea id="message"></textarea><button id="stop"></button></form><span id="error"></span></section><button id="closeChat"></button><button id="openMain"></button></main>');
    await page.evaluate(() => {
        const manifest = { actions: { idle: { atlas: 'body' } }, atlases: { body: { file: 'body.png' } } };
        window.testPetState = { installed: { active: { engine: 'engine', skin: 'skin', skinVersion: '1.0.0' }, skins: [{ id: 'skin', version: '1.0.0', manifest }] }, runtimeSkin: { manifest, assets: {}, actions: [] }, snapshot: {}, preferences: {} };
        window.mounts = [];
        window.petEngine = { mount: (_, assets, initial) => window.mounts.push({ initial, url: assets.request(initial.skin.atlases.extra?.file || 'body.png') }), unmount: () => { window.unmounted = true; }, setPresentation: (value) => { window.lastPresentation = value; } };
        window.pet = { role: 'pet', onState: (callback) => { window.petStateCallback = callback; }, onReply() {}, state: async () => window.testPetState };
    });
    await page.addScriptTag({ path: path.resolve(__dirname, '../../renderer/pet-shell/pet.js') });
    await expect.poll(() => page.evaluate(() => window.mounts.length)).toBe(1);
    await page.evaluate(() => {
        const state = structuredClone(window.testPetState);
        state.runtimeSkin.manifest.atlases.extra = { file: '__pack/0' };
        state.runtimeSkin.assets['__pack/0'] = { kind: 'action-pack', id: 'pack', version: '1.0.0', file: 'atlases/extra.png' };
        window.petStateCallback(state);
    });
    expect(await page.evaluate(() => ({ count: window.mounts.length, unmounted: window.unmounted, url: window.mounts[1].url }))).toEqual({
        count: 2, unmounted: true, url: 'glados-pet://asset/action-pack/pack/1.0.0/atlases/extra.png',
    });
    await page.evaluate(() => {
        const state = structuredClone(window.testPetState);
        state.snapshot = { presentation: 'running', actionSemantic: 'tool' };
        window.petStateCallback(state);
    });
    expect(await page.evaluate(() => window.lastPresentation.snapshot.presentation)).toBe('running');
    await expect(page.locator('#statusBadge')).toHaveText('执行工具中');
    await page.evaluate(() => {
        const state = structuredClone(window.testPetState);
        state.runtimeSkin.manifest.mappings = { tool: 'idle' };
        state.snapshot = { presentation: 'running', actionSemantic: 'tool' };
        window.petStateCallback(state);
    });
    expect(await page.evaluate(() => window.lastPresentation.snapshot.presentation)).toBe('tool');
    const expected = { thinking: '思考中', tool: '执行工具中', collaborating: '协作中', responding: '回复中', media: '生成媒体中', retrying: '重试中', interrupted: '响应已中断', approval: '等待你的审批', question: '等待你的回答', dragged: '拖动中' };
    for (const [semantic, label] of Object.entries(expected)) {
        await page.evaluate((value) => window.petStateCallback({ ...window.testPetState, snapshot: { presentation: 'running', actionSemantic: value } }), semantic);
        await expect(page.locator('#statusBadge')).toHaveText(label);
    }
});

test('桌宠状态在角色脚下并保持审批入口', async ({ page }) => {
    await page.setViewportSize({ width: 160, height: 202 });
    await page.addInitScript(() => {
        window.pet = { role: 'pet', state: async () => ({ installed: { active: {} }, snapshot: { actionSemantic: 'approval', attentionKind: 'approval', label: '等待你的审批' }, preferences: {} }), onState() {}, onReply() {}, openApproval: async () => { window.openedApproval = true; } };
    });
    await page.goto(pathToFileURL(path.resolve(__dirname, '../../renderer/pet-shell/index.html')).href);
    const badge = page.locator('#statusBadge'), sprite = page.locator('#spriteViewport');
    await expect(badge).toHaveText('等待你的审批');
    const bounds = await page.evaluate(() => ({ badge: document.querySelector('#statusBadge').getBoundingClientRect().toJSON(), sprite: document.querySelector('#spriteViewport').getBoundingClientRect().toJSON() }));
    expect(bounds.badge.top).toBeGreaterThanOrEqual(bounds.sprite.bottom);
    expect(bounds.badge.bottom).toBeLessThanOrEqual(202);
    await badge.click();
    expect(await page.evaluate(() => window.openedApproval)).toBe(true);
});

test('完成提示显示十秒，轮询和拖动不会延长，下一次完成重新显示', async ({ page }) => {
    await page.clock.install();
    await page.setViewportSize({ width: 160, height: 202 });
    await page.addInitScript(() => {
        window.pet = { role: 'pet', state: async () => ({ installed: { active: {} }, snapshot: { presentation: 'running', actionSemantic: 'thinking' }, preferences: {} }), onState: (callback) => { window.setPetState = callback; }, onReply() {} };
    });
    await page.goto(pathToFileURL(path.resolve(__dirname, '../../renderer/pet-shell/index.html')).href);
    const badge = page.locator('#statusBadge');
    await expect(badge).toHaveText('思考中');
    await page.evaluate(() => { window.completedAt = Date.now(); window.updatePet = (snapshot) => window.setPetState({ installed: { active: {} }, snapshot, preferences: {} }); window.updatePet({ presentation: 'review', actionSemantic: 'review', reviewStartedAt: window.completedAt, label: '已完成，待查看' }); });
    await expect(badge).toBeVisible();
    await page.clock.fastForward(5000);
    await page.evaluate(() => window.updatePet({ presentation: 'review', actionSemantic: 'review', reviewStartedAt: window.completedAt, label: '已完成，待查看' }));
    await page.clock.fastForward(5001);
    await expect(badge).toBeHidden();
    await page.evaluate(() => window.updatePet({ presentation: 'review', actionSemantic: 'review', reviewStartedAt: window.completedAt, label: '已完成，待查看' }));
    await expect(badge).toBeHidden();
    await page.evaluate(() => window.updatePet({ presentation: 'review', actionSemantic: 'dragged', reviewStartedAt: window.completedAt }));
    await expect(badge).toHaveText('拖动中');
    await expect(badge).toBeVisible();
    await page.evaluate(() => window.updatePet({ presentation: 'review', actionSemantic: 'review', reviewStartedAt: window.completedAt, label: '已完成，待查看' }));
    await expect(badge).toBeHidden();
    await page.evaluate(() => window.updatePet({ presentation: 'review', actionSemantic: 'review', reviewStartedAt: Date.now(), label: '已完成，待查看' }));
    await expect(badge).toBeVisible();
    await page.evaluate(() => window.updatePet({ presentation: 'waiting', actionSemantic: 'approval', attentionKind: 'approval' }));
    await page.clock.fastForward(11000);
    await expect(badge).toHaveText('等待你的审批');
    await expect(badge).toBeVisible();
});

test('回复气泡渲染安全 Markdown，长内容可滚动并保持窗口边界', async ({ page }) => {
    await page.setViewportSize({ width: 280, height: 220 });
    await page.addInitScript(() => { window.petBubble = { onText: (callback) => { window.setBubbleText = callback; }, hover: async () => {}, close: async () => {}, openLink: async (url) => { window.openedLink = url; } }; });
    await page.goto(pathToFileURL(path.resolve(__dirname, '../../renderer/pet-shell/bubble.html')).href);
    await page.evaluate(() => window.setBubbleText('**你好** [参考](https://example.com)\n\n<script>window.bad = true</script>\n\n' + '桌宠回复\n\n'.repeat(70) + '内容结尾'));
    await expect(page.locator('#content strong')).toHaveText('你好');
    await expect(page.getByRole('link', { name: '参考' })).toHaveAttribute('href', 'https://example.com');
    expect(await page.evaluate(() => window.bad)).toBeUndefined();
    const result = await page.locator('#content').evaluate((el) => ({ text: el.textContent, scrollable: el.scrollHeight > el.clientHeight, bottom: el.getBoundingClientRect().bottom }));
    expect(result.text).toContain('内容结尾');
    expect(result.scrollable).toBe(true);
    expect(result.bottom).toBeLessThanOrEqual(220);
    await page.getByRole('link', { name: '参考' }).click();
    expect(await page.evaluate(() => window.openedLink)).toBe('https://example.com');
    await page.locator('#content').hover();
    await page.mouse.wheel(0, 500);
    await expect.poll(() => page.locator('#content').evaluate((el) => el.scrollTop)).toBeGreaterThan(0);
    await page.locator('#content').evaluate((el) => { el.scrollTop = 20; });
    await page.evaluate(() => window.setBubbleText('**你好**\n\n' + '桌宠回复\n\n'.repeat(75)));
    expect(await page.locator('#content').evaluate((el) => el.scrollTop)).toBe(20);
    await page.setViewportSize({ width: 280, height: 104 });
    expect(await page.locator('#content').evaluate((el) => el.getBoundingClientRect().bottom)).toBeLessThanOrEqual(104);
});
