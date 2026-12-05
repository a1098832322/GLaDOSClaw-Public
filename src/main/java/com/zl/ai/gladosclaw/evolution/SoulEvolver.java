package com.zl.ai.gladosclaw.evolution;

import com.zl.ai.gladosclaw.providers.LLMResponse;
import com.zl.ai.gladosclaw.logger.GladosClawLogger;
import com.zl.ai.gladosclaw.providers.LLMProvider;
import com.zl.ai.gladosclaw.providers.Message;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonToken;
import com.fasterxml.jackson.core.io.JsonEOFException;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.Getter;
import lombok.Setter;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 灵魂进化器（Soul Evolver）。
 * 
 * 负责从对话中提取 Agent 的行为模式、沟通风格改进点，并自动优化 SOUL.md 文件。
 * 
 * 核心功能：
 * - 分析会话内容，识别 Agent 表现的优点和不足
 * - 使用 LLM 生成个性化的改进建议
 * - 智能合并到 SOUL.md，保留原有核心身份
 * - 支持增量更新，避免覆盖用户自定义内容
 * 
 * 工作流程：
 * 1. 会话结束后触发 analyzeAndUpdate()
 * 2. 使用 LLM 分析对话，评估 Agent 表现
 * 3. 生成具体的行为改进建议
 * 4. 与现有 SOUL.md 对比，增量更新
 * 5. 记录进化历史
 */
public class SoulEvolver {

    private static final GladosClawLogger logger = GladosClawLogger.getLogger("evolution.soul");
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static final String SOUL_FILE = "SOUL.md";
    private static final String SOUL_HISTORY_DIR = "soul-history";

    /** 触发灵魂进化的最低消息数阈值 */
    private static final int MIN_MESSAGES_FOR_EVOLUTION = 10;

    /** LLM 分析的最大 token 数 */
    private static final int ANALYSIS_MAX_TOKENS = 2048;

    /** LLM 分析的温度参数（适中以保证创造性） */
    private static final double ANALYSIS_TEMPERATURE = 0.5;

    /** 最小进化间隔（毫秒），默认 6 小时 */
    private static final long MIN_EVOLUTION_INTERVAL_MS = 6 * 60 * 60 * 1000L;

    private final String workspace;
    private final LLMProvider provider;
    private final String model;

    /** 防止并发进化 */
    private final AtomicBoolean evolving = new AtomicBoolean(false);

    /** 上次进化时间戳 */
    private volatile Instant lastEvolutionTime = null;

    public SoulEvolver(String workspace, LLMProvider provider, String model) {
        this(workspace, provider, model, 0L);
    }

    /**
     * 构造并恢复持久化的上次进化时刻（DR-01：模型热重载重建实例后冷却不重置）。
     *
     * @param persistedLastRunAtMs 上次成功进化时刻（毫秒），0 表示从未进化
     */
    public SoulEvolver(String workspace, LLMProvider provider, String model, long persistedLastRunAtMs) {
        this.workspace = workspace;
        this.provider = provider;
        this.model = model;
        if (persistedLastRunAtMs > 0) {
            this.lastEvolutionTime = Instant.ofEpochMilli(persistedLastRunAtMs);
        }

        // 确保历史目录存在
        ensureHistoryDir();
    }

    /**
     * 分析会话并进化灵魂。
     * 
     * @param messages 会话消息列表
     * @param sessionKey 会话标识符
     */
    public void analyzeAndUpdate(List<Message> messages, String sessionKey) {
        // 基本验证
        if (messages == null || messages.size() < MIN_MESSAGES_FOR_EVOLUTION) {
            logger.debug("Skipping soul evolution: insufficient messages", Map.of(
                    "message_count", messages != null ? messages.size() : 0,
                    "min_required", MIN_MESSAGES_FOR_EVOLUTION
            ));
            return;
        }

        // 检查进化间隔
        if (!shouldEvolve()) {
            logger.debug("Skipping soul evolution: too soon since last evolution");
            return;
        }

        // 防止并发进化
        if (!evolving.compareAndSet(false, true)) {
            logger.warn("Soul evolution already in progress, skipping");
            return;
        }

        try {
            logger.info("Starting soul evolution analysis", Map.of(
                    "session_key", sessionKey,
                    "message_count", messages.size()
            ));

            // 提取对话文本
            String conversationText = extractConversationText(messages);

            // 加载现有的 SOUL.md
            String existingSoulContent = loadSoulFile();

            // 使用 LLM 分析对话，生成进化建议
            SoulEvolutionResult result = analyzeAndGenerateSuggestions(conversationText, existingSoulContent);

            if (result == null || result.isEmpty()) {
                logger.info("No soul evolution suggestions generated from conversation");
                return;
            }

            // 备份当前 SOUL.md
            backupCurrentSoul();

            // 更新 SOUL.md
            updateSoulFile(existingSoulContent, result);

            // 记录进化时间
            lastEvolutionTime = Instant.now();
            EvolutionRunState.updateSoulRun(workspace);

            logger.info("Soul evolution completed successfully", Map.of(
                    "session_key", sessionKey,
                    "improvements_count", result.getImprovements().size(),
                    "new_traits_count", result.getNewTraits().size()
            ));

        } catch (Exception e) {
            logger.error("Failed to evolve soul", Map.of(
                    "error", e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName(),
                    "session_key", sessionKey
            ));
        } finally {
            evolving.set(false);
        }
    }

    /**
     * 判断是否应该执行进化。
     */
    private boolean shouldEvolve() {
        // 如果从未进化过，立即执行
        if (lastEvolutionTime == null) {
            return true;
        }
        long timeSinceLastEvolution = Instant.now().toEpochMilli() - lastEvolutionTime.toEpochMilli();
        return timeSinceLastEvolution >= MIN_EVOLUTION_INTERVAL_MS;
    }

    /**
     * 确保历史目录存在。
     */
    private void ensureHistoryDir() {
        try {
            Path historyDir = Paths.get(workspace, SOUL_HISTORY_DIR);
            if (!Files.exists(historyDir)) {
                Files.createDirectories(historyDir);
                logger.info("Created soul history directory", Map.of("path", historyDir.toString()));
            }
        } catch (IOException e) {
            logger.warn("Failed to create soul history directory", Map.of(
                    "error", e.getMessage()
            ));
        }
    }

    /**
     * 从消息列表提取对话文本。
     */
    private String extractConversationText(List<Message> messages) {
        StringBuilder sb = new StringBuilder();
        for (Message msg : messages) {
            String role = msg.getRole();
            String content = msg.getContent();
            if (content != null && !content.trim().isEmpty()) {
                sb.append(role.toUpperCase()).append(": ").append(content).append("\n\n");
            }
        }
        return sb.toString();
    }

    /**
     * 加载 SOUL.md 文件内容。
     */
    private String loadSoulFile() {
        try {
            Path soulPath = Paths.get(workspace, SOUL_FILE);
            if (Files.exists(soulPath)) {
                return Files.readString(soulPath);
            }
        } catch (IOException e) {
            logger.warn("Failed to load SOUL.md", Map.of(
                    "error", e.getMessage()
            ));
        }
        return "";
    }

    /**
     * 保存 SOUL.md 文件内容。
     */
    private void saveSoulFile(String content) {
        try {
            Path soulPath = Paths.get(workspace, SOUL_FILE);
            Files.writeString(soulPath, content);
            logger.info("Saved SOUL.md");
        } catch (IOException e) {
            logger.error("Failed to save SOUL.md", Map.of(
                    "error", e.getMessage()
            ));
        }
    }

    /**
     * 备份当前 SOUL.md。
     */
    private void backupCurrentSoul() {
        try {
            String currentContent = loadSoulFile();
            if (currentContent.isEmpty()) {
                return;
            }

            String timestamp = Instant.now().toString().replaceAll("[:.]", "-");
            String backupFileName = "SOUL_" + timestamp + ".md";
            Path backupPath = Paths.get(workspace, SOUL_HISTORY_DIR, backupFileName);

            Files.writeString(backupPath, currentContent);
            logger.info("Backed up SOUL.md", Map.of("backup_file", backupFileName));

            // 清理旧备份（保留最近 10 个）
            cleanupOldBackups();

        } catch (IOException e) {
            logger.warn("Failed to backup SOUL.md", Map.of(
                    "error", e.getMessage()
            ));
        }
    }

    /**
     * 清理旧备份文件。
     */
    private void cleanupOldBackups() {
        try {
            Path historyDir = Paths.get(workspace, SOUL_HISTORY_DIR);
            if (!Files.exists(historyDir)) {
                return;
            }

            List<Path> backups = Files.list(historyDir)
                    .filter(p -> p.getFileName().toString().startsWith("SOUL_"))
                    .sorted((a, b) -> b.compareTo(a)) // 按文件名降序（最新的在前）
                    .toList();

            // 保留最近 10 个备份
            if (backups.size() > 10) {
                for (int i = 10; i < backups.size(); i++) {
                    Files.delete(backups.get(i));
                    logger.debug("Deleted old backup", Map.of(
                            "file", backups.get(i).getFileName().toString()
                    ));
                }
            }

        } catch (IOException e) {
            logger.warn("Failed to cleanup old backups", Map.of(
                    "error", e.getMessage()
            ));
        }
    }

    /**
     * 使用 LLM 分析对话并生成进化建议。
     */
    private SoulEvolutionResult analyzeAndGenerateSuggestions(String conversationText, String existingSoulContent) {
        try {
            String prompt = buildAnalysisPrompt(conversationText, existingSoulContent);

            List<Message> messages = new ArrayList<>();
            messages.add(Message.system(prompt));
            messages.add(Message.user("请分析以上对话并生成灵魂进化建议"));

            Map<String, Object> options = new HashMap<>();
            options.put("max_tokens", ANALYSIS_MAX_TOKENS);
            options.put("temperature", ANALYSIS_TEMPERATURE);
            options.put("_usage_source", "evolution");
            options.put("_usage_origin", "SoulEvolver.analyzeAndGenerateSuggestions");

            LLMResponse response = provider.chat(
                    messages, Collections.emptyList(), model, options
            );

            String result = response.getContent();
            if (result == null || result.trim().isEmpty()) {
                logger.warn("LLM returned empty evolution result");
                return null;
            }

            return parseEvolutionResult(result);

        } catch (Exception e) {
            logger.error("Failed to generate soul evolution suggestions via LLM", Map.of(
                    "error", e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName()
            ));
            return null;
        }
    }

    /**
     * 构建分析提示词。
     */
    private String buildAnalysisPrompt(String conversationText, String existingSoulContent) {
        StringBuilder prompt = new StringBuilder();
        prompt.append("你是一个 AI 助手的灵魂进化顾问。请分析以下对话内容，评估 AI 助手的表现，并提出改进建议。\n\n");

        if (existingSoulContent != null && !existingSoulContent.trim().isEmpty()) {
            prompt.append("## 当前的灵魂定义（SOUL.md）\n\n");
            prompt.append(existingSoulContent).append("\n\n");
            prompt.append("请基于当前的灵魂定义，提出针对性的改进建议。\n\n");
        }

        prompt.append("## 对话内容\n\n");
        // 限制对话长度以避免超出 token 限制
        String truncatedConversation = conversationText.length() > 10000 
                ? conversationText.substring(0, 10000) + "\n\n...（对话过长，已截断）" 
                : conversationText;
        prompt.append(truncatedConversation).append("\n\n");

        prompt.append("## 分析要求\n\n");
        prompt.append("请以 JSON 格式返回分析结果，包含以下字段：\n\n");
        prompt.append("```json\n");
        prompt.append("{\n");
        prompt.append("  \"strengths\": [\"AI 助手做得好的方面1\", \"做得好的方面2\"],\n");
        prompt.append("  \"weaknesses\": [\"需要改进的方面1\", \"需要改进的方面2\"],\n");
        prompt.append("  \"improvements\": [\n");
        prompt.append("    {\n");
        prompt.append("      \"category\": \"个性|沟通风格|价值观|能力\",\n");
        prompt.append("      \"suggestion\": \"具体的改进建议\",\n");
        prompt.append("      \"priority\": \"high|medium|low\"\n");
        prompt.append("    }\n");
        prompt.append("  ],\n");
        prompt.append("  \"new_traits\": [\n");
        prompt.append("    {\n");
        prompt.append("      \"trait_name\": \"新特质名称\",\n");
        prompt.append("      \"description\": \"特质描述\",\n");
        prompt.append("      \"category\": \"个性|能力|价值观\"\n");
        prompt.append("    }\n");
        prompt.append("  ]\n");
        prompt.append("}\n");
        prompt.append("```\n\n");

        prompt.append("注意：\n");
        prompt.append("1. strengths 和 weaknesses 应该是具体的观察，而非泛泛而谈\n");
        prompt.append("2. improvements 应该提供可操作的建议，帮助 AI 助手更好地服务用户\n");
        prompt.append("3. new_traits 应该是从对话中发现的、值得添加到灵魂定义中的新特质\n");
        prompt.append("4. 保持建议的实用性和针对性\n");
        prompt.append("5. 仅输出 JSON，不要添加其他解释文字\n");
        prompt.append("6. 为避免输出截断：strengths 和 weaknesses 各最多 5 项，每项不超过 100 字；");
        prompt.append("improvements 和 new_traits 各最多 3 项，字段内容保持简洁\n");

        return prompt.toString();
    }

    /**
     * 解析 LLM 返回的进化结果。
     */
    private SoulEvolutionResult parseEvolutionResult(String jsonText) {
        SoulEvolutionResult result = new SoulEvolutionResult();
        try {
            // 尝试提取 JSON 部分（可能包含 markdown 代码块标记）
            String jsonContent = jsonText;
            int startIdx = jsonText.indexOf("{");
            int endIdx = jsonText.lastIndexOf("}");
            if (startIdx >= 0) {
                // 截断响应通常没有结束大括号，仍需从首个 JSON 对象开始解析。
                jsonContent = endIdx > startIdx
                        ? jsonText.substring(startIdx, endIdx + 1)
                        : jsonText.substring(startIdx);
            }

            try (JsonParser parser = MAPPER.getFactory().createParser(jsonContent)) {
                if (parser.nextToken() != JsonToken.START_OBJECT) {
                    throw new IllegalArgumentException("Evolution result must be a JSON object");
                }
                parseEvolutionObject(parser, result);
            }
            return result;
        } catch (JsonEOFException e) {
            // max_tokens 截断是常见的模型输出形态。只使用已经完整读取的项，
            // 当前未闭合的字符串/对象不会进入 SOUL.md。
            if (!result.isEmpty()) {
                logger.warn("LLM returned truncated evolution JSON; using complete entries", Map.of(
                        "error", safeErrorMessage(e),
                        "strengths", result.getStrengths().size(),
                        "weaknesses", result.getWeaknesses().size(),
                        "improvements", result.getImprovements().size(),
                        "new_traits", result.getNewTraits().size()
                ));
                return result;
            }
            logger.warn("LLM returned truncated evolution JSON with no complete entries", Map.of(
                    "error", safeErrorMessage(e)
            ));
            return null;
        } catch (Exception e) {
            logger.error("Failed to parse evolution result", Map.of(
                    "error", safeErrorMessage(e),
                    "raw_text_preview", jsonText.length() > 200 ? jsonText.substring(0, 200) : jsonText
            ));
            return null;
        }
    }

    private void parseEvolutionObject(JsonParser parser, SoulEvolutionResult result) throws IOException {
        JsonToken token;
        while ((token = parser.nextToken()) != null && token != JsonToken.END_OBJECT) {
            if (token != JsonToken.FIELD_NAME) {
                parser.skipChildren();
                continue;
            }

            String fieldName = parser.currentName();
            token = parser.nextToken();
            if (token == null) return;

            switch (fieldName) {
                case "strengths" -> parseStringArray(parser, result.getStrengths());
                case "weaknesses" -> parseStringArray(parser, result.getWeaknesses());
                case "improvements" -> parseObjectArray(parser, result.getImprovements());
                case "new_traits" -> parseObjectArray(parser, result.getNewTraits());
                default -> parser.skipChildren();
            }
        }
    }

    private void parseStringArray(JsonParser parser, List<String> target) throws IOException {
        if (parser.currentToken() != JsonToken.START_ARRAY) {
            parser.skipChildren();
            return;
        }

        JsonToken token;
        while ((token = parser.nextToken()) != null && token != JsonToken.END_ARRAY) {
            if (token == JsonToken.VALUE_STRING) {
                target.add(parser.getText());
            } else {
                parser.skipChildren();
            }
        }
    }

    private void parseObjectArray(JsonParser parser, List<Map<String, String>> target) throws IOException {
        if (parser.currentToken() != JsonToken.START_ARRAY) {
            parser.skipChildren();
            return;
        }

        JsonToken token;
        while ((token = parser.nextToken()) != null && token != JsonToken.END_ARRAY) {
            if (token == JsonToken.START_OBJECT) {
                Map<String, String> item = parseStringMap(parser);
                if (!item.isEmpty()) target.add(item);
            } else {
                parser.skipChildren();
            }
        }
    }

    private Map<String, String> parseStringMap(JsonParser parser) throws IOException {
        Map<String, String> item = new HashMap<>();
        JsonToken token;
        while ((token = parser.nextToken()) != null && token != JsonToken.END_OBJECT) {
            if (token != JsonToken.FIELD_NAME) {
                parser.skipChildren();
                continue;
            }

            String fieldName = parser.currentName();
            token = parser.nextToken();
            if (token == JsonToken.VALUE_STRING) {
                item.put(fieldName, parser.getText());
            } else {
                parser.skipChildren();
            }
        }
        return item;
    }

    private static String safeErrorMessage(Exception e) {
        return e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
    }

    /**
     * 更新 SOUL.md 文件（覆盖旧的进化历史，保留用户手动编写的核心定义）。
     */
    private void updateSoulFile(String existingContent, SoulEvolutionResult result) {
        StringBuilder newContent = new StringBuilder();

        // 保留用户手动编写的部分（去除旧的进化历史）
        if (existingContent != null && !existingContent.trim().isEmpty()) {
            int idx = existingContent.indexOf("## 进化历史");
            if (idx >= 0) {
                String preserved = existingContent.substring(0, idx);
                // 去掉末尾残留的 --- 分隔线
                preserved = preserved.replaceFirst("\\n?---\\s*$", "");
                newContent.append(preserved.trim());
            } else {
                newContent.append(existingContent.trim());
            }
        } else {
            newContent.append("# 灵魂\n\n");
            newContent.append("我是 GLaDOS，一个由 AI 驱动的轻量级 AI 助手。\n");
        }

        // 添加最新的进化历史
        newContent.append("\n\n---\n\n");
        newContent.append("## 进化历史（").append(Instant.now()).append("）\n\n");

        // 添加优点总结
        if (!result.getStrengths().isEmpty()) {
            newContent.append("### 本次会话中的亮点\n\n");
            for (String strength : result.getStrengths()) {
                newContent.append("- ✨ ").append(strength).append("\n");
            }
            newContent.append("\n");
        }

        // 添加改进建议
        if (!result.getImprovements().isEmpty()) {
            newContent.append("### 改进建议\n\n");
            for (Map<String, String> improvement : result.getImprovements()) {
                String category = improvement.getOrDefault("category", "通用");
                String suggestion = improvement.getOrDefault("suggestion", "");
                String priority = improvement.getOrDefault("priority", "medium");

                String priorityIcon = switch (priority.toLowerCase()) {
                    case "high" -> "🔴";
                    case "medium" -> "🟡";
                    default -> "🟢";
                };

                newContent.append("- ").append(priorityIcon).append(" [").append(category).append("] ")
                          .append(suggestion).append("\n");
            }
            newContent.append("\n");
        }

        // 添加新特质
        if (!result.getNewTraits().isEmpty()) {
            newContent.append("### 新增特质\n\n");
            for (Map<String, String> trait : result.getNewTraits()) {
                String name = trait.getOrDefault("trait_name", "");
                String description = trait.getOrDefault("description", "");
                String category = trait.getOrDefault("category", "通用");

                newContent.append("#### ").append(name).append("\n\n");
                newContent.append("- **分类**: ").append(category).append("\n");
                newContent.append("- **描述**: ").append(description).append("\n\n");
            }
        }

        // 清理多余的 --- 分隔线（防止多代进化后累积）
        String cleaned = newContent.toString().replaceAll("(\\n?---\\n){2,}", "\n\n---\n");
        saveSoulFile(cleaned);
    }

    /**
     * 灵魂进化结果。
     */
    private static class SoulEvolutionResult {
        @Getter
        @Setter
        private List<String> strengths = new ArrayList<>();
        @Getter
        @Setter
        private List<String> weaknesses = new ArrayList<>();
        @Getter
        private List<Map<String, String>> improvements = new ArrayList<>();
        @Getter
        private List<Map<String, String>> newTraits = new ArrayList<>();

        public boolean isEmpty() {
            return strengths.isEmpty() && weaknesses.isEmpty() && 
                   improvements.isEmpty() && newTraits.isEmpty();
        }

        // Getters and Setters

        public void setImprovements(List<Map<String, String>> improvements) {
            this.improvements = improvements;
        }

        public void setNewTraits(List<Map<String, String>> newTraits) {
            this.newTraits = newTraits;
        }
    }
}
