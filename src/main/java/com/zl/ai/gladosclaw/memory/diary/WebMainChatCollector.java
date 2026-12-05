package com.zl.ai.gladosclaw.memory.diary;

import com.zl.ai.gladosclaw.memory.MemoryStore;
import com.zl.ai.gladosclaw.providers.Message;
import com.zl.ai.gladosclaw.session.SessionManager;

import java.time.Instant;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Web 主对话的按日收集器（需求 §5.1 / §5.2）。
 *
 * <p>对话日记、浅睡短期候选与快速眼动期反思都建立在同一份"当天主对话"之上。
 * 把范围判定、日期分组、排除优先级与提示词渲染收敛到一处，避免三处各写一遍
 * 而出现"日记排除了某个会话、候选却把它读进来"这类不一致。</p>
 */
public final class WebMainChatCollector {

    /** 一条可送模型的会话记录。 */
    public record ChatSession(String sessionKey, String title, List<Message> messages) {
        public int turnCount() {
            int turns = 0;
            for (Message message : messages) {
                if ("user".equals(message.getRole())) turns++;
            }
            return Math.max(1, turns);
        }
    }

    /** 渲染结果：提示词正文、是否被上限截断、每个会话的最大轮次。 */
    public record Digest(String text, boolean truncated, Map<String, Integer> turnNumbers) {}

    private final SessionManager sessionManager;
    private final MemoryStore memoryStore;
    private final DiaryExclusionStore exclusionStore;
    private final DiaryAccessPolicy accessPolicy;
    private final ZoneId zone;

    public WebMainChatCollector(SessionManager sessionManager, MemoryStore memoryStore,
                                DiaryExclusionStore exclusionStore, ZoneId zone) {
        this(sessionManager, memoryStore, exclusionStore, zone, DiaryAccessPolicy.ALLOW_ALL);
    }

    public WebMainChatCollector(SessionManager sessionManager, MemoryStore memoryStore,
                                DiaryExclusionStore exclusionStore, ZoneId zone,
                                DiaryAccessPolicy accessPolicy) {
        this.sessionManager = sessionManager;
        this.memoryStore = memoryStore;
        this.exclusionStore = exclusionStore;
        this.accessPolicy = accessPolicy == null ? DiaryAccessPolicy.ALLOW_ALL : accessPolicy;
        this.zone = zone == null ? ZoneId.systemDefault() : zone;
    }

    public ZoneId zone() {
        return zone;
    }

    /** 工作空间时区下的自然日。 */
    public String dateOf(Instant instant) {
        return ZonedDateTime.ofInstant(instant, zone).toLocalDate()
                .format(DateTimeFormatter.ISO_LOCAL_DATE);
    }

    /**
     * 某天的候选来源会话（含被排除的，标记 excluded 供页面恢复）。
     *
     * <p>排除优先级高于自动整理：被日记排除或记忆摄入排除的会话仍然列出，
     * 但不参与生成。</p>
     *
     * <p>可见性（需求 §13.6）：会话必须先通过 {@link DiaryAccessPolicy#canView}。
     * 无权查看的会话整条不出现——连"该会话被排除"这件事都不应泄露给他人。</p>
     */
    public List<DiarySourceSession> describe(String date, String actor) {
        if (sessionManager == null) return List.of();
        List<DiarySourceSession> result = new ArrayList<>();
        for (String key : sessionManager.getSessionKeys()) {
            if (!accessPolicy.canView(key, actor)) continue;
            SessionManager.SessionSummary summary = sessionManager.summarize(key);
            if (summary == null) continue;
            if (!WebMainChatScope.isWebMainChat(key, summary.metadata())) continue;
            Instant updated = summary.updated();
            if (updated == null || !dateOf(updated).equals(date)) continue;

            List<Message> messages = messagesOn(key, date);
            DiarySourceSession source = new DiarySourceSession(key, titleOf(summary), date);
            source.setMessageCount(messages.size());
            source.setTurnCount(countUserTurns(messages));
            String reason = exclusionReason(key);
            if (reason != null) {
                source.setExcluded(true);
                source.setExclusionReason(reason);
            }
            result.add(source);
        }
        return result;
    }

    /** 不带用户上下文的范围收集（单用户部署与后台整理链路）。 */
    public List<DiarySourceSession> describe(String date) {
        return describe(date, null);
    }

    /** 某天可参与生成的主对话（已排除的不在其中，且只保留有正文的会话）。 */
    public List<ChatSession> eligible(String date, String actor) {
        List<ChatSession> result = new ArrayList<>();
        for (DiarySourceSession source : describe(date, actor)) {
            if (source.isExcluded()) continue;
            List<Message> messages = messagesOn(source.getSessionKey(), date);
            if (messages.isEmpty()) continue;
            result.add(new ChatSession(source.getSessionKey(), source.getTitleSnapshot(), messages));
        }
        return result;
    }

    /** 不带用户上下文的可生成会话（单用户部署与后台整理链路）。 */
    public List<ChatSession> eligible(String date) {
        return eligible(date, null);
    }

    /**
     * 渲染提示词正文。
     *
     * <p>输入在送入模型之前先做敏感信息脱敏（需求 §13.2）：凭据不能因为"要总结"
     * 而离开进程。</p>
     */
    public Digest buildDigest(List<ChatSession> sessions, int maxSessions, int maxChars) {
        StringBuilder builder = new StringBuilder();
        Map<String, Integer> turnNumbers = new LinkedHashMap<>();
        boolean truncated = false;
        int included = 0;
        for (ChatSession session : sessions) {
            if (included >= Math.max(1, maxSessions)) {
                truncated = true;
                break;
            }
            included++;
            StringBuilder body = new StringBuilder();
            int turn = 0;
            for (Message message : session.messages()) {
                if ("user".equals(message.getRole())) turn++;
                body.append("- ").append("user".equals(message.getRole()) ? "用户" : "助手")
                        .append("（第").append(Math.max(1, turn)).append("轮）：")
                        .append(DiaryRedactor.redact(oneLine(message.getContent())))
                        .append('\n');
            }
            String text = body.toString();
            int bound = Math.max(500, maxChars);
            if (text.length() > bound) {
                text = text.substring(0, bound) + "\n…（本会话内容过长，已截断）\n";
                truncated = true;
            }
            turnNumbers.put(session.sessionKey(), session.turnCount());
            builder.append("### 会话 ").append(session.sessionKey())
                    .append("（").append(session.title()).append("）\n")
                    .append(text).append('\n');
        }
        return new Digest(builder.toString(), truncated, turnNumbers);
    }

    /** 某会话在某天的消息（用户/助手文本，忽略工具消息与空内容）。 */
    public List<Message> messagesOn(String sessionKey, String date) {
        List<Message> result = new ArrayList<>();
        if (sessionManager == null) return result;
        for (Message message : sessionManager.getHistory(sessionKey)) {
            if (message == null || message.getContent() == null
                    || message.getContent().isBlank()) {
                continue;
            }
            String role = message.getRole() == null ? "" : message.getRole();
            if (!"user".equals(role) && !"assistant".equals(role)) continue;
            if (!dateOf(Instant.ofEpochMilli(message.getCreatedAt())).equals(date)) continue;
            result.add(message);
        }
        return result;
    }

    /** 排除原因：日记专用排除优先，其次沿用记忆摄入排除。 */
    public String exclusionReason(String sessionKey) {
        if (exclusionStore != null && exclusionStore.isExcluded(sessionKey)) {
            return exclusionStore.excludedReasons().getOrDefault(sessionKey, "user_excluded");
        }
        if (memoryStore != null && memoryStore.getAdmissionPolicy() != null
                && memoryStore.getAdmissionPolicy().isExcluded(sessionKey)) {
            return "memory_admission:" + memoryStore.getAdmissionPolicy()
                    .excludedReasons().getOrDefault(sessionKey, "forgotten");
        }
        return null;
    }

    /** 会话标题：优先用户可见标题，其次专家名快照，最后退回会话键。 */
    public static String titleOf(SessionManager.SessionSummary summary) {
        var metadata = summary.metadata();
        if (metadata != null && metadata.getTitle() != null && !metadata.getTitle().isBlank()) {
            return metadata.getTitle().trim();
        }
        if (metadata != null && metadata.getExpertNameSnapshot() != null
                && !metadata.getExpertNameSnapshot().isBlank()) {
            return metadata.getExpertNameSnapshot().trim();
        }
        return summary.key();
    }

    public static int countUserTurns(List<Message> messages) {
        int turns = 0;
        for (Message message : messages) {
            if ("user".equals(message.getRole())) turns++;
        }
        return turns;
    }

    private static String oneLine(String value) {
        return value == null ? "" : value.replace('\n', ' ').replace('\r', ' ').trim();
    }
}
