const test = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const os = require('node:os');
const path = require('node:path');
const { PetController, resolveSevenZip, sevenZipCandidates, ensureExecutable, describeSpawnFailure, SEVENZIP_FALLBACK_HINT, SEVENZIP_NOT_EXECUTABLE_HINT } = require('../../main/pet/controller');
const { fixSevenZipMode } = require('../../scripts/fix-sevenzip-mode');

test('7za 的 asar 内路径会改写为 app.asar.unpacked 同级路径', () => {
    const reported = path.join('/app', 'Contents', 'Resources', 'app.asar', 'node_modules', '7zip-bin', 'mac', 'arm64', '7za');
    const got = sevenZipCandidates(reported);
    assert.equal(got[0], reported);
    assert.equal(got[1], path.join('/app', 'Contents', 'Resources', 'app.asar.unpacked', 'node_modules', '7zip-bin', 'mac', 'arm64', '7za'));
});

test('未打包时 path7za 本身就是真实文件，候选只有一个', () => {
    const dev = path.join('/repo', 'desktop', 'node_modules', '7zip-bin', 'mac', 'arm64', '7za');
    assert.deepEqual(sevenZipCandidates(dev), [dev]);
});

test('解析器拒绝仍位于 app.asar 内的路径，即使 fs 认为它存在', () => {
    // Electron 会补丁 fs：归档内路径 existsSync 返回 true，但 child_process 无法执行。
    const inside = path.join('/app', 'Resources', 'app.asar', 'node_modules', '7zip-bin', 'mac', 'arm64', '7za');
    const unpacked = path.join('/app', 'Resources', 'app.asar.unpacked', 'node_modules', '7zip-bin', 'mac', 'arm64', '7za');
    const resolved = resolveSevenZip({
        requireImpl: () => ({ path7za: inside }),
        exists: (p) => p === inside || p === unpacked,
        isExecutable: () => true,
        envPath: '/usr/bin',
        platform: 'darwin',
    });
    assert.equal(resolved, unpacked);
});

test('7zip-bin 缺失时回退探测系统 PATH 中的 7za', () => {
    const dir = '/opt/homebrew/bin';
    const resolved = resolveSevenZip({
        requireImpl: () => { throw new Error('Cannot find module 7zip-bin'); },
        exists: (p) => p === path.join(dir, '7za'),
        isExecutable: () => true,
        envPath: ['/usr/bin', dir].join(path.delimiter),
        platform: 'darwin',
    });
    assert.equal(resolved, path.join(dir, '7za'));
});

test('既无随包二进制也无系统 7z 时返回 null，而不是交给 spawn 抛 ENOENT', () => {
    const resolved = resolveSevenZip({
        requireImpl: () => { throw new Error('Cannot find module 7zip-bin'); },
        exists: () => false,
        envPath: '/usr/bin:/bin',
        platform: 'darwin',
    });
    assert.equal(resolved, null);
});

test('7za 存在但不可执行（npm 装出来是 0644）时不再当成可用组件', () => {
    const unpacked = path.join('/app', 'Resources', 'app.asar.unpacked', 'node_modules', '7zip-bin', 'mac', 'x64', '7za');
    const diagnostics = {};
    const resolved = resolveSevenZip({
        requireImpl: () => ({ path7za: unpacked }),
        exists: () => true,
        isExecutable: () => false,
        envPath: '/usr/bin',
        platform: 'darwin',
        diagnostics,
    });
    assert.equal(resolved, null);
    assert.equal(diagnostics.notExecutable, unpacked, '要能区分"没带组件"与"带了但没执行位"');
});

test('ensureExecutable 会补上 7za 缺失的执行位', () => {
    const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'glados-7za-mode-'));
    try {
        const file = path.join(dir, '7za');
        fs.writeFileSync(file, 'bin');
        fs.chmodSync(file, 0o644);
        assert.equal(ensureExecutable(file), true);
        assert.equal(fs.statSync(file).mode & 0o111, 0o111);
    } finally { fs.rmSync(dir, { recursive: true, force: true }); }
});

test('EACCES 被翻译成可照做的中文提示，而不是原始 spawn 报错', () => {
    const eacces = Object.assign(new Error('spawn /x/7za EACCES'), { code: 'EACCES' });
    const message = describeSpawnFailure(eacces);
    assert.equal(message, SEVENZIP_NOT_EXECUTABLE_HINT);
    assert.match(message, /执行权限/);
    assert.doesNotMatch(message, /spawn/);
    assert.equal(describeSpawnFailure(Object.assign(new Error('spawn 7za ENOENT'), { code: 'ENOENT' })), SEVENZIP_FALLBACK_HINT);
});

test('解压组件不可执行时，导入错误明确指向权限而不是笼统的"组件缺失"', { skip: process.platform === 'win32' }, async () => {
    const userDataDir = fs.mkdtempSync(path.join(os.tmpdir(), 'glados-pet-zip-eacces-'));
    try {
        const controller = new PetController({ app: { getPath: () => userDataDir }, auth: { username: '', isLoggedIn: false, on() {} }, apiProxy: {}, userDataDir });
        // 造一个真实形态的故障：文件在、但没有执行位（npm 装 7zip-bin 就是这个样子）
        const fakeBin = path.join(userDataDir, '7za');
        fs.writeFileSync(fakeBin, '#!/bin/sh\nexit 0\n');
        fs.chmodSync(fakeBin, 0o644);
        controller.resolveSevenZip = () => fakeBin;
        const fakeZip = path.join(userDataDir, 'skin.zip');
        fs.writeFileSync(fakeZip, 'not-a-real-zip');
        const result = await controller.importPackage(fakeZip, 'skin');
        assert.equal(result.ok, false);
        assert.equal(result.error.code, 'PACKAGE_INVALID');
        assert.match(result.error.message, /执行权限/);
        assert.doesNotMatch(result.error.message, /\bEACCES\b|\bspawn\b/);
    } finally { fs.rmSync(userDataDir, { recursive: true, force: true }); }
});

test('ZIP 导入在缺少解压组件时给出可理解的错误，而非 spawn 7z ENOENT', async () => {
    const userDataDir = fs.mkdtempSync(path.join(os.tmpdir(), 'glados-pet-zip-'));
    try {
        const controller = new PetController({ app: { getPath: () => userDataDir }, auth: { username: '', isLoggedIn: false, on() {} }, apiProxy: {}, userDataDir });
        controller.sevenZipOverride = null;
        const fakeZip = path.join(userDataDir, 'skin.zip');
        fs.writeFileSync(fakeZip, 'not-a-real-zip');
        const result = await controller.importPackage(fakeZip, 'skin');
        assert.equal(result.ok, false);
        assert.equal(result.error.code, 'PACKAGE_INVALID');
        assert.match(result.error.message, /解压组件/);
        assert.doesNotMatch(result.error.message, /ENOENT|spawn/);
    } finally { fs.rmSync(userDataDir, { recursive: true, force: true }); }
});

test('错误提示包含可执行的下一步（导入已展开目录）', () => {
    assert.match(SEVENZIP_FALLBACK_HINT, /已展开的皮肤目录/);
});

test('Windows ZIP 导入使用文件选择器，避免 openDirectory 禁用文件选择', async () => {
    const calls = [];
    const userDataDir = fs.mkdtempSync(path.join(os.tmpdir(), 'glados-pet-picker-'));
    try {
        const controller = new PetController({
            app: { getPath: () => userDataDir },
            auth: { username: '', isLoggedIn: false, on() {} },
            apiProxy: {}, userDataDir, platform: 'win32',
            dialogApi: { showOpenDialog: async (_owner, options) => {
                calls.push(options);
                return { canceled: true, filePaths: [] };
            } },
        });
        await controller.pickAndImport('skin', 'file');
        assert.deepEqual(calls[0], { properties: ['openFile'], filters: [{ name: '桌宠 ZIP 包', extensions: ['zip'] }] });
        await controller.pickAndImport('skin', 'directory');
        assert.deepEqual(calls[1], { properties: ['openDirectory'] });
    } finally { fs.rmSync(userDataDir, { recursive: true, force: true }); }
});

// 以下两条锁死打包契约：本次线上故障（spawn 7z ENOENT）的根因就是
// 7zip-bin 被放在 devDependencies 且没有 asarUnpack，导致打包版拿不到解压组件。
test('7zip-bin 必须是生产依赖，否则 electron-builder 不会打进安装包', () => {
    const pkg = require('../../package.json');
    assert.equal(pkg.dependencies['7zip-bin'], '^5.2.0');
    assert.equal(pkg.devDependencies['7zip-bin'], undefined);
});

test('electron-builder 必须把 7zip-bin 解包出 asar，否则原生二进制无法被 spawn', () => {
    const config = require('../../electron-builder.config.js');
    assert.equal(config.asar, true);
    const patterns = [].concat(config.asarUnpack || []);
    assert.ok(patterns.some((p) => String(p).includes('7zip-bin')), `asarUnpack 需包含 7zip-bin，实际为 ${JSON.stringify(patterns)}`);
});

// 第二条线上故障：npm 安装 7zip-bin 时把 7za 统一成 0644（npm 的 fmode 行为），
// 于是安装包里「文件在、但 spawn 报 EACCES」。它只影响没被手工 chmod 过的架构，
// 表现为"arm64 安装版能导入、x64 或换台机器打的包就报错"，极难复现，必须由流程兜住。
test('打包流程必须给 7za 补执行位，不能依赖本地手工 chmod', () => {
    const pkg = require('../../package.json');
    assert.match(String(pkg.scripts.postinstall || ''), /fix-sevenzip-mode/, 'npm install 后需修正开发树的 7za');
    const config = require('../../electron-builder.config.js');
    assert.equal(typeof config.afterPack, 'function', '安装包需在 afterPack 修正 app.asar.unpacked 内的 7za');
});

test('fixSevenZipMode 递归把 7za 补成可执行，Windows 不做改动', () => {
    const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'glados-7zip-fix-'));
    try {
        const bin = path.join(dir, 'mac', 'x64', '7za');
        fs.mkdirSync(path.dirname(bin), { recursive: true });
        fs.writeFileSync(bin, 'bin');
        fs.chmodSync(bin, 0o644);
        assert.deepEqual(fixSevenZipMode(dir, { platform: 'darwin' }), [bin]);
        assert.equal(fs.statSync(bin).mode & 0o111, 0o111);
        assert.deepEqual(fixSevenZipMode(dir, { platform: 'win32' }), []);
    } finally { fs.rmSync(dir, { recursive: true, force: true }); }
});
