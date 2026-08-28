package com.zl.ai.gladosclaw.agent.context;

import com.zl.ai.gladosclaw.memory.MemoryStore;
import com.zl.ai.gladosclaw.evolution.PromptOptimizer;
import com.zl.ai.gladosclaw.skills.SkillsLoader;
import com.zl.ai.gladosclaw.tools.ToolRegistry;

/**
 * 传递给 ContextSection.build() 的上下文信息。
 * 包含构建 section 时可能需要的所有共享状态。
 */
public class SectionContext {
    private final String currentMessage;
    private final String workspace;
    private final int contextWindow;
    private final ToolRegistry tools;
    private final PromptOptimizer promptOptimizer;
    private final SkillsLoader skillsLoader;
    private final MemoryStore memory;
    private final String pythonExecutablePath;
    private final String channel;
    private final String chatId;
    private final String sessionKey;
    
    public SectionContext(String currentMessage, String workspace, int contextWindow,
                         ToolRegistry tools, PromptOptimizer promptOptimizer,
                         SkillsLoader skillsLoader, MemoryStore memory,
                         String pythonExecutablePath, String channel, String chatId, String sessionKey) {

        this.currentMessage = currentMessage;
        this.workspace = workspace;
        this.contextWindow = contextWindow;
        this.tools = tools;
        this.promptOptimizer = promptOptimizer;
        this.skillsLoader = skillsLoader;
        this.memory = memory;
        this.pythonExecutablePath = pythonExecutablePath == null ? "" : pythonExecutablePath;
        this.channel = channel == null ? "" : channel;
        this.chatId = chatId == null ? "" : chatId;
        this.sessionKey = sessionKey == null ? "" : sessionKey;
    }
    
    public String getCurrentMessage() {
        return currentMessage;
    }
    
    public String getWorkspace() {
        return workspace;
    }
    
    public int getContextWindow() {
        return contextWindow;
    }
    
    public ToolRegistry getTools() {
        return tools;
    }
    
    public PromptOptimizer getPromptOptimizer() {
        return promptOptimizer;
    }
    
    public SkillsLoader getSkillsLoader() {
        return skillsLoader;
    }
    
    public MemoryStore getMemory() {
        return memory;
    }

    public String getPythonExecutablePath() {
        return pythonExecutablePath;
    }

    public String getChannel() { return channel; }

    public String getChatId() { return chatId; }

    public String getSessionKey() { return sessionKey; }
}
