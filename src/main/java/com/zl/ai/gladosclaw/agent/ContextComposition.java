package com.zl.ai.gladosclaw.agent;

import com.zl.ai.gladosclaw.providers.Message;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 单次请求的上下文构成（估算）。
 *
 * <p>Provider 的 usage 只给输入总量，不告诉你是系统提示词还是历史消息占的。因此这里在
 * 请求期按字符量估算五类内容的 raw token（CJK 感知口径见
 * {@link com.zl.ai.gladosclaw.util.StringUtils#estimateTokens(String)}），拿到
 * {@code promptTokens} 后再按 {@code actual / sum(raw)} 等比缩放，并把舍入差补到最大的一段，
 * 保证五段之和严格等于实际输入量——面板上的百分比与明细行才能自洽。</p>
 *
 * <p>严格意义上是"比例可信、绝对值估算"：Provider 的 chat template、工具包装等隐藏开销会被
 * 按比例摊到各段。UI 必须标注来源，不得把构成当成实测。</p>
 */
public final class ContextComposition {

    public static final String SYSTEM = "system";
    public static final String TOOLS = "tools";
    public static final String MESSAGES = "messages";
    public static final String MCP = "mcp";
    public static final String SKILLS = "skills";

    /** 固定展示顺序，前端按此顺序渲染图例。 */
    public static final List<String> KEYS = List.of(SYSTEM, TOOLS, MESSAGES, MCP, SKILLS);

    /** 有实测总量：各段按实际值归一化。 */
    public static final String SOURCE_NORMALIZED = "estimated_normalized";
    /** 无实测总量：各段就是原始估算。 */
    public static final String SOURCE_ESTIMATED = "estimated";

    private final Map<String, Integer> rawTokens = new LinkedHashMap<>();

    /** 与 {@link ContextBudgetPlanner} 保持同一口径：视觉 token 因模型而异，按张保守估算。 */
    public static final int IMAGE_TOKEN_ESTIMATE = 2000;

    /** 累加某一段的原始估算量；未知 key 直接忽略，避免拼写错误静默进入持久化数据。 */
    public ContextComposition add(String key, int tokens) {
        if (key == null || tokens <= 0 || !KEYS.contains(key)) return this;
        rawTokens.merge(key, tokens, Integer::sum);
        return this;
    }

    public ContextComposition merge(ContextComposition other) {
        if (other == null) return this;
        other.rawTokens.forEach(this::add);
        return this;
    }

    /** 覆盖某一段（用于按当前消息列表重算对话段）；传 0 表示清除该段。 */
    public ContextComposition replace(String key, int tokens) {
        if (key == null || !KEYS.contains(key)) return this;
        rawTokens.remove(key);
        return add(key, tokens);
    }

    /**
     * 估算一组消息的输入量：跳过 system（系统提示词单独计），计入工具调用参数与图片。
     *
     * <p>构建期与"本轮中途追加了工具结果"的重算共用同一口径，否则两处比例不可比。</p>
     */
    public static int estimateMessages(List<Message> messages, String summary) {
        int tokens = com.zl.ai.gladosclaw.util.StringUtils.estimateTokens(summary);
        if (messages == null) return tokens;
        for (Message message : messages) {
            if (message == null || "system".equals(message.getRole())) continue;
            tokens += estimateMessage(message);
        }
        return tokens;
    }

    private static int estimateMessage(Message message) {
        int tokens = com.zl.ai.gladosclaw.util.StringUtils.estimateTokens(message.getContent());
        if (message.getToolCalls() != null) {
            tokens += com.zl.ai.gladosclaw.util.StringUtils.estimateTokens(String.valueOf(message.getToolCalls()));
        }
        if (message.hasImages()) {
            tokens += message.getImages().size() * IMAGE_TOKEN_ESTIMATE;
        }
        return Math.max(1, tokens);
    }

    public int rawTokens(String key) {
        return rawTokens.getOrDefault(key, 0);
    }

    public int rawTotal() {
        return rawTokens.values().stream().mapToInt(Integer::intValue).sum();
    }

    public boolean isEmpty() {
        return rawTotal() <= 0;
    }

    /** 按比例缩放副本；用于系统提示词被预算裁剪时还原"真正发出去"的量。 */
    public ContextComposition scaled(double factor) {
        ContextComposition copy = new ContextComposition();
        if (factor <= 0) return copy;
        rawTokens.forEach((key, value) -> copy.add(key, Math.max(1, (int) Math.round(value * factor))));
        return copy;
    }

    /**
     * 按实际输入量归一化。
     *
     * @param actualPromptTokens Provider 返回的 promptTokens；≤0 表示无实测，退化为纯估算
     * @return 固定顺序、无零值段的构成；raw 全为 0 时返回空列表
     */
    public List<Message.TokenUsage.ContextSegment> normalize(int actualPromptTokens) {
        int total = rawTotal();
        if (total <= 0) return List.of();
        List<Message.TokenUsage.ContextSegment> segments = new ArrayList<>();
        if (actualPromptTokens <= 0) {
            for (String key : KEYS) {
                int value = rawTokens(key);
                if (value > 0) segments.add(new Message.TokenUsage.ContextSegment(key, value));
            }
            return segments;
        }

        Map<String, Integer> scaled = new LinkedHashMap<>();
        int allocated = 0;
        for (String key : KEYS) {
            int value = rawTokens(key);
            if (value <= 0) continue;
            int share = (int) Math.round((double) value * actualPromptTokens / total);
            share = Math.max(1, share);
            scaled.put(key, share);
            allocated += share;
        }
        // 舍入差补到当前最大的一段：面板头部与各行之和必须严格相等。
        int diff = actualPromptTokens - allocated;
        while (diff != 0) {
            String target = null;
            int best = 0;
            for (Map.Entry<String, Integer> entry : scaled.entrySet()) {
                int value = entry.getValue();
                // 需要减少时只能动大于 1 的段，否则会把某段压成 0 或负数。
                if (diff < 0 && value <= 1) continue;
                if (value > best) {
                    best = value;
                    target = entry.getKey();
                }
            }
            if (target == null) break;
            int adjusted = Math.max(1, best + diff);
            scaled.put(target, adjusted);
            diff = actualPromptTokens - scaled.values().stream().mapToInt(Integer::intValue).sum();
        }
        scaled.forEach((key, value) -> {
            if (value > 0) segments.add(new Message.TokenUsage.ContextSegment(key, value));
        });
        return segments;
    }
}
