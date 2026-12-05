#!/usr/bin/env node
const fs = require('node:fs');
const path = require('node:path');
const crypto = require('node:crypto');
const { spawnSync } = require('node:child_process');
const readline = require('node:readline/promises');
const yaml = require('js-yaml');
const asar = require('@electron/asar');
const { assertBackendJar, assertReleaseVersions } = require('./release-version');

const desktop = path.resolve(__dirname, '..');
const root = path.dirname(desktop);
const UPDATE_URL_PRESETS = [
    { key: '1', label: '测试环境', value: 'http://172.253.67.194/glados/' },
    { key: '2', label: '生产环境', value: 'https://wishes-blog.cn/shimeji/glados/' },
];
const targets = {
    '1': { label: 'Windows x64', os: 'windows', arch: 'x64', jreDir: 'win-x64', builder: ['--win', 'nsis', '--x64'], manifest: 'latest.yml' },
    '2': { label: 'macOS Apple Silicon', os: 'mac', arch: 'arm64', jreDir: 'mac-arm64', builder: ['--mac', 'dmg', 'zip', '--arm64'], manifest: 'latest-mac.yml' },
    '3': { label: 'macOS Intel', os: 'mac', arch: 'x64', jreDir: 'mac-x64', builder: ['--mac', 'dmg', 'zip', '--x64'], manifest: 'latest-mac.yml' },
    '4': { label: 'Linux x86_64', os: 'linux', arch: 'x64', jreDir: 'linux-x64', builder: ['--linux', 'AppImage', '--x64'], manifest: 'latest-linux.yml' },
    '5': { label: 'Linux ARM64', os: 'linux', arch: 'arm64', jreDir: 'linux-arm64', builder: ['--linux', 'AppImage', '--arm64'], manifest: 'latest-linux-arm64.yml' },
};

function defaultJrePath(target) {
    return process.env.GLADOS_JRE
        ? path.resolve(process.env.GLADOS_JRE)
        : path.join(desktop, 'resources', 'jre', target.jreDir);
}

function validateJre(dir, target) {
    const releasePath = path.join(dir, 'release');
    if (!fs.existsSync(releasePath)) throw new Error(`JRE 缺少 release 文件：${releasePath}`);
    const info = {};
    for (const line of fs.readFileSync(releasePath, 'utf8').split(/\r?\n/)) {
        const match = line.match(/^([A-Z_]+)="?([^"\r\n]*)"?$/);
        if (match) info[match[1]] = match[2];
    }
    const os = { windows: 'windows', linux: 'linux', darwin: 'mac', mac: 'mac', 'mac os x': 'mac' }[(info.OS_NAME || '').toLowerCase()];
    const arch = { x86_64: 'x64', amd64: 'x64', x64: 'x64', aarch64: 'arm64', arm64: 'arm64' }[(info.OS_ARCH || '').toLowerCase()];
    if (os !== target.os || arch !== target.arch || !/^17(?:[.+_-]|$)/.test(info.JAVA_VERSION || '')) {
        throw new Error(`JRE 与目标不匹配：需要 ${target.label} Java 17，实际 OS_NAME=${info.OS_NAME || '缺失'} OS_ARCH=${info.OS_ARCH || '缺失'} JAVA_VERSION=${info.JAVA_VERSION || '缺失'}`);
    }
    const java = path.join(dir, 'bin', target.os === 'windows' ? 'java.exe' : 'java');
    if (!fs.existsSync(java)) throw new Error(`JRE 缺少 Java 可执行文件：${java}`);
}

function verifyManifest(dir, target, version) {
    const filename = path.join(dir, target.manifest);
    if (!fs.existsSync(filename)) throw new Error(`未生成更新清单：${filename}`);
    const manifest = yaml.load(fs.readFileSync(filename, 'utf8'));
    if (!manifest || manifest.version !== version || !Array.isArray(manifest.files) || !manifest.files.length) {
        throw new Error(`更新清单版本或文件列表无效：${filename}`);
    }
    for (const item of manifest.files) {
        const name = decodeURIComponent(item.url || '');
        if (!name || path.basename(name) !== name || !item.sha512) throw new Error(`更新清单包含无效文件：${item.url}`);
        const file = path.join(dir, name);
        const stat = fs.statSync(file);
        if (!stat.isFile() || (item.size != null && item.size !== stat.size)) throw new Error(`产物大小不匹配：${file}`);
        const digest = crypto.createHash('sha512');
        const fd = fs.openSync(file, 'r');
        try {
            const buf = Buffer.allocUnsafe(1024 * 1024);
            let bytes;
            while ((bytes = fs.readSync(fd, buf, 0, buf.length, null)) > 0) digest.update(buf.subarray(0, bytes));
        } finally {
            fs.closeSync(fd);
        }
        const hash = digest.digest('base64');
        if (hash !== item.sha512) throw new Error(`产物 SHA-512 不匹配：${file}`);
        if (item.blockMapSize != null && target.os === 'linux' && file.toLowerCase().endsWith('.appimage')) {
            // Linux AppImage 将 blockmap 嵌入安装包本身，不生成旁置的 .blockmap 文件。
            const trailer = Buffer.alloc(4);
            const fd = fs.openSync(file, 'r');
            let bytes;
            try { bytes = fs.readSync(fd, trailer, 0, trailer.length, stat.size - trailer.length); }
            finally { fs.closeSync(fd); }
            const embeddedSize = bytes === trailer.length ? trailer.readUInt32BE(0) : 0;
            if (!Number.isInteger(item.blockMapSize) || item.blockMapSize <= 0
                || item.blockMapSize !== embeddedSize || item.blockMapSize + trailer.length > stat.size) {
                throw new Error(`内嵌差分文件大小无效：${file}`);
            }
        } else if (item.blockMapSize != null) {
            const blockmap = `${file}.blockmap`;
            if (!fs.existsSync(blockmap) || fs.statSync(blockmap).size !== item.blockMapSize) throw new Error(`差分文件缺失或大小不匹配：${blockmap}`);
        }
    }
    return filename;
}

function verifyUnpacked(dir, target, version) {
    let resources;
    if (target.os === 'windows') resources = path.join(dir, 'win-unpacked', 'resources');
    else if (target.os === 'linux') resources = path.join(dir, target.arch === 'x64' ? 'linux-unpacked' : `linux-${target.arch}-unpacked`, 'resources');
    else resources = path.join(dir, target.arch === 'x64' ? 'mac' : `mac-${target.arch}`, 'GLaDOS.app', 'Contents', 'Resources');
    assertBackendJar(path.join(resources, 'backend', 'glados-claw.jar'), version);
    validateJre(path.join(resources, 'jre'), target);
    const archive = path.join(resources, 'app.asar');
    const pkg = JSON.parse(asar.extractFile(archive, 'package.json').toString('utf8'));
    if (pkg.version !== version) throw new Error(`包内桌面版本不匹配：${pkg.version}`);
    const fonts = 'renderer/assets/fonts/harmonyos-sans-sc/';
    for (const name of ['HarmonyOS_Sans_SC_Regular.ttf', 'HarmonyOS_Sans_SC_Medium.ttf', 'HarmonyOS_Sans_SC_Bold.ttf', 'LICENSE.txt']) {
        if (!asar.extractFile(archive, fonts + name).length) throw new Error(`包内字体或许可为空：${name}`);
    }
}

function run(command, args, cwd, env) {
    console.log(`\n> ${command} ${args.join(' ')}`);
    const result = spawnSync(command, args, { cwd, env, stdio: 'inherit', shell: process.platform === 'win32' && command.endsWith('.cmd') });
    if (result.error) throw result.error;
    if (result.status !== 0) throw new Error(`命令失败（${result.status ?? result.signal}）：${command}`);
}

async function selectUpdateUrl(rl) {
    const configured = (process.env.GLADOS_DESKTOP_UPDATE_URL || '').trim();
    const configuredPreset = UPDATE_URL_PRESETS.find(item => item.value === configured);
    const defaultChoice = configuredPreset ? configuredPreset.key : (configured ? '3' : '2');
    console.log('选择更新源：');
    for (const preset of UPDATE_URL_PRESETS) console.log(`  ${preset.key}. ${preset.label}（${preset.value}）`);
    console.log('  3. 自定义地址');
    const choice = (await rl.question(`请输入编号 [${defaultChoice}]：`)).trim() || defaultChoice;
    const preset = UPDATE_URL_PRESETS.find(item => item.key === choice);
    if (preset) return preset.value;
    if (choice !== '3') throw new Error('无效的更新源编号。');
    const custom = (await rl.question(`更新源目录 URL${configured ? ` [${configured}]` : ''}：`)).trim() || configured;
    if (!custom) throw new Error('更新源地址不能为空。');
    return custom;
}

async function main() {
    const rl = readline.createInterface({ input: process.stdin, output: process.stdout });
    let target, jre, url;
    try {
        console.log('选择打包平台：');
        for (const [key, value] of Object.entries(targets)) console.log(`  ${key}. ${value.label}`);
        target = targets[(await rl.question('请输入编号：')).trim()];
        if (!target) throw new Error('无效的平台编号。');
        const defaultJre = defaultJrePath(target);
        jre = path.resolve(desktop, (await rl.question(`目标 JRE 路径 [${defaultJre}]：`)).trim() || defaultJre);
        validateJre(jre, target);
        url = await selectUpdateUrl(rl);
        const parsed = new URL(url);
        if (!['http:', 'https:'].includes(parsed.protocol)) throw new Error('更新源地址必须使用 HTTP 或 HTTPS。');
    } finally {
        rl.close();
    }

    const env = { ...process.env, GLADOS_JRE: jre, GLADOS_DESKTOP_UPDATE_URL: url };
    if (env.GLADOS_JAR) env.GLADOS_JAR = path.resolve(desktop, env.GLADOS_JAR);
    const npm = process.platform === 'win32' ? 'npm.cmd' : 'npm';
    const mvn = process.platform === 'win32' ? 'mvn.cmd' : 'mvn';
    run(npm, ['run', 'check:version', '--prefix', 'desktop'], root, env);
    run(mvn, ['-DskipTests', 'package'], root, env);
    run(npm, ['run', 'check:version', '--prefix', 'desktop', '--', '--jar'], root, env);

    const version = assertReleaseVersions(root);
    const base = path.join(desktop, 'dist', 'releases');
    fs.mkdirSync(base, { recursive: true });
    const output = fs.mkdtempSync(path.join(base, `${version}-${target.os}-${target.arch}-`));
    const builder = require.resolve('electron-builder/cli.js');
    run(process.execPath, [builder, '--config', 'electron-builder.config.js', ...target.builder, `--config.directories.output=${output}`, '--publish', 'never'], desktop, env);
    verifyUnpacked(output, target, version);
    verifyManifest(output, target, version);
    console.log(`\n${target.label} 打包完成，输出目录：${output}`);
    for (const entry of fs.readdirSync(output, { withFileTypes: true })) {
        if (entry.isFile()) console.log(`  ${entry.name} (${fs.statSync(path.join(output, entry.name)).size} bytes)`);
    }
    console.log(`更新清单：${path.join(output, target.manifest)}`);
}

if (require.main === module) main().catch(error => { console.error(`打包失败：${error.message}`); process.exitCode = 1; });

module.exports = { targets, UPDATE_URL_PRESETS, defaultJrePath, validateJre, verifyManifest, verifyUnpacked };
