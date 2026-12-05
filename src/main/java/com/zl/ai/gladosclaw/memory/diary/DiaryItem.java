package com.zl.ai.gladosclaw.memory.diary;

import lombok.Getter;
import lombok.Setter;

/**
 * 日记中的一条可追溯条目（需求 §5.5）。
 *
 * <p>来源字段允许为空：来源会话可能已被删除或超出当前可见范围。此时页面必须显示
 * "来源会话不可用"，不得伪造链接（需求 §5.5）。</p>
 */
@Getter
@Setter
public class DiaryItem {

    /** 条目正文（已脱敏）。 */
    private String content;

    /** 来源会话键；不可用时为空。 */
    private String sourceSessionKey;

    /** 来源会话标题快照，仅用于展示。 */
    private String sourceTitle;

    /** 来源轮次（1 起算，用户消息计数）；未知时为 null。 */
    private Integer sourceTurn;

    public DiaryItem() {
    }

    public DiaryItem(String content, String sourceSessionKey, String sourceTitle, Integer sourceTurn) {
        this.content = content;
        this.sourceSessionKey = sourceSessionKey;
        this.sourceTitle = sourceTitle;
        this.sourceTurn = sourceTurn;
    }

    /** 是否仍能定位到来源会话。 */
    public boolean hasSource() {
        return sourceSessionKey != null && !sourceSessionKey.isBlank();
    }
}
