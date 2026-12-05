const { test, expect } = require('@playwright/test');
const { installApiFixtures } = require('./support/console-api-fixtures');

// 2.6.x 网络工具外部 API 接入 + AI 自动集成（§9 / §10.4 / §14 前端验收）。
// 覆盖：双配置卡、提供方切换后的动态字段/能力提示/第三方外发警告、
// 四步向导（证据、低置信度、警告、干跑脱敏、密钥、测试、启用），
// 以及页面级内网确认框（具体 host:port、模型外发提示、勾选后才可点、ONCE 重试）。
// 全部走 route mock，不启动 Java 后端；单进程运行，不能与共享 test-results 并发。

function searchProviderBrave(overrides = {}) {
    return Object.assign({
        id: 'brave',
        integrationId: null,
        displayName: 'Brave 搜索',
        category: 'SEARCH',
        builtin: true,
        configured: true,
        available: true,
        error: null,
        arguments: [{ name: 'query', type: 'string', required: true, description: '搜索查询' }],
        // 内置 Brave 由服务端持有密钥，页面不渲染密钥字段；切换到 DeepSeek 后才出现 apiKey。
        secretFields: [],
        capabilities: {
            supportsContent: false,
            supportsDate: false,
            maxCount: 10,
            querySyntax: {
                mode: 'PASS_THROUGH',
                operators: [{ op: 'site', usage: 'site:github.com', desc: '限定站点' }]
            }
        },
        defaultCount: 5
    }, overrides);
}

function searchProviderDeepSeek(overrides = {}) {
    return Object.assign({
        id: 'deepseek',
        integrationId: null,
        displayName: 'DeepSeek 搜索',
        category: 'SEARCH',
        builtin: false,
        configured: false,
        available: false,
        error: null,
        arguments: [{ name: 'query', type: 'string', required: true, description: '搜索查询' }],
        secretFields: [{ name: 'apiKey', label: 'DeepSeek API Key', configured: false }],
        capabilities: {
            supportsContent: true,
            supportsDate: true,
            maxCount: 50,
            querySyntax: {
                mode: 'PASS_THROUGH',
                operators: [
                    { op: 'site', usage: 'site:github.com', desc: '限定站点' },
                    { op: 'after', usage: 'after:2025-01-01', desc: '发布日期下限' }
                ]
            }
        },
        defaultCount: 5
    }, overrides);
}

function fetchProviderBuiltin(overrides = {}) {
    return Object.assign({
        id: 'builtin',
        integrationId: null,
        displayName: '内置（本地抓取）',
        category: 'FETCH',
        builtin: true,
        configured: true,
        available: true,
        error: null,
        arguments: [{ name: 'url', type: 'string', required: true, description: '目标 URL' }],
        secretFields: [],
        capabilities: { supportsContent: true, maxCount: 1 },
        defaultCount: 1
    }, overrides);
}

function fetchProviderDeepSeek(overrides = {}) {
    return Object.assign({
        id: 'deepseek',
        integrationId: 'deepseek-fetch',
        displayName: 'DeepSeek 抓取',
        category: 'FETCH',
        builtin: false,
        configured: true,
        available: true,
        error: null,
        arguments: [{ name: 'url', type: 'string', required: true, description: '目标 URL' }],
        secretFields: [{ name: 'apiKey', label: 'DeepSeek API Key', configured: false }],
        capabilities: { supportsContent: true },
        defaultCount: 1
    }, overrides);
}

function statePayload(overrides = {}) {
    return Object.assign({
        search: {
            provider: 'brave',
            effectiveProvider: 'brave',
            available: true,
            error: null,
            maxResults: 5,
            apiKeyConfigured: true
        },
        fetch: {
            provider: 'builtin',
            effectiveProvider: 'builtin',
            available: true,
            error: null,
            allowOnlyPublicUrls: true
        },
        providers: {
            search: [
                { id: 'none', displayName: '无（关闭搜索）' },
                searchProviderBrave(),
                searchProviderDeepSeek()
            ],
            fetch: [fetchProviderBuiltin(), fetchProviderDeepSeek()]
        },
        integrations: [{
            id: 'my-api',
            displayName: '我的搜索',
            category: 'SEARCH',
            version: 1,
            builtin: false,
            activeSearch: false,
            activeFetch: false,
            requiresPrivateConfirmation: false,
            secretsConfigured: true,
            provenance: { source: 'AI_ANALYZED', confidence: 0.9, warnings: [] }
        }],
        privateNetwork: {
            enabled: true,
            hosts: ['192.168.1.50:8080'],
            cidrs: ['10.0.2.0/24'],
            allowResponseToExternalModel: true
        },
        warnings: []
    }, overrides);
}

function descriptorFixture(overrides = {}) {
    return Object.assign({
        id: 'deepseek-search',
        displayName: 'DeepSeek 搜索',
        category: 'SEARCH',
        version: 1,
        request: {
            method: 'POST',
            baseUrl: 'https://api.deepseek.com',
            path: '/v1/tools/search',
            headers: {
                Authorization: 'Bearer {secret.apiKey}',
                'Content-Type': 'application/json'
            },
            body: { query: '{arg.query}', count: '{arg.count}' },
            timeoutMs: 15000
        },
        arguments: [
            { name: 'query', type: 'string', required: true, description: '搜索查询' },
            { name: 'count', type: 'integer', required: false, default: 5, minimum: 1, maximum: 50 }
        ],
        response: {
            resultsPath: '$.results',
            fields: { title: '$.title', url: '$.url', snippet: '$.snippet' }
        },
        secrets: ['apiKey'],
        capabilities: {
            supportsContent: false,
            maxCount: 50,
            querySyntax: { mode: 'PASS_THROUGH', operators: [] }
        },
        provenance: {
            source: 'AI_ANALYZED',
            confidence: 0.5,
            warnings: ['未在文档中找到重试策略，已使用默认值']
        }
    }, overrides);
}

function imageDescriptorFixture(overrides = {}) {
    return Object.assign({
        id: 'my-image',
        displayName: '我的生图',
        category: 'IMAGE',
        version: 1,
        request: {
            method: 'POST',
            baseUrl: 'https://api.example.com',
            path: '/v1/images',
            headers: { 'Content-Type': 'application/json' },
            body: { prompt: '{arg.prompt}' },
            timeoutMs: 15000
        },
        arguments: [
            { name: 'prompt', type: 'string', required: true, description: '生图描述' }
        ],
        response: {
            fields: { image: '$.data.image', status: '$.data.status' }
        },
        secrets: [],
        provenance: { source: 'AI_ANALYZED', confidence: 0.9, warnings: [] }
    }, overrides);
}

function imageAnalyzePayload(overrides = {}) {
    return Object.assign({
        ok: true,
        descriptor: imageDescriptorFixture(),
        confidence: 0.9,
        evidence: {},
        fieldConfidence: {},
        warnings: [],
        docTruncated: false,
        docLength: 800,
        model: 'deepseek-chat',
        provider: 'deepseek'
    }, overrides);
}

function analyzePayload(overrides = {}) {
    return Object.assign({
        ok: true,
        descriptor: descriptorFixture(),
        confidence: 0.5,
        evidence: {
            'request.baseUrl': 'Search POST https://api.deepseek.com/v1/tools/search',
            'request.path': '/v1/tools/search',
            'arguments.query': 'query 参数用于搜索关键词',
            'response.fields.title': 'title 字段来自 $.title'
        },
        fieldConfidence: {
            'request.baseUrl': 0.92,
            'arguments.query': 0.7,
            'response.fields.title': 0.55
        },
        warnings: ['authority 字段 -1 表示未知，映射时需保留 null 语义'],
        docTruncated: false,
        docLength: 1234,
        model: 'deepseek-chat',
        provider: 'deepseek'
    }, overrides);
}

function dryRunPayload(overrides = {}) {
    return Object.assign({
        ok: true,
        request: {
            method: 'POST',
            url: 'https://api.deepseek.com/v1/tools/search',
            headers: {
                Authorization: 'Bearer ***',
                'Content-Type': 'application/json'
            },
            body: { query: 'GLaDOS', count: 2 },
            bodyIsJson: true,
            warnings: ['未填写密钥 apiKey，预览中以 *** 代替']
        },
        pollRequest: null,
        warnings: []
    }, overrides);
}

function searchTestPayload(overrides = {}) {
    return Object.assign({
        ok: true,
        kind: 'SEARCH',
        providerId: 'deepseek-search',
        count: 2,
        results: [
            { title: 'GLaDOS 官方文档', url: 'https://example.com/glados', snippet: 'GLaDOS 是一个实验性 AI 助手。' },
            { title: 'GLaDOS 介绍', url: 'https://example.com/about', snippet: '更多介绍。' }
        ]
    }, overrides);
}

function privateConflictFixture() {
    return {
        error: '内网地址需要确认',
        requiresPrivateConfirmation: true,
        privateAddress: {
            host: '192.168.1.5',
            port: 8080,
            hostPort: '192.168.1.5:8080',
            type: 'PRIVATE',
            displayAddress: '192.168.1.5:8080',
            detail: '局域网地址',
            descriptorId: 'deepseek-search',
            aiGenerated: true
        },
        model: {
            name: 'deepseek-chat',
            provider: 'deepseek',
            external: true,
            note: '当前主对话模型为「deepseek-chat」（外部服务）→ 内网返回的数据将被发送到该服务商'
        }
    };
}

async function openWebToolsPage(page, overrides = {}) {
    await installApiFixtures(page, Object.assign({
        '/api/web-tools': statePayload()
    }, overrides));
    await page.goto('/#web-tools');
    await expect.poll(() => page.evaluate(() =>
        Boolean(window.app && typeof window.app.loadWebToolsPage === 'function')),
        { timeout: 10_000 }).toBe(true);
    await expect(page.locator('#page-web-tools')).toBeVisible();
    await expect(page.locator('#wtSearchProvider')).toHaveValue('brave');
}

async function routeAnalyze(page, payload = analyzePayload()) {
    await page.route('**/api/web-tools/analyze', route => route.fulfill({
        status: 200,
        contentType: 'application/json',
        body: JSON.stringify(payload)
    }));
}

async function routeDryRun(page, payload = dryRunPayload()) {
    await page.route('**/api/web-tools/dry-run', route => route.fulfill({
        status: 200,
        contentType: 'application/json',
        body: JSON.stringify(payload)
    }));
}

async function advanceWizardToStep3(page) {
    await page.locator('#wtWizardOpenBtn').click();
    await expect(page.locator('#wtWizardSection')).toBeVisible();
    await page.fill('#wtDocUrl', 'https://api-docs.deepseek.com/zh-cn/guides/search');
    await routeAnalyze(page);
    await page.locator('#wtAnalyzeBtn').click();
    await expect(page.locator('#wtWizardStep2')).toBeVisible();
    await routeDryRun(page);
    await page.locator('#wtStep2NextBtn').click();
    await expect(page.locator('#wtWizardStep3')).toBeVisible();
    await expect(page.locator('#wtWizardSecret_apiKey')).toBeVisible();
}

test('页面渲染搜索/抓取两张配置卡、提供方选项、已接入接口与内网地址', async ({ page }) => {
    await openWebToolsPage(page);

    await expect(page.locator('#wtSearchCard')).toBeVisible();
    await expect(page.locator('#wtFetchCard')).toBeVisible();

    const searchOptions = page.locator('#wtSearchProvider option');
    await expect(searchOptions).toHaveCount(3);
    await expect(page.locator('#wtSearchProvider')).toContainText('无（关闭搜索）');
    await expect(page.locator('#wtSearchProvider')).toContainText('Brave 搜索');
    await expect(page.locator('#wtSearchProvider')).toContainText('DeepSeek 搜索');

    const fetchOptions = page.locator('#wtFetchProvider option');
    await expect(fetchOptions).toHaveCount(2);
    await expect(page.locator('#wtFetchProvider')).toContainText('内置（本地抓取）');

    await expect(page.locator('#wtIntegrationsList')).toContainText('我的搜索');
    await expect(page.locator('#wtIntegrationsList')).toContainText('my-api');
    await expect(page.locator('#wtIntegrationsList')).toContainText('AI 分析');
    await expect(page.locator('#wtIntegrationsList')).toContainText('90%');

    await expect(page.locator('#wtPrivateHostsList')).toContainText('192.168.1.50:8080');
    await expect(page.locator('#wtPrivateCidrs')).toContainText('10.0.2.0/24');
});

test('切换搜索提供方到 DeepSeek 显示密钥字段与能力提示；抓取切到第三方显示外发警告', async ({ page }) => {
    await openWebToolsPage(page);

    await expect(page.locator('#wtSearchFields [data-wt-secret="apiKey"] input')).toHaveCount(0);
    await page.selectOption('#wtSearchProvider', 'deepseek');
    const secretInput = page.locator('#wtSearchFields [data-wt-secret="apiKey"] input');
    await expect(secretInput).toBeVisible();
    await expect(secretInput).toHaveAttribute('type', 'password');
    await expect(page.locator('#wtSearchFields [data-wt-secret="apiKey"]')).toContainText('未配置');
    await expect(page.locator('#wtSearchCapabilityHints')).toContainText('支持返回网页正文');
    await expect(page.locator('#wtSearchCapabilityHints')).toContainText('site:github.com');
    await expect(page.locator('#wtSearchCapabilityHints')).toContainText('after:2025-01-01');

    await expect(page.locator('#wtFetchThirdPartyWarning')).toBeHidden();
    await page.selectOption('#wtFetchProvider', 'deepseek');
    await expect(page.locator('#wtFetchThirdPartyWarning')).toBeVisible();
    await expect(page.locator('#wtFetchThirdPartyWarning')).toContainText('目标 URL 将发送给第三方服务');
    await expect(page.locator('#wtFetchFields [data-wt-secret="apiKey"] input')).toBeVisible();

    await page.selectOption('#wtFetchProvider', 'builtin');
    await expect(page.locator('#wtFetchThirdPartyWarning')).toBeHidden();
});

test('四步向导：证据/警告/低置信度可见，干跑脱敏，填写密钥测试后启用', async ({ page }) => {
    await openWebToolsPage(page);
    await page.locator('#wtWizardOpenBtn').click();
    await expect(page.locator('#wtWizardSection')).toBeVisible();
    await expect(page.locator('#wtWizardStep1')).toBeVisible();

    await page.fill('#wtDocUrl', 'https://api-docs.deepseek.com/zh-cn/guides/search');
    await routeAnalyze(page);
    await page.locator('#wtAnalyzeBtn').click();

    await expect(page.locator('#wtWizardStep2')).toBeVisible();
    await expect(page.locator('#wtWizardEvidence')).toContainText('request.baseUrl');
    await expect(page.locator('#wtWizardEvidence')).toContainText('Search POST https://api.deepseek.com/v1/tools/search');
    // WT-07：证据与字段级置信度也必须内联到摘要中的端点/参数/响应字段旁。
    await expect(page.locator('#wtWizardSummary')).toContainText('依据：');
    await expect(page.locator('#wtWizardSummary')).toContainText('query 参数用于搜索关键词');
    await expect(page.locator('#wtWizardSummary')).toContainText('title 字段来自 $.title');
    await expect(page.locator('#wtWizardSummary')).toContainText('字段置信度 92%');
    await expect(page.locator('#wtWizardSummary .wt-field-confidence.is-low')).toContainText('字段置信度 55%');
    await expect(page.locator('#wtWizardWarnings')).toContainText('authority 字段');
    await expect(page.locator('#wtWizardWarnings')).toBeVisible();
    await expect(page.locator('#wtWizardConfidence')).toContainText('请核对');
    await expect(page.locator('#wtWizardConfidence')).toHaveClass(/is-low/);
    await expect(page.locator('#wtDescriptorName')).toHaveValue('DeepSeek 搜索');
    await expect(page.locator('#wtDescriptorJson')).toHaveValue(/"deepseek-search"/);

    // 干跑预览：Authorization 必须已被服务端脱敏为 ***。
    await routeDryRun(page);
    await page.locator('#wtStep2DryRunBtn').click();
    await expect(page.locator('#wtStep2Preview')).toContainText('Bearer ***');
    await expect(page.locator('#wtStep2Preview')).toContainText('POST');
    await expect(page.locator('#wtStep2Preview')).toContainText('/v1/tools/search');

    await page.locator('#wtStep2NextBtn').click();
    await expect(page.locator('#wtWizardStep3')).toBeVisible();
    await expect(page.locator('#wtWizardSecret_apiKey')).toBeVisible();
    await page.fill('#wtWizardSecret_apiKey', 'sk-test-secret');
    await expect(page.locator('#wtStep3Preview')).toContainText('Bearer ***');
    await expect(page.locator('#wtStep3NextBtn')).toBeDisabled();

    await page.route('**/api/web-tools/test', route => route.fulfill({
        status: 200,
        contentType: 'application/json',
        body: JSON.stringify(searchTestPayload())
    }));
    await page.locator('#wtStep3TestBtn').click();
    await expect(page.locator('#wtStep3Result')).toContainText('返回 2 条结果');
    await expect(page.locator('#wtStep3NextBtn')).toBeEnabled();
    await page.locator('#wtStep3NextBtn').click();
    await expect(page.locator('#wtWizardStep4')).toBeVisible();
    await expect(page.locator('#wtStep4Summary')).toContainText('GLaDOS 官方文档');

    let enableBody = null;
    await page.route('**/api/web-tools/integrations/deepseek-search/enable', route => {
        enableBody = route.request().postDataJSON();
        return route.fulfill({
            status: 200,
            contentType: 'application/json',
            body: JSON.stringify(Object.assign({ ok: true }, statePayload()))
        });
    });
    await expect(page.locator('#wtEnableBtn')).toBeVisible();
    await page.locator('#wtEnableBtn').click();

    await expect.poll(() => enableBody).not.toBeNull();
    expect(enableBody.descriptor.id).toBe('deepseek-search');
    expect(enableBody.activate).toBe(true);
    expect(enableBody.aiGenerated).toBe(true);
    expect(enableBody.secrets).toEqual({ apiKey: 'sk-test-secret' });
    await expect(page.locator('.toast')).toContainText('接口已启用并保存');
    await expect(page.locator('#wtWizardSection')).toBeHidden();
});

test('四步向导：IMAGE 集成展示映射字段，保存时不激活默认模型', async ({ page }) => {
    await openWebToolsPage(page);
    await page.locator('#wtWizardOpenBtn').click();
    await expect(page.locator('#wtWizardSection')).toBeVisible();
    await page.selectOption('#wtWizardCategory', 'IMAGE');
    await page.fill('#wtDocUrl', 'https://api.example.com/docs/image');
    await routeAnalyze(page, imageAnalyzePayload());
    await page.locator('#wtAnalyzeBtn').click();
    await expect(page.locator('#wtWizardStep2')).toBeVisible();

    // “下一步”会先自动干跑一次，必须提供 /dry-run 夹具。
    await routeDryRun(page);
    await page.locator('#wtStep2NextBtn').click();
    await expect(page.locator('#wtWizardStep3')).toBeVisible();

    await page.route('**/api/web-tools/test', route => route.fulfill({
        status: 200,
        contentType: 'application/json',
        body: JSON.stringify({
            ok: true,
            kind: 'IMAGE',
            providerId: 'my-image',
            mappedCount: 2,
            mapped: { image: 'https://example.com/out.png', status: 'succeeded' }
        })
    }));
    await page.locator('#wtStep3TestBtn').click();
    await expect(page.locator('#wtStep3Result')).toContainText('已映射 2 个响应字段');
    await expect(page.locator('#wtStep3NextBtn')).toBeEnabled();
    await page.locator('#wtStep3NextBtn').click();
    await expect(page.locator('#wtWizardStep4')).toBeVisible();
    await expect(page.locator('#wtStep4Summary')).toContainText('out.png');
    await expect(page.locator('#wtStep4Summary')).toContainText('succeeded');
    await expect(page.locator('#wtStep4Summary')).toContainText('按 id 点名');
    await expect(page.locator('#wtStep4Summary')).toContainText('不会自动切换');

    let enableBody = null;
    await page.route('**/api/web-tools/integrations/my-image/enable', route => {
        enableBody = route.request().postDataJSON();
        return route.fulfill({
            status: 200,
            contentType: 'application/json',
            body: JSON.stringify(Object.assign({ ok: true }, statePayload()))
        });
    });
    await page.locator('#wtEnableBtn').click();

    await expect.poll(() => enableBody).not.toBeNull();
    expect(enableBody.descriptor.id).toBe('my-image');
    expect(enableBody.activate).toBe(false);
    await expect(page.locator('.toast')).toContainText('接口已保存');
    await expect(page.locator('#wtWizardSection')).toBeHidden();
});

test('内网确认：409 后展示具体 host:port 与模型提示，勾选后仅本次允许并带 ONCE 重试', async ({ page }) => {
    await openWebToolsPage(page);
    await advanceWizardToStep3(page);

    let testCalls = 0;
    let retryBody = null;
    await page.route('**/api/web-tools/test', route => {
        testCalls += 1;
        if (testCalls === 1) {
            return route.fulfill({
                status: 409,
                contentType: 'application/json',
                body: JSON.stringify(privateConflictFixture())
            });
        }
        retryBody = route.request().postDataJSON();
        return route.fulfill({
            status: 200,
            contentType: 'application/json',
            body: JSON.stringify(searchTestPayload())
        });
    });

    await page.locator('#wtStep3TestBtn').click();
    const modal = page.locator('#wtPrivateModal');
    await expect(modal).toBeVisible();
    await expect(page.locator('#wtPrivateDescriptorId')).toContainText('deepseek-search');
    await expect(page.locator('#wtPrivateAddress')).toHaveText('192.168.1.5:8080');
    await expect(page.locator('#wtPrivateAddressType')).toContainText('PRIVATE');
    await expect(page.locator('#wtPrivateAddressDetail')).toContainText('局域网地址');
    await expect(page.locator('#wtPrivateModelNote')).toContainText('deepseek-chat');
    await expect(page.locator('#wtPrivateModelNote')).toContainText('外部服务');
    await expect(page.locator('#wtPrivateAiNote')).toContainText('此地址由 AI 从文档中提取，非你手动输入');

    // 复选框未勾选前两个允许按钮必须禁用；文案不能是条件反射的「确定」。
    await expect(page.locator('#wtPrivateConfirmChecked')).not.toBeChecked();
    await expect(page.locator('#wtPrivateOnceBtn')).toBeDisabled();
    await expect(page.locator('#wtPrivateAlwaysBtn')).toBeDisabled();
    await expect(page.locator('#wtPrivateCancelBtn')).toHaveText('取消');
    await expect(page.locator('#wtPrivateOnceBtn')).toHaveText('仅本次允许');
    await expect(page.locator('#wtPrivateAlwaysBtn')).toHaveText('始终允许此地址');
    for (const id of ['wtPrivateCancelBtn', 'wtPrivateOnceBtn', 'wtPrivateAlwaysBtn']) {
        expect(await page.locator('#' + id).textContent()).not.toContain('确定');
    }

    await page.locator('#wtPrivateConfirmChecked').check();
    await expect(page.locator('#wtPrivateOnceBtn')).toBeEnabled();
    await expect(page.locator('#wtPrivateAlwaysBtn')).toBeEnabled();

    await page.locator('#wtPrivateOnceBtn').click();
    await expect(modal).toBeHidden();
    await expect.poll(() => retryBody).not.toBeNull();
    expect(retryBody.privateConfirmation).toBe('ONCE');
    expect(retryBody.provider).toBe('deepseek-search');
    await expect(page.locator('#wtStep3Result')).toContainText('测试成功');
    await expect(page.locator('#wtStep3NextBtn')).toBeEnabled();
    await page.locator('#wtStep3NextBtn').click();
    await expect(page.locator('#wtWizardStep4')).toBeVisible();
    await expect(page.locator('#wtEnableBtn')).toBeVisible();
});

test('§18 WT-07：analysisAvailable=false 时分析按钮禁用并展示不可用原因', async ({ page }) => {
    await openWebToolsPage(page, {
        '/api/web-tools': statePayload({
            analysisAvailable: false,
            analysisUnavailableReason: '未配置分析模型，暂不能自动分析文档'
        })
    });

    await page.locator('#wtWizardOpenBtn').click();
    await expect(page.locator('#wtWizardSection')).toBeVisible();

    const analyzeBtn = page.locator('#wtAnalyzeBtn');
    await expect(analyzeBtn).toBeDisabled();
    await expect(page.locator('#wtAnalysisUnavailable')).toBeVisible();
    await expect(page.locator('#wtAnalysisUnavailable')).toContainText('未配置分析模型，暂不能自动分析文档');
});

test('§18 WT-07：干跑同时展示主请求与轮询请求', async ({ page }) => {
    await openWebToolsPage(page);
    await page.locator('#wtWizardOpenBtn').click();
    await page.fill('#wtDocUrl', 'https://api-docs.example.com/async-image');
    await routeAnalyze(page);
    await page.locator('#wtAnalyzeBtn').click();
    await expect(page.locator('#wtWizardStep2')).toBeVisible();

    const pollUrl = 'https://api.example.com/v1/tasks/42';
    await routeDryRun(page, dryRunPayload({
        request: {
            method: 'POST',
            url: 'https://api.example.com/v1/images',
            headers: { Authorization: 'Bearer ***' },
            body: { prompt: 'GLaDOS' },
            warnings: []
        },
        pollRequest: {
            method: 'GET',
            url: pollUrl,
            headers: { Authorization: 'Bearer ***' },
            body: null,
            warnings: ['轮询间隔 2 秒']
        }
    }));
    await page.locator('#wtStep2DryRunBtn').click();

    const preview = page.locator('#wtStep2Preview');
    await expect(preview).toContainText('https://api.example.com/v1/images');
    await expect(preview).toContainText('轮询请求');
    await expect(preview).toContainText(pollUrl);
    const pollCard = preview.locator('.wt-dryrun-card').filter({ hasText: '轮询请求' });
    await expect(pollCard).toContainText('GET');
    await expect(pollCard).toContainText('轮询间隔 2 秒');
    await expect(preview.locator('.wt-dryrun-card')).toHaveCount(2);
});

test('§18 WT-11：网络工具内网确认弹层打开时所有快速指引层隐藏', async ({ page }) => {
    await openWebToolsPage(page);

    await page.evaluate(() => {
        document.getElementById('embeddedGuide').hidden = false;
        document.getElementById('pageGuide').hidden = false;
        document.getElementById('wtPrivateModal').hidden = false;
    });

    for (const id of ['embeddedGuide', 'pageGuide']) {
        await expect.poll(() => page.evaluate(guideId => ({
            hidden: document.getElementById(guideId).hidden,
            visibility: getComputedStyle(document.getElementById(guideId)).visibility
        }), id)).toEqual({ hidden: false, visibility: 'hidden' });
    }

    // 弹层关闭后指引恢复可见，确认选择器不会误伤日常页面。
    await page.evaluate(() => { document.getElementById('wtPrivateModal').hidden = true; });
    await expect.poll(() => page.evaluate(() =>
        getComputedStyle(document.getElementById('embeddedGuide')).visibility)).toBe('visible');
});
