const { test, expect } = require('@playwright/test');
const { installApiFixtures } = require('./support/console-api-fixtures');

const REASONING_MODEL = {
    name: 'reasoning-model', provider: 'openai', model: 'reasoning-model', authorized: true,
    supportsThinking: true, thinkingProtocol: 'reasoning_effort',
    thinkingLevels: ['low', 'medium', 'high'], thinkingDefaultLevel: 'medium'
};

test('模型页同时配置主对话强度，子代理开启后可以关闭并保存', async ({ page }) => {
    let config = {
        provider: 'openai', model: 'reasoning-model', visionModel: '', subagentModel: '',
        thinkingEnabled: true, thinkingLevel: 'high',
        subagentThinkingEnabled: null, subagentThinkingEnabledEffective: true,
        subagentThinkingLevel: '', subagentThinkingLevelEffective: 'high'
    };
    const updates = [];

    await installApiFixtures(page, {
        '/api/models': [REASONING_MODEL],
        '/api/config/model': async route => {
            if (route.request().method() === 'PUT') {
                const body = JSON.parse(route.request().postData() || '{}');
                updates.push(body);
                config = Object.assign({}, config, body, {
                    subagentThinkingEnabledEffective: body.subagentThinkingEnabled === true,
                    subagentThinkingLevelEffective: body.subagentThinkingLevel || ''
                });
            }
            await route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify(config) });
        }
    });

    await page.goto('/');
    await page.evaluate(() => { window.location.hash = '#models'; });
    await expect(page.locator('#modelSelect')).toHaveValue('reasoning-model');
    await expect(page.locator('#cfgThinkingLevel')).toHaveValue('high');
    await expect(page.locator('#cfgThinkingLevel option')).toHaveCount(3);

    const subagentToggle = page.locator('#cfgSubagentThinkingEnabled');
    await expect(subagentToggle).toBeChecked();
    await page.locator('#page-models .model-group').nth(1).locator('details > summary').click();
    await subagentToggle.locator('..').click();
    await expect(subagentToggle).not.toBeChecked();
    await page.locator('#saveModelBtn').click();

    await expect.poll(() => updates.length).toBe(1);
    expect(updates[0].thinkingEnabled).toBe(true);
    expect(updates[0].thinkingLevel).toBe('high');
    expect(updates[0].subagentThinkingEnabled).toBe(false);
    await expect(subagentToggle).not.toBeChecked();
});

test('能力列表未命中但开关已开启时，仍可关闭子代理思考', async ({ page }) => {
    let config = {
        provider: 'openai', model: 'plain-model', visionModel: '', subagentModel: '',
        thinkingEnabled: true, thinkingLevel: 'medium',
        subagentThinkingEnabled: null, subagentThinkingEnabledEffective: true,
        subagentThinkingLevel: '', subagentThinkingLevelEffective: 'medium'
    };
    let update;

    await installApiFixtures(page, {
        '/api/models': [{ name: 'plain-model', provider: 'openai', model: 'plain-model', authorized: true }],
        '/api/config/model': async route => {
            if (route.request().method() === 'PUT') {
                update = JSON.parse(route.request().postData() || '{}');
                config = Object.assign({}, config, update, {
                    subagentThinkingEnabledEffective: update.subagentThinkingEnabled === true
                });
            }
            await route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify(config) });
        }
    });

    await page.goto('/');
    await page.evaluate(() => { window.location.hash = '#models'; });
    const subagentToggle = page.locator('#cfgSubagentThinkingEnabled');
    await expect(subagentToggle).toBeChecked();
    await expect(subagentToggle).toBeEnabled();
    await page.locator('#page-models .model-group').nth(1).locator('details > summary').click();
    await subagentToggle.locator('..').click();
    await page.locator('#saveModelBtn').click();

    await expect.poll(() => update?.subagentThinkingEnabled).toBe(false);
    await expect(subagentToggle).not.toBeChecked();
});
