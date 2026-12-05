#!/usr/bin/env node
// 测试 home 隔离闸门：测试绝不允许读写开发者真实的 ~/.glados 配置。
//
// 背景（真实事故）：建用户等成功路径会经 WebUtils.saveConfig →
// ConfigLoader.getConfigPath() 直接写 $user.home/.glados/config.json。
// 只要某个用例忘了隔离 user.home，一次全量测试就会把开发者真实配置
// （providers/models/team）覆盖成测试夹具。全局兜底由
// src/test/java/.../testsupport/HomeSandbox.java + IsolatedHomeExtension 提供
// （见 src/test/resources/META-INF/services/org.junit.jupiter.api.extension.Extension）。
//
// 本脚本只拦"零合法用途"的高置信写法，避免误报。
const fs = require('fs');
const path = require('path');

const root = process.cwd();
const javaRoot = path.join(root, 'src', 'test', 'java');

function files(dir, suffix) {
  if (!fs.existsSync(dir)) return [];
  const result = [];
  for (const entry of fs.readdirSync(dir, { withFileTypes: true })) {
    const full = path.join(dir, entry.name);
    if (entry.isDirectory()) result.push(...files(full, suffix));
    else if (entry.name.endsWith(suffix)) result.push(full);
  }
  return result;
}

// 沙箱自身的实现与护栏测试必须触碰真实 home，显式豁免。
const EXEMPT = new Set([
  path.join(javaRoot, 'com/zl/ai/gladosclaw/testsupport/HomeSandbox.java'),
  path.join(javaRoot, 'com/zl/ai/gladosclaw/testsupport/HomeSandboxTest.java'),
  path.join(javaRoot, 'com/zl/ai/gladosclaw/testsupport/IsolatedHomeExtension.java')
]);

const RULES = [
  {
    name: '无参 ConfigLoader.load()：直接读 $user.home/.glados/config.json',
    pattern: /ConfigLoader\s*\.\s*load\s*\(\s*\)/
  },
  {
    name: '直接写默认配置路径：会覆盖开发者真实 ~/.glados/config.json',
    pattern: /ConfigLoader\s*\.\s*save\s*\(\s*ConfigLoader\s*\.\s*getConfigPath\s*\(/
  },
  {
    name: '读取环境变量 HOME/USERPROFILE：绕过 user.home 沙箱的唯一途径',
    pattern: /System\s*\.\s*getenv\s*\(\s*"(?:HOME|USERPROFILE)"\s*\)/
  }
];

const violations = [];
for (const file of files(javaRoot, '.java')) {
  if (EXEMPT.has(file)) continue;
  const lines = fs.readFileSync(file, 'utf8').split(/\r?\n/);
  lines.forEach((line, index) => {
    const code = line.replace(/\/\/.*$/, '');
    for (const rule of RULES) {
      if (rule.pattern.test(code)) {
        violations.push({
          file: path.relative(root, file),
          line: index + 1,
          rule: rule.name,
          text: line.trim()
        });
      }
    }
  });
}

if (violations.length) {
  console.error('测试 home 隔离闸门失败：测试不得触碰开发者真实的 ~/.glados 配置。');
  console.error('如需读取/写入配置，请使用 @TempDir 或 HomeSandbox 提供的沙箱路径。\n');
  for (const v of violations) {
    console.error(`  ${v.file}:${v.line}  [${v.rule}]`);
    console.error(`      ${v.text}`);
  }
  process.exit(1);
}

console.log('测试 home 隔离闸门通过：未发现读写真实 home 配置的测试代码。');
