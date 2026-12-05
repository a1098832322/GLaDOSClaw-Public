const test = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const os = require('node:os');
const path = require('node:path');
const { activityForEvent, actionSemantic } = require('../../main/pet/activity');
const { PetController } = require('../../main/pet/controller');
const { validateManifest } = require('../../main/pet/validator');

test('活动事件白名单和交互优先级', () => {
    assert.equal(activityForEvent('TOOL_START'), 'tool');
    assert.equal(activityForEvent('CONTENT'), 'responding');
    assert.equal(activityForEvent('constructor'), null);
    const snapshot = { presentation: 'running', activity: 'tool', attentionKind: null };
    assert.equal(actionSemantic(snapshot, false), 'tool');
    snapshot.attentionKind = 'approval';
    assert.equal(actionSemantic(snapshot, false), 'approval');
    assert.equal(actionSemantic(snapshot, true), 'dragged');
    snapshot.attentionKind = 'question';
    assert.equal(actionSemantic(snapshot, false), 'question');
});

test('动作包可以映射事件，停用后回退并保留用户选择', async (t) => {
    const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'pet-activity-'));
    t.after(() => fs.rmSync(dir, { recursive: true, force: true }));
    const c = new PetController({ app: { getPath: () => dir }, auth: { username: 'alice', isLoggedIn: true, on() {} }, apiProxy: {}, userDataDir: dir });
    const skin = c.activeRecords().skin;
    const pack = c.activeRecords().actionPacks[0];
    const action = c.runtimeSkin().actions[0];
    assert.ok(action);
    assert.equal(c.setOverrides({ skinId: skin.id, patch: { semanticMappings: { tool: action.key } } }).ok, true);
    assert.equal(c.runtimeSkin().manifest.mappings.tool, action.key);
    assert.equal(c.setOverrides({ skinId: skin.id, patch: { semanticMappings: { tool: 'missing' } } }).ok, false);
    c.setActionPackEnabled({ id: pack.id, version: pack.version, enabled: false });
    assert.notEqual(c.runtimeSkin().manifest.mappings.tool, action.key);
    assert.equal(c.store.override(skin.id).semanticMappings.tool, action.key);
    c.setActionPackEnabled({ id: pack.id, version: pack.version, enabled: true });
    assert.equal(c.runtimeSkin().manifest.mappings.tool, action.key);
    const manifest = structuredClone(skin.manifest); manifest.mappings.tool = 'running';
    assert.doesNotThrow(() => validateManifest(manifest, 'skin'));
});

test('独立流和会话状态均可驱动动作，不传播事件正文', async (t) => {
    const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'pet-events-'));
    t.after(() => fs.rmSync(dir, { recursive: true, force: true }));
    const c = new PetController({ app: { getPath: () => dir }, auth: { username: 'alice', isLoggedIn: true, on() {} }, userDataDir: dir,
        apiProxy: { request: async (sender) => { sender.send('api:chunk', { chunk: Buffer.from('data: {"type":"TOOL_START","content":"SECRET"}\n\ndata: [DONE]\n\n') }); return { ok: true }; } } });
    c.request = { apiId: 'r', content: '' }; c.snapshot.presentation = 'running';
    await c.stream('r', '/api/chat/stream', {});
    assert.equal(c.state().snapshot.actionSemantic, 'tool');
    assert.equal(JSON.stringify(c.state().snapshot).includes('SECRET'), false);
    c.request = null; c.store.saveBinding('alice', { sessionId: 'pet-a' }); c.store.savePreferences({ desiredEnabled: true });
    c.refreshHistory = async () => {};
    c.apiJson = async (url) => url.startsWith('/api/chat/status') ? { running: true, petActivity: 'collaborating' } : {};
    await c.refreshSnapshot();
    assert.equal(c.state().snapshot.actionSemantic, 'collaborating');
});
