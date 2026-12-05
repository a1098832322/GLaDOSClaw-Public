package com.zl.ai.gladosclaw.agent;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class ReasoningSelectionTest {
    private final ObjectMapper mapper = new ObjectMapper();

    @Test
    void parsesExplicitRequestSelectionAndNormalizesLevel() throws Exception {
        ReasoningSelection selection = ReasoningSelection.fromJson(mapper.readTree(
                "{\"thinkingEnabled\":true,\"thinkingLevel\":\" High \"}"));

        assertNotNull(selection);
        assertTrue(selection.enabled());
        assertEquals("high", selection.level());
    }

    @Test
    void missingFieldsPreserveGlobalConfiguration() throws Exception {
        assertNull(ReasoningSelection.fromJson(mapper.readTree("{\"message\":\"hello\"}")));
    }

    @Test
    void levelOnlyRequestEnablesThinkingForCompatibility() throws Exception {
        ReasoningSelection selection = ReasoningSelection.fromJson(mapper.readTree(
                "{\"thinkingLevel\":\"low\"}"));

        assertTrue(selection.enabled());
        assertEquals("low", selection.level());
    }

    @Test
    void rejectsInvalidRequestTypesAndLevels() {
        assertThrows(IllegalArgumentException.class,
                () -> ReasoningSelection.fromJson(mapper.readTree("{\"thinkingEnabled\":\"true\"}")));
        assertThrows(IllegalArgumentException.class,
                () -> ReasoningSelection.fromJson(mapper.readTree("{\"thinkingLevel\":\"not valid!\"}")));
    }
}
