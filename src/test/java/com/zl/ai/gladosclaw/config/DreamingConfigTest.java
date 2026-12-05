package com.zl.ai.gladosclaw.config;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** FR-DR-R09：dreaming.* 配置默认值与校验。 */
class DreamingConfigTest {

    @Test
    void defaultsMatchOpenClawKeys() {
        DreamingConfig config = new DreamingConfig();
        assertTrue(config.isEnabled());
        assertEquals("0 3 * * *", config.getFrequency());
        assertEquals("", config.getModel());
        assertEquals(160, config.getPhases().getDeep().getMaxPromotedSnippetTokens());
        assertEquals(0.25, config.getPhases().getDeep().getMaxPriorEntryLossFraction());
        assertNull(config.validate());
    }

    @Test
    void rejectsInvalidCronExpression() {
        DreamingConfig config = new DreamingConfig();
        config.setFrequency("not-a-cron");
        String error = config.validate();
        assertNotNull(error);
        assertTrue(error.contains("dreaming.frequency"));
    }

    @Test
    void blankFrequencyFallsBackToDefault() {
        DreamingConfig config = new DreamingConfig();
        config.setFrequency("   ");
        assertEquals("0 3 * * *", config.getFrequency());
    }

    @Test
    void rejectsOutOfRangeSafetyParameters() {
        DreamingConfig config = new DreamingConfig();
        config.getPhases().getDeep().setMaxPromotedSnippetTokens(0);
        assertNotNull(config.validate());

        config.getPhases().getDeep().setMaxPromotedSnippetTokens(160);
        config.getPhases().getDeep().setMaxPriorEntryLossFraction(1.5);
        assertNotNull(config.validate());

        config.getPhases().getDeep().setMaxPriorEntryLossFraction(0.25);
        assertNull(config.validate());
    }
}
