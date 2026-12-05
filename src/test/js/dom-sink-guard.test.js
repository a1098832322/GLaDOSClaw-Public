// SAFE-01 静态门禁：不可信来源的渲染出口必须走转义。
//
// 需求文档点名的六类出口是：插件名/描述/错误、模型名/描述、Skill 文本、
// 工具输出、文件名、错误信息。它们的值来自服务端配置、第三方市场、模型输出
// 或文件系统，都可能包含 HTML。
//
// 这里不做「innerHTML 出现次数为零」的全量断言——静态模板里大量 ${} 是内部
// 常量或已经转义过的片段，按数量定罪既做不到也会误报。本测试改为对**具名出口**
// 逐一断言：这些位置上的插值必须被 escapeHtml/sanitizeRenderedHtml 包裹，
// 或者显式改成了 DOM API 赋值。
'use strict';

const assert = require('assert');
const fs = require('fs');
const path = require('path');

const webRoot = path.resolve(__dirname, '..', '..', 'main', 'resources', 'web');
const read = relative => fs.readFileSync(path.join(webRoot, relative), 'utf8');

let checks = 0;

/** 断言某个文件里所有出现的 pattern 都紧邻一个转义函数调用。 */
function assertEscaped(file, description, pattern) {
    const source = read(file);
    const matches = source.match(pattern);
    assert.ok(matches && matches.length > 0,
        `${file}: 未找到「${description}」的渲染位置，门禁模式已过期，需要同步更新测试`);
    for (const snippet of matches) {
        assert.ok(/escapeHtml|sanitizeRenderedHtml/.test(snippet),
            `${file}: 「${description}」的插值未转义：${snippet.slice(0, 160)}`);
    }
    checks += 1;
}

/** 断言某个文件里不再出现给定的危险写法。 */
function assertAbsent(file, description, pattern) {
    const source = read(file);
    assert.ok(!pattern.test(source),
        `${file}: 仍存在「${description}」的未转义写法`);
    checks += 1;
}

/**
 * 断言某处插值使用的是「先转义后引用」的局部变量。
 *
 * <p>有些出口在渲染前就把值转义进局部变量（例如
 * {@code const fileName = this.escapeHtml(f.name)}），插值处只写变量名。
 * 这种情况下要同时锁定两件事：插值用的是那个变量，且该变量的赋值确实经过转义。</p>
 */
function assertEscapedAlias(file, description, alias, interpolationPattern) {
    const source = read(file);
    const assignment = new RegExp(`(?:const|let|var)\\s+${alias}\\s*=\\s*this\\.escapeHtml\\(`);
    assert.ok(assignment.test(source),
        `${file}: 「${description}」的局部变量 ${alias} 未经过 escapeHtml 赋值`);
    assert.ok(interpolationPattern.test(source),
        `${file}: 未找到「${description}」使用 ${alias} 的渲染位置，门禁模式已过期`);
    checks += 1;
}

// ---------- 插件：名称 / 描述 / 错误 / 市场条目 ----------

assertEscaped('js/app-plugins.js', '插件名称', /<strong>\$\{[^}]*\}<\/strong>/g);
assertEscaped('js/app-plugins.js', '插件描述', /<small>\s*'\s*\+\s*this\.escapeHtml\([^)]*\)/g);
assertEscaped('js/app-plugins.js', '插件错误详情', /plugin-error-detail">'\s*\+\s*this\.escapeHtml\([^)]*\)/g);
assertEscaped('js/app-plugins.js', '插件市场版本号', /<code>\$\{[^}]*\}<\/code>/g);

// ---------- 模型：提供商名与模型名 ----------

assertAbsent('js/app-models.js', '提供商名直接写入 value 属性',
    /<option value="\$\{p\.name\}"/);

// ---------- 会话：通道名 ----------

assertAbsent('js/app-sessions.js', '通道名直接写入 value 属性',
    /<option value="\$\{c\}"/);

// ---------- 工具输出 ----------

assertEscaped('js/app-chat.js', '工具参数摘要', /tool-call-args">\$\{[^}]*\}<\/div>/g);
assertEscaped('js/app-chat.js', '工具结果摘要', /tool-call-result[^"]*">\$\{[^}]*\}<\/div>/g);

// ---------- 文件名 ----------

assertEscapedAlias('js/app-workspace.js', '工作空间文件名', 'fileName',
    /file-card-name">\$\{fileName\}<\/div>/);

// ---------- 错误信息 / 通用状态 ----------

assertEscaped('js/app-foundation.js', '数据状态标题与说明', /<strong>\$\{this\.escapeHtml\(copy\.title\)\}<\/strong>/g);
assertAbsent('js/app-foundation.js', '净化器在无 DOMParser 时原样返回 HTML',
    /typeof DOMParser === 'undefined'\) return html/);

// ---------- 净化器降级 ----------

const foundation = read('js/app-foundation.js');
assert.ok(/typeof DOMParser === 'undefined'\) return this\.escapeHtml\(/.test(foundation),
    'js/app-foundation.js: sanitizeRenderedHtml 在 DOMParser 缺失时必须转义而不是原样返回');
checks += 1;

// ---------- Markdown 出口必须经过净化器 ----------

assert.ok(/marked\.parse = \(source, options\) => this\.sanitizeRenderedHtml\(/.test(foundation),
    'js/app-foundation.js: marked.parse 出口必须挂净化器');
checks += 1;

// ---------- mermaid 提示不得拼接未转义消息 ----------

assertAbsent('js/app-mermaid.js', 'mermaid 提示拼接原始 message',
    /toast-content">\$\{message\}/);

console.log(`dom-sink-guard: ${checks} 项出口契约通过`);
