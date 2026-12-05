package com.zl.ai.gladosclaw.cli;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.zl.ai.gladosclaw.config.Config;
import com.zl.ai.gladosclaw.memory.DreamDiaryStore;
import com.zl.ai.gladosclaw.memory.MemoryEntry;
import com.zl.ai.gladosclaw.memory.MemoryStore;
import com.zl.ai.gladosclaw.memory.PromotionGate;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Operator commands for deterministic memory promotion and Dreaming diagnostics. */
public final class MemoryCommand extends CliCommand {
    @Override public String name() { return "memory"; }
    @Override public String description() { return "查看记忆状态并管理梦境晋升"; }

    @Override
    public int execute(String[] args) throws Exception {
        if (args.length == 0) {
            printHelp();
            return 1;
        }
        Config config = loadConfig();
        if (config == null) return 1;
        MemoryStore store = new MemoryStore(config.getWorkspacePath());
        return switch (args[0].toLowerCase()) {
            case "status" -> status(store, args);
            case "promote" -> promote(store, args);
            case "promote-explain" -> explain(store, args);
            case "forget" -> forget(store, args);
            case "backfill" -> backfill(store, args);
            case "reset-backfill" -> resetBackfill(store);
            case "clear-grounded" -> clearGrounded(store);
            default -> { printHelp(); yield 1; }
        };
    }

    @Override
    public void printHelp() {
        System.out.println("memory - " + description());
        System.out.println("用法: glados memory status --deep");
        System.out.println("      glados memory promote [--apply] [--limit N]");
        System.out.println("      glados memory promote-explain \"候选文本\" [--json]");
        System.out.println("      glados memory forget <sessionId> [--dry-run]");
        System.out.println("      glados memory backfill [--stage-short-term] [--rollback]");
        System.out.println("      glados memory reset-backfill");
        System.out.println("      glados memory clear-grounded");
    }

    /** FR-DR-R08：Grounded 回填（--rollback 清除本轮产物；--stage-short-term 喂回 Deep 通道）。 */
    private int backfill(MemoryStore store, String[] args) throws Exception {
        Map<String, String> options = parseArgs(args, 1);
        boolean stageShortTerm = options.containsKey("stage-short-term");
        boolean rollback = options.containsKey("rollback");
        var service = new com.zl.ai.gladosclaw.memory.GroundedBackfillService(store,
                new DreamDiaryStore(store.getWorkspace()), store.getWorkspace());
        Map<String, Object> result = rollback ? service.rollback()
                : service.backfill(stageShortTerm);
        System.out.println(new ObjectMapper().writeValueAsString(result));
        return 0;
    }

    private int resetBackfill(MemoryStore store) throws Exception {
        var service = new com.zl.ai.gladosclaw.memory.GroundedBackfillService(store,
                new DreamDiaryStore(store.getWorkspace()), store.getWorkspace());
        System.out.println(new ObjectMapper().writeValueAsString(service.reset()));
        return 0;
    }

    private int clearGrounded(MemoryStore store) throws Exception {
        var service = new com.zl.ai.gladosclaw.memory.GroundedBackfillService(store,
                new DreamDiaryStore(store.getWorkspace()), store.getWorkspace());
        System.out.println(new ObjectMapper().writeValueAsString(service.clearGrounded()));
        return 0;
    }

    /**
     * FR-DR-R07：排除指定会话的未来摄入，并可删除其派生条目（先 --dry-run 预览）。
     * 删除范围只按精确 session_key 标签匹配，不使用模糊文本匹配。
     */
    private int forget(MemoryStore store, String[] args) throws Exception {
        if (args.length < 2 || args[1].isBlank() || args[1].startsWith("--")) {
            System.err.println("用法: glados memory forget <sessionId> [--dry-run]");
            return 1;
        }
        String sessionId = args[1];
        boolean dryRun = parseArgs(args, 2).containsKey("dry-run");
        com.zl.ai.gladosclaw.memory.MemoryAdmissionPolicy policy = store.getAdmissionPolicy();
        List<MemoryEntry> derived = com.zl.ai.gladosclaw.memory.MemoryAdmissionPolicy
                .derivedEntries(sessionId, store.getEntries());
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("sessionId", sessionId);
        result.put("dryRun", dryRun);
        result.put("alreadyExcluded", policy.isExcluded(sessionId));
        result.put("derivedEntryCount", derived.size());
        result.put("derivedEntryIds", derived.stream().map(MemoryEntry::getId).toList());
        if (!dryRun) {
            policy.exclude(sessionId, "forgotten");
            List<MemoryEntry> removed = store.removeEntriesBySession(sessionId);
            result.put("excluded", true);
            result.put("removedEntries", removed.size());
        }
        System.out.println(new ObjectMapper().writeValueAsString(result));
        return 0;
    }

    private int status(MemoryStore store, String[] args) throws Exception {
        boolean deep = parseArgs(args, 1).containsKey("deep");
        Map<String, Object> result = new LinkedHashMap<>(store.getStats());
        result.put("deep", deep);
        result.put("diaryFile", new DreamDiaryStore(store.getWorkspace()).getFile().toString());
        result.put("diaryBytes", new DreamDiaryStore(store.getWorkspace()).read().getBytes().length);
        if (deep) {
            // FR-DR-R09：deep 模式返回真实调度与相位状态（托管 sweep 持久化的 state.json），
            // 而不是布尔回显。
            com.zl.ai.gladosclaw.evolution.DreamingState state =
                    com.zl.ai.gladosclaw.evolution.DreamingState.load(store.getWorkspace());
            result.put("dreaming", state.toMap());
            result.put("promotion", Map.of(
                    "candidates", store.getPromotionCandidates().size(),
                    "gate", Map.of(
                            "minScore", 0.35, "minRecallCount", 1, "minUniqueQueries", 1)));
        }
        System.out.println(new ObjectMapper().writeValueAsString(result));
        return 0;
    }

    private int promote(MemoryStore store, String[] args) {
        Map<String, String> options = parseArgs(args, 1);
        int limit = parseLimit(options.get("limit"));
        PromotionGate gate = new PromotionGate();
        List<MemoryEntry> candidates = store.getEntries().stream()
                .filter(entry -> gate.evaluate(entry).accepted())
                .sorted((a, b) -> Double.compare(gate.score(b), gate.score(a)))
                .limit(limit)
                .toList();
        boolean apply = options.containsKey("apply");
        if (apply) {
            store.promoteEntries(candidates);
            store.rebuildIndexNow();
        }
        for (MemoryEntry entry : candidates) {
            System.out.printf("%s\t%.3f\t%s%n", entry.getId(), gate.score(entry), entry.getContent());
        }
        System.out.println((apply ? "已应用" : "预览") + "晋升候选: " + candidates.size());
        return 0;
    }

    private int explain(MemoryStore store, String[] args) throws Exception {
        if (args.length < 2) {
            System.err.println("用法: glados memory promote-explain \"候选文本\" [--json]");
            return 1;
        }
        boolean json = parseArgs(args, 2).containsKey("json");
        String query = args[1].toLowerCase();
        PromotionGate gate = new PromotionGate();
        List<Map<String, Object>> results = new ArrayList<>();
        for (MemoryEntry entry : store.getEntries()) {
            if (entry.getContent() != null && entry.getContent().toLowerCase().contains(query)) {
                PromotionGate.Decision decision = gate.evaluate(entry);
                Map<String, Object> item = new LinkedHashMap<>();
                item.put("id", entry.getId());
                item.put("content", entry.getContent());
                item.put("accepted", decision.accepted());
                item.put("score", decision.score());
                item.put("reason", decision.reason());
                results.add(item);
            }
        }
        if (results.isEmpty()) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("accepted", false);
            item.put("reason", "candidate_not_found");
            results.add(item);
        }
        if (json) System.out.println(new ObjectMapper().writeValueAsString(results));
        else for (Map<String, Object> item : results) System.out.println(item);
        return 0;
    }

    private int parseLimit(String value) {
        try { return Math.max(1, Math.min(1000, Integer.parseInt(value))); }
        catch (Exception ignored) { return 20; }
    }
}
