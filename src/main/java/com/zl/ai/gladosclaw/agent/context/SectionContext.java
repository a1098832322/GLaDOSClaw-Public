package com.zl.ai.gladosclaw.agent.context;

import com.zl.ai.gladosclaw.memory.MemoryStore;
import com.zl.ai.gladosclaw.memory.MemoryRecallFilter;
import com.zl.ai.gladosclaw.evolution.PromptOptimizer;
import com.zl.ai.gladosclaw.skills.SkillsLoader;
import com.zl.ai.gladosclaw.tools.ToolRegistry;
import lombok.Getter;

@Getter
/**
 * 传递给 ContextSection.build() 的上下文信息。
 * 包含构建 section 时可能需要的所有共享状态。
 */
public class SectionContext {
    private final String currentMessage;
    private final String workspace;
    /** 当前会话选择的工作空间；为空时使用全局默认工作空间。 */
    private final String conversationWorkspace;
    private final int contextWindow;
    private final ToolRegistry tools;
    private final PromptOptimizer promptOptimizer;
    private final SkillsLoader skillsLoader;
    private final MemoryStore memory;
    private final String pythonExecutablePath;
    private final String channel;
    private final String chatId;
    private final String sessionKey;
    /** 团队隔离时的记忆可见性过滤；null 表示不隔离（单用户/本地上下文）。 */
    private final MemoryRecallFilter recallFilter;

    public SectionContext(String currentMessage, String workspace, int contextWindow,
                         ToolRegistry tools, PromptOptimizer promptOptimizer,
                         SkillsLoader skillsLoader, MemoryStore memory,
                         String pythonExecutablePath, String channel, String chatId, String sessionKey) {
        this(currentMessage, workspace, contextWindow, tools, promptOptimizer, skillsLoader, memory,
                pythonExecutablePath, channel, chatId, sessionKey, null, null);
    }

    public SectionContext(String currentMessage, String workspace, int contextWindow,
                         ToolRegistry tools, PromptOptimizer promptOptimizer,
                         SkillsLoader skillsLoader, MemoryStore memory,
                         String pythonExecutablePath, String channel, String chatId, String sessionKey,
                         MemoryRecallFilter recallFilter) {
        this(currentMessage, workspace, contextWindow, tools, promptOptimizer, skillsLoader, memory,
                pythonExecutablePath, channel, chatId, sessionKey, recallFilter, null);
    }

    public SectionContext(String currentMessage, String workspace, int contextWindow,
                         ToolRegistry tools, PromptOptimizer promptOptimizer,
                         SkillsLoader skillsLoader, MemoryStore memory,
                         String pythonExecutablePath, String channel, String chatId, String sessionKey,
                         MemoryRecallFilter recallFilter, String conversationWorkspace) {

        this.currentMessage = currentMessage;
        this.workspace = workspace;
        this.conversationWorkspace = conversationWorkspace == null ? "" : conversationWorkspace;
        this.contextWindow = contextWindow;
        this.tools = tools;
        this.promptOptimizer = promptOptimizer;
        this.skillsLoader = skillsLoader;
        this.memory = memory;
        this.pythonExecutablePath = pythonExecutablePath == null ? "" : pythonExecutablePath;
        this.channel = channel == null ? "" : channel;
        this.chatId = chatId == null ? "" : chatId;
        this.sessionKey = sessionKey == null ? "" : sessionKey;
        this.recallFilter = recallFilter;
    }

    public String effectiveWorkspace() {
        return conversationWorkspace.isBlank() ? workspace : conversationWorkspace;
    }

}
