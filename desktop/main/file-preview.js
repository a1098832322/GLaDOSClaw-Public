// Desktop 本地文件预览类型判断。
// 只有明确属于安全可读类型的文件才在 Electron 内打开，其他二进制文件交给系统默认程序。

const path = require('path');

const IMAGE_EXTENSIONS = new Set(['.png', '.jpg', '.jpeg', '.gif', '.webp', '.svg', '.bmp', '.ico', '.avif']);
const MARKDOWN_EXTENSIONS = new Set(['.md', '.markdown', '.mdown', '.mkdn', '.mkd']);
const TEXT_EXTENSIONS = new Set([
    '.txt', '.text', '.log', '.csv', '.tsv', '.json', '.jsonl', '.xml', '.yaml', '.yml',
    '.ini', '.conf', '.properties', '.env', '.sh', '.bash', '.zsh', '.bat', '.cmd', '.ps1',
    '.js', '.jsx', '.ts', '.tsx', '.mjs', '.cjs', '.java', '.kt', '.go', '.rs', '.py', '.rb',
    '.php', '.c', '.h', '.cpp', '.hpp', '.css', '.scss', '.less', '.sql', '.graphql', '.vue',
    '.svelte', '.html', '.htm',
]);

function extensionOf(filePath) {
    return path.extname(String(filePath || '')).toLowerCase();
}

function previewKind(filePath) {
    const extension = extensionOf(filePath);
    if (extension === '.html' || extension === '.htm') return 'html';
    if (extension === '.pdf') return 'pdf';
    if (IMAGE_EXTENSIONS.has(extension)) return 'image';
    if (MARKDOWN_EXTENSIONS.has(extension)) return 'markdown';
    if (TEXT_EXTENSIONS.has(extension)) return 'text';
    return 'system';
}

function isHtmlFile(filePath) {
    return previewKind(filePath) === 'html';
}

module.exports = {
    IMAGE_EXTENSIONS,
    MARKDOWN_EXTENSIONS,
    TEXT_EXTENSIONS,
    extensionOf,
    previewKind,
    isHtmlFile,
};
