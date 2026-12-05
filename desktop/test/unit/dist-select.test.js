const test = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const os = require('node:os');
const path = require('node:path');
const crypto = require('node:crypto');
const yaml = require('js-yaml');
const asar = require('@electron/asar');
const { execFileSync } = require('node:child_process');
const { targets, UPDATE_URL_PRESETS, defaultJrePath, validateJre, verifyManifest, verifyUnpacked } = require('../../scripts/dist-select');

function temp(t) {
    const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'glados-dist-test-'));
    t.after(() => fs.rmSync(dir, { recursive: true, force: true }));
    return dir;
}

test('JRE validation requires the selected operating system, architecture and Java 17', t => {
    const dir = temp(t);
    fs.mkdirSync(path.join(dir, 'bin'));
    fs.writeFileSync(path.join(dir, 'bin', 'java'), '');
    const release = path.join(dir, 'release');
    fs.writeFileSync(release, 'OS_NAME="Linux"\nOS_ARCH="x86_64"\nJAVA_VERSION="17.0.12"\n');
    assert.doesNotThrow(() => validateJre(dir, targets['4']));
    assert.throws(() => validateJre(dir, targets['5']), /JRE 与目标不匹配/);
    assert.throws(() => validateJre(dir, targets['1']), /JRE 与目标不匹配/);
    fs.writeFileSync(release, 'OS_NAME="Linux"\nOS_ARCH="x86_64"\nJAVA_VERSION="21.0.1"\n');
    assert.throws(() => validateJre(dir, targets['4']), /JRE 与目标不匹配/);
});

test('interactive packaging maps each target to its platform and architecture JRE directory', () => {
    assert.equal(path.basename(defaultJrePath(targets['1'])), 'win-x64');
    assert.equal(path.basename(defaultJrePath(targets['2'])), 'mac-arm64');
    assert.equal(path.basename(defaultJrePath(targets['3'])), 'mac-x64');
    assert.equal(path.basename(defaultJrePath(targets['4'])), 'linux-x64');
    assert.equal(path.basename(defaultJrePath(targets['5'])), 'linux-arm64');
    assert.deepEqual(UPDATE_URL_PRESETS.map(item => item.value), [
        'http://172.253.67.194/glados/',
        'https://wishes-blog.cn/shimeji/glados/',
    ]);
});

test('manifest validation checks version, artifact size, hash and blockmap', t => {
    const dir = temp(t);
    const file = Buffer.from('installer');
    const item = { url: 'GLaDOS%20Setup.exe', size: file.length, sha512: crypto.createHash('sha512').update(file).digest('base64'), blockMapSize: 3 };
    fs.writeFileSync(path.join(dir, 'GLaDOS Setup.exe'), file);
    fs.writeFileSync(path.join(dir, 'GLaDOS Setup.exe.blockmap'), 'map');
    fs.writeFileSync(path.join(dir, 'latest.yml'), yaml.dump({ version: '3.0.1', files: [item] }));
    assert.doesNotThrow(() => verifyManifest(dir, targets['1'], '3.0.1'));
    assert.throws(() => verifyManifest(dir, targets['1'], '3.0.2'), /版本或文件列表无效/);
    fs.writeFileSync(path.join(dir, 'GLaDOS Setup.exe'), 'tampered!');
    assert.throws(() => verifyManifest(dir, targets['1'], '3.0.1'), /SHA-512 不匹配/);
    fs.writeFileSync(path.join(dir, 'GLaDOS Setup.exe'), file);
    fs.rmSync(path.join(dir, 'GLaDOS Setup.exe.blockmap'));
    assert.throws(() => verifyManifest(dir, targets['1'], '3.0.1'), /差分文件缺失/);
});

test('Linux AppImage accepts an embedded blockmap without a sidecar file', t => {
    const dir = temp(t);
    const file = Buffer.alloc(Buffer.byteLength('appimage-with-embedded-blockmap') + 4);
    Buffer.from('appimage-with-embedded-blockmap').copy(file);
    file.writeUInt32BE(3, file.length - 4);
    const item = {
        url: 'GLaDOS.AppImage', size: file.length,
        sha512: crypto.createHash('sha512').update(file).digest('base64'), blockMapSize: 3,
    };
    fs.writeFileSync(path.join(dir, 'GLaDOS.AppImage'), file);
    fs.writeFileSync(path.join(dir, 'latest-linux.yml'), yaml.dump({ version: '3.0.1', files: [item] }));
    assert.doesNotThrow(() => verifyManifest(dir, targets['4'], '3.0.1'));
});

test('Windows target is installer-only and Linux architectures have distinct manifests', () => {
    assert.deepEqual(targets['1'].builder, ['--win', 'nsis', '--x64']);
    assert.notEqual(targets['4'].manifest, targets['5'].manifest);
    const config = require('../../electron-builder.config');
    assert.deepEqual(config.win.target, [{ target: 'nsis', arch: ['x64'] }]);
});

test('unpacked application must contain the matching shell, JAR, JRE, fonts and license', async t => {
    const dir = temp(t);
    const resources = path.join(dir, 'linux-unpacked/resources');
    const input = path.join(dir, 'app-input');
    const fonts = path.join(input, 'renderer/assets/fonts/harmonyos-sans-sc');
    fs.mkdirSync(fonts, { recursive: true });
    fs.mkdirSync(path.join(resources, 'backend'), { recursive: true });
    fs.mkdirSync(path.join(resources, 'jre/bin'), { recursive: true });
    fs.writeFileSync(path.join(input, 'package.json'), JSON.stringify({ version: '3.0.1' }));
    for (const name of ['HarmonyOS_Sans_SC_Regular.ttf', 'HarmonyOS_Sans_SC_Medium.ttf', 'HarmonyOS_Sans_SC_Bold.ttf', 'LICENSE.txt']) fs.writeFileSync(path.join(fonts, name), 'content');
    await asar.createPackage(input, path.join(resources, 'app.asar'));
    fs.writeFileSync(path.join(dir, 'version.properties'), 'app.version=3.0.1\n');
    execFileSync(require('7zip-bin').path7za, ['a', '-tzip', path.join(resources, 'backend/glados-claw.jar'), 'version.properties'], { cwd: dir, stdio: 'ignore' });
    fs.writeFileSync(path.join(resources, 'jre/release'), 'OS_NAME="Linux"\nOS_ARCH="x86_64"\nJAVA_VERSION="17.0.12"\n');
    fs.writeFileSync(path.join(resources, 'jre/bin/java'), '');
    assert.doesNotThrow(() => verifyUnpacked(dir, targets['4'], '3.0.1'));
    assert.throws(() => verifyUnpacked(dir, targets['4'], '3.0.2'), /后端 JAR 版本不一致/);
});
