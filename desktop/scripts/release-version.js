// Release checks are shared by the CLI and electron-builder, including direct CLI builds.
const fs = require('node:fs');
const path = require('node:path');
const { execFileSync } = require('node:child_process');
const semver = require('semver');

function assertReleaseVersions(root) {
    const pom = fs.readFileSync(path.join(root, 'pom.xml'), 'utf8').replace(/<!--[\s\S]*?-->/g, '');
    const match = pom.match(/<artifactId>\s*glados-claw\s*<\/artifactId>\s*<version>\s*([^<]+?)\s*<\/version>/);
    const pkg = JSON.parse(fs.readFileSync(path.join(root, 'desktop/package.json'), 'utf8'));
    const lock = JSON.parse(fs.readFileSync(path.join(root, 'desktop/package-lock.json'), 'utf8'));
    const versions = {
        'pom.xml': match && match[1],
        'desktop/package.json': pkg.version,
        'desktop/package-lock.json': lock.version,
        'desktop/package-lock.json packages[""]': lock.packages?.['']?.version,
    };
    const version = pkg.version;
    if (typeof version !== 'string' || semver.valid(version) !== version) {
        throw new Error(`应用版本必须使用规范的 SemVer 格式，例如 3.0.1-beta.1；当前值：${version}`);
    }
    if (Object.values(versions).some(value => value !== version)) {
        throw new Error('发布版本不一致，请同步后端、桌面壳及锁文件：\n' + Object.entries(versions).map(([name, value]) => `  ${name}: ${value ?? '缺失'}`).join('\n'));
    }
    return version;
}

function resolveBackendJar(root, version, override = process.env.GLADOS_JAR) {
    return override ? path.resolve(override) : path.join(root, 'target', `glados-claw-${version}.jar`);
}

function assertBackendJar(jar, version) {
    if (!fs.existsSync(jar) || !fs.statSync(jar).isFile()) {
        throw new Error(`缺少当前版本的后端 JAR：${jar}\n请先在仓库根目录运行 mvn -DskipTests package。`);
    }
    let properties;
    try {
        properties = execFileSync(require('7zip-bin').path7za, ['e', '-so', jar, 'version.properties'], {
            encoding: 'utf8', timeout: 15000, maxBuffer: 64 * 1024, windowsHide: true, stdio: ['ignore', 'pipe', 'pipe'],
        });
    } catch (_) {
        throw new Error(`无法读取后端 JAR 内的 version.properties：${jar}；请重新编译后端。`);
    }
    const actual = properties.match(/^app\.version\s*[=:]\s*(.*?)\s*$/m)?.[1];
    if (actual !== version) {
        throw new Error(`后端 JAR 版本不一致：期望 ${version}，实际 ${actual || '缺失'}。请重新编译后端，不要仅重命名旧 JAR。`);
    }
}

if (require.main === module) {
    try {
        const root = path.resolve(__dirname, '../..');
        const version = assertReleaseVersions(root);
        if (process.argv.includes('--jar')) assertBackendJar(resolveBackendJar(root, version), version);
        console.log(`发布版本校验通过：${version}${process.argv.includes('--jar') ? '（含后端 JAR）' : ''}`);
    } catch (error) {
        console.error(error.message);
        process.exitCode = 1;
    }
}

module.exports = { assertReleaseVersions, resolveBackendJar, assertBackendJar };
