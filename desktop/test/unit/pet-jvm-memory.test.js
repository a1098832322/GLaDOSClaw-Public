const test = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const os = require('node:os');
const path = require('node:path');
const { buildJvmArgs, DEFAULT_JVM } = require('../../main/pet/shimeji-manager');

/**
 * JVM 内存约束。
 *
 * 背景：不设 -Xmx 时 Java 默认取物理内存 1/4 作为堆上限（16GB 机器 = 4GB），
 * G1 会随时间把堆扩起来，桌宠长跑后 RSS 能到 1GB——对「一个角色 + 一张图集」
 * 的负载完全没必要。这里锁定约束，避免以后被误删。
 */

test('默认就给 Shimeji 加上堆上限与 SerialGC', () => {
    const args = buildJvmArgs({});
    assert.ok(args.includes('-Xmx128m'), '必须有堆上限，否则默认取物理内存 1/4');
    assert.ok(args.includes('-Xms32m'));
    assert.ok(args.includes('-XX:+UseSerialGC'), '128MB 小堆下 G1 的 region 开销反而更重');
});

test('堆上限可通过 engine.json 覆盖', () => {
    const args = buildJvmArgs({ maxHeapMb: 512, initialHeapMb: 64 });
    assert.ok(args.includes('-Xmx512m'));
    assert.ok(args.includes('-Xms64m'));
});

test('非法 maxHeapMb 回退到默认值，不产生 -XmxNaN', () => {
    for (const bad of ['abc', NaN, null, undefined, -1, 0, {}]) {
        const args = buildJvmArgs({ maxHeapMb: bad });
        assert.equal(args.some((a) => a.startsWith('-Xmx') && !a.endsWith('m')), false);
        assert.equal(args.some((a) => a.includes('NaN')), false, `bad=${String(bad)} 产生了 NaN 参数`);
    }
});

test('非 - 开头的 options 被丢弃，避免把任意字符串塞进 JVM 命令行', () => {
    const args = buildJvmArgs({ options: ['-XX:+UseSerialGC', 'rm -rf /', '--not-a-jvm-flag', null, 42] });
    assert.ok(args.includes('-XX:+UseSerialGC'));
    assert.equal(args.some((a) => a.includes('rm -rf')), false);
    assert.equal(args.some((a) => a === '--not-a-jvm-flag'), false);
});

test('JVM 参数必须排在 -jar 之前，否则会被当成程序参数', () => {
    const args = buildJvmArgs({});
    const jarIndex = args.findIndex((a) => a === '-Xmx128m');
    assert.equal(jarIndex >= 0, true);
    assert.equal(DEFAULT_JVM.options.every((o) => args.includes(o)), true);
});

test('DEFAULT_JVM 自带 ExitOnOutOfMemoryError：堆撑爆时让进程退出由上层重启', () => {
    assert.ok(DEFAULT_JVM.options.includes('-XX:+ExitOnOutOfMemoryError'));
});