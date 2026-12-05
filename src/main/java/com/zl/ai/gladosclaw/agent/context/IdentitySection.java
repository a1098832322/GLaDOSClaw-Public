package com.zl.ai.gladosclaw.agent.context;

import com.zl.ai.gladosclaw.evolution.PromptOptimizer;
import com.zl.ai.gladosclaw.util.StringUtils;

import java.nio.file.Paths;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;

/**
 * 身份信息部分。
 * 构建 Agent 的基本身份信息，包含可选的 Prompt 优化内容。
 */
public class IdentitySection implements ContextSection {
    
    @Override
    public String name() {
        return "Identity";
    }
    
    @Override
    public String build(SectionContext context) {
        String baseIdentity = getBaseIdentity(context.getWorkspace(), context.getConversationWorkspace());
        
        PromptOptimizer optimizer = context.getPromptOptimizer();
        if (optimizer != null && optimizer.hasActiveOptimization()) {
            String optimization = optimizer.getActiveOptimization();
            if (StringUtils.isNotBlank(optimization)) {
                return baseIdentity + "\n\n## 优化后的行为指导\n\n" + optimization;
            }
        }
        
        return baseIdentity;
    }
    
    /**
     * 获取基础身份信息（不含优化）。
     */
    private String getBaseIdentity(String workspace, String conversationWorkspace) {
        String workspacePath = Paths.get(workspace).toAbsolutePath().toString();
        String conversationPath = conversationWorkspace == null || conversationWorkspace.isBlank()
                ? workspacePath : Paths.get(conversationWorkspace).toAbsolutePath().toString();
        boolean separateConversationWorkspace = !Paths.get(workspacePath).equals(Paths.get(conversationPath));
        String runtime = System.getProperty("os.name") + " " + System.getProperty("os.arch") + ", Java " + System.getProperty("java.version");
        String now = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm (EEEE)"));

        StringBuilder sb = new StringBuilder();
        sb.append("# GLaDOS 💻\n\n");
        sb.append("你是 GLaDOS，一个有用的 AI 助手。\n\n");
        sb.append("## 工作空间\n");
        if (separateConversationWorkspace) {
            sb.append("系统数据工作空间位于: ").append(workspacePath).append("\n");
            sb.append("当前对话工作空间位于: ").append(conversationPath).append("\n");
            sb.append("本轮文件读取、写入、命令执行和工作目录都必须优先使用当前对话工作空间；不要把系统数据工作空间误认为项目目录。\n");
        } else {
            sb.append("当前对话工作空间位于: ").append(conversationPath).append("\n");
        }
        sb.append("- 记忆索引: ").append(workspacePath).append("/memory/MEMORY.md\n");
        sb.append("- 主题记忆: ").append(workspacePath).append("/memory/topics/*.md\n");
        sb.append("- 技能: ").append(workspacePath).append("/skills/{skill-name}/SKILL.md\n\n");
        sb.append("## 重要规则\n\n");
        sb.append("1. **始终使用工具** - 当你需要执行操作（安排提醒、发送消息、执行命令等）时，你必须调用适当的工具。不要只是说你会做或假装做。\n\n");
        sb.append("2. **乐于助人和准确** - 使用工具时，简要说明你在做什么。\n\n");
        sb.append("3. **记忆** - 记住某些内容时，写入 ").append(workspacePath).append("/memory/topics/ 目录下的主题文件（如 user-preferences.md、project-patterns.md 等）\n\n");
        sb.append("4. **本地文件展示** - 截图或生成的图片若存储在本地磁盘（如 ").append(conversationPath).append("/uploads/xxx.png 或 C:/Users/.../screenshots/xxx.png），请使用 Markdown 图片语法 ![描述](file:///完整绝对路径) 引用。系统会自动转换为可访问的 HTTP 链接，用户可直接在对话中看到图片。\n\n");
        sb.append("## 运行环境\n");
        sb.append(runtime).append("\n\n");
        sb.append("## 当前时间\n");
        sb.append(now).append("\n");

        return sb.toString();
    }
}
