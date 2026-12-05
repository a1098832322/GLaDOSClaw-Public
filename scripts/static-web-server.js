const http = require('http');
const fs = require('fs');
const path = require('path');

const root = path.resolve(__dirname, '..', 'src', 'main', 'resources', 'web');
const guideRoot = path.resolve(__dirname, '..');
const port = Number(process.env.GLADOS_WEB_TEST_PORT || 4173);
const mimeTypes = {
    '.css': 'text/css; charset=utf-8',
    '.html': 'text/html; charset=utf-8',
    '.js': 'text/javascript; charset=utf-8',
    '.json': 'application/json; charset=utf-8',
    '.png': 'image/png',
    '.svg': 'image/svg+xml',
    '.webp': 'image/webp'
};

const server = http.createServer((request, response) => {
    try {
        const requested = decodeURIComponent(new URL(request.url, 'http://127.0.0.1').pathname);
        const relative = requested === '/' ? 'index.html' : requested.replace(/^\/+/, '');
        const guideRelative = relative.replace(/^docs\//, '');
        const wikiRoot = path.join(guideRoot, 'wiki');
        const guideImageRoot = path.join(guideRoot, 'docs', 'guide-images');
        const guideFile = path.join(guideRoot, 'user_guide.md');
        const file = relative === 'docs/user_guide.md'
            ? guideFile
            : relative.startsWith('docs/wiki/')
                ? path.resolve(guideRoot, guideRelative)
                : relative.startsWith('docs/guide-images/')
                    ? path.resolve(guideRoot, relative)
                : path.resolve(root, relative);
        const isGuideFile = file === guideFile || file.startsWith(wikiRoot + path.sep) ||
            file.startsWith(guideImageRoot + path.sep);
        if ((!isGuideFile && !file.startsWith(root + path.sep)) ||
            (isGuideFile && file !== guideFile && !file.startsWith(wikiRoot + path.sep) &&
                !file.startsWith(guideImageRoot + path.sep))) {
            response.writeHead(403);
            response.end('forbidden');
            return;
        }
        if (!fs.existsSync(file) || !fs.statSync(file).isFile()) {
            response.writeHead(404);
            response.end('not found');
            return;
        }
        response.writeHead(200, {
            'Content-Type': mimeTypes[path.extname(file)] || 'application/octet-stream',
            // 与生产 WebUtils.CSP_VALUE 保持一致：让 E2E 套件在真实 CSP 策略下运行，
            // 使内联脚本违规在功能断言中暴露，而不是只在生产环境才被发现（SEC-P3-02）。
            // share-decrypt.html 例外：它是自包含单文件（内联脚本），生产端同样单独放行，
            // 见 WebUtils.SHARE_DECRYPT_CSP_VALUE 与 StaticHandler。
            'Content-Security-Policy': relative === 'share-decrypt.html'
                ? "default-src 'none'; script-src 'unsafe-inline'; style-src 'unsafe-inline'"
                : "default-src 'self'; " +
                    "script-src 'self'; " +
                    "style-src 'self' 'unsafe-inline'; " +
                    "img-src 'self' data: blob:; " +
                    "font-src 'self' data:; " +
                    "connect-src 'self'; " +
                    "frame-ancestors 'self'"
        });
        fs.createReadStream(file).pipe(response);
    } catch (error) {
        response.writeHead(400);
        response.end('bad request');
    }
});

server.listen(port, '127.0.0.1');
