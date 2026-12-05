const { test, expect } = require('@playwright/test');

const pack = (id, name, extra = {}) => ({
    id, name, description: `${name}描述`, icon: 'puzzle', version: '1.2.0', status: 'published', source: 'builtin',
    globalDefault: false, thinkingLevel: 'high', availability: { available: true, missing: [] }, skills: ['research'],
    contentHash: `hash-${id}`, ...extra,
});

async function start(page, { chat = false, extraPacks = [], draft = false } = {}) {
    const state = {
        errors: [], calls: [], recommendations: [], defaults: ['research'],
        packs: [pack('research', '深度研究'), pack('docs', '文档编写', { thinkingLevel: 'medium', source: 'workspace' }),
            pack('media', '媒体制作', { availability: { available: false, missing: ['尚未配置生图模型'] } }), pack('data', '数据分析'),
            pack('notes', '笔记整理', { status: 'draft', source: 'local' }), ...extraPacks],
        bindings: [], reasoning: { level: 'high', source: '深度研究', enabled: true }, dismissCount: 0, dismissDelay: null, enableDelay: null,
        workspacePath: '',
    };
    page.on('pageerror', error => state.errors.push(error.stack || error.message));
    await page.addInitScript(() => {
        localStorage.setItem('deskApiBase', location.origin);
        window.glaDOS = {
            platform: 'darwin', getPrefs: async () => ({ prefs: { theme: 'dark', onboardingDone: true, notifications: {} } }),
            setPrefs: async () => ({ ok: true }),
            pickDirectory: async () => ({ ok: true, path: '/Users/test/project' }),
            getAuthStatus: async () => ({ authEnabled: false, authenticated: true, username: 'test' }),
            getBackendStatus: async () => ({ state: 'running' }), onPrefsChanged() {}, onBackendStateChange() {},
            onWindowFocus() {}, onDeepLink() {}, rendererReady() {},
        };
    });
    await page.route('**/api/**', async route => {
        const req = route.request();
        const url = new URL(req.url());
        const path = decodeURIComponent(url.pathname);
        const method = req.method();
        const body = req.postData() ? req.postDataJSON() : null;
        state.calls.push({ path, method, body, query: Object.fromEntries(url.searchParams) });
        let data = {}, status = 200;
        if (path === '/api/capability-packs' && method === 'GET') {
            data = { packs: state.packs.map(p => ({ ...p, globalDefault: state.defaults.includes(p.id) })), defaults: state.defaults };
        } else if (path === '/api/capability-packs/defaults' && method === 'PUT') {
            state.defaults = body.defaults; data = { defaults: state.defaults };
        } else if (path === '/api/capability-packs/recommend' && method === 'POST') {
            state.recommendations.push(body);
            data = { recommendations: [{ id: 'research', name: '深度研究', description: '检索并核验资料', reason: '需要深入检索', score: 4 }] };
        } else if (path === '/api/capability-packs/reasoning') data = { suggestion: state.reasoning };
        else if (path === '/api/capability-packs/market') data = { source: 'custom', packs: [{ id: 'market-pack', name: '市场包', version: '1.0.0', description: '自定义市场', source: 'custom' }] };
        else if (path === '/api/capability-packs/workbench-preview') data = { prompt: '# 已启用的能力包\n## 深度研究\n检索并核验资料', estimatedTokens: 12, maxPromptTokens: 4500, degraded: false };
        else if (path === '/api/capability-packs/market/install') { state.marketConfirmed = body.confirmed; state.packs.push(pack('market-pack', '市场包', { status: 'draft' })); data = { id: 'market-pack', status: 'draft' }; }
        else if (path === '/api/capability-packs/import') { state.importConfirmed = body.confirmed; data = { id: 'imported', status: 'draft' }; }
        else if (path === '/api/capability-packs/research/publish') data = { ...pack('research', '深度研究'), status: 'published' };
        else if (path === '/api/capability-packs/research/dismiss') { if (state.dismissDelay) await state.dismissDelay; state.dismissCount++; data = { success: true }; }
        else {
            const match = path.match(/^\/api\/capability-packs\/([^/]+)(\/copy)?$/);
            if (match) {
                const found = state.packs.find(p => p.id === match[1]);
                if (!found) { status = 404; data = { error: 'not found' }; }
                else if (match[2] && method === 'POST') {
                    if (found.source !== 'builtin') { status = 409; data = { error: '仅内置包支持复制' }; }
                    else {
                        let id = `${found.id}-2`;
                        let suffix = 3;
                        while (state.packs.some(p => p.id === id)) id = `${found.id}-${suffix++}`;
                        const copied = pack(id, found.name, {
                            description: found.description, thinkingLevel: found.thinkingLevel,
                            status: 'draft', source: 'local', contentHash: `hash-${id}`,
                        });
                        state.packs.push(copied); status = 201; data = { id, path: `/tmp/packs/${id}`, status: 'draft' };
                    }
                } else if (!match[2] && method === 'GET') {
                    const manifest = {
                        id: found.id, name: found.name, description: found.description, version: found.version,
                        domains: found.domains || ['documents'],
                        triggers: { keywords: { zh: found.id === 'docs' ? ['文档', '写作'] : [], en: ['document'] }, patterns: [], negative: [], minScore: 2 },
                        requires: { tools: ['read_file'] }, mcpServers: [{ name: 'files', transport: 'stdio' }],
                        checklist: ['检查引用'], preferences: { thinking: { level: found.thinkingLevel || 'high' } },
                        generator: { version: '1' },
                    };
                    data = {
                        ...found, manifestJson: JSON.stringify(manifest, null, 2),
                        packMarkdown: found.packMarkdown || `# ${found.name}\n\n按清单工作。`,
                        requires: manifest.requires, preferences: manifest.preferences, generator: manifest.generator, checklist: manifest.checklist,
                    };
                } else if (!match[2] && method === 'PUT') {
                    const manifest = body.manifest;
                    Object.assign(found, {
                        name: manifest.name, description: manifest.description, version: manifest.version,
                        domains: manifest.domains, triggers: manifest.triggers, requires: manifest.requires,
                        mcpServers: manifest.mcpServers, checklist: manifest.checklist, preferences: manifest.preferences,
                        generator: manifest.generator, packMarkdown: body.packMarkdown,
                        status: 'draft', contentHash: `saved-${found.id}`,
                    });
                    data = { ...found };
                } else if (!match[2] && method === 'DELETE') {
                    if (body.confirmation !== true || found.source === 'builtin') { status = 400; data = { error: '删除能力包需要 confirmation=true' }; }
                    else {
                        state.packs = state.packs.filter(p => p.id !== found.id);
                        state.defaults = state.defaults.filter(id => id !== found.id);
                        state.bindings = state.bindings.filter(p => p.id !== found.id);
                        data = { success: true };
                    }
                }
            }
        }
        if (path === '/api/sessions/web:main/capability-packs' && method === 'PUT') {
            if (state.enableDelay) await state.enableDelay;
            state.bindings = body.packs; data = { capabilityPacks: state.bindings };
        } else if (path === '/api/sessions' && method === 'POST') {
            state.serverCreated = true;
            state.workspacePath = body.workspacePath || '';
            data = { key: body.sessionKey, workspacePath: state.workspacePath };
        } else if (path === '/api/sessions') data = (draft && !state.serverCreated) ? [] : [{ key: 'web:main', firstMessage: '能力包会话',
            metadata: { title: '能力包会话', workspacePath: state.workspacePath || undefined }, capabilityPacks: state.bindings }];
        else if (path === '/api/sessions/web:main') {
            if (draft && !state.serverCreated) { status = 404; data = { error: '会话不存在' }; }
            else data = [];
        }
        else if (path === '/api/models') data = [{ name: 'model-a', provider: 'demo', authorized: true, supportsThinking: true, thinkingProtocol: 'reasoning_effort', thinkingLevels: ['low', 'high'], thinkingDefaultLevel: 'low' }];
        else if (path === '/api/providers') data = [{ name: 'demo', authorized: true }];
        else if (path === '/api/agents') data = { agents: [{ id: 'expert', name: '安全专家', availableForIdentityChat: true }] };
        else if (path === '/api/config/model') data = { model: 'model-a', thinkingEnabled: false, thinkingLevel: 'low' };
        else if (path === '/api/config/agent') data = { security: {}, workspace: '/Users/test/default' };
        else if (path === '/api/workspace/summary') data = {
            workspacePath: '/Users/test/project', fileCount: 7, totalBytes: 42, recentFiles: [],
        };
        else if (path === '/api/security/approvals' || path === '/api/subagents') data = [];
        return route.fulfill({ status, contentType: 'application/json', body: JSON.stringify(data) });
    });
    await page.goto(chat ? '/#chat?session=web%3Amain' : '/#capabilities?tab=packs');
    if (chat) await expect(page.locator('.chat-tool[data-tool="role"]')).toBeVisible();
    else await expect(page.getByRole('tab', { name: '能力包', exact: true })).toHaveAttribute('aria-selected', 'true');
    if (!chat) {
        const base = await page.evaluate(() => document.documentElement.dataset.theme);
        await page.evaluate(() => { document.documentElement.dataset.theme = 'light'; });
        const contrast = await page.evaluate(() => {
            const luminance = (hex) => {
                const rgb = hex.match(/[\da-f]{2}/gi).map(value => parseInt(value, 16) / 255)
                    .map(value => value <= .04045 ? value / 12.92 : ((value + .055) / 1.055) ** 2.4);
                return .2126 * rgb[0] + .7152 * rgb[1] + .0722 * rgb[2];
            };
            const fg = luminance(getComputedStyle(document.documentElement).getPropertyValue('--text-secondary').trim());
            const bg = luminance(getComputedStyle(document.documentElement).getPropertyValue('--surface-subtle').trim());
            return (Math.max(fg, bg) + .05) / (Math.min(fg, bg) + .05);
        });
        expect(contrast).toBeGreaterThanOrEqual(4.5);
        await page.evaluate(theme => { document.documentElement.dataset.theme = theme; }, base);
    }
    page.capabilityState = state;
    return state;
}

test.afterEach(async ({ page }) => expect(page.capabilityState?.errors || []).toEqual([]));

test('能力包列表、详情、缺依赖、全局默认与本地草稿复制', async ({ page }) => {
    const state = await start(page);
    await expect(page.locator('.cap-card[data-kind="pack"]')).toHaveCount(0);
    await expect(page.locator('.cap-pack-workspace')).toContainText('深度');
    await page.locator('.cap-pack-catalog-item[data-pack-id="media"]').click();
    await expect(page.locator('.cap-pack-catalog-item[data-pack-id="media"]')).toContainText('尚未配置生图模型');
    await page.locator('.cap-pack-catalog-item[data-pack-id="docs"]').click();
    await page.locator('.cap-pack-workspace').getByRole('button', { name: '完整详情' }).click();
    await expect(page.getByRole('dialog')).toContainText('按清单工作');
    await expect(page.getByRole('dialog')).toContainText('检查引用');
    await page.getByRole('dialog').getByRole('button', { name: '关闭' }).click();
    await page.getByRole('button', { name: '管理全局默认' }).click();
    await page.getByLabel('默认启用 文档编写').check();
    await page.getByLabel('默认启用 媒体制作').check();
    await expect(page.getByLabel('默认启用 数据分析')).toBeDisabled();
    await expect(page.getByLabel('默认启用 数据分析')).not.toBeChecked();
    await page.getByRole('dialog').getByRole('button', { name: '保存' }).click();
    expect(state.calls.filter(c => c.path === '/api/capability-packs/defaults').at(-1).body.defaults).toEqual(['research', 'docs', 'media']);
    await page.locator('.cap-pack-catalog-item[data-pack-id="research"]').click();
    await page.locator('.cap-pack-workspace').getByRole('button', { name: '复制后编辑' }).click();
    await expect(page.locator('.cap-pack-workspace')).toContainText('草稿，未发布');
    expect(state.calls.find(c => c.path === '/api/capability-packs/research/copy').body).toEqual({ id: '' });
    await expect(page.locator('.cap-pack-workspace')).toHaveAttribute('data-selected-pack', 'research-2');
    await expect(page.getByRole('dialog')).toContainText('编辑能力包');
    await page.getByRole('dialog').getByRole('button', { name: '取消' }).click();
    await page.getByRole('tab', { name: '技能', exact: true }).click();
    await expect(page.getByRole('button', { name: '新建技能' })).toBeVisible();
});

test('UI 回归：缺依赖不可选、名称描述分行、选满标签与配置入口', async ({ page }) => {
    const state = await start(page, { chat: true });
    await page.locator('[data-tool="pack"]').click();
    const media = page.getByRole('menuitemcheckbox', { name: /媒体制作/ });
    await expect(media).toBeDisabled();
    await expect(media.locator('.chat-pack-item-state')).toHaveText('缺依赖');
    await page.getByRole('button', { name: '去配置', exact: true }).click();
    await expect(page).toHaveURL(/#\/settings\?tab=model/);
    expect(state.bindings).toEqual([]);
    await page.evaluate(() => Desk.nav('chat', { session: 'web:main' }));
    await page.locator('[data-tool="pack"]').click();
    const research = page.getByRole('menuitemcheckbox', { name: /深度研究/ });
    const label = await research.locator('.chat-pack-item-label').boundingBox();
    const sub = await research.locator('.menu-sub').boundingBox();
    expect(sub.y).toBeGreaterThan(label.y + label.height - 1);
    for (const name of ['深度研究', '文档编写', '数据分析']) {
        await page.getByRole('menuitemcheckbox', { name: new RegExp(name) }).click();
    }
    await expect(page.getByRole('menuitemcheckbox', { name: /笔记整理/ })).toBeDisabled();
    await expect(page.getByRole('menuitemcheckbox', { name: /笔记整理/ }).locator('.chat-pack-item-state')).toHaveText('已满');
});

test('UI 回归：工作台单清单、搜索保留框架、草稿原因与直接启用会话包', async ({ page }) => {
    const state = await start(page);
    await expect(page.locator('.cap-card[data-kind="pack"]')).toHaveCount(0);
    await expect(page.locator('.cap-pack-catalog-item').first()).toHaveCSS('font-size', '14px');
    for (const theme of ['light', 'dark']) {
        for (const width of [960, 1280, 1440]) {
            await page.setViewportSize({ width, height: width === 960 ? 620 : width === 1280 ? 820 : 900 });
            await page.evaluate(value => { document.documentElement.dataset.theme = value; }, theme);
            expect(await page.locator('.cap-pack-workbench').evaluate(el => el.scrollWidth <= el.clientWidth + 1)).toBe(true);
            expect(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth)).toBe(true);
            await page.screenshot({ path: test.info().outputPath(`workbench-${theme}-${width}.png`) });
        }
    }
    await expect(page.locator('.cap-pack-choice').nth(4)).toContainText('草稿未发布');
    await page.locator('.cap-pack-choice input').nth(0).check();
    await page.getByRole('button', { name: '在对话中启用', exact: true }).click();
    await expect(page.locator('.chat-tool[data-tool="role"]')).toBeVisible();
    expect(state.bindings.map(p => p.id)).toEqual(['research']);
    await page.evaluate(() => Desk.nav('capabilities', { tab: 'packs' }));
    await page.getByRole('searchbox', { name: '搜索', exact: true }).fill('不存在的包');
    await expect(page.locator('.cap-summary')).toContainText('匹配 0 / 共 5');
    await expect(page.locator('.cap-pack-workbench')).toBeVisible();
    await expect(page.locator('.cap-pack-catalog')).toBeVisible();
    await expect(page.locator('.cap-pack-workspace')).toContainText('没有匹配的结果');
});

test('UI 回归：详情开发者信息折叠且错误默认不显示内部路径', async ({ page }) => {
    await start(page);
    await page.locator('.cap-pack-workspace').getByRole('button', { name: '完整详情' }).click();
    const dialog = page.getByRole('dialog');
    await expect(dialog.locator('details', { hasText: '开发者信息' })).not.toHaveAttribute('open', '');
    await expect(dialog.locator('.cap-pack-requirements').first()).toContainText('工具：read_file');
    await expect(dialog).not.toContainText('"thinking"');
    await dialog.getByRole('button', { name: '关闭' }).click();
    await page.route('**/api/capability-packs', route => route.fulfill({ status: 500, contentType: 'application/json', body: JSON.stringify({ error: '索引损坏：/var/lib/glados/packs/index.json' }) }));
    await page.getByRole('button', { name: '刷新', exact: true }).click();
    await expect(page.locator('.cap-error')).toContainText('能力包列表读取失败');
    await expect(page.locator('.cap-error-details')).not.toHaveAttribute('open', '');
    await expect(page.locator('.cap-error-details code')).not.toBeVisible();
    await expect(page.getByRole('button', { name: '打开日志', exact: true })).toBeVisible();
});
test('新手引导可反复打开并说明完整使用步骤', async ({ page }) => {
    await start(page);
    await expect(page.locator('.cap-pack-guide-hint')).toContainText('草稿不会生效');
    await page.getByRole('button', { name: '新手引导' }).click();
    const dialog = page.getByRole('dialog');
    await expect(dialog).toContainText('能力包是一组可复用的工作流程、技能与偏好');
    await expect(dialog.locator('ol li')).toHaveCount(5);
    await expect(dialog).toContainText('内置包随应用发布');
    await expect(dialog).toContainText('在对话中启用');
    await dialog.getByRole('button', { name: '知道了' }).click();
    await page.getByRole('button', { name: '新手引导' }).click();
    await expect(page.getByRole('dialog')).toBeVisible();
    await page.getByRole('dialog').getByRole('button', { name: '知道了' }).click();
});

test('本地包编辑发送完整 manifest、markdown 与内容哈希并保留高级字段', async ({ page }) => {
    const state = await start(page);
    await page.locator('.cap-pack-catalog-item[data-pack-id="docs"]').click();
    await page.locator('.cap-pack-workspace').getByRole('button', { name: '编辑', exact: true }).click();
    const dialog = page.getByRole('dialog');
    await expect(dialog).toContainText('正在进行的回合不受影响');
    await expect(dialog.getByRole('textbox', { name: '能力包名称', exact: true })).toHaveValue('文档编写');
    await dialog.getByRole('textbox', { name: '能力包名称', exact: true }).fill('文档审校');
    await dialog.getByRole('textbox', { name: '能力包描述', exact: true }).fill('审校并检查引用');
    await dialog.getByRole('textbox', { name: '能力包版本', exact: true }).fill('1.3.0-beta.1');
    await dialog.getByLabel('触发关键词（中文）', { exact: true }).fill('审校，校对\n文档');
    await dialog.getByLabel('PACK.md 内容', { exact: true }).fill('# 文档审校\n\n逐项核验。');
    await dialog.locator('details').locator('summary').click();
    const advanced = dialog.getByLabel('完整 pack.json', { exact: true });
    const manifest = JSON.parse(await advanced.inputValue());
    manifest.id = 'cannot-change-id';
    manifest.mcpServers[0].transport = 'streamable-http';
    await advanced.fill(JSON.stringify(manifest, null, 2));
    await dialog.getByRole('button', { name: '保存为草稿' }).click();
    await expect(page.getByRole('dialog')).toHaveCount(0);
    const call = state.calls.find(c => c.path === '/api/capability-packs/docs' && c.method === 'PUT');
    expect(call.body.expectedContentHash).toBe('hash-docs');
    expect(call.body.packMarkdown).toContain('逐项核验');
    expect(call.body.manifest).toMatchObject({
        id: 'docs', name: '文档审校', description: '审校并检查引用', version: '1.3.0-beta.1',
        requires: { tools: ['read_file'] }, checklist: ['检查引用'],
        mcpServers: [{ name: 'files', transport: 'streamable-http' }],
    });
    expect(call.body.manifest.triggers.keywords).toEqual({ zh: ['审校', '校对', '文档'], en: ['document'] });
    expect(call.body.manifest.triggers.patterns).toEqual([]);
    await expect(page.locator('.cap-pack-workspace')).toContainText('草稿，未发布');
    await expect(page.locator('.cap-pack-workspace')).toContainText('文档审校');
});

test('已发布本地包有编辑入口且提示保存后降草稿重新审核', async ({ page }) => {
    const state = await start(page);
    await page.locator('.cap-pack-catalog-item[data-pack-id="docs"]').click();
    await expect(page.locator('.cap-pack-workspace')).toContainText('保存后重新审核');
    await page.locator('.cap-pack-workspace').getByRole('button', { name: '编辑', exact: true }).click();
    await expect(page.getByRole('dialog')).toContainText('保存后需重新审核发布');
    await page.getByRole('dialog').getByRole('button', { name: '保存为草稿' }).click();
    await expect.poll(() => state.packs.find(p => p.id === 'docs').status).toBe('draft');
    await expect(page.locator('.cap-pack-workspace')).toContainText('待校验、人工审核后发布');
    await expect(page.locator('.cap-pack-workspace').getByRole('button', { name: '审核发布' })).toBeVisible();
});

test('删除草稿需要永久删除确认并清理默认、编排选择和选中项', async ({ page }) => {
    const state = await start(page);
    await page.getByRole('button', { name: '管理全局默认' }).click();
    await page.getByLabel('默认启用 笔记整理').check();
    await page.getByRole('dialog').getByRole('button', { name: '保存', exact: true }).click();
    await page.locator('.cap-pack-catalog-item[data-pack-id="notes"]').click();
    // 夹具将草稿视为仅预览可选，以便验证删除时也清理编排选择；生产 UI 仅启用已发布包。
    await page.locator('.cap-pack-choice input').nth(4).evaluate(input => { input.disabled = false; });
    await page.locator('.cap-pack-choice input').nth(4).check();
    await page.locator('.cap-pack-workspace').getByRole('button', { name: '删除', exact: true }).click();
    const confirmation = page.getByRole('dialog');
    await expect(confirmation).toContainText('永久删除');
    await expect(confirmation).toContainText('整个本地目录');
    await expect(confirmation).toContainText('全局默认和所有会话选择');
    await expect(confirmation.getByRole('button', { name: '取消', exact: true })).toBeFocused();
    await confirmation.getByRole('button', { name: '永久删除', exact: true }).click();
    const call = state.calls.find(c => c.path === '/api/capability-packs/notes' && c.method === 'DELETE');
    expect(call.body).toEqual({ confirmation: true });
    await expect(page.locator('.cap-card[data-kind="pack"]')).toHaveCount(0);
    await expect(page.locator('.cap-pack-catalog-item[data-pack-id="notes"]')).toHaveCount(0);
    await expect(page.locator('.cap-pack-composer')).toContainText('0/3');
    expect(state.defaults).not.toContain('notes');
    await expect(page.locator('.cap-pack-workspace')).toHaveAttribute('data-selected-pack', 'data');
});

test('内置包不能直接编辑或删除，复制后选中新草稿并打开编辑', async ({ page }) => {
    await start(page);
    await page.locator('.cap-pack-catalog-item[data-pack-id="research"]').click();
    const workspace = page.locator('.cap-pack-workspace');
    await expect(workspace.getByRole('button', { name: '复制后编辑' })).toBeVisible();
    await expect(workspace.getByRole('button', { name: '编辑', exact: true })).toHaveCount(0);
    await expect(workspace.getByRole('button', { name: '删除', exact: true })).toHaveCount(0);
    await workspace.getByRole('button', { name: '复制后编辑' }).click();
    await expect(page.getByRole('dialog')).toContainText('编辑能力包：深度研究');
    await expect(workspace).toHaveAttribute('data-selected-pack', 'research-2');
    await expect(page.getByRole('dialog').getByRole('button', { name: '保存为草稿' })).toBeEnabled();
    await page.getByRole('dialog').getByRole('button', { name: '取消' }).click();
    await expect(workspace.getByRole('button', { name: '编辑', exact: true })).toBeVisible();
    await expect(workspace.getByRole('button', { name: '复制后编辑' })).toHaveCount(0);
});

test('能力包菜单独立多选保持打开、最多三包，角色菜单只含身份', async ({ page }) => {
    const longPackName = '用于验证长名称截断的能力包';
    const state = await start(page, { chat: true, extraPacks: [pack('long-name', longPackName, { thinkingLevel: 'medium' })] });
    const role = page.locator('[data-tool="role"]');
    const packButton = page.locator('[data-tool="pack"]');
    const think = page.locator('[data-tool="think"]');
    await expect(role).toHaveText('GLaDOS');
    await expect(packButton).toHaveText('能力包');
    await expect(think).toHaveText('思考 深度');
    await expect(think).not.toContainText('包建议');
    await role.click();
    await expect(page.locator('.chat-role-menu')).toBeVisible();
    await expect(page.getByRole('menuitemradio', { name: /GLaDOS（默认）/ })).toBeVisible();
    await expect(page.getByRole('menuitemradio', { name: /安全专家/ })).toBeVisible();
    await expect(page.getByRole('menuitemcheckbox')).toHaveCount(0);
    await expect(page.locator('.chat-role-menu')).not.toContainText('深度研究');
    await page.keyboard.press('Escape');
    await packButton.click();
    const summary = page.locator('.chat-pack-selected-summary');
    await expect(summary).toHaveAttribute('aria-live', 'polite');
    await expect(summary).toHaveText('尚未选择能力包');
    const researchItem = page.getByRole('menuitemcheckbox', { name: /深度研究/ });
    const checkbox = researchItem.locator('.chat-pack-checkbox');
    await expect(checkbox).toHaveAttribute('aria-hidden', 'true');
    await expect(researchItem.locator('.chat-pack-checkbox .icon')).toHaveCount(0);
    const checkboxBox = await checkbox.boundingBox();
    expect(checkboxBox.width).toBeGreaterThanOrEqual(24);
    expect(checkboxBox.height).toBeGreaterThanOrEqual(24);
    expect(['9px', '12px', '999px']).toContain(await checkbox.evaluate(el => getComputedStyle(el).borderRadius));
    expect(await researchItem.locator('.chat-pack-item-label').evaluate(el => getComputedStyle(el).minWidth)).toBe('0px');
    expect(await page.locator('.chat-pack-menu').evaluate(el => el.scrollWidth <= el.clientWidth + 1)).toBe(true);
    const longLabel = page.getByRole('menuitemcheckbox', { name: new RegExp(longPackName) }).locator('.chat-pack-item-label');
    await expect(longLabel).toHaveAttribute('title', longPackName);
    expect(await longLabel.evaluate(el => el.scrollWidth > el.clientWidth && getComputedStyle(el).textOverflow === 'ellipsis')).toBe(true);
    await researchItem.click();
    await expect(researchItem).toHaveAttribute('aria-checked', 'true');
    await expect(researchItem).toHaveClass(/is-selected/);
    await expect(researchItem.locator('.chat-pack-checkbox .icon')).toBeVisible();
    await expect(summary).toHaveText('已选：深度研究');
    await expect(page.locator('.chat-pack-menu')).toBeVisible();
    await expect(packButton).toHaveText('能力包 1');
    await expect(packButton).toHaveClass(/on/);
    await expect(role).toHaveText('GLaDOS');
    await expect(role).not.toHaveClass(/on/);
    await page.getByRole('menuitemcheckbox', { name: /文档编写/ }).click();
    await page.getByRole('menuitemcheckbox', { name: /数据分析/ }).click();
    await expect(page.getByRole('menuitemcheckbox', { name: /媒体制作/ })).toBeDisabled();
    expect(state.bindings.map(p => p.id)).toEqual(['research', 'docs', 'data']);
    expect(state.bindings.every(p => p.enabledBy === 'user' && p.version && p.contentHash && p.enabledAt)).toBe(true);
    await expect(summary).toHaveText('已选：深度研究、文档编写、数据分析');
    const dataItem = page.getByRole('menuitemcheckbox', { name: /数据分析/ });
    await dataItem.click();
    await expect(dataItem).toHaveAttribute('aria-checked', 'false');
    await expect(dataItem).not.toHaveClass(/is-selected/);
    await expect(dataItem.locator('.chat-pack-checkbox .icon')).toHaveCount(0);
    await expect(summary).toHaveText('已选：深度研究、文档编写');
    expect(state.bindings.map(p => p.id)).toEqual(['research', 'docs']);
    await expect(packButton).toHaveText('能力包 2');
    await page.keyboard.press('Escape');
    await expect(packButton).toHaveText('能力包 2');
    await expect(role).toHaveText('GLaDOS');
});

test('新建对话启用推荐能力包后仍可在首条消息前选择工作空间', async ({ page }) => {
    const state = await start(page, { chat: true, draft: true });
    const input = page.getByRole('textbox', { name: '消息输入框' });
    await input.fill('调研工作空间');
    await input.evaluate(el => el.dispatchEvent(new Event('input', { bubbles: true })));
    await expect(page.locator('.chat-pack-recommendation')).toBeVisible();
    await page.getByRole('button', { name: '启用', exact: true }).click();
    await expect(page.locator('.chat-pack-recommendation')).toBeHidden();
    expect(state.bindings.map(item => item.id)).toEqual(['research']);
    // 仅展示全局默认目录不等于用户选择；能力包提前建会话不得隐式绑定它。
    await expect.poll(() => state.calls.find(call => call.path === '/api/sessions' && call.method === 'POST')?.body)
        .toEqual({ sessionKey: 'web:main' });

    const workspace = page.getByRole('button', { name: '默认工作空间', exact: true });
    await expect(workspace).toBeVisible();
    await workspace.click();
    await expect(page.locator('button.chat-head-workspace')).toHaveText('project');
    await expect.poll(() => state.calls.filter(call => call.path === '/api/sessions' && call.method === 'POST').at(-1)?.body)
        .toEqual({ sessionKey: 'web:main', workspacePath: '/Users/test/project' });
    expect(state.bindings.map(item => item.id)).toEqual(['research']);
    await expect(page.locator('.chat-workspace-path')).toHaveText('/Users/test/project');
    await expect.poll(() => state.calls.some(call => call.path === '/api/workspace/summary'
        && call.query.sessionKey === 'web:main')).toBe(true);
    await page.reload();
    await expect(page.locator('button.chat-head-workspace')).toHaveText('project');
    await page.locator('[data-tool="pack"]').click();
    await expect(page.getByRole('menuitemcheckbox', { name: /深度研究/ })).toHaveAttribute('aria-checked', 'true');
});

test('勾选不被会话列表刷新抹掉：列表投影在顶层 capabilityPacks', async ({ page }) => {
    // 回归：getSess 曾只读 server.metadata.capabilityPacks，而列表接口把绑定放在顶层；
    // 勾选后 onSessionsChanged 拉回列表时把 s.capabilityPacks 清成 []，复选框看似"勾不上"。
    const state = await start(page, { chat: true });
    const listCalls = () => state.calls.filter(c => c.path === '/api/sessions' && c.method === 'GET').length;
    const before = listCalls();
    await page.locator('[data-tool="pack"]').click();
    const item = page.getByRole('menuitemcheckbox', { name: /深度研究/ });
    await item.click();
    await expect(item).toHaveAttribute('aria-checked', 'true');
    await expect.poll(listCalls).toBeGreaterThan(before);   // 等列表刷新往返落地
    await expect(item).toHaveAttribute('aria-checked', 'true');
    await expect(item).toHaveClass(/is-selected/);
    await expect(page.locator('.chat-pack-selected-summary')).toHaveText('已选：深度研究');
    expect(state.bindings.map(p => p.id)).toEqual(['research']);
    await page.keyboard.press('Escape');
    await page.locator('[data-tool="pack"]').click();
    await expect(page.getByRole('menuitemcheckbox', { name: /深度研究/ })).toHaveAttribute('aria-checked', 'true');
});

for (const theme of ['light', 'dark']) {
    for (const viewport of [{ width: 960, height: 620 }, { width: 1280, height: 820 }, { width: 1440, height: 900 }]) {
        test(`能力包勾选反馈：${theme} ${viewport.width}×${viewport.height} 有明显实心勾选、状态文字与焦点`, async ({ page }) => {
            await page.setViewportSize(viewport);
            const state = await start(page, { chat: true });
            await page.evaluate((selectedTheme) => {
                document.documentElement.dataset.theme = selectedTheme;
            }, theme);
            await page.locator('[data-tool="pack"]').click();
            const item = page.getByRole('menuitemcheckbox', { name: /深度研究/ });
            const unchecked = await item.locator('.chat-pack-checkbox').evaluate(el => ({
                background: getComputedStyle(el).backgroundColor,
                color: getComputedStyle(el).color,
            }));
            await item.click();
            await expect(item).toHaveAttribute('aria-checked', 'true');
            const checkbox = item.locator('.chat-pack-checkbox');
            await expect(checkbox.locator('.icon')).toBeVisible();
            await expect(item.locator('.chat-pack-item-state')).toHaveText('已选');
            const selected = await checkbox.evaluate(el => ({
                background: getComputedStyle(el).backgroundColor,
                color: getComputedStyle(el).color,
            }));
            expect(selected.background).not.toBe(unchecked.background);
            expect(selected.background).toBe(theme === 'light' ? 'rgb(197, 90, 11)' : 'rgb(251, 146, 60)');
            expect(selected.color).toBe('rgb(255, 255, 255)');
            expect(state.bindings.map(p => p.id)).toEqual(['research']);
            await page.keyboard.press('Tab');
            await item.focus();
            await expect(item).toBeFocused();
            expect(await item.evaluate(el => getComputedStyle(el).outlineStyle)).toBe('solid');
            expect(await item.evaluate(el => getComputedStyle(el).outlineWidth)).toBe('2px');
            expect(await page.locator('.chat-pack-menu').evaluate(el => el.scrollWidth <= el.clientWidth + 1)).toBe(true);
            expect(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth)).toBe(true);
            await page.screenshot({ path: test.info().outputPath(`pack-checked-${theme}-${viewport.width}.png`) });
        });
    }
}

test('推荐横幅显示在输入框上方，支持忽略、dismiss 与启用', async ({ page }) => {
    const state = await start(page, { chat: true });
    const input = page.getByRole('textbox', { name: '消息输入框' });
    const packButton = page.locator('[data-tool="pack"]');
    const badge = packButton.locator('.chat-tool-badge');
    const recommendation = page.locator('.chat-pack-recommendation');
    await expect(recommendation).toBeHidden();
    await expect(badge).toBeHidden();
    await input.fill('请深入调研这个问题');
    await page.locator('.chat-composer input[type="file"][multiple]').setInputFiles({ name: 'brief.pdf', mimeType: 'application/pdf', buffer: Buffer.from('brief') });
    await expect(recommendation).toBeVisible();
    await expect(recommendation).toHaveAttribute('aria-label', '能力包推荐');
    await expect(recommendation).toHaveAttribute('aria-live', 'polite');
    await expect(recommendation.locator('.chat-pack-recommendation-icon .icon')).toBeVisible();
    await expect(recommendation.locator('.chat-pack-recommendation-title')).toHaveText('推荐能力包：深度研究');
    await expect(recommendation.locator('.chat-pack-recommendation-desc')).toHaveText('需要深入检索');
    await expect(recommendation.locator('.micro.faint')).toHaveCount(0);
    await expect(recommendation.locator('.btn-primary')).toHaveCount(0);
    await expect(badge).toBeVisible();
    await expect(page.locator('.chat-pack-menu')).toHaveCount(0);
    expect(await recommendation.evaluate(el => el.nextElementSibling?.classList.contains('chat-input-box'))).toBe(true);
    const recommendationBox = await recommendation.boundingBox();
    const inputBox = await page.locator('.chat-input-box').boundingBox();
    expect(recommendationBox.y + recommendationBox.height).toBeLessThanOrEqual(inputBox.y + 1);
    expect(await recommendation.locator('button').evaluateAll(buttons => buttons.every(button => button.getBoundingClientRect().height >= 24))).toBe(true);
    expect(await recommendation.evaluate(el => getComputedStyle(el).borderRadius)).toBe('9px');
    const request = state.recommendations.at(-1);
    expect(request.sessionKey).toBe('web:main');
    expect(request.attachments).toEqual([{ name: 'brief.pdf', type: 'application/pdf' }]);
    expect(request.attachments[0].data).toBeUndefined();
    await recommendation.getByRole('button', { name: '忽略', exact: true }).click();
    await expect(recommendation).toBeHidden();
    await expect(badge).toBeHidden();
    await expect(page.locator('.chat-pack-menu')).toHaveCount(0);
    expect(state.dismissCount).toBe(0);

    let releaseDismiss;
    const dismissBlocked = new Promise(resolve => { releaseDismiss = resolve; });
    state.dismissDelay = dismissBlocked;
    await input.fill('请再次深入调研');
    await expect(recommendation).toBeVisible();
    await expect(recommendation.getByRole('button', { name: '忽略', exact: true })).toBeEnabled();
    await recommendation.getByRole('combobox', { name: '更多推荐选项' }).selectOption('dismiss');
    await expect(recommendation).toBeVisible();
    expect(await recommendation.locator('button').evaluateAll(buttons => buttons.every(button => button.disabled))).toBe(true);
    releaseDismiss();
    await expect.poll(() => state.dismissCount).toBe(1);
    await expect(recommendation).toBeHidden();
    await expect(page.locator('.chat-pack-menu')).toHaveCount(0);

    let releaseEnable;
    const enableBlocked = new Promise(resolve => { releaseEnable = resolve; });
    state.enableDelay = enableBlocked;
    await input.fill('第三次深入调研');
    await expect(recommendation).toBeVisible();
    await expect(recommendation.getByRole('button', { name: '启用', exact: true })).toBeEnabled();
    await recommendation.getByRole('button', { name: '启用', exact: true }).click();
    await expect(recommendation.getByRole('button', { name: '启用中…', exact: true })).toBeDisabled();
    expect(await recommendation.locator('button').evaluateAll(buttons => buttons.every(button => button.disabled))).toBe(true);
    releaseEnable();
    await expect(recommendation).toBeHidden();
    await expect(badge).toBeHidden();
    await expect(page.locator('.chat-pack-menu')).toHaveCount(0);
    await expect(packButton).toHaveText('能力包 1');
    expect(state.bindings.at(-1).enabledBy).toBe('recommendation');
    await expect(page.getByRole('button', { name: '发送', exact: true })).toBeEnabled();
    await packButton.click();
    await expect(page.locator('.chat-pack-menu')).toBeVisible();
    await expect(page.locator('.chat-pack-menu .menu-head').first()).toHaveText('本会话能力包（1/3）');
    await expect(page.locator('.chat-pack-menu-recommendation')).toHaveCount(0);
});

test('推荐横幅在窄视口换行且不横向溢出', async ({ page }) => {
    await page.setViewportSize({ width: 1100, height: 820 });
    await start(page, { chat: true });
    await page.getByRole('textbox', { name: '消息输入框' }).fill('请深入调研这个问题');
    const recommendation = page.locator('.chat-pack-recommendation');
    await expect(recommendation).toBeVisible();
    const main = await recommendation.locator('.chat-pack-recommendation-main').boundingBox();
    const actions = await recommendation.locator('.chat-pack-recommendation-actions').boundingBox();
    expect(actions.y).toBeGreaterThan(main.y + main.height);
    expect(await recommendation.evaluate(el => el.scrollWidth <= el.clientWidth + 1)).toBe(true);
    expect(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth)).toBe(true);
});

test('技能页标题恢复，能力包工作台支持编排预览且不把市场当作已开放', async ({ page }) => {
    await start(page);
    await expect(page.locator('.cap-header h1')).toHaveText('技能');
    await expect(page.locator('.cap-pack-workbench')).toBeVisible();
    await expect(page.locator('.cap-list')).toContainText('市场尚未开放');
    await page.locator('.cap-pack-choice input').nth(0).check();
    await expect(page.locator('.cap-pack-preview')).toContainText('检索并核验资料');
    await expect(page.locator('.cap-pack-preview')).toContainText('已启用的能力包');
});

test('市场未开放时保留本地导入并拒绝把草稿加入编排', async ({ page }) => {
    const state = await start(page);
    expect(state.calls.filter(c => c.path === '/api/capability-packs/market')).toEqual([]);
    await expect(page.locator('.cap-list')).toContainText('能力包市场尚未开放');
    await expect(page.locator('.cap-pack-choice input').nth(1)).toBeEnabled();
    await expect(page.locator('.cap-pack-choice input').nth(0)).toBeEnabled();
});

test('蓝图生成入口只保存草稿，不宣称自动发布', async ({ page }) => {
    const state = await start(page);
    await page.getByRole('button', { name: '生成新包' }).click();
    await page.getByLabel('能力包 ID').fill('new-pack');
    await page.getByLabel('能力包蓝图').fill('领域范围与验收标准');
    await page.getByRole('dialog').getByRole('button', { name: '生成草稿' }).click();
    expect(state.calls.find(c => c.path === '/api/capability-packs/generate')?.body.id).toBe('new-pack');
});

test('思考建议在能力包菜单忽略与恢复，手动覆盖和模型切换保持原行为', async ({ page }) => {
    const state = await start(page, { chat: true });
    const think = page.locator('[data-tool="think"]');
    const packButton = page.locator('[data-tool="pack"]');
    const originalBindings = structuredClone(state.bindings);
    await expect(think).toHaveText('思考 深度');
    await expect(think).not.toContainText('包建议');
    await packButton.click();
    await expect(page.locator('.chat-pack-thinking-summary')).toContainText('本轮思考强度：深度（来自深度研究）');
    await page.getByRole('button', { name: '忽略包建议，跟随全局设置', exact: true }).click();
    await expect(think).toHaveText('思考 关');
    await expect(think).not.toContainText('包建议');
    await expect(think).toHaveAttribute('title', /已忽略能力包建议，跟随全局设置/);
    await expect(page.locator('.chat-pack-thinking-summary')).toContainText('已忽略，跟随全局设置');
    expect(state.bindings).toEqual(originalBindings);
    expect(state.calls.filter(c => c.path === '/api/sessions/web:main/capability-packs' && c.method === 'PUT')).toEqual([]);
    await page.getByRole('button', { name: '恢复包建议', exact: true }).click();
    await expect(think).toHaveText('思考 深度');
    await expect(think).not.toContainText('包建议');
    await expect(page.locator('.chat-pack-menu')).toBeVisible();
    expect(state.bindings).toEqual(originalBindings);
    expect(state.calls.filter(c => c.path === '/api/sessions/web:main/capability-packs' && c.method === 'PUT')).toEqual([]);
    await page.keyboard.press('Escape');
    await think.click();
    await expect(page.getByRole('menuitemradio', { name: '忽略包建议，跟随全局设置' })).toHaveCount(0);
    await expect(page.getByRole('menuitemradio', { name: '恢复包建议' })).toHaveCount(0);
    await page.getByRole('menuitemradio', { name: '轻量' }).click();
    await expect(think).not.toContainText('包建议');
    await expect(think).toHaveText('思考 轻量');
    await packButton.click();
    await expect(page.locator('.chat-pack-thinking-summary')).toContainText('本轮已手动覆盖，包建议仍保留');
    await expect(page.getByRole('button', { name: '忽略包建议，跟随全局设置', exact: true })).toBeVisible();
    await page.keyboard.press('Escape');
    await page.locator('[data-tool="model"]').click();
    await page.getByRole('menuitemradio', { name: /model-a/ }).click();
    await expect.poll(() => state.calls.filter(c => c.path === '/api/capability-packs/reasoning').length).toBeGreaterThan(1);
    await expect(think).toHaveText('思考 轻量');
    await think.click();
    await page.getByRole('menuitemradio', { name: '跟随全局思考设置' }).click();
    await expect(think).toHaveText('思考 深度');
    await expect(think).not.toContainText('包建议');
});
