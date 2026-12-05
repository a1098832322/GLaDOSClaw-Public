// electron-builder 配置（DSK-16/17/18/19/20/38）
//
// 环境变量：
//   GLADOS_DESKTOP_UPDATE_URL   应用整体更新的自建服务器地址（generic provider，托管 latest*.yml 与安装包）；
//                               不设置则不生成 app-update.yml，更新功能退化为「手动配置服务器地址」。
//   GLADOS_JAR                  指定要打进安装包的后端 jar；默认取 ../target/glados-claw-<发行版本>.jar，打包前校验 JAR 内真实版本。
//   GLADOS_JRE                  指定随包 JRE 目录；未设置时自动使用 desktop/resources/jre（存在时）。
//   macOS 签名/公证（仅 CI 发布时提供，缺省则打出未签名包）：
//     CSC_LINK / CSC_KEY_PASSWORD   Developer ID Application 证书（p12 / base64）
//     APPLE_ID / APPLE_APP_SPECIFIC_PASSWORD / APPLE_TEAM_ID   公证凭据
//   Windows 签名（可选）：WIN_CSC_LINK / WIN_CSC_KEY_PASSWORD

const fs = require('fs');
const path = require('path');

const { assertReleaseVersions, resolveBackendJar, assertBackendJar } = require('./scripts/release-version');
const { fixSevenZipMode, packagedSevenZipDir } = require('./scripts/fix-sevenzip-mode');
const repoRoot = path.resolve(__dirname, '..');
const releaseVersion = assertReleaseVersions(repoRoot);
const jar = resolveBackendJar(repoRoot, releaseVersion);
function bundledJre() {
    const configured = process.env.GLADOS_JRE ? path.resolve(process.env.GLADOS_JRE) : null;
    const local = path.join(__dirname, 'resources', 'jre');
    const candidate = configured || local;
    return fs.existsSync(candidate) && fs.statSync(candidate).isDirectory() ? candidate : null;
}

const jre = bundledJre();
const notarize = Boolean(process.env.APPLE_ID && process.env.APPLE_APP_SPECIFIC_PASSWORD && process.env.APPLE_TEAM_ID);
const extraResources = [];
if (jar) extraResources.push({ from: jar, to: 'backend/glados-claw.jar' });
if (jre) extraResources.push({ from: jre, to: 'jre' });

module.exports = {
    appId: 'com.zl.ai.glados.desktop',
    productName: 'GLaDOS',
    copyright: 'GLaDOS',
    directories: { output: 'dist', buildResources: 'build' },
    files: ['main/**/*', 'preload/**/*', 'renderer/**/*', 'resources/**/*', '!resources/jre{,/**}', 'package.json'],
    asar: true,
    // 7zip-bin 携带 mac/win/linux 的 7za 原生可执行文件，用于桌宠皮肤 ZIP 导入。
    // 归档内的路径无法被 child_process 执行（Electron 补丁过的 fs 会让 existsSync
    // 误报 true），必须解包到 app.asar.unpacked，controller.js 再按同级路径改写。
    //
    // resources/pet-heavy 含 28MB 的 shimeji.jar 与皮肤图片：Java 子进程要从真实文件
    // 路径启动 jar，放进 asar 只会让 spawn 失败，因此同样解包。
    // 注意：这里不能把 pet-heavy 从 files 中排除，否则文件不会进包、asarUnpack 也就无从生效。
    asarUnpack: ['**/node_modules/7zip-bin/**', 'resources/pet-heavy/**'],
    beforePack(context) {
        const version = assertReleaseVersions(repoRoot);
        if (context.packager.appInfo.version !== version) throw new Error('打包应用版本与统一发行版本不一致。');
        assertBackendJar(jar, version);
    },
    // npm 安装 7zip-bin 时把 7za 统一成 0644（npm 的 fmode 行为），
    // 不补执行位的话安装包里 spawn 会 EACCES，桌宠 ZIP 导入直接失败。
    // 这个修正必须发生在签名之前，才能进最终产物。
    afterPack(context) {
        const dir = packagedSevenZipDir(context);
        const fixed = fixSevenZipMode(dir, {
            platform: context.electronPlatformName,
            log: (message) => console.warn(`[7zip] ${message}`),
        });
        if (fixed.length) console.log(`[7zip] 已为 ${fixed.length} 个 7za 补执行位：${dir}`);
    },
    extraResources,
    protocols: [{ name: 'GLaDOS', schemes: ['glados'] }],
    publish: process.env.GLADOS_DESKTOP_UPDATE_URL
        ? [{ provider: 'generic', url: process.env.GLADOS_DESKTOP_UPDATE_URL, channel: 'latest' }]
        : undefined,
    mac: {
        target: [{ target: 'dmg', arch: ['x64', 'arm64'] }, { target: 'zip', arch: ['x64', 'arm64'] }],
        icon: 'build/icon.png',
        category: 'public.app-category.developer-tools',
        hardenedRuntime: true,
        gatekeeperAssess: false,
        entitlements: 'build/entitlements.mac.plist',
        entitlementsInherit: 'build/entitlements.mac.plist',
        notarize,
    },
    dmg: { sign: false },
    win: {
        target: [{ target: 'nsis', arch: ['x64'] }],
        icon: 'build/icon.ico',
    },
    nsis: { oneClick: false, allowToChangeInstallationDirectory: true, perMachine: false },
    linux: {
        target: [{ target: 'AppImage', arch: ['x64'] }],
        icon: 'build/icon.png',
        category: 'Development',
        maintainer: 'GLaDOS',
        // Electron/大部分运行库由 AppImage 携带；glibc 由宿主系统提供，部分 X11 库需系统安装。
        // Java 17 可由系统提供，也可通过 GLADOS_JRE / resources/jre 随包携带。
        desktop: { StartupWMClass: 'GLaDOS', MimeType: 'x-scheme-handler/glados' },
    },
};
