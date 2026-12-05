package com.zl.ai.gladosclaw.memory.diary;

import lombok.Getter;
import lombok.Setter;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

/**
 * 某一天的结构化对话日记（需求 §11.1）。
 *
 * <p>正文同时写入 {@code DREAMS.md} 的日记标记区，本对象是可供页面与来源追溯使用的
 * 结构化索引。日记内容只是"AI 生成的对话总结"，永远不是长期记忆的可信来源
 * （需求 §13.3）。</p>
 */
@Getter
@Setter
public class DailyDiary {

    /** 自然日（工作空间时区），格式 yyyy-MM-dd。 */
    private String date;

    /** 生成时使用的工作空间时区标识；未配置时为空字符串。 */
    private String timezone = "";

    /** 同一天每次更新递增的版本号，从 1 开始。 */
    private int version;

    /** 状态（需求 §5.8）。 */
    private String status = DiaryStatus.NOT_GENERATED.name();

    /** 最近一次生成时间。 */
    private Instant generatedAt;

    /** 来源范围，服务端固定为 WEB_MAIN_CHAT_ONLY。 */
    private String sourceScope = WebMainChatScope.SCOPE_WEB_MAIN_CHAT_ONLY;

    /** 本次覆盖的会话集合摘要。 */
    private List<DiarySourceSession> sources = new ArrayList<>();

    /** 今天聊了什么。 */
    private List<DiaryItem> topics = new ArrayList<>();

    /** 重要决定。 */
    private List<DiaryItem> decisions = new ArrayList<>();

    /** 用户偏好与长期线索（尚未自动晋升的内容）。 */
    private List<DiaryItem> preferences = new ArrayList<>();

    /** 纠错与反思。 */
    private List<DiaryReflection> reflections = new ArrayList<>();

    /** 后续事项。 */
    private List<DiaryItem> followUps = new ArrayList<>();

    /** 正文内容哈希，用于判断"内容未变化"从而避免重复追加。 */
    private String contentHash = "";

    /** 失败或部分完成时的原因说明。 */
    private String message = "";

    /** 是否为手动触发（"整理今天"）生成的版本。 */
    private boolean manual;

    /** 生成时使用的梦境配置版本（需求 §16 阶段六）。 */
    private String configVersion = "";

    /**
     * DREAMS.md 日记分区的写入结果（需求 §5.7）。
     *
     * <p>结构化日记与文件区段是两次写入：文件被占用或权限不足时结构化索引仍然可用，
     * 但用户在 DREAMS.md 里看不到本次更新。该字段让 API 与页面能显示"部分完成"，
     * 而不是把一次只写成功一半的整理报成完全成功。</p>
     */
    private String dreamSectionStatus = "NOT_ATTEMPTED";

    /** DREAMS.md 写入失败的原因（脱敏后的可读文案）；成功时为空。 */
    private String dreamSectionError = "";

    /** 已覆盖的会话数（排除被排除的会话）。 */
    public int coveredSessionCount() {
        return (int) sources.stream().filter(source -> !source.isExcluded()).count();
    }

    /** 被排除的会话数。 */
    public int excludedSessionCount() {
        return (int) sources.stream().filter(DiarySourceSession::isExcluded).count();
    }

    /** 参与生成的会话键集合。 */
    public List<String> sourceSessionIds() {
        return sources.stream().filter(source -> !source.isExcluded())
                .map(DiarySourceSession::getSessionKey).toList();
    }

    /** 日记是否有任何可展示内容。 */
    public boolean hasContent() {
        return !topics.isEmpty() || !decisions.isEmpty() || !preferences.isEmpty()
                || !reflections.isEmpty() || !followUps.isEmpty();
    }
}
