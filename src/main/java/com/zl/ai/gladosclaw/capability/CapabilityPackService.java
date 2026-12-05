package com.zl.ai.gladosclaw.capability;

import com.zl.ai.gladosclaw.config.Config;
import com.zl.ai.gladosclaw.config.ConfigLoader;
import com.zl.ai.gladosclaw.security.AuditLog;
import com.zl.ai.gladosclaw.session.Session;
import com.zl.ai.gladosclaw.session.SessionManager;
import com.zl.ai.gladosclaw.session.SessionMetadata;
import com.zl.ai.gladosclaw.tools.ToolRegistry;
import lombok.Getter;

import java.io.File;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.Paths;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;

/** Owns pack availability, durable bindings, defaults, audits and per-turn snapshots. */
public final class CapabilityPackService {
    public static final int MAX_SESSION_PACKS = 3;
    @Getter private final Config config;
    @Getter private final SessionManager sessions;
    @Getter private final CapabilityPackRegistry registry;
    @Getter private final CapabilityPackRecommender recommender = new CapabilityPackRecommender();
    @Getter private final Path localRoot;
    private final Path configPath;
    private final Object configLock = new Object();
    private volatile Predicate<String> availableTool = name -> true;
    private volatile Predicate<String> availableSkill = name -> true;
    private volatile Map<String, List<String>> availableModels = Map.of();
    private volatile com.zl.ai.gladosclaw.mcp.MCPManager mcpManager;
    private volatile com.zl.ai.gladosclaw.agent.UserQuestionService questionService;
    private final Map<String, PackOffer> offers = new java.util.concurrent.ConcurrentHashMap<>();
    private final com.zl.ai.gladosclaw.capability.checklist.PackChecklistTracker checklistTracker =
            new com.zl.ai.gladosclaw.capability.checklist.PackChecklistTracker();
    private final com.zl.ai.gladosclaw.capability.learning.PackLearningStore learningStore;
    private final com.zl.ai.gladosclaw.capability.marketplace.PackMarketplaceService marketplaceService;
    private record PackOffer(String sessionKey, String id, String reason) {}

    public CapabilityPackService(Config config, SessionManager sessions) {
        this(config, sessions, Paths.get(System.getProperty("user.home"), ".glados", "packs"),
                Path.of(ConfigLoader.getConfigPath()));
    }

    public CapabilityPackService(Config config, SessionManager sessions, Path localRoot, Path configPath) {
        this.config = config;
        this.sessions = sessions;
        this.localRoot = localRoot.toAbsolutePath().normalize();
        this.configPath = configPath;
        this.registry = new CapabilityPackRegistry(new CapabilityPackLoader(this.localRoot));
        this.learningStore = new com.zl.ai.gladosclaw.capability.learning.PackLearningStore(this.localRoot);
        this.marketplaceService = new com.zl.ai.gladosclaw.capability.marketplace.PackMarketplaceService(config, this);
    }

    public void configureMcp(com.zl.ai.gladosclaw.mcp.MCPManager manager,
                             com.zl.ai.gladosclaw.agent.UserQuestionService questions) {
        mcpManager = manager;
        questionService = questions;
    }

    public void configureTools(ToolRegistry tools, java.util.function.Supplier<Set<String>> globalSkills) {
        if (tools != null) availableTool = name -> tools.get(name).isPresent()
                && tools.capabilityOf(name).declared();
        if (globalSkills != null) availableSkill = name -> globalSkills.get().contains(name);
    }

    /** Session bindings are ignored outside the web main chat; global defaults apply everywhere. */
    public CapabilityPackScope.Snapshot snapshot(String sessionKey) {
        registry.reloadIfChanged();
        List<String> learnedIds = new ArrayList<>();
        Map<String, SessionMetadata.CapabilityPackBinding> bindings = new LinkedHashMap<>();
        for (String id : config.getCapabilityPacks().getDefaults()) {
            bindings.put(id, new SessionMetadata.CapabilityPackBinding(id, "", "", "user", null));
        }
        if (sessionKey != null && sessionKey.startsWith("web:")) {
            SessionMetadata metadata = sessions.getOrCreate(sessionKey).getMetadata();
            if (metadata != null) {
                for (var binding : metadata.getCapabilityPacks()) bindings.put(binding.getId(), binding);
            }
        }
        List<CapabilityPackScope.Entry> resolved = new ArrayList<>();
        bindings.values().stream().sorted(Comparator.comparing(SessionMetadata.CapabilityPackBinding::getId))
                .limit(MAX_SESSION_PACKS).forEach(binding -> {
                    var loaded = registry.find(binding.getId()).orElse(null);
                    if (loaded == null || !"published".equals(loaded.manifest().getStatus())) return;
                    // Bindings persist as evidence; the immutable turn snapshot pins current version+hash.
                    resolved.add(new CapabilityPackScope.Entry(loaded, materialize(loaded),
                            sessionKey != null && sessionKey.startsWith("web:") ? binding.getMcpConsents() : Map.of(),
                            learning(loaded.manifest().getId())));
                });
        var snapshot = new CapabilityPackScope.Snapshot(resolved, true);
        prepareMcp(snapshot);
        return snapshot;
    }

    /** Evaluate only the current user turn, not historic evidence from another task. */
    public String checklistReminder(CapabilityPackScope.Snapshot snapshot, Session session, int messageStart,
                                    int toolStart, int eventStart) {
        var messages = session.getMessages();
        var tools = session.getToolCallRecords();
        var events = session.getExecutionEvents();
        var input = new com.zl.ai.gladosclaw.capability.checklist.PackChecklistEvaluator.Input(
                tools.subList(Math.min(toolStart, tools.size()), tools.size()),
                events.subList(Math.min(eventStart, events.size()), events.size()),
                messages.subList(Math.min(messageStart, messages.size()), messages.size()));
        return checklistReminder(snapshot, input);
    }

    public String learning(String id) {
        try { return learningStore.read(id); } catch (IOException e) { return ""; }
    }

    public com.zl.ai.gladosclaw.capability.learning.PackLearningStore.Result learn(
            String id, String correction, String actor) {
        var pack = registry.find(id).orElseThrow(() -> new IllegalArgumentException("能力包不存在"));
        try {
            var result = learningStore.append(pack, correction);
            if (result.appended()) AuditLog.event("capability.pack.learn", actor, id, "APPENDED");
            return result;
        } catch (IOException e) {
            throw new IllegalStateException("能力包学习记录写入失败", e);
        }
    }

    public synchronized Map<String, Object> publish(String id, boolean confirmed, String actor) {
        if (!confirmed) throw new IllegalArgumentException("发布本地包需要人工审核确认");
        var pack = registry.find(id).orElseThrow(() -> new IllegalArgumentException("能力包不存在"));
        if (pack.source() != CapabilityPack.Source.LOCAL || pack.root() == null) {
            throw new IllegalArgumentException("只能发布已校验的本地包");
        }
        var report = new PackValidator().validate(pack.root());
        if (!report.valid()) throw new IllegalArgumentException(String.join("；", report.errors()));
        try {
            Path manifestPath = pack.root().resolve("pack.json");
            var manifest = com.zl.ai.gladosclaw.web.WebUtils.MAPPER.readTree(Files.readString(manifestPath));
            ((com.fasterxml.jackson.databind.node.ObjectNode) manifest).put("status", "published");
            com.zl.ai.gladosclaw.web.WebUtils.MAPPER.writerWithDefaultPrettyPrinter().writeValue(manifestPath.toFile(), manifest);
            registry.reload();
            AuditLog.event("capability.pack.publish", actor, id, "REVIEW_CONFIRMED");
            return describe(registry.find(id).orElseThrow(), "");
        } catch (IOException e) { throw new IllegalStateException("能力包发布写入失败", e); }
    }

    public String checklistReminder(CapabilityPackScope.Snapshot snapshot,
                                    com.zl.ai.gladosclaw.capability.checklist.PackChecklistEvaluator.Input input) {
        return checklistTracker.trackAndRemind(snapshot, input);
    }

    public void learnFromCorrection(String sessionKey, String text, String actor) {
        if (sessionKey == null || !sessionKey.startsWith("web:")) return;
        for (var binding : sessionPacks(sessionKey)) {
            try { learn(binding.getId(), text, actor); } catch (RuntimeException ignored) {
                // Learning is optional and cannot interrupt the actual conversation.
            }
        }
    }

    public synchronized Map<String, Object> evaluateAb(String id, List<com.zl.ai.gladosclaw.capability.evaluation.PackAbEvaluator.TaskSpec> tasks,
            boolean confirmed, String actor, java.util.function.Function<com.zl.ai.gladosclaw.capability.evaluation.PackAbEvaluator.TaskSpec, String> baseline,
            java.util.function.Function<com.zl.ai.gladosclaw.capability.evaluation.PackAbEvaluator.TaskSpec, String> treatment,
            java.util.Map<String, double[]> scores) {
        var candidate = registry.find(id).orElseThrow(() -> new IllegalArgumentException("能力包不存在"));
        if (!"published".equals(candidate.manifest().getStatus())) {
            throw new IllegalArgumentException("A/B 发布门槛仅接受人工审核后的 published 包");
        }
        var experiment = new com.zl.ai.gladosclaw.capability.evaluation.PackAbEvaluator.Experiment(id, tasks, confirmed, null);
        var report = new com.zl.ai.gladosclaw.capability.evaluation.PackAbEvaluator().run(experiment, baseline, treatment,
                (task, base, treat) -> {
                    double[] pair = scores.get(task.id());
                    return pair == null || pair.length != 2 ? new com.zl.ai.gladosclaw.capability.evaluation.PackAbEvaluator.Score(
                            Double.NaN, Double.NaN, "需要人工评分") : new com.zl.ai.gladosclaw.capability.evaluation.PackAbEvaluator.Score(
                            pair[0], pair[1], "显式对照任务");
                });
        AuditLog.event("capability.pack.ab", actor, id, report.verdict().name());
        return Map.of("packId", report.packId(), "verdict", report.verdict().name(), "results", report.results());
    }

    public CapabilityPackScope.Snapshot singlePackSnapshot(String id) {
        var pack = registry.find(id).orElseThrow(() -> new IllegalArgumentException("能力包不存在"));
        return new CapabilityPackScope.Snapshot(List.of(new CapabilityPackScope.Entry(pack, materialize(pack), Map.of(), learning(id))), false);
    }

    public synchronized Map<String, Object> createBlueprint(String id, String blueprint, String actor) {
        if (id == null || !id.matches("[a-z0-9-]{2,32}") || registry.find(id).isPresent()
                || registry.builtinIds().contains(id)) throw new IllegalArgumentException("能力包 id 无效或已存在");
        if (blueprint == null || blueprint.isBlank() || blueprint.length() > 32_000) {
            throw new IllegalArgumentException("蓝图内容为空或超过 32000 字符");
        }
        Path target = localRoot.resolve(id).normalize();
        if (!target.startsWith(localRoot) || Files.exists(target)) throw new IllegalArgumentException("目标目录已存在");
        try {
            Files.createDirectories(target.resolve("evals"));
            Files.writeString(target.resolve("blueprint.md"), blueprint);
            Files.writeString(target.resolve("PACK.md"), "## 工作流\n待根据蓝图生成。\n## 质量标准\n待补充。\n## 常见陷阱\n待补充。\n## 交付前验收\n待补充。\n");
            Files.writeString(target.resolve("evals/cases.jsonl"), "");
            var manifest = com.zl.ai.gladosclaw.web.WebUtils.MAPPER.createObjectNode();
            manifest.put("schemaVersion", 1).put("id", id).put("version", "0.1.0").put("name", id)
                    .put("description", "待根据蓝图生成").put("icon", "cube").put("status", "draft");
            manifest.putArray("domains"); manifest.putObject("triggers").putObject("keywords").putArray("zh");
            ((com.fasterxml.jackson.databind.node.ObjectNode) manifest.path("triggers")).putArray("en");
            ((com.fasterxml.jackson.databind.node.ObjectNode) manifest.path("triggers")).putArray("patterns");
            ((com.fasterxml.jackson.databind.node.ObjectNode) manifest.path("triggers")).putArray("negative");
            ((com.fasterxml.jackson.databind.node.ObjectNode) manifest.path("triggers")).put("minScore", 2);
            manifest.putObject("requires").putArray("bins");
            ((com.fasterxml.jackson.databind.node.ObjectNode) manifest.path("requires")).putArray("python");
            ((com.fasterxml.jackson.databind.node.ObjectNode) manifest.path("requires")).putArray("tools");
            ((com.fasterxml.jackson.databind.node.ObjectNode) manifest.path("requires")).putArray("skills");
            manifest.putObject("suggests").putArray("packs"); manifest.putObject("preferences");
            manifest.putArray("checklist"); manifest.putObject("budget").put("maxPromptTokens", 1500);
            manifest.putObject("generator").put("blueprintHash", "sha256:pending").put("generatorVersion", "1")
                    .put("model", "").put("generatedAt", Instant.now().toString());
            com.zl.ai.gladosclaw.web.WebUtils.MAPPER.writerWithDefaultPrettyPrinter().writeValue(target.resolve("pack.json").toFile(), manifest);
            var report = new PackValidator().validate(target);
            registry.reload();
            AuditLog.event("capability.pack.blueprint.create", actor, id, "DRAFT_REQUIRES_GENERATION");
            return Map.of("id", id, "path", target.toString(), "status", "draft", "valid", report.valid(),
                    "errors", report.errors(), "nextStep", "使用 pack-creator 技能根据蓝图生成并校验，人工审核后发布");
        } catch (IOException e) { throw new IllegalStateException("蓝图创建失败", e); }
    }

    public com.zl.ai.gladosclaw.capability.marketplace.PackMarketplaceService marketplace() {
        return marketplaceService;
    }

    /** Connect only consented remote MCP servers; declaration alone never starts a process. */
    public void prepareMcp(CapabilityPackScope.Snapshot snapshot) {
        var manager = mcpManager;
        if (manager == null || snapshot == null) return;
        for (var entry : snapshot.packs()) {
            for (var server : PackMcpDeclaration.read(entry.pack())) {
                if (!Boolean.TRUE.equals(entry.mcpConsents().get(server.getName()))) continue;
                try {
                    manager.connectConsented(server);
                } catch (Exception e) {
                    com.zl.ai.gladosclaw.logger.GladosClawLogger.getLogger("capability")
                            .warn("Capability pack MCP unavailable", Map.of("server", server.getName(),
                                    "error", e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage()));
                }
            }
        }
    }

    public CapabilityPackScope.Snapshot currentOrEmpty() { return CapabilityPackScope.current(); }

    public synchronized List<SessionMetadata.CapabilityPackBinding> setSessionPacks(String sessionKey,
            List<SessionMetadata.CapabilityPackBinding> requested, String actor) {
        if (sessionKey == null || !sessionKey.startsWith("web:")) {
            throw new IllegalArgumentException("只有 web 会话可以启用会话级能力包");
        }
        if (requested == null || requested.size() > MAX_SESSION_PACKS) {
            throw new IllegalArgumentException("每个会话最多启用 3 个能力包");
        }
        registry.reloadIfChanged();
        Map<String, SessionMetadata.CapabilityPackBinding> unique = new LinkedHashMap<>();
        Session session = sessions.getOrCreate(sessionKey);
        SessionMetadata previous = session.getMetadata();
        Map<String, SessionMetadata.CapabilityPackBinding> old = new LinkedHashMap<>();
        if (previous != null) previous.getCapabilityPacks().forEach(binding -> old.put(binding.getId(), binding));
        for (var requestedBinding : requested) {
            if (requestedBinding == null || requestedBinding.getId() == null
                    || unique.containsKey(requestedBinding.getId())) {
                throw new IllegalArgumentException("能力包 id 无效或重复");
            }
            var pack = registry.find(requestedBinding.getId()).orElseThrow(
                    () -> new IllegalArgumentException("能力包不存在：" + requestedBinding.getId()));
            if (!"published".equals(pack.manifest().getStatus())) {
                throw new IllegalArgumentException("草稿能力包不能启用：" + pack.manifest().getId());
            }
            String enabledBy = "recommendation".equals(requestedBinding.getEnabledBy())
                    ? "recommendation" : "user";
            var before = old.get(pack.manifest().getId());
            if (before != null) enabledBy = before.getEnabledBy();
            var binding = new SessionMetadata.CapabilityPackBinding(pack.manifest().getId(),
                    pack.manifest().getVersion(), pack.contentHash(), enabledBy,
                    before == null || before.getEnabledAt() == null ? Instant.now() : before.getEnabledAt());
            binding.setMcpConsents(before == null ? Map.of() : before.getMcpConsents());
            unique.put(binding.getId(), binding);
            if (before == null) {
                AuditLog.event("capability.pack." + ("recommendation".equals(enabledBy)
                        ? "recommend.accept" : "enable"), actor, sessionKey + "/" + binding.getId(), "ALLOW");
            }
        }
        old.keySet().stream().filter(id -> !unique.containsKey(id)).forEach(id ->
                AuditLog.event("capability.pack.disable", actor, sessionKey + "/" + id, "ALLOW"));
        synchronized (session) {
            session.metadata().setCapabilityPacks(List.copyOf(unique.values()));
            sessionManagerSaveChecked(session);
        }
        return List.copyOf(unique.values());
    }

    public void dismiss(String id, String sessionKey, boolean permanent, String actor) {
        registry.find(id).orElseThrow(() -> new IllegalArgumentException("能力包不存在：" + id));
        if (permanent) {
            synchronized (configLock) {
                var values = new LinkedHashSet<>(config.getCapabilityPacks().getDismissed());
                values.add(id);
                config.getCapabilityPacks().setDismissed(List.copyOf(values));
                saveConfig();
            }
        } else if (sessionKey != null && sessionKey.startsWith("web:")) {
            Session session = sessions.getOrCreate(sessionKey);
            synchronized (session) {
                var values = new LinkedHashSet<>(session.metadata().getDismissedCapabilityPacks());
                values.add(id);
                session.metadata().setDismissedCapabilityPacks(List.copyOf(values));
                sessionManagerSaveChecked(session);
            }
        } else {
            throw new IllegalArgumentException("只有 web 会话可以忽略能力包推荐");
        }
        AuditLog.event("capability.pack.recommend.dismiss", actor, sessionKey + "/" + id,
                permanent ? "PERMANENT" : "SESSION");
    }

    public void setDefaults(List<String> ids, String actor) {
        if (ids == null || ids.size() > MAX_SESSION_PACKS || new LinkedHashSet<>(ids).size() != ids.size()) {
            throw new IllegalArgumentException("全局默认最多 3 个且不重复");
        }
        registry.reloadIfChanged();
        for (String id : ids) {
            var pack = registry.find(id).orElseThrow(() -> new IllegalArgumentException("能力包不存在：" + id));
            if (!"published".equals(pack.manifest().getStatus())) {
                throw new IllegalArgumentException("草稿能力包不能设为默认：" + id);
            }
        }
        synchronized (configLock) {
            config.getCapabilityPacks().setDefaults(ids);
            saveConfig();
        }
        AuditLog.event("capability.pack.defaults", actor, String.join(",", ids), "ALLOW");
    }

    /** Copy builtin resources without overwriting or shadowing any existing id. */
    public synchronized Map<String, Object> copyAsLocal(String id, String requestedId, String actor) throws IOException {
        var source = registry.find(id).orElseThrow(() -> new IllegalArgumentException("能力包不存在：" + id));
        if (source.source() != CapabilityPack.Source.BUILTIN) {
            throw new IllegalArgumentException("只能复制内置能力包");
        }
        String copyId = requestedId == null || requestedId.isBlank() ? id + "-local" : requestedId;
        if (!copyId.matches("[a-z0-9-]{2,32}") || registry.find(copyId).isPresent()
                || registry.builtinIds().contains(copyId)) {
            throw new IllegalArgumentException("本地包 id 无效、与内置包冲突或已存在");
        }
        Path target = localRoot.resolve(copyId).normalize();
        if (!target.startsWith(localRoot) || Files.exists(target)) {
            throw new IllegalArgumentException("目标本地包已存在");
        }
        Files.createDirectories(target);
        source.copyTo(target);
        Path manifestPath = target.resolve("pack.json");
        var manifest = com.zl.ai.gladosclaw.web.WebUtils.MAPPER.readTree(Files.readString(manifestPath));
        ((com.fasterxml.jackson.databind.node.ObjectNode) manifest).put("id", copyId).put("status", "draft");
        com.zl.ai.gladosclaw.web.WebUtils.MAPPER.writerWithDefaultPrettyPrinter().writeValue(manifestPath.toFile(), manifest);
        registry.reload();
        AuditLog.event("capability.pack.copy", actor, id + " -> " + copyId, "DRAFT");
        return Map.of("id", copyId, "path", target.toString(), "status", "draft");
    }

    public static final long MAX_EDIT_BYTES = 2L * 1024 * 1024;

    /** Edit both user-facing documents as one validated transaction. Saving never publishes. */
    public synchronized Map<String, Object> edit(String id, JsonNode requestedManifest,
            String packMarkdown, String expectedContentHash, String actor) {
        var pack = requireMutableLocal(id);
        if (expectedContentHash != null && !expectedContentHash.equals(pack.contentHash())) {
            throw new IllegalStateException("能力包已变化，请刷新后重试");
        }
        if (requestedManifest == null || !requestedManifest.isObject()) {
            throw new IllegalArgumentException("manifest 必须是 pack.json 对象");
        }
        if (packMarkdown == null) throw new IllegalArgumentException("packMarkdown 必须是字符串");
        ObjectNode manifest = ((ObjectNode) requestedManifest).deepCopy();
        if (!manifest.path("id").isTextual() || !id.equals(manifest.path("id").asText())) {
            throw new IllegalArgumentException("manifest.id 必须与路径 id 一致，不能修改 id");
        }
        // An edit is new, unreviewed content even if the client submits status=published.
        boolean wasPublished = "published".equals(pack.manifest().getStatus());
        manifest.put("status", "draft");
        byte[] manifestBytes;
        byte[] markdownBytes;
        try {
            manifestBytes = (com.zl.ai.gladosclaw.web.WebUtils.MAPPER.writerWithDefaultPrettyPrinter()
                    .writeValueAsString(manifest) + "\n").getBytes(java.nio.charset.StandardCharsets.UTF_8);
            markdownBytes = packMarkdown.getBytes(java.nio.charset.StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new IllegalArgumentException("manifest 无法序列化", e);
        }
        if ((long) manifestBytes.length + markdownBytes.length > MAX_EDIT_BYTES) {
            throw new IllegalArgumentException("pack.json 与 PACK.md 合计不能超过 2MiB");
        }

        Path staging = null;
        try {
            Files.createDirectories(localRoot);
            ensureTrustedLocalRoot(pack.root(), id);
            // A dotted staging directory is ignored by the registry, including after a crash.
            staging = Files.createTempDirectory(localRoot, "." + id + ".edit-");
            copyTreeWithoutSymlinks(pack.root(), staging);
            Files.write(staging.resolve("pack.json"), manifestBytes,
                    StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE);
            Files.write(staging.resolve("PACK.md"), markdownBytes,
                    StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE);
            var report = new PackValidator().validate(staging);
            if (!report.valid()) throw new IllegalArgumentException(String.join("；", report.errors()));
            ensureTrustedLocalRoot(pack.root(), id);
            replaceEditedFiles(pack.root(), manifestBytes, markdownBytes);
            registry.reload();
            AuditLog.event("capability.pack.edit", actor, id, "SAVED", Map.of(
                    "previousStatus", wasPublished ? "published" : "draft",
                    "status", "draft", "files", "pack.json,PACK.md",
                    "previousContentHash", pack.contentHash()));
            return describe(registry.find(id).orElseThrow(), "");
        } catch (IOException e) {
            AuditLog.event("capability.pack.edit", actor, id, "IO_ERROR", Map.of(
                    "previousStatus", wasPublished ? "published" : "draft",
                    "statusUnchangedOnDisk", true));
            throw new IllegalStateException("能力包编辑保存失败，原文件已恢复", e);
        } finally {
            if (staging != null) {
                try { deleteTreeWithoutFollowingLinks(staging); } catch (IOException ignored) { }
            }
        }
    }

    /** Delete only a validated direct local child, then durably remove every durable reference. */
    public synchronized Map<String, Object> delete(String id, boolean confirmation, String actor) {
        if (!confirmation) throw new IllegalArgumentException("删除能力包需要 confirmation=true");
        var pack = requireMutableLocal(id);
        try {
            ensureTrustedLocalRoot(pack.root(), id);
            deleteTreeWithoutFollowingLinks(pack.root());
        } catch (IOException e) {
            throw new IllegalStateException("能力包删除失败", e);
        }
        registry.reload();
        // The filesystem result is authoritative. Do not hide a later reference cleanup error.
        removeDeletedReferences(id, actor);
        AuditLog.event("capability.pack.delete", actor, id, "DELETED", Map.of(
                "previousStatus", pack.manifest().getStatus(), "rootRemoved", true));
        return Map.of("id", id, "deleted", true);
    }

    private CapabilityPack.Loaded requireMutableLocal(String id) {
        var pack = registry.find(id).orElseThrow(() -> new IllegalArgumentException("能力包不存在：" + id));
        if (pack.source() != CapabilityPack.Source.LOCAL || pack.root() == null) {
            throw new IllegalArgumentException("内置能力包不能直接编辑或删除，请复制为本地包");
        }
        return pack;
    }

    private void removeDeletedReferences(String id, String actor) {
        synchronized (configLock) {
            var defaults = config.getCapabilityPacks().getDefaults();
            if (defaults.contains(id)) {
                config.getCapabilityPacks().setDefaults(defaults.stream()
                        .filter(defaultId -> !id.equals(defaultId)).toList());
                saveConfig();
                AuditLog.event("capability.pack.defaults", actor, id, "REMOVED_DELETED_PACK");
            }
        }
        for (String sessionKey : sessions.getSessionKeys()) {
            if (!sessionKey.startsWith("web:")) continue;
            Session session = sessions.getOrCreate(sessionKey);
            synchronized (session) {
                var bindings = session.metadata().getCapabilityPacks();
                if (bindings.stream().noneMatch(binding -> id.equals(binding.getId()))) continue;
                session.metadata().setCapabilityPacks(bindings.stream()
                        .filter(binding -> !id.equals(binding.getId())).toList());
                sessionManagerSaveChecked(session);
                AuditLog.event("capability.pack.disable", actor, sessionKey + "/" + id,
                        "REMOVED_DELETED_PACK");
            }
        }
    }

    private void ensureTrustedLocalRoot(Path root, String id) throws IOException {
        Path trusted = localRoot.toAbsolutePath().normalize();
        Path candidate = root == null ? null : root.toAbsolutePath().normalize();
        if (candidate == null || !trusted.equals(candidate.getParent())
                || !id.equals(candidate.getFileName().toString())
                || Files.isSymbolicLink(trusted)
                || !Files.isDirectory(trusted, LinkOption.NOFOLLOW_LINKS)
                || Files.isSymbolicLink(candidate)
                || !Files.isDirectory(candidate, LinkOption.NOFOLLOW_LINKS)) {
            throw new IllegalArgumentException("本地能力包路径不安全或已变化");
        }
    }

    private static void copyTreeWithoutSymlinks(Path source, Path target) throws IOException {
        try (var children = Files.list(source)) {
            for (Path child : children.toList()) {
                if (Files.isSymbolicLink(child)) throw new IOException("能力包包含符号链接：" + child);
                Path destination = target.resolve(child.getFileName().toString());
                if (Files.isDirectory(child, LinkOption.NOFOLLOW_LINKS)) {
                    Files.createDirectory(destination);
                    copyTreeWithoutSymlinks(child, destination);
                } else {
                    Files.copy(child, destination, LinkOption.NOFOLLOW_LINKS);
                }
            }
        }
    }

    /**
     * Package-private for the failure-injection test. Both old files are backed up before
     * either replacement; a failure of the second move restores the first from its backup.
     */
    void replaceEditedFiles(Path root, byte[] manifestBytes, byte[] markdownBytes) throws IOException {
        Path manifest = root.resolve("pack.json");
        Path markdown = root.resolve("PACK.md");
        if (Files.isSymbolicLink(root) || Files.isSymbolicLink(manifest) || Files.isSymbolicLink(markdown)) {
            throw new IOException("能力包文件不能是符号链接");
        }
        Path manifestTemp = Files.createTempFile(root, ".pack-json-write-", ".tmp");
        Path markdownTemp = null;
        Path manifestBackup = null;
        Path markdownBackup = null;
        try {
            writeAndFsync(manifestTemp, manifestBytes);
            markdownTemp = Files.createTempFile(root, ".pack-markdown-write-", ".tmp");
            writeAndFsync(markdownTemp, markdownBytes);
            manifestBackup = Files.createTempFile(root, ".pack-json-backup-", ".tmp");
            Files.copy(manifest, manifestBackup, StandardCopyOption.REPLACE_EXISTING, LinkOption.NOFOLLOW_LINKS);
            markdownBackup = Files.createTempFile(root, ".pack-markdown-backup-", ".tmp");
            Files.copy(markdown, markdownBackup, StandardCopyOption.REPLACE_EXISTING, LinkOption.NOFOLLOW_LINKS);

            moveReplacing(manifestTemp, manifest);
            boolean markdownReplaced = false;
            try {
                moveReplacing(markdownTemp, markdown);
                markdownReplaced = true;
            } finally {
                if (!markdownReplaced) {
                    // A failed atomic move must not prevent restoring the first document,
                    // even if another process has just replaced PACK.md with a directory.
                    moveReplacing(manifestBackup, manifest);
                    manifestBackup = null;
                }
            }
        } finally {
            for (Path temporary : List.of(manifestTemp, markdownTemp, manifestBackup, markdownBackup)) {
                if (temporary != null) {
                    try { Files.deleteIfExists(temporary); } catch (IOException ignored) { }
                }
            }
        }
    }

    private static void writeAndFsync(Path file, byte[] bytes) throws IOException {
        try (var channel = java.nio.channels.FileChannel.open(file,
                StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE)) {
            channel.write(java.nio.ByteBuffer.wrap(bytes));
            channel.force(true);
        }
    }

    private static void moveReplacing(Path source, Path target) throws IOException {
        try {
            Files.move(source, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (AtomicMoveNotSupportedException e) {
            Files.move(source, target, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private static void deleteTreeWithoutFollowingLinks(Path root) throws IOException {
        if (!Files.exists(root, LinkOption.NOFOLLOW_LINKS)) return;
        List<Path> paths;
        // No FOLLOW_LINKS: a symlink is removed as a link, never traversed as its target.
        try (var stream = Files.walk(root)) {
            paths = stream.sorted(Comparator.reverseOrder()).toList();
        }
        IOException failure = null;
        for (Path path : paths) {
            try { Files.deleteIfExists(path); }
            catch (IOException e) { if (failure == null) failure = e; else failure.addSuppressed(e); }
        }
        if (failure != null) throw failure;
    }

    public Map<String, Object> describe(CapabilityPack.Loaded pack, String sessionKey) {
        var manifest = pack.manifest();
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("id", manifest.getId());
        result.put("version", manifest.getVersion());
        result.put("name", manifest.getName());
        result.put("description", manifest.getDescription());
        result.put("icon", manifest.getIcon());
        result.put("status", manifest.getStatus());
        result.put("source", pack.source().name().toLowerCase(Locale.ROOT));
        result.put("contentHash", pack.contentHash());
        result.put("globalDefault", config.getCapabilityPacks().getDefaults().contains(manifest.getId()));
        result.put("skills", pack.skillNames());
        result.put("thinkingLevel", manifest.getPreferences() == null
                || manifest.getPreferences().getThinking() == null ? ""
                : manifest.getPreferences().getThinking().getLevel());
        result.put("requires", com.zl.ai.gladosclaw.web.WebUtils.MAPPER.valueToTree(manifest.getRequires()));
        result.put("preferences", com.zl.ai.gladosclaw.web.WebUtils.MAPPER.valueToTree(manifest.getPreferences()));
        result.put("generator", com.zl.ai.gladosclaw.web.WebUtils.MAPPER.valueToTree(manifest.getGenerator()));
        result.put("availability", availability(pack));
        result.put("installGuide", installGuide(pack));
        result.put("enabled", sessionPacks(sessionKey).stream().anyMatch(binding -> binding.getId().equals(manifest.getId())));
        result.put("mcpConsents", sessionPacks(sessionKey).stream().filter(binding -> binding.getId().equals(manifest.getId()))
                .findFirst().map(SessionMetadata.CapabilityPackBinding::getMcpConsents).orElse(Map.of()));
        return result;
    }

    public Map<String, Object> workbenchPreview(List<String> ids) {
        if (ids == null || ids.size() > 3) throw new IllegalArgumentException("编排预览最多选择 3 个能力包");
        List<CapabilityPackScope.Entry> entries = new ArrayList<>();
        for (String id : ids) {
            var pack = registry.find(id).orElseThrow(() -> new IllegalArgumentException("能力包不存在：" + id));
            if (!"published".equals(pack.manifest().getStatus())) throw new IllegalArgumentException("草稿不能进入编排：" + id);
            entries.add(new CapabilityPackScope.Entry(pack, materialize(pack), Map.of(), learning(id)));
        }
        String rendered = CapabilityPackSection.render(new CapabilityPackScope.Snapshot(entries, true));
        return Map.of("prompt", rendered, "estimatedTokens", CapabilityPackSection.estimate(rendered),
                "maxPromptTokens", CapabilityPackSection.MAX_TOTAL_PROMPT_TOKENS,
                "degraded", CapabilityPackSection.estimate(rendered) > CapabilityPackSection.MAX_TOTAL_PROMPT_TOKENS);
    }

    public String installGuide(CapabilityPack.Loaded pack) {
        var missing = (List<String>) availability(pack).get("missing");
        if (missing.isEmpty()) return "依赖已就绪，无需安装。";
        return "缺少依赖：" + String.join("；", missing)
                + "。请按提示从官方渠道安装/配置；能力包不会自动下载、执行安装或绕过审批。"
                + "完成后刷新能力页重新检测，仍可在缺依赖时启用包以查看方法。";
    }

    public Map<String, Object> availability(CapabilityPack.Loaded pack) {
        List<String> missing = new ArrayList<>();
        var requires = pack.manifest().getRequires();
        if (requires != null) {
            if (requires.getBins() != null) requires.getBins().forEach(bin -> {
                if (bin.getAnyOf() == null || bin.getAnyOf().stream().noneMatch(this::executableExists)) {
                    missing.add(bin.getHint() == null || bin.getHint().isBlank()
                            ? "缺少程序：" + String.join("/", bin.getAnyOf()) : bin.getHint());
                }
            });
            if (requires.getPython() != null) requires.getPython().forEach(python -> {
                if (!executableExists(python)) missing.add("缺少 Python：" + python);
            });
            if (requires.getTools() != null) requires.getTools().forEach(tool -> {
                if (!availableTool.test(tool)) missing.add("工具未注册或未声明能力：" + tool);
            });
            if (requires.getSkills() != null) requires.getSkills().forEach(skill -> {
                if (!availableSkill.test(skill)) missing.add("技能未安装：" + skill);
            });
            if (requires.getModels() != null) requires.getModels().forEach(kind -> {
                if (!availableModels.getOrDefault(kind, List.of()).isEmpty()) return;
                missing.add("image".equals(kind) ? "尚未配置生图模型" : "尚未配置视频模型");
            });
        }
        return Map.of("available", missing.isEmpty(), "missing", missing);
    }

    public List<SessionMetadata.CapabilityPackBinding> sessionPacks(String sessionKey) {
        if (sessionKey == null || !sessionKey.startsWith("web:")) return List.of();
        var metadata = sessions.getOrCreate(sessionKey).getMetadata();
        return metadata == null ? List.of() : metadata.getCapabilityPacks();
    }

    public void configureModelAvailability(java.util.function.Supplier<Map<String, List<String>>> models) {
        availableModels = models == null ? Map.of() : models.get();
    }

    public ThinkingPreferenceResolver.Suggestion reasoningSuggestion(String sessionKey, String modelName) {
        var definition = config.getModels().getDefinitions().get(modelName == null || modelName.isBlank()
                ? config.getAgent().getModel() : modelName);
        if (definition == null) return null;
        return ThinkingPreferenceResolver.forModel(ThinkingPreferenceResolver.highest(
                snapshot(sessionKey).loadedPacks()), definition.getThinkingProtocol(), definition.getThinkingLevels());
    }

    public synchronized Map<String, Object> consentMcp(String sessionKey, String packId, String serverName, String actor) {
        if (sessionKey == null || !sessionKey.startsWith("web:")) throw new IllegalArgumentException("仅 web 会话可同意包 MCP");
        Session session = sessions.getOrCreate(sessionKey);
        synchronized (session) {
            var binding = session.metadata().getCapabilityPacks().stream()
                    .filter(item -> packId.equals(item.getId())).findFirst()
                    .orElseThrow(() -> new IllegalArgumentException("请先启用该能力包"));
            var pack = registry.find(packId).orElseThrow(() -> new IllegalArgumentException("能力包不存在"));
            if (!pack.manifest().getVersion().equals(binding.getVersion())
                    || !pack.contentHash().equals(binding.getContentHash())) {
                throw new IllegalStateException("能力包已变化，请先确认更新后的 MCP 声明");
            }
            boolean declared = PackMcpDeclaration.read(pack).stream()
                    .anyMatch(server -> server.getName().equals(serverName));
            if (!declared) throw new IllegalArgumentException("该 MCP 服务未在能力包中声明");
            Map<String, Boolean> consents = new java.util.LinkedHashMap<>(binding.getMcpConsents());
            consents.put(serverName, true);
            binding.setMcpConsents(consents);
            session.metadata().setCapabilityPacks(session.metadata().getCapabilityPacks().stream()
                    .map(item -> item.getId().equals(packId) ? binding : item).toList());
            sessionManagerSaveChecked(session);
        }
        AuditLog.event("capability.pack.mcp.consent", actor, sessionKey + "/" + packId + "/" + serverName, "ALLOW_ONCE");
        return Map.of("packId", packId, "server", serverName, "consented", true, "effectiveNextTurn", true);
    }

    public java.util.List<CapabilityPackRecommender.Recommendation> sessionsForSuggestion(String sessionKey) {
        return recommender.recommend(this, "", List.of(), sessionKey);
    }

    /** In-memory offer until the user explicitly accepts; survives no enabling by itself. */
    public void offerSuggestion(String sessionKey, String id, String reason) {
        var pack = registry.find(id).orElseThrow(() -> new IllegalArgumentException("能力包不存在"));
        offers.put(sessionKey + "\0" + id, new PackOffer(sessionKey, id, reason));
        var questions = questionService;
        if (questions != null) {
            var pending = new CapabilityPackRecommender.Recommendation(pack, 0, List.of(reason));
            var question = new com.zl.ai.gladosclaw.agent.UserQuestionService.Question(
                    "能力包", "是否启用「" + pack.manifest().getName() + "」？下一轮生效。" + reason,
                    false, List.of(new com.zl.ai.gladosclaw.agent.UserQuestionService.Option("启用", "确认启用该能力包"),
                    new com.zl.ai.gladosclaw.agent.UserQuestionService.Option("暂不", "不改变当前会话配置")));
            java.util.concurrent.CompletableFuture.supplyAsync(() -> questions.ask(sessionKey, sessionKey, null,
                    "能力包推荐", List.of(question), null)).whenComplete((answers, error) -> {
                offers.remove(sessionKey + "\0" + id);
                if (error == null && answers != null && !answers.isEmpty()
                        && answers.get(0).selected().contains("启用")) {
                    List<SessionMetadata.CapabilityPackBinding> bindings = sessionPacks(sessionKey).stream()
                            .map(SessionMetadata.CapabilityPackBinding::copy)
                            .collect(java.util.stream.Collectors.toCollection(ArrayList::new));
                    bindings.removeIf(binding -> binding.getId().equals(id));
                    bindings.add(new SessionMetadata.CapabilityPackBinding(id, pack.manifest().getVersion(),
                            pack.contentHash(), "recommendation", Instant.now()));
                    setSessionPacks(sessionKey, bindings, "recommendation");
                }
            });
        }
        AuditLog.event("capability.pack.recommend.offer", "agent", sessionKey + "/" + id, "PENDING_CONFIRMATION");
    }

    public java.util.Optional<CapabilityPack.Loaded> restore(SessionMetadata.CapabilityPackBinding binding) {
        if (binding == null) return java.util.Optional.empty();
        return registry.find(binding.getId()).filter(pack -> pack.manifest().getVersion().equals(binding.getVersion())
                && pack.contentHash().equals(binding.getContentHash()));
    }

    public Path materialize(CapabilityPack.Loaded pack) {
        if (pack.root() != null) return pack.root();
        return pack.materialize(localRoot.resolve(".builtin"));
    }

    private boolean executableExists(String executable) {
        if (executable == null || executable.isBlank()) return false;
        if (executable.contains("/") || executable.contains("\\")) return Files.isExecutable(Path.of(executable));
        String os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
        if (os.contains("mac")) {
            Map<String, String> common = Map.of("blender", "/Applications/Blender.app/Contents/MacOS/Blender",
                    "chrome", "/Applications/Google Chrome.app/Contents/MacOS/Google Chrome",
                    "msedge", "/Applications/Microsoft Edge.app/Contents/MacOS/Microsoft Edge");
            String known = common.get(executable.toLowerCase(Locale.ROOT));
            if (known != null && Files.isExecutable(Path.of(known))) return true;
        }
        String path = System.getenv("PATH");
        if (path == null) return false;
        for (String directory : path.split(java.util.regex.Pattern.quote(File.pathSeparator))) {
            if (directory.isBlank()) continue;
            Path candidate = Path.of(directory).resolve(executable);
            if (Files.isRegularFile(candidate) && Files.isExecutable(candidate)) return true;
            if (File.separatorChar == '\\') {
                for (String extension : List.of(".exe", ".cmd", ".bat")) {
                    Path windowsCandidate = Path.of(directory).resolve(executable + extension);
                    if (Files.isRegularFile(windowsCandidate)) return true;
                }
            }
        }
        return false;
    }

    private void saveConfig() {
        try {
            ConfigLoader.save(configPath.toString(), config);
        } catch (IOException e) {
            throw new IllegalStateException("能力包配置保存失败", e);
        }
    }

    private void sessionManagerSaveChecked(Session session) {
        var result = sessions.saveWithOutcome(session);
        if (result != SessionManager.SaveOutcome.SAVED) {
            throw new IllegalStateException("会话能力包保存失败：" + result);
        }
    }
}
