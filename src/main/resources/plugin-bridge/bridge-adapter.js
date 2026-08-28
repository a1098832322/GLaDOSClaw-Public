/**
 * GLaDOS OpenClaw plugin bridge.
 *
 * This process hosts the OpenClaw plugin runtime contract and forwards
 * normalized channel events/messages to Java over JSON lines. It intentionally
 * does not parse attachments or implement QQ/WeChat protocols itself.
 */
const pluginDir = process.argv[2];
if (!pluginDir) { process.stderr.write('Usage: node bridge-adapter.js <plugin-dir>\n'); process.exit(1); }

const fs = require('fs');
const path = require('path');
const { pathToFileURL } = require('url');
const absDir = path.resolve(pluginDir);
let pluginModule = null;
let loadError = null;
let pluginRegistration = null;
const channelPlugins = new Map();
const bridgeTools = [];
const bridgeHooks = new Map();
const activeAccounts = new Map();
let openclawConfig = {};

const write = (value) => {
    try {
        const seen = new WeakSet();
        const json = JSON.stringify(value, (_key, item) => {
            if (typeof item === 'bigint') return String(item);
            if (item && typeof item === 'object') {
                if (seen.has(item)) return '[Circular]';
                seen.add(item);
            }
            return item;
        });
        process.stdout.write(json + '\n');
    } catch (error) {
        // Never let a non-serializable OpenClaw runtime object terminate an
        // inbound dispatch.  The Java side consumes the normalized context;
        // it does not need the plugin's live runtime graph.
        log('ERROR', `Bridge response serialization failed: ${error?.message || error}`);
    }
};
const log = (level, message) => process.stderr.write(`[${level}] ${message}\n`);
const emit = (event, payload) => write({ event, payload });

function addTool(def, legacy = false) {
    if (typeof def === 'function') {
        try { def = def({ deliveryContext: {} }); }
        catch (e) { log('WARN', `tool factory failed: ${e.message}`); return null; }
    }
    if (!def || !def.name) return null;
    const normalized = {
        name: def.name,
        description: def.description || def.label || '',
        parameters: def.parameters || def.inputSchema || { type: 'object', properties: {} },
        _execute: def.execute,
        _legacy: legacy
    };
    if (!bridgeTools.some((t) => t.name === normalized.name)) bridgeTools.push(normalized);
    return def;
}

function createHostRuntime() {
    return {
        version: '2026.7.1',
        log: (m) => log('INFO', m), error: (m) => log('ERROR', m), warn: (m) => log('WARN', m),
        config: {
            current: () => openclawConfig,
            loadConfig: () => openclawConfig,
            replaceConfigFile: async ({ config }) => { openclawConfig = config || {}; }
        },
        state: {
            resolveStateDir: () => absDir,
            openSyncKeyedStore: () => ({ get: () => undefined, set: () => {}, delete: () => {} })
        },
        tts: { textToSpeech: async () => null },
        channel: {
            text: {
                chunkMarkdownText: (text, limit = 5000) => {
                    const output = []; let value = String(text || '');
                    while (value.length > limit) { output.push(value.slice(0, limit)); value = value.slice(limit); }
                    if (value) output.push(value); return output;
                }
            },
            routing: {
                resolveAgentRoute: ({ channel, accountId, peer }) => ({
                    agentId: 'main', accountId,
                    sessionKey: `${channel}:${accountId || 'default'}:${peer?.kind || 'direct'}:${peer?.id || 'unknown'}`
                })
            },
            reply: {
                resolveEnvelopeFormatOptions: () => ({}), formatInboundEnvelope: ({ body }) => body || '',
                resolveEffectiveMessagesConfig: () => ({ responsePrefix: '' }), finalizeInboundContext: (ctx) => ctx,
                dispatchReplyWithBufferedBlockDispatcher: async ({ ctx }) => {
                    // Tencent's wechat-access plugin enters the host through
                    // dispatchReplyWithBufferedBlockDispatcher instead of the
                    // newer channel.inbound.run hook. Forward the already
                    // normalized context without interpreting its content.
                    emit('channel.inbound', {
                        ingest: {
                            id: ctx?.MessageSid || `${ctx?.From || 'wechat'}:${Date.now()}`,
                            rawText: ctx?.RawBody || '',
                            textForAgent: ctx?.Body || ''
                        },
                        context: ctx || {}
                    });
                    return {};
                }
            },
            session: {
                resolveStorePath: () => path.join(absDir, '.sessions.jsonl'),
                readSessionUpdatedAt: () => 0,
                recordInboundSession: () => {}, recordSessionMetaFromInbound: async () => {}
            },
            media: {
                saveMediaBuffer: async (buffer, mimeType, direction, fileName) => {
                    const mediaDir = path.join(absDir, '.media', direction || 'inbound');
                    fs.mkdirSync(mediaDir, { recursive: true });
                    const safeName = String(fileName || 'attachment').replace(/[^a-zA-Z0-9._-]/g, '_');
                    const target = path.join(mediaDir, `${Date.now()}-${safeName}`);
                    fs.writeFileSync(target, buffer);
                    return { path: target, mimeType };
                }
            },
            activity: { record: () => {} },
            commands: { isControlCommandMessage: () => false, resolveCommandAuthorizedFromAuthorizers: () => true },
            inbound: {
                run: async ({ adapter }) => {
                    const ingest = adapter.ingest ? adapter.ingest() : {};
                    const turn = adapter.resolveTurn ? adapter.resolveTurn() : {};
                    // `ingest.raw` is the plugin's live inbound object and may
                    // contain circular runtime state.  Only forward the
                    // normalized, JSON-facing fields required by Java.
                    const { raw: _raw, ...bridgeIngest } = ingest || {};
                    emit('channel.inbound', { ingest: bridgeIngest, context: turn.ctxPayload || turn });
                    return { handled: true };
                }
            }
        },
        events: { onAgentEvent: () => () => false }
    };
}
const hostRuntime = createHostRuntime();

function createApi() {
    return {
        registrationMode: 'full', runtime: hostRuntime, config: openclawConfig,
        logger: { info: (m) => log('INFO', m), warn: (m) => log('WARN', m), error: (m) => log('ERROR', m) },
        log: (m) => log('INFO', m), tool: (definition) => addTool(definition, true),
        registerTool: (definition, options) => {
            if (typeof definition === 'function') {
                try { definition = definition({ deliveryContext: {} }); }
                catch (e) { log('WARN', `tool factory failed: ${e.message}`); return; }
            }
            if (options?.name && definition && !definition.name) definition.name = options.name;
            addTool(definition);
        },
        hook: (event, handler) => {
            if (event && typeof handler === 'function') bridgeHooks.set(event, handler);
        },
        registerCommand: () => {},
        registerHook: (event, handler) => {
            if (event && typeof handler === 'function') bridgeHooks.set(event, handler);
        },
        registerChannel: ({ plugin }) => { if (plugin?.id) channelPlugins.set(plugin.id, plugin); }
    };
}

async function importFile(file) { return await import(pathToFileURL(file).href); }
function resolveFile(relative, baseFile) { return path.resolve(path.dirname(baseFile), relative); }

async function loadPlugin() {
    const packageJson = JSON.parse(fs.readFileSync(path.join(absDir, 'package.json'), 'utf8'));
    const openclaw = packageJson.openclaw || {};
    const entryName = (openclaw.runtimeExtensions || openclaw.extensions || [packageJson.main || 'index.js'])[0];
    const entryFile = resolveFile(entryName, path.join(absDir, 'package.json'));
    const loaded = await importFile(entryFile);
    const candidate = loaded.default || loaded;
    pluginModule = candidate;
    if (typeof candidate.register === 'function') {
        pluginRegistration = async () => candidate.register(createApi());
        await pluginRegistration();
    }
    if (typeof candidate.tools === 'function') {
        const result = await candidate.tools((definition) => ({
            ...definition,
            execute: definition.execute
        }));
        if (Array.isArray(result)) for (const definition of result) addTool(definition, true);
    }
    if (Array.isArray(candidate.toolList)) for (const definition of candidate.toolList) addTool(definition, true);
    if (candidate.plugin?.specifier) {
        const pluginFile = resolveFile(candidate.plugin.specifier, entryFile);
        const pluginMod = await importFile(pluginFile);
        const channel = pluginMod[candidate.plugin.exportName] || pluginMod.default;
        if (channel?.id) channelPlugins.set(channel.id, channel);
        if (candidate.runtime?.specifier && candidate.runtime?.exportName) {
            const runtimeFile = resolveFile(candidate.runtime.specifier, entryFile);
            const runtimeMod = await importFile(runtimeFile);
            const setRuntime = runtimeMod[candidate.runtime.exportName];
            if (typeof setRuntime === 'function') setRuntime(hostRuntime);
        }
        if (typeof candidate.registerFull === 'function') {
            pluginRegistration = async () => candidate.registerFull(createApi());
            await pluginRegistration();
        }
    }
    for (const value of Object.values(loaded)) {
        if (value?.id && value?.gateway?.startAccount) channelPlugins.set(value.id, value);
    }
    log('INFO', `OpenClaw plugin loaded: channels=${[...channelPlugins.keys()].join(',')}`);
}

function accountFor(channelId, params) {
    const cfg = params?.config || openclawConfig;
    const channelCfg = cfg.channels?.[channelId] || {};
    const accountId = params.accountId || 'default';
    const account = channelCfg.accounts?.[accountId]
        ? { ...channelCfg, ...channelCfg.accounts[accountId], accountId }
        : { ...channelCfg, accountId };
    return { cfg, accountId, account };
}

async function startChannel(params) {
    const id = params.channel, plugin = channelPlugins.get(id);
    if (!plugin?.gateway?.startAccount) throw new Error(`OpenClaw channel not found or not startable: ${id}`);
    openclawConfig = params.config || openclawConfig;
    const { cfg, accountId, account } = accountFor(id, params);
    const abortController = new AbortController(), status = { running: false };
    const ctx = {
        cfg, accountId, account, abortSignal: abortController.signal,
        channelRuntime: { runtimeContexts: { register: () => ({ release: () => {} }) } },
        setStatus: (value) => { Object.assign(status, value || {}); emit('channel.status', { channel: id, accountId, status }); },
        getStatus: () => ({ ...status }),
        log: { info: (m) => log('INFO', m), warn: (m) => log('WARN', m), error: (m) => log('ERROR', m) }
    };
    const key = `${id}:${accountId}`;
    const active = { abortController, status, promise: null };
    activeAccounts.set(key, active);
    active.promise = Promise.resolve().then(() => plugin.gateway.startAccount(ctx)).catch((error) => {
        status.running = false;
        emit('channel.status', { channel: id, accountId, status });
        emit('channel.error', { channel: id, accountId, error: String(error?.message || error) });
        log('ERROR', `${id} start failed: ${error?.stack || error}`);
    });
    return { channel: id, accountId, started: true };
}

async function stopChannel(params) {
    const accountId = params.accountId || 'default', key = `${params.channel}:${accountId}`;
    const active = activeAccounts.get(key);
    if (active) { active.abortController.abort(); activeAccounts.delete(key); }
    const plugin = channelPlugins.get(params.channel);
    if (plugin?.gateway?.stopAccount) await plugin.gateway.stopAccount({ accountId, cfg: params.config || openclawConfig });
    return { channel: params.channel, stopped: true };
}

async function sendChannel(params) {
    const plugin = channelPlugins.get(params.channel);
    if (!plugin?.outbound?.sendText) throw new Error(`OpenClaw channel has no text sender: ${params.channel}`);
    openclawConfig = params.config || openclawConfig;
    const { cfg, accountId } = accountFor(params.channel, params);
    return await plugin.outbound.sendText({ cfg, to: params.to, text: params.text || '', accountId, replyToId: params.replyToId });
}

const handlers = {
    'health.ping': async () => {
        if (loadError) throw new Error(loadError);
        if (!pluginModule) throw new Error('OpenClaw plugin module was not loaded');
        return { pong: true, node: process.version, plugin: pluginModule?.id || pluginModule?.name };
    },
    'tool.list': async () => ({ tools: bridgeTools.map(t => ({ name: t.name, description: t.description, parameters: t.parameters })) }),
    'tool.execute': async (params) => {
        const tool = bridgeTools.find(t => t.name === params.tool);
        if (!tool) throw new Error(`Tool not found: ${params.tool}`);
        if (typeof tool._execute !== 'function') throw new Error(`Tool has no execute function: ${params.tool}`);
        const value = tool._legacy
            ? await tool._execute(params.args || {}, openclawConfig)
            : await tool._execute('', params.args || {});
        return { content: typeof value === 'string' ? value : JSON.stringify(value) };
    },
    'hook.invoke': async (params) => {
        const handler = bridgeHooks.get(params.event) || bridgeHooks.get('*');
        if (typeof handler !== 'function') return { action: 'allow' };
        const result = await handler(params);
        return result && typeof result === 'object' ? result : { action: 'allow' };
    },
    'config.get': async () => ({ config: openclawConfig }),
    'config.set': async (params) => {
        openclawConfig = params.config || {};
        if (pluginRegistration) await pluginRegistration();
        return { config: openclawConfig };
    },
    'channel.list': async () => ({ channels: [...channelPlugins.entries()].map(([id, p]) => ({
        id, meta: p.meta || {}, capabilities: p.capabilities || {}, configSchema: p.configSchema || null
    })) }),
    'channel.start': startChannel, 'channel.stop': stopChannel, 'channel.send': sendChannel
};

(async () => {
    try { await loadPlugin(); } catch (e) {
        loadError = String(e?.message || e);
        log('ERROR', `Failed to load OpenClaw plugin: ${e.stack || e}`);
    }
    const readline = require('readline');
    const rl = readline.createInterface({ input: process.stdin, terminal: false });
    rl.on('line', async (line) => {
        let req;
        try { req = JSON.parse(line); const handler = handlers[req.method];
            if (!handler) return write({ id: req.id, error: { code: -32601, message: `Unknown method: ${req.method}` } });
            write({ id: req.id, result: await handler(req.params || {}) });
        } catch (e) { write({ id: req?.id, error: { code: -32000, message: String(e?.message || e) } }); }
    });
    log('INFO', `Bridge adapter started for: ${absDir}`);
})();
