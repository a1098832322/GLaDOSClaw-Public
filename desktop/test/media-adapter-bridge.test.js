const test = require('node:test');
const assert = require('node:assert/strict');
const { spawn } = require('node:child_process');
const http = require('node:http');
const path = require('node:path');
const readline = require('node:readline');

test('media code adapter discovers, executes and re-registers over the actual Node bridge', { timeout: 15000 }, async () => {
    const png = 'iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mNk+A8AAQUBAScY42YAAAAASUVORK5CYII=';
    let submitted = 0;
    const server = http.createServer(async (req, res) => {
        assert.equal(req.url, '/generate'); assert.equal(req.headers.authorization, 'Bearer private-key'); assert.equal(req.headers['idempotency-key'], 'request-1');
        let body = ''; for await (const part of req) body += part;
        assert.deepEqual(JSON.parse(body), { model: 'alias', prompt: 'cat' }); submitted++;
        res.setHeader('Content-Type', 'application/json'); res.end(JSON.stringify({ images: ['data:image/png;base64,' + png] }));
    });
    await new Promise(resolve => server.listen(0, '127.0.0.1', resolve));
    const process = spawn('node', [path.resolve('src/main/resources/plugin-bridge/bridge-adapter.js'), path.resolve('docs/media-adapters/examples/code-plugin')], { stdio: ['pipe', 'pipe', 'pipe'] });
    const pending = new Map(); let sequence = 0;
    readline.createInterface({ input: process.stdout }).on('line', line => {
        const result = JSON.parse(line), waiter = pending.get(result.id);
        if (waiter) { pending.delete(result.id); result.error ? waiter.reject(new Error(result.error.message)) : waiter.resolve(result.result); }
    });
    const call = (method, params = {}) => new Promise((resolve, reject) => {
        const id = ++sequence; pending.set(id, { resolve, reject }); process.stdin.write(JSON.stringify({ id, method, params }) + '\n');
    });
    try {
        assert.equal((await call('health.ping')).pong, true);
        const packages = (await call('media.list')).packages;
        assert.equal(packages[0].kind, 'plugin'); assert.equal(packages[0].pluginId, 'media-example');
        assert.equal(JSON.stringify(packages).includes('private-key'), false);
        const context = { model: 'alias', requestId: 'request-1', input: { prompt: 'cat' } };
        const args = { adapter: packages[0].id, operation: 'generate', context, connection: { apiBase: 'http://127.0.0.1:' + server.address().port, apiKey: 'private-key' } };
        const submittedResponse = (await call('media.submit', args)).value;
        assert.equal(submittedResponse.images.length, 1); assert.equal(submitted, 1);
        assert.deepEqual((await call('media.outputs', { ...args, context: { ...context, response: submittedResponse } })).value, submittedResponse);
        await call('config.set', { config: {} });
        assert.equal((await call('media.list')).packages.length, 1);
        assert.equal((await call('media.cancel', args)).value, null);
    } finally { process.kill(); server.close(); }
});
