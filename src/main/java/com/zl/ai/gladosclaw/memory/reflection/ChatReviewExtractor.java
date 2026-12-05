package com.zl.ai.gladosclaw.memory.reflection;

import com.zl.ai.gladosclaw.config.DreamingConfig;
import com.zl.ai.gladosclaw.logger.GladosClawLogger;
import com.zl.ai.gladosclaw.memory.MemoryEntry;
import com.zl.ai.gladosclaw.memory.MemoryOrigin;
import com.zl.ai.gladosclaw.memory.MemorySessionKind;
import com.zl.ai.gladosclaw.memory.diary.WebMainChatCollector;
import com.zl.ai.gladosclaw.providers.LLMProvider;
import com.zl.ai.gladosclaw.providers.LLMResponse;
import com.zl.ai.gladosclaw.providers.Message;
import com.zl.ai.gladosclaw.util.StringUtils;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * 从当天 Web 主对话提取短期记忆候选与反思候选（需求 §6.2 / §6.3）。
 *
 * <p>浅睡与快速眼动期各调用一次模型，但提示词与输出契约完全分开：浅睡问"有哪些可能
 * 值得记住的信息"，快速眼动期问"哪里出了错、哪个决定被确认或否决"。两处都不写
 * {@code MEMORY.md}，也不把模型自述当成事实。</p>
 */
public final class ChatReviewExtractor {

    private static final GladosClawLogger logger = GladosClawLogger.getLogger("memory.chat-review");

    private static final int MAX_OUTPUT_TOKENS = 1536;
    private static final double TEMPERATURE = 0.2;
    /** 单条候选的最大字符数。 */
    private static final int MAX_ITEM_CHARS = 300;

    /**
     * 浅睡提取结果。
     *
     * <p>提取器只负责"产出候选"，写入由调用方完成：这样去重基准、来源标记与
     * 审计口径都由记忆层统一决定，提取器不会绕过记忆层的写入路径。</p>
     */
    public record LightResult(List<MemoryEntry> entries, int deduped, boolean truncated, String message) {
        public int added() {
            return entries.size();
        }

        public static LightResult skipped(String message) {
            return new LightResult(List.of(), 0, false, message);
        }
    }

    /** 快速眼动期提取结果。 */
    public record RemResult(int added, boolean truncated, String message) {
        public static RemResult skipped(String message) {
            return new RemResult(0, false, message);
        }
    }

    private final LLMProvider provider;
    private final String model;
    private final WebMainChatCollector collector;
    private final DreamingConfig.Diary config;
    /** 提取时使用的配置版本，随候选一起记录（需求 §16 阶段六）。 */
    private final String configVersion;

    public ChatReviewExtractor(LLMProvider provider, String model,
                               WebMainChatCollector collector, DreamingConfig.Diary config) {
        this(provider, model, collector, config, null);
    }

    public ChatReviewExtractor(LLMProvider provider, String model,
                               WebMainChatCollector collector, DreamingConfig.Diary config,
                               DreamingConfig dreamingConfig) {
        this.provider = provider;
        this.model = model;
        this.collector = collector;
        this.config = config == null ? new DreamingConfig.Diary() : config;
        this.configVersion = dreamingConfig == null ? "" : dreamingConfig.fingerprint();
    }

    /** 当前 Provider 是否可用；不可用时调用方应直接跳过而不是报失败。 */
    public boolean available() {
        return provider != null && collector != null;
    }

    /**
     * 浅睡：扫描当天主对话，提取用户明确表达的偏好、决定、事实与待办（需求 §6.2）。
     *
     * <p>产出的是<b>短期记忆候选</b>：写入结构化记忆但保持未晋升，既不进
     * {@code MEMORY.md}，也不能自我强化为可信证据。</p>
     *
     * @param existingContents 现有记忆正文，用于去重（调用方提供，避免本类直接依赖 MemoryStore）
     */
    public LightResult extractShortTermCandidates(String date, Set<String> existingContents) {
        if (!available()) return LightResult.skipped("模型或会话存储不可用");
        List<WebMainChatCollector.ChatSession> sessions = collector.eligible(date);
        if (sessions.isEmpty()) return LightResult.skipped("当天没有可扫描的 Web 主对话");

        WebMainChatCollector.Digest digest = collector.buildDigest(sessions,
                config.getMaxSessionsPerDiary(), config.getMaxCharsPerSession());
        String prompt = """
                你在做一次"浅睡"整理：从下面的主对话记录里，找出可能值得长期保留的信息。

                只提取用户明确表达过的内容，不要推测，也不要把你自己的判断写成事实：
                - 用户偏好（PREFERENCE）
                - 用户明确的决定或结论（DECISION）
                - 用户陈述的稳定事实（FACT）
                - 用户明确提出的待办（TODO）

                每行输出一条，格式（用 | 分隔，内容里不要换行）：
                MEM|类型|重要性|标签1,标签2|会话键|轮次|内容

                - 类型只能是 PREFERENCE / DECISION / FACT / TODO
                - 重要性是 0.0 到 1.0 之间的小数
                - 会话键必须来自下方给出的键，不得编造；轮次是该条出现的用户轮次
                - 每条不超过 60 字；最多输出 10 条；没有可提取的内容就只输出 NONE

                对话记录：
                %s
                """.formatted(digest.text());

        String output = call(prompt);
        if (output == null) return LightResult.skipped("模型未返回内容");

        List<MemoryEntry> extracted = new ArrayList<>();
        Set<String> known = new LinkedHashSet<>();
        if (existingContents != null) {
            existingContents.forEach(content -> known.add(normalize(content)));
        }
        int deduped = 0;
        for (String rawLine : output.split("\n")) {
            String line = rawLine.trim();
            if (!line.startsWith("MEM|")) continue;
            List<String> parts = splitFields(line.substring("MEM|".length()));
            if (parts.size() < 6) continue;
            String type = parts.get(0).toUpperCase(Locale.ROOT);
            if (!isKnownKind(type)) continue;
            String content = bounded(parts.get(5));
            if (StringUtils.isBlank(content)) continue;
            if (!known.add(normalize(content))) {
                deduped++;
                continue;
            }
            Double importance = parseImportance(parts.get(1));
            if (importance == null) importance = defaultImportance(type);
            List<String> tags = parseTags(parts.get(2));
            tags.add("short_term_candidate");
            tags.add(type.toLowerCase(Locale.ROOT));
            String sessionKey = parts.get(3).trim();
            if (!digest.turnNumbers().containsKey(sessionKey)) {
                // 模型编造的会话键：保留内容但丢弃伪造来源
                sessionKey = "";
            } else {
                tags.add("session_key:" + sessionKey);
            }
            MemoryEntry entry = new MemoryEntry(content, importance, tags,
                    "dream_chat_extract", MemoryOrigin.AGENT, MemorySessionKind.INTERACTIVE);
            entry.setConsolidationCount(0);
            extracted.add(entry);
        }
        return new LightResult(List.copyOf(extracted), deduped, digest.truncated(),
                extracted.isEmpty() ? "没有提取到新的短期候选" : "");
    }

    /**
     * 快速眼动期：回顾当天的纠错、失败和重要决定（需求 §6.3）。
     *
     * <p>产出的是<b>反思候选</b>：只写入反思队列，不会自动成为长期记忆。</p>
     */
    public RemResult extractReflections(String date, ReflectionItemStore store) {
        if (!available()) return RemResult.skipped("模型或会话存储不可用");
        List<WebMainChatCollector.ChatSession> sessions = collector.eligible(date);
        if (sessions.isEmpty()) return RemResult.skipped("当天没有可回顾的 Web 主对话");

        WebMainChatCollector.Digest digest = collector.buildDigest(sessions,
                config.getMaxSessionsPerDiary(), config.getMaxCharsPerSession());
        String prompt = """
                你在做一次"快速眼动期"回顾：从下面的主对话记录里，找出需要复核的问题。

                只记录对话中真实出现过的信号，不要推测：
                - 用户明确纠正了 AI（user_correction）
                - 用户表示答案不准确或不符合要求（ai_error）
                - 工具失败或同一问题反复失败（tool_failure）
                - 方案被用户确认或否决（decision）

                每行输出一条，格式（用 | 分隔，内容里不要换行）：
                REFLECTION|类型|会话键|轮次|内容

                - 类型只能是上面括号里的四种
                - 会话键必须来自下方给出的键，不得编造；轮次是该条出现的用户轮次
                - 每条不超过 60 字；最多输出 8 条；没有可回顾的内容就只输出 NONE

                对话记录：
                %s
                """.formatted(digest.text());

        String output = call(prompt);
        if (output == null) return RemResult.skipped("模型未返回内容");

        List<ReflectionItem> items = new ArrayList<>();
        for (String rawLine : output.split("\n")) {
            String line = rawLine.trim();
            if (!line.startsWith("REFLECTION|")) continue;
            List<String> parts = splitFields(line.substring("REFLECTION|".length()));
            if (parts.size() < 4) continue;
            String type = parts.get(0).trim().toLowerCase(Locale.ROOT);
            if (!ReflectionItem.isKnownType(type)) continue;
            String content = bounded(parts.get(3));
            if (StringUtils.isBlank(content)) continue;
            String sessionKey = parts.get(1).trim();
            Integer turn = parseTurn(parts.get(2));
            String title = "";
            if (!digest.turnNumbers().containsKey(sessionKey)) {
                sessionKey = "";
                turn = null;
            } else {
                title = titleOf(sessions, sessionKey);
            }
            ReflectionItem reflection = new ReflectionItem(UUID.randomUUID().toString(), type,
                    content, sessionKey, title, turn, evidenceLevel(type));
            reflection.setConfigVersion(configVersion);
            items.add(reflection);
        }
        int added = store == null ? 0 : store.addAll(items);
        return new RemResult(added, digest.truncated(),
                added == 0 ? "没有新的反思候选" : "");
    }

    // ==================== 内部工具 ====================

    private String call(String prompt) {
        try {
            LLMResponse response = provider.chat(List.of(Message.user(prompt)), null, model,
                    Map.of("max_tokens", MAX_OUTPUT_TOKENS, "temperature", TEMPERATURE,
                            "_usage_source", "memory", "_usage_origin", "ChatReviewExtractor.call"));
            String content = response == null ? "" : response.getContent();
            return StringUtils.isBlank(content) ? null : content;
        } catch (RuntimeException e) {
            logger.warn("Chat review model call failed", Map.of(
                    "error", e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage()));
            return null;
        }
    }

    private static boolean isKnownKind(String kind) {
        return "PREFERENCE".equals(kind) || "DECISION".equals(kind)
                || "FACT".equals(kind) || "TODO".equals(kind);
    }

    private static double defaultImportance(String kind) {
        return switch (kind) {
            case "PREFERENCE" -> 0.7;
            case "DECISION" -> 0.65;
            case "FACT" -> 0.6;
            default -> 0.5;
        };
    }

    private static Double parseImportance(String raw) {
        try {
            double value = Double.parseDouble(raw.trim());
            return Math.max(0.0, Math.min(1.0, value));
        } catch (RuntimeException e) {
            return null;
        }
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

    private static List<String> parseTags(String raw) {
        List<String> tags = new ArrayList<>();
        if (raw == null) return tags;
        for (String tag : raw.split(",")) {
            String trimmed = tag.trim();
            if (!trimmed.isEmpty()) tags.add(trimmed);
        }
        return tags;
    }

    private static List<String> splitFields(String value) {
        List<String> parts = new ArrayList<>();
        for (String part : value.split("\\|", -1)) {
            parts.add(part.trim());
        }
        return parts;
    }

    private static String titleOf(List<WebMainChatCollector.ChatSession> sessions, String sessionKey) {
        return sessions.stream()
                .filter(session -> sessionKey.equals(session.sessionKey()))
                .map(WebMainChatCollector.ChatSession::title)
                .findFirst().orElse("");
    }

    private static String evidenceLevel(String type) {
        return switch (type) {
            case ReflectionItem.TYPE_USER_CORRECTION -> "用户明确纠正";
            case ReflectionItem.TYPE_TOOL_FAILURE -> "工具失败记录";
            case ReflectionItem.TYPE_DECISION -> "方案被确认或否决";
            default -> "AI 回答被指出不准确";
        };
    }

    private static String bounded(String value) {
        if (value == null) return "";
        String normalized = value.replace('\n', ' ').trim();
        return normalized.length() <= MAX_ITEM_CHARS
                ? normalized : normalized.substring(0, MAX_ITEM_CHARS) + "…";
    }

    private static String normalize(String value) {
        return value == null ? "" : value.replaceAll("\\s+", " ").trim();
    }
}
