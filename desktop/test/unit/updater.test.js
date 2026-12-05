const test = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const os = require('node:os');
const vm = require('node:vm');
const { EventEmitter } = require('node:events');

function fixture(packaged, { updateServerUrl = 'https://updates.example.test/app/', resourcesPath = '/tmp/glados-test-resources-missing' } = {}) {
    const native = new EventEmitter();
    const calls = [];
    native.setFeedURL = (feed) => calls.push(['feed', feed.url]);
    native.checkForUpdates = async () => {
        calls.push(['check']);
        native.emit('checking-for-update');
        native.emit('update-available', { version: '3.0.1', releaseNotes: [{ version: '3.0.1', note: '修复启动问题' }, { note: '优化更新提示' }] });
    };
    native.downloadUpdate = async () => {
        calls.push(['download']);
        native.emit('download-progress', { percent: 48 });
        native.emit('update-downloaded', { version: '3.0.1' });
    };
    native.quitAndInstall = () => calls.push(['install']);
    const module = { exports: {} };
    vm.runInNewContext(fs.readFileSync(path.join(__dirname, '../../main/updater.js'), 'utf8'), {
        module, console, require(name) {
            if (name === 'electron') return { app: { isPackaged: packaged, getVersion: () => '3.0.0' } };
            if (name === 'electron-updater') { calls.push(['load']); return { autoUpdater: native }; }
            return require(name);
        },
        process: { resourcesPath },
    });
    const service = new module.exports.UpdaterService({ get: () => ({ updateServerUrl }) });
    return { service, native, calls };
}

test('development mode never loads the native updater or makes an update request', async () => {
    const { service, calls } = fixture(false);
    await service.check();
    assert.equal(service.state.status, 'unavailable');
    assert.match(service.state.message, /开发模式不检查应用更新/);
    assert.deepEqual(calls, []);
});

test('packaged mode without a bundled config or configured URL explains why checking is unavailable', async () => {
    const { service, calls } = fixture(true, { updateServerUrl: '' });
    await service.check();
    assert.equal(service.state.status, 'unavailable');
    assert.match(service.state.message, /未配置应用更新源/);
    assert.deepEqual(calls, [['load']]);
});

test('packaged mode uses a bundled app-update.yml when no preference URL is set', async () => {
    const resourcesPath = fs.mkdtempSync(path.join(os.tmpdir(), 'glados-updater-resources-'));
    fs.writeFileSync(path.join(resourcesPath, 'app-update.yml'), 'provider: generic\nurl: https://updates.example.test/app/\n', 'utf8');
    try {
        const { service, calls } = fixture(true, { updateServerUrl: '', resourcesPath });
        await service.check();
        assert.equal(service.state.status, 'available');
        assert.deepEqual(calls, [['load'], ['check']]);
    } finally {
        fs.rmSync(resourcesPath, { recursive: true, force: true });
    }
});

test('whole-app updates require explicit download and install; normal quit never installs automatically', async () => {
    const { service, native, calls } = fixture(true);
    const states = [];
    service.on('state', (state) => states.push(state.status));
    service.install();
    await service.check();
    assert.equal(service.state.status, 'available');
    assert.equal(service.state.releaseNotes, 'v3.0.1\n修复启动问题\n\n优化更新提示');
    assert.equal(native.autoDownload, false);
    assert.equal(native.autoInstallOnAppQuit, false);
    assert.equal(calls.some(([kind]) => kind === 'download' || kind === 'install'), false);
    await service.download();
    assert.equal(service.state.status, 'downloaded');
    assert.equal(service.state.version, '3.0.1');
    assert.equal(calls.some(([kind]) => kind === 'install'), false);
    service.install();
    assert.deepEqual(calls.at(-1), ['install']);
    assert.deepEqual(states, ['checking', 'available', 'downloading', 'downloaded']);
});

test('release notes accept plain text before entering renderer state', async () => {
    const { service, native } = fixture(true);
    await service.check();
    native.emit('update-available', { version: '3.0.1', releaseNotes: '<b>安全文本</b>' });
    assert.equal(service.state.releaseNotes, '<b>安全文本</b>');
});

test('download failure never leaves an installable update state', async () => {
    const { service, native, calls } = fixture(true);
    await service.check();
    native.downloadUpdate = async () => { throw new Error('connection closed'); };
    await service.download();
    assert.equal(service.state.status, 'error');
    assert.equal(service.state.message, 'connection closed');
    service.install();
    assert.equal(calls.some(([kind]) => kind === 'install'), false);
});
