const test = require('node:test');
const assert = require('node:assert/strict');
const { BootTransition } = require('../../main/boot-transition');

test('startup navigation waits for the current animation and accepts early completion', async () => {
    const transition = new BootTransition();
    const id = transition.begin();
    let navigable = false;
    const pending = transition.wait(id).then((result) => { navigable = result; });
    await Promise.resolve();
    assert.equal(navigable, false);
    assert.equal(transition.complete('stale'), false);
    assert.equal(transition.complete(id), true);
    await pending;
    assert.equal(navigable, true);
    const next = transition.begin();
    transition.complete(next);
    assert.equal(await transition.wait(next), true);
    transition.cancel();
});

test('a failed or superseded startup cannot release the next startup', async () => {
    const transition = new BootTransition();
    const old = transition.begin();
    const pending = transition.wait(old);
    const next = transition.begin();
    assert.equal(await pending, false);
    assert.equal(transition.complete(old), false);
    assert.equal(await transition.wait(old), false);
    transition.complete(next);
    assert.equal(await transition.wait(next), true);
    transition.cancel();
});

test('missing renderer confirmation has a bounded fallback after backend readiness', async () => {
    let timeouts = 0;
    const transition = new BootTransition({ timeoutMs: 10, onTimeout: () => { timeouts++; } });
    const id = transition.begin();
    assert.equal(await transition.wait(id), true);
    assert.equal(timeouts, 1);
    transition.cancel();
});

test('closing the startup view cancels its pending navigation', async () => {
    const transition = new BootTransition();
    const id = transition.begin();
    const pending = transition.wait(id);
    transition.cancel();
    assert.equal(await pending, false);
    assert.equal(transition.complete(id), false);
    assert.equal(transition.id, null);
});
