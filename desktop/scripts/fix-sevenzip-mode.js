// 7zip-bin 的 7za 在 npm 安装后一律是 0644：npm 解包 tarball 时把文件模式统一成
// fmode=0644（只有 package.json 的 bin 才会补执行位），而 7zip-bin 是把二进制放在
// 普通目录里，于是「文件存在但不可执行」。
//
// 后果：主进程 spawn 7za 时报 EACCES，桌宠皮肤/引擎的 ZIP 导入直接失败。
// 更隐蔽的是它跟"机器"相关——曾经有人手工 chmod 过 arm64 那一个，于是同一份代码
// 在 arm64 安装版上能导入、换 x64 或换台机器打包就报错。
//
// 因此执行位必须由打包流程自己保证：
//   · npm install 后（postinstall）修正开发树，保证 npm start 也能导入；
//   · electron-builder afterPack 修正 app.asar.unpacked 里的副本，保证安装包可用。
const fs = require('fs');
const path = require('path');

const SEVEN_ZIP_DIR = path.join('node_modules', '7zip-bin');

/** 递归把 7za / 7za.exe 补成 0755；返回实际被修正的文件。Windows 不需要执行位。 */
function fixSevenZipMode(root, { platform = process.platform, log = () => {} } = {}) {
    if (!root || !fs.existsSync(root)) return [];
    if (platform === 'win32') return [];
    const fixed = [];
    const walk = (dir) => {
        let items;
        try { items = fs.readdirSync(dir, { withFileTypes: true }); } catch (error) { log(`读取目录失败 ${dir}: ${error.message}`); return; }
        for (const item of items) {
            const full = path.join(dir, item.name);
            if (item.isDirectory()) { walk(full); continue; }
            if (!/^7za(\.exe)?$/i.test(item.name)) continue;
            try {
                const mode = fs.statSync(full).mode & 0o777;
                // 三个执行位都要有：打包工具、umask 与解包工具各自行为不同，
                // 只补 owner 位在某些拷贝流程里仍会丢。
                if ((mode & 0o111) === 0o111) continue;
                fs.chmodSync(full, 0o755);
                fixed.push(full);
            } catch (error) {
                log(`补执行位失败 ${full}: ${error.message}`);
            }
        }
    };
    walk(root);
    return fixed;
}

/** 安装包内 7zip-bin 的位置：mac 在 .app/Contents/Resources，win/linux 在 resources。 */
function packagedSevenZipDir({ appOutDir, electronPlatformName, packager }) {
    const resources = electronPlatformName === 'darwin'
        ? path.join(appOutDir, `${packager.appInfo.productFilename}.app`, 'Contents', 'Resources')
        : path.join(appOutDir, 'resources');
    return path.join(resources, 'app.asar.unpacked', SEVEN_ZIP_DIR);
}

module.exports = { fixSevenZipMode, packagedSevenZipDir, SEVEN_ZIP_DIR };

if (require.main === module) {
    const targets = process.argv.slice(2);
    const roots = targets.length ? targets : [path.join(__dirname, '..', SEVEN_ZIP_DIR)];
    let total = 0;
    for (const root of roots) {
        const fixed = fixSevenZipMode(root, { log: (message) => console.warn(`[7zip] ${message}`) });
        total += fixed.length;
        for (const file of fixed) console.log(`[7zip] 已补执行位：${file}`);
    }
    // 没有可修的文件不算失败：Windows、或已经修过的构建都会是 0。
    console.log(`[7zip] 完成，修正 ${total} 个文件`);
}
