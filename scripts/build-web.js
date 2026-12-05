#!/usr/bin/env node
/**
 * 前端生产构建（FR-UI-R02）。
 *
 * 输入：src/main/resources/web（开发源码，禁止手改生成文件）
 * 输出：target/classes/web（构建产物：压缩 + 内容 hash 文件名 + 入口重写）
 *
 * 产物规则：
 * - js/css：esbuild 压缩，输出为 <name>.min.<hash8>.<ext>（hash 为内容摘要）
 * - index.html：入口引用重写为 hash 文件名（本身保持 no-cache 语义）
 * - 其余资源（img/partials）：原样复制
 * - 产物清单写入 web/asset-build-manifest.json，供新鲜度校验
 *
 * 新鲜度：校验源文件、版本、构建脚本、生成入口及资源完整性后才跳过重建
 * （可用 --force 强制）。Node/esbuild 不可用时，Maven 可用 -Dskip.web.build 跳过，
 * 此时 jar 内为未压缩源码（回退语义，验收构建必须不跳过）。
 */
'use strict';

const fs = require('fs');
const path = require('path');
const crypto = require('crypto');
const esbuild = require('esbuild');

const SRC = path.resolve(__dirname, '..', 'src', 'main', 'resources', 'web');
const DEST = path.resolve(__dirname, '..', 'target', 'classes', 'web');
const MANIFEST = path.join(DEST, 'asset-build-manifest.json');

function hash8(content) {
    return crypto.createHash('sha256').update(content).digest('hex').slice(0, 8);
}

function walk(dir, base = '') {
    const entries = [];
    for (const name of fs.readdirSync(path.join(dir, base))) {
        const rel = base ? base + '/' + name : name;
        const stat = fs.statSync(path.join(dir, rel));
        if (stat.isDirectory()) entries.push(...walk(dir, rel));
        else entries.push(rel);
    }
    return entries;
}

/** 新鲜度检查：源文件及实际生产入口、构建版本和输出资源均有效时才跳过。 */
function isFresh(version) {
    if (!fs.existsSync(MANIFEST) || process.argv.includes('--force')) return false;
    try {
        const manifest = JSON.parse(fs.readFileSync(MANIFEST, 'utf8'));
        const indexPath = path.join(DEST, 'index.html');
        // Maven 资源复制会重新写入入口；源文件未变不代表生产入口仍然有效。
        if (manifest.version !== version || manifest.builderHash !== hash8(fs.readFileSync(__filename))
            || !fs.existsSync(indexPath) || manifest.indexHash !== hash8(fs.readFileSync(indexPath))
            || Object.values(manifest.mapping || {}).some(rel => !fs.existsSync(path.join(DEST, rel)))) return false;
        return Object.entries(manifest.sources || {}).every(([rel, sig]) => {
            const file = path.join(SRC, rel);
            if (!fs.existsSync(file)) return false;
            const stat = fs.statSync(file);
            return stat.mtimeMs === sig.mtime && stat.size === sig.size;
        });
    } catch (error) {
        return false;
    }
}

function main() {
    if (!fs.existsSync(SRC)) {
        console.error('web source dir missing: ' + SRC);
        process.exit(1);
    }
    const pom = fs.readFileSync(path.resolve(__dirname, '..', 'pom.xml'), 'utf8').replace(/<!--[\s\S]*?-->/g, '');
    const version = pom.match(/<artifactId>\s*glados-claw\s*<\/artifactId>\s*<version>\s*([^<]+?)\s*<\/version>/)?.[1];
    if (!version) throw new Error('无法读取项目版本，停止生成 Web 生产资源。');
    if (isFresh(version)) {
        console.log('[build-web] assets fresh, skipping (use --force to rebuild)');
        return;
    }

    const files = walk(SRC);
    const mapping = {};
    const sources = {};
    const minified = [];

    for (const rel of files) {
        const sourcePath = path.join(SRC, rel);
        const stat = fs.statSync(sourcePath);
        sources[rel] = { mtime: stat.mtimeMs, size: stat.size };
        const ext = path.extname(rel);
        const destPath = path.join(DEST, rel);
        fs.mkdirSync(path.dirname(destPath), { recursive: true });

        if (ext === '.js' && !rel.includes('.min.')) {
            const source = fs.readFileSync(sourcePath, 'utf8');
            const result = esbuild.transformSync(source, {
                minify: true,
                charset: 'utf8',
                legalComments: 'none',
                sourcefile: rel
            });
            const hashed = rel.replace(/\.js$/, `.min.${hash8(result.code)}.js`);
            fs.writeFileSync(path.join(DEST, hashed), result.code);
            mapping[rel] = hashed;
            minified.push(rel);
        } else if (ext === '.css') {
            const source = fs.readFileSync(sourcePath, 'utf8');
            const result = esbuild.transformSync(source, {
                minify: true,
                charset: 'utf8',
                sourcefile: rel,
                loader: 'css'
            });
            const hashed = rel.replace(/\.css$/, `.min.${hash8(result.code)}.css`);
            fs.writeFileSync(path.join(DEST, hashed), result.code);
            mapping[rel] = hashed;
            minified.push(rel);
        } else {
            fs.copyFileSync(sourcePath, destPath);
        }
    }

    // 重写 index.html 中的 hash 资源引用（js/css/manifest 登记的引用）
    // 注意：始终以“源” index.html 为输入，避免重复构建时读到上一轮的 hash 产物。
    const indexPath = path.join(DEST, 'index.html');
    const sourceIndexPath = path.join(SRC, 'index.html');
    if (fs.existsSync(sourceIndexPath)) {
        let html = fs.readFileSync(sourceIndexPath, 'utf8').replaceAll('@project.version@', version);

        // 先在“源引用”状态下提取核心 JS/CSS 清单（此时尚未替换为 hash 文件名）。
        // FR-UI-R02：核心 JS/CSS 合并为单文件（保持原顺序，语义不变），
        // 把首屏请求数从 16/40 降到个位数。app-theme-bootstrap 保持独立同步加载（防 FOUC）。
        const coreScripts = [];
        html = html.replace(/<script defer src="(js\/[^"?]+\.js)(\?[^"]*)?"[^>]*><\/script>\s*/g,
            (match, src) => {
                if (src.includes('app-theme-bootstrap')) return match;
                coreScripts.push(src);
                return '';
            });
        const stylesheets = [];
        html = html.replace(/<link rel="stylesheet" href="(\/css\/[^"?]+\.css)(\?[^"]*)?"[^>]*>\s*/g,
            (match, href) => {
                stylesheets.push(href.replace(/^\//, ''));
                return '';
            });

        // 剩余引用（图片、懒加载模块登记等）替换为 hash 文件名
        for (const [orig, hashed] of Object.entries(mapping)) {
            const pattern = new RegExp(orig.replace(/[.*+?^${}()|[\]\\]/g, '\\$&') + '(\\?[^"\']*)?', 'g');
            html = html.replace(pattern, hashed);
        }

        if (coreScripts.length) {
            const combined = coreScripts
                .map(src => fs.readFileSync(path.join(SRC, src), 'utf8'))
                .join('\n;\n');
            const result = esbuild.transformSync(combined, {
                minify: true, charset: 'utf8', legalComments: 'none', sourcefile: 'core-bundle.js'
            });
            const bundleName = `js/core-bundle.min.${hash8(result.code)}.js`;
            fs.writeFileSync(path.join(DEST, bundleName), result.code);
            mapping['__core_bundle__'] = bundleName;
            html = html.replace('</head>', `    <script defer src="${bundleName}"></script>\n</head>`);
        }

        if (stylesheets.length) {
            const combined = stylesheets
                .map(href => fs.readFileSync(path.join(SRC, href), 'utf8'))
                .join('\n');
            const result = esbuild.transformSync(combined, {
                minify: true, charset: 'utf8', loader: 'css', sourcefile: 'bundle.css'
            });
            const bundleName = `css/bundle.min.${hash8(result.code)}.css`;
            fs.writeFileSync(path.join(DEST, bundleName), result.code);
            mapping['__css_bundle__'] = bundleName;
            html = html.replace('</head>', `    <link rel="stylesheet" href="${bundleName}">\n</head>`);
        }

        fs.writeFileSync(indexPath, html);
        console.log(`[build-web] bundled ${coreScripts.length} core scripts -> 1, ${stylesheets.length} stylesheets -> 1`);
    }

    fs.writeFileSync(MANIFEST, JSON.stringify({
        generatedAt: new Date().toISOString(),
        version,
        builderHash: hash8(fs.readFileSync(__filename)),
        indexHash: fs.existsSync(path.join(DEST, 'index.html')) ? hash8(fs.readFileSync(path.join(DEST, 'index.html'))) : null,
        minified: minified.length,
        mapping,
        sources
    }, null, 2));

    console.log(`[build-web] done: ${minified.length} minified, ${Object.keys(mapping).length} hashed`);
}

main();
