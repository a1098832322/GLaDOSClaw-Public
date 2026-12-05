const { test, expect } = require('@playwright/test');
const { installApiFixtures } = require('./support/console-api-fixtures');

/**
 * 生图模型配置向导：生命周期状态 + 参数声明 + 分级自检（通用生图架构 Phase 4）。
 *
 * 覆盖四条验收口径：
 * - 「保存 ≠ 启用」：状态只在用户真的改过时才发送；未自检就要启用必须走 force；
 * - 静态干跑零外网：一个请求都不发，并如实显示"未发出网络请求"；
 * - 探测/真实生成必须先确认：确认条就地渲染（不从编辑弹窗里调 customConfirm，
 *   那会复用同一个 #modal 容器把正在编辑的表单抹掉），确认后才发第二段；
 * - 费用未知 ≠ 0：未配置单价时显式提示"无法预估"，绝不显示 ¥0。
 *
 * 后端契约（照抄，不改后端）：
 * - GET /api/models 回显 status（有效状态）/ statusExplicit / selfCheckPassed / lastSelfCheck
 *   与 imageParameterSchema(Source)；旧配置无 status 时缺省即 enabled；
 * - POST /api/models/{name}/self-check，body {mode: static|connectivity|minimal, confirm, confirmToken}；
 *   connectivity 云端第一段返回 category=CONFIRM_REQUIRED（networkSent=false）；
 *   minimal 第一段只返回计划预览（configName/model/providerHost/operation/cost/costUnknown/confirmToken），
 *   带 confirmToken 的第二段才真的出图；
 * - PUT /api/models/{name}：status 缺失 = 保持现状；imageParameterSchema 缺失 = 保持现状、
 *   显式 null = 清除回派生。
 */

const SCHEMA_VERSION_1 = {
    schema_version: 1,
    protocol: 'openai_images',
    capabilities: {
        tasks: ['t2i'],
        mask_edit: false,
        batch_count: { min: 1, max: 4 },
        reference_images: { min: 0, max: 0 },
        output_formats: ['png'],
        evidence: 'tested',
        source: 'Phase 0 矩阵 / AdapterContractTest'
    },
    parameters: {
        prompt: { name: 'prompt', type: 'string', supported: true, required: true },
        n: { name: 'n', type: 'integer', supported: true, min: 1, max: 4 },
        steps: { name: 'steps', type: 'integer', supported: false, errorMessage: 'OpenAI 兼容协议不接受 steps' }
    }
};

/** 派生 Schema：后端对未显式声明的图像模型就会回显这个（标记 DERIVED，不是厂商事实）。 */
function derivedSchema() {
    return {
        schema_version: 1,
        protocol: 'openai_images',
        capabilities: {
            tasks: ['t2i'], mask_edit: false,
            batch_count: { min: 1, max: 4 }, reference_images: { min: 0, max: 0 },
            output_formats: ['png'], evidence: 'derived', source: '按旧字段派生'
        },
        parameters: {
            prompt: { name: 'prompt', type: 'string', supported: true, required: true },
            n: { name: 'n', type: 'integer', supported: true, min: 1, max: 4 }
        }
    };
}

/** 夹具：四种生命周期状态各一条，缺省那条刻意不带 status（旧配置形态）。 */
function buildModels() {
    return [
        {
            name: 'legacy-image', provider: 'openai', model: 'gpt-image-1', authorized: true,
            type: 'image', imageCapabilities: ['t2i'], imageProtocol: 'openai_images', costPerImage: 0.04,
            status: 'enabled', statusExplicit: false, selfCheckPassed: false,
            imageParameterSchema: derivedSchema(), imageParameterSchemaSource: 'derived'
        },
        {
            name: 'draft-image', provider: 'openai', model: 'gpt-image-2', authorized: true,
            type: 'image', imageCapabilities: ['t2i'], imageProtocol: 'openai_images', costPerImage: 0.04,
            status: 'draft', statusExplicit: true, selfCheckPassed: false,
            imageParameterSchema: derivedSchema(), imageParameterSchemaSource: 'derived'
        },
        {
            name: 'ready-image', provider: 'openai', model: 'gpt-image-3', authorized: true,
            type: 'image', imageCapabilities: ['t2i', 'i2i'], imageProtocol: 'openai_images', costPerImage: 0.04,
            status: 'enabled', statusExplicit: true, selfCheckPassed: true,
            lastSelfCheck: {
                at: '2026-10-14T02:00:00Z', mode: 'static', ok: true, category: 'OK', actor: 'admin'
            },
            imageParameterSchema: derivedSchema(), imageParameterSchemaSource: 'derived'
        },
        {
            name: 'stopped-image', provider: 'openai', model: 'gpt-image-4', authorized: true,
            type: 'image', imageCapabilities: ['t2i'], imageProtocol: 'openai_images', costPerImage: 0.04,
            status: 'disabled', statusExplicit: true, selfCheckPassed: false,
            imageParameterSchema: derivedSchema(), imageParameterSchemaSource: 'derived'
        }
    ];
}

const PROVIDERS = [
    { name: 'openai', displayName: 'OpenAI', authorized: true, apiBase: 'https://api.openai.com/v1' }
];

const FIXTURES = {
    '/api/providers': PROVIDERS,
    '/api/models': buildModels(),
    '/api/config/model': { provider: 'openai', model: 'gpt-image-1', visionModel: '' }
};

async function bootModelsPage(page, overrides = {}) {
    await installApiFixtures(page, Object.assign({}, FIXTURES, overrides));
    await page.goto('/');
    await page.evaluate(() => { window.location.hash = '#model-management'; });
    await expect(page.locator('#modelsMgmtTableBody')).toBeVisible();
    await page.locator('#modelTabImage').click();
    await expect(page.locator('#modelsImageTableBody')).toBeVisible();
}

/** 记录模型写请求（POST/PUT）与请求体。 */
async function recordModelWrites(page) {
    const writes = [];
    await page.route(/\/api\/models(\/|\?|$)/, async route => {
        const method = route.request().method();
        if (method !== 'GET') {
            writes.push({
                method,
                url: new URL(route.request().url()).pathname,
                body: route.request().postDataJSON()
            });
        }
        return route.fallback();
    });
    return writes;
}

async function openImageModelEdit(page, modelName) {
    await page.locator('#modelsImageTableBody tr', { hasText: modelName })
        .locator('button', { hasText: '编辑' }).click();
    await expect(page.locator('#modal')).toHaveClass(/active/);
}

test.describe('生图模型配置向导：状态 / 声明 / 分级自检（Phase 4）', () => {

    test('a. 生命周期徽章：四种状态各自可辨，缺省即已启用且标注"未显式配置"', async ({ page }) => {
        await bootModelsPage(page);
        const row = name => page.locator('#modelsImageTableBody tr', { hasText: name });

        await expect(row('legacy-image').locator('.model-status-badge')).toHaveText('已启用');
        await expect(row('draft-image').locator('.model-status-badge')).toHaveText('草稿');
        await expect(row('ready-image').locator('.model-status-badge')).toHaveText('已启用');
        await expect(row('stopped-image').locator('.model-status-badge')).toHaveText('已停用');

        // 语义写进 title：谁参与自动选型、谁只能点名用，一眼可查
        await expect(row('draft-image').locator('.model-status-badge'))
            .toHaveAttribute('title', /不参与自动选型/);
        await expect(row('legacy-image').locator('.model-status-badge'))
            .toHaveAttribute('title', /未显式配置状态/);
        // 启用着却从未自检：标出来，但不额外弹窗打扰
        await expect(row('legacy-image').locator('.model-status-badge.model-status-warn')).toHaveCount(1);
        await expect(row('ready-image').locator('.model-status-warn')).toHaveCount(0);
        // 徽章与"授权"徽章同格纵向堆叠（col-status 只有 100px）
        await expect(row('legacy-image').locator('.col-status .badge')).toHaveCount(2);
    });

    test('b. 草稿模型改为启用：出现强制确认勾选，勾选后请求带 force', async ({ page }) => {
        await bootModelsPage(page);
        const writes = await recordModelWrites(page);
        await openImageModelEdit(page, 'draft-image');

        await expect(page.locator('#modalEditModelStatus')).toHaveValue('draft');
        await expect(page.locator('#modalEditForceEnableWrap')).toBeHidden();
        await expect(page.locator('#modalEditModelStatusHint')).toContainText('只能被点名使用');

        await page.locator('#modalEditModelStatus').selectOption('enabled');
        await expect(page.locator('#modalEditForceEnableWrap')).toBeVisible();
        await expect(page.locator('#modalEditModelStatusHint')).toContainText('尚未通过自检');

        await page.locator('#modalEditForceEnable').check();
        await page.locator('#modalConfirm').click();
        await expect(page.locator('#modal')).not.toHaveClass(/active/);

        expect(writes).toHaveLength(1);
        expect(writes[0].method).toBe('PUT');
        expect(writes[0].body.status).toBe('enabled');
        expect(writes[0].body.force).toBe(true);
    });

    test('c. 只改描述：请求体不带 status / force / imageParameterSchema（旧行为零回归）', async ({ page }) => {
        await bootModelsPage(page);
        const writes = await recordModelWrites(page);
        await openImageModelEdit(page, 'ready-image');

        // 已自检通过且本来就在用：不要求强制确认，下拉停在当前值，面板如实回显上一次自检
        await expect(page.locator('#modalEditForceEnableWrap')).toBeHidden();
        await expect(page.locator('#modalEditSelfCheckResult')).toContainText('最近一次');
        await expect(page.locator('#modalEditSelfCheckResult')).toContainText('静态 通过');

        await page.locator('#modalEditDescription').fill('只改一句描述');
        await page.locator('#modalConfirm').click();
        await expect(page.locator('#modal')).not.toHaveClass(/active/);

        expect(writes).toHaveLength(1);
        const body = writes[0].body;
        expect(body.description).toBe('只改一句描述');
        expect('status' in body).toBe(false);
        expect('force' in body).toBe(false);
        expect('imageParameterSchema' in body).toBe(false);
    });

    test('d. 静态干跑：恰好一次请求、零外网、结果留在面板里且状态跟着服务端走', async ({ page }) => {
        const models = buildModels();
        const selfCheckRequests = [];
        await installApiFixtures(page, Object.assign({}, FIXTURES, {
            '/api/models': route => route.fulfill({
                status: 200, contentType: 'application/json', body: JSON.stringify(models)
            })
        }));
        await page.route('**/api/models/*/self-check', route => {
            const request = route.request();
            selfCheckRequests.push({ method: request.method(), body: request.postDataJSON() });
            // 自检通过：草稿被推进到"已验证"，列表随之刷新（徽章与下拉都必须跟着走）
            models[1].status = 'verified';
            models[1].selfCheckPassed = true;
            models[1].lastSelfCheck = {
                at: '2026-10-14T03:00:00Z', mode: 'static', ok: true, category: 'OK', actor: 'admin'
            };
            return route.fulfill({
                status: 200, contentType: 'application/json',
                body: JSON.stringify({
                    ok: true, mode: 'static', category: 'OK',
                    message: '静态干跑通过：已编译出将发送的请求（未发出任何网络请求）',
                    networkSent: false, confirmationRequired: false,
                    details: { preview: 'POST https://api.openai.com/v1/images/generations' }
                })
            });
        });
        await page.goto('/');
        await page.evaluate(() => { window.location.hash = '#model-management'; });
        await expect(page.locator('#modelsMgmtTableBody')).toBeVisible();
        await page.locator('#modelTabImage').click();

        await openImageModelEdit(page, 'draft-image');
        expect(selfCheckRequests).toHaveLength(0);

        await page.locator('#modalEditSelfCheckBlock [data-self-check-mode="static"]').click();
        await expect(page.locator('#modalEditSelfCheckResult')).toContainText('通过');
        await expect(page.locator('#modalEditSelfCheckResult')).toContainText('未发出网络请求');
        expect(selfCheckRequests).toHaveLength(1);
        expect(selfCheckRequests[0].method).toBe('POST');
        expect(selfCheckRequests[0].body).toEqual({ mode: 'static' });

        // 服务端把草稿推进到 verified：面板与列表徽章同步（否则用户看到的与实际保存的不一致）
        await expect(page.locator('#modalEditModelStatus')).toHaveValue('verified');
        await page.locator('#modalCancel').click();
        await expect(page.locator('#modelsImageTableBody tr', { hasText: 'draft-image' })
            .locator('.model-status-badge')).toHaveText('已验证');
    });

    test('e. 连通性探测：第一段只回来"需要确认"，取消不出网，确认后第二段带 confirm', async ({ page }) => {
        const selfCheckRequests = [];
        await installApiFixtures(page, FIXTURES);
        await page.route('**/api/models/*/self-check', route => {
            const body = route.request().postDataJSON() || {};
            selfCheckRequests.push(body);
            if (body.confirm === true) {
                return route.fulfill({
                    status: 200, contentType: 'application/json',
                    body: JSON.stringify({
                        ok: true, mode: 'connectivity', category: 'OK',
                        message: '连通性正常：服务可达且凭证被接受（未生成任何图片）',
                        networkSent: true, confirmationRequired: false, details: { httpStatus: 200 }
                    })
                });
            }
            return route.fulfill({
                status: 200, contentType: 'application/json',
                body: JSON.stringify({
                    ok: false, mode: 'connectivity', category: 'CONFIRM_REQUIRED',
                    message: '探测将向 https://api.openai.com/models 发送一次带鉴权的读取请求'
                        + '（不会生成图片，但部分厂商按请求计费）',
                    networkSent: false, confirmationRequired: true,
                    details: { endpoint: 'https://api.openai.com/models' }
                })
            });
        });
        await page.goto('/');
        await page.evaluate(() => { window.location.hash = '#model-management'; });
        await expect(page.locator('#modelsMgmtTableBody')).toBeVisible();
        await page.locator('#modelTabImage').click();
        await openImageModelEdit(page, 'legacy-image');

        await page.locator('#modalEditSelfCheckBlock [data-self-check-mode="connectivity"]').click();
        await expect(page.locator('#modalEditSelfCheckResult')).toContainText('需要你确认');
        await expect(page.locator('#modalEditSelfCheckResult')).toContainText('api.openai.com');
        expect(selfCheckRequests).toHaveLength(1);
        expect(selfCheckRequests[0]).toEqual({ mode: 'connectivity', confirm: false });

        // 取消：不发第二段，并且明确说明确实没出网
        await page.locator('#modalEditSelfCheckResult [data-self-check-abort]').click();
        await expect(page.locator('#modalEditSelfCheckResult')).toBeHidden();
        await expect(page.locator('#toastContainer')).toContainText('已取消连通性探测');
        expect(selfCheckRequests).toHaveLength(1);

        // 确认：编辑弹窗仍在（就地确认不会抹掉表单），第二段带上 confirm:true
        await expect(page.locator('#modalEditDescription')).toBeVisible();
        await page.locator('#modalEditSelfCheckBlock [data-self-check-mode="connectivity"]').click();
        await page.locator('#modalEditSelfCheckResult [data-self-check-confirm="connectivity"]').click();
        await expect(page.locator('#modalEditSelfCheckResult')).toContainText('已发出网络请求');
        expect(selfCheckRequests).toHaveLength(3);
        expect(selfCheckRequests[2]).toEqual({ mode: 'connectivity', confirm: true });
    });

    test('f. 最小真实生成：两段式，费用未知显式提示且绝不显示 ¥0', async ({ page }) => {
        const selfCheckRequests = [];
        await installApiFixtures(page, FIXTURES);
        await page.route('**/api/models/*/self-check', route => {
            const body = route.request().postDataJSON() || {};
            selfCheckRequests.push(body);
            if (body.confirmToken) {
                return route.fulfill({
                    status: 200, contentType: 'application/json',
                    body: JSON.stringify({
                        ok: true, mode: 'minimal', category: 'OK',
                        message: '最小真实生成通过：已完成一次真实出图并校验（图片未保存）',
                        networkSent: true, confirmationRequired: false, details: { persisted: false }
                    })
                });
            }
            return route.fulfill({
                status: 200, contentType: 'application/json',
                body: JSON.stringify({
                    model: 'gpt-image-4', configName: 'stopped-image', provider: 'openai',
                    providerHost: 'api.openai.com', operation: 'T2I', count: 1,
                    cost: { kind: 'UNKNOWN', amount: null, currency: null, display: '未知（该模型未配置单价）' },
                    costUnknown: true, parameters: '1:1 / n=1',
                    confirmToken: 'tok-abc', expiresInSeconds: 600
                })
            });
        });
        await page.goto('/');
        await page.evaluate(() => { window.location.hash = '#model-management'; });
        await expect(page.locator('#modelsMgmtTableBody')).toBeVisible();
        await page.locator('#modelTabImage').click();
        await openImageModelEdit(page, 'stopped-image');

        await page.locator('#modalEditSelfCheckBlock [data-self-check-mode="minimal"]').click();
        const confirmStrip = page.locator('#modalEditSelfCheckResult');
        await expect(confirmStrip).toContainText('需要你确认');
        await expect(confirmStrip).toContainText('stopped-image');
        await expect(confirmStrip).toContainText('api.openai.com');
        await expect(confirmStrip).toContainText('费用未知：该模型未配置单价，实际支出无法预估');
        await expect(confirmStrip).not.toContainText('¥0');
        await expect(confirmStrip.locator('.model-self-check-cost')).toHaveClass(/is-unknown/);
        // 只发了"取计划"这一段，一个生成请求都没发
        expect(selfCheckRequests).toHaveLength(1);
        expect(selfCheckRequests[0]).toEqual({ mode: 'minimal' });

        // 取消：同样不出网，并如实告知
        await confirmStrip.locator('[data-self-check-abort]').click();
        await expect(page.locator('#toastContainer')).toContainText('未发起任何生成请求');
        expect(selfCheckRequests).toHaveLength(1);

        // 确认：令牌原样带回，恰好一次
        await page.locator('#modalEditSelfCheckBlock [data-self-check-mode="minimal"]').click();
        await confirmStrip.locator('[data-self-check-confirm="minimal"]').click();
        await expect(confirmStrip).toContainText('已发出网络请求');
        expect(selfCheckRequests).toHaveLength(3);
        expect(selfCheckRequests[2]).toEqual({ mode: 'minimal', confirmToken: 'tok-abc' });
    });

    test('g. 参数声明：模板填充 → 显式声明随保存提交；清除 → 显式 null；协议不一致给出警告', async ({ page }) => {
        await installApiFixtures(page, Object.assign({}, FIXTURES, {
            '/api/models/image-schema/catalog': {
                templates: [{
                    id: 'openai-images', label: 'OpenAI 兼容 images', protocol: 'openai_images',
                    modelPrefix: '', source: 'Phase 0 矩阵 / AdapterContractTest', evidence: 'tested',
                    schema: SCHEMA_VERSION_1
                }]
            }
        }));
        await page.goto('/');
        await page.evaluate(() => { window.location.hash = '#model-management'; });
        await expect(page.locator('#modelsMgmtTableBody')).toBeVisible();
        await page.locator('#modelTabImage').click();
        const writes = await recordModelWrites(page);

        await openImageModelEdit(page, 'legacy-image');
        await expect(page.locator('#modalEditSchemaSummary')).toContainText('按旧字段派生');

        await page.locator('#modalEditSchemaFillTemplate').click();
        await expect(page.locator('#modalEditSchemaSummary')).toContainText('显式声明');
        await expect(page.locator('#modalEditSchemaSummary')).toContainText('已有测试覆盖');
        await expect(page.locator('#modalEditSchemaSummary')).toContainText('不支持：steps');
        await expect(page.locator('#modalEditSchemaMode')).toHaveValue('explicit');
        expect(JSON.parse(await page.locator('#modalEditSchemaJson').inputValue()).protocol).toBe('openai_images');

        // 切协议 → 声明与所选协议不一致必须显式警告（保存会被后端拒绝）
        await page.locator('#modalEditImageProtocol').selectOption('sd_webui');
        await expect(page.locator('#modalEditSchemaSummary')).toContainText('不一致');
        await page.locator('#modalEditImageProtocol').selectOption('openai_images');
        await expect(page.locator('#modalEditSchemaSummary')).not.toContainText('不一致');

        await page.locator('#modalConfirm').click();
        await expect(page.locator('#modal')).not.toHaveClass(/active/);
        expect(writes).toHaveLength(1);
        expect(writes[0].body.imageParameterSchema.protocol).toBe('openai_images');
        expect(writes[0].body.imageParameterSchema.parameters.prompt.required).toBe(true);

        // 清除显式声明：提交显式 null（后端据此回到派生，而不是"保持现状"）
        await openImageModelEdit(page, 'legacy-image');
        await page.locator('#modalEditSchemaClear').click();
        await expect(page.locator('#modalEditSchemaMode')).toHaveValue('clear');
        await page.locator('#modalConfirm').click();
        await expect(page.locator('#modal')).not.toHaveClass(/active/);
        expect(writes).toHaveLength(2);
        expect(writes[1].body.imageParameterSchema).toBeNull();
    });

    test('h. 新增模型：自检面板只给说明（未保存的模型没有可自检的对象）', async ({ page }) => {
        await bootModelsPage(page);
        await page.locator('#addModelMgmtBtn').click();
        await expect(page.locator('#modal')).toHaveClass(/active/);

        await expect(page.locator('#modalSelfCheckBlock')).toContainText('保存后可在「编辑」弹窗里对本模型做分级自检');
        await expect(page.locator('#modalSelfCheckBlock button')).toHaveCount(0);
        // 新增默认缺省启用（与旧前端一致）：下拉停在"已启用"且不勾强制
        await expect(page.locator('#modalModelStatus')).toHaveValue('enabled');
        await expect(page.locator('#modalForceEnableWrap')).toBeHidden();
        await expect(page.locator('#modalSchemaSummary')).toContainText('尚未声明');
    });

    for (const theme of [
        { id: 'light', appearance: { version: 2, colorScheme: 'light', minimalAppearance: false, luxuryLevel: 'standard' }, bodyClass: null },
        { id: 'dark', appearance: { version: 2, colorScheme: 'dark', minimalAppearance: false, luxuryLevel: 'standard' }, bodyClass: /dark-theme/ },
        { id: 'minimal', appearance: { version: 2, colorScheme: 'light', minimalAppearance: true, luxuryLevel: 'standard' }, bodyClass: /minimal-mode|low-power/ }
    ]) {
        for (const width of [1280, 1600]) {
            test(`i. ${theme.id} 主题 @${width}px：徽章/声明/自检面板可见且不撑破弹窗`, async ({ page }) => {
                await page.setViewportSize({ width, height: 900 });
                await page.addInitScript(value => {
                    localStorage.setItem('glados_appearance', JSON.stringify(value));
                }, theme.appearance);
                await bootModelsPage(page);
                if (theme.bodyClass) await expect(page.locator('body')).toHaveClass(theme.bodyClass);

                // 表格里的状态徽章在三种主题下都真实可见（不是被压成 0 高/透明）
                const badge = page.locator('#modelsImageTableBody tr', { hasText: 'draft-image' })
                    .locator('.model-status-badge');
                await expect(badge).toBeVisible();
                await expect(badge).toHaveText('草稿');
                const badgeBox = await badge.boundingBox();
                expect(badgeBox.width).toBeGreaterThan(20);
                expect(badgeBox.height).toBeGreaterThan(8);

                await openImageModelEdit(page, 'draft-image');
                await expect(page.locator('#modalEditSchemaSummary')).toBeVisible();
                await expect(page.locator('#modalEditSelfCheckBlock')).toBeVisible();
                // 弹窗内容不得横向溢出（新增的三块面板都在这条约束下）
                const overflow = await page.evaluate(() => {
                    const body = document.getElementById('modalBody');
                    return body.scrollWidth - body.clientWidth;
                });
                expect(overflow).toBeLessThanOrEqual(1);
            });
        }
    }
});
