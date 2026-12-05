package com.zl.ai.gladosclaw.capability;

import com.zl.ai.gladosclaw.config.ReasoningProtocol;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class ThinkingPreferenceResolverTest {
    @Test
    void capsEffortAtHighestSupportedBelowSuggestion() {
        var input = new ThinkingPreferenceResolver.Suggestion(true, "xhigh", "pack:coding");
        var actual = ThinkingPreferenceResolver.forModel(input, ReasoningProtocol.REASONING_EFFORT,
                List.of("minimal", "low", "medium", "high"));
        assertEquals("high", actual.level());
        assertEquals("pack:coding", actual.source());
    }

    @Test
    void unknownModelLevelFailsClosed() {
        assertNull(ThinkingPreferenceResolver.forModel(
                new ThinkingPreferenceResolver.Suggestion(true, "high", "pack:coding"),
                ReasoningProtocol.REASONING_EFFORT, List.of("low", "custom")));
    }

    @Test
    void binaryProtocolOnlyEnablesAtMediumOrAbove() {
        assertNull(ThinkingPreferenceResolver.forModel(
                new ThinkingPreferenceResolver.Suggestion(false, "low", "pack:writing"),
                ReasoningProtocol.ENABLE_THINKING, List.of("default")));
        assertTrue(ThinkingPreferenceResolver.forModel(
                new ThinkingPreferenceResolver.Suggestion(true, "high", "pack:coding"),
                ReasoningProtocol.THINKING_OBJECT, List.of("default")).enabled());
    }

    @Test
    void noProtocolNeverChangesRouting() {
        assertNull(ThinkingPreferenceResolver.forModel(
                new ThinkingPreferenceResolver.Suggestion(true, "max", "pack:coding"),
                ReasoningProtocol.NONE, List.of()));
    }
}
