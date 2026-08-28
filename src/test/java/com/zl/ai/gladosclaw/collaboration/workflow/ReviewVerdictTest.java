package com.zl.ai.gladosclaw.collaboration.workflow;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class ReviewVerdictTest {
    @Test
    void onlyStrictJsonCanApproveAWorkflow() {
        assertTrue(ReviewVerdict.parse("{\"approved\":true,\"reason\":\"complete\"}").orElseThrow().approved());
        assertFalse(ReviewVerdict.parse("[PASS] looks good").isPresent());
        assertFalse(ReviewVerdict.parse("{\"approved\":\"true\"}").isPresent());
        assertFalse(ReviewVerdict.parse("{\"reason\":\"missing field\"}").isPresent());
    }
}
