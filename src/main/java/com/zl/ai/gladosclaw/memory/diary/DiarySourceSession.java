package com.zl.ai.gladosclaw.memory.diary;

import lombok.Getter;
import lombok.Setter;

/**
 * 参与（或被排除出）某天对话日记的来源会话（需求 §11.2）。
 *
 * <p>{@code sourceType} 只允许 {@link WebMainChatScope#SOURCE_TYPE_WEB_MAIN_CHAT}：
 * BOT / 团队 / Agent 私聊 / 定时任务 / AI 主动检查 / 子代理 / 系统测试不得写入该字段
 * （需求 §11.2 / §13.1）。</p>
 */
@Getter
@Setter
public class DiarySourceSession {

    private String sessionKey;
    private String titleSnapshot;
    private String date;
    private boolean excluded;
    private String exclusionReason;
    private String sourceType = WebMainChatScope.SOURCE_TYPE_WEB_MAIN_CHAT;

    /** 该会话当天的消息条数（用于页面显示"已覆盖 N 个会话"的可信度提示）。 */
    private int messageCount;

    /** 该会话当天的轮次（用户消息计数）。 */
    private int turnCount;

    public DiarySourceSession() {
    }

    public DiarySourceSession(String sessionKey, String titleSnapshot, String date) {
        this.sessionKey = sessionKey;
        this.titleSnapshot = titleSnapshot;
        this.date = date;
    }
}
