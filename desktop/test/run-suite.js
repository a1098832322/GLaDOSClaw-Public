const fs = require('fs');
const path = require('path');
const { spawnSync } = require('child_process');

const desktopRoot = path.resolve(__dirname, '..');
const manifest = JSON.parse(fs.readFileSync(path.join(__dirname, 'suites.json'), 'utf8'));
const allFiles = (dir, suffix) => fs.readdirSync(path.join(__dirname, dir)).filter((name) => name.endsWith(suffix)).sort();
const all = {
    unit: allFiles('unit', '.test.js'),
    browser: allFiles('browser', '.spec.js'),
    e2e: allFiles('e2e', '.e2e.js'),
};

const args = process.argv.slice(2);
const suiteName = args[0] || 'full';
const layerArg = args.indexOf('--layer');
const requestedLayers = layerArg >= 0 ? [args[layerArg + 1]] : ['unit', 'browser', 'e2e'];

if (suiteName === 'list') {
    for (const [name, suite] of Object.entries(manifest)) console.log(`${name}\t${suite.description}`);
    process.exit(0);
}

if (!manifest[suiteName]) {
    console.error(`未知 Desktop 测试套件：${suiteName}`);
    console.error('可用套件：' + Object.keys(manifest).join(', '));
    process.exit(2);
}

const suite = manifest[suiteName];
const filesFor = (layer) => suite.all ? all[layer] : (suite[layer] || []);
const run = (label, command, commandArgs) => {
    console.log(`\n===== ${suiteName}/${label} =====`);
    const result = spawnSync(command, commandArgs, { cwd: desktopRoot, stdio: 'inherit' });
    if (result.error) {
        console.error(result.error.message);
        return 1;
    }
    return result.status || 0;
};

let failed = false;
for (const layer of requestedLayers) {
    const files = filesFor(layer);
    if (!['unit', 'browser', 'e2e'].includes(layer)) {
        console.error(`不支持的测试层：${layer}`);
        failed = true;
        continue;
    }
    if (!files.length) {
        console.log(`\n===== ${suiteName}/${layer} =====\n跳过：该套件没有 ${layer} 用例`);
        continue;
    }
    let status;
    if (layer === 'unit') {
        status = run(layer, process.execPath, ['--test', '--test-concurrency=1', ...files.map((file) => path.join('test/unit', file))]);
    } else if (layer === 'browser') {
        const cli = path.resolve(desktopRoot, '../node_modules/@playwright/test/cli.js');
        status = run(layer, process.execPath, [cli, 'test', '--config', 'test/browser/playwright.config.js', ...files.map((file) => path.join('test/browser', file))]);
    } else {
        status = run(layer, process.execPath, ['test/e2e/run.js', ...files]);
    }
    if (status !== 0) failed = true;
}

process.exit(failed ? 1 : 0);
