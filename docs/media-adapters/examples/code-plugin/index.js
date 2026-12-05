// Install and enable this directory as an existing OpenClaw-compatible plugin.
// Adapt the endpoint/signing code to your service; credentials arrive only during execution.
const descriptor = {
    schemaVersion: 1, id: 'example-code-image', name: '代码图片适配示例', version: '1.0.0', kind: 'plugin', pluginId: 'media-example',
    operations: { generate: { mediaType: 'image', tasks: ['t2i'], parameters: { prompt: { type: 'string', required: true } }, outputsPath: '$.images' } },
};
module.exports = {
    id: 'media-example',
    register(api) {
        api.registerMediaAdapter({
            describe: () => descriptor,
            async submit(operation, context, connection) {
                const response = await fetch(connection.apiBase.replace(/\/+$/, '') + '/generate', {
                    method: 'POST',
                    headers: { 'Content-Type': 'application/json', Authorization: 'Bearer ' + connection.apiKey, 'Idempotency-Key': context.requestId },
                    body: JSON.stringify({ model: context.model, prompt: context.input.prompt }),
                });
                if (!response.ok) throw new Error('Generation HTTP ' + response.status);
                return response.json(); // {images: [URL or base64 or data URL]}
            },
            // Async adapters also implement query(operation, context, connection),
            // and declare poll/taskIdPath in the descriptor. Recovery receives task/model/requestId.
            // Optional: prepare(operation, context), outputs(operation, context, connection), cancel(...).
        });
    },
};
