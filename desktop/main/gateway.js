// GLaDOS Desktop - Gateway 地址解析
//
// 业务配置与 CLI/Gateway 共享（D4）：端口/认证以 ~/.glados/config.json 的 gateway 段为准。
//
// 端口语义（已对照 GatewayBootstrap 核实，需求文档里的「10086」指的是 gateway.port）：
//   gateway.port       → Webhook 服务（通道回调），没有 /api
//   gateway.port + 1   → Web Console：全部 /api/* REST + SSE 与静态页面都在这个端口（默认 10087）
// Desktop 只和 Web Console 通信，所以 baseUrl/port 指向 gateway.port + 1。
//
// 优先级：环境变量 GLADOS_GATEWAY_PORT（等价于 gateway.port）> config.json gateway.port > 10086。
// GLADOS_DESKTOP_HOME 用于测试隔离：同时作为后端 user.home 与本模块读取 config.json 的根。

const fs = require('fs');
const os = require('os');
const path = require('path');

const DEFAULT_HOST = '127.0.0.1';
const DEFAULT_PORT = 10086;

function homeDir() {
    return process.env.GLADOS_DESKTOP_HOME || os.homedir();
}

function readGatewaySection() {
    try {
        const file = path.join(homeDir(), '.glados', 'config.json');
        const parsed = JSON.parse(fs.readFileSync(file, 'utf8'));
        return parsed && typeof parsed.gateway === 'object' && parsed.gateway ? parsed.gateway : {};
    } catch (_) {
        return {};
    }
}

function validPort(value) {
    const n = Number(value);
    return Number.isInteger(n) && n > 0 && n < 65536 ? n : null;
}

/** 每次调用重新读取，用户在设置里改端口后重启后端即可生效 */
function getGateway() {
    const section = readGatewaySection();
    const webhookPort = validPort(process.env.GLADOS_GATEWAY_PORT) || validPort(section.port) || DEFAULT_PORT;
    const port = webhookPort + 1;
    // Desktop 只连本机回环；config 里的 host 可能是 0.0.0.0（监听地址），连接时统一用 127.0.0.1
    const host = DEFAULT_HOST;
    return { host, port, webhookPort, baseUrl: `http://${host}:${port}` };
}

module.exports = { getGateway, homeDir, DEFAULT_HOST, DEFAULT_PORT };
