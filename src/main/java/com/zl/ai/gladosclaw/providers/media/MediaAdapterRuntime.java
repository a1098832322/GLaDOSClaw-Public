package com.zl.ai.gladosclaw.providers.media;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.*;
import com.zl.ai.gladosclaw.config.ModelsConfig;
import com.zl.ai.gladosclaw.config.ProvidersConfig;
import com.zl.ai.gladosclaw.providers.*;
import com.zl.ai.gladosclaw.providers.imagetask.*;
import com.zl.ai.gladosclaw.runtime.CancellationToken;
import com.zl.ai.gladosclaw.tools.GeneratedImageStore;
import com.zl.ai.gladosclaw.tools.GeneratedVideoStore;
import okhttp3.*;

import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.CancellationException;

/** Executes HTTP, workflow and code packages with the same task and output semantics. */
public final class MediaAdapterRuntime {
    private final TaskHttpClient http;
    private final MediaAdapterPlugins plugins;
    public MediaAdapterRuntime() { this(new TaskHttpClient(), new MediaAdapterPlugins()); }
    public MediaAdapterRuntime(TaskHttpClient http, MediaAdapterPlugins plugins) { this.http = http; this.plugins = plugins; }

    public ImageGenerationResult image(ImageGenerationRequest request, ModelsConfig.ModelDefinition model,
                                       ProvidersConfig.ProviderConfig provider, CancellationToken token,
                                       ImagePhaseListener listener) throws Exception {
        var outputs = execute(MediaAdapterInputs.image(request), model, provider, token, listener, null, null);
        return new ImageGenerationResult(outputs.stream().map(o -> new ImageGenerationResult.ImageOutput(o.mime, o.base64)).toList(), model.getModel(), null);
    }

    public VideoGenerationResult video(VideoGenerationRequest request, ModelsConfig.ModelDefinition model,
                                       ProvidersConfig.ProviderConfig provider, CancellationToken token,
                                       ImagePhaseListener listener, String taskId) throws Exception {
        var outputs = execute(MediaAdapterInputs.video(request), model, provider, token, listener, taskId, request.getRecoverySnapshot());
        return new VideoGenerationResult(outputs.stream().map(o -> new VideoGenerationResult.VideoOutput(o.mime, o.base64)).toList(), model.getModel(), null);
    }

    public ImageGenerationResult recoverImage(MediaTaskSnapshot snapshot, ProvidersConfig.ProviderConfig provider,
                                               CancellationToken token, ImagePhaseListener listener) throws Exception {
        var model = new ModelsConfig.ModelDefinition(); model.setType("image"); model.setProvider(snapshot.getProvider()); model.setModel(snapshot.getModel());
        MediaAdapterModels.apply(model, snapshot.getBinding());
        var outputs = execute(MediaAdapterCatalog.JSON.createObjectNode(), model, provider, token, listener, snapshot.getTask().path("id").asText(), snapshot);
        return new ImageGenerationResult(outputs.stream().map(o -> new ImageGenerationResult.ImageOutput(o.mime, o.base64)).toList(), model.getModel(), null);
    }

    public ObjectNode preview(ObjectNode input, ModelsConfig.ModelDefinition model, ProvidersConfig.ProviderConfig provider) {
        var binding = model.getMediaAdapter();
        var op = binding.selected();
        ObjectNode context = context(MediaAdapterInputs.validate(op, input), model.getModel());
        ObjectNode preview = MediaAdapterCatalog.JSON.createObjectNode();
        preview.put("adapter", binding.getId()); preview.put("version", binding.getSnapshot().getVersion());
        preview.put("operation", binding.getOperation()); preview.put("kind", binding.getSnapshot().getKind());
        preview.put("networkSent", false);
        preview.set("parameters", redact(context.path("input")));
        preview.set("prepare", MediaAdapterCatalog.JSON.valueToTree(op.getPrepare()));
        preview.set("submit", redact(MediaAdapterCatalog.JSON.valueToTree(op.getSubmit())));
        preview.put("note", "上传结果和任务 ID 在执行时解析；预览不发送网络请求");
        return preview;
    }

    /** Validate without generating. Only an explicitly declared GET/HEAD probe may use the network. */
    public ObjectNode check(ModelsConfig.ModelDefinition model, ProvidersConfig.ProviderConfig provider) throws Exception {
        var binding = model.getMediaAdapter(); var pack = binding.getSnapshot();
        MediaAdapterCatalog.validate(pack, "builtin".equals(pack.getKind()));
        if (provider == null || provider.getApiBase() == null || provider.getApiBase().isBlank())
            throw new IllegalArgumentException("供应商 API 地址不能为空");
        TaskHttpClient.parseUri(provider.getApiBase(), "供应商地址");
        if ("plugin".equals(pack.getKind())) plugins.require(binding);
        boolean network = binding.selected().getProbe() != null;
        if (network) send(binding.selected().getProbe(), context(MediaAdapterCatalog.JSON.createObjectNode(), model.getModel()),
                provider, pack, policy(provider, pack), new CancellationToken(), System.currentTimeMillis() + 15_000);
        var result = MediaAdapterCatalog.JSON.createObjectNode(); result.put("ok", true); result.put("networkSent", network);
        result.put("checkMode", network ? "connection" : "configuration");
        result.put("message", network ? "适配配置及声明的连通检查通过，未发起生成" : "适配配置检查通过；该适配包未声明连通检查，未发起生成");
        return result;
    }

    private List<Output> execute(ObjectNode supplied, ModelsConfig.ModelDefinition original,
                                 ProvidersConfig.ProviderConfig originalProvider, CancellationToken suppliedToken,
                                 ImagePhaseListener listener, String recoveredTaskId, MediaTaskSnapshot recovery) throws Exception {
        var model = MediaAdapterCatalog.copy(original, ModelsConfig.ModelDefinition.class);
        var provider = MediaAdapterCatalog.copy(originalProvider, ProvidersConfig.ProviderConfig.class);
        var binding = model.getMediaAdapter(); var pack = binding.getSnapshot(); var op = binding.selected();
        MediaAdapterCatalog.validate(pack, false);
        ObjectNode input = recoveredTaskId == null ? MediaAdapterInputs.validate(op, supplied) : supplied;
        ObjectNode context = context(input, model.getModel());
        CancellationToken token = suppliedToken == null ? new CancellationToken() : suppliedToken;
        if (recovery != null && recovery.getRequestId() != null) context.put("requestId", recovery.getRequestId());
        var connection = new MediaAdapterPlugin.Connection(provider.getApiBase(), provider.getApiKey());
        var plugin = "plugin".equals(pack.getKind()) ? plugins.require(binding) : null;
        var policy = policy(provider, pack);
        long deadline = System.currentTimeMillis() + op.getTimeoutMs();
        boolean sent = recoveredTaskId != null;
        boolean created = recoveredTaskId != null;
        try {
            token.throwIfCancelled();
            if (recoveredTaskId != null) {
                ObjectNode task = context.putObject("task"); task.put("id", recoveredTaskId);
                if (recovery != null && recovery.getTask() != null) context.set("task", recovery.getTask().deepCopy());
                // Recovery may only refer to task.id, model and requestId; it never repeats prepare/submit.
            } else {
                phase(listener, "PREPARING", "正在准备素材");
                if (plugin != null) context.set("prepared", plugin.prepare(binding.getOperation(), context.deepCopy()));
                else {
                    checkWorkflowDependencies(op, provider, pack, policy, token, deadline);
                    for (var step : op.getPrepare()) context.withObject("/steps").set(step.getId(), send(step, context, provider, pack, policy, token, deadline));
                    bindWorkflow(op, context);
                }
                phase(listener, "SUBMITTING", "正在提交生成任务");
                // From this point an ambiguous transport failure must never trigger a second generation.
                if (listener != null) listener.onMediaTaskSnapshot(snapshot(model, provider, context));
                sent = true;
                JsonNode response = plugin != null ? plugin.submit(binding.getOperation(), context.deepCopy(), connection, token)
                        : send(op.getSubmit(), context, provider, pack, policy, token, deadline);
                context.set("response", response);
                context.withObject("/steps").set("submit", response);
                if (op.getPoll() != null) {
                    JsonNode id = JsonFieldPath.parse(op.getTaskIdPath()).resolve(response);
                    if (!id.isValueNode() || id.isNull() || id.asText().isBlank()) throw new IOException("提交响应缺少任务 ID");
                    ObjectNode task = context.putObject("task"); task.put("id", id.asText());
                    task.set("response", response);
                    if (MediaAdapterCatalog.JSON.writeValueAsBytes(task).length > 64 * 1024) throw failure(ImageTaskState.PERSISTENCE_FAILED, ImageTaskException.Phase.SUBMIT, "任务恢复信息超过大小上限");
                    if (listener != null) listener.onMediaTaskSnapshot(snapshot(model, provider, context));
                    created = true;
                    if (listener != null) listener.onVideoSubmitted(id.asText(), context.path("requestId").asText(), model.getModel());
                }
            }
            if (op.getPoll() != null) {
                phase(listener, "WAITING", "等待生成结果");
                boolean completed = false;
                for (int attempt = 0; attempt < op.getPoll().getMaxAttempts() && System.currentTimeMillis() < deadline; attempt++) {
                    token.throwIfCancelled();
                    JsonNode response = plugin != null ? plugin.query(binding.getOperation(), context.deepCopy(), connection, token)
                            : send(op.getPoll().getRequest(), context, provider, pack, policy, token, deadline);
                    context.set("response", response); context.withObject("/steps").set("poll", response);
                    JsonNode state = MediaResultPath.resolve(op.getPoll().getStatusPath(), response, context);
                    String status = state.isMissingNode() || state.isNull() ? Objects.toString(op.getPoll().getMissingStatus(), "") : state.asText("");
                    if (contains(op.getPoll().getSuccess(), status)) { completed = true; break; }
                    if (contains(op.getPoll().getFailure(), status)) throw failure(ImageTaskState.TASK_FAILED, ImageTaskException.Phase.TASK, "供应商任务失败：" + status);
                    if (!contains(op.getPoll().getPending(), status)) throw failure(ImageTaskState.POLL_FAILED, ImageTaskException.Phase.POLL, "供应商返回了未声明的任务状态");
                    sleep(op.getPoll().getIntervalMs(), token, deadline);
                }
                if (!completed) throw failure(ImageTaskState.TIMEOUT, ImageTaskException.Phase.TIMEOUT, "生成等待超时，可查询原任务继续获取结果");
            }
            JsonNode response = context.path("response");
            if (plugin != null) response = plugin.outputs(binding.getOperation(), context.deepCopy(), connection, token);
            else if (op.getResult() != null) response = send(op.getResult(), context, provider, pack, policy, token, deadline);
            JsonNode result = MediaResultPath.resolve(op.getOutputsPath(), response, context);
            phase(listener, "DOWNLOADING", "正在保存生成结果");
            List<Output> outputs = new ArrayList<>();
            collect(result, outputs, op, provider, policy, token, deadline, listener);
            if (outputs.isEmpty()) throw failure(ImageTaskState.RESULT_INVALID, ImageTaskException.Phase.RESULT, "生成响应没有声明路径中的有效产物");
            return outputs;
        } catch (CancellationException e) {
            if (created) {
                try {
                    if (plugin != null) plugin.cancel(binding.getOperation(), context.deepCopy(), connection);
                    else if (op.getCancel() != null) send(op.getCancel(), context, provider, pack, policy, new CancellationToken(), System.currentTimeMillis() + 10_000);
                } catch (Exception ignored) { /* local cancellation must complete even if upstream cannot cancel */ }
            }
            throw e;
        } catch (ImageTaskException e) { throw e;
        } catch (Exception e) {
            if (!created && e instanceof HttpFailure status && status.code >= 400 && status.code < 500)
                throw failure(ImageTaskState.SUBMIT_FAILED, ImageTaskException.Phase.SUBMIT, "供应商拒绝提交：HTTP " + status.code);
            if (sent) throw failure(created ? ImageTaskState.POLL_FAILED : ImageTaskState.SUBMISSION_UNKNOWN,
                    created ? ImageTaskException.Phase.POLL : ImageTaskException.Phase.SUBMIT,
                    created ? "任务已提交，获取结果失败；可恢复查询原任务" : "提交结果未知，未自动重复提交，请核对供应商任务记录");
            throw e;
        }
    }

    private JsonNode send(MediaAdapterPack.Step step, ObjectNode context, ProvidersConfig.ProviderConfig provider,
                          MediaAdapterPack pack, TaskHttpClient.HostPolicy policy, CancellationToken token, long deadline) throws Exception {
        token.throwIfCancelled();
        String path = MediaTemplate.text(step.getPath(), context, true);
        URI base = TaskHttpClient.parseUri(provider.getApiBase(), "供应商地址");
        URI uri = path.startsWith("http://") || path.startsWith("https://") ? TaskHttpClient.parseUri(path, "接口地址")
                : URI.create(provider.getApiBase().replaceAll("/+$", "") + "/" + path.replaceAll("^/+", ""));
        Map<String, String> headers = new LinkedHashMap<>();
        step.getHeaders().forEach((key, value) -> headers.put(key, MediaTemplate.text(value, context, false)));
        // Credentials only go to the configured origin, never to an output CDN.
        if (sameOrigin(base, uri) && !pack.getAuthHeader().isBlank() && provider.getApiKey() != null && !provider.getApiKey().isBlank())
            headers.put(pack.getAuthHeader(), pack.getAuthPrefix() + provider.getApiKey());
        headers.put("Idempotency-Key", context.path("requestId").asText());
        byte[] body = null;
        if (!step.getFiles().isEmpty() || !step.getForm().isEmpty()) {
            MultipartBody.Builder multipart = new MultipartBody.Builder().setType(MultipartBody.FORM);
            for (var field : step.getForm().entrySet()) multipart.addFormDataPart(field.getKey(), MediaTemplate.text(field.getValue(), context, false));
            for (var field : step.getFiles().entrySet()) {
                String value = MediaTemplate.text(field.getValue(), context, false);
                int split = value.indexOf(";base64,");
                if (!value.startsWith("data:") || split < 5) throw new IllegalArgumentException("上传素材需要 data URL，请先在客户端上传素材");
                byte[] bytes = Base64.getDecoder().decode(value.substring(split + 8));
                multipart.addFormDataPart(field.getKey(), "input", RequestBody.create(bytes, MediaType.parse(value.substring(5, split))));
            }
            MultipartBody built = multipart.build(); var buffer = new okio.Buffer(); built.writeTo(buffer);
            body = buffer.readByteArray(); headers.put("Content-Type", built.contentType().toString());
        } else if (step.getBody() != null) {
            body = MediaAdapterCatalog.JSON.writeValueAsBytes(MediaTemplate.render(step.getBody(), context));
            headers.put("Content-Type", "application/json");
        }
        var response = http.send(uri, step.getMethod(), headers, body, policy, 2 * 1024 * 1024, deadline, token);
        if (response.status() < 200 || response.status() >= 300) throw new HttpFailure(response.status());
        if (response.body().length == 0) return MediaAdapterCatalog.JSON.createObjectNode();
        return MediaAdapterCatalog.JSON.readTree(response.body());
    }

    private void checkWorkflowDependencies(MediaAdapterPack.Operation op, ProvidersConfig.ProviderConfig provider,
                                            MediaAdapterPack pack,
                                            TaskHttpClient.HostPolicy policy, CancellationToken token, long deadline) throws Exception {
        if (op.getWorkflow() == null || op.getRequiredNodes().isEmpty()) return;
        URI uri = URI.create(provider.getApiBase().replaceAll("/+$", "") + "/object_info");
        Map<String, String> headers = new LinkedHashMap<>();
        if (!pack.getAuthHeader().isBlank() && provider.getApiKey() != null && !provider.getApiKey().isBlank())
            headers.put(pack.getAuthHeader(), pack.getAuthPrefix() + provider.getApiKey());
        var response = http.get(uri, headers, policy, 2 * 1024 * 1024, deadline, token);
        if (response.status() != 200) throw new IOException("无法检查工作流节点依赖");
        JsonNode nodes = MediaAdapterCatalog.JSON.readTree(response.body());
        for (String node : op.getRequiredNodes()) if (!nodes.has(node)) throw new IllegalArgumentException("工作流缺少节点：" + node);
    }

    private static void bindWorkflow(MediaAdapterPack.Operation op, ObjectNode context) {
        if (op.getWorkflow() == null) return;
        ObjectNode workflow = ((ObjectNode) op.getWorkflow()).deepCopy();
        for (var binding : op.getBindings().entrySet()) {
            String pointer = binding.getKey(); int separator = pointer.lastIndexOf('/');
            JsonNode parent = workflow.at(pointer.substring(0, separator));
            if (!parent.isObject()) throw new IllegalArgumentException("工作流绑定位置不存在：" + pointer);
            String field = pointer.substring(separator + 1).replace("~1", "/").replace("~0", "~");
            JsonNode value = MediaTemplate.render(TextNode.valueOf(binding.getValue()), context);
            if (value.isMissingNode()) throw new IllegalArgumentException("工作流绑定缺少输入：" + pointer);
            ((ObjectNode) parent).set(field, value);
        }
        context.set("workflow", MediaTemplate.render(workflow, context));
    }

    private void collect(JsonNode node, List<Output> outputs, MediaAdapterPack.Operation op,
                         ProvidersConfig.ProviderConfig provider, TaskHttpClient.HostPolicy policy,
                         CancellationToken token, long deadline, ImagePhaseListener listener) throws Exception {
        if (node.isMissingNode() || node.isNull()) return;
        if (node.isObject() && op.getOutputUrlTemplate() != null) {
            var context = MediaAdapterCatalog.JSON.createObjectNode(); context.set("output", node);
            node = TextNode.valueOf(MediaTemplate.text(op.getOutputUrlTemplate(), context, true));
        }
        if (node.isContainerNode()) { for (JsonNode child : node) collect(child, outputs, op, provider, policy, token, deadline, listener); return; }
        if (!node.isTextual()) throw new IOException("产物路径必须指向 URL、base64 或它们的数组");
        token.throwIfCancelled();
        if (outputs.size() >= 20) throw new IOException("产物数量超过 20");
        String value = node.asText(); byte[] bytes; String mime = op.getOutputMimeType();
        boolean url = value.startsWith("http://") || value.startsWith("https://") || value.startsWith("/");
        boolean data = value.startsWith("data:");
        if (!("auto".equals(op.getOutputEncoding()) || ("url".equals(op.getOutputEncoding()) && url)
                || ("data_url".equals(op.getOutputEncoding()) && data) || ("base64".equals(op.getOutputEncoding()) && !url && !data)))
            throw failure(ImageTaskState.RESULT_INVALID, ImageTaskException.Phase.RESULT, "产物编码不符合适配包声明");
        long max = "video".equals(op.getMediaType()) ? GeneratedVideoStore.MAX_BYTES : GeneratedImageStore.MAX_BYTES;
        if (value.startsWith("http://") || value.startsWith("https://") || value.startsWith("/")) {
            URI uri = value.startsWith("/") ? URI.create(provider.getApiBase()).resolve(value) : TaskHttpClient.parseUri(value, "产物地址");
            if (listener != null && "video".equals(op.getMediaType())) {
                listener.onVideoResultAvailable(uri.getHost(), Integer.toHexString(value.hashCode()), null);
                listener.onVideoDownloadAttempt(1);
            }
            var response = http.get(uri, Map.of(), policy, max, deadline, token);
            if (response.status() < 200 || response.status() >= 300) throw failure(ImageTaskState.DOWNLOAD_FAILED, ImageTaskException.Phase.DOWNLOAD, "产物下载 HTTP " + response.status());
            bytes = response.body();
        } else {
            if (value.startsWith("data:")) {
                int split = value.indexOf(";base64,");
                if (split < 5) throw new IOException("产物 data URL 格式错误");
                mime = value.substring(5, split); value = value.substring(split + 8);
            }
            if ((long) value.length() * 3 / 4 > max + 2) throw new IOException("产物超过大小上限");
            bytes = Base64.getDecoder().decode(value);
        }
        if (bytes.length > max) throw new IOException("产物超过大小上限");
        if ("image".equals(op.getMediaType())) {
            String detected = null;
            for (String candidate : List.of("image/png", "image/jpeg", "image/webp", "image/gif")) if (GeneratedImageStore.matchesFormat(bytes, candidate)) { detected = candidate; break; }
            if (detected == null) throw failure(ImageTaskState.RESULT_INVALID, ImageTaskException.Phase.RESULT, "产物不是有效图片");
            mime = detected;
        } else {
            if (mime == null) mime = "video/mp4";
            if (!GeneratedVideoStore.matchesVideoFormat(bytes, mime)) throw failure(ImageTaskState.RESULT_INVALID, ImageTaskException.Phase.RESULT, "产物不是声明格式的视频");
        }
        outputs.add(new Output(mime, Base64.getEncoder().encodeToString(bytes)));
    }

    private static MediaTaskSnapshot snapshot(ModelsConfig.ModelDefinition model, ProvidersConfig.ProviderConfig provider, ObjectNode context) {
        var snapshot = new MediaTaskSnapshot(); snapshot.setBinding(model.getMediaAdapter());
        snapshot.setProvider(model.getProvider()); snapshot.setApiBase(provider.getApiBase()); snapshot.setModel(model.getModel());
        snapshot.setRequestId(context.path("requestId").asText()); snapshot.setTask(context.get("task"));
        return snapshot;
    }

    private static TaskHttpClient.HostPolicy policy(ProvidersConfig.ProviderConfig provider, MediaAdapterPack pack) throws IOException {
        URI base = TaskHttpClient.parseUri(provider.getApiBase(), "供应商地址");
        Set<String> hosts = new HashSet<>(pack.getAllowedHosts()); hosts.add(base.getHost());
        // Only an explicitly configured local/private provider is trusted for private-network access.
        Set<String> trusted = new HashSet<>();
        if (ImageGenerationService.isLoopback(provider.getApiBase()) || base.getHost().matches("(?:10\\..*|192\\.168\\..*|172\\.(?:1[6-9]|2[0-9]|3[01])\\..*)")) trusted.add(base.getHost().toLowerCase(Locale.ROOT));
        return new TaskHttpClient.HostPolicy(hosts, trusted, "http".equalsIgnoreCase(base.getScheme()));
    }

    private static boolean sameOrigin(URI a, URI b) { return Objects.equals(a.getScheme(), b.getScheme()) && Objects.equals(a.getHost(), b.getHost()) && port(a) == port(b); }
    private static int port(URI uri) { return uri.getPort() >= 0 ? uri.getPort() : "https".equals(uri.getScheme()) ? 443 : 80; }
    private static ObjectNode context(ObjectNode input, String model) {
        ObjectNode context = MediaAdapterCatalog.JSON.createObjectNode(); context.set("input", input);
        context.put("model", model); context.put("requestId", UUID.randomUUID().toString()); context.putObject("steps"); return context;
    }
    private static boolean contains(List<String> list, String state) { return list.stream().anyMatch(s -> s.equalsIgnoreCase(state)); }
    private static void phase(ImagePhaseListener listener, String phase, String label) { if (listener != null) listener.onPhase(phase, label); }
    private static void sleep(long millis, CancellationToken token, long deadline) throws InterruptedException {
        long end = Math.min(deadline, System.currentTimeMillis() + millis);
        while (System.currentTimeMillis() < end) { token.throwIfCancelled(); Thread.sleep(Math.min(100, Math.max(1, end - System.currentTimeMillis()))); }
    }
    private static ImageTaskException failure(ImageTaskState state, ImageTaskException.Phase phase, String message) { return new ImageTaskException(state, phase, message); }
    private static JsonNode redact(JsonNode node) {
        if (node.isTextual() && (node.asText().startsWith("data:") || node.asText().length() > 256)) return TextNode.valueOf("[素材或长文本]");
        if (node.isObject()) { ObjectNode result = MediaAdapterCatalog.JSON.createObjectNode(); node.fields().forEachRemaining(e -> result.set(e.getKey(), redact(e.getValue()))); return result; }
        if (node.isArray()) { ArrayNode result = MediaAdapterCatalog.JSON.createArrayNode(); node.forEach(n -> result.add(redact(n))); return result; }
        return node.deepCopy();
    }
    private record Output(String mime, String base64) {}
    private static final class HttpFailure extends IOException {
        private final int code;
        private HttpFailure(int code) { super("媒体接口 HTTP " + code); this.code = code; }
    }
}
