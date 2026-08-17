package com.zl.ai.gladosclaw.agent.context;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;

/**
 * Self-Improving 记忆模块（HOT 层 context section）。
 * <p>
 * 加载 {@code ~/self-improving/memory.md} 到 AI 上下文中，
 * 使 AI 在每次对话中自动参考已学习的经验教训。
 * <p>
 * 如果目录或文件不存在，自动创建初始结构（从技能模板复制）。
 */
public class SelfImprovingSection implements ContextSection {

    private static final String DIR_PATH = System.getProperty("user.home") + "/self-improving";
    private static final String MEMORY_FILE = "memory.md";
    private static final String CORRECTIONS_FILE = "corrections.md";

    @Override
    public String name() {
        return "SelfImproving";
    }

    @Override
    public String build(SectionContext ctx) {
        Path dir = Paths.get(DIR_PATH);
        Path memoryFile = dir.resolve(MEMORY_FILE);
        Path correctionsFile = dir.resolve(CORRECTIONS_FILE);

        // 确保目录和初始文件存在
        ensureInitialized(dir, memoryFile);

        StringBuilder sb = new StringBuilder();
        sb.append("\n## Self-Improving Memory（学习记忆）\n\n");

        // HOT 记忆（总是加载）
        if (Files.exists(memoryFile)) {
            try {
                String content = Files.readString(memoryFile).trim();
                if (!content.isEmpty()) {
                    sb.append("### 已确认的规则和偏好（HOT）\n\n");
                    sb.append(content).append("\n");
                }
            } catch (Exception ignored) {}
        }

        // 最近纠错
        if (Files.exists(correctionsFile)) {
            try {
                String corrections = Files.readString(correctionsFile).trim();
                if (!corrections.isEmpty()) {
                    // 只取最近 10 条
                    String[] lines = corrections.split("\n");
                    int show = Math.min(lines.length, 10);
                    sb.append("### 最近纠错\n\n");
                    for (int i = lines.length - show; i < lines.length; i++) {
                        sb.append(lines[i]).append("\n");
                    }
                    sb.append("\n");
                }
            } catch (Exception ignored) {}
        }

        sb.append("> 当用户纠正你或你发现错误时，请追加记录到 ").append(DIR_PATH).append("/corrections.md\n");
        return sb.toString();
    }

    private void ensureInitialized(Path dir, Path memoryFile) {
        try {
            if (!Files.exists(dir)) {
                Files.createDirectories(dir);
                // 写初始 memory.md
                if (!Files.exists(memoryFile)) {
                    Files.writeString(memoryFile,
                        "# Self-Improving HOT Memory\n\n"
                        + "> 每次被用户纠正或发现自身错误时，在此记录教训。\n"
                        + "> 下次对话自动加载，形成持久学习。\n\n");
                }
            }
        } catch (Exception ignored) {}
    }
}
