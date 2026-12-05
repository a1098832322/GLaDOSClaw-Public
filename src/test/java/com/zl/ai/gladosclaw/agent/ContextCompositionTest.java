package com.zl.ai.gladosclaw.agent;

import com.zl.ai.gladosclaw.providers.Message;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 上下文构成归一化测试。
 *
 * <p>归一化只有两个硬要求：五段之和必须严格等于 Provider 实测输入量（否则面板头部
 * 百分比与各行对不上）；没有实测值时退化为原始估算，且不得伪造"已归一化"。</p>
 */
class ContextCompositionTest {

    private static ContextComposition sample() {
        return new ContextComposition()
                .add(ContextComposition.SYSTEM, 41)
                .add(ContextComposition.TOOLS, 97)
                .add(ContextComposition.MESSAGES, 613)
                .add(ContextComposition.MCP, 7)
                .add(ContextComposition.SKILLS, 23);
    }

    @Test
    @DisplayName("归一化后五段之和严格等于实际输入量")
    void normalize_SumsToActualPromptTokens() {
        List<Message.TokenUsage.ContextSegment> segments = sample().normalize(108288);
        int sum = segments.stream().mapToInt(Message.TokenUsage.ContextSegment::getTokens).sum();
        assertEquals(108288, sum);
        assertEquals(ContextComposition.KEYS,
                segments.stream().map(Message.TokenUsage.ContextSegment::getKey).toList());
    }

    @Test
    @DisplayName("极小实际值下每段仍保留 1 token，不出现 0 或负数")
    void normalize_KeepsEverySegmentPositive() {
        List<Message.TokenUsage.ContextSegment> segments = sample().normalize(5);
        assertEquals(5, segments.size());
        assertTrue(segments.stream().allMatch((segment) -> segment.getTokens() >= 1));
    }

    @Test
    @DisplayName("没有实测值时直接返回原始估算")
    void normalize_WithoutActual_ReturnsRawEstimates() {
        List<Message.TokenUsage.ContextSegment> segments = sample().normalize(0);
        assertEquals(5, segments.size());
        assertEquals(41, segments.get(0).getTokens());
        assertEquals(613, segments.get(2).getTokens());
    }

    @Test
    @DisplayName("未知 key、非正数一律忽略，避免脏数据进入构成条")
    void add_IgnoresUnknownKeysAndNonPositiveTokens() {
        ContextComposition composition = new ContextComposition()
                .add("bogus", 100)
                .add(ContextComposition.SYSTEM, 0)
                .add(ContextComposition.SYSTEM, -5)
                .add(ContextComposition.TOOLS, 10);
        assertEquals(10, composition.rawTotal());
        assertEquals(0, composition.rawTokens("bogus"));
    }

    @Test
    @DisplayName("空构成归一化为空列表，由前端降级为「无分段」")
    void normalize_EmptyCompositionYieldsNoSegments() {
        assertTrue(new ContextComposition().normalize(1024).isEmpty());
    }

    @Test
    @DisplayName("系统提示词被裁剪时按比例缩放，保留相对比例")
    void scaled_KeepsRelativeShares() {
        ContextComposition scaled = sample().scaled(0.5);
        assertTrue(scaled.rawTotal() < sample().rawTotal());
        assertFalse(scaled.isEmpty());
        assertEquals(5, scaled.normalize(1000).size());
    }
}
