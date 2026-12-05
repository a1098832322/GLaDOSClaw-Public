// UX-06 成员状态快照择新（app-teams.js 的 acceptMemberSnapshot / projectMemberStatus）
// 运行方式：node src/test/js/team-member-status-snapshot.test.js
//
// 同一成员的状态由侧栏轮询与团队详情分别拉取，响应到达顺序不保证。这里锁定：
//   1. 迟到的旧快照必须退回缓存字段并标 stale，不能把新状态盖回去；
//   2. 新快照照常生效（守卫不能把有效更新也挡掉）；
//   3. 后端不带 statusVersion 时无从比较，按最新处理且不冻结后续带版本的更新；
//   4. 缓存键含 teamId：同名 agent 在不同团队互不污染；
//   5. 投影返回的 member 视图与 mainLabel 同源，避免「圆点是新状态、文案是旧状态」。
'use strict';

const assert = require('assert');
const path = require('path');

// ---- 加载真实前端原型代码（仅取原型，不触发 DOM）----
global.GLaDOSConsole = function GLaDOSConsole() {};
global.document = {
    createElement: () => ({ className: '', innerHTML: '', style: {}, children: [], appendChild() {}, querySelector() { return null; }, querySelectorAll() { return []; } }),
    querySelector: () => null,
    getElementById: () => null,
};
global.window = {};
require(path.join(__dirname, '..', '..', 'main', 'resources', 'web', 'js', 'app-teams.js'));

const app = new GLaDOSConsole();

function member(overrides) {
    return Object.assign({
        id: 'writer', name: 'writer', status: 'idle', configValid: true,
        queueSize: 0, pendingCount: 0, statusVersion: 1, asOf: 1000
    }, overrides);
}

// ============================================================
// 1. 迟到的旧快照：退回缓存字段并标 stale
// ============================================================
{
    const fresh = app.acceptMemberSnapshot(
        member({ status: 'busy', queueSize: 3, statusVersion: 7, asOf: 2000 }), 'team-a');
    assert.strictEqual(fresh.stale, false, '首次收到的快照应被采纳');
    assert.strictEqual(fresh.member.status, 'busy');

    const late = app.acceptMemberSnapshot(
        member({ status: 'idle', queueSize: 0, statusVersion: 6, asOf: 1500 }), 'team-a');
    assert.strictEqual(late.stale, true, '版本更旧的快照必须被标记为陈旧');
    assert.strictEqual(late.member.status, 'busy', '陈旧快照不得覆盖已采纳的状态');
    assert.strictEqual(late.member.queueSize, 3, '队列深度同样要退回缓存值');
    assert.strictEqual(late.member.statusVersion, 7, '对外呈现的版本号应是已采纳的那个');
    assert.strictEqual(late.member.asOf, 2000, 'asOf 要跟着已采纳的快照走');
}

// ============================================================
// 2. 更新的快照：正常生效（守卫不能误伤）
// ============================================================
{
    const a = new GLaDOSConsole();
    a.acceptMemberSnapshot(member({ status: 'idle', statusVersion: 2 }), 'team-b');
    const newer = a.acceptMemberSnapshot(member({ status: 'busy', queueSize: 1, statusVersion: 3 }), 'team-b');
    assert.strictEqual(newer.stale, false, '更高的版本必须被采纳');
    assert.strictEqual(newer.member.status, 'busy');
    assert.strictEqual(newer.member.queueSize, 1);
}

// ============================================================
// 3. 缺 statusVersion：无从比较，不冻结后续更新
// ============================================================
{
    const a = new GLaDOSConsole();
    const unversioned = a.acceptMemberSnapshot(
        Object.assign(member({ status: 'busy' }), { statusVersion: undefined }), 'team-c');
    assert.strictEqual(unversioned.stale, false, '无版本信息时不能判为陈旧');

    // 无版本快照不得写入缓存，否则会把该成员冻结在旧值上。
    const versioned = a.acceptMemberSnapshot(member({ status: 'idle', statusVersion: 1 }), 'team-c');
    assert.strictEqual(versioned.stale, false, '无版本快照不应挡住带版本的有效更新');
    assert.strictEqual(versioned.member.status, 'idle');
}

// ============================================================
// 4. 缓存键含 teamId：不同团队互不污染
// ============================================================
{
    const a = new GLaDOSConsole();
    a.acceptMemberSnapshot(member({ status: 'busy', statusVersion: 9 }), 'team-x');
    // 同一 agent 在另一个团队里版本号更小，但那是另一份快照，不该被 team-x 的版本挡住。
    const other = a.acceptMemberSnapshot(member({ status: 'idle', statusVersion: 1 }), 'team-y');
    assert.strictEqual(other.stale, false, '不同团队的快照不得互相判定陈旧');
    assert.strictEqual(other.member.status, 'idle');
}

// ============================================================
// 5. 投影与视图同源：文案/队列/圆点不得各说各话
// ============================================================
{
    const a = new GLaDOSConsole();
    a.projectMemberStatus(member({ status: 'busy', queueSize: 2, statusVersion: 5 }), 'team-z');
    const proj = a.projectMemberStatus(
        member({ status: 'idle', queueSize: 0, statusVersion: 4, name: 'writer' }), 'team-z');

    assert.strictEqual(proj.stale, true);
    assert.strictEqual(proj.mainLabel, '忙碌', '主状态应取自已采纳的快照');
    assert.strictEqual(proj.tone, 'busy');
    assert.strictEqual(proj.queueCount, 2);
    assert.strictEqual(proj.member.status, 'busy', '渲染用的视图必须与投影同源');
    assert.strictEqual(proj.member.name, 'writer', '名称等非状态字段仍取本次响应');

    // 配置无效优先于一切状态（与既有规则一致）。
    const invalid = new GLaDOSConsole().projectMemberStatus(
        member({ configValid: false, status: 'busy', statusVersion: 1 }), 'team-z');
    assert.strictEqual(invalid.mainLabel, '配置无效');
    assert.strictEqual(invalid.tone, 'offline');
}

console.log('team-member-status-snapshot: all cases passed');
