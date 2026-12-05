// 顺序运行全部 E2E 用例。每个套件都会拉起真实 Electron + 后端 jar，串行避免端口/资源争抢。
// 用法：node test/e2e/run.js [--grep <关键字>] [文件...]
const { spawnSync } = require('child_process');
const fs = require('fs');
const path = require('path');

const args = process.argv.slice(2);
let grep = null;
const files = [];
for (let i = 0; i < args.length; i++) {
    if (args[i] === '--grep' || args[i] === '-g') grep = args[++i];
    else files.push(args[i]);
}
const all = fs.readdirSync(__dirname).filter((f) => f.endsWith('.e2e.js')).sort();
const targets = files.length ? files : all;

let failed = 0;
for (const f of targets) {
    const file = f.includes(path.sep) ? f : path.join(__dirname, f);
    if (!fs.existsSync(file)) {
        console.error(`不存在：${file}`);
        failed += 1;
        continue;
    }
    console.log(`\n===== ${path.basename(file)} =====`);
    const r = spawnSync(process.execPath, ['--test', '--test-concurrency=1', ...(grep ? ['--test-name-pattern', grep] : []), file], { stdio: 'inherit' });
    if (r.status !== 0) failed += 1;
}
console.log(`\n${failed ? `✖ ${failed} 个套件失败` : '✔ 全部套件通过'}`);
process.exit(failed ? 1 : 0);
