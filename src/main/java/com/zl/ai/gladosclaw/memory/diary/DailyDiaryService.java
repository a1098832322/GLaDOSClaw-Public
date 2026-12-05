package com.zl.ai.gladosclaw.memory.diary;

import com.zl.ai.gladosclaw.config.DreamingConfig;
import com.zl.ai.gladosclaw.logger.GladosClawLogger;
import com.zl.ai.gladosclaw.memory.DreamDiaryStore;
import com.zl.ai.gladosclaw.memory.MemoryEvolutionCoordinator;
import com.zl.ai.gladosclaw.memory.MemoryStore;
import com.zl.ai.gladosclaw.memory.RunHistoryStore;
import com.zl.ai.gladosclaw.providers.LLMProvider;
import com.zl.ai.gladosclaw.providers.LLMResponse;
import com.zl.ai.gladosclaw.providers.Message;
import com.zl.ai.gladosclaw.session.SessionManager;
import com.zl.ai.gladosclaw.util.ActorScopes;
import com.zl.ai.gladosclaw.util.StringUtils;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 今日主对话日记生成（需求 §5）。
 *
 * <p>硬约束：</p>
 * <ul>
 *   <li>来源范围固定为 Web 主对话，前端传入的 scope 一律忽略（§13.1）；</li>
 *   <li>按工作空间时区分日（§5.6）；</li>
 *   <li>同一天幂等更新，不重复追加（§5.7）；</li>
 *   <li>生成前后各做一次敏感信息过滤（§13.2）；</li>
 *   <li>与自动梦境运行共用同一工作空间锁，防止并发覆盖（§5.6 / §13.5）；</li>
 *   <li>日记只是"AI 生成的对话总结"，绝不直接晋升为长期记忆（§13.3）。</li>
 * </ul>
 */
public final class DailyDiaryService {

    private static final GladosClawLogger logger = GladosClawLogger.getLogger("memory.diary");

    /** 模型输出前缀。 */
    private static final String PREFIX_TOPIC = "TOPIC";
    private static final String PREFIX_DECISION = "DECISION";
    private static final String PREFIX_PREFERENCE = "PREFERENCE";
    private static final String PREFIX_REFLECTION = "REFLECTION";
    private static final String PREFIX_FOLLOWUP = "FOLLOWUP";

    /** 单条日记条目的最大字符数（超出即截断，避免单条撑爆页面）。 */
    private static final int MAX_ITEM_CHARS = 400;

    private static final int MAX_OUTPUT_TOKENS = 2048;
    private static final double TEMPERATURE = 0.2;

    /** 生成结果状态。 */
    public enum GenerateStatus {
        /** 生成并写入了新版本。 */
        COMPLETED,
        /** 部分会话未能整理（部分输入超限被截断）。 */
        PARTIAL,
        /** 当天没有可整理的 Web 主对话。 */
        NO_CONTENT,
        /** 已有梦境整理在运行，本次未执行。 */
        SKIPPED_BUSY,
        /** 生成失败（模型不可用/输出不可解析）。 */
        FAILED
    }

    /** DREAMS.md 日记分区的写入结果（需求 §5.7：结构化日记与文件区段分别记录）。 */
    public enum DreamSectionStatus {
        /** 未尝试写入（例如没有可写正文）。 */
        NOT_ATTEMPTED,
        /** 已写入 DREAMS.md 日记分区。 */
        WRITTEN,
        /** 写入失败：结构化索引保留，但用户在 DREAMS.md 里看不到本次更新。 */
        FAILED
    }

    /** 生成结果。 */
    public record GenerateOutcome(GenerateStatus status, DailyDiary diary, String message) {
        public boolean applied() {
            return status == GenerateStatus.COMPLETED || status == GenerateStatus.PARTIAL;
        }

        /**
         * DREAMS.md 日记分区是否与结构化日记一致。
         *
         * <p>为 false 时调用方必须给出可见的部分完成状态与重试入口，不能只报"已更新"。</p>
         */
        public boolean dreamSectionWritten() {
            return diary != null
                    && DreamSectionStatus.WRITTEN.name().equals(diary.getDreamSectionStatus());
        }

        /** 面向用户的警告文案；两处都成功时为空串。 */
        public String warning() {
            if (dreamSectionWritten()) return "";
            String detail = diary == null ? null : diary.getDreamSectionError();
            String base = "结构化日记已保存，但 DREAMS.md 未能更新";
            return detail == null || detail.isBlank() ? base + "，可稍后重试同步。"
                    : base + "：" + detail + "。可稍后重试同步。";
        }
    }

    /** 落库结果：结构化索引与 DREAMS.md 分区分别记录，不合并成一个"成功"。 */
    private record PersistResult(DreamSectionStatus dreamSection, String error) {
    }

    private final MemoryStore memoryStore;
    private final SessionManager sessionManager;
    private final LLMProvider provider;
    private final String model;
    private final DailyDiaryStore diaryStore;
    private final DiaryExclusionStore exclusionStore;
    private final DreamDiaryStore dreamDiary;
    private final RunHistoryStore runHistory;
    private final DreamingConfig.Diary config;
    private final WebMainChatCollector collector;
    private final ZoneId zone;
    private final String timezoneId;
    /** 会话访问策略（需求 §13.6）：来源收集、可用性与排除操作共用同一判定。 */
    private final DiaryAccessPolicy accessPolicy;
    /** 当前用户；未启用隔离时可为空。 */
    private final String actor;
    /** 生成物携带的配置版本（需求 §16 阶段六）。 */
    private final String configVersion;

    public DailyDiaryService(MemoryStore memoryStore, SessionManager sessionManager,
                             LLMProvider provider, String model, String timezone,
                             DreamingConfig.Diary config) {
        this(memoryStore, sessionManager, provider, model, timezone, config, null);
    }

    public DailyDiaryService(MemoryStore memoryStore, SessionManager sessionManager,
                             LLMProvider provider, String model, String timezone,
                             DreamingConfig.Diary config, DreamingConfig dreamingConfig) {
        this(memoryStore, sessionManager, provider, model, timezone, config, dreamingConfig, null, null);
    }

    /**
     * @param actor        当前用户；为空时使用共享的单用户存储（未启用隔离）
     * @param accessPolicy 会话访问策略；为空时等价于不启用隔离
     */
    public DailyDiaryService(MemoryStore memoryStore, SessionManager sessionManager,
                             LLMProvider provider, String model, String timezone,
                             DreamingConfig.Diary config, DreamingConfig dreamingConfig,
                             String actor, DiaryAccessPolicy accessPolicy) {
        this.memoryStore = memoryStore;
        this.sessionManager = sessionManager;
        this.provider = provider;
        this.model = model;
        this.config = config == null ? new DreamingConfig.Diary() : config;
        String workspace = memoryStore == null ? "." : memoryStore.getWorkspace();
        this.accessPolicy = accessPolicy == null ? DiaryAccessPolicy.ALLOW_ALL : accessPolicy;
        this.actor = actor;
        this.diaryStore = new DailyDiaryStore(workspace, scopedActor());
        this.exclusionStore = new DiaryExclusionStore(workspace, scopedActor());
        this.dreamDiary = new DreamDiaryStore(workspace, timezone);
        this.runHistory = new RunHistoryStore(workspace);
        this.zone = resolveZone(timezone);
        this.timezoneId = timezone == null ? "" : timezone.trim();
        this.collector = new WebMainChatCollector(sessionManager, memoryStore, exclusionStore, zone,
                this.accessPolicy);
        // 配置版本始终有值：缺省时按默认配置计算，避免出现"不知道用哪版配置生成的"空字段
        this.configVersion = (dreamingConfig == null ? new DreamingConfig() : dreamingConfig).fingerprint();
    }

    /**
     * 存储作用域：只有启用隔离时才按 actor 分目录，单用户部署保持原共享路径。
     *
     * <p>隔离启用但 actor 不可解析时落到 {@link ActorScopes#UNRESOLVED_SCOPE}，而不是
     * 回退共享路径：这样的请求已经读不到任何会话，但它的写入也必须留在用户目录下，
     * 不能因为身份畸形就落到所有人可见的文件里。</p>
     */
    private String scopedActor() {
        if (!accessPolicy.enforcesIsolation()) return null;
        String normalized = ActorScopes.normalize(actor);
        return normalized == null ? ActorScopes.UNRESOLVED_SCOPE : actor;
    }

    /** 当前 actor 是否可写该会话（排除/恢复的前置门禁）。 */
    public boolean canWrite(String sessionKey) {
        return accessPolicy.canWrite(sessionKey, actor);
    }

    /** 当天主对话收集器；浅睡/快速眼动期与日记共用同一份范围判定。 */
    public WebMainChatCollector collector() {
        return collector;
    }

    // ==================== 查询 ====================

    /** 工作空间时区下的今天。 */
    public String today() {
        return LocalDate.now(zone).format(DateTimeFormatter.ISO_LOCAL_DATE);
    }

    /** 工作空间时区下的前一天（自动日记在次日梦境周期中生成前一自然日）。 */
    public String previousDay() {
        return LocalDate.now(zone).minusDays(1).format(DateTimeFormatter.ISO_LOCAL_DATE);
    }

    /**
     * 读取某天的日记；从未生成时返回一个状态为"未生成"的空对象，
     * 让页面可以渲染明确空状态而不是空白。
     */
    public DailyDiary diary(String date) {
        String target = normalizeDate(date);
        DailyDiary stored = diaryStore.get(target);
        if (stored != null) return stored;
        DailyDiary empty = new DailyDiary();
        empty.setDate(target);
        empty.setTimezone(timezoneId);
        empty.setStatus(DiaryStatus.NOT_GENERATED.name());
        return empty;
    }

    /** 某天纳入/排除的会话明细（需求 §12.1 GET /diary/{date}/sources）。 */
    public Map<String, Object> sources(String date, String actor) {
        String target = normalizeDate(date);
        DailyDiary diary = diaryStore.get(target);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("date", target);
        result.put("sourceScope", WebMainChatScope.SCOPE_WEB_MAIN_CHAT_ONLY);
        result.put("sources", visibleSources(diary == null ? List.of() : diary.getSources(), actor));
        return result;
    }

    public Map<String, Object> sources(String date) {
        return sources(date, actor);
    }

    /** 当前排除列表（供页面显示"不纳入今日日记"状态）。 */
    public Map<String, String> exclusions() {
        return exclusionStore.excludedReasons();
    }

    /**
     * 日记引用到的来源会话当前是否仍然可访问（需求 §5.5）。
     *
     * <p>来源被删除、或超出当前用户可见范围时返回 {@code false}，页面据此显示
     * "来源会话不可用，仅保留日记摘要"，而不是渲染一个必然打不开的链接。</p>
     *
     * <p>可见范围用 {@link DiaryAccessPolicy#canView} 判定，而不是"会话键存在"：
     * 存在不等于当前请求用户有权查看（需求 §13.6）。</p>
     */
    public Map<String, Boolean> sourceAvailability(DailyDiary diary, String actor) {
        Map<String, Boolean> availability = new LinkedHashMap<>();
        if (diary == null) return availability;
        var known = sessionManager == null ? java.util.Set.<String>of() : sessionManager.getSessionKeys();
        List<String> referenced = new ArrayList<>();
        diary.getTopics().forEach(item -> referenced.add(item.getSourceSessionKey()));
        diary.getDecisions().forEach(item -> referenced.add(item.getSourceSessionKey()));
        diary.getPreferences().forEach(item -> referenced.add(item.getSourceSessionKey()));
        diary.getFollowUps().forEach(item -> referenced.add(item.getSourceSessionKey()));
        diary.getReflections().forEach(item -> referenced.add(item.getSourceSessionKey()));
        for (String key : referenced) {
            if (key == null || key.isBlank()) continue;
            // 存在 + 有权查看 + 会话确实是 Web 主对话：三者都满足才允许渲染来源链接，
            // 否则页面必须显示"来源会话不可用，仅保留日记摘要"
            availability.putIfAbsent(key, known.contains(key)
                    && WebMainChatScope.isWebMainChat(key, metadataOf(key))
                    && accessPolicy.canView(key, actor));
        }
        return availability;
    }

    private com.zl.ai.gladosclaw.session.SessionMetadata metadataOf(String sessionKey) {
        if (sessionManager == null) return null;
        var summary = sessionManager.summarize(sessionKey);
        return summary == null ? null : summary.metadata();
    }

    public Map<String, Boolean> sourceAvailability(DailyDiary diary) {
        return sourceAvailability(diary, actor);
    }

    /** 过滤掉当前用户无权查看的来源会话（含"已被排除"的状态也不外泄）。 */
    private List<DiarySourceSession> visibleSources(List<DiarySourceSession> sources, String actor) {
        if (sources == null || sources.isEmpty()) return List.of();
        return sources.stream().filter(source -> accessPolicy.canView(source.getSessionKey(), actor)).toList();
    }

    /** 排除：前置写权限校验，无权时返回 false（调用方据此返回 403）。 */
    public boolean exclude(String sessionKey, String reason, String actor) {
        if (!accessPolicy.canWrite(sessionKey, actor)) return false;
        exclusionStore.exclude(sessionKey, reason == null ? "user_excluded" : reason);
        return true;
    }

    public void exclude(String sessionKey, String reason) {
        exclude(sessionKey, reason, actor);
    }

    /** 恢复：前置写权限校验，无权时返回 false。 */
    public boolean restore(String sessionKey, String actor) {
        if (!accessPolicy.canWrite(sessionKey, actor)) return false;
        return exclusionStore.restore(sessionKey);
    }

    public boolean restore(String sessionKey) {
        return restore(sessionKey, actor);
    }

    // ==================== 生成 ====================

    /**
     * 生成/更新某天的日记。
     *
     * @param date   自然日；为空时使用今天
     * @param manual 是否由用户点击"整理今天"触发
     */
    public GenerateOutcome generate(String date, boolean manual) {
        return generate(date, manual, actor);
    }

    /**
     * 生成/更新某天的日记。
     *
     * @param date   自然日；为空时使用今天
     * @param manual 是否由用户点击"整理今天"触发
     * @param actor  当前用户；决定来源收集范围与写入的存储作用域
     */
    public GenerateOutcome generate(String date, boolean manual, String actor) {
        String target = normalizeDate(date);
        String workspace = memoryStore == null ? "." : memoryStore.getWorkspace();
        // §13.5：与自动梦境运行共用同一工作空间锁，防止并发覆盖
        if (!MemoryEvolutionCoordinator.tryBegin(workspace)) {
            logger.info("Daily diary generation skipped: memory evolution in flight", Map.of(
                    "date", target));
            return new GenerateOutcome(GenerateStatus.SKIPPED_BUSY, diary(target),
                    "记忆整理正在进行中，请稍后再试");
        }
        long startedAt = System.currentTimeMillis();
        try {
            return generateLocked(target, manual, startedAt, actor);
        } finally {
            MemoryEvolutionCoordinator.end(workspace);
        }
    }

    private GenerateOutcome generateLocked(String target, boolean manual, long startedAt, String actor) {
        List<DiarySourceSession> candidates = collectSourceSessions(target, actor);
        List<DiarySourceSession> included = candidates.stream()
                .filter(source -> !source.isExcluded()).toList();

        DailyDiary previous = diaryStore.get(target);
        int nextVersion = previous == null ? 1 : Math.max(1, previous.getVersion()) + 1;

        if (included.isEmpty()) {
            DailyDiary diary = new DailyDiary();
            diary.setDate(target);
            diary.setTimezone(timezoneId);
            diary.setVersion(nextVersion);
            diary.setStatus(DiaryStatus.NO_CONTENT.name());
            diary.setGeneratedAt(Instant.now());
            diary.setManual(manual);
            diary.setConfigVersion(configVersion);
            diary.setSources(candidates);
            diary.setMessage(candidates.isEmpty()
                    ? "今天还没有可归档的主对话"
                    : "今天的 Web 主对话都已排除出日记");
            persist(diary);
            recordRun(target, "no_content", startedAt, diary.getMessage(), 0);
            return new GenerateOutcome(GenerateStatus.NO_CONTENT, diary, diary.getMessage());
        }

        if (provider == null) {
            DailyDiary diary = failedDiary(target, nextVersion, candidates, manual,
                    "模型暂不可用，稍后可在梦境设置中重试");
            persist(diary);
            recordRun(target, "failed", startedAt, diary.getMessage(), 0);
            return new GenerateOutcome(GenerateStatus.FAILED, diary, diary.getMessage());
        }

        WebMainChatCollector.Digest digest = buildDigest(included, target, actor);
        try {
            String prompt = buildPrompt(target, digest);
            LLMResponse response = provider.chat(List.of(Message.user(prompt)), null, model,
                    Map.of("max_tokens", MAX_OUTPUT_TOKENS, "temperature", TEMPERATURE,
                            "_usage_source", "memory", "_usage_origin", "DailyDiaryService.generate"));
            String output = response == null ? "" : response.getContent();
            if (StringUtils.isBlank(output)) {
                DailyDiary diary = failedDiary(target, nextVersion, candidates, manual,
                        "模型没有返回可用的总结内容");
                persist(diary);
                recordRun(target, "failed", startedAt, diary.getMessage(), 0);
                return new GenerateOutcome(GenerateStatus.FAILED, diary, diary.getMessage());
            }

            DailyDiary diary = new DailyDiary();
            diary.setDate(target);
            diary.setTimezone(timezoneId);
            diary.setVersion(nextVersion);
            diary.setGeneratedAt(Instant.now());
            diary.setManual(manual);
            diary.setConfigVersion(configVersion);
            diary.setSources(candidates);
            parseOutput(output, diary, digest);

            // §13.2：生成后再次过滤，模型可能把输入里的凭据原样抄回
            boolean redactedAfterGeneration = DiaryRedactor.redactDiary(diary);

            if (!diary.hasContent()) {
                diary.setStatus(DiaryStatus.NO_CONTENT.name());
                diary.setMessage("今天的主对话没有可总结的要点");
            } else if (digest.truncated()) {
                diary.setStatus(DiaryStatus.PARTIAL.name());
                diary.setMessage("部分会话内容超出单次整理上限，未能全部覆盖");
            } else {
                diary.setStatus(DiaryStatus.COMPLETED.name());
                diary.setMessage("");
            }
            diary.setContentHash(contentHash(diary));

            // §5.7：同一天按日期更新，不追加
            boolean unchanged = previous != null
                    && previous.getContentHash() != null
                    && previous.getContentHash().equals(diary.getContentHash());
            if (unchanged) {
                // 内容与上一版完全一致：保留原版本号，避免"刷新一次就涨一个版本"的噪声
                diary.setVersion(previous.getVersion());
            }
            persist(diary);
            recordRun(target, diary.getStatus().toLowerCase(Locale.ROOT), startedAt,
                    diary.getMessage(), diary.coveredSessionCount());
            if (redactedAfterGeneration) {
                logger.info("Diary content redacted after generation", Map.of("date", target));
            }
            return new GenerateOutcome(
                    DiaryStatus.PARTIAL.name().equals(diary.getStatus())
                            ? GenerateStatus.PARTIAL : GenerateStatus.COMPLETED,
                    diary, diary.getMessage());
        } catch (RuntimeException e) {
            String message = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
            logger.error("Daily diary generation failed", Map.of("date", target, "error", message));
            DailyDiary diary = failedDiary(target, nextVersion, candidates, manual,
                    "日记生成失败：" + message);
            persist(diary);
            recordRun(target, "failed", startedAt, diary.getMessage(), 0);
            return new GenerateOutcome(GenerateStatus.FAILED, diary, diary.getMessage());
        }
    }

    // ==================== 落库与 DREAMS.md 分区 ====================

    /**
     * 落库结构化日记，并把可读正文写入 {@code DREAMS.md} 的日记分区（需求 §5.7 / §10.5）。
     *
     * <p>两处写入分别记录结果：分区写入失败时结构化索引仍然可用，但必须把
     * {@code dreamSectionStatus=FAILED} 与失败原因写进日记对象，让 API 与页面显示
     * "部分完成"并提供重试入口，而不是把只写成功一半的整理报成完全成功
     * （验收 §3 P1）。</p>
     */
    private PersistResult persist(DailyDiary diary) {
        diaryStore.put(diary);
        try {
            dreamDiary.writeDiarySection(scopedActor(), diary.getDate(), renderMarkdown(diary));
            diary.setDreamSectionStatus(DreamSectionStatus.WRITTEN.name());
            diary.setDreamSectionError("");
            // 分区写入结果属于日记对象的一部分，状态变化后需要重新落库
            diaryStore.put(diary);
            return new PersistResult(DreamSectionStatus.WRITTEN, "");
        } catch (RuntimeException e) {
            String error = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
            diary.setDreamSectionStatus(DreamSectionStatus.FAILED.name());
            diary.setDreamSectionError(error);
            diaryStore.put(diary);
            logger.warn("Failed to write diary section into DREAMS.md; structured index kept", Map.of(
                    "date", diary.getDate(),
                    "error", error));
            return new PersistResult(DreamSectionStatus.FAILED, error);
        }
    }

    /**
     * 重试同步 DREAMS.md 日记分区（需求 §5.7 / 验收 §3 P1）。
     *
     * <p>不调用模型：直接用已落库的结构化日记重新渲染正文并写入分区。写入按
     * actor + 日期替换既有分区，因此重试是幂等的，不会重复追加。服务实例本身已经
     * 按请求 actor 构建（存储作用域与分区标记都取自同一个 actor），调用方不需要
     * 再传用户。</p>
     *
     * @return 同步后的日记对象；当天没有结构化日记时返回 null
     */
    public DailyDiary resyncDreamSection(String date) {
        String target = normalizeDate(date);
        DailyDiary diary = diaryStore.get(target);
        if (diary == null) return null;
        persist(diary);
        return diary;
    }

    /**
     * 渲染日记正文（需求 §5.3）。
     *
     * <p>正文首行固定标注"AI 生成的对话总结"，避免读者把日记当成权威事实
     * （§13.3）。空小节不输出，保持文件干净。</p>
     */
    String renderMarkdown(DailyDiary diary) {
        StringBuilder out = new StringBuilder();
        out.append("<!-- AI 生成的对话总结，不作为长期记忆来源 -->\n");
        out.append("- 范围：仅 Web 主对话 · 覆盖 ").append(diary.coveredSessionCount()).append(" 个会话");
        if (diary.excludedSessionCount() > 0) {
            out.append(" · 已排除 ").append(diary.excludedSessionCount()).append(" 个");
        }
        out.append('\n');
        if (diary.getGeneratedAt() != null) {
            out.append("- 生成时间：").append(diary.getGeneratedAt()).append('\n');
        }
        if (diary.getMessage() != null && !diary.getMessage().isBlank()) {
            out.append("- 状态说明：").append(diary.getMessage()).append('\n');
        }
        appendItems(out, "今天聊了什么", diary.getTopics(), diary);
        appendItems(out, "重要决定", diary.getDecisions(), diary);
        appendItems(out, "用户偏好与长期线索", diary.getPreferences(), diary);
        appendReflections(out, diary);
        appendItems(out, "后续事项", diary.getFollowUps(), diary);
        appendSources(out, diary);
        return out.toString();
    }

    private void appendItems(StringBuilder out, String heading, List<DiaryItem> items, DailyDiary diary) {
        if (items == null || items.isEmpty()) return;
        out.append("\n### ").append(heading).append('\n');
        for (DiaryItem item : items) {
            out.append("- ").append(item.getContent());
            String source = sourceLabel(item.getSourceSessionKey(), item.getSourceTitle(), item.getSourceTurn());
            if (!source.isBlank()) out.append("（").append(source).append("）");
            out.append('\n');
        }
    }

    private void appendReflections(StringBuilder out, DailyDiary diary) {
        if (diary.getReflections().isEmpty()) return;
        out.append("\n### 纠错与反思\n");
        for (DiaryReflection reflection : diary.getReflections()) {
            out.append("- ").append(reflectionTypeLabel(reflection.getType())).append('：')
                    .append(reflection.getContent());
            String source = sourceLabel(reflection.getSourceSessionKey(),
                    reflection.getSourceTitle(), reflection.getSourceTurn());
            if (!source.isBlank()) out.append("（").append(source).append("）");
            out.append('\n');
        }
    }

    private void appendSources(StringBuilder out, DailyDiary diary) {
        if (diary.getSources().isEmpty()) return;
        out.append("\n### 来源对话\n");
        for (DiarySourceSession source : diary.getSources()) {
            out.append("- ").append(source.getTitleSnapshot())
                    .append(" · ").append(maskedSessionKey(source.getSessionKey()))
                    .append(" · 第 ").append(Math.max(1, source.getTurnCount())).append(" 轮");
            if (source.isExcluded()) {
                out.append("（已排除：").append(source.getExclusionReason()).append("）");
            }
            out.append('\n');
        }
    }

    /** 会话键的脱敏引用：只保留前缀与末 4 位，避免把完整键写进用户文件。 */
    static String maskedSessionKey(String sessionKey) {
        if (sessionKey == null || sessionKey.isBlank()) return "";
        if (sessionKey.length() <= 8) return sessionKey;
        return sessionKey.substring(0, Math.min(4, sessionKey.length())) + "…"
                + sessionKey.substring(sessionKey.length() - 4);
    }

    private String sourceLabel(String sessionKey, String title, Integer turn) {
        if (sessionKey == null || sessionKey.isBlank()) return "";
        StringBuilder label = new StringBuilder();
        label.append(title == null || title.isBlank() ? maskedSessionKey(sessionKey) : title);
        if (turn != null) label.append(" · 第 ").append(turn).append(" 轮");
        return label.toString();
    }

    private static String reflectionTypeLabel(String type) {
        if (DiaryReflection.TYPE_USER_CORRECTION.equals(type)) return "用户纠正";
        if (DiaryReflection.TYPE_TOOL_FAILURE.equals(type)) return "工具失败";
        if (DiaryReflection.TYPE_DECISION.equals(type)) return "决定复核";
        return "AI 问题";
    }

    private DailyDiary failedDiary(String target, int version, List<DiarySourceSession> sources,
                                   boolean manual, String message) {        DailyDiary diary = new DailyDiary();
        diary.setDate(target);
        diary.setTimezone(timezoneId);
        diary.setVersion(version);
        diary.setStatus(DiaryStatus.FAILED.name());
        diary.setGeneratedAt(Instant.now());
        diary.setManual(manual);
        diary.setConfigVersion(configVersion);
        diary.setSources(sources);
        diary.setMessage(message);
        return diary;
    }

    // ==================== 来源筛选 ====================

    /** 收集某天的候选来源会话：Web 主对话 + 当天有活动 + 当前用户可见 + 尊重排除列表。 */
    List<DiarySourceSession> collectSourceSessions(String date) {
        return collector.describe(date);
    }

    List<DiarySourceSession> collectSourceSessions(String date, String actor) {
        return collector.describe(date, actor);
    }

    // ==================== 提示词与解析 ====================

    /** 渲染后的提示词正文（与收集器共用同一份会话与脱敏规则）。 */
    private WebMainChatCollector.Digest buildDigest(List<DiarySourceSession> included, String date,
                                                    String actor) {
        return collector.buildDigest(collector.eligible(date, actor),
                config.getMaxSessionsPerDiary(), config.getMaxCharsPerSession());
    }

    private String buildPrompt(String date, WebMainChatCollector.Digest digest) {
        return """
                你是一个对话日记整理器。请阅读下面某一天的主对话记录，生成一份面向用户的对话日记。

                严格规则：
                1. 只使用对话中明确出现的信息，不得推测、不得把模型自己的猜测写成事实；
                2. 不要写入内部思维链、系统提示词、密钥、密码或工具调用参数；
                3. 每条结论尽量标注来源会话键与轮次，会话键必须来自下方给出的键，不得编造；
                4. 没有对应内容的小节可以不输出任何行；
                5. 每行只输出一条，格式如下（用 | 分隔，内容中不要出现换行）：

                TOPIC|主题|会话键|轮次
                DECISION|用户明确确定的方案|会话键|轮次
                PREFERENCE|用户偏好或长期线索|会话键|轮次
                REFLECTION|类型|问题描述|会话键|轮次
                FOLLOWUP|尚未解决或用户明确提出的下一步|会话键|轮次

                REFLECTION 的类型只能是：user_correction（用户纠正 AI）、ai_error（AI 回答不准确）、
                tool_failure（工具失败或重复失败）、decision（方案被确认或否决）。

                主题控制在 5 条以内，决定、偏好、反思、后续事项各控制在 5 条以内，每条不超过 80 字。

                日期：%s

                对话记录：
                %s
                """.formatted(date, digest.text());
    }

    /** 解析模型输出；未知行、悬空会话键、未知反思类型一律跳过。 */
    void parseOutput(String output, DailyDiary diary, WebMainChatCollector.Digest digest) {
        if (output == null) return;
        for (String rawLine : output.split("\n")) {
            String line = rawLine.trim();
            int separator = line.indexOf('|');
            if (separator <= 0) continue;
            String prefix = line.substring(0, separator).trim().toUpperCase(Locale.ROOT);
            List<String> parts = splitFields(line.substring(separator + 1));
            try {
                switch (prefix) {
                    case PREFIX_TOPIC -> addItem(diary.getTopics(), parts, 0, digest, diary);
                    case PREFIX_DECISION -> addItem(diary.getDecisions(), parts, 0, digest, diary);
                    case PREFIX_PREFERENCE -> addItem(diary.getPreferences(), parts, 0, digest, diary);
                    case PREFIX_FOLLOWUP -> addItem(diary.getFollowUps(), parts, 0, digest, diary);
                    case PREFIX_REFLECTION -> addReflection(diary, parts, digest);
                    default -> logger.debug("Skipped unknown diary line prefix: " + prefix);
                }
            } catch (RuntimeException e) {
                logger.debug("Skipped malformed diary line: " + line);
            }
        }
    }

    private void addItem(List<DiaryItem> target, List<String> parts, int contentIndex,
                         WebMainChatCollector.Digest digest, DailyDiary diary) {
        if (parts.size() < 1) return;
        String content = boundedItem(parts.get(contentIndex));
        if (StringUtils.isBlank(content)) return;
        String sessionKey = parts.size() > 1 ? parts.get(1).trim() : "";
        Integer turn = parts.size() > 2 ? parseTurn(parts.get(2)) : null;
        if (!sessionKey.isBlank() && !digest.turnNumbers().containsKey(sessionKey)) {
            // 模型编造了会话键：保留内容但丢弃伪造来源（§5.5 不得伪造来源链接）
            sessionKey = "";
            turn = null;
        }
        target.add(new DiaryItem(content, sessionKey, titleFor(sessionKey, diary), turn));
    }

    private void addReflection(DailyDiary diary, List<String> parts, WebMainChatCollector.Digest digest) {
        if (parts.size() < 2) return;
        String type = parts.get(0).trim().toLowerCase(Locale.ROOT);
        if (!DiaryReflection.isKnownType(type)) {
            logger.debug("Skipped diary reflection with unknown type: " + type);
            return;
        }
        String content = boundedItem(parts.get(1));
        if (StringUtils.isBlank(content)) return;
        String sessionKey = parts.size() > 2 ? parts.get(2).trim() : "";
        Integer turn = parts.size() > 3 ? parseTurn(parts.get(3)) : null;
        if (!sessionKey.isBlank() && !digest.turnNumbers().containsKey(sessionKey)) {
            sessionKey = "";
            turn = null;
        }
        diary.getReflections().add(new DiaryReflection(type, content,
                sessionKey, titleFor(sessionKey, diary), turn, null));
    }

    private String titleFor(String sessionKey, DailyDiary diary) {
        if (sessionKey == null || sessionKey.isBlank()) return "";
        return diary.getSources().stream()
                .filter(source -> sessionKey.equals(source.getSessionKey()))
                .map(DiarySourceSession::getTitleSnapshot)
                .findFirst().orElse("");
    }

    private static List<String> splitFields(String value) {
        List<String> parts = new ArrayList<>();
        for (String part : value.split("\\|", -1)) {
            parts.add(part.trim());
        }
        return parts;
    }

    private static Integer parseTurn(String raw) {
        if (raw == null || raw.isBlank()) return null;
        try {
            int value = Integer.parseInt(raw.replaceAll("[^0-9]", ""));
            return value <= 0 ? null : value;
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static String boundedItem(String value) {
        if (value == null) return "";
        String normalized = value.replace('\n', ' ').trim();
        return normalized.length() <= MAX_ITEM_CHARS
                ? normalized : normalized.substring(0, MAX_ITEM_CHARS) + "…";
    }

    // ==================== 辅助 ====================

    private String dateOf(Instant instant) {
        return ZonedDateTime.ofInstant(instant, zone).toLocalDate()
                .format(DateTimeFormatter.ISO_LOCAL_DATE);
    }

    /** 规范化日期参数；非法输入回退到今天（服务端不接受任意字符串做文件名）。 */
    String normalizeDate(String date) {
        if (date == null || date.isBlank()) return today();
        try {
            return LocalDate.parse(date.trim(), DateTimeFormatter.ISO_LOCAL_DATE)
                    .format(DateTimeFormatter.ISO_LOCAL_DATE);
        } catch (RuntimeException e) {
            return today();
        }
    }

    private void recordRun(String date, String status, long startedAt, String message, int covered) {
        runHistory.record("daily-diary", status, startedAt, System.currentTimeMillis(),
                message == null ? "" : message,
                Map.of("date_epoch_days", (long) LocalDate.parse(date).toEpochDay(),
                        "covered_sessions", (long) covered));
    }

    private static String contentHash(DailyDiary diary) {
        StringBuilder seed = new StringBuilder();
        diary.getTopics().forEach(item -> seed.append(item.getContent()).append('\u001f'));
        diary.getDecisions().forEach(item -> seed.append(item.getContent()).append('\u001f'));
        diary.getPreferences().forEach(item -> seed.append(item.getContent()).append('\u001f'));
        diary.getFollowUps().forEach(item -> seed.append(item.getContent()).append('\u001f'));
        diary.getReflections().forEach(item -> seed.append(item.getType())
                .append(':').append(item.getContent()).append('\u001f'));
        seed.append(String.join(",", diary.sourceSessionIds()));
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] hash = digest.digest(seed.toString().getBytes(StandardCharsets.UTF_8));
            return java.util.HexFormat.of().formatHex(hash);
        } catch (Exception e) {
            return Integer.toHexString(seed.toString().hashCode());
        }
    }

    private static ZoneId resolveZone(String timezone) {
        if (timezone == null || timezone.isBlank()) return ZoneId.systemDefault();
        try {
            return ZoneId.of(timezone.trim());
        } catch (RuntimeException ignored) {
            return ZoneId.systemDefault();
        }
    }
}
