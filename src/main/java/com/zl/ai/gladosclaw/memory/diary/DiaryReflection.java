package com.zl.ai.gladosclaw.memory.diary;

import lombok.Getter;
import lombok.Setter;

/**
 * 日记中的一条反思候选（需求 §11.3）。
 *
 * <p>反思与长期记忆候选分离：日记里的反思只是"待复核"的观察，只有用户确认或
 * 稳定重复证据才进入长期记忆晋升流程（需求 §5.4 / §13.3）。</p>
 */
@Getter
@Setter
public class DiaryReflection extends DiaryItem {

    /** 用户纠正 AI。 */
    public static final String TYPE_USER_CORRECTION = "user_correction";
    /** AI 回答错误或不准确。 */
    public static final String TYPE_AI_ERROR = "ai_error";
    /** 工具失败或重复失败。 */
    public static final String TYPE_TOOL_FAILURE = "tool_failure";
    /** 用户确认或否决的重要决定。 */
    public static final String TYPE_DECISION = "decision";

    /** 反思类型：见上面的 TYPE_* 常量。 */
    private String type = TYPE_AI_ERROR;

    /** 复核状态：pending / confirmed / ignored / promoted。 */
    private String status = "pending";

    /** 证据强度说明（例如"用户明确纠正"/"同一问题出现 2 次"）。 */
    private String evidenceLevel;

    public DiaryReflection() {
    }

    public DiaryReflection(String type, String content, String sourceSessionKey,
                           String sourceTitle, Integer sourceTurn, String evidenceLevel) {
        super(content, sourceSessionKey, sourceTitle, sourceTurn);
        this.type = type == null || type.isBlank() ? TYPE_AI_ERROR : type;
        this.evidenceLevel = evidenceLevel;
    }

    /** 是否为模型可识别的已知类型。 */
    public static boolean isKnownType(String type) {
        return TYPE_USER_CORRECTION.equals(type) || TYPE_AI_ERROR.equals(type)
                || TYPE_TOOL_FAILURE.equals(type) || TYPE_DECISION.equals(type);
    }
}
