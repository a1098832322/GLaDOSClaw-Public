package com.zl.ai.gladosclaw.providers.media;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.zl.ai.gladosclaw.config.*;
import com.zl.ai.gladosclaw.providers.imagetask.JsonFieldPath;

import java.util.*;

/** Built-ins and imported packages share the same binding and validation path. */
public final class MediaAdapterCatalog {
    public static final ObjectMapper JSON = new ObjectMapper();
    private static final Map<String, MediaAdapterPack> BUILTINS = loadBuiltins();
    private final ModelsConfig models;
    private final MediaAdapterPlugins plugins;

    public MediaAdapterCatalog(ModelsConfig models) { this(models, new MediaAdapterPlugins()); }
    public MediaAdapterCatalog(ModelsConfig models, MediaAdapterPlugins plugins) { this.models = models; this.plugins = plugins; }

    private static Map<String, MediaAdapterPack> loadBuiltins() {
        try (var stream = MediaAdapterCatalog.class.getResourceAsStream("/media-adapters/builtin.json")) {
            MediaAdapterPack[] packs = JSON.readValue(stream, MediaAdapterPack[].class);
            Map<String, MediaAdapterPack> result = new LinkedHashMap<>();
            for (var pack : packs) result.put(pack.getId(), pack);
            return Collections.unmodifiableMap(result);
        } catch (Exception e) { throw new ExceptionInInitializerError(e); }
    }

    public List<MediaAdapterPack> list() {
        Map<String, MediaAdapterPack> all = new LinkedHashMap<>(BUILTINS);
        all.putAll(models.getAdapterPackages());
        for (var pack : plugins.list()) all.put(pack.getId(), pack);
        return all.values().stream().map(p -> copy(p, MediaAdapterPack.class)).toList();
    }

    public MediaAdapterPack get(String id) {
        for (var pack : plugins.list()) if (pack.getId().equals(id)) return pack;
        var pack = BUILTINS.containsKey(id) ? BUILTINS.get(id) : models.getAdapterPackages().get(id);
        if (pack == null) throw new IllegalArgumentException("未找到媒体适配包：" + id);
        return copy(pack, MediaAdapterPack.class);
    }

    public boolean builtin(String id) { return BUILTINS.containsKey(id); }

    public void save(MediaAdapterPack pack) {
        validate(pack, false);
        if (builtin(pack.getId())) throw new IllegalArgumentException("内置适配包不可覆盖，请使用新的 id");
        var old = models.getAdapterPackages().get(pack.getId());
        if (old != null && old.getVersion().equals(pack.getVersion())
                && !JSON.valueToTree(old).equals(JSON.valueToTree(pack))) {
            throw new IllegalArgumentException("修改适配包内容时必须提升适配包版本");
        }
        models.getAdapterPackages().put(pack.getId(), copy(pack, MediaAdapterPack.class));
    }

    public MediaAdapterBinding bind(String id, String operation, String modelType) {
        var binding = new MediaAdapterBinding();
        binding.setId(id); binding.setOperation(operation); binding.setSnapshot(get(id));
        var selected = binding.selected();
        if (!(selected.getMediaType().equals(modelType)
                || ("multimodal".equals(modelType) && "image".equals(selected.getMediaType())))) {
            throw new IllegalArgumentException("适配包操作与模型类型不匹配");
        }
        return binding;
    }

    public static <T> T copy(Object value, Class<T> type) { return JSON.convertValue(value, type); }

    public static void validate(MediaAdapterPack pack, boolean internal) {
        try { validateFields(pack, internal); }
        catch (NullPointerException error) { throw new IllegalArgumentException("适配包配置字段不可为 null", error); }
    }

    private static void validateFields(MediaAdapterPack pack, boolean internal) {
        require(pack != null && pack.getSchemaVersion() == 1, "适配包 schemaVersion 必须为 1");
        require(pack.getId() != null && pack.getId().matches("[A-Za-z0-9][A-Za-z0-9._-]{0,79}"), "适配包 id 格式无效");
        require(pack.getName() != null && !pack.getName().isBlank(), "适配包 name 不能为空");
        require(pack.getVersion() != null && pack.getVersion().matches("\\d+\\.\\d+\\.\\d+(?:-[A-Za-z0-9.-]+)?"), "适配包 version 必须为 SemVer");
        require(Set.of("http", "workflow", "plugin").contains(pack.getKind()) || (internal && "builtin".equals(pack.getKind())), "适配方式必须为 http、workflow 或 plugin");
        require(pack.getOperations() != null && !pack.getOperations().isEmpty() && pack.getOperations().size() <= 32, "适配包必须包含 1~32 个操作");
        require(pack.getAllowedHosts() != null && pack.getAllowedHosts().size() <= 32, "allowedHosts 无效");
        require(pack.getAuthHeader() != null && pack.getAuthHeader().matches("[A-Za-z0-9-]*"), "authHeader 无效");
        require(pack.getAuthPrefix() != null && !pack.getAuthPrefix().contains("\n") && !pack.getAuthPrefix().contains("\r"), "authPrefix 无效");
        for (var host : pack.getAllowedHosts()) require(host != null && host.matches("(?:\\*\\.)?[A-Za-z0-9.-]+"), "allowedHosts 只允许主机名");
        if ("plugin".equals(pack.getKind())) require(pack.getPluginId() != null && pack.getPluginId().matches("[A-Za-z0-9._-]+"), "代码适配包必须声明 pluginId");
        for (var entry : pack.getOperations().entrySet()) {
            require(entry.getKey().matches("[A-Za-z0-9_-]{1,64}"), "操作 id 格式无效");
            var op = entry.getValue();
            require(op != null && Set.of("image", "video").contains(op.getMediaType()), "操作 mediaType 必须为 image 或 video");
            Set<String> tasks = "image".equals(op.getMediaType()) ? Set.of("t2i", "i2i") : Set.of("t2v", "i2v", "r2v", "video_edit", "extend");
            require(op.getTasks() != null && !op.getTasks().isEmpty() && tasks.containsAll(op.getTasks()), "操作必须准确声明 tasks");
            require(op.getTimeoutMs() >= 1000 && op.getTimeoutMs() <= 3_600_000, "timeoutMs 须在 1000~3600000 之间");
            require(op.getParameters() != null && op.getParameters().size() <= 64, "parameters 数量无效");
            for (var parameter : op.getParameters().entrySet()) {
                require(parameter.getKey().matches("[A-Za-z][A-Za-z0-9_]{0,63}"), "参数名格式无效");
                require(!Set.of("task", "model", "requestId").contains(parameter.getKey()) && !MediaAdapterInputs.ROLES.contains(parameter.getKey()), "参数名与内置输入冲突");
                var p = parameter.getValue();
                require(p != null && Set.of("string", "integer", "number", "boolean", "enum").contains(p.getType()), "参数类型无效");
                require(p.getMin() == null || Double.isFinite(p.getMin()), "参数 min 必须为有限数");
                require(p.getMax() == null || Double.isFinite(p.getMax()), "参数 max 必须为有限数");
                require(p.getMin() == null || p.getMax() == null || p.getMin() <= p.getMax(), "参数范围无效");
                require(p.getValues() != null && (!"enum".equals(p.getType()) || !p.getValues().isEmpty()), "枚举参数必须声明 values");
                require(p.getMaxLength() == null || p.getMaxLength() >= 0, "maxLength 不能为负数");
                if (p.getDefaultValue() != null && !p.getDefaultValue().isNull()) MediaAdapterInputs.validateParameter(parameter.getKey(), p, p.getDefaultValue());
            }
            require(op.getInputs() != null, "inputs 不能为空");
            for (var input : op.getInputs().entrySet()) {
                require(MediaAdapterInputs.ROLES.contains(input.getKey()), "不支持的素材角色：" + input.getKey());
                var limit = input.getValue();
                require(limit != null && limit.getMimeTypes() != null, "素材类型声明无效");
                require(limit != null && limit.getMin() >= 0 && limit.getMax() >= limit.getMin() && limit.getMax() <= 20
                        && limit.getMaxBytes() > 0 && limit.getMaxBytes() <= 200L * 1024 * 1024, "素材限制无效");
            }
            require(op.getExclusiveInputs() != null, "exclusiveInputs 不能为空");
            for (var group : op.getExclusiveInputs()) require(group != null && group.size() >= 2 && MediaAdapterInputs.ROLES.containsAll(group), "互斥素材角色无效");
            if (!"builtin".equals(pack.getKind())) {
                path(op.getTaskIdPath()); MediaResultPath.validate(op.getOutputsPath());
                if (op.getOutputUrlTemplate() != null) MediaTemplate.validate(op.getOutputUrlTemplate());
                require(Set.of("auto", "url", "base64", "data_url").contains(op.getOutputEncoding()), "outputEncoding 无效");
                require(op.getPrepare() != null && op.getPrepare().size() <= 16, "prepare 最多 16 步");
                Set<String> ids = new HashSet<>();
                for (var step : op.getPrepare()) { step(step); require(ids.add(step.getId()), "准备步骤 id 重复"); }
                if (!"plugin".equals(pack.getKind())) step(op.getSubmit());
                if (op.getResult() != null) step(op.getResult());
                if (op.getCancel() != null) step(op.getCancel());
                if (op.getProbe() != null) { step(op.getProbe()); require("GET".equals(op.getProbe().getMethod()) || "HEAD".equals(op.getProbe().getMethod()), "连通检查只能使用 GET/HEAD"); }
                if (op.getPoll() != null) {
                    var poll = op.getPoll();
                    if (!"plugin".equals(pack.getKind())) { step(poll.getRequest()); require(Set.of("GET", "HEAD").contains(poll.getRequest().getMethod()), "查询步骤只能 GET/HEAD"); }
                    MediaResultPath.validate(poll.getStatusPath());
                    require(poll.getIntervalMs() >= 200 && poll.getIntervalMs() <= 30_000 && poll.getMaxAttempts() > 0 && poll.getMaxAttempts() <= 1000, "轮询间隔或次数超出范围");
                    require(poll.getSuccess() != null && !poll.getSuccess().isEmpty() && poll.getFailure() != null && poll.getPending() != null, "轮询必须声明状态集合");
                    Set<String> statuses = new HashSet<>();
                    for (var list : List.of(poll.getSuccess(), poll.getFailure(), poll.getPending()))
                        for (var state : list) require(state != null && !state.isBlank() && statuses.add(state.toLowerCase(Locale.ROOT)), "轮询状态不得重复或重叠");
                    require(poll.getMissingStatus() == null || poll.getPending().contains(poll.getMissingStatus()), "missingStatus 必须属于 pending 状态");
                    resumable(poll.getRequest(), false);
                    resumable(op.getCancel(), false);
                    resumable(op.getResult(), true);
                }
                if ("workflow".equals(pack.getKind())) {
                    require(op.getWorkflow() != null && op.getWorkflow().isObject(), "工作流适配包必须包含 API 格式 workflow 对象");
                    require(op.getRequiredNodes() != null && op.getRequiredNodes().stream().allMatch(n -> n != null && !n.isBlank()), "requiredNodes 无效");
                    require(op.getBindings() != null, "bindings 不能为空");
                    for (var binding : op.getBindings().entrySet()) { require(binding.getKey().startsWith("/"), "工作流绑定使用 JSON Pointer"); MediaTemplate.validate(binding.getValue()); }
                }
            }
        }
    }

    private static void path(String value) { JsonFieldPath.parse(value); }
    private static void resumable(MediaAdapterPack.Step step, boolean result) {
        if (step == null) return;
        String json = JSON.valueToTree(step).toString();
        var matcher = java.util.regex.Pattern.compile("\\$\\{([^{}]+)}").matcher(json);
        while (matcher.find()) {
            String expression = matcher.group(1).split("\\|", -1)[0];
            require(expression.matches("(?:task(?:[.\\[].*)?|model|requestId)")
                    || (result && expression.startsWith("steps.poll.")),
                    "查询、结果和取消步骤须使用 task / model / requestId；结果步骤也可引用 steps.poll，以支持重启恢复");
        }
    }
    private static void step(MediaAdapterPack.Step step) {
        require(step != null && step.getId() != null && step.getId().matches("[A-Za-z0-9_-]{1,48}"), "请求步骤必须包含合法 id");
        require(Set.of("GET", "POST", "PUT", "DELETE", "HEAD", "PATCH").contains(step.getMethod()), "不支持的请求方法");
        require(step.getPath() != null && !step.getPath().isBlank(), "请求 path 不能为空");
        MediaTemplate.validate(step.getPath());
        require(step.getHeaders() != null && step.getForm() != null && step.getFiles() != null, "请求字段不能为空");
        for (var header : step.getHeaders().entrySet()) {
            require(!Set.of("authorization", "x-api-key", "api-key", "x-goog-api-key", "cookie", "proxy-authorization", "host").contains(header.getKey().toLowerCase(Locale.ROOT)), "凭证通过供应商连接提供，适配包不得包含鉴权头");
            require(header.getValue() != null && !header.getValue().contains("\r") && !header.getValue().contains("\n"), "请求头无效");
            MediaTemplate.validate(header.getValue());
        }
        MediaTemplate.validateTree(step.getBody());
        step.getForm().values().forEach(MediaTemplate::validate);
        step.getFiles().values().forEach(MediaTemplate::validate);
        require(step.getBody() == null || (step.getForm().isEmpty() && step.getFiles().isEmpty()), "JSON body 与 multipart/form 不可同时配置");
    }

    static void require(boolean condition, String message) { if (!condition) throw new IllegalArgumentException(message); }
}
