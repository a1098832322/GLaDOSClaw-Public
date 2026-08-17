package com.zl.ai.gladosclaw.evolution;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.zl.ai.gladosclaw.providers.LLMResponse;
import com.zl.ai.gladosclaw.logger.GladosClawLogger;
import com.zl.ai.gladosclaw.providers.LLMProvider;
import com.zl.ai.gladosclaw.providers.Message;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 用户画像管理器。
 * 
 * 负责从对话中提取用户身份信息、偏好设置，并自动更新 USER.md 和 PROFILE.md 文件。
 * 
 * 核心功能：
 * - 分析会话内容，提取用户信息
 * - 智能合并新旧信息，避免重复
 * - 自动持久化到 workspace 目录
 * - 支持增量更新，保留历史数据
 * 
 * 工作流程：
 * 1. 会话结束后触发 analyzeAndUpdate()
 * 2. 使用 LLM 分析对话，提取结构化信息
 * 3. 与现有 USER.md/PROFILE.md 对比
 * 4. 增量更新文件内容
 * 5. 记录更新日志
 */
public class UserProfileManager {
    
    private static final GladosClawLogger logger = GladosClawLogger.getLogger("evolution.profile");
    
    private static final String USER_FILE = "USER.md";
    private static final String PROFILE_FILE = "PROFILE.md";
    
    /** 触发用户画像更新的最低消息数阈值 */
    private static final int MIN_MESSAGES_FOR_UPDATE = 5;
    
    /** LLM 分析的最大 token 数 */
    private static final int ANALYSIS_MAX_TOKENS = 1024;
    
    /** LLM 分析的温度参数（较低以保证稳定性） */
    private static final double ANALYSIS_TEMPERATURE = 0.2;
    
    private final String workspace;
    private final LLMProvider provider;
    private final String model;
    private final ObjectMapper objectMapper;
    
    /** 防止并发更新 */
    private final AtomicBoolean updating = new AtomicBoolean(false);
    
    /** 上次更新时间戳 */
    private volatile Instant lastUpdateTime = null;
    
    /** 最小更新间隔（毫秒），默认 1 小时 */
    private static final long MIN_UPDATE_INTERVAL_MS = 60 * 60 * 1000L;
    
    public UserProfileManager(String workspace, LLMProvider provider, String model) {
        this.workspace = workspace;
        this.provider = provider;
        this.model = model;
        
        this.objectMapper = new ObjectMapper();
        this.objectMapper.registerModule(new JavaTimeModule());
        this.objectMapper.enable(SerializationFeature.INDENT_OUTPUT);
        this.objectMapper.disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
    }
    
    /**
     * 分析会话并更新用户画像。
     * 
     * @param messages 会话消息列表
     * @param sessionKey 会话标识符
     */
    public void analyzeAndUpdate(List<Message> messages, String sessionKey) {
        analyzeAndUpdate(messages, sessionKey, null);
    }

    /**
     * 分析会话并更新用户画像。
     *
     * @param messages 会话消息列表
     * @param sessionKey 会话标识符
     * @param stats 当前会话统计（可选）
     */
    public void analyzeAndUpdate(List<Message> messages, String sessionKey, SessionStats stats) {
        // 基本验证
        if (messages == null || messages.size() < MIN_MESSAGES_FOR_UPDATE) {
            logger.debug("Skipping profile update: insufficient messages", Map.of(
                    "message_count", messages != null ? messages.size() : 0,
                    "min_required", MIN_MESSAGES_FOR_UPDATE
            ));
            return;
        }

        // 检查更新间隔
        if (!shouldUpdate()) {
            logger.debug("Skipping profile update: too soon since last update");
            return;
        }

        // 防止并发更新
        if (!updating.compareAndSet(false, true)) {
            logger.warn("Profile update already in progress, skipping");
            return;
        }

        try {
            logger.info("Starting user profile analysis and update", Map.of(
                    "session_key", sessionKey,
                    "message_count", messages.size()
            ));

            // 提取对话文本
            String conversationText = extractConversationText(messages);

            // 加载现有的 USER.md 和 PROFILE.md（去除旧的自动更新部分）
            String existingUserContent = stripAutoSection(loadFile(USER_FILE));
            String existingProfileContent = stripAutoSection(loadFile(PROFILE_FILE));

            // 使用 LLM 分析对话，提取用户信息
            UserProfileExtract extracted = extractUserProfile(conversationText, existingUserContent);

            if (extracted == null || extracted.isEmpty()) {
                logger.info("No new user information extracted from conversation");
                return;
            }

            // 更新 USER.md
            if (extracted.hasUserInfo()) {
                updateUserFile(existingUserContent, extracted);
            }

            // 更新 PROFILE.md（含运行统计）
            updateProfileFile(existingProfileContent, extracted, stats);

            // 记录更新时间
            lastUpdateTime = Instant.now();
            
            logger.info("User profile update completed successfully", Map.of(
                    "session_key", sessionKey,
                    "updated_user", extracted.hasUserInfo(),
                    "updated_profile", extracted.hasPreferences()
            ));
            
        } catch (Exception e) {
            logger.error("Failed to update user profile", Map.of(
                    "error", e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName(),
                    "session_key", sessionKey
            ));
        } finally {
            updating.set(false);
        }
    }
    
    /**
     * 判断是否应该执行更新。
     */
    private boolean shouldUpdate() {
        // 如果从未更新过，立即执行
        if (lastUpdateTime == null) {
            return true;
        }
        long timeSinceLastUpdate = Instant.now().toEpochMilli() - lastUpdateTime.toEpochMilli();
        return timeSinceLastUpdate >= MIN_UPDATE_INTERVAL_MS;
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
     * 加载文件内容。
     */
    private String loadFile(String filename) {
        try {
            Path filePath = Paths.get(workspace, filename);
            if (Files.exists(filePath)) {
                return Files.readString(filePath);
            }
        } catch (IOException e) {
            logger.warn("Failed to load file", Map.of(
                    "filename", filename,
                    "error", e.getMessage()
            ));
        }
        return "";
    }
    
    /**
     * 保存文件内容。
     */
    private void saveFile(String filename, String content) {
        try {
            Path filePath = Paths.get(workspace, filename);
            Files.writeString(filePath, content);
            logger.info("Saved file", Map.of("filename", filename));
        } catch (IOException e) {
            logger.error("Failed to save file", Map.of(
                    "filename", filename,
                    "error", e.getMessage()
            ));
        }
    }
    
    /**
     * 使用 LLM 提取用户画像信息。
     */
    private UserProfileExtract extractUserProfile(String conversationText, String existingUserContent) {
        try {
            String prompt = buildExtractionPrompt(conversationText, existingUserContent);
            
            List<Message> messages = new ArrayList<>();
            messages.add(Message.system(prompt));
            messages.add(Message.user("请分析以上对话并提取用户信息"));
            
            Map<String, Object> options = new HashMap<>();
            options.put("max_tokens", ANALYSIS_MAX_TOKENS);
            options.put("temperature", ANALYSIS_TEMPERATURE);
            
            LLMResponse response = provider.chat(
                    messages, Collections.emptyList(), model, options
            );
            
            String result = response.getContent();
            if (result == null || result.trim().isEmpty()) {
                logger.warn("LLM returned empty extraction result");
                return null;
            }
            
            return parseExtractionResult(result);
            
        } catch (Exception e) {
            logger.error("Failed to extract user profile via LLM", Map.of(
                    "error", e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName()
            ));
            return null;
        }
    }
    
    /**
     * 构建提取提示词。
     */
    private String buildExtractionPrompt(String conversationText, String existingUserContent) {
        StringBuilder prompt = new StringBuilder();
        prompt.append("你是一个专业的用户画像分析助手。请分析以下对话内容，提取用户的身份信息、偏好设置等关键信息。\n\n");
        
        if (existingUserContent != null && !existingUserContent.trim().isEmpty()) {
            prompt.append("## 现有的用户信息\n\n");
            prompt.append(existingUserContent).append("\n\n");
            prompt.append("请基于现有信息，补充或更新以下内容。\n\n");
        }
        
        prompt.append("## 对话内容\n\n");
        // 限制对话长度以避免超出 token 限制
        String truncatedConversation = conversationText.length() > 8000 
                ? conversationText.substring(0, 8000) + "\n\n...（对话过长，已截断）" 
                : conversationText;
        prompt.append(truncatedConversation).append("\n\n");
        
        prompt.append("## 提取要求\n\n");
        prompt.append("请以 JSON 格式返回提取的信息，包含以下字段（可选）：\n\n");
        prompt.append("```json\n");
        prompt.append("{\n");
        prompt.append("  \"user_info\": {\n");
        prompt.append("    \"name\": \"用户姓名\",\n");
        prompt.append("    \"location\": \"位置\",\n");
        prompt.append("    \"occupation\": \"职业\",\n");
        prompt.append("    \"interests\": [\"兴趣1\", \"兴趣2\"]\n");
        prompt.append("  },\n");
        prompt.append("  \"preferences\": {\n");
        prompt.append("    \"communication_style\": \"沟通风格（随意/正式/简洁/详细）\",\n");
        prompt.append("    \"timezone\": \"时区\",\n");
        prompt.append("    \"language\": \"首选语言\",\n");
        prompt.append("    \"response_length\": \"期望回复长度（简短/适中/详细）\"\n");
        prompt.append("  },\n");
        prompt.append("  \"learning_goals\": [\"学习目标1\", \"学习目标2\"]\n");
        prompt.append("}\n");
        prompt.append("```\n\n");
        
        prompt.append("注意：\n");
        prompt.append("1. 只提取对话中明确提到或强烈暗示的信息\n");
        prompt.append("2. 不要编造或推测不确定的信息\n");
        prompt.append("3. 如果某个字段无法确定，可以省略该字段\n");
        prompt.append("4. 保持信息的准确性和客观性\n");
        prompt.append("5. 仅输出 JSON，不要添加其他解释文字\n");
        
        return prompt.toString();
    }
    
    /**
     * 解析 LLM 返回的提取结果。
     */
    private UserProfileExtract parseExtractionResult(String jsonText) {
        try {
            // 尝试提取 JSON 部分（可能包含 markdown 代码块标记）
            String jsonContent = jsonText;
            int startIdx = jsonText.indexOf("{");
            int endIdx = jsonText.lastIndexOf("}");
            if (startIdx >= 0 && endIdx > startIdx) {
                jsonContent = jsonText.substring(startIdx, endIdx + 1);
            }
            
            @SuppressWarnings("unchecked")
            Map<String, Object> data = objectMapper.readValue(jsonContent, Map.class);
            
            UserProfileExtract extracted = new UserProfileExtract();
            
            // 解析用户信息
            if (data.containsKey("user_info")) {
                @SuppressWarnings("unchecked")
                Map<String, Object> userInfo = (Map<String, Object>) data.get("user_info");
                extracted.setUserInfo(userInfo);
            }
            
            // 解析偏好设置
            if (data.containsKey("preferences")) {
                @SuppressWarnings("unchecked")
                Map<String, Object> preferences = (Map<String, Object>) data.get("preferences");
                extracted.setPreferences(preferences);
            }
            
            // 解析学习目标
            if (data.containsKey("learning_goals")) {
                @SuppressWarnings("unchecked")
                List<Object> goals = (List<Object>) data.get("learning_goals");
                extracted.setLearningGoals(goals.stream()
                        .map(Object::toString)
                        .toList());
            }
            
            return extracted;
            
        } catch (Exception e) {
            logger.error("Failed to parse extraction result", Map.of(
                    "error", e.getMessage(),
                    "raw_text_preview", jsonText.length() > 200 ? jsonText.substring(0, 200) : jsonText
            ));
            return null;
        }
    }
    
    /**
     * 去除文件中旧的自动更新内容（## 自动更新 之后的部分），保留用户手动编写的头部。
     */
    private String stripAutoSection(String content) {
        if (content == null || content.isEmpty()) return null;
        // 查找第一个 "## 自动更新" 标记，截断其后所有内容
        int idx = content.indexOf("## 自动更新");
        if (idx >= 0) {
            return content.substring(0, idx).trim();
        }
        return content;
    }

    /**
     * 更新 USER.md 文件（覆盖旧的自动更新部分，不再追加）。
     */
    private void updateUserFile(String existingContent, UserProfileExtract extracted) {
        StringBuilder newContent = new StringBuilder();

        if (existingContent != null && !existingContent.trim().isEmpty()) {
            newContent.append(existingContent.trim()).append("\n\n");
        } else {
            newContent.append("# 用户\n\n");
        }

        newContent.append("## 自动更新（").append(Instant.now()).append("）\n\n");

        // 添加用户基本信息
        if (extracted.getUserInfo() != null && !extracted.getUserInfo().isEmpty()) {
            newContent.append("### 个人信息\n\n");
            for (Map.Entry<String, Object> entry : extracted.getUserInfo().entrySet()) {
                String key = entry.getKey();
                Object value = entry.getValue();

                if (value instanceof List) {
                    @SuppressWarnings("unchecked")
                    List<Object> list = (List<Object>) value;
                    newContent.append("- **").append(formatKey(key)).append("**:\n");
                    for (Object item : list) {
                        newContent.append("  - ").append(item).append("\n");
                    }
                } else {
                    newContent.append("- **").append(formatKey(key)).append("**: ").append(value).append("\n");
                }
            }
            newContent.append("\n");
        }

        // 添加学习目标
        if (extracted.getLearningGoals() != null && !extracted.getLearningGoals().isEmpty()) {
            newContent.append("### 学习目标\n\n");
            for (String goal : extracted.getLearningGoals()) {
                newContent.append("- ").append(goal).append("\n");
            }
            newContent.append("\n");
        }

        saveFile(USER_FILE, newContent.toString());
    }

    /**
     * 更新 PROFILE.md 文件（覆盖旧的自动更新部分，注入真实统计）。
     */
    private void updateProfileFile(String existingContent, UserProfileExtract extracted, SessionStats stats) {
        StringBuilder newContent = new StringBuilder();

        if (existingContent != null && !existingContent.trim().isEmpty()) {
            newContent.append(existingContent.trim()).append("\n\n");
        } else {
            newContent.append("# 用户偏好配置\n\n");
        }

        newContent.append("## 自动更新（").append(Instant.now()).append("）\n\n");

        // 添加运行统计（真实数据）
        if (stats != null) {
            newContent.append("### 运行统计\n\n");
            newContent.append("- 总会话数：").append(stats.totalSessions()).append("\n");
            newContent.append("- 总消息数：").append(stats.totalMessages()).append("\n");
            if (stats.lastActiveTime() > 0) {
                newContent.append("- 最后活跃时间：").append(Instant.ofEpochMilli(stats.lastActiveTime())).append("\n");
            }
            newContent.append("\n");
        }

        // 添加偏好设置
        if (extracted.getPreferences() != null && !extracted.getPreferences().isEmpty()) {
            newContent.append("### 偏好设置\n\n");
            for (Map.Entry<String, Object> entry : extracted.getPreferences().entrySet()) {
                String key = entry.getKey();
                Object value = entry.getValue();
                newContent.append("- **").append(formatKey(key)).append("**: ").append(value).append("\n");
            }
            newContent.append("\n");
        }

        saveFile(PROFILE_FILE, newContent.toString());
    }

    /**
     * 会话统计数据。
     */
    public record SessionStats(int totalSessions, int totalMessages, long lastActiveTime) {}
    
    /**
     * 格式化键名（将下划线转换为中文描述）。
     */
    private String formatKey(String key) {
        return switch (key) {
            case "name" -> "姓名";
            case "location" -> "位置";
            case "occupation" -> "职业";
            case "interests" -> "兴趣";
            case "communication_style" -> "沟通风格";
            case "timezone" -> "时区";
            case "language" -> "语言";
            case "response_length" -> "回复长度偏好";
            default -> key;
        };
    }
    
    /**
     * 用户画像提取结果。
     */
    private static class UserProfileExtract {
        private Map<String, Object> userInfo;
        private Map<String, Object> preferences;
        private List<String> learningGoals;
        
        public boolean isEmpty() {
            return (userInfo == null || userInfo.isEmpty()) &&
                   (preferences == null || preferences.isEmpty()) &&
                   (learningGoals == null || learningGoals.isEmpty());
        }
        
        public boolean hasUserInfo() {
            return userInfo != null && !userInfo.isEmpty();
        }
        
        public boolean hasPreferences() {
            return preferences != null && !preferences.isEmpty();
        }
        
        // Getters and Setters
        public Map<String, Object> getUserInfo() {
            return userInfo;
        }
        
        public void setUserInfo(Map<String, Object> userInfo) {
            this.userInfo = userInfo;
        }
        
        public Map<String, Object> getPreferences() {
            return preferences;
        }
        
        public void setPreferences(Map<String, Object> preferences) {
            this.preferences = preferences;
        }
        
        public List<String> getLearningGoals() {
            return learningGoals;
        }
        
        public void setLearningGoals(List<String> learningGoals) {
            this.learningGoals = learningGoals;
        }
    }
}
