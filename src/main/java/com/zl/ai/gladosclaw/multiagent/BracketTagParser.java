package com.zl.ai.gladosclaw.multiagent;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * 方括号标签解析器
 * <p>
 * 解析智能体响应中的路由标签，支持以下三种格式：
 * <ul>
 *   <li>{@code [@agentId: message]} — 直接消息给单个智能体</li>
 *   <li>{@code [@agent1,agent2: message]} — 扇出消息给多个智能体</li>
 *   <li>{@code [#teamId: message]} — 广播消息给整个团队</li>
 * </ul>
 * </p>
 *
 * <p>使用示例：
 * <pre>{@code
 * List<BracketTagParser.Mention> mentions = BracketTagParser.extractAgentMentions(
 *     "[@coder: fix the bug] Here's my analysis... [@reviewer: check the PR]");
 * }</pre>
 */
public class BracketTagParser {

    // 单智能体: [@agentId: message]（兼容中文冒号、ID 中可能含空格）
    // \p{L}\p{N} 支持中文等 Unicode 字符（agent ID 如 agent-架构师）
    private static final Pattern PATTERN_SINGLE = Pattern.compile(
            "\\[@([\\p{L}\\p{N}_\\s-]+)[:：]\\s*([^\\]]+?)\\]");

    // 多智能体: [@agent1,agent2: message]
    private static final Pattern PATTERN_MULTI = Pattern.compile(
            "\\[@([\\p{L}\\p{N}_\\-.,\\s]+?)[:：]\\s*([^\\]]+?)\\]");

    // 团队广播: [#teamId: message]
    private static final Pattern PATTERN_TEAM = Pattern.compile(
            "\\[#([\\p{L}\\p{N}_\\s-]+)[:：]\\s*([^\\]]+?)\\]");

    /**
     * 路由目标记录。
     */
    public record Mention(String targetId, String message) {}

    /**
     * 团队广播记录。
     */
    public record Broadcast(String teamId, String message) {}

    private BracketTagParser() {
        // 工具类禁止实例化
    }

    /**
     * 从文本中提取所有智能体提及（直接消息）。
     * 匹配 {@code [@agentId: message]} 格式。
     *
     * @param text 原始文本
     * @return 提及列表（可能为空）
     */
    /**
     * 规范化 agent ID：去除空格（AI 可能多写空格，如 "agent-vue 开发专家"）
     */
    private static String normalizeAgentId(String rawId) {
        if (rawId == null) return null;
        return rawId.replaceAll("\\s+", "");
    }

    public static List<Mention> extractAgentMentions(String text) {
        if (text == null || text.isBlank()) {
            return List.of();
        }

        List<Mention> mentions = new ArrayList<>();

        // 先尝试多智能体模式: [@agent1,agent2: message]
        Matcher multiMatcher = PATTERN_MULTI.matcher(text);
        while (multiMatcher.find()) {
            String idsPart = normalizeAgentId(multiMatcher.group(1));
            String message = multiMatcher.group(2).trim();

            // 检测是否真的是多 ID（包含逗号）
            if (idsPart.contains(",")) {
                String[] ids = idsPart.split("\\s*,\\s*");
                for (String id : ids) {
                    id = normalizeAgentId(id);
                    if (id != null && !id.isEmpty()) {
                        mentions.add(new Mention(id, message));
                    }
                }
            } else {
                // 单 ID（多模式也能匹配单 ID）
                if (idsPart != null && !idsPart.isEmpty()) {
                    mentions.add(new Mention(idsPart, message));
                }
            }
        }

        // 如果多模式没匹配到，尝试单智能体模式
        if (mentions.isEmpty()) {
            Matcher singleMatcher = PATTERN_SINGLE.matcher(text);
            while (singleMatcher.find()) {
                String agentId = normalizeAgentId(singleMatcher.group(1));
                String message = singleMatcher.group(2).trim();
                if (agentId != null && !agentId.isEmpty()) {
                    mentions.add(new Mention(agentId, message));
                }
            }
        }

        return mentions;
    }

    /**
     * 从文本中提取所有团队广播。
     * 匹配 {@code [#teamId: message]} 格式。
     *
     * @param text 原始文本
     * @return 广播列表（可能为空）
     */
    public static List<Broadcast> extractTeamBroadcasts(String text) {
        if (text == null || text.isBlank()) {
            return List.of();
        }

        List<Broadcast> broadcasts = new ArrayList<>();
        Matcher matcher = PATTERN_TEAM.matcher(text);
        while (matcher.find()) {
            String teamId = normalizeAgentId(matcher.group(1));
            String message = matcher.group(2).trim();
            broadcasts.add(new Broadcast(teamId, message));
        }
        return broadcasts;
    }

    /**
     * 从文本中移除所有路由标签，返回纯净的消息内容。
     *
     * @param text 包含路由标签的原始文本
     * @return 移除标签后的文本
     */
    public static String stripTags(String text) {
        if (text == null || text.isBlank()) {
            return text;
        }

        String result = text;
        result = PATTERN_MULTI.matcher(result).replaceAll("");
        result = PATTERN_SINGLE.matcher(result).replaceAll("");
        result = PATTERN_TEAM.matcher(result).replaceAll("");
        return result.trim();
    }

    /**
     * 检查文本是否包含任何路由标签。
     *
     * @param text 待检查的文本
     * @return 如果包含标签返回 true
     */
    public static boolean hasTags(String text) {
        if (text == null || text.isBlank()) {
            return false;
        }
        return PATTERN_SINGLE.matcher(text).find()
                || PATTERN_MULTI.matcher(text).find()
                || PATTERN_TEAM.matcher(text).find();
    }
}
