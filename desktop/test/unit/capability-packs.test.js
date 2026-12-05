const test = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const vm = require('node:vm');

const source = fs.readFileSync(path.join(__dirname, '../../renderer/js/core/api.js'), 'utf8');
const context = { window: { Desk: { bus: { emit() {} } } } };
vm.runInNewContext(source, context, { filename: 'api.js' });
const { sessionPackBindings, syncSessionPackBindings, togglePackBinding, resolveThinkingPreference } = context.window.Desk.capabilityPackUtils;

const plain = (value) => JSON.parse(JSON.stringify(value));
const pack = (id, extra = {}) => ({ id, version: '1.0.0', contentHash: `hash-${id}`, ...extra });

test('manual thinking wins over a compatible pack suggestion and marks its source', () => {
    const value = resolveThinkingPreference(
        { enabled: true, level: 'low' },
        { enabled: true, level: 'high', source: '深度研究' },
        { thinkingEnabled: true, thinkingLevel: 'medium' }, ['low', 'medium', 'high'], true);
    assert.deepEqual(plain(value), { level: 'low', enabled: true, source: 'manual', packSource: '深度研究' });
});

test('compatible pack preselection is used only when there is no manual choice', () => {
    const value = resolveThinkingPreference(null,
        { enabled: true, level: 'high', source: '研究包' },
        { thinkingEnabled: false, thinkingLevel: 'low' }, ['low', 'high'], true);
    assert.equal(value.level, 'high');
    assert.equal(value.enabled, true);
    assert.equal(value.source, 'pack');
    assert.equal(value.packSource, '研究包');
});

test('unsupported pack levels fall back to the global default without inventing a selection', () => {
    const value = resolveThinkingPreference(null,
        { enabled: true, level: 'xhigh', source: '研究包' },
        { thinkingEnabled: true, thinkingLevel: 'medium' }, ['low', 'medium'], true);
    assert.deepEqual(plain(value), { level: 'medium', enabled: true, source: 'default', packSource: '' });
    assert.equal(resolveThinkingPreference(null, { level: 'high' }, {}, [], true), null);
});

test('mandatory thinking cannot be disabled by a pack or manual choice', () => {
    const value = resolveThinkingPreference(null, { enabled: false, level: 'low' },
        { thinkingEnabled: false, thinkingLevel: 'low' }, ['low'], false);
    assert.equal(value.enabled, true);
});

test('pack selection enforces the three-pack limit and preserves snapshot fields', () => {
    const initial = [pack('a'), pack('b'), pack('c')];
    const rejected = togglePackBinding(initial, pack('d'), true);
    assert.equal(rejected.ok, false);
    assert.equal(rejected.reason, 'limit');
    assert.equal(rejected.packs.length, 3);

    const enabled = togglePackBinding(initial.slice(0, 2), pack('c', { enabledBy: 'recommendation' }), true);
    assert.equal(enabled.ok, true);
    assert.deepEqual(plain(enabled.packs[2]), {
        id: 'c', version: '1.0.0', contentHash: 'hash-c', enabledBy: 'recommendation', enabledAt: enabled.packs[2].enabledAt,
    });
    assert.ok(!Number.isNaN(Date.parse(enabled.packs[2].enabledAt)));
    assert.equal(togglePackBinding(enabled.packs, pack('a'), false).packs.length, 2);
    assert.equal(togglePackBinding(enabled.packs, pack('d'), true).reason, 'limit');
});

test('selecting an existing pack does not duplicate it or replace its enabledAt', () => {
    const original = { ...pack('a', { enabledBy: 'user', enabledAt: '2026-01-01T00:00:00.000Z' }) };
    const result = togglePackBinding([original], { ...pack('a', { enabledBy: 'recommendation' }) }, true);
    assert.equal(result.packs.length, 1);
    assert.equal(result.packs[0].enabledAt, original.enabledAt);
    assert.equal(result.packs[0].enabledBy, 'recommendation');
});

test('session projection accepts raw metadata and synchronizes both local metadata shapes', () => {
    const session = { id: 'web:test', metadata: { title: '标题' }, server: { metadata: { title: '标题' } } };
    assert.equal(sessionPackBindings({ metadata: { capabilityPacks: [pack('a')] } }).length, 1);
    assert.equal(sessionPackBindings({ server: { metadata: { capabilityPacks: [pack('a')] } } }).length, 1);
    syncSessionPackBindings(session, [pack('a', { enabledAt: '2026-01-01T00:00:00.000Z' })]);
    assert.deepEqual(plain(session.capabilityPacks), plain(session.metadata.capabilityPacks));
    assert.deepEqual(plain(session.capabilityPacks), plain(session.server.metadata.capabilityPacks));
    assert.equal(session.metadata.title, '标题');
    session.capabilityPacks[0].id = 'changed';
    assert.equal(session.metadata.capabilityPacks[0].id, 'a', 'copies prevent one projection mutating another');
});
