const { test, expect } = require('@playwright/test');

async function start(page, extraModels = [], thinkingPresets = null) {
    const state = {
        calls: [], errors: [],
        thinkingPresets,
        models: [
            { name: 'gpt-main', model: 'gpt-4o', provider: 'alpha', authorized: true, maxContextSize: 128000, supportsVision: true,
                inputCostPerMillion: 3.25, cachedInputCostPerMillion: 0.25, outputCostPerMillion: 9 },
            { name: 'img', model: 'image-v2', provider: 'alpha', authorized: true, type: 'image' },
        ],
        providers: [
            { name: 'alpha', displayName: 'Alpha Cloud', apiBase: 'https://alpha.test/v1', authorized: true },
        ],
    };
    state.models.push(...extraModels);
    page.on('pageerror', (error) => state.errors.push(error.message));
    await page.addInitScript(() => {
        localStorage.setItem('deskApiBase', location.origin);
        window.glaDOS = {
            platform: 'darwin', getPrefs: async () => ({ prefs: { theme: 'dark', onboardingDone: true, notifications: {} } }),
            getAuthStatus: async () => ({ authenticated: true, authEnabled: false }), getBackendStatus: async () => ({ state: 'running' }),
            onPrefsChanged() {}, onBackendStateChange() {}, onWindowFocus() {}, onDeepLink() {}, rendererReady() {},
        };
    });
    await page.route('**/api/**', (route) => {
        const req = route.request(), uri = decodeURIComponent(new URL(req.url()).pathname);
        const body = req.postData() ? req.postDataJSON() : null;
        state.calls.push({ uri, method: req.method(), body, query: Object.fromEntries(new URL(req.url()).searchParams) });
        // 让新增真正落到列表里，才能验证「复制副本时名称继续递增」
        if (req.method() === 'POST' && uri === '/api/providers') {
            state.providers.push({ name: body.name, displayName: body.displayName, apiBase: body.apiBase, authorized: false });
        }
        if (req.method() === 'POST' && uri === '/api/models') {
            state.models.push({ ...body, authorized: true });
        }
        if (req.method() === 'PUT' && uri.startsWith('/api/models/')) {
            const model = state.models.find((m) => m.name === uri.slice('/api/models/'.length));
            if (model && !state.legacyBackend) Object.assign(model, body);
        }
        const data = uri === '/api/token-stats' ? (state.tokenStats || {
            totalTokens: 1500000, totalPromptTokens: 1000000, totalCompletionTokens: 500000, totalCalls: 1,
            byModel: [{ provider: 'alpha', model: 'gpt-4o', promptTokens: 1000000, completionTokens: 500000, cachedTokens: 400000, unknownCacheCalls: 1, totalTokens: 1500000, callCount: 2, estimatedCost: 5.7, costStatus: 'cache_incomplete' }], byDate: [],
        }) : {
            '/api/models': state.models, '/api/config/model': { model: 'gpt-main' }, '/api/config/agent': {},
            '/api/models/thinking-presets': state.thinkingPresets || { presets: [] },
            '/api/providers': state.providers, '/api/sessions': [], '/api/subagents': [],
            '/api/security/approvals': [], '/api/agents': { agents: [] },
        }[uri] || { success: true };
        return route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify(data) });
    });
    await page.goto('/#chat');
    await page.evaluate(() => Desk.nav('settings', { tab: 'model' }));
    await expect(page.locator('.set-prov')).toHaveCount(1);
    page.copyState = state;
    return state;
}

test.afterEach(async ({ page }) => expect(page.copyState?.errors || []).toEqual([]));

const fieldInput = (dialog, label) => dialog.locator('.field', { hasText: label }).locator('input').first();

test('thinking recommendation is reviewed and applied only to the form', async ({ page }) => {
    const state = await start(page);
    const inputs = [];
    await page.route('**/api/models/thinking-recommend', route => {
        inputs.push(route.request().postDataJSON());
        return route.fulfill({ json: {
        certain: true, supportsThinking: true, thinkingProtocol: 'reasoning_effort',
        thinkingLevels: ['low', 'high'], thinkingDefaultLevel: 'high', thinkingDisableValue: 'none', explanation: '请验证',
        maxContextSize: 400000, maxOutputTokens: 128000, supportsVision: true,
        sources: [{ title: '官方文档', url: 'https://example.com/docs' }, { title: '非法链接', url: 'javascript:alert(1)' }],
        } });
    });
    await page.locator('.set-model-row[data-model="gpt-main"]').getByRole('button', { name: '复制模型 gpt-main' }).click();
    const dialog = page.getByRole('dialog');
    await dialog.getByText('思考参数', { exact: true }).click();
    await dialog.getByRole('button', { name: 'AI 推荐' }).click();
    await expect(dialog.getByText(/思考：支持思考/)).toBeVisible();
    await expect(dialog.getByText(/最大输出：128,000 tokens/)).toBeVisible();
    expect(inputs).toEqual([{ model: 'gpt-4o' }]);
    await expect(dialog.getByRole('link', { name: '官方文档' })).toHaveAttribute('href', 'https://example.com/docs');
    await expect(dialog.getByRole('link', { name: '非法链接' })).toHaveCount(0);
    await expect(fieldInput(dialog, '思考档位')).toHaveValue('');
    await expect(fieldInput(dialog, '最大输出 Token')).toHaveValue('');
    expect(state.calls.filter(c => c.method === 'POST' && c.uri === '/api/models')).toHaveLength(0);
    await dialog.getByRole('button', { name: '应用推荐' }).click();
    await expect(fieldInput(dialog, '思考档位')).toHaveValue('low, high');
    await expect(fieldInput(dialog, '默认思考档位')).toHaveValue('high');
    await expect(fieldInput(dialog, '上下文长度（token）')).toHaveValue('400000');
    // 最大输出 Token 也要随「应用推荐」带出来，不能只填上下文
    await expect(fieldInput(dialog, '最大输出 Token')).toHaveValue('128000');
    await dialog.getByRole('button', { name: 'AI 推荐' }).click();
    await expect(dialog.getByRole('button', { name: '应用推荐' })).toBeVisible();
    await fieldInput(dialog, '模型 ID').fill('another-model');
    await expect(dialog.getByRole('button', { name: '应用推荐' })).toBeHidden();
    await expect(fieldInput(dialog, '思考档位')).toHaveValue('low, high');
});

test('thinking parameter presets fill the whole group and stay hand-editable', async ({ page }) => {
    const state = await start(page, [], { presets: [
        { id: 'openai-gpt-5-2', label: 'OpenAI GPT-5.2 · reasoning_effort（含 xhigh）', protocol: 'reasoning_effort',
            levels: ['none', 'low', 'medium', 'high', 'xhigh'], defaultLevel: 'none', disableValue: 'none',
            supportsThinking: true, certain: true, maxOutputTokens: 128000,
            note: 'temperature 仅在 effort=none 时可用。', examples: ['gpt-5.2'] },
        { id: 'claude-thinking', label: 'Anthropic Claude · thinking.type（需确认）', protocol: 'thinking_object',
            levels: [], defaultLevel: '', disableValue: 'disabled', supportsThinking: true, certain: false,
            maxOutputTokens: null, note: '需要 budget_tokens。', examples: [] },
    ] });
    await page.locator('.set-model-row[data-model="gpt-main"]').getByRole('button', { name: '复制' }).click();
    const dialog = page.getByRole('dialog');
    await dialog.getByText('思考参数', { exact: true }).click();
    const preset = dialog.getByLabel('思考参数模板');
    const protocol = dialog.locator('.field', { hasText: '思考请求协议' }).locator('select');
    await expect(fieldInput(dialog, '思考档位')).toHaveValue('');
    await preset.selectOption('openai-gpt-5-2');
    await expect(protocol).toHaveValue('reasoning_effort');
    await expect(fieldInput(dialog, '思考档位')).toHaveValue('none, low, medium, high, xhigh');
    await expect(fieldInput(dialog, '默认思考档位')).toHaveValue('none');
    await expect(fieldInput(dialog, '关闭思考时发送的值')).toHaveValue('none');
    // 模板带出已核实的最大输出 Token，省得再去翻文档
    await expect(fieldInput(dialog, '最大输出 Token')).toHaveValue('128000');
    await expect(dialog.locator('[data-role="model-thinking"]')).toBeChecked();
    await expect(dialog.locator('.model-preset-hint')).toContainText('已套用模板');
    await expect(dialog.locator('.model-preset-hint')).toContainText('适用模型：gpt-5.2');
    await expect(dialog.locator('.model-preset-hint')).toContainText('最大输出 Token：128,000');
    // 换模板时整组重填，不残留上一组的档位；没有核实输出上限的模板会清掉上一组填的值
    await preset.selectOption('claude-thinking');
    await expect(protocol).toHaveValue('thinking_object');
    await expect(fieldInput(dialog, '思考档位')).toHaveValue('');
    await expect(fieldInput(dialog, '关闭思考时发送的值')).toHaveValue('disabled');
    await expect(fieldInput(dialog, '最大输出 Token')).toHaveValue('');
    await expect(dialog.locator('.model-preset-hint')).toContainText('参数需按接入点确认');
    await expect(dialog.locator('.model-preset-hint')).toContainText('未收录最大输出 Token');
    // 再套带值的模板会以模板值为准，套没有核实值的模板则清空（不把别家上限留下来一起保存）
    await fieldInput(dialog, '最大输出 Token').fill('64000');
    await preset.selectOption('openai-gpt-5-2');
    await expect(fieldInput(dialog, '最大输出 Token')).toHaveValue('128000');
    await preset.selectOption('claude-thinking');
    await expect(fieldInput(dialog, '最大输出 Token')).toHaveValue('');
    // 手改后仍以手改值为准
    await fieldInput(dialog, '最大输出 Token').fill('64000');
    await fieldInput(dialog, '默认思考档位').fill('medium');
    await dialog.getByRole('button', { name: '保存', exact: true }).click();
    await expect.poll(() => state.calls.find((c) => c.method === 'POST' && c.uri === '/api/models')?.body)
        .toMatchObject({ thinkingProtocol: 'thinking_object', thinkingLevels: [], thinkingDefaultLevel: 'medium', thinkingDisableValue: 'disabled', maxOutputTokens: 64000 });
});

test('video model can be copied and its execution configuration is preserved', async ({ page }) => {
    const execution = { mode: 'async', async_task: { protocol: 'rest_json_task' } };
    const state = await start(page, [{ name: 'video', model: 'wan-v2', provider: 'alpha', authorized: true, type: 'video', videoCapabilities: ['t2v'], videoProtocol: 'dashscope_video', videoExecution: execution, costPerSecond: 0.2 }]);
    await page.locator('.set-model-row[data-model="video"]').getByRole('button', { name: '复制模型 video' }).click();
    const dialog = page.getByRole('dialog');
    await expect(dialog.getByLabel('视频异步执行配置 JSON')).toHaveValue(JSON.stringify(execution, null, 2));
    await dialog.getByRole('button', { name: '保存', exact: true }).click();
    await expect.poll(() => state.calls.find((c) => c.method === 'POST' && c.uri === '/api/models')?.body).toMatchObject({ type: 'video', videoCapabilities: ['t2v'], videoProtocol: 'dashscope_video', videoExecution: execution, costPerSecond: 0.2 });
});

test('image model explicit parameter schema is editable and submitted', async ({ page }) => {
    const schema = { protocol: 'openai_images', capabilities: { tasks: ['t2i'] }, parameters: { size: { supported: true } } };
    const state = await start(page, [{ name: 'schema-image', model: 'image-v3', provider: 'alpha', authorized: true,
        type: 'image', imageCapabilities: ['t2i'], imageProtocol: 'openai_images', imageParameterSchema: schema, imageParameterSchemaSource: 'explicit' }]);
    await page.locator('.set-model-row[data-model="schema-image"]').getByRole('button', { name: '复制模型 schema-image' }).click();
    const dialog = page.getByRole('dialog');
    await expect(dialog.getByLabel('图像参数声明 JSON')).toHaveValue(JSON.stringify(schema, null, 2));
    await dialog.getByRole('button', { name: '保存', exact: true }).click();
    await expect.poll(() => state.calls.find((c) => c.method === 'POST' && c.uri === '/api/models')?.body).toMatchObject({
        type: 'image', imageProtocol: 'openai_images', imageParameterSchema: schema,
    });
});

test('copying a provider prefills a fresh name and forces re-entering the API key', async ({ page }) => {
    const state = await start(page);
    const copyBtn = page.getByRole('button', { name: '复制提供商 alpha' });
    await expect(copyBtn).toHaveText('复制');
    await copyBtn.click();

    const dialog = page.getByRole('dialog');
    await expect(dialog).toContainText('复制提供商：alpha');
    await expect(fieldInput(dialog, '提供商标识')).toHaveValue('alpha-copy');
    await expect(fieldInput(dialog, 'API 地址')).toHaveValue('https://alpha.test/v1');
    await expect(fieldInput(dialog, 'API Key')).toHaveValue('');
    await expect(dialog).toContainText('复制不会带入原密钥，请重新填写。');

    await fieldInput(dialog, 'API Key').fill('sk-new');
    await dialog.getByRole('button', { name: '保存', exact: true }).click();

    await expect.poll(() => state.calls.filter((c) => c.method === 'POST' && c.uri === '/api/providers').map((c) => c.body.name))
        .toEqual(['alpha-copy']);
    expect(state.calls.filter((c) => c.method === 'POST' && c.uri === '/api/providers').at(-1).body.apiKey).toBe('sk-new');
    await expect(page.locator('.set-prov[data-provider="alpha-copy"]')).toBeVisible();
});

test('token usage displays the estimated model cost', async ({ page }) => {
    await start(page);
    await page.evaluate(() => Desk.nav('settings', { tab: 'token' }));
    const table = page.locator('[data-table="by-model"]');
    await expect(table).toContainText('预估成本');
    await expect(table).toContainText('¥5.7');
    await expect(table).toContainText('400K');
    await expect(page.locator('[data-stat="estimated-cost"]')).toContainText('¥5.7');
    await expect(page.locator('[data-stat="cached"]')).toContainText('400K');
    await expect(page.locator('[data-stat="total"] .set-stat-value')).toHaveText('1.5M');
    await expect(page.locator('[data-stat="estimated-cost"]')).toContainText('预估总成本');
    const cacheInfo = page.locator('[data-stat="cached"] .token-info');
    await cacheInfo.hover();
    await expect(page.getByRole('tooltip')).toContainText('仅包含已知部分');
    await cacheInfo.focus();
    await expect(page.getByRole('tooltip')).toBeVisible();
    await page.keyboard.press('Escape');
    await expect(page.getByRole('tooltip')).toHaveCount(0);
    await expect(table.locator('.token-info').last()).toHaveAttribute('aria-label', /普通输入单价/);
    await expect(page.getByText('按当前单价估算', { exact: false })).toBeVisible();
});

test('token call details distinguish conversation, skill and tool sources', async ({ page }) => {
    const state = await start(page);
    state.tokenStats = {
        totalTokens: 30, totalPromptTokens: 20, totalCompletionTokens: 10, totalCalls: 3,
        byModel: [], byDate: [],
        callDetails: [
            { timestamp: Date.now(), type: 'llm', source: 'conversation', origin: 'ReActExecutor.callLLM', provider: 'alpha', model: 'gpt-4o', promptTokens: 10, completionTokens: 5, totalTokens: 15, usageAvailable: true },
            { timestamp: Date.now(), type: 'llm', source: 'skill', origin: 'ReActExecutor.callLLM', provider: 'alpha', model: 'gpt-4o', promptTokens: 6, completionTokens: 3, totalTokens: 9, usageAvailable: true },
            { timestamp: Date.now(), type: 'llm', source: 'tool', origin: 'ToolRegistry', provider: 'alpha', model: 'gpt-4o', promptTokens: 4, completionTokens: 2, totalTokens: 6, usageAvailable: true },
        ],
    };
    await page.evaluate(() => Desk.nav('settings', { tab: 'token' }));
    await page.getByText('调用次数明细', { exact: true }).click();
    const table = page.locator('[data-table="call-details"]');
    await expect(table).toContainText('普通对话');
    await expect(table).toContainText('技能调用');
    await expect(table).toContainText('工具调用');
    await expect(table.locator('th')).toHaveCount(9);
    await expect(table).not.toContainText('发起位置');
    await expect(table).not.toContainText('ReActExecutor.callLLM');
    await expect(table).not.toContainText('ToolRegistry');
    await expect(table).not.toContainText('其他');
});

test('token date selection queries custom ranges, validates dates and restores presets', async ({ page }) => {
    const state = await start(page);
    await page.evaluate(() => Desk.nav('settings', { tab: 'token' }));
    const startDate = page.getByLabel('开始日期');
    const endDate = page.getByLabel('结束日期');
    const requests = () => state.calls.filter((call) => call.uri === '/api/token-stats');
    await expect(page.getByRole('tab', { name: '近 7 天' })).toHaveAttribute('aria-selected', 'true');
    await expect.poll(() => requests().length).toBe(1);
    expect(requests().at(-1).query).toEqual({ startDate: await startDate.inputValue(), endDate: await endDate.inputValue() });
    await startDate.fill('2024-01-01');
    await endDate.fill('2024-01-31');
    await expect.poll(() => requests().at(-1).query).toEqual({ startDate: '2024-01-01', endDate: '2024-01-31' });
    await expect(page.getByRole('tab', { name: '近 7 天' })).toHaveAttribute('aria-selected', 'false');
    await page.getByRole('button', { name: '刷新' }).click();
    await expect.poll(() => requests().length).toBe(4);
    expect(requests().at(-1).query).toEqual({ startDate: '2024-01-01', endDate: '2024-01-31' });
    await startDate.fill('2024-02-01');
    await expect(page.getByRole('alert')).toHaveText('开始日期不能晚于结束日期。');
    await page.getByRole('button', { name: '刷新' }).click();
    expect(requests()).toHaveLength(4);
    await page.getByRole('tab', { name: '今天' }).click();
    await expect(page.getByRole('alert')).toBeHidden();
    await expect.poll(() => requests().length).toBe(5);
    expect(requests().at(-1).query.startDate).toBe(requests().at(-1).query.endDate);
    await expect(page.getByRole('tab', { name: '今天' })).toHaveAttribute('aria-selected', 'true');
});

test('token summary uses aligned responsive grid without card borders', async ({ page }) => {
    await start(page);
    await page.evaluate(() => Desk.nav('settings', { tab: 'token' }));
    const stats = page.locator('.token-stats');
    await expect(stats.locator('.set-stat')).toHaveCount(6);
    await expect(stats.locator('.set-stat').first().locator(':scope > div').first()).toHaveClass(/set-stat-label/);
    expect(await stats.evaluate((el) => getComputedStyle(el).display)).toBe('grid');
    await page.setViewportSize({ width: 700, height: 800 });
    const rects = await stats.locator('.set-stat').evaluateAll((els) => els.map((el) => {
        const r = el.getBoundingClientRect(); return { x: r.x, y: r.y, right: r.right };
    }));
    expect(new Set(rects.map((rect) => rect.y)).size).toBeGreaterThan(1);
    const columns = new Map();
    rects.forEach((rect) => {
        const key = Math.round(rect.x);
        columns.set(key, (columns.get(key) || 0) + 1);
    });
    expect(columns.size).toBeGreaterThan(1);
    expect(rects.every((rect) => rect.right > rect.x)).toBe(true);
});

test('total cost distinguishes complete, partial and unavailable estimates', async ({ page }) => {
    const state = await start(page);
    state.tokenStats = { totalTokens: 10, totalPromptTokens: 10, totalCompletionTokens: 0, totalCalls: 2,
        byModel: [{ provider: 'alpha', model: 'one', totalTokens: 5, estimatedCost: 0.1, costStatus: 'estimated' },
            { provider: 'alpha', model: 'two', totalTokens: 5, estimatedCost: 0.2, costStatus: 'estimated' }], byDate: [] };
    await page.evaluate(() => Desk.nav('settings', { tab: 'token' }));
    const total = page.locator('[data-stat="estimated-cost"]');
    await expect(total).toContainText('¥0.3');
    await expect(total).toContainText('预估总成本');
    await expect(total.locator('.token-info')).toHaveCount(0);
    state.tokenStats.byModel[1].estimatedCost = null;
    state.tokenStats.byModel[1].costStatus = 'ambiguous';
    await page.getByRole('button', { name: '刷新' }).click();
    await expect(total).toContainText('¥0.1');
    await expect(total.locator('.token-info')).toHaveAttribute('aria-label', /仅包含可估算/);
    state.tokenStats.byModel[0].estimatedCost = null;
    await page.getByRole('button', { name: '刷新' }).click();
    await expect(total.locator('.token-info')).toHaveAttribute('aria-label', /无法估算/);
    await expect(total.locator('.set-stat-value')).toContainText('—');
    state.tokenStats.byModel = [];
    await page.getByRole('button', { name: '刷新' }).click();
    await expect(total.locator('.set-stat-value')).toHaveText('¥0');
});

test('media estimates contribute to total while unknown costs remain visible', async ({ page }) => {
    const state = await start(page);
    state.tokenStats = { totalTokens: 0, totalPromptTokens: 0, totalCompletionTokens: 0, totalCalls: 0,
        byModel: [], byDate: [], media: [
            { type: 'image', provider: 'alpha', model: 'img', callCount: 2, unknownCostCalls: 1, estimatedCost: 0.25 },
            { type: 'video', provider: 'alpha', model: 'vid', callCount: 1, unknownCostCalls: 1, estimatedCost: 0 },
        ] };
    await page.evaluate(() => Desk.nav('settings', { tab: 'token' }));
    await expect(page.locator('[data-stat="estimated-cost"]')).toContainText('¥0.25');
    await expect(page.locator('[data-stat="estimated-cost"] .token-info')).toHaveAttribute('aria-label', /仅包含可估算/);
    const table = page.locator('[data-table="by-model"]');
    await expect(table.locator('tbody tr')).toHaveCount(2);
    await expect(table.locator('tbody tr').nth(0)).toContainText('图片');
    await expect(table.locator('tbody tr').nth(0)).toContainText('¥0.25');
    await expect(table.locator('tbody tr').nth(0).locator('.token-info')).toHaveAttribute('aria-label', /未配置单价/);
    await expect(table.locator('tbody tr').nth(0).locator('td').nth(3)).toHaveText('—');
    await expect(table.locator('tbody tr').nth(1)).toContainText('视频');
    await expect(table.locator('tbody tr').nth(1)).toContainText('无法估算');
    await expect(page.locator('[data-table="media"]')).toHaveCount(0);
    state.tokenStats.byModel.push({ provider: 'alpha', model: 'img', promptTokens: 5, completionTokens: 1, callCount: 1, estimatedCost: 0.1 });
    await page.getByRole('button', { name: '刷新' }).click();
    await expect(table.locator('tbody tr')).toHaveCount(3);
    await expect(table.locator('tbody tr').first()).toContainText('文本');
    await expect(page.locator('[data-stat="estimated-cost"]')).toContainText('¥0.35');
    state.tokenStats.byModel = [];
    state.tokenStats.media = [];
    await page.getByRole('button', { name: '刷新' }).click();
    await expect(page.getByText('所选时间范围内没有调用记录。').first()).toBeVisible();
});

test('cache usage keeps metrics while hiding protocol and last status', async ({ page }) => {
    const state = await start(page);
    state.tokenStats = { totalTokens: 100, totalPromptTokens: 100, totalCompletionTokens: 0, totalCalls: 2,
        byModel: [{ provider: 'alpha', model: 'one', totalTokens: 100, estimatedCost: 0.1, costStatus: 'usage_incomplete' }], byDate: [],
        cacheByRoute: [{ provider: 'alpha', model: 'one', protocol: 'RESPONSES', lastCacheStatus: 'UNKNOWN', cacheHitRate: 0.8, cachedInputTokens: 80, cacheCreationInputTokens: 10, unknownCalls: 1 }],
        cacheCapabilities: [{ provider: 'Gemini', protocol: 'native', officialSupport: true, projectSupport: 'parser_only' }] };
    await page.evaluate(() => Desk.nav('settings', { tab: 'token' }));
    await expect(page.locator('[data-table="cache-by-route"]')).toContainText('80.00%');
    await expect(page.locator('[data-table="cache-by-route"] th')).toHaveCount(6);
    await expect(page.locator('[data-table="cache-by-route"] tbody td')).toHaveCount(6);
    await expect(page.locator('[data-table="cache-by-route"]')).not.toContainText('RESPONSES');
    await expect(page.locator('[data-table="cache-by-route"]')).not.toContainText('最近状态');
    await expect(page.locator('[data-stat="cached"] .token-info')).toHaveAttribute('aria-label', /仅包含已知部分/);
    await expect(page.locator('[data-table="cache-capabilities"]')).toHaveCount(0);
    await expect(page.getByText('缓存字段支持')).toHaveCount(0);
    await expect(page.locator('[data-stat="estimated-cost"] .token-info')).toHaveAttribute('aria-label', /仅包含可估算/);
});

test('cache totals distinguish unknown and known zero', async ({ page }) => {
    const state = await start(page);
    state.tokenStats = { totalTokens: 100, totalPromptTokens: 100, totalCompletionTokens: 0, totalCalls: 1,
        byModel: [{ provider: 'alpha', model: 'one', totalTokens: 100, cachedTokens: null, unknownCacheCalls: 1, callCount: 1 }],
        cacheByRoute: [{ cachedInputTokens: null, unknownCalls: 1 }], byDate: [] };
    await page.evaluate(() => Desk.nav('settings', { tab: 'token' }));
    const cached = page.locator('[data-stat="cached"] .set-stat-value');
    await expect(cached).toHaveText('—');
    state.tokenStats.cacheByRoute[0] = { cachedInputTokens: 0, unknownCalls: 0 };
    await page.getByRole('button', { name: '刷新' }).click();
    await expect(cached).toHaveText('0');
});

test('editing costs persists and reopens with the saved values', async ({ page }) => {
    await start(page);
    const row = page.locator('.set-model-row[data-model="gpt-main"]');
    await row.getByRole('button', { name: '编辑', exact: true }).click();
    let dialog = page.getByRole('dialog');
    await fieldInput(dialog, '输入成本').fill('4.25');
    await fieldInput(dialog, '缓存命中成本').fill('0.25');
    await fieldInput(dialog, '输出成本').fill('9');
    await dialog.getByRole('button', { name: '保存', exact: true }).click();
    await expect(dialog).toHaveCount(0);
    await row.getByRole('button', { name: '编辑', exact: true }).click();
    dialog = page.getByRole('dialog');
    await expect(fieldInput(dialog, '输入成本')).toHaveValue('4.25');
    await expect(fieldInput(dialog, '缓存命中成本')).toHaveValue('0.25');
    await expect(fieldInput(dialog, '输出成本')).toHaveValue('9');
});

test('old backend cannot silently report that token costs were saved', async ({ page }) => {
    const state = await start(page);
    state.legacyBackend = true;
    await page.locator('.set-model-row[data-model="gpt-main"]').getByRole('button', { name: '编辑', exact: true }).click();
    const dialog = page.getByRole('dialog');
    await fieldInput(dialog, '输入成本').fill('4.25');
    await dialog.getByRole('button', { name: '保存', exact: true }).click();
    await expect(dialog.getByRole('alert')).toContainText('模型成本未能确认保存');
    await expect(fieldInput(dialog, '输入成本')).toHaveValue('4.25');
});

test('model details appear on hover and keyboard focus', async ({ page }) => {
    await start(page);
    const info = page.locator('.set-model-row[data-model="gpt-main"] .set-model-info');
    await info.hover();
    const tooltip = page.getByRole('tooltip');
    await expect(tooltip).toContainText('gpt-4o');
    await expect(tooltip).toContainText('输入 ¥3.25 · 缓存 ¥0.25 · 输出 ¥9');
    await page.mouse.move(0, 0);
    await expect(tooltip).toHaveCount(0);
    await info.focus();
    await expect(tooltip).toBeVisible();
    await page.keyboard.press('Escape');
    await expect(tooltip).toHaveCount(0);
});

test('token prices follow model type and are omitted for image models', async ({ page }) => {
    const state = await start(page);
    await page.locator('.set-model-row[data-model="gpt-main"]').getByRole('button', { name: '复制' }).click();
    const dialog = page.getByRole('dialog');
    const type = dialog.locator('.field', { hasText: '模型类型' }).locator('select');
    const inputCost = fieldInput(dialog, '输入成本');
    await inputCost.fill('2.5');
    await type.selectOption('image');
    await expect(inputCost).toBeHidden();
    await type.selectOption('multimodal');
    await expect(inputCost).toBeVisible();
    await expect(inputCost).toHaveValue('2.5');
    await inputCost.fill('');
    await type.selectOption('image');
    await dialog.locator('summary', { hasText: '图像能力' }).click();
    await dialog.getByLabel('文生图（t2i）').check();
    await dialog.locator('.field', { hasText: '生图协议' }).locator('select').selectOption('openai_images');
    await dialog.getByRole('button', { name: '保存', exact: true }).click();
    await expect.poll(() => state.calls.find((c) => c.method === 'POST' && c.uri === '/api/models')?.body).toBeTruthy();
    const posted = state.calls.find((c) => c.method === 'POST' && c.uri === '/api/models').body;
    expect(posted.type).toBe('image');
    expect(posted.inputCostPerMillion).toBeUndefined();
    expect(posted.cachedInputCostPerMillion).toBeUndefined();
    expect(posted.outputCostPerMillion).toBeUndefined();
});

test('copying a copy keeps the suggested name incrementing instead of stacking -copy', async ({ page }) => {
    await start(page);
    await page.getByRole('button', { name: '复制提供商 alpha' }).click();
    let dialog = page.getByRole('dialog');
    await expect(fieldInput(dialog, '提供商标识')).toHaveValue('alpha-copy');
    await dialog.getByRole('button', { name: '保存', exact: true }).click();
    await expect(page.locator('.set-prov[data-provider="alpha-copy"]')).toBeVisible();

    await page.getByRole('button', { name: '复制提供商 alpha-copy' }).click();
    dialog = page.getByRole('dialog');
    await expect(fieldInput(dialog, '提供商标识')).toHaveValue('alpha-copy-2');
    await dialog.getByRole('button', { name: '保存', exact: true }).click();
    await expect(page.locator('.set-prov[data-provider="alpha-copy-2"]')).toBeVisible();
});

test('copying a model prefills its configuration and posts a new name', async ({ page }) => {
    const state = await start(page);
    const row = page.locator('.set-model-row[data-model="gpt-main"]');
    await row.getByRole('button', { name: '复制' }).click();

    const dialog = page.getByRole('dialog');
    await expect(dialog).toContainText('复制模型：gpt-main');
    await expect(fieldInput(dialog, '模型 ID')).toHaveValue('gpt-4o');
    await expect(fieldInput(dialog, '名称标识')).toHaveValue('gpt-main-copy');
    await expect(fieldInput(dialog, '上下文长度')).toHaveValue('128000');
    await fieldInput(dialog, '输入成本').fill('2.5');
    await fieldInput(dialog, '缓存命中成本').fill('0.5');
    await fieldInput(dialog, '输出成本').fill('8');

    await dialog.getByRole('button', { name: '保存', exact: true }).click();
    await expect.poll(() => state.calls.filter((c) => c.method === 'POST' && c.uri === '/api/models').map((c) => c.body.name))
        .toEqual(['gpt-main-copy']);
    const posted = state.calls.filter((c) => c.method === 'POST' && c.uri === '/api/models').at(-1).body;
    expect(posted.model).toBe('gpt-4o');
    expect(posted.provider).toBe('alpha');
    expect(posted.maxContextSize).toBe(128000);
    expect(posted.inputCostPerMillion).toBe(2.5);
    expect(posted.cachedInputCostPerMillion).toBe(0.5);
    expect(posted.outputCostPerMillion).toBe(8);
    await expect(page.locator('.set-model-row[data-model="gpt-main-copy"]')).toBeVisible();
});

test('copying a provider leaves the original untouched', async ({ page }) => {
    const state = await start(page);
    await page.getByRole('button', { name: '复制提供商 alpha' }).click();
    await page.getByRole('dialog').getByRole('button', { name: '保存', exact: true }).click();
    await expect(page.locator('.set-prov[data-provider="alpha-copy"]')).toBeVisible();

    // 原条目仍在，且没有对它发过 PUT/DELETE
    await expect(page.locator('.set-prov[data-provider="alpha"]')).toBeVisible();
    expect(state.calls.filter((c) => ['PUT', 'DELETE'].includes(c.method))).toEqual([]);
});

test('model row keeps name, badges and subtitle on one line when wide content squeezes it', async ({ page }) => {
    await start(page, [{ name: 'qwen3.8-flash', model: 'qwen3.8-flash', provider: 'alpha', authorized: true,
        maxContextSize: 256000, supportsThinking: true, supportsVision: true }]);
    const row = page.locator('.set-model-row[data-model="qwen3.8-flash"]');
    const before = await row.boundingBox();
    // 探测结果为空时不再预留宽度：模型名、徽章、副标题各占一行
    expect(before.height).toBeLessThan(90);
    const titleHeight = await row.locator('.set-model-title').evaluate(el => el.getBoundingClientRect().height);
    expect(titleHeight).toBeLessThan(30);
    const [name, tags] = await Promise.all([row.locator('.set-model-name').boundingBox(), row.locator('.set-model-tags').boundingBox()]);
    expect(Math.abs((name.y + name.height / 2) - (tags.y + tags.height / 2))).toBeLessThan(4);
    // 探测结果很长时也只截断自己，不把模型名挤成竖排
    await page.evaluate(() => {
        const probe = document.querySelector('.set-model-row[data-model="qwen3.8-flash"] .set-probe');
        probe.textContent = '连通正常 · 1284ms · 适配配置检查通过且返回了很长的说明文案';
    });
    const after = await row.boundingBox();
    expect(after.height).toBeLessThan(90);
    const wrapped = await row.locator('.set-model-title').evaluate(el => el.getBoundingClientRect().height);
    expect(wrapped).toBeLessThan(30);
});
