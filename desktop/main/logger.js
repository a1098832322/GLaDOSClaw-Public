// GLaDOS Desktop - 壳日志（DSK-09）：主进程 console 输出同步落盘到 userData/logs/shell.log
//
// 单文件超过 2MB 时滚动成 shell.log.1（只保留一份历史），避免日志无限增长。

const fs = require('fs');
const path = require('path');
const util = require('util');
const { TextDecoder } = require('util');

const MAX_BYTES = 2 * 1024 * 1024;

let logFile = null;
const pad = (n) => String(n).padStart(2, '0');

function formatTimestamp(date) {
    const d = date instanceof Date ? date : new Date(date);
    return `${d.getFullYear()}-${pad(d.getMonth() + 1)}-${pad(d.getDate())} ${pad(d.getHours())}:${pad(d.getMinutes())}:${pad(d.getSeconds())}`;
}

function rotateIfNeeded() {
    try {
        if (fs.statSync(logFile).size > MAX_BYTES) fs.renameSync(logFile, logFile + '.1');
    } catch (_) { /* 文件尚不存在 */ }
}

function write(level, args) {
    if (!logFile) return;
    try {
        const line = `${formatTimestamp(new Date())} [${level}] ${util.format(...args)}\n`;
        fs.appendFileSync(logFile, line);
    } catch (_) { /* 日志失败不能影响主流程 */ }
}

/** 初始化并接管 console.log/warn/error（原输出照常保留） */
function initLogger(userDataDir) {
    const dir = path.join(userDataDir, 'logs');
    fs.mkdirSync(dir, { recursive: true });
    logFile = path.join(dir, 'shell.log');
    rotateIfNeeded();
    for (const [method, level] of [['log', 'INFO'], ['warn', 'WARN'], ['error', 'ERROR']]) {
        const original = console[method].bind(console);
        console[method] = (...args) => {
            original(...args);
            write(level, args);
        };
    }
    return logFile;
}

const utf8Decoder = new TextDecoder('utf-8', { fatal: true });
const gb18030Decoder = new TextDecoder('gb18030');

function decodeLogLine(buf) {
    let utf8Start = 0;
    // readTail 可能从一个 UTF-8 多字节字符中间开始，丢弃其残留字节后再严格解码。
    while (utf8Start < buf.length && (buf[utf8Start] & 0xc0) === 0x80) utf8Start += 1;
    try {
        return utf8Decoder.decode(buf.subarray(utf8Start));
    } catch (_) {
        return gb18030Decoder.decode(buf);
    }
}

/**
 * 解码后端日志：新日志统一为 UTF-8，旧版 Windows 日志可能是 GBK/GB18030。
 * 按行判断编码，兼容同一个 backend.log 中升级前后的两种编码。
 */
function decodeLogBuffer(buf) {
    if (!buf.length) return '';
    const parts = [];
    let lineStart = 0;
    for (let i = 0; i <= buf.length; i += 1) {
        if (i === buf.length || buf[i] === 0x0a) {
            parts.push(decodeLogLine(buf.subarray(lineStart, i)));
            if (i < buf.length) parts.push('\n');
            lineStart = i + 1;
        }
    }
    return parts.join('');
}

/** 读取日志文件末尾 maxBytes 字节（兼容 UTF-8 与历史 GBK/GB18030 日志） */
function readTail(file, maxBytes = 64 * 1024) {
    try {
        const stat = fs.statSync(file);
        const start = Math.max(0, stat.size - maxBytes);
        const fd = fs.openSync(file, 'r');
        try {
            const buf = Buffer.alloc(stat.size - start);
            fs.readSync(fd, buf, 0, buf.length, start);
            return { text: decodeLogBuffer(buf), truncated: start > 0, size: stat.size };
        } finally {
            fs.closeSync(fd);
        }
    } catch (_) {
        return { text: '', truncated: false, size: 0 };
    }
}

module.exports = { initLogger, readTail, formatTimestamp, decodeLogBuffer };
