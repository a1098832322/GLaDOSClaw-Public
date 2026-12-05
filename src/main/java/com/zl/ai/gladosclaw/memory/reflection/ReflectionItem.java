package com.zl.ai.gladosclaw.memory.reflection;

import lombok.Getter;
import lombok.Setter;

import java.time.Instant;

/**
 * 反思候选（需求 §11.3）。
 *
 * <p>反思与长期记忆候选<b>分离存储</b>：反思只是"待复核的观察"，只有用户确认后才进入
 * 长期记忆晋升流程（§16 阶段四）。它记录的是"发生了什么问题"，不是"应该记住什么"。</p>
 */
@Getter
@Setter
public class ReflectionItem {

    /** 用户明确纠正 AI。 */
    public static final String TYPE_USER_CORRECTION = "user_correction";
    /** AI 回答不准确或不符合要求。 */
    public static final String TYPE_AI_ERROR = "ai_error";
    /** 工具失败或重复失败。 */
    public static final String TYPE_TOOL_FAILURE = "tool_failure";
    /** 方案被用户确认或否决。 */
    public static final String TYPE_DECISION = "decision";

    /** 待复核。 */
    public static final String STATUS_PENDING = "pending";
    /** 用户已确认并沉淀为长期记忆。 */
    public static final String STATUS_CONFIRMED = "confirmed";
    /** 用户已忽略。 */
    public static final String STATUS_IGNORED = "ignored";

    private String id;
    private String type = TYPE_AI_ERROR;
    private String content;
    private String sourceSessionKey;
    private String sourceTitle;
    private Integer sourceTurn;
    private String status = STATUS_PENDING;
    private String evidenceLevel;
    private Instant createdAt = Instant.now();
    /** 用户确认后沉淀出的记忆条目 id；未确认时为空。 */
    private String promotedEntryId;
    /** 提取时使用的梦境配置版本（需求 §16 阶段六）。 */
    private String configVersion = "";

    public ReflectionItem() {
    }

    public ReflectionItem(String id, String type, String content, String sourceSessionKey,
                          String sourceTitle, Integer sourceTurn, String evidenceLevel) {
        this.id = id;
        this.type = type;
        this.content = content;
        this.sourceSessionKey = sourceSessionKey;
        this.sourceTitle = sourceTitle;
        this.sourceTurn = sourceTurn;
        this.evidenceLevel = evidenceLevel;
    }

    public static boolean isKnownType(String type) {
        return TYPE_USER_CORRECTION.equals(type) || TYPE_AI_ERROR.equals(type)
                || TYPE_TOOL_FAILURE.equals(type) || TYPE_DECISION.equals(type);
    }

    /** 去重键：类型 + 归一化正文。同一问题重复出现时不重复入库。 */
    public String dedupeKey() {
        String normalized = content == null ? "" : content.replaceAll("\\s+", " ").trim();
        return (type == null ? "" : type) + "\u001f" + normalized;
    }
}
