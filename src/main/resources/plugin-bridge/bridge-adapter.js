/**
 * GLaDOS Plugin Bridge Adapter
 *
 * Wraps an OpenClaw-compatible plugin (defineToolPlugin export) and provides
 * a stdin/stdout JSON-RPC interface that GLaDOS PluginBridge expects.
 *
 * Usage: node bridge-adapter.js <plugin-dir>
 *
 * Protocol (stdin → stdout, one JSON per line):
 *   Request:  {"id":"...", "method":"health.ping", "params":{}}
 *   Response: {"id":"...", "result":{...}} or {"id":"...", "error":{...}}
 */

const pluginDir = process.argv[2];
if (!pluginDir) {
    process.stderr.write('Usage: node bridge-adapter.js <plugin-dir>\n');
    process.exit(1);
}

const path = require('path');
const absDir = path.resolve(pluginDir);

let pluginModule;
let bridgeTools = [];  // 从插件注册的工具列表

// ---- Load plugin ----
(function loadPlugin() {
    try {
        pluginModule = require(absDir);
    } catch (e) {
        try {
            pluginModule = require(absDir).default;
        } catch (e2) {
            process.stderr.write(`Failed to load plugin: ${e.message}\n`);
        }
    }

    if (!pluginModule) {
        process.stderr.write('FATAL: Could not load plugin module\n');
        return;
    }

    // Normalize: handle { default: {...} } CJS wrapper
    if (pluginModule.default && typeof pluginModule.default === 'object' && !pluginModule.id) {
        pluginModule = pluginModule.default;
    }

    process.stderr.write(`Plugin module loaded: id=${pluginModule.id}, name=${pluginModule.name}\n`);

    // Pattern 1: OpenClaw register() API
    if (typeof pluginModule.register === 'function') {
        try {
            const ctx = createBridgeContext();
            const result = pluginModule.register(ctx);
            // register() might return { tools: [...] } or register via ctx.tool(...)
            if (result && result.tools) bridgeTools = result.tools;
            process.stderr.write(`Registered via register(), tools: ${bridgeTools.length}\n`);
        } catch (e) {
            process.stderr.write(`register() failed: ${e.message}\n`);
        }
    }

    // Pattern 2: defineToolPlugin - tools as factory function
    if (typeof pluginModule.tools === 'function') {
        const toolFactory = createToolFactory();
        const result = pluginModule.tools(toolFactory);
        if (Array.isArray(result)) {
            for (const t of result) {
                if (t && t.name) bridgeTools.push({
                    name: t.name,
                    description: t.description || t.label || '',
                    parameters: t.parameters || { type: 'object', properties: {} },
                    _execute: t.execute
                });
            }
        }
        process.stderr.write(`Loaded via tools(), tools: ${bridgeTools.length}\n`);
    }

    // Pattern 3: Static toolList
    if (pluginModule.toolList && Array.isArray(pluginModule.toolList)) {
        for (const t of pluginModule.toolList) {
            if (!bridgeTools.find(x => x.name === t.name)) {
                bridgeTools.push(t);
            }
        }
    }
})();

// ---- JSON-RPC Handlers ----
const handlers = {
    'health.ping': async (params) => {
        return { pong: true, node: process.version, plugin: pluginModule?.id };
    },

    'tool.list': async (params) => {
        return { tools: bridgeTools.map(t => ({
            name: t.name,
            description: t.description || '',
            parameters: t.parameters || { type: 'object', properties: {} }
        })) };
    },

    'tool.execute': async (params) => {
        const toolName = params.tool;
        const args = params.args || {};
        const tool = bridgeTools.find(t => t.name === toolName);
        if (!tool) return { error: `Tool not found: ${toolName}` };

        try {
            const execute = tool._execute || tool.execute;
            if (typeof execute === 'function') {
                const output = await execute(args, pluginModule?.config || {});
                return { content: typeof output === 'string' ? output : JSON.stringify(output) };
            }
            return { error: `Tool has no execute function: ${toolName}` };
        } catch (e) {
            return { error: e.message };
        }
    },

    'config.get': async (params) => {
        return { config: pluginModule?.config || {} };
    }
};

// ---- stdin/stdout JSON-RPC loop ----
const readline = require('readline');
const rl = readline.createInterface({
    input: process.stdin,
    output: process.stdout,
    terminal: false
});

rl.on('line', async (line) => {
    try {
        const req = JSON.parse(line);
        const handler = handlers[req.method];
        if (handler) {
            const result = await handler(req.params);
            const resp = { id: req.id, result };
            process.stdout.write(JSON.stringify(resp) + '\n');
        } else {
            const resp = { id: req.id, error: { code: -32601, message: `Unknown method: ${req.method}` } };
            process.stdout.write(JSON.stringify(resp) + '\n');
        }
    } catch (e) {
        process.stderr.write(`Bridge error: ${e.message}\n`);
    }
});

process.stderr.write(`Bridge adapter started for: ${absDir}\n`);

// ---- Helpers ----
function createBridgeContext() {
    return {
        tool: (def) => {
            // def: { name, description, parameters, execute }
            if (!def || !def.name) return null;
            bridgeTools.push({
                name: def.name,
                description: def.description || def.label || '',
                parameters: def.parameters || { type: 'object', properties: {} },
                _execute: def.execute
            });
            return def;
        },
        hook: (event, handler) => {
            process.stderr.write(`Hook registered: ${event}\n`);
            // Store for future hook.invoke support
        },
        config: pluginModule?.config || {},
        logger: {
            info: (msg) => process.stderr.write(`[INFO] ${msg}\n`),
            warn: (msg) => process.stderr.write(`[WARN] ${msg}\n`),
            error: (msg) => process.stderr.write(`[ERROR] ${msg}\n`)
        }
    };
}

function createToolFactory() {
    return (def) => {
        // def is { name, label, description, parameters, execute, optional, factory }
        if (def.factory) {
            try {
                const instance = def.factory({ api: {}, toolContext: {} });
                if (instance) return instance;
            } catch (e) {
                process.stderr.write(`Factory tool failed: ${e.message}\n`);
            }
            return null;
        }
        return {
            name: def.name,
            description: def.description || def.label || '',
            parameters: def.parameters || { type: 'object', properties: {} },
            execute: def.execute,
            optional: def.optional || false
        };
    };
}
