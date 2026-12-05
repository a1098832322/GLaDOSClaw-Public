const test = require('node:test');
const assert = require('node:assert/strict');
const { EventEmitter } = require('node:events');
const Module = require('node:module');

test('question notification respects preferences and focus, and opens its session', () => {
    const instances = [];
    class Notification extends EventEmitter {
        constructor(options) { super(); this.options = options; instances.push(this); }
        static isSupported() { return true; }
        show() { this.shown = true; }
    }
    const load = Module._load;
    let showNotification;
    try {
        Module._load = function (id, ...args) {
            return id === 'electron' ? { Notification, app: {} } : load.call(this, id, ...args);
        };
        ({ showNotification } = require('../../main/notify'));
    } finally { Module._load = load; }

    let enabled = true, focused = false, activated;
    const ctx = { prefs: { get: () => ({ notifications: { question: enabled } }) },
        isWindowFocused: () => focused, onActivate: (link) => { activated = link; } };
    const payload = { kind: 'question', title: 'AI 等待你的回答', deeplink: 'glados://session/web%3Amain' };
    enabled = false;
    assert.equal(showNotification(payload, ctx).reason, 'disabled');
    enabled = true; focused = true;
    assert.equal(showNotification(payload, ctx).reason, 'focused');
    focused = false;
    assert.equal(showNotification(payload, ctx).shown, true);
    assert.equal(instances.length, 1);
    assert.equal(instances[0].shown, true);
    instances[0].emit('click');
    assert.equal(activated.kind, 'session');
    assert.equal(activated.param, 'web:main');
});
