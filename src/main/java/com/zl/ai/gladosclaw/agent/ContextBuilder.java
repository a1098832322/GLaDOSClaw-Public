package com.zl.ai.gladosclaw.agent;

import com.zl.ai.gladosclaw.agent.context.*;
import com.zl.ai.gladosclaw.evolution.PromptOptimizer;
import com.zl.ai.gladosclaw.knowledge.KnowledgeBaseService;
import com.zl.ai.gladosclaw.logger.GladosClawLogger;
import com.zl.ai.gladosclaw.memory.MemoryStore;
import com.zl.ai.gladosclaw.providers.Message;
import com.zl.ai.gladosclaw.skills.SkillInfo;
import com.zl.ai.gladosclaw.skills.SkillsLoader;
import com.zl.ai.gladosclaw.tools.ToolRegistry;
import com.zl.ai.gladosclaw.util.StringUtils;
import lombok.Getter;
import lombok.Setter;

import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Supplier;

/**
 * 上下文构建器，用于构建 Agent 运行所需的完整上下文。
 * 
 * 这是 Agent 系统的核心组件之一，负责组装发送给 LLM 的系统提示词和消息上下文。
 * 
 * 核心职责：
 * - 构建系统提示词：包含身份信息、工具说明、技能摘要、记忆上下文
 * - 加载引导文件：从工作空间加载 AGENTS.md、SOUL.md 等自定义配置
 * - 集成技能系统：将已安装技能的摘要添加到系统提示词中
 * - 管理记忆上下文：加载和整合长期记忆内容
 * 
 * 上下文层次结构：
 * 1. 身份信息：Agent 名称、当前时间、运行环境、工作空间路径
 * 2. 引导文件：用户自定义的行为指导和身份定义
 * 3. 工具说明：已注册工具的功能描述和使用方法
 * 4. 技能摘要：已安装技能的简要说明和位置信息
 * 5. 记忆上下文：长期记忆和近期对话摘要
 * 
 * 设计原则：
 * - 渐进式披露：提供摘要而非完整内容，减少 token 消耗
 * - 模块化组装：各部分独立构建，便于扩展和维护
 * - 优先级覆盖：workspace > global > builtin 的技能加载顺序
 */
public class ContextBuilder {

    private static final GladosClawLogger logger = GladosClawLogger.getLogger("context");

    private static final String SECTION_SEPARATOR = "\n\n---\n\n";
    private static final int MAX_HISTORY_MESSAGE_CHARS = 32000;
    private static final int MAX_HISTORY_CHARS_MIN = 100000;
    private static final int MAX_HISTORY_CHARS_MAX = 400000;

    /**
     * 一次上下文构建的产物：消息列表 + 该请求的分段构成估算。
     *
     * <p>构成必须和消息一起交出去：分段边界只有本类知道，而实际 promptTokens 要等
     * Provider 返回才有，归一化只能在执行器里做。</p>
     */
    public record BuiltContext(List<Message> messages, ContextComposition composition) {}

    /** 系统提示词拼接结果：文本 + 各段原始估算（system/tools/mcp/skills）。 */
    private record SystemPromptBuild(String text, ContextComposition composition) {}

    private final String workspace;
    @Setter
    private ToolRegistry tools;
    private final MemoryStore memory;
    @Getter
    private final SkillsLoader skillsLoader;

    @Getter
    @Setter
    private volatile PromptOptimizer promptOptimizer;

    /**
     * 知识库服务延迟供应器：ContextBuilder/AgentRuntime 构造期服务尚未创建（要等
     * registerTool 捕获 KnowledgeBaseSearchTool 实例），因此每次构建提示词时再取值。
     */
    private volatile Supplier<KnowledgeBaseService> knowledgeBaseSupplier;

    private volatile int contextWindow = AgentConstants.DEFAULT_CONTEXT_WINDOW;
    private volatile int maxOutputTokens = AgentConstants.DEFAULT_MAX_TOKENS;
    private volatile String pythonExecutablePath = "";
    /** vision 上下文保留的最近生成图张数（D9/IGF-06）；0 = 剥掉全部历史图。 */
    private volatile int visionRetentionCount = 3;

    private final List<ContextSection> sections = new CopyOnWriteArrayList<>();

    /**
     * 创建上下文构建器。
     * 
     * 初始化时会自动创建 MemoryStore 和 SkillsLoader 实例。
     * SkillsLoader 会尝试从多个位置加载技能：
     * - workspace/skills：项目级技能（最高优先级）
     * - 全局技能目录
     * - 内置技能目录
     * 
     * @param workspace 工作空间路径
     */
    public ContextBuilder(String workspace) {
        this(workspace, SkillsLoader.defaultOpenClawGlobalSkillsDir(), null);
    }

    /**
     * 创建带完整配置的上下文构建器。
     * 
     * 允许指定全局和内置技能目录，用于高级配置场景。
     * 
     * @param workspace 工作空间路径
     * @param globalSkills 全局技能目录路径
     * @param builtinSkills 内置技能目录路径
     */
    public ContextBuilder(String workspace, String globalSkills, String builtinSkills) {
        this.workspace = workspace;
        this.memory = new MemoryStore(workspace);
        this.skillsLoader = new SkillsLoader(workspace, globalSkills, builtinSkills);
        initializeSections();
    }

    /**
     * 初始化内置的 section 列表。
     */
    private void initializeSections() {
        // 静态 section 放在前面，最大化 API 前缀缓存命中
        sections.add(new IdentitySection());       // 身份（时间戳已移到末尾）
        sections.add(new BootstrapSection());      // 引导文件
        sections.add(new ExpertIdentitySection()); // 当前专家身份（主对话绑定专家时注入，§10.2）
        sections.add(new com.zl.ai.gladosclaw.capability.CapabilityPackSection()); // 本轮能力包快照
        sections.add(new ToolsSection());          // 工具列表
        sections.add(new ExecutionEnvironmentSection());
        sections.add(new SkillsSection());         // 技能列表
        sections.add(new KnowledgeBaseSection(() -> { // 本地知识库目录（半静态）
            Supplier<KnowledgeBaseService> supplier = this.knowledgeBaseSupplier;
            return supplier == null ? null : supplier.get();
        }));
        sections.add(new SelfImprovingSection());  // 进化记忆（偶尔变化）
        // 动态 section 放在末尾，不破坏前缀缓存
        sections.add(new MemorySection());         // 语义检索结果（每次不同）
    }

    /**
     * 添加自定义 section。
     * 
     * @param section 要添加的 section
     */
    public void addSection(ContextSection section) {
        sections.add(section);
    }

    /** 注入知识库服务供应器；允许为 {@code null}（此时目录段安全返回空字符串）。 */
    public void setKnowledgeBaseSupplier(Supplier<KnowledgeBaseService> supplier) {
        this.knowledgeBaseSupplier = supplier;
    }

    /**
     * 构建系统提示词（无当前消息上下文版本）。
     * 
     * 使用默认记忆预算，不做相关性过滤。适用于不需要消息感知的场景。
     * 
     * @return 完整的系统提示词字符串
     */
    public String buildSystemPrompt() {
        return buildSystemPrompt(null);
    }

    /**
     * 构建系统提示词，支持基于当前消息的记忆相关性检索。
     * 
     * 这是上下文构建的核心方法，按照特定顺序组装各个部分：
     * 1. 身份信息：Agent 的基本身份和当前环境信息
     * 2. 引导文件：用户自定义的行为配置
     * 3. 工具部分：可用工具的简要说明
     * 4. 技能摘要：已安装技能的概述
     * 5. 记忆上下文：根据当前消息和 token 预算智能选取
     * 
     * @param currentMessage 当前用户消息，用于记忆相关性匹配（可为 null）
     * @return 完整的系统提示词字符串
     */
    public String buildSystemPrompt(String currentMessage) {
        SectionContext ctx = new SectionContext(
            currentMessage, workspace, contextWindow,
            tools, promptOptimizer, skillsLoader, memory, pythonExecutablePath, "", "", ""
        );

        List<String> parts = new ArrayList<>();
        for (ContextSection section : sections) {
            String content = section.build(ctx);
            if (StringUtils.isNotBlank(content)) {
                parts.add(content);
            }
        }

        return String.join(SECTION_SEPARATOR, parts);
    }

    /**
     * 设置上下文窗口大小，用于动态计算记忆 token 预算。
     *
     * @param contextWindow 上下文窗口 token 数
     */
    public void setContextWindow(int contextWindow) {
        this.contextWindow = contextWindow > 0 ? contextWindow : AgentConstants.DEFAULT_CONTEXT_WINDOW;
    }

    /** Sets the output reservation used by the request-time context budget planner. */
    public void setMaxOutputTokens(int maxOutputTokens) {
        this.maxOutputTokens = Math.max(1, maxOutputTokens);
    }

    /** Sets the interpreter shown in skill execution guidance. */
    public void setPythonExecutablePath(String pythonExecutablePath) {
        this.pythonExecutablePath = pythonExecutablePath == null ? "" : pythonExecutablePath.trim();
    }

    /** vision 上下文保留的最近生成图张数（D9/IGF-06）；有界到 [0,20]。 */
    public void setVisionRetentionCount(int visionRetentionCount) {
        this.visionRetentionCount = Math.max(0, Math.min(20, visionRetentionCount));
    }

    /**
     * 为 LLM 构建消息列表。
     * 
     * 组装完整的消息上下文，包括系统提示词、历史消息和当前用户消息。
     * 
     * @param history 历史消息列表
     * @param summary 之前对话的摘要
     * @param currentMessage 当前用户消息
     * @param channel 当前通道名称
     * @param chatId 当前聊天 ID
     * @return 完整的消息列表
     */
    public List<Message> buildMessages(List<Message> history, String summary, String currentMessage, 
                                        String channel, String chatId) {
        return buildMessages(history, summary, currentMessage, null, channel, chatId, null);
    }

    /**
     * 为 LLM 构建消息列表，支持多模态内容（文本+图片）。
     * 
     * 组装完整的消息上下文，包括系统提示词、历史消息和当前用户消息。
     * 当包含图片时，使用多模态消息格式。
     * 
     * @param history 历史消息列表
     * @param summary 之前对话的摘要
     * @param currentMessage 当前用户消息
     * @param images 图片路径列表（可为 null，可以是相对路径或完整路径）
     * @param channel 当前通道名称
     * @param chatId 当前聊天 ID
     * @return 完整的消息列表
     */
    public List<Message> buildMessages(List<Message> history, String summary, String currentMessage, 
                                        List<String> images, String channel, String chatId) {
        return buildMessages(history, summary, currentMessage, images, channel, chatId, null);
    }

    /** Builds a request context with the exact session key used for memory isolation. */
    public List<Message> buildMessages(List<Message> history, String summary, String currentMessage,
                                        List<String> images, String channel, String chatId,
                                        String sessionKey) {
        return buildMessages(history, summary, currentMessage, images, channel, chatId, sessionKey, false);
    }

    /**
     * Builds a request context; {@code aliasSessionIdentifiers} 启用时（FR-CH-R02
     * contextVisibility=minimal），系统提示词中的会话标识替换为不可逆别名。
     */
    public List<Message> buildMessages(List<Message> history, String summary, String currentMessage,
                                        List<String> images, String channel, String chatId,
                                        String sessionKey, boolean aliasSessionIdentifiers) {
        return buildMessages(history, summary, currentMessage, images, channel, chatId, sessionKey,
                aliasSessionIdentifiers, null);
    }

    /**
     * Builds a request context; {@code recallFilter} 非 null 时记忆召回按 actor 可见性过滤
     * （验收报告 §4.1 P0）。
     */
    public List<Message> buildMessages(List<Message> history, String summary, String currentMessage,
                                         List<String> images, String channel, String chatId,
                                         String sessionKey, boolean aliasSessionIdentifiers,
                                         com.zl.ai.gladosclaw.memory.MemoryRecallFilter recallFilter) {
        return buildMessages(history, summary, currentMessage, images, channel, chatId, sessionKey,
                aliasSessionIdentifiers, recallFilter, null);
    }

    /** Builds a request context with the workspace selected by the conversation. */
    public List<Message> buildMessages(List<Message> history, String summary, String currentMessage,
                                         List<String> images, String channel, String chatId,
                                         String sessionKey, boolean aliasSessionIdentifiers,
                                         com.zl.ai.gladosclaw.memory.MemoryRecallFilter recallFilter,
                                         String conversationWorkspace) {
        return buildMessages(history, summary, currentMessage, images, channel, chatId, sessionKey,
                aliasSessionIdentifiers, recallFilter, conversationWorkspace, null, null);
    }

    /** Builds a request context with route-local budgeting without mutating shared state. */
    public List<Message> buildMessages(List<Message> history, String summary, String currentMessage,
                                         List<String> images, String channel, String chatId,
                                         String sessionKey, boolean aliasSessionIdentifiers,
                                         com.zl.ai.gladosclaw.memory.MemoryRecallFilter recallFilter,
                                         String conversationWorkspace,
                                         Integer contextWindowOverride,
                                         Integer maxOutputTokensOverride) {
        return buildMessagesWithComposition(history, summary, currentMessage, images, channel, chatId,
                sessionKey, aliasSessionIdentifiers, recallFilter, conversationWorkspace,
                contextWindowOverride, maxOutputTokensOverride).messages();
    }

    /**
     * 与 {@link #buildMessages} 同参，但额外返回本次请求的分段构成估算。
     *
     * <p>分段只在本类可知：section 边界、历史裁剪、预算丢弃、图片数量都在这里发生。
     * 调用方拿到 {@link BuiltContext} 后应把 composition 交给本轮执行器，由执行器在
     * 拿到 Provider 实测总量后补上工具 schema 并归一化。</p>
     */
    public BuiltContext buildMessagesWithComposition(List<Message> history, String summary, String currentMessage,
                                         List<String> images, String channel, String chatId,
                                         String sessionKey, boolean aliasSessionIdentifiers,
                                         com.zl.ai.gladosclaw.memory.MemoryRecallFilter recallFilter,
                                         String conversationWorkspace) {
        return buildMessagesWithComposition(history, summary, currentMessage, images, channel, chatId,
                sessionKey, aliasSessionIdentifiers, recallFilter, conversationWorkspace, null, null);
    }

    public BuiltContext buildMessagesWithComposition(List<Message> history, String summary, String currentMessage,
                                         List<String> images, String channel, String chatId,
                                         String sessionKey, boolean aliasSessionIdentifiers,
                                         com.zl.ai.gladosclaw.memory.MemoryRecallFilter recallFilter,
                                         String conversationWorkspace,
                                         Integer contextWindowOverride,
                                         Integer maxOutputTokensOverride) {
        int effectiveContextWindow = contextWindowOverride != null && contextWindowOverride > 0
                ? contextWindowOverride : contextWindow;
        int effectiveMaxOutputTokens = maxOutputTokensOverride != null && maxOutputTokensOverride > 0
                ? maxOutputTokensOverride : maxOutputTokens;
        List<Message> messages = new ArrayList<>();
        String effectiveWorkspace = conversationWorkspace == null || conversationWorkspace.isBlank()
                ? workspace : conversationWorkspace;

        // 构建系统提示词（传入当前消息用于记忆相关性检索）
        SystemPromptBuild prompt = buildSystemPromptWithSession(currentMessage, channel, chatId, sessionKey, summary,
                aliasSessionIdentifiers, recallFilter, effectiveWorkspace, effectiveContextWindow);
        String systemPrompt = prompt.text();

        logger.debug("System prompt built", Map.of(
                "total_chars", systemPrompt.length(),
                "total_lines", systemPrompt.split("\n").length
        ));

        // 添加系统消息
        messages.add(Message.system(systemPrompt));

        // 添加历史记录（仅清理开头孤立的 tool 消息）
        // 上下文压缩统一由 SessionSummarizer 负责（异步、LLM 摘要、保留数可配置），
        // 请求层不再做第二次前缀压缩，避免两套阈值不一致且硬编码不可控。
        if (history != null && !history.isEmpty()) {
            List<Message> working = limitHistoryForPrompt(history, effectiveContextWindow);
            List<Message> processedHistory = processHistoryImages(working);
            messages.addAll(processedHistory);
        }

        // 添加当前用户消息（支持多模态）
        if (images != null && !images.isEmpty()) {
            // 将相对路径转换为完整路径
            List<String> fullPaths = resolveImagePaths(images, effectiveWorkspace);
            messages.add(Message.user(currentMessage, fullPaths));
        } else {
            messages.add(Message.user(currentMessage));
        }

        ContextBudgetPlanner.Plan plan = ContextBudgetPlanner.plan(
                messages, effectiveContextWindow, effectiveMaxOutputTokens);
        if (plan.droppedMessages() > 0) {
            logger.info("Context budget applied before provider request", Map.of(
                    "contextWindow", plan.contextWindow(),
                    "inputBudget", plan.inputBudget(),
                    "reservedOutput", plan.reservedOutput(),
                    "droppedMessages", plan.droppedMessages()));
        }
        // 预算裁剪按新到旧贪心保留，不认 tool_calls/tool 结果的分组：可能只留下发起方
        // （网关报 "No tool output found for function call ..."）或只留下结果。
        // 交付执行器前统一修复配对，避免整段会话从此每轮都被网关拒绝。
        List<Message> paired = ToolCallPairing.repair(plan.messages());
        // ReAct appends the assistant response and tool results during a single run.
        // The planner's snapshot is immutable, so hand execution its own mutable copy.
        return new BuiltContext(new ArrayList<>(paired), compositionFor(prompt, paired, summary));
    }

    /**
     * 用"最终真正发出去的消息"计算构成：预算裁剪丢掉的历史、图片、摘要都要按实际情况计入，
     * 否则面板会把已丢弃的内容也算成占用。
     */
    private ContextComposition compositionFor(SystemPromptBuild prompt, List<Message> messages, String summary) {
        ContextComposition composition = prompt.composition();
        String finalSystem = null;
        for (Message message : messages) {
            if ("system".equals(message.getRole())) {
                finalSystem = message.getContent();
                break;
            }
        }
        // 系统提示词理论上不会被裁剪（planner 视其为 mandatory），一旦被截断就按字符比例缩放，
        // 避免把没发出去的内容算进系统段。
        if (finalSystem != null && !prompt.text().isEmpty()
                && finalSystem.length() < prompt.text().length()) {
            composition = composition.scaled(finalSystem.length() / (double) prompt.text().length());
        }
        int messageTokens = ContextComposition.estimateMessages(messages, summary);
        // 摘要物理上在 system 消息里，语义属于对话；分到 system 会让"对话消息"长期偏低。
        return composition.add(ContextComposition.MESSAGES, messageTokens);
    }

    /**
     * 将相对图片路径转换为完整路径。
     * 如果路径已经是完整路径或 data URI，则不做转换。
     * 
     * 注意：此方法会检查路径是否已经是绝对路径，避免重复转换。
     * 因为在 AgentRuntime.processDirectStream 中已经调用过一次 resolveImagePaths，
     * 如果这里再次转换会导致路径错误（如：workspace + absolute_path）。
     */
    private List<String> resolveImagePaths(List<String> images, String workspace) {
        List<String> resolved = new ArrayList<>();
        for (String imagePath : images) {
            if (imagePath.startsWith("data:")) {
                // data URI，保持不变
                resolved.add(imagePath);
                logger.info("图片路径保持不变（data URI）", Map.of("path", imagePath.length() > 50 ? imagePath.substring(0, 50) + "..." : imagePath));
            } else if (isAbsolutePath(imagePath)) {
                // 已经是绝对路径，不再转换（避免重复转换导致路径错误）
                resolved.add(imagePath);
                logger.info("图片路径保持不变（已是绝对路径）", Map.of("path", imagePath.length() > 50 ? imagePath.substring(0, 50) + "..." : imagePath));
            } else {
                // 相对路径，转换为完整路径
                String fullPath = Paths.get(workspace, imagePath).toAbsolutePath().toString();
                resolved.add(fullPath);
                logger.info("图片路径转换", Map.of(
                        "relative", imagePath,
                        "workspace", workspace,
                        "full_path", fullPath));
            }
        }
        return resolved;
    }

    /**
     * 判断路径是否为绝对路径（支持 Windows 和 Unix）。
     */
    private boolean isAbsolutePath(String path) {
        if (path == null || path.isEmpty()) {
            return false;
        }
        // Unix 绝对路径以 / 开头
        if (path.startsWith("/")) {
            return true;
        }
        // Windows 绝对路径以盘符开头（如 C:\ 或 C:/）
        if (path.length() >= 3 && Character.isLetter(path.charAt(0)) 
                && path.charAt(1) == ':' 
                && (path.charAt(2) == '\\' || path.charAt(2) == '/')) {
            return true;
        }
        return false;
    }

    /**
     * 处理历史消息中的图片：去除图片数据，只保留文字内容。
     *
     * 图片 Base64 数据体积巨大（1MB 原图 ≈ 35K tokens），若将历史消息中的图片
     * 随每轮对话重复发送，会导致上下文窗口迅速膨胀。
     * 因此历史消息中的图片一律丢弃——模型在当轮已经看过图片，后续轮次无需重复传入。
     */
    private List<Message> limitHistoryForPrompt(List<Message> history) {
        return limitHistoryForPrompt(history, contextWindow);
    }

    private List<Message> limitHistoryForPrompt(List<Message> history, int effectiveContextWindow) {
        int budget = Math.min(MAX_HISTORY_CHARS_MAX,
                Math.max(MAX_HISTORY_CHARS_MIN, effectiveContextWindow * 2));
        List<Message> selected = new ArrayList<>();
        int used = 0;

        for (int i = history.size() - 1; i >= 0; i--) {
            Message original = history.get(i);
            String content = compactHistoryContent(original.getContent(), MAX_HISTORY_MESSAGE_CHARS);
            int chars = content == null ? 0 : content.length();
            if (!selected.isEmpty() && used + chars > budget) {
                break;
            }
            selected.add(copyMessageForPrompt(original, content));
            used += chars;
        }

        java.util.Collections.reverse(selected);
        List<Message> sanitized = sanitizeHistory(selected);
        if (selected.size() < history.size()) {
            logger.debug("Prompt history capped to protect active context", Map.of(
                    "original_messages", history.size(),
                    "selected_messages", sanitized.size(),
                    "char_budget", budget));
        }
        return sanitized;
    }

    private String compactHistoryContent(String content, int maxChars) {
        if (content == null || content.length() <= maxChars) return content;
        int head = maxChars * 2 / 3;
        int tail = maxChars - head;
        return content.substring(0, head)
                + "\n...[history content truncated; original length: " + content.length() + "]...\n"
                + content.substring(content.length() - tail);
    }

    private Message copyMessageForPrompt(Message original, String content) {
        Message copy = new Message(original.getRole(), content);
        copy.setToolCalls(original.getToolCalls());
        copy.setToolCallId(original.getToolCallId());
        copy.setImages(original.getImages());
        copy.setThinkingContent(original.getThinkingContent());
        copy.setTokenUsage(original.getTokenUsage());
        copy.setCreatedAt(original.getCreatedAt());
        return copy;
    }

    private List<Message> processHistoryImages(List<Message> history) {
        int keep = visionRetentionCount;
        if (keep <= 0) {
            // 未启用 vision 上下文保留：剥掉全部历史图（既有行为）。
            return stripAllImages(history);
        }
        // IGF-06：选择性放开——只保留最近 N 张「生成图」进入多模态上下文（供下一轮看图改图），
        // 更早的生成图与所有非生成图（用户上传、view_image 附件）仍剥掉，控制 token/成本。
        java.util.Set<Integer> keepIndexes = new java.util.HashSet<>();
        int kept = 0;
        for (int i = history.size() - 1; i >= 0 && kept < keep; i--) {
            Message msg = history.get(i);
            if ("user".equals(msg.getRole()) && hasGeneratedImage(msg)) {
                keepIndexes.add(i);
                kept++;
            }
        }

        List<Message> processed = new ArrayList<>(history.size());
        for (int i = 0; i < history.size(); i++) {
            Message msg = history.get(i);
            if (keepIndexes.contains(i)) {
                // 保留生成图：路径可能为工作空间相对引用，统一转成绝对路径交给 LLM 请求层读取
                Message keptMsg = new Message(msg.getRole(), msg.getContent());
                keptMsg.setToolCalls(msg.getToolCalls());
                keptMsg.setToolCallId(msg.getToolCallId());
                keptMsg.setImages(resolveHistoryImagePaths(msg.getImages()));
                processed.add(keptMsg);
                logger.debug("Retained generated images in history for vision context", Map.of(
                        "role", msg.getRole(),
                        "image_count", msg.getImages().size()));
            } else if (msg.hasImages()) {
                // 创建不含图片的副本，保留文字内容和工具调用信息
                Message textOnlyMsg = new Message(msg.getRole(), msg.getContent());
                textOnlyMsg.setToolCalls(msg.getToolCalls());
                textOnlyMsg.setToolCallId(msg.getToolCallId());
                processed.add(textOnlyMsg);
            } else {
                processed.add(msg);
            }
        }
        return processed;
    }

    private static List<Message> stripAllImages(List<Message> history) {
        List<Message> processed = new ArrayList<>();
        for (Message msg : history) {
            if (msg.hasImages()) {
                Message textOnlyMsg = new Message(msg.getRole(), msg.getContent());
                textOnlyMsg.setToolCalls(msg.getToolCalls());
                textOnlyMsg.setToolCallId(msg.getToolCallId());
                processed.add(textOnlyMsg);
            } else {
                processed.add(msg);
            }
        }
        return processed;
    }

    /** 历史消息中的图片是否属于生成图（路径落在 generated-images 受管目录下）。 */
    private static boolean hasGeneratedImage(Message msg) {
        if (msg.getImages() == null) return false;
        for (String image : msg.getImages()) {
            if (image != null && image.replace('\\', '/').contains("/generated-images/")) {
                return true;
            }
        }
        return false;
    }

    /** 把生成图相对引用（uploads/generated-images/...）转成绝对路径；绝对/data 路径原样保留。 */
    private List<String> resolveHistoryImagePaths(List<String> images) {
        if (images == null || images.isEmpty()) return images;
        List<String> resolved = new ArrayList<>(images.size());
        for (String image : images) {
            if (image == null || image.isBlank()) continue;
            if (image.startsWith("data:") || isAbsolutePath(image)) {
                resolved.add(image);
            } else {
                resolved.add(Paths.get(workspace, image).toAbsolutePath().normalize().toString());
            }
        }
        return resolved;
    }

    /**
     * 构建包含会话信息的系统提示词。
     * 
     * @param currentMessage 当前用户消息（用于记忆相关性检索）
     * @param channel 通道名称
     * @param chatId 聊天 ID
     * @param summary 对话摘要
     * @return 完整的系统提示词
     */
    private SystemPromptBuild buildSystemPromptWithSession(String currentMessage, String channel, String chatId,
                                                String sessionKey, String summary,
                                                boolean aliasSessionIdentifiers,
                                                com.zl.ai.gladosclaw.memory.MemoryRecallFilter recallFilter) {
        return buildSystemPromptWithSession(currentMessage, channel, chatId, sessionKey, summary,
                aliasSessionIdentifiers, recallFilter, null);
    }

    private SystemPromptBuild buildSystemPromptWithSession(String currentMessage, String channel, String chatId,
                                                String sessionKey, String summary,
                                                boolean aliasSessionIdentifiers,
                                                com.zl.ai.gladosclaw.memory.MemoryRecallFilter recallFilter,
                                                String conversationWorkspace) {

        return buildSystemPromptWithSession(currentMessage, channel, chatId, sessionKey, summary,
                aliasSessionIdentifiers, recallFilter, conversationWorkspace, contextWindow);
    }

    private SystemPromptBuild buildSystemPromptWithSession(String currentMessage, String channel, String chatId,
                                                String sessionKey, String summary,
                                                boolean aliasSessionIdentifiers,
                                                com.zl.ai.gladosclaw.memory.MemoryRecallFilter recallFilter,
                                                String conversationWorkspace,
                                                int effectiveContextWindow) {

        SectionContext ctx = new SectionContext(
                currentMessage, workspace, effectiveContextWindow,
                tools, promptOptimizer, skillsLoader, memory, pythonExecutablePath, channel, chatId, sessionKey,
                recallFilter, conversationWorkspace);
        List<String> parts = new ArrayList<>();
        ContextComposition composition = new ContextComposition();
        for (ContextSection section : sections) {
            String content = section.build(ctx);
            if (StringUtils.isNotBlank(content)) {
                parts.add(content);
                addSectionTokens(composition, section.name(), content);
            }
        }
        StringBuilder systemPrompt = new StringBuilder(String.join(SECTION_SEPARATOR, parts));

        // 添加当前会话信息。minimal 可见性下（FR-CH-R02）会话标识用不可逆别名，
        // 防止渠道内部 ID / 群号进入 prompt、记忆与日志。
        if (StringUtils.isNotBlank(channel) && StringUtils.isNotBlank(chatId)) {
            String promptChatId = aliasSessionIdentifiers
                    ? com.zl.ai.gladosclaw.channels.ChannelContextRedactor.alias(channel, chatId)
                    : chatId;
            String header = "\n\n## 当前会话\n通道: " + channel + "\n聊天 ID: " + promptChatId;
            systemPrompt.append(header);
            composition.add(ContextComposition.SYSTEM, StringUtils.estimateTokens(header));
        }

        // 添加对话摘要
        if (StringUtils.isNotBlank(summary)) {
            systemPrompt.append("\n\n## 之前对话的摘要\n\n").append(summary);
        }

        return new SystemPromptBuild(systemPrompt.toString(), composition);
    }

    /**
     * 把单个 section 的估算量归入对应分类。
     *
     * <p>工具段按行拆成「内置工具」与「MCP/插件」：摘要行格式固定为
     * {@code - `name` - description}，用工具名即可判断归属（mcp_ 前缀或非 core owner）。</p>
     */
    private void addSectionTokens(ContextComposition composition, String sectionName, String content) {
        if ("Tools".equals(sectionName)) {
            for (String line : content.split("\n")) {
                if (line.isBlank()) continue;
                int tokens = StringUtils.estimateTokens(line);
                composition.add(isMcpToolLine(line) ? ContextComposition.MCP : ContextComposition.TOOLS, tokens);
            }
            return;
        }
        if ("Skills".equals(sectionName)) {
            composition.add(ContextComposition.SKILLS, StringUtils.estimateTokens(content));
            return;
        }
        composition.add(ContextComposition.SYSTEM, StringUtils.estimateTokens(content));
    }

    private boolean isMcpToolLine(String line) {
        String name = toolNameOfSummaryLine(line);
        if (name == null) return false;
        if (name.startsWith("mcp_")) return true;
        ToolRegistry registry = this.tools;
        String owner = registry == null ? null : registry.ownerOf(name);
        return owner != null && !ToolRegistry.CORE_OWNER.equals(owner);
    }

    /** 从工具摘要行（{@code - `name` - desc}）或 few-shot 标题（{@code #### `name` 示范}）取工具名。 */
    private static String toolNameOfSummaryLine(String line) {
        String trimmed = line.trim();
        int first = trimmed.indexOf('`');
        if (first < 0) return null;
        int second = trimmed.indexOf('`', first + 1);
        if (second <= first + 1) return null;
        return trimmed.substring(first + 1, second);
    }

    /**
     * 清理历史消息，确保 tool 消息前面有对应的 assistant(tool_calls) 消息。
     * 
     * LLM API 要求每条 role="tool" 的消息前面必须紧跟一条包含 tool_calls 的
     * role="assistant" 消息。此方法会跳过历史开头处缺少配对 assistant 消息的
     * 孤立 tool 消息，防止发送给 LLM 时报 400 错误。
     * 
     * @param history 原始历史消息列表
     * @return 清理后的历史消息列表
     */
    private List<Message> sanitizeHistory(List<Message> history) {
        if (history.isEmpty()) {
            return history;
        }

        // 找到第一条非孤立 tool 消息的位置
        int startIndex = 0;
        while (startIndex < history.size() && "tool".equals(history.get(startIndex).getRole())) {
            startIndex++;
        }

        if (startIndex == 0) {
            return history;
        }

        if (startIndex > 0) {
            logger.warn("Skipped orphaned tool messages at history start", Map.of(
                    "skipped_count", startIndex));
        }

        return new ArrayList<>(history.subList(startIndex, history.size()));
    }

    /**
     * 获取记忆存储实例，供外部组件（如 SessionSummarizer、工具层）访问记忆读写能力。
     *
     * @return 记忆存储实例
     */
    public MemoryStore getMemoryStore() {
        return memory;
    }

    /**
     * 获取已加载技能的信息。
     * 
     * 返回当前已安装技能的统计信息，包括：
     * - total: 技能总数
     * - available: 可用技能数（与 total 相同）
     * - names: 所有技能名称列表
     * 
     * 这些信息用于状态报告和监控目的。
     * 
     * @return 包含技能信息的映射
     */
    public Map<String, Object> getSkillsInfo() {
        List<SkillInfo> allSkills = skillsLoader.listSkills();
        List<String> skillNames = allSkills.stream()
                .map(SkillInfo::getName)
                .toList();

        Map<String, Object> info = new HashMap<>();
        info.put("total", allSkills.size());
        info.put("available", allSkills.size());
        info.put("names", skillNames);
        return info;
    }
}
