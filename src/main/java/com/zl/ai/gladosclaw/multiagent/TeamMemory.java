package com.zl.ai.gladosclaw.multiagent;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.zl.ai.gladosclaw.util.AtomicJsonStore;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 团队共享记忆
 * <p>
 * 持久化存储团队的约定、教训和成员画像，使团队随协作增多越来越有默契。
 * JSON 文件存储在 {@code <teamsDir>/<teamId>-memory.json}。
 */
public class TeamMemory {

    private static final ObjectMapper MAPPER = new ObjectMapper()
            .enable(SerializationFeature.INDENT_OUTPUT)
            .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES);

    /** 团队约定（行为规范、命名规则等） */
    public List<String> conventions = new ArrayList<>();

    /** 过往教训 */
    public List<Lesson> lessons = new ArrayList<>();

    /** 成员画像：agentId -> 标签/描述 */
    public Map<String, MemberProfile> memberProfiles = new LinkedHashMap<>();

    public static class Lesson {
        public String date;
        public String context;
        public String issue;
        public String lesson;

        public Lesson() {}
        public Lesson(String date, String context, String issue, String lesson) {
            this.date = date;
            this.context = context;
            this.issue = issue;
            this.lesson = lesson;
        }
    }

    public static class MemberProfile {
        public String strengths;
        public String prefers;
        public Performance performance = new Performance();

        public MemberProfile() {}
        public MemberProfile(String strengths, String prefers) {
            this.strengths = strengths;
            this.prefers = prefers;
        }
    }

    /** 绩效记录：追踪 agent 表现，驱动奖惩机制 */
    public static class Performance {
        public int tasksCompleted;
        public int tasksCancelled;
        public int totalSkips;
        public int totalIterExhausted;
        public int consecutiveIssues;

        public void recordSkip() { totalSkips++; consecutiveIssues++; }
        public void recordIterExhausted() { totalIterExhausted++; consecutiveIssues++; }
        public void recordTaskDone() { tasksCompleted++; consecutiveIssues = 0; }
        public void recordTaskCancelled() {
            tasksCancelled++;
            if (consecutiveIssues < 3) consecutiveIssues++;
        }
        public boolean needsToolRestriction() { return consecutiveIssues >= 3; }
        public boolean needsIterReduction() { return consecutiveIssues >= 2; }
    }

    // -------------------------------------------------------------------------
    // 静态工厂方法
    // -------------------------------------------------------------------------

    /** 从磁盘加载，不存在则返回空实例 */
    static TeamMemory load(File file) {
        if (!file.exists()) return new TeamMemory();
        TeamMemory memory = AtomicJsonStore.readJsonOrNull(file.toPath(), MAPPER, TeamMemory.class);
        return memory != null ? memory : new TeamMemory();
    }

    /** 保存到磁盘 */
    void save(File file) throws IOException {
        AtomicJsonStore.write(file.toPath(), MAPPER.writeValueAsString(this));
    }

    // -------------------------------------------------------------------------
    // 便捷方法
    // -------------------------------------------------------------------------

    /** 添加一条教训 */
    public void addLesson(String context, String issue, String lesson) {
        lessons.add(new Lesson(
                java.time.LocalDate.now().toString(), context, issue, lesson));
        // 限制数量
        while (lessons.size() > 50) { lessons.remove(0); }
    }

    /** 添加或更新成员画像 */
    public void updateMemberProfile(String agentId, String strengths, String prefers) {
        memberProfiles.put(agentId, new MemberProfile(strengths, prefers));
    }

    /** 构建要注入到 prompt 中的记忆文本 */
    public String buildPromptSection(int maxLessons) {
        if (conventions.isEmpty() && lessons.isEmpty() && memberProfiles.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        sb.append("## 团队共享记忆\n\n");

        if (!conventions.isEmpty()) {
            sb.append("### 团队约定\n");
            for (String c : conventions) {
                sb.append("- ").append(c).append("\n");
            }
            sb.append("\n");
        }

        if (!lessons.isEmpty()) {
            sb.append("### 过往教训\n");
            int from = Math.max(0, lessons.size() - maxLessons);
            for (int i = from; i < lessons.size(); i++) {
                Lesson l = lessons.get(i);
                sb.append("- ⚠️ [").append(l.date).append("] ").append(l.context)
                  .append("：").append(l.issue).append("\n");
                sb.append("  → **教训**：").append(l.lesson).append("\n");
            }
            sb.append("\n");
        }

        if (!memberProfiles.isEmpty()) {
            sb.append("### 成员画像\n");
            for (var entry : memberProfiles.entrySet()) {
                var p = entry.getValue();
                sb.append("- **").append(entry.getKey()).append("**");
                if (p.strengths != null && !p.strengths.isBlank()) {
                    sb.append("：擅长").append(p.strengths);
                }
                if (p.prefers != null && !p.prefers.isBlank()) {
                    sb.append("，偏好").append(p.prefers);
                }
                // 附上绩效概要
                if (p.performance != null) {
                    if (p.performance.tasksCompleted > 0) {
                        sb.append("（已完成 ").append(p.performance.tasksCompleted).append(" 个任务");
                        if (p.performance.totalSkips > 0 || p.performance.totalIterExhausted > 0) {
                            sb.append("，跳过 ").append(p.performance.totalSkips)
                              .append(" 次，迭代耗尽 ").append(p.performance.totalIterExhausted).append(" 次");
                        }
                        sb.append("）");
                    }
                }
                sb.append("\n");
            }
            sb.append("\n");
        }

        return sb.toString();
    }
}
