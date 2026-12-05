package com.zl.ai.gladosclaw.memory;

import com.zl.ai.gladosclaw.config.DreamingConfig;
import com.zl.ai.gladosclaw.evolution.EvaluationFeedback;
import com.zl.ai.gladosclaw.logger.GladosClawLogger;
import com.zl.ai.gladosclaw.providers.LLMProvider;
import com.zl.ai.gladosclaw.providers.LLMResponse;
import com.zl.ai.gladosclaw.providers.Message;
import com.zl.ai.gladosclaw.util.AtomicJsonStore;
import com.zl.ai.gladosclaw.util.StringUtils;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.Getter;

import java.util.*;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Collectors;

/**
 * 记忆进化引擎（autoDream），驱动记忆系统的自动维护和自我进化。
 *
 * 三阶段进化流程：
 * 1. Gather：收集 MEMORIES.json 中未整合的结构化记忆条目
 * 2. Consolidate：调用 LLM 整合记忆到主题文件 + 去重压缩结构化记忆
 * 3. Prune & Index：衰减归档低分记忆 + 重建 MEMORY.md 索引
 *
 * 触发条件：
 * - 距上次 autoDream ≥ 24h 且累计 ≥ 5 个新会话（新增记忆条目）
 * - 衰减归档（纯计算）每次记忆整理 sweep 都执行
 */
public class MemoryEvolver {
    private static final int MAX_PROMPT_ENTRIES = 200;

    private static final GladosClawLogger logger = GladosClawLogger.getLogger("memory.evolver");

    /** 触发整合的记忆条目数量阈值 */
    private static final int CONSOLIDATION_THRESHOLD = 50;

    /** 归档的综合得分阈值 */
    private static final double ARCHIVE_SCORE_THRESHOLD = 0.10;

    /** 活跃记忆的最大条目数 */
    private static final int MAX_ACTIVE_ENTRIES = 200;

    /** LLM 整合的最大 token 数 */
    private static final int EVOLUTION_MAX_TOKENS = 2048;

    /** LLM 整合的温度参数 */
    private static final double EVOLUTION_TEMPERATURE = 0.3;

    /** 触发 autoDream 所需的最小新增证据条目数（自上次已处理水位） */
    private static final int MIN_NEW_ENTRIES_FOR_EVOLUTION = 5;

    private final MemoryStore memoryStore;
    private final LLMProvider provider;
    private final String model;
    @Getter
    private final DreamDiaryStore dreamDiary;
    private final RunHistoryStore runHistory;
    private final DreamingConfig.Deep deepConfig;

    /** 梦境配置（含日记/短期候选上限）；缺省时使用默认值。 */
    private final DreamingConfig dreamingConfig;
    /** 日记专用排除列表：浅睡与快速眼动期必须与日记使用同一份排除。 */
    private final com.zl.ai.gladosclaw.memory.diary.DiaryExclusionStore diaryExclusions;
    /** 反思候选队列（需求 §11.3）；快速眼动期写入，用户确认后才进入长期记忆。 */
    @Getter
    private final com.zl.ai.gladosclaw.memory.reflection.ReflectionItemStore reflectionStore;
    /** 当天 Web 主对话收集器；会话存储缺失时为 null（阶段退化为确定性逻辑）。 */
    private final com.zl.ai.gladosclaw.memory.diary.WebMainChatCollector chatCollector;
    /** 浅睡/快速眼动期的模型提取器；不可用时对应阶段只做确定性工作。 */
    private final com.zl.ai.gladosclaw.memory.reflection.ChatReviewExtractor chatReview;

    /** 浅睡阶段的提取结果（供日记与状态页展示）。 */
    private volatile com.zl.ai.gladosclaw.memory.reflection.ChatReviewExtractor.LightResult lastLightExtraction;
    /** 快速眼动期的提取结果。 */
    private volatile com.zl.ai.gladosclaw.memory.reflection.ChatReviewExtractor.RemResult lastRemExtraction;

    /** DR-04：持久化运行状态（冷却/水位/失败退避），构造时从磁盘加载。 */
    private volatile com.zl.ai.gladosclaw.evolution.EvolutionRunState evolutionState;

    // ---- FR-DR-R10：梦境指标（有界计数，日志与状态页脱敏） ----
    private final AtomicLong metricOpsApplied = new AtomicLong();
    private final AtomicLong metricRewriteRejections = new AtomicLong();
    private final AtomicLong metricAppendFallbackEntries = new AtomicLong();
    private final AtomicLong metricPromotions = new AtomicLong();
    private final AtomicLong metricDiaryDegraded = new AtomicLong();
    private final AtomicLong metricExtractionDeduped = new AtomicLong();

    private volatile String lastRunStatus = "never_run";
    private volatile String lastRunMessage = "";

    public MemoryEvolver(MemoryStore memoryStore, LLMProvider provider, String model) {
        this(memoryStore, provider, model, "", new DreamingConfig.Deep());
    }

    public MemoryEvolver(MemoryStore memoryStore, LLMProvider provider, String model, String timezone) {
        this(memoryStore, provider, model, timezone, new DreamingConfig.Deep());
    }

    public MemoryEvolver(MemoryStore memoryStore, LLMProvider provider, String model,
                         String timezone, DreamingConfig.Deep deepConfig) {
        this(memoryStore, provider, model, timezone, deepConfig, null, null);
    }

    public MemoryEvolver(MemoryStore memoryStore, LLMProvider provider, String model,
                         String timezone, DreamingConfig.Deep deepConfig,
                         DreamingConfig dreamingConfig, com.zl.ai.gladosclaw.session.SessionManager sessions) {
        this.memoryStore = memoryStore;
        this.provider = provider;
        this.model = model;
        this.deepConfig = deepConfig == null ? new DreamingConfig.Deep() : deepConfig;
        this.dreamDiary = new DreamDiaryStore(memoryStore.getWorkspace(), timezone);
        this.runHistory = new RunHistoryStore(memoryStore.getWorkspace());
        this.evolutionState = com.zl.ai.gladosclaw.evolution.EvolutionRunState.load(memoryStore.getWorkspace());
        if (this.evolutionState != null) {
            this.lastRunStatus = this.evolutionState.lastStatus();
            this.lastRunMessage = this.evolutionState.lastMessage();
        }
        // 浅睡/快速眼动期需要按 Web 主对话范围收集当天会话；会话存储缺失时
        // （单元测试与纯记忆整理场景）两个阶段退化为原有的确定性逻辑。
        this.dreamingConfig = dreamingConfig == null ? new DreamingConfig() : dreamingConfig;
        this.diaryExclusions = new com.zl.ai.gladosclaw.memory.diary.DiaryExclusionStore(
                memoryStore.getWorkspace());
        this.reflectionStore = new com.zl.ai.gladosclaw.memory.reflection.ReflectionItemStore(
                memoryStore.getWorkspace());
        this.chatCollector = sessions == null ? null
                : new com.zl.ai.gladosclaw.memory.diary.WebMainChatCollector(
                        sessions, memoryStore, diaryExclusions, resolveZone(timezone));
        this.chatReview = chatCollector == null ? null
                : new com.zl.ai.gladosclaw.memory.reflection.ChatReviewExtractor(
                        provider, model, chatCollector, this.dreamingConfig.getDiary(),
                        this.dreamingConfig);
    }

    private static java.time.ZoneId resolveZone(String timezone) {
        if (timezone == null || timezone.isBlank()) return java.time.ZoneId.systemDefault();
        try {
            return java.time.ZoneId.of(timezone.trim());
        } catch (RuntimeException ignored) {
            return java.time.ZoneId.systemDefault();
        }
    }

    /**
     * 执行记忆进化周期（DR-04/05）。
     *
     * <p>按工作空间共享协调器保证同一工作空间至多一个整合任务（跨实例/跨入口）；
     * 返回结构化 {@code EvolutionResult} 供调度器与状态 API 使用。</p>
     */
    public com.zl.ai.gladosclaw.evolution.EvolutionResult evolve() {
        String workspace = memoryStore.getWorkspace();
        if (!MemoryEvolutionCoordinator.tryBegin(workspace)) {
            logger.info("Memory evolution already in flight for workspace; skipping", Map.of(
                    "workspace", workspace));
            return com.zl.ai.gladosclaw.evolution.EvolutionResult.skippedBusy();
        }
        try {
            if (provider == null) {
                return com.zl.ai.gladosclaw.evolution.EvolutionResult.noProvider();
            }
            return evolveInternal();
        } finally {
            MemoryEvolutionCoordinator.end(workspace);
        }
    }

    private com.zl.ai.gladosclaw.evolution.EvolutionResult evolveInternal() {
        long now = System.currentTimeMillis();
        com.zl.ai.gladosclaw.evolution.EvolutionRunState current = evolutionState == null
                ? com.zl.ai.gladosclaw.evolution.EvolutionRunState.empty() : evolutionState;

        // 1. 冷却/退避未到：跳过，不推进水位也不吞掉随后新增证据
        if (!current.canRunNow()) {
            long waitMs = Math.max(0, current.nextAllowedAtMs() - now);
            logger.debug("Skipping autoDream consolidation phase (cooldown/backoff)",
                    Map.of("hours_remaining", waitMs / 3600000.0));
            lastRunStatus = "skipped_cooldown";
            lastRunMessage = "cooldown or backoff in effect";
            evolutionState = current.withSkipped(now, lastRunStatus, lastRunMessage);
            saveEvolutionState();
            return com.zl.ai.gladosclaw.evolution.EvolutionResult.skippedCooldown(lastRunMessage);
        }

        // 2. 自上次已处理水位以来没有足够新增证据：短退避，不推进水位
        long pending = current.countEntriesSinceWatermark(memoryStore);
        if (pending < MIN_NEW_ENTRIES_FOR_EVOLUTION) {
            lastRunStatus = "no_changes";
            lastRunMessage = "no new evidence since last processed watermark";
            evolutionState = current.withShortBackoff(now, lastRunStatus, lastRunMessage);
            saveEvolutionState();
            return com.zl.ai.gladosclaw.evolution.EvolutionResult.noChanges(lastRunMessage);
        }

        // 3. 全量三相位：Light -> REM -> Deep（FR-DR-R06）
        logger.info("Starting autoDream cycle (light -> rem -> deep)", Map.of(
                "pending_entries", pending));
        java.util.Map<String, Long> durations = new java.util.LinkedHashMap<>();
        boolean anyPhaseFailed = false;

        long phaseStart = System.currentTimeMillis();
        int deduped = 0;
        try {
            deduped = phaseLight();
            lightDurationMs = System.currentTimeMillis() - phaseStart;
            appendDiarySafely("Light Sleep", lightDiaryText(deduped));
        } catch (Exception e) {
            anyPhaseFailed = true;
            lightDurationMs = System.currentTimeMillis() - phaseStart;
            logger.error("Light phase failed (continuing to REM)", Map.of(
                    "error", e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage()));
        }
        durations.put("lightMs", lightDurationMs);

        phaseStart = System.currentTimeMillis();
        try {
            String reflection = phaseRem();
            remDurationMs = System.currentTimeMillis() - phaseStart;
            appendDiarySafely("REM Sleep", reflection + remDiaryText());
        } catch (Exception e) {
            anyPhaseFailed = true;
            remDurationMs = System.currentTimeMillis() - phaseStart;
            logger.error("REM phase failed (continuing to Deep)", Map.of(
                    "error", e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage()));
        }
        durations.put("remMs", remDurationMs);

        phaseStart = System.currentTimeMillis();
        ConsolidationResult result = null;
        try {
            result = gatherAndConsolidate();
            appendDiarySafely("Deep Sleep", result.diaryText());
        } catch (Exception e) {
            anyPhaseFailed = true;
            logger.error("Gather and consolidate phase failed", Map.of("error", e.getMessage()));
            lastRunStatus = "failed";
            lastRunMessage = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
            appendDiarySafely("Deep Sleep (degraded)", "- Local fallback: consolidation failed.\n- Error: "
                    + lastRunMessage);
        }
        deepDurationMs = System.currentTimeMillis() - phaseStart;
        durations.put("deepMs", deepDurationMs);

        // Deep 相位尾部：Prune & Index（只有 Deep 允许触碰 MEMORY.md）
        try {
            pruneAndIndex();
        } catch (Exception e) {
            logger.error("Prune and index phase failed", Map.of("error", e.getMessage()));
        }

        // 影子晋升评估（需求 §5.3 / §11）：只记录"若按当前策略会怎样"，不写入记忆。
        // 包在自己的 try/catch 内，且评估器只写 memory/dreaming/shadow-eval.jsonl，
        // 因此影子失败既不会翻动运行态，也不会影响 MEMORIES.json 与 CAS 基准。
        runShadowEvaluation();

        // 4. 状态迁移（DR-04：零候选/失败不推进水位与长冷却；成功才 24h 冷却）
        com.zl.ai.gladosclaw.evolution.EvolutionResult outcome;
        if (result != null && !result.degraded) {
            // 三相位成功
            lastRunStatus = anyPhaseFailed ? "partial_failure" : "completed";
            lastRunMessage = result.message;
            evolutionState = current.withSuccess(now, lastRunStatus, lastRunMessage);
            outcome = anyPhaseFailed
                    ? com.zl.ai.gladosclaw.evolution.EvolutionResult.partialFailure(
                            lastRunMessage, durations)
                    : com.zl.ai.gladosclaw.evolution.EvolutionResult.success(
                            deduped, result.candidateCount, result.topicsWritten,
                            result.replaced, result.appendedFallback, lastRunMessage, durations);
        } else if (result != null && result.candidateCount == 0) {
            // 没有候选通过晋升门槛：短退避，不吞掉随后新增证据
            lastRunStatus = "no_candidates";
            lastRunMessage = result.message == null || result.message.isBlank()
                    ? "no candidates passed promotion gates" : result.message;
            evolutionState = current.withShortBackoff(now, lastRunStatus, lastRunMessage);
            outcome = com.zl.ai.gladosclaw.evolution.EvolutionResult.noCandidates(lastRunMessage);
        } else if (result != null) {
            // Deep 相位内部失败（模型空输出/LLM 异常）
            lastRunStatus = "failed";
            lastRunMessage = result.message;
            evolutionState = current.withFailure(now, lastRunStatus, lastRunMessage);
            outcome = com.zl.ai.gladosclaw.evolution.EvolutionResult.failed(lastRunMessage);
        } else {
            // gatherAndConsolidate 抛出异常
            lastRunStatus = "failed";
            lastRunMessage = lastRunMessage == null || lastRunMessage.isBlank()
                    ? "consolidation failed" : lastRunMessage;
            evolutionState = current.withFailure(now, lastRunStatus, lastRunMessage);
            outcome = com.zl.ai.gladosclaw.evolution.EvolutionResult.failed(lastRunMessage);
        }
        saveEvolutionState();

        logger.info("Memory evolution cycle completed",
                Map.of("status", lastRunStatus, "stats", memoryStore.getStats()));
        return outcome;
    }

    private void saveEvolutionState() {
        try {
            evolutionState.save(memoryStore.getWorkspace());
        } catch (Exception e) {
            logger.warn("Failed to persist evolution run state", Map.of(
                    "error", e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage()));
        }
    }

    // ==================== FR-DR-R06：三相位 ====================

    /** 各相位耗时指标（FR-DR-R10）。 */
    private volatile long lightDurationMs;
    private volatile long remDurationMs;
    private volatile long deepDurationMs;

    /**
     * Light（浅睡）：去重近期短时候选（内容相同视为重复，保留得分/晋升状态更高者），
     * 并从当天 Web 主对话提取短期记忆候选（需求 §6.2）。只写 `## Light Sleep` 日记，
     * 绝不写 MEMORY.md。
     *
     * @return 去重掉的条目数
     */
    int phaseLight() {
        int deduped = dedupeShortTermCandidates();
        extractShortTermCandidates();
        return deduped;
    }

    /** 浅睡的去重部分：内容相同视为重复，保留得分/晋升状态更高者。 */
    private int dedupeShortTermCandidates() {
        List<MemoryEntry> all = memoryStore.getEntries();
        Map<String, MemoryEntry> bestByContent = new LinkedHashMap<>();
        List<MemoryEntry> duplicates = new ArrayList<>();
        for (MemoryEntry entry : all) {
            String key = entry.getContent() == null ? "" : entry.getContent().trim();
            if (key.isEmpty()) continue;
            MemoryEntry existing = bestByContent.get(key);
            if (existing == null) {
                bestByContent.put(key, entry);
                continue;
            }
            // 重复：保留得分更高/已晋升者
            MemoryEntry loser = entry.computeScore() > existing.computeScore() && !existing.isPromoted()
                    ? existing : entry;
            MemoryEntry keeper = loser == entry ? existing : entry;
            bestByContent.put(key, keeper);
            duplicates.add(loser);
        }
        for (MemoryEntry loser : duplicates) {
            memoryStore.removeEntry(loser.getId());
        }
        return duplicates.size();
    }

    /**
     * 从当天 Web 主对话提取短期记忆候选并写入结构化记忆（保持未晋升）。
     *
     * <p>候选只进入"短期记忆"，既不写 {@code MEMORY.md}，也不会因为被提取就获得
     * 晋升资格：它们仍需通过召回证据或用户确认（需求 §6.2 / §13.3）。</p>
     */
    private void extractShortTermCandidates() {
        if (chatReview == null || !chatReview.available()) {
            lastLightExtraction = null;
            return;
        }
        if (!dreamingConfig.getDiary().isExtractShortTermCandidates()) {
            lastLightExtraction = com.zl.ai.gladosclaw.memory.reflection.ChatReviewExtractor.LightResult
                    .skipped("配置已关闭自动提取短期候选");
            return;
        }
        try {
            String today = java.time.LocalDate.now(chatCollector.zone())
                    .format(java.time.format.DateTimeFormatter.ISO_LOCAL_DATE);
            Set<String> existing = memoryStore.getEntries().stream()
                    .map(MemoryEntry::getContent).collect(Collectors.toSet());
            var result = chatReview.extractShortTermCandidates(today, existing);
            lastLightExtraction = result;
            // 提取器只产出候选，写入由记忆层统一完成（不绕过 appendEntries 的脱敏与持久化）
            if (!result.entries().isEmpty()) {
                memoryStore.appendEntries(result.entries());
            }
            if (result.deduped() > 0) {
                metricExtractionDeduped.addAndGet(result.deduped());
            }
        } catch (RuntimeException e) {
            logger.warn("Light-phase short-term extraction failed; continuing", Map.of(
                    "error", e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage()));
            lastLightExtraction = com.zl.ai.gladosclaw.memory.reflection.ChatReviewExtractor.LightResult
                    .skipped("提取失败");
        }
    }

    /**
     * REM（快速眼动）：从近期召回信号与晋升条目构建主题与反思摘要（确定性生成），
     * 并识别当天的用户纠错、AI 错误、工具失败与重要决定，写成反思候选（需求 §6.3）。
     * 只写 `## REM Sleep` 日记，绝不写 MEMORY.md。
     */
    String phaseRem() {
        String summary = deterministicRemSummary();
        extractReflections();
        return summary;
    }

    /** 快速眼动期的确定性部分：召回信号与活跃主题（零额外模型调用）。 */
    private String deterministicRemSummary() {
        List<MemoryEntry> promoted = memoryStore.getEntries().stream()
                .filter(MemoryEntry::isPromoted)
                .sorted(java.util.Comparator.comparingDouble(MemoryEntry::computeScore).reversed())
                .limit(3)
                .toList();
        long recentlyRecalled = memoryStore.getEntries().stream()
                .filter(entry -> entry.getLastRecalledAt() != null)
                .filter(entry -> System.currentTimeMillis() - entry.getLastRecalledAt().toEpochMilli()
                        < 24 * 3600_000L)
                .count();
        StringBuilder reflection = new StringBuilder();
        reflection.append("- Recent recall signals: ").append(recentlyRecalled).append(" entries in last 24h\n");
        reflection.append("- Active themes:\n");
        for (MemoryEntry entry : promoted) {
            reflection.append("  - ").append(boundedText(entry.getContent(), 80)).append('\n');
        }
        if (promoted.isEmpty()) {
            reflection.append("  - (no promoted memories yet)\n");
        }
        reflection.append("- MEMORY.md untouched by REM phase.\n");
        return reflection.toString();
    }

    /** 反思候选提取：只入反思队列，不写长期记忆（需求 §6.3 / §16 阶段四）。 */
    private void extractReflections() {
        if (chatReview == null || !chatReview.available()) {
            lastRemExtraction = null;
            return;
        }
        try {
            String today = java.time.LocalDate.now(chatCollector.zone())
                    .format(java.time.format.DateTimeFormatter.ISO_LOCAL_DATE);
            lastRemExtraction = chatReview.extractReflections(today, reflectionStore);
        } catch (RuntimeException e) {
            logger.warn("REM-phase reflection extraction failed; continuing", Map.of(
                    "error", e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage()));
            lastRemExtraction = com.zl.ai.gladosclaw.memory.reflection.ChatReviewExtractor.RemResult
                    .skipped("提取失败");
        }
    }

    private static String boundedText(String value, int maxChars) {
        if (value == null) return "";
        String normalized = value.replace('\n', ' ').trim();
        return normalized.length() <= maxChars ? normalized : normalized.substring(0, maxChars) + "…";
    }

    /** 浅睡阶段的日记正文：去重计数 + 短期候选提取结果（需求 §6.2）。 */
    private String lightDiaryText(int deduped) {
        StringBuilder text = new StringBuilder();
        text.append("- Deduped duplicate short-term candidates: ").append(deduped).append('\n');
        var extraction = lastLightExtraction;
        if (extraction == null) {
            text.append("- Short-term extraction: skipped (no session store or provider).\n");
        } else {
            text.append("- Short-term candidates extracted from web main chat: ")
                    .append(extraction.added()).append('\n');
            if (extraction.deduped() > 0) {
                text.append("- Skipped as duplicates: ").append(extraction.deduped()).append('\n');
            }
            if (extraction.truncated()) {
                text.append("- Note: some sessions were truncated by the input bound.\n");
            }
            if (!extraction.message().isBlank()) {
                text.append("- Note: ").append(extraction.message()).append('\n');
            }
        }
        text.append("- MEMORY.md untouched by Light phase.");
        return text.toString();
    }

    /** 快速眼动期的日记正文：反思候选提取结果（需求 §6.3）。 */
    private String remDiaryText() {
        var extraction = lastRemExtraction;
        if (extraction == null) {
            return "- Reflection extraction: skipped (no session store or provider).\n";
        }
        StringBuilder text = new StringBuilder();
        text.append("- Reflection candidates recorded: ").append(extraction.added()).append('\n');
        if (extraction.truncated()) {
            text.append("- Note: some sessions were truncated by the input bound.\n");
        }
        if (!extraction.message().isBlank()) {
            text.append("- Note: ").append(extraction.message()).append('\n');
        }
        text.append("- Reflections stay separate from long-term memory until you confirm them.");
        return text.toString();
    }

    // ==================== Phase 1+2: Gather + Consolidate ====================

    /**
     * 收集结构化记忆并调用 LLM 整合。
     *
     * 整合任务：
     * - 将相关记忆归类到主题文件（topics/*.md）
     * - 合并重复记忆、解决矛盾、压缩冗余
     * - 生成或更新主题文件内容
     */
    private ConsolidationResult gatherAndConsolidate() {
        ConsolidationResult outcome = new ConsolidationResult();
        List<MemoryEntry> currentEntries = memoryStore.getEntries();
        if (currentEntries.isEmpty()) {
            logger.debug("No entries to consolidate");
            outcome.message = "no structured memories";
            outcome.degraded = true;
            return outcome;
        }

        String snapshotHash = memoryStore.snapshotHash();
        List<MemoryEntry> eligible = currentEntries.stream()
                .filter(entry -> memoryStore.evaluatePromotion(entry).accepted())
                .toList();
        if (eligible.isEmpty()) {
            logger.info("No memory entries passed promotion gates", Map.of(
                    "total_entries", currentEntries.size()));
            outcome.message = "no candidates passed promotion gates";
            outcome.degraded = true;
            return outcome;
        }
        List<MemoryEntry> candidates = eligible.stream()
                .sorted(java.util.Comparator.comparingDouble(MemoryEntry::computeScore).reversed())
                .limit(MAX_PROMPT_ENTRIES)
                .toList();
        outcome.candidateCount = candidates.size();
        outcome.promptEntriesOmitted = eligible.size() - candidates.size();

        boolean needsConsolidation = candidates.size() >= CONSOLIDATION_THRESHOLD;
        String prompt = buildConsolidatePrompt(candidates, needsConsolidation);

        try {
            List<Message> messages = List.of(Message.user(prompt));
            Map<String, Object> options = Map.of(
                    "max_tokens", EVOLUTION_MAX_TOKENS,
                    "temperature", EVOLUTION_TEMPERATURE,
                    "_usage_source", "memory",
                    "_usage_origin", "MemoryEvolver.consolidate"
            );
            LLMResponse response = provider.chat(messages, null, model, options);
            String result = response.getContent();

            if (StringUtils.isBlank(result)) {
                outcome.message = "model returned empty output";
                outcome.degraded = true;
                return outcome;
            }

            // R-NEW-05：先完成操作式整合 CAS，再落盘晋升与截断。
            // promoteEntries/boundContentByIds 都会写 memories.json，若先于 CAS
            // 落盘，replaceEntriesIfUnchanged 对基准 snapshotHash 的比对必然失配，
            // 操作式重写永远降级 append-only（继承自父提交的存量缺陷）。
            // topics/*.md 不参与 snapshotHash（只含 index+memories.json），可在 CAS 前写。
            // 解析主题文件输出
            outcome.topicsWritten = parseAndWriteTopics(result);

            // 如果需要整合，解析并应用操作式输出（FR-DR-R02）
            if (needsConsolidation) {
                List<ConsolidationOp> ops = parseOperations(result);
                if (!ops.isEmpty()) {
                    applyOperations(ops, currentEntries, snapshotHash, outcome);
                } else {
                    // 模型未输出操作：退回整体文本解析，只允许 append-only 语义
                    List<MemoryEntry> consolidated = parseMemoryLines(result, "MEMORY",
                            "evolution_consolidate", MemoryOrigin.AGENT, MemorySessionKind.INTERACTIVE);
                    if (!consolidated.isEmpty()) {
                        memoryStore.appendEntries(consolidated);
                        outcome.appendedFallback = consolidated.size();
                        logger.warn("Model output had no valid operations; used append-only fallback", Map.of(
                                "entries", consolidated.size()));
                    }
                }
            }
            // CAS 完成后按 id 落盘晋升标记与 token 截断（N-07）：被 MERGE/DELETE
            // 掉的候选 id 自然失配跳过；append-only 降级时候选仍在库，照常晋升。
            // 截断在 diary 留痕，不静默。
            //
            // §8.1.3：candidates 里可能含已晋升条目（它们仍要进整合提示词，让模型
            // 看到"我已经知道什么"以便合并去重，故不在此处剔除），但标记与计数只能
            // 针对尚未晋升的子集——否则 metricPromotions 会重复累加，界面上的
            // 「本次加入长期记忆 N」随之虚高。outcome.candidateCount 保持不动，
            // 运行态转移（no_candidates / success）不受影响。
            List<MemoryEntry> promotable = candidates.stream()
                    .filter(entry -> !entry.isPromoted())
                    .toList();
            memoryStore.promoteEntries(promotable);
            metricPromotions.addAndGet(promotable.size());
            int boundedPromotions = memoryStore.boundContentByIds(
                    promotable.stream().map(MemoryEntry::getId).collect(java.util.stream.Collectors.toSet()),
                    this::boundedByTokens);
            if (boundedPromotions > 0) {
                appendDiarySafely("Consolidation", "- " + boundedPromotions
                        + " promoted snippets bounded by maxPromotedSnippetTokens.");
            }

            if (outcome.message == null || outcome.message.isBlank()) {
                outcome.message = "consolidation completed";
            }
            return outcome;
        } catch (Exception e) {
            logger.error("Failed to consolidate memories", Map.of("error", e.getMessage()));
            outcome.degraded = true;
            outcome.message = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
            return outcome;
        }
    }

    /**
     * 构建整合提示词。
     */
    private String buildConsolidatePrompt(List<MemoryEntry> currentEntries, boolean needsConsolidation) {
        StringBuilder prompt = new StringBuilder();
        prompt.append("你是一个记忆管理系统。请分析以下结构化记忆，完成指定任务。\n\n");

        // 任务一：归类到主题文件
        prompt.append("## 任务一：归类到主题文件\n\n");
        prompt.append("将下方记忆按主题归类，为每个主题生成一个 Markdown 内容块。\n");
        prompt.append("每个主题按以下格式输出：\n");
        prompt.append("TOPIC|主题名称（英文短横线命名，如 user-preferences）\n");
        prompt.append("主题内容（Markdown 格式，简洁的要点列表）\n");
        prompt.append("END_TOPIC\n\n");
        prompt.append("常见主题示例：user-preferences, project-patterns, lessons-learned, key-facts\n");
        prompt.append("- 每个主题应包含 2-10 条相关要点\n");
        prompt.append("- 合并重复信息，保留最新/最准确的版本\n");
        prompt.append("- 如果某条记忆不属于任何主题，可以跳过\n\n");

        // 任务二：整合记忆（条件触发）——FR-DR-R02：模型输出操作决策而非整体替换文本
        if (needsConsolidation) {
            prompt.append("## 任务二：整合结构化记忆（操作式输出）\n\n");
            prompt.append("当前记忆数量较多（").append(currentEntries.size()).append(" 条），请输出整合操作：\n");
            prompt.append("- 合并重复项、解决矛盾信息、移除已归类到主题文件的内容\n");
            prompt.append("- 每条操作占一行，格式（只能使用以下四种操作，禁止输出其他操作）：\n");
            prompt.append("  OP|DELETE|条目ID|理由\n");
            prompt.append("  OP|REPLACE|条目ID|重要性|标签1,标签2|新内容\n");
            prompt.append("  OP|MERGE|条目ID1,条目ID2|重要性|标签1,标签2|合并后内容\n");
            prompt.append("  OP|ADD|重要性|标签1,标签2|新内容\n");
            prompt.append("- 重要性评分：0.0 到 1.0；条目 ID 必须来自下方列表，不得编造\n");
            prompt.append("- 每个条目 ID 只能出现在一条操作中\n\n");
        }

        // 当前记忆列表
        prompt.append("## 当前结构化记忆\n\n");
        for (int i = 0; i < currentEntries.size(); i++) {
            MemoryEntry entry = currentEntries.get(i);
            prompt.append(String.format("%d. [ID=%s, 重要性=%.1f, 标签=%s, 来源=%s] %s\n",
                    i + 1, entry.getId(), entry.getImportance(), entry.getTags(),
                    entry.getSource(), boundedByTokens(entry.getContent())));
        }

        // 现有主题文件列表（避免重复创建）
        List<String> existingTopics = memoryStore.listTopics();
        if (!existingTopics.isEmpty()) {
            prompt.append("\n## 已有主题文件（请更新而非重复创建）\n\n");
            for (String topic : existingTopics) {
                String content = memoryStore.readTopic(topic);
                String firstLine = content.split("\n")[0];
                prompt.append("- ").append(topic).append(": ").append(firstLine).append("\n");
            }
        }

        return prompt.toString();
    }

    /**
     * 解析 LLM 输出中的主题文件块并写入。
     */
    private int parseAndWriteTopics(String llmOutput) {
        String[] lines = llmOutput.split("\n");
        String currentTopicName = null;
        StringBuilder currentTopicContent = null;
        int topicsWritten = 0;

        for (String line : lines) {
            String trimmed = line.trim();

            if (trimmed.startsWith("TOPIC|")) {
                currentTopicName = trimmed.substring("TOPIC|".length()).trim()
                        .toLowerCase().replaceAll("[^a-z0-9\\-]", "-");
                currentTopicContent = new StringBuilder();
            } else if ("END_TOPIC".equals(trimmed) && currentTopicName != null && currentTopicContent != null) {
                String content = currentTopicContent.toString().trim();
                if (StringUtils.isNotBlank(content)) {
                    // 如果主题已存在，合并内容
                    String existing = memoryStore.readTopic(currentTopicName);
                    if (StringUtils.isNotBlank(existing)) {
                        content = existing + "\n\n---\n\n" + content;
                    }
                    memoryStore.writeTopic(currentTopicName, content);
                    topicsWritten++;
                }
                currentTopicName = null;
                currentTopicContent = null;
            } else if (currentTopicContent != null) {
                currentTopicContent.append(line).append("\n");
            }
        }

        if (topicsWritten > 0) {
            logger.info("Wrote topic files from consolidation", Map.of("count", topicsWritten));
        }
        return topicsWritten;
    }

    // ==================== FR-DR-R02：操作式安全整合 ====================

    /** 模型输出的整合操作决策。 */
    record ConsolidationOp(String type, List<String> targetIds, double importance,
                           List<String> tags, String content, String reason) {}

    /** 整合允许的最大结果体积（字节），超过即拒绝重写。 */
    private static final int MAX_CONSOLIDATED_BYTES = 512 * 1024;

    /**
     * 解析操作式输出。未知操作、缺字段、非法重要性的行直接跳过；
     * 全部行都无效时返回空列表（调用方退回 append-only）。
     */
    List<ConsolidationOp> parseOperations(String llmOutput) {
        List<ConsolidationOp> ops = new ArrayList<>();
        for (String rawLine : llmOutput.split("\n")) {
            String line = rawLine.trim();
            if (!line.startsWith("OP|")) continue;
            String[] parts = line.split("\\|", -1);
            try {
                switch (parts[1].trim().toUpperCase()) {
                    case "DELETE" -> {
                        if (parts.length >= 4 && !parts[2].isBlank()) {
                            ops.add(new ConsolidationOp("DELETE",
                                    List.of(parts[2].trim()), 0, List.of(), "", parts[3].trim()));
                        }
                    }
                    case "REPLACE" -> {
                        if (parts.length >= 6 && !parts[2].isBlank()) {
                            ops.add(new ConsolidationOp("REPLACE",
                                    List.of(parts[2].trim()), Double.parseDouble(parts[3]),
                                    parseTags(parts[4]), parts[5].trim(), ""));
                        }
                    }
                    case "MERGE" -> {
                        if (parts.length >= 6 && !parts[2].isBlank()) {
                            List<String> ids = Arrays.stream(parts[2].split(","))
                                    .map(String::trim).filter(id -> !id.isEmpty()).toList();
                            ops.add(new ConsolidationOp("MERGE",
                                    ids, Double.parseDouble(parts[3]), parseTags(parts[4]), parts[5].trim(), ""));
                        }
                    }
                    case "ADD" -> {
                        if (parts.length >= 5) {
                            ops.add(new ConsolidationOp("ADD",
                                    List.of(), Double.parseDouble(parts[2]), parseTags(parts[3]),
                                    parts[4].trim(), ""));
                        }
                    }
                    default -> logger.debug("Rejected unknown consolidation op", Map.of("line", line));
                }
            } catch (NumberFormatException e) {
                logger.debug("Skipped malformed op line: " + line);
            }
        }
        return ops;
    }

    private static List<String> parseTags(String raw) {
        return Arrays.stream(raw.split(","))
                .map(String::trim).filter(tag -> !tag.isEmpty()).toList();
    }

    /**
     * 应用操作到 pre-image 副本，全部校验通过才整体替换；任何失败走 append-only。
     * 校验：悬空 ID、重复目标、丢失比例、来源非空、结果体积、并发哈希。
     * 污染传播：合并/替换结果若引用了 UNTRUSTED/SYSTEM 来源，结果继承不可信 origin。
     */
    void applyOperations(List<ConsolidationOp> ops, List<MemoryEntry> preImage,
                         String snapshotHash, ConsolidationResult outcome) {
        // 悬空 ID 与重复目标检查
        Map<String, MemoryEntry> byId = new LinkedHashMap<>();
        preImage.forEach(entry -> byId.put(entry.getId(), entry));
        Set<String> touchedTargets = new LinkedHashSet<>();
        for (ConsolidationOp op : ops) {
            for (String id : op.targetIds()) {
                if (!byId.containsKey(id)) {
                    rejectRewrite(outcome, "dangling entry id: " + id);
                    return;
                }
                if (!touchedTargets.add(id)) {
                    rejectRewrite(outcome, "duplicate target id: " + id);
                    return;
                }
            }
            if (!"DELETE".equals(op.type()) && StringUtils.isBlank(op.content())) {
                rejectRewrite(outcome, "empty content for " + op.type());
                return;
            }
        }

        // 应用到副本
        List<MemoryEntry> working = new ArrayList<>(preImage);
        List<MemoryEntry> created = new ArrayList<>();
        for (ConsolidationOp op : ops) {
            switch (op.type()) {
                case "DELETE" -> working.removeIf(entry -> op.targetIds().contains(entry.getId()));
                case "REPLACE" -> {
                    MemoryEntry original = byId.get(op.targetIds().get(0));
                    working.removeIf(entry -> entry.getId().equals(op.targetIds().get(0)));
                    MemoryEntry replacement = newEntryFrom(op, List.of(original));
                    working.add(replacement);
                    created.add(replacement);
                }
                case "MERGE" -> {
                    List<MemoryEntry> sources = op.targetIds().stream().map(byId::get).toList();
                    working.removeIf(entry -> op.targetIds().contains(entry.getId()));
                    MemoryEntry merged = newEntryFrom(op, sources);
                    working.add(merged);
                    created.add(merged);
                }
                case "ADD" -> {
                    MemoryEntry added = newEntryFrom(op, List.of());
                    working.add(added);
                    created.add(added);
                }
                default -> { /* unknown op types were already rejected at parse */ }
            }
        }

        // 校验：丢失条数（比例上限 + 小库绝对宽限）、来源非空、体积预算
        long lostCount = preImage.size() - working.size();
        // 小规模记忆库允许至少 1 条绝对损失，否则任何合并都会被比例卡死
        long allowedLoss = Math.max(1, (long) Math.ceil(preImage.size()
                * deepConfig.getMaxPriorEntryLossFraction()));
        boolean allSourcesValid = working.stream().allMatch(entry ->
                entry.getOrigin() != null && entry.getSource() != null && !entry.getSource().isBlank());
        int resultBytes;
        try {
            resultBytes = AtomicJsonStoreUtil.MAPPER.writeValueAsString(working).getBytes(
                    java.nio.charset.StandardCharsets.UTF_8).length;
        } catch (Exception e) {
            rejectRewrite(outcome, "result serialization failed");
            return;
        }
        boolean structurallySafe = lostCount <= allowedLoss
                && allSourcesValid
                && resultBytes <= MAX_CONSOLIDATED_BYTES;
        if (!structurallySafe) {
            rejectRewrite(outcome, String.format(
                    "validation failed (lost=%d, allowed=%d, sourcesValid=%s, bytes=%d)",
                    lostCount, allowedLoss, allSourcesValid, resultBytes));
            return;
        }

        // 持久 pre-image（FR-DR-R02）：应用前保存，供审阅/恢复
        persistPreImage(preImage, snapshotHash);

        boolean replaced = memoryStore.replaceEntriesIfUnchanged(working, snapshotHash);
        if (!replaced) {
            // 并发修改：绝不覆盖他人改动，走 append-only
            memoryStore.appendEntries(created);
            outcome.appendedFallback = created.size();
            metricRewriteRejections.incrementAndGet();
            metricAppendFallbackEntries.addAndGet(created.size());
            logger.warn("Memory rewrite rejected (concurrent change); used append-only fallback", Map.of(
                    "created", created.size()));
            return;
        }
        metricOpsApplied.incrementAndGet();
        metricAppendFallbackEntries.addAndGet(0);
        outcome.replaced = ops.size();
        logger.info("Memory consolidation applied via operations", Map.of(
                "ops", ops.size(),
                "before", preImage.size(),
                "after", working.size()));
    }

    /** 从操作构造新条目；污染传播：任一来源不可信 → 结果不可信。 */
    private MemoryEntry newEntryFrom(ConsolidationOp op, List<MemoryEntry> sources) {
        boolean tainted = sources.stream().anyMatch(source ->
                source.getOrigin() == MemoryOrigin.UNTRUSTED || source.getOrigin() == MemoryOrigin.SYSTEM);
        String sourceRef = sources.isEmpty() ? "evolution_consolidate"
                : ("consolidate:from=" + sources.stream().map(MemoryEntry::getId)
                        .collect(Collectors.joining(",")));
        MemoryEntry entry = new MemoryEntry(boundedByTokens(op.content()),
                op.importance(), op.tags(), sourceRef,
                tainted ? MemoryOrigin.UNTRUSTED : MemoryOrigin.AGENT,
                sources.stream().map(MemoryEntry::getSessionKind)
                        .findFirst().orElse(MemorySessionKind.INTERACTIVE));
        entry.setConsolidationCount(1);
        entry.setPromoted(true);
        return entry;
    }

    /** Approximate one token as four UTF-16 code units for bounded snippets. */
    private String boundedByTokens(String value) {
        if (value == null) return "";
        int maxChars = Math.max(1, deepConfig.getMaxPromotedSnippetTokens()) * 4;
        String normalized = value.trim();
        return normalized.length() <= maxChars ? normalized : normalized.substring(0, maxChars) + "...";
    }

    private void rejectRewrite(ConsolidationResult outcome, String reason) {
        outcome.appendedFallback = 0;
        outcome.message = "rewrite rejected: " + reason;
        metricRewriteRejections.incrementAndGet();
        logger.warn("Consolidation rewrite rejected", Map.of("reason", reason));
    }

    /** 持久保存 pre-image（含哈希），供失败审阅与恢复；文件有界（只保留最近一次）。 */
    private void persistPreImage(List<MemoryEntry> preImage, String snapshotHash) {
        try {
            java.nio.file.Path file = java.nio.file.Paths.get(
                    memoryStore.getWorkspace(), "memory", "dreaming", "pre-image.json");
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("hash", snapshotHash);
            payload.put("savedAt", java.time.Instant.now().toString());
            payload.put("entryCount", preImage.size());
            AtomicJsonStoreUtil.write(file, payload, preImage);
        } catch (Exception e) {
            logger.warn("Failed to persist pre-image", Map.of(
                    "error", e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage()));
        }
    }

    /** pre-image 写入的小工具（避免 MemoryEvolver 直接依赖 ObjectMapper 细节）。 */
    private static final class AtomicJsonStoreUtil {
        private static final ObjectMapper MAPPER = new ObjectMapper()
                .registerModule(new com.fasterxml.jackson.datatype.jsr310.JavaTimeModule())
                .enable(com.fasterxml.jackson.databind.SerializationFeature.INDENT_OUTPUT)
                .disable(com.fasterxml.jackson.databind.SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);

        static void write(java.nio.file.Path file, Map<String, Object> header, Object entries) {
            Map<String, Object> payload = new LinkedHashMap<>(header);
            payload.put("entries", entries);
            try {
                AtomicJsonStore.writeVersioned(file, MAPPER, 1, payload);
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        }
    }

    /** Snapshot consumed by the Dreams UI and diagnostics endpoints. */
    public Map<String, Object> statusSnapshot() {
        com.zl.ai.gladosclaw.evolution.EvolutionRunState state = evolutionState;
        Map<String, Object> status = new LinkedHashMap<>();
        status.put("lastRunStatus", lastRunStatus);
        status.put("lastRunMessage", lastRunMessage);
        status.put("lastEvolutionAt", state == null || state.lastSuccessAtMs() == 0
                ? null : state.lastSuccessAtMs());
        status.put("lastAttemptAt", state == null || state.lastAttemptAtMs() == 0
                ? null : state.lastAttemptAtMs());
        status.put("nextAllowedAtMs", state == null ? null : state.nextAllowedAtMs());
        status.put("processedWatermarkMs", state == null ? null : state.processedWatermarkMs());
        status.put("consecutiveFailures", state == null ? 0 : state.consecutiveFailures());
        status.put("entryCount", memoryStore.getEntries().size());
        status.put("promotionCandidates", memoryStore.getPromotionCandidates().size());
        status.put("providerAvailable", provider != null);
        status.put("diaryFile", dreamDiary.getFile().toString());
        // 需求 §6.2 / §6.3：阶段真实产出（短期候选数 / 反思候选数），页面据此说明阶段做了什么
        var light = lastLightExtraction;
        status.put("shortTermCandidatesExtracted", light == null ? null : light.added());
        var rem = lastRemExtraction;
        status.put("reflectionCandidatesRecorded", rem == null ? null : rem.added());
        status.put("pendingReflections", reflectionStore.counts()
                .getOrDefault(com.zl.ai.gladosclaw.memory.reflection.ReflectionItem.STATUS_PENDING, 0));
        Map<String, Object> metrics = new LinkedHashMap<>();
        metrics.put("opsApplied", metricOpsApplied.get());
        metrics.put("rewriteRejections", metricRewriteRejections.get());
        metrics.put("appendFallbackEntries", metricAppendFallbackEntries.get());
        metrics.put("promotions", metricPromotions.get());
        metrics.put("diaryDegradedWrites", metricDiaryDegraded.get());
        metrics.put("extractionDeduped", metricExtractionDeduped.get());
        metrics.put("phaseLightMs", lightDurationMs);
        metrics.put("phaseRemMs", remDurationMs);
        metrics.put("phaseDeepMs", deepDurationMs);
        status.put("metrics", metrics);
        status.put("phases", Map.of(
                "light", "implemented",
                "rem", "implemented",
                "deep", "implemented"));
        return status;
    }

    /** 手动晋升的真实结果状态（N-06）。 */
    public enum PromotionStatus { APPLIED, PREVIEW_ONLY, SKIPPED_BUSY, NO_CANDIDATES, CANDIDATES_CHANGED }

    /** 晋升结果：状态 + 参与本次决策的候选快照。 */
    public record PromotionResult(PromotionStatus status, List<MemoryEntry> candidates) {}

    /**
     * 候选指纹（N-06 服务端版本锁）：与前端 dreamsCandidateFingerprint 同一算法——
     * 只用稳定字段 id/content/importance 拼接排序再拼接，用于预览与提交之间
     * 检测候选集变化。不得纳入 computeScore 等含时间衰减的派生值：两次计算
     * 毫秒级漂移会让任何真实用户的提交永远拿到 CANDIDATES_CHANGED。
     */
    public String candidateFingerprint(List<MemoryEntry> candidates) {
        return candidates.stream()
                .map(entry -> String.join("\u001f",
                        entry.getId() == null ? "" : entry.getId(),
                        entry.getContent() == null ? "" : entry.getContent(),
                        String.valueOf(entry.getImportance())))
                .sorted()
                .collect(java.util.stream.Collectors.joining("\u001e"));
    }

    /**
     * Preview or apply deterministic promotion without requiring an LLM call.
     *
     * <p>DR-03：候选筛选复用 {@link MemoryStore#getPromotionCandidates()} 的同一门槛，
     * 保证页面预览与后端应用一致。DR-02：应用时接入按工作空间共享的运行协调器，
     * 若已有整合任务在跑则只返回预览、不制造并发索引重建。</p>
     *
     * <p>N-06：返回真实状态而非把预览伪装成已写入；{@code expectedFingerprint}
     * 非空时在写入前重算候选指纹，不匹配返回 {@link PromotionStatus#CANDIDATES_CHANGED}
     * 且零写入。N-07：晋升片段受 {@code maxPromotedSnippetTokens} 约束并在 diary
     * 留痕。写入失败记录 failed 并向上抛出，不再假记 success。</p>
     */
    public PromotionResult promoteCandidates(int limit, boolean apply, String expectedFingerprint) {
        int boundedLimit = limit <= 0 ? Integer.MAX_VALUE : Math.min(limit, 1000);
        List<MemoryEntry> candidates = memoryStore.getPromotionCandidates().stream()
                .sorted(Comparator.comparingDouble(
                        (MemoryEntry entry) -> memoryStore.evaluatePromotion(entry).score()).reversed())
                .limit(boundedLimit)
                .toList();
        return promote(candidates, apply, expectedFingerprint);
    }

    /**
     * 只晋升指定 id 的候选（需求 §8.3 记忆确认 / §12.2 confirm）。
     *
     * <p>与批量晋升走完全相同的门槛、版本锁与协调器：调用方不能通过"指定 id"
     * 绕过 {@link MemoryStore#getPromotionCandidates()} 的筛选。不在候选集里的 id
     * 会被静默忽略，返回的 {@code candidates} 就是实际参与决策的那批。</p>
     */
    public PromotionResult promoteCandidateIds(java.util.Collection<String> ids, boolean apply,
                                               String expectedFingerprint) {
        if (ids == null || ids.isEmpty()) {
            return new PromotionResult(PromotionStatus.NO_CANDIDATES, List.of());
        }
        Set<String> wanted = new HashSet<>(ids);
        List<MemoryEntry> candidates = memoryStore.getPromotionCandidates().stream()
                .filter(entry -> wanted.contains(entry.getId()))
                .sorted(Comparator.comparingDouble(
                        (MemoryEntry entry) -> memoryStore.evaluatePromotion(entry).score()).reversed())
                .toList();
        return promote(candidates, apply, expectedFingerprint);
    }

    private PromotionResult promote(List<MemoryEntry> candidates, boolean apply,
                                    String expectedFingerprint) {
        if (candidates.isEmpty()) {
            return new PromotionResult(PromotionStatus.NO_CANDIDATES, candidates);
        }
        if (!apply) {
            return new PromotionResult(PromotionStatus.PREVIEW_ONLY, candidates);
        }
        if (expectedFingerprint != null && !expectedFingerprint.isBlank()
                && !candidateFingerprint(candidates).equals(expectedFingerprint)) {
            return new PromotionResult(PromotionStatus.CANDIDATES_CHANGED, candidates);
        }
        String workspace = memoryStore.getWorkspace();
        if (!MemoryEvolutionCoordinator.tryBegin(workspace)) {
            logger.info("Skipping manual promotion apply: evolution in flight; preview only", Map.of(
                    "workspace", workspace));
            return new PromotionResult(PromotionStatus.SKIPPED_BUSY, candidates);
        }
        try {
            memoryStore.promoteEntries(candidates);
            int truncated = memoryStore.boundContentByIds(
                    candidates.stream().map(MemoryEntry::getId).collect(java.util.stream.Collectors.toSet()),
                    this::boundedByTokens);
            metricPromotions.addAndGet(candidates.size());
            memoryStore.rebuildIndexNow();
            appendDiarySafely("Manual Promotion", "- Applied " + candidates.size()
                    + " promotion candidates to the MEMORY.md index."
                    + (truncated > 0 ? "\n- " + truncated
                            + " promoted snippets bounded by maxPromotedSnippetTokens." : "")
                    + "\n- Diary entries are not promotion sources.");
            long now = System.currentTimeMillis();
            runHistory.record("manual-promote", "success", now, now,
                    "manual promotion applied", Map.of("promoted", (long) candidates.size()));
            return new PromotionResult(PromotionStatus.APPLIED, candidates);
        } catch (RuntimeException e) {
            long now = System.currentTimeMillis();
            runHistory.record("manual-promote", "failed", now, now,
                    "manual promotion failed: " + e.getMessage(), Map.of());
            throw e;
        } finally {
            MemoryEvolutionCoordinator.end(workspace);
        }
    }

    /**
     * 撤销指定条目的晋升（需求 §5.7 / §8.2.5）。
     *
     * <p>与手动晋升共用同一把协调器与同一套失败语义：协调器被占用时零写入返回
     * {@link PromotionStatus#SKIPPED_BUSY}；写入抛异常时先记 {@code failed} 历史再重抛，
     * 绝不返回"已成功"（§8.2.8）。</p>
     *
     * <p>只接受当前确实处于晋升状态的 id：不在长期记忆里的 id 被静默忽略，
     * 因此本方法无法被用来改动未晋升条目。</p>
     */
    public PromotionResult unpromoteIds(java.util.Collection<String> ids) {
        if (ids == null || ids.isEmpty()) {
            return new PromotionResult(PromotionStatus.NO_CANDIDATES, List.of());
        }
        Set<String> wanted = new HashSet<>(ids);
        List<MemoryEntry> targets = memoryStore.getLongTermEntries().stream()
                .filter(entry -> wanted.contains(entry.getId()))
                .toList();
        if (targets.isEmpty()) {
            return new PromotionResult(PromotionStatus.NO_CANDIDATES, targets);
        }
        String workspace = memoryStore.getWorkspace();
        if (!MemoryEvolutionCoordinator.tryBegin(workspace)) {
            logger.info("Skipping manual un-promote: evolution in flight", Map.of("workspace", workspace));
            return new PromotionResult(PromotionStatus.SKIPPED_BUSY, targets);
        }
        try {
            int reverted = memoryStore.unpromoteEntries(
                    targets.stream().map(MemoryEntry::getId).toList());
            // 必须用 rebuildIndexNow：rebuildIndex 会因 CAS 失败提前返回，
            // 那样 MEMORY.md 里会残留已撤销的条目（与 promote 同一纪律）。
            memoryStore.rebuildIndexNow();
            appendDiarySafely("Promotion Rollback", "- Reverted " + reverted
                    + " promoted memories back to short-term observation."
                    + "\n- Truncated snippet text is not restored; only promotion state is reverted.");
            long now = System.currentTimeMillis();
            runHistory.record("manual-unpromote", "success", now, now,
                    "manual un-promote applied", Map.of("reverted", (long) reverted));
            return new PromotionResult(PromotionStatus.APPLIED, targets);
        } catch (RuntimeException e) {
            long now = System.currentTimeMillis();
            runHistory.record("manual-unpromote", "failed", now, now,
                    "manual un-promote failed: " + e.getMessage(), Map.of());
            throw e;
        } finally {
            MemoryEvolutionCoordinator.end(workspace);
        }
    }

    /**
     * 影子晋升评估（需求 §5.3 影子评估阶段）。
     *
     * <p>只读记忆快照 + 追加审计行，不写入任何长期记忆。自动晋升按 §11 在影子评估与
     * 安全审查完成前不得启用，因此这里没有任何写入分支。评估失败只记日志。</p>
     */
    private void runShadowEvaluation() {
        try {
            DreamingConfig.Automation automation = dreamingConfig == null
                    ? new DreamingConfig.Automation() : dreamingConfig.getAutomation();
            if (automation == null || !automation.shadowEnabled()) return;
            ShadowEvaluator evaluator = new ShadowEvaluator(memoryStore, automation,
                    new ShadowAuditStore(memoryStore.getWorkspace()));
            Map<String, Object> summary = evaluator.evaluateAndRecord();
            logger.info("Shadow promotion evaluation finished", summary);
        } catch (Exception e) {
            logger.warn("Shadow evaluation skipped", Map.of(
                    "error", e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage()));
        }
    }

    private void appendDiarySafely(String heading, String body) {
        try {
            dreamDiary.append(heading, body);
        } catch (RuntimeException e) {
            metricDiaryDegraded.incrementAndGet();
            logger.warn("Dream Diary write failed; continuing without diary output",
                    Map.of("error", e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage()));
        }
    }

    static final class ConsolidationResult {
        int candidateCount;
        int topicsWritten;
        int replaced;
        int appendedFallback;
        int promptEntriesOmitted;
        boolean degraded;
        String message = "";

        String diaryText() {
            return "- Outcome: " + (degraded ? "degraded" : "completed") + "\n"
                    + "- Candidates: " + candidateCount + "\n"
                    + "- Topics written: " + topicsWritten + "\n"
                    + "- Replaced entries: " + replaced + "\n"
                    + "- Append-only fallback entries: " + appendedFallback + "\n"
                    + "- Prompt entries omitted by cap: " + promptEntriesOmitted + "\n"
                    + "- Note: " + message;
        }
    }

    /**
     * 解析 LLM 输出中指定前缀的记忆行。
     * 格式：{prefix}|importance|tag1,tag2|content
     */
    private List<MemoryEntry> parseMemoryLines(String llmOutput, String prefix, String source) {
        return parseMemoryLines(llmOutput, prefix, source, MemoryOrigin.AGENT, MemorySessionKind.INTERACTIVE);
    }

    private List<MemoryEntry> parseMemoryLines(String llmOutput, String prefix, String source,
                                               MemoryOrigin origin, MemorySessionKind sessionKind) {
        List<MemoryEntry> entries = new ArrayList<>();
        String[] lines = llmOutput.split("\n");

        for (String line : lines) {
            line = line.trim();
            if (!line.startsWith(prefix + "|")) {
                continue;
            }

            String[] parts = line.split("\\|", 4);
            if (parts.length < 4) {
                continue;
            }

            try {
                double importance = Double.parseDouble(parts[1].trim());
                List<String> tags = Arrays.stream(parts[2].trim().split(","))
                        .map(String::trim)
                        .filter(tag -> !tag.isEmpty())
                        .collect(Collectors.toList());
                String content = parts[3].trim();

                if (StringUtils.isNotBlank(content)) {
                    MemoryEntry entry = new MemoryEntry(content, importance, tags, source, origin, sessionKind);
                    entries.add(entry);
                }
            } catch (NumberFormatException e) {
                logger.debug("Skipped malformed memory line: " + line);
            }
        }

        return entries;
    }

    // ==================== Phase 3: Prune & Index ====================

    /**
     * 衰减归档低分记忆 + 重建索引。
     * 纯计算操作，每次记忆整理 sweep 都执行。
     */
    private void pruneAndIndex() {
        decayAndArchive();
        memoryStore.rebuildIndex();
    }

    /**
     * 对低分记忆进行衰减和归档。
     *
     * 两个归档条件（满足任一即归档）：
     * 1. 综合得分低于 ARCHIVE_SCORE_THRESHOLD
     * 2. 活跃记忆总数超过 MAX_ACTIVE_ENTRIES
     */
    private void decayAndArchive() {
        List<MemoryEntry> currentEntries = new ArrayList<>(memoryStore.getEntries());
        if (currentEntries.isEmpty()) {
            return;
        }

        currentEntries.sort(Comparator.comparingDouble(MemoryEntry::computeScore));

        Set<MemoryEntry> toArchiveSet = new LinkedHashSet<>();

        // 条件 1：得分低于阈值
        for (MemoryEntry entry : currentEntries) {
            if (entry.computeScore() < ARCHIVE_SCORE_THRESHOLD) {
                toArchiveSet.add(entry);
            }
        }

        // 条件 2：超过最大活跃数量
        int remainingAfterScoreArchive = currentEntries.size() - toArchiveSet.size();
        if (remainingAfterScoreArchive > MAX_ACTIVE_ENTRIES) {
            int excessCount = remainingAfterScoreArchive - MAX_ACTIVE_ENTRIES;
            for (MemoryEntry entry : currentEntries) {
                if (excessCount <= 0) {
                    break;
                }
                if (!toArchiveSet.contains(entry)) {
                    toArchiveSet.add(entry);
                    excessCount--;
                }
            }
        }

        if (!toArchiveSet.isEmpty()) {
            memoryStore.archiveEntries(new ArrayList<>(toArchiveSet));
            logger.info("Archived low-score memories", Map.of(
                    "archived_count", toArchiveSet.size(),
                    "remaining_count", memoryStore.getEntries().size()));
        }
    }

    // ==================== 基于评估反馈的智能进化 ====================

    /**
     * 基于评估反馈的智能记忆进化。
     *
     * 根据反馈分数采取不同策略：
     * - 高分会话（> 0.8）：提炼为高重要性记忆，学习成功模式
     * - 低分会话（< 0.3）：分析失败原因，生成避坑记忆
     */
    public void evolveWithFeedback(EvaluationFeedback feedback) {
        if (feedback == null) {
            return;
        }

        double score = feedback.getPrimaryScore();
        String sessionKey = feedback.getSessionKey();

        logger.debug("Evolving with feedback", Map.of(
                "session", sessionKey != null ? sessionKey : "unknown",
                "score", score,
                "mode", feedback.getEvalMode()));

        if (score > 0.8) {
            extractHighValueMemories(feedback);
        } else if (score < 0.3) {
            extractLessonsLearned(feedback);
        }
    }

    private void extractHighValueMemories(EvaluationFeedback feedback) {
        String sessionKey = feedback.getSessionKey();
        String textualGradient = feedback.getTextualGradient();

        String content;
        if (StringUtils.isNotBlank(textualGradient)) {
            content = "[成功模式] " + textualGradient;
        } else {
            content = String.format("[成功会话] 会话 %s 获得高分 (%.2f)，表明当前处理方式有效",
                    sessionKey != null ? sessionKey : "unknown", feedback.getPrimaryScore());
        }

        List<String> tags = new ArrayList<>();
        tags.add("success_pattern");
        tags.add(feedback.getEvalMode() != null ? feedback.getEvalMode().name().toLowerCase() : "implicit");
        if (sessionKey != null && sessionKey.contains(":")) {
            tags.add(sessionKey.substring(0, sessionKey.indexOf(":")));
        }
        // FR-DR-R07：携带精确 session_key 标签，使 memory forget 能覆盖反馈派生条目
        if (sessionKey != null && !sessionKey.isBlank()) {
            tags.add("session_key:" + sessionKey);
        }

        memoryStore.addEntry(content, 0.7, tags, "evolution_feedback",
                MemoryOrigin.AGENT, MemorySessionKind.fromSessionKey(sessionKey));
        logger.info("Extracted high-value memory from positive feedback", Map.of(
                "session", sessionKey != null ? sessionKey : "unknown",
                "score", feedback.getPrimaryScore()));
    }

    private void extractLessonsLearned(EvaluationFeedback feedback) {
        String sessionKey = feedback.getSessionKey();
        String textualGradient = feedback.getTextualGradient();

        String content;
        if (StringUtils.isNotBlank(textualGradient)) {
            content = "[避坑经验] " + textualGradient;
        } else {
            StringBuilder sb = new StringBuilder("[待改进] ");
            if (feedback.hasMetric("tool_success_rate")) {
                double toolRate = feedback.getMetric("tool_success_rate");
                if (toolRate < 0.5) {
                    sb.append("工具调用成功率低 (").append(String.format("%.0f%%", toolRate * 100)).append("); ");
                }
            }
            if (feedback.hasMetric("retry_count")) {
                double retryRatio = feedback.getMetric("retry_count");
                if (retryRatio > 0.4) {
                    sb.append("用户多次重试; ");
                }
            }
            sb.append("会话评分: ").append(String.format("%.2f", feedback.getPrimaryScore()));
            content = sb.toString();
        }

        List<String> tags = new ArrayList<>();
        tags.add("lesson_learned");
        tags.add("improvement_needed");
        if (sessionKey != null && sessionKey.contains(":")) {
            tags.add(sessionKey.substring(0, sessionKey.indexOf(":")));
        }
        // FR-DR-R07：携带精确 session_key 标签，使 memory forget 能覆盖反馈派生条目
        if (sessionKey != null && !sessionKey.isBlank()) {
            tags.add("session_key:" + sessionKey);
        }

        memoryStore.addEntry(content, 0.8, tags, "evolution_feedback",
                MemoryOrigin.AGENT, MemorySessionKind.fromSessionKey(sessionKey));
        logger.info("Extracted lesson from negative feedback", Map.of(
                "session", sessionKey != null ? sessionKey : "unknown",
                "score", feedback.getPrimaryScore()));
    }
}
