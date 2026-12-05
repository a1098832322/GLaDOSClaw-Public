const test = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const os = require('node:os');
const path = require('node:path');
const { EventEmitter } = require('node:events');
const { PetController } = require('../../main/pet/controller');

class FakeWindow extends EventEmitter {
    constructor() { super(); this.destroyed = false; this.webContents = { send() {}, setWindowOpenHandler() {} }; }
    isDestroyed() { return this.destroyed; }
    destroy() { this.destroyed = true; this.emit('closed'); }
    loadFile() { return Promise.resolve(); }
    showInactive() {}
    show() {}
    focus() {}
    getBounds() { return { x: 700, y: 600, width: 160, height: 176 }; }
}
function setup(t) {
    const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'pet-approval-'));
    t.after(() => fs.rmSync(dir, { recursive: true, force: true }));
    const auth = { username: 'alice', isLoggedIn: true, on() {} };
    const controller = new PetController({ app: { getPath: () => dir }, BrowserWindowClass: FakeWindow, auth, apiProxy: {}, userDataDir: dir,
        screenApi: { getDisplayNearestPoint: () => ({ workArea: { x: 0, y: 0, width: 1024, height: 768 } }) } });
    controller.petWindow = new FakeWindow();
    controller.store.saveBinding('alice', { sessionId: 'pet-alice' });
    controller.store.savePreferences({ desiredEnabled: true });
    return { controller, auth };
}
const item = (id, sessionKey = 'pet-alice') => ({ id, sessionKey, policyVersion: 'v1', command: 'ls', sessionScopeAllowed: false, turnScopeAllowed: false });

test('仅弹出桌宠会话审批，关闭后可重开，新审批再次提示', (t) => {
    const { controller } = setup(t);
    controller.updateApprovals({ approvals: [item('other', 'other')] }, 'pet-alice');
    assert.equal(controller.approvalWindow, null);
    controller.updateApprovals({ approvals: [item('a'), item('other', 'other')] }, 'pet-alice');
    assert.deepEqual(controller.approvals.map((a) => a.id), ['a']);
    controller.approvalWindow.destroy();
    controller.updateApprovals({ approvals: [item('a')] }, 'pet-alice');
    assert.equal(controller.approvalWindow, null);
    assert.equal(controller.openApproval().ok, true);
    controller.approvalWindow.destroy();
    controller.updateApprovals({ approvals: [item('a'), item('b')] }, 'pet-alice');
    assert.ok(controller.approvalWindow);
    controller.updateApprovals({ approvals: [] }, 'pet-alice');
    assert.equal(controller.approvalWindow, null);
});

test('审批前核验内容、权限和会话，只提交明确确认的请求', async (t) => {
    const { controller } = setup(t);
    let remote = item('a'); const posts = [];
    controller.updateApprovals({ approvals: [remote] }, 'pet-alice');
    controller.apiJson = async (url, method, body) => { if (method === 'POST') posts.push({ url, body }); else return { approvals: [remote] }; return {}; };
    controller.refreshSnapshot = async () => {};
    const request = { id: 'a', approved: true, scope: 'ONCE', policyVersion: 'v1' };
    assert.equal((await controller.resolveApproval({ ...request, id: 'other' })).ok, false);
    assert.equal((await controller.resolveApproval({ ...request, scope: 'SESSION' })).ok, false);
    remote = { ...remote, command: 'rm -rf /' };
    assert.equal((await controller.resolveApproval(request)).ok, false);
    assert.equal(posts.length, 0);
    assert.equal((await controller.resolveApproval(request)).ok, true);
    assert.deepEqual(posts, [{ url: '/api/security/approvals/a', body: { approved: true, scope: 'ONCE', policyVersion: 'v1' } }]);
});

test('账号切换使在途审批失效，后端异常保留等待状态', async (t) => {
    const { controller, auth } = setup(t);
    controller.updateApprovals({ approvals: [item('a')] }, 'pet-alice');
    let finish; let posts = 0;
    controller.apiJson = (_url, method) => method === 'POST' ? (++posts, Promise.resolve({})) : new Promise((resolve) => { finish = resolve; });
    const pending = controller.resolveApproval({ id: 'a', approved: true, scope: 'ONCE', policyVersion: 'v1' });
    assert.equal((await controller.resolveApproval({ id: 'a', approved: true, scope: 'ONCE', policyVersion: 'v1' })).error.code, 'BUSY');
    auth.username = 'bob'; await controller.onAccountChanged('bob');
    finish({ approvals: [item('a')] });
    assert.equal((await pending).ok, false);
    assert.equal(posts, 0); assert.equal(controller.approvalWindow, null); assert.deepEqual(controller.approvals, []);
});

test('轮询待审批时进入 waiting，审批接口暂时失败时保留审批', async (t) => {
    const { controller } = setup(t);
    controller.refreshHistory = async () => {};
    let fail = false;
    controller.apiJson = async (url) => {
        if (url === '/api/security/approvals') { if (fail) throw new Error('offline'); return { approvals: [item('a')] }; }
        return {};
    };
    await controller.refreshSnapshot();
    assert.equal(controller.snapshot.presentation, 'waiting');
    assert.equal(controller.snapshot.attentionKind, 'approval');
    fail = true; await controller.refreshSnapshot();
    assert.equal(controller.snapshot.presentation, 'waiting'); assert.equal(controller.approvals.length, 1);
});

test('审批处理完成后，较早启动的轮询不能恢复旧审批', async (t) => {
    const { controller } = setup(t);
    const approval = item('a');
    controller.updateApprovals({ approvals: [approval] }, 'pet-alice');
    controller.refreshHistory = async () => {};
    let finishStatus;
    controller.apiJson = async (url, method) => {
        if (method === 'POST') return {};
        if (url.startsWith('/api/chat/status')) return new Promise((resolve) => { finishStatus = resolve; });
        if (url === '/api/security/approvals') return { approvals: [approval] };
        return {};
    };
    const poll = controller.refreshSnapshot();
    assert.equal((await controller.resolveApproval({ id: 'a', approved: true, scope: 'ONCE', policyVersion: 'v1' })).ok, true);
    finishStatus({}); await poll;
    assert.equal(controller.approvals.length, 0);
    assert.equal(controller.approvalWindow, null);
});
