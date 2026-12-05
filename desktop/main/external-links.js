// 外部链接中的本地文件 URL 解析。
// 仅允许本机 file:// URL，避免把远程 file:// 主机路径交给系统打开器。
const { fileURLToPath } = require('node:url');

function localFilePath(url) {
    try {
        const parsed = new URL(String(url));
        if (parsed.protocol !== 'file:' || (parsed.hostname && parsed.hostname !== 'localhost')) return null;
        return fileURLToPath(parsed);
    } catch (_) {
        return null;
    }
}

module.exports = { localFilePath };
