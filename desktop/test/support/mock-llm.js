// OpenAI 兼容的 Mock LLM（POST {apiBase}/chat/completions），用于 Desktop E2E，不依赖任何真实模型。
//
// 行为：
//   - 回复内容 = "Mock 回复：" + 最后一条 user 消息；用户消息含 [slow] 时逐字慢速输出（便于测试「停止生成」/忙碌态）；
//   - 用户消息含 [tool:<name>] 且请求带 tools 时，首轮返回对应工具调用（参数 {}），随后的 tool 结果轮正常文本收尾；
//   - 同时支持 stream=true（SSE）与 stream=false。
//   - server.requests 记录所有请求体，便于断言。

const http = require('http');

function lastUserText(messages) {
    for (let i = messages.length - 1; i >= 0; i--) {
        const m = messages[i];
        if (m.role === 'user') {
            if (typeof m.content === 'string') return m.content;
            if (Array.isArray(m.content)) return m.content.map((p) => p.text || '').join('');
        }
    }
    return '';
}

function sse(res, chunks, delayMs) {
    res.writeHead(200, { 'Content-Type': 'text/event-stream', 'Cache-Control': 'no-cache' });
    let i = 0;
    const tick = () => {
        if (res.destroyed) return;
        if (i >= chunks.length) {
            res.write('data: [DONE]\n\n');
            res.end();
            return;
        }
        res.write(`data: ${JSON.stringify(chunks[i++])}\n\n`);
        setTimeout(tick, delayMs);
    };
    tick();
}

function startMockLlm(port = 0) {
    const requests = [];
    const server = http.createServer((req, res) => {
        let body = '';
        req.on('data', (c) => { body += c; });
        req.on('end', () => {
            if (req.method !== 'POST' || !req.url.endsWith('/chat/completions')) {
                res.writeHead(404).end('{}');
                return;
            }
            let json = {};
            try { json = JSON.parse(body); } catch (_) { /* ignore */ }
            requests.push(json);
            const messages = json.messages || [];
            const text = lastUserText(messages);
            const slow = text.includes('[slow]');
            const toolMatch = /\[tool:([A-Za-z0-9_\-]+)\]/.exec(text);
            const lastRole = messages.length ? messages[messages.length - 1].role : '';
            const id = 'chatcmpl-mock-' + requests.length;
            const base = { id, object: 'chat.completion.chunk', created: Math.floor(Date.now() / 1000), model: json.model || 'mock-model' };

            if (toolMatch && lastRole !== 'tool' && Array.isArray(json.tools) && json.tools.length) {
                const args = toolMatch[1] === 'ask_user' ? { questions: [
                    { header: '处理方向', question: '请选择处理方式', multiSelect: false, options: [{ label: '快速处理', description: '先解决当前问题' }, { label: '完整检查', description: '检查相关流程' }] },
                    { header: '关注重点', question: '请选择关注重点', multiSelect: true, options: [{ label: '稳定性' }, { label: '可观测性' }] },
                ] } : {};
                const call = { index: 0, id: 'call_mock_1', type: 'function', function: { name: toolMatch[1], arguments: JSON.stringify(args) } };
                if (json.stream) {
                    sse(res, [
                        { ...base, choices: [{ index: 0, delta: { role: 'assistant', tool_calls: [call] }, finish_reason: null }] },
                        { ...base, choices: [{ index: 0, delta: {}, finish_reason: 'tool_calls' }] },
                    ], 10);
                } else {
                    res.writeHead(200, { 'Content-Type': 'application/json' });
                    res.end(JSON.stringify({ ...base, object: 'chat.completion', choices: [{ index: 0, message: { role: 'assistant', content: null, tool_calls: [{ id: 'call_mock_1', type: 'function', function: call.function }] }, finish_reason: 'tool_calls' }] }));
                }
                return;
            }

            const reply = lastRole === 'tool' ? 'Mock 工具已执行完成。' : `Mock 回复：${text.replace('[slow]', '').trim()}`;
            if (json.stream) {
                const pieces = slow ? [...reply.padEnd(60, '。')] : reply.match(/[\s\S]{1,6}/g);
                const chunks = pieces.map((p, i) => ({ ...base, choices: [{ index: 0, delta: i === 0 ? { role: 'assistant', content: p } : { content: p }, finish_reason: null }] }));
                chunks.push({ ...base, choices: [{ index: 0, delta: {}, finish_reason: 'stop' }], usage: { prompt_tokens: 10, completion_tokens: pieces.length, total_tokens: 10 + pieces.length } });
                sse(res, chunks, slow ? 150 : 8);
            } else {
                res.writeHead(200, { 'Content-Type': 'application/json' });
                res.end(JSON.stringify({ ...base, object: 'chat.completion', choices: [{ index: 0, message: { role: 'assistant', content: reply }, finish_reason: 'stop' }], usage: { prompt_tokens: 10, completion_tokens: 8, total_tokens: 18 } }));
            }
        });
    });
    return new Promise((resolve) => {
        server.listen(port, '127.0.0.1', () => {
            const { port: p } = server.address();
            resolve({ server, port: p, apiBase: `http://127.0.0.1:${p}`, requests, close: () => new Promise((r) => { server.closeAllConnections(); server.close(r); }) });
        });
    });
}

module.exports = { startMockLlm };
